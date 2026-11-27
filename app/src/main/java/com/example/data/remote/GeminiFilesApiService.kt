package com.example.data.remote

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okio.BufferedSink
import org.json.JSONObject
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Url

@JsonClass(generateAdapter = true)
data class GeminiUploadStartRequest(
  @param:Json(name = "file") val file: GeminiUploadFileMetadata,
)

@JsonClass(generateAdapter = true)
data class GeminiUploadFileMetadata(
  @param:Json(name = "display_name") val displayName: String,
)

@JsonClass(generateAdapter = true)
data class GeminiFileDto(
  @param:Json(name = "name") val name: String = "",
  @param:Json(name = "uri") val uri: String = "",
  @param:Json(name = "mimeType") val mimeType: String? = null,
  @param:Json(name = "state") val state: String? = null,
  @param:Json(name = "sizeBytes") val sizeBytes: String? = null,
)

@JsonClass(generateAdapter = true)
data class GeminiFileEnvelopeDto(
  @param:Json(name = "file") val file: GeminiFileDto? = null,
)

/**
 * Retrofit service implementing Gemini's resumable Files API protocol
 * (`https://generativelanguage.googleapis.com/upload/v1beta/files`) so large media/documents
 * (>4 MB) can be referenced via `fileData.fileUri` instead of base64 `inlineData`.
 */
interface GeminiFilesApiService {

  @POST("upload/v1beta/files")
  suspend fun startResumableUpload(
    @Header("x-goog-api-key") apiKey: String,
    @Header("X-Goog-Upload-Protocol") protocol: String = "resumable",
    @Header("X-Goog-Upload-Command") command: String = "start",
    @Header("X-Goog-Upload-Header-Content-Length") contentLength: Long,
    @Header("X-Goog-Upload-Header-Content-Type") contentType: String,
    @Body metadata: GeminiUploadStartRequest,
  ): Response<ResponseBody>

  @POST
  suspend fun uploadAndFinalize(
    @Url uploadUrl: String,
    @Header("X-Goog-Upload-Offset") offset: Long = 0L,
    @Header("X-Goog-Upload-Command") command: String = "upload, finalize",
    @Body body: RequestBody,
  ): Response<GeminiFileEnvelopeDto>

  @GET
  suspend fun getFileStatus(
    @Url fileResourceUrl: String,
    @Query("key") apiKey: String,
  ): Response<GeminiFileDto>
}

/**
 * Coordinates Gemini Files API resumable uploads, streaming file bytes directly from disk
 * without loading large files into memory and polling `PROCESSING` files until `ACTIVE`.
 */
open class GeminiFilesUploader(
  private val service: GeminiFilesApiService,
) {
  open suspend fun uploadFile(
    apiKey: String,
    localPath: String,
    displayName: String,
    mimeType: String,
  ): Result<String> =
    withContext(Dispatchers.IO) {
      val file = File(localPath)
      if (!file.exists() || file.length() <= 0L) {
        return@withContext Result.failure(IllegalArgumentException("Attachment file missing on device."))
      }

      runCatching {
        val length = file.length()
        val resolvedMime = mimeType.ifBlank { "application/octet-stream" }

        val startResponse =
          service.startResumableUpload(
            apiKey = apiKey,
            contentLength = length,
            contentType = resolvedMime,
            metadata = GeminiUploadStartRequest(GeminiUploadFileMetadata(displayName = displayName)),
          )

        if (!startResponse.isSuccessful) {
          val err = startResponse.errorBody()?.string().orEmpty()
          throw IllegalStateException(
            parseGeminiError(startResponse.code(), err, "Failed to initiate Gemini file upload")
          )
        }

        val uploadUrl =
          startResponse.headers()["x-goog-upload-url"]
            ?: startResponse.headers()["X-Goog-Upload-URL"]
            ?: throw IllegalStateException("Gemini Files API did not return an upload URL.")

        val streamingBody = StreamingFileRequestBody(file, resolvedMime.toMediaType())
        val uploadResponse =
          service.uploadAndFinalize(
            uploadUrl = uploadUrl,
            offset = 0L,
            body = streamingBody,
          )

        if (!uploadResponse.isSuccessful) {
          val err = uploadResponse.errorBody()?.string().orEmpty()
          throw IllegalStateException(
            parseGeminiError(uploadResponse.code(), err, "Gemini file upload failed")
          )
        }

        var uploadedFile =
          uploadResponse.body()?.file
            ?: throw IllegalStateException("Gemini Files API returned empty file metadata.")

        // Videos and large PDFs can briefly enter PROCESSING state before becoming ACTIVE.
        var attempts = 0
        while (uploadedFile.state.equals("PROCESSING", ignoreCase = true) && attempts < 30) {
          delay(1_500L)
          attempts++
          val resourceName = uploadedFile.name.trimStart('/')
          if (resourceName.isNotEmpty()) {
            val pollUrl = "https://generativelanguage.googleapis.com/v1beta/$resourceName"
            val statusResp = service.getFileStatus(fileResourceUrl = pollUrl, apiKey = apiKey)
            if (statusResp.isSuccessful) {
              uploadedFile = statusResp.body() ?: uploadedFile
            }
          } else {
            break
          }
        }

        if (uploadedFile.state.equals("FAILED", ignoreCase = true)) {
          throw IllegalStateException("Gemini failed to process \"$displayName\".")
        }

        uploadedFile.uri.takeIf { it.isNotBlank() }
          ?: throw IllegalStateException("Gemini Files API returned no file URI.")
      }
    }

  private fun parseGeminiError(code: Int, rawBody: String, fallback: String): String {
    val parsed =
      runCatching {
          JSONObject(rawBody).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        }
        .getOrNull()
    return if (parsed != null) "Gemini Files API ($code): $parsed" else "$fallback (HTTP $code)."
  }

  companion object {
    // Gemini retains uploaded files for 48 hours; refresh after 47 hours to avoid stale URIs.
    const val GEMINI_FILE_RETENTION_MS = 47L * 60L * 60L * 1000L

    fun isGeminiFileUriValid(uri: String?, uploadedAtMs: Long?, nowMs: Long = System.currentTimeMillis()): Boolean {
      if (uri.isNullOrBlank() || uploadedAtMs == null) return false
      return (nowMs - uploadedAtMs) < GEMINI_FILE_RETENTION_MS
    }
  }
}

private class StreamingFileRequestBody(
  private val file: File,
  private val mediaType: MediaType,
) : RequestBody() {
  override fun contentType(): MediaType = mediaType

  override fun contentLength(): Long = file.length()

  override fun writeTo(sink: BufferedSink) {
    FileInputStream(file).use { input ->
      val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        sink.write(buffer, 0, read)
      }
    }
  }
}
