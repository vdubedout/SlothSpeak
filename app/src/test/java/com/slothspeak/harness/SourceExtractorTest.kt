package com.slothspeak.harness

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SourceExtractorTest {

    @Test
    fun extract_parsesBraveFormattedTextResults() {
        val braveOutput = """
            1. Kotlin Coroutines Guide (2 days ago)
               URL: https://kotlinlang.org/docs/coroutines-guide.html
               Asynchronous programming with Kotlin coroutines.
               - Structured concurrency overview
            2. Kotlin (programming language)
               URL: https://en.wikipedia.org/wiki/Kotlin_(programming_language)
               Kotlin is a cross-platform, statically typed language.
            3. Release Notes (March 12, 2025)
               URL: https://www.example.com/releases
               - Highlights from the latest release
        """.trimIndent()

        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "tool-1",
                    callId = "call-1",
                    toolName = "brave_web_search",
                    kind = ToolBlockKind.WEB_SEARCH,
                    displayTitle = "Brave Web Search",
                    argumentsJson = """{"query":"kotlin coroutines"}""",
                    status = ToolBlockStatus.SUCCESS,
                    resultPreview = braveOutput
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(3, sources.size)

        assertEquals("Kotlin Coroutines Guide", sources[0].title)
        assertEquals("https://kotlinlang.org/docs/coroutines-guide.html", sources[0].url)
        assertEquals("kotlinlang.org", sources[0].domain)
        assertEquals("Asynchronous programming with Kotlin coroutines.", sources[0].snippet)
        assertEquals("2 days ago", sources[0].age)

        // Parenthetical in title that is not a date/age must be preserved.
        assertEquals("Kotlin (programming language)", sources[1].title)
        assertEquals("https://en.wikipedia.org/wiki/Kotlin_(programming_language)", sources[1].url)
        assertEquals("en.wikipedia.org", sources[1].domain)
        assertNull(sources[1].age)

        // Extra snippet used as fallback when description line is absent.
        assertEquals("Release Notes", sources[2].title)
        assertEquals("example.com", sources[2].domain)
        assertEquals("Highlights from the latest release", sources[2].snippet)
        assertEquals("March 12, 2025", sources[2].age)
    }

    @Test
    fun extract_parsesBraveJsonAndFiltersUnsafeThumbnails() {
        val braveJson = """
            {
              "web": {
                "results": [
                  {
                    "title": "Android <b>Compose</b> Docs",
                    "url": "https://developer.android.com/compose",
                    "description": "Modern toolkit for building native Android UI.",
                    "age": "1 week ago",
                    "thumbnail": { "src": "https://cdn.example.com/compose.png" }
                  },
                  {
                    "title": "Insecure Thumb Page",
                    "url": "https://example.org/http-thumb",
                    "description": "Has an http thumbnail that must be dropped.",
                    "thumbnail": { "src": "http://cdn.example.org/thumb.png" }
                  },
                  {
                    "title": "Loopback Thumb Page",
                    "url": "https://example.org/loopback-thumb",
                    "description": "Has a loopback thumbnail that must be dropped.",
                    "thumbnail": { "src": "https://127.0.0.1/secret.png" }
                  }
                ]
              }
            }
        """.trimIndent()

        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "tool-json",
                    callId = "call-json",
                    toolName = "brave_web_search",
                    kind = ToolBlockKind.WEB_SEARCH,
                    displayTitle = "Brave Web Search",
                    argumentsJson = """{"query":"compose"}""",
                    status = ToolBlockStatus.SUCCESS,
                    resultPreview = braveJson
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(3, sources.size)

        assertEquals("Android Compose Docs", sources[0].title)
        assertEquals("https://cdn.example.com/compose.png", sources[0].thumbnailUrl)
        assertEquals("1 week ago", sources[0].age)

        assertEquals("Insecure Thumb Page", sources[1].title)
        assertNull(sources[1].thumbnailUrl)

        assertEquals("Loopback Thumb Page", sources[2].title)
        assertNull(sources[2].thumbnailUrl)
    }

    @Test
    fun extract_includesSuccessfulHttpGetAndIgnoresPostAndErrors() {
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "http-get-ok",
                    callId = "c1",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"https://api.example.com/v1/status"}""",
                    status = ToolBlockStatus.SUCCESS,
                    httpDetails = HttpCallDetails(
                        method = "GET",
                        url = "https://api.example.com/v1/status",
                        statusCode = 200
                    ),
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "http-get-fallback-args",
                    callId = "c2",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"get","url":"https://www.docs.example.com/guide"}""",
                    status = ToolBlockStatus.SUCCESS,
                    httpDetails = null,
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "http-post-ignored",
                    callId = "c3",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP POST",
                    argumentsJson = """{"method":"POST","url":"https://api.example.com/v1/items"}""",
                    status = ToolBlockStatus.SUCCESS,
                    httpDetails = HttpCallDetails(
                        method = "POST",
                        url = "https://api.example.com/v1/items",
                        statusCode = 201
                    ),
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "http-get-error-ignored",
                    callId = "c4",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"https://api.example.com/v1/missing"}""",
                    status = ToolBlockStatus.ERROR,
                    httpDetails = HttpCallDetails(
                        method = "GET",
                        url = "https://api.example.com/v1/missing",
                        statusCode = 404
                    ),
                    isError = true
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(2, sources.size)

        assertEquals("https://api.example.com/v1/status", sources[0].url)
        assertEquals("api.example.com", sources[0].domain)
        assertEquals("api.example.com/v1/status", sources[0].title)

        assertEquals("https://www.docs.example.com/guide", sources[1].url)
        assertEquals("docs.example.com", sources[1].domain)
        assertEquals("docs.example.com/guide", sources[1].title)
    }

    @Test
    fun extract_extractsSafeHttpsUrlsFromMcpResults() {
        val mcpJsonResult = """
            {
              "resources": [
                {
                  "title": "RFC 9110 HTTP Semantics",
                  "uri": "https://www.rfc-editor.org/rfc/rfc9110",
                  "description": "Core HTTP specification."
                },
                {
                  "title": "Internal Admin",
                  "uri": "https://127.0.0.1:8443/admin"
                },
                {
                  "title": "Plaintext HTTP",
                  "uri": "http://insecure.example.com/doc"
                }
              ],
              "notes": "Also see https://docs.example.org/overview."
            }
        """.trimIndent()

        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "mcp-1",
                    callId = "m1",
                    toolName = "mcp__wiki__search",
                    kind = ToolBlockKind.MCP,
                    displayTitle = "search",
                    argumentsJson = """{"query":"http"}""",
                    status = ToolBlockStatus.SUCCESS,
                    resultPreview = mcpJsonResult,
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "mcp-err",
                    callId = "m2",
                    toolName = "mcp__wiki__search",
                    kind = ToolBlockKind.MCP,
                    displayTitle = "search",
                    argumentsJson = """{}""",
                    status = ToolBlockStatus.ERROR,
                    resultPreview = "Failed fetching https://should-ignore.example.com/err",
                    isError = true
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(2, sources.size)

        assertEquals("RFC 9110 HTTP Semantics", sources[0].title)
        assertEquals("https://www.rfc-editor.org/rfc/rfc9110", sources[0].url)
        assertEquals("rfc-editor.org", sources[0].domain)
        assertEquals("Core HTTP specification.", sources[0].snippet)

        assertEquals("https://docs.example.org/overview", sources[1].url)
        assertEquals("docs.example.org", sources[1].domain)
    }

    @Test
    fun extract_parsesMarkdownLinksAndBareUrlsWhileExcludingImagesAndCodeBlocks() {
        val markdown = """
            Read the [Compose **Guide**](https://developer.android.com/compose) and
            see ![Architecture diagram](https://cdn.example.com/diagram.png) for visuals.

            Linked image badge: [![Build Status](https://cdn.example.com/badge.png)](https://ci.example.com/builds/42)

            Wikipedia article (see https://en.wikipedia.org/wiki/Kotlin_(programming_language).).

            ```kotlin
            val ignored = "https://code-block.example.com/should-not-appear"
            ```
        """.trimIndent()

        val timeline = TurnTimeline(
            blocks = listOf(TurnBlock.Text(id = "text-1", markdown = markdown))
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(3, sources.size)

        assertEquals("Compose Guide", sources[0].title)
        assertEquals("https://developer.android.com/compose", sources[0].url)

        assertEquals("Build Status", sources[1].title)
        assertEquals("https://ci.example.com/builds/42", sources[1].url)

        assertEquals(
            "https://en.wikipedia.org/wiki/Kotlin_(programming_language)",
            sources[2].url
        )
        assertTrue(sources.none { it.url.contains("diagram.png") })
        assertTrue(sources.none { it.url.contains("badge.png") })
        assertTrue(sources.none { it.url.contains("code-block.example.com") })
    }

    @Test
    fun extract_deduplicatesByNormalizedUrlAndMergesRicherMetadata() {
        val braveJson = """
            {
              "web": {
                "results": [
                  {
                    "title": "Kotlin Coroutines Official Guide",
                    "url": "https://kotlinlang.org/docs/coroutines-guide.html/",
                    "description": "Comprehensive guide to structured concurrency.",
                    "age": "3 days ago",
                    "thumbnail": { "src": "https://cdn.kotlinlang.org/thumb.png" }
                  }
                ]
              }
            }
        """.trimIndent()

        val timeline = TurnTimeline(
            blocks = listOf(
                // Earlier HTTP GET has only generic host+path title and no snippet/age/thumbnail.
                TurnBlock.ToolCall(
                    id = "http-1",
                    callId = "h1",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"HTTPS://KOTLINLANG.ORG:443/docs/coroutines-guide.html#basics"}""",
                    status = ToolBlockStatus.SUCCESS,
                    httpDetails = HttpCallDetails(
                        method = "GET",
                        url = "HTTPS://KOTLINLANG.ORG:443/docs/coroutines-guide.html#basics",
                        statusCode = 200
                    )
                ),
                // Brave result adds rich title, snippet, age, and thumbnail to the same normalized URL.
                TurnBlock.ToolCall(
                    id = "brave-1",
                    callId = "b1",
                    toolName = "brave_web_search",
                    kind = ToolBlockKind.WEB_SEARCH,
                    displayTitle = "Brave Web Search",
                    argumentsJson = """{"query":"kotlin coroutines"}""",
                    status = ToolBlockStatus.SUCCESS,
                    resultPreview = braveJson
                ),
                // Later markdown link to the same URL must NOT clobber richer Brave metadata.
                TurnBlock.Text(
                    id = "text-1",
                    markdown = "More details at [here](https://kotlinlang.org/docs/coroutines-guide.html)."
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(1, sources.size)

        val merged = sources.single()
        assertEquals("Kotlin Coroutines Official Guide", merged.title)
        assertEquals("kotlinlang.org", merged.domain)
        assertEquals("Comprehensive guide to structured concurrency.", merged.snippet)
        assertEquals("3 days ago", merged.age)
        assertEquals("https://cdn.kotlinlang.org/thumb.png", merged.thumbnailUrl)
    }

    @Test
    fun extract_filtersUnsafeSchemesAndUnsafePrepopulatedThumbnails() {
        val timeline = TurnTimeline(
            sources = listOf(
                SourceItem(
                    title = "Prepopulated Safe Page",
                    url = "https://safe.example.com/article",
                    domain = "safe.example.com",
                    thumbnailUrl = "http://insecure.example.com/pic.jpg"
                ),
                SourceItem(
                    title = "XSS Source",
                    url = "javascript:alert(1)",
                    domain = ""
                ),
                SourceItem(
                    title = "Local File",
                    url = "file:///etc/passwd",
                    domain = ""
                )
            ),
            blocks = listOf(
                TurnBlock.Text(
                    id = "t1",
                    markdown = """
                        [js](javascript:alert(1))
                        [file](file:///data/data/com.slothspeak/db)
                        [intent](intent://scan/#Intent;end)
                        [content](content://com.android.contacts/data)
                        [mail](mailto:user@example.com)
                        [safe-http](http://legacy.example.com/page)
                        [safe-https](https://secure.example.com/page)
                    """.trimIndent()
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(3, sources.size)
        assertEquals("https://safe.example.com/article", sources[0].url)
        assertNull(sources[0].thumbnailUrl)
        assertEquals("http://legacy.example.com/page", sources[1].url)
        assertEquals("https://secure.example.com/page", sources[2].url)
    }

    @Test
    fun extractMarkdownImages_extractsSafeHttpsImagesAndBlocksUnsafeOnes() {
        val markdown = """
            ![Architecture Chart](https://cdn.example.com/chart.png "Quarterly chart")
            ![Duplicate no alt](https://cdn.example.com/chart.png)
            [![Badge](https://cdn.example.com/badge_(v2).png)](https://example.com/ci)
            ![Insecure HTTP](http://cdn.example.com/insecure.png)
            ![Loopback](https://127.0.0.1/local.png)
            ![Metadata](https://169.254.169.254/latest.png)
            ![Localhost](https://localhost/dev.png)
            ![JS](javascript:alert(1))
            ![Data](data:image/png;base64,AAAA)
            ```markdown
            ![CodeBlockImage](https://cdn.example.com/inside-fence.png)
            ```
        """.trimIndent()

        val images = SourceExtractor.extractMarkdownImages(markdown)
        assertEquals(2, images.size)

        assertEquals(MediaKind.REMOTE_IMAGE, images[0].kind)
        assertEquals("https://cdn.example.com/chart.png", images[0].uri)
        assertEquals("Architecture Chart", images[0].altText)
        assertTrue(images[0].id.startsWith("md-img-"))

        assertEquals(MediaKind.REMOTE_IMAGE, images[1].kind)
        assertEquals("https://cdn.example.com/badge_(v2).png", images[1].uri)
        assertEquals("Badge", images[1].altText)

        // Stable deterministic IDs across invocations
        assertEquals(images, SourceExtractor.extractMarkdownImages(markdown))
    }

    @Test
    fun extract_ignoresErrorCancelledAndInFlightToolBlocksEvenWhenIsErrorIsFalse() {
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "err-status",
                    callId = "c1",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"https://ignored-error.example.com/a"}""",
                    status = ToolBlockStatus.ERROR,
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "cancelled-status",
                    callId = "c2",
                    toolName = "brave_web_search",
                    kind = ToolBlockKind.WEB_SEARCH,
                    displayTitle = "Brave Web Search",
                    argumentsJson = """{"query":"test"}""",
                    status = ToolBlockStatus.CANCELLED,
                    resultPreview = "1. Cancelled Result\n   URL: https://ignored-cancelled.example.com/b\n   Snippet",
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "preparing-status",
                    callId = "c3",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"https://ignored-preparing.example.com/c"}""",
                    status = ToolBlockStatus.PREPARING,
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "running-status",
                    callId = "c4",
                    toolName = "mcp__docs__fetch",
                    kind = ToolBlockKind.MCP,
                    displayTitle = "fetch",
                    argumentsJson = """{}""",
                    status = ToolBlockStatus.RUNNING,
                    resultPreview = "https://ignored-running.example.com/d",
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "success-status",
                    callId = "c5",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    argumentsJson = """{"method":"GET","url":"https://accepted.example.com/ok"}""",
                    status = ToolBlockStatus.SUCCESS,
                    isError = false
                )
            )
        )

        val sources = SourceExtractor.extract(timeline)
        assertEquals(1, sources.size)
        assertEquals("https://accepted.example.com/ok", sources.single().url)
    }
}
