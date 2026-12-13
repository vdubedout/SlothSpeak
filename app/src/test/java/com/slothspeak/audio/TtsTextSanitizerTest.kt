package com.slothspeak.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsTextSanitizerTest {

    @Test
    fun plainProse_passesThroughUnchanged() {
        val plain = "Photosynthesis converts sunlight into chemical energy. " +
            "It's essential for life on Earth, including my_favorite_plant.\n\n" +
            "Consider the equation 5 * 3 * 2 = 30 and \"quoted text.\""
        assertEquals(plain, TtsTextSanitizer.sanitize(plain))
    }

    @Test
    fun fencedCodeBlocks_areStrippedCleanly() {
        val input = """
            Here is an example:

            ```kotlin
            fun greet(name: String) {
                println("Hello, ${'$'}name")
            }
            ```

            That function prints a greeting.
        """.trimIndent()

        assertEquals(
            "Here is an example:\n\nThat function prints a greeting.",
            TtsTextSanitizer.sanitize(input)
        )
    }

    @Test
    fun tildeAndInlineFences_areStrippedCleanly() {
        val input = "Before:\n~~~python\nprint('hi')\n~~~\nAnd inline ```val x = 1``` after."
        assertEquals("Before:\n\nAnd inline after.", TtsTextSanitizer.sanitize(input))
    }

    @Test
    fun inlineCodeBackticks_keepSpokenIdentifier() {
        val input = "Call `fetchData()` and check ``TtsTextSanitizer`` for details."
        assertEquals(
            "Call fetchData() and check TtsTextSanitizer for details.",
            TtsTextSanitizer.sanitize(input)
        )
    }

    @Test
    fun markdownImages_areStrippedCompletely() {
        val input = "See the diagram ![architecture diagram](https://example.com/arch.png) below."
        assertEquals("See the diagram below.", TtsTextSanitizer.sanitize(input))

        val linkedImage = "Click [![logo](https://example.com/logo.png)](https://example.com) now."
        assertEquals("Click now.", TtsTextSanitizer.sanitize(linkedImage))
    }

    @Test
    fun markdownLinks_keepLabelAndStripUrl() {
        val input = "Read [Kotlin Coroutines](https://kotlinlang.org/docs/coroutines-overview.html) " +
            "and [Wikipedia](https://en.wikipedia.org/wiki/Coroutine_(computer_science))."
        assertEquals(
            "Read Kotlin Coroutines and Wikipedia.",
            TtsTextSanitizer.sanitize(input)
        )
    }

    @Test
    fun bareAndParenthesizedUrls_areStrippedCleanly() {
        val input = "Check https://example.com/docs?q=1 for info (https://backup.example.com). " +
            "Also visit http://legacy.example.org or www.example.net/page."
        assertEquals(
            "Check for info. Also visit or.",
            TtsTextSanitizer.sanitize(input)
        )
    }

    @Test
    fun numericCitations_areStrippedWithoutEatingSurroundingWords() {
        val input = "Water boils at 100 degrees Celsius [1]. " +
            "Multiple studies [2][3] and reviews [4, 5] confirm this [6-8]."
        assertEquals(
            "Water boils at 100 degrees Celsius. " +
                "Multiple studies and reviews confirm this.",
            TtsTextSanitizer.sanitize(input)
        )
    }

    @Test
    fun headingsBoldItalicStrikethroughListsBlockquotesAndTables_areSanitized() {
        val input = """
            ## Summary
            > Important note with **bold**, *italic*, __also bold__, _also italic_, and ~~old~~ text.
            - First item with `snake_case_name`
            * Second item
            + [x] Completed task

            ---

            | Language | Typing |
            | --- | --- |
            | Kotlin | Static |
            | Python | Dynamic |
        """.trimIndent()

        val expected = """
            Summary
            Important note with bold, italic, also bold, also italic, and old text.
            First item with snake_case_name
            Second item
            Completed task

            Language, Typing
            Kotlin, Static
            Python, Dynamic
        """.trimIndent()

        assertEquals(expected, TtsTextSanitizer.sanitize(input))
    }

    @Test
    fun contentSanitizingToBlank_returnsEmptyString() {
        assertEquals("", TtsTextSanitizer.sanitize("   \n\t  "))
        assertEquals("", TtsTextSanitizer.sanitize("```kotlin\nval x = 1\n```"))
        assertEquals("", TtsTextSanitizer.sanitize("![alt](https://example.com/a.png)"))
        assertEquals("", TtsTextSanitizer.sanitize("https://example.com/only-a-url"))
        assertEquals("", TtsTextSanitizer.sanitize("[1][2]"))
    }
}
