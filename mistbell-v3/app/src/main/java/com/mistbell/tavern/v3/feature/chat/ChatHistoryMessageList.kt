// Bubble colours and spacing are visual tokens; every literal below is named so the composables read declaratively.
@file:Suppress("MagicNumber", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mistbell.tavern.v3.ui.CharacterAvatar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders the conversation as tavern-style chat bubbles without changing the message rules.
 *
 * User turns align right with a compact avatar; assistant turns align left with a circular initial
 * avatar, the speaker name, a timestamp and the same variant/regenerate actions as before.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ColumnScope.ChatHistoryMessageList(
    history: List<ChatLine>,
    busy: Boolean,
    listState: LazyListState,
    onSelectVariant: (messageId: String, index: Int) -> Unit = { _, _ -> },
    onMessageLongPress: (ChatLine) -> Unit = {},
    assistantAvatarFileName: String? = null,
) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(MESSAGE_SPACING),
    ) {
        itemsIndexed(history, key = { _, line -> line.id }) { _, line ->
            ChatMessageRow(
                line = line,
                busy = busy,
                onSelectVariant = onSelectVariant,
                onMessageLongPress = onMessageLongPress,
                assistantAvatarFileName = assistantAvatarFileName,
            )
        }
    }
}

@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun ChatMessageRow(
    line: ChatLine,
    busy: Boolean,
    onSelectVariant: (messageId: String, index: Int) -> Unit,
    onMessageLongPress: (ChatLine) -> Unit,
    assistantAvatarFileName: String?,
) {
    val isUser = line.role == ROLE_USER
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val bubbleMaxWidth = maxWidth * BUBBLE_MAX_WIDTH_FRACTION
        Column(modifier = Modifier.fillMaxWidth()) {
            // Identity sits on its own line so the transcript block below can use the full width.
            MessageHeader(line = line, isUser = isUser, avatarFileName = assistantAvatarFileName)
            Spacer(Modifier.height(HEADER_GAP))
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Column(
                    modifier = if (isUser) Modifier.widthIn(max = bubbleMaxWidth) else Modifier.fillMaxWidth(),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    ChatBubble(
                        line = line,
                        busy = busy,
                        onSelectVariant = onSelectVariant,
                        onMessageLongPress = onMessageLongPress,
                    )
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun MessageHeader(
    line: ChatLine,
    isUser: Boolean,
    avatarFileName: String?,
) {
    val time = rememberMessageTime(line.createdAtEpochMillis)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        if (!isUser) {
            MessageAvatar(
                name = speakerLabel(line),
                avatarFileName = avatarFileName,
                isUser = false,
            )
            Spacer(Modifier.width(NAME_TIME_SPACING))
            Text(
                text = speakerLabel(line),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = SPEAKER_NAME_COLOR,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (time.isNotEmpty()) {
                Spacer(Modifier.width(NAME_TIME_SPACING))
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = TIME_TEXT_COLOR,
                )
            }
        } else {
            if (time.isNotEmpty()) {
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = TIME_TEXT_COLOR,
                )
                Spacer(Modifier.width(NAME_TIME_SPACING))
            }
            Text(
                text = USER_DISPLAY_NAME,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = SPEAKER_NAME_COLOR,
                maxLines = 1,
            )
            Spacer(Modifier.width(NAME_TIME_SPACING))
            MessageAvatar(name = USER_DISPLAY_NAME, avatarFileName = null, isUser = true)
        }
    }
}

@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun ChatBubble(
    line: ChatLine,
    busy: Boolean,
    onSelectVariant: (messageId: String, index: Int) -> Unit,
    onMessageLongPress: (ChatLine) -> Unit,
) {
    val isUser = line.role == ROLE_USER
    val rawText = messageText(line = line, busy = busy)
    val (thinking, body) = if (isUser) null to rawText else ChatMessageRichText.splitThinking(rawText)
    val thinkingText = thinking?.takeIf(String::isNotBlank)
    var thinkingExpanded by remember(line.id, body.isEmpty(), busy) {
        mutableStateOf(!isUser && body.isEmpty() && busy)
    }
    val shape = bubbleShape(isUser)
    Column(
        modifier =
            Modifier
                .clip(shape)
                .background(if (isUser) USER_BUBBLE_BRUSH else ASSISTANT_BUBBLE_BRUSH)
                .border(
                    width = BUBBLE_BORDER_WIDTH,
                    color = if (isUser) USER_BORDER_COLOR else ASSISTANT_BORDER_COLOR,
                    shape = shape,
                )
                .pointerInput(line, busy) {
                    detectTapGestures(onLongPress = { onMessageLongPress(line) })
                }
                .padding(horizontal = BUBBLE_PADDING_HORIZONTAL, vertical = BUBBLE_PADDING_VERTICAL),
    ) {
        if (thinkingText != null) {
            Text(
                text = if (thinkingExpanded) THINKING_EXPANDED_LABEL else THINKING_COLLAPSED_LABEL,
                style = MaterialTheme.typography.labelSmall,
                color = THINKING_LABEL_COLOR,
                modifier = Modifier.clickable { thinkingExpanded = !thinkingExpanded },
            )
            if (thinkingExpanded) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(top = THINKING_TEXT_GAP, bottom = 6.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x38120A1B))
                            .border(1.dp, Color(0x339B6BFF), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = thinkingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = THINKING_TEXT_COLOR,
                    )
                }
            }
        }
        if (line.attachments.isNotEmpty()) {
            ChatBubbleAttachments(
                attachments = line.attachments,
                modifier = Modifier.padding(bottom = if (body.isNotBlank()) 8.dp else 0.dp),
            )
        }
        Text(
            text = ChatMessageRichText.formatMarkdown(body),
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 23.sp),
            color = BUBBLE_TEXT_COLOR,
        )
        MessageActions(
            line = line,
            onSelectVariant = onSelectVariant,
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun MessageActions(
    line: ChatLine,
    onSelectVariant: (messageId: String, index: Int) -> Unit,
) {
    if (line.variants.size > 1) {
        SwipeControls(
            index = line.activeVariant,
            total = line.variants.size,
            onPrevious = { onSelectVariant(line.id, line.activeVariant - 1) },
            onNext = { onSelectVariant(line.id, line.activeVariant + 1) },
            modifier =
                Modifier
                    .padding(top = VARIANT_TOP_SPACING)
                    .clip(RoundedCornerShape(VARIANT_RADIUS))
                    .background(VARIANT_SURFACE_COLOR)
                    .padding(horizontal = VARIANT_HORIZONTAL_PADDING),
        )
    }
}

@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun ChatBubbleAttachments(
    attachments: List<ChatMediaAttachment>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activePlayingId by WavVoiceNotePlayer.playingAttachmentId.collectAsStateWithLifecycle()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        attachments.forEach { attachment ->
            when (attachment.kind) {
                ChatMediaKind.IMAGE -> {
                    val initialBitmap =
                        remember(attachment.fileName) {
                            ChatMediaThumbnailMemory.peek(attachment.fileName, 640)
                        }
                    val bitmap by produceState<ImageBitmap?>(
                        initialValue = initialBitmap,
                        key1 = attachment.fileName,
                    ) {
                        if (value == null) {
                            value = loadChatMediaThumbnail(context.filesDir, attachment.fileName, maxDimensionPx = 640)
                        }
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap!!,
                            contentDescription = "聊天图片",
                            contentScale = ContentScale.Fit,
                            modifier =
                                Modifier
                                    .widthIn(max = 200.dp)
                                    .heightIn(max = 240.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                        )
                    } else {
                        Text(
                            text = "[图片附件]",
                            style = MaterialTheme.typography.labelMedium,
                            color = THINKING_LABEL_COLOR,
                        )
                    }
                }
                ChatMediaKind.AUDIO -> {
                    val sec = ((attachment.durationMillis + 500L) / 1_000L).coerceAtLeast(1L)
                    val isPlaying = activePlayingId == attachment.id
                    Row(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(VARIANT_SURFACE_COLOR)
                                .border(1.dp, ASSISTANT_BORDER_COLOR, RoundedCornerShape(12.dp))
                                .clickable {
                                    if (isPlaying) {
                                        WavVoiceNotePlayer.stop()
                                    } else {
                                        val file =
                                            ChatMediaStore(ChatMediaStore.directoryOf(context.filesDir))
                                                .resolveFile(attachment.fileName)
                                        if (file != null) {
                                            WavVoiceNotePlayer.play(attachment.id, file)
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (isPlaying) "■ 停止播放 · 语音 ${sec}s" else "▶ 语音 ${sec}s",
                            style = MaterialTheme.typography.labelMedium,
                            color = SPEAKER_NAME_COLOR,
                        )
                    }
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun MessageAvatar(
    name: String,
    avatarFileName: String?,
    isUser: Boolean,
) {
    if (!isUser && avatarFileName != null) {
        CharacterAvatar(name = name, avatarFileName = avatarFileName, size = ASSISTANT_AVATAR_SIZE)
        return
    }
    Box(
        modifier =
            Modifier
                .size(if (isUser) USER_AVATAR_SIZE else ASSISTANT_AVATAR_SIZE)
                .clip(CircleShape)
                .background(if (isUser) USER_AVATAR_COLOR else ASSISTANT_AVATAR_COLOR),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.trim().firstOrNull()?.toString() ?: AVATAR_FALLBACK_INITIAL,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (isUser) USER_AVATAR_TEXT_COLOR else ASSISTANT_AVATAR_TEXT_COLOR,
        )
    }
}

@Composable
private fun rememberMessageTime(epochMillis: Long): String =
    remember(epochMillis) {
        if (epochMillis <= 0L) {
            ""
        } else {
            SimpleDateFormat(TIME_PATTERN, Locale.getDefault()).format(Date(epochMillis))
        }
    }

private fun speakerLabel(line: ChatLine): String {
    if (line.role == ROLE_USER) {
        return USER_DISPLAY_NAME
    }
    return line.speakerName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SPEAKER_NAME
}

private fun messageText(
    line: ChatLine,
    busy: Boolean,
): String =
    line.activeContent.ifBlank {
        when {
            busy && line.role == ROLE_ASSISTANT -> "正在生成……"
            line.deliveryState == PersistedChatMessage.DeliveryState.PENDING ->
                "上次回复未完成，可重新发送。"
            line.deliveryState == PersistedChatMessage.DeliveryState.FAILED &&
                line.role == ROLE_ASSISTANT ->
                "上次回复未完成，未生成完整回答。"
            else -> ""
        }
    }

private fun bubbleShape(isUser: Boolean): RoundedCornerShape =
    if (isUser) {
        RoundedCornerShape(
            topStart = BUBBLE_RADIUS,
            topEnd = BUBBLE_TAIL_RADIUS,
            bottomEnd = BUBBLE_RADIUS,
            bottomStart = BUBBLE_RADIUS,
        )
    } else {
        RoundedCornerShape(
            topStart = BUBBLE_TAIL_RADIUS,
            topEnd = BUBBLE_RADIUS,
            bottomEnd = BUBBLE_RADIUS,
            bottomStart = BUBBLE_RADIUS,
        )
    }

private const val ROLE_USER = "user"
private const val ROLE_ASSISTANT = "assistant"
private const val USER_DISPLAY_NAME = "你"
private const val DEFAULT_SPEAKER_NAME = "Mistbell"
private const val AVATAR_FALLBACK_INITIAL = "?"
private const val TIME_PATTERN = "HH:mm"

private val MESSAGE_SPACING = 8.dp
private val HEADER_GAP = 4.dp
private val NAME_TIME_SPACING = 8.dp
private val ASSISTANT_AVATAR_SIZE = 40.dp
private val USER_AVATAR_SIZE = 30.dp
private const val BUBBLE_MAX_WIDTH_FRACTION = 0.86f
private val BUBBLE_RADIUS = 18.dp
private val BUBBLE_TAIL_RADIUS = 4.dp
private val BUBBLE_BORDER_WIDTH = 1.dp
private val BUBBLE_PADDING_HORIZONTAL = 14.dp
private val BUBBLE_PADDING_VERTICAL = 9.dp
private val VARIANT_TOP_SPACING = 4.dp
private val VARIANT_RADIUS = 12.dp
private val VARIANT_HORIZONTAL_PADDING = 4.dp

private val ASSISTANT_BUBBLE_BRUSH =
    Brush.verticalGradient(listOf(Color(0x78281B40), Color(0x66140B22)))
private val USER_BUBBLE_BRUSH =
    Brush.verticalGradient(listOf(Color(0x824B3424), Color(0x6E26170F)))
private val ASSISTANT_BORDER_COLOR =
    Color(0x36C8B6E8)
private val USER_BORDER_COLOR =
    Color(0x40F2C894)
private val BUBBLE_TEXT_COLOR = Color(0xFFF7F0E6)
private val SPEAKER_NAME_COLOR = Color(0xFFE9C98F)
private val TIME_TEXT_COLOR = Color(0xB3F7F0E6)
private val ASSISTANT_AVATAR_COLOR = Color(0xFF57406B)
private val ASSISTANT_AVATAR_TEXT_COLOR = Color(0xFFF4E9FF)
private val USER_AVATAR_COLOR = Color(0xFF7A5A3C)
private val USER_AVATAR_TEXT_COLOR = Color(0xFFFFF2E0)
private val VARIANT_SURFACE_COLOR = Color(0xB32A1B3D)
private const val THINKING_COLLAPSED_LABEL = "思考过程 ▸"
private const val THINKING_EXPANDED_LABEL = "思考过程 ▾"
private val THINKING_LABEL_COLOR = Color(0xFFD8B4FE)
private val THINKING_TEXT_COLOR = Color(0xB3F7F0E6)
private val THINKING_TEXT_GAP = 4.dp
