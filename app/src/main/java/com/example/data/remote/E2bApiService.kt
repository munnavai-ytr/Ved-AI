package com.example.data.remote

import android.util.Base64
import com.squareup.moshi.JsonClass
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path

@JsonClass(generateAdapter = true)
data class E2bCreateSandboxRequest(
  val templateID: String = "base",
  val timeout: Int = 300,
)

@JsonClass(generateAdapter = true)
data class E2bConnectSandboxRequest(
  val timeout: Int = 300,
)

@JsonClass(generateAdapter = true)
data class E2bTimeoutRequest(
  val timeout: Int = 300,
)

@JsonClass(generateAdapter = true)
data class E2bSandboxResponse(
  val sandboxID: String,
  val clientID: String? = null,
  val domain: String? = null,
  val envdAccessToken: String? = null,
  val envdVersion: String? = null,
)

interface E2bApiService {
  @POST("sandboxes")
  suspend fun createSandbox(
    @Header("X-API-Key") apiKey: String,
    @Body request: E2bCreateSandboxRequest = E2bCreateSandboxRequest(),
  ): E2bSandboxResponse

  @POST("sandboxes/{sandboxId}/connect")
  suspend fun connectSandbox(
    @Header("X-API-Key") apiKey: String,
    @Path("sandboxId") sandboxId: String,
    @Body request: E2bConnectSandboxRequest = E2bConnectSandboxRequest(),
  ): E2bSandboxResponse

  @GET("sandboxes/{sandboxId}")
  suspend fun getSandbox(
    @Header("X-API-Key") apiKey: String,
    @Path("sandboxId") sandboxId: String,
  ): E2bSandboxResponse

  @POST("sandboxes/{sandboxId}/timeout")
  suspend fun setSandboxTimeout(
    @Header("X-API-Key") apiKey: String,
    @Path("sandboxId") sandboxId: String,
    @Body request: E2bTimeoutRequest = E2bTimeoutRequest(),
  ): Response<Unit>

  @DELETE("sandboxes/{sandboxId}")
  suspend fun deleteSandbox(
    @Header("X-API-Key") apiKey: String,
    @Path("sandboxId") sandboxId: String,
  ): Response<Unit>
}

/**
 * Pure Connect-RPC binary envelope codec (`application/connect+json`) for E2B `envd`
 * `process.Process/Start` streaming execution responses.
 */
object E2bConnectFraming {
  const val CONTENT_TYPE_CONNECT_JSON = "application/connect+json"
  const val FLAG_DATA: Byte = 0x00
  const val FLAG_END_STREAM: Byte = 0x02

  data class ConnectFrame(
    val flags: Byte,
    val jsonPayload: String,
  )

  data class ParsedProcessStream(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val errorMessage: String?,
  )

  fun encodeFrame(jsonPayload: String, flags: Byte = FLAG_DATA): ByteArray {
    val payloadBytes = jsonPayload.toByteArray(Charsets.UTF_8)
    val buffer = ByteBuffer.allocate(5 + payloadBytes.size).order(ByteOrder.BIG_ENDIAN)
    buffer.put(flags)
    buffer.putInt(payloadBytes.size)
    buffer.put(payloadBytes)
    return buffer.array()
  }

  fun decodeFrames(rawBytes: ByteArray): List<ConnectFrame> {
    val frames = ArrayList<ConnectFrame>()
    var offset = 0
    while (offset + 5 <= rawBytes.size) {
      val flags = rawBytes[offset]
      val len =
        ByteBuffer.wrap(rawBytes, offset + 1, 4).order(ByteOrder.BIG_ENDIAN).int
      offset += 5
      if (len < 0 || offset + len > rawBytes.size) break
      val json = String(rawBytes, offset, len, Charsets.UTF_8)
      frames.add(ConnectFrame(flags = flags, jsonPayload = json))
      offset += len
    }
    return frames
  }

  fun parseProcessStartResponse(rawBytes: ByteArray): ParsedProcessStream {
    val frames = decodeFrames(rawBytes)
    val stdoutBytes = ByteArrayOutputStream()
    val stderrBytes = ByteArrayOutputStream()
    var exitCode = 0
    var errorMessage: String? = null

    for (frame in frames) {
      val root = runCatching { JSONObject(frame.jsonPayload) }.getOrNull() ?: continue
      if (frame.flags == FLAG_END_STREAM) {
        val errObj = root.optJSONObject("error")
        if (errObj != null) {
          val msg = errObj.optString("message").ifBlank { errObj.optString("code") }
          if (msg.isNotBlank()) {
            errorMessage = msg
          }
        }
        continue
      }

      val event = root.optJSONObject("event") ?: continue
      event.optJSONObject("data")?.let { data ->
        val outB64 = data.optString("stdout")
        if (outB64.isNotBlank()) {
          runCatching { Base64.decode(outB64, Base64.DEFAULT) }
            .getOrNull()
            ?.let { stdoutBytes.write(it) }
        }
        val errB64 = data.optString("stderr")
        if (errB64.isNotBlank()) {
          runCatching { Base64.decode(errB64, Base64.DEFAULT) }
            .getOrNull()
            ?.let { stderrBytes.write(it) }
        }
      }
      event.optJSONObject("end")?.let { end ->
        if (end.has("exitCode")) {
          exitCode = end.optInt("exitCode", 0)
        }
        val endErr = end.optString("error")
        if (endErr.isNotBlank()) {
          errorMessage = endErr
        }
      }
    }

    return ParsedProcessStream(
      stdout = String(stdoutBytes.toByteArray(), Charsets.UTF_8).trimEnd(),
      stderr = String(stderrBytes.toByteArray(), Charsets.UTF_8).trimEnd(),
      exitCode = exitCode,
      errorMessage = errorMessage,
    )
  }
}
