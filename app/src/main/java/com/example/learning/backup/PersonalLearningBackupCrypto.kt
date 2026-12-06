package com.example.learning.backup

import com.example.language.LanguageManager
import com.example.learning.engine.OfflineLearningEngine
import com.example.learning.engine.PersonalLearningScoring
import com.example.learning.privacy.SensitiveTokenFilter
import com.example.learning.storage.EncryptedLearningDatabase
import com.example.learning.storage.LearnedPhraseEntity
import com.example.learning.storage.LearnedWordEntity
import com.example.learning.storage.LearningMetadataEntity
import com.example.learning.storage.PersonalCorrectionEntity
import com.example.learning.storage.PersonalLearningRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * 100% offline, standard AES-256-GCM + PBKDF2-HMAC-SHA256 password-based encryption, header
 * validation, bounded stream reader, and strict domain/privacy payload validator for portable
 * ComposeSwift Keyboard backups (Phase 7 Remediation & Hardening).
 *
 * Cryptographic & Security Architecture:
 * - Cipher: `AES/GCM/NoPadding` with standard 128-bit authentication tag.
 * - Key Derivation: `PBKDF2WithHmacSHA256` with 256-bit key output and 65,536 default iterations.
 * - Iteration Bounds: Strictly enforces `10_000..500_000` PBKDF2 iterations on both export and
 *   import before running key derivation.
 * - Entropy: 16-byte cryptographically secure random salt and unique 12-byte random IV per backup.
 * - Integrity & Authenticity: All header fields (magic, format version, KDF algorithm ID, salt,
 *   iterations, IV) are bound into AES-GCM Additional Authenticated Data (AAD) so tampering with
 *   any header byte immediately causes authentication tag failure (`AEADBadTagException`).
 * - Header & Format Hardening:
 *   - Rejects negative/zero versions (`< 1`) and unsupported future versions (`> 1`).
 *   - Enforces exact ciphertext length matching remaining file bytes (rejects trailing bytes and
 *     truncated files).
 *   - Bounded stream reading ([readBoundedBackupStream]) verifies the 8-byte `CSKBACKP` magic
 *     header first and enforces [MAX_BACKUP_FILE_BYTES] (8 MB) so large non-backup files cannot
 *     cause an `OutOfMemoryError`.
 * - Memory Hygiene:
 *   - Executes `PBEKeySpec.clearPassword()` in a `finally` block.
 *   - Zeroes application-owned `password: CharArray` buffers, raw PBKDF2 `keyBytes`, plaintext
 *     UTF-8 JSON byte arrays, and decrypted plaintext byte arrays in `finally` blocks.
 *   - Note: `SecretKeySpec` internally clones key bytes in Java/Android JCA; clearing
 *     `keyBytes` zeroes the application-owned buffer as honest best-effort JVM memory hygiene.
 * - Strict Payload Sanitization:
 *   - Validates every deserialized word, phrase, correction, and metadata record against
 *     [OfflineLearningEngine.SUPPORTED_LANGUAGE_IDS], [PersonalLearningRepository.normalizeLearningToken],
 *     [PersonalLearningRepository.normalizeLearningPhrase], [SensitiveTokenFilter.evaluateToken],
 *     [SensitiveTokenFilter.evaluatePhrase], frequency invariants (`useCount >= 1`,
 *     `acceptedCount in 0..useCount`), duplicate detection, and per-language storage caps before
 *     any database modification occurs.
 */
object PersonalLearningBackupCrypto {

  const val DEFAULT_BACKUP_FILENAME: String = "ComposeSwift_Learning_Backup.cskbackup"
  const val MIN_SUPPORTED_BACKUP_VERSION: Int = 1
  const val CURRENT_BACKUP_VERSION: Int = 1

  const val DEFAULT_PBKDF2_ITERATIONS: Int = 210_000
  const val MIN_PBKDF2_ITERATIONS: Int = 10_000
  const val MAX_PBKDF2_ITERATIONS: Int = 500_000

  /**
   * Maximum allowed `.cskbackup` file size (8 MB).
   * Even a full database at maximum capacity across all 4 languages (10,000 words + 6,000 phrases +
   * 4,000 corrections) serializes to < 2.5 MB of JSON. 8 MB provides generous headroom while
   * strictly preventing `OutOfMemoryError` if a user selects a large video or archive file.
   */
  const val MAX_BACKUP_FILE_BYTES: Int = 8 * 1024 * 1024

  const val DEFAULT_MAX_WORDS_PER_LANGUAGE: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE
  const val DEFAULT_MAX_PHRASES_PER_LANGUAGE: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE
  const val DEFAULT_MAX_CORRECTIONS_PER_LANGUAGE: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE

  private val MAGIC_HEADER: ByteArray =
    byteArrayOf(
      'C'.code.toByte(),
      'S'.code.toByte(),
      'K'.code.toByte(),
      'B'.code.toByte(),
      'A'.code.toByte(),
      'C'.code.toByte(),
      'K'.code.toByte(),
      'P'.code.toByte(),
    )

  private const val KDF_PBKDF2_SHA256: Byte = 0x01
  private const val SALT_LENGTH_BYTES: Int = 16
  private const val KEY_LENGTH_BITS: Int = 256
  private const val IV_LENGTH_BYTES: Int = 12
  private const val GCM_TAG_LENGTH_BITS: Int = 128
  private const val GCM_TAG_LENGTH_BYTES: Int = 16

  /**
   * Fixed header AAD byte size:
   * 8 (magic) + 4 (version) + 1 (kdfId) + 4 (saltLen) + 16 (salt) + 4 (iterations) + 4 (ivLen) + 12 (iv) = 53 bytes.
   * Followed by 4-byte `ciphertext.size` = 57 bytes prefix before ciphertext+tag.
   */
  const val HEADER_AAD_SIZE_BYTES: Int = 8 + 4 + 1 + 4 + SALT_LENGTH_BYTES + 4 + 4 + IV_LENGTH_BYTES
  const val CONTAINER_PREFIX_SIZE_BYTES: Int = HEADER_AAD_SIZE_BYTES + 4
  const val MIN_CONTAINER_SIZE_BYTES: Int = CONTAINER_PREFIX_SIZE_BYTES + GCM_TAG_LENGTH_BYTES + 2

  private val secureRandom = SecureRandom()

  /**
   * Reads a backup [inputStream] with strict size bounds and immediate 8-byte magic header
   * verification so untrusted or oversized files are rejected before allocating large buffers.
   *
   * @param knownFileSize Optional file size reported by SAF `OpenableColumns.SIZE` or `AssetFileDescriptor`.
   * @param maxBytes Maximum permitted byte size (defaults to [MAX_BACKUP_FILE_BYTES]).
   */
  fun readBoundedBackupStream(
    inputStream: InputStream,
    knownFileSize: Long = -1L,
    maxBytes: Int = MAX_BACKUP_FILE_BYTES,
  ): ByteArray {
    if (knownFileSize > maxBytes.toLong()) {
      throw BackupCryptoException.FileTooLarge(
        byteCount = knownFileSize,
        maxBytes = maxBytes,
        message = "Backup file size ($knownFileSize bytes) exceeds maximum allowed limit ($maxBytes bytes).",
      )
    }
    if (knownFileSize in 0L until MIN_CONTAINER_SIZE_BYTES.toLong()) {
      throw BackupCryptoException.InvalidMagicOrFormat(
        "Backup file is too small or truncated ($knownFileSize bytes).",
      )
    }

    val magicBuf = ByteArray(MAGIC_HEADER.size)
    var magicRead = 0
    while (magicRead < MAGIC_HEADER.size) {
      val r = inputStream.read(magicBuf, magicRead, MAGIC_HEADER.size - magicRead)
      if (r < 0) break
      magicRead += r
    }
    if (magicRead < MAGIC_HEADER.size) {
      throw BackupCryptoException.InvalidMagicOrFormat("Backup file is too small or truncated.")
    }
    if (!magicBuf.contentEquals(MAGIC_HEADER)) {
      throw BackupCryptoException.InvalidMagicOrFormat(
        "Invalid backup header magic; not a ComposeSwift backup.",
      )
    }

    val initialCapacity =
      if (knownFileSize in MIN_CONTAINER_SIZE_BYTES.toLong()..maxBytes.toLong()) {
        knownFileSize.toInt()
      } else {
        4096
      }
    val baos = ByteArrayOutputStream(initialCapacity)
    baos.write(magicBuf)

    val chunk = ByteArray(8192)
    var totalRead = magicRead.toLong()
    while (true) {
      val read = inputStream.read(chunk)
      if (read < 0) break
      totalRead += read
      if (totalRead > maxBytes.toLong()) {
        throw BackupCryptoException.FileTooLarge(
          byteCount = totalRead,
          maxBytes = maxBytes,
          message = "Backup file exceeds maximum allowed size ($maxBytes bytes).",
        )
      }
      baos.write(chunk, 0, read)
    }

    if (totalRead < MIN_CONTAINER_SIZE_BYTES.toLong()) {
      throw BackupCryptoException.InvalidMagicOrFormat("Backup file is too small or truncated.")
    }
    return baos.toByteArray()
  }

  /**
   * Encrypts [payload] with [password] using AES-256-GCM and PBKDF2-HMAC-SHA256, returning the
   * complete versioned, portable `.cskbackup` binary container.
   *
   * Automatically zeroes [password] (when [clearPasswordInput] is true), the raw derived PBKDF2 key
   * byte array, and the temporary UTF-8 plaintext byte array in `finally` blocks.
   */
  fun encryptBackup(
    payload: PersonalLearningBackupPayload,
    password: CharArray,
    iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
    clearPasswordInput: Boolean = true,
  ): ByteArray {
    var plaintextBytes: ByteArray? = null
    var rawKeyBytes: ByteArray? = null
    try {
      if (password.isEmpty()) {
        throw IllegalArgumentException("Backup password cannot be empty.")
      }
      if (iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
        throw IllegalArgumentException(
          "PBKDF2 iterations ($iterations) must be between $MIN_PBKDF2_ITERATIONS and $MAX_PBKDF2_ITERATIONS.",
        )
      }

      // Validate payload before serializing so invalid data is never exported
      val validatedPayload = validateAndSanitizePayload(payload)
      val jsonString = serializePayloadToJson(validatedPayload)
      plaintextBytes = jsonString.toByteArray(StandardCharsets.UTF_8)

      val salt = ByteArray(SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
      val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }

      rawKeyBytes = deriveAesKeyBytes(password, salt, iterations)
      val secretKeySpec = SecretKeySpec(rawKeyBytes, "AES")
      val headerAad = buildHeaderAad(CURRENT_BACKUP_VERSION, KDF_PBKDF2_SHA256, salt, iterations, iv)

      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
      cipher.updateAAD(headerAad)
      val ciphertext = cipher.doFinal(plaintextBytes)

      val baos = ByteArrayOutputStream(headerAad.size + 4 + ciphertext.size)
      DataOutputStream(baos).use { out ->
        out.write(headerAad)
        out.writeInt(ciphertext.size)
        out.write(ciphertext)
      }
      return baos.toByteArray()
    } finally {
      plaintextBytes?.let { Arrays.fill(it, 0.toByte()) }
      rawKeyBytes?.let { Arrays.fill(it, 0.toByte()) }
      if (clearPasswordInput) {
        Arrays.fill(password, '\u0000')
      }
    }
  }

  /**
   * Encrypts [payload] using a pre-derived 256-bit PBKDF2-HMAC-SHA256 AES key ([derivedKeyBytes])
   * paired with its original 16-byte KDF [salt] and [iterations] count, generating a fresh
   * cryptographically random 12-byte GCM IV on every call.
   *
   * Security & Cross-Device Compatibility:
   * - Used by continuous automatic background backups and unlocked-session exports where the
   *   derived 256-bit key is unwrapped from Android Keystore AES-256-GCM without storing the
   *   plaintext password or prompting the user.
   * - Because the `.cskbackup` header AAD embeds [salt] and [iterations], any device running
   *   standard [decryptBackup] with the user's original password derives the exact same 256-bit key
   *   and decrypts the backup file with 100% compatibility.
   * - Automatically zeroes [derivedKeyBytes] (when [clearKeyInput] is true) and temporary UTF-8
   *   plaintext bytes in a `finally` block.
   */
  fun encryptBackupWithDerivedKey(
    payload: PersonalLearningBackupPayload,
    derivedKeyBytes: ByteArray,
    salt: ByteArray,
    iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
    clearKeyInput: Boolean = true,
  ): ByteArray {
    var plaintextBytes: ByteArray? = null
    try {
      require(derivedKeyBytes.size == KEY_LENGTH_BITS / 8) {
        "Derived AES key must be ${KEY_LENGTH_BITS / 8} bytes (256 bits)."
      }
      require(salt.size == SALT_LENGTH_BYTES) {
        "KDF salt must be $SALT_LENGTH_BYTES bytes."
      }
      require(iterations in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS) {
        "PBKDF2 iterations ($iterations) must be between $MIN_PBKDF2_ITERATIONS and $MAX_PBKDF2_ITERATIONS."
      }

      val validatedPayload = validateAndSanitizePayload(payload)
      val jsonString = serializePayloadToJson(validatedPayload)
      plaintextBytes = jsonString.toByteArray(StandardCharsets.UTF_8)

      val iv = ByteArray(IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
      val secretKeySpec = SecretKeySpec(derivedKeyBytes, "AES")
      val headerAad = buildHeaderAad(CURRENT_BACKUP_VERSION, KDF_PBKDF2_SHA256, salt, iterations, iv)

      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, secretKeySpec, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
      cipher.updateAAD(headerAad)
      val ciphertext = cipher.doFinal(plaintextBytes)

      val baos = ByteArrayOutputStream(headerAad.size + 4 + ciphertext.size)
      DataOutputStream(baos).use { out ->
        out.write(headerAad)
        out.writeInt(ciphertext.size)
        out.write(ciphertext)
      }
      return baos.toByteArray()
    } finally {
      plaintextBytes?.let { Arrays.fill(it, 0.toByte()) }
      if (clearKeyInput) {
        Arrays.fill(derivedKeyBytes, 0.toByte())
      }
    }
  }

  /**
   * Fast structural check verifying that [bytes] is within allowed size bounds and starts with
   * the `CSKBACKP` magic header.
   */
  fun hasValidMagicHeader(bytes: ByteArray): Boolean {
    if (bytes.size < MIN_CONTAINER_SIZE_BYTES || bytes.size > MAX_BACKUP_FILE_BYTES) return false
    for (i in MAGIC_HEADER.indices) {
      if (bytes[i] != MAGIC_HEADER[i]) return false
    }
    return true
  }

  /**
   * Decrypts a `.cskbackup` binary container using a pre-derived 256-bit AES key ([derivedKeyBytes])
   * and verifies that the container's embedded salt and iteration count match [expectedSalt] and
   * [expectedIterations].
   *
   * Automatically zeroes [derivedKeyBytes] (when [clearKeyInput] is true) and the decrypted
   * plaintext byte array in `finally` blocks.
   */
  fun decryptBackupWithDerivedKey(
    encryptedBytes: ByteArray,
    derivedKeyBytes: ByteArray,
    expectedSalt: ByteArray? = null,
    expectedIterations: Int? = null,
    clearKeyInput: Boolean = true,
    maxWordsPerLanguage: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE,
  ): PersonalLearningBackupPayload {
    var decryptedPlaintext: ByteArray? = null
    try {
      if (derivedKeyBytes.size != KEY_LENGTH_BITS / 8) {
        throw BackupCryptoException.InvalidPasswordOrCorrupted("Invalid derived key size.")
      }
      if (encryptedBytes.size > MAX_BACKUP_FILE_BYTES) {
        throw BackupCryptoException.FileTooLarge(
          byteCount = encryptedBytes.size.toLong(),
          maxBytes = MAX_BACKUP_FILE_BYTES,
          message = "Backup file size (${encryptedBytes.size} bytes) exceeds maximum allowed limit ($MAX_BACKUP_FILE_BYTES bytes).",
        )
      }
      if (encryptedBytes.size < MIN_CONTAINER_SIZE_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Backup file is too small or truncated.")
      }

      val bais = ByteArrayInputStream(encryptedBytes)
      val dis = DataInputStream(bais)

      val headerMagic = ByteArray(MAGIC_HEADER.size)
      dis.readFully(headerMagic)
      if (!headerMagic.contentEquals(MAGIC_HEADER)) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Invalid backup header magic; not a ComposeSwift backup.",
        )
      }

      val version = dis.readInt()
      if (version < MIN_SUPPORTED_BACKUP_VERSION || version > CURRENT_BACKUP_VERSION) {
        throw BackupCryptoException.UnsupportedVersion(
          version = version,
          message = "Backup version $version is not supported by this version of ComposeSwift Keyboard.",
        )
      }

      val kdfId = dis.readByte()
      if (kdfId != KDF_PBKDF2_SHA256) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Unsupported KDF algorithm identifier: $kdfId",
        )
      }

      val saltLen = dis.readInt()
      if (saltLen != SALT_LENGTH_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Invalid salt length: $saltLen")
      }
      val salt = ByteArray(saltLen)
      dis.readFully(salt)

      val iterations = dis.readInt()
      if (iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Unsafe or unsupported PBKDF2 iteration count: $iterations",
        )
      }

      val ivLen = dis.readInt()
      if (ivLen != IV_LENGTH_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Invalid IV length: $ivLen")
      }
      val iv = ByteArray(ivLen)
      dis.readFully(iv)

      val cipherLen = dis.readInt()
      val expectedRemainingBytes = encryptedBytes.size - CONTAINER_PREFIX_SIZE_BYTES
      if (cipherLen <= GCM_TAG_LENGTH_BYTES || cipherLen != expectedRemainingBytes) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Invalid ciphertext length ($cipherLen bytes; expected $expectedRemainingBytes bytes).",
        )
      }
      val ciphertext = ByteArray(cipherLen)
      dis.readFully(ciphertext)

      if (expectedSalt != null && !salt.contentEquals(expectedSalt)) {
        throw BackupCryptoException.InvalidPasswordOrCorrupted(
          "Backup file was encrypted with a different salt or device password.",
        )
      }
      if (expectedIterations != null && iterations != expectedIterations) {
        throw BackupCryptoException.InvalidPasswordOrCorrupted(
          "Backup file was encrypted with a different KDF iteration count.",
        )
      }

      val headerAad = buildHeaderAad(version, kdfId, salt, iterations, iv)
      val secretKeySpec = SecretKeySpec(derivedKeyBytes, "AES")

      decryptedPlaintext =
        try {
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
          cipher.updateAAD(headerAad)
          cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
          throw BackupCryptoException.InvalidPasswordOrCorrupted(
            "Incorrect password or corrupted backup file (authentication tag mismatch).",
          )
        } catch (e: Exception) {
          throw BackupCryptoException.InvalidPasswordOrCorrupted(
            "Failed to decrypt backup: ${e.message}",
            cause = e,
          )
        }

      val jsonString = String(decryptedPlaintext, StandardCharsets.UTF_8)
      val rawPayload = deserializeJsonToPayload(jsonString)
      return validateAndSanitizePayload(
        payload = rawPayload,
        maxWordsPerLanguage = maxWordsPerLanguage,
        maxPhrasesPerLanguage = maxPhrasesPerLanguage,
        maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
      )
    } finally {
      decryptedPlaintext?.let { Arrays.fill(it, 0.toByte()) }
      if (clearKeyInput) {
        Arrays.fill(derivedKeyBytes, 0.toByte())
      }
    }
  }

  /**
   * Decrypts a `.cskbackup` binary container using [password], authenticating the tag and header AAD
   * and validating all deserialized entities against application privacy and domain rules.
   *
   * Automatically zeroes [password] (when [clearPasswordInput] is true), the raw derived PBKDF2 key
   * byte array, and the decrypted plaintext byte array in `finally` blocks.
   */
  fun decryptBackup(
    encryptedBytes: ByteArray,
    password: CharArray,
    clearPasswordInput: Boolean = true,
    maxWordsPerLanguage: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE,
  ): PersonalLearningBackupPayload {
    var rawKeyBytes: ByteArray? = null
    var decryptedPlaintext: ByteArray? = null
    try {
      if (password.isEmpty()) {
        throw BackupCryptoException.InvalidPasswordOrCorrupted("Backup password cannot be empty.")
      }
      if (encryptedBytes.size > MAX_BACKUP_FILE_BYTES) {
        throw BackupCryptoException.FileTooLarge(
          byteCount = encryptedBytes.size.toLong(),
          maxBytes = MAX_BACKUP_FILE_BYTES,
          message = "Backup file size (${encryptedBytes.size} bytes) exceeds maximum allowed limit ($MAX_BACKUP_FILE_BYTES bytes).",
        )
      }
      if (encryptedBytes.size < MIN_CONTAINER_SIZE_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Backup file is too small or truncated.")
      }

      val bais = ByteArrayInputStream(encryptedBytes)
      val dis = DataInputStream(bais)

      val headerMagic = ByteArray(MAGIC_HEADER.size)
      dis.readFully(headerMagic)
      if (!headerMagic.contentEquals(MAGIC_HEADER)) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Invalid backup header magic; not a ComposeSwift backup.",
        )
      }

      val version = dis.readInt()
      if (version < MIN_SUPPORTED_BACKUP_VERSION || version > CURRENT_BACKUP_VERSION) {
        throw BackupCryptoException.UnsupportedVersion(
          version = version,
          message = "Backup version $version is not supported by this version of ComposeSwift Keyboard.",
        )
      }

      val kdfId = dis.readByte()
      if (kdfId != KDF_PBKDF2_SHA256) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Unsupported KDF algorithm identifier: $kdfId",
        )
      }

      val saltLen = dis.readInt()
      if (saltLen != SALT_LENGTH_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Invalid salt length: $saltLen")
      }
      val salt = ByteArray(saltLen)
      dis.readFully(salt)

      val iterations = dis.readInt()
      if (iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Unsafe or unsupported PBKDF2 iteration count: $iterations",
        )
      }

      val ivLen = dis.readInt()
      if (ivLen != IV_LENGTH_BYTES) {
        throw BackupCryptoException.InvalidMagicOrFormat("Invalid IV length: $ivLen")
      }
      val iv = ByteArray(ivLen)
      dis.readFully(iv)

      val cipherLen = dis.readInt()
      val expectedRemainingBytes = encryptedBytes.size - CONTAINER_PREFIX_SIZE_BYTES
      if (cipherLen <= GCM_TAG_LENGTH_BYTES || cipherLen != expectedRemainingBytes) {
        throw BackupCryptoException.InvalidMagicOrFormat(
          "Invalid ciphertext length ($cipherLen bytes; expected $expectedRemainingBytes bytes).",
        )
      }
      val ciphertext = ByteArray(cipherLen)
      dis.readFully(ciphertext)

      val headerAad = buildHeaderAad(version, kdfId, salt, iterations, iv)
      rawKeyBytes = deriveAesKeyBytes(password, salt, iterations)
      val secretKeySpec = SecretKeySpec(rawKeyBytes, "AES")

      decryptedPlaintext =
        try {
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, secretKeySpec, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
          cipher.updateAAD(headerAad)
          cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
          throw BackupCryptoException.InvalidPasswordOrCorrupted(
            "Incorrect password or corrupted backup file (authentication tag mismatch).",
          )
        } catch (e: Exception) {
          throw BackupCryptoException.InvalidPasswordOrCorrupted(
            "Failed to decrypt backup: ${e.message}",
            cause = e,
          )
        }

      val jsonString = String(decryptedPlaintext, StandardCharsets.UTF_8)
      val rawPayload = deserializeJsonToPayload(jsonString)
      return validateAndSanitizePayload(
        payload = rawPayload,
        maxWordsPerLanguage = maxWordsPerLanguage,
        maxPhrasesPerLanguage = maxPhrasesPerLanguage,
        maxCorrectionsPerLanguage = maxCorrectionsPerLanguage,
      )
    } finally {
      decryptedPlaintext?.let { Arrays.fill(it, 0.toByte()) }
      rawKeyBytes?.let { Arrays.fill(it, 0.toByte()) }
      if (clearPasswordInput) {
        Arrays.fill(password, '\u0000')
      }
    }
  }

  /**
   * Inspects and summarizes a backup file after verifying the password, decrypting the payload,
   * and running full domain/privacy validation.
   */
  fun inspectBackupSummary(
    encryptedBytes: ByteArray,
    password: CharArray,
    clearPasswordInput: Boolean = true,
  ): PersonalLearningBackupSummary {
    val payload =
      decryptBackup(
        encryptedBytes = encryptedBytes,
        password = password,
        clearPasswordInput = clearPasswordInput,
      )
    return summarizePayload(payload)
  }

  /**
   * Inspects and summarizes a backup file using a pre-derived 256-bit AES key.
   */
  fun inspectBackupSummaryWithDerivedKey(
    encryptedBytes: ByteArray,
    derivedKeyBytes: ByteArray,
    expectedSalt: ByteArray? = null,
    expectedIterations: Int? = null,
    clearKeyInput: Boolean = true,
  ): PersonalLearningBackupSummary {
    val payload =
      decryptBackupWithDerivedKey(
        encryptedBytes = encryptedBytes,
        derivedKeyBytes = derivedKeyBytes,
        expectedSalt = expectedSalt,
        expectedIterations = expectedIterations,
        clearKeyInput = clearKeyInput,
      )
    return summarizePayload(payload)
  }

  fun summarizePayload(payload: PersonalLearningBackupPayload): PersonalLearningBackupSummary {
    val langSet = LinkedHashSet<String>()
    payload.words.forEach { langSet.add(it.languageId) }
    payload.phrases.forEach { langSet.add(it.languageId) }
    payload.corrections.forEach { langSet.add(it.languageId) }
    payload.metadata.forEach { langSet.add(it.languageId) }

    return PersonalLearningBackupSummary(
      version = payload.version,
      appVersion = payload.appVersion,
      exportedAt = payload.exportedAt,
      wordCount = payload.words.size,
      phraseCount = payload.phrases.size,
      correctionCount = payload.corrections.size,
      languageCount = langSet.size,
      languages = langSet.toList(),
    )
  }

  // =========================================================================
  // JSON Serialization, Deserialization & Strict Domain/Privacy Validation
  // =========================================================================

  fun serializePayloadToJson(payload: PersonalLearningBackupPayload): String {
    val root = JSONObject()
    root.put("version", payload.version)
    root.put("appVersion", payload.appVersion)
    root.put("exportedAt", payload.exportedAt)

    val metaArr = JSONArray()
    for (m in payload.metadata) {
      val obj = JSONObject()
      obj.put("languageId", m.languageId)
      obj.put("schemaVersion", m.schemaVersion)
      obj.put("learningEnabled", m.learningEnabled)
      obj.put("lastMaintenanceAt", m.lastMaintenanceAt)
      metaArr.put(obj)
    }
    root.put("metadata", metaArr)

    val wordsArr = JSONArray()
    for (w in payload.words) {
      val obj = JSONObject()
      obj.put("languageId", w.languageId)
      obj.put("normalizedWord", w.normalizedWord)
      obj.put("useCount", w.useCount)
      obj.put("acceptedCount", w.acceptedCount)
      obj.put("lastUsedAt", w.lastUsedAt)
      obj.put("createdAt", w.createdAt)
      wordsArr.put(obj)
    }
    root.put("words", wordsArr)

    val phrasesArr = JSONArray()
    for (p in payload.phrases) {
      val obj = JSONObject()
      obj.put("languageId", p.languageId)
      obj.put("normalizedPhrase", p.normalizedPhrase)
      obj.put("useCount", p.useCount)
      obj.put("lastUsedAt", p.lastUsedAt)
      phrasesArr.put(obj)
    }
    root.put("phrases", phrasesArr)

    val corrArr = JSONArray()
    for (c in payload.corrections) {
      val obj = JSONObject()
      obj.put("languageId", c.languageId)
      obj.put("originalToken", c.originalToken)
      obj.put("correctedToken", c.correctedToken)
      obj.put("correctionCount", c.correctionCount)
      obj.put("rejectionCount", c.rejectionCount)
      obj.put("lastUpdatedAt", c.lastUpdatedAt)
      corrArr.put(obj)
    }
    root.put("corrections", corrArr)

    return root.toString()
  }

  /**
   * Parses raw JSON into a [PersonalLearningBackupPayload] without clamping or silently dropping
   * malformed fields, then passes the parsed records to [validateAndSanitizePayload].
   */
  fun deserializeJsonToPayload(jsonString: String): PersonalLearningBackupPayload {
    val parsedPayload =
      try {
        val root = JSONObject(jsonString)
        if (!root.has("version")) {
          throw BackupCryptoException.SerializationError("Missing required 'version' field in backup JSON.")
        }
        val version = root.getInt("version")
        val appVersion = root.optString("appVersion", "").trim()
        val exportedAt = root.optLong("exportedAt", -1L)

        val metadataList = ArrayList<LearningMetadataEntity>()
        val metaArr = root.optJSONArray("metadata")
        if (metaArr != null) {
          for (i in 0 until metaArr.length()) {
            val obj = metaArr.getJSONObject(i)
            if (!obj.has("languageId") || !obj.has("schemaVersion")) {
              throw BackupCryptoException.SerializationError("Metadata entry at index $i is missing required fields.")
            }
            metadataList.add(
              LearningMetadataEntity(
                languageId = obj.getString("languageId"),
                schemaVersion = obj.getInt("schemaVersion"),
                learningEnabled = obj.optBoolean("learningEnabled", false),
                lastMaintenanceAt = obj.optLong("lastMaintenanceAt", 0L),
              )
            )
          }
        }

        val wordsList = ArrayList<LearnedWordEntity>()
        val wordsArr = root.optJSONArray("words")
        if (wordsArr != null) {
          for (i in 0 until wordsArr.length()) {
            val obj = wordsArr.getJSONObject(i)
            if (!obj.has("languageId") || !obj.has("normalizedWord")) {
              throw BackupCryptoException.SerializationError("Word entry at index $i is missing required fields.")
            }
            wordsList.add(
              LearnedWordEntity(
                id = 0L,
                languageId = obj.getString("languageId"),
                normalizedWord = obj.getString("normalizedWord"),
                useCount = obj.optInt("useCount", 1),
                acceptedCount = obj.optInt("acceptedCount", 0),
                lastUsedAt = obj.optLong("lastUsedAt", exportedAt),
                createdAt = obj.optLong("createdAt", exportedAt),
              )
            )
          }
        }

        val phrasesList = ArrayList<LearnedPhraseEntity>()
        val phrasesArr = root.optJSONArray("phrases")
        if (phrasesArr != null) {
          for (i in 0 until phrasesArr.length()) {
            val obj = phrasesArr.getJSONObject(i)
            if (!obj.has("languageId") || !obj.has("normalizedPhrase")) {
              throw BackupCryptoException.SerializationError("Phrase entry at index $i is missing required fields.")
            }
            phrasesList.add(
              LearnedPhraseEntity(
                id = 0L,
                languageId = obj.getString("languageId"),
                normalizedPhrase = obj.getString("normalizedPhrase"),
                useCount = obj.optInt("useCount", 1),
                lastUsedAt = obj.optLong("lastUsedAt", exportedAt),
              )
            )
          }
        }

        val correctionsList = ArrayList<PersonalCorrectionEntity>()
        val corrArr = root.optJSONArray("corrections")
        if (corrArr != null) {
          for (i in 0 until corrArr.length()) {
            val obj = corrArr.getJSONObject(i)
            if (!obj.has("languageId") || !obj.has("originalToken") || !obj.has("correctedToken")) {
              throw BackupCryptoException.SerializationError("Correction entry at index $i is missing required fields.")
            }
            correctionsList.add(
              PersonalCorrectionEntity(
                id = 0L,
                languageId = obj.getString("languageId"),
                originalToken = obj.getString("originalToken"),
                correctedToken = obj.getString("correctedToken"),
                correctionCount = obj.optInt("correctionCount", 1),
                rejectionCount = obj.optInt("rejectionCount", 0),
                lastUpdatedAt = obj.optLong("lastUpdatedAt", exportedAt),
              )
            )
          }
        }

        PersonalLearningBackupPayload(
          version = version,
          appVersion = appVersion,
          exportedAt = exportedAt,
          metadata = metadataList,
          words = wordsList,
          phrases = phrasesList,
          corrections = correctionsList,
        )
      } catch (e: BackupCryptoException) {
        throw e
      } catch (e: Exception) {
        throw BackupCryptoException.SerializationError("Invalid backup JSON format: ${e.message}", cause = e)
      }

    return validateAndSanitizePayload(parsedPayload)
  }

  /**
   * Validates the complete [payload] against all application domain, language, privacy, frequency,
   * duplicate, and per-language capacity rules.
   *
   * Rejects the entire payload with [BackupCryptoException.ValidationError] or
   * [BackupCryptoException.UnsupportedVersion] if ANY single record is invalid, ensuring zero
   * partial imports and zero silent dropping of data.
   */
  fun validateAndSanitizePayload(
    payload: PersonalLearningBackupPayload,
    maxWordsPerLanguage: Int = PersonalLearningScoring.MAX_WORDS_PER_LANGUAGE,
    maxPhrasesPerLanguage: Int = PersonalLearningScoring.MAX_PHRASES_PER_LANGUAGE,
    maxCorrectionsPerLanguage: Int = PersonalLearningScoring.MAX_CORRECTIONS_PER_LANGUAGE,
  ): PersonalLearningBackupPayload {
    if (payload.version < MIN_SUPPORTED_BACKUP_VERSION || payload.version > CURRENT_BACKUP_VERSION) {
      throw BackupCryptoException.UnsupportedVersion(
        version = payload.version,
        message = "Unsupported payload version: ${payload.version}",
      )
    }
    if (payload.appVersion.isBlank()) {
      throw BackupCryptoException.ValidationError("Backup payload appVersion cannot be blank.")
    }
    if (payload.exportedAt <= 0L) {
      throw BackupCryptoException.ValidationError("Backup payload exportedAt timestamp must be positive.")
    }

    // 1. Validate Metadata
    val seenMetaLangs = HashSet<String>()
    val sanitizedMetadata = ArrayList<LearningMetadataEntity>(payload.metadata.size)
    for (meta in payload.metadata) {
      val normLang = requireSupportedLanguageId(meta.languageId)
      if (!seenMetaLangs.add(normLang)) {
        throw BackupCryptoException.ValidationError("Duplicate metadata record for language: $normLang")
      }
      if (meta.schemaVersion < 1 || meta.schemaVersion > EncryptedLearningDatabase.CURRENT_SCHEMA_VERSION) {
        throw BackupCryptoException.ValidationError("Invalid metadata schemaVersion: ${meta.schemaVersion}")
      }
      if (meta.lastMaintenanceAt < 0L) {
        throw BackupCryptoException.ValidationError("Negative lastMaintenanceAt timestamp in metadata.")
      }
      sanitizedMetadata.add(
        meta.copy(languageId = normLang)
      )
    }

    // 2. Validate Words
    val seenWords = HashSet<Pair<String, String>>(payload.words.size)
    val wordCountByLang = HashMap<String, Int>()
    val sanitizedWords = ArrayList<LearnedWordEntity>(payload.words.size)

    for (word in payload.words) {
      val normLang = requireSupportedLanguageId(word.languageId)
      val normWord = PersonalLearningRepository.normalizeLearningToken(word.normalizedWord)
      if (normWord.isEmpty() || normWord != word.normalizedWord) {
        throw BackupCryptoException.ValidationError(
          "Invalid or non-normalized word entry in backup for language $normLang.",
        )
      }
      val tokenDecision = SensitiveTokenFilter.evaluateToken(normWord)
      if (!tokenDecision.allowed) {
        throw BackupCryptoException.ValidationError(
          "Backup word rejected by privacy filter (${tokenDecision.rejectionReason}).",
        )
      }
      if (word.useCount < 1) {
        throw BackupCryptoException.ValidationError("Word useCount must be >= 1 (was ${word.useCount}).")
      }
      if (word.acceptedCount < 0 || word.acceptedCount > word.useCount) {
        throw BackupCryptoException.ValidationError(
          "Word acceptedCount (${word.acceptedCount}) must be between 0 and useCount (${word.useCount}).",
        )
      }
      if (word.lastUsedAt <= 0L || word.createdAt <= 0L) {
        throw BackupCryptoException.ValidationError("Word timestamps must be positive.")
      }
      if (!seenWords.add(normLang to normWord)) {
        throw BackupCryptoException.ValidationError("Duplicate word record in backup for language $normLang.")
      }
      val newLangCount = (wordCountByLang[normLang] ?: 0) + 1
      if (newLangCount > maxWordsPerLanguage) {
        throw BackupCryptoException.ValidationError(
          "Word count for $normLang exceeds maximum per-language limit ($maxWordsPerLanguage).",
        )
      }
      wordCountByLang[normLang] = newLangCount
      sanitizedWords.add(
        word.copy(
          id = 0L,
          languageId = normLang,
          normalizedWord = normWord,
        )
      )
    }

    // 3. Validate Phrases
    val seenPhrases = HashSet<Pair<String, String>>(payload.phrases.size)
    val phraseCountByLang = HashMap<String, Int>()
    val sanitizedPhrases = ArrayList<LearnedPhraseEntity>(payload.phrases.size)

    for (phrase in payload.phrases) {
      val normLang = requireSupportedLanguageId(phrase.languageId)
      val normPhrase = PersonalLearningRepository.normalizeLearningPhrase(phrase.normalizedPhrase)
      if (normPhrase.isEmpty() || normPhrase != phrase.normalizedPhrase) {
        throw BackupCryptoException.ValidationError(
          "Invalid or non-normalized phrase entry in backup for language $normLang.",
        )
      }
      val phraseDecision = SensitiveTokenFilter.evaluatePhrase(normPhrase)
      if (!phraseDecision.allowed) {
        throw BackupCryptoException.ValidationError(
          "Backup phrase rejected by privacy filter (${phraseDecision.rejectionReason}).",
        )
      }
      if (phrase.useCount < 1) {
        throw BackupCryptoException.ValidationError("Phrase useCount must be >= 1 (was ${phrase.useCount}).")
      }
      if (phrase.lastUsedAt <= 0L) {
        throw BackupCryptoException.ValidationError("Phrase lastUsedAt timestamp must be positive.")
      }
      if (!seenPhrases.add(normLang to normPhrase)) {
        throw BackupCryptoException.ValidationError("Duplicate phrase record in backup for language $normLang.")
      }
      val newLangCount = (phraseCountByLang[normLang] ?: 0) + 1
      if (newLangCount > maxPhrasesPerLanguage) {
        throw BackupCryptoException.ValidationError(
          "Phrase count for $normLang exceeds maximum per-language limit ($maxPhrasesPerLanguage).",
        )
      }
      phraseCountByLang[normLang] = newLangCount
      sanitizedPhrases.add(
        phrase.copy(
          id = 0L,
          languageId = normLang,
          normalizedPhrase = normPhrase,
        )
      )
    }

    // 4. Validate Corrections
    val seenCorrections = HashSet<Triple<String, String, String>>(payload.corrections.size)
    val correctionCountByLang = HashMap<String, Int>()
    val sanitizedCorrections = ArrayList<PersonalCorrectionEntity>(payload.corrections.size)

    for (corr in payload.corrections) {
      val normLang = requireSupportedLanguageId(corr.languageId)
      val normOrig = PersonalLearningRepository.normalizeLearningToken(corr.originalToken)
      val normCorr = PersonalLearningRepository.normalizeLearningToken(corr.correctedToken)
      if (
        normOrig.isEmpty() ||
          normCorr.isEmpty() ||
          normOrig == normCorr ||
          normOrig != corr.originalToken ||
          normCorr != corr.correctedToken
      ) {
        throw BackupCryptoException.ValidationError(
          "Invalid or non-normalized correction pair in backup for language $normLang.",
        )
      }
      val origDecision = SensitiveTokenFilter.evaluateToken(normOrig)
      if (!origDecision.allowed) {
        throw BackupCryptoException.ValidationError(
          "Correction originalToken rejected by privacy filter (${origDecision.rejectionReason}).",
        )
      }
      val corrDecision = SensitiveTokenFilter.evaluateToken(normCorr)
      if (!corrDecision.allowed) {
        throw BackupCryptoException.ValidationError(
          "Correction correctedToken rejected by privacy filter (${corrDecision.rejectionReason}).",
        )
      }
      if (corr.correctionCount < 0 || corr.rejectionCount < 0) {
        throw BackupCryptoException.ValidationError("Correction and rejection counts must be non-negative.")
      }
      if (corr.correctionCount == 0 && corr.rejectionCount == 0) {
        throw BackupCryptoException.ValidationError("Correction entry cannot have both correctionCount=0 and rejectionCount=0.")
      }
      if (corr.lastUpdatedAt <= 0L) {
        throw BackupCryptoException.ValidationError("Correction lastUpdatedAt timestamp must be positive.")
      }
      if (!seenCorrections.add(Triple(normLang, normOrig, normCorr))) {
        throw BackupCryptoException.ValidationError("Duplicate correction pair in backup for language $normLang.")
      }
      val newLangCount = (correctionCountByLang[normLang] ?: 0) + 1
      if (newLangCount > maxCorrectionsPerLanguage) {
        throw BackupCryptoException.ValidationError(
          "Correction count for $normLang exceeds maximum per-language limit ($maxCorrectionsPerLanguage).",
        )
      }
      correctionCountByLang[normLang] = newLangCount
      sanitizedCorrections.add(
        corr.copy(
          id = 0L,
          languageId = normLang,
          originalToken = normOrig,
          correctedToken = normCorr,
        )
      )
    }

    return payload.copy(
      metadata = sanitizedMetadata,
      words = sanitizedWords,
      phrases = sanitizedPhrases,
      corrections = sanitizedCorrections,
    )
  }

  private fun requireSupportedLanguageId(rawLanguageId: String): String {
    val trimmed = rawLanguageId.trim()
    if (trimmed.isEmpty()) {
      throw BackupCryptoException.ValidationError("Language ID cannot be empty.")
    }
    if (trimmed !in OfflineLearningEngine.SUPPORTED_LANGUAGE_IDS) {
      throw BackupCryptoException.ValidationError("Unsupported language ID in backup: '$rawLanguageId'.")
    }
    val normalized = LanguageManager.normalizeLanguageId(trimmed)
    if (normalized != trimmed || normalized !in OfflineLearningEngine.SUPPORTED_LANGUAGE_IDS) {
      throw BackupCryptoException.ValidationError("Non-canonical language ID in backup: '$rawLanguageId'.")
    }
    return normalized
  }

  // =========================================================================
  // Internal Cryptographic Helpers
  // =========================================================================

  /**
   * Derives a 256-bit AES key using PBKDF2-HMAC-SHA256 and guarantees `keySpec.clearPassword()`
   * executes inside a `finally` block. Returns the raw key byte array so the caller can zeroize it
   * in its own `finally` block.
   */
  internal fun deriveAesKeyBytes(
    password: CharArray,
    salt: ByteArray,
    iterations: Int,
  ): ByteArray {
    val keySpec = PBEKeySpec(password, salt, iterations, KEY_LENGTH_BITS)
    return try {
      val keyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
      keyFactory.generateSecret(keySpec).encoded
    } finally {
      keySpec.clearPassword()
    }
  }

  internal fun buildHeaderAad(
    version: Int,
    kdfId: Byte,
    salt: ByteArray,
    iterations: Int,
    iv: ByteArray,
  ): ByteArray {
    val baos = ByteArrayOutputStream(HEADER_AAD_SIZE_BYTES)
    DataOutputStream(baos).use { out ->
      out.write(MAGIC_HEADER)
      out.writeInt(version)
      out.writeByte(kdfId.toInt())
      out.writeInt(salt.size)
      out.write(salt)
      out.writeInt(iterations)
      out.writeInt(iv.size)
      out.write(iv)
    }
    return baos.toByteArray()
  }
}
