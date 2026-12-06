package com.example.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.os.UserManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Supported auto-delete retention durations for unpinned clipboard items.
 * Pinned items never expire automatically.
 */
enum class ClipboardAutoDeleteDuration(
  val key: String,
  val durationMillis: Long?,
  val displayLabel: String,
  val shortLabel: String,
) {
  MINUTES_15(
    key = "15_MIN",
    durationMillis = 15L * 60L * 1000L,
    displayLabel = "15 minutes",
    shortLabel = "15m",
  ),
  MINUTES_30(
    key = "30_MIN",
    durationMillis = 30L * 60L * 1000L,
    displayLabel = "30 minutes",
    shortLabel = "30m",
  ),
  MINUTES_60(
    key = "60_MIN",
    durationMillis = 60L * 60L * 1000L,
    displayLabel = "60 minutes (1 hour)",
    shortLabel = "1h",
  ),
  MINUTES_120(
    key = "120_MIN",
    durationMillis = 120L * 60L * 1000L,
    displayLabel = "120 minutes (2 hours)",
    shortLabel = "2h",
  ),
  HOURS_12(
    key = "12_HOURS",
    durationMillis = 12L * 60L * 60L * 1000L,
    displayLabel = "12 hours",
    shortLabel = "12h",
  ),
  HOURS_24(
    key = "24_HOURS",
    durationMillis = 24L * 60L * 60L * 1000L,
    displayLabel = "24 hours (1 day)",
    shortLabel = "24h",
  ),
  NEVER(
    key = "NEVER",
    durationMillis = null,
    displayLabel = "Never (Keep History)",
    shortLabel = "Never",
  );

  companion object {
    val DEFAULT: ClipboardAutoDeleteDuration = MINUTES_120

    fun fromKey(key: String?): ClipboardAutoDeleteDuration =
      entries.firstOrNull { it.key == key } ?: DEFAULT
  }
}

/**
 * Represents an individual clipboard item with its own immutable copy timestamp,
 * retention duration selected at the moment of copying, and pre-calculated immutable
 * expiration timestamp (`expiresAtMillis = createdAtMillis + selectedRetentionDuration`).
 *
 * Changing the global Timer Selector NEVER modifies [selectedRetentionDuration] or
 * [expiresAtMillis] of previously copied items.
 */
@Immutable
data class ClipboardEntry(
  val id: Long,
  val text: String,
  val isPinned: Boolean = false,
  val createdAtMillis: Long = System.currentTimeMillis(),
  val lastModifiedMillis: Long = createdAtMillis,
  val selectedRetentionDuration: ClipboardAutoDeleteDuration = ClipboardAutoDeleteDuration.DEFAULT,
  val expiresAtMillis: Long? =
    selectedRetentionDuration.durationMillis?.let { createdAtMillis + it },
) {
  /**
   * Internal copy timestamp alias (`copiedAt`).
   */
  val copiedAtMillis: Long
    get() = createdAtMillis

  /**
   * Retention duration in milliseconds selected at the moment this item was copied,
   * or `null` if [ClipboardAutoDeleteDuration.NEVER] was selected at copy time.
   */
  val retentionDurationMillis: Long?
    get() = selectedRetentionDuration.durationMillis

  /**
   * Computes whether this clipboard entry has expired at [nowMillis] according to its own
   * immutable [expiresAtMillis]. Pinned items never expire automatically while pinned.
   */
  fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean {
    if (isPinned) return false
    val targetExpiry = expiresAtMillis ?: return false
    return nowMillis >= targetExpiry
  }

  /**
   * Overload retained for binary/source compatibility; always evaluates expiration using
   * this item's own immutable [expiresAtMillis].
   */
  fun isExpired(
    @Suppress("UNUSED_PARAMETER") duration: ClipboardAutoDeleteDuration,
    nowMillis: Long = System.currentTimeMillis(),
  ): Boolean = isExpired(nowMillis)

  /**
   * Returns the effective epoch timestamp (ms) when this entry expires, or `null` if
   * it is currently pinned or was copied under [ClipboardAutoDeleteDuration.NEVER].
   */
  fun expiresAtMillis(
    @Suppress("UNUSED_PARAMETER") duration: ClipboardAutoDeleteDuration = selectedRetentionDuration,
  ): Long? {
    if (isPinned) return null
    return expiresAtMillis
  }
}

class ClipboardController(
  context: Context,
  private val clock: () -> Long = { System.currentTimeMillis() },
) {
  private val appContext: Context = context.applicationContext ?: context
  private val systemClipboard =
    appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

  private val mainHandler: Handler? =
    try {
      Looper.getMainLooper()?.let { Handler(it) }
    } catch (_: Throwable) {
      null
    }

  private var prefs: SharedPreferences? = null
  @Volatile private var isInitializedFromPrefs = false

  private val lock = Any()

  private var allStoredEntries: List<ClipboardEntry> = emptyList()

  private val _entries = MutableStateFlow<List<ClipboardEntry>>(emptyList())
  val entries: StateFlow<List<ClipboardEntry>> = _entries.asStateFlow()

  private val _autoDeleteDuration =
    MutableStateFlow(ClipboardAutoDeleteDuration.DEFAULT)
  val autoDeleteDuration: StateFlow<ClipboardAutoDeleteDuration> =
    _autoDeleteDuration.asStateFlow()

  private val _maxCapacity = MutableStateFlow(DEFAULT_MAX_CLIPS)
  val maxCapacity: StateFlow<Int> = _maxCapacity.asStateFlow()

  private var nextId = 1L
  private var isInternalClipboardClearing = false
  private var clipEventCounter = 0L
  private var isReleased = false

  private data class Tombstone(
    val timestamp: Long,
    val eventCount: Long,
    val clipTimestamp: Long = 0L,
  )
  private val tombstones = mutableMapOf<String, Tombstone>()

  private val expirationCheckRunnable =
    object : Runnable {
      override fun run() {
        synchronized(lock) {
          if (isReleased) return
          purgeExpiredEntriesLocked(clock())
        }
      }
    }

  private val clipChangedListener =
    ClipboardManager.OnPrimaryClipChangedListener {
      synchronized(lock) {
        if (isInternalClipboardClearing) return@OnPrimaryClipChangedListener
        clipEventCounter++
      }
      syncFromSystemClipboard(isListenerTriggered = true)
    }

  init {
    if (UserManagerCompat.isUserUnlocked(appContext)) {
      synchronized(lock) {
        initializePrefsLocked()
      }
    }
    try {
      systemClipboard?.addPrimaryClipChangedListener(clipChangedListener)
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to register clip listener", e)
    }
  }

  private fun initializePrefsLocked(): Boolean {
    if (isInitializedFromPrefs) return true
    return try {
      val p = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      prefs = p
      isInitializedFromPrefs = true
      val loadedDuration =
        ClipboardAutoDeleteDuration.fromKey(
          p.getString(KEY_AUTO_DELETE_DURATION, ClipboardAutoDeleteDuration.DEFAULT.key)
        )
      _autoDeleteDuration.value = loadedDuration
      val loadedCapacity =
        p.getInt(KEY_MAX_CAPACITY, DEFAULT_MAX_CLIPS).coerceIn(MIN_MAX_CLIPS, MAX_MAX_CLIPS)
      _maxCapacity.value = loadedCapacity
      val now = clock()
      val restored = loadFromPrefsLocked(p, loadedDuration, now)
      val groupedRestored = sortEntriesGroupedByPinLocked(restored)
      val capped = enforceCapacityLimitLocked(groupedRestored, loadedCapacity)
      allStoredEntries = capped
      val purgedOnLoad = purgeExpiredEntriesLocked(now, persistEvenIfUnchanged = false)
      if (!purgedOnLoad && (capped.size != restored.size || groupedRestored != restored)) {
        saveToPrefsLocked(allStoredEntries)
      }
      syncFromSystemClipboardLocked(isListenerTriggered = false)
      scheduleNextExpirationCheckLocked(clock())
      true
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to initialize clipboard prefs", t)
      false
    }
  }

  fun reloadIfUnlocked(): Boolean {
    if (isInitializedFromPrefs) {
      purgeExpiredEntries()
      return true
    }
    if (!UserManagerCompat.isUserUnlocked(appContext)) return false
    return synchronized(lock) {
      if (isInitializedFromPrefs) {
        purgeExpiredEntriesLocked(clock())
        return true
      }
      initializePrefsLocked()
    }
  }

  private fun getPrefs(): SharedPreferences? {
    if (!isInitializedFromPrefs && UserManagerCompat.isUserUnlocked(appContext)) {
      synchronized(lock) {
        if (!isInitializedFromPrefs) {
          initializePrefsLocked()
        }
      }
    }
    return prefs
  }

  /**
   * Updates the global Timer Selector ([autoDeleteDuration]) for FUTURE copied clipboard items
   * and persists the setting across restarts.
   *
   * CRITICAL REQUIREMENT: Changing the global Timer Selector NEVER modifies the
   * [ClipboardEntry.selectedRetentionDuration] or immutable [ClipboardEntry.expiresAtMillis]
   * of previously copied items.
   */
  fun setAutoDeleteDuration(duration: ClipboardAutoDeleteDuration) = synchronized(lock) {
    _autoDeleteDuration.value = duration
    val now = clock()
    val purged = purgeExpiredEntriesLocked(now, persistEvenIfUnchanged = false)
    if (!purged) {
      saveToPrefsLocked(allStoredEntries)
    }
    scheduleNextExpirationCheckLocked(now)
  }

  /**
   * Updates the configurable clipboard history capacity limit, persists it across restarts, and
   * trims the oldest eligible unpinned entries if the current list exceeds [capacity].
   * Pinned entries are never automatically removed by capacity enforcement.
   */
  fun setMaxCapacity(capacity: Int) = synchronized(lock) {
    val clamped = capacity.coerceIn(MIN_MAX_CLIPS, MAX_MAX_CLIPS)
    _maxCapacity.value = clamped
    val now = clock()
    purgeExpiredEntriesLocked(now, persistEvenIfUnchanged = false)
    val capped = enforceCapacityLimitLocked(allStoredEntries, clamped)
    allStoredEntries = capped
    _entries.value = capped
    saveToPrefsLocked(capped)
    scheduleNextExpirationCheckLocked(now)
  }

  /**
   * Groups all pinned entries together at the top of the list before all unpinned entries.
   * - Pinned entries preserve their relative order in [candidates] (or newly pinned items placed at
   *   the top of the pinned group).
   * - Unpinned entries are ordered deterministically by [ClipboardEntry.createdAtMillis] descending
   *   (with [ClipboardEntry.id] descending as a tie-breaker for identical timestamps) so when an
   *   item is unpinned it returns to its natural chronological position in the unpinned group.
   */
  private fun sortEntriesGroupedByPinLocked(
    candidates: List<ClipboardEntry>,
    newlyPinnedId: Long? = null,
  ): List<ClipboardEntry> {
    if (candidates.size <= 1) return candidates
    val pinned = ArrayList<ClipboardEntry>()
    val unpinned = ArrayList<ClipboardEntry>()
    for (entry in candidates) {
      if (entry.isPinned) {
        pinned.add(entry)
      } else {
        unpinned.add(entry)
      }
    }
    if (newlyPinnedId != null && pinned.size > 1) {
      val newlyPinnedIndex = pinned.indexOfFirst { it.id == newlyPinnedId }
      if (newlyPinnedIndex > 0) {
        val item = pinned.removeAt(newlyPinnedIndex)
        pinned.add(0, item)
      }
    }
    unpinned.sortWith(
      compareByDescending<ClipboardEntry> { it.createdAtMillis }
        .thenByDescending { it.id }
    )
    return buildList(candidates.size) {
      addAll(pinned)
      addAll(unpinned)
    }
  }

  /**
   * Enforces [capacity] on [candidates] (ordered pinned-first, then newest unpinned) by removing
   * the oldest eligible unpinned entries while NEVER removing any pinned entry.
   */
  private fun enforceCapacityLimitLocked(
    candidates: List<ClipboardEntry>,
    capacity: Int,
  ): List<ClipboardEntry> {
    val grouped = sortEntriesGroupedByPinLocked(candidates)
    if (grouped.size <= capacity) return grouped
    val pinnedCount = grouped.count { it.isPinned }
    val allowedUnpinnedCount = (capacity - pinnedCount).coerceAtLeast(0)
    var keptUnpinned = 0
    val result = ArrayList<ClipboardEntry>(maxOf(capacity, pinnedCount))
    for (entry in grouped) {
      if (entry.isPinned) {
        result.add(entry)
      } else if (keptUnpinned < allowedUnpinnedCount) {
        result.add(entry)
        keptUnpinned++
      }
    }
    return result
  }

  /**
   * Returns the earliest immutable [ClipboardEntry.expiresAtMillis] among all currently stored
   * unpinned items, or `null` if there are no expiring unpinned items.
   */
  fun nextExpirationTimeMillis(): Long? = synchronized(lock) {
    nextExpirationTimeMillisLocked()
  }

  private fun nextExpirationTimeMillisLocked(): Long? {
    return allStoredEntries
      .asSequence()
      .filter { !it.isPinned && it.expiresAtMillis != null }
      .mapNotNull { it.expiresAtMillis }
      .minOrNull()
  }

  /**
   * Schedules an automatic cleanup callback on the main looper at the exact moment the next
   * unpinned item is due to expire (or a periodic check while expiring items exist).
   */
  private fun scheduleNextExpirationCheckLocked(nowMillis: Long = clock()) {
    val handler = mainHandler ?: return
    handler.removeCallbacks(expirationCheckRunnable)
    if (isReleased) return
    val earliestExpiry = nextExpirationTimeMillisLocked() ?: return
    val delayMs = (earliestExpiry - nowMillis).coerceIn(1L, MAX_SCHEDULER_STEP_MS)
    handler.postDelayed(expirationCheckRunnable, delayMs)
  }

  /**
   * Permanently deletes all unpinned entries whose immutable [ClipboardEntry.expiresAtMillis]
   * has been reached at [nowMillis], updates [entries] StateFlow, persists the removal to
   * SharedPreferences, records tombstones so expired items still sitting in Android's system
   * clipboard are NEVER resurrected as new copies, and schedules the next expiration check.
   */
  fun purgeExpiredEntries(nowMillis: Long = clock()) = synchronized(lock) {
    purgeExpiredEntriesLocked(nowMillis)
  }

  private fun purgeExpiredEntriesLocked(
    nowMillis: Long,
    persistEvenIfUnchanged: Boolean = false,
  ): Boolean {
    val expired = ArrayList<ClipboardEntry>()
    val remaining = ArrayList<ClipboardEntry>(allStoredEntries.size)
    for (entry in allStoredEntries) {
      if (entry.isExpired(nowMillis)) {
        expired.add(entry)
      } else {
        remaining.add(entry)
      }
    }
    val sortedRemaining = sortEntriesGroupedByPinLocked(remaining)
    var didDeleteExpired = false
    if (expired.isNotEmpty()) {
      didDeleteExpired = true
      val expiredTexts = HashSet<String>(expired.size)
      for (entry in expired) {
        expiredTexts.add(entry.text)
        addTombstoneLocked(entry.text, nowMillis)
      }
      allStoredEntries = sortedRemaining
      _entries.value = sortedRemaining
      saveToPrefsLocked(sortedRemaining)
      safelyClearSystemClipboardIfMatchingAny(expiredTexts)
    } else {
      if (sortedRemaining != allStoredEntries) {
        allStoredEntries = sortedRemaining
      }
      if (sortedRemaining != _entries.value) {
        _entries.value = sortedRemaining
      }
      if (persistEvenIfUnchanged) {
        saveToPrefsLocked(sortedRemaining)
      }
    }
    scheduleNextExpirationCheckLocked(nowMillis)
    return didDeleteExpired
  }

  fun syncFromSystemClipboard() {
    syncFromSystemClipboard(isListenerTriggered = false)
  }

  fun syncFromSystemClipboard(isListenerTriggered: Boolean) {
    synchronized(lock) {
      syncFromSystemClipboardLocked(isListenerTriggered)
    }
  }

  /**
   * Programmatically adds or refreshes a clipboard text item (also used by direct copy helpers
   * and testing). Calculates the immutable `expiresAtMillis = copiedAtMillis + selectedDuration`
   * using the currently selected [autoDeleteDuration] at the moment of copying.
   */
  fun addOrUpdateClipText(
    rawInputText: String,
    copiedAtMillis: Long = clock(),
    isSensitive: Boolean = false,
  ) = synchronized(lock) {
    if (isSensitive) return@synchronized
    val normalizedText = normalizeClipboardText(rawInputText) ?: return@synchronized
    insertOrPromoteClipLocked(
      rawText = normalizedText,
      nowMillis = copiedAtMillis,
    )
  }

  private fun syncFromSystemClipboardLocked(isListenerTriggered: Boolean) {
    val now = clock()
    purgeExpiredEntriesLocked(now)
    if (isInternalClipboardClearing) return
    val clip = systemClipboard?.primaryClip ?: return
    if (clip.itemCount <= 0) return

    // Respect Android sensitive clipboard metadata (e.g., passwords / credit cards / sensitive extras)
    if (isClipMarkedSensitive(clip)) {
      return
    }

    val coerced = clip.getItemAt(0)?.coerceToText(appContext)?.toString() ?: return
    val rawText = normalizeClipboardText(coerced) ?: return

    val tombstone = tombstones[rawText]
    if (tombstone != null) {
      val clipTimestamp =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          try {
            clip.description?.timestamp ?: 0L
          } catch (_: Throwable) {
            0L
          }
        } else {
          0L
        }

      val isNewCopy =
        (isListenerTriggered && clipEventCounter > tombstone.eventCount) ||
          (clipTimestamp > 0L &&
            tombstone.clipTimestamp > 0L &&
            clipTimestamp > tombstone.clipTimestamp &&
            clipEventCounter >= tombstone.eventCount)

      if (isNewCopy) {
        tombstones.remove(rawText)
      } else {
        // Drop deleted or expired text to prevent unexpected resurrection from systemClipboard
        return
      }
    }

    val activeVisible = _entries.value
    val mostRecentCopied =
      activeVisible.maxWithOrNull(
        compareBy<ClipboardEntry> { it.createdAtMillis }.thenBy { it.id }
      )
    if (!isListenerTriggered && (activeVisible.firstOrNull()?.text == rawText || mostRecentCopied?.text == rawText)) {
      return
    }
    if (isListenerTriggered && mostRecentCopied?.text == rawText) {
      return
    }

    insertOrPromoteClipLocked(rawText = rawText, nowMillis = now)
  }

  private fun insertOrPromoteClipLocked(rawText: String, nowMillis: Long) {
    purgeExpiredEntriesLocked(nowMillis)
    val selectedDurationAtCopy = _autoDeleteDuration.value
    val capacity = _maxCapacity.value
    val currentActive = allStoredEntries
    val existingEntry = currentActive.firstOrNull { it.text == rawText }
    val existingPinned = existingEntry?.isPinned ?: false
    val entryId = existingEntry?.id ?: nextId++
    val calculatedExpiresAt =
      selectedDurationAtCopy.durationMillis?.let { ttl -> nowMillis + ttl }

    // If re-copied, remove any stale tombstone for this text
    tombstones.remove(rawText)

    val filtered = currentActive.filterNot { it.text == rawText }
    val newEntry =
      ClipboardEntry(
        id = entryId,
        text = rawText,
        isPinned = existingPinned,
        createdAtMillis = nowMillis,
        lastModifiedMillis = nowMillis,
        selectedRetentionDuration = selectedDurationAtCopy,
        expiresAtMillis = calculatedExpiresAt,
      )
    val combined =
      buildList {
        add(newEntry)
        addAll(filtered)
      }
    val grouped =
      sortEntriesGroupedByPinLocked(
        candidates = combined,
        newlyPinnedId = if (existingPinned) entryId else null,
      )
    val updated = enforceCapacityLimitLocked(grouped, capacity)

    allStoredEntries = updated
    _entries.value = updated
    saveToPrefsLocked(updated)
    scheduleNextExpirationCheckLocked(nowMillis)
  }

  private fun normalizeClipboardText(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.length > MAX_CLIP_TEXT_LENGTH) {
      trimmed.substring(0, MAX_CLIP_TEXT_LENGTH)
    } else {
      trimmed
    }
  }

  /**
   * Checks Android's [ClipDescription.EXTRA_IS_SENSITIVE] flag (and legacy/OEM sensitive extras)
   * so sensitive passwords/OTPs copied to the system clipboard are never retained in history.
   */
  internal fun isClipMarkedSensitive(clip: ClipData): Boolean {
    val description = clip.description ?: return false
    val extras: PersistableBundle = description.extras ?: return false
    return try {
      val standardKey =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          ClipDescription.EXTRA_IS_SENSITIVE
        } else {
          "android.content.extra.IS_SENSITIVE"
        }
      extras.getBoolean(standardKey, false) ||
        extras.getBoolean("android.content.extra.IS_SENSITIVE", false) ||
        extras.getBoolean("is_sensitive", false)
    } catch (_: Throwable) {
      false
    }
  }

  fun togglePin(id: Long) = synchronized(lock) {
    val now = clock()
    var becamePinned = false
    val toggled =
      allStoredEntries.map { entry ->
        if (entry.id == id) {
          val newPinState = !entry.isPinned
          becamePinned = newPinState
          entry.copy(
            isPinned = newPinState,
            lastModifiedMillis = now,
          )
        } else {
          entry
        }
      }
    val grouped =
      sortEntriesGroupedByPinLocked(
        candidates = toggled,
        newlyPinnedId = if (becamePinned) id else null,
      )
    val capped = enforceCapacityLimitLocked(grouped, _maxCapacity.value)
    allStoredEntries = capped
    _entries.value = capped
    saveToPrefsLocked(capped)
    scheduleNextExpirationCheckLocked(now)
  }

  /**
   * Updates the text of an existing clipboard entry in-place while preserving its unique [id],
   * original [ClipboardEntry.createdAtMillis], original [ClipboardEntry.selectedRetentionDuration],
   * immutable [ClipboardEntry.expiresAtMillis], group position, and [ClipboardEntry.isPinned] state.
   * If another entry already had the exact same [newText], deduplicates cleanly while keeping
   * the edited entry's identity and any pinned status.
   */
  fun editEntry(id: Long, newText: String): Boolean = synchronized(lock) {
    val normalized = normalizeClipboardText(newText) ?: return@synchronized false
    val now = clock()
    purgeExpiredEntriesLocked(now)
    val target = allStoredEntries.firstOrNull { it.id == id } ?: return@synchronized false
    val collidingPinned =
      allStoredEntries.any { it.id != id && it.text == normalized && it.isPinned }

    val updated =
      sortEntriesGroupedByPinLocked(
        allStoredEntries
          .filterNot { it.id != id && it.text == normalized }
          .map { entry ->
            if (entry.id == id) {
              entry.copy(
                text = normalized,
                isPinned = entry.isPinned || collidingPinned,
                lastModifiedMillis = now,
              )
            } else {
              entry
            }
          }
      )
    if (target.text != normalized) {
      addTombstoneLocked(target.text, now)
    }
    allStoredEntries = updated
    _entries.value = updated
    saveToPrefsLocked(updated)
    scheduleNextExpirationCheckLocked(now)
    true
  }

  fun removeEntry(id: Long) = synchronized(lock) {
    val now = clock()
    purgeExpiredEntriesLocked(now)
    val target = allStoredEntries.firstOrNull { it.id == id } ?: return@synchronized
    val updated = allStoredEntries.filterNot { it.id == id }
    allStoredEntries = updated
    _entries.value = updated
    addTombstoneLocked(target.text, now)
    saveToPrefsLocked(updated)
    safelyClearSystemClipboardIfMatchingAny(setOf(target.text))
    scheduleNextExpirationCheckLocked(now)
  }

  fun clearUnpinned() = synchronized(lock) {
    val now = clock()
    val unpinned = allStoredEntries.filterNot { it.isPinned }
    if (unpinned.isEmpty()) return@synchronized
    val unpinnedTexts = unpinned.map { it.text }.toSet()
    for (entry in unpinned) {
      addTombstoneLocked(entry.text, now)
    }
    val updated = allStoredEntries.filter { it.isPinned }
    allStoredEntries = updated
    _entries.value = updated
    saveToPrefsLocked(updated)
    safelyClearSystemClipboardIfMatchingAny(unpinnedTexts)
    scheduleNextExpirationCheckLocked(now)
  }

  fun clearAll() = synchronized(lock) {
    val now = clock()
    val current = allStoredEntries
    val allTexts = current.map { it.text }.toSet()
    for (entry in current) {
      addTombstoneLocked(entry.text, now)
    }
    try {
      val sysRaw =
        systemClipboard?.primaryClip?.takeIf { it.itemCount > 0 }
          ?.getItemAt(0)
          ?.coerceToText(appContext)
          ?.toString()
          ?.let(::normalizeClipboardText)
      if (sysRaw != null) {
        addTombstoneLocked(sysRaw, now)
      }
    } catch (_: Throwable) {}

    allStoredEntries = emptyList()
    _entries.value = emptyList()
    saveToPrefsLocked(emptyList())
    if (allTexts.isNotEmpty()) {
      safelyClearSystemClipboardIfMatchingAny(allTexts)
    }
    scheduleNextExpirationCheckLocked(now)
  }

  fun release() = synchronized(lock) {
    isReleased = true
    mainHandler?.removeCallbacks(expirationCheckRunnable)
    try {
      systemClipboard?.removePrimaryClipChangedListener(clipChangedListener)
    } catch (e: Throwable) {
      Log.w(TAG, "Failed to remove clip listener", e)
    }
  }

  private fun addTombstoneLocked(text: String, nowMillis: Long = clock()) {
    val currentClipTimestamp =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
          systemClipboard?.primaryClip?.description?.timestamp ?: 0L
        } catch (_: Throwable) {
          0L
        }
      } else {
        0L
      }
    tombstones[text] =
      Tombstone(
        timestamp = nowMillis,
        eventCount = clipEventCounter,
        clipTimestamp = currentClipTimestamp,
      )
    if (tombstones.size > MAX_TOMBSTONES) {
      val oldestKey = tombstones.entries.minByOrNull { it.value.timestamp }?.key
      if (oldestKey != null) {
        tombstones.remove(oldestKey)
      }
    }
  }

  private fun safelyClearSystemClipboardIfMatchingAny(texts: Set<String>) {
    if (systemClipboard == null) return
    try {
      val clip = systemClipboard.primaryClip
      if (clip != null && clip.itemCount > 0) {
        val raw = clip.getItemAt(0)?.coerceToText(appContext)?.toString()?.trim()
        if (raw != null && texts.contains(raw)) {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            isInternalClipboardClearing = true
            try {
              systemClipboard.clearPrimaryClip()
            } finally {
              isInternalClipboardClearing = false
            }
          }
        }
      }
    } catch (e: Throwable) {
      Log.w(TAG, "Unable to clear system clipboard: ${e.message}")
    }
  }

  private fun saveToPrefsLocked(entries: List<ClipboardEntry>) {
    val p = getPrefs() ?: return
    try {
      val array = JSONArray()
      for (entry in entries) {
        val obj = JSONObject()
        obj.put("id", entry.id)
        obj.put("text", entry.text)
        obj.put("pinned", entry.isPinned)
        obj.put("createdAt", entry.createdAtMillis)
        obj.put("copiedAt", entry.createdAtMillis)
        obj.put("lastModified", entry.lastModifiedMillis)
        obj.put("retentionKey", entry.selectedRetentionDuration.key)
        obj.put("retentionDurationMs", entry.selectedRetentionDuration.durationMillis ?: -1L)
        obj.put("expiresAt", entry.expiresAtMillis ?: -1L)
        array.put(obj)
      }
      val tombstoneArray = JSONArray()
      for ((text, tombstone) in tombstones) {
        val obj = JSONObject()
        obj.put("text", text)
        obj.put("ts", tombstone.timestamp)
        obj.put("cnt", tombstone.eventCount)
        tombstoneArray.put(obj)
      }
      p.edit()
        .putString(KEY_ENTRIES, array.toString())
        .putString(KEY_TOMBSTONES, tombstoneArray.toString())
        .putLong(KEY_NEXT_ID, nextId)
        .putString(KEY_AUTO_DELETE_DURATION, _autoDeleteDuration.value.key)
        .putInt(KEY_MAX_CAPACITY, _maxCapacity.value)
        .apply()
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to persist clipboard state", e)
    }
  }

  private fun loadFromPrefsLocked(
    p: SharedPreferences,
    fallbackGlobalDuration: ClipboardAutoDeleteDuration,
    now: Long,
  ): List<ClipboardEntry> {
    try {
      val rawTombstones = p.getString(KEY_TOMBSTONES, null)
      if (!rawTombstones.isNullOrEmpty()) {
        try {
          val tombstoneArray = JSONArray(rawTombstones)
          for (i in 0 until tombstoneArray.length()) {
            val obj = tombstoneArray.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
            if (text.isNotEmpty()) {
              val ts = obj.optLong("ts", 0L)
              val cnt = obj.optLong("cnt", 0L)
              tombstones[text] = Tombstone(ts, cnt)
            }
          }
        } catch (t: Throwable) {
          Log.w(TAG, "Corrupted tombstones JSON, resetting tombstones", t)
          tombstones.clear()
        }
      }
      nextId = p.getLong(KEY_NEXT_ID, 1L).coerceAtLeast(1L)

      val rawEntries = p.getString(KEY_ENTRIES, null) ?: return emptyList()
      val array = JSONArray(rawEntries)
      val list = ArrayList<ClipboardEntry>(array.length())
      for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val id = obj.optLong("id", -1L)
        val text = obj.optString("text", "")
        if (id <= 0L || text.isEmpty()) continue
        val isPinned = obj.optBoolean("pinned", false)
        val createdAt =
          obj.optLong("copiedAt", obj.optLong("createdAt", now)).let { if (it > 0L) it else now }
        val lastModified =
          obj.optLong("lastModified", createdAt).let { if (it > 0L) it else createdAt }
        val storedRetentionKey = obj.optString("retentionKey", "").takeIf { it.isNotEmpty() }
        val itemRetentionDuration =
          if (storedRetentionKey != null) {
            ClipboardAutoDeleteDuration.fromKey(storedRetentionKey)
          } else {
            fallbackGlobalDuration
          }
        val itemExpiresAt: Long? =
          if (obj.has("expiresAt")) {
            val rawExp = obj.optLong("expiresAt", -1L)
            if (rawExp > 0L) rawExp else null
          } else {
            itemRetentionDuration.durationMillis?.let { ttl -> createdAt + ttl }
          }

        list.add(
          ClipboardEntry(
            id = id,
            text = text,
            isPinned = isPinned,
            createdAtMillis = createdAt,
            lastModifiedMillis = lastModified,
            selectedRetentionDuration = itemRetentionDuration,
            expiresAtMillis = itemExpiresAt,
          )
        )
      }
      if (list.isNotEmpty()) {
        val maxExistingId = list.maxOf { it.id }
        if (nextId <= maxExistingId) {
          nextId = maxExistingId + 1L
        }
      }
      return list
    } catch (e: Throwable) {
      Log.e(TAG, "Failed to load clipboard state from potentially corrupted prefs", e)
      return emptyList()
    }
  }

  companion object {
    private const val TAG = "ClipboardController"
    private const val PREFS_NAME = "com.example.clipboard_prefs"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_TOMBSTONES = "tombstones"
    private const val KEY_NEXT_ID = "next_id"
    private const val KEY_AUTO_DELETE_DURATION = "auto_delete_duration"
    private const val KEY_MAX_CAPACITY = "max_capacity"
    private const val MAX_SCHEDULER_STEP_MS = 15_000L
    const val DEFAULT_MAX_CLIPS = 25
    const val MIN_MAX_CLIPS = 5
    const val MAX_MAX_CLIPS = 100
    private const val MAX_TOMBSTONES = 50
    private const val MAX_CLIP_TEXT_LENGTH = 2000
  }
}
