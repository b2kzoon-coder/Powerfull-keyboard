package com.example.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.example.ime.PersonalKeyboardService
import com.example.settings.KeyboardPreferencesRepository
import com.example.settings.SettingsCategory
import com.example.settings.SettingsHomeScreen
import com.example.settings.SettingsViewModel
import com.example.update.GitHubUpdateManager
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class CustomKeyboardBackgroundTest {

  private lateinit var context: Context
  private lateinit var prefsRepo: KeyboardPreferencesRepository

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    File(context.filesDir, CustomKeyboardBackgroundManager.CUSTOM_BG_FILENAME).delete()
    prefsRepo = KeyboardPreferencesRepository.getInstance(context)
    prefsRepo.resetCustomBackgroundToDefault()
    CustomKeyboardBackgroundManager.clearCache()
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

  private fun findNodeByTag(composeView: ComposeView, tag: String): SemanticsNode? {
    val root = findSemanticsRoot(composeView) ?: return null
    return findAllNodes(root).firstOrNull {
      it.config.getOrNull(SemanticsProperties.TestTag) == tag
    }
  }

  private fun extractNodeText(node: SemanticsNode?): String {
    if (node == null) return ""
    val direct = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    if (direct.isNotEmpty()) return direct
    return node.children.joinToString("") { extractNodeText(it) }
  }

  private fun createSampleGalleryImageUri(width: Int = 1600, height: Int = 1200): Uri {
    val tempFile = File(context.cacheDir, "sample_gallery_${System.currentTimeMillis()}.jpg")
    val testBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    testBmp.eraseColor(Color.rgb(30, 144, 255))
    FileOutputStream(tempFile).use { out ->
      testBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
    }
    testBmp.recycle()
    return Uri.fromFile(tempFile)
  }

  @Test
  fun test01_customBackgroundConfig_defaultsAndBonofulRemoved() {
    val defaultConfig = CustomBackgroundConfig()
    assertFalse(defaultConfig.enabled)
    assertEquals(CustomBackgroundPreset.NONE.id, defaultConfig.presetId)
    assertEquals(100, defaultConfig.opacityPercent)
    assertEquals(0, defaultConfig.blurPercent)
    assertEquals(20, defaultConfig.darkOverlayPercent)
    assertEquals(100, defaultConfig.brightnessPercent)
    assertEquals(CustomBackgroundScaleMode.FILL, defaultConfig.scaleMode)
    assertEquals(50, defaultConfig.horizontalCropOffsetPercent)
    assertEquals(50, defaultConfig.verticalCropOffsetPercent)

    // Clamping helper
    assertEquals(0, CustomBackgroundConfig.clampPercent(-10))
    assertEquals(100, CustomBackgroundConfig.clampPercent(150))
    assertEquals(42, CustomBackgroundConfig.clampPercent(42))

    // ScaleMode & Preset resolution (Wildflowers / Bonoful is completely removed and maps to NONE)
    assertEquals(CustomBackgroundScaleMode.FILL, CustomBackgroundScaleMode.fromId("fill"))
    assertEquals(CustomBackgroundScaleMode.FIT, CustomBackgroundScaleMode.fromId("fit"))
    assertEquals(CustomBackgroundScaleMode.FILL, CustomBackgroundScaleMode.fromId("unknown"))

    assertEquals(CustomBackgroundPreset.NONE, CustomBackgroundPreset.fromId("wildflowers"))
    assertEquals(CustomBackgroundPreset.CUSTOM, CustomBackgroundPreset.fromId("custom"))
    assertEquals(CustomBackgroundPreset.NONE, CustomBackgroundPreset.fromId("none"))
    assertEquals(2, CustomBackgroundPreset.entries.size)
  }

  @Test
  fun test02_customBackgroundPreferences_persistenceAndMissingFileGracefulHandling() {
    val updateManager = GitHubUpdateManager(context)
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    // Import a photo from Gallery URI
    val uri = createSampleGalleryImageUri()
    val imported = viewModel.importCustomBackgroundImage(context, uri)
    assertTrue("Gallery image import must succeed", imported)

    // Configure custom background parameters
    viewModel.setCustomBackgroundOpacity(85)
    viewModel.setCustomBackgroundBlur(15)
    viewModel.setCustomBackgroundDarkOverlay(35)
    viewModel.setCustomBackgroundBrightness(110)
    viewModel.setCustomBackgroundScaleMode(CustomBackgroundScaleMode.FIT)
    viewModel.setCustomBackgroundCropOffsets(horizontalPercent = 30, verticalPercent = 70)

    val cfg = prefsRepo.config.value.customBackgroundConfig
    assertTrue(cfg.enabled)
    assertEquals(CustomBackgroundPreset.CUSTOM.id, cfg.presetId)
    assertTrue(cfg.isCustomPhoto)
    assertTrue(cfg.isImageActive)
    assertNotNull(cfg.imageFilePath)
    assertTrue(File(cfg.imageFilePath!!).exists())
    assertEquals(85, cfg.opacityPercent)
    assertEquals(15, cfg.blurPercent)
    assertEquals(35, cfg.darkOverlayPercent)
    assertEquals(110, cfg.brightnessPercent)
    assertEquals(CustomBackgroundScaleMode.FIT, cfg.scaleMode)
    assertEquals(30, cfg.horizontalCropOffsetPercent)
    assertEquals(70, cfg.verticalCropOffsetPercent)

    // Verify raw SharedPreferences persistence
    val rawPrefs = context.getSharedPreferences("personal_keyboard_prefs", Context.MODE_PRIVATE)
    assertTrue(rawPrefs.getBoolean("custom_bg_enabled", false))
    assertEquals("custom", rawPrefs.getString("custom_bg_preset_id", null))
    assertEquals(85, rawPrefs.getInt("custom_bg_opacity", 0))
    assertEquals(15, rawPrefs.getInt("custom_bg_blur", 0))
    assertEquals(35, rawPrefs.getInt("custom_bg_dark_overlay", 0))
    assertEquals(110, rawPrefs.getInt("custom_bg_brightness", 0))
    assertEquals("fit", rawPrefs.getString("custom_bg_scale_mode", null))
    assertEquals(30, rawPrefs.getInt("custom_bg_h_offset", 0))
    assertEquals(70, rawPrefs.getInt("custom_bg_v_offset", 0))

    // Verify reload from disk preserves settings
    prefsRepo.refreshFromDisk()
    assertTrue(prefsRepo.config.value.customBackgroundEnabled)
    assertEquals(CustomBackgroundPreset.CUSTOM.id, prefsRepo.config.value.customBackgroundPresetId)

    // Verify missing/deleted file is handled gracefully without crash
    File(cfg.imageFilePath!!).delete()
    CustomKeyboardBackgroundManager.clearCache()
    assertNull(CustomKeyboardBackgroundManager.loadBaseBitmap(context, cfg))
    assertNull(
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = cfg,
        targetWidthPx = 720,
        targetHeightPx = 400,
      )
    )

    // Reset to default
    viewModel.resetCustomBackgroundToDefault()
    assertFalse(prefsRepo.config.value.customBackgroundEnabled)
    assertEquals(CustomBackgroundPreset.NONE.id, prefsRepo.config.value.customBackgroundPresetId)
    assertEquals(100, prefsRepo.config.value.customBackgroundOpacityPercent)
    assertEquals(0, prefsRepo.config.value.customBackgroundBlurPercent)
    assertEquals(20, prefsRepo.config.value.customBackgroundDarkOverlayPercent)
    assertEquals(100, prefsRepo.config.value.customBackgroundBrightnessPercent)
  }

  @Test
  fun test03_customKeyboardBackgroundManager_importsDownsamplesAndRendersFillAndFit() {
    val uri = createSampleGalleryImageUri(width = 1800, height = 1200)
    val savedPath = CustomKeyboardBackgroundManager.saveImportedImage(context, uri)
    assertNotNull("Saved path should not be null", savedPath)
    assertTrue("Imported file must exist", File(savedPath!!).exists())

    val fillConfig =
      CustomBackgroundConfig(
        enabled = true,
        presetId = CustomBackgroundPreset.CUSTOM.id,
        imageFilePath = savedPath,
        opacityPercent = 90,
        blurPercent = 12,
        brightnessPercent = 115,
        scaleMode = CustomBackgroundScaleMode.FILL,
        horizontalCropOffsetPercent = 40,
        verticalCropOffsetPercent = 60,
      )
    val customBaseBitmap = CustomKeyboardBackgroundManager.loadBaseBitmap(context, fillConfig)
    assertNotNull(customBaseBitmap)
    // Verify downsampled dimension <= 1280
    assertTrue(customBaseBitmap!!.width <= 1280)
    assertTrue(customBaseBitmap.height <= 1280)

    val renderedFill =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = fillConfig,
        targetWidthPx = 720,
        targetHeightPx = 420,
      )
    assertNotNull("Rendered FILL ImageBitmap must not be null", renderedFill)
    assertEquals(720, renderedFill!!.width)
    assertEquals(420, renderedFill.height)

    // Test FIT scaling mode and unbounded height safety (Constraints.Infinity protection)
    val fitConfig = fillConfig.copy(scaleMode = CustomBackgroundScaleMode.FIT)
    val renderedFit =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = fitConfig,
        targetWidthPx = 720,
        targetHeightPx = Int.MAX_VALUE,
      )
    assertNotNull("Rendered FIT ImageBitmap with unbounded height must succeed safely", renderedFit)
    assertEquals(720, renderedFit!!.width)
    assertTrue(renderedFit.height in 1..1280)
  }

  @Test
  fun test04_actualPersonalKeyboardService_rendersSelectedCustomBackground() {
    val updateManager = GitHubUpdateManager(context)
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    val uri = createSampleGalleryImageUri(width = 1000, height = 800)
    assertTrue(viewModel.importCustomBackgroundImage(context, uri))
    viewModel.setCustomBackgroundOpacity(90)
    viewModel.setCustomBackgroundDarkOverlay(25)

    val serviceController = Robolectric.buildService(PersonalKeyboardService::class.java)
    val service = serviceController.create().get()
    val inputView = service.onCreateInputView()
    assertNotNull("IME inputView must be created", inputView)

    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    activity.setContentView(inputView)

    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST)
    inputView.measure(wSpec, hSpec)
    inputView.layout(0, 0, inputView.measuredWidth, inputView.measuredHeight)
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

    val root = findSemanticsRoot(inputView)
    assertNotNull("IME inputView must have Compose semantics root", root)
    val tags =
      findAllNodes(root!!)
        .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        .toSet()

    assertTrue("Actual keyboard surface must render", tags.contains("keyboard_surface"))
    assertTrue(
      "Actual keyboard must render custom background canvas when Gallery image is active",
      tags.contains("keyboard_custom_background_canvas"),
    )
  }

  @Test
  fun test05_settingsHomeScreen_interactiveLivePreviewAndBonofulRemoved() {
    val updateManager = GitHubUpdateManager(context)
    updateManager.recordSuccess(releaseInfo = null, nowMs = System.currentTimeMillis())
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    val uri = createSampleGalleryImageUri(width = 900, height = 600)
    assertTrue(viewModel.importCustomBackgroundImage(context, uri))

    val activity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()

    val composeView =
      ComposeView(activity).apply {
        setContent {
          MaterialTheme {
            SettingsHomeScreen(
              viewModel = viewModel,
              initialCategory = SettingsCategory.THEME_APPEARANCE,
            )
          }
        }
      }
    activity.setContentView(composeView)

    fun pumpUi() {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
      val hSpec = View.MeasureSpec.makeMeasureSpec(12000, View.MeasureSpec.EXACTLY)
      composeView.measure(wSpec, hSpec)
      composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    pumpUi()
    val tags = collectTestTags(composeView)

    assertTrue("Must render Custom Background section", tags.contains("section_custom_background"))
    assertTrue("Must render Custom Background switch", tags.contains("switch_custom_background_enabled"))
    assertTrue("Must render Presets row", tags.contains("row_custom_bg_presets"))
    assertTrue("Must render Add Photo card", tags.contains("card_add_photo"))
    assertTrue("Must render My Photo card after import", tags.contains("card_preset_custom"))
    assertFalse("Bonoful (Wildflowers) preset card must be completely removed", tags.contains("card_preset_wildflowers"))
    assertTrue("Must render Customize Theme button", tags.contains("button_customize_custom_background"))
    assertTrue("Must render Live Preview card", tags.contains("card_custom_bg_live_preview"))
    assertTrue("Must render custom background canvas in Live Preview", tags.contains("keyboard_custom_background_canvas"))
    assertTrue("Must render interactive typing output box", tags.contains("preview_typing_output_box"))

    // Verify interactive typing and deleting inside Live Preview
    val keyQ = findNodeByTag(composeView, "key_alpha_q")
    val keyW = findNodeByTag(composeView, "key_alpha_w")
    val keyBackspace = findNodeByTag(composeView, "key_key_backspace")
    assertNotNull("Preview must render key Q", keyQ)
    assertNotNull("Preview must render key W", keyW)
    assertNotNull("Preview must render Backspace key", keyBackspace)

    // Type 'q' and 'w'
    keyQ!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    pumpUi()
    keyW!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    pumpUi()

    val typedNodeAfterInput = findNodeByTag(composeView, "preview_typed_text")
    assertNotNull("Typed text node must appear after tapping preview keys", typedNodeAfterInput)
    assertEquals("qw|", extractNodeText(typedNodeAfterInput))

    // Tap Backspace to delete 'w'
    keyBackspace!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    pumpUi()

    val typedNodeAfterDelete = findNodeByTag(composeView, "preview_typed_text")
    assertEquals("q|", extractNodeText(typedNodeAfterDelete))
  }
}
