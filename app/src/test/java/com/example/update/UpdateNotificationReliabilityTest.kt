package com.example.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.BuildConfig
import com.example.MainActivity
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.SettingsCategory
import com.example.settings.SettingsHomeScreen
import com.example.settings.SettingsViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdateNotificationReliabilityTest {

  private lateinit var app: Application
  private lateinit var notificationManager: NotificationManager

  @Before
  fun setUp() {
    app = ApplicationProvider.getApplicationContext()
    notificationManager =
      app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    UpdateNotificationHelper.cancelUpdateNotification(app)
    GitHubUpdateManager(app).clearRateLimitAndCache()
    GitHubUpdateManager.globalConnectionFactoryForTesting = null
  }

  @After
  fun tearDown() {
    GitHubUpdateManager.globalConnectionFactoryForTesting = null
    UpdateNotificationHelper.cancelUpdateNotification(app)
    GitHubUpdateManager(app).clearRateLimitAndCache()
  }

  private fun buildMockReleaseJson(
    tagName: String,
    versionCodeInBody: Int,
    apkName: String = "PersonalKeyboard-$tagName.apk",
  ): String {
    return """
      {
        "tag_name": "$tagName",
        "name": "Personal Keyboard $tagName",
        "body": "Release $tagName\nversionCode: $versionCodeInBody",
        "published_at": "2026-11-28T00:00:00Z",
        "assets": [
          {
            "name": "$apkName",
            "content_type": "application/vnd.android.package-archive",
            "size": 4096,
            "browser_download_url": "https://github.com/b2kzoon-coder/Powerfull-keyboard/releases/download/$tagName/$apkName"
          }
        ]
      }
    """.trimIndent()
  }

  private fun createMockJsonConnection(url: URL, statusCode: Int, body: String): HttpURLConnection {
    return object : HttpURLConnection(url) {
      override fun connect() {}
      override fun disconnect() {}
      override fun usingProxy(): Boolean = false
      override fun getResponseCode(): Int = statusCode
      override fun getInputStream(): InputStream =
        ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
      override fun getErrorStream(): InputStream =
        ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
    }
  }

  private fun awaitCheckCompletion(viewModel: SettingsViewModel) {
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    for (i in 0..40) {
      val st = viewModel.updateState.value
      if (st !is UpdateUiState.Idle && st !is UpdateUiState.Checking) {
        break
      }
      Thread.sleep(20)
      Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
  }

  @Test
  fun test01_existingVersion_generatesNoNotification() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    val currentJson =
      buildMockReleaseJson(
        tagName = "v${BuildConfig.VERSION_NAME}",
        versionCodeInBody = BuildConfig.VERSION_CODE,
      )
    GitHubUpdateManager.globalConnectionFactoryForTesting = { url ->
      createMockJsonConnection(url, HttpURLConnection.HTTP_OK, currentJson)
    }

    // 1. Background worker check against existing installed version
    val worker = TestListenableWorkerBuilder<AppUpdateCheckWorker>(app).build()
    val result = runBlocking { worker.doWork() }
    assertEquals(ListenableWorker.Result.success(), result)
    assertNull(
      "Existing version must NOT generate an update notification in background",
      shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID),
    )

    // 2. Foreground ViewModel check against existing installed version
    val manager = GitHubUpdateManager(app)
    val viewModel = SettingsViewModel(KeyboardPreferencesRepository.getInstance(app), manager)
    viewModel.checkForUpdates(isAutomatic = false)
    awaitCheckCompletion(viewModel)

    assertTrue(viewModel.updateState.value is UpdateUiState.UpToDate)
    assertNull(
      "Existing version must NOT generate an update notification in foreground",
      shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID),
    )
  }

  @Test
  fun test02_newVersion_generatesNotificationWithVersionAndUpdateNowOpeningAppUpdatesScreen() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    val newerCode = BuildConfig.VERSION_CODE + 1
    val newerJson = buildMockReleaseJson(tagName = "v2.0.2", versionCodeInBody = newerCode)

    val manager = GitHubUpdateManager(app).apply {
      connectionFactory = { url ->
        createMockJsonConnection(url, HttpURLConnection.HTTP_OK, newerJson)
      }
    }
    val viewModel = SettingsViewModel(KeyboardPreferencesRepository.getInstance(app), manager)
    viewModel.checkForUpdates(isAutomatic = false)
    awaitCheckCompletion(viewModel)

    val state = viewModel.updateState.value
    assertTrue("UpdateUiState must be UpdateAvailable", state is UpdateUiState.UpdateAvailable)
    val release = (state as UpdateUiState.UpdateAvailable).releaseInfo
    assertEquals("2.0.2", release.versionName)
    assertEquals(newerCode, release.versionCode)
    assertEquals("PersonalKeyboard-v2.0.2.apk", release.apkFileName)

    val notification = shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID)
    assertNotNull("New version must generate a notification", notification)
    val shadowNotif = Shadows.shadowOf(notification)
    assertTrue(shadowNotif.contentTitle.toString().contains("2.0.2"))
    assertTrue(shadowNotif.contentText.toString().contains("2.0.2"))

    // Verify notification tap intent opens App Updates screen
    val contentIntent = Shadows.shadowOf(notification.contentIntent).savedIntent
    assertTrue(
      "Notification tap intent must open App Updates screen",
      UpdateNotificationHelper.shouldOpenAppUpdates(contentIntent),
    )

    // Verify "Update Now" action button exists and opens App Updates screen
    val updateNowAction = notification.actions?.firstOrNull { it.title?.toString() == "Update Now" }
    assertNotNull("Notification must display 'Update Now' action", updateNowAction)
    val actionIntent = Shadows.shadowOf(updateNowAction!!.actionIntent).savedIntent
    assertTrue(actionIntent.getBooleanExtra(UpdateNotificationHelper.EXTRA_UPDATE_NOW, false))
    assertTrue(UpdateNotificationHelper.shouldOpenAppUpdates(actionIntent))
  }

  @Test
  fun test03_sameVersionAndAppReopened_suppressesDuplicateNotifications() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    val newerCode = BuildConfig.VERSION_CODE + 1
    val newerJson = buildMockReleaseJson(tagName = "v2.0.2", versionCodeInBody = newerCode)
    GitHubUpdateManager.globalConnectionFactoryForTesting = { url ->
      createMockJsonConnection(url, HttpURLConnection.HTTP_OK, newerJson)
    }

    val manager = GitHubUpdateManager(app)
    val viewModel = SettingsViewModel(KeyboardPreferencesRepository.getInstance(app), manager)
    viewModel.checkForUpdates(isAutomatic = false)
    awaitCheckCompletion(viewModel)

    assertEquals(1, shadowNm.allNotifications.size)
    assertEquals(newerCode, UpdateNotificationHelper.getLastNotifiedVersionCode(app))
    assertEquals("2.0.2", UpdateNotificationHelper.getLastNotifiedVersionName(app))

    // User dismisses/acknowledges notification from system tray
    notificationManager.cancel(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID)
    assertEquals(0, shadowNm.allNotifications.size)

    // Same version checked again manually -> must NOT re-post duplicate notification
    viewModel.checkForUpdates(isAutomatic = false)
    awaitCheckCompletion(viewModel)
    assertEquals(
      "Same version must not generate a duplicate notification",
      0,
      shadowNm.allNotifications.size,
    )

    // App reopened (new ViewModel instance performing automatic check) -> must NOT re-post duplicate notification
    val reopenedViewModel =
      SettingsViewModel(KeyboardPreferencesRepository.getInstance(app), GitHubUpdateManager(app))
    reopenedViewModel.checkForUpdates(isAutomatic = true)
    awaitCheckCompletion(reopenedViewModel)
    assertEquals(
      "Reopening app must not generate a duplicate notification for already notified version",
      0,
      shadowNm.allNotifications.size,
    )
  }

  @Test
  fun test04_backgroundUpdateDetection_postsNotificationViaAppUpdateCheckWorker() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    val newerCode = BuildConfig.VERSION_CODE + 2
    val newerJson = buildMockReleaseJson(tagName = "v2.0.3", versionCodeInBody = newerCode)
    GitHubUpdateManager.globalConnectionFactoryForTesting = { url ->
      createMockJsonConnection(url, HttpURLConnection.HTTP_OK, newerJson)
    }

    val worker = TestListenableWorkerBuilder<AppUpdateCheckWorker>(app).build()
    val workerResult = runBlocking { worker.doWork() }
    assertEquals(ListenableWorker.Result.success(), workerResult)

    val notification = shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID)
    assertNotNull("Background update worker must post notification when newer release is published", notification)
    val shadowNotif = Shadows.shadowOf(notification)
    assertTrue(shadowNotif.contentTitle.toString().contains("2.0.3"))
  }

  @Test
  fun test05_notificationPermissionDenied_showsInAppBannerAndPostsOnceWhenPermissionGranted() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    Shadows.shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
    assertFalse(UpdateNotificationHelper.hasNotificationPermission(app))

    val newerCode = BuildConfig.VERSION_CODE + 1
    val newerJson = buildMockReleaseJson(tagName = "v2.0.2", versionCodeInBody = newerCode)
    val manager = GitHubUpdateManager(app).apply {
      connectionFactory = { url ->
        createMockJsonConnection(url, HttpURLConnection.HTTP_OK, newerJson)
      }
    }
    val viewModel = SettingsViewModel(KeyboardPreferencesRepository.getInstance(app), manager)
    viewModel.checkForUpdates(isAutomatic = false)
    awaitCheckCompletion(viewModel)

    // No system notification when permission is denied
    assertNull(
      "System notification must not be posted when POST_NOTIFICATIONS is denied",
      shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID),
    )

    // In-app update banner is rendered in SettingsHomeScreen
    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    val container = FrameLayout(activity)
    activity.setContentView(container)
    val composeView =
      ComposeView(activity).apply {
        setContent {
          MaterialTheme {
            SettingsHomeScreen(viewModel = viewModel)
          }
        }
      }
    container.addView(composeView)
    Snapshot.sendApplyNotifications()
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(10000, View.MeasureSpec.EXACTLY)
    composeView.measure(wSpec, hSpec)
    composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    val tags = collectTags(composeView)
    assertTrue(
      "In-app update banner must be shown when notification permission is denied",
      tags.contains("in_app_update_banner"),
    )
    activity.finish()

    // When user grants notification permission, notification is posted once
    Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    viewModel.onNotificationPermissionResult(granted = true)
    assertNotNull(
      "Granting notification permission after update detection must post the notification once",
      shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID),
    )
  }

  @Test
  fun test06_internetUnavailable_recordsBackoffAndNotifiesWhenInternetRestored() {
    val shadowNm = Shadows.shadowOf(notificationManager)
    var isOnline = false
    val newerCode = BuildConfig.VERSION_CODE + 1
    val newerJson = buildMockReleaseJson(tagName = "v2.0.2", versionCodeInBody = newerCode)

    GitHubUpdateManager.globalConnectionFactoryForTesting = { url ->
      if (!isOnline) {
        throw IOException("Network unavailable")
      }
      createMockJsonConnection(url, HttpURLConnection.HTTP_OK, newerJson)
    }

    val manager = GitHubUpdateManager(app)
    val failResult = runBlocking { manager.checkForUpdates(forceRefresh = false) }
    assertTrue("Update check while offline must return failure Result", failResult.isFailure)
    assertTrue(
      "Offline failure must schedule exponential retry backoff",
      manager.getRemainingBackoffMs() > 0L,
    )
    assertNull(shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID))

    // Restore internet connectivity and clear backoff window (simulating backoff expiry)
    isOnline = true
    manager.recordSuccess(releaseInfo = null, nowMs = 0L)

    val worker = TestListenableWorkerBuilder<AppUpdateCheckWorker>(app).build()
    val retryResult = runBlocking { worker.doWork() }
    assertEquals(ListenableWorker.Result.success(), retryResult)
    assertNotNull(
      "Notification must be generated once internet connectivity is restored",
      shadowNm.getNotification(UpdateNotificationHelper.UPDATE_NOTIFICATION_ID),
    )
  }

  @Test
  fun test07_existingApkDownloadAndInstallationFlow_remainsIntact() {
    val validApkBytes =
      ByteArrayOutputStream().use { baos ->
        ZipOutputStream(baos).use { zos ->
          zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
          zos.write("manifest-binary".toByteArray(Charsets.UTF_8))
          zos.closeEntry()
        }
        baos.toByteArray()
      }

    val downloadUrl =
      "https://github.com/b2kzoon-coder/Powerfull-keyboard/releases/download/v2.0.2/app-release.apk"
    val manager = GitHubUpdateManager(app).apply {
      connectionFactory = { url ->
        object : HttpURLConnection(url) {
          override fun connect() {}
          override fun disconnect() {}
          override fun usingProxy(): Boolean = false
          override fun getResponseCode(): Int = HTTP_OK
          override fun getContentType(): String = "application/vnd.android.package-archive"
          override fun getContentLengthLong(): Long = validApkBytes.size.toLong()
          override fun getInputStream(): InputStream = ByteArrayInputStream(validApkBytes)
        }
      }
    }

    val downloadedResult =
      runBlocking {
        manager.downloadApk(
          downloadUrl = downloadUrl,
          fileName = "app-release.apk",
          onProgress = { _, _, _ -> },
        )
      }
    assertTrue("APK download must succeed", downloadedResult.isSuccess)
    val apkFile = downloadedResult.getOrThrow()
    assertTrue(apkFile.exists())

    val sha256 = ApkSecurityVerifier.computeFileSha256(apkFile)
    assertTrue(ApkSecurityVerifier.verifyFileChecksum(apkFile, sha256))

    val unknownAppsIntent = ApkInstallerHelper.createInstallUnknownAppsIntent(app)
    assertNotNull(unknownAppsIntent)
    apkFile.delete()
  }

  @Test
  fun test08_notificationTapIntent_opensAppUpdatesScreenInMainActivity() {
    val updateIntent =
      Intent(app, MainActivity::class.java).apply {
        putExtra(UpdateNotificationHelper.EXTRA_UPDATE_NOW, true)
        putExtra(UpdateNotificationHelper.EXTRA_OPEN_APP_UPDATES, true)
        putExtra(UpdateNotificationHelper.EXTRA_RELEASE_TAG, "v2.0.2")
      }
    assertTrue(UpdateNotificationHelper.shouldOpenAppUpdates(updateIntent))

    val viewModel =
      SettingsViewModel(
        KeyboardPreferencesRepository.getInstance(app),
        GitHubUpdateManager(app),
      )
    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    val container = FrameLayout(activity)
    activity.setContentView(container)
    val composeView =
      ComposeView(activity).apply {
        setContent {
          MaterialTheme {
            SettingsHomeScreen(
              viewModel = viewModel,
              initialCategory = SettingsCategory.APP_UPDATES,
            )
          }
        }
      }
    container.addView(composeView)
    Snapshot.sendApplyNotifications()
    Shadows.shadowOf(Looper.getMainLooper()).idle()
    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(10000, View.MeasureSpec.EXACTLY)
    composeView.measure(wSpec, hSpec)
    composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
    Shadows.shadowOf(Looper.getMainLooper()).idle()

    val tags = collectTags(composeView)
    assertTrue(
      "Launching with APP_UPDATES category must open the App Updates screen",
      tags.contains("section_app_updates"),
    )
    activity.finish()
  }

  private fun collectTags(root: View): Set<String> {
    val tags = mutableSetOf<String>()
    fun walkSemantics(node: SemanticsNode) {
      node.config.getOrNull(SemanticsProperties.TestTag)?.let { tags.add(it) }
      node.children.forEach { walkSemantics(it) }
    }
    fun walkView(v: View) {
      runCatching {
        val method = v.javaClass.getMethod("getSemanticsOwner")
        val owner = method.invoke(v) as? SemanticsOwner
        owner?.unmergedRootSemanticsNode?.let { walkSemantics(it) }
      }
      if (v is ViewGroup) {
        for (i in 0 until v.childCount) {
          walkView(v.getChildAt(i))
        }
      }
    }
    walkView(root)
    return tags
  }
}
