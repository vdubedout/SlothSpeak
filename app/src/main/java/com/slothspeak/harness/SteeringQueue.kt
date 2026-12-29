package com.slothspeak.harness

import java.util.concurrent.atomic.AtomicLong

/**
 * A single user steering instruction queued during an active [AgentHarness] turn.
 */
data class PendingSteer(
    val id: String,
    val text: String,
    val timestampMs: Long
)

/**
 * Thread-safe coordinator for live mid-run user steering and graceful non-destructive stopping
 * of a single active [AgentHarness] turn.
 */
class SteeringQueue(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val idGenerator: (() -> String)? = null,
    onSteerQueued: ((PendingSteer) -> Unit)? = null
) {
    private val lock = Any()
    private val idCounter = AtomicLong(0L)
    private val queuedSteers = ArrayDeque<PendingSteer>()

    private var initialListener: ((PendingSteer) -> Unit)? = onSteerQueued
    private var dynamicListener: ((PendingSteer) -> Unit)? = null
    private var streamAbortHook: (() -> Unit)? = null
    private var toolAbortHook: (() -> Unit)? = null
    private var confirmationAbortHook: (() -> Unit)? = null
    private var gracefulStopRequested = false
    private var interruptToolRequested = false
    private var closed = false

    /**
     * Sets (or clears) a listener notified whenever a non-blank steer is enqueued.
     * Preserves any listener passed to the constructor.
     */
    fun setOnSteerQueuedListener(listener: ((PendingSteer) -> Unit)?) {
        synchronized(lock) {
            if (closed) return
            dynamicListener = listener
        }
    }

    /**
     * Enqueues a user steering message in FIFO order. Ignores blank text and calls made after
     * [close] or [requestGracefulStop].
     *
     * Immediately notifies any registered listener (e.g. so the UI timeline renders a
     * `QUEUED` steer chip right away). If an LLM stream is currently in-flight AND no tool is
     * actively executing, immediately triggers the registered stream-abort hook.
     */
    fun enqueueSteer(text: String): PendingSteer? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null

        val steer: PendingSteer
        val firstListener: ((PendingSteer) -> Unit)?
        val secondListener: ((PendingSteer) -> Unit)?
        val streamAbortToRun: (() -> Unit)?

        synchronized(lock) {
            if (closed || gracefulStopRequested) return null
            val steerId = idGenerator?.invoke() ?: "steer_${idCounter.incrementAndGet()}"
            steer = PendingSteer(
                id = steerId,
                text = trimmed,
                timestampMs = clockMs()
            )
            queuedSteers.addLast(steer)
            firstListener = initialListener
            secondListener = dynamicListener
            streamAbortToRun = if (toolAbortHook == null) streamAbortHook else null
        }

        firstListener?.invoke(steer)
        secondListener?.invoke(steer)
        streamAbortToRun?.invoke()
        return steer
    }

    /**
     * Requests immediate interruption of the currently executing tool (or pending confirmation)
     * so queued steering can take effect right away ("Interrupt now").
     *
     * Returns `false` if closed or if no active tool or confirmation abort hook is registered.
     */
    fun interruptActiveTool(steerId: String? = null): Boolean {
        val toolHook: (() -> Unit)?
        val confirmHook: (() -> Unit)?
        synchronized(lock) {
            if (closed) return false
            if (toolAbortHook == null && confirmationAbortHook == null) return false
            interruptToolRequested = true
            toolHook = toolAbortHook
            confirmHook = confirmationAbortHook
        }
        confirmHook?.invoke()
        toolHook?.invoke()
        return true
    }

    /**
     * Requests a graceful, non-destructive stop of the active turn, preserving already-streamed
     * thinking/text and completed tool calls. Invokes whichever abort hook (confirmation, tool,
     * or stream) is currently registered.
     */
    fun requestGracefulStop() {
        val streamHook: (() -> Unit)?
        val toolHook: (() -> Unit)?
        val confirmHook: (() -> Unit)?
        synchronized(lock) {
            if (closed) return
            gracefulStopRequested = true
            streamHook = streamAbortHook
            toolHook = toolAbortHook
            confirmHook = confirmationAbortHook
        }
        confirmHook?.invoke()
        toolHook?.invoke()
        streamHook?.invoke()
    }

    /** Atomically drains all queued steers in FIFO order. */
    fun drainQueuedSteers(): List<PendingSteer> = synchronized(lock) {
        if (queuedSteers.isEmpty()) return emptyList()
        val drained = queuedSteers.toList()
        queuedSteers.clear()
        drained
    }

    /** Returns a snapshot of currently queued steers in FIFO order without removing them. */
    fun peekQueuedSteers(): List<PendingSteer> = synchronized(lock) {
        queuedSteers.toList()
    }

    /** True when at least one steer is waiting in the queue. */
    fun hasQueuedSteers(): Boolean = synchronized(lock) {
        queuedSteers.isNotEmpty()
    }

    fun isGracefulStopRequested(): Boolean = synchronized(lock) {
        gracefulStopRequested
    }

    fun isToolInterruptRequested(): Boolean = synchronized(lock) {
        interruptToolRequested
    }

    /** Atomically reads and clears the tool-interrupt flag. */
    fun consumeToolInterrupt(): Boolean = synchronized(lock) {
        val wasRequested = interruptToolRequested
        interruptToolRequested = false
        wasRequested
    }

    fun registerStreamAbort(abort: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            streamAbortHook = abort
        }
    }

    fun clearStreamAbort() {
        synchronized(lock) {
            streamAbortHook = null
        }
    }

    fun registerToolAbort(abort: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            toolAbortHook = abort
        }
    }

    fun clearToolAbort() {
        synchronized(lock) {
            toolAbortHook = null
        }
    }

    fun registerConfirmationAbort(abort: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            confirmationAbortHook = abort
        }
    }

    fun clearConfirmationAbort() {
        synchronized(lock) {
            confirmationAbortHook = null
        }
    }

    /** Clears all hooks/listeners and marks the queue closed so late calls safely no-op. */
    fun close() {
        synchronized(lock) {
            closed = true
            streamAbortHook = null
            toolAbortHook = null
            confirmationAbortHook = null
            initialListener = null
            dynamicListener = null
        }
    }
}
