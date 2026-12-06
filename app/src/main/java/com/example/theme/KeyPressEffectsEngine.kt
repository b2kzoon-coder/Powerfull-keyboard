package com.example.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Five gaming Key-Press Effect presets inside the "RGB Gaming Keyboard" section:
 * - Color Wave
 * - Neon Glow
 * - Circuit Pulse
 * - Particle Burst
 * - Key Blaze
 */
enum class KeyPressEffectStyle(
  val id: String,
  val displayName: String,
  val description: String,
) {
  COLOR_WAVE(
    id = "color_wave",
    displayName = "Color Wave",
    description = "Prismatic rainbow wave ring expanding smoothly across the pressed key",
  ),
  NEON_GLOW(
    id = "neon_glow",
    displayName = "Neon Glow",
    description = "Cyberpunk double-rim electric neon bloom with luminous core",
  ),
  CIRCUIT_PULSE(
    id = "circuit_pulse",
    displayName = "Circuit Pulse",
    description = "Tech circuit trace pulse racing along key edges with glowing corner nodes",
  ),
  PARTICLE_BURST(
    id = "particle_burst",
    displayName = "Particle Burst",
    description = "Radial burst of luminous RGB energy sparks with trailing motion",
  ),
  KEY_BLAZE(
    id = "key_blaze",
    displayName = "Key Blaze",
    description = "Fiery plasma ember surge rising from the base of the pressed key",
  );

  companion object {
    fun fromId(id: String): KeyPressEffectStyle {
      return entries.firstOrNull { it.id == id } ?: COLOR_WAVE
    }
  }
}

@Immutable
data class KeyPressEffectConfig(
  val enabled: Boolean = false,
  val style: KeyPressEffectStyle = KeyPressEffectStyle.COLOR_WAVE,
  val speedPercent: Int = DEFAULT_SPEED_PERCENT,
  val intensityPercent: Int = DEFAULT_INTENSITY_PERCENT,
) {
  val normalizedSpeed: Float
    get() = (speedPercent.coerceIn(MIN_SPEED_PERCENT, MAX_SPEED_PERCENT) / 100f)

  val normalizedIntensity: Float
    get() = (intensityPercent.coerceIn(MIN_INTENSITY_PERCENT, MAX_INTENSITY_PERCENT) / 100f)

  /**
   * Computes total effect animation duration in milliseconds based on [speedPercent].
   * Higher speed -> faster, snappier animation (`200ms` at 100% speed, `420ms` at 65% default,
   * `680ms` at 10% speed).
   */
  fun animationDurationMs(): Float {
    val speedNorm =
      ((speedPercent.coerceIn(MIN_SPEED_PERCENT, MAX_SPEED_PERCENT) - MIN_SPEED_PERCENT).toFloat() /
        (MAX_SPEED_PERCENT - MIN_SPEED_PERCENT).toFloat()).coerceIn(0f, 1f)
    return (MAX_DURATION_MS - (speedNorm * (MAX_DURATION_MS - MIN_DURATION_MS))).coerceIn(
      MIN_DURATION_MS,
      MAX_DURATION_MS,
    )
  }

  companion object {
    const val MIN_SPEED_PERCENT = 10
    const val MAX_SPEED_PERCENT = 100
    const val DEFAULT_SPEED_PERCENT = 65

    const val MIN_INTENSITY_PERCENT = 10
    const val MAX_INTENSITY_PERCENT = 100
    const val DEFAULT_INTENSITY_PERCENT = 85

    const val MIN_DURATION_MS = 200f
    const val MAX_DURATION_MS = 680f

    fun clampSpeed(percent: Int): Int =
      percent.coerceIn(MIN_SPEED_PERCENT, MAX_SPEED_PERCENT)

    fun clampIntensity(percent: Int): Int =
      percent.coerceIn(MIN_INTENSITY_PERCENT, MAX_INTENSITY_PERCENT)
  }
}

internal val currentlyDrawnEffectSlots = mutableSetOf<Int>()
internal var lastKeyPressEffectDrawCount: Int = 0
  set(value) {
    field = value
    if (value == 0) {
      currentlyDrawnEffectSlots.clear()
    }
  }
internal var lastKeyPressEffectAnimationRunning: Boolean = false
internal var lastKeyPressEffectRenderedColorArgb: Int = 0
internal var lastKeyPressEffectRenderedStyle: KeyPressEffectStyle? = null

/**
 * Per-key independent Key-Press Effects animation controller.
 *
 * Performance & Privacy Architecture:
 * - Tracks ONLY spatial key coordinates `(rowIndex, colIndex)` and elapsed animation progress.
 * - Never inspects or stores key labels, characters, or input text.
 * - Uses per-slot [MutableFloatState] progress holders so ONLY the pressed/animating key's
 *   Canvas draw scope invalidates; untouched keys have zero state mutations and zero redraws.
 * - Runs zero animation frames when idle (`hasActiveEffectsState.value == false`).
 */
class KeyPressEffectController {

  internal class KeyEffectSlotState(
    val rowIndex: Int,
    val colIndex: Int,
    val primaryColor: Color,
    val accentColor: Color,
    var isPressed: Boolean = true,
    var elapsedMs: Float = 0f,
    var releaseStartMs: Float = 0f,
  )

  private val activeSlots = LinkedHashMap<Int, KeyEffectSlotState>(16)
  private val slotProgressStates = HashMap<Int, MutableFloatState>(64)

  private val _hasActiveEffectsState = mutableStateOf(false)
  val hasActiveEffectsState: State<Boolean>
    get() = _hasActiveEffectsState

  internal val activeStyleState = mutableStateOf(KeyPressEffectStyle.COLOR_WAVE)
  internal val activeIntensityState = mutableFloatStateOf(0.85f)
  internal val activeEnabledState = mutableStateOf(true)

  internal fun syncConfig(config: KeyPressEffectConfig) {
    if (activeStyleState.value != config.style) {
      activeStyleState.value = config.style
    }
    val clampedIntensity = config.normalizedIntensity.coerceIn(0.10f, 1.0f)
    if (activeIntensityState.floatValue != clampedIntensity) {
      activeIntensityState.floatValue = clampedIntensity
    }
    if (activeEnabledState.value != config.enabled) {
      activeEnabledState.value = config.enabled
    }
  }

  val activeEffectKeyCount: Int
    get() = activeSlots.size

  val pressedEffectKeyCount: Int
    get() = activeSlots.values.count { it.isPressed }

  internal val trackedSlotStateCount: Int
    get() = slotProgressStates.size

  /**
   * Returns a dedicated [State<Float>] encoding normalized animation progress in `0f..1f`
   * (`0f` = inactive/idle, `0.01f..1.0f` = active animation progress).
   */
  fun getSlotProgressState(rowIndex: Int, colIndex: Int): State<Float> {
    return getOrCreateSlotProgressState(TouchReactiveRgbController.packSlot(rowIndex, colIndex))
  }

  private fun getOrCreateSlotProgressState(slot: Int): MutableFloatState {
    var state = slotProgressStates[slot]
    if (state == null) {
      state = mutableFloatStateOf(0f)
      slotProgressStates[slot] = state
    }
    return state
  }

  private fun updateSlotProgress(slot: Int, progress: Float) {
    val state = slotProgressStates[slot]
    if (state != null) {
      if (state.floatValue != progress) {
        state.floatValue = progress
      }
    } else if (progress > 0f) {
      slotProgressStates[slot] = mutableFloatStateOf(progress)
    }
  }

  fun onKeyPress(
    rowIndex: Int,
    colIndex: Int,
    totalRows: Int = 4,
    totalCols: Int = 10,
  ) {
    val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
    val primaryColor =
      RgbLightingEngine.computeKeyRainbowBaseColor(
        rowIndex = rowIndex,
        colIndex = colIndex,
        totalRows = totalRows,
        totalCols = totalCols,
      )
    val accentColor =
      RgbLightingEngine.computeKeyRainbowBaseColor(
        rowIndex = (rowIndex + 1) % totalRows.coerceAtLeast(1),
        colIndex = (colIndex + 3) % totalCols.coerceAtLeast(1),
        totalRows = totalRows,
        totalCols = totalCols,
      )

    val existing = activeSlots[slot]
    if (existing != null) {
      existing.isPressed = true
      existing.elapsedMs = 0f
      existing.releaseStartMs = 0f
    } else {
      activeSlots[slot] =
        KeyEffectSlotState(
          rowIndex = rowIndex,
          colIndex = colIndex,
          primaryColor = primaryColor,
          accentColor = accentColor,
          isPressed = true,
          elapsedMs = 0f,
          releaseStartMs = 0f,
        )
    }

    // Immediate non-zero initial progress on touch-down so the press effect renders with zero latency
    updateSlotProgress(slot, 0.08f)
    _hasActiveEffectsState.value = true
    lastKeyPressEffectAnimationRunning = true
  }

  fun onKeyRelease(rowIndex: Int, colIndex: Int) {
    val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
    val entry = activeSlots[slot] ?: return
    if (entry.isPressed) {
      entry.isPressed = false
      entry.releaseStartMs = entry.elapsedMs
    }
  }

  fun stepMillis(dtMs: Float, config: KeyPressEffectConfig) {
    if (!config.enabled) {
      clearAll()
      return
    }
    val safeDt = dtMs.coerceIn(0f, 100f)
    val durationMs = config.animationDurationMs()

    val iterator = activeSlots.entries.iterator()
    while (iterator.hasNext()) {
      val mapEntry = iterator.next()
      val slot = mapEntry.key
      val entry = mapEntry.value

      entry.elapsedMs += safeDt
      if (entry.isPressed) {
        // While held down, advance smoothly up to peak/sustain phase (0.08..0.68)
        val rawHeldProgress = (0.08f + (entry.elapsedMs / durationMs) * 0.60f).coerceIn(0.08f, 0.68f)
        updateSlotProgress(slot, rawHeldProgress)
      } else {
        val totalProgress = (entry.elapsedMs / durationMs).coerceIn(0.08f, 1.0f)
        if (entry.elapsedMs >= durationMs) {
          iterator.remove()
          updateSlotProgress(slot, 0f)
        } else {
          updateSlotProgress(slot, totalProgress)
        }
      }
    }

    val stillActive = activeSlots.isNotEmpty()
    if (_hasActiveEffectsState.value != stillActive) {
      _hasActiveEffectsState.value = stillActive
    }
    lastKeyPressEffectAnimationRunning = stillActive
  }

  /**
   * Returns current effect envelope intensity (`0f..1f`) for testing and inspection.
   * Rises sharply on press and decays smoothly to `0f` as progress reaches `1.0f`.
   */
  fun getEffectEnvelope(
    rowIndex: Int,
    colIndex: Int,
    config: KeyPressEffectConfig,
  ): Float {
    if (!config.enabled) return 0f
    val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
    val entry = activeSlots[slot] ?: return 0f
    val progress = slotProgressStates[slot]?.floatValue ?: 0f
    if (progress <= 0.001f) return 0f
    val rawEnvelope =
      if (entry.isPressed) {
        1.0f
      } else {
        val inv = (1f - progress).coerceIn(0f, 1f)
        (inv * inv).coerceIn(0f, 1f)
      }
    return (rawEnvelope * config.normalizedIntensity).coerceIn(0f, 1f)
  }

  /**
   * Returns current normalized progress (`0f..1f`) for the key at `(rowIndex, colIndex)`.
   */
  fun getEffectProgress(
    rowIndex: Int,
    colIndex: Int,
    config: KeyPressEffectConfig,
  ): Float {
    if (!config.enabled) return 0f
    val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
    if (!activeSlots.containsKey(slot)) return 0f
    return (slotProgressStates[slot]?.floatValue ?: 0f).coerceIn(0f, 1f)
  }

  fun clearAll() {
    if (activeSlots.isNotEmpty()) {
      for (slot in activeSlots.keys) {
        slotProgressStates[slot]?.let { state ->
          if (state.floatValue != 0f) {
            state.floatValue = 0f
          }
        }
      }
      activeSlots.clear()
    }
    for (state in slotProgressStates.values) {
      if (state.floatValue != 0f) {
        state.floatValue = 0f
      }
    }
    _hasActiveEffectsState.value = false
    lastKeyPressEffectAnimationRunning = false
  }

  fun dispose() {
    clearAll()
    slotProgressStates.clear()
    if (KeyPressEffectsEngine.lastActiveController === this) {
      KeyPressEffectsEngine.lastActiveController = null
    }
  }
}

object KeyPressEffectsEngine {

  internal var lastActiveController: KeyPressEffectController? = null

  internal var lastEffectDrawCount: Int
    get() = lastKeyPressEffectDrawCount
    set(value) {
      lastKeyPressEffectDrawCount = value
    }

  internal var lastEffectAnimationRunning: Boolean
    get() = lastKeyPressEffectAnimationRunning
    set(value) {
      lastKeyPressEffectAnimationRunning = value
    }

  internal var lastEffectRenderedColorArgb: Int
    get() = lastKeyPressEffectRenderedColorArgb
    set(value) {
      lastKeyPressEffectRenderedColorArgb = value
    }

  internal var lastEffectRenderedStyle: KeyPressEffectStyle?
    get() = lastKeyPressEffectRenderedStyle
    set(value) {
      lastKeyPressEffectRenderedStyle = value
    }

  internal fun resetDebugStats() {
    currentlyDrawnEffectSlots.clear()
    lastKeyPressEffectDrawCount = 0
    lastKeyPressEffectRenderedColorArgb = 0
    lastKeyPressEffectRenderedStyle = null
  }

  // Precomputed 8 particle burst unit vectors (zero allocation during draw frames)
  private val PARTICLE_COS = FloatArray(8) { idx -> cos((idx * PI / 4.0) + (PI / 8.0)).toFloat() }
  private val PARTICLE_SIN = FloatArray(8) { idx -> sin((idx * PI / 4.0) + (PI / 8.0)).toFloat() }

  // Precomputed ember horizontal anchors for Key Blaze (zero allocation during draw frames)
  private val EMBER_X_FRACTIONS = floatArrayOf(0.20f, 0.36f, 0.52f, 0.68f, 0.82f)
  private val EMBER_PHASE_OFFSETS = floatArrayOf(0.00f, 0.16f, 0.08f, 0.22f, 0.12f)

  /**
   * Pass 1 (under key label): Draws luminous underglow fills behind the key text so character
   * legibility stays razor-sharp across light and dark themes.
   */
  internal fun DrawScope.drawKeyPressEffectUnderlay(
    style: KeyPressEffectStyle,
    progress: Float,
    intensity: Float,
    primaryColor: Color,
    accentColor: Color,
    borderTopLeft: Offset,
    borderSize: Size,
    cornerRadius: CornerRadius,
  ) {
    val p = progress.coerceIn(0.01f, 1f)
    val fade = (1f - p).coerceIn(0f, 1f)
    val envelope = ((0.22f + 0.78f * fade * fade) * intensity).coerceIn(0f, 1f)

    when (style) {
      KeyPressEffectStyle.COLOR_WAVE -> {
        val fillAlpha = (0.34f * envelope).coerceIn(0.02f, 0.48f)
        drawRoundRect(
          brush =
            Brush.linearGradient(
              colors =
                listOf(
                  primaryColor.copy(alpha = fillAlpha),
                  accentColor.copy(alpha = fillAlpha * 0.85f),
                ),
              start = Offset(0f, size.height * (1f - p)),
              end = Offset(size.width, size.height * p),
            ),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
        )
      }

      KeyPressEffectStyle.NEON_GLOW -> {
        val neonPrimary = lerpColor(primaryColor, Color(0xFF00F5FF), 0.35f)
        val pulse = (0.76f + 0.24f * sin(p * PI.toFloat())).coerceIn(0.4f, 1f)
        val effAlpha = (envelope * pulse).coerceIn(0.04f, 1f)
        drawRoundRect(
          color = neonPrimary.copy(alpha = (0.40f * effAlpha).coerceIn(0.03f, 0.54f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
        )
      }

      KeyPressEffectStyle.CIRCUIT_PULSE -> {
        val circuitColor = lerpColor(primaryColor, Color(0xFF00E676), 0.32f)
        drawRoundRect(
          color = circuitColor.copy(alpha = (0.24f * envelope).coerceIn(0.02f, 0.38f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
        )
      }

      KeyPressEffectStyle.PARTICLE_BURST -> {
        val center = Offset(size.width * 0.5f, size.height * 0.5f)
        val flashRadius = (minOf(size.width, size.height) * (0.22f + 0.45f * p)).coerceAtLeast(3f)
        drawRoundRect(
          color = primaryColor.copy(alpha = (0.22f * envelope).coerceIn(0.02f, 0.36f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
        )
        drawCircle(
          color = accentColor.copy(alpha = (0.28f * fade * intensity).coerceIn(0.01f, 0.38f)),
          radius = flashRadius,
          center = center,
        )
      }

      KeyPressEffectStyle.KEY_BLAZE -> {
        val blazeBottom = Color(0xFFFF3D00)
        val blazeMid = Color(0xFFFF9100)
        val blazeTop = Color(0xFFFFEA00)
        val blazeAlpha = (0.50f * envelope).coerceIn(0.03f, 0.66f)
        val flameTopY = (size.height * (0.62f - 0.54f * sin(p * PI.toFloat()))).coerceIn(0f, size.height)
        drawRoundRect(
          brush =
            Brush.verticalGradient(
              colors =
                listOf(
                  blazeTop.copy(alpha = blazeAlpha * 0.45f),
                  blazeMid.copy(alpha = blazeAlpha * 0.82f),
                  blazeBottom.copy(alpha = blazeAlpha),
                ),
              startY = flameTopY,
              endY = size.height,
            ),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
        )
      }
    }
  }

  /**
   * Pass 2 (over keycap edges): Draws crisp foreground rim halos, expanding prismatic wave rings,
   * circuit traces & corner nodes, particle sparks with velocity trails, and rising fiery embers.
   */
  internal fun DrawScope.drawKeyPressEffectOverlay(
    style: KeyPressEffectStyle,
    progress: Float,
    intensity: Float,
    primaryColor: Color,
    accentColor: Color,
    borderTopLeft: Offset,
    borderSize: Size,
    cornerRadius: CornerRadius,
    coreStroke: Stroke,
    outerHaloStroke: Stroke,
  ): Color {
    val p = progress.coerceIn(0.01f, 1f)
    val fade = (1f - p).coerceIn(0f, 1f)
    val easeOut = 1f - (fade * fade * fade)
    val envelope = ((0.24f + 0.76f * fade) * intensity).coerceIn(0f, 1f)
    val center = Offset(size.width * 0.5f, size.height * 0.5f)
    val maxRadius = (minOf(size.width, size.height) * 0.54f).coerceAtLeast(4f)

    return when (style) {
      KeyPressEffectStyle.COLOR_WAVE -> {
        // Expanding prismatic wave ring + trailing harmonic echo + luminous rainbow border
        val waveColor = lerpColor(primaryColor, accentColor, p)
        val outerRingRadius = (maxRadius * (0.26f + 0.80f * easeOut)).coerceAtLeast(2f)
        val innerRingRadius = (maxRadius * (0.14f + 0.58f * p)).coerceAtLeast(1.5f)

        drawCircle(
          color = waveColor.copy(alpha = (0.72f * envelope).coerceIn(0.04f, 0.82f)),
          radius = outerRingRadius,
          center = center,
          style = coreStroke,
        )
        drawCircle(
          color = accentColor.copy(alpha = (0.42f * envelope).coerceIn(0.02f, 0.55f)),
          radius = innerRingRadius,
          center = center,
          style = coreStroke,
        )
        drawRoundRect(
          color = waveColor.copy(alpha = (0.52f * envelope).coerceIn(0.04f, 0.68f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = outerHaloStroke,
        )
        drawRoundRect(
          color = waveColor.copy(alpha = (0.94f * envelope).coerceIn(0.06f, 1f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = coreStroke,
        )
        waveColor
      }

      KeyPressEffectStyle.NEON_GLOW -> {
        // Cyberpunk double-rim electric neon bloom with bright cyan/white inner tube
        val neonPrimary = lerpColor(primaryColor, Color(0xFF00F5FF), 0.35f)
        val neonCore = Color(0xFFE8FFFF)
        val pulse = (0.76f + 0.24f * sin(p * PI.toFloat())).coerceIn(0.4f, 1f)
        val effAlpha = (envelope * pulse).coerceIn(0.04f, 1f)

        drawRoundRect(
          color = neonPrimary.copy(alpha = (0.72f * effAlpha).coerceIn(0.05f, 0.86f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = outerHaloStroke,
        )
        drawRoundRect(
          color = neonCore.copy(alpha = (0.96f * effAlpha).coerceIn(0.08f, 1f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = coreStroke,
        )
        neonPrimary
      }

      KeyPressEffectStyle.CIRCUIT_PULSE -> {
        // Tech circuit edge traces + traveling pulse dots + glowing corner solder nodes
        val circuitColor = lerpColor(primaryColor, Color(0xFF00E676), 0.32f)
        val nodeAlpha = (0.94f * envelope).coerceIn(0.06f, 1f)
        val traceAlpha = (0.76f * envelope).coerceIn(0.04f, 0.90f)
        val left = borderTopLeft.x + 2.5f
        val top = borderTopLeft.y + 2.5f
        val right = (borderTopLeft.x + borderSize.width - 2.5f).coerceAtLeast(left + 2f)
        val bottom = (borderTopLeft.y + borderSize.height - 2.5f).coerceAtLeast(top + 2f)
        val reachX = ((right - left) * 0.44f * easeOut).coerceAtLeast(2f)
        val reachY = ((bottom - top) * 0.44f * easeOut).coerceAtLeast(2f)

        // Symmetric edge-hugging PCB traces racing out from midpoints toward corners
        drawLine(
          color = circuitColor.copy(alpha = traceAlpha),
          start = Offset(center.x - reachX, top),
          end = Offset(center.x + reachX, top),
          strokeWidth = coreStroke.width,
          cap = StrokeCap.Round,
        )
        drawLine(
          color = circuitColor.copy(alpha = traceAlpha),
          start = Offset(center.x - reachX, bottom),
          end = Offset(center.x + reachX, bottom),
          strokeWidth = coreStroke.width,
          cap = StrokeCap.Round,
        )
        drawLine(
          color = circuitColor.copy(alpha = traceAlpha),
          start = Offset(left, center.y - reachY),
          end = Offset(left, center.y + reachY),
          strokeWidth = coreStroke.width,
          cap = StrokeCap.Round,
        )
        drawLine(
          color = circuitColor.copy(alpha = traceAlpha),
          start = Offset(right, center.y - reachY),
          end = Offset(right, center.y + reachY),
          strokeWidth = coreStroke.width,
          cap = StrokeCap.Round,
        )

        // Corner circuit nodes
        val nodeRadius = (coreStroke.width * 1.25f).coerceAtLeast(2f)
        val nodeColor = circuitColor.copy(alpha = nodeAlpha)
        drawCircle(color = nodeColor, radius = nodeRadius, center = Offset(left + nodeRadius, top + nodeRadius))
        drawCircle(color = nodeColor, radius = nodeRadius, center = Offset(right - nodeRadius, top + nodeRadius))
        drawCircle(color = nodeColor, radius = nodeRadius, center = Offset(left + nodeRadius, bottom - nodeRadius))
        drawCircle(color = nodeColor, radius = nodeRadius, center = Offset(right - nodeRadius, bottom - nodeRadius))
        drawRoundRect(
          color = circuitColor.copy(alpha = (0.85f * envelope).coerceIn(0.05f, 0.96f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = coreStroke,
        )
        circuitColor
      }

      KeyPressEffectStyle.PARTICLE_BURST -> {
        // Radial 8-spark luminous particle burst with decelerating trails
        val travel = (maxRadius * (0.20f + 0.88f * easeOut)).coerceAtLeast(2f)
        val tailTravel = (travel * 0.62f).coerceAtLeast(1f)
        val sparkRadius = (coreStroke.width * (1.35f - 0.55f * p)).coerceAtLeast(1.4f)
        val sparkAlpha = (0.95f * envelope).coerceIn(0.05f, 1f)
        val minX = borderTopLeft.x + 2f
        val maxX = (borderTopLeft.x + borderSize.width - 2f).coerceAtLeast(minX)
        val minY = borderTopLeft.y + 2f
        val maxY = (borderTopLeft.y + borderSize.height - 2f).coerceAtLeast(minY)

        for (i in 0 until 8) {
          val headX = (center.x + PARTICLE_COS[i] * travel).coerceIn(minX, maxX)
          val headY = (center.y + PARTICLE_SIN[i] * travel).coerceIn(minY, maxY)
          val tailX = (center.x + PARTICLE_COS[i] * tailTravel).coerceIn(minX, maxX)
          val tailY = (center.y + PARTICLE_SIN[i] * tailTravel).coerceIn(minY, maxY)
          val particleColor = if (i % 2 == 0) primaryColor else accentColor
          drawLine(
            color = particleColor.copy(alpha = (sparkAlpha * 0.55f).coerceIn(0.03f, 0.70f)),
            start = Offset(tailX, tailY),
            end = Offset(headX, headY),
            strokeWidth = (coreStroke.width * 0.75f).coerceAtLeast(1f),
            cap = StrokeCap.Round,
          )
          drawCircle(
            color = particleColor.copy(alpha = sparkAlpha),
            radius = sparkRadius,
            center = Offset(headX, headY),
          )
        }
        drawRoundRect(
          color = primaryColor.copy(alpha = (0.78f * envelope).coerceIn(0.05f, 0.92f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = coreStroke,
        )
        primaryColor
      }

      KeyPressEffectStyle.KEY_BLAZE -> {
        // Fiery ember particles rising from bottom + glowing heated plasma rim
        val blazeBottom = Color(0xFFFF3D00)
        val blazeMid = Color(0xFFFF9100)
        val blazeTop = Color(0xFFFFEA00)
        val emberAlpha = (0.92f * envelope).coerceIn(0.05f, 1f)

        for (i in EMBER_X_FRACTIONS.indices) {
          val localP = ((p + EMBER_PHASE_OFFSETS[i]) % 1.0f)
          val emberX = (borderTopLeft.x + borderSize.width * EMBER_X_FRACTIONS[i])
          val emberY = (borderTopLeft.y + borderSize.height * (0.92f - 0.78f * localP))
          val emberR = (coreStroke.width * (1.15f - 0.45f * localP)).coerceAtLeast(1.3f)
          val emberColor = lerpColor(blazeBottom, blazeTop, localP)
          drawCircle(
            color = emberColor.copy(alpha = emberAlpha),
            radius = emberR,
            center = Offset(emberX, emberY),
          )
        }

        drawRoundRect(
          color = blazeMid.copy(alpha = (0.68f * envelope).coerceIn(0.04f, 0.82f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = outerHaloStroke,
        )
        drawRoundRect(
          color = blazeTop.copy(alpha = (0.95f * envelope).coerceIn(0.06f, 1f)),
          topLeft = borderTopLeft,
          size = borderSize,
          cornerRadius = cornerRadius,
          style = coreStroke,
        )
        blazeMid
      }
    }
  }

  internal fun lerpColor(start: Color, stop: Color, fraction: Float): Color {
    val t = fraction.coerceIn(0f, 1f)
    return Color(
      red = (start.red + (stop.red - start.red) * t).coerceIn(0f, 1f),
      green = (start.green + (stop.green - start.green) * t).coerceIn(0f, 1f),
      blue = (start.blue + (stop.blue - start.blue) * t).coerceIn(0f, 1f),
      alpha = 1f,
    )
  }
}

/**
 * Draw-phase-only modifier for per-key Key-Press Effects (Color Wave, Neon Glow, Circuit Pulse,
 * Particle Burst, Key Blaze).
 *
 * Reads ONLY the key's own per-slot [State<Float>] progress inside `onDrawWithContent`, causing
 * zero Composable recompositions and zero Canvas invalidations on untouched keys.
 */
fun Modifier.keyPressReactiveEffect(
  effectConfig: KeyPressEffectConfig,
  controller: KeyPressEffectController?,
  rowIndex: Int,
  colIndex: Int,
  totalRows: Int,
  totalCols: Int,
  cornerRadius: Dp,
): Modifier {
  if (!effectConfig.enabled || controller == null) return this

  if (controller.activeStyleState.value != effectConfig.style) {
    controller.activeStyleState.value = effectConfig.style
  }
  val clampedIntensity = effectConfig.normalizedIntensity.coerceIn(0.10f, 1.0f)
  if (controller.activeIntensityState.floatValue != clampedIntensity) {
    controller.activeIntensityState.floatValue = clampedIntensity
  }
  if (controller.activeEnabledState.value != effectConfig.enabled) {
    controller.activeEnabledState.value = effectConfig.enabled
  }

  val primaryColor =
    RgbLightingEngine.computeKeyRainbowBaseColor(
      rowIndex = rowIndex,
      colIndex = colIndex,
      totalRows = totalRows,
      totalCols = totalCols,
    )
  val accentColor =
    RgbLightingEngine.computeKeyRainbowBaseColor(
      rowIndex = (rowIndex + 1) % totalRows.coerceAtLeast(1),
      colIndex = (colIndex + 3) % totalCols.coerceAtLeast(1),
      totalRows = totalRows,
      totalCols = totalCols,
    )
  val slot = TouchReactiveRgbController.packSlot(rowIndex, colIndex)
  val slotProgressState = controller.getSlotProgressState(rowIndex, colIndex)

  return this.drawWithCache {
    val radiusPx = cornerRadius.toPx()
    val coreStrokeWidthPx = 1.6.dp.toPx()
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
      val activeStyle = controller.activeStyleState.value
      val activeIntensity = controller.activeIntensityState.floatValue
      val progress = if (controller.activeEnabledState.value) slotProgressState.value else 0f
      if (progress <= 0.005f) {
        drawContent()
        return@onDrawWithContent
      }

      // 1. Draw underglow / luminous fill behind the key label for crisp readability
      with(KeyPressEffectsEngine) {
        drawKeyPressEffectUnderlay(
          style = activeStyle,
          progress = progress,
          intensity = activeIntensity,
          primaryColor = primaryColor,
          accentColor = accentColor,
          borderTopLeft = borderTopLeft,
          borderSize = borderSize,
          cornerRadius = cornerRadiusObj,
        )
      }

      // 2. Draw standard key label and secondary hint
      drawContent()

      // 3. Draw foreground effect details (wave rings, neon rim, circuit nodes, sparks, embers)
      val renderedColor =
        with(KeyPressEffectsEngine) {
          drawKeyPressEffectOverlay(
            style = activeStyle,
            progress = progress,
            intensity = activeIntensity,
            primaryColor = primaryColor,
            accentColor = accentColor,
            borderTopLeft = borderTopLeft,
            borderSize = borderSize,
            cornerRadius = cornerRadiusObj,
            coreStroke = coreStroke,
            outerHaloStroke = outerHaloStroke,
          )
        }

      currentlyDrawnEffectSlots.add(slot)
      lastKeyPressEffectDrawCount = currentlyDrawnEffectSlots.size
      lastKeyPressEffectRenderedColorArgb = renderedColor.copy(alpha = 1f).toArgb()
      lastKeyPressEffectRenderedStyle = activeStyle
    }
  }
}
