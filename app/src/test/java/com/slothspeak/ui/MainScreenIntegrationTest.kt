package com.slothspeak.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.harness.SourceItem
import com.slothspeak.harness.SteerStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.harness.ToolBlockKind
import com.slothspeak.harness.ToolBlockStatus
import com.slothspeak.service.LiveTurnSnapshot
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.tools.MediaStorage
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.ui.components.QAPairCard
import com.slothspeak.ui.screens.ConversationListWithJumpToLatest
import com.slothspeak.ui.screens.HomeBottomSection
import com.slothspeak.ui.screens.hasRenderableLiveTimeline
import com.slothspeak.ui.theme.SlothSpeakTheme
import com.slothspeak.viewmodel.ConversationViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose UI + Roborazzi integration tests for Issue #35 Wave 5A:
 * - Always-available [com.slothspeak.ui.components.ChatComposer] with Stop/Steer controls
 *   while hiding redundant LLM [com.slothspeak.ui.components.StatusIndicator] cards.
 * - Simultaneous playback mini-player + follow-up [com.slothspeak.ui.components.ChatComposer].
 * - [QAPairCard] chronological [TurnTimeline], legacy fallback, [SourcesRow], and [InlineImageBlock].
 * - Sticky auto-scroll and `"Jump to latest"` pill in [ConversationListWithJumpToLatest].
 * - Re-focusing tool confirmation from timeline approval badge or status bar.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class MainScreenIntegrationTest {

    @get:Rule
    val roborazziRule = RoborazziRule(
        options = RoborazziRule.Options(
            roborazziOptions = RoborazziOptions(
                taskType = RoborazziTaskType.Record
            )
        )
    )

    @get:Rule
    val rule = createComposeRule()

    private val provider = CompatibleProviderConfig.createZai("zai-1").let { zai ->
        LlmProviderUiState(
            providerId = zai.id,
            displayName = zai.displayName,
            modelId = zai.modelId,
            baseUrl = zai.baseUrl,
            active = true,
            thinkingEnabled = true,
            thinkingLevel = "high",
            hasKey = true
        )
    }

    @Test
    fun homeBottomSection_thinkingAndUsingTool_showsStopSteerComposerAndHidesLlmStatusCard_png() {
        var state by mutableStateOf<PipelineState>(
            PipelineState.Thinking(
                questionText = "Explain Kotlin Flow",
                reasoningEffort = "high",
                statusMessage = "Waiting for response...",
                elapsedSeconds = 3
            )
        )
        var midTurnSwitched by mutableStateOf(false)
        val sentSteers = mutableListOf<String>()
        var stopCalls = 0

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Spacer(modifier = Modifier.weight(1f))
                        HomeBottomSection(
                            pipelineState = state,
                            isViewingActivePipeline = true,
                            isMuted = false,
                            currentSpeed = 1.0f,
                            voiceAvailable = true,
                            activeProvider = provider,
                            onRetry = {},
                            onCancel = {},
                            onDismissError = {},
                            onStop = {},
                            onRestartPlayback = {},
                            onRewind20s = {},
                            onForward30s = {},
                            onPause = {},
                            onResume = {},
                            onSpeedChange = {},
                            onGetPosition = { 0L },
                            onGetDuration = { 0L },
                            onStopConversation = {},
                            onToggleMute = {},
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = { sentSteers += it },
                            onModelPillClick = {},
                            onStopGeneration = { stopCalls++ },
                            midTurnModelSwitched = midTurnSwitched
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Redundant LLM StatusIndicator is hidden while inline timeline handles it
        rule.onNodeWithText("Thinking...").assertDoesNotExist()
        rule.onNodeWithText("Waiting for response...").assertDoesNotExist()

        // Composer is active in Stop/Steer mode
        rule.onNodeWithText("Steer or add instructions…").assertIsDisplayed()
        rule.onNodeWithText("Stop").assertIsDisplayed()

        // Switch to UsingTool + mid-turn model notice
        state = PipelineState.UsingTool(
            questionText = "Explain Kotlin Flow",
            toolName = "brave_web_search",
            summary = "Searching web: \"Kotlin Flow\"",
            elapsedSeconds = 5
        )
        midTurnSwitched = true
        rule.waitForIdle()

        rule.onNodeWithText("Searching web: \"Kotlin Flow\"").assertDoesNotExist()
        rule.onNodeWithText("Applies to next turn").assertIsDisplayed()

        rule.onRoot().captureRoboImage("build/ui-screenshots/mainScreen_activeTurnComposer.png")

        // Typing switches to Steer + compact Stop, and both callbacks work
        rule.onNodeWithText("Steer or add instructions…").performTextInput("Include SharedFlow")
        rule.waitForIdle()
        rule.onNodeWithText("Steer").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf("Include SharedFlow"), sentSteers)

        rule.onNodeWithContentDescription("Stop").performClick()
        rule.waitForIdle()
        assertEquals(1, stopCalls)
    }

    @Test
    fun homeBottomSection_playingAndGeneratingAudio_rendersMiniPlayerAndComposerTogether_png() {
        var state by mutableStateOf<PipelineState>(
            PipelineState.Playing(
                questionText = "What is the capital of France?",
                answerText = "Paris.",
                responseId = "resp_1",
                conversationId = 10L,
                currentChunk = 1,
                totalChunks = 3,
                audioFiles = emptyList(),
                isPaused = false,
                isGenerating = false
            )
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Spacer(modifier = Modifier.weight(1f))
                        HomeBottomSection(
                            pipelineState = state,
                            isViewingActivePipeline = true,
                            isMuted = false,
                            currentSpeed = 1.0f,
                            voiceAvailable = true,
                            activeProvider = provider,
                            onRetry = {},
                            onCancel = {},
                            onDismissError = {},
                            onStop = {},
                            onRestartPlayback = {},
                            onRewind20s = {},
                            onForward30s = {},
                            onPause = {},
                            onResume = {},
                            onSpeedChange = {},
                            onGetPosition = { 4_000L },
                            onGetDuration = { 18_000L },
                            onStopConversation = {},
                            onToggleMute = {},
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            onModelPillClick = {}
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        // Both audio mini-player and idle follow-up composer are displayed simultaneously
        rule.onNodeWithText("Playing 0:04 / 0:18").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
        rule.onNodeWithContentDescription("Voice chat").assertIsDisplayed()
        rule.onNodeWithContentDescription("Send").assertIsDisplayed()

        rule.onRoot().captureRoboImage("build/ui-screenshots/mainScreen_playingWithComposer.png")

        // GeneratingAudio also coexists with ChatComposer
        state = PipelineState.GeneratingAudio(
            questionText = "What is the capital of France?",
            answerText = "Paris.",
            responseId = "resp_1",
            completedChunks = 1,
            totalChunks = 3,
            fromReadAloud = false
        )
        rule.waitForIdle()

        rule.onNodeWithText("Generating audio (1/3)...").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
    }

    @Test
    fun qaPairCard_liveTimelineWithSourcesAndLocalMedia_rendersChronologically_png() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mediaStorage = MediaStorage(context.filesDir)
        val savedRelPath = mediaStorage.saveBase64Image(
            conversationId = 99L,
            base64Data = TINY_PNG_BASE64,
            mimeType = "image/png"
        )!!
        try {
            var interruptedSteerId: String? = null
            val timeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.Thinking(
                        id = "think-1",
                        text = "Checking latest docs and local attachment.",
                        durationMs = 2_400L,
                        isStreaming = false
                    ),
                    TurnBlock.ToolCall(
                        id = "tool-search-1",
                        callId = "call-1",
                        toolName = "brave_web_search",
                        kind = ToolBlockKind.WEB_SEARCH,
                        displayTitle = "Brave Web Search",
                        subtitle = "Kotlin Compose 2026",
                        argumentsJson = """{"query":"Kotlin Compose 2026"}""",
                        status = ToolBlockStatus.SUCCESS,
                        durationMs = 310L,
                        resultPreview = "1. Jetpack Compose Docs\n   URL: https://developer.android.com/compose\n   Official Compose UI documentation."
                    ),
                    TurnBlock.Steer(
                        id = "steer-1",
                        text = "Keep it brief",
                        timestampMs = 1_000L,
                        status = SteerStatus.QUEUED
                    ),
                    TurnBlock.Text(
                        id = "txt-1",
                        markdown = "Here is a brief snippet:\n\n```kotlin\nval ready = true",
                        isStreaming = true
                    )
                ),
                sources = listOf(
                    SourceItem(
                        title = "Jetpack Compose Docs",
                        url = "https://developer.android.com/compose",
                        domain = "developer.android.com",
                        snippet = "Official Compose UI documentation."
                    )
                ),
                media = listOf(
                    MediaAttachment(
                        id = "att-local-1",
                        kind = MediaKind.LOCAL_FILE_IMAGE,
                        uri = savedRelPath,
                        altText = "Rendered diagram"
                    )
                ),
                wasStopped = true
            )

            rule.setContent {
                SlothSpeakTheme {
                    Surface(modifier = Modifier.fillMaxWidth()) {
                        QAPairCard(
                            questionText = "Show Compose docs and diagram",
                            answerText = null,
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            model = "glm-5.3",
                            llmResponseSeconds = 3,
                            canSpeak = true,
                            onSpeakClick = {},
                            timeline = timeline,
                            mediaStorage = mediaStorage,
                            onInterruptSteerClick = { interruptedSteerId = it.id }
                        )
                    }
                }
            }
            rule.waitForIdle()

            rule.onNodeWithText("Thought for 2s").assertExists()
            rule.onNodeWithText("Brave Web Search").assertExists()
            rule.onNodeWithText("↳ Steered: \"Keep it brief\"").assertExists()
            rule.onNodeWithText("Interrupt now").performClick()
            rule.waitForIdle()
            assertEquals("steer-1", interruptedSteerId)

            rule.onNodeWithText("val ready = true").assertExists()
            rule.onNodeWithText("Stopped").assertExists()
            rule.onNodeWithText("Rendered diagram").assertExists()
            rule.onNodeWithText("Sources (1)").assertExists()
            rule.onNodeWithText("Jetpack Compose Docs").assertExists()
            rule.onNodeWithContentDescription("Read aloud").assertExists()
            rule.onNodeWithContentDescription("Copy").assertExists()

            rule.onRoot().captureRoboImage("build/ui-screenshots/qaPairCard_liveTimeline.png")
        } finally {
            mediaStorage.deleteConversationMedia(99L)
        }
    }

    @Test
    fun qaPairCard_legacyFallback_synthesizesChronologicalTimelineWhenTimelineIsNull() {
        val legacyTrace = listOf(
            ToolTraceEntry(
                name = "brave_web_search",
                argumentsJson = """{"query":"capital of France"}""",
                resultPreview = "1. Paris — Wikipedia\n   URL: https://en.wikipedia.org/wiki/Paris",
                isError = false,
                durationMs = 180L
            )
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    QAPairCard(
                        questionText = "What is the capital of France?",
                        answerText = "The capital of France is Paris.",
                        timestamp = 1700000000000L,
                        audioFiles = null,
                        onReplayClick = null,
                        reasoningText = "France's capital has been Paris for centuries.",
                        toolTrace = legacyTrace,
                        canSpeak = true,
                        onSpeakClick = {}
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Thought").assertExists()
        rule.onNodeWithText("Brave Web Search").assertExists()
        rule.onNodeWithText("180ms").assertExists()
        rule.onNodeWithText("The capital of France is Paris.").assertExists()
        rule.onNodeWithText("Sources (1)").assertExists()
        rule.onNodeWithContentDescription("Read aloud").assertExists()
        rule.onNodeWithContentDescription("Copy").assertExists()
    }

    @Test
    fun conversationList_jumpToLatestAppearsWhenScrolledUpDuringStreamingAndScrollsToBottom_png() {
        val pairs = (1..12).map { idx ->
            "Question $idx" to "Detailed answer number $idx explaining the architecture and timeline integration in depth."
        }

        rule.setContent {
            val listState = rememberLazyListState()

            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ConversationListWithJumpToLatest(
                            listState = listState,
                            itemCount = pairs.size,
                            liveContentVersion = pairs.size,
                            isStreamingActive = true,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            items(pairs) { (q, a) ->
                                QAPairCard(
                                    questionText = q,
                                    answerText = a,
                                    timestamp = 1700000000000L,
                                    audioFiles = null,
                                    onReplayClick = null
                                )
                            }
                            item {
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        // Auto-followed to bottom on initial load; Jump to latest is hidden
        rule.onAllNodesWithText("Jump to latest").assertEqualsCount(0)
        rule.onNodeWithText("Question 12").assertIsDisplayed()

        // Simulate user swiping down to scroll up in the conversation
        rule.onNodeWithText("Question 12").performTouchInput {
            swipeDown()
        }
        rule.waitForIdle()

        rule.onNodeWithText("Jump to latest").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/ui-screenshots/mainScreen_jumpToLatest.png")

        // Tap Jump to latest -> returns to bottom and dismisses the pill
        rule.onNodeWithText("Jump to latest").performClick()
        rule.waitForIdle()

        rule.onAllNodesWithText("Jump to latest").assertEqualsCount(0)
        rule.onNodeWithText("Question 12").assertIsDisplayed()
    }

    @Test
    fun conversationList_staysOnNewestTurnWhileItStreamsBeyondTheViewport() {
        val lines = mutableStateListOf<String>()
        lines += (1..3).map(::streamingLine)
        val listState = setStreamingConversation(lines) { true }
        awaitText(streamingLine(3))
        // The newest turn starts anchored at its very top (question + beginning of the answer).
        assertEquals(0 to 0, firstVisiblePosition(listState))

        // Stream far beyond the viewport, one chunk at a time: never yanked towards the bottom.
        var next = 4
        repeat(14) {
            lines += streamingLine(next)
            awaitText(streamingLine(next))
            assertEquals("chunk $next moved the list", 0 to 0, firstVisiblePosition(listState))
            next++
        }

        // The card really does overflow, so staying at (0, 0) is a meaningful assertion.
        rule.runOnIdle { assertTrue(listState.canScrollForward) }
        // Staying put is not "scrolling up": no pill while reading from the top.
        rule.onAllNodesWithText("Jump to latest").assertEqualsCount(0)
    }

    @Test
    fun conversationList_preservesUserScrollAcrossStreamingChunksAndTurnCompletion() {
        val lines = mutableStateListOf<String>()
        lines += (1..40).map(::streamingLine)
        var streaming by mutableStateOf(true)
        val listState = setStreamingConversation(lines) { streaming }
        awaitText(streamingLine(40))

        // The user scrolls down to read ahead inside the streaming answer (slow, short drag on
        // the list itself, injected from the bottom edge up to the middle of the viewport).
        rule.onNode(hasScrollAction()).performTouchInput {
            swipeUp(endY = centerY, durationMillis = 2_000)
        }
        rule.waitForIdle()
        val userPosition = firstVisiblePosition(listState)
        assertEquals("still inside the single turn", 0, userPosition.first)
        assertTrue("expected the user to be scrolled into the answer, got $userPosition", userPosition.second > 0)
        // Reading ahead is not "scrolling up": no pill, and no auto-follow.
        rule.onAllNodesWithText("Jump to latest").assertEqualsCount(0)

        // Further chunks grow the answer below the viewport: the exact position is kept.
        var next = 41
        repeat(3) {
            lines += streamingLine(next)
            awaitText(streamingLine(next))
            assertEquals("chunk $next shifted the list", userPosition, firstVisiblePosition(listState))
            next++
        }

        // The turn completes: still no jump to the bottom.
        streaming = false
        rule.waitForIdle()
        assertEquals("completion shifted the list", userPosition, firstVisiblePosition(listState))
        rule.onAllNodesWithText("Jump to latest").assertEqualsCount(0)
    }

    /**
     * A single [QAPairCard] whose answer streams as growing markdown inside
     * [ConversationListWithJumpToLatest] (plus the trailing status spacer the real screen has).
     */
    private fun setStreamingConversation(
        lines: List<String>,
        isStreaming: () -> Boolean
    ): LazyListState {
        val listState = LazyListState()
        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ConversationListWithJumpToLatest(
                            listState = listState,
                            itemCount = 1,
                            // A fresh instance per chunk, like the service's live TurnTimeline.
                            liveContentVersion = lines.toList(),
                            isStreamingActive = isStreaming(),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            item {
                                QAPairCard(
                                    questionText = STREAMING_QUESTION,
                                    answerText = null,
                                    timestamp = 1700000000000L,
                                    audioFiles = null,
                                    onReplayClick = null,
                                    timeline = TurnTimeline(
                                        blocks = listOf(
                                            TurnBlock.Text(
                                                id = "txt-stream",
                                                markdown = lines.joinToString("\n\n"),
                                                isStreaming = true
                                            )
                                        )
                                    )
                                )
                            }
                            item {
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }
                    }
                }
            }
        }
        return listState
    }

    /** Blocks until [text] (substring) is rendered and the list has settled after it. */
    private fun awaitText(text: String) {
        rule.waitUntil(timeoutMillis = 10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
    }

    /** One streamed paragraph, long enough to wrap over several rows so the card grows fast. */
    private fun streamingLine(number: Int): String =
        "Line $number of the answer, written long enough to wrap across several rows so the " +
            "streaming card quickly grows much taller than the viewport on a phone."

    private fun firstVisiblePosition(listState: LazyListState): Pair<Int, Int> =
        rule.runOnIdle { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }

    @Test
    fun awaitingToolConfirmation_approvalCardAndStatusIndicatorTriggerRefocus() {
        var cardClicks = 0
        var statusClicks = 0
        val awaitingState = PipelineState.AwaitingToolConfirmation(
            questionText = "Delete issue #42",
            request = ToolConfirmationRequest(
                toolName = "mcp__github__delete_issue",
                kind = ToolConfirmationKind.MCP_TOOL,
                host = "mcp.github.example",
                mcpServerName = "GitHub",
                mcpRawToolName = "delete_issue"
            )
        )
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.ToolCall(
                    id = "tool-confirm",
                    callId = "c-confirm",
                    toolName = "mcp__github__delete_issue",
                    kind = ToolBlockKind.MCP,
                    displayTitle = "delete_issue",
                    argumentsJson = """{"issue_number":42}""",
                    status = ToolBlockStatus.AWAITING_APPROVAL
                )
            )
        )

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize().padding(top = 16.dp)) {
                        QAPairCard(
                            questionText = "Delete issue #42",
                            answerText = null,
                            timestamp = 1700000000000L,
                            audioFiles = null,
                            onReplayClick = null,
                            timeline = timeline,
                            onApprovalClick = { cardClicks++ },
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        HomeBottomSection(
                            pipelineState = awaitingState,
                            isViewingActivePipeline = true,
                            isMuted = false,
                            currentSpeed = 1.0f,
                            voiceAvailable = false,
                            activeProvider = provider,
                            onRetry = {},
                            onCancel = {},
                            onDismissError = {},
                            onStop = {},
                            onRestartPlayback = {},
                            onRewind20s = {},
                            onForward30s = {},
                            onPause = {},
                            onResume = {},
                            onSpeedChange = {},
                            onGetPosition = { 0L },
                            onGetDuration = { 0L },
                            onStopConversation = {},
                            onToggleMute = {},
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            onModelPillClick = {},
                            isToolConfirmationDialogOpen = false,
                            onStatusIndicatorClick = { statusClicks++ }
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Approval needed").performClick()
        rule.waitForIdle()
        assertEquals(1, cardClicks)

        rule.onNodeWithText("Allow delete_issue on GitHub?").performClick()
        rule.waitForIdle()
        assertEquals(1, statusClicks)
    }

    @Test
    fun homeBottomSection_emptyLiveTimelineShowsThinkingFallback_thenHidesOnFirstTurnBlock() {
        val thinkingState = PipelineState.Thinking(
            questionText = "Explain Kotlin Flow",
            reasoningEffort = "",
            statusMessage = "Waiting for response...",
            elapsedSeconds = 2
        )
        val initialSnapshot = LiveTurnSnapshot(
            conversationId = 1L,
            qaPairId = null,
            questionText = "Explain Kotlin Flow",
            timeline = TurnTimeline(),
            isActive = true,
            startedAtMs = 1_000L
        )
        val sessionItems = listOf(
            ConversationViewModel.SessionItem(
                questionText = "Explain Kotlin Flow",
                answerText = null,
                responseId = null,
                audioFiles = null,
                isProcessing = true,
                timeline = TurnTimeline()
            )
        )
        var snapshot by mutableStateOf(initialSnapshot)

        rule.setContent {
            SlothSpeakTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Spacer(modifier = Modifier.weight(1f))
                        HomeBottomSection(
                            pipelineState = thinkingState,
                            isViewingActivePipeline = true,
                            isMuted = false,
                            currentSpeed = 1.0f,
                            voiceAvailable = true,
                            activeProvider = provider,
                            onRetry = {},
                            onCancel = {},
                            onDismissError = {},
                            onStop = {},
                            onRestartPlayback = {},
                            onRewind20s = {},
                            onForward30s = {},
                            onPause = {},
                            onResume = {},
                            onSpeedChange = {},
                            onGetPosition = { 0L },
                            onGetDuration = { 0L },
                            onStopConversation = {},
                            onToggleMute = {},
                            onMicClick = {},
                            onVoiceUnavailable = {},
                            onSend = {},
                            onModelPillClick = {},
                            isLlmTurnActive = true,
                            hasLiveTimeline = hasRenderableLiveTimeline(snapshot, sessionItems)
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        assertFalse(hasRenderableLiveTimeline(snapshot, sessionItems))
        rule.onNodeWithText("Thinking...").assertIsDisplayed()
        rule.onNodeWithText("Waiting for response... (2s)").assertIsDisplayed()
        rule.onNodeWithText("Steer or add instructions…").assertIsDisplayed()

        snapshot = snapshot.copy(
            timeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.Thinking(id = "think-1", text = "Analyzing...", isStreaming = true)
                )
            )
        )
        rule.waitForIdle()

        assertTrue(hasRenderableLiveTimeline(snapshot, sessionItems))
        rule.onNodeWithText("Thinking...").assertDoesNotExist()
        rule.onNodeWithText("Waiting for response... (2s)").assertDoesNotExist()
        rule.onNodeWithText("Steer or add instructions…").assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertEqualsCount(expected: Int) {
        val actual = fetchSemanticsNodes().size
        assertTrue("Expected $expected nodes but found $actual", actual == expected)
    }

    private companion object {
        const val STREAMING_QUESTION = "Explain streaming scroll behaviour in detail"

        // Valid 1x1 transparent PNG
        const val TINY_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
    }
}
