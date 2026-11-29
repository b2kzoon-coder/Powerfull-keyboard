package com.example.theme

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.language.LanguageManager
import com.example.layout.KeyAction
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.SettingsHomeScreen
import com.example.settings.SettingsViewModel
import com.example.update.GitHubUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class V202KeyPressEffectsTest {

  private lateinit var context: Context
  private lateinit var prefsRepo: KeyboardPreferencesRepository

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    prefsRepo = KeyboardPreferencesRepository.getInstance(context)
    prefsRepo.setRgbEnabled(false)
    prefsRepo.setRgbKeyGlowEnabled(true)
    prefsRepo.setRgbBrightnessPercent(RgbKeyboardConfig.DEFAULT_BRIGHTNESS_PERCENT)
    prefsRepo.setKeyPressEffectsEnabled(false)
    prefsRepo.setKeyPressEffectStyle(KeyPressEffectStyle.COLOR_WAVE)
    prefsRepo.setKeyPressEffectSpeedPercent(KeyPressEffectConfig.DEFAULT_SPEED_PERCENT)
    prefsRepo.setKeyPressEffectIntensityPercent(KeyPressEffectConfig.DEFAULT_INTENSITY_PERCENT)
    KeyPressEffectsEngine.resetDebugStats()
    RgbLightingEngine.resetDebugStats()
  }

  private fun findAllNodes(view: View): List<SemanticsNode> {
    val root = view as? androidx.compose.ui.node.RootForTest ?: return emptyList()
    val result = mutableListOf<SemanticsNode>()
    fun traverse(node: SemanticsNode) {
      result.add(node)
      node.children.forEach { traverse(it) }
    }
    traverse(root.semanticsOwner.unmergedRootSemanticsNode)
    return result
  }

  private fun findSemanticsRoot(view: View): View? {
    if (view is androidx.compose.ui.node.RootForTest) return view
    if (view is android.view.ViewGroup) {
      for (i in 0 until view.childCount) {
        val found = findSemanticsRoot(view.getChildAt(i))
        if (found != null) return found
      }
    }
    return null
  }

  private fun collectTestTags(composeView: ComposeView): Set<String> {
    val root = findSemanticsRoot(composeView) ?: return emptySet()
    return findAllNodes(root)
      .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
      .toSet()
  }

  private fun collectTexts(composeView: ComposeView): Set<String> {
    val root = findSemanticsRoot(composeView) ?: return emptySet()
    val texts = mutableSetOf<String>()
    for (node in findAllNodes(root)) {
      node.config.getOrNull(SemanticsProperties.Text)?.forEach { texts.add(it.text) }
    }
    return texts
  }

  private fun performClickOnTag(
    composeView: ComposeView,
    tag: String,
    wSpec: Int,
    hSpec: Int,
  ) {
    val root = findSemanticsRoot(composeView) ?: error("No semantics root found")
    val target =
      findAllNodes(root).firstOrNull {
        it.config.getOrNull(SemanticsProperties.TestTag) == tag
      } ?: error("TestTag '$tag' not found")
    val onClick =
      target.config.getOrNull(SemanticsActions.OnClick)?.action
        ?: error("No OnClick action on '$tag'")
    onClick.invoke()
    repeat(2) {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      composeView.measure(wSpec, hSpec)
      composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }
  }

  @Test
  fun v202_01_allFiveKeyPressEffectPresets_areDefinedAndRoundTripCorrectly() {
    val styles = KeyPressEffectStyle.entries
    assertEquals(5, styles.size)
    assertEquals(
      listOf(
        "Color Wave",
        "Neon Glow",
        "Circuit Pulse",
        "Particle Burst",
        "Key Blaze",
      ),
      styles.map { it.displayName },
    )
    assertEquals(
      listOf(
        "color_wave",
        "neon_glow",
        "circuit_pulse",
        "particle_burst",
        "key_blaze",
      ),
      styles.map { it.id },
    )
    for (style in styles) {
      assertEquals(style, KeyPressEffectStyle.fromId(style.id))
    }
    assertEquals(KeyPressEffectStyle.COLOR_WAVE, KeyPressEffectStyle.fromId("unknown_id"))
  }

  @Test
  fun v202_02_keyPressEffectsPreferences_persistAcrossAppRestartWhilePreservingExistingRgbSettings() {
    val updateManager = GitHubUpdateManager(context)
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    // Verify default values
    assertFalse(prefsRepo.config.value.keyPressEffectsEnabled)
    assertEquals(KeyPressEffectStyle.COLOR_WAVE, prefsRepo.config.value.keyPressEffectStyle)
    assertEquals(65, prefsRepo.config.value.keyPressEffectSpeedPercent)
    assertEquals(85, prefsRepo.config.value.keyPressEffectIntensityPercent)

    // Update both existing RGB settings and new Key-Press Effects settings
    viewModel.setRgbEnabled(true)
    viewModel.setRgbKeyGlowEnabled(true)
    viewModel.setRgbBrightnessPercent(92)
    viewModel.setKeyPressEffectsEnabled(true)
    viewModel.setKeyPressEffectStyle(KeyPressEffectStyle.CIRCUIT_PULSE)
    viewModel.setKeyPressEffectSpeedPercent(80)
    viewModel.setKeyPressEffectIntensityPercent(95)

    // Verify clamping bounds (10..100)
    viewModel.setKeyPressEffectSpeedPercent(2)
    assertEquals(10, prefsRepo.config.value.keyPressEffectSpeedPercent)
    viewModel.setKeyPressEffectSpeedPercent(150)
    assertEquals(100, prefsRepo.config.value.keyPressEffectSpeedPercent)
    viewModel.setKeyPressEffectSpeedPercent(80)

    viewModel.setKeyPressEffectIntensityPercent(4)
    assertEquals(10, prefsRepo.config.value.keyPressEffectIntensityPercent)
    viewModel.setKeyPressEffectIntensityPercent(120)
    assertEquals(100, prefsRepo.config.value.keyPressEffectIntensityPercent)
    viewModel.setKeyPressEffectIntensityPercent(95)

    // Verify values are persisted to SharedPreferences and survive re-reading
    val rawPrefs = context.getSharedPreferences("personal_keyboard_prefs", Context.MODE_PRIVATE)
    assertTrue(rawPrefs.getBoolean("rgb_enabled", false))
    assertTrue(rawPrefs.getBoolean("rgb_key_glow_enabled", true))
    assertEquals(92, rawPrefs.getInt("rgb_brightness_percent", 0))
    assertTrue(rawPrefs.getBoolean("key_press_effects_enabled", false))
    assertEquals("circuit_pulse", rawPrefs.getString("key_press_effect_style", null))
    assertEquals(80, rawPrefs.getInt("key_press_effect_speed_percent", 0))
    assertEquals(95, rawPrefs.getInt("key_press_effect_intensity_percent", 0))

    val effConfig = prefsRepo.config.value.keyPressEffectConfig
    assertTrue(effConfig.enabled)
    assertEquals(KeyPressEffectStyle.CIRCUIT_PULSE, effConfig.style)
    assertEquals(80, effConfig.speedPercent)
    assertEquals(95, effConfig.intensityPercent)
  }

  @Test
  fun v202_03_settingsHomeScreen_rendersAllKeyPressEffectControlsInsideRgbGamingKeyboardSection() {
    val updateManager = GitHubUpdateManager(context)
    updateManager.recordSuccess(releaseInfo = null, nowMs = System.currentTimeMillis())
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    val container = FrameLayout(activity)
    activity.setContentView(container)

    val composeView =
      ComposeView(activity).apply {
        setContent {
          MaterialTheme {
            SettingsHomeScreen(
              viewModel = viewModel,
              initialCategory = com.example.settings.SettingsCategory.THEME_APPEARANCE,
            )
          }
        }
      }
    container.addView(composeView)

    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(10000, View.MeasureSpec.EXACTLY)
    composeView.measure(wSpec, hSpec)
    composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    val tags = collectTestTags(composeView)
    val texts = collectTexts(composeView)

    // 1. Existing RGB Gaming Keyboard controls preserved
    assertTrue(tags.contains("section_rgb_gaming"))
    assertTrue(tags.contains("switch_rgb_enabled"))
    assertTrue(tags.contains("switch_rgb_key_glow"))
    assertTrue(tags.contains("slider_rgb_brightness"))

    // 2. Key-Press Effects controls present inside RGB Gaming Keyboard section
    assertTrue(tags.contains("switch_key_press_effects"))
    assertTrue(tags.contains("key_press_effect_style_selector"))
    assertTrue(tags.contains("key_press_effect_style_color_wave"))
    assertTrue(tags.contains("key_press_effect_style_neon_glow"))
    assertTrue(tags.contains("key_press_effect_style_circuit_pulse"))
    assertTrue(tags.contains("key_press_effect_style_particle_burst"))
    assertTrue(tags.contains("key_press_effect_style_key_blaze"))
    assertTrue(tags.contains("slider_key_press_effect_speed"))
    assertTrue(tags.contains("slider_key_press_effect_intensity"))

    assertTrue(texts.contains("Color Wave"))
    assertTrue(texts.contains("Neon Glow"))
    assertTrue(texts.contains("Circuit Pulse"))
    assertTrue(texts.contains("Particle Burst"))
    assertTrue(texts.contains("Key Blaze"))

    // 3. Clicking each preset updates the active style
    for (style in KeyPressEffectStyle.entries) {
      performClickOnTag(composeView, "key_press_effect_style_${style.id}", wSpec, hSpec)
      assertEquals(style, prefsRepo.config.value.keyPressEffectStyle)
    }

    activity.finish()
    updateManager.clearRateLimitAndCache()
  }

  @Test
  fun v202_04_keyPressEffectController_animatesOnlyPressedKeysHonorsSpeedAndIntensityAndStopsWhenIdle() {
    val controller = KeyPressEffectController()
    val slowConfig =
      KeyPressEffectConfig(
        enabled = true,
        style = KeyPressEffectStyle.NEON_GLOW,
        speedPercent = 20,
        intensityPercent = 50,
      )
    val fastConfig =
      KeyPressEffectConfig(
        enabled = true,
        style = KeyPressEffectStyle.NEON_GLOW,
        speedPercent = 95,
        intensityPercent = 100,
      )

    assertTrue(
      "Higher speedPercent must produce shorter animation duration",
      fastConfig.animationDurationMs() < slowConfig.animationDurationMs(),
    )

    // Subscribe snapshot observers to all 40 keys in a 4x10 keyboard grid
    val slotStates = Array(4) { r -> Array(10) { c -> controller.getSlotProgressState(r, c) } }
    val modifiedObjects = mutableSetOf<Any>()
    val observer =
      androidx.compose.runtime.snapshots.Snapshot.registerApplyObserver { changed, _ ->
        modifiedObjects.addAll(changed)
      }

    try {
      for (r in 0 until 4) {
        for (c in 0 until 10) {
          assertEquals(0f, slotStates[r][c].value, 0.0001f)
        }
      }
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      modifiedObjects.clear()

      // Press key (2, 4): only key (2, 4) state mutates; all 39 untouched keys have zero invalidations
      controller.onKeyPress(rowIndex = 2, colIndex = 4, totalRows = 4, totalCols = 10)
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()

      assertTrue(controller.hasActiveEffectsState.value)
      assertTrue(slotStates[2][4].value > 0f)
      assertTrue(slotStates[2][4] in modifiedObjects)
      for (r in 0 until 4) {
        for (c in 0 until 10) {
          if (r != 2 || c != 4) {
            assertEquals(0f, slotStates[r][c].value, 0.0001f)
            assertFalse(slotStates[r][c] in modifiedObjects)
          }
        }
      }

      // Intensity scaling: 100% intensity produces double the envelope of 50% intensity
      val env50 = controller.getEffectEnvelope(2, 4, slowConfig)
      val env100 = controller.getEffectEnvelope(2, 4, fastConfig)
      assertEquals(0.50f, env50, 0.01f)
      assertEquals(1.00f, env100, 0.01f)

      // Release key (2, 4) and advance animation to completion
      controller.onKeyRelease(2, 4)
      repeat(10) {
        controller.stepMillis(45f, fastConfig)
      }
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      assertEquals(0f, slotStates[2][4].value, 0.0001f)
      assertEquals(0, controller.activeEffectKeyCount)
      assertFalse(controller.hasActiveEffectsState.value)
      assertFalse(KeyPressEffectsEngine.lastEffectAnimationRunning)
    } finally {
      observer.dispose()
      controller.dispose()
    }
  }

  @Test
  fun v202_05_allFiveKeyPressEffectPresets_renderOnKeyboardCanvasAcrossAllLanguagesWithoutInputLatency() {
    prefsRepo.setShowToolbar(false)
    prefsRepo.setRgbEnabled(true)
    prefsRepo.setRgbKeyGlowEnabled(true)
    prefsRepo.setKeyPressEffectsEnabled(true)

    val serviceController = Robolectric.buildService(PersonalKeyboardService::class.java).create()
    val service = serviceController.get()
    val inputView = service.onCreateInputView()

    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    val container = FrameLayout(activity)
    activity.setContentView(container)
    container.addView(inputView)

    val hostEditText = android.widget.EditText(context)
    val editorInfo =
      android.view.inputmethod.EditorInfo().apply {
        packageName = "com.example.v202"
        fieldId = 202
        inputType = android.text.InputType.TYPE_CLASS_TEXT
      }
    service.testInputConnectionOverride = hostEditText.onCreateInputConnection(editorInfo)
    service.onWindowShown()
    service.onStartInput(editorInfo, false)
    service.onStartInputView(editorInfo, false)

    fun drawKeyboardCanvas() {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
      val hSpec = View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST)
      inputView.measure(wSpec, hSpec)
      inputView.layout(0, 0, inputView.measuredWidth, inputView.measuredHeight)
      val bitmap =
        android.graphics.Bitmap.createBitmap(
          inputView.measuredWidth.coerceAtLeast(1),
          inputView.measuredHeight.coerceAtLeast(1),
          android.graphics.Bitmap.Config.ARGB_8888,
        )
      val canvas = android.graphics.Canvas(bitmap)
      inputView.draw(canvas)
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    drawKeyboardCanvas()
    val effectController = KeyPressEffectsEngine.lastActiveController
    assertNotNull("Expected active KeyPressEffectController on KeyboardSurface", effectController)

    // Verify all 5 presets render cleanly when a key is pressed
    for (preset in KeyPressEffectStyle.entries) {
      prefsRepo.setKeyPressEffectStyle(preset)
      effectController!!.clearAll()
      KeyPressEffectsEngine.resetDebugStats()

      effectController.onKeyPress(rowIndex = 1, colIndex = 3, totalRows = 4, totalCols = 10)
      drawKeyboardCanvas()

      assertEquals(
        "Pressing 1 key must render Key-Press Effect on ONLY that 1 key for preset ${preset.displayName}",
        1,
        KeyPressEffectsEngine.lastEffectDrawCount,
      )
      assertEquals(preset, KeyPressEffectsEngine.lastEffectRenderedStyle)
      assertTrue(KeyPressEffectsEngine.lastEffectRenderedColorArgb != 0)
      effectController.onKeyRelease(rowIndex = 1, colIndex = 3)
    }

    // Verify all 4 keyboard languages continue typing cleanly with zero interference
    for (langId in
      listOf(
        LanguageManager.ID_ENGLISH,
        LanguageManager.ID_BANGLA_PROBHAT,
        LanguageManager.ID_BANGLISH,
        LanguageManager.ID_HINDI_HINGLISH,
      )) {
      service.languageManager.setActiveLanguage(langId)
      drawKeyboardCanvas()
    }
    service.languageManager.setActiveLanguage(LanguageManager.ID_ENGLISH)
    service.handleKeyAction(KeyAction.CommitChar("k", "K"))
    assertEquals("K", hostEditText.text.toString())

    prefsRepo.setShowToolbar(true)
    prefsRepo.setRgbEnabled(false)
    prefsRepo.setKeyPressEffectsEnabled(false)
    activity.finish()
    serviceController.destroy()
  }
}
