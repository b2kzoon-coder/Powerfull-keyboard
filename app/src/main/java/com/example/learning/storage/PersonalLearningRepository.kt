package com.example.learning.storage

import android.content.Context
import android.view.inputmethod.EditorInfo
import androidx.room.withTransaction
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.privacy.PersonalLearningPrivacyGuard
import com.example.learning.privacy.SensitiveTokenFilter
import com.example.learning.backup.BackupImportMode
import com.example.learning.backup.BackupImportResult
import com.example.learning.backup.BackupOperationStatus
import com.example.learning.backup.PersonalLearningBackupCrypto
import com.example.learning.backup.PersonalLearningBackupPayload
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Thread-safe, offline, encrypted repository facade for Personal Learning local storage.
 *
 * Design & Security Guarantees:
 * - Lazy initialization: database is NEVER opened at app or IME startup until explicitly invoked.
 * - Off-Main-Thread execution: every database operation executes on [ioDispatcher] (default
 *   [Dispatchers.IO]) and rejects Main Thread execution.
 * - Privacy integration: enforces [DirectBootGuard], [PersonalLearningPrivacyGuard], and
 *   [SensitiveTokenFilter] before persisting any word, phrase, or correction.
 * - Language isolation: normalizes every `languageId` via [LanguageManager.normalizeLanguageId].
 * - Bounded queries: every read query enforces [MAX_QUERY_LIMIT] to keep RAM usage strictly bounded.
 * - Fail-closed: never silently falls back to plaintext SQLite, never resets encryption keys, and
 *   never destroys existing user data on error.
 * - Zero raw-text logging.
 */
class PersonalLearningRepository(
  context: Context,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val keyManager: LearningKeyManager = LearningKeyManager(),
  private val factoryProvider: EncryptedOpenHelperFactoryProvider = DefaultSqlCipherFactoryProvider,
  private val databaseFileOverride: File? = null,
) {

  private val appContext: Context = context.applicationContext ?: context
  private val initMutex = Mutex()

  @Volatile
  private var database: EncryptedLearningDatabase? = null

  /**
   * Returns true if the encrypted database has already been initialized and is currently open.
   */
  fun isInitialized(): Boolean = database?.isOpen == true

  /**
   * Returns true if the encrypted SQLite database file already exists on disk (or is currently open).
   */
  fun hasPersistedDatabaseFile(): Boolean {
    if (isInitialized()) return true
    val targetFile =
      databaseFileOverride ?: EncryptedLearningDatabase.resolveDatabaseFile(appContext)
    return targetFile.exists()
  }

  /**
   * Inserts or updates a normalized learned word for [languageId] inside an atomic transaction.
   * Rejects sensitive/invalid tokens and locked Direct Boot state before touching the database.
   */
  suspend fun upsertLearnedWord(
    languageId: String,
    rawWord: String,
    accepted: Boolean = false,
    editorInfo: EditorInfo? = null,
    timestampMs: Long = System.currentTimeMillis(),
  ): LearnedWordEntity =
    withContext(ioDispatcher) {
      enforceUnlockedAndOptionalField(editorInfo)
      val tokenDecision = SensitiveTokenFilter.evaluateToken(rawWord)
      if (!tokenDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = tokenDecision.rejectionReason)
      }
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val normalizedWord = normalizeLearningToken(rawWord)
      if (normalizedWord.isEmpty()) {
        throw LearningStorageException.PrivacyRejected()
      }
      val db = getOrOpenDatabase()
      db.learningDao().upsertWordAtomically(
        languageId = normalizedLang,
        normalizedWord = normalizedWord,
        acceptedDelta = if (accepted) 1 else 0,
        timestampMs = timestampMs,
      )
    }

  /**
   * Inserts or updates a short normalized phrase (strictly 2..3 safe words) for [languageId].
   * Explicitly rejects full sentences, paragraphs, raw messages, and raw voice transcripts.
   */
  suspend fun upsertLearnedPhrase(
    languageId: String,
    rawPhrase: String,
    editorInfo: EditorInfo? = null,
    timestampMs: Long = System.currentTimeMillis(),
  ): LearnedPhraseEntity =
    withContext(ioDispatcher) {
      enforceUnlockedAndOptionalField(editorInfo)
      val phraseDecision = SensitiveTokenFilter.evaluatePhrase(rawPhrase)
      if (!phraseDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = phraseDecision.rejectionReason)
      }
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val normalizedPhrase = normalizeLearningPhrase(rawPhrase)
      if (normalizedPhrase.isEmpty()) {
        throw LearningStorageException.PrivacyRejected()
      }
      val db = getOrOpenDatabase()
      db.learningDao().upsertPhraseAtomically(
        languageId = normalizedLang,
        normalizedPhrase = normalizedPhrase,
        timestampMs = timestampMs,
      )
    }

  /**
   * Inserts or updates a personal correction `(originalToken -> correctedToken)` for [languageId].
   * Both tokens must pass [SensitiveTokenFilter] so sensitive strings are never stored.
   */
  suspend fun upsertPersonalCorrection(
    languageId: String,
    rawOriginalToken: String,
    rawCorrectedToken: String,
    rejected: Boolean = false,
    editorInfo: EditorInfo? = null,
    timestampMs: Long = System.currentTimeMillis(),
  ): PersonalCorrectionEntity =
    withContext(ioDispatcher) {
      enforceUnlockedAndOptionalField(editorInfo)
      val origDecision = SensitiveTokenFilter.evaluateToken(rawOriginalToken)
      if (!origDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = origDecision.rejectionReason)
      }
      val corrDecision = SensitiveTokenFilter.evaluateToken(rawCorrectedToken)
      if (!corrDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = corrDecision.rejectionReason)
      }
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val normalizedOriginal = normalizeLearningToken(rawOriginalToken)
      val normalizedCorrected = normalizeLearningToken(rawCorrectedToken)
      if (normalizedOriginal.isEmpty() || normalizedCorrected.isEmpty() || normalizedOriginal == normalizedCorrected) {
        throw LearningStorageException.PrivacyRejected()
      }
      val db = getOrOpenDatabase()
      db.learningDao().upsertCorrectionAtomically(
        languageId = normalizedLang,
        originalToken = normalizedOriginal,
        correctedToken = normalizedCorrected,
        rejected = rejected,
        timestampMs = timestampMs,
      )
    }

  /**
   * Stage A -> Stage B atomic observation for a committed word.
   *
   * Newly observed words enter temporary `learning_candidates` storage and are promoted to
   * permanent `learned_words` only once [minUses] across [minSessions] distinct sessions are
   * satisfied. Already-learned words update `learned_words` directly.
   */
  suspend fun observeWordCandidate(
    languageId: String,
    rawWord: String,
    accepted: Boolean = false,
    editorInfo: EditorInfo? = null,
    timestampMs: Long = System.currentTimeMillis(),
    sessionId: Long = 1L,
    explicitSessionBoundary: Boolean = false,
    minUses: Int = 3,
    minSessions: Int = 2,
    sessionInactivityMs: Long = 30L * 60L * 1000L,
  ): WordObservationOutcome =
    withContext(ioDispatcher) {
      enforceUnlockedAndOptionalField(editorInfo)
      val tokenDecision = SensitiveTokenFilter.evaluateToken(rawWord)
      if (!tokenDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = tokenDecision.rejectionReason)
      }
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val normalizedWord = normalizeLearningToken(rawWord)
      if (normalizedWord.isEmpty()) {
        throw LearningStorageException.PrivacyRejected()
      }
      val db = getOrOpenDatabase()
      db.learningDao().observeWordCandidateAndMaybePromote(
        languageId = normalizedLang,
        normalizedWord = normalizedWord,
        acceptedDelta = if (accepted) 1 else 0,
        timestampMs = timestampMs,
        sessionId = sessionId,
        explicitSessionBoundary = explicitSessionBoundary,
        minUses = minUses,
        minSessions = minSessions,
        sessionInactivityMs = sessionInactivityMs,
      )
    }

  /**
   * Stage A -> Stage B atomic observation for a committed 2..3-word short phrase.
   *
   * Newly observed phrases enter temporary `learning_candidates` storage and are promoted to
   * permanent `learned_phrases` only once [minUses] across [minSessions] distinct sessions are
   * satisfied. Already-learned phrases update `learned_phrases` directly.
   */
  suspend fun observePhraseCandidate(
    languageId: String,
    rawPhrase: String,
    editorInfo: EditorInfo? = null,
    timestampMs: Long = System.currentTimeMillis(),
    sessionId: Long = 1L,
    explicitSessionBoundary: Boolean = false,
    minUses: Int = 3,
    minSessions: Int = 2,
    sessionInactivityMs: Long = 30L * 60L * 1000L,
  ): PhraseObservationOutcome =
    withContext(ioDispatcher) {
      enforceUnlockedAndOptionalField(editorInfo)
      val phraseDecision = SensitiveTokenFilter.evaluatePhrase(rawPhrase)
      if (!phraseDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(tokenReason = phraseDecision.rejectionReason)
      }
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val normalizedPhrase = normalizeLearningPhrase(rawPhrase)
      if (normalizedPhrase.isEmpty()) {
        throw LearningStorageException.PrivacyRejected()
      }
      val db = getOrOpenDatabase()
      db.learningDao().observePhraseCandidateAndMaybePromote(
        languageId = normalizedLang,
        normalizedPhrase = normalizedPhrase,
        timestampMs = timestampMs,
        sessionId = sessionId,
        explicitSessionBoundary = explicitSessionBoundary,
        minUses = minUses,
        minSessions = minSessions,
        sessionInactivityMs = sessionInactivityMs,
      )
    }

  suspend fun getCandidatesByLanguage(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearningCandidateEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getCandidatesByLanguage(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun countCandidatesForLanguage(languageId: String): Int =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().countCandidatesForLanguage(LanguageManager.normalizeLanguageId(languageId))
    }

  /**
   * Atomically expires stale unqualified candidates older than [cutoffTimestampMs] and enforces
   * the strict per-language candidate capacity cap [maxCandidates].
   *
   * Returns `(expiredCount, prunedExcessCount)`. Never touches permanent `learned_words`,
   * `learned_phrases`, or `personal_corrections`.
   */
  suspend fun expireAndPruneCandidates(
    languageId: String,
    cutoffTimestampMs: Long,
    maxCandidates: Int,
  ): Pair<Int, Int> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val db = getOrOpenDatabase()
      db.withTransaction {
        val dao = db.learningDao()
        val expired =
          if (cutoffTimestampMs > 0L) {
            dao.deleteExpiredCandidates(normalizedLang, cutoffTimestampMs)
          } else {
            0
          }
        val pruned =
          if (maxCandidates > 0) {
            dao.pruneExcessCandidates(normalizedLang, maxCandidates)
          } else {
            0
          }
        expired to pruned
      }
    }

  suspend fun getWordsByLanguage(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedWordEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getWordsByLanguage(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun getFrequentlyUsedWords(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedWordEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getFrequentlyUsedWords(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun getRecentlyUsedWords(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedWordEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getRecentlyUsedWords(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun getLearnedPhrases(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedPhraseEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getPhrasesByLanguage(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun getPersonalCorrections(
    languageId: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<PersonalCorrectionEntity> =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getCorrectionsByLanguage(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        limit = clampLimit(limit),
      )
    }

  suspend fun findWordsByPrefix(
    languageId: String,
    rawPrefix: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedWordEntity> =
    withContext(ioDispatcher) {
      val normalizedPrefix = normalizeLearningToken(rawPrefix)
      if (normalizedPrefix.isEmpty()) return@withContext emptyList()
      val db = getOrOpenDatabase()
      db.learningDao().findWordsByPrefix(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        prefixPattern = "${escapeLikePattern(normalizedPrefix)}%",
        limit = clampLimit(limit),
      )
    }

  suspend fun findPhrasesByPrefix(
    languageId: String,
    rawPrefix: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<LearnedPhraseEntity> =
    withContext(ioDispatcher) {
      val normalizedPrefix = normalizeLearningPhrase(rawPrefix)
      if (normalizedPrefix.isEmpty()) return@withContext emptyList()
      val db = getOrOpenDatabase()
      db.learningDao().findPhrasesByPrefix(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        prefixPattern = "${escapeLikePattern(normalizedPrefix)} %",
        limit = clampLimit(limit),
      )
    }

  suspend fun getCorrectionsForOriginalToken(
    languageId: String,
    rawOriginalToken: String,
    limit: Int = DEFAULT_QUERY_LIMIT,
  ): List<PersonalCorrectionEntity> =
    withContext(ioDispatcher) {
      val normalizedOriginal = normalizeLearningToken(rawOriginalToken)
      if (normalizedOriginal.isEmpty()) return@withContext emptyList()
      val db = getOrOpenDatabase()
      db.learningDao().getCorrectionsForOriginalToken(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        originalToken = normalizedOriginal,
        limit = clampLimit(limit),
      )
    }

  suspend fun countLanguageEntries(languageId: String): Triple<Int, Int, Int> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val db = getOrOpenDatabase()
      val dao = db.learningDao()
      Triple(
        dao.countWordsForLanguage(normalizedLang),
        dao.countPhrasesForLanguage(normalizedLang),
        dao.countCorrectionsForLanguage(normalizedLang),
      )
    }

  suspend fun pruneLanguageEntries(
    languageId: String,
    maxWords: Int,
    maxPhrases: Int,
    maxCorrections: Int,
  ) {
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val db = getOrOpenDatabase()
      db.withTransaction {
        val dao = db.learningDao()
        if (maxWords > 0) dao.pruneLeastUsedWords(normalizedLang, maxWords)
        if (maxPhrases > 0) dao.pruneLeastUsedPhrases(normalizedLang, maxPhrases)
        if (maxCorrections > 0) dao.pruneLeastUsedCorrections(normalizedLang, maxCorrections)
      }
    }
  }

  suspend fun deleteWordById(id: Long): Boolean =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().deleteWordById(id) > 0
    }

  suspend fun deletePhraseById(id: Long): Boolean =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().deletePhraseById(id) > 0
    }

  suspend fun deleteCorrectionById(id: Long): Boolean =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().deleteCorrectionById(id) > 0
    }

  /**
   * Atomically clears all learned words, phrases, corrections, and metadata for one [languageId]
   * without affecting any other language profile.
   */
  suspend fun clearLanguageData(languageId: String) {
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().clearLanguageAtomically(LanguageManager.normalizeLanguageId(languageId))
    }
  }

  /**
   * Atomically clears all Personal Learning records across all languages.
   * If [wipeVaultFiles] is true (explicit user-initiated full reset), also closes the DB and
   * removes encrypted DB files and wrapped key material.
   */
  suspend fun clearAllData(wipeVaultFiles: Boolean = false) {
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        throw LearningStorageException.DirectBootLocked()
      }
      initMutex.withLock {
        val current = database
        if (current != null && current.isOpen) {
          current.learningDao().clearAllAtomically()
        } else if (!wipeVaultFiles) {
          val opened = openDatabaseInternal()
          database = opened
          opened.learningDao().clearAllAtomically()
        }

        if (wipeVaultFiles) {
          runCatching { database?.close() }
          database = null
          val dbFile = databaseFileOverride ?: EncryptedLearningDatabase.resolveDatabaseFile(appContext)
          EncryptedLearningDatabase.deleteDatabaseArtifactsForUserReset(dbFile)
          keyManager.wipeKeyMaterialForUserReset(appContext)
        }
      }
    }
  }

  suspend fun upsertMetadata(
    languageId: String,
    learningEnabled: Boolean,
    lastMaintenanceAt: Long = System.currentTimeMillis(),
  ) {
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        throw LearningStorageException.DirectBootLocked()
      }
      val db = getOrOpenDatabase()
      db.learningDao().upsertMetadata(
        LearningMetadataEntity(
          languageId = LanguageManager.normalizeLanguageId(languageId),
          schemaVersion = EncryptedLearningDatabase.CURRENT_SCHEMA_VERSION,
          learningEnabled = learningEnabled,
          lastMaintenanceAt = lastMaintenanceAt,
        )
      )
    }
  }

  suspend fun getMetadata(languageId: String): LearningMetadataEntity? =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.learningDao().getMetadata(LanguageManager.normalizeLanguageId(languageId))
    }

  /**
   * Exports all learned words, phrases, approved corrections, and language metadata across all
   * languages into a clean portable [PersonalLearningBackupPayload] (Phase 7).
   */
  suspend fun exportAllLearningData(): PersonalLearningBackupPayload =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        throw LearningStorageException.DirectBootLocked()
      }
      val db = getOrOpenDatabase()
      val dao = db.learningDao()
      PersonalLearningBackupPayload(
        version = 1,
        appVersion = "2.0.5",
        exportedAt = System.currentTimeMillis(),
        metadata = dao.getAllMetadataForBackup(),
        words = dao.getAllWordsForBackup(),
        phrases = dao.getAllPhrasesForBackup(),
        corrections = dao.getAllCorrectionsForBackup(),
      )
    }

  /**
   * Restores Personal Learning data from [payload] using [mode] inside an atomic Room database transaction.
   *
   * Security & Integrity (Phase 7 Hardening):
   * - Validates and sanitizes every record in [payload] BEFORE opening or modifying the database.
   * - If any single record is invalid, rejects the entire import with [BackupOperationStatus.INVALID_DATA].
   * - In [BackupImportMode.MERGE], verifies inside the transaction that combined per-language counts
   *   do not exceed [maxWordsPerLanguage], [maxPhrasesPerLanguage], or [maxCorrectionsPerLanguage];
   *   if exceeded, throws [BackupCryptoException.ValidationError] so Room rolls back the entire transaction.
   */
  suspend fun restoreLearningData(
    payload: PersonalLearningBackupPayload,
    mode: BackupImportMode,
    maxWordsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningBackupCrypto.DEFAULT_MAX_CORRECTIONS_PER_LANGUAGE,
  ): BackupImportResult =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        return@withContext BackupImportResult(
          status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
          mode = mode,
          errorMessage = "Device storage is locked (Direct Boot).",
        )
      }
      val sanitizedPayload =
        try {
          PersonalLearningBackupCrypto.validateAndSanitizePayload(
            payload = payload,
            maxWordsPerLanguage = maxWordsPerLanguage,
            maxPhrasesPerLanguage = maxPhrasesPerLanguage,
            maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
          )
        } catch (e: com.example.learning.backup.BackupCryptoException.ValidationError) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_DATA,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_DATA,
            mode = mode,
            errorMessage = "Backup data validation failed: ${e.message}",
          )
        }

      try {
        val db = getOrOpenDatabase()
        db.withTransaction {
          val dao = db.learningDao()
          when (mode) {
            BackupImportMode.MERGE -> {
              dao.mergeAllFromBackup(
                words = sanitizedPayload.words,
                phrases = sanitizedPayload.phrases,
                corrections = sanitizedPayload.corrections,
                metadata = sanitizedPayload.metadata,
              )
              for (langId in com.example.learning.engine.OfflineLearningEngine.SUPPORTED_LANGUAGE_IDS) {
                val wordCount = dao.countWordsForLanguage(langId)
                if (wordCount > maxWordsPerLanguage) {
                  throw com.example.learning.backup.BackupCryptoException.ValidationError(
                    "Merged word count ($wordCount) for language '$langId' exceeds maximum allowed limit ($maxWordsPerLanguage).",
                  )
                }
                val phraseCount = dao.countPhrasesForLanguage(langId)
                if (phraseCount > maxPhrasesPerLanguage) {
                  throw com.example.learning.backup.BackupCryptoException.ValidationError(
                    "Merged phrase count ($phraseCount) for language '$langId' exceeds maximum allowed limit ($maxPhrasesPerLanguage).",
                  )
                }
                val correctionCount = dao.countCorrectionsForLanguage(langId)
                if (correctionCount > maxCorrectionsPerLanguage) {
                  throw com.example.learning.backup.BackupCryptoException.ValidationError(
                    "Merged correction count ($correctionCount) for language '$langId' exceeds maximum allowed limit ($maxCorrectionsPerLanguage).",
                  )
                }
              }
            }
            BackupImportMode.REPLACE -> {
              dao.replaceAllFromBackup(
                words = sanitizedPayload.words,
                phrases = sanitizedPayload.phrases,
                corrections = sanitizedPayload.corrections,
                metadata = sanitizedPayload.metadata,
              )
            }
          }
        }
        BackupImportResult(
          status = BackupOperationStatus.SUCCESS,
          mode = mode,
          importedWords = sanitizedPayload.words.size,
          importedPhrases = sanitizedPayload.phrases.size,
          importedCorrections = sanitizedPayload.corrections.size,
        )
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: com.example.learning.backup.BackupCryptoException.ValidationError) {
        BackupImportResult(
          status = BackupOperationStatus.INVALID_DATA,
          mode = mode,
          errorMessage = e.message,
        )
      } catch (e: Exception) {
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Failed to restore backup transactionally: ${e.message}",
        )
      }
    }


  /**
   * Executes [block] inside a single atomic Room database transaction.
   * Any thrown exception automatically rolls back all writes performed inside [block].
   */
  suspend fun <T> runAtomicTransaction(block: suspend (LearningStorageDao) -> T): T =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      db.withTransaction {
        block(db.learningDao())
      }
    }

  /**
   * Verifies encrypted database integrity (`PRAGMA quick_check`) off the Main Thread.
   */
  suspend fun verifyIntegrity(): Boolean =
    withContext(ioDispatcher) {
      val db = getOrOpenDatabase()
      EncryptedLearningDatabase.verifyIntegrity(db)
    }

  /**
   * Cleanly closes the encrypted database connection and releases native resources.
   */
  suspend fun close() {
    withContext(ioDispatcher) {
      initMutex.withLock {
        runCatching { database?.close() }
        database = null
      }
    }
  }

  private suspend fun getOrOpenDatabase(): EncryptedLearningDatabase {
    EncryptedLearningDatabase.assertNotMainThread()
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      throw LearningStorageException.DirectBootLocked()
    }
    val existing = database
    if (existing != null && existing.isOpen) {
      return existing
    }
    return initMutex.withLock {
      val rechecked = database
      if (rechecked != null && rechecked.isOpen) {
        rechecked
      } else {
        openDatabaseInternal().also { database = it }
      }
    }
  }

  private fun openDatabaseInternal(): EncryptedLearningDatabase {
    return EncryptedLearningDatabase.openEncrypted(
      context = appContext,
      keyManager = keyManager,
      factoryProvider = factoryProvider,
      databaseFileOverride = databaseFileOverride,
    )
  }

  private fun enforceUnlockedAndOptionalField(editorInfo: EditorInfo?) {
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      throw LearningStorageException.DirectBootLocked()
    }
    if (editorInfo != null) {
      val fieldDecision = PersonalLearningPrivacyGuard.evaluateInputField(editorInfo)
      if (!fieldDecision.allowed) {
        throw LearningStorageException.PrivacyRejected(fieldReason = fieldDecision.rejectionReason)
      }
    }
  }

  companion object {
    const val DEFAULT_QUERY_LIMIT = 100
    const val MAX_QUERY_LIMIT = 500
    private val RE_MULTI_SPACE = Regex("\\s+")

    private fun clampLimit(limit: Int): Int = limit.coerceIn(1, MAX_QUERY_LIMIT)

    internal fun escapeLikePattern(raw: String): String {
      if (raw.none { it == '\\' || it == '%' || it == '_' }) return raw
      val sb = StringBuilder(raw.length + 4)
      for (ch in raw) {
        if (ch == '\\' || ch == '%' || ch == '_') {
          sb.append('\\')
        }
        sb.append(ch)
      }
      return sb.toString()
    }

    /**
     * Normalizes a word consistently with `SmartSuggestionEngine.normalizeToken`:
     * Unicode NFC + lowercase + preservation of Bengali precomposed `য়`, `ড়`, `ঢ়`.
     */
    internal fun normalizeLearningToken(raw: String): String {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return ""
      var isPureAscii = true
      for (i in trimmed.indices) {
        if (trimmed[i].code >= 128) {
          isPureAscii = false
          break
        }
      }
      if (isPureAscii) return trimmed.lowercase(Locale.ROOT)
      val nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC).lowercase(Locale.ROOT)
      if (!nfc.contains('\u09BC')) return nfc
      return nfc
        .replace("\u09AF\u09BC", "\u09DF")
        .replace("\u09A1\u09BC", "\u09DC")
        .replace("\u09A2\u09BC", "\u09DD")
    }

    internal fun normalizeLearningPhrase(raw: String): String {
      return raw.trim()
        .split(RE_MULTI_SPACE)
        .filter { it.isNotEmpty() }
        .joinToString(" ") { normalizeLearningToken(it) }
    }
  }
}
