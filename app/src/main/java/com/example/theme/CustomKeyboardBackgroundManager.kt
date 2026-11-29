package com.example.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object CustomKeyboardBackgroundManager {

  private const val MAX_IMPORT_DIMENSION = 1280
  const val CUSTOM_BG_FILENAME = "custom_keyboard_bg.jpg"

  private var cachedCustomBitmap: Bitmap? = null
  private var cachedCustomBitmapPath: String? = null
  private var cachedCustomBitmapLastModified: Long = 0L

  private data class RenderCacheKey(
    val presetId: String,
    val filePath: String?,
    val fileLastModified: Long,
    val opacityPercent: Int,
    val blurPercent: Int,
    val brightnessPercent: Int,
    val scaleMode: CustomBackgroundScaleMode,
    val hOffset: Int,
    val vOffset: Int,
    val widthPx: Int,
    val heightPx: Int,
  )

  private var lastCacheKey: RenderCacheKey? = null
  private var cachedRenderImageBitmap: ImageBitmap? = null

  @Synchronized
  fun clearCache() {
    lastCacheKey = null
    cachedRenderImageBitmap = null
    cachedCustomBitmap = null
    cachedCustomBitmapPath = null
    cachedCustomBitmapLastModified = 0L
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
   * scales down to safe memory bounds (<=1280px max dimension), and atomically saves it
   * to internal app-private storage so both Settings and the IME service can read it reliably.
   * Returns the saved file's absolute path, or null if failed.
   */
  fun saveImportedImage(context: Context, uri: Uri): String? {
    return try {
      val appCtx = context.applicationContext ?: context
      val resolver = appCtx.contentResolver

      // Take persistable URI permission when offered by the picker/provider
      runCatching {
        resolver.takePersistableUriPermission(
          uri,
          android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      }

      // 1. Read URI bytes safely into a temporary file or byte array so we can decode bounds
      // and pixels reliably even with single-pass content streams
      val rawBytes =
        resolver.openInputStream(uri)?.use { stream ->
          stream.readBytes()
        } ?: return null
      if (rawBytes.isEmpty()) return null

      // 2. Decode bounds
      val boundsOptions = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
      }
      BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOptions)

      val origW = boundsOptions.outWidth
      val origH = boundsOptions.outHeight
      if (origW <= 0 || origH <= 0) return null

      // 3. Compute power-of-two sample size
      var sampleSize = 1
      while ((origW / sampleSize) > MAX_IMPORT_DIMENSION || (origH / sampleSize) > MAX_IMPORT_DIMENSION) {
        sampleSize *= 2
      }

      val decodeOptions = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }

      val decodedBitmap =
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOptions) ?: return null

      // 4. Scale down precisely if still larger than MAX_IMPORT_DIMENSION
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

      // 5. Write atomically to app-private filesDir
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

      // Ensure lastModified is strictly updated so caches invalidate immediately
      savedFile.setLastModified(System.currentTimeMillis())

      clearCache()
      savedFile.absolutePath
    } catch (_: Throwable) {
      null
    }
  }

  @Synchronized
  fun loadBaseBitmap(context: Context, config: CustomBackgroundConfig): Bitmap? {
    if (!config.enabled) return null

    return when (config.preset) {
      CustomBackgroundPreset.NONE -> null
      CustomBackgroundPreset.CUSTOM -> {
        val file = resolveCustomImageFile(context, config.imageFilePath) ?: return null
        val path = file.absolutePath
        val lastModified = max(file.lastModified(), config.imageLastModified)

        if (
          cachedCustomBitmap == null ||
            cachedCustomBitmap?.isRecycled == true ||
            cachedCustomBitmapPath != path ||
            cachedCustomBitmapLastModified != lastModified
        ) {
          cachedCustomBitmap =
            try {
              BitmapFactory.decodeFile(path)
            } catch (_: Throwable) {
              null
            }
          cachedCustomBitmapPath = path
          cachedCustomBitmapLastModified = lastModified
        }
        cachedCustomBitmap
      }
    }
  }

  @Synchronized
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
        opacityPercent = config.opacityPercent,
        blurPercent = config.blurPercent,
        brightnessPercent = config.brightnessPercent,
        scaleMode = config.scaleMode,
        hOffset = config.horizontalCropOffsetPercent,
        vOffset = config.verticalCropOffsetPercent,
        widthPx = resolvedW,
        heightPx = resolvedH,
      )

    if (key == lastCacheKey && cachedRenderImageBitmap != null) {
      return cachedRenderImageBitmap
    }

    val renderedBitmap =
      transformBitmap(
        base = baseBitmap,
        targetW = resolvedW,
        targetH = resolvedH,
        scaleMode = config.scaleMode,
        hOffsetPercent = config.horizontalCropOffsetPercent,
        vOffsetPercent = config.verticalCropOffsetPercent,
        blurPercent = config.blurPercent,
        brightnessPercent = config.brightnessPercent,
      ) ?: return null

    val composeImage = renderedBitmap.asImageBitmap()
    lastCacheKey = key
    cachedRenderImageBitmap = composeImage
    return composeImage
  }

  private fun transformBitmap(
    base: Bitmap,
    targetW: Int,
    targetH: Int,
    scaleMode: CustomBackgroundScaleMode,
    hOffsetPercent: Int,
    vOffsetPercent: Int,
    blurPercent: Int,
    brightnessPercent: Int,
  ): Bitmap? {
    if (targetW <= 0 || targetH <= 0 || base.isRecycled) return null

    return try {
      val resultBitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(resultBitmap)

      // Calculate source crop rect and destination rect
      val baseW = base.width.toFloat()
      val baseH = base.height.toFloat()
      val targetAspect = targetW.toFloat() / targetH.toFloat()
      val baseAspect = baseW / baseH

      val srcRect = Rect()
      val dstRect = Rect(0, 0, targetW, targetH)

      if (scaleMode == CustomBackgroundScaleMode.FILL) {
        if (baseAspect > targetAspect) {
          // Base is wider than target: crop horizontally
          val visibleW = baseH * targetAspect
          val maxOffset = baseW - visibleW
          val offsetFactor = (hOffsetPercent / 100f).coerceIn(0f, 1f)
          val left = (maxOffset * offsetFactor).roundToInt()
          srcRect.set(left, 0, (left + visibleW).roundToInt(), base.height)
        } else {
          // Base is taller than target: crop vertically
          val visibleH = baseW / targetAspect
          val maxOffset = baseH - visibleH
          val offsetFactor = (vOffsetPercent / 100f).coerceIn(0f, 1f)
          val top = (maxOffset * offsetFactor).roundToInt()
          srcRect.set(0, top, base.width, (top + visibleH).roundToInt())
        }
      } else {
        // FIT mode: fit entire image
        srcRect.set(0, 0, base.width, base.height)
        if (baseAspect > targetAspect) {
          // Letterbox top and bottom
          val fitH = (targetW / baseAspect).roundToInt()
          val top = ((targetH - fitH) * (vOffsetPercent / 100f)).roundToInt()
          dstRect.set(0, top, targetW, top + fitH)
        } else {
          // Pillarbox left and right
          val fitW = (targetH * baseAspect).roundToInt()
          val left = ((targetW - fitW) * (hOffsetPercent / 100f)).roundToInt()
          dstRect.set(left, 0, left + fitW, targetH)
        }
      }

      val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

      // Brightness filter
      val brightnessFactor = (brightnessPercent / 100f).coerceIn(0.1f, 2.0f)
      if (brightnessFactor != 1.0f) {
        val colorMatrix =
          ColorMatrix(
            floatArrayOf(
              brightnessFactor, 0f, 0f, 0f, 0f,
              0f, brightnessFactor, 0f, 0f, 0f,
              0f, 0f, brightnessFactor, 0f, 0f,
              0f, 0f, 0f, 1f, 0f,
            )
          )
        paint.colorFilter = ColorMatrixColorFilter(colorMatrix)
      }

      canvas.drawBitmap(base, srcRect, dstRect, paint)

      // Apply blur if requested
      if (blurPercent > 0) {
        applyFastBlur(resultBitmap, blurPercent)
      }

      resultBitmap
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * Fast two-pass box blur on the bitmap pixels.
   * Scales down to a low-res buffer based on blur intensity, blurs, and scales back up.
   */
  private fun applyFastBlur(bitmap: Bitmap, blurPercent: Int) {
    try {
      val radius = (blurPercent * 0.25f).roundToInt().coerceIn(1, 25)
      val scaleFactor =
        when {
          blurPercent > 60 -> 6
          blurPercent > 30 -> 4
          else -> 2
        }

      val smallW = max(1, bitmap.width / scaleFactor)
      val smallH = max(1, bitmap.height / scaleFactor)

      val smallBitmap = Bitmap.createScaledBitmap(bitmap, smallW, smallH, true)
      fastBoxBlur(smallBitmap, radius)

      val canvas = Canvas(bitmap)
      val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
      canvas.drawBitmap(
        smallBitmap,
        Rect(0, 0, smallW, smallH),
        Rect(0, 0, bitmap.width, bitmap.height),
        paint,
      )
      smallBitmap.recycle()
    } catch (_: Throwable) {
      // Fallback: keep unblurred bitmap
    }
  }

  private fun fastBoxBlur(bitmap: Bitmap, radius: Int) {
    val w = bitmap.width
    val h = bitmap.height
    val pix = IntArray(w * h)
    bitmap.getPixels(pix, 0, w, 0, 0, w, h)

    val wm = w - 1
    val hm = h - 1
    val wh = w * h
    val div = radius + radius + 1

    val r = IntArray(wh)
    val g = IntArray(wh)
    val b = IntArray(wh)
    var rsum: Int
    var gsum: Int
    var bsum: Int
    var p: Int
    var yp: Int
    var yi: Int
    var yw: Int
    val vmin = IntArray(max(w, h))

    var divsum = (div + 1) shr 1
    divsum *= divsum
    val dv = IntArray(256 * divsum)
    for (idx in 0 until 256 * divsum) {
      dv[idx] = (idx / divsum)
    }

    yw = 0
    yi = 0

    for (row in 0 until h) {
      rsum = 0
      gsum = 0
      bsum = 0
      for (k in -radius..radius) {
        p = pix[yi + min(wm, max(k, 0))]
        rsum += (p and 0xff0000) shr 16
        gsum += (p and 0x00ff00) shr 8
        bsum += (p and 0x0000ff)
      }
      for (col in 0 until w) {
        r[yi] = dv[rsum]
        g[yi] = dv[gsum]
        b[yi] = dv[bsum]

        if (row == 0) {
          vmin[col] = min(col + radius + 1, wm)
        }
        val p1 = pix[yw + vmin[col]]
        val p2 = pix[yw + max(col - radius, 0)]

        rsum += ((p1 and 0xff0000) - (p2 and 0xff0000)) shr 16
        gsum += ((p1 and 0x00ff00) - (p2 and 0x00ff00)) shr 8
        bsum += (p1 and 0x0000ff) - (p2 and 0x0000ff)
        yi++
      }
      yw += w
    }

    for (col in 0 until w) {
      rsum = 0
      gsum = 0
      bsum = 0
      yp = -radius * w
      for (k in -radius..radius) {
        yi = max(0, yp) + col
        rsum += r[yi]
        gsum += g[yi]
        bsum += b[yi]
        yp += w
      }
      yi = col
      for (row in 0 until h) {
        pix[yi] = (-0x1000000 and pix[yi]) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
        if (col == 0) {
          vmin[row] = min(row + radius + 1, hm) * w
        }
        val p1 = col + vmin[row]
        val p2 = col + max(row - radius, 0) * w

        rsum += r[p1] - r[p2]
        gsum += g[p1] - g[p2]
        bsum += b[p1] - b[p2]
        yi += w
      }
    }

    bitmap.setPixels(pix, 0, w, 0, 0, w, h)
  }
}
