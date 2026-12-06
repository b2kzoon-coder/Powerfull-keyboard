package com.example.learning.engine

import android.content.Context
import android.view.inputmethod.EditorInfo
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.privacy.FieldRejectionReason
import com.example.learning.privacy.PersonalLearningPrivacyGuard
import com.example.learning.storage.CandidateTransitionStatus
import com.example.learning.storage.LearningCandidateEntity
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import com.example.learning.backup.AutoBackupState
import com.example.learning.backup.BackupCryptoException
import com.example.learning.backup.BackupExportResult
import com.example.learning.backup.BackupImportMode
import com.example.learning.backup.BackupImportResult
import com.example.learning.backup.BackupOperationStatus
import com.example.learning.backup.PersonalLearningAutoBackupManager
import com.example.learning.backup.PersonalLearningBackupCrypto
import com.example.learning.backup.PersonalLearningBackupSummary
import com.example.learning.backup.PersonalLearningSecurityManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Offline, privacy-first, encrypted Personal Learning Engine (v2.0.5 Phase 3–7 + Two-Stage Learning).
 *
 * Scope & Architectural Guarantees:
 * - 100% offline, deterministic, zero AI/ML, zero cloud sync, zero external APIs.
 * - Strictly gated behind explicit user consent ([PersonalLearningConsentStore], default OFF).
 *   When consent is disabled, this engine NEVER opens SQLCipher, NEVER accesses Android Keystore,
 *   and returns immediately with zero storage overhead.
 * - Enforces Phase 1 privacy guards ([DirectBootGuard], [PersonalLearningPrivacyGuard], and
 *   [com.example.learning.privacy.SensitiveTokenFilter]) before every storage write.
 * - Two-Stage Learning Architecture (Observed Words != Learned Words):
 *   - Stage A (`learning_candidates`): temporary encrypted staging for newly observed words and
 *     meaningful 2..3-word phrases. Never displayed on the Dashboard, never used for suggestions,
 *     and never exported in Phase 7 backups.
 *   - Stage B (`learned_words`, `learned_phrases`, `personal_corrections`): permanent qualified
 *     vocabulary promoted atomically only after repeated usage across distinct typing sessions.
 * - Phase 6 Adaptive Optimization: maintains a bounded, generation-invalidated in-memory LRU cache
 *   for [PersonalSuggestionContext] queries, invalidated strictly on Stage B mutations (never on
 *   Stage A candidate-only observations).
 * - Language-isolated across `en_US`, `bn_PROBHAT`, `bn_BANGLISH`, and `hi_HINGLISH`.
 * - Zero raw user text logging.
 */
class OfflineLearningEngine(
  context: Context,
  private val repository: PersonalLearningRepository = PersonalLearningRepository(context),
  val consentStore: PersonalLearningConsentStore = PersonalLearningConsentStore(context),
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val clock: () -> Long = { System.currentTimeMillis() },
  private val maxWordsPerLanguage: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE,
  private val maxPhrasesPerLanguage: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE,
  private val maxCorrectionsPerLanguage: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE,
  private val pruneEveryNWrites: Int = DEFAULT_PRUNE_CHECK_INTERVAL,
  val qualificationPolicy: LearningQualificationPolicy = LearningQualificationPolicy.DEFAULT,
  val securityManager: PersonalLearningSecurityManager =
    PersonalLearningSecurityManager.getInstance(context),
  val autoBackupManager: PersonalLearningAutoBackupManager =
    PersonalLearningAutoBackupManager(
      context = context,
      repository = repository,
      securityManager = securityManager,
      ioDispatcher = ioDispatcher,
      clock = clock,
    ),
) {

  private val appContext: Context = context.applicationContext ?: context
  private val writeCountersByLanguage = ConcurrentHashMap<String, AtomicInteger>()

  private val sessionLock = Any()
  private var currentSessionId: Long = 1L
  private var lastObservedEventAtMs: Long = Long.MIN_VALUE
  private var explicitSessionRequested: Boolean = false

  private val dedupLock = Any()
  private val recentCommitEventIds = ArrayDeque<String>(MAX_RECENT_COMMIT_EVENT_IDS + 1)
  private val recentCommitEventIdSet = HashSet<String>(MAX_RECENT_COMMIT_EVENT_IDS * 2)

  private data class ContextCacheKey(
    val generation: Long,
    val languageId: String,
    val normalizedActiveToken: String,
    val prevWord1: String,
    val prevWord2: String,
    val limit: Int,
    val timeBucket: Long,
  )

  private val contextCacheLock = Any()
  private val dataMutationGeneration = AtomicLong(1L)
  private val cacheHitCounter = AtomicLong(0L)
  private val cacheMissCounter = AtomicLong(0L)
  private val cacheInvalidationCounter = AtomicLong(0L)

  private val personalContextCache =
    object : LinkedHashMap<ContextCacheKey, PersonalSuggestionContext>(MAX_CONTEXT_CACHE_ENTRIES, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<ContextCacheKey, PersonalSuggestionContext>?,
      ): Boolean = size > MAX_CONTEXT_CACHE_ENTRIES
    }

  /**
   * Immediately invalidates the in-memory [PersonalSuggestionContext] LRU cache and advances the
   * monotonic mutation generation counter. Invoked automatically on every learning write or deletion.
   */
  fun invalidateSuggestionCache() {
    dataMutationGeneration.incrementAndGet()
    cacheInvalidationCounter.incrementAndGet()
    synchronized(contextCacheLock) {
      personalContextCache.clear()
    }
  }

  private fun notifyStageBMutationCommitted() {
    autoBackupManager.onStageBMutationCommitted(dataMutationGeneration.get())
  }

  /**
   * Returns the current monotonic mutation generation for cache coherence across
   * [com.example.suggestion.SmartSuggestionEngine].
   */
  fun getMutationGeneration(): Long = dataMutationGeneration.get()

  /**
   * Returns diagnostic cache statistics for Phase 6 performance and cache-invalidation tests.
   */
  fun getCacheStats(): PersonalContextCacheStats {
    val size = synchronized(contextCacheLock) { personalContextCache.size }
    return PersonalContextCacheStats(
      generation = dataMutationGeneration.get(),
      cacheSize = size,
      hitCount = cacheHitCounter.get(),
      missCount = cacheMissCounter.get(),
      invalidationCount = cacheInvalidationCounter.get(),
    )
  }

  /**
   * Explicitly advances the active typing session boundary (useful when a distinct typing session
   * lifecycle begins). Under normal typing, sessions also advance automatically whenever
   * [LearningQualificationPolicy.sessionInactivityMs] (default 30 minutes) elapses.
   */
  fun startNewTypingSession(): Long =
    synchronized(sessionLock) {
      currentSessionId += 1L
      explicitSessionRequested = true
      currentSessionId
    }

  private fun resolveSessionContext(
    timestampMs: Long,
    explicitSessionId: Long?,
  ): Pair<Long, Boolean> {
    if (explicitSessionId != null) {
      synchronized(sessionLock) {
        if (explicitSessionId > currentSessionId) {
          currentSessionId = explicitSessionId
        }
        lastObservedEventAtMs = maxOf(lastObservedEventAtMs, timestampMs)
      }
      return explicitSessionId to true
    }
    return synchronized(sessionLock) {
      val inactivityMs = qualificationPolicy.sessionInactivityMs
      if (
        lastObservedEventAtMs != Long.MIN_VALUE &&
          inactivityMs > 0L &&
          (timestampMs - lastObservedEventAtMs) >= inactivityMs
      ) {
        currentSessionId += 1L
      }
      lastObservedEventAtMs = maxOf(lastObservedEventAtMs, timestampMs)
      currentSessionId to explicitSessionRequested
    }
  }

  private fun isDuplicateCommitEvent(commitEventId: String?): Boolean {
    if (commitEventId.isNullOrBlank()) return false
    synchronized(dedupLock) {
      if (!recentCommitEventIdSet.add(commitEventId)) {
        return true
      }
      recentCommitEventIds.addLast(commitEventId)
      while (recentCommitEventIds.size > MAX_RECENT_COMMIT_EVENT_IDS) {
        val evicted = recentCommitEventIds.removeFirst()
        recentCommitEventIdSet.remove(evicted)
      }
      return false
    }
  }

  // =========================================================================
  // 1. Two-Stage Offline Vocabulary Learning & Frequency Tracking
  // =========================================================================

  /**
   * Observes a safely committed word for [languageId] through the Two-Stage Personal Learning
   * pipeline:
   * - Stage A (`learning_candidates`): newly observed words are staged in temporary encrypted
   *   candidate storage until they meet [qualificationPolicy] (`minWordUses` across
   *   `minWordSessions` distinct typing sessions).
   * - Stage B (`learned_words`): once qualified (or already previously learned), the word is
   *   promoted/updated atomically in `learned_words` and the suggestion cache is invalidated.
   *
   * Fails closed without opening the encrypted database whenever Direct Boot is locked, user
   * consent is not granted, learning is paused, the language is disabled, or the input field /
   * token fails privacy screening.
   */
  suspend fun recordCommittedWord(
    languageId: String,
    rawWord: String,
    editorInfo: EditorInfo?,
    acceptedFromSuggestion: Boolean = false,
    timestampMs: Long = clock(),
    explicitSessionId: Long? = null,
    commitEventId: String? = null,
  ): LearningOutcome =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val gateFailure = checkConsentAndUnlockGate(normalizedLang)
      if (gateFailure != null) return@withContext gateFailure

      if (isDuplicateCommitEvent(commitEventId)) {
        return@withContext LearningOutcome(
          status = LearningOperationStatus.SKIPPED_DUPLICATE_EVENT,
          languageId = normalizedLang,
        )
      }

      val consent = consentStore.currentState()
      val decision =
        PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
          context = appContext,
          editorInfo = editorInfo,
          candidateToken = rawWord,
          isLearningEnabled = consent.isLearningEnabled,
          isLearningPaused = consent.isLearningPaused,
        )
      if (!decision.allowed) {
        return@withContext LearningOutcome(
          status = mapPrivacyRejectionStatus(decision.fieldRejectionReason),
          languageId = normalizedLang,
          fieldRejectionReason = decision.fieldRejectionReason,
          tokenRejectionReason = decision.tokenRejectionReason,
        )
      }

      val (sessionId, isExplicitBoundary) = resolveSessionContext(timestampMs, explicitSessionId)

      try {
        val observation =
          repository.observeWordCandidate(
            languageId = normalizedLang,
            rawWord = rawWord,
            accepted = acceptedFromSuggestion,
            editorInfo = editorInfo,
            timestampMs = timestampMs,
            sessionId = sessionId,
            explicitSessionBoundary = isExplicitBoundary,
            minUses = qualificationPolicy.minWordUses,
            minSessions = qualificationPolicy.minWordSessions,
            sessionInactivityMs = qualificationPolicy.sessionInactivityMs,
          )

        maybePruneLanguage(normalizedLang, timestampMs)

        when (observation.status) {
          CandidateTransitionStatus.PROMOTED_NEW,
          CandidateTransitionStatus.UPDATED_EXISTING_LEARNED -> {
            invalidateSuggestionCache()
            notifyStageBMutationCommitted()
            LearningOutcome(
              status = LearningOperationStatus.LEARNED,
              languageId = normalizedLang,
              learnedItemCount = 1,
            )
          }
          CandidateTransitionStatus.OBSERVED_CANDIDATE -> {
            LearningOutcome(
              status = LearningOperationStatus.OBSERVED_CANDIDATE,
              languageId = normalizedLang,
              observedCandidateCount = 1,
            )
          }
        }
      } catch (_: LearningStorageException.DirectBootLocked) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED,
          languageId = normalizedLang,
          fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
        )
      } catch (e: LearningStorageException.PrivacyRejected) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
          languageId = normalizedLang,
          fieldRejectionReason = e.fieldReason,
          tokenRejectionReason = e.tokenReason,
        )
      } catch (_: LearningStorageException) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_STORAGE_UNAVAILABLE,
          languageId = normalizedLang,
        )
      }
    }

  // =========================================================================
  // 2. Two-Stage Contextual Short-Phrase Learning (`learning_candidates` -> `learned_phrases`)
  // =========================================================================

  /**
   * Observes trailing meaningful 2-word (bigram) and 3-word (trigram) short phrases from a
   * sequence of recently committed words through the Two-Stage Personal Learning pipeline.
   *
   * Privacy & Quality Rules:
   * - Never stores full sentences, paragraphs, or raw transcripts (strictly 2..3 safe words).
   * - Rejects degenerate/meaningless repeated-word phrases (e.g., `"hello hello"`).
   * - Each candidate bigram/trigram is independently validated by
   *   [PersonalLearningPrivacyGuard.evaluatePhraseLearningEligibility].
   * - Newly observed phrases enter Stage A (`learning_candidates`) and are promoted into permanent
   *   `learned_phrases` only after repeated use across distinct typing sessions.
   */
  suspend fun recordWordSequence(
    languageId: String,
    recentCommittedWords: List<String>,
    editorInfo: EditorInfo?,
    timestampMs: Long = clock(),
    explicitSessionId: Long? = null,
    commitEventId: String? = null,
  ): LearningOutcome =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val gateFailure = checkConsentAndUnlockGate(normalizedLang)
      if (gateFailure != null) return@withContext gateFailure

      if (isDuplicateCommitEvent(commitEventId)) {
        return@withContext LearningOutcome(
          status = LearningOperationStatus.SKIPPED_DUPLICATE_EVENT,
          languageId = normalizedLang,
        )
      }

      val cleanedTokens = recentCommittedWords.map { it.trim() }.filter { it.isNotEmpty() }
      if (cleanedTokens.size < 2) {
        return@withContext LearningOutcome(
          status = LearningOperationStatus.SKIPPED_INVALID_INPUT,
          languageId = normalizedLang,
        )
      }

      val consent = consentStore.currentState()
      val candidatePhrases = ArrayList<String>(2)
      val tail2 = cleanedTokens.subList(cleanedTokens.size - 2, cleanedTokens.size)
      if (isMeaningfulPhraseTokens(tail2)) {
        candidatePhrases.add("${tail2[0]} ${tail2[1]}")
      }
      if (cleanedTokens.size >= 3) {
        val tail3 = cleanedTokens.subList(cleanedTokens.size - 3, cleanedTokens.size)
        if (isMeaningfulPhraseTokens(tail3)) {
          candidatePhrases.add("${tail3[0]} ${tail3[1]} ${tail3[2]}")
        }
      }

      if (candidatePhrases.isEmpty()) {
        return@withContext LearningOutcome(
          status = LearningOperationStatus.SKIPPED_INVALID_INPUT,
          languageId = normalizedLang,
        )
      }

      val (sessionId, isExplicitBoundary) = resolveSessionContext(timestampMs, explicitSessionId)

      var learnedCount = 0
      var observedCandidateCount = 0
      var lastFieldRejection: FieldRejectionReason? = null
      var lastTokenRejection: com.example.learning.privacy.TokenRejectionReason? = null

      for (phrase in candidatePhrases) {
        val decision =
          PersonalLearningPrivacyGuard.evaluatePhraseLearningEligibility(
            context = appContext,
            editorInfo = editorInfo,
            candidatePhrase = phrase,
            isLearningEnabled = consent.isLearningEnabled,
            isLearningPaused = consent.isLearningPaused,
          )
        if (!decision.allowed) {
          lastFieldRejection = decision.fieldRejectionReason
          lastTokenRejection = decision.tokenRejectionReason
          if (decision.fieldRejectionReason != null) {
            return@withContext LearningOutcome(
              status = mapPrivacyRejectionStatus(decision.fieldRejectionReason),
              languageId = normalizedLang,
              fieldRejectionReason = decision.fieldRejectionReason,
            )
          }
          continue
        }

        try {
          val observation =
            repository.observePhraseCandidate(
              languageId = normalizedLang,
              rawPhrase = phrase,
              editorInfo = editorInfo,
              timestampMs = timestampMs,
              sessionId = sessionId,
              explicitSessionBoundary = isExplicitBoundary,
              minUses = qualificationPolicy.minPhraseUses,
              minSessions = qualificationPolicy.minPhraseSessions,
              sessionInactivityMs = qualificationPolicy.sessionInactivityMs,
            )
          when (observation.status) {
            CandidateTransitionStatus.PROMOTED_NEW,
            CandidateTransitionStatus.UPDATED_EXISTING_LEARNED -> learnedCount++
            CandidateTransitionStatus.OBSERVED_CANDIDATE -> observedCandidateCount++
          }
        } catch (_: LearningStorageException.DirectBootLocked) {
          return@withContext LearningOutcome(
            status = LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED,
            languageId = normalizedLang,
            fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
          )
        } catch (e: LearningStorageException.PrivacyRejected) {
          lastFieldRejection = e.fieldReason
          lastTokenRejection = e.tokenReason
        } catch (_: LearningStorageException) {
          return@withContext LearningOutcome(
            status = LearningOperationStatus.SKIPPED_STORAGE_UNAVAILABLE,
            languageId = normalizedLang,
          )
        }
      }

      if (learnedCount > 0 || observedCandidateCount > 0) {
        maybePruneLanguage(normalizedLang, timestampMs)
      }

      when {
        learnedCount > 0 -> {
          invalidateSuggestionCache()
          notifyStageBMutationCommitted()
          LearningOutcome(
            status = LearningOperationStatus.LEARNED,
            languageId = normalizedLang,
            learnedItemCount = learnedCount,
            observedCandidateCount = observedCandidateCount,
          )
        }
        observedCandidateCount > 0 -> {
          LearningOutcome(
            status = LearningOperationStatus.OBSERVED_CANDIDATE,
            languageId = normalizedLang,
            observedCandidateCount = observedCandidateCount,
          )
        }
        else -> {
          LearningOutcome(
            status = LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
            languageId = normalizedLang,
            fieldRejectionReason = lastFieldRejection,
            tokenRejectionReason = lastTokenRejection,
          )
        }
      }
    }

  // =========================================================================
  // 3. Approved Correction Learning & Rejection Tracking
  // =========================================================================

  /**
   * Records a user-approved correction (`rawOriginalToken -> rawCorrectedToken`) in encrypted
   * `personal_corrections`. Both tokens must pass privacy filtering and differ after normalization.
   * Once the correction meets approval thresholds (`>= 2` approvals and ratio `>= 0.65`), the
   * corrected word is also promoted/updated in `learned_words` with `accepted = true`; prior to
   * approval, the corrected word is staged safely in `learning_candidates`.
   */
  suspend fun recordApprovedCorrection(
    languageId: String,
    rawOriginalToken: String,
    rawCorrectedToken: String,
    editorInfo: EditorInfo?,
    timestampMs: Long = clock(),
    explicitSessionId: Long? = null,
  ): LearningOutcome =
    recordCorrectionInternal(
      languageId = languageId,
      rawOriginalToken = rawOriginalToken,
      rawCorrectedToken = rawCorrectedToken,
      rejected = false,
      editorInfo = editorInfo,
      timestampMs = timestampMs,
      explicitSessionId = explicitSessionId,
    )

  /**
   * Records that the user explicitly rejected a suggested correction (`rawOriginalToken -> rawCorrectedToken`)
   * so unwanted auto-corrections are automatically suppressed once rejections outweigh approvals.
   */
  suspend fun recordRejectedCorrection(
    languageId: String,
    rawOriginalToken: String,
    rawCorrectedToken: String,
    editorInfo: EditorInfo?,
    timestampMs: Long = clock(),
  ): LearningOutcome =
    recordCorrectionInternal(
      languageId = languageId,
      rawOriginalToken = rawOriginalToken,
      rawCorrectedToken = rawCorrectedToken,
      rejected = true,
      editorInfo = editorInfo,
      timestampMs = timestampMs,
      explicitSessionId = null,
    )

  private suspend fun recordCorrectionInternal(
    languageId: String,
    rawOriginalToken: String,
    rawCorrectedToken: String,
    rejected: Boolean,
    editorInfo: EditorInfo?,
    timestampMs: Long,
    explicitSessionId: Long?,
  ): LearningOutcome =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val gateFailure = checkConsentAndUnlockGate(normalizedLang)
      if (gateFailure != null) return@withContext gateFailure

      val consent = consentStore.currentState()
      val origDecision =
        PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
          context = appContext,
          editorInfo = editorInfo,
          candidateToken = rawOriginalToken,
          isLearningEnabled = consent.isLearningEnabled,
          isLearningPaused = consent.isLearningPaused,
        )
      if (!origDecision.allowed) {
        return@withContext LearningOutcome(
          status = mapPrivacyRejectionStatus(origDecision.fieldRejectionReason),
          languageId = normalizedLang,
          fieldRejectionReason = origDecision.fieldRejectionReason,
          tokenRejectionReason = origDecision.tokenRejectionReason,
        )
      }

      val corrDecision =
        PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
          context = appContext,
          editorInfo = editorInfo,
          candidateToken = rawCorrectedToken,
          isLearningEnabled = consent.isLearningEnabled,
          isLearningPaused = consent.isLearningPaused,
        )
      if (!corrDecision.allowed) {
        return@withContext LearningOutcome(
          status = mapPrivacyRejectionStatus(corrDecision.fieldRejectionReason),
          languageId = normalizedLang,
          fieldRejectionReason = corrDecision.fieldRejectionReason,
          tokenRejectionReason = corrDecision.tokenRejectionReason,
        )
      }

      val normOrig = PersonalLearningRepository.normalizeLearningToken(rawOriginalToken)
      val normCorr = PersonalLearningRepository.normalizeLearningToken(rawCorrectedToken)
      if (normOrig.isEmpty() || normCorr.isEmpty() || normOrig == normCorr) {
        return@withContext LearningOutcome(
          status = LearningOperationStatus.SKIPPED_INVALID_INPUT,
          languageId = normalizedLang,
        )
      }

      try {
        val savedCorrection =
          repository.upsertPersonalCorrection(
            languageId = normalizedLang,
            rawOriginalToken = rawOriginalToken,
            rawCorrectedToken = rawCorrectedToken,
            rejected = rejected,
            editorInfo = editorInfo,
            timestampMs = timestampMs,
          )
        val isApprovedNow = PersonalLearningScoring.isCorrectionApproved(savedCorrection)
        if (!rejected) {
          if (isApprovedNow) {
            repository.upsertLearnedWord(
              languageId = normalizedLang,
              rawWord = rawCorrectedToken,
              accepted = true,
              editorInfo = editorInfo,
              timestampMs = timestampMs,
            )
          } else {
            val (sessionId, isExplicitBoundary) = resolveSessionContext(timestampMs, explicitSessionId)
            repository.observeWordCandidate(
              languageId = normalizedLang,
              rawWord = rawCorrectedToken,
              accepted = true,
              editorInfo = editorInfo,
              timestampMs = timestampMs,
              sessionId = sessionId,
              explicitSessionBoundary = isExplicitBoundary,
              minUses = qualificationPolicy.minWordUses,
              minSessions = qualificationPolicy.minWordSessions,
              sessionInactivityMs = qualificationPolicy.sessionInactivityMs,
            )
          }
        }
        if (isApprovedNow || savedCorrection.correctionCount >= PersonalLearningScoring.MIN_APPROVED_CORRECTION_COUNT) {
          invalidateSuggestionCache()
          notifyStageBMutationCommitted()
        }
        maybePruneLanguage(normalizedLang, timestampMs)
        LearningOutcome(
          status = LearningOperationStatus.LEARNED,
          languageId = normalizedLang,
          learnedItemCount = 1,
        )
      } catch (_: LearningStorageException.DirectBootLocked) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED,
          languageId = normalizedLang,
          fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
        )
      } catch (e: LearningStorageException.PrivacyRejected) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED,
          languageId = normalizedLang,
          fieldRejectionReason = e.fieldReason,
          tokenRejectionReason = e.tokenReason,
        )
      } catch (_: LearningStorageException) {
        LearningOutcome(
          status = LearningOperationStatus.SKIPPED_STORAGE_UNAVAILABLE,
          languageId = normalizedLang,
        )
      }
    }

  // =========================================================================
  // 4. Offline Ranked Retrieval APIs (Consent-Gated, Adaptive Phase 6)
  // =========================================================================

  /**
   * Returns personal word completions matching [rawPrefix] for [languageId], ranked by frequency,
   * acceptance count, acceptance-affinity ratio, prefix specificity, and recency decay. Returns
   * empty list immediately if consent is OFF or Direct Boot is locked.
   */
  suspend fun queryPersonalCompletions(
    languageId: String,
    rawPrefix: String,
    limit: Int = DEFAULT_CANDIDATE_LIMIT,
    nowMs: Long = clock(),
  ): List<PersonalRankedWord> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      if (!canReadForLanguage(normalizedLang)) return@withContext emptyList()
      val normalizedPrefix = PersonalLearningRepository.normalizeLearningToken(rawPrefix)
      if (normalizedPrefix.isEmpty()) return@withContext emptyList()
      queryPersonalCompletionsInternal(
        normalizedLang = normalizedLang,
        normalizedPrefix = normalizedPrefix,
        boundedLimit = limit.coerceIn(1, MAX_CANDIDATE_LIMIT),
        nowMs = nowMs,
      )
    }

  private suspend fun queryPersonalCompletionsInternal(
    normalizedLang: String,
    normalizedPrefix: String,
    boundedLimit: Int,
    nowMs: Long,
  ): List<PersonalRankedWord> {
    val fetchLimit = (boundedLimit * 4).coerceAtMost(PersonalLearningRepository.MAX_QUERY_LIMIT)
    val entities =
      runCatching {
        repository.findWordsByPrefix(
          languageId = normalizedLang,
          rawPrefix = normalizedPrefix,
          limit = fetchLimit,
        )
      }.getOrDefault(emptyList())

    val prefixLen = normalizedPrefix.length
    return entities
      .map { entity ->
        PersonalRankedWord(
          normalizedWord = entity.normalizedWord,
          useCount = entity.useCount,
          acceptedCount = entity.acceptedCount,
          lastUsedAt = entity.lastUsedAt,
          score =
            PersonalLearningScoring.scoreWord(
              entity = entity,
              nowMs = nowMs,
              activePrefixLength = prefixLen,
            ),
        )
      }
      .sortedWith(
        compareByDescending<PersonalRankedWord> { it.score }
          .thenByDescending { it.acceptedCount }
          .thenByDescending { it.useCount }
      )
      .take(boundedLimit)
  }

  /**
   * Returns personal next-word predictions derived from the existing `learned_phrases` table,
   * prioritizing 3-word trigram context (`prev2 + prev1`) over 2-word bigram context (`prev1`).
   * Respects sentence boundaries so words ending in `.`, `!`, `?`, `।`, `॥`, or `\n` never
   * bleed into a new sentence.
   */
  suspend fun queryPersonalNextWords(
    languageId: String,
    previousWords: List<String>,
    limit: Int = DEFAULT_CANDIDATE_LIMIT,
    nowMs: Long = clock(),
  ): List<PersonalRankedPhrasePrediction> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      if (!canReadForLanguage(normalizedLang)) return@withContext emptyList()

      val cleanedPrev = sanitizeContextPreviousWords(previousWords)
      if (cleanedPrev.isEmpty()) return@withContext emptyList()

      queryPersonalNextWordsInternal(
        normalizedLang = normalizedLang,
        cleanedPrev = cleanedPrev,
        boundedLimit = limit.coerceIn(1, MAX_CANDIDATE_LIMIT),
        activePrefixLength = 0,
        nowMs = nowMs,
      )
    }

  private suspend fun queryPersonalNextWordsInternal(
    normalizedLang: String,
    cleanedPrev: List<String>,
    boundedLimit: Int,
    activePrefixLength: Int,
    nowMs: Long,
  ): List<PersonalRankedPhrasePrediction> {
    if (cleanedPrev.isEmpty()) return emptyList()
    val fetchLimit = (boundedLimit * 4).coerceAtMost(PersonalLearningRepository.MAX_QUERY_LIMIT)
    val bestByNextWord = LinkedHashMap<String, PersonalRankedPhrasePrediction>()

    if (cleanedPrev.size >= 2) {
      val trigramPrefix = "${cleanedPrev[cleanedPrev.size - 2]} ${cleanedPrev[cleanedPrev.size - 1]}"
      val trigramMatches =
        runCatching {
          repository.findPhrasesByPrefix(
            languageId = normalizedLang,
            rawPrefix = trigramPrefix,
            limit = fetchLimit,
          )
        }.getOrDefault(emptyList())
      collectPhrasePredictions(
        phrases = trigramMatches,
        expectedPrefix = trigramPrefix,
        ngramOrder = 3,
        activePrefixLength = activePrefixLength,
        nowMs = nowMs,
        target = bestByNextWord,
      )
    }

    val bigramPrefix = cleanedPrev.last()
    val bigramMatches =
      runCatching {
        repository.findPhrasesByPrefix(
          languageId = normalizedLang,
          rawPrefix = bigramPrefix,
          limit = fetchLimit,
        )
      }.getOrDefault(emptyList())
    collectPhrasePredictions(
      phrases = bigramMatches,
      expectedPrefix = bigramPrefix,
      ngramOrder = 2,
      activePrefixLength = activePrefixLength,
      nowMs = nowMs,
      target = bestByNextWord,
    )

    return bestByNextWord.values
      .sortedWith(
        compareByDescending<PersonalRankedPhrasePrediction> { it.score }
          .thenByDescending { it.ngramOrder }
          .thenByDescending { it.useCount }
      )
      .take(boundedLimit)
  }

  /**
   * Returns only user-approved personal corrections for [rawOriginalToken] in [languageId] that
   * satisfy [PersonalLearningScoring.isCorrectionApproved].
   */
  suspend fun queryApprovedCorrections(
    languageId: String,
    rawOriginalToken: String,
    limit: Int = DEFAULT_CANDIDATE_LIMIT,
    nowMs: Long = clock(),
  ): List<PersonalApprovedCorrection> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      if (!canReadForLanguage(normalizedLang)) return@withContext emptyList()
      val normalizedOrig = PersonalLearningRepository.normalizeLearningToken(rawOriginalToken)
      if (normalizedOrig.isEmpty()) return@withContext emptyList()

      queryApprovedCorrectionsInternal(
        normalizedLang = normalizedLang,
        normalizedOrig = normalizedOrig,
        boundedLimit = limit.coerceIn(1, MAX_CANDIDATE_LIMIT),
        nowMs = nowMs,
      )
    }

  private suspend fun queryApprovedCorrectionsInternal(
    normalizedLang: String,
    normalizedOrig: String,
    boundedLimit: Int,
    nowMs: Long,
  ): List<PersonalApprovedCorrection> {
    val fetchLimit = (boundedLimit * 4).coerceAtMost(PersonalLearningRepository.MAX_QUERY_LIMIT)
    val entities =
      runCatching {
        repository.getCorrectionsForOriginalToken(
          languageId = normalizedLang,
          rawOriginalToken = normalizedOrig,
          limit = fetchLimit,
        )
      }.getOrDefault(emptyList())

    return entities
      .filter { PersonalLearningScoring.isCorrectionApproved(it) }
      .map { entity ->
        PersonalApprovedCorrection(
          originalToken = entity.originalToken,
          correctedToken = entity.correctedToken,
          correctionCount = entity.correctionCount,
          rejectionCount = entity.rejectionCount,
          approvalRatio = PersonalLearningScoring.computeApprovalRatio(entity),
          lastUpdatedAt = entity.lastUpdatedAt,
          score = PersonalLearningScoring.scoreApprovedCorrection(entity, nowMs),
        )
      }
      .sortedWith(
        compareByDescending<PersonalApprovedCorrection> { it.score }
          .thenByDescending { it.correctionCount }
      )
      .take(boundedLimit)
  }

  /**
   * Returns frequently used learned words for [languageId] (consent-gated).
   */
  suspend fun getFrequentlyUsedWords(
    languageId: String,
    limit: Int = DEFAULT_MANAGEMENT_LIMIT,
    nowMs: Long = clock(),
  ): List<PersonalRankedWord> =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      if (!canReadForLanguage(normalizedLang)) return@withContext emptyList()
      val entities =
        runCatching {
          repository.getFrequentlyUsedWords(normalizedLang, limit.coerceIn(1, PersonalLearningRepository.MAX_QUERY_LIMIT))
        }.getOrDefault(emptyList())
      entities.map { entity ->
        PersonalRankedWord(
          normalizedWord = entity.normalizedWord,
          useCount = entity.useCount,
          acceptedCount = entity.acceptedCount,
          lastUsedAt = entity.lastUsedAt,
          score = PersonalLearningScoring.scoreWord(entity, nowMs),
        )
      }
    }

  /**
   * Builds a bounded [PersonalSuggestionContext] snapshot for [languageId] given the active
   * composing token and recent preceding words.
   *
   * Security & Performance (Phase 6):
   * - Returns an empty context immediately if Personal Learning is OFF, paused, disabled for the
   *   language, Direct Boot is locked, or the active field is sensitive.
   * - Never touches the database when Personal Learning is OFF.
   * - Checks the generation-invalidated in-memory LRU cache first in O(1) before dispatching to
   *   [ioDispatcher], eliminating SQLCipher queries and coroutine thread hops on repeated
   *   keystrokes and backspaces.
   * - Sanitizes [previousWords] across sentence boundaries (`.`, `!`, `?`, `।`, `॥`, `\n`).
   * - Filters contextual 2-word and 3-word phrase predictions by [activeToken] prefix when the user
   *   is typing a word after preceding words.
   */
  suspend fun queryPersonalSuggestionContext(
    languageId: String,
    activeToken: String,
    previousWords: List<String> = emptyList(),
    isSensitiveField: Boolean = false,
    editorInfo: EditorInfo? = null,
    limit: Int = DEFAULT_CANDIDATE_LIMIT,
    nowMs: Long = clock(),
  ): PersonalSuggestionContext {
    val currentGen = dataMutationGeneration.get()
    if (isSensitiveField) {
      return PersonalSuggestionContext(generation = currentGen)
    }
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    if (!canReadForLanguage(normalizedLang)) {
      return PersonalSuggestionContext(generation = currentGen)
    }
    if (editorInfo != null) {
      val fieldDecision = PersonalLearningPrivacyGuard.evaluateInputField(editorInfo)
      if (!fieldDecision.allowed) {
        return PersonalSuggestionContext(generation = currentGen)
      }
    }

    val normalizedActive = PersonalLearningRepository.normalizeLearningToken(activeToken)
    val sanitizedPrev = sanitizeContextPreviousWords(previousWords)
    if (normalizedActive.isEmpty() && sanitizedPrev.isEmpty()) {
      return PersonalSuggestionContext(generation = currentGen)
    }

    val boundedLimit = limit.coerceIn(1, MAX_CANDIDATE_LIMIT)
    val prev1 = if (sanitizedPrev.size >= 2) sanitizedPrev[sanitizedPrev.size - 2] else ""
    val prev2 = sanitizedPrev.lastOrNull().orEmpty()
    val cacheKey =
      ContextCacheKey(
        generation = currentGen,
        languageId = normalizedLang,
        normalizedActiveToken = normalizedActive,
        prevWord1 = prev1,
        prevWord2 = prev2,
        limit = boundedLimit,
        timeBucket = nowMs / CACHE_TIME_BUCKET_MS,
      )

    synchronized(contextCacheLock) {
      personalContextCache[cacheKey]?.let { cached ->
        cacheHitCounter.incrementAndGet()
        return cached.copy(fromCache = true)
      }
    }

    return withContext(ioDispatcher) {
      synchronized(contextCacheLock) {
        personalContextCache[cacheKey]?.let { cached ->
          cacheHitCounter.incrementAndGet()
          return@withContext cached.copy(fromCache = true)
        }
      }
      cacheMissCounter.incrementAndGet()

      val approvedCorrections =
        if (normalizedActive.isNotEmpty()) {
          queryApprovedCorrectionsInternal(
            normalizedLang = normalizedLang,
            normalizedOrig = normalizedActive,
            boundedLimit = boundedLimit,
            nowMs = nowMs,
          )
        } else {
          emptyList()
        }

      val rawPhrasePredictions =
        if (sanitizedPrev.isNotEmpty()) {
          queryPersonalNextWordsInternal(
            normalizedLang = normalizedLang,
            cleanedPrev = sanitizedPrev,
            boundedLimit = (boundedLimit * 3).coerceAtMost(MAX_CANDIDATE_LIMIT),
            activePrefixLength = normalizedActive.length,
            nowMs = nowMs,
          )
        } else {
          emptyList()
        }

      val contextualPhrasePredictions =
        if (normalizedActive.isEmpty()) {
          rawPhrasePredictions.take(boundedLimit)
        } else {
          rawPhrasePredictions
            .filter { it.nextWord.startsWith(normalizedActive, ignoreCase = true) }
            .take(boundedLimit)
        }

      val personalWordCompletions =
        if (normalizedActive.isNotEmpty()) {
          queryPersonalCompletionsInternal(
            normalizedLang = normalizedLang,
            normalizedPrefix = normalizedActive,
            boundedLimit = (boundedLimit * 2).coerceAtMost(MAX_CANDIDATE_LIMIT),
            nowMs = nowMs,
          )
        } else {
          emptyList()
        }

      val built =
        PersonalSuggestionContext(
          approvedCorrections = approvedCorrections,
          contextualPhrasePredictions = contextualPhrasePredictions,
          personalWordCompletions = personalWordCompletions,
          previousContextWords = sanitizedPrev,
          generation = currentGen,
          fromCache = false,
        )

      synchronized(contextCacheLock) {
        if (dataMutationGeneration.get() == currentGen) {
          personalContextCache[cacheKey] = built
        }
      }
      built
    }
  }

  // =========================================================================
  // 5. User Control, Per-Language Stats, Dashboard Management & Lifecycle
  // =========================================================================

  /**
   * Returns per-language learning statistics from encrypted local storage.
   *
   * Note: Even if Personal Learning is currently toggled OFF, if the encrypted storage file
   * already exists on disk (because the user previously learned words and later toggled learning
   * OFF), the user can still inspect and delete their stored data in the Personal Learning
   * Dashboard. If no database file exists and consent is OFF, returns 0 counts without initializing
   * SQLCipher.
   */
  suspend fun getLanguageStats(languageId: String): LanguageLearningStats =
    withContext(ioDispatcher) {
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      val state = consentStore.currentState()
      val langEnabled = state.isActiveForLanguage(normalizedLang)
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext LanguageLearningStats(
          languageId = normalizedLang,
          wordCount = 0,
          phraseCount = 0,
          correctionCount = 0,
          isLanguageEnabled = langEnabled,
        )
      }
      val counts =
        runCatching { repository.countLanguageEntries(normalizedLang) }
          .getOrDefault(Triple(0, 0, 0))
      val approvedCorrectionsCount =
        runCatching {
          repository
            .getPersonalCorrections(normalizedLang, PersonalLearningRepository.MAX_QUERY_LIMIT)
            .count { PersonalLearningScoring.isCorrectionApproved(it) }
        }.getOrDefault(0)
      LanguageLearningStats(
        languageId = normalizedLang,
        wordCount = counts.first,
        phraseCount = counts.second,
        correctionCount = approvedCorrectionsCount,
        isLanguageEnabled = langEnabled,
      )
    }

  /**
   * Returns aggregate Personal Learning overview statistics across all 4 supported keyboard
   * languages (`en_US`, `bn_PROBHAT`, `bn_BANGLISH`, `hi_HINGLISH`).
   */
  suspend fun getOverviewStats(): PersonalLearningOverviewStats =
    withContext(ioDispatcher) {
      val statsByLang =
        SUPPORTED_LANGUAGE_IDS.map { langId ->
          getLanguageStats(langId)
        }
      PersonalLearningOverviewStats(
        totalWords = statsByLang.sumOf { it.wordCount },
        totalPhrases = statsByLang.sumOf { it.phraseCount },
        totalApprovedCorrections = statsByLang.sumOf { it.correctionCount },
        statsByLanguage = statsByLang,
      )
    }

  /**
   * Lists learned vocabulary items for the Personal Learning Dashboard with optional language
   * filter (`null` = all supported languages) and search query.
   */
  suspend fun getManagedLearnedWords(
    languageFilter: String? = null,
    searchQuery: String = "",
    limitPerLanguage: Int = DEFAULT_MANAGEMENT_LIMIT,
    nowMs: Long = clock(),
  ): List<ManagedLearnedWordItem> =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext emptyList()
      }
      val targetLangs = resolveTargetLanguages(languageFilter)
      val normalizedSearch = PersonalLearningRepository.normalizeLearningToken(searchQuery)
      val boundedLimit = limitPerLanguage.coerceIn(1, PersonalLearningRepository.MAX_QUERY_LIMIT)

      val items = ArrayList<ManagedLearnedWordItem>()
      for (langId in targetLangs) {
        val entities =
          runCatching { repository.getFrequentlyUsedWords(langId, boundedLimit) }
            .getOrDefault(emptyList())
        for (entity in entities) {
          if (
            normalizedSearch.isEmpty() ||
              entity.normalizedWord.contains(normalizedSearch, ignoreCase = true)
          ) {
            items.add(
              ManagedLearnedWordItem(
                id = entity.id,
                languageId = entity.languageId,
                normalizedWord = entity.normalizedWord,
                useCount = entity.useCount,
                acceptedCount = entity.acceptedCount,
                lastUsedAt = entity.lastUsedAt,
                score = PersonalLearningScoring.scoreWord(entity, nowMs),
              )
            )
          }
        }
      }
      items.sortedWith(
        compareByDescending<ManagedLearnedWordItem> { it.useCount }
          .thenByDescending { it.lastUsedAt }
      )
    }

  /**
   * Lists learned 2-word and 3-word phrases for the Personal Learning Dashboard with optional
   * language filter (`null` = all supported languages) and search query.
   */
  suspend fun getManagedLearnedPhrases(
    languageFilter: String? = null,
    searchQuery: String = "",
    limitPerLanguage: Int = DEFAULT_MANAGEMENT_LIMIT,
    nowMs: Long = clock(),
  ): List<ManagedLearnedPhraseItem> =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext emptyList()
      }
      val targetLangs = resolveTargetLanguages(languageFilter)
      val normalizedSearch = searchQuery.trim().lowercase()
      val boundedLimit = limitPerLanguage.coerceIn(1, PersonalLearningRepository.MAX_QUERY_LIMIT)

      val items = ArrayList<ManagedLearnedPhraseItem>()
      for (langId in targetLangs) {
        val entities =
          runCatching { repository.getLearnedPhrases(langId, boundedLimit) }
            .getOrDefault(emptyList())
        for (entity in entities) {
          if (
            normalizedSearch.isEmpty() ||
              entity.normalizedPhrase.contains(normalizedSearch, ignoreCase = true)
          ) {
            val tokenCount = entity.normalizedPhrase.split(' ').count { it.isNotBlank() }.coerceIn(2, 3)
            items.add(
              ManagedLearnedPhraseItem(
                id = entity.id,
                languageId = entity.languageId,
                normalizedPhrase = entity.normalizedPhrase,
                useCount = entity.useCount,
                lastUsedAt = entity.lastUsedAt,
                ngramOrder = tokenCount,
                score = PersonalLearningScoring.scorePhrasePrediction(entity, tokenCount, nowMs),
              )
            )
          }
        }
      }
      items.sortedWith(
        compareByDescending<ManagedLearnedPhraseItem> { it.useCount }
          .thenByDescending { it.lastUsedAt }
      )
    }

  /**
   * Lists user-approved correction pairs (`originalToken -> correctedToken`) for the Personal
   * Learning Dashboard with optional language filter (`null` = all supported languages) and
   * search query.
   */
  suspend fun getManagedApprovedCorrections(
    languageFilter: String? = null,
    searchQuery: String = "",
    limitPerLanguage: Int = DEFAULT_MANAGEMENT_LIMIT,
    nowMs: Long = clock(),
  ): List<ManagedApprovedCorrectionItem> =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext emptyList()
      }
      val targetLangs = resolveTargetLanguages(languageFilter)
      val normalizedSearch = PersonalLearningRepository.normalizeLearningToken(searchQuery)
      val boundedLimit = limitPerLanguage.coerceIn(1, PersonalLearningRepository.MAX_QUERY_LIMIT)

      val items = ArrayList<ManagedApprovedCorrectionItem>()
      for (langId in targetLangs) {
        val entities =
          runCatching { repository.getPersonalCorrections(langId, boundedLimit) }
            .getOrDefault(emptyList())
        for (entity in entities) {
          if (!PersonalLearningScoring.isCorrectionApproved(entity)) continue
          val matchesQuery =
            normalizedSearch.isEmpty() ||
              entity.originalToken.contains(normalizedSearch, ignoreCase = true) ||
              entity.correctedToken.contains(normalizedSearch, ignoreCase = true)
          if (matchesQuery) {
            items.add(
              ManagedApprovedCorrectionItem(
                id = entity.id,
                languageId = entity.languageId,
                originalToken = entity.originalToken,
                correctedToken = entity.correctedToken,
                correctionCount = entity.correctionCount,
                rejectionCount = entity.rejectionCount,
                approvalRatio = PersonalLearningScoring.computeApprovalRatio(entity),
                lastUpdatedAt = entity.lastUpdatedAt,
                score = PersonalLearningScoring.scoreApprovedCorrection(entity, nowMs),
              )
            )
          }
        }
      }
      items.sortedWith(
        compareByDescending<ManagedApprovedCorrectionItem> { it.correctionCount }
          .thenByDescending { it.lastUpdatedAt }
      )
    }

  /**
   * Forgets (deletes) an individual learned word by its database ID and invalidates the suggestion
   * cache immediately.
   */
  suspend fun forgetLearnedWord(id: Long): Boolean =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext false
      val deleted = runCatching { repository.deleteWordById(id) }.getOrDefault(false)
      if (deleted) {
        invalidateSuggestionCache()
        notifyStageBMutationCommitted()
      }
      deleted
    }

  /**
   * Forgets (deletes) an individual learned phrase by its database ID and invalidates the suggestion
   * cache immediately.
   */
  suspend fun forgetLearnedPhrase(id: Long): Boolean =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext false
      val deleted = runCatching { repository.deletePhraseById(id) }.getOrDefault(false)
      if (deleted) {
        invalidateSuggestionCache()
        notifyStageBMutationCommitted()
      }
      deleted
    }

  /**
   * Removes an individual approved correction by its database ID and invalidates the suggestion
   * cache immediately.
   */
  suspend fun removeApprovedCorrection(id: Long): Boolean =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext false
      val deleted = runCatching { repository.deleteCorrectionById(id) }.getOrDefault(false)
      if (deleted) {
        invalidateSuggestionCache()
        notifyStageBMutationCommitted()
      }
      deleted
    }

  suspend fun clearLanguageData(languageId: String) {
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext
      val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
      runCatching { repository.clearLanguageData(normalizedLang) }
      writeCountersByLanguage.remove(normalizedLang)
      invalidateSuggestionCache()
      notifyStageBMutationCommitted()
    }
  }

  suspend fun clearAllPersonalData(wipeVaultFiles: Boolean = false) {
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext
      runCatching { repository.clearAllData(wipeVaultFiles = wipeVaultFiles) }
      writeCountersByLanguage.clear()
      invalidateSuggestionCache()
      if (!wipeVaultFiles) {
        notifyStageBMutationCommitted()
      }
    }
  }

  suspend fun close() {
    invalidateSuggestionCache()
    repository.close()
  }

  // =========================================================================
  // 6. Encrypted Backup & Restore (Phase 7 Hardened)
  // =========================================================================

  /**
   * Exports all learned words, phrases, approved corrections, and language metadata across all
   * languages into a versioned, password-encrypted [PersonalLearningBackupCrypto] binary container.
   *
   * Best-effort zeroes [password] in a `finally` block even if Direct Boot is locked or database
   * export fails.
   */
  suspend fun exportEncryptedBackup(password: CharArray): ByteArray =
    withContext(ioDispatcher) {
      try {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          throw LearningStorageException.DirectBootLocked()
        }
        val payload = repository.exportAllLearningData()
        PersonalLearningBackupCrypto.encryptBackup(payload, password)
      } finally {
        java.util.Arrays.fill(password, '\u0000')
      }
    }

  /**
   * Decrypts, validates, and summarizes a `.cskbackup` binary container without modifying local storage.
   * Allows the UI to preview record counts and languages before confirmation.
   *
   * Best-effort zeroes [password] in a `finally` block.
   */
  suspend fun inspectEncryptedBackup(
    encryptedBytes: ByteArray,
    password: CharArray,
  ): PersonalLearningBackupSummary =
    withContext(ioDispatcher) {
      try {
        val payload =
          PersonalLearningBackupCrypto.decryptBackup(
            encryptedBytes = encryptedBytes,
            password = password,
            maxWordsPerLanguage = maxWordsPerLanguage,
            maxPhrasesPerLanguage = maxPhrasesPerLanguage,
            maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
          )
        val distinctLangs =
          buildSet {
            payload.words.forEach { add(it.languageId) }
            payload.phrases.forEach { add(it.languageId) }
            payload.corrections.forEach { add(it.languageId) }
            payload.metadata.forEach { add(it.languageId) }
          }.sorted()

        PersonalLearningBackupSummary(
          version = payload.version,
          appVersion = payload.appVersion,
          exportedAt = payload.exportedAt,
          wordCount = payload.words.size,
          phraseCount = payload.phrases.size,
          correctionCount = payload.corrections.size,
          languageCount = distinctLangs.size,
          languages = distinctLangs,
        )
      } finally {
        java.util.Arrays.fill(password, '\u0000')
      }
    }

  /**
   * Restores Personal Learning data from an encrypted backup container using [mode] ([BackupImportMode.MERGE]
   * or [BackupImportMode.REPLACE]).
   *
   * Transactional & Failure Protected:
   * - Best-effort zeroes [password] in a `finally` block on every path.
   * - Validates and sanitizes all records against language whitelist, normalization, sensitive token
   *   filtering, frequency relationships, duplicate keys, and per-language limits BEFORE touching
   *   the database.
   * - If decryption or validation fails, returns the appropriate failure [BackupOperationStatus]
   *   with ZERO storage modification.
   * - If database write fails, Room automatically rolls back all changes.
   * - On success, invalidates the suggestion cache immediately.
   */
  suspend fun importEncryptedBackup(
    encryptedBytes: ByteArray,
    password: CharArray,
    mode: BackupImportMode,
  ): BackupImportResult =
    withContext(ioDispatcher) {
      try {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
            mode = mode,
            errorMessage = "Device storage is locked (Direct Boot).",
          )
        }

        val payload =
          try {
            PersonalLearningBackupCrypto.decryptBackup(
              encryptedBytes = encryptedBytes,
              password = password,
              maxWordsPerLanguage = maxWordsPerLanguage,
              maxPhrasesPerLanguage = maxPhrasesPerLanguage,
              maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
            )
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (e: BackupCryptoException.FileTooLarge) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.FILE_TOO_LARGE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.CORRUPTED_FILE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.UnsupportedVersion) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.UNSUPPORTED_VERSION,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.InvalidPasswordOrCorrupted) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_PASSWORD,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.ValidationError) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.SerializationError) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: Exception) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.CORRUPTED_FILE,
              mode = mode,
              errorMessage = "Failed to decrypt backup: ${e.message}",
            )
          }

        val restoreResult =
          repository.restoreLearningData(
            payload = payload,
            mode = mode,
            maxWordsPerLanguage = maxWordsPerLanguage,
            maxPhrasesPerLanguage = maxPhrasesPerLanguage,
            maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
          )
        if (restoreResult.isSuccess) {
          invalidateSuggestionCache()
          writeCountersByLanguage.clear()
          notifyStageBMutationCommitted()
        }
        restoreResult
      } finally {
        java.util.Arrays.fill(password, '\u0000')
      }
    }

  /**
   * Exports all learned words, phrases, approved corrections, and language metadata across all
   * languages into a versioned, encrypted [PersonalLearningBackupCrypto] binary container using
   * the authenticated session's backup key material without prompting for the password again.
   */
  suspend fun exportEncryptedBackupWithSessionKey(): ByteArray =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        throw LearningStorageException.DirectBootLocked()
      }
      if (!securityManager.isDashboardUnlocked()) {
        throw BackupCryptoException.InvalidPasswordOrCorrupted(
          "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      }
      val payload = repository.exportAllLearningData()
      securityManager.encryptPayloadWithCachedBackupKey(payload)
    }

  /**
   * Decrypts, validates, and summarizes a `.cskbackup` binary container using the authenticated
   * session's backup key material without prompting for a second password.
   */
  suspend fun inspectEncryptedBackupWithSessionKey(
    encryptedBytes: ByteArray,
  ): PersonalLearningBackupSummary =
    withContext(ioDispatcher) {
      val payload =
        securityManager.decryptPayloadWithCachedBackupKey(
          encryptedBytes = encryptedBytes,
          maxWordsPerLanguage = maxWordsPerLanguage,
          maxPhrasesPerLanguage = maxPhrasesPerLanguage,
          maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
        )
      PersonalLearningBackupCrypto.summarizePayload(payload)
    }

  /**
   * Restores Personal Learning data from an encrypted backup container using the authenticated
   * session's backup key material without prompting for a second password.
   */
  suspend fun importEncryptedBackupWithSessionKey(
    encryptedBytes: ByteArray,
    mode: BackupImportMode,
  ): BackupImportResult =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        return@withContext BackupImportResult(
          status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
          mode = mode,
          errorMessage = "Device storage is locked (Direct Boot).",
        )
      }
      if (!securityManager.isDashboardUnlocked()) {
        return@withContext BackupImportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          mode = mode,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      }

      val payload =
        try {
          securityManager.decryptPayloadWithCachedBackupKey(
            encryptedBytes = encryptedBytes,
            maxWordsPerLanguage = maxWordsPerLanguage,
            maxPhrasesPerLanguage = maxPhrasesPerLanguage,
            maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
          )
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: BackupCryptoException.FileTooLarge) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.FILE_TOO_LARGE,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.CORRUPTED_FILE,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: BackupCryptoException.UnsupportedVersion) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.UNSUPPORTED_VERSION,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: BackupCryptoException.InvalidPasswordOrCorrupted) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_PASSWORD,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: BackupCryptoException.ValidationError) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_DATA,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: BackupCryptoException.SerializationError) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_DATA,
            mode = mode,
            errorMessage = e.message,
          )
        } catch (e: Exception) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.CORRUPTED_FILE,
            mode = mode,
            errorMessage = "Failed to decrypt backup: ${e.message}",
          )
        }

      val restoreResult =
        repository.restoreLearningData(
          payload = payload,
          mode = mode,
          maxWordsPerLanguage = maxWordsPerLanguage,
          maxPhrasesPerLanguage = maxPhrasesPerLanguage,
          maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
        )
      if (restoreResult.isSuccess) {
        invalidateSuggestionCache()
        writeCountersByLanguage.clear()
        notifyStageBMutationCommitted()
      }
      restoreResult
    }

  /**
   * First-Time Restore on a New Device:
   * 1. Authenticates, decrypts, and validates [encryptedBytes] using [backupPassword].
   * 2. If [backupPassword] is wrong or [encryptedBytes] is invalid, returns a failure
   *    [BackupImportResult] immediately without configuring the password or modifying existing data.
   * 3. If decryption and validation succeed, restores the backup data using [mode] AND establishes
   *    [backupPassword] as the device's unified Personal Learning & Backup password, unlocking the
   *    Personal Learning Dashboard in a single step without showing a second password dialog.
   *
   * Zeroes [backupPassword] and [passwordCopyForSetup] in a `finally` block on all paths.
   */
  suspend fun firstTimeRestoreAndSetupUnifiedPassword(
    encryptedBytes: ByteArray,
    backupPassword: CharArray,
    mode: BackupImportMode = BackupImportMode.MERGE,
  ): BackupImportResult =
    withContext(ioDispatcher) {
      val passwordCopyForSetup = backupPassword.copyOf()
      try {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
            mode = mode,
            errorMessage = "Device storage is locked (Direct Boot).",
          )
        }
        if (backupPassword.size < PersonalLearningSecurityManager.MIN_PASSWORD_LENGTH) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.INVALID_PASSWORD,
            mode = mode,
            errorMessage =
              "Password must be at least ${PersonalLearningSecurityManager.MIN_PASSWORD_LENGTH} characters.",
          )
        }

        // 1. Authenticate, decrypt, and validate the backup BEFORE configuring password or touching DB
        val payload =
          try {
            PersonalLearningBackupCrypto.decryptBackup(
              encryptedBytes = encryptedBytes,
              password = backupPassword,
              clearPasswordInput = true,
              maxWordsPerLanguage = maxWordsPerLanguage,
              maxPhrasesPerLanguage = maxPhrasesPerLanguage,
              maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
            )
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (e: BackupCryptoException.FileTooLarge) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.FILE_TOO_LARGE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.InvalidMagicOrFormat) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.CORRUPTED_FILE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.UnsupportedVersion) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.UNSUPPORTED_VERSION,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.InvalidPasswordOrCorrupted) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_PASSWORD,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.ValidationError) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: BackupCryptoException.SerializationError) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: Exception) {
            return@withContext BackupImportResult(
              status = BackupOperationStatus.CORRUPTED_FILE,
              mode = mode,
              errorMessage = "Failed to decrypt backup: ${e.message}",
            )
          }

        // 2. Restore learning data transactionally
        val restoreResult =
          repository.restoreLearningData(
            payload = payload,
            mode = mode,
            maxWordsPerLanguage = maxWordsPerLanguage,
            maxPhrasesPerLanguage = maxPhrasesPerLanguage,
            maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
          )
        if (!restoreResult.isSuccess) {
          return@withContext restoreResult
        }

        // 3. Establish the same password as the unified Personal Learning & Backup password and unlock session
        val authOutcome =
          securityManager.configureSharedPassword(
            newPassword = passwordCopyForSetup.copyOf(),
            confirmPassword = passwordCopyForSetup.copyOf(),
            unlockSessionOnSuccess = true,
            nowMs = clock(),
          )
        if (!authOutcome.isSuccess) {
          return@withContext BackupImportResult(
            status = BackupOperationStatus.STORAGE_UNAVAILABLE,
            mode = mode,
            errorMessage =
              authOutcome.errorMessage
                ?: "Backup restored, but failed to initialize unified password vault.",
          )
        }

        invalidateSuggestionCache()
        writeCountersByLanguage.clear()
        notifyStageBMutationCommitted()
        restoreResult
      } finally {
        java.util.Arrays.fill(backupPassword, '\u0000')
        java.util.Arrays.fill(passwordCopyForSetup, '\u0000')
      }
    }

  /**
   * Exposes the live [AutoBackupState] flow for UI status indicators.
   */
  val autoBackupState: StateFlow<AutoBackupState>
    get() = autoBackupManager.state

  /**
   * Configures One-Time Setup for Continuous Automatic Encrypted Backup inside [folderUri] with
   * [password], creating the single `ComposeSwift_Learning_Backup.cskbackup` file and caching the
   * derived 256-bit key wrapped via Android Keystore AES-256-GCM.
   */
  suspend fun setupOneTimeAutomaticBackup(
    folderUri: android.net.Uri,
    password: CharArray,
    confirmPassword: CharArray = password.copyOf(),
  ): BackupExportResult =
    autoBackupManager.setupOneTimeAutomaticBackup(
      folderUri = folderUri,
      password = password,
      confirmPassword = confirmPassword,
      currentGeneration = dataMutationGeneration.get(),
    )

  /**
   * Configures or updates the Automatic Encrypted Backup folder directly from an ALREADY-UNLOCKED
   * Personal Learning Dashboard session without asking for the password again.
   */
  suspend fun setupOneTimeAutomaticBackupForUnlockedSession(
    folderUri: android.net.Uri,
  ): BackupExportResult =
    autoBackupManager.setupOneTimeAutomaticBackupForUnlockedSession(
      folderUri = folderUri,
      currentGeneration = dataMutationGeneration.get(),
    )

  /**
   * Immediately flushes any pending Stage B automatic backup update and awaits completion.
   */
  suspend fun flushPendingAutomaticBackupNow(forceEvenIfSynced: Boolean = false): BackupExportResult =
    autoBackupManager.flushPendingBackupNow(forceEvenIfSynced = forceEvenIfSynced)

  /**
   * Recovers from any interrupted staging file after app restart or device reboot, and
   * automatically executes any pending Stage B backup sync using the Keystore-cached key.
   */
  suspend fun recoverPendingAutomaticBackupIfNeeded(): BackupExportResult? =
    autoBackupManager.recoverAndSyncIfNeeded()

  /**
   * Exposes whether the encrypted database has been initialized (used to verify zero eager DB
   * initialization when consent is OFF).
   */
  fun isStorageInitialized(): Boolean = repository.isInitialized()

  // =========================================================================
  // Internal Helpers
  // =========================================================================

  /**
   * Sanitizes preceding context words for 2-word and 3-word phrase prediction while enforcing strict
   * sentence-boundary isolation (`.`, `!`, `?`, `।`, `॥`, `\n`, `\r`, `;`, `:`).
   *
   * If any token in [previousWords] ends with or contains a sentence-boundary delimiter, all context
   * words up to and including that token belong to the terminated sentence and are discarded.
   */
  internal fun sanitizeContextPreviousWords(previousWords: List<String>): List<String> {
    if (previousWords.isEmpty()) return emptyList()
    val accumulated = ArrayList<String>(2)
    for (raw in previousWords) {
      if (raw.isBlank()) continue
      if (raw.contains('\n') || raw.contains('\r')) {
        accumulated.clear()
        continue
      }
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) continue
      if (hasSentenceBoundaryDelimiter(trimmed)) {
        accumulated.clear()
        continue
      }
      val strippedQuotes = trimmed.trim('\'', '"', '\u2018', '\u2019', '\u201C', '\u201D')
      val normalized = PersonalLearningRepository.normalizeLearningToken(strippedQuotes)
      if (normalized.isEmpty() || hasSentenceBoundaryDelimiter(normalized)) {
        accumulated.clear()
        continue
      }
      accumulated.add(normalized)
    }
    return if (accumulated.size <= 2) accumulated else accumulated.takeLast(2)
  }

  private fun hasSentenceBoundaryDelimiter(token: String): Boolean {
    for (i in token.indices) {
      when (token[i]) {
        '.', '!', '?', ';', ':', '\n', '\r', '\u0964', '\u0965' -> return true
      }
    }
    return false
  }

  private fun checkConsentAndUnlockGate(normalizedLang: String): LearningOutcome? {
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      return LearningOutcome(
        status = LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED,
        languageId = normalizedLang,
        fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
      )
    }
    val consent = consentStore.currentState()
    if (!consent.isLearningEnabled) {
      return LearningOutcome(
        status = LearningOperationStatus.SKIPPED_NO_CONSENT,
        languageId = normalizedLang,
        fieldRejectionReason = FieldRejectionReason.LEARNING_DISABLED_OR_PAUSED,
      )
    }
    if (consent.isLearningPaused) {
      return LearningOutcome(
        status = LearningOperationStatus.SKIPPED_PAUSED,
        languageId = normalizedLang,
        fieldRejectionReason = FieldRejectionReason.LEARNING_DISABLED_OR_PAUSED,
      )
    }
    if (normalizedLang in consent.disabledLanguageIds) {
      return LearningOutcome(
        status = LearningOperationStatus.SKIPPED_LANGUAGE_DISABLED,
        languageId = normalizedLang,
        fieldRejectionReason = FieldRejectionReason.LEARNING_DISABLED_OR_PAUSED,
      )
    }
    return null
  }

  private fun canReadForLanguage(normalizedLang: String): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return false
    return consentStore.isActiveForLanguage(normalizedLang)
  }

  private fun canInspectOrManageStorage(state: PersonalLearningConsentState): Boolean {
    return state.isLearningEnabled || repository.hasPersistedDatabaseFile()
  }

  private fun resolveTargetLanguages(languageFilter: String?): List<String> {
    if (languageFilter.isNullOrBlank()) return SUPPORTED_LANGUAGE_IDS
    return listOf(LanguageManager.normalizeLanguageId(languageFilter))
  }

  private fun mapPrivacyRejectionStatus(fieldReason: FieldRejectionReason?): LearningOperationStatus {
    return when (fieldReason) {
      FieldRejectionReason.DIRECT_BOOT_LOCKED -> LearningOperationStatus.SKIPPED_DIRECT_BOOT_LOCKED
      else -> LearningOperationStatus.SKIPPED_PRIVACY_BLOCKED
    }
  }

  private fun collectPhrasePredictions(
    phrases: List<com.example.learning.storage.LearnedPhraseEntity>,
    expectedPrefix: String,
    ngramOrder: Int,
    activePrefixLength: Int,
    nowMs: Long,
    target: MutableMap<String, PersonalRankedPhrasePrediction>,
  ) {
    val prefixWithSpace = "$expectedPrefix "
    for (entity in phrases) {
      if (!entity.normalizedPhrase.startsWith(prefixWithSpace)) continue
      val remainder = entity.normalizedPhrase.removePrefix(prefixWithSpace).trim()
      if (remainder.isEmpty()) continue
      val nextWord = remainder.substringBefore(' ').trim()
      if (nextWord.isEmpty()) continue

      val candidate =
        PersonalRankedPhrasePrediction(
          nextWord = nextWord,
          fullPhrase = entity.normalizedPhrase,
          useCount = entity.useCount,
          lastUsedAt = entity.lastUsedAt,
          ngramOrder = ngramOrder,
          score =
            PersonalLearningScoring.scorePhrasePrediction(
              entity = entity,
              ngramOrder = ngramOrder,
              nowMs = nowMs,
              activePrefixLength = activePrefixLength,
              targetNextWordLength = nextWord.length,
            ),
        )
      val existing = target[nextWord]
      if (existing == null || candidate.score > existing.score) {
        target[nextWord] = candidate
      }
    }
  }

  /**
   * Expires stale unqualified Stage A candidates older than [LearningQualificationPolicy.candidateExpiryMs]
   * and enforces [LearningQualificationPolicy.maxCandidatesPerLanguage] for [languageId] (or all
   * supported languages if `null`). Never deletes qualified `learned_words` or `learned_phrases`.
   *
   * Returns total number of expired + excess-pruned candidate rows removed.
   */
  suspend fun expireStaleCandidates(
    languageId: String? = null,
    nowMs: Long = clock(),
  ): Int =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext 0
      }
      val cutoffMs = (nowMs - qualificationPolicy.candidateExpiryMs).coerceAtLeast(0L)
      val targetLangs = resolveTargetLanguages(languageId)
      var totalRemoved = 0
      for (langId in targetLangs) {
        val (expired, pruned) =
          runCatching {
            repository.expireAndPruneCandidates(
              languageId = langId,
              cutoffTimestampMs = cutoffMs,
              maxCandidates = qualificationPolicy.maxCandidatesPerLanguage,
            )
          }.getOrDefault(0 to 0)
        totalRemoved += expired + pruned
      }
      totalRemoved
    }

  /**
   * Internal diagnostic helper returning the count of temporary Stage A candidates for [languageId].
   * Candidates are strictly internal and never exposed to the Dashboard or suggestion engine.
   */
  internal suspend fun countPendingCandidates(languageId: String): Int =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext 0
      }
      runCatching { repository.countCandidatesForLanguage(languageId) }.getOrDefault(0)
    }

  /**
   * Internal diagnostic helper returning temporary Stage A candidates for [languageId].
   */
  internal suspend fun getPendingCandidates(
    languageId: String,
    limit: Int = DEFAULT_MANAGEMENT_LIMIT,
  ): List<LearningCandidateEntity> =
    withContext(ioDispatcher) {
      val state = consentStore.currentState()
      if (!DirectBootGuard.isUserUnlocked(appContext) || !canInspectOrManageStorage(state)) {
        return@withContext emptyList()
      }
      runCatching { repository.getCandidatesByLanguage(languageId, limit) }.getOrDefault(emptyList())
    }

  /**
   * Filters out degenerate/meaningless repeated-word phrases (e.g., `"hello hello"`, `"ha ha ha"`).
   */
  private fun isMeaningfulPhraseTokens(rawTokens: List<String>): Boolean {
    if (rawTokens.size < 2 || rawTokens.size > 3) return false
    val normalized = rawTokens.map { PersonalLearningRepository.normalizeLearningToken(it) }
    if (normalized.any { it.isEmpty() }) return false
    // Reject adjacent duplicate words (e.g. "hello hello", "very very good")
    for (i in 1 until normalized.size) {
      if (normalized[i] == normalized[i - 1]) return false
    }
    // Reject all-identical tokens
    if (normalized.toSet().size < 2) return false
    return true
  }

  private suspend fun maybePruneLanguage(normalizedLang: String, nowMs: Long = clock()) {
    if (pruneEveryNWrites <= 0) return
    val counter = writeCountersByLanguage.computeIfAbsent(normalizedLang) { AtomicInteger(0) }
    val count = counter.incrementAndGet()
    if (count % pruneEveryNWrites == 0) {
      runCatching {
        repository.pruneLanguageEntries(
          languageId = normalizedLang,
          maxWords = maxWordsPerLanguage,
          maxPhrases = maxPhrasesPerLanguage,
          maxCorrections = maxCorrectionsPerLanguage,
        )
      }
      runCatching {
        val cutoffMs = (nowMs - qualificationPolicy.candidateExpiryMs).coerceAtLeast(0L)
        repository.expireAndPruneCandidates(
          languageId = normalizedLang,
          cutoffTimestampMs = cutoffMs,
          maxCandidates = qualificationPolicy.maxCandidatesPerLanguage,
        )
      }
    }
  }

  companion object {
    const val DEFAULT_CANDIDATE_LIMIT: Int = 3
    const val MAX_CANDIDATE_LIMIT: Int = 20
    const val DEFAULT_MANAGEMENT_LIMIT: Int = 100
    const val DEFAULT_PRUNE_CHECK_INTERVAL: Int = 64
    const val MAX_CONTEXT_CACHE_ENTRIES: Int = 128
    const val CACHE_TIME_BUCKET_MS: Long = 60_000L
    private const val MAX_RECENT_COMMIT_EVENT_IDS: Int = 64

    val SUPPORTED_LANGUAGE_IDS: List<String> =
      listOf(
        LanguageManager.ID_ENGLISH,
        LanguageManager.ID_BANGLA_PROBHAT,
        LanguageManager.ID_BANGLISH,
        LanguageManager.ID_HINDI_HINGLISH,
      )
  }
}

