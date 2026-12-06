package com.example.learning.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update

/**
 * Data Access Object for the encrypted Personal Learning Room database.
 *
 * All queries are `suspend` and bounded by explicit `LIMIT` clauses to keep memory bounded
 * and prevent Main Thread blocking.
 */
@Dao
interface LearningStorageDao {

  // =========================================================================
  // Learned Words
  // =========================================================================

  @Query(
    """
    SELECT * FROM learned_words
    WHERE language_id = :languageId AND normalized_word = :normalizedWord
    LIMIT 1
    """
  )
  suspend fun findWord(languageId: String, normalizedWord: String): LearnedWordEntity?

  @Insert(onConflict = OnConflictStrategy.ABORT)
  suspend fun insertWord(entity: LearnedWordEntity): Long

  @Update
  suspend fun updateWord(entity: LearnedWordEntity): Int

  @Transaction
  suspend fun upsertWordAtomically(
    languageId: String,
    normalizedWord: String,
    acceptedDelta: Int,
    timestampMs: Long,
  ): LearnedWordEntity {
    val existing = findWord(languageId, normalizedWord)
    return if (existing != null) {
      val updated =
        existing.copy(
          useCount = existing.useCount + 1,
          acceptedCount = existing.acceptedCount + acceptedDelta.coerceAtLeast(0),
          lastUsedAt = maxOf(existing.lastUsedAt, timestampMs),
        )
      updateWord(updated)
      updated
    } else {
      val created =
        LearnedWordEntity(
          languageId = languageId,
          normalizedWord = normalizedWord,
          useCount = 1,
          acceptedCount = acceptedDelta.coerceAtLeast(0),
          lastUsedAt = timestampMs,
          createdAt = timestampMs,
        )
      val newId = insertWord(created)
      created.copy(id = newId)
    }
  }

  @Query(
    """
    SELECT * FROM learned_words
    WHERE language_id = :languageId
    ORDER BY normalized_word ASC
    LIMIT :limit
    """
  )
  suspend fun getWordsByLanguage(languageId: String, limit: Int): List<LearnedWordEntity>

  @Query(
    """
    SELECT * FROM learned_words
    WHERE language_id = :languageId
    ORDER BY use_count DESC, accepted_count DESC, last_used_at DESC
    LIMIT :limit
    """
  )
  suspend fun getFrequentlyUsedWords(languageId: String, limit: Int): List<LearnedWordEntity>

  @Query(
    """
    SELECT * FROM learned_words
    WHERE language_id = :languageId
    ORDER BY last_used_at DESC, use_count DESC
    LIMIT :limit
    """
  )
  suspend fun getRecentlyUsedWords(languageId: String, limit: Int): List<LearnedWordEntity>

  @Query("DELETE FROM learned_words WHERE id = :id")
  suspend fun deleteWordById(id: Long): Int

  @Query("DELETE FROM learned_words WHERE language_id = :languageId")
  suspend fun deleteWordsForLanguage(languageId: String): Int

  @Query("DELETE FROM learned_words")
  suspend fun deleteAllWords(): Int

  @Query(
    """
    SELECT * FROM learned_words
    WHERE language_id = :languageId AND normalized_word LIKE :prefixPattern ESCAPE '\'
    ORDER BY use_count DESC, accepted_count DESC, last_used_at DESC
    LIMIT :limit
    """
  )
  suspend fun findWordsByPrefix(
    languageId: String,
    prefixPattern: String,
    limit: Int,
  ): List<LearnedWordEntity>

  @Query("SELECT COUNT(*) FROM learned_words WHERE language_id = :languageId")
  suspend fun countWordsForLanguage(languageId: String): Int

  @Query(
    """
    DELETE FROM learned_words
    WHERE language_id = :languageId
      AND id NOT IN (
        SELECT id FROM learned_words
        WHERE language_id = :languageId
        ORDER BY use_count DESC, accepted_count DESC, last_used_at DESC
        LIMIT :maxKeep
      )
    """
  )
  suspend fun pruneLeastUsedWords(languageId: String, maxKeep: Int): Int

  // =========================================================================
  // Learned Phrases
  // =========================================================================

  @Query(
    """
    SELECT * FROM learned_phrases
    WHERE language_id = :languageId AND normalized_phrase = :normalizedPhrase
    LIMIT 1
    """
  )
  suspend fun findPhrase(languageId: String, normalizedPhrase: String): LearnedPhraseEntity?

  @Insert(onConflict = OnConflictStrategy.ABORT)
  suspend fun insertPhrase(entity: LearnedPhraseEntity): Long

  @Update
  suspend fun updatePhrase(entity: LearnedPhraseEntity): Int

  @Transaction
  suspend fun upsertPhraseAtomically(
    languageId: String,
    normalizedPhrase: String,
    timestampMs: Long,
  ): LearnedPhraseEntity {
    val existing = findPhrase(languageId, normalizedPhrase)
    return if (existing != null) {
      val updated =
        existing.copy(
          useCount = existing.useCount + 1,
          lastUsedAt = maxOf(existing.lastUsedAt, timestampMs),
        )
      updatePhrase(updated)
      updated
    } else {
      val created =
        LearnedPhraseEntity(
          languageId = languageId,
          normalizedPhrase = normalizedPhrase,
          useCount = 1,
          lastUsedAt = timestampMs,
        )
      val newId = insertPhrase(created)
      created.copy(id = newId)
    }
  }

  @Query(
    """
    SELECT * FROM learned_phrases
    WHERE language_id = :languageId
    ORDER BY use_count DESC, last_used_at DESC
    LIMIT :limit
    """
  )
  suspend fun getPhrasesByLanguage(languageId: String, limit: Int): List<LearnedPhraseEntity>

  @Query("DELETE FROM learned_phrases WHERE id = :id")
  suspend fun deletePhraseById(id: Long): Int

  @Query("DELETE FROM learned_phrases WHERE language_id = :languageId")
  suspend fun deletePhrasesForLanguage(languageId: String): Int

  @Query(
    """
    SELECT * FROM learned_phrases
    WHERE language_id = :languageId AND normalized_phrase LIKE :prefixPattern ESCAPE '\'
    ORDER BY use_count DESC, last_used_at DESC
    LIMIT :limit
    """
  )
  suspend fun findPhrasesByPrefix(
    languageId: String,
    prefixPattern: String,
    limit: Int,
  ): List<LearnedPhraseEntity>

  @Query("SELECT COUNT(*) FROM learned_phrases WHERE language_id = :languageId")
  suspend fun countPhrasesForLanguage(languageId: String): Int

  @Query(
    """
    DELETE FROM learned_phrases
    WHERE language_id = :languageId
      AND id NOT IN (
        SELECT id FROM learned_phrases
        WHERE language_id = :languageId
        ORDER BY use_count DESC, last_used_at DESC
        LIMIT :maxKeep
      )
    """
  )
  suspend fun pruneLeastUsedPhrases(languageId: String, maxKeep: Int): Int

  @Query("DELETE FROM learned_phrases")
  suspend fun deleteAllPhrases(): Int

  // =========================================================================
  // Personal Corrections
  // =========================================================================

  @Query(
    """
    SELECT * FROM personal_corrections
    WHERE language_id = :languageId
      AND original_token = :originalToken
      AND corrected_token = :correctedToken
    LIMIT 1
    """
  )
  suspend fun findCorrection(
    languageId: String,
    originalToken: String,
    correctedToken: String,
  ): PersonalCorrectionEntity?

  @Insert(onConflict = OnConflictStrategy.ABORT)
  suspend fun insertCorrection(entity: PersonalCorrectionEntity): Long

  @Update
  suspend fun updateCorrection(entity: PersonalCorrectionEntity): Int

  @Transaction
  suspend fun upsertCorrectionAtomically(
    languageId: String,
    originalToken: String,
    correctedToken: String,
    rejected: Boolean,
    timestampMs: Long,
  ): PersonalCorrectionEntity {
    val existing = findCorrection(languageId, originalToken, correctedToken)
    return if (existing != null) {
      val updated =
        existing.copy(
          correctionCount = if (rejected) existing.correctionCount else existing.correctionCount + 1,
          rejectionCount = if (rejected) existing.rejectionCount + 1 else existing.rejectionCount,
          lastUpdatedAt = maxOf(existing.lastUpdatedAt, timestampMs),
        )
      updateCorrection(updated)
      updated
    } else {
      val created =
        PersonalCorrectionEntity(
          languageId = languageId,
          originalToken = originalToken,
          correctedToken = correctedToken,
          correctionCount = if (rejected) 0 else 1,
          rejectionCount = if (rejected) 1 else 0,
          lastUpdatedAt = timestampMs,
        )
      val newId = insertCorrection(created)
      created.copy(id = newId)
    }
  }

  @Query(
    """
    SELECT * FROM personal_corrections
    WHERE language_id = :languageId
    ORDER BY correction_count DESC, last_updated_at DESC
    LIMIT :limit
    """
  )
  suspend fun getCorrectionsByLanguage(languageId: String, limit: Int): List<PersonalCorrectionEntity>

  @Query(
    """
    SELECT * FROM personal_corrections
    WHERE language_id = :languageId AND original_token = :originalToken
    ORDER BY correction_count DESC, last_updated_at DESC
    LIMIT :limit
    """
  )
  suspend fun getCorrectionsForOriginalToken(
    languageId: String,
    originalToken: String,
    limit: Int,
  ): List<PersonalCorrectionEntity>

  @Query("DELETE FROM personal_corrections WHERE id = :id")
  suspend fun deleteCorrectionById(id: Long): Int

  @Query("DELETE FROM personal_corrections WHERE language_id = :languageId")
  suspend fun deleteCorrectionsForLanguage(languageId: String): Int

  @Query("SELECT COUNT(*) FROM personal_corrections WHERE language_id = :languageId")
  suspend fun countCorrectionsForLanguage(languageId: String): Int

  @Query(
    """
    DELETE FROM personal_corrections
    WHERE language_id = :languageId
      AND id NOT IN (
        SELECT id FROM personal_corrections
        WHERE language_id = :languageId
        ORDER BY correction_count DESC, last_updated_at DESC
        LIMIT :maxKeep
      )
    """
  )
  suspend fun pruneLeastUsedCorrections(languageId: String, maxKeep: Int): Int

  @Query("DELETE FROM personal_corrections")
  suspend fun deleteAllCorrections(): Int

  // =========================================================================
  // Stage A: Temporary Learning Candidates & Atomic Promotion
  // =========================================================================

  @Query(
    """
    SELECT * FROM learning_candidates
    WHERE language_id = :languageId
      AND candidate_type = :candidateType
      AND normalized_text = :normalizedText
    LIMIT 1
    """
  )
  suspend fun findCandidate(
    languageId: String,
    candidateType: String,
    normalizedText: String,
  ): LearningCandidateEntity?

  @Insert(onConflict = OnConflictStrategy.ABORT)
  suspend fun insertCandidate(entity: LearningCandidateEntity): Long

  @Update
  suspend fun updateCandidate(entity: LearningCandidateEntity): Int

  @Query("DELETE FROM learning_candidates WHERE id = :id")
  suspend fun deleteCandidateById(id: Long): Int

  @Query(
    """
    DELETE FROM learning_candidates
    WHERE language_id = :languageId
      AND candidate_type = :candidateType
      AND normalized_text = :normalizedText
    """
  )
  suspend fun deleteCandidateByKey(
    languageId: String,
    candidateType: String,
    normalizedText: String,
  ): Int

  @Query(
    """
    SELECT * FROM learning_candidates
    WHERE language_id = :languageId
    ORDER BY usage_count DESC, session_count DESC, last_observed_at DESC
    LIMIT :limit
    """
  )
  suspend fun getCandidatesByLanguage(languageId: String, limit: Int): List<LearningCandidateEntity>

  @Query(
    """
    SELECT * FROM learning_candidates
    WHERE language_id = :languageId AND candidate_type = :candidateType
    ORDER BY usage_count DESC, session_count DESC, last_observed_at DESC
    LIMIT :limit
    """
  )
  suspend fun getCandidatesByLanguageAndType(
    languageId: String,
    candidateType: String,
    limit: Int,
  ): List<LearningCandidateEntity>

  @Query("SELECT COUNT(*) FROM learning_candidates WHERE language_id = :languageId")
  suspend fun countCandidatesForLanguage(languageId: String): Int

  @Query(
    """
    SELECT COUNT(*) FROM learning_candidates
    WHERE language_id = :languageId AND candidate_type = :candidateType
    """
  )
  suspend fun countCandidatesForLanguageAndType(languageId: String, candidateType: String): Int

  @Query(
    """
    DELETE FROM learning_candidates
    WHERE language_id = :languageId AND last_observed_at < :cutoffTimestampMs
    """
  )
  suspend fun deleteExpiredCandidates(languageId: String, cutoffTimestampMs: Long): Int

  @Query(
    """
    DELETE FROM learning_candidates
    WHERE language_id = :languageId
      AND id NOT IN (
        SELECT id FROM learning_candidates
        WHERE language_id = :languageId
        ORDER BY usage_count DESC, session_count DESC, last_observed_at DESC
        LIMIT :maxKeep
      )
    """
  )
  suspend fun pruneExcessCandidates(languageId: String, maxKeep: Int): Int

  @Query("DELETE FROM learning_candidates WHERE language_id = :languageId")
  suspend fun deleteCandidatesForLanguage(languageId: String): Int

  @Query("DELETE FROM learning_candidates")
  suspend fun deleteAllCandidates(): Int

  @Transaction
  suspend fun observeWordCandidateAndMaybePromote(
    languageId: String,
    normalizedWord: String,
    acceptedDelta: Int,
    timestampMs: Long,
    sessionId: Long,
    explicitSessionBoundary: Boolean,
    minUses: Int,
    minSessions: Int,
    sessionInactivityMs: Long,
  ): WordObservationOutcome {
    val safeAcceptedDelta = acceptedDelta.coerceAtLeast(0)
    val safeMinUses = minUses.coerceAtLeast(1)
    val safeMinSessions = minSessions.coerceAtLeast(1)

    // Already promoted/learned in Stage B -> update permanent record directly
    val existingLearned = findWord(languageId, normalizedWord)
    if (existingLearned != null) {
      val updated =
        existingLearned.copy(
          useCount = existingLearned.useCount + 1,
          acceptedCount = existingLearned.acceptedCount + safeAcceptedDelta,
          lastUsedAt = maxOf(existingLearned.lastUsedAt, timestampMs),
        )
      updateWord(updated)
      deleteCandidateByKey(languageId, LearningCandidateTypes.WORD, normalizedWord)
      return WordObservationOutcome(
        status = CandidateTransitionStatus.UPDATED_EXISTING_LEARNED,
        learnedWord = updated,
      )
    }

    val existingCandidate = findCandidate(languageId, LearningCandidateTypes.WORD, normalizedWord)
    if (existingCandidate == null) {
      if (1 >= safeMinUses && 1 >= safeMinSessions) {
        val created =
          LearnedWordEntity(
            languageId = languageId,
            normalizedWord = normalizedWord,
            useCount = 1,
            acceptedCount = safeAcceptedDelta,
            lastUsedAt = timestampMs,
            createdAt = timestampMs,
          )
        val newId = insertWord(created)
        return WordObservationOutcome(
          status = CandidateTransitionStatus.PROMOTED_NEW,
          learnedWord = created.copy(id = newId),
        )
      }
      val createdCandidate =
        LearningCandidateEntity(
          languageId = languageId,
          candidateType = LearningCandidateTypes.WORD,
          normalizedText = normalizedWord,
          usageCount = 1,
          acceptedCount = safeAcceptedDelta,
          firstObservedAt = timestampMs,
          lastObservedAt = timestampMs,
          sessionCount = 1,
          lastSessionId = sessionId,
          qualificationStatus = CandidateQualificationStatus.CANDIDATE,
        )
      val newCandidateId = insertCandidate(createdCandidate)
      return WordObservationOutcome(
        status = CandidateTransitionStatus.OBSERVED_CANDIDATE,
        candidate = createdCandidate.copy(id = newCandidateId),
      )
    }

    val elapsedSinceLastMs = (timestampMs - existingCandidate.lastObservedAt).coerceAtLeast(0L)
    val isNewSession =
      (sessionInactivityMs > 0L && elapsedSinceLastMs >= sessionInactivityMs) ||
        (explicitSessionBoundary && sessionId != existingCandidate.lastSessionId)
    val updatedUsageCount = existingCandidate.usageCount + 1
    val updatedAcceptedCount = existingCandidate.acceptedCount + safeAcceptedDelta
    val updatedSessionCount =
      if (isNewSession) existingCandidate.sessionCount + 1 else existingCandidate.sessionCount
    val updatedLastObservedAt = maxOf(existingCandidate.lastObservedAt, timestampMs)

    if (updatedUsageCount >= safeMinUses && updatedSessionCount >= safeMinSessions) {
      val promoted =
        LearnedWordEntity(
          languageId = languageId,
          normalizedWord = normalizedWord,
          useCount = updatedUsageCount,
          acceptedCount = updatedAcceptedCount,
          lastUsedAt = updatedLastObservedAt,
          createdAt = existingCandidate.firstObservedAt,
        )
      val newWordId = insertWord(promoted)
      deleteCandidateById(existingCandidate.id)
      return WordObservationOutcome(
        status = CandidateTransitionStatus.PROMOTED_NEW,
        learnedWord = promoted.copy(id = newWordId),
      )
    }

    val updatedCandidate =
      existingCandidate.copy(
        usageCount = updatedUsageCount,
        acceptedCount = updatedAcceptedCount,
        lastObservedAt = updatedLastObservedAt,
        sessionCount = updatedSessionCount,
        lastSessionId = sessionId,
        qualificationStatus = CandidateQualificationStatus.CANDIDATE,
      )
    updateCandidate(updatedCandidate)
    return WordObservationOutcome(
      status = CandidateTransitionStatus.OBSERVED_CANDIDATE,
      candidate = updatedCandidate,
    )
  }

  @Transaction
  suspend fun observePhraseCandidateAndMaybePromote(
    languageId: String,
    normalizedPhrase: String,
    timestampMs: Long,
    sessionId: Long,
    explicitSessionBoundary: Boolean,
    minUses: Int,
    minSessions: Int,
    sessionInactivityMs: Long,
  ): PhraseObservationOutcome {
    val safeMinUses = minUses.coerceAtLeast(1)
    val safeMinSessions = minSessions.coerceAtLeast(1)

    // Already promoted/learned in Stage B -> update permanent phrase directly
    val existingLearned = findPhrase(languageId, normalizedPhrase)
    if (existingLearned != null) {
      val updated =
        existingLearned.copy(
          useCount = existingLearned.useCount + 1,
          lastUsedAt = maxOf(existingLearned.lastUsedAt, timestampMs),
        )
      updatePhrase(updated)
      deleteCandidateByKey(languageId, LearningCandidateTypes.PHRASE, normalizedPhrase)
      return PhraseObservationOutcome(
        status = CandidateTransitionStatus.UPDATED_EXISTING_LEARNED,
        learnedPhrase = updated,
      )
    }

    val existingCandidate = findCandidate(languageId, LearningCandidateTypes.PHRASE, normalizedPhrase)
    if (existingCandidate == null) {
      if (1 >= safeMinUses && 1 >= safeMinSessions) {
        val created =
          LearnedPhraseEntity(
            languageId = languageId,
            normalizedPhrase = normalizedPhrase,
            useCount = 1,
            lastUsedAt = timestampMs,
          )
        val newId = insertPhrase(created)
        return PhraseObservationOutcome(
          status = CandidateTransitionStatus.PROMOTED_NEW,
          learnedPhrase = created.copy(id = newId),
        )
      }
      val createdCandidate =
        LearningCandidateEntity(
          languageId = languageId,
          candidateType = LearningCandidateTypes.PHRASE,
          normalizedText = normalizedPhrase,
          usageCount = 1,
          acceptedCount = 0,
          firstObservedAt = timestampMs,
          lastObservedAt = timestampMs,
          sessionCount = 1,
          lastSessionId = sessionId,
          qualificationStatus = CandidateQualificationStatus.CANDIDATE,
        )
      val newCandidateId = insertCandidate(createdCandidate)
      return PhraseObservationOutcome(
        status = CandidateTransitionStatus.OBSERVED_CANDIDATE,
        candidate = createdCandidate.copy(id = newCandidateId),
      )
    }

    val elapsedSinceLastMs = (timestampMs - existingCandidate.lastObservedAt).coerceAtLeast(0L)
    val isNewSession =
      (sessionInactivityMs > 0L && elapsedSinceLastMs >= sessionInactivityMs) ||
        (explicitSessionBoundary && sessionId != existingCandidate.lastSessionId)
    val updatedUsageCount = existingCandidate.usageCount + 1
    val updatedSessionCount =
      if (isNewSession) existingCandidate.sessionCount + 1 else existingCandidate.sessionCount
    val updatedLastObservedAt = maxOf(existingCandidate.lastObservedAt, timestampMs)

    if (updatedUsageCount >= safeMinUses && updatedSessionCount >= safeMinSessions) {
      val promoted =
        LearnedPhraseEntity(
          languageId = languageId,
          normalizedPhrase = normalizedPhrase,
          useCount = updatedUsageCount,
          lastUsedAt = updatedLastObservedAt,
        )
      val newPhraseId = insertPhrase(promoted)
      deleteCandidateById(existingCandidate.id)
      return PhraseObservationOutcome(
        status = CandidateTransitionStatus.PROMOTED_NEW,
        learnedPhrase = promoted.copy(id = newPhraseId),
      )
    }

    val updatedCandidate =
      existingCandidate.copy(
        usageCount = updatedUsageCount,
        lastObservedAt = updatedLastObservedAt,
        sessionCount = updatedSessionCount,
        lastSessionId = sessionId,
        qualificationStatus = CandidateQualificationStatus.CANDIDATE,
      )
    updateCandidate(updatedCandidate)
    return PhraseObservationOutcome(
      status = CandidateTransitionStatus.OBSERVED_CANDIDATE,
      candidate = updatedCandidate,
    )
  }

  // =========================================================================
  // Learning Metadata & Atomic Language/Global Clear
  // =========================================================================

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertMetadata(entity: LearningMetadataEntity)

  @Query("SELECT * FROM learning_metadata WHERE language_id = :languageId LIMIT 1")
  suspend fun getMetadata(languageId: String): LearningMetadataEntity?

  @Query("DELETE FROM learning_metadata WHERE language_id = :languageId")
  suspend fun deleteMetadataForLanguage(languageId: String): Int

  @Query("DELETE FROM learning_metadata")
  suspend fun deleteAllMetadata(): Int

  @Transaction
  suspend fun clearLanguageAtomically(languageId: String) {
    deleteWordsForLanguage(languageId)
    deletePhrasesForLanguage(languageId)
    deleteCorrectionsForLanguage(languageId)
    deleteCandidatesForLanguage(languageId)
    deleteMetadataForLanguage(languageId)
  }

  @Transaction
  suspend fun clearAllAtomically() {
    deleteAllWords()
    deleteAllPhrases()
    deleteAllCorrections()
    deleteAllCandidates()
    deleteAllMetadata()
  }

  // =========================================================================
  // Backup Export & Transactional Restore (Phase 7)
  // =========================================================================

  @Query("SELECT * FROM learned_words ORDER BY language_id ASC, normalized_word ASC")
  suspend fun getAllWordsForBackup(): List<LearnedWordEntity>

  @Query("SELECT * FROM learned_phrases ORDER BY language_id ASC, normalized_phrase ASC")
  suspend fun getAllPhrasesForBackup(): List<LearnedPhraseEntity>

  @Query("SELECT * FROM personal_corrections ORDER BY language_id ASC, original_token ASC")
  suspend fun getAllCorrectionsForBackup(): List<PersonalCorrectionEntity>

  @Query("SELECT * FROM learning_metadata ORDER BY language_id ASC")
  suspend fun getAllMetadataForBackup(): List<LearningMetadataEntity>

  @Transaction
  suspend fun mergeWordFromBackup(imported: LearnedWordEntity) {
    val existing = findWord(imported.languageId, imported.normalizedWord)
    if (existing != null) {
      val merged =
        existing.copy(
          useCount = maxOf(existing.useCount, imported.useCount),
          acceptedCount = maxOf(existing.acceptedCount, imported.acceptedCount),
          lastUsedAt = maxOf(existing.lastUsedAt, imported.lastUsedAt),
          createdAt =
            if (existing.createdAt > 0L && imported.createdAt > 0L) {
              minOf(existing.createdAt, imported.createdAt)
            } else {
              maxOf(existing.createdAt, imported.createdAt)
            },
        )
      updateWord(merged)
    } else {
      insertWord(imported.copy(id = 0L))
    }
    deleteCandidateByKey(imported.languageId, LearningCandidateTypes.WORD, imported.normalizedWord)
  }

  @Transaction
  suspend fun mergePhraseFromBackup(imported: LearnedPhraseEntity) {
    val existing = findPhrase(imported.languageId, imported.normalizedPhrase)
    if (existing != null) {
      val merged =
        existing.copy(
          useCount = maxOf(existing.useCount, imported.useCount),
          lastUsedAt = maxOf(existing.lastUsedAt, imported.lastUsedAt),
        )
      updatePhrase(merged)
    } else {
      insertPhrase(imported.copy(id = 0L))
    }
    deleteCandidateByKey(imported.languageId, LearningCandidateTypes.PHRASE, imported.normalizedPhrase)
  }

  @Transaction
  suspend fun mergeCorrectionFromBackup(imported: PersonalCorrectionEntity) {
    val existing = findCorrection(imported.languageId, imported.originalToken, imported.correctedToken)
    if (existing != null) {
      val merged =
        existing.copy(
          correctionCount = maxOf(existing.correctionCount, imported.correctionCount),
          rejectionCount = maxOf(existing.rejectionCount, imported.rejectionCount),
          lastUpdatedAt = maxOf(existing.lastUpdatedAt, imported.lastUpdatedAt),
        )
      updateCorrection(merged)
    } else {
      insertCorrection(imported.copy(id = 0L))
    }
  }

  @Transaction
  suspend fun mergeMetadataFromBackup(imported: LearningMetadataEntity) {
    val existing = getMetadata(imported.languageId)
    if (existing != null) {
      val merged =
        existing.copy(
          learningEnabled = existing.learningEnabled || imported.learningEnabled,
          lastMaintenanceAt = maxOf(existing.lastMaintenanceAt, imported.lastMaintenanceAt),
        )
      upsertMetadata(merged)
    } else {
      upsertMetadata(imported)
    }
  }

  @Transaction
  suspend fun mergeAllFromBackup(
    words: List<LearnedWordEntity>,
    phrases: List<LearnedPhraseEntity>,
    corrections: List<PersonalCorrectionEntity>,
    metadata: List<LearningMetadataEntity>,
  ) {
    for (m in metadata) {
      mergeMetadataFromBackup(m)
    }
    for (w in words) {
      mergeWordFromBackup(w)
    }
    for (p in phrases) {
      mergePhraseFromBackup(p)
    }
    for (c in corrections) {
      mergeCorrectionFromBackup(c)
    }
  }

  @Transaction
  suspend fun replaceAllFromBackup(
    words: List<LearnedWordEntity>,
    phrases: List<LearnedPhraseEntity>,
    corrections: List<PersonalCorrectionEntity>,
    metadata: List<LearningMetadataEntity>,
  ) {
    clearAllAtomically()
    for (m in metadata) {
      upsertMetadata(m)
    }
    for (w in words) {
      insertWord(w.copy(id = 0L))
    }
    for (p in phrases) {
      insertPhrase(p.copy(id = 0L))
    }
    for (c in corrections) {
      insertCorrection(c.copy(id = 0L))
    }
  }
}

