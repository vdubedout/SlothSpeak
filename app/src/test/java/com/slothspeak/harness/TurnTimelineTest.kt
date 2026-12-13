package com.slothspeak.harness

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.tools.plugins.BraveSearchPlugin
import com.slothspeak.tools.plugins.HttpRequestPlugin
import com.slothspeak.tools.plugins.MemoryToolsPlugin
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
class TurnTimelineTest {

    @Test
    fun roundTrip_allBlockVariantsSourcesMediaAndStoppedFlag() {
        val original = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(
                    id = "think-1",
                    text = "Let me search for weather and check the calendar.",
                    durationMs = 1250L,
                    isStreaming = false
                ),
                TurnBlock.ToolCall(
                    id = "tool-1",
                    callId = "call_http_1",
                    toolName = HttpRequestPlugin.TOOL_NAME,
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    subtitle = "api.example.com/v1/status",
                    argumentsJson = """{"method":"GET","url":"https://api.example.com/v1/status"}""",
                    status = ToolBlockStatus.SUCCESS,
                    durationMs = 210L,
                    resultPreview = """{"ok":true}""",
                    httpDetails = HttpCallDetails(
                        method = "GET",
                        url = "https://api.example.com/v1/status",
                        statusCode = 200,
                        contentType = "application/json",
                        responseSizeBytes = 11L,
                        sanitizedHeaders = mapOf("Accept" to "application/json"),
                        requestBodyPreview = null,
                        responseBodyPreview = """{"ok":true}"""
                    ),
                    isError = false
                ),
                TurnBlock.ToolCall(
                    id = "tool-2",
                    callId = "call_mcp_1",
                    toolName = "mcp__github__list_issues",
                    kind = ToolBlockKind.MCP,
                    displayTitle = "list_issues",
                    subtitle = "GitHub",
                    argumentsJson = """{"repo":"slothspeak"}""",
                    status = ToolBlockStatus.AWAITING_APPROVAL,
                    durationMs = 0L,
                    resultPreview = "",
                    mcpDetails = McpCallDetails(
                        serverName = "GitHub",
                        serverSlug = "github",
                        rawToolName = "list_issues",
                        readOnlyHint = true,
                        destructiveHint = false
                    ),
                    isError = false
                ),
                TurnBlock.Steer(
                    id = "steer-1",
                    text = "Only include open issues from this week.",
                    timestampMs = 1_700_000_005_000L,
                    status = SteerStatus.APPLIED
                ),
                TurnBlock.Text(
                    id = "text-1",
                    markdown = "## Summary\nHere are the open issues.",
                    isStreaming = false
                )
            ),
            sources = listOf(
                SourceItem(
                    title = "Sloth Habitat Guide",
                    url = "https://example.com/sloths",
                    domain = "example.com",
                    snippet = "Sloths live in tropical rainforests.",
                    age = "2 days ago",
                    thumbnailUrl = "https://example.com/sloths.jpg"
                )
            ),
            media = listOf(
                MediaAttachment(
                    id = "media-1",
                    kind = MediaKind.REMOTE_IMAGE,
                    uri = "https://example.com/chart.png",
                    altText = "Weekly chart",
                    sourceToolCallId = "call_http_1"
                ),
                MediaAttachment(
                    id = "media-2",
                    kind = MediaKind.LOCAL_FILE_IMAGE,
                    uri = "file:///data/user/0/com.slothspeak/files/out.png",
                    altText = null,
                    sourceToolCallId = null
                )
            ),
            wasStopped = true
        )

        val json = TurnTimeline.toJson(original)
        val restored = TurnTimeline.fromJson(json)

        assertEquals(original, restored)
    }

    @Test
    fun isStreaming_alwaysDeserializesAsFalse() {
        val streamingTimeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(id = "t1", text = "thinking", isStreaming = true),
                TurnBlock.Text(id = "txt1", markdown = "partial", isStreaming = true)
            )
        )
        val roundTripped = TurnTimeline.fromJson(TurnTimeline.toJson(streamingTimeline))!!
        assertFalse((roundTripped.blocks[0] as TurnBlock.Thinking).isStreaming)
        assertFalse((roundTripped.blocks[1] as TurnBlock.Text).isStreaming)

        val rawWithStreamingTrue = """
            {
              "blocks": [
                {"type": "thinking", "id": "t2", "text": "raw", "isStreaming": true},
                {"type": "text", "id": "txt2", "markdown": "hello", "isStreaming": true}
              ],
              "wasStopped": false
            }
        """.trimIndent()
        val parsed = TurnTimeline.fromJson(rawWithStreamingTrue)!!
        assertFalse((parsed.blocks[0] as TurnBlock.Thinking).isStreaming)
        assertFalse((parsed.blocks[1] as TurnBlock.Text).isStreaming)
    }

    @Test
    fun sanitizeHeaders_stripsSensitiveHeadersAndNeverPersistsInJson() {
        val input = linkedMapOf(
            "Accept" to "application/json",
            "Authorization" to "Bearer super-secret-token",
            "Proxy-Authorization" to "Basic xyz",
            "X-API-Key" to "key-123",
            "Api-Key" to "key-456",
            "Cookie" to "session=abc",
            "Set-Cookie" to "session=def",
            "X-Auth-Token" to "tok-1",
            "X-Subscription-Token" to "brave-secret",
            "X-My-Secret" to "shh",
            "X-User-Credential" to "cred",
            "X-Admin-Password" to "pw",
            "Content-Type" to "application/json",
            "X-Request-Id" to "req-42"
        )

        val sanitized = sanitizeHeaders(input)
        assertEquals(
            mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "X-Request-Id" to "req-42"
            ),
            sanitized
        )

        // Verify toJson defensively strips any sensitive headers passed inside HttpCallDetails
        val timelineWithSecrets = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "tool-sec",
                    callId = "call-sec",
                    toolName = HttpRequestPlugin.TOOL_NAME,
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP POST",
                    argumentsJson = """{"method":"POST","url":"https://api.example.com/items"}""",
                    status = ToolBlockStatus.SUCCESS,
                    httpDetails = HttpCallDetails(
                        method = "POST",
                        url = "https://api.example.com/items",
                        sanitizedHeaders = input
                    )
                )
            )
        )

        val json = TurnTimeline.toJson(timelineWithSecrets)
        assertFalse(json.contains("super-secret-token"))
        assertFalse(json.contains("brave-secret"))
        assertFalse(json.contains("key-123"))
        assertFalse(json.contains("session=abc"))
        assertFalse(json.contains("Authorization"))

        val restoredTool = TurnTimeline.fromJson(json)!!.blocks.single() as TurnBlock.ToolCall
        assertEquals(
            mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "X-Request-Id" to "req-42"
            ),
            restoredTool.httpDetails!!.sanitizedHeaders
        )
    }

    @Test
    fun fromJson_malformedReturnsNull_andSkipsUnknownBlockTypes() {
        assertNull(TurnTimeline.fromJson(null))
        assertNull(TurnTimeline.fromJson(""))
        assertNull(TurnTimeline.fromJson("   "))
        assertNull(TurnTimeline.fromJson("null"))
        assertNull(TurnTimeline.fromJson("{not valid json"))
        assertNull(TurnTimeline.fromJson("[1, 2, 3]"))
        assertNull(TurnTimeline.fromJson("""{"blocks": "not-an-array"}"""))

        val futureJson = """
            {
              "blocks": [
                {"type": "thinking", "id": "b1", "text": "Plan"},
                {"type": "future_canvas_widget", "id": "b2", "payload": {"foo": "bar"}},
                {"type": "text", "id": "b3", "markdown": "Done"}
              ],
              "sources": [],
              "media": [],
              "wasStopped": false
            }
        """.trimIndent()
        val parsed = TurnTimeline.fromJson(futureJson)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.blocks.size)
        assertEquals(TurnBlock.Thinking(id = "b1", text = "Plan"), parsed.blocks[0])
        assertEquals(TurnBlock.Text(id = "b3", markdown = "Done"), parsed.blocks[1])
    }

    @Test
    fun fromJson_skipsUnknownFutureMediaKindAndInvalidEntries_preservingValidItems() {
        val futureMediaJson = """
            {
              "blocks": [
                {"type": "thinking", "id": "b1", "text": "Checking media"},
                {"type": "text", "id": "b2", "markdown": "Here is the chart."}
              ],
              "sources": [
                {"title": "Chart Source", "url": "https://example.com/data", "domain": "example.com"}
              ],
              "media": [
                {"id": "m-valid-1", "kind": "REMOTE_IMAGE", "uri": "https://example.com/chart.png", "altText": "Chart"},
                {"id": "m-future", "kind": "AUDIO_CLIP", "uri": "https://example.com/clip.mp3", "altText": "Future audio"},
                {"id": "", "kind": "LOCAL_FILE_IMAGE", "uri": "media/1/a.png"},
                {"id": "m-blank-uri", "kind": "LOCAL_FILE_IMAGE", "uri": "   "},
                {"id": "m-valid-2", "kind": "LOCAL_FILE_IMAGE", "uri": "media/1/chart.png", "sourceToolCallId": "call_1"}
              ],
              "wasStopped": false
            }
        """.trimIndent()

        val parsed = TurnTimeline.fromJson(futureMediaJson)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.blocks.size)
        assertEquals(1, parsed.sources.size)
        assertEquals("Chart Source", parsed.sources[0].title)
        assertEquals(
            listOf(
                MediaAttachment(
                    id = "m-valid-1",
                    kind = MediaKind.REMOTE_IMAGE,
                    uri = "https://example.com/chart.png",
                    altText = "Chart"
                ),
                MediaAttachment(
                    id = "m-valid-2",
                    kind = MediaKind.LOCAL_FILE_IMAGE,
                    uri = "media/1/chart.png",
                    sourceToolCallId = "call_1"
                )
            ),
            parsed.media
        )
    }

    @Test
    fun classifyToolKind_andMetadataHelpers() {
        assertEquals(ToolBlockKind.MCP, classifyToolKind("mcp__github__list_issues"))
        assertEquals(ToolBlockKind.HTTP, classifyToolKind(HttpRequestPlugin.TOOL_NAME))
        assertEquals(ToolBlockKind.WEB_SEARCH, classifyToolKind(BraveSearchPlugin.TOOL_NAME))
        assertEquals(ToolBlockKind.MEMORY, classifyToolKind(MemoryToolsPlugin.SEARCH_TOOL_NAME))
        assertEquals(ToolBlockKind.MEMORY, classifyToolKind(MemoryToolsPlugin.READ_TOOL_NAME))
        assertEquals(ToolBlockKind.OTHER, classifyToolKind("custom_tool"))

        val mcp = deriveMcpCallDetails("mcp__github__list_issues")
        assertEquals(
            McpCallDetails(
                serverName = "github",
                serverSlug = "github",
                rawToolName = "list_issues"
            ),
            mcp
        )

        val http = deriveHttpCallDetails(
            """{"method":"post","url":"https://api.example.com/v1/posts?draft=1","headers":{"Accept":"application/json","Authorization":"Bearer secret"},"body":"{\"hi\":1}"}"""
        )
        assertNotNull(http)
        assertEquals("POST", http!!.method)
        assertEquals("https://api.example.com/v1/posts?draft=1", http.url)
        assertEquals(mapOf("Accept" to "application/json"), http.sanitizedHeaders)
        assertEquals("""{"hi":1}""", http.requestBodyPreview)
        assertEquals("HTTP POST", deriveToolDisplayTitle(HttpRequestPlugin.TOOL_NAME, "", httpDetails = http))
        assertEquals("api.example.com/v1/posts", deriveToolSubtitle(HttpRequestPlugin.TOOL_NAME, "", httpDetails = http))
    }

    @Test
    fun fromLegacy_convertsReasoningToolsAndAnswer() {
        val entries = listOf(
            ToolTraceEntry(
                name = BraveSearchPlugin.TOOL_NAME,
                argumentsJson = """{"query":"sloth habitat","count":5}""",
                resultPreview = "1. Three-toed sloth...",
                isError = false,
                durationMs = 150L
            ),
            ToolTraceEntry(
                name = HttpRequestPlugin.TOOL_NAME,
                argumentsJson = """{"method":"POST","url":"https://api.example.com/v1/notes","headers":{"X-Api-Key":"secret","Content-Type":"application/json"}}""",
                resultPreview = "HTTP 500 Internal Server Error",
                isError = true,
                durationMs = 80L
            ),
            ToolTraceEntry(
                name = "mcp__notes__create_note",
                argumentsJson = """{"title":"Sloths"}""",
                resultPreview = "Created note #12",
                isError = false,
                durationMs = 60L
            ),
            ToolTraceEntry(
                name = MemoryToolsPlugin.SEARCH_TOOL_NAME,
                argumentsJson = """{"query":"rainforest"}""",
                resultPreview = "Found 1 memory",
                isError = false,
                durationMs = 15L
            )
        )

        val timeline = TurnTimeline.fromLegacy(
            reasoningText = "First I will search the web, then save a note.",
            toolCallsJson = ToolTraceEntry.toJson(entries),
            answerText = "Sloths live in Central and South American rainforests."
        )

        assertEquals(6, timeline.blocks.size)

        val thinking = timeline.blocks[0] as TurnBlock.Thinking
        assertEquals("legacy-thinking", thinking.id)
        assertEquals("First I will search the web, then save a note.", thinking.text)
        assertFalse(thinking.isStreaming)

        val brave = timeline.blocks[1] as TurnBlock.ToolCall
        assertEquals(ToolBlockKind.WEB_SEARCH, brave.kind)
        assertEquals(ToolBlockStatus.SUCCESS, brave.status)
        assertEquals("Brave Web Search", brave.displayTitle)
        assertEquals("sloth habitat", brave.subtitle)
        assertFalse(brave.isError)

        val http = timeline.blocks[2] as TurnBlock.ToolCall
        assertEquals(ToolBlockKind.HTTP, http.kind)
        assertEquals(ToolBlockStatus.ERROR, http.status)
        assertEquals("HTTP POST", http.displayTitle)
        assertEquals("api.example.com/v1/notes", http.subtitle)
        assertTrue(http.isError)
        assertEquals(mapOf("Content-Type" to "application/json"), http.httpDetails!!.sanitizedHeaders)

        val mcp = timeline.blocks[3] as TurnBlock.ToolCall
        assertEquals(ToolBlockKind.MCP, mcp.kind)
        assertEquals("create_note", mcp.displayTitle)
        assertEquals("notes", mcp.subtitle)
        assertEquals("notes", mcp.mcpDetails!!.serverSlug)

        val memory = timeline.blocks[4] as TurnBlock.ToolCall
        assertEquals(ToolBlockKind.MEMORY, memory.kind)
        assertEquals("Search Memory", memory.displayTitle)
        assertEquals("rainforest", memory.subtitle)

        val answer = timeline.blocks[5] as TurnBlock.Text
        assertEquals("legacy-text", answer.id)
        assertEquals("Sloths live in Central and South American rainforests.", answer.markdown)
        assertFalse(answer.isStreaming)
    }

    @Test
    fun resolvedTimeline_prefersTimelineJsonAndFallsBackToLegacy() {
        val explicit = TurnTimeline(
            blocks = listOf(TurnBlock.Text(id = "t1", markdown = "From timelineJson")),
            wasStopped = true
        )
        val withTimeline = QAPair(
            conversationId = 1L,
            questionText = "q",
            answerText = "legacy answer",
            responseId = "r1",
            model = "m",
            timelineJson = TurnTimeline.toJson(explicit)
        )
        assertEquals(explicit, withTimeline.resolvedTimeline())

        val legacyOnly = QAPair(
            conversationId = 1L,
            questionText = "q",
            answerText = "legacy answer",
            responseId = "r1",
            model = "m",
            reasoningText = "legacy thought",
            timelineJson = null
        )
        val resolvedLegacy = legacyOnly.resolvedTimeline()
        assertEquals(2, resolvedLegacy.blocks.size)
        assertTrue(resolvedLegacy.blocks[0] is TurnBlock.Thinking)
        assertTrue(resolvedLegacy.blocks[1] is TurnBlock.Text)
    }
}
