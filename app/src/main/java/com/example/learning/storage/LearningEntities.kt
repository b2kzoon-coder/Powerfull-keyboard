package com.example.learning.storage

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Minimal normalized vocabulary entry for a single isolated language profile.
 *
 * Privacy Rules:
 * - Stores only a single normalized word (never sentences, paragraphs, or raw messages).
 * - Language profiles are strictly isolated via `(language_id, normalized_word)`.
 */
@Immutable
@Entity(
  tableName = "learned_words",
  indices = [
    Index(value = ["language_id", "normalized_word"], unique = true, name = "idx_learned_words_lang_word_unique"),
    Index(value = ["language_id", "use_count", "last_used_at"], name = "idx_learned_words_lang_freq"),
    Index(value = ["language_id", "last_used_at"], name = "idx_learned_words_lang_recent"),
  ],
)
data class LearnedWordEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "id")
  val id: Long = 0L,
  @ColumnInfo(name = "language_id")
  val languageId: String,
  @ColumnInfo(name = "normalized_word")
  val normalizedWord: String,
  @ColumnInfo(name = "use_count")
  val useCount: Int = 1,
  @ColumnInfo(name = "accepted_count")
  val acceptedCount: Int = 0,
  @ColumnInfo(name = "last_used_at")
  val lastUsedAt: Long,
  @ColumnInfo(name = "created_at")
  val createdAt: Long,
)

/**
 * Short normalized phrase entry (strictly 2..3 safe words) isolated per language profile.
 * Never stores full sentences, paragraphs, or raw voice transcripts.
 */
@Immutable
@Entity(
  tableName = "learned_phrases",
  indices = [
    Index(value = ["language_id", "normalized_phrase"], unique = true, name = "idx_learned_phrases_lang_phrase_unique"),
    Index(value = ["language_id", "use_count", "last_used_at"], name = "idx_learned_phrases_lang_freq"),
  ],
)
data class LearnedPhraseEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "id")
  val id: Long = 0L,
  @ColumnInfo(name = "language_id")
  val languageId: String,
  @ColumnInfo(name = "normalized_phrase")
  val normalizedPhrase: String,
  @ColumnInfo(name = "use_count")
  val useCount: Int = 1,
  @ColumnInfo(name = "last_used_at")
  val lastUsedAt: Long,
)

/**
 * Repeated personal correction mapping `(original_token -> corrected_token)` isolated per language.
 */
@Immutable
@Entity(
  tableName = "personal_corrections",
  indices = [
    Index(
      value = ["language_id", "original_token", "corrected_token"],
      unique = true,
      name = "idx_personal_corrections_lang_pair_unique",
    ),
    Index(
      value = ["language_id", "original_token", "correction_count"],
      name = "idx_personal_corrections_lang_lookup",
    ),
  ],
)
data class PersonalCorrectionEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "id")
  val id: Long = 0L,
  @ColumnInfo(name = "language_id")
  val languageId: String,
  @ColumnInfo(name = "original_token")
  val originalToken: String,
  @ColumnInfo(name = "corrected_token")
  val correctedToken: String,
  @ColumnInfo(name = "correction_count")
  val correctionCount: Int = 1,
  @ColumnInfo(name = "rejection_count")
  val rejectionCount: Int = 0,
  @ColumnInfo(name = "last_updated_at")
  val lastUpdatedAt: Long,
)

/**
 * Per-language schema and maintenance metadata for Personal Learning storage.
 */
@Immutable
@Entity(tableName = "learning_metadata")
data class LearningMetadataEntity(
  @PrimaryKey
  @ColumnInfo(name = "language_id")
  val languageId: String,
  @ColumnInfo(name = "schema_version")
  val schemaVersion: Int,
  @ColumnInfo(name = "learning_enabled")
  val learningEnabled: Boolean = false,
  @ColumnInfo(name = "last_maintenance_at")
  val lastMaintenanceAt: Long = 0L,
)

/**
 * Candidate type discriminator stored in `learning_candidates.candidate_type`.
 */
object LearningCandidateTypes {
  const val WORD: String = "WORD"
  const val PHRASE: String = "PHRASE"
}

/**
 * Lifecycle status discriminator stored in `learning_candidates.qualification_status`.
 */
object CandidateQualificationStatus {
  const val CANDIDATE: String = "CANDIDATE"
  const val PROMOTED: String = "PROMOTED"
}

/**
 * Stage A temporary candidate entry for newly observed words and 2..3-word phrases.
 *
 * Core Principle: Observed Words != Learned Words.
 * - Newly typed tokens and phrases enter `learning_candidates` inside the same encrypted
 *   SQLCipher vault without polluting `learned_words` or `learned_phrases`.
 * - Promoted atomically into `learned_words` / `learned_phrases` only after meeting repeated
 *   multi-session usage thresholds.
 * - Never displayed on the Personal Learning Dashboard, never used by SmartSuggestionEngine,
 *   and never exported in Phase 7 encrypted backups.
 * - Strictly isolated per `(language_id, candidate_type, normalized_text)`.
 */
@Immutable
@Entity(
  tableName = "learning_candidates",
  indices = [
    Index(
      value = ["language_id", "candidate_type", "normalized_text"],
      unique = true,
      name = "idx_learning_candidates_lang_type_text_unique",
    ),
    Index(
      value = ["language_id", "last_observed_at"],
      name = "idx_learning_candidates_lang_last_obs",
    ),
    Index(
      value = ["language_id", "usage_count", "session_count", "last_observed_at"],
      name = "idx_learning_candidates_lang_rank",
    ),
  ],
)
data class LearningCandidateEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "id")
  val id: Long = 0L,
  @ColumnInfo(name = "language_id")
  val languageId: String,
  @ColumnInfo(name = "candidate_type")
  val candidateType: String,
  @ColumnInfo(name = "normalized_text")
  val normalizedText: String,
  @ColumnInfo(name = "usage_count")
  val usageCount: Int = 1,
  @ColumnInfo(name = "accepted_count")
  val acceptedCount: Int = 0,
  @ColumnInfo(name = "first_observed_at")
  val firstObservedAt: Long,
  @ColumnInfo(name = "last_observed_at")
  val lastObservedAt: Long,
  @ColumnInfo(name = "session_count")
  val sessionCount: Int = 1,
  @ColumnInfo(name = "last_session_id")
  val lastSessionId: Long = 1L,
  @ColumnInfo(name = "qualification_status")
  val qualificationStatus: String = CandidateQualificationStatus.CANDIDATE,
)

/**
 * Atomic outcome of observing a word or phrase through the Two-Stage Personal Learning pipeline.
 */
enum class CandidateTransitionStatus {
  OBSERVED_CANDIDATE,
  PROMOTED_NEW,
  UPDATED_EXISTING_LEARNED,
}

@Immutable
data class WordObservationOutcome(
  val status: CandidateTransitionStatus,
  val learnedWord: LearnedWordEntity? = null,
  val candidate: LearningCandidateEntity? = null,
)

@Immutable
data class PhraseObservationOutcome(
  val status: CandidateTransitionStatus,
  val learnedPhrase: LearnedPhraseEntity? = null,
  val candidate: LearningCandidateEntity? = null,
)

