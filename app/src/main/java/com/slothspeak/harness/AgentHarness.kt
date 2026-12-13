package com.slothspeak.harness

import com.slothspeak.api.CompatibleChatStepResult
import com.slothspeak.api.LlmStreamEvent
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolDefinition
import com.slothspeak.tools.ToolImagePayload
import com.slothspeak.tools.ToolRegistry
import com.slothspeak.tools.ToolResult
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.tools.plugins.HttpRequestPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.TreeMap

data class AgentResult(
    val answerText: String,
    val reasoningText: String?,
    val responseId: String,
    val toolTrace: List<ToolTraceEntry>,
    val timeline: TurnTimeline = TurnTimeline(),
    val wasStopped: Boolean = false
)

/**
 * Minimal ReAct-style agent loop: ask the LLM, run any tools it requests, feed the results
 * back, repeat until the LLM answers in text or the tool-call budget ([maxToolCalls]) is spent.
 *
 * The budget counts EXECUTED tool calls, not LLM steps: a step that requests three calls
 * costs three. Calls the model requests beyond the remaining budget are not executed —
 * they get an error result so every `tool_call` keeps its paired `role=tool` message — and
 * once the last allowed call has run, a notice tells the model to conclude with what it has
 * before a final text-only synthesis is requested.
 *
 * Tool failures never abort the loop — they are returned to the model as error results so
 * it can recover (retry, pick another tool, or answer anyway). Only cancellation of the
 * caller's scope and LLM/transport errors from [adapter] propagate out of [run].
 */
class AgentHarness(
    private val adapter: LlmChatAdapter,
    private val toolRegistry: ToolRegistry,
    private val maxToolCalls: Int = DEFAULT_MAX_TOOL_CALLS
) {

    /** Budget actually enforced: never below 1 so the loop always makes progress. */
    private val budget = maxToolCalls.coerceAtLeast(1)

    /**
     * @param history previous `(question, answer)` pairs replayed as plain user/assistant turns.
     * @param confirmationHandler optional handler plugins use to ask the user before
     * sensitive side effects (writes, new hosts).
     * @param onToolCallStart invoked before each tool execution.
     * @param onToolCallFinish invoked after each tool execution with its trace entry.
     * @param onTimelineUpdate invoked as the live [TurnTimeline] evolves during streaming and tool runs.
     * @param steeringQueue optional queue coordinating live mid-run steering and graceful stop.
     * @param mediaSaver optional callback to persist base64 tool images (e.g. from MCP tools)
     * into app-private storage, returning a relative path (`media/<convId>/<uuid>.<ext>`) or null.
     */
    suspend fun run(
        question: String,
        history: List<Pair<String, String>>,
        systemPrompt: String,
        confirmationHandler: ToolConfirmationHandler? = null,
        onToolCallStart: (ToolCall) -> Unit = {},
        onToolCallFinish: (ToolTraceEntry) -> Unit = {},
        onTimelineUpdate: (timeline: TurnTimeline, isBlockTransition: Boolean) -> Unit = { _, _ -> },
        steeringQueue: SteeringQueue? = null,
        mediaSaver: ((base64Data: String, mimeType: String?) -> String?)? = null
    ): AgentResult {
        val runContext = currentCoroutineContext()
        val messages = buildInitialMessages(question, history, systemPrompt)
        val activeTools = toolRegistry.activeTools()
        val trace = mutableListOf<ToolTraceEntry>()
        val reasoningParts = mutableListOf<String>()
        val timeline = TimelineBuilder(toolRegistry, onTimelineUpdate)
        var lastResponseId = ""
        var executedCalls = 0
        var stepIndex = 0

        fun applyQueuedSteers(): Boolean {
            val steers = steeringQueue?.drainQueuedSteers().orEmpty()
            if (steers.isEmpty()) return false
            for (steer in steers) {
                timeline.upsertBlock(
                    TurnBlock.Steer(
                        id = steer.id,
                        text = steer.text,
                        timestampMs = steer.timestampMs,
                        status = SteerStatus.APPLIED
                    )
                )
                messages.add(HarnessMessage.User(steer.text))
            }
            timeline.emit(isBlockTransition = true)
            return true
        }

        fun buildStoppedResult(): AgentResult {
            val finalTimeline = timeline.finalizeStopped()
            timeline.emitSnapshot(finalTimeline, isBlockTransition = true)
            return AgentResult(
                answerText = finalTimeline.blocks
                    .filterIsInstance<TurnBlock.Text>()
                    .map { it.markdown }
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n"),
                reasoningText = joinReasoning(reasoningParts),
                responseId = lastResponseId,
                toolTrace = trace,
                timeline = finalTimeline,
                wasStopped = true
            )
        }

        steeringQueue?.setOnSteerQueuedListener { steer ->
            timeline.upsertBlock(
                TurnBlock.Steer(
                    id = steer.id,
                    text = steer.text,
                    timestampMs = steer.timestampMs,
                    status = SteerStatus.QUEUED
                )
            )
            timeline.emit(isBlockTransition = true)
        }

        try {
            // Each round either returns (text answer) or executes at least one call, so at most
            // `budget` rounds run before the loop breaks for the final synthesis.
            while (true) {
                runContext.ensureActive()
                if (steeringQueue?.isGracefulStopRequested() == true) {
                    return buildStoppedResult()
                }
                applyQueuedSteers()

                val stepOutcome = collectStep(stepIndex++, messages, activeTools, timeline, steeringQueue)
                val stepExecution = when (stepOutcome) {
                    is StepOutcome.StoppedMidStream -> {
                        stepOutcome.partialReasoningText?.takeIf { it.isNotBlank() }?.let { reasoningParts.add(it) }
                        return buildStoppedResult()
                    }
                    is StepOutcome.SteeredMidStream -> {
                        stepOutcome.partialReasoningText?.takeIf { it.isNotBlank() }?.let { reasoningParts.add(it) }
                        if (stepOutcome.partialAnswerText.isNotBlank()) {
                            messages.add(HarnessMessage.Assistant(content = stepOutcome.partialAnswerText))
                        }
                        applyQueuedSteers()
                        continue
                    }
                    is StepOutcome.Completed -> stepOutcome.execution
                }

                val step = stepExecution.result
                lastResponseId = step.responseId
                step.reasoningText?.let { reasoningParts.add(it) }

                if (step.toolCalls.isEmpty()) {
                    if (steeringQueue?.hasQueuedSteers() == true) {
                        if (!step.answerText.isNullOrBlank()) {
                            messages.add(HarnessMessage.Assistant(content = step.answerText))
                        }
                        applyQueuedSteers()
                        continue
                    }
                    return AgentResult(
                        answerText = step.answerText.orEmpty(),
                        reasoningText = joinReasoning(reasoningParts),
                        responseId = step.responseId,
                        toolTrace = trace,
                        timeline = timeline.snapshot(finalizeAll = true)
                    )
                }

                if (steeringQueue?.isGracefulStopRequested() == true) {
                    for (blockId in stepExecution.toolBlockIds) {
                        timeline.updateToolBlock(blockId) { block ->
                            block.copy(
                                status = ToolBlockStatus.CANCELLED,
                                isError = true,
                                resultPreview = "Stopped by user."
                            )
                        }
                    }
                    return buildStoppedResult()
                }

                messages.add(HarnessMessage.Assistant(content = step.answerText, toolCalls = step.toolCalls))
                var stepInterruptedBySteering = false

                for ((callIndex, call) in step.toolCalls.withIndex()) {
                    // Cancellation requested while a previous call was running must stop here,
                    // before anything else leaves the device.
                    runContext.ensureActive()
                    val blockId = stepExecution.toolBlockIds[callIndex]

                    if (steeringQueue?.isGracefulStopRequested() == true) {
                        for (remainingIndex in callIndex until step.toolCalls.size) {
                            timeline.updateToolBlock(stepExecution.toolBlockIds[remainingIndex]) { block ->
                                block.copy(
                                    status = ToolBlockStatus.CANCELLED,
                                    isError = true,
                                    resultPreview = "Stopped by user."
                                )
                            }
                        }
                        return buildStoppedResult()
                    }

                    if (stepInterruptedBySteering || steeringQueue?.hasQueuedSteers() == true) {
                        val skippedContent = SKIPPED_DUE_TO_STEER_RESULT
                        timeline.updateToolBlock(blockId) { block ->
                            block.copy(
                                status = ToolBlockStatus.CANCELLED,
                                isError = true,
                                resultPreview = skippedContent
                            )
                        }
                        timeline.emit(isBlockTransition = true)
                        messages.add(
                            HarnessMessage.Tool(
                                toolCallId = call.id,
                                name = call.name,
                                content = skippedContent
                            )
                        )
                        continue
                    }

                    if (executedCalls >= budget) {
                        // Surplus call in a step that already spent the budget: never executed,
                        // but still answered so the tool_call ↔ tool_result pairing stays valid.
                        val exhaustedContent = budgetExhaustedResult(executedCalls, budget)
                        timeline.updateToolBlock(blockId) { block ->
                            block.copy(
                                status = ToolBlockStatus.CANCELLED,
                                isError = true,
                                resultPreview = exhaustedContent.take(RESULT_PREVIEW_CHARS)
                            )
                        }
                        timeline.emit(isBlockTransition = true)
                        messages.add(
                            HarnessMessage.Tool(
                                toolCallId = call.id,
                                name = call.name,
                                content = exhaustedContent
                            )
                        )
                        continue
                    }

                    timeline.updateToolBlock(blockId) { block ->
                        val enrichedMcp = if (block.kind == ToolBlockKind.MCP) {
                            timeline.enrichMcpDetails(call.name, block.mcpDetails)
                        } else {
                            block.mcpDetails
                        }
                        block.copy(
                            status = ToolBlockStatus.RUNNING,
                            mcpDetails = enrichedMcp,
                            displayTitle = deriveToolDisplayTitle(
                                call.name,
                                call.argumentsJson,
                                enrichedMcp,
                                block.httpDetails
                            ),
                            subtitle = deriveToolSubtitle(
                                call.name,
                                call.argumentsJson,
                                enrichedMcp,
                                block.httpDetails
                            )
                        )
                    }
                    timeline.emit(isBlockTransition = true)
                    onToolCallStart(call)

                    var deniedByConfirmation = false
                    val wrappedHandler = confirmationHandler?.let { underlying ->
                        ToolConfirmationHandler { request ->
                            timeline.updateToolBlock(blockId) { block ->
                                val enrichedMcp = enrichMcpFromConfirmation(block, request)
                                val enrichedHttp = enrichHttpFromConfirmation(block, request)
                                block.copy(
                                    status = ToolBlockStatus.AWAITING_APPROVAL,
                                    mcpDetails = enrichedMcp,
                                    httpDetails = enrichedHttp,
                                    displayTitle = deriveToolDisplayTitle(
                                        block.toolName,
                                        block.argumentsJson,
                                        enrichedMcp,
                                        enrichedHttp
                                    ),
                                    subtitle = deriveToolSubtitle(
                                        block.toolName,
                                        block.argumentsJson,
                                        enrichedMcp,
                                        enrichedHttp
                                    )
                                )
                            }
                            timeline.emit(isBlockTransition = true)

                            val decision = underlying.requestConfirmation(request)
                            val isDenied = decision == ToolConfirmationDecision.DENY
                            if (isDenied) {
                                deniedByConfirmation = true
                            }
                            timeline.updateToolBlock(blockId) { block ->
                                block.copy(
                                    status = if (isDenied) ToolBlockStatus.CANCELLED else ToolBlockStatus.RUNNING,
                                    isError = isDenied
                                )
                            }
                            timeline.emit(isBlockTransition = true)
                            decision
                        }
                    }

                    val startNanos = System.nanoTime()
                    var toolResult: ToolResult? = null
                    var stoppedGracefully = false
                    var interruptedBySteering = false

                    try {
                        toolResult = coroutineScope {
                            val toolDeferred = async(start = CoroutineStart.LAZY) {
                                toolRegistry.execute(call, wrappedHandler)
                            }
                            steeringQueue?.registerToolAbort {
                                toolDeferred.cancel(ToolInterruptOrStopCancellation())
                            }
                            if (steeringQueue != null &&
                                (steeringQueue.isGracefulStopRequested() || steeringQueue.isToolInterruptRequested())
                            ) {
                                toolDeferred.cancel(ToolInterruptOrStopCancellation())
                            } else {
                                toolDeferred.start()
                            }
                            toolDeferred.await()
                        }
                    } catch (e: CancellationException) {
                        runContext.ensureActive()
                        val gracefulStop = steeringQueue?.isGracefulStopRequested() == true
                        val toolInterrupt =
                            steeringQueue?.consumeToolInterrupt() == true || e is ToolInterruptOrStopCancellation
                        if (!gracefulStop && !toolInterrupt) {
                            throw e
                        }
                        stoppedGracefully = gracefulStop
                        interruptedBySteering = !gracefulStop && toolInterrupt
                    } finally {
                        steeringQueue?.clearToolAbort()
                    }
                    val durationMs = ((System.nanoTime() - startNanos) / NANOS_PER_MILLIS).coerceAtLeast(0L)

                    val stopRequestedAfterReturn = steeringQueue?.isGracefulStopRequested() == true
                    val interruptRequestedAfterReturn = steeringQueue?.consumeToolInterrupt() == true

                    if (stoppedGracefully || (stopRequestedAfterReturn && (toolResult == null || deniedByConfirmation))) {
                        timeline.updateToolBlock(blockId) { block ->
                            block.copy(
                                status = ToolBlockStatus.CANCELLED,
                                durationMs = durationMs,
                                resultPreview = "Stopped by user.",
                                isError = true
                            )
                        }
                        for (remainingIndex in (callIndex + 1) until step.toolCalls.size) {
                            timeline.updateToolBlock(stepExecution.toolBlockIds[remainingIndex]) { block ->
                                block.copy(
                                    status = ToolBlockStatus.CANCELLED,
                                    isError = true,
                                    resultPreview = "Stopped by user."
                                )
                            }
                        }
                        return buildStoppedResult()
                    }

                    if (interruptedBySteering || (interruptRequestedAfterReturn && (toolResult == null || deniedByConfirmation))) {
                        stepInterruptedBySteering = true
                        val preview = "Interrupted by user."
                        timeline.updateToolBlock(blockId) { block ->
                            block.copy(
                                status = ToolBlockStatus.CANCELLED,
                                durationMs = durationMs,
                                resultPreview = preview,
                                isError = true
                            )
                        }
                        timeline.emit(isBlockTransition = true)
                        val entry = ToolTraceEntry(
                            name = call.name,
                            argumentsJson = call.argumentsJson,
                            resultPreview = preview,
                            isError = true,
                            durationMs = durationMs
                        )
                        trace.add(entry)
                        onToolCallFinish(entry)
                        executedCalls++
                        messages.add(
                            HarnessMessage.Tool(
                                toolCallId = call.id,
                                name = call.name,
                                content = TOOL_INTERRUPTED_RESULT
                            )
                        )
                        continue
                    }

                    val resolvedToolResult = requireNotNull(toolResult)
                    val finalStatus = when {
                        deniedByConfirmation && resolvedToolResult.isError -> ToolBlockStatus.CANCELLED
                        resolvedToolResult.isError -> ToolBlockStatus.ERROR
                        else -> ToolBlockStatus.SUCCESS
                    }
                    timeline.recordFullToolResult(blockId, resolvedToolResult.content)
                    timeline.updateToolBlock(blockId) { block ->
                        val updatedHttp = if (block.kind == ToolBlockKind.HTTP) {
                            parseHttpResponseDetails(block.httpDetails, block.argumentsJson, resolvedToolResult.content)
                        } else {
                            block.httpDetails
                        }
                        block.copy(
                            status = finalStatus,
                            durationMs = durationMs,
                            resultPreview = resolvedToolResult.content.take(RESULT_PREVIEW_CHARS),
                            httpDetails = updatedHttp,
                            isError = resolvedToolResult.isError
                        )
                    }
                    if (resolvedToolResult.images.isNotEmpty() && mediaSaver != null) {
                        val toolTitle = (timeline.getBlock(blockId) as? TurnBlock.ToolCall)
                            ?.displayTitle
                            ?.takeIf { it.isNotBlank() }
                            ?: call.name
                        val savedMedia = saveToolImages(
                            images = resolvedToolResult.images,
                            blockId = blockId,
                            callId = call.id,
                            toolTitle = toolTitle,
                            mediaSaver = mediaSaver
                        )
                        if (savedMedia.isNotEmpty()) {
                            timeline.addMedia(savedMedia)
                        }
                    }
                    timeline.refreshSources()
                    timeline.emit(isBlockTransition = true)

                    val entry = ToolTraceEntry(
                        name = call.name,
                        argumentsJson = call.argumentsJson,
                        resultPreview = resolvedToolResult.content.take(RESULT_PREVIEW_CHARS),
                        isError = resolvedToolResult.isError,
                        durationMs = durationMs
                    )
                    trace.add(entry)
                    onToolCallFinish(entry)
                    executedCalls++

                    messages.add(
                        HarnessMessage.Tool(
                            toolCallId = resolvedToolResult.toolCallId,
                            name = resolvedToolResult.name,
                            content = resolvedToolResult.content
                        )
                    )
                }

                if (steeringQueue?.isGracefulStopRequested() == true) {
                    return buildStoppedResult()
                }
                applyQueuedSteers()

                if (executedCalls >= budget) {
                    // The last allowed call has run: tell the model to wrap up before the
                    // text-only synthesis below.
                    messages.add(HarnessMessage.User(lastToolCallNotice(executedCalls, budget)))
                    break
                }
            }

            // The model is still requesting tools after the budget is spent: ask for a text-only
            // synthesis. Adapter failures (network/API errors) propagate; only a blank answer
            // falls back.
            while (true) {
                runContext.ensureActive()
                if (steeringQueue?.isGracefulStopRequested() == true) {
                    return buildStoppedResult()
                }
                applyQueuedSteers()
                val currentStepIndex = stepIndex++
                when (val finalOutcome = collectStep(currentStepIndex, messages, emptyList(), timeline, steeringQueue)) {
                    is StepOutcome.StoppedMidStream -> {
                        finalOutcome.partialReasoningText?.takeIf { it.isNotBlank() }?.let { reasoningParts.add(it) }
                        return buildStoppedResult()
                    }
                    is StepOutcome.SteeredMidStream -> {
                        finalOutcome.partialReasoningText?.takeIf { it.isNotBlank() }?.let { reasoningParts.add(it) }
                        if (finalOutcome.partialAnswerText.isNotBlank()) {
                            messages.add(HarnessMessage.Assistant(content = finalOutcome.partialAnswerText))
                        }
                        applyQueuedSteers()
                    }
                    is StepOutcome.Completed -> {
                        val finalStep = finalOutcome.execution.result
                        lastResponseId = finalStep.responseId
                        finalStep.reasoningText?.let { reasoningParts.add(it) }
                        if (steeringQueue?.hasQueuedSteers() == true) {
                            if (!finalStep.answerText.isNullOrBlank()) {
                                messages.add(HarnessMessage.Assistant(content = finalStep.answerText))
                            }
                            applyQueuedSteers()
                            continue
                        }
                        val answerText = finalStep.answerText?.takeIf { it.isNotBlank() } ?: STEP_LIMIT_FALLBACK
                        if (finalStep.answerText.isNullOrBlank()) {
                            timeline.upsertBlock(
                                TurnBlock.Text(
                                    id = "step_${currentStepIndex}_text",
                                    markdown = answerText,
                                    isStreaming = false
                                )
                            )
                            timeline.emit(isBlockTransition = true)
                        }
                        return AgentResult(
                            answerText = answerText,
                            reasoningText = joinReasoning(reasoningParts),
                            responseId = finalStep.responseId.ifBlank { lastResponseId },
                            toolTrace = trace,
                            timeline = timeline.snapshot(finalizeAll = true)
                        )
                    }
                }
            }
        } finally {
            steeringQueue?.setOnSteerQueuedListener(null)
            steeringQueue?.clearStreamAbort()
            steeringQueue?.clearToolAbort()
        }
    }

    private suspend fun collectStep(
        stepIndex: Int,
        messages: List<HarnessMessage>,
        tools: List<ToolDefinition>,
        timeline: TimelineBuilder,
        steeringQueue: SteeringQueue?
    ): StepOutcome {
        val parentContext = currentCoroutineContext()
        val thinkingId = "step_${stepIndex}_thinking"
        val textId = "step_${stepIndex}_text"
        var thinkingStartNanos: Long? = null
        val thinkingText = StringBuilder()
        val answerText = StringBuilder()
        val toolCallsByDeltaIndex = TreeMap<Int, PendingToolCall>()
        val toolBlockIds = mutableListOf<String>()
        var result: CompatibleChatStepResult? = null

        fun finalizeThinkingIfStreaming() {
            val current = timeline.getBlock(thinkingId) as? TurnBlock.Thinking ?: return
            if (!current.isStreaming) return
            val elapsedMs = thinkingStartNanos?.let {
                ((System.nanoTime() - it) / NANOS_PER_MILLIS).coerceAtLeast(0L)
            } ?: current.durationMs
            timeline.upsertBlock(current.copy(durationMs = elapsedMs, isStreaming = false))
        }

        fun finalizeTextIfStreaming() {
            val current = timeline.getBlock(textId) as? TurnBlock.Text ?: return
            if (!current.isStreaming) return
            timeline.upsertBlock(current.copy(isStreaming = false))
        }

        try {
            coroutineScope {
                val stepDeferred = async(start = CoroutineStart.LAZY) {
                    adapter.stepStream(messages, tools).collect { event ->
                        currentCoroutineContext().ensureActive()
                        when (event) {
                            is LlmStreamEvent.ReasoningDelta -> {
                                finalizeTextIfStreaming()
                                val isNewBlock = !timeline.contains(thinkingId)
                                if (thinkingStartNanos == null) {
                                    thinkingStartNanos = System.nanoTime()
                                }
                                thinkingText.append(event.text)
                                val elapsedMs = ((System.nanoTime() - thinkingStartNanos!!) / NANOS_PER_MILLIS).coerceAtLeast(0L)
                                timeline.upsertBlock(
                                    TurnBlock.Thinking(
                                        id = thinkingId,
                                        text = thinkingText.toString(),
                                        durationMs = elapsedMs,
                                        isStreaming = true
                                    )
                                )
                                timeline.emit(isBlockTransition = isNewBlock)
                            }

                            is LlmStreamEvent.TextDelta -> {
                                finalizeThinkingIfStreaming()
                                val isNewBlock = !timeline.contains(textId)
                                answerText.append(event.text)
                                timeline.upsertBlock(
                                    TurnBlock.Text(
                                        id = textId,
                                        markdown = answerText.toString(),
                                        isStreaming = true
                                    )
                                )
                                timeline.emit(isBlockTransition = isNewBlock)
                            }

                            is LlmStreamEvent.ToolCallDelta -> {
                                finalizeThinkingIfStreaming()
                                finalizeTextIfStreaming()
                                val blockId = "step_${stepIndex}_tool_${event.index}"
                                val isNewBlock = event.index !in toolCallsByDeltaIndex
                                val pending = toolCallsByDeltaIndex.getOrPut(event.index) {
                                    PendingToolCall(deltaIndex = event.index, blockId = blockId)
                                }
                                if (!event.id.isNullOrBlank() && pending.callId.isNullOrBlank()) {
                                    pending.callId = event.id
                                }
                                if (event.name != null) {
                                    pending.name.append(event.name)
                                }
                                if (event.argumentsFragment != null) {
                                    pending.args.append(event.argumentsFragment)
                                }

                                val toolName = pending.name.toString()
                                val argsJson = pending.args.toString()
                                val kind = classifyToolKind(toolName)
                                val mcpDetails = if (kind == ToolBlockKind.MCP) timeline.enrichMcpDetails(toolName) else null
                                val httpDetails = if (kind == ToolBlockKind.HTTP) deriveHttpCallDetails(argsJson) else null
                                timeline.upsertBlock(
                                    TurnBlock.ToolCall(
                                        id = pending.blockId,
                                        callId = pending.callId ?: pending.blockId,
                                        toolName = toolName,
                                        kind = kind,
                                        displayTitle = deriveToolDisplayTitle(toolName, argsJson, mcpDetails, httpDetails),
                                        subtitle = deriveToolSubtitle(toolName, argsJson, mcpDetails, httpDetails),
                                        argumentsJson = argsJson,
                                        status = ToolBlockStatus.PREPARING,
                                        httpDetails = httpDetails,
                                        mcpDetails = mcpDetails
                                    )
                                )
                                timeline.emit(isBlockTransition = isNewBlock)
                            }

                            is LlmStreamEvent.StepDone -> {
                                val stepResult = event.result
                                result = stepResult
                                finalizeThinkingIfStreaming()
                                finalizeTextIfStreaming()

                                if (timeline.contains(thinkingId)) {
                                    if (thinkingText.toString().isBlank() && stepResult.reasoningText.isNullOrBlank()) {
                                        timeline.removeBlock(thinkingId)
                                    }
                                } else if (!stepResult.reasoningText.isNullOrBlank()) {
                                    timeline.upsertBlock(
                                        TurnBlock.Thinking(
                                            id = thinkingId,
                                            text = stepResult.reasoningText,
                                            durationMs = 0L,
                                            isStreaming = false
                                        )
                                    )
                                }

                                if (timeline.contains(textId)) {
                                    if (answerText.toString().isBlank() && stepResult.answerText.isNullOrBlank()) {
                                        timeline.removeBlock(textId)
                                    }
                                } else if (!stepResult.answerText.isNullOrBlank()) {
                                    timeline.upsertBlock(
                                        TurnBlock.Text(
                                            id = textId,
                                            markdown = stepResult.answerText,
                                            isStreaming = false
                                        )
                                    )
                                }

                                val pendingList = toolCallsByDeltaIndex.values.toList()
                                toolBlockIds.clear()
                                stepResult.toolCalls.forEachIndexed { callIndex, call ->
                                    val pending = toolCallsByDeltaIndex[callIndex] ?: pendingList.getOrNull(callIndex)
                                    val blockId = pending?.blockId ?: "step_${stepIndex}_tool_${callIndex}"
                                    val kind = classifyToolKind(call.name)
                                    val mcpDetails = if (kind == ToolBlockKind.MCP) timeline.enrichMcpDetails(call.name) else null
                                    val httpDetails = if (kind == ToolBlockKind.HTTP) deriveHttpCallDetails(call.argumentsJson) else null
                                    timeline.upsertBlock(
                                        TurnBlock.ToolCall(
                                            id = blockId,
                                            callId = call.id,
                                            toolName = call.name,
                                            kind = kind,
                                            displayTitle = deriveToolDisplayTitle(call.name, call.argumentsJson, mcpDetails, httpDetails),
                                            subtitle = deriveToolSubtitle(call.name, call.argumentsJson, mcpDetails, httpDetails),
                                            argumentsJson = call.argumentsJson,
                                            status = ToolBlockStatus.PREPARING,
                                            httpDetails = httpDetails,
                                            mcpDetails = mcpDetails
                                        )
                                    )
                                    toolBlockIds.add(blockId)
                                }

                                timeline.refreshSources()
                                timeline.emit(isBlockTransition = true)
                            }
                        }
                    }
                }
                steeringQueue?.registerStreamAbort {
                    stepDeferred.cancel(StreamSteerOrStopCancellation())
                }
                if (steeringQueue != null && (steeringQueue.isGracefulStopRequested() || steeringQueue.hasQueuedSteers())) {
                    stepDeferred.cancel(StreamSteerOrStopCancellation())
                } else {
                    stepDeferred.start()
                }
                stepDeferred.await()
            }
        } catch (e: CancellationException) {
            parentContext.ensureActive()
            val gracefulStop = steeringQueue?.isGracefulStopRequested() == true
            val hasSteers = steeringQueue?.hasQueuedSteers() == true
            if (!gracefulStop && !hasSteers && e !is StreamSteerOrStopCancellation) {
                throw e
            }
            finalizeThinkingIfStreaming()
            finalizeTextIfStreaming()
            if (timeline.contains(thinkingId) && thinkingText.toString().isBlank()) {
                timeline.removeBlock(thinkingId)
            }
            if (timeline.contains(textId) && answerText.toString().isBlank()) {
                timeline.removeBlock(textId)
            }
            for (pending in toolCallsByDeltaIndex.values) {
                timeline.removeBlock(pending.blockId)
            }
            val partialReasoning = thinkingText.toString().takeIf { it.isNotBlank() }
            return if (gracefulStop) {
                StepOutcome.StoppedMidStream(partialReasoningText = partialReasoning)
            } else {
                StepOutcome.SteeredMidStream(
                    partialAnswerText = answerText.toString(),
                    partialReasoningText = partialReasoning
                )
            }
        } finally {
            steeringQueue?.clearStreamAbort()
        }

        val resolvedResult = result ?: throw IllegalStateException("LLM stream ended without StepDone")
        return StepOutcome.Completed(StepExecution(result = resolvedResult, toolBlockIds = toolBlockIds))
    }

    private suspend fun saveToolImages(
        images: List<ToolImagePayload>,
        blockId: String,
        callId: String,
        toolTitle: String,
        mediaSaver: (base64Data: String, mimeType: String?) -> String?
    ): List<MediaAttachment> {
        val saved = mutableListOf<MediaAttachment>()
        val multiple = images.size > 1
        for ((index, image) in images.withIndex()) {
            currentCoroutineContext().ensureActive()
            val relativePath = try {
                withContext(Dispatchers.IO) {
                    mediaSaver(image.base64Data, image.mimeType)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }?.takeIf { it.isNotBlank() } ?: continue

            val altText = if (multiple) {
                "Image ${index + 1} from $toolTitle"
            } else {
                "Image from $toolTitle"
            }
            saved.add(
                MediaAttachment(
                    id = "${blockId}_img_$index",
                    kind = MediaKind.LOCAL_FILE_IMAGE,
                    uri = relativePath,
                    altText = altText,
                    sourceToolCallId = callId
                )
            )
        }
        return saved
    }

    private fun enrichMcpFromConfirmation(
        block: TurnBlock.ToolCall,
        request: ToolConfirmationRequest
    ): McpCallDetails? {
        if (block.kind != ToolBlockKind.MCP && request.kind != ToolConfirmationKind.MCP_TOOL) {
            return block.mcpDetails
        }
        return deriveMcpCallDetails(
            toolName = block.toolName,
            serverName = request.mcpServerName ?: block.mcpDetails?.serverName,
            rawToolName = request.mcpRawToolName ?: block.mcpDetails?.rawToolName,
            readOnlyHint = request.mcpReadOnlyHint ?: block.mcpDetails?.readOnlyHint,
            destructiveHint = request.mcpDestructiveHint ?: block.mcpDetails?.destructiveHint
        )
    }

    private fun enrichHttpFromConfirmation(
        block: TurnBlock.ToolCall,
        request: ToolConfirmationRequest
    ): HttpCallDetails? {
        val isHttpConfirmation = block.kind == ToolBlockKind.HTTP ||
            (request.kind == ToolConfirmationKind.HTTP_WRITE &&
                (request.method.isNotBlank() || request.url.isNotBlank()))
        if (!isHttpConfirmation) return block.httpDetails

        val base = block.httpDetails ?: deriveHttpCallDetails(block.argumentsJson)
        val sanitizedRequestHeaders = sanitizeHeaders(request.headers)
        val method = request.method.takeIf { it.isNotBlank() } ?: base?.method ?: "GET"
        val url = request.url.takeIf { it.isNotBlank() } ?: base?.url.orEmpty()
        val bodyPreview = request.bodyPreview?.takeIf { it.isNotBlank() } ?: base?.requestBodyPreview
        return HttpCallDetails(
            method = method,
            url = url,
            statusCode = base?.statusCode,
            contentType = base?.contentType,
            responseSizeBytes = base?.responseSizeBytes,
            sanitizedHeaders = if (sanitizedRequestHeaders.isNotEmpty()) {
                sanitizedRequestHeaders
            } else {
                sanitizeHeaders(base?.sanitizedHeaders.orEmpty())
            },
            requestBodyPreview = bodyPreview,
            responseBodyPreview = base?.responseBodyPreview
        )
    }

    private fun parseHttpResponseDetails(
        existing: HttpCallDetails?,
        argumentsJson: String,
        resultContent: String
    ): HttpCallDetails? {
        val base = existing ?: deriveHttpCallDetails(argumentsJson) ?: return null
        val sanitizedBaseHeaders = sanitizeHeaders(base.sanitizedHeaders)
        val headerEnd = resultContent.indexOf("\n\n")
        val headerSection = if (headerEnd >= 0) resultContent.substring(0, headerEnd) else resultContent
        val bodySection = if (headerEnd >= 0) resultContent.substring(headerEnd + 2) else null
        val lines = headerSection.lines()
        val firstLine = lines.firstOrNull()?.trim().orEmpty()
        val statusMatch = HTTP_STATUS_LINE_REGEX.matchEntire(firstLine)
            ?: return base.copy(sanitizedHeaders = sanitizedBaseHeaders)

        val statusCode = statusMatch.groupValues[1].toIntOrNull()
        val contentType = lines.drop(1)
            .firstOrNull { it.startsWith("Content-Type:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.ifBlank { null }
        val responseBodyPreview = bodySection
            ?.takeIf { it.isNotEmpty() }
            ?.take(HttpRequestPlugin.MAX_BODY_PREVIEW_CHARS)
        val responseSizeBytes = bodySection?.toByteArray(Charsets.UTF_8)?.size?.toLong()

        return base.copy(
            statusCode = statusCode,
            contentType = contentType ?: base.contentType,
            responseSizeBytes = responseSizeBytes ?: base.responseSizeBytes,
            sanitizedHeaders = sanitizedBaseHeaders,
            responseBodyPreview = responseBodyPreview ?: base.responseBodyPreview
        )
    }

    private sealed class StepOutcome {
        data class Completed(val execution: StepExecution) : StepOutcome()
        data class SteeredMidStream(
            val partialAnswerText: String,
            val partialReasoningText: String?
        ) : StepOutcome()
        data class StoppedMidStream(val partialReasoningText: String?) : StepOutcome()
    }

    private class StreamSteerOrStopCancellation :
        CancellationException("Stream interrupted by user steering or stop")

    private class ToolInterruptOrStopCancellation :
        CancellationException("Tool interrupted by user steering or stop")

    private class PendingToolCall(
        val deltaIndex: Int,
        val blockId: String,
        var callId: String? = null,
        val name: StringBuilder = StringBuilder(),
        val args: StringBuilder = StringBuilder()
    )

    private class StepExecution(
        val result: CompatibleChatStepResult,
        val toolBlockIds: List<String>
    )

    private class TimelineBuilder(
        private val toolRegistry: ToolRegistry,
        private val onUpdate: (TurnTimeline, Boolean) -> Unit
    ) {
        private val lock = Any()
        private val blocks = mutableListOf<TurnBlock>()
        private val blockIndexById = HashMap<String, Int>()
        private val fullToolResultsByBlockId = HashMap<String, String>()
        private val media = mutableListOf<MediaAttachment>()
        private var cachedSources: List<SourceItem> = emptyList()
        private var wasStopped = false

        fun contains(id: String): Boolean = synchronized(lock) { id in blockIndexById }

        fun getBlock(id: String): TurnBlock? = synchronized(lock) {
            blockIndexById[id]?.let { blocks[it] }
        }

        fun upsertBlock(block: TurnBlock) {
            synchronized(lock) {
                val existingIdx = blockIndexById[block.id]
                if (existingIdx != null) {
                    blocks[existingIdx] = block
                } else {
                    blockIndexById[block.id] = blocks.size
                    blocks.add(block)
                }
            }
        }

        fun removeBlock(id: String) {
            synchronized(lock) {
                val idx = blockIndexById.remove(id) ?: return
                fullToolResultsByBlockId.remove(id)
                blocks.removeAt(idx)
                for (i in idx until blocks.size) {
                    blockIndexById[blocks[i].id] = i
                }
            }
        }

        fun updateToolBlock(id: String, transform: (TurnBlock.ToolCall) -> TurnBlock.ToolCall) {
            synchronized(lock) {
                val idx = blockIndexById[id] ?: return
                val existing = blocks[idx] as? TurnBlock.ToolCall ?: return
                blocks[idx] = transform(existing)
            }
        }

        fun recordFullToolResult(blockId: String, content: String) {
            synchronized(lock) {
                fullToolResultsByBlockId[blockId] = content
            }
        }

        fun addMedia(attachments: List<MediaAttachment>) {
            if (attachments.isEmpty()) return
            synchronized(lock) {
                media.addAll(attachments)
            }
        }

        fun refreshSources() {
            synchronized(lock) {
                cachedSources = computeSourcesLocked(blocks)
            }
        }

        private fun computeSourcesLocked(currentBlocks: List<TurnBlock>): List<SourceItem> {
            val blocksForExtraction = currentBlocks.map { block ->
                if (block is TurnBlock.ToolCall) {
                    val fullResult = fullToolResultsByBlockId[block.id]
                    if (fullResult != null && fullResult.length > block.resultPreview.length) {
                        block.copy(resultPreview = fullResult)
                    } else {
                        block
                    }
                } else {
                    block
                }
            }
            return SourceExtractor.extract(blocksForExtraction)
        }

        fun enrichMcpDetails(toolName: String, existing: McpCallDetails? = null): McpCallDetails? {
            val meta = toolRegistry.lookupMcpToolMetadata(toolName)
            return deriveMcpCallDetails(
                toolName = toolName,
                serverName = meta?.serverName ?: existing?.serverName,
                rawToolName = meta?.rawToolName ?: existing?.rawToolName,
                readOnlyHint = meta?.readOnlyHint ?: existing?.readOnlyHint,
                destructiveHint = meta?.destructiveHint ?: existing?.destructiveHint
            )
        }

        fun snapshot(finalizeAll: Boolean = false): TurnTimeline = synchronized(lock) {
            if (!finalizeAll) {
                return@synchronized TurnTimeline(
                    blocks = blocks.toList(),
                    sources = cachedSources,
                    media = media.toList(),
                    wasStopped = wasStopped
                )
            }
            val finalized = blocks.map { block ->
                when (block) {
                    is TurnBlock.Thinking -> if (block.isStreaming) block.copy(isStreaming = false) else block
                    is TurnBlock.Text -> if (block.isStreaming) block.copy(isStreaming = false) else block
                    is TurnBlock.ToolCall, is TurnBlock.Steer -> block
                }
            }
            val sources = computeSourcesLocked(finalized)
            cachedSources = sources
            TurnTimeline(
                blocks = finalized,
                sources = sources,
                media = media.toList(),
                wasStopped = wasStopped
            )
        }

        fun finalizeStopped(): TurnTimeline = synchronized(lock) {
            for (i in blocks.indices) {
                blocks[i] = when (val block = blocks[i]) {
                    is TurnBlock.Thinking -> if (block.isStreaming) block.copy(isStreaming = false) else block
                    is TurnBlock.Text -> if (block.isStreaming) block.copy(isStreaming = false) else block
                    is TurnBlock.ToolCall -> when (block.status) {
                        ToolBlockStatus.PREPARING,
                        ToolBlockStatus.RUNNING,
                        ToolBlockStatus.AWAITING_APPROVAL -> block.copy(
                            status = ToolBlockStatus.CANCELLED,
                            isError = true,
                            resultPreview = block.resultPreview.ifBlank { "Stopped by user." }
                        )
                        ToolBlockStatus.SUCCESS,
                        ToolBlockStatus.ERROR,
                        ToolBlockStatus.CANCELLED -> block
                    }
                    is TurnBlock.Steer -> if (block.status == SteerStatus.QUEUED) {
                        block.copy(status = SteerStatus.CANCELLED)
                    } else {
                        block
                    }
                }
            }
            wasStopped = true
            val sources = computeSourcesLocked(blocks)
            cachedSources = sources
            TurnTimeline(
                blocks = blocks.toList(),
                sources = sources,
                media = media.toList(),
                wasStopped = true
            )
        }

        fun emit(isBlockTransition: Boolean) {
            val current = snapshot(finalizeAll = false)
            onUpdate(current, isBlockTransition)
        }

        fun emitSnapshot(timeline: TurnTimeline, isBlockTransition: Boolean) {
            onUpdate(timeline, isBlockTransition)
        }
    }

    private fun buildInitialMessages(
        question: String,
        history: List<Pair<String, String>>,
        systemPrompt: String
    ): MutableList<HarnessMessage> {
        val messages = mutableListOf<HarnessMessage>(HarnessMessage.System(systemPrompt))
        for ((prevQuestion, prevAnswer) in history) {
            messages.add(HarnessMessage.User(prevQuestion))
            messages.add(HarnessMessage.Assistant(prevAnswer))
        }
        messages.add(HarnessMessage.User(question))
        return messages
    }

    /** Joins per-step reasoning with a blank line between them; null when there is none. */
    private fun joinReasoning(parts: List<String>): String? {
        return parts.map { it.trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
            .ifBlank { null }
    }

    companion object {
        /** Default per-prompt tool-call budget (issue #13). */
        const val DEFAULT_MAX_TOOL_CALLS = 15
        const val RESULT_PREVIEW_CHARS = 500
        private const val NANOS_PER_MILLIS = 1_000_000L
        private val HTTP_STATUS_LINE_REGEX = Regex("^HTTP\\s+(\\d{3})(?:\\s+.*)?$")
        const val STEP_LIMIT_FALLBACK =
            "I ran out of tool calls before I could finish answering. Please try again."

        /**
         * Sent as a user turn after the last allowed tool call so the model concludes with
         * the information it already has — and says what is left when more calls would be
         * needed. The user can then send another prompt to get a fresh budget.
         */
        internal fun lastToolCallNotice(executed: Int, budget: Int): String =
            "This was your last available tool call ($executed/$budget). " +
                "Conclude now using the information you already have. " +
                "If completing a specific part of the request would require more tool calls, " +
                "say explicitly what remains and what the user should ask next. " +
                "The user can send another prompt to continue with more tool calls."

        /** Error result returned to the model for a requested call that was not executed. */
        internal fun budgetExhaustedResult(executed: Int, budget: Int): String =
            "Tool call budget exhausted ($executed/$budget): this call was not executed. " +
                "Conclude with the information you already have."

        internal const val SKIPPED_DUE_TO_STEER_RESULT = "Skipped due to user steering."
        internal const val TOOL_INTERRUPTED_RESULT = "Tool execution interrupted by user steering."
    }
}
