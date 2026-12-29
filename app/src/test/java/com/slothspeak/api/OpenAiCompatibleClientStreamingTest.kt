package com.slothspeak.api

import com.slothspeak.api.models.ChatRequestMessage
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.tools.ToolDefinition
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Plain-JVM tests for [OpenAiCompatibleClient.streamChatStep] and SSE parsing/reassembly using
 * an in-process loopback HTTP/1.1 streaming server (zero extra test dependencies).
 */
class OpenAiCompatibleClientStreamingTest {

    private val moshi = Moshi.Builder().build()
    private val objectAdapter = moshi.adapter<Map<String, Any?>>(
        Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
    )

    private lateinit var server: StreamingTestServer

    @Before
    fun setUp() {
        server = StreamingTestServer().start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun provider(
        id: String = "test-provider",
        displayName: String = "TestLLM",
        baseUrl: String = "http://127.0.0.1:${server.port}/v1",
        streamResponses: Boolean = true,
        thinkingEnabled: Boolean = true,
        sendThinkingParams: Boolean = true
    ) = CompatibleProviderConfig(
        id = id,
        displayName = displayName,
        baseUrl = baseUrl,
        modelId = "test-model",
        thinkingEnabled = thinkingEnabled,
        reasoningEffort = "high",
        sendThinkingParams = sendThinkingParams,
        maxTokens = 2048,
        streamResponses = streamResponses
    )

    private val simpleMessages = listOf(
        ChatRequestMessage(role = "system", content = "You are helpful."),
        ChatRequestMessage(role = "user", content = "Hello")
    )

    private val weatherTool = ToolDefinition(
        name = "get_weather",
        description = "Look up weather",
        inputSchemaJson = """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}"""
    )

    // --- 1. Reasoning + text streaming ---

    @Test
    fun streamChatStep_streamsReasoningContentAndTextDeltasPreservingWhitespace() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"Step 1: \"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\" think.\"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" \"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world!\\n\"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
            )
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { "secret-key" }
        val events = client.streamChatStep(simpleMessages, emptyList(), provider()).toList()

        assertEquals(
            listOf(
                LlmStreamEvent.ReasoningDelta("Step 1: "),
                LlmStreamEvent.ReasoningDelta(" think."),
                LlmStreamEvent.TextDelta("Hello"),
                LlmStreamEvent.TextDelta(" "),
                LlmStreamEvent.TextDelta("world!\n"),
                LlmStreamEvent.StepDone(
                    CompatibleChatStepResult(
                        answerText = "Hello world!\n",
                        reasoningText = "Step 1:  think.",
                        toolCalls = emptyList(),
                        responseId = "chatcmpl-1"
                    )
                )
            ),
            events
        )
    }

    // --- 2. OpenRouter-style `reasoning` field ---

    @Test
    fun streamChatStep_streamsOpenRouterReasoningField_andAvoidsDoubleEmissionWhenBothPresent() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk(
                "data: {\"id\":\"or-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning\":\"First \"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"or-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"\",\"reasoning\":\"part.\"}}]}\n\n"
            )
            // Some gateways mirror both reasoning_content and reasoning; only one should emit.
            out.writeChunk(
                "data: {\"id\":\"or-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\" End.\",\"reasoning\":\" End.\"}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"or-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"42\"}}]}\n\n"
            )
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        val events = client.streamChatStep(simpleMessages, emptyList(), provider()).toList()

        assertEquals(
            listOf(
                LlmStreamEvent.ReasoningDelta("First "),
                LlmStreamEvent.ReasoningDelta("part."),
                LlmStreamEvent.ReasoningDelta(" End."),
                LlmStreamEvent.TextDelta("42"),
                LlmStreamEvent.StepDone(
                    CompatibleChatStepResult(
                        answerText = "42",
                        reasoningText = "First part. End.",
                        toolCalls = emptyList(),
                        responseId = "or-1"
                    )
                )
            ),
            events
        )
    }

    // --- 3. Fragmented tool_calls[] across many SSE chunks ---

    @Test
    fun streamChatStep_reassemblesFragmentedInterleavedToolCallsWithMissingIdsAndEmptyArgs() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            // Reasoning before tool calls, content stays null
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"Need 3 tools.\"}}]}\n\n"
            )
            // Tool index 2 arrives BEFORE index 0 and 1, with NO id and NO arguments (empty args -> "{}")
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":2,\"type\":\"function\",\"function\":{\"name\":\"ping\",\"arguments\":\"\"}}]}}]}\n\n"
            )
            // Tool index 0 starts with id + partial name
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_weather\",\"type\":\"function\",\"function\":{\"name\":\"get_\",\"arguments\":\"\"}}]}}]}\n\n"
            )
            // Tool index 1 starts with id + name + first arg chunk
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_time\",\"type\":\"function\",\"function\":{\"name\":\"get_time\",\"arguments\":\"{\\\"tz\\\":\"}}]}}]}\n\n"
            )
            // Tool index 0 finishes name (id omitted on later chunk)
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"city\\\":\"}}]}}]}\n\n"
            )
            // Interleaved argument fragments across index 0 and index 1 (id null/omitted)
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":null,\"function\":{\"arguments\":\"\\\"UTC\\\"}\"}}]}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"San \"}}]}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"Francisco\\\"}\"}}]}}]}\n\n"
            )
            // Empty trailing tool_calls fragment should not corrupt state or emit spurious delta
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\"}}]}}]}\n\n"
            )
            out.writeChunk(
                "data: {\"id\":\"tc-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
            )
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { "k" }
        val events = client.streamChatStep(simpleMessages, listOf(weatherTool), provider()).toList()

        val toolDeltas = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>()
        assertEquals(
            listOf(
                LlmStreamEvent.ToolCallDelta(index = 2, id = null, name = "ping", argumentsFragment = null),
                LlmStreamEvent.ToolCallDelta(index = 0, id = "call_weather", name = "get_", argumentsFragment = null),
                LlmStreamEvent.ToolCallDelta(index = 1, id = "call_time", name = "get_time", argumentsFragment = "{\"tz\":"),
                LlmStreamEvent.ToolCallDelta(index = 0, id = null, name = "weather", argumentsFragment = "{\"city\":"),
                LlmStreamEvent.ToolCallDelta(index = 1, id = null, name = null, argumentsFragment = "\"UTC\"}"),
                LlmStreamEvent.ToolCallDelta(index = 0, id = null, name = null, argumentsFragment = "\"San "),
                LlmStreamEvent.ToolCallDelta(index = 0, id = null, name = null, argumentsFragment = "Francisco\"}")
            ),
            toolDeltas
        )

        val done = events.last() as LlmStreamEvent.StepDone
        assertNull(done.result.answerText)
        assertEquals("Need 3 tools.", done.result.reasoningText)
        assertEquals("tc-1", done.result.responseId)
        assertEquals(3, done.result.toolCalls.size)

        // Sorted by index: 0, 1, 2
        val tc0 = done.result.toolCalls[0]
        assertEquals("call_weather", tc0.id)
        assertEquals("get_weather", tc0.name)
        assertEquals("""{"city":"San Francisco"}""", tc0.argumentsJson)

        val tc1 = done.result.toolCalls[1]
        assertEquals("call_time", tc1.id)
        assertEquals("get_time", tc1.name)
        assertEquals("""{"tz":"UTC"}""", tc1.argumentsJson)

        val tc2 = done.result.toolCalls[2]
        assertTrue("fallback id should start with call_2_, got ${tc2.id}", tc2.id.startsWith("call_2_"))
        assertEquals("ping", tc2.name)
        assertEquals("{}", tc2.argumentsJson)
    }

    @Test
    fun streamChatStep_missingToolCallIdsGenerateDistinctFallbackIds() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk(
                "data: {\"id\":\"no-id\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"a\"}},{\"index\":1,\"function\":{\"name\":\"b\"}}]}}]}\n\n"
            )
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        val done = client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
            .last() as LlmStreamEvent.StepDone

        assertEquals(2, done.result.toolCalls.size)
        assertTrue(done.result.toolCalls[0].id.startsWith("call_0_"))
        assertTrue(done.result.toolCalls[1].id.startsWith("call_1_"))
        assertNotEquals(done.result.toolCalls[0].id, done.result.toolCalls[1].id)
        assertEquals("{}", done.result.toolCalls[0].argumentsJson)
        assertEquals("{}", done.result.toolCalls[1].argumentsJson)
    }

    // --- 4. Split UTF-8 multi-byte characters across chunked HTTP writes ---

    @Test
    fun streamChatStep_decodesSplitUtf8MultiByteEmojiAndCjkAcrossHttpChunks() = runBlocking {
        val text = "Hello 🌍你好世界🚀!"
        val ssePayload = ("data: {\"id\":\"utf8-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"$text\"}}]}\n\n" +
            "data: [DONE]\n\n").toByteArray(Charsets.UTF_8)

        server.handler = { _, out ->
            out.writeSseHeaders()
            // Deliberately slice into tiny 2-byte HTTP chunks so 3-byte CJK and 4-byte emoji
            // UTF-8 sequences are split mid-codepoint across separate chunked writes and flushes.
            var offset = 0
            while (offset < ssePayload.size) {
                val len = minOf(2, ssePayload.size - offset)
                out.writeChunkBytes(ssePayload.copyOfRange(offset, offset + len))
                offset += len
            }
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        val events = client.streamChatStep(simpleMessages, emptyList(), provider()).toList()

        assertEquals(
            listOf(
                LlmStreamEvent.TextDelta(text),
                LlmStreamEvent.StepDone(
                    CompatibleChatStepResult(
                        answerText = text,
                        reasoningText = null,
                        toolCalls = emptyList(),
                        responseId = "utf8-1"
                    )
                )
            ),
            events
        )
    }

    // --- 5. SSE framing quirks (multi-line data, comments, fields, BOM, keepalives, EOF) ---

    @Test
    fun streamChatStep_handlesMultiLineDataCommentsOtherFieldsBomAndMalformedKeepalives() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk("\uFEFF: OPENROUTER PROCESSING\r\n\r\n")
            out.writeChunk("event: message\r\nid: 42\r\nretry: 1000\r\n")
            // Multi-line JSON payload across multiple `data:` lines joined with `\n`
            out.writeChunk("data: {\r\n")
            out.writeChunk("data:   \"id\": \"multi-1\",\r\n")
            out.writeChunk("data:   \"choices\": [{\"index\": 0, \"delta\": {\"content\": \"Part 1 \"}}]\r\n")
            out.writeChunk("data: }\r\n\r\n")
            // Empty & malformed keepalive frames must be skipped without failing the stream
            out.writeChunk("data: \n\n")
            out.writeChunk("data: keepalive-ping\n\n")
            out.writeChunk("data: {truncated json\n\n")
            // Usage-only chunk with empty choices
            out.writeChunk("data: {\"id\":\"multi-1\",\"choices\":[],\"usage\":{\"total_tokens\":9}}\n\n")
            // Final data event at clean EOF with NO `[DONE]` and NO trailing blank line
            out.writeChunk("data:{\"id\":\"multi-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Part 2\"}}]}")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        val events = client.streamChatStep(simpleMessages, emptyList(), provider()).toList()

        assertEquals(
            listOf(
                LlmStreamEvent.TextDelta("Part 1 "),
                LlmStreamEvent.TextDelta("Part 2"),
                LlmStreamEvent.StepDone(
                    CompatibleChatStepResult(
                        answerText = "Part 1 Part 2",
                        reasoningText = null,
                        toolCalls = emptyList(),
                        responseId = "multi-1"
                    )
                )
            ),
            events
        )
    }

    @Test
    fun streamChatStep_stopsImmediatelyOnDoneEvenWhenServerKeepsConnectionOpen() = runBlocking {
        val holdOpen = CountDownLatch(1)
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"id\":\"ka-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Done!\"}}]}\n\n")
            // Server sends `data: [DONE]\n` without trailing blank line and keeps socket open.
            out.writeChunk("data: [DONE]\n")
            holdOpen.await(5, TimeUnit.SECONDS)
        }

        try {
            val client = OpenAiCompatibleClient { null }
            val events = withTimeout(3_000) {
                client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
            }
            val done = events.last() as LlmStreamEvent.StepDone
            assertEquals("Done!", done.result.answerText)
        } finally {
            holdOpen.countDown()
        }
    }

    @Test
    fun streamChatStep_emptyOrMalformedOnlySseThrowsApiException() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk(": keepalive\n\n")
            out.writeChunk("data: not valid json\n\n")
            out.writeChunk("data: {\"id\":\"empty-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"   \"}}]}\n\n")
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        try {
            client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
            fail("Expected ApiException for empty streaming response")
        } catch (e: ApiException) {
            assertEquals("No text content found in TestLLM response", e.message)
            assertEquals(0, e.httpCode)
            assertTrue(e.isRetryable)
        }
    }

    @Test
    fun streamChatStep_midStreamErrorEventThrowsRetryableApiException() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"error\":{\"message\":\"Backend overloaded\",\"type\":\"server_error\"}}\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { null }
        try {
            client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
            fail("Expected ApiException for stream error frame")
        } catch (e: ApiException) {
            assertTrue("expected error detail in ${e.message}", e.message!!.contains("Backend overloaded"))
            assertTrue(e.isRetryable)
        }
    }

    // --- 6. Automatic application/json fallback ---

    @Test
    fun streamChatStep_fallsBackToApplicationJsonWhenServerIgnoresStreamTrue() = runBlocking {
        val jsonResponse = """
            {
              "id": "json-fb-1",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "Checking weather now.",
                    "reasoning": "User asked for weather.",
                    "tool_calls": [
                      {
                        "id": "call_json_1",
                        "type": "function",
                        "function": {
                          "name": "get_weather",
                          "arguments": "{\"city\":\"Paris\"}"
                        }
                      }
                    ]
                  },
                  "finish_reason": "tool_calls"
                }
              ]
            }
        """.trimIndent()

        server.handler = { _, out ->
            out.writeFixedResponse(200, "OK", "application/json; charset=utf-8", jsonResponse)
        }

        val client = OpenAiCompatibleClient { "key-1" }
        val events = client.streamChatStep(simpleMessages, listOf(weatherTool), provider()).toList()

        // Request still asked for streaming
        val captured = server.capturedRequests.single()
        val reqJson = requireNotNull(objectAdapter.fromJson(captured.body))
        assertEquals(true, reqJson["stream"])
        assertFalse(reqJson.containsKey("stream_options"))

        val expectedResult = CompatibleChatStepResult(
            answerText = "Checking weather now.",
            reasoningText = "User asked for weather.",
            toolCalls = listOf(
                com.slothspeak.tools.ToolCall(
                    id = "call_json_1",
                    name = "get_weather",
                    argumentsJson = """{"city":"Paris"}"""
                )
            ),
            responseId = "json-fb-1"
        )
        assertEquals(
            listOf(
                LlmStreamEvent.ReasoningDelta("User asked for weather."),
                LlmStreamEvent.TextDelta("Checking weather now."),
                LlmStreamEvent.ToolCallDelta(
                    index = 0,
                    id = "call_json_1",
                    name = "get_weather",
                    argumentsFragment = """{"city":"Paris"}"""
                ),
                LlmStreamEvent.StepDone(expectedResult)
            ),
            events
        )
    }

    // --- 7. provider.streamResponses = false & non-streaming `reasoning` support ---

    @Test
    fun streamChatStep_withStreamResponsesFalse_usesNonStreamingPathAndEmitsSyntheticDeltas() = runBlocking {
        val jsonResponse = """
            {
              "id": "nonstream-1",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "Plain answer",
                    "reasoning": "Fallback reasoning field",
                    "tool_calls": [
                      {
                        "id": "call_ns_1",
                        "type": "function",
                        "function": {
                          "name": "get_weather",
                          "arguments": ""
                        }
                      }
                    ]
                  },
                  "finish_reason": "tool_calls"
                }
              ]
            }
        """.trimIndent()

        server.handler = { _, out ->
            out.writeFixedResponse(200, "OK", "application/json", jsonResponse)
        }

        val client = OpenAiCompatibleClient { "key-ns" }
        val nonStreamingProvider = provider(streamResponses = false)
        val events = client.streamChatStep(simpleMessages, listOf(weatherTool), nonStreamingProvider).toList()

        val captured = server.capturedRequests.single()
        val reqJson = requireNotNull(objectAdapter.fromJson(captured.body))
        assertFalse("non-streaming path must omit stream", reqJson.containsKey("stream"))
        assertFalse("stream_options must never be sent", reqJson.containsKey("stream_options"))
        assertEquals("Bearer key-ns", captured.header("Authorization"))

        val done = events.last() as LlmStreamEvent.StepDone
        assertEquals("Plain answer", done.result.answerText)
        assertEquals("Fallback reasoning field", done.result.reasoningText)
        assertEquals(1, done.result.toolCalls.size)
        assertEquals("{}", done.result.toolCalls[0].argumentsJson)
        assertEquals(
            listOf(
                LlmStreamEvent.ReasoningDelta("Fallback reasoning field"),
                LlmStreamEvent.TextDelta("Plain answer"),
                LlmStreamEvent.ToolCallDelta(0, "call_ns_1", "get_weather", "{}"),
                done
            ),
            events
        )
    }

    @Test
    fun chat_andCreateChatStep_captureOpenRouterReasoningField() = runBlocking {
        val jsonResponse = """
            {
              "id": "or-nonstream",
              "choices": [
                {
                  "index": 0,
                  "message": {
                    "role": "assistant",
                    "content": "Summary text",
                    "reasoning": "Internal thought"
                  },
                  "finish_reason": "stop"
                }
              ]
            }
        """.trimIndent()

        server.handler = { _, out ->
            out.writeFixedResponse(200, "OK", "application/json", jsonResponse)
        }

        val client = OpenAiCompatibleClient { null }
        val p = provider()

        val chatResult = client.chat("Hi", emptyList(), p, "System")
        assertEquals("Summary text", chatResult.answerText)
        assertEquals("Internal thought", chatResult.reasoningText)

        val stepResult = client.createChatStep(simpleMessages, emptyList(), p)
        assertEquals("Summary text", stepResult.answerText)
        assertEquals("Internal thought", stepResult.reasoningText)
    }

    // --- 8. Request JSON & headers verification ---

    @Test
    fun streamChatStep_sendsStreamTrueWithoutStreamOptionsAndExpectedHeaders() = runBlocking {
        server.handler = { _, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"id\":\"req-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n")
            out.writeChunk("data: [DONE]\n\n")
            out.finishChunked()
        }

        val client = OpenAiCompatibleClient { id -> if (id == "with-key") "sk-test-123" else null }

        // With API key and tools
        client.streamChatStep(
            simpleMessages,
            listOf(weatherTool),
            provider(id = "with-key", baseUrl = "http://127.0.0.1:${server.port}/api/paas/v4")
        ).toList()

        val req1 = server.capturedRequests[0]
        assertEquals("POST", req1.method)
        assertEquals("/api/paas/v4/chat/completions", req1.path)
        assertEquals("Bearer sk-test-123", req1.header("Authorization"))
        assertEquals("text/event-stream", req1.header("Accept"))
        assertTrue(
            "expected application/json Content-Type, got ${req1.header("Content-Type")}",
            req1.header("Content-Type")!!.contains("application/json", ignoreCase = true)
        )
        val json1 = requireNotNull(objectAdapter.fromJson(req1.body))
        assertEquals(true, json1["stream"])
        assertFalse("stream_options must NOT be sent", json1.containsKey("stream_options"))
        assertEquals("auto", json1["tool_choice"])
        assertTrue(json1.containsKey("tools"))
        assertFalse(req1.body.contains("stream_options"))

        // Without API key and without tools
        client.streamChatStep(
            simpleMessages,
            emptyList(),
            provider(id = "no-key", sendThinkingParams = false)
        ).toList()

        val req2 = server.capturedRequests[1]
        assertEquals("/v1/chat/completions", req2.path)
        assertNull("blank/null key must omit Authorization header", req2.header("Authorization"))
        val json2 = requireNotNull(objectAdapter.fromJson(req2.body))
        assertEquals(true, json2["stream"])
        assertFalse(json2.containsKey("stream_options"))
        assertFalse(json2.containsKey("tools"))
        assertFalse(json2.containsKey("tool_choice"))
        assertFalse(json2.containsKey("thinking"))
        assertFalse(json2.containsKey("reasoning_effort"))
    }

    @Test
    fun streamChatStep_invalidOrBlankBaseUrlThrowsNonRetryableApiException() = runBlocking {
        val client = OpenAiCompatibleClient { null }

        try {
            client.streamChatStep(simpleMessages, emptyList(), provider(baseUrl = ":: not a url ::")).toList()
            fail("Expected ApiException for invalid URL")
        } catch (e: ApiException) {
            assertEquals("Invalid base URL for TestLLM. Please check the URL in Settings.", e.message)
            assertEquals(0, e.httpCode)
            assertFalse(e.isRetryable)
        }
        assertEquals("invalid URL must not pollute HTTP client cache", 0 to 0, client.cacheSizesForTest())

        try {
            client.streamChatStep(simpleMessages, emptyList(), provider(baseUrl = "   ")).toList()
            fail("Expected ApiException for blank URL")
        } catch (e: ApiException) {
            assertEquals(0, e.httpCode)
            assertFalse(e.isRetryable)
        }
    }

    // --- 9. HTTP error codes mapped to ApiException ---

    @Test
    fun streamChatStep_mapsHttpErrorCodesToApiException() = runBlocking {
        val cases = listOf(
            Triple(400, false, "Bad request"),
            Triple(401, true, "Invalid TestLLM API key"),
            Triple(403, true, "Invalid TestLLM API key"),
            Triple(429, true, "Rate limited"),
            Triple(500, true, "server error"),
            Triple(503, true, "server error")
        )
        val client = OpenAiCompatibleClient { "bad-key" }

        for ((code, expectedRetryable, expectedSubstring) in cases) {
            server.handler = { _, out ->
                out.writeFixedResponse(
                    code = code,
                    reason = "Error",
                    contentType = "application/json",
                    body = """{"error":{"message":"err $code"}}"""
                )
            }
            try {
                client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
                fail("Expected ApiException for HTTP $code")
            } catch (e: ApiException) {
                assertEquals("HTTP code mismatch", code, e.httpCode)
                assertEquals("isRetryable mismatch for HTTP $code", expectedRetryable, e.isRetryable)
                assertTrue(
                    "message '${e.message}' should contain '$expectedSubstring'",
                    e.message!!.contains(expectedSubstring, ignoreCase = true)
                )
            }
        }
    }

    // --- 10. Mid-stream IO error ---

    @Test
    fun streamChatStep_midStreamConnectionDropSurfacesIoException() = runBlocking {
        server.handler = { socket, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"id\":\"drop-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Partial\"}}]}\n\n")
            // Abruptly close the socket with SO_LINGER(true, 0) (TCP RST) without finishing chunked encoding.
            socket.setSoLinger(true, 0)
            socket.close()
        }

        val client = OpenAiCompatibleClient { null }
        val received = mutableListOf<LlmStreamEvent>()
        try {
            client.streamChatStep(simpleMessages, emptyList(), provider()).collect { received += it }
            fail("Expected IOException when connection drops mid-stream")
        } catch (e: IOException) {
            assertFalse("expected transport IOException, not ApiException: $e", e is ApiException)
            assertEquals(listOf(LlmStreamEvent.TextDelta("Partial")), received)
        }
    }

    // --- 11. Immediate cancellation safety ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun streamChatStep_collectorCancellationAbortsMidStreamCallPromptlyEvenOnSingleThreadedIo() = runBlocking {
        val firstDeltaSent = CompletableDeferred<Unit>()
        val serverSawDisconnect = CountDownLatch(1)
        val holdServer = CountDownLatch(1)

        server.handler = { socket, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"id\":\"cancel-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"chunk1\"}}]}\n\n")
            firstDeltaSent.complete(Unit)
            // Keep writing tiny SSE comments periodically so we detect client disconnect promptly,
            // or hold until test cleanup.
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (System.nanoTime() < deadline && holdServer.count > 0) {
                    Thread.sleep(25)
                    out.writeChunk(": keepalive\n\n")
                }
            } catch (_: IOException) {
                serverSawDisconnect.countDown()
            } finally {
                runCatching { socket.close() }
            }
        }

        // Single-threaded IO dispatcher proves cancellation is never starved behind blocked readUtf8Line().
        val client = OpenAiCompatibleClient(
            providerKeyLookup = { "k" },
            ioDispatcher = Dispatchers.IO.limitedParallelism(1)
        )

        val firstDeltaReceived = CompletableDeferred<LlmStreamEvent>()
        val outcome = CompletableDeferred<Throwable?>()

        val collectorJob = launch(Dispatchers.Default) {
            try {
                client.streamChatStep(simpleMessages, emptyList(), provider()).collect { event ->
                    firstDeltaReceived.complete(event)
                }
                outcome.complete(null)
            } catch (t: Throwable) {
                outcome.complete(t)
            }
        }

        try {
            withTimeout(5_000) {
                firstDeltaSent.await()
                assertEquals(LlmStreamEvent.TextDelta("chunk1"), firstDeltaReceived.await())
            }

            val cancelStart = System.nanoTime()
            collectorJob.cancelAndJoin()
            val elapsedMs = (System.nanoTime() - cancelStart) / 1_000_000

            val thrown = outcome.await()
            assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
            assertTrue("cancellation should complete promptly (took ${elapsedMs}ms)", elapsedMs < 2_000)
            assertTrue("server should observe closed socket promptly", serverSawDisconnect.await(2, TimeUnit.SECONDS))
        } finally {
            holdServer.countDown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun streamChatStep_cancellationBeforeResponseHeadersAbortsExecutePromptly() = runBlocking {
        val requestArrived = CompletableDeferred<Unit>()
        val holdServer = CountDownLatch(1)

        server.handler = { socket, _ ->
            requestArrived.complete(Unit)
            holdServer.await(10, TimeUnit.SECONDS)
            runCatching { socket.close() }
        }

        val client = OpenAiCompatibleClient(
            providerKeyLookup = { null },
            ioDispatcher = Dispatchers.IO.limitedParallelism(1)
        )
        val outcome = CompletableDeferred<Throwable?>()

        val job = launch(Dispatchers.Default) {
            try {
                client.streamChatStep(simpleMessages, emptyList(), provider()).toList()
                outcome.complete(null)
            } catch (t: Throwable) {
                outcome.complete(t)
            }
        }

        try {
            withTimeout(5_000) { requestArrived.await() }
            val cancelStart = System.nanoTime()
            job.cancelAndJoin()
            val elapsedMs = (System.nanoTime() - cancelStart) / 1_000_000

            val thrown = outcome.await()
            assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
            assertTrue("pre-header cancellation should complete promptly (took ${elapsedMs}ms)", elapsedMs < 2_000)
        } finally {
            holdServer.countDown()
        }
    }

    @Test
    fun streamChatStep_takeOneCancelsUnderlyingStreamCleanly() = runBlocking {
        val holdServer = CountDownLatch(1)
        server.handler = { socket, out ->
            out.writeSseHeaders()
            out.writeChunk("data: {\"id\":\"t1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"first\"}}]}\n\n")
            holdServer.await(10, TimeUnit.SECONDS)
            runCatching { socket.close() }
        }

        try {
            val client = OpenAiCompatibleClient { null }
            val events = withTimeout(3_000) {
                client.streamChatStep(simpleMessages, emptyList(), provider()).take(1).toList()
            }
            assertEquals(listOf(LlmStreamEvent.TextDelta("first")), events)
        } finally {
            holdServer.countDown()
        }
    }
}

// --- Minimal in-process HTTP/1.1 streaming test server (zero extra dependencies) ---

private data class CapturedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

private class StreamingTestServer : Closeable {
    private val serverSocket = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    private val workers: ExecutorService = Executors.newCachedThreadPool()
    private val acceptor: ExecutorService = Executors.newSingleThreadExecutor()
    private val activeSockets = Collections.synchronizedSet(mutableSetOf<Socket>())

    val capturedRequests: MutableList<CapturedHttpRequest> =
        Collections.synchronizedList(mutableListOf())

    private val handlerRef = AtomicReference<(Socket, OutputStream) -> Unit>({ _, out ->
        out.writeFixedResponse(500, "Internal Server Error", "text/plain", "unconfigured handler")
    })

    var handler: (Socket, OutputStream) -> Unit
        get() = handlerRef.get()
        set(value) {
            handlerRef.set(value)
        }

    val port: Int get() = serverSocket.localPort

    fun start(): StreamingTestServer {
        acceptor.execute {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                activeSockets.add(socket)
                workers.execute { serve(socket) }
            }
        }
        return this
    }

    private fun serve(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = input.readAsciiLine() ?: return
                val parts = requestLine.split(' ')
                val method = parts.getOrElse(0) { "" }
                val path = parts.getOrElse(1) { "" }

                val headers = LinkedHashMap<String, String>()
                var contentLength = 0
                while (true) {
                    val line = input.readAsciiLine() ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                        if (key.equals("Content-Length", ignoreCase = true)) {
                            contentLength = value.toIntOrNull() ?: 0
                        }
                    }
                }
                val bodyBytes = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                    if (n < 0) throw EOFException("truncated request body")
                    readTotal += n
                }
                capturedRequests.add(
                    CapturedHttpRequest(
                        method = method,
                        path = path,
                        headers = headers,
                        body = String(bodyBytes, Charsets.UTF_8)
                    )
                )
                handlerRef.get().invoke(s, s.getOutputStream())
            }
        } catch (_: IOException) {
            // Expected on aborted / cancelled / dropped connection tests.
        } finally {
            activeSockets.remove(socket)
        }
    }

    private fun InputStream.readAsciiLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    override fun close() {
        runCatching { serverSocket.close() }
        synchronized(activeSockets) {
            activeSockets.forEach { runCatching { it.close() } }
            activeSockets.clear()
        }
        workers.shutdownNow()
        acceptor.shutdownNow()
    }
}

private fun OutputStream.writeSseHeaders() {
    val head = "HTTP/1.1 200 OK\r\n" +
        "Content-Type: text/event-stream; charset=utf-8\r\n" +
        "Transfer-Encoding: chunked\r\n" +
        "Connection: close\r\n\r\n"
    write(head.toByteArray(Charsets.US_ASCII))
    flush()
}

private fun OutputStream.writeChunk(text: String) {
    writeChunkBytes(text.toByteArray(Charsets.UTF_8))
}

private fun OutputStream.writeChunkBytes(bytes: ByteArray) {
    if (bytes.isEmpty()) return
    write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
    write(bytes)
    write("\r\n".toByteArray(Charsets.US_ASCII))
    flush()
}

private fun OutputStream.finishChunked() {
    write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
    flush()
}

private fun OutputStream.writeFixedResponse(
    code: Int,
    reason: String,
    contentType: String?,
    body: String
) {
    val bodyBytes = body.toByteArray(Charsets.UTF_8)
    val head = buildString {
        append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        if (contentType != null) {
            append("Content-Type: ").append(contentType).append("\r\n")
        }
        append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        append("Connection: close\r\n\r\n")
    }
    write(head.toByteArray(Charsets.US_ASCII))
    write(bodyBytes)
    flush()
}
