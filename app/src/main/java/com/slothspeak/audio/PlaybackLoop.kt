package com.slothspeak.audio

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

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

    /** (trackIndex, offsetMs) the consumer should jump to; null when idle. */
    private val pendingRedirect = AtomicReference<Pair<Int, Int>?>(null)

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
        pendingRedirect.set(trackIndex to offsetMs)
    }

    fun takePendingRedirect(): Pair<Int, Int>? = pendingRedirect.getAndSet(null)

    /**
     * Plays the queue from [startPositionMs] (global timeline) to the end.
     * Returns when the queue is drained, the playback fails, or the consumer
     * stops/cancels.
     */
    suspend fun run(startPositionMs: Long = 0): AudioPlayer.PlaybackOutcome {
        val startMs = System.currentTimeMillis()
        if (startPositionMs > 0) {
            val (trackIndex, offset) = queue.locate(startPositionMs)
            pendingRedirect.set(trackIndex to offset.toInt())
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
            val pending = pendingRedirect.getAndSet(null)
            val targetIndex = pending?.first ?: next
            var targetOffset = pending?.second ?: 0

            if (!awaitReady(targetIndex, startMs)) {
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

            // A redirect that arrived while buffering wins now: same track means a
            // fresh offset, a different track is handed back and retried at the top.
            pendingRedirect.getAndSet(null)?.let { late ->
                if (late.first == targetIndex) {
                    targetOffset = late.second
                } else {
                    pendingRedirect.compareAndSet(null, late)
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
     * Waits for track [index]; manages the buffering state. Returns false when
     * the queue ended, failed or was aborted (see snapshot for which).
     */
    private suspend fun awaitReady(index: Int, startMs: Long): Boolean {
        if (queue.hasTrack(index)) {
            awaitingIndex = -1
            return true
        }
        if (!queue.isOpen) {
            // Terminal and nothing more is coming.
            return false
        }
        awaitingIndex = index
        state.value = state.value.copy(isBuffering = true)
        Log.i(TAG, "buffering started chunk=${index + 1} (+${System.currentTimeMillis() - startMs}ms)")
        val awaited = queue.awaitTrack(index)
        if (awaited is PlaybackQueue.Awaited.Ready) {
            Log.i(TAG, "buffering ended (+${System.currentTimeMillis() - startMs}ms)")
        }
        state.value = state.value.copy(isBuffering = false)
        awaitingIndex = -1
        return awaited is PlaybackQueue.Awaited.Ready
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
