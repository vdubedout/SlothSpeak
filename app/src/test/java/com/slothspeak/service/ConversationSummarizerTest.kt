package com.slothspeak.service

import com.slothspeak.config.ABOUT_ME_HEADER
import com.slothspeak.config.composeSystemPromptWithUserProfile
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.robolectric.annotation.Config

/**
 * Pure JVM tests for background conversation summarisation (issue #18): prompt construction
 * for new vs follow-up turns, defensive response parsing, failure swallowing and the
 * always-injected "About me" system-prompt helper.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ConversationSummarizerTest {

    private val provider = CompatibleProviderConfig(
        id = "test",
        displayName = "Test",
        baseUrl = "https://example.test/v1/",
        modelId = "test-model"
    )

    private fun pair(question: String, answer: String) = QAPair(
        id = 0,
        conversationId = 1,
        questionText = question,
        answerText = answer,
        responseId = "r",
        model = "m"
    )

    private fun summarizerReturning(response: String) = ConversationSummarizer { _, _, _ -> response }

    // ============================================================
    // Parsing
    // ============================================================

    @Test
    fun parseSummary_acceptsStrictJson() {
        val parsed = ConversationSummarizer.parseSummary(
            """{"summary": "Talked about sloth habitats.", "keywords": "sloth, habitat"}"""
        )

        assertEquals("Talked about sloth habitats.", parsed?.summary)
        assertEquals("sloth, habitat", parsed?.keywords)
    }

    @Test
    fun parseSummary_acceptsJsonWrappedInFencesAndProse() {
        val parsed = ConversationSummarizer.parseSummary(
            "Here is the memory:\n```json\n" +
                """{"summary": "Planned a Kyoto trip", "keywords": ["travel", "japan"]}""" +
                "\n```\nHope that helps."
        )

        assertEquals("Planned a Kyoto trip", parsed?.summary)
        assertEquals("travel, japan", parsed?.keywords)
    }

    @Test
    fun parseSummary_fallsBackToPlainText() {
        val parsed = ConversationSummarizer.parseSummary(
            "The user compared three standing desks.\nKeywords: furniture, ergonomics; desks"
        )

        assertEquals("The user compared three standing desks.", parsed?.summary)
        assertEquals("furniture, ergonomics, desks", parsed?.keywords)
    }

    @Test
    fun parseSummary_malformedJsonFallsBackToTextInsteadOfCrashing() {
        val parsed = ConversationSummarizer.parseSummary(
            """{"summary": "unterminated... keywords: alpha, beta"""
        )

        assertTrue(parsed != null)
        assertTrue(parsed!!.summary.contains("unterminated"))
        assertEquals("alpha, beta", parsed.keywords)
    }

    @Test
    fun parseSummary_blankOrUnusableReturnsNull() {
        assertNull(ConversationSummarizer.parseSummary(null))
        assertNull(ConversationSummarizer.parseSummary(""))
        assertNull(ConversationSummarizer.parseSummary("   \n\t "))
        assertNull(ConversationSummarizer.parseSummary("""{"keywords": "no summary"}"""))
    }

    @Test
    fun parseSummary_capsSummaryAt30WordsAndKeywordsAt6() {
        val long = (1..40).joinToString(" ") { "word$it" }
        val parsed = ConversationSummarizer.parseSummary(
            """{"summary": "$long", "keywords": "a,b,c,d,e,f,g,h"}"""
        )!!

        assertEquals(ConversationSummarizer.MAX_SUMMARY_WORDS, parsed.summary.removeSuffix("…").split(' ').size)
        assertTrue(parsed.summary.endsWith("…"))
        assertEquals("a, b, c, d, e, f", parsed.keywords)
    }

    @Test
    fun normalizeKeywords_deduplicatesAndTrimsHashes() {
        assertEquals(
            "sloth, habitat, nature",
            ConversationSummarizer.normalizeKeywords("#sloth, habitat ; habitat, nature, ,")
        )
    }

    // ============================================================
    // Prompt construction
    // ============================================================

    @Test
    fun buildUserPrompt_newConversationHasNoExistingMemory() {
        val prompt = ConversationSummarizer.buildUserPrompt(
            listOf(pair("Where do sloths live?", "In rainforests."))
        )

        assertTrue(prompt.contains("Rewrite the conversation memory."))
        assertFalse(prompt.contains("Existing summary"))
        assertTrue(prompt.contains("Q1: Where do sloths live?"))
        assertTrue(prompt.contains("A1: In rainforests."))
    }

    @Test
    fun buildUserPrompt_followUpIncludesExistingSummaryAndKeywords() {
        val existing = ConversationMemory(
            conversationId = 1,
            summary = "The user is planning a trip to Japan.",
            keywords = "travel, japan",
            createdAt = 1,
            updatedAt = 2
        )
        val prompt = ConversationSummarizer.buildUserPrompt(
            listOf(pair("What about Kyoto?", "It is lovely in spring.")),
            existing
        )

        assertTrue(prompt.contains("updating the existing memory"))
        assertTrue(prompt.contains("Existing summary: The user is planning a trip to Japan."))
        assertTrue(prompt.contains("Existing keywords: travel, japan"))
        assertTrue(prompt.contains("Q1: What about Kyoto?"))
    }

    @Test
    fun buildUserPrompt_isBoundedForLongConversations() {
        val pairs = (1..50).map { pair("Question $it", "Answer ".repeat(500)) }

        val prompt = ConversationSummarizer.buildUserPrompt(pairs)

        assertTrue(prompt.length <= ConversationSummarizer.MAX_PROMPT_CHARS + 100)
        assertTrue(prompt.contains("truncated"))
    }

    // ============================================================
    // summarize(): happy path, failures, cancellation
    // ============================================================

    @Test
    fun summarize_parsesTheModelReply() = runBlocking {
        var seenSystem = ""
        var seenUser = ""
        val summarizer = ConversationSummarizer { _, system, user ->
            seenSystem = system
            seenUser = user
            """{"summary": "The user asked about sloths.", "keywords": "sloth, nature"}"""
        }

        val result = summarizer.summarize(provider, listOf(pair("Sloths?", "Slow mammals.")))

        assertEquals("The user asked about sloths.", result?.summary)
        assertEquals("sloth, nature", result?.keywords)
        assertTrue(seenSystem.contains("JSON"))
        assertTrue(seenUser.contains("Sloths?"))
    }

    @Test
    fun summarize_swallowsFailuresAndReturnsNull() = runBlocking {
        val summarizer = ConversationSummarizer { _, _, _ -> throw IllegalStateException("network down") }

        assertNull(summarizer.summarize(provider, listOf(pair("Q", "A"))))
    }

    @Test
    fun summarize_propagatesCancellation() {
        val summarizer = ConversationSummarizer { _, _, _ -> throw CancellationException("stop") }
        var thrown = false

        try {
            runBlocking { summarizer.summarize(provider, listOf(pair("Q", "A"))) }
        } catch (_: CancellationException) {
            thrown = true
        }

        assertTrue("cancellation must not be swallowed", thrown)
    }

    @Test
    fun summarize_returnsNullWhenThereIsNothingToSummarise() = runBlocking {
        var called = false
        val summarizer = ConversationSummarizer { _, _, _ ->
            called = true
            """{"summary": "x", "keywords": "y"}"""
        }

        assertNull(summarizer.summarize(provider, emptyList()))
        assertNull(summarizer.summarize(provider, listOf(pair("Unanswered", ""))))
        assertFalse(called)
    }

    // ============================================================
    // About me system prompt
    // ============================================================

    @Test
    fun aboutMe_blankProfileLeavesPromptUnchanged() {
        val base = "You are a helpful assistant."

        assertEquals(base, composeSystemPromptWithUserProfile(base, ""))
        assertEquals(base, composeSystemPromptWithUserProfile(base, "   \n "))
    }

    @Test
    fun aboutMe_nonBlankProfileIsAppendedClearly() {
        val base = "You are a helpful assistant."

        val result = composeSystemPromptWithUserProfile(base, "  I am a Berlin-based engineer.  ")

        assertEquals(
            "$base\n\n$ABOUT_ME_HEADER\nI am a Berlin-based engineer.",
            result
        )
    }

    @Test
    fun aboutMe_isUsedAsTheWholePromptWhenBaseIsBlank() {
        assertEquals(
            "$ABOUT_ME_HEADER\nI like short answers.",
            composeSystemPromptWithUserProfile("", "I like short answers.")
        )
    }
}
