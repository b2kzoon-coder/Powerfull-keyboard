package com.example.learning.backup

import android.content.Context
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.AndroidKeyStoreAesGcmWrapper
import com.example.learning.storage.KeyWrappingCipher
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.WrappedKeyBlob
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages the unified Personal Learning password verification material, Dashboard session unlock
 * lifecycle, authentication attempt rate limiting, and the Android Keystore-wrapped automatic
 * backup encryption key (v2.0.5 Two Critical Fixes).
 *
 * Security Guarantees:
 * - **Single Shared Password, Separated Cryptographic Keys**:
 *   - Domain 1 (Dashboard Authentication): Uses a dedicated 16-byte random `authSalt` and
 *     PBKDF2-HMAC-SHA256 (`65,536` iterations, 256-bit output) to derive `authVerifierHash`,
 *     verified exclusively with constant-time [MessageDigest.isEqual].
 *   - Domain 2 (Automatic Backup Encryption): Uses a distinct 16-byte random `backupKdfSalt` and
 *     PBKDF2-HMAC-SHA256 (`65,536` iterations, 256-bit output) to derive `backupAesKey`, which is
 *     immediately wrapped via Android Keystore AES-256-GCM ([KeyWrappingCipher]) and zeroed from
 *     RAM. Because the `.cskbackup` header embeds `backupKdfSalt` and `backupIterations`, any
 *     device running [PersonalLearningBackupCrypto.decryptBackup] with the user's password derives
 *     the exact same 256-bit AES key and restores the automatic backup seamlessly.
 * - **Zero Plaintext Password Storage**: The user's password is never stored in plaintext on disk
 *   or retained in memory after `configureOrUpdateSharedPassword` / `unlockDashboard` completes.
 * - **Rate Limiting**: Persists consecutive failed authentication attempts and cooldown lockout
 *   timestamps inside `context.noBackupFilesDir/personal_learning/` so closing or recreating the
 *   screen cannot bypass rate limiting.
 * - **Session Lock & Inactivity Timeout**: Automatically locks the dashboard when the user leaves
 *   the screen (`lockDashboard()`) or when [inactivityTimeoutMs] elapses since the last interaction.
 */
class PersonalLearningSecurityManager(
  context: Context,
  private val keyWrapper: KeyWrappingCipher =
    AndroidKeyStoreAesGcmWrapper(keyAlias = AUTO_BACKUP_KEYSTORE_ALIAS),
  private val clock: () -> Long = { System.currentTimeMillis() },
  @Volatile var inactivityTimeoutMs: Long = DEFAULT_INACTIVITY_TIMEOUT_MS,
  private val pbkdf2Iterations: Int = PersonalLearningBackupCrypto.DEFAULT_PBKDF2_ITERATIONS,
) {

  private val appContext: Context = context.applicationContext ?: context
  private val lock = Any()
  private val secureRandom = SecureRandom()

  @Volatile private var dashboardUnlocked: Boolean = false
  @Volatile private var lastInteractionAtMs: Long = 0L

  // Transient in-memory derived backup key material held ONLY while the Dashboard session is unlocked.
  // Immediately zeroized when the Dashboard locks, times out, or the application exits.
  private var unlockedSessionBackupAesKey: ByteArray? = null
  private var unlockedSessionBackupKdfSalt: ByteArray? = null
  private var unlockedSessionBackupIterations: Int = 0

  private data class PersistedSecurityVault(
    val version: Int,
    val authSalt: ByteArray,
    val authIterations: Int,
    val authVerifierHash: ByteArray,
    val backupKdfSalt: ByteArray,
    val backupIterations: Int,
    val wrappedBackupKey: WrappedKeyBlob,
    val failedAttempts: Int,
    val lockoutUntilMs: Long,
    val updatedAtMs: Long,
  )

  private val _isUnlockedFlow = MutableStateFlow(false)
  val isUnlockedFlow: StateFlow<Boolean> = _isUnlockedFlow.asStateFlow()

  init {
    refreshLockStateSnapshot()
  }

  private fun vaultDirectory(): File =
    File(appContext.noBackupFilesDir, LearningKeyManager.VAULT_DIR_NAME)

  internal fun securityVaultFile(): File = File(vaultDirectory(), SECURITY_VAULT_FILE_NAME)

  /**
   * Returns `true` if the shared Personal Learning & Backup password has been configured.
   */
  fun isPasswordConfigured(): Boolean =
    synchronized(lock) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return false
      readVaultOrNull() != null
    }

  /**
   * Returns `true` if the Personal Learning Dashboard is currently unlocked and the inactivity
   * timeout has not expired. If the inactivity timeout has elapsed, automatically locks the
   * dashboard, clears sensitive in-memory session key material, and returns `false`.
   */
  fun isDashboardUnlocked(nowMs: Long = clock()): Boolean =
    synchronized(lock) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        lockDashboardInternal()
        return false
      }
      if (!dashboardUnlocked) {
        return false
      }
      val elapsed = nowMs - lastInteractionAtMs
      if (inactivityTimeoutMs > 0L && elapsed >= inactivityTimeoutMs) {
        lockDashboardInternal()
        return false
      }
      true
    }

  /**
   * Records user activity on the unlocked Personal Learning Dashboard to extend the session window.
   */
  fun recordDashboardInteraction(nowMs: Long = clock()) {
    synchronized(lock) {
      if (dashboardUnlocked) {
        val elapsed = nowMs - lastInteractionAtMs
        if (inactivityTimeoutMs > 0L && elapsed >= inactivityTimeoutMs) {
          lockDashboardInternal()
        } else {
          lastInteractionAtMs = nowMs
        }
      }
    }
  }

  /**
   * Immediately locks the Personal Learning Dashboard session and zeroes any in-memory session key material.
   */
  fun lockDashboard() {
    synchronized(lock) {
      lockDashboardInternal()
    }
  }

  private fun lockDashboardInternal() {
    dashboardUnlocked = false
    lastInteractionAtMs = 0L
    clearUnlockedSessionBackupKeyLocked()
    _isUnlockedFlow.value = false
  }

  private fun cacheUnlockedSessionBackupKeyLocked(
    rawKeyBytes: ByteArray,
    saltBytes: ByteArray,
    iterations: Int,
  ) {
    clearUnlockedSessionBackupKeyLocked()
    unlockedSessionBackupAesKey = rawKeyBytes.copyOf()
    unlockedSessionBackupKdfSalt = saltBytes.copyOf()
    unlockedSessionBackupIterations = iterations
  }

  private fun clearUnlockedSessionBackupKeyLocked() {
    unlockedSessionBackupAesKey?.let { Arrays.fill(it, 0.toByte()) }
    unlockedSessionBackupAesKey = null
    unlockedSessionBackupKdfSalt?.let { Arrays.fill(it, 0.toByte()) }
    unlockedSessionBackupKdfSalt = null
    unlockedSessionBackupIterations = 0
  }

  /**
   * Diagnostic check for automated tests verifying whether transient in-memory session key material
   * is currently present (`true` while unlocked, `false` immediately after locking or timeout).
   */
  internal fun hasUnlockedSessionBackupKeyInMemoryForTesting(): Boolean =
    synchronized(lock) {
      val key = unlockedSessionBackupAesKey
      key != null && key.any { it != 0.toByte() }
    }

  private fun refreshLockStateSnapshot() {
    _isUnlockedFlow.value = dashboardUnlocked
  }

  /**
   * Normalizes the persisted vault if a previous 30-second cooldown has expired at [nowMs],
   * automatically resetting `failedAttempts` to `0` and `lockoutUntilMs` to `0L` so that the
   * user receives a fresh set of 3 attempts after cooldown expiry.
   */
  private fun resolveVaultResettingExpiredCooldownLocked(
    rawVault: PersistedSecurityVault,
    nowMs: Long,
  ): PersistedSecurityVault {
    if (rawVault.lockoutUntilMs > 0L && nowMs >= rawVault.lockoutUntilMs) {
      val resetVault =
        rawVault.copy(
          failedAttempts = 0,
          lockoutUntilMs = 0L,
          updatedAtMs = nowMs,
        )
      runCatching { writeVaultAtomically(resetVault) }
      return resetVault
    }
    return rawVault
  }

  /**
   * Returns current rate-limit status `(failedAttempts, remainingLockoutMs)` at [nowMs].
   * If an active cooldown has expired (`nowMs >= lockoutUntilMs`), resets the failed-attempt
   * counter to `0` and returns `0 to 0L`.
   */
  fun getAuthLockoutStatus(nowMs: Long = clock()): Pair<Int, Long> =
    synchronized(lock) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return 0 to 0L
      val rawVault = readVaultOrNull() ?: return 0 to 0L
      val vault = resolveVaultResettingExpiredCooldownLocked(rawVault, nowMs)
      val remaining = (vault.lockoutUntilMs - nowMs).coerceAtLeast(0L)
      vault.failedAttempts to remaining
    }

  /**
   * Configures the shared Personal Learning & Backup password for the first time, or updates it
   * once verified.
   *
   * Derives two cryptographically separated keys from [newPassword]:
   * 1. `authVerifierHash` using `authSalt` (for Dashboard unlock verification).
   * 2. `backupAesKey` using a distinct `backupKdfSalt`, wrapped immediately with Android Keystore
   *    AES-256-GCM (`keyWrapper`) and wiped from temporary buffers.
   *
   * If [unlockSessionOnSuccess] is `true`, unlocks the Dashboard session and caches the derived
   * backup key in protected session memory until the Dashboard locks or times out.
   * Zeroes [newPassword] and [confirmPassword] in a `finally` block on all paths.
   */
  fun configureSharedPassword(
    newPassword: CharArray,
    confirmPassword: CharArray = newPassword.copyOf(),
    unlockSessionOnSuccess: Boolean = true,
    nowMs: Long = clock(),
  ): DashboardAuthOutcome {
    var authVerifier: ByteArray? = null
    var rawBackupAesKey: ByteArray? = null
    try {
      synchronized(lock) {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          return DashboardAuthOutcome(
            result = DashboardAuthResult.DIRECT_BOOT_LOCKED,
            errorMessage = "Device storage is locked (Direct Boot).",
          )
        }
        if (newPassword.size < MIN_PASSWORD_LENGTH) {
          return DashboardAuthOutcome(
            result = DashboardAuthResult.PASSWORD_TOO_SHORT,
            errorMessage = "Password must be at least $MIN_PASSWORD_LENGTH characters.",
          )
        }
        if (!Arrays.equals(newPassword, confirmPassword)) {
          return DashboardAuthOutcome(
            result = DashboardAuthResult.PASSWORD_MISMATCH,
            errorMessage = "Passwords do not match.",
          )
        }

        val authSalt = ByteArray(SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val backupKdfSalt = ByteArray(SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        if (backupKdfSalt.contentEquals(authSalt)) {
          backupKdfSalt[0] = (backupKdfSalt[0].toInt() xor 0x5A).toByte()
        }

        val iterations =
          pbkdf2Iterations.coerceIn(
            PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
            PersonalLearningBackupCrypto.MAX_PBKDF2_ITERATIONS,
          )

        authVerifier = derivePbkdf2Bytes(newPassword, authSalt, iterations)
        rawBackupAesKey = derivePbkdf2Bytes(newPassword, backupKdfSalt, iterations)
        val wrappedBackupKey = keyWrapper.wrap(rawBackupAesKey!!)

        val newVault =
          PersistedSecurityVault(
            version = VAULT_SCHEMA_VERSION,
            authSalt = authSalt,
            authIterations = iterations,
            authVerifierHash = authVerifier!!.copyOf(),
            backupKdfSalt = backupKdfSalt,
            backupIterations = iterations,
            wrappedBackupKey = wrappedBackupKey,
            failedAttempts = 0,
            lockoutUntilMs = 0L,
            updatedAtMs = nowMs,
          )
        writeVaultAtomically(newVault)

        if (unlockSessionOnSuccess) {
          dashboardUnlocked = true
          lastInteractionAtMs = nowMs
          cacheUnlockedSessionBackupKeyLocked(
            rawKeyBytes = rawBackupAesKey!!,
            saltBytes = backupKdfSalt,
            iterations = iterations,
          )
          _isUnlockedFlow.value = true
        } else {
          clearUnlockedSessionBackupKeyLocked()
        }
        return DashboardAuthOutcome(
          result = DashboardAuthResult.SUCCESS,
          failedAttempts = 0,
          remainingLockoutMs = 0L,
        )
      }
    } catch (_: Exception) {
      return DashboardAuthOutcome(
        result = DashboardAuthResult.STORAGE_ERROR,
        errorMessage = "Unable to securely initialize Personal Learning protection.",
      )
    } finally {
      authVerifier?.let { Arrays.fill(it, 0.toByte()) }
      rawBackupAesKey?.let { Arrays.fill(it, 0.toByte()) }
      Arrays.fill(newPassword, '\u0000')
      if (confirmPassword !== newPassword) {
        Arrays.fill(confirmPassword, '\u0000')
      }
    }
  }

  /**
   * Verifies [password] against the separated `authVerifierHash`, enforcing a fixed 30-second
   * cooldown after every 3 consecutive failed attempts.
   *
   * Zeroes [password] and any temporary derived verification bytes in a `finally` block.
   */
  fun unlockDashboard(
    password: CharArray,
    nowMs: Long = clock(),
  ): DashboardAuthOutcome {
    return verifySharedPasswordInternal(
      password = password,
      unlockDashboardOnSuccess = true,
      nowMs = nowMs,
    )
  }

  /**
   * Verifies [password] against the configured shared password (including rate limiting) without
   * changing the Dashboard session unlock state if [unlockDashboardOnSuccess] is `false`.
   */
  fun verifySharedPassword(
    password: CharArray,
    unlockDashboardOnSuccess: Boolean = false,
    nowMs: Long = clock(),
  ): DashboardAuthOutcome {
    return verifySharedPasswordInternal(
      password = password,
      unlockDashboardOnSuccess = unlockDashboardOnSuccess,
      nowMs = nowMs,
    )
  }

  private fun verifySharedPasswordInternal(
    password: CharArray,
    unlockDashboardOnSuccess: Boolean,
    nowMs: Long,
  ): DashboardAuthOutcome {
    var candidateVerifier: ByteArray? = null
    var unwrappedBackupKey: ByteArray? = null
    try {
      synchronized(lock) {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          lockDashboardInternal()
          return DashboardAuthOutcome(
            result = DashboardAuthResult.DIRECT_BOOT_LOCKED,
            errorMessage = "Device storage is locked (Direct Boot).",
          )
        }
        val rawVault =
          readVaultOrNull()
            ?: return DashboardAuthOutcome(
              result = DashboardAuthResult.NOT_CONFIGURED,
              errorMessage = "Personal Learning password has not been configured yet.",
            )

        val vault = resolveVaultResettingExpiredCooldownLocked(rawVault, nowMs)

        if (vault.lockoutUntilMs > nowMs) {
          val remainingMs = vault.lockoutUntilMs - nowMs
          val remainingSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(1L)
          return DashboardAuthOutcome(
            result = DashboardAuthResult.RATE_LIMITED,
            failedAttempts = vault.failedAttempts,
            remainingLockoutMs = remainingMs,
            errorMessage =
              "Too many incorrect password attempts. Try again in $remainingSec seconds.",
          )
        }

        if (password.isEmpty()) {
          return recordFailedAttemptLocked(vault, nowMs)
        }

        candidateVerifier =
          derivePbkdf2Bytes(
            password = password,
            salt = vault.authSalt,
            iterations = vault.authIterations,
          )
        val isMatch = MessageDigest.isEqual(candidateVerifier, vault.authVerifierHash)
        return if (isMatch) {
          if (vault.failedAttempts != 0 || vault.lockoutUntilMs != 0L) {
            writeVaultAtomically(
              vault.copy(
                failedAttempts = 0,
                lockoutUntilMs = 0L,
                updatedAtMs = nowMs,
              )
            )
          }
          if (unlockDashboardOnSuccess) {
            dashboardUnlocked = true
            lastInteractionAtMs = nowMs
            unwrappedBackupKey =
              runCatching { keyWrapper.unwrap(vault.wrappedBackupKey) }
                .getOrElse {
                  derivePbkdf2Bytes(
                    password = password,
                    salt = vault.backupKdfSalt,
                    iterations = vault.backupIterations,
                  )
                }
            cacheUnlockedSessionBackupKeyLocked(
              rawKeyBytes = unwrappedBackupKey!!,
              saltBytes = vault.backupKdfSalt,
              iterations = vault.backupIterations,
            )
            _isUnlockedFlow.value = true
          }
          DashboardAuthOutcome(
            result = DashboardAuthResult.SUCCESS,
            failedAttempts = 0,
            remainingLockoutMs = 0L,
          )
        } else {
          if (unlockDashboardOnSuccess) {
            lockDashboardInternal()
          }
          recordFailedAttemptLocked(vault, nowMs)
        }
      }
    } catch (_: Exception) {
      return DashboardAuthOutcome(
        result = DashboardAuthResult.STORAGE_ERROR,
        errorMessage = "Authentication verification failed due to a storage error.",
      )
    } finally {
      candidateVerifier?.let { Arrays.fill(it, 0.toByte()) }
      unwrappedBackupKey?.let { Arrays.fill(it, 0.toByte()) }
      Arrays.fill(password, '\u0000')
    }
  }

  private fun recordFailedAttemptLocked(
    vault: PersistedSecurityVault,
    nowMs: Long,
  ): DashboardAuthOutcome {
    val newFailedCount = vault.failedAttempts + 1
    val lockoutDurationMs = computeLockoutDurationMs(newFailedCount)
    val newLockoutUntilMs = if (lockoutDurationMs > 0L) nowMs + lockoutDurationMs else 0L
    runCatching {
      writeVaultAtomically(
        vault.copy(
          failedAttempts = newFailedCount,
          lockoutUntilMs = newLockoutUntilMs,
          updatedAtMs = nowMs,
        )
      )
    }
    return if (lockoutDurationMs > 0L) {
      val remainingSec = ((lockoutDurationMs + 999L) / 1000L).coerceAtLeast(1L)
      DashboardAuthOutcome(
        result = DashboardAuthResult.RATE_LIMITED,
        failedAttempts = newFailedCount,
        remainingLockoutMs = lockoutDurationMs,
        errorMessage =
          "Too many incorrect password attempts. Try again in $remainingSec seconds.",
      )
    } else {
      val attemptsLeft = (MAX_ATTEMPTS_BEFORE_LOCKOUT - newFailedCount).coerceAtLeast(1)
      DashboardAuthOutcome(
        result = DashboardAuthResult.INVALID_PASSWORD,
        failedAttempts = newFailedCount,
        remainingLockoutMs = 0L,
        errorMessage =
          "Incorrect password. $attemptsLeft attempt(s) remaining before 30-second cooldown.",
      )
    }
  }

  /**
   * Computes a fixed 30-second cooldown duration (`30,000 ms`) once [failedAttemptCount] reaches
   * [MAX_ATTEMPTS_BEFORE_LOCKOUT] (`3` consecutive failed attempts).
   * - Attempts 1..2: `0 ms` (immediate retry allowed)
   * - Attempt 3: `30,000 ms` (fixed 30-second cooldown; counter resets to 0 once cooldown expires)
   */
  internal fun computeLockoutDurationMs(failedAttemptCount: Int): Long {
    if (failedAttemptCount < MAX_ATTEMPTS_BEFORE_LOCKOUT) return 0L
    return BASE_LOCKOUT_DURATION_MS
  }

  /**
   * Encrypts [payload] using the authenticated session backup key (or the Android Keystore-wrapped
   * 256-bit automatic backup key) and its persisted PBKDF2 salt & iteration count, without
   * prompting the user for their password.
   *
   * Zeroes the temporary 32-byte key buffer in a `finally` block immediately after AES-256-GCM encryption.
   */
  fun encryptPayloadWithCachedBackupKey(
    payload: PersonalLearningBackupPayload,
  ): ByteArray {
    var workingKey: ByteArray? = null
    try {
      val (saltCopy, iterations) =
        synchronized(lock) {
          if (!DirectBootGuard.isUserUnlocked(appContext)) {
            throw LearningStorageException.DirectBootLocked()
          }
          val vault =
            readVaultOrNull()
              ?: throw IllegalStateException("Automatic backup encryption key is not configured.")
          val sessionKey = unlockedSessionBackupAesKey
          workingKey =
            if (dashboardUnlocked && sessionKey != null && sessionKey.size == KEY_LENGTH_BYTES) {
              sessionKey.copyOf()
            } else {
              keyWrapper.unwrap(vault.wrappedBackupKey)
            }
          vault.backupKdfSalt.copyOf() to vault.backupIterations
        }
      return PersonalLearningBackupCrypto.encryptBackupWithDerivedKey(
        payload = payload,
        derivedKeyBytes = workingKey!!,
        salt = saltCopy,
        iterations = iterations,
        clearKeyInput = true,
      )
    } finally {
      workingKey?.let { Arrays.fill(it, 0.toByte()) }
    }
  }

  /**
   * Decrypts and validates [encryptedBytes] using the authenticated session's backup key material
   * (or Keystore-wrapped backup key when unlocked) without prompting for a second password.
   *
   * If [encryptedBytes] was encrypted with a different salt or password (e.g. a backup transferred
   * from a different device with a different salt or password), throws
   * [BackupCryptoException.InvalidPasswordOrCorrupted] so the caller can fall back or report an error.
   */
  fun decryptPayloadWithCachedBackupKey(
    encryptedBytes: ByteArray,
    maxWordsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_CORRECTIONS_PER_LANGUAGE,
  ): PersonalLearningBackupPayload {
    var workingKey: ByteArray? = null
    try {
      val (saltCopy, iterations) =
        synchronized(lock) {
          if (!DirectBootGuard.isUserUnlocked(appContext)) {
            throw LearningStorageException.DirectBootLocked()
          }
          if (!isDashboardUnlocked()) {
            throw BackupCryptoException.InvalidPasswordOrCorrupted(
              "Personal Learning Dashboard is locked.",
            )
          }
          val vault =
            readVaultOrNull()
              ?: throw BackupCryptoException.InvalidPasswordOrCorrupted(
                "Personal Learning password is not configured.",
              )
          val sessionKey = unlockedSessionBackupAesKey
          workingKey =
            if (sessionKey != null && sessionKey.size == KEY_LENGTH_BYTES) {
              sessionKey.copyOf()
            } else {
              keyWrapper.unwrap(vault.wrappedBackupKey)
            }
          vault.backupKdfSalt.copyOf() to vault.backupIterations
        }
      return PersonalLearningBackupCrypto.decryptBackupWithDerivedKey(
        encryptedBytes = encryptedBytes,
        derivedKeyBytes = workingKey!!,
        expectedSalt = saltCopy,
        expectedIterations = iterations,
        clearKeyInput = true,
        maxWordsPerLanguage = maxWordsPerLanguage,
        maxPhrasesPerLanguage = maxPhrasesPerLanguage,
        maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
      )
    } finally {
      workingKey?.let { Arrays.fill(it, 0.toByte()) }
    }
  }

  /**
   * Exposes diagnostic non-sensitive salt metadata for automated testing to verify that the
   * authentication derivation domain and the backup encryption derivation domain use distinct salts.
   */
  internal fun getSaltsForTesting(): Pair<ByteArray, ByteArray>? =
    synchronized(lock) {
      val vault = readVaultOrNull() ?: return null
      vault.authSalt.copyOf() to vault.backupKdfSalt.copyOf()
    }

  private fun derivePbkdf2Bytes(
    password: CharArray,
    salt: ByteArray,
    iterations: Int,
  ): ByteArray {
    val keySpec = PBEKeySpec(password, salt, iterations, KEY_LENGTH_BITS)
    return try {
      val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
      factory.generateSecret(keySpec).encoded
    } finally {
      keySpec.clearPassword()
    }
  }

  private fun readVaultOrNull(): PersistedSecurityVault? {
    val file = securityVaultFile()
    if (!file.exists() || !file.isFile) return null
    return try {
      val bytes = file.readBytes()
      DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val magic = ByteArray(VAULT_MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(VAULT_MAGIC)) return null
        val version = input.readInt()
        if (version != VAULT_SCHEMA_VERSION) return null

        val authSaltLen = input.readInt()
        if (authSaltLen != SALT_LENGTH_BYTES) return null
        val authSalt = ByteArray(authSaltLen).also { input.readFully(it) }
        val authIterations = input.readInt()
        if (
          authIterations < PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS ||
            authIterations > PersonalLearningBackupCrypto.MAX_PBKDF2_ITERATIONS
        ) {
          return null
        }
        val verifierLen = input.readInt()
        if (verifierLen != KEY_LENGTH_BYTES) return null
        val authVerifierHash = ByteArray(verifierLen).also { input.readFully(it) }

        val backupSaltLen = input.readInt()
        if (backupSaltLen != SALT_LENGTH_BYTES) return null
        val backupKdfSalt = ByteArray(backupSaltLen).also { input.readFully(it) }
        val backupIterations = input.readInt()
        if (
          backupIterations < PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS ||
            backupIterations > PersonalLearningBackupCrypto.MAX_PBKDF2_ITERATIONS
        ) {
          return null
        }

        val wrapVersion = input.readInt()
        val wrapIvLen = input.readInt()
        if (wrapIvLen !in 12..32) return null
        val wrapIv = ByteArray(wrapIvLen).also { input.readFully(it) }
        val wrapCtLen = input.readInt()
        if (wrapCtLen !in 16..512) return null
        val wrapCt = ByteArray(wrapCtLen).also { input.readFully(it) }

        val failedAttempts = input.readInt().coerceAtLeast(0)
        val lockoutUntilMs = input.readLong().coerceAtLeast(0L)
        val updatedAtMs = input.readLong().coerceAtLeast(0L)

        PersistedSecurityVault(
          version = version,
          authSalt = authSalt,
          authIterations = authIterations,
          authVerifierHash = authVerifierHash,
          backupKdfSalt = backupKdfSalt,
          backupIterations = backupIterations,
          wrappedBackupKey =
            WrappedKeyBlob(
              version = wrapVersion,
              iv = wrapIv,
              ciphertextWithTag = wrapCt,
            ),
          failedAttempts = failedAttempts,
          lockoutUntilMs = lockoutUntilMs,
          updatedAtMs = updatedAtMs,
        )
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun writeVaultAtomically(vault: PersistedSecurityVault) {
    val dir = vaultDirectory()
    if (!dir.exists() && !dir.mkdirs()) {
      throw IllegalStateException("Cannot create personal_learning vault directory.")
    }
    val targetFile = securityVaultFile()
    val tempFile = File(dir, "$SECURITY_VAULT_FILE_NAME.tmp")

    val serialized =
      ByteArrayOutputStream(256).use { baos ->
        DataOutputStream(baos).use { out ->
          out.write(VAULT_MAGIC)
          out.writeInt(vault.version)
          out.writeInt(vault.authSalt.size)
          out.write(vault.authSalt)
          out.writeInt(vault.authIterations)
          out.writeInt(vault.authVerifierHash.size)
          out.write(vault.authVerifierHash)
          out.writeInt(vault.backupKdfSalt.size)
          out.write(vault.backupKdfSalt)
          out.writeInt(vault.backupIterations)
          out.writeInt(vault.wrappedBackupKey.version)
          out.writeInt(vault.wrappedBackupKey.iv.size)
          out.write(vault.wrappedBackupKey.iv)
          out.writeInt(vault.wrappedBackupKey.ciphertextWithTag.size)
          out.write(vault.wrappedBackupKey.ciphertextWithTag)
          out.writeInt(vault.failedAttempts)
          out.writeLong(vault.lockoutUntilMs)
          out.writeLong(vault.updatedAtMs)
        }
        baos.toByteArray()
      }

    FileOutputStream(tempFile).use { fos ->
      fos.write(serialized)
      fos.flush()
      runCatching { fos.fd.sync() }
    }
    if (!tempFile.renameTo(targetFile)) {
      targetFile.writeBytes(serialized)
      tempFile.delete()
    }
  }

  companion object {
    const val AUTO_BACKUP_KEYSTORE_ALIAS: String = "com.example.learning.auto_backup_key_v1"
    const val SECURITY_VAULT_FILE_NAME: String = "personal_learning_security_v1.bin"
    const val MIN_PASSWORD_LENGTH: Int = 6
    const val MAX_ATTEMPTS_BEFORE_LOCKOUT: Int = 3
    const val BASE_LOCKOUT_DURATION_MS: Long = 30_000L
    const val DEFAULT_INACTIVITY_TIMEOUT_MS: Long = 3 * 60 * 1_000L // 3 minutes

    private const val VAULT_SCHEMA_VERSION: Int = 1
    private const val SALT_LENGTH_BYTES: Int = 16
    private const val KEY_LENGTH_BITS: Int = 256
    private const val KEY_LENGTH_BYTES: Int = 32

    private val VAULT_MAGIC: ByteArray =
      byteArrayOf(
        'C'.code.toByte(),
        'S'.code.toByte(),
        'K'.code.toByte(),
        'S'.code.toByte(),
        'E'.code.toByte(),
        'C'.code.toByte(),
        'V'.code.toByte(),
        '1'.code.toByte(),
      )

    private val instancesByDir = ConcurrentHashMap<String, PersonalLearningSecurityManager>()

    fun getInstance(context: Context): PersonalLearningSecurityManager {
      val appCtx = context.applicationContext ?: context
      val key = appCtx.noBackupFilesDir.absolutePath
      return instancesByDir.computeIfAbsent(key) {
        PersonalLearningSecurityManager(appCtx)
      }
    }

    internal fun clearInstancesForTesting() {
      instancesByDir.clear()
    }
  }
}
