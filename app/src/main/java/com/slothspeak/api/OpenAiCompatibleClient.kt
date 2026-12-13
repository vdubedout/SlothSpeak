package com.slothspeak.api

import android.util.Log
import com.slothspeak.api.models.ChatChoice
import com.slothspeak.api.models.ChatCompletionChunk
import com.slothspeak.api.models.ChatCompletionRequest
import com.slothspeak.api.models.ChatCompletionResponse
import com.slothspeak.api.models.ChatRequestMessage
import com.slothspeak.api.models.ChatTool
import com.slothspeak.api.models.ChatToolCall
import com.slothspeak.api.models.ChatToolCallFunction
import com.slothspeak.api.models.ChatToolFunction
import com.slothspeak.api.models.ErrorResponse
import com.slothspeak.api.models.ThinkingConfig
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolDefinition
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class CompatibleLlmResult(
    val answerText: String,
    val reasoningText: String?,
    val responseId: String
)

/**
 * One Chat Completions round-trip for the agent loop.
 *
 * Exactly one of [answerText] / [toolCalls] is non-empty: a model either answers in text
 * or requests tool calls (in which case [answerText] may still carry a short preface).
 */
data class CompatibleChatStepResult(
    val answerText: String?,
    val reasoningText: String?,
    val toolCalls: List<ToolCall>,
    val responseId: String
)

/**
 * Resolves the API key of a compatible provider by id (null when the provider has no key).
 * Implemented by [CompatibleProviderManager] in production; the indirection keeps the client
 * testable without `EncryptedSharedPreferences`/AndroidKeyStore.
 */
fun interface CompatibleProviderKeyLookup {
    fun providerKey(providerId: String): String?
}

class OpenAiCompatibleClient internal constructor(
    private val providerKeyLookup: CompatibleProviderKeyLookup,
    private val ioDispatcher: CoroutineDispatcher
) {

    constructor(providerKeyLookup: CompatibleProviderKeyLookup) :
        this(providerKeyLookup, Dispatchers.IO)

    constructor(compatibleProviderManager: CompatibleProviderManager) :
        this(compatibleProviderManager::getProviderKey, Dispatchers.IO)

    private val moshi = Moshi.Builder().build()
    private val schemaAdapter: JsonAdapter<Map<String, Any?>> = moshi.adapter(
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    )
    private val requestAdapter: JsonAdapter<ChatCompletionRequest> =
        moshi.adapter(ChatCompletionRequest::class.java)
    private val responseAdapter: JsonAdapter<ChatCompletionResponse> =
        moshi.adapter(ChatCompletionResponse::class.java)
    private val chunkAdapter: JsonAdapter<ChatCompletionChunk> =
        moshi.adapter(ChatCompletionChunk::class.java)
    private val errorAdapter: JsonAdapter<ErrorResponse> =
        moshi.adapter(ErrorResponse::class.java)

    // Shared by concurrent callers: the agent loop of the current turn runs on Dispatchers.IO
    // while SlothSpeakService.launchConversationMemorySummary() summarises the previous turn in
    // the background through this same client. The caches must therefore be concurrent, and
    // computeIfAbsent guarantees each key is built exactly once (getOrPut on a HashMap could
    // corrupt the map or throw ConcurrentModificationException under contention).
    private val httpClientCache = ConcurrentHashMap<String, OkHttpClient>()
    private val serviceCache = ConcurrentHashMap<String, ChatCompletionsService>()

    /** How many Retrofit services [getOrCreateService] has constructed (test-only: proves exactly-once builds). */
    internal val serviceBuildsForTest = AtomicInteger()

    private fun getOrCreateHttpClient(baseUrl: String, apiKey: String?): OkHttpClient {
        val cacheKey = "${baseUrl}_${apiKey ?: ""}"
        return httpClientCache.computeIfAbsent(cacheKey) {
            val authInterceptor = Interceptor { chain ->
                val requestBuilder = chain.request().newBuilder()
                if (!apiKey.isNullOrBlank()) {
                    requestBuilder.addHeader("Authorization", "Bearer $apiKey")
                }
                chain.proceed(requestBuilder.build())
            }

            OkHttpClient.Builder()
                .addInterceptor(authInterceptor)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(1500, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun getOrCreateService(baseUrl: String, apiKey: String?, displayName: String): ChatCompletionsService {
        val httpClient = getOrCreateHttpClient(baseUrl, apiKey)
        val cacheKey = "${baseUrl}_${apiKey ?: ""}"
        return try {
            // computeIfAbsent only records a mapping when the function returns normally, so an
            // invalid base URL (IllegalArgumentException from Retrofit) is never cached and the
            // next call re-validates it.
            serviceCache.computeIfAbsent(cacheKey) {
                serviceBuildsForTest.incrementAndGet()
                Retrofit.Builder()
                    .baseUrl(baseUrl)
                    .client(httpClient)
                    .addConverterFactory(MoshiConverterFactory.create(moshi))
                    .build()
                    .create(ChatCompletionsService::class.java)
            }
        } catch (e: IllegalArgumentException) {
            throw ApiException(
                "Invalid base URL for $displayName. Please check the URL in Settings.",
                0,
                false
            )
        }
    }

    private fun buildThinkingConfig(provider: CompatibleProviderConfig): ThinkingConfig? {
        if (!provider.sendThinkingParams) return null
        return if (provider.thinkingEnabled) {
            ThinkingConfig(type = "enabled")
        } else {
            ThinkingConfig(type = "disabled")
        }
    }

    private fun buildReasoningEffort(provider: CompatibleProviderConfig): String? {
        return if (provider.sendThinkingParams && provider.thinkingEnabled) {
            provider.reasoningEffort
        } else {
            null
        }
    }

    private fun buildRequest(
        provider: CompatibleProviderConfig,
        messages: List<ChatRequestMessage>,
        chatTools: List<ChatTool>?,
        toolChoice: String?,
        stream: Boolean? = null
    ): ChatCompletionRequest {
        return ChatCompletionRequest(
            model = provider.modelId,
            messages = messages,
            thinking = buildThinkingConfig(provider),
            reasoningEffort = buildReasoningEffort(provider),
            maxTokens = provider.maxTokens,
            // Only the streaming path sends `stream = true`; `stream_options` is never sent
            // because some Ollama / vLLM builds reject unknown fields with HTTP 400.
            stream = stream,
            tools = chatTools,
            toolChoice = toolChoice
        )
    }

    private suspend fun executeRequest(
        service: ChatCompletionsService,
        request: ChatCompletionRequest,
        provider: CompatibleProviderConfig
    ): ChatCompletionResponse {
        val response = service.createChatCompletion(request)
        if (response.isSuccessful) {
            return response.body() ?: throw ApiException(
                "Empty response from ${provider.displayName}",
                0,
                false
            )
        }
        val errorBody = response.errorBody()?.string()
        throw parseApiError(response.code(), errorBody, provider.displayName)
    }

    private fun firstChoice(
        body: ChatCompletionResponse,
        provider: CompatibleProviderConfig
    ): ChatChoice {
        return body.choices.firstOrNull()
            ?: throw ApiException(
                "No choices in ${provider.displayName} response",
                0,
                true
            )
    }

    private fun newResponseId(body: ChatCompletionResponse, provider: CompatibleProviderConfig): String {
        return body.id.ifBlank { "${provider.id}-${Random.nextLong()}" }
    }

    /**
     * Single plain chat completion with the user's prompt as-is (no tools): used for
     * the conversation-memory summary. The agent loop goes through [createChatStep].
     */
    suspend fun chat(
        question: String,
        history: List<Pair<String, String>>,
        provider: CompatibleProviderConfig,
        systemPrompt: String
    ): CompatibleLlmResult {
        val baseUrl = normalizeBaseUrl(provider.baseUrl)
        val apiKey = providerKeyLookup.providerKey(provider.id)
        val service = getOrCreateService(baseUrl, apiKey, provider.displayName)

        // Build messages: system prompt first, then history pairs, then current question
        val messages = buildHistoryMessages(question, history, systemPrompt)
        val request = buildRequest(provider, messages, chatTools = null, toolChoice = null)

        val body = executeRequest(service, request, provider)
        val choice = firstChoice(body, provider)
        val answerText = choice.message.content?.takeIf { it.isNotBlank() }
            ?: throw ApiException(
                "No text content found in ${provider.displayName} response",
                0,
                true
            )
        val reasoningText = choice.message.reasoningTextOrNull()

        return CompatibleLlmResult(
            answerText = answerText,
            reasoningText = reasoningText,
            responseId = newResponseId(body, provider)
        )
    }

    /**
     * Single agent-loop step: sends the full message list (including assistant `tool_calls`
     * and `role=tool` results) plus the available [tools]. Unlike [chat], a
     * response with no text but non-empty `tool_calls` is a valid outcome.
     *
     * Request messages never carry `reasoning_content` (see docs/compat-providers.md).
     */
    suspend fun createChatStep(
        messages: List<ChatRequestMessage>,
        tools: List<ToolDefinition>,
        provider: CompatibleProviderConfig
    ): CompatibleChatStepResult {
        val baseUrl = normalizeBaseUrl(provider.baseUrl)
        val apiKey = providerKeyLookup.providerKey(provider.id)
        val service = getOrCreateService(baseUrl, apiKey, provider.displayName)

        val body = executeRequest(service, request(messages, tools, provider), provider)
        return toChatStepResult(body, provider)
    }

    /**
     * Streaming agent-loop step: one `stream = true` Chat Completions request per collection,
     * emitting the answer as it arrives over `text/event-stream` and ending with
     * [LlmStreamEvent.StepDone] (see [LlmStreamEvent] for the event contract).
     *
     * - [CompatibleProviderConfig.streamResponses] disabled: delegates to [createChatStep] and
     *   emits its outcome as synthetic deltas.
     * - The server ignores `stream` and answers `application/json`: the body is parsed like
     *   [createChatStep] and emitted as synthetic deltas.
     * - Cancelling the collector immediately aborts the in-flight OkHttp call and closes the
     *   response body; the [CancellationException] is rethrown unchanged.
     */
    fun streamChatStep(
        messages: List<ChatRequestMessage>,
        tools: List<ToolDefinition>,
        provider: CompatibleProviderConfig
    ): Flow<LlmStreamEvent> = channelFlow {
        if (!provider.streamResponses) {
            sendSyntheticEvents(createChatStep(messages, tools, provider))
            return@channelFlow
        }

        val baseUrl = normalizeBaseUrl(provider.baseUrl)
        val endpointUrl = resolveCompletionsUrl(baseUrl, provider.displayName)
        val apiKey = providerKeyLookup.providerKey(provider.id)
        // Same (baseUrl, apiKey) cache key as the Retrofit path: one OkHttp client per provider
        // carries the Authorization header, the timeouts and the connection pool.
        val httpClient = getOrCreateHttpClient(baseUrl, apiKey)

        val requestJson = requestAdapter.toJson(request(messages, tools, provider, stream = true))
        val httpRequest = Request.Builder()
            .url(endpointUrl)
            .header("Accept", EVENT_STREAM_ACCEPT)
            .header("Content-Type", JSON_CONTENT_TYPE)
            .post(requestJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = httpClient.newCall(httpRequest)

        // Cancellation watcher (as in McpClient): the IO thread below blocks inside OkHttp and
        // cannot cooperate, but this suspended child coroutine is cancelled the instant the
        // collector is, and its finally block aborts the socket, which unblocks the reader.
        val finished = AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) call.cancel()
            }
        }
        try {
            withContext(ioDispatcher) {
                call.execute().use { response -> readStream(response, provider, this@channelFlow) }
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: IOException) {
            // The watcher's call.cancel() surfaces as an IOException from the blocked reader:
            // report it as the cancellation it really is rather than as a transport failure.
            ensureActive()
            throw e
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

    // --- Helpers ---

    /** Cache sizes (http clients, Retrofit services) for the concurrency regression test. */
    internal fun cacheSizesForTest(): Pair<Int, Int> = httpClientCache.size to serviceCache.size

    private fun request(
        messages: List<ChatRequestMessage>,
        tools: List<ToolDefinition>,
        provider: CompatibleProviderConfig,
        stream: Boolean? = null
    ): ChatCompletionRequest {
        val chatTools: List<ChatTool>? = tools.takeIf { it.isNotEmpty() }?.map { it.toChatTool(schemaAdapter) }
        return buildRequest(
            provider = provider,
            messages = messages,
            chatTools = chatTools,
            toolChoice = if (chatTools != null) TOOL_CHOICE_AUTO else null,
            stream = stream
        )
    }

    /** `<baseUrl>chat/completions`, validated the same way as the Retrofit service (clean ApiException). */
    private fun resolveCompletionsUrl(baseUrl: String, displayName: String): HttpUrl {
        val parsed = baseUrl.toHttpUrlOrNull()
        val resolved = if (parsed != null && parsed.pathSegments.lastOrNull() == "") {
            parsed.resolve("chat/completions")
        } else {
            null
        }
        return resolved ?: throw ApiException(
            "Invalid base URL for $displayName. Please check the URL in Settings.",
            0,
            false
        )
    }

    /**
     * Reads one successful streaming response on the IO thread, sending every event to
     * [output] including the terminal [LlmStreamEvent.StepDone].
     */
    private suspend fun readStream(
        response: Response,
        provider: CompatibleProviderConfig,
        output: SendChannel<LlmStreamEvent>
    ) {
        if (!response.isSuccessful) {
            val errorBody = try {
                response.body?.string()
            } catch (_: IOException) {
                null
            }
            throw parseApiError(response.code, errorBody, provider.displayName)
        }
        val body = response.body
            ?: throw ApiException("Empty response from ${provider.displayName}", 0, false)

        val contentType = response.header("Content-Type") ?: body.contentType()?.toString()
        if (contentType.isNullOrBlank() || !contentType.contains(EVENT_STREAM_MEDIA_TYPE, ignoreCase = true)) {
            // The server ignored `stream = true` (or a proxy answered for it).
            Log.d(TAG, "${provider.displayName} returned non-SSE Content-Type; falling back to JSON parsing")
            output.sendSyntheticEvents(parseJsonStep(body.string(), provider))
            return
        }

        val decoder = ChatChunkStreamDecoder(provider, chunkAdapter, errorAdapter)
        val source = body.source()
        while (!decoder.isDone) {
            currentCoroutineContext().ensureActive()
            // readUtf8Line() blocks until a full line arrives and decodes it as UTF-8 in one
            // go, so multi-byte characters split across network packets are never mangled.
            val line = source.readUtf8Line() ?: break // clean EOF without [DONE]
            val events = decoder.feedLine(line)
            for (event in events) output.send(event)
        }
        currentCoroutineContext().ensureActive()
        for (event in decoder.finish()) output.send(event)
        output.send(LlmStreamEvent.StepDone(decoder.buildResult()))
    }

    private fun parseJsonStep(rawJson: String, provider: CompatibleProviderConfig): CompatibleChatStepResult {
        val parsed = try {
            responseAdapter.fromJson(rawJson)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse JSON fallback from ${provider.displayName}: ${e.javaClass.simpleName}")
            throw ApiException(
                "Invalid response from ${provider.displayName}",
                0,
                true
            )
        } ?: throw ApiException(
            "Empty response from ${provider.displayName}",
            0,
            false
        )
        return toChatStepResult(parsed, provider)
    }

    /** Complete-response -> step result, shared by [createChatStep] and the JSON fallback. */
    private fun toChatStepResult(
        body: ChatCompletionResponse,
        provider: CompatibleProviderConfig
    ): CompatibleChatStepResult {
        val message = firstChoice(body, provider).message

        val toolCalls = message.toolCalls.orEmpty().mapIndexed { index, toolCall ->
            toolCall.toToolCall(index)
        }
        val answerText = message.content?.takeIf { it.isNotBlank() }
        if (answerText == null && toolCalls.isEmpty()) {
            throw ApiException(
                "No text content found in ${provider.displayName} response",
                0,
                true
            )
        }

        return CompatibleChatStepResult(
            answerText = answerText,
            reasoningText = message.reasoningTextOrNull(),
            toolCalls = toolCalls,
            responseId = newResponseId(body, provider)
        )
    }

    /**
     * Emits a complete step as one delta per part (reasoning, text, each tool call) followed by
     * [LlmStreamEvent.StepDone], so non-streamed results reach the collector through the same
     * event stream as incremental ones.
     */
    private suspend fun SendChannel<LlmStreamEvent>.sendSyntheticEvents(result: CompatibleChatStepResult) {
        result.reasoningText?.let { send(LlmStreamEvent.ReasoningDelta(it)) }
        result.answerText?.let { send(LlmStreamEvent.TextDelta(it)) }
        result.toolCalls.forEachIndexed { index, toolCall ->
            send(
                LlmStreamEvent.ToolCallDelta(
                    index = index,
                    id = toolCall.id,
                    name = toolCall.name,
                    argumentsFragment = toolCall.argumentsJson
                )
            )
        }
        send(LlmStreamEvent.StepDone(result))
    }

    private fun buildHistoryMessages(
        question: String,
        history: List<Pair<String, String>>,
        systemPrompt: String
    ): List<ChatRequestMessage> {
        val messages = mutableListOf<ChatRequestMessage>()
        messages.add(ChatRequestMessage(role = "system", content = systemPrompt))

        for ((prevQuestion, prevAnswer) in history) {
            messages.add(ChatRequestMessage(role = "user", content = prevQuestion))
            messages.add(ChatRequestMessage(role = "assistant", content = prevAnswer))
        }

        messages.add(ChatRequestMessage(role = "user", content = question))
        return messages
    }

    private fun parseApiError(code: Int, errorBody: String?, displayName: String): ApiException {
        return when (code) {
            400 -> ApiException(
                "Bad request to $displayName. Please check your configuration.",
                code,
                false
            )
            401, 403 -> ApiException(
                "Invalid $displayName API key. Please check your key in Settings.",
                code,
                true
            )
            429 -> ApiException(
                "Rate limited by $displayName. Please wait and try again.",
                code,
                true
            )
            in 500..599 -> ApiException(
                "$displayName server error. Please try again later.",
                code,
                true
            )
            else -> ApiException(
                "$displayName API request failed (HTTP $code)",
                code,
                true
            )
        }
    }

    private fun normalizeBaseUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) throw ApiException("Base URL is blank for compatible provider", 0, false)
        return if (trimmed.endsWith("/")) trimmed else "$trimmed/"
    }

    companion object {
        private const val TAG = "OpenAiCompatibleClient"
        private const val TOOL_CHOICE_AUTO = "auto"
        private const val EVENT_STREAM_ACCEPT = "text/event-stream"
        private const val EVENT_STREAM_MEDIA_TYPE = "text/event-stream"
        private const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        private val JSON_MEDIA_TYPE = JSON_CONTENT_TYPE.toMediaType()
    }
}

/** Parses the JSON Schema string into the generic map Moshi serialises as `parameters`. */
internal fun ToolDefinition.toChatTool(schemaAdapter: JsonAdapter<Map<String, Any?>>): ChatTool {
    val parameters: Map<String, Any?> = try {
        schemaAdapter.fromJson(inputSchemaJson) ?: emptyMap()
    } catch (_: Exception) {
        // Malformed schema: still advertise the tool, but with an empty schema ("{}").
        emptyMap()
    }
    return ChatTool(
        function = ChatToolFunction(
            name = name,
            description = description,
            parameters = parameters
        )
    )
}

/**
 * Some OpenAI-compatible servers omit `id` on tool calls (or emit empty `arguments`);
 * substitute a unique id / `"{}"` so the harness can still pair tool results with tool
 * calls and plugins always receive a JSON object string.
 */
internal fun ChatToolCall.toToolCall(index: Int): ToolCall {
    val callId = id.ifBlank { "call_${index}_${Random.nextLong().toULong().toString(16)}" }
    return ToolCall(
        id = callId,
        name = function.name,
        argumentsJson = function.arguments.ifBlank { "{}" }
    )
}
