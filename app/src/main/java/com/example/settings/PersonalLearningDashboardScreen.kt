package com.example.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.language.LanguageManager
import com.example.learning.backup.AutoBackupStatus
import com.example.learning.backup.BackupImportMode
import com.example.learning.backup.BackupOperationStatus
import com.example.learning.backup.PersonalLearningBackupSummary
import com.example.learning.engine.LanguageLearningStats
import com.example.learning.engine.ManagedApprovedCorrectionItem
import com.example.learning.engine.ManagedLearnedPhraseItem
import com.example.learning.engine.ManagedLearnedWordItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

private val DashboardCardWhite = Color(0xFFFFFFFF)
private val DashboardCardBorder = Color(0xFFE1EBF9)
private val DashboardRoyalBlue = Color(0xFF1D63ED)
private val DashboardBlueSoftBg = Color(0xFFEAF2FF)
private val DashboardBlueSoftBorder = Color(0xFFC7DCFF)
private val DashboardNavy = Color(0xFF0F172A)
private val DashboardSlate = Color(0xFF52627A)
private val DashboardDangerRed = Color(0xFFDC2626)
private val DashboardDangerSoftBg = Color(0xFFFEF2F2)
private val DashboardDangerBorder = Color(0xFFFECACA)
private val DashboardGreen = Color(0xFF16A34A)
private val DashboardGreenSoftBg = Color(0xFFECFDF3)

enum class PersonalLearningDashboardTab {
  VOCABULARY,
  PHRASES,
  CORRECTIONS,
}

internal fun displayNameForLearningLanguage(languageId: String): String {
  return when (LanguageManager.normalizeLanguageId(languageId)) {
    LanguageManager.ID_ENGLISH -> "English"
    LanguageManager.ID_BANGLA_PROBHAT -> "বাংলা (Probhat)"
    LanguageManager.ID_BANGLISH -> "Banglish"
    LanguageManager.ID_HINDI_HINGLISH -> "हिन्दी (Hinglish)"
    else -> languageId
  }
}

internal fun shortBadgeForLearningLanguage(languageId: String): String {
  return when (LanguageManager.normalizeLanguageId(languageId)) {
    LanguageManager.ID_ENGLISH -> "EN"
    LanguageManager.ID_BANGLA_PROBHAT -> "বাং"
    LanguageManager.ID_BANGLISH -> "BNG"
    LanguageManager.ID_HINDI_HINGLISH -> "हिं"
    else -> languageId
  }
}

internal fun formatLearningTimestamp(timestampMs: Long): String {
  if (timestampMs <= 0L) return "Never"
  return runCatching {
    val sdf = SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.US)
    sdf.format(Date(timestampMs))
  }.getOrDefault("Recent")
}

@Composable
fun PersonalLearningDashboardScreen(
  viewModel: SettingsViewModel,
  modifier: Modifier = Modifier,
) {
  val consent by viewModel.personalLearningConsent.collectAsStateWithLifecycle()
  val dashboardState by viewModel.personalLearningDashboardState.collectAsStateWithLifecycle()
  val context = LocalContext.current

  var activeTab by remember { mutableIntStateOf(0) }
  var pendingClearLanguageId by remember { mutableStateOf<String?>(null) }
  var showClearAllConfirmDialog by remember { mutableStateOf(false) }

  // State for Backup & Restore (Phase 7 + Session-Key UX Fix)
  var showExportPasswordDialog by remember { mutableStateOf(false) }
  var exportPasswordInput by remember { mutableStateOf("") }
  var exportPasswordConfirmInput by remember { mutableStateOf("") }
  var exportPasswordError by remember { mutableStateOf<String?>(null) }
  var pendingExportPassword by remember { mutableStateOf("") }

  var selectedImportUri by remember { mutableStateOf<Uri?>(null) }
  var showImportPasswordDialog by remember { mutableStateOf(false) }
  var importPasswordInput by remember { mutableStateOf("") }
  var importPasswordError by remember { mutableStateOf<String?>(null) }
  var useSessionKeyForImport by remember { mutableStateOf(false) }

  var showImportModeDialog by remember { mutableStateOf(false) }
  var inspectedBackupSummary by remember { mutableStateOf<PersonalLearningBackupSummary?>(null) }
  var savedImportPassword by remember { mutableStateOf("") }
  var selectedImportMode by remember { mutableStateOf(BackupImportMode.MERGE) }

  // State for First-Time Restore on a New Device (single password prompt)
  var selectedFirstTimeRestoreUri by remember { mutableStateOf<Uri?>(null) }
  var showFirstTimeRestoreDialog by remember { mutableStateOf(false) }
  var firstTimeRestorePasswordInput by remember { mutableStateOf("") }
  var firstTimeRestoreMode by remember { mutableStateOf(BackupImportMode.MERGE) }
  var firstTimeRestoreError by remember { mutableStateOf<String?>(null) }

  var showBackupAlertDialog by remember { mutableStateOf(false) }
  var backupAlertTitle by remember { mutableStateOf("") }
  var backupAlertMessage by remember { mutableStateOf("") }
  var isBackupProcessing by remember { mutableStateOf(false) }

  // State for Privacy Lock & One-Time Automatic Encrypted Backup Setup
  var unlockPasswordInput by remember { mutableStateOf("") }
  var setupPasswordInput by remember { mutableStateOf("") }
  var setupConfirmPasswordInput by remember { mutableStateOf("") }
  var localAuthError by remember { mutableStateOf<String?>(null) }

  var showAutoBackupSetupDialog by remember { mutableStateOf(false) }
  var autoBackupPasswordInput by remember { mutableStateOf("") }
  var autoBackupConfirmPasswordInput by remember { mutableStateOf("") }
  var autoBackupPasswordError by remember { mutableStateOf<String?>(null) }
  var pendingAutoBackupPassword by remember { mutableStateOf("") }
  var pendingAutoBackupConfirmPassword by remember { mutableStateOf("") }

  val autoBackupFolderLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
      val pwdChars = pendingAutoBackupPassword.toCharArray()
      val confirmChars = pendingAutoBackupConfirmPassword.toCharArray()
      pendingAutoBackupPassword = ""
      pendingAutoBackupConfirmPassword = ""
      if (treeUri != null) {
        isBackupProcessing = true
        if (pwdChars.isNotEmpty()) {
          viewModel.setupOneTimeAutomaticBackup(
            folderUri = treeUri,
            password = pwdChars,
            confirmPassword = confirmChars,
          ) { result ->
            isBackupProcessing = false
            if (result.status == BackupOperationStatus.SUCCESS) {
              backupAlertTitle = "Automatic Encrypted Backup Enabled"
              backupAlertMessage =
                "One-time setup complete. Created encrypted backup file with " +
                  "${result.totalWords} words, ${result.totalPhrases} phrases, and " +
                  "${result.totalCorrections} corrections. Future qualified words, phrases, and " +
                  "corrections will automatically update this same file in the background."
            } else {
              backupAlertTitle = "Automatic Backup Setup Failed"
              backupAlertMessage = result.errorMessage ?: "Unable to configure automatic encrypted backup."
            }
            showBackupAlertDialog = true
          }
        } else {
          java.util.Arrays.fill(pwdChars, '\u0000')
          java.util.Arrays.fill(confirmChars, '\u0000')
          viewModel.setupOneTimeAutomaticBackupForUnlockedSession(
            folderUri = treeUri,
          ) { result ->
            isBackupProcessing = false
            if (result.status == BackupOperationStatus.SUCCESS) {
              backupAlertTitle = "Automatic Encrypted Backup Enabled"
              backupAlertMessage =
                "One-time setup complete. Created encrypted backup file with " +
                  "${result.totalWords} words, ${result.totalPhrases} phrases, and " +
                  "${result.totalCorrections} corrections. Future qualified words, phrases, and " +
                  "corrections will automatically update this same file in the background."
            } else {
              backupAlertTitle = "Automatic Backup Setup Failed"
              backupAlertMessage = result.errorMessage ?: "Unable to configure automatic encrypted backup."
            }
            showBackupAlertDialog = true
          }
        }
      } else {
        java.util.Arrays.fill(pwdChars, '\u0000')
        java.util.Arrays.fill(confirmChars, '\u0000')
      }
    }

  val exportLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
      val pwdChars = pendingExportPassword.toCharArray()
      pendingExportPassword = ""
      if (uri != null) {
        isBackupProcessing = true
        if (pwdChars.isNotEmpty()) {
          viewModel.exportPersonalLearningBackup(
            context = context,
            destinationUri = uri,
            password = pwdChars,
          ) { result ->
            isBackupProcessing = false
            if (result.status == BackupOperationStatus.SUCCESS) {
              backupAlertTitle = "Backup Exported Successfully"
              backupAlertMessage =
                "Successfully exported ${result.totalWords} words, " +
                  "${result.totalPhrases} phrases, and " +
                  "${result.totalCorrections} corrections to encrypted backup file."
            } else {
              backupAlertTitle = "Backup Export Failed"
              backupAlertMessage = result.errorMessage ?: "Failed to export learning data."
            }
            showBackupAlertDialog = true
          }
        } else {
          java.util.Arrays.fill(pwdChars, '\u0000')
          viewModel.exportPersonalLearningBackupWithSessionKey(
            context = context,
            destinationUri = uri,
          ) { result ->
            isBackupProcessing = false
            if (result.status == BackupOperationStatus.SUCCESS) {
              backupAlertTitle = "Backup Exported Successfully"
              backupAlertMessage =
                "Successfully exported ${result.totalWords} words, " +
                  "${result.totalPhrases} phrases, and " +
                  "${result.totalCorrections} corrections to encrypted backup file."
            } else {
              backupAlertTitle = "Backup Export Failed"
              backupAlertMessage = result.errorMessage ?: "Failed to export learning data."
            }
            showBackupAlertDialog = true
          }
        }
      } else {
        java.util.Arrays.fill(pwdChars, '\u0000')
      }
    }

  val importLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
      if (uri != null) {
        selectedImportUri = uri
        importPasswordInput = ""
        savedImportPassword = ""
        importPasswordError = null
        isBackupProcessing = true
        viewModel.inspectBackupFileWithSessionKey(context, uri) { summary, status, err ->
          isBackupProcessing = false
          if (status == BackupOperationStatus.SUCCESS && summary != null) {
            inspectedBackupSummary = summary
            useSessionKeyForImport = true
            selectedImportMode = BackupImportMode.MERGE
            showImportModeDialog = true
          } else if (status == BackupOperationStatus.INVALID_PASSWORD) {
            // Fallback only if the backup file was created with a different password/salt
            useSessionKeyForImport = false
            showImportPasswordDialog = true
          } else {
            selectedImportUri = null
            useSessionKeyForImport = false
            backupAlertTitle = "Restore Failed"
            backupAlertMessage = err ?: "Invalid or corrupted backup file."
            showBackupAlertDialog = true
          }
        }
      } else {
        selectedImportUri = null
        importPasswordInput = ""
        savedImportPassword = ""
        importPasswordError = null
        useSessionKeyForImport = false
      }
    }

  val firstTimeRestoreLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
      if (uri != null) {
        selectedFirstTimeRestoreUri = uri
        firstTimeRestorePasswordInput = ""
        firstTimeRestoreMode = BackupImportMode.MERGE
        firstTimeRestoreError = null
        showFirstTimeRestoreDialog = true
      } else {
        selectedFirstTimeRestoreUri = null
        firstTimeRestorePasswordInput = ""
        firstTimeRestoreError = null
      }
    }

  LaunchedEffect(Unit) {
    viewModel.refreshPersonalLearningDashboard()
  }

  // Real-time 1-second countdown ticker while the 30-second password cooldown is active
  LaunchedEffect(dashboardState.isUnlocked, dashboardState.remainingLockoutMs > 0L) {
    if (!dashboardState.isUnlocked && dashboardState.remainingLockoutMs > 0L) {
      while (!dashboardState.isUnlocked) {
        val remaining = viewModel.refreshDashboardLockoutStatus()
        if (remaining <= 0L) {
          localAuthError = null
          break
        }
        val nextTickDelayMs = (remaining % 1_000L).let { rem -> if (rem in 1L..250L) rem else 250L }
        delay(nextTickDelayMs)
      }
    }
  }

  // Automatically lock the Personal Learning Dashboard whenever the user leaves this screen
  DisposableEffect(Unit) {
    onDispose {
      unlockPasswordInput = ""
      setupPasswordInput = ""
      setupConfirmPasswordInput = ""
      firstTimeRestorePasswordInput = ""
      viewModel.lockPersonalLearningDashboard()
    }
  }

  // Periodically check inactivity timeout while unlocked
  LaunchedEffect(dashboardState.isUnlocked) {
    if (dashboardState.isUnlocked) {
      while (dashboardState.isUnlocked) {
        delay(5_000L)
        if (!viewModel.checkAndEnforceDashboardInactivityTimeout()) {
          break
        }
      }
    }
  }

  // Dialog: First-Time Restore from Encrypted Backup on a New Device (Single Password Prompt)
  if (showFirstTimeRestoreDialog) {
    AlertDialog(
      onDismissRequest = {
        showFirstTimeRestoreDialog = false
        selectedFirstTimeRestoreUri = null
        firstTimeRestorePasswordInput = ""
        firstTimeRestoreError = null
      },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_first_time_restore_btn),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(
            text =
              "Enter the password for your encrypted backup file. Your Personal Learning data will be restored and this password will become your unified Personal Learning & Backup password.",
            color = DashboardSlate,
            style = MaterialTheme.typography.bodySmall,
          )
          OutlinedTextField(
            value = firstTimeRestorePasswordInput,
            onValueChange = {
              firstTimeRestorePasswordInput = it
              firstTimeRestoreError = null
            },
            label = { Text("Backup Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_import_pwd_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_first_time_restore_password"),
          )

          // Merge vs Replace option
          Row(
            modifier =
              Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(
                  if (firstTimeRestoreMode == BackupImportMode.MERGE) DashboardBlueSoftBg else Color(0xFFF8FAFE),
                )
                .border(
                  1.dp,
                  if (firstTimeRestoreMode == BackupImportMode.MERGE) DashboardRoyalBlue else DashboardCardBorder,
                  RoundedCornerShape(10.dp),
                )
                .clickable { firstTimeRestoreMode = BackupImportMode.MERGE }
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(
              selected = firstTimeRestoreMode == BackupImportMode.MERGE,
              onClick = { firstTimeRestoreMode = BackupImportMode.MERGE },
              colors = RadioButtonDefaults.colors(selectedColor = DashboardRoyalBlue),
              modifier = Modifier.testTag("radio_first_time_restore_merge"),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Column {
              Text(
                text = stringResource(R.string.personal_learning_import_mode_merge_title),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = DashboardNavy,
              )
              Text(
                text = stringResource(R.string.personal_learning_import_mode_merge_desc),
                fontSize = 11.sp,
                color = DashboardSlate,
              )
            }
          }

          Row(
            modifier =
              Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(
                  if (firstTimeRestoreMode == BackupImportMode.REPLACE) DashboardDangerSoftBg else Color(0xFFF8FAFE),
                )
                .border(
                  1.dp,
                  if (firstTimeRestoreMode == BackupImportMode.REPLACE) DashboardDangerRed else DashboardCardBorder,
                  RoundedCornerShape(10.dp),
                )
                .clickable { firstTimeRestoreMode = BackupImportMode.REPLACE }
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(
              selected = firstTimeRestoreMode == BackupImportMode.REPLACE,
              onClick = { firstTimeRestoreMode = BackupImportMode.REPLACE },
              colors = RadioButtonDefaults.colors(selectedColor = DashboardDangerRed),
              modifier = Modifier.testTag("radio_first_time_restore_replace"),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Column {
              Text(
                text = stringResource(R.string.personal_learning_import_mode_replace_title),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = DashboardNavy,
              )
              Text(
                text = stringResource(R.string.personal_learning_import_mode_replace_desc),
                fontSize = 11.sp,
                color = DashboardSlate,
              )
            }
          }

          firstTimeRestoreError?.let { err ->
            Text(
              text = err,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_first_time_restore_error"),
            )
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val uri = selectedFirstTimeRestoreUri
            if (uri == null) {
              firstTimeRestoreError = "No backup file selected."
              return@Button
            }
            if (firstTimeRestorePasswordInput.length < 6) {
              firstTimeRestoreError = "Password must be at least 6 characters."
              return@Button
            }
            val pwdChars = firstTimeRestorePasswordInput.toCharArray()
            val mode = firstTimeRestoreMode
            firstTimeRestorePasswordInput = ""
            isBackupProcessing = true
            viewModel.firstTimeRestoreAndSetupUnifiedPassword(
              context = context,
              sourceUri = uri,
              backupPassword = pwdChars,
              mode = mode,
            ) { result ->
              isBackupProcessing = false
              if (result.status == BackupOperationStatus.SUCCESS) {
                showFirstTimeRestoreDialog = false
                selectedFirstTimeRestoreUri = null
                firstTimeRestoreError = null
                backupAlertTitle = "Backup Restored & Password Configured"
                val modeStr = if (result.mode == BackupImportMode.MERGE) "Merged" else "Replaced"
                backupAlertMessage =
                  "Successfully restored ($modeStr):\n" +
                    "• ${result.importedWords} words\n" +
                    "• ${result.importedPhrases} phrases\n" +
                    "• ${result.importedCorrections} approved corrections.\n" +
                    "Your backup password is now configured as your unified Personal Learning & Backup password."
                showBackupAlertDialog = true
              } else {
                firstTimeRestoreError =
                  result.errorMessage ?: "Incorrect password or corrupted backup file."
              }
            }
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
          modifier = Modifier.testTag("btn_confirm_first_time_restore"),
        ) {
          Text(
            text = stringResource(R.string.personal_learning_import_btn_confirm),
            color = Color.White,
            fontWeight = FontWeight.Bold,
          )
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            showFirstTimeRestoreDialog = false
            selectedFirstTimeRestoreUri = null
            firstTimeRestorePasswordInput = ""
            firstTimeRestoreError = null
          },
          modifier = Modifier.testTag("btn_cancel_first_time_restore"),
        ) {
          Text(stringResource(R.string.personal_learning_cancel_btn), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_first_time_restore_backup"),
    )
  }

  // Dialog: One-Time Automatic Encrypted Backup Setup (fallback when password not yet configured)
  if (showAutoBackupSetupDialog) {
    val isPasswordAlreadySet = dashboardState.isPasswordConfigured
    AlertDialog(
      onDismissRequest = {
        showAutoBackupSetupDialog = false
        autoBackupPasswordInput = ""
        autoBackupConfirmPasswordInput = ""
        autoBackupPasswordError = null
      },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_auto_backup_title),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(
            text =
              if (isPasswordAlreadySet) {
                "Enter your Personal Learning & Backup password, then choose an Internal Storage folder. A single encrypted backup file (ComposeSwift_Learning_Backup.cskbackup) will be created and automatically updated in the background."
              } else {
                "Create your unified Personal Learning & Backup password, then choose an Internal Storage folder. This same password unlocks your Personal Learning Dashboard and decrypts your backup on any device."
              },
            color = DashboardSlate,
            style = MaterialTheme.typography.bodySmall,
          )
          OutlinedTextField(
            value = autoBackupPasswordInput,
            onValueChange = {
              autoBackupPasswordInput = it
              autoBackupPasswordError = null
            },
            label = { Text("Personal Learning & Backup Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_auto_backup_password"),
          )
          if (!isPasswordAlreadySet) {
            OutlinedTextField(
              value = autoBackupConfirmPasswordInput,
              onValueChange = {
                autoBackupConfirmPasswordInput = it
                autoBackupPasswordError = null
              },
              label = { Text("Confirm Password") },
              placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_confirm_hint)) },
              visualTransformation = PasswordVisualTransformation(),
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("input_auto_backup_confirm_password"),
            )
          }
          autoBackupPasswordError?.let { err ->
            Text(
              text = err,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_auto_backup_password_error"),
            )
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            if (autoBackupPasswordInput.length < 6) {
              autoBackupPasswordError = "Password must be at least 6 characters."
              return@Button
            }
            if (!isPasswordAlreadySet && autoBackupPasswordInput != autoBackupConfirmPasswordInput) {
              autoBackupPasswordError = "Passwords do not match."
              return@Button
            }
            pendingAutoBackupPassword = autoBackupPasswordInput
            pendingAutoBackupConfirmPassword =
              if (isPasswordAlreadySet) autoBackupPasswordInput else autoBackupConfirmPasswordInput
            showAutoBackupSetupDialog = false
            autoBackupPasswordInput = ""
            autoBackupConfirmPasswordInput = ""
            autoBackupPasswordError = null
            autoBackupFolderLauncher.launch(null)
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
          modifier = Modifier.testTag("btn_submit_auto_backup_setup"),
        ) {
          Text("Choose Folder & Enable", color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            showAutoBackupSetupDialog = false
            autoBackupPasswordInput = ""
            autoBackupConfirmPasswordInput = ""
            autoBackupPasswordError = null
          },
          modifier = Modifier.testTag("btn_cancel_auto_backup_setup"),
        ) {
          Text(stringResource(R.string.personal_learning_cancel_btn), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_setup_auto_backup"),
    )
  }

  // Confirmation dialog: Clear selected language data
  pendingClearLanguageId?.let { langId ->
    val langName = displayNameForLearningLanguage(langId)
    AlertDialog(
      onDismissRequest = { pendingClearLanguageId = null },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_confirm_clear_language_title, langName),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Text(
          text = stringResource(R.string.personal_learning_confirm_clear_language_msg, langName),
          color = DashboardSlate,
        )
      },
      confirmButton = {
        Button(
          onClick = {
            viewModel.clearLanguagePersonalLearningData(langId)
            pendingClearLanguageId = null
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardDangerRed),
          modifier = Modifier.testTag("btn_confirm_clear_language_data"),
        ) {
          Text("Clear $langName", color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingClearLanguageId = null },
          modifier = Modifier.testTag("btn_cancel_clear_language_data"),
        ) {
          Text(stringResource(R.string.dialog_cancel), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_confirm_clear_language"),
    )
  }

  // Confirmation dialog: Clear all Personal Learning data
  if (showClearAllConfirmDialog) {
    AlertDialog(
      onDismissRequest = { showClearAllConfirmDialog = false },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_confirm_clear_all_title),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Text(
          text = stringResource(R.string.personal_learning_confirm_clear_all_msg),
          color = DashboardSlate,
        )
      },
      confirmButton = {
        Button(
          onClick = {
            viewModel.clearAllPersonalLearningData()
            showClearAllConfirmDialog = false
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardDangerRed),
          modifier = Modifier.testTag("btn_confirm_clear_all_personal_learning"),
        ) {
          Text("Clear All Data", color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = { showClearAllConfirmDialog = false },
          modifier = Modifier.testTag("btn_cancel_clear_all_personal_learning"),
        ) {
          Text(stringResource(R.string.dialog_cancel), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_confirm_clear_all_personal_learning"),
    )
  }

  // Dialog: Export Password (fallback only when session key is not present)
  if (showExportPasswordDialog) {
    AlertDialog(
      onDismissRequest = {
        showExportPasswordDialog = false
        exportPasswordInput = ""
        exportPasswordConfirmInput = ""
        pendingExportPassword = ""
        exportPasswordError = null
      },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_export_dialog_title),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(
            text = stringResource(R.string.personal_learning_export_dialog_msg),
            color = DashboardSlate,
            style = MaterialTheme.typography.bodySmall,
          )
          OutlinedTextField(
            value = exportPasswordInput,
            onValueChange = {
              exportPasswordInput = it
              exportPasswordError = null
            },
            label = { Text("Encryption Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_export_backup_password"),
          )
          OutlinedTextField(
            value = exportPasswordConfirmInput,
            onValueChange = {
              exportPasswordConfirmInput = it
              exportPasswordError = null
            },
            label = { Text("Confirm Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_confirm_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_export_backup_confirm_password"),
          )
          exportPasswordError?.let { err ->
            Text(
              text = err,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
            )
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            if (exportPasswordInput.length < 6) {
              exportPasswordError = "Password must be at least 6 characters."
              return@Button
            }
            if (exportPasswordInput != exportPasswordConfirmInput) {
              exportPasswordError = "Passwords do not match."
              return@Button
            }
            pendingExportPassword = exportPasswordInput
            showExportPasswordDialog = false
            exportPasswordInput = ""
            exportPasswordConfirmInput = ""
            exportPasswordError = null
            exportLauncher.launch("ComposeSwift_Learning_Backup.cskbackup")
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
          modifier = Modifier.testTag("btn_submit_export_backup"),
        ) {
          Text(stringResource(R.string.personal_learning_export_btn_confirm), color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            showExportPasswordDialog = false
            exportPasswordInput = ""
            exportPasswordConfirmInput = ""
            pendingExportPassword = ""
            exportPasswordError = null
          },
          modifier = Modifier.testTag("btn_cancel_export_backup"),
        ) {
          Text(stringResource(R.string.personal_learning_cancel_btn), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_export_backup_password"),
    )
  }

  // Dialog: Import Password (fallback only when importing a backup created with a different password)
  if (showImportPasswordDialog) {
    AlertDialog(
      onDismissRequest = {
        showImportPasswordDialog = false
        importPasswordInput = ""
        savedImportPassword = ""
        importPasswordError = null
        selectedImportUri = null
        useSessionKeyForImport = false
      },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_import_dialog_title),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(
            text = stringResource(R.string.personal_learning_import_dialog_msg),
            color = DashboardSlate,
            style = MaterialTheme.typography.bodySmall,
          )
          OutlinedTextField(
            value = importPasswordInput,
            onValueChange = {
              importPasswordInput = it
              importPasswordError = null
            },
            label = { Text("Backup Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_import_pwd_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_import_backup_password"),
          )
          importPasswordError?.let { err ->
            Text(
              text = err,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_import_password_error"),
            )
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val uri = selectedImportUri
            if (uri == null) {
              importPasswordError = "No file selected."
              return@Button
            }
            if (importPasswordInput.isEmpty()) {
              importPasswordError = "Please enter the backup password."
              return@Button
            }
            val enteredPassword = importPasswordInput
            val pwdChars = enteredPassword.toCharArray()
            importPasswordInput = ""
            isBackupProcessing = true
            viewModel.inspectBackupFile(context, uri, pwdChars) { summary, status, err ->
              isBackupProcessing = false
              if (status == BackupOperationStatus.SUCCESS && summary != null) {
                inspectedBackupSummary = summary
                savedImportPassword = enteredPassword
                useSessionKeyForImport = false
                showImportPasswordDialog = false
                importPasswordError = null
                selectedImportMode = BackupImportMode.MERGE
                showImportModeDialog = true
              } else {
                savedImportPassword = ""
                useSessionKeyForImport = false
                importPasswordError = err ?: "Incorrect password or corrupted backup file."
              }
            }
          },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
          modifier = Modifier.testTag("btn_submit_import_password"),
        ) {
          Text(stringResource(R.string.personal_learning_import_btn_verify), color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            showImportPasswordDialog = false
            importPasswordInput = ""
            savedImportPassword = ""
            importPasswordError = null
            selectedImportUri = null
            useSessionKeyForImport = false
          },
          modifier = Modifier.testTag("btn_cancel_import_password"),
        ) {
          Text(stringResource(R.string.personal_learning_cancel_btn), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_import_backup_password"),
    )
  }

  // Dialog: Import Mode Selection
  if (showImportModeDialog) {
    val summary = inspectedBackupSummary
    AlertDialog(
      onDismissRequest = {
        showImportModeDialog = false
        inspectedBackupSummary = null
        selectedImportUri = null
        savedImportPassword = ""
        importPasswordInput = ""
        useSessionKeyForImport = false
      },
      title = {
        Text(
          text = stringResource(R.string.personal_learning_import_mode_title),
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text(
            text = stringResource(
              R.string.personal_learning_import_mode_msg,
              summary?.wordCount ?: 0,
              summary?.phraseCount ?: 0,
              summary?.correctionCount ?: 0,
            ),
            color = DashboardRoyalBlue,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            text = "Select how you would like to restore this backup:",
            color = DashboardSlate,
            style = MaterialTheme.typography.bodySmall,
          )

          // Option 1: Merge
          Row(
            modifier = Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(10.dp))
              .background(if (selectedImportMode == BackupImportMode.MERGE) DashboardBlueSoftBg else Color(0xFFF8FAFE))
              .border(1.dp, if (selectedImportMode == BackupImportMode.MERGE) DashboardRoyalBlue else DashboardCardBorder, RoundedCornerShape(10.dp))
              .clickable { selectedImportMode = BackupImportMode.MERGE }
              .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(
              selected = selectedImportMode == BackupImportMode.MERGE,
              onClick = { selectedImportMode = BackupImportMode.MERGE },
              colors = RadioButtonDefaults.colors(selectedColor = DashboardRoyalBlue),
              modifier = Modifier.testTag("radio_import_mode_merge"),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Column {
              Text(
                text = stringResource(R.string.personal_learning_import_mode_merge_title),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = DashboardNavy,
              )
              Text(
                text = stringResource(R.string.personal_learning_import_mode_merge_desc),
                fontSize = 11.sp,
                color = DashboardSlate,
              )
            }
          }

          // Option 2: Replace
          Row(
            modifier = Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(10.dp))
              .background(if (selectedImportMode == BackupImportMode.REPLACE) DashboardDangerSoftBg else Color(0xFFF8FAFE))
              .border(1.dp, if (selectedImportMode == BackupImportMode.REPLACE) DashboardDangerRed else DashboardCardBorder, RoundedCornerShape(10.dp))
              .clickable { selectedImportMode = BackupImportMode.REPLACE }
              .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(
              selected = selectedImportMode == BackupImportMode.REPLACE,
              onClick = { selectedImportMode = BackupImportMode.REPLACE },
              colors = RadioButtonDefaults.colors(selectedColor = DashboardDangerRed),
              modifier = Modifier.testTag("radio_import_mode_replace"),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Column {
              Text(
                text = stringResource(R.string.personal_learning_import_mode_replace_title),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = DashboardNavy,
              )
              Text(
                text = stringResource(R.string.personal_learning_import_mode_replace_desc),
                fontSize = 11.sp,
                color = DashboardSlate,
              )
            }
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val uri = selectedImportUri
            val pwdChars = savedImportPassword.toCharArray()
            val mode = selectedImportMode
            val useSessionKey = useSessionKeyForImport
            showImportModeDialog = false
            inspectedBackupSummary = null
            selectedImportUri = null
            savedImportPassword = ""
            importPasswordInput = ""
            useSessionKeyForImport = false

            if (uri != null) {
              isBackupProcessing = true
              if (useSessionKey) {
                java.util.Arrays.fill(pwdChars, '\u0000')
                viewModel.importPersonalLearningBackupWithSessionKey(context, uri, mode) { result ->
                  isBackupProcessing = false
                  if (result.status == BackupOperationStatus.SUCCESS) {
                    backupAlertTitle = "Data Restored Successfully"
                    val modeStr = if (result.mode == BackupImportMode.MERGE) "Merged" else "Replaced"
                    backupAlertMessage =
                      "Successfully restored ($modeStr):\n• ${result.importedWords} words\n• ${result.importedPhrases} phrases\n• ${result.importedCorrections} approved corrections."
                  } else {
                    backupAlertTitle = "Restore Failed"
                    backupAlertMessage = result.errorMessage ?: "Failed to restore backup data."
                  }
                  showBackupAlertDialog = true
                }
              } else {
                viewModel.importPersonalLearningBackup(context, uri, pwdChars, mode) { result ->
                  isBackupProcessing = false
                  if (result.status == BackupOperationStatus.SUCCESS) {
                    backupAlertTitle = "Data Restored Successfully"
                    val modeStr = if (result.mode == BackupImportMode.MERGE) "Merged" else "Replaced"
                    backupAlertMessage =
                      "Successfully restored ($modeStr):\n• ${result.importedWords} words\n• ${result.importedPhrases} phrases\n• ${result.importedCorrections} approved corrections."
                  } else {
                    backupAlertTitle = "Restore Failed"
                    backupAlertMessage = result.errorMessage ?: "Failed to restore backup data."
                  }
                  showBackupAlertDialog = true
                }
              }
            } else {
              java.util.Arrays.fill(pwdChars, '\u0000')
            }
          },
          colors = ButtonDefaults.buttonColors(
            containerColor = if (selectedImportMode == BackupImportMode.REPLACE) DashboardDangerRed else DashboardRoyalBlue,
          ),
          modifier = Modifier.testTag("btn_confirm_restore_backup"),
        ) {
          Text(stringResource(R.string.personal_learning_import_btn_confirm), color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      dismissButton = {
        TextButton(
          onClick = {
            showImportModeDialog = false
            inspectedBackupSummary = null
            selectedImportUri = null
            savedImportPassword = ""
            importPasswordInput = ""
            useSessionKeyForImport = false
          },
          modifier = Modifier.testTag("btn_cancel_restore_backup"),
        ) {
          Text(stringResource(R.string.personal_learning_cancel_btn), color = DashboardSlate)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_import_mode_selection"),
    )
  }

  // Dialog: Operation Result / Error Alert
  if (showBackupAlertDialog) {
    AlertDialog(
      onDismissRequest = { showBackupAlertDialog = false },
      title = {
        Text(
          text = backupAlertTitle,
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
      },
      text = {
        Text(
          text = backupAlertMessage,
          color = DashboardSlate,
          style = MaterialTheme.typography.bodyMedium,
        )
      },
      confirmButton = {
        Button(
          onClick = { showBackupAlertDialog = false },
          colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
          modifier = Modifier.testTag("btn_dismiss_backup_alert"),
        ) {
          Text("OK", color = Color.White, fontWeight = FontWeight.Bold)
        }
      },
      containerColor = DashboardCardWhite,
      modifier = Modifier.testTag("dialog_backup_alert"),
    )
  }

  Column(
    modifier = modifier.fillMaxWidth().testTag("personal_learning_dashboard_root"),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    // =========================================================================
    // 1. Master Consent & Encryption Privacy Status Card
    // =========================================================================
    DashboardSectionCard(tag = "card_personal_learning_status") {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
              tint = DashboardRoyalBlue,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = stringResource(R.string.label_personal_learning),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.Bold,
              color = DashboardNavy,
            )
          }
          Spacer(modifier = Modifier.height(3.dp))
          Text(
            text = stringResource(R.string.subtitle_personal_learning),
            style = MaterialTheme.typography.bodySmall,
            color = DashboardSlate,
          )
        }
        Switch(
          checked = consent.isLearningEnabled,
          onCheckedChange = viewModel::setPersonalLearningEnabled,
          colors =
            SwitchDefaults.colors(
              checkedThumbColor = Color.White,
              checkedTrackColor = DashboardRoyalBlue,
              uncheckedThumbColor = Color.White,
              uncheckedTrackColor = Color(0xFFCBD5E1),
            ),
          modifier = Modifier.testTag("dashboard_switch_personal_learning"),
        )
      }
      if (dashboardState.isUnlocked) {
        Spacer(modifier = Modifier.height(8.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
        ) {
          OutlinedButton(
            onClick = {
              unlockPasswordInput = ""
              viewModel.lockPersonalLearningDashboard()
            },
            modifier = Modifier.testTag("btn_lock_personal_learning_dashboard"),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, DashboardBlueSoftBorder),
            colors =
              ButtonDefaults.outlinedButtonColors(
                containerColor = DashboardBlueSoftBg,
                contentColor = DashboardRoyalBlue,
              ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
              modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.personal_learning_lock_now_btn),
              fontSize = 12.sp,
              fontWeight = FontWeight.Bold,
            )
          }
        }
      }
    }

    if (!dashboardState.isUnlocked) {
      // =========================================================================
      // Privacy Lock Screen: Password Authentication / First-Time Password Setup
      // While locked, ZERO learned words, phrases, corrections, frequencies,
      // timestamps, language stats, delete/clear controls, or export/import
      // controls are rendered in the UI.
      // =========================================================================
      val isCooldownActive = dashboardState.remainingLockoutMs > 0L
      val cooldownRemainingSeconds =
        if (isCooldownActive) {
          ((dashboardState.remainingLockoutMs + 999L) / 1000L).toInt().coerceIn(1, 30)
        } else {
          0
        }

      DashboardSectionCard(tag = "card_personal_learning_privacy_lock") {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Box(
            modifier =
              Modifier.size(34.dp)
                .clip(CircleShape)
                .background(DashboardBlueSoftBg),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
              tint = DashboardRoyalBlue,
              modifier = Modifier.size(18.dp),
            )
          }
          Column {
            Text(
              text =
                if (dashboardState.isPasswordConfigured) {
                  stringResource(R.string.personal_learning_lock_title)
                } else {
                  stringResource(R.string.personal_learning_setup_title)
                },
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.Bold,
              color = DashboardNavy,
            )
            Text(
              text = "Shared Password for Dashboard Privacy & Encrypted Backups",
              style = MaterialTheme.typography.labelSmall,
              color = DashboardRoyalBlue,
              fontWeight = FontWeight.SemiBold,
            )
          }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
          text =
            if (dashboardState.isPasswordConfigured) {
              stringResource(R.string.personal_learning_lock_subtitle)
            } else {
              stringResource(R.string.personal_learning_setup_subtitle)
            },
          style = MaterialTheme.typography.bodySmall,
          color = DashboardSlate,
        )

        Spacer(modifier = Modifier.height(12.dp))

        if (dashboardState.isPasswordConfigured) {
          OutlinedTextField(
            value = unlockPasswordInput,
            onValueChange = {
              unlockPasswordInput = it
              localAuthError = null
            },
            enabled = !isCooldownActive,
            label = { Text("Personal Learning Password") },
            placeholder = { Text("Enter your password to unlock") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_dashboard_unlock_password"),
          )

          val activeErr =
            if (isCooldownActive) {
              stringResource(R.string.personal_learning_cooldown_message, cooldownRemainingSeconds)
            } else {
              localAuthError ?: dashboardState.authErrorMessage
            }

          if (!activeErr.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
              text = activeErr,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_dashboard_auth_error"),
            )
          }

          Spacer(modifier = Modifier.height(12.dp))

          Button(
            onClick = {
              val pwdChars = unlockPasswordInput.toCharArray()
              unlockPasswordInput = ""
              localAuthError = null
              viewModel.unlockPersonalLearningDashboard(pwdChars) { outcome ->
                if (!outcome.isSuccess) {
                  localAuthError = outcome.errorMessage
                }
              }
            },
            enabled = !isCooldownActive,
            colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("btn_unlock_personal_learning_dashboard"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text =
                if (isCooldownActive) {
                  stringResource(R.string.personal_learning_cooldown_btn, cooldownRemainingSeconds)
                } else {
                  stringResource(R.string.personal_learning_unlock_btn)
                },
              color = Color.White,
              fontWeight = FontWeight.Bold,
            )
          }
        } else {
          OutlinedTextField(
            value = setupPasswordInput,
            onValueChange = {
              setupPasswordInput = it
              localAuthError = null
            },
            label = { Text("Create Password (min 6 characters)") },
            placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_dashboard_setup_password"),
          )

          Spacer(modifier = Modifier.height(8.dp))

          OutlinedTextField(
            value = setupConfirmPasswordInput,
            onValueChange = {
              setupConfirmPasswordInput = it
              localAuthError = null
            },
            label = { Text("Confirm Password") },
            placeholder = { Text(stringResource(R.string.personal_learning_export_pwd_confirm_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("input_dashboard_setup_confirm_password"),
          )

          val activeErr = localAuthError ?: dashboardState.authErrorMessage
          if (!activeErr.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
              text = activeErr,
              color = DashboardDangerRed,
              style = MaterialTheme.typography.bodySmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_dashboard_auth_error"),
            )
          }

          Spacer(modifier = Modifier.height(12.dp))

          Button(
            onClick = {
              val pwdChars = setupPasswordInput.toCharArray()
              val confirmChars = setupConfirmPasswordInput.toCharArray()
              setupPasswordInput = ""
              setupConfirmPasswordInput = ""
              localAuthError = null
              viewModel.setupPersonalLearningPassword(
                newPassword = pwdChars,
                confirmPassword = confirmChars,
              ) { outcome ->
                if (!outcome.isSuccess) {
                  localAuthError = outcome.errorMessage
                }
              }
            },
            colors = ButtonDefaults.buttonColors(containerColor = DashboardRoyalBlue),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("btn_setup_personal_learning_password"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Lock,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.personal_learning_setup_btn),
              color = Color.White,
              fontWeight = FontWeight.Bold,
            )
          }

          HorizontalDivider(
            modifier = Modifier.padding(vertical = 14.dp),
            color = DashboardCardBorder,
          )

          Text(
            text = stringResource(R.string.personal_learning_first_time_restore_title),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = DashboardNavy,
          )
          Spacer(modifier = Modifier.height(4.dp))
          Text(
            text = stringResource(R.string.personal_learning_first_time_restore_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = DashboardSlate,
          )
          Spacer(modifier = Modifier.height(10.dp))

          OutlinedButton(
            onClick = {
              firstTimeRestoreLauncher.launch(arrayOf("*/*"))
            },
            modifier = Modifier.fillMaxWidth().testTag("btn_first_time_restore_backup"),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.2.dp, DashboardBlueSoftBorder),
            colors =
              ButtonDefaults.outlinedButtonColors(
                containerColor = DashboardBlueSoftBg,
                contentColor = DashboardRoyalBlue,
              ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Download,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.personal_learning_first_time_restore_btn),
              fontWeight = FontWeight.Bold,
              fontSize = 12.sp,
            )
          }
        }
      }
    } else {
      // =========================================================================
      // 2. Section A: Learning Overview (Totals + Per-Language Stats)
      // =========================================================================
      DashboardSectionCard(tag = "card_personal_learning_overview") {
      Text(
        text = "Learning Overview",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = DashboardRoyalBlue,
      )
      Text(
        text = "100% offline SQLCipher-encrypted statistics across all languages",
        style = MaterialTheme.typography.bodySmall,
        color = DashboardSlate,
        modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
      )

      // 3 Summary Metric Pills
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OverviewMetricTile(
          label = "Learned Words",
          count = dashboardState.overview.totalWords,
          tag = "metric_total_learned_words",
          modifier = Modifier.weight(1f),
        )
        OverviewMetricTile(
          label = "Learned Phrases",
          count = dashboardState.overview.totalPhrases,
          tag = "metric_total_learned_phrases",
          modifier = Modifier.weight(1f),
        )
        OverviewMetricTile(
          label = "Corrections",
          count = dashboardState.overview.totalApprovedCorrections,
          tag = "metric_total_approved_corrections",
          modifier = Modifier.weight(1f),
        )
      }

      if (dashboardState.overview.statsByLanguage.isNotEmpty()) {
        HorizontalDivider(
          modifier = Modifier.padding(vertical = 10.dp),
          color = DashboardCardBorder,
        )
        Text(
          text = "Language-wise Statistics",
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.SemiBold,
          color = DashboardNavy,
          modifier = Modifier.padding(bottom = 6.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          dashboardState.overview.statsByLanguage.forEach { stat ->
            LanguageStatRow(
              stat = stat,
              onClearLanguageClick = { pendingClearLanguageId = stat.languageId },
            )
          }
        }
      }
    }

    // =========================================================================
    // 3. Search, Language Filter & Section Tabs (B. Vocabulary, C. Phrases, D. Corrections)
    // =========================================================================
    DashboardSectionCard(tag = "card_personal_learning_explorer") {
      // Search bar
      OutlinedTextField(
        value = dashboardState.searchQuery,
        onValueChange = viewModel::setPersonalLearningSearchQuery,
        modifier =
          Modifier.fillMaxWidth()
            .testTag("input_personal_learning_search"),
        placeholder = {
          Text(
            text = stringResource(R.string.personal_learning_search_hint),
            fontSize = 13.sp,
            color = DashboardSlate,
          )
        },
        leadingIcon = {
          Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = "Search",
            tint = DashboardRoyalBlue,
          )
        },
        trailingIcon = {
          if (dashboardState.searchQuery.isNotEmpty()) {
            IconButton(
              onClick = { viewModel.setPersonalLearningSearchQuery("") },
              modifier = Modifier.testTag("btn_clear_personal_learning_search"),
            ) {
              Icon(
                imageVector = Icons.Outlined.Clear,
                contentDescription = "Clear search",
                tint = DashboardSlate,
              )
            }
          }
        },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
      )

      Spacer(modifier = Modifier.height(10.dp))

      // Language filter chips: All, English, বাংলা (Probhat), Banglish, हिन्दी (Hinglish)
      val languageFilters =
        remember {
          listOf<String?>(
            null,
            LanguageManager.ID_ENGLISH,
            LanguageManager.ID_BANGLA_PROBHAT,
            LanguageManager.ID_BANGLISH,
            LanguageManager.ID_HINDI_HINGLISH,
          )
        }

      Row(
        modifier = Modifier.fillMaxWidth().testTag("row_personal_learning_language_filters"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        languageFilters.forEach { filterLangId ->
          val isSelected = dashboardState.selectedLanguageFilter == filterLangId
          val chipLabel =
            if (filterLangId == null) "All" else shortBadgeForLearningLanguage(filterLangId)
          val tagSuffix = filterLangId ?: "all"
          Box(
            modifier =
              Modifier.weight(1f)
                .clip(RoundedCornerShape(9.dp))
                .background(if (isSelected) DashboardRoyalBlue else Color(0xFFF1F5FB))
                .border(
                  width = 1.dp,
                  color = if (isSelected) DashboardRoyalBlue else DashboardCardBorder,
                  shape = RoundedCornerShape(9.dp),
                )
                .clickable { viewModel.setPersonalLearningLanguageFilter(filterLangId) }
                .padding(vertical = 8.dp, horizontal = 4.dp)
                .testTag("filter_lang_$tagSuffix"),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = chipLabel,
              color = if (isSelected) Color.White else DashboardNavy,
              fontSize = 11.sp,
              fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
              maxLines = 1,
            )
          }
        }
      }

      // Optional "Clear Selected Language" button when a specific language filter is selected
      val activeFilterLang = dashboardState.selectedLanguageFilter
      if (activeFilterLang != null) {
        val langDisplayName = displayNameForLearningLanguage(activeFilterLang)
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
          onClick = { pendingClearLanguageId = activeFilterLang },
          modifier =
            Modifier.fillMaxWidth()
              .testTag("btn_clear_selected_language_$activeFilterLang"),
          shape = RoundedCornerShape(10.dp),
          border = BorderStroke(1.dp, DashboardDangerBorder),
          colors =
            ButtonDefaults.outlinedButtonColors(
              containerColor = DashboardDangerSoftBg,
              contentColor = DashboardDangerRed,
            ),
        ) {
          Icon(
            imageVector = Icons.Outlined.DeleteOutline,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.personal_learning_clear_language_btn, langDisplayName),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
          )
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      // Section Tabs: B. Vocabulary | C. Phrases | D. Approved Corrections
      val tabs =
        listOf(
          Triple(
            PersonalLearningDashboardTab.VOCABULARY,
            "${stringResource(R.string.personal_learning_tab_vocabulary)} (${dashboardState.words.size})",
            "tab_personal_learning_vocabulary",
          ),
          Triple(
            PersonalLearningDashboardTab.PHRASES,
            "${stringResource(R.string.personal_learning_tab_phrases)} (${dashboardState.phrases.size})",
            "tab_personal_learning_phrases",
          ),
          Triple(
            PersonalLearningDashboardTab.CORRECTIONS,
            "${stringResource(R.string.personal_learning_tab_corrections)} (${dashboardState.corrections.size})",
            "tab_personal_learning_corrections",
          ),
        )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        tabs.forEachIndexed { idx, (_, title, tag) ->
          val isSelected = activeTab == idx
          OutlinedButton(
            onClick = { activeTab = idx },
            modifier = Modifier.weight(1f).testTag(tag),
            shape = RoundedCornerShape(10.dp),
            border =
              BorderStroke(
                width = if (isSelected) 1.5.dp else 1.dp,
                color = if (isSelected) DashboardRoyalBlue else DashboardCardBorder,
              ),
            colors =
              if (isSelected) {
                ButtonDefaults.outlinedButtonColors(
                  containerColor = DashboardBlueSoftBg,
                  contentColor = DashboardRoyalBlue,
                )
              } else {
                ButtonDefaults.outlinedButtonColors(
                  containerColor = Color(0xFFF8FAFE),
                  contentColor = DashboardSlate,
                )
              },
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
          ) {
            Text(
              text = title,
              fontSize = 11.sp,
              fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(10.dp))

      when (activeTab) {
        0 -> {
          // Section B: Learned Vocabulary
          if (dashboardState.words.isEmpty()) {
            EmptyLearningSectionNotice(
              message = "No learned words found for the current filter.",
              tag = "empty_learned_words_notice",
            )
          } else {
            Column(
              modifier = Modifier.fillMaxWidth().testTag("list_learned_words"),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              dashboardState.words.forEach { item ->
                LearnedWordRow(
                  item = item,
                  onForget = { viewModel.forgetLearnedWord(item.id) },
                )
              }
            }
          }
        }
        1 -> {
          // Section C: Learned Phrases (2-word & 3-word)
          if (dashboardState.phrases.isEmpty()) {
            EmptyLearningSectionNotice(
              message = "No learned 2-word or 3-word phrases found for the current filter.",
              tag = "empty_learned_phrases_notice",
            )
          } else {
            Column(
              modifier = Modifier.fillMaxWidth().testTag("list_learned_phrases"),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              dashboardState.phrases.forEach { item ->
                LearnedPhraseRow(
                  item = item,
                  onForget = { viewModel.forgetLearnedPhrase(item.id) },
                )
              }
            }
          }
        }
        else -> {
          // Section D: Approved Corrections
          if (dashboardState.corrections.isEmpty()) {
            EmptyLearningSectionNotice(
              message = "No approved corrections found for the current filter.",
              tag = "empty_approved_corrections_notice",
            )
          } else {
            Column(
              modifier = Modifier.fillMaxWidth().testTag("list_approved_corrections"),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              dashboardState.corrections.forEach { item ->
                ApprovedCorrectionRow(
                  item = item,
                  onRemove = { viewModel.removeApprovedCorrection(item.id) },
                )
              }
            }
          }
        }
      }
    }

      // =========================================================================
      // 4. Encrypted Backup & Restore (One-Time Auto Backup + Manual Export/Import)
      // =========================================================================
      DashboardSectionCard(tag = "card_personal_learning_backup_restore") {
        Text(
          text = stringResource(R.string.personal_learning_backup_title),
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.Bold,
          color = DashboardRoyalBlue,
        )
        Text(
          text = stringResource(R.string.personal_learning_backup_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = DashboardSlate,
          modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
        )

        // One-Time Setup + Continuous Automatic Encrypted Backup status box
        val abState = dashboardState.autoBackupState
        Column(
          modifier =
            Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(if (abState.isConfigured) DashboardGreenSoftBg else Color(0xFFF8FAFE))
              .border(
                width = 1.dp,
                color = if (abState.isConfigured) Color(0xFF86EFAC) else DashboardCardBorder,
                shape = RoundedCornerShape(12.dp),
              )
              .padding(12.dp)
              .testTag("section_auto_backup_config"),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = stringResource(R.string.personal_learning_auto_backup_title),
              style = MaterialTheme.typography.labelMedium,
              fontWeight = FontWeight.Bold,
              color = DashboardNavy,
            )
            val statusBadgeText =
              when (abState.status) {
                AutoBackupStatus.IDLE_SYNCED -> "Active • Synced"
                AutoBackupStatus.SYNCING -> "Syncing…"
                AutoBackupStatus.PENDING_RETRY -> "Retry Scheduled"
                AutoBackupStatus.ERROR_PERMISSION_REVOKED -> "Permission Needed"
                AutoBackupStatus.ERROR_STORAGE_UNAVAILABLE -> "Storage Error"
                AutoBackupStatus.ERROR_KEY_UNAVAILABLE -> "Key Error"
                AutoBackupStatus.DIRECT_BOOT_LOCKED -> "Device Locked"
                AutoBackupStatus.NOT_CONFIGURED -> "Not Configured"
              }
            Text(
              text = statusBadgeText,
              fontSize = 11.sp,
              fontWeight = FontWeight.Bold,
              color = if (abState.isConfigured && abState.lastErrorMessage == null) DashboardGreen else DashboardRoyalBlue,
              modifier = Modifier.testTag("text_auto_backup_status"),
            )
          }

          Text(
            text =
              if (abState.isConfigured) {
                "Target file: ${abState.backupFileName}\n" +
                  "Last updated: ${formatLearningTimestamp(abState.lastBackupAtMs)} • " +
                  "${abState.totalWordsInLastBackup} words, ${abState.totalPhrasesInLastBackup} phrases, ${abState.totalCorrectionsInLastBackup} corrections"
              } else {
                stringResource(R.string.personal_learning_auto_backup_subtitle)
              },
            style = MaterialTheme.typography.bodySmall,
            color = DashboardSlate,
            modifier = Modifier.testTag("text_auto_backup_details"),
          )

          abState.lastErrorMessage?.let { err ->
            Text(
              text = err,
              style = MaterialTheme.typography.bodySmall,
              color = DashboardDangerRed,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("text_auto_backup_error"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = {
                pendingAutoBackupPassword = ""
                pendingAutoBackupConfirmPassword = ""
                autoBackupPasswordInput = ""
                autoBackupConfirmPasswordInput = ""
                autoBackupPasswordError = null
                if (dashboardState.isPasswordConfigured && dashboardState.isUnlocked) {
                  // Password already authenticated in unlocked session: go straight to folder picker
                  autoBackupFolderLauncher.launch(null)
                } else {
                  showAutoBackupSetupDialog = true
                }
              },
              modifier = Modifier.weight(1f).testTag("btn_configure_auto_backup"),
              shape = RoundedCornerShape(10.dp),
              border = BorderStroke(1.dp, DashboardRoyalBlue),
              colors =
                ButtonDefaults.outlinedButtonColors(
                  containerColor = DashboardCardWhite,
                  contentColor = DashboardRoyalBlue,
                ),
              contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
              Text(
                text =
                  if (abState.isConfigured) {
                    stringResource(R.string.personal_learning_auto_backup_change_folder_btn)
                  } else {
                    stringResource(R.string.personal_learning_auto_backup_setup_btn)
                  },
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
              )
            }

            if (abState.isConfigured) {
              OutlinedButton(
                onClick = {
                  isBackupProcessing = true
                  viewModel.syncAutomaticBackupNow { result ->
                    isBackupProcessing = false
                    if (result.status != BackupOperationStatus.SUCCESS) {
                      backupAlertTitle = "Automatic Backup Sync Failed"
                      backupAlertMessage = result.errorMessage ?: "Failed to update backup file."
                      showBackupAlertDialog = true
                    }
                  }
                },
                modifier = Modifier.testTag("btn_sync_auto_backup_now"),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, DashboardBlueSoftBorder),
                colors =
                  ButtonDefaults.outlinedButtonColors(
                    containerColor = DashboardBlueSoftBg,
                    contentColor = DashboardRoyalBlue,
                  ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
              ) {
                Text(
                  text = stringResource(R.string.personal_learning_auto_backup_sync_now_btn),
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                )
              }
            }
          }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          OutlinedButton(
            onClick = {
              // Dashboard is unlocked: export directly using authenticated session key material
              // without showing a duplicate password dialog!
              pendingExportPassword = ""
              exportPasswordInput = ""
              exportPasswordConfirmInput = ""
              exportPasswordError = null
              exportLauncher.launch("ComposeSwift_Learning_Backup.cskbackup")
            },
            modifier = Modifier.weight(1f).testTag("btn_export_learning_backup"),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.2.dp, DashboardBlueSoftBorder),
            colors =
              ButtonDefaults.outlinedButtonColors(
                containerColor = DashboardBlueSoftBg,
                contentColor = DashboardRoyalBlue,
              ),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Upload,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.personal_learning_export_btn),
              fontWeight = FontWeight.Bold,
              fontSize = 12.sp,
            )
          }

          OutlinedButton(
            onClick = {
              importLauncher.launch(arrayOf("*/*"))
            },
            modifier = Modifier.weight(1f).testTag("btn_import_learning_backup"),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.2.dp, DashboardCardBorder),
            colors =
              ButtonDefaults.outlinedButtonColors(
                containerColor = Color(0xFFF8FAFE),
                contentColor = DashboardNavy,
              ),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Download,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.personal_learning_import_btn),
              fontWeight = FontWeight.Bold,
              fontSize = 12.sp,
            )
          }
        }
      }

      // =========================================================================
      // 5. Global User-Controlled Data Management (Clear All Personal Learning Data)
      // =========================================================================
      DashboardSectionCard(tag = "card_personal_learning_danger_zone") {
        Text(
          text = "Data Control & Reset",
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.Bold,
          color = DashboardDangerRed,
        )
        Text(
          text =
            "Turning Personal Learning OFF pauses new learning without deleting your stored words. Use the button below to permanently clear all learned words, phrases, and approved corrections.",
          style = MaterialTheme.typography.bodySmall,
          color = DashboardSlate,
          modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
        )

        OutlinedButton(
          onClick = { showClearAllConfirmDialog = true },
          modifier = Modifier.fillMaxWidth().testTag("btn_clear_all_personal_learning"),
          shape = RoundedCornerShape(12.dp),
          border = BorderStroke(1.2.dp, DashboardDangerBorder),
          colors =
            ButtonDefaults.outlinedButtonColors(
              containerColor = DashboardDangerSoftBg,
              contentColor = DashboardDangerRed,
            ),
        ) {
          Icon(
            imageVector = Icons.Outlined.DeleteOutline,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.personal_learning_clear_all_btn),
            fontWeight = FontWeight.Bold,
          )
        }
      }
    }
  }
}

@Composable
private fun DashboardSectionCard(
  tag: String,
  content: @Composable () -> Unit,
) {
  Card(
    modifier =
      Modifier.fillMaxWidth()
        .shadow(
          elevation = 4.dp,
          shape = RoundedCornerShape(16.dp),
          spotColor = DashboardRoyalBlue.copy(alpha = 0.10f),
        )
        .testTag(tag),
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = DashboardCardWhite),
    border = BorderStroke(1.dp, DashboardCardBorder),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(14.dp),
    ) {
      content()
    }
  }
}

@Composable
private fun OverviewMetricTile(
  label: String,
  count: Int,
  tag: String,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier =
      modifier
        .clip(RoundedCornerShape(12.dp))
        .background(DashboardBlueSoftBg)
        .border(1.dp, DashboardBlueSoftBorder, RoundedCornerShape(12.dp))
        .padding(vertical = 10.dp, horizontal = 8.dp)
        .testTag(tag),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(
      text = count.toString(),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.ExtraBold,
      color = DashboardRoyalBlue,
    )
    Text(
      text = label,
      fontSize = 11.sp,
      fontWeight = FontWeight.Medium,
      color = DashboardNavy,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun LanguageStatRow(
  stat: LanguageLearningStats,
  onClearLanguageClick: () -> Unit,
) {
  val totalForLang = stat.wordCount + stat.phraseCount + stat.correctionCount
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .background(Color(0xFFF8FAFE))
        .border(1.dp, DashboardCardBorder, RoundedCornerShape(10.dp))
        .padding(horizontal = 10.dp, vertical = 8.dp)
        .testTag("lang_stat_row_${stat.languageId}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = displayNameForLearningLanguage(stat.languageId),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = DashboardNavy,
      )
      Text(
        text = "${stat.wordCount} words • ${stat.phraseCount} phrases • ${stat.correctionCount} corrections",
        style = MaterialTheme.typography.bodySmall,
        color = DashboardSlate,
      )
    }

    if (totalForLang > 0) {
      TextButton(
        onClick = onClearLanguageClick,
        modifier = Modifier.testTag("btn_clear_lang_${stat.languageId}"),
      ) {
        Text(
          text = "Clear",
          color = DashboardDangerRed,
          fontSize = 12.sp,
          fontWeight = FontWeight.Bold,
        )
      }
    }
  }
}

@Composable
private fun LearnedWordRow(
  item: ManagedLearnedWordItem,
  onForget: () -> Unit,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(Color(0xFFF8FAFE))
        .border(1.dp, DashboardCardBorder, RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)
        .testTag("learned_word_row_${item.id}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = item.normalizedWord,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(6.dp))
              .background(DashboardBlueSoftBg)
              .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
          Text(
            text = displayNameForLearningLanguage(item.languageId),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = DashboardRoyalBlue,
          )
        }
      }
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = "Frequency: ${item.useCount}x • Last used: ${formatLearningTimestamp(item.lastUsedAt)}",
        style = MaterialTheme.typography.bodySmall,
        color = DashboardSlate,
      )
    }

    IconButton(
      onClick = onForget,
      modifier =
        Modifier.size(36.dp)
          .clip(CircleShape)
          .background(DashboardDangerSoftBg)
          .testTag("btn_forget_word_${item.id}"),
    ) {
      Icon(
        imageVector = Icons.Outlined.DeleteOutline,
        contentDescription = "Forget word ${item.normalizedWord}",
        tint = DashboardDangerRed,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun LearnedPhraseRow(
  item: ManagedLearnedPhraseItem,
  onForget: () -> Unit,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(Color(0xFFF8FAFE))
        .border(1.dp, DashboardCardBorder, RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)
        .testTag("learned_phrase_row_${item.id}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = item.normalizedPhrase,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(6.dp))
              .background(DashboardGreenSoftBg)
              .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
          Text(
            text = "${item.ngramOrder}-word • ${shortBadgeForLearningLanguage(item.languageId)}",
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = DashboardGreen,
          )
        }
      }
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text = "Frequency: ${item.useCount}x • Last used: ${formatLearningTimestamp(item.lastUsedAt)}",
        style = MaterialTheme.typography.bodySmall,
        color = DashboardSlate,
      )
    }

    IconButton(
      onClick = onForget,
      modifier =
        Modifier.size(36.dp)
          .clip(CircleShape)
          .background(DashboardDangerSoftBg)
          .testTag("btn_forget_phrase_${item.id}"),
    ) {
      Icon(
        imageVector = Icons.Outlined.DeleteOutline,
        contentDescription = "Forget phrase ${item.normalizedPhrase}",
        tint = DashboardDangerRed,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun ApprovedCorrectionRow(
  item: ManagedApprovedCorrectionItem,
  onRemove: () -> Unit,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(Color(0xFFF8FAFE))
        .border(1.dp, DashboardCardBorder, RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp)
        .testTag("approved_correction_row_${item.id}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = "${item.originalToken} → ${item.correctedToken}",
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.Bold,
          color = DashboardNavy,
        )
        Box(
          modifier =
            Modifier.clip(RoundedCornerShape(6.dp))
              .background(DashboardBlueSoftBg)
              .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
          Text(
            text = displayNameForLearningLanguage(item.languageId),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = DashboardRoyalBlue,
          )
        }
      }
      Spacer(modifier = Modifier.height(2.dp))
      Text(
        text =
          "Approved: ${item.correctionCount}x • Last updated: ${formatLearningTimestamp(item.lastUpdatedAt)}",
        style = MaterialTheme.typography.bodySmall,
        color = DashboardSlate,
      )
    }

    IconButton(
      onClick = onRemove,
      modifier =
        Modifier.size(36.dp)
          .clip(CircleShape)
          .background(DashboardDangerSoftBg)
          .testTag("btn_remove_correction_${item.id}"),
    ) {
      Icon(
        imageVector = Icons.Outlined.DeleteOutline,
        contentDescription = "Remove correction ${item.originalToken} to ${item.correctedToken}",
        tint = DashboardDangerRed,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun EmptyLearningSectionNotice(
  message: String,
  tag: String,
) {
  Box(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(Color(0xFFF8FAFE))
        .border(1.dp, DashboardCardBorder, RoundedCornerShape(12.dp))
        .padding(vertical = 22.dp, horizontal = 14.dp)
        .testTag(tag),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text = message,
      style = MaterialTheme.typography.bodySmall,
      color = DashboardSlate,
    )
  }
}
