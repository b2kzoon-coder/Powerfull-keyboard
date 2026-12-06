package com.example.voice.v3

import com.example.voice.BanglishTransliterator
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePostProcessor
import java.util.Locale

/**
 * Voice Model V3 Output Formatter & Language-Specific Accuracy Router.
 *
 * Integrates:
 * - [DictionaryManager] (Phase 1 Room SQLite + verified hot index & bounded `LruCache`)
 * - [ContextualCorrectionEngine] (longest-match phrase recognition, context-aware word ranking,
 *   low-confidence safe fallback)
 * - [ChittagonianRecognitionAssistant] (Roman Chittagonian output only; never formal Bengali)
 * - [BanglishTransliterator] (Roman Banglish fallback for out-of-dictionary Bengali tokens while
 *   strictly preserving verified preferred spellings like `"ভালো" -> "bhalo"`, never `"valo"`)
 * - Devanagari-to-Roman Hinglish phrase/word dictionary conversion + deterministic Devanagari
 *   phonetic fallback.
 */
object VoiceOutputFormatter {

  /**
   * Formats recognized speech for [language] using Voice Model V3 verified dictionary datasets.
   *
   * @param rawText Raw text from `SpeechRecognizer`.
   * @param language Active [VoiceLanguage].
   * @param isFinal True for final utterances, false for streaming partials.
   * @param autoPunctuate True to append intelligent terminal punctuation and clause commas on final results.
   * @param dictionaryManager Optional [DictionaryManager] instance for cached/indexed lookups.
   * @param chittagonianAssist If true, routes Bengali (`bn-BD`) ASR through [ChittagonianRecognitionAssistant]
   *   to output **Roman Chittagonian**.
   * @param romanHinglishOutput If true, converts Devanagari Hindi (`hi-IN`) speech into **Roman Hinglish**
   *   (e.g., `"तुम कैसे हो?" -> "Tum kaise ho?"`).
   * @param acousticConfidence Optional acoustic confidence score in `[0.0f..1.0f]` (or `-1f` if unknown).
   */
  fun format(
    rawText: String,
    language: VoiceLanguage,
    isFinal: Boolean = true,
    autoPunctuate: Boolean = false,
    dictionaryManager: DictionaryManager? = null,
    chittagonianAssist: Boolean = false,
    romanHinglishOutput: Boolean = true,
    acousticConfidence: Float = 1.0f,
  ): String {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) return ""

    // 1. Chittagonian Assist mode (bn-BD ASR -> authentic Chittagonian Bengali Unicode output)
    if (chittagonianAssist && language.recognitionTag.startsWith("bn", ignoreCase = true) && !language.isBanglishOutput) {
      val ctgResult =
        ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
          rawText = trimmed,
          dictionaryManager = dictionaryManager,
          allowAlternativeMatching = acousticConfidence < 0f || acousticConfidence >= ContextualCorrectionEngine.DEFAULT_CONFIDENCE_THRESHOLD,
          autoPunctuate = isFinal && autoPunctuate,
        )
      return ctgResult.unicodeOutput
    }

    // 2. Banglish Voice Recognition (bn-BD ASR -> Roman Banglish output)
    if (language.isBanglishOutput) {
      return formatBanglish(
        rawText = trimmed,
        isFinal = isFinal,
        autoPunctuate = autoPunctuate,
        dictionaryManager = dictionaryManager,
        acousticConfidence = acousticConfidence,
      )
    }

    // 3. Standard, Conversational & Chittagonian Bangla Voice Recognition (bn-BD ASR -> Bengali Unicode)
    if (language.tag.startsWith("bn", ignoreCase = true)) {
      return formatStandardBengali(
        rawText = trimmed,
        language = language,
        isFinal = isFinal,
        autoPunctuate = autoPunctuate,
        dictionaryManager = dictionaryManager,
        acousticConfidence = acousticConfidence,
      )
    }

    // 4. Hindi / Hinglish Voice Recognition (hi-IN ASR -> STRICT Roman Hindi output only; never Devanagari)
    if (language.tag.startsWith("hi", ignoreCase = true)) {
      return formatRomanHinglish(
        rawText = trimmed,
        isFinal = isFinal,
        autoPunctuate = autoPunctuate,
        dictionaryManager = dictionaryManager,
        acousticConfidence = acousticConfidence,
      )
    }

    // 5. English (en-US)
    return formatEnglish(
      rawText = trimmed,
      language = language,
      isFinal = isFinal,
      autoPunctuate = autoPunctuate,
    )
  }

  /**
   * Formats spoken Bengali or Chittagonian into natural **Bengali Unicode**, preserving both
   * Chittagonian dialect vocabulary (`তুঁই আঁরার লগে বাজারত যাইবু নি?`, `আঁই ভাত খাইয়ুম।`,
   * `তুঁই আঁরে চিনস নি?`) and conversational Bengali (`গেছিলি`, `বলছিলি`, `করছিস`, `যাচ্ছিস`)
   * without forced literary formalization or Romanization.
   */
  fun formatStandardBengali(
    rawText: String,
    language: VoiceLanguage = VoiceLanguage.Bangla,
    isFinal: Boolean = true,
    autoPunctuate: Boolean = false,
    dictionaryManager: DictionaryManager? = null,
    acousticConfidence: Float = 1.0f,
  ): String {
    var text =
      if (VoicePostProcessor.containsBengali(rawText)) {
        VoicePostProcessor.normalizeBengaliUnicode(rawText.trim())
      } else {
        rawText.trim()
      }
    if (text.isEmpty()) return ""

    text = VoicePostProcessor.normalizeCodeSwitching(text)
    text = VoicePostProcessor.normalizePunctuationSpacing(text)

    // If the utterance contains authentic Chittagonian dialect markers, preserve and evaluate it
    // with ChittagonianRecognitionAssistant in Bengali Unicode (never normalizing to Standard Bengali)
    if (ChittagonianRecognitionAssistant.containsChittagonianMarkers(text, dictionaryManager)) {
      val ctgEvaluated =
        ChittagonianRecognitionAssistant.formatToChittagonianUnicode(
          rawText = text,
          dictionaryManager = dictionaryManager,
          allowAlternativeMatching = acousticConfidence < 0f || acousticConfidence >= ContextualCorrectionEngine.DEFAULT_CONFIDENCE_THRESHOLD,
          autoPunctuate = isFinal && autoPunctuate,
        )
      return ctgEvaluated.unicodeOutput.trim()
    }

    val evaluated =
      ContextualCorrectionEngine.evaluateStandardBengali(
        rawText = text,
        dictionaryManager = dictionaryManager,
        acousticConfidence = acousticConfidence,
      )
    text = evaluated.outputText

    if (isFinal && autoPunctuate) {
      text = VoicePostProcessor.applyIntelligentPunctuation(text, language)
    }
    return text.trim()
  }

  /**
   * Formats spoken Bengali into **Roman Banglish** using verified Phase 2 `banglish` phrases
   * and words first, falling back to [BanglishTransliterator] for any out-of-dictionary tokens.
   *
   * Strictly enforces preferred spellings:
   * - `"ভালো" -> "bhalo"`, `"ভাল" -> "bhalo"` (never `"valo"`)
   * - `"তুই কি ওখানে গেছিলি?" -> "Tui ki okhane gechili?"`
   * - `"তোর কি অবস্থা?" -> "Tor ki obostha?"`
   * - `"কালকে ওখানে গেছিলি?" -> "Kalke okhane gechili?"`
   */
  fun formatBanglish(
    rawText: String,
    isFinal: Boolean = true,
    autoPunctuate: Boolean = false,
    dictionaryManager: DictionaryManager? = null,
    acousticConfidence: Float = 1.0f,
  ): String {
    var text =
      if (VoicePostProcessor.containsBengali(rawText)) {
        VoicePostProcessor.normalizeBengaliUnicode(rawText.trim())
      } else {
        rawText.trim()
      }
    if (text.isEmpty()) return ""

    text = VoicePostProcessor.normalizeCodeSwitching(text)
    text = VoicePostProcessor.normalizePunctuationSpacing(text)

    val hadQuestionMark = text.endsWith("?")
    val hadExclamation = text.endsWith("!")
    val hadPeriod = text.endsWith(".") || text.endsWith("।") || text.endsWith("॥")

    val allowAlt =
      acousticConfidence < 0f || acousticConfidence >= ContextualCorrectionEngine.DEFAULT_CONFIDENCE_THRESHOLD
    val tokens = tokenizePreservingOrder(text)

    var romanText: String
    if (tokens.isEmpty()) {
      romanText = BanglishTransliterator.transliterate(text)
    } else {
      val normalizedSentence = tokens.joinToString(" ").lowercase(Locale.ROOT)
      val fullPhrase =
        ContextualCorrectionEngine.lookupVerifiedPhrase(
          profileId = "banglish",
          rawPhrase = normalizedSentence,
          dictionaryManager = dictionaryManager,
          allowAlt = allowAlt,
        )

      if (fullPhrase != null) {
        romanText = fullPhrase.targetOutputPhrase
      } else {
        val outputParts = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
          val maxLen = minOf(6, tokens.size - i)
          var matchedPhrase: DictionaryPhraseEntity? = null
          var spanLen = 0
          for (len in maxLen downTo 2) {
            val span = tokens.subList(i, i + len).joinToString(" ").lowercase(Locale.ROOT)
            val p =
              ContextualCorrectionEngine.lookupVerifiedPhrase(
                profileId = "banglish",
                rawPhrase = span,
                dictionaryManager = dictionaryManager,
                allowAlt = allowAlt,
              )
            if (p != null) {
              matchedPhrase = p
              spanLen = len
              break
            }
          }

          if (matchedPhrase != null && spanLen >= 2) {
            outputParts.add(matchedPhrase.targetOutputPhrase.lowercase(Locale.ROOT))
            i += spanLen
            continue
          }

          val token = tokens[i]
          val wordEntity =
            ContextualCorrectionEngine.lookupVerifiedWord(
              profileId = "banglish",
              rawWord = token,
              dictionaryManager = dictionaryManager,
              allowAlt = allowAlt,
            )
          if (wordEntity != null) {
            val target = wordEntity.targetOutput
            val preserveProperNoun =
              token.startsWith("বাংলা") && target.startsWith("Bangla")
            outputParts.add(if (preserveProperNoun) target else target.lowercase(Locale.ROOT))
          } else if (VoicePostProcessor.containsBengali(token)) {
            val transliterated = BanglishTransliterator.transliterate(token)
            val preserveProperNoun =
              token.startsWith("বাংলা") && transliterated.startsWith("Bangla")
            outputParts.add(
              if (preserveProperNoun) transliterated else transliterated.lowercase(Locale.ROOT),
            )
          } else {
            outputParts.add(token)
          }
          i++
        }
        romanText = outputParts.joinToString(" ")
      }

      // Preserve explicit terminal punctuation if it was already present in rawText
      val lastChar = romanText.lastOrNull()
      val alreadyTerminated = lastChar == '?' || lastChar == '!' || lastChar == '.'
      if (!alreadyTerminated) {
        when {
          hadQuestionMark -> romanText = "$romanText?"
          hadExclamation -> romanText = "$romanText!"
          hadPeriod -> romanText = "$romanText."
        }
      }
    }

    if (isFinal && autoPunctuate) {
      romanText = VoicePostProcessor.applyIntelligentPunctuation(romanText, VoiceLanguage.Banglish)
    }

    romanText = VoicePostProcessor.applyAutoCapitalization(romanText)
    return romanText.trim()
  }

  private data class HindiSentenceSegment(
    val body: String,
    val explicitTerminator: Char?,
  )

  /**
   * Formats spoken Hindi (`hi-IN`) into natural **Roman Hindi (Hinglish)** using verified Phase 2
   * `hinglish` phrases and words (`HindiHinglishDatasetProvider`), canonical Roman Hindi lexicon
   * overrides, and deterministic Devanagari phonetic transliteration.
   *
   * Strictly guarantees zero Devanagari characters (`\u0900`..`\u097F`) in output while preserving
   * English words, word order, pronunciation, and sentence/clause punctuation.
   *
   * Verified examples:
   * - `"आप कैसे हो?" -> "Aap kaise ho?"`
   * - `"मैं ठीक हूँ।" -> "Main theek hoon."`
   * - `"तुम क्या कर रहे हो?" -> "Tum kya kar rahe ho?"`
   * - `"मुझे पानी चाहिए।" -> "Mujhe paani chahiye."`
   * - `"धन्यवाद।" -> "Dhanyavaad."`
   * - `"तुम कैसे हो?" -> "Tum kaise ho?"`
   * - `"आप क्या कर रहे हो?" -> "Aap kya kar rahe ho?"`
   * - `"मेरा नाम क्या है?" -> "Mera naam kya hai?"`
   * - `"तुम आज कहाँ जा रहे हो?" -> "Tum aaj kahan ja rahe ho?"`
   */
  fun formatRomanHinglish(
    rawText: String,
    isFinal: Boolean = true,
    autoPunctuate: Boolean = false,
    dictionaryManager: DictionaryManager? = null,
    acousticConfidence: Float = 1.0f,
  ): String {
    var text = VoicePostProcessor.normalizeCodeSwitching(rawText.trim())
    text = VoicePostProcessor.normalizePunctuationSpacing(text)
    if (text.isEmpty()) return ""

    val segments = splitIntoHindiSentenceSegments(text)
    if (segments.isEmpty()) {
      return ensureZeroDevanagariChars(text).trim()
    }

    val formattedSegments = ArrayList<String>(segments.size)
    for ((index, segment) in segments.withIndex()) {
      val isLastSegment = index == segments.lastIndex
      val formattedSegment =
        formatSingleHindiSentenceSegment(
          segment = segment,
          isFinal = isFinal && isLastSegment,
          autoPunctuate = autoPunctuate,
          dictionaryManager = dictionaryManager,
        )
      if (formattedSegment.isNotBlank()) {
        formattedSegments.add(formattedSegment)
      }
    }

    val joined = formattedSegments.joinToString(" ")
    val cleanRoman = VoicePostProcessor.normalizePunctuationSpacing(ensureZeroDevanagariChars(joined))
    return VoicePostProcessor.applyAutoCapitalization(cleanRoman).trim()
  }

  private fun splitIntoHindiSentenceSegments(text: String): List<HindiSentenceSegment> {
    val result = mutableListOf<HindiSentenceSegment>()
    val current = StringBuilder()
    var i = 0
    while (i < text.length) {
      val c = text[i]
      val isDecimalDot =
        c == '.' &&
          i > 0 &&
          i + 1 < text.length &&
          (text[i - 1].isDigit() || text[i - 1] in '\u0966'..'\u096F') &&
          (text[i + 1].isDigit() || text[i + 1] in '\u0966'..'\u096F')

      if (!isDecimalDot && (c == '?' || c == '!' || c == '.' || c == '।' || c == '॥' || c == '\u0970')) {
        val mappedTerminator =
          when (c) {
            '?' -> '?'
            '!' -> '!'
            else -> '.'
          }
        val body = current.toString().trim()
        if (body.isNotEmpty()) {
          result.add(HindiSentenceSegment(body = body, explicitTerminator = mappedTerminator))
        }
        current.setLength(0)
        // Skip any consecutive duplicate terminators
        while (
          i + 1 < text.length &&
            (text[i + 1] == '?' || text[i + 1] == '!' || text[i + 1] == '.' || text[i + 1] == '।' || text[i + 1] == '॥')
        ) {
          i++
        }
      } else {
        current.append(c)
      }
      i++
    }
    val trailingBody = current.toString().trim()
    if (trailingBody.isNotEmpty()) {
      result.add(HindiSentenceSegment(body = trailingBody, explicitTerminator = null))
    }
    return result
  }

  private fun formatSingleHindiSentenceSegment(
    segment: HindiSentenceSegment,
    isFinal: Boolean,
    autoPunctuate: Boolean,
    dictionaryManager: DictionaryManager?,
  ): String {
    val clauses = segment.body.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (clauses.isEmpty()) return ""

    var detectedQuestionFromPhrase = false
    val formattedClauses = ArrayList<String>(clauses.size)

    for (clause in clauses) {
      val tokens = tokenizePreservingOrder(clause)
      if (tokens.isEmpty()) continue

      val normalizedClause = tokens.joinToString(" ").lowercase(Locale.ROOT)
      // Use allowAlt = false for phrase lookup so alternative phrases with different pronouns/words
      // (such as "आप कैसे हो" stored as altPhrase of "आप कैसे हैं") never alter spoken words.
      val fullPhrase =
        ContextualCorrectionEngine.lookupVerifiedPhrase(
          profileId = "hinglish",
          rawPhrase = normalizedClause,
          dictionaryManager = dictionaryManager,
          allowAlt = false,
        )

      if (fullPhrase != null) {
        if (fullPhrase.isInterrogative) detectedQuestionFromPhrase = true
        formattedClauses.add(
          applyCanonicalRomanHindiPhraseOverrides(fullPhrase.targetOutputPhrase).lowercase(Locale.ROOT),
        )
      } else {
        val outputParts = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
          val maxLen = minOf(6, tokens.size - i)
          var matchedPhrase: DictionaryPhraseEntity? = null
          var spanLen = 0
          for (len in maxLen downTo 2) {
            val span = tokens.subList(i, i + len).joinToString(" ").lowercase(Locale.ROOT)
            val p =
              ContextualCorrectionEngine.lookupVerifiedPhrase(
                profileId = "hinglish",
                rawPhrase = span,
                dictionaryManager = dictionaryManager,
                allowAlt = false,
              )
            if (p != null) {
              matchedPhrase = p
              spanLen = len
              break
            }
          }

          if (matchedPhrase != null && spanLen >= 2) {
            if (matchedPhrase.isInterrogative) detectedQuestionFromPhrase = true
            outputParts.add(
              applyCanonicalRomanHindiPhraseOverrides(matchedPhrase.targetOutputPhrase).lowercase(Locale.ROOT),
            )
            i += spanLen
            continue
          }

          val token = tokens[i]
          outputParts.add(transliterateSingleHindiOrEnglishToken(token, dictionaryManager))
          i++
        }
        formattedClauses.add(outputParts.joinToString(" "))
      }
    }

    var romanText = formattedClauses.joinToString(", ").trimEnd('?', '!', '.', '।', '॥', ',').trim()
    if (romanText.isEmpty()) return ""

    val isQuestion =
      segment.explicitTerminator == '?' ||
        detectedQuestionFromPhrase ||
        VoicePostProcessor.detectQuestionIntent(segment.body, VoiceLanguage.Hindi) ||
        VoicePostProcessor.detectQuestionIntent(romanText, VoiceLanguage.Hindi)

    romanText = VoicePostProcessor.applyAutoCapitalization(romanText)

    when {
      segment.explicitTerminator == '?' || (segment.explicitTerminator == null && isFinal && autoPunctuate && isQuestion) ->
        romanText = "$romanText?"
      segment.explicitTerminator == '!' ->
        romanText = "$romanText!"
      segment.explicitTerminator == '.' || (segment.explicitTerminator == null && isFinal && autoPunctuate) ->
        romanText = "$romanText."
    }

    return romanText
  }

  private fun transliterateSingleHindiOrEnglishToken(
    token: String,
    dictionaryManager: DictionaryManager?,
  ): String {
    if (token.isEmpty()) return token
    val convertedDigits = convertDevanagariDigitsToAscii(token)
    // Preserve existing English / Latin words in their original English spelling
    if (!VoicePostProcessor.containsDevanagari(convertedDigits)) {
      return convertedDigits
    }

    val cleanDevanagari = convertedDigits.trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'')
    // Warm / query dictionaryManager word cache for Devanagari token
    val wordEntity =
      ContextualCorrectionEngine.lookupVerifiedWord(
        profileId = "hinglish",
        rawWord = cleanDevanagari,
        dictionaryManager = dictionaryManager,
        allowAlt = false,
      )

    val canonicalOverride = CANONICAL_ROMAN_HINDI_WORD_MAP[cleanDevanagari]
    if (canonicalOverride != null) {
      return canonicalOverride
    }
    if (wordEntity != null) {
      return wordEntity.targetOutput.lowercase(Locale.ROOT)
    }
    return transliterateDevanagariTokenToRoman(cleanDevanagari).lowercase(Locale.ROOT)
  }

  private fun applyCanonicalRomanHindiPhraseOverrides(phrase: String): String {
    if (phrase.isEmpty()) return phrase
    var res = phrase
    if (res.contains("dhanyawad", ignoreCase = true)) {
      res = RE_ROMAN_DHANYAWAD.replace(res, "dhanyavaad")
    }
    if (res.contains("dhanyavad", ignoreCase = true)) {
      res = RE_ROMAN_DHANYAVAD.replace(res, "dhanyavaad")
    }
    if (res.contains("pani", ignoreCase = true)) {
      res = RE_ROMAN_PANI.replace(res, "paani")
    }
    if (res.contains("chahie", ignoreCase = true)) {
      res = RE_ROMAN_CHAHIE.replace(res, "chahiye")
    }
    return res
  }

  private fun formatEnglish(
    rawText: String,
    language: VoiceLanguage,
    isFinal: Boolean,
    autoPunctuate: Boolean,
  ): String {
    var text = VoicePostProcessor.normalizeCodeSwitching(rawText.trim())
    text = VoicePostProcessor.normalizePunctuationSpacing(text)
    if (isFinal && autoPunctuate) {
      text = VoicePostProcessor.applyIntelligentPunctuation(text, language)
    }
    text = VoicePostProcessor.applyAutoCapitalization(text)
    return text.trim()
  }

  /**
   * Deterministic Devanagari-to-Roman Hindi fallback transliterator for out-of-dictionary
   * Devanagari words, implementing conversational Hindi schwa deletion, palatal glide insertion
   * (`िए`/`इए` -> `"iye"`), homorganic nasalization (`ं`/`ँ`), aspirated consonants, conjuncts
   * (`ज्ञ` -> `"gy"`), nukta consonants, and Devanagari digit conversion.
   */
  internal fun transliterateDevanagariTokenToRoman(token: String): String {
    if (token.isEmpty()) return token
    val normalizedToken = convertDevanagariDigitsToAscii(token)
    CANONICAL_ROMAN_HINDI_WORD_MAP[normalizedToken]?.let { return it }

    val sb = StringBuilder(normalizedToken.length * 2)
    var i = 0
    while (i < normalizedToken.length) {
      val c = normalizedToken[i]
      val next = if (i + 1 < normalizedToken.length) normalizedToken[i + 1] else '\u0000'
      val afterNext = if (i + 2 < normalizedToken.length) normalizedToken[i + 2] else '\u0000'

      // 1. Special conjunct 'ज्ञ' (ज + ् + ञ -> "gy")
      if (c == 'ज' && next == '\u094D' && afterNext == 'ञ') {
        sb.append("gy")
        val afterConjunct = if (i + 3 < normalizedToken.length) normalizedToken[i + 3] else '\u0000'
        val isWordFinal = i + 2 == normalizedToken.length - 1
        if (!isDevanagariMatraOrHalant(afterConjunct) && !isWordFinal) {
          sb.append('a')
        }
        i += 3
        continue
      }

      // 2. Check consonant + nukta combinations
      if (next == '\u093C') {
        val nuktaRoman =
          when (c) {
            'क' -> "q"
            'ख' -> "kh"
            'ग' -> "gh"
            'ज' -> "z"
            'ड' -> "d"
            'ढ' -> "dh"
            'फ' -> "f"
            else -> devanagariConsonantMap[c] ?: ""
          }
        sb.append(nuktaRoman)
        if (!isDevanagariMatraOrHalant(afterNext) && i + 2 < normalizedToken.length) {
          sb.append('a')
        }
        i += 2
        continue
      }

      // 3. Standard & precomposed consonants
      val consonantRoman = devanagariConsonantMap[c]
      if (consonantRoman != null) {
        sb.append(consonantRoman)
        // Inherent 'a' vowel unless followed by a matra, halant, or at the end of a multi-letter word (schwa deletion)
        val isWordFinal = i == normalizedToken.length - 1
        val isSingleCharWord = normalizedToken.length == 1
        if (!isDevanagariMatraOrHalant(next)) {
          if (!isWordFinal || isSingleCharWord) {
            sb.append('a')
          }
        }
        i++
        continue
      }

      // 4. Palatal glide rule: matra 'ि' (\u093F) or vowel 'इ' followed by 'ए' or 'य' -> "iye"
      if ((c == '\u093F' || c == 'इ') && (next == 'ए' || next == 'ऐ')) {
        sb.append(if (next == 'ऐ') "iyai" else "iye")
        i += 2
        continue
      }

      // 5. Homorganic nasal anusvara ('ं' \u0902)
      if (c == '\u0902') {
        val nasal =
          if (next == 'प' || next == 'फ' || next == 'ब' || next == 'भ' || next == 'म') {
            "m"
          } else {
            "n"
          }
        sb.append(nasal)
        i++
        continue
      }

      // 6. Vowels and dependent matras
      val vowelOrMatra = devanagariVowelAndMatraMap[c]
      if (vowelOrMatra != null) {
        sb.append(vowelOrMatra)
        i++
        continue
      }

      // 7. Halant / Virama suppresses inherent vowel
      if (c == '\u094D') {
        i++
        continue
      }

      // 8. Devanagari punctuation conversions
      if (c == '।' || c == '॥' || c == '\u0970') {
        sb.append('.')
        i++
        continue
      }

      // 9. Append only non-Devanagari characters
      if (c !in '\u0900'..'\u097F') {
        sb.append(c)
      }
      i++
    }
    return ensureZeroDevanagariChars(sb.toString())
  }

  private fun convertDevanagariDigitsToAscii(text: String): String {
    var hasDevanagariDigit = false
    for (c in text) {
      if (c in '\u0966'..'\u096F') {
        hasDevanagariDigit = true
        break
      }
    }
    if (!hasDevanagariDigit) return text
    val sb = StringBuilder(text.length)
    for (c in text) {
      if (c in '\u0966'..'\u096F') {
        sb.append(('0'.code + (c.code - 0x0966)).toChar())
      } else {
        sb.append(c)
      }
    }
    return sb.toString()
  }

  private fun ensureZeroDevanagariChars(text: String): String {
    if (!VoicePostProcessor.containsDevanagari(text)) return text
    val sb = StringBuilder(text.length)
    for (c in text) {
      when {
        c in '\u0966'..'\u096F' -> sb.append(('0'.code + (c.code - 0x0966)).toChar())
        c == '।' || c == '॥' || c == '\u0970' -> sb.append('.')
        c in '\u0900'..'\u097F' -> Unit // Strip any residual unmapped Devanagari codepoint
        else -> sb.append(c)
      }
    }
    return sb.toString()
  }

  private fun isDevanagariMatraOrHalant(c: Char): Boolean {
    return c == '\u094D' || c in '\u093E'..'\u094C' || c == '\u0902' || c == '\u0901' || c == '\u0903'
  }

  private val devanagariConsonantMap: Map<Char, String> =
    mapOf(
      'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
      'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
      'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
      'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
      'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
      'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
      'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
      'क़' to "q", 'ख़' to "kh", 'ग़' to "gh", 'ज़' to "z", 'ड़' to "d", 'ढ़' to "dh", 'फ़' to "f",
    )

  private val devanagariVowelAndMatraMap: Map<Char, String> =
    mapOf(
      // Independent vowels
      'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee",
      'उ' to "u", 'ऊ' to "oo", 'ऋ' to "ri",
      'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
      'ॲ' to "a", 'ऑ' to "o",
      // Dependent vowel signs (matras)
      '\u093E' to "a", // ा
      '\u093F' to "i", // ि
      '\u0940' to "i", // ी
      '\u0941' to "u", // ु
      '\u0942' to "oo", // ू
      '\u0943' to "ri", // ृ
      '\u0945' to "a", // ॅ
      '\u0947' to "e", // े
      '\u0948' to "ai", // ै
      '\u0949' to "o", // ॉ
      '\u094B' to "o", // ो
      '\u094C' to "au", // ौ
      '\u0902' to "n", // ं (anusvara)
      '\u0901' to "n", // ँ (chandrabindu)
      '\u0903' to "h", // ः (visarga)
    )

  /**
   * Canonical Devanagari -> Roman Hindi word lexicon covering required specification vocabulary,
   * common conversational Hindi words, postpositions, verbs, pronouns, numbers, and common
   * Devanagari-transcribed loanwords.
   */
  private val CANONICAL_ROMAN_HINDI_WORD_MAP: Map<String, String> =
    mapOf(
      // Required canonical prompt words & high-frequency variants
      "आप" to "aap",
      "कैसे" to "kaise",
      "हो" to "ho",
      "मैं" to "main",
      "मै" to "main",
      "ठीक" to "theek",
      "ठिक" to "theek",
      "हूँ" to "hoon",
      "हूं" to "hoon",
      "हुँ" to "hoon",
      "हुं" to "hoon",
      "तुम" to "tum",
      "क्या" to "kya",
      "कर" to "kar",
      "रहे" to "rahe",
      "रहा" to "raha",
      "रही" to "rahi",
      "मुझे" to "mujhe",
      "पानी" to "paani",
      "चाहिए" to "chahiye",
      "चाहिये" to "chahiye",
      "धन्यवाद" to "dhanyavaad",
      "नमस्ते" to "namaste",
      "नमस्कार" to "namaskar",
      "शुक्रिया" to "shukriya",
      "कृपया" to "kripya",

      // Pronouns & determiners
      "तू" to "tu",
      "तुझे" to "tujhe",
      "तेरा" to "tera",
      "तेरी" to "teri",
      "तेरे" to "tere",
      "मैंने" to "maine",
      "हमने" to "humne",
      "तुमने" to "tumne",
      "आपने" to "aapne",
      "उसने" to "usne",
      "उन्होंने" to "unhone",
      "इन्होंने" to "inhone",
      "उन्हें" to "unhein",
      "इन्हें" to "inhein",
      "अपना" to "apna",
      "अपनी" to "apni",
      "अपने" to "apne",
      "खुद" to "khud",
      "ख़ुद" to "khud",
      "यहाँ" to "yahan",
      "यहां" to "yahan",
      "वहाँ" to "wahan",
      "वहां" to "wahan",
      "कहाँ" to "kahan",
      "कहां" to "kahan",
      "जहाँ" to "jahan",
      "जहां" to "jahan",

      // Postpositions, conjunctions & particles
      "में" to "mein",
      "मे" to "mein",
      "पर" to "par",
      "से" to "se",
      "को" to "ko",
      "का" to "ka",
      "की" to "ki",
      "के" to "ke",
      "ने" to "ne",
      "तक" to "tak",
      "साथ" to "saath",
      "बाद" to "baad",
      "पहले" to "pehle",
      "लिए" to "liye",
      "लिये" to "liye",
      "अंदर" to "andar",
      "बाहर" to "bahar",
      "ऊपर" to "upar",
      "नीचे" to "neeche",
      "पास" to "paas",
      "दूर" to "door",
      "सामने" to "saamne",
      "पीछे" to "peeche",
      "बारे" to "baare",
      "तरह" to "tarah",
      "वजह" to "vajah",
      "और" to "aur",
      "या" to "ya",
      "लेकिन" to "lekin",
      "मगर" to "magar",
      "क्योंकि" to "kyunki",
      "क्योंकी" to "kyunki",
      "इसलिए" to "isliye",
      "इसलिये" to "isliye",
      "अगर" to "agar",
      "तो" to "to",
      "भी" to "bhi",
      "ही" to "hi",
      "सिर्फ" to "sirf",
      "सिर्फ़" to "sirf",
      "बस" to "bas",
      "जल्दी" to "jaldi",
      "धीरे" to "dheere",
      "हमेशा" to "hamesha",
      "कभी" to "kabhi",
      "शायद" to "shayad",
      "बिल्कुल" to "bilkul",
      "ज़रूर" to "zaroor",
      "जरूर" to "zaroor",
      "नहीं" to "nahi",
      "नही" to "nahi",
      "हाँ" to "haan",
      "हां" to "haan",
      "जी" to "ji",

      // Common verbs, polite imperatives & modals
      "चाहता" to "chahta",
      "चाहती" to "chahti",
      "चाहते" to "chahte",
      "सकता" to "sakta",
      "सकती" to "sakti",
      "सकते" to "sakte",
      "पड़ता" to "padta",
      "पड़ेगा" to "padega",
      "मिलेगा" to "milega",
      "आएगा" to "aayega",
      "आयेगा" to "aayega",
      "जाएगा" to "jaayega",
      "जायेगा" to "jaayega",
      "आओगे" to "aaoge",
      "जाओगे" to "jaoge",
      "करूंगा" to "karunga",
      "करूँगा" to "karunga",
      "जाऊंगा" to "jaunga",
      "जाऊँगा" to "jaunga",
      "आऊंगा" to "aaunga",
      "आऊँगा" to "aaunga",
      "खाऊंगा" to "khaunga",
      "खाऊँगा" to "khaunga",
      "दीजिए" to "dijiye",
      "दीजिये" to "dijiye",
      "लीजिए" to "lijiye",
      "लीजिये" to "lijiye",
      "कीजिए" to "kijiye",
      "कीजिये" to "kijiye",
      "बताइए" to "bataiye",
      "बताइये" to "bataiye",
      "चलिए" to "chaliye",
      "चलिये" to "chaliye",
      "आइए" to "aaiye",
      "आइये" to "aaiye",
      "जाइए" to "jaiye",
      "जाइये" to "jaiye",
      "बैठिए" to "baithiye",
      "रुकिए" to "rukiye",
      "सुनिए" to "suniye",
      "देखिए" to "dekhiye",
      "बोलिए" to "boliye",
      "रुको" to "ruko",
      "बैठो" to "baitho",
      "खाओ" to "khao",
      "पियो" to "piyo",
      "पियोगे" to "piyoge",
      "रहता" to "rehta",
      "रहती" to "rehti",
      "रहते" to "rehte",
      "चलते" to "chalte",
      "मिलते" to "milte",
      "पढ़ना" to "padhna",
      "लिखना" to "likhna",
      "खेलना" to "khelna",
      "खरीदना" to "kharidna",
      "भेजना" to "bhejna",
      "भेजो" to "bhejo",
      "बुलाओ" to "bulao",
      "पूछो" to "pucho",

      // Everyday nouns, numbers & English loanwords often returned in Devanagari by hi-IN ASR
      "दूध" to "doodh",
      "दवा" to "dawa",
      "दवाई" to "dawai",
      "अस्पताल" to "aspataal",
      "गाड़ी" to "gaadi",
      "रास्ता" to "raasta",
      "सड़क" to "sadak",
      "लड़का" to "ladka",
      "लड़की" to "ladki",
      "कपड़ा" to "kapda",
      "कपड़े" to "kapde",
      "मौसम" to "mausam",
      "बारिश" to "baarish",
      "गर्मी" to "garmi",
      "सर्दी" to "sardi",
      "बजे" to "baje",
      "घंटा" to "ghanta",
      "घंटे" to "ghante",
      "साल" to "saal",
      "महीना" to "mahina",
      "हफ्ता" to "hafta",
      "पैसे" to "paise",
      "रुपये" to "rupaye",
      "बढ़िया" to "badhiya",
      "चिंता" to "chinta",
      "अरे" to "arey",
      "एक" to "ek",
      "दो" to "do",
      "तीन" to "teen",
      "चार" to "chaar",
      "पाँच" to "paanch",
      "पांच" to "paanch",
      "छह" to "chhah",
      "सात" to "saat",
      "आठ" to "aath",
      "नौ" to "nau",
      "दस" to "das",
      "ऑफिस" to "office",
      "ऑफ़िस" to "office",
      "स्कूल" to "school",
      "मोबाइल" to "mobile",
      "फ़ोन" to "phone",
      "फोन" to "phone",
      "कॉल" to "call",
      "मैसेज" to "message",
      "मीटिंग" to "meeting",
      "टाइम" to "time",
      "मिनट" to "minute",
      "स्टेशन" to "station",
      "ट्रेन" to "train",
      "वीडियो" to "video",
      "फोटो" to "photo",
      "फ़ोटो" to "photo",
      "नंबर" to "number",
      "नम्बर" to "number",
      "टेंशन" to "tension",
      "प्लीज" to "please",
      "प्लीज़" to "please",
      "सॉरी" to "sorry",
      "ओके" to "okay",
    )

  private fun tokenizePreservingOrder(text: String): List<String> {
    return text
      .split(RE_TOKEN_SPLIT)
      .map { it.trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'') }
      .filter { it.isNotBlank() }
  }

  private val RE_TOKEN_SPLIT = Regex("[\\s,;:।॥?!.]+")
  private val RE_ROMAN_DHANYAWAD = Regex("\\bdhanyawad\\b", RegexOption.IGNORE_CASE)
  private val RE_ROMAN_DHANYAVAD = Regex("\\bdhanyavad\\b", RegexOption.IGNORE_CASE)
  private val RE_ROMAN_PANI = Regex("\\bpani\\b", RegexOption.IGNORE_CASE)
  private val RE_ROMAN_CHAHIE = Regex("\\bchahie\\b", RegexOption.IGNORE_CASE)
}
