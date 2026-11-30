package com.example.service

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import com.example.data.local.entity.MemoryEntity
import com.example.data.local.entity.MessageAttachmentEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.local.entity.SkillEntity
import com.example.data.model.AiProvider
import com.example.data.remote.StreamChunk
import com.example.data.repository.ChatRepository
import com.example.data.repository.CodeExecutionRecord
import com.example.data.util.ExtractedMemory
import com.example.data.util.MemoryPromptHelper
import com.example.data.util.SkillCreateParseResult
import com.example.data.util.SkillCreatorHelper
import com.example.data.util.ThinkingStatusFormatter
import com.example.data.util.ToolPromptHelper
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch

@Immutable
data class GenerationMetaState(
  val isGenerating: Boolean = false,
  val conversationId: String? = null,
  val streamingMessageId: String? = null,
)

@Immutable
data class SuggestedRepliesState(
  val conversationId: String? = null,
  val messageId: String? = null,
  val replies: List<String> = emptyList(),
)

@Immutable
data class CreatedSkillBannerState(
  val conversationId: String,
  val messageId: String,
  val skillId: String,
  val skillName: String,
)

sealed interface ToolNoticeEvent {
  data class Message(val message: String) : ToolNoticeEvent

  data class SandboxError(val conversationId: String, val message: String) : ToolNoticeEvent

  data object ShowSandboxDisclaimer : ToolNoticeEvent
}

data class GenerationRequest(
  val conversationId: String,
  val conversationTitle: String,
  val provider: AiProvider,
  val modelId: String,
  val history: List<MessageEntity>,
  val attachmentsByMessageId: Map<String, List<MessageAttachmentEntity>>,
  val systemPrompt: String,
  val memoryContext: String,
  val skillsIndexBlock: String,
  val activeSkillBlock: String,
  val activeSkillName: String?,
  val activeSkillId: String? = null,
  val shouldAutoTitle: Boolean,
  val firstUserPrompt: String,
  val includeSuggestedReplies: Boolean = true,
  val codeModeInstruction: String = "",
  val webSearchEnabled: Boolean = false,
  val codeExecutionEnabled: Boolean = false,
  val activeSandboxId: String? = null,
  val prepMs: Long = 0L,
)

private sealed interface ThrottledStreamEvent {
  data class Thinking(val statusText: String?) : ThrottledStreamEvent

  data class Progress(val accumulatedText: String) : ThrottledStreamEvent

  data class Completed(
    val rawText: String,
    val promptTokens: Int?,
    val completionTokens: Int?,
  ) : ThrottledStreamEvent

  data class Error(val partialText: String, val message: String) : ThrottledStreamEvent
}

private sealed interface PassOutcome {
  data class Completed(
    val rawText: String,
    val promptTokens: Int?,
    val completionTokens: Int?,
  ) : PassOutcome

  data class Error(
    val partialText: String,
    val message: String,
  ) : PassOutcome
}

/**
 * Application-scoped coordinator owning background AI streaming state and lifecycle so responses
 * keep streaming cleanly if the user backgrounds the app or locks the screen, while still driving
 * 32ms-throttled foreground UI updates via [streamingText] and orchestrating two-pass Web Search
 * and E2B Cloud Sandbox Code Execution without duplicating messages in Room.
 */
class AiGenerationCoordinator(
  private val appContext: Context,
  private val repository: ChatRepository,
) {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val _generationMeta = MutableStateFlow(GenerationMetaState())
  val generationMeta: StateFlow<GenerationMetaState> = _generationMeta.asStateFlow()

  private val _streamingText = MutableStateFlow("")
  val streamingText: StateFlow<String> = _streamingText.asStateFlow()

  private val _thinkingStatus = MutableStateFlow<String?>(null)
  val thinkingStatus: StateFlow<String?> = _thinkingStatus.asStateFlow()

  private val _isTakingLongerThanUsual = MutableStateFlow(false)
  val isTakingLongerThanUsual: StateFlow<Boolean> = _isTakingLongerThanUsual.asStateFlow()

  private val _suggestedReplies = MutableStateFlow(SuggestedRepliesState())
  val suggestedReplies: StateFlow<SuggestedRepliesState> = _suggestedReplies.asStateFlow()

  private val _createdSkillBanner = MutableStateFlow<CreatedSkillBannerState?>(null)
  val createdSkillBanner: StateFlow<CreatedSkillBannerState?> = _createdSkillBanner.asStateFlow()

  private val _skillCreationError = MutableSharedFlow<String>(extraBufferCapacity = 4)
  val skillCreationError: SharedFlow<String> = _skillCreationError.asSharedFlow()

  private val _toolNotice = MutableSharedFlow<ToolNoticeEvent>(extraBufferCapacity = 8)
  val toolNotice: SharedFlow<ToolNoticeEvent> = _toolNotice.asSharedFlow()

  @Volatile private var activeJob: Job? = null
  @Volatile private var pendingRunData: ActiveRunData? = null
  @Volatile private var latestPartialText: String = ""
  @Volatile private var serviceCallbacks: ServiceCallbacks? = null
  @Volatile private var latestRunToken: Long = 0L

  interface ServiceCallbacks {
    fun onCompleted(conversationId: String, conversationTitle: String, isError: Boolean)

    fun onStoppedOrCanceled()
  }

  private data class ActiveRunData(
    val request: GenerationRequest,
    val placeholderMessageId: String,
    val started: AtomicBoolean = AtomicBoolean(false),
  )

  internal fun attachServiceCallbacks(callbacks: ServiceCallbacks?) {
    serviceCallbacks = callbacks
  }

  suspend fun startGeneration(request: GenerationRequest) {
    cancelInternal(savePartial = false)
    clearSuggestedReplies()

    val placeholder =
      repository.insertAssistantPlaceholder(
        conversationId = request.conversationId,
        modelId = request.modelId,
        activeSkillName = request.activeSkillName,
      )

    val runToken = System.nanoTime()
    latestRunToken = runToken
    latestPartialText = ""
    _streamingText.value = ""
    _thinkingStatus.value = null
    _isTakingLongerThanUsual.value = false
    _generationMeta.value =
      GenerationMetaState(
        isGenerating = true,
        conversationId = request.conversationId,
        streamingMessageId = placeholder.id,
      )
    pendingRunData = ActiveRunData(request = request, placeholderMessageId = placeholder.id)

    executeActiveRunIfNeeded()

    try {
      val intent =
        AiGenerationService.createStartIntent(
          context = appContext,
          conversationId = request.conversationId,
          conversationTitle = request.conversationTitle,
        )
      ContextCompat.startForegroundService(appContext, intent)
    } catch (t: Throwable) {
      Log.w(TAG, "Foreground service unavailable; running generation directly in coordinator", t)
    }
  }

  internal fun executeActiveRunIfNeeded() {
    val runData = pendingRunData ?: return
    if (!runData.started.compareAndSet(false, true)) return
    if (activeJob?.isActive == true) return
    pendingRunData = null

    val req = runData.request
    val placeholderId = runData.placeholderMessageId

    activeJob =
      scope.launch {
        var finishedWithError = false
        var finishedNaturally = false

        try {
          val apiKey = repository.getEffectiveKey(req.provider)
          if (apiKey.isBlank()) {
            finishedWithError = true
            finishedNaturally = true
            repository.updateAssistantMessage(
              messageId = placeholderId,
              conversationId = req.conversationId,
              content = "No ${req.provider.displayName} API key configured. Add one in Settings.",
              isError = true,
              activeSkillName = req.activeSkillName,
            )
            return@launch
          }

          val isSkillCreatorActive =
            req.activeSkillId == SkillEntity.SYSTEM_SKILL_CREATOR_ID ||
              req.activeSkillName == SkillCreatorHelper.SYSTEM_SKILL_CREATOR_NAME
          val canSearchWeb = req.webSearchEnabled && repository.hasAnySearchKey()
          val canRunCode =
            req.codeExecutionEnabled &&
              req.codeModeInstruction.isNotBlank() &&
              repository.hasE2bKey()

          val pass1Outcome =
            runStreamingPass(
              req = req,
              apiKey = apiKey,
              history = req.history,
              isSkillCreatorActive = isSkillCreatorActive,
              webSearchInstruction =
                if (canSearchWeb) ToolPromptHelper.WEB_SEARCH_SYSTEM_INSTRUCTION else "",
              codeExecutionInstruction =
                if (canRunCode) ToolPromptHelper.CODE_EXECUTION_SYSTEM_INSTRUCTION else "",
            )

          var finalOutcome = pass1Outcome
          var usedWebSearch = false
          var usedCodeExecution = false
          var webSearchSourcesJson: String? = null
          var codeExecutionJson: String? = null

          if (pass1Outcome is PassOutcome.Completed) {
            val webSearchQuery =
              if (canSearchWeb) ToolPromptHelper.parseSoleWebSearchTag(pass1Outcome.rawText)
              else null
            val runCodeTag =
              if (webSearchQuery == null && canRunCode) {
                ToolPromptHelper.parseSoleRunCodeTag(pass1Outcome.rawText)
              } else {
                null
              }

            if (webSearchQuery != null) {
              latestPartialText = ""
              _streamingText.value = ""
              _thinkingStatus.value = "Searching the web…"

              val searchResult = repository.searchWeb(webSearchQuery)
              val toolContextForModel =
                searchResult.fold(
                  onSuccess = { results ->
                    usedWebSearch = true
                    webSearchSourcesJson = ToolPromptHelper.encodeWebSearchSources(results)
                    ToolPromptHelper.formatWebSearchResultsForModel(webSearchQuery, results)
                  },
                  onFailure = { err ->
                    val reason = err.message ?: "Unknown search error"
                    _toolNotice.tryEmit(ToolNoticeEvent.Message("Web search failed: $reason"))
                    ToolPromptHelper.formatWebSearchFailureForModel(webSearchQuery, reason)
                  },
                )

              val pass2History =
                buildToolFollowUpHistory(
                  baseHistory = req.history,
                  conversationId = req.conversationId,
                  assistantTagText = pass1Outcome.rawText,
                  toolResultText = toolContextForModel,
                )

              finalOutcome =
                runStreamingPass(
                  req = req,
                  apiKey = apiKey,
                  history = pass2History,
                  isSkillCreatorActive = isSkillCreatorActive,
                  webSearchInstruction = "",
                  codeExecutionInstruction = "",
                )
            } else if (runCodeTag != null) {
              latestPartialText = ""
              _streamingText.value = ""
              if (!repository.wasCodeExecutionDisclaimerShown()) {
                _toolNotice.tryEmit(ToolNoticeEvent.ShowSandboxDisclaimer)
                repository.markCodeExecutionDisclaimerShown()
              }
              _thinkingStatus.value = ToolPromptHelper.runningStatusLabel(runCodeTag.language)

              val execResult =
                repository.executeCodeInSandbox(
                  conversationId = req.conversationId,
                  sessionId = req.activeSandboxId,
                  language = runCodeTag.language,
                  code = runCodeTag.code,
                )

              val toolContextForModel =
                execResult.fold(
                  onSuccess = { exec ->
                    usedCodeExecution = true
                    codeExecutionJson =
                      ToolPromptHelper.encodeCodeExecutionRecord(
                        CodeExecutionRecord(
                          language = runCodeTag.language,
                          code = runCodeTag.code,
                          stdout = exec.stdout,
                          stderr = exec.stderr,
                          exitCode = exec.exitCode,
                          sandboxId = exec.sandboxId,
                        )
                      )
                    ToolPromptHelper.formatCodeExecutionForModel(runCodeTag.language, exec)
                  },
                  onFailure = { err ->
                    val reason = err.message ?: "Code execution error"
                    _toolNotice.tryEmit(
                      ToolNoticeEvent.SandboxError(req.conversationId, reason)
                    )
                    ToolPromptHelper.formatCodeExecutionFailureForModel(runCodeTag.language, reason)
                  },
                )

              val pass2History =
                buildToolFollowUpHistory(
                  baseHistory = req.history,
                  conversationId = req.conversationId,
                  assistantTagText = pass1Outcome.rawText,
                  toolResultText = toolContextForModel,
                )

              finalOutcome =
                runStreamingPass(
                  req = req,
                  apiKey = apiKey,
                  history = pass2History,
                  isSkillCreatorActive = isSkillCreatorActive,
                  webSearchInstruction = "",
                  codeExecutionInstruction = "",
                )
            }
          }

          when (finalOutcome) {
            is PassOutcome.Completed -> {
              _thinkingStatus.value = null
              val parsedMemories = MemoryPromptHelper.extractAndStripMemories(finalOutcome.rawText)
              val skillCreateResult =
                if (isSkillCreatorActive || parsedMemories.cleanText.contains("[SKILL_CREATE]")) {
                  SkillCreatorHelper.extractAndStripSkillCreate(parsedMemories.cleanText)
                } else {
                  SkillCreateParseResult.NotPresent(parsedMemories.cleanText)
                }
              val cleanText =
                when (skillCreateResult) {
                  is SkillCreateParseResult.NotPresent -> skillCreateResult.cleanText
                  is SkillCreateParseResult.Created -> skillCreateResult.cleanText
                  is SkillCreateParseResult.Malformed -> skillCreateResult.cleanText
                }

              var createdSkillSavedName: String? = null
              var skillCreationFailed = false

              when (skillCreateResult) {
                is SkillCreateParseResult.Created -> {
                  val savedResult =
                    runCatching {
                      repository.createSkillFromConversation(
                        name = skillCreateResult.name,
                        description = skillCreateResult.description,
                        skillMarkdown = skillCreateResult.skillMarkdown,
                        files = skillCreateResult.files,
                      )
                    }
                  savedResult
                    .onSuccess { createdSkill ->
                      createdSkillSavedName = createdSkill.name
                      _createdSkillBanner.value =
                        CreatedSkillBannerState(
                          conversationId = req.conversationId,
                          messageId = placeholderId,
                          skillId = createdSkill.id,
                          skillName = createdSkill.name,
                        )
                    }
                    .onFailure {
                      skillCreationFailed = true
                      _skillCreationError.tryEmit(SKILL_CREATION_FALLBACK_ERROR)
                    }
                }
                is SkillCreateParseResult.Malformed -> {
                  skillCreationFailed = true
                  _skillCreationError.tryEmit(SKILL_CREATION_FALLBACK_ERROR)
                }
                is SkillCreateParseResult.NotPresent -> Unit
              }

              val finalText =
                when {
                  cleanText.isNotEmpty() -> cleanText
                  createdSkillSavedName != null -> "Saved skill \"$createdSkillSavedName\"."
                  skillCreationFailed ->
                    "I couldn't save the skill automatically, but you can still create it manually in Settings → Skills."
                  else -> ""
                }
              _streamingText.value = finalText

              if (finalText.isNotEmpty()) {
                repository.updateAssistantMessage(
                  messageId = placeholderId,
                  conversationId = req.conversationId,
                  content = finalText,
                  isError = false,
                  promptTokens = finalOutcome.promptTokens,
                  completionTokens = finalOutcome.completionTokens,
                  activeSkillName = req.activeSkillName,
                  usedWebSearch = usedWebSearch,
                  usedCodeExecution = usedCodeExecution,
                  webSearchSourcesJson = webSearchSourcesJson,
                  codeExecutionJson = codeExecutionJson,
                )
                if (req.shouldAutoTitle && req.firstUserPrompt.isNotBlank()) {
                  launchAutoTitle(
                    conversationId = req.conversationId,
                    provider = req.provider,
                    modelId = req.modelId,
                    apiKey = apiKey,
                    userPrompt = req.firstUserPrompt,
                    assistantReply = finalText,
                    systemPrompt = req.systemPrompt,
                  )
                }
                if (req.includeSuggestedReplies) {
                  launchSuggestedReplies(
                    runToken = latestRunToken,
                    conversationId = req.conversationId,
                    messageId = placeholderId,
                    provider = req.provider,
                    modelId = req.modelId,
                    apiKey = apiKey,
                    historyWithReply =
                      req.history +
                        MessageEntity(
                          id = placeholderId,
                          conversationId = req.conversationId,
                          role = MessageEntity.ROLE_ASSISTANT,
                          content = finalText,
                          modelId = req.modelId,
                          createdAt = System.currentTimeMillis(),
                        ),
                  )
                }
              } else if (parsedMemories.extractedMemories.isNotEmpty()) {
                repository.updateAssistantMessage(
                  messageId = placeholderId,
                  conversationId = req.conversationId,
                  content = "Remembered.",
                  isError = false,
                  promptTokens = finalOutcome.promptTokens,
                  completionTokens = finalOutcome.completionTokens,
                  activeSkillName = req.activeSkillName,
                  usedWebSearch = usedWebSearch,
                  usedCodeExecution = usedCodeExecution,
                  webSearchSourcesJson = webSearchSourcesJson,
                  codeExecutionJson = codeExecutionJson,
                )
              } else {
                finishedWithError = true
                repository.updateAssistantMessage(
                  messageId = placeholderId,
                  conversationId = req.conversationId,
                  content = "No response was returned by ${req.provider.displayName}.",
                  isError = true,
                  activeSkillName = req.activeSkillName,
                )
              }

              if (parsedMemories.extractedMemories.isNotEmpty()) {
                for (mem in parsedMemories.extractedMemories) {
                  repository.addMemory(
                    content = mem.content,
                    category = mem.category,
                    source = MemoryEntity.SOURCE_AI,
                  )
                }
              }
              finishedNaturally = true
            }
            is PassOutcome.Error -> {
              _thinkingStatus.value = null
              finishedWithError = finalOutcome.partialText.isEmpty()
              val textToSave =
                if (finalOutcome.partialText.isNotEmpty()) {
                  "${finalOutcome.partialText}\n\n_${finalOutcome.message}_"
                } else {
                  finalOutcome.message
                }
              repository.updateAssistantMessage(
                messageId = placeholderId,
                conversationId = req.conversationId,
                content = textToSave,
                isError = finalOutcome.partialText.isEmpty(),
                activeSkillName = req.activeSkillName,
                usedWebSearch = usedWebSearch,
                usedCodeExecution = usedCodeExecution,
                webSearchSourcesJson = webSearchSourcesJson,
                codeExecutionJson = codeExecutionJson,
              )
              finishedNaturally = true
            }
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (e: Exception) {
          finishedWithError = true
          finishedNaturally = true
          repository.updateAssistantMessage(
            messageId = placeholderId,
            conversationId = req.conversationId,
            content = e.message ?: "Unexpected streaming error.",
            isError = true,
            activeSkillName = req.activeSkillName,
          )
        } finally {
          latestPartialText = ""
          _streamingText.value = ""
          _thinkingStatus.value = null
          _isTakingLongerThanUsual.value = false
          _generationMeta.value = GenerationMetaState()

          val latestTitle =
            runCatching { repository.getConversationTitle(req.conversationId) }.getOrNull()
              ?: req.conversationTitle

          if (finishedNaturally) {
            serviceCallbacks?.onCompleted(
              conversationId = req.conversationId,
              conversationTitle = latestTitle,
              isError = finishedWithError,
            )
          } else {
            serviceCallbacks?.onStoppedOrCanceled()
          }
        }
      }
  }

  private suspend fun runStreamingPass(
    req: GenerationRequest,
    apiKey: String,
    history: List<MessageEntity>,
    isSkillCreatorActive: Boolean,
    webSearchInstruction: String,
    codeExecutionInstruction: String,
  ): PassOutcome {
    val buffer = StringBuilder(512)
    var lastEmitTimeMs = 0L
    val thinkingBuffer = StringBuilder(256)
    var lastThinkingEmitTimeMs = 0L
    var hasAnswerStarted = false
    var outcome: PassOutcome = PassOutcome.Completed("", null, null)

    val slowNoticeJob =
      scope.launch {
        delay(SLOW_NOTICE_THRESHOLD_MS)
        if (!hasAnswerStarted) {
          _isTakingLongerThanUsual.value = true
        }
      }

    try {
      repository
        .streamResponse(
          provider = req.provider,
          modelId = req.modelId,
          apiKey = apiKey,
          history = history,
          systemPrompt = req.systemPrompt,
          memoryContext = req.memoryContext,
          skillsIndexBlock = req.skillsIndexBlock,
          activeSkillBlock = req.activeSkillBlock,
          attachmentsByMessageId = req.attachmentsByMessageId,
          codeModeInstruction = req.codeModeInstruction,
          webSearchInstruction = webSearchInstruction,
          codeExecutionInstruction = codeExecutionInstruction,
          prepMs = req.prepMs,
        )
        .transform { chunk ->
          when (chunk) {
            is StreamChunk.Thinking -> {
              if (!hasAnswerStarted) {
                thinkingBuffer.append(chunk.text)
                val now = System.currentTimeMillis()
                if (
                  lastThinkingEmitTimeMs == 0L ||
                    now - lastThinkingEmitTimeMs >= STREAM_EMIT_INTERVAL_MS
                ) {
                  val status = ThinkingStatusFormatter.formatStatus(thinkingBuffer.toString())
                  if (status != null) {
                    lastThinkingEmitTimeMs = now
                    emit(ThrottledStreamEvent.Thinking(status))
                  }
                }
              }
            }
            is StreamChunk.Delta -> {
              buffer.append(chunk.text)
              val snapshot = buffer.toString()
              val visibleText = sanitizeStreamingVisibleText(snapshot, isSkillCreatorActive)
              if (!hasAnswerStarted && visibleText.isNotEmpty()) {
                hasAnswerStarted = true
                slowNoticeJob.cancel()
                _isTakingLongerThanUsual.value = false
                emit(ThrottledStreamEvent.Thinking(null))
              }
              val now = System.currentTimeMillis()
              if (now - lastEmitTimeMs >= STREAM_EMIT_INTERVAL_MS) {
                latestPartialText = visibleText
                lastEmitTimeMs = now
                emit(ThrottledStreamEvent.Progress(visibleText))
              }
            }
            is StreamChunk.Completed -> {
              emit(
                ThrottledStreamEvent.Completed(
                  rawText = buffer.toString(),
                  promptTokens = chunk.promptTokens,
                  completionTokens = chunk.completionTokens,
                )
              )
            }
            is StreamChunk.Error -> {
              val partial = sanitizeStreamingVisibleText(buffer.toString(), isSkillCreatorActive).trim()
              latestPartialText = partial
              emit(ThrottledStreamEvent.Error(partial, chunk.message))
            }
          }
        }
        .flowOn(Dispatchers.Default)
        .collect { event ->
          when (event) {
            is ThrottledStreamEvent.Thinking -> {
              _thinkingStatus.value = event.statusText
            }
            is ThrottledStreamEvent.Progress -> {
              if (event.accumulatedText.isNotEmpty()) {
                _thinkingStatus.value = null
              }
              _streamingText.value = event.accumulatedText
            }
            is ThrottledStreamEvent.Completed -> {
              outcome =
                PassOutcome.Completed(
                  rawText = event.rawText,
                  promptTokens = event.promptTokens,
                  completionTokens = event.completionTokens,
                )
            }
            is ThrottledStreamEvent.Error -> {
              outcome = PassOutcome.Error(partialText = event.partialText, message = event.message)
            }
          }
        }
    } finally {
      slowNoticeJob.cancel()
    }
    return outcome
  }

  private fun sanitizeStreamingVisibleText(
    snapshot: String,
    isSkillCreatorActive: Boolean,
  ): String {
    val noTool = ToolPromptHelper.stripStreamingToolTags(snapshot)
    val noMem = MemoryPromptHelper.stripStreamingTags(noTool)
    return if (isSkillCreatorActive) {
      SkillCreatorHelper.stripStreamingSkillCreatorTags(noMem)
    } else {
      noMem
    }
  }

  private fun buildToolFollowUpHistory(
    baseHistory: List<MessageEntity>,
    conversationId: String,
    assistantTagText: String,
    toolResultText: String,
  ): List<MessageEntity> {
    val now = System.currentTimeMillis()
    val assistantMsg =
      MessageEntity(
        id = "tool_call_${now}_a",
        conversationId = conversationId,
        role = MessageEntity.ROLE_ASSISTANT,
        content = assistantTagText.trim(),
        createdAt = now,
      )
    val userToolMsg =
      MessageEntity(
        id = "tool_result_${now}_u",
        conversationId = conversationId,
        role = MessageEntity.ROLE_USER,
        content = toolResultText,
        createdAt = now + 1L,
      )
    return baseHistory + assistantMsg + userToolMsg
  }

  fun stopGeneration() {
    cancelInternal(savePartial = true)
  }

  fun clearSuggestedReplies() {
    _suggestedReplies.value = SuggestedRepliesState()
  }

  fun clearCreatedSkillBanner() {
    _createdSkillBanner.value = null
  }

  private fun cancelInternal(savePartial: Boolean) {
    val currentMeta = _generationMeta.value
    val placeholderId = currentMeta.streamingMessageId
    val convId = currentMeta.conversationId
    val partial =
      SkillCreatorHelper.stripStreamingSkillCreatorTags(
        MemoryPromptHelper.stripStreamingTags(
          ToolPromptHelper.stripStreamingToolTags(latestPartialText)
        )
      ).trim()

    latestRunToken = System.nanoTime()
    pendingRunData = null
    activeJob?.cancel()
    activeJob = null
    latestPartialText = ""
    _streamingText.value = ""
    _thinkingStatus.value = null
    _isTakingLongerThanUsual.value = false
    _generationMeta.value = GenerationMetaState()

    if (savePartial && placeholderId != null && convId != null) {
      scope.launch {
        if (partial.isNotEmpty()) {
          repository.updateAssistantMessage(placeholderId, convId, partial, isError = false)
        } else {
          repository.deleteMessage(placeholderId)
        }
      }
    }
    serviceCallbacks?.onStoppedOrCanceled()
  }

  private fun launchAutoTitle(
    conversationId: String,
    provider: AiProvider,
    modelId: String,
    apiKey: String,
    userPrompt: String,
    assistantReply: String,
    systemPrompt: String,
  ) {
    scope.launch {
      val generated =
        repository.generateTitle(
          provider = provider,
          modelId = modelId,
          apiKey = apiKey,
          userPrompt = userPrompt,
          assistantReply = assistantReply,
          systemPrompt = systemPrompt,
        )
      if (!generated.isNullOrBlank()) {
        repository.updateConversationTitle(conversationId, generated)
      }
    }
  }

  private fun launchSuggestedReplies(
    runToken: Long,
    conversationId: String,
    messageId: String,
    provider: AiProvider,
    modelId: String,
    apiKey: String,
    historyWithReply: List<MessageEntity>,
  ) {
    scope.launch {
      val suggestions =
        repository.generateSuggestedReplies(
          provider = provider,
          modelId = modelId,
          apiKey = apiKey,
          history = historyWithReply,
        )
      if (suggestions.isNotEmpty() && latestRunToken == runToken) {
        _suggestedReplies.value =
          SuggestedRepliesState(
            conversationId = conversationId,
            messageId = messageId,
            replies = suggestions,
          )
      }
    }
  }

  private companion object {
    const val TAG = "AiGenerationCoordinator"
    const val STREAM_EMIT_INTERVAL_MS = 32L
    const val SLOW_NOTICE_THRESHOLD_MS = 25_000L
    const val SKILL_CREATION_FALLBACK_ERROR =
      "Couldn't save the skill automatically, you can still create it manually in Settings → Skills"
  }
}
