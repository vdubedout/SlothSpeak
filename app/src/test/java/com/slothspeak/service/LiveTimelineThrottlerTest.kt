package com.slothspeak.service

import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTimelineThrottlerTest {

    private fun timelineWithText(text: String) = TurnTimeline(
        blocks = listOf(TurnBlock.Text(id = "step_0_text", markdown = text, isStreaming = true))
    )

    @Test
    fun rapidDeltasWithinWindow_coalesceAndEmitTrailingDeltaOnTimer() = runBlocking {
        var fakeTimeMs = 1_000L
        val emitted = mutableListOf<TurnTimeline>()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val throttler = LiveTimelineThrottler(
            scope = scope,
            throttleMs = 75L,
            clockMs = { fakeTimeMs },
            onEmit = { emitted += it }
        )

        try {
            // Leading delta emits immediately
            throttler.submit(timelineWithText("a"), isBlockTransition = false)
            assertEquals(listOf("a"), emitted.map { (it.blocks.single() as TurnBlock.Text).markdown })

            // Rapid deltas inside 75ms window are coalesced
            fakeTimeMs += 10L
            throttler.submit(timelineWithText("ab"), isBlockTransition = false)
            fakeTimeMs += 15L
            throttler.submit(timelineWithText("abc"), isBlockTransition = false)
            fakeTimeMs += 15L
            throttler.submit(timelineWithText("abcd"), isBlockTransition = false)

            assertEquals(1, emitted.size)

            // Wait past the remaining ~35ms window for the trailing timer to fire
            fakeTimeMs = 1_080L
            val deadline = System.nanoTime() + 1_000_000_000L
            while (emitted.size < 2 && System.nanoTime() < deadline) {
                delay(10L)
            }
            assertEquals(listOf("a", "abcd"), emitted.map { (it.blocks.single() as TurnBlock.Text).markdown })
        } finally {
            throttler.closeAndJoin()
            scope.cancel()
        }
    }

    @Test
    fun blockTransition_emitsImmediatelyAndCancelsPendingTrailingDelta() = runBlocking {
        var fakeTimeMs = 1_000L
        val emitted = mutableListOf<TurnTimeline>()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val throttler = LiveTimelineThrottler(
            scope = scope,
            throttleMs = 75L,
            clockMs = { fakeTimeMs },
            onEmit = { emitted += it }
        )

        try {
            throttler.submit(timelineWithText("first"), isBlockTransition = true)
            assertEquals(1, emitted.size)

            // Queue a non-transition delta inside the throttle window
            fakeTimeMs += 20L
            throttler.submit(timelineWithText("first+delta"), isBlockTransition = false)
            assertEquals(1, emitted.size)

            // Block transition arrives immediately at +30ms and supersedes the pending delta
            fakeTimeMs += 10L
            val transitionTimeline = TurnTimeline(
                blocks = listOf(
                    TurnBlock.Text(id = "step_0_text", markdown = "first+delta", isStreaming = false),
                    TurnBlock.Thinking(id = "step_1_thinking", text = "next", isStreaming = true)
                )
            )
            throttler.submit(transitionTimeline, isBlockTransition = true)
            assertEquals(2, emitted.size)
            assertEquals(transitionTimeline, emitted[1])

            // Let enough real time elapse to verify cancelled trailing timer never fires a stale delta
            delay(100L)
            assertEquals(2, emitted.size)
        } finally {
            throttler.closeAndJoin()
            scope.cancel()
        }
    }

    @Test
    fun flush_deliversPendingTrailingDeltaImmediately() = runBlocking {
        var fakeTimeMs = 5_000L
        val emitted = mutableListOf<TurnTimeline>()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val throttler = LiveTimelineThrottler(
            scope = scope,
            throttleMs = 75L,
            clockMs = { fakeTimeMs },
            onEmit = { emitted += it }
        )

        try {
            throttler.submit(timelineWithText("start"), isBlockTransition = false)
            fakeTimeMs += 5L
            throttler.submit(timelineWithText("start-end"), isBlockTransition = false)
            assertEquals(1, emitted.size)

            fakeTimeMs += 5L
            throttler.flush()
            assertEquals(
                listOf("start", "start-end"),
                emitted.map { (it.blocks.single() as TurnBlock.Text).markdown }
            )

            // Trailing timer was cancelled by flush
            delay(100L)
            assertEquals(2, emitted.size)
        } finally {
            throttler.closeAndJoin()
            scope.cancel()
        }
    }

    @Test
    fun closeAndJoin_cancelsPendingTimerWithoutLeakingCoroutines() = runBlocking {
        var fakeTimeMs = 1_000L
        val emitted = mutableListOf<TurnTimeline>()
        val parentJob = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + parentJob)
        val throttler = LiveTimelineThrottler(
            scope = scope,
            throttleMs = 200L,
            clockMs = { fakeTimeMs },
            onEmit = { emitted += it }
        )

        throttler.submit(timelineWithText("a"), isBlockTransition = false)
        fakeTimeMs += 10L
        throttler.submit(timelineWithText("ab"), isBlockTransition = false)
        assertTrue(parentJob.children.any { it.isActive })

        throttler.closeAndJoin()
        assertTrue(parentJob.children.none { it.isActive })

        // Subsequent submissions after close are ignored
        throttler.submit(timelineWithText("abc"), isBlockTransition = true)
        throttler.flush()
        assertEquals(1, emitted.size)
        parentJob.cancel()
    }
}
