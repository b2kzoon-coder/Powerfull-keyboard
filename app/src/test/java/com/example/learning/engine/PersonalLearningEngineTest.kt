package com.example.learning.engine

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.privacy.FieldRejectionReason
import com.example.learning.privacy.PersonalLearningPrivacyGuard
import com.example.learning.privacy.TokenRejectionReason
import com.example.learning.storage.EncryptedLearningDatabase
import com.example.learning.storage.EncryptedOpenHelperFactoryProvider
import com.example.learning.storage.KeyWrappingCipher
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
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningEngineTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var prefsName: String

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    prefsName = "personal_learning_prefs_test_${UUID.randomUUID()}"
    tempTestRoot = File(context.noBackupFilesDir, "phase3_engine_test_${UUID.randomUUID()}")
    tempTestRoot.mkdirs()
    cleanVaultDirectory()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
    cleanVaultDirectory()
    tempTestRoot.deleteRecursively()
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  private fun normalEditorInfo(pkg: String = "com.example.notes"): EditorInfo =
    EditorInfo().apply {
      inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
      packageName = pkg
      hintText = "Write a note"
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

  /**
   * Test-only AES-256-GCM encrypted SQLite container strictly inside `src/test` so JVM Robolectric
   * tests exercise real on-disk ciphertext without requiring Android Bionic `libsqlcipher.so`.
   */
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
        return DataInputStream(ByteArrayInputStream(ciphertextFile)).use { input ->
          val header = ByteArray(MAGIC.size)
          input.readFully(header)
          if (!header.contentEquals(MAGIC)) {
            throw LearningStorageException.DatabaseCorrupted("Header mismatch")
          }
          val iv = ByteArray(input.readInt())
          input.readFully(iv)
          val ct = ByteArray(input.readInt())
          input.readFully(ct)
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
          cipher.doFinal(ct)
        }
      }
    }
  }

  private fun createTestEngine(
    clock: () -> Long = { 1_700_000_000_000L },
    maxWordsPerLanguage: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE,
    pruneEveryNWrites: Int = OfflineLearningEngine.DEFAULT_PRUNE_CHECK_INTERVAL,
    factoryProvider: EncryptedOpenHelperFactoryProvider = TestEncryptedDbFactoryProvider(tempTestRoot),
  ): Pair<OfflineLearningEngine, PersonalLearningRepository> {
    val keyManager = LearningKeyManager(keyWrapper = TestAesGcmKeyWrapper())
    val repo =
      PersonalLearningRepository(
        context = context,
        ioDispatcher = Dispatchers.IO,
        keyManager = keyManager,
        factoryProvider = factoryProvider,
      )
    val consentStore = PersonalLearningConsentStore(context = context, prefsFileName = prefsName)
    val engine =
      OfflineLearningEngine(
        context = context,
        repository = repo,
        consentStore = consentStore,
        ioDispatcher = Dispatchers.IO,
        clock = clock,
        maxWordsPerLanguage = maxWordsPerLanguage,
        maxPhrasesPerLanguage = maxPhrasesPerLanguage,
        maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
        pruneEveryNWrites = pruneEveryNWrites,
        qualificationPolicy =
          LearningQualificationPolicy(
            minWordUses = 1,
            minWordSessions = 1,
            minPhraseUses = 1,
            minPhraseSessions = 1,
          ),
      )
    return engine to repo
  }

  @Test
  fun test01_learningIsStrictlyDisabledByDefaultWithoutExplicitConsentAndNeverOpensDatabase() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      assertFalse(engine.consentStore.currentState().isLearningEnabled)
      assertFalse(engine.isStorageInitialized())

      val wordOutcome = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "meeting", normalEditorInfo())
      val phraseOutcome = engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("how", "are", "you"), normalEditorInfo())
      val corrOutcome = engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "teh", "the", normalEditorInfo())

      assertEquals(LearningOperationStatus.SKIPPED_NO_CONSENT, wordOutcome.status)
      assertEquals(LearningOperationStatus.SKIPPED_NO_CONSENT, phraseOutcome.status)
      assertEquals(LearningOperationStatus.SKIPPED_NO_CONSENT, corrOutcome.status)

      assertTrue(engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "mee").isEmpty())
      assertTrue(engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("how", "are")).isEmpty())
      assertTrue(engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "teh").isEmpty())

      // Critical guarantee: database and Keystore are never opened while consent is OFF
      assertFalse(engine.isStorageInitialized())
      assertFalse(EncryptedLearningDatabase.resolveDatabaseFile(context).exists())
    } finally {
      engine.close()
    }
  }

  @Test
  fun test02_explicitConsentGrantPauseRevokeAndPerLanguageToggle() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      assertTrue(engine.consentStore.setLearningEnabled(true, timestampMs = 1000L))
      assertTrue(engine.consentStore.currentState().isLearningEnabled)
      assertEquals(1000L, engine.consentStore.currentState().consentGrantedAtMs)

      val learned = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "schedule", normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, learned.status)

      // Pausing stops new learning and reads without deleting stored vocabulary
      assertTrue(engine.consentStore.setLearningPaused(true))
      val pausedWrite = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "agenda", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_PAUSED, pausedWrite.status)
      assertTrue(engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "sch").isEmpty())

      // Resume restores access to previously stored vocabulary
      assertTrue(engine.consentStore.setLearningPaused(false))
      assertEquals(1, engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "sch").size)

      // Per-language toggle disables Bengali while English remains active
      assertTrue(engine.consentStore.setLanguageLearningEnabled(LanguageManager.ID_BANGLA_PROBHAT, false))
      val bnSkipped = engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "ধন্যবাদ", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_LANGUAGE_DISABLED, bnSkipped.status)
      val enAllowed = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quarterly", normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, enAllowed.status)

      // Revoking consent shuts down all learning immediately
      assertTrue(engine.consentStore.setLearningEnabled(false))
      assertEquals(
        LearningOperationStatus.SKIPPED_NO_CONSENT,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "roadmap", normalEditorInfo()).status,
      )
    } finally {
      engine.close()
    }
  }

  @Test
  fun test03_vocabularyLearningTracksFrequencyAcceptanceAndRecencyRanking() = runBlocking {
    var now = 1_700_000_000_000L
    val (engine, _) = createTestEngine(clock = { now })
    try {
      engine.consentStore.setLearningEnabled(true)

      // "sprint" typed once 45 days ago
      val oldTime = now - (45L * 24L * 60L * 60L * 1000L)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "sprint", normalEditorInfo(), acceptedFromSuggestion = false, timestampMs = oldTime)

      // "spring" typed 4 times recently with 2 explicit suggestion acceptances
      repeat(4) { i ->
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "spring",
          normalEditorInfo(),
          acceptedFromSuggestion = i < 2,
          timestampMs = now,
        )
      }
      // "spreadsheet" typed twice recently
      repeat(2) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "spreadsheet", normalEditorInfo(), timestampMs = now)
      }

      val ranked = engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "spr", limit = 3, nowMs = now)
      assertEquals(listOf("spring", "spreadsheet", "sprint"), ranked.map { it.normalizedWord })
      assertEquals(4, ranked[0].useCount)
      assertEquals(2, ranked[0].acceptedCount)
      assertTrue(ranked[0].score > ranked[1].score)
      assertTrue(ranked[1].score > ranked[2].score)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test04_phraseLearningReusesLearnedPhrasesTableForBigramAndTrigramContext() = runBlocking {
    val now = 1_700_000_000_000L
    val (engine, repo) = createTestEngine(clock = { now })
    try {
      engine.consentStore.setLearningEnabled(true)

      // English trigram ("how are you") + bigram ("are you")
      val enRes = engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("How", "are", "you"), normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, enRes.status)
      assertEquals(2, enRes.learnedItemCount)

      // Competing bigram ("are ready") with equal count — trigram ("how are you") must outrank bigram!
      engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("are", "ready"), normalEditorInfo())

      val enNext = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("how", "are"), limit = 3, nowMs = now)
      assertTrue(enNext.isNotEmpty())
      assertEquals("you", enNext.first().nextWord)
      assertEquals(3, enNext.first().ngramOrder)
      assertEquals("how are you", enNext.first().fullPhrase)

      // Verify data physically lives in existing `learned_phrases` table
      val persistedEnPhrases = repo.getLearnedPhrases(LanguageManager.ID_ENGLISH, limit = 10)
      assertTrue(persistedEnPhrases.any { it.normalizedPhrase == "how are you" })
      assertTrue(persistedEnPhrases.any { it.normalizedPhrase == "are you" })

      // Bengali Probhat contextual phrase ("আমি ভালো আছি")
      val bnRes = engine.recordWordSequence(LanguageManager.ID_BANGLA_PROBHAT, listOf("আমি", "ভালো", "আছি"), normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, bnRes.status)
      assertEquals(2, bnRes.learnedItemCount)

      val bnNext = engine.queryPersonalNextWords(LanguageManager.ID_BANGLA_PROBHAT, listOf("আমি", "ভালো"), limit = 3, nowMs = now)
      assertTrue(bnNext.isNotEmpty())
      assertEquals("আছি", bnNext.first().nextWord)
      assertEquals(3, bnNext.first().ngramOrder)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test05_phraseLearningRejectsFullSentencesAndSingleLetterTrigramFallsBackToSafeBigram() = runBlocking {
    val (engine, repo) = createTestEngine()
    try {
      engine.consentStore.setLearningEnabled(true)

      // "I" is 1 char (< MIN_TOKEN_LENGTH=2), so trigram "I am going" is skipped by Phase 1 filter,
      // while safe trailing bigram "am going" IS learned cleanly.
      val res = engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("I", "am", "going"), normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, res.status)
      assertEquals(1, res.learnedItemCount)

      val phrases = repo.getLearnedPhrases(LanguageManager.ID_ENGLISH, limit = 10)
      assertEquals(listOf("am going"), phrases.map { it.normalizedPhrase })

      // Punctuated sentence token must be blocked
      val sentenceBlocked =
        engine.recordWordSequence(
          LanguageManager.ID_ENGLISH,
          listOf("hello.", "world!"),
          normalEditorInfo(),
        )
      assertEquals(LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED, sentenceBlocked.status)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test06_approvedCorrectionLearningEnforcesThresholdAndRejectionSuppression() = runBlocking {
    val now = 1_700_000_000_000L
    val (engine, _) = createTestEngine(clock = { now })
    try {
      engine.consentStore.setLearningEnabled(true)

      // 1st approval: recorded, but below MIN_APPROVED_CORRECTION_COUNT (2) -> not promoted yet
      val first = engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "recieve", "receive", normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, first.status)
      assertTrue(engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "recieve").isEmpty())

      // 2nd approval: meets count >= 2 and approvalRatio = 1.0 -> promoted!
      val second = engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "recieve", "receive", normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, second.status)

      val approved = engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "recieve", nowMs = now)
      assertEquals(1, approved.size)
      assertEquals("receive", approved[0].correctedToken)
      assertEquals(2, approved[0].correctionCount)
      assertEquals(1.0, approved[0].approvalRatio, 0.001)

      // Repeated rejections drop approvalRatio below 0.65 (2 / 4 = 0.50) -> automatically suppressed!
      engine.recordRejectedCorrection(LanguageManager.ID_ENGLISH, "recieve", "receive", normalEditorInfo())
      engine.recordRejectedCorrection(LanguageManager.ID_ENGLISH, "recieve", "receive", normalEditorInfo())
      assertTrue(engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "recieve", nowMs = now).isEmpty())

      // Identical normalized tokens must be skipped cleanly
      val sameToken = engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "Hello", "hello", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_INVALID_INPUT, sameToken.status)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test07_languageSpecificLearningIsStrictlyIsolatedAcrossAllFourLanguages() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      engine.consentStore.setLearningEnabled(true)

      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "calendar", normalEditorInfo())
      // Bengali decomposed য় (\u09AF\u09BC) normalizes to precomposed য় (\u09DF)
      engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "হ\u09AF\u09BC", normalEditorInfo())
      engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "kemon", normalEditorInfo())
      engine.recordCommittedWord(LanguageManager.ID_HINDI_HINGLISH, "namaste", normalEditorInfo())

      assertEquals(listOf("calendar"), engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "cal").map { it.normalizedWord })
      assertTrue(engine.queryPersonalCompletions(LanguageManager.ID_BANGLISH, "cal").isEmpty())

      assertEquals(listOf("হয়"), engine.queryPersonalCompletions(LanguageManager.ID_BANGLA_PROBHAT, "হ").map { it.normalizedWord })
      assertEquals(listOf("kemon"), engine.queryPersonalCompletions(LanguageManager.ID_BANGLISH, "kem").map { it.normalizedWord })
      assertEquals(listOf("namaste"), engine.queryPersonalCompletions(LanguageManager.ID_HINDI_HINGLISH, "nam").map { it.normalizedWord })

      // Clearing Banglish must leave English, Bengali Probhat, and Hinglish untouched
      engine.clearLanguageData(LanguageManager.ID_BANGLISH)
      assertEquals(0, engine.getLanguageStats(LanguageManager.ID_BANGLISH).wordCount)
      assertEquals(1, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)
      assertEquals(1, engine.getLanguageStats(LanguageManager.ID_BANGLA_PROBHAT).wordCount)
      assertEquals(1, engine.getLanguageStats(LanguageManager.ID_HINDI_HINGLISH).wordCount)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test08_privacyGuardBlocksPasswordsOtpsEmailsPhonesUrlsIncognitoAndBankingFields() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      engine.consentStore.setLearningEnabled(true)

      val passwordField = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
      val incognitoField =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT
          imeOptions = PersonalLearningPrivacyGuard.IME_FLAG_NO_PERSONALIZED_LEARNING_MASK
        }
      val noSuggestionsField =
        EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS }
      val bankingField = normalEditorInfo(pkg = "com.example.mobilebanking")

      assertEquals(
        FieldRejectionReason.PASSWORD_FIELD,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "secretword", passwordField).fieldRejectionReason,
      )
      assertEquals(
        FieldRejectionReason.NO_PERSONALIZED_LEARNING_FLAG,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "normalword", incognitoField).fieldRejectionReason,
      )
      assertEquals(
        FieldRejectionReason.NO_SUGGESTIONS_FLAG,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "normalword", noSuggestionsField).fieldRejectionReason,
      )
      assertEquals(
        FieldRejectionReason.BANKING_OR_PAYMENT_FIELD,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "transfer", bankingField).fieldRejectionReason,
      )

      // Token-level sensitive filtering even inside normal text fields
      assertEquals(
        TokenRejectionReason.OTP_OR_NUMERIC_CODE,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "482910", normalEditorInfo()).tokenRejectionReason,
      )
      assertEquals(
        TokenRejectionReason.EMAIL_ADDRESS,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "user@example.com", normalEditorInfo()).tokenRejectionReason,
      )
      assertEquals(
        TokenRejectionReason.URL_OR_DOMAIN,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "https://example.org", normalEditorInfo()).tokenRejectionReason,
      )
      assertEquals(
        TokenRejectionReason.API_KEY_OR_AUTH_TOKEN,
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "sk_live_1234567890abcdef", normalEditorInfo()).tokenRejectionReason,
      )

      assertEquals(0, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test09_directBootLockedStateFailsClosedForConsentWritesAndQueries() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      engine.consentStore.setLearningEnabled(true)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "unlockedword", normalEditorInfo())

      // Lock device (Direct Boot)
      DirectBootGuard.unlockCheckOverride = { false }
      assertFalse(engine.consentStore.currentState().isLearningEnabled)
      assertFalse(engine.consentStore.setLearningEnabled(false))

      val writeWhileLocked = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "lockedword", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED, writeWhileLocked.status)
      assertTrue(engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "unl").isEmpty())
      assertEquals(0, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)
    } finally {
      DirectBootGuard.resetForTesting()
      engine.close()
    }
  }

  @Test
  fun test10_encryptedStorageIntegrationPersistsCiphertextOnlyWithZeroPlaintextWords() = runBlocking {
    val (engine, _) = createTestEngine()
    val sentinelWord = "encryptedphaseword"
    try {
      engine.consentStore.setLearningEnabled(true)
      val outcome = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, sentinelWord, normalEditorInfo())
      assertEquals(LearningOperationStatus.LEARNED, outcome.status)
      engine.close()

      val dbFile = EncryptedLearningDatabase.resolveDatabaseFile(context)
      assertTrue(dbFile.exists() && dbFile.length() > 0L)
      val rawText = String(dbFile.readBytes(), StandardCharsets.ISO_8859_1)
      assertFalse("Encrypted DB file must never contain plaintext vocabulary", rawText.contains(sentinelWord))
      assertFalse("Encrypted DB file must never contain plaintext SQLite header", rawText.startsWith("SQLite format 3"))
    } finally {
      engine.close()
    }
  }

  @Test
  fun test11_boundedStoragePruningKeepsLeastUsedEntriesCappedPerLanguage() = runBlocking {
    val (engine, _) = createTestEngine(maxWordsPerLanguage = 3, pruneEveryNWrites = 1)
    try {
      engine.consentStore.setLearningEnabled(true)

      repeat(4) { engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "alpha", normalEditorInfo()) }
      repeat(3) { engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "beta", normalEditorInfo()) }
      repeat(2) { engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "gamma", normalEditorInfo()) }
      // Lowest frequency word "delta" should be pruned when cap=3 is enforced
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "delta", normalEditorInfo())

      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(3, stats.wordCount)
      val topWords = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 10).map { it.normalizedWord }
      assertEquals(listOf("alpha", "beta", "gamma"), topWords)
    } finally {
      engine.close()
    }
  }

  @Test
  fun test12_storageFailureFailsClosedGracefullyWithoutCrashingCaller() = runBlocking {
    val failingFactory = EncryptedOpenHelperFactoryProvider {
      throw LearningStorageException.EncryptionLibraryUnavailable("Simulated missing SQLCipher library")
    }
    val (engine, _) = createTestEngine(factoryProvider = failingFactory)
    try {
      engine.consentStore.setLearningEnabled(true)
      val outcome = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "resilient", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_STORAGE_UNAVAILABLE, outcome.status)
      assertTrue(engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "res").isEmpty())
    } finally {
      engine.close()
    }
  }

  @Test
  fun test13_clearAllPersonalDataWipesVaultFilesAndResetsCounts() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      engine.consentStore.setLearningEnabled(true)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "project", normalEditorInfo())
      engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("project", "review"), normalEditorInfo())
      assertEquals(1, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)
      assertEquals(1, engine.getLanguageStats(LanguageManager.ID_ENGLISH).phraseCount)

      engine.clearAllPersonalData(wipeVaultFiles = true)
      assertFalse(engine.isStorageInitialized())
      assertFalse(EncryptedLearningDatabase.resolveDatabaseFile(context).exists())
    } finally {
      engine.close()
    }
  }

  @Test
  fun test14_existingSmartSuggestionEngineRemainsUnmodifiedAndDecoupled() = runBlocking {
    val (engine, _) = createTestEngine()
    try {
      SmartSuggestionEngine.clearCache()
      val baseline = SmartSuggestionEngine.computeSuggestions(LanguageManager.ID_ENGLISH, activeToken = "hel")
      val baselineNext = SmartSuggestionEngine.computeSuggestions(LanguageManager.ID_ENGLISH, activeToken = "", previousWord = "how")

      engine.consentStore.setLearningEnabled(true)
      repeat(5) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "helicopter", normalEditorInfo())
        engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("how", "fantastic"), normalEditorInfo())
      }

      SmartSuggestionEngine.clearCache()
      val afterLearning = SmartSuggestionEngine.computeSuggestions(LanguageManager.ID_ENGLISH, activeToken = "hel")
      val afterLearningNext = SmartSuggestionEngine.computeSuggestions(LanguageManager.ID_ENGLISH, activeToken = "", previousWord = "how")

      assertEquals(baseline, afterLearning)
      assertEquals(baselineNext, afterLearningNext)
    } finally {
      engine.close()
    }
  }
}
