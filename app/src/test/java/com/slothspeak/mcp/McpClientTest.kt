package com.slothspeak.mcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [McpClient] covering Streamable HTTP handshakes, JSON & SSE transport,
 * pagination/tool caps, 404 session recovery, config-fingerprint cache invalidation, redirect &
 * size hardening, auth modes, error diagnostics, session DELETE, and coroutine cancellation.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class McpClientTest {

    // --- Test transport harness (matches HttpRequestPluginTest) ---

    private class SentRequest(val call: Call, val request: Request) {
        val method: String get() = request.method
        val url: HttpUrl get() = request.url
        val headers: Headers get() = request.headers

        val bodyText: String? = request.body?.let { body ->
            Buffer().also { body.writeTo(it) }.readString(Charsets.UTF_8)
        }

        val jsonBody: JSONObject?
            get() = bodyText?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }

        val rpcMethod: String?
            get() = jsonBody?.optString("method")?.ifBlank { null }

        val rpcId: Long?
            get() = jsonBody?.takeIf { it.has("id") && !it.isNull("id") }?.optLong("id")

        fun header(name: String): String? = request.header(name)

        fun respond(
            code: Int,
            message: String = "OK",
            contentType: String? = "application/json",
            body: String = "",
            headers: Map<String, String> = emptyMap()
        ): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .apply {
                if (contentType != null) header("Content-Type", contentType)
                headers.forEach { (k, v) -> header(k, v) }
            }
            .body(body.toResponseBody(contentType?.toMediaTypeOrNull()))
            .build()
    }

    private class FakeTransport : Interceptor {
        val sent = mutableListOf<SentRequest>()
        var handler: (SentRequest) -> Response = { req ->
            req.respond(500, "Internal Server Error", "text/plain", "unconfigured fake transport")
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val recorded = SentRequest(chain.call(), chain.request())
            synchronized(sent) { sent += recorded }
            return handler(recorded)
        }
    }

    private lateinit var transport: FakeTransport
    private lateinit var client: McpClient
    private val activeSockets = mutableListOf<ServerSocket>()

    @Before
    fun setUp() {
        transport = FakeTransport()
        client = McpClient(OkHttpClient.Builder().addInterceptor(transport).build())
    }

    @After
    fun tearDown() {
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
    }

    // --- Helpers ---

    private fun serverConfig(
        id: String = "srv-1",
        displayName: String = "Demo",
        url: String = "https://mcp.example.com/mcp",
        authType: McpAuthType = McpAuthType.NONE,
        customHeaderName: String = ""
    ) = McpServerConfig(
        id = id,
        displayName = displayName,
        endpointUrl = url,
        authType = authType,
        customHeaderName = customHeaderName
    )

    private fun jsonRpcResult(id: Long, result: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)
            .toString()

    private fun initResultJson(
        name: String = "TestServer",
        version: String = "1.2.3",
        protocolVersion: String = "2025-06-18"
    ): JSONObject = JSONObject()
        .put("protocolVersion", protocolVersion)
        .put("capabilities", JSONObject())
        .put("serverInfo", JSONObject().put("name", name).put("version", version))

    private fun toolsListResultJson(
        toolNames: List<String>,
        nextCursor: String? = null
    ): JSONObject = JSONObject().apply {
        put(
            "tools",
            JSONArray().apply {
                for (t in toolNames) {
                    put(
                        JSONObject()
                            .put("name", t)
                            .put("description", "Tool $t")
                            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject()))
                    )
                }
            }
        )
        if (nextCursor != null) put("nextCursor", nextCursor)
    }

    private fun toolCallTextResultJson(text: String, isError: Boolean = false): JSONObject =
        JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", isError)

    // --- Client hardening ---

    @Test
    fun derivedClients_enforceDisabledRedirectsAndRequiredTimeouts() {
        // Even if caller supplies a permissive client with redirects enabled, McpClient must disable them.
        val permissiveBase = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val hardened = McpClient(permissiveBase)

        assertFalse(hardened.discoveryHttpClient.followRedirects)
        assertFalse(hardened.discoveryHttpClient.followSslRedirects)
        assertEquals(15_000, hardened.discoveryHttpClient.connectTimeoutMillis)
        assertEquals(20_000, hardened.discoveryHttpClient.callTimeoutMillis)

        assertFalse(hardened.callHttpClient.followRedirects)
        assertFalse(hardened.callHttpClient.followSslRedirects)
        assertEquals(15_000, hardened.callHttpClient.connectTimeoutMillis)
        assertEquals(60_000, hardened.callHttpClient.callTimeoutMillis)
    }

    // --- Full handshake, JSON & SSE ---

    @Test
    fun discover_performsFullHandshake_propagatesSessionIdAndNegotiatedProtocolVersion() = runBlocking {
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(
                    code = 200,
                    contentType = "application/json",
                    body = jsonRpcResult(
                        req.rpcId!!,
                        initResultJson(name = "Acme MCP", version = "3.0", protocolVersion = "2025-03-26")
                    ),
                    headers = mapOf("Mcp-Session-Id" to "sess-xyz-1")
                )
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null, body = "")
                "tools/list" -> req.respond(
                    code = 200,
                    contentType = "application/json",
                    body = jsonRpcResult(req.rpcId!!, toolsListResultJson(listOf("search_kb", "create_note")))
                )
                else -> error("unexpected method: ${req.rpcMethod}")
            }
        }

        val result = client.discover(serverConfig())

        assertTrue(result is McpDiscoveryResult.Success)
        result as McpDiscoveryResult.Success
        assertEquals(McpServerInfo("Acme MCP", "3.0", "2025-03-26"), result.serverInfo)
        assertEquals(listOf("search_kb", "create_note"), result.tools.map { it.name })
        assertFalse(result.truncated)

        assertEquals(3, transport.sent.size)
        val (initReq, notifReq, listReq) = transport.sent

        assertEquals("POST", initReq.method)
        assertEquals("initialize", initReq.rpcMethod)
        assertEquals(McpClient.ACCEPT_HEADER_VALUE, initReq.header("Accept"))
        assertEquals("2025-06-18", initReq.header(McpClient.HEADER_PROTOCOL_VERSION))
        assertNull(initReq.header(McpClient.HEADER_SESSION_ID))

        assertEquals("notifications/initialized", notifReq.rpcMethod)
        assertNull("notification must not send an id", notifReq.rpcId)
        assertEquals("sess-xyz-1", notifReq.header(McpClient.HEADER_SESSION_ID))
        assertEquals("2025-03-26", notifReq.header(McpClient.HEADER_PROTOCOL_VERSION))

        assertEquals("tools/list", listReq.rpcMethod)
        assertEquals("sess-xyz-1", listReq.header(McpClient.HEADER_SESSION_ID))
        assertEquals("2025-03-26", listReq.header(McpClient.HEADER_PROTOCOL_VERSION))
    }

    @Test
    fun discoverAndCallTool_handleTextEventStreamSseResponses() = runBlocking {
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> {
                    val payload = jsonRpcResult(req.rpcId!!, initResultJson(name = "SSE Server"))
                    val sse = ": welcome\n\ndata: $payload\n\n"
                    req.respond(
                        code = 200,
                        contentType = "text/event-stream; charset=utf-8",
                        body = sse,
                        headers = mapOf("Mcp-Session-Id" to "sse-session-1")
                    )
                }
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    val payload = jsonRpcResult(req.rpcId!!, toolsListResultJson(listOf("echo")))
                    val sse = buildString {
                        append(": keepalive\r\n\r\n")
                        append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"level\":\"info\"}}\r\n\r\n")
                        append("data: $payload\r\n\r\n")
                    }
                    req.respond(code = 200, contentType = "text/event-stream", body = sse)
                }
                "tools/call" -> {
                    val payload = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("echoed back"))
                    val sse = "event: message\ndata: $payload\n\n"
                    req.respond(code = 200, contentType = "text/event-stream", body = sse)
                }
                else -> error("unexpected method: ${req.rpcMethod}")
            }
        }

        val cfg = serverConfig()
        val discovered = client.discover(cfg)
        assertTrue(discovered is McpDiscoveryResult.Success)
        assertEquals("SSE Server", (discovered as McpDiscoveryResult.Success).serverInfo.name)
        assertEquals(listOf("echo"), discovered.tools.map { it.name })

        // Session from discover() is reused for callTool() without a second initialize.
        val outcome = client.callTool(cfg, secret = null, toolName = "echo", argumentsJson = """{"msg":"hi"}""")
        assertFalse(outcome.isError)
        assertEquals("echoed back", outcome.content)
        assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call"), transport.sent.map { it.rpcMethod })
        assertEquals("sse-session-1", transport.sent.last().header(McpClient.HEADER_SESSION_ID))
    }

    // --- 404 session expiration recovery ---

    @Test
    fun callTool_reinitializesOnceOnHttp404AndRetriesSuccessfully() = runBlocking {
        var initCount = 0
        var callCount = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> {
                    initCount++
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, initResultJson()),
                        headers = mapOf("Mcp-Session-Id" to "sess-$initCount")
                    )
                }
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, toolsListResultJson(listOf("ping"))))
                "tools/call" -> {
                    callCount++
                    if (callCount == 1) {
                        // Simulate expired session returning HTTP 404
                        req.respond(code = 404, message = "Not Found", contentType = "text/plain", body = "Session expired")
                    } else {
                        req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("pong after reinit")))
                    }
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val cfg = serverConfig()
        assertTrue(client.discover(cfg) is McpDiscoveryResult.Success)

        val outcome = client.callTool(cfg, secret = null, toolName = "ping", argumentsJson = "{}")

        assertFalse(outcome.isError)
        assertEquals("pong after reinit", outcome.content)
        assertEquals(2, initCount)
        assertEquals(2, callCount)
        // Verify first tools/call used sess-1 and retried tools/call used sess-2
        val toolCalls = transport.sent.filter { it.rpcMethod == "tools/call" }
        assertEquals("sess-1", toolCalls[0].header(McpClient.HEADER_SESSION_ID))
        assertEquals("sess-2", toolCalls[1].header(McpClient.HEADER_SESSION_ID))
    }

    @Test
    fun callTool_doesNotLoopInfinitelyWhenHttp404PersistsAfterReinit() = runBlocking {
        var initCount = 0
        var callCount = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> {
                    initCount++
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, initResultJson()),
                        headers = mapOf("Mcp-Session-Id" to "sess-$initCount")
                    )
                }
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/call" -> {
                    callCount++
                    req.respond(code = 404, message = "Not Found", contentType = "text/plain", body = "Gone")
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val outcome = client.callTool(serverConfig(), secret = null, toolName = "broken", argumentsJson = "{}")

        assertTrue(outcome.isError)
        assertTrue(outcome.content.contains("404"))
        assertEquals("must initialize initially + at most once on retry", 2, initCount)
        assertEquals("must stop after single retry", 2, callCount)
    }

    // --- tools/list pagination, 10-page cap, 50-tool cap ---

    @Test
    fun discover_paginatesToolsListViaNextCursor() = runBlocking {
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    val cursor = req.jsonBody!!.getJSONObject("params").optString("cursor", "")
                    val page = when (cursor) {
                        "" -> toolsListResultJson(listOf("t1", "t2"), nextCursor = "c2")
                        "c2" -> toolsListResultJson(listOf("t3", "t4"), nextCursor = "c3")
                        "c3" -> toolsListResultJson(listOf("t5"), nextCursor = null)
                        else -> error("unexpected cursor: $cursor")
                    }
                    req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, page))
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val result = client.discover(serverConfig()) as McpDiscoveryResult.Success

        assertEquals(listOf("t1", "t2", "t3", "t4", "t5"), result.tools.map { it.name })
        assertFalse(result.truncated)
        assertEquals(3, transport.sent.count { it.rpcMethod == "tools/list" })
    }

    @Test
    fun discover_capsPaginationAt10PagesAndSetsTruncatedFlag() = runBlocking {
        var pageNum = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    pageNum++
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(
                            req.rpcId!!,
                            toolsListResultJson(listOf("tool_$pageNum"), nextCursor = "cursor_${pageNum + 1}")
                        )
                    )
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val result = client.discover(serverConfig()) as McpDiscoveryResult.Success

        assertEquals(McpClient.MAX_DISCOVERY_PAGES, pageNum)
        assertEquals(10, result.tools.size)
        assertTrue("more pages remained after page 10 so truncated must be true", result.truncated)

        // Exactly 10 pages with null nextCursor on page 10 -> truncated = false
        var exactPages = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    exactPages++
                    val next = if (exactPages < 10) "p_${exactPages + 1}" else null
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, toolsListResultJson(listOf("t_$exactPages"), nextCursor = next))
                    )
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }
        val exact10 = client.discover(serverConfig()) as McpDiscoveryResult.Success
        assertEquals(10, exact10.tools.size)
        assertFalse("10 complete pages with no remaining cursor must not be marked truncated", exact10.truncated)

        // Defensive loop guard: repeated cursor terminates pagination
        var loopCalls = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    loopCalls++
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, toolsListResultJson(listOf("dup_$loopCalls"), nextCursor = "stuck-cursor"))
                    )
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }
        val looped = client.discover(serverConfig()) as McpDiscoveryResult.Success
        assertEquals(2, loopCalls)
        assertTrue(looped.truncated)
    }

    @Test
    fun discover_capsTotalToolsAt50AndSetsTruncatedAppropriately() = runBlocking {
        // Case 1: 60 tools across 2 pages -> capped at 50 with truncated = true
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> {
                    val cursor = req.jsonBody!!.getJSONObject("params").optString("cursor", "")
                    val page = if (cursor.isEmpty()) {
                        toolsListResultJson((1..30).map { "tool_$it" }, nextCursor = "page2")
                    } else {
                        toolsListResultJson((31..60).map { "tool_$it" }, nextCursor = null)
                    }
                    req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, page))
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val truncatedResult = client.discover(serverConfig()) as McpDiscoveryResult.Success
        assertEquals(McpClient.MAX_DISCOVERED_TOOLS, truncatedResult.tools.size)
        assertTrue(truncatedResult.truncated)

        // Case 2: Exactly 50 tools on a single page with no nextCursor -> truncated = false
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> req.respond(
                    code = 200,
                    body = jsonRpcResult(req.rpcId!!, toolsListResultJson((1..50).map { "t_$it" }, nextCursor = null))
                )
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val exactResult = client.discover(serverConfig()) as McpDiscoveryResult.Success
        assertEquals(50, exactResult.tools.size)
        assertFalse(exactResult.truncated)
    }

    // --- Redirect rejection (real local HttpServer proving OkHttp does NOT follow or leak auth) ---

    @Test
    fun redirect302_isRejectedWithoutFollowingOrLeakingBearerToken() = runBlocking {
        val targetHits = AtomicInteger(0)
        val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        activeSockets += serverSocket
        val port = serverSocket.localPort

        val serverThread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = serverSocket.accept()
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine() ?: return@use
                        var contentLength = 0
                        while (true) {
                            val headerLine = reader.readLine() ?: break
                            if (headerLine.isEmpty()) break
                            if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = headerLine.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) {
                            val buf = CharArray(contentLength)
                            var remaining = contentLength
                            while (remaining > 0) {
                                val read = reader.read(buf, contentLength - remaining, remaining)
                                if (read <= 0) break
                                remaining -= read
                            }
                        }
                        val out = s.getOutputStream()
                        if (requestLine.contains("/redirect")) {
                            val response = "HTTP/1.1 302 Found\r\n" +
                                "Location: http://127.0.0.1:$port/target\r\n" +
                                "Content-Length: 0\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(response.toByteArray(Charsets.UTF_8))
                        } else {
                            targetHits.incrementAndGet()
                            val body = """{"jsonrpc":"2.0","id":1,"result":{}}"""
                            val response = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\n" +
                                "Connection: close\r\n\r\n$body"
                            out.write(response.toByteArray(Charsets.UTF_8))
                        }
                        out.flush()
                    }
                }
            } catch (_: SocketException) {
                // Socket closed during teardown.
            }
        }.apply {
            isDaemon = true
            start()
        }

        val permissiveBase = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        try {
            // Deliberately pass a permissive OkHttpClient with followRedirects = true to verify
            // McpClient overrides it and never replays Authorization headers to the redirect target.
            val realClient = McpClient(permissiveBase)
            val cfg = serverConfig(
                url = "http://127.0.0.1:$port/redirect",
                authType = McpAuthType.BEARER
            )

            val result = realClient.discover(cfg, secret = "top-secret-bearer-token")

            assertTrue("expected Error on 302 redirect, got $result", result is McpDiscoveryResult.Error)
            result as McpDiscoveryResult.Error
            assertEquals(302, result.httpCode)
            assertTrue(result.message.contains("redirect", ignoreCase = true))
            assertEquals("redirect target must NEVER be contacted or receive auth headers", 0, targetHits.get())
        } finally {
            serverSocket.close()
            serverThread.join(2_000)
            permissiveBase.connectionPool.evictAll()
            permissiveBase.dispatcher.executorService.shutdown()
        }
    }

    // --- 512 KB response size cap ---

    @Test
    fun responseSizeCap_enforces512KbLimitForJsonAndSse() = runBlocking {
        // 1. Oversized JSON response (> 512 KB) fails cleanly
        val hugePayload = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"${"x".repeat(McpClient.MAX_RESPONSE_BYTES + 100)}"}]}}"""
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/call" -> req.respond(code = 200, contentType = "application/json", body = hugePayload)
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val jsonOversized = client.callTool(serverConfig(), secret = null, toolName = "big_json")
        assertTrue(jsonOversized.isError)
        assertTrue(jsonOversized.content.contains("512 KB"))

        // 2. Oversized SSE response (> 512 KB of comments before event) fails cleanly
        val hugeSse = (": " + "y".repeat(1020) + "\n").repeat(520) +
            "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"late\"}]}}\n\n"
        transport.handler = { req ->
            req.respond(code = 200, contentType = "text/event-stream", body = hugeSse)
        }

        val sseOversized = client.callTool(serverConfig(), secret = null, toolName = "big_sse")
        assertTrue(sseOversized.isError)
        assertTrue(sseOversized.content.contains("512 KB"))

        // 3. Exactly 512 KB JSON response succeeds
        val prefix = """{"jsonrpc":"2.0","id":"""
        transport.handler = { req ->
            val id = req.rpcId!!
            val head = """$prefix$id,"result":{"content":[{"type":"text","text":""""
            val tail = """"}]}}"""
            val fillLen = McpClient.MAX_RESPONSE_BYTES - head.length - tail.length
            val exactBody = head + "z".repeat(fillLen) + tail
            assertEquals(McpClient.MAX_RESPONSE_BYTES, exactBody.toByteArray(Charsets.UTF_8).size)
            req.respond(code = 200, contentType = "application/json", body = exactBody)
        }

        val exactOk = client.callTool(serverConfig(), secret = null, toolName = "exact_512k")
        assertFalse("exact 512 KB body must succeed, got: ${exactOk.content}", exactOk.isError)
        assertTrue(exactOk.content.startsWith("zzz"))
    }

    // --- Config-fingerprint session invalidation ---

    @Test
    fun sessionCache_invalidatesOnUrlOrSecretChange_andNeverStoresRawSecretInFingerprint() = runBlocking {
        var initCount = 0
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> {
                    initCount++
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, initResultJson()),
                        headers = mapOf("Mcp-Session-Id" to "sess-$initCount")
                    )
                }
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/call" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("ok")))
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val cfg1 = serverConfig(id = "s1", url = "https://a.example.com/mcp", authType = McpAuthType.BEARER)
        val rawSecret = "secret-alpha-987654"

        // Verify fingerprint hashes the secret and never contains it raw
        val fp = McpClient.SessionFingerprint.from(cfg1.endpointUrl, cfg1, rawSecret)
        assertFalse("fingerprint must never expose raw secret", fp.toString().contains(rawSecret))
        assertEquals(64, fp.secretSha256.length)

        // 1. First call initializes session
        assertFalse(client.callTool(cfg1, secret = rawSecret, toolName = "t").isError)
        assertEquals(1, initCount)

        // 2. Identical config + secret reuses cached session (no new initialize)
        assertFalse(client.callTool(cfg1, secret = rawSecret, toolName = "t").isError)
        assertEquals(1, initCount)

        // 3. Secret change invalidates session -> new initialize
        assertFalse(client.callTool(cfg1, secret = "secret-beta-111111", toolName = "t").isError)
        assertEquals(2, initCount)

        // 4. URL change invalidates session -> new initialize
        val cfg2 = cfg1.copy(endpointUrl = "https://b.example.com/mcp")
        assertFalse(client.callTool(cfg2, secret = "secret-beta-111111", toolName = "t").isError)
        assertEquals(3, initCount)

        // 5. Auth type / custom header name change invalidates session -> new initialize
        val cfg3 = cfg2.copy(authType = McpAuthType.CUSTOM_HEADER, customHeaderName = "X-Api-Key")
        assertFalse(client.callTool(cfg3, secret = "secret-beta-111111", toolName = "t").isError)
        assertEquals(4, initCount)
    }

    // --- Auth headers ---

    @Test
    fun authHeaders_noneBearerCustomHeader_andControlCharProtectionWithoutLeakingSecret() = runBlocking {
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/list" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, toolsListResultJson(emptyList())))
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        // NONE
        assertTrue(client.discover(serverConfig(id = "n", authType = McpAuthType.NONE), secret = "ignored") is McpDiscoveryResult.Success)
        assertNull(transport.sent.last().header("Authorization"))

        // BEARER
        assertTrue(client.discover(serverConfig(id = "b", authType = McpAuthType.BEARER), secret = "tok_123") is McpDiscoveryResult.Success)
        assertEquals("Bearer tok_123", transport.sent.last().header("Authorization"))

        // BEARER with blank secret -> omitted cleanly
        assertTrue(client.discover(serverConfig(id = "b2", authType = McpAuthType.BEARER), secret = "   ") is McpDiscoveryResult.Success)
        assertNull(transport.sent.last().header("Authorization"))

        // CUSTOM_HEADER
        val customCfg = serverConfig(id = "c", authType = McpAuthType.CUSTOM_HEADER, customHeaderName = "X-Mcp-Key")
        assertTrue(client.discover(customCfg, secret = "key_456") is McpDiscoveryResult.Success)
        assertEquals("key_456", transport.sent.last().header("X-Mcp-Key"))
        assertNull(transport.sent.last().header("Authorization"))

        // Invalid control character in secret must fail WITHOUT leaking secret text
        val maliciousSecret = "my-secret\r\nX-Injected: evil"
        val badAuth = client.discover(serverConfig(id = "bad", authType = McpAuthType.BEARER), secret = maliciousSecret)
        assertTrue(badAuth is McpDiscoveryResult.Error)
        assertFalse("error must never echo secret", (badAuth as McpDiscoveryResult.Error).message.contains("my-secret"))
    }

    @Test
    fun customAuthHeader_rejectsNonTokenDelimitersAndReservedHeaders_evenWhenSecretIsEmpty_andNeverLeaksSecret() = runBlocking {
        val secretValue = "super-sensitive-custom-token-999"

        // 1. Disallowed HTTP delimiter characters (RFC 9110 §5.6.2) including colons, spaces, brackets, etc.
        val invalidHeaderNames = listOf(
            "X-Api:Key",
            "X Api Key",
            "X(Key)",
            "X<Key>",
            "X@Key",
            "X,Key",
            "X;Key",
            "X\\Key",
            "X\"Key",
            "X/Key",
            "X[Key]",
            "X?Key",
            "X=Key",
            "X{Key}"
        )
        for (badName in invalidHeaderNames) {
            val cfg = serverConfig(id = "inv-$badName", authType = McpAuthType.CUSTOM_HEADER, customHeaderName = badName)

            val withSecret = client.discover(cfg, secret = secretValue)
            assertTrue("expected Error for invalid header name '$badName'", withSecret is McpDiscoveryResult.Error)
            withSecret as McpDiscoveryResult.Error
            assertFalse("must never leak secret for '$badName'", withSecret.message.contains(secretValue))

            // Warning fix: invalid header name must still be diagnosed even when secret is empty/null.
            val withoutSecret = client.discover(cfg, secret = "")
            assertTrue("expected Error for invalid header name '$badName' with empty secret", withoutSecret is McpDiscoveryResult.Error)

            val callResult = client.callTool(cfg, secret = secretValue, toolName = "ping")
            assertTrue("callTool must reject invalid header name '$badName'", callResult.isError)
            assertFalse("callTool must never leak secret for '$badName'", callResult.content.contains(secretValue))
        }

        // 2. Reserved transport & MCP protocol headers must never be clobbered (case-insensitive).
        val reservedNames = listOf(
            "Accept",
            "content-type",
            "Content-Length",
            "Transfer-Encoding",
            "HOST",
            "Connection",
            "Mcp-Session-Id",
            "MCP-Protocol-Version",
            "mcp-protocol-version"
        )
        for (reserved in reservedNames) {
            val cfg = serverConfig(id = "res-$reserved", authType = McpAuthType.CUSTOM_HEADER, customHeaderName = reserved)

            val withSecret = client.discover(cfg, secret = secretValue)
            assertTrue("expected Error for reserved header '$reserved'", withSecret is McpDiscoveryResult.Error)
            withSecret as McpDiscoveryResult.Error
            assertTrue("error should explain header is reserved: ${withSecret.message}", withSecret.message.contains("reserved", ignoreCase = true))
            assertFalse("must never leak secret for '$reserved'", withSecret.message.contains(secretValue))

            val withoutSecret = client.discover(cfg, secret = null)
            assertTrue("expected Error for reserved header '$reserved' even when secret is null", withoutSecret is McpDiscoveryResult.Error)

            val callResult = client.callTool(cfg, secret = secretValue, toolName = "ping")
            assertTrue("callTool must reject reserved header '$reserved'", callResult.isError)
            assertFalse("callTool must never leak secret for '$reserved'", callResult.content.contains(secretValue))
        }

        assertTrue("no HTTP requests should be sent for rejected custom header names", transport.sent.isEmpty())
    }

    @Test
    fun httpErrorBody_extractsJsonRpcErrorMessageFromFull8KbBeforeTruncatingFallback() = runBlocking {
        // Put >300 bytes of extra data before `message` so truncating before JSON parsing would fail.
        val longData = "d".repeat(500)
        val body = """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"data":"$longData","message":"Missing required query parameter"}}"""
        transport.handler = { it.respond(400, "Bad Request", "application/json", body) }

        val err = client.discover(serverConfig()) as McpDiscoveryResult.Error

        assertEquals(400, err.httpCode)
        assertTrue("should extract JSON-RPC error message past 300-char offset: ${err.message}", err.message.contains("Missing required query parameter (-32602)"))
    }

    // --- Diagnostics: 401, 403, cleartext, timeout, invalid content-type, bad URL, JSON-RPC error ---

    @Test
    fun errorDiagnostics_coverAuthCleartextTimeoutContentTypeUrlAndJsonRpcError() = runBlocking {
        // 1. HTTP 401
        transport.handler = { it.respond(401, "Unauthorized", "text/plain", "bad token") }
        val err401 = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertEquals(401, err401.httpCode)
        assertTrue(err401.message.contains("401"))

        // 2. HTTP 403
        transport.handler = { it.respond(403, "Forbidden", "text/plain", "no scope") }
        val err403 = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertEquals(403, err403.httpCode)
        assertTrue(err403.message.contains("403"))

        // 3. Cleartext HTTP rejection (Android network_security_config.xml)
        transport.handler = {
            throw UnknownServiceException("CLEARTEXT communication to 192.168.1.5 not permitted by network security policy")
        }
        val cleartextErr = client.discover(serverConfig(url = "http://192.168.1.5:8080/mcp")) as McpDiscoveryResult.Error
        assertTrue(cleartextErr.message.contains("Cleartext HTTP", ignoreCase = true))
        assertTrue(cleartextErr.message.contains("https://"))

        // 4. Socket timeout & OkHttp callTimeout (InterruptedIOException)
        transport.handler = { throw SocketTimeoutException("Read timed out") }
        val timeoutErr = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertTrue(timeoutErr.message.contains("timed out", ignoreCase = true))

        transport.handler = { throw InterruptedIOException("timeout") }
        val callTimeoutErr = client.callTool(serverConfig(), secret = null, toolName = "slow")
        assertTrue(callTimeoutErr.isError)
        assertTrue(callTimeoutErr.content.contains("timed out", ignoreCase = true))

        // 5. Invalid Content-Type (text/html) and missing Content-Type
        transport.handler = { it.respond(200, "OK", "text/html; charset=utf-8", "<html>Login</html>") }
        val htmlErr = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertTrue(htmlErr.message.contains("Content-Type"))
        assertTrue(htmlErr.message.contains("text/html"))

        transport.handler = { it.respond(200, "OK", contentType = null, body = "{}") }
        val missingCtErr = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertTrue(missingCtErr.message.contains("Content-Type"))

        // 6. Invalid URL scheme
        val badScheme = client.discover(serverConfig(url = "ftp://files.example.com/mcp")) as McpDiscoveryResult.Error
        assertTrue(badScheme.message.contains("ftp"))

        // 7. JSON-RPC error response
        transport.handler = { req ->
            req.respond(
                200,
                "OK",
                "application/json",
                """{"jsonrpc":"2.0","id":${req.rpcId},"error":{"code":-32601,"message":"Method not found"}}"""
            )
        }
        val rpcErr = client.discover(serverConfig()) as McpDiscoveryResult.Error
        assertTrue(rpcErr.message.contains("-32601"))
        assertTrue(rpcErr.message.contains("Method not found"))

        // 8. tools/call preserves MCP result isError=true and maps JSON-RPC error cleanly
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/call" -> {
                    val tool = req.jsonBody!!.getJSONObject("params").getString("name")
                    if (tool == "soft_err") {
                        req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("permission denied", isError = true)))
                    } else {
                        req.respond(
                            code = 200,
                            body = """{"jsonrpc":"2.0","id":${req.rpcId},"error":{"code":-32602,"message":"Bad args"}}"""
                        )
                    }
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }
        val softErr = client.callTool(serverConfig(), secret = null, toolName = "soft_err")
        assertTrue(softErr.isError)
        assertEquals("permission denied", softErr.content)

        val callRpcErr = client.callTool(serverConfig(), secret = null, toolName = "hard_err")
        assertTrue(callRpcErr.isError)
        assertTrue(callRpcErr.content.contains("-32602"))
        assertTrue(callRpcErr.content.contains("Bad args"))
    }

    // --- closeSession & closeAllSessions ---

    @Test
    fun closeSession_sendsHttpDeleteWithSessionId_andCloseAllSessionsClearsCache() = runBlocking {
        transport.handler = { req ->
            when {
                req.method == "DELETE" -> req.respond(200, "OK", contentType = null)
                req.rpcMethod == "initialize" -> {
                    val sessionHeader = if (req.url.encodedPath.contains("stateful")) {
                        mapOf("Mcp-Session-Id" to "sess-to-close")
                    } else {
                        emptyMap()
                    }
                    req.respond(
                        code = 200,
                        body = jsonRpcResult(req.rpcId!!, initResultJson(protocolVersion = "2025-03-26")),
                        headers = sessionHeader
                    )
                }
                req.rpcMethod == "notifications/initialized" -> req.respond(202, "Accepted", contentType = null)
                req.rpcMethod == "tools/call" -> req.respond(200, body = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("ok")))
                else -> error("unexpected ${req.method} ${req.rpcMethod}")
            }
        }

        val stateful = serverConfig(id = "stateful", url = "https://mcp.example.com/stateful")
        val stateless = serverConfig(id = "stateless", url = "https://mcp.example.com/stateless")

        assertFalse(client.callTool(stateful, secret = null, toolName = "a").isError)
        assertFalse(client.callTool(stateless, secret = null, toolName = "b").isError)

        client.closeAllSessions()

        val deleteRequests = transport.sent.filter { it.method == "DELETE" }
        assertEquals("only stateful session with Mcp-Session-Id should send DELETE", 1, deleteRequests.size)
        assertEquals("https://mcp.example.com/stateful", deleteRequests.single().url.toString())
        assertEquals("sess-to-close", deleteRequests.single().header(McpClient.HEADER_SESSION_ID))
        assertEquals("2025-03-26", deleteRequests.single().header(McpClient.HEADER_PROTOCOL_VERSION))

        // Both sessions were evicted from cache, so subsequent calls trigger fresh initialize handshakes
        val initBefore = transport.sent.count { it.rpcMethod == "initialize" }
        assertFalse(client.callTool(stateful, secret = null, toolName = "a").isError)
        assertFalse(client.callTool(stateless, secret = null, toolName = "b").isError)
        assertEquals(initBefore + 2, transport.sent.count { it.rpcMethod == "initialize" })
    }

    @Test
    fun closeAllSessions_fansOutConcurrentlyAcrossServers() = runBlocking {
        val bothDeletesEntered = CountDownLatch(2)
        val bothDeletesConcurrent = AtomicBoolean(false)

        transport.handler = { req ->
            when {
                req.method == "DELETE" -> {
                    bothDeletesEntered.countDown()
                    if (bothDeletesEntered.await(3, TimeUnit.SECONDS)) {
                        bothDeletesConcurrent.set(true)
                    }
                    req.respond(200, "OK", contentType = null)
                }
                req.rpcMethod == "initialize" -> req.respond(
                    code = 200,
                    body = jsonRpcResult(req.rpcId!!, initResultJson()),
                    headers = mapOf("Mcp-Session-Id" to "sess-${req.url.encodedPath}")
                )
                req.rpcMethod == "notifications/initialized" -> req.respond(202, "Accepted", contentType = null)
                req.rpcMethod == "tools/call" -> req.respond(200, body = jsonRpcResult(req.rpcId!!, toolCallTextResultJson("ok")))
                else -> error("unexpected ${req.method} ${req.rpcMethod}")
            }
        }

        val s1 = serverConfig(id = "s1", url = "https://mcp.example.com/one")
        val s2 = serverConfig(id = "s2", url = "https://mcp.example.com/two")
        assertFalse(client.callTool(s1, secret = null, toolName = "a").isError)
        assertFalse(client.callTool(s2, secret = null, toolName = "b").isError)

        withTimeout(5_000) {
            client.closeAllSessions()
        }

        assertTrue("closeAllSessions must fan out DELETE requests concurrently", bothDeletesConcurrent.get())
        assertEquals(2, transport.sent.count { it.method == "DELETE" })
    }

    // --- Coroutine cancellation ---

    @Test
    fun cancellation_abortsInFlightCallImmediately_evenOnSingleThreadedIoDispatcher() = runBlocking {
        val started = CompletableDeferred<Unit>()
        transport.handler = { sent ->
            started.complete(Unit)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!sent.call.isCanceled() && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            throw IOException("Canceled")
        }

        // Single-threaded IO dispatcher proves cancellation is never starved behind the blocked OkHttp call.
        val singleThreadedClient = McpClient(
            baseHttpClient = OkHttpClient.Builder().addInterceptor(transport).build(),
            ioDispatcher = Dispatchers.IO.limitedParallelism(1)
        )

        val outcome = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                singleThreadedClient.discover(serverConfig())
                outcome.complete(null)
            } catch (e: Throwable) {
                outcome.complete(e)
            }
        }

        withTimeout(5_000) { started.await() }
        val cancelAt = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000

        val failure = outcome.await()
        assertTrue("expected CancellationException, got $failure", failure is CancellationException)
        assertTrue("in-flight call should cancel promptly (took ${elapsedMs}ms)", elapsedMs < 2_000)
        assertTrue("OkHttp call must be marked canceled", transport.sent.single().call.isCanceled())
    }

    @Test
    fun cancellation_abortsInFlightCallToolImmediately() = runBlocking {
        val toolCallStarted = CompletableDeferred<Unit>()
        transport.handler = { req ->
            when (req.rpcMethod) {
                "initialize" -> req.respond(code = 200, body = jsonRpcResult(req.rpcId!!, initResultJson()))
                "notifications/initialized" -> req.respond(code = 202, message = "Accepted", contentType = null)
                "tools/call" -> {
                    toolCallStarted.complete(Unit)
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!req.call.isCanceled() && System.nanoTime() < deadline) {
                        Thread.sleep(5)
                    }
                    throw IOException("Canceled")
                }
                else -> error("unexpected ${req.rpcMethod}")
            }
        }

        val outcome = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                client.callTool(serverConfig(), secret = null, toolName = "slow_op", argumentsJson = "{}")
                outcome.complete(null)
            } catch (e: Throwable) {
                outcome.complete(e)
            }
        }

        withTimeout(5_000) { toolCallStarted.await() }
        val cancelAt = System.nanoTime()
        job.cancelAndJoin()
        val elapsedMs = (System.nanoTime() - cancelAt) / 1_000_000

        val failure = outcome.await()
        assertTrue("expected CancellationException, got $failure", failure is CancellationException)
        assertTrue("in-flight callTool should cancel promptly (took ${elapsedMs}ms)", elapsedMs < 2_000)
        assertTrue("tools/call OkHttp call must be marked canceled", transport.sent.last().call.isCanceled())
    }
}
