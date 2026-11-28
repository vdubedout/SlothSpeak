package com.slothspeak.data.db.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Compact, LLM-generated memory of one conversation (issue #18).
 *
 * One row per conversation: a short summary plus comma-separated keywords, regenerated in
 * the background after each completed answer. The row is deleted together with its
 * [Conversation] (`CASCADE`), so clearing history never leaves orphaned memories.
 */
@Entity(
    tableName = "conversation_memory",
    foreignKeys = [
        ForeignKey(
            entity = Conversation::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conversationId"], unique = true)]
)
data class ConversationMemory(
    @PrimaryKey
    val conversationId: Long,
    /** Concise resume of the conversation (about 30 words). */
    val summary: String,
    /** Comma-separated keywords for grep-like memory search. */
    val keywords: String,
    /** Model that produced the summary, when known. */
    val model: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
