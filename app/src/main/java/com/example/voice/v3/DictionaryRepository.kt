package com.example.voice.v3

import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Offline-first repository providing thread-safe, `Dispatchers.IO`-enforced access
 * to [VoiceV3DictionaryDatabase] and [DictionaryDao].
 *
 * Enforces:
 * - Zero Main-Thread database queries.
 * - Strict profile validation across the 4 supported language profiles (`ctg`, `bn`, `banglish`, `hinglish`).
 * - Consistent text normalization for words, phrases, alternative spellings, and phonetic variants.
 * - Strict separation between verified (`isVerified = true`) and unverified (`isVerified = false`) data.
 * - Atomic batch installation inside a single SQLite transaction with rollback safety.
 */
class DictionaryRepository(
  private val database: VoiceV3DictionaryDatabase,
  private val dao: DictionaryDao = database.dictionaryDao(),
  private val versionManager: DictionaryVersionManager = DictionaryVersionManager(dao),
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

  /**
   * Normalizes a single lookup word or phrase key:
   * - Strips zero-width characters (`\u200B`, `\u200C`, `\u200D`, `\uFEFF`)
   * - Collapses consecutive whitespace into a single space
   * - Trims leading/trailing whitespace and terminal punctuation marks
   * - Lowercases ASCII/Latin characters while preserving Bengali and Devanagari Unicode codepoints.
   */
  fun normalizeKey(raw: String): String {
    if (raw.isBlank()) return ""
    val stripped =
      buildString(raw.length) {
        for (ch in raw) {
          if (ch != '\u200B' && ch != '\u200C' && ch != '\u200D' && ch != '\uFEFF') {
            append(ch.lowercaseChar())
          }
        }
      }
    return stripped
      .replace(WHITESPACE_REGEX, " ")
      .trim()
      .trimEnd('.', '?', '!', '।', ',', ';', ':')
      .trim()
  }

  /**
   * Inserts a single word entry if no duplicate `(language_id, normalized_word)` exists.
   *
   * @return true if inserted, false if rejected as duplicate or invalid.
   */
  suspend fun insertWordIfAbsent(word: DictionaryWordEntity): Boolean =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(word.languageId) ?: return@withContext false
      val normalizedWord = normalizeKey(word.normalizedWord)
      val targetOutput = word.targetOutput.trim()
      if (normalizedWord.isEmpty() || targetOutput.isEmpty()) return@withContext false

      val sanitized =
        word.copy(
          languageId = spec.languageId,
          normalizedWord = normalizedWord,
          nativeWord = word.nativeWord.trim().ifEmpty { normalizedWord },
          targetOutput = targetOutput,
          alternativeSpelling = normalizeKey(word.alternativeSpelling),
          phoneticVariant = normalizeKey(word.phoneticVariant),
          priorityWeight = word.priorityWeight.coerceIn(1, 1000),
        )
      dao.insertWordIgnoreDuplicate(sanitized) != -1L
    }

  /**
   * Batch inserts words, automatically ignoring any duplicate `(language_id, normalized_word)` rows.
   *
   * @return Number of newly inserted non-duplicate words.
   */
  suspend fun insertWordsBatchIgnoreDuplicates(words: List<DictionaryWordEntity>): Int =
    withContext(ioDispatcher) {
      if (words.isEmpty()) return@withContext 0
      val seenKeys = HashSet<String>(words.size)
      val sanitizedList = ArrayList<DictionaryWordEntity>(words.size)

      for (word in words) {
        val spec = DictionaryProfileSpec.fromLanguageId(word.languageId) ?: continue
        val norm = normalizeKey(word.normalizedWord)
        val out = word.targetOutput.trim()
        if (norm.isEmpty() || out.isEmpty()) continue
        val compositeKey = "${spec.languageId}|$norm"
        if (!seenKeys.add(compositeKey)) continue

        sanitizedList.add(
          word.copy(
            languageId = spec.languageId,
            normalizedWord = norm,
            nativeWord = word.nativeWord.trim().ifEmpty { norm },
            targetOutput = out,
            alternativeSpelling = normalizeKey(word.alternativeSpelling),
            phoneticVariant = normalizeKey(word.phoneticVariant),
            priorityWeight = word.priorityWeight.coerceIn(1, 1000),
          )
        )
      }
      if (sanitizedList.isEmpty()) return@withContext 0
      val rowIds = dao.insertWordsIgnoreDuplicates(sanitizedList)
      rowIds.count { it != -1L }
    }

  /**
   * Inserts a single phrase entry if no duplicate `(language_id, normalized_phrase)` exists.
   *
   * @return true if inserted, false if rejected as duplicate or invalid.
   */
  suspend fun insertPhraseIfAbsent(phrase: DictionaryPhraseEntity): Boolean =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(phrase.languageId) ?: return@withContext false
      val normalizedPhrase = normalizeKey(phrase.normalizedPhrase)
      val targetOutput = phrase.targetOutputPhrase.trim()
      if (normalizedPhrase.isEmpty() || targetOutput.isEmpty()) return@withContext false

      val tokens = normalizedPhrase.split(' ').filter { it.isNotBlank() }
      if (tokens.isEmpty()) return@withContext false

      val sanitized =
        phrase.copy(
          languageId = spec.languageId,
          anchorWord = tokens.first(),
          tokenCount = tokens.size,
          normalizedPhrase = normalizedPhrase,
          targetOutputPhrase = targetOutput,
          alternativePhrase = normalizeKey(phrase.alternativePhrase),
          phoneticVariant = normalizeKey(phrase.phoneticVariant),
          priorityWeight = phrase.priorityWeight.coerceIn(1, 1000),
        )
      dao.insertPhraseIgnoreDuplicate(sanitized) != -1L
    }

  /**
   * Batch inserts phrases, ignoring any duplicate `(language_id, normalized_phrase)` rows.
   *
   * @return Number of newly inserted non-duplicate phrases.
   */
  suspend fun insertPhrasesBatchIgnoreDuplicates(phrases: List<DictionaryPhraseEntity>): Int =
    withContext(ioDispatcher) {
      if (phrases.isEmpty()) return@withContext 0
      val seenKeys = HashSet<String>(phrases.size)
      val sanitizedList = ArrayList<DictionaryPhraseEntity>(phrases.size)

      for (phrase in phrases) {
        val spec = DictionaryProfileSpec.fromLanguageId(phrase.languageId) ?: continue
        val norm = normalizeKey(phrase.normalizedPhrase)
        val out = phrase.targetOutputPhrase.trim()
        if (norm.isEmpty() || out.isEmpty()) continue
        val tokens = norm.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) continue
        val compositeKey = "${spec.languageId}|$norm"
        if (!seenKeys.add(compositeKey)) continue

        sanitizedList.add(
          phrase.copy(
            languageId = spec.languageId,
            anchorWord = tokens.first(),
            tokenCount = tokens.size,
            normalizedPhrase = norm,
            targetOutputPhrase = out,
            alternativePhrase = normalizeKey(phrase.alternativePhrase),
            phoneticVariant = normalizeKey(phrase.phoneticVariant),
            priorityWeight = phrase.priorityWeight.coerceIn(1, 1000),
          )
        )
      }
      if (sanitizedList.isEmpty()) return@withContext 0
      val rowIds = dao.insertPhrasesIgnoreDuplicates(sanitizedList)
      rowIds.count { it != -1L }
    }

  /**
   * Indexed single-word lookup by language ID and raw/normalized word.
   * By default, strictly returns only verified (`isVerified = true`) entries.
   */
  suspend fun lookupWord(
    languageId: String,
    word: String,
    verifiedOnly: Boolean = true,
  ): DictionaryWordEntity? =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext null
      val norm = normalizeKey(word)
      if (norm.isEmpty()) return@withContext null

      if (verifiedOnly) {
        dao.findVerifiedWord(spec.languageId, norm)
      } else {
        dao.findWordIncludingUnverified(spec.languageId, norm)
      }
    }

  /**
   * Batched indexed word lookup for a list of tokens in a single SQLite query.
   * Returns a map from `normalized_word` to the highest-priority verified [DictionaryWordEntity].
   */
  suspend fun lookupVerifiedWordsInBatch(
    languageId: String,
    words: List<String>,
  ): Map<String, DictionaryWordEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyMap()
      val normalizedTokens = words.map { normalizeKey(it) }.filter { it.isNotEmpty() }.distinct()
      if (normalizedTokens.isEmpty()) return@withContext emptyMap()

      val matches = dao.findVerifiedWordsInBatch(spec.languageId, normalizedTokens)
      val result = LinkedHashMap<String, DictionaryWordEntity>(matches.size)
      for (entity in matches) {
        // Because query orders by priority_weight DESC, keep the first (highest-priority) match.
        result.putIfAbsent(entity.normalizedWord, entity)
      }
      result
    }

  /**
   * Indexed lookup by alternative spelling (restricted to verified words).
   */
  suspend fun lookupByAlternativeSpelling(
    languageId: String,
    alternativeSpelling: String,
    limit: Int = 5,
  ): List<DictionaryWordEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val norm = normalizeKey(alternativeSpelling)
      if (norm.isEmpty()) return@withContext emptyList()
      dao.findVerifiedWordsByAlternativeSpelling(spec.languageId, norm, limit)
    }

  /**
   * Indexed lookup by phonetic variant key (restricted to verified words).
   */
  suspend fun lookupByPhoneticVariant(
    languageId: String,
    phoneticVariant: String,
    limit: Int = 5,
  ): List<DictionaryWordEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val norm = normalizeKey(phoneticVariant)
      if (norm.isEmpty()) return@withContext emptyList()
      dao.findVerifiedWordsByPhoneticVariant(spec.languageId, norm, limit)
    }

  /**
   * Indexed exact phrase lookup. Restricted to verified phrases by default.
   */
  suspend fun lookupPhrase(
    languageId: String,
    phrase: String,
    verifiedOnly: Boolean = true,
  ): DictionaryPhraseEntity? =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext null
      val norm = normalizeKey(phrase)
      if (norm.isEmpty()) return@withContext null

      if (verifiedOnly) {
        dao.findVerifiedPhrase(spec.languageId, norm)
      } else {
        dao.findPhraseIncludingUnverified(spec.languageId, norm)
      }
    }

  /**
   * Batched anchor-word phrase lookup for fast multi-word phrase matching across an utterance.
   * Uses `idx_phrases_lang_anchor` and returns candidate verified phrases ordered by
   * longest `token_count` and highest `priority_weight`.
   */
  suspend fun lookupCandidatePhrasesByAnchors(
    languageId: String,
    anchorTokens: List<String>,
  ): List<DictionaryPhraseEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val normalizedAnchors =
        anchorTokens.map { normalizeKey(it) }.filter { it.isNotEmpty() }.distinct()
      if (normalizedAnchors.isEmpty()) return@withContext emptyList()
      dao.findVerifiedPhrasesByAnchorWords(spec.languageId, normalizedAnchors)
    }

  /**
   * Indexed phrase lookup by alternative spelling (restricted to verified phrases).
   */
  suspend fun lookupPhrasesByAlternativeSpelling(
    languageId: String,
    alternativePhrase: String,
    limit: Int = 5,
  ): List<DictionaryPhraseEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val norm = normalizeKey(alternativePhrase)
      if (norm.isEmpty()) return@withContext emptyList()
      dao.findVerifiedPhrasesByAlternativeSpelling(spec.languageId, norm, limit)
    }

  /**
   * Indexed phrase lookup by phonetic variant key (restricted to verified phrases).
   */
  suspend fun lookupPhrasesByPhoneticVariant(
    languageId: String,
    phoneticVariant: String,
    limit: Int = 5,
  ): List<DictionaryPhraseEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val norm = normalizeKey(phoneticVariant)
      if (norm.isEmpty()) return@withContext emptyList()
      dao.findVerifiedPhrasesByPhoneticVariant(spec.languageId, norm, limit)
    }

  /**
   * Atomically installs or upgrades a dictionary batch for a specific [languageId] profile.
   *
   * Safety guarantees:
   * 1. Validates that [languageId] belongs to one of the 4 supported profiles.
   * 2. Validates that [dictionaryVersion] is positive and not a downgrade (unless [allowDowngrade] = true).
   * 3. Validates every word and phrase before entering the transaction; if any record is malformed
   *    (blank key or blank output, or mismatched language profile), the entire installation is
   *    rejected before modifying the database.
   * 4. Captures a pre-install rollback snapshot via [DictionaryVersionManager].
   * 5. Executes inside `database.withTransaction` so any mid-flight failure rolls back 100% of changes.
   */
  suspend fun installDictionaryBatchAtomically(
    languageId: String,
    dictionaryVersion: Int,
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
    allowDowngrade: Boolean = false,
  ): DictionaryInstallResult =
    withContext(ioDispatcher) {
      val spec =
        DictionaryProfileSpec.fromLanguageId(languageId)
          ?: return@withContext DictionaryInstallResult.Rejected(
            languageId = languageId,
            reason = "Unsupported language profile '$languageId'",
          )

      if (dictionaryVersion <= 0) {
        return@withContext DictionaryInstallResult.Rejected(
          languageId = spec.languageId,
          reason = "Dictionary version must be >= 1 (was $dictionaryVersion)",
        )
      }

      val currentVersion = versionManager.getInstalledVersion(spec.languageId)
      if (!allowDowngrade && dictionaryVersion < currentVersion) {
        return@withContext DictionaryInstallResult.Rejected(
          languageId = spec.languageId,
          reason =
            "Version downgrade rejected: installed=$currentVersion, attempted=$dictionaryVersion",
        )
      }

      // Pre-validate and deduplicate all words
      val deduplicatedWords = LinkedHashMap<String, DictionaryWordEntity>(words.size)
      for ((index, word) in words.withIndex()) {
        if (!word.languageId.equals(spec.languageId, ignoreCase = true)) {
          return@withContext DictionaryInstallResult.Rejected(
            languageId = spec.languageId,
            reason =
              "Word at index $index has mismatched languageId '${word.languageId}' for profile '${spec.languageId}'",
          )
        }
        val norm = normalizeKey(word.normalizedWord)
        val out = word.targetOutput.trim()
        if (norm.isEmpty() || out.isEmpty()) {
          return@withContext DictionaryInstallResult.Rejected(
            languageId = spec.languageId,
            reason = "Word at index $index has blank normalizedWord or targetOutput",
          )
        }
        deduplicatedWords.putIfAbsent(
          norm,
          word.copy(
            wordId = 0L,
            languageId = spec.languageId,
            normalizedWord = norm,
            nativeWord = word.nativeWord.trim().ifEmpty { norm },
            targetOutput = out,
            alternativeSpelling = normalizeKey(word.alternativeSpelling),
            phoneticVariant = normalizeKey(word.phoneticVariant),
            priorityWeight = word.priorityWeight.coerceIn(1, 1000),
            dictionaryVersion = dictionaryVersion,
          ),
        )
      }

      if (deduplicatedWords.size > spec.targetWordCapacity) {
        return@withContext DictionaryInstallResult.Rejected(
          languageId = spec.languageId,
          reason =
            "Word batch size (${deduplicatedWords.size}) exceeds profile target capacity (${spec.targetWordCapacity})",
        )
      }

      // Pre-validate and deduplicate all phrases
      val deduplicatedPhrases = LinkedHashMap<String, DictionaryPhraseEntity>(phrases.size)
      for ((index, phrase) in phrases.withIndex()) {
        if (!phrase.languageId.equals(spec.languageId, ignoreCase = true)) {
          return@withContext DictionaryInstallResult.Rejected(
            languageId = spec.languageId,
            reason =
              "Phrase at index $index has mismatched languageId '${phrase.languageId}' for profile '${spec.languageId}'",
          )
        }
        val norm = normalizeKey(phrase.normalizedPhrase)
        val out = phrase.targetOutputPhrase.trim()
        val tokens = norm.split(' ').filter { it.isNotBlank() }
        if (norm.isEmpty() || out.isEmpty() || tokens.isEmpty()) {
          return@withContext DictionaryInstallResult.Rejected(
            languageId = spec.languageId,
            reason = "Phrase at index $index has blank normalizedPhrase or targetOutputPhrase",
          )
        }
        deduplicatedPhrases.putIfAbsent(
          norm,
          phrase.copy(
            phraseId = 0L,
            languageId = spec.languageId,
            anchorWord = tokens.first(),
            tokenCount = tokens.size,
            normalizedPhrase = norm,
            targetOutputPhrase = out,
            alternativePhrase = normalizeKey(phrase.alternativePhrase),
            phoneticVariant = normalizeKey(phrase.phoneticVariant),
            priorityWeight = phrase.priorityWeight.coerceIn(1, 1000),
            dictionaryVersion = dictionaryVersion,
          ),
        )
      }

      if (deduplicatedPhrases.size > spec.targetPhraseCapacity) {
        return@withContext DictionaryInstallResult.Rejected(
          languageId = spec.languageId,
          reason =
            "Phrase batch size (${deduplicatedPhrases.size}) exceeds profile target capacity (${spec.targetPhraseCapacity})",
        )
      }

      val cleanWords = deduplicatedWords.values.toList()
      val cleanPhrases = deduplicatedPhrases.values.toList()

      val verifiedWordsCount = cleanWords.count { it.isVerified }
      val unverifiedWordsCount = cleanWords.size - verifiedWordsCount
      val verifiedPhrasesCount = cleanPhrases.count { it.isVerified }
      val unverifiedPhrasesCount = cleanPhrases.size - verifiedPhrasesCount

      val checksum =
        versionManager.computeBatchChecksum(
          languageId = spec.languageId,
          dictionaryVersion = dictionaryVersion,
          words = cleanWords,
          phrases = cleanPhrases,
        )

      val metadata =
        DictionaryVersionEntity(
          languageId = spec.languageId,
          dictionaryVersion = dictionaryVersion,
          schemaVersion = VoiceV3DictionaryDatabase.CURRENT_SCHEMA_VERSION,
          verifiedWordCount = verifiedWordsCount,
          unverifiedWordCount = unverifiedWordsCount,
          verifiedPhraseCount = verifiedPhrasesCount,
          unverifiedPhraseCount = unverifiedPhrasesCount,
          targetWordCapacity = spec.targetWordCapacity,
          targetPhraseCapacity = spec.targetPhraseCapacity,
          outputFormat = spec.outputFormat,
          contentChecksum = checksum,
          installedAtEpochMs = System.currentTimeMillis(),
        )

      // Capture snapshot for instant rollback before entering transaction
      versionManager.captureSnapshotForRollback(spec.languageId)

      return@withContext try {
        database.withTransaction {
          dao.replaceLanguageDictionaryAtomically(
            languageId = spec.languageId,
            words = cleanWords,
            phrases = cleanPhrases,
            versionMetadata = metadata,
          )
        }
        DictionaryInstallResult.Success(
          languageId = spec.languageId,
          installedVersion = dictionaryVersion,
          insertedVerifiedWords = verifiedWordsCount,
          insertedUnverifiedWords = unverifiedWordsCount,
          insertedVerifiedPhrases = verifiedPhrasesCount,
          insertedUnverifiedPhrases = unverifiedPhrasesCount,
          checksum = checksum,
        )
      } catch (t: Throwable) {
        DictionaryInstallResult.Rejected(
          languageId = spec.languageId,
          reason = "Atomic transaction failed and rolled back: ${t.message ?: t::class.simpleName}",
        )
      }
    }

  suspend fun countWords(languageId: String, verifiedOnly: Boolean = false): Int =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext 0
      if (verifiedOnly) {
        dao.countWordsByVerification(spec.languageId, isVerified = true)
      } else {
        dao.countWordsForLanguage(spec.languageId)
      }
    }

  suspend fun countPhrases(languageId: String, verifiedOnly: Boolean = false): Int =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext 0
      if (verifiedOnly) {
        dao.countPhrasesByVerification(spec.languageId, isVerified = true)
      } else {
        dao.countPhrasesForLanguage(spec.languageId)
      }
    }

  companion object {
    private val WHITESPACE_REGEX = Regex("\\s+")
  }
}
