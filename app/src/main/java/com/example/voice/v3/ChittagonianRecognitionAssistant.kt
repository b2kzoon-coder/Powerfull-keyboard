package com.example.voice.v3

import androidx.compose.runtime.Immutable
import com.example.voice.VoicePostProcessor
import com.example.voice.v3.dataset.ChittagonianDatasetProvider
import java.util.Locale

/**
 * Result of evaluating and formatting an utterance through [ChittagonianRecognitionAssistant].
 *
 * @property rawText Original ASR transcript.
 * @property unicodeOutput Authentic Chittagonian output in **Bengali Unicode** (never transliterated
 *   into Roman script and never translated into Standard Bengali).
 * @property isChittagonianDetected True if authentic verified Chittagonian markers or phrases were detected.
 * @property matchedPhraseCount Number of verified Chittagonian phrases matched.
 * @property matchedWordCount Number of verified Chittagonian words matched.
 * @property isQuestion True if Chittagonian interrogative markers or phrase flags indicate a question.
 * @property confidenceScore Combined acoustic + lexical confidence score in [0.0f..1.0f].
 */
@Immutable
data class ChittagonianRecognitionResult(
  val rawText: String,
  val unicodeOutput: String,
  val isChittagonianDetected: Boolean,
  val matchedPhraseCount: Int,
  val matchedWordCount: Int,
  val isQuestion: Boolean,
  val confidenceScore: Float,
) {
  /** Backward-compatible alias returning [unicodeOutput]. */
  val romanOutput: String
    get() = unicodeOutput
}

/**
 * Dedicated Voice Model V3 Chittagonian Recognition Assistant (`ctg` -> **Chittagonian in Bengali Unicode**).
 *
 * Since Android `SpeechRecognizer` does not provide a native Chittagonian locale, Chittagonian
 * speech is captured using the Bengali (`bn-BD`) ASR acoustic model and resolved using:
 * 1. N-best hypothesis evaluation across `SpeechRecognizer.RESULTS_RECOGNITION` and `CONFIDENCE_SCORES`.
 * 2. Authentic Chittagonian lexical marker detection (`আঁই`, `তুঁই`, `আঁর`, `আঁরে`, `আঁরার`, `অঁনে`,
 *    `কডে`, `যার`, `যাইয়ুম`, `যাইবু`, `গেইলি`, `আইয়্যুন`, `গরির`, `হুন`, `খাইয়ুম`, `খাইয়্যুম`,
 *    `চিনস`, `লগে`, `লই`, `ন`, `নি`, `বদ্দা`, `হতা`, `ঘরত`, `বাজারত`, `গম`, etc.) to strictly
 *    distinguish Chittagonian speech from Standard Bengali.
 * 3. Longest-match phrase recognition and word-level verification via [ChittagonianDatasetProvider]
 *   and [DictionaryManager] (`isVerified = true` only), including context-gated `alternativeSpelling`
 *   and `alternativePhrase` rescue for Bengali ASR approximations of Chittagonian speech.
 * 4. Strict **Bengali Unicode Chittagonian** output:
 *   - Never transliterates Chittagonian into Roman script.
 *   - Never translates or normalizes Chittagonian regional vocabulary into Standard Bengali.
 *   - Preserves Chittagonian pronouns, verbs, locative/ablative suffixes (`-ত`, `-ত্তুন`),
 *     pronunciation/spelling variants, and original ASR text whenever correction confidence is
 *     insufficient.
 */
object ChittagonianRecognitionAssistant {

  private const val PROFILE_ID = "ctg"
  private const val CONFIDENCE_MARGIN = 0.25f

  /**
   * Unmistakable Chittagonian-exclusive surface markers in Bengali Unicode that distinguish
   * Chittagonian speech from Standard Bengali (`bn-BD`).
   *
   * Note: Words shared identically with Standard Bengali (such as `তুই`, `ভাত`, `ঘর`, `আজ`, `কাল`)
   * are NOT in this exclusive marker set so ordinary Standard Bengali sentences are never
   * misclassified as Chittagonian.
   */
  private val EXCLUSIVE_CHITTAGONIAN_MARKERS: Set<String> =
    setOf(
      // Pronouns & possessives with chandrabindu or Chittagonian morphology
      "আঁই", "আঁর", "আঁরে", "আঁরা", "আঁরার",
      "তুঁই", "তোঁয়ার", "তোয়ার", "তোঁয়ারে", "তোয়ারে", "তোঁরা",
      "অঁনে", "অনে", "অঁনের", "অনের", "অঁনেরে", "অনেরে", "অঁনেরা", "অনেরা",
      "ইঁতে", "হিতে", "ইঁতার", "হিতার", "ইঁতারা", "হিতারা",
      // Interrogatives & pre-verbal negation
      "কডে", "কোডে", "হডে", "হোডে", "কন্ডে", "হন্ডে",
      "কিয়েন", "কিয়ের", "কিল্লাই", "হিল্লাই", "হত্তে", "হনদিন", "হনজন", "কেয়ান", "কিয়বা",
      "ন", "নঅ",
      // Chittagonian verb inflections
      "যার", "যাইয়ুম", "যাইবু", "যাইবান", "গেইলি", "গেইয়্যি", "গেইয়্যিল", "গিয়্যে",
      "আইয়্যুন", "আইয়্যুম", "আইয়্যিবু", "আইস্যে", "আইলি",
      "গরি", "গরির", "গরের", "গরস", "গরন", "গরিবু", "গরিয়ুম",
      "হুন", "হুনির", "হুনন", "হইয়্যি", "হইয়্যে", "হইবু",
      "খাইয়্যুম", "খাইয়ুম", "খাইলি", "খাইয়্যি", "খাইয়্যস", "খাইবান",
      "দিয়্যুম", "দিয়্যি", "লইয়্যুম", "লইয়্যি",
      "থাহির", "থাহস", "থাহি", "থাহন", "উডির", "ঘুমাইয়্যুম", "আঁডির", "দৌঁড়ির", "চাইর", "বোইয়্যুন",
      "চিনস", "চিনির", "আছস", "আছন", "দেহির", "ফরের",
      // Chittagonian nouns, locatives (-ত / -ত্তুন), postpositions & particles
      "হতা", "বদ্দা", "বইন", "পোয়া", "ফোয়া", "ফুয়ারে", "মাইয়া", "ফুয়া", "বেয়াইন", "হউর", "হউরি",
      "ঘরত", "বাজারত", "স্কুলত", "অফিসত", "দেশত", "শহরত", "রাস্তাত", "দোকানত", "দোহান", "দোহানত", "কামত",
      "ঘরত্তুন", "বাজারত্তুন", "শহরত্তুন", "মসজিদত", "হাসপাতালত",
      "এহন", "আজিয়া", "আইজ", "হাইল", "হাইল্যা", "বেইন্ন্যা", "মইধ্যান", "ব্যাঁইলে", "বেয়ানে", "রাইত", "দুয়োর",
      "ত্তুন", "লই", "লগে", "মিক্কে", "ভিতরত",
      "গম", "বুর", "ফরা", "হঁ", "ফানি", "টিঁয়া",
    )

  /**
   * Standard Bengali words that are also used as `alternativeSpelling` in Chittagonian seeds,
   * which MUST NOT be replaced in isolation unless the utterance already has verified
   * Chittagonian context and the replacement is a safe ASR phonetic rescue (not a lexical
   * translation from Standard Bengali).
   */
  private val SAFE_PHONETIC_RESCUE_PAIRS: Map<String, String> =
    mapOf(
      "আই" to "আঁই",
      "আরার" to "আঁরার",
      "আরে" to "আঁরে",
      "আরা" to "আঁরা",
      "তোয়ার" to "তোঁয়ার",
      "তোয়ারে" to "তোঁয়ারে",
      "অনে" to "অঁনে",
      "অনের" to "অঁনের",
      "অনেরে" to "অঁনেরে",
      "অনেরা" to "অঁনেরা",
      "ইতে" to "ইঁতে",
      "ইতার" to "ইঁতার",
      "ইতারা" to "ইঁতারা",
      "কোডে" to "কডে",
      "হোডে" to "হডে",
    )

  private val CHITTAGONIAN_QUESTION_MARKERS: Set<String> =
    setOf(
      "কডে", "কোডে", "হডে", "হোডে", "কন্ডে", "হন্ডে", "কিয়েন", "কিয়ের", "কিল্লাই", "হিল্লাই",
      "হন", "হত্তে", "হনদিন", "কন", "হনজন", "কেয়ান", "কিয়বা", "নি", "কি", "কী",
    )

  private val NORMALIZED_EXCLUSIVE_CHITTAGONIAN_MARKERS: Set<String> by lazy {
    EXCLUSIVE_CHITTAGONIAN_MARKERS.map { normalizeLookupKey(it) }.filter { it.isNotEmpty() }.toSet()
  }

  private val NORMALIZED_CHITTAGONIAN_QUESTION_MARKERS: Set<String> by lazy {
    CHITTAGONIAN_QUESTION_MARKERS.map { normalizeLookupKey(it) }.filter { it.isNotEmpty() }.toSet()
  }

  private val NORMALIZED_SAFE_PHONETIC_RESCUE_PAIRS: Map<String, String> by lazy {
    SAFE_PHONETIC_RESCUE_PAIRS.entries.associate { (k, v) -> normalizeLookupKey(k) to v }
  }

  internal fun isExclusiveChittagonianMarker(token: String): Boolean {
    val key = normalizeLookupKey(token)
    return key.isNotEmpty() && NORMALIZED_EXCLUSIVE_CHITTAGONIAN_MARKERS.contains(key)
  }

  internal fun isChittagonianQuestionMarker(token: String): Boolean {
    val key = normalizeLookupKey(token)
    return key.isNotEmpty() && NORMALIZED_CHITTAGONIAN_QUESTION_MARKERS.contains(key)
  }

  private fun lookupSafePhoneticRescue(token: String): String? {
    val key = normalizeLookupKey(token)
    return if (key.isNotEmpty()) NORMALIZED_SAFE_PHONETIC_RESCUE_PAIRS[key] else null
  }

  /**
   * Returns true if [text] contains authentic Chittagonian markers or matches a verified
   * Chittagonian phrase with distinct Chittagonian vocabulary.
   */
  fun containsChittagonianMarkers(
    text: String,
    dictionaryManager: DictionaryManager? = null,
  ): Boolean {
    if (text.isBlank()) return false
    val normalized = VoicePostProcessor.normalizeBengaliUnicode(text.trim())
    val tokens = tokenize(normalized)
    if (tokens.isEmpty()) return false

    for (token in tokens) {
      if (isExclusiveChittagonianMarker(token)) {
        return true
      }
    }

    // Also check if the full normalized utterance matches an exact verified Chittagonian phrase
    val normalizedSentence = tokens.joinToString(" ")
    val exactPhrase = lookupVerifiedPhrase(normalizedSentence, dictionaryManager, allowAlternative = false)
    return exactPhrase != null
  }

  /**
   * Evaluates N-best hypotheses from `SpeechRecognizer` and selects the hypothesis with the
   * strongest verified Chittagonian phrase + word coverage within the acoustic confidence margin.
   */
  fun selectBestChittagonianHypothesis(
    matches: List<String>,
    confidenceScores: FloatArray? = null,
    dictionaryManager: DictionaryManager? = null,
  ): String {
    val clean =
      matches
        .map { VoicePostProcessor.normalizeBengaliUnicode(it.trim()) }
        .filter { it.isNotBlank() }
    if (clean.isEmpty()) return ""
    if (clean.size == 1) return clean.first()

    val topConfidence = confidenceScores?.getOrNull(0) ?: -1f
    var bestCandidate = clean.first()
    var bestScore = scoreChittagonianCandidate(bestCandidate, topConfidence, isTopRank = true, dictionaryManager)

    for (idx in 1 until clean.size) {
      val candidate = clean[idx]
      val candConf = confidenceScores?.getOrNull(idx) ?: -1f
      val confAcceptable =
        topConfidence <= 0f || candConf <= 0f || candConf >= (topConfidence - CONFIDENCE_MARGIN)
      if (!confAcceptable) continue

      val score = scoreChittagonianCandidate(candidate, candConf, isTopRank = false, dictionaryManager)
      if (score > bestScore + 15) {
        bestScore = score
        bestCandidate = candidate
      }
    }

    return bestCandidate
  }

  internal fun scoreChittagonianCandidate(
    candidate: String,
    acousticConfidence: Float,
    isTopRank: Boolean,
    dictionaryManager: DictionaryManager?,
  ): Int {
    val tokens = tokenize(candidate)
    if (tokens.isEmpty()) return 0

    var score = if (isTopRank) 50 else 0
    if (acousticConfidence > 0f) {
      score += (acousticConfidence * 100f).toInt()
    }

    val normalizedSentence = tokens.joinToString(" ")

    // 1. Exact or embedded verified Chittagonian phrase bonus
    val exactFullPhrase = lookupVerifiedPhrase(normalizedSentence, dictionaryManager, allowAlternative = false)
    if (exactFullPhrase != null) {
      score += 480 + (exactFullPhrase.tokenCount * 65)
    } else {
      val altFullPhrase = lookupVerifiedPhrase(normalizedSentence, dictionaryManager, allowAlternative = true)
      if (altFullPhrase != null) {
        score += 360 + (altFullPhrase.tokenCount * 50)
      } else {
        val embeddedPhrases = matchVerifiedPhrases(tokens, dictionaryManager, allowAlternative = true)
        for (matched in embeddedPhrases) {
          score += 220 + (matched.phrase.tokenCount * 45)
        }
      }
    }

    // 2. Exclusive Chittagonian marker and verified word bonus
    for (token in tokens) {
      if (isExclusiveChittagonianMarker(token)) {
        score += 140
      }
      val exactWord = lookupVerifiedWord(token, dictionaryManager, allowAlternative = false)
      if (exactWord != null) {
        score += 85
      } else if (lookupVerifiedWord(token, dictionaryManager, allowAlternative = true) != null) {
        score += 35
      }
    }

    return score
  }

  /**
   * Formats a Bengali-script Chittagonian ASR transcript into authentic **Chittagonian in Bengali Unicode**
   * using verified Chittagonian phrases (`ChittagonianDatasetProvider.getVerifiedPhrases()`) and
   * verified Chittagonian words (`ChittagonianDatasetProvider.getVerifiedWords()`).
   *
   * Strict Guarantees:
   * - Never transliterates Chittagonian into Roman script.
   * - Never translates or normalizes Chittagonian into Standard Bengali.
   * - Preserves Chittagonian pronouns (`তুঁই`, `তুই`, `আঁই`, `আঁর`, `আঁরে`, `আঁরার`, `অঁনে`),
   *   verbs (`যাইবু`, `খাইয়ুম`, `খাইয়্যুম`, `চিনস`, `যার`, `গেইলি`), suffixes (`বাজারত`, `ঘরত`),
   *   and particles (`নি`, `ন`, `লগে`).
   * - Preserves original ASR text whenever correction confidence is insufficient (`!allowAlternativeMatching`).
   */
  fun formatToChittagonianUnicode(
    rawText: String,
    dictionaryManager: DictionaryManager? = null,
    allowAlternativeMatching: Boolean = true,
    autoPunctuate: Boolean = false,
  ): ChittagonianRecognitionResult {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) {
      return ChittagonianRecognitionResult(
        rawText = rawText,
        unicodeOutput = "",
        isChittagonianDetected = false,
        matchedPhraseCount = 0,
        matchedWordCount = 0,
        isQuestion = false,
        confidenceScore = 0f,
      )
    }

    val normalized = VoicePostProcessor.normalizeBengaliUnicode(trimmed)
    val explicitTerminalPunct = extractTerminalPunctuation(normalized)
    val hadQuestionMark = explicitTerminalPunct == '?'
    val hadExclamation = explicitTerminalPunct == '!'
    val tokens = tokenize(normalized)
    if (tokens.isEmpty()) {
      return ChittagonianRecognitionResult(
        rawText = rawText,
        unicodeOutput = normalized,
        isChittagonianDetected = false,
        matchedPhraseCount = 0,
        matchedWordCount = 0,
        isQuestion = hadQuestionMark,
        confidenceScore = 0f,
      )
    }

    val normalizedSentenceKey = tokens.joinToString(" ")
    val hasExclusiveCtgMarker = tokens.any { isExclusiveChittagonianMarker(it) }

    // 1. Check exact verified full-phrase match first (preserves authentic Chittagonian spelling & punctuation)
    val exactFullPhrase =
      lookupVerifiedPhrase(
        rawPhrase = normalizedSentenceKey,
        dictionaryManager = dictionaryManager,
        allowAlternative = false,
      )
    if (exactFullPhrase != null) {
      val question = hadQuestionMark || exactFullPhrase.isInterrogative || hasQuestionToken(tokens)
      val formatted =
        finalizeChittagonianUnicodeText(
          rawUnicode = exactFullPhrase.targetOutputPhrase,
          explicitTerminalPunct = explicitTerminalPunct,
          isQuestion = question,
          hadExclamation = hadExclamation,
          autoPunctuate = autoPunctuate,
        )
      return ChittagonianRecognitionResult(
        rawText = rawText,
        unicodeOutput = formatted,
        isChittagonianDetected = true,
        matchedPhraseCount = 1,
        matchedWordCount = tokens.size,
        isQuestion = question,
        confidenceScore = 0.99f,
      )
    }

    // 2. If confidence is sufficient (`allowAlternativeMatching`) and the utterance already contains
    //    Chittagonian markers (or is an ASR acoustic approximation of a verified Chittagonian phrase
    //    such as "তুই আরার লগে বাজারত যাইবু নি" or "অঁনে কডে যাচ্ছেন"), check verified alternative-phrase rescue.
    if (allowAlternativeMatching && hasExclusiveCtgMarker) {
      val altFullPhrase =
        lookupVerifiedPhrase(
          rawPhrase = normalizedSentenceKey,
          dictionaryManager = dictionaryManager,
          allowAlternative = true,
        )
      if (altFullPhrase != null) {
        val question = hadQuestionMark || altFullPhrase.isInterrogative || hasQuestionToken(tokens)
        val formatted =
          finalizeChittagonianUnicodeText(
            rawUnicode = altFullPhrase.targetOutputPhrase,
            explicitTerminalPunct = explicitTerminalPunct,
            isQuestion = question,
            hadExclamation = hadExclamation,
            autoPunctuate = autoPunctuate,
          )
        return ChittagonianRecognitionResult(
          rawText = rawText,
          unicodeOutput = formatted,
          isChittagonianDetected = true,
          matchedPhraseCount = 1,
          matchedWordCount = tokens.size,
          isQuestion = question,
          confidenceScore = 0.95f,
        )
      }
    }

    // 3. Low-confidence safety gate: if confidence is insufficient (`!allowAlternativeMatching`),
    //    preserve the original normalized Bengali Unicode ASR text without any speculative substitutions.
    if (!allowAlternativeMatching) {
      val exactPhraseCount =
        matchVerifiedPhrases(tokens, dictionaryManager, allowAlternative = false).size
      val exactWordCount =
        tokens.count { lookupVerifiedWord(it, dictionaryManager, allowAlternative = false) != null }
      val question = hadQuestionMark || hasQuestionToken(tokens)
      val formatted =
        finalizeChittagonianUnicodeText(
          rawUnicode = normalized,
          explicitTerminalPunct = explicitTerminalPunct,
          isQuestion = question,
          hadExclamation = hadExclamation,
          autoPunctuate = autoPunctuate,
        )
      return ChittagonianRecognitionResult(
        rawText = rawText,
        unicodeOutput = formatted,
        isChittagonianDetected = hasExclusiveCtgMarker || exactPhraseCount > 0,
        matchedPhraseCount = exactPhraseCount,
        matchedWordCount = exactWordCount,
        isQuestion = question,
        confidenceScore = 0.40f,
      )
    }

    // 4. Conservative longest-match phrase & context-gated word evaluation in Bengali Unicode
    var matchedPhrases = 0
    var matchedWords = 0
    var detectedQuestionFromPhrase = false
    val outputParts = ArrayList<String>(tokens.size)

    var index = 0
    while (index < tokens.size) {
      val maxWindow = minOf(6, tokens.size - index)
      var matchedPhraseEntity: DictionaryPhraseEntity? = null
      var matchedSpanLen = 0

      // Prefer exact verified multi-word Chittagonian phrases first
      for (spanLen in maxWindow downTo 2) {
        val candidateSpan = tokens.subList(index, index + spanLen).joinToString(" ")
        val exactPhrase =
          lookupVerifiedPhrase(
            rawPhrase = candidateSpan,
            dictionaryManager = dictionaryManager,
            allowAlternative = false,
          )
        if (exactPhrase != null) {
          matchedPhraseEntity = exactPhrase
          matchedSpanLen = spanLen
          break
        }
      }

      // Allow alternative-phrase rescue only if the span itself contains an exclusive Chittagonian marker
      if (matchedPhraseEntity == null && allowAlternativeMatching) {
        for (spanLen in maxWindow downTo 2) {
          val spanTokens = tokens.subList(index, index + spanLen)
          if (spanTokens.any { isExclusiveChittagonianMarker(it) }) {
            val candidateSpan = spanTokens.joinToString(" ")
            val altPhrase =
              lookupVerifiedPhrase(
                rawPhrase = candidateSpan,
                dictionaryManager = dictionaryManager,
                allowAlternative = true,
              )
            if (altPhrase != null) {
              matchedPhraseEntity = altPhrase
              matchedSpanLen = spanLen
              break
            }
          }
        }
      }

      if (matchedPhraseEntity != null && matchedSpanLen >= 2) {
        outputParts.add(matchedPhraseEntity.targetOutputPhrase)
        matchedPhrases++
        matchedWords += matchedSpanLen
        if (matchedPhraseEntity.isInterrogative) {
          detectedQuestionFromPhrase = true
        }
        index += matchedSpanLen
        continue
      }

      val token = tokens[index]
      val prevToken = if (index > 0) tokens[index - 1] else null
      val nextToken = if (index + 1 < tokens.size) tokens[index + 1] else null

      val resolvedToken =
        resolveChittagonianTokenWithContext(
          token = token,
          prevToken = prevToken,
          nextToken = nextToken,
          hasExclusiveCtgMarkerInSentence = hasExclusiveCtgMarker,
          dictionaryManager = dictionaryManager,
          allowAlternative = allowAlternativeMatching,
        )

      outputParts.add(resolvedToken.surfaceUnicode)
      if (resolvedToken.isVerifiedMatch) {
        matchedWords++
      }
      index++
    }

    val isDetected =
      matchedPhrases > 0 ||
        hasExclusiveCtgMarker ||
        (matchedWords > 0 && containsChittagonianMarkers(normalized, dictionaryManager))
    val isQuestion =
      hadQuestionMark ||
        detectedQuestionFromPhrase ||
        hasQuestionToken(tokens) ||
        hasQuestionToken(outputParts)

    val joinedUnicode = outputParts.joinToString(" ")
    val formatted =
      finalizeChittagonianUnicodeText(
        rawUnicode = joinedUnicode,
        explicitTerminalPunct = explicitTerminalPunct,
        isQuestion = isQuestion,
        hadExclamation = hadExclamation,
        autoPunctuate = autoPunctuate,
      )

    val coverageRatio = matchedWords.toFloat() / tokens.size.coerceAtLeast(1).toFloat()
    val confidence =
      when {
        matchedPhrases > 0 -> (0.88f + 0.12f * coverageRatio).coerceIn(0f, 1f)
        matchedWords > 0 -> (0.70f + 0.25f * coverageRatio).coerceIn(0f, 1f)
        else -> 0.45f
      }

    return ChittagonianRecognitionResult(
      rawText = rawText,
      unicodeOutput = formatted,
      isChittagonianDetected = isDetected,
      matchedPhraseCount = matchedPhrases,
      matchedWordCount = matchedWords,
      isQuestion = isQuestion,
      confidenceScore = confidence,
    )
  }

  /**
   * Backward-compatible delegation to [formatToChittagonianUnicode] so existing call sites
   * receive authentic Chittagonian in Bengali Unicode.
   */
  fun formatToRomanChittagonian(
    rawText: String,
    dictionaryManager: DictionaryManager? = null,
    allowAlternativeMatching: Boolean = true,
    autoPunctuate: Boolean = false,
  ): ChittagonianRecognitionResult {
    return formatToChittagonianUnicode(
      rawText = rawText,
      dictionaryManager = dictionaryManager,
      allowAlternativeMatching = allowAlternativeMatching,
      autoPunctuate = autoPunctuate,
    )
  }

  private data class ResolvedCtgToken(
    val surfaceUnicode: String,
    val isVerifiedMatch: Boolean,
  )

  private fun resolveChittagonianTokenWithContext(
    token: String,
    prevToken: String?,
    nextToken: String?,
    hasExclusiveCtgMarkerInSentence: Boolean,
    dictionaryManager: DictionaryManager?,
    allowAlternative: Boolean,
  ): ResolvedCtgToken {
    // 1. Exact verified Chittagonian word match: ALWAYS preserve the verified Chittagonian output spelling
    //    in Bengali Unicode (e.g., "খাইয়ুম" vs "খাইয়্যুম", "তুই" vs "তুঁই", "লগে" vs "লই", "যাইয়ুম")
    val exact = lookupVerifiedWord(token, dictionaryManager, allowAlternative = false)
    if (exact != null) {
      return ResolvedCtgToken(surfaceUnicode = exact.targetOutput, isVerifiedMatch = true)
    }

    if (!allowAlternative) {
      return ResolvedCtgToken(surfaceUnicode = token, isVerifiedMatch = false)
    }

    val hasCtgNeighbor =
      hasExclusiveCtgMarkerInSentence ||
        (prevToken != null && isChittagonianToken(prevToken, dictionaryManager)) ||
        (nextToken != null && isChittagonianToken(nextToken, dictionaryManager))

    // 2. Context-aware Chittagonian pre-verbal negation:
    //    In Chittagonian, negation ("ন") precedes a Chittagonian verb (e.g., "আঁই না যাইয়ুম" -> "আঁই ন যাইয়ুম")
    if (token == "না" && nextToken != null && isExclusiveChittagonianMarker(nextToken)) {
      val nextWord = lookupVerifiedWord(nextToken, dictionaryManager, allowAlternative = false)
      if (nextWord?.partOfSpeech == "verb") {
        return ResolvedCtgToken(surfaceUnicode = "ন", isVerifiedMatch = true)
      }
    }

    // 3. Context-gated phonetic rescue for nasal-dropped or ASR-approximated Chittagonian tokens
    //    (e.g., "আই" -> "আঁই", "আরার" -> "আঁরার", "আরে" -> "আঁরে", "অনে" -> "অঁনে", "কোডে" -> "কডে")
    if (hasCtgNeighbor) {
      lookupSafePhoneticRescue(token)?.let { rescuedUnicode ->
        return ResolvedCtgToken(surfaceUnicode = rescuedUnicode, isVerifiedMatch = true)
      }
      if ((prevToken == "কডে" || prevToken == "কোডে" || prevToken == "অঁনে") &&
        (token == "যাচ্ছেন" || token == "যাচ্ছিস" || token == "যাচ্ছি" || token == "যাচ্ছো")
      ) {
        return ResolvedCtgToken(surfaceUnicode = "যার", isVerifiedMatch = true)
      }
      if ((prevToken == "কডে" || prevToken == "কোডে") && token == "গেছিলি") {
        return ResolvedCtgToken(surfaceUnicode = "গেইলি", isVerifiedMatch = true)
      }
    }

    // 4. Safe fallback: preserve original Bengali Unicode token untouched
    return ResolvedCtgToken(surfaceUnicode = token, isVerifiedMatch = false)
  }

  private fun isChittagonianToken(token: String, dictionaryManager: DictionaryManager?): Boolean {
    if (isExclusiveChittagonianMarker(token)) {
      return true
    }
    return lookupVerifiedWord(token, dictionaryManager, allowAlternative = false) != null
  }

  private data class MatchedPhraseSpan(
    val startIndex: Int,
    val endIndex: Int,
    val phrase: DictionaryPhraseEntity,
  )

  private fun matchVerifiedPhrases(
    tokens: List<String>,
    dictionaryManager: DictionaryManager?,
    allowAlternative: Boolean,
  ): List<MatchedPhraseSpan> {
    if (tokens.size < 2) return emptyList()
    val results = ArrayList<MatchedPhraseSpan>()
    var i = 0
    while (i < tokens.size) {
      val maxLen = minOf(6, tokens.size - i)
      var found: DictionaryPhraseEntity? = null
      var foundLen = 0
      for (len in maxLen downTo 2) {
        val span = tokens.subList(i, i + len).joinToString(" ")
        val phrase = lookupVerifiedPhrase(span, dictionaryManager, allowAlternative = allowAlternative)
        if (phrase != null) {
          found = phrase
          foundLen = len
          break
        }
      }
      if (found != null && foundLen >= 2) {
        results.add(MatchedPhraseSpan(i, i + foundLen, found))
        i += foundLen
      } else {
        i++
      }
    }
    return results
  }

  private fun lookupVerifiedWord(
    rawWord: String,
    dictionaryManager: DictionaryManager?,
    allowAlternative: Boolean,
  ): DictionaryWordEntity? {
    if (dictionaryManager != null) {
      dictionaryManager.findVerifiedWordFast(
        languageId = PROFILE_ID,
        rawWord = rawWord,
        allowAlternativeSpelling = allowAlternative,
        allowPhoneticFallback = false,
      )?.let { return it }

      val precomposed = VoicePostProcessor.normalizeBengaliUnicode(rawWord)
      if (precomposed != rawWord) {
        dictionaryManager.findVerifiedWordFast(
          languageId = PROFILE_ID,
          rawWord = precomposed,
          allowAlternativeSpelling = allowAlternative,
          allowPhoneticFallback = false,
        )?.let { return it }
      }

      val decomposed = decomposeBengaliNukta(precomposed)
      if (decomposed != rawWord && decomposed != precomposed) {
        dictionaryManager.findVerifiedWordFast(
          languageId = PROFILE_ID,
          rawWord = decomposed,
          allowAlternativeSpelling = allowAlternative,
          allowPhoneticFallback = false,
        )?.let { return it }
      }
      return null
    }
    val norm = normalizeLookupKey(rawWord)
    if (norm.isEmpty()) return null
    val exact = fallbackExactWords[norm]
    if (exact != null) return exact
    if (allowAlternative) {
      fallbackAltWords[norm]?.let { return it }
    }
    return null
  }

  private fun lookupVerifiedPhrase(
    rawPhrase: String,
    dictionaryManager: DictionaryManager?,
    allowAlternative: Boolean,
  ): DictionaryPhraseEntity? {
    if (dictionaryManager != null) {
      dictionaryManager.findVerifiedPhraseFast(
        languageId = PROFILE_ID,
        rawPhrase = rawPhrase,
        allowAlternativePhrase = allowAlternative,
      )?.let { return it }

      val precomposed = VoicePostProcessor.normalizeBengaliUnicode(rawPhrase)
      if (precomposed != rawPhrase) {
        dictionaryManager.findVerifiedPhraseFast(
          languageId = PROFILE_ID,
          rawPhrase = precomposed,
          allowAlternativePhrase = allowAlternative,
        )?.let { return it }
      }

      val decomposed = decomposeBengaliNukta(precomposed)
      if (decomposed != rawPhrase && decomposed != precomposed) {
        dictionaryManager.findVerifiedPhraseFast(
          languageId = PROFILE_ID,
          rawPhrase = decomposed,
          allowAlternativePhrase = allowAlternative,
        )?.let { return it }
      }
      return null
    }
    val norm = normalizeLookupKey(rawPhrase)
    if (norm.isEmpty()) return null
    val exact = fallbackExactPhrases[norm]
    if (exact != null) return exact
    if (allowAlternative) {
      fallbackAltPhrases[norm]?.let { return it }
    }
    return null
  }

  /**
   * Converts precomposed Bengali nukta letters (`ড়`, `ঢ়`, `য়`) to their canonically decomposed
   * consonant + nukta sequences (`ড+়`, `ঢ+়`, `য+়`) so dictionary keys indexed via `Normalizer.Form.NFC`
   * match regardless of whether the source dataset or ASR input used precomposed or decomposed nukta.
   */
  internal fun decomposeBengaliNukta(text: String): String {
    if (text.isEmpty()) return text
    val sb = StringBuilder(text.length + 4)
    for (c in text) {
      when (c) {
        '\u09DC' -> sb.append('\u09A1').append('\u09BC') // ড় -> ড + ়
        '\u09DD' -> sb.append('\u09A2').append('\u09BC') // ঢ় -> ঢ + ়
        '\u09DF' -> sb.append('\u09AF').append('\u09BC') // য় -> য + ়
        else -> sb.append(c)
      }
    }
    return sb.toString()
  }

  private fun extractTerminalPunctuation(text: String): Char? {
    val last = text.lastOrNull() ?: return null
    return if (last == '?' || last == '!' || last == '।' || last == '॥' || last == '.') last else null
  }

  private fun finalizeChittagonianUnicodeText(
    rawUnicode: String,
    explicitTerminalPunct: Char?,
    isQuestion: Boolean,
    hadExclamation: Boolean,
    autoPunctuate: Boolean,
  ): String {
    val cleaned =
      rawUnicode
        .trim()
        .replace(RE_WHITESPACE, " ")
        .trimEnd('?', '!', '.', '।', '॥', ',')
        .trim()
    if (cleaned.isEmpty()) return ""

    // 1. Always preserve explicit terminal punctuation present in the spoken/input utterance
    if (explicitTerminalPunct != null) {
      val normalizedPunct = if (explicitTerminalPunct == '.') '।' else explicitTerminalPunct
      return "$cleaned$normalizedPunct"
    }

    // 2. When autoPunctuate is enabled on final utterances, append '?' for questions and '।' (Bengali danda) for statements
    if (autoPunctuate) {
      return when {
        isQuestion -> "$cleaned?"
        hadExclamation -> "$cleaned!"
        else -> "$cleaned।"
      }
    }

    return cleaned
  }

  private fun hasQuestionToken(tokens: List<String>): Boolean {
    for (token in tokens) {
      val clean = token.trim('?', '!', '.', '।', '॥', ',').lowercase(Locale.ROOT)
      if (isChittagonianQuestionMarker(clean)) {
        return true
      }
    }
    return false
  }

  private fun tokenize(text: String): List<String> {
    return text
      .split(RE_TOKEN_SPLIT)
      .map { it.trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'') }
      .filter { it.isNotBlank() }
  }

  private fun normalizeLookupKey(raw: String): String {
    return VoicePostProcessor.normalizeBengaliUnicode(raw.trim())
      .replace(RE_WHITESPACE, " ")
      .trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'')
      .trim()
      .lowercase(Locale.ROOT)
  }

  private val RE_WHITESPACE = Regex("\\s+")
  private val RE_TOKEN_SPLIT = Regex("[\\s,;:।॥?!.]+")

  // Lazy static fallback index from ChittagonianDatasetProvider when DictionaryManager is null
  private val fallbackExactWords: Map<String, DictionaryWordEntity> by lazy {
    val map = LinkedHashMap<String, DictionaryWordEntity>()
    for (w in ChittagonianDatasetProvider.getVerifiedWords().sortedByDescending { it.priorityWeight }) {
      if (w.isVerified) {
        val key = normalizeLookupKey(w.normalizedWord)
        if (key.isNotEmpty() && !map.containsKey(key)) map[key] = w
      }
    }
    map
  }

  private val fallbackAltWords: Map<String, DictionaryWordEntity> by lazy {
    val map = LinkedHashMap<String, DictionaryWordEntity>()
    for (w in ChittagonianDatasetProvider.getVerifiedWords().sortedByDescending { it.priorityWeight }) {
      if (w.isVerified) {
        val alt = normalizeLookupKey(w.alternativeSpelling)
        if (alt.isNotEmpty() && !fallbackExactWords.containsKey(alt) && !map.containsKey(alt)) {
          map[alt] = w
        }
      }
    }
    map
  }

  private val fallbackExactPhrases: Map<String, DictionaryPhraseEntity> by lazy {
    val map = LinkedHashMap<String, DictionaryPhraseEntity>()
    for (p in ChittagonianDatasetProvider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }) {
      if (p.isVerified) {
        val key = normalizeLookupKey(p.normalizedPhrase)
        if (key.isNotEmpty() && !map.containsKey(key)) map[key] = p
      }
    }
    map
  }

  private val fallbackAltPhrases: Map<String, DictionaryPhraseEntity> by lazy {
    val map = LinkedHashMap<String, DictionaryPhraseEntity>()
    for (p in ChittagonianDatasetProvider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }) {
      if (p.isVerified) {
        val alt = normalizeLookupKey(p.alternativePhrase)
        if (alt.isNotEmpty() && !fallbackExactPhrases.containsKey(alt) && !map.containsKey(alt)) {
          map[alt] = p
        }
      }
    }
    map
  }
}
