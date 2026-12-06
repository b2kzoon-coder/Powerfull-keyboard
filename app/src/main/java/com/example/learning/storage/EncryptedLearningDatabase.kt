package com.example.learning.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.Looper
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.example.learning.privacy.DirectBootGuard
import java.io.File
import java.util.Arrays
import java.util.Locale
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/**
 * Factory abstraction that creates an encrypted [SupportSQLiteOpenHelper.Factory].
 *
 * Production strictly uses [DefaultSqlCipherFactoryProvider] backed by `net.zetetic:sqlcipher-android`.
 * Plaintext fallback is permanently prohibited in production.
 */
fun interface EncryptedOpenHelperFactoryProvider {
  fun createFactory(passphraseBytes: ByteArray): SupportSQLiteOpenHelper.Factory
}

/**
 * Production SQLCipher open-helper factory provider.
 *
 * Loads `libsqlcipher.so` and returns a [SupportOpenHelperFactory] configured with
 * `clearPassphrase = true` so SQLCipher zeroes its internal key copy immediately after open.
 * Fails closed with [LearningStorageException.EncryptionLibraryUnavailable] if native SQLCipher
 * cannot be loaded — NEVER falls back to plaintext SQLite.
 */
object DefaultSqlCipherFactoryProvider : EncryptedOpenHelperFactoryProvider {

  @Volatile
  private var nativeLibraryLoaded = false

  override fun createFactory(passphraseBytes: ByteArray): SupportSQLiteOpenHelper.Factory {
    if (passphraseBytes.isEmpty()) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted("Database passphrase cannot be empty.")
    }
    ensureSqlCipherLoaded()
    return try {
      SupportOpenHelperFactory(passphraseBytes, null, true)
    } catch (e: Throwable) {
      throw LearningStorageException.EncryptionLibraryUnavailable(
        message = "Failed to initialize SQLCipher SupportOpenHelperFactory.",
        cause = e,
      )
    }
  }

  private fun ensureSqlCipherLoaded() {
    if (nativeLibraryLoaded) return
    synchronized(this) {
      if (nativeLibraryLoaded) return
      try {
        System.loadLibrary("sqlcipher")
        nativeLibraryLoaded = true
      } catch (e: UnsatisfiedLinkError) {
        throw LearningStorageException.EncryptionLibraryUnavailable(
          message = "Native SQLCipher library could not be loaded; plaintext fallback is prohibited.",
          cause = e,
        )
      } catch (e: SecurityException) {
        throw LearningStorageException.EncryptionLibraryUnavailable(
          message = "Security manager blocked loading SQLCipher native library.",
          cause = e,
        )
      }
    }
  }
}

/**
 * Centralized, non-destructive Room migration registry for [EncryptedLearningDatabase].
 *
 * Schema Policy:
 * - Every future schema version increment MUST register an explicit [Migration] in [ALL_MIGRATIONS].
 * - `fallbackToDestructiveMigration()` is strictly forbidden.
 */
object LearningDatabaseMigrations {

  const val CURRENT_SCHEMA_VERSION: Int = 2

  /**
   * Non-destructive additive migration from schema v1 -> v2 introducing Stage A temporary
   * `learning_candidates` storage inside the encrypted SQLCipher vault.
   * Preserves all existing `learned_words`, `learned_phrases`, `personal_corrections`, and
   * `learning_metadata` rows completely untouched.
   */
  val MIGRATION_1_2: Migration =
    object : Migration(1, 2) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
          """
          CREATE TABLE IF NOT EXISTS `learning_candidates` (
            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `language_id` TEXT NOT NULL,
            `candidate_type` TEXT NOT NULL,
            `normalized_text` TEXT NOT NULL,
            `usage_count` INTEGER NOT NULL,
            `accepted_count` INTEGER NOT NULL,
            `first_observed_at` INTEGER NOT NULL,
            `last_observed_at` INTEGER NOT NULL,
            `session_count` INTEGER NOT NULL,
            `last_session_id` INTEGER NOT NULL,
            `qualification_status` TEXT NOT NULL
          )
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE UNIQUE INDEX IF NOT EXISTS `idx_learning_candidates_lang_type_text_unique`
          ON `learning_candidates` (`language_id`, `candidate_type`, `normalized_text`)
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE INDEX IF NOT EXISTS `idx_learning_candidates_lang_last_obs`
          ON `learning_candidates` (`language_id`, `last_observed_at`)
          """.trimIndent(),
        )
        db.execSQL(
          """
          CREATE INDEX IF NOT EXISTS `idx_learning_candidates_lang_rank`
          ON `learning_candidates` (`language_id`, `usage_count`, `session_count`, `last_observed_at`)
          """.trimIndent(),
        )
      }
    }

  /**
   * Explicit non-destructive migrations registered with Room.
   */
  val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

  /**
   * Validates that a continuous migration chain exists from [fromVersion] to [toVersion].
   */
  fun hasCompleteMigrationPath(
    migrations: Array<Migration>,
    fromVersion: Int,
    toVersion: Int,
  ): Boolean {
    if (fromVersion == toVersion) return true
    if (fromVersion > toVersion) return false
    var current = fromVersion
    val visited = HashSet<Int>()
    while (current < toVersion) {
      if (!visited.add(current)) return false
      val next =
        migrations
          .filter { it.startVersion == current && it.endVersion > current && it.endVersion <= toVersion }
          .maxByOrNull { it.endVersion }
          ?: return false
      current = next.endVersion
    }
    return current == toVersion
  }
}

/**
 * Encrypted, local-only Room database for the Personal Learning System.
 *
 * Architectural & Security Guarantees:
 * - Completely isolated from `voice_v3_dictionary.db`.
 * - Stored strictly inside Android's protected `noBackupFilesDir/personal_learning/personal_learning.db`
 *   (excluded from Android Auto Backup and Device-to-Device Transfer).
 * - Full database encryption via SQLCipher (`net.zetetic:sqlcipher-android`) with a random 256-bit
 *   key protected by Android Keystore AES-256-GCM ([LearningKeyManager]).
 * - NO `fallbackToDestructiveMigration()` and NO `allowMainThreadQueries()`.
 * - Fails closed on locked Direct Boot, invalid/missing key, missing SQLCipher, or DB corruption.
 * - Never logs database content or encryption keys.
 */
@Database(
  entities = [
    LearnedWordEntity::class,
    LearnedPhraseEntity::class,
    PersonalCorrectionEntity::class,
    LearningMetadataEntity::class,
    LearningCandidateEntity::class,
  ],
  version = LearningDatabaseMigrations.CURRENT_SCHEMA_VERSION,
  exportSchema = false,
)
abstract class EncryptedLearningDatabase : RoomDatabase() {

  abstract fun learningDao(): LearningStorageDao

  companion object {
    const val DATABASE_FILE_NAME = "personal_learning.db"
    const val CURRENT_SCHEMA_VERSION = LearningDatabaseMigrations.CURRENT_SCHEMA_VERSION

    /**
     * Resolves the protected internal no-backup database file path:
     * `<app_data>/no_backup/personal_learning/personal_learning.db`.
     */
    fun resolveDatabaseFile(context: Context): File {
      val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
      return File(vaultDir, DATABASE_FILE_NAME)
    }

    /**
     * Opens the encrypted database off the Main Thread after verifying Direct Boot unlock state,
     * unwrapping (or provisioning for a brand-new vault) the 256-bit database key, attaching the
     * SQLCipher [SupportOpenHelperFactory], and running SQLite integrity verification.
     *
     * Never silently falls back to plaintext SQLite and never recreates an existing corrupted DB.
     */
    fun openEncrypted(
      context: Context,
      keyManager: LearningKeyManager = LearningKeyManager(),
      factoryProvider: EncryptedOpenHelperFactoryProvider = DefaultSqlCipherFactoryProvider,
      migrations: Array<Migration> = LearningDatabaseMigrations.ALL_MIGRATIONS,
      databaseFileOverride: File? = null,
    ): EncryptedLearningDatabase {
      assertNotMainThread()

      if (!DirectBootGuard.isUserUnlocked(context)) {
        throw LearningStorageException.DirectBootLocked()
      }

      val appContext = context.applicationContext ?: context
      val dbFile = databaseFileOverride ?: resolveDatabaseFile(appContext)
      val parentDir = dbFile.parentFile
      if (parentDir != null && !parentDir.exists()) {
        if (!parentDir.mkdirs() && !parentDir.exists()) {
          throw LearningStorageException.KeystoreUnavailable("Unable to prepare protected storage directory.")
        }
        runCatching {
          parentDir.setReadable(false, false)
          parentDir.setWritable(false, false)
          parentDir.setExecutable(false, false)
          parentDir.setReadable(true, true)
          parentDir.setWritable(true, true)
          parentDir.setExecutable(true, true)
        }
      }

      val rawKey = keyManager.obtainOrCreateDatabaseKey(appContext, dbFile)
      val openHelperFactory =
        try {
          factoryProvider.createFactory(rawKey.copyOf())
        } finally {
          Arrays.fill(rawKey, 0.toByte())
        }

      val db =
        try {
          Room.databaseBuilder(
            appContext,
            EncryptedLearningDatabase::class.java,
            dbFile.absolutePath,
          )
            .openHelperFactory(openHelperFactory)
            .addMigrations(*migrations)
            .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
            .build()
        } catch (e: Throwable) {
          throw classifyDatabaseError(e)
        }

      try {
        verifyIntegrity(db)
      } catch (e: Throwable) {
        runCatching { db.close() }
        throw classifyDatabaseError(e)
      }

      return db
    }

    /**
     * Runs `PRAGMA quick_check` to detect page/header corruption or key mismatch immediately.
     */
    fun verifyIntegrity(database: EncryptedLearningDatabase): Boolean {
      assertNotMainThread()
      val sqliteDb: SupportSQLiteDatabase =
        try {
          database.openHelper.writableDatabase
        } catch (e: Throwable) {
          throw classifyDatabaseError(e)
        }

      return try {
        sqliteDb.query("PRAGMA quick_check").use { cursor ->
          if (!cursor.moveToFirst()) {
            throw LearningStorageException.DatabaseCorrupted("Integrity check returned no rows.")
          }
          val status = cursor.getString(0)?.trim()?.lowercase(Locale.ROOT).orEmpty()
          if (status != "ok") {
            throw LearningStorageException.DatabaseCorrupted("SQLite integrity check did not return ok.")
          }
          true
        }
      } catch (e: LearningStorageException) {
        throw e
      } catch (e: Throwable) {
        throw classifyDatabaseError(e)
      }
    }

    /**
     * Deletes the database file and its WAL/SHM/journal siblings ONLY during an explicit
     * user-initiated full data wipe.
     */
    internal fun deleteDatabaseArtifactsForUserReset(databaseFile: File) {
      val basePath = databaseFile.absolutePath
      listOf(
        databaseFile,
        File("$basePath-wal"),
        File("$basePath-shm"),
        File("$basePath-journal"),
      ).forEach { file ->
        if (file.exists()) {
          file.delete()
        }
      }
    }

    internal fun assertNotMainThread() {
      val isMain =
        try {
          Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
        } catch (_: Throwable) {
          false
        }
      if (isMain) {
        throw LearningStorageException.MainThreadAccessForbidden()
      }
    }

    internal fun classifyDatabaseError(error: Throwable): LearningStorageException {
      if (error is LearningStorageException) return error
      if (error is SQLiteDatabaseCorruptException) {
        return LearningStorageException.DatabaseCorrupted(cause = error)
      }
      val msg = error.message?.lowercase(Locale.ROOT).orEmpty()
      return when {
        msg.contains("file is not a database") ||
          msg.contains("hmac") ||
          msg.contains("wrong key") ||
          msg.contains("bad key") ||
          msg.contains("invalid key") ||
          msg.contains("decryption") -> {
          LearningStorageException.KeyInvalidatedOrCorrupted(cause = error)
        }
        msg.contains("malformed") || msg.contains("corrupt") || msg.contains("not a database") -> {
          LearningStorageException.DatabaseCorrupted(cause = error)
        }
        else -> {
          LearningStorageException.DatabaseCorrupted(
            message = "Encrypted database verification failed.",
            cause = error,
          )
        }
      }
    }
  }
}
