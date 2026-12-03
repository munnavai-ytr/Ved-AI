package com.example.data.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import android.util.Base64OutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result of optimizing and copying an image into app-private storage while preserving JPEG, PNG,
 * and WebP formats when appropriate.
 */
data class OptimizedImageResult(
  val file: File,
  val mimeType: String,
  val sizeBytes: Long,
)

/**
 * Background image compression, format preservation, persistence, thumbnail loading, and streaming
 * Base64 encoding utilities for Gemini & OpenRouter multimodal attachments.
 */
object ImageProcessor {

  private const val TAG = "ImageProcessor"
  const val MAX_DIMENSION_PX = 1024
  const val MAX_OPTIMIZED_DIMENSION_PX = 1536
  const val JPEG_QUALITY = 80
  const val HIGH_QUALITY = 88
  private const val SMALL_PASSTHROUGH_MAX_BYTES = 1_572_864L // 1.5 MB
  private const val INLINE_IMAGE_MAX_BYTES = 4L * 1024L * 1024L
  private const val MAX_DIRECT_BASE64_SOURCE_BYTES = 15L * 1024L * 1024L
  private const val IMAGE_DIR = "chat_images"

  /**
   * Decodes, downscales (max 1024px longest side), compresses to JPEG (~80%), and persists
   * the image into app-private storage so thumbnail rendering and retries never lose URI access.
   */
  suspend fun prepareChatImage(context: Context, sourceUri: Uri): String? =
    withContext(Dispatchers.IO) {
      val dir = File(context.applicationContext.filesDir, IMAGE_DIR).apply { mkdirs() }
      val outFile = File(dir, "${UUID.randomUUID()}.jpg")
      val ok = decodeAndCompressToJpegFile(context.applicationContext, sourceUri, outFile).isSuccess
      if (ok) Uri.fromFile(outFile).toString() else null
    }

  /**
   * Optimizes an image URI into [targetDir], preserving JPEG, PNG, and WebP formats whenever
   * possible, avoiding unnecessary quality loss on already reasonably sized images, and bounding
   * large images without loading oversized bitmaps into RAM.
   */
  internal fun decodeAndOptimizeImageFile(
    appContext: Context,
    sourceUri: Uri,
    targetDir: File,
    id: String,
    reportedMime: String? = null,
    ext: String = "",
  ): Result<OptimizedImageResult> {
    targetDir.mkdirs()
    val preferredFormat = resolvePreferredImageFormat(reportedMime, ext)
    var candidateFile = File(targetDir, "$id.${preferredFormat.extension}")

    return try {
      val bounds = inspectBounds(appContext, sourceUri)
      val sourceSize = querySourceLength(appContext, sourceUri)

      // Fast lossless passthrough when source is already JPEG/PNG/WebP within dimension & size limits
      if (
        preferredFormat.canPassthrough &&
          bounds != null &&
          maxOf(bounds.first, bounds.second) <= MAX_OPTIMIZED_DIMENSION_PX &&
          sourceSize != null &&
          sourceSize in 1L..SMALL_PASSTHROUGH_MAX_BYTES
      ) {
        val copied =
          openUriStream(appContext, sourceUri)?.use { src ->
            FileOutputStream(candidateFile).use { dst ->
              val buf = ByteArray(16 * 1024)
              var total = 0L
              while (true) {
                val read = src.read(buf)
                if (read <= 0) break
                total += read
                if (total > SMALL_PASSTHROUGH_MAX_BYTES) break
                dst.write(buf, 0, read)
              }
              total
            }
          }
        if (copied != null && copied in 1L..SMALL_PASSTHROUGH_MAX_BYTES && candidateFile.length() > 0L) {
          return Result.success(
            OptimizedImageResult(
              file = candidateFile,
              mimeType = preferredFormat.mimeType,
              sizeBytes = candidateFile.length(),
            )
          )
        }
        candidateFile.delete()
      }

      val bitmap = decodeSampledBitmap(appContext, sourceUri, MAX_OPTIMIZED_DIMENSION_PX)
      if (bitmap == null) {
        Log.e(TAG, "Failed to decode bitmap (null result) for URI: $sourceUri")
        return Result.failure(IllegalArgumentException("Unsupported or corrupted image format."))
      }

      try {
        val scaled = scaleDownIfNeeded(bitmap, MAX_OPTIMIZED_DIMENSION_PX)
        try {
          var finalMime = preferredFormat.mimeType
          FileOutputStream(candidateFile).use { fos ->
            val ok =
              scaled.compress(
                preferredFormat.compressFormat,
                if (preferredFormat.compressFormat == Bitmap.CompressFormat.PNG) 100 else HIGH_QUALITY,
                fos,
              )
            if (!ok) {
              return Result.failure(IllegalStateException("Could not compress selected image."))
            }
          }

          // If a large lossless PNG still exceeds the 4 MB inline limit, transcode to lossy WebP/JPEG
          if (
            preferredFormat.compressFormat == Bitmap.CompressFormat.PNG &&
              candidateFile.length() > INLINE_IMAGE_MAX_BYTES
          ) {
            candidateFile.delete()
            val fallbackFormat = ImageOutputFormat.WEBP
            val fallbackFile = File(targetDir, "$id.${fallbackFormat.extension}")
            FileOutputStream(fallbackFile).use { fos ->
              if (!scaled.compress(fallbackFormat.compressFormat, HIGH_QUALITY, fos)) {
                fallbackFile.delete()
                return Result.failure(IllegalStateException("Could not compress selected image."))
              }
            }
            candidateFile = fallbackFile
            finalMime = fallbackFormat.mimeType
          }

          val writtenBytes = candidateFile.length()
          if (writtenBytes <= 0L) {
            candidateFile.delete()
            return Result.failure(IllegalStateException("Compressed image was empty."))
          }

          Result.success(
            OptimizedImageResult(
              file = candidateFile,
              mimeType = finalMime,
              sizeBytes = writtenBytes,
            )
          )
        } finally {
          if (scaled !== bitmap) scaled.recycle()
        }
      } finally {
        bitmap.recycle()
      }
    } catch (se: SecurityException) {
      Log.e(TAG, "SecurityException reading image URI: $sourceUri", se)
      candidateFile.delete()
      Result.failure(se)
    } catch (oom: OutOfMemoryError) {
      Log.e(TAG, "OutOfMemoryError decoding image URI: $sourceUri", oom)
      candidateFile.delete()
      Result.failure(IllegalStateException("Selected image is too large to decode.", oom))
    } catch (t: Throwable) {
      Log.e(TAG, "Error preparing image URI: $sourceUri", t)
      candidateFile.delete()
      Result.failure(t)
    }
  }

  private enum class ImageOutputFormat(
    val mimeType: String,
    val extension: String,
    val compressFormat: Bitmap.CompressFormat,
    val canPassthrough: Boolean,
  ) {
    JPEG(
      mimeType = "image/jpeg",
      extension = "jpg",
      compressFormat = Bitmap.CompressFormat.JPEG,
      canPassthrough = true,
    ),
    PNG(
      mimeType = "image/png",
      extension = "png",
      compressFormat = Bitmap.CompressFormat.PNG,
      canPassthrough = true,
    ),
    @Suppress("DEPRECATION")
    WEBP(
      mimeType = "image/webp",
      extension = "webp",
      compressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP,
      canPassthrough = true,
    ),
    CONVERT_TO_JPEG(
      mimeType = "image/jpeg",
      extension = "jpg",
      compressFormat = Bitmap.CompressFormat.JPEG,
      canPassthrough = false,
    ),
  }

  private fun resolvePreferredImageFormat(reportedMime: String?, ext: String): ImageOutputFormat {
    val cleanMime = reportedMime?.lowercase()?.trim()
    val cleanExt = ext.lowercase().trim()
    return when {
      cleanMime == "image/png" || cleanExt == "png" -> ImageOutputFormat.PNG
      cleanMime == "image/webp" || cleanExt == "webp" -> ImageOutputFormat.WEBP
      cleanMime == "image/jpeg" || cleanMime == "image/jpg" || cleanExt == "jpg" || cleanExt == "jpeg" ->
        ImageOutputFormat.JPEG
      else -> ImageOutputFormat.CONVERT_TO_JPEG
    }
  }

  private fun inspectBounds(context: Context, uri: Uri): Pair<Int, Int>? {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openUriStream(context, uri)?.use { stream ->
      BitmapFactory.decodeStream(stream, null, opts)
    } ?: return null
    return if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
  }

  private fun querySourceLength(context: Context, uri: Uri): Long? {
    if (uri.scheme == "file" && uri.path != null) {
      return File(uri.path!!).takeIf { it.exists() }?.length()
    }
    return runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
          afd.length.takeIf { it > 0L }
        }
      }
      .getOrNull()
  }

  /**
   * Decodes any readable image URI (using [ImageDecoder] on API 28+ with [BitmapFactory]
   * fallback on API 24–27), downscales to <= [MAX_DIMENSION_PX], and writes a compressed JPEG
   * into [targetFile]. Logs detailed errors at every failure point.
   */
  internal fun decodeAndCompressToJpegFile(
    appContext: Context,
    sourceUri: Uri,
    targetFile: File,
  ): Result<Long> {
    return try {
      val bitmap = decodeSampledBitmap(appContext, sourceUri, MAX_DIMENSION_PX)
      if (bitmap == null) {
        Log.e(TAG, "Failed to decode bitmap (null result) for URI: $sourceUri")
        return Result.failure(IllegalArgumentException("Unsupported or corrupted image format."))
      }
      try {
        val scaled = scaleDownIfNeeded(bitmap, MAX_DIMENSION_PX)
        try {
          targetFile.parentFile?.mkdirs()
          FileOutputStream(targetFile).use { fos ->
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)) {
              Log.e(TAG, "Bitmap.compress returned false for URI: $sourceUri")
              return Result.failure(IllegalStateException("Could not compress selected image."))
            }
          }
          val writtenBytes = targetFile.length()
          if (writtenBytes <= 0L) {
            targetFile.delete()
            Log.e(TAG, "Compressed JPEG file is empty for URI: $sourceUri")
            return Result.failure(IllegalStateException("Compressed image was empty."))
          }
          Result.success(writtenBytes)
        } finally {
          if (scaled !== bitmap) scaled.recycle()
        }
      } finally {
        bitmap.recycle()
      }
    } catch (se: SecurityException) {
      Log.e(TAG, "SecurityException reading image URI: $sourceUri", se)
      targetFile.delete()
      Result.failure(se)
    } catch (oom: OutOfMemoryError) {
      Log.e(TAG, "OutOfMemoryError decoding image URI: $sourceUri", oom)
      targetFile.delete()
      Result.failure(IllegalStateException("Selected image is too large to decode.", oom))
    } catch (t: Throwable) {
      Log.e(TAG, "Error preparing image URI: $sourceUri", t)
      targetFile.delete()
      Result.failure(t)
    }
  }

  /**
   * Encodes a file into Base64 without newlines using streaming I/O so raw file bytes are never
   * duplicated onto the heap prior to encoding.
   */
  internal fun streamFileToBase64(file: File): String? {
    if (!file.exists() || file.length() <= 0L || file.length() > MAX_DIRECT_BASE64_SOURCE_BYTES) {
      return null
    }
    return runCatching {
        val out = ByteArrayOutputStream(((file.length() * 4L) / 3L + 16L).toInt())
        Base64OutputStream(out, Base64.NO_WRAP).use { b64Out ->
          FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
              val read = fis.read(buf)
              if (read <= 0) break
              b64Out.write(buf, 0, read)
            }
          }
        }
        out.toString(Charsets.US_ASCII.name())
      }
      .onFailure { Log.e(TAG, "Failed streaming Base64 for ${file.path}", it) }
      .getOrNull()
  }

  /**
   * Encodes an attached image path or URI into a Base64 string (preserving cached local files or
   * scaling un-cached URIs to <=1024px JPEG) for inline multimodal payloads.
   */
  suspend fun encodeUriToBase64(context: Context, pathOrUri: String): String? =
    withContext(Dispatchers.IO) {
      val appContext = context.applicationContext
      val directFile = resolveDirectFile(pathOrUri)
      if (directFile != null && directFile.exists()) {
        return@withContext streamFileToBase64(directFile)
      }

      val uri = Uri.parse(pathOrUri)
      val bitmap = decodeSampledBitmap(appContext, uri, MAX_DIMENSION_PX) ?: return@withContext null
      try {
        val scaled = scaleDownIfNeeded(bitmap, MAX_DIMENSION_PX)
        try {
          val out = ByteArrayOutputStream()
          scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
          Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
          if (scaled !== bitmap) scaled.recycle()
        }
      } finally {
        bitmap.recycle()
      }
    }

  /**
   * Loads a memory-bounded thumbnail [Bitmap] off the main thread for UI display.
   */
  suspend fun loadThumbnailBitmap(
    context: Context,
    pathOrUri: String,
    maxPx: Int = 512,
  ): Bitmap? =
    withContext(Dispatchers.IO) {
      runCatching {
          val directFile = resolveDirectFile(pathOrUri)
          val uri = if (directFile != null) Uri.fromFile(directFile) else Uri.parse(pathOrUri)
          decodeSampledBitmap(context.applicationContext, uri, maxPx)
        }
        .onFailure { Log.e(TAG, "Thumbnail load failed for $pathOrUri", it) }
        .getOrNull()
    }

  private fun resolveDirectFile(pathOrUri: String): File? {
    if (pathOrUri.startsWith("/")) {
      return File(pathOrUri)
    }
    val parsed = Uri.parse(pathOrUri)
    if (parsed.scheme == "file" && parsed.path != null) {
      return File(parsed.path!!)
    }
    return null
  }

  private fun decodeSampledBitmap(context: Context, uri: Uri, reqMaxPx: Int): Bitmap? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && uri.scheme != "file") {
      return decodeWithImageDecoder(context, uri, reqMaxPx)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && uri.scheme == "file" && uri.path != null) {
      val file = File(uri.path!!)
      if (file.exists()) {
        return decodeFileWithImageDecoder(file, reqMaxPx)
      }
    }
    return decodeWithBitmapFactory(context, uri, reqMaxPx)
  }

  private fun decodeWithImageDecoder(context: Context, uri: Uri, reqMaxPx: Int): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    return try {
      val source = ImageDecoder.createSource(context.contentResolver, uri)
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val sampleSize = computeSampleSize(info.size.width, info.size.height, reqMaxPx)
        if (sampleSize > 1) {
          decoder.setTargetSampleSize(sampleSize)
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      }
    } catch (se: SecurityException) {
      throw se
    } catch (t: Throwable) {
      Log.w(TAG, "ImageDecoder failed for $uri, falling back to BitmapFactory", t)
      decodeWithBitmapFactory(context, uri, reqMaxPx)
    }
  }

  private fun decodeFileWithImageDecoder(file: File, reqMaxPx: Int): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    return try {
      val source = ImageDecoder.createSource(file)
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val sampleSize = computeSampleSize(info.size.width, info.size.height, reqMaxPx)
        if (sampleSize > 1) {
          decoder.setTargetSampleSize(sampleSize)
        }
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      }
    } catch (t: Throwable) {
      Log.w(TAG, "ImageDecoder failed for file ${file.path}, falling back to BitmapFactory", t)
      decodeFileWithBitmapFactory(file, reqMaxPx)
    }
  }

  private fun decodeWithBitmapFactory(context: Context, uri: Uri, reqMaxPx: Int): Bitmap? {
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    openUriStream(context, uri)?.use { stream ->
      BitmapFactory.decodeStream(stream, null, boundsOpts)
    } ?: run {
      Log.e(TAG, "ContentResolver.openInputStream returned null during bounds decode for $uri")
      return null
    }

    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
      Log.e(TAG, "Invalid image bounds (${boundsOpts.outWidth}x${boundsOpts.outHeight}) for $uri")
      return null
    }

    val decodeOpts =
      BitmapFactory.Options().apply {
        inSampleSize = computeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, reqMaxPx)
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    return openUriStream(context, uri)?.use { stream ->
      BitmapFactory.decodeStream(stream, null, decodeOpts)
    }
  }

  private fun decodeFileWithBitmapFactory(file: File, reqMaxPx: Int): Bitmap? {
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, boundsOpts)
    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

    val decodeOpts =
      BitmapFactory.Options().apply {
        inSampleSize = computeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, reqMaxPx)
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    return BitmapFactory.decodeFile(file.path, decodeOpts)
  }

  private fun computeSampleSize(width: Int, height: Int, reqMaxPx: Int): Int {
    var sampleSize = 1
    var longest = maxOf(width, height)
    while (longest / 2 >= reqMaxPx) {
      sampleSize *= 2
      longest /= 2
    }
    return sampleSize
  }

  private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
    val width = bitmap.width
    val height = bitmap.height
    val longest = maxOf(width, height)
    if (longest <= maxDim) return bitmap

    val scale = maxDim.toFloat() / longest.toFloat()
    val targetW = (width * scale).toInt().coerceAtLeast(1)
    val targetH = (height * scale).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
  }

  private fun openUriStream(context: Context, uri: Uri): InputStream? =
    if (uri.scheme == "file" && uri.path != null) {
      File(uri.path!!).takeIf { it.exists() }?.inputStream()
    } else {
      context.contentResolver.openInputStream(uri)
    }
}
