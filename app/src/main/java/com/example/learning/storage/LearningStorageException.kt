package com.example.learning.storage

import com.example.learning.privacy.FieldRejectionReason
import com.example.learning.privacy.TokenRejectionReason

/**
 * Fail-closed exception hierarchy for the encrypted offline Personal Learning storage layer.
 *
 * Security Invariant:
 * - Exception messages NEVER contain raw encryption key material, passphrases, typed words,
 *   phrases, corrections, or sensitive field metadata.
 */
sealed class LearningStorageException(
  message: String,
  cause: Throwable? = null,
) : Exception(message, cause) {

  /** Device is still in Direct Boot locked state (`UserManagerCompat.isUserUnlocked == false`). */
  class DirectBootLocked(
    message: String = "Personal Learning storage is unavailable while device is locked.",
  ) : LearningStorageException(message)

  /** Android Keystore provider is unavailable or failed to initialize. */
  class KeystoreUnavailable(
    message: String = "Android Keystore is unavailable for Personal Learning encryption.",
    cause: Throwable? = null,
  ) : LearningStorageException(message, cause)

  /**
   * Key wrapping/unwrapping failed, the Keystore master key was invalidated, or an existing
   * encrypted database was found without its matching wrapped key.
   *
   * Recovery Policy: NEVER silently regenerate keys or recreate an existing encrypted database.
   */
  class KeyInvalidatedOrCorrupted(
    message: String = "Personal Learning encryption key is invalid, missing, or invalidated.",
    cause: Throwable? = null,
  ) : LearningStorageException(message, cause)

  /**
   * Native SQLCipher library could not be loaded or initialized.
   *
   * Recovery Policy: NEVER fall back to plaintext SQLite.
   */
  class EncryptionLibraryUnavailable(
    message: String = "Encrypted SQLite engine (SQLCipher) is unavailable; plaintext fallback is prohibited.",
    cause: Throwable? = null,
  ) : LearningStorageException(message, cause)

  /**
   * Database file failed integrity verification or reported corruption.
   *
   * Recovery Policy: NEVER automatically delete or overwrite existing user data.
   */
  class DatabaseCorrupted(
    message: String = "Personal Learning encrypted database failed integrity verification.",
    cause: Throwable? = null,
  ) : LearningStorageException(message, cause)

  /** Entry was rejected by Phase 1 [com.example.learning.privacy.PersonalLearningPrivacyGuard] or [com.example.learning.privacy.SensitiveTokenFilter]. */
  class PrivacyRejected(
    val fieldReason: FieldRejectionReason? = null,
    val tokenReason: TokenRejectionReason? = null,
    message: String = "Personal Learning entry rejected by privacy guard.",
  ) : LearningStorageException(message)

  /** Storage operation attempted synchronously on the Android Main Thread. */
  class MainThreadAccessForbidden(
    message: String = "Personal Learning storage operations must never run on the Main Thread.",
  ) : LearningStorageException(message)
}
