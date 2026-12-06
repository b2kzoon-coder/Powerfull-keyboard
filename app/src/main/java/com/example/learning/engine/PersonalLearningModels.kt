package com.example.learning.engine

import androidx.compose.runtime.Immutable
import com.example.learning.privacy.FieldRejectionReason
import com.example.learning.privacy.TokenRejectionReason

/**
 * Deterministic status of a Personal Learning Engine write or maintenance operation.
 * Never embeds raw user text or encryption keys.
 */
enum class LearningOperationStatus {
  LEARNED,
  OBSERVED_CANDIDATE,
  SKIPPED_DUPLICATE_EVENT,
  SKIPPED_NO_CONSENT,
  SKIPPED_PAUSED,
  SKIPPED_LANGUAGE_DISABLED,
  SKIPPED_DIRECT_BOOT_LOCKED,
  SKIPPED_PRIVACY_BLOCKED,
  SKIPPED_INVALID_INPUT,
  SKIPPED_STORAGE_UNAVAILABLE,
}

/**
 * Sanitized outcome returned by [OfflineLearningEngine] write APIs.
 * Contains only categorical status metadata — never raw tokens, phrases, or field text.
 */
@Immutable
data class LearningOutcome(
  val status: LearningOperationStatus,
  val languageId: String,
  val fieldRejectionReason: FieldRejectionReason? = null,
  val tokenRejectionReason: TokenRejectionReason? = null,
  val learnedItemCount: Int = 0,
  val observedCandidateCount: Int = 0,
) {
  val wasLearned: Boolean
    get() = status == LearningOperationStatus.LEARNED && learnedItemCount > 0

  val wasObservedCandidate: Boolean
    get() = status == LearningOperationStatus.OBSERVED_CANDIDATE && observedCandidateCount > 0
}

/**
 * Configurable Stage A -> Stage B qualification policy preventing typing-history over-collection.
 *
 * Core Principle: Observed Words != Learned Words.
 * Words and phrases enter temporary `learning_candidates` storage first and are promoted into
 * permanent `learned_words` / `learned_phrases` only after repeated use across distinct typing
 * sessions.
 */
@Immutable
data class LearningQualificationPolicy(
  val minWordUses: Int = PersonalLearningScoring.DEFAULT_MIN_WORD_USES,
  val minWordSessions: Int = PersonalLearningScoring.DEFAULT_MIN_WORD_SESSIONS,
  val minPhraseUses: Int = PersonalLearningScoring.DEFAULT_MIN_PHRASE_USES,
  val minPhraseSessions: Int = PersonalLearningScoring.DEFAULT_MIN_PHRASE_SESSIONS,
  val sessionInactivityMs: Long = PersonalLearningScoring.DEFAULT_SESSION_INACTIVITY_MS,
  val candidateExpiryMs: Long = PersonalLearningScoring.DEFAULT_CANDIDATE_EXPIRY_MS,
  val maxCandidatesPerLanguage: Int = PersonalLearningScoring.MAX_CANDIDATES_PER_LANGUAGE,
  val maxPhrasesPerUtterance: Int = PersonalLearningScoring.DEFAULT_MAX_PHRASES_PER_UTTERANCE,
  val duplicateCommitWindowMs: Long = PersonalLearningScoring.DEFAULT_DUPLICATE_COMMIT_WINDOW_MS,
) {
  companion object {
    val DEFAULT: LearningQualificationPolicy = LearningQualificationPolicy()
  }
}

/**
 * Offline consent and per-language toggle state for the Personal Learning System.
 *
 * Security Invariant:
 * - [isLearningEnabled] defaults strictly to `false` (explicit opt-in consent required).
 */
@Immutable
data class PersonalLearningConsentState(
  val isLearningEnabled: Boolean = false,
  val isLearningPaused: Boolean = false,
  val consentGrantedAtMs: Long = 0L,
  val disabledLanguageIds: Set<String> = emptySet(),
) {
  fun isActiveForLanguage(normalizedLanguageId: String): Boolean {
    return isLearningEnabled && !isLearningPaused && normalizedLanguageId !in disabledLanguageIds
  }
}

/**
 * Ranked personal vocabulary candidate computed offline from encrypted `learned_words`.
 */
@Immutable
data class PersonalRankedWord(
  val normalizedWord: String,
  val useCount: Int,
  val acceptedCount: Int,
  val lastUsedAt: Long,
  val score: Double,
)

/**
 * Ranked contextual next-word candidate derived offline from encrypted `learned_phrases`
 * (supports both 2-word bigrams and 3-word trigrams).
 */
@Immutable
data class PersonalRankedPhrasePrediction(
  val nextWord: String,
  val fullPhrase: String,
  val useCount: Int,
  val lastUsedAt: Long,
  val ngramOrder: Int,
  val score: Double,
)

/**
 * Ranked user-approved correction `(originalToken -> correctedToken)` derived offline from
 * encrypted `personal_corrections` after passing approval and rejection-suppression thresholds.
 */
@Immutable
data class PersonalApprovedCorrection(
  val originalToken: String,
  val correctedToken: String,
  val correctionCount: Int,
  val rejectionCount: Int,
  val approvalRatio: Double,
  val lastUpdatedAt: Long,
  val score: Double,
)

/**
 * Aggregate per-language counts stored in encrypted local storage.
 */
@Immutable
data class LanguageLearningStats(
  val languageId: String,
  val wordCount: Int,
  val phraseCount: Int,
  val correctionCount: Int,
  val isLanguageEnabled: Boolean,
)

/**
 * User-manageable learned vocabulary item displayed in the Personal Learning Dashboard (Phase 5).
 */
@Immutable
data class ManagedLearnedWordItem(
  val id: Long,
  val languageId: String,
  val normalizedWord: String,
  val useCount: Int,
  val acceptedCount: Int,
  val lastUsedAt: Long,
  val score: Double,
)

/**
 * User-manageable learned 2-word / 3-word phrase item displayed in the Personal Learning Dashboard (Phase 5).
 */
@Immutable
data class ManagedLearnedPhraseItem(
  val id: Long,
  val languageId: String,
  val normalizedPhrase: String,
  val useCount: Int,
  val lastUsedAt: Long,
  val ngramOrder: Int,
  val score: Double,
)

/**
 * User-manageable approved correction pair displayed in the Personal Learning Dashboard (Phase 5).
 */
@Immutable
data class ManagedApprovedCorrectionItem(
  val id: Long,
  val languageId: String,
  val originalToken: String,
  val correctedToken: String,
  val correctionCount: Int,
  val rejectionCount: Int,
  val approvalRatio: Double,
  val lastUpdatedAt: Long,
  val score: Double,
)

/**
 * Aggregate Personal Learning overview statistics across all supported languages (Phase 5).
 */
@Immutable
data class PersonalLearningOverviewStats(
  val totalWords: Int,
  val totalPhrases: Int,
  val totalApprovedCorrections: Int,
  val statsByLanguage: List<LanguageLearningStats>,
)

/**
 * Lightweight, pre-fetched snapshot of personal learned candidates passed to
 * [com.example.suggestion.SmartSuggestionEngine] during suggestion computation.
 */
@Immutable
data class PersonalSuggestionContext(
  val approvedCorrections: List<PersonalApprovedCorrection> = emptyList(),
  val contextualPhrasePredictions: List<PersonalRankedPhrasePrediction> = emptyList(),
  val personalWordCompletions: List<PersonalRankedWord> = emptyList(),
  val previousContextWords: List<String> = emptyList(),
  val generation: Long = 0L,
  val fromCache: Boolean = false,
) {
  val isEmpty: Boolean
    get() =
      approvedCorrections.isEmpty() &&
        contextualPhrasePredictions.isEmpty() &&
        personalWordCompletions.isEmpty()
}

/**
 * Diagnostic cache metrics for [OfflineLearningEngine]'s generation-invalidated LRU context cache
 * (Phase 6 Performance & Cache Invalidation verification).
 */
@Immutable
data class PersonalContextCacheStats(
  val generation: Long,
  val cacheSize: Int,
  val hitCount: Long,
  val missCount: Long,
  val invalidationCount: Long,
)


