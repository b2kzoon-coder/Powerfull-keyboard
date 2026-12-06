package com.example.learning.validation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.PersonalKeyboardAppTheme
import kotlinx.coroutines.launch

/**
 * Debug-only standalone Activity for ComposeSwift Keyboard v2.0.5 Phase 2.1 on-device validation.
 * Compiled exclusively in `debug` builds and automatically excluded from `release` builds.
 */
class Phase21ValidationActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      PersonalKeyboardAppTheme {
        Phase21ValidationScreen()
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Phase21ValidationScreen() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  val deviceInfo = remember(context) { Phase21ValidationRunner.collectDeviceInfo(context) }
  var isRunning by remember { mutableStateOf(false) }
  var suiteResults by remember { mutableStateOf<List<ValidationCheckResult>>(emptyList()) }
  var persistenceResult by remember { mutableStateOf<PersistenceActionResult?>(null) }
  var cleanupResult by remember { mutableStateOf<PersistenceActionResult?>(null) }

  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = "Phase 2.1 Device Validator",
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              text = "Debug-Only Isolated Sandbox • Learning Disabled",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        },
        navigationIcon = {
          Icon(
            imageVector = Icons.Default.Security,
            contentDescription = "Phase 2.1 Security Validator",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
          )
        },
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
          ),
      )
    },
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        DeviceIdentityCard(device = deviceInfo)
      }

      item {
        ActionControlsCard(
          isRunning = isRunning,
          onRunAutomatedSuite = {
            if (!isRunning) {
              isRunning = true
              scope.launch {
                try {
                  suiteResults = Phase21ValidationRunner.runAutomatedSuite(context)
                  val passCount = suiteResults.count { it.status == ValidationStatus.PASS }
                  val failCount = suiteResults.count { it.status == ValidationStatus.FAIL }
                  snackbarHostState.showSnackbar("Suite finished: $passCount PASS, $failCount FAIL")
                } finally {
                  isRunning = false
                }
              }
            }
          },
          onSeedPersistence = {
            if (!isRunning) {
              isRunning = true
              scope.launch {
                try {
                  val res = Phase21ValidationRunner.seedPersistenceVault(context)
                  persistenceResult = res
                  snackbarHostState.showSnackbar(res.summary)
                } finally {
                  isRunning = false
                }
              }
            }
          },
          onVerifyPersistence = {
            if (!isRunning) {
              isRunning = true
              scope.launch {
                try {
                  val res = Phase21ValidationRunner.verifyPersistenceVault(context)
                  persistenceResult = res
                  snackbarHostState.showSnackbar(res.summary)
                } finally {
                  isRunning = false
                }
              }
            }
          },
          onCopyReport = {
            val report =
              Phase21ValidationRunner.formatSanitizedReport(
                device = deviceInfo,
                suiteResults = suiteResults,
                persistenceResult = persistenceResult,
                cleanupResult = cleanupResult,
              )
            copyTextToClipboard(context, report)
            scope.launch {
              snackbarHostState.showSnackbar("Sanitized report copied to clipboard (zero key material)")
            }
          },
          onCleanup = {
            if (!isRunning) {
              isRunning = true
              scope.launch {
                try {
                  val res = Phase21ValidationRunner.cleanupAllValidationArtifacts(context)
                  cleanupResult = res
                  persistenceResult = null
                  snackbarHostState.showSnackbar(res.summary)
                } finally {
                  isRunning = false
                }
              }
            }
          },
        )
      }

      if (persistenceResult != null) {
        item {
          StatusBannerCard(
            title = "Persistence Test: ${persistenceResult!!.summary}",
            status = persistenceResult!!.status,
            details = persistenceResult!!.details,
          )
        }
      }

      if (cleanupResult != null) {
        item {
          StatusBannerCard(
            title = "Cleanup: ${cleanupResult!!.summary}",
            status = cleanupResult!!.status,
            details = cleanupResult!!.details,
          )
        }
      }

      if (suiteResults.isNotEmpty()) {
        item {
          val passCount = suiteResults.count { it.status == ValidationStatus.PASS }
          val failCount = suiteResults.count { it.status == ValidationStatus.FAIL }
          val notTestedCount = suiteResults.count { it.status == ValidationStatus.NOT_TESTED }
          Text(
            text = "Automated Results ($passCount PASS • $failCount FAIL • $notTestedCount NOT TESTED)",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(top = 4.dp),
          )
        }

        items(suiteResults, key = { it.id }) { check ->
          StatusBannerCard(
            title = check.title,
            status = check.status,
            details = check.details,
          )
        }
      }

      item {
        ManualChecklistCard()
      }
    }
  }
}

@Composable
private fun DeviceIdentityCard(device: DeviceIdentityInfo) {
  Card(
    modifier = Modifier.fillMaxWidth().testTag("phase21_device_info_card"),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(
        text = "${device.manufacturer} ${device.model}",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = "Android ${device.androidRelease} (API ${device.apiLevel}) • ABIs: ${device.supportedAbis}",
        style = MaterialTheme.typography.bodySmall,
      )
      Text(
        text = "Free Storage: ${device.availableStorage} • Target: ${if (device.looksLikeEmulator) "Emulator" else "Physical Device"}",
        style = MaterialTheme.typography.bodySmall,
      )
      Text(
        text = "${device.appId} • v${device.versionName} (${device.versionCode}) • debug=${device.isDebugBuild}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun ActionControlsCard(
  isRunning: Boolean,
  onRunAutomatedSuite: () -> Unit,
  onSeedPersistence: () -> Unit,
  onVerifyPersistence: () -> Unit,
  onCopyReport: () -> Unit,
  onCleanup: () -> Unit,
) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Button(
        onClick = onRunAutomatedSuite,
        enabled = !isRunning,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("phase21_run_suite_button"),
      ) {
        if (isRunning) {
          CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text("Running On-Device Checks...")
        } else {
          Icon(Icons.Default.PlayArrow, contentDescription = "Run Automated Validation Suite")
          Spacer(modifier = Modifier.width(8.dp))
          Text("1. Run Automated Validation Suite")
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FilledTonalButton(
          onClick = onSeedPersistence,
          enabled = !isRunning,
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("phase21_seed_persistence_button"),
        ) {
          Icon(Icons.Default.Save, contentDescription = "Seed Persistence Token")
          Spacer(modifier = Modifier.width(6.dp))
          Text("2a. Seed")
        }
        FilledTonalButton(
          onClick = onVerifyPersistence,
          enabled = !isRunning,
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("phase21_verify_persistence_button"),
        ) {
          Icon(Icons.Default.VerifiedUser, contentDescription = "Verify Persistence After Restart or Reboot")
          Spacer(modifier = Modifier.width(6.dp))
          Text("2b. Verify")
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedButton(
          onClick = onCopyReport,
          enabled = !isRunning,
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("phase21_copy_report_button"),
        ) {
          Icon(Icons.Default.ContentCopy, contentDescription = "Copy Sanitized Report")
          Spacer(modifier = Modifier.width(6.dp))
          Text("Copy Report")
        }
        OutlinedButton(
          onClick = onCleanup,
          enabled = !isRunning,
          colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
          modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("phase21_cleanup_button"),
        ) {
          Icon(Icons.Default.DeleteSweep, contentDescription = "Clean Up Validation Sandboxes")
          Spacer(modifier = Modifier.width(6.dp))
          Text("Clean Up")
        }
      }
    }
  }
}

@Composable
private fun StatusBannerCard(
  title: String,
  status: ValidationStatus,
  details: String,
) {
  val containerColor =
    when (status) {
      ValidationStatus.PASS -> MaterialTheme.colorScheme.secondaryContainer
      ValidationStatus.FAIL -> MaterialTheme.colorScheme.errorContainer
      ValidationStatus.NOT_TESTED -> MaterialTheme.colorScheme.surfaceVariant
    }
  val contentColor =
    when (status) {
      ValidationStatus.PASS -> MaterialTheme.colorScheme.onSecondaryContainer
      ValidationStatus.FAIL -> MaterialTheme.colorScheme.onErrorContainer
      ValidationStatus.NOT_TESTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }
  val icon =
    when (status) {
      ValidationStatus.PASS -> Icons.Default.CheckCircle
      ValidationStatus.FAIL -> Icons.Default.Error
      ValidationStatus.NOT_TESTED -> Icons.Default.Info
    }

  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = containerColor),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
          imageVector = icon,
          contentDescription = status.name,
          tint = contentColor,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = contentColor,
          modifier = Modifier.weight(1f),
        )
        Surface(
          color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
          shape = MaterialTheme.shapes.small,
        ) {
          Text(
            text = status.name,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
      }
      Text(
        text = details,
        style = MaterialTheme.typography.bodySmall,
        color = contentColor,
      )
    }
  }
}

@Composable
private fun ManualChecklistCard() {
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        text = "Mobile-Only Validation Steps",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text =
          "1. Tap '1. Run Automated Validation Suite' and review PASS/FAIL.\n" +
            "2. Tap '2a. Seed', then Force Stop ComposeSwift Keyboard in Android Settings, reopen this Validator, and tap '2b. Verify'.\n" +
            "3. Reboot your phone, unlock it, reopen this Validator, and tap '2b. Verify' again.\n" +
            "4. Test typing in any app: English QWERTY, Bengali Probhāt, Banglish, Hindi Hinglish, Smart Suggestions, Voice Typing V3, Clipboard, Emoji, and Themes.\n" +
            "5. Tap 'Copy Report' to share your results, then tap 'Clean Up' to delete all validation sandboxes.",
        style = MaterialTheme.typography.bodySmall,
      )
      Spacer(modifier = Modifier.height(2.dp))
    }
  }
}

private fun copyTextToClipboard(context: Context, text: String) {
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
  clipboard.setPrimaryClip(ClipData.newPlainText("Phase 2.1 Validation Report", text))
}
