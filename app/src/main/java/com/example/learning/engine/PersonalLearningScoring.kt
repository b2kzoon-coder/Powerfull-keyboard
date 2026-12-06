package com.example.learning.engine

import com.example.learning.storage.LearnedPhraseEntity
import com.example.learning.storage.LearnedWordEntity
import com.example.learning.storage.PersonalCorrectionEntity
import kotlin.math.ln
import kotlin.math.pow

/**
 * 100% offline, deterministic, zero-AI mathematical scoring and approval-threshold utilities for
 * the Personal Learning Engine.
 *
 * Design Principles:
 * - Frequency grows logarithmically (`ln(1 + count)`) so a single burst never overwhelms naturally
 *   repeated vocabulary.
 * - Recency decays smoothly with a 30-day half-life so current vocabulary surfaces cleanly while
 *   stale entries naturally fade.
 * - Higher-order context (3-word trigram) receives a deterministic specificity bonus over 2-word
 *   bigrams when both match the active preceding context.
 * - Approved corrections require repeated user approval (`>= 2` approvals) and a strong
 *   approval-to-rejection ratio (`>= 0.65`) so accidental mistypes or rejected auto-corrections
 *   are automatically suppressed.
 */
object PersonalLearningScoring {

  const val RECENCY_HALF_LIFE_MS: Double = 30.0 * 24.0 * 60.0 * 60.0 * 1000.0
  const val MIN_APPROVED_CORRECTION_COUNT: Int = 2
  const val MIN_CORRECTION_APPROVAL_RATIO: Double = 0.65

  // Per-language bounded storage caps to keep encrypted DB lightweight on mobile devices
  const val MAX_WORDS_PER_LANGUAGE: Int = 2_500
  const val MAX_PHRASES_PER_LANGUAGE: Int = 1_500
  const val MAX_CORRECTIONS_PER_LANGUAGE: Int = 1_000

  // Stage A -> Stage B qualification policy defaults (Observed Words != Learned Words)
  const val DEFAULT_MIN_WORD_USES: Int = 3
  const val DEFAULT_MIN_WORD_SESSIONS: Int = 2
  const val DEFAULT_MIN_PHRASE_USES: Int = 3
  const val DEFAULT_MIN_PHRASE_SESSIONS: Int = 2
  const val DEFAULT_SESSION_INACTIVITY_MS: Long = 30L * 60L * 1000L
  const val DEFAULT_CANDIDATE_EXPIRY_MS: Long = 30L * 24L * 60L * 60L * 1000L
  const val MAX_CANDIDATES_PER_LANGUAGE: Int = 1_500
  const val DEFAULT_MAX_PHRASES_PER_UTTERANCE: Int = 6
  const val DEFAULT_DUPLICATE_COMMIT_WINDOW_MS: Long = 80L

  /**
   * Computes a smooth recency decay factor in `(0.15, 1.0]`.
   */
  fun computeRecencyDecay(lastUsedAtMs: Long, nowMs: Long): Double {
    val ageMs = (nowMs - lastUsedAtMs).coerceAtLeast(0L).toDouble()
    val halfLives = ageMs / RECENCY_HALF_LIFE_MS
    val decay = 0.5.pow(halfLives)
    return decay.coerceIn(0.15, 1.0)
  }

  /**
   * Scores a learned word using frequency, explicit suggestion acceptance count, acceptance-affinity
   * ratio, optional active prefix-coverage specificity, and recency decay.
   */
  fun scoreWord(
    entity: LearnedWordEntity,
    nowMs: Long,
    activePrefixLength: Int = 0,
  ): Double {
    val safeUseCount = entity.useCount.coerceAtLeast(0)
    val safeAcceptedCount = entity.acceptedCount.coerceAtLeast(0)
    val freqComponent = ln(1.0 + safeUseCount.toDouble()) * 18.0
    val acceptedComponent = ln(1.0 + safeAcceptedCount.toDouble()) * 12.0
    val acceptanceAffinityBonus =
      if (safeAcceptedCount > 0 && safeUseCount > 0) {
        (safeAcceptedCount.toDouble() / safeUseCount.toDouble()).coerceIn(0.0, 1.0) * 4.5
      } else {
        0.0
      }
    val prefixSpecificityBonus =
      if (activePrefixLength > 0 && entity.normalizedWord.isNotEmpty()) {
        val coverage =
          (activePrefixLength.toDouble() / entity.normalizedWord.length.toDouble())
            .coerceIn(0.0, 1.0)
        coverage * 5.0
      } else {
        0.0
      }
    val recencyFactor = computeRecencyDecay(entity.lastUsedAt, nowMs)
    return (
      freqComponent +
        acceptedComponent +
        acceptanceAffinityBonus +
        prefixSpecificityBonus
      ) * (0.55 + 0.45 * recencyFactor)
  }

  /**
   * Scores a contextual next-word phrase prediction derived from `learned_phrases`.
   * Trigrams (`ngramOrder == 3`) receive a deterministic context-specificity boost over bigrams,
   * and prefix-matching predictions receive an additional prefix-coverage specificity bonus when
   * [activePrefixLength] > 0.
   */
  fun scorePhrasePrediction(
    entity: LearnedPhraseEntity,
    ngramOrder: Int,
    nowMs: Long,
    activePrefixLength: Int = 0,
    targetNextWordLength: Int = 0,
  ): Double {
    val freqComponent = ln(1.0 + entity.useCount.coerceAtLeast(0).toDouble()) * 20.0
    val contextBonus = if (ngramOrder >= 3) 14.0 else 4.0
    val prefixBonus =
      if (activePrefixLength > 0 && targetNextWordLength > 0) {
        val coverage =
          (activePrefixLength.toDouble() / targetNextWordLength.toDouble()).coerceIn(0.0, 1.0)
        3.5 + (coverage * 4.5)
      } else {
        0.0
      }
    val recencyFactor = computeRecencyDecay(entity.lastUsedAt, nowMs)
    return (freqComponent + contextBonus + prefixBonus) * (0.55 + 0.45 * recencyFactor)
  }

  /**
   * Computes a unified adaptive ranking score when merging contextual phrase predictions and
   * personal learned vocabulary completions during active prefix typing (Phase 6).
   *
   * - Contextual phrase predictions matching the preceding committed word(s) and active prefix
   *   receive a contextual relevance priority boost (`+28.0` for 3-word trigrams, `+18.0` for
   *   2-word bigrams).
   * - Candidates supported by BOTH contextual phrase history and personal vocabulary usage/acceptance
   *   history receive a deterministic synergy bonus so frequently accepted contextual words surface
   *   above lower-confidence alternatives.
   */
  fun computeAdaptiveCandidateScore(
    phrasePrediction: PersonalRankedPhrasePrediction?,
    wordCompletion: PersonalRankedWord?,
  ): Double {
    if (phrasePrediction == null && wordCompletion == null) return 0.0
    if (phrasePrediction != null && wordCompletion != null) {
      val contextOrderBoost = if (phrasePrediction.ngramOrder >= 3) 28.0 else 18.0
      val acceptanceSynergy = if (wordCompletion.acceptedCount > 0) 4.0 else 0.0
      return phrasePrediction.score +
        contextOrderBoost +
        (wordCompletion.score * 0.45) +
        acceptanceSynergy
    }
    if (phrasePrediction != null) {
      val contextOrderBoost = if (phrasePrediction.ngramOrder >= 3) 28.0 else 18.0
      return phrasePrediction.score + contextOrderBoost
    }
    return wordCompletion!!.score
  }

  /**
   * Returns `true` only when a personal correction has been explicitly approved enough times and
   * has not been suppressed by user rejections.
   */
  fun isCorrectionApproved(entity: PersonalCorrectionEntity): Boolean {
    if (entity.correctionCount < MIN_APPROVED_CORRECTION_COUNT) return false
    if (entity.correctionCount <= entity.rejectionCount) return false
    return computeApprovalRatio(entity) >= MIN_CORRECTION_APPROVAL_RATIO
  }

  fun computeApprovalRatio(entity: PersonalCorrectionEntity): Double {
    val total = entity.correctionCount.coerceAtLeast(0) + entity.rejectionCount.coerceAtLeast(0)
    if (total == 0) return 0.0
    return entity.correctionCount.coerceAtLeast(0).toDouble() / total.toDouble()
  }

  /**
   * Scores an approved correction using approval count, approval ratio, and recency.
   */
  fun scoreApprovedCorrection(entity: PersonalCorrectionEntity, nowMs: Long): Double {
    val approvalRatio = computeApprovalRatio(entity)
    val countComponent = ln(1.0 + entity.correctionCount.coerceAtLeast(0).toDouble()) * 22.0
    val recencyFactor = computeRecencyDecay(entity.lastUpdatedAt, nowMs)
    return countComponent * approvalRatio * (0.60 + 0.40 * recencyFactor)
  }
}

