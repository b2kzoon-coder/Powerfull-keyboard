package com.example.voice.v3

import androidx.compose.runtime.Immutable
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Specification of the four strictly supported Voice Model V3 dictionary profiles
 * and their architectural target capacities.
 *
 * Total Target Lexical Capacity: 75,000 words + 50,000 phrases = 125,000 entries.
 */
enum class DictionaryProfileSpec(
  val languageId: String,
  val displayName: String,
  val targetWordCapacity: Int,
  val targetPhraseCapacity: Int,
  val outputFormat: String,
) {
  CHITTAGONIAN(
    languageId = "ctg",
    displayName = "Chittagonian",
    targetWordCapacity = 15_000,
    targetPhraseCapacity = 15_000,
    outputFormat = "Bengali Unicode",
  ),
  STANDARD_BENGALI(
    languageId = "bn",
    displayName = "Standard Bengali",
    targetWordCapacity = 20_000,
    targetPhraseCapacity = 15_000,
    outputFormat = "Bengali Unicode",
  ),
  BANGLISH(
    languageId = "banglish",
    displayName = "Banglish",
    targetWordCapacity = 20_000,
    targetPhraseCapacity = 10_000,
    outputFormat = "Roman Banglish",
  ),
  HINDI_HINGLISH(
    languageId = "hinglish",
    displayName = "Hindi / Hinglish",
    targetWordCapacity = 20_000,
    targetPhraseCapacity = 10_000,
    outputFormat = "Roman Hinglish",
  );

  val totalTargetCapacity: Int
    get() = targetWordCapacity + targetPhraseCapacity

  companion object {
    const val TOTAL_TARGET_WORDS = 75_000
    const val TOTAL_TARGET_PHRASES = 50_000
    const val TOTAL_TARGET_ENTRIES = 125_000

    fun fromLanguageId(languageId: String): DictionaryProfileSpec? {
      val trimmed = languageId.trim().lowercase()
      return entries.firstOrNull { it.languageId == trimmed }
    }

    fun requireValidProfile(languageId: String): DictionaryProfileSpec {
      return fromLanguageId(languageId)
        ?: throw IllegalArgumentException(
          "Unsupported Voice V3 dictionary profile: '$languageId'. " +
            "Allowed profiles: ${entries.joinToString { it.languageId }}"
        )
    }
  }
}

/**
 * Room Entity persisting the installed version, integrity checksum, and verified/unverified
 * record counts for each of the four dictionary profiles.
 */
@Immutable
@Entity(tableName = "dictionary_version_metadata")
data class DictionaryVersionEntity(
  @PrimaryKey
  @ColumnInfo(name = "language_id")
  val languageId: String,

  @ColumnInfo(name = "dictionary_version")
  val dictionaryVersion: Int,

  @ColumnInfo(name = "schema_version")
  val schemaVersion: Int,

  @ColumnInfo(name = "verified_word_count")
  val verifiedWordCount: Int,

  @ColumnInfo(name = "unverified_word_count")
  val unverifiedWordCount: Int,

  @ColumnInfo(name = "verified_phrase_count")
  val verifiedPhraseCount: Int,

  @ColumnInfo(name = "unverified_phrase_count")
  val unverifiedPhraseCount: Int,

  @ColumnInfo(name = "target_word_capacity")
  val targetWordCapacity: Int,

  @ColumnInfo(name = "target_phrase_capacity")
  val targetPhraseCapacity: Int,

  @ColumnInfo(name = "output_format")
  val outputFormat: String,

  @ColumnInfo(name = "content_checksum")
  val contentChecksum: String,

  @ColumnInfo(name = "installed_at_epoch_ms")
  val installedAtEpochMs: Long,
)

/**
 * In-memory recoverable snapshot of a language profile prior to an atomic version update,
 * enabling immediate rollback if an update is rejected or rolled back by the user/system.
 */
data class DictionaryProfileSnapshot(
  val languageId: String,
  val metadata: DictionaryVersionEntity?,
  val words: List<DictionaryWordEntity>,
  val phrases: List<DictionaryPhraseEntity>,
)

/**
 * Result of an atomic dictionary installation or rollback operation.
 */
sealed class DictionaryInstallResult {
  data class Success(
    val languageId: String,
    val installedVersion: Int,
    val insertedVerifiedWords: Int,
    val insertedUnverifiedWords: Int,
    val insertedVerifiedPhrases: Int,
    val insertedUnverifiedPhrases: Int,
    val checksum: String,
  ) : DictionaryInstallResult()

  data class Rejected(
    val languageId: String,
    val reason: String,
  ) : DictionaryInstallResult()
}

/**
 * Manages dictionary versioning, integrity checksums, atomic installation validation,
 * and safe rollback across the four Voice Model V3 dictionary profiles.
 */
class DictionaryVersionManager(
  private val dao: DictionaryDao,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val rollbackSnapshots = ConcurrentHashMap<String, DictionaryProfileSnapshot>()

  /**
   * Returns the installed dictionary version for the given profile, or 0 if not yet installed.
   */
  suspend fun getInstalledVersion(languageId: String): Int =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.requireValidProfile(languageId)
      dao.getVersionMetadata(spec.languageId)?.dictionaryVersion ?: 0
    }

  /**
   * Returns full version and capacity metadata for the given profile, or null if empty.
   */
  suspend fun getProfileMetadata(languageId: String): DictionaryVersionEntity? =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.requireValidProfile(languageId)
      dao.getVersionMetadata(spec.languageId)
    }

  /**
   * Returns version metadata for all installed profiles.
   */
  suspend fun getAllInstalledMetadata(): List<DictionaryVersionEntity> =
    withContext(ioDispatcher) {
      dao.getAllVersionMetadata()
    }

  /**
   * Verifies that the actual row counts in `dictionary_words` and `dictionary_phrases`
   * match the recorded `DictionaryVersionEntity` metadata for a profile.
   */
  suspend fun verifyProfileIntegrity(languageId: String): Boolean =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext false
      val metadata = dao.getVersionMetadata(spec.languageId)
      val actualVerifiedWords = dao.countWordsByVerification(spec.languageId, isVerified = true)
      val actualUnverifiedWords = dao.countWordsByVerification(spec.languageId, isVerified = false)
      val actualVerifiedPhrases = dao.countPhrasesByVerification(spec.languageId, isVerified = true)
      val actualUnverifiedPhrases =
        dao.countPhrasesByVerification(spec.languageId, isVerified = false)

      if (metadata == null) {
        return@withContext (actualVerifiedWords + actualUnverifiedWords +
          actualVerifiedPhrases + actualUnverifiedPhrases) == 0
      }

      metadata.verifiedWordCount == actualVerifiedWords &&
        metadata.unverifiedWordCount == actualUnverifiedWords &&
        metadata.verifiedPhraseCount == actualVerifiedPhrases &&
        metadata.unverifiedPhraseCount == actualUnverifiedPhrases &&
        metadata.targetWordCapacity == spec.targetWordCapacity &&
        metadata.targetPhraseCapacity == spec.targetPhraseCapacity
    }

  /**
   * Captures a recoverable snapshot of the current database state for [languageId]
   * before performing an atomic dictionary update.
   */
  suspend fun captureSnapshotForRollback(languageId: String): DictionaryProfileSnapshot =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.requireValidProfile(languageId)
      val snapshot =
        DictionaryProfileSnapshot(
          languageId = spec.languageId,
          metadata = dao.getVersionMetadata(spec.languageId),
          words = dao.getAllWordsForLanguage(spec.languageId),
          phrases = dao.getAllPhrasesForLanguage(spec.languageId),
        )
      rollbackSnapshots[spec.languageId] = snapshot
      snapshot
    }

  /**
   * Rolls back [languageId] to its previously captured snapshot atomically.
   *
   * @return true if a snapshot existed and was restored atomically, false otherwise.
   */
  suspend fun rollbackToPreviousSnapshot(languageId: String): Boolean =
    withContext(ioDispatcher) {
      val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return@withContext false
      val snapshot = rollbackSnapshots[spec.languageId] ?: return@withContext false

      if (snapshot.metadata != null) {
        dao.replaceLanguageDictionaryAtomically(
          languageId = spec.languageId,
          words = snapshot.words,
          phrases = snapshot.phrases,
          versionMetadata = snapshot.metadata,
        )
      } else {
        dao.deleteWordsForLanguage(spec.languageId)
        dao.deletePhrasesForLanguage(spec.languageId)
        dao.deleteVersionMetadata(spec.languageId)
      }
      true
    }

  /**
   * Computes a deterministic SHA-256 checksum over deduplicated words and phrases
   * for integrity verification.
   */
  fun computeBatchChecksum(
    languageId: String,
    dictionaryVersion: Int,
    words: List<DictionaryWordEntity>,
    phrases: List<DictionaryPhraseEntity>,
  ): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("$languageId:v$dictionaryVersion|".toByteArray(Charsets.UTF_8))
    words
      .sortedBy { it.normalizedWord }
      .forEach { w ->
        digest.update(
          "W:${w.normalizedWord}=${w.targetOutput}:${w.isVerified}|".toByteArray(Charsets.UTF_8)
        )
      }
    phrases
      .sortedBy { it.normalizedPhrase }
      .forEach { p ->
        digest.update(
          "P:${p.normalizedPhrase}=${p.targetOutputPhrase}:${p.isVerified}|"
            .toByteArray(Charsets.UTF_8)
        )
      }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
}
