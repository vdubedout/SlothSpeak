package com.slothspeak.harness

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.api.CompatibleChatStepResult
import com.slothspeak.api.LlmStreamEvent
import com.slothspeak.data.McpConfigManager
import com.slothspeak.mcp.McpApprovalPolicy
import com.slothspeak.mcp.McpCallOutcome
import com.slothspeak.mcp.McpDiscoveryResult
import com.slothspeak.mcp.McpServerConfig
import com.slothspeak.mcp.McpToolAnnotations
import com.slothspeak.mcp.McpToolDescriptor
import com.slothspeak.mcp.McpTransport
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolDefinition
import com.slothspeak.tools.ToolPlugin
import com.slothspeak.tools.ToolRegistry
import com.slothspeak.tools.ToolResult
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.McpToolsPlugin
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AgentHarnessStreamingTest {

    private class StreamingScriptedAdapter(
        private val streamScript: (stepIndex: Int, messages: List<HarnessMessage>, tools: List<ToolDefinition>) -> Flow<LlmStreamEvent>
    ) : LlmChatAdapter {
        var stepsInvoked = 0

        override suspend fun step(
            messages: List<HarnessMessage>,
            tools: List<ToolDefinition>
        ): ChatStepResult = error("step() should not be called when stepStream() is implemented")

        override fun stepStream(
            messages: List<HarnessMessage>,
            tools: List<ToolDefinition>
        ): Flow<LlmStreamEvent> {
            val index = stepsInvoked++
            return streamScript(index, messages, tools)
        }
    }

    private class LegacyNonStreamingAdapter(
        private val script: (stepIndex: Int) -> ChatStepResult
    ) : LlmChatAdapter {
        var calls = 0
        override suspend fun step(
            messages: List<HarnessMessage>,
            tools: List<ToolDefinition>
        ): ChatStepResult = script(calls++)
    }

    private class FakePlugin(
        override val id: String,
        private val toolName: String,
        private val handler: suspend (ToolCall, ToolConfirmationHandler?) -> ToolResult
    ) : ToolPlugin {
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
        ): ToolResult = handler(call, confirmationHandler)
    }

    @Test
    fun multiStepInterleavedStreaming_buildsChronologicalTimelineWithTransitions() = runBlocking {
        val searchPlugin = FakePlugin("search", "brave_web_search") { call, _ ->
            ToolResult(call.id, call.name, "Result for sloths")
        }
        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                when (stepIndex) {
                    0 -> {
                        emit(LlmStreamEvent.ReasoningDelta("Need to "))
                        emit(LlmStreamEvent.ReasoningDelta("search."))
                        emit(LlmStreamEvent.TextDelta("Let me check "))
                        emit(LlmStreamEvent.TextDelta("for you."))
                        emit(
                            LlmStreamEvent.ToolCallDelta(
                                index = 0,
                                id = "call_1",
                                name = "brave_web_search",
                                argumentsFragment = """{"query":"""
                            )
                        )
                        emit(
                            LlmStreamEvent.ToolCallDelta(
                                index = 0,
                                id = null,
                                name = null,
                                argumentsFragment = """"sloths"}"""
                            )
                        )
                        emit(
                            LlmStreamEvent.StepDone(
                                CompatibleChatStepResult(
                                    answerText = "Let me check for you.",
                                    reasoningText = "Need to search.",
                                    toolCalls = listOf(
                                        ToolCall("call_1", "brave_web_search", """{"query":"sloths"}""")
                                    ),
                                    responseId = "resp-1"
                                )
                            )
                        )
                    }
                    else -> {
                        emit(LlmStreamEvent.ReasoningDelta("Got it."))
                        emit(LlmStreamEvent.TextDelta("Sloths are arboreal mammals."))
                        emit(
                            LlmStreamEvent.StepDone(
                                CompatibleChatStepResult(
                                    answerText = "Sloths are arboreal mammals.",
                                    reasoningText = "Got it.",
                                    toolCalls = emptyList(),
                                    responseId = "resp-2"
                                )
                            )
                        )
                    }
                }
            }
        }

        val updates = mutableListOf<Pair<TurnTimeline, Boolean>>()
        val harness = AgentHarness(adapter, ToolRegistry(listOf(searchPlugin)))
        val result = harness.run(
            question = "Tell me about sloths",
            history = emptyList(),
            systemPrompt = "System",
            onTimelineUpdate = { timeline, isBlockTransition ->
                updates += timeline to isBlockTransition
            }
        )

        assertEquals("Sloths are arboreal mammals.", result.answerText)
        assertEquals("Need to search.\n\nGot it.", result.reasoningText)

        // Verify transitions & non-transitions fired during streaming
        assertTrue(updates.any { !it.second }) // incremental deltas
        assertTrue(updates.any { it.second })  // block transitions

        // First Thinking delta -> transition = true, isStreaming = true
        assertEquals(true, updates[0].second)
        val firstThinking = updates[0].first.blocks.single() as TurnBlock.Thinking
        assertTrue(firstThinking.isStreaming)
        assertEquals("Need to ", firstThinking.text)

        // Second Thinking delta -> transition = false
        assertEquals(false, updates[1].second)
        assertEquals("Need to search.", (updates[1].first.blocks.single() as TurnBlock.Thinking).text)

        // Text preface start -> finalizes Thinking, transition = true
        assertEquals(true, updates[2].second)
        assertFalse((updates[2].first.blocks[0] as TurnBlock.Thinking).isStreaming)
        assertTrue((updates[2].first.blocks[1] as TurnBlock.Text).isStreaming)

        // ToolCallDelta start -> PREPARING, transition = true; second delta -> transition = false
        val firstToolUpdate = updates[4]
        assertTrue(firstToolUpdate.second)
        assertFalse((firstToolUpdate.first.blocks[1] as TurnBlock.Text).isStreaming)
        assertEquals(ToolBlockStatus.PREPARING, (firstToolUpdate.first.blocks[2] as TurnBlock.ToolCall).status)
        assertEquals(false, updates[5].second)

        // Confirm RUNNING and SUCCESS states were emitted before step 1
        assertTrue(updates.any { (tl, tr) ->
            tr && (tl.blocks.getOrNull(2) as? TurnBlock.ToolCall)?.status == ToolBlockStatus.RUNNING
        })
        assertTrue(updates.any { (tl, tr) ->
            tr && (tl.blocks.getOrNull(2) as? TurnBlock.ToolCall)?.status == ToolBlockStatus.SUCCESS
        })

        // Final timeline has exact chronological order and all isStreaming == false
        val finalBlocks = result.timeline.blocks
        assertEquals(5, finalBlocks.size)
        assertEquals("step_0_thinking", finalBlocks[0].id)
        assertEquals("step_0_text", finalBlocks[1].id)
        assertEquals("step_0_tool_0", finalBlocks[2].id)
        assertEquals("step_1_thinking", finalBlocks[3].id)
        assertEquals("step_1_text", finalBlocks[4].id)

        assertEquals("Need to search.", (finalBlocks[0] as TurnBlock.Thinking).text)
        assertFalse((finalBlocks[0] as TurnBlock.Thinking).isStreaming)
        assertEquals("Let me check for you.", (finalBlocks[1] as TurnBlock.Text).markdown)
        assertFalse((finalBlocks[1] as TurnBlock.Text).isStreaming)
        val toolBlock = finalBlocks[2] as TurnBlock.ToolCall
        assertEquals(ToolBlockKind.WEB_SEARCH, toolBlock.kind)
        assertEquals(ToolBlockStatus.SUCCESS, toolBlock.status)
        assertEquals("sloths", toolBlock.subtitle)
        assertEquals("Result for sloths", toolBlock.resultPreview)
        assertFalse(toolBlock.isError)
        assertEquals("Got it.", (finalBlocks[3] as TurnBlock.Thinking).text)
        assertFalse((finalBlocks[3] as TurnBlock.Thinking).isStreaming)
        assertEquals("Sloths are arboreal mammals.", (finalBlocks[4] as TurnBlock.Text).markdown)
        assertFalse((finalBlocks[4] as TurnBlock.Text).isStreaming)
    }

    @Test
    fun httpConfirmationFlow_sanitizesHeadersEnrichesResponseAndTransitionsOnAllow() = runBlocking {
        val httpPlugin = FakePlugin("http", HttpRequestPlugin.TOOL_NAME) { call, handler ->
            val decision = handler!!.requestConfirmation(
                ToolConfirmationRequest(
                    toolName = HttpRequestPlugin.TOOL_NAME,
                    kind = ToolConfirmationKind.HTTP_WRITE,
                    method = "POST",
                    url = "https://api.example.com/v1/items",
                    host = "api.example.com",
                    headers = mapOf(
                        "Authorization" to "Bearer secret-jwt",
                        "X-Api-Key" to "super-secret-key",
                        "Content-Type" to "application/json",
                        "Accept" to "application/json"
                    ),
                    bodyPreview = """{"name":"sloth"}"""
                )
            )
            assertEquals(ToolConfirmationDecision.ALLOW_ONCE, decision)
            ToolResult(
                toolCallId = call.id,
                name = call.name,
                content = "HTTP 201 Created\nContent-Type: application/json\n\n{\"id\":42}",
                isError = false
            )
        }

        val args = """{"method":"POST","url":"https://api.example.com/v1/items","headers":{"Authorization":"Bearer leaked","Accept":"application/json"},"body":"{\"name\":\"sloth\"}"}"""
        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    emit(LlmStreamEvent.ToolCallDelta(0, "c_http", HttpRequestPlugin.TOOL_NAME, args))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult(
                                answerText = null,
                                reasoningText = null,
                                toolCalls = listOf(ToolCall("c_http", HttpRequestPlugin.TOOL_NAME, args)),
                                responseId = "r0"
                            )
                        )
                    )
                } else {
                    emit(LlmStreamEvent.TextDelta("Created item 42."))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult("Created item 42.", null, emptyList(), "r1")
                        )
                    )
                }
            }
        }

        val observedStatuses = mutableListOf<ToolBlockStatus>()
        var awaitingBlock: TurnBlock.ToolCall? = null
        val harness = AgentHarness(adapter, ToolRegistry(listOf(httpPlugin)))
        val result = harness.run(
            question = "Create item",
            history = emptyList(),
            systemPrompt = "System",
            confirmationHandler = { ToolConfirmationDecision.ALLOW_ONCE },
            onTimelineUpdate = { tl, isTransition ->
                val block = tl.blocks.firstOrNull() as? TurnBlock.ToolCall
                if (isTransition && block != null) {
                    if (observedStatuses.lastOrNull() != block.status) {
                        observedStatuses += block.status
                    }
                    if (block.status == ToolBlockStatus.AWAITING_APPROVAL) {
                        awaitingBlock = block
                    }
                }
            }
        )

        assertEquals(
            listOf(
                ToolBlockStatus.PREPARING,
                ToolBlockStatus.RUNNING,
                ToolBlockStatus.AWAITING_APPROVAL,
                ToolBlockStatus.RUNNING,
                ToolBlockStatus.SUCCESS
            ),
            observedStatuses
        )
        assertNotNull(awaitingBlock)
        val awaitingHttp = awaitingBlock!!.httpDetails!!
        assertEquals("POST", awaitingHttp.method)
        assertEquals("https://api.example.com/v1/items", awaitingHttp.url)
        assertEquals("""{"name":"sloth"}""", awaitingHttp.requestBodyPreview)
        assertEquals(
            mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            awaitingHttp.sanitizedHeaders
        )

        val finalTool = result.timeline.blocks[0] as TurnBlock.ToolCall
        assertEquals(ToolBlockStatus.SUCCESS, finalTool.status)
        val finalHttp = finalTool.httpDetails!!
        assertEquals(201, finalHttp.statusCode)
        assertEquals("application/json", finalHttp.contentType)
        assertEquals("""{"id":42}""", finalHttp.responseBodyPreview)
        assertEquals(9L, finalHttp.responseSizeBytes)
        assertEquals(
            mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
            finalHttp.sanitizedHeaders
        )
    }

    @Test
    fun mcpConfirmationDenial_enrichesMcpMetadataAndTransitionsToCancelled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val configPrefs = context.getSharedPreferences("test_mcp_streaming_cfg_${System.nanoTime()}", android.content.Context.MODE_PRIVATE)
        val securePrefs = context.getSharedPreferences("test_mcp_streaming_sec_${System.nanoTime()}", android.content.Context.MODE_PRIVATE)
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
        val mcpConfigManager = McpConfigManager(configPrefs, securePrefs)
        mcpConfigManager.saveServer(
            McpServerConfig(
                id = "srv-gh",
                displayName = "GitHub",
                endpointUrl = "https://mcp.example.com/mcp",
                enabled = true,
                approvalPolicy = McpApprovalPolicy.ASK_ALL,
                discoveredTools = listOf(
                    McpToolDescriptor(
                        name = "delete_repo",
                        description = "Delete repository",
                        annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = true)
                    )
                ),
                lastSyncedAt = 1_000L
            )
        )
        val fakeTransport = object : McpTransport {
            override suspend fun discover(config: McpServerConfig, secret: String?): McpDiscoveryResult =
                error("should not discover")

            override suspend fun callTool(
                config: McpServerConfig,
                secret: String?,
                toolName: String,
                argumentsJson: String
            ): McpCallOutcome = error("denied call must not reach transport")

            override suspend fun closeSession(serverId: String) {}

            override suspend fun closeAllSessions() {}
        }
        val mcpPlugin = McpToolsPlugin(mcpConfigManager, fakeTransport)
        mcpPlugin.prepare()
        val exposedName = mcpPlugin.tools().single().name

        val adapter = StreamingScriptedAdapter { stepIndex, _, _ ->
            flow {
                if (stepIndex == 0) {
                    emit(LlmStreamEvent.ToolCallDelta(0, "c_mcp", exposedName, """{"repo":"demo"}"""))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult(
                                answerText = null,
                                reasoningText = null,
                                toolCalls = listOf(ToolCall("c_mcp", exposedName, """{"repo":"demo"}""")),
                                responseId = "r0"
                            )
                        )
                    )
                } else {
                    emit(LlmStreamEvent.TextDelta("Okay, cancelled."))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult("Okay, cancelled.", null, emptyList(), "r1")
                        )
                    )
                }
            }
        }

        val statuses = mutableListOf<ToolBlockStatus>()
        var preparingBlock: TurnBlock.ToolCall? = null
        var awaitingBlock: TurnBlock.ToolCall? = null
        val harness = AgentHarness(adapter, ToolRegistry(listOf(mcpPlugin)))
        val result = harness.run(
            question = "Delete repo",
            history = emptyList(),
            systemPrompt = "System",
            confirmationHandler = { ToolConfirmationDecision.DENY },
            onTimelineUpdate = { tl, isTransition ->
                val block = tl.blocks.firstOrNull() as? TurnBlock.ToolCall
                if (isTransition && block != null) {
                    if (statuses.lastOrNull() != block.status) {
                        statuses += block.status
                    }
                    if (block.status == ToolBlockStatus.PREPARING) preparingBlock = block
                    if (block.status == ToolBlockStatus.AWAITING_APPROVAL) awaitingBlock = block
                }
            }
        )

        assertEquals(
            listOf(
                ToolBlockStatus.PREPARING,
                ToolBlockStatus.RUNNING,
                ToolBlockStatus.AWAITING_APPROVAL,
                ToolBlockStatus.CANCELLED
            ),
            statuses
        )
        // MCP metadata enriched right from PREPARING via ToolRegistry metadata lookup
        assertEquals("GitHub", preparingBlock!!.mcpDetails?.serverName)
        assertEquals("delete_repo", preparingBlock!!.mcpDetails?.rawToolName)
        assertEquals(false, preparingBlock!!.mcpDetails?.readOnlyHint)
        assertEquals(true, preparingBlock!!.mcpDetails?.destructiveHint)

        assertEquals("GitHub", awaitingBlock!!.mcpDetails?.serverName)
        assertEquals("delete_repo", awaitingBlock!!.mcpDetails?.rawToolName)
        assertEquals(true, awaitingBlock!!.mcpDetails?.destructiveHint)

        val finalTool = result.timeline.blocks[0] as TurnBlock.ToolCall
        assertEquals(ToolBlockStatus.CANCELLED, finalTool.status)
        assertTrue(finalTool.isError)
        assertTrue(finalTool.resultPreview.contains("denied", ignoreCase = true))
    }

    @Test
    fun budgetExhausted_streamsFinalSynthesisAndMarksSurplusCallsCancelled() = runBlocking {
        val plugin = FakePlugin("search", "brave_web_search") { call, _ ->
            ToolResult(call.id, call.name, "ok")
        }
        val adapter = StreamingScriptedAdapter { stepIndex, _, tools ->
            flow {
                if (tools.isNotEmpty()) {
                    val calls = listOf(
                        ToolCall("c0", "brave_web_search", """{"query":"one"}"""),
                        ToolCall("c1", "brave_web_search", """{"query":"two"}""")
                    )
                    emit(LlmStreamEvent.ToolCallDelta(0, "c0", "brave_web_search", """{"query":"one"}"""))
                    emit(LlmStreamEvent.ToolCallDelta(1, "c1", "brave_web_search", """{"query":"two"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, calls, "r$stepIndex")))
                } else {
                    emit(LlmStreamEvent.ReasoningDelta("Summarizing "))
                    emit(LlmStreamEvent.ReasoningDelta("what I found."))
                    emit(LlmStreamEvent.TextDelta("Here is "))
                    emit(LlmStreamEvent.TextDelta("the partial answer."))
                    emit(
                        LlmStreamEvent.StepDone(
                            CompatibleChatStepResult(
                                answerText = "Here is the partial answer.",
                                reasoningText = "Summarizing what I found.",
                                toolCalls = emptyList(),
                                responseId = "r-final"
                            )
                        )
                    )
                }
            }
        }

        val harness = AgentHarness(adapter, ToolRegistry(listOf(plugin)), maxToolCalls = 1)
        val result = harness.run("Q", emptyList(), "Sys")

        assertEquals("Here is the partial answer.", result.answerText)
        assertEquals(4, result.timeline.blocks.size)
        val firstCall = result.timeline.blocks[0] as TurnBlock.ToolCall
        val surplusCall = result.timeline.blocks[1] as TurnBlock.ToolCall
        val synthThinking = result.timeline.blocks[2] as TurnBlock.Thinking
        val synthText = result.timeline.blocks[3] as TurnBlock.Text

        assertEquals(ToolBlockStatus.SUCCESS, firstCall.status)
        assertFalse(firstCall.isError)
        assertEquals(ToolBlockStatus.CANCELLED, surplusCall.status)
        assertTrue(surplusCall.isError)
        assertEquals(AgentHarness.budgetExhaustedResult(1, 1), surplusCall.resultPreview)
        assertEquals("Summarizing what I found.", synthThinking.text)
        assertFalse(synthThinking.isStreaming)
        assertEquals("Here is the partial answer.", synthText.markdown)
        assertFalse(synthText.isStreaming)
    }

    @Test
    fun budgetExhausted_blankFinalSynthesis_populatesFallbackInTimeline() = runBlocking {
        val plugin = FakePlugin("search", "brave_web_search") { call, _ ->
            ToolResult(call.id, call.name, "ok")
        }
        val adapter = StreamingScriptedAdapter { stepIndex, _, tools ->
            flow {
                if (tools.isNotEmpty()) {
                    val call = ToolCall("c0", "brave_web_search", """{"query":"one"}""")
                    emit(LlmStreamEvent.ToolCallDelta(0, "c0", "brave_web_search", """{"query":"one"}"""))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult(null, null, listOf(call), "r$stepIndex")))
                } else {
                    emit(LlmStreamEvent.TextDelta("   "))
                    emit(LlmStreamEvent.StepDone(CompatibleChatStepResult("   ", null, emptyList(), "r-final")))
                }
            }
        }

        val result = AgentHarness(adapter, ToolRegistry(listOf(plugin)), maxToolCalls = 1)
            .run("Q", emptyList(), "Sys")

        assertEquals(AgentHarness.STEP_LIMIT_FALLBACK, result.answerText)
        assertEquals(2, result.timeline.blocks.size)
        val fallbackBlock = result.timeline.blocks[1] as TurnBlock.Text
        assertEquals(AgentHarness.STEP_LIMIT_FALLBACK, fallbackBlock.markdown)
        assertFalse(fallbackBlock.isStreaming)
    }

    @Test
    fun legacyNonStreamingAdapter_usesDefaultStepStreamAndPopulatesTimeline() = runBlocking {
        val plugin = FakePlugin("search", "brave_web_search") { call, _ ->
            ToolResult(call.id, call.name, "search output")
        }
        val adapter = LegacyNonStreamingAdapter { stepIndex ->
            if (stepIndex == 0) {
                ChatStepResult(
                    answerText = "Checking...",
                    reasoningText = "Plan",
                    toolCalls = listOf(ToolCall("c1", "brave_web_search", """{"query":"kotlin"}""")),
                    responseId = "r0"
                )
            } else {
                ChatStepResult(
                    answerText = "Kotlin answer",
                    reasoningText = null,
                    toolCalls = emptyList(),
                    responseId = "r1"
                )
            }
        }

        val updates = mutableListOf<TurnTimeline>()
        val result = AgentHarness(adapter, ToolRegistry(listOf(plugin))).run(
            question = "Kotlin?",
            history = emptyList(),
            systemPrompt = "Sys",
            onTimelineUpdate = { tl, _ -> updates += tl }
        )

        assertEquals("Kotlin answer", result.answerText)
        assertTrue(updates.isNotEmpty())
        assertEquals(4, result.timeline.blocks.size)
        assertEquals("Plan", (result.timeline.blocks[0] as TurnBlock.Thinking).text)
        assertEquals("Checking...", (result.timeline.blocks[1] as TurnBlock.Text).markdown)
        assertEquals(ToolBlockStatus.SUCCESS, (result.timeline.blocks[2] as TurnBlock.ToolCall).status)
        assertEquals("Kotlin answer", (result.timeline.blocks[3] as TurnBlock.Text).markdown)
        assertTrue(result.timeline.blocks.none { (it as? TurnBlock.Thinking)?.isStreaming == true || (it as? TurnBlock.Text)?.isStreaming == true })
    }
}
