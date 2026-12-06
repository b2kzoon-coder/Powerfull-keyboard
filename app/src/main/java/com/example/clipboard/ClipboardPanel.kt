package com.example.clipboard

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.theme.KeyboardPalette

private val ClipboardCardShape = RoundedCornerShape(10.dp)
private val ClipboardOverlayModalShape = RoundedCornerShape(12.dp)
private val ClipboardChipShape = RoundedCornerShape(8.dp)
private val DestructiveRed = Color(0xFFEF5350)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ClipboardPanel(
  entries: List<ClipboardEntry>,
  palette: KeyboardPalette,
  panelHeight: Dp,
  onPasteClip: (String) -> Unit,
  onTogglePin: (Long) -> Unit,
  onDeleteClip: (Long) -> Unit,
  onClearUnpinned: () -> Unit,
  onClose: () -> Unit,
  modifier: Modifier = Modifier,
  onEditClip: (Long, String) -> Unit = { _, _ -> },
  onClearAll: () -> Unit = onClearUnpinned,
  autoDeleteDuration: ClipboardAutoDeleteDuration = ClipboardAutoDeleteDuration.DEFAULT,
  onSelectAutoDeleteDuration: (ClipboardAutoDeleteDuration) -> Unit = {},
  editingEntryId: Long? = null,
  editingTextFieldValue: TextFieldValue? = null,
  onStartEditEntry: ((ClipboardEntry) -> Unit)? = null,
  onUpdateEditTextFieldValue: ((TextFieldValue) -> Unit)? = null,
  onCancelEditEntry: (() -> Unit)? = null,
  onSaveEditEntry: ((Long, String) -> Unit)? = null,
  onPurgeExpired: () -> Unit = {},
) {
  val currentOnPurgeExpired by rememberUpdatedState(onPurgeExpired)
  DisposableEffect(entries) {
    currentOnPurgeExpired()
    val hasExpirableUnpinned = entries.any { !it.isPinned && it.expiresAtMillis != null }
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val tickRunnable =
      object : Runnable {
        override fun run() {
          currentOnPurgeExpired()
          handler.postDelayed(this, 1_000L)
        }
      }
    if (hasExpirableUnpinned) {
      handler.postDelayed(tickRunnable, 1_000L)
    }
    onDispose {
      handler.removeCallbacksAndMessages(null)
    }
  }

  var showDurationMenu by remember { mutableStateOf(false) }
  var showDeleteAllConfirm by remember { mutableStateOf(false) }
  var contextMenuEntryId by remember { mutableStateOf<Long?>(null) }

  var internalEditingEntryId by remember { mutableStateOf<Long?>(null) }
  var internalEditingFieldValue by remember {
    mutableStateOf(TextFieldValue(text = "", selection = TextRange.Zero))
  }

  val effectiveEditingEntryId = editingEntryId ?: internalEditingEntryId
  val effectiveEditingFieldValue = editingTextFieldValue ?: internalEditingFieldValue

  val beginEditing: (ClipboardEntry) -> Unit = { entry ->
    showDurationMenu = false
    contextMenuEntryId = null
    showDeleteAllConfirm = false
    val initialValue =
      TextFieldValue(
        text = entry.text,
        selection = TextRange(entry.text.length),
      )
    if (onStartEditEntry != null) {
      onStartEditEntry(entry)
    } else {
      internalEditingEntryId = entry.id
      internalEditingFieldValue = initialValue
    }
  }

  val updateEditingValue: (TextFieldValue) -> Unit = { newValue ->
    if (onUpdateEditTextFieldValue != null) {
      onUpdateEditTextFieldValue(newValue)
    } else {
      internalEditingFieldValue = newValue
    }
  }

  val cancelEditing: () -> Unit = {
    if (onCancelEditEntry != null) {
      onCancelEditEntry()
    } else {
      internalEditingEntryId = null
      internalEditingFieldValue = TextFieldValue("")
    }
  }

  val saveEditing: (Long, String) -> Unit = { targetId, updatedText ->
    if (onSaveEditEntry != null) {
      onSaveEditEntry(targetId, updatedText)
    } else {
      internalEditingEntryId = null
      internalEditingFieldValue = TextFieldValue("")
      onEditClip(targetId, updatedText)
    }
  }

  val activeContextEntry =
    remember(entries, contextMenuEntryId) {
      contextMenuEntryId?.let { targetId -> entries.firstOrNull { it.id == targetId } }
    }
  val activeEditingEntry =
    remember(entries, effectiveEditingEntryId) {
      effectiveEditingEntryId?.let { targetId -> entries.firstOrNull { it.id == targetId } }
    }

  Box(
    modifier =
      modifier
        .fillMaxWidth()
        .height(panelHeight)
        .background(palette.keyboardBackground)
        .testTag("clipboard_panel")
  ) {
    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
      // Top Header Bar: Back Button + Title ("Clipboard (N)") | Auto-Delete Duration Selector + Delete All
      Row(
        modifier = Modifier.fillMaxWidth().height(34.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier =
            Modifier.clip(RoundedCornerShape(6.dp))
              .clickable(onClick = onClose)
              .padding(horizontal = 8.dp, vertical = 4.dp)
              .testTag("clipboard_back_button"),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.cd_close_panel),
            tint = palette.keyTextPrimary,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = "Clipboard (${entries.size})",
            color = palette.keyTextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 6.dp).testTag("clipboard_title_count"),
          )
        }

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          // Auto-Delete Duration Selector Pill
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            modifier =
              Modifier.clip(ClipboardChipShape)
                .background(
                  if (showDurationMenu) {
                    palette.accentKeyBackground.copy(alpha = 0.22f)
                  } else {
                    palette.keyBackground
                  }
                )
                .border(
                  width = 1.dp,
                  color =
                    if (showDurationMenu) {
                      palette.accentKeyBackground
                    } else {
                      palette.dividerColor.copy(alpha = 0.5f)
                    },
                  shape = ClipboardChipShape,
                )
                .clickable {
                  contextMenuEntryId = null
                  showDeleteAllConfirm = false
                  showDurationMenu = !showDurationMenu
                }
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag("clipboard_duration_selector"),
          ) {
            Icon(
              imageVector = Icons.Outlined.History,
              contentDescription = stringResource(R.string.clipboard_auto_delete_label),
              tint = palette.accentKeyBackground,
              modifier = Modifier.size(14.dp),
            )
            Text(
              text = autoDeleteDuration.shortLabel,
              color = palette.keyTextPrimary,
              fontSize = 11.5.sp,
              fontWeight = FontWeight.SemiBold,
              maxLines = 1,
            )
            Icon(
              imageVector = Icons.Default.ArrowDropDown,
              contentDescription = null,
              tint = palette.keyTextSecondary,
              modifier = Modifier.size(15.dp),
            )
          }

          // Delete All Button (opens confirmation dialog when items exist)
          if (entries.isNotEmpty()) {
            Box(
              modifier =
                Modifier.clip(RoundedCornerShape(6.dp))
                  .background(palette.keyBackground)
                  .clickable {
                    showDurationMenu = false
                    contextMenuEntryId = null
                    showDeleteAllConfirm = true
                  }
                  .padding(horizontal = 8.dp, vertical = 4.dp)
                  .testTag("clipboard_clear_button"),
              contentAlignment = Alignment.Center,
            ) {
              Icon(
                imageVector = Icons.Default.DeleteSweep,
                contentDescription = stringResource(R.string.clipboard_action_delete_all),
                tint = palette.keyTextSecondary,
                modifier = Modifier.size(18.dp),
              )
            }
          }
        }
      }

      // Main Clipboard Content Area: Responsive 2-Column Grid of Compact Cards
      if (entries.isEmpty()) {
        Box(
          modifier = Modifier.fillMaxSize(),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = stringResource(R.string.clipboard_empty),
            color = palette.keyTextSecondary,
            fontSize = 13.sp,
            modifier = Modifier.testTag("clipboard_empty_text"),
          )
        }
      } else {
        LazyVerticalGrid(
          columns = GridCells.Fixed(2),
          modifier = Modifier.fillMaxSize().testTag("clipboard_grid"),
          contentPadding = PaddingValues(vertical = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          items(items = entries, key = { it.id }) { item ->
            val cardBorderColor =
              if (item.isPinned) {
                palette.accentKeyBackground.copy(alpha = 0.72f)
              } else {
                palette.dividerColor.copy(alpha = 0.32f)
              }
            val cardBgColor =
              if (item.isPinned) {
                palette.keyBackground
              } else {
                palette.keyBackground.copy(alpha = 0.92f)
              }

            Column(
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 58.dp)
                  .clip(ClipboardCardShape)
                  .background(cardBgColor)
                  .border(1.dp, cardBorderColor, ClipboardCardShape)
                  .combinedClickable(
                    onClick = { onPasteClip(item.text) },
                    onLongClick = {
                      showDurationMenu = false
                      showDeleteAllConfirm = false
                      contextMenuEntryId = item.id
                    },
                  )
                  .padding(horizontal = 9.dp, vertical = 7.dp)
                  .testTag("clipboard_item_${item.id}"),
              verticalArrangement = Arrangement.SpaceBetween,
            ) {
              // Card Text Preview (supports multiline and long text truncation)
              Text(
                text = item.text,
                color = palette.keyTextPrimary,
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
              )

              // Pinned Status Indicator Badge (inline action icons removed; actions are in Long Press Menu)
              if (item.isPinned) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(3.dp),
                  modifier =
                    Modifier.padding(top = 4.dp)
                      .testTag("clipboard_pinned_indicator_${item.id}"),
                ) {
                  Icon(
                    imageVector = Icons.Filled.PushPin,
                    contentDescription = null,
                    tint = palette.accentKeyBackground,
                    modifier = Modifier.size(11.dp),
                  )
                  Text(
                    text = stringResource(R.string.clipboard_pinned_badge),
                    color = palette.accentKeyBackground,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                  )
                }
              }
            }
          }
        }
      }
    }

    // =========================================================================
    // OVERLAY 1: AUTO-DELETE DURATION POPUP MENU (7 RETENTION OPTIONS)
    // =========================================================================
    if (showDurationMenu) {
      ClipboardScrimOverlay(
        onDismiss = { showDurationMenu = false },
      ) {
        Column(
          modifier =
            Modifier.fillMaxWidth(0.88f)
              .clip(ClipboardOverlayModalShape)
              .background(palette.keyboardBackground)
              .border(1.dp, palette.dividerColor.copy(alpha = 0.6f), ClipboardOverlayModalShape)
              .padding(horizontal = 10.dp, vertical = 8.dp)
              .testTag("clipboard_duration_menu"),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "Clipboard Auto-delete Duration",
              color = palette.keyTextPrimary,
              fontSize = 12.5.sp,
              fontWeight = FontWeight.Bold,
            )
            Text(
              text = "Pinned items never expire",
              color = palette.accentKeyBackground,
              fontSize = 10.5.sp,
              fontWeight = FontWeight.Medium,
            )
          }

          Column(
            modifier =
              Modifier.fillMaxWidth()
                .heightIn(max = (panelHeight - 54.dp).coerceAtLeast(110.dp))
                .verticalScroll(rememberScrollState())
                .testTag("clipboard_duration_options_list"),
            verticalArrangement = Arrangement.spacedBy(3.dp),
          ) {
            ClipboardAutoDeleteDuration.entries.forEach { option ->
              val isSelected = option == autoDeleteDuration
              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                      if (isSelected) {
                        palette.accentKeyBackground.copy(alpha = 0.20f)
                      } else {
                        palette.keyBackground
                      }
                    )
                    .clickable {
                      onSelectAutoDeleteDuration(option)
                      showDurationMenu = false
                    }
                    .padding(horizontal = 10.dp, vertical = 7.dp)
                    .testTag("clipboard_duration_option_${option.key}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Text(
                  text = option.displayLabel,
                  color = if (isSelected) palette.accentKeyBackground else palette.keyTextPrimary,
                  fontSize = 12.sp,
                  fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                )
                if (isSelected) {
                  Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = palette.accentKeyBackground,
                    modifier = Modifier.size(16.dp),
                  )
                }
              }
            }
          }
        }
      }
    }

    // =========================================================================
    // OVERLAY 2: LONG-PRESS CONTEXT MENU (PASTE, PIN/UNPIN, EDIT, DELETE)
    // =========================================================================
    if (activeContextEntry != null) {
      ClipboardScrimOverlay(
        onDismiss = { contextMenuEntryId = null },
      ) {
        Column(
          modifier =
            Modifier.fillMaxWidth(0.88f)
              .clip(ClipboardOverlayModalShape)
              .background(palette.keyboardBackground)
              .border(1.dp, palette.dividerColor.copy(alpha = 0.65f), ClipboardOverlayModalShape)
              .padding(horizontal = 12.dp, vertical = 10.dp)
              .testTag("clipboard_context_menu"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = activeContextEntry.text,
            color = palette.keyTextSecondary,
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            // 1. Paste
            ContextActionButton(
              label = stringResource(R.string.clipboard_action_paste),
              icon = Icons.Default.ContentPaste,
              tint = palette.keyTextPrimary,
              backgroundColor = palette.keyBackground,
              tag = "clipboard_context_paste",
              modifier = Modifier.weight(1f),
              onClick = {
                val textToPaste = activeContextEntry.text
                contextMenuEntryId = null
                onPasteClip(textToPaste)
              },
            )

            // 2. Pin / Unpin
            val isPinned = activeContextEntry.isPinned
            ContextActionButton(
              label =
                if (isPinned) {
                  stringResource(R.string.clipboard_action_unpin)
                } else {
                  stringResource(R.string.clipboard_action_pin)
                },
              icon = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
              tint = if (isPinned) palette.accentKeyBackground else palette.keyTextPrimary,
              backgroundColor = palette.keyBackground,
              tag = "clipboard_context_pin",
              modifier = Modifier.weight(1f),
              onClick = {
                val targetId = activeContextEntry.id
                contextMenuEntryId = null
                onTogglePin(targetId)
              },
            )

            // 3. Edit
            ContextActionButton(
              label = stringResource(R.string.clipboard_action_edit),
              icon = Icons.Default.Edit,
              tint = palette.keyTextPrimary,
              backgroundColor = palette.keyBackground,
              tag = "clipboard_context_edit",
              modifier = Modifier.weight(1f),
              onClick = {
                val target = activeContextEntry
                contextMenuEntryId = null
                beginEditing(target)
              },
            )

            // 4. Delete
            ContextActionButton(
              label = stringResource(R.string.clipboard_action_delete),
              icon = Icons.Default.Delete,
              tint = DestructiveRed,
              backgroundColor = palette.keyBackground,
              tag = "clipboard_context_delete",
              modifier = Modifier.weight(1f),
              onClick = {
                val targetId = activeContextEntry.id
                contextMenuEntryId = null
                onDeleteClip(targetId)
              },
            )
          }
        }
      }
    }

    // =========================================================================
    // OVERLAY 3: EDIT CLIPBOARD ITEM DIALOG (AUTO-FOCUS, VISIBLE BLINKING CURSOR, TAP & DRAG POSITIONING)
    // =========================================================================
    if (activeEditingEntry != null) {
      val editFocusRequester = remember { FocusRequester() }
      val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
      val keyboardController = LocalSoftwareKeyboardController.current
      val hostView = androidx.compose.ui.platform.LocalView.current
      val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
      var isEditFieldFocused by remember(activeEditingEntry.id) { mutableStateOf(true) }
      var editTextLayoutResult by remember(activeEditingEntry.id) {
        mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null)
      }
      var cursorBlinkVisible by remember(
        activeEditingEntry.id,
        effectiveEditingFieldValue.text,
        effectiveEditingFieldValue.selection,
      ) {
        mutableStateOf(true)
      }

      val editSelectionColors =
        remember(palette.accentKeyBackground) {
          androidx.compose.foundation.text.selection.TextSelectionColors(
            handleColor = palette.accentKeyBackground,
            backgroundColor = palette.accentKeyBackground.copy(alpha = 0.35f),
          )
        }

      // Explicitly transfer input focus from any underlying search/panel field to the Edit TextField
      LaunchedEffect(activeEditingEntry.id) {
        try {
          focusManager.clearFocus(force = true)
          hostView.isFocusable = true
          hostView.isFocusableInTouchMode = true
          hostView.requestFocus()
          editFocusRequester.requestFocus()
          isEditFieldFocused = true
          keyboardController?.show()
        } catch (_: Throwable) {}
      }

      // Blinking cursor timer (resets to solid visible immediately whenever text or cursor moves)
      LaunchedEffect(
        activeEditingEntry.id,
        isEditFieldFocused,
        effectiveEditingFieldValue.text,
        effectiveEditingFieldValue.selection,
      ) {
        cursorBlinkVisible = true
        if (!isEditFieldFocused) return@LaunchedEffect
        while (true) {
          kotlinx.coroutines.delay(530L)
          cursorBlinkVisible = !cursorBlinkVisible
        }
      }

      val currentEffectiveValue by androidx.compose.runtime.rememberUpdatedState(effectiveEditingFieldValue)
      val currentUpdateEditingValue by androidx.compose.runtime.rememberUpdatedState(updateEditingValue)

      ClipboardScrimOverlay(
        onDismiss = cancelEditing,
      ) {
        Column(
          modifier =
            Modifier.fillMaxWidth(0.94f)
              .clip(ClipboardOverlayModalShape)
              .background(palette.keyboardBackground)
              .border(1.dp, palette.dividerColor.copy(alpha = 0.65f), ClipboardOverlayModalShape)
              .padding(horizontal = 10.dp, vertical = 6.dp)
              .testTag("clipboard_edit_dialog"),
          verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Text(
                text = stringResource(R.string.clipboard_edit_title),
                color = palette.keyTextPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
              )
              if (activeEditingEntry.isPinned) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                  Icon(
                    imageVector = Icons.Filled.PushPin,
                    contentDescription = null,
                    tint = palette.accentKeyBackground,
                    modifier = Modifier.size(11.dp),
                  )
                  Text(
                    text = stringResource(R.string.clipboard_pinned_badge),
                    color = palette.accentKeyBackground,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                  )
                }
              }
            }

            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              Box(
                modifier =
                  Modifier.clip(RoundedCornerShape(6.dp))
                    .background(palette.keyBackground)
                    .clickable(onClick = cancelEditing)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("clipboard_edit_cancel"),
                contentAlignment = Alignment.Center,
              ) {
                Text(
                  text = stringResource(R.string.clipboard_edit_cancel),
                  color = palette.keyTextSecondary,
                  fontSize = 11.5.sp,
                  fontWeight = FontWeight.SemiBold,
                )
              }

              val canSave = effectiveEditingFieldValue.text.trim().isNotEmpty()
              Box(
                modifier =
                  Modifier.clip(RoundedCornerShape(6.dp))
                    .background(
                      if (canSave) {
                        palette.accentKeyBackground
                      } else {
                        palette.keyBackground
                      }
                    )
                    .clickable(enabled = canSave) {
                      saveEditing(activeEditingEntry.id, effectiveEditingFieldValue.text)
                    }
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .testTag("clipboard_edit_save"),
                contentAlignment = Alignment.Center,
              ) {
                Text(
                  text = stringResource(R.string.clipboard_edit_save),
                  color = if (canSave) palette.accentKeyText else palette.keyTextSecondary,
                  fontSize = 11.5.sp,
                  fontWeight = FontWeight.Bold,
                )
              }
            }
          }

          Box(
            modifier =
              Modifier.fillMaxWidth()
                .heightIn(min = 38.dp, max = (panelHeight - 42.dp).coerceAtLeast(42.dp))
                .clip(RoundedCornerShape(8.dp))
                .background(palette.keyBackground)
                .border(1.dp, palette.accentKeyBackground.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
          ) {
            androidx.compose.runtime.CompositionLocalProvider(
              androidx.compose.foundation.text.selection.LocalTextSelectionColors provides editSelectionColors,
            ) {
              BasicTextField(
                value = effectiveEditingFieldValue,
                onValueChange = updateEditingValue,
                onTextLayout = { layoutResult -> editTextLayoutResult = layoutResult },
                textStyle =
                  TextStyle(
                    color = palette.keyTextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                    fontFamily = com.example.ui.theme.BengaliFontFamily,
                  ),
                cursorBrush = SolidColor(palette.accentKeyBackground),
                modifier =
                  Modifier.fillMaxWidth()
                    .focusRequester(editFocusRequester)
                    .onFocusChanged { focusState ->
                      if (focusState.isFocused) {
                        isEditFieldFocused = true
                      }
                    }
                    .pointerInput(activeEditingEntry.id) {
                      // Observe touch down & drag in Initial pass without consuming so BasicTextField's
                      // native selection/handles work when window focus is active AND tap/drag cursor
                      // placement works reliably even inside an IME window where isWindowFocused is false.
                      awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        isEditFieldFocused = true
                        try {
                          editFocusRequester.requestFocus()
                        } catch (_: Throwable) {}
                        if (!windowInfo.isWindowFocused) {
                          val layout = editTextLayoutResult
                          if (layout != null) {
                            val currentVal = currentEffectiveValue
                            val textLen = currentVal.text.length
                            val anchorOffset = layout.getOffsetForPosition(down.position).coerceIn(0, textLen)
                            currentUpdateEditingValue(
                              currentVal.copy(
                                selection = TextRange(anchorOffset),
                                composition = null,
                              )
                            )
                            var isDragging = false
                            while (true) {
                              val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                              val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                              if (change == null || !change.pressed) break
                              val dragDistance = (change.position - down.position).getDistance()
                              if (dragDistance > 6f || isDragging) {
                                isDragging = true
                                val currentLayout = editTextLayoutResult ?: layout
                                val latestVal = currentEffectiveValue
                                val dragOffset =
                                  currentLayout
                                    .getOffsetForPosition(change.position)
                                    .coerceIn(0, latestVal.text.length)
                                currentUpdateEditingValue(
                                  latestVal.copy(
                                    selection = TextRange(dragOffset),
                                    composition = null,
                                  )
                                )
                              }
                            }
                          }
                        }
                      }
                    }
                    .drawWithContent {
                      val layout = editTextLayoutResult
                      val sel = effectiveEditingFieldValue.selection
                      val textLen = effectiveEditingFieldValue.text.length
                      val start = sel.min.coerceIn(0, textLen)
                      val end = sel.max.coerceIn(0, textLen)

                      // If the IME window does not hold Android window focus (isWindowFocused == false),
                      // Compose's internal cursor and selection highlight are suppressed; draw them here
                      // using the exact TextLayoutResult metrics so the blinking caret and selection are
                      // always visible!
                      if (layout != null && isEditFieldFocused && !windowInfo.isWindowFocused && start != end) {
                        val selectionPath = layout.getPathForRange(start, end)
                        drawPath(
                          path = selectionPath,
                          color = palette.accentKeyBackground.copy(alpha = 0.35f),
                        )
                      }

                      drawContent()

                      if (layout != null && isEditFieldFocused && start == end && (!windowInfo.isWindowFocused || cursorBlinkVisible)) {
                        if (cursorBlinkVisible && !windowInfo.isWindowFocused) {
                          val cursorRect = layout.getCursorRect(start)
                          val cursorWidthPx = 2.dp.toPx()
                          val cursorX =
                            cursorRect.left.coerceIn(
                              0f,
                              (size.width - cursorWidthPx).coerceAtLeast(0f),
                            )
                          val cursorTop = cursorRect.top
                          val cursorBottom =
                            if (cursorRect.height > 1f) cursorRect.bottom else (cursorTop + 16.dp.toPx())
                          drawLine(
                            color = palette.accentKeyBackground,
                            start = androidx.compose.ui.geometry.Offset(cursorX + cursorWidthPx / 2f, cursorTop),
                            end = androidx.compose.ui.geometry.Offset(cursorX + cursorWidthPx / 2f, cursorBottom),
                            strokeWidth = cursorWidthPx,
                          )
                          // Draw a subtle teardown cursor handle indicator below the caret line
                          val handleRadius = 3.2.dp.toPx()
                          drawCircle(
                            color = palette.accentKeyBackground,
                            radius = handleRadius,
                            center =
                              androidx.compose.ui.geometry.Offset(
                                x = cursorX + cursorWidthPx / 2f,
                                y = (cursorBottom + handleRadius * 0.75f).coerceAtMost(size.height),
                              ),
                          )
                        }
                      }
                    }
                    .testTag("clipboard_edit_input"),
              )
            }
          }
        }
      }
    }

    // =========================================================================
    // OVERLAY 4: DELETE ALL CONFIRMATION DIALOG
    // =========================================================================
    if (showDeleteAllConfirm) {
      ClipboardScrimOverlay(
        onDismiss = { showDeleteAllConfirm = false },
      ) {
        Column(
          modifier =
            Modifier.fillMaxWidth(0.88f)
              .clip(ClipboardOverlayModalShape)
              .background(palette.keyboardBackground)
              .border(1.dp, palette.dividerColor.copy(alpha = 0.65f), ClipboardOverlayModalShape)
              .padding(horizontal = 14.dp, vertical = 12.dp)
              .testTag("clipboard_delete_all_dialog"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = stringResource(R.string.clipboard_delete_all_title),
            color = palette.keyTextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
          )
          Text(
            text = stringResource(R.string.clipboard_delete_all_message),
            color = palette.keyTextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Box(
              modifier =
                Modifier.clip(RoundedCornerShape(8.dp))
                  .background(palette.keyBackground)
                  .clickable { showDeleteAllConfirm = false }
                  .padding(horizontal = 14.dp, vertical = 6.dp)
                  .testTag("clipboard_delete_all_cancel"),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = stringResource(R.string.clipboard_edit_cancel),
                color = palette.keyTextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
              )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Box(
              modifier =
                Modifier.clip(RoundedCornerShape(8.dp))
                  .background(DestructiveRed)
                  .clickable {
                    showDeleteAllConfirm = false
                    onClearAll()
                  }
                  .padding(horizontal = 14.dp, vertical = 6.dp)
                  .testTag("clipboard_delete_all_confirm"),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = stringResource(R.string.clipboard_action_delete_all),
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ClipboardScrimOverlay(
  onDismiss: () -> Unit,
  content: @Composable () -> Unit,
) {
  val scrimInteraction = remember { MutableInteractionSource() }
  Box(
    modifier = Modifier.fillMaxSize(),
    contentAlignment = Alignment.Center,
  ) {
    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(Color.Black.copy(alpha = 0.58f))
          .clickable(
            interactionSource = scrimInteraction,
            indication = null,
            onClick = onDismiss,
          ),
    )
    content()
  }
}

@Composable
private fun ContextActionButton(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  tint: Color,
  backgroundColor: Color,
  tag: String,
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
) {
  Column(
    modifier =
      modifier
        .clip(RoundedCornerShape(8.dp))
        .background(backgroundColor)
        .clickable(onClick = onClick)
        .padding(vertical = 8.dp, horizontal = 4.dp)
        .testTag(tag),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Box(
      modifier =
        Modifier.size(28.dp)
          .clip(CircleShape)
          .background(tint.copy(alpha = 0.14f)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = label,
        tint = tint,
        modifier = Modifier.size(16.dp),
      )
    }
    Text(
      text = label,
      color = tint,
      fontSize = 11.sp,
      fontWeight = FontWeight.SemiBold,
      maxLines = 1,
    )
  }
}
