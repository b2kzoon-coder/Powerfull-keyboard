package com.example.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Immutable
data class RgbKeyboardConfig(
  val enabled: Boolean = false,
  val keyGlowEnabled: Boolean = true,
  val brightnessPercent: Int = DEFAULT_BRIGHTNESS_PERCENT,
) {
  val normalizedBrightness: Float
    get() = (brightnessPercent.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT) / 100f)

  companion object {
    const val MIN_BRIGHTNESS_PERCENT = 10
    const val MAX_BRIGHTNESS_PERCENT = 100
    const val DEFAULT_BRIGHTNESS_PERCENT = 85
    const val DEFAULT_KEY_FADE_DURATION_MS = 380f

    fun clampBrightness(percent: Int): Int =
      percent.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT)
  }
}

internal val currentlyDrawnKeySlots = mutableSetOf<Int>()
internal var lastRgbKeyDrawCount: Int = 0
  set(value) {
    field = value
    if (value == 0) {
      currentlyDrawnKeySlots.clear()
    }
  }
internal var lastRgbActiveAnimationRunning: Boolean = false
internal var lastRgbRenderedColorArgb: Int = 0

/**
 * Per-key independent touch-reactive RGB state controller.
 *
 * Privacy & Security Guarantee:
 * - Tracks ONLY spatial grid coordinates `(rowIndex, colIndex)` and press/fade state.
 * - NEVER receives, inspects, or stores key characters, labels, or actions.
 * - Supports multi-touch (multiple simultaneously pressed keys with independent colors and fade-outs).
 * - Uses per-slot [MutableFloatState] intensity holders so ONLY active/fading keys invalidate their
 *   Canvas draw scopes while untouched keys remain completely untouched.
 * - Runs zero animation frames when the keyboard is idle (`hasActiveEffectsState.value == false`).
 */
class TouchReactiveRgbController {

  internal class KeyLightState(
    val rowIndex: Int,
    val colIndex: Int,
    val baseColor: Color,
    var isPressed: Boolean = true,
    var fadeElapsedMs: Float = 0f,
  )

  private val activeKeys = LinkedHashMap<Int, KeyLightState>(16)
  private val slotIntensityStates = HashMap<Int, MutableFloatState>(64)

  private val _hasActiveEffectsState = mutableStateOf(false)
  val hasActiveEffectsState: State<Boolean>
    get() = _hasActiveEffectsState

  private val _hasFadingKeysState = mutableStateOf(false)
  val hasFadingKeysState: State<Boolean>
    get() = _hasFadingKeysState

  val activeKeyCount: Int
    get() = activeKeys.size

  val pressedKeyCount: Int
    get() = activeKeys.values.count { it.isPressed }

  internal val trackedSlotStateCount: Int
    get() = slotIntensityStates.size

  /**
   * Returns a dedicated [State<Float>] for the key at `(rowIndex, colIndex)`.
   * Reading this state inside `onDrawWithContent` subscribes ONLY that individual key's draw scope
   * to its own intensity changes, preventing untouched keys from redrawing when other keys animate.
   */
  fun getSlotIntensityState(rowIndex: Int, colIndex: Int): State<Float> {
    return getOrCreateSlotState(packSlot(rowIndex, colIndex))
  }

  private fun getOrCreateSlotState(slot: Int): MutableFloatState {
    var state = slotIntensityStates[slot]
    if (state == null) {
      val initialIntensity =
        activeKeys[slot]?.let { computeRawIntensity(it) } ?: 0f
      state = mutableFloatStateOf(initialIntensity)
      slotIntensityStates[slot] = state
    }
    return state
  }

  private fun updateSlotIntensity(slot: Int, newIntensity: Float) {
    val state = slotIntensityStates[slot]
    if (state != null) {
      if (state.floatValue != newIntensity) {
        state.floatValue = newIntensity
      }
    } else if (newIntensity > 0f) {
      slotIntensityStates[slot] = mutableFloatStateOf(newIntensity)
    }
  }

  private fun computeRawIntensity(state: KeyLightState): Float {
    if (state.isPressed) return 1.0f
    val fadeDurationMs = RgbKeyboardConfig.DEFAULT_KEY_FADE_DURATION_MS
    val progress = (state.fadeElapsedMs / fadeDurationMs).coerceIn(0f, 1f)
    val inv = 1f - progress
    return (inv * inv).coerceIn(0f, 1f)
  }

  fun onKeyPress(
    rowIndex: Int,
    colIndex: Int,
    totalRows: Int = 4,
    totalCols: Int = 10,
  ) {
    val slot = packSlot(rowIndex, colIndex)
    val existing = activeKeys[slot]
    if (existing != null) {
      existing.isPressed = true
      existing.fadeElapsedMs = 0f
    } else {
      val keyColor =
        RgbLightingEngine.computeKeyRainbowBaseColor(
          rowIndex = rowIndex,
          colIndex = colIndex,
          totalRows = totalRows,
          totalCols = totalCols,
        )
      activeKeys[slot] =
        KeyLightState(
          rowIndex = rowIndex,
          colIndex = colIndex,
          baseColor = keyColor,
          isPressed = true,
          fadeElapsedMs = 0f,
        )
    }

    updateSlotIntensity(slot, 1.0f)
    _hasActiveEffectsState.value = true
    _hasFadingKeysState.value = activeKeys.values.any { !it.isPressed }
    com.example.theme.lastRgbActiveAnimationRunning = true
  }

  fun onKeyRelease(rowIndex: Int, colIndex: Int) {
    val slot = packSlot(rowIndex, colIndex)
    val state = activeKeys[slot] ?: return
    if (state.isPressed) {
      state.isPressed = false
      state.fadeElapsedMs = 0f
      _hasFadingKeysState.value = true
    }
  }

  fun clearAll() {
    if (activeKeys.isNotEmpty()) {
      for (slot in activeKeys.keys) {
        slotIntensityStates[slot]?.let { state ->
          if (state.floatValue != 0f) {
            state.floatValue = 0f
          }
        }
      }
      activeKeys.clear()
    }
    for (state in slotIntensityStates.values) {
      if (state.floatValue != 0f) {
        state.floatValue = 0f
      }
    }
    _hasActiveEffectsState.value = false
    _hasFadingKeysState.value = false
    com.example.theme.lastRgbActiveAnimationRunning = false
  }

  /**
   * Clears all active animations, resets per-slot intensity states, releases slot state holders,
   * and detaches static controller references when the keyboard surface is disposed.
   */
  fun dispose() {
    clearAll()
    slotIntensityStates.clear()
    if (RgbLightingEngine.lastActiveController === this) {
      RgbLightingEngine.lastActiveController = null
    }
  }

  /**
   * Advances all fading keys by [dtMs] milliseconds.
   * Updates ONLY the per-slot [MutableFloatState] holders of keys whose fade intensity actually
   * changes, and automatically sets [hasActiveEffectsState] to `false` as soon as all keys are
   * released and their smooth fade-out animations have completed.
   */
  fun stepMillis(dtMs: Float, config: RgbKeyboardConfig) {
    if (!config.enabled || !config.keyGlowEnabled) {
      clearAll()
      return
    }
    val safeDt = dtMs.coerceIn(0f, 100f)
    val fadeDurationMs = RgbKeyboardConfig.DEFAULT_KEY_FADE_DURATION_MS

    var anyFading = false
    val keyIterator = activeKeys.entries.iterator()
    while (keyIterator.hasNext()) {
      val mapEntry = keyIterator.next()
      val slot = mapEntry.key
      val entry = mapEntry.value
      if (!entry.isPressed) {
        entry.fadeElapsedMs += safeDt
        if (entry.fadeElapsedMs >= fadeDurationMs) {
          keyIterator.remove()
          updateSlotIntensity(slot, 0f)
        } else {
          anyFading = true
          updateSlotIntensity(slot, computeRawIntensity(entry))
        }
      }
    }

    val stillActive = activeKeys.isNotEmpty()
    if (_hasActiveEffectsState.value != stillActive) {
      _hasActiveEffectsState.value = stillActive
    }
    if (_hasFadingKeysState.value != anyFading) {
      _hasFadingKeysState.value = anyFading
    }
    com.example.theme.lastRgbActiveAnimationRunning = stillActive
  }

  /**
   * Direct key illumination intensity in `0f..1f` for the key at `(rowIndex, colIndex)`.
   * Returns `1.0f` immediately while pressed, and smoothly eases out to `0.0f` after release.
   * Untouched keys always return `0f`.
   */
  fun getDirectKeyIntensity(
    rowIndex: Int,
    colIndex: Int,
    config: RgbKeyboardConfig,
  ): Float {
    if (!config.enabled || !config.keyGlowEnabled) return 0f
    val state = activeKeys[packSlot(rowIndex, colIndex)] ?: return 0f
    return computeRawIntensity(state)
  }

  /**
   * Returns the current illuminated RGB color for the key at `(rowIndex, colIndex)`, or
   * [Color.Transparent] if the key is not currently pressed or fading.
   */
  fun getActiveKeyColor(
    rowIndex: Int,
    colIndex: Int,
    totalRows: Int,
    totalCols: Int,
    config: RgbKeyboardConfig,
  ): Color {
    val intensity = getDirectKeyIntensity(rowIndex, colIndex, config)
    if (intensity <= 0.001f) return Color.Transparent
    val baseColor =
      activeKeys[packSlot(rowIndex, colIndex)]?.baseColor
        ?: RgbLightingEngine.computeKeyRainbowBaseColor(rowIndex, colIndex, totalRows, totalCols)
    return RgbLightingEngine.scaleColorByBrightnessAndIntensity(
      baseColor = baseColor,
      config = config,
      intensity = intensity,
    )
  }

  companion object {
    internal fun packSlot(rowIndex: Int, colIndex: Int): Int =
      ((rowIndex and 0xFF) shl 8) or (colIndex and 0xFF)

    internal fun normalizedCoord(index: Int, total: Int): Float =
      if (total > 1) (index.toFloat() / (total - 1).toFloat()).coerceIn(0f, 1f) else 0.5f
  }
}

object RgbLightingEngine {

  internal var lastActiveController: TouchReactiveRgbController? = null

  internal var lastRgbKeyDrawCount: Int
    get() = com.example.theme.lastRgbKeyDrawCount
    set(value) {
      com.example.theme.lastRgbKeyDrawCount = value
    }

  internal var lastRgbActiveAnimationRunning: Boolean
    get() = com.example.theme.lastRgbActiveAnimationRunning
    set(value) {
      com.example.theme.lastRgbActiveAnimationRunning = value
    }

  internal var lastRgbRenderedColorArgb: Int
    get() = com.example.theme.lastRgbRenderedColorArgb
    set(value) {
      com.example.theme.lastRgbRenderedColorArgb = value
    }

  internal fun resetDebugStats() {
    com.example.theme.currentlyDrawnKeySlots.clear()
    com.example.theme.lastRgbKeyDrawCount = 0
    com.example.theme.lastRgbRenderedColorArgb = 0
  }

  /**
   * Smooth key fade-out duration in milliseconds (380ms).
   */
  fun keyFadeOutDurationMs(): Float = RgbKeyboardConfig.DEFAULT_KEY_FADE_DURATION_MS

  /**
   * Assigns each individual key `(rowIndex, colIndex)` its own distinct vibrant Rainbow RGB color
   * across the 360-degree HSV spectrum.
   *
   * Combines spatial rainbow distribution across rows/columns with a golden-angle per-slot offset
   * so every key on the keyboard illuminates with a unique neon color.
   */
  fun computeKeyRainbowBaseColor(
    rowIndex: Int,
    colIndex: Int,
    totalRows: Int = 4,
    totalCols: Int = 10,
  ): Color {
    val nx = TouchReactiveRgbController.normalizedCoord(colIndex, totalCols)
    val ny = TouchReactiveRgbController.normalizedCoord(rowIndex, totalRows)
    val slotIndex = (rowIndex.coerceAtLeast(0) * 16) + colIndex.coerceAtLeast(0)
    val hue = positiveMod((nx * 210f) + (ny * 75f) + (slotIndex * 137.508f), 360f)
    val saturation = (0.90f + ((rowIndex.coerceAtLeast(0) % 3) * 0.04f)).coerceIn(0.88f, 0.98f)
    return hsvToColor(hue = hue, saturation = saturation, value = 1.0f)
  }

  /**
   * Scales a key's distinct rainbow [baseColor] by user [config] brightness and current [intensity].
   */
  fun scaleColorByBrightnessAndIntensity(
    baseColor: Color,
    config: RgbKeyboardConfig,
    intensity: Float,
  ): Color {
    if (!config.enabled || !config.keyGlowEnabled || intensity <= 0.001f) return Color.Transparent
    val brightness = config.normalizedBrightness.coerceIn(0.10f, 1.0f)
    val scale = (brightness * intensity.coerceIn(0f, 1f)).coerceIn(0f, 1f)
    return Color(
      red = (baseColor.red * scale).coerceIn(0f, 1f),
      green = (baseColor.green * scale).coerceIn(0f, 1f),
      blue = (baseColor.blue * scale).coerceIn(0f, 1f),
      alpha = 1f,
    )
  }

  private fun positiveMod(value: Float, mod: Float): Float {
    val r = value % mod
    return if (r < 0f) r + mod else r
  }

  fun hsvToColor(hue: Float, saturation: Float, value: Float): Color {
    val h = positiveMod(hue, 360f)
    val s = saturation.coerceIn(0f, 1f)
    val v = value.coerceIn(0f, 1f)

    val c = v * s
    val x = c * (1f - abs(((h / 60f) % 2f) - 1f))
    val m = v - c

    val rPrime: Float
    val gPrime: Float
    val bPrime: Float
    when {
      h < 60f -> {
        rPrime = c
        gPrime = x
        bPrime = 0f
      }
      h < 120f -> {
        rPrime = x
        gPrime = c
        bPrime = 0f
      }
      h < 180f -> {
        rPrime = 0f
        gPrime = c
        bPrime = x
      }
      h < 240f -> {
        rPrime = 0f
        gPrime = x
        bPrime = c
      }
      h < 300f -> {
        rPrime = x
        gPrime = 0f
        bPrime = c
      }
      else -> {
        rPrime = c
        gPrime = 0f
        bPrime = x
      }
    }

    return Color(
      red = (rPrime + m).coerceIn(0f, 1f),
      green = (gPrime + m).coerceIn(0f, 1f),
      blue = (bPrime + m).coerceIn(0f, 1f),
      alpha = 1f,
    )
  }
}

/**
 * Draw-phase-only modifier for per-key independent touch-reactive Rainbow RGB neon glow.
 * Reads ONLY the key's own per-slot [State<Float>] inside `onDrawWithContent`, so touch/fade frames
 * cause zero Composable recompositions and zero Canvas draw invalidations on inactive keys.
 */
fun Modifier.rgbKeyTouchReactiveGlow(
  config: RgbKeyboardConfig,
  controller: TouchReactiveRgbController?,
  rowIndex: Int,
  colIndex: Int,
  totalRows: Int,
  totalCols: Int,
  cornerRadius: Dp,
): Modifier {
  if (!config.enabled || !config.keyGlowEnabled || controller == null) return this

  val keyBaseRainbowColor =
    RgbLightingEngine.computeKeyRainbowBaseColor(
      rowIndex = rowIndex,
      colIndex = colIndex,
      totalRows = totalRows,
      totalCols = totalCols,
    )
  val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
  val slotIntensityState = controller.getSlotIntensityState(rowIndex, colIndex)
  val brightness = config.normalizedBrightness.coerceIn(0.10f, 1.0f)

  return this.drawWithCache {
    val radiusPx = cornerRadius.toPx()
    val coreStrokeWidthPx = 1.5.dp.toPx()
    val outerHaloStrokeWidthPx = 3.4.dp.toPx()
    val coreStroke = Stroke(width = coreStrokeWidthPx)
    val outerHaloStroke = Stroke(width = outerHaloStrokeWidthPx)
    val inset = coreStrokeWidthPx * 0.5f
    val borderTopLeft = Offset(inset, inset)
    val borderSize =
      Size(
        width = (size.width - coreStrokeWidthPx).coerceAtLeast(0f),
        height = (size.height - coreStrokeWidthPx).coerceAtLeast(0f),
      )
    val cornerRadiusObj = CornerRadius(radiusPx, radiusPx)

    onDrawWithContent {
      // Read ONLY this key's per-slot intensity state so inactive keys are never invalidated
      val directIntensity =
        if (config.enabled && config.keyGlowEnabled) slotIntensityState.value else 0f

      if (directIntensity <= 0.005f) {
        drawContent()
        return@onDrawWithContent
      }

      val scale = (brightness * directIntensity.coerceIn(0f, 1f)).coerceIn(0f, 1f)
      val r = (keyBaseRainbowColor.red * scale).coerceIn(0f, 1f)
      val g = (keyBaseRainbowColor.green * scale).coerceIn(0f, 1f)
      val b = (keyBaseRainbowColor.blue * scale).coerceIn(0f, 1f)

      // 1. Per-key touch-reactive inner keycap underglow
      val fillAlpha = (0.34f * directIntensity * brightness).coerceIn(0.02f, 0.44f)
      drawRoundRect(
        color = Color(red = r, green = g, blue = b, alpha = fillAlpha),
        topLeft = borderTopLeft,
        size = borderSize,
        cornerRadius = cornerRadiusObj,
      )

      // 2. Standard key label & secondary hint content
      drawContent()

      // 3. Per-key touch-reactive RGB neon border (outer soft halo + crisp inner neon core)
      val haloAlpha = (0.58f * directIntensity * brightness).coerceIn(0.04f, 0.68f)
      val coreAlpha = (0.96f * directIntensity * brightness).coerceIn(0.08f, 1.0f)

      drawRoundRect(
        color = Color(red = r, green = g, blue = b, alpha = haloAlpha),
        topLeft = borderTopLeft,
        size = borderSize,
        cornerRadius = cornerRadiusObj,
        style = outerHaloStroke,
      )
      drawRoundRect(
        color = Color(red = r, green = g, blue = b, alpha = coreAlpha),
        topLeft = borderTopLeft,
        size = borderSize,
        cornerRadius = cornerRadiusObj,
        style = coreStroke,
      )

      currentlyDrawnKeySlots.add(slot)
      lastRgbKeyDrawCount = currentlyDrawnKeySlots.size
      lastRgbRenderedColorArgb = Color(red = r, green = g, blue = b, alpha = 1f).toArgb()
    }
  }
}
