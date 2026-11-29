package com.example.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.core.os.UserManagerCompat
import com.example.language.LanguageManager
import com.example.layout.KeyboardHeightBounds
import com.example.theme.CustomBackgroundConfig
import com.example.theme.CustomBackgroundPreset
import com.example.theme.CustomBackgroundScaleMode
import com.example.theme.KeyPressEffectConfig
import com.example.theme.KeyPressEffectStyle
import com.example.theme.KeyboardThemePreset
import com.example.theme.RgbKeyboardConfig
import com.example.voice.VoiceRecognitionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@Immutable
data class KeyboardUserConfig(
  val portraitHeightPercent: Int = KeyboardHeightBounds.DEFAULT_PORTRAIT_PERCENT,
  val landscapeHeightPercent: Int = KeyboardHeightBounds.DEFAULT_LANDSCAPE_PERCENT,
  val themePreset: KeyboardThemePreset = KeyboardThemePreset.SLATE_DARK,
  val showNumberRow: Boolean = false,
  val showToolbar: Boolean = true,
  val cutCopyPasteEnabled: Boolean = true,
  val hapticFeedback: Boolean = true,
  val soundOnKeypress: Boolean = false,
  val autoCapitalize: Boolean = true,
  val doubleSpacePeriod: Boolean = true,
  val voiceRecognitionMode: VoiceRecognitionMode = VoiceRecognitionMode.AUTOMATIC,
  val voiceNoiseCancellation: Boolean = true,
  val voiceEnhancement: Boolean = true,
  val activeLanguageId: String = LanguageManager.ID_ENGLISH,
  val voiceInputEnabled: Boolean = true,
  val voiceAutoPunctuation: Boolean = false,
  val voiceWaveformAndHaptics: Boolean = true,
  val rgbEnabled: Boolean = false,
  val rgbKeyGlowEnabled: Boolean = true,
  val rgbBrightnessPercent: Int = RgbKeyboardConfig.DEFAULT_BRIGHTNESS_PERCENT,
  val keyPressEffectsEnabled: Boolean = false,
  val keyPressEffectStyle: KeyPressEffectStyle = KeyPressEffectStyle.COLOR_WAVE,
  val keyPressEffectSpeedPercent: Int = KeyPressEffectConfig.DEFAULT_SPEED_PERCENT,
  val keyPressEffectIntensityPercent: Int = KeyPressEffectConfig.DEFAULT_INTENSITY_PERCENT,
  val customBackgroundEnabled: Boolean = false,
  val customBackgroundPresetId: String = CustomBackgroundPreset.NONE.id,
  val customBackgroundImagePath: String? = null,
  val customBackgroundOpacityPercent: Int = CustomBackgroundConfig.DEFAULT_OPACITY_PERCENT,
  val customBackgroundBlurPercent: Int = CustomBackgroundConfig.DEFAULT_BLUR_PERCENT,
  val customBackgroundDarkOverlayPercent: Int = CustomBackgroundConfig.DEFAULT_DARK_OVERLAY_PERCENT,
  val customBackgroundBrightnessPercent: Int = CustomBackgroundConfig.DEFAULT_BRIGHTNESS_PERCENT,
  val customBackgroundScaleMode: CustomBackgroundScaleMode = CustomBackgroundScaleMode.FILL,
  val customBackgroundHorizontalCropOffsetPercent: Int = CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
  val customBackgroundVerticalCropOffsetPercent: Int = CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
  val customBackgroundImageLastModified: Long = 0L,
) {
  val rgbConfig: RgbKeyboardConfig
    get() =
      RgbKeyboardConfig(
        enabled = rgbEnabled,
        keyGlowEnabled = rgbKeyGlowEnabled,
        brightnessPercent = rgbBrightnessPercent,
      )

  val keyPressEffectConfig: KeyPressEffectConfig
    get() =
      KeyPressEffectConfig(
        enabled = keyPressEffectsEnabled,
        style = keyPressEffectStyle,
        speedPercent = keyPressEffectSpeedPercent,
        intensityPercent = keyPressEffectIntensityPercent,
      )

  val customBackgroundConfig: CustomBackgroundConfig
    get() =
      CustomBackgroundConfig(
        enabled = customBackgroundEnabled,
        presetId = customBackgroundPresetId,
        imageFilePath = customBackgroundImagePath,
        opacityPercent = customBackgroundOpacityPercent,
        blurPercent = customBackgroundBlurPercent,
        darkOverlayPercent = customBackgroundDarkOverlayPercent,
        brightnessPercent = customBackgroundBrightnessPercent,
        scaleMode = customBackgroundScaleMode,
        horizontalCropOffsetPercent = customBackgroundHorizontalCropOffsetPercent,
        verticalCropOffsetPercent = customBackgroundVerticalCropOffsetPercent,
        imageLastModified = customBackgroundImageLastModified,
      )
}

class KeyboardPreferencesRepository private constructor(context: Context) {
  private val appContext: Context = context.applicationContext ?: context
  private var prefs: SharedPreferences? = null
  @Volatile private var isInitializedFromPrefs = false

  private val _config = MutableStateFlow(KeyboardUserConfig())
  val config: StateFlow<KeyboardUserConfig> = _config.asStateFlow()

  init {
    if (UserManagerCompat.isUserUnlocked(appContext)) {
      initializePrefsLocked()
    }
  }

  private fun initializePrefsLocked(): Boolean {
    if (isInitializedFromPrefs) return true
    return try {
      val p = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      prefs = p
      isInitializedFromPrefs = true
      _config.value = readFromPrefs(p)
      true
    } catch (_: Throwable) {
      false
    }
  }

  fun reloadIfUnlocked(): Boolean {
    if (!UserManagerCompat.isUserUnlocked(appContext)) return false
    if (!isInitializedFromPrefs) {
      return synchronized(this) {
        if (!isInitializedFromPrefs) {
          initializePrefsLocked()
        } else {
          refreshFromDisk()
          true
        }
      }
    }
    refreshFromDisk()
    return true
  }

  fun refreshFromDisk() {
    val p = getPrefs() ?: return
    val latest = readFromPrefs(p)
    if (_config.value != latest) {
      _config.value = latest
    }
  }

  private fun getPrefs(): SharedPreferences? {
    if (!isInitializedFromPrefs && UserManagerCompat.isUserUnlocked(appContext)) {
      synchronized(this) {
        if (!isInitializedFromPrefs) {
          initializePrefsLocked()
        }
      }
    }
    return prefs
  }

  private fun readFromPrefs(p: SharedPreferences): KeyboardUserConfig {
    val rawLangId =
      p.getString(KEY_ACTIVE_LANGUAGE_ID, LanguageManager.ID_ENGLISH)
        ?: LanguageManager.ID_ENGLISH
    val normalizedLangId = LanguageManager.normalizeLanguageId(rawLangId)
    return KeyboardUserConfig(
      portraitHeightPercent =
        KeyboardHeightBounds.clampPercent(
          p.getInt(KEY_PORTRAIT_HEIGHT_PERCENT, KeyboardHeightBounds.DEFAULT_PORTRAIT_PERCENT)
        ),
      landscapeHeightPercent =
        KeyboardHeightBounds.clampPercent(
          p.getInt(
            KEY_LANDSCAPE_HEIGHT_PERCENT,
            KeyboardHeightBounds.DEFAULT_LANDSCAPE_PERCENT,
          )
        ),
      themePreset =
        KeyboardThemePreset.fromId(
          p.getString(KEY_THEME_PRESET, KeyboardThemePreset.SLATE_DARK.id)
            ?: KeyboardThemePreset.SLATE_DARK.id
        ),
      showNumberRow = p.getBoolean(KEY_SHOW_NUMBER_ROW, false),
      showToolbar = p.getBoolean(KEY_SHOW_TOOLBAR, true),
      cutCopyPasteEnabled = p.getBoolean(KEY_CUT_COPY_PASTE_ENABLED, true),
      hapticFeedback = p.getBoolean(KEY_HAPTIC_FEEDBACK, true),
      soundOnKeypress = p.getBoolean(KEY_SOUND_ON_KEYPRESS, false),
      autoCapitalize = p.getBoolean(KEY_AUTO_CAPITALIZE, true),
      doubleSpacePeriod = p.getBoolean(KEY_DOUBLE_SPACE_PERIOD, true),
      voiceRecognitionMode =
        VoiceRecognitionMode.fromId(
          p.getString(KEY_VOICE_RECOGNITION_MODE, VoiceRecognitionMode.AUTOMATIC.id)
            ?: VoiceRecognitionMode.AUTOMATIC.id
        ),
      voiceNoiseCancellation = p.getBoolean(KEY_VOICE_NOISE_CANCELLATION, true),
      voiceEnhancement = p.getBoolean(KEY_VOICE_ENHANCEMENT, true),
      activeLanguageId = normalizedLangId,
      voiceInputEnabled = p.getBoolean(KEY_VOICE_INPUT_ENABLED, true),
      voiceAutoPunctuation = p.getBoolean(KEY_VOICE_AUTO_PUNCTUATION, false),
      voiceWaveformAndHaptics = p.getBoolean(KEY_VOICE_WAVEFORM_AND_HAPTICS, true),
      rgbEnabled = p.getBoolean(KEY_RGB_ENABLED, false),
      rgbKeyGlowEnabled = p.getBoolean(KEY_RGB_KEY_GLOW_ENABLED, true),
      rgbBrightnessPercent =
        RgbKeyboardConfig.clampBrightness(
          p.getInt(KEY_RGB_BRIGHTNESS_PERCENT, RgbKeyboardConfig.DEFAULT_BRIGHTNESS_PERCENT)
        ),
      keyPressEffectsEnabled = p.getBoolean(KEY_PRESS_EFFECTS_ENABLED, false),
      keyPressEffectStyle =
        KeyPressEffectStyle.fromId(
          p.getString(KEY_PRESS_EFFECT_STYLE, KeyPressEffectStyle.COLOR_WAVE.id)
            ?: KeyPressEffectStyle.COLOR_WAVE.id
        ),
      keyPressEffectSpeedPercent =
        KeyPressEffectConfig.clampSpeed(
          p.getInt(KEY_PRESS_EFFECT_SPEED_PERCENT, KeyPressEffectConfig.DEFAULT_SPEED_PERCENT)
        ),
      keyPressEffectIntensityPercent =
        KeyPressEffectConfig.clampIntensity(
          p.getInt(
            KEY_PRESS_EFFECT_INTENSITY_PERCENT,
            KeyPressEffectConfig.DEFAULT_INTENSITY_PERCENT,
          )
        ),
      customBackgroundEnabled =
        run {
          val rawEnabled = p.getBoolean(KEY_CUSTOM_BG_ENABLED, false)
          val rawPath = p.getString(KEY_CUSTOM_BG_IMAGE_PATH, null)
          val resolvedFile =
            com.example.theme.CustomKeyboardBackgroundManager.resolveCustomImageFile(appContext, rawPath)
          rawEnabled && resolvedFile != null
        },
      customBackgroundPresetId =
        run {
          val rawPreset =
            p.getString(KEY_CUSTOM_BG_PRESET_ID, CustomBackgroundPreset.NONE.id)
              ?: CustomBackgroundPreset.NONE.id
          val rawPath = p.getString(KEY_CUSTOM_BG_IMAGE_PATH, null)
          val resolvedFile =
            com.example.theme.CustomKeyboardBackgroundManager.resolveCustomImageFile(appContext, rawPath)
          if (resolvedFile != null && (rawPreset == CustomBackgroundPreset.CUSTOM.id || p.getBoolean(KEY_CUSTOM_BG_ENABLED, false))) {
            CustomBackgroundPreset.CUSTOM.id
          } else {
            CustomBackgroundPreset.fromId(rawPreset).id
          }
        },
      customBackgroundImagePath =
        run {
          val rawPath = p.getString(KEY_CUSTOM_BG_IMAGE_PATH, null)
          val resolvedFile =
            com.example.theme.CustomKeyboardBackgroundManager.resolveCustomImageFile(appContext, rawPath)
          resolvedFile?.absolutePath
        },
      customBackgroundOpacityPercent =
        CustomBackgroundConfig.clampPercent(
          p.getInt(KEY_CUSTOM_BG_OPACITY, CustomBackgroundConfig.DEFAULT_OPACITY_PERCENT)
        ),
      customBackgroundBlurPercent =
        CustomBackgroundConfig.clampPercent(
          p.getInt(KEY_CUSTOM_BG_BLUR, CustomBackgroundConfig.DEFAULT_BLUR_PERCENT)
        ),
      customBackgroundDarkOverlayPercent =
        CustomBackgroundConfig.clampPercent(
          p.getInt(
            KEY_CUSTOM_BG_DARK_OVERLAY,
            CustomBackgroundConfig.DEFAULT_DARK_OVERLAY_PERCENT,
          )
        ),
      customBackgroundBrightnessPercent =
        CustomBackgroundConfig.clampBrightness(
          p.getInt(
            KEY_CUSTOM_BG_BRIGHTNESS,
            CustomBackgroundConfig.DEFAULT_BRIGHTNESS_PERCENT,
          )
        ),
      customBackgroundScaleMode =
        CustomBackgroundScaleMode.fromId(
          p.getString(KEY_CUSTOM_BG_SCALE_MODE, CustomBackgroundScaleMode.FILL.id)
            ?: CustomBackgroundScaleMode.FILL.id
        ),
      customBackgroundHorizontalCropOffsetPercent =
        CustomBackgroundConfig.clampPercent(
          p.getInt(
            KEY_CUSTOM_BG_H_OFFSET,
            CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
          )
        ),
      customBackgroundVerticalCropOffsetPercent =
        CustomBackgroundConfig.clampPercent(
          p.getInt(
            KEY_CUSTOM_BG_V_OFFSET,
            CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
          )
        ),
      customBackgroundImageLastModified =
        run {
          val rawPath = p.getString(KEY_CUSTOM_BG_IMAGE_PATH, null)
          val resolvedFile =
            com.example.theme.CustomKeyboardBackgroundManager.resolveCustomImageFile(appContext, rawPath)
          resolvedFile?.lastModified() ?: 0L
        },
    )
  }

  fun setPortraitHeightPercent(percent: Int) {
    val clamped = KeyboardHeightBounds.clampPercent(percent)
    if (_config.value.portraitHeightPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_PORTRAIT_HEIGHT_PERCENT, clamped)?.apply()
    _config.update { it.copy(portraitHeightPercent = clamped) }
  }

  fun setLandscapeHeightPercent(percent: Int) {
    val clamped = KeyboardHeightBounds.clampPercent(percent)
    if (_config.value.landscapeHeightPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_LANDSCAPE_HEIGHT_PERCENT, clamped)?.apply()
    _config.update { it.copy(landscapeHeightPercent = clamped) }
  }

  fun setThemePreset(preset: KeyboardThemePreset) {
    if (_config.value.themePreset == preset) return
    getPrefs()?.edit()?.putString(KEY_THEME_PRESET, preset.id)?.apply()
    _config.update { it.copy(themePreset = preset) }
  }

  fun cycleThemePreset() {
    val entries = KeyboardThemePreset.entries
    val current = _config.value.themePreset
    val next = entries[(entries.indexOf(current) + 1) % entries.size]
    setThemePreset(next)
  }

  fun setShowNumberRow(enabled: Boolean) {
    if (_config.value.showNumberRow == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_SHOW_NUMBER_ROW, enabled)?.apply()
    _config.update { it.copy(showNumberRow = enabled) }
  }

  fun toggleNumberRow() {
    setShowNumberRow(!_config.value.showNumberRow)
  }

  fun setShowToolbar(enabled: Boolean) {
    if (_config.value.showToolbar == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_SHOW_TOOLBAR, enabled)?.apply()
    _config.update { it.copy(showToolbar = enabled) }
  }

  fun setCutCopyPasteEnabled(enabled: Boolean) {
    if (_config.value.cutCopyPasteEnabled == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_CUT_COPY_PASTE_ENABLED, enabled)?.apply()
    _config.update { it.copy(cutCopyPasteEnabled = enabled) }
  }

  fun setHapticFeedback(enabled: Boolean) {
    if (_config.value.hapticFeedback == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_HAPTIC_FEEDBACK, enabled)?.apply()
    _config.update { it.copy(hapticFeedback = enabled) }
  }

  fun setSoundOnKeypress(enabled: Boolean) {
    if (_config.value.soundOnKeypress == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_SOUND_ON_KEYPRESS, enabled)?.apply()
    _config.update { it.copy(soundOnKeypress = enabled) }
  }

  fun setAutoCapitalize(enabled: Boolean) {
    if (_config.value.autoCapitalize == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_AUTO_CAPITALIZE, enabled)?.apply()
    _config.update { it.copy(autoCapitalize = enabled) }
  }

  fun setDoubleSpacePeriod(enabled: Boolean) {
    if (_config.value.doubleSpacePeriod == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_DOUBLE_SPACE_PERIOD, enabled)?.apply()
    _config.update { it.copy(doubleSpacePeriod = enabled) }
  }

  fun setVoiceRecognitionMode(mode: VoiceRecognitionMode) {
    if (_config.value.voiceRecognitionMode == mode) return
    getPrefs()?.edit()?.putString(KEY_VOICE_RECOGNITION_MODE, mode.id)?.apply()
    _config.update { it.copy(voiceRecognitionMode = mode) }
  }

  fun setVoiceNoiseCancellation(enabled: Boolean) {
    if (_config.value.voiceNoiseCancellation == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_VOICE_NOISE_CANCELLATION, enabled)?.apply()
    _config.update { it.copy(voiceNoiseCancellation = enabled) }
  }

  fun setVoiceEnhancement(enabled: Boolean) {
    if (_config.value.voiceEnhancement == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_VOICE_ENHANCEMENT, enabled)?.apply()
    _config.update { it.copy(voiceEnhancement = enabled) }
  }

  fun setVoiceInputEnabled(enabled: Boolean) {
    if (_config.value.voiceInputEnabled == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_VOICE_INPUT_ENABLED, enabled)?.apply()
    _config.update { it.copy(voiceInputEnabled = enabled) }
  }

  fun setVoiceAutoPunctuation(enabled: Boolean) {
    if (_config.value.voiceAutoPunctuation == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_VOICE_AUTO_PUNCTUATION, enabled)?.apply()
    _config.update { it.copy(voiceAutoPunctuation = enabled) }
  }

  fun setVoiceWaveformAndHaptics(enabled: Boolean) {
    if (_config.value.voiceWaveformAndHaptics == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_VOICE_WAVEFORM_AND_HAPTICS, enabled)?.apply()
    _config.update { it.copy(voiceWaveformAndHaptics = enabled) }
  }

  fun setActiveLanguageId(languageId: String) {
    val normalized = LanguageManager.normalizeLanguageId(languageId)
    if (_config.value.activeLanguageId == normalized) {
      return
    }
    getPrefs()
      ?.edit()
      ?.putString(KEY_ACTIVE_LANGUAGE_ID, normalized)
      ?.apply()
    _config.update {
      it.copy(activeLanguageId = normalized)
    }
  }

  fun setRgbEnabled(enabled: Boolean) {
    if (_config.value.rgbEnabled == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_RGB_ENABLED, enabled)?.apply()
    _config.update { it.copy(rgbEnabled = enabled) }
  }

  fun setRgbKeyGlowEnabled(enabled: Boolean) {
    if (_config.value.rgbKeyGlowEnabled == enabled && getPrefs()?.contains(KEY_RGB_KEY_GLOW_ENABLED) == true) return
    getPrefs()?.edit()?.putBoolean(KEY_RGB_KEY_GLOW_ENABLED, enabled)?.apply()
    _config.update { it.copy(rgbKeyGlowEnabled = enabled) }
  }

  fun setRgbBrightnessPercent(percent: Int) {
    val clamped = RgbKeyboardConfig.clampBrightness(percent)
    if (_config.value.rgbBrightnessPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_RGB_BRIGHTNESS_PERCENT, clamped)?.apply()
    _config.update { it.copy(rgbBrightnessPercent = clamped) }
  }

  fun setKeyPressEffectsEnabled(enabled: Boolean) {
    if (_config.value.keyPressEffectsEnabled == enabled) return
    getPrefs()?.edit()?.putBoolean(KEY_PRESS_EFFECTS_ENABLED, enabled)?.apply()
    _config.update { it.copy(keyPressEffectsEnabled = enabled) }
  }

  fun setKeyPressEffectStyle(style: KeyPressEffectStyle) {
    if (_config.value.keyPressEffectStyle == style) return
    getPrefs()?.edit()?.putString(KEY_PRESS_EFFECT_STYLE, style.id)?.apply()
    _config.update { it.copy(keyPressEffectStyle = style) }
  }

  fun setKeyPressEffectSpeedPercent(percent: Int) {
    val clamped = KeyPressEffectConfig.clampSpeed(percent)
    if (_config.value.keyPressEffectSpeedPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_PRESS_EFFECT_SPEED_PERCENT, clamped)?.apply()
    _config.update { it.copy(keyPressEffectSpeedPercent = clamped) }
  }

  fun setKeyPressEffectIntensityPercent(percent: Int) {
    val clamped = KeyPressEffectConfig.clampIntensity(percent)
    if (_config.value.keyPressEffectIntensityPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_PRESS_EFFECT_INTENSITY_PERCENT, clamped)?.apply()
    _config.update { it.copy(keyPressEffectIntensityPercent = clamped) }
  }

  fun setCustomBackgroundEnabled(enabled: Boolean) {
    val resolvedFile =
      com.example.theme.CustomKeyboardBackgroundManager.resolveCustomImageFile(
        appContext,
        _config.value.customBackgroundImagePath,
      )
    val nextPreset =
      if (enabled && _config.value.customBackgroundPresetId == CustomBackgroundPreset.NONE.id && resolvedFile != null) {
        CustomBackgroundPreset.CUSTOM.id
      } else {
        _config.value.customBackgroundPresetId
      }
    val nextPath = resolvedFile?.absolutePath ?: _config.value.customBackgroundImagePath
    val nextMod = resolvedFile?.lastModified() ?: _config.value.customBackgroundImageLastModified

    getPrefs()?.edit()
      ?.putBoolean(KEY_CUSTOM_BG_ENABLED, enabled)
      ?.putString(KEY_CUSTOM_BG_PRESET_ID, nextPreset)
      ?.putString(KEY_CUSTOM_BG_IMAGE_PATH, nextPath)
      ?.apply()
    _config.update {
      it.copy(
        customBackgroundEnabled = enabled,
        customBackgroundPresetId = nextPreset,
        customBackgroundImagePath = nextPath,
        customBackgroundImageLastModified = nextMod,
      )
    }
  }

  fun setCustomBackgroundPreset(presetId: String) {
    val normalized = CustomBackgroundPreset.fromId(presetId).id
    getPrefs()?.edit()?.putString(KEY_CUSTOM_BG_PRESET_ID, normalized)?.apply()
    _config.update { it.copy(customBackgroundPresetId = normalized) }
  }

  fun setCustomBackgroundImagePath(path: String?) {
    val resolvedFile =
      if (!path.isNullOrBlank()) {
        java.io.File(path).takeIf { it.exists() }
      } else null
    val modTime = resolvedFile?.lastModified() ?: System.currentTimeMillis()
    getPrefs()?.edit()?.putString(KEY_CUSTOM_BG_IMAGE_PATH, path)?.apply()
    _config.update {
      it.copy(
        customBackgroundImagePath = path,
        customBackgroundImageLastModified = modTime,
      )
    }
  }

  fun setCustomBackgroundOpacity(percent: Int) {
    val clamped = CustomBackgroundConfig.clampPercent(percent)
    if (_config.value.customBackgroundOpacityPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_CUSTOM_BG_OPACITY, clamped)?.apply()
    _config.update { it.copy(customBackgroundOpacityPercent = clamped) }
  }

  fun setCustomBackgroundBlur(percent: Int) {
    val clamped = CustomBackgroundConfig.clampPercent(percent)
    if (_config.value.customBackgroundBlurPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_CUSTOM_BG_BLUR, clamped)?.apply()
    _config.update { it.copy(customBackgroundBlurPercent = clamped) }
  }

  fun setCustomBackgroundDarkOverlay(percent: Int) {
    val clamped = CustomBackgroundConfig.clampPercent(percent)
    if (_config.value.customBackgroundDarkOverlayPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_CUSTOM_BG_DARK_OVERLAY, clamped)?.apply()
    _config.update { it.copy(customBackgroundDarkOverlayPercent = clamped) }
  }

  fun setCustomBackgroundBrightness(percent: Int) {
    val clamped = CustomBackgroundConfig.clampBrightness(percent)
    if (_config.value.customBackgroundBrightnessPercent == clamped) return
    getPrefs()?.edit()?.putInt(KEY_CUSTOM_BG_BRIGHTNESS, clamped)?.apply()
    _config.update { it.copy(customBackgroundBrightnessPercent = clamped) }
  }

  fun setCustomBackgroundScaleMode(mode: CustomBackgroundScaleMode) {
    if (_config.value.customBackgroundScaleMode == mode) return
    getPrefs()?.edit()?.putString(KEY_CUSTOM_BG_SCALE_MODE, mode.id)?.apply()
    _config.update { it.copy(customBackgroundScaleMode = mode) }
  }

  fun setCustomBackgroundCropOffsets(horizontalPercent: Int, verticalPercent: Int) {
    val clampedH = CustomBackgroundConfig.clampPercent(horizontalPercent)
    val clampedV = CustomBackgroundConfig.clampPercent(verticalPercent)
    if (_config.value.customBackgroundHorizontalCropOffsetPercent == clampedH &&
      _config.value.customBackgroundVerticalCropOffsetPercent == clampedV
    ) return
    getPrefs()?.edit()
      ?.putInt(KEY_CUSTOM_BG_H_OFFSET, clampedH)
      ?.putInt(KEY_CUSTOM_BG_V_OFFSET, clampedV)
      ?.apply()
    _config.update {
      it.copy(
        customBackgroundHorizontalCropOffsetPercent = clampedH,
        customBackgroundVerticalCropOffsetPercent = clampedV,
      )
    }
  }

  fun resetCustomBackgroundToDefault() {
    getPrefs()?.edit()
      ?.putBoolean(KEY_CUSTOM_BG_ENABLED, false)
      ?.putString(KEY_CUSTOM_BG_PRESET_ID, CustomBackgroundPreset.NONE.id)
      ?.putInt(KEY_CUSTOM_BG_OPACITY, CustomBackgroundConfig.DEFAULT_OPACITY_PERCENT)
      ?.putInt(KEY_CUSTOM_BG_BLUR, CustomBackgroundConfig.DEFAULT_BLUR_PERCENT)
      ?.putInt(KEY_CUSTOM_BG_DARK_OVERLAY, CustomBackgroundConfig.DEFAULT_DARK_OVERLAY_PERCENT)
      ?.putInt(KEY_CUSTOM_BG_BRIGHTNESS, CustomBackgroundConfig.DEFAULT_BRIGHTNESS_PERCENT)
      ?.putString(KEY_CUSTOM_BG_SCALE_MODE, CustomBackgroundScaleMode.FILL.id)
      ?.putInt(KEY_CUSTOM_BG_H_OFFSET, CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT)
      ?.putInt(KEY_CUSTOM_BG_V_OFFSET, CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT)
      ?.apply()
    _config.update {
      it.copy(
        customBackgroundEnabled = false,
        customBackgroundPresetId = CustomBackgroundPreset.NONE.id,
        customBackgroundOpacityPercent = CustomBackgroundConfig.DEFAULT_OPACITY_PERCENT,
        customBackgroundBlurPercent = CustomBackgroundConfig.DEFAULT_BLUR_PERCENT,
        customBackgroundDarkOverlayPercent = CustomBackgroundConfig.DEFAULT_DARK_OVERLAY_PERCENT,
        customBackgroundBrightnessPercent = CustomBackgroundConfig.DEFAULT_BRIGHTNESS_PERCENT,
        customBackgroundScaleMode = CustomBackgroundScaleMode.FILL,
        customBackgroundHorizontalCropOffsetPercent = CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
        customBackgroundVerticalCropOffsetPercent = CustomBackgroundConfig.DEFAULT_CROP_OFFSET_PERCENT,
      )
    }
  }

  companion object {
    private const val PREFS_NAME = "personal_keyboard_prefs"
    private const val KEY_PORTRAIT_HEIGHT_PERCENT = "portrait_height_percent"
    private const val KEY_LANDSCAPE_HEIGHT_PERCENT = "landscape_height_percent"
    private const val KEY_THEME_PRESET = "theme_preset"
    private const val KEY_SHOW_NUMBER_ROW = "show_number_row"
    private const val KEY_SHOW_TOOLBAR = "show_toolbar"
    private const val KEY_CUT_COPY_PASTE_ENABLED = "cut_copy_paste_enabled"
    private const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
    private const val KEY_SOUND_ON_KEYPRESS = "sound_on_keypress"
    private const val KEY_AUTO_CAPITALIZE = "auto_capitalize"
    private const val KEY_DOUBLE_SPACE_PERIOD = "double_space_period"
    private const val KEY_VOICE_RECOGNITION_MODE = "voice_recognition_mode"
    private const val KEY_VOICE_NOISE_CANCELLATION = "voice_noise_cancellation"
    private const val KEY_VOICE_ENHANCEMENT = "voice_enhancement"
    private const val KEY_ACTIVE_LANGUAGE_ID = "active_language_id"
    private const val KEY_VOICE_INPUT_ENABLED = "voice_input_enabled"
    private const val KEY_VOICE_AUTO_PUNCTUATION = "voice_auto_punctuation"
    private const val KEY_VOICE_WAVEFORM_AND_HAPTICS = "voice_waveform_and_haptics"
    private const val KEY_RGB_ENABLED = "rgb_enabled"
    private const val KEY_RGB_KEY_GLOW_ENABLED = "rgb_key_glow_enabled"
    private const val KEY_RGB_BRIGHTNESS_PERCENT = "rgb_brightness_percent"
    private const val KEY_PRESS_EFFECTS_ENABLED = "key_press_effects_enabled"
    private const val KEY_PRESS_EFFECT_STYLE = "key_press_effect_style"
    private const val KEY_PRESS_EFFECT_SPEED_PERCENT = "key_press_effect_speed_percent"
    private const val KEY_PRESS_EFFECT_INTENSITY_PERCENT = "key_press_effect_intensity_percent"
    private const val KEY_CUSTOM_BG_ENABLED = "custom_bg_enabled"
    private const val KEY_CUSTOM_BG_PRESET_ID = "custom_bg_preset_id"
    private const val KEY_CUSTOM_BG_IMAGE_PATH = "custom_bg_image_path"
    private const val KEY_CUSTOM_BG_OPACITY = "custom_bg_opacity"
    private const val KEY_CUSTOM_BG_BLUR = "custom_bg_blur"
    private const val KEY_CUSTOM_BG_DARK_OVERLAY = "custom_bg_dark_overlay"
    private const val KEY_CUSTOM_BG_BRIGHTNESS = "custom_bg_brightness"
    private const val KEY_CUSTOM_BG_SCALE_MODE = "custom_bg_scale_mode"
    private const val KEY_CUSTOM_BG_H_OFFSET = "custom_bg_h_offset"
    private const val KEY_CUSTOM_BG_V_OFFSET = "custom_bg_v_offset"

    @Volatile private var instance: KeyboardPreferencesRepository? = null

    fun getInstance(context: Context): KeyboardPreferencesRepository {
      val appCtx = context.applicationContext ?: context
      val current = instance
      if (current != null && current.appContext === appCtx) {
        current.reloadIfUnlocked()
        return current
      }
      return synchronized(this) {
        val existing = instance
        if (existing != null && existing.appContext === appCtx) {
          existing.reloadIfUnlocked()
          existing
        } else {
          KeyboardPreferencesRepository(appCtx).also { instance = it }
        }
      }
    }
  }
}
