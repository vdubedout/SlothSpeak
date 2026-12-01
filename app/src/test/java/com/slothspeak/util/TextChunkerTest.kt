package com.slothspeak.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextChunkerTest {

    @Test
    fun chunkText_withinDefaultLimit_returnsSingleChunk() {
        val text = "A".repeat(TextChunker.DEFAULT_MAX_CHUNK_SIZE)
        val chunks = TextChunker.chunkText(text)
        assertEquals(1, chunks.size)
        assertEquals(text, chunks.single())
    }

    @Test
    fun chunkText_withCustomLimit_respectsMaxChunkSizeAndSentenceBoundaries() {
        val sentence1 = "First sentence ends cleanly."
        val sentence2 = "Second sentence also ends cleanly."
        val sentence3 = "Third sentence completes the text."
        val fullText = "$sentence1 $sentence2 $sentence3"

        val chunks = TextChunker.chunkText(fullText, maxChunkSize = 65)

        assertTrue("Expected multiple chunks, got ${chunks.size}", chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 65 })
        assertEquals("$sentence1 $sentence2", chunks[0])
        assertEquals(sentence3, chunks[1])
    }

    @Test
    fun chunkText_closingQuoteAtExactBoundary_neverExceedsLimit() {
        val text = "He said \"hello.\" Next sentence follows here."
        // "He said \"hello.\"" is 16 chars (closing quote at index 15)
        val exactFit = TextChunker.chunkText(text, maxChunkSize = 16)
        assertEquals(
            listOf("He said \"hello.\"", "Next sentence", "follows here."),
            exactFit
        )

        // At 15 chars the closing quote would exceed the limit, so it stays out of chunk 0
        val quoteOverflow = TextChunker.chunkText(text, maxChunkSize = 15)
        assertEquals(
            listOf("He said \"hello.", "\" Next", "sentence", "follows here."),
            quoteOverflow
        )
    }

    @Test
    fun chunkText_withoutSpacesOrPunctuation_hardCutsAtCustomLimit() {
        val text = "x".repeat(250)
        val chunks = TextChunker.chunkText(text, maxChunkSize = 100)

        assertEquals(3, chunks.size)
        assertEquals(100, chunks[0].length)
        assertEquals(100, chunks[1].length)
        assertEquals(50, chunks[2].length)
    }

    @Test(expected = IllegalArgumentException::class)
    fun chunkText_nonPositiveLimit_throws() {
        TextChunker.chunkText("hello", maxChunkSize = 0)
    }

    // ---- progressive chunking ----

    private val piperProfile = ChunkProfile(maxChunkChars = 1500, firstChunkChars = 180)

    @Test
    fun progressive_shortText_returnsSingleChunk() {
        val text = "Just a short answer."
        assertEquals(listOf(text), TextChunker.chunkTextProgressive(text, piperProfile))
        // Identical to legacy behaviour for short answers
        assertEquals(TextChunker.chunkText(text), TextChunker.chunkTextProgressive(text, piperProfile))
    }

    @Test
    fun progressive_blankText_returnsEmptyList() {
        assertEquals(emptyList<String>(), TextChunker.chunkTextProgressive("   ", piperProfile))
    }

    @Test
    fun progressive_firstChunk_endsOnSentenceWithinBudget() {
        val text = (1..40).joinToString(" ") { "Sentence number $it ends here." }
        val chunks = TextChunker.chunkTextProgressive(text, ChunkProfile(1500, 200))
        assertTrue("Expected >1 chunk, got ${chunks.size}", chunks.size > 1)
        val first = chunks.first()
        assertTrue("First chunk too long: ${first.length}", first.length <= 200)
        // Must end on a sentence (possibly followed by closers)
        assertTrue("First chunk must end on a sentence end: '$first'", first.last() == '.')
    }

    @Test
    fun progressive_overLongFirstSentence_isFinishedRatherThanCut() {
        // An opening sentence ending within (first, first + first/2] is finished
        // rather than cut mid-sentence.
        val profile = ChunkProfile(1500, 120)
        val openingSentence = "A".repeat(139) + "." // ends at index 140, exclusive end 141
        val text = "$openingSentence Second sentence follows here. Third one ends the answer."
        val chunks = TextChunker.chunkTextProgressive(text, profile)
        val first = chunks.first()
        assertTrue(
            "First chunk must finish the over-long opening sentence, was length ${first.length}",
            first == openingSentence
        )
        assertTrue(
            "First chunk extended beyond first + first/2: ${first.length}",
            first.length <= 120 + 120 / 2
        )
    }

    @Test
    fun progressive_reallyHugeFirstSentence_fallsBackToWordCut() {
        // A first sentence far beyond first + first/2 cannot be finished; the cut
        // falls back to the last word boundary at or before the budget.
        val words = (1..120).joinToString(" ") { "word$it" }
        val text = "$words. Short follow-up. Another short one here."
        val profile = ChunkProfile(1500, 120)
        val chunks = TextChunker.chunkTextProgressive(text, profile)
        val first = chunks.first()
        assertTrue(
            "Fallback cut must respect the first-chunk budget: ${first.length}",
            first.length <= 120
        )
        assertTrue("First chunk must not be blank", first.isNotBlank())
    }

    @Test
    fun progressive_noPunctuation_hardCutsAtBudgets() {
        val text = "x".repeat(5000)
        val chunks = TextChunker.chunkTextProgressive(text, ChunkProfile(1000, 100))
        assertTrue(chunks.size >= 4)
        assertEquals(100, chunks[0].length)
        assertTrue(chunks.all { it.length <= 1000 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun progressive_closersAreKeptWithTheirSentence() {
        val sentence = "He said \"stop.\""
        val text = (1..30).joinToString(" ") { sentence }
        val chunks = TextChunker.chunkTextProgressive(text, ChunkProfile(1500, 150))
        assertTrue(chunks.size > 1)
        // No chunk may end on an orphaned closer like a dangling opening quote fragment
        assertTrue(
            "First chunk should end with the closer: '${chunks.first().takeLast(6)}'",
            chunks.first().endsWith("stop.\"")
        )
    }

    @Test
    fun progressive_rampSchedule_growsThenClampsToMax() {
        val text = (1..400).joinToString(" ") { "Sentence $it has a few words of padding text." }
        val chunks = TextChunker.chunkTextProgressive(text, ChunkProfile(4096, 300))
        assertTrue("Expected >=4 chunks, got ${chunks.size}", chunks.size >= 4)
        // Sizes are non-decreasing until the final chunk (a small tail may be merged)
        for (i in 1 until chunks.size - 1) {
            assertTrue(
                "Chunk sizes must not shrink mid-stream: ${chunks.map { it.length }}",
                chunks[i].length >= chunks[i - 1].length
            )
        }
        // The ramp reaches maxChunkChars
        assertTrue(
            "Expected a chunk near the 4096 cap, sizes ${chunks.map { it.length }}",
            chunks.any { it.length > 2000 }
        )
    }

    @Test
    fun progressive_smallTail_mergedIntoLastChunk() {
        val text = (1..60).joinToString(" ") { "Sentence $it here." }
        val profile = ChunkProfile(200, 50)
        val chunks = TextChunker.chunkTextProgressive(text, profile)
        assertTrue(chunks.size >= 2)
        // No tiny orphan tail: the last chunk either holds the small remainder merged
        // into a full-budget chunk, or is the remainder itself when it fits the merge rule.
        assertTrue(
            "Last chunk must not be a tiny orphan: sizes ${chunks.map { it.length }}",
            chunks.last().length > profile.maxChunkChars / 5 || chunks.size == 2
        )
    }

    @Test
    fun progressive_firstChunkChars_coercedToMax() {
        val profile = ChunkProfile(maxChunkChars = 50, firstChunkChars = 10_000)
        assertEquals(50, profile.effectiveFirstChunkChars)
        val text = (1..20).joinToString(" ") { "Sentence $it here." }
        val chunks = TextChunker.chunkTextProgressive(text, profile)
        assertTrue(chunks.all { it.length <= 50 })
    }

    @Test
    fun progressive_firstChunkChars_minimumOne() {
        val profile = ChunkProfile(maxChunkChars = 100, firstChunkChars = 0)
        assertEquals(1, profile.effectiveFirstChunkChars)
    }

    @Test
    fun progressive_profile_rejectsInvalidArguments() {
        try {
            ChunkProfile(maxChunkChars = 0, firstChunkChars = 10)
            throw AssertionError("maxChunkChars=0 must throw")
        } catch (_: IllegalArgumentException) {
        }
        try {
            ChunkProfile(maxChunkChars = 100, firstChunkChars = 10, rampFactor = 0.5)
            throw AssertionError("rampFactor<1 must throw")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun progressive_invariants_holdForAllEngineProfiles() {
        val profiles = listOf(
            "cloud" to ChunkProfile(4096, 300),
            "system" to ChunkProfile(3000, 240),
            "piper" to ChunkProfile(1500, 180)
        )
        val sentences = (1..2500).joinToString(" ") { "Sentence number $it carries a moderate amount of text." }
        for ((label, profile) in profiles) {
            for (length in listOf(0, 1, 50, 179, 180, 181, 500, 4000, 15_000, 60_000)) {
                val text = sentences.take(length.coerceAtMost(sentences.length))
                if (text.isBlank()) continue
                val chunks = TextChunker.chunkTextProgressive(text, profile)
                assertTrue("$label len=$length: no chunks", chunks.isNotEmpty())
                assertTrue(
                    "$label len=$length: every chunk <= max",
                    chunks.all { it.length <= profile.maxChunkChars }
                )
                assertTrue(
                    "$label len=$length: no blank chunks",
                    chunks.all { it.isNotBlank() }
                )
                assertTrue(
                    "$label len=$length: all non-whitespace content preserved",
                    chunks.joinToString("") == text ||
                        chunks.joinToString("").filterNot { it.isWhitespace() } ==
                        text.filterNot { it.isWhitespace() }
                )
                // Sizes non-decreasing until the (merged) tail
                for (i in 1 until chunks.size - 1) {
                    assertTrue(
                        "$label len=$length: sizes shrink mid-stream ${chunks.map { it.length }}",
                        chunks[i].length >= chunks[i - 1].length
                    )
                }
                // First chunk is short enough to start playback quickly
                assertTrue(
                    "$label len=$length: first chunk ${chunks[0].length} exceeds budget",
                    chunks[0].length <= maxOf(profile.firstChunkChars, profile.maxChunkChars / 2)
                )
            }
        }
    }

    @Test
    fun splitInHalf_shortUnspacedText_doesNotThrow() {
        val halves = TextChunker.splitInHalf("abcdefghij")
        assertTrue(halves.isNotEmpty())
        assertEquals("abcdefghij", halves.joinToString(""))
    }
}
