@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ocg

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader
import com.mistbell.tavern.v3.feature.era.duel.EraDuelTheme
import com.mistbell.tavern.v3.feature.era.duel.hsrTitleStyle
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.parseHexColor
import com.mistbell.tavern.v3.feature.era.ui.PortraitActionType
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaAtmosphericBackdrop
import com.mistbell.tavern.v3.feature.era.ui.StigmaBadge
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import com.mistbell.tavern.v3.feature.era.ui.stigmaShimmerSweep
import kotlinx.coroutines.delay

/**
 * eraOCG2 「起床 / 起床被逆推（MORNING_EVENTS / MORNING_COMMUNICATION）」小图标悬浮演出 UI：
 * - 无表格式大选项容器，所有早晨互动/逆推回应改用精致小图标徽章组（`OcgEventIconMedallion`）轻盈悬浮；
 * - 角色超清立绘全幅畅览，差分栏收纳于顶栏「差分 ▾」按需展开；
 * - 独立慢速自动阅读开关（默认关闭），避免 700ms 自动跳过吞掉晨间剧情。
 */
@Composable
internal fun EraMorningEventScreen(
    state: OcgMorningEventUiState,
    rawTailLines: List<TurnDisplayLine>,
    generation: Long,
    gameDir: String?,
    isLandscape: Boolean,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onTapAdvance: () -> Unit,
    onOpenDialogueHistory: () -> Unit,
) {
    var localDiffIndex by remember(state.charaNo) { mutableIntStateOf(state.diffIndex) }
    var diffRefreshSeq by remember { mutableIntStateOf(0) }
    var diffBarExpanded by remember { mutableStateOf(false) }
    var autoRead by remember { mutableStateOf(false) }
    var showRawOverlay by remember { mutableStateOf(false) }
    var actionAnimType by remember { mutableStateOf(PortraitActionType.NONE) }
    var actionAnimSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.diffIndex) {
        if (state.diffIndex > 0) localDiffIndex = state.diffIndex
    }

    val latestBeatUid = state.beats.lastOrNull()?.uid ?: 0L
    LaunchedEffect(latestBeatUid, state.isReversePushdown) {
        if (latestBeatUid <= 0L) return@LaunchedEffect
        val latestText = state.beats.lastOrNull()?.text.orEmpty()
        actionAnimType =
            when {
                state.isReversePushdown -> PortraitActionType.SEDUCTIVE_LEAN
                latestText.contains("！？") || latestText.contains("吓") -> PortraitActionType.STARTLE_JUMP
                latestText.contains("笑") || latestText.contains("早安") -> PortraitActionType.HAPPY_HOP
                latestText.contains("脸红") || latestText.contains("害羞") -> PortraitActionType.SHY_FIDGET
                else -> PortraitActionType.NOD_BOW
            }
        actionAnimSeq++
    }

    LaunchedEffect(autoRead, state.awaitingTapAdvance, latestBeatUid, generation) {
        if (!autoRead || !state.awaitingTapAdvance || showRawOverlay) return@LaunchedEffect
        delay(2200)
        if (autoRead && state.awaitingTapAdvance && !showRawOverlay) {
            onTapAdvance()
        }
    }

    val availableDiffs by rememberAvailableDiffIndices(gameDir = gameDir, charaNo = state.charaNo)
    val portraitBmp by rememberOcgScenePortrait(
        gameDir = gameDir,
        charaName = state.charaName,
        charaNo = state.charaNo,
        artId = state.charaNo,
        altArt = state.altArt,
        diffIndex = localDiffIndex,
        intimate = state.isReversePushdown,
        clothingState = state.clothingState,
        expression = state.expression,
        refreshSeq = diffRefreshSeq,
    )

    val dawnAmber = Color(0xFFFBBF24)
    val primaryAccent = if (state.isReversePushdown) EraDuelTheme.CrimsonAttack else dawnAmber
    val secondaryAccent = if (state.isReversePushdown) EraDuelTheme.PinkTouch else StigmaPalette.StigmaGold

    val pulse by
        rememberInfiniteTransition(label = "morningPulse").animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1150), RepeatMode.Reverse),
            label = "morningPulseAlpha",
        )

    Box(modifier = Modifier.fillMaxSize()) {
        StigmaAtmosphericBackdrop(
            accentGlow = primaryAccent,
            secondaryGlow = secondaryAccent,
        ) {
            // 晨曦斜射光束 / 逆推边缘红晕
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (state.isReversePushdown) {
                    drawRect(
                        brush =
                            Brush.radialGradient(
                                colors =
                                    listOf(
                                        Color.Transparent,
                                        EraDuelTheme.CrimsonAttack.copy(alpha = 0.14f + 0.10f * pulse),
                                    ),
                                center = Offset(size.width * 0.5f, size.height * 0.45f),
                                radius = size.maxDimension * 0.65f,
                            ),
                    )
                } else {
                    drawRect(
                        brush =
                            Brush.linearGradient(
                                colors = listOf(Color(0x28FDE68A), Color(0x12F59E0B), Color.Transparent),
                                start = Offset(0f, 0f),
                                end = Offset(size.width * 0.65f, size.height * 0.55f),
                            ),
                    )
                }
            }

            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                            ),
                        )
                        .displayCutoutPadding()
                        .padding(horizontal = if (isLandscape) 14.dp else 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 1. 顶部精简晨间状态栏
                MorningEventTopBar(
                    state = state,
                    primaryAccent = primaryAccent,
                    diffBarExpanded = diffBarExpanded,
                    localDiffIndex = localDiffIndex,
                    autoRead = autoRead,
                    onToggleDiffBar = { diffBarExpanded = !diffBarExpanded },
                    onToggleAutoRead = { autoRead = !autoRead },
                    onOpenHistory = onOpenDialogueHistory,
                    onToggleRaw = { showRawOverlay = !showRawOverlay },
                )

                // 可折叠立绘差分条（默认收起，0 占用高度）
                AnimatedVisibility(
                    visible = diffBarExpanded,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(Color(0xCC090B18), StigmaShape.Chip)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        EraOcgDiffSelectorBar(
                            availableDiffs = availableDiffs,
                            selectedDiff = localDiffIndex,
                            engineDiffButtons = state.diffToggleButtons,
                            onSelectLocalDiff = { idx ->
                                localDiffIndex = idx
                                diffRefreshSeq++
                                diffBarExpanded = false
                            },
                            onPickEngineButton = { btn ->
                                diffRefreshSeq++
                                diffBarExpanded = false
                                onPickButton(btn)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // 2. 主体全幅超清立绘舞台 + 无框悬浮紧凑小图标选项组
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(
                                if (state.awaitingTapAdvance) {
                                    Modifier.clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = onTapAdvance,
                                    )
                                } else {
                                    Modifier
                                },
                            ),
                ) {
                    // 全幅立绘：横屏时稍偏左（若有选项）或居中，绝不被巨大表格遮挡
                    val splitPortrait = isLandscape && state.choiceButtons.isNotEmpty()
                    Box(
                        modifier =
                            Modifier
                                .align(if (splitPortrait) Alignment.BottomStart else Alignment.BottomCenter)
                                .fillMaxHeight()
                                .fillMaxWidth(if (splitPortrait) 0.62f else 1f),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        EraOcgPortraitStage(
                            bitmap = portraitBmp,
                            charaName = state.charaName,
                            expression = state.expression,
                            actionType = actionAnimType,
                            actionSeq = actionAnimSeq,
                            accentColor = primaryAccent,
                            heartbeatIntensity = if (state.isReversePushdown) 0.85f else 0.25f,
                            superResEnabled = EraDuelCardArtLoader.superResEnabled,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // 无外框悬浮紧凑小图标选项徽章群（3 枚一行，72×60dp，零表格式大框！）
                    if (state.choiceButtons.isNotEmpty()) {
                        MorningFloatingIconChoices(
                            choices = state.choiceButtons,
                            isReversePushdown = state.isReversePushdown,
                            isLandscape = isLandscape,
                            onPick = onPickButton,
                            modifier =
                                if (isLandscape) {
                                    Modifier
                                        .align(Alignment.CenterEnd)
                                        .padding(end = 6.dp)
                                        .widthIn(max = 264.dp)
                                } else {
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 8.dp)
                                        .fillMaxWidth()
                                },
                        )
                    }
                }

                // 3. 底部 Galgame 剧本台词箱
                OcgScriptBeatsBox(
                    speakerName = state.charaName,
                    favorText = state.favorText,
                    accentColor = primaryAccent,
                    beats = state.beats,
                    emptyHint =
                        if (state.isReversePushdown) {
                            "清晨醒来，${state.charaName} 正近距离注视着你……"
                        } else {
                            "晨光洒进房间，新的一天开始了……"
                        },
                    awaitingTapAdvance = state.awaitingTapAdvance,
                    pulseAlpha = pulse,
                    onTapAdvance = onTapAdvance,
                    onOpenHistory = onOpenDialogueHistory,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (showRawOverlay) {
            EraOcgRawFallbackOverlay(
                title = state.title,
                rawLines = rawTailLines,
                generation = generation,
                onPickInlineButton = onPickInlineButton,
                onClose = { showRawOverlay = false },
            )
        }
    }
}

@Composable
private fun MorningEventTopBar(
    state: OcgMorningEventUiState,
    primaryAccent: Color,
    diffBarExpanded: Boolean,
    localDiffIndex: Int,
    autoRead: Boolean,
    onToggleDiffBar: () -> Unit,
    onToggleAutoRead: () -> Unit,
    onOpenHistory: () -> Unit,
    onToggleRaw: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StigmaBadge(
                label = if (state.isReversePushdown) "♥ 起床被逆推" else "☀ 晨间事件",
                accent = primaryAccent,
                backgroundColor = if (state.isReversePushdown) StigmaPalette.CrimsonSoft else StigmaPalette.StigmaGoldSoft,
            )
            Text(
                text = state.charaName,
                style = hsrTitleStyle(StigmaPalette.TextPrimary, 14.5.sp, FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val timeStamp = listOfNotNull(state.dateText, state.clockText).joinToString(" ")
            if (timeStamp.isNotBlank()) {
                StigmaBadge(timeStamp, accent = StigmaPalette.StigmaGoldBright, backgroundColor = Color(0x60151326))
            }
            if (state.pushdownFlagT5 > 0) {
                StigmaBadge(
                    label = if (state.pushdownFlagT5 >= 2) "逆推中" else "推倒",
                    accent = EraDuelTheme.PinkTouch,
                    backgroundColor = StigmaPalette.RoseSoft,
                )
            }
            if (state.pushedStartTimeT109 > 0) {
                StigmaBadge(
                    label = "起始 ${formatMinutesClock(state.pushedStartTimeT109)}",
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = Color(0x5518142C),
                )
            }
            if (state.cannotPushdownT70 > 0) {
                StigmaBadge("无法推倒", accent = StigmaPalette.Crimson, backgroundColor = StigmaPalette.CrimsonSoft)
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StigmaActionChip(
                label = monsterTouchDiffChipLabel(localDiffIndex),
                onClick = onToggleDiffBar,
                accent = if (diffBarExpanded) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                height = 25.dp,
            )
            StigmaActionChip(
                label = if (autoRead) "自动:开" else "自动:关",
                onClick = onToggleAutoRead,
                accent = if (autoRead) StigmaPalette.Emerald else StigmaPalette.TextTertiary,
                height = 25.dp,
            )
            StigmaActionChip(
                label = "回看",
                onClick = onOpenHistory,
                accent = StigmaPalette.StarlightHighlight,
                height = 25.dp,
            )
            StigmaActionChip(
                label = "原文",
                onClick = onToggleRaw,
                accent = StigmaPalette.TextSecondary,
                height = 25.dp,
            )
        }
    }
}

/**
 * 晨间 / 起床逆推：无外框悬浮紧凑小图标徽章阵列（每枚 72×60dp，3 枚一行轻盈悬浮）。
 */
@Composable
private fun MorningFloatingIconChoices(
    choices: List<TurnButtonItem>,
    isReversePushdown: Boolean,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val defaultAccent = if (isReversePushdown) EraDuelTheme.PinkTouch else StigmaPalette.StigmaGoldBright
    val perRow = if (isLandscape) 3 else 4
    val rows = remember(choices, perRow) { choices.chunked(perRow) }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = if (isLandscape) Alignment.End else Alignment.CenterHorizontally,
    ) {
        rows.forEach { rowItems ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                rowItems.forEach { btn ->
                    OcgEventIconMedallion(
                        item = btn,
                        defaultAccent = defaultAccent,
                        tileWidth = if (isLandscape) 76.dp else 72.dp,
                        tileHeight = 60.dp,
                        onClick = { onPick(btn) },
                    )
                }
            }
        }
    }
}

/** 公共事件选项卡片（保留供 `EraPushdownEventScreen` 复用兼容）。 */
@Composable
internal fun OcgEventChoiceCard(
    item: TurnButtonItem,
    defaultAccent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val l = item.label.trim()
    val parsed = parseHexColor(item.color)
    val isAffectionate =
        l.contains("接受") || l.contains("顺从") || l.contains("任凭") || l.contains("抱") ||
            l.contains("吻") || l.contains("反推") || l.contains("推倒") || l.contains("答应")
    val isResist =
        l.contains("推开") || l.contains("挣脱") || l.contains("拒绝") || l.contains("放弃") ||
            l.contains("解除") || l.contains("起床") || l.contains("取消") || l.contains("返回")

    val accent =
        when {
            parsed != null -> parsed
            isResist -> StigmaPalette.Crimson
            isAffectionate -> EraDuelTheme.PinkTouch
            else -> defaultAccent
        }
    val bgBrush =
        when {
            isResist -> StigmaBrushes.DangerButton
            isAffectionate -> Brush.horizontalGradient(listOf(Color(0xC2481438), Color(0xCC1E122C)))
            else -> StigmaBrushes.HeroCard
        }
    val code = item.button.value.trim()

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .heightIn(min = 42.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.96f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = Brush.horizontalGradient(listOf(accent.copy(alpha = 0.90f), accent.copy(alpha = 0.30f))),
                    borderWidth = if (isAffectionate) 1.05.dp else 0.8.dp,
                    accentRim = accent,
                    showSpecularSheen = isAffectionate,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text =
                    when {
                        isAffectionate -> "♥"
                        isResist -> "✕"
                        else -> "✦"
                    },
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = formatCompactIconLabel(l),
                color = StigmaPalette.TextPrimary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (code.isNotEmpty() && code.length <= 4) {
            Text(
                text = "#$code",
                color = StigmaPalette.TextTertiary,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

/** 公共视觉小说剧本台词箱（双重过滤下划线与系统折叠噪声，起床与推倒演出共用）。 */
@Composable
internal fun OcgScriptBeatsBox(
    speakerName: String,
    favorText: String?,
    accentColor: Color,
    beats: List<OcgScriptBeat>,
    emptyHint: String,
    awaitingTapAdvance: Boolean,
    pulseAlpha: Float,
    onTapAdvance: () -> Unit,
    onOpenHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cleanBeats =
        remember(beats) {
            beats.filterNot { isOcgScriptNoiseLine(it.text) }
        }
    val scroll = rememberScrollState()
    val lastUid = cleanBeats.lastOrNull()?.uid ?: 0L
    LaunchedEffect(lastUid, cleanBeats.size) {
        scroll.animateScrollTo(scroll.maxValue)
    }

    val activeSpeaker = cleanBeats.lastOrNull { !it.speaker.isNullOrBlank() }?.speaker ?: speakerName

    Column(
        modifier =
            modifier
                .heightIn(min = 84.dp, max = 136.dp)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Card,
                    backgroundBrush = StigmaBrushes.HeroCard,
                    borderBrush = Brush.horizontalGradient(listOf(accentColor.copy(alpha = 0.85f), StigmaPalette.StigmaGoldHairline)),
                    borderWidth = 0.95.dp,
                    accentRim = accentColor,
                )
                .stigmaShimmerSweep(enabled = awaitingTapAdvance, durationMillis = 4800)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    if (awaitingTapAdvance) onTapAdvance() else onOpenHistory()
                }
                .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Surface(
                    shape = StigmaShape.Pill,
                    color = accentColor.copy(alpha = 0.22f),
                    border = BorderStroke(0.7.dp, accentColor.copy(alpha = 0.78f)),
                ) {
                    Text(
                        text = "✦ $activeSpeaker",
                        color = accentColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp),
                    )
                }
                favorText?.let { fav ->
                    Text(
                        text = "♥ $fav",
                        color = StigmaPalette.RoseAccent,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            if (awaitingTapAdvance) {
                Text(
                    text = "✦ 点击继续 ▸",
                    color = StigmaPalette.StigmaGoldBright.copy(alpha = 0.55f + 0.45f * pulseAlpha),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            } else {
                Text(
                    text = "剧情记录 ›",
                    color = StigmaPalette.TextTertiary,
                    fontSize = 9.5.sp,
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (cleanBeats.isEmpty()) {
                Text(
                    text = emptyHint,
                    color = StigmaPalette.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            } else {
                cleanBeats.takeLast(8).forEach { beat ->
                    val textColor =
                        when {
                            beat.isDialogue -> StigmaPalette.TextPrimary
                            beat.isSystemNotice -> StigmaPalette.StigmaGoldBright
                            else -> StigmaPalette.TextSecondary
                        }
                    Text(
                        text =
                            if (!beat.speaker.isNullOrBlank() && beat.speaker != activeSpeaker) {
                                "${beat.speaker}：${beat.text}"
                            } else {
                                beat.text
                            },
                        color = textColor,
                        fontSize = if (beat.isDialogue) 13.sp else 11.5.sp,
                        lineHeight = if (beat.isDialogue) 18.5.sp else 16.sp,
                        fontWeight = if (beat.isDialogue) FontWeight.Medium else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

internal fun formatMinutesClock(totalMinutes: Int): String {
    if (totalMinutes <= 0) return "--:--"
    val normalized = ((totalMinutes % 1440) + 1440) % 1440
    val h = normalized / 60
    val m = normalized % 60
    return "%02d:%02d".format(h, m)
}
