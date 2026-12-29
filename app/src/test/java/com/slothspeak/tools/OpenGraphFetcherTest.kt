package com.slothspeak.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class OpenGraphFetcherTest {

    private class ScriptedHttpInterceptor : Interceptor {
        var handler: (okhttp3.Request) -> Response = { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/html; charset=utf-8")
                .body("<html><head><title>Default</title></head></html>".toResponseBody("text/html".toMediaType()))
                .build()
        }
        val requestCount = AtomicInteger(0)

        override fun intercept(chain: Interceptor.Chain): Response {
            requestCount.incrementAndGet()
            return handler(chain.request())
        }
    }

    private fun htmlResponse(request: okhttp3.Request, html: String, code: Int = 200, contentType: String = "text/html; charset=utf-8"): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .header("Content-Type", contentType)
            .body(html.toResponseBody(contentType.toMediaType()))
            .build()
    }

    @Test
    fun fetch_parsesOpenGraphTagsEntitiesAndResolvesRelativeImage() = runBlocking {
        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            htmlResponse(
                req,
                """
                <!doctype html>
                <html>
                <head>
                  <meta content="Kotlin &amp; Coroutines &#39;Guide&#39;" property="og:title" />
                  <meta property='og:description' content="Fast &lt;async&gt; &quot;code&quot; &apos;here&apos;" />
                  <meta property="og:image" content="/assets/preview.png" />
                  <title>Fallback Title</title>
                </head>
                <body>Hello</body>
                </html>
                """.trimIndent()
            )
        }
        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())

        val meta = fetcher.fetch("https://www.example.com/docs/coroutines")
        assertNotNull(meta)
        assertEquals("https://www.example.com/docs/coroutines", meta!!.url)
        assertEquals("example.com", meta.domain)
        assertEquals("Kotlin & Coroutines 'Guide'", meta.title)
        assertEquals("Fast <async> \"code\" 'here'", meta.description)
        assertEquals("https://www.example.com/assets/preview.png", meta.imageUrl)
    }

    @Test
    fun fetch_fallsBackToTitleAndMetaDescription() = runBlocking {
        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            htmlResponse(
                req,
                """
                <html><head>
                  <title>  Page   Title  </title>
                  <meta name="description" content="Plain meta description">
                </head></html>
                """.trimIndent()
            )
        }
        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())

        val meta = fetcher.fetch("https://docs.example.org/page")
        assertNotNull(meta)
        assertEquals("Page Title", meta!!.title)
        assertEquals("Plain meta description", meta.description)
        assertNull(meta.imageUrl)
    }

    @Test
    fun fetch_dropsUnsafeOgImageUrls() = runBlocking {
        val unsafeImages = listOf(
            "http://cdn.example.com/img.png",
            "javascript:alert(1)",
            "https://127.0.0.1/img.png",
            "https://169.254.169.254/latest.png",
            "https://localhost/img.png"
        )
        for (img in unsafeImages) {
            val api = ScriptedHttpInterceptor()
            api.handler = { req ->
                htmlResponse(
                    req,
                    """<html><head><meta property="og:title" content="Safe Page"><meta property="og:image" content="$img"></head></html>"""
                )
            }
            val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())
            val meta = fetcher.fetch("https://example.com/test")
            assertNotNull(meta)
            assertNull("Expected unsafe image to be dropped: $img", meta!!.imageUrl)
        }
    }

    @Test
    fun fetch_enforces128KbMaxHeadCapAndStopsOnHeadClose() = runBlocking {
        val bytesReadCounter = AtomicInteger(0)
        val totalPayloadSize = 512 * 1024 // 512 KB
        val headSnippet = """<html><head><meta property="og:title" content="Big Page">"""
        val bigComment = "<!--" + "x".repeat(totalPayloadSize) + "-->"
        val fullBytes = (headSnippet + bigComment).toByteArray(Charsets.UTF_8)

        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            val countingBody = object : ResponseBody() {
                override fun contentType() = "text/html; charset=utf-8".toMediaType()
                override fun contentLength() = fullBytes.size.toLong()
                override fun source(): BufferedSource {
                    val inner = Buffer().write(fullBytes)
                    return object : ForwardingSource(inner) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val n = super.read(sink, byteCount)
                            if (n > 0) bytesReadCounter.addAndGet(n.toInt())
                            return n
                        }
                    }.buffer()
                }
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/html; charset=utf-8")
                .body(countingBody)
                .build()
        }

        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())
        val meta = fetcher.fetch("https://example.com/huge")

        assertNotNull(meta)
        assertEquals("Big Page", meta!!.title)
        assertTrue(
            "Expected read bytes <= 131072, was ${bytesReadCounter.get()}",
            bytesReadCounter.get() <= OpenGraphFetcher.MAX_HEAD_BYTES
        )
    }

    @Test
    fun fetch_stopsReadingEarlyOnceHeadCloseTagIsSeen() = runBlocking {
        val bytesReadCounter = AtomicInteger(0)
        val head = """<html><head><meta property="og:title" content="Early Stop"></head><body>"""
        val hugeBody = "x".repeat(512 * 1024) + "</body></html>"
        val fullBytes = (head + hugeBody).toByteArray(Charsets.UTF_8)

        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            val countingBody = object : ResponseBody() {
                override fun contentType() = "text/html; charset=utf-8".toMediaType()
                override fun contentLength() = fullBytes.size.toLong()
                override fun source(): BufferedSource {
                    val inner = Buffer().write(fullBytes)
                    return object : ForwardingSource(inner) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            val n = super.read(sink, byteCount)
                            if (n > 0) bytesReadCounter.addAndGet(n.toInt())
                            return n
                        }
                    }.buffer()
                }
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/html; charset=utf-8")
                .body(countingBody)
                .build()
        }

        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())
        val meta = fetcher.fetch("https://example.com/early-stop")

        assertNotNull(meta)
        assertEquals("Early Stop", meta!!.title)
        assertTrue(
            "Expected early stop well under 16 KB, read ${bytesReadCounter.get()} bytes",
            bytesReadCounter.get() <= 16_384
        )
    }

    @Test
    fun fetch_usesLruCacheAndEvictsOldestWhenCapacityExceeded() = runBlocking {
        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            htmlResponse(req, """<html><head><title>Title for ${req.url.encodedPath}</title></head></html>""")
        }
        val fetcher = OpenGraphFetcher(
            httpClient = OkHttpClient.Builder().addInterceptor(api).build(),
            maxCacheEntries = 2
        )

        val a1 = fetcher.fetch("https://example.com/a")
        val a2 = fetcher.fetch("https://example.com/a")
        assertEquals(a1, a2)
        assertEquals(1, api.requestCount.get())

        fetcher.fetch("https://example.com/b")
        // Touch /a so /b becomes the least-recently-used entry.
        fetcher.fetch("https://example.com/a")
        assertEquals(2, api.requestCount.get())

        // Adding /c evicts /b while keeping /a.
        fetcher.fetch("https://example.com/c")
        assertEquals(3, api.requestCount.get())

        fetcher.fetch("https://example.com/a")
        assertEquals(3, api.requestCount.get())

        fetcher.fetch("https://example.com/b")
        assertEquals(4, api.requestCount.get())
    }

    @Test
    fun fetch_returnsNullOnNetworkErrorHttpErrorNonHtmlAndUnsafePageUrl() = runBlocking {
        val api = ScriptedHttpInterceptor()
        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())

        // Unsafe page URL rejected before any network call.
        assertNull(fetcher.fetch("http://example.com/insecure"))
        assertNull(fetcher.fetch("https://127.0.0.1/local"))
        assertEquals(0, api.requestCount.get())

        // HTTP 404
        api.handler = { req -> htmlResponse(req, "Not found", code = 404) }
        assertNull(fetcher.fetch("https://example.com/missing"))

        // Non-HTML content type
        api.handler = { req -> htmlResponse(req, "{}", code = 200, contentType = "application/json") }
        assertNull(fetcher.fetch("https://example.com/api.json"))

        // Network IOException
        api.handler = { throw IOException("timeout") }
        assertNull(fetcher.fetch("https://example.com/timeout"))
    }

    @Test
    fun fetch_propagatesCancellationException() = runBlocking {
        val api = ScriptedHttpInterceptor()
        api.handler = { req ->
            Thread.sleep(200)
            htmlResponse(req, "<html><head><title>Slow</title></head></html>")
        }
        val fetcher = OpenGraphFetcher(OkHttpClient.Builder().addInterceptor(api).build())

        val job = async { fetcher.fetch("https://example.com/slow") }
        delay(20)
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected
        }
    }
}
