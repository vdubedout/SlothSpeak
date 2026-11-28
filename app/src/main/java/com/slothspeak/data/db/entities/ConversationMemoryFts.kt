package com.slothspeak.data.db.entities

import androidx.room.Entity
import androidx.room.Fts4

/**
 * FTS4 index over [ConversationMemory] (issue #18) for fast grep-like memory search.
 *
 * External-content FTS table: Room keeps it in sync with `conversation_memory` through the
 * `room_fts_content_sync_conversation_memory_fts_*` triggers. Its `rowid` is the content
 * table's `rowid`, which equals `conversation_memory.conversationId` (an `INTEGER PRIMARY KEY`
 * alias).
 */
@Fts4(contentEntity = ConversationMemory::class)
@Entity(tableName = "conversation_memory_fts")
data class ConversationMemoryFts(
    val summary: String,
    val keywords: String
)
