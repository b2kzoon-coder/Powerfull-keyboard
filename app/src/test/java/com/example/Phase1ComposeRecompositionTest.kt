package com.example

import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.example.clipboard.ClipboardEntry
import com.example.keyboard.KeyboardSurface
import com.example.keyboard.debugKeyButtonRecompositionCount
import com.example.keyboard.debugRootRecompositionCount
import com.example.language.LanguageInputMethodKind
import com.example.layout.EnterActionType
import com.example.layout.KeyboardMode
import com.example.layout.ShiftState
import com.example.suggestion.SmartSuggestionCandidate
import com.example.suggestion.SmartSuggestionUiState
import com.example.theme.KeyboardThemePreset
import com.example.theme.KeyboardThemeRepository
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1ComposeRecompositionTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `composeRootAndKeyButtonsDoNotRecomposeOnSuggestionOrClipboardUpdates`() {
    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)
    val smartSuggestionHolder = mutableStateOf(SmartSuggestionUiState())
    val clipboardEntriesHolder = mutableStateOf<List<ClipboardEntry>>(emptyList())

    composeTestRule.setContent {
      KeyboardSurface(
        mode = KeyboardMode.ALPHABET,
        shiftState = ShiftState.LOWERCASE,
        enterActionType = EnterActionType.ENTER,
        portraitHeightPercent = 100,
        landscapeHeightPercent = 100,
        showNumberRow = false,
        showToolbar = true,
        cutCopyPasteEnabled = true,
        activeLanguageLabel = "English",
        activeLanguageBadge = "EN",
        activeLanguageKind = LanguageInputMethodKind.DIRECT_QWERTY,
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
        modifier = Modifier.requiredWidth(400.dp),
        smartSuggestionUiState = smartSuggestionHolder,
        smartSuggestionsEnabled = true,
        isSensitiveField = false,
        clipboardEntriesState = clipboardEntriesHolder,
      )
    }

    composeTestRule.waitForIdle()
    val initialRootRecompositions = debugRootRecompositionCount
    val initialKeyButtonRecompositions = debugKeyButtonRecompositionCount

    val listA =
      listOf(
        SmartSuggestionCandidate(text = "hello", isPrimary = true, score = 100),
        SmartSuggestionCandidate(text = "help", score = 90),
        SmartSuggestionCandidate(text = "here", score = 80),
      )
    val listB =
      listOf(
        SmartSuggestionCandidate(text = "world", isPrimary = true, score = 100),
        SmartSuggestionCandidate(text = "work", score = 90),
        SmartSuggestionCandidate(text = "would", score = 80),
      )

    smartSuggestionHolder.value =
      SmartSuggestionUiState(isSuggestionModeActive = true, activeComposingToken = "he", suggestions = listA)
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("toolbar_suggestion_0").assertIsDisplayed()

    smartSuggestionHolder.value =
      SmartSuggestionUiState(isSuggestionModeActive = true, activeComposingToken = "wo", suggestions = listB)
    composeTestRule.waitForIdle()

    clipboardEntriesHolder.value =
      listOf(
        ClipboardEntry(id = 1L, text = "Clip 1", createdAtMillis = 1000L, isPinned = false),
        ClipboardEntry(id = 2L, text = "Clip 2", createdAtMillis = 2000L, isPinned = true),
      )
    composeTestRule.waitForIdle()

    smartSuggestionHolder.value = SmartSuggestionUiState()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("toolbar_normal_mode_row").assertIsDisplayed()

    assertEquals(
      "KeyboardSurface root must NOT recompose when suggestions or clipboard entries update",
      initialRootRecompositions,
      debugRootRecompositionCount,
    )
    assertEquals(
      "KeyButtons must NOT recompose when suggestions or clipboard entries update",
      initialKeyButtonRecompositions,
      debugKeyButtonRecompositionCount,
    )
  }
}
