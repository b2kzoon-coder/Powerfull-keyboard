package com.example.learning.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.example.learning.privacy.DirectBootGuard
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wrapped binary payload containing an AES-256-GCM encrypted SQLCipher database key.
 */
data class WrappedKeyBlob(
  val version: Int,
  val iv: ByteArray,
  val ciphertextWithTag: ByteArray,
) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is WrappedKeyBlob) return false
    return version == other.version &&
      iv.contentEquals(other.iv) &&
      ciphertextWithTag.contentEquals(other.ciphertextWithTag)
  }

  override fun hashCode(): Int {
    var result = version
    result = 31 * result + iv.contentHashCode()
    result = 31 * result + ciphertextWithTag.contentHashCode()
    return result
  }
}

/**
 * Abstraction for AES-256-GCM key wrapping/unwrapping.
 * Production strictly uses [AndroidKeyStoreAesGcmWrapper].
 */
interface KeyWrappingCipher {
  fun wrap(plaintextKey: ByteArray): WrappedKeyBlob
  fun unwrap(blob: WrappedKeyBlob): ByteArray
  fun deleteMasterKeyIfExists()
}

/**
 * Production Android Keystore AES-256-GCM master key wrapper.
 *
 * Security Invariants:
 * - Generates a non-exportable 256-bit AES-GCM key inside `AndroidKeyStore`.
 * - Enforces randomized IV generation (`setRandomizedEncryptionRequired(true)`).
 * - [unwrap] NEVER regenerates a missing or invalidated master key; it fails closed with
 *   [LearningStorageException.KeyInvalidatedOrCorrupted].
 * - Never logs key material.
 */
class AndroidKeyStoreAesGcmWrapper(
  private val keyAlias: String = DEFAULT_KEYSTORE_ALIAS,
) : KeyWrappingCipher {

  override fun wrap(plaintextKey: ByteArray): WrappedKeyBlob {
    val masterKey = getOrCreateMasterKey()
    return try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, masterKey)
      val iv = cipher.iv
      if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
        throw LearningStorageException.KeystoreUnavailable("Unexpected AES-GCM IV length from Android Keystore.")
      }
      val ciphertext = cipher.doFinal(plaintextKey)
      WrappedKeyBlob(
        version = BLOB_FORMAT_VERSION,
        iv = iv,
        ciphertextWithTag = ciphertext,
      )
    } catch (e: LearningStorageException) {
      throw e
    } catch (e: KeyPermanentlyInvalidatedException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: Throwable) {
      throw LearningStorageException.KeystoreUnavailable(cause = e)
    }
  }

  override fun unwrap(blob: WrappedKeyBlob): ByteArray {
    if (blob.version != BLOB_FORMAT_VERSION || blob.iv.size != GCM_IV_LENGTH_BYTES || blob.ciphertextWithTag.size <= GCM_TAG_LENGTH_BYTES) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted("Malformed wrapped key envelope.")
    }
    val masterKey = getExistingMasterKeyOrThrow()
    return try {
      val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, blob.iv))
      cipher.doFinal(blob.ciphertextWithTag)
    } catch (e: KeyPermanentlyInvalidatedException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: AEADBadTagException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: BadPaddingException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: InvalidKeyException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: UnrecoverableKeyException) {
      throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
    } catch (e: Throwable) {
      throw LearningStorageException.KeystoreUnavailable(cause = e)
    }
  }

  override fun deleteMasterKeyIfExists() {
    runCatching {
      val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      if (keyStore.containsAlias(keyAlias)) {
        keyStore.deleteEntry(keyAlias)
      }
    }
  }

  private fun getExistingMasterKeyOrThrow(): SecretKey {
    val keyStore =
      try {
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      } catch (e: Throwable) {
        throw LearningStorageException.KeystoreUnavailable(cause = e)
      }

    val entry =
      try {
        if (!keyStore.containsAlias(keyAlias)) {
          throw LearningStorageException.KeyInvalidatedOrCorrupted("Master wrapping key alias missing from Keystore.")
        }
        keyStore.getKey(keyAlias, null)
      } catch (e: LearningStorageException) {
        throw e
      } catch (e: UnrecoverableKeyException) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
      } catch (e: Throwable) {
        throw LearningStorageException.KeystoreUnavailable(cause = e)
      }

    return (entry as? SecretKey)
      ?: throw LearningStorageException.KeyInvalidatedOrCorrupted("Keystore entry is not a valid SecretKey.")
  }

  private fun getOrCreateMasterKey(): SecretKey {
    val keyStore =
      try {
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
      } catch (e: Throwable) {
        throw LearningStorageException.KeystoreUnavailable(cause = e)
      }

    val existing =
      try {
        if (keyStore.containsAlias(keyAlias)) {
          keyStore.getKey(keyAlias, null) as? SecretKey
        } else {
          null
        }
      } catch (e: UnrecoverableKeyException) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted(cause = e)
      } catch (e: Throwable) {
        throw LearningStorageException.KeystoreUnavailable(cause = e)
      }

    if (existing != null) return existing

    return try {
      val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER)
      val spec =
        KeyGenParameterSpec.Builder(
          keyAlias,
          KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .setKeySize(MASTER_KEY_SIZE_BITS)
          .setRandomizedEncryptionRequired(true)
          .build()
      keyGenerator.init(spec)
      keyGenerator.generateKey()
    } catch (e: Throwable) {
      throw LearningStorageException.KeystoreUnavailable(cause = e)
    }
  }

  companion object {
    const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
    const val DEFAULT_KEYSTORE_ALIAS = "com.example.learning.db_wrap_key_v1"
    const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    const val MASTER_KEY_SIZE_BITS = 256
    const val GCM_IV_LENGTH_BYTES = 12
    const val GCM_TAG_LENGTH_BITS = 128
    const val GCM_TAG_LENGTH_BYTES = 16
    const val BLOB_FORMAT_VERSION = 1
  }
}

/**
 * Manages the cryptographically secure random 256-bit database key for SQLCipher, wrapped at rest
 * with Android Keystore AES-256-GCM inside the protected `noBackupFilesDir/personal_learning/`
 * directory.
 *
 * Security Guarantees:
 * - Never stores plaintext database keys on disk or in `SharedPreferences`.
 * - Never hardcodes keys or logs key material.
 * - Strictly requires [DirectBootGuard.isUserUnlocked] before accessing key files or Keystore.
 * - Fails closed if a wrapped key is corrupted/invalidated OR if an encrypted database file
 *   already exists without its corresponding wrapped key (never silently recreates keys or DBs).
 */
class LearningKeyManager(
  private val keyWrapper: KeyWrappingCipher = AndroidKeyStoreAesGcmWrapper(),
  private val secureRandom: SecureRandom = SecureRandom(),
) {

  private val keyLock = Any()

  /**
   * Resolves the wrapped key file inside Android's protected no-backup internal directory.
   */
  fun resolveWrappedKeyFile(context: Context): File {
    val vaultDir = resolveVaultDirectory(context)
    return File(vaultDir, WRAPPED_KEY_FILE_NAME)
  }

  /**
   * Returns a fresh copy of the 32-byte SQLCipher database key:
   * - If `vault_key.bin` already exists: unwraps and validates it (failing closed on any error).
   * - If `vault_key.bin` does NOT exist, verifies that [databaseFile] (and its WAL/SHM/journal
   *   siblings) do NOT already exist on disk; if any do, fails closed with
   *   [LearningStorageException.KeyInvalidatedOrCorrupted] rather than silently resetting keys.
   * - Only when provisioning a brand-new vault: generates a 32-byte `SecureRandom` key, wraps it
   *   using AES-256-GCM, writes `vault_key.bin` atomically, and returns a defensive copy.
   *
   * Caller MUST zero the returned `ByteArray` immediately after opening SQLCipher.
   */
  fun obtainOrCreateDatabaseKey(context: Context, databaseFile: File): ByteArray {
    if (!DirectBootGuard.isUserUnlocked(context)) {
      throw LearningStorageException.DirectBootLocked()
    }

    synchronized(keyLock) {
      val keyFile = resolveWrappedKeyFile(context)
      if (keyFile.exists()) {
        return unwrapFromFileLocked(keyFile)
      }

      // Critical fail-closed guard: never generate a fresh key if an encrypted database already exists!
      if (hasExistingDatabaseArtifacts(databaseFile)) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted(
          "Existing encrypted database detected without its wrapped key file; automatic key reset is prohibited.",
        )
      }

      val vaultDir = keyFile.parentFile
      if (vaultDir != null && !vaultDir.exists()) {
        if (!vaultDir.mkdirs() && !vaultDir.exists()) {
          throw LearningStorageException.KeystoreUnavailable("Unable to initialize protected vault directory.")
        }
        applyOwnerOnlyPermissions(vaultDir, isDirectory = true)
      }

      val rawKey = ByteArray(DATABASE_KEY_LENGTH_BYTES)
      secureRandom.nextBytes(rawKey)
      return try {
        val wrapped = keyWrapper.wrap(rawKey)
        writeWrappedBlobAtomically(keyFile, wrapped)
        rawKey.copyOf()
      } finally {
        Arrays.fill(rawKey, 0.toByte())
      }
    }
  }

  /**
   * Strictly unwraps an existing `vault_key.bin` without ever creating a new key.
   */
  fun unwrapExistingDatabaseKey(context: Context): ByteArray {
    if (!DirectBootGuard.isUserUnlocked(context)) {
      throw LearningStorageException.DirectBootLocked()
    }
    synchronized(keyLock) {
      val keyFile = resolveWrappedKeyFile(context)
      if (!keyFile.exists()) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted("Wrapped key file does not exist.")
      }
      return unwrapFromFileLocked(keyFile)
    }
  }

  /**
   * Explicitly wipes key material ONLY when initiated by the user clearing all Personal Learning data.
   */
  fun wipeKeyMaterialForUserReset(context: Context) {
    if (!DirectBootGuard.isUserUnlocked(context)) {
      throw LearningStorageException.DirectBootLocked()
    }
    synchronized(keyLock) {
      val keyFile = resolveWrappedKeyFile(context)
      if (keyFile.exists()) {
        keyFile.delete()
      }
      val tempFile = File(keyFile.parentFile, "$WRAPPED_KEY_FILE_NAME.tmp")
      if (tempFile.exists()) {
        tempFile.delete()
      }
      keyWrapper.deleteMasterKeyIfExists()
    }
  }

  private fun unwrapFromFileLocked(keyFile: File): ByteArray {
    val serialized =
      try {
        keyFile.readBytes()
      } catch (e: Throwable) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted("Failed to read wrapped key file.", e)
      }

    val blob = deserializeWrappedBlob(serialized)
    val unwrapped = keyWrapper.unwrap(blob)
    if (unwrapped.size != DATABASE_KEY_LENGTH_BYTES) {
      Arrays.fill(unwrapped, 0.toByte())
      throw LearningStorageException.KeyInvalidatedOrCorrupted("Unwrapped database key has unexpected length.")
    }
    return unwrapped
  }

  private fun writeWrappedBlobAtomically(targetFile: File, blob: WrappedKeyBlob) {
    val bytes = serializeWrappedBlob(blob)
    val tempFile = File(targetFile.parentFile, "$WRAPPED_KEY_FILE_NAME.tmp")
    try {
      FileOutputStream(tempFile).use { fos ->
        fos.write(bytes)
        fos.fd.sync()
      }
      applyOwnerOnlyPermissions(tempFile, isDirectory = false)
      if (!tempFile.renameTo(targetFile)) {
        // Fallback atomic copy if rename across existing entry fails
        FileOutputStream(targetFile).use { fos ->
          fos.write(bytes)
          fos.fd.sync()
        }
        tempFile.delete()
      }
      applyOwnerOnlyPermissions(targetFile, isDirectory = false)
    } catch (e: Throwable) {
      tempFile.delete()
      throw LearningStorageException.KeystoreUnavailable("Unable to persist wrapped key material.", e)
    }
  }

  private fun hasExistingDatabaseArtifacts(databaseFile: File): Boolean {
    val basePath = databaseFile.absolutePath
    return databaseFile.exists() ||
      File("$basePath-wal").exists() ||
      File("$basePath-shm").exists() ||
      File("$basePath-journal").exists()
  }

  private fun applyOwnerOnlyPermissions(file: File, isDirectory: Boolean) {
    runCatching {
      file.setReadable(false, false)
      file.setWritable(false, false)
      file.setExecutable(false, false)
      file.setReadable(true, true)
      file.setWritable(true, true)
      if (isDirectory) {
        file.setExecutable(true, true)
      }
    }
  }

  companion object {
    const val VAULT_DIR_NAME = "personal_learning"
    const val WRAPPED_KEY_FILE_NAME = "vault_key.bin"
    const val DATABASE_KEY_LENGTH_BYTES = 32 // 256-bit SQLCipher raw key
    private val MAGIC_HEADER = byteArrayOf('C'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())

    fun resolveVaultDirectory(context: Context): File {
      val appContext = context.applicationContext ?: context
      return File(appContext.noBackupFilesDir, VAULT_DIR_NAME)
    }

    internal fun serializeWrappedBlob(blob: WrappedKeyBlob): ByteArray {
      val baos = ByteArrayOutputStream(64)
      DataOutputStream(baos).use { out ->
        out.write(MAGIC_HEADER)
        out.writeByte(blob.version)
        out.writeByte(blob.iv.size)
        out.write(blob.iv)
        out.writeInt(blob.ciphertextWithTag.size)
        out.write(blob.ciphertextWithTag)
      }
      return baos.toByteArray()
    }

    internal fun deserializeWrappedBlob(rawBytes: ByteArray): WrappedKeyBlob {
      if (rawBytes.size < MAGIC_HEADER.size + 6) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted("Wrapped key file is truncated.")
      }
      return try {
        DataInputStream(ByteArrayInputStream(rawBytes)).use { input ->
          val header = ByteArray(MAGIC_HEADER.size)
          input.readFully(header)
          if (!header.contentEquals(MAGIC_HEADER)) {
            throw LearningStorageException.KeyInvalidatedOrCorrupted("Wrapped key magic header mismatch.")
          }
          val version = input.readUnsignedByte()
          val ivLen = input.readUnsignedByte()
          if (ivLen <= 0 || ivLen > 32) {
            throw LearningStorageException.KeyInvalidatedOrCorrupted("Invalid IV length in wrapped key.")
          }
          val iv = ByteArray(ivLen)
          input.readFully(iv)
          val cipherLen = input.readInt()
          if (cipherLen <= 0 || cipherLen > 512) {
            throw LearningStorageException.KeyInvalidatedOrCorrupted("Invalid ciphertext length in wrapped key.")
          }
          val ciphertext = ByteArray(cipherLen)
          input.readFully(ciphertext)
          if (input.available() != 0) {
            throw LearningStorageException.KeyInvalidatedOrCorrupted("Unexpected trailing bytes in wrapped key.")
          }
          WrappedKeyBlob(version = version, iv = iv, ciphertextWithTag = ciphertext)
        }
      } catch (e: LearningStorageException) {
        throw e
      } catch (e: Throwable) {
        throw LearningStorageException.KeyInvalidatedOrCorrupted("Malformed wrapped key structure.", e)
      }
    }
  }
}
