package com.example.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.local.entity.MessageAttachmentEntity
import com.example.data.local.entity.MessageEntity
import com.example.data.remote.WebSearchResult
import com.example.data.repository.CodeExecutionRecord
import com.example.data.util.AttachmentTypes
import com.example.data.util.CodeSyntaxHighlighter
import com.example.data.util.ImageProcessor
import com.example.data.util.ToolPromptHelper
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalVedColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * Narrow-scope wrapper for the currently streaming assistant message so collecting
 * [streamingTextFlow] only recomposes this single item rather than the parent LazyColumn.
 */
@Composable
fun StreamingChatMessageItem(
  message: MessageEntity,
  attachments: List<MessageAttachmentEntity> = emptyList(),
  streamingTextFlow: StateFlow<String>,
  thinkingStatusText: String? = null,
  isTakingLonger: Boolean = false,
  isLastAssistantMessage: Boolean,
  onRegenerate: () -> Unit,
  onExportCode: ((language: String, code: String) -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val streamedText by streamingTextFlow.collectAsStateWithLifecycle()
  ChatMessageItem(
    message = message,
    attachments = attachments,
    displayContent = streamedText,
    isStreaming = true,
    thinkingStatusText = thinkingStatusText,
    isTakingLonger = isTakingLonger,
    isLastAssistantMessage = isLastAssistantMessage,
    onRegenerate = onRegenerate,
    onExportCode = onExportCode,
    modifier = modifier,
  )
}

/**
 * Renders a single user or assistant chat turn with markdown, multi-file attachments (image
 * thumbnails, PDF chips, text file chips), skill activation pill, edit, copy, regenerate, and
 * token usage controls.
 */
@Composable
fun ChatMessageItem(
  message: MessageEntity,
  attachments: List<MessageAttachmentEntity> = emptyList(),
  displayContent: String,
  isStreaming: Boolean,
  isLastAssistantMessage: Boolean,
  onRegenerate: () -> Unit,
  thinkingStatusText: String? = null,
  isTakingLonger: Boolean = false,
  canEdit: Boolean = true,
  onEditMessage: (() -> Unit)? = null,
  isSpeaking: Boolean = false,
  onToggleSpeak: (() -> Unit)? = null,
  onBranchFromMessage: (() -> Unit)? = null,
  createdSkillName: String? = null,
  onOpenCreatedSkill: (() -> Unit)? = null,
  onExportCode: ((language: String, code: String) -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  if (message.role == MessageEntity.ROLE_USER) {
    UserMessageBubble(
      content = displayContent,
      legacyImageUri = message.imageUri,
      attachments = attachments,
      canEdit = canEdit,
      onEdit = onEditMessage,
      onBranch = if (!isStreaming) onBranchFromMessage else null,
      modifier = modifier,
    )
  } else {
    AssistantMessageBlock(
      content = displayContent,
      modelId = message.modelId,
      activeSkillName = message.activeSkillName,
      isError = message.isError,
      isStreaming = isStreaming,
      thinkingStatusText = thinkingStatusText,
      isTakingLonger = isTakingLonger,
      canRegenerate = isLastAssistantMessage && !isStreaming,
      completionTokens = message.completionTokens,
      onRegenerate = onRegenerate,
      isSpeaking = isSpeaking,
      onToggleSpeak = onToggleSpeak,
      onBranch = onBranchFromMessage,
      createdSkillName = createdSkillName,
      onOpenCreatedSkill = onOpenCreatedSkill,
      onExportCode = onExportCode,
      usedWebSearch = message.usedWebSearch,
      webSearchSourcesJson = message.webSearchSourcesJson,
      usedCodeExecution = message.usedCodeExecution,
      codeExecutionJson = message.codeExecutionJson,
      modifier = modifier,
    )
  }
}

@Composable
private fun UserMessageBubble(
  content: String,
  legacyImageUri: String?,
  attachments: List<MessageAttachmentEntity>,
  canEdit: Boolean,
  onEdit: (() -> Unit)?,
  onBranch: (() -> Unit)?,
  modifier: Modifier = Modifier,
) {
  val clipboard = LocalClipboardManager.current
  val haptic = LocalHapticFeedback.current
  val vedColors = LocalVedColors.current

  Column(
    modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    horizontalAlignment = Alignment.End,
  ) {
    Surface(
      onClick = {
        if (content.isNotBlank()) {
          haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
          clipboard.setText(AnnotatedString(content))
        }
      },
      shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
      color = vedColors.userBubble,
      modifier = Modifier.widthIn(max = 310.dp),
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (attachments.isNotEmpty()) {
          attachments.forEach { att ->
            when (att.type) {
              AttachmentTypes.IMAGE -> MessageImageThumbnail(pathOrUri = att.localPath)
              AttachmentTypes.PDF,
              AttachmentTypes.AUDIO,
              AttachmentTypes.VIDEO,
              AttachmentTypes.ZIP,
              AttachmentTypes.TEXT -> MessageFileAttachmentChip(attachment = att)
            }
          }
        } else if (!legacyImageUri.isNullOrBlank()) {
          MessageImageThumbnail(pathOrUri = legacyImageUri)
        }

        if (content.isNotBlank()) {
          Text(
            text = content,
            style = MaterialTheme.typography.bodyLarge,
            color = vedColors.onUserBubble,
          )
        }
      }
    }

    if (onEdit != null || onBranch != null) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        if (onEdit != null) {
          IconButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onEdit()
            },
            enabled = canEdit,
            modifier = Modifier.size(48.dp).testTag("edit_message_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Edit,
              contentDescription = stringResource(R.string.cd_edit_message),
              tint =
                if (canEdit) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
              modifier = Modifier.size(16.dp),
            )
          }
        }
        if (onBranch != null) {
          IconButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onBranch()
            },
            enabled = canEdit,
            modifier = Modifier.size(48.dp).testTag("branch_message_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.CallSplit,
              contentDescription = stringResource(R.string.cd_branch_conversation),
              tint =
                if (canEdit) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
              modifier = Modifier.size(16.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun MessageImageThumbnail(pathOrUri: String) {
  val context = LocalContext.current
  val bitmap by
    produceState<Bitmap?>(initialValue = null, key1 = pathOrUri) {
      value = ImageProcessor.loadThumbnailBitmap(context, pathOrUri, maxPx = 640)
    }

  val loaded = bitmap
  if (loaded != null) {
    Image(
      bitmap = loaded.asImageBitmap(),
      contentDescription = stringResource(R.string.cd_attached_image),
      contentScale = ContentScale.Crop,
      modifier =
        Modifier.fillMaxWidth()
          .heightIn(max = 220.dp)
          .clip(RoundedCornerShape(12.dp))
          .testTag("user_message_image"),
    )
  }
}

@Composable
private fun MessageFileAttachmentChip(attachment: MessageAttachmentEntity) {
  val icon =
    when (attachment.type) {
      AttachmentTypes.PDF -> Icons.Outlined.PictureAsPdf
      AttachmentTypes.AUDIO -> Icons.Outlined.MusicNote
      AttachmentTypes.VIDEO -> Icons.Outlined.Videocam
      AttachmentTypes.ZIP -> Icons.Outlined.FolderZip
      else -> Icons.Outlined.Description
    }
  val badgeText =
    when (attachment.type) {
      AttachmentTypes.PDF -> stringResource(R.string.chat_attachment_pdf_badge)
      AttachmentTypes.AUDIO -> stringResource(R.string.chat_attachment_audio_badge)
      AttachmentTypes.VIDEO -> stringResource(R.string.chat_attachment_video_badge)
      AttachmentTypes.ZIP -> stringResource(R.string.chat_attachment_zip_badge)
      else -> null
    }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
    modifier = Modifier.fillMaxWidth().testTag("user_message_file_chip"),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(18.dp),
      )
      Text(
        text = attachment.displayName,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      if (badgeText != null) {
        Surface(
          shape = RoundedCornerShape(6.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
        ) {
          Text(
            text = badgeText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantMessageBlock(
  content: String,
  modelId: String?,
  activeSkillName: String?,
  isError: Boolean,
  isStreaming: Boolean,
  thinkingStatusText: String? = null,
  isTakingLonger: Boolean = false,
  canRegenerate: Boolean,
  completionTokens: Int?,
  onRegenerate: () -> Unit,
  isSpeaking: Boolean = false,
  onToggleSpeak: (() -> Unit)? = null,
  onBranch: (() -> Unit)? = null,
  createdSkillName: String? = null,
  onOpenCreatedSkill: (() -> Unit)? = null,
  onExportCode: ((language: String, code: String) -> Unit)? = null,
  usedWebSearch: Boolean = false,
  webSearchSourcesJson: String? = null,
  usedCodeExecution: Boolean = false,
  codeExecutionJson: String? = null,
  modifier: Modifier = Modifier,
) {
  val clipboard = LocalClipboardManager.current
  val haptic = LocalHapticFeedback.current
  var copied by remember { mutableStateOf(false) }
  val modelDisplayName = remember(modelId) { modelId?.substringAfterLast('/') }
  val webSearchSources =
    remember(usedWebSearch, webSearchSourcesJson) {
      if (usedWebSearch) ToolPromptHelper.decodeWebSearchSources(webSearchSourcesJson)
      else emptyList()
    }
  val codeExecutionRecord =
    remember(usedCodeExecution, codeExecutionJson) {
      if (usedCodeExecution) ToolPromptHelper.decodeCodeExecutionRecord(codeExecutionJson)
      else null
    }

  LaunchedEffect(copied) {
    if (copied) {
      delay(1600)
      copied = false
    }
  }

  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    // Subtle speaker header + optional skill pill
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      VedBrandMark(modifier = Modifier.size(18.dp))
      Text(
        text = stringResource(R.string.app_name),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurface,
      )
      if (!modelDisplayName.isNullOrBlank()) {
        Text(
          text = modelDisplayName,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
      }
      if (!activeSkillName.isNullOrBlank()) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
          modifier = Modifier.testTag("message_skill_pill"),
        ) {
          Text(
            text = stringResource(R.string.chat_skill_pill, activeSkillName),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
          )
        }
      }
    }

    // Body
    if (content.isBlank() && isStreaming) {
      ThinkingIndicator(
        thinkingStatusText = thinkingStatusText,
        isTakingLonger = isTakingLonger,
        modifier = Modifier.padding(vertical = 2.dp),
      )
    } else if (isError) {
      Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(
          text = content,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.padding(14.dp),
        )
      }
    } else {
      MarkdownText(
        markdown = content,
        isStreaming = isStreaming,
        textColor = MaterialTheme.colorScheme.onSurface,
        onExportCode = if (!isStreaming) onExportCode else null,
        modifier = Modifier.fillMaxWidth(),
      )
    }

    if (!isStreaming && codeExecutionRecord != null) {
      SandboxExecutionCard(record = codeExecutionRecord)
    }

    if (!isStreaming && usedWebSearch) {
      WebSearchSourcesPill(sources = webSearchSources)
    }

    // Message actions & token usage indicator
    if (!isStreaming && content.isNotBlank()) {
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.Center,
      ) {
        TextButton(
          onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            clipboard.setText(AnnotatedString(content))
            copied = true
          },
          modifier = Modifier.heightIn(min = 48.dp).testTag("copy_message_button"),
        ) {
          Icon(
            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = stringResource(R.string.cd_copy_message),
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text =
              if (copied) stringResource(R.string.action_copied)
              else stringResource(R.string.action_copy),
            style = MaterialTheme.typography.labelMedium,
          )
        }

        if (onToggleSpeak != null && !isError) {
          TextButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onToggleSpeak()
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("tts_message_button"),
          ) {
            Icon(
              imageVector =
                if (isSpeaking) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
              contentDescription =
                if (isSpeaking) stringResource(R.string.cd_stop_speaking)
                else stringResource(R.string.cd_read_aloud),
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text =
                if (isSpeaking) stringResource(R.string.action_stop_speaking)
                else stringResource(R.string.action_speak),
              style = MaterialTheme.typography.labelMedium,
            )
          }
        }

        if (onBranch != null) {
          TextButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onBranch()
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("branch_message_button"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.CallSplit,
              contentDescription = stringResource(R.string.cd_branch_conversation),
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.action_branch),
              style = MaterialTheme.typography.labelMedium,
            )
          }
        }

        if (canRegenerate) {
          TextButton(
            onClick = {
              haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              onRegenerate()
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("regenerate_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Refresh,
              contentDescription = stringResource(R.string.cd_regenerate),
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.action_regenerate),
              style = MaterialTheme.typography.labelMedium,
            )
          }
        }

        if (completionTokens != null && completionTokens > 0) {
          Text(
            text = stringResource(R.string.message_tokens_count, completionTokens),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            modifier =
              Modifier.align(Alignment.CenterVertically)
                .padding(horizontal = 8.dp)
                .testTag("message_token_count"),
          )
        }
      }
    }

    if (!isStreaming && !createdSkillName.isNullOrBlank()) {
      Surface(
        onClick = { onOpenCreatedSkill?.invoke() },
        enabled = onOpenCreatedSkill != null,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("created_skill_banner"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(
            imageVector = Icons.Outlined.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = stringResource(R.string.chat_skill_created_banner, createdSkillName),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          if (onOpenCreatedSkill != null) {
            Text(
              text = stringResource(R.string.chat_skill_created_tap_hint),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.primary,
            )
            Icon(
              imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ThinkingIndicator(
  thinkingStatusText: String? = null,
  isTakingLonger: Boolean = false,
  modifier: Modifier = Modifier,
) {
  val transition = rememberInfiniteTransition(label = "thinking_dots")
  val dotColor = MaterialTheme.colorScheme.onSurfaceVariant
  val liveStatus = thinkingStatusText?.takeIf { it.isNotBlank() }

  Column(
    modifier = modifier.testTag("thinking_indicator"),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (liveStatus != null) {
        AnimatedContent(
          targetState = liveStatus,
          transitionSpec = {
            (fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 4 }) togetherWith
              (fadeOut(tween(150)) + slideOutVertically(tween(150)) { -it / 4 })
          },
          label = "thinking_live_status",
          modifier = Modifier.weight(1f, fill = false),
        ) { statusLabel ->
          Text(
            text = statusLabel,
            style = MaterialTheme.typography.bodyMedium,
            color = dotColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("thinking_live_status_text"),
          )
        }
      } else {
        Text(
          text = stringResource(R.string.chat_thinking),
          style = MaterialTheme.typography.bodyMedium,
          color = dotColor,
        )
      }
      Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(3) { index ->
          val alpha by
            transition.animateFloat(
              initialValue = 0.25f,
              targetValue = 0.95f,
              animationSpec =
                infiniteRepeatable(
                  animation = tween(durationMillis = 600, delayMillis = index * 160),
                  repeatMode = RepeatMode.Reverse,
                ),
              label = "thinking_dot_$index",
            )
          Box(
            modifier =
              Modifier.size(5.dp).alpha(alpha).clip(CircleShape).background(dotColor)
          )
        }
      }
    }

    if (isTakingLonger) {
      Text(
        text = stringResource(R.string.chat_thinking_slow_notice),
        style = MaterialTheme.typography.bodySmall,
        color = dotColor.copy(alpha = 0.78f),
        modifier = Modifier.testTag("thinking_slow_notice"),
      )
    }
  }
}

@Composable
private fun WebSearchSourcesPill(
  sources: List<WebSearchResult>,
  modifier: Modifier = Modifier,
) {
  var expanded by remember { mutableStateOf(false) }
  val uriHandler = LocalUriHandler.current
  val haptic = LocalHapticFeedback.current

  Column(
    modifier = modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Surface(
      onClick = {
        if (sources.isNotEmpty()) {
          haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
          expanded = !expanded
        }
      },
      shape = RoundedCornerShape(14.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      modifier = Modifier.heightIn(min = 36.dp).testTag("web_search_pill"),
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = stringResource(R.string.chat_searched_web_pill),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
        if (sources.isNotEmpty()) {
          Text(
            text = stringResource(R.string.chat_web_sources_count, sources.size),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = stringResource(R.string.cd_expand_sources),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
          )
        }
      }
    }

    AnimatedVisibility(visible = expanded && sources.isNotEmpty()) {
      Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag("web_search_sources_list"),
      ) {
        Column(
          modifier = Modifier.padding(vertical = 6.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          sources.forEachIndexed { index, source ->
            Surface(
              onClick = {
                runCatching { uriHandler.openUri(source.url) }
              },
              color = Color.Transparent,
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(min = 48.dp)
                  .testTag("web_search_source_$index"),
            ) {
              Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = source.title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  Text(
                    text = source.url,
                    style =
                      MaterialTheme.typography.labelSmall.copy(
                        textDecoration = TextDecoration.Underline
                      ),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
                Icon(
                  imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                  contentDescription = null,
                  tint = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.size(15.dp),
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
private fun SandboxExecutionCard(
  record: CodeExecutionRecord,
  modifier: Modifier = Modifier,
) {
  val clipboard = LocalClipboardManager.current
  val haptic = LocalHapticFeedback.current
  val vedColors = LocalVedColors.current
  var copied by remember { mutableStateOf(false) }

  LaunchedEffect(copied) {
    if (copied) {
      delay(1600)
      copied = false
    }
  }

  val highlightedCode =
    remember(record.code, record.language, vedColors.syntax) {
      CodeSyntaxHighlighter.highlight(
        code = record.code,
        language = record.language,
        colors = vedColors.syntax,
      )
    }

  val terminalBg = Color(0xFF0D1117)
  val terminalHeaderBg = Color(0xFF161B22)
  val terminalStdoutColor = Color(0xFFE6EDF3)
  val terminalStderrColor = Color(0xFFFF7B72)
  val terminalMutedColor = Color(0xFF8B949E)
  val exitSuccessColor = Color(0xFF3FB950)

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = vedColors.codeBackground,
    tonalElevation = 1.dp,
    modifier = modifier.fillMaxWidth().testTag("sandbox_execution_card"),
  ) {
    Column {
      Row(
        modifier =
          Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f))
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = MaterialTheme.colorScheme.primaryContainer,
          modifier = Modifier.testTag("sandbox_execution_badge"),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Terminal,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimaryContainer,
              modifier = Modifier.size(13.dp),
            )
            Text(
              text = stringResource(R.string.chat_sandbox_badge),
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
          }
        }

        Text(
          text = record.language.lowercase(),
          style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.weight(1f))

        Surface(
          shape = RoundedCornerShape(6.dp),
          color =
            if (record.exitCode == 0) exitSuccessColor.copy(alpha = 0.16f)
            else MaterialTheme.colorScheme.errorContainer,
        ) {
          Text(
            text = "exit ${record.exitCode}",
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
            color =
              if (record.exitCode == 0) exitSuccessColor else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }

        IconButton(
          onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            clipboard.setText(AnnotatedString(record.code))
            copied = true
          },
          modifier = Modifier.testTag("copy_sandbox_code_button"),
        ) {
          Icon(
            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = stringResource(R.string.cd_copy_message),
            tint =
              if (copied) MaterialTheme.colorScheme.primary
              else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
          )
        }
      }

      Box(
        modifier =
          Modifier.fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp)
      ) {
        Text(
          text = highlightedCode,
          style =
            MaterialTheme.typography.bodyMedium.copy(
              fontFamily = JetBrainsMonoFontFamily,
              fontSize = 12.5.sp,
              lineHeight = 18.sp,
            ),
          color = MaterialTheme.colorScheme.onSurface,
        )
      }

      HorizontalDivider(color = terminalHeaderBg)

      Column(
        modifier =
          Modifier.fillMaxWidth()
            .background(terminalBg)
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag("sandbox_terminal_output"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        if (record.stdout.isBlank() && record.stderr.isBlank()) {
          Text(
            text = stringResource(R.string.chat_sandbox_terminal_empty),
            style =
              MaterialTheme.typography.bodySmall.copy(
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 12.sp,
              ),
            color = terminalMutedColor,
          )
        } else {
          if (record.stdout.isNotBlank()) {
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
              Text(
                text = record.stdout,
                style =
                  MaterialTheme.typography.bodySmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                  ),
                color = terminalStdoutColor,
              )
            }
          }
          if (record.stderr.isNotBlank()) {
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
              Text(
                text = record.stderr,
                style =
                  MaterialTheme.typography.bodySmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                  ),
                color = terminalStderrColor,
              )
            }
          }
        }
      }
    }
  }
}
