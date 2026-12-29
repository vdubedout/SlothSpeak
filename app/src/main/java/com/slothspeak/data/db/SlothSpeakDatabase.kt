package com.slothspeak.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.slothspeak.data.db.entities.Conversation
import com.slothspeak.data.db.entities.ConversationMemory
import com.slothspeak.data.db.entities.ConversationMemoryFts
import com.slothspeak.data.db.entities.QAPair

@Database(
    entities = [Conversation::class, QAPair::class, ConversationMemory::class, ConversationMemoryFts::class],
    version = 8,
    exportSchema = false
)
abstract class SlothSpeakDatabase : RoomDatabase() {

    abstract fun conversationDao(): ConversationDao

    abstract fun conversationMemoryDao(): ConversationMemoryDao

    companion object {
        @Volatile
        private var INSTANCE: SlothSpeakDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN reasoningEffort TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN llmResponseSeconds INTEGER DEFAULT NULL")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN answerTextRich TEXT DEFAULT NULL")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN reasoningText TEXT DEFAULT NULL")
            }
        }

        /** Adds the persisted tool trace (`ToolTraceEntry` JSON array) of an answer. */
        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN toolCallsJson TEXT DEFAULT NULL")
            }
        }

        /** Adds per-conversation memory and its FTS4 index (issue #18). */
        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversation_memory` (" +
                        "`conversationId` INTEGER NOT NULL, " +
                        "`summary` TEXT NOT NULL, " +
                        "`keywords` TEXT NOT NULL, " +
                        "`model` TEXT, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`conversationId`), " +
                        "FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_conversation_memory_conversationId` " +
                        "ON `conversation_memory` (`conversationId`)"
                )
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `conversation_memory_fts` " +
                        "USING FTS4(`summary` TEXT NOT NULL, `keywords` TEXT NOT NULL, " +
                        "content=`conversation_memory`)"
                )
                // Room-generated external-content sync triggers.
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_conversation_memory_fts_BEFORE_UPDATE` " +
                        "BEFORE UPDATE ON `conversation_memory` BEGIN " +
                        "DELETE FROM `conversation_memory_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_conversation_memory_fts_BEFORE_DELETE` " +
                        "BEFORE DELETE ON `conversation_memory` BEGIN " +
                        "DELETE FROM `conversation_memory_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_conversation_memory_fts_AFTER_UPDATE` " +
                        "AFTER UPDATE ON `conversation_memory` BEGIN " +
                        "INSERT INTO `conversation_memory_fts`(`docid`, `summary`, `keywords`) " +
                        "VALUES (NEW.`rowid`, NEW.`summary`, NEW.`keywords`); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_conversation_memory_fts_AFTER_INSERT` " +
                        "AFTER INSERT ON `conversation_memory` BEGIN " +
                        "INSERT INTO `conversation_memory_fts`(`docid`, `summary`, `keywords`) " +
                        "VALUES (NEW.`rowid`, NEW.`summary`, NEW.`keywords`); END"
                )
            }
        }

        /** Adds the persisted `TurnTimeline` JSON column to `qa_pairs` (issue #35). */
        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE qa_pairs ADD COLUMN timelineJson TEXT DEFAULT NULL")
            }
        }

        internal const val DB_NAME = "slothspeak_db"

        /**
         * Builds a [SlothSpeakDatabase] with explicit migrations only — destructive migration is
         * deliberately disabled so a schema downgrade (e.g. installing an older branch over a
         * newer database) or a missing migration can never silently wipe user conversations or
         * memory.
         */
        internal fun createBuilder(
            context: Context,
            name: String = DB_NAME
        ): Builder<SlothSpeakDatabase> = Room.databaseBuilder(
            context.applicationContext,
            SlothSpeakDatabase::class.java,
            name
        ).addMigrations(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8
        )

        fun getInstance(context: Context): SlothSpeakDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: createBuilder(context)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
