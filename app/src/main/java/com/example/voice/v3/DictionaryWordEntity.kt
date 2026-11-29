package com.example.voice.v3

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room Entity representing a single lexical word record in Voice Model V3.
 *
 * Indexed for fast O(log N) lookup by:
 * - Language ID + Normalized Word (Unique constraint prevents duplicate entries)
 * - Language ID + Normalized Word + Verified Flag + Priority Weight
 * - Language ID + Alternative Spelling + Verified Flag
 * - Language ID + Phonetic Variant + Verified Flag
 */
@Immutable
@Entity(
  tableName = "dictionary_words",
  indices = [
    Index(
      name = "idx_words_lang_norm_unique",
      value = ["language_id", "normalized_word"],
      unique = true,
    ),
    Index(
      name = "idx_words_lang_norm_verified",
      value = ["language_id", "normalized_word", "is_verified", "priority_weight"],
    ),
    Index(
      name = "idx_words_lang_verified",
      value = ["language_id", "is_verified"],
    ),
    Index(
      name = "idx_words_lang_alt_spelling",
      value = ["language_id", "alternative_spelling", "is_verified"],
    ),
    Index(
      name = "idx_words_lang_phonetic",
      value = ["language_id", "phonetic_variant", "is_verified"],
    ),
  ],
)
data class DictionaryWordEntity(
  @PrimaryKey(autoGenerate = true)
  @ColumnInfo(name = "word_id")
  val wordId: Long = 0L,

  /**
   * Canonical dictionary profile language ID:
   * - "ctg" (Chittagonian -> Roman Chittagonian)
   * - "bn" (Standard Bengali -> Bengali Unicode)
   * - "banglish" (Banglish -> Roman Banglish)
   * - "hinglish" (Hindi / Hinglish -> Roman Hinglish)
   */
  @ColumnInfo(name = "language_id")
  val languageId: String,

  /** Canonical trimmed, normalized lookup key for exact word matching. */
  @ColumnInfo(name = "normalized_word")
  val normalizedWord: String,

  /** Native script representation (Bengali Unicode or Devanagari recognition reference). */
  @ColumnInfo(name = "native_word")
  val nativeWord: String,

  /** Target output text committed for this profile (Roman or Bengali Unicode per profile spec). */
  @ColumnInfo(name = "target_output")
  val targetOutput: String,

  /** Normalized primary alternative spelling or common orthographic variant for indexed lookup. */
  @ColumnInfo(name = "alternative_spelling")
  val alternativeSpelling: String = "",

  /** Normalized phonetic skeleton / acoustic variant key for ASR phonetic rescue lookup. */
  @ColumnInfo(name = "phonetic_variant")
  val phoneticVariant: String = "",

  /** Grammatical or functional category (e.g., "pronoun", "verb", "interrogative", "common"). */
  @ColumnInfo(name = "part_of_speech")
  val partOfSpeech: String = "common",

  /**
   * Strict separation between verified linguistic data (true / 1)
   * and unverified candidate records (false / 0).
   */
  @ColumnInfo(name = "is_verified")
  val isVerified: Boolean = true,

  /** Priority weight (1..1000) used for deterministic candidate ranking. */
  @ColumnInfo(name = "priority_weight")
  val priorityWeight: Int = 500,

  /** Dictionary batch version that installed or updated this record. */
  @ColumnInfo(name = "dictionary_version")
  val dictionaryVersion: Int = 1,
)
