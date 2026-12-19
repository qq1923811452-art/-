@file:Suppress("FunctionNaming", "LongMethod", "LongParameterList", "MagicNumber")

package com.mistbell.tavern.v3.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernFrostedSurface
import com.mistbell.tavern.v3.ui.tavern.TavernPalette

private val COMPOSER_SHAPE = RoundedCornerShape(26.dp)
private val ATTACHMENT_CHIP_SHAPE = RoundedCornerShape(14.dp)
private val RECORDING_ACCENT = Color(0xFFE5536A)

/**
 * Composer dock with optional multimodal image picker and 16 kHz WAV voice note controls.
 */
@Composable
internal fun ChatMessageComposerInput(
    draft: String,
    enabled: Boolean,
    onDraftChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    pendingAttachments: List<ChatMediaAttachment> = emptyList(),
    isRecordingVoice: Boolean = false,
    onPickImage: (() -> Unit)? = null,
    onToggleVoiceRecord: (() -> Unit)? = null,
    onRemoveAttachment: ((attachmentId: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (pendingAttachments.isNotEmpty()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pendingAttachments.forEach { attachment ->
                    PendingAttachmentChip(
                        attachment = attachment,
                        filesDir = context.filesDir,
                        onRemove = { onRemoveAttachment?.invoke(attachment.id) },
                    )
                }
            }
        }
        TavernFrostedSurface(modifier = Modifier.fillMaxWidth(), shape = COMPOSER_SHAPE) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onPickImage != null) {
                    val canAttachMore =
                        pendingAttachments.size < ChatMediaAttachmentIndexStore.MAX_ATTACHMENTS_PER_MESSAGE
                    ComposerMediaBadgeButton(
                        label = "图",
                        enabled = enabled && !isRecordingVoice && canAttachMore,
                        highlighted = false,
                        onClick = onPickImage,
                    )
                }
                if (onToggleVoiceRecord != null) {
                    val canAttachMore =
                        pendingAttachments.size < ChatMediaAttachmentIndexStore.MAX_ATTACHMENTS_PER_MESSAGE
                    ComposerMediaBadgeButton(
                        label = if (isRecordingVoice) "停" else "音",
                        enabled = enabled && (isRecordingVoice || canAttachMore),
                        highlighted = isRecordingVoice,
                        onClick = onToggleVoiceRecord,
                    )
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    placeholder = { Text(if (isRecordingVoice) "正在录制语音，点击“停”结束…" else "输入消息…") },
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    minLines = 1,
                    maxLines = 4,
                    shape = COMPOSER_SHAPE,
                    textStyle =
                        androidx.compose.material3.LocalTextStyle.current.copy(
                            textAlign = TextAlign.Start,
                            color = TavernPalette.TextPrimary,
                        ),
                    colors =
                        OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                            disabledBorderColor = Color.Transparent,
                            cursorColor = TavernPalette.Purple,
                            focusedTextColor = TavernPalette.TextPrimary,
                            unfocusedTextColor = TavernPalette.TextPrimary,
                            focusedPlaceholderColor = TavernPalette.TextTertiary,
                            unfocusedPlaceholderColor = TavernPalette.TextTertiary,
                        ),
                )
            }
        }
    }
}

@Composable
private fun ComposerMediaBadgeButton(
    label: String,
    enabled: Boolean,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val bgColor =
        when {
            highlighted -> RECORDING_ACCENT.copy(alpha = 0.85f)
            enabled -> TavernPalette.Purple.copy(alpha = 0.24f)
            else -> Color.White.copy(alpha = 0.08f)
        }
    val textColor =
        when {
            highlighted -> Color.White
            enabled -> TavernPalette.TextPrimary
            else -> TavernPalette.TextTertiary
        }
    Box(
        modifier =
            Modifier
                .padding(horizontal = 3.dp)
                .size(32.dp)
                .clip(CircleShape)
                .background(bgColor)
                .border(1.dp, Color.White.copy(alpha = if (highlighted) 0.55f else 0.16f), CircleShape)
                .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun PendingAttachmentChip(
    attachment: ChatMediaAttachment,
    filesDir: java.io.File,
    onRemove: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .clip(ATTACHMENT_CHIP_SHAPE)
                .background(Color(0xB8211536))
                .border(1.dp, Color(0x4AD8B4FE), ATTACHMENT_CHIP_SHAPE)
                .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (attachment.kind == ChatMediaKind.IMAGE) {
            val initialThumb =
                remember(attachment.fileName) {
                    ChatMediaThumbnailMemory.peek(attachment.fileName, 160)
                }
            val thumb by produceState<ImageBitmap?>(initialValue = initialThumb, key1 = attachment.fileName) {
                if (value == null) {
                    value = loadChatMediaThumbnail(filesDir, attachment.fileName, maxDimensionPx = 160)
                }
            }
            if (thumb != null) {
                Image(
                    bitmap = thumb!!,
                    contentDescription = "待发送图片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)),
                )
            }
            Text("图片", color = TavernPalette.TextPrimary, fontSize = 12.sp)
        } else {
            val sec = ((attachment.durationMillis + 500L) / 1_000L).coerceAtLeast(1L)
            Text("语音 ${sec}s", color = TavernPalette.Gold, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        Text(
            text = "×",
            color = TavernPalette.TextTertiary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.clickable(onClick = onRemove).padding(horizontal = 2.dp),
        )
    }
}
