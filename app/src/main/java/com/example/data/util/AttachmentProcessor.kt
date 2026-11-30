package com.example.data.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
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
 * Handles reading, validating, extracting (.zip), copying, and encoding multi-file attachments
 * (images, PDFs, audio, video, ZIP archives, and UTF-8 plain-text/code files) into app-private
 * storage off the main thread.
 */
object AttachmentProcessor {

  private const val TAG = "AttachmentProcessor"
  private const val ATTACHMENTS_DIR = "chat_attachments"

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
  private val UNSUPPORTED_ARCHIVE_EXTENSIONS = setOf("rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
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

  /**
   * Prepares a picked [sourceUri], validates its format and size budget (or safely extracts a
   * `.zip` archive), and copies ready-to-send files into app-private storage.
   */
  suspend fun prepareAttachment(
    context: Context,
    sourceUri: Uri,
    existingAttachments: List<PendingAttachment> = emptyList(),
  ): AttachmentPrepareResult =
    withContext(Dispatchers.IO) {
      val appContext = context.applicationContext
      val resolver = appContext.contentResolver

      val displayName = resolveDisplayName(resolver, sourceUri)
      val reportedMime = runCatching { resolver.getType(sourceUri) }.getOrNull()
      val ext = displayName.substringAfterLast('.', "").lowercase()
      val currentInlineBinaryBytes =
        existingAttachments
          .filter {
            it.type != AttachmentTypes.TEXT &&
              it.sizeBytes <= GEMINI_FILES_API_THRESHOLD_BYTES
          }
          .sumOf { it.sizeBytes }

      when {
        isZipFile(reportedMime, ext) ->
          prepareZipAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            existingAttachments = existingAttachments,
          )
        isUnsupportedArchive(reportedMime, ext) ->
          AttachmentPrepareResult.Failure(
            AttachmentFailureReason.UNSUPPORTED_ARCHIVE,
            "Only .zip archives are supported",
          )
        isImageFile(reportedMime, ext) ->
          prepareImageAttachment(appContext, sourceUri, displayName, currentInlineBinaryBytes)
        isPdfFile(reportedMime, ext) ->
          preparePdfAttachment(appContext, resolver, sourceUri, displayName, currentInlineBinaryBytes)
        isAudioFile(reportedMime, ext) ->
          prepareAudioAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
            ext = ext,
            currentInlineBinaryBytes = currentInlineBinaryBytes,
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
          )
        isKnownTextFile(reportedMime, ext) ->
          prepareTextAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
          )
        else ->
          prepareTextAttachment(
            appContext = appContext,
            resolver = resolver,
            sourceUri = sourceUri,
            displayName = displayName,
            reportedMime = reportedMime,
          )
      }
    }

  private suspend fun prepareZipAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    existingAttachments: List<PendingAttachment>,
  ): AttachmentPrepareResult {
    val archiveName = displayName.ifBlank { "archive.zip" }
    val zipId = UUID.randomUUID().toString()
    val attachmentsRoot = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val copiedZipFile = File(attachmentsRoot, "$zipId.zip")
    val extractDir = File(File(attachmentsRoot, "extracted"), zipId).apply { mkdirs() }
    val extractCanonicalRoot = extractDir.canonicalFile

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
            if (copiedZipBytes > MAX_ZIP_EXTRACTED_BYTES) {
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                "Archive \"$archiveName\" exceeds the 50 MB size limit.",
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

      val preparedEntries = ArrayList<PendingAttachment>()
      val currentRunningList = existingAttachments.toMutableList()
      var totalExtractedBytes = 0L
      var nonIgnoredEntries = 0
      var skippedCount = 0
      var nestedZipCount = 0

      copiedZipFile.inputStream().use { rawStream ->
        ZipInputStream(rawStream).use { zip ->
          var entry = zip.nextEntry
          while (entry != null) {
            if (!entry.isDirectory) {
              val rawEntryName = entry.name
              if (shouldIgnoreZipEntry(rawEntryName)) {
                skippedCount++
                zip.closeEntry()
                entry = zip.nextEntry
                continue
              }

              nonIgnoredEntries++
              if (nonIgnoredEntries > MAX_ZIP_ENTRIES) {
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                  "Archive \"$archiveName\" contains more than $MAX_ZIP_ENTRIES files and cannot be attached.",
                )
              }

              // Zip-Slip path traversal guard using canonical path verification
              val normalizedTarget = File(extractDir, rawEntryName).canonicalFile
              if (!normalizedTarget.path.startsWith(extractCanonicalRoot.path + File.separator)) {
                return AttachmentPrepareResult.Failure(
                  AttachmentFailureReason.DECODE_FAILED,
                  "Archive \"$archiveName\" contains an unsafe file path and was rejected.",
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
              if (entryExt in UNSUPPORTED_ARCHIVE_EXTENSIONS) {
                skippedCount++
                zip.closeEntry()
                entry = zip.nextEntry
                continue
              }

              normalizedTarget.parentFile?.mkdirs()
              FileOutputStream(normalizedTarget).use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                  val read = zip.read(buf)
                  if (read <= 0) break
                  totalExtractedBytes += read
                  if (totalExtractedBytes > MAX_ZIP_EXTRACTED_BYTES) {
                    return AttachmentPrepareResult.Failure(
                      AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                      "Archive \"$archiveName\" exceeds the 50 MB total extracted size limit.",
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
      val summary = "Extracted ${preparedEntries.size} files from $archiveName"

      AttachmentPrepareResult.ZipExtracted(
        archiveName = archiveName,
        attachments = preparedEntries,
        skippedEntries = skippedCount,
        nestedZipCount = nestedZipCount,
        isPrimarilyCode = primarilyCode,
        summaryMessage = summary,
      )
    } catch (se: SecurityException) {
      Log.e(TAG, "SecurityException reading ZIP URI: $sourceUri", se)
      AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PERMISSION_DENIED,
        "Permission denied reading \"$archiveName\". Please select the file again.",
      )
    } catch (t: Throwable) {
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

  private suspend fun prepareExtractedFile(
    appContext: Context,
    extractedFile: File,
    relativeDisplayName: String,
    archiveName: String,
    existingAttachments: List<PendingAttachment>,
  ): AttachmentPrepareResult {
    val fileUri = Uri.fromFile(extractedFile)
    return when (val result = prepareAttachment(appContext, fileUri, existingAttachments)) {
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

  private fun shouldIgnoreZipEntry(rawName: String): Boolean {
    val normalized = rawName.replace('\\', '/')
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return true
    if (segments.dropLast(1).any { it.lowercase() in IGNORED_ZIP_DIRS }) {
      return true
    }
    val base = segments.last()
    return base == ".DS_Store" || base.startsWith("._")
  }

  private fun prepareImageAttachment(
    appContext: Context,
    sourceUri: Uri,
    displayName: String,
    currentInlineBinaryBytes: Long,
  ): AttachmentPrepareResult {
    val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val id = UUID.randomUUID().toString()
    val outFile = File(dir, "$id.jpg")
    val decodeResult = ImageProcessor.decodeAndCompressToJpegFile(appContext, sourceUri, outFile)

    decodeResult.onFailure { err ->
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

    val compressedBytes = outFile.length()
    val needsCloud = compressedBytes > SUPABASE_OFFLOAD_THRESHOLD_BYTES
    val usesFilesApi = compressedBytes > GEMINI_FILES_API_THRESHOLD_BYTES
    if (!usesFilesApi && currentInlineBinaryBytes + compressedBytes > MAX_COMBINED_BINARY_BYTES) {
      outFile.delete()
      return AttachmentPrepareResult.Failure(
        AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
        "Attachments exceed the 15 MB inline request limit.",
      )
    }

    val safeName = if (displayName.isBlank()) "image.jpg" else displayName
    return AttachmentPrepareResult.Success(
      PendingAttachment(
        id = id,
        type = AttachmentTypes.IMAGE,
        displayName = safeName,
        mimeType = "image/jpeg",
        localPath = outFile.absolutePath,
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
  ): AttachmentPrepareResult =
    prepareBinaryStreamAttachment(
      appContext = appContext,
      resolver = resolver,
      sourceUri = sourceUri,
      displayName = displayName.ifBlank { "document.pdf" },
      attachmentType = AttachmentTypes.PDF,
      resolvedMime = "application/pdf",
      fileExtension = "pdf",
      typeLabel = "PDF",
      currentInlineBinaryBytes = currentInlineBinaryBytes,
    )

  private fun prepareAudioAttachment(
    appContext: Context,
    resolver: ContentResolver,
    sourceUri: Uri,
    displayName: String,
    reportedMime: String?,
    ext: String,
    currentInlineBinaryBytes: Long,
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
  ): AttachmentPrepareResult {
    val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
    val id = UUID.randomUUID().toString()
    val outFile = File(dir, "$id.$fileExtension")

    return try {
      val reportedSize = queryFileSize(resolver, sourceUri)
      if (reportedSize != null && reportedSize > MAX_CLOUD_SINGLE_FILE_BYTES) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
          "\"$displayName\" exceeds the 500 MB maximum file size.",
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
            if (totalCopied > MAX_CLOUD_SINGLE_FILE_BYTES) {
              outFile.delete()
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
                "\"$displayName\" exceeds the 500 MB maximum file size.",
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

      val usesFilesApi = totalCopied > GEMINI_FILES_API_THRESHOLD_BYTES
      if (!usesFilesApi && currentInlineBinaryBytes + totalCopied > MAX_COMBINED_BINARY_BYTES) {
        outFile.delete()
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.PAYLOAD_BUDGET_EXCEEDED,
          "Adding \"$displayName\" exceeds the 15 MB inline request limit.",
        )
      }

      val needsCloudUpload = totalCopied > SUPABASE_OFFLOAD_THRESHOLD_BYTES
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
            total += read
            if (total > MAX_RAW_TEXT_READ_BYTES) {
              return AttachmentPrepareResult.Failure(
                AttachmentFailureReason.TEXT_TOO_LONG,
                "\"$displayName\" is too large (max $MAX_TEXT_CHARS characters).",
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

      if (decodedText.length > MAX_TEXT_CHARS) {
        return AttachmentPrepareResult.Failure(
          AttachmentFailureReason.TEXT_TOO_LONG,
          "\"$displayName\" has ${decodedText.length} characters (max $MAX_TEXT_CHARS).",
        )
      }

      val dir = File(appContext.filesDir, ATTACHMENTS_DIR).apply { mkdirs() }
      val id = UUID.randomUUID().toString()
      val outFile = File(dir, "$id.txt")
      outFile.writeText(decodedText, Charsets.UTF_8)

      AttachmentPrepareResult.Success(
        PendingAttachment(
          id = id,
          type = AttachmentTypes.TEXT,
          displayName = displayName.ifBlank { "notes.txt" },
          mimeType = reportedMime?.takeIf { it.startsWith("text/") } ?: "text/plain",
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
   * Encodes a local binary file (JPEG image, PDF, audio, or small video) to Base64 without newlines.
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
        return@withContext runCatching {
            Base64.encodeToString(directFile.readBytes(), Base64.NO_WRAP)
          }
          .onFailure { Log.e(TAG, "Failed to Base64 encode ${directFile.path}", it) }
          .getOrNull()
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

  internal fun isImageFile(mimeType: String?, ext: String): Boolean =
    mimeType?.startsWith("image/", ignoreCase = true) == true || ext in IMAGE_EXTENSIONS

  internal fun isPdfFile(mimeType: String?, ext: String): Boolean =
    mimeType.equals("application/pdf", ignoreCase = true) || ext == "pdf"

  internal fun isAudioFile(mimeType: String?, ext: String): Boolean =
    mimeType?.startsWith("audio/", ignoreCase = true) == true || ext in AUDIO_EXTENSIONS

  internal fun isVideoFile(mimeType: String?, ext: String): Boolean =
    mimeType?.startsWith("video/", ignoreCase = true) == true || ext in VIDEO_EXTENSIONS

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
      ext in TEXT_EXTENSIONS
}
