package com.example.learning.privacy

import android.content.Context
import androidx.core.os.UserManagerCompat
import java.security.KeyStore

/**
 * Direct Boot and Credential-Encrypted storage safety guard for the offline Personal Learning
 * System.
 *
 * Security Invariants:
 * - Personal Learning must remain completely inactive until [UserManagerCompat.isUserUnlocked]
 *   returns `true`.
 * - Never opens or creates learning database files, preference files, or encryption keys while
 *   the device is locked (Direct Boot mode).
 * - Fails closed (`false` / `null`) whenever unlock state or Android Keystore availability
 *   cannot be verified safely, while never interrupting normal keyboard input.
 * - Zero logging of user text or sensitive state.
 */
object DirectBootGuard {

  @Volatile
  internal var unlockCheckOverride: ((Context) -> Boolean)? = null

  @Volatile
  internal var keystoreAvailabilityOverride: (() -> Boolean)? = null

  /**
   * Returns `true` only when the user has unlocked Credential-Encrypted (CE) storage.
   * Always fails closed (`false`) if the unlock state cannot be queried safely.
   */
  fun isUserUnlocked(context: Context?): Boolean {
    if (context == null) return false
    val appContext = context.applicationContext ?: context
    val override = unlockCheckOverride
    if (override != null) {
      return runCatching { override(appContext) }.getOrDefault(false)
    }
    return runCatching { UserManagerCompat.isUserUnlocked(appContext) }.getOrDefault(false)
  }

  /**
   * Verifies that BOTH:
   * 1. Credential-Encrypted storage is unlocked (`UserManagerCompat.isUserUnlocked == true`), AND
   * 2. The Android Keystore provider is reachable without error.
   *
   * Never touches learning database files or generates encryption keys when the device is locked.
   */
  fun isStorageAndCryptoReady(context: Context?): Boolean {
    if (!isUserUnlocked(context)) return false
    val override = keystoreAvailabilityOverride
    if (override != null) {
      return runCatching { override() }.getOrDefault(false)
    }
    return runCatching {
      val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER)
      keyStore.load(null)
      true
    }.getOrDefault(false)
  }

  /**
   * Executes [block] only if the device is unlocked and CE storage is available.
   * Returns `null` safely if the device is locked or if a storage/security exception occurs.
   */
  inline fun <T> runOnlyWhenUnlocked(context: Context?, block: () -> T): T? {
    if (!isUserUnlocked(context)) return null
    return try {
      block()
    } catch (_: Throwable) {
      null
    }
  }

  internal fun resetForTesting() {
    unlockCheckOverride = null
    keystoreAvailabilityOverride = null
  }

  private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
}
