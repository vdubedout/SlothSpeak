package com.slothspeak.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.slothspeak.data.db.entities.ConversationMemory
import kotlinx.coroutines.flow.Flow

/**
 * A conversation row plus the memory that belongs to it (issue #18). [summary] / [keywords] /
 * [updatedAt] are null when no memory has been generated yet.
 */
data class ConversationMemoryOverview(
    val conversationId: Long,
    val createdAt: Long,
    val isFavorite: Boolean,
    val title: String?,
    val summary: String?,
    val keywords: String?,
    val updatedAt: Long?
)

/**
 * Persistence and search for [ConversationMemory] (issue #18).
 *
 * Search combines the FTS4 index with a case-insensitive `LIKE` fallback: FTS matches whole
 * tokens, while `LIKE` also finds partial words and punctuation patterns. Every query binds
 * its arguments, so untrusted model input can never inject SQL.
 */
@Dao
interface ConversationMemoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(memory: ConversationMemory)

    @Query("SELECT * FROM conversation_memory WHERE conversationId = :conversationId")
    suspend fun getMemory(conversationId: Long): ConversationMemory?

    @Query("SELECT * FROM conversation_memory WHERE conversationId = :conversationId")
    fun observeMemory(conversationId: Long): Flow<ConversationMemory?>

    /** Every conversation, newest first, joined with its memory (if any). */
    @Query(
        """
        SELECT c.id AS conversationId,
               c.createdAt AS createdAt,
               c.isFavorite AS isFavorite,
               (SELECT q.questionText FROM qa_pairs q
                WHERE q.conversationId = c.id
                ORDER BY q.createdAt ASC LIMIT 1) AS title,
               m.summary AS summary,
               m.keywords AS keywords,
               m.updatedAt AS updatedAt
        FROM conversations c
        LEFT JOIN conversation_memory m ON m.conversationId = c.id
        ORDER BY c.createdAt DESC
        """
    )
    fun observeConversationOverviews(): Flow<List<ConversationMemoryOverview>>

    /**
     * FTS4 token search over summary + keywords. [ftsQuery] must already be sanitised by
     * [com.slothspeak.tools.plugins.MemoryToolsPlugin.sanitizeFtsQuery] so FTS operators or
     * quotes in model input can never make SQLite throw.
     */
    @Query(
        """
        SELECT conversation_memory.*
        FROM conversation_memory
        INNER JOIN conversation_memory_fts
            ON conversation_memory.rowid = conversation_memory_fts.rowid
        WHERE conversation_memory_fts MATCH :ftsQuery
        ORDER BY conversation_memory.updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun searchByFts(ftsQuery: String, limit: Int): List<ConversationMemory>

    /**
     * Case-insensitive substring search over summary + keywords. [pattern] is escaped for
     * `LIKE` (`%`, `_` and `\`) by the caller; it is bound, never concatenated into SQL.
     */
    @Query(
        """
        SELECT * FROM conversation_memory
        WHERE LOWER(summary) LIKE '%' || LOWER(:pattern) || '%' ESCAPE '\'
           OR LOWER(keywords) LIKE '%' || LOWER(:pattern) || '%' ESCAPE '\'
        ORDER BY updatedAt DESC
        LIMIT :limit
        """
    )
    suspend fun searchByLike(pattern: String, limit: Int): List<ConversationMemory>

    @Query("DELETE FROM conversation_memory WHERE conversationId = :conversationId")
    suspend fun deleteMemory(conversationId: Long)

    @Query("DELETE FROM conversation_memory")
    suspend fun deleteAllMemories()

    @Query("SELECT COUNT(*) FROM conversation_memory")
    suspend fun getMemoryCount(): Int
}
