package com.slothspeak.tools.plugins

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.ToolConfigManager
import com.slothspeak.data.db.SlothSpeakDatabase
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.tools.ToolCall
import com.slothspeak.tools.ToolConfirmationDecision
import com.slothspeak.tools.ToolConfirmationHandler
import com.slothspeak.tools.ToolConfirmationKind
import com.slothspeak.tools.ToolConfirmationRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Behaviour of the conversation-memory tools (issue #18): read-only search without prompts,
 * and full-transcript reads that always require explicit user approval.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MemoryToolsPluginTest {

    private lateinit var context: Context
    private lateinit var db: SlothSpeakDatabase
    private lateinit var plugin: MemoryToolsPlugin

    private class RecordingHandler(private val decision: ToolConfirmationDecision) : ToolConfirmationHandler {
        val prompts = mutableListOf<ToolConfirmationRequest>()
        var calls = 0
        override suspend fun requestConfirmation(request: ToolConfirmationRequest): ToolConfirmationDecision {
            calls++
            prompts.add(request)
            return decision
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val configPrefs = context.getSharedPreferences("memory_tools_config", Context.MODE_PRIVATE)
        val securePrefs = context.getSharedPreferences("memory_tools_secure", Context.MODE_PRIVATE)
        configPrefs.edit().clear().commit()
        securePrefs.edit().clear().commit()
        val toolConfigManager = ToolConfigManager(configPrefs, securePrefs)
        db = Room.inMemoryDatabaseBuilder(context, SlothSpeakDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        plugin = MemoryToolsPlugin(
            db.conversationMemoryDao(),
            db.conversationDao(),
            toolConfigManager
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun call(name: String, argumentsJson: String) =
        ToolCall(id = "call_1", name = name, argumentsJson = argumentsJson)

    private suspend fun seedConversation(
        question: String,
        answer: String,
        summary: String? = null,
        keywords: String = ""
    ): Long {
        val conversationDao = db.conversationDao()
        val id = conversationDao.insertConversation(Conversation())
        conversationDao.insertQAPair(
            QAPair(
                conversationId = id,
                questionText = question,
                answerText = answer,
                responseId = "resp-$id",
                model = "glm-5.3"
            )
        )
        if (summary != null) {
            db.conversationMemoryDao().upsert(
                ConversationMemory(
                    conversationId = id,
                    summary = summary,
                    keywords = keywords,
                    model = "glm-5.3",
                    createdAt = 1_000L,
                    updatedAt = 2_000L
                )
            )
        }
        return id
    }

    // ============================================================
    // search_memory
    // ============================================================

    @Test
    fun searchMemory_isReadOnlyAndNeverAsksForConfirmation() = runBlocking {
        val id = seedConversation(
            question = "Where do sloths live?",
            answer = "In Central and South American rainforests.",
            summary = "Discussion about sloth habitats in South America",
            keywords = "sloth, habitat, rainforest"
        )
        val handler = RecordingHandler(ToolConfirmationDecision.DENY)

        val result = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "sloth"}"""), handler)

        assertFalse(result.isError)
        assertEquals(0, handler.calls)
        assertTrue(result.content.contains("conversation_id: $id"))
        assertTrue(result.content.contains("Discussion about sloth habitats in South America"))
        assertTrue(result.content.contains("sloth, habitat, rainforest"))
        assertTrue(result.content.contains("Where do sloths live?"))
        assertTrue(result.content.contains(MemoryToolsPlugin.READ_TOOL_NAME))
    }

    @Test
    fun searchMemory_matchesKeywordsAndFtsTokens() = runBlocking {
        val japan = seedConversation(
            "Trip ideas", "Kyoto in spring", summary = "Planning a spring trip", keywords = "travel, japan"
        )
        seedConversation(
            "Kotlin help", "Use coroutineScope", summary = "Debugging coroutines", keywords = "android, kotlin"
        )

        val result = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "japan"}"""), null)

        assertFalse(result.isError)
        assertTrue(result.content.contains("conversation_id: $japan"))
        assertFalse(result.content.contains("Debugging coroutines"))
    }

    @Test
    fun searchMemory_partialWordFallsBackToLike() = runBlocking {
        val id = seedConversation(
            "Build issue", "Compile it", summary = "Discussed the C++ build pipeline", keywords = "tooling"
        )

        val result = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "build"}"""), null)

        assertFalse(result.isError)
        assertTrue(result.content.contains("conversation_id: $id"))
    }

    @Test
    fun searchMemory_specialCharactersNeverThrow() = runBlocking {
        seedConversation("Q", "A", summary = "Some summary", keywords = "foo")

        for (query in listOf("foo:bar", "(test)", "\"quoted\"", "*", "AND OR NOT", "%_\\")) {
            val result = plugin.execute(
                call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": ${org.json.JSONObject.quote(query)}}"""),
                null
            )
            assertFalse("query $query failed: ${result.content}", result.isError)
        }
    }

    @Test
    fun searchMemory_emptyResultsAndInvalidArguments() = runBlocking {
        val empty = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "nothing"}"""), null)
        assertFalse(empty.isError)
        assertTrue(empty.content.contains("No conversation memories matched"))

        val missing = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{}"""), null)
        assertTrue(missing.isError)

        val malformed = plugin.execute(call(MemoryToolsPlugin.SEARCH_TOOL_NAME, "not json"), null)
        assertTrue(malformed.isError)
    }

    @Test
    fun searchMemory_limitIsClamped() = runBlocking {
        repeat(3) { index ->
            seedConversation("Q$index", "A$index", summary = "Shared term $index", keywords = "shared")
        }

        val result = plugin.execute(
            call(MemoryToolsPlugin.SEARCH_TOOL_NAME, """{"query": "shared", "limit": 1}"""),
            null
        )

        assertFalse(result.isError)
        assertEquals(1, Regex("conversation_id:").findAll(result.content).count())
    }

    // ============================================================
    // read_conversation
    // ============================================================

    @Test
    fun readConversation_withoutHandlerFailsClosedAndLeaksNoTranscript() = runBlocking {
        val id = seedConversation(
            "Secret question", "Secret answer body", summary = "A memory", keywords = "secret"
        )

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
            null
        )

        assertTrue(result.isError)
        assertTrue(result.content.contains("requires the user's approval"))
        assertFalse(result.content.contains("Secret answer body"))
    }

    @Test
    fun readConversation_alwaysAsksEvenWhenWritesAreAlwaysAllowed() = runBlocking {
        val id = seedConversation("Q", "A", summary = "memory", keywords = "k")
        // The HTTP write policy is irrelevant: memory consent is never pre-approved.
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
            handler
        )

        assertEquals(1, handler.calls)
        assertEquals(ToolConfirmationKind.CONVERSATION_READ, handler.prompts.single().kind)
        assertEquals("Read a past conversation?", handler.prompts.single().title)
        assertTrue(handler.prompts.single().details.any { it.first == "Conversation" })
        assertFalse(result.isError)
    }

    @Test
    fun readConversation_deniedReturnsPoliteMessageWithoutTranscript() = runBlocking {
        val id = seedConversation(
            "Private question", "Private answer", summary = "memory", keywords = "k"
        )
        val handler = RecordingHandler(ToolConfirmationDecision.DENY)

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
            handler
        )

        assertEquals(1, handler.calls)
        assertTrue(result.content.contains("denied access"))
        assertFalse(result.content.contains("Private answer"))
    }

    @Test
    fun readConversation_persistedWriteAllowancesNeverApproveMemoryReads() = runBlocking {
        val id = seedConversation(
            "Private question", "Private answer", summary = "memory", keywords = "k"
        )

        // Consent to read a transcript is never pre-granted: HTTP and MCP "always allow"
        // decisions (which the conversation dialog never offers) must fail closed like DENY.
        for (decision in listOf(
            ToolConfirmationDecision.ALWAYS_ALLOW_HOST,
            ToolConfirmationDecision.ALWAYS_ALLOW_ALL,
            ToolConfirmationDecision.ALWAYS_ALLOW_TOOL,
            ToolConfirmationDecision.ALWAYS_ALLOW_SERVER
        )) {
            val handler = RecordingHandler(decision)
            val result = plugin.execute(
                call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
                handler
            )

            assertEquals(1, handler.calls)
            assertFalse(result.isError)
            assertTrue("decision $decision leaked the transcript", result.content.contains("denied access"))
            assertFalse("decision $decision leaked the transcript", result.content.contains("Private answer"))
        }
    }

    @Test
    fun readConversation_approvedReturnsFullTranscript() = runBlocking {
        val id = seedConversation(
            "Where do sloths live?", "In Central and South American rainforests.",
            summary = "Sloth habitats", keywords = "sloth"
        )
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
            handler
        )

        assertFalse(result.isError)
        assertTrue(result.content.contains("Where do sloths live?"))
        assertTrue(result.content.contains("In Central and South American rainforests."))
    }

    @Test
    fun readConversation_withQueryReturnsGrepFilteredPairsWithContext() = runBlocking {
        val conversationDao = db.conversationDao()
        val id = conversationDao.insertConversation(Conversation())
        conversationDao.insertQAPair(
            QAPair(conversationId = id, questionText = "Tell me about otters",
                answerText = "Otters are playful mammals that live near water.", responseId = "r1", model = "m")
        )
        conversationDao.insertQAPair(
            QAPair(conversationId = id, questionText = "And about the weather?",
                answerText = "It will rain tomorrow afternoon.", responseId = "r2", model = "m")
        )
        db.conversationMemoryDao().upsert(
            ConversationMemory(id, summary = "Animals and weather", keywords = "otters, weather",
                model = "m", createdAt = 1L, updatedAt = 2L)
        )
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id, "query": "otters"}"""),
            handler
        )

        assertFalse(result.isError)
        assertTrue(result.content.contains("Otters are playful mammals"))
        assertFalse("non-matching Q&A must be filtered out", result.content.contains("rain tomorrow"))
    }

    @Test
    fun readConversation_isBoundedToMaxTranscriptChars() = runBlocking {
        val conversationDao = db.conversationDao()
        val id = conversationDao.insertConversation(Conversation())
        conversationDao.insertQAPair(
            QAPair(conversationId = id, questionText = "Long answer?",
                answerText = "x".repeat(20_000), responseId = "r", model = "m")
        )
        db.conversationMemoryDao().upsert(
            ConversationMemory(id, summary = "Long", keywords = "long", model = "m", createdAt = 1L, updatedAt = 2L)
        )
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val result = plugin.execute(
            call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": $id}"""),
            handler
        )

        assertFalse(result.isError)
        assertTrue(result.content.contains("truncated at ${MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS}"))
        assertTrue(result.content.length <= MemoryToolsPlugin.MAX_TRANSCRIPT_CHARS + 100)
    }

    @Test
    fun readConversation_invalidOrMissingIdIsAnError() = runBlocking {
        val handler = RecordingHandler(ToolConfirmationDecision.ALLOW_ONCE)

        val missing = plugin.execute(call(MemoryToolsPlugin.READ_TOOL_NAME, """{}"""), handler)
        val invalid = plugin.execute(call(MemoryToolsPlugin.READ_TOOL_NAME, """{"conversation_id": 9999}"""), handler)

        assertTrue(missing.isError)
        assertTrue(invalid.isError)
        assertEquals(0, handler.calls)
    }

    @Test
    fun tools_areExposedAndEnabledByDefault() {
        assertEquals(
            listOf(MemoryToolsPlugin.SEARCH_TOOL_NAME, MemoryToolsPlugin.READ_TOOL_NAME),
            plugin.tools().map { it.name }
        )
        assertTrue(plugin.isEnabled())
        assertTrue(plugin.isConfigured())
    }
}
