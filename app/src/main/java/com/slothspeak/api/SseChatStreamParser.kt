package com.slothspeak.api

import android.util.Log
import com.slothspeak.api.models.ChatCompletionChunk
import com.slothspeak.api.models.ChatDelta
import com.slothspeak.api.models.ChatResponseMessage
import com.slothspeak.api.models.ChatToolCall
import com.slothspeak.api.models.ChatToolCallFunction
import com.slothspeak.api.models.ErrorResponse
import com.slothspeak.data.CompatibleProviderConfig
import com.squareup.moshi.JsonAdapter
import kotlin.random.Random

/**
 * Events emitted by [OpenAiCompatibleClient.streamChatStep] in arrival order.
 *
 * Every delta is emitted exactly as it arrived on the wire (never trimmed or re-chunked); a
 * successful stream always ends with exactly one [StepDone] carrying the fully assembled
 * [CompatibleChatStepResult]. Failures surface as exceptions.
 */
sealed class LlmStreamEvent {
    /** Increment of the model's reasoning / thinking trace (`reasoning_content` or `reasoning`). */
    data class ReasoningDelta(val text: String) : LlmStreamEvent()

    /** Increment of the assistant's visible answer text. */
    data class TextDelta(val text: String) : LlmStreamEvent()

    /**
     * One `tool_calls[]` fragment. [id], [name] and [argumentsFragment] are the fields present
     * on *this* chunk (null when the server omitted them); [index] keys the tool call they
     * belong to. The assembled calls are on [StepDone].
     */
    data class ToolCallDelta(
        val index: Int,
        val id: String?,
        val name: String?,
        val argumentsFragment: String?
    ) : LlmStreamEvent()

    /** Terminal event: the stream completed and the message was assembled. */
    data class StepDone(val result: CompatibleChatStepResult) : LlmStreamEvent()
}

/**
 * Reasoning text of a complete (non-streamed) message: `reasoning_content` (DeepSeek, Z.ai,
 * vLLM, ...) or `reasoning` (OpenRouter and some custom servers). Blank values count as absent.
 */
internal fun ChatResponseMessage.reasoningTextOrNull(): String? =
    reasoningContent?.takeIf { it.isNotBlank() } ?: reasoning?.takeIf { it.isNotBlank() }

/** Same field preference as [reasoningTextOrNull] for stream deltas; chunks are kept verbatim. */
internal fun ChatDelta.reasoningDeltaOrNull(): String? =
    reasoningContent?.takeIf { it.isNotEmpty() } ?: reasoning?.takeIf { it.isNotEmpty() }

/**
 * Incremental `text/event-stream` framer (WHATWG Event-Stream): `data:` lines of an event are
 * joined with `\n` and dispatched by a blank line. Comment lines (`:`) and other fields
 * (`event:`, `id:`, `retry:`) are ignored.
 */
internal class SseEventFramer {
    private val dataLines = mutableListOf<String>()
    private var firstLine = true

    /** Feeds one line without its terminator; returns the payload when an event is dispatched. */
    fun feedLine(rawLine: String): String? {
        val line = if (firstLine) {
            firstLine = false
            rawLine.removePrefix(UTF8_BOM)
        } else {
            rawLine
        }
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(':')) return null

        val colon = line.indexOf(':')
        if (colon < 0) {
            if (line == DATA_FIELD) dataLines.add("")
            return null
        }
        if (line.substring(0, colon) != DATA_FIELD) return null
        val rawValue = line.substring(colon + 1)
        val value = if (rawValue.startsWith(" ")) rawValue.substring(1) else rawValue
        if (dataLines.isEmpty() && value.trim() == DONE_MARKER) {
            // Dispatch the stream terminator on its own: a keep-alive server that omits the
            // blank line after `data: [DONE]` must not hold the reader until the read timeout.
            return DONE_MARKER
        }
        dataLines.add(value)
        return null
    }

    /** Dispatches an event left unterminated at EOF (servers that omit the final blank line). */
    fun finish(): String? = dispatch()

    private fun dispatch(): String? {
        if (dataLines.isEmpty()) return null
        val payload = dataLines.joinToString("\n")
        dataLines.clear()
        return payload
    }

    private companion object {
        const val DATA_FIELD = "data"
        const val DONE_MARKER = "[DONE]"
        const val UTF8_BOM = "\uFEFF"
    }
}

/**
 * Stateful decoder for one streamed Chat Completions response: frames the SSE lines, parses
 * the chunk JSON and accumulates the message. Malformed or keepalive frames are skipped; a
 * stream that carries neither text nor tool calls fails in [buildResult] exactly like the
 * non-streaming path.
 */
internal class ChatChunkStreamDecoder(
    private val provider: CompatibleProviderConfig,
    private val chunkAdapter: JsonAdapter<ChatCompletionChunk>,
    private val errorAdapter: JsonAdapter<ErrorResponse>
) {
    private val framer = SseEventFramer()
    private val accumulator = ChatStreamAccumulator()

    /** True once `data: [DONE]` has been consumed; the caller should stop reading the body. */
    var isDone: Boolean = false
        private set

    /** Feeds one SSE line; returns the events it produced (empty when the line carried none). */
    fun feedLine(line: String): List<LlmStreamEvent> =
        if (isDone) emptyList() else framer.feedLine(line)?.let(::handlePayload).orEmpty()

    /** Dispatches a trailing event left unterminated at EOF. */
    fun finish(): List<LlmStreamEvent> =
        if (isDone) emptyList() else framer.finish()?.let(::handlePayload).orEmpty()

    /** Result at stream completion (`[DONE]` or clean EOF). */
    fun buildResult(): CompatibleChatStepResult = accumulator.buildResult(provider)

    /** Handles one dispatched `data:` payload. */
    private fun handlePayload(payload: String): List<LlmStreamEvent> {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed == DONE_MARKER) {
            isDone = true
            return emptyList()
        }
        val chunk = try {
            chunkAdapter.fromJson(trimmed)
        } catch (e: Exception) {
            // Malformed or non-JSON keepalive frame ("ping", truncated JSON, ...): skip it.
            Log.w(TAG, "Skipping malformed SSE frame from ${provider.displayName}: ${e.javaClass.simpleName}")
            null
        } ?: return emptyList()

        if (chunk.choices.isEmpty() && trimmed.contains("\"error\"")) {
            // Servers report mid-stream failures (overload, content policy, ...) as an error
            // object instead of a chunk. Without this the turn would end as "No text content".
            val errorDetail = try {
                errorAdapter.fromJson(trimmed)?.error
            } catch (_: Exception) {
                null
            }
            if (errorDetail != null) {
                val detail = errorDetail.message?.takeIf { it.isNotBlank() }
                throw ApiException(
                    "${provider.displayName} stream error${detail?.let { ": $it" } ?: "."}",
                    0,
                    true
                )
            }
        }
        return accumulator.accept(chunk)
    }

    private companion object {
        const val TAG = "ChatChunkStreamDecoder"
        const val DONE_MARKER = "[DONE]"
    }
}

/** Per-`index` tool call being reassembled from `tool_calls[]` fragments. */
private class ToolCallAssembly(var id: String? = null) {
    val name = StringBuilder()
    val arguments = StringBuilder()
}

/**
 * Folds [ChatCompletionChunk]s into the text / reasoning / tool-call state of the completed
 * message and produces the [LlmStreamEvent]s for each chunk.
 */
internal class ChatStreamAccumulator {
    private val answer = StringBuilder()
    private val reasoning = StringBuilder()
    private val toolCallsByIndex = sortedMapOf<Int, ToolCallAssembly>()
    private var responseId = ""

    /** Returns the deltas carried by [chunk]; never throws on partial or empty chunks. */
    fun accept(chunk: ChatCompletionChunk): List<LlmStreamEvent> {
        if (responseId.isBlank() && chunk.id.isNotBlank()) responseId = chunk.id
        val delta = chunk.choices.firstOrNull()?.delta ?: return emptyList()
        val events = mutableListOf<LlmStreamEvent>()

        delta.reasoningDeltaOrNull()?.let {
            reasoning.append(it)
            events += LlmStreamEvent.ReasoningDelta(it)
        }
        delta.content?.takeIf { it.isNotEmpty() }?.let {
            answer.append(it)
            events += LlmStreamEvent.TextDelta(it)
        }
        for (call in delta.toolCalls.orEmpty()) {
            val callId = call.id?.takeIf { it.isNotEmpty() }
            val name = call.function?.name?.takeIf { it.isNotEmpty() }
            val arguments = call.function?.arguments?.takeIf { it.isNotEmpty() }
            if (callId == null && name == null && arguments == null) continue

            val assembly = toolCallsByIndex.getOrPut(call.index) { ToolCallAssembly() }
            // `id` arrives on the first fragment (and is omitted on later chunks, or never by
            // some servers): keep the first. `name` and `arguments` append across fragments.
            if (callId != null && assembly.id.isNullOrEmpty()) assembly.id = callId
            if (name != null) assembly.name.append(name)
            if (arguments != null) assembly.arguments.append(arguments)

            events += LlmStreamEvent.ToolCallDelta(call.index, callId, name, arguments)
        }
        return events
    }

    /**
     * Tool calls are materialised in `index` order with the same fallbacks as the
     * non-streaming path (see `ChatToolCall.toToolCall`).
     *
     * @throws ApiException when the stream carried neither text nor tool calls.
     */
    fun buildResult(provider: CompatibleProviderConfig): CompatibleChatStepResult {
        val toolCalls = toolCallsByIndex.entries.map { (index, assembly) ->
            ChatToolCall(
                id = assembly.id.orEmpty(),
                function = ChatToolCallFunction(name = assembly.name.toString(), arguments = assembly.arguments.toString())
            ).toToolCall(index)
        }
        val answerText = answer.toString().takeIf { it.isNotBlank() }
        if (answerText == null && toolCalls.isEmpty()) {
            throw ApiException(
                "No text content found in ${provider.displayName} response",
                0,
                true
            )
        }
        return CompatibleChatStepResult(
            answerText = answerText,
            reasoningText = reasoning.toString().takeIf { it.isNotBlank() },
            toolCalls = toolCalls,
            responseId = responseId.ifBlank { "${provider.id}-${Random.nextLong()}" }
        )
    }
}
