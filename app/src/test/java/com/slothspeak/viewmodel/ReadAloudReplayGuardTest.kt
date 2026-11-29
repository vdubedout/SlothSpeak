package com.slothspeak.viewmodel

import com.slothspeak.service.SlothSpeakService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that on-demand read-aloud and replay [SlothSpeakService.PipelineState.Playing]
 * states are always recognized as replay — even before `playbackJob` becomes active — so
 * [ConversationViewModel] never wipes the current multi-turn conversation down to a single
 * isolated card via `rebuildSessionFromPipelineState`.
 */
class ReadAloudReplayGuardTest {

    @Test
    fun playingFromReplayAudio_isRecognizedAsReplayBeforePlaybackJobStarts() {
        val state = SlothSpeakService.PipelineState.Playing(
            questionText = "Earlier question",
            answerText = "Earlier answer",
            responseId = "",
            conversationId = -1L,
            currentChunk = 1,
            totalChunks = 1,
            audioFiles = emptyList(),
            isReplay = true
        )
        assertTrue(
            ConversationViewModel.isReplayPlayback(
                state = state,
                serviceReplaySuperseding = false
            )
        )
    }

    @Test
    fun playingWithNegativeConversationId_isRecognizedAsReplay() {
        val state = SlothSpeakService.PipelineState.Playing(
            questionText = "Earlier question",
            answerText = "Earlier answer",
            responseId = "",
            conversationId = -1L,
            currentChunk = 1,
            totalChunks = 1,
            audioFiles = emptyList(),
            isReplay = false
        )
        assertTrue(
            ConversationViewModel.isReplayPlayback(
                state = state,
                serviceReplaySuperseding = false
            )
        )
    }

    @Test
    fun playingFromActivePipeline_isNotTreatedAsReplay() {
        val state = SlothSpeakService.PipelineState.Playing(
            questionText = "New question",
            answerText = "New answer",
            responseId = "resp_123",
            conversationId = 42L,
            currentChunk = 1,
            totalChunks = 2,
            audioFiles = emptyList(),
            isReplay = false
        )
        assertFalse(
            ConversationViewModel.isReplayPlayback(
                state = state,
                serviceReplaySuperseding = false
            )
        )
    }
}
