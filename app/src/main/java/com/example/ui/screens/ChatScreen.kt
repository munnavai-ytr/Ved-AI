package com.example.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.scrollBy
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.local.entity.MessageEntity
import com.example.data.local.entity.SkillEntity
import com.example.data.model.AiProvider
import com.example.data.util.ChatTtsManager
import com.example.data.util.CodeModeHelper
import com.example.data.util.VoiceInputController
import com.example.service.VedNotifications
import com.example.ui.components.ChatDrawerContent
import com.example.ui.components.ChatInputBar
import com.example.ui.components.ChatMessageItem
import com.example.ui.components.StreamingChatMessageItem
import com.example.ui.components.VedBrandMark
import com.example.ui.components.extractPlainTextFromMarkdown
import com.example.ui.viewmodel.ChatUiEvent
import com.example.ui.viewmodel.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SuggestedPrompts =
  listOf(
    "Explain quantum entanglement like I'm curious, not a physicist",
    "Write a concise Kotlin Coroutines & Flow cheat sheet",
    "Help me plan a focused 3-day weekend build project",
    "Compare SQLite indexing strategies for faster chat queries",
  )

/**
 * Primary chat screen with history drawer & search, isolated streaming markdown messages,
 * user message editing, multi-file attachments (images, PDFs, plain text/code), skill selector,
 * suggested prompts, copy/share export, and notification permission prompt on first generation.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
  viewModel: ChatViewModel,
  onOpenSettings: () -> Unit,
  onOpenSkillEditor: (String) -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val inputText by viewModel.inputText.collectAsStateWithLifecycle()
  val drawerSearchQuery by viewModel.drawerSearchQuery.collectAsStateWithLifecycle()
  val slashSuggestions by viewModel.slashSuggestions.collectAsStateWithLifecycle()

  val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
  val snackbarHostState = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  val listState = rememberLazyListState()
  val context = LocalContext.current
  val clipboard = LocalClipboardManager.current
  val haptic = LocalHapticFeedback.current
  var showShareMenu by remember { mutableStateOf(false) }
  var showConversationMenu by remember { mutableStateOf(false) }
  var showSkillPicker by remember { mutableStateOf(false) }
  var askedNotificationPermission by remember { mutableStateOf(false) }
  var pendingSendAction by remember { mutableStateOf<(() -> Unit)?>(null) }

  var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }
  var pendingExportCode by remember { mutableStateOf<Pair<String, String>?>(null) }
  var cameraPermissionDeniedInSession by remember { mutableStateOf(false) }
  var micPermissionDeniedInSession by remember { mutableStateOf(false) }

  val voiceController =
    remember(context, uiState.voiceInputLanguage) {
      VoiceInputController(
        context = context,
        voiceInputLanguage = uiState.voiceInputLanguage,
        onFinalText = { transcript -> viewModel.appendVoiceTranscript(transcript) },
        onErrorMessage = { message ->
          scope.launch { snackbarHostState.showSnackbar(message) }
        },
      )
    }
  val isListening by voiceController.isListening.collectAsStateWithLifecycle()

  val ttsManager =
    remember(context) {
      ChatTtsManager(
        context = context,
        onErrorMessage = { message ->
          scope.launch { snackbarHostState.showSnackbar(message) }
        },
      )
    }
  val speakingMessageId by ttsManager.speakingMessageId.collectAsStateWithLifecycle()

  DisposableEffect(voiceController) {
    onDispose { voiceController.destroy() }
  }
  DisposableEffect(ttsManager) {
    onDispose { ttsManager.shutdown() }
  }
  LaunchedEffect(uiState.activeConversationId) {
    ttsManager.stop()
  }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
      pendingSendAction?.invoke()
      pendingSendAction = null
    }

  val takePictureLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.TakePicture()
    ) { success ->
      val capturedUri = pendingCameraUri
      pendingCameraUri = null
      if (success && capturedUri != null) {
        persistReadPermissions(context, listOf(capturedUri))
        viewModel.attachFiles(listOf(capturedUri))
      }
    }

  val launchCameraCapture: () -> Unit =
    remember(context, takePictureLauncher) {
      {
        val uri = createTempCameraImageUri(context)
        if (uri != null) {
          pendingCameraUri = uri
          takePictureLauncher.launch(uri)
        } else {
          scope.launch {
            snackbarHostState.showSnackbar(context.getString(R.string.chat_image_attach_failed))
          }
        }
        Unit
      }
    }

  val cameraPermissionDeniedMessage = stringResource(R.string.chat_camera_permission_denied)
  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
      if (granted) {
        cameraPermissionDeniedInSession = false
        launchCameraCapture()
      } else {
        cameraPermissionDeniedInSession = true
        scope.launch { snackbarHostState.showSnackbar(cameraPermissionDeniedMessage) }
      }
    }

  val micPermissionDeniedMessage = stringResource(R.string.chat_mic_permission_denied)
  val micPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
      if (granted) {
        micPermissionDeniedInSession = false
        voiceController.startListening()
      } else {
        micPermissionDeniedInSession = true
        scope.launch { snackbarHostState.showSnackbar(micPermissionDeniedMessage) }
      }
    }

  val photoPickerLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
      if (uris.isNotEmpty()) {
        persistReadPermissions(context, uris)
        viewModel.attachFiles(uris)
      }
    }

  val documentPickerLauncher =
    rememberLauncherForActivityResult(
      contract = OpenableDocumentContract()
    ) { uris ->
      if (uris.isNotEmpty()) {
        persistReadPermissions(context, uris)
        viewModel.attachFiles(uris)
      }
    }

  val exportCodeLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
      val pending = pendingExportCode
      pendingExportCode = null
      if (uri != null && pending != null) {
        val (suggestedName, codeContent) = pending
        scope.launch(Dispatchers.IO) {
          val saved =
            runCatching {
              context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(codeContent.toByteArray(Charsets.UTF_8))
              } ?: error("Output stream unavailable")
            }
          withContext(Dispatchers.Main) {
            if (saved.isSuccess) {
              snackbarHostState.showSnackbar(
                context.getString(R.string.chat_code_exported, suggestedName)
              )
            } else {
              snackbarHostState.showSnackbar(context.getString(R.string.chat_code_export_failed))
            }
          }
        }
      }
    }

  val onExportCode: (String, String) -> Unit =
    remember(exportCodeLauncher) {
      { language, code ->
        val fileName = CodeModeHelper.defaultFileNameForLanguage(language)
        pendingExportCode = fileName to code
        exportCodeLauncher.launch(fileName)
      }
    }

  val runAfterNotificationPrompt =
    remember(context, notificationPermissionLauncher) {
      { action: () -> Unit ->
        if (
          Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !VedNotifications.canPostNotifications(context) &&
            !askedNotificationPermission
        ) {
          askedNotificationPermission = true
          pendingSendAction = action
          notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
          action()
        }
      }
    }

  BackHandler(enabled = drawerState.isOpen) {
    scope.launch { drawerState.close() }
  }

  val undoLabel = stringResource(R.string.action_undo)
  val deletedMessage = stringResource(R.string.chat_deleted)
  val shareChooserTitle = stringResource(R.string.chat_share_title)
  val startFreshSandboxLabel = stringResource(R.string.chat_start_fresh_sandbox)

  LaunchedEffect(Unit) {
    viewModel.events.collect { event ->
      when (event) {
        is ChatUiEvent.ShowMessage -> {
          snackbarHostState.showSnackbar(event.message)
        }
        is ChatUiEvent.SandboxError -> {
          val result =
            snackbarHostState.showSnackbar(
              message = event.message,
              actionLabel = startFreshSandboxLabel,
              duration = SnackbarDuration.Long,
            )
          if (result == SnackbarResult.ActionPerformed) {
            viewModel.resetSandbox(event.conversationId)
          }
        }
        is ChatUiEvent.CopyText -> {
          clipboard.setText(AnnotatedString(event.text))
          snackbarHostState.showSnackbar(event.feedback)
        }
        is ChatUiEvent.ShareText -> {
          val intent =
            Intent(Intent.ACTION_SEND).apply {
              type = "text/plain"
              putExtra(Intent.EXTRA_SUBJECT, event.title)
              putExtra(Intent.EXTRA_TEXT, event.text)
            }
          context.startActivity(Intent.createChooser(intent, shareChooserTitle))
        }
        is ChatUiEvent.ConversationDeleted -> {
          val result =
            snackbarHostState.showSnackbar(
              message = deletedMessage,
              actionLabel = undoLabel,
              duration = SnackbarDuration.Short,
            )
          if (result == SnackbarResult.ActionPerformed) {
            viewModel.restoreConversation(event.backup)
          }
        }
      }
    }
  }

  val isNearBottom by remember {
    derivedStateOf {
      val layoutInfo = listState.layoutInfo
      val total = layoutInfo.totalItemsCount
      if (total == 0) return@derivedStateOf true
      val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
      lastVisible.index >= total - 2
    }
  }

  // Smoothly scroll into view when a new message row is added
  LaunchedEffect(uiState.messages.size) {
    if (uiState.messages.isNotEmpty()) {
      listState.animateScrollToItem(uiState.messages.lastIndex)
    }
  }

  // Throttled, layout-aware scroll adjustment during active streaming
  LaunchedEffect(uiState.isGenerating) {
    if (!uiState.isGenerating) return@LaunchedEffect

    snapshotFlow {
        val layoutInfo = listState.layoutInfo
        val total = layoutInfo.totalItemsCount
        val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()
        if (total == 0 || lastVisible == null) {
          0
        } else if (lastVisible.index == total - 1) {
          (lastVisible.offset + lastVisible.size) - layoutInfo.viewportEndOffset
        } else if (lastVisible.index == total - 2) {
          Int.MAX_VALUE
        } else {
          0
        }
      }
      .conflate()
      .collect { overflowPx ->
        if (isNearBottom && !listState.isScrollInProgress) {
          if (overflowPx == Int.MAX_VALUE) {
            val lastIdx = listState.layoutInfo.totalItemsCount - 1
            if (lastIdx >= 0) {
              listState.scrollToItem(lastIdx)
            }
          } else if (overflowPx > 6) {
            listState.scrollBy(overflowPx.toFloat())
          }
        }
        delay(180L)
      }
  }

  val lastAssistantIndex =
    remember(uiState.messages) {
      uiState.messages.indexOfLast { it.message.role == MessageEntity.ROLE_ASSISTANT }
    }

  val activeModelChipText =
    remember(uiState.activeModelId) { uiState.activeModelId.substringAfterLast('/') }

  val isGeminiActive = uiState.activeProvider == AiProvider.GEMINI

  val onRegenerate =
    remember(viewModel, runAfterNotificationPrompt) {
      { runAfterNotificationPrompt { viewModel.regenerateLastResponse() } }
    }
  val onSend =
    remember(viewModel, runAfterNotificationPrompt) {
      { runAfterNotificationPrompt { viewModel.sendMessage() } }
    }
  val onStop = remember(viewModel) { { viewModel.stopGeneration() } }
  val onCancelEdit = remember(viewModel) { { viewModel.cancelEditing() } }
  val onRemoveAttachment =
    remember(viewModel) { { id: String -> viewModel.removePendingAttachment(id) } }
  val activeModelCapabilities = uiState.activeModelCapabilities

  val onAttachCameraClick: () -> Unit =
    remember(
      activeModelCapabilities,
      context,
      cameraPermissionDeniedInSession,
      cameraPermissionLauncher,
      launchCameraCapture,
      cameraPermissionDeniedMessage,
      viewModel,
    ) {
      {
        if (!activeModelCapabilities.supportsImage) {
          viewModel.notifyAttachmentsUnsupportedForOpenRouter()
        } else if (
          ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
          launchCameraCapture()
        } else if (cameraPermissionDeniedInSession) {
          scope.launch { snackbarHostState.showSnackbar(cameraPermissionDeniedMessage) }
        } else {
          cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
        Unit
      }
    }
  val onAttachPhotosClick =
    remember(activeModelCapabilities, photoPickerLauncher, viewModel) {
      {
        if (!activeModelCapabilities.supportsImage) {
          viewModel.notifyAttachmentsUnsupportedForOpenRouter()
        } else {
          val mediaType =
            if (activeModelCapabilities.supportsVideo) {
              ActivityResultContracts.PickVisualMedia.ImageAndVideo
            } else {
              ActivityResultContracts.PickVisualMedia.ImageOnly
            }
          photoPickerLauncher.launch(PickVisualMediaRequest(mediaType))
        }
      }
    }
  val onAttachFilesClick =
    remember(documentPickerLauncher) {
      {
        documentPickerLauncher.launch(
          arrayOf(
            "application/zip",
            "application/x-zip-compressed",
            "image/*",
            "application/pdf",
            "text/*",
            "application/json",
            "audio/*",
            "video/*",
            "*/*",
          )
        )
      }
    }
  val onAttachUnsupportedClick =
    remember(viewModel) { { viewModel.notifyAttachmentsUnsupportedForOpenRouter() } }
  val onSelectConversation =
    remember(viewModel, scope, drawerState) {
      { id: String ->
        viewModel.selectConversation(id)
        scope.launch { drawerState.close() }
        Unit
      }
    }
  val onDeleteConversation =
    remember(viewModel) { { id: String -> viewModel.deleteConversation(id) } }
  val onDrawerNewChat =
    remember(viewModel, scope, drawerState) {
      {
        viewModel.startNewChat()
        scope.launch { drawerState.close() }
        Unit
      }
    }
  val onDrawerOpenSettings =
    remember(scope, drawerState, onOpenSettings) {
      {
        scope.launch { drawerState.close() }
        onOpenSettings()
      }
    }

  val onVoiceInputClick: () -> Unit =
    remember(
      isListening,
      context,
      micPermissionDeniedInSession,
      micPermissionLauncher,
      micPermissionDeniedMessage,
      voiceController,
    ) {
      {
        if (isListening) {
          voiceController.stopListening()
        } else if (
          ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
          voiceController.startListening()
        } else if (micPermissionDeniedInSession) {
          scope.launch { snackbarHostState.showSnackbar(micPermissionDeniedMessage) }
        } else {
          micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        Unit
      }
    }

  ModalNavigationDrawer(
    drawerState = drawerState,
    drawerContent = {
      ChatDrawerContent(
        conversations = uiState.conversations,
        activeConversationId = uiState.activeConversationId,
        searchQuery = drawerSearchQuery,
        onSearchQueryChange = viewModel::onSearchQueryChanged,
        onClearSearch = viewModel::clearSearch,
        onSelectConversation = onSelectConversation,
        onDeleteConversation = onDeleteConversation,
        onNewChat = onDrawerNewChat,
        onOpenSettings = onDrawerOpenSettings,
        folders = uiState.folders,
        onTogglePinConversation = viewModel::togglePinConversation,
        onMoveConversationToFolder = viewModel::moveConversationToFolder,
        onCreateFolder = viewModel::createFolder,
        onDeleteFolder = viewModel::deleteFolder,
      )
    },
    modifier = modifier,
  ) {
    Scaffold(
      containerColor = MaterialTheme.colorScheme.background,
      contentWindowInsets = WindowInsets(0, 0, 0, 0),
      snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
      topBar = {
        TopAppBar(
          colors =
            TopAppBarDefaults.topAppBarColors(
              containerColor = MaterialTheme.colorScheme.background,
              scrolledContainerColor = MaterialTheme.colorScheme.surface,
            ),
          navigationIcon = {
            IconButton(
              onClick = { scope.launch { drawerState.open() } },
              modifier = Modifier.testTag("open_drawer_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Menu,
                contentDescription = stringResource(R.string.cd_open_drawer),
              )
            }
          },
          title = {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Surface(
                onClick = onOpenSettings,
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.heightIn(min = 40.dp).testTag("model_chip_button"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  Text(
                    text = activeModelChipText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.cd_settings),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                  )
                }
              }
              if (uiState.activeSandboxId != null) {
                Icon(
                  imageVector = Icons.Outlined.Terminal,
                  contentDescription = stringResource(R.string.cd_sandbox_active),
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(18.dp).testTag("sandbox_active_icon"),
                )
              }
            }
          },
          actions = {
            if (uiState.messages.isNotEmpty()) {
              Box {
                IconButton(
                  onClick = { showShareMenu = true },
                  modifier = Modifier.testTag("share_chat_button"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = stringResource(R.string.cd_share_chat),
                  )
                }
                DropdownMenu(
                  expanded = showShareMenu,
                  onDismissRequest = { showShareMenu = false },
                ) {
                  DropdownMenuItem(
                    text = { Text(stringResource(R.string.cd_copy_chat)) },
                    leadingIcon = {
                      Icon(imageVector = Icons.Rounded.ContentCopy, contentDescription = null)
                    },
                    onClick = {
                      showShareMenu = false
                      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                      viewModel.copyActiveConversation()
                    },
                  )
                  DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_share)) },
                    leadingIcon = {
                      Icon(imageVector = Icons.Rounded.Share, contentDescription = null)
                    },
                    onClick = {
                      showShareMenu = false
                      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                      viewModel.shareActiveConversation()
                    },
                  )
                }
              }
            }

            IconButton(
              onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                viewModel.startNewChat()
              },
              modifier = Modifier.testTag("new_chat_button"),
            ) {
              Icon(
                imageVector = Icons.Outlined.EditNote,
                contentDescription = stringResource(R.string.cd_new_chat),
              )
            }

            if (uiState.activeConversationId != null &&
              (uiState.activeSandboxId != null || uiState.isCodeExecutionActive)
            ) {
              Box {
                IconButton(
                  onClick = { showConversationMenu = true },
                  modifier = Modifier.testTag("conversation_overflow_button"),
                ) {
                  Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.cd_conversation_options),
                  )
                }
                DropdownMenu(
                  expanded = showConversationMenu,
                  onDismissRequest = { showConversationMenu = false },
                ) {
                  DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_reset_sandbox)) },
                    leadingIcon = {
                      Icon(imageVector = Icons.Outlined.Terminal, contentDescription = null)
                    },
                    onClick = {
                      showConversationMenu = false
                      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                      viewModel.resetSandbox()
                    },
                    modifier = Modifier.testTag("reset_sandbox_menu_item"),
                  )
                }
              }
            }
          },
        )
      },
    ) { innerPadding ->
      Column(
        modifier = Modifier.fillMaxSize().padding(innerPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        if (!uiState.hasActiveApiKey) {
          MissingKeyBanner(
            providerName = uiState.activeProvider.displayName,
            onOpenSettings = onOpenSettings,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
          )
        }

        val branchedTitle = uiState.branchedFromTitle
        if (!branchedTitle.isNullOrBlank()) {
          BranchedFromBanner(
            originalTitle = branchedTitle,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
          )
        }

        Box(
          modifier = Modifier.weight(1f).fillMaxWidth(),
          contentAlignment = Alignment.TopCenter,
        ) {
          if (uiState.messages.isEmpty()) {
            ChatEmptyState(
              onPromptSelected = { prompt ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                runAfterNotificationPrompt { viewModel.sendMessage(prompt) }
              },
              modifier = Modifier.fillMaxSize(),
            )
          } else {
            LazyColumn(
              state = listState,
              contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
              modifier = Modifier.fillMaxSize().widthIn(max = 720.dp),
            ) {
              itemsIndexed(
                items = uiState.messages,
                key = { _, item -> item.message.id },
                contentType = { _, item -> item.message.role },
              ) { index, item ->
                val msg = item.message
                if (msg.id == uiState.streamingMessageId) {
                  StreamingChatMessageItem(
                    message = msg,
                    attachments = item.attachments,
                    streamingTextFlow = viewModel.streamingText,
                    thinkingStatusText = uiState.thinkingStatusText,
                    isTakingLonger = uiState.isTakingLongerThanUsual,
                    isLastAssistantMessage = index == lastAssistantIndex,
                    onRegenerate = onRegenerate,
                    onExportCode = onExportCode,
                  )
                } else {
                  val onEdit =
                    remember(item, viewModel) {
                      if (msg.role == MessageEntity.ROLE_USER) {
                        { viewModel.startEditingMessage(item) }
                      } else {
                        null
                      }
                    }
                  val onToggleSpeak: (() -> Unit)? =
                    remember(msg.id, msg.content, msg.role, ttsManager) {
                      if (msg.role == MessageEntity.ROLE_ASSISTANT) {
                        {
                          val plainText = extractPlainTextFromMarkdown(msg.content)
                          ttsManager.toggleSpeak(msg.id, plainText)
                        }
                      } else {
                        null
                      }
                    }
                  val onBranch: (() -> Unit)? =
                    remember(msg.id, msg.content, viewModel) {
                      if (msg.content.isNotBlank() || item.attachments.isNotEmpty()) {
                        { viewModel.branchFromMessage(msg.id) }
                      } else {
                        null
                      }
                    }
                  val createdSkillIdForItem =
                    if (msg.id == uiState.createdSkillMessageId) uiState.createdSkillId else null
                  val createdSkillNameForItem =
                    if (msg.id == uiState.createdSkillMessageId) uiState.createdSkillName else null
                  val onOpenCreatedSkillForItem: (() -> Unit)? =
                    remember(createdSkillIdForItem, onOpenSkillEditor) {
                      createdSkillIdForItem?.let { sid -> { onOpenSkillEditor(sid) } }
                    }
                  ChatMessageItem(
                    message = msg,
                    attachments = item.attachments,
                    displayContent = msg.content,
                    isStreaming = false,
                    isLastAssistantMessage = index == lastAssistantIndex,
                    onRegenerate = onRegenerate,
                    canEdit = !uiState.isGenerating,
                    onEditMessage = onEdit,
                    isSpeaking = speakingMessageId == msg.id,
                    onToggleSpeak = onToggleSpeak,
                    onBranchFromMessage = onBranch,
                    createdSkillName = createdSkillNameForItem,
                    onOpenCreatedSkill = onOpenCreatedSkillForItem,
                    onExportCode = onExportCode,
                  )
                }
              }

              if (
                !uiState.isGenerating &&
                  uiState.suggestedReplies.isNotEmpty() &&
                  uiState.messages.lastOrNull()?.message?.id == uiState.suggestedRepliesMessageId
              ) {
                item(key = "suggested_replies", contentType = "suggested_replies") {
                  SuggestedRepliesRow(
                    suggestions = uiState.suggestedReplies,
                    onSuggestionClick = { suggestion ->
                      haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                      runAfterNotificationPrompt { viewModel.sendMessage(suggestion) }
                    },
                  )
                }
              }
            }
          }
        }

        ChatInputBar(
          text = inputText,
          onTextChange = viewModel::onInputChanged,
          isGenerating = uiState.isGenerating,
          onSend = onSend,
          onStop = onStop,
          isEditing = uiState.editingMessageId != null,
          onCancelEdit = onCancelEdit,
          pendingAttachments = uiState.pendingAttachments,
          isGeminiActive = isGeminiActive,
          modelCapabilities = activeModelCapabilities,
          onAttachCameraClick = onAttachCameraClick,
          onAttachPhotosClick = onAttachPhotosClick,
          onAttachFilesClick = onAttachFilesClick,
          onAttachUnsupportedClick = onAttachUnsupportedClick,
          onAttachOptionUnavailable = { message ->
            scope.launch { snackbarHostState.showSnackbar(message) }
          },
          onRemoveAttachment = onRemoveAttachment,
          onRetryAttachmentUpload = viewModel::retryAttachmentUpload,
          hasEnabledSkills = uiState.enabledSkills.isNotEmpty(),
          pinnedSkill = uiState.pinnedSkill,
          onOpenSkillPicker = { showSkillPicker = true },
          onClearPinnedSkill = viewModel::clearPinnedSkill,
          slashSuggestions = slashSuggestions,
          onSlashCommandSelected = viewModel::onSlashCommandSelected,
          isListening = isListening,
          onVoiceInputClick = onVoiceInputClick,
          isCodeMode = uiState.isCodeMode,
          onToggleCodeMode = viewModel::toggleCodeMode,
          showCodeModeSuggestion = uiState.showCodeModeSuggestion,
          onAcceptCodeModeSuggestion = viewModel::acceptCodeModeSuggestion,
          onDismissCodeModeSuggestion = viewModel::dismissCodeModeSuggestion,
          isPreparingAttachments = uiState.isPreparingAttachments,
          isCodeExecutionActive = uiState.isCodeExecutionActive,
        )
      }
    }
  }

  if (showSkillPicker && uiState.enabledSkills.isNotEmpty()) {
    SkillPickerSheet(
      skills = uiState.enabledSkills,
      pinnedSkillId = uiState.pinnedSkillId,
      onSelectSkill = { skillId ->
        viewModel.setPinnedSkill(skillId)
        showSkillPicker = false
      },
      onDismiss = { showSkillPicker = false },
    )
  }

  if (uiState.showSandboxDisclaimerDialog) {
    AlertDialog(
      onDismissRequest = viewModel::dismissSandboxDisclaimer,
      title = { Text(stringResource(R.string.chat_sandbox_disclaimer_title)) },
      text = { Text(stringResource(R.string.chat_sandbox_disclaimer_body)) },
      confirmButton = {
        TextButton(
          onClick = viewModel::dismissSandboxDisclaimer,
          modifier = Modifier.testTag("sandbox_disclaimer_confirm_button"),
        ) {
          Text(stringResource(R.string.chat_sandbox_disclaimer_confirm))
        }
      },
      modifier = Modifier.testTag("sandbox_disclaimer_dialog"),
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillPickerSheet(
  skills: List<SkillEntity>,
  pinnedSkillId: String?,
  onSelectSkill: (String?) -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
    containerColor = MaterialTheme.colorScheme.surface,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        text = stringResource(R.string.chat_skill_picker_title),
        style = MaterialTheme.typography.titleLarge,
      )

      Surface(
        onClick = { onSelectSkill(null) },
        shape = RoundedCornerShape(14.dp),
        color =
          if (pinnedSkillId == null) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
          else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            imageVector = Icons.Outlined.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Spacer(modifier = Modifier.width(12.dp))
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = stringResource(R.string.chat_skill_auto),
              style = MaterialTheme.typography.titleSmall,
            )
            Text(
              text = stringResource(R.string.chat_skill_picker_auto_desc),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (pinnedSkillId == null) {
            Icon(
              imageVector = Icons.Rounded.Check,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
            )
          }
        }
      }

      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(items = skills, key = { it.id }) { skill ->
          val isSelected = skill.id == pinnedSkillId
          Surface(
            onClick = { onSelectSkill(skill.id) },
            shape = RoundedCornerShape(14.dp),
            color =
              if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
              else MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = skill.name,
                  style = MaterialTheme.typography.titleSmall,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                if (skill.description.isNotBlank()) {
                  Text(
                    text = skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
              }
              if (isSelected) {
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                  imageVector = Icons.Rounded.Check,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun MissingKeyBanner(
  providerName: String,
  onOpenSettings: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    modifier = modifier.fillMaxWidth().widthIn(max = 680.dp),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = Icons.Outlined.Key,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp),
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = stringResource(R.string.chat_missing_key_title),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
          text = stringResource(R.string.chat_missing_key_body, providerName),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Button(
        onClick = onOpenSettings,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.heightIn(min = 48.dp).testTag("missing_key_settings_button"),
      ) {
        Text(text = stringResource(R.string.chat_open_settings))
      }
    }
  }
}

@Composable
private fun BranchedFromBanner(
  originalTitle: String,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    modifier = modifier.widthIn(max = 680.dp).testTag("branched_from_banner"),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Rounded.CallSplit,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(14.dp),
      )
      Text(
        text = stringResource(R.string.chat_branched_from, originalTitle),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuggestedRepliesRow(
  suggestions: List<String>,
  onSuggestionClick: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  FlowRow(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
        .testTag("suggested_replies_row"),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    suggestions.forEachIndexed { index, suggestion ->
      Surface(
        onClick = { onSuggestionClick(suggestion) },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.heightIn(min = 48.dp).testTag("suggested_reply_chip_$index"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = suggestion,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
        }
      }
    }
  }
}

@Composable
private fun ChatEmptyState(
  onPromptSelected: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier =
      modifier
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Column(
      modifier = Modifier.widthIn(max = 520.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      VedBrandMark(modifier = Modifier.size(54.dp))
      Spacer(modifier = Modifier.height(18.dp))
      Text(
        text = stringResource(R.string.chat_empty_title),
        style = MaterialTheme.typography.headlineSmall,
        color = MaterialTheme.colorScheme.onBackground,
        textAlign = TextAlign.Center,
      )
      Spacer(modifier = Modifier.height(6.dp))
      Text(
        text = stringResource(R.string.chat_empty_subtitle),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      Spacer(modifier = Modifier.height(26.dp))

      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SuggestedPrompts.forEachIndexed { index, prompt ->
          Surface(
            onClick = { onPromptSelected(prompt) },
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 1.dp,
            modifier =
              Modifier.fillMaxWidth()
                .heightIn(min = 52.dp)
                .testTag("prompt_chip_$index"),
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text = prompt,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
          }
        }
      }
    }
  }
}

private class OpenableDocumentContract : ActivityResultContracts.OpenMultipleDocuments() {
  override fun createIntent(context: Context, input: Array<String>): Intent {
    return super.createIntent(context, input).apply {
      addCategory(Intent.CATEGORY_OPENABLE)
    }
  }
}

private fun persistReadPermissions(context: Context, uris: List<Uri>) {
  val resolver = context.contentResolver
  for (uri in uris) {
    try {
      resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: Throwable) {
      // Transient URI grant still valid long enough for AttachmentProcessor IO copy
    }
  }
}

private fun createTempCameraImageUri(context: Context): Uri? {
  return runCatching {
      val dir = File(context.cacheDir, "camera_photos").apply { mkdirs() }
      val file = File(dir, "ved_camera_${System.currentTimeMillis()}.jpg")
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
    .getOrNull()
}

