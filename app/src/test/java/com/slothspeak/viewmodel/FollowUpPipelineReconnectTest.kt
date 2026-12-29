package com.slothspeak.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.ApiKeyManager
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.CompatibleProviderManager
import com.slothspeak.data.LlmProviderCatalog
import com.slothspeak.data.McpConfigManager
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.service.SlothSpeakService
import com.slothspeak.ui.screens.isPipelineProcessing
import com.slothspeak.ui.screens.shouldShowStatusIndicator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end Robolectric reproduction and regression tests for launching a follow-up prompt
 * after an earlier prompt completed (and after backgrounding/foregrounding the app).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FollowUpPipelineReconnectTest {

    private lateinit var app: Application
    private lateinit var prefsList: MutableList<SharedPreferences>
    private lateinit var apiKeyManager: ApiKeyManager
    private lateinit var compatibleProviderManager: CompatibleProviderManager
    private lateinit var toolConfigManager: ToolConfigManager
    private lateinit var mcpConfigManager: McpConfigManager
    private lateinit var database: SlothSpeakDatabase
    private lateinit var serviceController: ServiceController<SlothSpeakService>
    private lateinit var service: SlothSpeakService
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: ConversationViewModel
    private lateinit var serverSocket: ServerSocket
    private val serverExecutor = Executors.newCachedThreadPool()

    private val requestCount = AtomicInteger(0)
    @Volatile private var secondRequestArrived = CountDownLatch(1)
    @Volatile private var releaseSecondRequest = CountDownLatch(1)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefsList = mutableListOf()

        fun freshPrefs(name: String): SharedPreferences =
            app.getSharedPreferences(name, Context.MODE_PRIVATE).also {
                it.edit().clear().commit()
                prefsList.add(it)
            }

        apiKeyManager = ApiKeyManager(freshPrefs("fu_api_keys"))
        compatibleProviderManager = CompatibleProviderManager(
            freshPrefs("fu_compat_config"),
            freshPrefs("fu_compat_secure")
        )
        toolConfigManager = ToolConfigManager(
            freshPrefs("fu_tool_config"),
            freshPrefs("fu_tool_secure")
        )
        mcpConfigManager = McpConfigManager(
            freshPrefs("fu_mcp_config"),
            freshPrefs("fu_mcp_secure")
        )
        database = Room.inMemoryDatabaseBuilder(app, SlothSpeakDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        // Local OpenAI-compatible HTTP server supporting both SSE streaming and JSON responses.
        serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverExecutor.execute {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                serverExecutor.execute {
                    socket.use { s ->
                        val input = s.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        var matched = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBuf.write(b)
                            matched = when {
                                matched == 0 && b == '\r'.code -> 1
                                matched == 1 && b == '\n'.code -> 2
                                matched == 2 && b == '\r'.code -> 3
                                matched == 3 && b == '\n'.code -> 4
                                b == '\r'.code -> 1
                                else -> 0
                            }
                            if (matched == 4) break
                        }
                        val headerText = headerBuf.toString(Charsets.ISO_8859_1.name())
                        val contentLength = headerText.lines()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(":")
                            ?.trim()
                            ?.toIntOrNull()
                            ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                        val requestBody = String(bodyBytes, 0, read, Charsets.UTF_8)
                        val callIndex = requestCount.incrementAndGet()
                        val reply = when {
                            requestBody.contains("Follow-up") || requestBody.contains("Rapid follow-up") -> {
                                secondRequestArrived.countDown()
                                releaseSecondRequest.await(5, TimeUnit.SECONDS)
                                "Follow-up answer from mock LLM"
                            }
                            requestBody.contains("First question") -> {
                                "First answer from mock LLM"
                            }
                            else -> {
                                """{"summary":"Summary","keywords":["test"]}"""
                            }
                        }
                        val escapedReply = reply.replace("\\", "\\\\").replace("\"", "\\\"")
                        val isStream = requestBody.contains("\"stream\":true")
                        val (contentType, body) = if (isStream) {
                            val chunk = """{"id":"chatcmpl-$callIndex","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"$escapedReply"},"finish_reason":null}]}"""
                            val doneChunk = """{"id":"chatcmpl-$callIndex","object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                            "text/event-stream" to "data: $chunk\n\ndata: $doneChunk\n\ndata: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                        } else {
                            "application/json" to """
                                {
                                  "id": "chatcmpl-$callIndex",
                                  "object": "chat.completion",
                                  "choices": [
                                    {
                                      "index": 0,
                                      "message": { "role": "assistant", "content": "$escapedReply" },
                                      "finish_reason": "stop"
                                    }
                                  ]
                                }
                            """.trimIndent().toByteArray(Charsets.UTF_8)
                        }
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: $contentType\r\n")
                            append("Content-Length: ${body.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }.toByteArray(Charsets.US_ASCII)
                        s.getOutputStream().apply {
                            write(headers)
                            write(body)
                            flush()
                        }
                    }
                }
            }
        }

        val provider = CompatibleProviderConfig(
            id = "test-mock",
            displayName = "Mock LLM",
            baseUrl = "http://127.0.0.1:${serverSocket.localPort}/v1/",
            modelId = "mock-model",
            thinkingEnabled = false,
            sendThinkingParams = false
        )
        compatibleProviderManager.saveProvider(provider)
        LlmProviderCatalog(apiKeyManager, compatibleProviderManager).activateProvider(provider.id)

        SlothSpeakService.testDepsFactory = {
            SlothSpeakService.Companion.TestDependencies(
                apiKeyManager = apiKeyManager,
                compatibleProviderManager = compatibleProviderManager,
                toolConfigManager = toolConfigManager,
                mcpConfigManager = mcpConfigManager,
                database = database
            )
        }

        serviceController = Robolectric.buildService(SlothSpeakService::class.java).create()
        service = serviceController.get()
        val serviceComponent = ComponentName(app, SlothSpeakService::class.java)
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            serviceComponent,
            service.onBind(Intent(app, SlothSpeakService::class.java))
        )

        viewModelStore = ViewModelStore()
        viewModel = createViewModel()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        releaseSecondRequest.countDown()
        viewModelStore.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        serviceController.destroy()
        SlothSpeakService.testDepsFactory = null
        database.close()
        try { serverSocket.close() } catch (_: Exception) {}
        serverExecutor.shutdownNow()
        prefsList.forEach { it.edit().clear().commit() }
    }

    private fun createViewModel(): ConversationViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return ConversationViewModel(
                    application = app,
                    apiKeyManager = apiKeyManager,
                    compatibleProviderManager = compatibleProviderManager,
                    database = database
                ) as T
            }
        }
        return ViewModelProvider(viewModelStore, factory)[ConversationViewModel::class.java]
    }

    private fun awaitCondition(description: String, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!predicate()) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            if (System.nanoTime() > deadline) {
                fail(
                    "Timed out waiting for: $description " +
                        "(requests=${requestCount.get()}, " +
                        "vmRunning=${viewModel.isPipelineRunning.value}, " +
                        "vmViewing=${viewModel.isViewingActivePipeline.value}, " +
                        "vmState=${viewModel.pipelineState.value}, " +
                        "svcRunning=${service.isPipelineRunning}, " +
                        "svcState=${service.pipelineState.value}, " +
                        "items=${viewModel.sessionItems.value.map { it.questionText to it.answerText }}, " +
                        "bindErr=${viewModel.uiState.value.serviceBindError})"
                )
            }
            Thread.sleep(10)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun followUpAfterHomeAndBack_showsActiveProgressAndFollowUpOnScreen() {
        viewModel.submitTextQuestion("First question")
        awaitCondition("first prompt completes on screen") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value.size == 1 &&
                viewModel.sessionItems.value[0].answerText == "First answer from mock LLM"
        }

        // Go to Android Home and come back.
        viewModel.onAppBackgrounded()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        viewModel.onAppForegrounded()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, viewModel.sessionItems.value.size)

        // Launch follow-up while the service is still alive from turn 1.
        viewModel.submitTextQuestion("Follow-up question")
        awaitCondition("follow-up request reaches mock server") {
            secondRequestArrived.count == 0L
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Service should be running follow-up", service.isPipelineRunning)
        assertTrue(viewModel.isPipelineRunning.value)
        assertTrue(viewModel.isViewingActivePipeline.value)
        assertTrue(viewModel.isLlmTurnActive.value)
        assertTrue(
            shouldShowStatusIndicator(
                viewModel.pipelineState.value,
                viewModel.isViewingActivePipeline.value,
                hasLiveTimeline = false
            )
        )
        assertTrue(isPipelineProcessing(viewModel.pipelineState.value))
        assertEquals(2, viewModel.sessionItems.value.size)
        assertEquals("Follow-up question", viewModel.sessionItems.value[1].questionText)
        assertTrue(viewModel.sessionItems.value[1].isProcessing)

        releaseSecondRequest.countDown()
        awaitCondition("follow-up answer completes on screen") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value.size == 2 &&
                viewModel.sessionItems.value[1].answerText == "Follow-up answer from mock LLM"
        }

        assertEquals("First answer from mock LLM", viewModel.sessionItems.value[0].answerText)
        assertEquals("Follow-up answer from mock LLM", viewModel.sessionItems.value[1].answerText)
        assertFalse(viewModel.sessionItems.value[1].isProcessing)
    }

    @Test
    fun followUpFromHistoryReload_rebindsCleanlyDespiteStaleComplete() {
        viewModel.submitTextQuestion("First question")
        awaitCondition("first prompt completes") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value.size == 1 &&
                viewModel.sessionItems.value[0].answerText == "First answer from mock LLM"
        }
        val conversationId = requireNotNull(viewModel.currentConversationId.value)

        viewModel.goHome()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.sessionItems.value.isEmpty())

        viewModel.loadConversation(conversationId)
        awaitCondition("conversation reloaded from history") {
            viewModel.sessionItems.value.size == 1 &&
                viewModel.currentConversationId.value == conversationId
        }

        viewModel.submitTextQuestion("Follow-up from history")
        awaitCondition("follow-up request reaches mock server") {
            secondRequestArrived.count == 0L
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(viewModel.isPipelineRunning.value)
        assertTrue(viewModel.isViewingActivePipeline.value)
        assertEquals(2, viewModel.sessionItems.value.size)
        assertEquals("Follow-up from history", viewModel.sessionItems.value[1].questionText)

        releaseSecondRequest.countDown()
        awaitCondition("follow-up completes") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value[1].answerText == "Follow-up answer from mock LLM"
        }
    }

    @Test
    fun silentTextCompletion_stopsServiceAfterGracePeriod_andFollowUpCancelsDelayedStop() {
        viewModel.submitTextQuestion("First question")
        awaitCondition("first prompt completes") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value.size == 1 &&
                viewModel.sessionItems.value[0].answerText == "First answer from mock LLM"
        }
        assertFalse("Service should not have stopped immediately", Shadows.shadowOf(service).isStoppedBySelf)

        viewModel.submitTextQuestion("Rapid follow-up")
        awaitCondition("second request reaches mock server") {
            secondRequestArrived.count == 0L
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1_500, TimeUnit.MILLISECONDS)

        assertFalse("Active follow-up must not be stopped by turn 1's delayed stop", Shadows.shadowOf(service).isStoppedBySelf)
        assertTrue(service.isPipelineRunning)

        releaseSecondRequest.countDown()
        awaitCondition("second prompt completes") {
            !viewModel.isPipelineRunning.value &&
                viewModel.sessionItems.value.size == 2 &&
                viewModel.sessionItems.value[1].answerText == "Follow-up answer from mock LLM"
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1_500, TimeUnit.MILLISECONDS)
        assertTrue("Completed silent text turn should stop foreground service cleanly", Shadows.shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun shouldIgnoreTerminalPipelineState_guardsPendingPipelineStartAgainstStaleStates() {
        val complete = SlothSpeakService.PipelineState.Complete(
            questionText = "Old Q",
            answerText = "Old A",
            responseId = "resp_1",
            conversationId = 1L,
            audioFiles = emptyList(),
            model = "mock-model",
            reasoningEffort = null,
            llmResponseSeconds = 1
        )
        val error = SlothSpeakService.PipelineState.Error(
            message = "Old error",
            failedStep = SlothSpeakService.FailedStep.LLM
        )
        val ending = SlothSpeakService.PipelineState.InteractiveEnding(conversationId = 1L)
        val listening = SlothSpeakService.PipelineState.ListeningForFollowUp(conversationId = 1L)
        val replayPlaying = SlothSpeakService.PipelineState.Playing(
            questionText = "Old Q",
            answerText = "Old A",
            responseId = "",
            conversationId = -1L,
            currentChunk = 1,
            totalChunks = 1,
            audioFiles = emptyList(),
            isReplay = true
        )
        val transcribed = SlothSpeakService.PipelineState.Transcribed("New follow-up")
        val transcribing = SlothSpeakService.PipelineState.Transcribing
        val thinking = SlothSpeakService.PipelineState.Thinking("New follow-up")

        for (stale in listOf(complete, SlothSpeakService.PipelineState.Idle, error, ending, listening, replayPlaying)) {
            assertTrue(
                "Expected stale $stale to be ignored during pending pipeline bind",
                ConversationViewModel.shouldIgnoreTerminalPipelineState(
                    state = stale,
                    pendingReplyBindCount = 0,
                    pendingPipelineBindCount = 1
                )
            )
        }

        for (active in listOf(transcribed, transcribing, thinking)) {
            assertFalse(
                "Expected active $active NOT to be ignored during pending pipeline bind",
                ConversationViewModel.shouldIgnoreTerminalPipelineState(
                    state = active,
                    pendingReplyBindCount = 0,
                    pendingPipelineBindCount = 1
                )
            )
        }

        assertFalse(
            ConversationViewModel.shouldIgnoreTerminalPipelineState(
                state = complete,
                pendingReplyBindCount = 0,
                pendingPipelineBindCount = 0
            )
        )
    }

    @Test
    fun shouldStopSelfWhenIdle_refusesWhenPipelineOrPlaybackActive() {
        assertTrue(SlothSpeakService.shouldStopSelfWhenIdle(isPipelineRunning = false, hasActivePipeline = false))
        assertFalse(SlothSpeakService.shouldStopSelfWhenIdle(isPipelineRunning = true, hasActivePipeline = false))
        assertFalse(SlothSpeakService.shouldStopSelfWhenIdle(isPipelineRunning = false, hasActivePipeline = true))
        assertFalse(SlothSpeakService.shouldStopSelfWhenIdle(isPipelineRunning = true, hasActivePipeline = true))
    }
}
