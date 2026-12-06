package com.example.theme

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object CustomKeyboardBackgroundManager {

  private const val MAX_IMPORT_DIMENSION = 1280
  private const val MAX_RENDER_CACHE_ENTRIES = 4
  private const val MAX_RENDER_CACHE_BYTES = 12 * 1024 * 1024 // 12 MB bounded rendered cache
  private const val BLUR_DOWNSCALE_MIN_PERCENT = 15
  private const val BLUR_DOWNSCALE_MIN_DIM_PX = 320
  private const val PAN_VIEWPORT_SCALE = 0.76f
  const val CUSTOM_BG_FILENAME = "custom_keyboard_bg.jpg"

  internal var backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default

  data class FillCropBounds(
    val srcLeft: Float,
    val srcTop: Float,
    val srcWidth: Float,
    val srcHeight: Float,
    val maxOffsetX: Float,
    val maxOffsetY: Float,
    val uniformScale: Float,
  )

  private var cachedCustomBitmap: Bitmap? = null
  private var cachedCustomBitmapPath: String? = null
  private var cachedCustomBitmapLastModified: Long = 0L

  // Note: opacityPercent and darkOverlayPercent are applied at Canvas draw time, so excluding them
  // from RenderCacheKey prevents duplicate bitmap allocations when dragging those sliders.
  private data class RenderCacheKey(
    val presetId: String,
    val filePath: String?,
    val fileLastModified: Long,
    val blurPercent: Int,
    val brightnessPercent: Int,
    val hOffset: Int,
    val vOffset: Int,
    val widthPx: Int,
    val heightPx: Int,
  )

  private data class CachedRenderEntry(
    val imageBitmap: ImageBitmap,
    val byteCount: Int,
  )

  private val cacheLock = Any()
  private var currentRenderCacheBytes: Int = 0
  private val renderImageCache =
    LinkedHashMap<RenderCacheKey, CachedRenderEntry>(MAX_RENDER_CACHE_ENTRIES + 2, 0.75f, true)

  private val BitmapFilterPaint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

  internal fun getRenderCacheEntryCount(): Int = synchronized(cacheLock) { renderImageCache.size }

  internal fun getRenderCacheByteSize(): Int = synchronized(cacheLock) { currentRenderCacheBytes }

  internal fun hasCachedBaseBitmap(): Boolean =
    synchronized(cacheLock) { cachedCustomBitmap != null && cachedCustomBitmap?.isRecycled == false }

  fun clearCache() {
    synchronized(cacheLock) {
      renderImageCache.clear()
      currentRenderCacheBytes = 0
      // Drop references without calling recycle() on bitmaps that Compose/Skia may still draw
      cachedCustomBitmap = null
      cachedCustomBitmapPath = null
      cachedCustomBitmapLastModified = 0L
    }
  }

  /**
   * Releases cached background bitmaps safely in response to Android memory pressure callbacks.
   * Never calls [Bitmap.recycle] on bitmaps that could still be referenced by an active Compose
   * RenderNode; dropping cache references allows GC/native allocator reclamation safely.
   */
  @Suppress("DEPRECATION")
  fun trimMemory(level: Int) {
    val isModerateOrUiHidden =
      level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
    val isLowMemoryOrBackground =
      level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
        (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
          level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
    synchronized(cacheLock) {
      if (isModerateOrUiHidden) {
        renderImageCache.clear()
        currentRenderCacheBytes = 0
      }
      if (isLowMemoryOrBackground) {
        cachedCustomBitmap = null
        cachedCustomBitmapPath = null
        cachedCustomBitmapLastModified = 0L
      }
    }
  }

  private fun putRenderCacheEntryLocked(key: RenderCacheKey, entry: CachedRenderEntry) {
    val previous = renderImageCache.put(key, entry)
    if (previous != null) {
      currentRenderCacheBytes = (currentRenderCacheBytes - previous.byteCount).coerceAtLeast(0)
    }
    currentRenderCacheBytes += entry.byteCount

    val iterator = renderImageCache.entries.iterator()
    while (
      iterator.hasNext() &&
        (renderImageCache.size > MAX_RENDER_CACHE_ENTRIES ||
          (renderImageCache.size > 1 && currentRenderCacheBytes > MAX_RENDER_CACHE_BYTES))
    ) {
      val eldest = iterator.next()
      currentRenderCacheBytes = (currentRenderCacheBytes - eldest.value.byteCount).coerceAtLeast(0)
      iterator.remove()
    }
  }

  /**
   * Resolves the canonical file location for the user's custom background photo,
   * checking both the configured file path and the fallback internal storage file.
   */
  fun resolveCustomImageFile(context: Context, configuredPath: String?): File? {
    if (!configuredPath.isNullOrBlank()) {
      val explicitFile = File(configuredPath)
      if (explicitFile.exists() && explicitFile.canRead() && explicitFile.length() > 0L) {
        return explicitFile
      }
    }
    val fallbackFile = File(context.filesDir, CUSTOM_BG_FILENAME)
    if (fallbackFile.exists() && fallbackFile.canRead() && fallbackFile.length() > 0L) {
      return fallbackFile
    }
    return null
  }

  /**
   * Imports a picked photo URI (JPG, PNG, WebP), persists read permission if supported,
   * scales down to safe memory bounds (<=1280px max dimension) using two-pass streaming decode
   * (avoiding full-file byte array allocation in RAM), and atomically saves it to internal
   * app-private storage so both Settings and the IME service can read it reliably.
   * Returns the saved file's absolute path, or null if failed.
   */
  fun saveImportedImage(context: Context, uri: Uri): String? {
    return try {
      val appCtx = context.applicationContext ?: context
      val resolver = appCtx.contentResolver

      runCatching {
        resolver.takePersistableUriPermission(
          uri,
          android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      }

      // Pass 1: Read image bounds directly from stream without loading the entire file into RAM
      val boundsOptions = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
      }
      val boundsStreamOpened =
        resolver.openInputStream(uri)?.use { stream ->
          BitmapFactory.decodeStream(stream, null, boundsOptions)
          true
        } ?: false

      var origW = boundsOptions.outWidth
      var origH = boundsOptions.outHeight
      var fallbackBytes: ByteArray? = null

      if (!boundsStreamOpened || origW <= 0 || origH <= 0) {
        val rawBytes =
          resolver.openInputStream(uri)?.use { stream -> stream.readBytes() } ?: return null
        if (rawBytes.isEmpty()) return null
        fallbackBytes = rawBytes
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOptions)
        origW = boundsOptions.outWidth
        origH = boundsOptions.outHeight
      }
      if (origW <= 0 || origH <= 0) return null

      var sampleSize = 1
      while ((origW / sampleSize) > MAX_IMPORT_DIMENSION || (origH / sampleSize) > MAX_IMPORT_DIMENSION) {
        sampleSize *= 2
      }

      val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }

      // Pass 2: Decode downsampled bitmap directly from stream (or fallback buffer if single-use stream)
      val decodedBitmap =
        if (fallbackBytes != null) {
          BitmapFactory.decodeByteArray(fallbackBytes, 0, fallbackBytes.size, decodeOptions)
        } else {
          resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
          }
        } ?: return null

      val finalBitmap =
        if (decodedBitmap.width > MAX_IMPORT_DIMENSION || decodedBitmap.height > MAX_IMPORT_DIMENSION) {
          val ratio =
            min(
              MAX_IMPORT_DIMENSION.toFloat() / decodedBitmap.width.toFloat(),
              MAX_IMPORT_DIMENSION.toFloat() / decodedBitmap.height.toFloat(),
            )
          val targetW = (decodedBitmap.width * ratio).roundToInt().coerceAtLeast(1)
          val targetH = (decodedBitmap.height * ratio).roundToInt().coerceAtLeast(1)
          val scaled = Bitmap.createScaledBitmap(decodedBitmap, targetW, targetH, true)
          if (scaled !== decodedBitmap) {
            decodedBitmap.recycle()
          }
          scaled
        } else {
          decodedBitmap
        }

      val filesDir = appCtx.filesDir
      if (!filesDir.exists()) {
        filesDir.mkdirs()
      }
      val tempFile = File(filesDir, "$CUSTOM_BG_FILENAME.tmp")
      val targetFile = File(filesDir, CUSTOM_BG_FILENAME)
      FileOutputStream(tempFile).use { out ->
        finalBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        out.flush()
      }
      finalBitmap.recycle()

      if (targetFile.exists()) {
        targetFile.delete()
      }
      val renamed = tempFile.renameTo(targetFile)
      val savedFile = if (renamed) targetFile else tempFile

      savedFile.setLastModified(System.currentTimeMillis())

      clearCache()
      savedFile.absolutePath
    } catch (_: Throwable) {
      null
    }
  }

  fun loadBaseBitmap(context: Context, config: CustomBackgroundConfig): Bitmap? {
    if (!config.enabled) return null

    return when (config.preset) {
      CustomBackgroundPreset.NONE -> null
      CustomBackgroundPreset.CUSTOM -> {
        val file = resolveCustomImageFile(context, config.imageFilePath) ?: return null
        val path = file.absolutePath
        val lastModified = max(file.lastModified(), config.imageLastModified)

        synchronized(cacheLock) {
          val existing = cachedCustomBitmap
          if (
            existing != null &&
              !existing.isRecycled &&
              cachedCustomBitmapPath == path &&
              cachedCustomBitmapLastModified == lastModified
          ) {
            return existing
          }
        }

        val decoded = decodeBoundedBaseBitmap(path) ?: return null
        synchronized(cacheLock) {
          cachedCustomBitmap = decoded
          cachedCustomBitmapPath = path
          cachedCustomBitmapLastModified = lastModified
        }
        decoded
      }
    }
  }

  private fun decodeBoundedBaseBitmap(path: String): Bitmap? {
    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(path, bounds)
      val origW = bounds.outWidth
      val origH = bounds.outHeight
      if (origW <= 0 || origH <= 0) {
        return BitmapFactory.decodeFile(path)
      }
      var sampleSize = 1
      while ((origW / sampleSize) > MAX_IMPORT_DIMENSION || (origH / sampleSize) > MAX_IMPORT_DIMENSION) {
        sampleSize *= 2
      }
      val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
      BitmapFactory.decodeFile(path, opts)
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * Computes Fill / Center Crop source bounds and uniform scale factor so that:
   * 1. The image permanently uses Fill / Center Crop and covers 100% of [targetWidth] x [targetHeight].
   * 2. The original image aspect ratio is strictly preserved (`uniformScale` is identical on X and Y).
   * 3. Both Horizontal Position (0..100%) and Vertical Position (0..100%) always have smooth,
   *    predictable movement range across portrait, square, and landscape images in both
   *    Portrait and Landscape keyboard layouts.
   */
  fun computeFillCropBounds(
    baseWidth: Int,
    baseHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
    hOffsetPercent: Int,
    vOffsetPercent: Int,
  ): FillCropBounds {
    val baseW = baseWidth.coerceAtLeast(1).toFloat()
    val baseH = baseHeight.coerceAtLeast(1).toFloat()
    val dstW = targetWidth.coerceAtLeast(1).toFloat()
    val dstH = targetHeight.coerceAtLeast(1).toFloat()

    val targetAspect = dstW / dstH
    val baseAspect = baseW / baseH

    // 1. Standard 1x cover crop matching targetAspect inside baseW x baseH
    val coverW: Float
    val coverH: Float
    if (baseAspect > targetAspect) {
      coverH = baseH
      coverW = baseH * targetAspect
    } else {
      coverW = baseW
      coverH = baseW / targetAspect
    }

    // 2. Apply uniform viewport scale so both horizontal and vertical axes always have smooth pan range
    // while keeping srcWidth / srcHeight == targetAspect (100% aspect ratio preservation)
    val srcWidth = (coverW * PAN_VIEWPORT_SCALE).coerceIn(1f, baseW)
    val srcHeight = (coverH * PAN_VIEWPORT_SCALE).coerceIn(1f, baseH)

    val maxOffsetX = (baseW - srcWidth).coerceAtLeast(0f)
    val maxOffsetY = (baseH - srcHeight).coerceAtLeast(0f)

    val hFactor = (CustomBackgroundConfig.clampPercent(hOffsetPercent) / 100f).coerceIn(0f, 1f)
    val vFactor = (CustomBackgroundConfig.clampPercent(vOffsetPercent) / 100f).coerceIn(0f, 1f)

    val srcLeft = (maxOffsetX * hFactor).coerceIn(0f, maxOffsetX)
    val srcTop = (maxOffsetY * vFactor).coerceIn(0f, maxOffsetY)
    val uniformScale = max(dstW / srcWidth, dstH / srcHeight)

    return FillCropBounds(
      srcLeft = srcLeft,
      srcTop = srcTop,
      srcWidth = srcWidth,
      srcHeight = srcHeight,
      maxOffsetX = maxOffsetX,
      maxOffsetY = maxOffsetY,
      uniformScale = uniformScale,
    )
  }

  /**
   * Non-blocking O(1) memory-cache peek for Compose initial state.
   * Performs zero disk I/O and zero bitmap decoding; returns null on cache miss.
   */
  fun getCachedRenderableImageBitmap(
    config: CustomBackgroundConfig,
    targetWidthPx: Int,
    targetHeightPx: Int,
  ): ImageBitmap? {
    if (!config.isImageActive) return null
    if (targetWidthPx !in 1..4096 || targetHeightPx !in 1..4096) return null
    synchronized(cacheLock) {
      val path = cachedCustomBitmapPath ?: config.imageFilePath ?: return null
      val lastMod = max(cachedCustomBitmapLastModified, config.imageLastModified)
      val key =
        RenderCacheKey(
          presetId = config.presetId,
          filePath = path,
          fileLastModified = lastMod,
          blurPercent = config.blurPercent,
          brightnessPercent = config.brightnessPercent,
          hOffset = config.horizontalCropOffsetPercent,
          vOffset = config.verticalCropOffsetPercent,
          widthPx = targetWidthPx,
          heightPx = targetHeightPx,
        )
      return renderImageCache[key]?.imageBitmap
    }
  }

  /**
   * Asynchronous off-Main-Thread bitmap decoder, scaler, and blur renderer for Compose UI.
   * Serves cache hits immediately without thread hopping; performs disk decode and CPU blur on
   * [backgroundDispatcher] on cache miss.
   */
  suspend fun getRenderableImageBitmapAsync(
    context: Context,
    config: CustomBackgroundConfig,
    targetWidthPx: Int,
    targetHeightPx: Int,
  ): ImageBitmap? {
    if (!config.isImageActive) return null
    getCachedRenderableImageBitmap(config, targetWidthPx, targetHeightPx)?.let { return it }
    val appContext = context.applicationContext ?: context
    return withContext(backgroundDispatcher) {
      getRenderableImageBitmap(
        context = appContext,
        config = config,
        targetWidthPx = targetWidthPx,
        targetHeightPx = targetHeightPx,
      )
    }
  }

  fun getRenderableImageBitmap(
    context: Context,
    config: CustomBackgroundConfig,
    targetWidthPx: Int,
    targetHeightPx: Int,
  ): ImageBitmap? {
    if (!config.isImageActive) {
      return null
    }

    val baseBitmap = loadBaseBitmap(context, config) ?: return null
    val resolvedFile = resolveCustomImageFile(context, config.imageFilePath)
    val fileLastModified = max(resolvedFile?.lastModified() ?: 0L, config.imageLastModified)

    val resolvedW =
      if (targetWidthPx in 1..4096) targetWidthPx else baseBitmap.width.coerceIn(1, 1280)
    val resolvedH =
      if (targetHeightPx in 1..4096) targetHeightPx else baseBitmap.height.coerceIn(1, 1280)

    val key =
      RenderCacheKey(
        presetId = config.presetId,
        filePath = resolvedFile?.absolutePath ?: config.imageFilePath,
        fileLastModified = fileLastModified,
        blurPercent = config.blurPercent,
        brightnessPercent = config.brightnessPercent,
        hOffset = config.horizontalCropOffsetPercent,
        vOffset = config.verticalCropOffsetPercent,
        widthPx = resolvedW,
        heightPx = resolvedH,
      )

    synchronized(cacheLock) {
      renderImageCache[key]?.let { return it.imageBitmap }
    }

    val renderedBitmap =
      transformBitmap(
        base = baseBitmap,
        targetW = resolvedW,
        targetH = resolvedH,
        hOffsetPercent = config.horizontalCropOffsetPercent,
        vOffsetPercent = config.verticalCropOffsetPercent,
        blurPercent = config.blurPercent,
        brightnessPercent = config.brightnessPercent,
      ) ?: return null

    val byteCount = renderedBitmap.allocationByteCount.coerceAtLeast(resolvedW * resolvedH * 4)
    val composeImage = renderedBitmap.asImageBitmap()
    synchronized(cacheLock) {
      putRenderCacheEntryLocked(key, CachedRenderEntry(composeImage, byteCount))
    }
    return composeImage
  }

  fun getRenderedAndroidBitmap(
    context: Context,
    config: CustomBackgroundConfig,
    targetWidthPx: Int,
    targetHeightPx: Int,
  ): Bitmap? {
    if (!config.isImageActive) return null
    val baseBitmap = loadBaseBitmap(context, config) ?: return null
    val resolvedW =
      if (targetWidthPx in 1..4096) targetWidthPx else baseBitmap.width.coerceIn(1, 1280)
    val resolvedH =
      if (targetHeightPx in 1..4096) targetHeightPx else baseBitmap.height.coerceIn(1, 1280)
    return transformBitmap(
      base = baseBitmap,
      targetW = resolvedW,
      targetH = resolvedH,
      hOffsetPercent = config.horizontalCropOffsetPercent,
      vOffsetPercent = config.verticalCropOffsetPercent,
      blurPercent = config.blurPercent,
      brightnessPercent = config.brightnessPercent,
    )
  }

  internal fun transformBitmap(
    base: Bitmap,
    targetW: Int,
    targetH: Int,
    hOffsetPercent: Int,
    vOffsetPercent: Int,
    blurPercent: Int,
    brightnessPercent: Int,
  ): Bitmap? {
    if (targetW <= 0 || targetH <= 0 || base.isRecycled) return null

    return try {
      val bounds =
        computeFillCropBounds(
          baseWidth = base.width,
          baseHeight = base.height,
          targetWidth = targetW,
          targetHeight = targetH,
          hOffsetPercent = hOffsetPercent,
          vOffsetPercent = vOffsetPercent,
        )

      val srcWInt = bounds.srcWidth.roundToInt().coerceIn(1, base.width)
      val srcHInt = bounds.srcHeight.roundToInt().coerceIn(1, base.height)
      val srcLeftInt = bounds.srcLeft.roundToInt().coerceIn(0, (base.width - srcWInt).coerceAtLeast(0))
      val srcTopInt = bounds.srcTop.roundToInt().coerceAtLeast(0).coerceIn(0, (base.height - srcHInt).coerceAtLeast(0))

      // Crop only if source region differs from full base bitmap, then scale cleanly and recycle intermediates immediately.
      val needsCrop =
        srcLeftInt != 0 || srcTopInt != 0 || srcWInt != base.width || srcHInt != base.height
      val cropped =
        if (needsCrop) {
          Bitmap.createBitmap(base, srcLeftInt, srcTopInt, srcWInt, srcHInt)
        } else {
          base
        }
      val scaled =
        try {
          if (cropped.width == targetW && cropped.height == targetH) {
            if (cropped === base) {
              cropped.copy(Bitmap.Config.ARGB_8888, true)
            } else {
              cropped
            }
          } else {
            Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
          }
        } finally {
          if (cropped !== base && !cropped.isRecycled && (cropped.width != targetW || cropped.height != targetH)) {
            cropped.recycle()
          }
        }

      var working =
        if (scaled.config == Bitmap.Config.ARGB_8888 && scaled.isMutable) {
          scaled
        } else {
          val copy = scaled.copy(Bitmap.Config.ARGB_8888, true)
          if (scaled !== base && !scaled.isRecycled) {
            scaled.recycle()
          }
          copy
        }

      // Apply brightness adjustment directly to the pixel buffer if brightnessPercent != 100
      val brightnessFactor = (brightnessPercent / 100f).coerceIn(0.1f, 2.0f)
      if (brightnessFactor != 1.0f) {
        applyBrightnessToPixels(working, brightnessFactor)
      }

      // Apply progressive Gaussian-approximation blur if blurPercent > 0
      val clampedBlur = CustomBackgroundConfig.clampPercent(blurPercent)
      if (clampedBlur > 0) {
        working = applyProgressiveGaussianBlur(working, clampedBlur)
      }

      working
    } catch (_: Throwable) {
      null
    }
  }

  private fun applyBrightnessToPixels(bitmap: Bitmap, factor: Float) {
    val w = bitmap.width
    val h = bitmap.height
    val wh = w * h
    if (wh <= 0) return
    val pix = IntArray(wh)
    bitmap.getPixels(pix, 0, w, 0, 0, w, h)
    val scale256 = (factor * 256f).roundToInt().coerceIn(25, 512)
    for (i in 0 until wh) {
      val p = pix[i]
      val a = p and -0x1000000
      val r = (((p ushr 16) and 0xFF) * scale256 shr 8).coerceIn(0, 255)
      val g = (((p ushr 8) and 0xFF) * scale256 shr 8).coerceIn(0, 255)
      val b = ((p and 0xFF) * scale256 shr 8).coerceIn(0, 255)
      pix[i] = a or (r shl 16) or (g shl 8) or b
    }
    bitmap.setPixels(pix, 0, w, 0, 0, w, h)
  }

  /**
   * Luminance-preserving 3-pass separable Gaussian-approximation box blur.
   * - 0% = completely sharp original image.
   * - 1..100% = progressive blur with distributed 3-pass radii (r1, r2, r3) so every slider
   *   increment increases blur smoothness and spread monotonically without darkening the image.
   * - For moderate/high blur (>= 15%) on larger surfaces (>= 320px), performs the 3-pass blur on a
   *   2x downsampled working buffer (4x fewer pixels and 4x smaller temp IntArrays), then smoothly
   *   upscales back to target size and immediately recycles temporary buffers.
   */
  internal fun applyProgressiveGaussianBlur(bitmap: Bitmap, blurPercent: Int): Bitmap {
    val clamped = CustomBackgroundConfig.clampPercent(blurPercent)
    if (clamped <= 0) return bitmap

    return try {
      val w = bitmap.width
      val h = bitmap.height
      if (w <= 1 && h <= 1) return bitmap

      val sizeScale = (max(w, h) / 480f).coerceIn(0.35f, 2.2f)
      val maxTotalRadius = (108f * sizeScale).coerceAtLeast(24f)

      val useHalfScale =
        clamped >= BLUR_DOWNSCALE_MIN_PERCENT &&
          max(w, h) >= BLUR_DOWNSCALE_MIN_DIM_PX &&
          w >= 4 &&
          h >= 4

      if (useHalfScale) {
        val workW = (w / 2).coerceAtLeast(2)
        val workH = (h / 2).coerceAtLeast(2)
        val totalRadiusBudget =
          ((clamped / 100f) * maxTotalRadius * 0.5f).roundToInt().coerceAtLeast(1)
        val r1 = (totalRadiusBudget + 2) / 3
        val r2 = (totalRadiusBudget + 1) / 3
        val r3 = totalRadiusBudget / 3
        val radii = intArrayOf(r1, r2, r3)

        val downscaled = Bitmap.createScaledBitmap(bitmap, workW, workH, true)
        val workBitmap =
          if (downscaled.config == Bitmap.Config.ARGB_8888 && downscaled.isMutable) {
            downscaled
          } else {
            val mutableCopy = downscaled.copy(Bitmap.Config.ARGB_8888, true)
            if (downscaled !== bitmap && !downscaled.isRecycled) {
              downscaled.recycle()
            }
            mutableCopy
          }
        val upscaled =
          try {
            separableBoxBlurMultiPass(workBitmap, radii)
            Bitmap.createScaledBitmap(workBitmap, w, h, true)
          } finally {
            if (!workBitmap.isRecycled) {
              workBitmap.recycle()
            }
          }
        if (upscaled !== bitmap && !bitmap.isRecycled) {
          bitmap.recycle()
        }
        upscaled
      } else {
        val totalRadiusBudget =
          ((clamped / 100f) * maxTotalRadius).roundToInt().coerceAtLeast(1)
        val r1 = (totalRadiusBudget + 2) / 3
        val r2 = (totalRadiusBudget + 1) / 3
        val r3 = totalRadiusBudget / 3
        val radii = intArrayOf(r1, r2, r3)
        separableBoxBlurMultiPass(bitmap, radii)
        bitmap
      }
    } catch (_: Throwable) {
      // Fallback: keep unblurred bitmap if an unexpected allocation error occurs
      bitmap
    }
  }

  private fun separableBoxBlurMultiPass(bitmap: Bitmap, radii: IntArray) {
    val w = bitmap.width
    val h = bitmap.height
    val wh = w * h
    if (wh <= 1) return

    val pix = IntArray(wh)
    val temp = IntArray(wh)
    bitmap.getPixels(pix, 0, w, 0, 0, w, h)

    for (rawRadius in radii) {
      val radius = rawRadius.coerceIn(0, max(w - 1, h - 1))
      if (radius <= 0) continue

      boxBlurHorizontal(src = pix, dst = temp, w = w, h = h, radius = min(radius, max(1, w - 1)))
      boxBlurVertical(src = temp, dst = pix, w = w, h = h, radius = min(radius, max(1, h - 1)))
    }

    bitmap.setPixels(pix, 0, w, 0, 0, w, h)
  }

  private fun boxBlurHorizontal(
    src: IntArray,
    dst: IntArray,
    w: Int,
    h: Int,
    radius: Int,
  ) {
    val wm = w - 1
    val div = radius + radius + 1
    val halfDiv = div shr 1
    val interiorEnd = w - radius - 1

    for (row in 0 until h) {
      val rowOffset = row * w
      var rsum = 0
      var gsum = 0
      var bsum = 0

      // Pre-seed left border (clamped to index 0)
      val pFirst = src[rowOffset]
      val leftCount = radius + 1
      rsum += ((pFirst ushr 16) and 0xFF) * leftCount
      gsum += ((pFirst ushr 8) and 0xFF) * leftCount
      bsum += (pFirst and 0xFF) * leftCount

      for (k in 1..radius) {
        val clampedCol = if (k <= wm) k else wm
        val p = src[rowOffset + clampedCol]
        rsum += (p ushr 16) and 0xFF
        gsum += (p ushr 8) and 0xFF
        bsum += p and 0xFF
      }

      if (radius < interiorEnd) {
        // Left edge: col in 0 until radius
        for (col in 0 until radius) {
          val idx = rowOffset + col
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pAdd = src[rowOffset + col + radius + 1]
          rsum += ((pAdd ushr 16) and 0xFF) - ((pFirst ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pFirst ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pFirst and 0xFF)
        }
        // Interior fast loop: branchless, zero bounds clamping
        for (col in radius until interiorEnd) {
          val idx = rowOffset + col
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pAdd = src[idx + radius + 1]
          val pSub = src[idx - radius]
          rsum += ((pAdd ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pSub and 0xFF)
        }
        // Right edge: col in interiorEnd until w
        val pLast = src[rowOffset + wm]
        for (col in interiorEnd until w) {
          val idx = rowOffset + col
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pSub = src[rowOffset + (col - radius).coerceIn(0, wm)]
          rsum += ((pLast ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pLast ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pLast and 0xFF) - (pSub and 0xFF)
        }
      } else {
        for (col in 0 until w) {
          val idx = rowOffset + col
          val alpha = src[idx] and -0x1000000
          val r = ((rsum + halfDiv) / div).coerceIn(0, 255)
          val g = ((gsum + halfDiv) / div).coerceIn(0, 255)
          val b = ((bsum + halfDiv) / div).coerceIn(0, 255)
          dst[idx] = alpha or (r shl 16) or (g shl 8) or b

          val addCol = (col + radius + 1).coerceIn(0, wm)
          val subCol = (col - radius).coerceIn(0, wm)
          val pAdd = src[rowOffset + addCol]
          val pSub = src[rowOffset + subCol]

          rsum += ((pAdd ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pSub and 0xFF)
        }
      }
    }
  }

  private fun boxBlurVertical(
    src: IntArray,
    dst: IntArray,
    w: Int,
    h: Int,
    radius: Int,
  ) {
    val hm = h - 1
    val div = radius + radius + 1
    val halfDiv = div shr 1
    val interiorEnd = h - radius - 1
    val addStride = (radius + 1) * w
    val subStride = radius * w

    for (col in 0 until w) {
      var rsum = 0
      var gsum = 0
      var bsum = 0

      val pFirst = src[col]
      val topCount = radius + 1
      rsum += ((pFirst ushr 16) and 0xFF) * topCount
      gsum += ((pFirst ushr 8) and 0xFF) * topCount
      bsum += (pFirst and 0xFF) * topCount

      for (k in 1..radius) {
        val clampedRow = if (k <= hm) k else hm
        val p = src[clampedRow * w + col]
        rsum += (p ushr 16) and 0xFF
        gsum += (p ushr 8) and 0xFF
        bsum += p and 0xFF
      }

      var idx = col
      if (radius < interiorEnd) {
        for (row in 0 until radius) {
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pAdd = src[idx + addStride]
          rsum += ((pAdd ushr 16) and 0xFF) - ((pFirst ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pFirst ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pFirst and 0xFF)
          idx += w
        }
        for (row in radius until interiorEnd) {
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pAdd = src[idx + addStride]
          val pSub = src[idx - subStride]
          rsum += ((pAdd ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pSub and 0xFF)
          idx += w
        }
        val pLast = src[hm * w + col]
        for (row in interiorEnd until h) {
          val alpha = src[idx] and -0x1000000
          dst[idx] =
            alpha or
              (((rsum + halfDiv) / div) shl 16) or
              (((gsum + halfDiv) / div) shl 8) or
              ((bsum + halfDiv) / div)
          val pSub = src[(row - radius).coerceIn(0, hm) * w + col]
          rsum += ((pLast ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pLast ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pLast and 0xFF) - (pSub and 0xFF)
          idx += w
        }
      } else {
        for (row in 0 until h) {
          val alpha = src[idx] and -0x1000000
          val r = ((rsum + halfDiv) / div).coerceIn(0, 255)
          val g = ((gsum + halfDiv) / div).coerceIn(0, 255)
          val b = ((bsum + halfDiv) / div).coerceIn(0, 255)
          dst[idx] = alpha or (r shl 16) or (g shl 8) or b

          val addRow = (row + radius + 1).coerceIn(0, hm)
          val subRow = (row - radius).coerceIn(0, hm)
          val pAdd = src[addRow * w + col]
          val pSub = src[subRow * w + col]

          rsum += ((pAdd ushr 16) and 0xFF) - ((pSub ushr 16) and 0xFF)
          gsum += ((pAdd ushr 8) and 0xFF) - ((pSub ushr 8) and 0xFF)
          bsum += (pAdd and 0xFF) - (pSub and 0xFF)

          idx += w
        }
      }
    }
  }
}
