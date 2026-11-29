package com.example.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Battery-efficient periodic background worker managed by Android [WorkManager].
 *
 * Checks the official GitHub repository for published APK releases using conditional
 * HTTP headers (ETag / If-Modified-Since) to avoid burning API rate limits or battery.
 *
 * When a newer version is discovered, notifies the user via Android Notification with an
 * "Update Now" action or stores cached release state for the in-app update banner.
 *
 * NOTE: As per Android WorkManager specifications, periodic background work execution
 * is scheduled adaptively by the Android OS (considering Doze mode, battery status, and
 * network conditions) and exact notification delivery times cannot be guaranteed.
 */
class AppUpdateCheckWorker(
  appContext: Context,
  workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

  override suspend fun doWork(): Result =
    withContext(Dispatchers.IO) {
      return@withContext try {
        val manager = GitHubUpdateManager(applicationContext)
        val result = manager.checkForUpdates(forceRefresh = false)
        if (result.isSuccess) {
          val release = result.getOrNull()
          if (release != null && manager.isNewerThanCurrent(release)) {
            UpdateNotificationHelper.notifyUpdateAvailableIfNeeded(applicationContext, release)
          } else {
            UpdateNotificationHelper.cancelUpdateNotification(applicationContext)
          }
        }
        Result.success()
      } catch (_: Throwable) {
        // Return success so transient network drops do not cause excessive retries
        Result.success()
      }
    }

  companion object {
    const val UNIQUE_WORK_NAME = "personal_keyboard_periodic_update_check"
    const val WORK_TAG = "tag_personal_keyboard_update_check"

    /**
     * Enqueues periodic background update checks using [WorkManager].
     *
     * Constraints:
     * - Requires connected network ([NetworkType.CONNECTED])
     * - Requires battery not low ([Constraints.Builder.setRequiresBatteryNotLow])
     */
    fun schedulePeriodicUpdateChecks(context: Context): Boolean {
      return try {
        val appContext = context.applicationContext ?: context
        val constraints =
          Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        val periodicWorkRequest =
          PeriodicWorkRequestBuilder<AppUpdateCheckWorker>(
            24L,
            TimeUnit.HOURS,
          )
            .setConstraints(constraints)
            .addTag(WORK_TAG)
            .build()

        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
          UNIQUE_WORK_NAME,
          ExistingPeriodicWorkPolicy.KEEP,
          periodicWorkRequest,
        )
        true
      } catch (_: Throwable) {
        false
      }
    }
  }
}
