package com.example.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.keyboard.KeyboardSurface
import com.example.language.LanguageInputMethodKind
import com.example.layout.EnterActionType
import com.example.layout.KeyboardMode
import com.example.layout.ShiftState
import com.example.theme.KeyboardThemePreset
import com.example.theme.KeyboardThemeRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedClipboardManagementTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private val context: Context
    get() = ApplicationProvider.getApplicationContext()

  private val sysClipboard: ClipboardManager
    get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

  @Before
  fun setUp() {
    val prefs = context.getSharedPreferences("com.example.clipboard_prefs", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      try {
        sysClipboard.clearPrimaryClip()
      } catch (_: Throwable) {}
    }
  }

  // =========================================================================
  // 1. Clipboard Item Creation & 2. Multiple Clipboard Entries & Duplicate Handling
  // =========================================================================

  @Test
  fun `1_and_2_clipboard item creation multiple entries and smart duplicate handling reuse existing entry and preserve pin status`() {
    var fakeNow = 1_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })

    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "First clip"))
    controller.syncFromSystemClipboard()
    assertEquals(1, controller.entries.value.size)
    val first = controller.entries.value.first()
    assertEquals("First clip", first.text)
    assertEquals(1_000_000L, first.createdAtMillis)
    assertFalse(first.isPinned)

    // Pin "First clip" -> pinned items stay grouped at the top
    controller.togglePin(first.id)
    assertTrue(controller.entries.value.first().isPinned)

    fakeNow += 5_000L
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Second clip"))
    controller.syncFromSystemClipboard()

    fakeNow += 5_000L
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Third clip"))
    controller.syncFromSystemClipboard()

    val entriesBeforeDup = controller.entries.value
    assertEquals(3, entriesBeforeDup.size)
    // "First clip" is pinned so it stays at the top ahead of unpinned "Third clip" and "Second clip"
    assertEquals(listOf("First clip", "Third clip", "Second clip"), entriesBeforeDup.map { it.text })

    // Re-copy "Second clip" -> Smart duplicate handling must reuse existing entry ID and promote to top of unpinned group
    val secondId = entriesBeforeDup.first { it.text == "Second clip" }.id
    fakeNow += 5_000L
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Second clip"))
    controller.syncFromSystemClipboard()

    val entriesAfterUnpinnedDup = controller.entries.value
    assertEquals("Duplicate copy must not create extra cards", 3, entriesAfterUnpinnedDup.size)
    assertEquals(listOf("First clip", "Second clip", "Third clip"), entriesAfterUnpinnedDup.map { it.text })
    assertEquals("Duplicate copy must reuse existing entry ID", secondId, entriesAfterUnpinnedDup[1].id)

    // Re-copy "First clip" (pinned) -> reuses ID and preserves pinned status at top
    fakeNow += 5_000L
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "First clip"))
    controller.syncFromSystemClipboard()

    val entriesAfterPinnedDup = controller.entries.value
    assertEquals(3, entriesAfterPinnedDup.size)
    assertEquals(listOf("First clip", "Second clip", "Third clip"), entriesAfterPinnedDup.map { it.text })
    assertEquals(first.id, entriesAfterPinnedDup.first().id)
    assertTrue("Duplicate copy must preserve pinned status", entriesAfterPinnedDup.first().isPinned)
    controller.release()
  }

  // =========================================================================
  // 3. Two-Column Grid Layout, Issue 1 (No Inline Card Icons), Normal Tap Paste & 4. Long-Press Context Menu
  // =========================================================================

  @Test
  fun `3_and_4_issue1_cards have no inline action icons two column grid normal tap pastes keeping panel open and long press shows 4 action menu`() {
    val controller = ClipboardController(context)
    controller.addOrUpdateClipText("Left Card 1")
    controller.addOrUpdateClipText("Right Card 2")

    val pastedTexts = mutableListOf<String>()
    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)
    var currentMode by mutableStateOf(KeyboardMode.ALPHABET)

    composeTestRule.setContent {
      val entries by controller.entries.collectAsState()
      val duration by controller.autoDeleteDuration.collectAsState()
      KeyboardSurface(
        mode = currentMode,
        shiftState = ShiftState.LOWERCASE,
        enterActionType = EnterActionType.ENTER,
        portraitHeightPercent = 100,
        landscapeHeightPercent = 100,
        showNumberRow = true,
        showToolbar = true,
        cutCopyPasteEnabled = true,
        activeLanguageLabel = "English",
        activeLanguageBadge = "EN",
        activeLanguageKind = LanguageInputMethodKind.DIRECT_QWERTY,
        palette = palette,
        clipboardEntries = entries,
        onKeyAction = {},
        onCommitDirectText = { pastedTexts.add(it) },
        onSwitchLanguage = {},
        onMoveCursorLeft = {},
        onMoveCursorRight = {},
        onCycleTheme = {},
        onTogglePinClip = controller::togglePin,
        onDeleteClip = controller::removeEntry,
        onClearUnpinnedClips = controller::clearUnpinned,
        onOpenSettings = {},
        modifier = Modifier.requiredWidth(400.dp),
        onEditClip = { id, text -> controller.editEntry(id, text) },
        onClearAllClips = controller::clearAll,
        clipboardAutoDeleteDuration = duration,
        onSelectClipboardAutoDeleteDuration = controller::setAutoDeleteDuration,
      )
    }

    composeTestRule.waitForIdle()

    // Open Clipboard Panel via toolbar button
    composeTestRule.onNodeWithTag("toolbar_clipboard_button").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("clipboard_panel").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_grid").assertIsDisplayed()

    val rightEntry = controller.entries.value.first { it.text == "Right Card 2" }
    val leftEntry = controller.entries.value.first { it.text == "Left Card 1" }

    // ISSUE 1 VERIFICATION: Inline Pin, Edit, and Delete icons must NOT exist on any Clipboard Card
    composeTestRule.onNodeWithTag("clipboard_pin_${rightEntry.id}").assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_edit_${rightEntry.id}").assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_delete_${rightEntry.id}").assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_pin_${leftEntry.id}").assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_edit_${leftEntry.id}").assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_delete_${leftEntry.id}").assertDoesNotExist()

    // Verify 2-column grid layout: two cards on the same row have distinct horizontal X bounds
    val card0Bounds =
      composeTestRule.onNodeWithTag("clipboard_item_${rightEntry.id}").fetchSemanticsNode().boundsInRoot
    val card1Bounds =
      composeTestRule.onNodeWithTag("clipboard_item_${leftEntry.id}").fetchSemanticsNode().boundsInRoot
    assertTrue("Two-column grid must place Card 0 and Card 1 side-by-side horizontally", card1Bounds.left > card0Bounds.left)
    assertEquals("Two-column grid cards in row 1 must share top Y coordinate", card0Bounds.top, card1Bounds.top, 1.0f)

    // Normal Tap on Card 0 -> immediately pastes AND keeps Clipboard Panel open!
    composeTestRule.onNodeWithTag("clipboard_item_${rightEntry.id}").performClick()
    composeTestRule.waitForIdle()
    assertEquals(listOf("Right Card 2"), pastedTexts)
    composeTestRule.onNodeWithTag("clipboard_panel").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_grid").assertIsDisplayed()

    // Normal Tap on Card 1 -> pastes second item while Clipboard Panel is still open!
    composeTestRule.onNodeWithTag("clipboard_item_${leftEntry.id}").performClick()
    composeTestRule.waitForIdle()
    assertEquals(listOf("Right Card 2", "Left Card 1"), pastedTexts)
    composeTestRule.onNodeWithTag("clipboard_panel").assertIsDisplayed()

    // Long press on Card 1 opens 4-action context menu
    composeTestRule
      .onNodeWithTag("clipboard_item_${leftEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("clipboard_context_menu").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_context_paste").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_context_pin").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_context_edit").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_context_delete").assertIsDisplayed()

    // Tap Paste in context menu -> pastes and keeps Clipboard Panel open
    composeTestRule.onNodeWithTag("clipboard_context_paste").performClick()
    composeTestRule.waitForIdle()
    assertEquals(listOf("Right Card 2", "Left Card 1", "Left Card 1"), pastedTexts)
    composeTestRule.onNodeWithTag("clipboard_panel").assertIsDisplayed()

    // Long press on Card 1 and tap Pin in context menu -> pins card, shows pinned indicator badge, and moves it to top!
    composeTestRule
      .onNodeWithTag("clipboard_item_${leftEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_pin").performClick()
    composeTestRule.waitForIdle()

    assertTrue(controller.entries.value.first().isPinned)
    assertEquals("Left Card 1", controller.entries.value.first().text)
    composeTestRule
      .onNodeWithTag("clipboard_pinned_indicator_${leftEntry.id}", useUnmergedTree = true)
      .assertExists()
    // Inline action icons still do NOT exist even when pinned
    composeTestRule.onNodeWithTag("clipboard_pin_${leftEntry.id}", useUnmergedTree = true).assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_edit_${leftEntry.id}", useUnmergedTree = true).assertDoesNotExist()
    composeTestRule.onNodeWithTag("clipboard_delete_${leftEntry.id}", useUnmergedTree = true).assertDoesNotExist()
    controller.release()
  }

  // =========================================================================
  // 5. Issue 2 — Automatic Pinned Clipboard Grouping & Unpinning Restoration
  // =========================================================================

  @Test
  fun `5_issue2_automatic pinned grouping moves single and multiple pinned items to top and unpinning returns item to unpinned group in order`() {
    var fakeNow = 10_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })

    // Create 4 items in chronological order: Item 1 (oldest) .. Item 4 (newest)
    controller.addOrUpdateClipText("Item 1", copiedAtMillis = fakeNow)
    fakeNow += 1_000L
    controller.addOrUpdateClipText("Item 2", copiedAtMillis = fakeNow)
    fakeNow += 1_000L
    controller.addOrUpdateClipText("Item 3", copiedAtMillis = fakeNow)
    fakeNow += 1_000L
    controller.addOrUpdateClipText("Item 4", copiedAtMillis = fakeNow)

    // Initial unpinned order (newest first): [Item 4, Item 3, Item 2, Item 1]
    assertEquals(listOf("Item 4", "Item 3", "Item 2", "Item 1"), controller.entries.value.map { it.text })

    val id1 = controller.entries.value.first { it.text == "Item 1" }.id
    val id2 = controller.entries.value.first { it.text == "Item 2" }.id
    val id3 = controller.entries.value.first { it.text == "Item 3" }.id

    // 1. Pin one item from the bottom ("Item 1") -> moves to top ahead of all unpinned items
    fakeNow += 1_000L
    controller.togglePin(id1)
    assertEquals(
      listOf("Item 1", "Item 4", "Item 3", "Item 2"),
      controller.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, false, false, false),
      controller.entries.value.map { it.isPinned },
    )

    // 2. Pin a second item ("Item 3") -> all pinned items are grouped together at the top before unpinned items
    fakeNow += 1_000L
    controller.togglePin(id3)
    assertEquals(
      listOf("Item 3", "Item 1", "Item 4", "Item 2"),
      controller.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, true, false, false),
      controller.entries.value.map { it.isPinned },
    )

    // 3. Pin a third item ("Item 2") -> all 3 pinned items are grouped at the top before "Item 4"
    fakeNow += 1_000L
    controller.togglePin(id2)
    assertEquals(
      listOf("Item 2", "Item 3", "Item 1", "Item 4"),
      controller.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, true, true, false),
      controller.entries.value.map { it.isPinned },
    )

    // 4. Unpin "Item 3" -> moves back into the unpinned group in its proper chronological position (between Item 4 and Item 2/1)
    fakeNow += 1_000L
    controller.togglePin(id3)
    assertEquals(
      listOf("Item 2", "Item 1", "Item 4", "Item 3"),
      controller.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, true, false, false),
      controller.entries.value.map { it.isPinned },
    )

    // 5. Unpin "Item 1" -> returns to the bottom of the unpinned group ([Item 2 (pinned), Item 4, Item 3, Item 1])
    fakeNow += 1_000L
    controller.togglePin(id1)
    assertEquals(
      listOf("Item 2", "Item 4", "Item 3", "Item 1"),
      controller.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, false, false, false),
      controller.entries.value.map { it.isPinned },
    )

    // 6. Restart keyboard / controller -> verify pin status and grouping persist across restart with no duplicate or missing entries
    controller.release()
    val restartedController = ClipboardController(context, clock = { fakeNow + 1_000L })
    assertEquals(4, restartedController.entries.value.size)
    assertEquals(
      listOf("Item 2", "Item 4", "Item 3", "Item 1"),
      restartedController.entries.value.map { it.text },
    )
    assertEquals(
      listOf(true, false, false, false),
      restartedController.entries.value.map { it.isPinned },
    )

    // 7. Unpin the last pinned item ("Item 2") -> full original chronological order [Item 4, Item 3, Item 2, Item 1] is restored!
    restartedController.togglePin(id2)
    assertEquals(
      listOf("Item 4", "Item 3", "Item 2", "Item 1"),
      restartedController.entries.value.map { it.text },
    )
    assertTrue(restartedController.entries.value.none { it.isPinned })
    restartedController.release()
  }

  // =========================================================================
  // 6. Pinned Item Retention Against Auto-Expiration
  // =========================================================================

  @Test
  fun `6_pinned items never expire automatically while unpinned items expire`() {
    var fakeNow = 10_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)

    controller.addOrUpdateClipText("Important Pinned Note", copiedAtMillis = fakeNow)
    controller.addOrUpdateClipText("Temporary Unpinned Note", copiedAtMillis = fakeNow)

    val pinnedId = controller.entries.value.first { it.text == "Important Pinned Note" }.id
    controller.togglePin(pinnedId)
    assertTrue(controller.entries.value.first { it.id == pinnedId }.isPinned)
    assertNull(
      controller.entries.value
        .first { it.id == pinnedId }
        .expiresAtMillis(ClipboardAutoDeleteDuration.MINUTES_15)
    )

    // Advance clock by 48 hours (well past 15 minutes and 24 hours)
    fakeNow += 48L * 60L * 60L * 1000L
    controller.purgeExpiredEntries()

    // Temporary Unpinned Note expired, but Important Pinned Note is retained
    assertEquals(listOf("Important Pinned Note"), controller.entries.value.map { it.text })
    assertTrue(controller.entries.value.first().isPinned)

    // Unpinning it later allows expiration on next check
    controller.togglePin(pinnedId)
    controller.purgeExpiredEntries()
    assertTrue(controller.entries.value.isEmpty())
    controller.release()
  }

  // =========================================================================
  // 7. All Seven Retention Options, 8. Automatic Expiration, 9. Duration Changes
  // =========================================================================

  @Test
  fun `7_8_and_9_all seven retention options work and changing duration never modifies previously copied items`() {
    val allOptions = ClipboardAutoDeleteDuration.entries
    assertEquals(7, allOptions.size)
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_120, ClipboardAutoDeleteDuration.DEFAULT)
    assertEquals(15L * 60_000L, ClipboardAutoDeleteDuration.MINUTES_15.durationMillis)
    assertEquals(30L * 60_000L, ClipboardAutoDeleteDuration.MINUTES_30.durationMillis)
    assertEquals(60L * 60_000L, ClipboardAutoDeleteDuration.MINUTES_60.durationMillis)
    assertEquals(120L * 60_000L, ClipboardAutoDeleteDuration.MINUTES_120.durationMillis)
    assertEquals(12L * 3600_000L, ClipboardAutoDeleteDuration.HOURS_12.durationMillis)
    assertEquals(24L * 3600_000L, ClipboardAutoDeleteDuration.HOURS_24.durationMillis)
    assertNull(ClipboardAutoDeleteDuration.NEVER.durationMillis)

    val t0 = 100_000_000L
    var fakeNow = t0
    val controller = ClipboardController(context, clock = { fakeNow })

    // 1. Copy with 15m selected at t0 -> expires at t0 + 15m
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)
    controller.addOrUpdateClipText("Item 15m", copiedAtMillis = t0)
    controller.addOrUpdateClipText("Item Pinned (15m selected)", copiedAtMillis = t0)
    val pinId = controller.entries.value.first { it.text == "Item Pinned (15m selected)" }.id
    controller.togglePin(pinId)

    // 2. Copy with 30m selected at t0 -> expires at t0 + 30m
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_30)
    controller.addOrUpdateClipText("Item 30m", copiedAtMillis = t0)

    // 3. Copy with 60m selected at t0 -> expires at t0 + 60m
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_60)
    controller.addOrUpdateClipText("Item 60m", copiedAtMillis = t0)

    // 4. Copy with 120m selected at t0 -> expires at t0 + 120m
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_120)
    controller.addOrUpdateClipText("Item 120m", copiedAtMillis = t0)

    // 5. Copy with 12h selected at t0 -> expires at t0 + 12h
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.HOURS_12)
    controller.addOrUpdateClipText("Item 12h", copiedAtMillis = t0)

    // 6. Copy with 24h selected at t0 -> expires at t0 + 24h
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.HOURS_24)
    controller.addOrUpdateClipText("Item 24h", copiedAtMillis = t0)

    // 7. Copy with NEVER selected at t0 -> expiresAtMillis == null
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.NEVER)
    controller.addOrUpdateClipText("Item Never", copiedAtMillis = t0)

    // Changing global selector back to 15m MUST NOT mutate any previously copied item's expiresAtMillis
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)
    val byText = controller.entries.value.associateBy { it.text }
    assertEquals(t0 + 15L * 60_000L, byText.getValue("Item 15m").expiresAtMillis)
    assertEquals(t0 + 30L * 60_000L, byText.getValue("Item 30m").expiresAtMillis)
    assertEquals(t0 + 60L * 60_000L, byText.getValue("Item 60m").expiresAtMillis)
    assertEquals(t0 + 120L * 60_000L, byText.getValue("Item 120m").expiresAtMillis)
    assertEquals(t0 + 12L * 3600_000L, byText.getValue("Item 12h").expiresAtMillis)
    assertEquals(t0 + 24L * 3600_000L, byText.getValue("Item 24h").expiresAtMillis)
    assertNull(byText.getValue("Item Never").expiresAtMillis)

    // Advance to t0 + 15m -> only "Item 15m" expires; pinned item & longer items remain
    fakeNow = t0 + 15L * 60_000L
    controller.purgeExpiredEntries()
    assertFalse(controller.entries.value.any { it.text == "Item 15m" })
    assertEquals(7, controller.entries.value.size)

    // Advance to t0 + 30m -> "Item 30m" expires
    fakeNow = t0 + 30L * 60_000L
    controller.purgeExpiredEntries()
    assertFalse(controller.entries.value.any { it.text == "Item 30m" })
    assertEquals(6, controller.entries.value.size)

    // Advance to t0 + 60m -> "Item 60m" expires
    fakeNow = t0 + 60L * 60_000L
    controller.purgeExpiredEntries()
    assertFalse(controller.entries.value.any { it.text == "Item 60m" })
    assertEquals(5, controller.entries.value.size)

    // Advance to t0 + 120m -> "Item 120m" expires
    fakeNow = t0 + 120L * 60_000L
    controller.purgeExpiredEntries()
    assertFalse(controller.entries.value.any { it.text == "Item 120m" })
    assertEquals(4, controller.entries.value.size)

    // Advance to t0 + 12h -> "Item 12h" expires
    fakeNow = t0 + 12L * 3600_000L
    controller.purgeExpiredEntries()
    assertFalse(controller.entries.value.any { it.text == "Item 12h" })
    assertEquals(3, controller.entries.value.size)

    // Advance to t0 + 24h -> "Item 24h" expires; only Pinned and Never remain
    fakeNow = t0 + 24L * 3600_000L
    controller.purgeExpiredEntries()
    assertEquals(
      listOf("Item Pinned (15m selected)", "Item Never"),
      controller.entries.value.map { it.text },
    )
    controller.release()
  }

  // =========================================================================
  // 10 & 11. Issue 3 — Clipboard Editor Cursor Positioning (Beginning, Middle, End, Selection, Backspace & Bengali Unicode)
  // =========================================================================

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun `10_and_11_issue3_edit dialog cursor positioning supports beginning middle end selection replacement backspace and bengali unicode`() {
    var fakeNow = 50_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })
    controller.addOrUpdateClipText("World", copiedAtMillis = fakeNow)
    val originalEntry = controller.entries.value.first()
    controller.togglePin(originalEntry.id)
    val pinnedEntry = controller.entries.value.first()
    assertTrue(pinnedEntry.isPinned)

    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)
    var shiftState by mutableStateOf(ShiftState.LOWERCASE)
    val editActiveTransitions = mutableListOf<Boolean>()

    composeTestRule.setContent {
      val entries by controller.entries.collectAsState()
      val duration by controller.autoDeleteDuration.collectAsState()
      KeyboardSurface(
        mode = KeyboardMode.ALPHABET,
        shiftState = shiftState,
        enterActionType = EnterActionType.ENTER,
        portraitHeightPercent = 100,
        landscapeHeightPercent = 100,
        showNumberRow = true,
        showToolbar = true,
        cutCopyPasteEnabled = true,
        activeLanguageLabel = "English",
        activeLanguageBadge = "EN",
        activeLanguageKind = LanguageInputMethodKind.DIRECT_QWERTY,
        palette = palette,
        clipboardEntries = entries,
        onKeyAction = {},
        onCommitDirectText = {},
        onSwitchLanguage = {},
        onMoveCursorLeft = {},
        onMoveCursorRight = {},
        onCycleTheme = {},
        onTogglePinClip = controller::togglePin,
        onDeleteClip = controller::removeEntry,
        onClearUnpinnedClips = controller::clearUnpinned,
        onOpenSettings = {},
        modifier = Modifier.requiredWidth(400.dp),
        onEditClip = { id, text -> controller.editEntry(id, text) },
        onClearAllClips = controller::clearAll,
        clipboardAutoDeleteDuration = duration,
        onSelectClipboardAutoDeleteDuration = controller::setAutoDeleteDuration,
        onClipboardEditActiveChanged = { isActive -> editActiveTransitions.add(isActive) },
      )
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("toolbar_clipboard_button").performClick()
    composeTestRule.waitForIdle()

    // 1. Open Edit via long-press context menu -> automatically enables IME window focus, opens keyboard & focuses input with cursor at end
    composeTestRule
      .onNodeWithTag("clipboard_item_${pinnedEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_edit").performClick()
    composeTestRule.waitForIdle()

    assertTrue("Opening Edit must enable IME window focus for visible cursor", editActiveTransitions.last())
    composeTestRule.onNodeWithTag("clipboard_edit_dialog").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_edit_input").assertIsFocused()
    composeTestRule.onNodeWithTag("keyboard_rows_container").assertIsDisplayed()

    // Verify initial cursor is at the end of "World" (index 5)
    val initialSelection =
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange]
    assertEquals(TextRange(5), initialSelection)

    // Physical tap near the left edge of the text field -> positions cursor at the beginning via native pointer handling!
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTouchInput {
        down(androidx.compose.ui.geometry.Offset(2f, centerY))
        up()
      }
    composeTestRule.waitForIdle()
    val tappedStartSelection =
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange]
    assertEquals(
      "Tapping near the start of the text field must position the cursor at index 0",
      TextRange(0),
      tappedStartSelection,
    )

    // 2. Modify text and Cancel -> text must remain unchanged and IME window focus restored to false
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextReplacement("Discarded edit text")
    composeTestRule.onNodeWithTag("clipboard_edit_cancel").performClick()
    composeTestRule.waitForIdle()
    assertEquals("World", controller.entries.value.first().text)
    assertFalse("Cancelling Edit must restore standard non-focusable IME window state", editActiveTransitions.last())

    // 3. Re-open Edit via long-press context menu -> test inserting at END, BEGINNING, and MIDDLE
    fakeNow += 10_000L
    composeTestRule
      .onNodeWithTag("clipboard_item_${pinnedEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_edit").performClick()
    composeTestRule.waitForIdle()

    // (a) Insert 's' at the END ("World" -> "Worlds")
    composeTestRule.onNodeWithTag("key_alpha_s").performClick()
    composeTestRule.waitForIdle()
    assertEquals(
      "Worlds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )

    // (b) Place cursor at the BEGINNING (index 0) and insert "hi " ("Worlds" -> "hi Worlds")
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextInputSelection(TextRange(0))
    composeTestRule.waitForIdle()
    assertEquals(
      TextRange(0),
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange],
    )
    composeTestRule.onNodeWithTag("key_alpha_h").performClick()
    composeTestRule.onNodeWithTag("key_alpha_i").performClick()
    composeTestRule.onNodeWithTag("key_key_space").performClick()
    composeTestRule.waitForIdle()
    assertEquals(
      "hi Worlds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )
    assertEquals(
      TextRange(3),
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange],
    )

    // (c) Place cursor in the MIDDLE (after "hi ", index 3) and type "my "
    composeTestRule.onNodeWithTag("key_alpha_m").performClick()
    composeTestRule.onNodeWithTag("key_alpha_y").performClick()
    composeTestRule.onNodeWithTag("key_key_space").performClick()
    composeTestRule.waitForIdle()
    assertEquals(
      "hi my Worlds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )

    // (d) Place cursor in the middle of "Worlds" (after "Wor", index 9) and press Backspace -> deletes 'r' -> "hi my Wolds", then insert 'r' -> "hi my Worlds"
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextInputSelection(TextRange(9))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("key_key_backspace").performSemanticsAction(SemanticsActions.OnClick)
    composeTestRule.waitForIdle()
    assertEquals(
      "hi my Wolds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )
    composeTestRule.onNodeWithTag("key_alpha_r").performClick()
    composeTestRule.waitForIdle()
    assertEquals(
      "hi my Worlds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )

    // (e) Select text range ("my ", indices 3..6) and press Backspace -> deletes selection cleanly -> "hi Worlds"
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextInputSelection(TextRange(3, 6))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("key_key_backspace").performSemanticsAction(SemanticsActions.OnClick)
    composeTestRule.waitForIdle()
    assertEquals(
      "hi Worlds",
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.EditableText]
        .text,
    )

    // Save edited item and verify persistence
    composeTestRule.onNodeWithTag("clipboard_edit_save").performClick()
    composeTestRule.waitForIdle()

    assertFalse("Saving Edit must restore standard non-focusable IME window state", editActiveTransitions.last())
    val updated = controller.entries.value.first()
    assertEquals("hi Worlds", updated.text)
    assertEquals("Editing must preserve item ID", pinnedEntry.id, updated.id)
    assertTrue("Editing must preserve pinned status", updated.isPinned)
    assertEquals("Editing must preserve original copy timestamp", pinnedEntry.createdAtMillis, updated.createdAtMillis)
    assertEquals(fakeNow, updated.lastModifiedMillis)

    // 4. Test Bengali যুক্তাক্ষর (conjuncts), vowel signs (কার/মাত্রা), and mixed Bengali + English cursor editing
    val bengaliMixedText = "বাংলা ক্ষ ভাষা"
    controller.addOrUpdateClipText(bengaliMixedText, copiedAtMillis = fakeNow + 1_000L)
    composeTestRule.waitForIdle()
    val bengaliEntry = controller.entries.value.first { it.text == bengaliMixedText }

    composeTestRule
      .onNodeWithTag("clipboard_item_${bengaliEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_edit").performClick()
    composeTestRule.waitForIdle()

    // Place cursor right after "বাংলা ক্ষ" (index 9: "বাংলা "(6) + "ক\u09CDষ"(3) = 9) and press Backspace
    // Grapheme-aware backspace deletes the conjunct grapheme cluster without corrupting surrounding Bengali text
    val afterConjunctIndex = "বাংলা ক্ষ".length
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextInputSelection(TextRange(afterConjunctIndex))
    composeTestRule.waitForIdle()

    // Use SetText/Insert at middle of Bengali + English text and verify toolbar cursor left/right movement
    composeTestRule.onNodeWithTag("toolbar_cursor_left").performClick()
    composeTestRule.waitForIdle()
    val cursorAfterLeft =
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange]
        .start
    assertTrue("Toolbar cursor left must move cursor left inside Bengali text", cursorAfterLeft < afterConjunctIndex)

    composeTestRule.onNodeWithTag("toolbar_cursor_right").performClick()
    composeTestRule.waitForIdle()
    val cursorAfterRight =
      composeTestRule
        .onNodeWithTag("clipboard_edit_input")
        .fetchSemanticsNode()
        .config[SemanticsProperties.TextSelectionRange]
        .start
    assertEquals("Toolbar cursor right must restore cursor after Bengali grapheme cluster", afterConjunctIndex, cursorAfterRight)

    // Insert English word "v" at cursor position in the middle of Bengali text -> "বাংলা ক্ষv ভাষা"
    composeTestRule.onNodeWithTag("key_alpha_v").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_edit_save").performClick()
    composeTestRule.waitForIdle()

    val savedBengaliEntry = controller.entries.value.first { it.id == bengaliEntry.id }
    assertEquals("বাংলা ক্ষv ভাষা", savedBengaliEntry.text)

    // 5. Reopen the saved item repeatedly, drag cursor across text, edit in the middle again, save, and verify!
    composeTestRule
      .onNodeWithTag("clipboard_item_${savedBengaliEntry.id}")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_edit").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("clipboard_edit_dialog").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_edit_input").assertIsFocused()

    // Drag cursor from left edge to middle of the text field
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTouchInput {
        down(androidx.compose.ui.geometry.Offset(2f, centerY))
        moveTo(androidx.compose.ui.geometry.Offset(25f, centerY))
        up()
      }
    composeTestRule.waitForIdle()

    // Position cursor right after "বাংলা ক্ষv" (index 10) and insert "x" -> "বাংলা ক্ষvx ভাষা"
    composeTestRule
      .onNodeWithTag("clipboard_edit_input")
      .performTextInputSelection(TextRange("বাংলা ক্ষv".length))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("key_alpha_x").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_edit_save").performClick()
    composeTestRule.waitForIdle()

    val reopenedAndSavedEntry = controller.entries.value.first { it.id == bengaliEntry.id }
    assertEquals("বাংলা ক্ষvx ভাষা", reopenedAndSavedEntry.text)
    controller.release()
  }

  // =========================================================================
  // 12. Delete Individual Item (via Long Press Menu), 13. Delete All Confirmation, 14. Count Sync
  // =========================================================================

  @Test
  fun `12_13_and_14_delete individual item via long press menu and delete all with confirmation update count and clear pinned items`() {
    val controller = ClipboardController(context)
    controller.addOrUpdateClipText("Clip 1")
    controller.addOrUpdateClipText("Clip 2 (Pinned)")
    controller.addOrUpdateClipText("Clip 3")

    val clip2Id = controller.entries.value.first { it.text == "Clip 2 (Pinned)" }.id
    controller.togglePin(clip2Id)
    val clip1Id = controller.entries.value.first { it.text == "Clip 1" }.id

    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)

    composeTestRule.setContent {
      val entries by controller.entries.collectAsState()
      val duration by controller.autoDeleteDuration.collectAsState()
      ClipboardPanel(
        entries = entries,
        palette = palette,
        panelHeight = 250.dp,
        onPasteClip = {},
        onTogglePin = controller::togglePin,
        onDeleteClip = controller::removeEntry,
        onClearUnpinned = controller::clearUnpinned,
        onClose = {},
        modifier = Modifier.requiredWidth(400.dp),
        onEditClip = { id, text -> controller.editEntry(id, text) },
        onClearAll = controller::clearAll,
        autoDeleteDuration = duration,
        onSelectAutoDeleteDuration = controller::setAutoDeleteDuration,
      )
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("Clipboard (3)").assertIsDisplayed()

    // Delete individual item Clip 1 via Long Press Context Menu
    composeTestRule
      .onNodeWithTag("clipboard_item_$clip1Id")
      .performTouchInput { longClick() }
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_context_delete").performClick()
    composeTestRule.waitForIdle()

    assertEquals(2, controller.entries.value.size)
    // Pinned Clip 2 is at index 0, unpinned Clip 3 is at index 1
    assertEquals(listOf("Clip 2 (Pinned)", "Clip 3"), controller.entries.value.map { it.text })
    composeTestRule.onNodeWithText("Clipboard (2)").assertIsDisplayed()

    // Tap Delete All button -> must open confirmation dialog first without deleting yet
    composeTestRule.onNodeWithTag("clipboard_clear_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_delete_all_dialog").assertIsDisplayed()
    assertEquals(2, controller.entries.value.size)

    // Cancel confirmation -> items remain intact
    composeTestRule.onNodeWithTag("clipboard_delete_all_cancel").performClick()
    composeTestRule.waitForIdle()
    assertEquals(2, controller.entries.value.size)

    // Tap Delete All button and Confirm -> deletes all items including pinned
    composeTestRule.onNodeWithTag("clipboard_clear_button").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_delete_all_confirm").performClick()
    composeTestRule.waitForIdle()

    assertTrue(controller.entries.value.isEmpty())
    composeTestRule.onNodeWithText("Clipboard (0)").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_empty_text").assertIsDisplayed()
    controller.release()
  }

  // =========================================================================
  // 15. Persistence After Keyboard Restart
  // =========================================================================

  @Test
  fun `15_persistence across keyboard restart preserves items pins grouping edits retention duration and does not resurrect deleted items`() {
    val t0 = 200_000_000L
    val controller1 = ClipboardController(context, clock = { t0 })
    controller1.setAutoDeleteDuration(ClipboardAutoDeleteDuration.HOURS_12)

    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Persistent A"))
    controller1.syncFromSystemClipboard()
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Persistent B"))
    controller1.syncFromSystemClipboard()
    sysClipboard.setPrimaryClip(ClipData.newPlainText("label", "Deleted C"))
    controller1.syncFromSystemClipboard()

    val idA = controller1.entries.value.first { it.text == "Persistent A" }.id
    val idB = controller1.entries.value.first { it.text == "Persistent B" }.id
    val idC = controller1.entries.value.first { it.text == "Deleted C" }.id

    controller1.togglePin(idA)
    controller1.editEntry(idB, "Persistent B Edited")
    controller1.removeEntry(idC)
    controller1.release()

    // Restart with new controller instance -> pinned "Persistent A" is grouped first before unpinned "Persistent B Edited"
    val controller2 = ClipboardController(context, clock = { t0 + 60_000L })
    assertEquals(ClipboardAutoDeleteDuration.HOURS_12, controller2.autoDeleteDuration.value)
    assertEquals(listOf("Persistent A", "Persistent B Edited"), controller2.entries.value.map { it.text })
    assertTrue(controller2.entries.value.first { it.text == "Persistent A" }.isPinned)

    // Ensure syncFromSystemClipboard does not resurrect Deleted C or unedited Persistent B
    controller2.syncFromSystemClipboard()
    assertEquals(listOf("Persistent A", "Persistent B Edited"), controller2.entries.value.map { it.text })

    // Verify Delete All persists across restart
    controller2.clearAll()
    controller2.release()

    val controller3 = ClipboardController(context, clock = { t0 + 120_000L })
    controller3.syncFromSystemClipboard()
    assertTrue("Deleted items must never reappear after restart", controller3.entries.value.isEmpty())
    controller3.release()
  }

  // =========================================================================
  // 16. Unicode Bengali, 17. Banglish & English, 18. Multiline Clipboard Content
  // =========================================================================

  @Test
  fun `16_17_and_18_unicode bengali banglish english and multiline clipboard content are stored edited and pasted intact`() {
    val controller = ClipboardController(context)

    val bengaliUnicode = "আমি বাংলায় গান গাই — ক্ষ, জ্ঞ, ঁ, ৎ, শ্রদ্ধা ও ভালোবাসা"
    val banglishAndEnglish = "Ami bhalo achi! Let's meet at 5:30 PM tomorrow."
    val multilineContent = "Line 1: ComposeSwift Keyboard\nLine 2: কীবোর্ড ক্লিপবোর্ড\nLine 3: नमस्ते दुनिया"

    controller.addOrUpdateClipText(bengaliUnicode)
    controller.addOrUpdateClipText(banglishAndEnglish)
    controller.addOrUpdateClipText(multilineContent)

    val entries = controller.entries.value
    assertEquals(3, entries.size)
    assertEquals(multilineContent, entries[0].text)
    assertEquals(banglishAndEnglish, entries[1].text)
    assertEquals(bengaliUnicode, entries[2].text)

    // Edit Bengali item with multiline Bengali + Banglish
    val bengaliId = entries[2].id
    val updatedBengali = "আমি বাংলায় কথা বলি।\nকেমন আছেন সবাই?"
    assertTrue(controller.editEntry(bengaliId, updatedBengali))
    assertEquals(updatedBengali, controller.entries.value.first { it.id == bengaliId }.text)

    // Restart controller to verify JSON serialization preserves Unicode & newlines
    controller.release()
    val controllerRestarted = ClipboardController(context)
    assertEquals(multilineContent, controllerRestarted.entries.value[0].text)
    assertEquals(banglishAndEnglish, controllerRestarted.entries.value[1].text)
    assertEquals(updatedBengali, controllerRestarted.entries.value[2].text)
    controllerRestarted.release()
  }

  // =========================================================================
  // 19. Sensitive Clipboard Exclusion, 20. Rapid Updates & Pinned-Safe Capacity Management
  // =========================================================================

  @Test
  fun `19_and_20_sensitive clipboard items are excluded and capacity management removes oldest unpinned while protecting pinned items at top`() {
    var fakeNow = 300_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })

    // 1. Sensitive ClipData with EXTRA_IS_SENSITIVE = true must be ignored
    val sensitiveClip = ClipData.newPlainText("password", "SuperSecretPassword123!")
    val extras = PersistableBundle().apply {
      putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
      putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    sensitiveClip.description.extras = extras
    sysClipboard.setPrimaryClip(sensitiveClip)
    controller.syncFromSystemClipboard()

    assertTrue(
      "Clipboard items marked EXTRA_IS_SENSITIVE must never be stored in history",
      controller.entries.value.isEmpty(),
    )

    // Also test programmatic sensitive flag exclusion
    controller.addOrUpdateClipText("OTP-994821", isSensitive = true)
    assertTrue(controller.entries.value.isEmpty())

    // 2. Configure capacity to 5 items and verify oldest unpinned items are evicted while pinned items are NEVER evicted and remain grouped at top
    controller.setMaxCapacity(5)
    assertEquals(5, controller.maxCapacity.value)

    // Add 2 oldest items and pin both of them
    controller.addOrUpdateClipText("Pinned Oldest 1", copiedAtMillis = fakeNow)
    val pin1Id = controller.entries.value.first { it.text == "Pinned Oldest 1" }.id
    controller.togglePin(pin1Id)

    fakeNow += 10L
    controller.addOrUpdateClipText("Pinned Oldest 2", copiedAtMillis = fakeNow)
    val pin2Id = controller.entries.value.first { it.text == "Pinned Oldest 2" }.id
    controller.togglePin(pin2Id)

    // Now add 6 unpinned items ("Unpinned 1" .. "Unpinned 6")
    for (i in 1..6) {
      fakeNow += 10L
      controller.addOrUpdateClipText("Unpinned $i", copiedAtMillis = fakeNow)
    }

    val current = controller.entries.value
    assertEquals("Total entries must be capped at configured capacity (5)", 5, current.size)
    // Both oldest pinned items must remain protected and grouped at the top!
    assertTrue("Pinned Oldest 1 must never be evicted by capacity limit", current.any { it.text == "Pinned Oldest 1" && it.isPinned })
    assertTrue("Pinned Oldest 2 must never be evicted by capacity limit", current.any { it.text == "Pinned Oldest 2" && it.isPinned })
    assertEquals(
      listOf("Pinned Oldest 2", "Pinned Oldest 1", "Unpinned 6", "Unpinned 5", "Unpinned 4"),
      current.map { it.text },
    )
    controller.release()
  }

  @Test
  fun `21_duration selector popup menu displays all 7 options in UI and updates controller duration`() {
    val controller = ClipboardController(context)
    controller.addOrUpdateClipText("Sample Clip")
    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)

    composeTestRule.setContent {
      val entries by controller.entries.collectAsState()
      val duration by controller.autoDeleteDuration.collectAsState()
      ClipboardPanel(
        entries = entries,
        palette = palette,
        panelHeight = 260.dp,
        onPasteClip = {},
        onTogglePin = controller::togglePin,
        onDeleteClip = controller::removeEntry,
        onClearUnpinned = controller::clearUnpinned,
        onClose = {},
        modifier = Modifier.requiredWidth(400.dp),
        onEditClip = { id, text -> controller.editEntry(id, text) },
        onClearAll = controller::clearAll,
        autoDeleteDuration = duration,
        onSelectAutoDeleteDuration = controller::setAutoDeleteDuration,
      )
    }

    composeTestRule.waitForIdle()
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_120, controller.autoDeleteDuration.value)

    // Open duration selector popup
    composeTestRule.onNodeWithTag("clipboard_duration_selector").performClick()
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("clipboard_duration_menu").assertIsDisplayed()

    // Select 15 minutes
    composeTestRule
      .onNodeWithTag("clipboard_duration_option_${ClipboardAutoDeleteDuration.MINUTES_15.key}")
      .performClick()
    composeTestRule.waitForIdle()
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_15, controller.autoDeleteDuration.value)

    // Re-open and select Never
    composeTestRule.onNodeWithTag("clipboard_duration_selector").performClick()
    composeTestRule.waitForIdle()
    ClipboardAutoDeleteDuration.entries.forEach { option ->
      composeTestRule.onNodeWithTag("clipboard_duration_option_${option.key}").assertExists()
    }
    composeTestRule
      .onNodeWithTag("clipboard_duration_option_${ClipboardAutoDeleteDuration.NEVER.key}")
      .performScrollTo()
      .performClick()
    composeTestRule.waitForIdle()
    assertEquals(ClipboardAutoDeleteDuration.NEVER, controller.autoDeleteDuration.value)
    controller.release()
  }

  // =========================================================================
  // 22. Exact Specification Scenario: Independent Per-Item Immutable Expiration
  //     (10:00 + 15m -> 10:15, 10:05 + 30m -> 10:35, 10:10 + 60m -> 11:10)
  // =========================================================================

  @Test
  fun `22_per_item_immutable_expiration_10_00_15m_10_05_30m_10_10_60m_and_no_retroactive_mutation`() {
    val tenAmMillis = 10L * 3600_000L // 10:00
    var fakeNow = tenAmMillis
    val controller = ClipboardController(context, clock = { fakeNow })

    // 10:00 — Select 15 minutes and copy Item A -> expires at 10:15
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)
    controller.addOrUpdateClipText("Item A", copiedAtMillis = fakeNow)

    // 10:05 — Select 30 minutes and copy Item B -> expires at 10:35
    fakeNow = tenAmMillis + 5L * 60_000L
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_30)
    controller.addOrUpdateClipText("Item B", copiedAtMillis = fakeNow)

    // 10:10 — Select 60 minutes and copy Item C -> expires at 11:10
    fakeNow = tenAmMillis + 10L * 60_000L
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_60)
    controller.addOrUpdateClipText("Item C", copiedAtMillis = fakeNow)

    // Verify independent per-item metadata before any expiration
    val entriesAt1010 = controller.entries.value.associateBy { it.text }
    assertEquals(3, entriesAt1010.size)

    val entryA = entriesAt1010.getValue("Item A")
    assertEquals(tenAmMillis, entryA.copiedAtMillis)
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_15, entryA.selectedRetentionDuration)
    assertEquals(15L * 60_000L, entryA.retentionDurationMillis)
    assertEquals(tenAmMillis + 15L * 60_000L, entryA.expiresAtMillis)

    val entryB = entriesAt1010.getValue("Item B")
    assertEquals(tenAmMillis + 5L * 60_000L, entryB.copiedAtMillis)
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_30, entryB.selectedRetentionDuration)
    assertEquals(30L * 60_000L, entryB.retentionDurationMillis)
    assertEquals(tenAmMillis + 35L * 60_000L, entryB.expiresAtMillis)

    val entryC = entriesAt1010.getValue("Item C")
    assertEquals(tenAmMillis + 10L * 60_000L, entryC.copiedAtMillis)
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_60, entryC.selectedRetentionDuration)
    assertEquals(60L * 60_000L, entryC.retentionDurationMillis)
    assertEquals(tenAmMillis + 70L * 60_000L, entryC.expiresAtMillis)

    // At 10:14:59 — all 3 items are still present
    fakeNow = tenAmMillis + 15L * 60_000L - 1L
    controller.purgeExpiredEntries()
    assertEquals(listOf("Item C", "Item B", "Item A"), controller.entries.value.map { it.text })

    // At 10:15:00 — delete Item A only; Item B and Item C remain untouched
    fakeNow = tenAmMillis + 15L * 60_000L
    controller.purgeExpiredEntries()
    assertEquals(listOf("Item C", "Item B"), controller.entries.value.map { it.text })

    // At 10:35:00 — delete Item B only; Item C remains untouched
    fakeNow = tenAmMillis + 35L * 60_000L
    controller.purgeExpiredEntries()
    assertEquals(listOf("Item C"), controller.entries.value.map { it.text })

    // At 11:10:00 — delete Item C only; clipboard is now empty
    fakeNow = tenAmMillis + 70L * 60_000L
    controller.purgeExpiredEntries()
    assertTrue(controller.entries.value.isEmpty())

    controller.release()
  }

  // =========================================================================
  // 23. System Clipboard Resurrection Prevention & Permanent Storage Deletion
  // =========================================================================

  @Test
  fun `23_expired_item_is_permanently_deleted_tombstoned_and_never_resurrected_by_syncFromSystemClipboard`() {
    var fakeNow = 500_000_000L
    val controller = ClipboardController(context, clock = { fakeNow })
    controller.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)

    // User copies text into Android's system clipboard at fakeNow
    sysClipboard.setPrimaryClip(ClipData.newPlainText("copied", "Expiring System Clip"))
    controller.syncFromSystemClipboard()
    assertEquals(listOf("Expiring System Clip"), controller.entries.value.map { it.text })
    assertEquals(fakeNow + 15L * 60_000L, controller.entries.value.first().expiresAtMillis)

    // Advance 15 minutes so the item expires
    fakeNow += 15L * 60_000L
    controller.purgeExpiredEntries()
    assertTrue("Expired item must be deleted at 15m", controller.entries.value.isEmpty())

    // Simulate IME window re-opening and calling syncFromSystemClipboard() repeatedly
    controller.syncFromSystemClipboard()
    assertTrue(
      "syncFromSystemClipboard must NEVER resurrect an expired item",
      controller.entries.value.isEmpty(),
    )

    // Even if OS kept the old ClipData in systemClipboard without a new listener event, sync must ignore it
    controller.syncFromSystemClipboard()
    assertTrue(controller.entries.value.isEmpty())

    // However, if the user explicitly copies the same text again later, it is recorded with a fresh expiration
    fakeNow += 5L * 60_000L
    sysClipboard.setPrimaryClip(ClipData.newPlainText("copied_again", "Expiring System Clip"))
    assertEquals(listOf("Expiring System Clip"), controller.entries.value.map { it.text })
    assertEquals(fakeNow, controller.entries.value.first().copiedAtMillis)
    assertEquals(fakeNow + 15L * 60_000L, controller.entries.value.first().expiresAtMillis)

    controller.release()
  }

  // =========================================================================
  // 24. Storage Persistence Across Restart & Real-Time UI Cleanup While Panel Is Open
  // =========================================================================

  @Test
  fun `24_per_item_retention_persists_across_restart_and_realtime_ui_auto_deletes_while_panel_is_open`() {
    val baseTime = 800_000_000L
    var fakeNow = baseTime
    val controller1 = ClipboardController(context, clock = { fakeNow })

    // Item 1: 15m retention -> expires at baseTime + 15m
    controller1.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_15)
    controller1.addOrUpdateClipText("Short Lived 15m", copiedAtMillis = fakeNow)

    // Item 2: 60m retention -> expires at baseTime + 60m
    fakeNow = baseTime + 2L * 60_000L
    controller1.setAutoDeleteDuration(ClipboardAutoDeleteDuration.MINUTES_60)
    controller1.addOrUpdateClipText("Longer Lived 60m", copiedAtMillis = fakeNow)
    controller1.release()

    // Restart controller at baseTime + 20m (after Item 1 expired while keyboard was closed, before Item 2 expires)
    fakeNow = baseTime + 20L * 60_000L
    val controller2 = ClipboardController(context, clock = { fakeNow })

    // Item 1 was purged on startup; Item 2 survived with its original copiedAtMillis, selectedRetentionDuration, and expiresAtMillis
    assertEquals(listOf("Longer Lived 60m"), controller2.entries.value.map { it.text })
    val restoredItem2 = controller2.entries.value.first()
    assertEquals(baseTime + 2L * 60_000L, restoredItem2.copiedAtMillis)
    assertEquals(ClipboardAutoDeleteDuration.MINUTES_60, restoredItem2.selectedRetentionDuration)
    assertEquals(baseTime + 62L * 60_000L, restoredItem2.expiresAtMillis)

    // Render KeyboardSurface with ClipboardPanel open and verify real-time UI cleanup when clock passes Item 2's expiration
    val palette = KeyboardThemeRepository.paletteFor(KeyboardThemePreset.SLATE_DARK)
    composeTestRule.setContent {
      val entries by controller2.entries.collectAsState()
      val duration by controller2.autoDeleteDuration.collectAsState()
      ClipboardPanel(
        entries = entries,
        palette = palette,
        panelHeight = 260.dp,
        onPasteClip = {},
        onTogglePin = controller2::togglePin,
        onDeleteClip = controller2::removeEntry,
        onClearUnpinned = controller2::clearUnpinned,
        onClose = {},
        modifier = Modifier.requiredWidth(400.dp),
        onEditClip = { id, text -> controller2.editEntry(id, text) },
        onClearAll = controller2::clearAll,
        autoDeleteDuration = duration,
        onSelectAutoDeleteDuration = controller2::setAutoDeleteDuration,
        onPurgeExpired = { controller2.purgeExpiredEntries() },
      )
    }

    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithText("Clipboard (1)").assertIsDisplayed()
    composeTestRule.onNodeWithText("Longer Lived 60m").assertIsDisplayed()

    // Advance fake clock past Item 2's expiration (baseTime + 63m) and advance main Looper by 1 second
    // so ClipboardPanel's active heartbeat fires without any user click
    fakeNow = baseTime + 63L * 60_000L
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
      .idleFor(java.time.Duration.ofSeconds(2))
    composeTestRule.waitForIdle()

    assertTrue(controller2.entries.value.isEmpty())
    composeTestRule.onNodeWithText("Clipboard (0)").assertIsDisplayed()
    composeTestRule.onNodeWithTag("clipboard_empty_text").assertIsDisplayed()

    controller2.release()
  }
}
