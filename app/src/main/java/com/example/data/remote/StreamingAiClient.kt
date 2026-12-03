package com.example.data.remote

import android.util.Log
import com.example.data.local.entity.MessageAttachmentEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.model.AiProvider
import com.example.data.model.ModelCapabilities
import com.example.data.util.AttachmentTypes
import com.example.data.util.CodeModeHelper
import com.example.data.util.MemoryPromptHelper
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Events emitted while streaming a chat completion from Gemini or OpenRouter.
 */
sealed interface StreamChunk {
  data class Thinking(val text: String) : StreamChunk

  data class Delta(val text: String) : StreamChunk

  data class Completed(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
  ) : StreamChunk

  data class Error(val message: String) : StreamChunk
}

/**
 * Low-overhead Server-Sent Events (SSE) client for Gemini and OpenRouter streaming chat APIs,
 * supporting Gemini Files API `fileData` references, Code Mode system instructions, bounded SSE
 * idle watchdogs, immediate job-linked socket cancellation, and structured single-line latency logs.
 */
class StreamingAiClient(
  private val okHttpClient: OkHttpClient,
  private val nonStreamingClient: OkHttpClient = okHttpClient,
) {

  fun streamChat(
    provider: AiProvider,
    modelId: String,
    apiKey: String,
    history: List<MessageEntity>,
    systemPrompt: String = "",
    memoryContext: String = "",
    skillsIndexBlock: String = "",
    activeSkillBlock: String = "",
    imageBase64ByUri: Map<String, String> = emptyMap(),
    attachmentsByMessageId: Map<String, List<MessageAttachmentEntity>> = emptyMap(),
    binaryBase64ByPath: Map<String, String> = emptyMap(),
    textContentByPath: Map<String, String> = emptyMap(),
    geminiFileUriByPath: Map<String, String> = emptyMap(),
    externalUrlByPath: Map<String, String> = emptyMap(),
    extractedPdfTextByPath: Map<String, String> = emptyMap(),
    omittedNotesByMessageId: Map<String, List<String>> = emptyMap(),
    modelCapabilities: ModelCapabilities =
      if (provider == AiProvider.GEMINI) ModelCapabilities.GEMINI_DEFAULT else ModelCapabilities.TEXT_ONLY,
    codeModeInstruction: String = "",
    webSearchInstruction: String = "",
    codeExecutionInstruction: String = "",
    prepMs: Long = 0L,
  ): Flow<StreamChunk> = callbackFlow {
    val activeCall = AtomicReference<okhttp3.Call?>(null)
    val reqId = UUID.randomUUID().toString().take(8)
    val startMs = monotonicMs()
    var headersMs = -1L
    var ttfbMs = -1L
    var statusLabel = "canceled"

    val lastActivityMs = AtomicLong(startMs)
    val stalledByWatchdog = AtomicBoolean(false)

    val job =
      launch(Dispatchers.IO) {
        coroutineContext[Job]?.invokeOnCompletion { activeCall.get()?.cancel() }

        val watchdogJob =
          launch {
            while (isActive) {
              delay(1_000L)
              if (monotonicMs() - lastActivityMs.get() >= STREAM_IDLE_WATCHDOG_MS) {
                stalledByWatchdog.set(true)
                activeCall.get()?.cancel()
                break
              }
            }
          }

        try {
          val supportsThinkingAttempt =
            provider == AiProvider.GEMINI && modelSupportsThinking(modelId)

          fun createRequest(includeThinking: Boolean): Request =
            when (provider) {
              AiProvider.GEMINI ->
                buildGeminiRequest(
                  modelId = modelId,
                  apiKey = apiKey,
                  history = history,
                  stream = true,
                  systemPrompt = systemPrompt,
                  memoryContext = memoryContext,
                  skillsIndexBlock = skillsIndexBlock,
                  activeSkillBlock = activeSkillBlock,
                  includeAccuracyAndMemory = true,
                  includeThinkingConfig = includeThinking,
                  imageBase64ByUri = imageBase64ByUri,
                  attachmentsByMessageId = attachmentsByMessageId,
                  binaryBase64ByPath = binaryBase64ByPath,
                  textContentByPath = textContentByPath,
                  geminiFileUriByPath = geminiFileUriByPath,
                  codeModeInstruction = codeModeInstruction,
                  webSearchInstruction = webSearchInstruction,
                  codeExecutionInstruction = codeExecutionInstruction,
                )
              AiProvider.OPENROUTER ->
                buildOpenRouterRequest(
                  modelId = modelId,
                  apiKey = apiKey,
                  history = history,
                  stream = true,
                  systemPrompt = systemPrompt,
                  memoryContext = memoryContext,
                  skillsIndexBlock = skillsIndexBlock,
                  activeSkillBlock = activeSkillBlock,
                  includeAccuracyAndMemory = true,
                  imageBase64ByUri = imageBase64ByUri,
                  attachmentsByMessageId = attachmentsByMessageId,
                  binaryBase64ByPath = binaryBase64ByPath,
                  textContentByPath = textContentByPath,
                  externalUrlByPath = externalUrlByPath,
                  extractedPdfTextByPath = extractedPdfTextByPath,
                  omittedNotesByMessageId = omittedNotesByMessageId,
                  modelCapabilities = modelCapabilities,
                  codeModeInstruction = codeModeInstruction,
                  webSearchInstruction = webSearchInstruction,
                  codeExecutionInstruction = codeExecutionInstruction,
                )
            }

          var response =
            okHttpClient.newCall(createRequest(supportsThinkingAttempt)).also { activeCall.set(it) }.execute()
          lastActivityMs.set(monotonicMs())
          headersMs = monotonicMs() - startMs

          // Strictly capped single retry when a model rejects thinkingConfig
          if (!response.isSuccessful && supportsThinkingAttempt) {
            val errorBody = response.body?.string().orEmpty()
            val statusCode = response.code
            if (isUnsupportedThinkingConfigError(statusCode, errorBody)) {
              response.close()
              lastActivityMs.set(monotonicMs())
              response =
                okHttpClient.newCall(createRequest(false)).also { activeCall.set(it) }.execute()
              lastActivityMs.set(monotonicMs())
              headersMs = monotonicMs() - startMs
            } else {
              response.close()
              statusLabel = "http_$statusCode"
              trySend(StreamChunk.Error(parseApiError(statusCode, errorBody, provider)))
              close()
              return@launch
            }
          }

          response.use { activeResponse ->
            if (!activeResponse.isSuccessful) {
              val errorBody = activeResponse.body?.string().orEmpty()
              statusLabel = "http_${activeResponse.code}"
              trySend(StreamChunk.Error(parseApiError(activeResponse.code, errorBody, provider)))
              close()
              return@launch
            }

            val source = activeResponse.body?.source()
            if (source == null) {
              statusLabel = "empty_body"
              trySend(StreamChunk.Error("Empty response stream from ${provider.displayName}."))
              close()
              return@launch
            }

            var latestPromptTokens: Int? = null
            var latestCompletionTokens: Int? = null

            while (!source.exhausted()) {
              val line = source.readUtf8Line() ?: break
              lastActivityMs.set(monotonicMs())
              if (line.isBlank() || line.startsWith(":")) continue

              if (line.startsWith("data:")) {
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break

                val parsed =
                  when (provider) {
                    AiProvider.GEMINI -> parseGeminiSsePayload(payload)
                    AiProvider.OPENROUTER -> parseOpenRouterSsePayload(payload)
                  }

                if (parsed.error != null) {
                  statusLabel = "api_error"
                  trySend(StreamChunk.Error(parsed.error))
                  close()
                  return@launch
                }
                if (parsed.promptTokens != null) {
                  latestPromptTokens = parsed.promptTokens
                }
                if (parsed.completionTokens != null) {
                  latestCompletionTokens = parsed.completionTokens
                }
                if (parsed.parts.isNotEmpty()) {
                  for (part in parsed.parts) {
                    if (ttfbMs < 0L) ttfbMs = monotonicMs() - startMs
                    if (part.isThought) {
                      trySend(StreamChunk.Thinking(part.text))
                    } else {
                      trySend(StreamChunk.Delta(part.text))
                    }
                  }
                } else if (!parsed.text.isNullOrEmpty()) {
                  if (ttfbMs < 0L) ttfbMs = monotonicMs() - startMs
                  trySend(StreamChunk.Delta(parsed.text))
                }
              }
            }

            statusLabel = "completed"
            trySend(
              StreamChunk.Completed(
                promptTokens = latestPromptTokens,
                completionTokens = latestCompletionTokens,
              )
            )
            close()
          }
        } catch (e: IOException) {
          val isStallTimeout = stalledByWatchdog.get() || e is SocketTimeoutException
          if (isStallTimeout) {
            statusLabel = "stalled"
            trySend(StreamChunk.Error(STALLED_CONNECTION_MESSAGE))
          } else if (activeCall.get()?.isCanceled() != true) {
            statusLabel = "io_error"
            trySend(
              StreamChunk.Error(e.message ?: "Network error while contacting ${provider.displayName}.")
            )
          }
          close()
        } catch (e: Exception) {
          statusLabel = "error"
          trySend(StreamChunk.Error(e.message ?: "Unexpected error while streaming response."))
          close()
        } finally {
          watchdogJob.cancel()
          val totalMs = monotonicMs() - startMs
          logStreamMetrics(
            reqId = reqId,
            provider = provider.id,
            modelId = modelId,
            prepMs = prepMs,
            headersMs = headersMs,
            ttfbMs = ttfbMs,
            totalMs = totalMs,
            status = statusLabel,
          )
        }
      }

    awaitClose {
      activeCall.get()?.cancel()
      job.cancel()
    }
  }

  /**
   * Generates a concise 3-5 word conversation title using a single non-streaming call.
   * Returns null silently on any failure so callers can fall back cleanly.
   */
  suspend fun generateTitle(
    provider: AiProvider,
    modelId: String,
    apiKey: String,
    userPrompt: String,
    assistantReply: String,
    systemPrompt: String = "",
  ): String? =
    withContext(Dispatchers.IO) {
      if (apiKey.isBlank()) return@withContext null

      val titlePrompt =
        "Summarize the following conversation topic as a concise 3 to 5 word title. " +
          "Output only the title with no quotes or trailing punctuation.\n\n" +
          "User: ${userPrompt.take(300)}\nAssistant: ${assistantReply.take(300)}"

      val syntheticHistory =
        listOf(
          MessageEntity(
            id = "title_prompt",
            conversationId = "title",
            role = MessageEntity.ROLE_USER,
            content = titlePrompt,
            createdAt = 0L,
          )
        )

      val request =
        when (provider) {
          AiProvider.GEMINI ->
            buildGeminiRequest(
              modelId = modelId,
              apiKey = apiKey,
              history = syntheticHistory,
              stream = false,
              systemPrompt = systemPrompt,
              includeAccuracyAndMemory = false,
            )
          AiProvider.OPENROUTER ->
            buildOpenRouterRequest(
              modelId = modelId,
              apiKey = apiKey,
              history = syntheticHistory,
              stream = false,
              systemPrompt = systemPrompt,
              includeAccuracyAndMemory = false,
            )
        }

      runCatching {
          nonStreamingClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val raw = response.body?.string().orEmpty()
            val extracted =
              when (provider) {
                AiProvider.GEMINI -> parseGeminiSsePayload(raw).text
                AiProvider.OPENROUTER -> {
                  val root = JSONObject(raw)
                  root
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                }
              }
            extracted
              ?.trim()
              ?.trim('"', '\'', '.', ':')
              ?.replace(WHITESPACE_REGEX, " ")
              ?.take(52)
              ?.takeIf { it.isNotBlank() }
          }
        }
        .getOrNull()
    }

  /**
   * Generates 2-3 concise follow-up questions/replies after an assistant response completes,
   * failing silently with an empty list so it never delays or blocks primary streaming output.
   */
  suspend fun generateSuggestedReplies(
    provider: AiProvider,
    modelId: String,
    apiKey: String,
    history: List<MessageEntity>,
  ): List<String> =
    withContext(Dispatchers.IO) {
      if (apiKey.isBlank() || history.isEmpty()) return@withContext emptyList()

      val snippet =
        history
          .filter { !it.isError && it.content.isNotBlank() }
          .takeLast(4)
          .joinToString("\n\n") { msg ->
            val label = if (msg.role == MessageEntity.ROLE_USER) "User" else "Assistant"
            "$label: ${msg.content.trim().take(450)}"
          }
      if (snippet.isBlank()) return@withContext emptyList()

      val prompt =
        "Based on this conversation, suggest 2 to 3 short, helpful follow-up questions or replies " +
          "the user might tap next. Output ONLY the 2 to 3 suggestions, one per line, under 60 " +
          "characters each, with no numbering, bullets, quotes, or extra commentary.\n\n$snippet"

      val syntheticHistory =
        listOf(
          MessageEntity(
            id = "followups_prompt",
            conversationId = "followups",
            role = MessageEntity.ROLE_USER,
            content = prompt,
            createdAt = 0L,
          )
        )

      val request =
        when (provider) {
          AiProvider.GEMINI ->
            buildGeminiRequest(
              modelId = modelId,
              apiKey = apiKey,
              history = syntheticHistory,
              stream = false,
              includeAccuracyAndMemory = false,
            )
          AiProvider.OPENROUTER ->
            buildOpenRouterRequest(
              modelId = modelId,
              apiKey = apiKey,
              history = syntheticHistory,
              stream = false,
              includeAccuracyAndMemory = false,
            )
        }

      runCatching {
          nonStreamingClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val raw = response.body?.string().orEmpty()
            val extracted =
              when (provider) {
                AiProvider.GEMINI -> parseGeminiSsePayload(raw).text
                AiProvider.OPENROUTER -> {
                  val root = JSONObject(raw)
                  root
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                }
              }
            parseSuggestedRepliesText(extracted.orEmpty())
          }
        }
        .getOrElse { emptyList() }
    }

  internal fun parseSuggestedRepliesText(rawText: String): List<String> {
    if (rawText.isBlank()) return emptyList()
    return rawText
      .lineSequence()
      .map { line ->
        line
          .trim()
          .replace(LIST_PREFIX_REGEX, "")
          .trim('"', '\'', ' ')
          .replace(WHITESPACE_REGEX, " ")
      }
      .filter { it.length in 3..80 }
      .distinct()
      .take(3)
      .toList()
  }

  internal fun buildGeminiRequest(
    modelId: String,
    apiKey: String,
    history: List<MessageEntity>,
    stream: Boolean,
    systemPrompt: String = "",
    memoryContext: String = "",
    skillsIndexBlock: String = "",
    activeSkillBlock: String = "",
    includeAccuracyAndMemory: Boolean = true,
    includeThinkingConfig: Boolean = stream && modelSupportsThinking(modelId),
    imageBase64ByUri: Map<String, String> = emptyMap(),
    attachmentsByMessageId: Map<String, List<MessageAttachmentEntity>> = emptyMap(),
    binaryBase64ByPath: Map<String, String> = emptyMap(),
    textContentByPath: Map<String, String> = emptyMap(),
    geminiFileUriByPath: Map<String, String> = emptyMap(),
    codeModeInstruction: String = "",
    webSearchInstruction: String = "",
    codeExecutionInstruction: String = "",
  ): Request {
    val action = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
    val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:$action"

    val contentsArray = JSONArray()
    for (msg in history) {
      if (msg.isError) continue
      val partsArray = JSONArray()
      val msgAttachments = attachmentsByMessageId[msg.id].orEmpty()

      val combinedText =
        buildMessageTextWithTextAttachments(
          baseContent = msg.content,
          attachments = msgAttachments,
          textContentByPath = textContentByPath,
          maxTotalChars = GEMINI_TEXT_ATTACHMENTS_CHAR_BUDGET,
        )
      if (combinedText.isNotBlank()) {
        partsArray.put(JSONObject().put("text", combinedText))
      }

      if (msgAttachments.isNotEmpty()) {
        for (att in msgAttachments) {
          if (
            att.type == AttachmentTypes.IMAGE ||
              att.type == AttachmentTypes.PDF ||
              att.type == AttachmentTypes.AUDIO ||
              att.type == AttachmentTypes.VIDEO
          ) {
            val mime =
              att.mimeType.takeIf { it.isNotBlank() }
                ?: when (att.type) {
                  AttachmentTypes.PDF -> "application/pdf"
                  AttachmentTypes.AUDIO -> "audio/mpeg"
                  AttachmentTypes.VIDEO -> "video/mp4"
                  else -> "image/jpeg"
                }
            val fileUri = geminiFileUriByPath[att.localPath] ?: att.geminiFileUri
            if (!fileUri.isNullOrBlank()) {
              partsArray.put(
                JSONObject()
                  .put("fileData", JSONObject().put("mimeType", mime).put("fileUri", fileUri))
              )
            } else {
              val base64 = binaryBase64ByPath[att.localPath]
              if (!base64.isNullOrBlank()) {
                partsArray.put(
                  JSONObject()
                    .put("inlineData", JSONObject().put("mimeType", mime).put("data", base64))
                )
              }
            }
          }
        }
      } else {
        // Legacy fallback when attachments list is empty but imageUri exists
        val imageBase64 = msg.imageUri?.let { imageBase64ByUri[it] ?: binaryBase64ByPath[it] }
        if (!imageBase64.isNullOrBlank()) {
          partsArray.put(
            JSONObject()
              .put(
                "inlineData",
                JSONObject().put("mimeType", "image/jpeg").put("data", imageBase64),
              )
          )
        }
      }

      if (partsArray.length() == 0) continue

      val role = if (msg.role == MessageEntity.ROLE_USER) "user" else "model"
      contentsArray.put(JSONObject().put("role", role).put("parts", partsArray))
    }

    val payload = JSONObject().put("contents", contentsArray)
    val finalSystemInstruction =
      resolveSystemInstruction(
        customSystemPrompt = systemPrompt,
        memoryContext = memoryContext,
        skillsIndexBlock = skillsIndexBlock,
        activeSkillBlock = activeSkillBlock,
        codeModeInstruction = codeModeInstruction,
        webSearchInstruction = webSearchInstruction,
        codeExecutionInstruction = codeExecutionInstruction,
        includeAccuracyAndMemory = includeAccuracyAndMemory,
      )
    if (finalSystemInstruction.isNotEmpty()) {
      payload.put(
        "systemInstruction",
        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", finalSystemInstruction))),
      )
    }

    if (includeThinkingConfig) {
      payload.put(
        "generationConfig",
        JSONObject().put("thinkingConfig", JSONObject().put("includeThoughts", true)),
      )
    }

    val body = payload.toString().toRequestBody(JSON_MEDIA_TYPE)

    return Request.Builder()
      .url(url)
      .addHeader("x-goog-api-key", apiKey)
      .addHeader("Content-Type", "application/json")
      .post(body)
      .build()
  }

  internal fun buildOpenRouterRequest(
    modelId: String,
    apiKey: String,
    history: List<MessageEntity>,
    stream: Boolean,
    systemPrompt: String = "",
    memoryContext: String = "",
    skillsIndexBlock: String = "",
    activeSkillBlock: String = "",
    includeAccuracyAndMemory: Boolean = true,
    imageBase64ByUri: Map<String, String> = emptyMap(),
    attachmentsByMessageId: Map<String, List<MessageAttachmentEntity>> = emptyMap(),
    binaryBase64ByPath: Map<String, String> = emptyMap(),
    textContentByPath: Map<String, String> = emptyMap(),
    externalUrlByPath: Map<String, String> = emptyMap(),
    extractedPdfTextByPath: Map<String, String> = emptyMap(),
    omittedNotesByMessageId: Map<String, List<String>> = emptyMap(),
    modelCapabilities: ModelCapabilities = ModelCapabilities.TEXT_ONLY,
    codeModeInstruction: String = "",
    webSearchInstruction: String = "",
    codeExecutionInstruction: String = "",
  ): Request {
    val messagesArray = JSONArray()
    val finalSystemInstruction =
      resolveSystemInstruction(
        customSystemPrompt = systemPrompt,
        memoryContext = memoryContext,
        skillsIndexBlock = skillsIndexBlock,
        activeSkillBlock = activeSkillBlock,
        codeModeInstruction = codeModeInstruction,
        webSearchInstruction = webSearchInstruction,
        codeExecutionInstruction = codeExecutionInstruction,
        includeAccuracyAndMemory = includeAccuracyAndMemory,
      )
    if (finalSystemInstruction.isNotEmpty()) {
      messagesArray.put(JSONObject().put("role", "system").put("content", finalSystemInstruction))
    }

    for (msg in history) {
      if (msg.isError) continue
      val msgAttachments = attachmentsByMessageId[msg.id].orEmpty()
      val baseCombinedText =
        buildMessageTextWithTextAttachments(
          baseContent = msg.content,
          attachments = msgAttachments,
          textContentByPath = textContentByPath,
          extractedPdfTextByPath = extractedPdfTextByPath,
          maxTotalChars = OPENROUTER_TEXT_ATTACHMENTS_CHAR_BUDGET,
        )
      val omittedNotes = omittedNotesByMessageId[msg.id].orEmpty()
      val combinedText =
        if (omittedNotes.isEmpty()) {
          baseCombinedText
        } else {
          buildString {
            if (baseCombinedText.isNotBlank()) {
              append(baseCombinedText)
              append("\n\n")
            }
            append(omittedNotes.joinToString("\n"))
          }
        }

      val mediaParts = mutableListOf<JSONObject>()
      if (msgAttachments.isNotEmpty()) {
        for (att in msgAttachments) {
          when (att.type) {
            AttachmentTypes.IMAGE -> {
              if (modelCapabilities.supportsImage) {
                val url = externalUrlByPath[att.localPath]
                val base64 = binaryBase64ByPath[att.localPath] ?: imageBase64ByUri[att.localPath]
                val imageUrl =
                  when {
                    !base64.isNullOrBlank() -> {
                      val mime = att.mimeType.takeIf { it.startsWith("image/") } ?: "image/jpeg"
                      "data:$mime;base64,$base64"
                    }
                    !url.isNullOrBlank() -> url
                    else -> null
                  }
                if (imageUrl != null) {
                  mediaParts.add(
                    JSONObject()
                      .put("type", "image_url")
                      .put("image_url", JSONObject().put("url", imageUrl))
                  )
                }
              }
            }
            AttachmentTypes.AUDIO -> {
              if (modelCapabilities.supportsAudio) {
                val base64 = binaryBase64ByPath[att.localPath]
                if (!base64.isNullOrBlank()) {
                  val format = inferOpenRouterAudioFormat(att.mimeType, att.displayName)
                  mediaParts.add(
                    JSONObject()
                      .put("type", "input_audio")
                      .put(
                        "input_audio",
                        JSONObject().put("data", base64).put("format", format),
                      )
                  )
                }
              }
            }
            AttachmentTypes.VIDEO -> {
              if (modelCapabilities.supportsVideo) {
                val url = externalUrlByPath[att.localPath]
                val base64 = binaryBase64ByPath[att.localPath]
                val videoUrl =
                  when {
                    !url.isNullOrBlank() -> url
                    !base64.isNullOrBlank() -> {
                      val mime = att.mimeType.takeIf { it.startsWith("video/") } ?: "video/mp4"
                      "data:$mime;base64,$base64"
                    }
                    else -> null
                  }
                if (videoUrl != null) {
                  mediaParts.add(
                    JSONObject()
                      .put("type", "video_url")
                      .put("video_url", JSONObject().put("url", videoUrl))
                  )
                }
              }
            }
            AttachmentTypes.PDF -> {
              // Prefer extracted PDF text (already in combinedText); fall back to native file part only for scanned PDFs
              if (!extractedPdfTextByPath.containsKey(att.localPath) && modelCapabilities.supportsPdfNative) {
                val base64 = binaryBase64ByPath[att.localPath]
                if (!base64.isNullOrBlank()) {
                  mediaParts.add(
                    JSONObject()
                      .put("type", "file")
                      .put(
                        "file",
                        JSONObject()
                          .put("filename", att.displayName.ifBlank { "document.pdf" })
                          .put("file_data", "data:application/pdf;base64,$base64"),
                      )
                  )
                }
              }
            }
          }
        }
      } else if (!msg.imageUri.isNullOrBlank() && modelCapabilities.supportsImage) {
        val imageBase64 = msg.imageUri.let { imageBase64ByUri[it] ?: binaryBase64ByPath[it] }
        if (!imageBase64.isNullOrBlank()) {
          mediaParts.add(
            JSONObject()
              .put("type", "image_url")
              .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imageBase64"))
          )
        }
      }

      if (combinedText.isBlank() && mediaParts.isEmpty()) continue
      val role = if (msg.role == MessageEntity.ROLE_USER) "user" else "assistant"

      if (mediaParts.isEmpty()) {
        messagesArray.put(JSONObject().put("role", role).put("content", combinedText))
      } else {
        val contentArray = JSONArray()
        val promptText =
          combinedText.ifBlank { "Please analyze the attached file(s)." }
        contentArray.put(JSONObject().put("type", "text").put("text", promptText))
        for (part in mediaParts) {
          contentArray.put(part)
        }
        messagesArray.put(JSONObject().put("role", role).put("content", contentArray))
      }
    }

    val payload =
      JSONObject()
        .put("model", modelId)
        .put("stream", stream)
        .put("messages", messagesArray)
    val body = payload.toString().toRequestBody(JSON_MEDIA_TYPE)

    return Request.Builder()
      .url("https://openrouter.ai/api/v1/chat/completions")
      .addHeader("Authorization", "Bearer $apiKey")
      .addHeader("Content-Type", "application/json")
      .addHeader("HTTP-Referer", "https://github.com/ved-android")
      .addHeader("X-Title", "Ved")
      .post(body)
      .build()
  }

  private fun inferOpenRouterAudioFormat(mimeType: String, displayName: String): String {
    val ext = displayName.substringAfterLast('.', "").lowercase()
    return when {
      mimeType.contains("wav") || ext == "wav" -> "wav"
      mimeType.contains("ogg") || mimeType.contains("opus") || ext == "ogg" || ext == "opus" -> "ogg"
      mimeType.contains("flac") || ext == "flac" -> "flac"
      mimeType.contains("aac") || ext == "aac" -> "aac"
      mimeType.contains("mp4") || ext == "m4a" -> "m4a"
      else -> "mp3"
    }
  }

  private fun buildMessageTextWithTextAttachments(
    baseContent: String,
    attachments: List<MessageAttachmentEntity>,
    textContentByPath: Map<String, String>,
    extractedPdfTextByPath: Map<String, String> = emptyMap(),
    maxTotalChars: Int,
  ): String {
    val textPairs =
      attachments.mapNotNull { att ->
        when (att.type) {
          AttachmentTypes.TEXT -> {
            val content = textContentByPath[att.localPath] ?: return@mapNotNull null
            att.displayName to content
          }
          AttachmentTypes.PDF -> {
            val extracted = extractedPdfTextByPath[att.localPath] ?: return@mapNotNull null
            "${att.displayName} (extracted PDF text)" to extracted
          }
          else -> null
        }
      }
    return CodeModeHelper.assembleCombinedTextAttachmentsWithCap(
      baseContent = baseContent,
      textAttachments = textPairs,
      maxTotalChars = maxTotalChars,
    ).combinedText
  }

  private fun resolveSystemInstruction(
    customSystemPrompt: String,
    memoryContext: String,
    skillsIndexBlock: String,
    activeSkillBlock: String,
    codeModeInstruction: String,
    webSearchInstruction: String,
    codeExecutionInstruction: String,
    includeAccuracyAndMemory: Boolean,
  ): String {
    return if (includeAccuracyAndMemory) {
      MemoryPromptHelper.buildCombinedSystemInstruction(
        customSystemPrompt = customSystemPrompt,
        memoryContextBlock = memoryContext,
        leadingInstruction = ACCURACY_SYSTEM_INSTRUCTION,
        skillsIndexBlock = skillsIndexBlock,
        activeSkillBlock = activeSkillBlock,
        codeModeInstruction = codeModeInstruction,
        webSearchInstruction = webSearchInstruction,
        codeExecutionInstruction = codeExecutionInstruction,
      )
    } else {
      customSystemPrompt.trim()
    }
  }

  private fun logStreamMetrics(
    reqId: String,
    provider: String,
    modelId: String,
    prepMs: Long,
    headersMs: Long,
    ttfbMs: Long,
    totalMs: Long,
    status: String,
  ) {
    runCatching {
      Log.i(
        TAG,
        "stream_metrics reqId=$reqId provider=$provider model=$modelId prepMs=$prepMs headersMs=$headersMs ttfbMs=$ttfbMs totalMs=$totalMs status=$status",
      )
    }
  }

  private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

  internal data class ParsedSsePart(
    val text: String,
    val isThought: Boolean,
  )

  internal data class ParsedSse(
    val parts: List<ParsedSsePart> = emptyList(),
    val text: String? = null,
    val error: String? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
  )

  internal fun parseGeminiSsePayload(rawJson: String): ParsedSse {
    return runCatching {
        val root = JSONObject(rawJson)
        root.optJSONObject("error")?.let { err ->
          val msg = err.optString("message").ifBlank { "Gemini API error" }
          return ParsedSse(error = msg)
        }

        val usage = root.optJSONObject("usageMetadata")
        val promptTokens =
          if (usage != null && usage.has("promptTokenCount")) usage.optInt("promptTokenCount")
          else null
        val completionTokens =
          if (usage != null && usage.has("candidatesTokenCount")) usage.optInt("candidatesTokenCount")
          else null

        val parts =
          root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")

        if (parts == null || parts.length() == 0) {
          return ParsedSse(promptTokens = promptTokens, completionTokens = completionTokens)
        }

        val parsedParts = ArrayList<ParsedSsePart>(parts.length())
        val answerSb = StringBuilder()

        for (i in 0 until parts.length()) {
          val partObj = parts.optJSONObject(i) ?: continue
          val partText = partObj.optString("text", "")
          if (partText.isEmpty()) continue
          val isThought = partObj.optBoolean("thought", false)
          parsedParts.add(ParsedSsePart(text = partText, isThought = isThought))
          if (!isThought) {
            answerSb.append(partText)
          }
        }

        ParsedSse(
          parts = parsedParts,
          text = if (answerSb.isNotEmpty()) answerSb.toString() else null,
          promptTokens = promptTokens,
          completionTokens = completionTokens,
        )
      }
      .getOrElse { ParsedSse() }
  }

  private fun parseOpenRouterSsePayload(rawJson: String): ParsedSse {
    return runCatching {
        val root = JSONObject(rawJson)
        root.optJSONObject("error")?.let { err ->
          val msg = err.optString("message").ifBlank { "OpenRouter API error" }
          return ParsedSse(error = msg)
        }

        val usage = root.optJSONObject("usage")
        val promptTokens =
          if (usage != null && usage.has("prompt_tokens")) usage.optInt("prompt_tokens") else null
        val completionTokens =
          if (usage != null && usage.has("completion_tokens")) usage.optInt("completion_tokens")
          else null

        val delta =
          root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
        val content =
          if (delta == null || delta.isNull("content")) null else delta.optString("content", "")

        ParsedSse(
          text = content,
          promptTokens = promptTokens,
          completionTokens = completionTokens,
        )
      }
      .getOrElse { ParsedSse() }
  }

  private fun parseApiError(statusCode: Int, errorBody: String, provider: AiProvider): String {
    val parsedMessage =
      runCatching {
          val json = JSONObject(errorBody)
          json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json.optString("message").takeIf { it.isNotBlank() }
        }
        .getOrNull()

    return when {
      statusCode == 401 || statusCode == 403 ->
        "${provider.displayName} authentication failed ($statusCode). Check your API key in Settings."
      statusCode == 429 ->
        "${provider.displayName} rate limit reached (429). Please wait a moment and try again."
      parsedMessage != null -> "${provider.displayName} error ($statusCode): $parsedMessage"
      else -> "${provider.displayName} request failed with HTTP $statusCode."
    }
  }

  companion object {
    private const val TAG = "StreamingAiClient"
    const val STREAM_IDLE_WATCHDOG_MS = 55_000L
    const val STALLED_CONNECTION_MESSAGE = "Connection stalled, please retry."
    const val GEMINI_TEXT_ATTACHMENTS_CHAR_BUDGET = 600_000
    const val OPENROUTER_TEXT_ATTACHMENTS_CHAR_BUDGET = 180_000

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val LIST_PREFIX_REGEX = Regex("^(?:[-*•]+|\\d+[.)])\\s*")

    private const val ACCURACY_SYSTEM_INSTRUCTION =
      "Follow these standards for every response:\n" +
        "1. If you are not confident about a fact, number, date, name, or claim, say so explicitly rather than presenting it as certain. Use phrases like \"I'm not certain, but...\" or \"I don't have reliable information on this\" instead of guessing confidently.\n" +
        "2. Never invent sources, statistics, citations, URLs, or specific numbers you cannot verify. If asked for a source and you don't have one, say you don't have one rather than fabricating one.\n" +
        "3. Distinguish clearly between what is well-established fact, what is your best inference, and what is genuinely uncertain or disputed.\n" +
        "4. If a question depends on information that may have changed after your training data, or requires real-time data you don't have access to, say so plainly instead of answering as if you have current information.\n" +
        "5. If a request is ambiguous, ask a clarifying question rather than assuming and answering confidently based on a guess.\n" +
        "6. Prioritize correctness over sounding impressive. A short, honest \"I don't know\" or \"I'm not sure\" is always better than a confident wrong answer.\n" +
        "7. When giving code, technical steps, or instructions, double check logical consistency before presenting it as final — do not present untested assumptions as verified facts."

    fun modelSupportsThinking(modelId: String): Boolean {
      val lower = modelId.trim().lowercase()
      if (lower.isEmpty()) return false
      if (lower.contains("thinking")) return true
      if (lower.contains("gemini-2.5") || lower.contains("gemini-3") || lower.contains("gemini-4")) {
        return true
      }
      if (lower == "gemini-flash-latest" || lower == "gemini-pro-latest") {
        return true
      }
      if (
        lower.startsWith("gemini-1.") ||
          (lower.startsWith("gemini-pro") && !lower.contains("latest")) ||
          (lower.startsWith("gemini-2.0") && !lower.contains("thinking"))
      ) {
        return false
      }
      return lower.contains("gemini")
    }

    internal fun isUnsupportedThinkingConfigError(statusCode: Int, errorBody: String): Boolean {
      if (statusCode != 400 && statusCode != 404 && statusCode != 422) return false
      val lower = errorBody.lowercase()
      return lower.contains("thinkingconfig") ||
        lower.contains("thinking_config") ||
        lower.contains("includethoughts") ||
        lower.contains("include_thoughts") ||
        (lower.contains("thinking") &&
          (lower.contains("not supported") ||
            lower.contains("unsupported") ||
            lower.contains("not enabled") ||
            lower.contains("unknown name") ||
            lower.contains("invalid argument")))
    }
  }
}
