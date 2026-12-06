package com.example.learning.engine

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.learning.backup.BackupImportMode
import com.example.learning.backup.BackupOperationStatus
import com.example.learning.backup.PersonalLearningBackupCrypto
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.EncryptedLearningDatabase
import com.example.learning.storage.EncryptedOpenHelperFactoryProvider
import com.example.learning.storage.KeyWrappingCipher
import com.example.learning.storage.LearningCandidateTypes
import com.example.learning.storage.LearningDatabaseMigrations
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import com.example.learning.storage.WrappedKeyBlob
import com.example.suggestion.SmartSuggestionEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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
 * Comprehensive JVM / Robolectric verification suite for the ComposeSwift Keyboard v2.0.5
 * Learning Over-Collection Bug Fix (Two-Stage Personal Learning Architecture: Observed Words != Learned Words).
 *
 * Covers all 20 required verification scenarios across Stage A temporary candidate staging,
 * Stage B multi-session qualification promotion, duplicate-callback deduplication, meaningful
 * phrase filtering, deletion/cancellation exclusion, sensitive-field/token blocking, 4-language
 * isolation, Unicode normalization & short valid words, candidate expiration & storage caps,
 * Dashboard isolation, non-destructive v1 -> v2 Room migration, approved corrections,
 * SmartSuggestionEngine integration, Phase 7 backup exclusion of candidates, persistence across
 * encrypted DB restart, and atomic transaction rollback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningOverCollectionFixTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var testIoDispatcher: ExecutorCoroutineDispatcher

  private val baseTimeMs = 1_770_000_000_000L
  private val thirtyOneMinutesMs = 31L * 60L * 1000L
  private val oneDayMs = 24L * 60L * 60L * 1000L

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    testIoDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    PersonalLearningConsentStore.resetSingletonForTests()
    context
      .getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    tempTestRoot = File(context.noBackupFilesDir, "overcollection_fix_test_${UUID.randomUUID()}")
    tempTestRoot.mkdirs()
    cleanVaultDirectory()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    PersonalLearningConsentStore.resetSingletonForTests()
    context
      .getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    cleanVaultDirectory()
    tempTestRoot.deleteRecursively()
    testIoDispatcher.close()
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  private fun normalEditorInfo(
    inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
    imeOptions: Int = EditorInfo.IME_ACTION_NONE,
    hint: CharSequence? = "Message",
  ): EditorInfo =
    EditorInfo().apply {
      this.inputType = inputType
      this.imeOptions = imeOptions
      this.hintText = hint
      this.packageName = "com.example.chat"
    }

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
      private val MAGIC = byteArrayOf('T'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte())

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
        DataInputStream(ByteArrayInputStream(ciphertextFile)).use { inp ->
          val magic = ByteArray(4)
          inp.readFully(magic)
          if (!magic.contentEquals(MAGIC)) {
            throw LearningStorageException.DatabaseCorrupted("Invalid encrypted file header")
          }
          val ivLen = inp.readInt()
          val iv = ByteArray(ivLen)
          inp.readFully(iv)
          val ctLen = inp.readInt()
          val ct = ByteArray(ctLen)
          inp.readFully(ct)
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
          return cipher.doFinal(ct)
        }
      }
    }
  }

  private data class TestHarness(
    val engine: OfflineLearningEngine,
    val repo: PersonalLearningRepository,
    val consentStore: PersonalLearningConsentStore,
    val clockMs: AtomicLong,
    val wrapper: TestAesGcmKeyWrapper,
    val dbFile: File,
  )

  private fun createHarness(
    wrapper: TestAesGcmKeyWrapper = TestAesGcmKeyWrapper(),
    dbFile: File = File(tempTestRoot, "learning_${UUID.randomUUID()}.db"),
    enableConsent: Boolean = true,
    qualificationPolicy: LearningQualificationPolicy = LearningQualificationPolicy.DEFAULT,
    pruneEveryNWrites: Int = OfflineLearningEngine.DEFAULT_PRUNE_CHECK_INTERVAL,
  ): TestHarness {
    val clockMs = AtomicLong(baseTimeMs)
    val keyManager = LearningKeyManager(keyWrapper = wrapper)
    val factoryProvider = TestEncryptedDbFactoryProvider(File(tempTestRoot, "work"))
    val repo =
      PersonalLearningRepository(
        context = context,
        ioDispatcher = testIoDispatcher,
        keyManager = keyManager,
        factoryProvider = factoryProvider,
        databaseFileOverride = dbFile,
      )
    val consentStore = PersonalLearningConsentStore(context)
    if (enableConsent) {
      consentStore.setLearningEnabled(true, timestampMs = baseTimeMs)
    }
    val engine =
      OfflineLearningEngine(
        context = context,
        repository = repo,
        consentStore = consentStore,
        ioDispatcher = testIoDispatcher,
        clock = { clockMs.get() },
        pruneEveryNWrites = pruneEveryNWrites,
        qualificationPolicy = qualificationPolicy,
      )
    return TestHarness(engine, repo, consentStore, clockMs, wrapper, dbFile)
  }

  // =========================================================================
  // 1. Word typed once -> enters Stage A candidate only, NOT learned_words
  // =========================================================================
  @Test
  fun test01_wordTypedOnceEntersCandidateOnlyNotLearnedVocabulary() = runBlocking {
    val h = createHarness()
    val outcome = h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "ephemeral", normalEditorInfo(), timestampMs = baseTimeMs)

    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, outcome.status)
    assertFalse("Single typed word must NOT be permanently learned", outcome.wasLearned)
    assertTrue("Single typed word must be recorded in Stage A candidate staging", outcome.wasObservedCandidate)

    assertTrue("learned_words must remain empty", h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    val candidates = h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH)
    assertEquals(1, candidates.size)
    assertEquals("ephemeral", candidates[0].normalizedText)
    assertEquals(LearningCandidateTypes.WORD, candidates[0].candidateType)
    assertEquals(1, candidates[0].usageCount)
    assertEquals(1, candidates[0].sessionCount)
    h.engine.close()
  }

  // =========================================================================
  // 2. Word typed twice in same session -> NOT learned
  // =========================================================================
  @Test
  fun test02_wordTypedTwiceInSameSessionNotLearned() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    val r1 = h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quarterly", editor, timestampMs = baseTimeMs)
    val r2 = h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quarterly", editor, timestampMs = baseTimeMs + 5_000L)

    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, r1.status)
    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, r2.status)
    assertTrue(h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())

    val candidates = h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH)
    assertEquals(1, candidates.size)
    assertEquals(2, candidates[0].usageCount)
    assertEquals(1, candidates[0].sessionCount)
    h.engine.close()
  }

  // =========================================================================
  // 3. Word used >= 3 times across >= 2 sessions -> promoted to learned_words
  // =========================================================================
  @Test
  fun test03_wordUsedThreeTimesAcrossTwoSessionsPromotedToLearnedVocabulary() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    // Session 1: 2 uses
    assertEquals(
      LearningOperationStatus.OBSERVED_CANDIDATE,
      h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "architecture", editor, timestampMs = baseTimeMs).status,
    )
    assertEquals(
      LearningOperationStatus.OBSERVED_CANDIDATE,
      h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "architecture", editor, timestampMs = baseTimeMs + 10_000L).status,
    )
    assertTrue(h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())

    // Session 2 (after 31-minute inactivity boundary): 3rd use promotes atomically!
    val session2Time = baseTimeMs + thirtyOneMinutesMs
    val r3 = h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "architecture", editor, timestampMs = session2Time)
    assertEquals(LearningOperationStatus.LEARNED, r3.status)
    assertTrue(r3.wasLearned)

    val learned = h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH)
    assertEquals(1, learned.size)
    assertEquals("architecture", learned[0].normalizedWord)
    assertEquals(3, learned[0].useCount)
    assertEquals(baseTimeMs, learned[0].createdAt)
    assertEquals(session2Time, learned[0].lastUsedAt)
    assertEquals("Promoted candidate must be cleaned from learning_candidates", 0, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))

    // Subsequent use updates permanent learned_words directly
    val r4 = h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "architecture", editor, timestampMs = session2Time + 5_000L)
    assertEquals(LearningOperationStatus.LEARNED, r4.status)
    assertEquals(4, h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).single().useCount)
    h.engine.close()
  }

  // =========================================================================
  // 4. Word repeated 5 times in one message / session -> NOT promoted
  // =========================================================================
  @Test
  fun test04_wordRepeatedFiveTimesInSingleMessageNotPromoted() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    for (i in 0 until 5) {
      val outcome =
        h.engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "urgent",
          editor,
          timestampMs = baseTimeMs + i * 2_000L,
        )
      assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, outcome.status)
    }

    assertTrue(
      "Repeated word in a single typing session must NEVER be promoted to learned_words",
      h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty(),
    )
    val candidate = h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).single()
    assertEquals(5, candidate.usageCount)
    assertEquals(1, candidate.sessionCount)
    h.engine.close()
  }

  // =========================================================================
  // 5. Duplicate typing callbacks deduplicated without inflating frequency
  // =========================================================================
  @Test
  fun test05_duplicateTypingCallbacksDeduplicatedWithoutInflatingFrequency() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    // Engine-level duplicate commitEventId protection
    val first =
      h.engine.recordCommittedWord(
        LanguageManager.ID_ENGLISH,
        "telemetry",
        editor,
        timestampMs = baseTimeMs,
        commitEventId = "evt-42",
      )
    val dup =
      h.engine.recordCommittedWord(
        LanguageManager.ID_ENGLISH,
        "telemetry",
        editor,
        timestampMs = baseTimeMs + 10L,
        commitEventId = "evt-42",
      )
    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, first.status)
    assertEquals(LearningOperationStatus.SKIPPED_DUPLICATE_EVENT, dup.status)
    assertEquals(1, h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).single().usageCount)

    // Bridge-level rapid duplicate IME callback protection (within 80ms debounce window)
    val bridgeClock = AtomicLong(baseTimeMs + 10_000L)
    val bridge =
      LiveLearningSessionBridge(
        context = context,
        consentStore = h.consentStore,
        clock = { bridgeClock.get() },
      ).apply { engineOverride = h.engine }
    val scope = CoroutineScope(SupervisorJob() + testIoDispatcher)
    try {
      bridge.recordCommittedToken("bridgeword", LanguageManager.ID_ENGLISH, false, editor, scope, testIoDispatcher)
      bridgeClock.addAndGet(20L) // duplicate IME callback 20ms later for exact same token
      bridge.recordCommittedToken("bridgeword", LanguageManager.ID_ENGLISH, false, editor, scope, testIoDispatcher)
      bridge.awaitPendingLearningForTests()

      val cand = h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).first { it.normalizedText == "bridgeword" }
      assertEquals("Duplicate callback within debounce window must not inflate usage_count", 1, cand.usageCount)
    } finally {
      scope.cancel()
    }
    h.engine.close()
  }

  // =========================================================================
  // 6. Meaningful repeated 2-word & 3-word phrases across sessions -> promoted
  // =========================================================================
  @Test
  fun test06_meaningfulRepeatedPhrasesAcrossSessionsPromotedToLearnedPhrases() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val seq = listOf("see", "you", "tomorrow")

    // Session 1: 2 occurrences -> candidates only
    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, seq, editor, timestampMs = baseTimeMs).status)
    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, seq, editor, timestampMs = baseTimeMs + 5_000L).status)
    assertTrue(h.repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())

    // Session 2 (after 31 min): 3rd occurrence promotes both bigram and trigram
    val session2Time = baseTimeMs + thirtyOneMinutesMs
    val r3 = h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, seq, editor, timestampMs = session2Time)
    assertEquals(LearningOperationStatus.LEARNED, r3.status)
    assertEquals(2, r3.learnedItemCount)

    val learnedPhrases = h.repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).map { it.normalizedPhrase }.toSet()
    assertEquals(setOf("you tomorrow", "see you tomorrow"), learnedPhrases)
    assertEquals(0, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))
    h.engine.close()
  }

  // =========================================================================
  // 7. One-time phrases & degenerate repeated-word phrases NOT saved permanently
  // =========================================================================
  @Test
  fun test07_oneTimeAndDegeneratePhrasesNeverSavedPermanently() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    // One-time normal phrase -> candidate only, NOT in learned_phrases
    h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("meeting", "at", "noon"), editor, timestampMs = baseTimeMs)
    assertTrue(h.repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())

    // Repeated phrase in single session -> still NOT in learned_phrases
    for (i in 0 until 4) {
      h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("status", "update"), editor, timestampMs = baseTimeMs + i * 3_000L)
    }
    assertTrue(h.repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())

    // Degenerate repeated-word phrase ("hello hello") -> rejected completely even across sessions
    val r1 = h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("hello", "hello"), editor, timestampMs = baseTimeMs)
    val r2 = h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("hello", "hello"), editor, timestampMs = baseTimeMs + thirtyOneMinutesMs)
    val r3 = h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("hello", "hello"), editor, timestampMs = baseTimeMs + 2 * thirtyOneMinutesMs)
    assertEquals(LearningOperationStatus.SKIPPED_INVALID_INPUT, r1.status)
    assertEquals(LearningOperationStatus.SKIPPED_INVALID_INPUT, r2.status)
    assertEquals(LearningOperationStatus.SKIPPED_INVALID_INPUT, r3.status)
    assertFalse(h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).any { it.normalizedText == "hello hello" })
    assertTrue(h.repo.getLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())
    h.engine.close()
  }

  // =========================================================================
  // 8. Deleted / backspaced / cancelled composing text NOT learned
  // =========================================================================
  @Test
  fun test08_deletedBackspacedAndCancelledComposingTextNotLearned() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val scope = CoroutineScope(SupervisorJob() + testIoDispatcher)
    val bridge =
      LiveLearningSessionBridge(context = context, consentStore = h.consentStore).apply {
        engineOverride = h.engine
      }
    try {
      // User starts typing "mistak" then backspaces all characters and switches field
      for (ch in "mistak") {
        bridge.onDirectCharCommitted(ch.toString(), LanguageManager.ID_ENGLISH, false, editor, scope, testIoDispatcher)
      }
      assertEquals("mistak", bridge.peekActiveWordBuffer())
      repeat(6) {
        bridge.onBackspace(LanguageManager.ID_ENGLISH, isSensitiveField = false, deletedSelection = false)
      }
      assertEquals("", bridge.peekActiveWordBuffer())

      // User starts typing "draft" then cancels / switches fields without committing
      for (ch in "draft") {
        bridge.onDirectCharCommitted(ch.toString(), LanguageManager.ID_ENGLISH, false, editor, scope, testIoDispatcher)
      }
      bridge.resetSessionBuffers()
      bridge.awaitPendingLearningForTests()

      assertFalse("Uncommitted / deleted composing text must never even initialize DB", h.repo.isInitialized())
    } finally {
      scope.cancel()
    }
    h.engine.close()
  }

  // =========================================================================
  // 9. Sensitive inputs NEVER stored in candidates or learned tables
  // =========================================================================
  @Test
  fun test09_sensitiveInputsNeverStoredInCandidatesOrLearnedTables() = runBlocking {
    val h = createHarness()
    val normalEditor = normalEditorInfo()
    val passwordEditor = normalEditorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    val incognitoEditor = normalEditorInfo(imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)

    // Repeat sensitive inputs across multiple sessions to prove they NEVER enter candidates OR learned tables
    val timestamps = listOf(baseTimeMs, baseTimeMs + 5_000L, baseTimeMs + thirtyOneMinutesMs)
    val sensitiveTokens = listOf("482910", "user@example.com", "https://bank.example.com", "+8801712345678", "4111111111111111", "sk_live_AbCdEf1234567890")
    for (ts in timestamps) {
      assertEquals(LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED, h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "secretword", passwordEditor, timestampMs = ts).status)
      assertEquals(LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED, h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "privateword", incognitoEditor, timestampMs = ts).status)
      for (tok in sensitiveTokens) {
        assertEquals(LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED, h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, tok, normalEditor, timestampMs = ts).status)
      }
    }

    assertFalse("Blocked sensitive inputs must NEVER open or write to SQLCipher database", h.repo.isInitialized())
    h.engine.close()
  }

  // =========================================================================
  // 10. All 4 languages strictly isolated across candidates & learned tables
  // =========================================================================
  @Test
  fun test10_allFourLanguagesStrictlyIsolatedAcrossCandidatesAndLearnedTables() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Promote "dhaka" ONLY in Banglish; observe only once in English
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "dhaka", editor, timestampMs = baseTimeMs)
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "dhaka", editor, timestampMs = baseTimeMs + 2_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "dhaka", editor, timestampMs = s2)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "dhaka", editor, timestampMs = s2 + 5_000L)

    // Promote Bengali Probhat word & Hindi Hinglish word independently
    for ((ts, lang, word) in listOf(
      Triple(baseTimeMs, LanguageManager.ID_BANGLA_PROBHAT, "বাংলাদেশ"),
      Triple(baseTimeMs + 1_000L, LanguageManager.ID_BANGLA_PROBHAT, "বাংলাদেশ"),
      Triple(s2, LanguageManager.ID_BANGLA_PROBHAT, "বাংলাদেশ"),
      Triple(baseTimeMs, LanguageManager.ID_HINDI_HINGLISH, "namaste"),
      Triple(baseTimeMs + 1_000L, LanguageManager.ID_HINDI_HINGLISH, "namaste"),
      Triple(s2, LanguageManager.ID_HINDI_HINGLISH, "namaste"),
    )) {
      h.engine.recordCommittedWord(lang, word, editor, timestampMs = ts)
    }

    assertEquals(listOf("dhaka"), h.repo.getWordsByLanguage(LanguageManager.ID_BANGLISH).map { it.normalizedWord })
    assertTrue("English must remain isolated and NOT promote 'dhaka' from Banglish uses", h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    assertEquals(1, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))
    assertEquals(listOf("বাংলাদেশ"), h.repo.getWordsByLanguage(LanguageManager.ID_BANGLA_PROBHAT).map { it.normalizedWord })
    assertEquals(listOf("namaste"), h.repo.getWordsByLanguage(LanguageManager.ID_HINDI_HINGLISH).map { it.normalizedWord })
    h.engine.close()
  }

  // =========================================================================
  // 11. Language normalization & valid short Bengali/English words preserved
  // =========================================================================
  @Test
  fun test11_languageNormalizationAndShortValidEnglishBengaliWordsPreserved() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Case-folding + Unicode normalization for English short valid word ("To" / "to" / "TO")
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "To", editor, timestampMs = baseTimeMs)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "TO", editor, timestampMs = baseTimeMs + 2_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "to", editor, timestampMs = s2)
    assertEquals(listOf("to"), h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord })

    // Short valid Bengali words ("মা", "না", "কি") + decomposed vs precomposed Bengali য় (\u09AF\u09BC -> \u09DF)
    for (shortBn in listOf("মা", "না", "কি")) {
      h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, shortBn, editor, timestampMs = baseTimeMs)
      h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, shortBn, editor, timestampMs = baseTimeMs + 2_000L)
      h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, shortBn, editor, timestampMs = s2)
    }
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "স\u09AE\u09AF\u09BC", editor, timestampMs = baseTimeMs) // decomposed সময়
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "সময়", editor, timestampMs = baseTimeMs + 2_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "সম\u09DF", editor, timestampMs = s2)

    val learnedBn = h.repo.getWordsByLanguage(LanguageManager.ID_BANGLA_PROBHAT).map { it.normalizedWord }.toSet()
    assertTrue(learnedBn.containsAll(setOf("মা", "না", "কি", "সম\u09DF")))
    h.engine.close()
  }

  // =========================================================================
  // 12. Stale unqualified candidates expire without touching qualified words
  // =========================================================================
  @Test
  fun test12_staleUnqualifiedCandidatesExpireWithoutDeletingQualifiedWords() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Promote a qualified word at baseTimeMs..s2
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "permanent", editor, timestampMs = baseTimeMs)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "permanent", editor, timestampMs = baseTimeMs + 1_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "permanent", editor, timestampMs = s2)

    // Stage one stale candidate (at baseTimeMs) and one fresh candidate (at day 35)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "oldcandidate", editor, timestampMs = baseTimeMs)
    val day35 = baseTimeMs + 35L * oneDayMs
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "freshcandidate", editor, timestampMs = day35)

    assertEquals(2, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))

    // Expire stale candidates (> 30 days old) at day 36
    val removed = h.engine.expireStaleCandidates(LanguageManager.ID_ENGLISH, nowMs = day35 + oneDayMs)
    assertEquals(1, removed)

    val remainingCandidates = h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).map { it.normalizedText }
    assertEquals(listOf("freshcandidate"), remainingCandidates)
    assertEquals(
      "Qualified learned_words must NEVER be removed by candidate expiration",
      listOf("permanent"),
      h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord },
    )
    h.engine.close()
  }

  // =========================================================================
  // 13. Candidate storage limits strictly enforced per language
  // =========================================================================
  @Test
  fun test13_candidateStorageLimitsEnforcedPerLanguage() = runBlocking {
    val smallCapPolicy = LearningQualificationPolicy(maxCandidatesPerLanguage = 5)
    val h = createHarness(qualificationPolicy = smallCapPolicy, pruneEveryNWrites = 10)
    val editor = normalEditorInfo()

    val sampleWords =
      listOf(
        "candalpha", "candbeta", "candgamma", "canddelta", "candepsilon", "candzeta",
        "candeta", "candtheta", "candiota", "candkappa", "candlambda", "candmu",
      )
    for ((idx, w) in sampleWords.withIndex()) {
      h.engine.recordCommittedWord(
        LanguageManager.ID_ENGLISH,
        w,
        editor,
        timestampMs = baseTimeMs + (idx + 1) * 1_000L,
      )
    }
    h.engine.expireStaleCandidates(LanguageManager.ID_ENGLISH, nowMs = baseTimeMs + 20_000L)

    assertEquals(5, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))
    assertTrue("None of the single-use words should leak into learned_words", h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    h.engine.close()
  }

  // =========================================================================
  // 14. Dashboard displays ONLY qualified records, never temporary candidates
  // =========================================================================
  @Test
  fun test14_dashboardDisplaysOnlyQualifiedRecordsNeverTemporaryCandidates() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Stage 10 unqualified candidate words + 1 unqualified phrase
    val tempWords =
      listOf(
        "unqualone", "unqualtwo", "unqualthree", "unqualfour", "unqualfive",
        "unqualsix", "unqualseven", "unqualeight", "unqualnine", "unqualten",
      )
    for ((idx, w) in tempWords.withIndex()) {
      h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, w, editor, timestampMs = baseTimeMs + (idx + 1) * 1_000L)
    }
    h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("random", "phrase"), editor, timestampMs = baseTimeMs + 15_000L)

    // Promote 1 genuine learned word
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "genuineword", editor, timestampMs = baseTimeMs)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "genuineword", editor, timestampMs = baseTimeMs + 2_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "genuineword", editor, timestampMs = s2)

    val overview = h.engine.getOverviewStats()
    assertEquals(1, overview.totalWords)
    assertEquals(0, overview.totalPhrases)

    val dashboardWords = h.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH)
    assertEquals(listOf("genuineword"), dashboardWords.map { it.normalizedWord })
    assertTrue(h.engine.getManagedLearnedPhrases(LanguageManager.ID_ENGLISH).isEmpty())
    assertTrue(h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH) >= 11)
    h.engine.close()
  }

  // =========================================================================
  // 15. Existing v1 learned vocabulary preserved intact across v1 -> v2 migration
  // =========================================================================
  @Test
  fun test15_existingV1LearnedVocabularyPreservedIntactAcrossV1ToV2Migration() = runBlocking {
    // 1. Verify migration path integrity in LearningDatabaseMigrations
    assertEquals(2, EncryptedLearningDatabase.CURRENT_SCHEMA_VERSION)
    assertTrue(
      LearningDatabaseMigrations.hasCompleteMigrationPath(
        LearningDatabaseMigrations.ALL_MIGRATIONS,
        fromVersion = 1,
        toVersion = 2,
      ),
    )

    // 2. Build a real schema v1 SQLite database containing pre-existing user vocabulary, phrases, corrections, metadata
    val rawV1File = File(tempTestRoot, "preexisting_v1.sqlite")
    val helperV1 =
      FrameworkSQLiteOpenHelperFactory().create(
        SupportSQLiteOpenHelper.Configuration.builder(context)
          .name(rawV1File.absolutePath)
          .callback(
            object : SupportSQLiteOpenHelper.Callback(1) {
              override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                  """
                  CREATE TABLE `learned_words` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `language_id` TEXT NOT NULL,
                    `normalized_word` TEXT NOT NULL,
                    `use_count` INTEGER NOT NULL,
                    `accepted_count` INTEGER NOT NULL,
                    `last_used_at` INTEGER NOT NULL,
                    `created_at` INTEGER NOT NULL
                  )
                  """.trimIndent(),
                )
                db.execSQL("CREATE UNIQUE INDEX `idx_learned_words_lang_word_unique` ON `learned_words` (`language_id`, `normalized_word`)")
                db.execSQL("CREATE INDEX `idx_learned_words_lang_freq` ON `learned_words` (`language_id`, `use_count`, `last_used_at`)")
                db.execSQL("CREATE INDEX `idx_learned_words_lang_recent` ON `learned_words` (`language_id`, `last_used_at`)")
                db.execSQL(
                  """
                  CREATE TABLE `learned_phrases` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `language_id` TEXT NOT NULL,
                    `normalized_phrase` TEXT NOT NULL,
                    `use_count` INTEGER NOT NULL,
                    `last_used_at` INTEGER NOT NULL
                  )
                  """.trimIndent(),
                )
                db.execSQL("CREATE UNIQUE INDEX `idx_learned_phrases_lang_phrase_unique` ON `learned_phrases` (`language_id`, `normalized_phrase`)")
                db.execSQL("CREATE INDEX `idx_learned_phrases_lang_freq` ON `learned_phrases` (`language_id`, `use_count`, `last_used_at`)")
                db.execSQL(
                  """
                  CREATE TABLE `personal_corrections` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `language_id` TEXT NOT NULL,
                    `original_token` TEXT NOT NULL,
                    `corrected_token` TEXT NOT NULL,
                    `correction_count` INTEGER NOT NULL,
                    `rejection_count` INTEGER NOT NULL,
                    `last_updated_at` INTEGER NOT NULL
                  )
                  """.trimIndent(),
                )
                db.execSQL("CREATE UNIQUE INDEX `idx_personal_corrections_lang_pair_unique` ON `personal_corrections` (`language_id`, `original_token`, `corrected_token`)")
                db.execSQL("CREATE INDEX `idx_personal_corrections_lang_lookup` ON `personal_corrections` (`language_id`, `original_token`, `correction_count`)")
                db.execSQL(
                  """
                  CREATE TABLE `learning_metadata` (
                    `language_id` TEXT NOT NULL PRIMARY KEY,
                    `schema_version` INTEGER NOT NULL,
                    `learning_enabled` INTEGER NOT NULL,
                    `last_maintenance_at` INTEGER NOT NULL
                  )
                  """.trimIndent(),
                )
              }

              override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            },
          )
          .build(),
      )
    helperV1.writableDatabase.apply {
      execSQL("INSERT INTO learned_words (language_id, normalized_word, use_count, accepted_count, last_used_at, created_at) VALUES ('en_US', 'legacyword', 7, 3, $baseTimeMs, ${baseTimeMs - 10_000L})")
      execSQL("INSERT INTO learned_phrases (language_id, normalized_phrase, use_count, last_used_at) VALUES ('en_US', 'legacy phrase', 4, $baseTimeMs)")
      execSQL("INSERT INTO personal_corrections (language_id, original_token, corrected_token, correction_count, rejection_count, last_updated_at) VALUES ('en_US', 'teh', 'the', 3, 0, $baseTimeMs)")
      execSQL("INSERT INTO learning_metadata (language_id, schema_version, learning_enabled, last_maintenance_at) VALUES ('en_US', 1, 1, $baseTimeMs)")
    }
    helperV1.close()

    // 3. Open the pre-existing v1 DB with Room EncryptedLearningDatabase (v2 + MIGRATION_1_2)
    val db =
      androidx.room.Room.databaseBuilder(
        context,
        EncryptedLearningDatabase::class.java,
        rawV1File.absolutePath,
      )
        .addMigrations(*LearningDatabaseMigrations.ALL_MIGRATIONS)
        .allowMainThreadQueries()
        .build()

    try {
      val dao = db.learningDao()
      val words = dao.getWordsByLanguage(LanguageManager.ID_ENGLISH, 50)
      assertEquals(1, words.size)
      assertEquals("legacyword", words[0].normalizedWord)
      assertEquals(7, words[0].useCount)

      val phrases = dao.getPhrasesByLanguage(LanguageManager.ID_ENGLISH, 50)
      assertEquals(listOf("legacy phrase"), phrases.map { it.normalizedPhrase })

      val corrections = dao.getCorrectionsByLanguage(LanguageManager.ID_ENGLISH, 50)
      assertEquals(1, corrections.size)
      assertEquals("the", corrections[0].correctedToken)

      // Verify new learning_candidates table works seamlessly after migration
      val obs =
        dao.observeWordCandidateAndMaybePromote(
          languageId = LanguageManager.ID_ENGLISH,
          normalizedWord = "newcandidate",
          acceptedDelta = 0,
          timestampMs = baseTimeMs + 5_000L,
          sessionId = 1L,
          explicitSessionBoundary = false,
          minUses = 3,
          minSessions = 2,
          sessionInactivityMs = thirtyOneMinutesMs,
        )
      assertEquals(com.example.learning.storage.CandidateTransitionStatus.OBSERVED_CANDIDATE, obs.status)
      assertEquals(1, dao.countCandidatesForLanguage(LanguageManager.ID_ENGLISH))
      assertEquals("Existing v1 learned_words must remain untouched", 1, dao.countWordsForLanguage(LanguageManager.ID_ENGLISH))
    } finally {
      db.close()
    }
  }

  // =========================================================================
  // 16. Approved corrections continue working; single unapproved does not pollute learned_words
  // =========================================================================
  @Test
  fun test16_approvedCorrectionsContinueWorkingAndUnapprovedNotPrematurelyLearned() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    // 1st correction -> not yet approved (< 2); should NOT prematurely pollute learned_words
    h.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "teh", "the", editor, timestampMs = baseTimeMs)
    assertTrue(h.engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "teh").isEmpty())
    assertTrue(
      "Single unapproved correction must stage corrected word as candidate instead of immediate learned_words",
      h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty(),
    )

    // 2nd correction -> meets MIN_APPROVED_CORRECTION_COUNT = 2, ratio = 1.0 -> approved!
    h.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "teh", "the", editor, timestampMs = baseTimeMs + 5_000L)
    val approved = h.engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "teh")
    assertEquals(1, approved.size)
    assertEquals("the", approved[0].correctedToken)
    assertEquals(listOf("the"), h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord })
    h.engine.close()
  }

  // =========================================================================
  // 17. SmartSuggestionEngine uses ONLY qualified records, never temporary candidates
  // =========================================================================
  @Test
  fun test17_smartSuggestionEngineUsesOnlyQualifiedRecordsNeverCandidates() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Stage an unqualified word & phrase in Stage A
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "zyxunqualified", editor, timestampMs = baseTimeMs)
    h.engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("zyxalpha", "zyxbeta"), editor, timestampMs = baseTimeMs)

    // Verify suggestion context is completely empty for unqualified Stage A candidates
    val ctxBefore =
      h.engine.queryPersonalSuggestionContext(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "zyx",
        previousWords = listOf("zyxalpha"),
        editorInfo = editor,
        nowMs = baseTimeMs + 1_000L,
      )
    assertTrue("Unqualified candidates must NOT appear in personal suggestion context", ctxBefore.isEmpty)

    // Verify SmartSuggestionEngine does not surface the unqualified candidate
    val suggestionsBefore =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "zyxunq",
        personalContext = ctxBefore,
      )
    assertFalse(suggestionsBefore.any { it.text == "zyxunqualified" })

    // Now qualify the word across 2 sessions (total 3 uses)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "zyxunqualified", editor, timestampMs = baseTimeMs + 2_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "zyxunqualified", editor, timestampMs = s2)

    val ctxAfter =
      h.engine.queryPersonalSuggestionContext(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "zyxunq",
        editorInfo = editor,
        nowMs = s2 + 1_000L,
      )
    assertEquals(listOf("zyxunqualified"), ctxAfter.personalWordCompletions.map { it.normalizedWord })
    val suggestionsAfter =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "zyxunq",
        personalContext = ctxAfter,
      )
    assertTrue(suggestionsAfter.any { it.text == "zyxunqualified" })
    h.engine.close()
  }

  // =========================================================================
  // 18. Phase 7 encrypted backup export/import excludes temporary candidates
  // =========================================================================
  @Test
  fun test18_phase7BackupExportAndImportExcludeTemporaryCandidates() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()
    val s2 = baseTimeMs + thirtyOneMinutesMs

    // Add 1 qualified word + 5 unqualified candidates
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "backupworthy", editor, timestampMs = baseTimeMs)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "backupworthy", editor, timestampMs = baseTimeMs + 1_000L)
    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "backupworthy", editor, timestampMs = s2)
    val tempCandidates = listOf("tempalpha", "tempbeta", "tempgamma", "tempdelta", "tempepsilon")
    for ((idx, w) in tempCandidates.withIndex()) {
      h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, w, editor, timestampMs = s2 + (idx + 1) * 1_000L)
    }
    assertEquals(5, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))

    val exportedBytes = h.engine.exportEncryptedBackup("StrongPass!2026".toCharArray())
    val payload = PersonalLearningBackupCrypto.decryptBackup(exportedBytes, "StrongPass!2026".toCharArray())
    assertEquals(listOf("backupworthy"), payload.words.map { it.normalizedWord })
    assertTrue(payload.phrases.isEmpty())

    // Import into a brand-new database and confirm only qualified records exist
    val h2 = createHarness(wrapper = h.wrapper)
    val importResult = h2.engine.importEncryptedBackup(exportedBytes, "StrongPass!2026".toCharArray(), BackupImportMode.REPLACE)
    assertEquals(BackupOperationStatus.SUCCESS, importResult.status)
    assertEquals(1, importResult.importedWords)
    assertEquals(listOf("backupworthy"), h2.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).map { it.normalizedWord })
    assertEquals(0, h2.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))

    h.engine.close()
    h2.engine.close()
  }

  // =========================================================================
  // 19. Persistence across encrypted SQLCipher database / application restart
  // =========================================================================
  @Test
  fun test19_candidatesAndQualifiedWordsPersistAcrossEncryptedDatabaseRestart() = runBlocking {
    val sharedWrapper = TestAesGcmKeyWrapper()
    val sharedDbFile = File(tempTestRoot, "restart_vault.db")
    val editor = normalEditorInfo()

    // App run 1 (Session 1): type "persisted" twice -> stays candidate
    val h1 = createHarness(wrapper = sharedWrapper, dbFile = sharedDbFile)
    h1.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "persisted", editor, timestampMs = baseTimeMs)
    h1.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "persisted", editor, timestampMs = baseTimeMs + 5_000L)
    assertTrue(h1.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    assertEquals(1, h1.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))
    h1.engine.close()

    // App run 2 (Restart 10 seconds later - STILL Session 1!): must NOT falsely promote!
    val h2 = createHarness(wrapper = sharedWrapper, dbFile = sharedDbFile)
    val sameSessionAfterQuickRestart =
      h2.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "persisted", editor, timestampMs = baseTimeMs + 15_000L)
    assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, sameSessionAfterQuickRestart.status)
    assertTrue(h2.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    h2.engine.close()

    // App run 3 (Session 2, 31 minutes later): promotes cleanly with accumulated count == 4!
    val h3 = createHarness(wrapper = sharedWrapper, dbFile = sharedDbFile)
    val promoted =
      h3.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "persisted", editor, timestampMs = baseTimeMs + 15_000L + thirtyOneMinutesMs)
    assertEquals(LearningOperationStatus.LEARNED, promoted.status)
    val learned = h3.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).single()
    assertEquals("persisted", learned.normalizedWord)
    assertEquals(4, learned.useCount)
    assertEquals(0, h3.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))
    h3.engine.close()
  }

  // =========================================================================
  // 20. Atomic transaction rollback preserves database consistency
  // =========================================================================
  @Test
  fun test20_atomicTransactionRollbackPreservesDatabaseConsistency() = runBlocking {
    val h = createHarness()
    val editor = normalEditorInfo()

    h.engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "baseline", editor, timestampMs = baseTimeMs)
    assertEquals(1, h.engine.countPendingCandidates(LanguageManager.ID_ENGLISH))

    try {
      h.repo.runAtomicTransaction { dao ->
        dao.observeWordCandidateAndMaybePromote(
          languageId = LanguageManager.ID_ENGLISH,
          normalizedWord = "rolledbackword",
          acceptedDelta = 0,
          timestampMs = baseTimeMs + 1_000L,
          sessionId = 1L,
          explicitSessionBoundary = false,
          minUses = 1,
          minSessions = 1,
          sessionInactivityMs = thirtyOneMinutesMs,
        )
        throw IllegalStateException("Simulated mid-transaction storage failure")
      }
      fail("Expected simulated exception to trigger Room transaction rollback")
    } catch (_: IllegalStateException) {
      // Expected
    }

    assertTrue("Rolled-back promotion must NOT persist in learned_words", h.repo.getWordsByLanguage(LanguageManager.ID_ENGLISH).isEmpty())
    assertEquals(
      "Original candidate must remain intact after rollback",
      listOf("baseline"),
      h.engine.getPendingCandidates(LanguageManager.ID_ENGLISH).map { it.normalizedText },
    )
    assertNotNull(h.repo.verifyIntegrity())
    h.engine.close()
  }
}
