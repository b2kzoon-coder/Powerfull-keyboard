package com.example.voice.v3

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room Database for Voice Model V3 offline lexical storage.
 *
 * Database Safety Guarantees:
 * 1. NEVER uses destructive migration (`fallbackToDestructiveMigration` is strictly prohibited).
 * 2. Uses explicit Room [Migration] objects ([ALL_MIGRATIONS]).
 * 3. Stored in an isolated SQLite database file (`voice_v3_dictionary.db`) completely separate
 *    from all existing `SharedPreferences` and user settings.
 * 4. Lazily instantiated only when requested on background I/O threads; never blocks IME startup
 *    or executes queries on the Main Thread.
 */
@Database(
  entities = [
    DictionaryWordEntity::class,
    DictionaryPhraseEntity::class,
    DictionaryVersionEntity::class,
  ],
  version = VoiceV3DictionaryDatabase.CURRENT_SCHEMA_VERSION,
  exportSchema = false,
)
abstract class VoiceV3DictionaryDatabase : RoomDatabase() {

  abstract fun dictionaryDao(): DictionaryDao

  companion object {
    const val DATABASE_NAME = "voice_v3_dictionary.db"
    const val CURRENT_SCHEMA_VERSION = 2

    /**
     * Explicit non-destructive migration from schema v1 to v2.
     * Ensures all composite indexes for normalized words, language IDs, alternative spellings,
     * phrase matching, and phonetic variants exist without dropping any existing rows.
     */
    val MIGRATION_1_2: Migration =
      object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `dictionary_words` (
              `word_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
              `language_id` TEXT NOT NULL,
              `normalized_word` TEXT NOT NULL,
              `native_word` TEXT NOT NULL,
              `target_output` TEXT NOT NULL,
              `alternative_spelling` TEXT NOT NULL,
              `phonetic_variant` TEXT NOT NULL,
              `part_of_speech` TEXT NOT NULL,
              `is_verified` INTEGER NOT NULL,
              `priority_weight` INTEGER NOT NULL,
              `dictionary_version` INTEGER NOT NULL
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `idx_words_lang_norm_unique` ON `dictionary_words` (`language_id`, `normalized_word`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_words_lang_norm_verified` ON `dictionary_words` (`language_id`, `normalized_word`, `is_verified`, `priority_weight`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_words_lang_verified` ON `dictionary_words` (`language_id`, `is_verified`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_words_lang_alt_spelling` ON `dictionary_words` (`language_id`, `alternative_spelling`, `is_verified`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_words_lang_phonetic` ON `dictionary_words` (`language_id`, `phonetic_variant`, `is_verified`)"
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `dictionary_phrases` (
              `phrase_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
              `language_id` TEXT NOT NULL,
              `anchor_word` TEXT NOT NULL,
              `token_count` INTEGER NOT NULL,
              `normalized_phrase` TEXT NOT NULL,
              `target_output_phrase` TEXT NOT NULL,
              `alternative_phrase` TEXT NOT NULL,
              `phonetic_variant` TEXT NOT NULL,
              `is_interrogative` INTEGER NOT NULL,
              `is_verified` INTEGER NOT NULL,
              `priority_weight` INTEGER NOT NULL,
              `dictionary_version` INTEGER NOT NULL
            )
            """.trimIndent()
          )
          db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `idx_phrases_lang_norm_unique` ON `dictionary_phrases` (`language_id`, `normalized_phrase`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_phrases_lang_anchor` ON `dictionary_phrases` (`language_id`, `anchor_word`, `token_count`, `is_verified`, `priority_weight`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_phrases_lang_verified` ON `dictionary_phrases` (`language_id`, `is_verified`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_phrases_lang_alt` ON `dictionary_phrases` (`language_id`, `alternative_phrase`, `is_verified`)"
          )
          db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_phrases_lang_phonetic` ON `dictionary_phrases` (`language_id`, `phonetic_variant`, `is_verified`)"
          )

          db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `dictionary_version_metadata` (
              `language_id` TEXT NOT NULL,
              `dictionary_version` INTEGER NOT NULL,
              `schema_version` INTEGER NOT NULL,
              `verified_word_count` INTEGER NOT NULL,
              `unverified_word_count` INTEGER NOT NULL,
              `verified_phrase_count` INTEGER NOT NULL,
              `unverified_phrase_count` INTEGER NOT NULL,
              `target_word_capacity` INTEGER NOT NULL,
              `target_phrase_capacity` INTEGER NOT NULL,
              `output_format` TEXT NOT NULL,
              `content_checksum` TEXT NOT NULL,
              `installed_at_epoch_ms` INTEGER NOT NULL,
              PRIMARY KEY(`language_id`)
            )
            """.trimIndent()
          )
        }
      }

    val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

    @Volatile private var INSTANCE: VoiceV3DictionaryDatabase? = null

    /**
     * Returns the singleton [VoiceV3DictionaryDatabase] instance, creating it lazily if needed.
     * Does NOT enable `allowMainThreadQueries()` and does NOT enable `fallbackToDestructiveMigration()`.
     */
    fun getInstance(context: Context): VoiceV3DictionaryDatabase {
      return INSTANCE
        ?: synchronized(this) {
          INSTANCE
            ?: buildDatabase(context.applicationContext ?: context).also { INSTANCE = it }
        }
    }

    private fun buildDatabase(context: Context): VoiceV3DictionaryDatabase {
      return Room.databaseBuilder(
          context,
          VoiceV3DictionaryDatabase::class.java,
          DATABASE_NAME,
        )
        .addMigrations(*ALL_MIGRATIONS)
        .build()
    }

    /**
     * Creates an isolated in-memory or custom file-backed instance for deterministic testing
     * with explicit migrations registered.
     */
    internal fun createInMemoryForTesting(context: Context): VoiceV3DictionaryDatabase {
      return Room.inMemoryDatabaseBuilder(
          context.applicationContext ?: context,
          VoiceV3DictionaryDatabase::class.java,
        )
        .addMigrations(*ALL_MIGRATIONS)
        .build()
    }
  }
}
