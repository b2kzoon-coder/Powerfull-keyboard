package com.example.voice

import com.example.voice.v3.DictionaryManager
import com.example.voice.v3.VoiceOutputFormatter
import java.util.Locale

/**
 * Intelligent local rule-based and Voice Model V3 dictionary-backed post-processor for Voice Typing.
 *
 * Runs entirely on-device with zero latency, zero cloud LLM API dependencies,
 * and zero network usage.
 *
 * Responsibilities:
 * 1. Voice Model V3 Verified Dictionary & Phrase Formatting:
 *    - Delegates verified phrase/word normalization and transliteration to [VoiceOutputFormatter]
 *    - Supports Standard & Conversational Bangla (`bn-BD` -> Bengali Unicode)
 *    - Supports Banglish (`bn-Latn` -> Roman Banglish with verified preferred spellings like `"bhalo"`)
 *    - Supports Chittagonian (`ctg` assist -> Roman Chittagonian)
 *    - Supports Hindi / Hinglish (`hi-IN` -> Devanagari or Roman Hinglish)
 * 2. Intelligent Punctuation:
 *    - Question detection for spoken Bengali, English, Banglish, Hindi/Hinglish, and Chittagonian (appends '?')
 *    - Clause boundary comma insertion before subordinate conjunctions
 *    - Declarative termination ('।' for native Bengali/Devanagari, '.' for English/Banglish/Roman scripts)
 * 3. Code-Switching Normalization:
 *    - Clean word boundaries and spacing between Bengali script and Latin words
 *    - Preserves English words during Banglish transliteration
 * 4. Punctuation Spacing & Deduplication:
 *    - Eliminates spaces before punctuation and ensures clean trailing spacing
 *    - Deduplicates repeated punctuation marks
 * 5. Auto-Capitalization:
 *    - Capitalizes start of sentences and post-terminator clauses in Latin scripts
 */
object VoicePostProcessor {

  // Bengali question interrogatives & particles (including conversational Bangladesh Bengali)
  private val BENGALI_INTERROGATIVES = setOf(
    "কি", "কী", "কেন", "ক্যান", "কোথায়", "কোথায়", "কই", "কখন", "কবে",
    "কিভাবে", "কীভাবে", "কেমনে", "কেমন", "কার", "কাকে", "কাদের", "কোন",
    "কোনটা", "কোনটি", "কোনখানে", "কিসে", "কিসের", "নাকি", "কিনা", "কত",
    "কয়", "কয়", "কয়টা", "কয়টা", "কয়টায়", "কয়টায়", "কে", "কারা",
    // Chittagonian Bengali-script interrogatives
    "কডে", "কোডে", "হডে", "হোডে", "কন্ডে", "হন্ডে", "কিয়েন", "কিয়ের", "কিল্লাই", "হিল্লাই", "হত্তে",
  )

  // Hindi Devanagari question interrogatives
  private val HINDI_DEVANAGARI_INTERROGATIVES = setOf(
    "क्या", "कैसे", "कैसा", "कैसी", "क्यों", "कब", "कहाँ", "कहां",
    "कौन", "किसका", "किसकी", "किसके", "किसको", "किधर", "कितना", "कितनी", "कितने",
  )

  // English question starters & auxiliary verbs
  private val ENGLISH_QUESTION_STARTERS = setOf(
    "what", "why", "when", "where", "who", "whom", "whose", "which", "how",
    "is", "are", "am", "was", "were", "do", "does", "did", "can", "could",
    "will", "would", "should", "shall", "may", "might", "have", "has", "had",
    "aren't", "isn't", "wasn't", "weren't", "don't", "doesn't", "didn't",
    "can't", "couldn't", "won't", "wouldn't", "shouldn't",
  )

  // Romanized Banglish & Roman Chittagonian question markers
  private val BANGLISH_INTERROGATIVES = setOf(
    "ki", "kemon", "kemne", "kothay", "koi", "keno", "kokhon", "kobe",
    "kivabe", "kar", "konta", "kise", "kiser", "naki",
    // Roman Chittagonian interrogatives
    "kode", "hode", "konde", "honde", "kiyen", "kiyer", "killai", "hillai", "hotte", "keyan", "kiyoba",
  )

  // Romanized Hinglish question markers
  private val HINGLISH_INTERROGATIVES = setOf(
    "kya", "kaise", "kaisa", "kaisi", "kyun", "kyon", "kab", "kahan", "kahaan",
    "kaun", "kiska", "kiski", "kiske", "kisko", "kidhar", "kitna", "kitni", "kitne",
  )

  // Bengali subordinate conjunctions that introduce clauses
  private val BENGALI_CONJUNCTIONS = listOf(
    "কিন্তু", "কারণ", "তবে", "সুতরাং", "যদিও", "তাহলে", "যাতে", "নইলে",
  )

  // English conjunctions that introduce clauses
  private val ENGLISH_CONJUNCTIONS = listOf(
    "but", "however", "although", "whereas", "because", "kintu", "karon",
  )

  private val RE_MULTIPLE_SPACES = Regex("[ \\t]+")
  private val RE_WHITESPACE_OR_COMMA = Regex("[\\s,]+")
  private val RE_EVAL_TOKEN_SPLIT = Regex("[\\s.,!?:;|।॥]+")
  private val RE_SPACE_BEFORE_PUNCT = Regex("\\s+([.,!?:;|।॥])")
  private val RE_MISSING_SPACE_AFTER_PUNCT = Regex("([.,!?:;|।॥])(?=[^\\s.,!?:;|।॥\\d])")
  private val RE_DUPLICATE_PUNCT = Regex("([.,!?:;|।॥])\\1+")
  private val RE_DUPLICATE_BENGALI_KAR = Regex("([\\u09BE-\\u09CC\\u09D7])\\1+")
  private val RE_BN_EN_BOUNDARY_1 = Regex("([\\u0980-\\u09FF])([a-zA-Z])")
  private val RE_BN_EN_BOUNDARY_2 = Regex("([a-zA-Z])([\\u0980-\\u09FF])")
  private val RE_HI_EN_BOUNDARY_1 = Regex("([\\u0900-\\u097F])([a-zA-Z])")
  private val RE_HI_EN_BOUNDARY_2 = Regex("([a-zA-Z])([\\u0900-\\u097F])")

  private val BENGALI_CONJUNCTION_PATTERNS: List<Pair<String, Regex>> =
    BENGALI_CONJUNCTIONS.map { conj -> conj to Regex("(?<=[^,?!|।\\s])\\s+($conj)\\b") }

  private val ENGLISH_CONJUNCTION_PATTERNS: List<Pair<String, Regex>> =
    ENGLISH_CONJUNCTIONS.map { conj ->
      conj to Regex("(?<=[^,?!.\\s])\\s+($conj)\\b", RegexOption.IGNORE_CASE)
    }

  /**
   * Main entry point to post-process recognized text.
   *
   * @param rawText Raw text string from speech recognizer.
   * @param language Active VoiceLanguage.
   * @param isFinal True if this is the final speech result, false for streaming partials.
   * @param autoPunctuate If true, appends terminal punctuation and clause commas.
   */
  fun process(
    rawText: String,
    language: VoiceLanguage,
    isFinal: Boolean = false,
    autoPunctuate: Boolean = false,
  ): String {
    return processWithV3(
      rawText = rawText,
      language = language,
      isFinal = isFinal,
      autoPunctuate = autoPunctuate,
      dictionaryManager = null,
      chittagonianAssist = false,
      romanHinglishOutput = true,
      acousticConfidence = 1.0f,
    )
  }

  /**
   * Extended Voice Model V3 entry point supporting optional [dictionaryManager],
   * [chittagonianAssist] (Roman Chittagonian output), [romanHinglishOutput] (Roman Hinglish output),
   * and [acousticConfidence] gating.
   */
  fun processWithV3(
    rawText: String,
    language: VoiceLanguage,
    isFinal: Boolean = false,
    autoPunctuate: Boolean = false,
    dictionaryManager: DictionaryManager? = null,
    chittagonianAssist: Boolean = false,
    romanHinglishOutput: Boolean = true,
    acousticConfidence: Float = 1.0f,
  ): String {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) return ""

    return VoiceOutputFormatter.format(
      rawText = trimmed,
      language = language,
      isFinal = isFinal,
      autoPunctuate = autoPunctuate,
      dictionaryManager = dictionaryManager,
      chittagonianAssist = chittagonianAssist,
      romanHinglishOutput = romanHinglishOutput,
      acousticConfidence = acousticConfidence,
    )
  }

  /**
   * Applies conservative, non-destructive Bengali Unicode normalization:
   * - Composes decomposed nukta pairs (ড+় -> ড়, ঢ+় -> ঢ়, য+় -> য়)
   * - Composes split two-part vowel signs (ে+া -> ো, ে+ৗ -> ৌ)
   * - Removes stray dotted circles (\u25CC) and zero-width spaces (\u200B, \uFEFF) while preserving ZWNJ/ZWJ
   * - Collapses accidental duplicated consecutive dependent vowel signs (কার)
   * Never alters lexical choice or replaces words.
   */
  fun normalizeBengaliUnicode(text: String): String {
    if (text.isEmpty()) return text
    // Zero-allocation fast path when text has no removable chars, decomposed pairs, or duplicate kars
    var needsNormalization = false
    var prevKar = '\u0000'
    for (i in text.indices) {
      val c = text[i]
      if (
        c == '\u25CC' ||
          c == '\u200B' ||
          c == '\uFEFF' ||
          c == '\u09BC' ||
          c == '\u09C7'
      ) {
        needsNormalization = true
        break
      }
      val isKar = (c in '\u09BE'..'\u09CC') || c == '\u09D7'
      if (isKar && c == prevKar) {
        needsNormalization = true
        break
      }
      prevKar = if (isKar) c else '\u0000'
    }
    if (!needsNormalization) return text

    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
      val c = text[i]
      if (c == '\u25CC' || c == '\u200B' || c == '\uFEFF') {
        i++
        continue
      }
      if (i + 1 < text.length) {
        val next = text[i + 1]
        if (next == '\u09BC') {
          when (c) {
            '\u09A1' -> {
              sb.append('\u09DC') // ড়
              i += 2
              continue
            }
            '\u09A2' -> {
              sb.append('\u09DD') // ঢ়
              i += 2
              continue
            }
            '\u09AF' -> {
              sb.append('\u09DF') // য়
              i += 2
              continue
            }
          }
        } else if (c == '\u09C7') {
          if (next == '\u09BE') {
            sb.append('\u09CB') // ো
            i += 2
            continue
          } else if (next == '\u09D7') {
            sb.append('\u09CC') // ৌ
            i += 2
            continue
          }
        }
      }
      sb.append(c)
      i++
    }
    val composed = sb.toString()
    return if (containsBengali(composed)) {
      RE_DUPLICATE_BENGALI_KAR.replace(composed, "$1")
    } else {
      composed
    }
  }

  /**
   * Ensures clean word boundaries when the speaker code-switches between Bengali/Hindi and English.
   * e.g., "আমিofficeযাচ্ছি" -> "আমি office যাচ্ছি", "मैंofficeजा रहा हूँ" -> "मैं office जा रहा हूँ"
   */
  fun normalizeCodeSwitching(text: String): String {
    if (text.isEmpty()) return text
    var res = text
    if (containsBengali(res)) {
      res = RE_BN_EN_BOUNDARY_1.replace(res, "$1 $2")
      res = RE_BN_EN_BOUNDARY_2.replace(res, "$1 $2")
    }
    if (containsDevanagari(res)) {
      res = RE_HI_EN_BOUNDARY_1.replace(res, "$1 $2")
      res = RE_HI_EN_BOUNDARY_2.replace(res, "$1 $2")
    }
    return if (res.contains("  ") || res.contains('\t')) {
      RE_MULTIPLE_SPACES.replace(res, " ")
    } else {
      res
    }
  }

  /**
   * Fixes spacing around punctuation and removes duplicate punctuation marks.
   */
  fun normalizePunctuationSpacing(text: String): String {
    if (text.isEmpty()) return text
    var res = RE_SPACE_BEFORE_PUNCT.replace(text, "$1")
    res = RE_DUPLICATE_PUNCT.replace(res, "$1")
    res = RE_MISSING_SPACE_AFTER_PUNCT.replace(res, "$1 ")
    return res
  }

  /**
   * Applies rule-based intelligent punctuation based on speech intent:
   * - Clause commas before conjunctions (কিন্তু, কারণ, but, however)
   * - Interrogative question marks ('?')
   * - Declarative statement terminators ('।' for native Bengali, '.' for Latin/Banglish/Roman Hindi)
   */
  fun applyIntelligentPunctuation(text: String, language: VoiceLanguage): String {
    if (text.isEmpty()) return text
    var res = text

    // 1. Mid-sentence clause commas
    res = insertClauseCommas(res)

    // 2. Terminal punctuation
    val lastChar = res.last()
    if (lastChar == '?' || lastChar == '!' || lastChar == '.' || lastChar == '।' || lastChar == '॥') {
      return res
    }

    val isQuestion = detectQuestionIntent(res, language)
    return if (isQuestion) {
      "$res?"
    } else {
      val usesBengaliDanda =
        !language.isBanglishOutput &&
          !language.tag.startsWith("hi", ignoreCase = true) &&
          (containsBengali(res) || language.tag.startsWith("bn"))
      if (usesBengaliDanda && containsBengali(res)) {
        "$res।"
      } else {
        "$res."
      }
    }
  }

  /**
   * Inserts commas before conjunctions when separating clauses.
   */
  private fun insertClauseCommas(text: String): String {
    var res = text

    // Bengali conjunctions (precompiled; skipped completely for non-Bengali text)
    if (containsBengali(res)) {
      for ((conj, pattern) in BENGALI_CONJUNCTION_PATTERNS) {
        if (res.contains(conj)) {
          res = pattern.replace(res, ", $1")
        }
      }
    }

    // English & Banglish conjunctions (precompiled; quick substring guard before regex)
    for ((conj, pattern) in ENGLISH_CONJUNCTION_PATTERNS) {
      if (res.contains(conj, ignoreCase = true)) {
        res = pattern.replace(res, ", $1")
      }
    }

    return res
  }

  /**
   * Detects whether an utterance has question/interrogative intent across Bengali, English,
   * Banglish, Chittagonian, and Hindi/Hinglish.
   */
  fun detectQuestionIntent(text: String, language: VoiceLanguage): Boolean {
    val clean = text.trim()
    if (clean.isEmpty()) return false

    val hasBn = containsBengali(clean)
    val hasHi = containsDevanagari(clean)

    // Split once for Indic script checks when needed
    if (hasBn || hasHi) {
      val words = clean.split(RE_WHITESPACE_OR_COMMA)
      if (hasBn) {
        var lastNonBlank = ""
        for (w in words) {
          if (w.isBlank()) continue
          lastNonBlank = w
          val normalizedWord = w.trim('?', '!', '.', '।', ',')
          if (BENGALI_INTERROGATIVES.contains(normalizedWord)) {
            return true
          }
        }
        if (lastNonBlank.endsWith("নাকি")) {
          return true
        }
      }
      if (hasHi) {
        for (w in words) {
          if (w.isBlank()) continue
          val normalizedWord = w.trim('?', '!', '.', '।', ',')
          if (HINDI_DEVANAGARI_INTERROGATIVES.contains(normalizedWord)) {
            return true
          }
        }
      }
    }

    // Check English / Banglish / Hinglish / Chittagonian Roman question markers
    val lower = clean.lowercase(Locale.ROOT)
    val latinWords = lower.split(RE_WHITESPACE_OR_COMMA).filter { it.isNotBlank() }
    if (latinWords.isNotEmpty()) {
      val firstWord = latinWords.first().trim('?', '!', '.', ',')
      if (ENGLISH_QUESTION_STARTERS.contains(firstWord)) {
        return true
      }
      if (language.isBanglishOutput || language.tag.startsWith("bn")) {
        for (w in latinWords) {
          val normalizedWord = w.trim('?', '!', '.', ',')
          if (BANGLISH_INTERROGATIVES.contains(normalizedWord)) {
            return true
          }
        }
      }
      if (language.tag.startsWith("hi")) {
        for (w in latinWords) {
          val normalizedWord = w.trim('?', '!', '.', ',')
          if (HINGLISH_INTERROGATIVES.contains(normalizedWord)) {
            return true
          }
        }
      }
      // Question tags at the end of English utterances
      if (
        lower.endsWith("right") ||
          lower.endsWith("isn't it") ||
          lower.endsWith("aren't you") ||
          lower.endsWith("don't you") ||
          lower.endsWith("won't you")
      ) {
        return true
      }
    }

    return false
  }

  /**
   * Capitalizes first character of the text and following sentence terminators (. ? !).
   */
  fun applyAutoCapitalization(text: String): String {
    if (text.isEmpty()) return text
    val chars = text.toCharArray()
    var capitalizeNext = true

    for (i in chars.indices) {
      val c = chars[i]
      if (c.isLetter() && capitalizeNext) {
        chars[i] = c.uppercaseChar()
        capitalizeNext = false
      } else if (c == '.' || c == '?' || c == '!' || c == '\n') {
        capitalizeNext = true
      } else if (!c.isWhitespace() && c != '"' && c != '\'') {
        capitalizeNext = false
      }
    }

    return String(chars)
  }

  /**
   * Computes Word Error Rate (WER) between a reference transcript and a recognized hypothesis.
   * Strips terminal punctuation for fair lexical comparison and normalizes Bengali Unicode.
   */
  fun calculateWordErrorRate(reference: String, hypothesis: String): Double {
    val refWords = tokenizeForEvaluation(reference)
    val hypWords = tokenizeForEvaluation(hypothesis)
    if (refWords.isEmpty()) return if (hypWords.isEmpty()) 0.0 else 1.0
    val distance = levenshteinDistance(refWords, hypWords)
    return distance.toDouble() / refWords.size.toDouble()
  }

  /**
   * Computes Character Error Rate (CER) between a reference transcript and a recognized hypothesis.
   */
  fun calculateCharacterErrorRate(reference: String, hypothesis: String): Double {
    val normRef = normalizeBengaliUnicode(reference.trim()).replace(RE_MULTIPLE_SPACES, " ")
    val normHyp = normalizeBengaliUnicode(hypothesis.trim()).replace(RE_MULTIPLE_SPACES, " ")
    if (normRef.isEmpty()) return if (normHyp.isEmpty()) 0.0 else 1.0
    val refChars = normRef.map { it.toString() }
    val hypChars = normHyp.map { it.toString() }
    val distance = levenshteinDistance(refChars, hypChars)
    return distance.toDouble() / refChars.size.toDouble()
  }

  private fun tokenizeForEvaluation(text: String): List<String> {
    val normalized = normalizeBengaliUnicode(text.trim())
    return normalized
      .split(RE_EVAL_TOKEN_SPLIT)
      .map { it.trim() }
      .filter { it.isNotEmpty() }
  }

  private fun <T> levenshteinDistance(a: List<T>, b: List<T>): Int {
    val m = a.size
    val n = b.size
    val dp = IntArray(n + 1) { it }
    for (i in 1..m) {
      var prev = dp[0]
      dp[0] = i
      for (j in 1..n) {
        val temp = dp[j]
        val cost = if (a[i - 1] == b[j - 1]) 0 else 1
        dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
        prev = temp
      }
    }
    return dp[n]
  }

  internal fun containsBengali(text: String): Boolean {
    for (ch in text) {
      if (ch.code in 0x0980..0x09FF) return true
    }
    return false
  }

  internal fun containsDevanagari(text: String): Boolean {
    for (ch in text) {
      if (ch.code in 0x0900..0x097F) return true
    }
    return false
  }
}
