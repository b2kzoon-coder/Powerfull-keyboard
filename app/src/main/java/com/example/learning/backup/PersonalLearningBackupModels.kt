package com.example.learning.backup

import androidx.compose.runtime.Immutable
import com.example.learning.storage.LearnedPhraseEntity
import com.example.learning.storage.LearnedWordEntity
import com.example.learning.storage.LearningMetadataEntity
import com.example.learning.storage.PersonalCorrectionEntity

/**
 * Portable representation of exported Personal Learning data (Phase 7).
 * Contains only vocabulary, phrases, approved corrections, and language metadata.
 * Never includes raw text messages, voice recordings, device keystore keys, or unrelated settings.
 */
@Immutable
data class PersonalLearningBackupPayload(
  val version: Int = 1,
  val appVersion: String = "2.0.5",
  val exportedAt: Long = System.currentTimeMillis(),
  val metadata: List<LearningMetadataEntity> = emptyList(),
  val words: List<LearnedWordEntity> = emptyList(),
  val phrases: List<LearnedPhraseEntity> = emptyList(),
  val corrections: List<PersonalCorrectionEntity> = emptyList(),
) {
  val totalItemCount: Int
    get() = words.size + phrases.size + corrections.size
}

/**
 * Metadata summary of a decrypted backup file presented to the user prior to restoration.
 */
@Immutable
data class PersonalLearningBackupSummary(
  val version: Int,
  val appVersion: String,
  val exportedAt: Long,
  val wordCount: Int,
  val phraseCount: Int,
  val correctionCount: Int,
  val languageCount: Int,
  val languages: List<String>,
) {
  val totalItems: Int
    get() = wordCount + phraseCount + correctionCount
}

/**
 * Restoration mode selected by the user for importing Personal Learning data.
 */
enum class BackupImportMode {
  /**
   * Preserves existing local data and adds missing records from the backup.
   * Duplicate records resolve via deterministic conflict resolution (taking maximum usage/recency)
   * to strictly avoid inflating frequencies on repeated imports.
   *
   * Architectural Note: Because the schema stores aggregate counters rather than per-device
   * event logs or vector clocks, merging two independently updated devices takes
   * `max(existing, imported)` rather than summing counts so repeated imports remain strictly
   * idempotent.
   */
  MERGE,

  /**
   * Replaces all existing Personal Learning records in the local database with the imported data.
   * Completely atomic and transactional; never deletes unrelated application settings.
   */
  REPLACE,
}

/**
 * Outcome status for backup export or import operations.
 */
enum class BackupOperationStatus {
  SUCCESS,
  INVALID_PASSWORD,
  CORRUPTED_FILE,
  UNSUPPORTED_VERSION,
  FILE_TOO_LARGE,
  INVALID_DATA,
  DIRECT_BOOT_LOCKED,
  STORAGE_UNAVAILABLE,
  CANCELLED,
}

/**
 * Outcome report returned after an export operation.
 */
@Immutable
data class BackupExportResult(
  val status: BackupOperationStatus,
  val totalWords: Int = 0,
  val totalPhrases: Int = 0,
  val totalCorrections: Int = 0,
  val byteCount: Long = 0L,
  val incompleteFileCleanedUp: Boolean = false,
  val errorMessage: String? = null,
) {
  val isSuccess: Boolean
    get() = status == BackupOperationStatus.SUCCESS
}

/**
 * Outcome report returned after an import operation.
 */
@Immutable
data class BackupImportResult(
  val status: BackupOperationStatus,
  val mode: BackupImportMode = BackupImportMode.MERGE,
  val importedWords: Int = 0,
  val importedPhrases: Int = 0,
  val importedCorrections: Int = 0,
  val errorMessage: String? = null,
) {
  val isSuccess: Boolean
    get() = status == BackupOperationStatus.SUCCESS
}

/**
 * Sealed exceptions for password-based cryptographic backup failures.
 */
sealed class BackupCryptoException(message: String, cause: Throwable? = null) :
  Exception(message, cause) {

  class InvalidMagicOrFormat(message: String) :
    BackupCryptoException(message)

  class UnsupportedVersion(val version: Int, message: String) :
    BackupCryptoException(message)

  class FileTooLarge(val byteCount: Long, val maxBytes: Int, message: String) :
    BackupCryptoException(message)

  class InvalidPasswordOrCorrupted(message: String, cause: Throwable? = null) :
    BackupCryptoException(message, cause)

  class SerializationError(message: String, cause: Throwable? = null) :
    BackupCryptoException(message, cause)

  class ValidationError(message: String, cause: Throwable? = null) :
    BackupCryptoException(message, cause)
}

/**
 * Operational status of the One-Time Setup + Continuous Automatic Encrypted Backup system.
 */
enum class AutoBackupStatus {
  NOT_CONFIGURED,
  IDLE_SYNCED,
  SYNCING,
  PENDING_RETRY,
  ERROR_PERMISSION_REVOKED,
  ERROR_STORAGE_UNAVAILABLE,
  ERROR_KEY_UNAVAILABLE,
  DIRECT_BOOT_LOCKED,
}

/**
 * Immutable snapshot of the Continuous Automatic Encrypted Backup configuration and runtime state.
 */
@Immutable
data class AutoBackupState(
  val isConfigured: Boolean = false,
  val folderUriString: String = "",
  val backupDocumentUriString: String = "",
  val backupFileName: String = DEFAULT_AUTO_BACKUP_FILE_NAME,
  val lastBackupAtMs: Long = 0L,
  val lastSyncedGeneration: Long = 0L,
  val pendingGeneration: Long = 0L,
  val status: AutoBackupStatus = AutoBackupStatus.NOT_CONFIGURED,
  val lastErrorMessage: String? = null,
  val consecutiveFailures: Int = 0,
  val totalWordsInLastBackup: Int = 0,
  val totalPhrasesInLastBackup: Int = 0,
  val totalCorrectionsInLastBackup: Int = 0,
) {
  val hasPendingSync: Boolean
    get() = isConfigured && pendingGeneration > lastSyncedGeneration

  companion object {
    const val DEFAULT_AUTO_BACKUP_FILE_NAME: String = "ComposeSwift_Learning_Backup.cskbackup"
  }
}

/**
 * Authentication status returned by the Personal Learning Dashboard Privacy Lock.
 */
enum class DashboardAuthResult {
  SUCCESS,
  INVALID_PASSWORD,
  RATE_LIMITED,
  PASSWORD_TOO_SHORT,
  PASSWORD_MISMATCH,
  NOT_CONFIGURED,
  DIRECT_BOOT_LOCKED,
  STORAGE_ERROR,
}

/**
 * Sanitized authentication outcome returned when unlocking or configuring the Personal Learning
 * Dashboard and Shared Backup Password.
 */
@Immutable
data class DashboardAuthOutcome(
  val result: DashboardAuthResult,
  val failedAttempts: Int = 0,
  val remainingLockoutMs: Long = 0L,
  val errorMessage: String? = null,
) {
  val isSuccess: Boolean
    get() = result == DashboardAuthResult.SUCCESS
}

