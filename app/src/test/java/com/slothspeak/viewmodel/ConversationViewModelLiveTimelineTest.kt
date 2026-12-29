package com.slothspeak.viewmodel

import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.harness.MediaAttachment
import com.slothspeak.harness.MediaKind
import com.slothspeak.harness.SourceItem
import com.slothspeak.harness.SteerStatus
import com.slothspeak.harness.ToolBlockKind
import com.slothspeak.harness.ToolBlockStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.service.LiveTurnSnapshot
import com.slothspeak.service.SlothSpeakService.FailedStep
import com.slothspeak.service.SlothSpeakService.PipelineState
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolTraceEntry
import com.slothspeak.viewmodel.ConversationViewModel.Companion.SteerOrStartTarget
import com.slothspeak.viewmodel.ConversationViewModel.SessionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ConversationViewModel]'s Issue #35 live timeline integration helpers:
 * - [LiveTurnSnapshot] binding onto matching or missing [SessionItem]s
 * - Legacy [QAPair] -> [SessionItem] timeline hydration & persisted [TurnTimeline] restoration
 * - [isLlmTurnActive] and steering dispatch ([resolveTurnSubmissionTarget])
 * - [shouldApplySnapshotToCurrentView] background-conversation guard
 */
class ConversationViewModelLiveTimelineTest {

    @Test
    fun applyLiveSnapshot_bindsByQaPairIdAndUpdatesExistingTimeline() {
        val prior = SessionItem(
            questionText = "First question",
            answerText = "First answer",
            responseId = "resp_1",
            audioFiles = null,
            isProcessing = false,
            qaPairId = 10L
        )
        val active = SessionItem(
            questionText = "Second question",
            answerText = null,
            responseId = null,
            audioFiles = null,
            isProcessing = true,
            qaPairId = 11L
        )
        val snapshot = LiveTurnSnapshot(
            conversationId = 5L,
            qaPairId = 11L,
            questionText = "Second question",
            timeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.Thinking(
                        id = "th-1",
                        text = "Analyzing request...",
                        durationMs = 1_200L,
                        isStreaming = true
                    )
                )
            ),
            isActive = true,
            startedAtMs = 1_700_000_000_000L,
            model = "glm-5.3",
            reasoningEffort = "high"
        )

        val updated = ConversationViewModel.applyLiveSnapshotToSessionItems(
            items = listOf(prior, active),
            snapshot = snapshot
        )

        assertEquals(2, updated.size)
        assertEquals(prior, updated[0])
        assertEquals(11L, updated[1].qaPairId)
        assertEquals("glm-5.3", updated[1].model)
        assertEquals("high", updated[1].reasoningEffort)
        assertTrue(updated[1].isProcessing)
        assertEquals(1, updated[1].timeline?.blocks?.size)
        assertEquals("th-1", updated[1].timeline?.blocks?.first()?.id)
    }

    @Test
    fun applyLiveSnapshot_fallsBackToProcessingItemWhenQaPairIdInitiallyNull() {
        val placeholder = SessionItem(
            questionText = "Explain coroutines",
            answerText = null,
            responseId = null,
            audioFiles = null,
            isProcessing = true,
            qaPairId = null
        )
        val snapshot = LiveTurnSnapshot(
            conversationId = 7L,
            qaPairId = 42L,
            questionText = "Explain coroutines",
            timeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.Text(id = "txt-1", markdown = "Coroutines are lightweight", isStreaming = true)
                )
            ),
            isActive = true,
            startedAtMs = 1_700_000_123_000L,
            model = "deepseek-v4-flash",
            reasoningEffort = null
        )

        val updated = ConversationViewModel.applyLiveSnapshotToSessionItems(listOf(placeholder), snapshot)

        assertEquals(1, updated.size)
        assertEquals(42L, updated[0].qaPairId)
        assertEquals("deepseek-v4-flash", updated[0].model)
        assertEquals("Coroutines are lightweight", (updated[0].timeline?.blocks?.single() as TurnBlock.Text).markdown)
    }

    @Test
    fun applyLiveSnapshot_insertsLiveItemWhenMissingAfterActivityRecreation() {
        val snapshot = LiveTurnSnapshot(
            conversationId = 9L,
            qaPairId = 55L,
            questionText = "Reconnected question",
            timeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.ToolCall(
                        id = "tc-1",
                        callId = "call-1",
                        toolName = "brave_web_search",
                        kind = ToolBlockKind.WEB_SEARCH,
                        displayTitle = "Brave Web Search",
                        argumentsJson = """{"query":"reconnected"}""",
                        status = ToolBlockStatus.RUNNING
                    )
                ),
                wasStopped = false
            ),
            isActive = true,
            startedAtMs = 1_700_000_500_000L,
            model = "glm-5.3",
            reasoningEffort = "medium"
        )

        val result = ConversationViewModel.applyLiveSnapshotToSessionItems(emptyList(), snapshot)

        assertEquals(1, result.size)
        val inserted = result.single()
        assertEquals("Reconnected question", inserted.questionText)
        assertEquals(55L, inserted.qaPairId)
        assertTrue(inserted.isProcessing)
        assertEquals("glm-5.3", inserted.model)
        assertEquals("medium", inserted.reasoningEffort)
        assertEquals(1_700_000_500_000L, inserted.timestamp)
        assertEquals(1, inserted.timeline?.blocks?.size)
    }

    @Test
    fun shouldApplySnapshotToCurrentView_respectsViewingAndConversationId() {
        val snapshot = LiveTurnSnapshot(
            conversationId = 12L,
            qaPairId = 3L,
            questionText = "Q",
            timeline = TurnTimeline(),
            isActive = true,
            startedAtMs = 1L
        )

        assertTrue(
            ConversationViewModel.shouldApplySnapshotToCurrentView(
                isViewingActivePipeline = true,
                currentConversationId = null,
                snapshot = snapshot
            )
        )
        assertTrue(
            ConversationViewModel.shouldApplySnapshotToCurrentView(
                isViewingActivePipeline = false,
                currentConversationId = 12L,
                snapshot = snapshot
            )
        )
        assertFalse(
            ConversationViewModel.shouldApplySnapshotToCurrentView(
                isViewingActivePipeline = false,
                currentConversationId = 99L,
                snapshot = snapshot
            )
        )
        assertFalse(
            ConversationViewModel.shouldApplySnapshotToCurrentView(
                isViewingActivePipeline = false,
                currentConversationId = null,
                snapshot = snapshot
            )
        )
    }

    @Test
    fun qaPairToSessionItem_hydratesLegacyRowsIntoChronologicalTimeline() {
        val traceJson = ToolTraceEntry.toJson(
            listOf(
                ToolTraceEntry(
                    name = "brave_web_search",
                    argumentsJson = """{"query":"kotlin"}""",
                    resultPreview = "1. Kotlin Lang\n   URL: https://kotlinlang.org",
                    isError = false,
                    durationMs = 240L
                )
            )
        )
        val legacyPair = QAPair(
            id = 101L,
            conversationId = 3L,
            questionText = "What is Kotlin?",
            answerText = "Kotlin is a modern language.",
            audioFilePaths = null,
            responseId = "resp_legacy",
            model = "gpt-5.5",
            reasoningEffort = "high",
            llmResponseSeconds = 6,
            reasoningText = "Let's explain Kotlin succinctly.",
            toolCallsJson = traceJson,
            createdAt = 1_700_000_000_000L,
            timelineJson = null
        )

        val item = ConversationViewModel.qaPairToSessionItem(legacyPair)

        assertNotNull(item.timeline)
        assertFalse(item.wasStopped)
        val blocks = item.timeline!!.blocks
        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is TurnBlock.Thinking)
        assertEquals("Let's explain Kotlin succinctly.", (blocks[0] as TurnBlock.Thinking).text)
        assertTrue(blocks[1] is TurnBlock.ToolCall)
        assertEquals("brave_web_search", (blocks[1] as TurnBlock.ToolCall).toolName)
        assertTrue(blocks[2] is TurnBlock.Text)
        assertEquals("Kotlin is a modern language.", (blocks[2] as TurnBlock.Text).markdown)
    }

    @Test
    fun qaPairToSessionItem_restoresPersistedTimelineJsonAndWasStopped() {
        val persistedTimeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(id = "th-1", text = "Reasoning", durationMs = 500L),
                TurnBlock.Steer(id = "st-1", text = "Be concise", timestampMs = 100L, status = SteerStatus.APPLIED),
                TurnBlock.Text(id = "tx-1", markdown = "Partial response")
            ),
            sources = listOf(
                SourceItem(title = "Example", url = "https://example.com", domain = "example.com")
            ),
            media = listOf(
                MediaAttachment(id = "m-1", kind = MediaKind.LOCAL_FILE_IMAGE, uri = "media/3/img.png")
            ),
            wasStopped = true
        )
        val pair = QAPair(
            id = 202L,
            conversationId = 3L,
            questionText = "Long analysis",
            answerText = "Partial response",
            audioFilePaths = null,
            responseId = "resp_stopped",
            model = "glm-5.3",
            reasoningEffort = "high",
            llmResponseSeconds = 3,
            createdAt = 1_700_000_111_000L,
            timelineJson = TurnTimeline.toJson(persistedTimeline)
        )

        val item = ConversationViewModel.qaPairToSessionItem(pair)

        assertTrue(item.wasStopped)
        assertEquals(3, item.timeline?.blocks?.size)
        assertTrue(item.timeline?.blocks?.get(1) is TurnBlock.Steer)
        assertEquals(1, item.timeline?.sources?.size)
        assertEquals(1, item.timeline?.media?.size)
    }

    @Test
    fun isLlmTurnActive_andSteeringDispatch_coverAllStates() {
        val thinking = PipelineState.Thinking("Q")
        val usingTool = PipelineState.UsingTool("Q", "brave_web_search", "Searching")
        val awaiting = PipelineState.AwaitingToolConfirmation(
            "Q",
            ToolConfirmationRequest(toolName = "http_request", method = "POST", url = "https://a.test", host = "a.test")
        )
        val playing = PipelineState.Playing("Q", "A", "r1", 1L, 1, 1, emptyList())
        val error = PipelineState.Error("boom", FailedStep.LLM)
        val activeSnapshot = LiveTurnSnapshot(1L, 2L, "Q", TurnTimeline(), isActive = true, startedAtMs = 1L)

        // Active when viewing active pipeline and LLM turn is running
        assertTrue(ConversationViewModel.isLlmTurnActive(thinking, null, isViewingActivePipeline = true))
        assertTrue(ConversationViewModel.isLlmTurnActive(usingTool, null, isViewingActivePipeline = true))
        assertTrue(ConversationViewModel.isLlmTurnActive(awaiting, null, isViewingActivePipeline = true))
        assertTrue(ConversationViewModel.isLlmTurnActive(PipelineState.Idle, activeSnapshot, isViewingActivePipeline = true))
        assertTrue(ConversationViewModel.isLlmTurnActive(PipelineState.Idle, null, isViewingActivePipeline = true, serviceLlmTurnActive = true))

        // Inactive when not viewing active pipeline or outside LLM phase
        assertFalse(ConversationViewModel.isLlmTurnActive(thinking, activeSnapshot, isViewingActivePipeline = false, serviceLlmTurnActive = true))
        assertFalse(ConversationViewModel.isLlmTurnActive(playing, null, isViewingActivePipeline = true))
        assertFalse(ConversationViewModel.isLlmTurnActive(error, null, isViewingActivePipeline = true))
        assertFalse(ConversationViewModel.isLlmTurnActive(PipelineState.Idle, null, isViewingActivePipeline = true))

        // Dispatch routing: steer vs ignore vs start new
        assertEquals(
            SteerOrStartTarget.STEER_ACTIVE_TURN,
            ConversationViewModel.resolveTurnSubmissionTarget(
                isViewingActivePipeline = true,
                isLlmTurnActive = true,
                isPipelineRunning = true
            )
        )
        assertEquals(
            SteerOrStartTarget.IGNORE_BUSY,
            ConversationViewModel.resolveTurnSubmissionTarget(
                isViewingActivePipeline = false,
                isLlmTurnActive = false,
                isPipelineRunning = true
            )
        )
        assertEquals(
            SteerOrStartTarget.IGNORE_BUSY,
            ConversationViewModel.resolveTurnSubmissionTarget(
                isViewingActivePipeline = true,
                isLlmTurnActive = false,
                isPipelineRunning = true
            )
        )
        assertEquals(
            SteerOrStartTarget.START_NEW_TURN,
            ConversationViewModel.resolveTurnSubmissionTarget(
                isViewingActivePipeline = false,
                isLlmTurnActive = false,
                isPipelineRunning = false
            )
        )
    }
}
