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
}
