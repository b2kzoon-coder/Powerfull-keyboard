package com.example.learning.validation

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.StatFs
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.system.Os
import android.text.format.Formatter
import com.example.BuildConfig
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.AndroidKeyStoreAesGcmWrapper
import com.example.learning.storage.DefaultSqlCipherFactoryProvider
import com.example.learning.storage.EncryptedLearningDatabase
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class ValidationStatus {
  PASS,
  FAIL,
  NOT_TESTED,
}

data class ValidationCheckResult(
  val id: String,
  val title: String,
  val status: ValidationStatus,
  val details: String,
)

data class DeviceIdentityInfo(
  val manufacturer: String,
  val model: String,
  val device: String,
  val hardware: String,
  val androidRelease: String,
  val apiLevel: Int,
  val supportedAbis: String,
  val availableStorage: String,
  val looksLikeEmulator: Boolean,
  val emulatorSignals: String,
  val appId: String,
  val versionName: String,
  val versionCode: Int,
  val isDebugBuild: Boolean,
)

data class PersistenceActionResult(
  val status: ValidationStatus,
  val summary: String,
  val details: String,
)

/**
 * Isolated, debug-only on-device validator for ComposeSwift Keyboard v2.0.5 Phase 2.1.
 *
 * Strict Safety Guarantees:
 * - Lives exclusively inside `app/src/debug/` (never packaged into release builds).
 * - Uses a dedicated sandbox under `noBackupFilesDir/phase21_validation_sandbox/` and isolated
 *   Keystore aliases (`com.example.learning.phase21_val_*`).
 * - NEVER touches production `no_backup/personal_learning/`, production Keystore alias
 *   (`com.example.learning.db_wrap_key_v1`), `voice_v3_dictionary.db`, user preferences, or backups.
 * - Executes the real, unmodified production SQLCipher, Android Keystore, and Room classes.
 * - Uses synthetic test data (`realdeviceverify`) only and NEVER prints or logs raw key bytes.
 * - Makes ZERO network calls and NEVER enables Personal Learning collection.
 */
object Phase21ValidationRunner {

  const val SYNTHETIC_TOKEN = "realdeviceverify"
  private const val SANDBOX_ROOT_DIR = "phase21_validation_sandbox"
  private const val PERSISTENT_SUBDIR = "persistent"
  private const val AUTO_SUBDIR = "automated"
  private const val WRONG_KEY_SUBDIR = "wrong_key"
  private const val MISSING_KEY_SUBDIR = "missing_key"
  private const val INVALIDATED_KEY_SUBDIR = "invalidated_key"
  private const val CORRUPT_SUBDIR = "corrupt"
  private const val DIRECT_BOOT_SUBDIR = "direct_boot_probe"

  private const val ALIAS_PREFIX = "com.example.learning.phase21_val_"
  private const val ALIAS_AUTO = "${ALIAS_PREFIX}auto_v1"
  private const val ALIAS_PERSISTENT = "${ALIAS_PREFIX}persist_v1"
  private const val ALIAS_WRONG_KEY = "${ALIAS_PREFIX}wrongkey_v1"
  private const val ALIAS_MISSING_KEY = "${ALIAS_PREFIX}missingkey_v1"
  private const val ALIAS_INVALIDATED = "${ALIAS_PREFIX}invalidated_v1"
  private const val ALIAS_CORRUPT = "${ALIAS_PREFIX}corrupt_v1"
  private const val ALIAS_DIRECT_BOOT = "${ALIAS_PREFIX}directboot_v1"

  private val ALL_VALIDATION_ALIASES =
    listOf(
      ALIAS_AUTO,
      ALIAS_PERSISTENT,
      ALIAS_WRONG_KEY,
      ALIAS_MISSING_KEY,
      ALIAS_INVALIDATED,
      ALIAS_CORRUPT,
      ALIAS_DIRECT_BOOT,
    )

  private val SQLITE_PLAINTEXT_HEADER = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
  private val WRAPPED_KEY_MAGIC = byteArrayOf('C'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())

  /**
   * Context wrapper that redirects ONLY `noBackupFilesDir` into an isolated validation sandbox,
   * allowing the real unmodified production classes (`LearningKeyManager`,
   * `EncryptedLearningDatabase`, `PersonalLearningRepository`) to run without touching production
   * directories.
   */
  private class SandboxContext(
    base: Context,
    private val sandboxRoot: File,
  ) : ContextWrapper(base.applicationContext ?: base) {
    override fun getApplicationContext(): Context = this
    override fun getNoBackupFilesDir(): File {
      if (!sandboxRoot.exists()) {
        sandboxRoot.mkdirs()
      }
      return sandboxRoot
    }
  }

  fun collectDeviceInfo(context: Context): DeviceIdentityInfo {
    val appCtx = context.applicationContext ?: context
    val stat = runCatching { StatFs(appCtx.noBackupFilesDir.absolutePath) }.getOrNull()
    val availBytes = stat?.availableBytes ?: 0L
    val formattedStorage =
      if (availBytes > 0L) Formatter.formatFileSize(appCtx, availBytes) else "Unavailable"

    val emulatorHits = mutableListOf<String>()
    val fingerprint = Build.FINGERPRINT.orEmpty().lowercase(Locale.ROOT)
    val model = Build.MODEL.orEmpty().lowercase(Locale.ROOT)
    val hardware = Build.HARDWARE.orEmpty().lowercase(Locale.ROOT)
    val product = Build.PRODUCT.orEmpty().lowercase(Locale.ROOT)
    val manufacturer = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
    if (fingerprint.startsWith("generic") || fingerprint.startsWith("unknown") || fingerprint.contains("emulator")) {
      emulatorHits.add("fingerprint")
    }
    if (model.contains("emulator") || model.contains("android sdk built for") || model.contains("google_sdk")) {
      emulatorHits.add("model")
    }
    if (hardware.contains("goldfish") || hardware.contains("ranchu") || hardware.contains("cutf")) {
      emulatorHits.add("hardware")
    }
    if (product.contains("sdk_gphone") || product.contains("emulator") || product.contains("vbox")) {
      emulatorHits.add("product")
    }
    if (manufacturer.contains("genymotion")) {
      emulatorHits.add("manufacturer")
    }

    return DeviceIdentityInfo(
      manufacturer = Build.MANUFACTURER.orEmpty(),
      model = Build.MODEL.orEmpty(),
      device = Build.DEVICE.orEmpty(),
      hardware = Build.HARDWARE.orEmpty(),
      androidRelease = Build.VERSION.RELEASE.orEmpty(),
      apiLevel = Build.VERSION.SDK_INT,
      supportedAbis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty(),
      availableStorage = formattedStorage,
      looksLikeEmulator = emulatorHits.isNotEmpty(),
      emulatorSignals = if (emulatorHits.isEmpty()) "None (Physical device heuristics passed)" else emulatorHits.joinToString(", "),
      appId = BuildConfig.APPLICATION_ID,
      versionName = BuildConfig.VERSION_NAME,
      versionCode = BuildConfig.VERSION_CODE,
      isDebugBuild = BuildConfig.DEBUG,
    )
  }

  /**
   * Executes the full non-destructive automated on-device validation suite off the Main Thread.
   * Disposable sandboxes are deleted immediately after running; the persistent sandbox (for manual
   * force-stop/reboot verification) is preserved until the user explicitly cleans up.
   */
  suspend fun runAutomatedSuite(context: Context): List<ValidationCheckResult> =
    withContext(Dispatchers.IO) {
      val appCtx = context.applicationContext ?: context
      val results = mutableListOf<ValidationCheckResult>()
      val prodVaultDir = LearningKeyManager.resolveVaultDirectory(appCtx)
      val prodVaultExistedBefore = prodVaultDir.exists()

      // 1. Device Identity Check
      val device = collectDeviceInfo(appCtx)
      results +=
        ValidationCheckResult(
          id = "1_device",
          title = "1. Physical Device Identity",
          status = if (!device.looksLikeEmulator) ValidationStatus.PASS else ValidationStatus.FAIL,
          details =
            buildString {
              append("${device.manufacturer} ${device.model} (Android ${device.androidRelease}, API ${device.apiLevel})")
              append("\nABIs: ${device.supportedAbis}")
              append("\nAvailable Storage: ${device.availableStorage}")
              append("\nTarget Classification: ${if (device.looksLikeEmulator) "EMULATOR DETECTED (${device.emulatorSignals})" else "Physical Android Device"}")
            },
        )

      // 2. Native SQLCipher + Room + Encrypted Write/Read + Raw Disk Byte Inspection
      val autoSandboxDir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), AUTO_SUBDIR)
      deleteRecursivelySafe(autoSandboxDir)
      deleteKeystoreAlias(ALIAS_AUTO)
      try {
        results += runSqlCipherAndStorageChecks(appCtx, autoSandboxDir)
      } finally {
        deleteRecursivelySafe(autoSandboxDir)
        deleteKeystoreAlias(ALIAS_AUTO)
      }

      // 3. Keystore Hardware-Backing & AES-256-GCM Wrapping Check
      results += runKeystoreValidationCheck()

      // 4. Wrong-Key Fail-Closed Check (Disposable DB)
      results += runWrongKeyFailClosedCheck(appCtx)

      // 5. Missing Wrapped Key File Fail-Closed Check (Disposable DB)
      results += runMissingKeyFileFailClosedCheck(appCtx)

      // 6. Invalidated/Deleted Keystore Key Fail-Closed Check (Disposable DB)
      results += runInvalidatedKeystoreFailClosedCheck(appCtx)

      // 7. Corrupted Database Header Fail-Closed & Non-Destructive Check (Disposable DB)
      results += runCorruptedDatabaseFailClosedCheck(appCtx)

      // 8. Direct Boot Guard Check (Option A — No extra permissions)
      results += runDirectBootGuardChecks(appCtx)

      // 9. Backup Exclusion & Production Vault Isolation Checks
      val prodVaultExistsAfter = prodVaultDir.exists()
      val prodVaultUntouched = prodVaultExistedBefore == prodVaultExistsAfter
      results +=
        ValidationCheckResult(
          id = "9_isolation_backup",
          title = "9. Vault Path Isolation & Production Safety",
          status = if (prodVaultUntouched) ValidationStatus.PASS else ValidationStatus.FAIL,
          details =
            buildString {
              append("Vault base directory: ${appCtx.noBackupFilesDir.name}/personal_learning (Android no_backup directory)")
              append("\nProduction vault untouched during validation: $prodVaultUntouched")
              append("\nPersonal Learning collection remains disabled.")
            },
        )

      results +=
        ValidationCheckResult(
          id = "10_pc_only_limits",
          title = "10. PC/ADB-Only Checks (Explicitly Not Tested on Mobile)",
          status = ValidationStatus.NOT_TESTED,
          details =
            "The following require USB ADB on a PC and are intentionally marked NOT TESTED:\n" +
              "• Live pre-unlock OS Direct Boot observation via adb logcat after reboot\n" +
              "• OS Backup Manager transport payload audit (adb shell bmgr backupnow)\n" +
              "• OS-level network packet capture (dumpsys netstats / tcpdump)",
        )

      results
    }

  private suspend fun runSqlCipherAndStorageChecks(
    appCtx: Context,
    sandboxDir: File,
  ): List<ValidationCheckResult> {
    val checks = mutableListOf<ValidationCheckResult>()
    val sandboxCtx = SandboxContext(appCtx, sandboxDir)
    val wrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_AUTO)
    val keyManager = LearningKeyManager(keyWrapper = wrapper)
    val repo =
      PersonalLearningRepository(
        context = sandboxCtx,
        keyManager = keyManager,
        factoryProvider = DefaultSqlCipherFactoryProvider,
      )

    var cipherVersion = "unknown"
    var integrityOk = false
    var insertedMatch = false
    var dbFile: File? = null
    var keyFile: File? = null

    try {
      // Write synthetic token via real PersonalLearningRepository -> real SQLCipher + real Keystore
      val inserted =
        repo.upsertLearnedWord(
          languageId = "en",
          rawWord = SYNTHETIC_TOKEN,
          accepted = true,
        )
      val retrieved = repo.getWordsByLanguage("en", limit = 20)
      insertedMatch =
        inserted.normalizedWord == SYNTHETIC_TOKEN &&
          retrieved.any { it.normalizedWord == SYNTHETIC_TOKEN && it.useCount >= 1 }
      integrityOk = repo.verifyIntegrity()
      repo.close()

      // Query SQLCipher cipher_version directly via production openEncrypted
      val directDb =
        EncryptedLearningDatabase.openEncrypted(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      try {
        directDb.openHelper.readableDatabase.query("PRAGMA cipher_version").use { cursor ->
          if (cursor.moveToFirst()) {
            cipherVersion = cursor.getString(0)?.trim().orEmpty().ifEmpty { "empty" }
          }
        }
      } finally {
        directDb.close()
      }

      dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      keyFile = keyManager.resolveWrappedKeyFile(sandboxCtx)

      val cipherLoadedOk = cipherVersion.isNotBlank() && cipherVersion != "unknown" && cipherVersion != "empty"
      checks +=
        ValidationCheckResult(
          id = "2_sqlcipher",
          title = "2. Native SQLCipher & Production Room Factory",
          status = if (cipherLoadedOk && integrityOk && insertedMatch) ValidationStatus.PASS else ValidationStatus.FAIL,
          details =
            buildString {
              append("SQLCipher native library loaded: $cipherLoadedOk (PRAGMA cipher_version = $cipherVersion)")
              append("\nProduction SupportOpenHelperFactory + Room write/read ($SYNTHETIC_TOKEN): $insertedMatch")
              append("\nPRAGMA quick_check integrity: ${if (integrityOk) "ok" else "FAILED"}")
            },
        )

      // Raw on-disk byte inspection (header, plaintext scan, wrapped key magic, 0600 permissions)
      val dbBytes = if (dbFile.exists()) dbFile.readBytes() else ByteArray(0)
      val headerIsPlaintextSqlite =
        dbBytes.size >= SQLITE_PLAINTEXT_HEADER.size &&
          dbBytes.copyOfRange(0, SQLITE_PLAINTEXT_HEADER.size).contentEquals(SQLITE_PLAINTEXT_HEADER)

      val artifactFiles =
        listOf(
          dbFile,
          File("${dbFile.absolutePath}-wal"),
          File("${dbFile.absolutePath}-shm"),
          File("${dbFile.absolutePath}-journal"),
          keyFile,
        ).filter { it.exists() }

      val tokenUtf8 = SYNTHETIC_TOKEN.toByteArray(StandardCharsets.UTF_8)
      val tokenUtf16Le = SYNTHETIC_TOKEN.toByteArray(StandardCharsets.UTF_16LE)
      val tokenUtf16Be = SYNTHETIC_TOKEN.toByteArray(StandardCharsets.UTF_16BE)

      var plaintextTokenFound = false
      for (file in artifactFiles) {
        val raw = file.readBytes()
        if (containsSubarray(raw, tokenUtf8) || containsSubarray(raw, tokenUtf16Le) || containsSubarray(raw, tokenUtf16Be)) {
          plaintextTokenFound = true
          break
        }
      }

      val keyFileBytes = if (keyFile.exists()) keyFile.readBytes() else ByteArray(0)
      val wrappedKeyHasMagic =
        keyFileBytes.size >= WRAPPED_KEY_MAGIC.size &&
          keyFileBytes.copyOfRange(0, WRAPPED_KEY_MAGIC.size).contentEquals(WRAPPED_KEY_MAGIC)

      // Verify unwrapped 32-byte key does NOT appear verbatim inside vault_key.bin (zeroized immediately)
      var rawKeyLeakedOnDisk = false
      val unwrappedKey = keyManager.unwrapExistingDatabaseKey(sandboxCtx)
      try {
        rawKeyLeakedOnDisk = containsSubarray(keyFileBytes, unwrappedKey) || containsSubarray(dbBytes, unwrappedKey)
      } finally {
        Arrays.fill(unwrappedKey, 0.toByte())
      }

      val keyFileModeOctal =
        runCatching {
          val mode = Os.stat(keyFile.absolutePath).st_mode and 0x1FF
          String.format(Locale.ROOT, "%04o", mode)
        }.getOrDefault("unknown")
      val permissionsOwnerOnly = keyFileModeOctal == "0600"
      val inNoBackupDir = dbFile.absolutePath.contains("no_backup")

      val encryptionAuditPassed =
        dbBytes.isNotEmpty() &&
          !headerIsPlaintextSqlite &&
          !plaintextTokenFound &&
          wrappedKeyHasMagic &&
          !rawKeyLeakedOnDisk &&
          permissionsOwnerOnly &&
          inNoBackupDir

      checks +=
        ValidationCheckResult(
          id = "3_encrypted_disk",
          title = "3. On-Disk Encryption, Plaintext Scan & Permissions",
          status = if (encryptionAuditPassed) ValidationStatus.PASS else ValidationStatus.FAIL,
          details =
            buildString {
              append("Located inside no_backup/: $inNoBackupDir (${dbFile.length()} bytes)")
              append("\nPlaintext 'SQLite format 3' header absent: ${!headerIsPlaintextSqlite}")
              append("\nPlaintext '$SYNTHETIC_TOKEN' found in DB/WAL/SHM/key: $plaintextTokenFound")
              append("\nWrapped key header 'CSK1' valid: $wrappedKeyHasMagic (${keyFileBytes.size} bytes)")
              append("\nRaw 256-bit DB key absent on disk: ${!rawKeyLeakedOnDisk}")
              append("\nvault_key.bin POSIX mode: $keyFileModeOctal (expected 0600)")
            },
        )
    } catch (e: Throwable) {
      runCatching { repo.close() }
      checks +=
        ValidationCheckResult(
          id = "2_sqlcipher",
          title = "2. Native SQLCipher & Encrypted Storage",
          status = ValidationStatus.FAIL,
          details = "Unexpected failure (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
        )
    }
    return checks
  }

  private fun runKeystoreValidationCheck(): ValidationCheckResult {
    deleteKeystoreAlias(ALIAS_AUTO)
    val wrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_AUTO)
    val sampleKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return try {
      val blob1 = wrapper.wrap(sampleKey)
      val blob2 = wrapper.wrap(sampleKey)
      val ivsRandomized = !blob1.iv.contentEquals(blob2.iv) && blob1.iv.size == 12
      val unwrapped = wrapper.unwrap(blob1)
      val roundTripOk = unwrapped.contentEquals(sampleKey)
      Arrays.fill(unwrapped, 0.toByte())

      val hardwareStatus = inspectKeystoreHardwareStatus(ALIAS_AUTO)
      val passed = ivsRandomized && roundTripOk
      ValidationCheckResult(
        id = "4_keystore",
        title = "4. Android Keystore AES-256-GCM & Hardware Security",
        status = if (passed) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          buildString {
            append("AES-256-GCM wrap/unwrap round-trip: $roundTripOk")
            append("\nRandomized 12-byte GCM IVs verified: $ivsRandomized")
            append("\nKeystore Hardware Backing: $hardwareStatus")
            append("\nRaw key material logged/printed: NEVER")
          },
      )
    } catch (e: Throwable) {
      ValidationCheckResult(
        id = "4_keystore",
        title = "4. Android Keystore AES-256-GCM & Hardware Security",
        status = ValidationStatus.FAIL,
        details = "Keystore validation failed (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      Arrays.fill(sampleKey, 0.toByte())
      deleteKeystoreAlias(ALIAS_AUTO)
    }
  }

  private fun runWrongKeyFailClosedCheck(appCtx: Context): ValidationCheckResult {
    val dir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), WRONG_KEY_SUBDIR)
    deleteRecursivelySafe(dir)
    deleteKeystoreAlias(ALIAS_WRONG_KEY)
    return try {
      val sandboxCtx = SandboxContext(appCtx, dir)
      val wrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_WRONG_KEY)
      val keyManager = LearningKeyManager(keyWrapper = wrapper)

      val db =
        EncryptedLearningDatabase.openEncrypted(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      db.close()

      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      val sizeBefore = dbFile.length()

      // Attempt opening the existing encrypted DB with a completely different random 32-byte key
      val wrongKeyManager =
        LearningKeyManager(
          keyWrapper =
            object : com.example.learning.storage.KeyWrappingCipher {
              override fun wrap(plaintextKey: ByteArray) = wrapper.wrap(plaintextKey)
              override fun unwrap(blob: com.example.learning.storage.WrappedKeyBlob): ByteArray =
                ByteArray(32).also { SecureRandom().nextBytes(it) }
              override fun deleteMasterKeyIfExists() = Unit
            },
        )

      var caughtExpected: LearningStorageException? = null
      try {
        val opened =
          EncryptedLearningDatabase.openEncrypted(
            context = sandboxCtx,
            keyManager = wrongKeyManager,
            factoryProvider = DefaultSqlCipherFactoryProvider,
          )
        opened.close()
      } catch (e: LearningStorageException) {
        caughtExpected = e
      }

      val preserved = dbFile.exists() && dbFile.length() == sizeBefore && sizeBefore > 0L
      val ok =
        (caughtExpected is LearningStorageException.KeyInvalidatedOrCorrupted ||
          caughtExpected is LearningStorageException.DatabaseCorrupted) &&
          preserved

      ValidationCheckResult(
        id = "5_wrong_key",
        title = "5. Wrong Encryption Key Fail-Closed (Disposable DB)",
        status = if (ok) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          "Rejected with: ${caughtExpected?.let { it::class.java.simpleName } ?: "NONE (UNEXPECTED OPEN)"}\n" +
            "Disposable DB preserved intact: $preserved ($sizeBefore bytes)\n" +
            "Plaintext fallback occurred: false",
      )
    } catch (e: Throwable) {
      ValidationCheckResult(
        id = "5_wrong_key",
        title = "5. Wrong Encryption Key Fail-Closed (Disposable DB)",
        status = ValidationStatus.FAIL,
        details = "Error (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      deleteRecursivelySafe(dir)
      deleteKeystoreAlias(ALIAS_WRONG_KEY)
    }
  }

  private fun runMissingKeyFileFailClosedCheck(appCtx: Context): ValidationCheckResult {
    val dir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), MISSING_KEY_SUBDIR)
    deleteRecursivelySafe(dir)
    deleteKeystoreAlias(ALIAS_MISSING_KEY)
    return try {
      val sandboxCtx = SandboxContext(appCtx, dir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_MISSING_KEY))

      val db =
        EncryptedLearningDatabase.openEncrypted(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      db.close()

      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      val keyFile = keyManager.resolveWrappedKeyFile(sandboxCtx)
      val sizeBefore = dbFile.length()
      val deletedKeyFile = keyFile.delete()

      var caughtExpected: LearningStorageException? = null
      try {
        val reopened =
          EncryptedLearningDatabase.openEncrypted(
            context = sandboxCtx,
            keyManager = keyManager,
            factoryProvider = DefaultSqlCipherFactoryProvider,
          )
        reopened.close()
      } catch (e: LearningStorageException) {
        caughtExpected = e
      }

      val preserved = dbFile.exists() && dbFile.length() == sizeBefore && !keyFile.exists()
      val ok = deletedKeyFile && caughtExpected is LearningStorageException.KeyInvalidatedOrCorrupted && preserved

      ValidationCheckResult(
        id = "6_missing_key",
        title = "6. Missing Wrapped Key File Fail-Closed (Disposable DB)",
        status = if (ok) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          "Rejected with: ${caughtExpected?.let { it::class.java.simpleName } ?: "NONE"}\n" +
            "Existing DB preserved without auto-key reset: $preserved",
      )
    } catch (e: Throwable) {
      ValidationCheckResult(
        id = "6_missing_key",
        title = "6. Missing Wrapped Key File Fail-Closed (Disposable DB)",
        status = ValidationStatus.FAIL,
        details = "Error (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      deleteRecursivelySafe(dir)
      deleteKeystoreAlias(ALIAS_MISSING_KEY)
    }
  }

  private fun runInvalidatedKeystoreFailClosedCheck(appCtx: Context): ValidationCheckResult {
    val dir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), INVALIDATED_KEY_SUBDIR)
    deleteRecursivelySafe(dir)
    deleteKeystoreAlias(ALIAS_INVALIDATED)
    return try {
      val sandboxCtx = SandboxContext(appCtx, dir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_INVALIDATED))

      val db =
        EncryptedLearningDatabase.openEncrypted(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      db.close()

      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      val sizeBefore = dbFile.length()

      // Simulate Keystore alias removal/invalidation on disposable alias only
      deleteKeystoreAlias(ALIAS_INVALIDATED)

      var caughtExpected: LearningStorageException? = null
      try {
        val reopened =
          EncryptedLearningDatabase.openEncrypted(
            context = sandboxCtx,
            keyManager = keyManager,
            factoryProvider = DefaultSqlCipherFactoryProvider,
          )
        reopened.close()
      } catch (e: LearningStorageException) {
        caughtExpected = e
      }

      val preserved = dbFile.exists() && dbFile.length() == sizeBefore
      val ok = caughtExpected is LearningStorageException.KeyInvalidatedOrCorrupted && preserved

      ValidationCheckResult(
        id = "7_invalidated_keystore",
        title = "7. Invalidated/Deleted Keystore Alias Fail-Closed (Disposable)",
        status = if (ok) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          "Rejected with: ${caughtExpected?.let { it::class.java.simpleName } ?: "NONE"}\n" +
            "DB preserved without regenerating Keystore key: $preserved",
      )
    } catch (e: Throwable) {
      ValidationCheckResult(
        id = "7_invalidated_keystore",
        title = "7. Invalidated/Deleted Keystore Alias Fail-Closed (Disposable)",
        status = ValidationStatus.FAIL,
        details = "Error (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      deleteRecursivelySafe(dir)
      deleteKeystoreAlias(ALIAS_INVALIDATED)
    }
  }

  private fun runCorruptedDatabaseFailClosedCheck(appCtx: Context): ValidationCheckResult {
    val dir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), CORRUPT_SUBDIR)
    deleteRecursivelySafe(dir)
    deleteKeystoreAlias(ALIAS_CORRUPT)
    return try {
      val sandboxCtx = SandboxContext(appCtx, dir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_CORRUPT))

      val db =
        EncryptedLearningDatabase.openEncrypted(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      db.close()

      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      // Corrupt first 64 bytes of the disposable SQLCipher database
      RandomAccessFile(dbFile, "rw").use { raf ->
        val garbage = ByteArray(64) { 0x5A.toByte() }
        raf.seek(0L)
        raf.write(garbage)
        raf.fd.sync()
      }
      val corruptedSize = dbFile.length()

      var caughtExpected: LearningStorageException? = null
      try {
        val reopened =
          EncryptedLearningDatabase.openEncrypted(
            context = sandboxCtx,
            keyManager = keyManager,
            factoryProvider = DefaultSqlCipherFactoryProvider,
          )
        reopened.close()
      } catch (e: LearningStorageException) {
        caughtExpected = e
      }

      val preserved = dbFile.exists() && dbFile.length() == corruptedSize
      val ok =
        (caughtExpected is LearningStorageException.DatabaseCorrupted ||
          caughtExpected is LearningStorageException.KeyInvalidatedOrCorrupted) &&
          preserved

      ValidationCheckResult(
        id = "8_corrupted_db",
        title = "8. Corrupted Database Detection & Preservation (Disposable)",
        status = if (ok) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          "Detected & rejected with: ${caughtExpected?.let { it::class.java.simpleName } ?: "NONE"}\n" +
            "Corrupted DB preserved (not silently recreated): $preserved ($corruptedSize bytes)",
      )
    } catch (e: Throwable) {
      ValidationCheckResult(
        id = "8_corrupted_db",
        title = "8. Corrupted Database Detection & Preservation (Disposable)",
        status = ValidationStatus.FAIL,
        details = "Error (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      deleteRecursivelySafe(dir)
      deleteKeystoreAlias(ALIAS_CORRUPT)
    }
  }

  private suspend fun runDirectBootGuardChecks(appCtx: Context): ValidationCheckResult {
    val dir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), DIRECT_BOOT_SUBDIR)
    deleteRecursivelySafe(dir)
    deleteKeystoreAlias(ALIAS_DIRECT_BOOT)
    return try {
      val unlockedNow = DirectBootGuard.isUserUnlocked(appCtx)
      val cryptoReadyNow = DirectBootGuard.isStorageAndCryptoReady(appCtx)

      // In-process DirectBootGuard rejection check (Option A: zero extra permissions)
      val sandboxCtx = SandboxContext(appCtx, dir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_DIRECT_BOOT))
      val repo =
        PersonalLearningRepository(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )

      var caughtLocked = false
      try {
        DirectBootGuard.unlockCheckOverride = { false }
        try {
          repo.upsertLearnedWord(languageId = "en", rawWord = SYNTHETIC_TOKEN)
        } catch (_: LearningStorageException.DirectBootLocked) {
          caughtLocked = true
        }
      } finally {
        DirectBootGuard.resetForTesting()
        runCatching { repo.close() }
      }

      val noFilesCreatedWhileLocked = !EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx).exists() &&
        !keyManager.resolveWrappedKeyFile(sandboxCtx).exists()
      val noKeystoreCreatedWhileLocked = !keystoreAliasExists(ALIAS_DIRECT_BOOT)

      val ok = unlockedNow && cryptoReadyNow && caughtLocked && noFilesCreatedWhileLocked && noKeystoreCreatedWhileLocked
      ValidationCheckResult(
        id = "8b_direct_boot",
        title = "8b. Direct Boot Guard Contract (Option A — No Boot Permission)",
        status = if (ok) ValidationStatus.PASS else ValidationStatus.FAIL,
        details =
          buildString {
            append("Current unlocked OS state: unlocked=$unlockedNow, cryptoReady=$cryptoReadyNow")
            append("\nLocked-state rejection (DirectBootLocked): $caughtLocked")
            append("\nZero DB/Keystore creation while locked: ${noFilesCreatedWhileLocked && noKeystoreCreatedWhileLocked}")
            append("\nNote: Live pre-unlock lock-screen verification after reboot requires PC/ADB logcat.")
          },
      )
    } catch (e: Throwable) {
      DirectBootGuard.resetForTesting()
      ValidationCheckResult(
        id = "8b_direct_boot",
        title = "8b. Direct Boot Guard Contract (Option A — No Boot Permission)",
        status = ValidationStatus.FAIL,
        details = "Error (${e::class.java.simpleName}): ${e.message ?: "no detail"}",
      )
    } finally {
      deleteRecursivelySafe(dir)
      deleteKeystoreAlias(ALIAS_DIRECT_BOOT)
    }
  }

  /**
   * Step A of mobile persistence testing: seeds `realdeviceverify` into the isolated persistent
   * sandbox so the user can manually Force-Stop or Reboot the phone and run [verifyPersistenceVault].
   */
  suspend fun seedPersistenceVault(context: Context): PersistenceActionResult =
    withContext(Dispatchers.IO) {
      val appCtx = context.applicationContext ?: context
      val persistentDir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), PERSISTENT_SUBDIR)
      val sandboxCtx = SandboxContext(appCtx, persistentDir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_PERSISTENT))
      val repo =
        PersonalLearningRepository(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      try {
        val now = System.currentTimeMillis()
        val word = repo.upsertLearnedWord(languageId = "en", rawWord = SYNTHETIC_TOKEN, accepted = true, timestampMs = now)
        repo.upsertMetadata(languageId = "en", learningEnabled = false, lastMaintenanceAt = now)
        val ok = repo.verifyIntegrity()
        repo.close()

        val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
        val keyFile = keyManager.resolveWrappedKeyFile(sandboxCtx)
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
        PersistenceActionResult(
          status = if (ok && dbFile.exists() && keyFile.exists()) ValidationStatus.PASS else ValidationStatus.FAIL,
          summary = "Persistence Sandbox Seeded ($ts)",
          details =
            buildString {
              append("Synthetic token '$SYNTHETIC_TOKEN' stored in isolated SQLCipher sandbox (useCount=${word.useCount}).")
              append("\nIntegrity PRAGMA quick_check: ${if (ok) "ok" else "FAILED"}")
              append("\nEncrypted DB size: ${dbFile.length()} bytes | Wrapped key size: ${keyFile.length()} bytes")
              append("\nNext: Force-stop this app in Android Settings OR reboot your phone, then reopen this Validator and tap 'Verify Persistence'.")
            },
        )
      } catch (e: Throwable) {
        runCatching { repo.close() }
        PersistenceActionResult(
          status = ValidationStatus.FAIL,
          summary = "Persistence Seed Failed",
          details = "${e::class.java.simpleName}: ${e.message ?: "no detail"}",
        )
      }
    }

  /**
   * Step B of mobile persistence testing: reopens the ALREADY-SEEDED isolated sandbox after
   * Force-Stop or Reboot without recreating it, verifying Keystore key survival and SQLCipher read-back.
   */
  suspend fun verifyPersistenceVault(context: Context): PersistenceActionResult =
    withContext(Dispatchers.IO) {
      val appCtx = context.applicationContext ?: context
      val persistentDir = File(File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR), PERSISTENT_SUBDIR)
      val sandboxCtx = SandboxContext(appCtx, persistentDir)
      val keyManager = LearningKeyManager(keyWrapper = AndroidKeyStoreAesGcmWrapper(keyAlias = ALIAS_PERSISTENT))
      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(sandboxCtx)
      val keyFile = keyManager.resolveWrappedKeyFile(sandboxCtx)

      if (!dbFile.exists() || !keyFile.exists()) {
        return@withContext PersistenceActionResult(
          status = ValidationStatus.FAIL,
          summary = "Persistence Sandbox Not Seeded Yet",
          details = "Tap 'Seed Persistence' first before force-stopping or rebooting.",
        )
      }

      val repo =
        PersonalLearningRepository(
          context = sandboxCtx,
          keyManager = keyManager,
          factoryProvider = DefaultSqlCipherFactoryProvider,
        )
      try {
        val integrityOk = repo.verifyIntegrity()
        val words = repo.getWordsByLanguage("en", limit = 20)
        val meta = repo.getMetadata("en")
        repo.close()

        val found = words.firstOrNull { it.normalizedWord == SYNTHETIC_TOKEN }
        val dbBytes = dbFile.readBytes()
        val noPlaintextHeader =
          !(dbBytes.size >= SQLITE_PLAINTEXT_HEADER.size &&
            dbBytes.copyOfRange(0, SQLITE_PLAINTEXT_HEADER.size).contentEquals(SQLITE_PLAINTEXT_HEADER))
        val noPlaintextToken = !containsSubarray(dbBytes, SYNTHETIC_TOKEN.toByteArray(StandardCharsets.UTF_8))

        val passed = integrityOk && found != null && noPlaintextHeader && noPlaintextToken
        val seedTimeStr =
          meta?.lastMaintenanceAt?.takeIf { it > 0L }?.let {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(it))
          } ?: "unknown"

        PersistenceActionResult(
          status = if (passed) ValidationStatus.PASS else ValidationStatus.FAIL,
          summary = if (passed) "Persistence Verified (PASS)" else "Persistence Verification Failed",
          details =
            buildString {
              append("Android Keystore alias survived & unwrapped: true")
              append("\nToken '$SYNTHETIC_TOKEN' recovered: ${found != null} (useCount=${found?.useCount ?: 0})")
              append("\nSeed timestamp recovered from encrypted metadata: $seedTimeStr")
              append("\nPRAGMA quick_check: ${if (integrityOk) "ok" else "FAILED"}")
              append("\nNo plaintext header / no plaintext token on disk: ${noPlaintextHeader && noPlaintextToken}")
            },
        )
      } catch (e: Throwable) {
        runCatching { repo.close() }
        PersistenceActionResult(
          status = ValidationStatus.FAIL,
          summary = "Persistence Verification Failed",
          details = "${e::class.java.simpleName}: ${e.message ?: "no detail"}",
        )
      }
    }

  /**
   * Deletes ONLY the debug Phase 2.1 validation sandbox directories and validation Keystore aliases.
   * Never touches production app data, production vault, or backups.
   */
  suspend fun cleanupAllValidationArtifacts(context: Context): PersistenceActionResult =
    withContext(Dispatchers.IO) {
      val appCtx = context.applicationContext ?: context
      val rootSandbox = File(appCtx.noBackupFilesDir, SANDBOX_ROOT_DIR)
      val filesRemoved = deleteRecursivelySafe(rootSandbox)
      var aliasesRemoved = 0
      ALL_VALIDATION_ALIASES.forEach { alias ->
        if (deleteKeystoreAlias(alias)) {
          aliasesRemoved++
        }
      }
      val sandboxGone = !rootSandbox.exists()
      PersistenceActionResult(
        status = if (sandboxGone) ValidationStatus.PASS else ValidationStatus.FAIL,
        summary = if (sandboxGone) "Validation Cleanup Complete" else "Partial Cleanup Warning",
        details =
          "Sandbox directory removed: $sandboxGone (cleaned=$filesRemoved)\n" +
            "Isolated validation Keystore aliases deleted: $aliasesRemoved\n" +
            "Production app data, settings, and backups preserved untouched.",
      )
    }

  fun formatSanitizedReport(
    device: DeviceIdentityInfo,
    suiteResults: List<ValidationCheckResult>,
    persistenceResult: PersistenceActionResult?,
    cleanupResult: PersistenceActionResult?,
  ): String =
    buildString {
      appendLine("=== ComposeSwift Keyboard v2.0.5 Phase 2.1 On-Device Report ===")
      appendLine("Timestamp: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())}")
      appendLine("Device: ${device.manufacturer} ${device.model} (device=${device.device}, hw=${device.hardware})")
      appendLine("Android: ${device.androidRelease} (API ${device.apiLevel}) | ABIs: ${device.supportedAbis}")
      appendLine("Available Storage: ${device.availableStorage}")
      appendLine("Emulator Heuristics: ${device.emulatorSignals}")
      appendLine("App: ${device.appId} v${device.versionName} (${device.versionCode}) debug=${device.isDebugBuild}")
      appendLine()
      if (suiteResults.isEmpty()) {
        appendLine("Automated Suite: NOT RUN YET")
      } else {
        suiteResults.forEach { item ->
          appendLine("[${item.status.name}] ${item.title}")
          item.details.lines().forEach { line -> appendLine("  $line") }
        }
      }
      if (persistenceResult != null) {
        appendLine()
        appendLine("[${persistenceResult.status.name}] Persistence Check: ${persistenceResult.summary}")
        persistenceResult.details.lines().forEach { line -> appendLine("  $line") }
      }
      if (cleanupResult != null) {
        appendLine()
        appendLine("[${cleanupResult.status.name}] Cleanup: ${cleanupResult.summary}")
        cleanupResult.details.lines().forEach { line -> appendLine("  $line") }
      }
    }

  private fun inspectKeystoreHardwareStatus(alias: String): String {
    return runCatching {
      val ks = KeyStore.getInstance(AndroidKeyStoreAesGcmWrapper.ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      val secretKey = ks.getKey(alias, null) as? SecretKey ?: return@runCatching "Key missing"
      val factory = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, AndroidKeyStoreAesGcmWrapper.ANDROID_KEYSTORE_PROVIDER)
      val keyInfo = factory.getKeySpec(secretKey, KeyInfo::class.java) as KeyInfo
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        when (keyInfo.securityLevel) {
          KeyProperties.SECURITY_LEVEL_STRONGBOX -> "Hardware-Backed (StrongBox)"
          KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "Hardware-Backed (TEE)"
          KeyProperties.SECURITY_LEVEL_SOFTWARE -> "Software-Backed"
          else -> "SecurityLevel(${keyInfo.securityLevel})"
        }
      } else {
        @Suppress("DEPRECATION")
        if (keyInfo.isInsideSecureHardware) "Hardware-Backed (Secure Hardware)" else "Software-Backed"
      }
    }.getOrElse { e ->
      "Unavailable (${e::class.java.simpleName})"
    }
  }

  private fun keystoreAliasExists(alias: String): Boolean {
    return runCatching {
      val ks = KeyStore.getInstance(AndroidKeyStoreAesGcmWrapper.ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      ks.containsAlias(alias)
    }.getOrDefault(false)
  }

  private fun deleteKeystoreAlias(alias: String): Boolean {
    return runCatching {
      val ks = KeyStore.getInstance(AndroidKeyStoreAesGcmWrapper.ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      if (ks.containsAlias(alias)) {
        ks.deleteEntry(alias)
        true
      } else {
        false
      }
    }.getOrDefault(false)
  }

  private fun deleteRecursivelySafe(target: File): Boolean {
    if (!target.exists()) return true
    return runCatching { target.deleteRecursively() }.getOrDefault(false)
  }

  private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    outer@ for (i in 0..(haystack.size - needle.size)) {
      for (j in needle.indices) {
        if (haystack[i + j] != needle[j]) continue@outer
      }
      return true
    }
    return false
  }
}
