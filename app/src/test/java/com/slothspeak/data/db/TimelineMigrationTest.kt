package com.slothspeak.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.QAPair
import com.slothspeak.harness.HttpCallDetails
import com.slothspeak.harness.SourceItem
import com.slothspeak.harness.SteerStatus
import com.slothspeak.harness.ToolBlockKind
import com.slothspeak.harness.ToolBlockStatus
import com.slothspeak.harness.TurnBlock
import com.slothspeak.harness.TurnTimeline
import com.slothspeak.harness.resolvedTimeline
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
 * Schema v8: `QAPair.timelineJson` round-trips through Room and a real v7 database is upgraded
 * in place by [SlothSpeakDatabase.MIGRATION_7_8] without losing existing rows.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TimelineMigrationTest {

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

    @Test
    fun insertAndRead_timelineJson_roundTrip() = runBlocking {
        val dao = db.conversationDao()
        val convId = dao.insertConversation(Conversation())
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(id = "th-1", text = "Checking docs", durationMs = 300L),
                TurnBlock.ToolCall(
                    id = "tc-1",
                    callId = "call-1",
                    toolName = "http_request",
                    kind = ToolBlockKind.HTTP,
                    displayTitle = "HTTP GET",
                    subtitle = "example.com",
                    argumentsJson = """{"method":"GET","url":"https://example.com"}""",
                    status = ToolBlockStatus.SUCCESS,
                    durationMs = 110L,
                    resultPreview = "HTTP 200",
                    httpDetails = HttpCallDetails(
                        method = "GET",
                        url = "https://example.com",
                        statusCode = 200,
                        sanitizedHeaders = mapOf("Accept" to "text/html")
                    )
                ),
                TurnBlock.Steer(
                    id = "st-1",
                    text = "Keep it concise",
                    timestampMs = 1_700_000_001_000L,
                    status = SteerStatus.APPLIED
                ),
                TurnBlock.Text(id = "tx-1", markdown = "Here is the summary.")
            ),
            sources = listOf(
                SourceItem(title = "Example", url = "https://example.com", domain = "example.com")
            ),
            wasStopped = false
        )

        val pairId = dao.insertQAPair(
            QAPair(
                conversationId = convId,
                questionText = "Summarize example.com",
                answerText = "Here is the summary.",
                responseId = "resp-8",
                model = "glm-5.3",
                timelineJson = TurnTimeline.toJson(timeline)
            )
        )

        val loaded = dao.getQAPairsForConversationOnce(convId).single()
        assertEquals(pairId, loaded.id)
        assertNotNull(loaded.timelineJson)
        assertEquals(timeline, TurnTimeline.fromJson(loaded.timelineJson))
        assertEquals(timeline, loaded.resolvedTimeline())
    }

    @Test
    fun updateQAPairResult_persistsTimelineJson() = runBlocking {
        val dao = db.conversationDao()
        val convId = dao.insertConversation(Conversation())
        val pairId = dao.insertQAPair(
            QAPair(
                conversationId = convId,
                questionText = "How is the weather?",
                answerText = "",
                responseId = "",
                model = "glm-5.3"
            )
        )
        val timeline = TurnTimeline(
            blocks = listOf(
                TurnBlock.Thinking(id = "step_0_thinking", text = "Checking", durationMs = 15L),
                TurnBlock.Text(id = "step_0_text", markdown = "Sunny.")
            )
        )

        dao.updateQAPairResult(
            qaPairId = pairId,
            answerText = "Sunny.",
            audioFilePaths = "",
            responseId = "resp-upd",
            model = "glm-5.3",
            reasoningEffort = "high",
            llmResponseSeconds = 2,
            answerTextRich = null,
            reasoningText = "Checking",
            toolCallsJson = null,
            timelineJson = TurnTimeline.toJson(timeline)
        )

        val updated = dao.getQAPairsForConversationOnce(convId).single()
        assertEquals(timeline, TurnTimeline.fromJson(updated.timelineJson))
        assertEquals(timeline, updated.resolvedTimeline())
    }

    @Test
    fun migration_7_8_addsTimelineJsonAndPreservesLegacyRows() {
        val name = "timeline-migration-v7-v8.db"
        context.getDatabasePath(name).let { file ->
            file.parentFile?.mkdirs()
            file.delete()
        }

        // Exact v7 schema as Room created it before adding QAPair.timelineJson.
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
            sqlite.execSQL(
                "CREATE TABLE conversation_memory (" +
                    "conversationId INTEGER NOT NULL, summary TEXT NOT NULL, keywords TEXT NOT NULL, " +
                    "model TEXT, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, " +
                    "PRIMARY KEY(conversationId), " +
                    "FOREIGN KEY(conversationId) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            sqlite.execSQL(
                "CREATE UNIQUE INDEX index_conversation_memory_conversationId " +
                    "ON conversation_memory (conversationId)"
            )
            sqlite.execSQL(
                "CREATE VIRTUAL TABLE conversation_memory_fts " +
                    "USING FTS4(summary TEXT NOT NULL, keywords TEXT NOT NULL, " +
                    "content=`conversation_memory`)"
            )

            sqlite.execSQL("INSERT INTO conversations (createdAt, isFavorite) VALUES (1700000000000, 1)")
            sqlite.execSQL(
                "INSERT INTO qa_pairs (conversationId, questionText, answerText, responseId, model, " +
                    "reasoningText, toolCallsJson, createdAt) " +
                    "VALUES (1, 'v7 question', 'v7 answer', 'resp-v7', 'glm-5.3', 'v7 reasoning', NULL, 1700000000000)"
            )
            sqlite.version = 7
        }

        val migrated = Room.databaseBuilder(context, SlothSpeakDatabase::class.java, name)
            .addMigrations(SlothSpeakDatabase.MIGRATION_7_8)
            .allowMainThreadQueries()
            .build()
        try {
            val columns = mutableMapOf<String, Pair<String, Int>>()
            migrated.openHelper.readableDatabase.query("PRAGMA table_info(qa_pairs)").use { cursor ->
                while (cursor.moveToNext()) {
                    columns[cursor.getString(cursor.getColumnIndexOrThrow("name"))] =
                        cursor.getString(cursor.getColumnIndexOrThrow("type")) to
                            cursor.getInt(cursor.getColumnIndexOrThrow("notnull"))
                }
            }
            assertEquals("TEXT" to 0, columns["timelineJson"])

            val dao = migrated.conversationDao()
            val legacy = runBlocking { dao.getQAPairsForConversationOnce(1L).single() }
            assertEquals("v7 question", legacy.questionText)
            assertEquals("v7 answer", legacy.answerText)
            assertEquals("v7 reasoning", legacy.reasoningText)
            assertNull(legacy.timelineJson)

            // Existing v7 row resolves smoothly via legacy fallback.
            val fallbackTimeline = legacy.resolvedTimeline()
            assertEquals(2, fallbackTimeline.blocks.size)
            assertTrue(fallbackTimeline.blocks[0] is TurnBlock.Thinking)
            assertTrue(fallbackTimeline.blocks[1] is TurnBlock.Text)

            // New v8 row with timelineJson persists and reads back cleanly.
            val v8Timeline = TurnTimeline(
                blocks = listOf(TurnBlock.Text(id = "tx-v8", markdown = "v8 answer")),
                wasStopped = true
            )
            runBlocking {
                dao.insertQAPair(
                    QAPair(
                        conversationId = 1L,
                        questionText = "v8 question",
                        answerText = "v8 answer",
                        responseId = "resp-v8",
                        model = "glm-5.3",
                        timelineJson = TurnTimeline.toJson(v8Timeline)
                    )
                )
            }
            val pairs = runBlocking { dao.getQAPairsForConversationOnce(1L) }
            assertEquals(2, pairs.size)
            assertEquals(v8Timeline, pairs.last().resolvedTimeline())
        } finally {
            migrated.close()
        }
    }

    @Test
    fun downgradeFromNewerSchema_failsFastWithoutWipingUserData() {
        val name = "downgrade-guard-v9-to-v8.db"
        val dbFile = context.getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()

        // Seed a database at a future schema version (v9) containing user conversations.
        SQLiteDatabase.openOrCreateDatabase(dbFile.path, null).use { sqlite ->
            sqlite.execSQL(
                "CREATE TABLE conversations (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "createdAt INTEGER NOT NULL, isFavorite INTEGER NOT NULL)"
            )
            sqlite.execSQL("INSERT INTO conversations (createdAt, isFavorite) VALUES (1700000000000, 1)")
            sqlite.version = 9
        }

        val downgraded = SlothSpeakDatabase.createBuilder(context, name)
            .allowMainThreadQueries()
            .build()
        try {
            var threw = false
            try {
                downgraded.openHelper.writableDatabase
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Expected Room to refuse destructive downgrade", threw)
        } finally {
            downgraded.close()
        }

        // Verify the existing row on disk was NOT wiped.
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            sqlite.rawQuery("SELECT COUNT(*) FROM conversations", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        }
    }
}
