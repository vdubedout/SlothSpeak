package com.slothspeak.mcp

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext

/**
 * Transport boundary for communicating with external MCP servers.
 * Keeps callers decoupled from the underlying transport (Streamable HTTP today; legacy HTTP+SSE
 * or OAuth-backed transports can be added behind this interface without breaking callers).
 */
interface McpTransport {
    suspend fun discover(config: McpServerConfig, secret: String? = null): McpDiscoveryResult

    suspend fun callTool(
        config: McpServerConfig,
        secret: String? = null,
        toolName: String,
        argumentsJson: String = "{}"
    ): McpCallOutcome

    suspend fun closeSession(serverId: String)

    suspend fun closeAllSessions()
}

/**
 * OkHttp-based MCP Streamable HTTP (`2025-03-26` / `2025-06-18`) client.
 *
 * Hardening guarantees:
 * - Automatic redirects are disabled (`followRedirects(false)`, `followSslRedirects(false)`) so
 *   credentials are never replayed to an unexpected host.
 * - Separate bounded timeouts for discovery (15s connect / 20s call) vs tool calls (15s connect /
 *   60s call).
 * - Immediate coroutine cancellation aborts in-flight OkHttp calls even if the IO dispatcher is
 *   saturated.
 * - All JSON and SSE response reads are capped at [MAX_RESPONSE_BYTES] (512 KB).
 * - Auth secrets are never logged and never stored raw in the session cache key.
 */
class McpClient(
    baseHttpClient: OkHttpClient = defaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : McpTransport {

    internal val discoveryHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(DISCOVERY_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(DISCOVERY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(DISCOVERY_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(DISCOVERY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    internal val callHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(CALL_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(CALL_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val closeHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val requestIdCounter = AtomicLong(1L)
    private val sessions = ConcurrentHashMap<String, CachedSession>()
    private val serverLocks = ConcurrentHashMap<String, Mutex>()

    // --- Public API ---

    override suspend fun discover(config: McpServerConfig, secret: String?): McpDiscoveryResult {
        val url = validateEndpointUrl(config.endpointUrl)
            ?: return McpDiscoveryResult.Error(invalidUrlMessage(config.endpointUrl))
        val authHeader = when (val auth = buildAuthHeader(config, secret)) {
            is AuthHeaderResult.Valid -> auth.header
            is AuthHeaderResult.Invalid -> return McpDiscoveryResult.Error(auth.message)
        }
        val fingerprint = SessionFingerprint.from(url.toString(), config, secret)

        val session = when (val init = initializeAndCacheSession(config.id, url, authHeader, fingerprint)) {
            is StepResult.Ok -> init.value
            is StepResult.Failure -> return McpDiscoveryResult.Error(init.message, init.httpCode)
        }

        val collectedTools = mutableListOf<McpToolDescriptor>()
        val seenCursors = HashSet<String>()
        var cursor: String? = null
        var truncated = false
        var pagesFetched = 0

        while (pagesFetched < MAX_DISCOVERY_PAGES) {
            pagesFetched++
            val requestId = nextRequestId()
            val payload = McpJsonRpc.buildToolsListRequest(requestId, cursor)
            val rpcResult = executeJsonRpcPost(
                client = discoveryHttpClient,
                url = url,
                bodyJson = payload,
                requestId = requestId,
                authHeader = authHeader,
                sessionId = session.sessionId,
                protocolVersion = session.protocolVersion,
                operationLabel = "tools/list"
            )
            val pageResult = when (rpcResult) {
                is RpcExchangeResult.Response -> when (val rpc = rpcResult.response) {
                    is McpJsonRpc.JsonRpcResponse.Result -> McpJsonRpc.parseToolsListResult(rpc.result)
                    is McpJsonRpc.JsonRpcResponse.Error -> {
                        return McpDiscoveryResult.Error(McpJsonRpc.formatJsonRpcError(rpc))
                    }
                }
                is RpcExchangeResult.Failure -> {
                    return McpDiscoveryResult.Error(rpcResult.message, rpcResult.httpCode)
                }
            }

            for (tool in pageResult.tools) {
                if (collectedTools.size < MAX_DISCOVERED_TOOLS) {
                    collectedTools.add(tool)
                } else {
                    truncated = true
                    break
                }
            }
            if (truncated) break

            val nextCursor = pageResult.nextCursor
            if (nextCursor == null) break

            if (collectedTools.size >= MAX_DISCOVERED_TOOLS) {
                truncated = true
                break
            }
            if (!seenCursors.add(nextCursor)) {
                Log.w(TAG, "Server ${config.id} repeated pagination cursor; stopping tools/list")
                truncated = true
                break
            }
            if (pagesFetched >= MAX_DISCOVERY_PAGES) {
                truncated = true
                break
            }
            cursor = nextCursor
        }

        return McpDiscoveryResult.Success(
            serverInfo = session.serverInfo,
            tools = collectedTools,
            truncated = truncated
        )
    }

    override suspend fun callTool(
        config: McpServerConfig,
        secret: String?,
        toolName: String,
        argumentsJson: String
    ): McpCallOutcome {
        val trimmedToolName = toolName.trim()
        if (trimmedToolName.isEmpty()) {
            return McpCallOutcome("Tool name must not be blank.", isError = true)
        }
        val arguments = try {
            McpJsonRpc.parseArgumentsObject(argumentsJson)
        } catch (e: IllegalArgumentException) {
            return McpCallOutcome(e.message ?: "Invalid tool arguments.", isError = true)
        }
        val url = validateEndpointUrl(config.endpointUrl)
            ?: return McpCallOutcome(invalidUrlMessage(config.endpointUrl), isError = true)
        val authHeader = when (val auth = buildAuthHeader(config, secret)) {
            is AuthHeaderResult.Valid -> auth.header
            is AuthHeaderResult.Invalid -> return McpCallOutcome(auth.message, isError = true)
        }
        val fingerprint = SessionFingerprint.from(url.toString(), config, secret)

        var session = when (val ensured = ensureSession(config.id, url, authHeader, fingerprint)) {
            is StepResult.Ok -> ensured.value
            is StepResult.Failure -> return McpCallOutcome(ensured.message, isError = true)
        }

        var retriedAfter404 = false
        while (true) {
            val requestId = nextRequestId()
            val payload = McpJsonRpc.buildToolsCallRequest(requestId, trimmedToolName, arguments)
            val rpcResult = executeJsonRpcPost(
                client = callHttpClient,
                url = url,
                bodyJson = payload,
                requestId = requestId,
                authHeader = authHeader,
                sessionId = session.sessionId,
                protocolVersion = session.protocolVersion,
                operationLabel = "tools/call"
            )
            when (rpcResult) {
                is RpcExchangeResult.Response -> {
                    return when (val rpc = rpcResult.response) {
                        is McpJsonRpc.JsonRpcResponse.Result -> McpJsonRpc.parseToolsCallResult(rpc.result)
                        is McpJsonRpc.JsonRpcResponse.Error -> McpCallOutcome(
                            content = McpJsonRpc.formatJsonRpcError(rpc),
                            isError = true
                        )
                    }
                }
                is RpcExchangeResult.Failure -> {
                    if (rpcResult.httpCode == HTTP_NOT_FOUND && !retriedAfter404) {
                        retriedAfter404 = true
                        Log.d(TAG, "MCP tools/call got HTTP 404 for ${config.id}; re-initializing session once")
                        sessions.remove(config.id, session)
                        session = when (
                            val reinit = initializeAndCacheSession(config.id, url, authHeader, fingerprint)
                        ) {
                            is StepResult.Ok -> reinit.value
                            is StepResult.Failure -> return McpCallOutcome(reinit.message, isError = true)
                        }
                        continue
                    }
                    return McpCallOutcome(rpcResult.message, isError = true)
                }
            }
        }
    }

    override suspend fun closeSession(serverId: String) {
        val session = sessions.remove(serverId) ?: return
        val sessionId = session.sessionId ?: return

        val request = Request.Builder()
            .url(session.endpointUrl)
            .delete()
            .header(HEADER_SESSION_ID, sessionId)
            .header(HEADER_PROTOCOL_VERSION, session.protocolVersion)
            .build()

        try {
            executeCancellable(closeHttpClient, request) { response ->
                Log.d(TAG, "Closed MCP session for $serverId (${session.endpointUrl.host}): HTTP ${response.code}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            Log.w(TAG, "Best-effort session DELETE failed for $serverId (${session.endpointUrl.host}): ${e.javaClass.simpleName}")
        }
    }

    override suspend fun closeAllSessions() {
        val ids = sessions.keys.toList()
        if (ids.isEmpty()) return
        coroutineScope {
            ids.map { id -> async { closeSession(id) } }.awaitAll()
        }
    }

    // --- Session lifecycle ---

    private suspend fun ensureSession(
        serverId: String,
        url: HttpUrl,
        authHeader: Pair<String, String>?,
        fingerprint: SessionFingerprint
    ): StepResult<CachedSession> {
        val existing = sessions[serverId]
        if (existing != null && existing.fingerprint == fingerprint) {
            return StepResult.Ok(existing)
        }

        val lock = serverLocks.computeIfAbsent(serverId) { Mutex() }
        return lock.withLock {
            val rechecked = sessions[serverId]
            if (rechecked != null && rechecked.fingerprint == fingerprint) {
                return@withLock StepResult.Ok(rechecked)
            }
            if (rechecked != null) {
                sessions.remove(serverId, rechecked)
            }
            performInitializeHandshake(serverId, url, authHeader, fingerprint)
        }
    }

    private suspend fun initializeAndCacheSession(
        serverId: String,
        url: HttpUrl,
        authHeader: Pair<String, String>?,
        fingerprint: SessionFingerprint
    ): StepResult<CachedSession> {
        val lock = serverLocks.computeIfAbsent(serverId) { Mutex() }
        return lock.withLock {
            performInitializeHandshake(serverId, url, authHeader, fingerprint)
        }
    }

    private suspend fun performInitializeHandshake(
        serverId: String,
        url: HttpUrl,
        authHeader: Pair<String, String>?,
        fingerprint: SessionFingerprint
    ): StepResult<CachedSession> {
        val initId = nextRequestId()
        val initBody = McpJsonRpc.buildInitializeRequest(initId)
        val initExchange = executeJsonRpcPost(
            client = discoveryHttpClient,
            url = url,
            bodyJson = initBody,
            requestId = initId,
            authHeader = authHeader,
            sessionId = null,
            protocolVersion = McpJsonRpc.DEFAULT_PROTOCOL_VERSION,
            operationLabel = "initialize"
        )

        val (serverInfo, capturedSessionId) = when (initExchange) {
            is RpcExchangeResult.Response -> when (val rpc = initExchange.response) {
                is McpJsonRpc.JsonRpcResponse.Result -> {
                    McpJsonRpc.parseInitializeResult(rpc.result) to initExchange.sessionId
                }
                is McpJsonRpc.JsonRpcResponse.Error -> {
                    sessions.remove(serverId)
                    return StepResult.Failure(McpJsonRpc.formatJsonRpcError(rpc))
                }
            }
            is RpcExchangeResult.Failure -> {
                sessions.remove(serverId)
                return StepResult.Failure(initExchange.message, initExchange.httpCode)
            }
        }

        val negotiatedVersion = serverInfo.protocolVersion
            .takeIf { it.isNotBlank() && isValidHeaderValue(it) }
            ?: McpJsonRpc.DEFAULT_PROTOCOL_VERSION
        sendInitializedNotificationBestEffort(
            serverId = serverId,
            url = url,
            authHeader = authHeader,
            sessionId = capturedSessionId,
            protocolVersion = negotiatedVersion
        )

        val cached = CachedSession(
            serverId = serverId,
            fingerprint = fingerprint,
            endpointUrl = url,
            sessionId = capturedSessionId,
            protocolVersion = negotiatedVersion,
            serverInfo = serverInfo
        )
        sessions[serverId] = cached
        return StepResult.Ok(cached)
    }

    private suspend fun sendInitializedNotificationBestEffort(
        serverId: String,
        url: HttpUrl,
        authHeader: Pair<String, String>?,
        sessionId: String?,
        protocolVersion: String
    ) {
        val request = buildPostRequest(
            url = url,
            bodyJson = McpJsonRpc.buildInitializedNotification(),
            authHeader = authHeader,
            sessionId = sessionId,
            protocolVersion = protocolVersion
        )
        try {
            executeCancellable(discoveryHttpClient, request) { response ->
                if (response.code !in 200..299) {
                    Log.w(TAG, "notifications/initialized for $serverId (${url.host}) returned HTTP ${response.code}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            Log.w(TAG, "notifications/initialized failed for $serverId (${url.host}): ${e.javaClass.simpleName}")
        }
    }

    // --- HTTP transport & bounded parsing ---

    private suspend fun executeJsonRpcPost(
        client: OkHttpClient,
        url: HttpUrl,
        bodyJson: String,
        requestId: Long,
        authHeader: Pair<String, String>?,
        sessionId: String?,
        protocolVersion: String,
        operationLabel: String
    ): RpcExchangeResult {
        val request = buildPostRequest(
            url = url,
            bodyJson = bodyJson,
            authHeader = authHeader,
            sessionId = sessionId,
            protocolVersion = protocolVersion
        )

        return try {
            executeCancellable(client, request) { response ->
                handleJsonRpcHttpResponse(response, requestId, operationLabel)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseTooLargeException) {
            RpcExchangeResult.Failure(
                message = "MCP server response exceeded the ${MAX_RESPONSE_BYTES / 1024} KB size limit."
            )
        } catch (e: McpProtocolException) {
            RpcExchangeResult.Failure(message = e.message ?: "Malformed MCP protocol response.")
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            Log.w(TAG, "MCP $operationLabel to ${url.host} failed: ${e.javaClass.simpleName}")
            RpcExchangeResult.Failure(message = formatIoFailure(e, url))
        }
    }

    private fun handleJsonRpcHttpResponse(
        response: Response,
        requestId: Long,
        operationLabel: String
    ): RpcExchangeResult {
        val code = response.code
        val responseSessionId = response.header(HEADER_SESSION_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && isValidHeaderValue(it) }

        if (code in 300..399) {
            val location = response.header("Location")?.trim()?.ifBlank { null }
            val destination = if (location != null) " to $location" else ""
            return RpcExchangeResult.Failure(
                message = "Server redirected (HTTP $code$destination). Automatic redirects are disabled " +
                    "to protect credentials; update the endpoint URL to the final destination.",
                httpCode = code
            )
        }

        if (code == HTTP_UNAUTHORIZED) {
            return RpcExchangeResult.Failure(
                message = "Authentication failed (HTTP 401 Unauthorized). Check your Bearer token or custom auth header.",
                httpCode = code
            )
        }

        if (code == HTTP_FORBIDDEN) {
            return RpcExchangeResult.Failure(
                message = "Access forbidden (HTTP 403 Forbidden). Verify your credentials have permission to access this MCP server.",
                httpCode = code
            )
        }

        if (code == HTTP_NOT_FOUND) {
            val detail = if (operationLabel == "initialize") {
                "MCP endpoint not found (HTTP 404). Verify the server URL."
            } else {
                "MCP endpoint or session not found (HTTP 404)."
            }
            return RpcExchangeResult.Failure(message = detail, httpCode = code)
        }

        if (code !in 200..299) {
            val rawErrorBody = readErrorBodyText(response.body)
            val rpcError = tryExtractJsonRpcErrorMessage(response.body?.contentType(), rawErrorBody)
            val bodySnippet = truncateErrorSnippet(rawErrorBody)
            val message = when {
                rpcError != null -> "MCP server returned HTTP $code: $rpcError"
                bodySnippet.isNotEmpty() -> "MCP server returned HTTP $code ${response.message}: $bodySnippet".trim()
                else -> "MCP server returned HTTP $code ${response.message}".trim()
            }
            return RpcExchangeResult.Failure(message = message, httpCode = code)
        }

        if (code == HTTP_ACCEPTED || code == HTTP_NO_CONTENT) {
            return RpcExchangeResult.Failure(
                message = "MCP server returned HTTP $code with no JSON-RPC response for $operationLabel.",
                httpCode = code
            )
        }

        val body = response.body
            ?: return RpcExchangeResult.Failure(
                message = "MCP server returned an empty response body for $operationLabel.",
                httpCode = code
            )

        val rawContentType = response.header("Content-Type")?.trim()?.ifBlank { null }
        val mediaType = body.contentType()

        return when {
            isJsonContentType(mediaType) -> {
                val jsonText = readBoundedText(body, MAX_RESPONSE_BYTES)
                val parsed = McpJsonRpc.parseJsonRpcResponse(jsonText, requestId)
                RpcExchangeResult.Response(parsed, responseSessionId)
            }
            isSseContentType(mediaType) -> {
                val parsed = readBoundedSseResponse(body, requestId, MAX_RESPONSE_BYTES)
                RpcExchangeResult.Response(parsed, responseSessionId)
            }
            rawContentType == null -> {
                RpcExchangeResult.Failure(
                    message = "MCP server response is missing Content-Type header " +
                        "(expected application/json or text/event-stream).",
                    httpCode = code
                )
            }
            else -> {
                RpcExchangeResult.Failure(
                    message = "Unexpected Content-Type \"$rawContentType\" from MCP server " +
                        "(expected application/json or text/event-stream).",
                    httpCode = code
                )
            }
        }
    }

    /**
     * Executes an OkHttp [Request] on [ioDispatcher] while wiring an [Dispatchers.Unconfined]
     * cancellation watcher so cancelling the coroutine immediately aborts the underlying socket.
     */
    private suspend fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        block: (Response) -> T
    ): T {
        val call = client.newCall(request)
        return withContext(ioDispatcher) {
            val finished = AtomicBoolean(false)
            val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) call.cancel()
                }
            }
            try {
                call.execute().use(block)
            } finally {
                finished.set(true)
                watcher.cancel()
            }
        }
    }

    private fun buildPostRequest(
        url: HttpUrl,
        bodyJson: String,
        authHeader: Pair<String, String>?,
        sessionId: String?,
        protocolVersion: String
    ): Request = Request.Builder()
        .url(url)
        .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
        .apply {
            if (authHeader != null) {
                header(authHeader.first, authHeader.second)
            }
        }
        .header("Accept", ACCEPT_HEADER_VALUE)
        .header(HEADER_PROTOCOL_VERSION, protocolVersion)
        .apply {
            if (!sessionId.isNullOrBlank()) {
                header(HEADER_SESSION_ID, sessionId)
            }
        }
        .build()

    // --- Bounded body readers ---

    private fun readBoundedText(body: ResponseBody, maxBytes: Int): String {
        if (body.contentLength() > maxBytes) {
            throw ResponseTooLargeException(maxBytes)
        }
        val charset = body.contentType()?.charset() ?: Charsets.UTF_8
        val source = body.source()
        if (source.request(maxBytes + 1L)) {
            throw ResponseTooLargeException(maxBytes)
        }
        return source.buffer.readString(charset)
    }

    /**
     * Reads an SSE stream incrementally line-by-line while enforcing a strict [maxBytes] cap.
     * Returns immediately once the JSON-RPC response matching [expectedId] is assembled, even if
     * the server leaves the SSE stream open.
     */
    private fun readBoundedSseResponse(
        body: ResponseBody,
        expectedId: Long,
        maxBytes: Int
    ): McpJsonRpc.JsonRpcResponse {
        val charset = body.contentType()?.charset() ?: Charsets.UTF_8
        val source = body.source()
        val parser = McpJsonRpc.SseJsonRpcParser(expectedId)
        val lineBuffer = Buffer()
        var totalBytesRead = 0L
        var pendingCr = false

        while (!source.exhausted()) {
            val chunk = source.buffer
            while (!chunk.exhausted()) {
                val b = chunk.readByte()
                totalBytesRead++
                if (totalBytesRead > maxBytes) {
                    throw ResponseTooLargeException(maxBytes)
                }
                if (pendingCr) {
                    pendingCr = false
                    if (b == BYTE_LF) {
                        continue
                    }
                }
                when (b) {
                    BYTE_LF -> {
                        val line = lineBuffer.readString(charset)
                        parser.feedLine(line)?.let { return it }
                    }
                    BYTE_CR -> {
                        val line = lineBuffer.readString(charset)
                        pendingCr = true
                        parser.feedLine(line)?.let { return it }
                    }
                    else -> lineBuffer.writeByte(b.toInt())
                }
            }
        }

        if (lineBuffer.size > 0L) {
            val line = lineBuffer.readString(charset)
            parser.feedLine(line)?.let { return it }
        }
        return parser.finish()
    }

    private fun readErrorBodyText(body: ResponseBody?): String {
        if (body == null) return ""
        val mediaType = body.contentType()
        if (mediaType != null && !isReadableErrorType(mediaType)) return ""
        return try {
            val charset = mediaType?.charset() ?: Charsets.UTF_8
            val source = body.source()
            val truncated = source.request(MAX_ERROR_SNIPPET_BYTES + 1L)
            val count = if (truncated) MAX_ERROR_SNIPPET_BYTES.toLong() else source.buffer.size
            String(source.buffer.readByteArray(count), charset).trim()
        } catch (_: IOException) {
            ""
        }
    }

    private fun truncateErrorSnippet(rawErrorBody: String): String =
        if (rawErrorBody.length > MAX_DISPLAY_ERROR_CHARS) {
            rawErrorBody.take(MAX_DISPLAY_ERROR_CHARS) + "…"
        } else {
            rawErrorBody
        }

    private fun tryExtractJsonRpcErrorMessage(mediaType: MediaType?, rawErrorBody: String): String? {
        if (rawErrorBody.isEmpty()) return null
        if (mediaType != null && !isJsonContentType(mediaType)) return null
        return try {
            val obj = JSONObject(rawErrorBody)
            val errObj = obj.optJSONObject("error") ?: return null
            val code = errObj.optInt("code", 0)
            val message = errObj.optString("message").trim()
            if (message.isEmpty()) null else truncateErrorSnippet("$message ($code)")
        } catch (_: JSONException) {
            null
        }
    }

    // --- Validation & diagnostics ---

    private fun validateEndpointUrl(rawUrl: String): HttpUrl? {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        return parsed.takeIf { it.scheme in ALLOWED_SCHEMES }
    }

    private fun invalidUrlMessage(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val scheme = SCHEME_PATTERN.find(trimmed)?.groupValues?.get(1)?.lowercase()
        return if (scheme != null && scheme !in ALLOWED_SCHEMES) {
            "Unsupported URL scheme \"$scheme\": MCP endpoints must use https:// or http://."
        } else {
            "Invalid MCP endpoint URL: a valid https:// or http:// URL is required."
        }
    }

    private fun buildAuthHeader(config: McpServerConfig, secret: String?): AuthHeaderResult {
        return when (config.authType) {
            McpAuthType.NONE -> AuthHeaderResult.Valid(null)
            McpAuthType.BEARER -> {
                val trimmedSecret = secret?.trim().orEmpty()
                if (trimmedSecret.isEmpty()) {
                    AuthHeaderResult.Valid(null)
                } else if (!isValidHeaderValue(trimmedSecret)) {
                    // Never include the secret value in the error message.
                    AuthHeaderResult.Invalid("Invalid Bearer token: contains disallowed control characters.")
                } else {
                    AuthHeaderResult.Valid("Authorization" to "Bearer $trimmedSecret")
                }
            }
            McpAuthType.CUSTOM_HEADER -> {
                val headerName = config.customHeaderName.trim()
                val trimmedSecret = secret?.trim().orEmpty()
                when {
                    headerName.isEmpty() -> AuthHeaderResult.Valid(null)
                    !isValidHeaderName(headerName) -> {
                        AuthHeaderResult.Invalid("Invalid custom auth header name \"$headerName\".")
                    }
                    headerName.lowercase() in RESERVED_AUTH_HEADER_NAMES -> {
                        AuthHeaderResult.Invalid(
                            "Custom auth header \"$headerName\" is reserved and cannot be overridden."
                        )
                    }
                    trimmedSecret.isEmpty() -> AuthHeaderResult.Valid(null)
                    !isValidHeaderValue(trimmedSecret) -> {
                        // Never include the secret value in the error message.
                        AuthHeaderResult.Invalid(
                            "Invalid value for custom auth header \"$headerName\": contains disallowed control characters."
                        )
                    }
                    else -> AuthHeaderResult.Valid(headerName to trimmedSecret)
                }
            }
        }
    }

    private fun formatIoFailure(e: IOException, url: HttpUrl): String = when {
        e is UnknownServiceException -> {
            val isCleartext = e.message?.contains("CLEARTEXT", ignoreCase = true) == true ||
                url.scheme.equals("http", ignoreCase = true)
            if (isCleartext) {
                "Cleartext HTTP connection to ${url.host} was blocked by Android network security policy. " +
                    "Use an https:// MCP endpoint URL."
            } else {
                "Connection to ${url.host} rejected by transport security policy: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        e is SocketTimeoutException || e is InterruptedIOException -> {
            "Request to MCP server (${url.host}) timed out."
        }
        e is UnknownHostException -> {
            "Could not resolve MCP server host \"${url.host}\". Check the endpoint URL and network connection."
        }
        e is ConnectException -> {
            "Could not connect to MCP server at ${url.host}:${url.port}. Ensure the server is running and reachable."
        }
        e is SSLException -> {
            "TLS/SSL error connecting to MCP server (${url.host}): ${e.message ?: e.javaClass.simpleName}"
        }
        else -> {
            "Network error communicating with MCP server (${url.host}): ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun nextRequestId(): Long = requestIdCounter.getAndIncrement()

    // --- Internal data structures ---

    /**
     * Non-secret cache key fingerprint for a server configuration.
     * Stores only a SHA-256 hash of the secret so editing the URL, auth mode, header name, or
     * secret invalidates stale sessions without ever keeping plaintext secrets in the cache.
     */
    internal data class SessionFingerprint(
        val endpointUrl: String,
        val authType: McpAuthType,
        val customHeaderName: String,
        val secretSha256: String
    ) {
        companion object {
            fun from(normalizedUrl: String, config: McpServerConfig, secret: String?): SessionFingerprint {
                val effectiveSecretHash = if (config.authType == McpAuthType.NONE) {
                    ""
                } else {
                    sha256Hex(secret?.trim().orEmpty())
                }
                return SessionFingerprint(
                    endpointUrl = normalizedUrl,
                    authType = config.authType,
                    customHeaderName = if (config.authType == McpAuthType.CUSTOM_HEADER) {
                        config.customHeaderName.trim()
                    } else {
                        ""
                    },
                    secretSha256 = effectiveSecretHash
                )
            }
        }
    }

    private data class CachedSession(
        val serverId: String,
        val fingerprint: SessionFingerprint,
        val endpointUrl: HttpUrl,
        val sessionId: String?,
        val protocolVersion: String,
        val serverInfo: McpServerInfo
    )

    private sealed class StepResult<out T> {
        data class Ok<T>(val value: T) : StepResult<T>()
        data class Failure(val message: String, val httpCode: Int? = null) : StepResult<Nothing>()
    }

    private sealed class RpcExchangeResult {
        data class Response(
            val response: McpJsonRpc.JsonRpcResponse,
            val sessionId: String?
        ) : RpcExchangeResult()

        data class Failure(val message: String, val httpCode: Int? = null) : RpcExchangeResult()
    }

    private sealed class AuthHeaderResult {
        data class Valid(val header: Pair<String, String>?) : AuthHeaderResult()
        data class Invalid(val message: String) : AuthHeaderResult()
    }

    private class ResponseTooLargeException(val limitBytes: Int) :
        IOException("Response exceeded $limitBytes bytes")

    companion object {
        const val MAX_RESPONSE_BYTES = 512 * 1024
        const val MAX_DISCOVERY_PAGES = 10
        const val MAX_DISCOVERED_TOOLS = 50

        const val DISCOVERY_CONNECT_TIMEOUT_SECONDS = 15L
        const val DISCOVERY_CALL_TIMEOUT_SECONDS = 20L
        const val CALL_CONNECT_TIMEOUT_SECONDS = 15L
        const val CALL_TIMEOUT_SECONDS = 60L

        const val HEADER_SESSION_ID = "Mcp-Session-Id"
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        const val ACCEPT_HEADER_VALUE = "application/json, text/event-stream"

        private const val TAG = "McpClient"
        private const val CLOSE_TIMEOUT_SECONDS = 5L
        private const val MAX_ERROR_SNIPPET_BYTES = 8 * 1024
        private const val MAX_DISPLAY_ERROR_CHARS = 300

        private const val HTTP_ACCEPTED = 202
        private const val HTTP_NO_CONTENT = 204
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404

        private const val BYTE_LF = '\n'.code.toByte()
        private const val BYTE_CR = '\r'.code.toByte()

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ALLOWED_SCHEMES = setOf("http", "https")
        private val SCHEME_PATTERN = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

        /** RFC 9110 §5.6.2 HTTP field-name token characters (`tchar`). */
        private val HEADER_NAME_TOKEN_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")

        /** Transport and MCP protocol headers that custom auth headers must never clobber. */
        private val RESERVED_AUTH_HEADER_NAMES = setOf(
            "accept",
            "content-type",
            "content-length",
            "transfer-encoding",
            "host",
            "connection",
            "mcp-session-id",
            "mcp-protocol-version"
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(DISCOVERY_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DISCOVERY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(DISCOVERY_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(DISCOVERY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun isJsonContentType(mediaType: MediaType?): Boolean {
            if (mediaType == null) return false
            return mediaType.type.equals("application", ignoreCase = true) &&
                (mediaType.subtype.equals("json", ignoreCase = true) ||
                    mediaType.subtype.endsWith("+json", ignoreCase = true))
        }

        internal fun isSseContentType(mediaType: MediaType?): Boolean {
            if (mediaType == null) return false
            return mediaType.type.equals("text", ignoreCase = true) &&
                mediaType.subtype.equals("event-stream", ignoreCase = true)
        }

        private fun isReadableErrorType(mediaType: MediaType): Boolean =
            mediaType.type.equals("text", ignoreCase = true) || isJsonContentType(mediaType)

        /** Validates an HTTP header field-name per RFC 9110 §5.6.2 (`1*tchar`). */
        private fun isValidHeaderName(name: String): Boolean = HEADER_NAME_TOKEN_REGEX.matches(name)

        /** Matches OkHttp's `Headers.checkValue` rule: tab (`0x09`) or printable ASCII (`0x20..0x7E`). */
        private fun isValidHeaderValue(value: String): Boolean =
            value.all { ch -> ch == '\t' || ch.code in 0x20..0x7E }

        internal fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val v = byte.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
