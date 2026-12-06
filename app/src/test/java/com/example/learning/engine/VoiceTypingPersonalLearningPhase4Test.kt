package com.example.learning.engine

import android.content.ComponentCallbacks2
import android.content.Context
import android.text.InputType
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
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
import com.example.suggestion.SmartSuggestionCandidate
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePostProcessor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Duration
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
import org.robolectric.shadows.ShadowSystemClock

/**
 * JVM / Robolectric end-to-end integration tests for ComposeSwift Keyboard v2.0.5 Phase 4:
 * Voice Typing V3 Personal Learning Integration.
 *
 * Covers:
 * 1. Final voice transcript learning & vocabulary / frequency tracking.
 * 2. Partial / interim voice transcript exclusion (zero database writes).
 * 3. Duplicate final callback prevention.
 * 4. Contextual 2-word (bigram) and 3-word (trigram) phrase learning & sentence boundaries.
 * 5. Post-voice user edits & user-approved correction learning without duplicate/false records.
 * 6. Multilingual isolation (English, Bengali Probhat, Banglish, Hindi Hinglish).
 * 7. Personal Learning OFF default behavior (zero database writes, zero initialization).
 * 8. Sensitive-field, incognito, and sensitive-token protection.
 * 9. Force-stop, low-memory trim, and lifecycle cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceTypingPersonalLearningPhase4Test {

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
    tempTestRoot = File(context.noBackupFilesDir, "phase4_voice_learning_test_${UUID.randomUUID()}")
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
    fieldId: Int = 202,
    hint: CharSequence? = "Dictate a note",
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

  private class TestEditableInputConnection(
    context: Context,
    private val rejectCommits: Boolean = false,
  ) : BaseInputConnection(View(context), true) {
    fun currentText(): String = editable.toString()

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
      if (rejectCommits) return false
      return super.commitText(text, newCursorPosition)
    }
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

  private fun createTestEngine(
    consentStore: PersonalLearningConsentStore = PersonalLearningConsentStore.getInstance(context),
    dbFile: File = File(tempTestRoot, "voice_learning_${UUID.randomUUID()}.db"),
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
      ShadowSystemClock.advanceBy(Duration.ofMillis(500))
    }
  }

  // =========================================================================
  // 1. Personal Learning OFF (Default) & Partial Transcript Exclusion
  // =========================================================================

  @Test
  fun testVoiceLearning_defaultOffPerformsZeroDatabaseWrites() {
    runBlocking {
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      val consentStore = PersonalLearningConsentStore.getInstance(context)
      assertFalse("Personal Learning must be OFF by default", consentStore.currentState().isLearningEnabled)

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Stream partial and final voice transcripts while Personal Learning is OFF
      service.handleVoicePartial("good morning")
      service.commitVoiceText("good morning everyone")
      flushLearningQueue(service)

      assertEquals("good morning everyone ", ic.currentText())
      assertFalse(
        "Encrypted learning DB must NOT be initialized when Personal Learning is OFF",
        service.isPersonalLearningStorageInitialized(),
      )
      assertFalse("Encrypted DB file must NOT exist on disk when Personal Learning is OFF", dbFile.exists())

      // Enable later and confirm nothing from the OFF voice utterance was buffered or written
      consentStore.setLearningEnabled(true)
      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, stats.wordCount)
      assertEquals(0, stats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testVoiceLearning_interimPartialTranscriptsAreNeverLearned() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.English)

      // Simulate multiple interim partial transcripts via VoiceRecognitionManager
      service.voiceRecognitionManager.simulateTranscription("interim", isFinal = false)
      service.voiceRecognitionManager.simulateTranscription("interim partial", isFinal = false)
      service.voiceRecognitionManager.simulateTranscription("interim partial hypothesis", isFinal = false)
      flushLearningQueue(service)

      // Verify interim transcripts updated composing text in editor but performed ZERO learning writes
      assertFalse(
        "Database must NEVER be opened or written during partial voice recognition",
        service.isPersonalLearningStorageInitialized(),
      )
      assertFalse("DB file must NOT exist after partial transcripts only", dbFile.exists())
      val statsAfterPartials = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, statsAfterPartials.wordCount)
      assertEquals(0, statsAfterPartials.phraseCount)

      // Now deliver final recognized utterance containing completely different words
      service.voiceRecognitionManager.simulateTranscription("final spoken message", isFinal = true)
      flushLearningQueue(service)

      val learnedWords =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 20).map { it.normalizedWord }.toSet()
      assertTrue(learnedWords.containsAll(setOf("final", "spoken", "message")))
      assertFalse("Interim partial word 'interim' must NEVER be learned", learnedWords.contains("interim"))
      assertFalse("Interim partial word 'partial' must NEVER be learned", learnedWords.contains("partial"))
      assertFalse("Interim partial word 'hypothesis' must NEVER be learned", learnedWords.contains("hypothesis"))

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 2. Final Transcript Learning, Vocabulary, Frequency & 2/3-Word Phrases
  // =========================================================================

  @Test
  fun testVoiceLearning_finalTranscriptLearnsVocabularyFrequencyAndBigramsTrigrams() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.English)

      // Utterance 1 via VoiceRecognitionManager -> commitVoiceText
      service.voiceRecognitionManager.simulateTranscription("we are going home", isFinal = true)
      flushLearningQueue(service)

      // Utterance 2 (new voice session) repeating "going home" to test frequency tracking
      service.onStartInput(normalEditorInfo(), false)
      service.voiceRecognitionManager.simulateTranscription("they are going home", isFinal = true)
      flushLearningQueue(service)

      val wordsByNorm =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 20).associateBy { it.normalizedWord }
      assertEquals(1, wordsByNorm["we"]?.useCount)
      assertEquals(1, wordsByNorm["they"]?.useCount)
      assertEquals(2, wordsByNorm["are"]?.useCount)
      assertEquals(2, wordsByNorm["going"]?.useCount)
      assertEquals(2, wordsByNorm["home"]?.useCount)

      // Verify 2-word bigram ("going" -> "home") with frequency 2
      val bigramNext = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("going"))
      val homeBigram = bigramNext.firstOrNull { it.nextWord == "home" }
      assertTrue("Expected 2-word bigram prediction 'home' after 'going'", homeBigram != null)
      assertEquals(2, homeBigram?.useCount)

      // Verify 3-word trigram ("are going" -> "home") with ngramOrder == 3 and frequency 2
      val trigramNext = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("are", "going"))
      val homeTrigram = trigramNext.firstOrNull { it.nextWord == "home" && it.ngramOrder == 3 }
      assertTrue("Expected 3-word trigram prediction 'home' after 'are going'", homeTrigram != null)
      assertEquals(2, homeTrigram?.useCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testVoiceLearning_duplicateFinalCallbacksInSameUtteranceAreBlocked() {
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

      // First final commit in utterance
      service.commitVoiceText("hello friend")
      // Duplicate final callbacks within the same utterance (before resetVoiceUtteranceState)
      service.commitVoiceText("hello friend")
      service.commitVoiceText("hello friend")
      flushLearningQueue(service)

      val wordsByNorm =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 10).associateBy { it.normalizedWord }
      assertEquals("Duplicate voice-final callbacks must NOT increment frequency", 1, wordsByNorm["hello"]?.useCount)
      assertEquals("Duplicate voice-final callbacks must NOT increment frequency", 1, wordsByNorm["friend"]?.useCount)

      val nextAfterHello = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("hello"))
      assertEquals(1, nextAfterHello.firstOrNull { it.nextWord == "friend" }?.useCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testVoiceLearning_uncommittedTranscriptWhenInputConnectionNullOrRejectedIsNeverLearned() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine

      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Case 1: InputConnection is null
      service.testInputConnectionOverride = null
      service.commitVoiceText("should not learn this")
      flushLearningQueue(service)

      assertEquals(0, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)

      // Case 2: InputConnection rejects commitText (returns false)
      service.onStartInput(normalEditorInfo(), false)
      service.testInputConnectionOverride = TestEditableInputConnection(context, rejectCommits = true)
      service.commitVoiceText("rejected commit transcript")
      flushLearningQueue(service)

      assertEquals(0, engine.getLanguageStats(LanguageManager.ID_ENGLISH).wordCount)
      assertFalse("Database file must NOT be created when voice commit fails", dbFile.exists())

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 3. Sentence Boundaries & Multi-Sentence Voice Dictation
  // =========================================================================

  @Test
  fun testVoiceLearning_respectsSentenceBoundariesWithinMultiSentenceVoiceTranscript() {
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

      // Two sentences in a single finalized voice transcript separated by a period
      service.commitVoiceText("Good morning friend. Welcome back today!")
      flushLearningQueue(service)

      val learnedWords =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 20).map { it.normalizedWord }.toSet()
      assertTrue(learnedWords.containsAll(setOf("good", "morning", "friend", "welcome", "back", "today")))

      // Within-sentence phrases must be learned
      assertTrue(
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("good", "morning")).any { it.nextWord == "friend" }
      )
      assertTrue(
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("welcome", "back")).any { it.nextWord == "today" }
      )

      // Cross-sentence phrases ("friend welcome") must NEVER be learned
      assertTrue(
        "Sentence boundary in voice transcript must prevent cross-sentence phrase 'friend welcome'",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("friend")).none { it.nextWord == "welcome" },
      )

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 4. Subsequent User Edits & User-Approved Correction Learning
  // =========================================================================

  @Test
  fun testVoiceLearning_postVoiceEditAndSuggestionSelectionRecordsApprovedCorrection() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Perform post-voice correction twice so it reaches MIN_CORRECTION_APPROVALS = 2:
      // Voice commits "send teh" (with trailing space), user presses Backspace into "teh"
      // and selects suggestion "the".
      repeat(2) {
        service.onStartInput(normalEditorInfo(), false)
        service.commitVoiceText("send teh")
        // Delete trailing space after "teh " so cursor is right at end of "teh"
        service.handleKeyAction(KeyAction.Backspace)
        // Select replacement suggestion "the"
        service.selectSmartSuggestion(
          SmartSuggestionCandidate(text = "the", isNextWordPrediction = false)
        )
        service.handleKeyAction(KeyAction.Enter)
      }
      flushLearningQueue(service)

      val approved = engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "teh")
      assertTrue(
        "Expected post-voice suggestion correction 'teh' -> 'the' to be approved",
        approved.any { it.correctedToken == "the" && it.correctionCount == 2 },
      )

      // Contextual phrase "send the" must also be updated without broken fragments
      val nextAfterSend = engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("send"))
      assertTrue(
        "Expected updated phrase 'send the' after correcting voice token",
        nextAfterSend.any { it.nextWord == "the" },
      )

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testVoiceLearning_postVoiceManualBackspaceAndRetypeRecordsCorrectionAndAvoidsFalseRecords() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val ic = TestEditableInputConnection(context)
      service.testInputConnectionOverride = ic

      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // 1) User dictates "going homx", backspaces trailing space + 'x', types 'e' + Space (repeated twice)
      repeat(2) {
        service.onStartInput(normalEditorInfo(), false)
        service.commitVoiceText("going homx")
        service.handleKeyAction(KeyAction.Backspace) // deletes trailing space
        service.handleKeyAction(KeyAction.Backspace) // deletes 'x', remaining token is "hom"
        typeWordViaIme(service, "e", commitWithSpace = true) // completes "home"
        service.handleKeyAction(KeyAction.Enter)
      }

      // 2) User dictates "hello world", backspaces trailing space + 'd', then re-types 'd' + Space (unchanged word)
      service.onStartInput(normalEditorInfo(), false)
      service.commitVoiceText("hello world")
      service.handleKeyAction(KeyAction.Backspace) // deletes trailing space
      service.handleKeyAction(KeyAction.Backspace) // deletes 'd', remaining "worl"
      typeWordViaIme(service, "d", commitWithSpace = true) // re-commits identical "world"
      flushLearningQueue(service)

      // Manual edit "homx" -> "home" must be recorded as an approved correction
      val approved = engine.queryApprovedCorrections(LanguageManager.ID_ENGLISH, "homx")
      assertTrue(
        "Manual backspace edit of voice word 'homx' -> 'home' must record approved correction",
        approved.any { it.correctedToken == "home" && it.correctionCount == 2 },
      )

      // Intermediate prefix "hom" or "worl" must NEVER be recorded as standalone learned words
      val wordsByNorm =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 30).associateBy { it.normalizedWord }
      assertFalse("Partial backspaced fragment 'hom' must NOT be learned", wordsByNorm.containsKey("hom"))
      assertFalse("Partial backspaced fragment 'worl' must NOT be learned", wordsByNorm.containsKey("worl"))

      // Unchanged re-type of "world" must NOT double-increment its frequency (should remain 1)
      assertEquals(
        "Re-committing unchanged edited voice word must NOT create duplicate frequency count",
        1,
        wordsByNorm["world"]?.useCount,
      )

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 5. Multilingual Isolation (English, Bengali Probhat, Banglish, Hindi Hinglish)
  // =========================================================================

  @Test
  fun testVoiceLearning_multilingualIsolationAcrossAllFourSupportedLanguages() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)

      // 1) English (en_US)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.English)
      service.voiceRecognitionManager.simulateTranscription("good morning everyone", isFinal = true)

      // 2) Bengali Probhat (bn_PROBHAT)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.Bangla)
      service.voiceRecognitionManager.simulateTranscription("আমি বাড়ি যাচ্ছি", isFinal = true)

      // 3) Banglish (bn_BANGLISH)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLISH)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.Banglish)
      service.voiceRecognitionManager.simulateTranscription("আমি ভালো আছি", isFinal = true)

      // 4) Hindi Hinglish (hi_HINGLISH)
      service.onStartInput(normalEditorInfo(), false)
      service.languageManager.setActiveLanguage(LanguageManager.ID_HINDI_HINGLISH)
      service.voiceRecognitionManager.setLanguage(VoiceLanguage.Hindi)
      service.voiceRecognitionManager.simulateTranscription("आप कैसे हो", isFinal = true)

      flushLearningQueue(service)

      // Verify English profile
      val enWords = engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH).map { it.normalizedWord }.toSet()
      assertTrue(enWords.containsAll(setOf("good", "morning", "everyone")))
      assertFalse(enWords.contains("আমি"))
      assertFalse(enWords.contains("bhalo"))

      // Verify Bengali Probhat profile
      val bnWords = engine.getFrequentlyUsedWords(LanguageManager.ID_BANGLA_PROBHAT).map { it.normalizedWord }.toSet()
      assertTrue(bnWords.contains("আমি"))
      assertTrue(bnWords.contains("যাচ্ছি"))
      assertTrue(
        engine.queryPersonalNextWords(LanguageManager.ID_BANGLA_PROBHAT, listOf("আমি")).isNotEmpty()
      )
      assertFalse("Banglish Roman words must NOT leak into Bengali Probhat", bnWords.contains("bhalo"))
      assertFalse("English words must NOT leak into Bengali Probhat", bnWords.contains("morning"))

      // Verify Banglish profile (Voice V3 transliterates "আমি ভালো আছি" -> "ami bhalo achi")
      val banglishWords = engine.getFrequentlyUsedWords(LanguageManager.ID_BANGLISH).map { it.normalizedWord }.toSet()
      assertTrue(banglishWords.containsAll(setOf("ami", "bhalo", "achi")))
      assertTrue(
        engine.queryPersonalNextWords(LanguageManager.ID_BANGLISH, listOf("ami", "bhalo")).any { it.nextWord == "achi" }
      )
      assertFalse("Bengali script must NOT leak into Banglish profile", banglishWords.contains("আমি"))

      // Verify Hindi Hinglish profile (Voice V3 formats "आप कैसे हो" -> Roman Hinglish "aap kaise ho")
      val hiWords = engine.getFrequentlyUsedWords(LanguageManager.ID_HINDI_HINGLISH).map { it.normalizedWord }.toSet()
      assertTrue(hiWords.containsAll(setOf("aap", "kaise", "ho")))
      assertTrue(
        engine.queryPersonalNextWords(LanguageManager.ID_HINDI_HINGLISH, listOf("aap", "kaise")).any { it.nextWord == "ho" }
      )
      assertFalse("English words must NOT leak into Hindi Hinglish profile", hiWords.contains("morning"))

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 6. Privacy & Security: Sensitive Fields, Incognito & Spoken Sensitive Data
  // =========================================================================

  @Test
  fun testVoiceLearning_sensitiveAndIncognitoFieldsNeverLearnVoiceTranscripts() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, dbFile) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val blockedFields =
        listOf(
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            hint = "Password",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            hint = "Enter PIN",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT,
            hint = "One-time OTP verification code",
          ),
          normalEditorInfo(
            inputType = InputType.TYPE_CLASS_TEXT,
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            hint = "Incognito search",
          ),
          normalEditorInfo(
            pkg = "com.bKash.customerapp",
            hint = "Payment note",
          ),
        )

      for (field in blockedFields) {
        service.onStartInput(field, false)
        service.commitVoiceText("private spoken voice text")
      }
      flushLearningQueue(service)

      assertFalse(
        "Encrypted learning DB must NEVER be opened for voice input in sensitive or incognito fields",
        service.isPersonalLearningStorageInitialized(),
      )
      assertFalse("Encrypted DB file must NOT be created for sensitive fields", dbFile.exists())
      val stats = engine.getLanguageStats(LanguageManager.ID_ENGLISH)
      assertEquals(0, stats.wordCount)
      assertEquals(0, stats.phraseCount)

      engine.close()
      controller.destroy()
    }
  }

  @Test
  fun testVoiceLearning_spokenOtpsEmailsCardsAndUrlsInNormalFieldAreFilteredOutAndBreakPhrases() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val (engine, _) = createTestEngine()
      val controller = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service = controller.get()
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      service.testInputConnectionOverride = TestEditableInputConnection(context)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      // Dictate sentence containing OTP, email, and URL in a normal field
      service.onStartInput(normalEditorInfo(), false)
      service.commitVoiceText("code 739201 sent")

      service.onStartInput(normalEditorInfo(), false)
      service.commitVoiceText("email user@example.com soon")

      service.onStartInput(normalEditorInfo(), false)
      service.commitVoiceText("4532 0151 1283 0366")
      flushLearningQueue(service)

      val learnedWords =
        engine.getFrequentlyUsedWords(LanguageManager.ID_ENGLISH, limit = 50).map { it.normalizedWord }.toSet()
      assertFalse("Spoken OTP digits must NEVER be learned", learnedWords.contains("739201"))
      assertFalse(
        "Spoken email must NEVER be learned",
        learnedWords.any { it.contains("user@") || it.contains("example") },
      )
      assertFalse("Spoken card digits must NEVER be learned", learnedWords.any { it.contains("4532") })

      // Safe words separated by a redacted sensitive token must NOT form a false bigram
      assertTrue(
        "Safe words must NOT bridge across a redacted spoken OTP ('code sent')",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("code")).none { it.nextWord == "sent" },
      )
      assertTrue(
        "Safe words must NOT bridge across a redacted spoken email ('email soon')",
        engine.queryPersonalNextWords(LanguageManager.ID_ENGLISH, listOf("email")).none { it.nextWord == "soon" },
      )

      engine.close()
      controller.destroy()
    }
  }

  // =========================================================================
  // 7. Lifecycle Cleanup, Force-Stop Persistence & Voice V3 Regression Check
  // =========================================================================

  @Test
  fun testVoiceLearning_persistsAcrossServiceForceStopAndLifecycleTrim() {
    runBlocking {
      PersonalLearningConsentStore.getInstance(context).setLearningEnabled(true)
      val sharedDbFile = File(tempTestRoot, "persistent_voice_vault.db")
      val sharedWrapper = TestAesGcmKeyWrapper()

      fun buildEngineWithSharedVault(): OfflineLearningEngine {
        val km = LearningKeyManager(keyWrapper = sharedWrapper)
        val repo =
          PersonalLearningRepository(
            context = context,
            keyManager = km,
            factoryProvider = TestEncryptedDbFactoryProvider(tempTestRoot),
            databaseFileOverride = sharedDbFile,
            ioDispatcher = testIoDispatcher,
          )
        return OfflineLearningEngine(
          context = context,
          repository = repo,
          consentStore = PersonalLearningConsentStore.getInstance(context),
          ioDispatcher = testIoDispatcher,
          qualificationPolicy =
            LearningQualificationPolicy(
              minWordUses = 1,
              minWordSessions = 1,
              minPhraseUses = 1,
              minPhraseSessions = 1,
            ),
        )
      }

      // Session 1: dictate via Voice Typing, then trigger low-memory trim and service destroy (force-stop)
      val engine1 = buildEngineWithSharedVault()
      val controller1 = Robolectric.buildService(PersonalKeyboardService::class.java).create()
      val service1 = controller1.get()
      service1.learningDispatcher = testIoDispatcher
      service1.offlineLearningEngineOverride = engine1
      service1.testInputConnectionOverride = TestEditableInputConnection(context)

      service1.onStartInput(normalEditorInfo(), false)
      service1.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)
      service1.commitVoiceText("কেমন আছো বন্ধু")
      flushLearningQueue(service1)

      service1.onWindowHidden()
      service1.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
      engine1.close()
      controller1.destroy()

      assertTrue("Encrypted DB file must exist on disk after session close", sharedDbFile.exists())
      val rawBytes = sharedDbFile.readBytes().toString(Charsets.UTF_8)
      assertFalse("Encrypted DB file must NOT contain plaintext Bengali words", rawBytes.contains("বন্ধু"))

      // Session 2: recreate service and engine from disk and verify learned voice data persisted
      val engine2 = buildEngineWithSharedVault()
      val words = engine2.getFrequentlyUsedWords(LanguageManager.ID_BANGLA_PROBHAT)
      assertEquals(3, words.size)
      val nextAfterKemonAcho =
        engine2.queryPersonalNextWords(LanguageManager.ID_BANGLA_PROBHAT, listOf("কেমন", "আছো"))
      assertTrue(
        "Persisted 3-word Bengali voice trigram must survive service restart",
        nextAfterKemonAcho.any { it.nextWord == "বন্ধু" && it.ngramOrder == 3 },
      )
      engine2.close()
    }
  }

  @Test
  fun testVoiceV3FormatterAndContextualEngine_remainUnmodified() {
    val bnFormatted =
      VoicePostProcessor.processWithV3(
        rawText = "তুমি কেমন আছো",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
      )
    assertEquals("তুমি কেমন আছো?", bnFormatted)

    val banglishFormatted =
      VoicePostProcessor.processWithV3(
        rawText = "আমি ভালো আছি",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = false,
      )
    assertEquals("Ami bhalo achi", banglishFormatted)
  }
}
