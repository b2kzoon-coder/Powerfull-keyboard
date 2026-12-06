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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive automated unit and integration test suite for ComposeSwift Keyboard v2.0.5 Phase 6:
 * Adaptive Learning Optimization & Intelligent Prediction.
 *
 * Covers all 15 required Phase 6 verification areas:
 * 1. Adaptive prediction ranking (frequency + recency + acceptance affinity + prefix specificity + phrase synergy).
 * 2. Frequency-based ranking.
 * 3. Recency-based ranking (30-day smooth decay).
 * 4. Contextual phrase matching (2-word bigrams and 3-word trigrams matching typed prefix).
 * 5. Approved correction prioritization and rejection suppression.
 * 6. Multilingual isolation (en_US, bn_PROBHAT, bn_BANGLISH, hi_HINGLISH).
 * 7. Duplicate suppression across personal & static suggestion layers.
 * 8. Capitalization preservation (InitialCap, ALL_CAPS, lowercase).
 * 9. Sentence-boundary protection (., ?, !, ।, ॥, \n).
 * 10. Sensitive-field protection (password, PIN, OTP, email, URL, incognito).
 * 11. Personal Learning OFF behavior (default OFF, zero writes, zero SQLCipher init, zero personal suggestions).
 * 12. Encrypted database persistence across restarts.
 * 13. Generation-tracked LRU cache invalidation on writes and deletions.
 * 14. Suggestion retrieval & merging latency benchmark (cold DB vs warm cache hit).
 * 15. Existing Phase 5 compatibility (dashboard management, search, filter, individual & bulk deletions).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningPhase6AdaptiveOptimizationTest {

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var testIoDispatcher: ExecutorCoroutineDispatcher

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    PersonalLearningConsentStore.resetSingletonForTests()
    tempTestRoot = File(context.noBackupFilesDir, "phase6_test_${UUID.randomUUID()}").apply { mkdirs() }
    cleanVaultDirectory()
    testIoDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    SmartSuggestionEngine.clearCache()
    SmartSuggestionEngine.warmUp()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    PersonalLearningConsentStore.resetSingletonForTests()
    SmartSuggestionEngine.clearCache()
    cleanVaultDirectory()
    runCatching { testIoDispatcher.close() }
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
    dbFile: File = File(tempTestRoot, "encrypted_learning_p6.db"),
    consentPrefsName: String = "prefs_p6_${UUID.randomUUID()}",
    keyWrapper: TestAesGcmKeyWrapper = TestAesGcmKeyWrapper(),
    clock: () -> Long = { 1_700_000_000_000L },
  ): OfflineLearningEngine {
    val keyManager = LearningKeyManager(keyWrapper = keyWrapper)
    val repo =
      PersonalLearningRepository(
        context = context,
        ioDispatcher = testIoDispatcher,
        keyManager = keyManager,
        factoryProvider = TestEncryptedDbFactoryProvider(File(tempTestRoot, "work")),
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
      qualificationPolicy =
        LearningQualificationPolicy(
          minWordUses = 1,
          minWordSessions = 1,
          minPhraseUses = 1,
          minPhraseSessions = 1,
        ),
    )
  }

  // =========================================================================
  // 1, 2, 3. Adaptive Prediction Ranking, Frequency Ranking & Recency Ranking
  // =========================================================================

  @Test
  fun testAdaptiveFrequencyRecencyAcceptanceAndPrefixSpecificityRanking() =
    runBlocking {
      val now = 1_700_000_000_000L
      val dayMs = 24L * 60L * 60L * 1000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // A. Frequency-based ranking: "quasarpulse" used 5x vs "quasarbeam" used 1x at identical timestamp
      repeat(5) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quasarpulse", editor, timestampMs = now)
      }
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quasarbeam", editor, timestampMs = now)

      val freqRanked = engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "quasar", limit = 5, nowMs = now)
      assertEquals("quasarpulse", freqRanked[0].normalizedWord)
      assertEquals("quasarbeam", freqRanked[1].normalizedWord)
      assertTrue(freqRanked[0].score > freqRanked[1].score)

      // B. Recency-based ranking: "nebulaalpha" used 3x 75 days ago vs "nebulabeta" used 3x today
      repeat(3) {
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "nebulaalpha",
          editor,
          timestampMs = now - (75L * dayMs),
        )
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "nebulabeta",
          editor,
          timestampMs = now,
        )
      }
      val recencyRanked = engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "nebula", limit = 5, nowMs = now)
      assertEquals("nebulabeta", recencyRanked[0].normalizedWord)
      assertEquals("nebulaalpha", recencyRanked[1].normalizedWord)
      assertTrue(recencyRanked[0].score > recencyRanked[1].score)

      // C. Suggestion acceptance-affinity & prefix-coverage specificity ranking:
      // "solaris" (length 7, accepted 2x out of 2 uses) vs "solarisfederation" (length 17, accepted 0x out of 2 uses)
      repeat(2) {
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "solaris",
          editor,
          acceptedFromSuggestion = true,
          timestampMs = now,
        )
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "solarisfederation",
          editor,
          acceptedFromSuggestion = false,
          timestampMs = now,
        )
      }
      val adaptiveRanked = engine.queryPersonalCompletions(LanguageManager.ID_ENGLISH, "solar", limit = 5, nowMs = now)
      assertEquals("solaris", adaptiveRanked[0].normalizedWord)
      assertEquals("solarisfederation", adaptiveRanked[1].normalizedWord)
      assertTrue(adaptiveRanked[0].score > adaptiveRanked[1].score)

      // D. Contextual Phrase + Vocabulary Synergy Ranking:
      // Both "good morning" and "good meeting" are learned 2-word phrases (1x each),
      // but "morning" is also a high-frequency accepted vocabulary word (6x accepted).
      engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("good", "meeting"), editor, timestampMs = now)
      engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("good", "morning"), editor, timestampMs = now)
      repeat(6) {
        engine.recordCommittedWord(
          LanguageManager.ID_ENGLISH,
          "morning",
          editor,
          acceptedFromSuggestion = true,
          timestampMs = now,
        )
      }

      val synergyCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "m",
          previousWords = listOf("good"),
          nowMs = now,
        )
      val mergedSynergy =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "m",
          previousWord = "good",
          personalContext = synergyCtx,
        )
      assertEquals("morning", mergedSynergy[0].text)
      assertEquals("meeting", mergedSynergy[1].text)

      engine.close()
    }

  // =========================================================================
  // 4 & 5. Contextual Phrase Matching (2-word & 3-word) & Approved Corrections
  // =========================================================================

  @Test
  fun testContextualBigramTrigramMatchingAndApprovedCorrectionPrioritization() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // Learn 2-word bigram "project zenith" (2x) and 3-word trigram "alpha projecthorizon" -> "alpha project zenith" vs "alpha projectlaunch"
      repeat(2) {
        engine.recordWordSequence(
          LanguageManager.ID_ENGLISH,
          listOf("project", "zenith"),
          editor,
          timestampMs = now,
        )
      }
      repeat(2) {
        engine.recordWordSequence(
          LanguageManager.ID_ENGLISH,
          listOf("alpha", "project", "zest"),
          editor,
          timestampMs = now,
        )
      }

      // When typing "z" after "alpha project", 3-word trigram "zest" must outrank 2-word bigram "zenith"
      val trigramCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "z",
          previousWords = listOf("alpha", "project"),
          nowMs = now,
        )
      val trigramSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "z",
          previousWord = "project",
          personalContext = trigramCtx,
        )
      assertEquals("zest", trigramSuggestions[0].text)
      assertEquals("zenith", trigramSuggestions[1].text)

      // Unrelated phrase prediction ("project zenith") must NOT appear when typing prefix "qu"
      val unrelatedPrefixCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "qu",
          previousWords = listOf("project"),
          nowMs = now,
        )
      assertTrue(unrelatedPrefixCtx.contextualPhrasePredictions.isEmpty())

      // Approved Correction Prioritization: user approves "kbd" -> "keyboard" twice
      repeat(2) {
        engine.recordApprovedCorrection(
          languageId = LanguageManager.ID_ENGLISH,
          rawOriginalToken = "kbd",
          rawCorrectedToken = "keyboard",
          editorInfo = editor,
          timestampMs = now,
        )
      }
      // Also record a high-frequency word starting with "kbd" ("kbdmacro" 5x)
      repeat(5) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "kbdmacro", editor, timestampMs = now)
      }

      val correctionCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "kbd",
          nowMs = now,
        )
      val correctionMerged =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "kbd",
          personalContext = correctionCtx,
        )
      // Approved correction "keyboard" must take Slot 1 ahead of "kbdmacro"
      assertEquals("keyboard", correctionMerged[0].text)
      assertEquals("kbdmacro", correctionMerged[1].text)

      // Rejecting "kbd" -> "keyboard" 3 times drops approval ratio to 2/5 = 0.40 (< 0.65) -> suppressed
      repeat(3) {
        engine.recordRejectedCorrection(
          languageId = LanguageManager.ID_ENGLISH,
          rawOriginalToken = "kbd",
          rawCorrectedToken = "keyboard",
          editorInfo = editor,
          timestampMs = now + 1000L,
        )
      }
      val suppressedCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "kbd",
          nowMs = now + 1000L,
        )
      assertTrue(suppressedCtx.approvedCorrections.isEmpty())

      engine.close()
    }

  // =========================================================================
  // 6, 7, 8. Multilingual Isolation, Duplicate Suppression & Capitalization
  // =========================================================================

  @Test
  fun testMultilingualIsolationDuplicateSuppressionAndCapitalizationPreservation() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // Seed distinct vocabulary across all 4 supported languages
      repeat(3) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "astrodynamics", editor, timestampMs = now)
        engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "মহাকাশযান", editor, timestampMs = now)
        engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "bondhutto", editor, timestampMs = now)
        engine.recordCommittedWord(LanguageManager.ID_HINDI_HINGLISH, "अंतरिक्षयान", editor, timestampMs = now)
      }

      // Verify strict language isolation
      val enCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "astro", nowMs = now)
      assertEquals(listOf("astrodynamics"), enCtx.personalWordCompletions.map { it.normalizedWord })
      assertTrue(
        engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLISH, "astro", nowMs = now)
          .personalWordCompletions
          .isEmpty()
      )
      assertTrue(
        engine.queryPersonalSuggestionContext(LanguageManager.ID_HINDI_HINGLISH, "astro", nowMs = now)
          .personalWordCompletions
          .isEmpty()
      )

      val bnCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLA_PROBHAT, "মহাকাশ", nowMs = now)
      assertEquals(listOf("মহাকাশযান"), bnCtx.personalWordCompletions.map { it.normalizedWord })

      val banglishCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLISH, "bondhu", nowMs = now)
      assertEquals(listOf("bondhutto"), banglishCtx.personalWordCompletions.map { it.normalizedWord })

      val hiCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_HINDI_HINGLISH, "अंतरिक्ष", nowMs = now)
      assertEquals(listOf("अंतरिक्षयान"), hiCtx.personalWordCompletions.map { it.normalizedWord })

      // Verify Capitalization Preservation (lowercase, InitialCap, ALL_CAPS)
      val lowerMerged =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "astro",
          personalContext = enCtx,
        )
      assertEquals("astrodynamics", lowerMerged.first().text)

      val titleMerged =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "Astro",
          personalContext = enCtx,
        )
      assertEquals("Astrodynamics", titleMerged.first().text)

      val upperMerged =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "ASTRO",
          personalContext = enCtx,
        )
      assertEquals("ASTRODYNAMICS", upperMerged.first().text)

      // Verify Duplicate Suppression when a word appears in approved corrections, phrase predictions,
      // personal vocabulary, AND static dictionary ("morning")
      repeat(2) {
        engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "mornin", "morning", editor, timestampMs = now)
        engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("good", "morning"), editor, timestampMs = now)
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "morning", editor, timestampMs = now)
      }
      val dupCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "Mornin",
          previousWords = listOf("good"),
          nowMs = now,
        )
      val dupMerged =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "Mornin",
          previousWord = "good",
          personalContext = dupCtx,
        )
      val normalizedOutputs = dupMerged.map { it.text.lowercase() }
      assertEquals(normalizedOutputs.distinct(), normalizedOutputs)
      assertEquals("Morning", dupMerged.first().text)

      engine.close()
    }

  // =========================================================================
  // 9. Sentence-Boundary Protection (., ?, !, ।, ॥, \n)
  // =========================================================================

  @Test
  fun testSentenceBoundaryProtectionInCursorExtractionAndLearningEngine() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      repeat(3) {
        engine.recordWordSequence(
          LanguageManager.ID_ENGLISH,
          listOf("project", "aurora", "launch"),
          editor,
          timestampMs = now,
        )
        engine.recordWordSequence(
          LanguageManager.ID_BANGLA_PROBHAT,
          listOf("আমাদের", "সোনার", "বাংলা"),
          editor,
          timestampMs = now,
        )
      }

      // 1. Mid-sentence without punctuation -> extracts 2 preceding words ["project", "aurora"]
      val midSentence = SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project aurora la")
      assertEquals("la", midSentence.first)
      assertEquals(listOf("project", "aurora"), midSentence.second)

      // 2. Period boundary immediately before active token -> stops at '.' -> empty preceding words
      val afterPeriod = SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project aurora. la")
      assertEquals("la", afterPeriod.first)
      assertTrue(afterPeriod.second.isEmpty())

      // 3. Question mark / Exclamation mark / Newline boundaries
      assertTrue(SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project aurora? la").second.isEmpty())
      assertTrue(SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project aurora! la").second.isEmpty())
      assertTrue(SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project aurora\nla").second.isEmpty())

      // 4. Period between first and second preceding word -> only keeps word after period ("aurora")
      val partialSentence = SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("project. aurora la")
      assertEquals("la", partialSentence.first)
      assertEquals(listOf("aurora"), partialSentence.second)

      // 5. Bengali Danda (।) sentence boundary protection
      val afterBengaliDanda = SmartSuggestionEngine.extractRecentContextWordsBeforeCursor("আমাদের সোনার। বা")
      assertEquals("বা", afterBengaliDanda.first)
      assertTrue(afterBengaliDanda.second.isEmpty())

      // 6. Direct OfflineLearningEngine query with sentence-terminated previousWords must not cross sentence boundary
      val crossSentenceCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "la",
          previousWords = listOf("project", "aurora."),
          nowMs = now,
        )
      assertTrue(crossSentenceCtx.contextualPhrasePredictions.isEmpty())

      val crossBengaliDandaCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_BANGLA_PROBHAT,
          activeToken = "বা",
          previousWords = listOf("আমাদের", "সোনার।"),
          nowMs = now,
        )
      assertTrue(crossBengaliDandaCtx.contextualPhrasePredictions.isEmpty())

      engine.close()
    }

  // =========================================================================
  // 10, 11, 12. Sensitive-Field Protection, Personal Learning OFF & DB Persistence
  // =========================================================================

  @Test
  fun testSensitiveFieldsPersonalLearningOffAndEncryptedDatabasePersistence() =
    runBlocking {
      val now = 1_700_000_000_000L
      val dbFile = File(tempTestRoot, "vault_phase6_persist.db")
      val sharedWrapper = TestAesGcmKeyWrapper()
      val prefsName = "prefs_p6_persist_${UUID.randomUUID()}"

      val engine1 =
        createEngine(
          dbFile = dbFile,
          consentPrefsName = prefsName,
          keyWrapper = sharedWrapper,
          clock = { now },
        )

      // 11. Default OFF behavior: zero DB writes and zero SQLCipher initialization
      assertFalse(engine1.consentStore.currentState().isLearningEnabled)
      val offOutcome = engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "quantummesh", normalEditorInfo())
      assertEquals(LearningOperationStatus.SKIPPED_NO_CONSENT, offOutcome.status)
      assertFalse(engine1.isStorageInitialized())
      assertFalse(dbFile.exists())

      val offCtx = engine1.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "quant")
      assertTrue(offCtx.isEmpty)
      assertFalse(engine1.isStorageInitialized())

      // Enable Personal Learning
      engine1.consentStore.setLearningEnabled(true)

      // 10. Sensitive fields (password, OTP, email, URL, incognito) are strictly blocked
      val passwordEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
      val incognitoEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT
          imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
      assertEquals(
        LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "secretvaultword", passwordEditor).status,
      )
      assertEquals(
        LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "incognitoword", incognitoEditor).status,
      )
      assertEquals(
        LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "user@example.com", normalEditorInfo()).status,
      )
      assertEquals(
        LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "https://secret.internal/api", normalEditorInfo()).status,
      )
      assertEquals(
        LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "482910", normalEditorInfo()).status,
      )

      // Learn valid words & phrases and close engine1
      repeat(3) {
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, "hyperion", normalEditorInfo(), timestampMs = now)
        engine1.recordWordSequence(
          LanguageManager.ID_ENGLISH,
          listOf("project", "hyperion"),
          normalEditorInfo(),
          timestampMs = now,
        )
      }
      engine1.close()

      // Verify on-disk file is encrypted (not plaintext SQLite header and contains no raw word bytes)
      assertTrue(dbFile.exists())
      val rawBytes = dbFile.readBytes()
      val headerString = String(rawBytes.take(16).toByteArray(), Charsets.UTF_8)
      assertFalse(headerString.startsWith("SQLite format 3"))
      assertFalse(String(rawBytes, Charsets.UTF_8).contains("hyperion"))

      // 12. Reopen with engine2 using the same wrapped key and verify persistence
      val engine2 =
        createEngine(
          dbFile = dbFile,
          consentPrefsName = prefsName,
          keyWrapper = sharedWrapper,
          clock = { now },
        )
      val persistedCtx =
        engine2.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "hyp",
          previousWords = listOf("project"),
          nowMs = now,
        )
      assertEquals("hyperion", persistedCtx.contextualPhrasePredictions.first().nextWord)
      assertEquals("hyperion", persistedCtx.personalWordCompletions.first().normalizedWord)

      // Sensitive field query on persisted data returns empty
      val sensitiveQueryCtx =
        engine2.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "hyp",
          previousWords = listOf("project"),
          isSensitiveField = true,
          nowMs = now,
        )
      assertTrue(sensitiveQueryCtx.isEmpty)

      engine2.close()
    }

  // =========================================================================
  // 13, 14, 15. Cache Invalidation, Suggestion Latency & Phase 5 Compatibility
  // =========================================================================

  @Test
  fun testCacheInvalidationSuggestionLatencyAndPhase5DashboardCompatibility() =
    runBlocking {
      val now = 1_700_000_000_000L
      val engine = createEngine(clock = { now })
      engine.consentStore.setLearningEnabled(true)
      val editor = normalEditorInfo()

      // Seed initial word "chronos"
      repeat(2) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "chronos", editor, timestampMs = now)
      }
      val genAfterInitialSeed = engine.getMutationGeneration()

      // First query -> Cache Miss (populates cache)
      val coldStartNs = System.nanoTime()
      val coldCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chro",
          nowMs = now,
        )
      val coldElapsedMs = (System.nanoTime() - coldStartNs) / 1_000_000.0
      assertFalse(coldCtx.fromCache)
      assertEquals(genAfterInitialSeed, coldCtx.generation)
      assertEquals(listOf("chronos"), coldCtx.personalWordCompletions.map { it.normalizedWord })

      // Second query with same context -> Cache Hit (sub-millisecond O(1) without touching SQLCipher)
      val warmStartNs = System.nanoTime()
      var lastWarmCtx: PersonalSuggestionContext = coldCtx
      repeat(100) {
        lastWarmCtx =
          engine.queryPersonalSuggestionContext(
            languageId = LanguageManager.ID_ENGLISH,
            activeToken = "chro",
            nowMs = now,
          )
      }
      val warmAvgMs = ((System.nanoTime() - warmStartNs) / 1_000_000.0) / 100.0
      assertTrue(lastWarmCtx.fromCache)
      assertTrue(
        "Warm cached PersonalSuggestionContext lookup must average < 0.25ms (was ${warmAvgMs}ms, cold was ${coldElapsedMs}ms)",
        warmAvgMs < 0.25,
      )

      val statsBeforeMutation = engine.getCacheStats()
      assertTrue(statsBeforeMutation.hitCount >= 100L)
      assertEquals(1, statsBeforeMutation.cacheSize)

      // Learning a higher-frequency word "chronosphere" must IMMEDIATELY invalidate cache and increment generation
      repeat(4) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "chronosphere", editor, timestampMs = now)
      }
      val statsAfterWrite = engine.getCacheStats()
      assertTrue(statsAfterWrite.generation > genAfterInitialSeed)
      assertEquals(0, statsAfterWrite.cacheSize)

      val postWriteCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chro",
          nowMs = now,
        )
      assertFalse(postWriteCtx.fromCache)
      assertEquals(
        listOf("chronosphere", "chronos"),
        postWriteCtx.personalWordCompletions.map { it.normalizedWord },
      )

      // 15. Phase 5 Dashboard Management Compatibility + Immediate Cache Invalidation on Deletion
      val managedWords = engine.getManagedLearnedWords(languageFilter = LanguageManager.ID_ENGLISH, searchQuery = "chro")
      assertEquals(2, managedWords.size)
      val chronosphereItem = managedWords.first { it.normalizedWord == "chronosphere" }

      // Populate cache again before deleting
      val cachedBeforeDelete =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chro",
          nowMs = now,
        )
      assertTrue(cachedBeforeDelete.fromCache)

      // Delete "chronosphere" via Phase 5 management API -> must invalidate cache immediately
      assertTrue(engine.forgetLearnedWord(chronosphereItem.id))
      assertEquals(0, engine.getCacheStats().cacheSize)

      val afterDeleteCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chro",
          nowMs = now,
        )
      assertFalse(afterDeleteCtx.fromCache)
      assertEquals(listOf("chronos"), afterDeleteCtx.personalWordCompletions.map { it.normalizedWord })

      // Benchmark full end-to-end SmartSuggestionEngine.computeSuggestions with generation-tracked cache
      val mergeStartNs = System.nanoTime()
      repeat(100) {
        val merged =
          SmartSuggestionEngine.computeSuggestions(
            languageId = LanguageManager.ID_ENGLISH,
            activeToken = "chro",
            personalContext = afterDeleteCtx,
          )
        assertEquals("chronos", merged.first().text)
      }
      val mergeAvgMs = ((System.nanoTime() - mergeStartNs) / 1_000_000.0) / 100.0
      assertTrue(
        "Generation-cached SmartSuggestionEngine.computeSuggestions must average < 0.25ms (was ${mergeAvgMs}ms)",
        mergeAvgMs < 0.25,
      )

      engine.close()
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
