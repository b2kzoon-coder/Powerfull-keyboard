package com.example.voice.v3

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room Entity representing a multi-word conversational phrase in Voice Model V3.
 *
 * Indexed for fast O(log N) lookup by:
 * - Language ID + Normalized Phrase (Unique constraint prevents duplicate phrase entries)
 * - Language ID + First Anchor Word + Token Count + Verified Flag + Priority Weight
 * - Language ID + Alternative Phrase Spelling + Verified Flag
 * - Language ID + Phonetic Phrase Variant + Verified Flag
 */
@Immutable
@Entity(
  tableName = "dictionary_phrases",
  indices = [
    Index(
      name = "idx_phrases_lang_norm_unique",
      value = ["language_id", "normalized_phrase"],
      unique = true,
    ),
    Index(
      name = "idx_phrases_lang_anchor",
      value = ["language_id", "anchor_word", "token_count", "is_verified", "priority_weight"],
    ),
    Index(
      name = "idx_phrases_lang_verified",
      value = ["language_id", "is_verified"],
    ),
    Index(
      name = "idx_phrases_lang_alt",
      value = ["language_id", "alternative_phrase", "is_verified"],
    ),
    Index(
      name = "idx_phrases_lang_phonetic",
      value = ["language_id", "phonetic_variant", "is_verified"],
    ),
  ],
)
data class DictionaryPhraseEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "phrase_id")
  val phraseId: Long = 0L,

  /**
   * Canonical dictionary profile language ID:
   * - "ctg" (Chittagonian -> Roman Chittagonian)
   * - "bn" (Standard Bengali -> Bengali Unicode)
   * - "banglish" (Banglish -> Roman Banglish)
   * - "hinglish" (Hindi / Hinglish -> Roman Hinglish)
   */
  @ColumnInfo(name = "language_id")
  val languageId: String,

  /** First normalized token of the phrase, enabling fast O(log N) anchor-token filtering. */
  @ColumnInfo(name = "anchor_word")
  val anchorWord: String,

  /** Total number of whitespace-delimited tokens in normalizedPhrase (typically 2..8). */
  @ColumnInfo(name = "token_count")
  val tokenCount: Int,

  /** Full normalized source phrase for exact phrase matching. */
  @ColumnInfo(name = "normalized_phrase")
  val normalizedPhrase: String,

  /** Target output phrase formatted according to the language profile specification. */
  @ColumnInfo(name = "target_output_phrase")
  val targetOutputPhrase: String,

  /** Normalized alternative phrase spelling or common ASR multi-word variant. */
  @ColumnInfo(name = "alternative_phrase")
  val alternativePhrase: String = "",

  /** Phonetic phrase skeleton for fuzzy phonetic phrase matching. */
  @ColumnInfo(name = "phonetic_variant")
  val phoneticVariant: String = "",

  /** Whether this phrase is inherently interrogative (useful for terminal '?' formatting). */
  @ColumnInfo(name = "is_interrogative")
  val isInterrogative: Boolean = false,

  /**
   * Strict separation between verified linguistic phrase data (true / 1)
   * and unverified candidate phrases (false / 0).
   */
  @ColumnInfo(name = "is_verified")
  val isVerified: Boolean = true,

  /** Priority weight (1..1000) for ranking competing phrase matches. */
  @ColumnInfo(name = "priority_weight")
  val priorityWeight: Int = 500,

  /** Dictionary batch version that installed or updated this phrase record. */
  @ColumnInfo(name = "dictionary_version")
  val dictionaryVersion: Int = 1,
)
