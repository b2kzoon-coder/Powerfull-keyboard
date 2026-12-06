package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.emoji.EmojiData
import com.example.ime.PersonalKeyboardService
import com.example.settings.KeyboardPreferencesRepository
import com.example.suggestion.SmartSuggestionEngine
import com.example.theme.CustomBackgroundConfig
import com.example.theme.CustomBackgroundPreset
import com.example.theme.CustomKeyboardBackgroundManager
import com.example.voice.VoiceLanguage
import com.example.voice.VoicePostProcessor
import com.example.voice.VoiceRecognitionManager
import com.example.voice.v3.VoiceOutputFormatter
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase2PerformanceOptimizationTest {

  private lateinit var context: Context

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    CustomKeyboardBackgroundManager.clearCache()
    File(context.filesDir, CustomKeyboardBackgroundManager.CUSTOM_BG_FILENAME).delete()
  }

  @After
  fun tearDown() {
    CustomKeyboardBackgroundManager.clearCache()
    EmojiData.trimMemory()
  }

  private fun createSampleImageFile(width: Int = 640, height: Int = 360): File {
    val file = File(context.cacheDir, "phase2_bg_${System.nanoTime()}.jpg")
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    for (y in 0 until height) {
      val color = if (y < height / 2) Color.rgb(32, 120, 220) else Color.rgb(220, 90, 40)
      for (x in 0 until width) {
        bmp.setPixel(x, y, color)
      }
    }
    FileOutputStream(file).use { out ->
      bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
    }
    bmp.recycle()
    return file
  }

  @Test
  fun `1_customBackgroundReusesBitmapAcrossOpacityChangesBoundsLruAndTrimsSafely`() = runBlocking {
    val sampleFile = createSampleImageFile()
    val savedPath = CustomKeyboardBackgroundManager.saveImportedImage(context, Uri.fromFile(sampleFile))
    assertNotNull("Expected 2-pass streaming import to succeed", savedPath)
    val savedFile = File(savedPath!!)

    val cfgBase = CustomBackgroundConfig(
      enabled = true,
      presetId = CustomBackgroundPreset.CUSTOM.id,
      imageFilePath = savedPath,
      opacityPercent = 90,
      blurPercent = 30,
      darkOverlayPercent = 20,
      imageLastModified = savedFile.lastModified(),
    )

    // Cold peek must be non-blocking null before async decode
    assertNull(
      CustomKeyboardBackgroundManager.getCachedRenderableImageBitmap(cfgBase, 480, 240)
    )

    val testDispatcher = StandardTestDispatcher()
    val originalDispatcher = CustomKeyboardBackgroundManager.backgroundDispatcher
    CustomKeyboardBackgroundManager.backgroundDispatcher = testDispatcher
    try {
      // Trigger async decode on testDispatcher
      val scope = TestScope(testDispatcher)
      var decoded1: androidx.compose.ui.graphics.ImageBitmap? = null
      val job = scope.launch {
        decoded1 = CustomKeyboardBackgroundManager.getRenderableImageBitmapAsync(context, cfgBase, 480, 240)
      }
      // Before advancing dispatcher, nothing has decoded synchronously on Main Thread
      assertNull(decoded1)
      testDispatcher.scheduler.advanceUntilIdle()
      job.join()
      assertNotNull("Expected async render to produce ImageBitmap", decoded1)
      assertTrue(CustomKeyboardBackgroundManager.hasCachedBaseBitmap())

      // Changing opacityPercent or darkOverlayPercent must hit exact same cached ImageBitmap (zero duplicate allocations)
      val cfgDifferentOpacity = cfgBase.copy(opacityPercent = 45, darkOverlayPercent = 65)
      val cachedHit =
        CustomKeyboardBackgroundManager.getCachedRenderableImageBitmap(cfgDifferentOpacity, 480, 240)
      assertSame(
        "Opacity/overlay changes must reuse the exact same rendered ImageBitmap",
        decoded1,
        cachedHit,
      )

      // Fill cache with 6 distinct blur levels -> bounded LRU must stay <= 4 entries
      for (blur in listOf(0, 15, 35, 55, 75, 100)) {
        val cfg = cfgBase.copy(blurPercent = blur)
        CustomKeyboardBackgroundManager.getRenderableImageBitmap(context, cfg, 400, 200)
      }
      assertTrue(
        "Render cache entries should be bounded <= 4, got ${CustomKeyboardBackgroundManager.getRenderCacheEntryCount()}",
        CustomKeyboardBackgroundManager.getRenderCacheEntryCount() <= 4,
      )
      assertTrue(
        "Render cache bytes should be positive before trim",
        CustomKeyboardBackgroundManager.getRenderCacheByteSize() > 0L,
      )

      // TRIM_MEMORY_UI_HIDDEN releases rendered variants but keeps decoded base bitmap
      CustomKeyboardBackgroundManager.trimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
      assertEquals(0, CustomKeyboardBackgroundManager.getRenderCacheEntryCount())
      assertEquals(0, CustomKeyboardBackgroundManager.getRenderCacheByteSize())
      assertTrue(CustomKeyboardBackgroundManager.hasCachedBaseBitmap())

      // TRIM_MEMORY_RUNNING_LOW releases base bitmap as well
      CustomKeyboardBackgroundManager.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
      assertFalse(CustomKeyboardBackgroundManager.hasCachedBaseBitmap())
    } finally {
      CustomKeyboardBackgroundManager.backgroundDispatcher = originalDispatcher
      sampleFile.delete()
    }
  }

  @Test
  fun `2_emojiEngineWarmsUpAsynchronouslyPreservesMultilingualSearchAndBoundsCache`() = runBlocking {
    val testDispatcher = StandardTestDispatcher()
    val testScope = TestScope(testDispatcher)

    val warmJob = EmojiData.warmUpSearchIndexAsync(testScope, testDispatcher)
    testDispatcher.scheduler.advanceUntilIdle()
    warmJob?.join()
    assertTrue("Emoji search index should be ready after async warm-up", EmojiData.isSearchIndexReady)

    // Verify English, Bengali, and Hindi searches via async API
    val smileResults = EmojiData.searchUnicodeAsync("smile", dispatcher = testDispatcher)
    val bengaliHeart = EmojiData.searchUnicodeAsync("ভালোবাসা", dispatcher = testDispatcher)
    val hindiHappy = EmojiData.searchUnicodeAsync("खुश", dispatcher = testDispatcher)
    assertTrue("English search 'smile' must return results", smileResults.isNotEmpty())
    assertTrue("Bengali search 'ভালোবাসা' must return results", bengaliHeart.isNotEmpty())
    assertTrue("Hindi search 'खुश' must return results", hindiHappy.isNotEmpty())

    // Populate > 70 distinct queries and verify LRU search cache stays bounded <= 64
    for (i in 0 until 75) {
      EmojiData.searchUnicode("query_$i")
    }
    assertTrue(
      "Emoji search cache must remain bounded <= 64, got ${EmojiData.getSearchCacheSize()}",
      EmojiData.getSearchCacheSize() <= 64,
    )

    // trimMemory clears search cache cleanly without losing index readiness
    EmojiData.trimMemory()
    assertEquals(0, EmojiData.getSearchCacheSize())
    assertTrue(EmojiData.isSearchIndexReady)
  }

  @Test
  fun `3_voicePostProcessorAndFormatterPrecompiledRegexesPreserveExactOutputs`() {
    // Clean Bengali fast-path returns identical string
    val cleanBn = "আমি ভালো আছি"
    assertEquals(cleanBn, VoicePostProcessor.normalizeBengaliUnicode(cleanBn))

    // Bengali question punctuation + clause comma insertion
    val bnQuestion = VoicePostProcessor.process(
      rawText = "তুমি কেমন আছো",
      language = VoiceLanguage.Bangla,
      isFinal = true,
      autoPunctuate = true,
    )
    assertTrue("Expected Bengali question mark, got '$bnQuestion'", bnQuestion.endsWith("?"))

    val bnClause = VoicePostProcessor.process(
      rawText = "আমি বাড়ি গেলাম কিন্তু কেউ ছিল না",
      language = VoiceLanguage.Bangla,
      isFinal = true,
      autoPunctuate = true,
    )
    assertTrue("Expected clause comma before কিন্তু, got '$bnClause'", bnClause.contains(", কিন্তু"))
    assertTrue("Expected Bengali dari at end, got '$bnClause'", bnClause.endsWith("।"))

    // English auto-punctuation & clause comma
    val enClause = VoicePostProcessor.process(
      rawText = "i wanted to come because it was important",
      language = VoiceLanguage.English,
      isFinal = true,
      autoPunctuate = true,
    )
    assertTrue("Expected capitalized sentence with comma and period, got '$enClause'", enClause.startsWith("I ") && enClause.contains(", because") && enClause.endsWith("."))

    // Roman Hindi canonical phrase overrides via precompiled regexes
    val hiFormatted = VoiceOutputFormatter.format(
      rawText = "धन्यवाद मुझे पानी चाहिए",
      language = VoiceLanguage.Hindi,
      isFinal = true,
      autoPunctuate = true,
      romanHinglishOutput = true,
    )
    assertTrue("Expected dhanyavaad normalization, got '$hiFormatted'", hiFormatted.contains("dhanyavaad", ignoreCase = true))
    assertTrue("Expected paani normalization, got '$hiFormatted'", hiFormatted.contains("paani", ignoreCase = true))
    assertTrue("Expected chahiye normalization, got '$hiFormatted'", hiFormatted.contains("chahiye", ignoreCase = true))

    // Streaming merge with precompiled whitespace regex
    val voiceMgr = VoiceRecognitionManager(context = context, onSpeechRecognized = {})
    try {
      assertEquals(
        "hello world today",
        voiceMgr.mergeStreamingText("hello world", "world today"),
      )
    } finally {
      voiceMgr.destroy()
    }
  }

  @Test
  fun `4_voiceRmsAnimationThrottlesReusesSingleAnimatorAndStopsOnWindowHidden`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      val repo = KeyboardPreferencesRepository.getInstance(context)
      repo.setVoiceWaveformAndHaptics(true)

      // Open voice typing state via reflection/internal path or toggle
      val setOpenMethod = PersonalKeyboardService::class.java.getDeclaredMethod("setVoiceTypingOpen", Boolean::class.javaPrimitiveType)
      setOpenMethod.isAccessible = true
      setOpenMethod.invoke(service, true)

      // Rapid burst of 15 RMS callbacks within the same millisecond (small deltas)
      service.handleVoiceRmsChanged(0.50f) // First update -> always accepted
      for (i in 1..14) {
        service.handleVoiceRmsChanged(0.50f + (i * 0.005f)) // Small delta within 40ms -> throttled
      }

      assertTrue(
        "Expected rapid small-delta RMS callbacks to be throttled, dropCount=${service.rmsThrottledDropCount}",
        service.rmsThrottledDropCount >= 10,
      )
      assertEquals(
        "Expected single reusable ValueAnimator instance (zero per-callback allocations)",
        1,
        service.rmsAnimatorAllocationCount,
      )

      // Advance clock past 40ms throttle window and verify animation updates reusing same animator
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(60))
      service.handleVoiceRmsChanged(0.85f)
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
      assertEquals(1, service.rmsAnimatorAllocationCount)
      assertTrue(
        "Expected RMS scale > 1.0f after loud speech update, got ${service.voiceRmsScaleState.value}",
        service.voiceRmsScaleState.value > 1.05f,
      )

      // Hiding window must immediately stop RMS animation and snap scale to 1.0f
      service.onWindowHidden()
      assertEquals(1.0f, service.voiceRmsScaleState.value, 0.001f)
    } finally {
      service.onDestroy()
    }
  }

  @Test
  fun `5_imeLifecycleOnTrimMemoryAndWindowShownAvoidRepeatedWorkAndReleaseMemory`() {
    val service = Robolectric.setupService(PersonalKeyboardService::class.java)
    try {
      // Repeated onWindowShown / onStartInputView must NOT repeatedly reschedule WorkManager
      val initialScheduleCount = service.updateScheduleInvocationCount
      repeat(5) {
        service.onWindowShown()
        service.onStartInputView(null, false)
        service.onWindowHidden()
      }
      assertEquals(
        "WorkManager periodic update scheduling must run at most once per service lifecycle",
        initialScheduleCount,
        service.updateScheduleInvocationCount,
      )

      // Populate caches + lazy translator, then trigger onTrimMemory
      SmartSuggestionEngine.computeSuggestions(
        languageId = com.example.language.LanguageManager.ID_ENGLISH,
        activeToken = "hel",
      )
      EmojiData.searchUnicode("happy")
      assertTrue(EmojiData.getSearchCacheSize() > 0)

      // Touch lazy translator while translator panel is closed
      service.smartTranslatorManager
      assertTrue(service.isTranslatorInitialized)

      // Trigger TRIM_MEMORY_RUNNING_LOW
      service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)

      assertEquals(0, EmojiData.getSearchCacheSize())
      assertEquals(0, CustomKeyboardBackgroundManager.getRenderCacheEntryCount())
      assertFalse(
        "Idle SmartTranslatorManager should be closed & released under TRIM_MEMORY_RUNNING_LOW",
        service.isTranslatorInitialized,
      )
    } finally {
      service.onDestroy()
    }
  }
}
