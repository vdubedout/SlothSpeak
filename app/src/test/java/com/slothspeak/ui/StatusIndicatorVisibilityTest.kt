package com.slothspeak.ui

import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.service.LiveTurnSnapshot
import com.slothspeak.service.SlothSpeakService
import com.slothspeak.service.SlothSpeakService.FailedStep
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.ui.screens.hasRenderableLiveTimeline
import com.slothspeak.ui.screens.isPipelineProcessing
import com.slothspeak.ui.screens.shouldShowStatusIndicator
import com.slothspeak.viewmodel.ConversationViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Visibility rules behind the home screen's status card and pipeline processing helpers
 * ([shouldShowStatusIndicator] / [isPipelineProcessing]).
 *
 * Covers:
 * - Issue #23 read-aloud `GeneratingAudio` / `Error` states (`fromReadAloud = true`) while
 *   `isViewingActivePipeline == false`.
 * - Issue #35 slim bottom [com.slothspeak.ui.components.StatusIndicator]: LLM thinking/tool states
 *   (`Thinking`, `UsingTool`, `ThinkingComplete`) render inline inside `QAPairCard`'s live
 *   timeline when `hasLiveTimeline = true`, so the bottom bar stays hidden for them while
 *   remaining visible for audio playback/generation, voice capture, errors, and unfocused
 *   tool approvals.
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
        assertFalse(shouldShowStatusIndicator(SlothSpeakService.PipelineState.Idle, isViewingActivePipeline = false))

        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = true))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = true))

        val inProgress = readAloudGenerating.copy(completedChunks = 2, totalChunks = 3, statusMessage = "2/3 complete")
        assertTrue(shouldShowStatusIndicator(inProgress, isViewingActivePipeline = false))
    }

    @Test
    fun readAloud_isPipelineProcessingFlagsRemainAccurate() {
        assertTrue(isPipelineProcessing(readAloudGenerating))
        assertFalse(isPipelineProcessing(readAloudError))
        assertFalse(isPipelineProcessing(SlothSpeakService.PipelineState.Idle))

        assertTrue(shouldShowStatusIndicator(readAloudGenerating, isViewingActivePipeline = false) && isPipelineProcessing(readAloudGenerating))
        assertTrue(shouldShowStatusIndicator(readAloudError, isViewingActivePipeline = false) && !isPipelineProcessing(readAloudError))
    }

    @Test
    fun pipelineStates_hideInlineLlmTimelineStatesAndFollowViewingModeForOthers() {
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
        val transcribing = PipelineState.Transcribing
        val transcribed = PipelineState.Transcribed(questionText = "Q")
        val pipelineGenerating = readAloudGenerating.copy(fromReadAloud = false)
        val pipelineError = readAloudError.copy(fromReadAloud = false)
        val listening = PipelineState.ListeningForFollowUp(conversationId = 1L)

        // When live timeline renders inline (default hasLiveTimeline = true), LLM Thinking /
        // UsingTool / ThinkingComplete do not duplicate in the bottom StatusIndicator.
        for (inlineState in listOf(thinking, usingTool, thinkingComplete)) {
            assertFalse("inline hidden (not viewing): $inlineState", shouldShowStatusIndicator(inlineState, isViewingActivePipeline = false))
            assertFalse("inline hidden (viewing): $inlineState", shouldShowStatusIndicator(inlineState, isViewingActivePipeline = true))
            assertTrue("fallback shown when no live timeline: $inlineState", shouldShowStatusIndicator(inlineState, isViewingActivePipeline = true, hasLiveTimeline = false))
        }

        // AwaitingToolConfirmation is hidden while covered by the modal dialog, and shown if dismissed.
        assertFalse(shouldShowStatusIndicator(awaiting, isViewingActivePipeline = true, isToolConfirmationDialogOpen = true))
        assertTrue(shouldShowStatusIndicator(awaiting, isViewingActivePipeline = true, isToolConfirmationDialogOpen = false))
        assertFalse(shouldShowStatusIndicator(awaiting, isViewingActivePipeline = false, isToolConfirmationDialogOpen = false))

        // Voice capture, audio generation, follow-up listening, and pipeline errors follow viewing mode.
        for (state in listOf(transcribing, transcribed, pipelineGenerating, listening, pipelineError)) {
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

        // "Conversation complete" is shown briefly only while viewing the active pipeline.
        val ending = PipelineState.InteractiveEnding(conversationId = 1L)
        assertFalse(shouldShowStatusIndicator(ending, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(ending, isViewingActivePipeline = true))
        assertFalse(isPipelineProcessing(ending))
    }

    @Test
    fun playback_isShownInBothModes() {
        val replay = PipelineState.Playing(
            questionText = "Q", answerText = "A", responseId = "", conversationId = -1L,
            currentChunk = 1, totalChunks = 2, audioFiles = emptyList()
        )
        val pipelinePlayback = replay.copy(conversationId = 7L, responseId = "resp_1", isPaused = true)

        assertTrue(shouldShowStatusIndicator(replay, isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(replay, isViewingActivePipeline = true))
        assertTrue(shouldShowStatusIndicator(pipelinePlayback, isViewingActivePipeline = false))
        assertTrue(isPipelineProcessing(replay))

        assertTrue(shouldShowStatusIndicator(readAloudError.copy(isRetryable = false), isViewingActivePipeline = false))
        assertTrue(shouldShowStatusIndicator(readAloudError.copy(failedStep = FailedStep.PLAYBACK), isViewingActivePipeline = false))
    }

    @Test
    fun progressivePlayback_generatingWhilePlaying_isShownInBothModes() {
        val generating = PipelineState.Playing(
            questionText = "Q", answerText = "A", responseId = "resp_1", conversationId = 7L,
            currentChunk = 3, totalChunks = 7, audioFiles = emptyList(),
            isGenerating = true, readyChunks = 3, qaPairId = 42L
        )
        val buffering = generating.copy(isBuffering = true)

        for (state in listOf(generating, buffering)) {
            assertTrue("viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = true))
            assertTrue("not viewing: $state", shouldShowStatusIndicator(state, isViewingActivePipeline = false))
            assertTrue("processing: $state", isPipelineProcessing(state))
        }
    }

    @Test
    fun hasRenderableLiveTimeline_isFalseUntilFirstTurnBlockArrives() {
        val emptySnapshot = LiveTurnSnapshot(
            conversationId = 1L,
            qaPairId = null,
            questionText = "Explain Kotlin Flow",
            timeline = TurnTimeline(),
            isActive = true,
            startedAtMs = 1_000L
        )
        val emptyProcessingItem = ConversationViewModel.SessionItem(
            questionText = "Explain Kotlin Flow",
            answerText = null,
            responseId = null,
            audioFiles = null,
            isProcessing = true,
            timeline = TurnTimeline()
        )
        val populatedCompletedItem = ConversationViewModel.SessionItem(
            questionText = "Previous question",
            answerText = "Previous answer",
            responseId = "resp-prev",
            audioFiles = null,
            isProcessing = false,
            timeline = TurnTimeline(blocks = listOf(TurnBlock.Text(id = "prev-txt", markdown = "Previous answer")))
        )

        assertFalse(hasRenderableLiveTimeline(null, emptyList()))
        assertFalse(hasRenderableLiveTimeline(emptySnapshot, listOf(emptyProcessingItem)))
        assertFalse(hasRenderableLiveTimeline(emptySnapshot, listOf(populatedCompletedItem)))

        val populatedSnapshot = emptySnapshot.copy(
            timeline = TurnTimeline(blocks = listOf(TurnBlock.Thinking(id = "t1", text = "Analyzing...")))
        )
        assertTrue(hasRenderableLiveTimeline(populatedSnapshot, listOf(emptyProcessingItem)))

        val populatedProcessingItem = emptyProcessingItem.copy(
            timeline = TurnTimeline(blocks = listOf(TurnBlock.Text(id = "txt1", markdown = "Hello")))
        )
        assertTrue(hasRenderableLiveTimeline(emptySnapshot, listOf(populatedProcessingItem)))
    }
}
