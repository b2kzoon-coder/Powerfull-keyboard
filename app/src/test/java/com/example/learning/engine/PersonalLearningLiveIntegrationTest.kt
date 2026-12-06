package com.example.learning.engine

import android.content.Context
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.View
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageManager
import com.example.layout.KeyAction
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.EncryptedOpenHelperFactoryProvider
import com.example.learning.storage.KeyWrappingCipher
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import com.example.learning.storage.WrappedKeyBlob
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.SettingsViewModel
import com.example.suggestion.SmartSuggestionCandidate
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * JVM / Robolectric end-to-end live integration tests for Phase 3.1 (Personal Learning Live
 * Integration into [PersonalKeyboardService] and [SettingsViewModel]).
 *
 * Uses a test-only AES-256-GCM SQLite container in `src/test` because Linux JVM lacks Android
 * Bionic `libsqlcipher.so` and hardware Android Keystore; production builds continue to use
 * SQLCipher + Android Keystore unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningLiveIntegrationTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var testIoDispatcher: ExecutorCoroutineDispatcher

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
    tempTestRoot = File(context.noBackupFilesDir, "phase31_live_test_${UUID.randomUUID()}")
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

  private suspend fun flushLearningQueue(service: PersonalKeyboardService? = null) {
    service?.awaitPendingLearningForTests()
    withContext(testIoDispatcher) {}
    withContext(testIoDispatcher) {}
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  private fun normalEditorInfo(
    pkg: String = "com.example.notes",
    fieldId: Int = 101,
    hint: CharSequence? = "Write a message",
    inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT,
    imeOptions: Int = EditorInfo.IME_ACTION_NONE,
  ): EditorInfo =
    EditorInfo().apply {
      this.inputType = inputType
      this.packageName = pkg
      this.fieldId = fieldId
      this.hintText = hint
      this.imeOptions = imeOptions
    }

  /** Lightweight recording InputConnection backed by a live Editable buffer for Robolectric IME tests. */
  private class TestEditableInputConnection(context: Context) :
    BaseInputConnection(View(context), true) {
    fun currentText(): String = editable.toString()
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

  private fun createTestEngine(
    consentStore: PersonalLearningConsentStore = PersonalLearningConsentStore.getInstance(context),
    dbFile: File = File(tempTestRoot, "live_learning_${UUID.randomUUID()}.db"),
  ): Pair<OfflineLearningEngine, File> {
    val keyManager = LearningKeyManager(keyWrapper = TestAesGcmKeyWrapper())
    val repo =
      PersonalLearningRepository(
        context = context,
        keyManager = keyManager,
        factoryProvider = TestEncryptedDbFactoryProvider(tempTestRoot),
        databaseFileOverride = dbFile,
        ioDispatcher = testIoDispatcher,
      )
    val engine =
      OfflineLearningEngine(
        context = context,
        repository = repo,
        consentStore = consentStore,
        ioDispatcher = testIoDispatcher,
        qualificationPolicy =
          LearningQualificationPolicy(
            minWordUses = 1,
            minWordSessions = 1,
            minPhraseUses = 1,
            minPhraseSessions = 1,
          ),
      )
    return engine to dbFile
  }

  private fun typeWordViaIme(
    service: PersonalKeyboardService,
    word: String,
    commitWithSpace: Boolean = true,
  ) {
    for (ch in word) {
      val s = ch.toString()
      service.handleKeyAction(KeyAction.CommitChar(lowercase = s, uppercase = s.uppercase()))
    }
    if (commitWithSpace) {
      service.handleKeyAction(KeyAction.Space)
      org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(500))
    }
  }

  // =========================================================================
  // 1. Strict Default-OFF Guarantee & Settings Toggle Integration
  // =========================================================================

  @Test
  fun testDefaultDisabled_normalTypingDoesNotOpenDatabaseOrLearnAnything() {
    runBlocking {
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)

      val consentStore = PersonalLearningConsentStore.getInstance(context)
      assertFalse("Personal Learning MUST default to OFF", consentStore.currentState().isLearningEnabled)

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
      typeWordViaIme(service, "How")
      typeWordViaIme(service, "are")
      typeWordViaIme(service, "you")

      assertFalse(
        "Storage must NEVER be initialized while Personal Learning is OFF",
        service.isPersonalLearningStorageInitialized(),
      )
      assertFalse("Encrypted DB file must NOT be created while Personal Learning is OFF", dbFile.exists())

      // Even if later enabled, nothing from the OFF session was buffered or persisted
      consentStore.setLearningEnabled(true)
      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, stats.wordCount)
      assertEquals(0, stats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testSettingsViewModelToggle_defaultsOffAndSyncsImmediatelyWithImeConsent() {
    val viewModel =
      SettingsViewModel.Factory(context).create(SettingsViewModel::class.java)

    assertFalse(
      "SettingsViewModel must default Personal Learning to OFF",
      viewModel.personalLearningConsent.value.isLearningEnabled,
    )

    viewModel.setPersonalLearningEnabled(true)
    assertTrue(viewModel.personalLearningConsent.value.isLearningEnabled)
    assertTrue(
      "IME shared consent store must observe Settings toggle ON immediately",
      PersonalLearningConsentStore.getInstance(context).currentState().isLearningEnabled,
    )

    // Verify preference was written ONLY to backup-excluded personal_learning_prefs.xml
    val learningPrefs =
      context.getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
    assertTrue(learningPrefs.getBoolean("learning_enabled", false))
    val generalPrefs =
      context.getSharedPreferences("personal_keyboard_prefs", Context.MODE_PRIVATE)
    assertFalse(
      "General backed-up prefs must NOT store personal learning consent key",
      generalPrefs.contains("learning_enabled"),
    )

    viewModel.setPersonalLearningEnabled(false)
    assertFalse(viewModel.personalLearningConsent.value.isLearningEnabled)
    assertFalse(PersonalLearningConsentStore.getInstance(context).currentState().isLearningEnabled)
  }

  // =========================================================================
  // 2. Live Vocabulary, Frequency & Contextual Phrase Learning (English)
  // =========================================================================

  @Test
  fun testLiveTypingEnglish_learnsWordsFrequencyAndContextualBigramsTrigrams() {
    runBlocking {
      val viewModel = SettingsViewModel.Factory(context).create(SettingsViewModel::class.java)
      viewModel.setPersonalLearningEnabled(true)

      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Type "How are you " twice via live IME keystrokes
      typeWordViaIme(service, "How")
      typeWordViaIme(service, "are")
      typeWordViaIme(service, "you")
      service.handleKeyAction(KeyAction.Enter)

      typeWordViaIme(service, "How")
      typeWordViaIme(service, "are")
      typeWordViaIme(service, "you")
      flushLearningQueue(service)

      val words = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 10)
      val countByWord = words.associate { it.normalizedWord to it.useCount }
      assertEquals(2, countByWord["how"])
      assertEquals(2, countByWord["are"])
      assertEquals(2, countByWord["you"])

      val trigramNext = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("how", "are"))
      assertTrue("Expected contextual next-word prediction 'you' for 'how are'", trigramNext.any { it.nextWord == "you" && it.ngramOrder == 3 })

      val bigramNext = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("how"))
      assertTrue("Expected contextual next-word prediction 'are' for 'how'", bigramNext.any { it.nextWord == "are" && it.ngramOrder == 2 })

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testLiveTyping_worksEvenWhenSmartAutoSuggestionsIsDisabled() {
    runBlocking {
      val prefsRepo = KeyboardPreferencesRepository.getInstance(context)
      prefsRepo.setSmartSuggestionsEnabled(false)
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)

      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      typeWordViaIme(service, "good")
      typeWordViaIme(service, "morning")
      typeWordViaIme(service, "friend")
      flushLearningQueue(service)

      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(3, stats.wordCount)
      assertTrue("Contextual phrases must still be learned when Smart Suggestions UI is OFF", stats.phraseCount >= 3)

      val nextAfterGoodMorning =
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("good", "morning"))
      assertTrue(nextAfterGoodMorning.any { it.nextWord == "friend" })

      prefsRepo.setSmartSuggestionsEnabled(true)
      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 3. Multilingual Isolation (Bengali Probhat, Banglish, Hindi Hinglish)
  // =========================================================================

  @Test
  fun testLiveTypingMultilingualIsolation_bengaliProbhatBanglishAndHindiHinglish() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.onStartInput(normalEditorInfo(), false)

      // 1) Bengali Probhat
      service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)
      typeWordViaIme(service, "আমি")
      typeWordViaIme(service, "ভালো")
      typeWordViaIme(service, "আছি")

      // 2) Banglish
      service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLISH)
      typeWordViaIme(service, "ami")
      typeWordViaIme(service, "bhalo")
      typeWordViaIme(service, "achi")

      // 3) Hindi Hinglish (phonetic ASCII -> Devanagari on Space)
      service.languageManager.setActiveLanguage(LanguageManager.ID_HINDI_HINGLISH)
      typeWordViaIme(service, "namaste")
      typeWordViaIme(service, "dost")
      flushLearningQueue(service)

      // Verify Bengali Probhat learned isolated Bengali vocabulary & contextual next word
      val bnNext = engine.queryPersonalNextWords(LanguageManager.ID_BANGLA_PROBHAT, listOf("আমি", "ভালো"))
      assertTrue("Expected Bengali contextual prediction 'আছি'", bnNext.any { it.nextWord == "আছি" })
      val bnWords = engine.getFrequentlyUsedWords(LanguageManager.ID_BANGLA_PROBHAT).map { it.normalizedWord }
      assertFalse("Banglish tokens must NEVER leak into Bengali Probhat", bnWords.contains("bhalo"))

      // Verify Banglish learned isolated Banglish vocabulary & contextual next word
      val banglishNext = engine.queryPersonalNextWords(LanguageManager.ID_BANGLISH, listOf("ami", "bhalo"))
      assertTrue("Expected Banglish contextual prediction 'achi'", banglishNext.any { it.nextWord == "achi" })
      val banglishWords = engine.getFrequentlyUsedWords(LanguageManager.ID_BANGLISH).map { it.normalizedWord }
      assertFalse("Bengali Unicode tokens must NEVER leak into Banglish", banglishWords.contains("ভালো"))

      // Verify Hindi Hinglish learned transliterated Devanagari words & contextual bigram
      val hiStats = engine.getLanguageStats(LanguageManager.ID_HINDI_HINGLISH)
      assertEquals("Expected 2 Hindi transliterated words learned", 2, hiStats.wordCount)
      assertEquals("Expected 1 Hindi contextual bigram learned", 1, hiStats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 4. Sentence Boundaries, Enter Flush, Backspace & Suggestion Corrections
  // =========================================================================

  @Test
  fun testLiveTyping_enterAndSentencePunctuationFlushLastWordAndResetContext() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Sentence 1 ends with period + Space
      typeWordViaIme(service, "Good")
      typeWordViaIme(service, "morning.")

      // Sentence 2 ends with Enter (no trailing Space)
      typeWordViaIme(service, "Welcome")
      typeWordViaIme(service, "home", commitWithSpace = false)
      service.handleKeyAction(KeyAction.Enter)

      // Sentence 3 starts fresh
      typeWordViaIme(service, "Next")
      typeWordViaIme(service, "line")
      flushLearningQueue(service)

      val learnedWords = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH).map { it.normalizedWord }.toSet()
      assertTrue(learnedWords.containsAll(setOf("good", "morning", "welcome", "home", "next", "line")))

      // Valid within-sentence bigrams MUST exist
      assertTrue(engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("good")).any { it.nextWord == "morning" })
      assertTrue(engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("welcome")).any { it.nextWord == "home" })
      assertTrue(engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("next")).any { it.nextWord == "line" })

      // Cross-sentence bigrams MUST NOT exist
      assertTrue(
        "Period must reset phrase context ('morning welcome' must NOT be learned)",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("morning")).none { it.nextWord == "welcome" },
      )
      assertTrue(
        "Enter must reset phrase context ('home next' must NOT be learned)",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("home")).none { it.nextWord == "next" },
      )

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testLiveTyping_backspaceCorrectionLearnsCorrectedWordOnly() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Type "hellx", press Backspace, type "o", Space, "world", Space
      typeWordViaIme(service, "hellx", commitWithSpace = false)
      service.handleKeyAction(KeyAction.Backspace)
      typeWordViaIme(service, "o", commitWithSpace = true)
      typeWordViaIme(service, "world", commitWithSpace = true)
      flushLearningQueue(service)

      val learnedWords = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH).map { it.normalizedWord }.toSet()
      assertTrue("Corrected word 'hello' must be learned", learnedWords.contains("hello"))
      assertTrue("Following word 'world' must be learned", learnedWords.contains("world"))
      assertFalse("Backspaced typo 'hellx' must NOT be learned", learnedWords.contains("hellx"))
      assertTrue(engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("hello")).any { it.nextWord == "world" })

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testLiveSuggestionSelection_recordsApprovedCorrectionAndContextualPhrase() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Repeat approving correction "teh" -> "the" twice so it crosses MIN_CORRECTION_APPROVALS = 2
      repeat(2) {
        typeWordViaIme(service, "check")
        typeWordViaIme(service, "teh", commitWithSpace = false)
        service.selectSmartSuggestion(
          SmartSuggestionCandidate(text = "the", isNextWordPrediction = false)
        )
        service.handleKeyAction(KeyAction.Enter)
      }
      flushLearningQueue(service)

      val approved = engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "teh")
      assertTrue("Approved correction 'teh' -> 'the' must be recorded", approved.any { it.correctedToken == "the" && it.correctionCount == 2 })

      val words = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH).associateBy { it.normalizedWord }
      assertTrue("Accepted word 'the' must record acceptedCount >= 2", (words["the"]?.acceptedCount ?: 0) >= 2)
      assertTrue(
        "Contextual phrase 'check the' must be learned after suggestion tap",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("check")).any { it.nextWord == "the" },
      )

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 5. Privacy Protection: Sensitive Fields, Sensitive Tokens & Direct Boot
  // =========================================================================

  @Test
  fun testSensitiveFields_neverLearnEvenWhenConsentIsEnabled() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val sensitiveFields =
        listOf(
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            hint = "Password",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            hint = "PIN",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT,
            hint = "Enter verification OTP code",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT,
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            hint = "Incognito search",
          ),
          normalEditorInfo(
            pkg = "com.chase.sig.android",
            hint = "Memo",
          ),
        )

      for (field in sensitiveFields) {
        service.onStartInput(field, false)
        typeWordViaIme(service, "secret")
        typeWordViaIme(service, "vault")
        service.handleKeyAction(KeyAction.Enter)
      }

      assertFalse(
        "Encrypted DB must NEVER even be opened during sensitive-field typing",
        service.isPersonalLearningStorageInitialized(),
      )
      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, stats.wordCount)
      assertEquals(0, stats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testSensitiveTokensInNormalField_blockedAndNeverBridgePhrases() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Email between safe words
      typeWordViaIme(service, "Contact")
      typeWordViaIme(service, "alice@example.com")
      typeWordViaIme(service, "tomorrow")
      service.handleKeyAction(KeyAction.Enter)

      // Numeric OTP between safe words
      typeWordViaIme(service, "Code")
      typeWordViaIme(service, "482910")
      typeWordViaIme(service, "verified")
      service.handleKeyAction(KeyAction.Enter)

      // URL between safe words
      typeWordViaIme(service, "Visit")
      typeWordViaIme(service, "https://secret.example.com")
      typeWordViaIme(service, "today")
      flushLearningQueue(service)

      val learnedWords = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 50).map { it.normalizedWord }.toSet()
      assertFalse("Email must NEVER be learned", learnedWords.any { it.contains("alice") || it.contains("@") || it.contains("example") })
      assertFalse("OTP must NEVER be learned", learnedWords.contains("482910"))
      assertFalse("URL must NEVER be learned", learnedWords.any { it.contains("https") || it.contains("secret") })

      // Safe words must NOT stitch across a redacted sensitive token
      assertTrue(
        "Must NOT stitch 'contact tomorrow' across redacted email",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("contact")).none { it.nextWord == "tomorrow" },
      )
      assertTrue(
        "Must NOT stitch 'code verified' across redacted OTP",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("code")).none { it.nextWord == "verified" },
      )
      assertTrue(
        "Must NOT stitch 'visit today' across redacted URL",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("visit")).none { it.nextWord == "today" },
      )

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testDirectBootLocked_blocksLiveLearningWithoutTouchingStorage() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)

      // Simulate Direct Boot locked state
      DirectBootGuard.unlockCheckOverride = { false }
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
      typeWordViaIme(service, "hello")
      typeWordViaIme(service, "world")
      flushLearningQueue(service)

      assertFalse("Storage must NOT be initialized while Direct Boot is locked", service.isPersonalLearningStorageInitialized())
      assertFalse("Encrypted DB file must NOT be created while Direct Boot is locked", dbFile.exists())

      // Unlock and verify nothing leaked
      DirectBootGuard.unlockCheckOverride = { true }
      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, stats.wordCount)
      assertEquals(0, stats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 6. Baseline Preservation: SmartSuggestionEngine Unchanged
  // =========================================================================

  @Test
  fun testSmartSuggestionEngineAndExistingImeBehavior_remainUnchanged() {
    val suggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
        isSensitiveField = false,
        smartSuggestionsEnabled = true,
      )
    assertTrue("Existing SmartSuggestionEngine must continue returning English suggestions", suggestions.isNotEmpty())
    assertTrue(suggestions.any { it.text.equals("hello", ignoreCase = true) || it.text.equals("help", ignoreCase = true) })
  }
}
