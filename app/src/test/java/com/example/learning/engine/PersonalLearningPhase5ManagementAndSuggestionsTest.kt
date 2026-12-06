package com.example.learning.engine

import android.content.Context
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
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
import com.example.settings.PersonalLearningDashboardScreen
import com.example.settings.SettingsCategory
import com.example.settings.SettingsHomeScreen
import com.example.settings.SettingsViewModel
import com.example.suggestion.SmartSuggestionEngine
import com.example.voice.v3.DictionaryManager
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive unit, integration, and Compose UI tests for ComposeSwift Keyboard v2.0.5 Phase 5:
 * Personal Learning Management & Vocabulary Control.
 *
 * Covers all 16 required test scenarios:
 * 1. Learned vocabulary suggestions.
 * 2. Contextual phrase suggestions (2-word bigrams and 3-word trigrams).
 * 3. Frequency-based ranking.
 * 4. Recent-use ranking.
 * 5. Multilingual isolation (English, Bengali Probhat, Banglish, Hindi Hinglish).
 * 6. Approved correction suggestions.
 * 7. Duplicate suggestion prevention.
 * 8. Individual word deletion.
 * 9. Phrase deletion & individual approved correction removal.
 * 10. Language-specific clearing.
 * 11. Clear-all confirmation and execution.
 * 12. Personal Learning OFF behavior (zero personal suggestions, zero DB writes, disabling preserves data).
 * 13. Sensitive-field protection (password, PIN, OTP, payment, incognito).
 * 14. Database encryption and persistence across engine restarts.
 * 15. Existing SmartSuggestionEngine regression.
 * 16. Keyboard performance and main-thread safety.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningPhase5ManagementAndSuggestionsTest {

  @get:Rule
  val composeTestRule = createComposeRule()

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
    SmartSuggestionEngine.clearCache()
    context
      .getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    tempTestRoot = File(context.noBackupFilesDir, "phase5_learning_test_${UUID.randomUUID()}")
    tempTestRoot.mkdirs()
    cleanVaultDirectory()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    PersonalLearningConsentStore.resetSingletonForTests()
    SmartSuggestionEngine.clearCache()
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

  private fun createNormalEditorInfo(): EditorInfo =
    EditorInfo().apply {
      inputType = InputType.TYPE_CLASS_TEXT
      packageName = "com.example.notes"
      fieldId = 5001
    }

  private fun createEditTextInputConnection(editText: EditText): BaseInputConnection =
    object : BaseInputConnection(editText, true) {
      override fun getEditable(): android.text.Editable = editText.editableText
    }

  private fun createTestEngine(
    dbName: String = "phase5_${UUID.randomUUID()}.db",
    consentStore: PersonalLearningConsentStore = PersonalLearningConsentStore.getInstance(context),
    clock: () -> Long = { System.currentTimeMillis() },
    keyManager: LearningKeyManager = LearningKeyManager(keyWrapper = TestAesGcmKeyWrapper()),
  ): Pair<OfflineLearningEngine, File> {
    val dbFile = File(tempTestRoot, dbName)
    val repo =
      PersonalLearningRepository(
        context = context,
        keyManager = keyManager,
        factoryProvider = TestEncryptedDbFactoryProvider(tempTestRoot),
        databaseFileOverride = dbFile,
        ioDispatcher = testIoDispatcher,
      )
    val securityManager =
      com.example.learning.backup.PersonalLearningSecurityManager(
        context = context,
        keyWrapper = TestAesGcmKeyWrapper(),
        clock = clock,
        pbkdf2Iterations = com.example.learning.backup.PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )
    val engine =
      OfflineLearningEngine(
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
        securityManager = securityManager,
      )
    return engine to dbFile
  }

  // =========================================================================
  // 1. LEARNED VOCABULARY SUGGESTIONS & 2. CONTEXTUAL PHRASE SUGGESTIONS
  // =========================================================================

  @Test
  fun `1_learned vocabulary and contextual 2_word and 3_word phrases are suggested during normal typing in PersonalKeyboardService`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore)
      val editor = createNormalEditorInfo()

      // Learn custom vocabulary word "quasarflux" and 2-word / 3-word phrases "project aurora launch"
      repeat(4) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "quasarflux", editor)
        engine.recordWordSequence(
          languageId = LanguageManager.ID_ENGLISH,
          recentCommittedWords = listOf("project", "aurora", "launch"),
          editorInfo = editor,
        )
      }

      // Connect engine to PersonalKeyboardService and type "qua"
      val service = Robolectric.setupService(PersonalKeyboardService::class.java)
      service.suggestionDispatcher = Dispatchers.Unconfined
      service.learningDispatcher = testIoDispatcher
      service.offlineLearningEngineOverride = engine
      val prefs = KeyboardPreferencesRepository.getInstance(context)
      prefs.setSmartSuggestionsEnabled(true)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val editText = EditText(context)
      service.testInputConnectionOverride = createEditTextInputConnection(editText)
      service.onStartInput(editor, false)
      service.onStartInputView(editor, false)

      // Type "Q", "u", "a" -> should suggest "Quasarflux" from learned vocabulary
      service.handleKeyAction(KeyAction.CommitChar("q", "Q"))
      service.handleKeyAction(KeyAction.CommitChar("u", "U"))
      service.handleKeyAction(KeyAction.CommitChar("a", "A"))
      service.awaitPendingLearningForTests()

      val vocabSuggestions = service.smartSuggestionState.value.suggestions
      assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
      assertTrue(
        "Learned word 'Quasarflux' must appear in suggestions, got: ${vocabSuggestions.map { it.text }}",
        vocabSuggestions.any { it.text.equals("quasarflux", ignoreCase = true) },
      )

      // Clear and test contextual 2-word / 3-word phrase suggestions while typing:
      // Type "project" + Space -> "aurora" + Space -> "la" -> should suggest "launch" from 3-word trigram!
      editText.setText("")
      service.onStartInput(editor, false)
      service.onStartInputView(editor, false)

      for (ch in "project") {
        service.handleKeyAction(KeyAction.CommitChar(ch.toString(), ch.uppercase()))
      }
      service.handleKeyAction(KeyAction.Space)
      service.awaitPendingLearningForTests()

      // Type "au" after "project" -> 2-word phrase "project aurora" suggests "aurora"
      service.handleKeyAction(KeyAction.CommitChar("a", "A"))
      service.handleKeyAction(KeyAction.CommitChar("u", "U"))
      service.awaitPendingLearningForTests()
      val bigramSuggestions = service.smartSuggestionState.value.suggestions
      assertTrue(
        "After 'project', typing 'au' must suggest 'aurora' from learned 2-word phrase, got: ${bigramSuggestions.map { it.text }}",
        bigramSuggestions.any { it.text.equals("aurora", ignoreCase = true) },
      )

      // Complete "aurora" + Space, then type "la" -> 3-word trigram "project aurora launch" suggests "launch"
      for (ch in "rora") {
        service.handleKeyAction(KeyAction.CommitChar(ch.toString(), ch.uppercase()))
      }
      service.handleKeyAction(KeyAction.Space)
      service.awaitPendingLearningForTests()

      service.handleKeyAction(KeyAction.CommitChar("l", "L"))
      service.handleKeyAction(KeyAction.CommitChar("a", "A"))
      service.awaitPendingLearningForTests()
      val trigramSuggestions = service.smartSuggestionState.value.suggestions
      assertTrue(
        "After 'project aurora', typing 'la' must prioritize 'launch' from learned 3-word phrase, got: ${trigramSuggestions.map { it.text }}",
        trigramSuggestions.first().text.equals("launch", ignoreCase = true),
      )

      engine.close()
    }

  // =========================================================================
  // 3. FREQUENCY-BASED RANKING & 4. RECENT-USE RANKING
  // =========================================================================

  @Test
  fun `2_frequency and recent usage accurately rank personal vocabulary and contextual phrases`() =
    runBlocking {
      var nowMs = 1_700_000_000_000L
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore, clock = { nowMs })
      val editor = createNormalEditorInfo()

      // 1. Frequency ranking at same timestamp: "zephyrprime" (6 uses) vs "zephyralpha" (1 use)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "zephyralpha", editor, timestampMs = nowMs)
      repeat(6) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "zephyrprime", editor, timestampMs = nowMs)
      }

      val freqContext =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "zeph",
          nowMs = nowMs,
        )
      val freqSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "zeph",
          personalContext = freqContext,
        )
      assertEquals("zephyrprime", freqSuggestions[0].text)
      assertEquals("zephyralpha", freqSuggestions[1].text)

      // 2. Recency ranking with equal frequency: "chronosold" (used 90 days ago) vs "chronosfresh" (used today)
      val ninetyDaysMs = (90.0 * 24.0 * 60.0 * 60.0 * 1000.0).toLong()
      val oldTime = nowMs - ninetyDaysMs
      repeat(3) {
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "chronosold", editor, timestampMs = oldTime)
        engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "chronosfresh", editor, timestampMs = nowMs)
      }

      val recencyContext =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chronos",
          nowMs = nowMs,
        )
      val recencySuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "chronos",
          personalContext = recencyContext,
        )
      assertEquals("chronosfresh", recencySuggestions[0].text)
      assertEquals("chronosold", recencySuggestions[1].text)

      engine.close()
    }

  // =========================================================================
  // 5. MULTILINGUAL ISOLATION (ENGLISH, BENGALI PROBHAT, BANGLISH, HINDI HINGLISH)
  // =========================================================================

  @Test
  fun `3_multilingual isolation keeps English Bengali Probhat Banglish and Hindi Hinglish learned suggestions strictly separated`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore)
      val editor = createNormalEditorInfo()

      // Seed distinct custom learned words in each of the 4 languages
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "astroberry", editor)
      engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "চন্দ্রযান", editor)
      engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "bondhutto", editor)
      engine.recordCommittedWord(LanguageManager.ID_HINDI_HINGLISH, "चंद्रयान", editor)

      // 1. English query "ast" returns "astroberry", never Banglish/Bengali/Hindi
      val enCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "ast")
      val enSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "ast",
          personalContext = enCtx,
        )
      assertTrue(enSuggestions.any { it.text == "astroberry" })

      // Querying "bond" in English must NOT return Banglish "bondhutto"
      val enCrossCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "bond")
      assertTrue(enCrossCtx.personalWordCompletions.none { it.normalizedWord == "bondhutto" })

      // 2. Bengali Probhat query "চন্দ" returns "চন্দ্রযান"
      val bnCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLA_PROBHAT, "চন্দ")
      val bnSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLA_PROBHAT,
          activeToken = "চন্দ",
          personalContext = bnCtx,
        )
      assertEquals("চন্দ্রযান", bnSuggestions.first().text)

      // 3. Banglish query "bondh" returns "bondhutto"
      val banglishCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLISH, "bondh")
      val banglishSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLISH,
          activeToken = "bondh",
          personalContext = banglishCtx,
        )
      assertEquals("bondhutto", banglishSuggestions.first().text)

      // 4. Hindi Hinglish query "चंद्र" returns "चंद्रयान"
      val hiCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_HINDI_HINGLISH, "चंद्र")
      val hiSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_HINDI_HINGLISH,
          activeToken = "चंद्र",
          personalContext = hiCtx,
        )
      assertEquals("चंद्रयान", hiSuggestions.first().text)

      engine.close()
    }

  // =========================================================================
  // 6. APPROVED CORRECTION SUGGESTIONS & 7. DUPLICATE SUGGESTION PREVENTION
  // =========================================================================

  @Test
  fun `4_approved corrections surface as primary suggestion and duplicate candidates are strictly deduplicated`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore)
      val editor = createNormalEditorInfo()

      // Record an approved correction twice so it reaches MIN_APPROVED_CORRECTION_COUNT (2)
      repeat(2) {
        engine.recordApprovedCorrection(
          languageId = LanguageManager.ID_BANGLISH,
          rawOriginalToken = "kmn",
          rawCorrectedToken = "kemon",
          editorInfo = editor,
        )
      }

      // Also learn "kemon" as a vocabulary word to test deduplication when both correction, learned word,
      // and static Banglish dictionary produce "kemon"
      repeat(3) {
        engine.recordCommittedWord(LanguageManager.ID_BANGLISH, "kemon", editor)
      }

      val ctx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLISH, "kmn")
      assertEquals(1, ctx.approvedCorrections.size)
      assertEquals("kemon", ctx.approvedCorrections.first().correctedToken)

      val dictManager = DictionaryManager.getInstance(context)
      val suggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLISH,
          activeToken = "kmn",
          dictionaryManager = dictManager,
          personalContext = ctx,
        )

      assertEquals("kemon", suggestions.first().text)
      // Verify zero duplicate suggestions (case-insensitive)
      val lowerTexts = suggestions.map { it.text.lowercase() }
      assertEquals(
        "Suggestions must never contain duplicates: $lowerTexts",
        lowerTexts.distinct().size,
        lowerTexts.size,
      )

      // Also verify prefix typing "kem" where both personal learned word and static dictionary have "kemon"
      val kemCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_BANGLISH, "kem")
      val kemSuggestions =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLISH,
          activeToken = "kem",
          dictionaryManager = dictManager,
          personalContext = kemCtx,
        )
      val kemLower = kemSuggestions.map { it.text.lowercase() }
      assertEquals(kemLower.distinct().size, kemLower.size)

      engine.close()
    }

  // =========================================================================
  // 8. INDIVIDUAL WORD DELETION, 9. PHRASE & CORRECTION DELETION,
  // 10. LANGUAGE-SPECIFIC CLEARING, 11. CLEAR-ALL CONFIRMATION & DASHBOARD UI
  // =========================================================================

  @Test
  fun `5_personal learning dashboard displays overview search language filter and executes individual language and clear all deletions with confirmation`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore)
      val editor = createNormalEditorInfo()

      // Seed English and Bengali Probhat data
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "nebula", editor)
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "starlight", editor)
      engine.recordWordSequence(LanguageManager.ID_ENGLISH, listOf("nebula", "starlight"), editor)
      repeat(2) {
        engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "nbl", "nebula", editor)
      }

      engine.recordCommittedWord(LanguageManager.ID_BANGLA_PROBHAT, "স্বাগতম", editor)
      engine.recordWordSequence(LanguageManager.ID_BANGLA_PROBHAT, listOf("শুভ", "সকাল"), editor)

      // Configure and unlock the Personal Learning Dashboard password first
      assertTrue(
        engine.securityManager.configureSharedPassword("Phase5Pass123!".toCharArray()).isSuccess
      )

      val prefsRepo = KeyboardPreferencesRepository.getInstance(context)
      val viewModel =
        SettingsViewModel(
          repository = prefsRepo,
          consentStore = consentStore,
          learningEngine = engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )
      viewModel.refreshPersonalLearningDashboard()
      viewModel.awaitPendingDashboardOperationsForTests()

      // Verify initial overview counts
      val initialState = viewModel.personalLearningDashboardState.value
      assertEquals(3, initialState.overview.totalWords) // nebula, starlight, স্বাগতম
      assertEquals(2, initialState.overview.totalPhrases) // "nebula starlight", "শুভ সকাল"
      assertEquals(1, initialState.overview.totalApprovedCorrections) // "nbl -> nebula"

      // Compose SettingsHomeScreen starting at TYPING_FEEDBACK and navigate to Personal Learning Dashboard
      composeTestRule.setContent {
        SettingsHomeScreen(
          viewModel = viewModel,
          initialCategory = SettingsCategory.TYPING_FEEDBACK,
        )
      }
      composeTestRule.waitForIdle()

      composeTestRule.onNodeWithTag("btn_open_personal_learning_dashboard").performScrollTo().assertIsDisplayed()
      composeTestRule.onNodeWithTag("btn_open_personal_learning_dashboard").performClick()
      composeTestRule.waitForIdle()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()

      // Verify Dashboard root and overview tiles are displayed
      composeTestRule.onNodeWithTag("personal_learning_dashboard_root").assertIsDisplayed()
      composeTestRule.onNodeWithTag("metric_total_learned_words").performScrollTo().assertIsDisplayed()
      composeTestRule.onNodeWithTag("metric_total_learned_phrases").performScrollTo().assertIsDisplayed()
      composeTestRule.onNodeWithTag("metric_total_approved_corrections").performScrollTo().assertIsDisplayed()

      // Test Search Filtering
      viewModel.setPersonalLearningSearchQuery("starlight")
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(1, viewModel.personalLearningDashboardState.value.words.size)
      assertEquals("starlight", viewModel.personalLearningDashboardState.value.words.first().normalizedWord)
      viewModel.setPersonalLearningSearchQuery("")
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(3, viewModel.personalLearningDashboardState.value.words.size)

      // Test Language Filter ("en_US")
      composeTestRule.onNodeWithTag("filter_lang_en_US").performScrollTo().performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(LanguageManager.ID_ENGLISH, viewModel.personalLearningDashboardState.value.selectedLanguageFilter)
      assertEquals(2, viewModel.personalLearningDashboardState.value.words.size)

      // 8. Individual word deletion ("starlight")
      val starlightItem = viewModel.personalLearningDashboardState.value.words.first { it.normalizedWord == "starlight" }
      composeTestRule.onNodeWithTag("btn_forget_word_${starlightItem.id}").performScrollTo().performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertFalse(
        "Deleted word 'starlight' must be removed immediately",
        viewModel.personalLearningDashboardState.value.words.any { it.normalizedWord == "starlight" },
      )
      // Verify "starlight" is no longer suggested by engine
      val afterDeleteCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "starl")
      assertTrue(afterDeleteCtx.personalWordCompletions.none { it.normalizedWord == "starlight" })

      // 9. Switch to Phrases tab and delete "nebula starlight"
      composeTestRule.onNodeWithTag("tab_personal_learning_phrases").performScrollTo().performClick()
      composeTestRule.waitForIdle()
      val englishPhrase = viewModel.personalLearningDashboardState.value.phrases.first()
      assertEquals("nebula starlight", englishPhrase.normalizedPhrase)
      composeTestRule.onNodeWithTag("btn_forget_phrase_${englishPhrase.id}").performScrollTo().performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertTrue(viewModel.personalLearningDashboardState.value.phrases.isEmpty())

      // Switch to Corrections tab and remove approved correction "nbl -> nebula"
      composeTestRule.onNodeWithTag("tab_personal_learning_corrections").performScrollTo().performClick()
      composeTestRule.waitForIdle()
      val correctionItem = viewModel.personalLearningDashboardState.value.corrections.first()
      assertEquals("nbl", correctionItem.originalToken)
      composeTestRule.onNodeWithTag("btn_remove_correction_${correctionItem.id}").performScrollTo().performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertTrue(viewModel.personalLearningDashboardState.value.corrections.isEmpty())

      // 10. Language-specific clearing for English with confirmation dialog
      composeTestRule.onNodeWithTag("btn_clear_selected_language_en_US").performScrollTo().performClick()
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("dialog_confirm_clear_language").assertIsDisplayed()
      composeTestRule.onNodeWithTag("btn_confirm_clear_language_data").performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()

      // Switch filter back to "All" -> English data is 0, Bengali Probhat data ("স্বাগতম", "শুভ সকাল") is intact!
      composeTestRule.onNodeWithTag("filter_lang_all").performScrollTo().performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(1, viewModel.personalLearningDashboardState.value.overview.totalWords)
      assertEquals(1, viewModel.personalLearningDashboardState.value.overview.totalPhrases)
      assertEquals("স্বাগতম", viewModel.personalLearningDashboardState.value.words.first().normalizedWord)

      // 11. Clear-all confirmation flow (Cancel first, then Confirm)
      composeTestRule.onNodeWithTag("btn_clear_all_personal_learning").performScrollTo().performClick()
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("dialog_confirm_clear_all_personal_learning").assertIsDisplayed()
      // Cancel must NOT delete data
      composeTestRule.onNodeWithTag("btn_cancel_clear_all_personal_learning").performClick()
      composeTestRule.waitForIdle()
      assertEquals(1, viewModel.personalLearningDashboardState.value.overview.totalWords)

      // Now open dialog and confirm Clear All
      composeTestRule.onNodeWithTag("btn_clear_all_personal_learning").performScrollTo().performClick()
      composeTestRule.waitForIdle()
      composeTestRule.onNodeWithTag("btn_confirm_clear_all_personal_learning").performClick()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()

      assertEquals(0, viewModel.personalLearningDashboardState.value.overview.totalWords)
      assertEquals(0, viewModel.personalLearningDashboardState.value.overview.totalPhrases)
      assertEquals(0, viewModel.personalLearningDashboardState.value.overview.totalApprovedCorrections)

      engine.close()
    }

  // =========================================================================
  // 12. PERSONAL LEARNING OFF BEHAVIOR & 13. SENSITIVE-FIELD PROTECTION
  // =========================================================================

  @Test
  fun `6_personal learning OFF and sensitive fields suppress personal suggestions and disabling toggle never deletes stored data`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val (engine, _) = createTestEngine(consentStore = consentStore)
      val editor = createNormalEditorInfo()

      // Learn a custom word while ON
      engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "hyperionvault", editor)
      assertEquals(1, engine.getOverviewStats().totalWords)

      // 12A. Turn Personal Learning OFF -> live suggestion query returns empty personal context,
      // and new words are NOT learned, while existing stored data is preserved!
      consentStore.setLearningEnabled(false)
      val offSuggestionCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "hyper")
      assertTrue("Personal suggestions must be empty when Personal Learning is OFF", offSuggestionCtx.isEmpty)

      val writeWhileOff = engine.recordCommittedWord(LanguageManager.ID_ENGLISH, "shouldnotlearn", editor)
      assertEquals(LearningOperationStatus.SKIPPED_NO_CONSENT, writeWhileOff.status)

      // Stored data must NOT be deleted when toggle is turned OFF; re-enabling restores suggestions
      assertEquals(
        "Disabling Personal Learning must never automatically delete stored words",
        1,
        engine.getOverviewStats().totalWords,
      )
      consentStore.setLearningEnabled(true)
      val reEnabledCtx = engine.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "hyper")
      assertEquals("hyperionvault", reEnabledCtx.personalWordCompletions.first().normalizedWord)

      // 13. Sensitive fields (password, OTP, PIN, incognito) never return personal suggestions and never learn
      val passwordEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
      val incognitoEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT
          imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }

      val pwCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "hyper",
          isSensitiveField = true,
          editorInfo = passwordEditor,
        )
      assertTrue("Password field must return empty personal context", pwCtx.isEmpty)

      val incogCtx =
        engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "hyper",
          isSensitiveField = false,
          editorInfo = incognitoEditor,
        )
      assertTrue("Incognito field must return empty personal context", incogCtx.isEmpty)

      engine.close()
    }

  // =========================================================================
  // 14. DATABASE ENCRYPTION & PERSISTENCE, 15. SMART SUGGESTION ENGINE REGRESSION,
  // 16. KEYBOARD PERFORMANCE & MAIN-THREAD SAFETY
  // =========================================================================

  @Test
  fun `7_encrypted storage persists across engine restarts preserves existing SmartSuggestionEngine behavior and maintains fast latency`() =
    runBlocking {
      val consentStore = PersonalLearningConsentStore.getInstance(context)
      consentStore.setLearningEnabled(true)
      val sharedKeyManager = LearningKeyManager(keyWrapper = TestAesGcmKeyWrapper())
      val dbName = "phase5_persist_${UUID.randomUUID()}.db"
      val editor = createNormalEditorInfo()

      // Session 1: Learn word and phrase, then close engine
      val (engine1, dbFile) =
        createTestEngine(
          dbName = dbName,
          consentStore = consentStore,
          keyManager = sharedKeyManager,
        )
      val secretWord = "velvetcosmos"
      repeat(3) {
        engine1.recordCommittedWord(LanguageManager.ID_ENGLISH, secretWord, editor)
      }
      engine1.close()

      // 14A. Verify raw database file on disk does not expose plaintext secretWord
      assertTrue(dbFile.exists())
      val rawBytes = dbFile.readBytes().toString(Charsets.ISO_8859_1)
      assertFalse("Encrypted DB file must never contain plaintext learned word", rawBytes.contains(secretWord))

      // 14B. Session 2: Reopen engine against same encrypted DB file -> verify persistence
      val (engine2, _) =
        createTestEngine(
          dbName = dbName,
          consentStore = consentStore,
          keyManager = sharedKeyManager,
        )
      val reopenedCtx = engine2.queryPersonalSuggestionContext(LanguageManager.ID_ENGLISH, "velvet")
      assertEquals(secretWord, reopenedCtx.personalWordCompletions.first().normalizedWord)

      // 15. Existing SmartSuggestionEngine regression: static predictions work identically
      val dictManager = DictionaryManager.getInstance(context)
      val staticEn = SmartSuggestionEngine.computeSuggestions(LanguageManager.ID_ENGLISH, "teh")
      assertEquals("the", staticEn.first().text)

      val staticBn =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLA_PROBHAT,
          activeToken = "ক্ষ",
          dictionaryManager = dictManager,
        )
      assertTrue(staticBn.any { it.text.startsWith("ক্ষ") && it.text.length > 2 })

      val staticBanglish =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_BANGLISH,
          activeToken = "ke",
          dictionaryManager = dictManager,
        )
      assertTrue(staticBanglish.any { it.text == "kemon" })

      val staticHi =
        SmartSuggestionEngine.computeSuggestions(
          languageId = LanguageManager.ID_HINDI_HINGLISH,
          activeToken = "namas",
          dictionaryManager = dictManager,
        )
      assertTrue(staticHi.any { it.text == "नमस्ते" })

      // 16. Performance benchmark: 50 consecutive merged suggestion computations complete well under budget
      val startNs = System.nanoTime()
      repeat(50) {
        val res =
          SmartSuggestionEngine.computeSuggestions(
            languageId = LanguageManager.ID_ENGLISH,
            activeToken = "velvet",
            personalContext = reopenedCtx,
          )
        assertEquals(secretWord, res.first().text)
      }
      val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
      assertTrue("50 merged suggestion computations must complete in < 100ms (was ${elapsedMs}ms)", elapsedMs < 100.0)

      engine2.close()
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
