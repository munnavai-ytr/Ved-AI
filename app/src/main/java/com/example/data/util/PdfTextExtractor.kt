package com.example.data.util

import android.content.Context
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface PdfExtractionResult {
  data class Success(
    val text: String,
    val pageCount: Int,
    val truncated: Boolean = false,
  ) : PdfExtractionResult

  data object EmptyOrScanned : PdfExtractionResult

  data object Encrypted : PdfExtractionResult

  data class Error(val message: String) : PdfExtractionResult
}

/**
 * Streams text extraction page-by-page from PDF documents on disk using temp-file-backed
 * PDFBox storage so large multi-hundred-page PDFs do not exhaust device RAM.
 */
object PdfTextExtractor {
  private const val TAG = "PdfTextExtractor"
  const val DEFAULT_MAX_CHARS = 150_000
  const val DEFAULT_MAX_PAGES = 250

  private val initialized = AtomicBoolean(false)

  private fun ensureInitialized(context: Context) {
    if (initialized.compareAndSet(false, true)) {
      runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
        .onFailure { Log.w(TAG, "PDFBoxResourceLoader init warning: ${it.message}") }
    }
  }

  suspend fun extractText(
    context: Context,
    localPath: String,
    maxChars: Int = DEFAULT_MAX_CHARS,
    maxPages: Int = DEFAULT_MAX_PAGES,
  ): PdfExtractionResult =
    withContext(Dispatchers.IO) {
      val file = File(localPath)
      if (!file.exists() || file.length() <= 0L) {
        return@withContext PdfExtractionResult.Error("PDF file is missing or empty.")
      }

      ensureInitialized(context)
      val tempDir = File(context.applicationContext.cacheDir, "pdfbox_tmp").apply { mkdirs() }
      val memSetting = MemoryUsageSetting.setupTempFileOnly().setTempDir(tempDir)

      try {
        PDDocument.load(file, memSetting).use { doc ->
          val totalPages = doc.numberOfPages
          if (totalPages <= 0) {
            return@withContext PdfExtractionResult.EmptyOrScanned
          }

          val stripper = PDFTextStripper().apply { sortByPosition = true }
          val sb = StringBuilder()
          var truncated = false
          val pagesToRead = minOf(totalPages, maxPages)

          for (page in 1..pagesToRead) {
            stripper.startPage = page
            stripper.endPage = page
            val pageText = stripper.getText(doc).trim()
            if (pageText.isNotEmpty()) {
              val remaining = maxChars - sb.length
              if (remaining <= 0) {
                truncated = true
                break
              }
              if (sb.isNotEmpty()) sb.append("\n\n")
              if (pageText.length > remaining) {
                sb.append(pageText.take(remaining))
                truncated = true
                break
              }
              sb.append(pageText)
            }
          }

          if (totalPages > maxPages) {
            truncated = true
          }

          val resultText = sb.toString().trim()
          if (resultText.isEmpty()) {
            PdfExtractionResult.EmptyOrScanned
          } else {
            val finalText =
              if (truncated) {
                "$resultText\n\n[Truncated after reading up to $pagesToRead of $totalPages pages / $maxChars characters]"
              } else {
                resultText
              }
            PdfExtractionResult.Success(
              text = finalText,
              pageCount = totalPages,
              truncated = truncated,
            )
          }
        }
      } catch (_: InvalidPasswordException) {
        PdfExtractionResult.Encrypted
      } catch (oom: OutOfMemoryError) {
        Log.e(TAG, "OutOfMemoryError reading PDF $localPath", oom)
        PdfExtractionResult.Error("PDF is too complex to extract text on this device.")
      } catch (t: Throwable) {
        Log.e(TAG, "Failed extracting text from PDF $localPath", t)
        PdfExtractionResult.Error(t.message ?: "Could not parse PDF document.")
      }
    }
}
