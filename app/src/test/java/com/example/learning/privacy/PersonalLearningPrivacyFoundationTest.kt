package com.example.learning.privacy

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageManager
import com.example.layout.KeyAction
import com.example.suggestion.SmartSuggestionEngine
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningPrivacyFoundationTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    DirectBootGuard.resetForTesting()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
  }

  private fun editorInfo(
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    imeOptions: Int = EditorInfo.IME_ACTION_NONE,
    hint: String? = null,
    label: String? = null,
    fieldName: String? = null,
    privateImeOptions: String? = null,
    packageName: String? = "com.example.chatapp",
    extras: Bundle? = null,
  ): EditorInfo {
    return EditorInfo().apply {
      this.inputType = inputType
      this.imeOptions = imeOptions
      this.hintText = hint
      this.label = label
      this.fieldName = fieldName
      this.privateImeOptions = privateImeOptions
      this.packageName = packageName
      this.extras = extras
    }
  }

  // 1. Password field rejection
  @Test
  fun test01_passwordFieldsAreRejected() {
    val passwordFields =
      listOf(
        editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD),
        editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD),
        editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD),
        editorInfo(inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD),
        editorInfo(hint = "Enter your password"),
        editorInfo(fieldName = "user_passphrase"),
      )

    for ((idx, info) in passwordFields.withIndex()) {
      val decision = PersonalLearningPrivacyGuard.evaluateInputField(info)
      assertFalse("Password case #$idx must be rejected", decision.allowed)
      assertTrue(
        "Password case #$idx must also be flagged sensitive in IME",
        PersonalKeyboardService.isSensitiveInputField(info),
      )
    }
  }

  // 2. Email, phone, banking, card, numeric, and URL/URI field rejection
  @Test
  fun test02_emailPhoneBankingCardAndUrlFieldsAreRejected() {
    val email1 = editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    val email2 = editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
    val phone = editorInfo(inputType = InputType.TYPE_CLASS_PHONE)
    val number = editorInfo(inputType = InputType.TYPE_CLASS_NUMBER)
    val datetime = editorInfo(inputType = InputType.TYPE_CLASS_DATETIME)
    val uri = editorInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    val cardField = editorInfo(hint = "Credit Card Number")
    val cvvField = editorInfo(fieldName = "card_cvv")
    val ibanField = editorInfo(label = "Bank IBAN")
    val bankingAppField = editorInfo(packageName = "com.example.mobilebanking", hint = "Transfer note")
    val otpField = editorInfo(hint = "Enter 6-digit OTP")

    assertEquals(FieldRejectionReason.EMAIL_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(email1).rejectionReason)
    assertEquals(FieldRejectionReason.EMAIL_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(email2).rejectionReason)
    assertEquals(FieldRejectionReason.PHONE_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(phone).rejectionReason)
    assertEquals(FieldRejectionReason.NUMERIC_OR_OTP_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(number).rejectionReason)
    assertEquals(FieldRejectionReason.NUMERIC_OR_OTP_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(datetime).rejectionReason)
    assertEquals(FieldRejectionReason.URI_OR_URL_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(uri).rejectionReason)
    assertEquals(FieldRejectionReason.BANKING_OR_PAYMENT_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(cardField).rejectionReason)
    assertEquals(FieldRejectionReason.BANKING_OR_PAYMENT_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(cvvField).rejectionReason)
    assertEquals(FieldRejectionReason.BANKING_OR_PAYMENT_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(ibanField).rejectionReason)
    assertEquals(FieldRejectionReason.BANKING_OR_PAYMENT_FIELD, PersonalLearningPrivacyGuard.evaluateInputField(bankingAppField).rejectionReason)
    assertEquals(FieldRejectionReason.SENSITIVE_HINT_OR_METADATA, PersonalLearningPrivacyGuard.evaluateInputField(otpField).rejectionReason)

    // Null EditorInfo must fail closed for Personal Learning
    assertEquals(
      FieldRejectionReason.MISSING_EDITOR_INFO,
      PersonalLearningPrivacyGuard.evaluateInputField(null).rejectionReason,
    )
  }

  // 3. Incognito / private browsing field & privateImeOptions rejection
  @Test
  fun test03_incognitoAndSensitivePrivateImeOptionsAreRejected() {
    val incognitoPrivateOpt = editorInfo(privateImeOptions = "com.android.browser.incognito")
    val privateModeOpt = editorInfo(privateImeOptions = "private_browsing_mode")
    val nmOpt = editorInfo(privateImeOptions = "nm")
    val noMicOpt = editorInfo(privateImeOptions = "com.google.android.inputmethod.latin.noMicrophoneKey")
    val sensitiveOpt = editorInfo(privateImeOptions = "sensitive_banking_input")
    val incognitoBundle = Bundle().apply { putBoolean("incognito", true) }
    val incognitoExtrasField = editorInfo(extras = incognitoBundle)

    val cases = listOf(incognitoPrivateOpt, privateModeOpt, nmOpt, noMicOpt, sensitiveOpt, incognitoExtrasField)
    for ((idx, info) in cases.withIndex()) {
      val decision = PersonalLearningPrivacyGuard.evaluateInputField(info)
      assertFalse("Incognito/private case #$idx must reject learning", decision.allowed)
      assertTrue("Incognito/private case #$idx must be flagged sensitive", PersonalKeyboardService.isSensitiveInputField(info))
    }
  }

  // 4. EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING rejection
  @Test
  fun test04_imeFlagNoPersonalizedLearningIsRejected() {
    val infoWithSdkFlag =
      editorInfo(
        inputType = InputType.TYPE_CLASS_TEXT,
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
        hint = "Search privately",
      )
    val infoWithRawMask =
      editorInfo(
        inputType = InputType.TYPE_CLASS_TEXT,
        imeOptions = PersonalLearningPrivacyGuard.IME_FLAG_NO_PERSONALIZED_LEARNING_MASK,
        hint = "Write a message",
      )

    val d1 = PersonalLearningPrivacyGuard.evaluateInputField(infoWithSdkFlag)
    val d2 = PersonalLearningPrivacyGuard.evaluateInputField(infoWithRawMask)
    assertFalse(d1.allowed)
    assertEquals(FieldRejectionReason.NO_PERSONALIZED_LEARNING_FLAG, d1.rejectionReason)
    assertFalse(d2.allowed)
    assertEquals(FieldRejectionReason.NO_PERSONALIZED_LEARNING_FLAG, d2.rejectionReason)

    // Also enforced by PersonalKeyboardService.isSensitiveInputField
    assertTrue(PersonalKeyboardService.isSensitiveInputField(infoWithSdkFlag))
    assertTrue(PersonalKeyboardService.isSensitiveInputField(infoWithRawMask))
  }

  // 5. InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS rejection
  @Test
  fun test05_typeTextFlagNoSuggestionsIsRejectedForLearning() {
    val noSuggestionsField =
      editorInfo(
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        hint = "Write a note",
      )

    val decision = PersonalLearningPrivacyGuard.evaluateInputField(noSuggestionsField)
    assertFalse(decision.allowed)
    assertEquals(FieldRejectionReason.NO_SUGGESTIONS_FLAG, decision.rejectionReason)

    val gate =
      PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
        context = context,
        editorInfo = noSuggestionsField,
        candidateToken = "hello",
        isLearningEnabled = true,
      )
    assertFalse(gate.allowed)
    assertEquals(FieldRejectionReason.NO_SUGGESTIONS_FLAG, gate.fieldRejectionReason)
  }

  // 6. OTP, numeric, phone, and credit card token rejection
  @Test
  fun test06_otpNumericPhoneAndCardTokensAreRejected() {
    val rejectedNumericTokens =
      listOf(
        "1234",
        "482910",
        "00998877",
        "G-123456",
        "OTP-9042",
        "123-456",
        "৪৮২৯১০", // Bengali OTP digits
        "४८२९१०", // Devanagari OTP digits
        "+8801712345678",
        "01712345678",
        "+1-555-867-5309",
        "(555) 123-4567",
        "4111111111111111",
        "4111-1111-1111-1111",
        "4111 1111 1111 1111",
        "12/28",
      )

    for (token in rejectedNumericTokens) {
      val decision = SensitiveTokenFilter.evaluateToken(token)
      assertFalse("Sensitive numeric/OTP/phone/card token '$token' must be rejected", decision.allowed)
    }
  }

  // 7. Email and URL/domain token rejection
  @Test
  fun test07_emailAndUrlTokensAreRejected() {
    val rejectedIdentifiers =
      listOf(
        "user@example.com",
        "first.last+tag@company.co.uk",
        "@handle",
        "https://example.com/account",
        "http://localhost:8080/login",
        "www.google.com",
        "github.com/user/repo",
        "secure.bank.bd",
        "192.168.1.1",
        "2001:0db8:85a3::8a2e",
        "ftp://files.example.org",
      )

    for (token in rejectedIdentifiers) {
      val decision = SensitiveTokenFilter.evaluateToken(token)
      assertFalse("Email/URL token '$token' must be rejected", decision.allowed)
      assertTrue(
        "Expected EMAIL_ADDRESS or URL_OR_DOMAIN for '$token', got ${decision.rejectionReason}",
        decision.rejectionReason == TokenRejectionReason.EMAIL_ADDRESS ||
          decision.rejectionReason == TokenRejectionReason.URL_OR_DOMAIN,
      )
    }
  }

  // 8. API key, auth token, password-like, high-entropy, and raw sentence/transcript rejection
  @Test
  fun test08_apiKeysCredentialsAndRawTranscriptsAreRejected() {
    val rejectedSecrets =
      listOf(
        "sk_live_51H9xYzAbCdEfGhIjKlMn",
        "pk_test_1234567890abcdef",
        "AIzaSyD-1234567890abcdefGHIJ",
        "ghp_abcdefghijklmnopqrstuvwxyz123456",
        "github_pat_11ABCDEFG_0123456789abcdef",
        "AKIAIOSFODNN7EXAMPLE",
        "xoxb-1234567890-abcdef123456",
        "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123",
        "Bearer mysecrettokenvalue",
        "deadbeef0123456789abcdef",
        "dXNlcjpwYXNzd29yZDEyMw==",
        "P@ssw0rd!",
        "MySecret#99",
        "Pass1234",
        "Admin2025",
        "a8f3k9m2",
        "xKmPqRtVzW",
        "aBcDeFgHiJ",
        "token=secretvalue",
      )

    for (secret in rejectedSecrets) {
      val decision = SensitiveTokenFilter.evaluateToken(secret)
      assertFalse("Secret/credential token '$secret' must be rejected", decision.allowed)
    }

    // Never allow full sentences, paragraphs, raw messages, or raw voice transcripts
    val rejectedMessages =
      listOf(
        "Hello everyone how are you doing today",
        "Good morning. See you soon!",
        "Line one\nLine two",
        "আমি আজকে বিকেলে তোমার বাসায় আসবো।",
        "Please call me at +8801712345678",
      )
    for (msg in rejectedMessages) {
      assertFalse("Raw sentence/transcript must be rejected as token", SensitiveTokenFilter.isSafeTokenToLearn(msg))
      assertFalse("Raw sentence/transcript must be rejected as phrase", SensitiveTokenFilter.isSafePhraseToLearn(msg))
    }
  }

  // 9. Normal English word acceptance
  @Test
  fun test09_normalEnglishWordsAreAccepted() {
    val normalField = editorInfo(inputType = InputType.TYPE_CLASS_TEXT, hint = "Write a message")
    val normalEnglishWords =
      listOf(
        "hello",
        "tomorrow",
        "keyboard",
        "don't",
        "I'm",
        "Bangladesh",
        "ComposeSwift",
        "well-known",
        "Dhaka",
        "meeting",
      )

    for (word in normalEnglishWords) {
      val tokenDecision = SensitiveTokenFilter.evaluateToken(word)
      assertTrue("Normal English word '$word' must be accepted (was ${tokenDecision.rejectionReason})", tokenDecision.allowed)

      val gate =
        PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
          context = context,
          editorInfo = normalField,
          candidateToken = word,
          isLearningEnabled = true,
        )
      assertTrue("Gate must allow normal English word '$word'", gate.allowed)
    }

    // Short safe 2-word phrase is allowed
    assertTrue(SensitiveTokenFilter.isSafePhraseToLearn("good morning"))
    assertTrue(SensitiveTokenFilter.isSafePhraseToLearn("see you soon"))
  }

  // 10. Normal Bengali (plus Banglish and Hindi/Hinglish) word acceptance
  @Test
  fun test10_normalBengaliBanglishAndHindiWordsAreAccepted() {
    val normalField = editorInfo(inputType = InputType.TYPE_CLASS_TEXT, hint = "বার্তা লিখুন")
    val normalMultilingualWords =
      listOf(
        // Standard & conversational Bengali Unicode (including conjuncts, matras, nukta/precomposed ড়/য়)
        "বাংলা",
        "বাংলাদেশ",
        "ধন্যবাদ",
        "শিক্ষা",
        "ক্ষমা",
        "চট্টগ্রাম",
        "প্রিয়",
        "তুই",
        "গেছিলি",
        "বাড়ি",
        "বাড়ি",
        "স্বপ্ন",
        "অবস্থা",
        // Banglish
        "bhalo",
        "kemon",
        "dhonnobad",
        "kothay",
        // Hindi Devanagari & Hinglish
        "नमस्ते",
        "धन्यवाद",
        "कैसे",
        "theek",
        "shukriya",
      )

    for (word in normalMultilingualWords) {
      val tokenDecision = SensitiveTokenFilter.evaluateToken(word)
      assertTrue("Normal word '$word' must be accepted (was ${tokenDecision.rejectionReason})", tokenDecision.allowed)

      val gate =
        PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
          context = context,
          editorInfo = normalField,
          candidateToken = word,
          isLearningEnabled = true,
        )
      assertTrue("Gate must allow normal word '$word'", gate.allowed)
    }

    assertTrue(SensitiveTokenFilter.isSafePhraseToLearn("ভালো আছি"))
    assertTrue(SensitiveTokenFilter.isSafePhraseToLearn("কেমন আছো"))
  }

  // 11. Direct Boot locked-state & unavailable Keystore rejection
  @Test
  fun test11_directBootLockedStateAndUnavailableKeystoreAreSafelyRejected() {
    val normalField = editorInfo(inputType = InputType.TYPE_CLASS_TEXT, hint = "Write a message")

    // Simulate locked device (Direct Boot before user unlock)
    DirectBootGuard.unlockCheckOverride = { false }
    var keystoreCheckedWhileLocked = false
    DirectBootGuard.keystoreAvailabilityOverride = {
      keystoreCheckedWhileLocked = true
      true
    }

    assertFalse(DirectBootGuard.isUserUnlocked(context))
    assertFalse(DirectBootGuard.isStorageAndCryptoReady(context))
    assertFalse("Keystore must NEVER be accessed while Direct Boot is locked", keystoreCheckedWhileLocked)

    var blockExecuted = false
    val result = DirectBootGuard.runOnlyWhenUnlocked(context) {
      blockExecuted = true
      "should-not-run"
    }
    assertNull(result)
    assertFalse("Learning code must not execute before user unlock", blockExecuted)

    val tokenGate =
      PersonalLearningPrivacyGuard.evaluateTokenLearningEligibility(
        context = context,
        editorInfo = normalField,
        candidateToken = "hello",
        isLearningEnabled = true,
      )
    assertFalse(tokenGate.allowed)
    assertEquals(FieldRejectionReason.DIRECT_BOOT_LOCKED, tokenGate.fieldRejectionReason)

    val phraseGate =
      PersonalLearningPrivacyGuard.evaluatePhraseLearningEligibility(
        context = context,
        editorInfo = normalField,
        candidatePhrase = "good morning",
        isLearningEnabled = true,
      )
    assertFalse(phraseGate.allowed)
    assertEquals(FieldRejectionReason.DIRECT_BOOT_LOCKED, phraseGate.fieldRejectionReason)

    // Simulate unlocked device with unavailable Keystore -> must fail closed safely without crashing
    DirectBootGuard.unlockCheckOverride = { true }
    DirectBootGuard.keystoreAvailabilityOverride = { throw SecurityException("Keystore unavailable") }
    assertTrue(DirectBootGuard.isUserUnlocked(context))
    assertFalse(DirectBootGuard.isStorageAndCryptoReady(context))
  }

  // 12. Existing normal keyboard behavior preservation & backup isolation / zero learning activation
  @Test
  fun test12_existingKeyboardBehaviorPreservedAndBackupRulesIsolated() {
    // False positive preservation on normal fields containing "pin"
    assertFalse(PersonalKeyboardService.isSensitiveInputField(editorInfo(fieldName = "shipping_address")))
    assertFalse(PersonalKeyboardService.isSensitiveInputField(editorInfo(hint = "user_opinion")))
    assertFalse(PersonalKeyboardService.isSensitiveInputField(editorInfo(hint = "Write a message")))
    assertFalse(PersonalKeyboardService.isSensitiveInputField(null))

    assertTrue(PersonalLearningPrivacyGuard.evaluateInputField(editorInfo(fieldName = "shipping_address")).allowed)
    assertTrue(PersonalLearningPrivacyGuard.evaluateInputField(editorInfo(hint = "user_opinion")).allowed)
    assertTrue(PersonalLearningPrivacyGuard.evaluateInputField(editorInfo(hint = "Write a message")).allowed)

    // Verify existing SmartSuggestionEngine still functions normally on non-sensitive fields
    val enSuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
        isSensitiveField = false,
        smartSuggestionsEnabled = true,
      )
    assertTrue("English smart suggestions must remain active", enSuggestions.isNotEmpty())

    // Verify PersonalKeyboardService can process normal typing cleanly with zero learning DB created
    val serviceController = Robolectric.buildService(PersonalKeyboardService::class.java).create()
    val service = serviceController.get()
    val normalInfo = editorInfo(inputType = InputType.TYPE_CLASS_TEXT, hint = "Write a message")
    service.onStartInput(normalInfo, false)
    assertFalse("Normal message field must not be marked sensitive", PersonalKeyboardService.isSensitiveInputField(normalInfo))

    // Confirm no Personal Learning database file was created in Phase 1
    val learningDbFile = context.getDatabasePath("personal_learning.db")
    assertFalse("Phase 1 must NOT create personal_learning.db", learningDbFile.exists())

    // Confirm backup_rules.xml and data_extraction_rules.xml contain explicit Personal Learning exclusions
    val backupXmlFile = File("src/main/res/xml/backup_rules.xml")
    val dataExtractionXmlFile = File("src/main/res/xml/data_extraction_rules.xml")
    if (backupXmlFile.exists() && dataExtractionXmlFile.exists()) {
      val backupXml = backupXmlFile.readText()
      val extractionXml = dataExtractionXmlFile.readText()

      // Preserve existing user preference backups
      assertTrue(backupXml.contains("personal_keyboard_prefs.xml"))
      assertTrue(backupXml.contains("personal_keyboard_emojis.xml"))
      assertTrue(extractionXml.contains("personal_keyboard_prefs.xml"))
      assertTrue(extractionXml.contains("personal_keyboard_emojis.xml"))

      // Explicit Personal Learning exclusions in both XML files
      val requiredExclusions =
        PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_DATABASE_PATHS +
          listOf(
            PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_PREFS_PATH,
            PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_STATE_DIR,
            PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_EXPORTS_DIR,
          )
      for (path in requiredExclusions) {
        assertTrue("backup_rules.xml must exclude '$path'", backupXml.contains("path=\"$path\""))
        assertTrue("data_extraction_rules.xml must exclude '$path'", extractionXml.contains("path=\"$path\""))
      }

      // Ensure data_extraction_rules.xml excludes learning artifacts in BOTH cloud-backup and device-transfer
      val cloudSection = extractionXml.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
      val transferSection = extractionXml.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
      for (path in requiredExclusions) {
        assertTrue("<cloud-backup> must exclude '$path'", cloudSection.contains("path=\"$path\""))
        assertTrue("<device-transfer> must exclude '$path'", transferSection.contains("path=\"$path\""))
      }
    }

    serviceController.destroy()
  }
}
