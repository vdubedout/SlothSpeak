package com.slothspeak.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Thread-safe hand-off between the progressive TTS producer (one chunk at a
 * time) and the playback consumer (one track at a time).
 *
 * Single producer, single consumer:
 * - The producer plans the chunk count ([plan]), submits finished chunks
 *   ([submit]) and always terminates the queue: [close] on success, [fail] on
 *   error or cancellation.
 * - The consumer awaits tracks in order ([awaitTrack]); it is always
 *   cancellable, and [abort] wakes it when it gives up (stop).
 *
 * `submit` after a terminal status is a no-op, `close`/`fail` are idempotent
 * (first terminal status wins).
 */
class PlaybackQueue(private val durationProbe: (File) -> Long) {

    enum class Status { OPEN, CLOSED, FAILED }

    /** One playable file. [index] is the sequential playback position. */
    data class Track(
        val index: Int,
        val chunkIndex: Int,
        val file: File,
        val durationMs: Long
    )

    data class Snapshot(
        val tracks: List<Track> = emptyList(),
        val status: Status = Status.OPEN,
        val plannedChunks: Int = 0,
        val failure: Throwable? = null,
        val aborted: Boolean = false
    )

    sealed interface Awaited {
        /** The requested track is ready to play. */
        data class Ready(val track: Track) : Awaited

        /** The queue ended (closed and fully drained, or aborted). */
        object End : Awaited

        /** The queue failed after draining every ready track. */
        data class Failed(val error: Throwable) : Awaited
    }

    private val mutex = Any()
    private val _snapshot = MutableStateFlow(Snapshot())

    val snapshot: StateFlow<Snapshot> get() = _snapshot

    val isOpen: Boolean
        get() = _snapshot.value.status == Status.OPEN

    /** Flat, ordered list of every ready file (the committed list once closed). */
    val files: List<File>
        get() = synchronized(mutex) { _snapshot.value.tracks.map { it.file } }

    /** Distinct chunks that have been submitted so far. */
    val readyChunks: Int
        get() = synchronized(mutex) { _snapshot.value.tracks.map { it.chunkIndex }.distinct().size }

    // ---- producer side ----

    /** Records the planned chunk count (from the TtsProcessor Started event). */
    fun plan(totalChunks: Int) {
        synchronized(mutex) {
            if (_snapshot.value.status == Status.OPEN) {
                _snapshot.value = _snapshot.value.copy(plannedChunks = totalChunks)
            }
        }
    }

    /**
     * Adds every file of [chunkIndex] as consecutive tracks, measuring their
     * durations on [Dispatchers.IO]. No-op unless the queue is still open.
     */
    suspend fun submit(chunkIndex: Int, files: List<File>) {
        if (files.isEmpty()) return
        val measured = withContext(Dispatchers.IO) {
            files.map { it to durationProbe(it) }
        }
        synchronized(mutex) {
            val current = _snapshot.value
            if (current.status != Status.OPEN) return
            var nextIndex = current.tracks.size
            val newTracks = measured.map { (file, duration) ->
                Track(index = nextIndex++, chunkIndex = chunkIndex, file = file, durationMs = duration)
            }
            _snapshot.value = current.copy(tracks = current.tracks + newTracks)
        }
    }

    /** Terminal success. Idempotent. */
    fun close() {
        synchronized(mutex) {
            if (_snapshot.value.status == Status.OPEN) {
                _snapshot.value = _snapshot.value.copy(status = Status.CLOSED)
            }
        }
    }

    /** Terminal failure. Idempotent — the first failure wins. */
    fun fail(error: Throwable) {
        synchronized(mutex) {
            if (_snapshot.value.status == Status.OPEN) {
                _snapshot.value = _snapshot.value.copy(status = Status.FAILED, failure = error)
            }
        }
    }

    // ---- consumer side ----

    /**
     * Suspends while the queue is open and track [index] is not ready yet.
     * Resumes with [Awaited.Ready], [Awaited.End] (closed and drained, or
     * aborted) or [Awaited.Failed] (failed; the ready tracks below [index] have
     * already been handed out). Cancellable.
     */
    suspend fun awaitTrack(index: Int): Awaited {
        snapshot.first { s ->
            s.tracks.size > index || s.status != Status.OPEN || s.aborted
        }
        val s = _snapshot.value
        return when {
            index < s.tracks.size -> Awaited.Ready(s.tracks[index])
            s.status == Status.FAILED -> Awaited.Failed(s.failure ?: IllegalStateException("queue failed"))
            else -> Awaited.End
        }
    }

    fun trackAt(index: Int): Track? = synchronized(mutex) { _snapshot.value.tracks.getOrNull(index) }

    fun hasTrack(index: Int): Boolean = synchronized(mutex) { index < _snapshot.value.tracks.size }

    /**
     * The consumer gives up (stop/cancel): wakes a suspended [awaitTrack] with
     * [Awaited.End] without changing the queue status.
     */
    fun abort() {
        synchronized(mutex) {
            _snapshot.value = _snapshot.value.copy(aborted = true)
        }
    }

    /** Sum of every ready track's duration — grows monotonically. */
    fun knownDurationMs(): Long = synchronized(mutex) { _snapshot.value.tracks.sumOf { it.durationMs } }

    /** Global start position of track [index]; [knownDurationMs] when beyond the ready list. */
    fun trackStartMs(index: Int): Long = synchronized(mutex) {
        val tracks = _snapshot.value.tracks
        if (index >= tracks.size) return tracks.sumOf { it.durationMs }
        tracks.take(index).sumOf { it.durationMs }
    }

    /**
     * Maps a global position to `(trackIndex, offsetMs)`, clamped to the ready
     * audio: beyond the end resolves to the last track at its full duration.
     * Returns (0, 0) when nothing is ready yet.
     */
    fun locate(globalMs: Long): Pair<Int, Long> = synchronized(mutex) {
        val tracks = _snapshot.value.tracks
        if (tracks.isEmpty()) return 0 to 0L
        var start = 0L
        for (track in tracks) {
            val end = start + track.durationMs
            if (globalMs < end || track === tracks.last()) {
                val offset = (globalMs - start).coerceIn(0L, track.durationMs)
                return track.index to offset
            }
            start = end
        }
        val last = tracks.last()
        last.index to last.durationMs
    }
}
