package com.slothspeak.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.LlmProviderType
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.ui.components.playbackStatusText
import com.slothspeak.ui.screens.HomeBottomSection
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Progressive playback status: the pure [playbackStatusText] formatting and
 * Roborazzi captures of the Playing card while later chunks are still
 * generating (`Playing 0:04 / 0:12+`) and while buffering at the frontier.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class ProgressivePlaybackStatusTest {

    // --- playbackStatusText (pure) ---

    @Test
    fun statusText_playingWhileGenerating_appendsPlusToDuration() {
        val (title, detail) = playbackStatusText(
            isPaused = false,
            isBuffering = false,
            isGenerating = true,
            positionMs = 4_200,
            durationMs = 12_500,
            readyChunks = 3,
            totalChunks = 7
        )
        assertEquals("Playing 0:04 / 0:12+", title)
        assertNull("detail only while buffering", detail)
    }

    @Test
    fun statusText_playingWhenComplete_hasNoPlus() {
        val (title, detail) = playbackStatusText(
            isPaused = false,
            isBuffering = false,
            isGenerating = false,
            positionMs = 12_500,
            durationMs = 12_500,
            readyChunks = 7,
            totalChunks = 7
        )
        assertEquals("Playing 0:12 / 0:12", title)
        assertNull(detail)
    }

    @Test
    fun statusText_buffering_showsTitleAndGenerationDetail() {
        val (title, detail) = playbackStatusText(
            isPaused = false,
            isBuffering = true,
            isGenerating = true,
            positionMs = 12_000,
            durationMs = 12_000,
            readyChunks = 3,
            totalChunks = 7
        )
        assertEquals("Buffering 0:12 / 0:12+", title)
        assertEquals("Generating remaining audio… (3/7)", detail)
    }

    @Test
    fun statusText_pausedWhileGenerating_stillShowsGrowingDuration() {
        // The composable clears isBuffering while paused before calling this.
        val (title, detail) = playbackStatusText(
            isPaused = true,
            isBuffering = false,
            isGenerating = true,
            positionMs = 1_000,
            durationMs = 2_000,
            readyChunks = 1,
            totalChunks = 4
        )
        // Generation continues while paused, so the duration keeps its + marker.
        assertEquals("Paused 0:01 / 0:02+", title)
        assertNull(detail)
    }

    // --- Compose captures ---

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

    private val provider = LlmProviderUiState(
        key = "compat:mock-llm",
        type = LlmProviderType.COMPAT,
        displayName = "mock-llm",
        modelId = "mock-llm",
        baseUrl = "http://127.0.0.1:8099/v1/",
        thinkingEnabled = true,
        thinkingLevel = "high",
        thinkingLevels = listOf("low", "high", "max"),
        compatProviderId = "mock-llm",
        availableModels = listOf("mock-llm"),
        active = true
    )

    /** Pipeline playback while later chunks are still being synthesized. */
    private val playingGenerating = PipelineState.Playing(
        questionText = "Tell me a long story",
        answerText = "Once upon a time…",
        responseId = "resp_1",
        conversationId = 7L,
        currentChunk = 3,
        totalChunks = 7,
        audioFiles = emptyList(),
        isGenerating = true,
        readyChunks = 3,
        qaPairId = 42L
    )

    /** Playback caught up with the synthesis frontier. */
    private val playingBuffering = playingGenerating.copy(
        isBuffering = true,
        readyChunks = 3
    )

    @Composable
    private fun BottomSection(state: PipelineState) {
        SlothSpeakTheme {
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    HomeBottomSection(
                        pipelineState = state,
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
                        onGetPosition = { 4_200L },
                        onGetDuration = { 12_500L },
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

    @Test
    fun playing_generating_rendersCardAndHidesComposer() {
        rule.setContent { BottomSection(playingGenerating) }
        rule.waitForIdle()

        rule.onNodeWithText("Playing 0:04 / 0:12+").assertIsDisplayed()
        // Composer hidden while the pipeline is still processing.
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/progressivePlayback_generating.png")
    }

    @Test
    fun playing_buffering_rendersGenerationDetail() {
        rule.setContent { BottomSection(playingBuffering) }
        rule.waitForIdle()

        rule.onNodeWithText("Buffering 0:04 / 0:12+").assertIsDisplayed()
        rule.onNodeWithText("Generating remaining audio… (3/7)").assertIsDisplayed()

        rule.onRoot().captureRoboImage("build/ui-screenshots/progressivePlayback_buffering.png")
    }
}
