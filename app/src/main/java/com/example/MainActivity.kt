package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.example.settings.SettingsCategory
import com.example.settings.SettingsHomeScreen
import com.example.settings.SettingsViewModel
import com.example.ui.theme.PersonalKeyboardAppTheme
import com.example.update.UpdateNotificationHelper

class MainActivity : ComponentActivity() {

  private val settingsViewModel: SettingsViewModel by viewModels {
    SettingsViewModel.Factory(applicationContext)
  }

  private var requestedCategory by mutableStateOf<SettingsCategory?>(null)

  private val audioPermissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
      requestNotificationPermissionIfNeeded()
    }

  private val notificationPermissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      settingsViewModel.onNotificationPermissionResult(granted)
    }

  private fun requestNotificationPermissionIfNeeded() {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
      if (
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
      ) {
        runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
      }
    }
  }

  private fun handleLaunchOrNewIntent(incomingIntent: Intent?) {
    val openAppUpdates = UpdateNotificationHelper.shouldOpenAppUpdates(incomingIntent)
    val isUpdateNow =
      incomingIntent?.getBooleanExtra(UpdateNotificationHelper.EXTRA_UPDATE_NOW, false) == true
    if (openAppUpdates) {
      requestedCategory = SettingsCategory.APP_UPDATES
    }
    settingsViewModel.checkForUpdates(isAutomatic = !isUpdateNow)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()

    if (
      ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
        PackageManager.PERMISSION_GRANTED
    ) {
      runCatching { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
    } else {
      requestNotificationPermissionIfNeeded()
    }

    runCatching {
      com.example.update.AppUpdateCheckWorker.schedulePeriodicUpdateChecks(applicationContext)
    }

    handleLaunchOrNewIntent(intent)

    setContent {
      PersonalKeyboardAppTheme {
        SettingsHomeScreen(
          viewModel = settingsViewModel,
          initialCategory = requestedCategory,
        )
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleLaunchOrNewIntent(intent)
  }
}
