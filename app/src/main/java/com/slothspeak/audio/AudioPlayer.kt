package com.slothspeak.audio

import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.util.Log
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * Progressive audio playback.
 *
 * [play] consumes a [PlaybackQueue] through [PlaybackLoop]: playback starts as
 * soon as the first chunk is ready while the producer keeps synthesizing, and
 * the player buffers cleanly whenever it catches up with the frontier.
 *
 * The Android-specific [TrackPlayer] implementation (MediaPlayer lifecycle)
 * lives here; the loop logic is in [PlaybackLoop] and unit-testable on the JVM.
 */
class AudioPlayer(
    private val durationProbe: (File) -> Long = ::probeWithMediaMetadataRetriever
) : TrackPlayer {

    private var mediaPlayer: MediaPlayer? = null
    private var activeContinuation: CancellableContinuation<TrackPlayer.Result>? = null
    private var playbackSpeed: Float = 1.0f

    private var currentQueue: PlaybackQueue? = null
    private var currentLoop: PlaybackLoop? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state

    data class PlaybackState(
        val isPlaying: Boolean = false,
        val isPaused: Boolean = false,
        /** Waiting for the next chunk to be synthesized (caught up with the frontier). */
        val isBuffering: Boolean = false,
        /** Chunks are still being synthesized for this queue. */
        val isGenerating: Boolean = false,
        val isComplete: Boolean = false,
        val currentChunk: Int = 0,
        val totalChunks: Int = 0,
        val readyChunks: Int = 0,
        val playbackSpeed: Float = 1.0f
    )

    sealed interface PlaybackOutcome {
        /** Every track played to the end; the queue is closed and fully drained. */
        object Completed : PlaybackOutcome

        /** The consumer stopped (stop/superseded). No state conclusions. */
        object Stopped : PlaybackOutcome

        /** The producer failed mid-stream; ready tracks have already drained. */
        data class Failed(val error: Throwable) : PlaybackOutcome
    }

    /** A fresh queue wired to this player's duration probe. */
    fun newQueue(): PlaybackQueue = PlaybackQueue(durationProbe)

    /**
     * A fully ready queue for existing files (replays, pending results):
     * submitted, measured and closed, so playback never buffers.
     */
    suspend fun staticQueue(files: List<File>): PlaybackQueue {
        val queue = PlaybackQueue(durationProbe)
        queue.plan(files.size)
        files.forEachIndexed { index, file ->
            queue.submit(index, listOf(file))
        }
        queue.close()
        return queue
    }

    /**
     * Plays [queue] from [resumePositionMs] (global timeline) to the end.
     * Suspends until playback ends: [PlaybackOutcome.Completed], [Stopped] or
     * [Failed] (after draining the ready tracks).
     */
    suspend fun play(queue: PlaybackQueue, resumePositionMs: Long = 0): PlaybackOutcome {
        stop()

        val snapshot = queue.snapshot.value
        _state.value = PlaybackState(
            isPlaying = true,
            totalChunks = snapshot.plannedChunks,
            readyChunks = snapshot.tracks.map { it.chunkIndex }.distinct().size,
            isGenerating = snapshot.status == PlaybackQueue.Status.OPEN,
            playbackSpeed = playbackSpeed
        )
        currentQueue = queue
        val loop = PlaybackLoop(queue, this, _state)
        currentLoop = loop

        try {
            return loop.run(resumePositionMs)
        } finally {
            currentLoop = null
            currentQueue = null
            _state.value = _state.value.copy(
                isPlaying = false,
                isBuffering = false,
                isGenerating = false
            )
        }
    }

    // ---- consumer controls ----

    /**
     * Seeks to a global timeline position. Returns false when nothing is playing.
     * Forward seeks clamp to the ready frontier while the stream is open, and to
     * the end when it is closed (letting the turn complete).
     */
    fun seekToPositionMs(ms: Long): Boolean {
        val queue = currentQueue ?: return false
        val loop = currentLoop ?: return false

        val target = clampSeekTargetMs(ms, queue.knownDurationMs(), queue.isOpen)
        val (trackIndex, offsetMs) = queue.locate(target)
        val player = mediaPlayer
        val playingIndex = loop.playingIndex
        if (player != null && trackIndex == playingIndex) {
            // Same track — seek in place.
            try {
                player.seekTo(offsetMs.toInt())
            } catch (_: Exception) {
            }
            return true
        }
        loop.redirect(trackIndex, offsetMs.toInt())
        stopCurrentPlayer()
        return true
    }

    /** Back to the start of the current queue. No re-synthesis; works for replays. */
    fun restart() {
        val loop = currentLoop ?: return
        loop.redirect(0, 0)
        stopCurrentPlayer()
    }

    /** Global playback position; the frontier while buffering. */
    fun positionMs(): Long {
        val queue = currentQueue ?: return 0
        val loop = currentLoop ?: return 0
        val player = mediaPlayer
        val playing = loop.playingIndex
        return if (player != null && playing >= 0) {
            queue.trackStartMs(playing) + player.currentPosition
        } else {
            val awaiting = loop.awaitingIndex
            if (awaiting >= 0) queue.trackStartMs(awaiting) else queue.knownDurationMs()
        }
    }

    /** Sum of ready track durations — grows while chunks are still generating. */
    fun knownDurationMs(): Long = currentQueue?.knownDurationMs() ?: 0L

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed.coerceIn(0.5f, 2.0f)
        mediaPlayer?.let {
            try {
                it.playbackParams = it.playbackParams.setSpeed(playbackSpeed)
            } catch (_: Exception) {
                // Some devices may not support speed changes while playing
            }
        }
        _state.value = _state.value.copy(playbackSpeed = playbackSpeed)
    }

    fun pause() {
        var paused = false
        mediaPlayer?.let {
            try {
                if (it.isPlaying) {
                    it.pause()
                    paused = true
                }
            } catch (_: Exception) {
            }
        }
        // Set the flag even with no active player: a track arriving while paused
        // is prepared but not started (audio-focus transient loss path).
        if (paused || mediaPlayer == null) {
            _state.value = _state.value.copy(isPaused = true)
        }
    }

    fun resume() {
        _state.value = _state.value.copy(isPaused = false)
        mediaPlayer?.let {
            try {
                it.start()
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        val loop = currentLoop
        val queue = currentQueue
        currentLoop = null
        currentQueue = null
        loop?.requestStop()
        queue?.abort()
        stopCurrentPlayer()
        _state.value = PlaybackState(playbackSpeed = playbackSpeed)
    }

    fun reset() {
        stop()
        _state.value = PlaybackState(playbackSpeed = playbackSpeed)
    }

    // ---- legacy surface kept for the service until the progressive wiring lands ----

    /** @deprecated use [play] with a [PlaybackQueue] (progressive). */
    @Deprecated("Use play(queue) for progressive playback", ReplaceWith("play(staticQueue(files))"))
    suspend fun playFiles(files: List<File>) {
        if (files.isEmpty()) return
        play(staticQueue(files))
    }

    @Deprecated("Prefix-sum math moved into PlaybackQueue/AudioPlayer")
    fun getChunkDurations(): List<Int> = emptyList()

    @Deprecated("Prefix-sum math moved into PlaybackQueue/AudioPlayer")
    fun getCurrentChunkIndex(): Int = 0

    fun getCurrentPosition(): Int = positionMs().toInt()

    fun getDuration(): Int = knownDurationMs().toInt()

    /**
     * Legacy cross-chunk seek entry point.
     * @deprecated use [seekToPositionMs] with the global timeline.
     */
    @Deprecated("Use seekToPositionMs(globalMs)", ReplaceWith("seekToPositionMs(chunkStartMs + positionMs)"))
    fun seekToChunk(chunkIndex: Int, positionMs: Int) {
        val queue = currentQueue ?: return
        val start = queue.trackStartMs(chunkIndex)
        seekToPositionMs(start + positionMs)
    }

    // ---- TrackPlayer (MediaPlayer lifecycle) ----

    override suspend fun play(track: PlaybackQueue.Track, startPositionMs: Int): TrackPlayer.Result {
        val kind = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation: CancellableContinuation<TrackPlayer.Result> ->
                activeContinuation = continuation
                val player: MediaPlayer
                try {
                    player = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(track.file.absolutePath)
                        prepare()
                    }
                } catch (e: Exception) {
                    activeContinuation = null
                    if (continuation.isActive) {
                        // Skip the broken file rather than failing the whole turn
                        // (matches the previous behaviour for corrupt chunks).
                        continuation.resume(TrackPlayer.Result.COMPLETED)
                    }
                    return@suspendCancellableCoroutine
                }
                mediaPlayer = player

                player.setOnCompletionListener {
                    finishWith(TrackPlayer.Result.COMPLETED)
                }

                player.setOnErrorListener { mp, _, _ ->
                    finishWith(TrackPlayer.Result.COMPLETED)
                    mp.release()
                    true
                }

                continuation.invokeOnCancellation {
                    activeContinuation = null
                    try {
                        player.stop()
                        player.release()
                    } catch (_: Exception) {
                    }
                    mediaPlayer = null
                }

                // Apply playback speed before starting
                try {
                    player.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                } catch (_: Exception) {
                    // Fallback: some devices may not support PlaybackParams
                }

                if (_state.value.isPaused) {
                    // Don't start if paused - wait for resume
                    if (startPositionMs > 0) {
                        try {
                            player.seekTo(startPositionMs)
                        } catch (_: Exception) {
                        }
                    }
                } else {
                    player.start()
                    if (startPositionMs > 0) {
                        try {
                            player.seekTo(startPositionMs)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
        return kind
    }

    private fun finishWith(result: TrackPlayer.Result) {
        val continuation = activeContinuation
        activeContinuation = null
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        if (continuation?.isActive == true) {
            continuation.resume(result)
        }
    }

    /**
     * Tears down the active player so its continuation resumes with
     * [TrackPlayer.Result.REDIRECT]; a pending redirect (if any) is honoured by
     * the loop.
     */
    private fun stopCurrentPlayer() {
        val continuation = activeContinuation
        activeContinuation = null
        try {
            mediaPlayer?.apply {
                if (isPlaying) stop()
                release()
            }
        } catch (_: Exception) {
        }
        mediaPlayer = null
        if (continuation?.isActive == true) {
            continuation.resume(TrackPlayer.Result.REDIRECT)
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"

        /** Stay this far behind the ready frontier when clamping forward seeks. */
        const val FRONTIER_MARGIN_MS = 1500L

        /**
         * Clamps a seek target to the ready audio: while the stream is open the
         * user lands just before the frontier (and then buffers); when it is
         * closed, beyond-the-end clamps to the end so the turn completes.
         */
        internal fun clampSeekTargetMs(targetMs: Long, knownDurationMs: Long, isOpen: Boolean): Long {
            var target = targetMs.coerceAtLeast(0)
            if (target >= knownDurationMs && isOpen) {
                target = (knownDurationMs - FRONTIER_MARGIN_MS).coerceAtLeast(0)
            } else if (target > knownDurationMs) {
                target = knownDurationMs
            }
            return target
        }

        /** Reads a file's duration with MediaMetadataRetriever; 0 when unavailable. */
        fun probeWithMediaMetadataRetriever(file: File): Long {
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read duration for ${file.name}", e)
                0L
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        }
    }
}

/** Player seam implemented by [AudioPlayer]'s MediaPlayer code. */
interface TrackPlayer {
    enum class Result { COMPLETED, REDIRECT, STOPPED }

    /** Plays [track] from [startPositionMs]; suspends until it finishes or is torn down. */
    suspend fun play(track: PlaybackQueue.Track, startPositionMs: Int): TrackPlayer.Result
}
