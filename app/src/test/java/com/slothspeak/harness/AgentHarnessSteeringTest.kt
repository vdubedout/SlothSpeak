package com.slothspeak.harness

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.api.CompatibleChatStepResult
import com.slothspeak.api.LlmStreamEvent
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolDefinition
import com.slothspeak.tools.ToolPlugin
import com.slothspeak.tools.ToolRegistry
import com.slothspeak.tools.ToolResult
import com.slothspeak.tools.plugins.BraveSearchPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Collections

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AgentHarnessSteeringTest {

    private class StreamingScriptedAdapter(
        private val streamScript: (stepIndex: Int, messages: List<HarnessMessage>, tools: List<ToolDefinition>) -> Flow<LlmStreamEvent>
    ) : LlmChatAdapter {
        val recordedMessages = mutableListOf<List<HarnessMessage>>()

        override suspend fun step(
            messages: List<HarnessMessage>,
            tools: List<ToolDefinition>
        ): ChatStepResult = error("step() unused when stepStream() is overridden")

        override fun stepStream(
            messages: List<HarnessMessage>,
            tools: List<ToolDefinition>
        ): Flow<LlmStreamEvent> {
            val idx = recordedMessages.size
            recordedMessages += messages.toList()
            return streamScript(idx, messages, tools)
        }
    }

    private class FakePlugin(
        override val id: String,
        private val toolName: String,
        private val handler: suspend (ToolCall, ToolConfirmationHandler?) -> ToolResult
    ) : ToolPlugin {
        val executedIds = mutableListOf<String>()

        override val displayName: String = id
        override val description: String = id
        override fun isConfigured(): Boolean = true
        override fun isEnabled(): Boolean = true
        override fun tools(): List<ToolDefinition> = listOf(
            ToolDefinition(toolName, "desc", """{"type":"object"}""")
        )

        override suspend fun execute(
            call: ToolCall,
            confirmationHandler: ToolConfirmationHandler?
        ): ToolResult {
            executedIds += call.id
            return handler(call, confirmationHandler)
        }
    }

    @Test
    fun midStreamSteer_abortsStreamPreservesPartialBlocksAndContinuesWithAppliedSteer() = runBlocking {
        val steeringQueue = SteeringQueue()
        val firstStreamPartialSent = CompletableDeferred<Unit>()
        val updates = Collections.synchronizedList(mutableListOf<Pair<TurnTimeline, Boolean>>())

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    emit(LlmStreamEvent.ReasoningDelta("Initial thought."))
                    emit(LlmStreamEvent.TextDelta("Partial answer "))
                    emit(LlmStreamEvent.TextDelta("so far..."))
                    // Also emit a partial tool call delta to ensure incomplete PREPARING blocks are stripped
                    emit(LlmStreamEvent.ToolCallDelta(0, "c_partial", BraveSearchPlugin.TOOL_NAME, """{"query":"incomp"""))
                    firstStreamPartialSent.complete(Unit)
                    awaitCancellation()
                } else {
                    emit(LlmStreamEvent.ReasoningDelta("New plan."))
                    emit(LlmStreamEvent.TextDelta("Final steered answer."))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult(
                                answerText = "Final steered answer.",
                                reasoningText = "New plan.",
                                toolCalls = emptyList(),
                                responseId = "resp-steered"
                            )
                        )
                    )
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(emptyList()))
        val steerJob = launch {
            firstStreamPartialSent.await()
            steeringQueue.enqueueSteer("Focus on Kotlin only")
        }

        val result = harness.run(
            question = "Compare languages",
            history = emptyList(),
            systemPrompt = "System",
            onTimelineUpdate = { tl, isTransition -> updates += tl to isTransition },
            steeringQueue = steeringQueue
        )
        steerJob.join()

        assertFalse(result.wasStopped)
        assertEquals("Final steered answer.", result.answerText)
        assertEquals("Initial thought.\n\nNew plan.", result.reasoningText)
        assertEquals("resp-steered", result.responseId)

        // Verify exact messages sent to step 1: System, User(q), Assistant(partial), User(steer)
        assertEquals(2, adapter.recordedMessages.size)
        assertEquals(
            listOf(
                HarnessMessage.System("System"),
                HarnessMessage.User("Compare languages"),
                HarnessMessage.Assistant(content = "Partial answer so far..."),
                HarnessMessage.User("Focus on Kotlin only")
            ),
            adapter.recordedMessages[1]
        )

        // Final timeline preserves partial thinking + partial text (non-streaming), Steer(APPLIED),
        // then step 1 thinking + final text; incomplete PREPARING tool block is NOT present.
        val blocks = result.timeline.blocks
        assertEquals(5, blocks.size)
        assertEquals("Initial thought.", (blocks[0] as TurnBlock.Thinking).text)
        assertFalse((blocks[0] as TurnBlock.Thinking).isStreaming)
        assertEquals("Partial answer so far...", (blocks[1] as TurnBlock.Text).markdown)
        assertFalse((blocks[1] as TurnBlock.Text).isStreaming)
        val steerBlock = blocks[2] as TurnBlock.Steer
        assertEquals("Focus on Kotlin only", steerBlock.text)
        assertEquals(SteerStatus.APPLIED, steerBlock.status)
        assertEquals("New plan.", (blocks[3] as TurnBlock.Thinking).text)
        assertEquals("Final steered answer.", (blocks[4] as TurnBlock.Text).markdown)
        assertFalse(result.timeline.wasStopped)
    }

    @Test
    fun midToolSteer_queuesWithoutInterruptingRunningTool_skipsRemainingCallsAndKeepsProtocolValid() = runBlocking {
        val steeringQueue = SteeringQueue()
        val call1Started = CompletableDeferred<Unit>()
        val allowCall1Finish = CompletableDeferred<Unit>()
        val updates = Collections.synchronizedList(mutableListOf<Pair<TurnTimeline, Boolean>>())

        val plugin = FakePlugin("search", BraveSearchPlugin.TOOL_NAME) { call, _ ->
            if (call.id == "c1") {
                call1Started.complete(Unit)
                allowCall1Finish.await()
                ToolResult(call.id, call.name, "call1 result")
            } else {
                ToolResult(call.id, call.name, "call2 should be skipped")
            }
        }

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    val calls = listOf(
                        ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"one"}"""),
                        ToolCall("c2", BraveSearchPlugin.TOOL_NAME, """{"query":"two"}""")
                    )
                    emit(LlmStreamEvent.ToolCallDelta(0, "c1", BraveSearchPlugin.TOOL_NAME, """{"query":"one"}"""))
                    emit(LlmStreamEvent.ToolCallDelta(1, "c2", BraveSearchPlugin.TOOL_NAME, """{"query":"two"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, calls, "r0")))
                } else {
                    emit(LlmStreamEvent.TextDelta("Adjusted answer"))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult("Adjusted answer", null, emptyList(), "r1")))
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)))
        val steerJob = launch {
            call1Started.await()
            steeringQueue.enqueueSteer("Skip second search")
            // Give timeline listener a turn to emit QUEUED before call1 completes
            delay(10)
            allowCall1Finish.complete(Unit)
        }

        val result = harness.run(
            question = "Search two things",
            history = emptyList(),
            systemPrompt = "System",
            onTimelineUpdate = { tl, tr -> updates += tl to tr },
            steeringQueue = steeringQueue
        )
        steerJob.join()

        assertFalse(result.wasStopped)
        assertEquals("Adjusted answer", result.answerText)
        assertEquals(listOf("c1"), plugin.executedIds)

        // Timeline immediately emitted QUEUED steer while c1 was still RUNNING
        assertTrue(updates.any { (tl, tr) ->
            tr && tl.blocks.any { it is TurnBlock.Steer && it.status == SteerStatus.QUEUED }
        })

        // Exact OpenAI protocol-valid message sequence on step 1
        assertEquals(
            listOf(
                HarnessMessage.System("System"),
                HarnessMessage.User("Search two things"),
                HarnessMessage.Assistant(
                    content = null,
                    toolCalls = listOf(
                        ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"one"}"""),
                        ToolCall("c2", BraveSearchPlugin.TOOL_NAME, """{"query":"two"}""")
                    )
                ),
                HarnessMessage.Tool("c1", BraveSearchPlugin.TOOL_NAME, "call1 result"),
                HarnessMessage.Tool("c2", BraveSearchPlugin.TOOL_NAME, AgentHarness.SKIPPED_DUE_TO_STEER_RESULT),
                HarnessMessage.User("Skip second search")
            ),
            adapter.recordedMessages[1]
        )

        val blocks = result.timeline.blocks
        assertEquals(ToolBlockStatus.SUCCESS, (blocks[0] as TurnBlock.ToolCall).status)
        val skippedBlock = blocks[1] as TurnBlock.ToolCall
        assertEquals(ToolBlockStatus.CANCELLED, skippedBlock.status)
        assertTrue(skippedBlock.isError)
        assertEquals(AgentHarness.SKIPPED_DUE_TO_STEER_RESULT, skippedBlock.resultPreview)
        val steerBlock = blocks[2] as TurnBlock.Steer
        assertEquals(SteerStatus.APPLIED, steerBlock.status)
        assertEquals("Adjusted answer", (blocks[3] as TurnBlock.Text).markdown)
    }

    @Test
    fun interruptActiveTool_cancelsSuspendedToolAndConfirmation_keepsProtocolValidAndContinues() = runBlocking {
        val steeringQueue = SteeringQueue()
        val confirmationWaiting = CompletableDeferred<Unit>()
        var toolCancelled = false

        val plugin = FakePlugin("search", BraveSearchPlugin.TOOL_NAME) { call, handler ->
            try {
                handler!!.requestConfirmation(ToolConfirmationRequest(toolName = call.name))
                ToolResult(call.id, call.name, "should not reach")
            } catch (e: CancellationException) {
                toolCancelled = true
                throw e
            }
        }

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    val calls = listOf(
                        ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"slow"}"""),
                        ToolCall("c2", BraveSearchPlugin.TOOL_NAME, """{"query":"next"}""")
                    )
                    emit(LlmStreamEvent.ToolCallDelta(0, "c1", BraveSearchPlugin.TOOL_NAME, """{"query":"slow"}"""))
                    emit(LlmStreamEvent.ToolCallDelta(1, "c2", BraveSearchPlugin.TOOL_NAME, """{"query":"next"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, calls, "r0")))
                } else {
                    emit(LlmStreamEvent.TextDelta("Continued after interrupt"))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult("Continued after interrupt", null, emptyList(), "r1")))
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)))
        val interruptJob = launch {
            confirmationWaiting.await()
            val steer = steeringQueue.enqueueSteer("Cancel that and answer directly")!!
            assertTrue(steeringQueue.interruptActiveTool(steer.id))
        }

        val result = harness.run(
            question = "Run slow tool",
            history = emptyList(),
            systemPrompt = "System",
            confirmationHandler = {
                confirmationWaiting.complete(Unit)
                awaitCancellation()
            },
            steeringQueue = steeringQueue
        )
        interruptJob.join()

        assertTrue(toolCancelled)
        assertFalse(result.wasStopped)
        assertEquals("Continued after interrupt", result.answerText)
        assertEquals(listOf("c1"), plugin.executedIds)

        assertEquals(
            listOf(
                HarnessMessage.System("System"),
                HarnessMessage.User("Run slow tool"),
                HarnessMessage.Assistant(
                    content = null,
                    toolCalls = listOf(
                        ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"slow"}"""),
                        ToolCall("c2", BraveSearchPlugin.TOOL_NAME, """{"query":"next"}""")
                    )
                ),
                HarnessMessage.Tool("c1", BraveSearchPlugin.TOOL_NAME, AgentHarness.TOOL_INTERRUPTED_RESULT),
                HarnessMessage.Tool("c2", BraveSearchPlugin.TOOL_NAME, AgentHarness.SKIPPED_DUE_TO_STEER_RESULT),
                HarnessMessage.User("Cancel that and answer directly")
            ),
            adapter.recordedMessages[1]
        )

        val blocks = result.timeline.blocks
        val interruptedBlock = blocks[0] as TurnBlock.ToolCall
        assertEquals(ToolBlockStatus.CANCELLED, interruptedBlock.status)
        assertEquals("Interrupted by user.", interruptedBlock.resultPreview)
        assertTrue(interruptedBlock.isError)
        assertEquals(ToolBlockStatus.CANCELLED, (blocks[1] as TurnBlock.ToolCall).status)
        assertEquals(SteerStatus.APPLIED, (blocks[2] as TurnBlock.Steer).status)
        assertEquals("Continued after interrupt", (blocks[3] as TurnBlock.Text).markdown)
    }

    @Test
    fun gracefulStop_duringStreaming_preservesPartialThinkingAndTextWithoutThrowing() = runBlocking {
        val steeringQueue = SteeringQueue()
        val streamedPartial = CompletableDeferred<Unit>()
        val updates = Collections.synchronizedList(mutableListOf<Pair<TurnTimeline, Boolean>>())

        val adapter = StreamingScriptedAdapter { _, _, _ ->
            flow {
                emit(LlmStreamEvent.ReasoningDelta("Step-by-step "))
                emit(LlmStreamEvent.ReasoningDelta("thinking"))
                emit(LlmStreamEvent.TextDelta("Half-written "))
                emit(LlmStreamEvent.TextDelta("reply"))
                streamedPartial.complete(Unit)
                awaitCancellation()
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(emptyList()))
        val stopJob = launch {
            streamedPartial.await()
            steeringQueue.requestGracefulStop()
        }

        val result = harness.run(
            question = "Write an essay",
            history = emptyList(),
            systemPrompt = "System",
            onTimelineUpdate = { tl, tr -> updates += tl to tr },
            steeringQueue = steeringQueue
        )
        stopJob.join()

        assertTrue(result.wasStopped)
        assertTrue(result.timeline.wasStopped)
        assertEquals("Half-written reply", result.answerText)
        assertEquals("Step-by-step thinking", result.reasoningText)
        assertEquals(2, result.timeline.blocks.size)
        val thinking = result.timeline.blocks[0] as TurnBlock.Thinking
        val text = result.timeline.blocks[1] as TurnBlock.Text
        assertEquals("Step-by-step thinking", thinking.text)
        assertFalse(thinking.isStreaming)
        assertEquals("Half-written reply", text.markdown)
        assertFalse(text.isStreaming)

        val finalEmission = updates.last()
        assertTrue(finalEmission.second)
        assertTrue(finalEmission.first.wasStopped)
    }

    @Test
    fun gracefulStop_duringToolExecution_preservesCompletedToolsAndCancelsPendingToolsAndSteers() = runBlocking {
        val steeringQueue = SteeringQueue()
        val secondToolStarted = CompletableDeferred<Unit>()

        val plugin = FakePlugin("search", BraveSearchPlugin.TOOL_NAME) { call, _ ->
            when (call.id) {
                "c1" -> ToolResult(call.id, call.name, "first done")
                "c2" -> {
                    secondToolStarted.complete(Unit)
                    awaitCancellation()
                }
                else -> ToolResult(call.id, call.name, "unreachable")
            }
        }

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    val calls = listOf(
                        ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"one"}"""),
                        ToolCall("c2", BraveSearchPlugin.TOOL_NAME, """{"query":"two"}"""),
                        ToolCall("c3", BraveSearchPlugin.TOOL_NAME, """{"query":"three"}""")
                    )
                    emit(LlmStreamEvent.ReasoningDelta("Plan"))
                    emit(LlmStreamEvent.ToolCallDelta(0, "c1", BraveSearchPlugin.TOOL_NAME, """{"query":"one"}"""))
                    emit(LlmStreamEvent.ToolCallDelta(1, "c2", BraveSearchPlugin.TOOL_NAME, """{"query":"two"}"""))
                    emit(LlmStreamEvent.ToolCallDelta(2, "c3", BraveSearchPlugin.TOOL_NAME, """{"query":"three"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, "Plan", calls, "r0")))
                } else {
                    error("Next step must not execute after graceful stop")
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)))
        val stopJob = launch {
            secondToolStarted.await()
            steeringQueue.enqueueSteer("queued steer before stop")
            delay(10)
            steeringQueue.requestGracefulStop()
        }

        val result = harness.run(
            question = "Search three",
            history = emptyList(),
            systemPrompt = "System",
            steeringQueue = steeringQueue
        )
        stopJob.join()

        assertTrue(result.wasStopped)
        assertTrue(result.timeline.wasStopped)
        assertEquals("", result.answerText)
        assertEquals("Plan", result.reasoningText)
        assertEquals(1, result.toolTrace.size)
        assertEquals("first done", result.toolTrace[0].resultPreview)

        val blocks = result.timeline.blocks
        assertEquals(5, blocks.size)
        assertEquals("Plan", (blocks[0] as TurnBlock.Thinking).text)
        assertEquals(ToolBlockStatus.SUCCESS, (blocks[1] as TurnBlock.ToolCall).status)
        assertEquals(ToolBlockStatus.CANCELLED, (blocks[2] as TurnBlock.ToolCall).status)
        assertEquals(ToolBlockStatus.CANCELLED, (blocks[3] as TurnBlock.ToolCall).status)
        val steer = blocks[4] as TurnBlock.Steer
        assertEquals("queued steer before stop", steer.text)
        assertEquals(SteerStatus.CANCELLED, steer.status)
    }

    @Test
    fun externalParentCancellation_stillPropagatesCancellationException() = runBlocking {
        val steeringQueue = SteeringQueue()
        val streamStarted = CompletableDeferred<Unit>()

        val adapter = StreamingScriptedAdapter { _, _, _ ->
            flow {
                emit(LlmStreamEvent.TextDelta("Streaming..."))
                streamStarted.complete(Unit)
                awaitCancellation()
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(emptyList()))
        val parentJob = Job()
        val child = launch(parentJob) {
            harness.run(
                question = "Cancel externally",
                history = emptyList(),
                systemPrompt = "System",
                steeringQueue = steeringQueue
            )
        }

        streamStarted.await()
        parentJob.cancel()
        child.join()

        assertTrue(child.isCancelled)
        assertFalse(steeringQueue.isGracefulStopRequested())
    }

    @Test
    fun midStreamSteerDuringThinkingOnly_omitsBlankAssistantMessageAndPreservesThinking() = runBlocking {
        val steeringQueue = SteeringQueue()
        val thinkingStarted = CompletableDeferred<Unit>()

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    emit(LlmStreamEvent.ReasoningDelta("Hmm..."))
                    thinkingStarted.complete(Unit)
                    awaitCancellation()
                } else {
                    emit(LlmStreamEvent.TextDelta("Direct answer"))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult("Direct answer", null, emptyList(), "r1")))
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(emptyList()))
        val steerJob = launch {
            thinkingStarted.await()
            steeringQueue.enqueueSteer("Keep it brief")
        }

        val result = harness.run(
            question = "Explain X",
            history = emptyList(),
            systemPrompt = "System",
            steeringQueue = steeringQueue
        )
        steerJob.join()

        assertEquals("Direct answer", result.answerText)
        assertEquals("Hmm...", result.reasoningText)
        assertEquals(
            listOf(
                HarnessMessage.System("System"),
                HarnessMessage.User("Explain X"),
                HarnessMessage.User("Keep it brief")
            ),
            adapter.recordedMessages[1]
        )
    }

    @Test
    fun multipleMidToolSteers_preserveFifoOrderAcrossTimelineAndMessages() = runBlocking {
        val steeringQueue = SteeringQueue()
        val toolStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()

        val plugin = FakePlugin("search", BraveSearchPlugin.TOOL_NAME) { call, _ ->
            toolStarted.complete(Unit)
            allowFinish.await()
            ToolResult(call.id, call.name, "ok")
        }

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    val call = ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"x"}""")
                    emit(LlmStreamEvent.ToolCallDelta(0, "c1", BraveSearchPlugin.TOOL_NAME, """{"query":"x"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, listOf(call), "r0")))
                } else {
                    emit(LlmStreamEvent.TextDelta("Done"))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult("Done", null, emptyList(), "r1")))
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)))
        val steerJob = launch {
            toolStarted.await()
            steeringQueue.enqueueSteer("First steer")
            steeringQueue.enqueueSteer("Second steer")
            allowFinish.complete(Unit)
        }

        val result = harness.run(
            question = "Q",
            history = emptyList(),
            systemPrompt = "System",
            steeringQueue = steeringQueue
        )
        steerJob.join()

        val userMessages = adapter.recordedMessages[1].filterIsInstance<HarnessMessage.User>().map { it.content }
        assertEquals(listOf("Q", "First steer", "Second steer"), userMessages)

        val steerBlocks = result.timeline.blocks.filterIsInstance<TurnBlock.Steer>()
        assertEquals(listOf("First steer", "Second steer"), steerBlocks.map { it.text })
        assertTrue(steerBlocks.all { it.status == SteerStatus.APPLIED })
    }

    @Test
    fun gracefulStop_duringBudgetExhaustedFinalSynthesis_returnsStoppedWithoutFallback() = runBlocking {
        val steeringQueue = SteeringQueue()
        val synthPartialEmitted = CompletableDeferred<Unit>()

        val plugin = FakePlugin("search", BraveSearchPlugin.TOOL_NAME) { call, _ ->
            ToolResult(call.id, call.name, "ok")
        }

        val adapter = StreamingScriptedAdapter { _, _, tools ->
            flow {
                if (tools.isNotEmpty()) {
                    val call = ToolCall("c1", BraveSearchPlugin.TOOL_NAME, """{"query":"x"}""")
                    emit(LlmStreamEvent.ToolCallDelta(0, "c1", BraveSearchPlugin.TOOL_NAME, """{"query":"x"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, listOf(call), "r0")))
                } else {
                    emit(LlmStreamEvent.TextDelta("Partial synthesis"))
                    synthPartialEmitted.complete(Unit)
                    awaitCancellation()
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)), maxToolCalls = 1)
        val stopJob = launch {
            synthPartialEmitted.await()
            steeringQueue.requestGracefulStop()
        }

        val result = harness.run(
            question = "Q",
            history = emptyList(),
            systemPrompt = "System",
            steeringQueue = steeringQueue
        )
        stopJob.join()

        assertTrue(result.wasStopped)
        assertTrue(result.timeline.wasStopped)
        assertEquals("Partial synthesis", result.answerText)
    }
}
