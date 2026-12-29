package com.slothspeak.service

import com.slothspeak.harness.TurnTimeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coalesces high-frequency streaming [TurnTimeline] delta updates (`isBlockTransition == false`)
 * to at most once every [throttleMs], while emitting block transitions (`isBlockTransition == true`)
 * and [flush] calls immediately so the latest delta is never dropped.
 */
class LiveTimelineThrottler(
    private val scope: CoroutineScope,
    private val throttleMs: Long = DEFAULT_THROTTLE_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onEmit: (TurnTimeline) -> Unit
) {
    private val lock = Any()
    private var hasEmitted = false
    private var lastEmitMs = 0L
    private var pendingTimeline: TurnTimeline? = null
    private var trailingJob: Job? = null
    private var closed = false

    /**
     * Submits a [TurnTimeline] update. When [isBlockTransition] is true, any pending trailing
     * timer is cancelled and [timeline] is emitted immediately. Rapid non-transition deltas within
     * [throttleMs] are coalesced into a single trailing emission.
     */
    fun submit(timeline: TurnTimeline, isBlockTransition: Boolean) {
        synchronized(lock) {
            if (closed) return
            if (isBlockTransition || throttleMs <= 0L) {
                trailingJob?.cancel()
                trailingJob = null
                pendingTimeline = null
                emitLocked(timeline)
                return
            }

            val now = clockMs()
            val elapsed = if (hasEmitted) now - lastEmitMs else throttleMs
            if (!hasEmitted || elapsed >= throttleMs) {
                trailingJob?.cancel()
                trailingJob = null
                pendingTimeline = null
                emitLocked(timeline, now)
                return
            }

            pendingTimeline = timeline
            if (trailingJob == null) {
                val waitMs = (throttleMs - elapsed).coerceAtLeast(1L)
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    delay(waitMs)
                    synchronized(lock) {
                        if (closed || trailingJob !== coroutineContext[Job]) return@synchronized
                        trailingJob = null
                        val pending = pendingTimeline
                        pendingTimeline = null
                        if (pending != null) {
                            emitLocked(pending)
                        }
                    }
                }
                trailingJob = job
                job.start()
            }
        }
    }

    /** Immediately emits any coalesced trailing delta and cancels the pending timer. */
    fun flush() {
        synchronized(lock) {
            if (closed) return
            trailingJob?.cancel()
            trailingJob = null
            val pending = pendingTimeline
            pendingTimeline = null
            if (pending != null) {
                emitLocked(pending)
            }
        }
    }

    /** Cancels any pending trailing timer and ignores subsequent submissions. */
    fun close() {
        synchronized(lock) {
            closed = true
            pendingTimeline = null
            trailingJob?.cancel()
            trailingJob = null
        }
    }

    /** Cancels and joins any active trailing timer coroutine. */
    suspend fun closeAndJoin() {
        val jobToJoin: Job?
        synchronized(lock) {
            closed = true
            pendingTimeline = null
            jobToJoin = trailingJob
            trailingJob = null
        }
        jobToJoin?.cancel()
        jobToJoin?.join()
    }

    private fun emitLocked(timeline: TurnTimeline, now: Long = clockMs()) {
        hasEmitted = true
        lastEmitMs = now
        onEmit(timeline)
    }

    companion object {
        const val DEFAULT_THROTTLE_MS = 75L
    }
}
