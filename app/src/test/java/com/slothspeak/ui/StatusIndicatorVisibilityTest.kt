package com.slothspeak.ui

import com.slothspeak.service.SlothSpeakService
import com.slothspeak.service.SlothSpeakService.FailedStep
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.ui.screens.isPipelineProcessing
import com.slothspeak.ui.screens.shouldShowStatusIndicator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Visibility rules behind the home screen's status card and composer
 * ([shouldShowStatusIndicator] / [isPipelineProcessing]).
 *
 * Reproduces the issue #23 device scenario: **Read aloud** tapped on a finished text
 * answer. Text answers complete silently, so by then `isViewingActivePipeline` is false
 * and the only thing that can make the card visible is the `fromReadAloud` flag on the
 * service's `GeneratingAudio` / `Error` states.
 */
class StatusIndicatorVisibilityTest {

    private val readAloudGenerating = PipelineState.GeneratingAudio(
        questionText = "What is the capital of France?",
        answerText = "The capital of France is Paris.",
        responseId = "resp_1",
        completedChunks = 0,
        totalChunks = 1,
        statusMessage = "Generating audio...",
        fromReadAloud = true
    )

    private val readAloudError = PipelineState.Error(
        message = "HTTP 500: TTS chunk 1/1: all 3 attempts failed",
        failedStep = FailedStep.TTS,
        questionText = "What is the capital of France?",
        answerText = "The capital of France is Paris.",
        responseId = "resp_1",
        qaPairId = 42L,
        model = "mock-llm",
        fromReadAloud = true
    )

    @Test
    fun readAloud_generatingAndError_areShownWhileNotViewingActivePipeline() {
        // The device failure: composer hides (isProcessing) but no card rendered.
        assertFalse(shouldShowStatusIndicator(SlothSpeakService.PipelineState.Idle, isViewingActivePipeline = false))

        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = true))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = true))

        // Progress updates from the TTS monitor keep the flag.
        val inProgress = readAloudGenerating.copy(completedChunks = 2, totalChunks = 3, statusMessage = "2/3 complete")
        assertTrue(shouldShowStatusIndicator(inProgress, isViewingActivePipeline = false))
    }

    @Test
    fun readAloud_generatingHidesComposer_errorAndIdleShowIt() {
        // Mirrors the Pixel 6 dumps: LazyColumn full-height (no composer) while generating,
        // composer back once the TTS error lands, and nothing at all once dismissed.
        assertTrue(isPipelineProcessing(readAloudGenerating))
        assertFalse(isPipelineProcessing(readAloudError))
        assertFalse(isPipelineProcessing(SlothSpeakService.PipelineState.Idle))

        // Both rules together: generating => card + no composer; error => card + composer.
        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = false) && isPipelineProcessing(readAloudGenerating))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = false) && !isPipelineProcessing(readAloudError))
    }

    @Test
    fun pipelineStates_followViewingMode() {
        val thinking = PipelineState.Thinking(questionText = "Q", statusMessage = "Waiting for response...")
        val usingTool = PipelineState.UsingTool(questionText = "Q", toolName = "brave_web_search", summary = "Searching…")
        val awaiting = PipelineState.AwaitingToolConfirmation(
            questionText = "Q",
            request = com.slothspeak.tools.ToolConfirmationRequest(
                toolName = "http_request",
                method = "POST",
                url = "https://api.example.com/x",
                host = "api.example.com",
                headers = emptyMap(),
                bodyPreview = null
            )
        )
        val thinkingComplete = PipelineState.ThinkingComplete(questionText = "Q", answerText = "A", responseId = "resp_1")
        val pipelineGenerating = readAloudGenerating.copy(fromReadAloud = false)
        val pipelineError = readAloudError.copy(fromReadAloud = false)
        val listening = PipelineState.ListeningForFollowUp(conversationId = 1L, previousResponseId = "resp_1")

        // Background pipeline the user navigated away from: no card (unchanged behaviour).
        for (state in listOf(thinking, usingTool, awaiting, thinkingComplete, pipelineGenerating, listening, pipelineError)) {
            assertFalse("not viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = false))
            assertTrue("viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = true))
            assertTrue("processing: $state", isPipelineProcessing(state) || state is PipelineState.Error)
        }

        // Terminal states never show the card, in either mode.
        val complete = PipelineState.Complete(
            questionText = "Q", answerText = "A", responseId = "resp_1", conversationId = 1L,
            audioFiles = emptyList(), model = "gpt-5.5", reasoningEffort = null, llmResponseSeconds = 2
        )
        for (state in listOf(SlothSpeakService.PipelineState.Idle, complete)) {
            assertFalse("terminal: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = false))
            assertFalse("terminal (viewing): $state", shouldShowStatusIndicator(state, isViewingActivePipeline = true))
            assertFalse("terminal processing: $state", isPipelineProcessing(state))
        }

        // "Conversation complete" is shown briefly only while viewing the active pipeline
        // and never hides the composer (unchanged behaviour).
        val ending = PipelineState.InteractiveEnding(conversationId = 1L)
        assertFalse(shouldShowStatusIndicator(ending, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(ending, isViewingActivePipeline = true))
        assertFalse(isPipelineProcessing(ending))
    }

    @Test
    fun playback_isShownInBothModes() {
        // Replay of a stored answer runs with isViewingActivePipeline == false too.
        val replay = PipelineState.Playing(
            questionText = "Q", answerText = "A", responseId = "", conversationId = -1L,
            currentChunk = 1, totalChunks = 2, audioFiles = emptyList()
        )
        val pipelinePlayback = replay.copy(conversationId = 7L, responseId = "resp_1", isPaused = true)

        assertTrue(shouldShowStatusIndicator(replay, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(replay, isViewingActivePipeline = true))
        assertTrue(shouldShowStatusIndicator(pipelinePlayback, isViewingActivePipeline = false))
        assertTrue(isPipelineProcessing(replay))

        // A non-retryable read-aloud error still shows (Retry button is hidden by StatusIndicator).
        assertTrue(shouldShowStatusIndicator(readAloudError.copy(isRetryable = false), isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudError.copy(failedStep = FailedStep.PLAYBACK), isViewingActivePipeline = false))
    }

    @Test
    fun progressivePlayback_generatingWhilePlaying_isShownInBothModes_andHidesComposer() {
        // Progressive playback: audio plays after chunk 0 while later chunks are
        // still synthesizing (isGenerating) and when buffering at the frontier.
        val generating = PipelineState.Playing(
            questionText = "Q", answerText = "A", responseId = "resp_1", conversationId = 7L,
            currentChunk = 3, totalChunks = 7, audioFiles = emptyList(),
            isGenerating = true, readyChunks = 3, qaPairId = 42L
        )
        val buffering = generating.copy(isBuffering = true)

        for (state in listOf(generating, buffering)) {
            assertTrue("viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = true))
            assertTrue("not viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = false))
            assertTrue("processing (composer hidden): $state", isPipelineProcessing(state))
        }
    }
}
