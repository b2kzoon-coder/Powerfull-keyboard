package com.example.learning.engine

import android.content.Context
import android.content.SharedPreferences
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local-only, backup-excluded consent and per-language toggle store for Personal Learning.
 *
 * Security & Privacy Guarantees:
 * - Persisted exclusively inside `personal_learning_prefs.xml` (explicitly excluded from Android
 *   Auto Backup and Device-to-Device Transfer in `backup_rules.xml` and `data_extraction_rules.xml`).
 * - Stores ONLY boolean consent/pause/language toggles and consent timestamp — NEVER stores user
 *   vocabulary, phrases, corrections, or encryption keys.
 * - Defaults strictly to DISABLED (`isLearningEnabled = false`) until explicit user consent.
 * - Strictly gated by [DirectBootGuard.isUserUnlocked]; fails closed as disabled while locked.
 */
class PersonalLearningConsentStore(
  context: Context,
  private val prefsFileName: String = DEFAULT_PREFS_NAME,
) {

  private val appContext: Context = context.applicationContext ?: context
  private val lock = Any()

  @Volatile
  private var prefs: SharedPreferences? = null

  @Volatile
  private var loadedFromDisk: Boolean = false

  private val _state = MutableStateFlow(PersonalLearningConsentState())
  val state: StateFlow<PersonalLearningConsentState> = _state.asStateFlow()

  init {
    reloadIfUnlocked()
  }

  /**
   * Returns current consent state, failing closed (`isLearningEnabled = false`) whenever the device
   * is still locked in Direct Boot mode.
   */
  fun currentState(): PersonalLearningConsentState {
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      return PersonalLearningConsentState(isLearningEnabled = false, isLearningPaused = false)
    }
    if (!loadedFromDisk) {
      reloadIfUnlocked()
    }
    return _state.value
  }

  fun isActiveForLanguage(languageId: String): Boolean {
    val snapshot = currentState()
    return snapshot.isActiveForLanguage(LanguageManager.normalizeLanguageId(languageId))
  }

  /**
   * Reloads persisted consent flags once Credential-Encrypted storage is unlocked.
   */
  fun reloadIfUnlocked(): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      return false
    }
    return synchronized(lock) {
      val p =
        prefs
          ?: runCatching {
            appContext.getSharedPreferences(prefsFileName, Context.MODE_PRIVATE)
          }.getOrNull()
          ?: return false
      prefs = p
      loadedFromDisk = true
      val loaded = readStateLocked(p)
      if (_state.value != loaded) {
        _state.value = loaded
      }
      true
    }
  }

  /**
   * Explicitly grants or revokes user consent for offline Personal Learning.
   * Returns `false` if the device is locked (Direct Boot) and state cannot be persisted.
   */
  fun setLearningEnabled(
    enabled: Boolean,
    timestampMs: Long = System.currentTimeMillis(),
  ): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return false
    return synchronized(lock) {
      val p = ensurePrefsLocked() ?: return false
      val consentTs =
        if (enabled) {
          val existingTs = p.getLong(KEY_CONSENT_GRANTED_AT_MS, 0L)
          if (existingTs > 0L) existingTs else timestampMs
        } else {
          0L
        }
      p.edit()
        .putBoolean(KEY_LEARNING_ENABLED, enabled)
        .putLong(KEY_CONSENT_GRANTED_AT_MS, consentTs)
        .apply()
      _state.value = readStateLocked(p)
      true
    }
  }

  /**
   * Temporarily pauses or resumes learning without revoking consent or erasing stored vocabulary.
   */
  fun setLearningPaused(paused: Boolean): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return false
    return synchronized(lock) {
      val p = ensurePrefsLocked() ?: return false
      p.edit().putBoolean(KEY_LEARNING_PAUSED, paused).apply()
      _state.value = readStateLocked(p)
      true
    }
  }

  /**
   * Enables or disables learning independently for a single normalized language profile.
   */
  fun setLanguageLearningEnabled(languageId: String, enabled: Boolean): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return false
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    return synchronized(lock) {
      val p = ensurePrefsLocked() ?: return false
      val updatedDisabled =
        p.getStringSet(KEY_DISABLED_LANGUAGES, emptySet())
          ?.map { LanguageManager.normalizeLanguageId(it) }
          ?.toMutableSet()
          ?: mutableSetOf()
      if (enabled) {
        updatedDisabled.remove(normalizedLang)
      } else {
        updatedDisabled.add(normalizedLang)
      }
      p.edit().putStringSet(KEY_DISABLED_LANGUAGES, updatedDisabled.toSet()).apply()
      _state.value = readStateLocked(p)
      true
    }
  }

  /**
   * Resets all consent flags back to the strict default-disabled state.
   */
  fun resetAllConsent(): Boolean {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return false
    return synchronized(lock) {
      val p = ensurePrefsLocked() ?: return false
      p.edit().clear().apply()
      _state.value = PersonalLearningConsentState()
      true
    }
  }

  private fun ensurePrefsLocked(): SharedPreferences? {
    val current = prefs
    if (current != null) return current
    return runCatching {
      appContext.getSharedPreferences(prefsFileName, Context.MODE_PRIVATE).also {
        prefs = it
        loadedFromDisk = true
      }
    }.getOrNull()
  }

  private fun readStateLocked(p: SharedPreferences): PersonalLearningConsentState {
    val disabled =
      p.getStringSet(KEY_DISABLED_LANGUAGES, emptySet())
        ?.map { LanguageManager.normalizeLanguageId(it) }
        ?.toSet()
        ?: emptySet()
    return PersonalLearningConsentState(
      isLearningEnabled = p.getBoolean(KEY_LEARNING_ENABLED, false),
      isLearningPaused = p.getBoolean(KEY_LEARNING_PAUSED, false),
      consentGrantedAtMs = p.getLong(KEY_CONSENT_GRANTED_AT_MS, 0L),
      disabledLanguageIds = disabled,
    )
  }

  companion object {
    /**
     * Matches `PersonalLearningPrivacyGuard.EXCLUDED_BACKUP_PREFS_PATH` (`personal_learning_prefs.xml`).
     */
    const val DEFAULT_PREFS_NAME = "personal_learning_prefs"

    private const val KEY_LEARNING_ENABLED = "learning_enabled"
    private const val KEY_LEARNING_PAUSED = "learning_paused"
    private const val KEY_CONSENT_GRANTED_AT_MS = "consent_granted_at_ms"
    private const val KEY_DISABLED_LANGUAGES = "disabled_languages"

    @Volatile private var sharedInstance: PersonalLearningConsentStore? = null

    /**
     * Returns the shared process-wide consent store so toggles changed in Settings take effect
     * immediately in [com.example.ime.PersonalKeyboardService] without cross-instance lag.
     */
    fun getInstance(context: Context): PersonalLearningConsentStore {
      return sharedInstance
        ?: synchronized(this) {
          sharedInstance
            ?: PersonalLearningConsentStore(context.applicationContext ?: context).also {
              sharedInstance = it
            }
        }
    }

    internal fun resetSingletonForTests() {
      synchronized(this) {
        sharedInstance = null
      }
    }
  }
}
