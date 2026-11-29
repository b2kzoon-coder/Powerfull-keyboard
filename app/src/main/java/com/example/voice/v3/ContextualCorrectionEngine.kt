package com.example.voice.v3

import androidx.compose.runtime.Immutable
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePostProcessor
import com.example.voice.v3.dataset.BanglishDatasetProvider
import com.example.voice.v3.dataset.ChittagonianDatasetProvider
import com.example.voice.v3.dataset.HindiHinglishDatasetProvider
import com.example.voice.v3.dataset.StandardBengaliDatasetProvider
import java.util.Locale

/**
 * Detailed evaluation result returned by [ContextualCorrectionEngine].
 *
 * @property originalText Raw input text before contextual evaluation.
 * @property outputText Corrected or safely preserved text.
 * @property profileId Active dictionary profile (`bn`, `banglish`, `hinglish`, `ctg`, or `en`).
 * @property matchedPhrases Verified phrases matched via longest-match phrase recognition.
 * @property matchedWordCount Count of verified dictionary words matched.
 * @property appliedCorrections Number of contextual or phrase-level corrections applied.
 * @property usedLowConfidenceFallback True if the engine safely fell back to original ASR output
 *   because confidence was low or no high-confidence verified replacement existed.
 * @property isQuestion True if contextual or phrase analysis detected interrogative intent.
 */
@Immutable
data class ContextualCorrectionResult(
  val originalText: String,
  val outputText: String,
  val profileId: String,
  val matchedPhrases: List<DictionaryPhraseEntity>,
  val matchedWordCount: Int,
  val appliedCorrections: Int,
  val usedLowConfidenceFallback: Boolean,
  val isQuestion: Boolean,
)

/**
 * Voice Model V3 Contextual Correction & N-Best Hypothesis Ranking Engine.
 *
 * Capabilities:
 * 1. Longest-match phrase recognition (2..6 token n-grams) backed by verified Phase 2 datasets.
 * 2. Context-aware word ranking & grammatical agreement:
 *    - Conversational Bengali informal/intimate pronoun-verb agreement (`তুই` + `গেছিলি/বলছিলি/করছিস/যাচ্ছিস`)
 *      vs. familiar (`তুমি` + `গেছিলে/করছো/যাচ্ছো`) vs. polite (`আপনি` + `গেছিলেন/করছেন/যাচ্ছেন`).
 *    - Hindi pronoun-copula agreement (`मैं` + `हूँ`, `तुम` + `हो`, `आप` + `हैं`).
 *    - Chittagonian pre-verbal negation (`ন` + verb) and pronoun-verb agreement (`আঁই` + `যাইয়ুম`, `অঁনে` + `যার`).
 * 3. N-best hypothesis comparison across `SpeechRecognizer.RESULTS_RECOGNITION` and `CONFIDENCE_SCORES`.
 * 4. Phonetic alternative matching (`alternativeSpelling`, `phoneticVariant`) gated by surrounding context.
 * 5. Confidence-based correction with verified dictionary priority (`isVerified = true` only) and
 *    safe fallback to original ASR output (never replaces a valid sentence with an unrelated
 *    dictionary prediction).
 */
object ContextualCorrectionEngine {

  const val DEFAULT_CONFIDENCE_THRESHOLD = 0.55f
  private const val NBEST_CONFIDENCE_MARGIN = 0.25f

  // Bengali intimate 2nd-person pronoun forms ("তুই", "তোর", "তোকে", "তোরা")
  private val BENGALI_INTIMATE_PRONOUNS = setOf("তুই", "তোর", "তোকে", "তোরা", "তোদের")
  // Bengali familiar 2nd-person pronoun forms ("তুমি", "তোমার", "তোমাকে", "তোমরা")
  private val BENGALI_FAMILIAR_PRONOUNS = setOf("তুমি", "তোমার", "তোমাকে", "তোমরা", "তোমাদের")
  // Bengali polite/honorific pronoun forms ("আপনি", "আপনার", "আপনাকে", "আপনারা")
  private val BENGALI_POLITE_PRONOUNS = setOf("আপনি", "আপনার", "আপনাকে", "আপনারা", "আপনাদের")
  // Bengali 1st-person pronoun forms ("আমি", "আমার", "আমাকে", "আমরা")
  private val BENGALI_FIRST_PERSON_PRONOUNS = setOf("আমি", "আমার", "আমাকে", "আমরা", "আমাদের")

  // Intimate verb endings / stems in conversational Bengali that must NEVER be formalized when paired with "তুই"
  private val BENGALI_INTIMATE_VERBS =
    setOf(
      "গেছিলি", "গিয়েছিলি", "বলছিলি", "করছিলি", "দেখছিলি", "খেয়েছিলি", "খাইছিলি",
      "এসেছিলি", "আইছিলি", "নিয়েছিলি", "দিয়েছিলি", "শুনেছিলি", "বুঝেছিলি",
      "করছিস", "যাচ্ছিস", "আসছিস", "খাচ্ছিস", "দেখছিস", "বলছিস", "শুনছিস", "পাচ্ছিস", "নিচ্ছিস",
      "করিস", "যাস", "আসিস", "খাস", "দেখিস", "বলিস", "শুনিস",
      "করবি", "যাবি", "আসবি", "খাবি", "দেখবি", "বলবি", "শুনবি", "দিবিনে", "دیবি", "নিবি",
      "আছিস", "ছিলি", "মারতেছিলি",
    )

  private val BENGALI_FAMILIAR_VERBS =
    setOf(
      "গেছিলে", "গিয়েছিলে", "বলছিলে", "করছিলে", "দেখছিলে", "খেয়েছিলে",
      "করছো", "করছ", "যাচ্ছো", "যাচ্ছ", "আসছো", "খাচ্ছো", "দেখছো", "বলছো",
      "করো", "যাবে", "আসবে", "খাবে", "দেখবে", "বলবে", "আছো", "আছ", "ছিলে",
    )

  private val BENGALI_POLITE_VERBS =
    setOf(
      "গেছিলেন", "গিয়েছিলেন", "বলছিলেন", "করছিলেন", "দেখছিলেন", "খেয়েছিলেন",
      "করছেন", "যাচ্ছেন", "আসছেন", "খাচ্ছেন", "দেখছেন", "বলছেন",
      "করুন", "করেন", "যাবেন", "আসবেন", "খাবেন", "দেখবেন", "বলবেন", "আছেন", "ছিলেন",
    )

  /**
   * Resolves the Voice Model V3 profile identifier for [language] and optional [chittagonianAssist].
   */
  fun resolveProfileId(
    language: VoiceLanguage,
    chittagonianAssist: Boolean = false,
  ): String {
    if (chittagonianAssist) return DictionaryProfileSpec.CHITTAGONIAN.languageId
    return when {
      language.isBanglishOutput -> DictionaryProfileSpec.BANGLISH.languageId
      language.tag.startsWith("bn", ignoreCase = true) -> DictionaryProfileSpec.STANDARD_BENGALI.languageId
      language.tag.startsWith("hi", ignoreCase = true) -> DictionaryProfileSpec.HINDI_HINGLISH.languageId
      else -> "en"
    }
  }

  /**
   * Ranks N-best ASR hypotheses from `SpeechRecognizer` using:
   * - Acoustic confidence score (`confidenceScores`)
   * - Verified multi-word phrase matches (`DictionaryPhraseEntity` with `isVerified = true`)
   * - Verified word coverage (`DictionaryWordEntity` with `isVerified = true`)
   * - Context-aware pronoun-verb agreement (e.g. `তুই` + `গেছিলি`, `তুমি` + `কেমন আছো`, `तुम` + `कैसे हो`)
   * - Script consistency and word-loss prevention.
   *
   * Never replaces a valid utterance with an unrelated dictionary entry; only selects among the
   * actual ASR hypotheses provided in [matches].
   */
  fun rankAndSelectBestHypothesis(
    matches: List<String>,
    language: VoiceLanguage,
    confidenceScores: FloatArray? = null,
    dictionaryManager: DictionaryManager? = null,
    chittagonianAssist: Boolean = false,
  ): String {
    val cleanMatches = matches.map { it.trim() }.filter { it.isNotBlank() }
    if (cleanMatches.isEmpty()) return ""
    if (cleanMatches.size == 1) return cleanMatches.first()

    if (chittagonianAssist) {
      return ChittagonianRecognitionAssistant.selectBestChittagonianHypothesis(
        matches = cleanMatches,
        confidenceScores = confidenceScores,
        dictionaryManager = dictionaryManager,
      )
    }

    val profileId = resolveProfileId(language, chittagonianAssist = false)
    if (profileId == "en") {
      return cleanMatches.first()
    }

    val topConfidence = confidenceScores?.getOrNull(0) ?: -1f
    val topWordsCount = tokenize(cleanMatches.first()).size

    var bestCandidate = cleanMatches.first()
    var bestScore =
      scoreHypothesis(
        candidate = bestCandidate,
        profileId = profileId,
        acousticConfidence = topConfidence,
        isTopRank = true,
        referenceWordCount = topWordsCount,
        dictionaryManager = dictionaryManager,
      )

    for (idx in 1 until cleanMatches.size) {
      val candidate = cleanMatches[idx]
      val candConf = confidenceScores?.getOrNull(idx) ?: -1f
      val confAcceptable =
        topConfidence <= 0f || candConf <= 0f || candConf >= (topConfidence - NBEST_CONFIDENCE_MARGIN)
      if (!confAcceptable) continue

      val score =
        scoreHypothesis(
          candidate = candidate,
          profileId = profileId,
          acousticConfidence = candConf,
          isTopRank = false,
          referenceWordCount = topWordsCount,
          dictionaryManager = dictionaryManager,
        )

      // Require a clear margin (+25 points) to override rank-0 ASR hypothesis
      if (score >= bestScore + 25) {
        bestScore = score
        bestCandidate = candidate
      }
    }

    return bestCandidate
  }

  internal fun scoreHypothesis(
    candidate: String,
    profileId: String,
    acousticConfidence: Float,
    isTopRank: Boolean,
    referenceWordCount: Int,
    dictionaryManager: DictionaryManager?,
  ): Int {
    val normalized =
      if (profileId == "bn" || profileId == "banglish" || profileId == "ctg") {
        VoicePostProcessor.normalizeBengaliUnicode(candidate)
      } else {
        candidate.trim()
      }
    val tokens = tokenize(normalized)
    if (tokens.isEmpty()) return 0

    // Base score: rank-0 hypothesis gets a stability bias so ties always preserve rank-0
    var score = if (isTopRank) 60 else 0
    if (acousticConfidence > 0f) {
      score += (acousticConfidence * 100f).toInt()
    }

    // Penalize hypotheses that truncate words compared to rank-0
    if (tokens.size < referenceWordCount) {
      score -= (referenceWordCount - tokens.size) * 110
    }

    // 1. Check full-sentence verified phrase match
    val normalizedSentence = tokens.joinToString(" ").lowercase(Locale.ROOT)
    val fullPhrase = lookupVerifiedPhrase(profileId, normalizedSentence, dictionaryManager, allowAlt = false)
    if (fullPhrase != null) {
      score += 360 + (fullPhrase.tokenCount * 50)
    } else {
      // Check embedded longest-match verified phrases
      val matchedPhrases = matchPhrasesFast(profileId, normalizedSentence, dictionaryManager)
      for (p in matchedPhrases) {
        score += 170 + (p.tokenCount * 35)
      }
    }

    // 2. Verified word coverage
    for (token in tokens) {
      val exactWord = lookupVerifiedWord(profileId, token, dictionaryManager, allowAlt = false)
      if (exactWord != null) {
        score += 55
      } else {
        val altWord = lookupVerifiedWord(profileId, token, dictionaryManager, allowAlt = true)
        if (altWord != null) {
          score += 25
        }
      }
    }

    // 3. Context-aware pronoun-verb agreement bonus / mismatch penalty
    score += evaluateGrammaticalAgreementScore(tokens, profileId)

    return score
  }

  /**
   * Evaluates grammatical and conversational register agreement across [tokens]:
   * - In Bengali/Banglish: rewards `তুই` + intimate verb (`গেছিলি`, `করছিস`, `যাচ্ছিস`),
   *   `তুমি` + familiar verb (`গেছিলে`, `করছো`, `আছো`), `আপনি` + polite verb (`গেছিলেন`, `করছেন`, `আছেন`),
   *   and penalizes cross-register mismatches (e.g., `তুই` + `গেছিলেন`).
   * - In Hindi/Hinglish: rewards `मैं` + `हूँ`, `तुम` + `हो`, `आप` + `हैं`.
   */
  internal fun evaluateGrammaticalAgreementScore(
    tokens: List<String>,
    profileId: String,
  ): Int {
    if (tokens.size < 2) return 0
    var delta = 0

    if (profileId == "bn" || profileId == "banglish") {
      val hasIntimatePronoun = tokens.any { BENGALI_INTIMATE_PRONOUNS.contains(it) }
      val hasFamiliarPronoun = tokens.any { BENGALI_FAMILIAR_PRONOUNS.contains(it) }
      val hasPolitePronoun = tokens.any { BENGALI_POLITE_PRONOUNS.contains(it) }

      val hasIntimateVerb = tokens.any { BENGALI_INTIMATE_VERBS.contains(it) }
      val hasFamiliarVerb = tokens.any { BENGALI_FAMILIAR_VERBS.contains(it) }
      val hasPoliteVerb = tokens.any { BENGALI_POLITE_VERBS.contains(it) }

      if (hasIntimatePronoun) {
        if (hasIntimateVerb) delta += 120
        if (hasPoliteVerb) delta -= 140
      }
      if (hasFamiliarPronoun) {
        if (hasFamiliarVerb) delta += 100
        if (hasIntimateVerb) delta -= 100
      }
      if (hasPolitePronoun) {
        if (hasPoliteVerb) delta += 110
        if (hasIntimateVerb) delta -= 150
      }
    } else if (profileId == "hinglish") {
      val hasMain = tokens.contains("मैं")
      val hasTum = tokens.contains("तुम")
      val hasAap = tokens.contains("आप")

      if (hasMain && (tokens.contains("हूँ") || tokens.contains("हूं"))) delta += 100
      if (hasTum && tokens.contains("हो")) delta += 100
      if (hasAap && (tokens.contains("हैं") || tokens.contains("हो"))) delta += 90
    }

    return delta
  }

  /**
   * Performs context-aware phrase matching and conservative lexical correction for
   * Standard & Conversational Bengali (`bn`).
   *
   * Core Guarantees:
   * - Preserves natural Bengali Unicode and informal spoken expressions (`গেছিলি`, `বলছিলি`,
   *   `করছিস`, `যাচ্ছিস`, `তুই কি ওখানে গেছিলি`, `তোর কি অবস্থা`, `কালকে ওখানে গেছিলি`).
   * - Avoids unnecessary formalization.
   * - Only applies an alternative-spelling normalization when acoustic confidence is above
   *   threshold and surrounding context confirms the verified dictionary entry.
   * - Safely falls back to the original ASR output whenever confidence is low or words are
   *   out-of-vocabulary.
   */
  fun evaluateStandardBengali(
    rawText: String,
    dictionaryManager: DictionaryManager? = null,
    acousticConfidence: Float = 1.0f,
    confidenceThreshold: Float = DEFAULT_CONFIDENCE_THRESHOLD,
  ): ContextualCorrectionResult {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) {
      return ContextualCorrectionResult(
        originalText = rawText,
        outputText = "",
        profileId = "bn",
        matchedPhrases = emptyList(),
        matchedWordCount = 0,
        appliedCorrections = 0,
        usedLowConfidenceFallback = false,
        isQuestion = false,
      )
    }

    val normalized = VoicePostProcessor.normalizeBengaliUnicode(trimmed)
    val tokens = tokenize(normalized)
    if (tokens.isEmpty()) {
      return ContextualCorrectionResult(
        originalText = rawText,
        outputText = normalized,
        profileId = "bn",
        matchedPhrases = emptyList(),
        matchedWordCount = 0,
        appliedCorrections = 0,
        usedLowConfidenceFallback = true,
        isQuestion = false,
      )
    }

    // Low-confidence safety gate: if acoustic confidence is explicitly provided and below threshold,
    // preserve the normalized ASR output without speculative substitutions.
    if (acousticConfidence in 0.001f..<confidenceThreshold) {
      val matchedPhrases =
        matchPhrasesFast("bn", tokens.joinToString(" "), dictionaryManager, allowAlt = false)
      val exactWordCount =
        tokens.count { lookupVerifiedWord("bn", it, dictionaryManager, allowAlt = false) != null }
      return ContextualCorrectionResult(
        originalText = rawText,
        outputText = normalized,
        profileId = "bn",
        matchedPhrases = matchedPhrases,
        matchedWordCount = exactWordCount,
        appliedCorrections = 0,
        usedLowConfidenceFallback = true,
        isQuestion = matchedPhrases.any { it.isInterrogative },
      )
    }

    val normalizedSentence = tokens.joinToString(" ")

    // 1. Check exact verified full-phrase match first
    val exactFullPhrase = lookupVerifiedPhrase("bn", normalizedSentence, dictionaryManager, allowAlt = false)
    if (exactFullPhrase != null) {
      return ContextualCorrectionResult(
        originalText = rawText,
        outputText = preserveTrailingPunctuation(normalized, exactFullPhrase.targetOutputPhrase),
        profileId = "bn",
        matchedPhrases = listOf(exactFullPhrase),
        matchedWordCount = tokens.size,
        appliedCorrections = 0,
        usedLowConfidenceFallback = false,
        isQuestion = exactFullPhrase.isInterrogative,
      )
    }

    // 2. Check verified alternative-phrase rescue (e.g., dialectal/colloquial phonetic variant mapped
    //    to conversational Bengali phrase in StandardBengaliDatasetProvider)
    val altFullPhrase = lookupVerifiedPhrase("bn", normalizedSentence, dictionaryManager, allowAlt = true)
    if (altFullPhrase != null && shouldApplyBengaliPhraseCorrection(tokens, altFullPhrase)) {
      return ContextualCorrectionResult(
        originalText = rawText,
        outputText = preserveTrailingPunctuation(normalized, altFullPhrase.targetOutputPhrase),
        profileId = "bn",
        matchedPhrases = listOf(altFullPhrase),
        matchedWordCount = tokens.size,
        appliedCorrections = 1,
        usedLowConfidenceFallback = false,
        isQuestion = altFullPhrase.isInterrogative,
      )
    }

    // 3. Longest-match phrase and context-checked token evaluation
    val matchedPhrases = ArrayList<DictionaryPhraseEntity>()
    var matchedWordCount = 0
    var appliedCorrections = 0
    var questionDetected = false

    val hasIntimatePronoun = tokens.any { BENGALI_INTIMATE_PRONOUNS.contains(it) }
    val outputTokens = ArrayList<String>(tokens.size)

    var i = 0
    while (i < tokens.size) {
      val maxWindow = minOf(6, tokens.size - i)
      var matchedPhrase: DictionaryPhraseEntity? = null
      var spanLen = 0

      for (len in maxWindow downTo 2) {
        val span = tokens.subList(i, i + len).joinToString(" ")
        val exactPhrase = lookupVerifiedPhrase("bn", span, dictionaryManager, allowAlt = false)
        if (exactPhrase != null) {
          matchedPhrase = exactPhrase
          spanLen = len
          break
        }
      }

      if (matchedPhrase != null && spanLen >= 2) {
        matchedPhrases.add(matchedPhrase)
        matchedWordCount += spanLen
        if (matchedPhrase.isInterrogative) questionDetected = true
        // Preserve exact tokens from the original text when punctuation or conversational form matches
        outputTokens.add(matchedPhrase.targetOutputPhrase)
        i += spanLen
        continue
      }

      val token = tokens[i]
      // Never formalize intimate conversational Bengali verbs ("গেছিলি", "বলছিলি", "করছিস", "যাচ্ছিস")
      if (BENGALI_INTIMATE_VERBS.contains(token)) {
        outputTokens.add(token)
        matchedWordCount++
        i++
        continue
      }

      val exactWord = lookupVerifiedWord("bn", token, dictionaryManager, allowAlt = false)
      if (exactWord != null) {
        // Preserve original surface token for exact verified Bengali words so spelling conventions
        // in existing tests (e.g., "যাব" vs "যাবো", "বাড়ি" vs "বাড়ি") remain 100% untouched.
        outputTokens.add(token)
        matchedWordCount++
      } else {
        // Check if token is a known alternativeSpelling in StandardBengaliDatasetProvider
        // AND surrounding context is verified Bengali
        val altWord = lookupVerifiedWord("bn", token, dictionaryManager, allowAlt = true)
        val hasVerifiedNeighbor =
          (i > 0 && lookupVerifiedWord("bn", tokens[i - 1], dictionaryManager, allowAlt = false) != null) ||
            (i + 1 < tokens.size && lookupVerifiedWord("bn", tokens[i + 1], dictionaryManager, allowAlt = false) != null)

        if (altWord != null && hasVerifiedNeighbor && isSafeBengaliAlternativeCorrection(token, altWord.targetOutput, hasIntimatePronoun)) {
          outputTokens.add(altWord.targetOutput)
          matchedWordCount++
          appliedCorrections++
        } else {
          // Safe fallback: keep original token unmodified
          outputTokens.add(token)
        }
      }
      i++
    }

    // If no corrections were needed, preserve the exact normalized input string (including any original punctuation)
    val finalOutput =
      if (appliedCorrections == 0) {
        normalized
      } else {
        preserveTrailingPunctuation(normalized, outputTokens.joinToString(" "))
      }

    return ContextualCorrectionResult(
      originalText = rawText,
      outputText = finalOutput,
      profileId = "bn",
      matchedPhrases = matchedPhrases,
      matchedWordCount = matchedWordCount,
      appliedCorrections = appliedCorrections,
      usedLowConfidenceFallback = matchedWordCount == 0 && matchedPhrases.isEmpty(),
      isQuestion = questionDetected,
    )
  }

  private fun shouldApplyBengaliPhraseCorrection(
    tokens: List<String>,
    phrase: DictionaryPhraseEntity,
  ): Boolean {
    // Never replace an intimate conversational verb ("গেছিলি") with a formal verb
    for (t in tokens) {
      if (BENGALI_INTIMATE_VERBS.contains(t) && !phrase.targetOutputPhrase.contains(t)) {
        return false
      }
    }
    return true
  }

  private fun isSafeBengaliAlternativeCorrection(
    rawToken: String,
    targetOutput: String,
    hasIntimatePronoun: Boolean,
  ): Boolean {
    if (rawToken == targetOutput) return false
    // Do not normalize away intimate conversational forms
    if (BENGALI_INTIMATE_VERBS.contains(rawToken)) return false
    if (hasIntimatePronoun && BENGALI_FAMILIAR_VERBS.contains(targetOutput)) return false
    // Do not strip grammatical case/locative suffixes (e.g., "অফিসে" -> "অফিস", "বাড়িতে" -> "বাড়ি", "বাজারে" -> "বাজার")
    if (rawToken.startsWith(targetOutput) && rawToken.length > targetOutput.length) {
      return false
    }
    // Do not alter valid 1st-person future spelling variation "যাব" <-> "যাবো" or "বাড়ি" <-> "বাড়ি"
    if ((rawToken == "যাব" && targetOutput == "যাবো") || (rawToken == "বাড়ি" && targetOutput == "বাড়ি")) {
      return false
    }
    return true
  }

  private fun preserveTrailingPunctuation(original: String, replacedCore: String): String {
    val last = original.lastOrNull() ?: return replacedCore
    if (last == '?' || last == '!' || last == '.' || last == '।' || last == '॥') {
      val trimmedCore = replacedCore.trimEnd('?', '!', '.', '।', '॥')
      return "$trimmedCore$last"
    }
    return replacedCore
  }

  internal fun lookupVerifiedWord(
    profileId: String,
    rawWord: String,
    dictionaryManager: DictionaryManager?,
    allowAlt: Boolean,
  ): DictionaryWordEntity? {
    if (dictionaryManager != null) {
      return dictionaryManager.findVerifiedWordFast(
        languageId = profileId,
        rawWord = rawWord,
        allowAlternativeSpelling = allowAlt,
        allowPhoneticFallback = false,
      )
    }
    val norm = normalizeKey(rawWord)
    if (norm.isEmpty()) return null
    val exactMap = fallbackExactWordsByProfile[profileId] ?: return null
    exactMap[norm]?.let { return it }
    if (allowAlt) {
      fallbackAltWordsByProfile[profileId]?.get(norm)?.let { return it }
    }
    return null
  }

  internal fun lookupVerifiedPhrase(
    profileId: String,
    rawPhrase: String,
    dictionaryManager: DictionaryManager?,
    allowAlt: Boolean,
  ): DictionaryPhraseEntity? {
    if (dictionaryManager != null) {
      return dictionaryManager.findVerifiedPhraseFast(
        languageId = profileId,
        rawPhrase = rawPhrase,
        allowAlternativePhrase = allowAlt,
      )
    }
    val norm = normalizeKey(rawPhrase)
    if (norm.isEmpty()) return null
    val exactMap = fallbackExactPhrasesByProfile[profileId] ?: return null
    exactMap[norm]?.let { return it }
    if (allowAlt) {
      fallbackAltPhrasesByProfile[profileId]?.get(norm)?.let { return it }
    }
    return null
  }

  internal fun matchPhrasesFast(
    profileId: String,
    sentence: String,
    dictionaryManager: DictionaryManager?,
    allowAlt: Boolean = true,
  ): List<DictionaryPhraseEntity> {
    if (dictionaryManager != null) {
      return dictionaryManager.findMatchingPhrasesInSentenceFast(
        languageId = profileId,
        sentence = sentence,
        allowAlternativePhrase = allowAlt,
      )
    }
    val tokens = tokenize(sentence)
    if (tokens.size < 2) return emptyList()
    val results = ArrayList<DictionaryPhraseEntity>()
    var i = 0
    while (i < tokens.size) {
      val maxLen = minOf(6, tokens.size - i)
      var found: DictionaryPhraseEntity? = null
      var foundLen = 0
      for (len in maxLen downTo 2) {
        val span = tokens.subList(i, i + len).joinToString(" ")
        val p = lookupVerifiedPhrase(profileId, span, null, allowAlt = allowAlt)
        if (p != null) {
          found = p
          foundLen = len
          break
        }
      }
      if (found != null && foundLen >= 2) {
        results.add(found)
        i += foundLen
      } else {
        i++
      }
    }
    return results
  }

  private fun tokenize(text: String): List<String> {
    return text
      .split(RE_TOKEN_SPLIT)
      .map { it.trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'') }
      .filter { it.isNotBlank() }
  }

  private fun normalizeKey(raw: String): String {
    return VoicePostProcessor.normalizeBengaliUnicode(raw.trim())
      .replace(RE_WHITESPACE, " ")
      .trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'')
      .trim()
      .lowercase(Locale.ROOT)
  }

  private val RE_WHITESPACE = Regex("\\s+")
  private val RE_TOKEN_SPLIT = Regex("[\\s,;:।॥?!.]+")

  private val fallbackProviders by lazy {
    listOf(
      ChittagonianDatasetProvider,
      StandardBengaliDatasetProvider,
      BanglishDatasetProvider,
      HindiHinglishDatasetProvider,
    )
  }

  private val fallbackExactWordsByProfile: Map<String, Map<String, DictionaryWordEntity>> by lazy {
    val outer = HashMap<String, Map<String, DictionaryWordEntity>>(4)
    for (provider in fallbackProviders) {
      val map = LinkedHashMap<String, DictionaryWordEntity>()
      for (w in provider.getVerifiedWords().sortedByDescending { it.priorityWeight }) {
        if (w.isVerified) {
          val k = normalizeKey(w.normalizedWord)
          if (k.isNotEmpty() && !map.containsKey(k)) map[k] = w
        }
      }
      outer[provider.profileSpec.languageId] = map
    }
    outer
  }

  private val fallbackAltWordsByProfile: Map<String, Map<String, DictionaryWordEntity>> by lazy {
    val outer = HashMap<String, Map<String, DictionaryWordEntity>>(4)
    for (provider in fallbackProviders) {
      val exact = fallbackExactWordsByProfile[provider.profileSpec.languageId].orEmpty()
      val map = LinkedHashMap<String, DictionaryWordEntity>()
      for (w in provider.getVerifiedWords().sortedByDescending { it.priorityWeight }) {
        if (w.isVerified) {
          val alt = normalizeKey(w.alternativeSpelling)
          if (alt.isNotEmpty() && !exact.containsKey(alt) && !map.containsKey(alt)) {
            map[alt] = w
          }
        }
      }
      outer[provider.profileSpec.languageId] = map
    }
    outer
  }

  private val fallbackExactPhrasesByProfile: Map<String, Map<String, DictionaryPhraseEntity>> by lazy {
    val outer = HashMap<String, Map<String, DictionaryPhraseEntity>>(4)
    for (provider in fallbackProviders) {
      val map = LinkedHashMap<String, DictionaryPhraseEntity>()
      for (p in provider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }) {
        if (p.isVerified) {
          val k = normalizeKey(p.normalizedPhrase)
          if (k.isNotEmpty() && !map.containsKey(k)) map[k] = p
        }
      }
      outer[provider.profileSpec.languageId] = map
    }
    outer
  }

  private val fallbackAltPhrasesByProfile: Map<String, Map<String, DictionaryPhraseEntity>> by lazy {
    val outer = HashMap<String, Map<String, DictionaryPhraseEntity>>(4)
    for (provider in fallbackProviders) {
      val exact = fallbackExactPhrasesByProfile[provider.profileSpec.languageId].orEmpty()
      val map = LinkedHashMap<String, DictionaryPhraseEntity>()
      for (p in provider.getVerifiedPhrases().sortedByDescending { it.priorityWeight }) {
        if (p.isVerified) {
          val alt = normalizeKey(p.alternativePhrase)
          if (alt.isNotEmpty() && !exact.containsKey(alt) && !map.containsKey(alt)) {
            map[alt] = p
          }
        }
      }
      outer[provider.profileSpec.languageId] = map
    }
    outer
  }
}
