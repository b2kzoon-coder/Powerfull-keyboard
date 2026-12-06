package com.example.learning.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.privacy.FieldRejectionReason
import com.example.learning.privacy.PersonalLearningPrivacyGuard
import com.example.learning.privacy.TokenRejectionReason
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningEncryptedStorageTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    tempTestRoot = File(context.noBackupFilesDir, "personal_learning_test_${UUID.randomUUID()}")
    tempTestRoot.mkdirs()
    cleanVaultDirectory()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    cleanVaultDirectory()
    tempTestRoot.deleteRecursively()
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  /**
   * Real AES-256-GCM key wrapper for JVM tests (mirrors AndroidKeyStoreAesGcmWrapper cryptography
   * without requiring device TEE/AndroidKeyStore hardware).
   */
  private class JvmAesGcmKeyWrapper(
    private var secretKey: SecretKey? = generateAes256Key(),
  ) : KeyWrappingCipher {

    private val random = SecureRandom()

    fun rotateMasterKeyToSimulateInvalidation() {
      secretKey = generateAes256Key()
    }

    fun deleteKeyToSimulateMissingAlias() {
      secretKey = null
    }

    override fun wrap(plaintextKey: ByteArray): WrappedKeyBlob {
      val key = secretKey ?: generateAes256Key().also { secretKey = it }
      val iv = ByteArray(12).also { random.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
      val ciphertext = cipher.doFinal(plaintextKey)
      return WrappedKeyBlob(version = 1, iv = iv, ciphertextWithTag = ciphertext)
    }

    override fun unwrap(blob: WrappedKeyBlob): ByteArray {
      val key =
        secretKey
          ?: throw LearningStorageException.KeyInvalidatedOrCorrupted("Simulated Keystore key missing.")
      return try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.iv))
        cipher.doFinal(blob.ciphertextWithTag)
      } catch (e: AEADBadTagException) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
      } catch (e: Throwable) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
      }
    }

    override fun deleteMasterKeyIfExists() {
      secretKey = null
    }

    companion object {
      fun generateAes256Key(): SecretKey {
        val gen = KeyGenerator.getInstance("AES")
        gen.init(256, SecureRandom())
        return gen.generateKey()
      }
    }
  }

  /**
   * Test-only AES-256-GCM encrypted SQLite file wrapper strictly inside `src/test`.
   *
   * On Robolectric JVM (where Android Bionic `libsqlcipher.so` cannot be loaded), this factory
   * encrypts the persisted database file at rest with AES-256-GCM using the unwrapped 256-bit
   * database key, authenticates every reopen with GCM tag verification, and fails closed on wrong
   * keys or corrupted ciphertext — enabling true end-to-end encryption lifecycle verification on JVM.
   */
  private class TestAesGcmDatabaseFactoryProvider(
    private val workingRoot: File,
  ) : EncryptedOpenHelperFactoryProvider {

    val factoryCreationCount = AtomicInteger(0)

    override fun createFactory(passphraseBytes: ByteArray): SupportSQLiteOpenHelper.Factory {
      factoryCreationCount.incrementAndGet()
      val keyCopy = passphraseBytes.copyOf()
      Arrays.fill(passphraseBytes, 0.toByte())
      return SupportSQLiteOpenHelper.Factory { configuration ->
        TestEncryptedSupportOpenHelper(
          configuration = configuration,
          rawKey = keyCopy,
          workingRoot = workingRoot,
        )
      }
    }
  }

  private class TestEncryptedSupportOpenHelper(
    private val configuration: SupportSQLiteOpenHelper.Configuration,
    rawKey: ByteArray,
    private val workingRoot: File,
  ) : SupportSQLiteOpenHelper {

    private val encryptedFile = File(requireNotNull(configuration.name))
    private val aesKey = SecretKeySpec(rawKey.copyOf(), "AES")
    private val workingFile = File(workingRoot, "work_${UUID.randomUUID()}.db")
    private val delegate: SupportSQLiteOpenHelper
    private val secureRandom = SecureRandom()
    @Volatile private var closed = false

    init {
      Arrays.fill(rawKey, 0.toByte())
      workingRoot.mkdirs()
      if (encryptedFile.exists() && encryptedFile.length() > 0L) {
        val plaintextSqlite = decryptVaultFile(encryptedFile.readBytes())
        workingFile.writeBytes(plaintextSqlite)
      }
      val delegateConfig =
        SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
          .name(workingFile.absolutePath)
          .callback(configuration.callback)
          .build()
      delegate = FrameworkSQLiteOpenHelperFactory().create(delegateConfig)
    }

    override val databaseName: String?
      get() = configuration.name

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
      delegate.setWriteAheadLoggingEnabled(enabled)
    }

    override val writableDatabase: SupportSQLiteDatabase
      get() = delegate.writableDatabase

    override val readableDatabase: SupportSQLiteDatabase
      get() = delegate.readableDatabase

    override fun close() {
      if (closed) return
      closed = true
      try {
        runCatching {
          delegate.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        }
      } finally {
        delegate.close()
      }
      if (workingFile.exists()) {
        val plaintextBytes = workingFile.readBytes()
        encryptedFile.parentFile?.mkdirs()
        encryptedFile.writeBytes(encryptVaultFile(plaintextBytes))
        Arrays.fill(plaintextBytes, 0.toByte())
        deleteWorkingFiles()
      }
    }

    private fun deleteWorkingFiles() {
      val base = workingFile.absolutePath
      listOf(workingFile, File("$base-wal"), File("$base-shm"), File("$base-journal")).forEach {
        if (it.exists()) it.delete()
      }
    }

    private fun encryptVaultFile(plaintext: ByteArray): ByteArray {
      val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
      val ciphertext = cipher.doFinal(plaintext)
      val out = ByteArrayOutputStream(ciphertext.size + 32)
      DataOutputStream(out).use { dos ->
        dos.write(VAULT_DB_MAGIC)
        dos.writeByte(1)
        dos.writeByte(iv.size)
        dos.write(iv)
        dos.writeInt(ciphertext.size)
        dos.write(ciphertext)
      }
      return out.toByteArray()
    }

    private fun decryptVaultFile(encrypted: ByteArray): ByteArray {
      return try {
        DataInputStream(ByteArrayInputStream(encrypted)).use { dis ->
          val magic = ByteArray(VAULT_DB_MAGIC.size)
          dis.readFully(magic)
          if (!magic.contentEquals(VAULT_DB_MAGIC)) {
            throw SQLiteDatabaseCorruptException("file is not a database: invalid vault header")
          }
          val version = dis.readUnsignedByte()
          if (version != 1) {
            throw SQLiteDatabaseCorruptException("file is not a database: unsupported vault version")
          }
          val ivLen = dis.readUnsignedByte()
          val iv = ByteArray(ivLen)
          dis.readFully(iv)
          val len = dis.readInt()
          val ciphertext = ByteArray(len)
          dis.readFully(ciphertext)
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
          cipher.doFinal(ciphertext)
        }
      } catch (e: AEADBadTagException) {
        throw SQLiteDatabaseCorruptException("file is not a database: HMAC/AES-GCM wrong key")
      } catch (e: SQLiteDatabaseCorruptException) {
        throw e
      } catch (e: Throwable) {
        throw SQLiteDatabaseCorruptException("database disk image is malformed")
      }
    }

    companion object {
      private val VAULT_DB_MAGIC = byteArrayOf('C'.code.toByte(), 'S'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte())
    }
  }

  private fun createTestRepository(
    wrapper: JvmAesGcmKeyWrapper = JvmAesGcmKeyWrapper(),
    factoryProvider: TestAesGcmDatabaseFactoryProvider = TestAesGcmDatabaseFactoryProvider(tempTestRoot),
    dbFile: File = EncryptedLearningDatabase.resolveDatabaseFile(context),
  ): Triple<PersonalLearningRepository, LearningKeyManager, TestAesGcmDatabaseFactoryProvider> {
    val keyManager = LearningKeyManager(keyWrapper = wrapper)
    val repo =
      PersonalLearningRepository(
        context = context,
        ioDispatcher = Dispatchers.IO,
        keyManager = keyManager,
        factoryProvider = factoryProvider,
        databaseFileOverride = dbFile,
      )
    return Triple(repo, keyManager, factoryProvider)
  }

  // =========================================================================
  // 1. Database encryption — recognizable test words must NOT appear in plaintext
  // =========================================================================
  @Test
  fun test01_databaseFileIsEncryptedAndContainsNoPlaintextWords() = runBlocking {
    val wrapper = JvmAesGcmKeyWrapper()
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, _, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)

    val englishSentinel = "composeswiftsentinel"
    val bengaliSentinel = "ধন্যবাদ"
    val phraseSentinel = "good morning"

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, englishSentinel, accepted = true)
    repo.upsertLearnedWord(LanguageManager.ID_BANGLA_PROBHAT, bengaliSentinel)
    repo.upsertLearnedPhrase(LanguageManager.ID_ENGLISH, phraseSentinel)
    repo.close()

    assertTrue("Encrypted DB file must exist on disk", dbFile.exists())
    val rawDiskBytes = dbFile.readBytes()
    assertTrue("Encrypted DB file must be non-empty", rawDiskBytes.size > 64)

    val rawUtf8 = String(rawDiskBytes, StandardCharsets.UTF_8)
    val rawIso = String(rawDiskBytes, StandardCharsets.ISO_8859_1)

    assertFalse("Plaintext SQLite header must NOT appear on disk", rawIso.contains("SQLite format 3"))
    assertFalse("English sentinel must NOT appear in plaintext", rawUtf8.contains(englishSentinel, ignoreCase = true))
    assertFalse("Bengali sentinel must NOT appear in plaintext", rawUtf8.contains(bengaliSentinel))
    assertFalse("Phrase sentinel must NOT appear in plaintext", rawUtf8.contains(phraseSentinel, ignoreCase = true))

    // Verify reopening with the same wrapped key decrypts & restores exact records
    val (reopenedRepo, _, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)
    val wordsEn = reopenedRepo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
    val wordsBn = reopenedRepo.getWordsByLanguage(LanguageManager.ID_BANGLA_PROBHAT)
    val phrasesEn = reopenedRepo.getLearnedPhrases(LanguageManager.ID_ENGLISH)

    assertEquals(1, wordsEn.size)
    assertEquals(englishSentinel.lowercase(), wordsEn.first().normalizedWord)
    assertEquals(1, wordsBn.size)
    assertEquals(bengaliSentinel, wordsBn.first().normalizedWord)
    assertEquals(1, phrasesEn.size)
    assertEquals(phraseSentinel, phrasesEn.first().normalizedPhrase)
    reopenedRepo.close()
  }

  // =========================================================================
  // 2. Keystore key generation (random 256-bit, never stored in plaintext or SharedPreferences)
  // =========================================================================
  @Test
  fun test02_keystoreKeyGenerationProducesUniqueRandom256BitKeysNotInPlaintextOrPrefs() {
    val wrapper1 = JvmAesGcmKeyWrapper()
    val km1 = LearningKeyManager(keyWrapper = wrapper1)
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)

    val key1 = km1.obtainOrCreateDatabaseKey(context, dbFile)
    assertEquals(32, key1.size)
    assertFalse("Generated key must not be all zeros", key1.all { it == 0.toByte() })

    val wrappedFile = km1.resolveWrappedKeyFile(context)
    assertTrue("Wrapped key must live inside noBackupFilesDir", wrappedFile.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
    assertTrue("Wrapped key file must exist", wrappedFile.exists())

    // Confirm raw plaintext key bytes do NOT appear verbatim inside vault_key.bin
    val fileBytes = wrappedFile.readBytes()
    assertFalse("Raw database key must never be stored in plaintext", containsSubarray(fileBytes, key1))

    // Confirm ordinary SharedPreferences contain zero key entries
    val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
    val prefsFiles = prefsDir.listFiles().orEmpty()
    for (prefFile in prefsFiles) {
      assertFalse("Ordinary SharedPreferences must never contain vault key", prefFile.name.contains("vault_key"))
    }

    // Re-provisioning after clean wipe generates a completely different random 256-bit key
    km1.wipeKeyMaterialForUserReset(context)
    val key2 = km1.obtainOrCreateDatabaseKey(context, dbFile)
    assertEquals(32, key2.size)
    assertFalse("Two generated random keys must never collide", key1.contentEquals(key2))
  }

  // =========================================================================
  // 3. Key wrapping and unwrapping lifecycle (AES-256-GCM randomized IVs & serialization)
  // =========================================================================
  @Test
  fun test03_keyWrappingAndUnwrappingRoundTripAndRandomizedIv() {
    val wrapper = JvmAesGcmKeyWrapper()
    val km = LearningKeyManager(keyWrapper = wrapper)
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)

    val initialKey = km.obtainOrCreateDatabaseKey(context, dbFile)
    val unwrappedKey = km.unwrapExistingDatabaseKey(context)
    assertTrue("Unwrapped key must match original 256-bit key", initialKey.contentEquals(unwrappedKey))

    // Wrapping the same plaintext key twice MUST produce distinct random IVs and ciphertexts
    val wrapA = wrapper.wrap(initialKey)
    val wrapB = wrapper.wrap(initialKey)
    assertFalse("AES-GCM IVs must be randomized per wrap", wrapA.iv.contentEquals(wrapB.iv))
    assertFalse("AES-GCM ciphertexts must differ per wrap", wrapA.ciphertextWithTag.contentEquals(wrapB.ciphertextWithTag))

    val serialized = LearningKeyManager.serializeWrappedBlob(wrapA)
    val deserialized = LearningKeyManager.deserializeWrappedBlob(serialized)
    assertEquals(wrapA, deserialized)
    assertTrue(initialKey.contentEquals(wrapper.unwrap(deserialized)))
  }

  // =========================================================================
  // 4. Wrong or invalid key handling & Keystore invalidation (fail-closed, never auto-recreate)
  // =========================================================================
  @Test
  fun test04_wrongKeyInvalidatedKeystoreAndMissingKeyFailClosedWithoutDestroyingDb() = runBlocking {
    val wrapper = JvmAesGcmKeyWrapper()
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, km, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "important")
    repo.close()

    val originalDbBytes = dbFile.readBytes()
    val keyFile = km.resolveWrappedKeyFile(context)
    val originalKeyBytes = keyFile.readBytes()

    // Case A: Keystore master key rotated/invalidated -> fail closed, keep DB & key file untouched
    wrapper.rotateMasterKeyToSimulateInvalidation()
    try {
      km.obtainOrCreateDatabaseKey(context, dbFile)
      fail("Expected KeyInvalidatedOrCorrupted when master wrapping key changed")
    } catch (_: LearningStorageException.KeyInvalidatedOrCorrupted) {
      // Expected fail-closed behavior
    }
    assertTrue("Existing encrypted DB must NOT be modified or deleted", dbFile.readBytes().contentEquals(originalDbBytes))
    assertTrue("Existing wrapped key file must NOT be silently overwritten", keyFile.readBytes().contentEquals(originalKeyBytes))

    // Case B: Tampered wrapped key blob -> fails GCM authentication
    val tamperedBytes = originalKeyBytes.copyOf()
    tamperedBytes[tamperedBytes.lastIndex] = (tamperedBytes[tamperedBytes.lastIndex].toInt() xor 0xFF).toByte()
    keyFile.writeBytes(tamperedBytes)
    try {
      km.unwrapExistingDatabaseKey(context)
      fail("Expected KeyInvalidatedOrCorrupted on tampered wrapped key blob")
    } catch (_: LearningStorageException.KeyInvalidatedOrCorrupted) {
      // Expected
    }

    // Case C: Wrapped key file deleted while encrypted DB still exists -> MUST NOT silently generate new key
    keyFile.delete()
    assertFalse(keyFile.exists())
    assertTrue(dbFile.exists())
    try {
      km.obtainOrCreateDatabaseKey(context, dbFile)
      fail("Must refuse to create a fresh key when an encrypted database already exists")
    } catch (_: LearningStorageException.KeyInvalidatedOrCorrupted) {
      // Expected
    }
    assertFalse("Must not silently recreate vault_key.bin", keyFile.exists())
    assertTrue("Existing encrypted DB must remain intact", dbFile.readBytes().contentEquals(originalDbBytes))

    // Case D: Opening encrypted DB directly with a different 256-bit DB key -> fails closed
    val wrongDbKey = ByteArray(32) { 0x42 }
    val wrongKeyManager =
      LearningKeyManager(
        keyWrapper = object : KeyWrappingCipher {
          override fun wrap(plaintextKey: ByteArray) = wrapper.wrap(plaintextKey)
          override fun unwrap(blob: WrappedKeyBlob) = wrongDbKey.copyOf()
          override fun deleteMasterKeyIfExists() {}
        },
      )
    keyFile.writeBytes(originalKeyBytes)
    try {
      kotlinx.coroutines.withContext(Dispatchers.IO) {
        EncryptedLearningDatabase.openEncrypted(
          context = context,
          keyManager = wrongKeyManager,
          factoryProvider = TestAesGcmDatabaseFactoryProvider(tempTestRoot),
          databaseFileOverride = dbFile,
        )
      }
      fail("Opening encrypted DB with wrong key must fail closed")
    } catch (e: LearningStorageException) {
      assertTrue(
        "Expected KeyInvalidatedOrCorrupted or DatabaseCorrupted, got $e",
        e is LearningStorageException.KeyInvalidatedOrCorrupted || e is LearningStorageException.DatabaseCorrupted,
      )
    }
    assertTrue("Encrypted DB must stay untouched after wrong-key open attempt", dbFile.readBytes().contentEquals(originalDbBytes))
  }

  // =========================================================================
  // 5. Locked-device (Direct Boot) rejection
  // =========================================================================
  @Test
  fun test05_lockedDeviceDirectBootRejectsKeyAccessAndRepositoryOperations() = runBlocking {
    DirectBootGuard.unlockCheckOverride = { false }
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, km, _) = createTestRepository(dbFile = dbFile)

    try {
      km.obtainOrCreateDatabaseKey(context, dbFile)
      fail("Key manager must fail closed while Direct Boot is locked")
    } catch (_: LearningStorageException.DirectBootLocked) {
      // Expected
    }

    try {
      repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "hello")
      fail("Repository write must fail closed while Direct Boot is locked")
    } catch (_: LearningStorageException.DirectBootLocked) {
      // Expected
    }

    try {
      repo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
      fail("Repository read must fail closed while Direct Boot is locked")
    } catch (_: LearningStorageException.DirectBootLocked) {
      // Expected
    }

    assertFalse("Database must not initialize while locked", repo.isInitialized())
    assertFalse("No DB file may be created while locked", dbFile.exists())
    assertFalse("No key file may be created while locked", km.resolveWrappedKeyFile(context).exists())
  }

  // =========================================================================
  // 6. Database creation & lazy initialization in noBackupFilesDir
  // =========================================================================
  @Test
  fun test06_databaseCreationIsLazyLocatedInNoBackupDirAndPassesIntegrityCheck() = runBlocking {
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, _, factoryProvider) = createTestRepository(dbFile = dbFile)

    // Lazy init: constructing repository must NOT open DB or create files
    assertFalse(repo.isInitialized())
    assertFalse(dbFile.exists())
    assertEquals(0, factoryProvider.factoryCreationCount.get())

    assertTrue(dbFile.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
    assertTrue(repo.verifyIntegrity())
    assertTrue(repo.isInitialized())
    assertEquals(1, factoryProvider.factoryCreationCount.get())

    // Repeated calls must reuse the single initialized database instance
    assertTrue(repo.verifyIntegrity())
    assertEquals(1, factoryProvider.factoryCreationCount.get())
    repo.close()
  }

  // =========================================================================
  // 7. Insert and retrieve (words, frequent, recent, phrases, corrections, metadata)
  // =========================================================================
  @Test
  fun test07_insertAndRetrieveWordsPhrasesCorrectionsAndMetadata() = runBlocking {
    val (repo, _, _) = createTestRepository()

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "alpha", timestampMs = 1_000L)
    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "beta", accepted = true, timestampMs = 2_000L)
    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "beta", accepted = true, timestampMs = 3_000L)
    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "gamma", timestampMs = 5_000L)

    repo.upsertLearnedPhrase(LanguageManager.ID_ENGLISH, "good morning", timestampMs = 4_000L)
    repo.upsertPersonalCorrection(LanguageManager.ID_ENGLISH, "teh", "the", timestampMs = 4_500L)
    repo.upsertMetadata(LanguageManager.ID_ENGLISH, learningEnabled = false, lastMaintenanceAt = 6_000L)

    val allWords = repo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
    assertEquals(listOf("alpha", "beta", "gamma"), allWords.map { it.normalizedWord })

    val frequent = repo.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH)
    assertEquals("beta", frequent.first().normalizedWord)
    assertEquals(2, frequent.first().useCount)
    assertEquals(2, frequent.first().acceptedCount)

    val recent = repo.getRecentlyUsedWords(LanguageManager.ID_ENGLISH)
    assertEquals("gamma", recent.first().normalizedWord)

    val phrases = repo.getLearnedPhrases(LanguageManager.ID_ENGLISH)
    assertEquals(1, phrases.size)
    assertEquals("good morning", phrases.first().normalizedPhrase)

    val corrections = repo.getPersonalCorrections(LanguageManager.ID_ENGLISH)
    assertEquals(1, corrections.size)
    assertEquals("teh", corrections.first().originalToken)
    assertEquals("the", corrections.first().correctedToken)

    val meta = repo.getMetadata(LanguageManager.ID_ENGLISH)
    assertNotNull(meta)
    assertEquals(EncryptedLearningDatabase.CURRENT_SCHEMA_VERSION, meta?.schemaVersion)
    assertEquals(false, meta?.learningEnabled)
    assertEquals(6_000L, meta?.lastMaintenanceAt)
    repo.close()
  }

  // =========================================================================
  // 8. Update and delete (individual entry, language clear, full wipe)
  // =========================================================================
  @Test
  fun test08_updateAndDeleteIndividualLanguageAndFullClear() = runBlocking {
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, km, _) = createTestRepository(dbFile = dbFile)

    val w1 = repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "keyboard", timestampMs = 1_000L)
    val w1Updated = repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "keyboard", accepted = true, timestampMs = 2_000L)
    assertEquals(w1.id, w1Updated.id)
    assertEquals(2, w1Updated.useCount)
    assertEquals(1, w1Updated.acceptedCount)
    assertEquals(1_000L, w1Updated.createdAt)
    assertEquals(2_000L, w1Updated.lastUsedAt)

    val phrase = repo.upsertLearnedPhrase(LanguageManager.ID_ENGLISH, "see you", timestampMs = 1_000L)
    val phraseUpdated = repo.upsertLearnedPhrase(LanguageManager.ID_ENGLISH, "see you", timestampMs = 3_000L)
    assertEquals(phrase.id, phraseUpdated.id)
    assertEquals(2, phraseUpdated.useCount)

    val corr = repo.upsertPersonalCorrection(LanguageManager.ID_ENGLISH, "helo", "hello", timestampMs = 1_000L)
    val corrRej = repo.upsertPersonalCorrection(LanguageManager.ID_ENGLISH, "helo", "hello", rejected = true, timestampMs = 2_000L)
    assertEquals(corr.id, corrRej.id)
    assertEquals(1, corrRej.correctionCount)
    assertEquals(1, corrRej.rejectionCount)

    assertTrue(repo.deleteWordById(w1.id))
    assertTrue(repo.deletePhraseById(phrase.id))
    assertTrue(repo.deleteCorrectionById(corr.id))
    assertTrue(repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    assertTrue(repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())
    assertTrue(repo.getPersonalCorrections(LanguageManager.ID_ENGLISH).isEmpty())

    // Full clear with vault wipe removes encrypted DB and wrapped key file
    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "temporary")
    repo.clearAllData(wipeVaultFiles = true)
    assertFalse(repo.isInitialized())
    assertFalse(dbFile.exists())
    assertFalse(km.resolveWrappedKeyFile(context).exists())
  }

  // =========================================================================
  // 9. Language isolation (English, Bengali Probhat, Banglish, Hindi Hinglish)
  // =========================================================================
  @Test
  fun test09_languageProfilesAreStrictlyIsolated() = runBlocking {
    val (repo, _, _) = createTestRepository()

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "morning")
    repo.upsertLearnedWord(LanguageManager.ID_BANGLA_PROBHAT, "বাংলাদেশ")
    repo.upsertLearnedWord(LanguageManager.ID_BANGLISH, "bhalo")
    repo.upsertLearnedWord(LanguageManager.ID_HINDI_HINGLISH, "नमस्ते")

    assertEquals(listOf("morning"), repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord })
    assertEquals(listOf("বাংলাদেশ"), repo.getWordsByLanguage(LanguageManager.ID_BANGLA_PROBHAT).map { it.normalizedWord })
    assertEquals(listOf("bhalo"), repo.getWordsByLanguage(LanguageManager.ID_BANGLISH).map { it.normalizedWord })
    assertEquals(listOf("नमस्ते"), repo.getWordsByLanguage(LanguageManager.ID_HINDI_HINGLISH).map { it.normalizedWord })

    // Clearing one language must leave all other languages intact
    repo.clearLanguageData(LanguageManager.ID_ENGLISH)
    assertTrue(repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    assertEquals(1, repo.getWordsByLanguage(LanguageManager.ID_BANGLA_PROBHAT).size)
    assertEquals(1, repo.getWordsByLanguage(LanguageManager.ID_BANGLISH).size)
    assertEquals(1, repo.getWordsByLanguage(LanguageManager.ID_HINDI_HINGLISH).size)
    repo.close()
  }

  // =========================================================================
  // 10. Atomic transaction rollback
  // =========================================================================
  @Test
  fun test10_atomicTransactionRollsBackAllChangesOnFailure() = runBlocking {
    val (repo, _, _) = createTestRepository()

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "committed")

    try {
      repo.runAtomicTransaction { dao ->
        dao.upsertWordAtomically(LanguageManager.ID_ENGLISH, "rolledback", 0, 1_000L)
        dao.upsertPhraseAtomically(LanguageManager.ID_ENGLISH, "never saved", 1_000L)
        throw IllegalStateException("Simulated mid-transaction failure")
      }
      fail("Expected simulated exception to abort transaction")
    } catch (_: IllegalStateException) {
      // Expected
    }

    val words = repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord }
    assertEquals(listOf("committed"), words)
    assertTrue("Rolled-back phrase must not be persisted", repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())
    repo.close()
  }

  // =========================================================================
  // 11. Database migration framework (explicit non-destructive migration path)
  // =========================================================================
  @Test
  fun test11_databaseMigrationFrameworkPreservesExistingDataNonDestructively() {
    val migration1To2 =
      object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL("ALTER TABLE learned_words ADD COLUMN weight_override INTEGER NOT NULL DEFAULT 0")
        }
      }
    val migration2To3 =
      object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
          db.execSQL("CREATE INDEX IF NOT EXISTS idx_learned_words_weight ON learned_words(weight_override)")
        }
      }

    assertTrue(LearningDatabaseMigrations.hasCompleteMigrationPath(arrayOf(migration1To2, migration2To3), 1, 3))
    assertFalse(LearningDatabaseMigrations.hasCompleteMigrationPath(arrayOf(migration2To3), 1, 3))

    // Execute real SQLite schema v1 -> v2 migration verifying existing row preservation
    val migDbFile = File(tempTestRoot, "migration_check.db")
    val helperV1 =
      FrameworkSQLiteOpenHelperFactory().create(
        SupportSQLiteOpenHelper.Configuration.builder(context)
          .name(migDbFile.absolutePath)
          .callback(
            object : SupportSQLiteOpenHelper.Callback(1) {
              override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                  """
                  CREATE TABLE learned_words (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    language_id TEXT NOT NULL,
                    normalized_word TEXT NOT NULL,
                    use_count INTEGER NOT NULL,
                    accepted_count INTEGER NOT NULL,
                    last_used_at INTEGER NOT NULL,
                    created_at INTEGER NOT NULL
                  )
                  """.trimIndent(),
                )
              }

              override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            },
          )
          .build(),
      )
    helperV1.writableDatabase.execSQL(
      "INSERT INTO learned_words (language_id, normalized_word, use_count, accepted_count, last_used_at, created_at) VALUES ('en_US', 'preserved', 5, 2, 9999, 1000)",
    )
    helperV1.close()

    val helperV2 =
      FrameworkSQLiteOpenHelperFactory().create(
        SupportSQLiteOpenHelper.Configuration.builder(context)
          .name(migDbFile.absolutePath)
          .callback(
            object : SupportSQLiteOpenHelper.Callback(2) {
              override fun onCreate(db: SupportSQLiteDatabase) {}
              override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                if (oldVersion == 1 && newVersion == 2) {
                  migration1To2.migrate(db)
                }
              }
            },
          )
          .build(),
      )
    helperV2.writableDatabase.query("SELECT normalized_word, use_count, weight_override FROM learned_words").use { c ->
      assertTrue(c.moveToFirst())
      assertEquals("preserved", c.getString(0))
      assertEquals(5, c.getInt(1))
      assertEquals(0, c.getInt(2))
    }
    helperV2.close()
  }

  // =========================================================================
  // 12. Corruption handling (detect corruption, fail closed, never destroy data)
  // =========================================================================
  @Test
  fun test12_corruptedDatabaseIsDetectedAndPreservedWithoutDestruction() = runBlocking {
    val wrapper = JvmAesGcmKeyWrapper()
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val (repo, _, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)

    repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "valuable")
    repo.close()

    // Corrupt multiple bytes inside the encrypted database file
    val corruptedBytes = dbFile.readBytes()
    for (i in 16 until minOf(48, corruptedBytes.size)) {
      corruptedBytes[i] = (corruptedBytes[i].toInt() xor 0xAA).toByte()
    }
    dbFile.writeBytes(corruptedBytes)

    val (reopenedRepo, _, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)
    try {
      reopenedRepo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
      fail("Corrupted encrypted database must fail closed")
    } catch (e: LearningStorageException) {
      assertTrue(
        "Expected DatabaseCorrupted or KeyInvalidatedOrCorrupted, got $e",
        e is LearningStorageException.DatabaseCorrupted || e is LearningStorageException.KeyInvalidatedOrCorrupted,
      )
    }

    assertTrue("Corrupted database file must NOT be deleted automatically", dbFile.exists())
    assertTrue("Corrupted file bytes must NOT be silently overwritten", dbFile.readBytes().contentEquals(corruptedBytes))
  }

  // =========================================================================
  // 13. No plaintext database fallback when SQLCipher is unavailable
  // =========================================================================
  @Test
  fun test13_noPlaintextFallbackWhenSqlCipherNativeLibraryIsUnavailable() = runBlocking(Dispatchers.IO) {
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val wrapper = JvmAesGcmKeyWrapper()
    val km = LearningKeyManager(keyWrapper = wrapper)

    // Production DefaultSqlCipherFactoryProvider attempts System.loadLibrary("sqlcipher"), which
    // is unavailable on Linux JVM -> MUST fail closed with EncryptionLibraryUnavailable, NEVER plaintext!
    try {
      EncryptedLearningDatabase.openEncrypted(
        context = context,
        keyManager = km,
        factoryProvider = DefaultSqlCipherFactoryProvider,
        databaseFileOverride = dbFile,
      )
      fail("Expected EncryptionLibraryUnavailable without silent plaintext SQLite fallback")
    } catch (_: LearningStorageException.EncryptionLibraryUnavailable) {
      // Expected fail-closed behavior
    }

    assertFalse("Must NEVER create a plaintext fallback database file", dbFile.exists())
  }

  // =========================================================================
  // 14. Backup & Device Transfer exclusion (noBackupFilesDir + XML rules)
  // =========================================================================
  @Test
  fun test14_backupAndDeviceTransferExclusionsCoverVaultAndAllArtifacts() {
    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val keyFile = LearningKeyManager().resolveWrappedKeyFile(context)

    assertTrue(dbFile.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))
    assertTrue(keyFile.absolutePath.startsWith(context.noBackupFilesDir.absolutePath))

    val backupXml = File("src/main/res/xml/backup_rules.xml").readText()
    val extractionXml = File("src/main/res/xml/data_extraction_rules.xml").readText()

    val requiredPaths =
      PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_DATABASE_PATHS +
        listOf(
          PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_PREFS_PATH,
          PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_STATE_DIR,
          PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_EXPORTS_DIR,
          "no_backup/personal_learning",
        )

    for (path in requiredPaths) {
      assertTrue("backup_rules.xml must exclude '$path'", backupXml.contains("path=\"$path\""))
    }
    val cloudSection = extractionXml.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
    val transferSection = extractionXml.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
    for (path in requiredPaths) {
      assertTrue("<cloud-backup> must exclude '$path'", cloudSection.contains("path=\"$path\""))
      assertTrue("<device-transfer> must exclude '$path'", transferSection.contains("path=\"$path\""))
    }
  }

  // =========================================================================
  // 15. Repository concurrency (parallel writers & single DB initialization)
  // =========================================================================
  @Test
  fun test15_repositoryConcurrencySerializesInitAndPreservesExactCounts() = runBlocking {
    val (repo, _, factoryProvider) = createTestRepository()

    val jobs =
      (1..24).map { idx ->
        async(Dispatchers.IO) {
          repo.upsertLearnedWord(
            languageId = LanguageManager.ID_ENGLISH,
            rawWord = "concurrentword",
            accepted = (idx % 2 == 0),
            timestampMs = 10_000L + idx,
          )
          repo.upsertLearnedWord(
            languageId = LanguageManager.ID_BANGLISH,
            rawWord = "shobai",
            timestampMs = 20_000L + idx,
          )
          repo.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 10)
        }
      }
    jobs.awaitAll()

    assertEquals("Encrypted DB must only be initialized once under concurrency", 1, factoryProvider.factoryCreationCount.get())
    val enWords = repo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
    assertEquals(1, enWords.size)
    assertEquals(24, enWords.first().useCount)
    assertEquals(12, enWords.first().acceptedCount)

    val bnWords = repo.getWordsByLanguage(LanguageManager.ID_BANGLISH)
    assertEquals(1, bnWords.size)
    assertEquals(24, bnWords.first().useCount)
    repo.close()
  }

  // =========================================================================
  // 16. Main Thread safety & Phase 1 Privacy Guard integration
  // =========================================================================
  @Test
  fun test16_mainThreadDirectOpenIsForbiddenAndRepositoryDispatchesOffMainThreadWithPrivacyChecks() = runBlocking {
    assertEquals("Robolectric test thread must be Main Looper", Looper.getMainLooper(), Looper.myLooper())

    val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
    val wrapper = JvmAesGcmKeyWrapper()
    val km = LearningKeyManager(keyWrapper = wrapper)

    // Synchronous openEncrypted on Main Thread MUST be rejected
    try {
      EncryptedLearningDatabase.openEncrypted(
        context = context,
        keyManager = km,
        factoryProvider = TestAesGcmDatabaseFactoryProvider(tempTestRoot),
        databaseFileOverride = dbFile,
      )
      fail("openEncrypted on Main Thread must throw MainThreadAccessForbidden")
    } catch (_: LearningStorageException.MainThreadAccessForbidden) {
      // Expected
    }

    // Repository suspend calls invoked from Main Thread safely dispatch onto Dispatchers.IO
    val (repo, _, _) = createTestRepository(wrapper = wrapper, dbFile = dbFile)
    val saved = repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "responsive")
    assertEquals("responsive", saved.normalizedWord)

    // Verify Phase 1 privacy checks are enforced before any write
    try {
      repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "482910")
      fail("OTP token must be rejected by repository privacy check")
    } catch (e: LearningStorageException.PrivacyRejected) {
      assertEquals(TokenRejectionReason.OTP_OR_NUMERIC_CODE, e.tokenReason)
    }

    try {
      repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "user@example.com")
      fail("Email token must be rejected by repository privacy check")
    } catch (e: LearningStorageException.PrivacyRejected) {
      assertEquals(TokenRejectionReason.EMAIL_ADDRESS, e.tokenReason)
    }

    try {
      repo.upsertLearnedPhrase(LanguageManager.ID_ENGLISH, "This is a full raw voice transcript sentence.")
      fail("Raw sentence/transcript must be rejected")
    } catch (e: LearningStorageException.PrivacyRejected) {
      assertEquals(TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT, e.tokenReason)
    }

    val passwordField =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
      }
    try {
      repo.upsertLearnedWord(LanguageManager.ID_ENGLISH, "hello", editorInfo = passwordField)
      fail("Password field must be rejected by repository privacy check")
    } catch (e: LearningStorageException.PrivacyRejected) {
      assertEquals(FieldRejectionReason.PASSWORD_FIELD, e.fieldReason)
    }

    // Confirm only the single safe word was persisted
    assertEquals(listOf("responsive"), repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord })
    repo.close()
  }

  private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || needle.size > haystack.size) return false
    outer@ for (i in 0..(haystack.size - needle.size)) {
      for (j in needle.indices) {
        if (haystack[i + j] != needle[j]) continue@outer
      }
      return true
    }
    return false
  }
}
