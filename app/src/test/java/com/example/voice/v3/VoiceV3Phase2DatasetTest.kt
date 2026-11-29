package com.example.voice.v3

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.settings.KeyboardPreferencesRepository
import com.example.voice.v3.dataset.BanglishDatasetProvider
import com.example.voice.v3.dataset.ChittagonianDatasetProvider
import com.example.voice.v3.dataset.HindiHinglishDatasetProvider
import com.example.voice.v3.dataset.StandardBengaliDatasetProvider
import com.example.voice.v3.dataset.VoiceV3DatasetCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceV3Phase2DatasetTest {

  private lateinit var context: Context
  private lateinit var database: VoiceV3DictionaryDatabase
  private lateinit var dao: DictionaryDao
  private lateinit var versionManager: DictionaryVersionManager
  private lateinit var repository: DictionaryRepository
  private lateinit var manager: DictionaryManager

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    database = VoiceV3DictionaryDatabase.createInMemoryForTesting(context)
    dao = database.dictionaryDao()
    versionManager = DictionaryVersionManager(dao, Dispatchers.Default)
    repository = DictionaryRepository(database, dao, versionManager, Dispatchers.Default)
    manager =
      DictionaryManager(
        repository = repository,
        versionManager = versionManager,
        ioDispatcher = Dispatchers.Default,
      )
  }

  @After
  fun tearDown() {
    if (::database.isInitialized) {
      database.close()
    }
  }

  // ===========================================================================
  // 1. DATASET AUDIT: ZERO DUPLICATES, EXACT COUNTS, STRICT VERIFICATION FLAGS
  // ===========================================================================

  @Test
  fun `auditAllProfiles validates exact verified and unverified counts with zero duplicates`() {
    val reports = VoiceV3DatasetCatalog.auditAllProfiles()
    assertEquals(4, reports.size)

    for (report in reports) {
      assertTrue(
        "Dataset audit failed for ${report.profileSpec.languageId}: $report",
        report.isValid,
      )
      assertEquals(0, report.duplicateWordKeyCount)
      assertEquals(0, report.duplicatePhraseKeyCount)
      assertEquals(0, report.invalidEntryCount)
    }

    val ctgReport = reports.first { it.profileSpec == DictionaryProfileSpec.CHITTAGONIAN }
    assertEquals(140, ctgReport.verifiedWordCount)
    assertEquals(54, ctgReport.verifiedPhraseCount)
    assertEquals(5, ctgReport.unverifiedWordCount)
    assertEquals(3, ctgReport.unverifiedPhraseCount)

    val bnReport = reports.first { it.profileSpec == DictionaryProfileSpec.STANDARD_BENGALI }
    assertEquals(216, bnReport.verifiedWordCount)
    assertEquals(50, bnReport.verifiedPhraseCount)
    assertEquals(5, bnReport.unverifiedWordCount)
    assertEquals(3, bnReport.unverifiedPhraseCount)

    val banglishReport = reports.first { it.profileSpec == DictionaryProfileSpec.BANGLISH }
    assertEquals(250, banglishReport.verifiedWordCount)
    assertEquals(50, banglishReport.verifiedPhraseCount)
    assertEquals(5, banglishReport.unverifiedWordCount)
    assertEquals(3, banglishReport.unverifiedPhraseCount)

    val hinglishReport = reports.first { it.profileSpec == DictionaryProfileSpec.HINDI_HINGLISH }
    assertEquals(229, hinglishReport.verifiedWordCount)
    assertEquals(50, hinglishReport.verifiedPhraseCount)
    assertEquals(5, hinglishReport.unverifiedWordCount)
    assertEquals(3, hinglishReport.unverifiedPhraseCount)

    val totalVerifiedWords = reports.sumOf { it.verifiedWordCount }
    val totalVerifiedPhrases = reports.sumOf { it.verifiedPhraseCount }
    assertEquals(835, totalVerifiedWords)
    assertEquals(204, totalVerifiedPhrases)
  }

  // ===========================================================================
  // 2. ATOMIC INSTALLATION OF VERIFIED DATASETS & STRICT UNVERIFIED EXCLUSION
  // ===========================================================================

  @Test
  fun `installAllProfilesAtomically installs only verified entries by default and passes integrity checks`() =
    runBlocking {
      val results =
        VoiceV3DatasetCatalog.installAllProfilesAtomically(
          dictionaryManager = manager,
          includeUnverifiedCandidates = false,
          ioDispatcher = Dispatchers.Default,
        )
      assertEquals(4, results.size)

      for ((langId, result) in results) {
        assertTrue(
          "Expected Success for $langId but got $result",
          result is DictionaryInstallResult.Success,
        )
        val success = result as DictionaryInstallResult.Success
        assertEquals(0, success.insertedUnverifiedWords)
        assertEquals(0, success.insertedUnverifiedPhrases)
        assertTrue(versionManager.verifyProfileIntegrity(langId))
      }

      assertEquals(835, dao.countAllWords())
      assertEquals(204, dao.countAllPhrases())

      // Unverified candidate words must NOT exist in the database when includeUnverifiedCandidates = false
      assertNull(manager.findWord("ctg", "ঠাঁডা", verifiedOnly = false))
      assertNull(manager.findWord("bn", "নেটওয়ার্ক", verifiedOnly = false))
      assertNull(manager.findWord("banglish", "অ্যাসাইনমেন্ট", verifiedOnly = false))
      assertNull(manager.findWord("hinglish", "नेटवर्क", verifiedOnly = false))
    }

  @Test
  fun `installing with unverified staging candidates keeps unverified entries strictly blocked from default lookups`() =
    runBlocking {
      val result =
        VoiceV3DatasetCatalog.installProfileDatasetAtomically(
          dictionaryManager = manager,
          languageId = "ctg",
          includeUnverifiedCandidates = true,
          ioDispatcher = Dispatchers.Default,
        )
      assertTrue(result is DictionaryInstallResult.Success)
      val success = result as DictionaryInstallResult.Success
      assertEquals(140, success.insertedVerifiedWords)
      assertEquals(5, success.insertedUnverifiedWords)
      assertEquals(54, success.insertedVerifiedPhrases)
      assertEquals(3, success.insertedUnverifiedPhrases)
      assertTrue(versionManager.verifyProfileIntegrity("ctg"))

      // Default verifiedOnly = true lookup MUST return null for unverified candidates
      assertNull(manager.findWord("ctg", "ঠাঁডা"))
      assertNull(manager.findPhrase("ctg", "ঠাঁডা ফরের"))

      // Explicit audit lookup (verifiedOnly = false) retrieves them with isVerified == false
      val stagedWord = manager.findWord("ctg", "ঠাঁডা", verifiedOnly = false)
      assertNotNull(stagedWord)
      assertFalse(stagedWord!!.isVerified)
      assertEquals("ঠাঁডা", stagedWord.targetOutput)

      val stagedPhrase = manager.findPhrase("ctg", "ঠাঁডা ফরের", verifiedOnly = false)
      assertNotNull(stagedPhrase)
      assertFalse(stagedPhrase!!.isVerified)
      assertEquals("ঠাঁডা ফরের", stagedPhrase.targetOutputPhrase)
    }

  // ===========================================================================
  // 3. PROFILE-BY-PROFILE LINGUISTIC OUTPUT & ALTERNATIVE/PHONETIC VERIFICATION
  // ===========================================================================

  @Test
  fun `Chittagonian dataset produces authentic Chittagonian Bengali Unicode and resolves ASR alternative spellings`() =
    runBlocking {
      VoiceV3DatasetCatalog.installProfileDatasetAtomically(
        dictionaryManager = manager,
        languageId = "ctg",
        ioDispatcher = Dispatchers.Default,
      )

      // Exact verified word lookups in authentic Chittagonian Bengali Unicode
      assertEquals("আঁই", manager.findWord("ctg", "আঁই")?.targetOutput)
      assertEquals("তুঁই", manager.findWord("ctg", "তুঁই")?.targetOutput)
      assertEquals("আঁরার", manager.findWord("ctg", "আঁরার")?.targetOutput)
      assertEquals("আঁরে", manager.findWord("ctg", "আঁরে")?.targetOutput)
      assertEquals("অঁনে", manager.findWord("ctg", "অঁনে")?.targetOutput)
      assertEquals("কডে", manager.findWord("ctg", "কডে")?.targetOutput)
      assertEquals("যার", manager.findWord("ctg", "যার")?.targetOutput)
      assertEquals("যাইবু", manager.findWord("ctg", "যাইবু")?.targetOutput)
      assertEquals("যাইয়ুম", manager.findWord("ctg", "যাইয়ুম")?.targetOutput)
      assertEquals("খাইয়ুম", manager.findWord("ctg", "খাইয়ুম")?.targetOutput)
      assertEquals("খাইয়্যুম", manager.findWord("ctg", "খাইয়্যুম")?.targetOutput)
      assertEquals("চিনস", manager.findWord("ctg", "চিনস")?.targetOutput)
      assertEquals("লগে", manager.findWord("ctg", "লগে")?.targetOutput)
      assertEquals("বাজারত", manager.findWord("ctg", "বাজারত")?.targetOutput)
      assertEquals("ন", manager.findWord("ctg", "ন")?.targetOutput)
      assertEquals("নি", manager.findWord("ctg", "নি")?.targetOutput)
      assertEquals("বদ্দা", manager.findWord("ctg", "বদ্দা")?.targetOutput)
      assertEquals("গম", manager.findWord("ctg", "গম")?.targetOutput)
      assertEquals("ঘরত", manager.findWord("ctg", "ঘরত")?.targetOutput)

      // Exact & sentence phrase matching in authentic Chittagonian Bengali Unicode
      assertEquals(
        "তুঁই আঁরার লগে বাজারত যাইবু নি",
        manager.findPhrase("ctg", "তুঁই আঁরার লগে বাজারত যাইবু নি?")?.targetOutputPhrase,
      )
      assertEquals(
        "আঁই ভাত খাইয়ুম",
        manager.findPhrase("ctg", "আঁই ভাত খাইয়ুম।")?.targetOutputPhrase,
      )
      assertEquals(
        "তুঁই আঁরে চিনস নি",
        manager.findPhrase("ctg", "তুঁই আঁরে চিনস নি?")?.targetOutputPhrase,
      )
      assertEquals(
        "অঁনে কডে যার",
        manager.findPhrase("ctg", "অঁনে কডে যার?")?.targetOutputPhrase,
      )
      assertEquals(
        "তুই কডে গেইলি",
        manager.findPhrase("ctg", "তুই কডে গেইলি?")?.targetOutputPhrase,
      )
      assertEquals(
        "আঁই ন যাইয়ুম",
        manager.findPhrase("ctg", "আঁই ন যাইয়ুম")?.targetOutputPhrase,
      )
      assertEquals(
        "আঁর হতা হুন",
        manager.findPhrase("ctg", "আঁর হতা হুন")?.targetOutputPhrase,
      )

      // Alternative spelling lookup (standard Bengali ASR approximation -> authentic Chittagonian Bengali Unicode)
      val altMatches = repository.lookupPhrasesByAlternativeSpelling("ctg", "তুই কোথায় গেছিলি")
      assertEquals(1, altMatches.size)
      assertEquals("তুই কডে গেইলি", altMatches.first().targetOutputPhrase)

      // Every verified Chittagonian entry must output Bengali Unicode script (never Roman script)
      for (word in ChittagonianDatasetProvider.getVerifiedWords()) {
        assertTrue(
          "Expected Bengali Unicode targetOutput for Chittagonian word ${word.nativeWord}, got ${word.targetOutput}",
          word.targetOutput.any { it in '\u0980'..'\u09FF' },
        )
        assertFalse(
          "Chittagonian targetOutput must never contain Latin letters: ${word.targetOutput}",
          word.targetOutput.any { it in 'a'..'z' || it in 'A'..'Z' },
        )
      }
    }

  @Test
  fun `Standard Bengali dataset preserves natural conversational Bengali Unicode without forced formalization`() =
    runBlocking {
      VoiceV3DatasetCatalog.installProfileDatasetAtomically(
        dictionaryManager = manager,
        languageId = "bn",
        ioDispatcher = Dispatchers.Default,
      )

      assertEquals("গেছিলি", manager.findWord("bn", "গেছিলি")?.targetOutput)
      assertEquals("অবস্থা", manager.findWord("bn", "অবস্থা")?.targetOutput)
      assertEquals("কালকে", manager.findWord("bn", "কালকে")?.targetOutput)
      assertEquals("ওখানে", manager.findWord("bn", "ওখানে")?.targetOutput)
      assertEquals("ভালো", manager.findWord("bn", "ভালো")?.targetOutput)

      assertEquals(
        "তুই কি ওখানে গেছিলি",
        manager.findPhrase("bn", "তুই কি ওখানে গেছিলি?")?.targetOutputPhrase,
      )
      assertEquals(
        "তোর কি অবস্থা",
        manager.findPhrase("bn", "তোর কি অবস্থা?")?.targetOutputPhrase,
      )
      assertEquals(
        "কালকে ওখানে গেছিলি",
        manager.findPhrase("bn", "কালকে ওখানে গেছিলি?")?.targetOutputPhrase,
      )
      assertEquals(
        "তুমি কেমন আছো",
        manager.findPhrase("bn", "তুমি কেমন আছো?")?.targetOutputPhrase,
      )

      // Every verified Standard Bengali entry must output Bengali Unicode
      for (word in StandardBengaliDatasetProvider.getVerifiedWords()) {
        assertTrue(
          "Expected Bengali Unicode output for ${word.normalizedWord}",
          word.targetOutput.any { it in '\u0980'..'\u09FF' },
        )
      }
    }

  @Test
  fun `Banglish dataset preserves bhalo preference and resolves real-device conversational Bengali utterances`() =
    runBlocking {
      VoiceV3DatasetCatalog.installProfileDatasetAtomically(
        dictionaryManager = manager,
        languageId = "banglish",
        ioDispatcher = Dispatchers.Default,
      )

      // Verify preferred "bhalo" spelling (never "valo")
      assertEquals("bhalo", manager.findWord("banglish", "ভালো")?.targetOutput)
      assertEquals("bhalo", manager.findWord("banglish", "ভাল")?.targetOutput)
      assertFalse(
        BanglishDatasetProvider.getVerifiedWords().any {
          it.targetOutput.equals("valo", ignoreCase = true)
        }
      )

      // Verify key conversational words and phrases
      assertEquals("gechili", manager.findWord("banglish", "গেছিলি")?.targetOutput)
      assertEquals("obostha", manager.findWord("banglish", "অবস্থা")?.targetOutput)
      assertEquals("okhane", manager.findWord("banglish", "ওখানে")?.targetOutput)
      assertEquals("kalke", manager.findWord("banglish", "কালকে")?.targetOutput)

      assertEquals(
        "Tui ki okhane gechili",
        manager.findPhrase("banglish", "তুই কি ওখানে গেছিলি?")?.targetOutputPhrase,
      )
      assertEquals(
        "Tor ki obostha",
        manager.findPhrase("banglish", "তোর কি অবস্থা?")?.targetOutputPhrase,
      )
      assertEquals(
        "Kalke okhane gechili",
        manager.findPhrase("banglish", "কালকে ওখানে গেছিলি?")?.targetOutputPhrase,
      )
      assertEquals(
        "Tumi kemon acho",
        manager.findPhrase("banglish", "তুমি কেমন আছো?")?.targetOutputPhrase,
      )
      assertEquals(
        "Ami bhalo achi",
        manager.findPhrase("banglish", "আমি ভালো আছি")?.targetOutputPhrase,
      )
    }

  @Test
  fun `Hindi Hinglish dataset converts Devanagari words and phrases to accurate Roman Hinglish`() =
    runBlocking {
      VoiceV3DatasetCatalog.installProfileDatasetAtomically(
        dictionaryManager = manager,
        languageId = "hinglish",
        ioDispatcher = Dispatchers.Default,
      )

      assertEquals("tum", manager.findWord("hinglish", "तुम")?.targetOutput)
      assertEquals("kaise", manager.findWord("hinglish", "कैसे")?.targetOutput)
      assertEquals("kahan", manager.findWord("hinglish", "कहाँ")?.targetOutput)
      assertEquals("theek", manager.findWord("hinglish", "ठीक")?.targetOutput)
      assertEquals("naam", manager.findWord("hinglish", "नाम")?.targetOutput)

      assertEquals(
        "Tum kaise ho",
        manager.findPhrase("hinglish", "तुम कैसे हो?")?.targetOutputPhrase,
      )
      assertEquals(
        "Aap kya kar rahe ho",
        manager.findPhrase("hinglish", "आप क्या कर रहे हो?")?.targetOutputPhrase,
      )
      assertEquals(
        "Mera naam kya hai",
        manager.findPhrase("hinglish", "मेरा नाम क्या है?")?.targetOutputPhrase,
      )
      assertEquals(
        "Tum aaj kahan ja rahe ho",
        manager.findPhrase("hinglish", "तुम आज कहाँ जा रहे हो?")?.targetOutputPhrase,
      )

      // Every verified Hindi/Hinglish word has Devanagari nativeWord and ASCII/Latin Roman targetOutput
      for (word in HindiHinglishDatasetProvider.getVerifiedWords()) {
        assertTrue(
          "Expected Devanagari nativeWord for ${word.nativeWord}",
          word.nativeWord.any { it in '\u0900'..'\u097F' },
        )
        assertFalse(
          "Expected Roman targetOutput for ${word.targetOutput} (must not contain Devanagari)",
          word.targetOutput.any { it in '\u0900'..'\u097F' },
        )
      }
    }

  // ===========================================================================
  // 4. PRESERVATION OF SHAREDPREFERENCES, 4 MODES & ZERO PERSONAL LEARNING
  // ===========================================================================

  @Test
  fun `Phase 2 dataset installation preserves all existing preferences and creates zero personal learning storage`() =
    runBlocking {
      val prefsRepo = KeyboardPreferencesRepository.getInstance(context)
      prefsRepo.setActiveLanguageId(LanguageManager.ID_BANGLA_PROBHAT)

      VoiceV3DatasetCatalog.installAllProfilesAtomically(
        dictionaryManager = manager,
        includeUnverifiedCandidates = true,
        ioDispatcher = Dispatchers.Default,
      )

      assertEquals(LanguageManager.ID_BANGLA_PROBHAT, prefsRepo.config.value.activeLanguageId)

      val sqliteDb = database.openHelper.readableDatabase
      val tableNames = mutableListOf<String>()
      sqliteDb.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
        while (cursor.moveToNext()) {
          tableNames.add(cursor.getString(0))
        }
      }
      assertFalse(
        tableNames.any {
          it.contains("personal", ignoreCase = true) ||
            it.contains("learn", ignoreCase = true) ||
            it.contains("history", ignoreCase = true)
        }
      )
    }
}
