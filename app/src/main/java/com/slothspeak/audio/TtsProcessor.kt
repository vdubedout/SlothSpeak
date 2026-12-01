package com.slothspeak.audio

import android.util.Log
import com.slothspeak.api.ApiException
import com.slothspeak.util.TextChunker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Progressive TTS producer: splits an answer into chunks and emits audio files
 * as soon as each chunk is ready, so playback can start after the first chunk
 * instead of waiting for the whole answer.
 *
 * Event order guarantees:
 * - [TtsEvent.Started] comes first with the planned chunk count (0 for blank text).
 * - [TtsEvent.ChunkReady] indices are strictly increasing; a chunk is emitted only
 *   after every lower index has been emitted, so a consumer can play in order.
 * - [TtsEvent.Completed] is terminal and carries all files in order.
 * - A failure is thrown out of `collect` after every lower (already finished) chunk
 *   has been emitted; higher chunks are cancelled by structured concurrency.
 */
sealed interface TtsEvent {
    /** Synthesis plan is known. [totalChunks] is 0 when the text is blank. */
    data class Started(val totalChunks: Int, val totalChars: Int) : TtsEvent

    /**
     * Chunk [index] is on disk. [files] normally has one entry; a token-limit
     * split produces 2+ entries that must be appended together.
     */
    data class ChunkReady(val index: Int, val totalChunks: Int, val files: List<File>) : TtsEvent

    /** Terminal success with the flat, ordered list of every file. */
    data class Completed(val files: List<File>) : TtsEvent
}

class TtsProcessor(
    private val synthesizer: TtsSynthesizer,
    private val audioDir: File,
    private val instructions: String? = null,  // only used by openai provider
    internal val retryBaseDelayMs: Long = 2000L // injectable for fast unit tests
) {

    private val _progress = MutableStateFlow(TtsProgress())
    val progress: StateFlow<TtsProgress> = _progress

    data class TtsProgress(
        val totalChunks: Int = 0,
        val completedChunks: Int = 0,
        val isComplete: Boolean = false,
        val error: String? = null,
        val statusMessage: String = ""
    )

    /**
     * Synthesizes [text] chunk by chunk, emitting [TtsEvent]s as audio becomes
     * ready. Chunk 0 is always synthesized alone and emitted before any other
     * chunk starts. Later chunks run serially for on-device engines
     * ([TtsSynthesizer.serialSynthesis]) or up to [MAX_CONCURRENT_REQUESTS] in
     * parallel (emitted strictly in order) for cloud engines.
     *
     * Failure (after [MAX_RETRIES] per chunk) throws the original exception out
     * of the collect — but only after every lower finished chunk has been
     * delivered to the collector (rendezvous hand-off: a sent event is a
     * received event), so consumers can drain what is ready before the error.
     */
    fun processText(text: String): Flow<TtsEvent> = flow {
        // Rendezvous channel: every send is a synchronous hand-off to the loop
        // below, whose emit only returns after the collector has processed the
        // event. A producer failure therefore surfaces strictly after all lower
        // finished chunks have been delivered (drain-then-error).
        val events = Channel<TtsEvent>(Channel.RENDEZVOUS)
        coroutineScope {
            val producer = launch { produceInto(events, text) }
            try {
                for (event in events) emit(event)
            } finally {
                // Collector gone (cancel/stop) → stop synthesizing immediately.
                producer.cancel()
            }
        }
    }

    /**
     * The producer half of [processText]: plans, synthesizes and sends events.
     * Always terminates the channel: close() on success, close(cause) on failure.
     * A real failure is NOT rethrown: failing this scope would cancel the drain
     * loop and drop an already-handed-off event. Closing the channel with the
     * cause makes the drain loop deliver the original exception itself, after
     * every event it has already received.
     */
    private suspend fun produceInto(events: SendChannel<TtsEvent>, text: String) {
        try {
            produceChunks(events, text)
            events.close()
        } catch (e: CancellationException) {
            events.close(e)
            throw e
        } catch (e: Throwable) {
            events.close(e)
        }
    }

    private suspend fun produceChunks(events: SendChannel<TtsEvent>, text: String) {
        val chunks = TextChunker.chunkTextProgressive(text, synthesizer.chunkProfile)
        val totalChunks = chunks.size
        val totalChars = text.length
        val serial = synthesizer.serialSynthesis

        Log.i(
            TAG,
            "TTS plan chunks=$totalChunks chars=$totalChars " +
                "first=${synthesizer.chunkProfile.effectiveFirstChunkChars} " +
                "max=${synthesizer.chunkProfile.maxChunkChars} serial=$serial"
        )
        _progress.value = TtsProgress(
            totalChunks = totalChunks,
            statusMessage = "Splitting text: $totalChunks chunks ($totalChars chars)"
        )

        events.send(TtsEvent.Started(totalChunks, totalChars))

        if (totalChunks == 0) {
            _progress.value = _progress.value.copy(isComplete = true)
            events.send(TtsEvent.Completed(emptyList()))
            return
        }

        if (!audioDir.exists()) {
            audioDir.mkdirs()
        }

        val startTime = System.currentTimeMillis()
        val stateLock = Any()
        var completedCount = 0
        val filesByChunk = arrayOfNulls<List<File>>(totalChunks)

        /** Synthesizes chunk [index] and updates progress. Returns its file(s). */
        suspend fun synthesizeChunk(index: Int): List<File> {
            val chunk = chunks[index]
            val chunkNum = index + 1
            val chunkChars = chunk.length
            val baseName = "chunk_${String.format("%03d", index)}"
            val chunkLabel = "chunk $chunkNum/$totalChunks"
            val chunkStart = System.currentTimeMillis()

            synchronized(stateLock) {
                _progress.value = _progress.value.copy(
                    statusMessage = "Sending chunk $chunkNum/$totalChunks ($chunkChars chars)..."
                )
            }

            val resultFiles = processSingleChunk(
                text = chunk,
                baseName = baseName,
                chunkLabel = chunkLabel,
                depth = 0
            )

            val elapsed = System.currentTimeMillis() - chunkStart

            synchronized(stateLock) {
                completedCount++
                filesByChunk[index] = resultFiles
                val totalElapsed = (System.currentTimeMillis() - startTime) / 1000
                val statusDetail = if (resultFiles.size > 1) {
                    "Chunk $chunkNum done (split into ${resultFiles.size} parts, ${elapsed / 1000}s). "
                } else {
                    val fileSize = resultFiles.first().length() / 1024
                    "Chunk $chunkNum done (${elapsed / 1000}s, ${fileSize}KB). "
                }
                _progress.value = _progress.value.copy(
                    completedChunks = completedCount,
                    statusMessage = "$statusDetail$completedCount/$totalChunks complete [${totalElapsed}s total]"
                )
            }

            Log.i(TAG, "TTS $chunkLabel done (+${elapsed}ms since chunk start)")
            return resultFiles
        }

        // In-order emission chain: [emittedChain][i] completes once chunk i's
        // event has been handed off to the collector.
        val emittedChain = Array(totalChunks) { CompletableDeferred<Unit>() }

        // Phase 1: chunk 0 alone on every engine, so an auth/quota error surfaces
        // before any other request is fired and playback can start at once.
        val chunk0Files = synthesizeChunk(0)
        events.send(TtsEvent.ChunkReady(0, totalChunks, chunk0Files))
        emittedChain[0].complete(Unit)

        // Phase 2: remaining chunks, each handed off strictly after its predecessor.
        if (serial) {
            for (i in 1 until totalChunks) {
                val files = synthesizeChunk(i)
                events.send(TtsEvent.ChunkReady(i, totalChunks, files))
                emittedChain[i].complete(Unit)
            }
        } else {
            coroutineScope {
                val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS)
                for (i in 1 until totalChunks) {
                    launch {
                        // The permit is released before awaiting the gate, so a slow
                        // emission never blocks a free synthesis slot.
                        val result = runCatching {
                            semaphore.withPermit { synthesizeChunk(i) }
                        }
                        // Wait for every lower chunk to be emitted, then hand off
                        // in order. A failed chunk rethrows here — after all lower
                        // chunks have been delivered — so the scope cancels the
                        // higher ones with the original failure.
                        emittedChain[i - 1].await()
                        val files = result.getOrThrow()
                        events.send(TtsEvent.ChunkReady(i, totalChunks, files))
                        emittedChain[i].complete(Unit)
                    }
                }
            }
        }

        val files = filesByChunk.map { requireNotNull(it) { "chunk files missing" } }.flatten()
        val totalElapsed = (System.currentTimeMillis() - startTime) / 1000
        Log.i(TAG, "TTS complete: $totalChunks chunks in ${totalElapsed}s")
        _progress.value = _progress.value.copy(
            isComplete = true,
            statusMessage = "All $totalChunks chunks generated in ${totalElapsed}s"
        )
        events.send(TtsEvent.Completed(files))
    }

    /**
     * Process a single piece of text into TTS audio file(s).
     * Handles retry with backoff for transient errors, and recursive splitting
     * for token limit errors. Returns one file normally, or multiple files if
     * the text had to be split.
     */
    private suspend fun processSingleChunk(
        text: String,
        baseName: String,
        chunkLabel: String,
        depth: Int
    ): List<File> {
        val outputFile = File(audioDir, "$baseName.mp3")
        var lastException: Exception? = null

        for (attempt in 1..MAX_RETRIES) {
            try {
                if (attempt > 1) {
                    val backoffMs = retryBaseDelayMs * (1L shl (attempt - 2))
                    Log.w(TAG, "TTS $chunkLabel: retry $attempt after ${backoffMs}ms")
                    delay(backoffMs)
                }

                val activeJob = coroutineContext[Job]
                synthesizer.synthesize(
                    text,
                    outputFile,
                    instructions,
                    shouldContinue = { activeJob?.isActive != false }
                )

                if (!outputFile.exists() || outputFile.length() == 0L) {
                    throw ApiException("TTS produced empty audio file", 0, false)
                }

                val fileSize = outputFile.length() / 1024
                Log.i(TAG, "TTS $chunkLabel done: ${fileSize}KB (depth=$depth)")

                return listOf(outputFile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = e
                // A failed or partial output must never look like a finished chunk.
                outputFile.delete()
                Log.e(TAG, "TTS $chunkLabel attempt $attempt failed: ${e.message}")

                if (isTokenLimitError(e)) {
                    if (depth >= MAX_SPLIT_DEPTH) {
                        Log.e(TAG, "TTS $chunkLabel: token limit at max split depth $depth, giving up")
                        throw e
                    }

                    val halves = TextChunker.splitInHalf(text)
                    Log.i(TAG, "TTS $chunkLabel: token limit hit, splitting into ${halves.size} sub-chunks " +
                            "(${halves.map { it.length }} chars, depth=${depth + 1})")

                    return halves.flatMapIndexed { subIndex, subChunk ->
                        processSingleChunk(
                            text = subChunk,
                            baseName = "${baseName}_$subIndex",
                            chunkLabel = "${chunkLabel}_$subIndex",
                            depth = depth + 1
                        )
                    }
                }

                if (attempt == MAX_RETRIES) {
                    Log.e(TAG, "TTS $chunkLabel: all $MAX_RETRIES attempts failed")
                }
            }
        }

        throw lastException!!
    }

    fun reset() {
        _progress.value = TtsProgress()
    }

    private fun isTokenLimitError(e: Exception): Boolean {
        val message = e.message ?: return false
        return message.contains("maximum input limit", ignoreCase = true)
    }

    companion object {
        private const val TAG = "TtsProcessor"
        const val MAX_CONCURRENT_REQUESTS = 3
        private const val MAX_RETRIES = 3
        private const val MAX_SPLIT_DEPTH = 3
    }
}
