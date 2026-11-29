package com.slothspeak.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Thread-safe producer/consumer hand-off tests for [PlaybackQueue]. */
class PlaybackQueueTest {

    companion object {
        private const val TIMEOUT_MS = 10_000L
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** Duration is encoded in the file name (`d100` -> 100 ms); unique per name. */
    private fun file(name: String): File {
        val f = File(tempFolder.root, name)
        f.parentFile?.mkdirs()
        f.writeBytes(byteArrayOf(1))
        return f
    }

    private fun probe(): (File) -> Long = { file -> file.name.removePrefix("d").toLongOrNull() ?: 0L }

    @Test
    fun awaitTrack_suspendsUntilSubmit() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            val awaited = async { queue.awaitTrack(0) }
            queue.plan(1)
            // Not ready yet — the await must still be suspended.
            assertFalse(awaited.isCompleted)
            queue.submit(0, listOf(file("d100")))
            val result = awaited.await()
            assertTrue("expected Ready, got $result", result is PlaybackQueue.Awaited.Ready)
            assertEquals(100L, (result as PlaybackQueue.Awaited.Ready).track.durationMs)
        }
    }

    @Test
    fun awaitTrack_returnsEndAfterCloseWhenDrained() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(2)
            queue.submit(0, listOf(file("d50")))
            queue.close()

            assertTrue(queue.awaitTrack(0) is PlaybackQueue.Awaited.Ready)
            assertEquals(PlaybackQueue.Awaited.End, queue.awaitTrack(1))
        }
    }

    @Test
    fun awaitTrack_returnsFailedAfterFailWhenDrained() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(2)
            queue.submit(0, listOf(file("d50")))
            val failure = RuntimeException("synthesis died")
            queue.fail(failure)

            assertTrue(queue.awaitTrack(0) is PlaybackQueue.Awaited.Ready)
            val result = queue.awaitTrack(1)
            assertTrue("expected Failed, got $result", result is PlaybackQueue.Awaited.Failed)
            assertEquals(failure, (result as PlaybackQueue.Awaited.Failed).error)
        }
    }

    @Test
    fun fail_isIdempotent_firstFailureWins() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            val first = RuntimeException("first")
            val second = RuntimeException("second")
            queue.fail(first)
            queue.fail(second)

            val result = queue.awaitTrack(0)
            assertTrue(result is PlaybackQueue.Awaited.Failed)
            assertEquals(first, (result as PlaybackQueue.Awaited.Failed).error)
        }
    }

    @Test
    fun close_isIdempotent_andBeatsFail() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.close()
            queue.fail(RuntimeException("late failure"))
            assertEquals(PlaybackQueue.Awaited.End, queue.awaitTrack(0))
            assertTrue(queue.snapshot.value.status == PlaybackQueue.Status.CLOSED)
        }
    }

    @Test
    fun submit_afterClose_isNoOp() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(1)
            queue.close()
            queue.submit(0, listOf(file("d10")))
            assertTrue(queue.files.isEmpty())
            assertEquals(PlaybackQueue.Awaited.End, queue.awaitTrack(0))
        }
    }

    @Test
    fun abort_wakesAwaitWithEnd_andKeepsStatus() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(1)
            val awaited = async { queue.awaitTrack(0) }
            queue.abort()
            assertEquals(PlaybackQueue.Awaited.End, awaited.await())
            assertTrue("abort must not close the queue", queue.isOpen)
        }
    }

    @Test
    fun locateAndDurations_withFakeProbe() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(3)
            queue.submit(0, listOf(file("d200")))
            queue.submit(1, listOf(file("d300")))
            queue.submit(2, listOf(file("d100")))

            assertEquals(600L, queue.knownDurationMs())
            assertEquals(0L, queue.trackStartMs(0))
            assertEquals(200L, queue.trackStartMs(1))
            assertEquals(500L, queue.trackStartMs(2))
            assertEquals(600L, queue.trackStartMs(3)) // beyond the ready list

            assertEquals(0 to 50L, queue.locate(50))
            assertEquals(1 to 50L, queue.locate(250))
            // Beyond the known audio clamps to the last track's end.
            assertEquals(2 to 100L, queue.locate(10_000))
            // Empty queue locates to zero.
            assertEquals(0 to 0L, PlaybackQueue(probe()).locate(100))
        }
    }

    @Test
    fun tokenLimitSplit_chunkProducesMultipleTracks() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(1)
            queue.submit(0, listOf(file("d100"), file("d150")))
            assertEquals(2, queue.files.size)
            assertEquals(250L, queue.knownDurationMs())
            assertEquals(1, queue.readyChunks)
            assertEquals(0, queue.trackAt(0)?.chunkIndex)
            assertEquals(0, queue.trackAt(1)?.chunkIndex)
            assertEquals(100L, queue.trackStartMs(1))
        }
    }

    @Test
    fun planAndReadyChunks_exposedThroughSnapshot() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(7)
            assertEquals(7, queue.snapshot.value.plannedChunks)
            assertEquals(0, queue.readyChunks)
            queue.submit(0, listOf(file("d10")))
            queue.submit(1, listOf(file("d10")))
            assertEquals(2, queue.readyChunks)
            assertTrue(queue.isOpen)
            queue.close()
            assertFalse(queue.isOpen)
            assertEquals(2, queue.files.size)
        }
    }

    @Test
    fun submit_isSafeFromConcurrentProducers() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(probe())
            queue.plan(6)
            val counter = AtomicInteger(0)
            val jobs = (0 until 6).map { chunk ->
                launch {
                    queue.submit(chunk, listOf(file("d10")))
                    counter.incrementAndGet()
                }
            }
            jobs.forEach { it.join() }
            assertEquals(6, queue.files.size)
            assertEquals(6, queue.readyChunks)
            assertEquals(60L, queue.knownDurationMs())
        }
    }
}
