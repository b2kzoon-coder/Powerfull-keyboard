package com.example.toolbar

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.clipboard.ClipboardEntry
import com.example.keyboard.KeyboardTypography
import com.example.suggestion.SmartSuggestionCandidate
import com.example.suggestion.SmartSuggestionUiState
import com.example.theme.CustomBackgroundConfig
import com.example.theme.KeyboardPalette

private val ToolbarButtonCornerShape = RoundedCornerShape(4.dp)
private val SuggestionChipCornerShape = RoundedCornerShape(6.dp)
private val VoiceIndicatorPillShape = RoundedCornerShape(12.dp)
private val VoiceRecordingRed = Color(0xFFE53935)
private val VoiceRecordingPillBg = VoiceRecordingRed.copy(alpha = 0.15f)

internal val ToolbarMicIconSize: Dp = 24.dp
internal val ToolbarMicTouchTargetWidth: Dp = 48.dp

internal var debugVoiceToolbarRecompositionCount: Int = 0
internal var lastMeasuredMicButtonWidthPx: Int = 0
internal var lastMeasuredMicButtonHeightPx: Int = 0
internal var lastMeasuredMicIconWidthPx: Int = 0
internal var lastMeasuredMicIconHeightPx: Int = 0
internal var lastMeasuredMicButtonRightInToolbarPx: Float = 0f

@Composable
fun KeyboardToolbar(
  palette: KeyboardPalette,
  isClipboardOpen: Boolean,
  clipboardCount: Int,
  activeLanguageBadge: String,
  onToggleClipboard: () -> Unit,
  onSwitchLanguage: () -> Unit,
  onMoveCursorLeft: () -> Unit,
  onMoveCursorRight: () -> Unit,
  onCycleTheme: () -> Unit,
  onOpenSettings: () -> Unit,
  height: Dp = 36.dp,
  modifier: Modifier = Modifier,
  isLanguageSelectorOpen: Boolean = false,
  onOpenLanguageSelector: () -> Unit = onSwitchLanguage,
  isVoiceTypingOpen: Boolean = false,
  voiceListeningState: State<Boolean>? = null,
  voiceRmsScaleState: State<Float>? = null,
  onToggleVoiceTyping: () -> Unit = {},
  isTranslatorOpen: Boolean = false,
  onToggleTranslator: () -> Unit = {},
  customBackgroundConfig: CustomBackgroundConfig = CustomBackgroundConfig(),
  isSuggestionModeActive: Boolean = false,
  suggestions: List<SmartSuggestionCandidate> = emptyList(),
  onSelectSuggestion: (SmartSuggestionCandidate) -> Unit = {},
  smartSuggestionUiState: State<SmartSuggestionUiState>? = null,
  smartSuggestionsEnabled: Boolean = true,
  isSensitiveField: Boolean = false,
  isAlphabetModeForSuggestions: Boolean = true,
  clipboardEntriesState: State<List<ClipboardEntry>>? = null,
) {
  val density = LocalDensity.current
  val fontDamping = KeyboardTypography.getEffectiveFontScaleDamping(density.fontScale)
  val badgeFontSize = (11f * fontDamping).sp
  val suggestionFontSize = (13.5f * fontDamping).sp

  val effectivePalette = remember(palette, customBackgroundConfig.isImageActive) {
    if (customBackgroundConfig.isImageActive) {
      palette.copy(
        toolbarBackground = Color(0x20000000),
        keyBackground = Color(0x32000000),
        keyTextPrimary = Color(0xFFFFFFFF),
        keyTextSecondary = Color(0xCCFFFFFF),
        dividerColor = Color(0x35FFFFFF),
      )
    } else palette
  }

  val activeVoiceTypingOpen = voiceListeningState?.value ?: isVoiceTypingOpen

  if (com.example.BuildConfig.DEBUG) {
    SideEffect {
      debugVoiceToolbarRecompositionCount++
    }
  }

  BoxWithConstraints(
    modifier =
      modifier
        .fillMaxWidth()
        .height(height)
        .focusProperties { canFocus = false }
        .background(effectivePalette.toolbarBackground)
        .testTag("keyboard_toolbar"),
  ) {
    val availableWidthDp =
      com.example.keyboard.ResponsiveLayoutEngine.resolveAvailableWidthDp(
        constraints = constraints,
        density = density,
        fallbackWidthDp = maxWidth.value,
      )
    val toolbarMetrics =
      remember(availableWidthDp) {
        com.example.keyboard.ResponsiveLayoutEngine.computeToolbarMetrics(availableWidthDp)
      }
    val buttonPaddingH = toolbarMetrics.buttonPaddingH
    val itemSpacing = toolbarMetrics.itemSpacing
    val showCursorArrows = toolbarMetrics.showCursorArrows

    Row(
      modifier =
        Modifier.fillMaxWidth()
          .fillMaxHeight()
          .padding(horizontal = toolbarMetrics.horizontalContainerPaddingDp)
          .focusProperties { canFocus = false },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      // Replaceable left area (isolated state reader so suggestion/clipboard updates never
      // recompose the outer KeyboardSurface or permanently anchored Microphone button).
      ToolbarReplaceableArea(
        palette = effectivePalette,
        customBackgroundConfig = customBackgroundConfig,
        toolbarMetrics = toolbarMetrics,
        buttonPaddingH = buttonPaddingH,
        itemSpacing = itemSpacing,
        badgeFontSize = badgeFontSize,
        suggestionFontSize = suggestionFontSize,
        showCursorArrows = showCursorArrows,
        isLanguageSelectorOpen = isLanguageSelectorOpen,
        activeLanguageBadge = activeLanguageBadge,
        onOpenLanguageSelector = onOpenLanguageSelector,
        isClipboardOpen = isClipboardOpen,
        clipboardCountFallback = clipboardCount,
        clipboardEntriesState = clipboardEntriesState,
        onToggleClipboard = onToggleClipboard,
        isTranslatorOpen = isTranslatorOpen,
        onToggleTranslator = onToggleTranslator,
        activeVoiceTypingOpen = activeVoiceTypingOpen,
        onToggleVoiceTyping = onToggleVoiceTyping,
        onMoveCursorLeft = onMoveCursorLeft,
        onMoveCursorRight = onMoveCursorRight,
        onCycleTheme = onCycleTheme,
        onOpenSettings = onOpenSettings,
        isSuggestionModeActiveFallback = isSuggestionModeActive,
        suggestionsFallback = suggestions,
        smartSuggestionUiState = smartSuggestionUiState,
        smartSuggestionsEnabled = smartSuggestionsEnabled,
        isSensitiveField = isSensitiveField,
        isAlphabetModeForSuggestions = isAlphabetModeForSuggestions,
        onSelectSuggestion = onSelectSuggestion,
        modifier =
          Modifier.weight(1f)
            .fillMaxHeight()
            .clipToBounds()
            .focusProperties { canFocus = false }
            .testTag("toolbar_replaceable_area"),
      )

      // Shared, reusable Microphone button permanently anchored at the far right across both
      // Normal Mode and Suggestion Mode across all 4 layouts.
      ToolbarMicrophoneButton(
        palette = effectivePalette,
        activeVoiceTypingOpen = activeVoiceTypingOpen,
        voiceRmsScaleState = voiceRmsScaleState,
        onToggleVoiceTyping = onToggleVoiceTyping,
      )
    }
  }
}

@Composable
private fun ToolbarReplaceableArea(
  palette: KeyboardPalette,
  customBackgroundConfig: CustomBackgroundConfig,
  toolbarMetrics: com.example.keyboard.ResponsiveLayoutEngine.ResponsiveToolbarMetrics,
  buttonPaddingH: Dp,
  itemSpacing: Dp,
  badgeFontSize: androidx.compose.ui.unit.TextUnit,
  suggestionFontSize: androidx.compose.ui.unit.TextUnit,
  showCursorArrows: Boolean,
  isLanguageSelectorOpen: Boolean,
  activeLanguageBadge: String,
  onOpenLanguageSelector: () -> Unit,
  isClipboardOpen: Boolean,
  clipboardCountFallback: Int,
  clipboardEntriesState: State<List<ClipboardEntry>>?,
  onToggleClipboard: () -> Unit,
  isTranslatorOpen: Boolean,
  onToggleTranslator: () -> Unit,
  activeVoiceTypingOpen: Boolean,
  onToggleVoiceTyping: () -> Unit,
  onMoveCursorLeft: () -> Unit,
  onMoveCursorRight: () -> Unit,
  onCycleTheme: () -> Unit,
  onOpenSettings: () -> Unit,
  isSuggestionModeActiveFallback: Boolean,
  suggestionsFallback: List<SmartSuggestionCandidate>,
  smartSuggestionUiState: State<SmartSuggestionUiState>?,
  smartSuggestionsEnabled: Boolean,
  isSensitiveField: Boolean,
  isAlphabetModeForSuggestions: Boolean,
  onSelectSuggestion: (SmartSuggestionCandidate) -> Unit,
  modifier: Modifier = Modifier,
) {
  val liveSuggestionUi = smartSuggestionUiState?.value
  val resolvedSuggestions =
    if (liveSuggestionUi != null) {
      if (smartSuggestionsEnabled && !isSensitiveField) liveSuggestionUi.suggestions else emptyList()
    } else {
      suggestionsFallback
    }
  val resolvedSuggestionMode =
    if (liveSuggestionUi != null) {
      smartSuggestionsEnabled &&
        !isSensitiveField &&
        isAlphabetModeForSuggestions &&
        liveSuggestionUi.isSuggestionModeActive &&
        liveSuggestionUi.suggestions.isNotEmpty() &&
        (
          liveSuggestionUi.activeComposingToken.isNotEmpty() ||
            liveSuggestionUi.suggestions.any { it.isNextWordPrediction }
        )
    } else {
      isSuggestionModeActiveFallback
    }
  val showSuggestionsInToolbar =
    resolvedSuggestionMode &&
      resolvedSuggestions.isNotEmpty() &&
      !activeVoiceTypingOpen &&
      !isClipboardOpen &&
      !isLanguageSelectorOpen &&
      !isTranslatorOpen

  val resolvedClipboardCount = clipboardEntriesState?.value?.size ?: clipboardCountFallback

  Box(
    modifier = modifier,
    contentAlignment = Alignment.CenterStart,
  ) {
    AnimatedContent(
      targetState = showSuggestionsInToolbar,
      transitionSpec = {
        if (targetState) {
          (fadeIn(animationSpec = tween(durationMillis = 80)) +
            slideInHorizontally(animationSpec = tween(durationMillis = 90)) {
              it / 16
            }) togetherWith
            (fadeOut(animationSpec = tween(durationMillis = 55)) +
              slideOutHorizontally(animationSpec = tween(durationMillis = 55)) { -it / 16 })
        } else {
          (fadeIn(animationSpec = tween(durationMillis = 80)) +
            slideInHorizontally(animationSpec = tween(durationMillis = 90)) {
              -it / 16
            }) togetherWith
            (fadeOut(animationSpec = tween(durationMillis = 55)) +
              slideOutHorizontally(animationSpec = tween(durationMillis = 55)) { it / 16 })
        }
      },
      label = "toolbar_mode_transition",
      modifier = Modifier.fillMaxSize().focusProperties { canFocus = false },
    ) { inSuggestionMode ->
      if (inSuggestionMode) {
        ToolbarSmartSuggestionsRow(
          palette = palette,
          suggestions = resolvedSuggestions,
          suggestionFontSize = suggestionFontSize,
          onSelectSuggestion = onSelectSuggestion,
        )
      } else {
        ToolbarNormalActionsRow(
          palette = palette,
          customBackgroundConfig = customBackgroundConfig,
          toolbarMetrics = toolbarMetrics,
          buttonPaddingH = buttonPaddingH,
          itemSpacing = itemSpacing,
          badgeFontSize = badgeFontSize,
          showCursorArrows = showCursorArrows,
          isLanguageSelectorOpen = isLanguageSelectorOpen,
          activeLanguageBadge = activeLanguageBadge,
          onOpenLanguageSelector = onOpenLanguageSelector,
          isClipboardOpen = isClipboardOpen,
          clipboardCount = resolvedClipboardCount,
          onToggleClipboard = onToggleClipboard,
          isTranslatorOpen = isTranslatorOpen,
          onToggleTranslator = onToggleTranslator,
          activeVoiceTypingOpen = activeVoiceTypingOpen,
          onToggleVoiceTyping = onToggleVoiceTyping,
          onMoveCursorLeft = onMoveCursorLeft,
          onMoveCursorRight = onMoveCursorRight,
          onCycleTheme = onCycleTheme,
          onOpenSettings = onOpenSettings,
        )
      }
    }
  }
}

@Composable
private fun ToolbarNormalActionsRow(
  palette: KeyboardPalette,
  customBackgroundConfig: CustomBackgroundConfig,
  toolbarMetrics: com.example.keyboard.ResponsiveLayoutEngine.ResponsiveToolbarMetrics,
  buttonPaddingH: Dp,
  itemSpacing: Dp,
  badgeFontSize: androidx.compose.ui.unit.TextUnit,
  showCursorArrows: Boolean,
  isLanguageSelectorOpen: Boolean,
  activeLanguageBadge: String,
  onOpenLanguageSelector: () -> Unit,
  isClipboardOpen: Boolean,
  clipboardCount: Int,
  onToggleClipboard: () -> Unit,
  isTranslatorOpen: Boolean,
  onToggleTranslator: () -> Unit,
  activeVoiceTypingOpen: Boolean,
  onToggleVoiceTyping: () -> Unit,
  onMoveCursorLeft: () -> Unit,
  onMoveCursorRight: () -> Unit,
  onCycleTheme: () -> Unit,
  onOpenSettings: () -> Unit,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .fillMaxHeight()
        .focusProperties { canFocus = false }
        .testTag("toolbar_normal_mode_row"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    // Left action cluster (Language badge, Clipboard, Translator)
    Row(
      modifier =
        Modifier.weight(1f, fill = false)
          .fillMaxHeight()
          .focusProperties { canFocus = false },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(itemSpacing),
    ) {
      // Language selector badge pill - opens language selection panel
      Row(
        modifier =
          Modifier.widthIn(
            min = toolbarMetrics.badgeMinWidth,
            max = toolbarMetrics.badgeMaxWidth,
          )
            .focusProperties { canFocus = false }
            .clip(ToolbarButtonCornerShape)
            .background(
              if (isLanguageSelectorOpen) palette.accentKeyBackground else palette.keyBackground
            )
            .clickable(onClick = onOpenLanguageSelector)
            .padding(horizontal = buttonPaddingH, vertical = 4.dp)
            .testTag("toolbar_language_badge"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        val badgeTint =
          if (isLanguageSelectorOpen) palette.accentKeyText
          else if (customBackgroundConfig.isImageActive) Color.White
          else palette.accentKeyBackground
        Icon(
          imageVector = Icons.Outlined.Language,
          contentDescription = stringResource(R.string.cd_language_selector),
          tint = badgeTint,
          modifier = Modifier.requiredSize(13.dp),
        )
        Text(
          text = activeLanguageBadge,
          color = badgeTint,
          fontSize = badgeFontSize,
          fontWeight = FontWeight.Bold,
          maxLines = 1,
          softWrap = false,
          overflow = TextOverflow.Clip,
        )
        Icon(
          imageVector = Icons.Filled.ArrowDropDown,
          contentDescription = null,
          tint = badgeTint,
          modifier = Modifier.requiredSize(13.dp),
        )
      }

      // Clipboard button
      Row(
        modifier =
          Modifier.focusProperties { canFocus = false }
            .clip(ToolbarButtonCornerShape)
            .background(
              if (isClipboardOpen) palette.accentKeyBackground else palette.keyBackground
            )
            .clickable(onClick = onToggleClipboard)
            .padding(horizontal = (buttonPaddingH + 0.5.dp), vertical = 4.dp)
            .testTag("toolbar_clipboard_button"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.ContentPaste,
          contentDescription = stringResource(R.string.cd_open_clipboard),
          tint = if (isClipboardOpen) palette.accentKeyText else palette.keyTextPrimary,
          modifier = Modifier.requiredSize(toolbarMetrics.leftIconSize),
        )
        if (clipboardCount > 0) {
          Text(
            text = clipboardCount.toString(),
            color = if (isClipboardOpen) palette.accentKeyText else palette.keyTextSecondary,
            fontSize = badgeFontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
          )
        }
      }

      // Translator button
      Box(
        modifier =
          Modifier.focusProperties { canFocus = false }
            .clip(ToolbarButtonCornerShape)
            .background(
              if (isTranslatorOpen) palette.accentKeyBackground else palette.keyBackground
            )
            .clickable(onClick = onToggleTranslator)
            .padding(horizontal = buttonPaddingH, vertical = 4.dp)
            .testTag("toolbar_translate_button"),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.Default.Translate,
          contentDescription = stringResource(R.string.cd_translate),
          tint = if (isTranslatorOpen) palette.accentKeyText else palette.keyTextPrimary,
          modifier = Modifier.requiredSize(toolbarMetrics.leftIconSize),
        )
      }
    }

    // Right action cluster before Microphone (Voice Listening indicator OR Cursor Left/Right, Theme, Settings)
    Row(
      modifier = Modifier.fillMaxHeight().focusProperties { canFocus = false },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(toolbarMetrics.rightClusterSpacing),
    ) {
      if (activeVoiceTypingOpen) {
        // Active recording indicator pill - tap stops voice typing silently without click sound
        Row(
          modifier =
            Modifier.focusProperties { canFocus = false }
              .clip(VoiceIndicatorPillShape)
              .background(VoiceRecordingPillBg)
              .semantics {
                role = Role.Button
                onClick {
                  onToggleVoiceTyping()
                  true
                }
              }
              .pointerInput(onToggleVoiceTyping) {
                detectTapGestures(onTap = { onToggleVoiceTyping() })
              }
              .padding(horizontal = buttonPaddingH, vertical = 3.dp)
              .testTag("toolbar_voice_recording_indicator"),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Box(
            modifier =
              Modifier.requiredSize(6.dp)
                .clip(CircleShape)
                .background(VoiceRecordingRed)
          )
          Text(
            text = "Listening…",
            color = VoiceRecordingRed,
            fontSize = badgeFontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
          )
        }
      } else {
        if (showCursorArrows) {
          // Cursor left
          ToolbarIconButton(
            onClick = onMoveCursorLeft,
            tag = "toolbar_cursor_left",
            paddingH = buttonPaddingH,
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
              contentDescription = stringResource(R.string.cd_cursor_left),
              tint = palette.keyTextPrimary,
              modifier = Modifier.requiredSize(toolbarMetrics.rightArrowIconSize),
            )
          }

          // Cursor right
          ToolbarIconButton(
            onClick = onMoveCursorRight,
            tag = "toolbar_cursor_right",
            paddingH = buttonPaddingH,
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
              contentDescription = stringResource(R.string.cd_cursor_right),
              tint = palette.keyTextPrimary,
              modifier = Modifier.requiredSize(toolbarMetrics.rightArrowIconSize),
            )
          }
        }

        // Quick theme cycle
        ToolbarIconButton(
          onClick = onCycleTheme,
          tag = "toolbar_theme_button",
          paddingH = buttonPaddingH,
        ) {
          Icon(
            imageVector = Icons.Outlined.Palette,
            contentDescription = "Switch keyboard theme",
            tint = palette.keyTextSecondary,
            modifier = Modifier.requiredSize(toolbarMetrics.rightActionIconSize),
          )
        }

        // Open Keyboard Settings App
        ToolbarIconButton(
          onClick = onOpenSettings,
          tag = "toolbar_settings_button",
          paddingH = buttonPaddingH,
        ) {
          Icon(
            imageVector = Icons.Outlined.Settings,
            contentDescription = stringResource(R.string.cd_open_settings),
            tint = palette.keyTextSecondary,
            modifier = Modifier.requiredSize(toolbarMetrics.rightActionIconSize),
          )
        }
      }
    }
  }
}

/**
 * Renders up to 3 evenly balanced Smart Word Suggestion slots in the replaceable left toolbar area
 * while keeping the far-right Microphone button untouched and visible.
 */
@Composable
private fun ToolbarSmartSuggestionsRow(
  palette: KeyboardPalette,
  suggestions: List<SmartSuggestionCandidate>,
  suggestionFontSize: androidx.compose.ui.unit.TextUnit,
  onSelectSuggestion: (SmartSuggestionCandidate) -> Unit,
) {
  val visibleSuggestions = remember(suggestions) { suggestions.take(3) }

  Row(
    modifier =
      Modifier.fillMaxWidth()
        .fillMaxHeight()
        .padding(end = 4.dp)
        .focusProperties { canFocus = false }
        .testTag("toolbar_suggestion_mode_row"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    visibleSuggestions.forEachIndexed { index, candidate ->
      val isPrimary = candidate.isPrimary || index == 0
      val chipBg =
        if (isPrimary) {
          palette.accentKeyBackground.copy(alpha = 0.18f)
        } else {
          palette.keyBackground.copy(alpha = 0.65f)
        }
      val chipTextColor =
        if (isPrimary) {
          palette.keyTextPrimary
        } else {
          palette.keyTextSecondary
        }

      Box(
        modifier =
          Modifier.weight(1f)
            .fillMaxHeight()
            .padding(vertical = 3.dp)
            .focusProperties { canFocus = false }
            .clip(SuggestionChipCornerShape)
            .background(chipBg)
            .clickable { onSelectSuggestion(candidate) }
            .padding(horizontal = 6.dp)
            .testTag("toolbar_suggestion_$index"),
        contentAlignment = Alignment.Center,
      ) {
        val isIndicText =
          remember(candidate.text) {
            KeyboardTypography.isBengali(candidate.text) ||
              KeyboardTypography.isDevanagari(candidate.text)
          }
        Text(
          text = candidate.text,
          color = chipTextColor,
          fontSize = suggestionFontSize,
          fontFamily =
            if (isIndicText) com.example.ui.theme.BengaliFontFamily
            else androidx.compose.ui.text.font.FontFamily.Default,
          fontWeight = if (isPrimary) FontWeight.Bold else FontWeight.Medium,
          maxLines = 1,
          softWrap = false,
          overflow = TextOverflow.Ellipsis,
          textAlign = TextAlign.Center,
        )
      }

      if (index < visibleSuggestions.lastIndex) {
        Box(
          modifier =
            Modifier.width(1.dp)
              .height(16.dp)
              .background(palette.dividerColor.copy(alpha = 0.45f)),
        )
      }
    }
  }
}

/**
 * Shared, reusable Microphone Icon button component used consistently across all four keyboard
 * layouts (English QWERTY, Bangla Probhat, Banglish, and Hindi) and across both Normal Mode
 * and Suggestion Mode.
 *
 * Guarantees:
 * - Fixed 48dp horizontal touch target width (`ToolbarMicTouchTargetWidth`).
 * - Fixed 24dp visual microphone icon dimensions (`ToolbarMicIconSize`) via `requiredSize` so parent
 *   row constraints can never shrink the icon.
 * - Centered vertical and horizontal alignment at the far right of the toolbar.
 */
@Composable
internal fun ToolbarMicrophoneButton(
  palette: KeyboardPalette,
  activeVoiceTypingOpen: Boolean,
  voiceRmsScaleState: State<Float>?,
  onToggleVoiceTyping: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val currentDensity = LocalDensity.current.density
  Box(
    modifier =
      modifier
        .width(if (currentDensity > 0f) ToolbarMicTouchTargetWidth else ToolbarMicTouchTargetWidth)
        .fillMaxHeight()
        .focusProperties { canFocus = false }
        .clip(ToolbarButtonCornerShape)
        .let {
          if (activeVoiceTypingOpen) it.background(VoiceRecordingRed) else it
        }
        .semantics {
          role = Role.Button
          onClick {
            onToggleVoiceTyping()
            true
          }
        }
        .pointerInput(onToggleVoiceTyping) {
          detectTapGestures(onTap = { onToggleVoiceTyping() })
        }
        .then(
          if (com.example.BuildConfig.DEBUG) {
            Modifier.onGloballyPositioned { coords ->
              lastMeasuredMicButtonWidthPx = coords.size.width
              lastMeasuredMicButtonHeightPx = coords.size.height
              lastMeasuredMicButtonRightInToolbarPx =
                (coords.parentLayoutCoordinates?.positionInParent()?.x ?: 0f) +
                  coords.positionInParent().x +
                  coords.size.width
            }
          } else {
            Modifier
          }
        )
        .testTag("toolbar_voice_button"),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      contentAlignment = Alignment.Center,
      modifier =
        Modifier.requiredSize(ToolbarMicIconSize).graphicsLayer {
          val scale = if (activeVoiceTypingOpen) (voiceRmsScaleState?.value ?: 1.0f) else 1.0f
          scaleX = scale
          scaleY = scale
        },
    ) {
      if (activeVoiceTypingOpen) {
        // Live pulsing glow ring when speech/sound is active
        Box(
          modifier =
            Modifier.requiredSize(ToolbarMicIconSize)
              .graphicsLayer {
                val scale = voiceRmsScaleState?.value ?: 1.0f
                val ringScale = 1.0f + ((scale - 1.0f) * 1.6f).coerceAtLeast(0f)
                scaleX = ringScale
                scaleY = ringScale
                alpha = (((scale - 1.0f) / 0.25f) * 0.45f).coerceIn(0f, 0.45f)
              }
              .background(Color.White, CircleShape),
        )
      }
      Icon(
        imageVector = if (activeVoiceTypingOpen) Icons.Filled.Mic else Icons.Outlined.Mic,
        contentDescription = stringResource(R.string.cd_voice_typing),
        tint = if (activeVoiceTypingOpen) Color.White else palette.accentKeyBackground,
        modifier =
          Modifier.size(ToolbarMicIconSize)
            .requiredSize(ToolbarMicIconSize)
            .then(
              if (com.example.BuildConfig.DEBUG) {
                Modifier.onGloballyPositioned { coords ->
                  lastMeasuredMicIconWidthPx = coords.size.width
                  lastMeasuredMicIconHeightPx = coords.size.height
                }
              } else {
                Modifier
              }
            )
            .testTag("toolbar_voice_icon"),
      )
    }
  }
}

@Composable
private fun ToolbarIconButton(
  onClick: () -> Unit,
  tag: String,
  activeBackground: Color? = null,
  disableClickSound: Boolean = false,
  paddingH: Dp = 6.5.dp,
  content: @Composable () -> Unit,
) {
  val clickModifier =
    if (disableClickSound) {
      Modifier
        .semantics {
          role = Role.Button
          onClick {
            onClick()
            true
          }
        }
        .pointerInput(onClick) {
          detectTapGestures(onTap = { onClick() })
        }
    } else {
      Modifier.clickable(onClick = onClick)
    }

  Box(
    modifier =
      Modifier.fillMaxHeight()
        .focusProperties { canFocus = false }
        .clip(ToolbarButtonCornerShape)
        .let { if (activeBackground != null) it.background(activeBackground) else it }
        .then(clickModifier)
        .padding(horizontal = paddingH)
        .testTag(tag),
    contentAlignment = Alignment.Center,
  ) {
    content()
  }
}
