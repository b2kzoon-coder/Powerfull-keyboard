package com.example.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

object UpdateNotificationHelper {
  const val CHANNEL_ID = "personal_keyboard_app_updates"
  const val UPDATE_NOTIFICATION_ID = 1006
  const val EXTRA_UPDATE_NOW = "extra_update_now"
  const val EXTRA_OPEN_APP_UPDATES = "extra_open_app_updates"
  const val EXTRA_RELEASE_TAG = "extra_release_tag"
  private const val PREFS_NAME = "github_update_manager_prefs"
  private const val KEY_LAST_NOTIFIED_VERSION_CODE = "last_notified_update_version_code"
  private const val KEY_LAST_NOTIFIED_VERSION_NAME = "last_notified_update_version_name"

  fun shouldOpenAppUpdates(intent: Intent?): Boolean {
    if (intent == null) return false
    return intent.getBooleanExtra(EXTRA_UPDATE_NOW, false) ||
      intent.getBooleanExtra(EXTRA_OPEN_APP_UPDATES, false)
  }

  fun ensureChannelCreated(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      runCatching {
        val appContext = context.applicationContext ?: context
        val nm =
          appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
          val channel =
            NotificationChannel(
                CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_LOW,
              )
              .apply {
                description = "Notifies when a new version of Personal Keyboard is available"
                setShowBadge(true)
                enableVibration(false)
                setSound(null, null)
              }
          nm.createNotificationChannel(channel)
        }
      }
    }
  }

  fun hasNotificationPermission(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      val granted =
        ContextCompat.checkSelfPermission(
          appContext,
          Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
      if (!granted) return false
    }
    return runCatching {
      val nm =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
          ?: return@runCatching false
      if (!nm.areNotificationsEnabled()) return@runCatching false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = nm.getNotificationChannel(CHANNEL_ID)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
          return@runCatching false
        }
      }
      true
    }.getOrDefault(false)
  }

  fun getLastNotifiedVersionCode(context: Context): Int {
    val appContext = context.applicationContext ?: context
    val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getInt(KEY_LAST_NOTIFIED_VERSION_CODE, -1)
  }

  fun getLastNotifiedVersionName(context: Context): String {
    val appContext = context.applicationContext ?: context
    val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getString(KEY_LAST_NOTIFIED_VERSION_NAME, "").orEmpty()
  }

  fun notifyUpdateAvailableIfNeeded(
    context: Context,
    release: GitHubReleaseInfo,
  ): Boolean {
    val appContext = context.applicationContext ?: context
    ensureChannelCreated(appContext)
    if (!hasNotificationPermission(appContext)) return false

    val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val lastCode = prefs.getInt(KEY_LAST_NOTIFIED_VERSION_CODE, -1)
    val lastName = prefs.getString(KEY_LAST_NOTIFIED_VERSION_NAME, "").orEmpty()
    if (
      lastCode == release.versionCode &&
        lastName == release.versionName &&
        release.versionName.isNotBlank()
    ) {
      return false
    }

    return runCatching {
      val nm =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
          ?: return false
      val launchIntent =
        Intent(appContext, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(EXTRA_OPEN_APP_UPDATES, true)
          putExtra(EXTRA_RELEASE_TAG, release.tagName)
        }
      val pendingFlags =
        PendingIntent.FLAG_UPDATE_CURRENT or
          (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
      val contentIntent = PendingIntent.getActivity(appContext, 0, launchIntent, pendingFlags)

      val updateNowIntent =
        Intent(appContext, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
          putExtra(EXTRA_UPDATE_NOW, true)
          putExtra(EXTRA_OPEN_APP_UPDATES, true)
          putExtra(EXTRA_RELEASE_TAG, release.tagName)
        }
      val updateNowPendingIntent =
        PendingIntent.getActivity(appContext, 1, updateNowIntent, pendingFlags)

      val notification =
        NotificationCompat.Builder(appContext, CHANNEL_ID)
          .setSmallIcon(R.mipmap.ic_launcher)
          .setContentTitle("Personal Keyboard: Version ${release.versionName}")
          .setContentText("Version ${release.versionName} is ready to download. Tap to update now.")
          .setPriority(NotificationCompat.PRIORITY_LOW)
          .setCategory(NotificationCompat.CATEGORY_STATUS)
          .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
          .setNumber(1)
          .setAutoCancel(true)
          .setOnlyAlertOnce(true)
          .setContentIntent(contentIntent)
          .addAction(
            R.mipmap.ic_launcher,
            "Update Now",
            updateNowPendingIntent,
          )
          .build()

      nm.notify(UPDATE_NOTIFICATION_ID, notification)
      prefs
        .edit()
        .putInt(KEY_LAST_NOTIFIED_VERSION_CODE, release.versionCode)
        .putString(KEY_LAST_NOTIFIED_VERSION_NAME, release.versionName)
        .apply()
      true
    }.getOrDefault(false)
  }

  fun cancelUpdateNotification(context: Context) {
    val appContext = context.applicationContext ?: context
    runCatching {
      val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
      nm?.cancel(UPDATE_NOTIFICATION_ID)
    }
    runCatching {
      val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      if (
        prefs.contains(KEY_LAST_NOTIFIED_VERSION_CODE) ||
          prefs.contains(KEY_LAST_NOTIFIED_VERSION_NAME)
      ) {
        prefs
          .edit()
          .remove(KEY_LAST_NOTIFIED_VERSION_CODE)
          .remove(KEY_LAST_NOTIFIED_VERSION_NAME)
          .apply()
      }
    }
  }
}
