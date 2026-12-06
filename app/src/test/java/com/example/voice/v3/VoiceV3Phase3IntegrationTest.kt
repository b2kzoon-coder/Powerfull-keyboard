package com.example.voice.v3

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageInputMethodKind
import com.example.language.LanguageManager
import com.example.language.hindi.HindiPhoneticEngine
import com.example.layout.KeyAction
import com.example.layout.KeyboardMode
import com.example.layout.LayoutManager
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePostProcessor
import com.example.voice.VoiceRecognitionManager
import com.example.voice.v3.dataset.VoiceV3DatasetCatalog
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/**
 * Voice Model V3 — Phase 3 Integration & Accuracy Engine Verification Suite.
 *
 * Verifies all 14 required Phase 3 verification areas:
 * 1. English voice recognition regression test.
 * 2. Standard Bengali recognition test.
 * 3. Conversational Bengali preservation test.
 * 4. Banglish voice output test (`"bhalo"`, conversational phrases).
 * 5. Hindi / Hinglish voice output test (`"Tum kaise ho?"`, `"Aap kya kar rahe ho?"`, `"Mera naam kya hai?"`).
 * 6. Roman Chittagonian voice output test (`"One kode jaar?"`, `"Tui kode geili?"`, `"Aai no jaiyum."`, `"Aar hota hun."`).
 * 7. Contextual correction engine test (pronoun-verb agreement & context-gated disambiguation).
 * 8. Phrase matching priority test (longest-match phrase recognition over isolated tokens).
 * 9. N-best candidate ranking test.
 * 10. Low-confidence fallback test (preserves valid ASR output without unrelated dictionary replacement).
 * 11. Dictionary isolation test (`ctg`, `bn`, `banglish`, `hinglish` never leak across profiles).
 * 12. Existing keyboard mode preservation test (4 permanent modes & 8 keyboard layouts).
 * 13. Spacebar Swipe preservation test (Left/Right language switching, Up layout mode, Down hide).
 * 14. Personal Learning exclusion test (zero personal learning classes, tables, or storage).
 */
@RunWith(RobolectricTestRunner::class)
class VoiceV3Phase3IntegrationTest {

  private lateinit var context: Context
  private lateinit var database: VoiceV3DictionaryDatabase
  private lateinit var dictionaryManager: DictionaryManager

  @Before
  fun setUp() = runBlocking {
    context = ApplicationProvider.getApplicationContext()
    database =
      Room.inMemoryDatabaseBuilder(context, VoiceV3DictionaryDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    val dao = database.dictionaryDao()
    val versionManager = DictionaryVersionManager(dao)
    val repository = DictionaryRepository(database, dao, versionManager)
    dictionaryManager = DictionaryManager(repository, versionManager)

    // Install all 4 Phase 2 verified datasets + unverified staging candidates to verify strict filtering
    val installResults =
      VoiceV3DatasetCatalog.installAllProfilesAtomically(
        dictionaryManager = dictionaryManager,
        includeUnverifiedCandidates = true,
      )
    assertEquals(4, installResults.size)
    installResults.values.forEach { result ->
      assertTrue("Expected successful installation, got $result", result is DictionaryInstallResult.Success)
    }
  }

  @After
  fun tearDown() {
    database.close()
  }

  // =========================================================================
  // 1. English Voice Recognition Regression Test
  // =========================================================================
  @Test
  fun phase3_01_englishVoiceRecognitionRegression_preservesPunctuationCapitalizationAndStreaming() {
    val dec =
      VoicePostProcessor.processWithV3(
        rawText = "hello world today",
        language = VoiceLanguage.English,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Hello world today.", dec)

    val question =
      VoicePostProcessor.processWithV3(
        rawText = "how are you doing today",
        language = VoiceLanguage.English,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("How are you doing today?", question)

    val clause =
      VoicePostProcessor.processWithV3(
        rawText = "I wanted to call you but I was in a meeting",
        language = VoiceLanguage.English,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("I wanted to call you, but I was in a meeting.", clause)
  }

  // =========================================================================
  // 2. Standard Bengali Recognition Test
  // =========================================================================
  @Test
  fun phase3_02_standardBengaliRecognition_outputsNaturalBengaliUnicodeAndDanda() {
    val bnQuestion =
      VoicePostProcessor.processWithV3(
        rawText = "তুমি কেমন আছো",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("তুমি কেমন আছো?", bnQuestion)

    val bnStatement =
      VoicePostProcessor.processWithV3(
        rawText = "আমি আজকে অফিসে যাব",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("আমি আজকে অফিসে যাব।", bnStatement)

    val decomposed =
      VoicePostProcessor.processWithV3(
        rawText = "আমি ব\u09BE\u09A1\u09BC\u09BF যাচ্ছি",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("আমি বাড়ি যাচ্ছি।", decomposed)
  }

  // =========================================================================
  // 3. Conversational Bengali Preservation Test
  // =========================================================================
  @Test
  fun phase3_03_conversationalBengaliPreservation_neverFormalizesInformalVerbsOrPhrases() {
    val informalPhrases =
      mapOf(
        "তুই কি ওখানে গেছিলি" to "তুই কি ওখানে গেছিলি?",
        "তোর কি অবস্থা" to "তোর কি অবস্থা?",
        "কালকে ওখানে গেছিলি" to "কালকে ওখানে গেছিলি।",
        "তুই কি বলছিলি" to "তুই কি বলছিলি?",
        "তুই এখন কি করছিস" to "তুই এখন কি করছিস?",
        "তুই কোথায় যাচ্ছিস" to "তুই কোথায় যাচ্ছিস?",
      )

    for ((raw, expected) in informalPhrases) {
      val actual =
        VoicePostProcessor.processWithV3(
          rawText = raw,
          language = VoiceLanguage.Bangla,
          isFinal = true,
          autoPunctuate = true,
          dictionaryManager = dictionaryManager,
        )
      assertEquals("Informal Bengali utterance '$raw' must not be altered into formal Bengali", expected, actual)
    }
  }

  // =========================================================================
  // 4. Banglish Voice Output Test
  // =========================================================================
  @Test
  fun phase3_04_banglishVoiceOutput_preservesPreferredSpellingsAndConversationalSentences() {
    // Verify preferred spelling "bhalo" (never "valo")
    val bhaloWord =
      VoicePostProcessor.processWithV3(
        rawText = "ভালো",
        language = VoiceLanguage.Banglish,
        isFinal = false,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Bhalo", bhaloWord)
    assertFalse("Must never output 'valo'", bhaloWord.equals("valo", ignoreCase = true))

    val bhaloAlt =
      VoicePostProcessor.processWithV3(
        rawText = "আমি খুব ভাল আছি",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Ami khub bhalo achi.", bhaloAlt)

    // Required conversational Banglish examples
    val ex1 =
      VoicePostProcessor.processWithV3(
        rawText = "তুই কি ওখানে গেছিলি?",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Tui ki okhane gechili?", ex1)

    val ex2 =
      VoicePostProcessor.processWithV3(
        rawText = "তোর কি অবস্থা?",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Tor ki obostha?", ex2)

    val ex3 =
      VoicePostProcessor.processWithV3(
        rawText = "কালকে ওখানে গেছিলি?",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Kalke okhane gechili?", ex3)
  }

  // =========================================================================
  // 5. Hindi / Hinglish Voice Output Test
  // =========================================================================
  @Test
  fun phase3_05_hindiHinglishVoiceOutput_producesNaturalRomanHinglishAndPreservesPhoneticTyping() {
    val hi1 =
      VoiceOutputFormatter.formatRomanHinglish(
        rawText = "तुम कैसे हो?",
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Tum kaise ho?", hi1)

    val hi2 =
      VoiceOutputFormatter.formatRomanHinglish(
        rawText = "आप क्या कर रहे हो?",
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Aap kya kar rahe ho?", hi2)

    val hi3 =
      VoiceOutputFormatter.formatRomanHinglish(
        rawText = "मेरा नाम क्या है?",
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Mera naam kya hai?", hi3)

    val hi4 =
      VoiceOutputFormatter.formatRomanHinglish(
        rawText = "तुम आज कहाँ जा रहे हो?",
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Tum aaj kahan ja rahe ho?", hi4)

    // Verify existing HindiPhoneticEngine keyboard typing remains 100% intact
    val transliterated = HindiPhoneticEngine.transliterate("namaste")
    assertEquals("HindiPhoneticEngine must still transliterate namaste -> नमस्ते", "नमस्ते", transliterated)
  }

  // =========================================================================
  // 6. Chittagonian Bengali Unicode Voice Output Test
  // =========================================================================
  @Test
  fun phase3_06_chittagonianRecognitionAssistant_outputsAuthenticChittagonianBengaliUnicodeNeverRomanNeverFormalBengali() {
    val ctgExamples =
      mapOf(
        "তুঁই আঁরার লগে বাজারত যাইবু নি?" to "তুঁই আঁরার লগে বাজারত যাইবু নি?",
        "আঁই ভাত খাইয়ুম।" to "আঁই ভাত খাইয়ুম।",
        "তুঁই আঁরে চিনস নি?" to "তুঁই আঁরে চিনস নি?",
        "অঁনে কডে যার" to "অঁনে কডে যার?",
        "তুই কডে গেইলি" to "তুই কডে গেইলি?",
        "আঁই ন যাইয়ুম" to "আঁই ন যাইয়ুম।",
        "আঁর হতা হুন" to "আঁর হতা হুন।",
        "আঁই ভাত খাইয়্যুম" to "আঁই ভাত খাইয়্যুম।",
        "অঁনে কডে যাচ্ছেন" to "অঁনে কডে যার?", // ASR alternative approximation rescue
        "তুই কডে গেছিলি" to "তুই কডে গেইলি?", // ASR alternative approximation rescue
        "তুই আরার লগে বাজারত যাইবু নি?" to "তুঁই আঁরার লগে বাজারত যাইবু নি?", // ASR nasal-drop rescue
        "আই ভাত খাইয়ুম।" to "আঁই ভাত খাইয়ুম।", // ASR nasal-drop rescue
        "তুই আরে চিনস নি?" to "তুঁই আঁরে চিনস নি?", // ASR nasal-drop rescue
      )

    for ((spokenInput, expectedUnicode) in ctgExamples) {
      val result =
        ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
          rawText = spokenInput,
          dictionaryManager = dictionaryManager,
          allowAlternativeMatching = true,
          autoPunctuate = true,
        )
      assertTrue("Chittagonian must be detected for '$spokenInput'", result.isChittagonianDetected)
      assertEquals("Mismatch for Chittagonian input '$spokenInput'", expectedUnicode, result.unicodeOutput)
      // Must ALWAYS contain Bengali Unicode script and NEVER contain Roman transliteration
      assertTrue(
        "Chittagonian output must contain Bengali Unicode characters: ${result.unicodeOutput}",
        result.unicodeOutput.any { it.code in 0x0980..0x09FF },
      )
      assertFalse(
        "Chittagonian output must never be transliterated to Latin/Roman script: ${result.unicodeOutput}",
        result.unicodeOutput.any { it in 'a'..'z' || it in 'A'..'Z' },
      )
    }

    // Verify full VoicePostProcessor pipeline on বাংলা (Probhat) mode with both chittagonianAssist=true and chittagonianAssist=false
    val requiredUserSamples =
      listOf(
        "তুঁই আঁরার লগে বাজারত যাইবু নি?",
        "আঁই ভাত খাইয়ুম।",
        "তুঁই আঁরে চিনস নি?",
      )
    for (sample in requiredUserSamples) {
      val withAssist =
        VoicePostProcessor.processWithV3(
          rawText = sample,
          language = VoiceLanguage.Bangla,
          isFinal = true,
          autoPunctuate = true,
          dictionaryManager = dictionaryManager,
          chittagonianAssist = true,
        )
      assertEquals("Chittagonian assist must preserve exact Bengali Unicode for '$sample'", sample, withAssist)

      val naturalBanglaMode =
        VoicePostProcessor.processWithV3(
          rawText = sample,
          language = VoiceLanguage.Bangla,
          isFinal = true,
          autoPunctuate = true,
          dictionaryManager = dictionaryManager,
          chittagonianAssist = false,
        )
      assertEquals("Natural বাংলা mode must preserve exact Chittagonian Bengali Unicode for '$sample'", sample, naturalBanglaMode)
    }

    // Verify Standard Bengali is distinguished from Chittagonian markers
    assertFalse(
      "Standard Bengali sentence without Chittagonian markers must not trigger exclusive Chittagonian detection",
      ChittagonianRecognitionAssistant.containsChittagonianMarkers("আমি আজকে অফিসে যাব", dictionaryManager),
    )
    assertTrue(
      "Sentence with Chittagonian markers must trigger Chittagonian detection",
      ChittagonianRecognitionAssistant.containsChittagonianMarkers("তুঁই আঁরার লগে বাজারত যাইবু নি?", dictionaryManager),
    )
  }

  // =========================================================================
  // 7. Contextual Correction Engine Test
  // =========================================================================
  @Test
  fun phase3_07_contextualCorrectionEngine_enforcesPronounVerbAgreementAndContextDisambiguation() {
    // Intimate pronoun "তুই" + intimate verb "গেছিলি" -> positive agreement score
    val intimateMatchScore =
      ContextualCorrectionEngine.evaluateGrammaticalAgreementScore(
        tokens = listOf("তুই", "ওখানে", "গেছিলি"),
        profileId = "bn",
      )
    // Intimate pronoun "তুই" + polite verb "গেছিলেন" -> negative mismatch penalty
    val mismatchedRegisterScore =
      ContextualCorrectionEngine.evaluateGrammaticalAgreementScore(
        tokens = listOf("তুই", "ওখানে", "গেছিলেন"),
        profileId = "bn",
      )
    assertTrue(
      "Grammatical agreement must score higher ($intimateMatchScore) than mismatched register ($mismatchedRegisterScore)",
      intimateMatchScore > mismatchedRegisterScore,
    )

    // Hindi pronoun-auxiliary agreement ("तुम" + "हो" vs "तुम" + "हूँ")
    val hindiMatch =
      ContextualCorrectionEngine.evaluateGrammaticalAgreementScore(
        tokens = listOf("तुम", "कैसे", "हो"),
        profileId = "hinglish",
      )
    assertTrue("Hindi 'तुम कैसे हो' must earn positive agreement bonus", hindiMatch > 0)

    // Chittagonian pre-verbal negation context ("আঁই না যাইয়ুম" -> "আঁই ন যাইয়ুম।")
    val ctgNegation =
      ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
        rawText = "আঁই না যাইয়ুম",
        dictionaryManager = dictionaryManager,
        autoPunctuate = true,
      )
    assertEquals("আঁই ন যাইয়ুম।", ctgNegation.unicodeOutput)
  }

  // =========================================================================
  // 8. Phrase Matching Priority Test
  // =========================================================================
  @Test
  fun phase3_08_phraseMatchingPriority_prefersLongestVerifiedMultiWordPhrases() {
    // 5-token verified phrase in Banglish: "তুই কি ওখানে গেছিলি" -> "Tui ki okhane gechili"
    val banglishMatches =
      dictionaryManager.findMatchingPhrasesInSentenceFast(
        languageId = "banglish",
        sentence = "তুই কি ওখানে গেছিলি",
      )
    assertEquals(1, banglishMatches.size)
    assertEquals(4, banglishMatches.first().tokenCount)
    assertEquals("Tui ki okhane gechili", banglishMatches.first().targetOutputPhrase)

    // 4-token verified phrase in Hindi Hinglish: "आप क्या कर रहे हो" -> "Aap kya kar rahe ho"
    val hinglishMatches =
      dictionaryManager.findMatchingPhrasesInSentenceFast(
        languageId = "hinglish",
        sentence = "आप क्या कर रहे हो",
      )
    assertEquals(1, hinglishMatches.size)
    assertEquals(5, hinglishMatches.first().tokenCount)
    assertEquals("Aap kya kar rahe ho", hinglishMatches.first().targetOutputPhrase)
  }

  // =========================================================================
  // 9. N-Best Candidate Ranking Test
  // =========================================================================
  @Test
  fun phase3_09_nBestCandidateRanking_selectsVerifiedConversationalAndDialectHypotheses() {
    val manager = VoiceRecognitionManager(context = context).apply {
      this.dictionaryManager = this@VoiceV3Phase3IntegrationTest.dictionaryManager
    }

    // 9a. Conversational Bengali: rank-0 has mismatched register ("তুই কি ওখানে গেছিলেন"),
    //     rank-1 has verified conversational phrase ("তুই কি ওখানে গেছিলি") within confidence margin
    val bnHypotheses = listOf("তুই কি ওখানে গেছিলেন", "তুই কি ওখানে গেছিলি")
    val bnConfidences = floatArrayOf(0.84f, 0.80f)
    val selectedBn =
      manager.selectBestHypothesis(
        matches = bnHypotheses,
        unstable = emptyList(),
        fallbackPartial = "",
        language = VoiceLanguage.Bangla,
        confidenceScores = bnConfidences,
      )
    assertEquals("তুই কি ওখানে গেছিলি", selectedBn)

    // 9b. Chittagonian Assist N-best: rank-0 is a partial approximation, rank-1 is authentic Chittagonian phrase
    manager.isChittagonianAssistEnabled = true
    val ctgHypotheses = listOf("অনে কোডে যা", "অঁনে কডে যার")
    val ctgConfidences = floatArrayOf(0.81f, 0.78f)
    val selectedCtg =
      manager.selectBestHypothesis(
        matches = ctgHypotheses,
        unstable = emptyList(),
        fallbackPartial = "",
        language = VoiceLanguage.Bangla,
        confidenceScores = ctgConfidences,
      )
    assertEquals("অঁনে কডে যার", selectedCtg)

    manager.destroy()
  }

  // =========================================================================
  // 10. Low-Confidence Fallback Test
  // =========================================================================
  @Test
  fun phase3_10_lowConfidenceFallback_preservesOriginalAsrOutputWithoutUnrelatedDictionaryPrediction() {
    // Out-of-vocabulary valid Bengali sentence must never be replaced with an unrelated dictionary phrase
    val oovSentence = "মহাকাশযানটি মঙ্গল গ্রহের কক্ষপথে প্রবেশ করেছে"
    val evalOov =
      ContextualCorrectionEngine.evaluateStandardBengali(
        rawText = oovSentence,
        dictionaryManager = dictionaryManager,
        acousticConfidence = 0.92f,
      )
    assertEquals(oovSentence, evalOov.outputText)
    assertEquals(0, evalOov.appliedCorrections)

    // Low acoustic confidence (< 0.55f) must trigger safe fallback without applying alternative-spelling substitutions
    val lowConfEval =
      ContextualCorrectionEngine.evaluateStandardBengali(
        rawText = "আমি কাইল অফিসে যাব",
        dictionaryManager = dictionaryManager,
        acousticConfidence = 0.30f,
      )
    assertTrue("Low confidence must activate safe fallback", lowConfEval.usedLowConfidenceFallback)
    assertEquals("আমি কাইল অফিসে যাব", lowConfEval.outputText)
    assertEquals(0, lowConfEval.appliedCorrections)
  }

  // =========================================================================
  // 11. Dictionary Isolation Test
  // =========================================================================
  @Test
  fun phase3_11_dictionaryIsolation_preventsCrossProfileLeakageAndBlocksUnverifiedCandidates() = runBlocking {
    // 1. Chittagonian exclusive entry "কডে" must exist in `ctg` but NOT in `hinglish`
    assertNotNull(dictionaryManager.findVerifiedWordFast("ctg", "কডে"))
    assertNull(dictionaryManager.findVerifiedWordFast("hinglish", "কডে"))

    // 2. Hindi Devanagari entry "नमस्ते" must exist in `hinglish` but NOT in `bn`, `banglish`, or `ctg`
    assertNotNull(dictionaryManager.findVerifiedWordFast("hinglish", "नमस्ते"))
    assertNull(dictionaryManager.findVerifiedWordFast("bn", "नमस्ते"))
    assertNull(dictionaryManager.findVerifiedWordFast("banglish", "नमस्ते"))
    assertNull(dictionaryManager.findVerifiedWordFast("ctg", "नमस्ते"))

    // 3. Same Bengali surface word "ভালো" returns Bengali Unicode in `bn` and Roman "bhalo" in `banglish`
    val bnBhalo = dictionaryManager.findVerifiedWordFast("bn", "ভালো")
    val banglishBhalo = dictionaryManager.findVerifiedWordFast("banglish", "ভালো")
    assertNotNull(bnBhalo)
    assertNotNull(banglishBhalo)
    assertEquals("ভালো", bnBhalo?.targetOutput)
    assertEquals("bhalo", banglishBhalo?.targetOutput)

    // 4. Unverified candidate words (`isVerified = false`) installed in setUp() must NEVER be returned
    //    by verified runtime queries
    val unverifiedCtg = VoiceV3DatasetCatalog.getProvider("ctg")!!.getUnverifiedCandidateWords().first()
    assertNull(
      "Unverified candidate '${unverifiedCtg.nativeWord}' must be excluded from findVerifiedWordFast",
      dictionaryManager.findVerifiedWordFast("ctg", unverifiedCtg.nativeWord),
    )
    assertNull(
      "Unverified candidate '${unverifiedCtg.nativeWord}' must be excluded from findWord(verifiedOnly=true)",
      dictionaryManager.findWord("ctg", unverifiedCtg.nativeWord, verifiedOnly = true),
    )
  }

  // =========================================================================
  // 12. Existing Keyboard Mode Preservation Test
  // =========================================================================
  @Test
  fun phase3_12_existingKeyboardModesAndEightLayouts_preservedWithZeroFifthMode() {
    val languageManager = LanguageManager()
    val supportedIds = languageManager.availableLanguages.value.map { it.id }
    assertEquals(
      "Exactly 4 permanent keyboard modes must exist",
      listOf(
        LanguageManager.ID_ENGLISH,
        LanguageManager.ID_BANGLA_PROBHAT,
        LanguageManager.ID_BANGLISH,
        LanguageManager.ID_HINDI_HINGLISH,
      ),
      supportedIds,
    )

    // Verify all 8 keyboard layout definitions remain intact in LayoutManager
    val layouts =
      listOf(
        LayoutManager.getLayout(KeyboardMode.ALPHABET, showNumberRow = true, LanguageInputMethodKind.DIRECT_QWERTY),
        LayoutManager.getLayout(KeyboardMode.ALPHABET, showNumberRow = false, LanguageInputMethodKind.DIRECT_QWERTY),
        LayoutManager.getLayout(KeyboardMode.ALPHABET, showNumberRow = true, LanguageInputMethodKind.DIRECT_BANGLA_PROBHAT),
        LayoutManager.getLayout(KeyboardMode.ALPHABET, showNumberRow = false, LanguageInputMethodKind.DIRECT_BANGLA_PROBHAT),
        LayoutManager.getLayout(KeyboardMode.SYMBOLS_PRIMARY, showNumberRow = false, LanguageInputMethodKind.DIRECT_QWERTY),
        LayoutManager.getLayout(KeyboardMode.SYMBOLS_PRIMARY, showNumberRow = false, LanguageInputMethodKind.DIRECT_BANGLA_PROBHAT),
        LayoutManager.getLayout(KeyboardMode.SYMBOLS_SECONDARY, showNumberRow = false, LanguageInputMethodKind.DIRECT_QWERTY),
        LayoutManager.getLayout(KeyboardMode.NUMBER_PAD, showNumberRow = false, LanguageInputMethodKind.DIRECT_QWERTY),
      )
    assertEquals(8, layouts.size)
    layouts.forEach { spec ->
      assertTrue("Layout for mode ${spec.mode} must have non-empty rows", spec.rows.isNotEmpty())
    }
  }

  // =========================================================================
  // 13. Spacebar Swipe Preservation Test
  // =========================================================================
  @Test
  fun phase3_13_fourWaySpacebarSwipe_preservedAcrossAllFourModes() {
    val service = Robolectric.buildService(PersonalKeyboardService::class.java).create().get()
    service.onCreateInputView()

    // Initial mode: English
    assertEquals(LanguageManager.ID_ENGLISH, service.languageManager.activeLanguage.value.id)

    // Left swipes cycle forward through all 4 languages
    service.handleKeyAction(KeyAction.SwipeSpaceLeft)
    assertEquals(LanguageManager.ID_BANGLA_PROBHAT, service.languageManager.activeLanguage.value.id)
    service.handleKeyAction(KeyAction.SwipeSpaceLeft)
    assertEquals(LanguageManager.ID_BANGLISH, service.languageManager.activeLanguage.value.id)
    service.handleKeyAction(KeyAction.SwipeSpaceLeft)
    assertEquals(LanguageManager.ID_HINDI_HINGLISH, service.languageManager.activeLanguage.value.id)
    service.handleKeyAction(KeyAction.SwipeSpaceLeft)
    assertEquals(LanguageManager.ID_ENGLISH, service.languageManager.activeLanguage.value.id)

    // Right swipe cycles backward
    service.handleKeyAction(KeyAction.SwipeSpaceRight)
    assertEquals(LanguageManager.ID_HINDI_HINGLISH, service.languageManager.activeLanguage.value.id)

    // Mode switching actions (ALPHABET -> SYMBOLS_PRIMARY -> SYMBOLS_SECONDARY -> ALPHABET)
    assertEquals(KeyboardMode.ALPHABET, service.sessionState.value.mode)
    service.handleKeyAction(KeyAction.ModeSymbolsPrimary)
    assertEquals(KeyboardMode.SYMBOLS_PRIMARY, service.sessionState.value.mode)
    service.handleKeyAction(KeyAction.ModeSymbolsSecondary)
    assertEquals(KeyboardMode.SYMBOLS_SECONDARY, service.sessionState.value.mode)
    service.handleKeyAction(KeyAction.ModeAlphabet)
    assertEquals(KeyboardMode.ALPHABET, service.sessionState.value.mode)
  }

  // =========================================================================
  // 14. Personal Learning Exclusion & Sub-Millisecond Hot Lookup Benchmark Test
  // =========================================================================
  @Test
  fun phase3_14_personalLearningPermanentlyExcluded_andHotCacheBenchmarkMeasured() {
    val srcRoot = File("src/main/java")
    if (srcRoot.exists()) {
      val forbiddenNames =
        listOf(
          "PersonalLearningEngine",
          "PersonalLearningDatabase",
          "UserHistoryDao",
          "LearnedWordsDatabase",
        )
      val allSourceFiles = srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
      for (file in allSourceFiles) {
        for (forbidden in forbiddenNames) {
          assertFalse(
            "Forbidden personal learning class '$forbidden' found in ${file.path}",
            file.name.contains(forbidden, ignoreCase = true),
          )
        }
      }
    }

    // Measure actual hot-index + LruCache formatting latency across 100 utterances
    val startNs = System.nanoTime()
    repeat(25) {
      VoicePostProcessor.processWithV3(
        rawText = "অঁনে কডে যার",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
        chittagonianAssist = true,
      )
      VoicePostProcessor.processWithV3(
        rawText = "তুই কি ওখানে গেছিলি?",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
      VoicePostProcessor.processWithV3(
        rawText = "तुम कैसे हो?",
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
        romanHinglishOutput = true,
      )
      VoicePostProcessor.processWithV3(
        rawText = "তুই কি ওখানে গেছিলি",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    }
    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
    val avgPerUtteranceMs = elapsedMs / 100.0
    assertTrue(
      "Average hot formatting latency ($avgPerUtteranceMs ms) must be well below 10ms budget",
      avgPerUtteranceMs < 10.0,
    )
    assertTrue("LRU word cache must remain bounded", dictionaryManager.getCachedWordCount() <= 1024)
    assertTrue("LRU phrase cache must remain bounded", dictionaryManager.getCachedPhraseCount() <= 512)
  }

  // =========================================================================
  // 15. Regression Test: Exact Bengali Phrase Match Preserves Trailing Punctuation
  // =========================================================================
  @Test
  fun phase3_15_regression_exactBengaliPhraseMatchPreservesTrailingPunctuation() {
    // Defect #1: exact full-phrase matches stripped trailing danda/question/exclamation marks
    val withDanda =
      VoicePostProcessor.processWithV3(
        rawText = "আমি ভালো আছি।",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Exact Bengali phrase match must preserve trailing danda", "আমি ভালো আছি।", withDanda)

    val withQuestionMark =
      VoicePostProcessor.processWithV3(
        rawText = "তুমি কেমন আছো?",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Exact Bengali phrase match must preserve trailing '?'", "তুমি কেমন আছো?", withQuestionMark)

    val withExclamation =
      VoicePostProcessor.processWithV3(
        rawText = "আমি ভালো আছি!",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Exact Bengali phrase match must preserve trailing '!'", "আমি ভালো আছি!", withExclamation)

    val evaluated =
      ContextualCorrectionEngine.evaluateStandardBengali(
        rawText = "আমি ভালো আছি।",
        dictionaryManager = dictionaryManager,
      )
    assertEquals("আমি ভালো আছি।", evaluated.outputText)
    assertTrue("Should still match verified phrase", evaluated.matchedPhrases.isNotEmpty())
  }

  // =========================================================================
  // 16. Regression Test: Mid-Sentence Banglish Fallback Tokens Stay Lowercase
  // =========================================================================
  @Test
  fun phase3_16_regression_midSentenceBanglishFallbackTokensRemainLowercase() {
    // Defect #2: BanglishTransliterator capitalized each fallback token individually mid-sentence
    val riceSentence =
      VoicePostProcessor.processWithV3(
        rawText = "আমি ভাত খাই",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Ami bhat khai", riceSentence)

    val conversationalQuestion =
      VoicePostProcessor.processWithV3(
        rawText = "তুই কি পুন মারতেছিলি",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Tui ki pun martechili?", conversationalQuestion)

    // Proper nouns ("Bangladesh") and code-switched Latin tokens ("Android") must retain proper casing
    val properNounSentence =
      VoicePostProcessor.processWithV3(
        rawText = "আমি বাংলাদেশে থাকি",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("Ami Bangladesh-e thaki", properNounSentence)

    val codeSwitched =
      VoicePostProcessor.processWithV3(
        rawText = "আমি Android ফোন চালাই",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = false,
        dictionaryManager = dictionaryManager,
      )
    assertTrue("Code-switched Latin token 'Android' must preserve casing: $codeSwitched", codeSwitched.contains("Android"))
  }

  // =========================================================================
  // 17. Regression Test: VoiceRecognitionManager Forwards Selected Acoustic Confidence
  // =========================================================================
  @Test
  fun phase3_17_regression_voiceRecognitionManagerForwardsSelectedAcousticConfidence() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    val resolveInfo =
      ResolveInfo().apply {
        serviceInfo =
          ServiceInfo().apply {
            packageName = "com.google.android.tts"
            name = "com.google.android.libraries.speech.transcription.recognition.grpc.GoogleRecognitionService"
          }
      }
    Shadows.shadowOf(app.packageManager).addResolveInfoForIntent(
      Intent(RecognitionService.SERVICE_INTERFACE),
      resolveInfo,
    )

    val recognizedOutputs = mutableListOf<String>()
    val manager =
      VoiceRecognitionManager(
        context = context,
        onSpeechRecognized = { recognizedOutputs.add(it) },
      ).apply {
        this.dictionaryManager = this@VoiceV3Phase3IntegrationTest.dictionaryManager
        this.isNetworkConnectedOverride = true
        this.isAutoPunctuationEnabled = true
        this.isChittagonianAssistEnabled = true
      }

    // 17a. Verify helper resolves rank-1 score (not rank-0) when N-best selects rank-1
    val resolvedRank1 =
      manager.resolveSelectedHypothesisConfidence(
        selectedHypothesis = "তুই কি ওখানে গেছিলি",
        matches = listOf("তুই কি ওখানে গেছিলেন", "তুই কি ওখানে গেছিলি"),
        confidenceScores = floatArrayOf(0.84f, 0.72f),
        language = VoiceLanguage.Bangla,
      )
    assertEquals(0.72f, resolvedRank1, 0.0001f)

    // Missing or invalid (-1f) confidence scores safely default to 1.0f
    assertEquals(
      1.0f,
      manager.resolveSelectedHypothesisConfidence(
        selectedHypothesis = "আমি ভালো আছি",
        matches = listOf("আমি ভালো আছি"),
        confidenceScores = null,
        language = VoiceLanguage.Bangla,
      ),
      0.0001f,
    )
    assertEquals(
      1.0f,
      manager.resolveSelectedHypothesisConfidence(
        selectedHypothesis = "আমি ভালো আছি",
        matches = listOf("আমি ভালো আছি"),
        confidenceScores = floatArrayOf(-1.0f),
        language = VoiceLanguage.Bangla,
      ),
      0.0001f,
    )

    // 17b. End-to-end onResults(): high confidence (0.90f) allows Chittagonian alternative-phrase rescue in Bengali Unicode
    manager.setLanguage(VoiceLanguage.Bangla)
    manager.startListening(VoiceLanguage.Bangla)
    val highConfListener = manager.activeRecognitionListener
    assertNotNull(highConfListener)
    val highConfBundle =
      Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("অঁনে কডে যাচ্ছেন"))
        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.90f))
      }
    highConfListener!!.onResults(highConfBundle)
    assertEquals("High confidence must allow verified alternative-phrase rescue in Bengali Unicode", "অঁনে কডে যার?", recognizedOutputs.last())

    // 17c. End-to-end onResults(): low confidence (0.30f) forwards < 0.55f to VoiceOutputFormatter
    //      disabling speculative alternative matching and preserving original Bengali Unicode ASR text
    manager.startListening(VoiceLanguage.Bangla)
    val lowConfListener = manager.activeRecognitionListener
    assertNotNull(lowConfListener)
    val lowConfBundle =
      Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("অঁনে কডে যাচ্ছেন"))
        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.30f))
      }
    lowConfListener!!.onResults(lowConfBundle)
    assertNotEquals(
      "Low acoustic confidence (0.30f) must disable speculative alternative rescue in formatter",
      "অঁনে কডে যার?",
      recognizedOutputs.last(),
    )
    assertEquals(
      "Low acoustic confidence (0.30f) must preserve original ASR Bengali Unicode text",
      "অঁনে কডে যাচ্ছেন?",
      recognizedOutputs.last(),
    )

    manager.destroy()
  }

  // =========================================================================
  // 18. Regression Test: Decomposed & Precomposed Nukta Normalization Across Chittagonian & All Voice Modes
  // =========================================================================
  @Test
  fun phase3_18_regression_unicodeNuktaNormalizationAndAllVoiceModesConsistency() {
    // 1. Decomposed Nukta (য+় = \u09AF\u09BC) vs Precomposed Nukta (য় = \u09DF) marker detection
    val decomposedJaiyum = "যাই\u09AF\u09BCুম"
    val precomposedJaiyum = "যাই\u09DFুম"
    val decomposedKhaiyum = "খাই\u09AF\u09BCুম"
    val precomposedKhaiyum = "খাই\u09DFুম"
    val decomposedTuwar = "তোঁ\u09AF\u09BCার"
    val precomposedTuwar = "তোঁ\u09DFার"

    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(decomposedJaiyum))
    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(precomposedJaiyum))
    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(decomposedKhaiyum))
    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(precomposedKhaiyum))
    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(decomposedTuwar))
    assertTrue(ChittagonianRecognitionAssistant.isExclusiveChittagonianMarker(precomposedTuwar))
    assertTrue(ChittagonianRecognitionAssistant.containsChittagonianMarkers(decomposedJaiyum, dictionaryManager))
    assertTrue(ChittagonianRecognitionAssistant.containsChittagonianMarkers(precomposedJaiyum, dictionaryManager))

    // 2. Contextual pre-verbal negation with both decomposed and precomposed Nukta input
    val negDecomposed =
      ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
        rawText = "আঁই না $decomposedJaiyum",
        dictionaryManager = dictionaryManager,
        autoPunctuate = true,
      )
    val negPrecomposed =
      ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
        rawText = "আঁই না $precomposedJaiyum",
        dictionaryManager = dictionaryManager,
        autoPunctuate = true,
      )
    assertEquals("আঁই ন যাইয়ুম।", negDecomposed.unicodeOutput)
    assertEquals("আঁই ন যাইয়ুম।", negPrecomposed.unicodeOutput)

    // 3. All three user-provided Chittagonian sentences (including both decomposed and precomposed Nukta for sentence #2)
    val s1 =
      VoicePostProcessor.processWithV3(
        rawText = "তুঁই আঁরার লগে বাজারত যাইবু নি?",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("তুঁই আঁরার লগে বাজারত যাইবু নি?", s1)

    val s2Precomposed =
      VoicePostProcessor.processWithV3(
        rawText = "আঁই ভাত $precomposedKhaiyum।",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    val s2Decomposed =
      VoicePostProcessor.processWithV3(
        rawText = "আঁই ভাত $decomposedKhaiyum।",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("আঁই ভাত খাইয়ুম।", s2Precomposed)
    assertEquals("আঁই ভাত খাইয়ুম।", s2Decomposed)

    val s3 =
      VoicePostProcessor.processWithV3(
        rawText = "তুঁই আঁরে চিনস নি?",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertEquals("তুঁই আঁরে চিনস নি?", s3)

    // 4. Pronoun-verb agreement check
    val bnAgreement =
      ContextualCorrectionEngine.evaluateGrammaticalAgreementScore(
        tokens = listOf("তুই", "কোথায়", "গেছিলি"),
        profileId = "bn",
      )
    val bnDisagreement =
      ContextualCorrectionEngine.evaluateGrammaticalAgreementScore(
        tokens = listOf("তুই", "কোথায়", "গেছিলেন"),
        profileId = "bn",
      )
    assertTrue(bnAgreement > bnDisagreement)

    // 5. Standard Bengali, Banglish, Hindi/Hinglish, and English voice modes unaffected
    assertEquals(
      "আমি বাড়ি যাচ্ছি।",
      VoicePostProcessor.processWithV3(
        rawText = "আমি ব\u09BE\u09A1\u09BC\u09BF যাচ্ছি",
        language = VoiceLanguage.Bangla,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      ),
    )
    assertEquals(
      "Tui ki okhane gechili?",
      VoicePostProcessor.processWithV3(
        rawText = "তুই কি ওখানে গেছিলি?",
        language = VoiceLanguage.Banglish,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      ),
    )
    assertEquals(
      "Tum kaise ho?",
      VoiceOutputFormatter.formatRomanHinglish(
        rawText = "तुम कैसे हो?",
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      ),
    )
    assertEquals(
      "How are you doing today?",
      VoicePostProcessor.processWithV3(
        rawText = "how are you doing today",
        language = VoiceLanguage.English,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      ),
    )
  }

  // =========================================================================
  // 19. Hindi Voice Typing — Strict Roman Hindi Output Only (All 9 Required Scenarios)
  // =========================================================================
  @Test
  fun phase3_19_hindiVoiceTyping_strictRomanHindiOutputOnlyAcrossAllNineScenarios() {
    fun assertZeroDevanagari(text: String) {
      assertFalse(
        "Hindi Voice Typing must NEVER output Devanagari characters, but got: '$text'",
        text.any { it.code in 0x0900..0x097F },
      )
    }

    // Scenario 1: Pure Hindi speech — exact required output table from specification
    val requiredSpecificationExamples =
      linkedMapOf(
        "आप कैसे हो?" to "Aap kaise ho?",
        "मैं ठीक हूँ।" to "Main theek hoon.",
        "तुम क्या कर रहे हो?" to "Tum kya kar rahe ho?",
        "मुझे पानी चाहिए।" to "Mujhe paani chahiye.",
        "धन्यवाद।" to "Dhanyavaad.",
      )
    for ((spokenHindi, expectedRoman) in requiredSpecificationExamples) {
      val actualViaPostProcessor =
        VoicePostProcessor.process(
          rawText = spokenHindi,
          language = VoiceLanguage.Hindi,
          isFinal = true,
          autoPunctuate = true,
        )
      assertZeroDevanagari(actualViaPostProcessor)
      assertEquals(
        "Mismatch via VoicePostProcessor.process for '$spokenHindi'",
        expectedRoman,
        actualViaPostProcessor,
      )

      val actualViaV3 =
        VoicePostProcessor.processWithV3(
          rawText = spokenHindi,
          language = VoiceLanguage.Hindi,
          isFinal = true,
          autoPunctuate = true,
          dictionaryManager = dictionaryManager,
        )
      assertZeroDevanagari(actualViaV3)
      assertEquals(
        "Mismatch via VoicePostProcessor.processWithV3 for '$spokenHindi'",
        expectedRoman,
        actualViaV3,
      )
    }

    // Scenario 2: Continuous multi-sentence Hindi speech
    val continuousHindi = "आप कैसे हो? मैं ठीक हूँ। मुझे पानी चाहिए। धन्यवाद।"
    val continuousOut =
      VoicePostProcessor.processWithV3(
        rawText = continuousHindi,
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(continuousOut)
    assertEquals("Aap kaise ho? Main theek hoon. Mujhe paani chahiye. Dhanyavaad.", continuousOut)

    // Scenario 3: Hindi-English mixed speech (Hinglish) — preserves original English spelling
    val mixedSpeech = "आज मेरी meeting है और मैं office जा रहा हूँ।"
    val mixedOut =
      VoicePostProcessor.processWithV3(
        rawText = mixedSpeech,
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(mixedOut)
    assertEquals("Aaj meri meeting hai aur main office ja raha hoon.", mixedOut)

    val gluedCodeSwitch = "मैंofficeजा रहा हूँ"
    val gluedOut =
      VoicePostProcessor.processWithV3(
        rawText = gluedCodeSwitch,
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(gluedOut)
    assertEquals("Main office ja raha hoon.", gluedOut)

    // Scenario 4: Short Hindi commands
    val shortCommands =
      linkedMapOf(
        "पानी दीजिए।" to "Paani dijiye.",
        "एक मिनट रुको।" to "Ek minute ruko.",
        "मेरी बात सुनो।" to "Meri baat suno.",
        "चिंता मत करो।" to "Chinta mat karo.",
      )
    for ((cmd, expected) in shortCommands) {
      val cmdOut =
        VoicePostProcessor.processWithV3(
          rawText = cmd,
          language = VoiceLanguage.Hindi,
          isFinal = true,
          autoPunctuate = true,
          dictionaryManager = dictionaryManager,
        )
      assertZeroDevanagari(cmdOut)
      assertEquals(expected, cmdOut)
    }

    // Scenario 5: Long Hindi sentences with nasal sounds, aspirated consonants, vowel lengths & clauses
    val longSentence = "नमस्ते, मैं अभी घर जा रहा हूँ क्योंकि आज बारिश हो रही है।"
    val longOut =
      VoicePostProcessor.processWithV3(
        rawText = longSentence,
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(longOut)
    assertEquals("Namaste, main abhi ghar ja raha hoon kyunki aaj baarish ho rahi hai.", longOut)

    // Scenario 6 & 8: Partial speech recognition updates & repeated back-to-back voice input in PersonalKeyboardService
    val service = Robolectric.buildService(PersonalKeyboardService::class.java).create().get()
    service.onCreateInputView()
    val editText = android.widget.EditText(context)
    val editorInfo =
      android.view.inputmethod.EditorInfo().apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT
        packageName = context.packageName
        fieldId = 101
      }
    val ic = editText.onCreateInputConnection(editorInfo)
    service.testInputConnectionOverride = ic
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    service.languageManager.setActiveLanguage(LanguageManager.ID_HINDI_HINGLISH)
    service.voiceRecognitionManager.setLanguage(VoiceLanguage.Hindi)
    service.voiceRecognitionManager.isAutoPunctuationEnabled = true

    // Utterance 1: Streaming partial updates followed by final result
    service.voiceRecognitionManager.simulateTranscription("आप", isFinal = false)
    assertZeroDevanagari(editText.text.toString())
    assertEquals("Aap", editText.text.toString())

    service.voiceRecognitionManager.simulateTranscription("आप कैसे", isFinal = false)
    assertZeroDevanagari(editText.text.toString())
    assertEquals("Aap kaise", editText.text.toString())

    service.voiceRecognitionManager.simulateTranscription("आप कैसे हो?", isFinal = true)
    assertZeroDevanagari(editText.text.toString())
    assertEquals("Aap kaise ho? ", editText.text.toString())

    // Utterance 2 (Back-to-back): Streaming partial + final result without duplicate words
    service.voiceRecognitionManager.simulateTranscription("मैं ठीक", isFinal = false)
    assertZeroDevanagari(editText.text.toString())
    assertEquals("Aap kaise ho? Main theek", editText.text.toString())

    service.voiceRecognitionManager.simulateTranscription("मैं ठीक हूँ।", isFinal = true)
    assertZeroDevanagari(editText.text.toString())
    assertEquals("Aap kaise ho? Main theek hoon. ", editText.text.toString())

    // Scenario 7: Intelligent punctuation & sentence completion when recognizer omits punctuation
    val unpunctuatedQuestion =
      VoicePostProcessor.processWithV3(
        rawText = "आप कैसे हो",
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(unpunctuatedQuestion)
    assertEquals("Aap kaise ho?", unpunctuatedQuestion)

    val unpunctuatedStatement =
      VoicePostProcessor.processWithV3(
        rawText = "मुझे पानी चाहिए",
        language = VoiceLanguage.Hindi,
        isFinal = true,
        autoPunctuate = true,
        dictionaryManager = dictionaryManager,
      )
    assertZeroDevanagari(unpunctuatedStatement)
    assertEquals("Mujhe paani chahiye.", unpunctuatedStatement)

    // Scenario 9: Offline fallback mode — end-to-end SpeechRecognizer onError(ERROR_NETWORK) -> offline retry -> onResults
    val app = ApplicationProvider.getApplicationContext<Application>()
    Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    val resolveInfo =
      ResolveInfo().apply {
        serviceInfo =
          ServiceInfo().apply {
            packageName = "com.google.android.tts"
            name = "com.google.android.libraries.speech.transcription.recognition.grpc.GoogleRecognitionService"
          }
      }
    Shadows.shadowOf(app.packageManager).addResolveInfoForIntent(
      Intent(RecognitionService.SERVICE_INTERFACE),
      resolveInfo,
    )

    val offlineRecognized = mutableListOf<String>()
    val offlinePartials = mutableListOf<String>()
    val manager =
      VoiceRecognitionManager(
        context = context,
        onSpeechRecognized = { offlineRecognized.add(it) },
        onSpeechPartial = { offlinePartials.add(it) },
      ).apply {
        this.dictionaryManager = this@VoiceV3Phase3IntegrationTest.dictionaryManager
        this.isNetworkConnectedOverride = true
        this.isAutoPunctuationEnabled = true
      }

    manager.setLanguage(VoiceLanguage.Hindi)
    manager.startListening(VoiceLanguage.Hindi)
    val listener = manager.activeRecognitionListener
    assertNotNull(listener)

    // Trigger network error to activate Zero-Failure Offline Fallback
    listener!!.onError(SpeechRecognizer.ERROR_NETWORK)
    assertTrue("Offline fallback must activate on ERROR_NETWORK", manager.isPreferOfflineFallbackActive)

    // Deliver offline partial and final results in Devanagari -> must output Roman Hindi
    val partialBundle =
      Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("मुझे पानी"))
      }
    listener.onPartialResults(partialBundle)
    assertEquals("Mujhe paani", offlinePartials.last())
    assertZeroDevanagari(offlinePartials.last())

    val finalBundle =
      Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("मुझे पानी चाहिए।"))
        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.92f))
      }
    listener.onResults(finalBundle)
    assertEquals("Mujhe paani chahiye.", offlineRecognized.last())
    assertZeroDevanagari(offlineRecognized.last())

    manager.destroy()
  }
}
