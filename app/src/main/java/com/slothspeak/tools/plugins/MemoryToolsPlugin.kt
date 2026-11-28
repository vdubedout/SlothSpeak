package com.slothspeak.tools.plugins

import android.database.sqlite.SQLiteException
import android.util.Log
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.db.ConversationDao
import com.slothspeak.data.db.ConversationMemoryDao
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import com.slothspeak.tools.ToolDefinition
import com.slothspeak.tools.ToolPlugin
import com.slothspeak.tools.ToolResult
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Conversation-memory tools (issue #18) for OpenAI-compatible providers.
 *
 * - [SEARCH_TOOL_NAME] is read-only and runs immediately: it searches the FTS4 index over
 *   conversation summaries + keywords, falling back to a case-insensitive substring scan so
 *   partial words and punctuation also match. Results carry the conversation id needed for
 *   the next step.
 * - [READ_TOOL_NAME] exposes a full past transcript and therefore **always** asks the user
 *   first through the existing [ToolConfirmationHandler]/`ToolConfirmationDialog`. The HTTP
 *   "always allow" setting never applies: a denial returns a polite message without touching
 *   any transcript row.
 */
class MemoryToolsPlugin(
    private val memoryDao: ConversationMemoryDao,
    private val conversationDao: ConversationDao,
    private val toolConfigManager: ToolConfigManager
) : ToolPlugin {

    override val id: String = ToolConfigManager.PLUGIN_MEMORY

    override val displayName: String = "Conversation Memory"

    override val description: String =
        "Search summaries of past conversations and, with explicit approval, read a full past conversation."

    /** No credentials are needed; memory search works on a fresh install. */
    override fun isConfigured(): Boolean = true

    override fun isEnabled(): Boolean = toolConfigManager.isPluginEnabled(id)

    override fun tools(): List<ToolDefinition> = listOf(SEARCH_DEFINITION, READ_DEFINITION)

    override suspend fun execute(call: ToolCall, confirmationHandler: ToolConfirmationHandler?): ToolResult {
        return when (call.name) {
            SEARCH_TOOL_NAME -> searchMemory(call)
            READ_TOOL_NAME -> readConversation(call, confirmationHandler)
            else -> call.error("Unknown tool: ${call.name} (expected $SEARCH_TOOL_NAME or $READ_TOOL_NAME)")
        }
    }

    // ============================================================
    // search_memory
    // ============================================================

    private suspend fun searchMemory(call: ToolCall): ToolResult {
        val args = parseArguments(call) ?: return call.error("Invalid arguments JSON.")
        val query = if (args.isNull("query")) "" else args.optString("query").trim()
        if (query.isEmpty()) {
            return call.error("Missing required parameter \"query\" (a non-blank search string).")
        }
        // Absent/unparseable limits fall back to the default; out-of-range values are clamped.
        val limit = args.optInt("limit", DEFAULT_SEARCH_LIMIT).coerceIn(MIN_SEARCH_LIMIT, MAX_SEARCH_LIMIT)

        val ftsQuery = sanitizeFtsQuery(query)
        val ftsMatches = if (ftsQuery == null) {
            emptyList()
        } else {
            try {
                memoryDao.searchByFts(ftsQuery, limit)
            } catch (e: SQLiteException) {
                // A malformed/edge-case query must never fail the tool: the LIKE fallback runs.
                Log.w(TAG, "FTS memory search failed for \"$query\": ${e.message}")
                emptyList()
            }
        }
        val likeMatches = try {
            memoryDao.searchByLike(escapeLikePattern(query), limit)
        } catch (e: SQLiteException) {
            Log.w(TAG, "LIKE memory search failed for \"$query\": ${e.message}")
            emptyList()
        }

        val matches = (ftsMatches + likeMatches)
            .distinctBy { it.conversationId }
            .take(limit)
        if (matches.isEmpty()) {
            return ToolResult(
                toolCallId = call.id,
                name = call.name,
                content = "No conversation memories matched \"$query\"."
            )
        }

        val content = buildString {
            append("Found ").append(matches.size)
                .append(if (matches.size == 1) " conversation memory" else " conversation memories")
                .append(" for \"").append(query).append("\":\n")
            matches.forEachIndexed { index, memory ->
                val title = conversationDao.getFirstQuestion(memory.conversationId)
                    ?.take(TITLE_PREVIEW_CHARS)
                    ?.ifBlank { null }
                    ?: "(untitled)"
                append(index + 1).append(". conversation_id: ").append(memory.conversationId).append('\n')
                append("   title: ").append(title).append('\n')
                append("   updated_at: ").append(formatTimestamp(memory.updatedAt)).append('\n')
                append("   summary: ").append(memory.summary).append('\n')
                if (memory.keywords.isNotBlank()) {
                    append("   keywords: ").append(memory.keywords).append('\n')
                }
            }
            append("\nIf you need details from the full conversation, call ")
                .append(READ_TOOL_NAME)
                .append(" with its conversation_id (and an optional query). ")
                .append("The user will be asked for permission first.")
        }
        return ToolResult(toolCallId = call.id, name = call.name, content = content)
    }

    // ============================================================
    // read_conversation (always asks permission)
    // ============================================================

    private suspend fun readConversation(
        call: ToolCall,
        confirmationHandler: ToolConfirmationHandler?
    ): ToolResult {
        val args = parseArguments(call) ?: return call.error("Invalid arguments JSON.")
        if (args.isNull("conversation_id") || !args.has("conversation_id")) {
            return call.error("Missing required parameter \"conversation_id\".")
        }
        val conversationId = args.optLong("conversation_id", -1L)
        if (conversationId <= 0L) {
            return call.error("Invalid \"conversation_id\": expected a positive conversation id.")
        }
        val query = if (args.isNull("query")) {
            null
        } else {
            args.optString("query").trim().ifEmpty { null }
        }

        val conversation = conversationDao.getConversation(conversationId)
            ?: return call.error("No conversation found with id $conversationId.")
        val title = conversationDao.getFirstQuestion(conversationId)
            ?.take(TITLE_PREVIEW_CHARS)
            ?.ifBlank { null }
            ?: "(untitled)"

        val handler = confirmationHandler ?: return call.error(
            "Reading a past conversation requires the user's approval, but no confirmation " +
                "prompt is available. Answer from the memory summary instead."
        )

        val details = buildList {
            add("Conversation" to "#$conversationId — $title")
            if (query != null) add("Search query" to query)
        }
        val decision = try {
            handler.requestConfirmation(
                ToolConfirmationRequest(
                    toolName = READ_TOOL_NAME,
                    kind = ToolConfirmationKind.CONVERSATION_READ,
                    title = "Read a past conversation?",
                    message = "The assistant wants to read the full transcript of this " +
                        "conversation. Without your approval it only sees the short memory summary.",
                    details = details,
                    method = "READ",
                    url = "conversation:$conversationId",
                    host = ""
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail closed: a broken confirmation flow must never expose the transcript.
            Log.w(TAG, "Memory read confirmation failed: ${e.message ?: e.javaClass.simpleName}")
            return call.error("Reading conversation #$conversationId was not approved.")
        }

        // Fail closed: only an explicit single-use approval opens the transcript. Every other
        // decision — DENY, or a persisted HTTP write allowance such as ALWAYS_ALLOW_HOST /
        // ALWAYS_ALLOW_ALL — is treated as a denial: consent to read a conversation is never
        // pre-granted or remembered (the dialog only offers Allow once / Deny).
        if (decision != ToolConfirmationDecision.ALLOW_ONCE) {
            return ToolResult(
                toolCallId = call.id,
                name = call.name,
                content = "The user denied access to conversation #$conversationId. " +
                    "Do not retry unless the user asks; answer from the memory summary instead."
            )
        }

        val pairs = conversationDao.getQAPairsForConversationOnce(conversationId)
        val content = if (query == null) {
            ConversationTranscript.fullTranscript(conversationId, title, pairs)
        } else {
            ConversationTranscript.grep(conversationId, title, pairs, query)
        }
        return ToolResult(toolCallId = call.id, name = call.name, content = content)
    }

    // ============================================================
    // Helpers
    // ============================================================

    private fun parseArguments(call: ToolCall): JSONObject? = try {
        JSONObject(call.argumentsJson)
    } catch (_: JSONException) {
        null
    }

    private fun ToolCall.error(message: String): ToolResult =
        ToolResult(toolCallId = id, name = name, content = message, isError = true)

    companion object {
        const val SEARCH_TOOL_NAME = "search_memory"
        const val READ_TOOL_NAME = "read_conversation"

        const val DEFAULT_SEARCH_LIMIT = 10
        const val MIN_SEARCH_LIMIT = 1
        const val MAX_SEARCH_LIMIT = 50

        /** Full transcripts are bounded so a huge conversation cannot flood the model context. */
        const val MAX_TRANSCRIPT_CHARS = 16_000
        internal const val TITLE_PREVIEW_CHARS = 120
        internal const val EXCERPT_CONTEXT_CHARS = 200

        private const val TAG = "MemoryToolsPlugin"

        private val FTS_TOKEN_REGEX = Regex("[\\p{L}\\p{N}_]+")
        private const val MAX_FTS_TOKENS = 8

        /**
         * Turns arbitrary model/user text into a safe FTS4 query: up to eight Unicode word
         * tokens, each quoted and OR-joined. FTS operators (`:`, `*`, `-`, `(`, `"`) never
         * reach SQLite, so special-character queries cannot throw.
         *
         * Returns null when the input contains no searchable token (e.g. `""`, `"*"`, `"—"`),
         * in which case only the LIKE fallback runs.
         */
        internal fun sanitizeFtsQuery(raw: String): String? {
            val tokens = FTS_TOKEN_REGEX.findAll(raw)
                .map { it.value }
                .filter { it.isNotBlank() }
                .take(MAX_FTS_TOKENS)
                .toList()
            if (tokens.isEmpty()) return null
            return tokens.joinToString(" OR ") { "\"$it\"" }
        }

        /** Escapes `LIKE` metacharacters so `%`, `_` and `\` match literally. */
        internal fun escapeLikePattern(raw: String): String = raw
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

        internal fun formatTimestamp(epochMillis: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(epochMillis))

        private val SEARCH_SCHEMA_JSON = """
            {
              "type": "object",
              "properties": {
                "query": {
                  "type": "string",
                  "description": "Words or a phrase to find in the summaries and keywords of past conversations."
                },
                "limit": {
                  "type": "integer",
                  "description": "Maximum number of memories to return (1-50, default 10).",
                  "minimum": 1,
                  "maximum": 50,
                  "default": 10
                }
              },
              "required": ["query"]
            }
        """

        private val READ_SCHEMA_JSON = """
            {
              "type": "object",
              "properties": {
                "conversation_id": {
                  "type": "integer",
                  "description": "The conversation_id returned by search_memory."
                },
                "query": {
                  "type": "string",
                  "description": "Optional words to find inside the conversation. When omitted the whole transcript is returned."
                }
              },
              "required": ["conversation_id"]
            }
        """

        private val SEARCH_DEFINITION = ToolDefinition(
            name = SEARCH_TOOL_NAME,
            description = "Search concise memories (summary + keywords) of past conversations. " +
                "Read-only and runs without asking. Use the returned conversation_id with " +
                "$READ_TOOL_NAME when you need the full transcript; that will ask the user " +
                "for permission first.",
            inputSchemaJson = SEARCH_SCHEMA_JSON
        )

        private val READ_DEFINITION = ToolDefinition(
            name = READ_TOOL_NAME,
            description = "Read a full past conversation by conversation_id, optionally " +
                "filtered by a literal search query. Always requires the user's explicit " +
                "approval; a denial returns a polite message instead of transcript data.",
            inputSchemaJson = READ_SCHEMA_JSON
        )
    }
}

/**
 * Renders conversation transcripts for [MemoryToolsPlugin.READ_TOOL_NAME].
 *
 * Everything is bounded by [MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS]; matching is a literal,
 * case-insensitive substring scan (never a regex), so any query is safe.
 */
internal object ConversationTranscript {

    fun fullTranscript(conversationId: Long, title: String, pairs: List<QAPair>): String {
        val answered = pairs.filter { it.questionText.isNotBlank() || it.answerText.isNotBlank() }
        if (answered.isEmpty()) {
            return "Conversation #$conversationId ($title) has no stored answers yet."
        }
        val body = buildString {
            append("Conversation #").append(conversationId).append(" — ").append(title).append("\n\n")
            answered.forEachIndexed { index, pair ->
                append("Q").append(index + 1).append(": ").append(pair.questionText.trim()).append('\n')
                append("A").append(index + 1).append(": ").append(pair.answerText.trim()).append("\n\n")
            }
        }.trimEnd()
        return bound(body)
    }

    fun grep(conversationId: Long, title: String, pairs: List<QAPair>, query: String): String {
        val matches = mutableListOf<String>()
        pairs.forEachIndexed { index, pair ->
            val questionHit = pair.questionText.contains(query, ignoreCase = true)
            val answerHit = pair.answerText.contains(query, ignoreCase = true)
            if (!questionHit && !answerHit) return@forEachIndexed
            val question = if (questionHit) {
                excerpt(pair.questionText, query)
            } else {
                pair.questionText.trim().take(EXCERPT_CHARS)
            }
            val answer = if (answerHit) {
                excerpt(pair.answerText, query)
            } else {
                pair.answerText.trim().take(EXCERPT_CHARS)
            }
            matches.add(
                "Q${index + 1}: $question\nA${index + 1}: $answer"
            )
        }
        if (matches.isEmpty()) {
            return "No matches for \"$query\" in conversation #$conversationId ($title)."
        }
        val header = "Matches for \"$query\" in conversation #$conversationId — $title:\n\n"
        return bound(header + matches.joinToString("\n\n"))
    }

    private fun excerpt(text: String, query: String): String {
        val normalized = text.replace(Regex("\\s+"), " ").trim()
        val index = normalized.indexOf(query, ignoreCase = true)
        if (index < 0) return normalized.take(EXCERPT_CHARS)
        val start = (index - MemoryToolsPlugin.EXCERPT_CONTEXT_CHARS).coerceAtLeast(0)
        val end = (index + query.length + MemoryToolsPlugin.EXCERPT_CONTEXT_CHARS)
            .coerceAtMost(normalized.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < normalized.length) "…" else ""
        return prefix + normalized.substring(start, end) + suffix
    }

    private fun bound(text: String): String {
        if (text.length <= MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS) return text
        return text.take(MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS) +
            "\n\n[... conversation truncated at ${MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS} characters ...]"
    }

    private const val EXCERPT_CHARS = 300
}
