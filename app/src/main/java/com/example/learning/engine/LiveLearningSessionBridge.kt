package com.example.learning.engine

import android.content.Context
import android.view.inputmethod.EditorInfo
import com.example.emoji.EmojiTextUtil
import com.example.language.LanguageManager
import com.example.learning.privacy.DirectBootGuard
import com.example.learning.privacy.SensitiveTokenFilter
import com.example.learning.storage.PersonalLearningRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Lightweight, privacy-first live typing bridge connecting [com.example.ime.PersonalKeyboardService]
 * to [OfflineLearningEngine] (v2.0.5 Phase 3.1).
 *
 * Guarantees:
 * - Zero overhead when Personal Learning is OFF (default): never allocates SQLCipher/Keystore
 *   resources, never launches coroutines, and never buffers text.
 * - Never logs raw user text, words, or phrases.
 * - Strictly honors user consent, Direct Boot unlock status, sensitive field exclusions, and
 *   [SensitiveTokenFilter] before dispatching any asynchronous write off the Main Thread.
 * - Tracks a bounded rolling window of up to 3 recent safe words in the current sentence and
 *   language so 2-word (bigram) and 3-word (trigram) contextual phrases are persisted to the
 *   existing encrypted `learned_phrases` table without ever capturing full sentences or crossing
 *   redacted sensitive tokens, sentence boundaries, field switches, or language changes.
 */
internal class LiveLearningSessionBridge(
  context: Context,
  private val consentStore: PersonalLearningConsentStore = PersonalLearningConsentStore.getInstance(context),
  private val engineFactory: () -> OfflineLearningEngine = {
    OfflineLearningEngine(
      context = context.applicationContext ?: context,
      consentStore = consentStore,
    )
  },
  private val clock: () -> Long = { System.currentTimeMillis() },
  private val duplicateCommitWindowMs: Long = PersonalLearningScoring.DEFAULT_DUPLICATE_COMMIT_WINDOW_MS,
) {

  private val appContext: Context = context.applicationContext ?: context
  private val engineLock = Any()

  @Volatile private var lazyEngine: OfflineLearningEngine? = null
  @Volatile internal var engineOverride: OfflineLearningEngine? = null
  @Volatile internal var lastLaunchedJob: kotlinx.coroutines.Job? = null

  private val activeWordBuffer = StringBuilder(32)
  private val recentCommittedWords = ArrayDeque<String>(MAX_CONTEXT_WINDOW_WORDS + 1)
  private var activeContextLanguageId: String? = null
  private var lastCommittedTokenForEditCorrection: String = ""
  private var isEditingLastCommittedToken: Boolean = false
  private var phraseObservationsInCurrentMessage: Int = 0

  // Duplicate commit callback protection (prevents double-counted frequency from duplicate IME callbacks)
  private var lastDispatchedLangId: String = ""
  private var lastDispatchedNormToken: String = ""
  private var lastDispatchedAtMs: Long = Long.MIN_VALUE
  private var lastDispatchedEventId: String? = null

  internal suspend fun awaitPendingLearningForTests() {
    while (true) {
      val job = lastLaunchedJob ?: break
      job.join()
      if (lastLaunchedJob === job) break
    }
  }

  /**
   * Fast O(1) synchronous check used on the hot typing path.
   * Returns `false` immediately whenever consent is OFF (default), paused, Direct Boot is locked,
   * the active field is sensitive, or the current language is disabled.
   */
  fun isActiveFor(languageId: String, isSensitiveField: Boolean): Boolean {
    if (isSensitiveField) return false
    val effectiveConsent = engineOverride?.consentStore ?: consentStore
    return effectiveConsent.isActiveForLanguage(languageId)
  }

  /**
   * Reloads persisted consent flags from backup-excluded `personal_learning_prefs.xml` once the
   * device is unlocked (Direct Boot safe) and invalidates any cached suggestion snapshots if an
   * engine instance is already loaded (e.g. after returning from the Personal Learning Dashboard).
   */
  fun reloadConsentIfUnlocked() {
    (engineOverride?.consentStore ?: consentStore).reloadIfUnlocked()
    (engineOverride ?: lazyEngine)?.invalidateSuggestionCache()
  }

  /**
   * Non-initializing O(1) lookup of the active engine's mutation generation counter.
   * Returns `0L` if no engine has been instantiated yet.
   */
  fun peekMutationGeneration(): Long {
    return (engineOverride ?: lazyEngine)?.getMutationGeneration() ?: 0L
  }

  /**
   * Appends a directly committed character sequence into the active learning token buffer strictly
   * when Personal Learning is active for [languageId].
   *
   * Keeps punctuation/symbols (such as `@`, `:`, `/`, `.`) attached to the active token so emails,
   * URLs, domains, and alphanumeric codes reach [SensitiveTokenFilter] intact on commit instead of
   * being split into harmless-looking fragments.
   */
  fun onDirectCharCommitted(
    charText: String,
    languageId: String,
    isSensitiveField: Boolean,
    editorInfo: EditorInfo?,
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
  ) {
    if (charText.isEmpty()) return
    if (!isActiveFor(languageId, isSensitiveField)) {
      resetSessionBuffers()
      return
    }
    ensureContextLanguage(languageId)

    if (charText.all { it.isWhitespace() }) {
      val flushed = consumeActiveWordBuffer()
      if (flushed.isNotEmpty()) {
        recordCommittedToken(
          rawToken = flushed,
          languageId = languageId,
          isSensitiveField = isSensitiveField,
          editorInfo = editorInfo,
          scope = scope,
          dispatcher = dispatcher,
          acceptedFromSuggestion = false,
          forceResetSentenceContextAfter = charText.contains('\n'),
        )
      } else if (charText.contains('\n')) {
        recentCommittedWords.clear()
      }
      return
    }

    if (activeWordBuffer.length + charText.length <= MAX_ACTIVE_BUFFER_CHARS) {
      activeWordBuffer.append(charText)
    } else {
      // Overlong uninterrupted sequence (e.g., pasted URL/token) cannot be a valid word
      activeWordBuffer.clear()
      recentCommittedWords.clear()
    }
  }

  /**
   * Mirrors a single-step backspace on the active learning token buffer when learning is enabled.
   *
   * If the user deletes past the active word buffer into the last committed token (e.g., immediately
   * after a finalized voice commit or space commit), transitions into edit-correction mode so the
   * user's manual replacement or suggestion selection can be learned cleanly without stitching
   * half-deleted fragments into false phrases.
   */
  fun onBackspace(
    languageId: String,
    isSensitiveField: Boolean,
    deletedSelection: Boolean,
    remainingActiveTokenBeforeCursor: String = "",
  ) {
    if (deletedSelection || !isActiveFor(languageId, isSensitiveField)) {
      resetSessionBuffers()
      return
    }
    if (activeWordBuffer.isNotEmpty()) {
      val charsToDelete =
        EmojiTextUtil.calculateGraphemeLengthToDelete(activeWordBuffer.toString())
          .coerceAtLeast(1)
          .coerceAtMost(activeWordBuffer.length)
      activeWordBuffer.delete(activeWordBuffer.length - charsToDelete, activeWordBuffer.length)
      if (remainingActiveTokenBeforeCursor.isNotEmpty() && activeWordBuffer.toString() != remainingActiveTokenBeforeCursor) {
        activeWordBuffer.clear()
        if (remainingActiveTokenBeforeCursor.length <= MAX_ACTIVE_BUFFER_CHARS) {
          activeWordBuffer.append(remainingActiveTokenBeforeCursor)
        }
      }
    } else {
      if (lastCommittedTokenForEditCorrection.isNotEmpty()) {
        isEditingLastCommittedToken = true
        if (recentCommittedWords.isNotEmpty()) {
          val tail = recentCommittedWords.last()
          if (
            PersonalLearningRepository.normalizeLearningToken(tail) ==
              PersonalLearningRepository.normalizeLearningToken(lastCommittedTokenForEditCorrection)
          ) {
            recentCommittedWords.removeLast()
          } else {
            recentCommittedWords.clear()
          }
        }
        if (
          remainingActiveTokenBeforeCursor.isNotEmpty() &&
            remainingActiveTokenBeforeCursor.length <= MAX_ACTIVE_BUFFER_CHARS
        ) {
          activeWordBuffer.append(remainingActiveTokenBeforeCursor)
        }
      } else {
        recentCommittedWords.clear()
      }
    }
  }

  /**
   * Returns and clears the currently buffered active token (used on Space, Enter, or suggestion
   * replacement).
   */
  fun consumeActiveWordBuffer(): String {
    if (activeWordBuffer.isEmpty()) return ""
    val value = activeWordBuffer.toString()
    activeWordBuffer.clear()
    return value
  }

  /**
   * Peeks at the currently buffered active token without mutating it.
   */
  fun peekActiveWordBuffer(): String = activeWordBuffer.toString()

  /**
   * Returns a snapshot of the bounded rolling window of up to 3 recent safe words in the current
   * sentence and language (or empty list if Personal Learning is inactive for [languageId]).
   */
  fun peekRecentCommittedWords(languageId: String): List<String> {
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    if (activeContextLanguageId != null && activeContextLanguageId != normalizedLang) {
      return emptyList()
    }
    return recentCommittedWords.toList()
  }

  /**
   * Queries bounded personal learning suggestions (approved corrections, contextual 2-word/3-word
   * phrases, and learned vocabulary) off the Main Thread for [SmartSuggestionEngine].
   *
   * Strictly returns an empty [PersonalSuggestionContext] without touching or initializing
   * [OfflineLearningEngine] whenever Personal Learning is OFF, paused, disabled for [languageId],
   * Direct Boot is locked, or [isSensitiveField] is true.
   */
  suspend fun queryPersonalSuggestionContext(
    languageId: String,
    activeToken: String,
    previousWordsOverride: List<String>? = null,
    isSensitiveField: Boolean,
    editorInfo: EditorInfo?,
    limit: Int = OfflineLearningEngine.DEFAULT_CANDIDATE_LIMIT,
  ): PersonalSuggestionContext {
    if (!isActiveFor(languageId, isSensitiveField)) {
      return PersonalSuggestionContext()
    }
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    val effectivePrevWords =
      if (!previousWordsOverride.isNullOrEmpty()) {
        previousWordsOverride
      } else {
        peekRecentCommittedWords(normalizedLang)
      }
    val engine = getOrCreateEngine()
    return runCatching {
      engine.queryPersonalSuggestionContext(
        languageId = normalizedLang,
        activeToken = activeToken,
        previousWords = effectivePrevWords,
        isSensitiveField = isSensitiveField,
        editorInfo = editorInfo,
        limit = limit,
      )
    }.getOrDefault(PersonalSuggestionContext())
  }

  /**
   * Records a normally committed word (e.g., on Space, Enter, or phonetic boundary) and any
   * resulting contextual 2-word / 3-word short phrases asynchronously off the Main Thread.
   *
   * If the user just backspaced into the previously committed token (such as editing the last word
   * of a voice dictation) and committed a replacement word, also records a user-approved correction
   * (`lastCommittedToken -> cleanedWord`) without duplicating or falsifying learning records.
   */
  fun recordCommittedToken(
    rawToken: String,
    languageId: String,
    isSensitiveField: Boolean,
    editorInfo: EditorInfo?,
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    acceptedFromSuggestion: Boolean = false,
    forceResetSentenceContextAfter: Boolean = false,
    commitEventId: String? = null,
    allowImmediateRepeat: Boolean = false,
  ) {
    if (!isActiveFor(languageId, isSensitiveField)) {
      resetSessionBuffers()
      return
    }
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    ensureContextLanguage(normalizedLang)

    val (cleanedWord, isSentenceEnd) = extractTokenAndSentenceBoundary(rawToken)
    if (cleanedWord.isEmpty()) {
      isEditingLastCommittedToken = false
      if (isSentenceEnd || forceResetSentenceContextAfter) {
        recentCommittedWords.clear()
        lastCommittedTokenForEditCorrection = ""
        phraseObservationsInCurrentMessage = 0
      }
      return
    }

    // Synchronous safety check before touching contextual history: if a token is rejected
    // (sensitive secret, OTP, email, URL, or too short), clear context so adjacent safe words
    // never bridge across a redacted or skipped token.
    val tokenDecision = SensitiveTokenFilter.evaluateToken(cleanedWord)
    if (!tokenDecision.allowed) {
      recentCommittedWords.clear()
      lastCommittedTokenForEditCorrection = ""
      isEditingLastCommittedToken = false
      return
    }

    val editedOriginalCandidate =
      if (isEditingLastCommittedToken && lastCommittedTokenForEditCorrection.isNotEmpty()) {
        lastCommittedTokenForEditCorrection
      } else {
        ""
      }
    isEditingLastCommittedToken = false

    val normOrig = PersonalLearningRepository.normalizeLearningToken(editedOriginalCandidate)
    val normCleaned = PersonalLearningRepository.normalizeLearningToken(cleanedWord)
    val isManualEditCorrection =
      normOrig.isNotEmpty() &&
        normCleaned.isNotEmpty() &&
        normOrig != normCleaned &&
        SensitiveTokenFilter.isSafeTokenToLearn(editedOriginalCandidate)
    val isUnchangedRecommitOfEditedWord =
      normOrig.isNotEmpty() && normOrig == normCleaned

    // Guard against duplicate IME commit callbacks firing twice for the exact same committed token.
    val nowMs = clock()
    if (!isManualEditCorrection && !allowImmediateRepeat) {
      val isSameEventId = !commitEventId.isNullOrBlank() && commitEventId == lastDispatchedEventId
      val isRapidDuplicateCallback =
        duplicateCommitWindowMs > 0L &&
          lastDispatchedLangId == normalizedLang &&
          lastDispatchedNormToken == normCleaned &&
          lastDispatchedAtMs != Long.MIN_VALUE &&
          (nowMs - lastDispatchedAtMs) in 0L..duplicateCommitWindowMs
      if (isSameEventId || isRapidDuplicateCallback) {
        if (isSentenceEnd || forceResetSentenceContextAfter) {
          recentCommittedWords.clear()
          lastCommittedTokenForEditCorrection = ""
          phraseObservationsInCurrentMessage = 0
        }
        return
      }
    }

    appendToContextWindow(cleanedWord)
    lastCommittedTokenForEditCorrection = cleanedWord

    val engine = getOrCreateEngine()
    val maxPhrasesPerMessage = engine.qualificationPolicy.maxPhrasesPerUtterance
    val sequenceSnapshot =
      if (recentCommittedWords.size >= 2 && phraseObservationsInCurrentMessage < maxPhrasesPerMessage) {
        phraseObservationsInCurrentMessage++
        recentCommittedWords.toList()
      } else {
        emptyList()
      }

    if (isSentenceEnd || forceResetSentenceContextAfter) {
      recentCommittedWords.clear()
      lastCommittedTokenForEditCorrection = ""
      phraseObservationsInCurrentMessage = 0
    }

    // If the user backspaced into the last committed token and re-typed the exact same word
    // unchanged, avoid inflating its word frequency count with a duplicate commit write.
    if (isUnchangedRecommitOfEditedWord) {
      return
    }

    lastDispatchedLangId = normalizedLang
    lastDispatchedNormToken = normCleaned
    lastDispatchedAtMs = nowMs
    lastDispatchedEventId = commitEventId

    val previousJob = lastLaunchedJob
    lastLaunchedJob =
      scope.launch(dispatcher) {
        previousJob?.join()
        runCatching {
          if (isManualEditCorrection) {
            engine.recordApprovedCorrection(
              languageId = normalizedLang,
              rawOriginalToken = editedOriginalCandidate,
              rawCorrectedToken = cleanedWord,
              editorInfo = editorInfo,
            )
          } else {
            engine.recordCommittedWord(
              languageId = normalizedLang,
              rawWord = cleanedWord,
              editorInfo = editorInfo,
              acceptedFromSuggestion = acceptedFromSuggestion,
              commitEventId = commitEventId,
            )
          }
          if (sequenceSnapshot.size >= 2) {
            engine.recordWordSequence(
              languageId = normalizedLang,
              recentCommittedWords = sequenceSnapshot,
              editorInfo = editorInfo,
            )
          }
        }
      }
  }

  private data class PendingVoiceObservation(
    val word: String,
    val sequenceSnapshot: List<String>,
  )

  /**
   * Records a finalized, successfully committed Voice Typing V3 transcript (v2.0.5 Phase 4 +
   * Two-Stage Learning Optimization).
   *
   * Privacy & Performance Guarantees:
   * - Called ONLY after the final voice transcript has been committed to a valid InputConnection.
   * - Never invoked for interim/partial speech recognition results.
   * - Fast O(1) no-op when Personal Learning is OFF (default), paused, Direct Boot is locked, or
   *   the active field is sensitive / incognito.
   * - Never stores the raw full sentence or raw voice transcript in the database: splits the
   *   committed utterance into individual words, validates each word through [SensitiveTokenFilter],
   *   caps phrase observations per utterance to avoid exploding long messages into every possible
   *   combination, and dispatches the entire utterance in a SINGLE off-Main-Thread coroutine.
   */
  fun recordCommittedVoiceTranscript(
    committedTranscript: String,
    languageId: String,
    isSensitiveField: Boolean,
    editorInfo: EditorInfo?,
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
  ) {
    activeWordBuffer.clear()
    isEditingLastCommittedToken = false
    if (!isActiveFor(languageId, isSensitiveField)) {
      resetSessionBuffers()
      return
    }
    val trimmed = committedTranscript.trim()
    if (trimmed.isEmpty()) return

    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    ensureContextLanguage(normalizedLang)

    // Pre-screen the entire trimmed utterance for structured multi-token sensitive patterns
    // (such as spaced credit card numbers or spaced international phone numbers) before tokenizing.
    val wholeDecision = SensitiveTokenFilter.evaluatePhrase(trimmed)
    if (
      !wholeDecision.allowed &&
        (wholeDecision.rejectionReason == com.example.learning.privacy.TokenRejectionReason.CREDIT_CARD_OR_PAYMENT ||
          wholeDecision.rejectionReason == com.example.learning.privacy.TokenRejectionReason.PHONE_NUMBER ||
          wholeDecision.rejectionReason == com.example.learning.privacy.TokenRejectionReason.OTP_OR_NUMERIC_CODE ||
          wholeDecision.rejectionReason == com.example.learning.privacy.TokenRejectionReason.API_KEY_OR_AUTH_TOKEN)
    ) {
      recentCommittedWords.clear()
      lastCommittedTokenForEditCorrection = ""
      phraseObservationsInCurrentMessage = 0
      return
    }

    val engine = getOrCreateEngine()
    val maxPhrasesPerMessage = engine.qualificationPolicy.maxPhrasesPerUtterance
    val observations = ArrayList<PendingVoiceObservation>()

    val lines = trimmed.split('\n')
    for ((lineIdx, line) in lines.withIndex()) {
      val rawTokens = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
      for (rawToken in rawTokens) {
        val (cleanedWord, isSentenceEnd) = extractTokenAndSentenceBoundary(rawToken)
        if (cleanedWord.isEmpty()) {
          if (isSentenceEnd) {
            recentCommittedWords.clear()
            lastCommittedTokenForEditCorrection = ""
            phraseObservationsInCurrentMessage = 0
          }
          continue
        }

        val tokenDecision = SensitiveTokenFilter.evaluateToken(cleanedWord)
        if (!tokenDecision.allowed) {
          recentCommittedWords.clear()
          lastCommittedTokenForEditCorrection = ""
          continue
        }

        appendToContextWindow(cleanedWord)
        lastCommittedTokenForEditCorrection = cleanedWord
        val sequenceSnapshot =
          if (recentCommittedWords.size >= 2 && phraseObservationsInCurrentMessage < maxPhrasesPerMessage) {
            phraseObservationsInCurrentMessage++
            recentCommittedWords.toList()
          } else {
            emptyList()
          }
        observations.add(PendingVoiceObservation(word = cleanedWord, sequenceSnapshot = sequenceSnapshot))

        if (isSentenceEnd) {
          recentCommittedWords.clear()
          lastCommittedTokenForEditCorrection = ""
          phraseObservationsInCurrentMessage = 0
        }
      }
      if (lineIdx < lines.lastIndex) {
        onSentenceBoundary()
      }
    }

    if (observations.isEmpty()) return

    val previousJob = lastLaunchedJob
    lastLaunchedJob =
      scope.launch(dispatcher) {
        previousJob?.join()
        for (obs in observations) {
          runCatching {
            engine.recordCommittedWord(
              languageId = normalizedLang,
              rawWord = obs.word,
              editorInfo = editorInfo,
              acceptedFromSuggestion = false,
            )
            if (obs.sequenceSnapshot.size >= 2) {
              engine.recordWordSequence(
                languageId = normalizedLang,
                recentCommittedWords = obs.sequenceSnapshot,
                editorInfo = editorInfo,
              )
            }
          }
        }
      }
  }

  /**
   * Records a suggestion selection from the suggestion strip.
   *
   * - If the user tapped a completion/correction that replaces a different typed token (or replaces
   *   a backspaced/edited voice token) (`!isNextWordPrediction && normalized(original) != normalized(selected)`),
   *   records an approved correction (`recordApprovedCorrection`, which also records `selected` as an
   *   accepted word) plus contextual phrase update.
   * - Otherwise records each selected word with `acceptedFromSuggestion = true` plus contextual
   *   phrase update.
   */
  fun recordSuggestionSelection(
    languageId: String,
    originalTypedToken: String,
    selectedText: String,
    isNextWordPrediction: Boolean,
    isSensitiveField: Boolean,
    editorInfo: EditorInfo?,
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
  ) {
    activeWordBuffer.clear()
    if (!isActiveFor(languageId, isSensitiveField)) {
      resetSessionBuffers()
      return
    }
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    ensureContextLanguage(normalizedLang)

    val selectedWords = selectedText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (selectedWords.isEmpty()) return

    val effectiveOriginalToken =
      if (isEditingLastCommittedToken && lastCommittedTokenForEditCorrection.isNotEmpty()) {
        lastCommittedTokenForEditCorrection
      } else {
        originalTypedToken
      }
    isEditingLastCommittedToken = false

    if (!isNextWordPrediction && selectedWords.size == 1 && effectiveOriginalToken.isNotBlank()) {
      val (cleanedOriginal, _) = extractTokenAndSentenceBoundary(effectiveOriginalToken)
      val (cleanedSelected, isSentenceEnd) = extractTokenAndSentenceBoundary(selectedWords[0])
      val normOriginal = PersonalLearningRepository.normalizeLearningToken(cleanedOriginal)
      val normSelected = PersonalLearningRepository.normalizeLearningToken(cleanedSelected)

      if (
        normOriginal.isNotEmpty() &&
          normSelected.isNotEmpty() &&
          normOriginal != normSelected &&
          SensitiveTokenFilter.isSafeTokenToLearn(cleanedOriginal) &&
          SensitiveTokenFilter.isSafeTokenToLearn(cleanedSelected)
      ) {
        appendToContextWindow(cleanedSelected)
        lastCommittedTokenForEditCorrection = cleanedSelected
        val sequenceSnapshot =
          if (recentCommittedWords.size >= 2) recentCommittedWords.toList() else emptyList()
        if (isSentenceEnd) {
          recentCommittedWords.clear()
          lastCommittedTokenForEditCorrection = ""
        }
        val engine = getOrCreateEngine()
        val previousJob = lastLaunchedJob
        lastLaunchedJob =
          scope.launch(dispatcher) {
            previousJob?.join()
            runCatching {
              engine.recordApprovedCorrection(
                languageId = normalizedLang,
                rawOriginalToken = cleanedOriginal,
                rawCorrectedToken = cleanedSelected,
                editorInfo = editorInfo,
              )
              if (sequenceSnapshot.size >= 2) {
                engine.recordWordSequence(
                  languageId = normalizedLang,
                  recentCommittedWords = sequenceSnapshot,
                  editorInfo = editorInfo,
                )
              }
            }
          }
        return
      }
    }

    for (word in selectedWords) {
      recordCommittedToken(
        rawToken = word,
        languageId = normalizedLang,
        isSensitiveField = isSensitiveField,
        editorInfo = editorInfo,
        scope = scope,
        dispatcher = dispatcher,
        acceptedFromSuggestion = true,
      )
    }
  }

  /**
   * Marks an explicit sentence boundary (e.g., double-space period or standalone sentence-ending
   * punctuation) without losing any already-committed words.
   */
  fun onSentenceBoundary() {
    activeWordBuffer.clear()
    recentCommittedWords.clear()
    lastCommittedTokenForEditCorrection = ""
    isEditingLastCommittedToken = false
    phraseObservationsInCurrentMessage = 0
  }

  /**
   * Clears in-memory active token and contextual phrase buffers (called on field switch, cursor
   * jump, language change, sensitive field entry, window hide, or input finish).
   */
  fun resetSessionBuffers() {
    activeWordBuffer.clear()
    recentCommittedWords.clear()
    activeContextLanguageId = null
    lastCommittedTokenForEditCorrection = ""
    isEditingLastCommittedToken = false
    phraseObservationsInCurrentMessage = 0
  }

  /**
   * Exposes whether an underlying [OfflineLearningEngine] instance has been lazily created or
   * whether its encrypted storage has been initialized. Used to verify zero eager DB activation
   * while Personal Learning is OFF.
   */
  fun isEngineOrStorageInitialized(): Boolean {
    val override = engineOverride
    if (override != null) return override.isStorageInitialized()
    val created = lazyEngine ?: return false
    return created.isStorageInitialized()
  }

  /**
   * Safely closes the lazily created [OfflineLearningEngine] off the Main Thread (never closes a
   * test-injected [engineOverride] owned by a test harness).
   */
  fun closeOwnedEngineAsync(dispatcher: CoroutineDispatcher = Dispatchers.IO) {
    resetSessionBuffers()
    val ownedToClose =
      synchronized(engineLock) {
        val current = lazyEngine
        lazyEngine = null
        current
      } ?: return
    if (!DirectBootGuard.isUserUnlocked(appContext)) return
    CoroutineScope(dispatcher).launch {
      runCatching { ownedToClose.close() }
    }
  }

  private fun getOrCreateEngine(): OfflineLearningEngine {
    engineOverride?.let { return it }
    return lazyEngine
      ?: synchronized(engineLock) {
        lazyEngine ?: engineFactory().also { lazyEngine = it }
      }
  }

  private fun ensureContextLanguage(languageId: String) {
    val normalizedLang = LanguageManager.normalizeLanguageId(languageId)
    if (activeContextLanguageId != null && activeContextLanguageId != normalizedLang) {
      activeWordBuffer.clear()
      recentCommittedWords.clear()
      lastCommittedTokenForEditCorrection = ""
      isEditingLastCommittedToken = false
      phraseObservationsInCurrentMessage = 0
    }
    activeContextLanguageId = normalizedLang
  }

  private fun appendToContextWindow(word: String) {
    recentCommittedWords.addLast(word)
    while (recentCommittedWords.size > MAX_CONTEXT_WINDOW_WORDS) {
      recentCommittedWords.removeFirst()
    }
  }

  companion object {
    private const val MAX_CONTEXT_WINDOW_WORDS = 3
    private const val MAX_ACTIVE_BUFFER_CHARS = 64

    private val SENTENCE_END_CHARS = setOf('.', '!', '?', '।', '॥')
    private val TRAILING_WRAPPERS = setOf(',', ';', ':', ')', ']', '"', '”', '’', '»')
    private val LEADING_WRAPPERS = setOf('(', '[', '"', '“', '‘', '«')

    fun isSentenceBoundaryText(text: String): Boolean {
      return text.any { it in SENTENCE_END_CHARS || it == '\n' }
    }

    /**
     * Strips ONLY safe outer punctuation wrappers from a single committed token while preserving
     * emails (`@`), URLs (`://`), domains (`example.com`), and IP/numeric tokens completely intact
     * so [SensitiveTokenFilter] can reject them reliably.
     *
     * Returns `(cleanedWord, endedSentence)`.
     */
    fun extractTokenAndSentenceBoundary(rawToken: String): Pair<String, Boolean> {
      val trimmed = rawToken.trim()
      if (trimmed.isEmpty()) return "" to false

      // Preserve email / URL / credential-like tokens verbatim for SensitiveTokenFilter rejection
      if (trimmed.contains('@') || trimmed.contains("://")) {
        return trimmed to false
      }

      var start = 0
      var end = trimmed.length
      var endedSentence = false

      while (start < end && trimmed[start] in LEADING_WRAPPERS) {
        start++
      }

      while (end > start) {
        val last = trimmed[end - 1]
        if (last in SENTENCE_END_CHARS) {
          // If there is another '.' earlier in the token (e.g., "example.com." or "192.168.1.1"),
          // do NOT strip '.' so domain/IP detection stays intact.
          if (last == '.' && trimmed.indexOf('.', startIndex = start) < end - 1) {
            break
          }
          endedSentence = true
          end--
        } else if (last in TRAILING_WRAPPERS) {
          // Preserve key:value or bearer:token assignments intact for SensitiveTokenFilter
          if (last == ':' && trimmed.indexOf(':', startIndex = start) < end - 1) {
            break
          }
          end--
        } else {
          break
        }
      }

      val cleaned = if (start < end) trimmed.substring(start, end) else ""
      return cleaned to endedSentence
    }
  }
}
