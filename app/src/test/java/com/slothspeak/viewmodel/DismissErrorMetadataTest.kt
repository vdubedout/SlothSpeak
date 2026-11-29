package com.slothspeak.viewmodel

import com.slothspeak.service.SlothSpeakService
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DismissErrorMetadataTest {

    @Test
    fun applyDismissedTtsErrorMetadata_linksQaPairResponseAndModelOnMatchingItem() {
        val prior = ConversationViewModel.SessionItem(
            questionText = "First question",
            answerText = "First answer",
            responseId = "resp_1",
            audioFiles = null,
            model = "gpt-5.5",
            qaPairId = 10L
        )
        val failedTtsItem = ConversationViewModel.SessionItem(
            questionText = "Second question",
            answerText = "Second answer",
            responseId = null,
            audioFiles = null,
            isProcessing = false,
            model = null,
            qaPairId = null
        )
        val errorState = SlothSpeakService.PipelineState.Error(
            message = "On-device TTS request rejected (code=-1, chars=4050, engineLimit=4000)",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Second question",
            answerText = "Second answer",
            responseId = "resp_2",
            conversationId = 7L,
            qaPairId = 11L,
            model = "claude-opus-4-8"
        )

        val patched = ConversationViewModel.applyDismissedTtsErrorMetadata(
            items = listOf(prior, failedTtsItem),
            errorState = errorState
        )

        assertEquals(2, patched.size)
        assertEquals(10L, patched[0].qaPairId)
        assertEquals("gpt-5.5", patched[0].model)
        assertEquals(11L, patched[1].qaPairId)
        assertEquals("resp_2", patched[1].responseId)
        assertEquals("claude-opus-4-8", patched[1].model)
        assertEquals("Second answer", patched[1].answerText)
    }

    @Test
    fun applyDismissedTtsErrorMetadata_emptyList_isSafeNoOp() {
        val errorState = SlothSpeakService.PipelineState.Error(
            message = "TTS error",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Question",
            answerText = "Answer",
            responseId = "resp_1",
            conversationId = 1L,
            qaPairId = 2L,
            model = "gpt-5.5"
        )

        val patched = ConversationViewModel.applyDismissedTtsErrorMetadata(emptyList(), errorState)
        assertEquals(0, patched.size)
        assertNull(
            ConversationViewModel.applyDismissedTtsErrorMetadata(
                listOf(
                    ConversationViewModel.SessionItem(
                        questionText = "Q",
                        answerText = "A",
                        responseId = null,
                        audioFiles = null
                    )
                ),
                errorState.copy(qaPairId = null, responseId = "", model = null)
            ).single().qaPairId
        )
    }

    @Test
    fun sessionItemsAfterDismissError_readAloudError_keepsAnswerAndPlaceholdersIntact() {
        // The answer that was being read aloud, plus an unrelated placeholder-less item: a
        // read-aloud error must not re-link metadata nor drop anything (issue #23).
        val answered = ConversationViewModel.SessionItem(
            questionText = "Second question",
            answerText = "Second answer",
            responseId = null,
            audioFiles = null,
            isProcessing = false,
            model = null,
            qaPairId = null
        )
        val placeholder = ConversationViewModel.SessionItem(
            questionText = "Third question",
            answerText = null,
            responseId = null,
            audioFiles = null,
            isProcessing = false
        )
        val items = listOf(answered, placeholder)
        val readAloudError = SlothSpeakService.PipelineState.Error(
            message = "HTTP 500",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Second question",
            answerText = "Second answer",
            responseId = "resp_2",
            conversationId = 7L,
            qaPairId = 11L,
            model = "mock-llm",
            fromReadAloud = true
        )

        val result = ConversationViewModel.sessionItemsAfterDismissError(items, readAloudError)
        assertEquals(items, result)
        assertNull(result[0].qaPairId)
        assertNull(result[0].responseId)
        assertEquals(2, result.size)

        // Even a read-aloud error carrying a null answer (defensive) drops nothing.
        assertEquals(
            items,
            ConversationViewModel.sessionItemsAfterDismissError(
                items, readAloudError.copy(answerText = null)
            )
        )
    }

    @Test
    fun sessionItemsAfterDismissError_pipelineErrors_linkMetadataOrDropPlaceholder() {
        val prior = ConversationViewModel.SessionItem(
            questionText = "First question",
            answerText = "First answer",
            responseId = "resp_1",
            audioFiles = null,
            model = "gpt-5.5",
            qaPairId = 10L
        )
        val failedTtsItem = ConversationViewModel.SessionItem(
            questionText = "Second question",
            answerText = "Second answer",
            responseId = null,
            audioFiles = null,
            isProcessing = false
        )
        val pipelineTtsError = SlothSpeakService.PipelineState.Error(
            message = "TTS error",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Second question",
            answerText = "Second answer",
            responseId = "resp_2",
            conversationId = 7L,
            qaPairId = 11L,
            model = "claude-opus-4-8"
        )

        // Pipeline TTS failure after the LLM answered: item linked to its DB record.
        val linked = ConversationViewModel.sessionItemsAfterDismissError(
            listOf(prior, failedTtsItem), pipelineTtsError
        )
        assertEquals(2, linked.size)
        assertEquals(11L, linked[1].qaPairId)
        assertEquals("resp_2", linked[1].responseId)

        // Pipeline error before any answer: the placeholder question is dropped …
        val placeholder = ConversationViewModel.SessionItem(
            questionText = "Third question",
            answerText = null,
            responseId = null,
            audioFiles = null,
            isProcessing = false
        )
        val llmError = pipelineTtsError.copy(
            failedStep = SlothSpeakService.FailedStep.LLM,
            answerText = null,
            qaPairId = null,
            questionText = "Third question"
        )
        assertEquals(
            listOf(prior, failedTtsItem),
            ConversationViewModel.sessionItemsAfterDismissError(listOf(prior, failedTtsItem, placeholder), llmError)
        )

        // … while an LLM error with no answer but a fully answered list leaves it untouched.
        assertEquals(
            listOf(prior, failedTtsItem),
            ConversationViewModel.sessionItemsAfterDismissError(listOf(prior, failedTtsItem), llmError)
        )
        assertEquals(
            emptyList<ConversationViewModel.SessionItem>(),
            ConversationViewModel.sessionItemsAfterDismissError(emptyList(), llmError)
        )
    }

    @Test
    fun resolveTtsRetryTarget_routesReadAloudAndPipelineErrorsCorrectly() {
        val readAloudFlagged = SlothSpeakService.PipelineState.Error(
            message = "Custom TTS server error",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Q",
            answerText = "A",
            responseId = "resp_1",
            qaPairId = null,
            model = "gpt-5.5",
            fromReadAloud = true
        )
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.READ_ALOUD,
            SlothSpeakService.resolveTtsRetryTarget(readAloudFlagged, hasEarlyPipelinePair = false)
        )

        // A pipeline TTS failure routes to the progressive pipeline retry — even
        // without an early pair (post-T1 the answer is already on a saved row) —
        // so follow-up chaining and row reuse are preserved.
        val pipelineTtsError = readAloudFlagged.copy(fromReadAloud = false, qaPairId = 42L)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.PIPELINE,
            SlothSpeakService.resolveTtsRetryTarget(pipelineTtsError, hasEarlyPipelinePair = false)
        )

        val pipelineTtsErrorNoPair = readAloudFlagged.copy(fromReadAloud = false, qaPairId = null)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.PIPELINE,
            SlothSpeakService.resolveTtsRetryTarget(pipelineTtsErrorNoPair, hasEarlyPipelinePair = false)
        )

        val readAloudWithEarlyPair = readAloudFlagged.copy(fromReadAloud = true, qaPairId = 42L)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.READ_ALOUD,
            SlothSpeakService.resolveTtsRetryTarget(readAloudWithEarlyPair, hasEarlyPipelinePair = true)
        )

        val readAloudPlayback = readAloudFlagged.copy(failedStep = SlothSpeakService.FailedStep.PLAYBACK)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.READ_ALOUD,
            SlothSpeakService.resolveTtsRetryTarget(readAloudPlayback, hasEarlyPipelinePair = false)
        )

        val pipelinePlaybackError = pipelineTtsError.copy(failedStep = SlothSpeakService.FailedStep.PLAYBACK)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.PIPELINE,
            SlothSpeakService.resolveTtsRetryTarget(pipelinePlaybackError, hasEarlyPipelinePair = true)
        )

        // PLAYBACK without an early pair falls back to read-aloud (legacy behaviour).
        val playbackNoEarlyPair = pipelinePlaybackError.copy(qaPairId = null)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.READ_ALOUD,
            SlothSpeakService.resolveTtsRetryTarget(playbackNoEarlyPair, hasEarlyPipelinePair = false)
        )

        val llmError = pipelineTtsError.copy(failedStep = SlothSpeakService.FailedStep.LLM)
        assertEquals(
            SlothSpeakService.Companion.TtsRetryTarget.NONE,
            SlothSpeakService.resolveTtsRetryTarget(llmError, hasEarlyPipelinePair = true)
        )
    }

    @Test
    fun resolveDismissErrorAction_isolatesReadAloudErrorsFromEarlyPipelineCleanup() {
        val readAloudError = SlothSpeakService.PipelineState.Error(
            message = "Custom TTS server error",
            failedStep = SlothSpeakService.FailedStep.TTS,
            questionText = "Q",
            answerText = "A",
            fromReadAloud = true
        )
        val pipelineError = readAloudError.copy(fromReadAloud = false)

        assertEquals(
            SlothSpeakService.Companion.DismissErrorAction.NONE,
            SlothSpeakService.resolveDismissErrorAction(null, isPipelineActive = false)
        )
        assertEquals(
            SlothSpeakService.Companion.DismissErrorAction.DISMISS_READ_ALOUD_IDLE,
            SlothSpeakService.resolveDismissErrorAction(readAloudError, isPipelineActive = false)
        )
        assertEquals(
            SlothSpeakService.Companion.DismissErrorAction.DISMISS_READ_ALOUD_RESTORE_PIPELINE,
            SlothSpeakService.resolveDismissErrorAction(readAloudError, isPipelineActive = true)
        )
        assertEquals(
            SlothSpeakService.Companion.DismissErrorAction.CANCEL_RUNNING_PIPELINE,
            SlothSpeakService.resolveDismissErrorAction(pipelineError, isPipelineActive = true)
        )
        assertEquals(
            SlothSpeakService.Companion.DismissErrorAction.DISMISS_PIPELINE_ERROR,
            SlothSpeakService.resolveDismissErrorAction(pipelineError, isPipelineActive = false)
        )
    }

    @Test
    fun shouldIgnoreTerminalPipelineState_guardsPendingReplyBindAgainstStaleTerminalStates() {
        val complete = SlothSpeakService.PipelineState.Complete(
            questionText = "Q",
            answerText = "A",
            responseId = "resp_1",
            conversationId = 1L,
            audioFiles = emptyList(),
            model = "gpt-5.5",
            reasoningEffort = null,
            llmResponseSeconds = 2
        )
        val generating = SlothSpeakService.PipelineState.GeneratingAudio(
            questionText = "Q",
            answerText = "A",
            responseId = "resp_1",
            completedChunks = 0,
            totalChunks = 1,
            fromReadAloud = true
        )
        val error = SlothSpeakService.PipelineState.Error(
            message = "TTS error",
            failedStep = SlothSpeakService.FailedStep.TTS,
            fromReadAloud = true
        )

        // Complete + count > 0 ignored; Complete + count == 0 handled
        assertTrue(ConversationViewModel.shouldIgnoreTerminalPipelineState(complete, pendingReplyBindCount = 1))
        assertFalse(ConversationViewModel.shouldIgnoreTerminalPipelineState(complete, pendingReplyBindCount = 0))

        // Idle + count > 0 ignored; Idle + count == 0 handled
        assertTrue(
            ConversationViewModel.shouldIgnoreTerminalPipelineState(
                SlothSpeakService.PipelineState.Idle,
                pendingReplyBindCount = 1
            )
        )
        assertFalse(
            ConversationViewModel.shouldIgnoreTerminalPipelineState(
                SlothSpeakService.PipelineState.Idle,
                pendingReplyBindCount = 0
            )
        )

        // Non-terminal states are never ignored even while bind is in flight
        assertFalse(ConversationViewModel.shouldIgnoreTerminalPipelineState(generating, pendingReplyBindCount = 1))
        assertFalse(ConversationViewModel.shouldIgnoreTerminalPipelineState(error, pendingReplyBindCount = 1))
    }

    @Test
    fun needsObserverRestart_enforcesServiceBoundObserverActiveInvariant() {
        val activeJob = Job()
        val cancelledJob = Job().apply { cancel() }
        val dummyService = Any()

        try {
            assertTrue(
                ConversationViewModel.needsObserverRestart(
                    service = dummyService,
                    serviceBound = true,
                    stateObserverJob = null
                )
            )
            assertTrue(
                ConversationViewModel.needsObserverRestart(
                    service = dummyService,
                    serviceBound = true,
                    stateObserverJob = cancelledJob
                )
            )
            assertFalse(
                ConversationViewModel.needsObserverRestart(
                    service = dummyService,
                    serviceBound = true,
                    stateObserverJob = activeJob
                )
            )
            assertFalse(
                ConversationViewModel.needsObserverRestart(
                    service = null,
                    serviceBound = true,
                    stateObserverJob = null
                )
            )
            assertFalse(
                ConversationViewModel.needsObserverRestart(
                    service = dummyService,
                    serviceBound = false,
                    stateObserverJob = null
                )
            )
        } finally {
            activeJob.cancel()
        }
    }
}
