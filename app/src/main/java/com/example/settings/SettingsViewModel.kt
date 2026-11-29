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
import com.example.theme.CustomBackgroundScaleMode
import com.example.theme.CustomKeyboardBackgroundManager
import com.example.theme.KeyboardThemePreset
import com.example.update.ApkInstallerHelper
import com.example.update.ApkSecurityVerifier
import com.example.update.GitHubReleaseInfo
import com.example.update.GitHubUpdateManager
import com.example.update.RateLimitException
import com.example.update.UpdateNotificationHelper
import com.example.update.UpdateUiState
import com.example.voice.VoiceRecognitionMode
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Immutable
data class ImeSystemStatus(
  val isEnabled: Boolean = false,
  val isSelected: Boolean = false,
)

class SettingsViewModel(
  private val repository: KeyboardPreferencesRepository,
  private val updateManager: GitHubUpdateManager? = null,
) : ViewModel() {

  val userConfig: StateFlow<KeyboardUserConfig> = repository.config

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

  fun setCustomBackgroundScaleMode(mode: CustomBackgroundScaleMode) =
    repository.setCustomBackgroundScaleMode(mode)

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

  class Factory(private val context: Context) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      val appContext = context.applicationContext ?: context
      return SettingsViewModel(
        repository = KeyboardPreferencesRepository.getInstance(appContext),
        updateManager = GitHubUpdateManager(appContext),
      ) as T
    }
  }
}
