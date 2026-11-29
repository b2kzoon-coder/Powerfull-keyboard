package com.example.voice.v3

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.settings.KeyboardPreferencesRepository
import com.example.theme.KeyboardThemePreset
import java.io.File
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
class VoiceV3Phase1DatabaseTest {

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
        maxWordCacheEntries = 32,
        maxPhraseCacheEntries = 16,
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
  // 1. DATABASE CREATION & FOUR PROFILE SPECIFICATIONS
  // ===========================================================================

  @Test
  fun `database creation initializes tables and four profile specifications without personal learning`() =
    runBlocking {
      assertNotNull(database)
      assertNotNull(dao)

      // Verify all 4 target profile capacities total 75,000 words + 50,000 phrases = 125,000 entries
      assertEquals(4, DictionaryProfileSpec.entries.size)
      assertEquals(15_000, DictionaryProfileSpec.CHITTAGONIAN.targetWordCapacity)
      assertEquals(15_000, DictionaryProfileSpec.CHITTAGONIAN.targetPhraseCapacity)
      assertEquals("Bengali Unicode", DictionaryProfileSpec.CHITTAGONIAN.outputFormat)

      assertEquals(20_000, DictionaryProfileSpec.STANDARD_BENGALI.targetWordCapacity)
      assertEquals(15_000, DictionaryProfileSpec.STANDARD_BENGALI.targetPhraseCapacity)
      assertEquals("Bengali Unicode", DictionaryProfileSpec.STANDARD_BENGALI.outputFormat)

      assertEquals(20_000, DictionaryProfileSpec.BANGLISH.targetWordCapacity)
      assertEquals(10_000, DictionaryProfileSpec.BANGLISH.targetPhraseCapacity)
      assertEquals("Roman Banglish", DictionaryProfileSpec.BANGLISH.outputFormat)

      assertEquals(20_000, DictionaryProfileSpec.HINDI_HINGLISH.targetWordCapacity)
      assertEquals(10_000, DictionaryProfileSpec.HINDI_HINGLISH.targetPhraseCapacity)
      assertEquals("Roman Hinglish", DictionaryProfileSpec.HINDI_HINGLISH.outputFormat)

      val sumWords = DictionaryProfileSpec.entries.sumOf { it.targetWordCapacity }
      val sumPhrases = DictionaryProfileSpec.entries.sumOf { it.targetPhraseCapacity }
      assertEquals(DictionaryProfileSpec.TOTAL_TARGET_WORDS, sumWords)
      assertEquals(DictionaryProfileSpec.TOTAL_TARGET_PHRASES, sumPhrases)
      assertEquals(DictionaryProfileSpec.TOTAL_TARGET_ENTRIES, sumWords + sumPhrases)

      // Trigger table initialization and verify that no personal learning table exists
      assertEquals(0, dao.countAllWords())
      assertEquals(0, dao.countAllPhrases())

      val sqliteDb = database.openHelper.readableDatabase
      val tableNames = mutableListOf<String>()
      sqliteDb.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
        while (cursor.moveToNext()) {
          tableNames.add(cursor.getString(0))
        }
      }
      assertTrue(tableNames.contains("dictionary_words"))
      assertTrue(tableNames.contains("dictionary_phrases"))
      assertTrue(tableNames.contains("dictionary_version_metadata"))
      assertFalse(
        "Personal learning tables must be strictly excluded",
        tableNames.any { it.contains("personal", ignoreCase = true) || it.contains("learn", ignoreCase = true) },
      )
    }

  // ===========================================================================
  // 2. ENTITY INSERTION AND RETRIEVAL
  // ===========================================================================

  @Test
  fun `entity insertion and retrieval works across all four dictionary profiles`() = runBlocking {
    val ctgWord =
      DictionaryWordEntity(
        languageId = "ctg",
        normalizedWord = "কডে",
        nativeWord = "কডে",
        targetOutput = "kode",
        alternativeSpelling = "কডেয়",
        phoneticVariant = "kd",
        partOfSpeech = "interrogative",
        isVerified = true,
        priorityWeight = 900,
      )
    val bnWord =
      DictionaryWordEntity(
        languageId = "bn",
        normalizedWord = "গেছিলি",
        nativeWord = "গেছিলি",
        targetOutput = "গেছিলি",
        alternativeSpelling = "গিয়েছিলি",
        phoneticVariant = "gchl",
        partOfSpeech = "verb",
        isVerified = true,
        priorityWeight = 850,
      )
    val banglishWord =
      DictionaryWordEntity(
        languageId = "banglish",
        normalizedWord = "ভালো",
        nativeWord = "ভালো",
        targetOutput = "bhalo",
        alternativeSpelling = "ভাল",
        phoneticVariant = "bhl",
        partOfSpeech = "adjective",
        isVerified = true,
        priorityWeight = 950,
      )
    val hinglishWord =
      DictionaryWordEntity(
        languageId = "hinglish",
        normalizedWord = "कैसे",
        nativeWord = "कैसे",
        targetOutput = "kaise",
        alternativeSpelling = "कैसा",
        phoneticVariant = "ks",
        partOfSpeech = "interrogative",
        isVerified = true,
        priorityWeight = 920,
      )

    assertTrue(repository.insertWordIfAbsent(ctgWord))
    assertTrue(repository.insertWordIfAbsent(bnWord))
    assertTrue(repository.insertWordIfAbsent(banglishWord))
    assertTrue(repository.insertWordIfAbsent(hinglishWord))

    assertEquals("kode", manager.findWord("ctg", "কডে")?.targetOutput)
    assertEquals("গেছিলি", manager.findWord("bn", "গেছিলি")?.targetOutput)
    assertEquals("bhalo", manager.findWord("banglish", "ভালো")?.targetOutput)
    assertEquals("kaise", manager.findWord("hinglish", "कैसे")?.targetOutput)
  }

  // ===========================================================================
  // 3. INDEXED LOOKUP VERIFICATION (EXPLAIN QUERY PLAN + ALT & PHONETIC)
  // ===========================================================================

  @Test
  fun `indexed lookups exist in SQLite and resolve normalized alternative and phonetic queries`() =
    runBlocking {
      repository.insertWordIfAbsent(
        DictionaryWordEntity(
          languageId = "banglish",
          normalizedWord = "ভালো",
          nativeWord = "ভালো",
          targetOutput = "bhalo",
          alternativeSpelling = "ভাল",
          phoneticVariant = "bhalo_phonetic",
          isVerified = true,
          priorityWeight = 950,
        )
      )
      repository.insertPhraseIfAbsent(
        DictionaryPhraseEntity(
          languageId = "ctg",
          anchorWord = "অঁনে",
          tokenCount = 3,
          normalizedPhrase = "অঁনে কডে যার",
          targetOutputPhrase = "One kode jaar",
          alternativePhrase = "অনে কডে যার",
          phoneticVariant = "one_kode_jaar",
          isInterrogative = true,
          isVerified = true,
          priorityWeight = 960,
        )
      )

      // 1. Verify alternative spelling & phonetic variant queries for words
      val altWordMatches = repository.lookupByAlternativeSpelling("banglish", "ভাল")
      assertEquals(1, altWordMatches.size)
      assertEquals("bhalo", altWordMatches.first().targetOutput)

      val phoneticWordMatches = repository.lookupByPhoneticVariant("banglish", "bhalo_phonetic")
      assertEquals(1, phoneticWordMatches.size)
      assertEquals("bhalo", phoneticWordMatches.first().targetOutput)

      // 2. Verify alternative spelling & phonetic variant queries for phrases
      val altPhraseMatches = repository.lookupPhrasesByAlternativeSpelling("ctg", "অনে কডে যার")
      assertEquals(1, altPhraseMatches.size)
      assertEquals("One kode jaar", altPhraseMatches.first().targetOutputPhrase)

      val phoneticPhraseMatches =
        repository.lookupPhrasesByPhoneticVariant("ctg", "one_kode_jaar")
      assertEquals(1, phoneticPhraseMatches.size)
      assertEquals("One kode jaar", phoneticPhraseMatches.first().targetOutputPhrase)

      // 3. Verify all expected indexes exist in sqlite_master and are used by EXPLAIN QUERY PLAN
      val sqliteDb = database.openHelper.readableDatabase
      val indexNames = mutableSetOf<String>()
      sqliteDb.query("SELECT name FROM sqlite_master WHERE type='index'").use { cursor ->
        while (cursor.moveToNext()) {
          indexNames.add(cursor.getString(0))
        }
      }
      assertTrue(indexNames.contains("idx_words_lang_norm_unique"))
      assertTrue(indexNames.contains("idx_words_lang_norm_verified"))
      assertTrue(indexNames.contains("idx_words_lang_verified"))
      assertTrue(indexNames.contains("idx_words_lang_alt_spelling"))
      assertTrue(indexNames.contains("idx_words_lang_phonetic"))
      assertTrue(indexNames.contains("idx_phrases_lang_norm_unique"))
      assertTrue(indexNames.contains("idx_phrases_lang_anchor"))
      assertTrue(indexNames.contains("idx_phrases_lang_verified"))
      assertTrue(indexNames.contains("idx_phrases_lang_alt"))
      assertTrue(indexNames.contains("idx_phrases_lang_phonetic"))

      val queryPlanDetails = StringBuilder()
      sqliteDb
        .query(
          "EXPLAIN QUERY PLAN SELECT * FROM dictionary_words WHERE language_id = 'banglish' AND normalized_word = 'ভালো' AND is_verified = 1"
        )
        .use { cursor ->
          while (cursor.moveToNext()) {
            queryPlanDetails.append(cursor.getString(cursor.columnCount - 1)).append(" ")
          }
        }
      assertTrue(
        "Query plan must use an index: $queryPlanDetails",
        queryPlanDetails.toString().contains("USING INDEX", ignoreCase = true) ||
          queryPlanDetails.toString().contains("idx_words_lang_norm", ignoreCase = true),
      )
    }

  // ===========================================================================
  // 4. DUPLICATE PREVENTION
  // ===========================================================================

  @Test
  fun `duplicate prevention rejects duplicate words and phrases within same language profile`() =
    runBlocking {
      val word1 =
        DictionaryWordEntity(
          languageId = "banglish",
          normalizedWord = "অবস্থা",
          nativeWord = "অবস্থা",
          targetOutput = "obostha",
          isVerified = true,
        )
      val duplicateWord =
        DictionaryWordEntity(
          languageId = "banglish",
          normalizedWord = "  অবস্থা? ",
          nativeWord = "অবস্থা",
          targetOutput = "obostha_duplicate",
          isVerified = true,
        )

      assertTrue(repository.insertWordIfAbsent(word1))
      assertFalse(repository.insertWordIfAbsent(duplicateWord))
      assertEquals(1, repository.countWords("banglish"))
      assertEquals("obostha", manager.findWord("banglish", "অবস্থা")?.targetOutput)

      // Batch duplicate prevention
      val batchCount =
        repository.insertWordsBatchIgnoreDuplicates(
          listOf(
            word1,
            duplicateWord,
            DictionaryWordEntity(
              languageId = "banglish",
              normalizedWord = "কালকে",
              nativeWord = "কালকে",
              targetOutput = "kalke",
              isVerified = true,
            ),
          )
        )
      assertEquals(1, batchCount)
      assertEquals(2, repository.countWords("banglish"))

      // Phrase duplicate prevention
      val phrase1 =
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তোর",
          tokenCount = 3,
          normalizedPhrase = "তোর কি অবস্থা",
          targetOutputPhrase = "Tor ki obostha",
          isVerified = true,
        )
      val duplicatePhrase =
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তোর",
          tokenCount = 3,
          normalizedPhrase = " তোর   কি অবস্থা? ",
          targetOutputPhrase = "Duplicate phrase",
          isVerified = true,
        )
      assertTrue(repository.insertPhraseIfAbsent(phrase1))
      assertFalse(repository.insertPhraseIfAbsent(duplicatePhrase))
      assertEquals(1, repository.countPhrases("banglish"))
    }

  // ===========================================================================
  // 5. LANGUAGE-SPECIFIC FILTERING & VERIFIED vs. UNVERIFIED SEPARATION
  // ===========================================================================

  @Test
  fun `language filtering and verified separation strictly isolate records`() = runBlocking {
    // Same Bengali word 'তুই' in three profiles produces distinct profile-specific outputs
    repository.insertWordIfAbsent(
      DictionaryWordEntity(
        languageId = "ctg",
        normalizedWord = "তুই",
        nativeWord = "তুই",
        targetOutput = "Tui",
        isVerified = true,
      )
    )
    repository.insertWordIfAbsent(
      DictionaryWordEntity(
        languageId = "bn",
        normalizedWord = "তুই",
        nativeWord = "তুই",
        targetOutput = "তুই",
        isVerified = true,
      )
    )
    repository.insertWordIfAbsent(
      DictionaryWordEntity(
        languageId = "banglish",
        normalizedWord = "তুই",
        nativeWord = "তুই",
        targetOutput = "tui",
        isVerified = true,
      )
    )

    // Unverified candidate in ctg
    repository.insertWordIfAbsent(
      DictionaryWordEntity(
        languageId = "ctg",
        normalizedWord = "অযাচিতশব্দ",
        nativeWord = "অযাচিতশব্দ",
        targetOutput = "unverified_output",
        isVerified = false,
      )
    )

    assertEquals("Tui", manager.findWord("ctg", "তুই")?.targetOutput)
    assertEquals("তুই", manager.findWord("bn", "তুই")?.targetOutput)
    assertEquals("tui", manager.findWord("banglish", "তুই")?.targetOutput)
    assertNull(manager.findWord("hinglish", "তুই"))

    // Verified-only lookup MUST NOT return unverified entry
    assertNull(manager.findWord("ctg", "অযাচিতশব্দ", verifiedOnly = true))
    assertEquals(0, manager.getCachedWordCount() - 3) // Unverified entry never cached

    // Explicit audit lookup (verifiedOnly = false) can inspect unverified entry without caching it
    val unverifiedInspect = manager.findWord("ctg", "অযাচিতশব্দ", verifiedOnly = false)
    assertNotNull(unverifiedInspect)
    assertFalse(unverifiedInspect!!.isVerified)
    assertEquals(1, repository.countWords("ctg", verifiedOnly = true))
    assertEquals(2, repository.countWords("ctg", verifiedOnly = false))
  }

  // ===========================================================================
  // 6. PHRASE LOOKUP & LONGEST N-GRAM SENTENCE MATCHING
  // ===========================================================================

  @Test
  fun `phrase lookup prioritizes longest verified multi-word phrase match`() = runBlocking {
    repository.insertPhrasesBatchIgnoreDuplicates(
      listOf(
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তুই",
          tokenCount = 2,
          normalizedPhrase = "তুই কি",
          targetOutputPhrase = "Tui ki",
          isVerified = true,
          priorityWeight = 700,
        ),
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তুই",
          tokenCount = 4,
          normalizedPhrase = "তুই কি ওখানে গেছিলি",
          targetOutputPhrase = "Tui ki okhane gechili",
          isInterrogative = true,
          isVerified = true,
          priorityWeight = 950,
        ),
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তোর",
          tokenCount = 3,
          normalizedPhrase = "তোর কি অবস্থা",
          targetOutputPhrase = "Tor ki obostha",
          isInterrogative = true,
          isVerified = true,
          priorityWeight = 940,
        ),
        // Unverified longer phrase that must be ignored
        DictionaryPhraseEntity(
          languageId = "banglish",
          anchorWord = "তুই",
          tokenCount = 5,
          normalizedPhrase = "তুই কি ওখানে গেছিলি কালকে",
          targetOutputPhrase = "Unverified phrase",
          isVerified = false,
          priorityWeight = 999,
        ),
      )
    )

    val exact = manager.findPhrase("banglish", "তুই কি ওখানে গেছিলি?")
    assertNotNull(exact)
    assertEquals("Tui ki okhane gechili", exact?.targetOutputPhrase)

    val matchedInSentence =
      manager.findMatchingPhrasesInSentence(
        languageId = "banglish",
        sentence = "তুই কি ওখানে গেছিলি কালকে তোর কি অবস্থা",
      )
    assertEquals(2, matchedInSentence.size)
    assertEquals("Tui ki okhane gechili", matchedInSentence[0].targetOutputPhrase)
    assertEquals("Tor ki obostha", matchedInSentence[1].targetOutputPhrase)
  }

  // ===========================================================================
  // 7. DATABASE VERSIONING & INTEGRITY VERIFICATION
  // ===========================================================================

  @Test
  fun `dictionary version manager tracks installed versions and verifies profile integrity`() =
    runBlocking {
      assertEquals(0, versionManager.getInstalledVersion("hinglish"))
      assertTrue(versionManager.verifyProfileIntegrity("hinglish"))

      val words =
        listOf(
          DictionaryWordEntity(
            languageId = "hinglish",
            normalizedWord = "तुम",
            nativeWord = "तुम",
            targetOutput = "tum",
            isVerified = true,
          ),
          DictionaryWordEntity(
            languageId = "hinglish",
            normalizedWord = "कैसे",
            nativeWord = "कैसे",
            targetOutput = "kaise",
            isVerified = true,
          ),
        )
      val phrases =
        listOf(
          DictionaryPhraseEntity(
            languageId = "hinglish",
            anchorWord = "तुम",
            tokenCount = 3,
            normalizedPhrase = "तुम कैसे हो",
            targetOutputPhrase = "Tum kaise ho",
            isInterrogative = true,
            isVerified = true,
          )
        )

      val installResult =
        manager.installProfileBatchAtomically(
          languageId = "hinglish",
          dictionaryVersion = 1,
          words = words,
          phrases = phrases,
        )
      assertTrue(installResult is DictionaryInstallResult.Success)
      assertEquals(1, versionManager.getInstalledVersion("hinglish"))
      assertTrue(versionManager.verifyProfileIntegrity("hinglish"))

      val metadata = versionManager.getProfileMetadata("hinglish")
      assertNotNull(metadata)
      assertEquals(2, metadata?.verifiedWordCount)
      assertEquals(0, metadata?.unverifiedWordCount)
      assertEquals(1, metadata?.verifiedPhraseCount)
      assertEquals(20_000, metadata?.targetWordCapacity)
      assertEquals(10_000, metadata?.targetPhraseCapacity)
      assertEquals("Roman Hinglish", metadata?.outputFormat)

      // Reject version downgrade by default
      val downgradeResult =
        manager.installProfileBatchAtomically(
          languageId = "hinglish",
          dictionaryVersion = 0,
          words = words,
          phrases = phrases,
        )
      assertTrue(downgradeResult is DictionaryInstallResult.Rejected)
    }

  // ===========================================================================
  // 8. MIGRATION SAFETY (NON-DESTRUCTIVE MIGRATION_1_2)
  // ===========================================================================

  @Test
  fun `explicit MIGRATION_1_2 preserves existing v1 dictionary rows without destructive drop`() {
    val dbFile: File = context.getDatabasePath("test_voice_v3_migration.db")
    if (dbFile.exists()) dbFile.delete()
    dbFile.parentFile?.mkdirs()

    try {
      // 1. Create a v1 SQLite database and insert a verified word row
      SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { v1Db ->
        v1Db.version = 1
        v1Db.execSQL(
          """
          CREATE TABLE IF NOT EXISTS `dictionary_words` (
            `word_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `language_id` TEXT NOT NULL,
            `normalized_word` TEXT NOT NULL,
            `native_word` TEXT NOT NULL,
            `target_output` TEXT NOT NULL,
            `alternative_spelling` TEXT NOT NULL,
            `phonetic_variant` TEXT NOT NULL,
            `part_of_speech` TEXT NOT NULL,
            `is_verified` INTEGER NOT NULL,
            `priority_weight` INTEGER NOT NULL,
            `dictionary_version` INTEGER NOT NULL
          )
          """.trimIndent()
        )
        v1Db.execSQL(
          """
          INSERT INTO `dictionary_words` (
            `language_id`, `normalized_word`, `native_word`, `target_output`,
            `alternative_spelling`, `phonetic_variant`, `part_of_speech`,
            `is_verified`, `priority_weight`, `dictionary_version`
          ) VALUES ('ctg', 'আঁই', 'আঁই', 'Aai', 'আই', 'aai', 'pronoun', 1, 950, 1)
          """.trimIndent()
        )
      }

      // 2. Run explicit MIGRATION_1_2 via SupportSQLiteOpenHelper
      val callback =
        object : SupportSQLiteOpenHelper.Callback(2) {
          override fun onCreate(db: SupportSQLiteDatabase) {}

          override fun onUpgrade(
            db: SupportSQLiteDatabase,
            oldVersion: Int,
            newVersion: Int,
          ) {
            if (oldVersion == 1 && newVersion == 2) {
              VoiceV3DictionaryDatabase.MIGRATION_1_2.migrate(db)
            }
          }
        }
      val config =
        SupportSQLiteOpenHelper.Configuration.builder(context)
          .name(dbFile.absolutePath)
          .callback(callback)
          .build()
      FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
        val migratedDb = helper.writableDatabase
        assertEquals(2, migratedDb.version)

        // Verify pre-existing v1 row survived migration intact
        migratedDb
          .query(
            "SELECT target_output FROM dictionary_words WHERE language_id = 'ctg' AND normalized_word = 'আঁই'"
          )
          .use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Aai", cursor.getString(0))
          }
      }
    } finally {
      dbFile.delete()
    }
  }

  // ===========================================================================
  // 9. ATOMIC DICTIONARY INSTALLATION & SAFE ROLLBACK
  // ===========================================================================

  @Test
  fun `atomic dictionary installation rejects invalid batches without partial changes and supports safe rollback`() =
    runBlocking {
      // 1. Install v1 verified baseline for Chittagonian
      val v1Words =
        listOf(
          DictionaryWordEntity(
            languageId = "ctg",
            normalizedWord = "আঁই",
            nativeWord = "আঁই",
            targetOutput = "Aai",
            isVerified = true,
          ),
          DictionaryWordEntity(
            languageId = "ctg",
            normalizedWord = "কডে",
            nativeWord = "কডে",
            targetOutput = "kode",
            isVerified = true,
          ),
        )
      val v1Phrases =
        listOf(
          DictionaryPhraseEntity(
            languageId = "ctg",
            anchorWord = "তুই",
            tokenCount = 3,
            normalizedPhrase = "তুই কডে যার",
            targetOutputPhrase = "Tui kode jaar",
            isVerified = true,
          )
        )

      val v1Result =
        manager.installProfileBatchAtomically(
          languageId = "ctg",
          dictionaryVersion = 1,
          words = v1Words,
          phrases = v1Phrases,
        )
      assertTrue(v1Result is DictionaryInstallResult.Success)
      assertEquals("Aai", manager.findWord("ctg", "আঁই")?.targetOutput)

      // 2. Attempt an invalid v2 installation containing a malformed entry (blank targetOutput)
      val malformedWords =
        listOf(
          DictionaryWordEntity(
            languageId = "ctg",
            normalizedWord = "আঁই",
            nativeWord = "আঁই",
            targetOutput = "Corrupted_Aai",
            isVerified = true,
          ),
          DictionaryWordEntity(
            languageId = "ctg",
            normalizedWord = "বদ্দা",
            nativeWord = "বদ্দা",
            targetOutput = "   ", // Malformed blank output
            isVerified = true,
          ),
        )
      val rejectedResult =
        manager.installProfileBatchAtomically(
          languageId = "ctg",
          dictionaryVersion = 2,
          words = malformedWords,
          phrases = emptyList(),
        )
      assertTrue(rejectedResult is DictionaryInstallResult.Rejected)

      // Verify v1 data was NOT modified or partially overwritten
      assertEquals(1, versionManager.getInstalledVersion("ctg"))
      assertEquals("Aai", manager.findWord("ctg", "আঁই")?.targetOutput)
      assertEquals("Tui kode jaar", manager.findPhrase("ctg", "তুই কডে যার")?.targetOutputPhrase)

      // 3. Install a valid v2 batch, then test safe rollback to v1 snapshot
      val v2Words =
        listOf(
          DictionaryWordEntity(
            languageId = "ctg",
            normalizedWord = "আঁই",
            nativeWord = "আঁই",
            targetOutput = "Aai_v2",
            isVerified = true,
          )
        )
      val v2Result =
        manager.installProfileBatchAtomically(
          languageId = "ctg",
          dictionaryVersion = 2,
          words = v2Words,
          phrases = emptyList(),
        )
      assertTrue(v2Result is DictionaryInstallResult.Success)
      assertEquals(2, versionManager.getInstalledVersion("ctg"))
      assertEquals("Aai_v2", manager.findWord("ctg", "আঁই")?.targetOutput)

      // Roll back to v1 snapshot
      assertTrue(manager.rollbackProfile("ctg"))
      assertEquals(1, versionManager.getInstalledVersion("ctg"))
      assertEquals("Aai", manager.findWord("ctg", "আঁই")?.targetOutput)
      assertEquals("kode", manager.findWord("ctg", "কডে")?.targetOutput)
      assertEquals("Tui kode jaar", manager.findPhrase("ctg", "তুই কডে যার")?.targetOutputPhrase)
    }

  // ===========================================================================
  // 10. EMPTY DATABASE HANDLING & BOUNDED LRU CACHE
  // ===========================================================================

  @Test
  fun `empty database handling returns safely and bounded LRU cache respects capacity limits`() =
    runBlocking {
      // Empty database lookups
      assertNull(manager.findWord("ctg", "অজানা"))
      assertNull(manager.findWord("bn", ""))
      assertNull(manager.findWord("unsupported_lang", "test"))
      assertNull(manager.findPhrase("banglish", "অজানা বাক্য"))
      assertTrue(manager.findVerifiedWordsBatch("hinglish", listOf("एक", "दो")).isEmpty())
      assertTrue(manager.findMatchingPhrasesInSentence("ctg", "অঁনে কডে যার").isEmpty())

      // Bounded LRU cache eviction (maxWordCacheEntries = 32 in setUp)
      val fortyWords =
        (1..40).map { idx ->
          DictionaryWordEntity(
            languageId = "banglish",
            normalizedWord = "শব্দ_$idx",
            nativeWord = "শব্দ_$idx",
            targetOutput = "shobdo_$idx",
            isVerified = true,
          )
        }
      assertEquals(40, repository.insertWordsBatchIgnoreDuplicates(fortyWords))

      for (idx in 1..40) {
        assertEquals("shobdo_$idx", manager.findWord("banglish", "শব্দ_$idx")?.targetOutput)
      }
      assertTrue(
        "LRU cache size (${manager.getCachedWordCount()}) must never exceed maxWordCacheEntries (32)",
        manager.getCachedWordCount() <= 32,
      )

      manager.trimMemory()
      assertTrue(
        "trimMemory must reduce cache size to <= 16",
        manager.getCachedWordCount() <= 16,
      )

      manager.clearCache()
      assertEquals(0, manager.getCachedWordCount())
    }

  // ===========================================================================
  // 11. EXISTING SHAREDPREFERENCES & LANGUAGE MODE PRESERVATION
  // ===========================================================================

  @Test
  fun `existing SharedPreferences and 4 permanent language modes remain completely untouched`() =
    runBlocking {
      val prefsRepo = KeyboardPreferencesRepository.getInstance(context)
      prefsRepo.setThemePreset(KeyboardThemePreset.OLED_BLACK)
      prefsRepo.setShowNumberRow(true)
      prefsRepo.setVoiceAutoPunctuation(true)
      prefsRepo.setActiveLanguageId(LanguageManager.ID_BANGLISH)

      // Perform dictionary operations and rollbacks
      manager.installProfileBatchAtomically(
        languageId = "banglish",
        dictionaryVersion = 1,
        words =
          listOf(
            DictionaryWordEntity(
              languageId = "banglish",
              normalizedWord = "ভালো",
              nativeWord = "ভালো",
              targetOutput = "bhalo",
              isVerified = true,
            )
          ),
        phrases = emptyList(),
      )
      manager.rollbackProfile("banglish")

      // Verify existing SharedPreferences were not deleted, replaced, or mutated
      val currentConfig = prefsRepo.config.value
      assertEquals(KeyboardThemePreset.OLED_BLACK, currentConfig.themePreset)
      assertTrue(currentConfig.showNumberRow)
      assertTrue(currentConfig.voiceAutoPunctuation)
      assertEquals(LanguageManager.ID_BANGLISH, currentConfig.activeLanguageId)

      // Verify all 4 permanent language modes in LanguageManager remain intact
      val languageManager = LanguageManager()
      val available = languageManager.availableLanguages.value
      assertEquals(4, available.size)
      assertEquals(LanguageManager.ID_ENGLISH, available[0].id)
      assertEquals(LanguageManager.ID_BANGLA_PROBHAT, available[1].id)
      assertEquals(LanguageManager.ID_BANGLISH, available[2].id)
      assertEquals(LanguageManager.ID_HINDI_HINGLISH, available[3].id)
    }
}
