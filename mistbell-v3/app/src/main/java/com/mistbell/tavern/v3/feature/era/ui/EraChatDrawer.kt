@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
    "UnusedParameter",
    "MatchingDeclarationName",
    "FunctionNaming",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.chat.ChatMessageRichText
import com.mistbell.tavern.v3.feature.chat.PersistedChatMessage
import com.mistbell.tavern.v3.feature.era.chat.EraChatMessageItem
import com.mistbell.tavern.v3.feature.era.chat.EraChatUiState
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

internal data class EraDrawerMember(
    val id: String,
    val name: String,
    val isCompanion: Boolean,
)

internal enum class EraDrawerTab(val label: String) {
    AI_GROUP("💬 群聊"),
    KOJO_STORY("📖 口上剧情"),
    ENGINE_LOG("📜 引擎台词"),
    PROMPT_PREVIEW("👁 提示词"),
}

/**
 * Era 独立右侧磨砂琉璃多人群聊抽屉：
 * - 顶部集成：`📖口上`（原版个人口上注入）、`4K/8K/14K`（专属上下文裁剪档位）、`🔄同步`（舞台指令即时接话）、`⚡动作`；
 * - 支持在场角色 `@点名` 与 `✦ 接话` 轮流互动。
 */
@Composable
internal fun EraChatDrawer(
    uiState: EraChatUiState,
    members: List<EraDrawerMember>,
    spokenEngineLines: List<TurnDisplayLine>,
    allowsAiActions: Boolean,
    isLandscape: Boolean,
    onSelectSpeaker: (String?) -> Unit,
    onSend: (String) -> Unit,
    onTriggerNextSpeaker: () -> Unit,
    onStop: () -> Unit,
    onToggleAiActions: (Boolean) -> Unit,
    onToggleAutoReact: (Boolean) -> Unit = {},
    onToggleKojo: (Boolean) -> Unit = {},
    onCycleBudgetTier: () -> Unit = {},
    onPickCommand: (TurnButtonItem) -> Unit,
    onClearBranch: () -> Unit,
    onClose: () -> Unit,
    onRequestPromptPreview: () -> Unit = {},
    onCycleReplyLength: () -> Unit = {},
    initialTab: EraDrawerTab = EraDrawerTab.AI_GROUP,
    gameDir: String? = null,
    currentTargetName: String? = null,
    kojoStoryLines: List<TurnDisplayLine> = spokenEngineLines,
) {
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    val lastMsgContentLen = uiState.messages.lastOrNull()?.content?.length ?: 0
    LaunchedEffect(activeTab) {
        if (activeTab == EraDrawerTab.PROMPT_PREVIEW) {
            onRequestPromptPreview()
        }
    }

    LaunchedEffect(uiState.messages.size, lastMsgContentLen, activeTab) {
        if (activeTab == EraDrawerTab.AI_GROUP && uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x4206030D))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .then(
                        if (isLandscape) {
                            Modifier.fillMaxWidth(0.48f).widthIn(min = 330.dp, max = 460.dp)
                        } else {
                            Modifier.fillMaxWidth(0.92f)
                        },
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
            color = Color(0xDF130D22),
            border = BorderStroke(0.85.dp, Color(0x88E5C170)),
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DrawerHeaderBar(
                    activeTab = activeTab,
                    messageCount = uiState.messages.size,
                    aiActionsEnabled = uiState.aiActionsEnabled,
                    autoReactEnabled = uiState.autoReactToStageCommands,
                    kojoEnabled = uiState.kojoEnabled,
                    budgetLabel = uiState.budgetTier.shortLabel,
                    replyLengthLabel = uiState.replyLengthPreset.chipLabel,
                    onCycleReplyLength = onCycleReplyLength,
                    allowsAiActions = allowsAiActions,
                    branchLabel = uiState.branch?.label ?: "主线",
                    statusHint = uiState.statusHint,
                    onTabChange = { activeTab = it },
                    onToggleAiActions = { onToggleAiActions(!uiState.aiActionsEnabled) },
                    onToggleAutoReact = { onToggleAutoReact(!uiState.autoReactToStageCommands) },
                    onToggleKojo = { onToggleKojo(!uiState.kojoEnabled) },
                    onCycleBudgetTier = onCycleBudgetTier,
                    onClearBranch = onClearBranch,
                    onClose = onClose,
                )

                if (activeTab == EraDrawerTab.AI_GROUP && members.isNotEmpty()) {
                    DrawerMemberStrip(
                        members = members,
                        selectedId = uiState.selectedSpeakerId,
                        busy = uiState.busy,
                        onSelect = { id ->
                            val next = if (uiState.selectedSpeakerId == id) null else id
                            onSelectSpeaker(next)
                        },
                        onNextSpeaker = onTriggerNextSpeaker,
                    )
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (activeTab) {
                        EraDrawerTab.AI_GROUP -> {
                            if (uiState.messages.isEmpty()) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "直接输入聊天，或用 @角色名 点名在场角色发言",
                                        color = Color(0xFF9C93AE),
                                        fontSize = 11.5.sp,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(uiState.messages, key = { it.id }) { item ->
                                        EraChatBubbleRow(
                                            item = item,
                                            busy = uiState.busy,
                                            onPickCommand = onPickCommand,
                                        )
                                    }
                                }
                            }
                        }
                        EraDrawerTab.KOJO_STORY -> {
                            EraKojoStoryPanel(
                                gameDir = gameDir,
                                members = members,
                                currentTargetName = currentTargetName,
                                kojoStoryLines = kojoStoryLines,
                            )
                        }
                        EraDrawerTab.ENGINE_LOG -> {
                            if (spokenEngineLines.isEmpty()) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "暂无引擎剧情台词记录",
                                        color = Color(0xFF9C93AE),
                                        fontSize = 11.5.sp,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    items(spokenEngineLines, key = { "eng_${it.uid}" }) { line ->
                                        val txt =
                                            line.entries.joinToString("") { e ->
                                                e.segments.joinToString("") { it.text }
                                            }.trim()
                                        Box(
                                            modifier =
                                                Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(9.dp))
                                                    .background(Color(0x700E091A))
                                                    .border(0.5.dp, Color(0x22FFFFFF), RoundedCornerShape(9.dp))
                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = txt,
                                                color = Color(0xFFF5F2FA),
                                                fontSize = 11.5.sp,
                                                lineHeight = 16.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        EraDrawerTab.PROMPT_PREVIEW -> {
                            val clipContext = LocalContext.current
                            var copiedTip by remember { mutableStateOf(false) }
                            val previewText =
                                uiState.lastPromptPreviewText.ifBlank { "正在生成当前场景提示词预览…" }
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (copiedTip) "✓ 已复制到剪贴板" else "实时发送给模型的完整 Prompt",
                                        color = if (copiedTip) Color(0xFF6EE7B7) else Color(0xFFF3D48A),
                                        fontSize = 10.5.sp,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        DrawerSmallChip(
                                            label = "刷新",
                                            active = false,
                                            accent = Color(0xFF5CE1E6),
                                            onClick = onRequestPromptPreview,
                                        )
                                        DrawerSmallChip(
                                            label = "复制全文",
                                            active = true,
                                            accent = Color(0xFFE5C170),
                                            onClick = {
                                                val cm =
                                                    clipContext.getSystemService(Context.CLIPBOARD_SERVICE)
                                                        as? ClipboardManager
                                                cm?.setPrimaryClip(
                                                    ClipData.newPlainText("era-prompt-preview", previewText),
                                                )
                                                copiedTip = true
                                            },
                                        )
                                    }
                                }
                                Box(
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0x99090612))
                                            .border(0.6.dp, Color(0x33E5C170), RoundedCornerShape(10.dp))
                                            .verticalScroll(rememberScrollState())
                                            .padding(10.dp),
                                ) {
                                    Text(
                                        text = previewText,
                                        color = Color(0xFFECE6F6),
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        lineHeight = 15.sp,
                                    )
                                }
                            }
                        }
                    }
                }

                if (activeTab == EraDrawerTab.AI_GROUP) {
                    DrawerComposerRow(
                        draft = draft,
                        busy = uiState.busy,
                        selectedMemberName = members.firstOrNull { it.id == uiState.selectedSpeakerId }?.name,
                        onDraftChange = { draft = it },
                        onSend = {
                            val clean = draft.trim()
                            if (clean.isNotEmpty()) {
                                draft = ""
                                onSend(clean)
                            }
                        },
                        onStop = onStop,
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerHeaderBar(
    activeTab: EraDrawerTab,
    messageCount: Int,
    aiActionsEnabled: Boolean,
    autoReactEnabled: Boolean,
    kojoEnabled: Boolean,
    budgetLabel: String,
    replyLengthLabel: String = "✍400字",
    onCycleReplyLength: () -> Unit = {},
    allowsAiActions: Boolean,
    branchLabel: String,
    statusHint: String,
    onTabChange: (EraDrawerTab) -> Unit,
    onToggleAiActions: () -> Unit,
    onToggleAutoReact: () -> Unit,
    onToggleKojo: () -> Unit,
    onCycleBudgetTier: () -> Unit,
    onClearBranch: () -> Unit,
    onClose: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                EraDrawerTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    val title =
                        if (tab == EraDrawerTab.AI_GROUP && messageCount > 0) {
                            "${tab.label}($messageCount)"
                        } else {
                            tab.label
                        }
                    Surface(
                        modifier = Modifier.height(27.dp).clickable { onTabChange(tab) },
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) Color(0x33E5C170) else Color(0x22FFFFFF),
                        border = BorderStroke(0.65.dp, if (selected) Color(0xFFE5C170) else Color(0x2EFFFFFF)),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = title,
                                color = if (selected) Color(0xFFF6D992) else Color(0xFFD5CFE2),
                                fontSize = 10.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DrawerSmallChip(
                    label = if (kojoEnabled) "📖口上" else "无口上",
                    active = kojoEnabled,
                    accent = Color(0xFFE5C170),
                    onClick = onToggleKojo,
                )
                DrawerSmallChip(
                    label = replyLengthLabel,
                    active = true,
                    accent = Color(0xFFF472B6),
                    onClick = onCycleReplyLength,
                )
                DrawerSmallChip(
                    label = budgetLabel,
                    active = true,
                    accent = Color(0xFFA78BFA),
                    onClick = onCycleBudgetTier,
                )
                DrawerSmallChip(
                    label = if (autoReactEnabled) "🔄同步" else "📝记录",
                    active = autoReactEnabled,
                    accent = Color(0xFF5CE1E6),
                    onClick = onToggleAutoReact,
                )
                val actionOn = aiActionsEnabled && allowsAiActions
                val actionLabel =
                    if (!allowsAiActions) {
                        "只读"
                    } else if (aiActionsEnabled) {
                        "⚡动作"
                    } else {
                        "纯聊"
                    }
                DrawerSmallChip(
                    label = actionLabel,
                    active = actionOn,
                    accent = Color(0xFF34D399),
                    enabled = allowsAiActions,
                    onClick = onToggleAiActions,
                )
                DrawerSmallChip(
                    label = "清空",
                    active = false,
                    accent = Color(0xFFD5CFE2),
                    onClick = onClearBranch,
                )
                Surface(
                    modifier = Modifier.height(25.dp).clickable(onClick = onClose),
                    shape = RoundedCornerShape(7.dp),
                    color = Color(0x993A1928),
                    border = BorderStroke(0.6.dp, Color(0x88F472B6)),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                        Text("✕", color = Color(0xFFFFB4D2), fontSize = 10.5.sp)
                    }
                }
            }
        }
        val subtitle =
            listOfNotNull(
                "分支：$branchLabel",
                statusHint.takeIf(String::isNotBlank),
            ).joinToString(" · ")
        Text(
            text = subtitle,
            color = Color(0xFFA79EB8),
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DrawerSmallChip(
    label: String,
    active: Boolean,
    accent: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(25.dp).clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(7.dp),
        color = if (active) accent.copy(alpha = 0.2f) else Color(0x1EFFFFFF),
        border = BorderStroke(0.6.dp, if (active) accent.copy(alpha = 0.7f) else Color(0x33FFFFFF)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 6.5.dp), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (active) accent else Color(0xFFABA2BE),
                fontSize = 9.5.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DrawerMemberStrip(
    members: List<EraDrawerMember>,
    selectedId: String?,
    busy: Boolean,
    onSelect: (String) -> Unit,
    onNextSpeaker: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        members.forEach { member ->
            val selected = selectedId == member.id
            val borderCol =
                when {
                    selected -> Color(0xFFE5C170)
                    member.isCompanion -> Color(0x7734D399)
                    else -> Color(0x33FFFFFF)
                }
            Surface(
                modifier = Modifier.height(26.dp).clickable { onSelect(member.id) },
                shape = RoundedCornerShape(999.dp),
                color = if (selected) Color(0x38E5C170) else Color(0x771A132C),
                border = BorderStroke(0.65.dp, borderCol),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (member.isCompanion) {
                        Text("🤝", fontSize = 9.sp)
                    }
                    Text(
                        text = if (selected) "@${member.name}" else member.name,
                        color = if (selected) Color(0xFFFFE19C) else Color(0xFFE6E0F0),
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
        if (members.size >= 2) {
            Surface(
                modifier = Modifier.height(26.dp).clickable(enabled = !busy, onClick = onNextSpeaker),
                shape = RoundedCornerShape(999.dp),
                color = Color(0x30F472B6),
                border = BorderStroke(0.65.dp, Color(0x88F472B6)),
            ) {
                Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "✦ 接话",
                        color = Color(0xFFFFB8D5),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun EraChatBubbleRow(
    item: EraChatMessageItem,
    busy: Boolean,
    onPickCommand: (TurnButtonItem) -> Unit,
) {
    val isUser = item.role == "user"
    val rawBody =
        item.content.ifBlank {
            if (busy && item.deliveryState == PersistedChatMessage.DeliveryState.PENDING) "正在回复…" else "……"
        }
    val (thinking, visibleBody) = if (isUser) null to rawBody else ChatMessageRichText.splitThinking(rawBody)
    val thinkingText = thinking?.takeIf(String::isNotBlank)
    var thinkingOpen by remember(item.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        val header =
            if (isUser) {
                "你"
            } else {
                listOfNotNull(
                    item.speakerName ?: "幻想乡",
                    item.metaTag,
                ).joinToString(" · ")
            }
        Text(
            text = header,
            color = if (isUser) Color(0xFF90ECFF) else Color(0xFFF3D48A),
            fontSize = 9.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        val shape =
            if (isUser) {
                RoundedCornerShape(topStart = 12.dp, topEnd = 4.dp, bottomEnd = 12.dp, bottomStart = 12.dp)
            } else {
                RoundedCornerShape(topStart = 4.dp, topEnd = 12.dp, bottomEnd = 12.dp, bottomStart = 12.dp)
            }
        val bgBrush =
            if (isUser) {
                Brush.verticalGradient(listOf(Color(0xCC423022), Color(0xB8261A12)))
            } else {
                Brush.verticalGradient(listOf(Color(0xCC251B3B), Color(0xBA150F25)))
            }
        val borderColor = if (isUser) Color(0x66E5C170) else Color(0x4D9F86C8)

        Column(
            modifier =
                Modifier
                    .widthIn(max = 360.dp)
                    .clip(shape)
                    .background(bgBrush)
                    .border(0.65.dp, borderColor, shape)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (thinkingText != null) {
                Text(
                    text = if (thinkingOpen) "思考过程 ▾" else "思考过程 ▸",
                    color = Color(0xFFD8B4FE),
                    fontSize = 10.sp,
                    modifier = Modifier.clickable { thinkingOpen = !thinkingOpen },
                )
                if (thinkingOpen) {
                    Text(
                        text = thinkingText,
                        color = Color(0xB3EAE4F5),
                        fontSize = 10.5.sp,
                        lineHeight = 14.5.sp,
                    )
                }
            }
            Text(
                text = ChatMessageRichText.formatMarkdown(visibleBody.ifBlank { "……" }),
                color = Color(0xFFF7F2FA),
                fontSize = 12.sp,
                lineHeight = 17.5.sp,
            )
            if (item.candidateCommands.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(top = 3.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item.candidateCommands.forEach { cmd ->
                        Box(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0x38FF85B3))
                                    .border(0.6.dp, Color(0x88FF9EBB), RoundedCornerShape(999.dp))
                                    .clickable { onPickCommand(cmd) }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = "▸ ${cmd.label}",
                                color = Color(0xFFFFB8D5),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerComposerRow(
    draft: String,
    busy: Boolean,
    selectedMemberName: String?,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC0B0714))
                    .border(0.7.dp, Color(0x55E5C170), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            if (draft.isEmpty()) {
                val hint =
                    if (selectedMemberName != null) {
                        "对 $selectedMemberName 说…"
                    } else {
                        "输入群聊消息，或 @角色名 点名…"
                    }
                Text(text = hint, color = Color(0xFF8C82A0), fontSize = 11.5.sp, maxLines = 1)
            }
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                textStyle = TextStyle(color = Color(0xFFF6F2FA), fontSize = 12.sp),
                cursorBrush = SolidColor(Color(0xFFE5C170)),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (!busy) onSend() }),
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(modifier = Modifier.width(1.dp))
        Surface(
            modifier =
                Modifier
                    .height(34.dp)
                    .clickable(onClick = if (busy) onStop else onSend),
            shape = RoundedCornerShape(10.dp),
            color = if (busy) Color(0xCC6B1D3B) else Color(0xFFE5C170),
        ) {
            Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = if (busy) "停止" else "发送",
                    color = if (busy) Color(0xFFFFD0E2) else Color(0xFF140D22),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
