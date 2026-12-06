package com.example.suggestion

import androidx.compose.runtime.Immutable
import com.example.language.LanguageManager
import com.example.language.hindi.HindiPhoneticEngine
import com.example.voice.v3.DictionaryManager
import com.example.voice.v3.dataset.BanglishDatasetProvider
import com.example.voice.v3.dataset.HindiHinglishDatasetProvider
import com.example.voice.v3.dataset.StandardBengaliDatasetProvider
import java.text.Normalizer
import java.util.Locale

/**
 * Represents a single ranked word or phrase suggestion displayed in the Native Candidate/Suggestion Bar.
 */
@Immutable
data class SmartSuggestionCandidate(
  val text: String,
  val isPrimary: Boolean = false,
  val isNextWordPrediction: Boolean = false,
  val score: Int = 0,
)

/**
 * Snapshot of the current active typing / suggestion state for the keyboard candidate bar.
 */
@Immutable
data class SmartSuggestionUiState(
  val isSuggestionModeActive: Boolean = false,
  val activeComposingToken: String = "",
  val lastCommittedWord: String = "",
  val suggestions: List<SmartSuggestionCandidate> = emptyList(),
)

/**
 * Offline, real-time multilingual Smart Auto Suggestion engine for ComposeSwift Keyboard.
 *
 * Phase 1 Performance Architecture:
 * - All static verified dictionary entries and phrases are pre-normalized once into immutable
 *   O(1) exact-match maps, 1-char prefix buckets, length buckets (for edit-distance-1), and
 *   pre-split next-word bigram maps—eliminating repeated Unicode NFC normalization and full-list
 *   linear scans on every keystroke.
 * - Pure-ASCII tokens bypass ICU [Normalizer.normalize] via a zero-allocation fast path.
 * - Thread-safe bounded LRU result cache (256 entries) serves repeated tokens/backspaces in O(1).
 * - [warmUp] allows background initialization on `Dispatchers.Default` before the first keystroke.
 */
object SmartSuggestionEngine {

  const val MAX_SUGGESTIONS: Int = 3
  private const val MAX_CACHE_ENTRIES: Int = 256

  private data class SuggestionCacheKey(
    val languageId: String,
    val cleanToken: String,
    val cleanPrev: String,
    val hasDictManager: Boolean,
    val personalGeneration: Long = 0L,
    val personalContextKey: String = "",
  )

  private val cacheLock = Any()
  private val suggestionCache =
    object : LinkedHashMap<SuggestionCacheKey, List<SmartSuggestionCandidate>>(64, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<SuggestionCacheKey, List<SmartSuggestionCandidate>>?
      ): Boolean = size > MAX_CACHE_ENTRIES
    }

  internal fun clearCache() {
    synchronized(cacheLock) {
      suggestionCache.clear()
    }
  }

  /**
   * Pre-warms static pre-normalized indices for [languageId] (intended to be called from a
   * background dispatcher so lazy index construction never blocks the Main Thread).
   */
  fun warmUp(languageId: String? = null) {
    when (languageId?.let { LanguageManager.normalizeLanguageId(it) }) {
      LanguageManager.ID_BANGLA_PROBHAT -> bengaliIndex
      LanguageManager.ID_BANGLISH -> banglishIndex
      LanguageManager.ID_HINDI_HINGLISH -> hinglishIndex
      LanguageManager.ID_ENGLISH -> englishIndex
      else -> {
        englishIndex
        bengaliIndex
        banglishIndex
        hinglishIndex
      }
    }
  }

  // ===========================================================================
  // Pre-normalized Immutable Index Records
  // ===========================================================================

  private class EnglishIndex(
    val lexicon: List<String>,
    val byFirstChar: Map<Char, List<String>>,
    val byLength: Map<Int, List<String>>,
  )

  private class PreNormalizedBengaliEntry(
    val targetOutput: String,
    val normWord: String,
    val normNative: String,
    val normAlt: String,
    val targetFirstChar: Char,
  )

  private class PreNormalizedLexiconWord(
    val word: String,
    val normWord: String,
  )

  private class BengaliIndex(
    val entries: List<PreNormalizedBengaliEntry>,
    val exactMap: Map<String, List<String>>,
    val byFirstChar: Map<Char, List<PreNormalizedBengaliEntry>>,
    val byTargetFirstChar: Map<Char, List<String>>,
    val byLength: Map<Int, List<PreNormalizedBengaliEntry>>,
    val conjunctsByFirstChar: Map<Char, List<PreNormalizedLexiconWord>>,
    val twoWordPhrasesByAnchor: Map<String, List<String>>,
    val nextWordIndex: Map<String, List<String>>,
  )

  private class PreNormalizedBanglishEntry(
    val targetOutput: String,
    val romanLower: String,
    val phoneticLower: String,
    val normWord: String,
    val normAlt: String,
  )

  private class BanglishIndex(
    val entries: List<PreNormalizedBanglishEntry>,
    val exactMap: Map<String, List<String>>,
    val byFirstChar: Map<Char, List<PreNormalizedBanglishEntry>>,
    val byRomanFirstChar: Map<Char, List<String>>,
    val byRomanLength: Map<Int, List<PreNormalizedBanglishEntry>>,
    val nextWordIndex: Map<String, List<String>>,
  )

  private class PreNormalizedHinglishEntry(
    val nativeWord: String,
    val targetOutput: String,
    val romanLower: String,
    val altLower: String,
    val phonLower: String,
    val normNative: String,
  )

  private class HinglishIndex(
    val entries: List<PreNormalizedHinglishEntry>,
    val romanExactMap: Map<String, List<PreNormalizedHinglishEntry>>,
    val devExactMap: Map<String, List<PreNormalizedHinglishEntry>>,
    val byRomanFirstChar: Map<Char, List<PreNormalizedHinglishEntry>>,
    val byDevFirstChar: Map<Char, List<PreNormalizedHinglishEntry>>,
    val byRomanLength: Map<Int, List<PreNormalizedHinglishEntry>>,
    val devNextWordKeys: List<Pair<String, String>>,
    val nextWordIndex: Map<String, List<String>>,
  )

  // Supplemental Bengali Probhat lexicon focused on যুক্তাক্ষর (conjuncts) & high-frequency completions
  private val bengaliConjunctAndCommonLexicon: List<String> =
    listOf(
      // ক্ষ (ক + ্ + ষ)
      "ক্ষমা", "ক্ষমতা", "ক্ষতি", "ক্ষেত্র", "ক্ষণ", "ক্ষুদ্র", "শিক্ষা", "শিক্ষক", "পরীক্ষা", "অপেক্ষা",
      // জ্ঞ (জ + ্ + ঞ)
      "জ্ঞান", "জ্ঞানী", "বিজ্ঞান", "জিজ্ঞাসা",
      // প্র (প + ্ + র)
      "প্রথম", "প্রশ্ন", "প্রয়োজন", "প্রিয়", "প্রতিদিন", "প্রেম", "প্রধান", "প্রস্তুত", "প্রবেশ",
      // স্ব, স্ত, স্থ, স্ক, স্প, স্ম, স্ন
      "স্বাগতম", "স্বাধীন", "স্বপ্ন", "স্বাস্থ্য", "স্বাভাবিক", "স্কুল", "স্ত্রী", "স্থান", "স্থায়ী",
      "স্পষ্ট", "স্পর্শ", "স্মৃতি", "স্নান", "স্টেশন", "অবস্থা", "ব্যবস্থা",
      // ব্য, ব্র, ভ্র
      "ব্যবহার", "ব্যস্ত", "ব্যক্তি", "ব্যবসা", "ব্যাংক", "বৃষ্টি", "বৃহস্পতিবার", "ব্রাহ্মণ", "ভ্রমণ",
      // শ্র, গ্র, দ্র, ত্র, ক্র, ধ্র
      "শ্রেষ্ঠ", "শ্রদ্ধা", "শ্রমিক", "শ্রেণী", "গ্রাম", "গ্রাহক", "গ্রহণ", "দ্রুত", "ত্রুটি", "ক্রিকেট", "ক্রেতা",
      // ন্দ, ন্ত, ন্ধ, ম্প, ম্ব, ঙ্গ, ঙ্ক, ঞ্চ, ঞ্জ
      "সুন্দর", "আনন্দ", "কিন্তু", "চিন্তা", "শান্ত", "বন্ধু", "সন্ধ্যা", "সম্পর্ক", "সম্পূর্ণ", "সম্ভব",
      "সঙ্গে", "বাংলা", "বাংলাদেশ", "অঞ্চল", "পাঞ্জাবি",
      // ত্ত, ত্ম, ত্ন, দ্দ, দ্ধ, দ্ব, ষ্ট, ষ্ঠ, ল্প, ল্ল, হ্ম
      "উত্তর", "সত্য", "আত্মা", "যত্ন", "মিথ্যা", "উদ্দেশ্য", "শুদ্ধ", "দ্বিতীয়", "কষ্ট", "চেষ্টা",
      "মিষ্টি", "গল্প", "অল্প", "আল্লাহ", "চট্টগ্রাম", "ধন্যবাদ", "সপ্তাহ", "চমৎকার",
    )

  // Offline high-frequency English lexicon ordered by conversational frequency
  private val englishFrequencyLexicon: List<String> =
    listOf(
      "the", "to", "and", "of", "in", "is", "it", "you", "that", "for",
      "on", "with", "as", "are", "this", "be", "at", "have", "from", "or",
      "by", "not", "but", "what", "all", "were", "when", "we", "there", "can",
      "an", "your", "which", "their", "if", "will", "way", "about", "many", "then",
      "them", "would", "write", "like", "so", "these", "her", "long", "make", "thing",
      "see", "him", "two", "has", "look", "more", "day", "could", "go", "come",
      "did", "my", "sound", "no", "most", "number", "who", "over", "know", "water",
      "than", "call", "first", "people", "may", "down", "side", "been", "now", "find",
      "any", "new", "work", "part", "take", "get", "place", "made", "live", "where",
      "after", "back", "little", "only", "round", "man", "year", "came", "show", "every",
      "good", "me", "give", "our", "under", "name", "very", "through", "just", "form",
      "sentence", "great", "think", "say", "help", "low", "line", "differ", "turn", "cause",
      "much", "mean", "before", "move", "right", "boy", "old", "too", "same", "tell",
      "does", "set", "three", "want", "air", "well", "also", "play", "small", "end",
      "put", "home", "read", "hand", "port", "large", "spell", "add", "even", "land",
      "here", "must", "big", "high", "such", "follow", "act", "why", "ask", "men",
      "change", "went", "light", "kind", "off", "need", "house", "picture", "try", "us",
      "again", "animal", "point", "mother", "world", "near", "build", "self", "earth", "father",
      "hello", "hi", "hey", "thanks", "thank", "welcome", "please", "sorry", "okay", "yes",
      "today", "tomorrow", "yesterday", "morning", "evening", "night", "time", "message", "phone", "call",
      "keyboard", "typing", "language", "voice", "friend", "family", "love", "happy", "awesome", "great",
      "because", "actually", "really", "always", "never", "sometimes", "together", "everything", "something", "nothing",
      "important", "different", "available", "possible", "problem", "question", "answer", "meeting", "project", "update",
      "quick", "quickly", "quiet", "quite", "quality", "zero", "zone", "zoom", "extra", "example",
      "exact", "exactly", "experience", "january", "june", "july", "job", "join", "just", "video",
      "view", "visit", "value", "version", "verify", "keep", "kindly", "knowledge",
    )

  // Common English typo correction table
  private val englishTypoCorrections: Map<String, String> =
    mapOf(
      "teh" to "the",
      "hte" to "the",
      "adn" to "and",
      "nad" to "and",
      "taht" to "that",
      "thta" to "that",
      "wiht" to "with",
      "wtih" to "with",
      "thier" to "their",
      "recieve" to "receive",
      "beleive" to "believe",
      "seperate" to "separate",
      "definately" to "definitely",
      "occured" to "occurred",
      "untill" to "until",
      "tommorow" to "tomorrow",
      "tomorow" to "tomorrow",
      "becuase" to "because",
      "beacuse" to "because",
      "freind" to "friend",
      "wierd" to "weird",
      "plz" to "please",
      "pls" to "please",
      "thx" to "thanks",
      "ty" to "thank you",
      "ur" to "your",
      "u" to "you",
      "dont" to "don't",
      "cant" to "can't",
      "wont" to "won't",
      "im" to "I'm",
      "ive" to "I've",
      "id" to "I'd",
      "ill" to "I'll",
      "thats" to "that's",
      "whats" to "what's",
      "helo" to "hello",
      "hllo" to "hello",
      "helllo" to "hello",
      "godo" to "good",
      "mornign" to "morning",
    )

  // Context-aware English bigram next-word predictions
  private val englishNextWordMap: Map<String, List<String>> =
    mapOf(
      "hello" to listOf("there", "how", "friend"),
      "hi" to listOf("there", "how", "everyone"),
      "how" to listOf("are", "is", "can"),
      "are" to listOf("you", "we", "they"),
      "you" to listOf("are", "can", "have"),
      "thank" to listOf("you", "goodness", "everyone"),
      "thanks" to listOf("for", "a", "again"),
      "good" to listOf("morning", "night", "job"),
      "i" to listOf("am", "have", "will"),
      "i'm" to listOf("going", "here", "ready"),
      "im" to listOf("going", "here", "ready"),
      "we" to listOf("are", "can", "will"),
      "what" to listOf("is", "are", "about"),
      "where" to listOf("are", "is", "do"),
      "when" to listOf("will", "are", "is"),
      "can" to listOf("you", "we", "I"),
      "please" to listOf("let", "check", "send"),
      "see" to listOf("you", "the", "what"),
      "have" to listOf("a", "to", "you"),
      "for" to listOf("the", "your", "you"),
      "in" to listOf("the", "a", "this"),
      "on" to listOf("the", "my", "this"),
      "to" to listOf("the", "be", "see"),
      "of" to listOf("the", "course", "this"),
      "is" to listOf("a", "the", "good"),
      "it" to listOf("is", "was", "will"),
      "this" to listOf("is", "week", "morning"),
      "that" to listOf("is", "was", "would"),
      "let" to listOf("me", "us", "it"),
      "nice" to listOf("to", "day", "work"),
    )

  // Hindi Devanagari phonetic & next-word supplements (for HindiPhoneticEngine output)
  private val hindiDevanagariNextWordMap: Map<String, List<String>> =
    mapOf(
      "नमस्ते" to listOf("कैसे", "आप", "जी"),
      "आप" to listOf("कैसे", "का", "को"),
      "कैसे" to listOf("हैं", "हो", "था"),
      "मैं" to listOf("ठीक", "हूँ", "भी"),
      "क्या" to listOf("हाल", "कर", "हुआ"),
      "बहुत" to listOf("अच्छा", "धन्यवाद", "बढ़िया"),
      "धन्यवाद" to listOf("आपका", "जी", "भाई"),
      "शुक्रिया" to listOf("आपका", "दोस्त", "भाई"),
      "तुम" to listOf("कैसे", "कहाँ", "क्या"),
      "सब" to listOf("ठीक", "अच्छा", "लोग"),
      "आज" to listOf("का", "कल", "शाम"),
      "घर" to listOf("पर", "में", "जाओ"),
    )

  private val hindiRomanToDevanagariQuickMap: Map<String, List<String>> =
    mapOf(
      "n" to listOf("नमस्ते", "नहीं", "नया"),
      "na" to listOf("नमस्ते", "नहीं", "नमस्कार"),
      "nam" to listOf("नमस्ते", "नमस्कार", "नाम"),
      "nama" to listOf("नमस्ते", "नमस्कार", "नमाज़"),
      "namas" to listOf("नमस्ते", "नमस्कार", "नमस्त"),
      "namast" to listOf("नमस्ते", "नमस्कार", "नमस्त"),
      "namaste" to listOf("नमस्ते", "नमस्कार", "प्रणाम"),
      "k" to listOf("क्या", "कैसे", "कब"),
      "ky" to listOf("क्या", "क्यों", "क्योंकि"),
      "kya" to listOf("क्या", "क्यों", "कहाँ"),
      "ka" to listOf("कैसे", "कहाँ", "कब"),
      "kai" to listOf("कैसे", "कैसा", "कैसी"),
      "kais" to listOf("कैसे", "कैसा", "कैसी"),
      "kaise" to listOf("कैसे", "कैसा", "कैसी"),
      "a" to listOf("आप", "अच्छा", "आज"),
      "aa" to listOf("आप", "आज", "आओ"),
      "aap" to listOf("आप", "आपका", "आपको"),
      "m" to listOf("मैं", "मेरा", "मुझे"),
      "ma" to listOf("मैं", "मत", "माँ"),
      "mai" to listOf("मैं", "मैंने", "मई"),
      "main" to listOf("मैं", "मेरा", "मुझे"),
      "h" to listOf("है", "हैं", "हम"),
      "ha" to listOf("है", "हाँ", "हम"),
      "hai" to listOf("है", "हैं", "हो"),
      "b" to listOf("बहुत", "भाई", "बात"),
      "ba" to listOf("बहुत", "बात", "बड़ा"),
      "bah" to listOf("बहुत", "बहन", "बाहर"),
      "bahu" to listOf("बहुत", "बहू", "बहुत ही"),
      "d" to listOf("धन्यवाद", "दोस्त", "दिन"),
      "dh" to listOf("धन्यवाद", "ध्यान", "धर्म"),
      "dha" to listOf("धन्यवाद", "धर्म", "धन"),
      "s" to listOf("सब", "सही", "शुक्रिया"),
      "sh" to listOf("शुक्रिया", "शाम", "शहर"),
      "t" to listOf("तुम", "थोड़ा", "तो"),
      "tu" to listOf("तुम", "तुम्हारा", "तुम्हें"),
    )

  // ===========================================================================
  // Lazily Built Pre-Normalized Indices (Computed Once Per Process)
  // ===========================================================================

  private val englishIndex: EnglishIndex by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val byFirst = HashMap<Char, MutableList<String>>(32)
    val byLen = HashMap<Int, MutableList<String>>(16)
    for (word in englishFrequencyLexicon) {
      if (word.isNotEmpty()) {
        byFirst.getOrPut(word[0]) { ArrayList() }.add(word)
        byLen.getOrPut(word.length) { ArrayList() }.add(word)
      }
    }
    EnglishIndex(
      lexicon = englishFrequencyLexicon,
      byFirstChar = byFirst,
      byLength = byLen,
    )
  }

  private val bengaliIndex: BengaliIndex by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val rawWords = StandardBengaliDatasetProvider.getVerifiedWords().sortedByDescending { it.priorityWeight }
    val entries = ArrayList<PreNormalizedBengaliEntry>(rawWords.size)
    val exactMap = HashMap<String, MutableList<String>>(rawWords.size * 2)
    val byFirst = HashMap<Char, MutableList<PreNormalizedBengaliEntry>>(64)
    val byTargetFirst = HashMap<Char, MutableList<String>>(64)
    val byLen = HashMap<Int, MutableList<PreNormalizedBengaliEntry>>(16)

    for (raw in rawWords) {
      val normWord = normalizeToken(raw.normalizedWord)
      val normNative = normalizeToken(raw.nativeWord)
      val normAlt = normalizeToken(raw.alternativeSpelling)
      val targetFirst = raw.targetOutput.firstOrNull() ?: '\u0000'
      val entry = PreNormalizedBengaliEntry(raw.targetOutput, normWord, normNative, normAlt, targetFirst)
      entries.add(entry)

      if (normWord.isNotEmpty()) {
        exactMap.getOrPut(normWord) { ArrayList(2) }.add(raw.targetOutput)
        byLen.getOrPut(normWord.length) { ArrayList() }.add(entry)
      }
      if (normAlt.isNotEmpty() && normAlt != normWord) {
        exactMap.getOrPut(normAlt) { ArrayList(2) }.add(raw.targetOutput)
      }

      val c1 = normWord.firstOrNull()
      val c2 = normNative.firstOrNull()
      val c3 = normAlt.firstOrNull()
      if (c1 != null) byFirst.getOrPut(c1) { ArrayList() }.add(entry)
      if (c2 != null && c2 != c1) byFirst.getOrPut(c2) { ArrayList() }.add(entry)
      if (c3 != null && c3 != c1 && c3 != c2) byFirst.getOrPut(c3) { ArrayList() }.add(entry)

      if (targetFirst != '\u0000') {
        byTargetFirst.getOrPut(targetFirst) { ArrayList() }.add(raw.targetOutput)
      }
    }

    val conjunctsByFirst = HashMap<Char, MutableList<PreNormalizedLexiconWord>>(48)
    for (word in bengaliConjunctAndCommonLexicon) {
      val norm = normalizeToken(word)
      val first = norm.firstOrNull() ?: continue
      conjunctsByFirst.getOrPut(first) { ArrayList() }.add(PreNormalizedLexiconWord(word, norm))
    }

    val rawPhrases = StandardBengaliDatasetProvider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }
    val twoWordByAnchor = HashMap<String, MutableList<String>>()
    val nextWordMap = HashMap<String, LinkedHashSet<String>>()

    // Pass 1: Direct anchor matches (highest priority)
    for (phrase in rawPhrases) {
      val anchor = normalizeToken(phrase.anchorWord)
      val tokens = phrase.targetOutputPhrase.split(' ').filter { it.isNotBlank() }
      if (tokens.size >= 2) {
        if (anchor.isNotEmpty()) {
          twoWordByAnchor.getOrPut(anchor) { ArrayList(2) }.add("${tokens[0]} ${tokens[1]}")
          nextWordMap.getOrPut(anchor) { LinkedHashSet(4) }.add(tokens[1])
        }
      }
    }
    // Pass 2: Mid-phrase bigram transitions
    for (phrase in rawPhrases) {
      val tokens = phrase.targetOutputPhrase.split(' ').filter { it.isNotBlank() }
      for (i in 0 until tokens.size - 1) {
        val tokNorm = normalizeToken(tokens[i])
        if (tokNorm.isNotEmpty()) {
          val bucket = nextWordMap.getOrPut(tokNorm) { LinkedHashSet(4) }
          if (bucket.size < MAX_SUGGESTIONS) {
            bucket.add(tokens[i + 1])
          }
        }
      }
    }

    BengaliIndex(
      entries = entries,
      exactMap = exactMap,
      byFirstChar = byFirst,
      byTargetFirstChar = byTargetFirst,
      byLength = byLen,
      conjunctsByFirstChar = conjunctsByFirst,
      twoWordPhrasesByAnchor = twoWordByAnchor,
      nextWordIndex = nextWordMap.mapValues { it.value.toList() },
    )
  }

  private val banglishIndex: BanglishIndex by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val rawWords = BanglishDatasetProvider.getVerifiedWords().sortedByDescending { it.priorityWeight }
    val entries = ArrayList<PreNormalizedBanglishEntry>(rawWords.size)
    val exactMap = HashMap<String, MutableList<String>>(rawWords.size * 2)
    val byFirst = HashMap<Char, MutableList<PreNormalizedBanglishEntry>>(64)
    val byRomanFirst = HashMap<Char, MutableList<String>>(32)
    val byRomanLen = HashMap<Int, MutableList<PreNormalizedBanglishEntry>>(16)
    val romanToBengaliNorm = HashMap<String, String>(rawWords.size * 2)

    for (raw in rawWords) {
      val romanLower = raw.targetOutput.lowercase(Locale.ROOT)
      val phoneticLower = raw.phoneticVariant.lowercase(Locale.ROOT)
      val normWord = normalizeToken(raw.normalizedWord)
      val normAlt = normalizeToken(raw.alternativeSpelling)
      val entry = PreNormalizedBanglishEntry(raw.targetOutput, romanLower, phoneticLower, normWord, normAlt)
      entries.add(entry)

      fun putExact(key: String) {
        if (key.isNotEmpty()) {
          val list = exactMap.getOrPut(key) { ArrayList(2) }
          if (!list.contains(raw.targetOutput)) list.add(raw.targetOutput)
        }
      }
      putExact(romanLower)
      putExact(phoneticLower)
      putExact(normWord)
      putExact(normAlt)

      if (normWord.isNotEmpty()) {
        if (romanLower.isNotEmpty()) romanToBengaliNorm.putIfAbsent(romanLower, normWord)
        if (phoneticLower.isNotEmpty()) romanToBengaliNorm.putIfAbsent(phoneticLower, normWord)
        romanToBengaliNorm.putIfAbsent(normWord, normWord)
      }

      val c1 = romanLower.firstOrNull()
      val c2 = phoneticLower.firstOrNull()
      val c3 = normWord.firstOrNull()
      val c4 = normAlt.firstOrNull()
      if (c1 != null) {
        byFirst.getOrPut(c1) { ArrayList() }.add(entry)
        byRomanFirst.getOrPut(c1) { ArrayList() }.add(raw.targetOutput)
      }
      if (c2 != null && c2 != c1) byFirst.getOrPut(c2) { ArrayList() }.add(entry)
      if (c3 != null && c3 != c1 && c3 != c2) byFirst.getOrPut(c3) { ArrayList() }.add(entry)
      if (c4 != null && c4 != c1 && c4 != c2 && c4 != c3) byFirst.getOrPut(c4) { ArrayList() }.add(entry)

      if (romanLower.isNotEmpty()) {
        byRomanLen.getOrPut(romanLower.length) { ArrayList() }.add(entry)
      }
    }

    val rawPhrases = BanglishDatasetProvider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }
    val nextWordMap = HashMap<String, LinkedHashSet<String>>()
    val phrasesByAnchor = HashMap<String, MutableList<List<String>>>()

    for (phrase in rawPhrases) {
      val anchor = normalizeToken(phrase.anchorWord)
      val romanTokens = phrase.targetOutputPhrase.split(' ').filter { it.isNotBlank() }
      if (anchor.isNotEmpty()) {
        phrasesByAnchor.getOrPut(anchor) { ArrayList(2) }.add(romanTokens)
      }
      for (i in 0 until romanTokens.size - 1) {
        val key = romanTokens[i].lowercase(Locale.ROOT)
        val next = romanTokens[i + 1].lowercase(Locale.ROOT)
        val bucket = nextWordMap.getOrPut(key) { LinkedHashSet(4) }
        if (bucket.size < MAX_SUGGESTIONS) bucket.add(next)
      }
    }
    // Merge Bengali anchor fallback mappings for all known Banglish words
    for ((key, bengaliAnchor) in romanToBengaliNorm) {
      val anchorPhrases = phrasesByAnchor[bengaliAnchor] ?: continue
      val bucket = nextWordMap.getOrPut(key) { LinkedHashSet(4) }
      if (bucket.size < MAX_SUGGESTIONS) {
        for (romanTokens in anchorPhrases) {
          if (romanTokens.size >= 2) {
            bucket.add(romanTokens[1].lowercase(Locale.ROOT))
            if (bucket.size >= MAX_SUGGESTIONS) break
          }
        }
      }
    }

    BanglishIndex(
      entries = entries,
      exactMap = exactMap,
      byFirstChar = byFirst,
      byRomanFirstChar = byRomanFirst,
      byRomanLength = byRomanLen,
      nextWordIndex = nextWordMap.mapValues { it.value.toList() },
    )
  }

  private val hinglishIndex: HinglishIndex by lazy(LazyThreadSafetyMode.PUBLICATION) {
    val rawWords = HindiHinglishDatasetProvider.getVerifiedWords().sortedByDescending { it.priorityWeight }
    val entries = ArrayList<PreNormalizedHinglishEntry>(rawWords.size)
    val romanExactMap = HashMap<String, MutableList<PreNormalizedHinglishEntry>>(rawWords.size * 2)
    val devExactMap = HashMap<String, MutableList<PreNormalizedHinglishEntry>>(rawWords.size)
    val byRomanFirst = HashMap<Char, MutableList<PreNormalizedHinglishEntry>>(32)
    val byDevFirst = HashMap<Char, MutableList<PreNormalizedHinglishEntry>>(64)
    val byRomanLen = HashMap<Int, MutableList<PreNormalizedHinglishEntry>>(16)

    for (raw in rawWords) {
      val romanLower = raw.targetOutput.lowercase(Locale.ROOT)
      val altLower = raw.alternativeSpelling.lowercase(Locale.ROOT)
      val phonLower = raw.phoneticVariant.lowercase(Locale.ROOT)
      val normNative = normalizeToken(raw.nativeWord)
      val entry = PreNormalizedHinglishEntry(
        nativeWord = raw.nativeWord,
        targetOutput = raw.targetOutput,
        romanLower = romanLower,
        altLower = altLower,
        phonLower = phonLower,
        normNative = normNative,
      )
      entries.add(entry)

      if (romanLower.isNotEmpty()) {
        romanExactMap.getOrPut(romanLower) { ArrayList(2) }.add(entry)
        byRomanLen.getOrPut(romanLower.length) { ArrayList() }.add(entry)
      }
      if (altLower.isNotEmpty() && altLower != romanLower) {
        romanExactMap.getOrPut(altLower) { ArrayList(2) }.add(entry)
      }
      if (phonLower.isNotEmpty() && phonLower != romanLower && phonLower != altLower) {
        romanExactMap.getOrPut(phonLower) { ArrayList(2) }.add(entry)
      }
      if (normNative.isNotEmpty()) {
        devExactMap.getOrPut(normNative) { ArrayList(2) }.add(entry)
        byDevFirst.getOrPut(normNative[0]) { ArrayList() }.add(entry)
      }

      val c1 = romanLower.firstOrNull()
      val c2 = altLower.firstOrNull()
      val c3 = phonLower.firstOrNull()
      if (c1 != null) byRomanFirst.getOrPut(c1) { ArrayList() }.add(entry)
      if (c2 != null && c2 != c1) byRomanFirst.getOrPut(c2) { ArrayList() }.add(entry)
      if (c3 != null && c3 != c1 && c3 != c2) byRomanFirst.getOrPut(c3) { ArrayList() }.add(entry)
    }

    val devNextWordKeys = hindiDevanagariNextWordMap.keys.map { it to normalizeToken(it) }

    val rawPhrases = HindiHinglishDatasetProvider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }
    val nextWordMap = HashMap<String, LinkedHashSet<String>>()
    // Seed Devanagari table first
    for ((k, list) in hindiDevanagariNextWordMap) {
      val normK = normalizeToken(k)
      nextWordMap.getOrPut(normK) { LinkedHashSet(4) }.addAll(list)
    }
    // Anchor phrases
    val grouped = rawPhrases.groupBy { normalizeToken(it.anchorWord) }
    for ((anchor, phrases) in grouped) {
      val firstRomanAnchor =
        phrases.firstOrNull()
          ?.targetOutputPhrase
          ?.split(' ')
          ?.firstOrNull()
          ?.lowercase(Locale.ROOT)
          .orEmpty()
      val targetKeys = listOf(anchor, firstRomanAnchor).filter { it.isNotEmpty() }.distinct()
      for (key in targetKeys) {
        val bucket = nextWordMap.getOrPut(key) { LinkedHashSet(4) }
        if (bucket.size >= MAX_SUGGESTIONS) continue
        for (phrase in phrases) {
          val devTokens = phrase.normalizedPhrase.split(' ').filter { it.isNotBlank() }
          if (devTokens.size >= 2) {
            bucket.add(devTokens[1])
          }
          val romanTokens = phrase.targetOutputPhrase.split(' ').filter { it.isNotBlank() }
          if (bucket.size < MAX_SUGGESTIONS && romanTokens.size >= 2) {
            val nextDev = HindiPhoneticEngine.transliterate(romanTokens[1].lowercase(Locale.ROOT))
            if (nextDev.isNotBlank()) bucket.add(nextDev)
          }
          if (bucket.size >= MAX_SUGGESTIONS) break
        }
      }
    }
    // Mid-sentence transitions
    for (phrase in rawPhrases) {
      val devTokens = phrase.normalizedPhrase.split(' ').filter { it.isNotBlank() }
      val romanTokens = phrase.targetOutputPhrase.split(' ').filter { it.isNotBlank() }
      for (i in 0 until devTokens.size - 1) {
        val devKey = normalizeToken(devTokens[i])
        if (devKey.isNotEmpty()) {
          val b = nextWordMap.getOrPut(devKey) { LinkedHashSet(4) }
          if (b.size < MAX_SUGGESTIONS) b.add(devTokens[i + 1])
        }
        if (i < romanTokens.size) {
          val romKey = romanTokens[i].lowercase(Locale.ROOT)
          if (romKey.isNotEmpty()) {
            val b = nextWordMap.getOrPut(romKey) { LinkedHashSet(4) }
            if (b.size < MAX_SUGGESTIONS) b.add(devTokens[i + 1])
          }
        }
      }
    }

    HinglishIndex(
      entries = entries,
      romanExactMap = romanExactMap,
      devExactMap = devExactMap,
      byRomanFirstChar = byRomanFirst,
      byDevFirstChar = byDevFirst,
      byRomanLength = byRomanLen,
      devNextWordKeys = devNextWordKeys,
      nextWordIndex = nextWordMap.mapValues { it.value.toList() },
    )
  }

  private fun isPureAscii(s: CharSequence): Boolean {
    for (i in 0 until s.length) {
      if (s[i].code >= 128) return false
    }
    return true
  }

  /**
   * Normalizes a token using NFC Unicode normalization while preserving Bengali precomposed
   * `য়` (`\u09DF`), `ড়` (`\u09DC`), and `ঢ়` (`\u09DD`) (which standard Unicode NFC decomposes
   * into `\u09AF\u09BC`, `\u09A1\u09BC`, `\u09A2\u09BC`) as well as all valid Bengali/Devanagari
   * combining vowel signs (matras), virama/hasanta, chandrabindu, anusvara, visarga, and ZWJ/ZWNJ.
   */
  fun normalizeToken(raw: String): String {
    if (raw.isBlank()) return ""
    val trimmed = raw.trim()
    if (isPureAscii(trimmed)) {
      return trimmed.lowercase(Locale.ROOT)
    }
    val nfc =
      Normalizer.normalize(trimmed, Normalizer.Form.NFC)
        .lowercase(Locale.ROOT)
    if (!nfc.contains('\u09BC')) return nfc
    return nfc
      .replace("\u09AF\u09BC", "\u09DF")
      .replace("\u09A1\u09BC", "\u09DC")
      .replace("\u09A2\u09BC", "\u09DD")
  }

  /**
   * Returns true if [token] contains at least one actual word character (letter, digit, or
   * Bengali/Devanagari script character) rather than only standalone apostrophes.
   */
  fun hasMeaningfulWordChar(token: CharSequence?): Boolean {
    if (token.isNullOrEmpty()) return false
    for (i in 0 until token.length) {
      val ch = token[i]
      if (ch == '\'' || ch == '\u2019' || ch == '\u200C' || ch == '\u200D') continue
      if (isWordCodeUnit(ch)) return true
    }
    return false
  }

  /**
   * Extracts the active word token immediately preceding the cursor, safely handling UTF-16
   * code units, Bengali Unicode combining characters (`\u0980`..`\u09FF`), যুক্তাক্ষর, ZWJ/ZWNJ,
   * Devanagari Hindi characters (`\u0900`..`\u097F`), and Latin letters/apostrophes.
   *
   * Returns a Pair of `(activeToken, previousCommittedWord)`.
   */
  fun extractTypingContextBeforeCursor(textBeforeCursor: CharSequence?): Pair<String, String> {
    val (activeToken, prevWords) =
      extractRecentContextWordsBeforeCursor(textBeforeCursor, maxPreviousWords = 1)
    return activeToken to prevWords.lastOrNull().orEmpty()
  }

  /**
   * Extracts the active word token immediately preceding the cursor plus up to [maxPreviousWords]
   * committed words preceding it within the SAME sentence (Phase 6 contextual phrase intelligence).
   *
   * Strictly stops scanning backwards upon encountering any sentence-boundary punctuation
   * (`.`, `!`, `?`, `।` `\u0964`, `॥` `\u0965`, `\n`, `\r`, `;`, `:`) or non-word punctuation
   * separator so preceding words from an earlier sentence or clause never bleed into 2-word
   * or 3-word phrase predictions.
   */
  fun extractRecentContextWordsBeforeCursor(
    textBeforeCursor: CharSequence?,
    maxPreviousWords: Int = 2,
  ): Pair<String, List<String>> {
    if (textBeforeCursor.isNullOrEmpty()) return "" to emptyList()
    val raw = normalizeTokenPreservingWhitespace(textBeforeCursor.toString())
    if (raw.isEmpty()) return "" to emptyList()

    val end = raw.length
    var cursor = end
    while (cursor > 0 && isWordCodeUnit(raw[cursor - 1])) {
      cursor--
    }
    val rawActiveToken = raw.substring(cursor, end).trim('\'', '\u2019')
    val activeToken = if (hasMeaningfulWordChar(rawActiveToken)) rawActiveToken else ""

    // If the character immediately before the cursor was non-space punctuation (e.g., '.', ',', '!', '?', '।', "'"),
    // we are not inside an active word token.
    if (activeToken.isEmpty() && cursor < end) {
      return "" to emptyList()
    }

    val boundedMax = maxPreviousWords.coerceIn(0, 3)
    if (boundedMax == 0) return activeToken to emptyList()

    val collected = ArrayDeque<String>(boundedMax)
    var scanPos = cursor
    while (collected.size < boundedMax && scanPos > 0) {
      var prevEnd = scanPos
      while (prevEnd > 0 && raw[prevEnd - 1] == ' ') {
        prevEnd--
      }
      if (prevEnd == scanPos || prevEnd <= 0) break
      if (!isWordCodeUnit(raw[prevEnd - 1])) break

      var prevStart = prevEnd
      while (prevStart > 0 && isWordCodeUnit(raw[prevStart - 1])) {
        prevStart--
      }
      val rawPrev =
        if (prevStart < prevEnd) raw.substring(prevStart, prevEnd).trim('\'', '\u2019') else ""
      if (!hasMeaningfulWordChar(rawPrev)) break
      collected.addFirst(rawPrev)
      scanPos = prevStart
    }

    return activeToken to collected.toList()
  }

  private fun normalizeTokenPreservingWhitespace(raw: String): String {
    if (raw.isEmpty()) return ""
    if (isPureAscii(raw)) return raw
    val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
    if (!nfc.contains('\u09BC')) return nfc
    return nfc
      .replace("\u09AF\u09BC", "\u09DF")
      .replace("\u09A1\u09BC", "\u09DC")
      .replace("\u09A2\u09BC", "\u09DD")
  }

  /**
   * Returns true if [ch] belongs to a word in English, Banglish, Bengali Probhat, or Devanagari Hindi.
   * Explicitly includes Bengali & Devanagari vowel signs (matras), hasanta/virama, chandrabindu,
   * anusvara, visarga, nukta, khanda-ta, and ZWJ/ZWNJ (`\u200C`, `\u200D`), while excluding
   * punctuation danda (`\u0964`, `\u0965`) and Bengali currency/numeric marks (`\u09F2`..`\u09FB`).
   */
  fun isWordCodeUnit(ch: Char): Boolean {
    if (ch.isLetterOrDigit()) return true
    if (ch == '\'' || ch == '\u2019') return true
    val code = ch.code
    if (code == 0x200C || code == 0x200D) return true
    // Devanagari block (0900..097F) excluding danda (0964, 0965) and abbreviation sign (0970)
    if (code in 0x0900..0x097F && code != 0x0964 && code != 0x0965 && code != 0x0970) return true
    // Bengali block (0980..09FF) excluding currency/fraction signs (09F2..09FB)
    if (code in 0x0980..0x09FF && code !in 0x09F2..0x09FB) return true
    val type = Character.getType(ch)
    return type == Character.NON_SPACING_MARK.toInt() ||
      type == Character.COMBINING_SPACING_MARK.toInt() ||
      type == Character.ENCLOSING_MARK.toInt()
  }

  /**
   * Computes the exact number of UTF-16 code units before the cursor that belong to the current
   * active word token so [android.view.inputmethod.InputConnection.deleteSurroundingText] never
   * splits a Bengali/Devanagari combining mark, যুক্তাক্ষর, or surrogate pair.
   */
  fun computeReplaceableTokenUtf16Length(textBeforeCursor: CharSequence?): Int {
    if (textBeforeCursor.isNullOrEmpty()) return 0
    var idx = textBeforeCursor.length
    while (idx > 0 && isWordCodeUnit(textBeforeCursor[idx - 1])) {
      idx--
    }
    return textBeforeCursor.length - idx
  }

  /**
   * Non-blocking O(1) cache lookup for callers that want to skip background coroutine dispatch
   * on repeated tokens (e.g., backspace or high-frequency words).
   */
  fun getCachedSuggestions(
    languageId: String,
    activeToken: String,
    previousWord: String = "",
    hasDictManager: Boolean = true,
    personalGeneration: Long = 0L,
    previousContextWords: List<String> = emptyList(),
  ): List<SmartSuggestionCandidate>? {
    val cleanToken = normalizeTokenPreservingCase(activeToken)
    val cleanPrev = normalizeTokenPreservingCase(previousWord)
    if (!hasMeaningfulWordChar(cleanToken) && !hasMeaningfulWordChar(cleanPrev)) {
      return emptyList()
    }
    val contextKey =
      if (personalGeneration > 0L && previousContextWords.isNotEmpty()) {
        previousContextWords.takeLast(2).joinToString(" ") { normalizeToken(it) }
      } else {
        ""
      }
    val key =
      SuggestionCacheKey(
        languageId = LanguageManager.normalizeLanguageId(languageId),
        cleanToken = cleanToken,
        cleanPrev = cleanPrev,
        hasDictManager = hasDictManager,
        personalGeneration = personalGeneration,
        personalContextKey = contextKey,
      )
    return synchronized(cacheLock) { suggestionCache[key] }
  }

  /**
   * Computes up to [MAX_SUGGESTIONS] (3) ranked suggestions for the active language and typing context.
   *
   * When [personalContext] is provided (Phase 5 & Phase 6 Adaptive Personal Learning integration), merges:
   * 1. User-approved personal corrections matching the active token (highest priority).
   * 2. Unified adaptively ranked contextual 2-word/3-word phrase predictions and learned personal
   *    vocabulary completions (combining phrase specificity, word frequency, suggestion acceptance
   *    affinity, prefix coverage, recency decay, and phrase+vocabulary synergy).
   * 3. Static verified dictionary predictions/completions as seamless fallbacks.
   *
   * Preserves user capitalization (`ALL_CAPS`, `InitialCap`, `lowercase`), guarantees strict
   * deduplication, and caches versioned results keyed by [PersonalSuggestionContext.generation].
   */
  fun computeSuggestions(
    languageId: String,
    activeToken: String,
    previousWord: String = "",
    isSensitiveField: Boolean = false,
    smartSuggestionsEnabled: Boolean = true,
    dictionaryManager: DictionaryManager? = null,
    personalContext: com.example.learning.engine.PersonalSuggestionContext? = null,
  ): List<SmartSuggestionCandidate> {
    if (!smartSuggestionsEnabled || isSensitiveField) {
      return emptyList()
    }

    val cleanToken = normalizeTokenPreservingCase(activeToken)
    val cleanPrev = normalizeTokenPreservingCase(previousWord)
    val hasPersonalCandidates = personalContext != null && !personalContext.isEmpty

    if (!hasMeaningfulWordChar(cleanToken) && !hasMeaningfulWordChar(cleanPrev) && !hasPersonalCandidates) {
      return emptyList()
    }

    val normalizedLangId = LanguageManager.normalizeLanguageId(languageId)
    val cacheKey =
      if (!hasPersonalCandidates) {
        SuggestionCacheKey(
          languageId = normalizedLangId,
          cleanToken = cleanToken,
          cleanPrev = cleanPrev,
          hasDictManager = dictionaryManager != null,
          personalGeneration = 0L,
          personalContextKey = "",
        )
      } else if (personalContext != null && personalContext.generation > 0L) {
        SuggestionCacheKey(
          languageId = normalizedLangId,
          cleanToken = cleanToken,
          cleanPrev = cleanPrev,
          hasDictManager = dictionaryManager != null,
          personalGeneration = personalContext.generation,
          personalContextKey =
            personalContext.previousContextWords
              .takeLast(2)
              .joinToString(" ") { normalizeToken(it) },
        )
      } else {
        null
      }
    if (cacheKey != null) {
      synchronized(cacheLock) {
        suggestionCache[cacheKey]?.let { return it }
      }
    }

    val hasActiveToken = hasMeaningfulWordChar(cleanToken)
    val staticCandidates: List<String> =
      if (hasActiveToken) {
        when (normalizedLangId) {
          LanguageManager.ID_BANGLA_PROBHAT ->
            computeBengaliProbhatCompletions(cleanToken, dictionaryManager)
          LanguageManager.ID_BANGLISH ->
            computeBanglishCompletions(cleanToken, dictionaryManager)
          LanguageManager.ID_HINDI_HINGLISH ->
            computeHindiHinglishCompletions(cleanToken, dictionaryManager)
          else ->
            computeEnglishCompletions(cleanToken)
        }
      } else if (hasMeaningfulWordChar(cleanPrev)) {
        // Active token is empty after a space/word boundary -> Next-Word Prediction
        when (normalizedLangId) {
          LanguageManager.ID_BANGLA_PROBHAT ->
            computeBengaliNextWords(cleanPrev)
          LanguageManager.ID_BANGLISH ->
            computeBanglishNextWords(cleanPrev)
          LanguageManager.ID_HINDI_HINGLISH ->
            computeHindiHinglishNextWords(cleanPrev)
          else ->
            computeEnglishNextWords(cleanPrev)
        }
      } else {
        emptyList()
      }

    val mergedOrdered = ArrayList<String>(MAX_SUGGESTIONS)
    val seenCanonical = HashSet<String>(MAX_SUGGESTIONS * 2)

    fun tryAddCandidate(rawCandidate: String, formatWithActiveTokenCase: Boolean) {
      if (mergedOrdered.size >= MAX_SUGGESTIONS) return
      val trimmed = rawCandidate.trim()
      if (trimmed.isEmpty()) return
      val formatted =
        if (formatWithActiveTokenCase && hasActiveToken) {
          applyTypedCaseStyle(cleanToken, trimmed)
        } else {
          trimmed
        }
      val canonicalKey = normalizeToken(formatted)
      if (canonicalKey.isEmpty() || !seenCanonical.add(canonicalKey)) return
      mergedOrdered.add(formatted)
    }

    if (personalContext != null && !personalContext.isEmpty) {
      if (hasActiveToken) {
        val normalizedActive = normalizeToken(cleanToken)

        // 1. User-approved personal corrections for the active token (highest priority)
        for (correction in personalContext.approvedCorrections) {
          tryAddCandidate(correction.correctedToken, formatWithActiveTokenCase = true)
        }

        // 2. Unified Adaptive Ranking of contextual phrase completions & personal vocabulary
        if (mergedOrdered.size < MAX_SUGGESTIONS) {
          val phraseByCanonical =
            LinkedHashMap<String, com.example.learning.engine.PersonalRankedPhrasePrediction>()
          for (phrasePred in personalContext.contextualPhrasePredictions) {
            val normNext = normalizeToken(phrasePred.nextWord)
            if (normNext.isNotEmpty() && normNext.startsWith(normalizedActive)) {
              val existing = phraseByCanonical[normNext]
              if (existing == null || phrasePred.score > existing.score) {
                phraseByCanonical[normNext] = phrasePred
              }
            }
          }

          val wordByCanonical =
            LinkedHashMap<String, com.example.learning.engine.PersonalRankedWord>()
          for (word in personalContext.personalWordCompletions) {
            val normWord = normalizeToken(word.normalizedWord)
            if (normWord.isNotEmpty() && normWord.startsWith(normalizedActive)) {
              val existing = wordByCanonical[normWord]
              if (existing == null || word.score > existing.score) {
                wordByCanonical[normWord] = word
              }
            }
          }

          val allCandidateKeys = LinkedHashSet<String>(phraseByCanonical.size + wordByCanonical.size)
          allCandidateKeys.addAll(phraseByCanonical.keys)
          allCandidateKeys.addAll(wordByCanonical.keys)

          data class AdaptivePersonalCandidate(
            val surfaceWord: String,
            val adaptiveScore: Double,
            val ngramOrder: Int,
            val acceptedCount: Int,
            val useCount: Int,
          )

          val rankedAdaptive = ArrayList<AdaptivePersonalCandidate>(allCandidateKeys.size)
          for (canonicalKey in allCandidateKeys) {
            val phrasePred = phraseByCanonical[canonicalKey]
            val wordPred = wordByCanonical[canonicalKey]
            val surfaceWord = phrasePred?.nextWord ?: wordPred?.normalizedWord ?: continue
            val adaptiveScore =
              com.example.learning.engine.PersonalLearningScoring.computeAdaptiveCandidateScore(
                phrasePrediction = phrasePred,
                wordCompletion = wordPred,
              )
            rankedAdaptive.add(
              AdaptivePersonalCandidate(
                surfaceWord = surfaceWord,
                adaptiveScore = adaptiveScore,
                ngramOrder = phrasePred?.ngramOrder ?: 0,
                acceptedCount = wordPred?.acceptedCount ?: 0,
                useCount = maxOf(phrasePred?.useCount ?: 0, wordPred?.useCount ?: 0),
              )
            )
          }

          rankedAdaptive.sortWith(
            compareByDescending<AdaptivePersonalCandidate> { it.adaptiveScore }
              .thenByDescending { it.ngramOrder }
              .thenByDescending { it.acceptedCount }
              .thenByDescending { it.useCount }
          )

          for (candidate in rankedAdaptive) {
            tryAddCandidate(candidate.surfaceWord, formatWithActiveTokenCase = true)
          }
        }
      } else {
        // Next-word contextual phrase predictions (3-word trigrams prioritized over 2-word bigrams)
        for (phrasePred in personalContext.contextualPhrasePredictions) {
          tryAddCandidate(phrasePred.nextWord, formatWithActiveTokenCase = false)
        }
      }
    }

    // 3. Fill remaining slots with static SmartSuggestionEngine candidates
    for (candidate in staticCandidates) {
      tryAddCandidate(candidate, formatWithActiveTokenCase = false)
    }

    val isNextWord = !hasActiveToken
    val computed =
      mergedOrdered.mapIndexed { index, word ->
        SmartSuggestionCandidate(
          text = word,
          isPrimary = index == 0,
          isNextWordPrediction = isNextWord,
          score = 100 - (index * 15),
        )
      }

    if (cacheKey != null) {
      synchronized(cacheLock) {
        suggestionCache[cacheKey] = computed
      }
    }
    return computed
  }

  private fun applyTypedCaseStyle(referenceToken: String, candidate: String): String {
    val firstChar = referenceToken.firstOrNull() ?: return candidate
    if (!firstChar.isLetter()) return candidate
    val isAllCaps =
      referenceToken.length > 1 &&
        referenceToken.any { it.isLetter() } &&
        referenceToken.all { !it.isLetter() || it.isUpperCase() }
    val isCapitalized = firstChar.isUpperCase()
    return when {
      isAllCaps -> candidate.uppercase(Locale.ROOT)
      isCapitalized ->
        candidate.replaceFirstChar {
          if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
        }
      else -> candidate
    }
  }

  private fun normalizeTokenPreservingCase(raw: String): String {
    if (raw.isBlank()) return ""
    val trimmed = raw.trim()
    if (isPureAscii(trimmed)) return trimmed
    val nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC)
    if (!nfc.contains('\u09BC')) return nfc
    return nfc
      .replace("\u09AF\u09BC", "\u09DF")
      .replace("\u09A1\u09BC", "\u09DC")
      .replace("\u09A2\u09BC", "\u09DD")
  }

  // ===========================================================================
  // 1. ENGLISH (en_US) — Word Completion, Spelling Correction & Next-Word
  // ===========================================================================

  private fun computeEnglishCompletions(token: String): List<String> {
    val index = englishIndex
    val lower = token.lowercase(Locale.ROOT)
    val isCapitalized = token.firstOrNull()?.isUpperCase() == true
    val isAllCaps = token.length > 1 && token.all { !it.isLetter() || it.isUpperCase() }
    val results = LinkedHashSet<String>(4)

    fun applyCase(word: String): String {
      return when {
        isAllCaps -> word.uppercase(Locale.ROOT)
        isCapitalized ->
          word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
        else -> word
      }
    }

    // 1. Exact typo correction (O(1))
    englishTypoCorrections[lower]?.let { corrected ->
      results.add(applyCase(corrected))
    }

    // 2. Prefix completion from first-char bucketed lexicon
    val firstChar = lower.firstOrNull()
    val firstCharBucket = if (firstChar != null) index.byFirstChar[firstChar] else null
    if (firstCharBucket != null) {
      for (word in firstCharBucket) {
        if (word.startsWith(lower)) {
          results.add(applyCase(word))
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    // 3. Edit-distance 1 spelling correction fallback (length-bucketed)
    if (results.size < MAX_SUGGESTIONS && lower.length >= 2) {
      val len = lower.length
      for (targetLen in (len - 1)..(len + 1)) {
        val bucket = index.byLength[targetLen] ?: continue
        for (word in bucket) {
          if (isEditDistanceAtMostOne(lower, word)) {
            results.add(applyCase(word))
            if (results.size >= MAX_SUGGESTIONS) break
          }
        }
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    // 4. Always keep the literal typed word available if not already present
    if (results.size < MAX_SUGGESTIONS) {
      results.add(token)
    }

    // 5. Fill remaining slots with same-first-letter high-frequency completions
    if (results.size < MAX_SUGGESTIONS && firstCharBucket != null) {
      for (word in firstCharBucket) {
        results.add(applyCase(word))
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  private fun computeEnglishNextWords(previousWord: String): List<String> {
    val lower = previousWord.lowercase(Locale.ROOT)
    val predicted = englishNextWordMap[lower]
    if (!predicted.isNullOrEmpty()) {
      return predicted.take(MAX_SUGGESTIONS)
    }
    return listOf("the", "to", "and")
  }

  // ===========================================================================
  // 2. BENGALI PROBHAT (bn_PROBHAT) — Pre-Normalized Indexed Lookups
  // ===========================================================================

  private fun computeBengaliProbhatCompletions(
    token: String,
    dictionaryManager: DictionaryManager?,
  ): List<String> {
    val index = bengaliIndex
    val normalized = normalizeToken(token)
    val results = LinkedHashSet<String>(4)
    val endsWithDanglingHasanta = normalized.endsWith('\u09CD') && normalized.length >= 2
    val baseWithoutTrailingHasanta =
      if (endsWithDanglingHasanta) normalized.dropLast(1) else normalized

    // 1. Check DictionaryManager verified fast lookup (exact + alternative spelling + phonetic)
    dictionaryManager?.findVerifiedWordFast(
      languageId = "bn",
      rawWord = normalized,
      allowAlternativeSpelling = true,
      allowPhoneticFallback = true,
    )?.let { verified ->
      results.add(verified.targetOutput)
    }

    // 2. O(1) exact & alternative spelling matches
    index.exactMap[normalized]?.let { matches ->
      for (word in matches) {
        results.add(word)
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    val firstChar = normalized.firstOrNull()
    val firstCharEntries = if (firstChar != null) index.byFirstChar[firstChar] else null

    // 3. Bucketed prefix matches from StandardBengaliDatasetProvider
    if (results.size < MAX_SUGGESTIONS && firstCharEntries != null) {
      for (entry in firstCharEntries) {
        if (entry.normWord.startsWith(normalized) ||
          entry.normNative.startsWith(normalized) ||
          (entry.normAlt.isNotEmpty() && entry.normAlt.startsWith(normalized))
        ) {
          results.add(entry.targetOutput)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    // 4. Bucketed prefix matches from supplemental Bengali যুক্তাক্ষর (conjunct) & common lexicon
    val conjunctBucket = if (firstChar != null) index.conjunctsByFirstChar[firstChar] else null
    if (results.size < MAX_SUGGESTIONS && conjunctBucket != null) {
      for (item in conjunctBucket) {
        if (item.normWord.startsWith(normalized)) {
          results.add(item.word)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    // 5. Conjunct suggestions when typing base consonant or dangling Hasanta (্)
    if (results.size < MAX_SUGGESTIONS) {
      val conjunctPrefix = if (endsWithDanglingHasanta) normalized else "$normalized\u09CD"
      if (conjunctBucket != null) {
        for (item in conjunctBucket) {
          if (item.normWord.startsWith(conjunctPrefix)) {
            results.add(item.word)
            if (results.size >= MAX_SUGGESTIONS) break
          }
        }
      }
      if (endsWithDanglingHasanta && results.size < MAX_SUGGESTIONS && baseWithoutTrailingHasanta.isNotEmpty()) {
        val baseBucket = index.byFirstChar[baseWithoutTrailingHasanta[0]]
        if (baseBucket != null) {
          for (entry in baseBucket) {
            if (entry.normWord.startsWith(baseWithoutTrailingHasanta)) {
              results.add(entry.targetOutput)
              if (results.size >= MAX_SUGGESTIONS) break
            }
          }
        }
      }
    }

    // 6. Length-bucketed edit-distance 1 Bengali spelling correction fallback
    if (results.size < MAX_SUGGESTIONS && baseWithoutTrailingHasanta.length >= 2) {
      val len = baseWithoutTrailingHasanta.length
      for (targetLen in (len - 1)..(len + 1)) {
        val bucket = index.byLength[targetLen] ?: continue
        for (entry in bucket) {
          if (isEditDistanceAtMostOne(baseWithoutTrailingHasanta, entry.normWord)) {
            results.add(entry.targetOutput)
            if (results.size >= MAX_SUGGESTIONS) break
          }
        }
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    // 7. O(1) anchor-based phrase completion
    if (results.size < MAX_SUGGESTIONS) {
      index.twoWordPhrasesByAnchor[normalized]?.forEach { twoWord ->
        results.add(twoWord)
      }
    }

    // 8. Include literal typed token if it does not end with a dangling hasanta
    if (results.size < MAX_SUGGESTIONS && !endsWithDanglingHasanta) {
      results.add(token)
    }

    // 9. Fill any remaining slot up to 3 with same-first-char or high-frequency Bengali words
    if (results.size < MAX_SUGGESTIONS && baseWithoutTrailingHasanta.isNotEmpty()) {
      val baseFirst = baseWithoutTrailingHasanta[0]
      index.byTargetFirstChar[baseFirst]?.let { words ->
        for (word in words) {
          results.add(word)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
      if (results.size < MAX_SUGGESTIONS) {
        for (entry in index.entries) {
          results.add(entry.targetOutput)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  private fun computeBengaliNextWords(previousWord: String): List<String> {
    val index = bengaliIndex
    val normalized = normalizeToken(previousWord)
    val results = LinkedHashSet<String>(4)

    index.nextWordIndex[normalized]?.let { predicted ->
      for (word in predicted) {
        results.add(word)
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    if (results.size < MAX_SUGGESTIONS) {
      for (entry in index.entries) {
        if (entry.normWord != normalized) {
          results.add(entry.targetOutput)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  // ===========================================================================
  // 3. BANGLISH (bn_BANGLISH) — Pre-Normalized Indexed Lookups
  // ===========================================================================

  private fun computeBanglishCompletions(
    token: String,
    dictionaryManager: DictionaryManager?,
  ): List<String> {
    val index = banglishIndex
    val normalized = normalizeToken(token)
    val results = LinkedHashSet<String>(4)

    // 1. Check DictionaryManager verified fast lookup (exact + alternative spelling + phonetic)
    dictionaryManager?.findVerifiedWordFast(
      languageId = "banglish",
      rawWord = normalized,
      allowAlternativeSpelling = true,
      allowPhoneticFallback = true,
    )?.let { verified ->
      results.add(verified.targetOutput)
    }

    // 2. O(1) exact match
    index.exactMap[normalized]?.let { matches ->
      for (word in matches) {
        results.add(word)
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    // 3. First-char bucketed prefix completion
    val firstChar = normalized.firstOrNull()
    val firstCharEntries = if (firstChar != null) index.byFirstChar[firstChar] else null
    if (results.size < MAX_SUGGESTIONS && firstCharEntries != null) {
      for (entry in firstCharEntries) {
        if (entry.romanLower.startsWith(normalized) ||
          entry.phoneticLower.startsWith(normalized) ||
          entry.normWord.startsWith(normalized) ||
          (entry.normAlt.isNotEmpty() && entry.normAlt.startsWith(normalized))
        ) {
          results.add(entry.targetOutput)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    // 4. Length-bucketed edit-distance 1 spelling correction fallback
    if (results.size < MAX_SUGGESTIONS && normalized.length >= 2) {
      val len = normalized.length
      for (targetLen in (len - 1)..(len + 1)) {
        val bucket = index.byRomanLength[targetLen] ?: continue
        for (entry in bucket) {
          if (isEditDistanceAtMostOne(normalized, entry.romanLower)) {
            results.add(entry.targetOutput)
            if (results.size >= MAX_SUGGESTIONS) break
          }
        }
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    if (results.size < MAX_SUGGESTIONS) {
      results.add(token)
    }

    // 5. Fill remaining slots with same-first-letter Banglish words
    if (results.size < MAX_SUGGESTIONS && firstChar != null) {
      index.byRomanFirstChar[firstChar]?.let { words ->
        for (word in words) {
          results.add(word)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  private fun computeBanglishNextWords(previousWord: String): List<String> {
    val index = banglishIndex
    val normalized = normalizeToken(previousWord)
    val results = LinkedHashSet<String>(4)

    index.nextWordIndex[normalized]?.let { predicted ->
      for (word in predicted) {
        results.add(word)
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    if (results.size < MAX_SUGGESTIONS) {
      for (entry in index.entries) {
        if (entry.romanLower != normalized) {
          results.add(entry.targetOutput)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  // ===========================================================================
  // 4. HINDI / HINGLISH (hi_HINGLISH) — Pre-Normalized Indexed Lookups
  // ===========================================================================

  private fun computeHindiHinglishCompletions(
    token: String,
    dictionaryManager: DictionaryManager?,
  ): List<String> {
    val index = hinglishIndex
    val normalized = normalizeToken(token)
    val results = LinkedHashSet<String>(4)
    val isAsciiRoman = normalized.all { it in 'a'..'z' || it in 'A'..'Z' || it == '\'' }

    if (isAsciiRoman) {
      // 1. O(1) exact matches in HindiHinglishDatasetProvider
      index.romanExactMap[normalized]?.let { matches ->
        for (entry in matches) {
          if (entry.nativeWord.isNotBlank()) {
            results.add(entry.nativeWord)
          }
          if (results.size < MAX_SUGGESTIONS && entry.targetOutput.isNotBlank()) {
            results.add(entry.targetOutput)
          }
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }

      // 2. Quick Devanagari prefix expansions for common Hinglish prefixes
      hindiRomanToDevanagariQuickMap[normalized]?.forEach { devCandidate ->
        results.add(devCandidate)
      }

      // 3. Live Devanagari transliteration from HindiPhoneticEngine
      val transliterated = HindiPhoneticEngine.transliterate(normalized)
      if (transliterated.isNotBlank()) {
        results.add(transliterated)
      }

      // 4. First-char bucketed prefix completions
      if (results.size < MAX_SUGGESTIONS) {
        val romanBucket = normalized.firstOrNull()?.let { index.byRomanFirstChar[it] }
        if (romanBucket != null) {
          for (entry in romanBucket) {
            if (entry.romanLower.startsWith(normalized) ||
              (entry.altLower.isNotEmpty() && entry.altLower.startsWith(normalized)) ||
              (entry.phonLower.isNotEmpty() && entry.phonLower.startsWith(normalized))
            ) {
              if (entry.nativeWord.isNotBlank()) results.add(entry.nativeWord)
              if (results.size < MAX_SUGGESTIONS && entry.targetOutput.isNotBlank()) {
                results.add(entry.targetOutput)
              }
              if (results.size >= MAX_SUGGESTIONS) break
            }
          }
        }
        if (results.size < MAX_SUGGESTIONS && transliterated.isNotBlank()) {
          val devBucket = index.byDevFirstChar[transliterated[0]]
          if (devBucket != null) {
            for (entry in devBucket) {
              if (entry.nativeWord.startsWith(transliterated)) {
                if (entry.nativeWord.isNotBlank()) results.add(entry.nativeWord)
                if (results.size < MAX_SUGGESTIONS && entry.targetOutput.isNotBlank()) {
                  results.add(entry.targetOutput)
                }
                if (results.size >= MAX_SUGGESTIONS) break
              }
            }
          }
        }
      }

      // 5. Check DictionaryManager verified fast lookup
      if (results.size < MAX_SUGGESTIONS) {
        dictionaryManager?.findVerifiedWordFast(
          languageId = "hinglish",
          rawWord = normalized,
          allowAlternativeSpelling = true,
          allowPhoneticFallback = true,
        )?.let { verified ->
          if (verified.nativeWord.isNotBlank()) {
            results.add(verified.nativeWord)
          } else {
            val dev = HindiPhoneticEngine.transliterate(verified.targetOutput)
            if (dev.isNotBlank()) results.add(dev)
          }
          if (results.size < MAX_SUGGESTIONS) {
            results.add(verified.targetOutput)
          }
        }
      }

      // 6. Length-bucketed edit-distance 1 fallback on Roman targetOutput
      if (results.size < MAX_SUGGESTIONS && normalized.length >= 2) {
        val len = normalized.length
        for (targetLen in (len - 1)..(len + 1)) {
          val bucket = index.byRomanLength[targetLen] ?: continue
          for (entry in bucket) {
            if (isEditDistanceAtMostOne(normalized, entry.romanLower)) {
              if (entry.nativeWord.isNotBlank()) results.add(entry.nativeWord)
              if (results.size < MAX_SUGGESTIONS) results.add(entry.targetOutput)
              if (results.size >= MAX_SUGGESTIONS) break
            }
          }
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }

      // 7. Include the Roman Hinglish spelling as a fallback choice
      if (results.size < MAX_SUGGESTIONS) {
        results.add(normalized)
      }
    } else {
      // Already in Devanagari script
      index.devExactMap[normalized]?.let { matches ->
        for (entry in matches) {
          results.add(entry.nativeWord)
          if (results.size < MAX_SUGGESTIONS && entry.targetOutput.isNotBlank()) {
            results.add(entry.targetOutput)
          }
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
      if (results.size < MAX_SUGGESTIONS) {
        val devBucket = normalized.firstOrNull()?.let { index.byDevFirstChar[it] }
        if (devBucket != null) {
          for (entry in devBucket) {
            if (entry.normNative.startsWith(normalized)) {
              results.add(entry.nativeWord)
              if (results.size >= MAX_SUGGESTIONS) break
            }
          }
        }
      }
      if (results.size < MAX_SUGGESTIONS) {
        for ((rawKey, normKey) in index.devNextWordKeys) {
          if (normKey.startsWith(normalized)) {
            results.add(rawKey)
            if (results.size >= MAX_SUGGESTIONS) break
          }
        }
      }
      if (results.size < MAX_SUGGESTIONS) {
        results.add(token)
      }
      if (results.size < MAX_SUGGESTIONS) {
        for (entry in index.entries) {
          results.add(entry.nativeWord)
          if (results.size >= MAX_SUGGESTIONS) break
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  private fun computeHindiHinglishNextWords(previousWord: String): List<String> {
    val index = hinglishIndex
    val normalized = normalizeToken(previousWord)
    val results = LinkedHashSet<String>(4)

    index.nextWordIndex[normalized]?.let { predicted ->
      for (word in predicted) {
        results.add(word)
        if (results.size >= MAX_SUGGESTIONS) break
      }
    }

    if (results.size < MAX_SUGGESTIONS) {
      for (fallback in DEFAULT_HINDI_FALLBACKS) {
        if (fallback != normalized) {
          results.add(fallback)
        }
      }
    }

    return results.take(MAX_SUGGESTIONS)
  }

  private val DEFAULT_HINDI_FALLBACKS = listOf("है", "हैं", "क्या")

  private fun isEditDistanceAtMostOne(a: String, b: String): Boolean {
    if (a == b) return true
    val lenA = a.length
    val lenB = b.length
    if (kotlin.math.abs(lenA - lenB) > 1) return false

    var i = 0
    var j = 0
    var edits = 0
    while (i < lenA && j < lenB) {
      if (a[i] == b[j]) {
        i++
        j++
      } else {
        edits++
        if (edits > 1) return false
        if (lenA > lenB) {
          i++
        } else if (lenB > lenA) {
          j++
        } else {
          i++
          j++
        }
      }
    }
    if (i < lenA || j < lenB) {
      edits++
    }
    return edits <= 1
  }
}
