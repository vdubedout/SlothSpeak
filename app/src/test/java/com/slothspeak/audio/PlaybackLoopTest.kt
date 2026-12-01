package com.slothspeak.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Loop-logic tests for [PlaybackLoop] against a [PlaybackQueue] and a fake
 * [TrackPlayer] — no Android media APIs (real playback is verified on device).
 */
class PlaybackLoopTest {

    companion object {
        private const val TIMEOUT_MS = 10_000L

        /** Duration is stored as the file CONTENT — robust against temp-file naming. */
        private fun probeOf(file: File): Long = file.readText().toLongOrNull() ?: 0L

        private fun trackFile(duration: Long): File =
            File.createTempFile("track", ".mp3").apply { writeText(duration.toString()) }

        /**
         * Fake player: records plays. Tracks whose index is in [gates] park at
         * their deferred so the test controls completion order deterministically.
         */
        private class FakeTrackPlayer : TrackPlayer {
            data class PlayCall(val trackIndex: Int, val startPositionMs: Int)

            val calls = mutableListOf<PlayCall>()
            val gates = mutableMapOf<Int, CompletableDeferred<Unit>>()

            override suspend fun play(track: PlaybackQueue.Track, startPositionMs: Int): TrackPlayer.Result {
                calls += PlayCall(track.index, startPositionMs)
                gates[track.index]?.await()
                return TrackPlayer.Result.COMPLETED
            }
        }

        private fun filledQueue(durations: List<Long>): PlaybackQueue {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(durations.size)
            runBlocking {
                durations.forEachIndexed { index, d -> queue.submit(index, listOf(trackFile(d))) }
            }
            queue.close()
            return queue
        }

        /**
         * Polls until [condition] holds — bounded by the surrounding
         * `withTimeout`, which fails the test if it never does. Used wherever a
         * fixed sleep would make a cold test JVM flaky.
         */
        private suspend fun awaitUntil(condition: () -> Boolean) {
            while (!condition()) delay(10)
        }
    }

    private fun newState() = MutableStateFlow(AudioPlayer.PlaybackState())

    @Test
    fun playsTrackZeroAsSoonAsItArrives_thenFollows() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(3)
            val player = FakeTrackPlayer()
            val state = newState()
            val loop = PlaybackLoop(queue, player, state)

            val run = async { loop.run() }
            delay(20)
            assertTrue("loop must still be running", run.isActive)
            assertTrue("expected buffering while frontier not reached", state.value.isBuffering)

            trackFile(100).let { queue.submit(0, listOf(it)) }
            delay(20)
            assertTrue("track 0 should have started", player.calls.map { it.trackIndex }.contains(0))

            trackFile(200).let { queue.submit(1, listOf(it)) }
            trackFile(300).let { queue.submit(2, listOf(it)) }
            queue.close()

            val outcome = run.await()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, outcome)
            assertEquals(listOf(0, 1, 2), player.calls.map { it.trackIndex })
            assertFalse(state.value.isBuffering)
        }
    }

    @Test
    fun failedQueue_drainsReadyTracks_thenReturnsFailed() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(3)
            val player = FakeTrackPlayer()
            val loop = PlaybackLoop(queue, player, newState())

            val run = async { loop.run() }
            queue.submit(0, listOf(trackFile(100)))
            delay(20)
            queue.fail(RuntimeException("mid-stream death"))

            val outcome = run.await()
            assertTrue("expected Failed, got $outcome", outcome is AudioPlayer.PlaybackOutcome.Failed)
            assertEquals("ready tracks drained before the failure", listOf(0), player.calls.map { it.trackIndex })
        }
    }

    @Test
    fun stop_whileBuffering_returnsStopped() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(2)
            val player = FakeTrackPlayer()
            val state = newState()
            val loop = PlaybackLoop(queue, player, state)

            val run = async { loop.run() }
            delay(20)
            assertTrue(state.value.isBuffering)
            loop.requestStop()
            queue.abort()

            assertEquals(AudioPlayer.PlaybackOutcome.Stopped, run.await())
            assertTrue(player.calls.isEmpty())
            assertFalse(state.value.isBuffering)
        }
    }

    @Test
    fun rewind_intoPlayedTrack_replaysIt() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(2)
            val player = FakeTrackPlayer()
            val loop = PlaybackLoop(queue, player, newState())
            // Park track 1's playback so we can rewind while it "plays".
            player.gates[1] = CompletableDeferred()

            val run = async { loop.run() }
            trackFile(100).let { queue.submit(0, listOf(it)) }
            trackFile(100).let { queue.submit(1, listOf(it)) }
            queue.close()
            delay(30)
            assertEquals(listOf(0, 1), player.calls.map { it.trackIndex })

            loop.redirect(0, 0)
            player.gates[1]?.complete(Unit)

            val outcome = run.await()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, outcome)
            assertEquals(
                "track 0 replayed after track 1",
                listOf(0, 1, 0, 1),
                player.calls.map { it.trackIndex }
            )
        }
    }

    @Test
    fun restartDuringBuffering_startsAtZeroWhenTheTrackArrives() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(2)
            val player = FakeTrackPlayer()
            val loop = PlaybackLoop(queue, player, newState())

            val run = async { loop.run() }
            delay(10)
            loop.redirect(0, 0) // restart while still buffering on chunk 0
            queue.submit(0, listOf(trackFile(100)))
            queue.submit(1, listOf(trackFile(100)))
            queue.close()

            val outcome = run.await()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, outcome)
            assertEquals(0, player.calls.first().startPositionMs)
            assertEquals(listOf(0, 1), player.calls.map { it.trackIndex })
        }
    }

    @Test
    fun restartDuringBuffering_replaysChunkZeroBeforeTheNextChunkArrives() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(2)
            val player = FakeTrackPlayer()
            val state = newState()
            val loop = PlaybackLoop(queue, player, state)

            val run = async { loop.run() }
            queue.submit(0, listOf(trackFile(100)))
            awaitUntil { player.calls.map { it.trackIndex } == listOf(0) && state.value.isBuffering }
            assertEquals("chunk 0 played, now buffering on chunk 1", 1, loop.awaitingIndex)

            // ⏮ while buffering on chunk 1 — chunk 1 is deliberately NOT submitted.
            loop.redirect(0, 0)
            awaitUntil { player.calls.size >= 2 }
            assertEquals(
                "restart must replay chunk 0 immediately, before chunk 1 lands",
                listOf(0, 0),
                player.calls.map { it.trackIndex }
            )
            assertEquals(0, player.calls.last().startPositionMs)
            awaitUntil { state.value.isBuffering }
            assertTrue("loop keeps buffering on chunk 1 after the restart", run.isActive)
            assertEquals(1, loop.awaitingIndex)

            queue.submit(1, listOf(trackFile(100)))
            queue.close()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, run.await())
            assertEquals(listOf(0, 0, 1), player.calls.map { it.trackIndex })
            assertFalse(state.value.isBuffering)
        }
    }

    @Test
    fun seekBackwardDuringBuffering_replaysTheEarlierChunkBeforeTheNextChunkArrives() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(3)
            val player = FakeTrackPlayer()
            val state = newState()
            val loop = PlaybackLoop(queue, player, state)

            val run = async { loop.run() }
            queue.submit(0, listOf(trackFile(100)))
            queue.submit(1, listOf(trackFile(100)))
            awaitUntil { player.calls.map { it.trackIndex } == listOf(0, 1) && state.value.isBuffering }
            assertEquals(2, loop.awaitingIndex)

            // Seek back into chunk 1 while buffering on chunk 2 — chunk 2 is NOT submitted.
            loop.redirect(1, 50)
            awaitUntil { player.calls.size >= 3 }
            assertEquals(
                "backward seek must land immediately, before chunk 2 arrives",
                listOf(0, 1, 1),
                player.calls.map { it.trackIndex }
            )
            assertEquals(50, player.calls.last().startPositionMs)
            awaitUntil { state.value.isBuffering }
            assertTrue(run.isActive)
            assertEquals(2, loop.awaitingIndex)

            queue.submit(2, listOf(trackFile(100)))
            queue.close()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, run.await())
            assertEquals(listOf(0, 1, 1, 2), player.calls.map { it.trackIndex })
        }
    }

    @Test
    fun redirectDuringBuffering_toUnreadyChunk_keepsWaitingForIt() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(3)
            val player = FakeTrackPlayer()
            val loop = PlaybackLoop(queue, player, newState())

            val run = async { loop.run() }
            queue.submit(0, listOf(trackFile(100)))
            awaitUntil { player.calls.map { it.trackIndex } == listOf(0) && loop.awaitingIndex == 1 }

            // Beyond the frontier: the redirect is kept, and the wait moves to it.
            loop.redirect(2, 0)
            awaitUntil { loop.awaitingIndex == 2 }
            queue.submit(1, listOf(trackFile(100)))
            delay(50)
            assertEquals(
                "chunk 1 is skipped once the target moved to chunk 2",
                listOf(0),
                player.calls.map { it.trackIndex }
            )
            assertEquals("still buffering on chunk 2, not 1", 2, loop.awaitingIndex)
            assertTrue(run.isActive)

            queue.submit(2, listOf(trackFile(100)))
            queue.close()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, run.await())
            assertEquals(listOf(0, 2), player.calls.map { it.trackIndex })
        }
    }

    @Test
    fun resumePositionMs_startsMidQueue() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = filledQueue(listOf(100, 200))
            val player = FakeTrackPlayer()
            val loop = PlaybackLoop(queue, player, newState())

            val outcome = loop.run(startPositionMs = 150) // 50 ms into track 1

            assertEquals(AudioPlayer.PlaybackOutcome.Completed, outcome)
            assertEquals(1, player.calls.first().trackIndex)
            assertEquals(50, player.calls.first().startPositionMs)
        }
    }

    @Test
    fun seekClamp_frontierAndEnd() {
        // Open stream: beyond-the-end lands just before the frontier.
        assertEquals(500L, AudioPlayer.clampSeekTargetMs(1_000_000, 2000, isOpen = true))
        assertEquals(0L, AudioPlayer.clampSeekTargetMs(1_000_000, 1000, isOpen = true))
        // Closed stream: clamps to the end.
        assertEquals(2000L, AudioPlayer.clampSeekTargetMs(1_000_000, 2000, isOpen = false))
        // Inside the known audio: unchanged; negative clamps to 0.
        assertEquals(700L, AudioPlayer.clampSeekTargetMs(700, 2000, isOpen = true))
        assertEquals(0L, AudioPlayer.clampSeekTargetMs(-5, 2000, isOpen = true))
    }

    @Test
    fun observer_updatesReadyAndGeneratingState() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(4)
            val player = FakeTrackPlayer()
            val state = newState()
            val loop = PlaybackLoop(queue, player, state)

            val run = async(Dispatchers.Unconfined) { loop.run() }
            delay(10)
            queue.submit(0, listOf(trackFile(100)))
            delay(20)
            assertTrue("isGenerating while open", state.value.isGenerating)
            assertEquals(1, state.value.readyChunks)
            assertEquals(4, state.value.totalChunks)

            repeat(3) { index -> queue.submit(index + 1, listOf(trackFile(100))) }
            queue.close()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, run.await())
            assertEquals(4, state.value.readyChunks)
            assertFalse("isGenerating must end with the queue", state.value.isGenerating)
        }
    }

    @Test
    fun positionAndDuration_reportFrontierWhileBuffering() = runBlocking {
        withTimeout(TIMEOUT_MS) {
            val queue = PlaybackQueue(::probeOf)
            queue.plan(3)
            val player = FakeTrackPlayer()
            // Park track 0 so playback is active but not finished.
            player.gates[0] = CompletableDeferred()
            val loop = PlaybackLoop(queue, player, newState())

            val run = async { loop.run() }
            queue.submit(0, listOf(trackFile(300)))
            delay(30)
            assertEquals("track 0 playing", listOf(0), player.calls.map { it.trackIndex })

            // While the frontier sits at 300 ms, the loop's position bookkeeping
            // reflects the played track; duration grows with the queue.
            queue.submit(1, listOf(trackFile(200)))
            assertEquals(500L, queue.knownDurationMs())

            player.gates[0]?.complete(Unit)
            queue.submit(2, listOf(trackFile(100)))
            queue.close()
            assertEquals(AudioPlayer.PlaybackOutcome.Completed, run.await())
        }
    }
}
