package com.slothspeak.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SteeringQueueTest {

    @Test
    fun enqueueSteer_ignoresBlankText_andMaintainsFifoOrder() {
        var now = 1_000L
        val notified = mutableListOf<PendingSteer>()
        val queue = SteeringQueue(
            clockMs = { now.also { now += 10L } },
            onSteerQueued = { notified += it }
        )

        assertNull(queue.enqueueSteer(""))
        assertNull(queue.enqueueSteer("   \n\t  "))
        assertFalse(queue.hasQueuedSteers())

        val first = queue.enqueueSteer("first steer")
        val second = queue.enqueueSteer("  second steer  ")

        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first!!.id, second!!.id)
        assertEquals("first steer", first.text)
        assertEquals("second steer", second.text)
        assertEquals(1_000L, first.timestampMs)
        assertEquals(1_010L, second.timestampMs)
        assertTrue(queue.hasQueuedSteers())
        assertEquals(listOf(first, second), notified)
        assertEquals(listOf(first, second), queue.peekQueuedSteers())

        val drained = queue.drainQueuedSteers()
        assertEquals(listOf(first, second), drained)
        assertFalse(queue.hasQueuedSteers())
        assertTrue(queue.drainQueuedSteers().isEmpty())
    }

    @Test
    fun enqueueSteer_abortsStreamImmediatelyWhenNoToolIsExecuting() {
        val events = mutableListOf<String>()
        val queue = SteeringQueue(
            onSteerQueued = { steer -> events += "queued:${steer.text}" }
        )
        queue.registerStreamAbort { events += "stream_aborted" }

        val steer = queue.enqueueSteer("change direction")
        assertNotNull(steer)
        assertEquals(listOf("queued:change direction", "stream_aborted"), events)
    }

    @Test
    fun enqueueSteer_doesNotAbortStreamWhileToolIsActive() {
        var streamAborted = false
        var toolAborted = false
        val queue = SteeringQueue()
        queue.registerStreamAbort { streamAborted = true }
        queue.registerToolAbort { toolAborted = true }

        val steer = queue.enqueueSteer("after this tool")
        assertNotNull(steer)
        assertFalse(streamAborted)
        assertFalse(toolAborted)
        assertEquals(listOf(steer), queue.peekQueuedSteers())

        // Once tool completes and clears its hook, a subsequent steer during stream aborts stream.
        queue.clearToolAbort()
        assertNotNull(queue.enqueueSteer("during next stream"))
        assertTrue(streamAborted)
    }

    @Test
    fun interruptActiveTool_invokesToolAndConfirmationHooks_andConsumesFlag() {
        val queue = SteeringQueue()
        assertFalse(queue.interruptActiveTool())
        assertFalse(queue.isToolInterruptRequested())

        var toolAborted = false
        var confirmAborted = false
        queue.registerToolAbort { toolAborted = true }
        queue.registerConfirmationAbort { confirmAborted = true }

        assertTrue(queue.interruptActiveTool("steer_1"))
        assertTrue(toolAborted)
        assertTrue(confirmAborted)
        assertTrue(queue.isToolInterruptRequested())
        assertTrue(queue.consumeToolInterrupt())
        assertFalse(queue.isToolInterruptRequested())
        assertFalse(queue.consumeToolInterrupt())
    }

    @Test
    fun requestGracefulStop_setsFlagInvokesHooksAndRejectsNewSteers() {
        var streamAborted = false
        var toolAborted = false
        var confirmAborted = false
        val queue = SteeringQueue()
        queue.registerStreamAbort { streamAborted = true }
        queue.registerToolAbort { toolAborted = true }
        queue.registerConfirmationAbort { confirmAborted = true }

        queue.requestGracefulStop()

        assertTrue(queue.isGracefulStopRequested())
        assertTrue(streamAborted)
        assertTrue(toolAborted)
        assertTrue(confirmAborted)
        assertNull(queue.enqueueSteer("too late"))
    }

    @Test
    fun close_clearsHooksAndMakesLateCallsSafeNoOps() {
        var streamAborted = false
        var toolAborted = false
        var notified = false
        val queue = SteeringQueue(onSteerQueued = { notified = true })
        queue.registerStreamAbort { streamAborted = true }
        queue.registerToolAbort { toolAborted = true }

        queue.close()

        assertNull(queue.enqueueSteer("after close"))
        assertFalse(queue.interruptActiveTool())
        queue.requestGracefulStop()
        assertFalse(streamAborted)
        assertFalse(toolAborted)
        assertFalse(notified)
        assertFalse(queue.isGracefulStopRequested())
        assertFalse(queue.isToolInterruptRequested())
    }

    @Test
    fun concurrentEnqueueAndDrain_preservesEverySteerWithoutLostUpdates() {
        val queue = SteeringQueue()
        val threads = 4
        val perThread = 50
        val pool = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)

        try {
            repeat(threads) { threadIdx ->
                pool.execute {
                    try {
                        startLatch.await()
                        repeat(perThread) { i ->
                            queue.enqueueSteer("t${threadIdx}_$i")
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
            val drained = queue.drainQueuedSteers()
            assertEquals(threads * perThread, drained.size)
            assertEquals(threads * perThread, drained.map { it.id }.toSet().size)
        } finally {
            pool.shutdownNow()
        }
    }
}
