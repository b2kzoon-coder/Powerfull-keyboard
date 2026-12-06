package com.example.suggestion

import android.content.Context
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageManager
import com.example.layout.KeyAction
import com.example.settings.KeyboardPreferencesRepository
import com.example.theme.KeyboardThemePreset
import com.example.theme.KeyboardThemeRepository
import com.example.toolbar.KeyboardToolbar
import com.example.toolbar.lastMeasuredMicButtonRightInToolbarPx
import com.example.toolbar.lastMeasuredMicButtonWidthPx
import com.example.toolbar.lastMeasuredMicIconWidthPx
import com.example.voice.v3.DictionaryManager
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmartSuggestionToolbarTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val context: Context
    get() = ApplicationProvider.getApplicationContext()

  private fun createEditTextInputConnection(editText: EditText): BaseInputConnection =
    object : BaseInputConnection(editText, true) {
      override fun getEditable(): android.text.Editable = editText.editableText
    }

  // =========================================================================
  // 1. NORMAL MODE vs SUGGESTION MODE & PERMANENT MICROPHONE ANCHORING
  // =========================================================================

  @Test
  fun `1_toolbar displays all normal actions when not typing and smoothly transitions to 3 suggestions while keeping microphone anchored`() {
    var suggestionMode by mutableStateOf(false)
    var candidates by mutableStateOf(emptyList<SmartSuggestionCandidate>())
    var clickedSuggestion: String? = null
    var voiceToggleCount = 0

    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)

    composeTestRule.setContent {
      KeyboardToolbar(
        palette = palette,
        isClipboardOpen = false,
        clipboardCount = 2,
        activeLanguageBadge = "EN",
        onToggleClipboard = {},
        onSwitchLanguage = {},
        onMoveCursorLeft = {},
        onMoveCursorRight = {},
        onCycleTheme = {},
        onOpenSettings = {},
        modifier = androidx.compose.ui.Modifier.requiredWidth(400.dp),
        onToggleVoiceTyping = { voiceToggleCount++ },
        isSuggestionModeActive = suggestionMode,
        suggestions = candidates,
        onSelectSuggestion = { clickedSuggestion = it.text },
      )
    }

    composeTestRule.waitForIdle()

    // Verify Normal Mode displays all original toolbar buttons
    composeTestRule.onNodeWithTag("toolbar_normal_mode_row").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_language_badge").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_clipboard_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_translate_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_cursor_left").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_cursor_right").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_theme_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_settings_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_icon", useUnmergedTree = true).assertExists()

    val normalMicWidth = lastMeasuredMicButtonWidthPx
    val normalMicIconWidth = lastMeasuredMicIconWidthPx
    val normalMicRight = lastMeasuredMicButtonRightInToolbarPx
    assertTrue("Mic button width must be positive", normalMicWidth > 0)
    assertTrue("Mic icon width must be positive", normalMicIconWidth > 0)

    // Transition to Suggestion Mode (Active Typing)
    candidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
      )
    suggestionMode = true
    composeTestRule.waitForIdle()

    // Verify 3 suggestions are displayed
    composeTestRule.onNodeWithTag("toolbar_suggestion_mode_row").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_suggestion_0").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_suggestion_1").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_suggestion_2").assertIsDisplayed()

    // Verify Microphone remains permanently visible at the exact same far-right position and size
    composeTestRule.onNodeWithTag("toolbar_voice_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_icon", useUnmergedTree = true).assertExists()
    assertEquals("Microphone button width must never change", normalMicWidth, lastMeasuredMicButtonWidthPx)
    assertEquals("Microphone icon width must never change", normalMicIconWidth, lastMeasuredMicIconWidthPx)
    assertEquals("Microphone right edge in toolbar must never move", normalMicRight, lastMeasuredMicButtonRightInToolbarPx, 0.5f)

    // Verify tapping a suggestion works
    composeTestRule.onNodeWithTag("toolbar_suggestion_0").performClick()
    composeTestRule.waitForIdle()
    assertEquals(candidates[0].text, clickedSuggestion)

    // Verify tapping the microphone during Suggestion Mode works
    composeTestRule.onNodeWithTag("toolbar_voice_button").performClick()
    composeTestRule.waitForIdle()
    assertEquals(1, voiceToggleCount)

    // Return to Normal Mode when composing ends
    suggestionMode = false
    candidates = emptyList()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("toolbar_normal_mode_row").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_language_badge").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_button").assertIsDisplayed()
    assertEquals(normalMicRight, lastMeasuredMicButtonRightInToolbarPx, 0.5f)
  }

  // =========================================================================
  // 2. MULTILINGUAL SUGGESTIONS (ENGLISH, PROBHAT, BANGLISH, HINDI/HINGLISH)
  // =========================================================================

  @Test
  fun `2_english word completion spelling correction and next word prediction return up to 3 relevant suggestions`() {
    // Prefix completion
    val prefixCandidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
      )
    assertTrue(prefixCandidates.isNotEmpty() && prefixCandidates.size <= 3)
    assertTrue(prefixCandidates.any { it.text.startsWith("hel", ignoreCase = true) })

    // Typo correction ("teh" -> "the")
    val typoCandidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "teh",
      )
    assertEquals("the", typoCandidates.first().text)

    // Next-word prediction after "hello"
    val nextWords =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "",
        previousWord = "hello",
      )
    assertEquals(3, nextWords.size)
    assertTrue(nextWords.all { it.isNextWordPrediction })
    assertTrue(nextWords.any { it.text == "there" || it.text == "how" })
  }

  @Test
  fun `3_bengali probhat suggestions reuse StandardBengaliDatasetProvider and DictionaryManager`() {
    val dictManager = DictionaryManager.getInstance(context)
    val candidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "আ",
        dictionaryManager = dictManager,
      )
    assertTrue("Bengali Probhat must return up to 3 suggestions", candidates.isNotEmpty() && candidates.size <= 3)
    assertTrue(candidates.any { it.text.startsWith("আ") })

    // Alternative spelling correction ("ভাল" -> "ভালো")
    val corrected =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "ভাল",
        dictionaryManager = dictManager,
      )
    assertTrue(corrected.any { it.text == "ভালো" })

    // Next-word prediction after "কেমন" ("আছেন" / "আছো")
    val nextWords =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "",
        previousWord = "কেমন",
        dictionaryManager = dictManager,
      )
    assertTrue(nextWords.isNotEmpty() && nextWords.size <= 3)
    assertTrue(nextWords.any { it.text == "আছেন" || it.text == "আছো" })
  }

  @Test
  fun `4_banglish suggestions reuse BanglishDatasetProvider and DictionaryManager`() {
    val dictManager = DictionaryManager.getInstance(context)
    val candidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLISH,
        activeToken = "ke",
        dictionaryManager = dictManager,
      )
    assertTrue(candidates.isNotEmpty() && candidates.size <= 3)
    assertTrue(candidates.any { it.text == "kemon" })

    // Next-word prediction after "kemon" -> "achen" / "acho"
    val nextWords =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLISH,
        activeToken = "",
        previousWord = "kemon",
        dictionaryManager = dictManager,
      )
    assertTrue(nextWords.isNotEmpty() && nextWords.size <= 3)
    assertTrue(nextWords.any { it.text == "achen" || it.text == "acho" })
  }

  @Test
  fun `5_hindi hinglish suggestions reuse HindiPhoneticEngine and HindiHinglishDatasetProvider`() {
    val dictManager = DictionaryManager.getInstance(context)
    val candidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "namas",
        dictionaryManager = dictManager,
      )
    assertTrue(candidates.isNotEmpty() && candidates.size <= 3)
    assertTrue("Hinglish 'namas' should suggest Devanagari 'नमस्ते'", candidates.any { it.text == "नमस्ते" })

    // Next-word prediction after "आप" -> "कैसे"
    val nextWords =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "",
        previousWord = "आप",
        dictionaryManager = dictManager,
      )
    assertTrue(nextWords.isNotEmpty() && nextWords.size <= 3)
    assertTrue(nextWords.any { it.text == "कैसे" })
  }

  // =========================================================================
  // 3. IME COMPOSING LIFECYCLE, UNICODE REPLACEMENT & SENSITIVE FIELD PROTECTION
  // =========================================================================

  @Test
  fun `6_ime service transitions between normal mode and suggestion mode and replaces words safely across languages`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val normalEditorInfo =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.notes"
        fieldId = 101
      }
    service.onStartInput(normalEditorInfo, false)
    service.onStartInputView(normalEditorInfo, false)

    // Initially when keyboard opens and not typing -> Normal Mode
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Start typing "h", "e", "l" -> enters Suggestion Mode
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    service.handleKeyAction(KeyAction.CommitChar("l", "L"))

    val activeState = service.smartSuggestionState.value
    assertTrue("Typing letters must activate Suggestion Mode", activeState.isSuggestionModeActive)
    assertEquals("Hel", activeState.activeComposingToken)
    assertTrue(activeState.suggestions.isNotEmpty() && activeState.suggestions.size <= 3)

    // Tap a suggestion -> replaces "Hel" with selected word + trailing space and returns to Normal Toolbar
    val helloCandidate =
      activeState.suggestions.firstOrNull { it.text.equals("help", ignoreCase = true) }
        ?: activeState.suggestions.first()
    service.selectSmartSuggestion(helloCandidate)

    assertEquals("${helloCandidate.text} ", editText.text.toString())
    val postTapState = service.smartSuggestionState.value
    assertFalse("Committing a suggestion ends composing text and must return to Normal Toolbar", postTapState.isSuggestionModeActive)
    assertEquals("", postTapState.activeComposingToken)
    assertTrue(postTapState.suggestions.isEmpty())

    // Typing a new word activates Suggestion Mode; pressing Space commits text and returns to Normal Toolbar
    service.handleKeyAction(KeyAction.CommitChar("t", "T"))
    assertTrue("Starting a new word must activate Suggestion Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.handleKeyAction(KeyAction.CommitChar("a", "A"))
    service.handleKeyAction(KeyAction.CommitChar("n", "N"))
    service.handleKeyAction(KeyAction.CommitChar("k", "K"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    service.handleKeyAction(KeyAction.Space)
    val postSpaceState = service.smartSuggestionState.value
    assertFalse("Pressing Space must return to Normal Toolbar", postSpaceState.isSuggestionModeActive)
    assertEquals("", postSpaceState.activeComposingToken)
    assertTrue(postSpaceState.suggestions.isEmpty())

    // Starting another word after Space re-activates Suggestion Mode
    service.handleKeyAction(KeyAction.CommitChar("y", "Y"))
    assertTrue("Composing next word after Space must show Suggestion Bar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.size in 1..3)

    // Pressing Enter ends composing session and restores Normal Mode
    service.handleKeyAction(KeyAction.Enter)
    assertFalse("Pressing Enter must restore Normal Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())
  }

  @Test
  fun `7_bengali unicode combining marks and hinglish composing buffer are replaced accurately without corruption`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val editorInfo =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.chat"
        fieldId = 202
      }
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    // Test Bengali Probhat with vowel matra combining characters ("আমি " + "ভাল")
    service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)
    ic.commitText("আমি ", 1)

    service.handleKeyAction(KeyAction.CommitChar("ভ", "ভ"))
    service.handleKeyAction(KeyAction.CommitChar("া", "া"))
    service.handleKeyAction(KeyAction.CommitChar("ল", "ল"))

    val bnState = service.smartSuggestionState.value
    assertTrue(bnState.isSuggestionModeActive)
    assertEquals("ভাল", bnState.activeComposingToken)
    val bhaloCandidate = bnState.suggestions.first { it.text == "ভালো" }
    service.selectSmartSuggestion(bhaloCandidate)

    // Ensure "আমি " prefix was preserved and "ভাল" was cleanly replaced with "ভালো "
    assertEquals("আমি ভালো ", editText.text.toString())

    // Test Hindi Hinglish live phonetic buffer replacement
    service.languageManager.setActiveLanguage(LanguageManager.ID_HINDI_HINGLISH)
    val editTextHi = EditText(context)
    val icHi = createEditTextInputConnection(editTextHi)
    service.testInputConnectionOverride = icHi

    service.handleKeyAction(KeyAction.CommitChar("n", "N"))
    service.handleKeyAction(KeyAction.CommitChar("a", "A"))
    service.handleKeyAction(KeyAction.CommitChar("m", "M"))

    val hiState = service.smartSuggestionState.value
    assertTrue(hiState.isSuggestionModeActive)
    val namasteCandidate = hiState.suggestions.first { it.text == "नमस्ते" }
    service.selectSmartSuggestion(namasteCandidate)

    assertEquals("नमस्ते ", editTextHi.text.toString())
  }

  @Test
  fun `8_sensitive password fields and disabled setting strictly suppress suggestions and keep toolbar in normal mode`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    // 1. Password field
    val passwordEditor =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        packageName = "com.example.bank"
        fieldId = 303
      }
    service.onStartInput(passwordEditor, false)
    service.onStartInputView(passwordEditor, false)

    service.handleKeyAction(KeyAction.CommitChar("s", "S"))
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    service.handleKeyAction(KeyAction.CommitChar("c", "C"))

    assertTrue(service.isCurrentFieldSensitive)
    assertFalse("Password fields must never activate Suggestion Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // 2. Normal field with Smart Auto Suggestion setting turned OFF
    val normalEditor =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.notes"
        fieldId = 404
      }
    repo.setSmartSuggestionsEnabled(false)
    service.onStartInput(normalEditor, false)
    service.onStartInputView(normalEditor, false)

    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    assertFalse("Disabling Smart Auto Suggestion must keep toolbar in Normal Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Restore setting
    repo.setSmartSuggestionsEnabled(true)
  }

  // =========================================================================
  // 4. FINAL UI & FUNCTIONALITY FIX VERIFICATION (TESTS 9 - 14)
  // =========================================================================

  @Test
  fun `9_first character continuous typing lagged ipc and punctuation transitions work consistently`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

    // Simulate an asynchronous/lagged InputConnection where getTextBeforeCursor() lags by 1 commit
    val committedBuffer = StringBuilder()
    var simulateLag = true
    val laggedIc =
      object : BaseInputConnection(EditText(context), true) {
        private var lastVisibleText = ""
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
          val str = text?.toString().orEmpty()
          if (!simulateLag) {
            committedBuffer.append(str)
            lastVisibleText = committedBuffer.toString()
          } else {
            // Lag behind: getTextBeforeCursor still sees old text right after commitText
            lastVisibleText = committedBuffer.toString()
            committedBuffer.append(str)
          }
          return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
          val src = if (simulateLag) lastVisibleText else committedBuffer.toString()
          return if (src.length <= n) src else src.substring(src.length - n)
        }
      }
    service.testInputConnectionOverride = laggedIc

    val normalEditor =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.chat"
        fieldId = 501
      }
    service.onStartInput(normalEditor, false)
    service.onStartInputView(normalEditor, false)

    // 1. First character 'h' must immediately show up to 3 suggestions even with lagged IPC
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    val afterFirstChar = service.smartSuggestionState.value
    assertTrue("First character must activate Suggestion Mode immediately", afterFirstChar.isSuggestionModeActive)
    assertTrue(afterFirstChar.suggestions.size in 1..3)

    // 2. Continuous typing 'e', 'l' must dynamically update suggestions
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    val afterSecondChar = service.smartSuggestionState.value
    assertTrue(afterSecondChar.isSuggestionModeActive)
    assertEquals(2, afterSecondChar.activeComposingToken.length)

    service.handleKeyAction(KeyAction.CommitChar("l", "L"))
    val afterThirdChar = service.smartSuggestionState.value
    assertTrue(afterThirdChar.isSuggestionModeActive)
    assertEquals(3, afterThirdChar.activeComposingToken.length)
    assertTrue(afterThirdChar.suggestions.size in 1..3)

    // 3. Typing punctuation '.' ends word composition and returns cleanly to Normal Mode
    simulateLag = false
    service.handleKeyAction(KeyAction.CommitChar(".", "."))
    assertFalse("Punctuation must restore Normal Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())
  }

  @Test
  fun `10_backspace updates suggestions dynamically across languages and restores normal mode when empty`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val editorInfo =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.notes"
        fieldId = 502
      }
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    // Type "hello" -> Space (Normal Toolbar) -> 'w' (Suggestion Bar) -> Backspace (Normal Toolbar)
    "hello".forEach { ch -> service.handleKeyAction(KeyAction.CommitChar(ch.toString(), ch.uppercase())) }
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    service.handleKeyAction(KeyAction.Space)
    assertFalse("Space must return to Normal Toolbar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    service.handleKeyAction(KeyAction.CommitChar("w", "W"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    assertEquals("w", service.smartSuggestionState.value.activeComposingToken)

    // Delete 'w' -> cursor right after "Hello " (composing text empty) -> Normal Toolbar
    service.handleKeyAction(KeyAction.Backspace)
    assertFalse("Deleting composing word back to space must restore Normal Toolbar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Delete space -> cursor right after "Hello" -> completions for "Hello"
    service.handleKeyAction(KeyAction.Backspace)
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    assertEquals("Hello", service.smartSuggestionState.value.activeComposingToken)

    // Delete all remaining characters -> returns to Normal Mode
    repeat(5) { service.handleKeyAction(KeyAction.Backspace) }
    assertFalse("Deleting all characters must restore Normal Mode", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Verify Hinglish phonetic buffer backspace updates suggestions and clears cleanly
    service.languageManager.setActiveLanguage(LanguageManager.ID_HINDI_HINGLISH)
    service.handleKeyAction(KeyAction.CommitChar("n", "N"))
    service.handleKeyAction(KeyAction.CommitChar("a", "A"))
    service.handleKeyAction(KeyAction.CommitChar("m", "M"))
    assertEquals("Nam", service.smartSuggestionState.value.activeComposingToken)

    service.handleKeyAction(KeyAction.Backspace)
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    assertEquals("Na", service.smartSuggestionState.value.activeComposingToken)

    service.handleKeyAction(KeyAction.Backspace)
    service.handleKeyAction(KeyAction.Backspace)
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)
  }

  @Test
  fun `11_bengali unicode juktoborno combining marks and precomposed characters produce accurate suggestions and replacements`() {
    val dictManager = DictionaryManager.getInstance(context)

    // 1. Bengali যুক্তাক্ষর: "ক্ষ" -> suggests "ক্ষমা", "ক্ষমতা", "ক্ষতি"
    val kshaSuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "ক্ষ",
        dictionaryManager = dictManager,
      )
    assertTrue("Bengali conjunct ক্ষ must return up to 3 suggestions", kshaSuggestions.size in 1..3)
    assertTrue(kshaSuggestions.any { it.text.startsWith("ক্ষ") && it.text.length > 3 })

    // 2. Bengali dangling hasanta ("প্") -> suggests যুক্তাক্ষর starting with "প্" (e.g., "প্রথম", "প্রশ্ন")
    val danglingHasantaSuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "প্",
        dictionaryManager = dictManager,
      )
    assertTrue(danglingHasantaSuggestions.size in 1..3)
    assertTrue(danglingHasantaSuggestions.any { it.text.startsWith("প্র") })

    // 3. Bengali precomposed য়/ড়/ঢ় NFC preservation: "কোথায়" / "হয়ে" / "বাড়ি"
    val kothaySuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "কোথা",
        dictionaryManager = dictManager,
      )
    assertTrue(kothaySuggestions.any { it.text == "কোথায়" || it.text == "কোথায়" })

    // 4. Full IME service Bengali যুক্তাক্ষর typing & replacement ("আমার " + "ক" + "্" + "ষ" -> "ক্ষমা ")
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val editorInfo = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    ic.commitText("আমার ", 1)
    service.handleKeyAction(KeyAction.CommitChar("ক", "ক"))
    service.handleKeyAction(KeyAction.CommitChar("্", "্"))
    service.handleKeyAction(KeyAction.CommitChar("ষ", "ষ"))

    val state = service.smartSuggestionState.value
    assertTrue(state.isSuggestionModeActive)
    assertEquals("ক্ষ", state.activeComposingToken)
    val khoma = state.suggestions.first { it.text.startsWith("ক্ষ") && it.text.length > 3 }
    service.selectSmartSuggestion(khoma)
    assertEquals("আমার ${khoma.text} ", editText.text.toString())
  }

  @Test
  fun `12_hindi hinglish dataset matching returns accurate devanagari and roman hinglish suggestions`() {
    val dictManager = DictionaryManager.getInstance(context)

    // Verify dataset words NOT in the quick map now match HindiHinglishDatasetProvider!
    val gharSuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "gha",
        dictionaryManager = dictManager,
      )
    assertTrue(gharSuggestions.size in 1..3)
    assertTrue("Hinglish 'gha' must suggest Devanagari 'घर'", gharSuggestions.any { it.text == "घर" })
    assertTrue("Hinglish 'gha' must include Roman 'ghar'", gharSuggestions.any { it.text == "ghar" })

    val dostSuggestions =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "dos",
        dictionaryManager = dictManager,
      )
    assertTrue(dostSuggestions.size in 1..3)
    assertTrue("Hinglish 'dos' must suggest Devanagari 'दोस्त'", dostSuggestions.any { it.text == "दोस्त" })

    // Next-word prediction after Roman "tum" or Devanagari "तुम"
    val nextAfterTum =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "",
        previousWord = "tum",
        dictionaryManager = dictManager,
      )
    assertTrue(nextAfterTum.size in 1..3)
    assertTrue(nextAfterTum.any { it.text == "कैसे" || it.text == "क्या" || it.text == "कहाँ" })
  }

  @Test
  fun `13_cursor movement close reopen language switching and otp pin fields follow lifecycle rules`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val normalEditor = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT; fieldId = 601 }
    service.onStartInput(normalEditor, false)
    service.onStartInputView(normalEditor, false)

    // Type "hel" -> Suggestion Mode active
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    service.handleKeyAction(KeyAction.CommitChar("l", "L"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)

    // 1. Keyboard closing clears suggestions; reopening starts cleanly in Normal Mode
    service.onWindowHidden()
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)
    service.onStartInputView(normalEditor, false)
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)

    // 2. Typing again then switching language mode clears stale suggestions
    service.handleKeyAction(KeyAction.CommitChar("t", "T"))
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    service.handleKeyAction(KeyAction.LanguageSwitch)
    // Language change collector runs on Main.immediate -> suggestions cleared cleanly
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)

    // 3. External range selection in onUpdateSelection clears suggestions
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.handleKeyAction(KeyAction.CommitChar("i", "I"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    service.onUpdateSelection(0, 0, 0, 2, -1, -1)
    assertFalse("Selection range must clear suggestions", service.smartSuggestionState.value.isSuggestionModeActive)

    // 4. OTP / PIN / Number sensitive fields suppress suggestions
    val otpEditor =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        hintText = "Enter 6-digit OTP code"
        fieldId = 602
      }
    service.onStartInput(otpEditor, false)
    service.onStartInputView(otpEditor, false)
    assertTrue(service.isCurrentFieldSensitive)
    service.handleKeyAction(KeyAction.CommitChar("a", "A"))
    assertFalse("OTP field must suppress suggestions", service.smartSuggestionState.value.isSuggestionModeActive)

    val pinEditor =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        hintText = "PIN"
        fieldId = 603
      }
    service.onStartInput(pinEditor, false)
    service.onStartInputView(pinEditor, false)
    assertTrue(service.isCurrentFieldSensitive)
  }

  @Test
  fun `14_keyboard surface preserves stable height and displays normal toolbar vs candidate bar above keys without duplicate bars`() {
    var suggestionMode by mutableStateOf(false)
    var candidates by mutableStateOf(emptyList<SmartSuggestionCandidate>())
    var selectedText: String? = null
    var micTapCount = 0

    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)

    composeTestRule.setContent {
      com.example.keyboard.KeyboardSurface(
        mode = com.example.layout.KeyboardMode.ALPHABET,
        shiftState = com.example.layout.ShiftState.LOWERCASE,
        enterActionType = com.example.layout.EnterActionType.ENTER,
        portraitHeightPercent = 100,
        landscapeHeightPercent = 100,
        showNumberRow = false,
        showToolbar = true,
        cutCopyPasteEnabled = true,
        activeLanguageLabel = "English",
        activeLanguageBadge = "EN",
        activeLanguageKind = com.example.language.LanguageInputMethodKind.DIRECT_QWERTY,
        palette = palette,
        clipboardEntries = emptyList(),
        onKeyAction = {},
        onCommitDirectText = {},
        onSwitchLanguage = {},
        onMoveCursorLeft = {},
        onMoveCursorRight = {},
        onCycleTheme = {},
        onTogglePinClip = {},
        onDeleteClip = {},
        onClearUnpinnedClips = {},
        onOpenSettings = {},
        modifier = androidx.compose.ui.Modifier.requiredWidth(400.dp),
        onToggleVoiceTyping = { micTapCount++ },
        isSuggestionModeActive = suggestionMode,
        suggestions = candidates,
        onSelectSuggestion = { selectedText = it.text },
      )
    }

    composeTestRule.waitForIdle()

    // State A: Normal Mode
    composeTestRule.onNodeWithTag("toolbar_normal_mode_row").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("keyboard_rows_container").assertIsDisplayed()
    val normalSurfaceHeight = com.example.keyboard.debugMeasuredSurfaceHeightPx
    assertTrue("Surface height must be measured", normalSurfaceHeight > 0)

    // State B: Active Typing -> Candidate Bar directly above keys shows max 3 suggestions with exact same height
    candidates =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "ক্ষ",
      )
    suggestionMode = true
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("toolbar_suggestion_mode_row").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_suggestion_0").assertIsDisplayed()
    composeTestRule.onNodeWithTag("toolbar_voice_button").assertIsDisplayed()
    assertEquals(
      "Keyboard surface height must remain completely stable with zero layout jump",
      normalSurfaceHeight,
      com.example.keyboard.debugMeasuredSurfaceHeightPx,
    )

    // Verify tapping suggestion & microphone both work cleanly
    composeTestRule.onNodeWithTag("toolbar_suggestion_0").performClick()
    composeTestRule.onNodeWithTag("toolbar_voice_button").performClick()
    composeTestRule.waitForIdle()
    assertEquals(candidates.first().text, selectedText)
    assertEquals(1, micTapCount)
  }

  @Test
  fun `15_state switching matrix toggle off on rapid typing and all four languages switch reliably without timers`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    service.suggestionDispatcher = Dispatchers.Unconfined
    val repo = KeyboardPreferencesRepository.getInstance(context)
    repo.setSmartSuggestionsEnabled(true)

    val editText = EditText(context)
    val ic = createEditTextInputConnection(editText)
    service.testInputConnectionOverride = ic

    val editorInfo =
      EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
        packageName = "com.example.chat"
        fieldId = 701
      }
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    // 1. Rapid typing with interleaved onUpdateSelection echoes (even after arbitrary time elapsed) must NOT flicker/clear
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    service.onUpdateSelection(0, 0, 1, 1, -1, -1)
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)

    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    service.handleKeyAction(KeyAction.CommitChar("l", "L"))
    // Simulate a late host onUpdateSelection echo for the previous position
    service.onUpdateSelection(1, 1, 2, 2, -1, -1)
    assertTrue("Forward typing echo must never drop active Suggestion Bar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertEquals("Hel", service.smartSuggestionState.value.activeComposingToken)
    assertTrue(service.smartSuggestionState.value.suggestions.size in 1..3)

    // External field clear (selection moves to 0, 0) immediately returns to Normal Toolbar (zero timer delay)
    editText.setText("")
    service.onUpdateSelection(3, 3, 0, 0, -1, -1)
    assertFalse("External clear to (0,0) must immediately return to Normal Toolbar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // 2. Live Smart Auto Suggestion OFF toggle while actively typing immediately clears and blocks suggestions
    service.handleKeyAction(KeyAction.CommitChar("t", "T"))
    service.handleKeyAction(KeyAction.CommitChar("h", "H"))
    assertTrue(service.smartSuggestionState.value.isSuggestionModeActive)
    val staleCandidate = service.smartSuggestionState.value.suggestions.first()

    repo.setSmartSuggestionsEnabled(false)
    assertFalse("Toggling Smart Auto Suggestion OFF must immediately restore Normal Toolbar", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Typing more characters while OFF must never show suggestions
    service.handleKeyAction(KeyAction.CommitChar("e", "E"))
    service.handleKeyAction(KeyAction.CommitChar("r", "R"))
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

    // Stale suggestion callback while OFF must be ignored safely
    val textBeforeStaleTap = editText.text.toString()
    service.selectSmartSuggestion(staleCandidate)
    assertEquals(textBeforeStaleTap, editText.text.toString())
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)

    // 3. Re-enabling Smart Auto Suggestion restores normal Suggestion Bar behavior
    repo.setSmartSuggestionsEnabled(true)
    service.handleKeyAction(KeyAction.Space)
    assertFalse(service.smartSuggestionState.value.isSuggestionModeActive)
    service.handleKeyAction(KeyAction.CommitChar("g", "G"))
    assertTrue("Re-enabling Smart Auto Suggestion must restore Suggestion Bar on next word", service.smartSuggestionState.value.isSuggestionModeActive)
    assertTrue(service.smartSuggestionState.value.suggestions.size in 1..3)

    // 4. Verify all 4 language modes follow exact state switching: Typing -> Suggestion Bar, Space/Enter -> Normal Toolbar
    val langSamples =
      listOf(
        LanguageManager.ID_ENGLISH to listOf("g", "o"),
        LanguageManager.ID_BANGLA_PROBHAT to listOf("আ", "ম"),
        LanguageManager.ID_BANGLISH to listOf("b", "h", "a"),
        LanguageManager.ID_HINDI_HINGLISH to listOf("n", "a", "m"),
      )
    for ((langId, chars) in langSamples) {
      editText.setText("")
      service.languageManager.setActiveLanguage(langId)
      service.onStartInputView(editorInfo, false)
      assertFalse("Language $langId must start in Normal Toolbar", service.smartSuggestionState.value.isSuggestionModeActive)

      for (ch in chars) {
        service.handleKeyAction(KeyAction.CommitChar(ch, ch))
      }
      assertTrue("Language $langId must show Suggestion Bar while typing", service.smartSuggestionState.value.isSuggestionModeActive)
      assertTrue("Language $langId must cap suggestions at 3", service.smartSuggestionState.value.suggestions.size in 1..3)

      service.handleKeyAction(KeyAction.Space)
      assertFalse("Language $langId must return to Normal Toolbar on Space", service.smartSuggestionState.value.isSuggestionModeActive)
      assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

      service.handleKeyAction(KeyAction.CommitChar(chars.first(), chars.first()))
      assertTrue("Language $langId must show Suggestion Bar when starting next word", service.smartSuggestionState.value.isSuggestionModeActive)

      service.handleKeyAction(KeyAction.Enter)
      assertFalse("Language $langId must return to Normal Toolbar on Enter", service.smartSuggestionState.value.isSuggestionModeActive)
    }

    // Restore default language & setting
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
    repo.setSmartSuggestionsEnabled(true)
  }
}
