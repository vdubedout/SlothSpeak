package com.slothspeak.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks in that [SpeechTextCleaner] strips the markdown constructs LLMs emit
 * before text reaches TTS (issue #25: markdown formatting on LLM responses).
 */
class SpeechTextCleanerTest {

    @Test
    fun cleanForSpeech_plainText_unchanged() {
        assertEquals(
            "Just a normal sentence.",
            SpeechTextCleaner.cleanForSpeech("Just a normal sentence.")
        )
    }

    @Test
    fun cleanForSpeech_boldAndItalic_markersStripped() {
        assertEquals(
            "This is bold and italic text.",
            SpeechTextCleaner.cleanForSpeech("This is **bold** and *italic* text.")
        )
    }

    @Test
    fun cleanForSpeech_headers_markersStrippedTextKept() {
        assertEquals(
            "Summary\nHere",
            SpeechTextCleaner.cleanForSpeech("# Summary\nHere")
        )
    }

    @Test
    fun cleanForSpeech_links_labelKeptUrlDropped() {
        assertEquals(
            "see docs for more",
            SpeechTextCleaner.cleanForSpeech("see [docs](https://example.com) for more")
        )
    }

    @Test
    fun cleanForSpeech_bareUrls_dropped() {
        assertEquals(
            "visit  now",
            SpeechTextCleaner.cleanForSpeech("visit https://example.com now")
        )
    }

    @Test
    fun cleanForSpeech_tableRows_dropped() {
        assertEquals(
            "Key facts:",
            SpeechTextCleaner.cleanForSpeech("Key facts:\n| A | B |\n| --- | --- |\n| 1 | 2 |")
        )
    }

    @Test
    fun cleanForSpeech_horizontalRules_dropped() {
        assertEquals(
            "before\n\nafter",
            SpeechTextCleaner.cleanForSpeech("before\n---\nafter")
        )
    }

    @Test
    fun cleanForSpeech_inlineCitations_dropped() {
        assertEquals(
            "Paris is the capital.",
            SpeechTextCleaner.cleanForSpeech("Paris is the capital. [cite: 1]")
        )
    }

    @Test
    fun cleanForSpeech_sourcesSection_dropped() {
        assertEquals(
            "Paris is the capital.",
            SpeechTextCleaner.cleanForSpeech("Paris is the capital.\n\n**Sources:**\n[1] Example (https://x.com)")
        )
    }

    @Test
    fun cleanForSpeech_snakeCaseIdentifiers_kept() {
        assertEquals(
            "use my_var_name here",
            SpeechTextCleaner.cleanForSpeech("use my_var_name here")
        )
    }

    @Test
    fun cleanForSpeech_fencedCodeBlocks_headerMarkerOnlyStripped() {
        // The cleaner strips header/bold/italic markers; fenced blocks are not
        // its concern (answers with code are rare in voice mode) — but cleaning
        // must never throw on them.
        val result = SpeechTextCleaner.cleanForSpeech("```kotlin\nfun main() {}\n```")
        assertEquals(false, result.isEmpty())
    }

    @Test
    fun cleanForSpeech_malformedMarkdown_neverThrows() {
        val weird = "**unclosed *italic `code [link](https://x\n> quote\n- item\n| tbl |"
        SpeechTextCleaner.cleanForSpeech(weird) // must not throw
    }
}
