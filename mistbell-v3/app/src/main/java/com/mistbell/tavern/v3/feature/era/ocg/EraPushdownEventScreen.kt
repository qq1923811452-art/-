@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ocg

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.duel.EraDuelTheme
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTypography
import com.mistbell.tavern.v3.feature.era.ui.PortraitActionType
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaAtmosphericBackdrop
import com.mistbell.tavern.v3.feature.era.ui.StigmaBadge
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaDivider
import com.mistbell.tavern.v3.feature.era.ui.StigmaGlassPanel
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaProgressBar
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import kotlinx.coroutines.delay

/**
 * eraOCG2 「推倒（TFLAG 5/70/109、FLAG 2015、Str 1350）」专用演出与交互 UI。
 *
 * 核心模块：
 * 1. 推倒态势与概率仪：环形概率仪表 + 主导方态势（主动推倒 / 被逆推中 / 无法推倒 / 判定中）+
 *    TFLAG:5 / TFLAG:70 / TFLAG:109（开始与持续时间）/ FLAG:2015 / Str:1350 + 情绪/理性/欲求实时展示；
 * 2. 角色立绘差分舞台：复用 `差分N` 切换、`DUEL/FACE` 兜底与心跳脉动反馈；
 * 3. 剧本演出箱 + 主/次交互选项列（直接绑定真实引擎按钮，支持挣脱/顺从/解除推倒/推进）。
 */
@Composable
internal fun EraPushdownEventScreen(
    state: OcgPushdownUiState,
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
    var autoRead by remember { mutableStateOf(false) }
    var showRawOverlay by remember { mutableStateOf(false) }
    var actionAnimType by remember { mutableStateOf(PortraitActionType.NONE) }
    var actionAnimSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.diffIndex) {
        if (state.diffIndex > 0) localDiffIndex = state.diffIndex
    }

    val latestBeatUid = state.beats.lastOrNull()?.uid ?: 0L
    LaunchedEffect(latestBeatUid, state.role) {
        if (latestBeatUid <= 0L && state.role == OcgPushdownRole.INITIATING) return@LaunchedEffect
        actionAnimType =
            when (state.role) {
                OcgPushdownRole.REVERSE_DOM -> PortraitActionType.SEDUCTIVE_LEAN
                OcgPushdownRole.PLAYER_DOM -> PortraitActionType.SHIVER_TREMBLE
                OcgPushdownRole.REFUSED -> PortraitActionType.STARTLE_JUMP
                OcgPushdownRole.INITIATING -> PortraitActionType.SHY_FIDGET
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
        intimate = state.role != OcgPushdownRole.REFUSED,
        clothingState = state.clothingState,
        expression = state.expression,
        refreshSeq = diffRefreshSeq,
    )

    val roleAccent =
        when (state.role) {
            OcgPushdownRole.REVERSE_DOM -> EraDuelTheme.CrimsonAttack
            OcgPushdownRole.PLAYER_DOM -> EraDuelTheme.PinkTouch
            OcgPushdownRole.REFUSED -> Color(0xFF94A3B8)
            OcgPushdownRole.INITIATING -> StigmaPalette.StigmaGoldBright
        }

    val pulse by
        rememberInfiniteTransition(label = "pushdownPulse").animateFloat(
            initialValue = 0.30f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(980), RepeatMode.Reverse),
            label = "pushdownPulseAlpha",
        )

    Box(modifier = Modifier.fillMaxSize()) {
        StigmaAtmosphericBackdrop(
            accentGlow = roleAccent,
            secondaryGlow = EraDuelTheme.PinkTouch,
        ) {
            if (state.role == OcgPushdownRole.REVERSE_DOM || state.role == OcgPushdownRole.PLAYER_DOM) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        brush =
                            Brush.radialGradient(
                                colors =
                                    listOf(
                                        Color.Transparent,
                                        roleAccent.copy(alpha = 0.14f + 0.12f * pulse),
                                    ),
                                center = Offset(size.width * 0.5f, size.height * 0.45f),
                                radius = size.maxDimension * 0.62f,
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
                        .padding(horizontal = if (isLandscape) 14.dp else 9.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // 1. 顶部栏
                PushdownTopBar(
                    state = state,
                    roleAccent = roleAccent,
                    autoRead = autoRead,
                    onToggleAutoRead = { autoRead = !autoRead },
                    onOpenHistory = onOpenDialogueHistory,
                    onToggleRaw = { showRawOverlay = !showRawOverlay },
                )

                // 2. 主体布局
                if (isLandscape) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // 左栏：立绘差分舞台 + 差分N 切换条
                        Column(
                            modifier = Modifier.weight(0.45f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            enabled = state.awaitingTapAdvance,
                                            onClick = onTapAdvance,
                                        ),
                            ) {
                                EraOcgPortraitStage(
                                    bitmap = portraitBmp,
                                    charaName = state.charaName,
                                    expression = state.expression,
                                    actionType = actionAnimType,
                                    actionSeq = actionAnimSeq,
                                    accentColor = roleAccent,
                                    heartbeatIntensity =
                                        when (state.role) {
                                            OcgPushdownRole.REVERSE_DOM -> 0.95f
                                            OcgPushdownRole.PLAYER_DOM -> 0.72f
                                            OcgPushdownRole.INITIATING -> (state.estimatedChancePct / 100f).coerceIn(0.2f, 0.8f)
                                            OcgPushdownRole.REFUSED -> 0.05f
                                        },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            EraOcgDiffSelectorBar(
                                availableDiffs = availableDiffs,
                                selectedDiff = localDiffIndex,
                                engineDiffButtons = state.diffToggleButtons,
                                onSelectLocalDiff = { idx ->
                                    localDiffIndex = idx
                                    diffRefreshSeq++
                                },
                                onPickEngineButton = { btn ->
                                    diffRefreshSeq++
                                    onPickButton(btn)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // 右栏：推倒数值概率仪 + 交互选项 + 剧本台词箱
                        Column(
                            modifier = Modifier.weight(0.55f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            PushdownTelemetryPanel(
                                state = state,
                                roleAccent = roleAccent,
                            )

                            PushdownActionDeck(
                                state = state,
                                roleAccent = roleAccent,
                                onPick = onPickButton,
                                onTapAdvance = onTapAdvance,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )

                            OcgScriptBeatsBox(
                                speakerName = state.charaName,
                                favorText = state.favorText,
                                accentColor = roleAccent,
                                beats = state.beats,
                                emptyHint =
                                    when (state.role) {
                                        OcgPushdownRole.REFUSED -> state.refuseReason ?: "当前无法推倒对方。"
                                        OcgPushdownRole.REVERSE_DOM -> "${state.charaName} 倾身逼近，气势已完全压过你……"
                                        else -> "气氛逐渐升温，等待你的决定……"
                                    },
                                awaitingTapAdvance = state.awaitingTapAdvance,
                                pulseAlpha = pulse,
                                onTapAdvance = onTapAdvance,
                                onOpenHistory = onOpenDialogueHistory,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    // 竖屏：立绘 + 概率状态仪 + 选项 + 剧本箱
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier.weight(0.36f).fillMaxWidth(),
                        ) {
                            EraOcgPortraitStage(
                                bitmap = portraitBmp,
                                charaName = state.charaName,
                                expression = state.expression,
                                actionType = actionAnimType,
                                actionSeq = actionAnimSeq,
                                accentColor = roleAccent,
                                heartbeatIntensity = if (state.role == OcgPushdownRole.REVERSE_DOM) 0.9f else 0.5f,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        EraOcgDiffSelectorBar(
                            availableDiffs = availableDiffs,
                            selectedDiff = localDiffIndex,
                            engineDiffButtons = state.diffToggleButtons,
                            onSelectLocalDiff = { idx ->
                                localDiffIndex = idx
                                diffRefreshSeq++
                            },
                            onPickEngineButton = { btn ->
                                diffRefreshSeq++
                                onPickButton(btn)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        PushdownTelemetryPanel(
                            state = state,
                            roleAccent = roleAccent,
                        )

                        PushdownActionDeck(
                            state = state,
                            roleAccent = roleAccent,
                            onPick = onPickButton,
                            onTapAdvance = onTapAdvance,
                            modifier = Modifier.weight(0.36f).fillMaxWidth(),
                        )

                        OcgScriptBeatsBox(
                            speakerName = state.charaName,
                            favorText = state.favorText,
                            accentColor = roleAccent,
                            beats = state.beats,
                            emptyHint = state.refuseReason ?: "气氛骤然紧绷，请选择接下来的行动……",
                            awaitingTapAdvance = state.awaitingTapAdvance,
                            pulseAlpha = pulse,
                            onTapAdvance = onTapAdvance,
                            onOpenHistory = onOpenDialogueHistory,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        if (showRawOverlay) {
            EraOcgRawFallbackOverlay(
                title = "${state.str1350Label} · ${state.charaName}",
                rawLines = rawTailLines,
                generation = generation,
                onPickInlineButton = onPickInlineButton,
                onClose = { showRawOverlay = false },
            )
        }
    }
}

@Composable
private fun PushdownTopBar(
    state: OcgPushdownUiState,
    roleAccent: Color,
    autoRead: Boolean,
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
                label =
                    when (state.role) {
                        OcgPushdownRole.REVERSE_DOM -> "⚡ ${state.role.label}"
                        OcgPushdownRole.PLAYER_DOM -> "♥ ${state.str1350Label}"
                        OcgPushdownRole.REFUSED -> "✕ 无法推倒"
                        OcgPushdownRole.INITIATING -> "◈ ${state.str1350Label}判定"
                    },
                accent = roleAccent,
                backgroundColor = roleAccent.copy(alpha = 0.22f),
            )
            Text(
                text = state.charaName,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.chanceBoostedHint) {
                StigmaBadge(
                    label = "↑ 逆推概率上升",
                    accent = EraDuelTheme.CrimsonAttack,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StigmaActionChip(
                label = if (autoRead) "自动:开" else "自动:关",
                onClick = onToggleAutoRead,
                accent = if (autoRead) StigmaPalette.Emerald else StigmaPalette.TextTertiary,
                height = 26.dp,
            )
            StigmaActionChip(
                label = "回看",
                onClick = onOpenHistory,
                accent = StigmaPalette.StarlightHighlight,
                height = 26.dp,
            )
            StigmaActionChip(
                label = "原文",
                onClick = onToggleRaw,
                accent = StigmaPalette.TextSecondary,
                height = 26.dp,
            )
        }
    }
}

/**
 * 推倒核心数值仪表卡：展示概率环 + TFLAG:5/70/109 + FLAG:2015 + 情绪/理性/欲求 + 拒绝提示。
 */
@Composable
private fun PushdownTelemetryPanel(
    state: OcgPushdownUiState,
    roleAccent: Color,
) {
    val animatedChance by animateFloatAsState(
        targetValue = (state.estimatedChancePct / 100f).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 520),
        label = "pushdownChanceGauge",
    )

    StigmaGlassPanel(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.FrostedFloat,
        borderBrush =
            Brush.horizontalGradient(
                listOf(roleAccent.copy(alpha = 0.72f), StigmaPalette.StigmaGoldHairline),
            ),
        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 左侧概率环（视觉直觉化展示推倒/逆推倾向）
                Box(
                    modifier = Modifier.size(56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = 5.dp.toPx()
                        val pad = stroke * 0.6f
                        val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
                        drawArc(
                            color = Color(0x28FFFFFF),
                            startAngle = 135f,
                            sweepAngle = 270f,
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = stroke, cap = StrokeCap.Round),
                        )
                        if (animatedChance > 0.01f) {
                            drawArc(
                                brush = Brush.sweepGradient(listOf(StigmaPalette.StigmaGold, roleAccent, EraDuelTheme.PinkTouch)),
                                startAngle = 135f,
                                sweepAngle = 270f * animatedChance,
                                useCenter = false,
                                topLeft = Offset(pad, pad),
                                size = arcSize,
                                style = Stroke(width = stroke, cap = StrokeCap.Round),
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "${state.estimatedChancePct}%",
                            color = roleAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = if (state.role == OcgPushdownRole.REVERSE_DOM) "逆推" else "倾向",
                            color = StigmaPalette.TextTertiary,
                            fontSize = 8.sp,
                        )
                    }
                }

                // 右侧情绪 / 理性 / 欲求槽与 Flag 标签
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PushdownMiniMeter(
                            label = "情绪",
                            valueText =
                                "★".repeat(state.emotionStars.coerceIn(0, 5)) +
                                    "☆".repeat((5 - state.emotionStars.coerceIn(0, 5))),
                            progress = state.emotionStars / 5f,
                            color = EraDuelTheme.PinkTouch,
                            modifier = Modifier.weight(1f),
                        )
                        PushdownMiniMeter(
                            label = "理性",
                            valueText =
                                "★".repeat(state.reasonStars.coerceIn(0, 5)) +
                                    "☆".repeat((5 - state.reasonStars.coerceIn(0, 5))),
                            progress = state.reasonStars / 5f,
                            color = EraDuelTheme.PlayerCyan,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.favorText?.let { fav ->
                            StigmaBadge("好感 $fav", accent = StigmaPalette.RoseAccent, backgroundColor = StigmaPalette.RoseSoft)
                        }
                        state.desireValue?.let { des ->
                            StigmaBadge("欲求 $des%", accent = EraDuelTheme.PinkTouch, backgroundColor = Color(0x5A3D1132))
                        }
                        if (state.pushdownFlagT5 > 0) {
                            StigmaBadge(
                                label = "TFLAG:5=${state.pushdownFlagT5}",
                                accent = roleAccent,
                                backgroundColor = Color(0x5218142B),
                            )
                        }
                        if (state.pushedStartTimeT109 > 0) {
                            val elapsed =
                                state.currentTimeMin?.let { now ->
                                    (now - state.pushedStartTimeT109).takeIf { it in 0..720 }
                                }
                            val t109Text =
                                if (elapsed != null) {
                                    "起始 ${formatMinutesClock(state.pushedStartTimeT109)} · 已${elapsed}分"
                                } else {
                                    "起始 ${formatMinutesClock(state.pushedStartTimeT109)}"
                                }
                            StigmaBadge(t109Text, accent = StigmaPalette.StigmaGoldBright, backgroundColor = StigmaPalette.StigmaGoldSoft)
                        }
                        if (state.globalPushdownF2015 > 0) {
                            StigmaBadge(
                                label = "推倒记录:${state.globalPushdownF2015}",
                                accent = StigmaPalette.StarlightHighlight,
                                backgroundColor = Color(0x521B1633),
                            )
                        }
                    }
                }
            }

            if (state.role == OcgPushdownRole.REFUSED && !state.refuseReason.isNullOrBlank()) {
                StigmaDivider()
                Text(
                    text = "✕ ${state.refuseReason}",
                    color = StigmaPalette.Crimson,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (state.statDeltas.isNotEmpty() || state.specialStates.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    state.statDeltas.take(4).forEach { d ->
                        StigmaBadge(d, accent = StigmaPalette.StigmaGoldBright, backgroundColor = Color(0x55181428))
                    }
                    state.specialStates.take(4).forEach { st ->
                        StigmaBadge(st, accent = EraDuelTheme.PinkTouch, backgroundColor = StigmaPalette.RoseSoft)
                    }
                }
            }
        }
    }
}

@Composable
private fun PushdownMiniMeter(
    label: String,
    valueText: String,
    progress: Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, color = StigmaPalette.TextSecondary, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
            Text(text = valueText, color = color, fontSize = 8.5.sp)
        }
        StigmaProgressBar(
            progress = progress.coerceIn(0f, 1f),
            height = 4.dp,
            startColor = color.copy(alpha = 0.65f),
            endColor = color,
        )
    }
}

@Composable
private fun PushdownActionDeck(
    state: OcgPushdownUiState,
    roleAccent: Color,
    onPick: (TurnButtonItem) -> Unit,
    onTapAdvance: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (state.awaitingTapAdvance) {
            StigmaButton(
                label = "✦ 点击继续推倒演出 ▸",
                onClick = onTapAdvance,
                style = if (state.role == OcgPushdownRole.REFUSED) StigmaButtonStyle.Glass else StigmaButtonStyle.Gold,
                shape = StigmaShape.Pill,
            )
        } else {
            state.primaryButtons.forEach { btn ->
                OcgEventChoiceCard(
                    item = btn,
                    defaultAccent = roleAccent,
                    onClick = { onPick(btn) },
                )
            }
            if (state.secondaryButtons.isNotEmpty()) {
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    state.secondaryButtons.forEach { sec ->
                        val isDanger =
                            sec.label.contains("挣脱") || sec.label.contains("推开") || sec.label.contains("解除")
                        StigmaButton(
                            label = sec.label.trim().removeSurrounding("[", "]").removeSurrounding("【", "】"),
                            onClick = { onPick(sec) },
                            style = if (isDanger) StigmaButtonStyle.Danger else StigmaButtonStyle.Glass,
                            compact = true,
                            shape = StigmaShape.Pill,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}
