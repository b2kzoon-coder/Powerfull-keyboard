package com.example.ime

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import androidx.core.os.UserManagerCompat
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.MainActivity
import com.example.clipboard.ClipboardController
import com.example.emoji.EmojiTextUtil
import com.example.keyboard.KeyFeedbackType
import com.example.keyboard.KeyboardFeedbackManager
import com.example.keyboard.KeyboardSurface
import com.example.language.LanguageInputMethodKind
import com.example.language.LanguageManager
import com.example.language.hindi.HindiPhoneticEngine
import com.example.layout.EnterActionType
import com.example.layout.KeyAction
import com.example.layout.KeyboardMode
import com.example.layout.ShiftState
import android.util.Log
import com.example.learning.engine.LiveLearningSessionBridge
import com.example.learning.engine.OfflineLearningEngine
import com.example.settings.KeyboardPreferencesRepository
import com.example.suggestion.SmartSuggestionCandidate
import com.example.suggestion.SmartSuggestionEngine
import com.example.suggestion.SmartSuggestionUiState
import com.example.theme.KeyboardThemeRepository
import com.example.translate.LanguageSelectorMode
import com.example.translate.SmartTranslatorManager
import com.example.translate.TranslateLanguageItem
import com.example.translate.TranslatorUiState
import com.example.voice.AudioPreProcessor
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePermissionActivity
import com.example.voice.VoicePostProcessor
import com.example.voice.VoiceRecognitionManager
import com.example.voice.VoiceState
import com.example.voice.VoiceUiState
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class ImeSessionState(
  val mode: KeyboardMode = KeyboardMode.ALPHABET,
  val shiftState: ShiftState = ShiftState.LOWERCASE,
  val enterActionType: EnterActionType = EnterActionType.ENTER,
  val isEmojiSearchFocused: Boolean = false,
  val emojiSearchQuery: String = "",
  val emojiSearchRawQuery: String = "",
  val emojiSearchCursor: Int = 0,
)

class PersonalKeyboardService :
  InputMethodService(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

  private val lifecycleRegistry = LifecycleRegistry(this)
  private val store = ViewModelStore()
  private val savedStateRegistryController = SavedStateRegistryController.create(this)

  override val lifecycle: Lifecycle
    get() = lifecycleRegistry

  override val viewModelStore: ViewModelStore
    get() = store

  override val savedStateRegistry: SavedStateRegistry
    get() = savedStateRegistryController.savedStateRegistry

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private lateinit var preferencesRepository: KeyboardPreferencesRepository
  internal lateinit var clipboardController: ClipboardController
  private lateinit var feedbackManager: KeyboardFeedbackManager

  private var _voiceRecognitionManager: VoiceRecognitionManager? = null

  val isVoiceManagerInitialized: Boolean
    get() = _voiceRecognitionManager != null

  var voiceRecognitionManager: VoiceRecognitionManager
    get() =
      _voiceRecognitionManager
        ?: createVoiceRecognitionManager().also { _voiceRecognitionManager = it }
    set(value) {
      _voiceRecognitionManager = value
    }

  val audioPreProcessor: AudioPreProcessor
    get() = voiceRecognitionManager.audioPreProcessor

  val isOfflineFallbackActive: Boolean
    get() = _voiceRecognitionManager?.isPreferOfflineFallbackActive == true

  val offlineFallbackRetryCount: Int
    get() = _voiceRecognitionManager?.offlineFallbackRetryCount ?: 0

  private var _smartTranslatorManager: SmartTranslatorManager? = null
  val isTranslatorInitialized: Boolean
    get() = _smartTranslatorManager != null

  var smartTranslatorManager: SmartTranslatorManager
    get() =
      _smartTranslatorManager
        ?: SmartTranslatorManager(applicationContext ?: this).also { _smartTranslatorManager = it }
    set(value) {
      _smartTranslatorManager = value
    }

  val languageManager = LanguageManager()
  private var systemClipboard: ClipboardManager? = null

  private val _sessionState = MutableStateFlow(ImeSessionState())
  val sessionState: StateFlow<ImeSessionState> = _sessionState.asStateFlow()

  private val _isVoiceTypingOpen = MutableStateFlow(false)
  val isVoiceTypingOpen: StateFlow<Boolean> = _isVoiceTypingOpen.asStateFlow()
  private val _voiceListeningComposeState = androidx.compose.runtime.mutableStateOf(false)

  // Live audio waveform / pulse scale for microphone button (1.0f to 1.25f)
  private val mainHandler = Handler(Looper.getMainLooper())
  private val _voiceRmsScaleComposeState = androidx.compose.runtime.mutableFloatStateOf(1.0f)
  val voiceRmsScaleState: androidx.compose.runtime.State<Float> = _voiceRmsScaleComposeState
  private var rmsScaleAnimator: ValueAnimator? = null
  private val rmsDecelerateInterpolator = DecelerateInterpolator()
  private var lastVoiceRmsUpdateMs: Long = 0L
  private var lastVoiceRmsTargetScale: Float = 1.0f
  internal var rmsAnimatorAllocationCount: Int = 0
  internal var rmsThrottledDropCount: Int = 0

  private fun triggerVoiceHaptic() {
    if (::preferencesRepository.isInitialized && preferencesRepository.config.value.voiceWaveformAndHaptics) {
      triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    }
  }

  fun handleVoiceRmsChanged(normalizedRms: Float) {
    val waveformEnabled =
      if (::preferencesRepository.isInitialized) {
        preferencesRepository.config.value.voiceWaveformAndHaptics
      } else {
        true
      }
    if (!_isVoiceTypingOpen.value || !waveformEnabled) {
      if (_voiceRmsScaleComposeState.floatValue != 1.0f) {
        resetVoiceRmsScale()
      }
      return
    }
    // Smoothly scale between 1.0f (silence) and 1.25f (active loud speech)
    val targetScale = 1.0f + (normalizedRms * 0.25f).coerceIn(0f, 0.25f)
    val now = SystemClock.uptimeMillis()
    val isFirstUpdate = lastVoiceRmsUpdateMs == 0L
    val isLargeJump = kotlin.math.abs(targetScale - lastVoiceRmsTargetScale) >= 0.08f
    val isResetToIdle = targetScale <= 1.005f && lastVoiceRmsTargetScale > 1.01f
    if (!isFirstUpdate && !isLargeJump && !isResetToIdle && (now - lastVoiceRmsUpdateMs) < MIN_RMS_UPDATE_INTERVAL_MS) {
      rmsThrottledDropCount++
      return
    }
    lastVoiceRmsUpdateMs = now
    lastVoiceRmsTargetScale = targetScale
    animateVoiceRmsScale(targetScale, durationMs = 50L)
  }

  fun resetVoiceRmsScale() {
    lastVoiceRmsUpdateMs = 0L
    lastVoiceRmsTargetScale = 1.0f
    animateVoiceRmsScale(1.0f, durationMs = 80L)
  }

  fun stopVoiceRmsAnimationImmediately() {
    lastVoiceRmsUpdateMs = 0L
    lastVoiceRmsTargetScale = 1.0f
    if (Looper.myLooper() == Looper.getMainLooper()) {
      rmsScaleAnimator?.cancel()
      _voiceRmsScaleComposeState.floatValue = 1.0f
    } else {
      mainHandler.post {
        rmsScaleAnimator?.cancel()
        _voiceRmsScaleComposeState.floatValue = 1.0f
      }
    }
  }

  fun animateVoiceRmsScale(targetScale: Float, durationMs: Long = 50L) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      mainHandler.post { animateVoiceRmsScale(targetScale, durationMs) }
      return
    }
    val waveformEnabled =
      if (::preferencesRepository.isInitialized) {
        preferencesRepository.config.value.voiceWaveformAndHaptics
      } else {
        true
      }
    if (!waveformEnabled && targetScale != 1.0f) {
      rmsScaleAnimator?.cancel()
      _voiceRmsScaleComposeState.floatValue = 1.0f
      return
    }
    val current = _voiceRmsScaleComposeState.floatValue
    if (kotlin.math.abs(current - targetScale) < 0.005f) {
      rmsScaleAnimator?.cancel()
      _voiceRmsScaleComposeState.floatValue = targetScale
      return
    }
    val anim = rmsScaleAnimator ?: ValueAnimator.ofFloat(current, targetScale).apply {
      interpolator = rmsDecelerateInterpolator
      addUpdateListener { animator ->
        _voiceRmsScaleComposeState.floatValue = (animator.animatedValue as? Float) ?: 1.0f
      }
      rmsScaleAnimator = this
      rmsAnimatorAllocationCount++
    }
    if (anim.isRunning) {
      anim.cancel()
    }
    anim.setFloatValues(current, targetScale)
    anim.duration = durationMs
    anim.start()
  }

  private fun setVoiceTypingOpen(open: Boolean) {
    if (open && voiceFinalCommittedInUtterance) {
      resetVoiceUtteranceState()
    }
    lastVoiceRmsUpdateMs = 0L
    lastVoiceRmsTargetScale = 1.0f
    if (!open) {
      resetVoiceRmsScale()
    }
    if (_isVoiceTypingOpen.value != open) {
      _isVoiceTypingOpen.value = open
    }
    if (_voiceListeningComposeState.value != open) {
      _voiceListeningComposeState.value = open
    }
  }

  private val _isLanguageSelectorOpen = MutableStateFlow(false)
  val isLanguageSelectorOpen: StateFlow<Boolean> = _isLanguageSelectorOpen.asStateFlow()

  private val _isTranslatorOpen = MutableStateFlow(false)
  val isTranslatorOpen: StateFlow<Boolean> = _isTranslatorOpen.asStateFlow()
  private var translationJob: kotlinx.coroutines.Job? = null

  private val _smartSuggestionState = MutableStateFlow(SmartSuggestionUiState())
  val smartSuggestionState: StateFlow<SmartSuggestionUiState> = _smartSuggestionState.asStateFlow()
  @Volatile private var lastCommittedWordForPrediction: String = ""
  private val suggestionGenerationId = AtomicLong(0L)
  private var suggestionJob: Job? = null
  internal var suggestionDispatcher: CoroutineDispatcher = Dispatchers.Default
  private val directComposingTokenBuffer = StringBuilder()
  @Volatile private var _suggestionDictionaryManager: com.example.voice.v3.DictionaryManager? = null

  private fun getSuggestionDictionaryManager(): com.example.voice.v3.DictionaryManager? {
    _voiceRecognitionManager?.dictionaryManager?.let { return it }
    _suggestionDictionaryManager?.let { return it }
    val ctx = applicationContext ?: this
    return runCatching {
      com.example.voice.v3.DictionaryManager.getInstance(ctx).also {
        _suggestionDictionaryManager = it
      }
    }.getOrNull()
  }

  private fun warmUpSuggestionEngineAsync(languageId: String) {
    serviceScope.launch(Dispatchers.Default) {
      SmartSuggestionEngine.warmUp(languageId)
      if (_suggestionDictionaryManager == null && _voiceRecognitionManager?.dictionaryManager == null) {
        getSuggestionDictionaryManager()
      }
    }
  }

  // Touch-down feedback deduplication (prevents double haptic/sound when touch-down already fired)
  private var lastTouchDownFeedbackAction: KeyAction? = null
  private var lastTouchDownFeedbackTimeMs: Long = 0L

  // Main-thread rolling text snapshot & selection state to eliminate redundant Binder IPCs
  private var cachedBeforeCursorText: String? = null
  private var cachedBeforeCursorIcIdentity: Int = 0
  private var pendingForwardCommitChars: Int = 0
  private var hasKnownSelectionState: Boolean = false
  private var hasActiveTextSelection: Boolean = false

  private fun invalidateBeforeCursorCache(clearSelectionKnowledge: Boolean = false) {
    cachedBeforeCursorText = null
    cachedBeforeCursorIcIdentity = 0
    pendingForwardCommitChars = 0
    if (clearSelectionKnowledge) {
      hasKnownSelectionState = false
      hasActiveTextSelection = false
    }
  }

  private fun readBeforeCursorSnapshot(ic: InputConnection): String? {
    val icId = System.identityHashCode(ic)
    val cached = cachedBeforeCursorText
    if (cached != null && cachedBeforeCursorIcIdentity == icId) {
      return cached
    }
    val fetched = ic.getTextBeforeCursor(64, 0)?.toString()
    if (fetched != null) {
      cachedBeforeCursorText = fetched
      cachedBeforeCursorIcIdentity = icId
    } else {
      cachedBeforeCursorText = null
      cachedBeforeCursorIcIdentity = 0
    }
    return fetched
  }

  private fun updateBeforeCursorSnapshot(ic: InputConnection, latestBeforeCursor: String?) {
    if (latestBeforeCursor == null) {
      cachedBeforeCursorText = null
      cachedBeforeCursorIcIdentity = 0
      return
    }
    cachedBeforeCursorText =
      if (latestBeforeCursor.length > 64) {
        latestBeforeCursor.substring(latestBeforeCursor.length - 64)
      } else {
        latestBeforeCursor
      }
    cachedBeforeCursorIcIdentity = System.identityHashCode(ic)
  }

  private var lastShiftTapTimeMs: Long = 0L
  private var lastSpaceTapTimeMs: Long = 0L
  private var lastVoiceToggleTapTimeMs: Long = 0L

  private var isWindowVisible: Boolean = false
  private val _isWindowVisibleFlow = MutableStateFlow(true)
  val isKeyboardWindowVisible: StateFlow<Boolean> = _isWindowVisibleFlow.asStateFlow()
  private var activeEditorPackageName: String? = null
  private var activeEditorFieldId: Int = 0
  private var activeInputEditorInfo: EditorInfo? = null
  private val _isCurrentFieldSensitiveState = androidx.compose.runtime.mutableStateOf(false)
  var isCurrentFieldSensitive: Boolean
    get() = _isCurrentFieldSensitiveState.value
    private set(value) {
      if (_isCurrentFieldSensitiveState.value != value) {
        _isCurrentFieldSensitiveState.value = value
      }
    }
  private var consumedBackInEmojiSearch: Boolean = false

  // Active phonetic composing buffer for Hindi Hinglish mode
  private val hinglishComposingBuffer = StringBuilder()

  // Active prefix for Emoji Search Bar typing across English and Probhat
  private var emojiSearchCommittedPrefix: String = ""

  // Voice typing utterance state to coordinate setComposingText and commitText without duplication
  private var voiceLeadingSpaceResolved: Boolean = false
  private var voiceNeedsLeadingSpace: Boolean = false
  private var voiceHasComposingText: Boolean = false
  private var voiceFinalCommittedInUtterance: Boolean = false
  private var lastVoicePartialText: String = ""

  // Active voice session metadata to prevent cross-app text injection and late callbacks
  private var activeVoiceSessionId: Long = 0L
  private var activeVoiceTargetPackage: String? = null
  private var activeVoiceTargetFieldId: Int = 0

  internal var testInputConnectionOverride: android.view.inputmethod.InputConnection? = null

  private lateinit var liveLearningBridge: LiveLearningSessionBridge
  internal var learningDispatcher: CoroutineDispatcher = Dispatchers.IO
  internal var offlineLearningEngineOverride: OfflineLearningEngine? = null
    set(value) {
      field = value
      if (::liveLearningBridge.isInitialized) {
        liveLearningBridge.engineOverride = value
      }
    }

  internal fun isPersonalLearningStorageInitialized(): Boolean =
    ::liveLearningBridge.isInitialized && liveLearningBridge.isEngineOrStorageInitialized()

  internal suspend fun awaitPendingLearningForTests() {
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.awaitPendingLearningForTests()
    }
    suggestionJob?.join()
  }

  override fun getCurrentInputConnection(): android.view.inputmethod.InputConnection? {
    return testInputConnectionOverride ?: super.getCurrentInputConnection()
  }

  override fun onCreate() {
    super.onCreate()
    ImeDiagnosticsLogger.log("IME_LIFECYCLE", "onCreate", "service=${hashCode()}")
    savedStateRegistryController.performRestore(null)
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

    preferencesRepository = KeyboardPreferencesRepository.getInstance(applicationContext)
    liveLearningBridge =
      LiveLearningSessionBridge(applicationContext).also {
        it.engineOverride = offlineLearningEngineOverride
      }
    clipboardController = ClipboardController(applicationContext)
    feedbackManager = KeyboardFeedbackManager(applicationContext, preferencesRepository)

    val initialConfig = preferencesRepository.config.value
    languageManager.setActiveLanguage(initialConfig.activeLanguageId)
    warmUpSuggestionEngineAsync(initialConfig.activeLanguageId)

    serviceScope.launch {
      languageManager.activeLanguage.collect { activeLang ->
        if (preferencesRepository.config.value.activeLanguageId != activeLang.id) {
          preferencesRepository.setActiveLanguageId(activeLang.id)
        }
        val targetVoiceLang = VoiceLanguage.forLanguageId(activeLang.id)
        _voiceRecognitionManager?.let { mgr ->
          if (mgr.uiState.value.selectedLanguage != targetVoiceLang) {
            cancelActiveVoiceSessionIfNeeded()
            mgr.setLanguage(targetVoiceLang)
          }
        }
        if (::liveLearningBridge.isInitialized) {
          liveLearningBridge.resetSessionBuffers()
        }
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        warmUpSuggestionEngineAsync(activeLang.id)
      }
    }
    serviceScope.launch {
      preferencesRepository.config.collect { cfg ->
        _voiceRecognitionManager?.updatePreferences(
          mode = cfg.voiceRecognitionMode,
          noiseCancellation = cfg.voiceNoiseCancellation,
          voiceEnhancement = cfg.voiceEnhancement,
          autoPunctuation = cfg.voiceAutoPunctuation,
          waveformAndHaptics = cfg.voiceWaveformAndHaptics,
          voiceInputEnabled = cfg.voiceInputEnabled,
        )
        if (!cfg.voiceInputEnabled) {
          cancelActiveVoiceSessionIfNeeded()
        }
        if (!cfg.voiceWaveformAndHaptics && _voiceRmsScaleComposeState.floatValue != 1.0f) {
          resetVoiceRmsScale()
        }
        if (languageManager.activeLanguage.value.id != cfg.activeLanguageId) {
          languageManager.setActiveLanguage(cfg.activeLanguageId)
        }
        if (!cfg.smartSuggestionsEnabled) {
          clearSmartSuggestions()
        }
        com.example.theme.KeyPressEffectsEngine.lastActiveController?.syncConfig(
          cfg.keyPressEffectConfig
        )
      }
    }
    systemClipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    if (!UserManagerCompat.isUserUnlocked(this)) {
      registerUserUnlockReceiverIfNeeded()
    } else {
      hasCompletedInitialUnlockReload = true
      schedulePeriodicUpdateChecksOffMainThread()
    }
  }

  private var userUnlockReceiver: BroadcastReceiver? = null
  @Volatile private var hasScheduledPeriodicUpdateChecks: Boolean = false
  @Volatile private var hasCompletedInitialUnlockReload: Boolean = false
  internal var updateScheduleInvocationCount: Int = 0

  private fun schedulePeriodicUpdateChecksOffMainThread() {
    if (hasScheduledPeriodicUpdateChecks) return
    hasScheduledPeriodicUpdateChecks = true
    updateScheduleInvocationCount++
    val appCtx = applicationContext ?: this
    serviceScope.launch(Dispatchers.IO) {
      runCatching {
        com.example.update.AppUpdateCheckWorker.schedulePeriodicUpdateChecks(appCtx)
      }
    }
  }

  private fun registerUserUnlockReceiverIfNeeded() {
    if (UserManagerCompat.isUserUnlocked(this)) return
    if (userUnlockReceiver != null) return
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        if (Intent.ACTION_USER_UNLOCKED == intent?.action) {
          unregisterUserUnlockReceiver()
          unlockAndReloadState()
        }
      }
    }
    userUnlockReceiver = receiver
    val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
    try {
      registerReceiver(receiver, filter)
    } catch (e: Throwable) {
      Log.w("PersonalKeyboardService", "Failed to register ACTION_USER_UNLOCKED receiver", e)
    }
  }

  private fun unregisterUserUnlockReceiver() {
    userUnlockReceiver?.let {
      try {
        unregisterReceiver(it)
      } catch (_: Throwable) {}
      userUnlockReceiver = null
    }
  }

  fun unlockAndReloadState() {
    if (!UserManagerCompat.isUserUnlocked(this)) return
    if (::preferencesRepository.isInitialized) {
      val prefsReloaded = preferencesRepository.reloadIfUnlocked()
      if (prefsReloaded) {
        val savedLangId = preferencesRepository.config.value.activeLanguageId
        if (languageManager.activeLanguage.value.id != savedLangId) {
          languageManager.setActiveLanguage(savedLangId)
        }
      }
    }
    if (::clipboardController.isInitialized) {
      clipboardController.reloadIfUnlocked()
    }
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.reloadConsentIfUnlocked()
    }
    hasCompletedInitialUnlockReload = true
    schedulePeriodicUpdateChecksOffMainThread()
  }

  private fun createVoiceRecognitionManager(): VoiceRecognitionManager {
    val cfg =
      if (::preferencesRepository.isInitialized) preferencesRepository.config.value else null
    val mgr =
      VoiceRecognitionManager(
        context = this,
        onSpeechRecognized = ::commitVoiceText,
        onSpeechPartial = ::handleVoicePartial,
        onErrorOccurred = ::handleVoiceError,
        onPermissionRequired = ::handleVoicePermissionRequired,
        onListeningStateChanged = { listening ->
          setVoiceTypingOpen(listening)
          if (!listening) {
            resetVoiceRmsScale()
          }
        },
        onRmsChanged = ::handleVoiceRmsChanged,
      )
    if (cfg != null) {
      mgr.updatePreferences(
        mode = cfg.voiceRecognitionMode,
        noiseCancellation = cfg.voiceNoiseCancellation,
        voiceEnhancement = cfg.voiceEnhancement,
        autoPunctuation = cfg.voiceAutoPunctuation,
        waveformAndHaptics = cfg.voiceWaveformAndHaptics,
        voiceInputEnabled = cfg.voiceInputEnabled,
      )
    }
    mgr.dictionaryManager = com.example.voice.v3.DictionaryManager.getInstance(applicationContext ?: this)
    mgr.isRomanHinglishOutputEnabled = true
    mgr.setLanguage(VoiceLanguage.forLanguageId(languageManager.activeLanguage.value.id))
    return mgr
  }

  override fun onCreateInputView(): View {
    ImeDiagnosticsLogger.log(
      category = "IME_LIFECYCLE",
      event = "onCreateInputView",
      details = "mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
      lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }
    window?.window?.decorView?.let { decorView ->
      decorView.setViewTreeLifecycleOwner(this)
      decorView.setViewTreeViewModelStoreOwner(this)
      decorView.setViewTreeSavedStateRegistryOwner(this)
    }

    activeComposeInputView?.disposeComposition()
    val composeView =
      ComposeView(this).apply {
        activeComposeInputView = this
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setViewTreeLifecycleOwner(this@PersonalKeyboardService)
        setViewTreeViewModelStoreOwner(this@PersonalKeyboardService)
        setViewTreeSavedStateRegistryOwner(this@PersonalKeyboardService)
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)

        setContent {
          val userConfig by
            preferencesRepository.config.collectAsState(
              context = kotlinx.coroutines.Dispatchers.Main.immediate
            )
          val session by sessionState.collectAsState()
          val activeLanguage by languageManager.activeLanguage.collectAsState()
          val availableLanguages by languageManager.availableLanguages.collectAsState()
          // Keep high-frequency StateFlows as State holders (do NOT read .value here) so
          // suggestion and clipboard updates never recompose the root KeyboardSurface.
          val clipboardEntriesHolder = clipboardController.entries.collectAsState()
          val clipboardAutoDeleteDurationHolder = clipboardController.autoDeleteDuration.collectAsState()
          val smartSuggestionHolder = smartSuggestionState.collectAsState()
          val isLanguageSelectorOpen by isLanguageSelectorOpen.collectAsState()
          val isTranslatorOpen by isTranslatorOpen.collectAsState()
          val isKeyboardWindowVisible by isKeyboardWindowVisible.collectAsState()
          val isFieldSensitive by _isCurrentFieldSensitiveState
          val translatorUiState =
            if (isTranslatorOpen) {
              smartTranslatorManager.uiState.collectAsState().value
            } else {
              DefaultTranslatorUiState
            }

          val palette =
            remember(userConfig.themePreset) {
              KeyboardThemeRepository.paletteFor(userConfig.themePreset)
            }

          val onKeyActionCallback: (KeyAction) -> Unit = remember { ::handleKeyAction }
          val onKeyPressDownCallback: (KeyAction) -> Unit = remember { ::handleKeyPressDown }
          val onCommitDirectTextCallback: (String) -> Unit = remember { ::commitDirectText }
          val onSelectSuggestionCallback: (SmartSuggestionCandidate) -> Unit = remember {
            ::selectSmartSuggestion
          }
          val onClipboardEditActiveChangedCallback: (Boolean) -> Unit = remember {
            ::updateImeWindowFocusForClipboardEditor
          }
          val onSwitchLanguageCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              commitAllPhoneticBuffers()
              invalidateBeforeCursorCache()
              languageManager.switchToNextLanguage()
            }
          }
          val onMoveCursorLeftCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              val current = _sessionState.value
              if (current.mode == KeyboardMode.EMOJI && current.isEmojiSearchFocused) {
                moveEmojiSearchCursorLeft()
              } else {
                commitAllPhoneticBuffers()
                invalidateBeforeCursorCache()
                clearSmartSuggestions()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
              }
            }
          }
          val onMoveCursorRightCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              val current = _sessionState.value
              if (current.mode == KeyboardMode.EMOJI && current.isEmojiSearchFocused) {
                moveEmojiSearchCursorRight()
              } else {
                commitAllPhoneticBuffers()
                invalidateBeforeCursorCache()
                clearSmartSuggestions()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
              }
            }
          }
          val onCycleThemeCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              preferencesRepository.cycleThemePreset()
            }
          }
          val onTogglePinClipCallback: (Long) -> Unit = remember { clipboardController::togglePin }
          val onDeleteClipCallback: (Long) -> Unit = remember { clipboardController::removeEntry }
          val onClearUnpinnedClipsCallback: () -> Unit = remember {
            clipboardController::clearUnpinned
          }
          val onEditClipCallback: (Long, String) -> Unit = remember {
            { id, newText -> clipboardController.editEntry(id, newText) }
          }
          val onClearAllClipsCallback: () -> Unit = remember { clipboardController::clearAll }
          val onPurgeExpiredClipsCallback: () -> Unit = remember {
            { clipboardController.purgeExpiredEntries() }
          }
          val onSelectClipboardAutoDeleteDurationCallback:
            (com.example.clipboard.ClipboardAutoDeleteDuration) -> Unit =
            remember { clipboardController::setAutoDeleteDuration }
          val onOpenSettingsCallback: () -> Unit = remember { ::launchSettingsActivity }
          val onEmojiSearchFocusChangeCallback: (Boolean) -> Unit = remember {
            ::setEmojiSearchFocused
          }
          val onEmojiSearchQueryChangeCallback: (String) -> Unit = remember {
            ::setEmojiSearchQuery
          }
          val onEmojiSearchCursorChangeCallback: (Int) -> Unit = remember {
            ::setEmojiSearchCursor
          }
          val onSelectLanguageCallback: (String) -> Unit = remember {
            { id ->
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              commitAllPhoneticBuffers()
              languageManager.setActiveLanguage(id)
            }
          }
          val onToggleLanguageSelectorCallback: () -> Unit = remember { ::toggleLanguageSelector }
          val onToggleVoiceTypingCallback: () -> Unit = remember { ::toggleVoiceTyping }
          val onSelectVoiceLanguageCallback: (VoiceLanguage) -> Unit = remember {
            { selectedLang ->
              val targetTypingLangId = when {
                selectedLang.isBanglishOutput -> LanguageManager.ID_BANGLISH
                selectedLang.tag == "bn-BD" -> LanguageManager.ID_BANGLA_PROBHAT
                selectedLang.tag == "hi-IN" -> LanguageManager.ID_HINDI_HINGLISH
                else -> LanguageManager.ID_ENGLISH
              }
              languageManager.setActiveLanguage(targetTypingLangId)
            }
          }
          val onStartVoiceListeningCallback: () -> Unit = remember {
            {
              if (preferencesRepository.config.value.voiceInputEnabled) {
                triggerVoiceHaptic()
                voiceRecognitionManager.startListening()
              }
            }
          }
          val onStopVoiceListeningCallback: () -> Unit = remember {
            {
              triggerVoiceHaptic()
              voiceRecognitionManager.stopListening()
            }
          }
          val onCancelVoiceCallback: () -> Unit = remember {
            {
              triggerVoiceHaptic()
              voiceRecognitionManager.cancel()
              setVoiceTypingOpen(false)
            }
          }
          val onInsertVoiceCallback: () -> Unit = remember {
            {
              triggerVoiceHaptic()
              voiceRecognitionManager.commitAndFinish()
              setVoiceTypingOpen(false)
            }
          }
          val onToggleTranslatorCallback: () -> Unit = remember { ::toggleTranslator }
          val onTranslatorInputTextChangeCallback: (String) -> Unit = remember {
            { smartTranslatorManager.setInputText(it) }
          }
          val onTranslatorClearInputCallback: () -> Unit = remember {
            { smartTranslatorManager.clearInputText() }
          }
          val onTranslatorPasteFromClipboardCallback: () -> Unit = remember {
            ::pasteIntoTranslator
          }
          val onTranslatorTranslateCallback: () -> Unit = remember { ::executeTranslation }
          val onTranslatorSwapLanguagesCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              smartTranslatorManager.swapLanguages()
            }
          }
          val onTranslatorOpenSourceSelectorCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              smartTranslatorManager.openSelector(LanguageSelectorMode.SOURCE)
            }
          }
          val onTranslatorOpenTargetSelectorCallback: () -> Unit = remember {
            {
              triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
              smartTranslatorManager.openSelector(LanguageSelectorMode.TARGET)
            }
          }
          val onTranslatorSelectLanguageCallback: (TranslateLanguageItem) -> Unit = remember {
            ::selectTranslatorLanguage
          }
          val onTranslatorCloseSelectorCallback: () -> Unit = remember {
            { smartTranslatorManager.closeSelector() }
          }
          val onTranslatorSearchQueryChangeCallback: (String) -> Unit = remember {
            { smartTranslatorManager.setLanguageSearchQuery(it) }
          }
          val onTranslatorCopyTranslationCallback: (String) -> Unit = remember {
            ::copyTranslationToClipboard
          }
          val onTranslatorInsertTranslationCallback: (String) -> Unit = remember {
            ::insertTranslation
          }

          KeyboardSurface(
            mode = session.mode,
            shiftState = session.shiftState,
            enterActionType = session.enterActionType,
            portraitHeightPercent = userConfig.portraitHeightPercent,
            landscapeHeightPercent = userConfig.landscapeHeightPercent,
            showNumberRow = userConfig.showNumberRow,
            showToolbar = userConfig.showToolbar,
            cutCopyPasteEnabled = userConfig.cutCopyPasteEnabled,
            activeLanguageLabel = activeLanguage.spacebarLabel,
            activeLanguageBadge = activeLanguage.badgeLabel,
            activeLanguageKind = activeLanguage.kind,
            palette = palette,
            clipboardEntries = emptyList(),
            onKeyAction = onKeyActionCallback,
            onCommitDirectText = onCommitDirectTextCallback,
            onSwitchLanguage = onSwitchLanguageCallback,
            onMoveCursorLeft = onMoveCursorLeftCallback,
            onMoveCursorRight = onMoveCursorRightCallback,
            onCycleTheme = onCycleThemeCallback,
            onTogglePinClip = onTogglePinClipCallback,
            onDeleteClip = onDeleteClipCallback,
            onClearUnpinnedClips = onClearUnpinnedClipsCallback,
            onOpenSettings = onOpenSettingsCallback,
            isEmojiSearchFocused = session.isEmojiSearchFocused,
            onEmojiSearchFocusChange = onEmojiSearchFocusChangeCallback,
            emojiSearchQuery = session.emojiSearchQuery,
            emojiSearchRawQuery = session.emojiSearchRawQuery,
            onEmojiSearchQueryChange = onEmojiSearchQueryChangeCallback,
            emojiSearchCursor = session.emojiSearchCursor,
            onEmojiSearchCursorChange = onEmojiSearchCursorChangeCallback,
            activeLanguageId = activeLanguage.id,
            availableLanguages = availableLanguages,
            onSelectLanguage = onSelectLanguageCallback,
            isLanguageSelectorOpen = isLanguageSelectorOpen,
            onToggleLanguageSelector = onToggleLanguageSelectorCallback,
            voiceListeningState = _voiceListeningComposeState,
            voiceRmsScaleState = _voiceRmsScaleComposeState,
            onToggleVoiceTyping = onToggleVoiceTypingCallback,
            onSelectVoiceLanguage = onSelectVoiceLanguageCallback,
            onStartVoiceListening = onStartVoiceListeningCallback,
            onStopVoiceListening = onStopVoiceListeningCallback,
            onCancelVoice = onCancelVoiceCallback,
            onInsertVoice = onInsertVoiceCallback,
            isTranslatorOpen = isTranslatorOpen,
            onToggleTranslator = onToggleTranslatorCallback,
            translatorUiState = translatorUiState,
            onTranslatorInputTextChange = onTranslatorInputTextChangeCallback,
            onTranslatorClearInput = onTranslatorClearInputCallback,
            onTranslatorPasteFromClipboard = onTranslatorPasteFromClipboardCallback,
            onTranslatorTranslate = onTranslatorTranslateCallback,
            onTranslatorSwapLanguages = onTranslatorSwapLanguagesCallback,
            onTranslatorOpenSourceSelector = onTranslatorOpenSourceSelectorCallback,
            onTranslatorOpenTargetSelector = onTranslatorOpenTargetSelectorCallback,
            onTranslatorSelectLanguage = onTranslatorSelectLanguageCallback,
            onTranslatorCloseSelector = onTranslatorCloseSelectorCallback,
            onTranslatorSearchQueryChange = onTranslatorSearchQueryChangeCallback,
            onTranslatorCopyTranslation = onTranslatorCopyTranslationCallback,
            onTranslatorInsertTranslation = onTranslatorInsertTranslationCallback,
            rgbConfig = userConfig.rgbConfig,
            keyPressEffectConfig = userConfig.keyPressEffectConfig,
            customBackgroundConfig = userConfig.customBackgroundConfig,
            isKeyboardWindowVisible = isKeyboardWindowVisible,
            onSelectSuggestion = onSelectSuggestionCallback,
            onEditClip = onEditClipCallback,
            onClearAllClips = onClearAllClipsCallback,
            onSelectClipboardAutoDeleteDuration = onSelectClipboardAutoDeleteDurationCallback,
            onClipboardEditActiveChanged = onClipboardEditActiveChangedCallback,
            smartSuggestionUiState = smartSuggestionHolder,
            smartSuggestionsEnabled = userConfig.smartSuggestionsEnabled,
            isSensitiveField = isFieldSensitive,
            clipboardEntriesState = clipboardEntriesHolder,
            clipboardAutoDeleteDurationState = clipboardAutoDeleteDurationHolder,
            onKeyPressDown = onKeyPressDownCallback,
            onPurgeExpiredClips = onPurgeExpiredClipsCallback,
          )
        }
      }

    composeView.isFocusable = true
    composeView.isFocusableInTouchMode = true

    return object : android.widget.FrameLayout(this) {
      override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?): Boolean {
        // Allow internal Compose TextFields (e.g., Clipboard Edit Dialog) to acquire view-tree
        // focus for native blinking cursor rendering, tap-to-position, and selection handles.
        return super.requestFocus(direction, previouslyFocusedRect)
      }

      override fun clearFocus() {
        // Ignore clearFocus calls originating from AndroidComposeView inside the IME window
      }

      override fun onAttachedToWindow() {
        var current: View? = this
        while (current != null) {
          current.setViewTreeLifecycleOwner(this@PersonalKeyboardService)
          current.setViewTreeViewModelStoreOwner(this@PersonalKeyboardService)
          current.setViewTreeSavedStateRegistryOwner(this@PersonalKeyboardService)
          current = current.parent as? View
        }
        rootView?.let { root ->
          root.setViewTreeLifecycleOwner(this@PersonalKeyboardService)
          root.setViewTreeViewModelStoreOwner(this@PersonalKeyboardService)
          root.setViewTreeSavedStateRegistryOwner(this@PersonalKeyboardService)
        }
        super.onAttachedToWindow()
      }
    }.apply {
      isFocusable = true
      isFocusableInTouchMode = true
      descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
      setViewTreeLifecycleOwner(this@PersonalKeyboardService)
      setViewTreeViewModelStoreOwner(this@PersonalKeyboardService)
      setViewTreeSavedStateRegistryOwner(this@PersonalKeyboardService)
      addView(
        composeView,
        android.widget.FrameLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
        ),
      )
    }
  }

  /**
   * Temporarily allows the IME window to hold window focus while the Clipboard Edit Dialog is open
   * so Jetpack Compose's BasicTextField renders a visible blinking cursor, processes tap-to-place
   * cursor, and supports native Android cursor dragging and text selection. Restores standard
   * FLAG_NOT_FOCUSABLE immediately when the Edit Dialog closes.
   */
  internal fun updateImeWindowFocusForClipboardEditor(isEditing: Boolean) {
    try {
      val imeWindow = window?.window ?: return
      if (isEditing) {
        imeWindow.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        imeWindow.addFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
      } else {
        imeWindow.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        imeWindow.clearFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
      }
    } catch (_: Throwable) {}
  }

  override fun onComputeInsets(outInsets: Insets?) {
    super.onComputeInsets(outInsets)
    if (outInsets != null) {
      outInsets.contentTopInsets = outInsets.visibleTopInsets
      outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
    }
  }

  override fun onWindowShown() {
    super.onWindowShown()
    isWindowVisible = true
    _isWindowVisibleFlow.value = true
    if (!hasCompletedInitialUnlockReload && UserManagerCompat.isUserUnlocked(this)) {
      unregisterUserUnlockReceiver()
      unlockAndReloadState()
    }
    val persistedLangId = preferencesRepository.config.value.activeLanguageId
    if (languageManager.activeLanguage.value.id != persistedLangId) {
      languageManager.setActiveLanguage(persistedLangId)
    }
    ImeDiagnosticsLogger.log(
      category = "WINDOW_VISIBILITY",
      event = "onWindowShown",
      details = "mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
      lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }
    clipboardController.purgeExpiredEntries()
    clipboardController.syncFromSystemClipboard()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.reloadConsentIfUnlocked()
    }
    if (::preferencesRepository.isInitialized && !preferencesRepository.config.value.smartSuggestionsEnabled) {
      clearSmartSuggestions()
    }
    if (
      ::preferencesRepository.isInitialized &&
        preferencesRepository.config.value.voiceInputEnabled &&
        !VoiceRecognitionManager.hasCachedCandidateComponents(this)
    ) {
      val appCtx = applicationContext ?: this
      serviceScope.launch(Dispatchers.IO) {
        runCatching { VoiceRecognitionManager.preloadCandidateComponents(appCtx) }
      }
    }
  }

  override fun onWindowHidden() {
    isWindowVisible = false
    _isWindowVisibleFlow.value = false
    updateImeWindowFocusForClipboardEditor(false)
    com.example.theme.RgbLightingEngine.lastActiveController?.clearAll()
    com.example.theme.KeyPressEffectsEngine.lastActiveController?.clearAll()
    consumedBackInEmojiSearch = false
    ImeDiagnosticsLogger.log(
      category = "WINDOW_VISIBILITY",
      event = "onWindowHidden",
      details = "mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    commitAllPhoneticBuffers()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.resetSessionBuffers()
    }
    invalidateBeforeCursorCache(clearSelectionKnowledge = true)
    suggestionJob?.cancel()
    suggestionJob = null
    clearSmartSuggestions()
    resetEmojiSearchState()
    cancelActiveVoiceSessionIfNeeded()
    closeTranslatorPanel()
    setVoiceTypingOpen(false)
    stopVoiceRmsAnimationImmediately()
    if (_isLanguageSelectorOpen.value) {
      _isLanguageSelectorOpen.value = false
    }
    _sessionState.update { current ->
      if (
        !current.isEmojiSearchFocused &&
          current.emojiSearchQuery.isEmpty() &&
          current.emojiSearchRawQuery.isEmpty() &&
          current.emojiSearchCursor == 0
      ) {
        current
      } else {
        current.copy(
          isEmojiSearchFocused = false,
          emojiSearchQuery = "",
          emojiSearchRawQuery = "",
          emojiSearchCursor = 0,
        )
      }
    }
    super.onWindowHidden()
  }

  override fun hideWindow() {
    ImeDiagnosticsLogger.log(
      category = "WINDOW_VISIBILITY",
      event = "hideWindow",
      details = "mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    super.hideWindow()
  }

  override fun requestHideSelf(flags: Int) {
    ImeDiagnosticsLogger.log(
      category = "WINDOW_VISIBILITY",
      event = "requestHideSelf",
      details = "flags=$flags mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    super.requestHideSelf(flags)
  }

  override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
    super.onStartInput(attribute, restarting)
    activeInputEditorInfo = attribute
    isCurrentFieldSensitive = isSensitiveInputField(attribute)
    resetVoiceUtteranceState()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.reloadConsentIfUnlocked()
      liveLearningBridge.resetSessionBuffers()
    }
    invalidateBeforeCursorCache(clearSelectionKnowledge = true)
    clearSmartSuggestions()
    val ic = currentInputConnection
    ImeDiagnosticsLogger.log(
      category = "INPUT_CONNECTION",
      event = "onStartInput",
      details = "restarting=$restarting pkg=${attribute?.packageName} fieldId=${attribute?.fieldId} icValid=${ic != null}",
    )
  }

  override fun onFinishInputView(finishingInput: Boolean) {
    _isWindowVisibleFlow.value = false
    com.example.theme.RgbLightingEngine.lastActiveController?.clearAll()
    com.example.theme.KeyPressEffectsEngine.lastActiveController?.clearAll()
    ImeDiagnosticsLogger.log(
      category = "IME_LIFECYCLE",
      event = "onFinishInputView",
      details = "finishingInput=$finishingInput mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    commitAllPhoneticBuffers()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.resetSessionBuffers()
    }
    invalidateBeforeCursorCache(clearSelectionKnowledge = true)
    suggestionJob?.cancel()
    suggestionJob = null
    clearSmartSuggestions()
    if (finishingInput) {
      cancelActiveVoiceSessionIfNeeded()
      stopVoiceRmsAnimationImmediately()
    }
    super.onFinishInputView(finishingInput)
  }

  override fun onFinishInput() {
    ImeDiagnosticsLogger.log(
      category = "INPUT_CONNECTION",
      event = "onFinishInput",
      details = "mode=${_sessionState.value.mode} searchFocused=${_sessionState.value.isEmojiSearchFocused}",
    )
    commitAllPhoneticBuffers()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.resetSessionBuffers()
    }
    invalidateBeforeCursorCache(clearSelectionKnowledge = true)
    suggestionJob?.cancel()
    suggestionJob = null
    clearSmartSuggestions()
    cancelActiveVoiceSessionIfNeeded()
    activeEditorPackageName = null
    activeEditorFieldId = 0
    activeInputEditorInfo = null
    isCurrentFieldSensitive = false
    super.onFinishInput()
  }

  override fun onStartInputView(editorInfo: EditorInfo?, restarting: Boolean) {
    super.onStartInputView(editorInfo, restarting)
    isWindowVisible = true
    _isWindowVisibleFlow.value = true
    if (!hasCompletedInitialUnlockReload && UserManagerCompat.isUserUnlocked(this)) {
      unregisterUserUnlockReceiver()
      unlockAndReloadState()
    }
    if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
      lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }
    if (::clipboardController.isInitialized) {
      clipboardController.purgeExpiredEntries()
    }
    val current = _sessionState.value
    val isSameEditor =
      editorInfo == null ||
        (editorInfo.packageName == activeEditorPackageName &&
          editorInfo.fieldId == activeEditorFieldId)

    if (!isSameEditor) {
      cancelActiveVoiceSessionIfNeeded()
    }

    ImeDiagnosticsLogger.log(
      category = "IME_LIFECYCLE",
      event = "onStartInputView",
      details = "restarting=$restarting isSameEditor=$isSameEditor isWindowVisible=$isWindowVisible mode=${current.mode} searchFocused=${current.isEmojiSearchFocused} pkg=${editorInfo?.packageName}",
    )

    activeInputEditorInfo = editorInfo
    if (editorInfo != null) {
      activeEditorPackageName = editorInfo.packageName
      activeEditorFieldId = editorInfo.fieldId
    }
    isCurrentFieldSensitive = isSensitiveInputField(editorInfo)
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.reloadConsentIfUnlocked()
      if (!isSameEditor || isCurrentFieldSensitive) {
        liveLearningBridge.resetSessionBuffers()
      }
    }

    if (current.mode == KeyboardMode.EMOJI && current.isEmojiSearchFocused) {
      ImeDiagnosticsLogger.log(
        category = "EMOJI_SEARCH",
        event = "preserveSearchOnStartInputView",
        details = "restarting=$restarting query='${current.emojiSearchQuery}'",
      )
      return
    }
    if (current.mode == KeyboardMode.EMOJI && (restarting || (isWindowVisible && isSameEditor))) {
      ImeDiagnosticsLogger.log(
        category = "MODE_TRANSITION",
        event = "preserveEmojiModeOnStartInputView",
        details = "restarting=$restarting isSameEditor=$isSameEditor",
      )
      return
    }

    commitAllPhoneticBuffers()
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.resetSessionBuffers()
    }
    invalidateBeforeCursorCache(clearSelectionKnowledge = true)
    clearSmartSuggestions()
    resetEmojiSearchState()

    val inputType = editorInfo?.inputType ?: InputType.TYPE_CLASS_TEXT
    val inputClass = inputType and InputType.TYPE_MASK_CLASS

    val targetMode =
      when (inputClass) {
        InputType.TYPE_CLASS_NUMBER,
        InputType.TYPE_CLASS_PHONE,
        InputType.TYPE_CLASS_DATETIME -> KeyboardMode.NUMBER_PAD
        else -> KeyboardMode.ALPHABET
      }

    val enterAction = resolveEnterAction(editorInfo)
    val initialShift = computeAutoCapShiftState(editorInfo)

    if (current.mode != targetMode) {
      ImeDiagnosticsLogger.log(
        category = "MODE_TRANSITION",
        event = "onStartInputViewModeReset",
        details = "${current.mode} -> $targetMode",
      )
    }

    _sessionState.update { state ->
      if (
        state.mode == targetMode &&
          state.shiftState == initialShift &&
          state.enterActionType == enterAction &&
          !state.isEmojiSearchFocused &&
          state.emojiSearchQuery.isEmpty() &&
          state.emojiSearchRawQuery.isEmpty() &&
          state.emojiSearchCursor == 0
      ) {
        state
      } else {
        state.copy(
          mode = targetMode,
          shiftState = initialShift,
          enterActionType = enterAction,
          isEmojiSearchFocused = false,
          emojiSearchQuery = "",
          emojiSearchRawQuery = "",
          emojiSearchCursor = 0,
        )
      }
    }
  }

  override fun onUpdateSelection(
    oldSelStart: Int,
    oldSelEnd: Int,
    newSelStart: Int,
    newSelEnd: Int,
    candidatesStart: Int,
    candidatesEnd: Int,
  ) {
    super.onUpdateSelection(
      oldSelStart,
      oldSelEnd,
      newSelStart,
      newSelEnd,
      candidatesStart,
      candidatesEnd,
    )
    hasKnownSelectionState = true
    hasActiveTextSelection = newSelStart != newSelEnd

    if (
      hinglishComposingBuffer.isNotEmpty() &&
        candidatesStart >= 0 &&
        newSelStart != candidatesEnd &&
        newSelEnd != candidatesEnd
    ) {
      hinglishComposingBuffer.clear()
      currentInputConnection?.finishComposingText()
      if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
      invalidateBeforeCursorCache()
      clearSmartSuggestions()
    } else if (newSelStart != newSelEnd) {
      if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
      invalidateBeforeCursorCache()
      clearSmartSuggestions()
    } else if (newSelStart == 0 && newSelEnd == 0) {
      if (hinglishComposingBuffer.isNotEmpty()) {
        hinglishComposingBuffer.clear()
        currentInputConnection?.finishComposingText()
      }
      if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
      invalidateBeforeCursorCache()
      clearSmartSuggestions()
    } else if (hinglishComposingBuffer.isNotEmpty()) {
      // Active Hinglish composing span remains valid when cursor sits at candidatesEnd
    } else if (
      directComposingTokenBuffer.isNotEmpty() ||
        _smartSuggestionState.value.isSuggestionModeActive
    ) {
      val forwardDelta = newSelStart - oldSelStart
      if (forwardDelta > 0 && pendingForwardCommitChars > 0 && forwardDelta <= pendingForwardCommitChars) {
        // Expected forward typing echo from our own commitText() -> skip redundant Binder IPC
        pendingForwardCommitChars = (pendingForwardCommitChars - forwardDelta).coerceAtLeast(0)
        return
      }
      invalidateBeforeCursorCache()
      val beforeCursor = currentInputConnection?.getTextBeforeCursor(64, 0)?.toString()
      if (beforeCursor == null) {
        if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
        clearSmartSuggestions()
      } else {
        val (icActiveToken, _) =
          SmartSuggestionEngine.extractTypingContextBeforeCursor(beforeCursor)
        val expectedToken = directComposingTokenBuffer.toString()
        val isOwnForwardTypingEcho =
          icActiveToken.isNotEmpty() &&
            expectedToken.isNotEmpty() &&
            (icActiveToken == expectedToken ||
              (newSelStart > oldSelStart && expectedToken.startsWith(icActiveToken)))
        if (isOwnForwardTypingEcho) {
          currentInputConnection?.let { updateBeforeCursorSnapshot(it, beforeCursor) }
        } else {
          if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
          clearSmartSuggestions()
        }
      }
    } else if (newSelStart != oldSelStart || newSelEnd != oldSelEnd) {
      // Cursor moved externally while idle -> invalidate rolling text snapshot
      if (pendingForwardCommitChars > 0 && newSelStart > oldSelStart && (newSelStart - oldSelStart) <= pendingForwardCommitChars) {
        pendingForwardCommitChars = (pendingForwardCommitChars - (newSelStart - oldSelStart)).coerceAtLeast(0)
      } else {
        if (::liveLearningBridge.isInitialized) liveLearningBridge.resetSessionBuffers()
        invalidateBeforeCursorCache()
      }
    }
  }

  override fun onEvaluateFullscreenMode(): Boolean {
    return false
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    val current = _sessionState.value
    if (current.mode == KeyboardMode.EMOJI && current.isEmojiSearchFocused) {
      when (keyCode) {
        KeyEvent.KEYCODE_BACK -> {
          consumedBackInEmojiSearch = true
          ImeDiagnosticsLogger.log(
            category = "EMOJI_SEARCH",
            event = "onKeyDown_BACK",
            details = "dismissing emoji search keyboard",
          )
          setEmojiSearchFocused(false)
          return true
        }
        KeyEvent.KEYCODE_DEL -> {
          handleKeyAction(KeyAction.Backspace)
          return true
        }
        KeyEvent.KEYCODE_SPACE -> {
          handleKeyAction(KeyAction.Space)
          return true
        }
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
          handleKeyAction(KeyAction.Enter)
          return true
        }
        KeyEvent.KEYCODE_DPAD_LEFT -> {
          moveEmojiSearchCursorLeft()
          return true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
          moveEmojiSearchCursorRight()
          return true
        }
        else -> {
          if (event != null && event.isPrintingKey) {
            val unicodeChar = event.getUnicodeChar(event.metaState)
            if (unicodeChar != 0) {
              val ch = String(Character.toChars(unicodeChar))
              handleKeyAction(KeyAction.CommitChar(ch.lowercase(), ch.uppercase()))
              return true
            }
          }
        }
      }
    }
    return super.onKeyDown(keyCode, event)
  }

  override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
    if (keyCode == KeyEvent.KEYCODE_BACK && consumedBackInEmojiSearch) {
      consumedBackInEmojiSearch = false
      ImeDiagnosticsLogger.log(
        category = "EMOJI_SEARCH",
        event = "onKeyUp_BACK",
        details = "consumed back key release after dismissing emoji search keyboard",
      )
      return true
    }
    return super.onKeyUp(keyCode, event)
  }

  fun setEmojiSearchFocused(focused: Boolean) {
    val previous = _sessionState.value
    if (focused && !previous.isEmojiSearchFocused) {
      emojiSearchCommittedPrefix = previous.emojiSearchQuery
    }
    ImeDiagnosticsLogger.log(
      category = "EMOJI_SEARCH",
      event = "setEmojiSearchFocused",
      details = "${previous.isEmojiSearchFocused} -> $focused query='${previous.emojiSearchQuery}'",
    )
    _sessionState.update { current ->
      val nextMode = if (focused) KeyboardMode.EMOJI else current.mode
      val nextShift =
        if (focused && !previous.isEmojiSearchFocused) ShiftState.LOWERCASE
        else current.shiftState
      val nextCursor = current.emojiSearchQuery.length
      if (
        current.mode == nextMode &&
          current.shiftState == nextShift &&
          current.isEmojiSearchFocused == focused &&
          current.emojiSearchCursor == nextCursor
      ) {
        current
      } else {
        current.copy(
          mode = nextMode,
          shiftState = nextShift,
          isEmojiSearchFocused = focused,
          emojiSearchCursor = nextCursor,
        )
      }
    }
  }

  fun setEmojiSearchQuery(query: String) {
    emojiSearchCommittedPrefix = query
    ImeDiagnosticsLogger.log(
      category = "EMOJI_SEARCH",
      event = "setEmojiSearchQuery",
      details = "query='$query' cursor=${query.length}",
    )
    _sessionState.update { current ->
      if (
        current.emojiSearchQuery == query &&
          current.emojiSearchRawQuery == query &&
          current.emojiSearchCursor == query.length
      ) {
        current
      } else {
        current.copy(
          emojiSearchQuery = query,
          emojiSearchRawQuery = query,
          emojiSearchCursor = query.length,
        )
      }
    }
  }

  fun setEmojiSearchCursor(cursor: Int) {
    val currentQuery = _sessionState.value.emojiSearchQuery
    val clamped = cursor.coerceIn(0, currentQuery.length)
    ImeDiagnosticsLogger.log(
      category = "EMOJI_SEARCH",
      event = "setEmojiSearchCursor",
      details = "cursor=$clamped queryLength=${currentQuery.length}",
    )
    _sessionState.update { current ->
      if (current.emojiSearchCursor == clamped) current
      else current.copy(emojiSearchCursor = clamped)
    }
  }

  fun moveEmojiSearchCursorLeft() {
    val current = _sessionState.value
    val query = current.emojiSearchQuery
    val cursor = current.emojiSearchCursor.coerceIn(0, query.length)
    if (cursor > 0) {
      val step = EmojiTextUtil.calculateGraphemeLengthToDelete(query.substring(0, cursor))
      val nextCursor = (cursor - step).coerceAtLeast(0)
      ImeDiagnosticsLogger.log(
        category = "EMOJI_SEARCH",
        event = "moveCursorLeft",
        details = "$cursor -> $nextCursor",
      )
      _sessionState.update { it.copy(emojiSearchCursor = nextCursor) }
    }
  }

  fun moveEmojiSearchCursorRight() {
    val current = _sessionState.value
    val query = current.emojiSearchQuery
    val cursor = current.emojiSearchCursor.coerceIn(0, query.length)
    if (cursor < query.length) {
      val remaining = query.substring(cursor)
      val step = EmojiTextUtil.calculateFirstGraphemeLength(remaining)
      val nextCursor = (cursor + step).coerceAtMost(query.length)
      ImeDiagnosticsLogger.log(
        category = "EMOJI_SEARCH",
        event = "moveCursorRight",
        details = "$cursor -> $nextCursor",
      )
      _sessionState.update { it.copy(emojiSearchCursor = nextCursor) }
    }
  }

  private fun resetEmojiSearchState() {
    emojiSearchCommittedPrefix = ""
  }

  private fun feedbackTypeForAction(action: KeyAction): KeyFeedbackType =
    when (action) {
      is KeyAction.CommitChar -> KeyFeedbackType.CHARACTER
      KeyAction.Backspace -> KeyFeedbackType.DELETE
      KeyAction.Space,
      KeyAction.SwipeSpaceLeft,
      KeyAction.SwipeSpaceRight -> KeyFeedbackType.SPACE
      KeyAction.Enter -> KeyFeedbackType.ENTER
      else -> KeyFeedbackType.FUNCTIONAL
    }

  /**
   * Fires tactile and audio key feedback immediately on touch-down so non-repeatable keys feel
   * instantaneous without waiting for finger lift (`waitForUpOrCancellation()`).
   */
  fun handleKeyPressDown(action: KeyAction) {
    lastTouchDownFeedbackAction = action
    lastTouchDownFeedbackTimeMs = SystemClock.uptimeMillis()
    triggerKeyFeedback(feedbackTypeForAction(action))
  }

  private fun consumeTouchDownFeedbackIfMatched(action: KeyAction): Boolean {
    val prevAction = lastTouchDownFeedbackAction
    if (prevAction != null) {
      val elapsed = SystemClock.uptimeMillis() - lastTouchDownFeedbackTimeMs
      val matches =
        prevAction == action ||
          (prevAction == KeyAction.Space &&
            (action == KeyAction.SwipeSpaceLeft || action == KeyAction.SwipeSpaceRight))
      if (matches && elapsed in 0L..450L) {
        lastTouchDownFeedbackAction = null
        return true
      }
      if (elapsed > 450L) {
        lastTouchDownFeedbackAction = null
      }
    }
    return false
  }

  fun handleKeyAction(action: KeyAction) {
    cancelActiveVoiceSessionIfNeeded()
    val preSession = _sessionState.value
    val preLang = languageManager.activeLanguage.value
    if (preSession.mode == KeyboardMode.EMOJI) {
      ImeDiagnosticsLogger.log(
        category = "KEY_ROUTING",
        event = "onKeyReceived",
        details = "action=$action mode=${preSession.mode} searchFocused=${preSession.isEmojiSearchFocused} lang=${preLang.id}",
      )
    }

    when (action) {
      KeyAction.SwipeSpaceLeft -> {
        commitAllPhoneticBuffers()
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        val alreadyTriggered = consumeTouchDownFeedbackIfMatched(action)
        if (languageManager.onSpacebarSwipeLeft() && !alreadyTriggered) {
          triggerKeyFeedback(KeyFeedbackType.SPACE)
        }
        return
      }

      KeyAction.SwipeSpaceRight -> {
        commitAllPhoneticBuffers()
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        val alreadyTriggered = consumeTouchDownFeedbackIfMatched(action)
        if (languageManager.onSpacebarSwipeRight() && !alreadyTriggered) {
          triggerKeyFeedback(KeyFeedbackType.SPACE)
        }
        return
      }

      KeyAction.LanguageSwitch -> {
        if (!consumeTouchDownFeedbackIfMatched(action)) {
          triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
        }
        commitAllPhoneticBuffers()
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        languageManager.switchToNextLanguage()
        return
      }

      KeyAction.ModeSymbolsPrimary -> {
        triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
        commitAllPhoneticBuffers()
        clearSmartSuggestions()
        resetEmojiSearchState()
        ImeDiagnosticsLogger.log(
          category = "MODE_TRANSITION",
          event = "ModeSymbolsPrimary",
          details = "${_sessionState.value.mode} -> SYMBOLS_PRIMARY",
        )
        _sessionState.update {
          it.copy(
            mode = KeyboardMode.SYMBOLS_PRIMARY,
            isEmojiSearchFocused = false,
          )
        }
        return
      }

      KeyAction.ModeSymbolsSecondary -> {
        triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
        commitAllPhoneticBuffers()
        clearSmartSuggestions()
        resetEmojiSearchState()
        ImeDiagnosticsLogger.log(
          category = "MODE_TRANSITION",
          event = "ModeSymbolsSecondary",
          details = "${_sessionState.value.mode} -> SYMBOLS_SECONDARY",
        )
        _sessionState.update {
          it.copy(
            mode = KeyboardMode.SYMBOLS_SECONDARY,
            isEmojiSearchFocused = false,
          )
        }
        return
      }

      KeyAction.ModeAlphabet -> {
        triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
        commitAllPhoneticBuffers()
        clearSmartSuggestions()
        resetEmojiSearchState()
        ImeDiagnosticsLogger.log(
          category = "MODE_TRANSITION",
          event = "ModeAlphabet",
          details = "${_sessionState.value.mode} -> ALPHABET",
        )
        _sessionState.update {
          it.copy(
            mode = KeyboardMode.ALPHABET,
            isEmojiSearchFocused = false,
            emojiSearchQuery = "",
            emojiSearchRawQuery = "",
            emojiSearchCursor = 0,
          )
        }
        return
      }

      KeyAction.ModeEmoji -> {
        triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
        commitAllPhoneticBuffers()
        if (::liveLearningBridge.isInitialized) {
          liveLearningBridge.resetSessionBuffers()
        }
        clearSmartSuggestions()
        com.example.emoji.EmojiData.warmUpSearchIndexAsync(serviceScope)
        _sessionState.update { current ->
          if (current.mode == KeyboardMode.EMOJI && current.isEmojiSearchFocused) {
            ImeDiagnosticsLogger.log(
              category = "EMOJI_SEARCH",
              event = "ModeEmoji_DismissSearch",
              details = "restoring full Emoji Panel",
            )
            current.copy(isEmojiSearchFocused = false)
          } else {
            ImeDiagnosticsLogger.log(
              category = "MODE_TRANSITION",
              event = "ModeEmoji",
              details = "${current.mode} -> EMOJI",
            )
            current.copy(
              mode = KeyboardMode.EMOJI,
              isEmojiSearchFocused = false,
            )
          }
        }
        return
      }

      else -> Unit
    }

    if (!consumeTouchDownFeedbackIfMatched(action)) {
      triggerKeyFeedback(feedbackTypeForAction(action))
    }

    val currentSession = _sessionState.value
    val activeLang = languageManager.activeLanguage.value

    // Route typing directly into Emoji Search Bar when Emoji Search is focused
    if (currentSession.mode == KeyboardMode.EMOJI && currentSession.isEmojiSearchFocused) {
      ImeDiagnosticsLogger.log(
        category = "KEY_ROUTING",
        event = "routeToEmojiSearch",
        details = "action=$action hostInputConnectionSkipped=true",
      )
      handleEmojiSearchKeyAction(action, currentSession, activeLang.kind)
      return
    }

    val ic = currentInputConnection
    if (ic == null) {
      ImeDiagnosticsLogger.log(
        category = "INPUT_CONNECTION",
        event = "nullInputConnection",
        details = "action=$action mode=${currentSession.mode}",
      )
      return
    }

    when (action) {
      is KeyAction.CommitChar -> {
        val isShifted = currentSession.shiftState != ShiftState.LOWERCASE
        val charToCommit = if (isShifted) action.uppercase else action.lowercase

        if (charToCommit == "্য" || charToCommit == "\u09CD\u09AF") {
          commitComposingHinglishBuffer()
          val suggestionsAllowed = isSmartSuggestionsAllowed()
          val preCommitBefore = readBeforeCursorSnapshot(ic)
          val actualCommitted =
            if (preCommitBefore?.endsWith('\u09CD') == true) "\u09AF" else charToCommit
          handleYaPhalaCommit(ic, charToCommit, preCommitBefore)
          pendingForwardCommitChars += actualCommitted.length
          if (currentSession.shiftState == ShiftState.SHIFTED) {
            _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
          }
          val expectedBefore = resolvePostCommitBeforeCursor(preCommitBefore, actualCommitted)
          updateBeforeCursorSnapshot(ic, expectedBefore)
          if (::liveLearningBridge.isInitialized) {
            liveLearningBridge.onDirectCharCommitted(
              charText = actualCommitted,
              languageId = activeLang.id,
              isSensitiveField = isCurrentFieldSensitive,
              editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
              scope = serviceScope,
              dispatcher = learningDispatcher,
            )
          }
          if (suggestionsAllowed) {
            refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = expectedBefore)
          } else {
            clearSmartSuggestions()
          }
          return
        }

        if (activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && currentSession.mode == KeyboardMode.ALPHABET) {
          // In Hindi Hinglish mode, ASCII letters are composed phonetically
          val isAsciiLetter = charToCommit.length == 1 && charToCommit[0].let { it in 'a'..'z' || it in 'A'..'Z' }
          if (isAsciiLetter) {
            directComposingTokenBuffer.clear()
            invalidateBeforeCursorCache()
            hinglishComposingBuffer.append(charToCommit)
            val converted = HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
            ic.setComposingText(converted, 1)

            if (currentSession.shiftState == ShiftState.SHIFTED) {
              _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
            }
            refreshSmartSuggestionsAfterTyping(ic)
            return
          } else {
            val committedHinglish =
              if (hinglishComposingBuffer.isNotEmpty()) {
                HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
              } else ""
            commitComposingHinglishBuffer()
            if (committedHinglish.isNotEmpty()) {
              lastCommittedWordForPrediction = committedHinglish
              invalidateBeforeCursorCache()
            }
            val suggestionsAllowed = isSmartSuggestionsAllowed()
            val preCommitBefore =
              if (suggestionsAllowed) readBeforeCursorSnapshot(ic) else null
            ic.commitText(charToCommit, 1)
            pendingForwardCommitChars += charToCommit.length
            if (currentSession.shiftState == ShiftState.SHIFTED) {
              _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
            }
            if (::liveLearningBridge.isInitialized) {
              val endsSentence = LiveLearningSessionBridge.isSentenceBoundaryText(charToCommit)
              if (committedHinglish.isNotEmpty()) {
                liveLearningBridge.recordCommittedToken(
                  rawToken = committedHinglish,
                  languageId = activeLang.id,
                  isSensitiveField = isCurrentFieldSensitive,
                  editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
                  scope = serviceScope,
                  dispatcher = learningDispatcher,
                  forceResetSentenceContextAfter = endsSentence,
                )
              } else if (endsSentence) {
                liveLearningBridge.onSentenceBoundary()
              }
            }
            if (suggestionsAllowed) {
              val expectedBefore =
                resolvePostCommitBeforeCursor(preCommitBefore, charToCommit)
              updateBeforeCursorSnapshot(ic, expectedBefore)
              refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = expectedBefore)
            } else {
              invalidateBeforeCursorCache()
              clearSmartSuggestions()
            }
            return
          }
        } else {
          // Direct QWERTY (English / Banglish) or Direct Bengali Probhat
          // Reuse valid rolling text snapshot to avoid synchronous Binder IPC before commitText()
          val suggestionsAllowed = isSmartSuggestionsAllowed()
          val preCommitBefore =
            if (suggestionsAllowed) readBeforeCursorSnapshot(ic) else null
          ic.commitText(charToCommit, 1)
          pendingForwardCommitChars += charToCommit.length
          if (currentSession.shiftState == ShiftState.SHIFTED) {
            _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
          }
          if (::liveLearningBridge.isInitialized) {
            liveLearningBridge.onDirectCharCommitted(
              charText = charToCommit,
              languageId = activeLang.id,
              isSensitiveField = isCurrentFieldSensitive,
              editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
              scope = serviceScope,
              dispatcher = learningDispatcher,
            )
          }
          if (suggestionsAllowed) {
            val expectedBefore =
              resolvePostCommitBeforeCursor(preCommitBefore, charToCommit)
            updateBeforeCursorSnapshot(ic, expectedBefore)
            refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = expectedBefore)
          } else {
            invalidateBeforeCursorCache()
            clearSmartSuggestions()
          }
        }
      }

      KeyAction.Shift -> {
        val now = SystemClock.uptimeMillis()
        val nextShift =
          when (currentSession.shiftState) {
            ShiftState.LOWERCASE -> ShiftState.SHIFTED
            ShiftState.SHIFTED ->
              if (now - lastShiftTapTimeMs < 350L) {
                ShiftState.CAPS_LOCK
              } else {
                ShiftState.LOWERCASE
              }
            ShiftState.CAPS_LOCK -> ShiftState.LOWERCASE
          }
        lastShiftTapTimeMs = now
        _sessionState.update { it.copy(shiftState = nextShift) }
      }

      KeyAction.Backspace -> {
        if (activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && hinglishComposingBuffer.isNotEmpty()) {
          hinglishComposingBuffer.deleteCharAt(hinglishComposingBuffer.length - 1)
          invalidateBeforeCursorCache()
          if (hinglishComposingBuffer.isNotEmpty()) {
            val converted = HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
            ic.setComposingText(converted, 1)
            refreshSmartSuggestionsAfterTyping(ic)
          } else {
            ic.setComposingText("", 0)
            ic.finishComposingText()
            clearSmartSuggestions()
          }
          return
        }

        // Skip redundant getSelectedText(0) Binder IPC when onUpdateSelection confirmed no selection
        val selectedText =
          if (!hasKnownSelectionState || hasActiveTextSelection) {
            ic.getSelectedText(0)
          } else {
            null
          }
        if (!selectedText.isNullOrEmpty()) {
          ic.commitText("", 1)
          hasActiveTextSelection = false
          if (::liveLearningBridge.isInitialized) {
            liveLearningBridge.onBackspace(activeLang.id, isCurrentFieldSensitive, deletedSelection = true)
          }
          invalidateBeforeCursorCache()
          refreshShiftIfAutoCap()
          clearSmartSuggestions()
        } else {
          pendingForwardCommitChars = 0
          val beforeText = ic.getTextBeforeCursor(32, 0)?.toString()
          val effectiveBefore = beforeText ?: directComposingTokenBuffer.toString()
          val charsToDelete = EmojiTextUtil.calculateGraphemeLengthToDelete(effectiveBefore)
          ic.deleteSurroundingText(charsToDelete, 0)
          val remainingLen = (effectiveBefore.length - charsToDelete).coerceAtLeast(0)
          val remainingText = effectiveBefore.substring(0, remainingLen)
          updateBeforeCursorSnapshot(ic, if (beforeText != null) remainingText else null)
          val knownRemainingBefore =
            if (beforeText != null && (beforeText.length < 32 || remainingLen >= 3)) {
              remainingText
            } else {
              null
            }
          refreshShiftIfAutoCap(knownRemainingBefore)

          val (activeTok, prevWord) = SmartSuggestionEngine.extractTypingContextBeforeCursor(remainingText)
          if (::liveLearningBridge.isInitialized) {
            liveLearningBridge.onBackspace(
              languageId = activeLang.id,
              isSensitiveField = isCurrentFieldSensitive,
              deletedSelection = false,
              remainingActiveTokenBeforeCursor = activeTok,
            )
          }
          if (activeTok.isNotEmpty()) {
            directComposingTokenBuffer.clear()
            directComposingTokenBuffer.append(activeTok)
            refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = remainingText)
          } else {
            // Composing text is now empty -> return to Normal Toolbar immediately
            val keepPrevContext = prevWord.isNotEmpty() && remainingText.endsWith(" ")
            if (keepPrevContext) {
              lastCommittedWordForPrediction = prevWord
            }
            if (keepPrevContext) {
              clearSmartSuggestions(preserveLastCommittedWord = true)
              refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = remainingText)
            } else {
              clearSmartSuggestions()
            }
          }
        }
      }

      KeyAction.Space -> {
        val now = SystemClock.uptimeMillis()
        val pendingHinglishWord =
          if (hinglishComposingBuffer.isNotEmpty()) {
            HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
          } else ""
        val bufferedBeforeSpace = directComposingTokenBuffer.toString()
        val learningBufferedBeforeSpace =
          if (::liveLearningBridge.isInitialized) liveLearningBridge.consumeActiveWordBuffer() else ""
        directComposingTokenBuffer.clear()
        commitAllPhoneticBuffers()

        val config = preferencesRepository.config.value
        val isDoubleSpaceCandidate =
          config.doubleSpacePeriod &&
            lastSpaceTapTimeMs != 0L &&
            now - lastSpaceTapTimeMs < 300L
        val beforeText =
          if (isDoubleSpaceCandidate) {
            ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
          } else {
            ""
          }

        val insertedDoubleSpacePeriod =
          isDoubleSpaceCandidate &&
            beforeText.length == 2 &&
            beforeText[1] == ' ' &&
            beforeText[0].isLetterOrDigit()

        if (insertedDoubleSpacePeriod) {
          ic.deleteSurroundingText(1, 0)
          ic.commitText(". ", 1)
          lastSpaceTapTimeMs = 0L
          pendingForwardCommitChars += 1
          val cached = cachedBeforeCursorText
          if (cached != null && cachedBeforeCursorIcIdentity == System.identityHashCode(ic) && cached.endsWith(' ')) {
            updateBeforeCursorSnapshot(ic, cached.dropLast(1) + ". ")
          } else {
            invalidateBeforeCursorCache()
          }
        } else {
          ic.commitText(" ", 1)
          lastSpaceTapTimeMs = now
          pendingForwardCommitChars += 1
          val cached = cachedBeforeCursorText
          if (cached != null && cachedBeforeCursorIcIdentity == System.identityHashCode(ic)) {
            updateBeforeCursorSnapshot(ic, "$cached ")
          } else {
            invalidateBeforeCursorCache()
          }
        }

        if (
          currentSession.mode != KeyboardMode.ALPHABET &&
            currentSession.mode != KeyboardMode.NUMBER_PAD &&
            currentSession.mode != KeyboardMode.EMOJI
        ) {
          _sessionState.update { it.copy(mode = KeyboardMode.ALPHABET) }
        }
        refreshShiftIfAutoCap(if (insertedDoubleSpacePeriod) ". " else null)

        // Committing text with Space ends active word composition -> return to Normal Toolbar
        if (insertedDoubleSpacePeriod) {
          if (::liveLearningBridge.isInitialized) {
            liveLearningBridge.onSentenceBoundary()
          }
          clearSmartSuggestions(preserveLastCommittedWord = false)
        } else {
          val wordJustFinished =
            when {
              pendingHinglishWord.isNotEmpty() -> pendingHinglishWord
              bufferedBeforeSpace.isNotEmpty() -> bufferedBeforeSpace
              _smartSuggestionState.value.activeComposingToken.isNotEmpty() ->
                _smartSuggestionState.value.activeComposingToken
              else -> ""
            }
          val wordForPersonalLearning =
            when {
              pendingHinglishWord.isNotEmpty() -> pendingHinglishWord
              learningBufferedBeforeSpace.isNotEmpty() -> learningBufferedBeforeSpace
              wordJustFinished.isNotEmpty() -> wordJustFinished
              else -> ""
            }
          if (wordForPersonalLearning.isNotEmpty() && ::liveLearningBridge.isInitialized) {
            liveLearningBridge.recordCommittedToken(
              rawToken = wordForPersonalLearning,
              languageId = activeLang.id,
              isSensitiveField = isCurrentFieldSensitive,
              editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
              scope = serviceScope,
              dispatcher = learningDispatcher,
            )
          }
          if (wordJustFinished.isNotEmpty()) {
            lastCommittedWordForPrediction = wordJustFinished
            clearSmartSuggestions(preserveLastCommittedWord = true)
            refreshSmartSuggestionsAfterTyping(ic)
          } else {
            clearSmartSuggestions(preserveLastCommittedWord = false)
          }
        }
      }

      KeyAction.Enter -> {
        val pendingHinglishOnEnter =
          if (hinglishComposingBuffer.isNotEmpty()) {
            HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
          } else ""
        val learningBufferedOnEnter =
          if (::liveLearningBridge.isInitialized) liveLearningBridge.consumeActiveWordBuffer() else ""
        val directBufferedOnEnter = directComposingTokenBuffer.toString()
        val wordToLearnOnEnter =
          when {
            pendingHinglishOnEnter.isNotEmpty() -> pendingHinglishOnEnter
            learningBufferedOnEnter.isNotEmpty() -> learningBufferedOnEnter
            directBufferedOnEnter.isNotEmpty() -> directBufferedOnEnter
            else -> ""
          }
        commitAllPhoneticBuffers()
        if (::liveLearningBridge.isInitialized) {
          if (wordToLearnOnEnter.isNotEmpty()) {
            liveLearningBridge.recordCommittedToken(
              rawToken = wordToLearnOnEnter,
              languageId = activeLang.id,
              isSensitiveField = isCurrentFieldSensitive,
              editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
              scope = serviceScope,
              dispatcher = learningDispatcher,
              forceResetSentenceContextAfter = true,
            )
          } else {
            liveLearningBridge.onSentenceBoundary()
          }
        }
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        val info = currentInputEditorInfo
        val imeOptions = info?.imeOptions ?: EditorInfo.IME_NULL
        val actionId = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0

        if (!noEnterAction && isPerformableImeAction(actionId)) {
          ic.performEditorAction(actionId)
          refreshShiftIfAutoCap()
        } else {
          ic.commitText("\n", 1)
          refreshShiftIfAutoCap("\n")
        }
      }

      KeyAction.Cut -> {
        commitAllPhoneticBuffers()
        if (::liveLearningBridge.isInitialized) {
          liveLearningBridge.resetSessionBuffers()
        }
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        if (!preferencesRepository.config.value.cutCopyPasteEnabled) return
        val selectedText = ic.getSelectedText(0)
        if (!selectedText.isNullOrEmpty()) {
          systemClipboard?.setPrimaryClip(ClipData.newPlainText("Cut text", selectedText))
          ic.commitText("", 1)
        } else {
          ic.performContextMenuAction(android.R.id.cut)
        }
        clipboardController.syncFromSystemClipboard()
        refreshShiftIfAutoCap()
      }

      KeyAction.Copy -> {
        commitAllPhoneticBuffers()
        if (!preferencesRepository.config.value.cutCopyPasteEnabled) return
        val selectedText = ic.getSelectedText(0)
        if (!selectedText.isNullOrEmpty()) {
          systemClipboard?.setPrimaryClip(ClipData.newPlainText("Copied text", selectedText))
        } else {
          ic.performContextMenuAction(android.R.id.copy)
        }
        clipboardController.syncFromSystemClipboard()
      }

      KeyAction.Paste -> {
        commitAllPhoneticBuffers()
        if (::liveLearningBridge.isInitialized) {
          liveLearningBridge.resetSessionBuffers()
        }
        invalidateBeforeCursorCache()
        clearSmartSuggestions()
        if (!preferencesRepository.config.value.cutCopyPasteEnabled) return
        val primaryClip = systemClipboard?.primaryClip
        val clipText =
          if (primaryClip != null && primaryClip.itemCount > 0) {
            primaryClip.getItemAt(0)?.coerceToText(this)?.toString()
          } else {
            null
          }

        if (!clipText.isNullOrEmpty()) {
          ic.commitText(clipText, 1)
        } else {
          ic.performContextMenuAction(android.R.id.paste)
        }
        refreshShiftIfAutoCap()
      }

      else -> Unit
    }
  }

  private fun handleEmojiSearchKeyAction(
    action: KeyAction,
    currentSession: ImeSessionState,
    @Suppress("UNUSED_PARAMETER") languageKind: LanguageInputMethodKind,
  ) {
    when (action) {
      is KeyAction.CommitChar -> {
        val isShifted = currentSession.shiftState != ShiftState.LOWERCASE
        val charToCommit = if (isShifted) action.uppercase else action.lowercase
        val base = currentSession.emojiSearchQuery
        val cursor = currentSession.emojiSearchCursor.coerceIn(0, base.length)
        val textToInsert = if (charToCommit == "্য" || charToCommit == "\u09CD\u09AF") {
          if (cursor > 0 && base.substring(0, cursor).endsWith('\u09CD')) "\u09AF" else "\u09CD\u09AF"
        } else {
          charToCommit
        }
        val nextQuery = base.substring(0, cursor) + textToInsert + base.substring(cursor)
        val nextCursor = cursor + textToInsert.length
        emojiSearchCommittedPrefix = nextQuery
        ImeDiagnosticsLogger.log(
          category = "EMOJI_SEARCH",
          event = "CommitChar",
          details = "char='$textToInsert' query='$nextQuery' cursor=$nextCursor focused=true",
        )
        _sessionState.update {
          it.copy(
            emojiSearchQuery = nextQuery,
            emojiSearchRawQuery = nextQuery,
            emojiSearchCursor = nextCursor,
            shiftState = if (it.shiftState == ShiftState.SHIFTED) ShiftState.LOWERCASE else it.shiftState,
          )
        }
      }

      KeyAction.Backspace -> {
        val currentQuery = currentSession.emojiSearchQuery
        val cursor = currentSession.emojiSearchCursor.coerceIn(0, currentQuery.length)
        if (cursor > 0) {
          val prefixBeforeCursor = currentQuery.substring(0, cursor)
          val deleteLen = EmojiTextUtil.calculateGraphemeLengthToDelete(prefixBeforeCursor)
          val nextCursor = (cursor - deleteLen).coerceAtLeast(0)
          val nextQuery =
            currentQuery.substring(0, nextCursor) + currentQuery.substring(cursor)
          emojiSearchCommittedPrefix = nextQuery
          ImeDiagnosticsLogger.log(
            category = "EMOJI_SEARCH",
            event = "Backspace",
            details = "query='$nextQuery' cursor=$nextCursor focused=true",
          )
          _sessionState.update {
            it.copy(
              emojiSearchQuery = nextQuery,
              emojiSearchRawQuery = nextQuery,
              emojiSearchCursor = nextCursor,
            )
          }
        }
      }

      KeyAction.Space -> {
        val base = _sessionState.value.emojiSearchQuery
        val cursor = _sessionState.value.emojiSearchCursor.coerceIn(0, base.length)
        val nextQuery = base.substring(0, cursor) + " " + base.substring(cursor)
        val nextCursor = cursor + 1
        emojiSearchCommittedPrefix = nextQuery
        ImeDiagnosticsLogger.log(
          category = "EMOJI_SEARCH",
          event = "Space",
          details = "query='$nextQuery' cursor=$nextCursor focused=true",
        )
        _sessionState.update {
          it.copy(
            emojiSearchQuery = nextQuery,
            emojiSearchRawQuery = nextQuery,
            emojiSearchCursor = nextCursor,
          )
        }
      }

      KeyAction.Enter -> {
        ImeDiagnosticsLogger.log(
          category = "EMOJI_SEARCH",
          event = "Enter_DismissSearch",
          details = "query='${_sessionState.value.emojiSearchQuery}' focused -> false",
        )
        _sessionState.update {
          it.copy(isEmojiSearchFocused = false)
        }
      }

      KeyAction.Shift -> {
        val now = SystemClock.uptimeMillis()
        val nextShift =
          when (currentSession.shiftState) {
            ShiftState.LOWERCASE -> ShiftState.SHIFTED
            ShiftState.SHIFTED ->
              if (now - lastShiftTapTimeMs < 350L) {
                ShiftState.CAPS_LOCK
              } else {
                ShiftState.LOWERCASE
              }
            ShiftState.CAPS_LOCK -> ShiftState.LOWERCASE
          }
        lastShiftTapTimeMs = now
        _sessionState.update { it.copy(shiftState = nextShift) }
      }

      else -> Unit
    }
  }

  private fun commitComposingHinglishBuffer() {
    if (hinglishComposingBuffer.isNotEmpty()) {
      val converted = HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
      val ic = currentInputConnection
      if (ic != null) {
        ic.setComposingText(converted, 1)
        ic.finishComposingText()
      }
      hinglishComposingBuffer.clear()
    }
  }

  private fun commitAllPhoneticBuffers() {
    commitComposingHinglishBuffer()
  }

  private fun resetVoiceUtteranceState() {
    voiceLeadingSpaceResolved = false
    voiceNeedsLeadingSpace = false
    voiceHasComposingText = false
    voiceFinalCommittedInUtterance = false
    lastVoicePartialText = ""
  }

  private fun cancelActiveVoiceSessionIfNeeded() {
    val v1Mgr = _voiceRecognitionManager
    val v1State = v1Mgr?.uiState?.value?.state ?: VoiceState.IDLE
    val hasActive = v1Mgr?.hasActiveRecognizer == true
    if (
      _isVoiceTypingOpen.value ||
        hasActive ||
        v1State == VoiceState.STARTING ||
        v1State == VoiceState.LISTENING ||
        v1State == VoiceState.PROCESSING
    ) {
      v1Mgr?.cancel()
      if (voiceHasComposingText) {
        currentInputConnection?.finishComposingText()
      }
      resetVoiceUtteranceState()
      setVoiceTypingOpen(false)
    }
  }

  fun toggleVoiceTyping() {
    val voiceEnabled =
      if (::preferencesRepository.isInitialized) {
        preferencesRepository.config.value.voiceInputEnabled
      } else {
        true
      }
    if (!voiceEnabled) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "toggleVoiceTyping_disabled",
        details = "voiceInputEnabled=false",
      )
      logVoiceDebug { "toggleVoiceTyping: voiceInputEnabled is false, aborting" }
      return
    }

    val currentVoiceState = _voiceRecognitionManager?.uiState?.value?.state ?: VoiceState.IDLE
    val now = android.os.SystemClock.uptimeMillis()
    val timeSinceLastToggle = now - lastVoiceToggleTapTimeMs
    lastVoiceToggleTapTimeMs = now

    // Debounce rapid double-taps during startup:
    // If recognizer is currently in STARTING state and user taps again within 650ms,
    // ignore the redundant tap so startup is not prematurely cancelled.
    if (currentVoiceState == VoiceState.STARTING && timeSinceLastToggle < 650L) {
      logVoiceDebug { "Ignoring rapid second tap during voice startup window" }
      return
    }

    val isSessionActive =
      _isVoiceTypingOpen.value ||
        currentVoiceState == VoiceState.STARTING ||
        currentVoiceState == VoiceState.LISTENING ||
        currentVoiceState == VoiceState.PROCESSING

    if (!isSessionActive) {
      triggerVoiceHaptic()
      cancelActiveVoiceSessionIfNeeded()
      commitAllPhoneticBuffers()
      clearSmartSuggestions()
      resetVoiceUtteranceState()
      _isLanguageSelectorOpen.value = false
      closeTranslatorPanel()
      _sessionState.update { it.copy(isEmojiSearchFocused = false) }

      val voiceLang = VoiceLanguage.forLanguageId(languageManager.activeLanguage.value.id)
      val ic = currentInputConnection
      val editorInfo = currentInputEditorInfo
      activeVoiceSessionId = android.os.SystemClock.uptimeMillis()
      activeVoiceTargetPackage = editorInfo?.packageName ?: activeEditorPackageName
      activeVoiceTargetFieldId = editorInfo?.fieldId ?: activeEditorFieldId

      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "toggleVoiceTyping_start",
        details = "engine=V1 lang=${voiceLang.tag} icValid=${ic != null} pkg=$activeVoiceTargetPackage fieldId=$activeVoiceTargetFieldId",
      )
      logVoiceDebug {
        "toggleVoiceTyping_start: engine=V1 lang=${voiceLang.tag} icValid=${ic != null} pkg=$activeVoiceTargetPackage"
      }
      voiceRecognitionManager.refreshConnectivityMode()
      voiceRecognitionManager.setLanguage(voiceLang)
      voiceRecognitionManager.startListening(voiceLang)
    } else {
      triggerVoiceHaptic()
      setVoiceTypingOpen(false)
      resetVoiceRmsScale()
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "toggleVoiceTyping_stop",
        details = "engine=V1 state=$currentVoiceState hadComposing=$voiceHasComposingText partial='$lastVoicePartialText'",
      )
      logVoiceDebug {
        "toggleVoiceTyping_stop: engine=V1 state=$currentVoiceState hadComposing=$voiceHasComposingText"
      }
      if (currentVoiceState == VoiceState.PROCESSING) {
        voiceRecognitionManager.commitAndFinish()
      } else if (currentVoiceState == VoiceState.STARTING) {
        voiceRecognitionManager.cancel()
        if (voiceHasComposingText) {
          currentInputConnection?.finishComposingText()
        }
        resetVoiceUtteranceState()
      } else {
        // VoiceState.LISTENING: Request graceful stopListening to allow final recognition rescoring within bounded timeout
        voiceRecognitionManager.stopListening()
      }
    }
  }

  private fun isHindiVoiceActive(): Boolean {
    val activeLangId = languageManager.activeLanguage.value.id
    val voiceLang = _voiceRecognitionManager?.uiState?.value?.selectedLanguage
    return activeLangId == LanguageManager.ID_HINDI_HINGLISH ||
      voiceLang?.tag?.startsWith("hi", ignoreCase = true) == true
  }

  private fun ensureRomanHindiIfApplicable(rawText: String, isFinal: Boolean): String {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) return ""
    if (!isHindiVoiceActive() || !VoicePostProcessor.containsDevanagari(trimmed)) {
      return trimmed
    }
    val autoPunctuate =
      isFinal &&
        ((_voiceRecognitionManager?.isAutoPunctuationEnabled == true) ||
          (::preferencesRepository.isInitialized && preferencesRepository.config.value.voiceAutoPunctuation))
    return VoicePostProcessor.processWithV3(
      rawText = trimmed,
      language = VoiceLanguage.Hindi,
      isFinal = isFinal,
      autoPunctuate = autoPunctuate,
      dictionaryManager = getSuggestionDictionaryManager(),
      romanHinglishOutput = true,
    )
  }

  fun handleVoicePartial(partialText: String) {
    val cleanPartial = ensureRomanHindiIfApplicable(partialText, isFinal = false)
    if (cleanPartial.isEmpty() || voiceFinalCommittedInUtterance) return
    if (voiceHasComposingText && cleanPartial == lastVoicePartialText) return

    val ic = currentInputConnection
    val editorInfo = currentInputEditorInfo
    val targetPkg = editorInfo?.packageName ?: activeEditorPackageName
    val targetFieldId = editorInfo?.fieldId ?: activeEditorFieldId

    if (activeVoiceTargetPackage != null && targetPkg != null && activeVoiceTargetPackage != targetPkg) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "handleVoicePartial_targetPackageMismatch",
        details = "expectedPkg=$activeVoiceTargetPackage actualPkg=$targetPkg partial='$cleanPartial'",
      )
      Log.w(
        "PersonalKeyboardVoice",
        "handleVoicePartial dropped: target package mismatch ($activeVoiceTargetPackage vs $targetPkg)",
      )
      return
    }

    ImeDiagnosticsLogger.log(
      category = "VOICE_TYPING",
      event = "handleVoicePartial_beforeInsert",
      details = "icValid=${ic != null} pkg=$targetPkg fieldId=$targetFieldId partial='$cleanPartial'",
    )
    logVoiceDebug {
      "handleVoicePartial: icValid=${ic != null} pkg=$targetPkg fieldId=$targetFieldId partial='$cleanPartial'"
    }

    if (ic == null) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "handleVoicePartial_nullInputConnection",
        details = "partial='$cleanPartial'",
      )
      Log.e("PersonalKeyboardVoice", "handleVoicePartial failed: currentInputConnection is null")
      return
    }

    if (!voiceLeadingSpaceResolved) {
      val beforeCursor = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
      voiceNeedsLeadingSpace =
        beforeCursor.isNotEmpty() && !beforeCursor.endsWith(" ") && !beforeCursor.endsWith("\n")
      voiceLeadingSpaceResolved = true
    }

    val composingToSet = if (voiceNeedsLeadingSpace) " $cleanPartial" else cleanPartial
    val applied = ic.setComposingText(composingToSet, 1)
    voiceHasComposingText = true
    lastVoicePartialText = cleanPartial

    ImeDiagnosticsLogger.log(
      category = "VOICE_TYPING",
      event = "handleVoicePartial_setComposingText",
      details = "applied=$applied composing='$composingToSet'",
    )
    logVoiceDebug {
      "handleVoicePartial_setComposingText: applied=$applied composingLen=${composingToSet.length}"
    }
  }

  fun handleVoiceError(errorMessage: String) {
    setVoiceTypingOpen(false)
    if (voiceHasComposingText && lastVoicePartialText.isNotBlank() && !voiceFinalCommittedInUtterance) {
      commitVoiceText(lastVoicePartialText)
      return
    }
    currentInputConnection?.finishComposingText()
    resetVoiceUtteranceState()
    runCatching {
      android.widget.Toast.makeText(this, errorMessage, android.widget.Toast.LENGTH_SHORT).show()
    }
  }

  fun handleVoicePermissionRequired() {
    setVoiceTypingOpen(false)
    resetVoiceUtteranceState()
    ImeDiagnosticsLogger.log(
      category = "VOICE_TYPING",
      event = "launchVoicePermissionActivity",
      details = "requesting RECORD_AUDIO",
    )
    Log.w("PersonalKeyboardVoice", "RECORD_AUDIO permission missing; launching VoicePermissionActivity")
    VoicePermissionActivity.onPermissionResultCallback = { granted ->
      if (granted) {
        val voiceLang = VoiceLanguage.forLanguageId(languageManager.activeLanguage.value.id)
        val editorInfo = currentInputEditorInfo
        activeVoiceSessionId = android.os.SystemClock.uptimeMillis()
        activeVoiceTargetPackage = editorInfo?.packageName ?: activeEditorPackageName
        activeVoiceTargetFieldId = editorInfo?.fieldId ?: activeEditorFieldId
        voiceRecognitionManager.refreshConnectivityMode()
        voiceRecognitionManager.setLanguage(voiceLang)
        voiceRecognitionManager.startListening(voiceLang)
      } else {
        setVoiceTypingOpen(false)
      }
    }
    runCatching {
      val intent =
        Intent(this, VoicePermissionActivity::class.java).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
      startActivity(intent)
    }.onFailure {
      VoicePermissionActivity.clearPermissionCallback()
      runCatching {
        android.widget.Toast.makeText(
            this,
            "Microphone permission required for voice typing",
            android.widget.Toast.LENGTH_SHORT,
          )
          .show()
      }
    }
  }

  private fun closeTranslatorPanel() {
    translationJob?.cancel()
    translationJob = null
    if (_isTranslatorOpen.value) {
      _isTranslatorOpen.value = false
    }
    _smartTranslatorManager?.onPanelClosed()
  }

  fun toggleLanguageSelector() {
    val willOpen = !_isLanguageSelectorOpen.value
    if (willOpen) {
      commitAllPhoneticBuffers()
      clearSmartSuggestions()
      cancelActiveVoiceSessionIfNeeded()
      closeTranslatorPanel()
      _sessionState.update { it.copy(isEmojiSearchFocused = false) }
    }
    _isLanguageSelectorOpen.value = willOpen
  }

  fun toggleTranslator() {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    commitAllPhoneticBuffers()
    clearSmartSuggestions()
    val willOpen = !_isTranslatorOpen.value
    if (willOpen) {
      cancelActiveVoiceSessionIfNeeded()
      _isLanguageSelectorOpen.value = false
      _sessionState.update { it.copy(isEmojiSearchFocused = false) }
      _isTranslatorOpen.value = true
    } else {
      closeTranslatorPanel()
    }
  }

  fun pasteIntoTranslator() {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    val clipText = systemClipboard?.primaryClip?.let { clip ->
      if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString() else null
    } ?: clipboardController.entries.value.firstOrNull()?.text
    if (!clipText.isNullOrBlank()) {
      smartTranslatorManager.setInputText(clipText)
    }
  }

  fun executeTranslation() {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    if (
      translationJob?.isActive == true &&
        _smartTranslatorManager?.isCurrentRequestAlreadyInFlight() == true
    ) {
      return
    }
    translationJob?.cancel()
    translationJob = serviceScope.launch {
      smartTranslatorManager.translateCurrentText()
    }
  }

  fun selectTranslatorLanguage(lang: TranslateLanguageItem) {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    val mode = smartTranslatorManager.uiState.value.selectorMode
    if (mode == LanguageSelectorMode.SOURCE) {
      smartTranslatorManager.setSourceLanguage(lang)
    } else {
      smartTranslatorManager.setTargetLanguage(lang)
    }
  }

  fun copyTranslationToClipboard(text: String) {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    val clip = ClipData.newPlainText("Translated Text", text)
    systemClipboard?.setPrimaryClip(clip)
    android.widget.Toast.makeText(
      this,
      getString(com.example.R.string.translator_copied_toast),
      android.widget.Toast.LENGTH_SHORT,
    ).show()
  }

  fun insertTranslation(text: String) {
    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    commitDirectText(text)
    closeTranslatorPanel()
  }

  fun commitVoiceText(text: String) {
    setVoiceTypingOpen(false)
    if (voiceFinalCommittedInUtterance) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "commitVoiceText_duplicateSkipped",
        details = "text='$text'",
      )
      return
    }

    val rawCandidate = text.trim().ifEmpty { lastVoicePartialText.trim() }
    val cleanText = ensureRomanHindiIfApplicable(rawCandidate, isFinal = true)
    val ic = currentInputConnection
    val editorInfo = currentInputEditorInfo
    val targetPkg = editorInfo?.packageName ?: activeEditorPackageName
    val targetFieldId = editorInfo?.fieldId ?: activeEditorFieldId

    if (activeVoiceTargetPackage != null && targetPkg != null && activeVoiceTargetPackage != targetPkg) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "commitVoiceText_targetPackageMismatch",
        details = "expectedPkg=$activeVoiceTargetPackage actualPkg=$targetPkg text='$cleanText'",
      )
      Log.w(
        "PersonalKeyboardVoice",
        "commitVoiceText dropped: target package mismatch ($activeVoiceTargetPackage vs $targetPkg)",
      )
      resetVoiceUtteranceState()
      return
    }

    ImeDiagnosticsLogger.log(
      category = "VOICE_TYPING",
      event = "commitVoiceText_beforeCommit",
      details = "icValid=${ic != null} pkg=$targetPkg fieldId=$targetFieldId text='$cleanText' hadComposing=$voiceHasComposingText",
    )
    logVoiceDebug {
      "commitVoiceText_beforeCommit: icValid=${ic != null} pkg=$targetPkg fieldId=$targetFieldId len=${cleanText.length} hadComposing=$voiceHasComposingText"
    }

    if (cleanText.isEmpty()) {
      ic?.finishComposingText()
      resetVoiceUtteranceState()
      return
    }

    if (ic == null) {
      ImeDiagnosticsLogger.log(
        category = "VOICE_TYPING",
        event = "commitVoiceText_nullInputConnection",
        details = "text='$cleanText'",
      )
      Log.e("PersonalKeyboardVoice", "commitVoiceText failed: currentInputConnection is null")
      resetVoiceUtteranceState()
      return
    }

    if (!voiceHasComposingText) {
      commitAllPhoneticBuffers()
    }
    val pendingTypedWordBeforeVoice =
      if (::liveLearningBridge.isInitialized) liveLearningBridge.consumeActiveWordBuffer() else ""
    directComposingTokenBuffer.clear()

    if (!voiceLeadingSpaceResolved) {
      val beforeCursor = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
      voiceNeedsLeadingSpace =
        beforeCursor.isNotEmpty() && !beforeCursor.endsWith(" ") && !beforeCursor.endsWith("\n")
      voiceLeadingSpaceResolved = true
    }

    val prefix = if (voiceNeedsLeadingSpace) " " else ""
    val withTrailingSpace = if (cleanText.endsWith(" ")) "$prefix$cleanText" else "$prefix$cleanText "

    ic.beginBatchEdit()
    val committed = ic.commitText(withTrailingSpace, 1)
    ic.endBatchEdit()
    invalidateBeforeCursorCache()

    voiceFinalCommittedInUtterance = true
    voiceHasComposingText = false
    lastVoicePartialText = ""

    if (committed && ::liveLearningBridge.isInitialized) {
      val activeLangId = languageManager.activeLanguage.value.id
      val effectiveEditorInfo = activeInputEditorInfo ?: currentInputEditorInfo
      if (pendingTypedWordBeforeVoice.isNotEmpty()) {
        liveLearningBridge.recordCommittedToken(
          rawToken = pendingTypedWordBeforeVoice,
          languageId = activeLangId,
          isSensitiveField = isCurrentFieldSensitive,
          editorInfo = effectiveEditorInfo,
          scope = serviceScope,
          dispatcher = learningDispatcher,
        )
      }
      liveLearningBridge.recordCommittedVoiceTranscript(
        committedTranscript = cleanText,
        languageId = activeLangId,
        isSensitiveField = isCurrentFieldSensitive,
        editorInfo = effectiveEditorInfo,
        scope = serviceScope,
        dispatcher = learningDispatcher,
      )
    }

    ImeDiagnosticsLogger.log(
      category = "VOICE_TYPING",
      event = "commitVoiceText_committed",
      details = "committed=$committed text='$withTrailingSpace' pkg=$targetPkg",
    )
    logVoiceDebug {
      "commitVoiceText_committed: committed=$committed len=${withTrailingSpace.length} pkg=$targetPkg"
    }
    refreshShiftIfAutoCap()
  }

  private fun handleYaPhalaCommit(
    ic: InputConnection?,
    yaPhalaText: String = "\u09CD\u09AF",
    knownBeforeCursor: String? = null,
  ) {
    if (ic == null) return
    val before = knownBeforeCursor ?: ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
    if (before.endsWith('\u09CD')) {
      // Consonant already has hasanta attached (e.g. ক্), so just append য to form ক্য
      ic.commitText("\u09AF", 1)
    } else {
      ic.commitText(yaPhalaText, 1)
    }
  }

  private fun commitDirectText(text: String) {
    cancelActiveVoiceSessionIfNeeded()
    commitAllPhoneticBuffers()
    val feedbackType =
      if (text == " " || text == "\n") KeyFeedbackType.SPACE else KeyFeedbackType.CHARACTER
    triggerKeyFeedback(feedbackType)
    val ic = currentInputConnection
    val isYaPhala = text == "্য" || text == "\u09CD\u09AF"
    val mayTriggerSuggestions =
      ic != null && text.length <= 4 && SmartSuggestionEngine.hasMeaningfulWordChar(text)
    val preCommitBefore =
      if (ic != null && (isYaPhala || mayTriggerSuggestions)) {
        readBeforeCursorSnapshot(ic)
      } else {
        null
      }
    val actualCommitted =
      if (isYaPhala) {
        if (preCommitBefore?.endsWith('\u09CD') == true) "\u09AF" else text
      } else {
        text
      }
    if (ic != null) {
      if (isYaPhala) {
        handleYaPhalaCommit(ic, text, preCommitBefore)
      } else {
        ic.commitText(text, 1)
      }
      pendingForwardCommitChars += actualCommitted.length
    }
    if (_sessionState.value.shiftState == ShiftState.SHIFTED) {
      _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
    }
    if (ic != null && text.length <= 4 && SmartSuggestionEngine.hasMeaningfulWordChar(actualCommitted)) {
      val expectedBefore = resolvePostCommitBeforeCursor(preCommitBefore, actualCommitted)
      updateBeforeCursorSnapshot(ic, expectedBefore)
      refreshShiftIfAutoCap(expectedBefore)
      refreshSmartSuggestionsAfterTyping(ic, overrideBeforeCursor = expectedBefore)
    } else {
      invalidateBeforeCursorCache()
      refreshShiftIfAutoCap(if (text == "\n" || text.endsWith(". ")) text else null)
      clearSmartSuggestions()
    }
  }

  /**
   * Computes the authoritative text immediately before the cursor after committing [committedText],
   * deterministically resolving asynchronous Binder IPC lag without any arbitrary timers.
   */
  private fun resolvePostCommitBeforeCursor(
    preCommitBefore: String?,
    committedText: String,
  ): String {
    if (!SmartSuggestionEngine.hasMeaningfulWordChar(committedText)) {
      directComposingTokenBuffer.clear()
      return (preCommitBefore ?: "") + committedText
    }
    if (preCommitBefore == null) {
      directComposingTokenBuffer.append(committedText)
      return directComposingTokenBuffer.toString()
    }

    val (icActiveToken, icPrevWord) =
      SmartSuggestionEngine.extractTypingContextBeforeCursor(preCommitBefore)
    val buffered = directComposingTokenBuffer.toString()
    val icLagged =
      buffered.isNotEmpty() &&
        buffered.length > icActiveToken.length &&
        (buffered.length - icActiveToken.length) <= 2 &&
        (icActiveToken.isEmpty() || buffered.startsWith(icActiveToken))

    return if (icLagged) {
      directComposingTokenBuffer.append(committedText)
      val prefix = if (icPrevWord.isNotEmpty()) "$icPrevWord " else ""
      prefix + directComposingTokenBuffer.toString()
    } else {
      directComposingTokenBuffer.clear()
      directComposingTokenBuffer.append(icActiveToken).append(committedText)
      preCommitBefore + committedText
    }
  }

  private fun isSmartSuggestionsAllowed(): Boolean {
    val enabled =
      if (::preferencesRepository.isInitialized) {
        preferencesRepository.config.value.smartSuggestionsEnabled
      } else {
        true
      }
    val session = _sessionState.value
    return enabled &&
      !isCurrentFieldSensitive &&
      session.mode == KeyboardMode.ALPHABET &&
      !session.isEmojiSearchFocused &&
      !_isVoiceTypingOpen.value &&
      !_isLanguageSelectorOpen.value &&
      !_isTranslatorOpen.value
  }

  fun clearSmartSuggestions(preserveLastCommittedWord: Boolean = false) {
    suggestionGenerationId.incrementAndGet()
    suggestionJob?.cancel()
    suggestionJob = null
    if (!preserveLastCommittedWord) {
      lastCommittedWordForPrediction = ""
    }
    directComposingTokenBuffer.clear()
    if (_smartSuggestionState.value != SmartSuggestionUiState()) {
      _smartSuggestionState.value = SmartSuggestionUiState()
    }
  }

  private fun refreshSmartSuggestionsAfterTyping(
    ic: InputConnection?,
    overrideBeforeCursor: CharSequence? = null,
  ) {
    suggestionJob?.cancel()
    suggestionJob = null
    val requestGeneration = suggestionGenerationId.incrementAndGet()
    if (!isSmartSuggestionsAllowed()) {
      clearSmartSuggestions()
      return
    }

    val activeLang = languageManager.activeLanguage.value
    val activeToken: String
    val previousWord: String
    val extractedRecentContextWords: List<String>
    val beforeCursor =
      if (activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && hinglishComposingBuffer.isNotEmpty()) {
        null
      } else {
        overrideBeforeCursor ?: ic?.let { readBeforeCursorSnapshot(it) }
      }

    if (activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && hinglishComposingBuffer.isNotEmpty()) {
      activeToken = hinglishComposingBuffer.toString()
      previousWord = lastCommittedWordForPrediction
      extractedRecentContextWords =
        if (previousWord.isNotBlank()) listOf(previousWord) else emptyList()
    } else {
      val extracted =
        SmartSuggestionEngine.extractRecentContextWordsBeforeCursor(
          textBeforeCursor = beforeCursor,
          maxPreviousWords = 2,
        )
      activeToken = extracted.first
      extractedRecentContextWords = extracted.second
      previousWord =
        extractedRecentContextWords.lastOrNull().orEmpty().ifEmpty { lastCommittedWordForPrediction }
    }

    // An empty composing token is valid only immediately after a committed word + space.
    // Requiring extracted context prevents stale in-memory words from crossing punctuation or
    // sentence boundaries.
    val canPredictNextWord =
      activeToken.isEmpty() &&
        beforeCursor?.lastOrNull() == ' ' &&
        extractedRecentContextWords.isNotEmpty()
    if (activeToken.isEmpty() && !canPredictNextWord) {
      clearSmartSuggestions()
      return
    }

    val langId = activeLang.id
    val sensitiveSnapshot = isCurrentFieldSensitive
    val editorInfoSnapshot = currentInputEditorInfo
    val personalLearningActive =
      ::liveLearningBridge.isInitialized && liveLearningBridge.isActiveFor(langId, sensitiveSnapshot)
    val hasWarmDictManager =
      _voiceRecognitionManager?.dictionaryManager != null || _suggestionDictionaryManager != null

    val bridgePreviousWords =
      if (personalLearningActive) {
        val recent = liveLearningBridge.peekRecentCommittedWords(langId)
        when {
          recent.size >= 2 -> recent
          extractedRecentContextWords.size > recent.size -> extractedRecentContextWords
          recent.isNotEmpty() -> recent
          extractedRecentContextWords.isNotEmpty() -> extractedRecentContextWords
          else -> emptyList()
        }
      } else {
        emptyList()
      }

    // O(1) generation-tracked cache fast-path: skip coroutine dispatch completely on repeated tokens
    // when no Personal Learning write or deletion has occurred since the cached computation.
    val currentPersonalGen =
      if (personalLearningActive) liveLearningBridge.peekMutationGeneration() else 0L
    if (!personalLearningActive || currentPersonalGen > 0L) {
      val cachedCandidates =
        SmartSuggestionEngine.getCachedSuggestions(
          languageId = langId,
          activeToken = activeToken,
          previousWord = previousWord,
          hasDictManager = hasWarmDictManager,
          personalGeneration = currentPersonalGen,
          previousContextWords = bridgePreviousWords,
        )
      if (cachedCandidates != null) {
        applyComputedSuggestions(
          requestGeneration = requestGeneration,
          activeToken = activeToken,
          previousWord = previousWord,
          candidates = cachedCandidates,
        )
        return
      }
    }

    // Offload dictionary lookup, personal learning retrieval & ranking to suggestionDispatcher
    // (Dispatchers.Default in production), cancelling any obsolete in-flight job and guarding
    // against stale updates via requestGeneration.
    suggestionJob =
      serviceScope.launch(suggestionDispatcher) {
        if (!isActive || requestGeneration != suggestionGenerationId.get()) return@launch
        val dictMgr = getSuggestionDictionaryManager()
        val personalContext =
          if (personalLearningActive) {
            liveLearningBridge.queryPersonalSuggestionContext(
              languageId = langId,
              activeToken = activeToken,
              previousWordsOverride = bridgePreviousWords,
              isSensitiveField = sensitiveSnapshot,
              editorInfo = editorInfoSnapshot,
            )
          } else {
            null
          }
        if (!isActive || requestGeneration != suggestionGenerationId.get()) return@launch
        val candidates =
          SmartSuggestionEngine.computeSuggestions(
            languageId = langId,
            activeToken = activeToken,
            previousWord = previousWord,
            isSensitiveField = sensitiveSnapshot,
            smartSuggestionsEnabled = true,
            dictionaryManager = dictMgr,
            personalContext = personalContext,
          )
        if (!isActive || requestGeneration != suggestionGenerationId.get()) return@launch
        applyComputedSuggestions(
          requestGeneration = requestGeneration,
          activeToken = activeToken,
          previousWord = previousWord,
          candidates = candidates,
        )
      }
  }

  private fun applyComputedSuggestions(
    requestGeneration: Long,
    activeToken: String,
    previousWord: String,
    candidates: List<SmartSuggestionCandidate>,
  ) {
    if (requestGeneration != suggestionGenerationId.get() || !isSmartSuggestionsAllowed()) {
      return
    }
    if (candidates.isEmpty()) {
      if (_smartSuggestionState.value != SmartSuggestionUiState()) {
        _smartSuggestionState.value = SmartSuggestionUiState()
      }
      return
    }
    _smartSuggestionState.value =
      SmartSuggestionUiState(
        isSuggestionModeActive = true,
        activeComposingToken = activeToken,
        lastCommittedWord = previousWord,
        suggestions = candidates.take(SmartSuggestionEngine.MAX_SUGGESTIONS),
      )
  }

  fun selectSmartSuggestion(candidate: SmartSuggestionCandidate) {
    if (!isSmartSuggestionsAllowed()) {
      clearSmartSuggestions()
      return
    }
    val selectedWord = candidate.text.trim()
    if (selectedWord.isEmpty()) return

    triggerKeyFeedback(KeyFeedbackType.FUNCTIONAL)
    val ic = currentInputConnection ?: return
    val activeLang = languageManager.activeLanguage.value
    val textToCommit = "$selectedWord "
    val originalTypedTokenForLearning =
      if (!candidate.isNextWordPrediction) {
        val learningBuffered =
          if (::liveLearningBridge.isInitialized) liveLearningBridge.peekActiveWordBuffer() else ""
        when {
          activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && hinglishComposingBuffer.isNotEmpty() ->
            HindiPhoneticEngine.transliterate(hinglishComposingBuffer.toString())
          learningBuffered.isNotEmpty() -> learningBuffered
          directComposingTokenBuffer.isNotEmpty() -> directComposingTokenBuffer.toString()
          else -> _smartSuggestionState.value.activeComposingToken
        }
      } else {
        ""
      }

    ic.beginBatchEdit()
    try {
      if (candidate.isNextWordPrediction) {
        commitAllPhoneticBuffers()
        val beforeCursor = ic.getTextBeforeCursor(2, 0)?.toString().orEmpty()
        val needsLeadingSpace =
          beforeCursor.isNotEmpty() && !beforeCursor.endsWith(" ") && !beforeCursor.endsWith("\n")
        val commitPayload = if (needsLeadingSpace) " $textToCommit" else textToCommit
        ic.commitText(commitPayload, 1)
      } else if (activeLang.kind == LanguageInputMethodKind.PHONETIC_HINDI && hinglishComposingBuffer.isNotEmpty()) {
        // Replace active Hinglish composing span directly with selected word + trailing space
        hinglishComposingBuffer.clear()
        ic.commitText(textToCommit, 1)
      } else {
        // Ensure any underlying composing span is finalized so commitText only replaces what we delete
        ic.finishComposingText()
        val beforeCursor = ic.getTextBeforeCursor(64, 0)
        val replaceLen =
          if (beforeCursor != null) {
            SmartSuggestionEngine.computeReplaceableTokenUtf16Length(beforeCursor)
          } else {
            directComposingTokenBuffer.length
          }
        if (replaceLen > 0) {
          ic.deleteSurroundingText(replaceLen, 0)
        }
        ic.commitText(textToCommit, 1)
      }
    } finally {
      ic.endBatchEdit()
    }
    directComposingTokenBuffer.clear()
    invalidateBeforeCursorCache()

    if (_sessionState.value.shiftState == ShiftState.SHIFTED) {
      _sessionState.update { it.copy(shiftState = ShiftState.LOWERCASE) }
    }
    refreshShiftIfAutoCap()

    // Word has been committed with trailing space -> composing text is now empty -> return to Normal Toolbar
    val lastToken = selectedWord.split(' ').lastOrNull { it.isNotBlank() } ?: selectedWord
    lastCommittedWordForPrediction = lastToken
    clearSmartSuggestions(preserveLastCommittedWord = true)

    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.recordSuggestionSelection(
        languageId = activeLang.id,
        originalTypedToken = originalTypedTokenForLearning,
        selectedText = selectedWord,
        isNextWordPrediction = candidate.isNextWordPrediction,
        isSensitiveField = isCurrentFieldSensitive,
        editorInfo = activeInputEditorInfo ?: currentInputEditorInfo,
        scope = serviceScope,
        dispatcher = learningDispatcher,
      )
    }
    // The selected word is committed with a trailing space, so immediately predict the word after it.
    refreshSmartSuggestionsAfterTyping(ic)
  }

  private fun refreshShiftIfAutoCap(knownBeforeCursor: CharSequence? = null) {
    val currentShift = _sessionState.value.shiftState
    if (currentShift == ShiftState.CAPS_LOCK) return
    val nextShift =
      computeAutoCapShiftState(
        activeInputEditorInfo ?: currentInputEditorInfo,
        knownBeforeCursor,
      )
    if (nextShift != currentShift) {
      _sessionState.update { it.copy(shiftState = nextShift) }
    }
  }

  private fun computeAutoCapShiftState(
    editorInfo: EditorInfo?,
    knownBeforeCursor: CharSequence? = null,
  ): ShiftState {
    if (!preferencesRepository.config.value.autoCapitalize) return ShiftState.LOWERCASE
    // Auto-capitalize only in English mode
    if (languageManager.activeLanguage.value.kind != LanguageInputMethodKind.DIRECT_QWERTY) {
      return ShiftState.LOWERCASE
    }

    val info = editorInfo ?: return ShiftState.LOWERCASE
    val inputType = info.inputType
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) {
      return ShiftState.LOWERCASE
    }

    val variation = inputType and InputType.TYPE_MASK_VARIATION
    if (
      variation == InputType.TYPE_TEXT_VARIATION_URI ||
        variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
        variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
    ) {
      return ShiftState.LOWERCASE
    }

    val ic = currentInputConnection ?: return ShiftState.SHIFTED
    val before =
      knownBeforeCursor ?: ic.getTextBeforeCursor(3, 0) ?: return ShiftState.SHIFTED
    val len = before.length
    if (len == 0 || before[len - 1] == '\n') return ShiftState.SHIFTED
    if (before[len - 1] == ' ') {
      var i = len - 2
      while (i >= 0 && before[i].isWhitespace()) {
        i--
      }
      if (i >= 0) {
        val punct = before[i]
        if (punct == '.' || punct == '!' || punct == '?') {
          return ShiftState.SHIFTED
        }
      }
    }
    return ShiftState.LOWERCASE
  }

  private fun isPerformableImeAction(actionId: Int): Boolean {
    return when (actionId) {
      EditorInfo.IME_ACTION_DONE,
      EditorInfo.IME_ACTION_GO,
      EditorInfo.IME_ACTION_NEXT,
      EditorInfo.IME_ACTION_SEARCH,
      EditorInfo.IME_ACTION_SEND -> true
      else -> false
    }
  }

  private fun resolveEnterAction(editorInfo: EditorInfo?): EnterActionType {
    val imeOptions = editorInfo?.imeOptions ?: return EnterActionType.ENTER
    if ((imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
      return EnterActionType.ENTER
    }
    return when (imeOptions and EditorInfo.IME_MASK_ACTION) {
      EditorInfo.IME_ACTION_DONE -> EnterActionType.DONE
      EditorInfo.IME_ACTION_GO -> EnterActionType.GO
      EditorInfo.IME_ACTION_SEARCH -> EnterActionType.SEARCH
      EditorInfo.IME_ACTION_SEND -> EnterActionType.SEND
      EditorInfo.IME_ACTION_NEXT -> EnterActionType.NEXT
      else -> EnterActionType.ENTER
    }
  }

  private fun triggerKeyFeedback(type: KeyFeedbackType = KeyFeedbackType.CHARACTER) {
    if (::feedbackManager.isInitialized) {
      feedbackManager.trigger(type, window?.window?.decorView)
    }
  }

  private fun launchSettingsActivity() {
    val intent =
      Intent(this, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
      }
    runCatching { startActivity(intent) }
  }

  private inline fun logVoiceDebug(message: () -> String) {
    if (com.example.BuildConfig.DEBUG) {
      Log.d("PersonalKeyboardVoice", message())
    }
  }

  @Suppress("DEPRECATION")
  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    ImeDiagnosticsLogger.log(
      category = "IME_LIFECYCLE",
      event = "onTrimMemory",
      details = "level=$level windowVisible=$isWindowVisible",
    )
    val isModerateOrUiHidden =
      level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
        level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
    val isLowMemoryOrBackground =
      level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
        (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
          level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

    if (isModerateOrUiHidden) {
      SmartSuggestionEngine.clearCache()
      com.example.theme.CustomKeyboardBackgroundManager.trimMemory(level)
      com.example.emoji.EmojiData.trimMemory()
      if (!isWindowVisible) {
        com.example.theme.RgbLightingEngine.lastActiveController?.clearAll()
        com.example.theme.KeyPressEffectsEngine.lastActiveController?.clearAll()
        stopVoiceRmsAnimationImmediately()
      }
    }
    if (isLowMemoryOrBackground) {
      if (!_isTranslatorOpen.value) {
        _smartTranslatorManager?.close()
        _smartTranslatorManager = null
      }
      if (!isWindowVisible && ::liveLearningBridge.isInitialized) {
        liveLearningBridge.closeOwnedEngineAsync(learningDispatcher)
      }
      if (!com.example.BuildConfig.DEBUG) {
        ImeDiagnosticsLogger.clear()
      }
    }
  }

  override fun onDestroy() {
    ImeDiagnosticsLogger.log("IME_LIFECYCLE", "onDestroy", "service=${hashCode()}")
    stopVoiceRmsAnimationImmediately()
    rmsScaleAnimator = null
    com.example.theme.RgbLightingEngine.lastActiveController?.clearAll()
    com.example.theme.KeyPressEffectsEngine.lastActiveController?.clearAll()
    commitAllPhoneticBuffers()
    VoicePermissionActivity.clearPermissionCallback()
    suggestionJob?.cancel()
    suggestionJob = null
    translationJob?.cancel()
    translationJob = null
    _smartTranslatorManager?.close()
    _smartTranslatorManager = null
    if (::liveLearningBridge.isInitialized) {
      liveLearningBridge.closeOwnedEngineAsync(learningDispatcher)
    }
    serviceScope.cancel()
    _voiceRecognitionManager?.destroy()
    _voiceRecognitionManager = null
    unregisterUserUnlockReceiver()
    if (::clipboardController.isInitialized) {
      clipboardController.release()
    }
    if (::feedbackManager.isInitialized) {
      feedbackManager.release()
    }
    activeComposeInputView?.disposeComposition()
    activeComposeInputView = null
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    store.clear()
    super.onDestroy()
  }

  private var activeComposeInputView: ComposeView? = null

  companion object {
    private const val MIN_RMS_UPDATE_INTERVAL_MS = 40L
    private val DefaultTranslatorUiState = TranslatorUiState()

    fun isSensitiveInputField(editorInfo: EditorInfo?): Boolean {
      return com.example.learning.privacy.PersonalLearningPrivacyGuard.isSensitiveInputField(editorInfo)
    }
  }
}
