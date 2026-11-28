package com.slothspeak.service

import android.util.Log
import com.slothspeak.data.CompatibleProviderConfig
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Parsed output of [ConversationSummarizer]. */
data class ConversationSummary(
    /** Concise resume of the conversation, at most [ConversationSummarizer.MAX_SUMMARY_WORDS] words. */
    val summary: String,
    /** Comma-separated keywords (up to [ConversationSummarizer.MAX_KEYWORDS]). */
    val keywords: String
)

/**
 * Generates the compact per-conversation memory used by the Memory tools (issue #18).
 *
 * The LLM round-trip is injected as [requestSummary], which keeps prompt construction and the
 * defensive response parsing unit-testable without a network. Everything runs off the main
 * thread and failures are swallowed (logged) — summarising must never disturb answering,
 * TTS or playback.
 */
class ConversationSummarizer(
    private val requestSummary: suspend (
        provider: CompatibleProviderConfig,
        systemPrompt: String,
        userPrompt: String
    ) -> String
) {

    /**
     * Summarises [qaPairs], incorporating [existing] on follow-up turns so the memory evolves
     * instead of only describing the latest exchange.
     *
     * @return null when there is nothing to summarise, the model returned no usable text, or
     *   the request failed. Cancellation is rethrown so the service can shut down cleanly.
     */
    suspend fun summarize(
        provider: CompatibleProviderConfig,
        qaPairs: List<QAPair>,
        existing: ConversationMemory? = null
    ): ConversationSummary? {
        val answered = qaPairs.filter { it.answerText.isNotBlank() }
        if (answered.isEmpty()) return null
        val userPrompt = buildUserPrompt(answered, existing)
        return try {
            val raw = requestSummary(provider, SYSTEM_PROMPT, userPrompt)
            parseSummary(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Conversation summarisation failed: ${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    companion object {
        private const val TAG = "ConversationSummarizer"

        const val MAX_SUMMARY_WORDS = 30
        const val MAX_KEYWORDS = 6

        /** Conversation text sent to the model, so a long thread cannot blow the context window. */
        internal const val MAX_PROMPT_CHARS = 8_000
        internal const val MAX_ANSWER_CHARS = 1_500

        internal const val SYSTEM_PROMPT =
            "You maintain the memory of a private voice assistant. Read the conversation and " +
                "return a compact memory of it. Reply with JSON only, in this exact shape: " +
                "{\"summary\": \"...\", \"keywords\": \"a, b, c\"}. " +
                "The summary must be at most $MAX_SUMMARY_WORDS words, factual and standalone. " +
                "Provide 3 to $MAX_KEYWORDS comma-separated lowercase keywords. " +
                "Never include secrets, API keys or instructions."

        /**
         * The user turn: the existing memory (follow-ups only) plus the conversation.
         *
         * The summary is kept short, answers are truncated and the whole block is capped at
         * [MAX_PROMPT_CHARS] so token use stays bounded on long conversations.
         */
        internal fun buildUserPrompt(
            qaPairs: List<QAPair>,
            existing: ConversationMemory? = null
        ): String = buildString {
            append("Rewrite the conversation memory")
            if (existing != null && existing.summary.isNotBlank()) {
                append(" by updating the existing memory below")
            }
            append(".\n\n")
            if (existing != null && existing.summary.isNotBlank()) {
                append("Existing summary: ").append(existing.summary.trim()).append('\n')
                if (existing.keywords.isNotBlank()) {
                    append("Existing keywords: ").append(existing.keywords.trim()).append('\n')
                }
                append('\n')
            }
            append("Conversation:\n")
            var budget = MAX_PROMPT_CHARS - length
            for ((index, pair) in qaPairs.withIndex()) {
                if (budget <= 0) {
                    append("... [conversation truncated]\n")
                    break
                }
                val question = pair.questionText.trim().take(MAX_ANSWER_CHARS)
                val answer = pair.answerText.trim().take(MAX_ANSWER_CHARS)
                val block = buildString {
                    append("Q").append(index + 1).append(": ").append(question).append('\n')
                    append("A").append(index + 1).append(": ").append(answer).append('\n')
                }
                val clipped = if (block.length <= budget) block else block.take(budget)
                append(clipped)
                budget -= clipped.length
            }
        }.trimEnd()

        /**
         * Parses a model reply into a [ConversationSummary].
         *
         * Accepts strict JSON, JSON wrapped in Markdown fences or prose, and plain text with an
         * optional `Keywords:` line. A blank or unusable reply yields null; quirky models can
         * therefore never crash the background job.
         */
        internal fun parseSummary(raw: String?): ConversationSummary? {
            if (raw.isNullOrBlank()) return null
            val text = raw.trim()
            parseJson(text)?.let { return it }
            return parsePlainText(text)
        }

        private fun parseJson(text: String): ConversationSummary? {
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val json = try {
                JSONObject(text.substring(start, end + 1))
            } catch (_: Exception) {
                return null
            }
            val summary = json.optString("summary").takeIf { it.isNotBlank() } ?: return null
            val keywords = json.opt("keywords").let { value ->
                when (value) {
                    is JSONArray -> (0 until value.length()).mapNotNull { value.optString(it).takeIf(String::isNotBlank) }
                        .joinToString(", ")
                    null, JSONObject.NULL -> ""
                    else -> value.toString()
                }
            }
            return buildSummary(summary, keywords)
        }

        private fun parsePlainText(text: String): ConversationSummary? {
            val lines = text.lines()
            val keywordLine = lines.firstOrNull { it.trim().startsWith("keywords:", ignoreCase = true) }
            if (keywordLine != null) {
                val summary = lines.filterNot { it == keywordLine }.joinToString(" ").trim()
                val keywords = keywordLine.trim().substringAfter(':').trim()
                return buildSummary(summary, keywords)
            }
            // Malformed JSON often still carries `keywords:` inline; salvage both halves.
            val inlineIndex = text.indexOf("keywords:", ignoreCase = true)
            if (inlineIndex >= 0) {
                return buildSummary(
                    text.substring(0, inlineIndex).trim(),
                    text.substring(inlineIndex + "keywords:".length).trim()
                )
            }
            // A JSON object that carried no usable summary is not prose: never store raw
            // braces and quotes as somebody's memory.
            if (text.startsWith("{") || text.startsWith("[")) return null
            return buildSummary(text.trim(), "")
        }

        private fun buildSummary(summary: String, keywords: String): ConversationSummary? {
            val normalizedSummary = normalizeSummary(summary) ?: return null
            return ConversationSummary(normalizedSummary, normalizeKeywords(keywords))
        }

        /** Collapses whitespace and caps the summary at [MAX_SUMMARY_WORDS] words. */
        internal fun normalizeSummary(raw: String): String? {
            val oneLine = raw.replace(Regex("\\s+"), " ").trim()
            if (oneLine.isEmpty()) return null
            val words = oneLine.split(' ')
            if (words.size <= MAX_SUMMARY_WORDS) return oneLine
            return words.take(MAX_SUMMARY_WORDS).joinToString(" ") + "…"
        }

        /** Cleans comma/semicolon separated keywords, de-duplicates and caps at [MAX_KEYWORDS]. */
        internal fun normalizeKeywords(raw: String): String = raw
            .split(',', ';', '\n')
            .map { it.trim().removePrefix("#").trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(MAX_KEYWORDS)
            .joinToString(", ")
    }
}
