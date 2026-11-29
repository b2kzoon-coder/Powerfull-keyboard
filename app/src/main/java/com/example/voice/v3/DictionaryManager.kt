package com.example.voice.v3

import android.content.Context
import android.util.LruCache
import com.example.voice.v3.dataset.VoiceV3DatasetCatalog
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * High-level modular coordinator for Voice Model V3 dictionary lookups, bounded LRU caching,
 * fast thread-safe hot-index evaluation, version management, and atomic installation.
 *
 * Performance & Memory Design:
 * - Never executes Room SQLite queries synchronously on the Main Thread.
 * - Uses thread-safe bounded [LruCache] instances ([maxWordCacheEntries] = 1,024 words,
 *   [maxPhraseCacheEntries] = 512 phrases by default) for sub-millisecond repeated lookups.
 * - Maintains a compact, thread-safe in-memory verified hot index per profile (`ctg`, `bn`,
 *   `banglish`, `hinglish`) populated from verified dataset records (`isVerified = true`) so
 *   synchronous voice post-processing and N-best hypothesis scoring run in `< 0.5ms` with zero
 *   Main-Thread disk I/O.
 * - Caches ONLY verified (`isVerified = true`) records so unverified candidates never pollute
 *   the runtime hot cache or hot index.
 * - All SQLite queries and atomic batch installations run strictly on [ioDispatcher] ([Dispatchers.IO]).
 */
class DictionaryManager(
  val repository: DictionaryRepository,
  val versionManager: DictionaryVersionManager,
  val maxWordCacheEntries: Int = DEFAULT_MAX_WORD_CACHE_ENTRIES,
  val maxPhraseCacheEntries: Int = DEFAULT_MAX_PHRASE_CACHE_ENTRIES,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val cacheLock = Any()
  private val backgroundScope = CoroutineScope(SupervisorJob() + ioDispatcher)

  private val wordLruCache =
    object : LruCache<String, DictionaryWordEntity>(maxWordCacheEntries.coerceAtLeast(16)) {}

  private val phraseLruCache =
    object : LruCache<String, DictionaryPhraseEntity>(maxPhraseCacheEntries.coerceAtLeast(16)) {}

  /**
   * Compact in-memory verified hot index for a single [DictionaryProfileSpec] so synchronous
   * voice formatting and N-best hypothesis evaluation never block the Main Thread on SQLite I/O.
   */
  internal class ProfileVerifiedHotIndex(
    val exactWords: Map<String, DictionaryWordEntity>,
    val altWords: Map<String, DictionaryWordEntity>,
    val phoneticWords: Map<String, List<DictionaryWordEntity>>,
    val exactPhrases: Map<String, DictionaryPhraseEntity>,
    val altPhrases: Map<String, DictionaryPhraseEntity>,
    val phrasesByAnchor: Map<String, List<DictionaryPhraseEntity>>,
  )

  private val hotIndexLock = Any()
  private val profileHotIndices = HashMap<String, ProfileVerifiedHotIndex>(4)
  @Volatile private var datasetsInstallTriggered: Boolean = false

  /**
   * Normalizes a lookup key consistently with [DictionaryRepository.normalizeKey] without
   * touching SQLite.
   */
  fun normalizeKeyFast(raw: String): String {
    if (raw.isBlank()) return ""
    val nfc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
    return nfc
      .replace(RE_WHITESPACE, " ")
      .trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'')
      .trim()
      .lowercase(Locale.ROOT)
  }

  /**
   * Triggers non-blocking background installation of all 4 Voice Model V3 verified profile datasets
   * into Room SQLite on [Dispatchers.IO] if not already triggered.
   * Safe to call from the Main Thread during voice typing startup.
   */
  fun ensureDatasetsInstalledAsync() {
    if (datasetsInstallTriggered) return
    datasetsInstallTriggered = true
    backgroundScope.launch {
      runCatching {
        VoiceV3DatasetCatalog.installAllProfilesAtomically(
          dictionaryManager = this@DictionaryManager,
          includeUnverifiedCandidates = false,
          ioDispatcher = ioDispatcher,
        )
      }
    }
  }

  /**
   * Synchronously looks up a verified word (`isVerified = true`) for [languageId] using the
   * thread-safe bounded [wordLruCache] and the verified in-memory hot index.
   *
   * Never performs synchronous SQLite queries on the Main Thread.
   * Supports exact normalized match, `alternativeSpelling` match, and optional [allowPhoneticFallback].
   */
  fun findVerifiedWordFast(
    languageId: String,
    rawWord: String,
    allowAlternativeSpelling: Boolean = true,
    allowPhoneticFallback: Boolean = false,
  ): DictionaryWordEntity? {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return null
    val normalized = normalizeKeyFast(rawWord)
    if (normalized.isEmpty()) return null

    val cacheKey = "${spec.languageId}|$normalized"
    synchronized(cacheLock) {
      wordLruCache.get(cacheKey)?.let { cached ->
        if (cached.isVerified) return cached
      }
    }

    val index = getOrBuildVerifiedHotIndex(spec.languageId) ?: return null
    val exact = index.exactWords[normalized]
    if (exact != null && exact.isVerified) {
      synchronized(cacheLock) {
        wordLruCache.put(cacheKey, exact)
      }
      return exact
    }

    if (allowAlternativeSpelling) {
      val alt = index.altWords[normalized]
      if (alt != null && alt.isVerified) {
        synchronized(cacheLock) {
          wordLruCache.put(cacheKey, alt)
        }
        return alt
      }
    }

    if (allowPhoneticFallback) {
      val phoneticCandidates = index.phoneticWords[normalized]
      val bestPhonetic = phoneticCandidates?.firstOrNull { it.isVerified }
      if (bestPhonetic != null) {
        return bestPhonetic
      }
    }

    return null
  }

  /**
   * Synchronously looks up a verified phrase (`isVerified = true`) for [languageId] using the
   * thread-safe bounded [phraseLruCache] and the verified in-memory hot index.
   *
   * Never performs synchronous SQLite queries on the Main Thread.
   */
  fun findVerifiedPhraseFast(
    languageId: String,
    rawPhrase: String,
    allowAlternativePhrase: Boolean = true,
  ): DictionaryPhraseEntity? {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return null
    val normalized = normalizeKeyFast(rawPhrase)
    if (normalized.isEmpty()) return null

    val cacheKey = "${spec.languageId}|$normalized"
    synchronized(cacheLock) {
      phraseLruCache.get(cacheKey)?.let { cached ->
        if (cached.isVerified) return cached
      }
    }

    val index = getOrBuildVerifiedHotIndex(spec.languageId) ?: return null
    val exact = index.exactPhrases[normalized]
    if (exact != null && exact.isVerified) {
      synchronized(cacheLock) {
        phraseLruCache.put(cacheKey, exact)
      }
      return exact
    }

    if (allowAlternativePhrase) {
      val alt = index.altPhrases[normalized]
      if (alt != null && alt.isVerified) {
        synchronized(cacheLock) {
          phraseLruCache.put(cacheKey, alt)
        }
        return alt
      }
    }

    return null
  }

  /**
   * Synchronously finds all longest-matching verified phrases inside [sentence] for [languageId]
   * using the verified hot index and bounded [phraseLruCache], without touching SQLite on the Main Thread.
   */
  fun findMatchingPhrasesInSentenceFast(
    languageId: String,
    sentence: String,
    allowAlternativePhrase: Boolean = true,
  ): List<DictionaryPhraseEntity> {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return emptyList()
    val normalizedSentence = normalizeKeyFast(sentence)
    if (normalizedSentence.isEmpty()) return emptyList()

    val tokens = normalizedSentence.split(' ').filter { it.isNotBlank() }
    if (tokens.size < 2) return emptyList()

    val index = getOrBuildVerifiedHotIndex(spec.languageId) ?: return emptyList()
    val matchedPhrases = ArrayList<DictionaryPhraseEntity>()

    var i = 0
    while (i < tokens.size) {
      val anchor = tokens[i]
      val candidates = index.phrasesByAnchor[anchor]
      var matched: DictionaryPhraseEntity? = null
      var matchedTokenSpan = 0

      if (!candidates.isNullOrEmpty()) {
        for (candidate in candidates) {
          if (!candidate.isVerified) continue
          val spanLen = candidate.tokenCount
          if (i + spanLen <= tokens.size) {
            val span = tokens.subList(i, i + spanLen).joinToString(" ")
            if (span == candidate.normalizedPhrase) {
              matched = candidate
              matchedTokenSpan = spanLen
              break
            }
          }
        }
      }

      // Check multi-word alternativePhrase matches (2..6 tokens) if no primary anchor match
      if (matched == null && allowAlternativePhrase) {
        val maxWindow = minOf(6, tokens.size - i)
        for (len in maxWindow downTo 2) {
          val span = tokens.subList(i, i + len).joinToString(" ")
          val altMatch = index.altPhrases[span]
          if (altMatch != null && altMatch.isVerified) {
            matched = altMatch
            matchedTokenSpan = len
            break
          }
        }
      }

      if (matched != null && matchedTokenSpan >= 2) {
        matchedPhrases.add(matched)
        synchronized(cacheLock) {
          phraseLruCache.put("${spec.languageId}|${matched.normalizedPhrase}", matched)
        }
        i += matchedTokenSpan
      } else {
        i++
      }
    }

    return matchedPhrases
  }

  private fun getOrBuildVerifiedHotIndex(languageId: String): ProfileVerifiedHotIndex? {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return null
    synchronized(hotIndexLock) {
      profileHotIndices[spec.languageId]?.let { return it }
      val provider = VoiceV3DatasetCatalog.getProvider(spec.languageId) ?: return null
      val built =
        buildVerifiedHotIndex(
          words = provider.getVerifiedWords(),
          phrases = provider.getVerifiedPhrases(),
        )
      profileHotIndices[spec.languageId] = built
      return built
    }
  }

  private fun updateVerifiedHotIndex(
    languageId: String,
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
  ) {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return
    val verifiedWords = words.filter { it.isVerified && it.languageId == spec.languageId }
    val verifiedPhrases = phrases.filter { it.isVerified && it.languageId == spec.languageId }
    val built = buildVerifiedHotIndex(verifiedWords, verifiedPhrases)
    synchronized(hotIndexLock) {
      profileHotIndices[spec.languageId] = built
    }
  }

  private fun buildVerifiedHotIndex(
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
  ): ProfileVerifiedHotIndex {
    val sortedWords = words.filter { it.isVerified }.sortedByDescending { it.priorityWeight }
    val exactWords = LinkedHashMap<String, DictionaryWordEntity>(sortedWords.size)
    val altWords = LinkedHashMap<String, DictionaryWordEntity>(sortedWords.size)
    val phoneticMap = LinkedHashMap<String, MutableList<DictionaryWordEntity>>()

    for (w in sortedWords) {
      val norm = normalizeKeyFast(w.normalizedWord)
      if (norm.isNotEmpty() && !exactWords.containsKey(norm)) {
        exactWords[norm] = w
      }
      val alt = normalizeKeyFast(w.alternativeSpelling)
      if (alt.isNotEmpty() && alt != norm && !exactWords.containsKey(alt) && !altWords.containsKey(alt)) {
        altWords[alt] = w
      }
      val phon = normalizeKeyFast(w.phoneticVariant)
      if (phon.isNotEmpty()) {
        phoneticMap.getOrPut(phon) { ArrayList(2) }.add(w)
      }
    }

    val sortedPhrases =
      phrases
        .filter { it.isVerified && it.tokenCount >= 2 }
        .sortedWith(
          compareByDescending<DictionaryPhraseEntity> { it.tokenCount }
            .thenByDescending { it.priorityWeight },
        )
    val exactPhrases = LinkedHashMap<String, DictionaryPhraseEntity>(sortedPhrases.size)
    val altPhrases = LinkedHashMap<String, DictionaryPhraseEntity>(sortedPhrases.size)
    val anchorMap = LinkedHashMap<String, MutableList<DictionaryPhraseEntity>>()

    for (p in sortedPhrases) {
      val norm = normalizeKeyFast(p.normalizedPhrase)
      if (norm.isNotEmpty() && !exactPhrases.containsKey(norm)) {
        exactPhrases[norm] = p
      }
      val anchor = normalizeKeyFast(p.anchorWord)
      if (anchor.isNotEmpty()) {
        anchorMap.getOrPut(anchor) { ArrayList(4) }.add(p)
      }
      val alt = normalizeKeyFast(p.alternativePhrase)
      if (alt.isNotEmpty() && alt != norm && !exactPhrases.containsKey(alt) && !altPhrases.containsKey(alt)) {
        altPhrases[alt] = p
      }
    }

    return ProfileVerifiedHotIndex(
      exactWords = exactWords,
      altWords = altWords,
      phoneticWords = phoneticMap,
      exactPhrases = exactPhrases,
      altPhrases = altPhrases,
      phrasesByAnchor = anchorMap,
    )
  }

  /**
   * Looks up a single word for [languageId].
   *
   * 1. When [verifiedOnly] is true (default), checks the thread-safe bounded [wordLruCache] first.
   * 2. On a cache miss, queries [DictionaryRepository] on [Dispatchers.IO].
   * 3. If a verified match is found, stores it in [wordLruCache].
   */
  suspend fun findWord(
    languageId: String,
    rawWord: String,
    verifiedOnly: Boolean = true,
  ): DictionaryWordEntity? =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext null
      val normalized = repository.normalizeKey(rawWord)
      if (normalized.isEmpty()) return@withContext null

      val cacheKey = "${spec.languageId}|$normalized"
      if (verifiedOnly) {
        synchronized(cacheLock) {
          wordLruCache.get(cacheKey)?.let {
            return@withContext it
          }
        }
      }

      val dbResult = repository.lookupWord(spec.languageId, normalized, verifiedOnly = verifiedOnly)
      if (dbResult != null && dbResult.isVerified) {
        synchronized(cacheLock) {
          wordLruCache.put(cacheKey, dbResult)
        }
      }
      dbResult
    }

  /**
   * Looks up multiple words for [languageId] in a single batch operation, combining
   * fast [wordLruCache] hits with a single batched Room SQLite query for any cache misses.
   */
  suspend fun findVerifiedWordsBatch(
    languageId: String,
    rawWords: List<String>,
  ): Map<String, DictionaryWordEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyMap()
      if (rawWords.isEmpty()) return@withContext emptyMap()

      val normalizedTokens =
        rawWords.map { repository.normalizeKey(it) }.filter { it.isNotEmpty() }.distinct()
      if (normalizedTokens.isEmpty()) return@withContext emptyMap()

      val result = LinkedHashMap<String, DictionaryWordEntity>(normalizedTokens.size)
      val missingTokens = ArrayList<String>()

      synchronized(cacheLock) {
        for (token in normalizedTokens) {
          val cached = wordLruCache.get("${spec.languageId}|$token")
          if (cached != null) {
            result[token] = cached
          } else {
            missingTokens.add(token)
          }
        }
      }

      if (missingTokens.isNotEmpty()) {
        val dbMatches = repository.lookupVerifiedWordsInBatch(spec.languageId, missingTokens)
        synchronized(cacheLock) {
          for ((normKey, entity) in dbMatches) {
            if (entity.isVerified) {
              wordLruCache.put("${spec.languageId}|$normKey", entity)
            }
            result[normKey] = entity
          }
        }
      }

      result
    }

  /**
   * Looks up an exact multi-word phrase for [languageId], checking [phraseLruCache] first
   * when [verifiedOnly] is true.
   */
  suspend fun findPhrase(
    languageId: String,
    rawPhrase: String,
    verifiedOnly: Boolean = true,
  ): DictionaryPhraseEntity? =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext null
      val normalized = repository.normalizeKey(rawPhrase)
      if (normalized.isEmpty()) return@withContext null

      val cacheKey = "${spec.languageId}|$normalized"
      if (verifiedOnly) {
        synchronized(cacheLock) {
          phraseLruCache.get(cacheKey)?.let {
            return@withContext it
          }
        }
      }

      val dbResult =
        repository.lookupPhrase(spec.languageId, normalized, verifiedOnly = verifiedOnly)
      if (dbResult != null && dbResult.isVerified) {
        synchronized(cacheLock) {
          phraseLruCache.put(cacheKey, dbResult)
        }
      }
      dbResult
    }

  /**
   * Matches longest verified phrases inside a tokenized sentence using a single batched
   * anchor-word query (`idx_phrases_lang_anchor`).
   *
   * Never loads all phrases into memory; only candidate phrases whose `anchor_word` appears
   * in the input sentence are queried from SQLite.
   */
  suspend fun findMatchingPhrasesInSentence(
    languageId: String,
    sentence: String,
  ): List<DictionaryPhraseEntity> =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext emptyList()
      val normalizedSentence = repository.normalizeKey(sentence)
      if (normalizedSentence.isEmpty()) return@withContext emptyList()

      val tokens = normalizedSentence.split(' ').filter { it.isNotBlank() }
      if (tokens.isEmpty()) return@withContext emptyList()

      val candidates = repository.lookupCandidatePhrasesByAnchors(spec.languageId, tokens)
      if (candidates.isEmpty()) return@withContext emptyList()

      val candidatesByAnchor = candidates.groupBy { it.anchorWord }
      val matchedPhrases = ArrayList<DictionaryPhraseEntity>()

      var index = 0
      while (index < tokens.size) {
        val anchor = tokens[index]
        val possiblePhrases = candidatesByAnchor[anchor]
        var matched: DictionaryPhraseEntity? = null

        if (!possiblePhrases.isNullOrEmpty()) {
          // Candidates are already ordered by token_count DESC, priority_weight DESC
          for (candidate in possiblePhrases) {
            val endIdx = index + candidate.tokenCount
            if (endIdx <= tokens.size) {
              val span = tokens.subList(index, endIdx).joinToString(" ")
              if (span == candidate.normalizedPhrase) {
                matched = candidate
                break
              }
            }
          }
        }

        if (matched != null) {
          matchedPhrases.add(matched)
          synchronized(cacheLock) {
            phraseLruCache.put("${spec.languageId}|${matched.normalizedPhrase}", matched)
          }
          index += matched.tokenCount.coerceAtLeast(1)
        } else {
          index++
        }
      }

      matchedPhrases
    }

  /**
   * Atomically installs a dictionary batch for [languageId], refreshes the verified hot index,
   * and invalidates stale LRU cache entries.
   */
  suspend fun installProfileBatchAtomically(
    languageId: String,
    dictionaryVersion: Int,
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
    allowDowngrade: Boolean = false,
  ): DictionaryInstallResult {
    val result =
      repository.installDictionaryBatchAtomically(
        languageId = languageId,
        dictionaryVersion = dictionaryVersion,
        words = words,
        phrases = phrases,
        allowDowngrade = allowDowngrade,
      )
    if (result is DictionaryInstallResult.Success) {
      updateVerifiedHotIndex(languageId = languageId, words = words, phrases = phrases)
      clearCache()
    }
    return result
  }

  /**
   * Rolls back [languageId] to its pre-update snapshot and clears the in-memory LRU caches.
   */
  suspend fun rollbackProfile(languageId: String): Boolean {
    val rolledBack = versionManager.rollbackToPreviousSnapshot(languageId)
    if (rolledBack) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId)
      if (spec != null) {
        synchronized(hotIndexLock) {
          profileHotIndices.remove(spec.languageId)
        }
      }
      clearCache()
    }
    return rolledBack
  }

  /**
   * Returns current number of cached words in the bounded [LruCache].
   */
  fun getCachedWordCount(): Int =
    synchronized(cacheLock) {
      wordLruCache.size()
    }

  /**
   * Returns current number of cached phrases in the bounded [LruCache].
   */
  fun getCachedPhraseCount(): Int =
    synchronized(cacheLock) {
      phraseLruCache.size()
    }

  /**
   * Clears all in-memory LRU cache entries immediately (e.g. on memory pressure or profile update).
   */
  fun clearCache() {
    synchronized(cacheLock) {
      wordLruCache.evictAll()
      phraseLruCache.evictAll()
    }
  }

  /**
   * Trims the LRU caches to half capacity under system memory pressure.
   */
  fun trimMemory() {
    synchronized(cacheLock) {
      wordLruCache.trimToSize((maxWordCacheEntries / 2).coerceAtLeast(8))
      phraseLruCache.trimToSize((maxPhraseCacheEntries / 2).coerceAtLeast(8))
    }
  }

  companion object {
    const val DEFAULT_MAX_WORD_CACHE_ENTRIES = 1024
    const val DEFAULT_MAX_PHRASE_CACHE_ENTRIES = 512
    private val RE_WHITESPACE = Regex("\\s+")

    @Volatile private var instance: DictionaryManager? = null

    /**
     * Lazily returns the singleton [DictionaryManager] backed by [VoiceV3DictionaryDatabase].
     * Safe to call from any thread; does not perform disk I/O during construction.
     */
    fun getInstance(context: Context): DictionaryManager {
      return instance
        ?: synchronized(this) {
          instance
            ?: run {
              val db = VoiceV3DictionaryDatabase.getInstance(context)
              val dao = db.dictionaryDao()
              val versionMgr = DictionaryVersionManager(dao)
              val repo = DictionaryRepository(db, dao, versionMgr)
              DictionaryManager(repo, versionMgr).also { instance = it }
            }
        }
    }
  }
}
