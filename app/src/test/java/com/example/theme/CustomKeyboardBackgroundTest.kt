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
    assertEquals(50, defaultConfig.horizontalCropOffsetPercent)
    assertEquals(50, defaultConfig.verticalCropOffsetPercent)

    // Verify scaleMode no longer exists on CustomBackgroundConfig (Fill is permanent)
    val configPropNames = CustomBackgroundConfig::class.java.declaredFields.map { it.name }
    assertFalse("scaleMode property must be permanently removed", configPropNames.contains("scaleMode"))

    // Clamping helper
    assertEquals(0, CustomBackgroundConfig.clampPercent(-10))
    assertEquals(100, CustomBackgroundConfig.clampPercent(150))
    assertEquals(42, CustomBackgroundConfig.clampPercent(42))

    // Preset resolution (Wildflowers / Bonoful is completely removed and maps to NONE)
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
    assertEquals(30, rawPrefs.getInt("custom_bg_h_offset", 0))
    assertEquals(70, rawPrefs.getInt("custom_bg_v_offset", 0))

    // Verify reload from disk preserves settings (App restart persistence)
    prefsRepo.refreshFromDisk()
    val reloaded = prefsRepo.config.value.customBackgroundConfig
    assertTrue(reloaded.enabled)
    assertEquals(CustomBackgroundPreset.CUSTOM.id, reloaded.presetId)
    assertEquals(85, reloaded.opacityPercent)
    assertEquals(15, reloaded.blurPercent)
    assertEquals(35, reloaded.darkOverlayPercent)
    assertEquals(110, reloaded.brightnessPercent)
    assertEquals(30, reloaded.horizontalCropOffsetPercent)
    assertEquals(70, reloaded.verticalCropOffsetPercent)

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
    assertEquals(50, prefsRepo.config.value.customBackgroundHorizontalCropOffsetPercent)
    assertEquals(50, prefsRepo.config.value.customBackgroundVerticalCropOffsetPercent)
  }

  @Test
  fun test03_customKeyboardBackgroundManager_importsDownsamplesAndRendersPermanentFill() {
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

    // Test unbounded height safety (Constraints.Infinity protection) in permanent FILL mode
    val renderedUnbounded =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = fillConfig,
        targetWidthPx = 720,
        targetHeightPx = Int.MAX_VALUE,
      )
    assertNotNull("Rendered FILL ImageBitmap with unbounded height must succeed safely", renderedUnbounded)
    assertEquals(720, renderedUnbounded!!.width)
    assertTrue(renderedUnbounded.height in 1..1280)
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
    activity.finish()
    serviceController.destroy()
  }

  @Test
  fun test05_settingsHomeScreen_scalingModeRemovedAndInteractiveLivePreview() {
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
    assertTrue("Must render Settings Preview inside My Photo card", tags.contains("custom_bg_settings_preview"))
    assertFalse("Bonoful (Wildflowers) preset card must be completely removed", tags.contains("card_preset_wildflowers"))
    assertFalse("Fill button must be completely removed from UI", tags.contains("button_scale_fill"))
    assertFalse("Fit button must be completely removed from UI", tags.contains("button_scale_fit"))
    assertTrue("Must render Opacity slider", tags.contains("slider_custom_bg_opacity"))
    assertTrue("Must render Dark Overlay slider", tags.contains("slider_custom_bg_dark_overlay"))
    assertTrue("Must render Brightness slider", tags.contains("slider_custom_bg_brightness"))
    assertTrue("Must render Blur slider", tags.contains("slider_custom_bg_blur"))
    assertTrue("Must render Horizontal Position slider", tags.contains("slider_custom_bg_h_offset"))
    assertTrue("Must render Vertical Position slider", tags.contains("slider_custom_bg_v_offset"))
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
    activity.finish()
  }

  @Test
  fun test06_backgroundBlur_progressive0To100AndLuminancePreserved() {
    // Create a high-contrast sharp vertical edge test image (left half bright white, right half deep navy)
    val tempFile = File(context.cacheDir, "sharp_edge_blur_test.png")
    val srcBmp = Bitmap.createBitmap(400, 240, Bitmap.Config.ARGB_8888)
    for (y in 0 until 240) {
      for (x in 0 until 400) {
        val c = if (x < 200) Color.rgb(240, 240, 240) else Color.rgb(20, 40, 80)
        srcBmp.setPixel(x, y, c)
      }
    }
    FileOutputStream(tempFile).use { out ->
      srcBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    srcBmp.recycle()

    val savedPath = CustomKeyboardBackgroundManager.saveImportedImage(context, Uri.fromFile(tempFile))
    assertNotNull(savedPath)

    // Measure transition width (how many horizontal pixels around the center seam are blended)
    // and average luminance across 0%, 25%, 50%, 75%, 100% blur
    val blurLevels = listOf(0, 25, 50, 75, 100)
    val transitionWidths = mutableListOf<Int>()
    val averageLuminances = mutableListOf<Double>()

    for (blur in blurLevels) {
      val cfg =
        CustomBackgroundConfig(
          enabled = true,
          presetId = CustomBackgroundPreset.CUSTOM.id,
          imageFilePath = savedPath,
          imageLastModified = File(savedPath!!).lastModified(),
          blurPercent = blur,
          brightnessPercent = 100,
          opacityPercent = 100,
          darkOverlayPercent = 0,
          horizontalCropOffsetPercent = 50,
          verticalCropOffsetPercent = 50,
        )
      val rendered =
        CustomKeyboardBackgroundManager.getRenderedAndroidBitmap(
          context = context,
          config = cfg,
          targetWidthPx = 400,
          targetHeightPx = 240,
        )
      assertNotNull("Rendered bitmap for blur=$blur% must not be null", rendered)
      val bmp = rendered!!

      val midY = bmp.height / 2
      var blendedCount = 0
      var lumSum = 0.0
      for (x in 0 until bmp.width) {
        val px = bmp.getPixel(x, midY)
        val r = Color.red(px)
        val g = Color.green(px)
        val b = Color.blue(px)
        val lum = 0.299 * r + 0.587 * g + 0.114 * b
        lumSum += lum
        // Pixels between pure dark (< 45) and pure bright (> 225) are inside the blur gradient zone
        if (r in 45..225) {
          blendedCount++
        }
      }
      transitionWidths.add(blendedCount)
      averageLuminances.add(lumSum / bmp.width)
    }

    // 0% blur must keep the original edge sharp (<= 6 pixels transition from JPEG compression + anti-aliased scaling)
    assertTrue(
      "0% blur must remain sharp (transition=${transitionWidths[0]}, all=$transitionWidths)",
      transitionWidths[0] <= 6,
    )

    // Blur transition zone must strictly increase across 0% -> 25% -> 50% -> 75% -> 100%
    for (i in 1 until blurLevels.size) {
      assertTrue(
        "Blur at ${blurLevels[i]}% (width=${transitionWidths[i]}) must be stronger than at ${blurLevels[i - 1]}% (width=${transitionWidths[i - 1]}), all=$transitionWidths",
        transitionWidths[i] > transitionWidths[i - 1],
      )
    }

    // Luminance must remain stable across all blur levels (never darkening the image to black)
    val baseLum = averageLuminances[0]
    for (i in 1 until blurLevels.size) {
      val diff = kotlin.math.abs(averageLuminances[i] - baseLum)
      assertTrue(
        "Blur at ${blurLevels[i]}% must preserve image brightness (base=$baseLum, actual=${averageLuminances[i]}, all=$averageLuminances)",
        diff < 12.0,
      )
    }
  }

  @Test
  fun test07_horizontalPosition_0To100SmoothMoveInPortraitAndLandscapeAndAspectRatioPreserved() {
    // Create a horizontally color-coded gradient image (Red increases 0->255 from left to right)
    val tempFile = File(context.cacheDir, "horizontal_gradient_pos_test.png")
    val srcW = 600
    val srcH = 800 // Portrait photo (0.75 aspect ratio) — previously failed to pan horizontally!
    val srcBmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
    for (y in 0 until srcH) {
      for (x in 0 until srcW) {
        val red = ((x.toFloat() / (srcW - 1)) * 255f).toInt().coerceIn(0, 255)
        val green = ((y.toFloat() / (srcH - 1)) * 255f).toInt().coerceIn(0, 255)
        srcBmp.setPixel(x, y, Color.rgb(red, green, 128))
      }
    }
    FileOutputStream(tempFile).use { out ->
      srcBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    srcBmp.recycle()

    val savedPath = CustomKeyboardBackgroundManager.saveImportedImage(context, Uri.fromFile(tempFile))
    assertNotNull(savedPath)

    val hPositions = listOf(0, 25, 50, 75, 100)
    // Test both Portrait keyboard (1080x450) and Landscape keyboard (1920x360)
    val layouts = listOf("Portrait" to (540 to 225), "Landscape" to (720 to 135))

    for ((layoutName, dims) in layouts) {
      val (targetW, targetH) = dims
      val centerReds = mutableListOf<Double>()
      val leftOffsets = mutableListOf<Float>()

      for (hPos in hPositions) {
        val bounds =
          CustomKeyboardBackgroundManager.computeFillCropBounds(
            baseWidth = srcW,
            baseHeight = srcH,
            targetWidth = targetW,
            targetHeight = targetH,
            hOffsetPercent = hPos,
            vOffsetPercent = 50,
          )
        // Verify original aspect ratio is strictly preserved (isotropic scale across X and Y)
        val scaleX = targetW.toFloat() / bounds.srcWidth
        val scaleY = targetH.toFloat() / bounds.srcHeight
        assertEquals(
          "$layoutName at hPos=$hPos%: scaleX and scaleY must match to preserve 1:1 original aspect ratio",
          scaleX,
          scaleY,
          0.001f,
        )
        assertTrue("$layoutName: maxOffsetX must be positive", bounds.maxOffsetX > 0f)
        leftOffsets.add(bounds.srcLeft)

        val cfg =
          CustomBackgroundConfig(
            enabled = true,
            presetId = CustomBackgroundPreset.CUSTOM.id,
            imageFilePath = savedPath,
            imageLastModified = File(savedPath!!).lastModified(),
            blurPercent = 0,
            brightnessPercent = 100,
            opacityPercent = 100,
            darkOverlayPercent = 0,
            horizontalCropOffsetPercent = hPos,
            verticalCropOffsetPercent = 50,
          )
        val rendered =
          CustomKeyboardBackgroundManager.getRenderedAndroidBitmap(
            context = context,
            config = cfg,
            targetWidthPx = targetW,
            targetHeightPx = targetH,
          )
        assertNotNull("$layoutName rendered bitmap at hPos=$hPos% must not be null", rendered)
        val bmp = rendered!!
        assertEquals(targetW, bmp.width)
        assertEquals(targetH, bmp.height)

        // Sample average Red channel around the horizontal center of the rendered keyboard background
        val midY = bmp.height / 2
        val midX = bmp.width / 2
        var redSum = 0.0
        var count = 0
        for (dx in -10..10) {
          val px = bmp.getPixel((midX + dx).coerceIn(0, bmp.width - 1), midY)
          redSum += Color.red(px)
          count++
        }
        centerReds.add(redSum / count)
      }

      // Verify monotonic horizontal movement across 0% -> 25% -> 50% -> 75% -> 100%
      for (i in 1 until hPositions.size) {
        assertTrue(
          "$layoutName: srcLeft at ${hPositions[i]}% (${leftOffsets[i]}) must be > srcLeft at ${hPositions[i - 1]}% (${leftOffsets[i - 1]})",
          leftOffsets[i] > leftOffsets[i - 1],
        )
        assertTrue(
          "$layoutName: rendered center Red channel at ${hPositions[i]}% (${centerReds[i]}) must be > at ${hPositions[i - 1]}% (${centerReds[i - 1]})",
          centerReds[i] > centerReds[i - 1],
        )
      }

      // Also verify Vertical Position 0% -> 25% -> 50% -> 75% -> 100% remains fully functional
      val centerGreens = mutableListOf<Double>()
      val topOffsets = mutableListOf<Float>()
      for (vPos in hPositions) {
        val bounds =
          CustomKeyboardBackgroundManager.computeFillCropBounds(
            baseWidth = srcW,
            baseHeight = srcH,
            targetWidth = targetW,
            targetHeight = targetH,
            hOffsetPercent = 50,
            vOffsetPercent = vPos,
          )
        assertTrue("$layoutName: maxOffsetY must be positive", bounds.maxOffsetY > 0f)
        topOffsets.add(bounds.srcTop)

        val cfg =
          CustomBackgroundConfig(
            enabled = true,
            presetId = CustomBackgroundPreset.CUSTOM.id,
            imageFilePath = savedPath,
            imageLastModified = File(savedPath!!).lastModified(),
            blurPercent = 0,
            brightnessPercent = 100,
            opacityPercent = 100,
            darkOverlayPercent = 0,
            horizontalCropOffsetPercent = 50,
            verticalCropOffsetPercent = vPos,
          )
        val bmp =
          CustomKeyboardBackgroundManager.getRenderedAndroidBitmap(
            context = context,
            config = cfg,
            targetWidthPx = targetW,
            targetHeightPx = targetH,
          )!!
        val midY = bmp.height / 2
        val midX = bmp.width / 2
        var greenSum = 0.0
        var count = 0
        for (dy in -10..10) {
          val px = bmp.getPixel(midX, (midY + dy).coerceIn(0, bmp.height - 1))
          greenSum += Color.green(px)
          count++
        }
        centerGreens.add(greenSum / count)
      }
      for (i in 1 until hPositions.size) {
        assertTrue(
          "$layoutName: srcTop at ${hPositions[i]}% (${topOffsets[i]}) must be > srcTop at ${hPositions[i - 1]}% (${topOffsets[i - 1]})",
          topOffsets[i] > topOffsets[i - 1],
        )
        assertTrue(
          "$layoutName: rendered center Green channel at ${hPositions[i]}% (${centerGreens[i]}) must be > at ${hPositions[i - 1]}% (${centerGreens[i - 1]})",
          centerGreens[i] > centerGreens[i - 1],
        )
      }
    }
  }

  @Test
  fun test08_threeWaySynchronization_applySaveAndResetToDefault() {
    val updateManager = GitHubUpdateManager(context)
    updateManager.recordSuccess(releaseInfo = null, nowMs = System.currentTimeMillis())
    val viewModel = SettingsViewModel(prefsRepo, updateManager)

    val tempFile = File(context.cacheDir, "sync_three_way_test.png")
    val srcBmp = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
    for (y in 0 until 600) {
      for (x in 0 until 600) {
        val r = ((x.toFloat() / 599f) * 255f).toInt()
        val b = if (x < 300) 240 else 20
        srcBmp.setPixel(x, y, Color.rgb(r, 120, b))
      }
    }
    FileOutputStream(tempFile).use { out ->
      srcBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    srcBmp.recycle()

    assertTrue(viewModel.importCustomBackgroundImage(context, Uri.fromFile(tempFile)))
    viewModel.setCustomBackgroundBlur(50)
    viewModel.setCustomBackgroundCropOffsets(horizontalPercent = 75, verticalPercent = 25)
    viewModel.setCustomBackgroundOpacity(80)
    viewModel.setCustomBackgroundDarkOverlay(30)
    viewModel.setCustomBackgroundBrightness(115)

    // Verify repository state holds all synchronized settings
    val activeConfig = prefsRepo.config.value.customBackgroundConfig
    assertEquals(50, activeConfig.blurPercent)
    assertEquals(75, activeConfig.horizontalCropOffsetPercent)
    assertEquals(25, activeConfig.verticalCropOffsetPercent)
    assertEquals(80, activeConfig.opacityPercent)
    assertEquals(30, activeConfig.darkOverlayPercent)
    assertEquals(115, activeConfig.brightnessPercent)

    // 1. Settings Preview (240x160) & 2. Live Preview / 3. Actual IME Keyboard (1080x450)
    // Verify multi-entry LRU cache retains both simultaneously without evicting either
    val settingsPreviewImg =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = activeConfig,
        targetWidthPx = 240,
        targetHeightPx = 160,
      )
    val keyboardSurfaceImg =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = activeConfig,
        targetWidthPx = 1080,
        targetHeightPx = 450,
      )
    assertNotNull(settingsPreviewImg)
    assertNotNull(keyboardSurfaceImg)

    // Re-querying Settings Preview must return the exact cached instance (LRU cache hit)
    val settingsPreviewImgCached =
      CustomKeyboardBackgroundManager.getRenderableImageBitmap(
        context = context,
        config = activeConfig,
        targetWidthPx = 240,
        targetHeightPx = 160,
      )
    assertTrue(
      "LRU cache must retain Settings Preview and Keyboard Surface bitmaps simultaneously",
      settingsPreviewImg === settingsPreviewImgCached,
    )

    // Verify SettingsHomeScreen Apply & Save and Reset to Default buttons end-to-end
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

    fun pumpSettings() {
      androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
      val wSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
      val hSpec = View.MeasureSpec.makeMeasureSpec(12000, View.MeasureSpec.EXACTLY)
      composeView.measure(wSpec, hSpec)
      composeView.layout(0, 0, composeView.measuredWidth, composeView.measuredHeight)
      Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }
    pumpSettings()

    val applyButton = findNodeByTag(composeView, "button_custom_bg_apply")
    val resetButton = findNodeByTag(composeView, "button_custom_bg_reset")
    assertNotNull("Apply & Save button must be rendered", applyButton)
    assertNotNull("Reset to Default button must be rendered", resetButton)

    // Tap Apply & Save -> settings persist across reload
    applyButton!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    pumpSettings()
    prefsRepo.refreshFromDisk()
    assertTrue("Custom background must remain enabled after Apply & Save", prefsRepo.config.value.customBackgroundEnabled)
    assertEquals(50, prefsRepo.config.value.customBackgroundBlurPercent)
    assertEquals(75, prefsRepo.config.value.customBackgroundHorizontalCropOffsetPercent)
    assertEquals(25, prefsRepo.config.value.customBackgroundVerticalCropOffsetPercent)

    // Verify actual PersonalKeyboardService renders with synchronized blur=50%, hPos=75%, vPos=25%
    val serviceController = Robolectric.buildService(PersonalKeyboardService::class.java)
    val service = serviceController.create().get()
    val inputView = service.onCreateInputView()
    val imeActivity =
      Robolectric.buildActivity(ComponentActivity::class.java)
        .create()
        .start()
        .resume()
        .visible()
        .get()
    imeActivity.setContentView(inputView)
    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    inputView.measure(
      View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
      View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
    )
    inputView.layout(0, 0, inputView.measuredWidth, inputView.measuredHeight)
    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    val imeTags =
      findAllNodes(findSemanticsRoot(inputView)!!)
        .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        .toSet()
    assertTrue("Actual IME must render synchronized custom background canvas", imeTags.contains("keyboard_custom_background_canvas"))

    // Tap Reset to Default -> reverts all custom background settings cleanly
    resetButton!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
    pumpSettings()
    prefsRepo.refreshFromDisk()
    assertFalse("Reset to Default must disable custom background", prefsRepo.config.value.customBackgroundEnabled)
    assertEquals(0, prefsRepo.config.value.customBackgroundBlurPercent)
    assertEquals(50, prefsRepo.config.value.customBackgroundHorizontalCropOffsetPercent)
    assertEquals(50, prefsRepo.config.value.customBackgroundVerticalCropOffsetPercent)
    assertEquals(100, prefsRepo.config.value.customBackgroundOpacityPercent)
    assertEquals(20, prefsRepo.config.value.customBackgroundDarkOverlayPercent)
    assertEquals(100, prefsRepo.config.value.customBackgroundBrightnessPercent)

    imeActivity.finish()
    serviceController.destroy()
    activity.finish()
  }
}

