package com.slothspeak.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pure policy tests for the progressive turn flow: the playback-consumer
 * attachment truth table and the stale TTS session sweep.
 */
class ProgressiveTurnPolicyTest {

    // --- shouldAttachConsumer truth table ---

    private fun attach(
        readAloud: Boolean = false,
        superseded: Boolean = false,
        playbackActive: Boolean = false,
        consumerActive: Boolean = false
    ): Boolean = SlothSpeakService.shouldAttachConsumer(
        readAloud = readAloud,
        superseded = superseded,
        playbackActive = playbackActive,
        consumerActive = consumerActive
    )

    @Test
    fun shouldAttachConsumer_pipelineRunWithFreePlayer_attaches() {
        assertTrue(attach())
    }

    @Test
    fun shouldAttachConsumer_readAloudRun_neverAttaches() {
        assertTrue(!attach(readAloud = true))
        assertTrue(!attach(readAloud = true, playbackActive = true))
    }

    @Test
    fun shouldAttachConsumer_supersededOrBusyPlayer_doesNotAttach() {
        assertTrue(!attach(superseded = true))
        assertTrue(!attach(playbackActive = true))
        assertTrue(!attach(superseded = true, playbackActive = true))
    }

    @Test
    fun shouldAttachConsumer_alreadyAttached_doesNotReattach() {
        assertTrue(!attach(consumerActive = true))
        assertTrue(!attach(consumerActive = true, superseded = true))
    }

    // --- TtsSessionSweeper ---

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sessionDir(timestamp: Long, vararg files: String): File {
        val dir = File(tempFolder.root, "audio/$timestamp")
        dir.mkdirs()
        files.forEach { File(dir, it).writeBytes(byteArrayOf(1)) }
        return dir
    }

    @Test
    fun sweeper_deletesStaleUnreferencedDirs() {
        val stale = sessionDir(1_000L, "chunk_000.mp3", "chunk_001.mp3")
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = emptyList(),
            nowMs = now
        )

        assertEquals(1, removed)
        assertTrue(!stale.exists())
    }

    @Test
    fun sweeper_keepsReferencedDirs() {
        val dir = sessionDir(1_000L, "chunk_000.mp3")
        val referenced = listOf(dir.resolve("chunk_000.mp3").absolutePath)
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = referenced,
            nowMs = now
        )

        assertEquals(0, removed)
        assertTrue(dir.exists())
    }

    @Test
    fun sweeper_keepsFreshDirs_evenWhenUnreferenced() {
        val fresh = sessionDir(1_000L + 110_000L, "chunk_000.mp3")
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = emptyList(),
            nowMs = now
        )

        assertEquals(0, removed)
        assertTrue(fresh.exists())
    }

    @Test
    fun sweeper_handlesTimestampSuffixNames_andSkipsUnrelated() {
        val stale = sessionDir(1_000L, "chunk_000.mp3")
        val staleSuffixed = sessionDir(2_000L, "chunk_000_0.mp3")
        File(tempFolder.root, "audio/not-a-session").mkdirs()
        File(tempFolder.root, "audio").resolve("loose.txt").writeText("keep me")
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = emptyList(),
            nowMs = now
        )

        assertEquals(2, removed)
        assertTrue(!stale.exists())
        assertTrue(!staleSuffixed.exists())
        assertTrue(File(tempFolder.root, "audio/not-a-session").exists())
        assertTrue(File(tempFolder.root, "audio/loose.txt").exists())
    }

    @Test
    fun sweeper_noAudioRoot_isNoOp() {
        assertEquals(0, TtsSessionSweeper.staleDirs(File(tempFolder.root, "missing"), emptyList(), 0L))
    }

    @Test
    fun sweeper_commaJoinedMultiChunkPaths_keepCommittedDir() {
        // C1 regression: audioFilePaths stores COMMA-JOINED paths
        // ("/a/chunk_000.mp3,/a/chunk_001.mp3") — the sweeper must split them
        // before matching, or committed multi-chunk sessions get deleted.
        val committed = sessionDir(1_000L, "chunk_000.mp3", "chunk_001.mp3")
        val orphan = sessionDir(2_000L, "chunk_000.mp3")
        val joined = committed.listFiles()!!
            .joinToString(",") { it.absolutePath }
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = listOf(joined),
            nowMs = now
        )

        assertEquals("only the unreferenced dir may be deleted", 1, removed)
        assertTrue("committed multi-chunk dir must be kept", committed.exists())
        assertTrue("unreferenced stale dir must be deleted", !orphan.exists())
    }

    @Test
    fun sweeper_whitespaceAndEmptyEntriesInJoinedPaths_tolerated() {
        val committed = sessionDir(1_000L, "chunk_000.mp3")
        val now = 1_000L + 120_000L

        val removed = TtsSessionSweeper.staleDirs(
            audioRoot = File(tempFolder.root, "audio"),
            referencedPaths = listOf(" ${committed.resolve("chunk_000.mp3").absolutePath} , ", ""),
            nowMs = now
        )

        assertEquals(0, removed)
        assertTrue(committed.exists())
    }

    // --- replay tail decision (M1) ---

    private fun tail(
        hasPendingResult: Boolean = false,
        hasPendingError: Boolean = false,
        pendingRunExists: Boolean = false,
        pendingRunReadAloud: Boolean = false,
        pendingRunFailed: Boolean = false,
        pendingRunQueueOpen: Boolean = false,
        pendingRunConsumerActive: Boolean = false
    ) = SlothSpeakService.resolveReplayTailAction(
        hasPendingResult = hasPendingResult,
        hasPendingError = hasPendingError,
        pendingRunExists = pendingRunExists,
        pendingRunReadAloud = pendingRunReadAloud,
        pendingRunFailed = pendingRunFailed,
        pendingRunQueueOpen = pendingRunQueueOpen,
        pendingRunConsumerActive = pendingRunConsumerActive
    )

    @Test
    fun replayTail_pendingResultAndError_winOverReattach() {
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.PLAY_PENDING_RESULT,
            tail(hasPendingResult = true, hasPendingError = true, pendingRunExists = true, pendingRunQueueOpen = true)
        )
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.SURFACE_PENDING_ERROR,
            tail(hasPendingError = true, pendingRunExists = true, pendingRunQueueOpen = true)
        )
    }

    @Test
    fun replayTail_pipelineRunStillSynthesizing_isReattached() {
        // M1 regression: the un-supersede must key on activeTtsRun (a pipeline
        // run synthesizing behind the replay), never on the replay's own run.
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.REATTACH_PIPELINE_RUN,
            tail(
                pendingRunExists = true,
                pendingRunReadAloud = false,
                pendingRunFailed = false,
                pendingRunQueueOpen = true,
                pendingRunConsumerActive = false
            )
        )
    }

    @Test
    fun replayTail_reattachSkippedForReadAloudFailedOrClosedRuns() {
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.GO_IDLE,
            tail(pendingRunExists = true, pendingRunReadAloud = true, pendingRunQueueOpen = true)
        )
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.GO_IDLE,
            tail(pendingRunExists = true, pendingRunFailed = true, pendingRunQueueOpen = true)
        )
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.GO_IDLE,
            tail(pendingRunExists = true, pendingRunQueueOpen = false)
        )
        assertEquals(
            SlothSpeakService.Companion.ReplayTailAction.GO_IDLE,
            tail(pendingRunExists = true, pendingRunQueueOpen = true, pendingRunConsumerActive = true)
        )
        assertEquals(SlothSpeakService.Companion.ReplayTailAction.GO_IDLE, tail())
    }

    // --- session dir deletion decision (M2) ---

    @Test
    fun producerDeletion_onlyWhenIncompleteAndNoConsumer() {
        // Completed runs (even when the DB commit failed / qaPairId was null)
        // must never be deleted by the producer.
        assertTrue(
            SlothSpeakService.shouldProducerDeleteSessionDir(completed = false, consumerActive = false)
        )
        assertTrue(
            !SlothSpeakService.shouldProducerDeleteSessionDir(completed = true, consumerActive = false)
        )
        // A consumer draining ready chunks after a mid-stream failure must keep
        // its files until it finishes.
        assertTrue(
            !SlothSpeakService.shouldProducerDeleteSessionDir(completed = false, consumerActive = true)
        )
    }

    @Test
    fun consumerDeletion_onlyWhenProducerDoneAndNothingUsable() {
        assertTrue(
            SlothSpeakService.shouldConsumerDeleteSessionDir(
                producerDone = true, completed = false, committed = false
            )
        )
        // Producer still synthesizing (detached consumer): keep the dir for the
        // remaining chunks.
        assertTrue(
            !SlothSpeakService.shouldConsumerDeleteSessionDir(
                producerDone = false, completed = false, committed = false
            )
        )
        // Completed audio stays (committed rows reference it; uncommitted rows
        // are reclaimed by TtsSessionSweeper).
        assertTrue(
            !SlothSpeakService.shouldConsumerDeleteSessionDir(
                producerDone = true, completed = true, committed = false
            )
        )
        assertTrue(
            !SlothSpeakService.shouldConsumerDeleteSessionDir(
                producerDone = true, completed = true, committed = true
            )
        )
    }
}
