package com.example.learning.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Abstraction for reading and writing the single encrypted backup file inside the user-selected
 * folder (supports both Android SAF Document Tree URIs and local `file://` directories).
 */
interface AutoBackupTargetStorage {
  /**
   * Acquires persistent read/write permission for [folderUri] if supported by the URI scheme,
   * and resolves or creates the single backup document URI inside that folder without creating
   * duplicate files when the file already exists.
   */
  @Throws(IOException::class, SecurityException::class)
  fun prepareAndResolveSingleBackupFile(
    folderUri: Uri,
    existingDocumentUri: Uri?,
    fileName: String,
  ): Uri

  /**
   * Verifies that persistent permission is still held and the target folder/document is accessible.
   */
  @Throws(IOException::class, SecurityException::class)
  fun verifyAccessPermission(folderUri: Uri, documentUri: Uri)

  /**
   * Reads the current bytes of [documentUri] if it exists and is non-empty, or returns `null`.
   */
  fun readExistingBackupBytesOrNull(documentUri: Uri): ByteArray?

  /**
   * Writes [encryptedBytes] to the single [documentUri], replacing its content.
   */
  @Throws(IOException::class, SecurityException::class)
  fun writeBackupBytesToTarget(
    folderUri: Uri,
    documentUri: Uri,
    fileName: String,
    encryptedBytes: ByteArray,
  )
}

/**
 * Default [AutoBackupTargetStorage] supporting both Android SAF (`content://` Tree URIs via
 * [DocumentsContract]) and local filesystem directories (`file://` URIs).
 */
class SafAndFileAutoBackupTargetStorage(
  context: Context,
) : AutoBackupTargetStorage {

  private val appContext: Context = context.applicationContext ?: context

  override fun prepareAndResolveSingleBackupFile(
    folderUri: Uri,
    existingDocumentUri: Uri?,
    fileName: String,
  ): Uri {
    if (folderUri.scheme == "file") {
      val dirPath = folderUri.path ?: throw IOException("Invalid folder file URI: $folderUri")
      val dir = File(dirPath)
      if (!dir.exists() && !dir.mkdirs()) {
        throw IOException("Unable to create or access backup folder: $dirPath")
      }
      if (!dir.isDirectory || !dir.canWrite()) {
        throw IOException("Selected backup path is not a writable directory: $dirPath")
      }
      val targetFile = File(dir, fileName)
      return Uri.fromFile(targetFile)
    }

    // Android SAF Tree URI: take persistable read + write permission
    val flags =
      Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    runCatching {
      appContext.contentResolver.takePersistableUriPermission(folderUri, flags)
    }

    // Check if we have a valid existing document URI inside this tree that still exists
    if (existingDocumentUri != null && safDocumentExists(existingDocumentUri)) {
      return existingDocumentUri
    }

    // Search children of the tree URI for an existing file with the exact `fileName` so we never
    // create duplicate `ComposeSwift_Learning_Backup (1).cskbackup` files.
    val existingChild = findChildDocumentInSafTree(folderUri, fileName)
    if (existingChild != null) {
      return existingChild
    }

    // Create the single document inside the selected tree
    val treeDocId =
      runCatching { DocumentsContract.getTreeDocumentId(folderUri) }.getOrNull()
    val parentDocUri =
      if (treeDocId != null) {
        DocumentsContract.buildDocumentUriUsingTree(folderUri, treeDocId)
      } else {
        folderUri
      }
    val createdUri =
      try {
        DocumentsContract.createDocument(
          appContext.contentResolver,
          parentDocUri,
          "application/octet-stream",
          fileName,
        )
      } catch (se: SecurityException) {
        throw se
      } catch (e: Exception) {
        throw IOException("Unable to create encrypted backup file in selected folder.", e)
      }
    return createdUri
      ?: throw IOException("Storage provider returned null when creating backup file.")
  }

  override fun verifyAccessPermission(folderUri: Uri, documentUri: Uri) {
    if (folderUri.scheme == "file" || documentUri.scheme == "file") {
      val targetPath = documentUri.path ?: folderUri.path ?: throw IOException("Missing file path.")
      val targetFile = File(targetPath)
      val parentDir = if (targetFile.isDirectory) targetFile else targetFile.parentFile
      if (parentDir == null || !parentDir.exists() || !parentDir.canWrite()) {
        throw IOException("Backup folder is unavailable or not writable.")
      }
      return
    }

    val persisted = appContext.contentResolver.persistedUriPermissions
    if (persisted.isNotEmpty()) {
      val hasPermission =
        persisted.any { perm ->
          perm.uri == folderUri && perm.isReadPermission && perm.isWritePermission
        }
      if (!hasPermission) {
        throw SecurityException("SAF persistable read/write permission was revoked for $folderUri")
      }
    }
  }

  override fun readExistingBackupBytesOrNull(documentUri: Uri): ByteArray? {
    return try {
      if (documentUri.scheme == "file") {
        val file = File(documentUri.path ?: return null)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        file.readBytes()
      } else {
        appContext.contentResolver.openInputStream(documentUri)?.use { it.readBytes() }
      }
    } catch (_: Exception) {
      null
    }
  }

  override fun writeBackupBytesToTarget(
    folderUri: Uri,
    documentUri: Uri,
    fileName: String,
    encryptedBytes: ByteArray,
  ) {
    verifyAccessPermission(folderUri, documentUri)
    if (documentUri.scheme == "file") {
      val targetFile =
        File(documentUri.path ?: throw IOException("Invalid file URI: $documentUri"))
      val parent = targetFile.parentFile ?: throw IOException("Missing parent folder.")
      if (!parent.exists() && !parent.mkdirs()) {
        throw IOException("Backup directory does not exist and cannot be created.")
      }
      FileOutputStream(targetFile, false).use { fos ->
        fos.write(encryptedBytes)
        fos.flush()
        runCatching { fos.fd.sync() }
      }
      return
    }

    val stream =
      try {
        appContext.contentResolver.openOutputStream(documentUri, "wt")
          ?: appContext.contentResolver.openOutputStream(documentUri, "w")
          ?: appContext.contentResolver.openOutputStream(documentUri)
      } catch (se: SecurityException) {
        throw se
      } catch (e: Exception) {
        throw IOException("Unable to open backup document for writing.", e)
      }
    if (stream == null) {
      throw IOException("Storage provider returned null output stream for $documentUri.")
    }
    stream.use { out ->
      out.write(encryptedBytes)
      out.flush()
    }
  }

  private fun safDocumentExists(documentUri: Uri): Boolean {
    return try {
      appContext.contentResolver.query(
        documentUri,
        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
        null,
        null,
        null,
      )?.use { cursor ->
        cursor.moveToFirst()
      } ?: false
    } catch (_: Exception) {
      false
    }
  }

  private fun findChildDocumentInSafTree(treeUri: Uri, targetDisplayName: String): Uri? {
    return try {
      val treeDocId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
      val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
      appContext.contentResolver.query(
        childrenUri,
        arrayOf(
          DocumentsContract.Document.COLUMN_DOCUMENT_ID,
          DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        ),
        null,
        null,
        null,
      )?.use { cursor ->
        val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        while (cursor.moveToNext()) {
          val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
          val docId = if (idIndex >= 0) cursor.getString(idIndex) else null
          if (name == targetDisplayName && !docId.isNullOrEmpty()) {
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
          }
        }
      }
      null
    } catch (_: Exception) {
      null
    }
  }
}

/**
 * Coordinates One-Time Setup and Continuous Automatic Encrypted Backup of qualified Stage B
 * Personal Learning data (`learned_words`, `learned_phrases`, approved `personal_corrections`,
 * and `learning_metadata`) into a single encrypted `.cskbackup` file inside the user-selected
 * folder.
 *
 * Architectural & Crash-Safety Guarantees:
 * - **Single-File Updates**: Always updates the same `ComposeSwift_Learning_Backup.cskbackup` file
 *   inside the user-selected folder; never creates duplicate files on subsequent learning events.
 * - **Stage B Only**: Never backs up temporary Stage A `learning_candidates` and never triggers on
 *   individual keystrokes or composing text.
 * - **Zero Repeated Password Prompts**: Uses [PersonalLearningSecurityManager.encryptPayloadWithCachedBackupKey]
 *   which unwraps the 256-bit PBKDF2 key from Android Keystore AES-256-GCM while embedding the
 *   original PBKDF2 salt & iteration count in the `.cskbackup` header so cross-device restoration
 *   with the user's password works identically to manual exports.
 * - **Crash-Safe Replacement & Rollback**:
 *   1. Serializes and encrypts the full backup container in memory first.
 *   2. Saves the previous valid backup file bytes into a protected internal rollback snapshot
 *      (`auto_backup_last_valid.cskbackup.bak`) and stages the new bytes in
 *      `auto_backup_staging.cskbackup.tmp`.
 *   3. Writes the staged bytes to the target document URI.
 *   4. If the target write fails mid-stream (e.g., interrupted write, I/O exception, disk full),
 *      immediately restores the previous valid backup bytes from
 *      `auto_backup_last_valid.cskbackup.bak` so the user's previous valid backup is NEVER damaged.
 * - **Debounced & Serialized**: Concurrent Stage B mutations coalesce via a configurable debounce
 *   window and execute sequentially under a [Mutex].
 */
class PersonalLearningAutoBackupManager(
  context: Context,
  private val repository: PersonalLearningRepository,
  private val securityManager: PersonalLearningSecurityManager,
  internal var targetStorage: AutoBackupTargetStorage = SafAndFileAutoBackupTargetStorage(context),
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val clock: () -> Long = { System.currentTimeMillis() },
  @Volatile var debounceDelayMs: Long = DEFAULT_DEBOUNCE_DELAY_MS,
  @Volatile var retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
  private val scheduleWorkManagerOnFailure: Boolean = true,
) {

  private val appContext: Context = context.applicationContext ?: context
  private val configLock = Any()
  private val syncMutex = Mutex()
  private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

  private var debounceJob: Job? = null
  private var retryJob: Job? = null
  private val completedBackupCount = AtomicInteger(0)

  private val _state = MutableStateFlow(loadPersistedState())
  val state: StateFlow<AutoBackupState> = _state.asStateFlow()

  private fun vaultDirectory(): File =
    File(appContext.noBackupFilesDir, LearningKeyManager.VAULT_DIR_NAME)

  private fun configFile(): File = File(vaultDirectory(), AUTO_BACKUP_CONFIG_FILE_NAME)

  internal fun stagingTempFile(): File = File(vaultDirectory(), STAGING_BACKUP_FILE_NAME)

  internal fun rollbackBackupFile(): File = File(vaultDirectory(), ROLLBACK_BACKUP_FILE_NAME)

  fun getCompletedBackupCountForTesting(): Int = completedBackupCount.get()

  /**
   * Performs One-Time Setup for Continuous Automatic Encrypted Backup:
   * 1. Configures or verifies the shared Personal Learning & Backup password in [securityManager].
   * 2. Persists the selected folder's SAF permission and resolves/creates the single
   *    `ComposeSwift_Learning_Backup.cskbackup` file inside [folderUri].
   * 3. Immediately writes the initial encrypted backup file and verifies its integrity.
   *
   * Zeroes [password] and [confirmPassword] in a `finally` block on every path.
   */
  suspend fun setupOneTimeAutomaticBackup(
    folderUri: Uri,
    password: CharArray,
    confirmPassword: CharArray = password.copyOf(),
    currentGeneration: Long = 1L,
  ): BackupExportResult =
    withContext(ioDispatcher) {
      try {
        if (!DirectBootGuard.isUserUnlocked(appContext)) {
          return@withContext BackupExportResult(
            status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
            errorMessage = "Device storage is locked (Direct Boot).",
          )
        }

        val authOutcome =
          if (securityManager.isPasswordConfigured()) {
            // If a password was already configured for the Dashboard, verify that the user entered
            // the same shared password (or if it matches, keep it unified).
            val verifyRes =
              securityManager.verifySharedPassword(
                password = password.copyOf(),
                unlockDashboardOnSuccess = true,
                nowMs = clock(),
              )
            if (!verifyRes.isSuccess) {
              return@withContext BackupExportResult(
                status = BackupOperationStatus.INVALID_PASSWORD,
                errorMessage =
                  verifyRes.errorMessage
                    ?: "Entered password does not match your Personal Learning password.",
              )
            }
            verifyRes
          } else {
            val setupRes =
              securityManager.configureSharedPassword(
                newPassword = password.copyOf(),
                confirmPassword = confirmPassword.copyOf(),
                unlockSessionOnSuccess = true,
                nowMs = clock(),
              )
            if (!setupRes.isSuccess) {
              return@withContext BackupExportResult(
                status = BackupOperationStatus.INVALID_PASSWORD,
                errorMessage = setupRes.errorMessage ?: "Invalid backup password.",
              )
            }
            setupRes
          }

        check(authOutcome.isSuccess)

        val fileName = AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME
        val existingDocUri =
          _state.value.backupDocumentUriString
            .takeIf { it.isNotBlank() && _state.value.folderUriString == folderUri.toString() }
            ?.let { Uri.parse(it) }

        val resolvedDocUri =
          try {
            targetStorage.prepareAndResolveSingleBackupFile(
              folderUri = folderUri,
              existingDocumentUri = existingDocUri,
              fileName = fileName,
            )
          } catch (se: SecurityException) {
            updateAndPersistState { current ->
              current.copy(
                status = AutoBackupStatus.ERROR_PERMISSION_REVOKED,
                lastErrorMessage = "Storage folder permission denied: ${se.message}",
              )
            }
            return@withContext BackupExportResult(
              status = BackupOperationStatus.STORAGE_UNAVAILABLE,
              errorMessage = "Storage folder permission denied: ${se.message}",
            )
          } catch (e: Exception) {
            updateAndPersistState { current ->
              current.copy(
                status = AutoBackupStatus.ERROR_STORAGE_UNAVAILABLE,
                lastErrorMessage = e.message ?: "Unable to access selected backup folder.",
              )
            }
            return@withContext BackupExportResult(
              status = BackupOperationStatus.STORAGE_UNAVAILABLE,
              errorMessage = e.message ?: "Unable to access selected backup folder.",
            )
          }

        updateAndPersistState { current ->
          current.copy(
            isConfigured = true,
            folderUriString = folderUri.toString(),
            backupDocumentUriString = resolvedDocUri.toString(),
            backupFileName = fileName,
            pendingGeneration = maxOf(current.pendingGeneration, currentGeneration),
            status = AutoBackupStatus.SYNCING,
            lastErrorMessage = null,
          )
        }

        executeSingleBackupSync(targetGeneration = maxOf(1L, currentGeneration))
      } finally {
        Arrays.fill(password, '\u0000')
        if (confirmPassword !== password) {
          Arrays.fill(confirmPassword, '\u0000')
        }
      }
    }

  /**
   * Configures or updates the Automatic Encrypted Backup folder directly from an ALREADY-UNLOCKED
   * Personal Learning Dashboard session without asking for the password again.
   *
   * Reuses the existing unified password and Keystore-wrapped backup key configured in
   * [securityManager].
   */
  suspend fun setupOneTimeAutomaticBackupForUnlockedSession(
    folderUri: Uri,
    currentGeneration: Long = 1L,
  ): BackupExportResult =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        return@withContext BackupExportResult(
          status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
          errorMessage = "Device storage is locked (Direct Boot).",
        )
      }
      if (!securityManager.isPasswordConfigured() || !securityManager.isDashboardUnlocked()) {
        return@withContext BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Personal Learning Dashboard is locked. Please unlock with your password first.",
        )
      }

      val fileName = AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME
      val existingDocUri =
        _state.value.backupDocumentUriString
          .takeIf { it.isNotBlank() && _state.value.folderUriString == folderUri.toString() }
          ?.let { Uri.parse(it) }

      val resolvedDocUri =
        try {
          targetStorage.prepareAndResolveSingleBackupFile(
            folderUri = folderUri,
            existingDocumentUri = existingDocUri,
            fileName = fileName,
          )
        } catch (se: SecurityException) {
          updateAndPersistState { current ->
            current.copy(
              status = AutoBackupStatus.ERROR_PERMISSION_REVOKED,
              lastErrorMessage = "Storage folder permission denied: ${se.message}",
            )
          }
          return@withContext BackupExportResult(
            status = BackupOperationStatus.STORAGE_UNAVAILABLE,
            errorMessage = "Storage folder permission denied: ${se.message}",
          )
        } catch (e: Exception) {
          updateAndPersistState { current ->
            current.copy(
              status = AutoBackupStatus.ERROR_STORAGE_UNAVAILABLE,
              lastErrorMessage = e.message ?: "Unable to access selected backup folder.",
            )
          }
          return@withContext BackupExportResult(
            status = BackupOperationStatus.STORAGE_UNAVAILABLE,
            errorMessage = e.message ?: "Unable to access selected backup folder.",
          )
        }

      updateAndPersistState { current ->
        current.copy(
          isConfigured = true,
          folderUriString = folderUri.toString(),
          backupDocumentUriString = resolvedDocUri.toString(),
          backupFileName = fileName,
          pendingGeneration = maxOf(current.pendingGeneration, currentGeneration),
          status = AutoBackupStatus.SYNCING,
          lastErrorMessage = null,
        )
      }

      executeSingleBackupSync(targetGeneration = maxOf(1L, currentGeneration))
    }

  /**
   * Notifies the automatic backup coordinator that a qualified Stage B table (`learned_words`,
   * `learned_phrases`, approved `personal_corrections`, or `learning_metadata`) has been committed
   * to the SQLCipher database.
   *
   * Coalesces rapid mutations using [debounceDelayMs] and runs asynchronously off the caller thread.
   */
  fun onStageBMutationCommitted(newGeneration: Long) {
    val current = _state.value
    if (!current.isConfigured) return

    val updatedPendingGen = maxOf(current.pendingGeneration, newGeneration, current.lastSyncedGeneration + 1L)
    updateAndPersistState { state ->
      state.copy(
        pendingGeneration = updatedPendingGen,
        status =
          if (state.status == AutoBackupStatus.IDLE_SYNCED) {
            AutoBackupStatus.SYNCING
          } else {
            state.status
          },
      )
    }

    scheduleDebouncedSync(updatedPendingGen)
  }

  private fun scheduleDebouncedSync(targetGeneration: Long) {
    synchronized(configLock) {
      debounceJob?.cancel()
      debounceJob =
        scope.launch {
          val waitMs = debounceDelayMs.coerceAtLeast(0L)
          if (waitMs > 0L) {
            delay(waitMs)
          }
          executeSingleBackupSync(targetGeneration = maxOf(targetGeneration, _state.value.pendingGeneration))
        }
    }
  }

  /**
   * Immediately flushes any pending Stage B backup update and awaits completion.
   */
  suspend fun flushPendingBackupNow(forceEvenIfSynced: Boolean = false): BackupExportResult =
    withContext(ioDispatcher) {
      synchronized(configLock) {
        debounceJob?.cancel()
        debounceJob = null
        retryJob?.cancel()
        retryJob = null
      }
      val snap = _state.value
      if (!snap.isConfigured) {
        return@withContext BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Automatic backup is not configured.",
        )
      }
      if (
        !forceEvenIfSynced &&
          snap.status == AutoBackupStatus.IDLE_SYNCED &&
          snap.lastSyncedGeneration >= snap.pendingGeneration &&
          snap.lastSyncedGeneration > 0L
      ) {
        return@withContext BackupExportResult(
          status = BackupOperationStatus.SUCCESS,
          totalWords = snap.totalWordsInLastBackup,
          totalPhrases = snap.totalPhrasesInLastBackup,
          totalCorrections = snap.totalCorrectionsInLastBackup,
        )
      }
      val targetGen =
        if (forceEvenIfSynced) {
          maxOf(snap.pendingGeneration, snap.lastSyncedGeneration + 1L)
        } else {
          snap.pendingGeneration
        }
      executeSingleBackupSync(targetGeneration = targetGen)
    }

  /**
   * Recovers from any interrupted staging file after app restart or device reboot, and
   * automatically executes any pending Stage B backup sync using the Keystore-cached key.
   */
  suspend fun recoverAndSyncIfNeeded(): BackupExportResult? =
    withContext(ioDispatcher) {
      if (!DirectBootGuard.isUserUnlocked(appContext)) return@withContext null
      val snap = _state.value
      if (!snap.isConfigured) return@withContext null

      syncMutex.withLock {
        val tempFile = stagingTempFile()
        if (tempFile.exists()) {
          runCatching { tempFile.delete() }
        }

        // Check if target backup file was damaged by an OS crash mid-write; if so, restore from rollback
        val docUriStr = _state.value.backupDocumentUriString
        val folderUriStr = _state.value.folderUriString
        if (docUriStr.isNotBlank() && folderUriStr.isNotBlank()) {
          val docUri = Uri.parse(docUriStr)
          val folderUri = Uri.parse(folderUriStr)
          val currentTargetBytes = targetStorage.readExistingBackupBytesOrNull(docUri)
          val rollbackFile = rollbackBackupFile()
          if (
            (currentTargetBytes == null || !PersonalLearningBackupCrypto.hasValidMagicHeader(currentTargetBytes)) &&
              rollbackFile.exists() &&
              rollbackFile.length() >= PersonalLearningBackupCrypto.MIN_CONTAINER_SIZE_BYTES
          ) {
            val rollbackBytes = runCatching { rollbackFile.readBytes() }.getOrNull()
            if (rollbackBytes != null && PersonalLearningBackupCrypto.hasValidMagicHeader(rollbackBytes)) {
              runCatching {
                targetStorage.writeBackupBytesToTarget(
                  folderUri = folderUri,
                  documentUri = docUri,
                  fileName = _state.value.backupFileName,
                  encryptedBytes = rollbackBytes,
                )
              }
            }
          }
        }
      }

      if (_state.value.hasPendingSync || _state.value.status == AutoBackupStatus.PENDING_RETRY) {
        executeSingleBackupSync(targetGeneration = _state.value.pendingGeneration)
      } else {
        null
      }
    }

  internal suspend fun executeSingleBackupSync(targetGeneration: Long): BackupExportResult =
    syncMutex.withLock {
      val currentSnap = _state.value
      if (!currentSnap.isConfigured) {
        return@withLock BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Automatic backup is not configured.",
        )
      }
      if (!DirectBootGuard.isUserUnlocked(appContext)) {
        updateAndPersistState { state ->
          state.copy(
            pendingGeneration = maxOf(state.pendingGeneration, targetGeneration),
            status = AutoBackupStatus.DIRECT_BOOT_LOCKED,
            lastErrorMessage = "Device storage is locked (Direct Boot).",
          )
        }
        return@withLock BackupExportResult(
          status = BackupOperationStatus.DIRECT_BOOT_LOCKED,
          errorMessage = "Device storage is locked (Direct Boot).",
        )
      }
      if (!securityManager.isPasswordConfigured()) {
        updateAndPersistState { state ->
          state.copy(
            status = AutoBackupStatus.ERROR_KEY_UNAVAILABLE,
            lastErrorMessage = "Backup encryption key is not configured.",
          )
        }
        return@withLock BackupExportResult(
          status = BackupOperationStatus.INVALID_PASSWORD,
          errorMessage = "Backup encryption key is not configured.",
        )
      }

      val folderUri = Uri.parse(currentSnap.folderUriString)
      var documentUri =
        currentSnap.backupDocumentUriString.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
      val fileName = currentSnap.backupFileName

      var previousValidBytes: ByteArray? = null
      var targetWriteStarted = false

      try {
        // Phase A: Export only qualified Stage B learning data & encrypt in memory first
        val payload = repository.exportAllLearningData()
        val encryptedBytes = securityManager.encryptPayloadWithCachedBackupKey(payload)
        if (!PersonalLearningBackupCrypto.hasValidMagicHeader(encryptedBytes)) {
          throw IOException("Generated encrypted backup failed header integrity validation.")
        }

        // Verify permission and resolve single document URI before writing
        val resolvedDocUri =
          targetStorage.prepareAndResolveSingleBackupFile(
            folderUri = folderUri,
            existingDocumentUri = documentUri,
            fileName = fileName,
          )
        documentUri = resolvedDocUri
        targetStorage.verifyAccessPermission(folderUri, resolvedDocUri)

        // Phase B: Snapshot existing valid target bytes into local rollback file & write local staging file
        val dir = vaultDirectory()
        if (!dir.exists()) dir.mkdirs()

        val existingBytes = targetStorage.readExistingBackupBytesOrNull(resolvedDocUri)
        val rollbackFile = rollbackBackupFile()
        if (existingBytes != null && PersonalLearningBackupCrypto.hasValidMagicHeader(existingBytes)) {
          previousValidBytes = existingBytes
          FileOutputStream(rollbackFile).use { fos ->
            fos.write(existingBytes)
            fos.flush()
            runCatching { fos.fd.sync() }
          }
        } else if (rollbackFile.exists()) {
          val savedRollback = runCatching { rollbackFile.readBytes() }.getOrNull()
          if (savedRollback != null && PersonalLearningBackupCrypto.hasValidMagicHeader(savedRollback)) {
            previousValidBytes = savedRollback
          }
        }

        val tempStaging = stagingTempFile()
        FileOutputStream(tempStaging).use { fos ->
          fos.write(encryptedBytes)
          fos.flush()
          runCatching { fos.fd.sync() }
        }
        val stagedVerificationBytes = tempStaging.readBytes()
        if (
          stagedVerificationBytes.size != encryptedBytes.size ||
            !PersonalLearningBackupCrypto.hasValidMagicHeader(stagedVerificationBytes)
        ) {
          tempStaging.delete()
          throw IOException("Staged backup file failed pre-commit integrity verification.")
        }

        // Phase C: Write staged bytes to the single target backup file in the selected folder
        targetWriteStarted = true
        targetStorage.writeBackupBytesToTarget(
          folderUri = folderUri,
          documentUri = resolvedDocUri,
          fileName = fileName,
          encryptedBytes = stagedVerificationBytes,
        )

        // Verify the target file after write if readable
        val postWriteBytes = targetStorage.readExistingBackupBytesOrNull(resolvedDocUri)
        if (postWriteBytes != null && !PersonalLearningBackupCrypto.hasValidMagicHeader(postWriteBytes)) {
          throw IOException("Target backup file failed post-write header verification.")
        }

        // Phase D: Commit rollback snapshot, delete temp staging file, and update synced state
        FileOutputStream(rollbackFile).use { fos ->
          fos.write(stagedVerificationBytes)
          fos.flush()
          runCatching { fos.fd.sync() }
        }
        tempStaging.delete()

        val nowMs = clock()
        val effectiveSyncedGen = maxOf(targetGeneration, _state.value.pendingGeneration)
        updateAndPersistState { state ->
          state.copy(
            isConfigured = true,
            backupDocumentUriString = resolvedDocUri.toString(),
            lastBackupAtMs = nowMs,
            lastSyncedGeneration = effectiveSyncedGen,
            pendingGeneration = effectiveSyncedGen,
            status = AutoBackupStatus.IDLE_SYNCED,
            lastErrorMessage = null,
            consecutiveFailures = 0,
            totalWordsInLastBackup = payload.words.size,
            totalPhrasesInLastBackup = payload.phrases.size,
            totalCorrectionsInLastBackup = payload.corrections.size,
          )
        }
        completedBackupCount.incrementAndGet()

        BackupExportResult(
          status = BackupOperationStatus.SUCCESS,
          totalWords = payload.words.size,
          totalPhrases = payload.phrases.size,
          totalCorrections = payload.corrections.size,
          byteCount = encryptedBytes.size.toLong(),
          incompleteFileCleanedUp = false,
        )
      } catch (e: kotlinx.coroutines.CancellationException) {
        runCatching { stagingTempFile().delete() }
        if (targetWriteStarted && previousValidBytes != null && documentUri != null) {
          runCatching {
            targetStorage.writeBackupBytesToTarget(
              folderUri = folderUri,
              documentUri = documentUri!!,
              fileName = fileName,
              encryptedBytes = previousValidBytes!!,
            )
          }
        }
        throw e
      } catch (se: SecurityException) {
        runCatching { stagingTempFile().delete() }
        if (targetWriteStarted && previousValidBytes != null && documentUri != null) {
          runCatching {
            targetStorage.writeBackupBytesToTarget(
              folderUri = folderUri,
              documentUri = documentUri!!,
              fileName = fileName,
              encryptedBytes = previousValidBytes!!,
            )
          }
        }
        val failures = _state.value.consecutiveFailures + 1
        updateAndPersistState { state ->
          state.copy(
            pendingGeneration = maxOf(state.pendingGeneration, targetGeneration),
            status = AutoBackupStatus.ERROR_PERMISSION_REVOKED,
            lastErrorMessage = "Backup folder access permission was revoked: ${se.message}",
            consecutiveFailures = failures,
          )
        }
        scheduleAutomaticRetry(targetGeneration, failures)
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Backup folder access permission was revoked: ${se.message}",
        )
      } catch (kic: LearningStorageException.KeyInvalidatedOrCorrupted) {
        runCatching { stagingTempFile().delete() }
        val failures = _state.value.consecutiveFailures + 1
        updateAndPersistState { state ->
          state.copy(
            pendingGeneration = maxOf(state.pendingGeneration, targetGeneration),
            status = AutoBackupStatus.ERROR_KEY_UNAVAILABLE,
            lastErrorMessage = "Backup encryption key is unavailable: ${kic.message}",
            consecutiveFailures = failures,
          )
        }
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = "Backup encryption key is unavailable: ${kic.message}",
        )
      } catch (e: Exception) {
        runCatching { stagingTempFile().delete() }
        // Crash-safe rollback: if target write started and failed mid-stream, restore previousValidBytes
        if (targetWriteStarted && previousValidBytes != null && documentUri != null) {
          runCatching {
            targetStorage.writeBackupBytesToTarget(
              folderUri = folderUri,
              documentUri = documentUri!!,
              fileName = fileName,
              encryptedBytes = previousValidBytes!!,
            )
          }
        }
        val failures = _state.value.consecutiveFailures + 1
        val errMsg = e.message ?: "Automatic backup write failed."
        updateAndPersistState { state ->
          state.copy(
            pendingGeneration = maxOf(state.pendingGeneration, targetGeneration),
            status = AutoBackupStatus.PENDING_RETRY,
            lastErrorMessage = errMsg,
            consecutiveFailures = failures,
          )
        }
        scheduleAutomaticRetry(targetGeneration, failures)
        BackupExportResult(
          status = BackupOperationStatus.STORAGE_UNAVAILABLE,
          errorMessage = errMsg,
        )
      }
    }

  private fun scheduleAutomaticRetry(targetGeneration: Long, failureCount: Int) {
    if (retryDelayMs > 0L && failureCount <= MAX_IN_PROCESS_RETRIES) {
      synchronized(configLock) {
        retryJob?.cancel()
        retryJob =
          scope.launch {
            val backoffMultiplier = (1L shl (failureCount - 1).coerceIn(0, 4))
            delay(retryDelayMs * backoffMultiplier)
            if (_state.value.hasPendingSync || _state.value.status == AutoBackupStatus.PENDING_RETRY) {
              executeSingleBackupSync(targetGeneration = maxOf(targetGeneration, _state.value.pendingGeneration))
            }
          }
      }
    }
    if (scheduleWorkManagerOnFailure) {
      runCatching {
        val workRequest =
          OneTimeWorkRequestBuilder<PersonalLearningAutoBackupWorker>()
            .setBackoffCriteria(
              BackoffPolicy.EXPONENTIAL,
              15L,
              TimeUnit.SECONDS,
            )
            .build()
        WorkManager.getInstance(appContext)
          .enqueueUniqueWork(
            AUTO_BACKUP_UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            workRequest,
          )
      }
    }
  }

  private fun updateAndPersistState(transform: (AutoBackupState) -> AutoBackupState): AutoBackupState {
    return synchronized(configLock) {
      val next = transform(_state.value)
      _state.value = next
      runCatching { writeStateAtomically(next) }
      next
    }
  }

  private fun loadPersistedState(): AutoBackupState {
    if (!DirectBootGuard.isUserUnlocked(appContext)) {
      return AutoBackupState(status = AutoBackupStatus.DIRECT_BOOT_LOCKED)
    }
    val file = configFile()
    if (!file.exists() || !file.isFile) return AutoBackupState()
    return try {
      DataInputStream(ByteArrayInputStream(file.readBytes())).use { input ->
        val magic = ByteArray(CONFIG_MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(CONFIG_MAGIC)) return AutoBackupState()
        val version = input.readInt()
        if (version != CONFIG_SCHEMA_VERSION) return AutoBackupState()

        val isConfigured = input.readBoolean()
        val folderUriString = input.readUTF()
        val backupDocumentUriString = input.readUTF()
        val backupFileName = input.readUTF().ifBlank { AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME }
        val lastBackupAtMs = input.readLong()
        val lastSyncedGeneration = input.readLong()
        val pendingGeneration = input.readLong()
        val statusOrdinal = input.readInt()
        val hasError = input.readBoolean()
        val lastErrorMessage = if (hasError) input.readUTF() else null
        val consecutiveFailures = input.readInt()
        val totalWords = input.readInt()
        val totalPhrases = input.readInt()
        val totalCorrections = input.readInt()

        val status =
          AutoBackupStatus.entries.getOrElse(statusOrdinal) {
            if (isConfigured) AutoBackupStatus.IDLE_SYNCED else AutoBackupStatus.NOT_CONFIGURED
          }

        AutoBackupState(
          isConfigured = isConfigured,
          folderUriString = folderUriString,
          backupDocumentUriString = backupDocumentUriString,
          backupFileName = backupFileName,
          lastBackupAtMs = lastBackupAtMs,
          lastSyncedGeneration = lastSyncedGeneration,
          pendingGeneration = pendingGeneration,
          status = status,
          lastErrorMessage = lastErrorMessage,
          consecutiveFailures = consecutiveFailures,
          totalWordsInLastBackup = totalWords,
          totalPhrasesInLastBackup = totalPhrases,
          totalCorrectionsInLastBackup = totalCorrections,
        )
      }
    } catch (_: Exception) {
      AutoBackupState()
    }
  }

  private fun writeStateAtomically(state: AutoBackupState) {
    if (!DirectBootGuard.isUserUnlocked(appContext)) return
    val dir = vaultDirectory()
    if (!dir.exists() && !dir.mkdirs()) return
    val target = configFile()
    val temp = File(dir, "$AUTO_BACKUP_CONFIG_FILE_NAME.tmp")

    val bytes =
      ByteArrayOutputStream(256).use { baos ->
        DataOutputStream(baos).use { out ->
          out.write(CONFIG_MAGIC)
          out.writeInt(CONFIG_SCHEMA_VERSION)
          out.writeBoolean(state.isConfigured)
          out.writeUTF(state.folderUriString)
          out.writeUTF(state.backupDocumentUriString)
          out.writeUTF(state.backupFileName)
          out.writeLong(state.lastBackupAtMs)
          out.writeLong(state.lastSyncedGeneration)
          out.writeLong(state.pendingGeneration)
          out.writeInt(state.status.ordinal)
          out.writeBoolean(state.lastErrorMessage != null)
          if (state.lastErrorMessage != null) {
            out.writeUTF(state.lastErrorMessage)
          }
          out.writeInt(state.consecutiveFailures)
          out.writeInt(state.totalWordsInLastBackup)
          out.writeInt(state.totalPhrasesInLastBackup)
          out.writeInt(state.totalCorrectionsInLastBackup)
        }
        baos.toByteArray()
      }

    FileOutputStream(temp).use { fos ->
      fos.write(bytes)
      fos.flush()
      runCatching { fos.fd.sync() }
    }
    if (!temp.renameTo(target)) {
      target.writeBytes(bytes)
      temp.delete()
    }
  }

  companion object {
    const val AUTO_BACKUP_CONFIG_FILE_NAME: String = "personal_learning_auto_backup_v1.bin"
    const val STAGING_BACKUP_FILE_NAME: String = "auto_backup_staging.cskbackup.tmp"
    const val ROLLBACK_BACKUP_FILE_NAME: String = "auto_backup_last_valid.cskbackup.bak"
    const val AUTO_BACKUP_UNIQUE_WORK_NAME: String = "com.example.learning.auto_backup_sync_work"
    const val DEFAULT_DEBOUNCE_DELAY_MS: Long = 1_200L
    const val DEFAULT_RETRY_DELAY_MS: Long = 2_000L
    private const val MAX_IN_PROCESS_RETRIES: Int = 3
    private const val CONFIG_SCHEMA_VERSION: Int = 1

    private val CONFIG_MAGIC: ByteArray =
      byteArrayOf(
        'C'.code.toByte(),
        'S'.code.toByte(),
        'K'.code.toByte(),
        'A'.code.toByte(),
        'B'.code.toByte(),
        'K'.code.toByte(),
        'V'.code.toByte(),
        '1'.code.toByte(),
      )
  }
}

/**
 * WorkManager [CoroutineWorker] that retries pending automatic encrypted backup updates in the
 * background after temporary storage errors, app restarts, or device reboots.
 */
class PersonalLearningAutoBackupWorker(
  appContext: Context,
  params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

  override suspend fun doWork(): Result {
    if (!DirectBootGuard.isUserUnlocked(applicationContext)) {
      return Result.retry()
    }
    val repository = PersonalLearningRepository(applicationContext)
    return try {
      val securityManager = PersonalLearningSecurityManager.getInstance(applicationContext)
      val autoBackupManager =
        PersonalLearningAutoBackupManager(
          context = applicationContext,
          repository = repository,
          securityManager = securityManager,
          scheduleWorkManagerOnFailure = false,
        )
      val outcome = autoBackupManager.recoverAndSyncIfNeeded()
      when {
        outcome == null -> Result.success()
        outcome.status == BackupOperationStatus.SUCCESS -> Result.success()
        autoBackupManager.state.value.status == AutoBackupStatus.ERROR_PERMISSION_REVOKED ->
          Result.failure()
        else -> Result.retry()
      }
    } catch (_: Exception) {
      Result.retry()
    } finally {
      runCatching { repository.close() }
    }
  }
}
