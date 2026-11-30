package com.example.data.repository

import android.util.Base64
import androidx.compose.runtime.Immutable
import com.example.data.remote.E2bApiService
import com.example.data.remote.E2bConnectFraming
import com.example.data.remote.E2bConnectSandboxRequest
import com.example.data.remote.E2bCreateSandboxRequest
import com.example.data.security.ApiKeyStore
import com.example.data.security.ToolApiKey
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.HttpException

@Immutable
data class CodeExecutionResult(
  val stdout: String,
  val stderr: String,
  val exitCode: Int,
  val sandboxId: String,
  val language: String = "python",
)

@Immutable
@Serializable
data class CodeExecutionRecord(
  val language: String,
  val code: String,
  val stdout: String,
  val stderr: String,
  val exitCode: Int,
  val sandboxId: String? = null,
)

class SandboxExpiredException(message: String, cause: Throwable? = null) :
  IllegalStateException(message, cause)

/**
 * Executes code in isolated E2B cloud sandboxes, persisting and reusing [sandboxId] across turns
 * within a conversation until explicitly reset or expired.
 */
class CodeSandboxRepository(
  private val e2bApi: E2bApiService,
  private val okHttpClient: OkHttpClient,
  private val apiKeyStore: ApiKeyStore,
) {

  private data class SandboxSessionInfo(
    val sandboxId: String,
    val domain: String,
    val envdAccessToken: String?,
  )

  private val sessionCache = ConcurrentHashMap<String, SandboxSessionInfo>()

  suspend fun hasE2bKey(): Boolean = apiKeyStore.hasToolKey(ToolApiKey.E2B)

  suspend fun executeCode(
    sessionId: String?,
    language: String,
    code: String,
  ): Result<CodeExecutionResult> =
    withContext(Dispatchers.IO) {
      val apiKey = apiKeyStore.getToolKey(ToolApiKey.E2B)
      if (apiKey.isBlank()) {
        return@withContext Result.failure(
          IllegalStateException("E2B API key is not configured. Add one in Settings.")
        )
      }
      if (code.isBlank()) {
        return@withContext Result.failure(IllegalArgumentException("Code block is empty."))
      }

      val normalizedLang = normalizeLanguage(language)
      val sessionInfo =
        try {
          if (sessionId.isNullOrBlank()) {
            createFreshSession(apiKey)
          } else {
            resumeOrConnectSession(apiKey, sessionId)
          }
        } catch (se: SandboxExpiredException) {
          if (!sessionId.isNullOrBlank()) sessionCache.remove(sessionId)
          return@withContext Result.failure(se)
        } catch (t: Throwable) {
          return@withContext Result.failure(IllegalStateException(formatError(t), t))
        }

      sessionCache[sessionInfo.sandboxId] = sessionInfo

      return@withContext try {
        val result =
          runProcessInSandbox(
            session = sessionInfo,
            language = normalizedLang,
            code = code,
          )
        Result.success(result)
      } catch (se: SandboxExpiredException) {
        sessionCache.remove(sessionInfo.sandboxId)
        Result.failure(se)
      } catch (t: Throwable) {
        Result.failure(IllegalStateException(formatError(t), t))
      }
    }

  suspend fun resetSandbox(sandboxId: String?): Result<Unit> =
    withContext(Dispatchers.IO) {
      val cleanId = sandboxId?.trim().orEmpty()
      if (cleanId.isEmpty()) return@withContext Result.success(Unit)
      sessionCache.remove(cleanId)
      val apiKey = apiKeyStore.getToolKey(ToolApiKey.E2B)
      if (apiKey.isBlank()) return@withContext Result.success(Unit)
      runCatching {
        e2bApi.deleteSandbox(apiKey = apiKey, sandboxId = cleanId)
        Unit
      }
    }

  private suspend fun createFreshSession(apiKey: String): SandboxSessionInfo {
    val created =
      try {
        e2bApi.createSandbox(
          apiKey = apiKey,
          request = E2bCreateSandboxRequest(templateID = "base", timeout = DEFAULT_TIMEOUT_SECONDS),
        )
      } catch (e: HttpException) {
        throw IllegalStateException(formatHttpError(e), e)
      }
    return SandboxSessionInfo(
      sandboxId = created.sandboxID,
      domain = created.domain?.takeIf { it.isNotBlank() } ?: DEFAULT_DOMAIN,
      envdAccessToken = created.envdAccessToken?.takeIf { it.isNotBlank() },
    )
  }

  private suspend fun resumeOrConnectSession(
    apiKey: String,
    sandboxId: String,
  ): SandboxSessionInfo {
    val cached = sessionCache[sandboxId]
    if (cached != null) {
      try {
        val ping = e2bApi.setSandboxTimeout(apiKey = apiKey, sandboxId = sandboxId)
        if (ping.code() == 404 || ping.code() == 410) {
          throw SandboxExpiredException("Sandbox session expired. Start a fresh sandbox to continue.")
        }
        return cached
      } catch (se: SandboxExpiredException) {
        throw se
      } catch (_: Throwable) {
        // Fall through to connect endpoint to refresh token / confirm liveness
      }
    }

    return try {
      val connected =
        e2bApi.connectSandbox(
          apiKey = apiKey,
          sandboxId = sandboxId,
          request = E2bConnectSandboxRequest(timeout = DEFAULT_TIMEOUT_SECONDS),
        )
      SandboxSessionInfo(
        sandboxId = connected.sandboxID.ifBlank { sandboxId },
        domain = connected.domain?.takeIf { it.isNotBlank() } ?: DEFAULT_DOMAIN,
        envdAccessToken = connected.envdAccessToken?.takeIf { it.isNotBlank() },
      )
    } catch (e: HttpException) {
      if (e.code() == 404 || e.code() == 410) {
        throw SandboxExpiredException(
          "Sandbox session expired. Start a fresh sandbox to continue.",
          e,
        )
      }
      throw IllegalStateException(formatHttpError(e), e)
    }
  }

  private fun runProcessInSandbox(
    session: SandboxSessionInfo,
    language: String,
    code: String,
  ): CodeExecutionResult {
    val shellScript = buildRunnerScript(language, code)
    val payloadJson =
      JSONObject()
        .put(
          "process",
          JSONObject()
            .put("cmd", "/bin/bash")
            .put("args", JSONArray().put("-l").put("-c").put(shellScript))
            .put("cwd", "/home/user"),
        )
        .toString()

    val framedBody =
      E2bConnectFraming.encodeFrame(payloadJson)
        .toRequestBody(E2bConnectFraming.CONTENT_TYPE_CONNECT_JSON.toMediaType())

    val url = "https://${ENVD_PORT}-${session.sandboxId}.${session.domain}/process.Process/Start"
    val basicAuth = Base64.encodeToString("user:".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    val requestBuilder =
      Request.Builder()
        .url(url)
        .addHeader("Content-Type", E2bConnectFraming.CONTENT_TYPE_CONNECT_JSON)
        .addHeader("Connect-Protocol-Version", "1")
        .addHeader("Connect-Timeout-Ms", "60000")
        .addHeader("Authorization", "Basic $basicAuth")
        .post(framedBody)

    if (!session.envdAccessToken.isNullOrBlank()) {
      requestBuilder.addHeader("X-Access-Token", session.envdAccessToken)
    }

    okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
      if (response.code == 404 || response.code == 410 || response.code == 502) {
        throw SandboxExpiredException(
          "Sandbox session expired or became unreachable (HTTP ${response.code}). Start a fresh sandbox to continue."
        )
      }
      if (!response.isSuccessful) {
        val bodySnippet = runCatching { response.body?.string().orEmpty().take(200) }.getOrDefault("")
        throw IllegalStateException(
          "Sandbox execution failed (HTTP ${response.code})${if (bodySnippet.isNotBlank()) ": $bodySnippet" else "."}"
        )
      }
      val bytes = response.body?.bytes() ?: ByteArray(0)
      val parsed = E2bConnectFraming.parseProcessStartResponse(bytes)
      if (!parsed.errorMessage.isNullOrBlank() && parsed.stdout.isBlank() && parsed.stderr.isBlank()) {
        throw IllegalStateException("Sandbox process error: ${parsed.errorMessage}")
      }
      return CodeExecutionResult(
        stdout = parsed.stdout.take(MAX_OUTPUT_CHARS),
        stderr = parsed.stderr.ifBlank { parsed.errorMessage.orEmpty() }.take(MAX_OUTPUT_CHARS),
        exitCode = parsed.exitCode,
        sandboxId = session.sandboxId,
        language = language,
      )
    }
  }

  private fun buildRunnerScript(language: String, code: String): String {
    val encoded = Base64.encodeToString(code.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    return when (language) {
      "node" ->
        "printf '%s' '$encoded' | base64 -d > /tmp/ved_run.js && node /tmp/ved_run.js"
      "bash" ->
        "printf '%s' '$encoded' | base64 -d > /tmp/ved_run.sh && bash /tmp/ved_run.sh"
      else ->
        "printf '%s' '$encoded' | base64 -d > /tmp/ved_run.py && python3 /tmp/ved_run.py"
    }
  }

  private fun formatHttpError(e: HttpException): String =
    when (e.code()) {
      401,
      403 -> "E2B authentication failed (${e.code()}). Check your E2B API key in Settings."
      429 -> "E2B rate limit reached (429). Please wait and try again."
      else -> "E2B request failed (HTTP ${e.code()})."
    }

  private fun formatError(t: Throwable): String =
    when (t) {
      is SocketTimeoutException -> "Sandbox execution timed out. Please try again."
      is IOException -> t.message ?: "Network error while contacting E2B sandbox."
      is HttpException -> formatHttpError(t)
      else -> t.message ?: "Code execution error."
    }

  companion object {
    private const val DEFAULT_DOMAIN = "e2b.app"
    private const val DEFAULT_TIMEOUT_SECONDS = 300
    private const val ENVD_PORT = 49983
    private const val MAX_OUTPUT_CHARS = 12_000

    fun normalizeLanguage(language: String): String =
      when (language.trim().lowercase()) {
        "node",
        "nodejs",
        "js",
        "javascript" -> "node"
        "bash",
        "sh",
        "shell",
        "zsh" -> "bash"
        else -> "python"
      }
  }
}
