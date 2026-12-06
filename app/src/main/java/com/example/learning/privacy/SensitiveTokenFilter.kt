package com.example.learning.privacy

import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.ln

/**
 * Reason why a candidate word or short phrase was rejected by [SensitiveTokenFilter].
 * Never carries raw user text so diagnostic metadata cannot leak typed content.
 */
enum class TokenRejectionReason {
  EMPTY_OR_BLANK,
  TOO_SHORT,
  TOO_LONG,
  MULTI_SENTENCE_OR_TRANSCRIPT,
  EMAIL_ADDRESS,
  URL_OR_DOMAIN,
  OTP_OR_NUMERIC_CODE,
  PHONE_NUMBER,
  CREDIT_CARD_OR_PAYMENT,
  API_KEY_OR_AUTH_TOKEN,
  PASSWORD_OR_CREDENTIAL_PATTERN,
  HIGH_ENTROPY_CREDENTIAL,
  UNSAFE_CHARACTERS,
}

@Immutable
data class TokenFilterDecision(
  val allowed: Boolean,
  val rejectionReason: TokenRejectionReason? = null,
)

/**
 * Conservative, 100% offline, deterministic content-level privacy filter for Personal Learning.
 *
 * Design Principles:
 * - When uncertain, reject rather than risk persisting sensitive data.
 * - Rejects OTPs, phone numbers, email addresses, URLs/domains/IPs, credit/debit card numbers,
 *   API keys, JWTs, bearer/auth tokens, password-like strings, mixed alphanumeric credentials,
 *   and high-entropy random tokens.
 * - Rejects full sentences, paragraphs, raw messages, and raw voice transcripts.
 * - Preserves normal linguistic vocabulary across English, Bengali Unicode (including matras,
 *   hasanta, nukta, ZWJ/ZWNJ), Banglish, and Hindi/Hinglish (Devanagari & Roman).
 * - Zero logging of candidate tokens or phrases.
 */
object SensitiveTokenFilter {

  const val MIN_TOKEN_LENGTH = 2
  const val MAX_TOKEN_LENGTH = 36
  const val MAX_PHRASE_WORDS = 3
  const val MAX_PHRASE_LENGTH = 80

  // Precompiled patterns — zero per-keystroke Regex compilation
  private val RE_WHITESPACE = Regex("\\s")
  private val RE_SPLIT_SPACES = Regex(" +")
  private val RE_SENTENCE_OR_PARAGRAPH_MARKERS = Regex("[\\r\\n\\t.?!;।॥]")
  private val RE_EMAIL = Regex("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$")
  private val RE_URL_SCHEME_OR_WWW =
    Regex("(?i)(https?://|ftp://|file://|ws://|wss://|mailto:|tel:|www\\.|://)")
  private val RE_DOMAIN_TLD =
    Regex(
      "(?i)^[a-z0-9](?:[a-z0-9\\-]{0,61}[a-z0-9])?(?:\\.[a-z0-9\\-]{1,63})*\\.(?:com|org|net|edu|gov|io|co|ai|app|dev|bd|in|uk|us|ca|au|de|fr|jp|me|xyz|info|biz|bank|pay|shop|site|online|cloud|tech|tv|gg)(?:/.*)?$"
    )
  private val RE_IPV4 = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{1,5})?$")
  private val RE_IPV6 = Regex("^[0-9a-fA-F:]{2,39}$")
  private val RE_CARD_EXPIRY = Regex("^(?:0[1-9]|1[0-2])[/\\-](?:\\d{2}|20\\d{2})$")
  private val RE_PHONE_CANDIDATE =
    Regex("^[+]?[\\d\\u09E6-\\u09EF\\u0966-\\u096F][\\d\\u09E6-\\u09EF\\u0966-\\u096F\\-(). ]{5,20}$")
  private val RE_OTP_PREFIXED =
    Regex("(?i)^(?:g|otp|pin|code|ver|auth|sms)[\\-_]?\\d{4,8}$")
  private val RE_HYPHENATED_DIGITS =
    Regex("^[\\d\\u09E6-\\u09EF\\u0966-\\u096F]{2,6}(?:[\\- ][\\d\\u09E6-\\u09EF\\u0966-\\u096F]{2,6})+$")
  private val RE_KNOWN_SECRET_PREFIX =
    Regex(
      "^(?:sk_(?:live|test)_[A-Za-z0-9]{8,}|pk_(?:live|test)_[A-Za-z0-9]{8,}|rk_(?:live|test)_[A-Za-z0-9]{8,}|AIza[0-9A-Za-z\\-_]{16,}|gh[pousr]_[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{16,}|A(?:KIA|SIA)[0-9A-Z]{16}|xox[baprs]-[0-9A-Za-z\\-]{10,}|ya29\\.[0-9A-Za-z\\-_]+|eyJ[A-Za-z0-9\\-_]{8,}\\.[A-Za-z0-9\\-_]{8,}(?:\\.[A-Za-z0-9\\-_]*)?|sq0[a-z]{3}-[0-9A-Za-z\\-_]{16,}|SG\\.[A-Za-z0-9\\-_]{16,}|glpat-[A-Za-z0-9\\-_]{16,}|npm_[A-Za-z0-9]{16,})$"
    )
  private val RE_HEX_SECRET = Regex("^[0-9a-fA-F]{16,}$")
  private val RE_BASE64_TOKEN = Regex("^[A-Za-z0-9+/\\-_]{16,}={1,2}$")
  private val RE_BEARER_OR_KEY_ASSIGNMENT =
    Regex("(?i)^(?:bearer|basic|token|apikey|api_key|secret|password|passwd|pwd)[:=].+")

  /**
   * Fast boolean check for whether a single word token is safe to consider for Personal Learning.
   */
  fun isSafeTokenToLearn(rawToken: String?): Boolean = evaluateToken(rawToken).allowed

  /**
   * Fast boolean check for whether a short 2..3 word phrase is safe to consider for Personal Learning.
   * Explicitly rejects full sentences, paragraphs, raw messages, and raw voice transcripts.
   */
  fun isSafePhraseToLearn(rawPhrase: String?): Boolean = evaluatePhrase(rawPhrase).allowed

  /**
   * Evaluates a single candidate token conservatively.
   * Never logs or embeds [rawToken] in the returned [TokenFilterDecision].
   */
  fun evaluateToken(rawToken: String?): TokenFilterDecision {
    if (rawToken.isNullOrBlank()) {
      return TokenFilterDecision(false, TokenRejectionReason.EMPTY_OR_BLANK)
    }

    // Reject control characters, newlines, tabs, or multi-word strings immediately
    if (RE_SENTENCE_OR_PARAGRAPH_MARKERS.containsMatchIn(rawToken)) {
      // Allow domain/URL/email checks to classify accurately if no whitespace/newline
      if (rawToken.contains('\n') || rawToken.contains('\r') || rawToken.contains('\t')) {
        return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
      }
    }

    val token = rawToken.trim()
    if (token.isEmpty()) {
      return TokenFilterDecision(false, TokenRejectionReason.EMPTY_OR_BLANK)
    }

    // Reject multi-word text (phone numbers/cards with spaces are classified first)
    if (RE_WHITESPACE.containsMatchIn(token)) {
      classifyStructuredSensitiveString(token)?.let { return TokenFilterDecision(false, it) }
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    // Classify structured sensitive secrets/identifiers BEFORE length checks so long tokens
    // (like JWTs, URLs, or API keys) receive precise rejection reasons
    classifyStructuredSensitiveString(token)?.let { return TokenFilterDecision(false, it) }

    if (token.length < MIN_TOKEN_LENGTH) {
      return TokenFilterDecision(false, TokenRejectionReason.TOO_SHORT)
    }
    if (token.length > MAX_TOKEN_LENGTH) {
      return TokenFilterDecision(false, TokenRejectionReason.TOO_LONG)
    }

    // Reject any sentence/clause punctuation inside a single token
    if (RE_SENTENCE_OR_PARAGRAPH_MARKERS.containsMatchIn(token)) {
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    // Inspect character classes & mixed-alphanumeric/symbol credential indicators
    var hasLetter = false
    var hasAsciiLetter = false
    var hasUpperAscii = false
    var hasLowerAscii = false
    var hasAnyDigit = false
    var hasIndicLetter = false
    var apostropheCount = 0
    var hyphenCount = 0

    for (i in token.indices) {
      val ch = token[i]
      val code = ch.code

      if (isAnyDigit(ch)) {
        hasAnyDigit = true
        continue
      }

      if (ch in 'A'..'Z') {
        hasLetter = true
        hasAsciiLetter = true
        hasUpperAscii = true
        continue
      }
      if (ch in 'a'..'z') {
        hasLetter = true
        hasAsciiLetter = true
        hasLowerAscii = true
        continue
      }

      // Allow Bengali (\u0980..\u09FF excluding currency/digits) and Devanagari (\u0900..\u097F excluding danda/digits)
      if (isAllowedIndicWordChar(ch)) {
        hasLetter = true
        hasIndicLetter = true
        continue
      }

      // Allow standard Unicode letters & combining marks (for accents/diacritics)
      if (ch.isLetter() || isCombiningMark(ch)) {
        hasLetter = true
        continue
      }

      // Allow internal apostrophe for English contractions (e.g., "don't", "I'm")
      if ((ch == '\'' || ch == '\u2019') && i > 0 && i < token.lastIndex) {
        apostropheCount++
        if (apostropheCount > 1) {
          return TokenFilterDecision(false, TokenRejectionReason.UNSAFE_CHARACTERS)
        }
        continue
      }

      // Allow single internal hyphen between pure letters (e.g., "well-known")
      if (ch == '-' && i > 0 && i < token.lastIndex) {
        hyphenCount++
        if (hyphenCount > 1) {
          return TokenFilterDecision(false, TokenRejectionReason.PASSWORD_OR_CREDENTIAL_PATTERN)
        }
        continue
      }

      // Any credential/password symbol (!@#$%^&*+=~|\/<>[]{}:"`, etc.) is rejected conservatively
      if (isCredentialSymbol(ch)) {
        return TokenFilterDecision(false, TokenRejectionReason.PASSWORD_OR_CREDENTIAL_PATTERN)
      }

      return TokenFilterDecision(false, TokenRejectionReason.UNSAFE_CHARACTERS)
    }

    if (!hasLetter) {
      return if (hasAnyDigit) {
        TokenFilterDecision(false, TokenRejectionReason.OTP_OR_NUMERIC_CODE)
      } else {
        TokenFilterDecision(false, TokenRejectionReason.UNSAFE_CHARACTERS)
      }
    }

    // Conservative rule: reject any token mixing letters and digits (e.g., "Pass123", "User99", "a7f9k2")
    if (hasAnyDigit) {
      return TokenFilterDecision(false, TokenRejectionReason.PASSWORD_OR_CREDENTIAL_PATTERN)
    }

    // Check high-entropy / random mixed-case credential patterns on ASCII tokens
    if (hasAsciiLetter && !hasIndicLetter && hasUpperAscii && hasLowerAscii) {
      if (isHighEntropyMixedCaseCredential(token)) {
        return TokenFilterDecision(false, TokenRejectionReason.HIGH_ENTROPY_CREDENTIAL)
      }
    }

    return TokenFilterDecision(allowed = true, rejectionReason = null)
  }

  /**
   * Evaluates a short phrase (strictly 2..[MAX_PHRASE_WORDS] words).
   * Explicitly rejects full sentences, paragraphs, raw messages, and raw voice transcripts.
   */
  fun evaluatePhrase(rawPhrase: String?): TokenFilterDecision {
    if (rawPhrase.isNullOrBlank()) {
      return TokenFilterDecision(false, TokenRejectionReason.EMPTY_OR_BLANK)
    }

    if (rawPhrase.contains('\n') || rawPhrase.contains('\r') || rawPhrase.contains('\t')) {
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    val trimmed = rawPhrase.trim()
    if (trimmed.length > MAX_PHRASE_LENGTH) {
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    // Check whole phrase against structured patterns first (e.g., spaced card numbers or phone numbers)
    classifyStructuredSensitiveString(trimmed)?.let { return TokenFilterDecision(false, it) }

    // Reject sentence terminators, commas, colons, or semicolons (no full sentences/messages)
    if (RE_SENTENCE_OR_PARAGRAPH_MARKERS.containsMatchIn(trimmed) ||
      trimmed.contains(',') ||
      trimmed.contains(':')
    ) {
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    val words = trimmed.split(RE_SPLIT_SPACES).filter { it.isNotEmpty() }
    if (words.size < 2 || words.size > MAX_PHRASE_WORDS) {
      return TokenFilterDecision(false, TokenRejectionReason.MULTI_SENTENCE_OR_TRANSCRIPT)
    }

    for (word in words) {
      val wordDecision = evaluateToken(word)
      if (!wordDecision.allowed) {
        return wordDecision
      }
    }

    return TokenFilterDecision(allowed = true, rejectionReason = null)
  }

  private fun classifyStructuredSensitiveString(text: String): TokenRejectionReason? {
    // 1. Bearer / key=value / auth headers
    if (RE_BEARER_OR_KEY_ASSIGNMENT.matches(text)) {
      return TokenRejectionReason.API_KEY_OR_AUTH_TOKEN
    }
    if (text.startsWith("Bearer ", ignoreCase = true) || text.startsWith("Basic ", ignoreCase = true)) {
      return TokenRejectionReason.API_KEY_OR_AUTH_TOKEN
    }

    // 2. Known API key, cloud secret, GitHub token, Slack token, JWT, hex secret, or Base64 token
    if (RE_KNOWN_SECRET_PREFIX.matches(text) || RE_BASE64_TOKEN.matches(text)) {
      return TokenRejectionReason.API_KEY_OR_AUTH_TOKEN
    }
    if (RE_HEX_SECRET.matches(text) && containsBothDigitsAndHexLetters(text)) {
      return TokenRejectionReason.API_KEY_OR_AUTH_TOKEN
    }

    // 3. Email addresses (including partial "@domain" or handles containing '@')
    if (text.contains('@')) {
      return TokenRejectionReason.EMAIL_ADDRESS
    }
    if (RE_EMAIL.matches(text)) {
      return TokenRejectionReason.EMAIL_ADDRESS
    }

    // 4. URLs, URIs, domains, paths, and IP addresses
    if (RE_URL_SCHEME_OR_WWW.containsMatchIn(text) || RE_DOMAIN_TLD.matches(text) || RE_IPV4.matches(text)) {
      return TokenRejectionReason.URL_OR_DOMAIN
    }
    if (text.contains(':') && RE_IPV6.matches(text) && text.count { it == ':' } >= 2) {
      return TokenRejectionReason.URL_OR_DOMAIN
    }
    if (text.contains('/') && !RE_CARD_EXPIRY.matches(text) && !text.contains(' ')) {
      return TokenRejectionReason.URL_OR_DOMAIN
    }

    // 5. Credit/debit card numbers and card expiry dates
    if (RE_CARD_EXPIRY.matches(text)) {
      return TokenRejectionReason.CREDIT_CARD_OR_PAYMENT
    }
    val extractedDigits = extractNormalizedAsciiDigits(text)
    val onlyCardChars = text.all { isAnyDigit(it) || it == ' ' || it == '-' }
    if (onlyCardChars && extractedDigits.length in 13..19) {
      return TokenRejectionReason.CREDIT_CARD_OR_PAYMENT
    }

    // 6. Phone numbers (international '+' prefix or 7..15 digits with phone formatting)
    if (RE_PHONE_CANDIDATE.matches(text)) {
      val startsWithPlus = text.startsWith('+')
      if ((startsWithPlus && extractedDigits.length in 7..15) ||
        (!startsWithPlus && extractedDigits.length in 10..15)
      ) {
        return TokenRejectionReason.PHONE_NUMBER
      }
    }

    // 7. OTP & numeric verification codes (4..9 pure digits, hyphenated digit groups, or G-123456)
    if (RE_OTP_PREFIXED.matches(text) || RE_HYPHENATED_DIGITS.matches(text)) {
      return TokenRejectionReason.OTP_OR_NUMERIC_CODE
    }
    if (extractedDigits.isNotEmpty() && text.all { isAnyDigit(it) }) {
      return TokenRejectionReason.OTP_OR_NUMERIC_CODE
    }

    return null
  }

  private fun isHighEntropyMixedCaseCredential(token: String): Boolean {
    if (token.length < 8) return false
    var lowerToUpperTransitions = 0
    var totalCaseTransitions = 0
    for (i in 1 until token.length) {
      val prev = token[i - 1]
      val curr = token[i]
      if (prev.isLetter() && curr.isLetter()) {
        if (prev.isLowerCase() && curr.isUpperCase()) {
          lowerToUpperTransitions++
          totalCaseTransitions++
        } else if (prev.isUpperCase() && curr.isLowerCase()) {
          totalCaseTransitions++
        }
      }
    }
    // Natural words like "Bangladesh" (0 lower->upper) or "ComposeSwift" / "McDonald" (1 lower->upper)
    // remain allowed; random mixed-case passwords/keys like "xKmPqRtVz" or "aBcDeFgH" are rejected.
    if (lowerToUpperTransitions >= 3 || totalCaseTransitions >= 5) {
      return true
    }
    if (token.length >= 10 && lowerToUpperTransitions >= 2) {
      val entropy = computeShannonEntropy(token)
      if (entropy >= 3.2) return true
    }
    return false
  }

  private fun computeShannonEntropy(text: String): Double {
    if (text.isEmpty()) return 0.0
    val counts = IntArray(128)
    var total = 0
    for (ch in text) {
      val code = ch.code
      if (code in 0..127) {
        counts[code]++
        total++
      }
    }
    if (total == 0) return 0.0
    var entropy = 0.0
    val ln2 = ln(2.0)
    for (count in counts) {
      if (count > 0) {
        val p = count.toDouble() / total.toDouble()
        entropy -= p * (ln(p) / ln2)
      }
    }
    return entropy
  }

  private fun containsBothDigitsAndHexLetters(text: String): Boolean {
    var hasDigit = false
    var hasHexLetter = false
    for (ch in text) {
      if (ch in '0'..'9') hasDigit = true
      if (ch in 'a'..'f' || ch in 'A'..'F') hasHexLetter = true
      if (hasDigit && hasHexLetter) return true
    }
    return false
  }

  private fun isAnyDigit(ch: Char): Boolean {
    val code = ch.code
    return (ch in '0'..'9') ||
      (code in 0x09E6..0x09EF) || // Bengali digits ০..৯
      (code in 0x0966..0x096F) || // Devanagari digits ०..९
      ch.isDigit()
  }

  private fun extractNormalizedAsciiDigits(text: String): String {
    val sb = StringBuilder()
    for (ch in text) {
      val code = ch.code
      when {
        ch in '0'..'9' -> sb.append(ch)
        code in 0x09E6..0x09EF -> sb.append(('0'.code + (code - 0x09E6)).toChar())
        code in 0x0966..0x096F -> sb.append(('0'.code + (code - 0x0966)).toChar())
      }
    }
    return sb.toString()
  }

  private fun isAllowedIndicWordChar(ch: Char): Boolean {
    val code = ch.code
    if (code == 0x200C || code == 0x200D) return true // ZWNJ / ZWJ for Bengali/Devanagari conjuncts
    // Bengali block excluding digits (09E6..09EF) and currency/fraction symbols (09F2..09FB)
    if (code in 0x0980..0x09FF && code !in 0x09E6..0x09EF && code !in 0x09F2..0x09FB) return true
    // Devanagari block excluding danda (0964, 0965), digits (0966..096F), abbreviation (0970)
    if (code in 0x0900..0x097F && code != 0x0964 && code != 0x0965 && code !in 0x0966..0x0970) return true
    return false
  }

  private fun isCombiningMark(ch: Char): Boolean {
    val type = Character.getType(ch)
    return type == Character.NON_SPACING_MARK.toInt() ||
      type == Character.COMBINING_SPACING_MARK.toInt() ||
      type == Character.ENCLOSING_MARK.toInt()
  }

  private fun isCredentialSymbol(ch: Char): Boolean {
    return ch in "!@#\$%^&*+=~|\\/<>[]{}:\"`_,;()?"
  }
}
