package com.slothspeak.audio

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The body of progressive playback: consumes a [PlaybackQueue] track by track
 * through a [TrackPlayer], buffering cleanly while the producer is still
 * synthesizing, honouring seeks/restarts that arrive mid-run, and reporting
 * `Playing x / y+` state via the shared [state] flow.
 *
 * No Android media APIs here — the player is injected, so the loop is fully
 * unit-testable on the JVM.
 *
 * Single consumer per instance. Thread-safe operations from other threads:
 * [redirect] and [requestStop].
 */
internal class PlaybackLoop(
    private val queue: PlaybackQueue,
    private val trackPlayer: TrackPlayer,
    private val state: MutableStateFlow<AudioPlayer.PlaybackState>
) {

    /** Outcome of a wait for a track, see [awaitReady]. */
    private enum class Wait { READY, REDIRECTED, ENDED }

    /**
     * (trackIndex, offsetMs) the consumer should jump to; null when idle. A
     * [MutableStateFlow] so a buffering wait wakes the instant a seek/restart
     * lands: the value itself is the signal, so no wake-up can go stale.
     */
    private val pendingRedirect = MutableStateFlow<Pair<Int, Int>?>(null)
    @Volatile
    private var stopRequested = false

    /** Index of the track currently handed to the player; -1 while idle. */
    @Volatile
    var playingIndex: Int = -1
        private set

    /** Index the loop is waiting for (the buffering frontier); -1 when playing. */
    @Volatile
    var awaitingIndex: Int = -1
        private set

    /** Requests the loop to finish with [AudioPlayer.PlaybackOutcome.Stopped]. */
    fun requestStop() {
        stopRequested = true
    }

    /** Jump to [trackIndex] at [offsetMs] as soon as that track is ready. */
    fun redirect(trackIndex: Int, offsetMs: Int) {
        pendingRedirect.value = trackIndex to offsetMs
    }

    fun takePendingRedirect(): Pair<Int, Int>? = consumePendingRedirect()

    /** Atomically takes (and clears) the pending redirect, if any. */
    private fun consumePendingRedirect(): Pair<Int, Int>? {
        while (true) {
            val pending = pendingRedirect.value ?: return null
            if (pendingRedirect.compareAndSet(pending, null)) return pending
        }
    }

    /**
     * Plays the queue from [startPositionMs] (global timeline) to the end.
     * Returns when the queue is drained, the playback fails, or the consumer
     * stops/cancels.
     */
    suspend fun run(startPositionMs: Long = 0): AudioPlayer.PlaybackOutcome {
        val startMs = System.currentTimeMillis()
        if (startPositionMs > 0) {
            val (trackIndex, offset) = queue.locate(startPositionMs)
            redirect(trackIndex, offset.toInt())
        }

        return coroutineScope {
            // Keeps isGenerating / readyChunks / totalChunks fresh while tracks
            // are still arriving.
            val observer = launch(Dispatchers.Unconfined) {
                queue.snapshot.collect { s ->
                    state.value = state.value.copy(
                        isGenerating = s.status == PlaybackQueue.Status.OPEN && !s.aborted,
                        readyChunks = s.tracks.map { it.chunkIndex }.distinct().size,
                        totalChunks = s.plannedChunks
                    )
                }
            }

            try {
                playTracks(startMs)
            } finally {
                observer.cancel()
                awaitingIndex = -1
                playingIndex = -1
                state.value = state.value.copy(isBuffering = false, isGenerating = false)
            }
        }
    }

    /** The track loop proper. Returns only via one of the outcomes. */
    private suspend fun playTracks(startMs: Long): AudioPlayer.PlaybackOutcome {
        var next = 0
        playTracksLoop@ while (true) {
            if (stopRequested) return AudioPlayer.PlaybackOutcome.Stopped

            // A pending redirect (seek/restart/resume) replaces the linear next
            // target; while buffering it is honoured as soon as its track lands.
            val pending = consumePendingRedirect()
            val targetIndex = pending?.first ?: next
            var targetOffset = pending?.second ?: 0

            when (awaitReady(targetIndex, startMs)) {
                Wait.READY -> Unit
                // A seek/restart landed while buffering: re-target at once so a
                // backward jump plays audio that is already ready instead of
                // waiting for the stalled frontier chunk.
                Wait.REDIRECTED -> continue@playTracksLoop
                Wait.ENDED -> {
                    // The queue reached a terminal state without track `target`.
                    val snapshot = queue.snapshot.value
                    if (snapshot.status == PlaybackQueue.Status.FAILED && !stopRequested) {
                        return AudioPlayer.PlaybackOutcome.Failed(
                            snapshot.failure ?: IllegalStateException("TTS queue failed")
                        )
                    }
                    if (stopRequested) {
                        return AudioPlayer.PlaybackOutcome.Stopped
                    }
                    if (snapshot.status == PlaybackQueue.Status.CLOSED) {
                        Log.i(TAG, "playback complete (+${System.currentTimeMillis() - startMs}ms)")
                        return AudioPlayer.PlaybackOutcome.Completed
                    }
                    // Aborted without an explicit stop request (superseded run).
                    return AudioPlayer.PlaybackOutcome.Stopped
                }
            }

            // A redirect that arrived while buffering wins now: same track means a
            // fresh offset, a different track is handed back and retried at the top.
            consumePendingRedirect()?.let { late ->
                if (late.first == targetIndex) {
                    targetOffset = late.second
                } else {
                    pendingRedirect.value = late
                    continue@playTracksLoop
                }
            }

            val track = queue.trackAt(targetIndex)
                ?: return AudioPlayer.PlaybackOutcome.Stopped // aborted while waiting
            when (playTrack(track, targetOffset, startMs)) {
                TrackPlayer.Result.COMPLETED -> next = track.index + 1
                TrackPlayer.Result.REDIRECT -> Unit // new redirect picked up at loop top
                TrackPlayer.Result.STOPPED -> return AudioPlayer.PlaybackOutcome.Stopped
            }
        }
    }

    /**
     * Waits for track [index]; manages the buffering state. [Wait.ENDED] when
     * the queue ended, failed or was aborted (see snapshot for which), and
     * [Wait.REDIRECTED] when a seek/restart lands first: a backward jump targets
     * audio that is already ready, so it must not sit behind the frontier chunk.
     */
    private suspend fun awaitReady(index: Int, startMs: Long): Wait {
        if (queue.hasTrack(index)) {
            awaitingIndex = -1
            return Wait.READY
        }
        if (!queue.isOpen) {
            // Terminal and nothing more is coming.
            return Wait.ENDED
        }
        awaitingIndex = index
        state.value = state.value.copy(isBuffering = true)
        Log.i(TAG, "buffering started chunk=${index + 1} (+${System.currentTimeMillis() - startMs}ms)")
        // First of: the track lands, the queue ends, or a redirect is pending.
        // The ready/terminal half of the predicate is [PlaybackQueue.awaitTrack]'s.
        val (snapshot, redirect) = combine(queue.snapshot, pendingRedirect) { s, r -> s to r }
            .first { (s, r) ->
                r != null || s.tracks.size > index || s.status != PlaybackQueue.Status.OPEN || s.aborted
            }
        state.value = state.value.copy(isBuffering = false)
        awaitingIndex = -1
        return when {
            redirect != null -> {
                Log.i(TAG, "redirect while buffering chunk=${index + 1} (+${System.currentTimeMillis() - startMs}ms)")
                Wait.REDIRECTED
            }
            index < snapshot.tracks.size -> {
                Log.i(TAG, "buffering ended (+${System.currentTimeMillis() - startMs}ms)")
                Wait.READY
            }
            else -> Wait.ENDED
        }
    }

    /** Hands [track] to the player on the main context and records bookkeeping. */
    private suspend fun playTrack(track: PlaybackQueue.Track, offsetMs: Int, startMs: Long): TrackPlayer.Result {
        playingIndex = track.index
        Log.i(
            TAG,
            "playback started chunk=${track.chunkIndex + 1} track=${track.index + 1} " +
                "at=${offsetMs}ms (+${System.currentTimeMillis() - startMs}ms)"
        )
        val result = trackPlayer.play(track, offsetMs)
        playingIndex = -1
        return result
    }

    companion object {
        private const val TAG = "AudioPlayer"
    }
}
