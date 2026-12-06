package com.example

import android.content.Context
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageManager
import com.example.layout.KeyAction
import com.example.layout.ShiftState
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.KeyboardUserConfig
import com.example.suggestion.SmartSuggestionEngine
import com.example.voice.v3.DictionaryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1PerformanceOptimizationTest {

  private val context: Context
    get() = ApplicationProvider.getApplicationContext()

  private class CountingEditTextInputConnection(
    private val editText: EditText,
  ) : BaseInputConnection(editText, true) {
    var getTextBeforeCursorCount: Int = 0
    var getSelectedTextCount: Int = 0
    var commitTextCount: Int = 0
    var deleteSurroundingTextCount: Int = 0

    override fun getEditable(): android.text.Editable = editText.editableText

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? {
      getTextBeforeCursorCount++
      return super.getTextBeforeCursor(length, flags)
    }

    override fun getSelectedText(flags: Int): CharSequence? {
      getSelectedTextCount++
      return super.getSelectedText(flags)
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
      commitTextCount++
      return super.commitText(text, newCursorPosition)
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
      deleteSurroundingTextCount++
      return super.deleteSurroundingText(beforeLength, afterLength)
    }

    fun resetCounts() {
      getTextBeforeCursorCount = 0
      getSelectedTextCount = 0
      commitTextCount = 0
      deleteSurroundingTextCount = 0
    }
  }

  @Test
  fun `1_rapidConsecutiveTypingEliminatesRedundantInputConnectionBinderIpcsAndPreservesExactText`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      service.suggestionDispatcher = Dispatchers.Unconfined
      val repo = KeyboardPreferencesRepository.getInstance(context)
      repo.setSmartSuggestionsEnabled(true)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val editText = EditText(context)
      val ic = CountingEditTextInputConnection(editText)
      service.testInputConnectionOverride = ic

      val editorInfo =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
          packageName = "com.example.notes"
          fieldId = 901
        }
      service.onStartInput(editorInfo, false)
      service.onStartInputView(editorInfo, false)
      ic.resetCounts()

      // Type a 12-letter word continuously and simulate forward-typing onUpdateSelection echoes
      val word = "optimization"
      var cursorPos = 0
      for (ch in word) {
        service.handleKeyPressDown(KeyAction.CommitChar(ch.toString(), ch.uppercase()))
        service.handleKeyAction(KeyAction.CommitChar(ch.toString(), ch.uppercase()))
        val prev = cursorPos
        cursorPos++
        service.onUpdateSelection(prev, prev, cursorPos, cursorPos, -1, -1)
      }

      // Exact text committed without missed or duplicated keystrokes (auto-cap on first char)
      assertEquals("Optimization", editText.text.toString())
      assertEquals(12, ic.commitTextCount)
      // Snapshot cache: at most 1 getTextBeforeCursor IPC for the entire 12-char word + 12 onUpdateSelection echoes!
      assertTrue(
        "Expected <= 1 getTextBeforeCursor IPC across 12 consecutive chars and echoes, got ${ic.getTextBeforeCursorCount}",
        ic.getTextBeforeCursorCount <= 1,
      )

      // Press Backspace when onUpdateSelection already confirmed no selection (cursorPos == cursorPos)
      ic.resetCounts()
      service.handleKeyAction(KeyAction.Backspace)
      assertEquals("Optimizatio", editText.text.toString())
      assertEquals(
        "Backspace must skip getSelectedText(0) IPC when selection state is known empty",
        0,
        ic.getSelectedTextCount,
      )

      // External cursor jump backward must invalidate snapshot, clear suggestions, and read fresh text on next keystroke
      ic.resetCounts()
      editText.setSelection(4) // cursor after "Opti"
      service.onUpdateSelection(11, 11, 4, 4, -1, -1)
      assertFalse(
        "External cursor jump must clear previous composing suggestions",
        service.smartSuggestionState.value.isSuggestionModeActive,
      )
      service.handleKeyAction(KeyAction.CommitChar("m", "M"))
      assertTrue(
        "Typing after external cursor jump must fetch fresh before-cursor text",
        ic.getTextBeforeCursorCount >= 1,
      )
      assertEquals("Optim", service.smartSuggestionState.value.activeComposingToken)

      // Rapid 50-char typing across multiple words preserves every character
      editText.setText("")
      service.onStartInputView(editorInfo, false)
      val sentence = "quick brown fox jumps over the lazy dog every day"
      for (ch in sentence) {
        if (ch == ' ') {
          service.handleKeyAction(KeyAction.Space)
        } else {
          service.handleKeyAction(KeyAction.CommitChar(ch.toString(), ch.uppercase()))
        }
      }
      assertEquals(
        "Quick brown fox jumps over the lazy dog every day",
        editText.text.toString(),
      )
    } finally {
      service.onDestroy()
    }
  }

  @Test
  fun `2_bengaliYaPhalaUsesSingleBeforeCursorIpcAndPreservesConjuncts`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      service.suggestionDispatcher = Dispatchers.Unconfined
      val repo = KeyboardPreferencesRepository.getInstance(context)
      repo.setSmartSuggestionsEnabled(true)
      service.languageManager.setActiveLanguage(LanguageManager.ID_BANGLA_PROBHAT)

      val editText = EditText(context)
      val ic = CountingEditTextInputConnection(editText)
      service.testInputConnectionOverride = ic

      val editorInfo =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT
          packageName = "com.example.chat"
          fieldId = 902
        }
      service.onStartInput(editorInfo, false)
      service.onStartInputView(editorInfo, false)

      // Type 'ব' then ya-phala '্য' (previously queried getTextBeforeCursor twice)
      service.handleKeyAction(KeyAction.CommitChar("ব", "ব"))
      ic.resetCounts()
      service.handleKeyAction(KeyAction.CommitChar("্য", "্য"))

      assertEquals("ব্য", editText.text.toString())
      assertTrue(
        "Ya-phala must use cached snapshot or at most 1 getTextBeforeCursor IPC, got ${ic.getTextBeforeCursorCount}",
        ic.getTextBeforeCursorCount <= 1,
      )
    } finally {
      service.onDestroy()
    }
  }

  @Test
  fun `3_asyncSuggestionEngineCancelsObsoleteJobsAndRejectsStaleGenerations`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      val testDispatcher = StandardTestDispatcher()
      service.suggestionDispatcher = testDispatcher
      SmartSuggestionEngine.clearCache()

      val repo = KeyboardPreferencesRepository.getInstance(context)
      repo.setSmartSuggestionsEnabled(true)
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val editText = EditText(context)
      val ic = CountingEditTextInputConnection(editText)
      service.testInputConnectionOverride = ic

      val normalEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT
          packageName = "com.example.notes"
          fieldId = 903
        }
      service.onStartInput(normalEditor, false)
      service.onStartInputView(normalEditor, false)

      // 1. Rapid keystrokes before background dispatcher runs: obsolete jobs cancelled, only final token wins
      service.handleKeyAction(KeyAction.CommitChar("h", "H"))
      service.handleKeyAction(KeyAction.CommitChar("e", "E"))
      service.handleKeyAction(KeyAction.CommitChar("l", "L"))

      testDispatcher.scheduler.advanceUntilIdle()
      val stateAfterHel = service.smartSuggestionState.value
      assertTrue(stateAfterHel.isSuggestionModeActive)
      assertEquals("Hel", stateAfterHel.activeComposingToken)
      assertTrue(stateAfterHel.suggestions.size in 1..3)

      // 2. Typing then pressing Space BEFORE async suggestion completes: stale result must NEVER reappear
      SmartSuggestionEngine.clearCache()
      service.handleKeyAction(KeyAction.Space)
      service.handleKeyAction(KeyAction.CommitChar("t", "T"))
      service.handleKeyAction(KeyAction.CommitChar("h", "H"))
      // Immediately hit Space before background coroutine runs
      service.handleKeyAction(KeyAction.Space)
      testDispatcher.scheduler.advanceUntilIdle()

      assertFalse(
        "Stale background suggestions must never overwrite cleared state after Space",
        service.smartSuggestionState.value.isSuggestionModeActive,
      )
      assertTrue(service.smartSuggestionState.value.suggestions.isEmpty())

      // 3. Typing then switching to sensitive field BEFORE async suggestion completes
      SmartSuggestionEngine.clearCache()
      service.handleKeyAction(KeyAction.CommitChar("w", "W"))
      service.handleKeyAction(KeyAction.CommitChar("o", "O"))
      val webPasswordEditor =
        EditorInfo().apply {
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
          packageName = "com.example.browser"
          fieldId = 904
        }
      service.onStartInput(webPasswordEditor, false)
      service.onStartInputView(webPasswordEditor, false)
      testDispatcher.scheduler.advanceUntilIdle()

      assertTrue(service.isCurrentFieldSensitive)
      assertFalse(
        "Stale background suggestions must never appear in sensitive password field",
        service.smartSuggestionState.value.isSuggestionModeActive,
      )
    } finally {
      service.onDestroy()
    }
  }

  @Test
  fun `4_preNormalizedSuggestionEngineCacheAndMultilingualAccuracy`() {
    SmartSuggestionEngine.clearCache()
    val dictManager = DictionaryManager.getInstance(context)
    SmartSuggestionEngine.warmUp(LanguageManager.ID_ENGLISH)
    SmartSuggestionEngine.warmUp(LanguageManager.ID_BANGLA_PROBHAT)
    SmartSuggestionEngine.warmUp(LanguageManager.ID_BANGLISH)
    SmartSuggestionEngine.warmUp(LanguageManager.ID_HINDI_HINGLISH)

    // English prefix + cache hit verification
    val enFirst =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
        dictionaryManager = dictManager,
      )
    assertTrue(enFirst.size in 1..3)
    val enCached =
      SmartSuggestionEngine.getCachedSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "hel",
      )
    assertNotNull("Second lookup should hit bounded LRU suggestion cache", enCached)
    assertEquals(enFirst, enCached)

    // Typo correction preserved
    val typo =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_ENGLISH,
        activeToken = "teh",
        dictionaryManager = dictManager,
      )
    assertEquals("the", typo.first().text)

    // Bengali Probhat combining/conjunct preserved
    val bn =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLA_PROBHAT,
        activeToken = "ক্ষ",
        dictionaryManager = dictManager,
      )
    assertTrue(bn.size in 1..3)
    assertTrue(bn.any { it.text.startsWith("ক্ষ") && it.text.length > 3 })

    // Banglish preserved
    val banglish =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_BANGLISH,
        activeToken = "ke",
        dictionaryManager = dictManager,
      )
    assertTrue(banglish.any { it.text == "kemon" })

    // Hindi Hinglish preserved
    val hinglish =
      SmartSuggestionEngine.computeSuggestions(
        languageId = LanguageManager.ID_HINDI_HINGLISH,
        activeToken = "namas",
        dictionaryManager = dictManager,
      )
    assertTrue(hinglish.any { it.text == "नमस्ते" })
  }

  @Test
  fun `5_webPasswordFieldSuppressesAutoCapAndUserConfigMemoizesSubConfigs`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      service.suggestionDispatcher = Dispatchers.Unconfined
      service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)

      val editText = EditText(context)
      val ic = CountingEditTextInputConnection(editText)
      service.testInputConnectionOverride = ic

      val webPasswordEditor =
        EditorInfo().apply {
          inputType =
            InputType.TYPE_CLASS_TEXT or
              InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD or
              InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
          packageName = "com.example.browser"
          fieldId = 905
        }
      service.onStartInput(webPasswordEditor, false)
      service.onStartInputView(webPasswordEditor, false)

      assertTrue("Web password field must be marked sensitive", service.isCurrentFieldSensitive)
      assertEquals(
        "Web password field must suppress auto-cap (LOWERCASE)",
        ShiftState.LOWERCASE,
        service.sessionState.value.shiftState,
      )

      // Verify KeyboardUserConfig memoizes sub-config objects (zero repeated allocations)
      val config = KeyboardUserConfig()
      assertSame(config.rgbConfig, config.rgbConfig)
      assertSame(config.keyPressEffectConfig, config.keyPressEffectConfig)
      assertSame(config.customBackgroundConfig, config.customBackgroundConfig)
    } finally {
      service.onDestroy()
    }
  }
}
