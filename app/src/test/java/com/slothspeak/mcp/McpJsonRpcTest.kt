package com.slothspeak.mcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.api.toChatTool
import com.slothspeak.tools.ToolDefinition
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Unit tests for [McpJsonRpc] request builders, JSON-RPC / SSE parsers, schema normalization,
 * and `tools/call` content-block formatting. Runs under Robolectric for real `org.json`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class McpJsonRpcTest {

    // --- Request builders ---

    @Test
    fun buildInitializeRequest_matchesMcp20250618Shape() {
        val json = JSONObject(McpJsonRpc.buildInitializeRequest(id = 42L))

        assertEquals("2.0", json.getString("jsonrpc"))
        assertEquals(42L, json.getLong("id"))
        assertEquals("initialize", json.getString("method"))

        val params = json.getJSONObject("params")
        assertEquals("2025-06-18", params.getString("protocolVersion"))
        assertEquals(0, params.getJSONObject("capabilities").length())

        val clientInfo = params.getJSONObject("clientInfo")
        assertEquals("SlothSpeak", clientInfo.getString("name"))
        assertTrue(clientInfo.getString("version").isNotBlank())
    }

    @Test
    fun buildInitializedNotification_hasNoId() {
        val json = JSONObject(McpJsonRpc.buildInitializedNotification())

        assertEquals("2.0", json.getString("jsonrpc"))
        assertEquals("notifications/initialized", json.getString("method"))
        assertFalse("JSON-RPC notifications must not contain 'id'", json.has("id"))
    }

    @Test
    fun buildToolsListRequest_withAndWithoutCursor() {
        val first = JSONObject(McpJsonRpc.buildToolsListRequest(id = 1L))
        assertEquals("2.0", first.getString("jsonrpc"))
        assertEquals(1L, first.getLong("id"))
        assertEquals("tools/list", first.getString("method"))
        assertFalse(first.getJSONObject("params").has("cursor"))

        val paged = JSONObject(McpJsonRpc.buildToolsListRequest(id = 2L, cursor = "abc-cursor"))
        assertEquals(2L, paged.getLong("id"))
        assertEquals("abc-cursor", paged.getJSONObject("params").getString("cursor"))
    }

    @Test
    fun buildToolsCallRequest_andParseArgumentsObject() {
        val args = McpJsonRpc.parseArgumentsObject("""{"city":"Tokyo","units":"metric"}""")
        val json = JSONObject(McpJsonRpc.buildToolsCallRequest(id = 7L, toolName = "get_weather", arguments = args))

        assertEquals("2.0", json.getString("jsonrpc"))
        assertEquals(7L, json.getLong("id"))
        assertEquals("tools/call", json.getString("method"))

        val params = json.getJSONObject("params")
        assertEquals("get_weather", params.getString("name"))
        assertEquals("Tokyo", params.getJSONObject("arguments").getString("city"))
        assertEquals("metric", params.getJSONObject("arguments").getString("units"))

        assertEquals(0, McpJsonRpc.parseArgumentsObject("   ").length())
    }

    @Test
    fun parseArgumentsObject_rejectsNonObjectJsonAndTrailingGarbage() {
        for (bad in listOf("[1,2,3]", "not json", "\"hello\"", "{\"a\":1} trailing", "{\"a\":1}{\"b\":2}")) {
            try {
                McpJsonRpc.parseArgumentsObject(bad)
                fail("expected IllegalArgumentException for input: $bad")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    // --- Single JSON-RPC response parsing ---

    @Test
    fun parseJsonRpcResponse_validResultAndErrorResponses() {
        val ok = McpJsonRpc.parseJsonRpcResponse(
            """{"jsonrpc":"2.0","id":5,"result":{"protocolVersion":"2025-06-18"}}""",
            expectedId = 5L
        )
        assertTrue(ok is McpJsonRpc.JsonRpcResponse.Result)
        assertEquals("2025-06-18", (ok as McpJsonRpc.JsonRpcResponse.Result).result.getString("protocolVersion"))

        // Some servers include `"error": null` alongside `result`.
        val okWithNullError = McpJsonRpc.parseJsonRpcResponse(
            """{"jsonrpc":"2.0","id":5,"result":{"ok":true},"error":null}""",
            expectedId = 5L
        )
        assertTrue(okWithNullError is McpJsonRpc.JsonRpcResponse.Result)

        val err = McpJsonRpc.parseJsonRpcResponse(
            """{"jsonrpc":"2.0","id":5,"error":{"code":-32602,"message":"Invalid params","data":{"field":"query"}}}""",
            expectedId = 5L
        )
        assertTrue(err is McpJsonRpc.JsonRpcResponse.Error)
        err as McpJsonRpc.JsonRpcResponse.Error
        assertEquals(5L, err.id)
        assertEquals(-32602, err.code)
        assertEquals("Invalid params", err.message)
        assertTrue(err.data!!.contains("query"))

        // JSON-RPC 2.0 allows `id: null` on parse/request errors.
        val nullIdErr = McpJsonRpc.parseJsonRpcResponse(
            """{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"Parse error"}}""",
            expectedId = 5L
        )
        assertTrue(nullIdErr is McpJsonRpc.JsonRpcResponse.Error)
        assertNull((nullIdErr as McpJsonRpc.JsonRpcResponse.Error).id)
        assertEquals(-32700, nullIdErr.code)
    }

    @Test
    fun parseJsonRpcResponse_rejectsMismatchedIdOrMalformedPayload() {
        val invalidPayloads = listOf(
            """{"jsonrpc":"2.0","id":99,"result":{}}""",
            """{"jsonrpc":"2.0","id":99,"error":{"code":-1,"message":"wrong id"}}""",
            """{"jsonrpc":"2.0","result":{}}""",
            """{"jsonrpc":"2.0","id":5}""",
            """{"jsonrpc":"2.0","id":5,"result":"not-an-object"}""",
            "",
            "<html>not json</html>"
        )
        for (payload in invalidPayloads) {
            try {
                McpJsonRpc.parseJsonRpcResponse(payload, expectedId = 5L)
                fail("expected McpProtocolException for payload: $payload")
            } catch (_: McpProtocolException) {
                // expected
            }
        }
    }

    // --- SSE (`text/event-stream`) parsing ---

    @Test
    fun parseSseResponse_ignoresCommentsPingsNotificationsAndUnrelatedIds_andHandlesMultiLineAndCrlf() {
        val sse = buildString {
            append("\uFEFF: initial keepalive comment\r\n")
            append("\r\n")
            append("event: ping\r\n")
            append("data: ping\r\n")
            append("\r\n")
            // Server notification (no id)
            append("event: message\r\n")
            append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progress\":50}}\r\n")
            append("\r\n")
            // Server-to-client request carrying the SAME id as ours, but with `method`
            append("data: {\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"ping\"}\r\n")
            append("\r\n")
            // Response for an unrelated id
            append("data:{\"jsonrpc\":\"2.0\",\"id\":999,\"result\":{\"wrong\":true}}\r\n")
            append("\r\n")
            // Multi-line data: matching our id (with mixed space/no-space after `data:`)
            append("id: evt-42\r\n")
            append("data: {\"jsonrpc\":\"2.0\",\r\n")
            append("data:\"id\":10,\r\n")
            append("data: \"result\":{\"content\":[{\"type\":\"text\",\"text\":\"hello from sse\"}]}}\r\n")
            append("\r\n")
        }

        val parsed = McpJsonRpc.parseSseResponse(sse, expectedId = 10L)

        assertTrue(parsed is McpJsonRpc.JsonRpcResponse.Result)
        val outcome = McpJsonRpc.parseToolsCallResult((parsed as McpJsonRpc.JsonRpcResponse.Result).result)
        assertEquals("hello from sse", outcome.content)
        assertFalse(outcome.isError)
    }

    @Test
    fun parseSseResponse_parsesJsonRpcErrorAndStopsEarlyInIncrementalParser() {
        val parser = McpJsonRpc.SseJsonRpcParser(expectedId = 3L)

        assertNull(parser.feedLine(": comment"))
        assertNull(parser.feedLine("data: {\"jsonrpc\":\"2.0\",\"id\":3,\"error\":{\"code\":-32001,\"message\":\"Unauthorized\"}}"))
        val early = parser.feedLine("")

        assertNotNull("parser should return immediately on blank line without waiting for EOF", early)
        early as McpJsonRpc.JsonRpcResponse.Error
        assertEquals(3L, early.id)
        assertEquals(-32001, early.code)
        assertEquals("Unauthorized", early.message)
    }

    @Test
    fun parseSseResponse_handlesTrailingEventWithoutFinalBlankLine_andFailsWhenMissingId() {
        val noTrailingBlank = "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"ok\":true}}"
        val ok = McpJsonRpc.parseSseResponse(noTrailingBlank, expectedId = 2L)
        assertTrue(ok is McpJsonRpc.JsonRpcResponse.Result)

        try {
            McpJsonRpc.parseSseResponse(": only comment\n\ndata: {\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{}}\n\n", expectedId = 2L)
            fail("expected McpProtocolException when no matching response id is present")
        } catch (_: McpProtocolException) {
            // expected
        }
    }

    // --- initialize & tools/list parsing ---

    @Test
    fun parseInitializeResult_extractsServerInfo() {
        val info = McpJsonRpc.parseInitializeResult(
            JSONObject(
                """
                {
                  "protocolVersion": "2025-03-26",
                  "capabilities": { "tools": {} },
                  "serverInfo": { "name": "Demo MCP", "version": "2.4.1" }
                }
                """.trimIndent()
            )
        )
        assertEquals("Demo MCP", info.name)
        assertEquals("2.4.1", info.version)
        assertEquals("2025-03-26", info.protocolVersion)
    }

    @Test
    fun parseToolsListResult_extractsAnnotationsCursorAndTruncatesDescriptionsAt1000Chars() {
        val longDescription = "A".repeat(1_250)
        val exactDescription = "B".repeat(1_000)
        val result = JSONObject().apply {
            put(
                "tools",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("name", "search_docs")
                            put("description", longDescription)
                            put(
                                "inputSchema",
                                JSONObject(
                                    """
                                    {
                                      "${'$'}schema": "https://json-schema.org/draft/2020-12/schema",
                                      "type": "object",
                                      "properties": { "q": { "type": "string" } },
                                      "required": ["q"]
                                    }
                                    """.trimIndent()
                                )
                            )
                            put(
                                "annotations",
                                JSONObject().apply {
                                    put("title", "Search Docs")
                                    put("readOnlyHint", true)
                                    put("destructiveHint", false)
                                    put("idempotentHint", true)
                                    put("openWorldHint", false)
                                }
                            )
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("name", "exact_tool")
                            put("description", exactDescription)
                            // Omitted inputSchema and annotations
                        }
                    )
                    put(
                        JSONObject().apply {
                            // Blank name must be skipped cleanly
                            put("name", "   ")
                            put("description", "ignored")
                        }
                    )
                }
            )
            put("nextCursor", "page-2")
        }

        val page = McpJsonRpc.parseToolsListResult(result)

        assertEquals("page-2", page.nextCursor)
        assertEquals(2, page.tools.size)

        val search = page.tools[0]
        assertEquals("search_docs", search.name)
        assertTrue(
            "description must be capped at 1000 chars (got ${search.description.length})",
            search.description.length <= McpJsonRpc.MAX_TOOL_DESCRIPTION_CHARS
        )
        assertTrue(search.description.endsWith("…"))

        val normalizedSchema = JSONObject(search.inputSchemaJson)
        assertFalse("\$schema must be stripped", normalizedSchema.has("\$schema"))
        assertEquals("object", normalizedSchema.getString("type"))
        assertEquals("string", normalizedSchema.getJSONObject("properties").getJSONObject("q").getString("type"))
        assertEquals("q", normalizedSchema.getJSONArray("required").getString(0))

        val ann = search.annotations
        assertNotNull(ann)
        assertEquals("Search Docs", ann!!.title)
        assertEquals(true, ann.readOnlyHint)
        assertEquals(false, ann.destructiveHint)
        assertEquals(true, ann.idempotentHint)
        assertEquals(false, ann.openWorldHint)

        val exact = page.tools[1]
        assertEquals("exact_tool", exact.name)
        assertEquals(1_000, exact.description.length)
        assertEquals(exactDescription, exact.description)
        assertEquals(McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON, exact.inputSchemaJson)
        assertNull(exact.annotations)
    }

    @Test
    fun truncateDescription_doesNotSplitSurrogatePair() {
        // Place a 2-char emoji (surrogate pair) straddling index 998..999 so a naive take(999) splits it.
        val raw = "x".repeat(998) + "🦥" + "tail"
        val truncated = McpJsonRpc.truncateDescription(raw, maxChars = 1_000)

        assertTrue(truncated.length <= 1_000)
        assertTrue(truncated.endsWith("…"))
        assertFalse(Character.isHighSurrogate(truncated[truncated.length - 2]))
    }

    @Test
    fun parseToolsListResult_partialAnnotationsLeaveUnsetHintsNull() {
        val result = JSONObject(
            """
            {
              "tools": [
                {
                  "name": "read_only_tool",
                  "annotations": { "readOnlyHint": true }
                }
              ],
              "nextCursor": ""
            }
            """.trimIndent()
        )
        val page = McpJsonRpc.parseToolsListResult(result)
        assertNull("empty nextCursor must normalize to null", page.nextCursor)
        val ann = page.tools.single().annotations!!
        assertEquals(true, ann.readOnlyHint)
        assertNull(ann.title)
        assertNull(ann.destructiveHint)
        assertNull(ann.idempotentHint)
        assertNull(ann.openWorldHint)
    }

    // --- OpenAI inputSchema normalization ---

    @Test
    fun normalizeInputSchema_handlesNullMissingFieldsDollarSchemaAndMalformedJson() {
        // Null schema -> default valid object schema
        assertEquals(McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON, McpJsonRpc.normalizeInputSchema(null))

        // Missing type and properties, has $schema and additionalProperties
        val original = JSONObject(
            """
            {
              "${'$'}schema": "http://json-schema.org/draft-07/schema#",
              "additionalProperties": false
            }
            """.trimIndent()
        )
        val normalizedStr = McpJsonRpc.normalizeInputSchema(original)
        // Original object must not be mutated
        assertTrue(original.has("\$schema"))

        val normalized = JSONObject(normalizedStr)
        assertFalse(normalized.has("\$schema"))
        assertEquals("object", normalized.getString("type"))
        assertNotNull(normalized.optJSONObject("properties"))
        assertEquals(0, normalized.getJSONObject("properties").length())
        assertEquals(false, normalized.getBoolean("additionalProperties"))

        // Non-object type & invalid properties value are repaired
        val repaired = JSONObject(
            McpJsonRpc.normalizeInputSchema(JSONObject("""{"type":"string","properties":"bad"}"""))
        )
        assertEquals("object", repaired.getString("type"))
        assertEquals(0, repaired.getJSONObject("properties").length())

        // Malformed / non-object JSON strings fall back safely
        for (bad in listOf(null, "", "   ", "{not json", "[1,2,3]", "\"str\"")) {
            assertEquals(McpToolDescriptor.DEFAULT_INPUT_SCHEMA_JSON, McpJsonRpc.normalizeInputSchemaJson(bad))
        }

        // Verify normalized schema survives Moshi -> OpenAI ChatTool mapping cleanly
        val schemaAdapter = Moshi.Builder().build().adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        )
        val chatTool = ToolDefinition("mcp__srv__test", "Test", normalizedStr).toChatTool(schemaAdapter)
        assertEquals("object", chatTool.function.parameters["type"])
        assertNotNull(chatTool.function.parameters["properties"])
        assertFalse(chatTool.function.parameters.containsKey("\$schema"))
    }

    // --- tools/call content-block formatting ---

    @Test
    fun parseToolsCallResult_formatsTextImageAudioResourceAndPreservesIsError() {
        val hugeFakeBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk"
        val result = JSONObject(
            """
            {
              "content": [
                { "type": "text", "text": "Primary answer." },
                { "type": "image", "data": "$hugeFakeBase64", "mimeType": "image/png" },
                { "type": "audio", "data": "$hugeFakeBase64" },
                {
                  "type": "resource",
                  "resource": {
                    "uri": "file:///notes/todo.txt",
                    "mimeType": "text/plain",
                    "text": "Buy coffee"
                  }
                },
                {
                  "type": "resource",
                  "resource": {
                    "uri": "file:///report.pdf",
                    "mimeType": "application/pdf",
                    "blob": "$hugeFakeBase64"
                  }
                },
                {
                  "type": "resource_link",
                  "uri": "https://example.com/spec",
                  "title": "API Spec",
                  "description": "Latest reference"
                },
                {
                  "type": "video",
                  "data": "$hugeFakeBase64",
                  "mimeType": "video/mp4"
                }
              ],
              "isError": true
            }
            """.trimIndent()
        )

        val outcome = McpJsonRpc.parseToolsCallResult(result)

        assertTrue(outcome.isError)
        assertFalse("raw base64 data must never be dumped", outcome.content.contains(hugeFakeBase64))
        assertTrue(outcome.content.contains("Primary answer."))
        assertTrue(outcome.content.contains("[image content: image/png]"))
        assertTrue(outcome.content.contains("[audio content]"))
        assertTrue(outcome.content.contains("[resource: file:///notes/todo.txt]\nBuy coffee"))
        assertTrue(outcome.content.contains("[binary resource: file:///report.pdf (application/pdf)]"))
        assertTrue(outcome.content.contains("[resource link: API Spec (https://example.com/spec)]\nLatest reference"))
        assertTrue(outcome.content.contains("[video content: video/mp4]"))
    }

    @Test
    fun parseToolsCallResult_structuredContentIncludedWithoutDuplicatingEquivalentText() {
        // 1. Empty content + structuredContent -> formatted JSON emitted
        val structuredOnly = McpJsonRpc.parseToolsCallResult(
            JSONObject(
                """
                {
                  "content": [],
                  "structuredContent": { "tempC": 21.5, "city": "Tokyo" },
                  "isError": false
                }
                """.trimIndent()
            )
        )
        assertFalse(structuredOnly.isError)
        assertEquals(21.5, JSONObject(structuredOnly.content).getDouble("tempC"), 0.001)
        assertEquals("Tokyo", JSONObject(structuredOnly.content).getString("city"))

        // 2. Human summary text + structuredContent -> both included
        val alongside = McpJsonRpc.parseToolsCallResult(
            JSONObject(
                """
                {
                  "content": [{ "type": "text", "text": "Tokyo is currently 21.5°C." }],
                  "structuredContent": { "tempC": 21.5, "city": "Tokyo" }
                }
                """.trimIndent()
            )
        )
        assertTrue(alongside.content.contains("Tokyo is currently 21.5°C."))
        assertTrue(alongside.content.contains("\"tempC\""))
        assertTrue(alongside.content.contains("\"Tokyo\""))

        // 3. Text block duplicating structuredContent (even with different key order / whitespace) -> NOT duplicated
        val duplicated = McpJsonRpc.parseToolsCallResult(
            JSONObject(
                """
                {
                  "content": [{ "type": "text", "text": "{\"city\":\"Tokyo\",\"tempC\":21.5}" }],
                  "structuredContent": { "tempC": 21.5, "city": "Tokyo" }
                }
                """.trimIndent()
            )
        )
        assertEquals("""{"city":"Tokyo","tempC":21.5}""", duplicated.content)
    }

    @Test
    fun parseToolsCallResult_emptyErrorReturnsFallbackMessage() {
        val outcome = McpJsonRpc.parseToolsCallResult(JSONObject("""{"content":[],"isError":true}"""))
        assertTrue(outcome.isError)
        assertTrue(outcome.content.isNotBlank())
    }

    @Test
    fun parseToolsCallResult_embeddedResourceWithEmptyTextAndBlobPrefersBinaryPlaceholder() {
        val result = JSONObject(
            """
            {
              "content": [
                {
                  "type": "resource",
                  "resource": {
                    "uri": "file:///bin/archive.zip",
                    "mimeType": "application/zip",
                    "text": "",
                    "blob": "UEsDBAoAAAAAA"
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val outcome = McpJsonRpc.parseToolsCallResult(result)
        assertFalse(outcome.isError)
        assertEquals("[binary resource: file:///bin/archive.zip (application/zip)]", outcome.content)
        assertFalse(outcome.content.contains("UEsDBAoAAAAAA"))
        assertTrue(outcome.images.isEmpty())
    }

    @Test
    fun parseToolsCallResult_extractsImagePayloadsWhilePreservingTextPlaceholders() {
        val pngData = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk"
        val jpegData = "/9j/4AAQSkZJRgABAQAAAQABAAD/"
        val result = JSONObject(
            """
            {
              "content": [
                { "type": "text", "text": "Here are two charts." },
                { "type": "image", "data": "  $pngData  ", "mimeType": "image/png" },
                { "type": "IMAGE", "data": "$jpegData", "mimeType": "   " },
                { "type": "image", "data": "   ", "mimeType": "image/webp" },
                { "type": "image", "mimeType": "image/gif" },
                { "type": "audio", "data": "$pngData", "mimeType": "audio/wav" }
              ],
              "isError": false
            }
            """.trimIndent()
        )

        val outcome = McpJsonRpc.parseToolsCallResult(result)

        assertFalse(outcome.isError)
        assertTrue(outcome.content.contains("Here are two charts."))
        assertTrue(outcome.content.contains("[image content: image/png]"))
        assertTrue(outcome.content.contains("[image content]"))
        assertTrue(outcome.content.contains("[image content: image/webp]"))
        assertTrue(outcome.content.contains("[image content: image/gif]"))
        assertFalse("base64 must never leak into text content", outcome.content.contains(pngData))
        assertFalse("base64 must never leak into text content", outcome.content.contains(jpegData))

        assertEquals(
            listOf(
                McpImagePayload(base64Data = pngData, mimeType = "image/png"),
                McpImagePayload(base64Data = jpegData, mimeType = null)
            ),
            outcome.images
        )
    }
}
