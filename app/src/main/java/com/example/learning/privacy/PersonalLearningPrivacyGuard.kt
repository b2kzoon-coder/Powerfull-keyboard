package com.example.learning.privacy

import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Immutable
import java.util.Locale

/**
 * Reason why an input field or runtime condition blocks Personal Learning.
 * Never embeds field hint text, package secrets, or user input content.
 */
enum class FieldRejectionReason {
  DIRECT_BOOT_LOCKED,
  LEARNING_DISABLED_OR_PAUSED,
  MISSING_EDITOR_INFO,
  NO_PERSONALIZED_LEARNING_FLAG,
  NO_SUGGESTIONS_FLAG,
  PASSWORD_FIELD,
  EMAIL_FIELD,
  PHONE_FIELD,
  NUMERIC_OR_OTP_FIELD,
  URI_OR_URL_FIELD,
  INCOGNITO_OR_PRIVATE_MODE,
  SENSITIVE_PRIVATE_IME_OPTIONS,
  BANKING_OR_PAYMENT_FIELD,
  SENSITIVE_HINT_OR_METADATA,
}

@Immutable
data class LearningFieldDecision(
  val allowed: Boolean,
  val rejectionReason: FieldRejectionReason? = null,
)

@Immutable
data class LearningGateDecision(
  val allowed: Boolean,
  val fieldRejectionReason: FieldRejectionReason? = null,
  val tokenRejectionReason: TokenRejectionReason? = null,
)

/**
 * Centralized, offline, zero-logging Privacy Guard for the Personal Learning System.
 *
 * Responsibilities:
 * 1. Enforces Direct Boot unlock safety via [DirectBootGuard].
 * 2. Inspects [EditorInfo] flags (`IME_FLAG_NO_PERSONALIZED_LEARNING`, `TYPE_TEXT_FLAG_NO_SUGGESTIONS`,
 *    `inputType` classes/variations, `privateImeOptions`, `extras`, and field metadata) to block
 *    all sensitive, private, incognito, banking, payment, password, email, phone, numeric, OTP,
 *    and URL/URI fields.
 * 3. Preserves existing IME sensitive-field behavior via [isSensitiveInputField].
 * 4. Composes field-level protection with [SensitiveTokenFilter] for end-to-end fail-closed gating.
 * 5. Never logs typed words, corrections, voice transcripts, phrases, or sensitive field content.
 */
object PersonalLearningPrivacyGuard {

  /**
   * Matches `EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING` (introduced in API 26).
   * Checked via constant bitmask so protection works cleanly across all supported API levels (24+).
   */
  const val IME_FLAG_NO_PERSONALIZED_LEARNING_MASK: Int = 0x01000000

  /**
   * Architectural invariant: Personal Learning components must never log raw user text.
   */
  const val LOGGING_RAW_USER_TEXT_PROHIBITED: Boolean = true

  /**
   * Canonical local-only storage artifact names excluded from Android Auto Backup and
   * Device-to-Device Transfer in `backup_rules.xml` and `data_extraction_rules.xml`.
   */
  val EXCLUDED_BACKUP_DATABASE_PATHS: List<String> =
    listOf(
      "personal_learning.db",
      "personal_learning.db-wal",
      "personal_learning.db-shm",
      "personal_learning.db-journal",
    )

  const val EXCLUDED_BACKUP_PREFS_PATH: String = "personal_learning_prefs.xml"
  const val EXCLUDED_BACKUP_STATE_DIR: String = "personal_learning"
  const val EXCLUDED_BACKUP_EXPORTS_DIR: String = "personal_learning_exports"

  // Word-boundary sensitive metadata regexes (prevents false positives like "shipping_address" or "user_opinion")
  private val RE_INCOGNITO_OPTION =
    Regex(
      "(?:^|[^a-z0-9])(incognito|private.?brows\\w*|private.?mode|no.?learning|no.?personalized.?learning|nopersonalizedlearning|nolearning|ephemeral|secret.?chat|nm|nomicrophonekey)(?:$|[^a-z0-9])"
    )

  private val RE_BANKING_OR_PAYMENT_METADATA =
    Regex(
      "(?:^|[^a-z0-9])(credit.?card|debit.?card|card.?number|card.?num|cardholder|cvv|cvc|ccv|iban|swift.?code|routing.?number|bank.?account|account.?number|ifsc|upi.?pin|mpin|tpin|bkash|nagad|banking|payment.?pin|wallet.?pin|ssn|nid.?number)(?:$|[^a-z0-9])"
    )

  private val RE_SENSITIVE_HINT_KEYWORDS =
    Regex(
      "(?:^|[^a-z0-9])(password|passcode|passphrase|pin|otp|totp|2fa|mfa|verification.?code|security.?code|cvv|cvc|credit.?card|debit.?card|card.?number|secret|auth.?token|bearer.?token|access.?token|api.?key|private.?key|recovery.?phrase|seed.?phrase)(?:$|[^a-z0-9])"
    )

  private val RE_SENSITIVE_PRIVATE_IME_OPTIONS =
    Regex(
      "(?:^|[^a-z0-9])(password|passcode|pin|otp|token|secret|sensitive|banking|payment|financial|credit|debit|card|cvv|cvc|no.?suggest\\w*|nosuggest\\w*|disable.?learning|private.?input)(?:$|[^a-z0-9])"
    )

  private val RE_SENSITIVE_BANKING_PACKAGES =
    Regex(
      "(?:^|[._\\-])(?:[a-z0-9]*banking|[a-z0-9]*bank|[a-z0-9]*wallet|bkash|nagad|upay|paytm|phonepe|gpay|paypal|venmo|cashapp|stripe|chase|citi|hsbc|barclays|keepass|bitwarden|1password|onepassword|lastpass|dashlane|protonpass|authenticator|authy|torbrowser|duckduckgo)(?:$|[._\\-])"
    )

  private val INCOGNITO_EXTRA_KEYS =
    listOf(
      "incognito",
      "is_incognito",
      "isIncognito",
      "private_mode",
      "noPersonalizedLearning",
      "no_personalized_learning",
      "com.google.android.inputmethod.latin.incognito",
      "com.android.chrome.incognito",
    )

  /**
   * Drop-in sensitive field check used by `PersonalKeyboardService.isSensitiveInputField`.
   *
   * Preserves all existing v2.0.4 sensitive-field detections while adding:
   * - `EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING` (incognito / private browsing)
   * - Incognito/private `privateImeOptions` & `extras`
   * - Banking/payment field metadata
   *
   * Note: Deliberately does NOT treat `TYPE_TEXT_FLAG_NO_SUGGESTIONS` as a global IME sensitive
   * field so normal keyboard UX/behavior in apps that set `NO_SUGGESTIONS` remains preserved;
   * Personal Learning itself strictly rejects `TYPE_TEXT_FLAG_NO_SUGGESTIONS` in [evaluateInputField].
   */
  fun isSensitiveInputField(editorInfo: EditorInfo?): Boolean {
    if (editorInfo == null) return false

    if (hasNoPersonalizedLearningFlag(editorInfo)) {
      return true
    }

    val inputType = editorInfo.inputType
    if (inputType == InputType.TYPE_NULL) return true
    val inputClass = inputType and InputType.TYPE_MASK_CLASS
    val variation = inputType and InputType.TYPE_MASK_VARIATION

    if (
      inputClass == InputType.TYPE_CLASS_NUMBER ||
        inputClass == InputType.TYPE_CLASS_PHONE ||
        inputClass == InputType.TYPE_CLASS_DATETIME
    ) {
      return true
    }

    if (inputClass == InputType.TYPE_CLASS_TEXT) {
      if (
        variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
          variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
          variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
          variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
          variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
          variation == InputType.TYPE_TEXT_VARIATION_URI ||
          variation == InputType.TYPE_TEXT_VARIATION_FILTER
      ) {
        return true
      }
    }

    if (hasIncognitoExtras(editorInfo)) {
      return true
    }

    val privateOpts = editorInfo.privateImeOptions?.lowercase(Locale.ROOT).orEmpty()
    if (privateOpts.isNotEmpty() &&
      (RE_INCOGNITO_OPTION.containsMatchIn(privateOpts) ||
        RE_SENSITIVE_PRIVATE_IME_OPTIONS.containsMatchIn(privateOpts))
    ) {
      return true
    }

    val metadata = buildLowercaseFieldMetadata(editorInfo)
    if (metadata.isNotEmpty() &&
      (RE_SENSITIVE_HINT_KEYWORDS.containsMatchIn(metadata) ||
        RE_BANKING_OR_PAYMENT_METADATA.containsMatchIn(metadata))
    ) {
      return true
    }

    return false
  }

  /**
   * Strict, fail-closed field evaluation specifically for Personal Learning.
   * Rejects every sensitive, incognito, no-learning, no-suggestions, banking, numeric/OTP,
   * password, email, phone, and URL/URI field.
   */
  fun evaluateInputField(editorInfo: EditorInfo?): LearningFieldDecision {
    if (editorInfo == null) {
      return LearningFieldDecision(false, FieldRejectionReason.MISSING_EDITOR_INFO)
    }

    // 1. Explicit Android no-personalized-learning / incognito flag (API 26+ constant mask)
    if (hasNoPersonalizedLearningFlag(editorInfo)) {
      return LearningFieldDecision(false, FieldRejectionReason.NO_PERSONALIZED_LEARNING_FLAG)
    }

    // 2. Incognito / private mode signals in extras or privateImeOptions
    if (hasIncognitoExtras(editorInfo)) {
      return LearningFieldDecision(false, FieldRejectionReason.INCOGNITO_OR_PRIVATE_MODE)
    }
    val privateOpts = editorInfo.privateImeOptions?.lowercase(Locale.ROOT).orEmpty()
    if (privateOpts.isNotEmpty()) {
      if (RE_INCOGNITO_OPTION.containsMatchIn(privateOpts)) {
        return LearningFieldDecision(false, FieldRejectionReason.INCOGNITO_OR_PRIVATE_MODE)
      }
      if (RE_SENSITIVE_PRIVATE_IME_OPTIONS.containsMatchIn(privateOpts)) {
        return LearningFieldDecision(false, FieldRejectionReason.SENSITIVE_PRIVATE_IME_OPTIONS)
      }
    }

    val inputType = editorInfo.inputType
    if (inputType == InputType.TYPE_NULL) {
      return LearningFieldDecision(false, FieldRejectionReason.NUMERIC_OR_OTP_FIELD)
    }

    val inputClass = inputType and InputType.TYPE_MASK_CLASS
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    val flags = inputType and InputType.TYPE_MASK_FLAGS

    // 3. Input class checks (password, phone, number/OTP, datetime)
    when (inputClass) {
      InputType.TYPE_CLASS_NUMBER -> {
        return if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
          LearningFieldDecision(false, FieldRejectionReason.PASSWORD_FIELD)
        } else {
          LearningFieldDecision(false, FieldRejectionReason.NUMERIC_OR_OTP_FIELD)
        }
      }
      InputType.TYPE_CLASS_PHONE -> {
        return LearningFieldDecision(false, FieldRejectionReason.PHONE_FIELD)
      }
      InputType.TYPE_CLASS_DATETIME -> {
        return LearningFieldDecision(false, FieldRejectionReason.NUMERIC_OR_OTP_FIELD)
      }
      InputType.TYPE_CLASS_TEXT -> {
        when (variation) {
          InputType.TYPE_TEXT_VARIATION_PASSWORD,
          InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
          InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> {
            return LearningFieldDecision(false, FieldRejectionReason.PASSWORD_FIELD)
          }
          InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
          InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> {
            return LearningFieldDecision(false, FieldRejectionReason.EMAIL_FIELD)
          }
          InputType.TYPE_TEXT_VARIATION_URI,
          InputType.TYPE_TEXT_VARIATION_FILTER -> {
            return LearningFieldDecision(false, FieldRejectionReason.URI_OR_URL_FIELD)
          }
        }

        // 4. Applications explicitly requesting no suggestions
        if ((flags and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0) {
          return LearningFieldDecision(false, FieldRejectionReason.NO_SUGGESTIONS_FLAG)
        }
      }
    }

    // 5. Banking, payment, wallet, password-manager, or private-browser package check
    val pkg = editorInfo.packageName?.lowercase(Locale.ROOT).orEmpty()
    if (pkg.isNotEmpty() && RE_SENSITIVE_BANKING_PACKAGES.containsMatchIn(pkg)) {
      return LearningFieldDecision(false, FieldRejectionReason.BANKING_OR_PAYMENT_FIELD)
    }

    // 6. Field hint / label / fieldName metadata checks
    val metadata = buildLowercaseFieldMetadata(editorInfo)
    if (metadata.isNotEmpty()) {
      if (RE_BANKING_OR_PAYMENT_METADATA.containsMatchIn(metadata)) {
        return LearningFieldDecision(false, FieldRejectionReason.BANKING_OR_PAYMENT_FIELD)
      }
      if (RE_INCOGNITO_OPTION.containsMatchIn(metadata)) {
        return LearningFieldDecision(false, FieldRejectionReason.INCOGNITO_OR_PRIVATE_MODE)
      }
      if (RE_SENSITIVE_HINT_KEYWORDS.containsMatchIn(metadata)) {
        return LearningFieldDecision(false, FieldRejectionReason.SENSITIVE_HINT_OR_METADATA)
      }
    }

    return LearningFieldDecision(allowed = true, rejectionReason = null)
  }

  /**
   * End-to-end fail-closed gate for single-token learning eligibility.
   *
   * Evaluates in strict order:
   * 1. Direct Boot unlock state ([DirectBootGuard.isUserUnlocked])
   * 2. User master toggle & pause state
   * 3. Input field privacy inspection ([evaluateInputField])
   * 4. Content-level token safety filter ([SensitiveTokenFilter.evaluateToken])
   */
  fun evaluateTokenLearningEligibility(
    context: Context?,
    editorInfo: EditorInfo?,
    candidateToken: String?,
    isLearningEnabled: Boolean,
    isLearningPaused: Boolean = false,
  ): LearningGateDecision {
    if (!DirectBootGuard.isUserUnlocked(context)) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
      )
    }
    if (!isLearningEnabled || isLearningPaused) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = FieldRejectionReason.LEARNING_DISABLED_OR_PAUSED,
      )
    }
    val fieldDecision = evaluateInputField(editorInfo)
    if (!fieldDecision.allowed) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = fieldDecision.rejectionReason,
      )
    }
    val tokenDecision = SensitiveTokenFilter.evaluateToken(candidateToken)
    if (!tokenDecision.allowed) {
      return LearningGateDecision(
        allowed = false,
        tokenRejectionReason = tokenDecision.rejectionReason,
      )
    }
    return LearningGateDecision(allowed = true)
  }

  /**
   * End-to-end fail-closed gate for short (2..3 word) phrase learning eligibility.
   */
  fun evaluatePhraseLearningEligibility(
    context: Context?,
    editorInfo: EditorInfo?,
    candidatePhrase: String?,
    isLearningEnabled: Boolean,
    isLearningPaused: Boolean = false,
  ): LearningGateDecision {
    if (!DirectBootGuard.isUserUnlocked(context)) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = FieldRejectionReason.DIRECT_BOOT_LOCKED,
      )
    }
    if (!isLearningEnabled || isLearningPaused) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = FieldRejectionReason.LEARNING_DISABLED_OR_PAUSED,
      )
    }
    val fieldDecision = evaluateInputField(editorInfo)
    if (!fieldDecision.allowed) {
      return LearningGateDecision(
        allowed = false,
        fieldRejectionReason = fieldDecision.rejectionReason,
      )
    }
    val phraseDecision = SensitiveTokenFilter.evaluatePhrase(candidatePhrase)
    if (!phraseDecision.allowed) {
      return LearningGateDecision(
        allowed = false,
        tokenRejectionReason = phraseDecision.rejectionReason,
      )
    }
    return LearningGateDecision(allowed = true)
  }

  internal fun hasNoPersonalizedLearningFlag(editorInfo: EditorInfo): Boolean {
    val flagMask =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
      } else {
        IME_FLAG_NO_PERSONALIZED_LEARNING_MASK
      }
    return (editorInfo.imeOptions and flagMask) != 0 ||
      (editorInfo.imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING_MASK) != 0
  }

  private fun hasIncognitoExtras(editorInfo: EditorInfo): Boolean {
    val extras = editorInfo.extras ?: return false
    return runCatching {
      for (key in INCOGNITO_EXTRA_KEYS) {
        if (extras.containsKey(key) && extras.getBoolean(key, false)) {
          return@runCatching true
        }
      }
      false
    }.getOrDefault(false)
  }

  private fun buildLowercaseFieldMetadata(editorInfo: EditorInfo): String {
    val hint = editorInfo.hintText
    val label = editorInfo.label
    val fieldName = editorInfo.fieldName
    val privateOpts = editorInfo.privateImeOptions
    if (hint.isNullOrEmpty() && label.isNullOrEmpty() && fieldName.isNullOrEmpty() && privateOpts.isNullOrEmpty()) {
      return ""
    }
    return buildString {
      if (!hint.isNullOrEmpty()) append(hint).append(' ')
      if (!label.isNullOrEmpty()) append(label).append(' ')
      if (!fieldName.isNullOrEmpty()) append(fieldName).append(' ')
      if (!privateOpts.isNullOrEmpty()) append(privateOpts)
    }.lowercase(Locale.ROOT)
  }
}
