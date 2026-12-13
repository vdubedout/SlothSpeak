package com.slothspeak.service

import com.slothspeak.api.ApiException
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.harness.AgentHarness
import com.slothspeak.harness.LlmChatAdapter
import com.slothspeak.harness.SteeringQueue
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolRegistry
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.tools.composeToolSystemPrompt
import com.slothspeak.tools.containsToolTraceDigest

/** Result of one LLM turn (see [LlmTurnExecutor.runTurn]). */
data class LlmStepOutcome(
    val answerText: String,
    val reasoningText: String?,
    val responseId: String,
    /** Reasoning-effort label of the turn ("" when the provider's thinking is off). */
    val effortLabel: String,
    /** Serialised [ToolTraceEntry] list, or null when no tool was used. */
    val toolCallsJson: String?,
    /** Model id of the provider that answered — what gets persisted on the QAPair. */
    val providerModel: String,
    /** Serialised [TurnTimeline], or null when the timeline contains no blocks. */
    val timelineJson: String? = null,
    val timeline: TurnTimeline = TurnTimeline(),
    val wasStopped: Boolean = false
)

/**
 * Status callbacks for one [LlmTurnExecutor.runTurn], invoked in the turn's coroutine
 * context and in order as the turn progresses:
 * [onToolCall] → ([onAwaitingConfirmation]) → [onThinking] → [onToolCall] → …
 *
 * The initial "sending request" status is emitted by the caller before the turn starts;
 * [onThinking] reports the model thinking again once a tool result has been fed back.
 */
interface LlmTurnStatus {
    /** A tool call is about to execute. */
    fun onToolCall(call: ToolCall)

    /** The tool result was fed back and the model is thinking again. */
    fun onThinking()

    /**
     * A plugin needs the user's approval before a sensitive action; suspends until the
     * decision is made. The decision is relayed to the plugin unchanged.
     */
    suspend fun onAwaitingConfirmation(request: ToolConfirmationRequest): ToolConfirmationDecision

    /** Live timeline update emitted during streaming and tool transitions. */
    fun onTimelineUpdate(timeline: TurnTimeline, isBlockTransition: Boolean) {}
}

/** Reasoning-effort label shown while [provider] thinks ("" when thinking is off). */
internal fun effortLabelOf(provider: CompatibleProviderConfig): String =
    if (provider.thinkingEnabled) provider.reasoningEffort else ""

/**
 * The single OpenAI-compatible LLM turn of the pipeline: resolves the active
 * [CompatibleProviderConfig], composes the system prompt (the base prompt plus the
 * tool-safety preamble whenever tool data is or may be in play) and runs the
 * [AgentHarness] with the injected [LlmChatAdapter] factory, tool registry and budget.
 *
 * The turn always goes through the harness: with at least one enabled *and* configured tool
 * plugin, tool calls are executed and fed back until the model answers in text; without
 * tools the harness performs a single tool-less step. The safety preamble is appended only
 * while tools are offered now or the replayed history carries untrusted tool results
 * (issue #15), so tool-less conversations keep the exact prompt the user wrote.
 * Transport/API errors propagate to the caller.
 *
 * Every dependency is a lambda or a plain Kotlin type, so the executor has no Android
 * dependency and is unit-testable with a fake adapter and tool registry.
 */
class LlmTurnExecutor(
    private val activeProvider: () -> CompatibleProviderConfig?,
    private val baseSystemPrompt: () -> String,
    private val toolSafetyPrompt: () -> String,
    private val toolRegistry: ToolRegistry,
    private val maxToolCalls: () -> Int = { AgentHarness.DEFAULT_MAX_TOOL_CALLS },
    private val adapterFactory: (CompatibleProviderConfig) -> LlmChatAdapter,
    /** Diagnostic log sink; the service routes it to logcat. */
    private val log: (String) -> Unit = {}
) {

    /** The active provider, or [ApiException] with a Settings hint when nothing is configured. */
    fun resolveProvider(): CompatibleProviderConfig =
        activeProvider() ?: throw ApiException(NO_MODEL_PROVIDER_MESSAGE, 0, false)

    /**
     * Runs the turn for [questionText] over [history] (`question` to `answer` pairs, oldest
     * first), reporting progress through [status].
     *
     * @throws ApiException when no provider is configured or the request fails
     * @throws kotlinx.coroutines.CancellationException when the caller's scope is cancelled
     */
    suspend fun runTurn(
        questionText: String,
        history: List<Pair<String, String>>,
        status: LlmTurnStatus,
        steeringQueue: SteeringQueue? = null,
        mediaSaver: ((base64Data: String, mimeType: String?) -> String?)? = null
    ): LlmStepOutcome {
        val provider = resolveProvider()
        toolRegistry.prepare()
        val activeTools = toolRegistry.activeTools()
        val systemPrompt = composeToolSystemPrompt(
            basePrompt = baseSystemPrompt(),
            toolSafetyPrompt = toolSafetyPrompt(),
            toolsActive = activeTools.isNotEmpty(),
            historyHasToolData = history.containsToolTraceDigest()
        )
        val effortLabel = effortLabelOf(provider)
        val budget = maxToolCalls()
        log(
            "Running agent harness with tools: ${activeTools.joinToString { it.name }.ifEmpty { "none" }} " +
                "(max $budget calls)"
        )
        val result = AgentHarness(
            adapterFactory(provider),
            toolRegistry,
            maxToolCalls = budget
        ).run(
            question = questionText,
            history = history,
            systemPrompt = systemPrompt,
            confirmationHandler = ToolConfirmationHandler { request -> status.onAwaitingConfirmation(request) },
            onToolCallStart = { call -> status.onToolCall(call) },
            // Back to "Thinking" while the model digests the tool result.
            onToolCallFinish = { status.onThinking() },
            onTimelineUpdate = { timeline, isBlockTransition ->
                status.onTimelineUpdate(timeline, isBlockTransition)
            },
            steeringQueue = steeringQueue,
            mediaSaver = mediaSaver
        )
        return LlmStepOutcome(
            answerText = result.answerText,
            reasoningText = result.reasoningText,
            responseId = result.responseId,
            effortLabel = effortLabel,
            toolCallsJson = result.toolTrace.takeIf { it.isNotEmpty() }?.let { ToolTraceEntry.toJson(it) },
            providerModel = provider.modelId,
            timelineJson = result.timeline.takeIf {
                it.blocks.isNotEmpty() || it.sources.isNotEmpty() || it.media.isNotEmpty() || it.wasStopped
            }?.let { TurnTimeline.toJson(it) },
            timeline = result.timeline,
            wasStopped = result.wasStopped
        )
    }

    companion object {
        /** LLM-step error shown when no OpenAI-compatible provider is configured. */
        const val NO_MODEL_PROVIDER_MESSAGE =
            "No model provider configured. Add an OpenAI-compatible provider in Settings."
    }
}
