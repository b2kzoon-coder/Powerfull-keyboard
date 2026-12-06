package com.example.keyboard

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.clipboard.ClipboardAutoDeleteDuration
import com.example.clipboard.ClipboardEntry
import com.example.clipboard.ClipboardPanel
import com.example.emoji.EmojiPanel
import com.example.emoji.EmojiTextUtil
import com.example.language.KeyboardLanguage
import com.example.language.LanguageInputMethodKind
import com.example.language.selector.LanguageSelectorPanel
import com.example.layout.EnterActionType
import com.example.layout.KeyAction
import com.example.layout.KeyRole
import com.example.layout.KeyboardHeightBounds
import com.example.layout.KeyboardMode
import com.example.layout.LayoutManager
import com.example.layout.ShiftState
import com.example.suggestion.SmartSuggestionCandidate
import com.example.suggestion.SmartSuggestionUiState
import com.example.theme.CustomBackgroundConfig
import com.example.theme.CustomKeyboardBackgroundManager
import com.example.theme.KeyPressEffectConfig
import com.example.theme.KeyPressEffectController
import com.example.theme.KeyPressEffectsEngine
import com.example.theme.KeyboardPalette
import com.example.theme.RgbKeyboardConfig
import com.example.theme.RgbLightingEngine
import com.example.theme.TouchReactiveRgbController
import com.example.toolbar.KeyboardToolbar
import kotlin.math.roundToInt
import com.example.translate.TranslateLanguageItem
import com.example.translate.TranslatorPanel
import com.example.translate.TranslatorUiState
import com.example.voice.VoiceLanguage
import com.example.voice.VoiceUiState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive

internal var debugRootRecompositionCount: Int = 0
internal var debugMeasuredSurfaceWidthPx: Int = 0
internal var debugMeasuredSurfaceHeightPx: Int = 0
internal var debugMeasuredRowsContainerWidthPx: Int = 0

@Composable
fun KeyboardSurface(
  mode: KeyboardMode,
  shiftState: ShiftState,
  enterActionType: EnterActionType,
  portraitHeightPercent: Int,
  landscapeHeightPercent: Int,
  showNumberRow: Boolean,
  showToolbar: Boolean,
  cutCopyPasteEnabled: Boolean,
  activeLanguageLabel: String,
  activeLanguageBadge: String,
  activeLanguageKind: LanguageInputMethodKind,
  palette: KeyboardPalette,
  clipboardEntries: List<ClipboardEntry>,
  onKeyAction: (KeyAction) -> Unit,
  onCommitDirectText: (String) -> Unit,
  onSwitchLanguage: () -> Unit,
  onMoveCursorLeft: () -> Unit,
  onMoveCursorRight: () -> Unit,
  onCycleTheme: () -> Unit,
  onTogglePinClip: (Long) -> Unit,
  onDeleteClip: (Long) -> Unit,
  onClearUnpinnedClips: () -> Unit,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
  isEmojiSearchFocused: Boolean = false,
  onEmojiSearchFocusChange: ((Boolean) -> Unit)? = null,
  emojiSearchQuery: String? = null,
  emojiSearchRawQuery: String = "",
  onEmojiSearchQueryChange: ((String) -> Unit)? = null,
  emojiSearchCursor: Int? = null,
  onEmojiSearchCursorChange: ((Int) -> Unit)? = null,
  activeLanguageId: String = "",
  availableLanguages: List<KeyboardLanguage> = emptyList(),
  onSelectLanguage: (String) -> Unit = {},
  isLanguageSelectorOpen: Boolean = false,
  onToggleLanguageSelector: () -> Unit = {},
  isVoiceTypingOpen: Boolean = false,
  voiceListeningState: State<Boolean>? = null,
  voiceRmsScaleState: State<Float>? = null,
  onToggleVoiceTyping: () -> Unit = {},
  voiceUiState: VoiceUiState = VoiceUiState(),
  onSelectVoiceLanguage: (VoiceLanguage) -> Unit = {},
  onStartVoiceListening: () -> Unit = {},
  onStopVoiceListening: () -> Unit = {},
  onCancelVoice: () -> Unit = {},
  onInsertVoice: () -> Unit = {},
  isTranslatorOpen: Boolean = false,
  onToggleTranslator: () -> Unit = {},
  translatorUiState: TranslatorUiState = TranslatorUiState(),
  onTranslatorInputTextChange: (String) -> Unit = {},
  onTranslatorClearInput: () -> Unit = {},
  onTranslatorPasteFromClipboard: () -> Unit = {},
  onTranslatorTranslate: () -> Unit = {},
  onTranslatorSwapLanguages: () -> Unit = {},
  onTranslatorOpenSourceSelector: () -> Unit = {},
  onTranslatorOpenTargetSelector: () -> Unit = {},
  onTranslatorSelectLanguage: (TranslateLanguageItem) -> Unit = {},
  onTranslatorCloseSelector: () -> Unit = {},
  onTranslatorSearchQueryChange: (String) -> Unit = {},
  onTranslatorCopyTranslation: (String) -> Unit = {},
  onTranslatorInsertTranslation: (String) -> Unit = {},
  rgbConfig: RgbKeyboardConfig = RgbKeyboardConfig(),
  keyPressEffectConfig: KeyPressEffectConfig = KeyPressEffectConfig(),
  customBackgroundConfig: CustomBackgroundConfig = CustomBackgroundConfig(),
  isKeyboardWindowVisible: Boolean = true,
  isSuggestionModeActive: Boolean = false,
  suggestions: List<SmartSuggestionCandidate> = emptyList(),
  onSelectSuggestion: (SmartSuggestionCandidate) -> Unit = {},
  onEditClip: (Long, String) -> Unit = { _, _ -> },
  onClearAllClips: () -> Unit = onClearUnpinnedClips,
  clipboardAutoDeleteDuration: ClipboardAutoDeleteDuration = ClipboardAutoDeleteDuration.DEFAULT,
  onSelectClipboardAutoDeleteDuration: (ClipboardAutoDeleteDuration) -> Unit = {},
  onClipboardEditActiveChanged: (Boolean) -> Unit = {},
  smartSuggestionUiState: State<SmartSuggestionUiState>? = null,
  smartSuggestionsEnabled: Boolean = true,
  isSensitiveField: Boolean = false,
  clipboardEntriesState: State<List<ClipboardEntry>>? = null,
  clipboardAutoDeleteDurationState: State<ClipboardAutoDeleteDuration>? = null,
  onKeyPressDown: ((KeyAction) -> Unit)? = null,
  onPurgeExpiredClips: () -> Unit = {},
) {
  if (com.example.BuildConfig.DEBUG) {
    SideEffect {
      debugRootRecompositionCount++
    }
  }

  var isClipboardOpen by remember { mutableStateOf(false) }
  var clipboardEditingEntryId by remember { mutableStateOf<Long?>(null) }
  var clipboardEditingFieldValue by remember {
    mutableStateOf(TextFieldValue(text = "", selection = TextRange.Zero))
  }
  var internalEmojiSearchFocused by remember { mutableStateOf(false) }
  var internalEmojiSearchQuery by remember { mutableStateOf("") }
  var internalEmojiSearchCursor by remember { mutableIntStateOf(0) }

  val currentOnEmojiSearchFocusChange by rememberUpdatedState(onEmojiSearchFocusChange)
  val currentOnEmojiSearchQueryChange by rememberUpdatedState(onEmojiSearchQueryChange)
  val currentOnEmojiSearchCursorChange by rememberUpdatedState(onEmojiSearchCursorChange)

  val activeEmojiSearchFocused =
    if (onEmojiSearchFocusChange != null) isEmojiSearchFocused else internalEmojiSearchFocused
  val activeEmojiSearchQuery =
    emojiSearchQuery ?: internalEmojiSearchQuery
  val activeEmojiSearchCursor =
    emojiSearchCursor ?: internalEmojiSearchCursor
  val currentActiveEmojiSearchQuery by rememberUpdatedState(activeEmojiSearchQuery)

  val handleEmojiSearchFocusChange: (Boolean) -> Unit = remember {
    { focused ->
      val external = currentOnEmojiSearchFocusChange
      if (external != null) {
        external(focused)
      } else {
        internalEmojiSearchFocused = focused
      }
    }
  }

  val handleEmojiSearchQueryChange: (String) -> Unit = remember {
    { query ->
      val external = currentOnEmojiSearchQueryChange
      if (external != null) {
        external(query)
      } else {
        internalEmojiSearchQuery = query
        internalEmojiSearchCursor = query.length
      }
    }
  }

  val handleEmojiSearchCursorChange: (Int) -> Unit = remember {
    { cursor ->
      val external = currentOnEmojiSearchCursorChange
      if (external != null) {
        external(cursor)
      } else {
        internalEmojiSearchCursor = cursor.coerceIn(0, currentActiveEmojiSearchQuery.length)
      }
    }
  }

  val currentOnKeyAction by rememberUpdatedState(onKeyAction)
  val currentOnKeyPressDown by rememberUpdatedState(onKeyPressDown)
  val currentOnCommitDirectText by rememberUpdatedState(onCommitDirectText)
  val currentClipboardEntries by rememberUpdatedState(clipboardEntries)
  val currentClipboardEntriesState by rememberUpdatedState(clipboardEntriesState)
  val currentIsClipboardOpen by rememberUpdatedState(isClipboardOpen)
  val currentIsLanguageSelectorOpen by rememberUpdatedState(isLanguageSelectorOpen)
  val currentIsTranslatorOpen by rememberUpdatedState(isTranslatorOpen)
  val currentIsVoiceTypingOpen by rememberUpdatedState(isVoiceTypingOpen)
  val currentVoiceListeningState by rememberUpdatedState(voiceListeningState)
  val currentOnToggleVoiceTyping by rememberUpdatedState(onToggleVoiceTyping)
  val currentOnToggleLanguageSelector by rememberUpdatedState(onToggleLanguageSelector)
  val currentOnToggleTranslator by rememberUpdatedState(onToggleTranslator)
  val currentOnEditClip by rememberUpdatedState(onEditClip)
  val currentOnClipboardEditActiveChanged by rememberUpdatedState(onClipboardEditActiveChanged)
  val currentOnPurgeExpiredClips by rememberUpdatedState(onPurgeExpiredClips)

  val handleToggleClipboard: () -> Unit = remember {
    {
      if (!currentIsClipboardOpen) {
        currentOnPurgeExpiredClips()
        handleEmojiSearchFocusChange(false)
        val voiceActive = currentVoiceListeningState?.value ?: currentIsVoiceTypingOpen
        if (voiceActive) currentOnToggleVoiceTyping()
        if (currentIsLanguageSelectorOpen) currentOnToggleLanguageSelector()
        if (currentIsTranslatorOpen) currentOnToggleTranslator()
      } else {
        clipboardEditingEntryId = null
        currentOnClipboardEditActiveChanged(false)
      }
      isClipboardOpen = !currentIsClipboardOpen
    }
  }

  val handleOpenLanguageSelector: () -> Unit = remember {
    {
      if (!currentIsLanguageSelectorOpen) {
        isClipboardOpen = false
        clipboardEditingEntryId = null
        currentOnClipboardEditActiveChanged(false)
        val voiceActive = currentVoiceListeningState?.value ?: currentIsVoiceTypingOpen
        if (voiceActive) currentOnToggleVoiceTyping()
        if (currentIsTranslatorOpen) currentOnToggleTranslator()
      }
      currentOnToggleLanguageSelector()
    }
  }

  val handleToggleVoiceTyping: () -> Unit = remember {
    {
      val voiceActive = currentVoiceListeningState?.value ?: currentIsVoiceTypingOpen
      if (!voiceActive) {
        isClipboardOpen = false
        clipboardEditingEntryId = null
        currentOnClipboardEditActiveChanged(false)
      }
      currentOnToggleVoiceTyping()
    }
  }

  val handleToggleTranslator: () -> Unit = remember {
    {
      if (!currentIsTranslatorOpen) {
        isClipboardOpen = false
        clipboardEditingEntryId = null
        currentOnClipboardEditActiveChanged(false)
        if (currentIsLanguageSelectorOpen) currentOnToggleLanguageSelector()
        val voiceActive = currentVoiceListeningState?.value ?: currentIsVoiceTypingOpen
        if (voiceActive) currentOnToggleVoiceTyping()
      }
      currentOnToggleTranslator()
    }
  }

  val handlePasteClip: (String) -> Unit = remember {
    { text ->
      // Immediately paste the selected clipboard text while keeping the Clipboard Panel open
      currentOnCommitDirectText(text)
    }
  }

  val handleCloseClipboard: () -> Unit = remember {
    {
      clipboardEditingEntryId = null
      isClipboardOpen = false
      currentOnClipboardEditActiveChanged(false)
    }
  }

  val handleStartEditClipboardEntry: (ClipboardEntry) -> Unit = remember {
    { entry ->
      // Explicitly clear any underlying search focus and enable IME window focus BEFORE requesting
      // focus on BasicTextField so the Edit TextField receives exclusive input and focus.
      handleEmojiSearchFocusChange(false)
      currentOnClipboardEditActiveChanged(true)
      clipboardEditingEntryId = entry.id
      clipboardEditingFieldValue =
        TextFieldValue(
          text = entry.text,
          selection = TextRange(entry.text.length),
        )
    }
  }

  val handleUpdateEditClipboardValue: (TextFieldValue) -> Unit = remember {
    { newValue -> clipboardEditingFieldValue = newValue }
  }

  val handleCancelEditClipboardEntry: () -> Unit = remember {
    {
      clipboardEditingEntryId = null
      clipboardEditingFieldValue = TextFieldValue("")
      currentOnClipboardEditActiveChanged(false)
    }
  }

  val handleSaveEditClipboardEntry: (Long, String) -> Unit = remember {
    { targetId, updatedText ->
      clipboardEditingEntryId = null
      clipboardEditingFieldValue = TextFieldValue("")
      currentOnClipboardEditActiveChanged(false)
      currentOnEditClip(targetId, updatedText)
    }
  }

  val handleEmojiBackspace: () -> Unit = remember {
    { currentOnKeyAction(KeyAction.Backspace) }
  }

  val handleEmojiSpace: () -> Unit = remember {
    { currentOnKeyAction(KeyAction.Space) }
  }

  val handleCloseEmoji: () -> Unit = remember {
    {
      handleEmojiSearchFocusChange(false)
      handleEmojiSearchQueryChange("")
      currentOnKeyAction(KeyAction.ModeAlphabet)
    }
  }

  LaunchedEffect(mode) {
    if (mode == KeyboardMode.EMOJI) {
      isClipboardOpen = false
    } else {
      internalEmojiSearchFocused = false
    }
  }

  val rgbController = remember { TouchReactiveRgbController() }
  val keyPressEffectController = remember { KeyPressEffectController() }
  SideEffect {
    keyPressEffectController.syncConfig(keyPressEffectConfig)
    RgbLightingEngine.lastActiveController = rgbController
    KeyPressEffectsEngine.lastActiveController = keyPressEffectController
  }
  androidx.compose.runtime.DisposableEffect(rgbController, keyPressEffectController) {
    RgbLightingEngine.lastActiveController = rgbController
    KeyPressEffectsEngine.lastActiveController = keyPressEffectController
    onDispose {
      rgbController.dispose()
      keyPressEffectController.dispose()
    }
  }
  val currentRgbConfig = rememberUpdatedState(rgbConfig)
  val currentKeyPressEffectConfig = rememberUpdatedState(keyPressEffectConfig)
  val isClipboardEditActive = isClipboardOpen && clipboardEditingEntryId != null
  LaunchedEffect(isClipboardEditActive) {
    currentOnClipboardEditActiveChanged(isClipboardEditActive)
  }
  val isAnyFullOverlayOpen =
    isLanguageSelectorOpen || isTranslatorOpen || (isClipboardOpen && !isClipboardEditActive)
  val isKeyboardGridVisible =
    isKeyboardWindowVisible &&
      !isAnyFullOverlayOpen &&
      (mode != KeyboardMode.EMOJI || activeEmojiSearchFocused)
  val canShowReactiveRgb = rgbConfig.enabled && rgbConfig.keyGlowEnabled && isKeyboardGridVisible
  val canShowKeyPressEffects = keyPressEffectConfig.enabled && isKeyboardGridVisible

  LaunchedEffect(canShowReactiveRgb, rgbController) {
    if (!canShowReactiveRgb) {
      rgbController.clearAll()
      com.example.theme.lastRgbActiveAnimationRunning = false
      return@LaunchedEffect
    }
    try {
      snapshotFlow {
        rgbController.hasActiveEffectsState.value to rgbController.hasFadingKeysState.value
      }.collectLatest { (hasActiveEffects, hasFadingKeys) ->
        com.example.theme.lastRgbActiveAnimationRunning = hasActiveEffects
        if (!hasActiveEffects || !hasFadingKeys) return@collectLatest
        var lastFrameNanos = 0L
        try {
          while (
            isActive &&
              rgbController.hasActiveEffectsState.value &&
              rgbController.hasFadingKeysState.value
          ) {
            androidx.compose.runtime.withFrameNanos { frameNanos ->
              val dtMs =
                if (lastFrameNanos == 0L) {
                  16.67f
                } else {
                  ((frameNanos - lastFrameNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000f
                }
              lastFrameNanos = frameNanos
              rgbController.stepMillis(dtMs, currentRgbConfig.value)
            }
          }
        } finally {
          com.example.theme.lastRgbActiveAnimationRunning = rgbController.hasActiveEffectsState.value
        }
      }
    } finally {
      com.example.theme.lastRgbActiveAnimationRunning = false
    }
  }

  LaunchedEffect(canShowKeyPressEffects, keyPressEffectController) {
    if (!canShowKeyPressEffects) {
      keyPressEffectController.clearAll()
      com.example.theme.lastKeyPressEffectAnimationRunning = false
      return@LaunchedEffect
    }
    try {
      snapshotFlow {
        keyPressEffectController.hasActiveEffectsState.value
      }.collectLatest { hasActiveEffects ->
        com.example.theme.lastKeyPressEffectAnimationRunning = hasActiveEffects
        if (!hasActiveEffects) return@collectLatest
        var lastFrameNanos = 0L
        try {
          while (
            isActive &&
              keyPressEffectController.hasActiveEffectsState.value
          ) {
            androidx.compose.runtime.withFrameNanos { frameNanos ->
              val dtMs =
                if (lastFrameNanos == 0L) {
                  16.67f
                } else {
                  ((frameNanos - lastFrameNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000f
                }
              lastFrameNanos = frameNanos
              keyPressEffectController.stepMillis(dtMs, currentKeyPressEffectConfig.value)
            }
          }
        } finally {
          com.example.theme.lastKeyPressEffectAnimationRunning =
            keyPressEffectController.hasActiveEffectsState.value
        }
      }
    } finally {
      com.example.theme.lastKeyPressEffectAnimationRunning = false
    }
  }

  val layoutSpec =
    remember(mode, showNumberRow, activeLanguageKind) {
      LayoutManager.getLayout(mode, showNumberRow, activeLanguageKind)
    }

  val configuration = LocalConfiguration.current
  val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
  val activePercent = if (isLandscape) landscapeHeightPercent else portraitHeightPercent
  val rowHeightDp = KeyboardHeightBounds.rowHeightDpForPercent(activePercent, isLandscape)
  val rowHeight = rowHeightDp.dp
  val toolbarHeight = KeyboardHeightBounds.toolbarHeightDpForPercent(activePercent, isLandscape).dp
  val heightScale = (rowHeightDp / (if (isLandscape) 38f else 50f)).coerceIn(0.60f, 1.80f)
  val totalRowsHeight = rowHeight * layoutSpec.rows.size + (8f * heightScale).dp

  val isEmojiSearchActive = mode == KeyboardMode.EMOJI && activeEmojiSearchFocused
  val isCompactKeyboardActive = isEmojiSearchActive || isClipboardEditActive

  val searchRowHeightDp =
    (rowHeightDp * 0.72f).coerceIn(
      if (isLandscape) 28f else 36f,
      if (isLandscape) 38f else 46f,
    )
  val activeRowHeightDp = if (isCompactKeyboardActive) searchRowHeightDp else rowHeightDp
  val activeRowHeight = activeRowHeightDp.dp
  val activeContainerVerticalPadding =
    if (isCompactKeyboardActive) 2.dp else (2.5f * heightScale).dp
  val searchKeyboardRowsHeight =
    activeRowHeight * layoutSpec.rows.size + (activeContainerVerticalPadding * 2) + 2.dp
  val compactEmojiSearchPanelHeight =
    (totalRowsHeight - searchKeyboardRowsHeight + 12.dp).coerceIn(
      if (isLandscape) 68.dp else 84.dp,
      if (isLandscape) 92.dp else 112.dp,
    )

  val activeEnterActionForLayout =
    if (isEmojiSearchActive) {
      EnterActionType.SEARCH
    } else {
      enterActionType
    }

  val density = LocalDensity.current

  var measuredBgWidthPx by remember { mutableIntStateOf(0) }
  var measuredBgHeightPx by remember { mutableIntStateOf(0) }

  BoxWithConstraints(
    modifier =
      modifier
        .fillMaxWidth()
        .focusProperties { canFocus = isClipboardEditActive }
        .background(palette.keyboardBackground)
        .windowInsetsPadding(
          WindowInsets.navigationBars
            .union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        )
        .then(
          if (com.example.BuildConfig.DEBUG || customBackgroundConfig.isImageActive) {
            Modifier.onGloballyPositioned { coords ->
              if (com.example.BuildConfig.DEBUG) {
                debugMeasuredSurfaceWidthPx = coords.size.width
                debugMeasuredSurfaceHeightPx = coords.size.height
              }
              if (customBackgroundConfig.isImageActive) {
                if (coords.size.width > 0 && coords.size.width != measuredBgWidthPx) {
                  measuredBgWidthPx = coords.size.width
                }
                if (coords.size.height > 0 && coords.size.height != measuredBgHeightPx) {
                  measuredBgHeightPx = coords.size.height
                }
              }
            }
          } else {
            Modifier
          }
        )
        .testTag("keyboard_surface"),
    contentAlignment = Alignment.BottomCenter,
  ) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val fallbackWidthPx =
      with(density) {
        if (constraints.maxWidth in 1..4096) constraints.maxWidth else 360.dp.roundToPx()
      }
    val fallbackHeightPx =
      with(density) {
        val approxTotalDp = totalRowsHeight + (if (showToolbar) toolbarHeight else 0.dp)
        if (constraints.maxHeight in 1..4096) constraints.maxHeight
        else approxTotalDp.roundToPx().coerceIn(180, 1280)
      }
    val targetBgWidthPx = if (measuredBgWidthPx in 1..4096) measuredBgWidthPx else fallbackWidthPx
    val targetBgHeightPx = if (measuredBgHeightPx in 1..4096) measuredBgHeightPx else fallbackHeightPx

    // Non-blocking memory cache peek + async off-Main-Thread decode/blur.
    // Only re-triggers when visual bitmap parameters change (opacity & darkOverlay apply at draw time).
    val bgRenderKey =
      if (customBackgroundConfig.isImageActive) {
        Triple(
          customBackgroundConfig.copy(opacityPercent = 100, darkOverlayPercent = 0),
          targetBgWidthPx,
          targetBgHeightPx,
        )
      } else {
        null
      }
    val customBgImageState =
      remember {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(
          if (customBackgroundConfig.isImageActive) {
            CustomKeyboardBackgroundManager.getCachedRenderableImageBitmap(
              config = customBackgroundConfig,
              targetWidthPx = targetBgWidthPx,
              targetHeightPx = targetBgHeightPx,
            )
          } else null
        )
      }
    if (bgRenderKey != null) {
      LaunchedEffect(bgRenderKey) {
        val (renderCfg, reqW, reqH) = bgRenderKey
        val cached =
          CustomKeyboardBackgroundManager.getCachedRenderableImageBitmap(
            config = renderCfg,
            targetWidthPx = reqW,
            targetHeightPx = reqH,
          )
        if (cached != null) {
          customBgImageState.value = cached
        } else {
          val loaded =
            CustomKeyboardBackgroundManager.getRenderableImageBitmapAsync(
              context = context,
              config = renderCfg,
              targetWidthPx = reqW,
              targetHeightPx = reqH,
            )
          customBgImageState.value = loaded
        }
      }
    } else if (customBgImageState.value != null) {
      customBgImageState.value = null
    }

    if (customBackgroundConfig.isImageActive) {
      val customBgImage = customBgImageState.value
      androidx.compose.foundation.Canvas(
        modifier =
          Modifier.matchParentSize()
            .focusProperties { canFocus = false }
            .testTag("keyboard_custom_background_canvas"),
      ) {
        if (customBgImage != null) {
          val alpha = (customBackgroundConfig.opacityPercent / 100f).coerceIn(0f, 1f)
          drawImage(
            image = customBgImage,
            dstSize =
              androidx.compose.ui.unit.IntSize(
                size.width.roundToInt(),
                size.height.roundToInt(),
              ),
            alpha = alpha,
          )
        }
        val darkOverlayAlpha = (customBackgroundConfig.darkOverlayPercent / 100f).coerceIn(0f, 1f)
        if (darkOverlayAlpha > 0f) {
          drawRect(color = androidx.compose.ui.graphics.Color.Black.copy(alpha = darkOverlayAlpha))
        }
      }
    }

    val availableParentWidthDp =
      ResponsiveLayoutEngine.resolveAvailableWidthDp(
        constraints = constraints,
        density = density,
        fallbackWidthDp = maxWidth.value,
      )
    val responsiveMetrics =
      remember(
        availableParentWidthDp,
        isLandscape,
        portraitHeightPercent,
        landscapeHeightPercent,
        isCompactKeyboardActive,
        mode,
        activeLanguageKind,
        activeEnterActionForLayout,
        layoutSpec,
      ) {
        ResponsiveLayoutEngine.computeKeyboardMetrics(
          availableParentWidthDp = availableParentWidthDp,
          isLandscape = isLandscape,
          portraitHeightPercent = portraitHeightPercent,
          landscapeHeightPercent = landscapeHeightPercent,
          isCompactSearchMode = isCompactKeyboardActive,
          mode = mode,
          languageKind = activeLanguageKind,
          enterActionType = activeEnterActionForLayout,
          rows = layoutSpec.rows,
        )
      }
    val maxKeyboardWidth = responsiveMetrics.maxKeyboardWidthDp.dp

    Column(
      modifier =
        Modifier.widthIn(max = maxKeyboardWidth)
          .fillMaxWidth()
          .focusProperties { canFocus = isClipboardEditActive },
    ) {
      val handleToolbarMoveCursorLeft: () -> Unit =
        remember(isClipboardEditActive, onMoveCursorLeft) {
          {
            if (isClipboardEditActive) {
              val currentVal = clipboardEditingFieldValue
              val base = currentVal.text
              val selStart = currentVal.selection.min.coerceIn(0, base.length)
              val selEnd = currentVal.selection.max.coerceIn(0, base.length)
              val nextCursor =
                if (selStart != selEnd) {
                  selStart
                } else if (selStart > 0) {
                  val step = EmojiTextUtil.calculateGraphemeLengthToDelete(base.substring(0, selStart))
                  (selStart - step).coerceAtLeast(0)
                } else {
                  0
                }
              clipboardEditingFieldValue =
                currentVal.copy(
                  selection = TextRange(nextCursor),
                  composition = null,
                )
            } else {
              onMoveCursorLeft()
            }
          }
        }

      val handleToolbarMoveCursorRight: () -> Unit =
        remember(isClipboardEditActive, onMoveCursorRight) {
          {
            if (isClipboardEditActive) {
              val currentVal = clipboardEditingFieldValue
              val base = currentVal.text
              val selStart = currentVal.selection.min.coerceIn(0, base.length)
              val selEnd = currentVal.selection.max.coerceIn(0, base.length)
              val nextCursor =
                if (selStart != selEnd) {
                  selEnd
                } else if (selEnd < base.length) {
                  val step = EmojiTextUtil.calculateFirstGraphemeLength(base.substring(selEnd))
                  (selEnd + step).coerceAtMost(base.length)
                } else {
                  base.length
                }
              clipboardEditingFieldValue =
                currentVal.copy(
                  selection = TextRange(nextCursor),
                  composition = null,
                )
            } else {
              onMoveCursorRight()
            }
          }
        }

      if (showToolbar) {
        KeyboardToolbar(
          palette = palette,
          isClipboardOpen = isClipboardOpen,
          clipboardCount = clipboardEntries.size,
          activeLanguageBadge = activeLanguageBadge,
          onToggleClipboard = handleToggleClipboard,
          onSwitchLanguage = onSwitchLanguage,
          onMoveCursorLeft = handleToolbarMoveCursorLeft,
          onMoveCursorRight = handleToolbarMoveCursorRight,
          onCycleTheme = onCycleTheme,
          onOpenSettings = onOpenSettings,
          height = toolbarHeight,
          isLanguageSelectorOpen = isLanguageSelectorOpen,
          onOpenLanguageSelector = handleOpenLanguageSelector,
          isVoiceTypingOpen =
            if (voiceListeningState != null) false
            else isVoiceTypingOpen && voiceUiState.state == com.example.voice.VoiceState.LISTENING,
          voiceListeningState = voiceListeningState,
          voiceRmsScaleState = voiceRmsScaleState,
          onToggleVoiceTyping = handleToggleVoiceTyping,
          isTranslatorOpen = isTranslatorOpen,
          onToggleTranslator = handleToggleTranslator,
          customBackgroundConfig = customBackgroundConfig,
          isSuggestionModeActive =
            isSuggestionModeActive &&
              mode == KeyboardMode.ALPHABET &&
              !isEmojiSearchActive &&
              !isClipboardEditActive,
          suggestions = suggestions,
          onSelectSuggestion = onSelectSuggestion,
          smartSuggestionUiState = smartSuggestionUiState,
          smartSuggestionsEnabled = smartSuggestionsEnabled,
          isSensitiveField = isSensitiveField,
          isAlphabetModeForSuggestions =
            mode == KeyboardMode.ALPHABET && !isEmojiSearchActive && !isClipboardEditActive,
          clipboardEntriesState = clipboardEntriesState,
        )
      }

      if (isLanguageSelectorOpen) {
        LanguageSelectorPanel(
          palette = palette,
          activeLanguageId = activeLanguageId,
          languages = availableLanguages,
          panelHeight = totalRowsHeight,
          onSelectLanguage = onSelectLanguage,
          onClose = onToggleLanguageSelector,
        )
      } else if (isTranslatorOpen) {
        TranslatorPanel(
          palette = palette,
          uiState = translatorUiState,
          panelHeight = totalRowsHeight,
          onInputTextChange = onTranslatorInputTextChange,
          onClearInput = onTranslatorClearInput,
          onPasteFromClipboard = onTranslatorPasteFromClipboard,
          onTranslate = onTranslatorTranslate,
          onSwapLanguages = onTranslatorSwapLanguages,
          onOpenSourceSelector = onTranslatorOpenSourceSelector,
          onOpenTargetSelector = onTranslatorOpenTargetSelector,
          onSelectLanguage = onTranslatorSelectLanguage,
          onCloseSelector = onTranslatorCloseSelector,
          onSearchQueryChange = onTranslatorSearchQueryChange,
          onCopyTranslation = onTranslatorCopyTranslation,
          onInsertTranslation = onTranslatorInsertTranslation,
          onCloseTranslator = onToggleTranslator,
        )
      } else {
        if (isClipboardOpen) {
          val resolvedClipboardEntries = clipboardEntriesState?.value ?: clipboardEntries
          val resolvedAutoDeleteDuration =
            clipboardAutoDeleteDurationState?.value ?: clipboardAutoDeleteDuration
          ClipboardPanel(
            entries = resolvedClipboardEntries,
            palette = palette,
            panelHeight =
              if (isClipboardEditActive) compactEmojiSearchPanelHeight else totalRowsHeight,
            onPasteClip = handlePasteClip,
            onTogglePin = onTogglePinClip,
            onDeleteClip = onDeleteClip,
            onClearUnpinned = onClearUnpinnedClips,
            onClose = handleCloseClipboard,
            onEditClip = onEditClip,
            onClearAll = onClearAllClips,
            autoDeleteDuration = resolvedAutoDeleteDuration,
            onSelectAutoDeleteDuration = onSelectClipboardAutoDeleteDuration,
            editingEntryId = clipboardEditingEntryId,
            editingTextFieldValue = clipboardEditingFieldValue,
            onStartEditEntry = handleStartEditClipboardEntry,
            onUpdateEditTextFieldValue = handleUpdateEditClipboardValue,
            onCancelEditEntry = handleCancelEditClipboardEntry,
            onSaveEditEntry = handleSaveEditClipboardEntry,
            onPurgeExpired = onPurgeExpiredClips,
          )
        } else if (mode == KeyboardMode.EMOJI) {
          EmojiPanel(
            palette = palette,
            panelHeight =
              if (activeEmojiSearchFocused) compactEmojiSearchPanelHeight else totalRowsHeight,
            activeLanguageLabel = activeLanguageLabel,
            onCommitEmoji = onCommitDirectText,
            onBackspace = handleEmojiBackspace,
            onSpace = handleEmojiSpace,
            onCloseEmoji = handleCloseEmoji,
            externalSearchQuery = activeEmojiSearchQuery,
            externalRawSearchQuery = emojiSearchRawQuery,
            onExternalSearchQueryChange = handleEmojiSearchQueryChange,
            isSearchFocused = activeEmojiSearchFocused,
            onSearchFocusChange = handleEmojiSearchFocusChange,
            searchCursorIndex = activeEmojiSearchCursor,
            onSearchCursorChange = handleEmojiSearchCursorChange,
          )
        }

        val showKeyboardRows =
          if (isClipboardOpen) {
            isClipboardEditActive
          } else {
            mode != KeyboardMode.EMOJI || activeEmojiSearchFocused
          }

        if (showKeyboardRows) {
          val activeEnterAction =
            if (isEmojiSearchActive) {
              EnterActionType.SEARCH
            } else {
              enterActionType
            }

          val currentIsEmojiSearchActive by rememberUpdatedState(isEmojiSearchActive)
          val currentIsClipboardEditActive by rememberUpdatedState(isClipboardEditActive)
          val currentShiftState by rememberUpdatedState(shiftState)

          val applyClipboardEditKeyAction: (KeyAction) -> Unit = remember {
            { action ->
              val currentVal = clipboardEditingFieldValue
              val base = currentVal.text
              val selStart = currentVal.selection.min.coerceIn(0, base.length)
              val selEnd = currentVal.selection.max.coerceIn(0, base.length)
              when (action) {
                is KeyAction.CommitChar -> {
                  val isShifted = currentShiftState != ShiftState.LOWERCASE
                  val rawChar = if (isShifted) action.uppercase else action.lowercase
                  val prefixBeforeCursor = base.substring(0, selStart)
                  val charToInsert =
                    if (rawChar == "্য" || rawChar == "\u09CD\u09AF") {
                      if (prefixBeforeCursor.endsWith('\u09CD')) "\u09AF" else "\u09CD\u09AF"
                    } else {
                      rawChar
                    }
                  val nextText = prefixBeforeCursor + charToInsert + base.substring(selEnd)
                  val nextCursor = selStart + charToInsert.length
                  clipboardEditingFieldValue =
                    TextFieldValue(text = nextText, selection = TextRange(nextCursor))
                }
                KeyAction.Space -> {
                  val nextText = base.substring(0, selStart) + " " + base.substring(selEnd)
                  val nextCursor = selStart + 1
                  clipboardEditingFieldValue =
                    TextFieldValue(text = nextText, selection = TextRange(nextCursor))
                }
                KeyAction.Enter -> {
                  val nextText = base.substring(0, selStart) + "\n" + base.substring(selEnd)
                  val nextCursor = selStart + 1
                  clipboardEditingFieldValue =
                    TextFieldValue(text = nextText, selection = TextRange(nextCursor))
                }
                KeyAction.Backspace -> {
                  if (selStart != selEnd) {
                    val nextText = base.substring(0, selStart) + base.substring(selEnd)
                    clipboardEditingFieldValue =
                      TextFieldValue(text = nextText, selection = TextRange(selStart))
                  } else if (selStart > 0) {
                    val prefix = base.substring(0, selStart)
                    val delLen = EmojiTextUtil.calculateGraphemeLengthToDelete(prefix)
                    val nextCursor = (selStart - delLen).coerceAtLeast(0)
                    val nextText = base.substring(0, nextCursor) + base.substring(selStart)
                    clipboardEditingFieldValue =
                      TextFieldValue(text = nextText, selection = TextRange(nextCursor))
                  }
                }
                KeyAction.Cut -> {
                  if (selStart != selEnd) {
                    val selectedText = base.substring(selStart, selEnd)
                    try {
                      val cm =
                        context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                          as? android.content.ClipboardManager
                      cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("Cut text", selectedText)
                      )
                    } catch (_: Throwable) {}
                    val nextText = base.substring(0, selStart) + base.substring(selEnd)
                    clipboardEditingFieldValue =
                      TextFieldValue(text = nextText, selection = TextRange(selStart))
                  }
                }
                KeyAction.Copy -> {
                  if (selStart != selEnd) {
                    val selectedText = base.substring(selStart, selEnd)
                    try {
                      val cm =
                        context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                          as? android.content.ClipboardManager
                      cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("Copied text", selectedText)
                      )
                    } catch (_: Throwable) {}
                  }
                }
                KeyAction.Paste -> {
                  val clipText =
                    try {
                      val cm =
                        context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                          as? android.content.ClipboardManager
                      val clip = cm?.primaryClip
                      if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0)?.coerceToText(context)?.toString()
                      } else null
                    } catch (_: Throwable) {
                      null
                    } ?: (currentClipboardEntriesState?.value ?: currentClipboardEntries).firstOrNull()?.text.orEmpty()
                  if (clipText.isNotEmpty()) {
                    val nextText = base.substring(0, selStart) + clipText + base.substring(selEnd)
                    val nextCursor = selStart + clipText.length
                    clipboardEditingFieldValue =
                      TextFieldValue(text = nextText, selection = TextRange(nextCursor))
                  }
                }
                else -> currentOnKeyAction(action)
              }
            }
          }

          val handleLongPressSecondary: (String) -> Unit = remember {
            { hint ->
              if (currentIsClipboardEditActive) {
                applyClipboardEditKeyAction(KeyAction.CommitChar(hint, hint))
              } else if (currentIsEmojiSearchActive) {
                currentOnKeyAction(KeyAction.CommitChar(hint, hint))
              } else {
                currentOnCommitDirectText(hint)
              }
            }
          }

          val stableOnKeyAction: (KeyAction) -> Unit = remember {
            { action ->
              if (currentIsClipboardEditActive) {
                applyClipboardEditKeyAction(action)
              } else {
                currentOnKeyAction(action)
              }
            }
          }

          val stableOnKeyPressDown: (KeyAction) -> Unit = remember {
            { action ->
              currentOnKeyPressDown?.invoke(action)
            }
          }

          Column(
            modifier =
              Modifier.fillMaxWidth()
                .padding(
                  horizontal = responsiveMetrics.containerHorizontalPaddingDp.dp,
                  vertical = activeContainerVerticalPadding,
                )
                .focusProperties { canFocus = false }
                .then(
                  if (com.example.BuildConfig.DEBUG) {
                    Modifier.onGloballyPositioned { coords ->
                      debugMeasuredRowsContainerWidthPx = coords.size.width
                    }
                  } else {
                    Modifier
                  }
                )
                .testTag("keyboard_rows_container"),
          ) {
            val totalRowCount = layoutSpec.rows.size
            layoutSpec.rows.forEachIndexed { rowIdx, rowKeys ->
              val rowLayout = responsiveMetrics.rows.getOrNull(rowIdx)
              val rowHorizontalPadding = (rowLayout?.sideIndentationDp ?: 0f).dp
              val rowKeyPadH = rowLayout?.keyHorizontalPaddingDp ?: responsiveMetrics.baseKeyHorizontalPaddingDp
              val rowKeyPadV = rowLayout?.keyVerticalPaddingDp ?: -1f
              val totalColCount = rowKeys.size

              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .height(activeRowHeight)
                    .focusProperties { canFocus = false }
                    .padding(horizontal = rowHorizontalPadding),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
              ) {
                rowKeys.forEachIndexed { keyIdx, keySpec ->
                  val effectiveWeight =
                    rowLayout?.effectiveWeights?.getOrNull(keyIdx) ?: keySpec.weight
                  val allocatedKeyWidthDp =
                    rowLayout?.allocatedKeyWidthsDp?.getOrNull(keyIdx) ?: 0f

                  androidx.compose.runtime.key(keySpec.id) {
                    val isShiftDependent =
                      keySpec.action is KeyAction.Shift ||
                        keySpec.primaryLabel != keySpec.shiftedLabel ||
                        keySpec.secondaryHint != null ||
                        keySpec.longPressEditAction != null
                    KeyButton(
                      spec = keySpec,
                      shiftState = if (isShiftDependent) shiftState else ShiftState.LOWERCASE,
                      enterActionType =
                        if (keySpec.action is KeyAction.Enter) activeEnterAction
                        else EnterActionType.ENTER,
                      spacebarLabel =
                        if (keySpec.role == KeyRole.SPACEBAR) activeLanguageLabel else "",
                      cutCopyPasteEnabled =
                        cutCopyPasteEnabled && keySpec.longPressEditAction != null,
                      palette = palette,
                      onKeyAction = stableOnKeyAction,
                      onLongPressSecondary =
                        if (keySpec.secondaryHint != null) handleLongPressSecondary else null,
                      rowHeightDp = activeRowHeightDp,
                      horizontalPaddingDp = rowKeyPadH,
                      allocatedKeyWidthDp = allocatedKeyWidthDp,
                      verticalPaddingDp = rowKeyPadV,
                      modifier = Modifier.weight(effectiveWeight).focusProperties { canFocus = false },
                      rgbConfig = rgbConfig,
                      rgbController = rgbController,
                      keyPressEffectConfig = keyPressEffectConfig,
                      keyPressEffectController = keyPressEffectController,
                      customBackgroundConfig = customBackgroundConfig,
                      rowIndex = rowIdx,
                      colIndex = keyIdx,
                      totalRows = totalRowCount,
                      totalCols = totalColCount,
                      onKeyPressDown = if (onKeyPressDown != null) stableOnKeyPressDown else null,
                    )
                  }
                }
              }
            }
            Spacer(modifier = Modifier.height(2.dp))
          }
        }
      }
    }
  }
}

