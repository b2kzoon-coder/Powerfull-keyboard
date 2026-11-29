package com.example.voice.v3

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for Voice Model V3 offline dictionary operations.
 *
 * All lookup queries are backed by composite B-tree indexes and support strict
 * separation between verified (`is_verified = 1`) and unverified (`is_verified = 0`) entries.
 */
@Dao
interface DictionaryDao {

  // ===========================================================================
  // 1. WORD INSERTION & DUPLICATE PREVENTION
  // ===========================================================================

  /**
   * Inserts a single word, ignoring duplicates that match the unique
   * `(language_id, normalized_word)` index.
   *
   * @return The new rowId, or -1L if a duplicate already existed.
   */
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertWordIgnoreDuplicate(word: DictionaryWordEntity): Long

  /**
   * Batch inserts words, ignoring duplicates on `(language_id, normalized_word)`.
   *
   * @return List of rowIds (-1L for any ignored duplicate).
   */
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertWordsIgnoreDuplicates(words: List<DictionaryWordEntity>): List<Long>

  /**
   * Batch upserts words (replacing existing entries with the same `(language_id, normalized_word)`).
   * Used during explicit dictionary version upgrades inside an atomic transaction.
   */
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertWords(words: List<DictionaryWordEntity>): List<Long>

  // ===========================================================================
  // 2. INDEXED WORD LOOKUPS (VERIFIED vs. ALL)
  // ===========================================================================

  /**
   * Fast indexed lookup by `(language_id, normalized_word)` restricted to verified records only.
   * Uses `idx_words_lang_norm_verified`.
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND normalized_word = :normalizedWord
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT 1
    """
  )
  suspend fun findVerifiedWord(
    languageId: String,
    normalizedWord: String,
  ): DictionaryWordEntity?

  /**
   * Fast indexed lookup by `(language_id, normalized_word)` including unverified records
   * (with verified records prioritized first).
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND normalized_word = :normalizedWord
    ORDER BY is_verified DESC, priority_weight DESC
    LIMIT 1
    """
  )
  suspend fun findWordIncludingUnverified(
    languageId: String,
    normalizedWord: String,
  ): DictionaryWordEntity?

  /**
   * Batched indexed lookup for multiple normalized tokens in a single query.
   * Uses `idx_words_lang_norm_verified` and avoids N individual SQLite round-trips.
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND normalized_word IN (:normalizedWords)
      AND is_verified = 1
    ORDER BY priority_weight DESC
    """
  )
  suspend fun findVerifiedWordsInBatch(
    languageId: String,
    normalizedWords: List<String>,
  ): List<DictionaryWordEntity>

  /**
   * Indexed lookup by `(language_id, alternative_spelling)` for verified records.
   * Uses `idx_words_lang_alt_spelling`.
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND alternative_spelling = :alternativeSpelling
      AND alternative_spelling != ''
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT :limit
    """
  )
  suspend fun findVerifiedWordsByAlternativeSpelling(
    languageId: String,
    alternativeSpelling: String,
    limit: Int = 5,
  ): List<DictionaryWordEntity>

  /**
   * Indexed lookup by `(language_id, phonetic_variant)` for verified records.
   * Uses `idx_words_lang_phonetic`.
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND phonetic_variant = :phoneticVariant
      AND phonetic_variant != ''
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT :limit
    """
  )
  suspend fun findVerifiedWordsByPhoneticVariant(
    languageId: String,
    phoneticVariant: String,
    limit: Int = 5,
  ): List<DictionaryWordEntity>

  /**
   * Returns all words for a specific language profile filtered by verification status.
   * Uses `idx_words_lang_verified`.
   */
  @Query(
    """
    SELECT * FROM dictionary_words
    WHERE language_id = :languageId
      AND is_verified = :isVerified
    ORDER BY priority_weight DESC, normalized_word ASC
    LIMIT :limit
    """
  )
  suspend fun getWordsByLanguageAndVerification(
    languageId: String,
    isVerified: Boolean,
    limit: Int = 100,
  ): List<DictionaryWordEntity>

  // ===========================================================================
  // 3. PHRASE INSERTION & DUPLICATE PREVENTION
  // ===========================================================================

  /**
   * Inserts a single phrase, ignoring duplicates that match the unique
   * `(language_id, normalized_phrase)` index.
   *
   * @return The new rowId, or -1L if a duplicate already existed.
   */
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertPhraseIgnoreDuplicate(phrase: DictionaryPhraseEntity): Long

  /**
   * Batch inserts phrases, ignoring duplicates on `(language_id, normalized_phrase)`.
   */
  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertPhrasesIgnoreDuplicates(phrases: List<DictionaryPhraseEntity>): List<Long>

  /**
   * Batch upserts phrases (replacing existing entries with the same `(language_id, normalized_phrase)`).
   */
  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertPhrases(phrases: List<DictionaryPhraseEntity>): List<Long>

  // ===========================================================================
  // 4. INDEXED PHRASE LOOKUPS (VERIFIED vs. ALL)
  // ===========================================================================

  /**
   * Fast indexed lookup for an exact normalized phrase restricted to verified records.
   * Uses `idx_phrases_lang_norm_unique`.
   */
  @Query(
    """
    SELECT * FROM dictionary_phrases
    WHERE language_id = :languageId
      AND normalized_phrase = :normalizedPhrase
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT 1
    """
  )
  suspend fun findVerifiedPhrase(
    languageId: String,
    normalizedPhrase: String,
  ): DictionaryPhraseEntity?

  /**
   * Fast indexed lookup for an exact normalized phrase including unverified candidates.
   */
  @Query(
    """
    SELECT * FROM dictionary_phrases
    WHERE language_id = :languageId
      AND normalized_phrase = :normalizedPhrase
    ORDER BY is_verified DESC, priority_weight DESC
    LIMIT 1
    """
  )
  suspend fun findPhraseIncludingUnverified(
    languageId: String,
    normalizedPhrase: String,
  ): DictionaryPhraseEntity?

  /**
   * Batched anchor-word phrase lookup for n-gram phrase matching across an utterance.
   * Uses `idx_phrases_lang_anchor` and orders longest phrases (`token_count DESC`) first.
   */
  @Query(
    """
    SELECT * FROM dictionary_phrases
    WHERE language_id = :languageId
      AND anchor_word IN (:anchorWords)
      AND is_verified = 1
    ORDER BY token_count DESC, priority_weight DESC
    """
  )
  suspend fun findVerifiedPhrasesByAnchorWords(
    languageId: String,
    anchorWords: List<String>,
  ): List<DictionaryPhraseEntity>

  /**
   * Indexed lookup by `(language_id, alternative_phrase)` for verified phrases.
   * Uses `idx_phrases_lang_alt`.
   */
  @Query(
    """
    SELECT * FROM dictionary_phrases
    WHERE language_id = :languageId
      AND alternative_phrase = :alternativePhrase
      AND alternative_phrase != ''
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT :limit
    """
  )
  suspend fun findVerifiedPhrasesByAlternativeSpelling(
    languageId: String,
    alternativePhrase: String,
    limit: Int = 5,
  ): List<DictionaryPhraseEntity>

  /**
   * Indexed lookup by `(language_id, phonetic_variant)` for verified phrases.
   * Uses `idx_phrases_lang_phonetic`.
   */
  @Query(
    """
    SELECT * FROM dictionary_phrases
    WHERE language_id = :languageId
      AND phonetic_variant = :phoneticVariant
      AND phonetic_variant != ''
      AND is_verified = 1
    ORDER BY priority_weight DESC
    LIMIT :limit
    """
  )
  suspend fun findVerifiedPhrasesByPhoneticVariant(
    languageId: String,
    phoneticVariant: String,
    limit: Int = 5,
  ): List<DictionaryPhraseEntity>

  // ===========================================================================
  // 5. COUNTS, VERSIONING & ATOMIC PROFILE MANAGEMENT
  // ===========================================================================

  @Query("SELECT COUNT(*) FROM dictionary_words WHERE language_id = :languageId")
  suspend fun countWordsForLanguage(languageId: String): Int

  @Query(
    "SELECT COUNT(*) FROM dictionary_words WHERE language_id = :languageId AND is_verified = :isVerified"
  )
  suspend fun countWordsByVerification(languageId: String, isVerified: Boolean): Int

  @Query("SELECT COUNT(*) FROM dictionary_phrases WHERE language_id = :languageId")
  suspend fun countPhrasesForLanguage(languageId: String): Int

  @Query(
    "SELECT COUNT(*) FROM dictionary_phrases WHERE language_id = :languageId AND is_verified = :isVerified"
  )
  suspend fun countPhrasesByVerification(languageId: String, isVerified: Boolean): Int

  @Query("SELECT COUNT(*) FROM dictionary_words")
  suspend fun countAllWords(): Int

  @Query("SELECT COUNT(*) FROM dictionary_phrases")
  suspend fun countAllPhrases(): Int

  @Query("SELECT * FROM dictionary_words WHERE language_id = :languageId")
  suspend fun getAllWordsForLanguage(languageId: String): List<DictionaryWordEntity>

  @Query("SELECT * FROM dictionary_phrases WHERE language_id = :languageId")
  suspend fun getAllPhrasesForLanguage(languageId: String): List<DictionaryPhraseEntity>

  @Query("DELETE FROM dictionary_words WHERE language_id = :languageId")
  suspend fun deleteWordsForLanguage(languageId: String): Int

  @Query("DELETE FROM dictionary_phrases WHERE language_id = :languageId")
  suspend fun deletePhrasesForLanguage(languageId: String): Int

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun upsertVersionMetadata(metadata: DictionaryVersionEntity)

  @Query("SELECT * FROM dictionary_version_metadata WHERE language_id = :languageId LIMIT 1")
  suspend fun getVersionMetadata(languageId: String): DictionaryVersionEntity?

  @Query("SELECT * FROM dictionary_version_metadata ORDER BY language_id ASC")
  suspend fun getAllVersionMetadata(): List<DictionaryVersionEntity>

  @Query("SELECT * FROM dictionary_version_metadata ORDER BY language_id ASC")
  fun observeAllVersionMetadata(): Flow<List<DictionaryVersionEntity>>

  @Query("DELETE FROM dictionary_version_metadata WHERE language_id = :languageId")
  suspend fun deleteVersionMetadata(languageId: String): Int

  /**
   * Atomically replaces all words, phrases, and version metadata for a single language profile
   * inside a single SQLite transaction. If any step throws an exception, Room rolls back
   * the entire transaction automatically, leaving the previous data intact.
   */
  @Transaction
  suspend fun replaceLanguageDictionaryAtomically(
    languageId: String,
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
    versionMetadata: DictionaryVersionEntity,
  ) {
    deleteWordsForLanguage(languageId)
    deletePhrasesForLanguage(languageId)
    if (words.isNotEmpty()) {
      insertWordsIgnoreDuplicates(words)
    }
    if (phrases.isNotEmpty()) {
      insertPhrasesIgnoreDuplicates(phrases)
    }
    upsertVersionMetadata(versionMetadata)
  }
}
