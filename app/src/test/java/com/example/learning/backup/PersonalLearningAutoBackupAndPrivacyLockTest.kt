package com.example.learning.backup

import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.language.LanguageManager
import com.example.learning.engine.LearningOperationStatus
import com.example.learning.engine.LearningQualificationPolicy
import com.example.learning.engine.OfflineLearningEngine
import com.example.learning.engine.PersonalLearningConsentStore
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.storage.EncryptedOpenHelperFactoryProvider
import com.example.learning.storage.KeyWrappingCipher
import com.example.learning.storage.LearningKeyManager
import com.example.learning.storage.LearningStorageException
import com.example.learning.storage.PersonalLearningRepository
import com.example.learning.storage.WrappedKeyBlob
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.PersonalLearningDashboardScreen
import com.example.settings.SettingsViewModel
import com.example.suggestion.SmartSuggestionEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive automated Robolectric test suite for ComposeSwift Keyboard v2.0.5 — Two Critical Fixes:
 * - Issue 1: One-Time Setup + Continuous Automatic Encrypted Backup (Tests 1–15)
 * - Issue 2: Personal Learning Privacy Lock / Password-Protected Dashboard (Tests 16–25)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonalLearningAutoBackupAndPrivacyLockTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  private lateinit var context: Context
  private lateinit var tempTestRoot: File
  private lateinit var backupFolderDir: File
  private lateinit var sharedDbKeyWrapper: TestAesGcmKeyWrapper
  private lateinit var sharedAutoBackupKeyWrapper: TestAesGcmKeyWrapper
  private lateinit var testIoDispatcher: ExecutorCoroutineDispatcher

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    testIoDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    DirectBootGuard.resetForTesting()
    DirectBootGuard.unlockCheckOverride = { true }
    PersonalLearningConsentStore.resetSingletonForTests()
    PersonalLearningSecurityManager.clearInstancesForTesting()
    SmartSuggestionEngine.clearCache()
    context
      .getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()

    tempTestRoot = File(context.noBackupFilesDir, "auto_backup_privacy_test_${UUID.randomUUID()}")
    tempTestRoot.mkdirs()
    backupFolderDir = File(tempTestRoot, "selected_backup_folder")
    backupFolderDir.mkdirs()

    sharedDbKeyWrapper = TestAesGcmKeyWrapper()
    sharedAutoBackupKeyWrapper = TestAesGcmKeyWrapper()
    cleanVaultDirectory()
  }

  @After
  fun tearDown() {
    DirectBootGuard.resetForTesting()
    PersonalLearningConsentStore.resetSingletonForTests()
    PersonalLearningSecurityManager.clearInstancesForTesting()
    SmartSuggestionEngine.clearCache()
    context
      .getSharedPreferences(PersonalLearningConsentStore.DEFAULT_PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    cleanVaultDirectory()
    tempTestRoot.deleteRecursively()
    testIoDispatcher.close()
  }

  private fun cleanVaultDirectory() {
    val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
    if (vaultDir.exists()) {
      vaultDir.deleteRecursively()
    }
  }

  private fun normalEditorInfo(): EditorInfo =
    EditorInfo().apply {
      inputType = InputType.TYPE_CLASS_TEXT
      packageName = "com.example.chat"
      fieldId = 7001
    }

  private data class TestLearningHarness(
    val engine: OfflineLearningEngine,
    val repository: PersonalLearningRepository,
    val securityManager: PersonalLearningSecurityManager,
    val autoBackupManager: PersonalLearningAutoBackupManager,
    val consentStore: PersonalLearningConsentStore,
    val dbFile: File,
    val clockMs: AtomicLong,
  ) {
    suspend fun close() {
      engine.close()
    }
  }

  private fun createHarness(
    dbName: String = "auto_backup_learning.db",
    initialClockMs: Long = 1_715_000_000_000L,
    qualificationPolicy: LearningQualificationPolicy = LearningQualificationPolicy.DEFAULT,
    debounceDelayMs: Long = 0L,
    retryDelayMs: Long = 0L,
    targetStorage: AutoBackupTargetStorage = SafAndFileAutoBackupTargetStorage(context),
    inactivityTimeoutMs: Long = PersonalLearningSecurityManager.DEFAULT_INACTIVITY_TIMEOUT_MS,
  ): TestLearningHarness {
    val clockRef = AtomicLong(initialClockMs)
    val dbFile = File(tempTestRoot, dbName)
    val keyManager = LearningKeyManager(keyWrapper = sharedDbKeyWrapper)
    val repo =
      PersonalLearningRepository(
        context = context,
        keyManager = keyManager,
        factoryProvider = TestEncryptedDbFactoryProvider(tempTestRoot),
        databaseFileOverride = dbFile,
        ioDispatcher = testIoDispatcher,
      )
    val consentStore = PersonalLearningConsentStore(context)
    consentStore.setLearningEnabled(true)

    val securityManager =
      PersonalLearningSecurityManager(
        context = context,
        keyWrapper = sharedAutoBackupKeyWrapper,
        clock = { clockRef.get() },
        inactivityTimeoutMs = inactivityTimeoutMs,
        pbkdf2Iterations = PersonalLearningBackupCrypto.MIN_PBKDF2_ITERATIONS,
      )
    val autoBackupManager =
      PersonalLearningAutoBackupManager(
        context = context,
        repository = repo,
        securityManager = securityManager,
        targetStorage = targetStorage,
        ioDispatcher = testIoDispatcher,
        clock = { clockRef.get() },
        debounceDelayMs = debounceDelayMs,
        retryDelayMs = retryDelayMs,
        scheduleWorkManagerOnFailure = false,
      )
    val engine =
      OfflineLearningEngine(
        context = context,
        repository = repo,
        consentStore = consentStore,
        ioDispatcher = testIoDispatcher,
        clock = { clockRef.get() },
        qualificationPolicy = qualificationPolicy,
        securityManager = securityManager,
        autoBackupManager = autoBackupManager,
      )
    return TestLearningHarness(
      engine = engine,
      repository = repo,
      securityManager = securityManager,
      autoBackupManager = autoBackupManager,
      consentStore = consentStore,
      dbFile = dbFile,
      clockMs = clockRef,
    )
  }

  private suspend fun qualifyWordAcrossSessions(
    harness: TestLearningHarness,
    languageId: String,
    word: String,
  ) {
    val editor = normalEditorInfo()
    val policy = harness.engine.qualificationPolicy
    for (useIdx in 1..policy.minWordUses) {
      val outcome =
        harness.engine.recordCommittedWord(
          languageId = languageId,
          rawWord = word,
          editorInfo = editor,
          timestampMs = harness.clockMs.get(),
          explicitSessionId = useIdx.toLong(),
        )
      if (useIdx < policy.minWordUses) {
        assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, outcome.status)
      } else {
        assertEquals(LearningOperationStatus.LEARNED, outcome.status)
      }
      harness.clockMs.addAndGet(60_000L)
    }
  }

  private suspend fun qualifyPhraseAcrossSessions(
    harness: TestLearningHarness,
    languageId: String,
    words: List<String>,
  ) {
    val editor = normalEditorInfo()
    val policy = harness.engine.qualificationPolicy
    for (useIdx in 1..policy.minPhraseUses) {
      val outcome =
        harness.engine.recordWordSequence(
          languageId = languageId,
          recentCommittedWords = words,
          editorInfo = editor,
          timestampMs = harness.clockMs.get(),
          explicitSessionId = (100 + useIdx).toLong(),
        )
      if (useIdx < policy.minPhraseUses) {
        assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, outcome.status)
      } else {
        assertEquals(LearningOperationStatus.LEARNED, outcome.status)
      }
      harness.clockMs.addAndGet(60_000L)
    }
  }

  // =========================================================================
  // PART 1: AUTOMATIC ENCRYPTED BACKUP TESTS (15 TESTS)
  // =========================================================================

  @Test
  fun test01_firstTimeSetupCreatesSingleEncryptedBackupFile() =
    runBlocking {
      val harness = createHarness()
      val password = "AutoBackupPassword123!"

      val setupRes =
        harness.engine.setupOneTimeAutomaticBackup(
          folderUri = Uri.fromFile(backupFolderDir),
          password = password.toCharArray(),
          confirmPassword = password.toCharArray(),
        )

      assertEquals(BackupOperationStatus.SUCCESS, setupRes.status)
      assertTrue(harness.autoBackupManager.state.value.isConfigured)
      assertEquals(AutoBackupStatus.IDLE_SYNCED, harness.autoBackupManager.state.value.status)

      val filesInFolder = backupFolderDir.listFiles()?.filter { it.isFile }.orEmpty()
      assertEquals("Exactly one backup file must be created in the selected folder", 1, filesInFolder.size)
      val backupFile = filesInFolder.first()
      assertEquals(AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME, backupFile.name)
      assertTrue(PersonalLearningBackupCrypto.hasValidMagicHeader(backupFile.readBytes()))

      harness.close()
    }

  @Test
  fun test02_newlyQualifiedLearnedWordUpdatesBackupAutomatically() =
    runBlocking {
      val harness = createHarness()
      val password = "WordAutoUpdatePass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "stellarflow")
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(1, decrypted.words.size)
      assertEquals("stellarflow", decrypted.words.first().normalizedWord)

      harness.close()
    }

  @Test
  fun test03_newlyQualifiedLearnedPhraseUpdatesBackupAutomatically() =
    runBlocking {
      val harness = createHarness()
      val password = "PhraseAutoUpdatePass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("good", "morning"))
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(1, decrypted.phrases.size)
      assertEquals("good morning", decrypted.phrases.first().normalizedPhrase)

      harness.close()
    }

  @Test
  fun test04_newlyApprovedCorrectionUpdatesBackupAutomatically() =
    runBlocking {
      val harness = createHarness()
      val password = "CorrectionAutoUpdatePass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      val editor = normalEditorInfo()
      // 1st approval is not yet approved (threshold = 2)
      harness.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "tht", "that", editor)
      val countAfterFirst = harness.autoBackupManager.getCompletedBackupCountForTesting()
      assertEquals("First unapproved correction must not trigger backup beyond initial setup", 1, countAfterFirst)

      // 2nd approval qualifies the correction as approved -> automatically updates backup
      harness.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "tht", "that", editor)
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(1, decrypted.corrections.size)
      assertEquals("tht", decrypted.corrections.first().originalToken)
      assertEquals("that", decrypted.corrections.first().correctedToken)

      harness.close()
    }

  @Test
  fun test05_learningCandidatesDoNotTriggerBackup() =
    runBlocking {
      val harness = createHarness()
      val password = "CandidateExclusionPass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )
      val initialBackupCount = harness.autoBackupManager.getCompletedBackupCountForTesting()
      assertEquals(1, initialBackupCount)

      val editor = normalEditorInfo()
      // Observe 5 one-time candidate words and 2 one-time candidate phrases (Stage A only)
      val oneTimeWords = listOf("ephemeralone", "ephemeraltwo", "ephemeralthree", "ephemeralfour", "ephemeralfive")
      for ((idx, word) in oneTimeWords.withIndex()) {
        val out =
          harness.engine.recordCommittedWord(
            languageId = LanguageManager.ID_ENGLISH,
            rawWord = word,
            editorInfo = editor,
            explicitSessionId = (idx + 1).toLong(),
          )
        assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, out.status)
      }
      val phraseOut =
        harness.engine.recordWordSequence(
          languageId = LanguageManager.ID_ENGLISH,
          recentCommittedWords = listOf("temporary", "observation"),
          editorInfo = editor,
          explicitSessionId = 10L,
        )
      assertEquals(LearningOperationStatus.OBSERVED_CANDIDATE, phraseOut.status)

      assertEquals(
        "Temporary Stage A learning candidates must NEVER trigger automatic backup",
        initialBackupCount,
        harness.autoBackupManager.getCompletedBackupCountForTesting(),
      )

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertTrue("Backup must contain zero temporary candidate words", decrypted.words.isEmpty())
      assertTrue("Backup must contain zero temporary candidate phrases", decrypted.phrases.isEmpty())

      harness.close()
    }

  @Test
  fun test06_sameBackupFileIsUpdatedInsteadOfCreatingDuplicateFiles() =
    runBlocking {
      val harness = createHarness()
      val password = "SingleFileUpdatePass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "alphaquantum")
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "betaquantum")
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "gammaquantum")
      harness.engine.flushPendingAutomaticBackupNow()

      val filesInFolder = backupFolderDir.listFiles()?.filter { it.isFile }.orEmpty()
      assertEquals("Must update the SAME single backup file without creating duplicate files", 1, filesInFolder.size)
      assertEquals(AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME, filesInFolder.first().name)

      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = filesInFolder.first().readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(3, decrypted.words.size)

      harness.close()
    }

  @Test
  fun test07_rapidLearningEventsAreDebouncedAndSerialized() =
    runBlocking {
      val harness = createHarness(debounceDelayMs = 250L)
      val password = "DebounceSerializePass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )
      assertEquals(1, harness.autoBackupManager.getCompletedBackupCountForTesting())

      // Qualify 4 distinct words rapidly within the 250ms debounce window
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "rapidwordone")
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "rapidwordtwo")
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "rapidwordthree")
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "rapidwordfour")

      // Wait for debounce window to elapse or flush
      delay(320L)
      harness.engine.flushPendingAutomaticBackupNow()

      // 1 initial setup backup + 1 coalesced debounced backup = 2 total writes (not 5!)
      val totalWrites = harness.autoBackupManager.getCompletedBackupCountForTesting()
      assertEquals("Rapid Stage B mutations must coalesce into a single debounced backup update", 2, totalWrites)

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(4, decrypted.words.size)

      harness.close()
    }

  @Test
  fun test08_failedBackupDoesNotCorruptPreviousValidBackup() =
    runBlocking {
      val simulateMidWriteFailure = AtomicBoolean(false)
      val delegateStorage = SafAndFileAutoBackupTargetStorage(context)

      val faultInjectingStorage =
        object : AutoBackupTargetStorage by delegateStorage {
          override fun writeBackupBytesToTarget(
            folderUri: Uri,
            documentUri: Uri,
            fileName: String,
            encryptedBytes: ByteArray,
          ) {
            if (simulateMidWriteFailure.get()) {
              // Simulate a crash/partial write that corrupts the destination file mid-stream, then throws
              val targetFile = File(requireNotNull(documentUri.path))
              targetFile.writeBytes("CORRUPTED_HALF_WRITTEN_BYTES".toByteArray())
              simulateMidWriteFailure.set(false) // Allow rollback write to succeed
              throw IOException("Simulated power loss / storage full mid-write")
            }
            delegateStorage.writeBackupBytesToTarget(folderUri, documentUri, fileName, encryptedBytes)
          }
        }

      val harness = createHarness(targetStorage = faultInjectingStorage)
      val password = "CrashSafeRollbackPass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      // Qualify first word and confirm valid backup v1
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "safewordone")
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val validV1Bytes = backupFile.readBytes()
      assertTrue(PersonalLearningBackupCrypto.hasValidMagicHeader(validV1Bytes))

      // Now enable mid-write failure and qualify second word
      simulateMidWriteFailure.set(true)
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "safewordtwo")
      harness.engine.flushPendingAutomaticBackupNow()

      // Even though the write failed mid-stream and wrote corrupted bytes, the crash-safe rollback
      // must immediately restore validV1Bytes so the user's backup file is NEVER left corrupted!
      val bytesAfterFailedUpdate = backupFile.readBytes()
      assertTrue(
        "Backup file must remain a valid encrypted container after failed mid-stream write",
        PersonalLearningBackupCrypto.hasValidMagicHeader(bytesAfterFailedUpdate),
      )
      val decryptedAfterFailure =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = bytesAfterFailedUpdate,
          password = password.toCharArray(),
        )
      assertEquals(1, decryptedAfterFailure.words.size)
      assertEquals("safewordone", decryptedAfterFailure.words.first().normalizedWord)

      harness.close()
    }

  @Test
  fun test09_interruptedWriteOrRestartRecoversSafely() =
    runBlocking {
      val harness1 = createHarness(dbName = "restart_recovery.db", debounceDelayMs = 60_000L)
      val password = "RestartRecoveryPass!"
      harness1.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      // Qualify a new word while debounce is long (simulating app killed before debounced backup wrote)
      qualifyWordAcrossSessions(harness1, LanguageManager.ID_ENGLISH, "persistedacrossreboot")
      // Also leave an interrupted staging .tmp file and corrupt target file to simulate hard OS crash
      harness1.autoBackupManager.stagingTempFile().writeBytes("INTERRUPTED_TMP_STAGING".toByteArray())
      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      backupFile.writeBytes("TRUNCATED_BY_OS_CRASH".toByteArray())
      assertTrue(harness1.autoBackupManager.state.value.hasPendingSync)
      harness1.close()

      // Simulate app restart / device reboot: new engine instance with same DB and Keystore keys
      val harness2 = createHarness(dbName = "restart_recovery.db", debounceDelayMs = 0L)
      val recoveryOutcome = harness2.engine.recoverPendingAutomaticBackupIfNeeded()

      assertNotNull("Pending automatic backup must execute on restart recovery", recoveryOutcome)
      assertEquals(BackupOperationStatus.SUCCESS, recoveryOutcome!!.status)
      assertFalse("Interrupted staging .tmp file must be cleaned up", harness2.autoBackupManager.stagingTempFile().exists())

      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertEquals(1, decrypted.words.size)
      assertEquals("persistedacrossreboot", decrypted.words.first().normalizedWord)

      harness2.close()
    }

  @Test
  fun test10_revokedSafPermissionIsDetectedAndHandledGracefully() =
    runBlocking {
      val permissionRevoked = AtomicBoolean(false)
      val delegateStorage = SafAndFileAutoBackupTargetStorage(context)
      val permissionAwareStorage =
        object : AutoBackupTargetStorage by delegateStorage {
          override fun verifyAccessPermission(folderUri: Uri, documentUri: Uri) {
            if (permissionRevoked.get()) {
              throw SecurityException("Simulated SAF persistable URI permission revoked by user")
            }
            delegateStorage.verifyAccessPermission(folderUri, documentUri)
          }
        }

      val harness = createHarness(targetStorage = permissionAwareStorage)
      val password = "SafRevokePass123!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      // Revoke SAF permission, then qualify a new word
      permissionRevoked.set(true)
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "postrevokeword")
      harness.engine.flushPendingAutomaticBackupNow()

      val abState = harness.autoBackupManager.state.value
      assertEquals(AutoBackupStatus.ERROR_PERMISSION_REVOKED, abState.status)
      assertNotNull(abState.lastErrorMessage)
      assertTrue(abState.hasPendingSync)

      // Typing & SQLCipher storage still succeeded without crashing!
      val storedWords = harness.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH)
      assertEquals(1, storedWords.size)
      assertEquals("postrevokeword", storedWords.first().normalizedWord)

      harness.close()
    }

  @Test
  fun test11_backupRemainsEncryptedAndCannotBeReadAsPlaintext() =
    runBlocking {
      val harness = createHarness()
      val password = "CiphertextCheckPass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "supersecretvocabword")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("confidential", "phrase"))
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val rawBytes = backupFile.readBytes()
      val rawUtf8 = String(rawBytes, Charsets.UTF_8)

      assertTrue(PersonalLearningBackupCrypto.hasValidMagicHeader(rawBytes))
      assertFalse("Encrypted backup file must not expose plaintext word", rawUtf8.contains("supersecretvocabword"))
      assertFalse("Encrypted backup file must not expose plaintext phrase", rawUtf8.contains("confidential phrase"))
      assertFalse("Encrypted backup file must not expose plaintext password", rawUtf8.contains(password))

      harness.close()
    }

  @Test
  fun test12_wrongPasswordFailsDecryption() =
    runBlocking {
      val harness = createHarness()
      val password = "TrueBackupPassword123!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "verifiedlexicon")
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val importRes =
        harness.engine.importEncryptedBackup(
          encryptedBytes = backupFile.readBytes(),
          password = "WrongBackupPassword999!".toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertEquals(BackupOperationStatus.INVALID_PASSWORD, importRes.status)
      assertFalse(importRes.isSuccess)

      harness.close()
    }

  @Test
  fun test13_correctPasswordRestoresLatestAutomaticBackup() =
    runBlocking {
      val harness1 = createHarness(dbName = "device_a.db")
      val password = "CrossDeviceSharedPass!"
      harness1.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyWordAcrossSessions(harness1, LanguageManager.ID_ENGLISH, "crossdeviceword")
      qualifyPhraseAcrossSessions(harness1, LanguageManager.ID_ENGLISH, listOf("seamless", "restore"))
      val editor = normalEditorInfo()
      repeat(2) {
        harness1.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "smlss", "seamless", editor)
      }
      harness1.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val autoBackupBytes = backupFile.readBytes()
      harness1.close()

      // Restore onto a brand-new device/engine using ONLY the original password
      val harness2 = createHarness(dbName = "device_b.db")
      val restoreRes =
        harness2.engine.importEncryptedBackup(
          encryptedBytes = autoBackupBytes,
          password = password.toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertTrue("Cross-device restore with original password must succeed", restoreRes.isSuccess)
      assertEquals(2, restoreRes.importedWords) // crossdeviceword + seamless (from approved correction)
      assertEquals(1, restoreRes.importedPhrases)
      assertEquals(1, restoreRes.importedCorrections)

      harness2.close()
    }

  @Test
  fun test14_mergeAndReplaceRestoreModesContinueWorking() =
    runBlocking {
      val harnessSource = createHarness(dbName = "source_backup.db")
      val password = "MergeReplaceAutoPass!"
      harnessSource.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )
      qualifyWordAcrossSessions(harnessSource, LanguageManager.ID_ENGLISH, "frombackupword")
      harnessSource.engine.flushPendingAutomaticBackupNow()
      val backupBytes = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME).readBytes()
      harnessSource.close()

      val harnessTarget = createHarness(dbName = "target_restore.db")
      qualifyWordAcrossSessions(harnessTarget, LanguageManager.ID_ENGLISH, "localexistingword")

      // 1. MERGE mode keeps "localexistingword" and adds "frombackupword"
      val mergeRes =
        harnessTarget.engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = password.toCharArray(),
          mode = BackupImportMode.MERGE,
        )
      assertTrue(mergeRes.isSuccess)
      val mergedWords = harnessTarget.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH)
      assertEquals(2, mergedWords.size)

      // 2. REPLACE mode replaces all data with strictly the backup contents ("frombackupword" only)
      val replaceRes =
        harnessTarget.engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = password.toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertTrue(replaceRes.isSuccess)
      val replacedWords = harnessTarget.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH)
      assertEquals(1, replacedWords.size)
      assertEquals("frombackupword", replacedWords.first().normalizedWord)

      harnessTarget.close()
    }

  @Test
  fun test15_multilingualLearnedDataRemainsPreservedInAutomaticBackup() =
    runBlocking {
      val harness1 = createHarness(dbName = "multilang_auto_source.db")
      val password = "MultiLangAutoPass123!"
      harness1.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )

      qualifyWordAcrossSessions(harness1, LanguageManager.ID_ENGLISH, "architecture")
      qualifyWordAcrossSessions(harness1, LanguageManager.ID_BANGLA_PROBHAT, "স্বাগতম")
      qualifyWordAcrossSessions(harness1, LanguageManager.ID_BANGLISH, "bhalobasha")
      qualifyWordAcrossSessions(harness1, LanguageManager.ID_HINDI_HINGLISH, "namaskar")
      harness1.engine.flushPendingAutomaticBackupNow()

      val backupBytes = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME).readBytes()
      harness1.close()

      val harness2 = createHarness(dbName = "multilang_auto_target.db")
      val restoreRes =
        harness2.engine.importEncryptedBackup(
          encryptedBytes = backupBytes,
          password = password.toCharArray(),
          mode = BackupImportMode.REPLACE,
        )
      assertTrue(restoreRes.isSuccess)
      assertEquals(
        "architecture",
        harness2.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH).first().normalizedWord,
      )
      assertEquals(
        "স্বাগতম",
        harness2.engine.getManagedLearnedWords(LanguageManager.ID_BANGLA_PROBHAT).first().normalizedWord,
      )
      assertEquals(
        "bhalobasha",
        harness2.engine.getManagedLearnedWords(LanguageManager.ID_BANGLISH).first().normalizedWord,
      )
      assertEquals(
        "namaskar",
        harness2.engine.getManagedLearnedWords(LanguageManager.ID_HINDI_HINGLISH).first().normalizedWord,
      )

      harness2.close()
    }

  // =========================================================================
  // PART 2: PERSONAL LEARNING PRIVACY LOCK TESTS (10 TESTS)
  // =========================================================================

  @Test
  fun test16_openingPersonalLearningDashboardRequiresPassword() =
    runBlocking {
      val harness = createHarness()
      harness.securityManager.configureSharedPassword(
        newPassword = "DashboardLockPass!".toCharArray(),
        unlockSessionOnSuccess = false,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "protectedword")

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      composeTestRule.setContent {
        PersonalLearningDashboardScreen(viewModel = viewModel)
      }
      composeTestRule.waitForIdle()

      assertFalse("Dashboard must start locked", viewModel.personalLearningDashboardState.value.isUnlocked)
      composeTestRule.onNodeWithTag("card_personal_learning_privacy_lock").assertIsDisplayed()
      composeTestRule.onNodeWithTag("input_dashboard_unlock_password").assertIsDisplayed()
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsDisplayed()

      harness.close()
    }

  @Test
  fun test17_learnedWordsPhrasesCorrectionsAndStatsAreHiddenWhileLocked() =
    runBlocking {
      val harness = createHarness()
      harness.securityManager.configureSharedPassword(
        newPassword = "HiddenWhileLockedPass!".toCharArray(),
        unlockSessionOnSuccess = false,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "secretvocabulary")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("private", "phrase"))
      val editor = normalEditorInfo()
      repeat(2) {
        harness.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "prvt", "private", editor)
      }

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )
      viewModel.refreshPersonalLearningDashboard()
      viewModel.awaitPendingDashboardOperationsForTests()

      val lockedState = viewModel.personalLearningDashboardState.value
      assertFalse(lockedState.isUnlocked)
      assertEquals("Total words must be 0 in UI state while locked", 0, lockedState.overview.totalWords)
      assertEquals("Total phrases must be 0 in UI state while locked", 0, lockedState.overview.totalPhrases)
      assertEquals("Total corrections must be 0 in UI state while locked", 0, lockedState.overview.totalApprovedCorrections)
      assertTrue("Language stats must be empty while locked", lockedState.overview.statsByLanguage.isEmpty())
      assertTrue("Words list must be empty while locked", lockedState.words.isEmpty())
      assertTrue("Phrases list must be empty while locked", lockedState.phrases.isEmpty())
      assertTrue("Corrections list must be empty while locked", lockedState.corrections.isEmpty())

      composeTestRule.setContent {
        PersonalLearningDashboardScreen(viewModel = viewModel)
      }
      composeTestRule.waitForIdle()

      // Verify none of the dashboard data or action cards are rendered in the Compose tree while locked
      assertEquals(0, composeTestRule.onAllNodesWithTag("card_personal_learning_overview").fetchSemanticsNodes().size)
      assertEquals(0, composeTestRule.onAllNodesWithTag("card_personal_learning_explorer").fetchSemanticsNodes().size)
      assertEquals(0, composeTestRule.onAllNodesWithTag("card_personal_learning_backup_restore").fetchSemanticsNodes().size)
      assertEquals(0, composeTestRule.onAllNodesWithTag("card_personal_learning_danger_zone").fetchSemanticsNodes().size)

      harness.close()
    }

  @Test
  fun test18_correctPasswordUnlocksDashboard() =
    runBlocking {
      val harness = createHarness()
      val password = "CorrectUnlockPassword!"
      harness.securityManager.configureSharedPassword(
        newPassword = password.toCharArray(),
        unlockSessionOnSuccess = false,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "unlockedword")

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      composeTestRule.setContent {
        PersonalLearningDashboardScreen(viewModel = viewModel)
      }
      composeTestRule.waitForIdle()

      composeTestRule.onNodeWithTag("input_dashboard_unlock_password").performTextInput(password)
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").performClick()
      composeTestRule.waitForIdle()
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()

      val unlockedState = viewModel.personalLearningDashboardState.value
      assertTrue("Dashboard must be unlocked after entering correct password", unlockedState.isUnlocked)
      assertEquals(1, unlockedState.overview.totalWords)
      assertEquals("unlockedword", unlockedState.words.first().normalizedWord)
      composeTestRule.onNodeWithTag("card_personal_learning_overview").assertIsDisplayed()

      harness.close()
    }

  @Test
  fun test19_wrongPasswordDeniesAccess() =
    runBlocking {
      val harness = createHarness()
      harness.securityManager.configureSharedPassword(
        newPassword = "RealDashboardPass!".toCharArray(),
        unlockSessionOnSuccess = false,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "guardedword")

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      val outcomeRef = AtomicReference<DashboardAuthOutcome?>()
      val wrongPwdBuffer = "WrongPasswordAttempt!".toCharArray()
      viewModel.unlockPersonalLearningDashboard(wrongPwdBuffer) { outcome ->
        outcomeRef.set(outcome)
      }
      viewModel.awaitPendingDashboardOperationsForTests()

      val outcome = outcomeRef.get()
      assertNotNull(outcome)
      assertEquals(DashboardAuthResult.INVALID_PASSWORD, outcome!!.result)
      assertFalse(outcome.isSuccess)
      assertTrue("Wrong password CharArray buffer must be cleared", wrongPwdBuffer.all { it == '\u0000' })
      assertFalse(viewModel.personalLearningDashboardState.value.isUnlocked)
      assertTrue(viewModel.personalLearningDashboardState.value.words.isEmpty())

      harness.close()
    }

  @Test
  fun test20_repeatedWrongPasswordAttemptsTriggerRateLimit() =
    runBlocking {
      val harness = createHarness()
      val correctPassword = "RateLimitTargetPass!"
      harness.securityManager.configureSharedPassword(
        newPassword = correctPassword.toCharArray(),
        unlockSessionOnSuccess = false,
      )

      // Attempt 1 (wrong) -> INVALID_PASSWORD
      val res1 = harness.securityManager.unlockDashboard("WrongAttempt1".toCharArray())
      assertEquals(DashboardAuthResult.INVALID_PASSWORD, res1.result)
      assertEquals(1, res1.failedAttempts)

      // Attempt 2 (wrong) -> INVALID_PASSWORD
      val res2 = harness.securityManager.unlockDashboard("WrongAttempt2".toCharArray())
      assertEquals(DashboardAuthResult.INVALID_PASSWORD, res2.result)
      assertEquals(2, res2.failedAttempts)

      // Attempt 3 (wrong) -> RATE_LIMITED (30 seconds lockout)
      val res3 = harness.securityManager.unlockDashboard("WrongAttempt3".toCharArray())
      assertEquals(DashboardAuthResult.RATE_LIMITED, res3.result)
      assertEquals(3, res3.failedAttempts)
      assertTrue("Remaining lockout must be positive", res3.remainingLockoutMs > 0L)

      // Even the CORRECT password must be rejected while rate-limited!
      val blockedCorrect = harness.securityManager.unlockDashboard(correctPassword.toCharArray())
      assertEquals(DashboardAuthResult.RATE_LIMITED, blockedCorrect.result)
      assertFalse(harness.securityManager.isDashboardUnlocked())

      // Advance clock past the 30-second lockout cooldown
      harness.clockMs.addAndGet(PersonalLearningSecurityManager.BASE_LOCKOUT_DURATION_MS + 1_000L)

      // Now the correct password succeeds and resets failedAttempts to 0
      val unlockedAfterCooldown = harness.securityManager.unlockDashboard(correctPassword.toCharArray())
      assertEquals(DashboardAuthResult.SUCCESS, unlockedAfterCooldown.result)
      assertEquals(0, unlockedAfterCooldown.failedAttempts)
      assertTrue(harness.securityManager.isDashboardUnlocked())

      harness.close()
    }

  @Test
  fun test21_leavingDashboardLocksItAgain() =
    runBlocking {
      val harness = createHarness()
      val password = "AutoLockOnLeavePass!"
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "autolockword")
      harness.securityManager.configureSharedPassword(
        newPassword = password.toCharArray(),
        unlockSessionOnSuccess = true,
      )

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      var showDashboard by mutableStateOf(true)
      composeTestRule.setContent {
        if (showDashboard) {
          PersonalLearningDashboardScreen(viewModel = viewModel)
        }
      }
      composeTestRule.waitForIdle()
      viewModel.awaitPendingDashboardOperationsForTests()
      assertTrue("Dashboard is initially unlocked", viewModel.personalLearningDashboardState.value.isUnlocked)
      assertEquals(1, viewModel.personalLearningDashboardState.value.words.size)

      // Simulate user leaving the Personal Learning Dashboard screen
      showDashboard = false
      composeTestRule.waitForIdle()

      assertFalse(
        "Leaving the Personal Learning Dashboard must immediately lock the session",
        viewModel.personalLearningDashboardState.value.isUnlocked,
      )
      assertTrue(
        "Words must be wiped from UI state when dashboard locks on exit",
        viewModel.personalLearningDashboardState.value.words.isEmpty(),
      )

      harness.close()
    }

  @Test
  fun test22_timeoutLocksDashboardAutomatically() =
    runBlocking {
      val timeoutMs = 120_000L // 2 minutes
      val harness = createHarness(inactivityTimeoutMs = timeoutMs)
      val password = "InactivityTimeoutPass!"
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "timeoutword")
      harness.securityManager.configureSharedPassword(
        newPassword = password.toCharArray(),
        unlockSessionOnSuccess = true,
      )

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )
      viewModel.refreshPersonalLearningDashboard()
      viewModel.awaitPendingDashboardOperationsForTests()
      assertTrue(viewModel.personalLearningDashboardState.value.isUnlocked)

      // Advance clock past inactivity timeout
      harness.clockMs.addAndGet(timeoutMs + 5_000L)

      val stillUnlocked = viewModel.checkAndEnforceDashboardInactivityTimeout()
      assertFalse("Inactivity timeout must automatically lock the dashboard", stillUnlocked)
      assertFalse(viewModel.personalLearningDashboardState.value.isUnlocked)
      assertTrue(viewModel.personalLearningDashboardState.value.words.isEmpty())

      harness.close()
    }

  @Test
  fun test23_lockedDashboardPreventsDeleteClearExportImportActions() =
    runBlocking {
      val harness = createHarness()
      val password = "PreventActionsWhenLocked!"
      harness.securityManager.configureSharedPassword(
        newPassword = password.toCharArray(),
        unlockSessionOnSuccess = true,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "immutablewhilelocked")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("protected", "sequence"))
      val editor = normalEditorInfo()
      repeat(2) {
        harness.engine.recordApprovedCorrection(LanguageManager.ID_ENGLISH, "prtct", "protected", editor)
      }

      val wordId = harness.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH).first().id
      val phraseId = harness.engine.getManagedLearnedPhrases(LanguageManager.ID_ENGLISH).first().id
      val corrId = harness.engine.getManagedApprovedCorrections(LanguageManager.ID_ENGLISH).first().id

      val validBackupBytes = harness.engine.exportEncryptedBackup(password.toCharArray())

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      // Lock the dashboard!
      viewModel.lockPersonalLearningDashboard()
      assertFalse(viewModel.personalLearningDashboardState.value.isUnlocked)

      // Attempt delete word, delete phrase, remove correction, clear language, clear all while locked
      viewModel.forgetLearnedWord(wordId)
      viewModel.forgetLearnedPhrase(phraseId)
      viewModel.removeApprovedCorrection(corrId)
      viewModel.clearLanguagePersonalLearningData(LanguageManager.ID_ENGLISH)
      viewModel.clearAllPersonalLearningData()
      viewModel.awaitPendingDashboardOperationsForTests()

      // Verify none of the deletions executed
      assertEquals(2, harness.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH).size)
      assertEquals(1, harness.engine.getManagedLearnedPhrases(LanguageManager.ID_ENGLISH).size)
      assertEquals(1, harness.engine.getManagedApprovedCorrections(LanguageManager.ID_ENGLISH).size)

      // Attempt export while locked -> must be blocked
      val exportStream = ByteArrayOutputStream()
      val exportLatch = CountDownLatch(1)
      val exportResRef = AtomicReference<BackupExportResult?>()
      viewModel.exportPersonalLearningBackup(
        password = password.toCharArray(),
        outputStream = exportStream,
      ) { res ->
        exportResRef.set(res)
        exportLatch.countDown()
      }
      assertTrue(exportLatch.await(2, TimeUnit.SECONDS))
      assertEquals(BackupOperationStatus.INVALID_PASSWORD, exportResRef.get()!!.status)
      assertEquals("Locked export must write zero bytes", 0, exportStream.size())

      // Attempt import while locked -> must be blocked
      val importLatch = CountDownLatch(1)
      val importResRef = AtomicReference<BackupImportResult?>()
      viewModel.importPersonalLearningBackup(
        inputStream = ByteArrayInputStream(validBackupBytes),
        password = password.toCharArray(),
        mode = BackupImportMode.REPLACE,
      ) { res ->
        importResRef.set(res)
        importLatch.countDown()
      }
      assertTrue(importLatch.await(2, TimeUnit.SECONDS))
      assertEquals(BackupOperationStatus.INVALID_PASSWORD, importResRef.get()!!.status)

      harness.close()
    }

  @Test
  fun test24_normalKeyboardTypingAndLearningWorkWhileDashboardIsLocked() =
    runBlocking {
      val harness = createHarness()
      val password = "TypingWorksWhenLockedPass!"
      harness.engine.setupOneTimeAutomaticBackup(
        folderUri = Uri.fromFile(backupFolderDir),
        password = password.toCharArray(),
      )
      // Lock the dashboard immediately after one-time setup
      harness.securityManager.lockDashboard()
      assertFalse(harness.securityManager.isDashboardUnlocked())

      // Normal typing qualifies a new word and phrase while the dashboard is LOCKED
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "backgroundlearnedword")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("background", "typing"))
      harness.engine.flushPendingAutomaticBackupNow()

      // Verify personal suggestions work during typing while dashboard is locked
      val suggestionCtx =
        harness.engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "backgroundl",
          previousWords = emptyList(),
        )
      assertTrue(
        "Personal word completion must work normally while dashboard is locked",
        suggestionCtx.personalWordCompletions.any { it.normalizedWord == "backgroundlearnedword" },
      )

      val nextWordCtx =
        harness.engine.queryPersonalSuggestionContext(
          languageId = LanguageManager.ID_ENGLISH,
          activeToken = "",
          previousWords = listOf("background"),
        )
      assertTrue(
        "Contextual phrase prediction must work normally while dashboard is locked",
        nextWordCtx.contextualPhrasePredictions.any { it.nextWord == "typing" },
      )

      // And verify automatic background backup ALSO updated the encrypted backup file while locked!
      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = password.toCharArray(),
        )
      assertTrue(decrypted.words.any { it.normalizedWord == "backgroundlearnedword" })
      assertTrue(decrypted.phrases.any { it.normalizedPhrase == "background typing" })

      harness.close()
    }

  @Test
  fun test25_backupPasswordAndDashboardPasswordRemainUnifiedWithSeparatedKeys() =
    runBlocking {
      val harness = createHarness()
      val sharedPassword = "UnifiedSharedPassword2026!"

      // Configure via One-Time Automatic Backup setup
      val setupRes =
        harness.engine.setupOneTimeAutomaticBackup(
          folderUri = Uri.fromFile(backupFolderDir),
          password = sharedPassword.toCharArray(),
        )
      assertEquals(BackupOperationStatus.SUCCESS, setupRes.status)

      // 1. Verify authentication salt and backup KDF salt are cryptographically separated
      val salts = harness.securityManager.getSaltsForTesting()
      assertNotNull(salts)
      val (authSalt, backupKdfSalt) = salts!!
      assertFalse(
        "Authentication salt and backup encryption KDF salt must be distinct",
        authSalt.contentEquals(backupKdfSalt),
      )

      // 2. Verify plaintext password is NEVER stored in the security vault file
      val vaultBytes = harness.securityManager.securityVaultFile().readBytes()
      val vaultUtf8 = String(vaultBytes, Charsets.UTF_8)
      assertFalse("Security vault must never contain plaintext password", vaultUtf8.contains(sharedPassword))

      // 3. Lock dashboard and unlock using the SAME shared password
      harness.securityManager.lockDashboard()
      assertFalse(harness.securityManager.isDashboardUnlocked())
      val unlockRes = harness.securityManager.unlockDashboard(sharedPassword.toCharArray())
      assertTrue("Same password must unlock the Personal Learning Dashboard", unlockRes.isSuccess)
      assertTrue(harness.securityManager.isDashboardUnlocked())

      // 4. Qualify a word, let automatic backup update without password prompt, and decrypt using SAME password
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "unifiedkeyarchitecture")
      harness.engine.flushPendingAutomaticBackupNow()

      val backupFile = File(backupFolderDir, AutoBackupState.DEFAULT_AUTO_BACKUP_FILE_NAME)
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = backupFile.readBytes(),
          password = sharedPassword.toCharArray(),
        )
      assertEquals(1, decrypted.words.size)
      assertEquals("unifiedkeyarchitecture", decrypted.words.first().normalizedWord)

      harness.close()
    }

  // =========================================================================
  // PART 3: COMBINED SECURITY & BACKUP UX FIX TESTS (ISSUE 1 & ISSUE 2)
  // =========================================================================

  @Test
  fun test26_issue1_fixed30SecondCooldownCountdownResetsCounterAndRepeatsOnSubsequentThreeFailures() =
    runBlocking {
      val harness = createHarness()
      val correctPassword = "Fixed30SecCooldownPass!"
      harness.securityManager.configureSharedPassword(
        newPassword = correctPassword.toCharArray(),
        unlockSessionOnSuccess = false,
      )

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      composeTestRule.setContent {
        PersonalLearningDashboardScreen(viewModel = viewModel)
      }
      composeTestRule.waitForIdle()

      // 1st incorrect attempt -> NO cooldown (0 ms)
      viewModel.unlockPersonalLearningDashboard("WrongPass1".toCharArray())
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(1 to 0L, harness.securityManager.getAuthLockoutStatus())
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsEnabled()

      // 2nd incorrect attempt -> NO cooldown (0 ms)
      viewModel.unlockPersonalLearningDashboard("WrongPass2".toCharArray())
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(2 to 0L, harness.securityManager.getAuthLockoutStatus())
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsEnabled()

      // 3rd consecutive incorrect attempt -> FIXED 30-second cooldown (30,000 ms)
      viewModel.unlockPersonalLearningDashboard("WrongPass3".toCharArray())
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertEquals(3 to 30_000L, harness.securityManager.getAuthLockoutStatus())
      assertEquals(30_000L, viewModel.personalLearningDashboardState.value.remainingLockoutMs)

      // Unlock button and password input are disabled during cooldown and show 30s countdown
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsNotEnabled()
      composeTestRule.onNodeWithTag("input_dashboard_unlock_password").assertIsNotEnabled()
      composeTestRule
        .onNodeWithTag("text_dashboard_auth_error")
        .assertTextContains("Too many incorrect password attempts. Try again in 30 seconds.")

      // Advance clock 1 second -> 29 seconds remaining
      harness.clockMs.addAndGet(1_000L)
      assertEquals(29_000L, viewModel.refreshDashboardLockoutStatus())
      composeTestRule.waitForIdle()
      composeTestRule
        .onNodeWithTag("text_dashboard_auth_error")
        .assertTextContains("Too many incorrect password attempts. Try again in 29 seconds.")
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsNotEnabled()

      // Advance clock another 1 second -> 28 seconds remaining
      harness.clockMs.addAndGet(1_000L)
      assertEquals(28_000L, viewModel.refreshDashboardLockoutStatus())
      composeTestRule.waitForIdle()
      composeTestRule
        .onNodeWithTag("text_dashboard_auth_error")
        .assertTextContains("Too many incorrect password attempts. Try again in 28 seconds.")

      // Advance clock another 27 seconds -> 1 second remaining
      harness.clockMs.addAndGet(27_000L)
      assertEquals(1_000L, viewModel.refreshDashboardLockoutStatus())
      composeTestRule.waitForIdle()
      composeTestRule
        .onNodeWithTag("text_dashboard_auth_error")
        .assertTextContains("Too many incorrect password attempts. Try again in 1 seconds.")
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsNotEnabled()

      // Advance final 1 second -> countdown reaches 0, counter resets to 0, button re-enabled automatically!
      harness.clockMs.addAndGet(1_000L)
      assertEquals(0L, viewModel.refreshDashboardLockoutStatus())
      composeTestRule.waitForIdle()
      assertEquals(
        "Failed-attempt counter must reset to 0 when 30-second cooldown expires",
        0 to 0L,
        harness.securityManager.getAuthLockoutStatus(),
      )
      composeTestRule.onNodeWithTag("btn_unlock_personal_learning_dashboard").assertIsEnabled()
      composeTestRule.onNodeWithTag("input_dashboard_unlock_password").assertIsEnabled()

      // Subsequent set of 3 consecutive incorrect attempts:
      // Attempt 1 & 2 after cooldown expiry must NOT trigger immediate lockout
      val nextFail1 = harness.securityManager.unlockDashboard("SecondBatchWrong1".toCharArray())
      assertEquals(DashboardAuthResult.INVALID_PASSWORD, nextFail1.result)
      assertEquals(1, nextFail1.failedAttempts)
      assertEquals(0L, nextFail1.remainingLockoutMs)

      val nextFail2 = harness.securityManager.unlockDashboard("SecondBatchWrong2".toCharArray())
      assertEquals(DashboardAuthResult.INVALID_PASSWORD, nextFail2.result)
      assertEquals(2, nextFail2.failedAttempts)
      assertEquals(0L, nextFail2.remainingLockoutMs)

      // 3rd consecutive failure in the second batch triggers another fixed 30-second cooldown (never 60s/107s/210s!)
      val nextFail3 = harness.securityManager.unlockDashboard("SecondBatchWrong3".toCharArray())
      assertEquals(DashboardAuthResult.RATE_LIMITED, nextFail3.result)
      assertEquals(3, nextFail3.failedAttempts)
      assertEquals(
        "Subsequent 3 consecutive failures must trigger a fixed 30,000 ms cooldown, never exponential",
        30_000L,
        nextFail3.remainingLockoutMs,
      )

      // Advance 30 seconds past second cooldown and verify correct password unlocks normally
      harness.clockMs.addAndGet(30_000L)
      assertEquals(0L, viewModel.refreshDashboardLockoutStatus())
      viewModel.unlockPersonalLearningDashboard(correctPassword.toCharArray())
      viewModel.awaitPendingDashboardOperationsForTests()
      composeTestRule.waitForIdle()
      assertTrue(viewModel.personalLearningDashboardState.value.isUnlocked)

      harness.close()
    }

  @Test
  fun test27_issue2_manualExportFromUnlockedDashboardWorksWithoutSecondPasswordPrompt() =
    runBlocking {
      val harness = createHarness()
      val unifiedPassword = "UnifiedExportNoSecondPrompt!"
      harness.securityManager.configureSharedPassword(
        newPassword = unifiedPassword.toCharArray(),
        unlockSessionOnSuccess = false,
      )
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "sessionexportedword")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("zero", "friction"))

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      // 1. Unlock Dashboard ONCE using unified password
      viewModel.unlockPersonalLearningDashboard(unifiedPassword.toCharArray())
      viewModel.awaitPendingDashboardOperationsForTests()
      assertTrue(viewModel.personalLearningDashboardState.value.isUnlocked)
      assertTrue(harness.securityManager.hasUnlockedSessionBackupKeyInMemoryForTesting())

      // 2. Manual Export directly using the authenticated session key (NO password argument!)
      val exportOut = ByteArrayOutputStream()
      val exportLatch = CountDownLatch(1)
      val exportResRef = AtomicReference<BackupExportResult?>()
      viewModel.exportPersonalLearningBackupWithSessionKey(outputStream = exportOut) { res ->
        exportResRef.set(res)
        exportLatch.countDown()
      }
      assertTrue(exportLatch.await(2, TimeUnit.SECONDS))
      val exportRes = exportResRef.get()!!
      assertEquals(BackupOperationStatus.SUCCESS, exportRes.status)
      assertEquals(1, exportRes.totalWords)
      assertEquals(1, exportRes.totalPhrases)

      val exportedBytes = exportOut.toByteArray()
      assertTrue(PersonalLearningBackupCrypto.hasValidMagicHeader(exportedBytes))

      // 3. Verify exported backup decrypts with the unified password and rejects wrong password
      val decrypted =
        PersonalLearningBackupCrypto.decryptBackup(
          encryptedBytes = exportedBytes,
          password = unifiedPassword.toCharArray(),
        )
      assertEquals("sessionexportedword", decrypted.words.first().normalizedWord)
      assertEquals("zero friction", decrypted.phrases.first().normalizedPhrase)

      val wrongPwdInspect =
        runCatching {
          harness.engine.inspectEncryptedBackup(
            encryptedBytes = exportedBytes,
            password = "WrongAttemptPassword!".toCharArray(),
          )
        }
      assertTrue("Wrong password must fail inspection", wrongPwdInspect.isFailure)

      harness.close()
    }

  @Test
  fun test28_issue2_manualImportFromUnlockedDashboardWorksWithoutSecondPasswordPrompt() =
    runBlocking {
      val harness = createHarness()
      val unifiedPassword = "UnifiedImportNoSecondPrompt!"
      qualifyWordAcrossSessions(harness, LanguageManager.ID_ENGLISH, "restoredwithoutreprompt")
      qualifyPhraseAcrossSessions(harness, LanguageManager.ID_ENGLISH, listOf("smooth", "workflow"))
      harness.securityManager.configureSharedPassword(
        newPassword = unifiedPassword.toCharArray(),
        unlockSessionOnSuccess = true,
      )

      // Create an encrypted backup using the authenticated session key
      val backupBytes = harness.engine.exportEncryptedBackupWithSessionKey()

      // Clear local learning data while still unlocked
      harness.engine.clearAllPersonalData(wipeVaultFiles = false)
      assertEquals(0, harness.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH).size)

      val viewModel =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harness.consentStore,
          learningEngine = harness.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      // 1. Inspect backup using authenticated session key (NO password prompt!)
      val inspectLatch = CountDownLatch(1)
      val summaryRef = AtomicReference<Result<PersonalLearningBackupSummary>?>()
      viewModel.inspectBackupFileWithSessionKey(
        inputStream = ByteArrayInputStream(backupBytes),
      ) { res ->
        summaryRef.set(res)
        inspectLatch.countDown()
      }
      assertTrue(inspectLatch.await(2, TimeUnit.SECONDS))
      assertTrue(summaryRef.get()!!.isSuccess)
      val summary = summaryRef.get()!!.getOrThrow()
      assertEquals(1, summary.wordCount)
      assertEquals(1, summary.phraseCount)

      // 2. Import backup using authenticated session key (NO password prompt!)
      val importLatch = CountDownLatch(1)
      val importResRef = AtomicReference<BackupImportResult?>()
      viewModel.importPersonalLearningBackupWithSessionKey(
        inputStream = ByteArrayInputStream(backupBytes),
        mode = BackupImportMode.MERGE,
      ) { res ->
        importResRef.set(res)
        importLatch.countDown()
      }
      assertTrue(importLatch.await(2, TimeUnit.SECONDS))
      assertEquals(BackupOperationStatus.SUCCESS, importResRef.get()!!.status)
      assertEquals(
        "restoredwithoutreprompt",
        harness.engine.getManagedLearnedWords(LanguageManager.ID_ENGLISH).first().normalizedWord,
      )

      harness.close()
    }

  @Test
  fun test29_issue2_newDeviceFirstTimeRestoreWorksWithSinglePasswordEntryAndEstablishesUnifiedPassword() =
    runBlocking {
      // Device A: create an encrypted backup with user's unified password
      val harnessA = createHarness(dbName = "device_a_first_time.db")
      val backupPassword = "SingleEntryNewDevicePass!"
      qualifyWordAcrossSessions(harnessA, LanguageManager.ID_ENGLISH, "migratedlexicon")
      qualifyPhraseAcrossSessions(harnessA, LanguageManager.ID_ENGLISH, listOf("new", "phone"))
      harnessA.securityManager.configureSharedPassword(
        newPassword = backupPassword.toCharArray(),
        unlockSessionOnSuccess = true,
      )
      val backupBytes = harnessA.engine.exportEncryptedBackupWithSessionKey()
      harnessA.close()

      // Device B: brand-new install with NO password configured yet
      PersonalLearningSecurityManager.clearInstancesForTesting()
      cleanVaultDirectory()
      val harnessB = createHarness(dbName = "device_b_fresh_install.db")
      assertFalse(
        "Fresh device must start with no password configured",
        harnessB.securityManager.isPasswordConfigured(),
      )

      val viewModelB =
        SettingsViewModel(
          repository = KeyboardPreferencesRepository.getInstance(context),
          consentStore = harnessB.consentStore,
          learningEngine = harnessB.engine,
          learningDispatcher = Dispatchers.Unconfined,
          mainDispatcher = Dispatchers.Unconfined,
        )

      // 1. First test WRONG password on fresh device -> must reject without configuring password or modifying DB
      val wrongLatch = CountDownLatch(1)
      val wrongResRef = AtomicReference<BackupImportResult?>()
      viewModelB.firstTimeRestoreAndSetupUnifiedPassword(
        inputStream = ByteArrayInputStream(backupBytes),
        backupPassword = "WrongNewDevicePass!".toCharArray(),
        mode = BackupImportMode.REPLACE,
      ) { res ->
        wrongResRef.set(res)
        wrongLatch.countDown()
      }
      assertTrue(wrongLatch.await(2, TimeUnit.SECONDS))
      assertEquals(BackupOperationStatus.INVALID_PASSWORD, wrongResRef.get()!!.status)
      assertFalse(
        "Wrong password during first-time restore must NOT configure unified password",
        harnessB.securityManager.isPasswordConfigured(),
      )
      assertFalse(harnessB.securityManager.isDashboardUnlocked())

      // 2. Now pass the CORRECT backup password ONCE -> decrypts, restores data, configures unified password, and unlocks Dashboard!
      val okLatch = CountDownLatch(1)
      val okResRef = AtomicReference<BackupImportResult?>()
      viewModelB.firstTimeRestoreAndSetupUnifiedPassword(
        inputStream = ByteArrayInputStream(backupBytes),
        backupPassword = backupPassword.toCharArray(),
        mode = BackupImportMode.MERGE,
      ) { res ->
        okResRef.set(res)
        okLatch.countDown()
      }
      assertTrue(okLatch.await(2, TimeUnit.SECONDS))
      viewModelB.awaitPendingDashboardOperationsForTests()

      val okRes = okResRef.get()!!
      assertEquals(BackupOperationStatus.SUCCESS, okRes.status)
      assertEquals(1, okRes.importedWords)
      assertEquals(1, okRes.importedPhrases)
      assertTrue(
        "First-time restore must establish the backup password as the unified password",
        harnessB.securityManager.isPasswordConfigured(),
      )
      assertTrue(
        "First-time restore must unlock the Dashboard immediately on success",
        viewModelB.personalLearningDashboardState.value.isUnlocked,
      )
      assertEquals(
        "migratedlexicon",
        viewModelB.personalLearningDashboardState.value.words.first().normalizedWord,
      )

      // 3. Verify locking and unlocking on Device B uses that exact same password
      viewModelB.lockPersonalLearningDashboard()
      assertFalse(viewModelB.personalLearningDashboardState.value.isUnlocked)
      val relockUnlock = harnessB.securityManager.unlockDashboard(backupPassword.toCharArray())
      assertEquals(DashboardAuthResult.SUCCESS, relockUnlock.result)

      harnessB.close()
    }

  @Test
  fun test30_issue2_dashboardLockAndInactivityTimeoutZeroizeInMemorySessionBackupKeyAndNoPlaintextOnDisk() =
    runBlocking {
      val timeoutMs = 60_000L
      val harness = createHarness(inactivityTimeoutMs = timeoutMs)
      val secretPassword = "ZeroPlaintextSessionKeyPass!"
      harness.securityManager.configureSharedPassword(
        newPassword = secretPassword.toCharArray(),
        unlockSessionOnSuccess = true,
      )
      assertTrue(harness.securityManager.hasUnlockedSessionBackupKeyInMemoryForTesting())

      // 1. Explicit lock zeroizes the in-memory session backup key immediately
      harness.securityManager.lockDashboard()
      assertFalse(
        "In-memory session backup key must be cleared immediately on lockDashboard()",
        harness.securityManager.hasUnlockedSessionBackupKeyInMemoryForTesting(),
      )

      // 2. Unlock again, then trigger inactivity timeout -> must also zeroize in-memory session key
      assertEquals(
        DashboardAuthResult.SUCCESS,
        harness.securityManager.unlockDashboard(secretPassword.toCharArray()).result,
      )
      assertTrue(harness.securityManager.hasUnlockedSessionBackupKeyInMemoryForTesting())
      harness.clockMs.addAndGet(timeoutMs + 1_000L)
      assertFalse(harness.securityManager.isDashboardUnlocked())
      assertFalse(
        "In-memory session backup key must be cleared immediately on inactivity timeout",
        harness.securityManager.hasUnlockedSessionBackupKeyInMemoryForTesting(),
      )

      // 3. Verify no file in vault or preferences contains the plaintext password
      val vaultDir = LearningKeyManager.resolveVaultDirectory(context)
      vaultDir.walkTopDown().filter { it.isFile }.forEach { file ->
        val text = String(file.readBytes(), Charsets.UTF_8)
        assertFalse(
          "File ${file.name} must never contain the plaintext password",
          text.contains(secretPassword),
        )
      }

      harness.close()
    }

  // =========================================================================
  // Fake AES-256-GCM Key Wrapper & Encrypted SQLite Helper for JVM / Robolectric
  // =========================================================================

  private class TestAesGcmKeyWrapper(
    private var secretKey: SecretKey? = generateKey(),
  ) : KeyWrappingCipher {
    private val random = SecureRandom()

    override fun wrap(plaintextKey: ByteArray): WrappedKeyBlob {
      val key = secretKey ?: generateKey().also { secretKey = it }
      val iv = ByteArray(12).also { random.nextBytes(it) }
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
      return WrappedKeyBlob(version = 1, iv = iv, ciphertextWithTag = cipher.doFinal(plaintextKey))
    }

    override fun unwrap(blob: WrappedKeyBlob): ByteArray {
      val key =
        secretKey ?: throw LearningStorageException.KeyInvalidatedOrCorrupted("Test key missing")
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.iv))
      return cipher.doFinal(blob.ciphertextWithTag)
    }

    override fun deleteMasterKeyIfExists() {
      secretKey = null
    }

    companion object {
      fun generateKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()
    }
  }

  private class TestEncryptedDbFactoryProvider(
    private val workingRoot: File,
  ) : EncryptedOpenHelperFactoryProvider {
    override fun createFactory(passphraseBytes: ByteArray): SupportSQLiteOpenHelper.Factory {
      val keyCopy = passphraseBytes.copyOf()
      return SupportSQLiteOpenHelper.Factory { config ->
        TestEncryptedOpenHelper(config, keyCopy, workingRoot)
      }
    }
  }

  private class TestEncryptedOpenHelper(
    config: SupportSQLiteOpenHelper.Configuration,
    private val rawKey: ByteArray,
    workingRoot: File,
  ) : SupportSQLiteOpenHelper {
    private val encryptedTargetFile = File(requireNotNull(config.name))
    private val tempWorkingFile = File(workingRoot, "work_${UUID.randomUUID()}.sqlite")
    private val delegate: SupportSQLiteOpenHelper

    init {
      workingRoot.mkdirs()
      if (encryptedTargetFile.exists() && encryptedTargetFile.length() > 0L) {
        tempWorkingFile.writeBytes(decryptFile(encryptedTargetFile.readBytes(), rawKey))
      }
      val delegateConfig =
        SupportSQLiteOpenHelper.Configuration.builder(config.context)
          .name(tempWorkingFile.absolutePath)
          .callback(config.callback)
          .build()
      delegate = FrameworkSQLiteOpenHelperFactory().create(delegateConfig)
    }

    override val databaseName: String?
      get() = encryptedTargetFile.absolutePath

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
      delegate.setWriteAheadLoggingEnabled(enabled)
    }

    override val writableDatabase: SupportSQLiteDatabase
      get() = delegate.writableDatabase

    override val readableDatabase: SupportSQLiteDatabase
      get() = delegate.readableDatabase

    override fun close() {
      try {
        runCatching {
          delegate.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        }
        delegate.close()
        if (tempWorkingFile.exists()) {
          encryptedTargetFile.parentFile?.mkdirs()
          encryptedTargetFile.writeBytes(encryptFile(tempWorkingFile.readBytes(), rawKey))
        }
      } finally {
        tempWorkingFile.delete()
        File("${tempWorkingFile.absolutePath}-wal").delete()
        File("${tempWorkingFile.absolutePath}-shm").delete()
        Arrays.fill(rawKey, 0.toByte())
      }
    }

    companion object {
      private val MAGIC =
        byteArrayOf('T'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte())

      private fun encryptFile(plaintext: ByteArray, keyBytes: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext)
        val baos = ByteArrayOutputStream(ct.size + 24)
        DataOutputStream(baos).use { out ->
          out.write(MAGIC)
          out.writeInt(iv.size)
          out.write(iv)
          out.writeInt(ct.size)
          out.write(ct)
        }
        return baos.toByteArray()
      }

      private fun decryptFile(ciphertextFile: ByteArray, keyBytes: ByteArray): ByteArray {
        return DataInputStream(ByteArrayInputStream(ciphertextFile)).use { input ->
          val header = ByteArray(MAGIC.size)
          input.readFully(header)
          require(header.contentEquals(MAGIC)) { "Invalid encrypted test container header" }
          val ivLen = input.readInt()
          val iv = ByteArray(ivLen).also { input.readFully(it) }
          val ctLen = input.readInt()
          val ct = ByteArray(ctLen).also { input.readFully(it) }
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
          cipher.doFinal(ct)
        }
      }
    }
  }
}
