@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ocg

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader
import com.mistbell.tavern.v3.feature.era.duel.EraDuelTheme
import com.mistbell.tavern.v3.feature.era.duel.hsrBevelGlass
import com.mistbell.tavern.v3.feature.era.duel.hsrTitleStyle
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraDialogueBridge
import com.mistbell.tavern.v3.feature.era.ui.EraDialogueContext
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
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
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import kotlinx.coroutines.delay

/** 单行统一筛选器（涵盖全身、5 大身体部位与子分类）。 */
private sealed interface TouchUnifiedFilter {
    data object All : TouchUnifiedFilter

    data class BodyPart(val part: OcgTouchBodyPart) : TouchUnifiedFilter

    data object Service : TouchUnifiedFilter

    data object Clothes : TouchUnifiedFilter

    data object System : TouchUnifiedFilter
}

/**
 * eraOCG2 「触摸怪兽 / 接触调教 / 逆推调教」无框小图标矩阵版 Compose 页面：
 * - 左栏：100% 无文字遮挡的满框超清立绘舞台（隐形全画幅部位触摸 + 顶部折叠差分）；
 * - 顶栏：自动置顶「取回主导位 / 解除推倒 / 返回决斗」；
 * - 右栏：紧凑真实状态条 + 单行筛选栏 + **无外框悬浮 5 列精巧小图标矩阵（52dp）** + 纯净台词箱。
 */
@Composable
internal fun EraMonsterTouchScreen(
    state: OcgCardReactUiState,
    rawTailLines: List<TurnDisplayLine>,
    generation: Long,
    gameDir: String?,
    isLandscape: Boolean,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onTapAdvance: () -> Unit,
    onOpenDialogueHistory: () -> Unit,
) {
    var activeFilter by remember(state.charaNo, state.cardId) { mutableStateOf<TouchUnifiedFilter>(TouchUnifiedFilter.All) }
    var showHotspotDots by remember { mutableStateOf(false) }
    var directTouchExecute by remember { mutableStateOf(false) }
    var diffBarExpanded by remember { mutableStateOf(false) }
    var localDiffIndex by remember(state.charaNo, state.cardId) { mutableIntStateOf(state.diffIndex) }
    var diffRefreshSeq by remember { mutableIntStateOf(0) }
    var showRawOverlay by remember { mutableStateOf(false) }
    var showStatusExpanded by remember { mutableStateOf(false) }

    var actionAnimType by remember { mutableStateOf(PortraitActionType.NONE) }
    var actionAnimSeq by remember { mutableIntStateOf(0) }
    var localTouchBubble by remember(state.sceneUid) { mutableStateOf<String?>(null) }
    var lastTappedPart by remember { mutableStateOf<OcgTouchBodyPart?>(null) }
    var comboOnPart by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.diffIndex) {
        if (state.diffIndex > 0) localDiffIndex = state.diffIndex
    }

    LaunchedEffect(state.sceneUid, state.spokenLines.lastOrNull()) {
        val latest = state.spokenLines.lastOrNull().orEmpty()
        if (latest.isNotEmpty()) {
            actionAnimType =
                when {
                    latest.contains("绝顶") || latest.contains("颤") || latest.contains("呀啊") ->
                        PortraitActionType.SHIVER_TREMBLE
                    latest.contains("吻") || latest.contains("抱") || latest.contains("♥") ->
                        PortraitActionType.SEDUCTIVE_LEAN
                    latest.contains("！？") || latest.contains("不要") ->
                        PortraitActionType.STARTLE_JUMP
                    else -> PortraitActionType.SHY_FIDGET
                }
            actionAnimSeq++
        }
    }

    LaunchedEffect(localTouchBubble) {
        if (localTouchBubble != null) {
            delay(3600)
            localTouchBubble = null
        }
    }

    val availableDiffs by rememberAvailableDiffIndices(gameDir = gameDir, charaNo = state.charaNo)
    val portraitBmp by rememberOcgScenePortrait(
        gameDir = gameDir,
        charaName = state.charaName,
        charaNo = state.charaNo,
        artId = state.artId,
        altArt = state.altArt,
        diffIndex = localDiffIndex,
        intimate = true,
        clothingState = state.clothingState,
        expression = state.expression,
        refreshSeq = diffRefreshSeq,
    )

    val primaryAccent = if (state.isReversedControl) EraDuelTheme.CrimsonAttack else EraDuelTheme.PinkTouch

    // 渲染侧把 #2023 切換表示 等显示切换归入系统页签，主图标区只放纯净互动操作
    val (cleanActionButtons, cleanSystemButtons) =
        remember(state.actionButtons, state.systemButtons, state.diffToggleButtons) {
            partitionOcgTouchButtons(
                actionButtons = state.actionButtons,
                systemButtons = state.systemButtons,
                diffToggleButtons = state.diffToggleButtons,
            )
        }

    val buttonsByPart =
        remember(cleanActionButtons) {
            OcgTouchBodyPart.entries.associateWith { part ->
                cleanActionButtons.filter { btn ->
                    part.matchKeywords.any { kw -> btn.label.contains(kw) }
                }
            }
        }

    val selectedPart = (activeFilter as? TouchUnifiedFilter.BodyPart)?.part

    val displayedButtons =
        remember(cleanActionButtons, cleanSystemButtons, activeFilter) {
            when (val f = activeFilter) {
                TouchUnifiedFilter.All -> cleanActionButtons
                is TouchUnifiedFilter.BodyPart -> buttonsByPart[f.part].orEmpty()
                TouchUnifiedFilter.Service ->
                    cleanActionButtons.filter { btn ->
                        EraOcgSceneParser.classifyTouchButtonTab(btn, selectedPart = null) == OcgTouchActionTab.SERVICE
                    }
                TouchUnifiedFilter.Clothes ->
                    cleanActionButtons.filter { btn ->
                        EraOcgSceneParser.classifyTouchButtonTab(btn, selectedPart = null) == OcgTouchActionTab.CLOTHES
                    }
                TouchUnifiedFilter.System -> cleanSystemButtons
            }
        }

    val handleBodyPartTap: (OcgTouchBodyPart) -> Unit = { part ->
        val samePart = lastTappedPart == part
        comboOnPart = if (samePart) (comboOnPart + 1).coerceAtMost(3) else 1
        lastTappedPart = part

        val matchedList = buttonsByPart[part].orEmpty()
        val primaryCmd = matchedList.firstOrNull()

        actionAnimType =
            when (part) {
                OcgTouchBodyPart.HEAD -> PortraitActionType.HAPPY_HOP
                OcgTouchBodyPart.FACE -> PortraitActionType.SEDUCTIVE_LEAN
                OcgTouchBodyPart.CHEST -> PortraitActionType.SHIVER_TREMBLE
                OcgTouchBodyPart.HANDS -> PortraitActionType.SHY_FIDGET
                OcgTouchBodyPart.LOWER -> PortraitActionType.SHIVER_TREMBLE
            }
        actionAnimSeq++

        val ctx =
            EraDialogueContext(
                characterName = state.charaName,
                intimate = true,
                clothingState = state.clothingState,
                expression = state.expression,
                zone = part.hitZone,
                comboCount = comboOnPart,
                affectionGauge = (state.arousal / 100f).coerceIn(0.2f, 1f),
                commandLabel = primaryCmd?.label,
            )
        val reactionLine = EraDialogueBridge.activeProvider.generateTouchReaction(ctx)
        localTouchBubble = reactionLine
        EraDialogueBridge.pushReaction(
            speaker = state.charaName,
            rawBubbleText = reactionLine,
            zoneTitle = part.shortLabel,
            statusBadge = if (state.isReversedControl) "⚡ 逆推互动" else "❤ 接触调教",
            matchedCommand = primaryCmd,
        )

        val shouldExecuteNow =
            primaryCmd != null && (directTouchExecute || (samePart && comboOnPart >= 2))
        if (shouldExecuteNow && primaryCmd != null) {
            comboOnPart = 0
            onPickButton(primaryCmd)
        } else if (matchedList.isNotEmpty()) {
            activeFilter = TouchUnifiedFilter.BodyPart(part)
        }
    }

    val dispatchTouchCommand: (TurnButtonItem) -> Unit = { btn ->
        val l = btn.label
        actionAnimType =
            when {
                l.contains("胸") || l.contains("揉") || l.contains("插入") || l.contains("秘处") ->
                    PortraitActionType.SHIVER_TREMBLE
                l.contains("吻") || l.contains("拥抱") -> PortraitActionType.SEDUCTIVE_LEAN
                l.contains("脱") || l.contains("掀裙") || l.contains("主导") -> PortraitActionType.STARTLE_JUMP
                else -> PortraitActionType.SHY_FIDGET
            }
        actionAnimSeq++
        onPickButton(btn)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        StigmaAtmosphericBackdrop(
            accentGlow = primaryAccent,
            secondaryGlow = EraDuelTheme.ImaginaryViolet,
        ) {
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
                        .padding(horizontal = if (isLandscape) 12.dp else 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MonsterTouchTopBar(
                    state = state,
                    primaryAccent = primaryAccent,
                    diffBarExpanded = diffBarExpanded,
                    localDiffIndex = localDiffIndex,
                    onToggleDiffBar = { diffBarExpanded = !diffBarExpanded },
                    onOpenHistory = onOpenDialogueHistory,
                    onToggleRaw = { showRawOverlay = !showRawOverlay },
                    onPickControlButton = dispatchTouchCommand,
                )

                if (isLandscape) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // 左栏：100% 纯净无文字满高超清立绘框
                        MonsterTouchPortraitCard(
                            bitmap = portraitBmp,
                            charaName = state.charaName,
                            expression = state.expression,
                            actionType = actionAnimType,
                            actionSeq = actionAnimSeq,
                            primaryAccent = primaryAccent,
                            showHotspotDots = showHotspotDots,
                            selectedPart = selectedPart,
                            arousal = state.arousal,
                            diffBarExpanded = diffBarExpanded,
                            availableDiffs = availableDiffs,
                            localDiffIndex = localDiffIndex,
                            engineDiffButtons = state.diffToggleButtons,
                            isLandscape = true,
                            onTapBodyPart = handleBodyPartTap,
                            onSelectLocalDiff = { idx ->
                                localDiffIndex = idx
                                diffRefreshSeq++
                                diffBarExpanded = false
                            },
                            onPickEngineDiffButton = { btn ->
                                diffRefreshSeq++
                                diffBarExpanded = false
                                onPickButton(btn)
                            },
                            modifier = Modifier.weight(0.44f).fillMaxHeight(),
                        )

                        // 右栏：真实状态条 + 单行筛选 + 悬浮无外框 5 列小图标矩阵 + 纯净台词箱
                        Column(
                            modifier = Modifier.weight(0.56f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MonsterTouchStatusPanel(
                                state = state,
                                primaryAccent = primaryAccent,
                                expanded = showStatusExpanded,
                                onToggleExpand = { showStatusExpanded = !showStatusExpanded },
                            )

                            MonsterTouchUnifiedFilterRow(
                                activeFilter = activeFilter,
                                buttonsByPart = buttonsByPart,
                                quickRepeatButtons = state.quickRepeatButtons,
                                hasSystemButtons = cleanSystemButtons.isNotEmpty(),
                                directTouchExecute = directTouchExecute,
                                showHotspotDots = showHotspotDots,
                                primaryAccent = primaryAccent,
                                onSelectFilter = { activeFilter = it },
                                onPickQuickRepeat = dispatchTouchCommand,
                                onToggleDirectTouch = { directTouchExecute = !directTouchExecute },
                                onToggleHotspotDots = { showHotspotDots = !showHotspotDots },
                            )

                            // 无外框悬浮 5 列小图标矩阵（彻底告别表格容器！）
                            MonsterTouchFloatingIconGrid(
                                state = state,
                                selectedPart = selectedPart,
                                buttons = displayedButtons,
                                columns = 5,
                                primaryAccent = primaryAccent,
                                onPickButton = dispatchTouchCommand,
                                onTapAdvance = onTapAdvance,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )

                            MonsterTouchFeedbackBox(
                                state = state,
                                localTouchBubble = localTouchBubble,
                                primaryAccent = primaryAccent,
                                onTapAdvance = onTapAdvance,
                                onOpenHistory = onOpenDialogueHistory,
                            )
                        }
                    }
                } else {
                    // 竖屏布局：纯净立绘 + 状态 + 单行筛选 + 无框 4 列小图标矩阵 + 台词箱
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MonsterTouchPortraitCard(
                            bitmap = portraitBmp,
                            charaName = state.charaName,
                            expression = state.expression,
                            actionType = actionAnimType,
                            actionSeq = actionAnimSeq,
                            primaryAccent = primaryAccent,
                            showHotspotDots = showHotspotDots,
                            selectedPart = selectedPart,
                            arousal = state.arousal,
                            diffBarExpanded = diffBarExpanded,
                            availableDiffs = availableDiffs,
                            localDiffIndex = localDiffIndex,
                            engineDiffButtons = state.diffToggleButtons,
                            isLandscape = false,
                            onTapBodyPart = handleBodyPartTap,
                            onSelectLocalDiff = { idx ->
                                localDiffIndex = idx
                                diffRefreshSeq++
                                diffBarExpanded = false
                            },
                            onPickEngineDiffButton = { btn ->
                                diffRefreshSeq++
                                diffBarExpanded = false
                                onPickButton(btn)
                            },
                            modifier = Modifier.fillMaxWidth().weight(0.38f),
                        )

                        MonsterTouchStatusPanel(
                            state = state,
                            primaryAccent = primaryAccent,
                            expanded = showStatusExpanded,
                            onToggleExpand = { showStatusExpanded = !showStatusExpanded },
                        )

                        MonsterTouchUnifiedFilterRow(
                            activeFilter = activeFilter,
                            buttonsByPart = buttonsByPart,
                            quickRepeatButtons = state.quickRepeatButtons,
                            hasSystemButtons = cleanSystemButtons.isNotEmpty(),
                            directTouchExecute = directTouchExecute,
                            showHotspotDots = showHotspotDots,
                            primaryAccent = primaryAccent,
                            onSelectFilter = { activeFilter = it },
                            onPickQuickRepeat = dispatchTouchCommand,
                            onToggleDirectTouch = { directTouchExecute = !directTouchExecute },
                            onToggleHotspotDots = { showHotspotDots = !showHotspotDots },
                        )

                        MonsterTouchFloatingIconGrid(
                            state = state,
                            selectedPart = selectedPart,
                            buttons = displayedButtons,
                            columns = 4,
                            primaryAccent = primaryAccent,
                            onPickButton = dispatchTouchCommand,
                            onTapAdvance = onTapAdvance,
                            modifier = Modifier.weight(0.46f).fillMaxWidth(),
                        )

                        MonsterTouchFeedbackBox(
                            state = state,
                            localTouchBubble = localTouchBubble,
                            primaryAccent = primaryAccent,
                            onTapAdvance = onTapAdvance,
                            onOpenHistory = onOpenDialogueHistory,
                        )
                    }
                }
            }
        }

        if (showRawOverlay) {
            EraOcgRawFallbackOverlay(
                title = "${state.charaName} · 原始画面",
                rawLines = rawTailLines,
                generation = generation,
                onPickInlineButton = onPickInlineButton,
                onClose = { showRawOverlay = false },
            )
        }
    }
}

@Composable
private fun MonsterTouchPortraitCard(
    bitmap: Bitmap?,
    charaName: String,
    expression: EraExpression,
    actionType: PortraitActionType,
    actionSeq: Int,
    primaryAccent: Color,
    showHotspotDots: Boolean,
    selectedPart: OcgTouchBodyPart?,
    arousal: Int,
    diffBarExpanded: Boolean,
    availableDiffs: List<Int>,
    localDiffIndex: Int,
    engineDiffButtons: List<TurnButtonItem>,
    isLandscape: Boolean,
    onTapBodyPart: (OcgTouchBodyPart) -> Unit,
    onSelectLocalDiff: (Int) -> Unit,
    onPickEngineDiffButton: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardModifier =
        if (isLandscape) {
            modifier.hsrBevelGlass(
                cutDp = 12.dp,
                backgroundBrush = Brush.verticalGradient(listOf(Color(0x5522122E), Color(0x8C0A0816))),
                borderBrush =
                    Brush.linearGradient(
                        listOf(primaryAccent.copy(alpha = 0.72f), EraDuelTheme.GoldMetallic.copy(alpha = 0.65f)),
                    ),
                borderWidth = 1.dp,
                accentRim = primaryAccent,
                showSpecular = false,
                showCornerTicks = true,
            )
        } else {
            modifier.hsrBevelGlass(
                cutDp = 10.dp,
                borderBrush = Brush.linearGradient(listOf(primaryAccent, EraDuelTheme.GoldMetallic)),
                accentRim = primaryAccent,
                showSpecular = false,
            )
        }
    Box(modifier = cardModifier) {
        EraOcgPortraitStage(
            bitmap = bitmap,
            charaName = charaName,
            expression = expression,
            actionType = actionType,
            actionSeq = actionSeq,
            accentColor = primaryAccent,
            showBodyHotspots = showHotspotDots,
            selectedBodyPart = selectedPart,
            heartbeatIntensity = (arousal / 100f).coerceIn(0.15f, 1f),
            superResEnabled = EraDuelCardArtLoader.superResEnabled,
            onTapBodyPart = onTapBodyPart,
            modifier = Modifier.fillMaxSize(),
        )

        AnimatedVisibility(
            visible = diffBarExpanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xE0090A18))
                        .padding(
                            horizontal = if (isLandscape) 9.dp else 8.dp,
                            vertical = if (isLandscape) 6.dp else 5.dp,
                        ),
            ) {
                EraOcgDiffSelectorBar(
                    availableDiffs = availableDiffs,
                    selectedDiff = localDiffIndex,
                    engineDiffButtons = engineDiffButtons,
                    onSelectLocalDiff = onSelectLocalDiff,
                    onPickEngineButton = onPickEngineDiffButton,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun MonsterTouchTopBar(
    state: OcgCardReactUiState,
    primaryAccent: Color,
    diffBarExpanded: Boolean,
    localDiffIndex: Int,
    onToggleDiffBar: () -> Unit,
    onOpenHistory: () -> Unit,
    onToggleRaw: () -> Unit,
    onPickControlButton: (TurnButtonItem) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
        ) {
            val sceneBadgeText =
                when {
                    state.isReversedControl -> "⚡ 被逆推中"
                    state.returnToDuelButton != null -> "❤ 触摸怪兽"
                    else -> "❤ 亲密接触"
                }
            StigmaBadge(
                label = sceneBadgeText,
                accent = primaryAccent,
                backgroundColor = primaryAccent.copy(alpha = 0.22f),
            )
            Text(
                text = state.charaName,
                style = hsrTitleStyle(StigmaPalette.TextPrimary, 14.5.sp, FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            state.favorText?.let { fav ->
                StigmaBadge("♥ $fav", accent = StigmaPalette.RoseAccent, backgroundColor = StigmaPalette.RoseSoft)
            }
            StigmaBadge(
                label = state.clothingState.label,
                accent = StigmaPalette.StigmaGoldBright,
                backgroundColor = StigmaPalette.StigmaGoldSoft,
            )
            if (state.expression != EraExpression.NORMAL) {
                StigmaBadge("✦ ${state.expression.tag}", accent = StigmaPalette.StarlightHighlight, backgroundColor = Color(0x521E1838))
            }
            if (state.slot in 0..4) {
                val sideLabel = if (state.isSelfMonster) "己方#${state.slot + 1}" else "对方#${state.slot + 1}"
                StigmaBadge(
                    label = sideLabel,
                    accent = if (state.isSelfMonster) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed,
                    backgroundColor = Color(0x5512182B),
                )
            }
        }

        Row(
            modifier = Modifier.padding(start = 6.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.takeControlButtons.take(2).forEach { ctrlBtn ->
                val cleanLabel = formatCompactIconLabel(ctrlBtn.label)
                val isTakeBack = cleanLabel.contains("主导") || cleanLabel.contains("反客")
                StigmaButton(
                    label = if (isTakeBack) "⚡ $cleanLabel" else "↩ $cleanLabel",
                    onClick = { onPickControlButton(ctrlBtn) },
                    style = if (isTakeBack) StigmaButtonStyle.Gold else StigmaButtonStyle.Danger,
                    compact = true,
                    shape = StigmaShape.Pill,
                )
            }

            state.returnToDuelButton?.let { retBtn ->
                StigmaButton(
                    label = "↩ 返回决斗",
                    onClick = { onPickControlButton(retBtn) },
                    style = StigmaButtonStyle.Gold,
                    compact = true,
                    shape = StigmaShape.Pill,
                )
            }

            StigmaActionChip(
                label = monsterTouchDiffChipLabel(localDiffIndex),
                onClick = onToggleDiffBar,
                accent = if (diffBarExpanded) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                height = 26.dp,
            )
            StigmaActionChip(
                label = "台词",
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

@Composable
private fun MonsterTouchStatusPanel(
    state: OcgCardReactUiState,
    primaryAccent: Color,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    // 渲染层二次清洗 PALAM 名中的 "■■■■■■ | " 块状字符
    val cleanPalams = remember(state.palams) { cleanOcgPalams(state.palams) }
    val hasStamina = state.staminaCur != null && state.staminaMax != null && state.staminaMax > 0
    val hasEnergy = state.energyCur != null && state.energyMax != null && state.energyMax > 0
    val hasArousal = state.arousal > 0
    val hasAnyBar = hasStamina || hasEnergy || hasArousal
    val hasTags =
        cleanPalams.isNotEmpty() ||
            state.lastActionResult != null ||
            state.statDeltas.isNotEmpty() ||
            state.specialStates.isNotEmpty() ||
            state.marks.isNotEmpty()

    if (!hasAnyBar && !hasTags) return

    StigmaGlassPanel(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.FrostedFloat,
        borderBrush = Brush.horizontalGradient(listOf(primaryAccent.copy(alpha = 0.48f), StigmaPalette.StigmaGoldHairline)),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (hasAnyBar) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasStamina) {
                        TouchStatBarMini(
                            label = "体力",
                            valueText = "${state.staminaCur}/${state.staminaMax}",
                            progress = state.staminaCur!!.toFloat() / state.staminaMax!!.toFloat(),
                            startColor = Color(0xFFE11D48),
                            endColor = Color(0xFFFB7185),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (hasEnergy) {
                        TouchStatBarMini(
                            label = "精气",
                            valueText = "${state.energyCur}/${state.energyMax}",
                            progress = state.energyCur!!.toFloat() / state.energyMax!!.toFloat(),
                            startColor = Color(0xFF059669),
                            endColor = Color(0xFF5CE5BE),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (hasArousal) {
                        TouchStatBarMini(
                            label = "兴奋",
                            valueText = "${state.arousal}%",
                            progress = (state.arousal / 100f).coerceIn(0f, 1f),
                            startColor = Color(0xFF9333EA),
                            endColor = primaryAccent,
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                }
            }

            if (hasTags) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.lastActionResult?.let { res ->
                            val isFail = res.contains("失败")
                            StigmaBadge(
                                label = if (isFail) "✕ $res" else "✦ $res",
                                accent = if (isFail) StigmaPalette.Crimson else StigmaPalette.Emerald,
                                backgroundColor = if (isFail) StigmaPalette.CrimsonSoft else StigmaPalette.EmeraldSoft,
                            )
                        }
                        cleanPalams.take(if (expanded) 12 else 6).forEach { (k, lv) ->
                            val isHot = lv >= 3
                            StigmaBadge(
                                label = "$k Lv$lv",
                                accent = if (isHot) primaryAccent else StigmaPalette.StarlightHighlight,
                                backgroundColor = if (isHot) primaryAccent.copy(alpha = 0.20f) else Color(0x521F183B),
                            )
                        }
                        state.statDeltas.take(3).forEach { delta ->
                            val isNeg = delta.contains("-") || delta.contains("－")
                            StigmaBadge(
                                label = delta,
                                accent = if (isNeg) StigmaPalette.Crimson else StigmaPalette.StigmaGoldBright,
                                backgroundColor = Color(0x55181428),
                            )
                        }
                        state.specialStates.take(3).forEach { st ->
                            StigmaBadge(st, accent = EraDuelTheme.PinkTouch, backgroundColor = StigmaPalette.RoseSoft)
                        }
                    }

                    val hasExtraDetails =
                        hasMonsterTouchExtraStatusDetails(
                            cleanPalamCount = cleanPalams.size,
                            marks = state.marks,
                            clothesTop = state.clothesTop,
                            clothesBottom = state.clothesBottom,
                        )
                    if (hasExtraDetails) {
                        Text(
                            text = if (expanded) "收起 ▴" else "详情 ▾",
                            color = StigmaPalette.StigmaGoldBright,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 6.dp).clickable(onClick = onToggleExpand),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = expanded, enter = fadeIn(), exit = fadeOut()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StigmaDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.marks.forEach { mk ->
                            StigmaBadge(mk, accent = StigmaPalette.StigmaGoldBright, backgroundColor = StigmaPalette.StigmaGoldSoft)
                        }
                        val clothDesc = "${state.clothesTop.orEmpty()} ${state.clothesBottom.orEmpty()}".trim()
                        if (clothDesc.isNotEmpty()) {
                            Text(
                                text = "着装：$clothDesc",
                                color = StigmaPalette.TextTertiary,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TouchStatBarMini(
    label: String,
    valueText: String,
    progress: Float,
    startColor: Color,
    endColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, color = endColor, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Text(text = valueText, color = StigmaPalette.TextSecondary, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
        StigmaProgressBar(progress = progress, height = 4.5.dp, startColor = startColor, endColor = endColor)
    }
}

@Composable
private fun MonsterTouchUnifiedFilterRow(
    activeFilter: TouchUnifiedFilter,
    buttonsByPart: Map<OcgTouchBodyPart, List<TurnButtonItem>>,
    quickRepeatButtons: List<TurnButtonItem>,
    hasSystemButtons: Boolean,
    directTouchExecute: Boolean,
    showHotspotDots: Boolean,
    primaryAccent: Color,
    onSelectFilter: (TouchUnifiedFilter) -> Unit,
    onPickQuickRepeat: (TurnButtonItem) -> Unit,
    onToggleDirectTouch: () -> Unit,
    onToggleHotspotDots: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterPillChip(
            label = "✦ 全部",
            selected = activeFilter == TouchUnifiedFilter.All,
            accent = StigmaPalette.StigmaGoldBright,
            onClick = { onSelectFilter(TouchUnifiedFilter.All) },
        )
        // 把有效快捷重复直接并入这一行，不再额外占一整行高度
        quickRepeatButtons.take(2).forEach { qBtn ->
            val shortName = formatCompactIconLabel(qBtn.label).substringAfter(':').substringAfter('：').trim()
            if (shortName.isNotEmpty() && shortName != "决斗") {
                FilterPillChip(
                    label = "↻ $shortName",
                    selected = false,
                    accent = EraDuelTheme.PinkTouch,
                    onClick = { onPickQuickRepeat(qBtn) },
                )
            }
        }
        OcgTouchBodyPart.entries.forEach { part ->
            val cnt = buttonsByPart[part]?.size ?: 0
            if (cnt > 0 || (activeFilter as? TouchUnifiedFilter.BodyPart)?.part == part) {
                FilterPillChip(
                    label = if (cnt > 0) "${part.shortLabel}($cnt)" else part.shortLabel,
                    selected = (activeFilter as? TouchUnifiedFilter.BodyPart)?.part == part,
                    accent = primaryAccent,
                    onClick = { onSelectFilter(TouchUnifiedFilter.BodyPart(part)) },
                )
            }
        }
        FilterPillChip(
            label = "深入",
            selected = activeFilter == TouchUnifiedFilter.Service,
            accent = EraDuelTheme.PinkTouch,
            onClick = { onSelectFilter(TouchUnifiedFilter.Service) },
        )
        FilterPillChip(
            label = "衣着",
            selected = activeFilter == TouchUnifiedFilter.Clothes,
            accent = StigmaPalette.StigmaGold,
            onClick = { onSelectFilter(TouchUnifiedFilter.Clothes) },
        )
        if (hasSystemButtons) {
            FilterPillChip(
                label = "系统",
                selected = activeFilter == TouchUnifiedFilter.System,
                accent = StigmaPalette.StarlightHighlight,
                onClick = { onSelectFilter(TouchUnifiedFilter.System) },
            )
        }
        FilterPillChip(
            label = if (directTouchExecute) "直触:开" else "直触:关",
            selected = directTouchExecute,
            accent = StigmaPalette.CyanGlow,
            onClick = onToggleDirectTouch,
        )
        FilterPillChip(
            label = if (showHotspotDots) "星点:开" else "星点:关",
            selected = showHotspotDots,
            accent = StigmaPalette.StigmaGold,
            onClick = onToggleHotspotDots,
        )
    }
}

@Composable
private fun FilterPillChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(25.dp).clickable(onClick = onClick),
        shape = StigmaShape.Pill,
        color = if (selected) accent.copy(alpha = 0.22f) else Color(0x66151328),
        border =
            BorderStroke(
                width = if (selected) 0.95.dp else 0.65.dp,
                color = if (selected) accent else Color(0x2EFFFFFF),
            ),
    ) {
        Box(modifier = Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (selected) accent else StigmaPalette.TextSecondary,
                fontSize = 9.5.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

/**
 * 无厚重外框的悬浮 5 列紧凑小图标网格：
 * 彻底替代旧版表格式深色大框，每枚小图标 52dp 高，一屏直接呈现 15~20 项操作。
 */
@Composable
private fun MonsterTouchFloatingIconGrid(
    state: OcgCardReactUiState,
    selectedPart: OcgTouchBodyPart?,
    buttons: List<TurnButtonItem>,
    columns: Int,
    primaryAccent: Color,
    onPickButton: (TurnButtonItem) -> Unit,
    onTapAdvance: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        when {
            state.awaitingTapAdvance -> {
                Box(
                    modifier = Modifier.fillMaxSize().clickable(onClick = onTapAdvance),
                    contentAlignment = Alignment.Center,
                ) {
                    StigmaButton(
                        label = "✦ 点击继续接触演出 ▸",
                        onClick = onTapAdvance,
                        style = StigmaButtonStyle.Gold,
                        shape = StigmaShape.Pill,
                    )
                }
            }
            buttons.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "该分类暂无图标 · 点击「✦ 全部」查看所有操作",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 11.sp,
                    )
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(
                        buttons,
                        key = { idx, item -> "ticon_${idx}_${item.button.value}_${item.label}" },
                    ) { _, item ->
                        val isPartRecommended =
                            selectedPart != null && selectedPart.matchKeywords.any { item.label.contains(it) }
                        OcgCompactIconTile(
                            item = item,
                            highlighted = isPartRecommended,
                            defaultAccent = primaryAccent,
                            tileHeight = 52.dp,
                            onClick = { onPickButton(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MonsterTouchFeedbackBox(
    state: OcgCardReactUiState,
    localTouchBubble: String?,
    primaryAccent: Color,
    onTapAdvance: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val cleanNarration =
        remember(state.narrativeLines) {
            state.narrativeLines
                .map { it.trim() }
                .filterNot { isOcgScriptNoiseLine(it) }
                .takeLast(2)
                .joinToString("\n")
        }
    val primarySpoken = state.spokenLines.lastOrNull() ?: localTouchBubble
    val scroll = rememberScrollState()

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp, max = 88.dp)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.HeroCard,
                    borderBrush = Brush.horizontalGradient(listOf(primaryAccent.copy(alpha = 0.68f), StigmaPalette.StigmaGoldHairline)),
                    borderWidth = 0.85.dp,
                    accentRim = primaryAccent,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    if (state.awaitingTapAdvance) onTapAdvance() else onOpenHistory()
                }
                .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "♥ ${state.charaName}",
                color = primaryAccent,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = if (state.awaitingTapAdvance) "✦ 点击继续 ▸" else "对话记录 ›",
                color = StigmaPalette.StigmaGoldBright,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (!primarySpoken.isNullOrBlank()) {
                Text(
                    text = primarySpoken,
                    color = StigmaPalette.TextPrimary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            if (cleanNarration.isNotBlank()) {
                Text(
                    text = cleanNarration,
                    color = StigmaPalette.TextSecondary,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp,
                )
            }
            if (primarySpoken.isNullOrBlank() && cleanNarration.isBlank()) {
                Text(
                    text = "直接轻触立绘，或点选上方星铁小图标与 ${state.charaName} 互动。",
                    color = StigmaPalette.TextTertiary,
                    fontSize = 10.5.sp,
                )
            }
        }
    }
}
