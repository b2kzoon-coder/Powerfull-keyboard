package com.example.theme

import androidx.compose.runtime.Immutable

enum class CustomBackgroundScaleMode(val id: String, val displayName: String) {
  FILL("fill", "Fill"),
  FIT("fit", "Fit");

  companion object {
    fun fromId(id: String): CustomBackgroundScaleMode {
      return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FILL
    }
  }
}

enum class CustomBackgroundPreset(
  val id: String,
  val displayName: String,
) {
  NONE("none", "None"),
  CUSTOM("custom", "Custom Photo");

  companion object {
    fun fromId(id: String): CustomBackgroundPreset {
      return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: NONE
    }
  }
}

@Immutable
data class CustomBackgroundConfig(
  val enabled: Boolean = false,
  val presetId: String = CustomBackgroundPreset.NONE.id,
  val imageFilePath: String? = null,
  val opacityPercent: Int = DEFAULT_OPACITY_PERCENT,
  val blurPercent: Int = DEFAULT_BLUR_PERCENT,
  val darkOverlayPercent: Int = DEFAULT_DARK_OVERLAY_PERCENT,
  val brightnessPercent: Int = DEFAULT_BRIGHTNESS_PERCENT,
  val scaleMode: CustomBackgroundScaleMode = CustomBackgroundScaleMode.FILL,
  val horizontalCropOffsetPercent: Int = DEFAULT_CROP_OFFSET_PERCENT,
  val verticalCropOffsetPercent: Int = DEFAULT_CROP_OFFSET_PERCENT,
  val imageLastModified: Long = 0L,
) {
  val isCustomPhoto: Boolean
    get() = presetId == CustomBackgroundPreset.CUSTOM.id

  val isImageActive: Boolean
    get() = enabled && presetId == CustomBackgroundPreset.CUSTOM.id

  val preset: CustomBackgroundPreset
    get() = CustomBackgroundPreset.fromId(presetId)

  companion object {
    const val MIN_PERCENT = 0
    const val MAX_PERCENT = 100

    const val DEFAULT_OPACITY_PERCENT = 100
    const val DEFAULT_BLUR_PERCENT = 0
    const val DEFAULT_DARK_OVERLAY_PERCENT = 20
    const val DEFAULT_BRIGHTNESS_PERCENT = 100
    const val DEFAULT_CROP_OFFSET_PERCENT = 50

    const val MIN_BRIGHTNESS_PERCENT = 10
    const val MAX_BRIGHTNESS_PERCENT = 150

    fun clampPercent(value: Int): Int = value.coerceIn(MIN_PERCENT, MAX_PERCENT)
    fun clampBrightness(value: Int): Int = value.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT)
  }
}
