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
    romanHinglishOutput: Boolean = false,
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

    // 4. Hindi / Hinglish Voice Recognition (hi-IN ASR -> Roman Hinglish or Devanagari)
    if (language.tag.startsWith("hi", ignoreCase = true)) {
      return if (romanHinglishOutput) {
        formatRomanHinglish(
          rawText = trimmed,
          isFinal = isFinal,
          autoPunctuate = autoPunctuate,
          dictionaryManager = dictionaryManager,
          acousticConfidence = acousticConfidence,
        )
      } else {
        formatDevanagariHindi(
          rawText = trimmed,
          language = language,
          isFinal = isFinal,
          autoPunctuate = autoPunctuate,
        )
      }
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

  /**
   * Formats spoken Hindi (`hi-IN`) into natural **Roman Hinglish** using verified Phase 2
   * `hinglish` phrases and words (`HindiHinglishDatasetProvider`), plus deterministic Devanagari
   * phonetic transliteration for any out-of-dictionary Devanagari tokens.
   *
   * Verified examples:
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
    var text = VoicePostProcessor.normalizePunctuationSpacing(rawText.trim())
    if (text.isEmpty()) return ""

    val hadQuestionMark = text.endsWith("?")
    val hadExclamation = text.endsWith("!")
    val hadPeriod = text.endsWith(".") || text.endsWith("।") || text.endsWith("॥")

    val allowAlt =
      acousticConfidence < 0f || acousticConfidence >= ContextualCorrectionEngine.DEFAULT_CONFIDENCE_THRESHOLD
    val tokens = tokenizePreservingOrder(text)
    if (tokens.isEmpty()) return text

    val normalizedSentence = tokens.joinToString(" ").lowercase(Locale.ROOT)
    val fullPhrase =
      ContextualCorrectionEngine.lookupVerifiedPhrase(
        profileId = "hinglish",
        rawPhrase = normalizedSentence,
        dictionaryManager = dictionaryManager,
        allowAlt = allowAlt,
      )

    var detectedQuestionFromPhrase = false
    var romanText: String

    if (fullPhrase != null) {
      romanText = fullPhrase.targetOutputPhrase
      detectedQuestionFromPhrase = fullPhrase.isInterrogative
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
          if (matchedPhrase.isInterrogative) detectedQuestionFromPhrase = true
          i += spanLen
          continue
        }

        val token = tokens[i]
        val wordEntity =
          ContextualCorrectionEngine.lookupVerifiedWord(
            profileId = "hinglish",
            rawWord = token,
            dictionaryManager = dictionaryManager,
            allowAlt = allowAlt,
          )
        if (wordEntity != null) {
          outputParts.add(wordEntity.targetOutput.lowercase(Locale.ROOT))
        } else if (VoicePostProcessor.containsDevanagari(token)) {
          outputParts.add(transliterateDevanagariTokenToRoman(token))
        } else {
          outputParts.add(token)
        }
        i++
      }
      romanText = outputParts.joinToString(" ")
    }

    val isQuestion =
      hadQuestionMark ||
        detectedQuestionFromPhrase ||
        VoicePostProcessor.detectQuestionIntent(rawText, VoiceLanguage.Hindi) ||
        VoicePostProcessor.detectQuestionIntent(romanText, VoiceLanguage.Hindi)

    // Strip any trailing danda or punctuation before re-applying consistent Roman punctuation
    romanText = romanText.trimEnd('?', '!', '.', '।', '॥', ',').trim()
    romanText = VoicePostProcessor.applyAutoCapitalization(romanText)

    when {
      hadQuestionMark || (isFinal && autoPunctuate && isQuestion) -> romanText = "$romanText?"
      hadExclamation -> romanText = "$romanText!"
      hadPeriod || (isFinal && autoPunctuate) -> romanText = "$romanText."
    }

    return romanText.trim()
  }

  private fun formatDevanagariHindi(
    rawText: String,
    language: VoiceLanguage,
    isFinal: Boolean,
    autoPunctuate: Boolean,
  ): String {
    var text = VoicePostProcessor.normalizePunctuationSpacing(rawText.trim())
    if (isFinal && autoPunctuate) {
      text = VoicePostProcessor.applyIntelligentPunctuation(text, language)
    }
    return text.trim()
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
   * Deterministic Devanagari-to-Roman Hinglish fallback transliterator for out-of-dictionary
   * Devanagari words, implementing standard conversational Hindi schwa deletion at word end.
   */
  internal fun transliterateDevanagariTokenToRoman(token: String): String {
    if (token.isEmpty()) return token
    val sb = StringBuilder(token.length * 2)
    var i = 0
    while (i < token.length) {
      val c = token[i]
      val next = if (i + 1 < token.length) token[i + 1] else '\u0000'

      // Check consonant + nukta combinations first
      if (next == '\u093C') {
        val nuktaRoman =
          when (c) {
            'क' -> "q"
            'ख' -> "kh"
            'ग' -> "gh"
            'ज' -> "z"
            'ड' -> "r"
            'ढ' -> "rh"
            'फ' -> "f"
            else -> devanagariConsonantMap[c] ?: ""
          }
        sb.append(nuktaRoman)
        val afterNukta = if (i + 2 < token.length) token[i + 2] else '\u0000'
        if (!isDevanagariMatraOrHalant(afterNukta) && i + 2 < token.length) {
          sb.append('a')
        }
        i += 2
        continue
      }

      val consonantRoman = devanagariConsonantMap[c]
      if (consonantRoman != null) {
        sb.append(consonantRoman)
        // Inherent 'a' vowel unless followed by a matra, halant, or at the end of a multi-letter word (schwa deletion)
        val isWordFinal = i == token.length - 1
        val isSingleCharWord = token.length == 1
        if (!isDevanagariMatraOrHalant(next)) {
          if (!isWordFinal || isSingleCharWord) {
            sb.append('a')
          }
        }
        i++
        continue
      }

      val vowelOrMatra = devanagariVowelAndMatraMap[c]
      if (vowelOrMatra != null) {
        sb.append(vowelOrMatra)
        i++
        continue
      }

      if (c == '\u094D') {
        // Halant / Virama suppresses inherent vowel
        i++
        continue
      }

      if (c !in '\u0900'..'\u097F') {
        sb.append(c)
      }
      i++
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
      'क़' to "q", 'ख़' to "kh", 'ग़' to "gh", 'ज़' to "z", 'ड़' to "r", 'ढ़' to "rh", 'फ़' to "f",
    )

  private val devanagariVowelAndMatraMap: Map<Char, String> =
    mapOf(
      // Independent vowels
      'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee",
      'उ' to "u", 'ऊ' to "oo", 'ऋ' to "ri",
      'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au",
      // Dependent vowel signs (matras)
      '\u093E' to "a", // ा
      '\u093F' to "i", // ि
      '\u0940' to "i", // ी
      '\u0941' to "u", // ु
      '\u0942' to "oo", // ू
      '\u0943' to "ri", // ृ
      '\u0947' to "e", // े
      '\u0948' to "ai", // ै
      '\u094B' to "o", // ो
      '\u094C' to "au", // ौ
      '\u0902' to "n", // ं (anusvara)
      '\u0901' to "n", // ँ (chandrabindu)
      '\u0903' to "h", // ः (visarga)
    )

  private fun tokenizePreservingOrder(text: String): List<String> {
    return text
      .split(RE_TOKEN_SPLIT)
      .map { it.trim('?', '!', '.', '।', '॥', ',', ';', ':', '"', '\'') }
      .filter { it.isNotBlank() }
  }

  private val RE_TOKEN_SPLIT = Regex("[\\s,;:।॥?!.]+")
}
