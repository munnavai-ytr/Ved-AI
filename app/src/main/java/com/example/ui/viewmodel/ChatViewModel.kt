package com.example.ui.viewmodel

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.ConversationEntity
import com.example.data.local.entity.FolderEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.local.entity.MessageWithAttachments
import com.example.data.local.entity.SkillEntity
import com.example.data.model.AiProvider
import com.example.data.model.FallbackGeminiModels
import com.example.data.model.ModelCapabilities
import com.example.data.preferences.UserPreferences
import com.example.data.repository.ChatRepository
import com.example.data.repository.DeletedConversationBackup
import com.example.data.repository.ResolvedSkillContext
import com.example.data.util.AttachmentPrepareResult
import com.example.data.util.AttachmentProcessor
import com.example.data.util.AttachmentTypes
import com.example.data.util.AttachmentUploadStatus
import com.example.data.util.CodeModeHelper
import com.example.data.util.PdfExtractionResult
import com.example.data.util.PendingAttachment
import com.example.data.util.SkillCreatorHelper
import com.example.data.util.SlashCommandSuggestion
import com.example.data.util.SpeechAndTtsUtils
import com.example.service.AiGenerationCoordinator
import com.example.service.CreatedSkillBannerState
import com.example.service.GenerationMetaState
import com.example.service.GenerationRequest
import com.example.service.SuggestedRepliesState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Stable structural UI state for [ChatScreen]. Deliberately excludes rapidly changing
 * [ChatViewModel.streamingText] and [ChatViewModel.drawerSearchQuery] so unrelated message
 * items and chrome do not recompose per token or per search keystroke.
 */
@Immutable
data class ChatUiState(
  val conversations: List<ConversationEntity> = emptyList(),
  val folders: List<FolderEntity> = emptyList(),
  val activeConversationId: String? = null,
  val activeTitle: String = "Ved",
  val branchedFromTitle: String? = null,
  val messages: List<MessageWithAttachments> = emptyList(),
  val streamingMessageId: String? = null,
  val thinkingStatusText: String? = null,
  val isTakingLongerThanUsual: Boolean = false,
  val isGenerating: Boolean = false,
  val activeProvider: AiProvider = AiProvider.GEMINI,
  val activeModelId: String = FallbackGeminiModels.first().id,
  val activeModelCapabilities: ModelCapabilities = ModelCapabilities.GEMINI_DEFAULT,
  val hasActiveApiKey: Boolean = true,
  val editingMessageId: String? = null,
  val pendingAttachments: List<PendingAttachment> = emptyList(),
  val enabledSkills: List<SkillEntity> = emptyList(),
  val pinnedSkillId: String? = null,
  val suggestedReplies: List<String> = emptyList(),
  val suggestedRepliesMessageId: String? = null,
  val createdSkillId: String? = null,
  val createdSkillName: String? = null,
  val createdSkillMessageId: String? = null,
  val voiceInputLanguage: String = "system",
  val isCodeMode: Boolean = false,
  val showCodeModeSuggestion: Boolean = false,
  val isPreparingAttachments: Boolean = false,
  val activeSandboxId: String? = null,
  val isCodeExecutionActive: Boolean = false,
  val showSandboxDisclaimerDialog: Boolean = false,
) {
  val pinnedSkill: SkillEntity?
    get() = pinnedSkillId?.let { id -> enabledSkills.firstOrNull { it.id == id } }
}

sealed interface ChatUiEvent {
  data class ShowMessage(val message: String) : ChatUiEvent

  data class SandboxError(val conversationId: String, val message: String) : ChatUiEvent

  data class ConversationDeleted(val backup: DeletedConversationBackup) : ChatUiEvent

  data class ShareText(val text: String, val title: String) : ChatUiEvent

  data class CopyText(val text: String, val feedback: String) : ChatUiEvent
}

/**
 * ViewModel driving the primary chat experience, drawer history & search, isolated streaming
 * state (delegated to [AiGenerationCoordinator] for foreground-service persistence), message
 * editing/regeneration, multi-file attachments, and custom skill activation.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ChatViewModel(
  private val repository: ChatRepository,
  private val generationCoordinator: AiGenerationCoordinator,
) : ViewModel() {

  private val _activeConversationId = MutableStateFlow<String?>(null)

  /**
   * Dedicated StateFlow for active streaming text so ONLY the single streaming message item
   * observes and recomposes on streamed updates.
   */
  val streamingText: StateFlow<String> = generationCoordinator.streamingText

  private val _inputText = MutableStateFlow("")
  val inputText: StateFlow<String> = _inputText.asStateFlow()

  private val _drawerSearchQuery = MutableStateFlow("")
  val drawerSearchQuery: StateFlow<String> = _drawerSearchQuery.asStateFlow()

  private val _editingMessageId = MutableStateFlow<String?>(null)
  private val _pendingAttachments = MutableStateFlow<List<PendingAttachment>>(emptyList())
  private val _pinnedSkillId = MutableStateFlow<String?>(null)
  private val _isCodeMode = MutableStateFlow(false)
  private val _showCodeModeSuggestion = MutableStateFlow(false)
  private val _isPreparingAttachments = MutableStateFlow(false)
  private val _showSandboxDisclaimerDialog = MutableStateFlow(false)
  private var codeModeSuggestedInSession = false
  private val uploadJobs = mutableMapOf<String, Job>()
  private val uploadSemaphore = Semaphore(permits = 3)

  private val _events = MutableSharedFlow<ChatUiEvent>(extraBufferCapacity = 8)
  val events: SharedFlow<ChatUiEvent> = _events.asSharedFlow()

  private val preferencesFlow: StateFlow<UserPreferences> =
    repository.preferencesFlow.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000),
      initialValue = UserPreferences(),
    )

  private val hasActiveApiKeyFlow: StateFlow<Boolean> =
    combine(preferencesFlow, repository.keyVersionFlow) { prefs, _ ->
        repository.getEffectiveKey(prefs.activeProvider).isNotBlank()
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = true,
      )

  private val hasE2bKeyFlow: StateFlow<Boolean> =
    repository.keyVersionFlow
      .map { repository.hasE2bKey() }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = false,
      )

  private val allConversationsFlow =
    repository
      .observeConversations()
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  private val drawerConversationsFlow =
    _drawerSearchQuery
      .map { it.trim() }
      .distinctUntilChanged()
      .debounce { query -> if (query.isEmpty()) 0L else 280L }
      .flatMapLatest { query ->
        if (query.isEmpty()) repository.observeConversations()
        else repository.searchConversations(query)
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  private val messagesFlow =
    _activeConversationId
      .flatMapLatest { convId ->
        if (convId == null) flowOf(emptyList())
        else repository.observeMessagesWithAttachments(convId)
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  private val enabledSkillsFlow =
    repository
      .observeSkills()
      .map { skills -> skills.filter { it.isEnabled } }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  val slashSuggestions: StateFlow<List<SlashCommandSuggestion>> =
    combine(_inputText, enabledSkillsFlow) { input, skills ->
        SkillCreatorHelper.findSlashCommandSuggestions(input, skills)
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  init {
    viewModelScope.launch {
      preferencesFlow
        .map { it.activeProvider to it.activeModelId }
        .distinctUntilChanged()
        .collect { (provider, modelId) ->
          if (provider == AiProvider.OPENROUTER) {
            repository.resolveModelCapabilities(
              provider = provider,
              modelId = modelId,
              fetchIfMissing = true,
            )
          }
        }
    }
    viewModelScope.launch {
      generationCoordinator.skillCreationError.collect { errorMsg ->
        _events.tryEmit(ChatUiEvent.ShowMessage(errorMsg))
      }
    }
    viewModelScope.launch {
      generationCoordinator.createdSkillBanner.collect { banner ->
        if (banner != null && _pinnedSkillId.value == SkillEntity.SYSTEM_SKILL_CREATOR_ID) {
          _pinnedSkillId.value = null
        }
      }
    }
    viewModelScope.launch {
      generationCoordinator.toolNotice.collect { notice ->
        when (notice) {
          is com.example.service.ToolNoticeEvent.Message ->
            _events.tryEmit(ChatUiEvent.ShowMessage(notice.message))
          is com.example.service.ToolNoticeEvent.SandboxError ->
            _events.tryEmit(ChatUiEvent.SandboxError(notice.conversationId, notice.message))
          is com.example.service.ToolNoticeEvent.ShowSandboxDisclaimer ->
            _showSandboxDisclaimerDialog.value = true
        }
      }
    }
  }

  private val foldersFlow =
    repository
      .observeFolders()
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
      )

  private val composerMetaFlow =
    combine(
      combine(
        generationCoordinator.generationMeta,
        generationCoordinator.thinkingStatus,
        generationCoordinator.isTakingLongerThanUsual,
      ) { meta, thinkingStatus, isSlow ->
        Triple(meta, thinkingStatus, isSlow)
      },
      _editingMessageId,
      _pendingAttachments,
      _pinnedSkillId,
      combine(
        generationCoordinator.suggestedReplies,
        generationCoordinator.createdSkillBanner,
        combine(_isCodeMode, _showCodeModeSuggestion, _isPreparingAttachments, _showSandboxDisclaimerDialog) {
          codeMode,
          suggestCodeMode,
          preparingAttachments,
          showDisclaimer ->
          CodeUiFlags(codeMode, suggestCodeMode, preparingAttachments, showDisclaimer)
        },
      ) { suggested, createdBanner, codeFlags ->
        ComposerExtras(
          suggestedReplies = suggested,
          createdSkillBanner = createdBanner,
          isCodeMode = codeFlags.isCodeMode,
          showCodeModeSuggestion = codeFlags.showCodeModeSuggestion,
          isPreparingAttachments = codeFlags.isPreparingAttachments,
          showSandboxDisclaimerDialog = codeFlags.showSandboxDisclaimerDialog,
        )
      },
    ) { genTriple, editingId, attachments, pinnedSkillId, extras ->
      ComposerMeta(
        generationMeta = genTriple.first,
        thinkingStatusText = genTriple.second,
        isTakingLongerThanUsual = genTriple.third,
        editingMessageId = editingId,
        pendingAttachments = attachments,
        pinnedSkillId = pinnedSkillId,
        suggestedReplies = extras.suggestedReplies,
        createdSkillBanner = extras.createdSkillBanner,
        isCodeMode = extras.isCodeMode,
        showCodeModeSuggestion = extras.showCodeModeSuggestion,
        isPreparingAttachments = extras.isPreparingAttachments,
        showSandboxDisclaimerDialog = extras.showSandboxDisclaimerDialog,
      )
    }

  private val engineMetaFlow =
    combine(
      preferencesFlow,
      hasActiveApiKeyFlow,
      hasE2bKeyFlow,
      enabledSkillsFlow,
      repository.observeOpenRouterCapabilities(),
    ) { prefs, hasKey, hasE2bKey, skills, openRouterCaps ->
      EngineMeta(prefs, hasKey, hasE2bKey, skills, openRouterCaps)
    }

  private val conversationListsFlow =
    combine(drawerConversationsFlow, allConversationsFlow, foldersFlow) { drawer, all, folders ->
      ConversationLists(drawer, all, folders)
    }

  val uiState: StateFlow<ChatUiState> =
    combine(
        conversationListsFlow,
        _activeConversationId,
        messagesFlow,
        composerMetaFlow,
        engineMetaFlow,
      ) { convLists, activeId, messages, composer, engineMeta ->
        val drawerConversations = convLists.drawerConversations
        val allConversations = convLists.allConversations
        val activeConv = allConversations.firstOrNull { it.id == activeId }
        val branchedFromTitle =
          activeConv?.branchedFromConversationId?.let { parentId ->
            allConversations.firstOrNull { it.id == parentId }?.title ?: "previous conversation"
          }
        val genMeta = composer.generationMeta
        val validPinnedSkillId =
          composer.pinnedSkillId?.takeIf { id -> engineMeta.enabledSkills.any { it.id == id } }
        val activeStreamingId =
          if (genMeta.isGenerating && genMeta.conversationId == activeId) {
            genMeta.streamingMessageId
          } else {
            null
          }
        val activeThinkingStatus =
          if (genMeta.isGenerating && genMeta.conversationId == activeId) {
            composer.thinkingStatusText
          } else {
            null
          }
        val activeSlowNotice =
          genMeta.isGenerating && genMeta.conversationId == activeId && composer.isTakingLongerThanUsual
        val showSuggested = engineMeta.prefs.showSuggestedReplies
        val suggestedState = composer.suggestedReplies
        val lastMessageId = messages.lastOrNull()?.message?.id
        val activeSuggested =
          if (
            showSuggested &&
              !genMeta.isGenerating &&
              activeId != null &&
              suggestedState.conversationId == activeId &&
              suggestedState.messageId != null &&
              suggestedState.messageId == lastMessageId
          ) {
            suggestedState
          } else {
            null
          }
        val createdBanner =
          composer.createdSkillBanner?.takeIf { banner ->
            !genMeta.isGenerating &&
              activeId != null &&
              banner.conversationId == activeId &&
              messages.any { it.message.id == banner.messageId }
          }
        val resolvedCapabilities =
          if (engineMeta.prefs.activeProvider == AiProvider.GEMINI) {
            ModelCapabilities.GEMINI_DEFAULT
          } else {
            engineMeta.openRouterCaps[engineMeta.prefs.activeModelId] ?: ModelCapabilities.TEXT_ONLY
          }
        ChatUiState(
          conversations = drawerConversations,
          folders = convLists.folders,
          activeConversationId = activeId,
          activeTitle = activeConv?.title ?: "Ved",
          branchedFromTitle = branchedFromTitle,
          messages = messages,
          streamingMessageId = activeStreamingId,
          thinkingStatusText = activeThinkingStatus,
          isTakingLongerThanUsual = activeSlowNotice,
          isGenerating = genMeta.isGenerating,
          activeProvider = engineMeta.prefs.activeProvider,
          activeModelId = engineMeta.prefs.activeModelId,
          activeModelCapabilities = resolvedCapabilities,
          hasActiveApiKey = engineMeta.hasKey,
          editingMessageId = composer.editingMessageId,
          pendingAttachments = composer.pendingAttachments,
          enabledSkills = engineMeta.enabledSkills,
          pinnedSkillId = validPinnedSkillId,
          suggestedReplies = activeSuggested?.replies.orEmpty(),
          suggestedRepliesMessageId = activeSuggested?.messageId,
          createdSkillId = createdBanner?.skillId,
          createdSkillName = createdBanner?.skillName,
          createdSkillMessageId = createdBanner?.messageId,
          voiceInputLanguage = engineMeta.prefs.voiceInputLanguage,
          isCodeMode = composer.isCodeMode,
          showCodeModeSuggestion = composer.showCodeModeSuggestion,
          isPreparingAttachments = composer.isPreparingAttachments,
          activeSandboxId = activeConv?.activeSandboxId,
          isCodeExecutionActive =
            composer.isCodeMode && engineMeta.prefs.codeExecutionEnabled && engineMeta.hasE2bKey,
          showSandboxDisclaimerDialog = composer.showSandboxDisclaimerDialog,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ChatUiState(),
      )

  fun onInputChanged(value: String) {
    _inputText.value = value
    if (!_isCodeMode.value && !codeModeSuggestedInSession && CodeModeHelper.looksLikeCode(value)) {
      codeModeSuggestedInSession = true
      _showCodeModeSuggestion.value = true
    }
  }

  fun toggleCodeMode() {
    val next = !_isCodeMode.value
    _isCodeMode.value = next
    if (next) {
      _showCodeModeSuggestion.value = false
      codeModeSuggestedInSession = true
    }
  }

  fun acceptCodeModeSuggestion() {
    codeModeSuggestedInSession = true
    _showCodeModeSuggestion.value = false
    _isCodeMode.value = true
  }

  fun dismissCodeModeSuggestion() {
    codeModeSuggestedInSession = true
    _showCodeModeSuggestion.value = false
  }

  fun dismissSandboxDisclaimer() {
    _showSandboxDisclaimerDialog.value = false
  }

  fun resetSandbox(conversationId: String? = _activeConversationId.value) {
    val convId = conversationId ?: return
    viewModelScope.launch {
      repository
        .resetConversationSandbox(convId)
        .onSuccess {
          _events.tryEmit(ChatUiEvent.ShowMessage("Sandbox session reset"))
        }
        .onFailure { err ->
          _events.tryEmit(ChatUiEvent.ShowMessage(err.message ?: "Could not reset sandbox"))
        }
    }
  }

  fun appendVoiceTranscript(transcript: String) {
    _inputText.value = SpeechAndTtsUtils.appendRecognizedSpeech(_inputText.value, transcript)
  }

  fun onSearchQueryChanged(query: String) {
    _drawerSearchQuery.value = query
  }

  fun clearSearch() {
    _drawerSearchQuery.value = ""
  }

  fun setPinnedSkill(skillId: String?) {
    _pinnedSkillId.value = if (_pinnedSkillId.value == skillId) null else skillId
  }

  fun onSlashCommandSelected(suggestion: SlashCommandSuggestion) {
    _pinnedSkillId.value = suggestion.skill.id
    _inputText.value = ""
  }

  fun clearPinnedSkill() {
    _pinnedSkillId.value = null
  }

  fun startEditingMessage(messageWithAttachments: MessageWithAttachments) {
    val msg = messageWithAttachments.message
    if (uiState.value.isGenerating || msg.role != MessageEntity.ROLE_USER) return
    _editingMessageId.value = msg.id
    _inputText.value = msg.content
    _pendingAttachments.value =
      messageWithAttachments.attachments.map { att ->
        PendingAttachment(
          id = att.id,
          type = att.type,
          displayName = att.displayName,
          mimeType = att.mimeType,
          localPath = att.localPath,
          sizeBytes = att.sizeBytes,
          storageUrl = att.storageUrl,
          uploadStatus = att.uploadStatus ?: AttachmentUploadStatus.NONE,
          uploadProgress = if (att.storageUrl != null) 1f else 0f,
          geminiFileUri = att.geminiFileUri,
          needsCloudUpload = att.sizeBytes > AttachmentProcessor.SUPABASE_OFFLOAD_THRESHOLD_BYTES,
        )
      }
  }

  fun cancelEditing() {
    val cleared = _pendingAttachments.value
    _editingMessageId.value = null
    _inputText.value = ""
    _pendingAttachments.value = emptyList()
    clearAndCleanupDraftAttachments(cleared)
  }

  fun attachFiles(uris: List<Uri>) {
    if (uris.isEmpty()) return
    viewModelScope.launch {
      val prefs = repository.getCurrentPreferences()
      val provider = prefs.activeProvider
      val modelId = prefs.activeModelId
      val capabilities =
        repository.resolveModelCapabilities(
          provider = provider,
          modelId = modelId,
          fetchIfMissing = provider == AiProvider.OPENROUTER,
        )

      _isPreparingAttachments.value = true
      try {
        var currentList = _pendingAttachments.value
        var firstError: String? = null
        var firstInfo: String? = null
        var sawNestedZip = false
        for (uri in uris) {
          when (val result = repository.prepareAttachment(uri, currentList)) {
            is AttachmentPrepareResult.Success -> {
              val att = result.attachment
              val unsupportedReason =
                validateAttachmentForModel(att, provider, modelId, capabilities)
              if (unsupportedReason != null) {
                repository.deleteUnreferencedAttachmentFile(att.localPath)
                if (firstError == null) firstError = unsupportedReason
                continue
              }
              currentList = currentList + att
              _pendingAttachments.value = currentList
              if (att.needsCloudUpload) {
                startBackgroundUpload(att)
              }
              if (!_isCodeMode.value &&
                !codeModeSuggestedInSession &&
                CodeModeHelper.isCodeFileName(att.displayName)
              ) {
                codeModeSuggestedInSession = true
                _showCodeModeSuggestion.value = true
              }
            }
            is AttachmentPrepareResult.ZipExtracted -> {
              val accepted = mutableListOf<PendingAttachment>()
              var rejectedMediaCount = 0
              for (att in result.attachments) {
                val reason = validateAttachmentForModel(att, provider, modelId, capabilities)
                if (reason == null) {
                  accepted.add(att)
                } else {
                  rejectedMediaCount++
                  repository.deleteUnreferencedAttachmentFile(att.localPath)
                }
              }
              if (accepted.isEmpty()) {
                if (firstError == null) {
                  firstError =
                    "Extracted files from \"${result.archiveName}\" require capabilities not supported by \"$modelId\"."
                }
              } else {
                currentList = currentList + accepted
                _pendingAttachments.value = currentList
                for (att in accepted) {
                  if (att.needsCloudUpload) {
                    startBackgroundUpload(att)
                  }
                }
                if (firstInfo == null) {
                  firstInfo =
                    if (rejectedMediaCount > 0) {
                      "${result.summaryMessage} ($rejectedMediaCount unsupported media files skipped)"
                    } else {
                      result.summaryMessage
                    }
                }
                if (result.isPrimarilyCode && !_isCodeMode.value && !codeModeSuggestedInSession) {
                  codeModeSuggestedInSession = true
                  _showCodeModeSuggestion.value = true
                }
              }
              if (result.nestedZipCount > 0) {
                sawNestedZip = true
              }
            }
            is AttachmentPrepareResult.Failure -> {
              if (firstError == null) {
                firstError = result.userMessage
              }
            }
          }
        }
        if (firstError != null) {
          _events.tryEmit(ChatUiEvent.ShowMessage(firstError))
        } else if (firstInfo != null) {
          _events.tryEmit(ChatUiEvent.ShowMessage(firstInfo))
        }
        if (sawNestedZip) {
          _events.tryEmit(ChatUiEvent.ShowMessage("Nested ZIP files are not supported"))
        }
      } finally {
        _isPreparingAttachments.value = false
      }
    }
  }

  private suspend fun validateAttachmentForModel(
    att: PendingAttachment,
    provider: AiProvider,
    modelId: String,
    capabilities: ModelCapabilities,
  ): String? {
    if (provider == AiProvider.GEMINI) return null
    return when (att.type) {
      AttachmentTypes.TEXT -> null
      AttachmentTypes.IMAGE ->
        if (capabilities.supportsImage) null
        else "Model \"$modelId\" does not support images. Switch to a vision model or Gemini."
      AttachmentTypes.AUDIO ->
        if (capabilities.supportsAudio) null
        else "Model \"$modelId\" does not support audio attachments."
      AttachmentTypes.VIDEO ->
        if (capabilities.supportsVideo) null
        else "Model \"$modelId\" does not support video attachments."
      AttachmentTypes.PDF -> {
        if (capabilities.supportsPdfNative) return null
        when (val extracted = repository.extractPdfText(att.localPath)) {
          is PdfExtractionResult.Success -> null
          is PdfExtractionResult.Encrypted ->
            "\"${att.displayName}\" is password-protected and cannot be read."
          is PdfExtractionResult.EmptyOrScanned ->
            "\"${att.displayName}\" has no selectable text (scanned PDF) and model \"$modelId\" cannot read image PDFs. Switch to Gemini or a PDF-capable model."
          is PdfExtractionResult.Error ->
            extracted.message
        }
      }
      else -> null
    }
  }

  fun retryAttachmentUpload(attachmentId: String) {
    val target = _pendingAttachments.value.firstOrNull { it.id == attachmentId } ?: return
    val reset =
      target.copy(
        uploadStatus = AttachmentUploadStatus.UPLOADING,
        uploadProgress = 0f,
        uploadError = null,
      )
    updatePendingAttachment(attachmentId) { reset }
    startBackgroundUpload(reset)
  }

  fun removePendingAttachment(attachmentId: String) {
    uploadJobs.remove(attachmentId)?.cancel()
    val removed = _pendingAttachments.value.firstOrNull { it.id == attachmentId }
    _pendingAttachments.value = _pendingAttachments.value.filterNot { it.id == attachmentId }
    if (removed != null) {
      viewModelScope.launch(Dispatchers.IO) {
        repository.deleteUnreferencedAttachmentFile(removed.localPath)
        if (removed.needsCloudUpload && removed.storageUrl != null) {
          repository.deleteCloudAttachmentObject(removed.id, removed.displayName)
        }
      }
    }
  }

  private fun clearAndCleanupDraftAttachments(attachments: List<PendingAttachment>) {
    uploadJobs.values.forEach { it.cancel() }
    uploadJobs.clear()
    if (attachments.isEmpty()) return
    viewModelScope.launch(Dispatchers.IO) {
      for (att in attachments) {
        repository.deleteUnreferencedAttachmentFile(att.localPath)
        if (att.needsCloudUpload && att.storageUrl != null) {
          repository.deleteCloudAttachmentObject(att.id, att.displayName)
        }
      }
    }
  }

  private fun startBackgroundUpload(attachment: PendingAttachment) {
    uploadJobs[attachment.id]?.cancel()
    uploadJobs[attachment.id] =
      viewModelScope.launch(Dispatchers.IO) {
        try {
          val result =
            uploadSemaphore.withPermit {
              repository.uploadAttachmentToSupabase(attachment) { fraction ->
                updatePendingAttachment(attachment.id) {
                  it.copy(
                    uploadStatus = AttachmentUploadStatus.UPLOADING,
                    uploadProgress = fraction,
                    uploadError = null,
                  )
                }
              }
            }
          result
            .onSuccess { url ->
              updatePendingAttachment(attachment.id) {
                it.copy(
                  storageUrl = url,
                  uploadStatus = AttachmentUploadStatus.UPLOADED,
                  uploadProgress = 1f,
                  uploadError = null,
                )
              }
            }
            .onFailure { err ->
              updatePendingAttachment(attachment.id) {
                it.copy(
                  uploadStatus = AttachmentUploadStatus.FAILED,
                  uploadProgress = 0f,
                  uploadError = err.message ?: "Upload failed",
                )
              }
            }
        } catch (ce: CancellationException) {
          throw ce
        } finally {
          uploadJobs.remove(attachment.id)
        }
      }
  }

  private fun updatePendingAttachment(
    attachmentId: String,
    transform: (PendingAttachment) -> PendingAttachment,
  ) {
    _pendingAttachments.update { list ->
      list.map { item -> if (item.id == attachmentId) transform(item) else item }
    }
  }

  fun notifyAttachmentsUnsupportedForOpenRouter() {
    _events.tryEmit(
      ChatUiEvent.ShowMessage("Selected model does not support this attachment type. Switch to a vision model or Gemini.")
    )
  }

  fun selectConversation(conversationId: String) {
    val genMeta = generationCoordinator.generationMeta.value
    if (genMeta.isGenerating && genMeta.conversationId != conversationId) {
      generationCoordinator.stopGeneration()
    }
    if (_activeConversationId.value != conversationId) {
      val cleared = _pendingAttachments.value
      _editingMessageId.value = null
      _pendingAttachments.value = emptyList()
      _inputText.value = ""
      clearAndCleanupDraftAttachments(cleared)
      generationCoordinator.clearSuggestedReplies()
      generationCoordinator.clearCreatedSkillBanner()
    }
    _activeConversationId.value = conversationId
  }

  fun startNewChat() {
    if (generationCoordinator.generationMeta.value.isGenerating) {
      generationCoordinator.stopGeneration()
    }
    generationCoordinator.clearSuggestedReplies()
    generationCoordinator.clearCreatedSkillBanner()
    val cleared = _pendingAttachments.value
    _editingMessageId.value = null
    _pendingAttachments.value = emptyList()
    _inputText.value = ""
    clearAndCleanupDraftAttachments(cleared)
    _activeConversationId.value = null
  }

  fun sendMessage(overridePrompt: String? = null) {
    val rawPrompt = (overridePrompt ?: _inputText.value).trim()
    val attachmentsToSend = if (overridePrompt == null) _pendingAttachments.value else emptyList()
    if ((rawPrompt.isEmpty() && attachmentsToSend.isEmpty()) ||
      generationCoordinator.generationMeta.value.isGenerating
    ) {
      return
    }

    val parsedSlash = SkillCreatorHelper.parseLeadingSlashCommand(rawPrompt, enabledSkillsFlow.value)
    if (parsedSlash.matchedSkill != null &&
      parsedSlash.strippedPrompt.isEmpty() &&
      attachmentsToSend.isEmpty()
    ) {
      _pinnedSkillId.value = parsedSlash.matchedSkill.id
      if (overridePrompt == null) {
        _inputText.value = ""
      }
      return
    }

    val messagePrompt =
      if (parsedSlash.matchedSkill != null) parsedSlash.strippedPrompt else rawPrompt
    val pendingEditId = if (overridePrompt == null) _editingMessageId.value else null
    val effectivePinnedSkillId = parsedSlash.matchedSkill?.id ?: _pinnedSkillId.value
    if (parsedSlash.matchedSkill?.id == SkillEntity.SYSTEM_SKILL_CREATOR_ID) {
      _pinnedSkillId.value = SkillEntity.SYSTEM_SKILL_CREATOR_ID
    }

    viewModelScope.launch {
      val prefs = repository.getCurrentPreferences()
      val provider = prefs.activeProvider
      val modelId = prefs.activeModelId
      val apiKey = repository.getEffectiveKey(provider)

      if (apiKey.isBlank()) {
        _events.tryEmit(
          ChatUiEvent.ShowMessage(
            "No ${provider.displayName} API key configured. Add one in Settings."
          )
        )
        return@launch
      }

      if (attachmentsToSend.isNotEmpty() && provider != AiProvider.GEMINI) {
        val capabilities =
          repository.resolveModelCapabilities(
            provider = provider,
            modelId = modelId,
            fetchIfMissing = true,
          )
        for (att in attachmentsToSend) {
          val reason = validateAttachmentForModel(att, provider, modelId, capabilities)
          if (reason != null) {
            _events.tryEmit(ChatUiEvent.ShowMessage(reason))
            return@launch
          }
        }
      }

      if (overridePrompt == null) {
        _inputText.value = ""
        _pendingAttachments.value = emptyList()
        _editingMessageId.value = null
      }

      val titleSource =
        messagePrompt.ifBlank {
          attachmentsToSend.firstOrNull()?.displayName ?: "Attachment question"
        }

      val prepStartMs = System.nanoTime() / 1_000_000L
      val codeModeActive = _isCodeMode.value
      val canUseSandbox = codeModeActive && prefs.codeExecutionEnabled && repository.hasE2bKey()
      val codeModeInstruction =
        when {
          canUseSandbox -> CodeModeHelper.CODE_MODE_WITH_SANDBOX_SYSTEM_INSTRUCTION
          codeModeActive -> CodeModeHelper.CODE_MODE_SYSTEM_INSTRUCTION
          else -> ""
        }

      val prepared =
        coroutineScope {
          val memoryDeferred =
            async(Dispatchers.IO) {
              withTimeoutOrNull(CONTEXT_PREP_TIMEOUT_MS) { repository.buildMemoryContextBlock() }
                .orEmpty()
            }
          val skillDeferred =
            async(Dispatchers.IO) {
              withTimeoutOrNull(CONTEXT_PREP_TIMEOUT_MS) {
                repository.resolveSkillContext(
                  userPrompt = messagePrompt,
                  pinnedSkillId = effectivePinnedSkillId,
                )
              } ?: ResolvedSkillContext()
            }
          val dbPrepDeferred =
            async(Dispatchers.IO) {
              val existingId = _activeConversationId.value
              if (existingId != null && pendingEditId != null) {
                val currentMsgs = repository.getMessagesSync(existingId)
                val targetMsg = currentMsgs.firstOrNull { it.id == pendingEditId }
                if (targetMsg != null) {
                  repository.deleteMessagesFrom(existingId, targetMsg.createdAt)
                }
              }

              val firstTurn = existingId == null || repository.getMessagesSync(existingId).isEmpty()
              val convTitle: String
              val convSandboxId: String?
              val convId =
                if (existingId != null) {
                  repository.updateConversationEngine(existingId, provider, modelId)
                  val existingConv = repository.getConversation(existingId)
                  convSandboxId = existingConv?.activeSandboxId
                  if (firstTurn) {
                    convTitle = buildPreliminaryTitle(titleSource)
                    repository.updateConversationTitle(existingId, convTitle)
                  } else {
                    convTitle = existingConv?.title ?: "Chat"
                  }
                  existingId
                } else {
                  convTitle = buildPreliminaryTitle(titleSource)
                  val created = repository.createConversation(provider, modelId, convTitle)
                  convSandboxId = created.activeSandboxId
                  _activeConversationId.value = created.id
                  created.id
                }

              repository.insertUserMessage(
                conversationId = convId,
                content = messagePrompt,
                attachments = attachmentsToSend,
              )
              val withAttachments = repository.getMessagesWithAttachmentsSync(convId)
              PreparedDbState(convId, convTitle, firstTurn, convSandboxId, withAttachments)
            }

          val dbState = dbPrepDeferred.await()
          val memoryContext = memoryDeferred.await()
          val skillContext = skillDeferred.await()
          val prepMs = (System.nanoTime() / 1_000_000L) - prepStartMs

          GenerationRequest(
            conversationId = dbState.conversationId,
            conversationTitle = dbState.conversationTitle,
            provider = provider,
            modelId = modelId,
            history = dbState.withAttachments.map { it.message },
            attachmentsByMessageId = dbState.withAttachments.associate { it.message.id to it.attachments },
            systemPrompt = prefs.systemPrompt,
            memoryContext = memoryContext,
            skillsIndexBlock = skillContext.skillsIndexBlock,
            activeSkillBlock = skillContext.activeSkillBlock,
            activeSkillName = skillContext.activeSkillName,
            activeSkillId = skillContext.activeSkillId,
            shouldAutoTitle = dbState.firstTurn,
            firstUserPrompt = titleSource,
            includeSuggestedReplies = prefs.showSuggestedReplies,
            codeModeInstruction = codeModeInstruction,
            webSearchEnabled = prefs.webSearchEnabled,
            codeExecutionEnabled = prefs.codeExecutionEnabled,
            activeSandboxId = dbState.activeSandboxId,
            prepMs = prepMs,
          )
        }

      generationCoordinator.startGeneration(prepared)
    }
  }

  fun regenerateLastResponse() {
    if (generationCoordinator.generationMeta.value.isGenerating) return
    val conversationId = _activeConversationId.value ?: return
    val currentMessages = uiState.value.messages
    val lastAssistant = currentMessages.lastOrNull()?.message ?: return
    if (lastAssistant.role != MessageEntity.ROLE_ASSISTANT) return
    val pinnedSkillId = _pinnedSkillId.value

    viewModelScope.launch {
      val prefs = repository.getCurrentPreferences()
      val provider = prefs.activeProvider
      val modelId = prefs.activeModelId
      val apiKey = repository.getEffectiveKey(provider)

      if (apiKey.isBlank()) {
        _events.tryEmit(
          ChatUiEvent.ShowMessage(
            "No ${provider.displayName} API key configured. Add one in Settings."
          )
        )
        return@launch
      }

      val lastUserPromptInMemory =
        currentMessages.lastOrNull { it.message.role == MessageEntity.ROLE_USER }?.message?.content
          .orEmpty()
      val prepStartMs = System.nanoTime() / 1_000_000L
      val codeModeActive = _isCodeMode.value
      val canUseSandbox = codeModeActive && prefs.codeExecutionEnabled && repository.hasE2bKey()
      val codeModeInstruction =
        when {
          canUseSandbox -> CodeModeHelper.CODE_MODE_WITH_SANDBOX_SYSTEM_INSTRUCTION
          codeModeActive -> CodeModeHelper.CODE_MODE_SYSTEM_INSTRUCTION
          else -> ""
        }

      val prepared =
        coroutineScope {
          val memoryDeferred =
            async(Dispatchers.IO) {
              withTimeoutOrNull(CONTEXT_PREP_TIMEOUT_MS) { repository.buildMemoryContextBlock() }
                .orEmpty()
            }
          val skillDeferred =
            async(Dispatchers.IO) {
              withTimeoutOrNull(CONTEXT_PREP_TIMEOUT_MS) {
                repository.resolveSkillContext(
                  userPrompt = lastUserPromptInMemory,
                  pinnedSkillId = pinnedSkillId,
                )
              } ?: ResolvedSkillContext()
            }
          val dbPrepDeferred =
            async(Dispatchers.IO) {
              repository.deleteMessage(lastAssistant.id)
              repository.updateConversationEngine(conversationId, provider, modelId)
              val withAttachments = repository.getMessagesWithAttachmentsSync(conversationId)
              val conv = repository.getConversation(conversationId)
              val title = conv?.title ?: "Chat"
              Triple(withAttachments, title, conv?.activeSandboxId)
            }

          val (withAttachments, conversationTitle, convSandboxId) = dbPrepDeferred.await()
          val memoryContext = memoryDeferred.await()
          val skillContext = skillDeferred.await()
          val updatedHistory = withAttachments.map { it.message }
          val attachmentsMap = withAttachments.associate { it.message.id to it.attachments }
          val firstPrompt =
            updatedHistory.firstOrNull { it.role == MessageEntity.ROLE_USER }?.content
              ?.ifBlank { "Attachment question" }
              .orEmpty()
          val prepMs = (System.nanoTime() / 1_000_000L) - prepStartMs

          GenerationRequest(
            conversationId = conversationId,
            conversationTitle = conversationTitle,
            provider = provider,
            modelId = modelId,
            history = updatedHistory,
            attachmentsByMessageId = attachmentsMap,
            systemPrompt = prefs.systemPrompt,
            memoryContext = memoryContext,
            skillsIndexBlock = skillContext.skillsIndexBlock,
            activeSkillBlock = skillContext.activeSkillBlock,
            activeSkillName = skillContext.activeSkillName,
            activeSkillId = skillContext.activeSkillId,
            shouldAutoTitle = updatedHistory.count { it.role == MessageEntity.ROLE_USER } == 1,
            firstUserPrompt = firstPrompt,
            includeSuggestedReplies = prefs.showSuggestedReplies,
            codeModeInstruction = codeModeInstruction,
            webSearchEnabled = prefs.webSearchEnabled,
            codeExecutionEnabled = prefs.codeExecutionEnabled,
            activeSandboxId = convSandboxId,
            prepMs = prepMs,
          )
        }

      generationCoordinator.startGeneration(prepared)
    }
  }

  fun stopGeneration() {
    generationCoordinator.stopGeneration()
  }

  fun deleteConversation(conversationId: String) {
    viewModelScope.launch {
      val genMeta = generationCoordinator.generationMeta.value
      if (genMeta.isGenerating && genMeta.conversationId == conversationId) {
        generationCoordinator.stopGeneration()
      }
      val backup = repository.deleteConversationWithBackup(conversationId)
      if (_activeConversationId.value == conversationId) {
        val cleared = _pendingAttachments.value
        _activeConversationId.value = null
        _editingMessageId.value = null
        _pendingAttachments.value = emptyList()
        clearAndCleanupDraftAttachments(cleared)
        generationCoordinator.clearSuggestedReplies()
      }
      if (backup != null) {
        _events.tryEmit(ChatUiEvent.ConversationDeleted(backup))
      }
    }
  }

  fun togglePinConversation(conversationId: String, currentlyPinned: Boolean) {
    viewModelScope.launch { repository.setConversationPinned(conversationId, !currentlyPinned) }
  }

  fun createFolder(name: String, assignConversationId: String? = null) {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return
    viewModelScope.launch {
      val created = repository.createFolder(trimmed)
      if (created != null && assignConversationId != null) {
        repository.moveConversationToFolder(assignConversationId, created.id)
      }
    }
  }

  fun deleteFolder(folderId: String) {
    viewModelScope.launch { repository.deleteFolder(folderId) }
  }

  fun moveConversationToFolder(conversationId: String, folderId: String?) {
    viewModelScope.launch { repository.moveConversationToFolder(conversationId, folderId) }
  }

  fun branchFromMessage(messageId: String) {
    val sourceConvId = _activeConversationId.value ?: return
    if (generationCoordinator.generationMeta.value.isGenerating) {
      generationCoordinator.stopGeneration()
    }
    viewModelScope.launch {
      val branched = repository.branchConversation(sourceConvId, messageId) ?: return@launch
      generationCoordinator.clearSuggestedReplies()
      val cleared = _pendingAttachments.value
      _editingMessageId.value = null
      _pendingAttachments.value = emptyList()
      _inputText.value = ""
      clearAndCleanupDraftAttachments(cleared)
      _activeConversationId.value = branched.id
      _events.tryEmit(ChatUiEvent.ShowMessage("Created branch: ${branched.title}"))
    }
  }

  fun restoreConversation(backup: DeletedConversationBackup) {
    viewModelScope.launch {
      repository.restoreConversation(backup)
      _activeConversationId.value = backup.conversation.id
    }
  }

  fun shareActiveConversation() {
    val convId = _activeConversationId.value ?: return
    viewModelScope.launch {
      val formatted = repository.formatConversationAsText(convId)
      if (formatted != null) {
        _events.tryEmit(
          ChatUiEvent.ShareText(text = formatted, title = uiState.value.activeTitle)
        )
      }
    }
  }

  fun copyActiveConversation() {
    val convId = _activeConversationId.value ?: return
    viewModelScope.launch {
      val formatted = repository.formatConversationAsText(convId)
      if (formatted != null) {
        _events.tryEmit(
          ChatUiEvent.CopyText(text = formatted, feedback = "Full conversation copied")
        )
      }
    }
  }

  private fun buildPreliminaryTitle(prompt: String): String {
    val cleaned = prompt.replace(WHITESPACE_REGEX, " ").trim()
    return if (cleaned.length <= 42) cleaned else cleaned.take(40).trimEnd() + "…"
  }

  private data class ConversationLists(
    val drawerConversations: List<ConversationEntity>,
    val allConversations: List<ConversationEntity>,
    val folders: List<FolderEntity>,
  )

  private data class PreparedDbState(
    val conversationId: String,
    val conversationTitle: String,
    val firstTurn: Boolean,
    val activeSandboxId: String?,
    val withAttachments: List<MessageWithAttachments>,
  )

  private data class CodeUiFlags(
    val isCodeMode: Boolean,
    val showCodeModeSuggestion: Boolean,
    val isPreparingAttachments: Boolean,
    val showSandboxDisclaimerDialog: Boolean,
  )

  private data class ComposerExtras(
    val suggestedReplies: SuggestedRepliesState,
    val createdSkillBanner: CreatedSkillBannerState?,
    val isCodeMode: Boolean,
    val showCodeModeSuggestion: Boolean,
    val isPreparingAttachments: Boolean,
    val showSandboxDisclaimerDialog: Boolean,
  )

  private data class ComposerMeta(
    val generationMeta: GenerationMetaState,
    val thinkingStatusText: String?,
    val isTakingLongerThanUsual: Boolean,
    val editingMessageId: String?,
    val pendingAttachments: List<PendingAttachment>,
    val pinnedSkillId: String?,
    val suggestedReplies: SuggestedRepliesState,
    val createdSkillBanner: CreatedSkillBannerState?,
    val isCodeMode: Boolean,
    val showCodeModeSuggestion: Boolean,
    val isPreparingAttachments: Boolean,
    val showSandboxDisclaimerDialog: Boolean,
  )

  private data class EngineMeta(
    val prefs: UserPreferences,
    val hasKey: Boolean,
    val hasE2bKey: Boolean,
    val enabledSkills: List<SkillEntity>,
    val openRouterCaps: Map<String, ModelCapabilities>,
  )

  private companion object {
    const val CONTEXT_PREP_TIMEOUT_MS = 3_000L
    val WHITESPACE_REGEX = Regex("\\s+")
  }
}
