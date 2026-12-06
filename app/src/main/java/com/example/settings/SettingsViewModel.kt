package com.example.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.example.BuildConfig
import com.example.theme.CustomBackgroundConfig
import com.example.theme.CustomBackgroundPreset
import com.example.theme.CustomKeyboardBackgroundManager
import com.example.theme.KeyboardThemePreset
import com.example.update.ApkInstallerHelper
import com.example.update.ApkSecurityVerifier
import com.example.update.GitHubReleaseInfo
import com.example.update.GitHubUpdateManager
import com.example.update.RateLimitException
import com.example.update.UpdateNotificationHelper
import com.example.update.UpdateUiState
import com.example.learning.engine.LanguageLearningStats
import com.example.learning.engine.ManagedApprovedCorrectionItem
import com.example.learning.engine.ManagedLearnedPhraseItem
import com.example.learning.engine.ManagedLearnedWordItem
import com.example.learning.engine.OfflineLearningEngine
import com.example.learning.engine.PersonalLearningConsentState
import com.example.learning.engine.PersonalLearningConsentStore
import com.example.learning.engine.PersonalLearningOverviewStats
import com.example.voice.VoiceRecognitionMode
import com.example.learning.backup.AutoBackupState
import com.example.learning.backup.BackupExportResult
import com.example.learning.backup.BackupImportMode
import com.example.learning.backup.BackupImportResult
import com.example.learning.backup.BackupOperationStatus
import com.example.learning.backup.DashboardAuthOutcome
import com.example.learning.backup.DashboardAuthResult
import com.example.learning.backup.PersonalLearningBackupSummary
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class ImeSystemStatus(
  val isEnabled: Boolean = false,
  val isSelected: Boolean = false,
)

@Immutable
data class PersonalLearningDashboardUiState(
  val isLoading: Boolean = false,
  val isPasswordConfigured: Boolean = false,
  val isUnlocked: Boolean = false,
  val authErrorMessage: String? = null,
  val failedAttemptCount: Int = 0,
  val remainingLockoutMs: Long = 0L,
  val autoBackupState: AutoBackupState = AutoBackupState(),
  val overview: PersonalLearningOverviewStats =
    PersonalLearningOverviewStats(
      totalWords = 0,
      totalPhrases = 0,
      totalApprovedCorrections = 0,
      statsByLanguage = emptyList(),
    ),
  val selectedLanguageFilter: String? = null,
  val searchQuery: String = "",
  val words: List<ManagedLearnedWordItem> = emptyList(),
  val phrases: List<ManagedLearnedPhraseItem> = emptyList(),
  val corrections: List<ManagedApprovedCorrectionItem> = emptyList(),
)

class SettingsViewModel(
  private val repository: KeyboardPreferencesRepository,
  private val updateManager: GitHubUpdateManager? = null,
  private val consentStore: PersonalLearningConsentStore? = null,
  private val learningEngine: OfflineLearningEngine? = null,
  internal var learningDispatcher: CoroutineDispatcher = Dispatchers.IO,
  internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {

  val userConfig: StateFlow<KeyboardUserConfig> = repository.config

  private val fallbackPersonalLearningConsent = MutableStateFlow(PersonalLearningConsentState())
  val personalLearningConsent: StateFlow<PersonalLearningConsentState> =
    consentStore?.state ?: fallbackPersonalLearningConsent.asStateFlow()

  private val _personalLearningDashboardState =
    MutableStateFlow(
      PersonalLearningDashboardUiState(
        isPasswordConfigured = learningEngine?.securityManager?.isPasswordConfigured() == true,
        isUnlocked = learningEngine?.securityManager?.isDashboardUnlocked() == true,
        autoBackupState = learningEngine?.autoBackupState?.value ?: AutoBackupState(),
      )
    )
  val personalLearningDashboardState: StateFlow<PersonalLearningDashboardUiState> =
    _personalLearningDashboardState.asStateFlow()

  private var dashboardLoadJob: Job? = null
  @Volatile private var dashboardLockGateAccessed: Boolean = false

  init {
    learningEngine?.let { engine ->
      viewModelScope.launch(learningDispatcher) {
        engine.autoBackupState.collect { abState ->
          _personalLearningDashboardState.value =
            _personalLearningDashboardState.value.copy(autoBackupState = abState)
        }
      }
      viewModelScope.launch(learningDispatcher) {
        runCatching { engine.recoverPendingAutomaticBackupIfNeeded() }
      }
    }
  }

  private val _imeStatus = MutableStateFlow(ImeSystemStatus())
  val imeStatus: StateFlow<ImeSystemStatus> = _imeStatus.asStateFlow()

  private val _updateState = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
  val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

  private var checkUpdateJob: Job? = null
  private var downloadJob: Job? = null

  internal var installedVersionCodeOverride: Int? = null
  internal var installedVersionNameOverride: String? = null

  private val effectiveInstalledVersionCode: Int
    get() = installedVersionCodeOverride ?: BuildConfig.VERSION_CODE

  private val effectiveInstalledVersionName: String
    get() = installedVersionNameOverride ?: BuildConfig.VERSION_NAME

  private fun syncUpdateNotification(state: UpdateUiState) {
    val ctx = updateManager?.appContext ?: return
    when (state) {
      is UpdateUiState.UpdateAvailable -> {
        UpdateNotificationHelper.notifyUpdateAvailableIfNeeded(ctx, state.releaseInfo)
      }
      is UpdateUiState.UpToDate -> {
        UpdateNotificationHelper.cancelUpdateNotification(ctx)
      }
      else -> Unit
    }
  }

  fun onNotificationPermissionResult(granted: Boolean) {
    if (granted) {
      syncUpdateNotification(_updateState.value)
    }
  }

  fun checkForUpdates(isAutomatic: Boolean = false) {
    val manager = updateManager ?: return
    if (
      _updateState.value is UpdateUiState.Checking ||
        _updateState.value is UpdateUiState.Downloading ||
        _updateState.value is UpdateUiState.ReadyToInstall
    ) {
      return
    }

    val currentCode = effectiveInstalledVersionCode
    val currentName = effectiveInstalledVersionName

    val existingAvailable = _updateState.value as? UpdateUiState.UpdateAvailable
    if (isAutomatic && existingAvailable != null) {
      val candidateRelease = manager.getCachedReleaseInfo() ?: existingAvailable.releaseInfo
      if (manager.isNewerThanCurrent(candidateRelease, currentCode, currentName)) {
        syncUpdateNotification(existingAvailable)
        return
      } else {
        val nextState =
          UpdateUiState.UpToDate(
            currentVersionName = currentName,
            currentVersionCode = currentCode,
          )
        _updateState.value = nextState
        syncUpdateNotification(nextState)
        return
      }
    }

    if (isAutomatic && !manager.shouldPerformAutomaticCheck()) {
      val cached = manager.getCachedReleaseInfo()
      if (cached != null && manager.isNewerThanCurrent(cached, currentCode, currentName)) {
        val nextState =
          UpdateUiState.UpdateAvailable(
            releaseInfo = cached,
            currentVersionName = currentName,
            currentVersionCode = currentCode,
          )
        _updateState.value = nextState
        syncUpdateNotification(nextState)
      } else if (
        _updateState.value is UpdateUiState.Idle ||
          _updateState.value is UpdateUiState.UpdateAvailable
      ) {
        val nextState =
          UpdateUiState.UpToDate(
            currentVersionName = currentName,
            currentVersionCode = currentCode,
          )
        _updateState.value = nextState
        syncUpdateNotification(nextState)
      }
      return
    }

    checkUpdateJob?.cancel()
    checkUpdateJob =
      viewModelScope.launch {
        _updateState.value = UpdateUiState.Checking
        val result = manager.checkForUpdates(forceRefresh = !isAutomatic)
        result.fold(
          onSuccess = { release ->
            if (release != null && manager.isNewerThanCurrent(release, currentCode, currentName)) {
              val nextState =
                UpdateUiState.UpdateAvailable(
                  releaseInfo = release,
                  currentVersionName = currentName,
                  currentVersionCode = currentCode,
                )
              _updateState.value = nextState
              syncUpdateNotification(nextState)
            } else {
              val nextState =
                UpdateUiState.UpToDate(
                  currentVersionName = currentName,
                  currentVersionCode = currentCode,
                )
              _updateState.value = nextState
              syncUpdateNotification(nextState)
            }
          },
          onFailure = { error ->
            if (error is RateLimitException) {
              val cached = manager.getCachedReleaseInfo()
              if (cached != null && manager.isNewerThanCurrent(cached, currentCode, currentName)) {
                val nextState =
                  UpdateUiState.UpdateAvailable(
                    releaseInfo = cached,
                    currentVersionName = currentName,
                    currentVersionCode = currentCode,
                  )
                _updateState.value = nextState
                syncUpdateNotification(nextState)
              } else if (isAutomatic) {
                val nextState =
                  UpdateUiState.UpToDate(
                    currentVersionName = currentName,
                    currentVersionCode = currentCode,
                  )
                _updateState.value = nextState
                syncUpdateNotification(nextState)
              } else {
                _updateState.value =
                  UpdateUiState.Error(
                    message =
                      error.message
                        ?: "GitHub API rate limit reached. Please wait a moment and try again.",
                    isNetworkError = false,
                    isRateLimited = true,
                    retryAfterMs = error.retryAfterMs,
                  )
              }
            } else {
              _updateState.value =
                UpdateUiState.Error(
                  message = error.localizedMessage ?: "Failed to check for updates",
                  isNetworkError = true,
                )
            }
          },
        )
      }
  }

  fun startDownload(context: Context, release: GitHubReleaseInfo) {
    val manager = updateManager ?: return
    if (_updateState.value is UpdateUiState.Downloading) return

    val resolvedUrl =
      manager.resolvePublicApkDownloadUrl(
        rawUrl = release.apkDownloadUrl,
        tagName = release.tagName,
        assetFileName = release.apkFileName,
      )
    val effectiveRelease = release.copy(apkDownloadUrl = resolvedUrl)
    val installedCode = effectiveInstalledVersionCode.toLong()

    downloadJob?.cancel()
    downloadJob =
      viewModelScope.launch {
        _updateState.value =
          UpdateUiState.Downloading(
            releaseInfo = effectiveRelease,
            progressPercent = 0,
            bytesDownloaded = 0L,
            totalBytes = effectiveRelease.apkSizeBytes,
          )

        val downloadResult =
          manager.downloadApk(
            downloadUrl = effectiveRelease.apkDownloadUrl,
            fileName = effectiveRelease.apkFileName,
            onProgress = { percent, downloaded, total ->
              _updateState.value =
                UpdateUiState.Downloading(
                  releaseInfo = effectiveRelease,
                  progressPercent = percent,
                  bytesDownloaded = downloaded,
                  totalBytes = total,
                )
            },
          )

        downloadResult.fold(
          onSuccess = { apkFile ->
            when (
              val verifyResult =
                ApkSecurityVerifier.verifyApk(
                  context = context,
                  apkFile = apkFile,
                  installedVersionCode = installedCode,
                )
            ) {
              is ApkSecurityVerifier.VerificationResult.Success -> {
                _updateState.value =
                  UpdateUiState.ReadyToInstall(
                    releaseInfo = effectiveRelease,
                    apkFilePath = apkFile.absolutePath,
                  )
              }
              is ApkSecurityVerifier.VerificationResult.Failure -> {
                runCatching { apkFile.delete() }
                _updateState.value =
                  UpdateUiState.Error(
                    message = "Verification failed: ${verifyResult.reason}",
                    isNetworkError = false,
                    fallbackMirrorUrl = GitHubUpdateManager.FALLBACK_GOFILE_MIRROR_URL,
                  )
              }
            }
          },
          onFailure = { error ->
            _updateState.value =
              UpdateUiState.Error(
                message = "Download failed: ${error.localizedMessage ?: "Unable to download APK"}",
                isNetworkError = true,
                fallbackMirrorUrl = GitHubUpdateManager.FALLBACK_GOFILE_MIRROR_URL,
              )
          },
        )
      }
  }

  fun installDownloadedApk(context: Context, apkFilePath: String): Result<Unit> {
    val file = File(apkFilePath)
    val result = ApkInstallerHelper.launchApkInstaller(context, file)
    result.onFailure { error ->
      _updateState.value =
        UpdateUiState.Error(
          message =
            "Installation failed: ${error.localizedMessage ?: "Could not launch package installer"}",
          isNetworkError = false,
          fallbackMirrorUrl = GitHubUpdateManager.FALLBACK_GOFILE_MIRROR_URL,
        )
    }
    return result
  }

  fun reportInstallError(message: String) {
    _updateState.value =
      UpdateUiState.Error(
        message = "Installation failed: $message",
        isNetworkError = false,
        fallbackMirrorUrl = GitHubUpdateManager.FALLBACK_GOFILE_MIRROR_URL,
      )
  }

  fun setCustomUpdateState(state: UpdateUiState) {
    _updateState.value = state
    syncUpdateNotification(state)
  }

  fun refreshImeStatus(context: Context) {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    val packageName = context.packageName
    val isEnabled = imm?.enabledInputMethodList?.any { it.packageName == packageName } ?: false

    val defaultIme =
      runCatching {
          Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }
        .getOrNull()
        .orEmpty()

    val isSelected = defaultIme.startsWith("$packageName/")
    _imeStatus.value = ImeSystemStatus(isEnabled = isEnabled, isSelected = isSelected)
  }

  fun openSystemInputMethodSettings(context: Context) {
    val intent =
      Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
    runCatching { context.startActivity(intent) }
  }

  fun showInputMethodPicker(context: Context) {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.showInputMethodPicker()
  }

  fun setPortraitHeightPercent(percent: Int) = repository.setPortraitHeightPercent(percent)

  fun setLandscapeHeightPercent(percent: Int) = repository.setLandscapeHeightPercent(percent)

  fun setThemePreset(preset: KeyboardThemePreset) = repository.setThemePreset(preset)

  fun setShowNumberRow(enabled: Boolean) = repository.setShowNumberRow(enabled)

  fun setShowToolbar(enabled: Boolean) = repository.setShowToolbar(enabled)

  fun setCutCopyPasteEnabled(enabled: Boolean) = repository.setCutCopyPasteEnabled(enabled)

  fun setHapticFeedback(enabled: Boolean) = repository.setHapticFeedback(enabled)

  fun setSoundOnKeypress(enabled: Boolean) = repository.setSoundOnKeypress(enabled)

  fun setAutoCapitalize(enabled: Boolean) = repository.setAutoCapitalize(enabled)

  fun setDoubleSpacePeriod(enabled: Boolean) = repository.setDoubleSpacePeriod(enabled)

  fun setSmartSuggestionsEnabled(enabled: Boolean) = repository.setSmartSuggestionsEnabled(enabled)

  fun setVoiceRecognitionMode(mode: VoiceRecognitionMode) =
    repository.setVoiceRecognitionMode(mode)

  fun setVoiceNoiseCancellation(enabled: Boolean) = repository.setVoiceNoiseCancellation(enabled)

  fun setVoiceEnhancement(enabled: Boolean) = repository.setVoiceEnhancement(enabled)

  fun setVoiceInputEnabled(enabled: Boolean) = repository.setVoiceInputEnabled(enabled)

  fun setVoiceAutoPunctuation(enabled: Boolean) = repository.setVoiceAutoPunctuation(enabled)

  fun setVoiceWaveformAndHaptics(enabled: Boolean) = repository.setVoiceWaveformAndHaptics(enabled)

  fun setRgbEnabled(enabled: Boolean) = repository.setRgbEnabled(enabled)

  fun setRgbKeyGlowEnabled(enabled: Boolean) = repository.setRgbKeyGlowEnabled(enabled)

  fun setRgbBrightnessPercent(percent: Int) = repository.setRgbBrightnessPercent(percent)

  fun setKeyPressEffectsEnabled(enabled: Boolean) = repository.setKeyPressEffectsEnabled(enabled)

  fun setKeyPressEffectStyle(style: com.example.theme.KeyPressEffectStyle) =
    repository.setKeyPressEffectStyle(style)

  fun setKeyPressEffectSpeedPercent(percent: Int) =
    repository.setKeyPressEffectSpeedPercent(percent)

  fun setKeyPressEffectIntensityPercent(percent: Int) =
    repository.setKeyPressEffectIntensityPercent(percent)

  fun setCustomBackgroundEnabled(enabled: Boolean) =
    repository.setCustomBackgroundEnabled(enabled)

  fun setCustomBackgroundPreset(presetId: String) =
    repository.setCustomBackgroundPreset(presetId)

  fun setCustomBackgroundImagePath(path: String?) =
    repository.setCustomBackgroundImagePath(path)

  fun setCustomBackgroundOpacity(percent: Int) =
    repository.setCustomBackgroundOpacity(percent)

  fun setCustomBackgroundBlur(percent: Int) =
    repository.setCustomBackgroundBlur(percent)

  fun setCustomBackgroundDarkOverlay(percent: Int) =
    repository.setCustomBackgroundDarkOverlay(percent)

  fun setCustomBackgroundBrightness(percent: Int) =
    repository.setCustomBackgroundBrightness(percent)

  fun setCustomBackgroundCropOffsets(horizontalPercent: Int, verticalPercent: Int) =
    repository.setCustomBackgroundCropOffsets(horizontalPercent, verticalPercent)

  fun resetCustomBackgroundToDefault() {
    CustomKeyboardBackgroundManager.clearCache()
    repository.resetCustomBackgroundToDefault()
  }

  fun importCustomBackgroundImage(context: Context, uri: Uri): Boolean {
    val savedPath = CustomKeyboardBackgroundManager.saveImportedImage(context, uri) ?: return false
    repository.setCustomBackgroundImagePath(savedPath)
    repository.setCustomBackgroundPreset(CustomBackgroundPreset.CUSTOM.id)
    repository.setCustomBackgroundEnabled(true)
    return true
  }

  /**
   * Imports, downsamples, and persists a gallery photo off the Main Thread so the Settings UI
   * remains completely responsive even on large 12MP–50MP photos.
   */
  fun importCustomBackgroundImageAsync(context: Context, uri: Uri) {
    val appCtx = context.applicationContext ?: context
    viewModelScope.launch {
      val savedPath =
        withContext(Dispatchers.IO) {
          CustomKeyboardBackgroundManager.saveImportedImage(appCtx, uri)
        } ?: return@launch
      repository.setCustomBackgroundImagePath(savedPath)
      repository.setCustomBackgroundPreset(CustomBackgroundPreset.CUSTOM.id)
      repository.setCustomBackgroundEnabled(true)
    }
  }

  fun setPersonalLearningEnabled(enabled: Boolean) {
    val store = consentStore
    if (store != null) {
      store.setLearningEnabled(enabled)
    } else {
      val current = fallbackPersonalLearningConsent.value
      fallbackPersonalLearningConsent.value =
        current.copy(
          isLearningEnabled = enabled,
          consentGrantedAtMs =
            if (enabled) {
              if (current.consentGrantedAtMs > 0L) current.consentGrantedAtMs else System.currentTimeMillis()
            } else {
              0L
            },
        )
    }
    refreshPersonalLearningDashboard()
  }

  fun refreshPersonalLearningConsent() {
    consentStore?.reloadIfUnlocked()
  }

  // =========================================================================
  // Phase 5–7 + Two Critical Fixes: Personal Learning Dashboard, Privacy Lock & Auto Backup
  // =========================================================================

  fun isPersonalLearningPasswordConfigured(): Boolean =
    learningEngine?.securityManager?.isPasswordConfigured() == true

  fun isPersonalLearningDashboardUnlocked(): Boolean {
    val engine = learningEngine ?: return false
    val unlocked = engine.securityManager.isDashboardUnlocked()
    if (!unlocked && _personalLearningDashboardState.value.isUnlocked) {
      applyLockedDashboardUiState()
    }
    return unlocked
  }

  /**
   * Configures the unified Personal Learning & Backup password for the first time and unlocks
   * the Personal Learning Dashboard session upon success.
   */
  fun setupPersonalLearningPassword(
    newPassword: CharArray,
    confirmPassword: CharArray = newPassword.copyOf(),
    onResult: (DashboardAuthOutcome) -> Unit = {},
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(newPassword, '\u0000')
      if (confirmPassword !== newPassword) java.util.Arrays.fill(confirmPassword, '\u0000')
      val err =
        DashboardAuthOutcome(
          result = DashboardAuthResult.STORAGE_ERROR,
          errorMessage = "Personal learning engine is not available.",
        )
      onResult(err)
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val outcome =
          engine.securityManager.configureSharedPassword(
            newPassword = newPassword,
            confirmPassword = confirmPassword,
            unlockSessionOnSuccess = true,
          )
        if (outcome.isSuccess) {
          loadPersonalLearningDashboardData()
        } else {
          applyLockedDashboardUiState(authErrorMessage = outcome.errorMessage)
        }
        withContext(mainDispatcher) {
          onResult(outcome)
        }
      }
  }

  /**
   * Unlocks the Personal Learning Dashboard using the shared Personal Learning & Backup password.
   */
  fun unlockPersonalLearningDashboard(
    password: CharArray,
    onResult: (DashboardAuthOutcome) -> Unit = {},
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      val err =
        DashboardAuthOutcome(
          result = DashboardAuthResult.STORAGE_ERROR,
          errorMessage = "Personal learning engine is not available.",
        )
      onResult(err)
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val outcome = engine.securityManager.unlockDashboard(password)
        if (outcome.isSuccess) {
          loadPersonalLearningDashboardData()
        } else {
          applyLockedDashboardUiState(
            authErrorMessage = outcome.errorMessage,
            failedAttemptsOverride = outcome.failedAttempts,
            remainingLockoutMsOverride = outcome.remainingLockoutMs,
          )
        }
        withContext(mainDispatcher) {
          onResult(outcome)
        }
      }
  }

  /**
   * Immediately locks the Personal Learning Dashboard and wipes all visible learned words,
   * phrases, corrections, and statistics from UI state.
   */
  fun lockPersonalLearningDashboard() {
    dashboardLockGateAccessed = true
    dashboardLoadJob?.cancel()
    learningEngine?.securityManager?.lockDashboard()
    applyLockedDashboardUiState(authErrorMessage = null)
  }

  /**
   * Records user interaction on the unlocked Personal Learning Dashboard to extend the session
   * inactivity timer, or locks immediately if the timeout has already expired.
   */
  fun onPersonalLearningDashboardInteraction() {
    val engine = learningEngine ?: return
    engine.securityManager.recordDashboardInteraction()
    if (!engine.securityManager.isDashboardUnlocked()) {
      applyLockedDashboardUiState(authErrorMessage = "Session timed out due to inactivity.")
    }
  }

  /**
   * Checks whether the Dashboard session inactivity timeout has elapsed and enforces the lock.
   * Returns `true` if still unlocked, or `false` if locked.
   */
  fun checkAndEnforceDashboardInactivityTimeout(): Boolean {
    val engine = learningEngine ?: return false
    val stillUnlocked = engine.securityManager.isDashboardUnlocked()
    if (!stillUnlocked && _personalLearningDashboardState.value.isUnlocked) {
      applyLockedDashboardUiState(authErrorMessage = "Session timed out due to inactivity.")
    }
    return stillUnlocked
  }

  /**
   * Refreshes the real-time cooldown lockout status (`failedAttemptCount`, `remainingLockoutMs`)
   * while the Personal Learning Dashboard is locked. When the 30-second cooldown reaches `0`,
   * automatically resets `failedAttemptCount` to `0` and clears the lockout error message so the
   * user can immediately try again.
   */
  fun refreshDashboardLockoutStatus(): Long {
    val engine = learningEngine ?: return 0L
    if (engine.securityManager.isDashboardUnlocked()) return 0L
    val current = _personalLearningDashboardState.value
    val (failedCount, remainingLockout) = engine.securityManager.getAuthLockoutStatus()
    val updatedError =
      if (remainingLockout > 0L) {
        val remainingSec = ((remainingLockout + 999L) / 1000L).coerceAtLeast(1L)
        "Too many incorrect password attempts. Try again in $remainingSec seconds."
      } else if (current.remainingLockoutMs > 0L && remainingLockout == 0L) {
        null
      } else {
        current.authErrorMessage
      }
    if (
      current.failedAttemptCount != failedCount ||
        current.remainingLockoutMs != remainingLockout ||
        current.authErrorMessage != updatedError
    ) {
      _personalLearningDashboardState.value =
        current.copy(
          isPasswordConfigured = engine.securityManager.isPasswordConfigured(),
          isUnlocked = false,
          failedAttemptCount = failedCount,
          remainingLockoutMs = remainingLockout,
          authErrorMessage = updatedError,
        )
    }
    return remainingLockout
  }

  /**
   * Configures One-Time Setup for Continuous Automatic Encrypted Backup inside [folderUri] using
   * the unified Personal Learning & Backup [password].
   */
  fun setupOneTimeAutomaticBackup(
    folderUri: Uri,
    password: CharArray,
    confirmPassword: CharArray = password.copyOf(),
    onResult: (BackupExportResult) -> Unit = {},
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      if (confirmPassword !== password) java.util.Arrays.fill(confirmPassword, '\u0000')
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result =
          engine.setupOneTimeAutomaticBackup(
            folderUri = folderUri,
            password = password,
            confirmPassword = confirmPassword,
          )
        if (engine.securityManager.isDashboardUnlocked()) {
          loadPersonalLearningDashboardData()
        } else {
          applyLockedDashboardUiState(authErrorMessage = result.errorMessage)
        }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  /**
   * Configures or changes the Continuous Automatic Encrypted Backup folder directly from an
   * ALREADY-UNLOCKED Personal Learning Dashboard session without prompting for a password again.
   */
  fun setupOneTimeAutomaticBackupForUnlockedSession(
    folderUri: Uri,
    onResult: (BackupExportResult) -> Unit = {},
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result = engine.setupOneTimeAutomaticBackupForUnlockedSession(folderUri = folderUri)
        if (engine.securityManager.isDashboardUnlocked()) {
          loadPersonalLearningDashboardData()
        } else {
          applyLockedDashboardUiState(authErrorMessage = result.errorMessage)
        }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  /**
   * Immediately flushes any pending Stage B automatic backup update to the configured folder.
   */
  fun syncAutomaticBackupNow(onResult: (BackupExportResult) -> Unit = {}) {
    val engine = learningEngine ?: run {
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Personal Learning Dashboard is locked.",
        )
      )
      return
    }
    viewModelScope.launch(learningDispatcher) {
      val res = engine.flushPendingAutomaticBackupNow(forceEvenIfSynced = true)
      withContext(mainDispatcher) {
        onResult(res)
      }
    }
  }

  private fun requireDashboardUnlockedForManagementAction(): Boolean {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: return false
    val unlocked = engine.securityManager.isDashboardUnlocked()
    if (!unlocked) {
      applyLockedDashboardUiState()
    } else {
      engine.securityManager.recordDashboardInteraction()
    }
    return unlocked
  }

  private fun shouldBlockBackupActionWhenLocked(): Boolean {
    val engine = learningEngine ?: return false
    if (engine.securityManager.isDashboardUnlocked()) {
      engine.securityManager.recordDashboardInteraction()
      return false
    }
    return engine.securityManager.isPasswordConfigured() || dashboardLockGateAccessed
  }

  private fun applyLockedDashboardUiState(
    authErrorMessage: String? = _personalLearningDashboardState.value.authErrorMessage,
    failedAttemptsOverride: Int? = null,
    remainingLockoutMsOverride: Long? = null,
  ) {
    val engine = learningEngine
    val (failedCount, remainingLockout) =
      engine?.securityManager?.getAuthLockoutStatus() ?: (0 to 0L)
    _personalLearningDashboardState.value =
      PersonalLearningDashboardUiState(
        isLoading = false,
        isPasswordConfigured = engine?.securityManager?.isPasswordConfigured() == true,
        isUnlocked = false,
        authErrorMessage = authErrorMessage,
        failedAttemptCount = failedAttemptsOverride ?: failedCount,
        remainingLockoutMs = remainingLockoutMsOverride ?: remainingLockout,
        autoBackupState = engine?.autoBackupState?.value ?: AutoBackupState(),
        overview =
          PersonalLearningOverviewStats(
            totalWords = 0,
            totalPhrases = 0,
            totalApprovedCorrections = 0,
            statsByLanguage = emptyList(),
          ),
        selectedLanguageFilter = null,
        searchQuery = "",
        words = emptyList(),
        phrases = emptyList(),
        corrections = emptyList(),
      )
  }

  fun refreshPersonalLearningDashboard() {
    dashboardLockGateAccessed = true
    if (learningEngine == null) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        loadPersonalLearningDashboardData()
      }
  }

  fun setPersonalLearningLanguageFilter(languageId: String?) {
    if (!requireDashboardUnlockedForManagementAction()) return
    if (_personalLearningDashboardState.value.selectedLanguageFilter == languageId) return
    _personalLearningDashboardState.value =
      _personalLearningDashboardState.value.copy(selectedLanguageFilter = languageId)
    refreshPersonalLearningDashboard()
  }

  fun setPersonalLearningSearchQuery(query: String) {
    if (!requireDashboardUnlockedForManagementAction()) return
    if (_personalLearningDashboardState.value.searchQuery == query) return
    _personalLearningDashboardState.value =
      _personalLearningDashboardState.value.copy(searchQuery = query)
    refreshPersonalLearningDashboard()
  }

  fun forgetLearnedWord(id: Long) {
    val engine = learningEngine ?: return
    if (!requireDashboardUnlockedForManagementAction()) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        engine.forgetLearnedWord(id)
        com.example.suggestion.SmartSuggestionEngine.clearCache()
        loadPersonalLearningDashboardData()
      }
  }

  fun forgetLearnedPhrase(id: Long) {
    val engine = learningEngine ?: return
    if (!requireDashboardUnlockedForManagementAction()) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        engine.forgetLearnedPhrase(id)
        com.example.suggestion.SmartSuggestionEngine.clearCache()
        loadPersonalLearningDashboardData()
      }
  }

  fun removeApprovedCorrection(id: Long) {
    val engine = learningEngine ?: return
    if (!requireDashboardUnlockedForManagementAction()) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        engine.removeApprovedCorrection(id)
        com.example.suggestion.SmartSuggestionEngine.clearCache()
        loadPersonalLearningDashboardData()
      }
  }

  fun clearLanguagePersonalLearningData(languageId: String) {
    val engine = learningEngine ?: return
    if (!requireDashboardUnlockedForManagementAction()) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        engine.clearLanguageData(languageId)
        com.example.suggestion.SmartSuggestionEngine.clearCache()
        loadPersonalLearningDashboardData()
      }
  }

  fun clearAllPersonalLearningData() {
    val engine = learningEngine ?: return
    if (!requireDashboardUnlockedForManagementAction()) return
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        engine.clearAllPersonalData(wipeVaultFiles = false)
        com.example.suggestion.SmartSuggestionEngine.clearCache()
        loadPersonalLearningDashboardData()
      }
  }

  /**
   * Exports Personal Learning data directly to [outputStream] using the authenticated session's
   * unified backup key material without prompting the user for their password again.
   */
  fun exportPersonalLearningBackupWithSessionKey(
    outputStream: OutputStream,
    cleanupIncompleteOutput: () -> Boolean = { false },
    onResult: (BackupExportResult) -> Unit,
  ) {
    exportPersonalLearningBackupWithSessionKey(
      outputStreamProvider = { outputStream },
      cleanupIncompleteOutput = cleanupIncompleteOutput,
      onResult = onResult,
    )
  }

  /**
   * Exports Personal Learning data directly to [outputStreamProvider] using the authenticated
   * session's unified backup key material without prompting for the password again.
   */
  fun exportPersonalLearningBackupWithSessionKey(
    outputStreamProvider: () -> OutputStream?,
    cleanupIncompleteOutput: () -> Boolean = { false },
    onResult: (BackupExportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      try {
        outputStreamProvider()?.close()
      } catch (_: Exception) {
      }
      runCatching { cleanupIncompleteOutput() }
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    viewModelScope.launch(learningDispatcher) {
      var openedStream: OutputStream? = null
      var writeCompleted = false
      val result: BackupExportResult =
        try {
          val encryptedBytes = engine.exportEncryptedBackupWithSessionKey()
          val overview = engine.getOverviewStats()

          val stream = outputStreamProvider()
          if (stream == null) {
            val cleaned = runCatching { cleanupIncompleteOutput() }.getOrDefault(false)
            BackupExportResult(
              status = BackupOperationStatus.STORAGE_UNAVAILABLE,
              errorMessage = "Cannot open destination file for writing.",
              incompleteFileCleanedUp = cleaned,
            )
          } else {
            openedStream = stream
            stream.use { out ->
              out.write(encryptedBytes)
              out.flush()
            }
            writeCompleted = true
            BackupExportResult(
              status = BackupOperationStatus.SUCCESS,
              totalWords = overview.totalWords,
              totalPhrases = overview.totalPhrases,
              totalCorrections = overview.totalApprovedCorrections,
              byteCount = encryptedBytes.size.toLong(),
              incompleteFileCleanedUp = false,
            )
          }
        } catch (e: kotlinx.coroutines.CancellationException) {
          if (!writeCompleted) {
            runCatching { openedStream?.close() }
            runCatching { cleanupIncompleteOutput() }
          }
          throw e
        } catch (e: Exception) {
          runCatching { openedStream?.close() }
          val cleaned =
            if (!writeCompleted) {
              runCatching { cleanupIncompleteOutput() }.getOrDefault(false)
            } else {
              false
            }
          val baseMsg = e.message ?: "Failed to export backup."
          val fullMsg =
            if (!writeCompleted && !cleaned) {
              "$baseMsg (Incomplete output file could not be automatically deleted.)"
            } else {
              baseMsg
            }
          BackupExportResult(
            status = BackupOperationStatus.STORAGE_UNAVAILABLE,
            errorMessage = fullMsg,
            incompleteFileCleanedUp = cleaned,
          )
        }
      withContext(mainDispatcher) {
        onResult(result)
      }
    }
  }

  /**
   * Exports Personal Learning data directly to [destinationUri] using the authenticated session's
   * unified backup key material without prompting for the password again.
   */
  fun exportPersonalLearningBackupWithSessionKey(
    context: Context,
    destinationUri: Uri,
    onResult: (BackupExportResult) -> Unit,
  ) {
    val appContext = context.applicationContext ?: context
    exportPersonalLearningBackupWithSessionKey(
      outputStreamProvider = {
        runCatching { appContext.contentResolver.openOutputStream(destinationUri, "wt") }
          .recoverCatching { appContext.contentResolver.openOutputStream(destinationUri) }
          .getOrNull()
      },
      cleanupIncompleteOutput = {
        deleteIncompleteSafDocument(appContext, destinationUri)
      },
      onResult = onResult,
    )
  }

  fun exportPersonalLearningBackup(
    password: CharArray,
    outputStream: OutputStream,
    cleanupIncompleteOutput: () -> Boolean = { false },
    onResult: (BackupExportResult) -> Unit,
  ) {
    exportPersonalLearningBackup(
      password = password,
      outputStreamProvider = { outputStream },
      cleanupIncompleteOutput = cleanupIncompleteOutput,
      onResult = onResult,
    )
  }

  fun exportPersonalLearningBackup(
    password: CharArray,
    outputStreamProvider: () -> OutputStream?,
    cleanupIncompleteOutput: () -> Boolean = { false },
    onResult: (BackupExportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      try {
        outputStreamProvider()?.close()
      } catch (_: Exception) {
      }
      runCatching { cleanupIncompleteOutput() }
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (shouldBlockBackupActionWhenLocked()) {
      java.util.Arrays.fill(password, '\u0000')
      applyLockedDashboardUiState()
      onResult(
        BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    viewModelScope.launch(learningDispatcher) {
      var openedStream: OutputStream? = null
      var writeCompleted = false
      val result: BackupExportResult =
        try {
          // 1. Collect learning data, serialize, and encrypt completely in memory BEFORE opening SAF stream
          val encryptedBytes =
            if (password.isEmpty() && engine.securityManager.isDashboardUnlocked()) {
              engine.exportEncryptedBackupWithSessionKey()
            } else {
              engine.exportEncryptedBackup(password)
            }
          val overview = engine.getOverviewStats()

          // 2. Open SAF stream and write encrypted container
          val stream = outputStreamProvider()
          if (stream == null) {
            val cleaned = runCatching { cleanupIncompleteOutput() }.getOrDefault(false)
            BackupExportResult(
              status = BackupOperationStatus.STORAGE_UNAVAILABLE,
              errorMessage = "Cannot open destination file for writing.",
              incompleteFileCleanedUp = cleaned,
            )
          } else {
            openedStream = stream
            stream.use { out ->
              out.write(encryptedBytes)
              out.flush()
            }
            writeCompleted = true
            BackupExportResult(
              status = BackupOperationStatus.SUCCESS,
              totalWords = overview.totalWords,
              totalPhrases = overview.totalPhrases,
              totalCorrections = overview.totalApprovedCorrections,
              byteCount = encryptedBytes.size.toLong(),
              incompleteFileCleanedUp = false,
            )
          }
        } catch (e: kotlinx.coroutines.CancellationException) {
          if (!writeCompleted) {
            runCatching { openedStream?.close() }
            runCatching { cleanupIncompleteOutput() }
          }
          throw e
        } catch (e: Exception) {
          runCatching { openedStream?.close() }
          val cleaned =
            if (!writeCompleted) {
              runCatching { cleanupIncompleteOutput() }.getOrDefault(false)
            } else {
              false
            }
          val baseMsg = e.message ?: "Failed to export backup."
          val fullMsg =
            if (!writeCompleted && !cleaned) {
              "$baseMsg (Incomplete output file could not be automatically deleted.)"
            } else {
              baseMsg
            }
          BackupExportResult(
            status = BackupOperationStatus.STORAGE_UNAVAILABLE,
            errorMessage = fullMsg,
            incompleteFileCleanedUp = cleaned,
          )
        } finally {
          java.util.Arrays.fill(password, '\u0000')
        }
      withContext(mainDispatcher) {
        onResult(result)
      }
    }
  }

  /**
   * Inspects a backup file using the authenticated session's backup key material without prompting
   * for a second password.
   */
  fun inspectBackupFileWithSessionKey(
    inputStream: InputStream,
    knownFileSize: Long = -1L,
    onResult: (Result<PersonalLearningBackupSummary>) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      runCatching { inputStream.close() }
      onResult(Result.failure(IllegalStateException("Personal learning engine is not available.")))
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      runCatching { inputStream.close() }
      onResult(Result.failure(IllegalStateException("Personal Learning Dashboard is locked.")))
      return
    }
    viewModelScope.launch(learningDispatcher) {
      val result: Result<PersonalLearningBackupSummary> =
        try {
          val encryptedBytes =
            com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
              inputStream = inputStream,
              knownFileSize = knownFileSize,
            )
          val summary = engine.inspectEncryptedBackupWithSessionKey(encryptedBytes)
          Result.success(summary)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          Result.failure(e)
        }
      withContext(mainDispatcher) {
        onResult(result)
      }
    }
  }

  /**
   * Inspects a backup file from [sourceUri] using the authenticated session's backup key material
   * without prompting for a second password.
   */
  fun inspectBackupFileWithSessionKey(
    context: Context,
    sourceUri: Uri,
    onResult: (PersonalLearningBackupSummary?, BackupOperationStatus, String?) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      onResult(
        null,
        BackupOperationStatus.STORAGE_UNAVAILABLE,
        "Personal learning engine is not available.",
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      onResult(
        null,
        BackupOperationStatus.INVALID_PASSWORD,
        "Personal Learning Dashboard is locked. Please unlock with your password first.",
      )
      return
    }
    val appContext = context.applicationContext ?: context
    viewModelScope.launch(learningDispatcher) {
      var summaryResult: PersonalLearningBackupSummary? = null
      var statusResult: BackupOperationStatus = BackupOperationStatus.CORRUPTED_FILE
      var errorResult: String? = null

      try {
        val knownSize = querySafFileSize(appContext, sourceUri)
        if (knownSize > com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES) {
          throw com.example.learning.backup.BackupCryptoException.FileTooLarge(
            byteCount = knownSize,
            maxBytes = com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES,
            message = "Backup file size ($knownSize bytes) exceeds maximum allowed limit (${com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES} bytes).",
          )
        }
        val stream =
          runCatching { appContext.contentResolver.openInputStream(sourceUri) }.getOrNull()
        if (stream == null) {
          statusResult = BackupOperationStatus.STORAGE_UNAVAILABLE
          errorResult = "Cannot open source file for reading."
        } else {
          val encryptedBytes =
            com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
              inputStream = stream,
              knownFileSize = knownSize,
            )
          summaryResult = engine.inspectEncryptedBackupWithSessionKey(encryptedBytes)
          statusResult = BackupOperationStatus.SUCCESS
          errorResult = null
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (err: Exception) {
        statusResult = mapBackupCryptoExceptionToStatus(err)
        errorResult = err.message ?: "Failed to inspect backup."
      }

      withContext(mainDispatcher) {
        onResult(summaryResult, statusResult, errorResult)
      }
    }
  }

  /**
   * Restores Personal Learning data from [inputStream] using the authenticated session's backup
   * key material without prompting for a second password.
   */
  fun importPersonalLearningBackupWithSessionKey(
    inputStream: InputStream,
    mode: BackupImportMode,
    knownFileSize: Long = -1L,
    onResult: (BackupImportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      runCatching { inputStream.close() }
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      runCatching { inputStream.close() }
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          mode = mode,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val encryptedBytes =
              com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                inputStream = inputStream,
                knownFileSize = knownFileSize,
              )
            val importRes = engine.importEncryptedBackupWithSessionKey(encryptedBytes, mode)
            if (importRes.isSuccess) {
              com.example.suggestion.SmartSuggestionEngine.clearCache()
              loadPersonalLearningDashboardData()
            }
            importRes
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (err: Exception) {
            BackupImportResult(
              status = mapBackupCryptoExceptionToStatus(err),
              mode = mode,
              errorMessage = err.message ?: "Failed to import backup.",
            )
          }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  /**
   * Restores Personal Learning data from [sourceUri] using the authenticated session's backup
   * key material without prompting for a second password.
   */
  fun importPersonalLearningBackupWithSessionKey(
    context: Context,
    sourceUri: Uri,
    mode: BackupImportMode,
    onResult: (BackupImportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (!requireDashboardUnlockedForManagementAction()) {
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          mode = mode,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    val appContext = context.applicationContext ?: context
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val knownSize = querySafFileSize(appContext, sourceUri)
            if (knownSize > com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES) {
              throw com.example.learning.backup.BackupCryptoException.FileTooLarge(
                byteCount = knownSize,
                maxBytes = com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES,
                message = "Backup file size ($knownSize bytes) exceeds maximum allowed limit (${com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES} bytes).",
              )
            }
            val stream =
              runCatching { appContext.contentResolver.openInputStream(sourceUri) }.getOrNull()
            if (stream == null) {
              BackupImportResult(
                status = BackupOperationStatus.STORAGE_UNAVAILABLE,
                mode = mode,
                errorMessage = "Cannot open source file for reading.",
              )
            } else {
              val encryptedBytes =
                com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                  inputStream = stream,
                  knownFileSize = knownSize,
                )
              val importRes = engine.importEncryptedBackupWithSessionKey(encryptedBytes, mode)
              if (importRes.isSuccess) {
                com.example.suggestion.SmartSuggestionEngine.clearCache()
                loadPersonalLearningDashboardData()
              }
              importRes
            }
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (err: Exception) {
            BackupImportResult(
              status = mapBackupCryptoExceptionToStatus(err),
              mode = mode,
              errorMessage = err.message ?: "Failed to import backup.",
            )
          }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  /**
   * First-Time Restore on a New Device (via [InputStream]):
   * Authenticates and decrypts the backup using [backupPassword], restores the data using [mode],
   * and establishes [backupPassword] as the unified Personal Learning & Backup password, unlocking
   * the Dashboard in a single step without showing two password dialogs.
   *
   * If [backupPassword] is wrong or the backup is corrupted, leaves existing data and password state untouched.
   */
  fun firstTimeRestoreAndSetupUnifiedPassword(
    inputStream: InputStream,
    backupPassword: CharArray,
    mode: BackupImportMode = BackupImportMode.MERGE,
    knownFileSize: Long = -1L,
    onResult: (BackupImportResult) -> Unit,
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(backupPassword, '\u0000')
      runCatching { inputStream.close() }
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val encryptedBytes =
              com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                inputStream = inputStream,
                knownFileSize = knownFileSize,
              )
            val restoreRes =
              engine.firstTimeRestoreAndSetupUnifiedPassword(
                encryptedBytes = encryptedBytes,
                backupPassword = backupPassword,
                mode = mode,
              )
            if (restoreRes.isSuccess) {
              com.example.suggestion.SmartSuggestionEngine.clearCache()
              loadPersonalLearningDashboardData()
            } else {
              applyLockedDashboardUiState(authErrorMessage = restoreRes.errorMessage)
            }
            restoreRes
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (err: Exception) {
            val errRes =
              BackupImportResult(
                status = mapBackupCryptoExceptionToStatus(err),
                mode = mode,
                errorMessage = err.message ?: "Failed to restore backup.",
              )
            applyLockedDashboardUiState(authErrorMessage = errRes.errorMessage)
            errRes
          } finally {
            java.util.Arrays.fill(backupPassword, '\u0000')
          }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  /**
   * First-Time Restore on a New Device (via [sourceUri]):
   * Authenticates and decrypts the backup using [backupPassword], restores the data using [mode],
   * and establishes [backupPassword] as the unified Personal Learning & Backup password, unlocking
   * the Dashboard in a single step without showing two password dialogs.
   */
  fun firstTimeRestoreAndSetupUnifiedPassword(
    context: Context,
    sourceUri: Uri,
    backupPassword: CharArray,
    mode: BackupImportMode = BackupImportMode.MERGE,
    onResult: (BackupImportResult) -> Unit,
  ) {
    dashboardLockGateAccessed = true
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(backupPassword, '\u0000')
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    val appContext = context.applicationContext ?: context
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val knownSize = querySafFileSize(appContext, sourceUri)
            if (knownSize > com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES) {
              throw com.example.learning.backup.BackupCryptoException.FileTooLarge(
                byteCount = knownSize,
                maxBytes = com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES,
                message = "Backup file size ($knownSize bytes) exceeds maximum allowed limit (${com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES} bytes).",
              )
            }
            val stream =
              runCatching { appContext.contentResolver.openInputStream(sourceUri) }.getOrNull()
            if (stream == null) {
              val errRes =
                BackupImportResult(
                  status = BackupOperationStatus.STORAGE_UNAVAILABLE,
                  mode = mode,
                  errorMessage = "Cannot open source file for reading.",
                )
              applyLockedDashboardUiState(authErrorMessage = errRes.errorMessage)
              errRes
            } else {
              val encryptedBytes =
                com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                  inputStream = stream,
                  knownFileSize = knownSize,
                )
              val restoreRes =
                engine.firstTimeRestoreAndSetupUnifiedPassword(
                  encryptedBytes = encryptedBytes,
                  backupPassword = backupPassword,
                  mode = mode,
                )
              if (restoreRes.isSuccess) {
                com.example.suggestion.SmartSuggestionEngine.clearCache()
                loadPersonalLearningDashboardData()
              } else {
                applyLockedDashboardUiState(authErrorMessage = restoreRes.errorMessage)
              }
              restoreRes
            }
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (err: Exception) {
            val errRes =
              BackupImportResult(
                status = mapBackupCryptoExceptionToStatus(err),
                mode = mode,
                errorMessage = err.message ?: "Failed to restore backup.",
              )
            applyLockedDashboardUiState(authErrorMessage = errRes.errorMessage)
            errRes
          } finally {
            java.util.Arrays.fill(backupPassword, '\u0000')
          }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  fun inspectBackupFile(
    inputStream: InputStream,
    password: CharArray,
    knownFileSize: Long = -1L,
    onResult: (Result<PersonalLearningBackupSummary>) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      runCatching { inputStream.close() }
      onResult(Result.failure(IllegalStateException("Personal learning engine is not available.")))
      return
    }
    if (shouldBlockBackupActionWhenLocked()) {
      java.util.Arrays.fill(password, '\u0000')
      runCatching { inputStream.close() }
      applyLockedDashboardUiState()
      onResult(Result.failure(IllegalStateException("Personal Learning Dashboard is locked.")))
      return
    }
    viewModelScope.launch(learningDispatcher) {
      val result: Result<PersonalLearningBackupSummary> =
        try {
          val encryptedBytes =
            com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
              inputStream = inputStream,
              knownFileSize = knownFileSize,
            )
          val summary =
            if (password.isEmpty() && engine.securityManager.isDashboardUnlocked()) {
              engine.inspectEncryptedBackupWithSessionKey(encryptedBytes)
            } else {
              engine.inspectEncryptedBackup(encryptedBytes, password)
            }
          Result.success(summary)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          Result.failure(e)
        } finally {
          java.util.Arrays.fill(password, '\u0000')
        }
      withContext(mainDispatcher) {
        onResult(result)
      }
    }
  }

  fun importPersonalLearningBackup(
    inputStream: InputStream,
    password: CharArray,
    mode: BackupImportMode,
    knownFileSize: Long = -1L,
    onResult: (BackupImportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      runCatching { inputStream.close() }
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (shouldBlockBackupActionWhenLocked()) {
      java.util.Arrays.fill(password, '\u0000')
      runCatching { inputStream.close() }
      applyLockedDashboardUiState()
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          mode = mode,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val encryptedBytes =
              com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                inputStream = inputStream,
                knownFileSize = knownFileSize,
              )
            val importRes =
              if (password.isEmpty() && engine.securityManager.isDashboardUnlocked()) {
                engine.importEncryptedBackupWithSessionKey(encryptedBytes, mode)
              } else {
                engine.importEncryptedBackup(encryptedBytes, password, mode)
              }
            if (importRes.isSuccess) {
              com.example.suggestion.SmartSuggestionEngine.clearCache()
              loadPersonalLearningDashboardData()
            }
            importRes
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (e: com.example.learning.backup.BackupCryptoException.FileTooLarge) {
            BackupImportResult(
              status = BackupOperationStatus.FILE_TOO_LARGE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: com.example.learning.backup.BackupCryptoException.InvalidMagicOrFormat) {
            BackupImportResult(
              status = BackupOperationStatus.CORRUPTED_FILE,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: com.example.learning.backup.BackupCryptoException.UnsupportedVersion) {
            BackupImportResult(
              status = BackupOperationStatus.UNSUPPORTED_VERSION,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: com.example.learning.backup.BackupCryptoException.InvalidPasswordOrCorrupted) {
            BackupImportResult(
              status = BackupOperationStatus.INVALID_PASSWORD,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: com.example.learning.backup.BackupCryptoException.ValidationError) {
            BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: com.example.learning.backup.BackupCryptoException.SerializationError) {
            BackupImportResult(
              status = BackupOperationStatus.INVALID_DATA,
              mode = mode,
              errorMessage = e.message,
            )
          } catch (e: Exception) {
            BackupImportResult(
              status = BackupOperationStatus.STORAGE_UNAVAILABLE,
              mode = mode,
              errorMessage = e.message ?: "Failed to import backup.",
            )
          } finally {
            java.util.Arrays.fill(password, '\u0000')
          }
        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  fun exportPersonalLearningBackup(
    context: Context,
    destinationUri: Uri,
    password: CharArray,
    onResult: (BackupExportResult) -> Unit,
  ) {
    val appContext = context.applicationContext ?: context
    exportPersonalLearningBackup(
      password = password,
      outputStreamProvider = {
        runCatching { appContext.contentResolver.openOutputStream(destinationUri, "wt") }
          .recoverCatching { appContext.contentResolver.openOutputStream(destinationUri) }
          .getOrNull()
      },
      cleanupIncompleteOutput = {
        deleteIncompleteSafDocument(appContext, destinationUri)
      },
      onResult = onResult,
    )
  }

  fun exportPersonalLearningBackup(
    context: Context,
    destinationUri: Uri,
    password: CharSequence,
    onResult: (BackupExportResult) -> Unit,
  ) {
    exportPersonalLearningBackup(
      context = context,
      destinationUri = destinationUri,
      password = charSequenceToCharArray(password),
      onResult = onResult,
    )
  }

  fun inspectBackupFile(
    context: Context,
    sourceUri: Uri,
    password: CharArray,
    onResult: (PersonalLearningBackupSummary?, BackupOperationStatus, String?) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      onResult(
        null,
        BackupOperationStatus.STORAGE_UNAVAILABLE,
        "Personal learning engine is not available.",
      )
      return
    }
    if (shouldBlockBackupActionWhenLocked()) {
      java.util.Arrays.fill(password, '\u0000')
      applyLockedDashboardUiState()
      onResult(
        null,
        BackupOperationStatus.INVALID_PASSWORD,
        "Personal Learning Dashboard is locked. Please unlock with your password first.",
      )
      return
    }
    val appContext = context.applicationContext ?: context
    viewModelScope.launch(learningDispatcher) {
      var summaryResult: PersonalLearningBackupSummary? = null
      var statusResult: BackupOperationStatus = BackupOperationStatus.CORRUPTED_FILE
      var errorResult: String? = null

      try {
        val knownSize = querySafFileSize(appContext, sourceUri)
        if (knownSize > com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES) {
          throw com.example.learning.backup.BackupCryptoException.FileTooLarge(
            byteCount = knownSize,
            maxBytes = com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES,
            message = "Backup file size ($knownSize bytes) exceeds maximum allowed limit (${com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES} bytes).",
          )
        }
        val stream =
          runCatching { appContext.contentResolver.openInputStream(sourceUri) }.getOrNull()
        if (stream == null) {
          statusResult = BackupOperationStatus.STORAGE_UNAVAILABLE
          errorResult = "Cannot open source file for reading."
        } else {
          val encryptedBytes =
            com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
              inputStream = stream,
              knownFileSize = knownSize,
            )
          summaryResult =
            if (password.isEmpty() && engine.securityManager.isDashboardUnlocked()) {
              engine.inspectEncryptedBackupWithSessionKey(encryptedBytes)
            } else {
              engine.inspectEncryptedBackup(encryptedBytes, password)
            }
          statusResult = BackupOperationStatus.SUCCESS
          errorResult = null
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (err: Exception) {
        statusResult = mapBackupCryptoExceptionToStatus(err)
        errorResult = err.message ?: "Failed to inspect backup."
      } finally {
        java.util.Arrays.fill(password, '\u0000')
      }

      withContext(mainDispatcher) {
        onResult(summaryResult, statusResult, errorResult)
      }
    }
  }

  fun inspectBackupFile(
    context: Context,
    sourceUri: Uri,
    password: CharSequence,
    onResult: (PersonalLearningBackupSummary?, BackupOperationStatus, String?) -> Unit,
  ) {
    inspectBackupFile(
      context = context,
      sourceUri = sourceUri,
      password = charSequenceToCharArray(password),
      onResult = onResult,
    )
  }

  fun importPersonalLearningBackup(
    context: Context,
    sourceUri: Uri,
    password: CharArray,
    mode: BackupImportMode,
    onResult: (BackupImportResult) -> Unit,
  ) {
    val engine = learningEngine ?: run {
      java.util.Arrays.fill(password, '\u0000')
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          mode = mode,
          errorMessage = "Personal learning engine is not available.",
        )
      )
      return
    }
    if (shouldBlockBackupActionWhenLocked()) {
      java.util.Arrays.fill(password, '\u0000')
      applyLockedDashboardUiState()
      onResult(
        BackupImportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          mode = mode,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      )
      return
    }
    val appContext = context.applicationContext ?: context
    dashboardLoadJob?.cancel()
    dashboardLoadJob =
      viewModelScope.launch(learningDispatcher) {
        val result: BackupImportResult =
          try {
            val knownSize = querySafFileSize(appContext, sourceUri)
            if (knownSize > com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES) {
              throw com.example.learning.backup.BackupCryptoException.FileTooLarge(
                byteCount = knownSize,
                maxBytes = com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES,
                message = "Backup file size ($knownSize bytes) exceeds maximum allowed limit (${com.example.learning.backup.PersonalLearningBackupCrypto.MAX_BACKUP_FILE_BYTES} bytes).",
              )
            }
            val stream =
              runCatching { appContext.contentResolver.openInputStream(sourceUri) }.getOrNull()
            if (stream == null) {
              BackupImportResult(
                status = BackupOperationStatus.STORAGE_UNAVAILABLE,
                mode = mode,
                errorMessage = "Cannot open source file for reading.",
              )
            } else {
              val encryptedBytes =
                com.example.learning.backup.PersonalLearningBackupCrypto.readBoundedBackupStream(
                  inputStream = stream,
                  knownFileSize = knownSize,
                )
              val importRes =
                if (password.isEmpty() && engine.securityManager.isDashboardUnlocked()) {
                  engine.importEncryptedBackupWithSessionKey(encryptedBytes, mode)
                } else {
                  engine.importEncryptedBackup(encryptedBytes, password, mode)
                }
              if (importRes.isSuccess) {
                com.example.suggestion.SmartSuggestionEngine.clearCache()
                loadPersonalLearningDashboardData()
              }
              importRes
            }
          } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
          } catch (err: Exception) {
            BackupImportResult(
              status = mapBackupCryptoExceptionToStatus(err),
              mode = mode,
              errorMessage = err.message ?: "Failed to import backup.",
            )
          } finally {
            java.util.Arrays.fill(password, '\u0000')
          }

        withContext(mainDispatcher) {
          onResult(result)
        }
      }
  }

  fun importPersonalLearningBackup(
    context: Context,
    sourceUri: Uri,
    password: CharSequence,
    mode: BackupImportMode,
    onResult: (BackupImportResult) -> Unit,
  ) {
    importPersonalLearningBackup(
      context = context,
      sourceUri = sourceUri,
      password = charSequenceToCharArray(password),
      mode = mode,
      onResult = onResult,
    )
  }

  private fun mapBackupCryptoExceptionToStatus(err: Throwable): BackupOperationStatus =
    when (err) {
      is com.example.learning.backup.BackupCryptoException.FileTooLarge ->
        BackupOperationStatus.FILE_TOO_LARGE
      is com.example.learning.backup.BackupCryptoException.InvalidPasswordOrCorrupted ->
        BackupOperationStatus.INVALID_PASSWORD
      is com.example.learning.backup.BackupCryptoException.UnsupportedVersion ->
        BackupOperationStatus.UNSUPPORTED_VERSION
      is com.example.learning.backup.BackupCryptoException.InvalidMagicOrFormat ->
        BackupOperationStatus.CORRUPTED_FILE
      is com.example.learning.backup.BackupCryptoException.ValidationError,
      is com.example.learning.backup.BackupCryptoException.SerializationError ->
        BackupOperationStatus.INVALID_DATA
      else -> BackupOperationStatus.CORRUPTED_FILE
    }

  private fun querySafFileSize(context: Context, uri: Uri): Long {
    if (uri.scheme == "file") {
      val path = uri.path
      if (!path.isNullOrEmpty()) {
        val f = File(path)
        if (f.exists()) return f.length()
      }
    }
    runCatching {
      context.contentResolver.query(
        uri,
        arrayOf(android.provider.OpenableColumns.SIZE),
        null,
        null,
        null,
      )?.use { cursor ->
        if (cursor.moveToFirst()) {
          val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
          if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
            val reported = cursor.getLong(sizeIdx)
            if (reported >= 0L) return reported
          }
        }
      }
    }
    runCatching {
      context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
        val len = afd.length
        if (len >= 0L) return len
      }
    }
    return -1L
  }

  private fun deleteIncompleteSafDocument(context: Context, uri: Uri): Boolean {
    if (uri.scheme == "file") {
      val path = uri.path
      if (!path.isNullOrEmpty()) {
        val f = File(path)
        if (f.exists()) return f.delete()
      }
    }
    val deletedByDocumentsContract =
      runCatching {
        android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri)
      }.getOrDefault(false)
    if (deletedByDocumentsContract) return true
    return runCatching {
      context.contentResolver.delete(uri, null, null) > 0
    }.getOrDefault(false)
  }

  private fun charSequenceToCharArray(cs: CharSequence): CharArray {
    if (cs is String) return cs.toCharArray()
    return CharArray(cs.length) { idx -> cs[idx] }
  }


  internal suspend fun awaitPendingDashboardOperationsForTests() {
    dashboardLoadJob?.join()
  }

  private suspend fun loadPersonalLearningDashboardData() {
    val engine = learningEngine ?: return
    if (!engine.securityManager.isDashboardUnlocked()) {
      applyLockedDashboardUiState()
      return
    }
    val currentFilter = _personalLearningDashboardState.value.selectedLanguageFilter
    val currentQuery = _personalLearningDashboardState.value.searchQuery
    _personalLearningDashboardState.value =
      _personalLearningDashboardState.value.copy(
        isLoading = true,
        isPasswordConfigured = engine.securityManager.isPasswordConfigured(),
        isUnlocked = true,
        authErrorMessage = null,
        failedAttemptCount = 0,
        remainingLockoutMs = 0L,
        autoBackupState = engine.autoBackupState.value,
      )
    val overview = engine.getOverviewStats()
    val words =
      engine.getManagedLearnedWords(
        languageFilter = currentFilter,
        searchQuery = currentQuery,
      )
    val phrases =
      engine.getManagedLearnedPhrases(
        languageFilter = currentFilter,
        searchQuery = currentQuery,
      )
    val corrections =
      engine.getManagedApprovedCorrections(
        languageFilter = currentFilter,
        searchQuery = currentQuery,
      )
    if (!engine.securityManager.isDashboardUnlocked()) {
      applyLockedDashboardUiState()
      return
    }
    _personalLearningDashboardState.value =
      PersonalLearningDashboardUiState(
        isLoading = false,
        isPasswordConfigured = engine.securityManager.isPasswordConfigured(),
        isUnlocked = true,
        authErrorMessage = null,
        failedAttemptCount = 0,
        remainingLockoutMs = 0L,
        autoBackupState = engine.autoBackupState.value,
        overview = overview,
        selectedLanguageFilter = currentFilter,
        searchQuery = currentQuery,
        words = words,
        phrases = phrases,
        corrections = corrections,
      )
  }

  class Factory(private val context: Context) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      val appContext = context.applicationContext ?: context
      val store = PersonalLearningConsentStore.getInstance(appContext)
      return SettingsViewModel(
        repository = KeyboardPreferencesRepository.getInstance(appContext),
        updateManager = GitHubUpdateManager(appContext),
        consentStore = store,
        learningEngine = OfflineLearningEngine(context = appContext, consentStore = store),
      ) as T
    }
  }
}
