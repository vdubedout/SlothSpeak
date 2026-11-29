package com.slothspeak.util

/**
 * Chunking schedule for progressive TTS playback.
 *
 * - [maxChunkChars] is the engine's hard per-call limit; no chunk ever exceeds it.
 * - [firstChunkChars] is the budget for the first chunk, so playback can start after
 *   one short synthesis instead of waiting for the whole answer.
 * - [rampFactor] is how fast the budget of every following chunk grows
 *   (`ceil(previous * rampFactor)`) until [maxChunkChars] is reached. With 2.0 the
 *   schedule is e.g. 300, 600, 1200, 2400, 4096, 4096…
 *
 * A ramp of 2.0 keeps playback stall-free whenever the engine synthesizes at least
 * twice as fast as real time at the chosen playback speed; otherwise the player
 * buffers cleanly until the next chunk arrives.
 */
data class ChunkProfile(
    val maxChunkChars: Int,
    val firstChunkChars: Int,
    val rampFactor: Double = 2.0
) {
    init {
        require(maxChunkChars > 0) { "maxChunkChars must be positive, was $maxChunkChars" }
        require(rampFactor >= 1.0) { "rampFactor must be at least 1.0, was $rampFactor" }
    }

    /** The first-chunk budget clamped to what the engine accepts (always at least 1). */
    val effectiveFirstChunkChars: Int
        get() = firstChunkChars.coerceIn(1, maxChunkChars)
}

object TextChunker {

    const val DEFAULT_MAX_CHUNK_SIZE = 4096
    private const val MIN_SEARCH_RANGE = 500

    /** Shortest first chunk worth cutting at a sentence end (below this, prefer a word cut near the budget). */
    private const val MIN_FIRST_CHUNK_CHARS = 80

    private val SENTENCE_ENDINGS = setOf('.', '!', '?')

    /** Sentence punctuation understood by the progressive splitter, including the CJK full stops. */
    private val PROGRESSIVE_SENTENCE_ENDINGS = setOf('.', '!', '?', '。', '！', '？')

    /** Characters that belong to the sentence they follow (`stop."` / `(really!)`). */
    private val SENTENCE_CLOSERS = setOf('"', '”', '’', '\'', ')', ']')

    private val WHITESPACE_CUT = setOf(' ', '\n', '\t', '\r')

    fun chunkText(text: String, maxChunkSize: Int = DEFAULT_MAX_CHUNK_SIZE): List<String> {
        require(maxChunkSize > 0) { "maxChunkSize must be positive, was $maxChunkSize" }
        if (text.length <= maxChunkSize) {
            return listOf(text)
        }

        val chunks = mutableListOf<String>()
        var remaining = text

        while (remaining.isNotEmpty()) {
            if (remaining.length <= maxChunkSize) {
                chunks.add(remaining)
                break
            }

            val boundary = findSplitPoint(remaining, maxChunkSize)
            chunks.add(remaining.substring(0, boundary).trimEnd())
            remaining = remaining.substring(boundary).trimStart()
        }

        return chunks.filter { it.isNotBlank() }
    }

    /**
     * Splits [text] for progressive playback along [profile].
     *
     * Chunk 0 is cut at the first of: the last sentence end with
     * `80 <= end <= firstChunkChars`; the last paragraph break in that range; the
     * first sentence end in `(firstChunkChars, firstChunkChars * 1.5]` (an opening
     * sentence longer than the budget is finished rather than cut); the last word
     * boundary at or before the budget; a hard cut at the budget.
     *
     * Every later chunk gets `min(maxChunkChars, ceil(previous * rampFactor))` as its
     * budget, cut with the same sentence > paragraph > word > hard-cut search, never
     * shorter than the chunk before it, and a small tail (≤ `maxChunkChars / 5` beyond
     * the budget) is merged into it. Blank chunks are dropped; non-whitespace content
     * is preserved exactly.
     */
    fun chunkTextProgressive(text: String, profile: ChunkProfile): List<String> {
        val max = profile.maxChunkChars
        val first = profile.effectiveFirstChunkChars
        if (text.length <= first) {
            return if (text.isBlank()) emptyList() else listOf(text)
        }

        val chunks = mutableListOf<String>()
        var remaining = text
        var previousLength = 0
        while (remaining.isNotEmpty()) {
            val length = remaining.length
            val limit = if (chunks.isEmpty()) {
                firstChunkCut(remaining, first, max)
            } else {
                val budget = minOf(max, Math.ceil(previousLength * profile.rampFactor).toInt())
                when {
                    length <= budget -> length
                    length - budget <= max / 5 -> minOf(max, length)
                    else -> findProgressiveSplit(remaining, previousLength, budget)
                }
            }
            val chunk = remaining.substring(0, limit).trimEnd()
            remaining = remaining.substring(limit).trimStart()
            if (chunk.isNotBlank()) {
                chunks += chunk
                previousLength = chunk.length
            }
        }
        return chunks
    }

    fun splitInHalf(text: String): List<String> {
        val midpoint = text.length / 2
        val boundary = findSplitPoint(text, midpoint + MIN_SEARCH_RANGE)
        val first = text.substring(0, boundary).trimEnd()
        val second = text.substring(boundary).trimStart()
        return listOf(first, second).filter { it.isNotBlank() }
    }

    private fun findSplitPoint(text: String, maxLength: Int): Int {
        val effectiveMax = maxLength.coerceAtMost(text.length)
        // Search backward from the max length for a sentence boundary
        val searchStart = (effectiveMax - MIN_SEARCH_RANGE).coerceAtLeast(0)

        for (i in effectiveMax - 1 downTo searchStart) {
            val char = text[i]
            if (char in SENTENCE_ENDINGS) {
                // Check for closing quotes after the punctuation without exceeding effectiveMax
                val nextIdx = i + 1
                if (nextIdx < text.length && text[nextIdx] == '"' && nextIdx + 1 <= effectiveMax) {
                    return nextIdx + 1
                }
                return nextIdx
            }
        }

        // No sentence boundary found - fall back to last space
        for (i in effectiveMax - 1 downTo searchStart) {
            if (text[i] == ' ') {
                return i + 1
            }
        }

        // No space found either - hard cut at max length
        return effectiveMax.coerceAtLeast(1)
    }

    // ---- progressive splitting helpers ----

    /** Cut index for the very first chunk (see [chunkTextProgressive]). */
    private fun firstChunkCut(text: String, first: Int, max: Int): Int {
        val floor = MIN_FIRST_CHUNK_CHARS.coerceAtMost(first)
        lastSentenceEnd(text, floor, first)?.let { return it }
        lastParagraphBreak(text, floor, first)?.let { return it }
        // An opening sentence longer than the budget is finished rather than cut mid-sentence.
        val extended = minOf(text.length, first + first / 2).coerceAtMost(max)
        firstSentenceEnd(text, first + 1, extended)?.let { return it }
        lastWordBoundary(text, 1, first)?.let { return it }
        return first
    }

    /** Cut index for a later chunk: sentence end > paragraph break > word boundary > hard cut, all within `[lo, hi]`. */
    private fun findProgressiveSplit(text: String, lo: Int, hi: Int): Int {
        lastSentenceEnd(text, lo, hi)?.let { return it }
        lastParagraphBreak(text, lo, hi)?.let { return it }
        lastWordBoundary(text, lo.coerceAtLeast(1), hi)?.let { return it }
        return hi.coerceIn(1, text.length)
    }

    /**
     * Exclusive end of the last sentence end whose end (punctuation run plus closers)
     * lies within `[from, to]`, or null. A punctuation mark whose closers would push
     * the end past [to] is skipped so a closing quote is never split from its sentence.
     */
    private fun lastSentenceEnd(text: String, from: Int, to: Int): Int? {
        // A punctuation mark one below `from` may still end inside the range once its closers are counted.
        var i = minOf(to, text.length) - 1
        val lowest = (from - 1).coerceAtLeast(0)
        while (i >= lowest) {
            if (text[i] in PROGRESSIVE_SENTENCE_ENDINGS) {
                val end = sentenceEndAfter(text, i)
                if (end in from..to) return end
            }
            i--
        }
        return null
    }

    /** Exclusive end of the first sentence end whose end lies within `[from, to]`, or null. */
    private fun firstSentenceEnd(text: String, from: Int, to: Int): Int? {
        var i = (from - 1).coerceAtLeast(0)
        val highest = minOf(to, text.length)
        while (i < highest) {
            if (text[i] in PROGRESSIVE_SENTENCE_ENDINGS) {
                val end = sentenceEndAfter(text, i)
                if (end >= from && end <= to) return end
                if (end > to) return null
            }
            i++
        }
        return null
    }

    /** Index just past a sentence's punctuation run (`...`, `?!`) and any closers (`"`, `)`) starting at [index]. */
    private fun sentenceEndAfter(text: String, index: Int): Int {
        var j = index + 1
        while (j < text.length && text[j] in PROGRESSIVE_SENTENCE_ENDINGS) j++
        while (j < text.length && text[j] in SENTENCE_CLOSERS) j++
        return j
    }

    /** Index of the last blank line (`\n\n` / `\r\n\r\n`) that starts at or after [from] and at or before [to], or null. */
    private fun lastParagraphBreak(text: String, from: Int, to: Int): Int? {
        var i = minOf(to, text.length - 1)
        val lowest = from.coerceAtLeast(1)
        while (i >= lowest) {
            if (isParagraphBreak(text, i)) return i
            i--
        }
        return null
    }

    private fun isParagraphBreak(text: String, index: Int): Boolean {
        if (text[index] != '\n') return false
        var j = index + 1
        if (j < text.length && text[j] == '\r') j++
        return j < text.length && text[j] == '\n'
    }

    /** Index of the last word boundary (the whitespace itself, which the cut excludes) within `[from, to)`, or null. */
    private fun lastWordBoundary(text: String, from: Int, to: Int): Int? {
        var i = minOf(to, text.length) - 1
        val lowest = from.coerceAtLeast(1)
        while (i >= lowest) {
            if (text[i] in WHITESPACE_CUT) return i
            i--
        }
        return null
    }
}
