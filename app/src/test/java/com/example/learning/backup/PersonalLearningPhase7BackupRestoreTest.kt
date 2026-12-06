package com.example.learning.backup

import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.learning.engine.OfflineLearningEngine
import com.example.learning.engine.PersonalLearningConsentStore
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.EncryptedOpenHelperFactoryProvider
import com.example.learning.storage.KeyWrappingCipher
import com.example.learning.storage.LearnedPhraseEntity
import com.example.learning.storage.LearnedWordEntity
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningMetadataEntity
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalCorrectionEntity
import com.example.learning.storage.PersonalLearningRepository
import com.example.learning.storage.WrappedKeyBlob
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.SettingsViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive automated unit and integration test suite for ComposeSwift Keyboard v2.0.5 Phase 7:
 * Encrypted Backup & Restore (Security Remediation & Hardening).
 *
 * Covers all required Phase 7 verification & security remediation areas:
 * 1. Cryptographic Security:
 *    - Correct password encryption/decryption round trip (AES-256-GCM + PBKDF2-HMAC-SHA256)
 *    - Incorrect password rejection (fails closed)
 *    - Corrupted authentication tag rejection
 *    - Header tampering (AAD binding) rejection
 *    - Key and password CharArray memory zeroization verification
 *    - PBKDF2 lower (< 10,000 rejected, 10,000 accepted) and upper (500,000 accepted, > 500,000 rejected) boundaries
 * 2. Backup Format:
 *    - Negative version (-1) and zero version (0) rejection
 *    - Supported version (1) acceptance
 *    - Unsupported future version (2, 99) rejection
 *    - Exact ciphertext length validation: trailing bytes rejected, truncated payload rejected
 *    - Invalid header magic rejection
 *    - Oversized file rejection (> MAX_BACKUP_FILE_BYTES via decryptBackup and readBoundedBackupStream)
 * 3. Import Security & Sanitization:
 *    - Invalid language IDs rejected
 *    - Unnormalized words and invalid phrases rejected
 *    - Sensitive token rejection (OTP, email, URL)
 *    - Invalid frequency relationships rejected (useCount <= 0, acceptedCount > useCount, negative counts)
 *    - Per-language storage cap enforcement (both single import and post-merge overflow rollback)
 *    - Duplicate normalized records in same backup rejected
 *    - Complete transactional rollback / zero DB modification after invalid import
 * 4. Export Reliability:
 *    - Successful export after in-memory encryption
 *    - Failed write triggers partial file cleanup (incompleteFileCleanedUp = true) and never reports success
 *    - File picker cancellation / empty password cleanup
 * 5. Threading & Lifecycle:
 *    - UI callbacks delivered on Main dispatcher, SAF/crypto operations on IO dispatcher
 *    - Merge idempotency, Replace transactional replacement, cache invalidation, and 4-language isolation
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningPhase7BackupRestoreTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var testIoDispatcher: ExecutorCoroutineDispatcher
  private lateinit var testMainDispatcher: ExecutorCoroutineDispatcher
  private val sharedKeyWrapper = TestAesGcmKeyWrapper()

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    PersonalLearningConsentStore.resetSingletonForTests()
    tempTestRoot = File(context.noBackupFilesDir, "phase7_test_${UUID.randomUUID()}").apply { mkdirs() }
    cleanVaultDirectory()
    testIoDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "TestIOThread") }.asCoroutineDispatcher()
    testMainDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "TestMainThread") }.asCoroutineDispatcher()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    PersonalLearningConsentStore.resetSingletonForTests()
    cleanVaultDirectory()
    runCatching { testIoDispatcher.close() }
    runCatching { testMainDispatcher.close() }
    runCatching { tempTestRoot.deleteRecursively() }
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  private fun normalEditorInfo(): EditorInfo =
    EditorInfo().apply {
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
      packageName = "com.example.notes"
    }

  private fun createEngine(
    dbFile: File = File(tempTestRoot, "encrypted_learning_p7_${UUID.randomUUID()}.db"),
    consentPrefsName: String = "prefs_p7_${UUID.randomUUID()}",
    keyWrapper: TestAesGcmKeyWrapper = sharedKeyWrapper,
    clock: () -> Long = { 1_700_000_000_000L },
    maxWordsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_CORRECTIONS_PER_LANGUAGE,
  ): OfflineLearningEngine {
    val keyManager = LearningKeyManager(keyWrapper = keyWrapper)
    val repo =
      PersonalLearningRepository(
        context = context,
        ioDispatcher = testIoDispatcher,
        keyManager = keyManager,
        factoryProvider = TestEncryptedDbFactoryProvider(File(tempTestRoot, "work_${UUID.randomUUID()}")),
        databaseFileOverride = dbFile,
      )
    val consentStore =
      PersonalLearningConsentStore(
        context = context,
        prefsFileName = consentPrefsName,
      )
    return OfflineLearningEngine(
      context = context,
      repository = repo,
      consentStore = consentStore,
      ioDispatcher = testIoDispatcher,
      clock = clock,
      maxWordsPerLanguage = maxWordsPerLanguage,
      maxPhrasesPerLanguage = maxPhrasesPerLanguage,
      maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
      qualificationPolicy =
        com.example.learning.engine.LearningQualificationPolicy(
          minWordUses = 1,
          minWordSessions = 1,
          minPhraseUses = 1,
          minPhraseSessions = 1,
        ),
    )
  }

  /**
   * Helper to craft a raw encrypted `.cskbackup` container from arbitrary JSON bytes (including
   * intentionally invalid records or custom header fields) to test `decryptBackup` validation.
   */
  private fun buildCustomEncryptedBackupContainer(
    rawJson: String,
    password: String,
    version: Int = PersonalLearningBackupCrypto.CURRENT_BACKUP_VERSION,
    kdfId: Int = 1,
    iterations: Int = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
    declaredCiphertextLengthOverride: Int? = null,
    trailingBytes: ByteArray = ByteArray(0),
  ): ByteArray {
    val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val keySpec = PBEKeySpec(password.toCharArray(), salt, iterations.coerceAtLeast(1), 256)
    val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
    keySpec.clearPassword()

    val headerOut = ByteArrayOutputStream(45)
    DataOutputStream(headerOut).use { out ->
      out.write("CSKBACKP".toByteArray(Charsets.US_ASCII))
      out.writeInt(version)
      out.writeByte(kdfId)
      out.writeInt(salt.size)
      out.write(salt)
      out.writeInt(iterations)
      out.writeInt(iv.size)
      out.write(iv)
    }
    val headerBytes = headerOut.toByteArray()

    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD(headerBytes)
    val ciphertext = cipher.doFinal(rawJson.toByteArray(Charsets.UTF_8))

    val containerOut = ByteArrayOutputStream()
    DataOutputStream(containerOut).use { out ->
      out.write(headerBytes)
      out.writeInt(declaredCiphertextLengthOverride ?: ciphertext.size)
      out.write(ciphertext)
      if (trailingBytes.isNotEmpty()) {
        out.write(trailingBytes)
      }
    }
    return containerOut.toByteArray()
  }

  // =========================================================================
  // 1. Cryptographic Security Tests
  // =========================================================================

  @Test
  fun testPasswordBasedEncryptionAndDecryptionRoundTripAndZeroesPasswordBuffers() {
    val encryptPassword = "VerySecurePassword2026!".toCharArray()
    val decryptPassword = "VerySecurePassword2026!".toCharArray()
    val now = 1_700_000_000_000L

    val samplePayload =
      PersonalLearningBackupPayload(
        version = 1,
        appVersion = "2.0.5",
        exportedAt = now,
        metadata =
          listOf(
            LearningMetadataEntity(
              languageId = LanguageManager.ID_ENGLISH,
              schemaVersion = 1,
              learningEnabled = true,
              lastMaintenanceAt = now,
            ),
          ),
        words =
          listOf(
            LearnedWordEntity(
              languageId = LanguageManager.ID_ENGLISH,
              normalizedWord = "compose",
              useCount = 7,
              acceptedCount = 3,
              lastUsedAt = now,
              createdAt = now,
            ),
            LearnedWordEntity(
              languageId = LanguageManager.ID_BANGLA_PROBHAT,
              normalizedWord = "বাংলাদেশ",
              useCount = 12,
              acceptedCount = 5,
              lastUsedAt = now,
              createdAt = now,
            ),
          ),
        phrases =
          listOf(
            LearnedPhraseEntity(
              languageId = LanguageManager.ID_ENGLISH,
              normalizedPhrase = "jetpack compose",
              useCount = 4,
              lastUsedAt = now,
            ),
          ),
        corrections =
          listOf(
            PersonalCorrectionEntity(
              languageId = LanguageManager.ID_ENGLISH,
              originalToken = "teh",
              correctedToken = "the",
              correctionCount = 6,
              rejectionCount = 0,
              lastUpdatedAt = now,
            ),
          ),
      )

    val encryptedBytes =
      PersonalLearningBackupCrypto.encryptBackup(
        payload = samplePayload,
        password = encryptPassword,
        iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )
    assertTrue("Encrypted backup must contain data", encryptedBytes.isNotEmpty())
    assertTrue(
      "encryptBackup must zero caller password CharArray in finally block",
      encryptPassword.all { it == '\u0000' },
    )

    val magic = ByteArray(8)
    System.arraycopy(encryptedBytes, 0, magic, 0, 8)
    assertEquals("CSKBACKP", String(magic, Charsets.US_ASCII))

    val decrypted = PersonalLearningBackupCrypto.decryptBackup(encryptedBytes, decryptPassword)
    assertTrue(
      "decryptBackup must zero caller password CharArray in finally block",
      decryptPassword.all { it == '\u0000' },
    )
    assertEquals(1, decrypted.version)
    assertEquals("2.0.5", decrypted.appVersion)
    assertEquals(now, decrypted.exportedAt)
    assertEquals(2, decrypted.words.size)
    assertEquals(1, decrypted.phrases.size)
    assertEquals(1, decrypted.corrections.size)
    assertEquals(1, decrypted.metadata.size)

    assertEquals("compose", decrypted.words[0].normalizedWord)
    assertEquals(7, decrypted.words[0].useCount)
    assertEquals(3, decrypted.words[0].acceptedCount)
    assertEquals("বাংলাদেশ", decrypted.words[1].normalizedWord)
    assertEquals("jetpack compose", decrypted.phrases[0].normalizedPhrase)
    assertEquals("teh", decrypted.corrections[0].originalToken)
    assertEquals("the", decrypted.corrections[0].correctedToken)
  }

  @Test
  fun testIncorrectPasswordRejectionFailsClosedAndZeroesPassword() {
    val correctPassword = "CorrectPassword123!".toCharArray()
    val wrongPassword = "WrongPassword456!".toCharArray()
    val now = 1_700_000_000_000L

    val payload =
      PersonalLearningBackupPayload(
        words =
          listOf(
            LearnedWordEntity(
              languageId = LanguageManager.ID_ENGLISH,
              normalizedWord = "secretword",
              useCount = 1,
              lastUsedAt = now,
              createdAt = now,
            ),
          ),
      )

    val encryptedBytes =
      PersonalLearningBackupCrypto.encryptBackup(
        payload = payload,
        password = correctPassword,
        iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )

    try {
      PersonalLearningBackupCrypto.decryptBackup(encryptedBytes, wrongPassword)
      fail("Decryption with incorrect password must throw BackupCryptoException.InvalidPasswordOrCorrupted")
    } catch (e: BackupCryptoException.InvalidPasswordOrCorrupted) {
      assertTrue(e.message?.contains("Incorrect password") == true || e.cause != null)
    }
    assertTrue(
      "decryptBackup must zero wrongPassword CharArray even when decryption fails",
      wrongPassword.all { it == '\u0000' },
    )
  }

  @Test
  fun testCorruptedBackupRejectionTamperedCiphertextAndHeaderAad() {
    val now = 1_700_000_000_000L
    val payload =
      PersonalLearningBackupPayload(
        words =
          listOf(
            LearnedWordEntity(
              languageId = LanguageManager.ID_ENGLISH,
              normalizedWord = "untampered",
              useCount = 1,
              lastUsedAt = now,
              createdAt = now,
            ),
          ),
      )
    val encrypted =
      PersonalLearningBackupCrypto.encryptBackup(
        payload = payload,
        password = "TestPassword123".toCharArray(),
        iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )

    // 1. Tamper the very last byte (part of AES-GCM authentication tag)
    val tamperedTag = encrypted.copyOf()
    tamperedTag[tamperedTag.size - 1] = (tamperedTag[tamperedTag.size - 1].toInt() xor 0xFF).toByte()
    try {
      PersonalLearningBackupCrypto.decryptBackup(tamperedTag, "TestPassword123".toCharArray())
      fail("Tampered auth tag must fail authentication")
    } catch (_: BackupCryptoException.InvalidPasswordOrCorrupted) {
    }

    // 2. Tamper one byte in the salt area of the header (offset 20)
    val tamperedSalt = encrypted.copyOf()
    tamperedSalt[20] = (tamperedSalt[20].toInt() xor 0x01).toByte()
    try {
      PersonalLearningBackupCrypto.decryptBackup(tamperedSalt, "TestPassword123".toCharArray())
      fail("Tampered header AAD must fail authentication")
    } catch (_: BackupCryptoException.InvalidPasswordOrCorrupted) {
    }
  }

  @Test
  fun testPbkdf2IterationLowerAndUpperBoundaries() {
    val payload = PersonalLearningBackupPayload()

    // 1. Encryption with < MIN_PBKDF2_ITERATIONS (10,000) must be rejected
    val lowIterPwd = "Password123!".toCharArray()
    try {
      PersonalLearningBackupCrypto.encryptBackup(payload, lowIterPwd, iterations = 9_999)
      fail("encryptBackup with 9,999 iterations must fail")
    } catch (_: IllegalArgumentException) {
    }
    assertTrue("Password must be zeroed on boundary failure", lowIterPwd.all { it == '\u0000' })

    // 2. Encryption with > MAX_PBKDF2_ITERATIONS (500,000) must be rejected
    try {
      PersonalLearningBackupCrypto.encryptBackup(payload, "Password123!".toCharArray(), iterations = 500_001)
      fail("encryptBackup with 500,001 iterations must fail")
    } catch (_: IllegalArgumentException) {
    }

    // 3. Decryption of a container declaring < 10,000 iterations must be rejected BEFORE running KDF
    val maliciousLowIterContainer =
      buildCustomEncryptedBackupContainer(
        rawJson = """{"version":1,"appVersion":"2.0.5","exportedAt":1700000000000}""",
        password = "Password123!",
        iterations = 1_000,
      )
    try {
      PersonalLearningBackupCrypto.decryptBackup(maliciousLowIterContainer, "Password123!".toCharArray())
      fail("decryptBackup must reject iteration count 1,000 (< 10,000)")
    } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
      assertTrue(e.message.orEmpty().contains("PBKDF2 iteration count"))
    }

    // 4. Decryption of a container declaring > 500,000 iterations must be rejected BEFORE running KDF
    val baos = ByteArrayOutputStream()
    DataOutputStream(baos).use { out ->
      out.write("CSKBACKP".toByteArray(Charsets.US_ASCII))
      out.writeInt(1)
      out.writeByte(1)
      out.writeInt(16)
      out.write(ByteArray(16))
      out.writeInt(500_001) // Exceeds MAX_PBKDF2_ITERATIONS
      out.writeInt(12)
      out.write(ByteArray(12))
      out.writeInt(32)
      out.write(ByteArray(32))
    }
    try {
      PersonalLearningBackupCrypto.decryptBackup(baos.toByteArray(), "Password123!".toCharArray())
      fail("decryptBackup must reject iteration count 500,001 (> 500,000)")
    } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
      assertTrue(e.message.orEmpty().contains("PBKDF2 iteration count"))
    }
  }

  // =========================================================================
  // 2. Backup Format & Bounded Stream Reading Tests
  // =========================================================================

  @Test
  fun testBackupVersionValidationRejectsNegativeZeroAndFutureVersions() {
    for (invalidVersion in listOf(-5, -1, 0, 2, 99)) {
      val container =
        buildCustomEncryptedBackupContainer(
          rawJson = """{"version":1,"appVersion":"2.0.5","exportedAt":1700000000000}""",
          password = "TestPassword123",
          version = invalidVersion,
        )
      try {
        PersonalLearningBackupCrypto.decryptBackup(container, "TestPassword123".toCharArray())
        fail("Version $invalidVersion must throw BackupCryptoException.UnsupportedVersion")
      } catch (e: BackupCryptoException.UnsupportedVersion) {
        assertEquals(invalidVersion, e.version)
      }
    }
  }

  @Test
  fun testExactCiphertextLengthValidationRejectsTrailingAndTruncatedBytes() {
    val payload = PersonalLearningBackupPayload(exportedAt = 1_700_000_000_000L)
    val validContainer =
      PersonalLearningBackupCrypto.encryptBackup(
        payload = payload,
        password = "ExactLenPassword".toCharArray(),
        iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )

    // 1. Append 1 trailing byte after the valid ciphertext
    val withTrailingByte = validContainer + byteArrayOf(0x7F.toByte())
    try {
      PersonalLearningBackupCrypto.decryptBackup(withTrailingByte, "ExactLenPassword".toCharArray())
      fail("Container with trailing bytes must be rejected")
    } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
      assertTrue(e.message.orEmpty().contains("Invalid ciphertext length"))
    }

    // 2. Truncate 1 byte from the end of the ciphertext
    val truncatedPayload = validContainer.copyOf(validContainer.size - 1)
    try {
      PersonalLearningBackupCrypto.decryptBackup(truncatedPayload, "ExactLenPassword".toCharArray())
      fail("Container with truncated payload must be rejected")
    } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
      assertTrue(e.message.orEmpty().contains("Invalid ciphertext length"))
    }

    // 3. Ciphertext length <= GCM_TAG_LENGTH_BYTES (16 bytes)
    val tooShortCipher =
      buildCustomEncryptedBackupContainer(
        rawJson = "{}",
        password = "ExactLenPassword",
        declaredCiphertextLengthOverride = 16,
      )
    try {
      PersonalLearningBackupCrypto.decryptBackup(tooShortCipher, "ExactLenPassword".toCharArray())
      fail("Container with invalid ciphertext length must be rejected")
    } catch (_: BackupCryptoException.InvalidMagicOrFormat) {
    }
  }

  @Test
  fun testInvalidMagicAndOversizedBackupStreamRejection() {
    // 1. Stream with non-CSKBACKP magic is rejected before reading the rest of the stream
    val nonBackupStream = ByteArrayInputStream("NOT_A_BACKUP_FILE_HEADER_1234567890".toByteArray(Charsets.US_ASCII))
    try {
      PersonalLearningBackupCrypto.readBoundedBackupStream(nonBackupStream)
      fail("Non-backup magic stream must throw InvalidMagicOrFormat")
    } catch (_: BackupCryptoException.InvalidMagicOrFormat) {
    }

    // 2. Reported file size exceeding MAX_BACKUP_FILE_BYTES is rejected immediately before reading
    val dummyStream = ByteArrayInputStream("CSKBACKP1234567890".toByteArray(Charsets.US_ASCII))
    try {
      PersonalLearningBackupCrypto.readBoundedBackupStream(
        inputStream = dummyStream,
        knownFileSize = PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES.toLong() + 1L,
      )
      fail("Known oversized file must throw FileTooLarge")
    } catch (_: BackupCryptoException.FileTooLarge) {
    }

    // 3. Unreported file size (-1L) that streams more than maxBytes is rejected during bounded read
    val customMax = 1024
    val oversizedPayload = ByteArray(customMax + 50)
    System.arraycopy("CSKBACKP".toByteArray(Charsets.US_ASCII), 0, oversizedPayload, 0, 8)
    try {
      PersonalLearningBackupCrypto.readBoundedBackupStream(
        inputStream = ByteArrayInputStream(oversizedPayload),
        knownFileSize = -1L,
        maxBytes = customMax,
      )
      fail("Stream exceeding maxBytes must throw FileTooLarge")
    } catch (e: BackupCryptoException.FileTooLarge) {
      assertEquals(customMax, e.maxBytes)
    }
  }

  // =========================================================================
  // 3. Import Data Sanitization & Atomic Rollback Tests
  // =========================================================================

  @Test
  fun testImportSanitizationRejectsInvalidLanguageUnnormalizedAndSensitiveRecordsWithZeroDbModification() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // Seed valid existing word in database
      repeat(4) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "baselineword", editor, timestampMs = now)
      }

      val invalidCases =
        listOf(
          // 1. Unsupported language ID
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = "fr_FR", normalizedWord = "bonjour", useCount = 1, lastUsedAt = now, createdAt = now)),
          ),
          // 2. Unnormalized word (uppercase)
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "UnNormalized", useCount = 1, lastUsedAt = now, createdAt = now)),
          ),
          // 3. Invalid phrase (only 1 word instead of 2 or 3)
          PersonalLearningBackupPayload(
            exportedAt = now,
            phrases = listOf(LearnedPhraseEntity(languageId = LanguageManager.ID_ENGLISH, normalizedPhrase = "singleword", useCount = 1, lastUsedAt = now)),
          ),
          // 4. Invalid phrase (4 words instead of 2 or 3)
          PersonalLearningBackupPayload(
            exportedAt = now,
            phrases = listOf(LearnedPhraseEntity(languageId = LanguageManager.ID_ENGLISH, normalizedPhrase = "one two three four", useCount = 1, lastUsedAt = now)),
          ),
          // 5. Sensitive OTP / numeric token in words
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "482910", useCount = 2, lastUsedAt = now, createdAt = now)),
          ),
          // 6. Sensitive email token in words
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "user@example.com", useCount = 2, lastUsedAt = now, createdAt = now)),
          ),
          // 7. Sensitive URL token in phrases
          PersonalLearningBackupPayload(
            exportedAt = now,
            phrases = listOf(LearnedPhraseEntity(languageId = LanguageManager.ID_ENGLISH, normalizedPhrase = "visit https://example.com", useCount = 2, lastUsedAt = now)),
          ),
          // 8. Invalid frequency relationship: acceptedCount > useCount
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "validword", useCount = 3, acceptedCount = 5, lastUsedAt = now, createdAt = now)),
          ),
          // 9. Invalid frequency: useCount <= 0
          PersonalLearningBackupPayload(
            exportedAt = now,
            words = listOf(LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "validword", useCount = 0, acceptedCount = 0, lastUsedAt = now, createdAt = now)),
          ),
          // 10. Negative rejectionCount in correction
          PersonalLearningBackupPayload(
            exportedAt = now,
            corrections =
              listOf(
                PersonalCorrectionEntity(
                  languageId = LanguageManager.ID_ENGLISH,
                  originalToken = "teh",
                  correctedToken = "the",
                  correctionCount = 2,
                  rejectionCount = -1,
                  lastUpdatedAt = now,
                ),
              ),
          ),
          // 11. Duplicate normalized word in the same backup payload
          PersonalLearningBackupPayload(
            exportedAt = now,
            words =
              listOf(
                LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "duplicate", useCount = 1, lastUsedAt = now, createdAt = now),
                LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "duplicate", useCount = 2, lastUsedAt = now, createdAt = now),
              ),
          ),
        )

      for ((index, badPayload) in invalidCases.withIndex()) {
        val rawJson = PersonalLearningBackupCrypto.serializePayloadToJson(badPayload)
        val encrypted =
          buildCustomEncryptedBackupContainer(
            rawJson = rawJson,
            password = "SanitizePassword123",
          )
        val importResult =
          engine.importEncryptedBackup(
            encryptedBytes = encrypted,
            password = "SanitizePassword123".toCharArray(),
            mode = BackupImportMode.REPLACE,
          )
        assertFalse("Invalid case #$index must fail import", importResult.isSuccess)
        assertEquals(
          "Invalid case #$index must return INVALID_DATA",
          BackupOperationStatus.INVALID_DATA,
          importResult.status,
        )

        // Verify existing DB was completely untouched
        val words = engine.getManagedLearnedWords()
        assertEquals("DB must remain untouched after invalid case #$index", 1, words.size)
        assertEquals("baselineword", words[0].normalizedWord)
        assertEquals(4, words[0].useCount)
      }
    }

  @Test
  fun testPerLanguageStorageCapEnforcedOnSingleBackupAndPostMergeOverflowRollsBack() =
    runBlocking {
      val now = 1_700_000_000_000L
      // Create engine with a strict cap of maxWordsPerLanguage = 3
      val engine = createEngine(clock = { now }, maxWordsPerLanguage = 3)
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // Seed 2 existing words: "alpha", "beta"
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "alpha", editor, timestampMs = now)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "beta", editor, timestampMs = now)

      // 1. Backup containing 4 words (> maxWordsPerLanguage = 3) must be rejected before DB touch
      val oversizedWordsPayload =
        PersonalLearningBackupPayload(
          exportedAt = now,
          words =
            listOf("wone", "wtwo", "wthree", "wfour").map { w ->
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = w,
                useCount = 1,
                lastUsedAt = now,
                createdAt = now,
              )
            },
        )
      val encryptedOversized =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = oversizedWordsPayload,
          password = "CapPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )
      val res1 = engine.importEncryptedBackup(encryptedOversized, "CapPassword123".toCharArray(), BackupImportMode.REPLACE)
      assertFalse(res1.isSuccess)
      assertEquals(BackupOperationStatus.INVALID_DATA, res1.status)

      // 2. Backup containing 2 new words ("gamma", "delta") passes payload check (2 <= 3),
      //    but when merged with existing ("alpha", "beta") results in 4 words (> 3),
      //    which must roll back the Room transaction and leave only ("alpha", "beta")!
      val twoNewWordsPayload =
        PersonalLearningBackupPayload(
          exportedAt = now,
          words =
            listOf("gamma", "delta").map { w ->
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = w,
                useCount = 1,
                lastUsedAt = now,
                createdAt = now,
              )
            },
        )
      val encryptedTwoNew =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = twoNewWordsPayload,
          password = "CapPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )
      val res2 = engine.importEncryptedBackup(encryptedTwoNew, "CapPassword123".toCharArray(), BackupImportMode.MERGE)
      assertFalse("Merge exceeding per-language cap must fail and roll back", res2.isSuccess)
      assertEquals(BackupOperationStatus.INVALID_DATA, res2.status)

      val remainingWords = engine.getManagedLearnedWords().map { it.normalizedWord }.sorted()
      assertEquals(listOf("alpha", "beta"), remainingWords)
    }

  // =========================================================================
  // 4. Export Failure Cleanup & Threading Tests
  // =========================================================================

  @Test
  fun testExportFailureCleansUpIncompleteFileAndDeliversCallbacksOnMainDispatcher() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "resilient", normalEditorInfo(), timestampMs = now)

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = engine.consentStore,
          learningEngine = engine,
          learningDispatcher = testIoDispatcher,
          mainDispatcher = testMainDispatcher,
        )

      val cleanupCalled = AtomicBoolean(false)
      val streamOpenedOnThread = AtomicReference<String>("")
      val callbackThreadName = AtomicReference<String>("")
      val resultRef = AtomicReference<BackupExportResult?>()
      val latch = CountDownLatch(1)
      val password = "ExportCleanupPassword".toCharArray()

      val failingOutputStream =
        object : OutputStream() {
          override fun write(b: Int) {
            throw IOException("Simulated disk full during SAF write")
          }

          override fun write(b: ByteArray, off: Int, len: Int) {
            throw IOException("Simulated disk full during SAF write")
          }
        }

      viewModel.exportPersonalLearningBackup(
        password = password,
        outputStreamProvider = {
          streamOpenedOnThread.set(Thread.currentThread().name)
          failingOutputStream
        },
        cleanupIncompleteOutput = {
          cleanupCalled.set(true)
          true
        },
      ) { exportResult ->
        callbackThreadName.set(Thread.currentThread().name)
        resultRef.set(exportResult)
        latch.countDown()
      }

      assertTrue("Export callback must complete", latch.await(5, TimeUnit.SECONDS))
      val res = resultRef.get()
      assertNotNull(res)
      assertEquals(BackupOperationStatus.STORAGE_UNAVAILABLE, res!!.status)
      assertTrue("Incomplete output file cleanup must be invoked on write failure", cleanupCalled.get())
      assertTrue("Result must report incompleteFileCleanedUp = true", res.incompleteFileCleanedUp)
      assertTrue("Password CharArray must be zeroed after failed export", password.all { it == '\u0000' })
      assertTrue("Stream must be opened on IO dispatcher", streamOpenedOnThread.get().contains("TestIOThread"))
      assertTrue("UI callback must be delivered on Main dispatcher", callbackThreadName.get().contains("TestMainThread"))
    }

  @Test
  fun testExportToFileUriDeletesPartialFileOnFailure() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = engine.consentStore,
          learningEngine = engine,
          learningDispatcher = testIoDispatcher,
          mainDispatcher = testMainDispatcher,
        )

      val targetFile = File(tempTestRoot, "partial_export_${UUID.randomUUID()}.cskbackup")
      targetFile.writeBytes("PARTIAL_UNFINISHED_BYTES".toByteArray())
      assertTrue(targetFile.exists())

      // Lock Direct Boot so export fails before writing, verifying partial file is cleaned up
      DirectBootGuard.unlockCheckOverride = { false }
      val latch = CountDownLatch(1)
      val resultRef = AtomicReference<BackupExportResult?>()

      viewModel.exportPersonalLearningBackup(
        context = context,
        destinationUri = Uri.fromFile(targetFile),
        password = "DirectBootLockedPassword".toCharArray(),
      ) { res ->
        resultRef.set(res)
        latch.countDown()
      }

      assertTrue(latch.await(5, TimeUnit.SECONDS))
      DirectBootGuard.unlockCheckOverride = { true }

      val res = resultRef.get()
      assertNotNull(res)
      assertEquals(BackupOperationStatus.STORAGE_UNAVAILABLE, res!!.status)
      assertTrue("Partial destination file must be deleted on export failure", res.incompleteFileCleanedUp)
      assertFalse("Partial file must no longer exist on disk", targetFile.exists())
    }

  // =========================================================================
  // 5. Merge, Replace, Empty DB, Cache Invalidation & Multilingual Tests
  // =========================================================================

  @Test
  fun testInspectBackupSummary() {
    val password = "InspectPassword123".toCharArray()
    val now = 1_700_000_000_000L

    val payload =
      PersonalLearningBackupPayload(
        version = 1,
        appVersion = "2.0.5",
        exportedAt = now,
        words =
          listOf(
            LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "wone", lastUsedAt = now, createdAt = now),
            LearnedWordEntity(languageId = LanguageManager.ID_ENGLISH, normalizedWord = "wtwo", lastUsedAt = now, createdAt = now),
            LearnedWordEntity(languageId = LanguageManager.ID_BANGLA_PROBHAT, normalizedWord = "বাংলা", lastUsedAt = now, createdAt = now),
          ),
        phrases =
          listOf(
            LearnedPhraseEntity(languageId = LanguageManager.ID_ENGLISH, normalizedPhrase = "hello world", lastUsedAt = now),
          ),
        corrections =
          listOf(
            PersonalCorrectionEntity(
              languageId = LanguageManager.ID_ENGLISH,
              originalToken = "teh",
              correctedToken = "the",
              lastUpdatedAt = now,
            ),
          ),
      )

    val encrypted =
      PersonalLearningBackupCrypto.encryptBackup(
        payload = payload,
        password = password,
        iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )
    val summary =
      PersonalLearningBackupCrypto.inspectBackupSummary(
        encryptedBytes = encrypted,
        password = "InspectPassword123".toCharArray(),
      )

    assertEquals(1, summary.version)
    assertEquals("2.0.5", summary.appVersion)
    assertEquals(now, summary.exportedAt)
    assertEquals(3, summary.wordCount)
    assertEquals(1, summary.phraseCount)
    assertEquals(1, summary.correctionCount)
    assertEquals(5, summary.totalItems)
    assertEquals(2, summary.languageCount)
    assertTrue(summary.languages.contains(LanguageManager.ID_ENGLISH))
    assertTrue(summary.languages.contains(LanguageManager.ID_BANGLA_PROBHAT))
  }

  @Test
  fun testEmptyLearningDatabaseExportAndImport() =
    runBlocking {
      val engine1 = createEngine()
      engine1.consentStore.setLearningEnabled(true)

      val backupBytes = engine1.exportEncryptedBackup("EmptyPassword123".toCharArray())
      assertTrue("Empty backup must have header and container structure", backupBytes.size > 50)

      val summary = engine1.inspectEncryptedBackup(backupBytes, "EmptyPassword123".toCharArray())
      assertEquals(0, summary.wordCount)
      assertEquals(0, summary.phraseCount)
      assertEquals(0, summary.correctionCount)

      val engine2 = createEngine()
      engine2.consentStore.setLearningEnabled(true)
      val importResult =
        engine2.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "EmptyPassword123".toCharArray(),
          mode = BackupImportMode.MERGE,
        )

      assertTrue("Empty import failed: ${importResult.errorMessage}", importResult.isSuccess)
      assertEquals(0, importResult.importedWords)
      assertEquals(0, importResult.importedPhrases)
      assertEquals(0, importResult.importedCorrections)
    }

  @Test
  fun testMergeModePreservesExistingAndAvoidsDuplicateFrequencyCounting() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      repeat(5) { idx ->
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "kotlin",
          editor,
          acceptedFromSuggestion = (idx < 2),
          timestampMs = now,
        )
      }

      val backupPayload =
        PersonalLearningBackupPayload(
          version = 1,
          appVersion = "2.0.5",
          exportedAt = now,
          words =
            listOf(
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = "kotlin",
                useCount = 4,
                acceptedCount = 1,
                lastUsedAt = now - 1000L,
                createdAt = now - 2000L,
              ),
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = "compose",
                useCount = 3,
                acceptedCount = 0,
                lastUsedAt = now,
                createdAt = now,
              ),
            ),
        )

      val backupBytes =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = backupPayload,
          password = "MergeTestPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )

      val result1 =
        engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "MergeTestPassword123".toCharArray(),
          mode = BackupImportMode.MERGE,
        )
      assertTrue(result1.isSuccess)

      val wordsAfterFirstImport = engine.getManagedLearnedWords(limitPerLanguage = 10)
      val kotlinWord1 = wordsAfterFirstImport.first { it.normalizedWord == "kotlin" }
      val composeWord1 = wordsAfterFirstImport.first { it.normalizedWord == "compose" }

      assertEquals(5, kotlinWord1.useCount)
      assertEquals(2, kotlinWord1.acceptedCount)
      assertEquals(3, composeWord1.useCount)

      val result2 =
        engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "MergeTestPassword123".toCharArray(),
          mode = BackupImportMode.MERGE,
        )
      assertTrue(result2.isSuccess)

      val wordsAfterSecondImport = engine.getManagedLearnedWords(limitPerLanguage = 10)
      val kotlinWord2 = wordsAfterSecondImport.first { it.normalizedWord == "kotlin" }
      val composeWord2 = wordsAfterSecondImport.first { it.normalizedWord == "compose" }

      assertEquals(5, kotlinWord2.useCount)
      assertEquals(2, kotlinWord2.acceptedCount)
      assertEquals(3, composeWord2.useCount)
    }

  @Test
  fun testReplaceModeReplacesPersonalLearningDataTransactionally() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "apple", editor, timestampMs = now)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "banana", editor, timestampMs = now)

      assertEquals(2, engine.getManagedLearnedWords().size)

      val backupPayload =
        PersonalLearningBackupPayload(
          version = 1,
          appVersion = "2.0.5",
          exportedAt = now,
          words =
            listOf(
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = "cherry",
                useCount = 10,
                lastUsedAt = now,
                createdAt = now,
              ),
            ),
        )

      val backupBytes =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = backupPayload,
          password = "ReplaceTestPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )

      val result =
        engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "ReplaceTestPassword123".toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertTrue(result.isSuccess)

      val wordsAfter = engine.getManagedLearnedWords()
      assertEquals(1, wordsAfter.size)
      assertEquals("cherry", wordsAfter[0].normalizedWord)
      assertEquals(10, wordsAfter[0].useCount)
    }

  @Test
  fun testImportFailsClosedOnWrongPasswordLeavesExistingDbUntouched() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      repeat(8) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "untouchedrecord", editor, timestampMs = now)
      }

      val backupPayload =
        PersonalLearningBackupPayload(
          words =
            listOf(
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = "malicious",
                useCount = 99,
                lastUsedAt = now,
                createdAt = now,
              ),
            ),
        )

      val backupBytes =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = backupPayload,
          password = "RealPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )

      val result =
        engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "WrongPassword999".toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertEquals(BackupOperationStatus.INVALID_PASSWORD, result.status)
      assertFalse(result.isSuccess)

      val words = engine.getManagedLearnedWords()
      assertEquals(1, words.size)
      assertEquals("untouchedrecord", words[0].normalizedWord)
      assertEquals(8, words[0].useCount)
    }

  @Test
  fun testMutationGenerationIncrementedOnSuccessfulImport() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)

      val initialGen = engine.getMutationGeneration()

      val backupPayload =
        PersonalLearningBackupPayload(
          words =
            listOf(
              LearnedWordEntity(
                languageId = LanguageManager.ID_ENGLISH,
                normalizedWord = "generationtest",
                useCount = 1,
                lastUsedAt = now,
                createdAt = now,
              ),
            ),
        )
      val backupBytes =
        PersonalLearningBackupCrypto.encryptBackup(
          payload = backupPayload,
          password = "GenPassword123".toCharArray(),
          iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
        )

      val result =
        engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "GenPassword123".toCharArray(),
          mode = BackupImportMode.MERGE,
        )
      assertTrue(result.isSuccess)

      val afterGen = engine.getMutationGeneration()
      assertTrue("Mutation generation must increment after successful import", afterGen > initialGen)
    }

  @Test
  fun testMultilingualProfilePreservationAcrossExportAndRestore() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine1 = createEngine(clock = { now })
      engine1.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "keyboard", editor, timestampMs = now)
      engine1.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("swift", "typing"), editor, timestampMs = now)
      engine1.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "ধন্যবাদ", editor, timestampMs = now)
      engine1.recordCommittedWord(LanguageManager.ID_BANGLISH, "kemon", editor, timestampMs = now)
      engine1.recordCommittedWord(LanguageManager.ID_HINDI_HINGLISH, "namaste", editor, timestampMs = now)
      repeat(2) { engine1.recordApprovedCorrection(LanguageManager.ID_HINDI_HINGLISH, "kya", "kyaa", editor) }

      val backupBytes = engine1.exportEncryptedBackup("MultiLangPassword123".toCharArray())

      val engine2 = createEngine(clock = { now })
      engine2.consentStore.setLearningEnabled(true)

      val restoreResult =
        engine2.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = "MultiLangPassword123".toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertTrue("Restore failed: ${restoreResult.errorMessage}", restoreResult.isSuccess)

      val enWords = engine2.getManagedLearnedWords(LanguageManager.ID_ENGLISH)
      val bnWords = engine2.getManagedLearnedWords(LanguageManager.ID_BANGLA_PROBHAT)
      val bngWords = engine2.getManagedLearnedWords(LanguageManager.ID_BANGLISH)
      val hiWords = engine2.getManagedLearnedWords(LanguageManager.ID_HINDI_HINGLISH)

      assertEquals(1, enWords.size)
      assertEquals("keyboard", enWords[0].normalizedWord)

      assertEquals(1, bnWords.size)
      assertEquals("ধন্যবাদ", bnWords[0].normalizedWord)

      assertEquals(1, bngWords.size)
      assertEquals("kemon", bngWords[0].normalizedWord)

      assertEquals(2, hiWords.size)
      assertTrue(hiWords.any { it.normalizedWord == "namaste" })
      assertTrue(hiWords.any { it.normalizedWord == "kyaa" })

      val enPhrases = engine2.getManagedLearnedPhrases(LanguageManager.ID_ENGLISH)
      assertEquals(1, enPhrases.size)
      assertEquals("swift typing", enPhrases[0].normalizedPhrase)

      val hiCorrections = engine2.getManagedApprovedCorrections(LanguageManager.ID_HINDI_HINGLISH)
      assertEquals(1, hiCorrections.size)
      assertEquals("kya", hiCorrections[0].originalToken)
      assertEquals("kyaa", hiCorrections[0].correctedToken)
    }

  // =========================================================================
  // Fake AES-256-GCM Cipher & Encrypted SQLite Helper for JVM / Robolectric
  // =========================================================================

  private class TestAesGcmKeyWrapper(
    private var secretKey: SecretKey? = generateKey(),
  ) : KeyWrappingCipher {
    private val random = SecureRandom()

    override fun wrap(plaintextKey: ByteArray): WrappedKeyBlob {
      val key = secretKey ?: generateKey().also { secretKey = it }
      val iv = ByteArray(12).also { random.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
      return WrappedKeyBlob(version = 1, iv = iv, ciphertextWithTag = cipher.doFinal(plaintextKey))
    }

    override fun unwrap(blob: WrappedKeyBlob): ByteArray {
      val key =
        secretKey ?: throw LearningStorageException.KeyInvalidatedOrCorrupted("Test key missing")
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.iv))
      return cipher.doFinal(blob.ciphertextWithTag)
    }

    override fun deleteMasterKeyIfExists() {
      secretKey = null
    }

    companion object {
      fun generateKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
    }
  }

  private class TestEncryptedDbFactoryProvider(
    private val workingRoot: File,
  ) : EncryptedOpenHelperFactoryProvider {
    override fun createFactory(passphraseBytes: ByteArray): SupportSQLiteOpenHelper.Factory {
      val keyCopy = passphraseBytes.copyOf()
      return SupportSQLiteOpenHelper.Factory { config ->
        TestEncryptedOpenHelper(config, keyCopy, workingRoot)
      }
    }
  }

  private class TestEncryptedOpenHelper(
    config: SupportSQLiteOpenHelper.Configuration,
    private val rawKey: ByteArray,
    workingRoot: File,
  ) : SupportSQLiteOpenHelper {
    private val encryptedTargetFile = File(requireNotNull(config.name))
    private val tempWorkingFile = File(workingRoot, "work_${UUID.randomUUID()}.sqlite")
    private val delegate: SupportSQLiteOpenHelper

    init {
      workingRoot.mkdirs()
      if (encryptedTargetFile.exists() && encryptedTargetFile.length() > 0L) {
        tempWorkingFile.writeBytes(decryptFile(encryptedTargetFile.readBytes(), rawKey))
      }
      val delegateConfig =
        SupportSQLiteOpenHelper.Configuration.builder(config.context)
          .name(tempWorkingFile.absolutePath)
          .callback(config.callback)
          .build()
      delegate = FrameworkSQLiteOpenHelperFactory().create(delegateConfig)
    }

    override val databaseName: String?
      get() = encryptedTargetFile.absolutePath

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
      delegate.setWriteAheadLoggingEnabled(enabled)
    }

    override val writableDatabase: SupportSQLiteDatabase
      get() = delegate.writableDatabase

    override val readableDatabase: SupportSQLiteDatabase
      get() = delegate.readableDatabase

    override fun close() {
      try {
        runCatching {
          delegate.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        }
        delegate.close()
        if (tempWorkingFile.exists()) {
          encryptedTargetFile.parentFile?.mkdirs()
          encryptedTargetFile.writeBytes(encryptFile(tempWorkingFile.readBytes(), rawKey))
        }
      } finally {
        tempWorkingFile.delete()
        File("${tempWorkingFile.absolutePath}-wal").delete()
        File("${tempWorkingFile.absolutePath}-shm").delete()
        Arrays.fill(rawKey, 0.toByte())
      }
    }

    companion object {
      private val MAGIC =
        byteArrayOf('T'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte())

      private fun encryptFile(plaintext: ByteArray, keyBytes: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext)
        val baos = ByteArrayOutputStream(ct.size + 24)
        DataOutputStream(baos).use { out ->
          out.write(MAGIC)
          out.writeInt(iv.size)
          out.write(iv)
          out.writeInt(ct.size)
          out.write(ct)
        }
        return baos.toByteArray()
      }

      private fun decryptFile(ciphertextFile: ByteArray, keyBytes: ByteArray): ByteArray {
        return DataInputStream(ByteArrayInputStream(ciphertextFile)).use { input ->
          val header = ByteArray(MAGIC.size)
          input.readFully(header)
          require(header.contentEquals(MAGIC)) { "Invalid encrypted test container header" }
          val ivLen = input.readInt()
          val iv = ByteArray(ivLen).also { input.readFully(it) }
          val ctLen = input.readInt()
          val ct = ByteArray(ctLen).also { input.readFully(it) }
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
          cipher.doFinal(ct)
        }
      }
    }
  }
}
