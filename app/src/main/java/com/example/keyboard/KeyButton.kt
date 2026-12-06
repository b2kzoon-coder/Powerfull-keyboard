package com.example.keyboard

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import com.example.theme.CustomBackgroundConfig
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.layout.EnterActionType
import com.example.layout.KeyAction
import com.example.layout.KeyRole
import com.example.layout.KeySpec
import com.example.layout.ShiftState
import com.example.theme.KeyPressEffectConfig
import com.example.theme.KeyPressEffectController
import com.example.theme.KeyboardPalette
import com.example.theme.RgbKeyboardConfig
import com.example.theme.TouchReactiveRgbController
import com.example.theme.keyPressReactiveEffect
import com.example.theme.rgbKeyTouchReactiveGlow
import kotlin.math.abs
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import com.example.ui.theme.BengaliFontFamily

private val BaseCenteredTextStyle =
  TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    textAlign = TextAlign.Center,
  )

private val SpacebarIndicatorShape = RoundedCornerShape(1.dp)
@Volatile private var cachedSharedKeyMainHandler: Handler? = null

private fun getSharedKeyMainHandler(): Handler {
  val mainLooper = Looper.getMainLooper()
  val existing = cachedSharedKeyMainHandler
  if (existing != null && existing.looper === mainLooper) return existing
  return Handler(mainLooper).also { cachedSharedKeyMainHandler = it }
}

private val CustomBgAccentNormal = Color(0x600284C7)
private val CustomBgFunctionalNormal = Color(0x40000000)
private val CustomBgCharNormal = Color(0x32000000)
private val CustomBgAccentPressed = Color(0x900284C7)
private val CustomBgFunctionalPressed = Color(0x65000000)
private val CustomBgCharPressed = Color(0x60000000)
private val CustomBgBorderColor = Color(0x38FFFFFF)
private val CustomBgHintColor = Color(0xCCFFFFFF)

private const val KEY_LONG_PRESS_TIMEOUT_MS = 420L
private const val KEY_REPEAT_INITIAL_DELAY_MS = 380L
private const val KEY_REPEAT_INTERVAL_MS = 55L

private fun sanitizeDisplayLabel(label: String): String {
  if (label.isEmpty() || '\u25CC' !in label) return label
  return label.replace("\u25CC", "")
}

internal var debugKeyButtonRecompositionCount: Int = 0

internal val debugMeasuredKeyBoundsInRoot =
  java.util.concurrent.ConcurrentHashMap<String, androidx.compose.ui.geometry.Rect>()

@Composable
fun KeyButton(
  spec: KeySpec,
  shiftState: ShiftState,
  enterActionType: EnterActionType,
  spacebarLabel: String,
  cutCopyPasteEnabled: Boolean,
  palette: KeyboardPalette,
  onKeyAction: (KeyAction) -> Unit,
  onLongPressSecondary: ((String) -> Unit)? = null,
  rowHeightDp: Float = 50f,
  horizontalPaddingDp: Float = 1.8f,
  allocatedKeyWidthDp: Float = 0f,
  verticalPaddingDp: Float = -1f,
  modifier: Modifier = Modifier,
  rgbConfig: RgbKeyboardConfig = RgbKeyboardConfig(),
  rgbController: TouchReactiveRgbController? = null,
  keyPressEffectConfig: KeyPressEffectConfig = KeyPressEffectConfig(),
  keyPressEffectController: KeyPressEffectController? = null,
  customBackgroundConfig: CustomBackgroundConfig = CustomBackgroundConfig(),
  rowIndex: Int = 0,
  colIndex: Int = 0,
  totalRows: Int = 4,
  totalCols: Int = 10,
  onKeyPressDown: ((KeyAction) -> Unit)? = null,
) {
  if (com.example.BuildConfig.DEBUG) {
    SideEffect {
      debugKeyButtonRecompositionCount++
    }
  }

  val isPressedState = remember { mutableStateOf(false) }
  val currentOnKeyAction by rememberUpdatedState(onKeyAction)
  val currentOnKeyPressDown by rememberUpdatedState(onKeyPressDown)
  val currentOnLongPress by rememberUpdatedState(onLongPressSecondary)
  val currentCutCopyPasteEnabled by rememberUpdatedState(cutCopyPasteEnabled)
  val currentRgbConfig by rememberUpdatedState(rgbConfig)
  val currentRgbController by rememberUpdatedState(rgbController)
  val currentKeyPressEffectConfig by rememberUpdatedState(keyPressEffectConfig)
  val currentKeyPressEffectController by rememberUpdatedState(keyPressEffectController)

  val density = androidx.compose.ui.platform.LocalDensity.current
  val fontScale = density.fontScale

  val isShifted = shiftState != ShiftState.LOWERCASE
  val rawDisplayText =
    when (spec.action) {
      is KeyAction.Shift ->
        when (shiftState) {
          ShiftState.LOWERCASE -> "⇧"
          ShiftState.SHIFTED -> "⬆"
          ShiftState.CAPS_LOCK -> "⇪"
        }
      is KeyAction.Space -> if (spec.role == KeyRole.SPACEBAR) spacebarLabel else spec.primaryLabel
      is KeyAction.Enter -> enterActionType.label
      else -> if (isShifted) spec.shiftedLabel else spec.primaryLabel
    }
  val displayText = remember(rawDisplayText) { sanitizeDisplayLabel(rawDisplayText) }

  val activeEditHint =
    if (cutCopyPasteEnabled) {
      when (spec.longPressEditAction) {
        KeyAction.Cut -> "Cut"
        KeyAction.Copy -> "Copy"
        KeyAction.Paste -> "Paste"
        else -> null
      }
    } else {
      null
    }

  val rawHint =
    if (isShifted) {
      spec.secondaryHint?.takeIf { hint ->
        hint != spec.shiftedLabel && KeyboardTypography.isBengali(hint)
      }
    } else {
      spec.secondaryHint ?: activeEditHint
    }
  val topRightHint = remember(rawHint) { rawHint?.let { sanitizeDisplayLabel(it) } }

  val isCustomBg = customBackgroundConfig.isImageActive

  val normalBgColor =
    if (isCustomBg) {
      when (spec.role) {
        KeyRole.ACCENT -> CustomBgAccentNormal
        KeyRole.FUNCTIONAL ->
          if (spec.action is KeyAction.Shift && shiftState == ShiftState.CAPS_LOCK) {
            CustomBgAccentNormal
          } else {
            CustomBgFunctionalNormal
          }
        KeyRole.CHARACTER,
        KeyRole.SPACEBAR -> CustomBgCharNormal
      }
    } else {
      when (spec.role) {
        KeyRole.ACCENT -> palette.accentKeyBackground
        KeyRole.FUNCTIONAL ->
          if (spec.action is KeyAction.Shift && shiftState == ShiftState.CAPS_LOCK) {
            palette.accentKeyBackground
          } else {
            palette.functionalKeyBackground
          }
        KeyRole.CHARACTER,
        KeyRole.SPACEBAR -> palette.keyBackground
      }
    }

  val pressedBgColor =
    if (isCustomBg) {
      when (spec.role) {
        KeyRole.ACCENT -> CustomBgAccentPressed
        KeyRole.FUNCTIONAL ->
          if (spec.action is KeyAction.Shift && shiftState == ShiftState.CAPS_LOCK) {
            CustomBgAccentPressed
          } else {
            CustomBgFunctionalPressed
          }
        KeyRole.CHARACTER,
        KeyRole.SPACEBAR -> CustomBgCharPressed
      }
    } else {
      when (spec.role) {
        KeyRole.ACCENT -> palette.keyPressedBackground
        KeyRole.FUNCTIONAL ->
          if (spec.action is KeyAction.Shift && shiftState == ShiftState.CAPS_LOCK) {
            palette.accentKeyBackground
          } else {
            palette.functionalKeyPressedBackground
          }
        KeyRole.CHARACTER,
        KeyRole.SPACEBAR -> palette.keyPressedBackground
      }
    }

  val textColor =
    if (isCustomBg) {
      Color.White
    } else {
      when {
        spec.role == KeyRole.ACCENT -> palette.accentKeyText
        spec.action is KeyAction.Shift && shiftState == ShiftState.CAPS_LOCK -> palette.accentKeyText
        spec.role == KeyRole.SPACEBAR -> palette.keyTextSecondary
        else -> palette.keyTextPrimary
      }
    }

  val heightScale = (rowHeightDp / 50f).coerceIn(0.60f, 1.80f)
  val cornerRadius = (5.5f * heightScale).coerceIn(3.5f, 7.5f).dp
  val keyShape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
  val fontSize =
    remember(displayText, spec.role, heightScale, fontScale, allocatedKeyWidthDp, horizontalPaddingDp) {
      KeyboardTypography.resolveResponsiveKeyFontSize(
        displayText = displayText,
        isSpacebar = spec.role == KeyRole.SPACEBAR,
        heightScale = heightScale,
        fontScale = fontScale,
        allocatedKeyWidthDp = allocatedKeyWidthDp,
        keyHorizontalPaddingDp = horizontalPaddingDp,
      )
    }

  val resolvedVerticalPaddingDp =
    if (verticalPaddingDp >= 0f) verticalPaddingDp
    else (2.2f * heightScale).coerceIn(1.2f, 4.5f)

  Box(
    modifier =
      modifier
        .fillMaxHeight()
        .padding(
          horizontal = horizontalPaddingDp.dp,
          vertical = resolvedVerticalPaddingDp.dp,
        )
        .clip(keyShape)
        .then(
          if (isCustomBg) {
            Modifier.border(
              width = 0.8.dp,
              color = CustomBgBorderColor,
              shape = keyShape,
            )
          } else Modifier
        )
        .drawBehind {
          drawRect(color = if (isPressedState.value) pressedBgColor else normalBgColor)
        }
        .rgbKeyTouchReactiveGlow(
          config = rgbConfig,
          controller = rgbController,
          rowIndex = rowIndex,
          colIndex = colIndex,
          totalRows = totalRows,
          totalCols = totalCols,
          cornerRadius = cornerRadius,
        )
        .keyPressReactiveEffect(
          effectConfig = keyPressEffectConfig,
          controller = keyPressEffectController,
          rowIndex = rowIndex,
          colIndex = colIndex,
          totalRows = totalRows,
          totalCols = totalCols,
          cornerRadius = cornerRadius,
        )
        .then(
          if (com.example.BuildConfig.DEBUG) {
            Modifier.onGloballyPositioned { coords ->
              val pos = coords.localToRoot(Offset.Zero)
              debugMeasuredKeyBoundsInRoot[spec.id] =
                Rect(
                  left = pos.x,
                  top = pos.y,
                  right = pos.x + coords.size.width,
                  bottom = pos.y + coords.size.height,
                )
            }
          } else {
            Modifier
          }
        )
        .semantics {
          role = Role.Button
          contentDescription = displayText
          onClick {
            currentOnKeyAction(spec.action)
            true
          }
          if (currentCutCopyPasteEnabled && spec.longPressEditAction != null) {
            onLongClick {
              currentOnKeyAction(spec.longPressEditAction)
              true
            }
          } else if (spec.secondaryHint != null && currentOnLongPress != null) {
            onLongClick {
              currentOnLongPress?.invoke(spec.secondaryHint)
              true
            }
          }
        }
        .pointerInput(spec.id, rowIndex, colIndex, totalRows, totalCols) {
          val baseSwipeThresholdPx = 38.dp.toPx()
          val minSwipeThresholdPx = 18.dp.toPx()
          val maxVerticalDriftPx = 28.dp.toPx()
          val needsGestureTimer =
            spec.repeatable || spec.longPressEditAction != null || spec.secondaryHint != null
          val mainHandler = if (needsGestureTimer) getSharedKeyMainHandler() else null
          var gestureActive = false
          var longPressTriggered = false
          var activeEditAction: KeyAction? = null
          var activeSecondaryHint: String? = null
          val timerRunnable =
            if (needsGestureTimer) {
              object : Runnable {
                override fun run() {
                  if (!gestureActive) return
                  if (spec.repeatable) {
                    currentOnKeyAction(spec.action)
                    mainHandler?.postDelayed(this, KEY_REPEAT_INTERVAL_MS)
                  } else {
                    longPressTriggered = true
                    val edit = activeEditAction
                    val hint = activeSecondaryHint
                    if (edit != null) {
                      currentOnKeyAction(edit)
                    } else if (hint != null) {
                      currentOnLongPress?.invoke(hint)
                    }
                  }
                }
              }
            } else {
              null
            }

          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            isPressedState.value = true
            // Trigger immediate tactile/audio feedback on touch-down for non-repeatable keys
            // (repeatable keys fire currentOnKeyAction immediately below, which triggers feedback).
            if (!spec.repeatable) {
              currentOnKeyPressDown?.invoke(spec.action)
            }
            if (currentRgbConfig.enabled && currentRgbConfig.keyGlowEnabled) {
              currentRgbController?.onKeyPress(
                rowIndex = rowIndex,
                colIndex = colIndex,
                totalRows = totalRows,
                totalCols = totalCols,
              )
            }
            if (currentKeyPressEffectConfig.enabled) {
              currentKeyPressEffectController?.onKeyPress(
                rowIndex = rowIndex,
                colIndex = colIndex,
                totalRows = totalRows,
                totalCols = totalCols,
              )
            }

            try {
              if (spec.role == KeyRole.SPACEBAR) {
                val horizontalSwipeThresholdPx =
                  if (size.width > 0) {
                    minOf(baseSwipeThresholdPx, size.width * 0.35f).coerceAtLeast(minSwipeThresholdPx)
                  } else {
                    baseSwipeThresholdPx
                  }
                var swipeTriggered = false
                var cancelled = false
                val startX = down.position.x
                val startY = down.position.y

                while (true) {
                  val event = awaitPointerEvent(PointerEventPass.Main)
                  val pointerChange =
                    event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()

                  if (pointerChange == null) {
                    cancelled = true
                    break
                  }

                  if (!pointerChange.pressed) {
                    break
                  }

                  val dx = pointerChange.position.x - startX
                  val dy = pointerChange.position.y - startY
                  val absDx = abs(dx)
                  val absDy = abs(dy)

                  if (
                    !swipeTriggered &&
                      absDx >= horizontalSwipeThresholdPx &&
                      absDx > absDy * 1.6f &&
                      absDy <= maxVerticalDriftPx
                  ) {
                    swipeTriggered = true
                    pointerChange.consume()
                    if (dx < 0f) {
                      currentOnKeyAction(KeyAction.SwipeSpaceLeft)
                    } else {
                      currentOnKeyAction(KeyAction.SwipeSpaceRight)
                    }
                  }
                }

                if (isPressedState.value) isPressedState.value = false
                if (!swipeTriggered && !cancelled) {
                  currentOnKeyAction(KeyAction.Space)
                }
              } else {
                gestureActive = true
                longPressTriggered = false
                activeEditAction = null
                activeSecondaryHint = null
                if (timerRunnable != null) {
                  mainHandler?.removeCallbacks(timerRunnable)
                }

                if (spec.repeatable) {
                  currentOnKeyAction(spec.action)
                  if (timerRunnable != null) {
                    mainHandler?.postDelayed(timerRunnable, KEY_REPEAT_INITIAL_DELAY_MS)
                  }
                } else if (currentCutCopyPasteEnabled && spec.longPressEditAction != null) {
                  activeEditAction = spec.longPressEditAction
                  if (timerRunnable != null) {
                    mainHandler?.postDelayed(timerRunnable, KEY_LONG_PRESS_TIMEOUT_MS)
                  }
                } else if (spec.secondaryHint != null && currentOnLongPress != null) {
                  activeSecondaryHint = spec.secondaryHint
                  if (timerRunnable != null) {
                    mainHandler?.postDelayed(timerRunnable, KEY_LONG_PRESS_TIMEOUT_MS)
                  }
                }

                val up = waitForUpOrCancellation()
                gestureActive = false
                if (timerRunnable != null) {
                  mainHandler?.removeCallbacks(timerRunnable)
                }
                if (isPressedState.value) isPressedState.value = false

                if (up != null && !spec.repeatable && !longPressTriggered) {
                  currentOnKeyAction(spec.action)
                }
              }
            } finally {
              gestureActive = false
              if (timerRunnable != null) {
                mainHandler?.removeCallbacks(timerRunnable)
              }
              if (isPressedState.value) isPressedState.value = false
              currentRgbController?.onKeyRelease(rowIndex = rowIndex, colIndex = colIndex)
              currentKeyPressEffectController?.onKeyRelease(rowIndex = rowIndex, colIndex = colIndex)
            }
          }
        }
        .testTag("key_${spec.id}"),
    contentAlignment = Alignment.Center,
  ) {
    // Primary centered content
    val isCombiningPrimary = remember(displayText) { isBengaliCombiningLabel(displayText) }
    val primaryFontFamily =
      remember(displayText) {
        if (KeyboardTypography.isBengali(displayText) || KeyboardTypography.isDevanagari(displayText)) {
          BengaliFontFamily
        } else {
          FontFamily.Default
        }
      }

    Box(
      modifier = Modifier.fillMaxSize(),
      contentAlignment = Alignment.Center,
    ) {
      if (spec.role == KeyRole.SPACEBAR) {
        val indicatorColor =
          remember(palette.keyTextSecondary, isCustomBg) {
            if (isCustomBg) Color.White.copy(alpha = 0.6f)
            else palette.keyTextSecondary.copy(alpha = 0.5f)
          }
        val indicatorWidthDp =
          if (allocatedKeyWidthDp > 0f) {
            minOf(28f * heightScale, allocatedKeyWidthDp * 0.45f).coerceAtLeast(14f)
          } else {
            28f * heightScale
          }
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
          modifier = Modifier.padding(horizontal = 2.dp),
        ) {
          Text(
            text = displayText,
            color = if (isCustomBg) Color.White else palette.keyTextSecondary,
            fontSize = fontSize,
            fontFamily = primaryFontFamily,
            style = BaseCenteredTextStyle,
            maxLines = 1,
            softWrap = false,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
          )
          Spacer(modifier = Modifier.height((2f * heightScale).coerceIn(1f, 3f).dp))
          Box(
            modifier =
              Modifier.width(indicatorWidthDp.dp)
                .height((1.5f * heightScale).coerceAtLeast(1f).dp)
                .background(
                  indicatorColor,
                  SpacebarIndicatorShape,
                ),
          )
        }
      } else if (isCombiningPrimary) {
        BengaliCombiningMark(
          markString = displayText,
          color = textColor,
          fontSize = fontSize,
          modifier = Modifier.fillMaxSize(),
        )
      } else {
        Text(
          text = displayText,
          color = textColor,
          fontSize = fontSize,
          fontFamily = primaryFontFamily,
          style = BaseCenteredTextStyle,
          lineHeight = (fontSize.value * 1.15f).sp,
          maxLines = 1,
          softWrap = false,
          overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
          fontWeight =
            if (spec.role == KeyRole.FUNCTIONAL || spec.role == KeyRole.ACCENT) {
              FontWeight.SemiBold
            } else {
              FontWeight.Normal
            },
        )
      }
    }

    // Secondary hint at top-right
    if (topRightHint != null && spec.role == KeyRole.CHARACTER) {
      val isIndicHint =
        remember(topRightHint) {
          KeyboardTypography.isBengali(topRightHint) || KeyboardTypography.isDevanagari(topRightHint)
        }
      val isCombiningHint =
        remember(topRightHint) { isBengaliCombiningLabel(topRightHint) || topRightHint == "র্" }
      val hintFontSize =
        remember(topRightHint, heightScale, fontScale, allocatedKeyWidthDp) {
          KeyboardTypography.resolveResponsiveHintFontSize(
            hintText = topRightHint,
            heightScale = heightScale,
            fontScale = fontScale,
            allocatedKeyWidthDp = allocatedKeyWidthDp,
          )
        }
      val hintFontFamily = if (isIndicHint) BengaliFontFamily else FontFamily.Default
      val hintScale =
        if (isIndicHint) {
          KeyboardTypography.getBengaliControlledScale(heightScale)
        } else {
          heightScale
        }
      val isCompactKey = allocatedKeyWidthDp in 1f..30f
      val hintTopPad = if (isCompactKey) (1.2f * hintScale).dp else (2f * hintScale).dp
      val hintEndPad =
        if (isCompactKey) (1.6f * hintScale).coerceAtLeast(1.2f).dp
        else (3f * hintScale).coerceAtLeast(2.2f).dp

      val resolvedHintColor =
        if (isCustomBg) CustomBgHintColor else palette.keyTextSecondary
      Box(
        modifier =
          Modifier.align(Alignment.TopEnd)
            .padding(
              top = hintTopPad,
              end = hintEndPad,
            ),
      ) {
        if (isCombiningHint) {
          val markBoxSize = if (isCompactKey) (9.5f * hintScale).dp else (11f * hintScale).dp
          BengaliCombiningMark(
            markString = topRightHint,
            color = resolvedHintColor,
            fontSize = hintFontSize,
            modifier = Modifier.size(markBoxSize),
          )
        } else {
          Text(
            text = topRightHint,
            color = resolvedHintColor,
            fontSize = hintFontSize,
            fontFamily = hintFontFamily,
            style = BaseCenteredTextStyle,
            maxLines = 1,
            softWrap = false,
          )
        }
      }
    }
  }
}
