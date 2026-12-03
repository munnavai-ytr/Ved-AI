package com.example.data.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.Immutable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Supported attachment categories stored in `message_attachments`.
 */
object AttachmentTypes {
  const val IMAGE = "image"
  const val PDF = "pdf"
  const val AUDIO = "audio"
  const val VIDEO = "video"
  const val TEXT = "text"
  const val ZIP = "zip"
}

/**
 * Background cloud upload lifecycle status for attachments offloaded to Supabase Storage.
 */
object AttachmentUploadStatus {
  const val NONE = "none"
  const val UPLOADING = "uploading"
  const val UPLOADED = "uploaded"
  const val FAILED = "failed"
}

/**
 * Configurable safety limits for attachment preparation, ZIP extraction, and cloud upload.
 */
@Immutable
data class AttachmentLimits(
  val maxRequestBase64Bytes: Long = AttachmentProcessor.MAX_REQUEST_BASE64_BYTES,
  val geminiFilesApiThresholdBytes: Long = AttachmentProcessor.GEMINI_FILES_API_THRESHOLD_BYTES,
  val supabaseOffloadThresholdBytes: Long = AttachmentProcessor.SUPABASE_OFFLOAD_THRESHOLD_BYTES,
  val maxCloudSingleFileBytes: Long = AttachmentProcessor.MAX_CLOUD_SINGLE_FILE_BYTES,
  val maxTextChars: Int = AttachmentProcessor.MAX_TEXT_CHARS,
  val maxZipSingleEntryBytes: Long = AttachmentProcessor.MAX_ZIP_SINGLE_ENTRY_BYTES,
  val maxZipExtractedBytes: Long = AttachmentProcessor.MAX_ZIP_EXTRACTED_BYTES,
  val maxZipEntries: Int = AttachmentProcessor.MAX_ZIP_ENTRIES,
  val maxZipCompressionRatio: Double = 100.0,
  val zipBombMinCheckBytes: Long = 2L * 1024L * 1024L,
  val ignoreBuildOutputDirsInZip: Boolean = true,
) {
  val maxCombinedBinaryBytes: Long
    get() = (maxRequestBase64Bytes * 3L) / 4L
}

/**
 * In-memory composer representation of a file prepared and copied into app-private storage.
 */
@Immutable
data class PendingAttachment(
  val id: String = UUID.randomUUID().toString(),
  val type: String,
  val displayName: String,
  val mimeType: String,
  val localPath: String,
  val sizeBytes: Long,
  val storageUrl: String? = null,
  val uploadStatus: String = AttachmentUploadStatus.NONE,
  val uploadProgress: Float = 0f,
  val uploadError: String? = null,
  val geminiFileUri: String? = null,
  val needsCloudUpload: Boolean = false,
  val fromArchiveName: String? = null,
)

enum class AttachmentFailureReason {
  PERMISSION_DENIED,
  DECODE_FAILED,
  UNSUPPORTED_BINARY,
  UNSUPPORTED_ARCHIVE,
  TEXT_TOO_LONG,
  PAYLOAD_BUDGET_EXCEEDED,
  IO_ERROR,
}

sealed interface AttachmentPrepareResult {
  data class Success(val attachment: PendingAttachment) : AttachmentPrepareResult

  data class ZipExtracted(
    val archiveName: String,
    val attachments: List<PendingAttachment>,
    val skippedEntries: Int = 0,
    val nestedZipCount: Int = 0,
    val isPrimarilyCode: Boolean = false,
    val summaryMessage: String,
  ) : AttachmentPrepareResult

  data class Failure(
    val reason: AttachmentFailureReason,
    val userMessage: String,
  ) : AttachmentPrepareResult
}

/**
 * Handles reading, validating, magic-byte sniffing, extracting (.zip with Zip-Slip & ZIP-bomb
 * protection), optimizing images, copying into app-private storage, and streaming Base64 encoding
 * off the main thread.
 */
object AttachmentProcessor {

  private const val TAG = "AttachmentProcessor"
  private const val ATTACHMENTS_DIR = "chat_attachments"
  private const val IMAGES_DIR = "chat_images"
  private const val SNIFF_BUFFER_BYTES = 512

  /**
   * 15 MB combined base64 budget per inline request (~11.25 MB raw binary bytes).
   * Binary attachments above [GEMINI_FILES_API_THRESHOLD_BYTES] use Gemini's resumable Files API,
   * and attachments above [SUPABASE_OFFLOAD_THRESHOLD_BYTES] are also offloaded to Supabase Storage.
   */
  const val MAX_REQUEST_BASE64_BYTES = 15L * 1024L * 1024L
  const val MAX_COMBINED_BINARY_BYTES = (MAX_REQUEST_BASE64_BYTES * 3L) / 4L
  const val GEMINI_FILES_API_THRESHOLD_BYTES = 4L * 1024L * 1024L
  const val SUPABASE_OFFLOAD_THRESHOLD_BYTES = MAX_REQUEST_BASE64_BYTES
  const val MAX_CLOUD_SINGLE_FILE_BYTES = 500L * 1024L * 1024L
  const val MAX_SINGLE_VIDEO_BYTES = MAX_CLOUD_SINGLE_FILE_BYTES
  const val MAX_TEXT_CHARS = 400_000
  const val MAX_ZIP_SINGLE_ENTRY_BYTES = 50L * 1024L * 1024L
  const val MAX_ZIP_EXTRACTED_BYTES = 50L * 1024L * 1024L
  const val MAX_ZIP_ENTRIES = 500
  private const val MAX_RAW_TEXT_READ_BYTES = 4L * 1024L * 1024L

  private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")
  private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "m4a", "aac", "ogg", "flac", "opus")
  private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "webm", "mkv", "3gp", "avi")
  private val TYPESCRIPT_EXTENSIONS = setOf("ts", "tsx", "mts", "cts")
  private val UNSUPPORTED_ARCHIVE_EXTENSIONS = setOf("rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
  private val UNSUPPORTED_BINARY_EXTENSIONS =
    setOf(
      "exe",
      "dll",
      "so",
      "bin",
      "dmg",
      "iso",
      "apk",
      "aab",
      "dex",
      "class",
      "jar",
      "war",
      "docx",
      "xlsx",
      "pptx",
      "doc",
      "xls",
      "ppt",
      "odt",
      "ods",
      "odp",
      "sqlite",
      "db",
      "woff",
      "woff2",
      "ttf",
      "otf",
      "pyc",
      "o",
      "a",
    )
  private val GENERIC_MIME_TYPES =
    setOf(
      "application/octet-stream",
      "binary/octet-stream",
      "application/x-download",
      "application/unknown",
      "*/*",
    )
  private val IGNORED_ZIP_DIRS =
    setOf(
      "__macosx",
      ".git",
      ".svn",
      ".hg",
      "node_modules",
      ".pnpm-store",
      "bower_components",
      ".next",
      ".nuxt",
      ".output",
      ".svelte-kit",
      ".turbo",
      ".parcel-cache",
      ".vite",
      ".gradle",
      ".idea",
      "pods",
      "__pycache__",
      ".pytest_cache",
      ".mypy_cache",
      ".venv",
      "venv",
      "dist",
      "build",
      "target",
      "coverage",
    )
  private val TEXT_EXTENSIONS =
    setOf(
      "txt",
      "md",
      "markdown",
      "mdx",
      "json",
      "csv",
      "tsv",
      "kt",
      "kts",
      "java",
      "py",
      "js",
      "jsx",
      "mjs",
      "cjs",
      "ts",
      "tsx",
      "mts",
      "cts",
      "vue",
      "svelte",
      "astro",
      "xml",
      "html",
      "htm",
      "svg",
      "css",
      "scss",
      "sass",
      "less",
      "yaml",
      "yml",
      "toml",
      "ini",
      "conf",
      "sh",
      "bash",
      "sql",
      "prisma",
      "graphql",
      "gql",
      "proto",
      "c",
      "cc",
      "cpp",
      "h",
      "hpp",
      "rs",
      "go",
      "rb",
      "php",
      "swift",
      "gradle",
      "properties",
      "log",
      "env",
      "dart",
      "gitignore",
      "npmrc",
      "nvmrc",
      "editorconfig",
    )

  private enum class SniffedCategory {
    ZIP,
    UNSUPPORTED_ARCHIVE,
    PDF,
    IMAGE_JPEG,
    IMAGE_PNG,
    IMAGE_WEBP,
    IMAGE_GIF,
    IMAGE_BMP,
    AUDIO_MP3,
    AUDIO_WAV,
    AUDIO_FLAC,
    AUDIO_OGG,
    VIDEO_MP4,
    VIDEO_WEBM,
    BINARY_EXECUTABLE_OR_DB,
    UNKNOWN,
  }

  /**
   * Prepares a picked [sourceUri], validates its format and size budget (or safely extracts a
   * `.zip` archive), and copies ready-to-send files into app-private storage.
   */
  suspend fun prepareAttachment(
    context: Context,
    sourceUri: Uri,
    existingAttachments: List<PendingAttachment> = emptyList(),
    limits: AttachmentLimits = AttachmentLimits(),
  ): AttachmentPrepareResult =
    withContext(Dispatchers.IO) {
      val appContext = context.applicationContext
      val resolver = appContext.contentResolver

      val displayName = resolveDisplayName(resolver, sourceUri)
      val reportedMime =
        runCatching { resolver.getType(sourceUri) }
          .getOrNull()
          ?.substringBefore(';')
          ?.trim()
          ?.lowercase()
          ?.takeIf { it.isNotEmpty() }
      val ext =
        if (displayName.contains('.')) displayName.substringAfterLast('.', "").lowercase()
        else ""
      val currentInlineBinaryBytes =
        existingAttachments
          .filter {
            it.type != AttachmentTypes.TEXT &&
              it.sizeBytes <= limits.geminiFilesApiThresholdBytes
          }
          .sumOf { it.sizeBytes }

      // 1. Reject known unsupported binary/office/package formats immediately (even if ZIP-backed)
      if (ext in UNSUPPORTED_BINARY_EXTENSIONS) {
        return@withContext AttachmentPrepareResult.Failure(
          AttachmentFailureReason.UNSUPPORTED_BINARY,
          "\"$displayName\" (.$ext) is a binary or office format that cannot be sent directly. Convert documents to PDF or plain text first.",
        )
      }

      // 2. Route SVG to plain text (XML) rather than raster Bitmap decoding
      if (ext == "svg" || reportedMime == "image/svg+xml") {
        return@withContext prepareTextAttachment(
          appContext = appContext,
          resolver = resolver,
          sourceUri = sourceUri,
          displayName = displayName,
          reportedMime = "image/svg+xml",
          limits = limits,
        )
      }

      // 3. Disambiguate TypeScript (.ts) from MPEG-TS ("video/mp2t") by inspecting header bytes
      if (ext in TYPESCRIPT_EXTENSIONS) {
        val looksLikeMpegTsVideo =
          if (ext == "ts" && reportedMime == "video/mp2t") {
            val header = sniffHeaderBytes(resolver, sourceUri)
            header != null &&
              header.isNotEmpty() &&
              header[0] == 0x47.toByte() &&
              decodeStrictUtf8OrNull(header) == null
          } else {
            false
          }
        if (looksLikeMpegTsVideo) {
          return@withContext prepareVideoAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = "video/mp2t",
            ext = "ts",
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        }
        return@withContext prepareTextAttachment(
          appContext = appContext,
          resolver = resolver,
          sourceUri = sourceUri,
          displayName = displayName,
          reportedMime = "text/typescript",
          limits = limits,
        )
      }

      val isGenericMime = reportedMime == null || reportedMime in GENERIC_MIME_TYPES

      // 4. Primary classification from trusted MIME / extension
      when {
        isZipFile(reportedMime, ext) ->
          prepareZipAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            existingAttachments = existingAttachments,
            limits = limits,
          )
        isUnsupportedArchive(reportedMime, ext) ->
          AttachmentPrepareResult.Failure(
            AttachmentFailureReason.UNSUPPORTED_ARCHIVE,
            "Only .zip archives are supported",
          )
        isImageFile(reportedMime, ext) ->
          prepareImageAttachment(
            appContext = appContext,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        isPdfFile(reportedMime, ext) ->
          preparePdfAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        isAudioFile(reportedMime, ext) ->
          prepareAudioAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        isVideoFile(reportedMime, ext) ->
          prepareVideoAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        isKnownTextFile(reportedMime, ext) ->
          prepareTextAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            limits = limits,
          )
        isGenericMime || ext.isEmpty() ->
          prepareBySniffingHeader(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            existingAttachments = existingAttachments,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
        else ->
          prepareBySniffingHeader(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            existingAttachments = existingAttachments,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
            limits = limits,
          )
      }
    }

  private suspend fun prepareBySniffingHeader(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    ext: String,
    existingAttachments: List<PendingAttachment>,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val header =
      try {
        sniffHeaderBytes(resolver, sourceUri)
      } catch (se: SecurityException) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PERMISSION_DENIED,
          "Permission denied reading \"$displayName\". Please select the file again.",
        )
      } catch (t: Throwable) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.IO_ERROR,
          "Could not open \"$displayName\": ${t.message ?: "I/O error"}",
        )
      }

    if (header == null) {
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.IO_ERROR,
        "Could not open \"$displayName\".",
      )
    }

    return when (sniffCategory(header)) {
      SniffedCategory.ZIP ->
        prepareZipAttachment(
          appContext = appContext,
          resolver = resolver,
          sourceUri = sourceUri,
          displayName = if (ext.isEmpty()) "$displayName.zip" else displayName,
          existingAttachments = existingAttachments,
          limits = limits,
        )
      SniffedCategory.UNSUPPORTED_ARCHIVE ->
        AttachmentPrepareResult.Failure(
          AttachmentFailureReason.UNSUPPORTED_ARCHIVE,
          "Only .zip archives are supported",
        )
      SniffedCategory.PDF ->
        preparePdfAttachment(
          appContext = appContext,
          resolver = resolver,
          sourceUri = sourceUri,
          displayName = if (ext.isEmpty()) "$displayName.pdf" else displayName,
          currentInlineBinaryBytes = currentInlineBinaryBytes,
          limits = limits,
        )
      SniffedCategory.IMAGE_JPEG ->
        prepareImageAttachment(
          appContext,
          sourceUri,
          displayName,
          "image/jpeg",
          ext.ifBlank { "jpg" },
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.IMAGE_PNG ->
        prepareImageAttachment(
          appContext,
          sourceUri,
          displayName,
          "image/png",
          ext.ifBlank { "png" },
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.IMAGE_WEBP ->
        prepareImageAttachment(
          appContext,
          sourceUri,
          displayName,
          "image/webp",
          ext.ifBlank { "webp" },
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.IMAGE_GIF ->
        prepareImageAttachment(
          appContext,
          sourceUri,
          displayName,
          "image/gif",
          ext.ifBlank { "gif" },
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.IMAGE_BMP ->
        prepareImageAttachment(
          appContext,
          sourceUri,
          displayName,
          "image/bmp",
          ext.ifBlank { "bmp" },
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.AUDIO_MP3 ->
        prepareAudioAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "audio/mpeg",
          "mp3",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.AUDIO_WAV ->
        prepareAudioAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "audio/wav",
          "wav",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.AUDIO_FLAC ->
        prepareAudioAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "audio/flac",
          "flac",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.AUDIO_OGG ->
        prepareAudioAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "audio/ogg",
          "ogg",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.VIDEO_MP4 ->
        prepareVideoAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "video/mp4",
          "mp4",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.VIDEO_WEBM ->
        prepareVideoAttachment(
          appContext,
          resolver,
          sourceUri,
          displayName,
          "video/webm",
          "webm",
          currentInlineBinaryBytes,
          limits,
        )
      SniffedCategory.BINARY_EXECUTABLE_OR_DB ->
        AttachmentPrepareResult.Failure(
          AttachmentFailureReason.UNSUPPORTED_BINARY,
          "\"$displayName\" is a binary file and cannot be attached as text.",
        )
      SniffedCategory.UNKNOWN ->
        prepareTextAttachment(
          appContext = appContext,
          resolver = resolver,
          sourceUri = sourceUri,
          displayName = displayName,
          reportedMime = reportedMime,
          limits = limits,
        )
    }
  }

  private fun sniffHeaderBytes(resolver: ContentResolver, uri: Uri): ByteArray? {
    val input = resolver.openInputStream(uri) ?: return null
    return input.use { stream ->
      val buf = ByteArray(SNIFF_BUFFER_BYTES)
      var offset = 0
      while (offset < buf.size) {
        val read = stream.read(buf, offset, buf.size - offset)
        if (read <= 0) break
        offset += read
      }
      buf.copyOf(offset)
    }
  }

  private fun sniffCategory(bytes: ByteArray): SniffedCategory {
    if (bytes.isEmpty()) return SniffedCategory.UNKNOWN

    // Check ASCII/magic prefixes cleanly
    if (startsWith(bytes, byteArrayOf(0x50, 0x4B, 0x03, 0x04)) ||
      startsWith(bytes, byteArrayOf(0x50, 0x4B, 0x05, 0x06)) ||
      startsWith(bytes, byteArrayOf(0x50, 0x4B, 0x01, 0x02))
    ) {
      return SniffedCategory.ZIP
    }
    if (startsWithAscii(bytes, "%PDF-") || containsAsciiInFirstBytes(bytes, "%PDF-", 64)) {
      return SniffedCategory.PDF
    }
    if (startsWith(bytes, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) || // Rar!
      startsWith(bytes, byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)) || // 7z
      startsWith(bytes, byteArrayOf(0x1F, 0x8B.toByte())) // gzip
    ) {
      return SniffedCategory.UNSUPPORTED_ARCHIVE
    }
    if (startsWith(bytes, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) {
      return SniffedCategory.IMAGE_JPEG
    }
    if (startsWith(
        bytes,
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
      )
    ) {
      return SniffedCategory.IMAGE_PNG
    }
    if (bytes.size >= 12 &&
      startsWithAscii(bytes, "RIFF") &&
      matchesAsciiAt(bytes, 8, "WEBP")
    ) {
      return SniffedCategory.IMAGE_WEBP
    }
    if (startsWithAscii(bytes, "GIF87a") || startsWithAscii(bytes, "GIF89a")) {
      return SniffedCategory.IMAGE_GIF
    }
    if (bytes.size >= 2 && bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()) {
      return SniffedCategory.IMAGE_BMP
    }
    if (bytes.size >= 12 &&
      startsWithAscii(bytes, "RIFF") &&
      matchesAsciiAt(bytes, 8, "WAVE")
    ) {
      return SniffedCategory.AUDIO_WAV
    }
    if (startsWithAscii(bytes, "ID3") ||
      (bytes.size >= 2 &&
        bytes[0] == 0xFF.toByte() &&
        (bytes[1].toInt() and 0xE0) == 0xE0 &&
        (bytes[1].toInt() and 0x06) != 0)
    ) {
      return SniffedCategory.AUDIO_MP3
    }
    if (startsWithAscii(bytes, "fLaC")) {
      return SniffedCategory.AUDIO_FLAC
    }
    if (startsWithAscii(bytes, "OggS")) {
      return SniffedCategory.AUDIO_OGG
    }
    if (bytes.size >= 12 && matchesAsciiAt(bytes, 4, "ftyp")) {
      return SniffedCategory.VIDEO_MP4
    }
    if (startsWith(bytes, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))) {
      return SniffedCategory.VIDEO_WEBM
    }
    if (startsWith(bytes, byteArrayOf(0x7F, 0x45, 0x4C, 0x46)) || // ELF
      startsWith(bytes, byteArrayOf(0x4D, 0x5A)) || // PE/MZ
      startsWithAscii(bytes, "SQLite format 3") ||
      bytes.any { it.toInt() == 0 }
    ) {
      return SniffedCategory.BINARY_EXECUTABLE_OR_DB
    }
    return SniffedCategory.UNKNOWN
  }

  private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
    if (bytes.size < prefix.size) return false
    for (i in prefix.indices) {
      if (bytes[i] != prefix[i]) return false
    }
    return true
  }

  private fun startsWithAscii(bytes: ByteArray, ascii: String): Boolean =
    matchesAsciiAt(bytes, 0, ascii)

  private fun matchesAsciiAt(bytes: ByteArray, offset: Int, ascii: String): Boolean {
    if (bytes.size < offset + ascii.length) return false
    for (i in ascii.indices) {
      if (bytes[offset + i].toInt() != ascii[i].code) return false
    }
    return true
  }

  private fun containsAsciiInFirstBytes(bytes: ByteArray, ascii: String, window: Int): Boolean {
    val limit = minOf(bytes.size, window) - ascii.length
    if (limit < 0) return false
    for (start in 0..limit) {
      if (matchesAsciiAt(bytes, start, ascii)) return true
    }
    return false
  }

  private suspend fun prepareZipAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    existingAttachments: List<PendingAttachment>,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val archiveName = displayName.ifBlank { "archive.zip" }
    val zipId = UUID.randomUUID().toString()
    val attachmentsRoot = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val copiedZipFile = File(attachmentsRoot, "$zipId.zip")
    val extractDir = File(File(attachmentsRoot, "extracted"), zipId).apply { mkdirs() }
    val extractCanonicalRoot = extractDir.canonicalFile
    val preparedEntries = ArrayList<PendingAttachment>()
    val maxZipMb = (limits.maxZipExtractedBytes / (1024L * 1024L)).coerceAtLeast(1L)

    return try {
      val input =
        resolver.openInputStream(sourceUri)
          ?: return AttachmentPrepareResult.Failure(
            AttachmentFailureReason.IO_ERROR,
            "Could not open archive \"$archiveName\".",
          )

      var copiedZipBytes = 0L
      input.use { src ->
        FileOutputStream(copiedZipFile).use { dst ->
          val buf = ByteArray(16 * 1024)
          while (true) {
            val read = src.read(buf)
            if (read <= 0) break
            copiedZipBytes += read
            if (copiedZipBytes > limits.maxZipExtractedBytes) {
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                "Archive \"$archiveName\" exceeds the $maxZipMb MB size limit.",
              )
            }
            dst.write(buf, 0, read)
          }
        }
      }

      if (copiedZipBytes <= 0L) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.DECODE_FAILED,
          "Archive \"$archiveName\" is empty.",
        )
      }

      val currentRunningList = existingAttachments.toMutableList()
      var totalExtractedBytes = 0L
      var nonIgnoredEntries = 0
      var skippedCount = 0
      var nestedZipCount = 0
      var sawZipMagicHeader = false

      copiedZipFile.inputStream().use { rawStream ->
        ZipInputStream(rawStream).use { zip ->
          var entry = zip.nextEntry
          while (entry != null) {
            sawZipMagicHeader = true
            if (!entry.isDirectory) {
              val rawEntryName = entry.name
              if (shouldIgnoreZipEntry(rawEntryName, limits.ignoreBuildOutputDirsInZip)) {
                skippedCount++
                zip.closeEntry()
                entry = zip.nextEntry
                continue
              }

              nonIgnoredEntries++
              if (nonIgnoredEntries > limits.maxZipEntries) {
                cleanupPreparedFiles(preparedEntries)
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                  "Archive \"$archiveName\" contains more than ${limits.maxZipEntries} files and cannot be attached.",
                )
              }

              // Zip-Slip path traversal guard using canonical path verification
              val normalizedTarget = File(extractDir, rawEntryName).canonicalFile
              if (!normalizedTarget.path.startsWith(extractCanonicalRoot.path + File.separator)) {
                cleanupPreparedFiles(preparedEntries)
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.DECODE_FAILED,
                  "Archive \"$archiveName\" contains an unsafe file path and was rejected.",
                )
              }

              // Header-declared single entry size guard before inflating bytes
              if (entry.size > limits.maxZipSingleEntryBytes) {
                cleanupPreparedFiles(preparedEntries)
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                  "Entry \"${rawEntryName}\" in \"$archiveName\" exceeds the $maxZipMb MB extracted limit.",
                )
              }

              val entryExt = normalizedTarget.name.substringAfterLast('.', "").lowercase()
              if (entryExt == "zip") {
                nestedZipCount++
                skippedCount++
                zip.closeEntry()
                entry = zip.nextEntry
                continue
              }
              if (entryExt in UNSUPPORTED_ARCHIVE_EXTENSIONS || entryExt in UNSUPPORTED_BINARY_EXTENSIONS) {
                skippedCount++
                zip.closeEntry()
                entry = zip.nextEntry
                continue
              }

              normalizedTarget.parentFile?.mkdirs()
              var entryBytes = 0L
              FileOutputStream(normalizedTarget).use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                  val read = zip.read(buf)
                  if (read <= 0) break
                  entryBytes += read
                  totalExtractedBytes += read

                  if (entryBytes > limits.maxZipSingleEntryBytes ||
                    totalExtractedBytes > limits.maxZipExtractedBytes
                  ) {
                    cleanupPreparedFiles(preparedEntries)
                    return AttachmentPrepareResult.Failure(
                      AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                      "Archive \"$archiveName\" exceeds the $maxZipMb MB total extracted size limit.",
                    )
                  }

                  if (
                    copiedZipBytes > 0L &&
                      totalExtractedBytes >= limits.zipBombMinCheckBytes &&
                      (totalExtractedBytes.toDouble() / copiedZipBytes.toDouble()) >
                        limits.maxZipCompressionRatio
                  ) {
                    cleanupPreparedFiles(preparedEntries)
                    val ratio = (totalExtractedBytes / copiedZipBytes).coerceAtLeast(1L)
                    return AttachmentPrepareResult.Failure(
                      AttachmentFailureReason.UNSUPPORTED_ARCHIVE,
                      "Archive \"$archiveName\" rejected by ZIP bomb protection (compression ratio ${ratio}:1 exceeds safe limit within $maxZipMb MB budget).",
                    )
                  }

                  out.write(buf, 0, read)
                }
              }

              val entryDisplayName = rawEntryName.trimStart('/', '\\')
              val entryResult =
                prepareExtractedFile(
                  appContext = appContext,
                  extractedFile = normalizedTarget,
                  relativeDisplayName = entryDisplayName,
                  archiveName = archiveName,
                  existingAttachments = currentRunningList,
                  limits = limits,
                )
              when (entryResult) {
                is AttachmentPrepareResult.Success -> {
                  preparedEntries.add(entryResult.attachment)
                  currentRunningList.add(entryResult.attachment)
                }
                else -> skippedCount++
              }
              // Delete temporary extracted copy immediately so peak disk stays minimal
              normalizedTarget.delete()
            }
            zip.closeEntry()
            entry = zip.nextEntry
          }
        }
      }

      if (!sawZipMagicHeader) {
        cleanupPreparedFiles(preparedEntries)
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.DECODE_FAILED,
          "\"$archiveName\" is not a valid or non-empty ZIP archive.",
        )
      }

      if (preparedEntries.isEmpty()) {
        val message =
          if (nestedZipCount > 0) {
            "Nested ZIP files are not supported"
          } else {
            "No supported text, code, image, audio, video, or PDF files were found inside \"$archiveName\"."
          }
        return AttachmentPrepareResult.Failure(AttachmentFailureReason.DECODE_FAILED, message)
      }

      val primarilyCode = CodeModeHelper.isPrimarilyCodeArchive(preparedEntries)
      val baseSummary = "Extracted ${preparedEntries.size} files from $archiveName"
      val summary =
        if (skippedCount > 0 && nestedZipCount == 0) {
          "$baseSummary ($skippedCount unsupported or ignored entries skipped)"
        } else {
          baseSummary
        }

      AttachmentPrepareResult.ZipExtracted(
        archiveName = archiveName,
        attachments = preparedEntries,
        skippedEntries = skippedCount,
        nestedZipCount = nestedZipCount,
        isPrimarilyCode = primarilyCode,
        summaryMessage = summary,
      )
    } catch (se: SecurityException) {
      cleanupPreparedFiles(preparedEntries)
      Log.e(TAG, "SecurityException reading ZIP URI: $sourceUri", se)
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PERMISSION_DENIED,
        "Permission denied reading \"$archiveName\". Please select the file again.",
      )
    } catch (t: Throwable) {
      cleanupPreparedFiles(preparedEntries)
      Log.e(TAG, "Error extracting ZIP archive $sourceUri", t)
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.DECODE_FAILED,
        "Could not extract \"$archiveName\": ${t.message ?: "corrupted archive"}",
      )
    } finally {
      copiedZipFile.delete()
      extractDir.deleteRecursively()
    }
  }

  private fun cleanupPreparedFiles(attachments: List<PendingAttachment>) {
    for (att in attachments) {
      runCatching { File(att.localPath).delete() }
    }
  }

  private suspend fun prepareExtractedFile(
    appContext: Context,
    extractedFile: File,
    relativeDisplayName: String,
    archiveName: String,
    existingAttachments: List<PendingAttachment>,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val fileUri = Uri.fromFile(extractedFile)
    return when (val result = prepareAttachment(appContext, fileUri, existingAttachments, limits)) {
      is AttachmentPrepareResult.Success ->
        AttachmentPrepareResult.Success(
          result.attachment.copy(
            displayName = relativeDisplayName.ifBlank { result.attachment.displayName },
            fromArchiveName = archiveName,
          )
        )
      else -> result
    }
  }

  private fun shouldIgnoreZipEntry(rawName: String, ignoreBuildOutputDirs: Boolean): Boolean {
    val normalized = rawName.replace('\\', '/')
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return true
    if (ignoreBuildOutputDirs && segments.dropLast(1).any { it.lowercase() in IGNORED_ZIP_DIRS }) {
      return true
    }
    val base = segments.last()
    return base == ".DS_Store" || base.startsWith("._")
  }

  private fun prepareImageAttachment(
    appContext: Context,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    ext: String,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val id = UUID.randomUUID().toString()
    val optimizeResult =
      ImageProcessor.decodeAndOptimizeImageFile(
        appContext = appContext,
        sourceUri = sourceUri,
        targetDir = dir,
        id = id,
        reportedMime = reportedMime,
        ext = ext,
      )

    val optimized =
      optimizeResult.getOrElse { err ->
        return when (err) {
          is SecurityException ->
            AttachmentPrepareResult.Failure(
              AttachmentFailureReason.PERMISSION_DENIED,
              "Permission denied reading \"$displayName\". Please select the file again.",
            )
          is IllegalArgumentException ->
            AttachmentPrepareResult.Failure(
              AttachmentFailureReason.DECODE_FAILED,
              err.message ?: "Could not decode image \"$displayName\".",
            )
          else ->
            AttachmentPrepareResult.Failure(
              AttachmentFailureReason.IO_ERROR,
              err.message ?: "Could not read image \"$displayName\".",
            )
        }
      }

    val compressedBytes = optimized.sizeBytes
    val needsCloud = compressedBytes > limits.supabaseOffloadThresholdBytes
    val usesFilesApi = compressedBytes > limits.geminiFilesApiThresholdBytes
    if (!usesFilesApi && currentInlineBinaryBytes + compressedBytes > limits.maxCombinedBinaryBytes) {
      optimized.file.delete()
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
        "Attachments exceed the 15 MB inline request limit.",
      )
    }

    val safeName = if (displayName.isBlank()) "image.${optimized.file.extension}" else displayName
    return AttachmentPrepareResult.Success(
      PendingAttachment(
        id = id,
        type = AttachmentTypes.IMAGE,
        displayName = safeName,
        mimeType = optimized.mimeType,
        localPath = optimized.file.absolutePath,
        sizeBytes = compressedBytes,
        needsCloudUpload = needsCloud,
        uploadStatus = if (needsCloud) AttachmentUploadStatus.UPLOADING else AttachmentUploadStatus.NONE,
      )
    )
  }

  private fun preparePdfAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val header =
      try {
        sniffHeaderBytes(resolver, sourceUri)
      } catch (se: SecurityException) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PERMISSION_DENIED,
          "Permission denied reading \"$displayName\". Please select the file again.",
        )
      } catch (t: Throwable) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.IO_ERROR,
          "Could not open PDF \"$displayName\": ${t.message ?: "I/O error"}",
        )
      }

    if (header == null) {
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.IO_ERROR,
        "Could not open PDF \"$displayName\".",
      )
    }
    if (header.isEmpty()) {
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.DECODE_FAILED,
        "Selected PDF \"$displayName\" is empty.",
      )
    }
    if (!containsAsciiInFirstBytes(header, "%PDF-", SNIFF_BUFFER_BYTES)) {
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.DECODE_FAILED,
        "\"$displayName\" is not a valid PDF document.",
      )
    }

    return prepareBinaryStreamAttachment(
      appContext = appContext,
      resolver = resolver,
      sourceUri = sourceUri,
      displayName = displayName.ifBlank { "document.pdf" },
      attachmentType = AttachmentTypes.PDF,
      resolvedMime = "application/pdf",
      fileExtension = "pdf",
      typeLabel = "PDF",
      currentInlineBinaryBytes = currentInlineBinaryBytes,
      limits = limits,
    )
  }

  private fun prepareAudioAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    ext: String,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val resolvedMime =
      reportedMime
        ?.takeIf { it.startsWith("audio/", ignoreCase = true) && it != "audio/*" }
        ?.lowercase()
        ?: inferAudioMime(ext)
    val fileExt = ext.takeIf { it in AUDIO_EXTENSIONS } ?: "mp3"
    return prepareBinaryStreamAttachment(
      appContext = appContext,
      resolver = resolver,
      sourceUri = sourceUri,
      displayName = displayName.ifBlank { "audio.$fileExt" },
      attachmentType = AttachmentTypes.AUDIO,
      resolvedMime = resolvedMime,
      fileExtension = fileExt,
      typeLabel = "audio file",
      currentInlineBinaryBytes = currentInlineBinaryBytes,
      limits = limits,
    )
  }

  private fun prepareVideoAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    ext: String,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val resolvedMime =
      reportedMime
        ?.takeIf { it.startsWith("video/", ignoreCase = true) && it != "video/*" }
        ?.lowercase()
        ?: inferVideoMime(ext)
    val fileExt = ext.takeIf { it in VIDEO_EXTENSIONS } ?: "mp4"
    return prepareBinaryStreamAttachment(
      appContext = appContext,
      resolver = resolver,
      sourceUri = sourceUri,
      displayName = displayName.ifBlank { "video.$fileExt" },
      attachmentType = AttachmentTypes.VIDEO,
      resolvedMime = resolvedMime,
      fileExtension = fileExt,
      typeLabel = "video file",
      currentInlineBinaryBytes = currentInlineBinaryBytes,
      limits = limits,
    )
  }

  private fun prepareBinaryStreamAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    attachmentType: String,
    resolvedMime: String,
    fileExtension: String,
    typeLabel: String,
    currentInlineBinaryBytes: Long,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val id = UUID.randomUUID().toString()
    val outFile = File(dir, "$id.$fileExtension")

    return try {
      val reportedSize = queryFileSize(resolver, sourceUri)
      if (reportedSize != null && reportedSize > limits.maxCloudSingleFileBytes) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
          "\"$displayName\" exceeds the ${limits.maxCloudSingleFileBytes / (1024L * 1024L)} MB maximum file size.",
        )
      }

      val input = resolver.openInputStream(sourceUri)
      if (input == null) {
        Log.e(TAG, "openInputStream returned null for $typeLabel URI: $sourceUri")
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.IO_ERROR,
          "Could not open $typeLabel \"$displayName\".",
        )
      }

      var totalCopied = 0L
      input.use { src ->
        FileOutputStream(outFile).use { dst ->
          val buffer = ByteArray(16 * 1024)
          while (true) {
            val read = src.read(buffer)
            if (read <= 0) break
            totalCopied += read
            if (totalCopied > limits.maxCloudSingleFileBytes) {
              outFile.delete()
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                "\"$displayName\" exceeds the ${limits.maxCloudSingleFileBytes / (1024L * 1024L)} MB maximum file size.",
              )
            }
            dst.write(buffer, 0, read)
          }
        }
      }

      if (totalCopied <= 0L) {
        outFile.delete()
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.DECODE_FAILED,
          "Selected $typeLabel \"$displayName\" is empty.",
        )
      }

      val usesFilesApi = totalCopied > limits.geminiFilesApiThresholdBytes
      if (!usesFilesApi && currentInlineBinaryBytes + totalCopied > limits.maxCombinedBinaryBytes) {
        outFile.delete()
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
          "Adding \"$displayName\" exceeds the 15 MB inline request limit.",
        )
      }

      val needsCloudUpload = totalCopied > limits.supabaseOffloadThresholdBytes
      AttachmentPrepareResult.Success(
        PendingAttachment(
          id = id,
          type = attachmentType,
          displayName = displayName,
          mimeType = resolvedMime,
          localPath = outFile.absolutePath,
          sizeBytes = totalCopied,
          needsCloudUpload = needsCloudUpload,
          uploadStatus =
            if (needsCloudUpload) AttachmentUploadStatus.UPLOADING else AttachmentUploadStatus.NONE,
        )
      )
    } catch (se: SecurityException) {
      Log.e(TAG, "SecurityException reading $typeLabel URI: $sourceUri", se)
      outFile.delete()
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PERMISSION_DENIED,
        "Permission denied reading \"$displayName\". Please select the file again.",
      )
    } catch (t: Throwable) {
      Log.e(TAG, "Error preparing $typeLabel attachment $sourceUri", t)
      outFile.delete()
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.IO_ERROR,
        "Could not read $typeLabel \"$displayName\": ${t.message ?: "I/O error"}",
      )
    }
  }

  private fun prepareTextAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    limits: AttachmentLimits,
  ): AttachmentPrepareResult {
    return try {
      val input = resolver.openInputStream(sourceUri)
      if (input == null) {
        Log.e(TAG, "openInputStream returned null for text URI: $sourceUri")
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.IO_ERROR,
          "Could not open \"$displayName\".",
        )
      }

      val rawBytes =
        input.use { stream ->
          val out = ByteArrayOutputStream()
          val buffer = ByteArray(16 * 1024)
          var total = 0L
          while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            // Reject NUL-containing binary streams immediately without buffering up to 4 MB
            for (i in 0 until read) {
              if (buffer[i].toInt() == 0) {
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.UNSUPPORTED_BINARY,
                  "\"$displayName\" is not a readable plain-text file.",
                )
              }
            }
            total += read
            if (total > MAX_RAW_TEXT_READ_BYTES) {
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.TEXT_TOO_LONG,
                "\"$displayName\" is too large (max ${limits.maxTextChars} characters).",
              )
            }
            out.write(buffer, 0, read)
          }
          out.toByteArray()
        }

      val decodedText =
        decodeStrictUtf8OrNull(rawBytes)
          ?: return AttachmentPrepareResult.Failure(
            AttachmentFailureReason.UNSUPPORTED_BINARY,
            "\"$displayName\" is not a readable plain-text file.",
          )

      if (decodedText.length > limits.maxTextChars) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.TEXT_TOO_LONG,
          "\"$displayName\" has ${decodedText.length} characters (max ${limits.maxTextChars}).",
        )
      }

      val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
      val id = UUID.randomUUID().toString()
      val outFile = File(dir, "$id.txt")
      outFile.writeText(decodedText, Charsets.UTF_8)

      val cleanMime =
        when {
          reportedMime == "image/svg+xml" -> "image/svg+xml"
          reportedMime?.startsWith("text/") == true -> reportedMime
          else -> "text/plain"
        }

      AttachmentPrepareResult.Success(
        PendingAttachment(
          id = id,
          type = AttachmentTypes.TEXT,
          displayName = displayName.ifBlank { "notes.txt" },
          mimeType = cleanMime,
          localPath = outFile.absolutePath,
          sizeBytes = outFile.length(),
        )
      )
    } catch (se: SecurityException) {
      Log.e(TAG, "SecurityException reading text URI: $sourceUri", se)
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PERMISSION_DENIED,
        "Permission denied reading \"$displayName\".",
      )
    } catch (t: Throwable) {
      Log.e(TAG, "Error preparing text attachment $sourceUri", t)
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.IO_ERROR,
        "Could not read \"$displayName\": ${t.message ?: "I/O error"}",
      )
    }
  }

  /**
   * Decodes [bytes] strictly as UTF-8, rejecting binary files (malformed UTF-8 or NUL bytes).
   */
  fun decodeStrictUtf8OrNull(bytes: ByteArray): String? {
    for (b in bytes) {
      if (b.toInt() == 0) return null
    }
    return try {
      val decoder =
        Charsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
      decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
      null
    }
  }

  /**
   * Streams a local binary file (image, PDF, audio, or small video) to Base64 without newlines or
   * double-allocating raw file arrays on the heap.
   */
  suspend fun readFileAsBase64(context: Context, localPathOrUri: String): String? =
    withContext(Dispatchers.IO) {
      val directFile =
        when {
          localPathOrUri.startsWith("/") -> File(localPathOrUri)
          localPathOrUri.startsWith("file://") -> Uri.parse(localPathOrUri).path?.let(::File)
          else -> null
        }
      if (directFile != null && directFile.exists()) {
        return@withContext ImageProcessor.streamFileToBase64(directFile)
      }
      ImageProcessor.encodeUriToBase64(context, localPathOrUri)
    }

  suspend fun readTextAttachmentContent(localPath: String): String? =
    withContext(Dispatchers.IO) {
      runCatching {
          val file = File(localPath)
          if (!file.exists()) return@runCatching null
          file.readText(Charsets.UTF_8).take(MAX_TEXT_CHARS)
        }
        .onFailure { Log.e(TAG, "Failed to read text attachment $localPath", it) }
        .getOrNull()
    }

  /**
   * Deletes an app-private temporary attachment or image file safely without touching arbitrary paths.
   */
  fun deleteLocalFileQuietly(context: Context, localPath: String?) {
    if (localPath.isNullOrBlank()) return
    val resolved =
      when {
        localPath.startsWith("/") -> File(localPath)
        localPath.startsWith("file://") -> Uri.parse(localPath).path?.let(::File)
        else -> null
      } ?: return
    val appFilesRoot = runCatching { context.applicationContext.filesDir.canonicalPath }.getOrNull() ?: return
    val canonicalTarget = runCatching { resolved.canonicalPath }.getOrNull() ?: return
    val attachmentsPrefix = File(appFilesRoot, ATTACHMENTS_DIR).path + File.separator
    val imagesPrefix = File(appFilesRoot, IMAGES_DIR).path + File.separator
    if (canonicalTarget.startsWith(attachmentsPrefix) || canonicalTarget.startsWith(imagesPrefix)) {
      runCatching { resolved.delete() }
    }
  }

  /**
   * Sweeps stale temporary attachment files inside app-private storage that are not referenced by
   * any persisted Room message or active composer draft.
   */
  suspend fun cleanupOrphanedFiles(
    context: Context,
    activeReferencedPaths: Set<String>,
    minAgeMs: Long = 24L * 60L * 60L * 1000L,
  ) =
    withContext(Dispatchers.IO) {
      val cutoffMs = System.currentTimeMillis() - minAgeMs
      val rootDirs =
        listOf(
          File(context.applicationContext.filesDir, ATTACHMENTS_DIR),
          File(context.applicationContext.filesDir, IMAGES_DIR),
        )
      for (dir in rootDirs) {
        if (!dir.exists() || !dir.isDirectory) continue
        dir.listFiles()?.forEach { child ->
          if (child.isFile &&
            child.lastModified() < cutoffMs &&
            child.absolutePath !in activeReferencedPaths &&
            Uri.fromFile(child).toString() !in activeReferencedPaths
          ) {
            runCatching { child.delete() }
          }
        }
      }
    }

  fun readUriAsValidatedUtf8(
    context: Context,
    uri: Uri,
    maxChars: Int = MAX_TEXT_CHARS,
  ): Result<Pair<String, String>> {
    val resolver = context.applicationContext.contentResolver
    val name = resolveDisplayName(resolver, uri)
    return try {
      val input =
        resolver.openInputStream(uri)
          ?: return Result.failure(IllegalStateException("Could not open $name"))
      val bytes =
        input.use { stream ->
          val out = ByteArrayOutputStream()
          val buf = ByteArray(16 * 1024)
          var total = 0L
          while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            for (i in 0 until read) {
              if (buf[i].toInt() == 0) {
                return Result.failure(IllegalArgumentException("$name is not a valid UTF-8 text file."))
              }
            }
            total += read
            if (total > MAX_RAW_TEXT_READ_BYTES) {
              return Result.failure(IllegalArgumentException("$name exceeds size limit."))
            }
            out.write(buf, 0, read)
          }
          out.toByteArray()
        }
      val text =
        decodeStrictUtf8OrNull(bytes)
          ?: return Result.failure(IllegalArgumentException("$name is not a valid UTF-8 text file."))
      if (text.length > maxChars) {
        return Result.failure(IllegalArgumentException("$name exceeds $maxChars characters."))
      }
      Result.success(name to text)
    } catch (t: Throwable) {
      Result.failure(t)
    }
  }

  fun formatTextAttachmentForPrompt(displayName: String, content: String): String =
    "[Attached file: $displayName]\n```\n$content\n```"

  fun resolveDisplayName(resolver: ContentResolver, uri: Uri): String {
    if (uri.scheme == "file") {
      return uri.lastPathSegment ?: "file"
    }
    runCatching {
      resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0) {
            val value = cursor.getString(idx)
            if (!value.isNullOrBlank()) return value
          }
        }
      }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "file" } ?: "file"
  }

  private fun queryFileSize(resolver: ContentResolver, uri: Uri): Long? {
    if (uri.scheme == "file" && uri.path != null) {
      return File(uri.path!!).takeIf { it.exists() }?.length()
    }
    return runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
          if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
          } else {
            null
          }
        }
      }
      .getOrNull()
  }

  internal fun isZipFile(mimeType: String?, ext: String): Boolean =
    mimeType.equals("application/zip", ignoreCase = true) ||
      mimeType.equals("application/x-zip-compressed", ignoreCase = true) ||
      ext == "zip"

  internal fun isUnsupportedArchive(mimeType: String?, ext: String): Boolean =
    ext in UNSUPPORTED_ARCHIVE_EXTENSIONS ||
      mimeType.equals("application/x-rar-compressed", ignoreCase = true) ||
      mimeType.equals("application/vnd.rar", ignoreCase = true) ||
      mimeType.equals("application/x-7z-compressed", ignoreCase = true) ||
      mimeType.equals("application/x-tar", ignoreCase = true) ||
      mimeType.equals("application/gzip", ignoreCase = true)

  internal fun isImageFile(mimeType: String?, ext: String): Boolean {
    if (mimeType.equals("image/svg+xml", ignoreCase = true) || ext == "svg") return false
    return mimeType?.startsWith("image/", ignoreCase = true) == true || ext in IMAGE_EXTENSIONS
  }

  internal fun isPdfFile(mimeType: String?, ext: String): Boolean =
    mimeType.equals("application/pdf", ignoreCase = true) || ext == "pdf"

  internal fun isAudioFile(mimeType: String?, ext: String): Boolean =
    mimeType?.startsWith("audio/", ignoreCase = true) == true || ext in AUDIO_EXTENSIONS

  internal fun isVideoFile(mimeType: String?, ext: String): Boolean {
    if (ext in TYPESCRIPT_EXTENSIONS) return false
    return mimeType?.startsWith("video/", ignoreCase = true) == true || ext in VIDEO_EXTENSIONS
  }

  private fun inferAudioMime(ext: String): String =
    when (ext.lowercase()) {
      "wav" -> "audio/wav"
      "m4a" -> "audio/mp4"
      "aac" -> "audio/aac"
      "ogg" -> "audio/ogg"
      "flac" -> "audio/flac"
      "opus" -> "audio/opus"
      else -> "audio/mpeg"
    }

  private fun inferVideoMime(ext: String): String =
    when (ext.lowercase()) {
      "mov" -> "video/quicktime"
      "webm" -> "video/webm"
      "mkv" -> "video/x-matroska"
      "3gp" -> "video/3gpp"
      "avi" -> "video/x-msvideo"
      else -> "video/mp4"
    }

  private fun isKnownTextFile(mimeType: String?, ext: String): Boolean =
    mimeType?.startsWith("text/", ignoreCase = true) == true ||
      mimeType.equals("application/json", ignoreCase = true) ||
      mimeType.equals("application/xml", ignoreCase = true) ||
      mimeType.equals("application/javascript", ignoreCase = true) ||
      mimeType.equals("application/typescript", ignoreCase = true) ||
      mimeType.equals("image/svg+xml", ignoreCase = true) ||
      ext in TEXT_EXTENSIONS
}
