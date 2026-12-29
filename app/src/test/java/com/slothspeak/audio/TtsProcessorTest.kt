package com.slothspeak.audio

import com.slothspeak.api.ApiException
import com.slothspeak.util.ChunkProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Progressive-emission tests for [TtsProcessor]: ordered chunk events, serial
 * versus parallel scheduling, mid-stream failure draining, cooperative
 * cancellation, token-limit splitting and blank text. All use
 * `retryBaseDelayMs = 0` so retry backoff never sleeps, and every body is
 * wrapped in a timeout so a producer bug can never hang the test JVM.
 */
class TtsProcessorTest {

    companion object {
        /** Small chunks so the generated texts always split into several chunks. */
        private val TEST_PROFILE = ChunkProfile(maxChunkChars = 120, firstChunkChars = 40)
        private const val TEST_TIMEOUT_MS = 10_000L
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSynthesizer(
        override val chunkProfile: ChunkProfile = TEST_PROFILE,
        override val serialSynthesis: Boolean = false,
        private val gate: (suspend (index: Int) -> Unit)? = null,
        private val failAt: Int? = null,
        private val failure: Exception = ApiException("chunk failure", 500, true)
    ) : TtsSynthesizer {

        val callOrder = Collections.synchronizedList(mutableListOf<Int>())
        val started = MutableList(256) { CompletableDeferred<Unit>() }
        val finished = MutableList(256) { CompletableDeferred<Unit>() }
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val cancelledWhileRunning = AtomicInteger(0)

        override val maxChunkChars: Int = chunkProfile.maxChunkChars

        override suspend fun synthesize(
            text: String,
            outputFile: File,
            shouldContinue: () -> Boolean
        ) {
            // chunk_000.mp3 / chunk_000_0.mp3 (token-limit split) -> chunk index 0.
            val index = outputFile.name.removePrefix("chunk_")
                .removeSuffix(".mp3")
                .substringBefore('_')
                .toIntOrNull() ?: -1
            callOrder += index
            val now = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, now) }
            try {
                started[index].complete(Unit)
                gate?.invoke(index)
                if (failAt == index) throw failure
                // A suspension point so the single-threaded test event loop can
                // actually overlap the parallel chunks.
                delay(10)
                outputFile.writeBytes(byteArrayOf(1, 2, 3))
                finished[index].complete(Unit)
            } catch (e: CancellationException) {
                cancelledWhileRunning.incrementAndGet()
                throw e
            } finally {
                active.decrementAndGet()
            }
        }
    }

    /** Enough sentences that [chunks] chunks are always produced by [TEST_PROFILE]. */
    private fun longText(chunks: Int): String =
        (1..chunks * 12).joinToString(" ") { "Sentence $it here to fill the chunk." }

    private fun dir(): File = tempFolder.newFolder()

    @Test
    fun emissionOrder_isStrictlyIncreasing_evenWhenLaterChunksFinishFirst() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            // Phase 2: chunk 1 parks while chunk 2 completes first. Emission must
            // still be strictly in index order (the in-order gate).
            val releaseChunk1 = CompletableDeferred<Unit>()
            val synth = FakeSynthesizer(gate = { index ->
                if (index == 1) releaseChunk1.await()
            })
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)

            val collected = async { processor.processText(longText(3)).toList() }
            synth.finished[2].await() // chunk 2 finished while chunk 1 is parked
            releaseChunk1.complete(Unit)

            val events = collected.await()
            val readyIndices = events.filterIsInstance<TtsEvent.ChunkReady>().map { it.index }
            assertTrue("expected >= 3 chunks, got $readyIndices", readyIndices.size >= 3)
            assertEquals(listOf(0, 1, 2), readyIndices.take(3))
            assertEquals(
                "emission must be strictly increasing",
                readyIndices,
                readyIndices.sorted()
            )
            val completed = events.filterIsInstance<TtsEvent.Completed>().single()
            assertEquals(
                readyIndices.size,
                completed.files.size
            )
        }
    }

    @Test
    fun chunkZero_emittedStrictlyFirst() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText(longText(3)).toList()

            assertEquals(listOf(0, 1, 2), synth.callOrder.take(3))
            val events0 = events.takeWhile { it !is TtsEvent.ChunkReady }
            assertTrue(
                "Started must precede the first ChunkReady",
                events0.any { it is TtsEvent.Started }
            )
        }
    }

    @Test
    fun serialEngine_callsInIndexOrder_withMaxConcurrencyOne() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer(serialSynthesis = true)
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText(longText(4)).toList()

            val readyIndices = events.filterIsInstance<TtsEvent.ChunkReady>().map { it.index }
            assertTrue(readyIndices.size >= 4)
            assertEquals(
                "serial engine must call chunks strictly in index order",
                readyIndices,
                synth.callOrder.toList()
            )
            assertEquals(1, synth.maxActive.get())
        }
    }

    @Test
    fun cloudEngine_noChunkCallBeforeChunkZeroReturns() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val releaseChunk0 = CompletableDeferred<Unit>()
            val synth = FakeSynthesizer(gate = { index ->
                if (index == 0) releaseChunk0.await()
            })
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val eventsJob = async { processor.processText(longText(5)).toList() }

            // Let the producer park chunk 0 at its gate.
            synth.started[0].await()
            assertEquals(
                "no chunk >= 1 may be called before chunk 0 returns",
                listOf(0),
                synth.callOrder.toList()
            )

            releaseChunk0.complete(Unit)
            val events = eventsJob.await()
            assertTrue(events.filterIsInstance<TtsEvent.ChunkReady>().size >= 5)
        }
    }

    @Test
    fun cloudEngine_maxThreeInFlight() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            processor.processText(longText(10)).toList()
            assertTrue(
                "max in-flight ${synth.maxActive.get()} must be <= 3",
                synth.maxActive.get() <= TtsProcessor.MAX_CONCURRENT_REQUESTS
            )
            assertTrue("expected parallelism", synth.maxActive.get() > 1)
        }
    }

    @Test
    fun midStreamFailure_serial_emitsLowerChunksThenThrowsOriginal() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val original = ApiException("quota exceeded", 429, true)
            val synth = FakeSynthesizer(
                serialSynthesis = true,
                failAt = 2,
                failure = original
            )
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)

            var collected: List<TtsEvent> = emptyList()
            val error = runCatching {
                processor.processText(longText(4)).collect { collected = collected + it }
            }.exceptionOrNull()

            assertTrue("expected the original failure, got $error", error === original)
            val ready = collected.filterIsInstance<TtsEvent.ChunkReady>().map { it.index }
            assertEquals("lower finished chunks must be emitted first", listOf(0, 1), ready)
        }
    }

    @Test
    fun midStreamFailure_parallel_higherChunksCancelled_lowerEmitted() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val original = ApiException("server error", 500, true)
            val synth = FakeSynthesizer(failAt = 1, failure = original)
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)

            var collected: List<TtsEvent> = emptyList()
            val error = runCatching {
                processor.processText(longText(6)).collect { collected = collected + it }
            }.exceptionOrNull()

            assertTrue("expected the original failure, got $error", error === original)
            val ready = collected.filterIsInstance<TtsEvent.ChunkReady>().map { it.index }
            assertTrue("chunk 0 must have been emitted before the failure", 0 in ready)
            assertTrue("the failing chunk itself must not be emitted", 1 !in ready)
        }
    }

    @Test
    fun cancel_afterChunkZero_stopsFurtherSynthesisCalls() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val chunk1Gate = CompletableDeferred<Unit>()
            val synth = FakeSynthesizer(
                serialSynthesis = true,
                gate = { index -> if (index == 1) chunk1Gate.await() }
            )
            val audioDir = dir()
            val processor = TtsProcessor(synth, audioDir, retryBaseDelayMs = 0)

            val job = launch { processor.processText(longText(4)).toList() }
            synth.started[1].await() // chunk 1 is now in flight, parked at its gate
            job.cancelAndJoin()

            assertEquals(
                "chunk 1 may be in flight, but chunks 2+ must never be called",
                listOf(0, 1),
                synth.callOrder.toList()
            )
            assertFalse(File(audioDir, "chunk_002.mp3").exists())
        }
    }
    @Test
    fun tokenLimitSplit_emitsAllSubFilesInOrder() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            var call = 0
            val synth = object : TtsSynthesizer {
                // Big first chunk so the token-limit split really halves it
                // (splitInHalf needs the midpoint window away from the final period).
                override val maxChunkChars = 4096
                override val chunkProfile = ChunkProfile(4096, 2000)

                override suspend fun synthesize(
                    text: String,
                    outputFile: File,
                    shouldContinue: () -> Boolean
                ) {
                    // Fail with the token-limit message only on the first
                    // whole-chunk call; the split halves succeed.
                    if (outputFile.name == "chunk_000.mp3" && call++ == 0) {
                        throw ApiException("maximum input limit exceeded", 400, false)
                    }
                    outputFile.writeBytes(byteArrayOf(1, 2, 3))
                }
            }
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)

            val events = processor.processText(longText(8)).toList()
            val ready = events.filterIsInstance<TtsEvent.ChunkReady>()
            assertTrue(ready.size >= 2)
            val split = ready.first { it.index == 0 }
            assertTrue("expected split files, got ${split.files.map { it.name }}", split.files.size >= 2)
            assertTrue(split.files.all { it.exists() })
            val completed = events.filterIsInstance<TtsEvent.Completed>().single()
            assertEquals(ready.flatMap { it.files }, completed.files)
        }
    }

    @Test
    fun progressTracks_completedChunks() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText(longText(3)).toList()
            val readyCount = events.filterIsInstance<TtsEvent.ChunkReady>().size
            assertTrue(readyCount >= 3)
            assertEquals(readyCount, processor.progress.value.completedChunks)
            assertTrue(processor.progress.value.isComplete)
            assertEquals(readyCount, processor.progress.value.totalChunks)
        }
    }

    @Test
    fun blankText_startedWithZeroThenCompletedEmpty() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText("   ").toList()

            val started = events.filterIsInstance<TtsEvent.Started>().single()
            assertEquals(0, started.totalChunks)
            val completed = events.filterIsInstance<TtsEvent.Completed>().single()
            assertTrue(completed.files.isEmpty())
            assertEquals(0, synth.callOrder.size)
        }
    }

    @Test
    fun shortText_singleChunk() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText("Just one short answer.").toList()

            val started = events.filterIsInstance<TtsEvent.Started>().single()
            assertEquals(1, started.totalChunks)
            val ready = events.filterIsInstance<TtsEvent.ChunkReady>().single()
            assertEquals(0, ready.index)
            assertEquals(1, synth.callOrder.size)
        }
    }

    @Test
    fun markdownOnly_sanitizesToBlank_emitsZeroChunks() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synth = FakeSynthesizer()
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            val events = processor.processText("```kotlin\nval x = 1\n```\n\nhttps://example.com").toList()

            val started = events.filterIsInstance<TtsEvent.Started>().single()
            assertEquals(0, started.totalChunks)
            val completed = events.filterIsInstance<TtsEvent.Completed>().single()
            assertTrue(completed.files.isEmpty())
            assertEquals(0, synth.callOrder.size)
        }
    }

    @Test
    fun markdownAnswer_isSanitizedBeforeSynthesis() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val synthesizedTexts = Collections.synchronizedList(mutableListOf<String>())
            val synth = object : TtsSynthesizer {
                override val maxChunkChars = 4096
                override val chunkProfile = TEST_PROFILE
                override suspend fun synthesize(
                    text: String,
                    outputFile: File,
                    shouldContinue: () -> Boolean
                ) {
                    synthesizedTexts += text
                    outputFile.writeBytes(byteArrayOf(1, 2, 3))
                }
            }
            val processor = TtsProcessor(synth, dir(), retryBaseDelayMs = 0)
            processor.processText("Read **Kotlin** [docs](https://kotlinlang.org) [1].").toList()

            assertEquals(listOf("Read Kotlin docs."), synthesizedTexts.toList())
        }
    }
}
