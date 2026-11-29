package com.example.voice.v3.dataset

import androidx.compose.runtime.Immutable
import com.example.voice.v3.DictionaryInstallResult
import com.example.voice.v3.DictionaryManager
import com.example.voice.v3.DictionaryPhraseEntity
import com.example.voice.v3.DictionaryProfileSpec
import com.example.voice.v3.DictionaryWordEntity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Common interface implemented by each of the four Voice Model V3 profile dataset providers:
 * - [ChittagonianDatasetProvider] (`ctg` -> Roman Chittagonian)
 * - [StandardBengaliDatasetProvider] (`bn` -> Bengali Unicode)
 * - [BanglishDatasetProvider] (`banglish` -> Roman Banglish)
 * - [HindiHinglishDatasetProvider] (`hinglish` -> Roman Hinglish)
 */
interface ProfileDatasetProvider {
  val profileSpec: DictionaryProfileSpec
  val datasetVersion: Int

  /** Returns 100% linguistically verified words (`isVerified = true`). */
  fun getVerifiedWords(): List<DictionaryWordEntity>

  /** Returns 100% linguistically verified conversational phrases (`isVerified = true`). */
  fun getVerifiedPhrases(): List<DictionaryPhraseEntity>

  /** Returns isolated unverified candidate words (`isVerified = false`) for staging/audit only. */
  fun getUnverifiedCandidateWords(): List<DictionaryWordEntity>

  /** Returns isolated unverified candidate phrases (`isVerified = false`) for staging/audit only. */
  fun getUnverifiedCandidatePhrases(): List<DictionaryPhraseEntity>
}

/**
 * Summary report of dataset validation and verified vs. unverified record counts
 * for a single [DictionaryProfileSpec].
 */
@Immutable
data class ProfileDatasetAuditReport(
  val profileSpec: DictionaryProfileSpec,
  val datasetVersion: Int,
  val verifiedWordCount: Int,
  val unverifiedWordCount: Int,
  val verifiedPhraseCount: Int,
  val unverifiedPhraseCount: Int,
  val duplicateWordKeyCount: Int,
  val duplicatePhraseKeyCount: Int,
  val invalidEntryCount: Int,
  val isValid: Boolean,
) {
  val totalVerifiedEntries: Int
    get() = verifiedWordCount + verifiedPhraseCount

  val totalUnverifiedEntries: Int
    get() = unverifiedWordCount + unverifiedPhraseCount
}

/**
 * Central catalog and atomic installer for Voice Model V3 Phase 2 dictionary datasets.
 *
 * Enforces:
 * - Strict language isolation across `ctg`, `bn`, `banglish`, and `hinglish`.
 * - Strict separation between verified linguistic data (`isVerified = true`) and
 *   unverified staging candidates (`isVerified = false`).
 * - Zero duplicate keys, zero blank keys/outputs, and strict capacity bounds.
 * - Non-blocking background installation on [Dispatchers.IO] via [DictionaryManager].
 */
object VoiceV3DatasetCatalog {

  val providers: List<ProfileDatasetProvider> =
    listOf(
      ChittagonianDatasetProvider,
      StandardBengaliDatasetProvider,
      BanglishDatasetProvider,
      HindiHinglishDatasetProvider,
    )

  fun getProvider(languageId: String): ProfileDatasetProvider? {
    val spec = DictionaryProfileSpec.fromLanguageId(languageId) ?: return null
    return providers.firstOrNull { it.profileSpec == spec }
  }

  /**
   * Audits all 4 profile datasets for duplicate prevention, verification flag separation,
   * non-empty keys/outputs, language isolation, and target capacity compliance.
   */
  fun auditAllProfiles(): List<ProfileDatasetAuditReport> {
    return providers.map { provider -> auditProvider(provider) }
  }

  fun auditProvider(provider: ProfileDatasetProvider): ProfileDatasetAuditReport {
    val spec = provider.profileSpec
    val verifiedWords = provider.getVerifiedWords()
    val unverifiedWords = provider.getUnverifiedCandidateWords()
    val verifiedPhrases = provider.getVerifiedPhrases()
    val unverifiedPhrases = provider.getUnverifiedCandidatePhrases()

    val allWords = verifiedWords + unverifiedWords
    val allPhrases = verifiedPhrases + unverifiedPhrases

    val seenWordKeys = HashSet<String>(allWords.size)
    var duplicateWords = 0
    for (w in allWords) {
      val norm = w.normalizedWord.trim().lowercase()
      if (!seenWordKeys.add(norm)) {
        duplicateWords++
      }
    }

    val seenPhraseKeys = HashSet<String>(allPhrases.size)
    var duplicatePhrases = 0
    for (p in allPhrases) {
      val norm = p.normalizedPhrase.trim().lowercase()
      if (!seenPhraseKeys.add(norm)) {
        duplicatePhrases++
      }
    }

    var invalidCount = 0
    for (w in verifiedWords) {
      if (w.languageId != spec.languageId ||
        !w.isVerified ||
        w.normalizedWord.isBlank() ||
        w.nativeWord.isBlank() ||
        w.targetOutput.isBlank()
      ) {
        invalidCount++
      }
    }
    for (w in unverifiedWords) {
      if (w.languageId != spec.languageId ||
        w.isVerified ||
        w.normalizedWord.isBlank() ||
        w.nativeWord.isBlank() ||
        w.targetOutput.isBlank()
      ) {
        invalidCount++
      }
    }
    for (p in verifiedPhrases) {
      if (p.languageId != spec.languageId ||
        !p.isVerified ||
        p.normalizedPhrase.isBlank() ||
        p.anchorWord.isBlank() ||
        p.tokenCount < 2 ||
        p.targetOutputPhrase.isBlank()
      ) {
        invalidCount++
      }
    }
    for (p in unverifiedPhrases) {
      if (p.languageId != spec.languageId ||
        p.isVerified ||
        p.normalizedPhrase.isBlank() ||
        p.anchorWord.isBlank() ||
        p.tokenCount < 2 ||
        p.targetOutputPhrase.isBlank()
      ) {
        invalidCount++
      }
    }

    val withinCapacity =
      allWords.size <= spec.targetWordCapacity && allPhrases.size <= spec.targetPhraseCapacity

    val isValid =
      duplicateWords == 0 &&
        duplicatePhrases == 0 &&
        invalidCount == 0 &&
        withinCapacity &&
        verifiedWords.isNotEmpty() &&
        verifiedPhrases.isNotEmpty()

    return ProfileDatasetAuditReport(
      profileSpec = spec,
      datasetVersion = provider.datasetVersion,
      verifiedWordCount = verifiedWords.size,
      unverifiedWordCount = unverifiedWords.size,
      verifiedPhraseCount = verifiedPhrases.size,
      unverifiedPhraseCount = unverifiedPhrases.size,
      duplicateWordKeyCount = duplicateWords,
      duplicatePhraseKeyCount = duplicatePhrases,
      invalidEntryCount = invalidCount,
      isValid = isValid,
    )
  }

  /**
   * Atomically installs a single profile's dataset into [dictionaryManager] on [ioDispatcher].
   *
   * By default ([includeUnverifiedCandidates] = false), ONLY verified (`isVerified = true`)
   * words and phrases are installed into the database. When [includeUnverifiedCandidates] = true,
   * unverified staging records (`isVerified = false`) are also inserted with `is_verified = 0`
   * so they remain strictly isolated from verified runtime queries.
   */
  suspend fun installProfileDatasetAtomically(
    dictionaryManager: DictionaryManager,
    languageId: String,
    includeUnverifiedCandidates: Boolean = false,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  ): DictionaryInstallResult =
    withContext(ioDispatcher) {
      val provider =
        getProvider(languageId)
          ?: return@withContext DictionaryInstallResult.Rejected(
            languageId = languageId,
            reason = "No dataset provider registered for languageId '$languageId'",
          )

      val audit = auditProvider(provider)
      if (!audit.isValid) {
        return@withContext DictionaryInstallResult.Rejected(
          languageId = provider.profileSpec.languageId,
          reason =
            "Dataset audit failed for '${provider.profileSpec.languageId}': " +
              "duplicateWords=${audit.duplicateWordKeyCount}, " +
              "duplicatePhrases=${audit.duplicatePhraseKeyCount}, " +
              "invalidEntries=${audit.invalidEntryCount}",
        )
      }

      val words =
        if (includeUnverifiedCandidates) {
          provider.getVerifiedWords() + provider.getUnverifiedCandidateWords()
        } else {
          provider.getVerifiedWords()
        }
      val phrases =
        if (includeUnverifiedCandidates) {
          provider.getVerifiedPhrases() + provider.getUnverifiedCandidatePhrases()
        } else {
          provider.getVerifiedPhrases()
        }

      dictionaryManager.installProfileBatchAtomically(
        languageId = provider.profileSpec.languageId,
        dictionaryVersion = provider.datasetVersion,
        words = words,
        phrases = phrases,
      )
    }

  /**
   * Atomically installs all four Voice Model V3 profile datasets into [dictionaryManager]
   * on [ioDispatcher].
   */
  suspend fun installAllProfilesAtomically(
    dictionaryManager: DictionaryManager,
    includeUnverifiedCandidates: Boolean = false,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  ): Map<String, DictionaryInstallResult> =
    withContext(ioDispatcher) {
      val results = LinkedHashMap<String, DictionaryInstallResult>(providers.size)
      for (provider in providers) {
        val langId = provider.profileSpec.languageId
        results[langId] =
          installProfileDatasetAtomically(
            dictionaryManager = dictionaryManager,
            languageId = langId,
            includeUnverifiedCandidates = includeUnverifiedCandidates,
            ioDispatcher = ioDispatcher,
          )
      }
      results
    }
}
