package com.slothspeak.api

import com.slothspeak.data.CompatibleProviderConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cache concurrency regression for [OpenAiCompatibleClient]: `SlothSpeakService` summarises
 * the previous conversation in the background on `Dispatchers.IO` while the next turn's agent
 * loop goes through the same client. Under contention the per-base-URL OkHttp client and
 * Retrofit service must be built exactly once, every caller must succeed, and an invalid
 * base URL must fail cleanly without leaving a poisoned entry in the cache.
 *
 * Plain JVM test (no Robolectric): the client has no Android dependencies once the API key
 * lookup is injected. A tiny loopback HTTP responder stands in for the provider.
 */
class OpenAiCompatibleClientCacheTest {

    private companion object {
        const val THREADS = 32
    }

    private lateinit var server: PongServer

    @Before
    fun setUp() {
        server = PongServer().start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun provider(baseUrl: String) = CompatibleProviderConfig(
        id = "test",
        displayName = "Test",
        baseUrl = baseUrl,
        modelId = "test-model",
        thinkingEnabled = false,
        sendThinkingParams = false
    )

    /** Runs [block] on [THREADS] OS threads released together by a barrier (maximum contention). */
    private fun concurrently(block: () -> Unit) {
        val pool = Executors.newFixedThreadPool(THREADS)
        val barrier = CyclicBarrier(THREADS)
        try {
            val tasks = (1..THREADS).map { Callable { barrier.await(); block() } }
            pool.invokeAll(tasks).forEach { it.get() } // re-throws the first failure
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentCallsBuildOneCachedServiceAndAllSucceed() {
        val client = OpenAiCompatibleClient { "key-$it" }
        val provider = provider("http://127.0.0.1:${server.port}/v1")
        val answers = Collections.synchronizedList(mutableListOf<String>())
        // Warm up OkHttp/Retrofit/Moshi class loading under a *different* cache key, so the
        // barrier-released threads below race on an even footing instead of queuing behind
        // the first thread's class loading (which would hide a getOrPut race).
        runBlocking {
            assertEquals("pong", client.createResponse("warm-up", emptyList(), provider.copy(id = "warm-up"), "system").answerText)
        }

        concurrently {
            val result = runBlocking { client.createResponse("ping", emptyList(), provider, "system") }
            answers.add(result.answerText)
        }

        assertEquals(List(THREADS) { "pong" }, answers.sorted())
        assertEquals(THREADS + 1, server.requests.get())
        // Every caller shared one OkHttp client + one Retrofit service for the provider under
        // test (plus the warm-up entry): with HashMap.getOrPut several threads would each have
        // built their own service before losing putIfAbsent.
        assertEquals(2 to 2, client.cacheSizesForTest())
        assertEquals(2, client.serviceBuildsForTest.get())
    }

    @Test
    fun distinctApiKeysGetDistinctCacheEntries() {
        val client = OpenAiCompatibleClient { it }
        val baseUrl = "http://127.0.0.1:${server.port}/v1"

        val first = runBlocking {
            client.createResponse("ping", emptyList(), provider(baseUrl).copy(id = "a"), "system")
        }
        val second = runBlocking {
            client.createResponse("ping", emptyList(), provider(baseUrl).copy(id = "b"), "system")
        }

        assertEquals("pong", first.answerText)
        assertEquals("pong", second.answerText)
        // Same base URL, different key → separate OkHttp clients (auth interceptors) and services.
        assertEquals(2 to 2, client.cacheSizesForTest())
        assertEquals(2, client.serviceBuildsForTest.get())
    }

    @Test
    fun invalidBaseUrlFailsCleanlyUnderConcurrencyAndCachesNoService() {
        val client = OpenAiCompatibleClient { null }
        val provider = provider(":: not a url ::")
        val messages = Collections.synchronizedList(mutableListOf<String>())

        concurrently {
            try {
                runBlocking { client.createResponse("ping", emptyList(), provider, "system") }
                messages.add("no exception")
            } catch (e: ApiException) {
                messages.add(e.message ?: "")
            }
        }

        // Every caller gets the friendly, non-retryable error — never an
        // IllegalArgumentException / ConcurrentModificationException leaking from the cache.
        val expected = "Invalid base URL for Test. Please check the URL in Settings."
        assertTrue(messages.toString(), messages.all { it == expected })
        // The failed Retrofit build is not cached: every caller retried (THREADS attempts) and
        // the next attempt will re-validate the URL as well.
        assertEquals(0, client.cacheSizesForTest().second)
        assertEquals(THREADS, client.serviceBuildsForTest.get())
        assertEquals(0, server.requests.get())
    }
}

/**
 * Minimal HTTP/1.1 responder on an ephemeral loopback port: drains whatever request arrives
 * and answers with [PONG_BODY], closing the connection afterwards (`Connection: close`).
 */
private class PongServer : Closeable {
    private companion object {
        const val PONG_BODY =
            """{"id":"resp-1","choices":[{"index":0,"message":{"role":"assistant","content":"pong"},""" +
                """"finish_reason":"stop"}]}"""
    }

    private val serverSocket = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val acceptor = Executors.newSingleThreadExecutor()
    val requests = AtomicInteger()

    val port: Int get() = serverSocket.localPort

    fun start(): PongServer {
        acceptor.execute {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                executor.execute { serve(socket) }
            }
        }
        return this
    }

    private fun serve(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10_000
            val input = BufferedInputStream(s.getInputStream())
            // Request line, then headers until the blank line, then the JSON body.
            var contentLength = 0
            var line = input.readLine()
            while (!line.isNullOrEmpty()) {
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(':').trim().toInt()
                }
                line = input.readLine()
            }
            repeat(contentLength) { if (input.read() < 0) throw EOFException("truncated body") }
            requests.incrementAndGet()

            val body = PONG_BODY.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            s.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                write(body)
                flush()
            }
        }
    }

    /** One CRLF/LF-terminated line, or null at end of stream. */
    private fun InputStream.readLine(): String? {
        val out = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return if (out.isEmpty()) null else out.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) out.append(c.toChar())
        }
        return out.toString()
    }

    override fun close() {
        serverSocket.close()
        executor.shutdownNow()
        acceptor.shutdownNow()
    }
}
