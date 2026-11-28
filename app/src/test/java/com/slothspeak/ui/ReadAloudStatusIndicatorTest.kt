package com.slothspeak.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziRule
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import com.slothspeak.data.LlmProviderType
import com.slothspeak.data.LlmProviderUiState
import com.slothspeak.service.SlothSpeakService
import com.slothspeak.service.SlothSpeakService.FailedStep
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.ui.screens.HomeBottomSection
import com.slothspeak.ui.theme.SlothSpeakTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose coverage for the issue #23 device scenario: **Read aloud** tapped on a finished
 * text answer while the conversation is NOT the active pipeline
 * (`isViewingActivePipeline == false` — the case for every silent text answer and for
 * conversations loaded from history). The service then emits
 * [PipelineState.GeneratingAudio] with `fromReadAloud = true`, followed — when TTS fails —
 * by [PipelineState.Error] with `fromReadAloud = true`.
 *
 * Exercises the real home-screen bottom section ([HomeBottomSection], what
 * [com.slothspeak.ui.screens.MainScreen] renders below the conversation list): the status
 * visibility rule, the [com.slothspeak.ui.components.StatusIndicator] content and the
 * composer visibility, with the exact state/flag values the service emits on device.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalRoborazziApi::class)
class ReadAloudStatusIndicatorTest {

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

    /** Exactly what `synthesizeAndPlayReply()` emits first. */
    private val generating = PipelineState.GeneratingAudio(
        questionText = "What is the capital of France?",
        answerText = "The capital of France is Paris.",
        responseId = "resp_1",
        completedChunks = 0,
        totalChunks = 1,
        statusMessage = "Generating audio...",
        fromReadAloud = true
    )

    /** Exactly what `handleError(…, fromReadAloud = true)` emits when TTS fails. */
    private val ttsFailure = PipelineState.Error(
        message = "HTTP 500: TTS chunk 1/1: all 3 attempts failed",
        failedStep = FailedStep.TTS,
        questionText = "What is the capital of France?",
        answerText = "The capital of France is Paris.",
        responseId = "resp_1",
        qaPairId = 42L,
        model = "mock-llm",
        isRetryable = true,
        fromReadAloud = true
    )

    private class Callbacks {
        var retries = 0
        var cancels = 0
        var dismisses = 0
    }

    /** Stands in for MainScreen's wiring of [HomeBottomSection] to the ViewModel. */
    @Composable
    private fun BottomSection(
        state: PipelineState,
        isViewingActivePipeline: Boolean,
        callbacks: Callbacks,
        onDismissError: () -> Unit = { callbacks.dismisses++ }
    ) {
        SlothSpeakTheme {
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    HomeBottomSection(
                        pipelineState = state,
                        isViewingActivePipeline = isViewingActivePipeline,
                        isMuted = false,
                        currentSpeed = 1.0f,
                        voiceAvailable = false,
                        activeProvider = provider,
                        onRetry = { callbacks.retries++ },
                        onCancel = { callbacks.cancels++ },
                        onDismissError = onDismissError,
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
                        onModelPillClick = {}
                    )
                }
            }
        }
    }

    @Test
    fun readAloud_generating_rendersStatusCardAndHidesComposer() {
        val callbacks = Callbacks()
        rule.setContent { BottomSection(generating, isViewingActivePipeline = false, callbacks) }
        rule.waitForIdle()

        // The "Generating audio…" card that never rendered on the Pixel 6
        // (ui_r5_generating.xml: LazyColumn full-height, no composer, no card).
        rule.onNodeWithText("Generating audio (0/1)...").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cancel").assertIsDisplayed()
        rule.onNodeWithText("🔊").assertIsDisplayed() // mute toggle lives on the same card

        // Composer hidden while synthesizing — exactly as on the device.
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()
        rule.onNodeWithContentDescription("Voice chat").assertDoesNotExist()

        // The card's ✕ is the pipeline cancel (confirmation dialog), not the error dismiss.
        rule.onNodeWithContentDescription("Cancel").performClick()
        rule.waitForIdle()
        assertEquals(1, callbacks.cancels)
        assertEquals(0, callbacks.dismisses)

        rule.onRoot().captureRoboImage("build/ui-screenshots/readAloudStatus_generating.png")
    }

    @Test
    fun readAloud_error_rendersRetryAndCancelAndRestoresComposer() {
        val callbacks = Callbacks()
        rule.setContent { BottomSection(ttsFailure, isViewingActivePipeline = false, callbacks) }
        rule.waitForIdle()

        // Error card with Retry + Cancel — never rendered on the Pixel 6
        // (ui_r5_error.xml: composer back, no card).
        rule.onNodeWithText("HTTP 500: TTS chunk 1/1: all 3 attempts failed").assertIsDisplayed()
        rule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Cancel").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals("Retry re-runs read-aloud synthesis", 1, callbacks.retries)
        assertEquals("Cancel dismisses the read-aloud error", 1, callbacks.dismisses)

        // Composer is back so the user can keep chatting; no stray card buttons remain.
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
        rule.onNodeWithContentDescription("Voice chat").assertIsDisplayed()
        rule.onNodeWithContentDescription("Cancel").assertDoesNotExist()
        rule.onNodeWithText("🔊").assertDoesNotExist()

        rule.onRoot().captureRoboImage("build/ui-screenshots/readAloudStatus_error.png")
    }

    @Test
    fun readAloud_deviceSequence_generatingThenErrorThenDismissed() {
        val callbacks = Callbacks()
        var state by mutableStateOf<PipelineState>(SlothSpeakService.PipelineState.Idle)
        rule.setContent {
            BottomSection(
                state = state,
                isViewingActivePipeline = false,
                callbacks = callbacks,
                // ViewModel.dismissError() → service returns to Idle
                onDismissError = { callbacks.dismisses++; state = SlothSpeakService.PipelineState.Idle }
            )
        }
        rule.waitForIdle()

        // 1. Finished text answer: composer only.
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
        rule.onNodeWithText("Generating audio (0/1)...").assertDoesNotExist()

        // 2. synthesizeAndPlayReply() emits GeneratingAudio(fromReadAloud = true).
        state = generating
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (0/1)...").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()

        // 3. TTS progress updates keep the card current.
        state = generating.copy(completedChunks = 1, totalChunks = 2, statusMessage = "1/2 complete")
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (1/2)...").assertIsDisplayed()
        rule.onNodeWithText("Generating audio (0/1)...").assertDoesNotExist()

        // 4. TTS fails: handleError(fromReadAloud = true) emits Error(fromReadAloud = true).
        state = ttsFailure
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (1/2)...").assertDoesNotExist()
        rule.onNodeWithText("Retry").assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()

        // 5. Retry → the service re-enters read-aloud synthesis (GeneratingAudio again).
        rule.onNodeWithText("Retry").performClick()
        rule.waitForIdle()
        assertEquals(1, callbacks.retries)
        state = generating
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (0/1)...").assertIsDisplayed()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()

        // 6. Second failure, then Cancel → dismissError() returns to Idle: card gone,
        //    composer back (the answer itself lives in the list above and is untouched).
        state = ttsFailure
        rule.waitForIdle()
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        assertEquals(1, callbacks.dismisses)
        rule.onNodeWithText("HTTP 500: TTS chunk 1/1: all 3 attempts failed").assertDoesNotExist()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Cancel").assertDoesNotExist()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
    }

    @Test
    fun readAloud_statesDriveCardWhileViewingActivePipelineToo() {
        // Read aloud tapped on an older answer while a pipeline is still running
        // (isViewingActivePipeline true): the read-aloud states still drive the card.
        val callbacks = Callbacks()
        var state by mutableStateOf<PipelineState>(generating)
        rule.setContent { BottomSection(state, isViewingActivePipeline = true, callbacks) }
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (0/1)...").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()

        state = ttsFailure
        rule.waitForIdle()
        rule.onNodeWithText("Retry").assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()
    }

    @Test
    fun pipelineStatesWithoutReadAloudFlag_followViewingModeOnly() {
        // Unchanged behaviour: a background pipeline's error/synthesis is not surfaced as a
        // card when the user is elsewhere — only read-aloud states are, via fromReadAloud.
        val callbacks = Callbacks()
        var state by mutableStateOf<PipelineState>(ttsFailure.copy(fromReadAloud = false))
        var isViewingActivePipeline by mutableStateOf(false)
        rule.setContent {
            BottomSection(state, isViewingActivePipeline = isViewingActivePipeline, callbacks = callbacks)
        }
        rule.waitForIdle()
        rule.onNodeWithText("Retry").assertDoesNotExist()
        rule.onNodeWithText("Cancel").assertDoesNotExist()
        rule.onNodeWithText("HTTP 500: TTS chunk 1/1: all 3 attempts failed").assertDoesNotExist()
        rule.onNodeWithText("Ask anything…").assertIsDisplayed()

        // A background pipeline synthesizing audio: no card, but the composer still hides
        // (it counts as processing).
        state = generating.copy(fromReadAloud = false)
        rule.waitForIdle()
        rule.onNodeWithText("Generating audio (0/1)...").assertDoesNotExist()
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()

        // Viewing the active pipeline: the card is back.
        state = PipelineState.Thinking(
            questionText = "What is the capital of France?",
            statusMessage = "Waiting for response..."
        )
        isViewingActivePipeline = true
        rule.waitForIdle()
        rule.onNodeWithText("Thinking...").assertIsDisplayed()
        rule.onNodeWithText("Waiting for response...").assertIsDisplayed()
        rule.onNodeWithText("Ask anything…").assertDoesNotExist()
    }
}
