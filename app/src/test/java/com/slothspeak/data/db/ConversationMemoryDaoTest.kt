package com.slothspeak.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.tools.plugins.MemoryToolsPlugin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Room coverage for `conversation_memory` (issue #18): CRUD, CASCADE deletion, FTS4 search
 * with hostile query strings, the LIKE fallback, and MIGRATION_6_7 from a real v6 database.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ConversationMemoryDaoTest {

    private lateinit var context: Context
    private lateinit var db: SlothSpeakDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, SlothSpeakDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun memory(
        conversationId: Long,
        summary: String = "A short summary",
        keywords: String = "alpha, beta",
        model: String? = "glm-5.3",
        createdAt: Long = 1_700_000_000_000L,
        updatedAt: Long = 1_700_000_000_000L
    ) = ConversationMemory(conversationId, summary, keywords, model, createdAt, updatedAt)

    @Test
    fun upsertAndRead_roundTrip() = runBlocking {
        val conv = db.conversationDao().insertConversation(Conversation())
        val dao = db.conversationMemoryDao()

        dao.upsert(memory(conv, summary = "Talked about sloth habitats", keywords = "sloth, nature"))

        val loaded = dao.getMemory(conv)
        assertNotNull(loaded)
        assertEquals("Talked about sloth habitats", loaded!!.summary)
        assertEquals("sloth, nature", loaded.keywords)
        assertEquals("glm-5.3", loaded.model)
        assertEquals(1, dao.getMemoryCount())
    }

    @Test
    fun upsert_replacesExistingMemoryAndRefreshesFts() = runBlocking {
        val conv = db.conversationDao().insertConversation(Conversation())
        val dao = db.conversationMemoryDao()
        dao.upsert(memory(conv, summary = "Old topic about mountains", keywords = "mountains"))

        dao.upsert(memory(conv, summary = "New topic about rivers", keywords = "rivers", updatedAt = 2_000L))

        val loaded = dao.getMemory(conv)!!
        assertEquals("New topic about rivers", loaded.summary)
        assertEquals("rivers", loaded.keywords)
        assertEquals(1, dao.getMemoryCount())
        assertTrue(dao.searchByFts("\"rivers\"", 10).any { it.conversationId == conv })
        // The superseded memory must not linger in the FTS index (REPLACE = delete + insert,
        // so the sync triggers remove the old terms), otherwise search_memory would return
        // a conversation for a topic it no longer covers.
        assertTrue(dao.searchByFts("\"mountains\"", 10).isEmpty())
    }

    @Test
    fun deletingConversation_cascadesMemory() = runBlocking {
        val conv = db.conversationDao().insertConversation(Conversation())
        val dao = db.conversationMemoryDao()
        dao.upsert(memory(conv))

        db.conversationDao().deleteConversation(conv)

        assertNull(dao.getMemory(conv))
        assertEquals(0, dao.getMemoryCount())
    }

    @Test
    fun deletingConversation_cascadesMemoryAndRemovesItFromFts() = runBlocking {
        val conv = db.conversationDao().insertConversation(Conversation())
        val dao = db.conversationMemoryDao()
        dao.upsert(memory(conv, summary = "Unique cascade term", keywords = "cascade"))

        db.conversationDao().deleteConversation(conv)

        assertEquals(emptyList<ConversationMemory>(), dao.searchByFts("\"cascade\"", 10))
    }

    @Test
    fun searchByFts_matchesSummaryAndKeywords() = runBlocking {
        val dao = db.conversationMemoryDao()
        val conversationDao = db.conversationDao()
        val first = conversationDao.insertConversation(Conversation())
        val second = conversationDao.insertConversation(Conversation())
        dao.upsert(memory(first, summary = "Planning a trip to Kyoto in spring", keywords = "travel, japan"))
        dao.upsert(memory(second, summary = "Debugging a Kotlin coroutine leak", keywords = "android, coroutines"))

        val travel = dao.searchByFts(MemoryToolsPlugin.sanitizeFtsQuery("Kyoto")!!, 10)
        val keyword = dao.searchByFts(MemoryToolsPlugin.sanitizeFtsQuery("japan")!!, 10)

        assertEquals(listOf(first), travel.map { it.conversationId })
        assertEquals(listOf(first), keyword.map { it.conversationId })
    }

    @Test
    fun sanitizeFtsQuery_neutralisesSpecialCharacters() {
        // Every one of these would be FTS syntax if passed through raw.
        val hostile = listOf(
            "foo:bar", "(test)", "\"quoted\"", "*", "AND OR NOT", "a-b", "c++", "%_\\", "   ", ""
        )

        for (raw in hostile) {
            val sanitized = MemoryToolsPlugin.sanitizeFtsQuery(raw)
            if (sanitized != null) {
                assertTrue("query still contains an FTS operator: $sanitized", sanitized.none { it in ":*()-" })
                runBlocking {
                    // Never throws, even when nothing matches.
                    db.conversationMemoryDao().searchByFts(sanitized, 10)
                }
            }
        }
        assertNull(MemoryToolsPlugin.sanitizeFtsQuery(""))
        assertNull(MemoryToolsPlugin.sanitizeFtsQuery("*"))
        assertNull(MemoryToolsPlugin.sanitizeFtsQuery("():"))
        assertEquals("\"foo\" OR \"bar\"", MemoryToolsPlugin.sanitizeFtsQuery("foo:bar"))
    }

    @Test
    fun searchByLike_matchesPartialWordsAndPunctuation() = runBlocking {
        val dao = db.conversationMemoryDao()
        val conv = db.conversationDao().insertConversation(Conversation())
        dao.upsert(memory(conv, summary = "Discussed the C++ build pipeline", keywords = "tooling"))

        // FTS token search does not match the middle of a word; LIKE does.
        assertTrue(dao.searchByLike(MemoryToolsPlugin.escapeLikePattern("build"), 10).any { it.conversationId == conv })
        assertTrue(dao.searchByLike(MemoryToolsPlugin.escapeLikePattern("C++"), 10).any { it.conversationId == conv })
        // LIKE metacharacters are literal after escaping, not wildcards.
        assertTrue(dao.searchByLike(MemoryToolsPlugin.escapeLikePattern("%"), 10).isEmpty())
        assertTrue(dao.searchByLike(MemoryToolsPlugin.escapeLikePattern("_"), 10).isEmpty())
    }

    @Test
    fun observeConversationOverviews_joinMemoryOrLeaveItNull() = runBlocking {
        val conversationDao = db.conversationDao()
        val first = conversationDao.insertConversation(Conversation(createdAt = 1_000L))
        val second = conversationDao.insertConversation(Conversation(createdAt = 2_000L))
        conversationDao.insertQAPair(
            QAPair(conversationId = first, questionText = "What is a sloth?", answerText = "A mammal.",
                responseId = "r", model = "m", createdAt = 1_000L)
        )
        db.conversationMemoryDao().upsert(memory(first, summary = "Sloth facts", updatedAt = 3_000L))

        val overviews = db.conversationMemoryDao().observeConversationOverviews()
        val collected = overviews.first()

        assertEquals(listOf(second, first), collected.map { it.conversationId })
        val withMemory = collected.first { it.conversationId == first }
        assertEquals("What is a sloth?", withMemory.title)
        assertEquals("Sloth facts", withMemory.summary)
        assertNull(collected.first { it.conversationId == second }.summary)
    }

    @Test
    fun deleteAllMemories_keepsConversations() = runBlocking {
        val dao = db.conversationMemoryDao()
        val conv = db.conversationDao().insertConversation(Conversation())
        dao.upsert(memory(conv))

        dao.deleteAllMemories()

        assertEquals(0, dao.getMemoryCount())
        assertNotNull(db.conversationDao().getConversation(conv))
    }

    // ============================================================
    // Migration 6 → 7
    // ============================================================

    @Test
    fun migration_6_7_createsMemoryTablesAndKeepsExistingData() {
        val name = "memory-migration-test.db"
        context.getDatabasePath(name).let { file ->
            file.parentFile?.mkdirs()
            file.delete()
        }

        // The exact v6 schema Room created before this change (no memory tables).
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name).path, null).use { sqlite ->
            sqlite.execSQL(
                "CREATE TABLE conversations (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "createdAt INTEGER NOT NULL, isFavorite INTEGER NOT NULL)"
            )
            sqlite.execSQL(
                "CREATE TABLE qa_pairs (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "conversationId INTEGER NOT NULL, questionText TEXT NOT NULL, answerText TEXT NOT NULL, " +
                    "audioFilePaths TEXT, responseId TEXT NOT NULL, model TEXT NOT NULL, " +
                    "reasoningEffort TEXT, llmResponseSeconds INTEGER, answerTextRich TEXT, " +
                    "reasoningText TEXT, toolCallsJson TEXT, createdAt INTEGER NOT NULL, " +
                    "FOREIGN KEY(conversationId) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            sqlite.execSQL("CREATE INDEX index_qa_pairs_conversationId ON qa_pairs (conversationId)")
            sqlite.execSQL("INSERT INTO conversations (createdAt, isFavorite) VALUES (1700000000000, 0)")
            sqlite.execSQL(
                "INSERT INTO qa_pairs (conversationId, questionText, answerText, responseId, model, createdAt) " +
                    "VALUES (1, 'legacy question', 'legacy answer', 'resp-1', 'glm-5.3', 1700000000000)"
            )
            sqlite.version = 6
        }

        val migrated = Room.databaseBuilder(context, SlothSpeakDatabase::class.java, name)
            .addMigrations(SlothSpeakDatabase.MIGRATION_6_7, SlothSpeakDatabase.MIGRATION_7_8)
            .allowMainThreadQueries()
            .build()
        try {
            val conversationDao = migrated.conversationDao()
            val memoryDao = migrated.conversationMemoryDao()

            // Existing data survives untouched.
            val legacy = runBlocking { conversationDao.getQAPairsForConversationOnce(1L).single() }
            assertEquals("legacy question", legacy.questionText)
            assertEquals("legacy answer", legacy.answerText)

            // New tables accept rows and the FTS triggers keep the index in sync.
            runBlocking {
                memoryDao.upsert(
                    memory(
                        conversationId = 1L,
                        summary = "Migration memory about otters",
                        keywords = "migration, otters"
                    )
                )
            }
            assertEquals("Migration memory about otters", runBlocking { memoryDao.getMemory(1L) }!!.summary)
            assertTrue(
                runBlocking { memoryDao.searchByFts(MemoryToolsPlugin.sanitizeFtsQuery("otters")!!, 10) }
                    .any { it.conversationId == 1L }
            )

            // CASCADE still applies to the migrated parent row.
            runBlocking { conversationDao.deleteConversation(1L) }
            assertNull(runBlocking { memoryDao.getMemory(1L) })
            assertEquals(0, runBlocking { memoryDao.getMemoryCount() })
        } finally {
            migrated.close()
        }
    }
}
