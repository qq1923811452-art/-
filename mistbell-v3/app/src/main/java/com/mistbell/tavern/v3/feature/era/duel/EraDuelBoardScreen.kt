@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.EraRichLine
import com.mistbell.tavern.v3.feature.era.EraTrace
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun EraDuelBoardScreen(
    duelState: EraDuelUiState,
    allButtons: List<TurnButtonItem>,
    rawLines: List<TurnDisplayLine>,
    generation: Long,
    gameDir: String?,
    isLandscape: Boolean,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onRawCommand: (String) -> Unit,
    onTapAdvance: () -> Unit,
    revision: Long = 0L,
    isAwaitingInput: Boolean = true,
) {
    val snapshot = duelState.snapshot ?: return
    val scope = rememberCoroutineScope()
    val normalizedButtons = remember(allButtons) { normalizeDuelProtocolButtons(allButtons) }
    val buttonByValue =
        remember(normalizedButtons) {
            normalizedButtons.associateBy { it.button.value.trim() }
        }

    var autoPassMode by remember { mutableStateOf(DuelAutoPassMode.AUTO_SMART) }
    var foilMode by remember { mutableStateOf(DuelFoilMode.AUTO_PRESTIGE) }
    var superResEnabled by remember { mutableStateOf(EraDuelCardArtLoader.superResEnabled) }
    var superResEpoch by remember { mutableIntStateOf(0) }
    var tilt3d by remember { mutableStateOf(true) }
    var vfxEnabled by remember { mutableStateOf(true) }

    var phaseMenuOpen by remember { mutableStateOf(false) }
    var settingsMenuOpen by remember { mutableStateOf(false) }
    var showRawBoard by remember { mutableStateOf(false) }
    var showDebugDrawer by remember { mutableStateOf(false) }
    var pendingPhaseAction by remember { mutableStateOf<Triple<String, Long, Long>?>(null) }
    var showStalledRecoveryBar by remember { mutableStateOf(false) }

    val shakeOffset = remember { Animatable(0f) }
    val damageFlash = remember { Animatable(0f) }

    LaunchedEffect(snapshot.lineUid, duelState.overlay) {
        phaseMenuOpen = false
    }

    // 阶段切换超时重试兜底：避免切战阶/主2/结束阶段时首包被丢弃或状态竞争导致卡死
    LaunchedEffect(pendingPhaseAction, generation, revision, isAwaitingInput, snapshot.phase) {
        val pending = pendingPhaseAction ?: return@LaunchedEffect
        val (code, sentGen, sentRev) = pending
        if (generation != sentGen || revision != sentRev) {
            pendingPhaseAction = null
            return@LaunchedEffect
        }
        if (!isAwaitingInput) return@LaunchedEffect
        delay(2200L)
        val stillSameFrame = pendingPhaseAction == pending && generation == sentGen && revision == sentRev
        if (stillSameFrame && isAwaitingInput) {
            EraTrace.mark("duel:phase_retry code=$code phase=${snapshot.phase} gen=$generation rev=$revision")
            pendingPhaseAction = null
            onRawCommand(code)
        }
    }

    // 引擎等待输入但无有效盘面/弹窗 prompt 防呆：绝不无限静默卡住
    LaunchedEffect(duelState.awaitingWithoutPrompt, isAwaitingInput, showRawBoard, generation, revision) {
        showStalledRecoveryBar = false
        if (!duelState.awaitingWithoutPrompt || !isAwaitingInput || showRawBoard) return@LaunchedEffect
        delay(900L)
        if (duelState.awaitingWithoutPrompt && isAwaitingInput && !showRawBoard) {
            EraTrace.mark(
                "duel:awaiting_without_prompt phase=${snapshot.phase} gen=$generation rev=$revision btns=${normalizedButtons.size}",
            )
            showStalledRecoveryBar = true
        }
    }

    MdDuelAutoPassEffect(
        mode = autoPassMode,
        duelState = duelState,
        buttonByValue = buttonByValue,
        isAwaitingInput = isAwaitingInput,
        generation = generation,
        revision = revision,
        pausedByRawOrMenu = showRawBoard || phaseMenuOpen || showDebugDrawer || settingsMenuOpen,
        onPickButton = onPickButton,
        onRawCommand = onRawCommand,
        onTapAdvance = onTapAdvance,
    )

    val appCtx = LocalContext.current
    LaunchedEffect(snapshot.lineUid, gameDir, superResEpoch) {
        EraDuelCardArtLoader.preloadSnapshotArts(appCtx, gameDir, snapshot)
    }

    // 120Hz 共享时钟：全在 Draw 阶段延迟读取，主盘面 0 重组
    val infinite = rememberInfiniteTransition(label = "hsrMdDuelClock")
    val pulseState =
        infinite.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(960), RepeatMode.Reverse),
            label = "mdPulseAlpha",
        )
    val sweepState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
            label = "mdSweepPhase",
        )
    val foilTimeState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 60f,
            animationSpec = infiniteRepeatable(tween(60_000, easing = LinearEasing)),
            label = "mdFoilClockSec",
        )
    val pulseProvider: () -> Float = remember(pulseState) { { pulseState.value } }
    val sweepProvider: () -> Float = remember(sweepState) { { sweepState.value } }
    val foilTimeProvider: () -> Float = remember(foilTimeState) { { foilTimeState.value } }

    val triggerPhaseAction: (TurnButtonItem) -> Unit = { btn ->
        val code = btn.button.value.trim()
        phaseMenuOpen = false
        EraTrace.mark("duel:phase_click code=$code phase=${snapshot.phase} gen=$generation rev=$revision")
        if (code in setOf("700", "900", "950", "1000")) {
            pendingPhaseAction = Triple(code, generation, revision)
        }
        onPickButton(btn)
    }

    val dispatchCode: (String) -> Unit = { code ->
        val hit = buttonByValue[code]
        if (hit != null) {
            onPickButton(hit)
        } else {
            onRawCommand(code)
        }
    }

    val phaseActionButtons =
        remember(normalizedButtons, snapshot.modeFlag) {
            val orderedCodes = listOf("9013", "9999", "700", "900", "950", "1000")
            orderedCodes.mapNotNull { code ->
                val btn = buttonByValue[code] ?: return@mapNotNull null
                if (code == "9013" && !btn.label.contains("胜利")) return@mapNotNull null
                btn
            }
        }

    val attackOverlay = duelState.overlay as? EraDuelUiOverlay.AttackTarget
    val isMainInteractive = duelState.overlay is EraDuelUiOverlay.None
    val isBattlePhase = snapshot.phase == DuelPhase.BATTLE

    val onTapPhaseAction: () -> Unit = {
        if (isMainInteractive) {
            if (phaseActionButtons.size == 1) {
                triggerPhaseAction(phaseActionButtons.first())
            } else if (phaseActionButtons.isNotEmpty()) {
                phaseMenuOpen = !phaseMenuOpen
            }
        }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .offset {
                    IntOffset(shakeOffset.value.roundToInt(), (shakeOffset.value * 0.45f).roundToInt())
                },
    ) {
        // 1. 崩坏：星穹铁道模拟宇宙 3D 决斗场全景画布
        MdEnhancedArenaBackdrop(
            isSelfTurn = snapshot.isSelfTurn,
            isBattlePhase = isBattlePhase,
            pulseProvider = pulseProvider,
            vfxEnabled = vfxEnabled,
        )

        // 2. 主体布局（横屏：20:9 三栏旗舰；竖屏：全宽 5 列黄金比例卡槽 + 上下紧凑资源带 + 全宽大扇形手卡）
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                        ),
                    )
                    .displayCutoutPadding()
                    .padding(horizontal = if (isLandscape) 8.dp else 6.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(if (isLandscape) 4.dp else 5.dp),
        ) {
            MdDuelTopBar(
                snapshot = snapshot,
                gameDir = gameDir,
                buttonByValue = buttonByValue,
                autoPassMode = autoPassMode,
                foilMode = foilMode,
                superResEnabled = superResEnabled,
                superResEpoch = superResEpoch,
                settingsOpen = settingsMenuOpen,
                isLandscape = isLandscape,
                onCycleAutoPass = { autoPassMode = autoPassMode.next() },
                onCycleFoil = { foilMode = foilMode.next() },
                onClickOpposer = { if (isMainInteractive) dispatchCode("1100") },
                onToggleChain = { if (isMainInteractive) dispatchCode("811") },
                onToggleSettings = { settingsMenuOpen = !settingsMenuOpen },
                onSurrenderOrEnd = {
                    if (isMainInteractive) {
                        val endBtn = buttonByValue["9013"] ?: buttonByValue["999"]
                        endBtn?.let(onPickButton)
                    }
                },
            )

            if (isLandscape) {
                // === 横屏经典三栏布局（100% 保持原貌）===
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MdLeftSymmetricFlank(
                        snapshot = snapshot,
                        buttonByValue = buttonByValue,
                        pulseProvider = pulseProvider,
                        enabled = isMainInteractive,
                        isLandscape = true,
                        onClickOppGy = { if (isMainInteractive) dispatchCode("802") },
                        onClickSelfExtra = { if (isMainInteractive) dispatchCode("800") },
                        onDispatch = dispatchCode,
                        modifier = Modifier.width(92.dp).fillMaxHeight(),
                    )

                    val density = LocalDensity.current.density
                    Box(
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .graphicsLayer {
                                    if (tilt3d) {
                                        rotationX = 9.5f
                                        cameraDistance = 21f * density
                                    }
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        MdPlaymatGrid(
                            snapshot = snapshot,
                            gameDir = gameDir,
                            isBattlePhase = isBattlePhase,
                            pulseProvider = pulseProvider,
                            sweepProvider = sweepProvider,
                            timeProvider = foilTimeProvider,
                            foilMode = foilMode,
                            superResEnabled = superResEnabled,
                            superResEpoch = superResEpoch,
                            attackOverlay = attackOverlay,
                            onClickEmptyExZone = { if (isMainInteractive) dispatchCode("800") },
                            onClickSelfMonster = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                            onClickOppMonster = { slot ->
                                if (attackOverlay != null) {
                                    attackOverlay.state.targetButtonsBySlot[slot.slot]?.let(onPickButton)
                                } else if (isMainInteractive) {
                                    dispatchCode(slot.buttonValue)
                                }
                            },
                            onClickSelfSt = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                            onClickOppSt = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                        )
                    }

                    MdRightSymmetricFlank(
                        snapshot = snapshot,
                        phaseActionButtons = phaseActionButtons,
                        phaseMenuOpen = phaseMenuOpen,
                        pulseProvider = pulseProvider,
                        sweepProvider = sweepProvider,
                        enabled = isMainInteractive,
                        isLandscape = true,
                        onClickSelfGy = { if (isMainInteractive) dispatchCode("801") },
                        onTapPhaseOrb = onTapPhaseAction,
                        onPickPhaseAction = triggerPhaseAction,
                        modifier = Modifier.width(92.dp).fillMaxHeight(),
                    )
                }
            } else {
                // === 竖屏专属全宽黄金比例布局 ===
                MdPortraitOppResourceStrip(
                    snapshot = snapshot,
                    enabled = isMainInteractive,
                    onClickOppGy = { if (isMainInteractive) dispatchCode("802") },
                    onDispatch = dispatchCode,
                )

                // 全宽牌桌 + 高度比例约束，彻底告别“瘦高竹竿”与 ATK/DEF 截字！
                BoxWithConstraints(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    val goldenHeight = (maxWidth * 1.24f).coerceAtMost(maxHeight)
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(goldenHeight),
                        contentAlignment = Alignment.Center,
                    ) {
                        MdPlaymatGrid(
                            snapshot = snapshot,
                            gameDir = gameDir,
                            isBattlePhase = isBattlePhase,
                            pulseProvider = pulseProvider,
                            sweepProvider = sweepProvider,
                            timeProvider = foilTimeProvider,
                            foilMode = foilMode,
                            superResEnabled = superResEnabled,
                            superResEpoch = superResEpoch,
                            attackOverlay = attackOverlay,
                            onClickEmptyExZone = { if (isMainInteractive) dispatchCode("800") },
                            onClickSelfMonster = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                            onClickOppMonster = { slot ->
                                if (attackOverlay != null) {
                                    attackOverlay.state.targetButtonsBySlot[slot.slot]?.let(onPickButton)
                                } else if (isMainInteractive) {
                                    dispatchCode(slot.buttonValue)
                                }
                            },
                            onClickSelfSt = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                            onClickOppSt = { slot -> if (isMainInteractive) dispatchCode(slot.buttonValue) },
                        )
                    }
                }

                MdPortraitSelfResourceAndPhaseStrip(
                    snapshot = snapshot,
                    buttonByValue = buttonByValue,
                    phaseActionButtons = phaseActionButtons,
                    phaseMenuOpen = phaseMenuOpen,
                    enabled = isMainInteractive,
                    onClickSelfExtra = { if (isMainInteractive) dispatchCode("800") },
                    onClickSelfGy = { if (isMainInteractive) dispatchCode("801") },
                    onTapPhaseAction = onTapPhaseAction,
                    onDispatch = dispatchCode,
                )
            }

            MdBottomHandDock(
                snapshot = snapshot,
                gameDir = gameDir,
                buttonByValue = buttonByValue,
                recentLog = duelState.recentLogLines.lastOrNull(),
                pulseProvider = pulseProvider,
                sweepProvider = sweepProvider,
                timeProvider = foilTimeProvider,
                foilMode = foilMode,
                superResEnabled = superResEnabled,
                superResEpoch = superResEpoch,
                enabled = isMainInteractive,
                isLandscape = isLandscape,
                onClickSelfPlate = { if (isMainInteractive) dispatchCode("1101") },
                onSwitchTab = { tabCode -> if (isMainInteractive) dispatchCode(tabCode) },
                onPagePrev = { if (isMainInteractive) dispatchCode("8080") },
                onPageNext = { if (isMainInteractive) dispatchCode("9090") },
                onClickCard = { card -> if (isMainInteractive) dispatchCode(card.buttonValue) },
            )
        }

        // 3. 受击绯红碎屏氛围闪光
        if (damageFlash.value > 0.01f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush =
                        Brush.radialGradient(
                            colors =
                                listOf(
                                    Color.Transparent,
                                    EraDuelTheme.CrimsonAttack.copy(alpha = damageFlash.value * 0.48f),
                                ),
                            center = Offset(size.width * 0.5f, size.height * 0.5f),
                            radius = size.maxDimension * 0.62f,
                        ),
                )
            }
        }

        // 4. 阶段推进星铁磨砂弹出菜单
        AnimatedVisibility(
            visible = phaseMenuOpen && isMainInteractive && phaseActionButtons.size > 1,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color(0x52000000))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { phaseMenuOpen = false },
            ) {
                Column(
                    modifier =
                        Modifier
                            .align(if (isLandscape) Alignment.CenterEnd else Alignment.BottomEnd)
                            .padding(
                                end = if (isLandscape) 106.dp else 12.dp,
                                bottom = if (isLandscape) 0.dp else 196.dp,
                            )
                            .width(184.dp)
                            .hsrBevelGlass(
                                cutDp = 10.dp,
                                backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                                borderBrush = EraDuelTheme.GoldBorderBrush,
                                borderWidth = 1.1.dp,
                                accentRim = EraDuelTheme.GoldGlow,
                                showCornerTicks = true,
                            )
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                            .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = "✦ 阶段跃迁",
                        style = hsrTitleStyle(EraDuelTheme.GoldSoft, 11.5.sp),
                    )
                    phaseActionButtons.forEach { btn ->
                        val code = btn.button.value.trim()
                        val accent =
                            when (code) {
                                "900" -> EraDuelTheme.CrimsonAttack
                                "950" -> EraDuelTheme.PlayerCyan
                                "9013" -> EraDuelTheme.GoldGlow
                                else -> EraDuelTheme.EmeraldOk
                            }
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(34.dp)
                                    .hsrBevelGlass(
                                        cutDp = 7.dp,
                                        backgroundBrush =
                                            Brush.horizontalGradient(listOf(accent.copy(0.28f), Color(0xCC11152A))),
                                        borderBrush = Brush.horizontalGradient(listOf(accent, EraDuelTheme.GoldHairline)),
                                        borderWidth = 0.95.dp,
                                        accentRim = accent,
                                    )
                                    .clickable {
                                        triggerPhaseAction(btn)
                                    },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = formatPhaseButtonLabel(btn),
                                style = tightTextStyle(Color.White, 11.5.sp, FontWeight.Bold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        // 5. 顶栏「⚙ 设定」星铁折叠视觉与调试面板
        AnimatedVisibility(
            visible = settingsMenuOpen,
            enter = fadeIn(tween(130)),
            exit = fadeOut(tween(110)),
            modifier = Modifier.fillMaxSize(),
        ) {
            MdHsrSettingsPopover(
                snapshot = snapshot,
                hasDebugBtn = snapshot.debugEnabled || buttonByValue.containsKey("8888"),
                foilMode = foilMode,
                superResEnabled = superResEnabled,
                tilt3d = tilt3d,
                vfxEnabled = vfxEnabled,
                onCycleFoil = { foilMode = foilMode.next() },
                onToggleSuperRes = {
                    val next = !superResEnabled
                    superResEnabled = next
                    EraDuelCardArtLoader.setSuperResEnabled(next)
                    superResEpoch++
                },
                onToggle3d = { tilt3d = !tilt3d },
                onToggleVfx = { vfxEnabled = !vfxEnabled },
                onToggleShortName = {
                    settingsMenuOpen = false
                    if (isMainInteractive) dispatchCode("810")
                },
                onOpenRaw = {
                    settingsMenuOpen = false
                    showRawBoard = true
                },
                onOpenDebug = {
                    settingsMenuOpen = false
                    if (snapshot.debugEnabled) {
                        showDebugDrawer = true
                    } else if (isMainInteractive) {
                        dispatchCode("8888")
                    }
                },
                onClose = { settingsMenuOpen = false },
            )
        }

        if (showDebugDrawer && snapshot.debugEnabled && isMainInteractive) {
            val debugBtns =
                remember(normalizedButtons) {
                    normalizedButtons.filter { btn ->
                        val id = btn.button.value.trim().toIntOrNull()
                        id != null && (id in 9000..9055 || id == 8888)
                    }
                }
            MdDebugQuickDrawer(
                buttons = debugBtns,
                onPick = { btn ->
                    showDebugDrawer = false
                    onPickButton(btn)
                },
                onClose = { showDebugDrawer = false },
            )
        }

        // 6. 全屏战斗/召唤/爆闪/右侧连锁与交互覆盖层
        if (!showRawBoard) {
            MdCardActionBurstVfxLayer(
                snapshot = snapshot,
                enabled = vfxEnabled,
            )

            MdLpDeltaVfxOverlay(
                selfLp = snapshot.self.lp,
                oppLp = snapshot.opponent.lp,
                enabled = vfxEnabled,
                onDamageImpact = { _, amount ->
                    val strength = if (amount >= 2000) 12f else 6.5f
                    scope.launch {
                        launch {
                            damageFlash.snapTo(1f)
                            damageFlash.animateTo(0f, tween(360))
                        }
                        repeat(5) { idx ->
                            val sign = if (idx % 2 == 0) 1f else -1f
                            shakeOffset.animateTo(sign * strength * (1f - idx * 0.18f), tween(36))
                        }
                        shakeOffset.animateTo(0f, tween(45))
                    }
                },
            )

            MdTurnPhaseSplashOverlay(
                turn = snapshot.turn,
                isSelfTurn = snapshot.isSelfTurn,
                phase = snapshot.phase,
                enabled = vfxEnabled,
            )

            if (vfxEnabled) {
                MdChainCutInBanner(
                    chain = duelState.activeChain,
                    gameDir = gameDir,
                    superResEnabled = superResEnabled,
                )
                MdDuelSummonBannerHost(
                    snapshot = snapshot,
                    rawLines = rawLines,
                    gameDir = gameDir,
                    isLandscape = isLandscape,
                )
            }

            MdChainRightResolveTracker(
                chain = duelState.activeChain,
                gameDir = gameDir,
                superResEnabled = superResEnabled,
                onInspectLink = { code -> if (isMainInteractive) onRawCommand(code) },
            )

            MdPulseDrivenOverlayHost(
                duelState = duelState,
                snapshot = snapshot,
                gameDir = gameDir,
                generation = generation,
                isLandscape = isLandscape,
                vfxEnabled = vfxEnabled,
                superResEnabled = superResEnabled,
                foilMode = foilMode,
                pulseState = pulseState,
                timeProvider = foilTimeProvider,
                attackOverlay = attackOverlay,
                onPickButton = onPickButton,
                onPickInlineButton = onPickInlineButton,
                onRawCommand = onRawCommand,
                onTapAdvance = onTapAdvance,
            )
        }

        if (showStalledRecoveryBar && !showRawBoard) {
            MdStalledPromptRecoveryBar(
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 10.dp),
                onTapAdvance = {
                    showStalledRecoveryBar = false
                    onTapAdvance()
                },
                onConfirm = {
                    showStalledRecoveryBar = false
                    onRawCommand("9999")
                },
                onCancel = {
                    showStalledRecoveryBar = false
                    onRawCommand("100")
                },
                onOpenRaw = {
                    showStalledRecoveryBar = false
                    showRawBoard = true
                },
            )
        }

        if (showRawBoard) {
            val isAwaitingTap = duelState.overlay is EraDuelUiOverlay.NarrationWait
            MdRawFallbackSheet(
                rawLines = rawLines,
                activeButtons = normalizedButtons,
                isAwaitingTap = isAwaitingTap,
                generation = generation,
                onPickButton = { btn ->
                    showRawBoard = false
                    onPickButton(btn)
                },
                onPickInlineButton = { btn ->
                    showRawBoard = false
                    onPickInlineButton(btn)
                },
                onRawCommand = { cmd ->
                    showRawBoard = false
                    onRawCommand(cmd)
                },
                onTapAdvance = {
                    showRawBoard = false
                    onTapAdvance()
                },
                onClose = { showRawBoard = false },
            )
        }
    }
}

@Composable
private fun MdPulseDrivenOverlayHost(
    duelState: EraDuelUiState,
    snapshot: EraDuelSnapshot,
    gameDir: String?,
    generation: Long,
    isLandscape: Boolean,
    vfxEnabled: Boolean,
    superResEnabled: Boolean,
    foilMode: DuelFoilMode,
    pulseState: State<Float>,
    timeProvider: () -> Float,
    attackOverlay: EraDuelUiOverlay.AttackTarget?,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onRawCommand: (String) -> Unit,
    onTapAdvance: () -> Unit,
) {
    val overlay = duelState.overlay
    val needsPulse =
        (vfxEnabled && attackOverlay != null) ||
            duelState.activeChain != null ||
            overlay !is EraDuelUiOverlay.None
    if (!needsPulse) return

    if (vfxEnabled && attackOverlay != null) {
        MdAttackLaserBeamLayer(
            state = attackOverlay.state,
            isLandscape = isLandscape,
            pulseAlpha = pulseState.value,
        )
    }

    MdChainPlaymatVfxLayer(
        chain = duelState.activeChain,
        pulseProvider = { pulseState.value },
        isLandscape = isLandscape,
    )

    when (overlay) {
        EraDuelUiOverlay.None -> Unit
        is EraDuelUiOverlay.ChainPrompt -> {
            MdChainPromptOverlay(
                state = overlay.state,
                gameDir = gameDir,
                pulseAlpha = pulseState.value,
                isLandscape = isLandscape,
                superResEnabled = superResEnabled,
                foilMode = foilMode,
                timeProvider = timeProvider,
                onPickButton = onPickButton,
                onRawCommand = onRawCommand,
            )
        }
        is EraDuelUiOverlay.CardInspector -> {
            MdCardInspectorOverlay(
                detail = overlay.detail,
                gameDir = gameDir,
                pulseAlpha = pulseState.value,
                onPickButton = onPickButton,
                onRawCommand = onRawCommand,
                isLandscape = isLandscape,
                superResEnabled = superResEnabled,
            )
        }
        is EraDuelUiOverlay.AttackTarget -> {
            MdAttackTargetOverlay(
                state = overlay.state,
                oppName = snapshot.opponent.name,
                pulseAlpha = pulseState.value,
                onPickButton = onPickButton,
            )
        }
        is EraDuelUiOverlay.ChoiceModal -> {
            MdChoiceAndListOverlay(
                title = overlay.title,
                contextLines = overlay.contextLines,
                items = overlay.items,
                navItems = overlay.navItems,
                generation = generation,
                isLandscape = isLandscape,
                onPickButton = onPickButton,
                onPickInlineButton = onPickInlineButton,
                gameDir = gameDir,
                snapshot = snapshot,
                choiceMeta = overlay.choiceMeta,
            )
        }
        is EraDuelUiOverlay.NarrationWait -> {
            MdDuelNarrationBanner(
                lines = overlay.lines,
                onTapAdvance = onTapAdvance,
            )
        }
    }
}

// =============================================================================
// 1. 中央 MD 牌桌网格（真·共享双 EX 怪兽区 + 双方 5×2 主怪兽与魔陷区）
// =============================================================================

@Composable
private fun MdPlaymatGrid(
    snapshot: EraDuelSnapshot,
    gameDir: String?,
    isBattlePhase: Boolean,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float,
    foilMode: DuelFoilMode,
    superResEnabled: Boolean,
    superResEpoch: Int,
    attackOverlay: EraDuelUiOverlay.AttackTarget?,
    onClickEmptyExZone: () -> Unit,
    onClickSelfMonster: (DuelMonsterSlot) -> Unit,
    onClickOppMonster: (DuelMonsterSlot) -> Unit,
    onClickSelfSt: (DuelSpellTrapSlot) -> Unit,
    onClickOppSt: (DuelSpellTrapSlot) -> Unit,
) {
    val leftEx = snapshot.sharedLeftEx
    val rightEx = snapshot.sharedRightEx
    val isExtraLinkActive =
        leftEx != null && rightEx != null && !leftEx.locked && !rightEx.locked && leftEx.isSelf == rightEx.isSelf

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 2.dp, vertical = 1.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // 第 1 行：对方魔陷区 × 5
        Row(modifier = Modifier.weight(0.54f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            snapshot.oppSpellTraps.forEach { st ->
                MdSpellTrapZoneCard(
                    slot = st,
                    gameDir = gameDir,
                    pulseProvider = pulseProvider,
                    sweepProvider = sweepProvider,
                    timeProvider = timeProvider,
                    foilMode = foilMode,
                    superResEnabled = superResEnabled,
                    superResEpoch = superResEpoch,
                    onClick = { onClickOppSt(st) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }

        // 第 2 行：对方主怪兽区 × 5（真实槽位 0..4）
        Box(modifier = Modifier.weight(0.92f).fillMaxWidth()) {
            if (snapshot.isOppMaximumActive) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth(0.62f)
                            .height(3.dp)
                            .background(EraDuelTheme.GoldGlow.copy(alpha = 0.72f)),
                )
            }
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                snapshot.oppMainMonsters.forEach { mon ->
                    val isTarget = attackOverlay?.state?.validOppSlots?.contains(mon.slot) == true
                    MdMonsterZoneCard(
                        slot = mon,
                        gameDir = gameDir,
                        isBattlePhase = isBattlePhase,
                        pulseProvider = pulseProvider,
                        sweepProvider = sweepProvider,
                        timeProvider = timeProvider,
                        foilMode = foilMode,
                        superResEnabled = superResEnabled,
                        superResEpoch = superResEpoch,
                        isAttackTarget = isTarget,
                        onClick = { onClickOppMonster(mon) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }

        // 第 3 行（中轴）：真·共享双 EX 怪兽区（槽位 5 左 EX 对齐第 2 列，槽位 6 右 EX 对齐第 4 列）
        Row(
            modifier = Modifier.weight(0.86f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.weight(1f))
            MdExMonsterZoneCard(
                slot = leftEx,
                zoneIndex = 0,
                extraActivatable = snapshot.extraActivatable,
                gameDir = gameDir,
                isBattlePhase = isBattlePhase,
                pulseProvider = pulseProvider,
                sweepProvider = sweepProvider,
                timeProvider = timeProvider,
                foilMode = foilMode,
                superResEnabled = superResEnabled,
                superResEpoch = superResEpoch,
                isAttackTarget =
                    leftEx?.let { !it.isSelf && attackOverlay?.state?.validOppSlots?.contains(it.slot) == true } == true,
                isAttackerSource =
                    leftEx?.let { it.isSelf && attackOverlay?.state?.attackerSlot == it.slot } == true,
                onClickEmptyOpenExtra = onClickEmptyExZone,
                onClickMonster = { mon ->
                    if (mon.isSelf) onClickSelfMonster(mon) else onClickOppMonster(mon)
                },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            Box(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isExtraLinkActive) "✦ EXTRA ✦" else "✦ EX ZONE ✦",
                    style =
                        tightTextStyle(
                            color =
                                if (isExtraLinkActive) {
                                    EraDuelTheme.GoldGlow
                                } else {
                                    EraDuelTheme.GoldMetallic.copy(alpha = 0.56f)
                                },
                            fontSize = 7.5.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        ),
                    maxLines = 1,
                )
            }
            MdExMonsterZoneCard(
                slot = rightEx,
                zoneIndex = 1,
                extraActivatable = snapshot.extraActivatable,
                gameDir = gameDir,
                isBattlePhase = isBattlePhase,
                pulseProvider = pulseProvider,
                sweepProvider = sweepProvider,
                timeProvider = timeProvider,
                foilMode = foilMode,
                superResEnabled = superResEnabled,
                superResEpoch = superResEpoch,
                isAttackTarget =
                    rightEx?.let { !it.isSelf && attackOverlay?.state?.validOppSlots?.contains(it.slot) == true } == true,
                isAttackerSource =
                    rightEx?.let { it.isSelf && attackOverlay?.state?.attackerSlot == it.slot } == true,
                onClickEmptyOpenExtra = onClickEmptyExZone,
                onClickMonster = { mon ->
                    if (mon.isSelf) onClickSelfMonster(mon) else onClickOppMonster(mon)
                },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            Spacer(modifier = Modifier.weight(1f))
        }

        // 第 4 行：己方主怪兽区 × 5（真实槽位 0..4）
        Box(modifier = Modifier.weight(0.92f).fillMaxWidth()) {
            if (snapshot.isSelfMaximumActive) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth(0.62f)
                            .height(3.dp)
                            .background(EraDuelTheme.GoldGlow.copy(alpha = 0.72f)),
                )
            }
            Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                snapshot.selfMainMonsters.forEach { mon ->
                    val isAttacker = attackOverlay?.state?.attackerSlot == mon.slot
                    MdMonsterZoneCard(
                        slot = mon,
                        gameDir = gameDir,
                        isBattlePhase = isBattlePhase,
                        pulseProvider = pulseProvider,
                        sweepProvider = sweepProvider,
                        timeProvider = timeProvider,
                        foilMode = foilMode,
                        superResEnabled = superResEnabled,
                        superResEpoch = superResEpoch,
                        isAttackerSource = isAttacker,
                        onClick = { onClickSelfMonster(mon) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }

        // 第 5 行：己方魔陷区 × 5
        Row(modifier = Modifier.weight(0.54f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            snapshot.selfSpellTraps.forEach { st ->
                MdSpellTrapZoneCard(
                    slot = st,
                    gameDir = gameDir,
                    pulseProvider = pulseProvider,
                    sweepProvider = sweepProvider,
                    timeProvider = timeProvider,
                    foilMode = foilMode,
                    superResEnabled = superResEnabled,
                    superResEpoch = superResEpoch,
                    onClick = { onClickSelfSt(st) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

// =============================================================================
// 1.5. 竖屏专属：敌我紧凑资源带 + 阶段控制条（把 100% 宽度留给 5 列牌桌！）
// =============================================================================

@Composable
private fun MdPortraitOppResourceStrip(
    snapshot: EraDuelSnapshot,
    enabled: Boolean,
    onClickOppGy: () -> Unit,
    onDispatch: (String) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(26.dp)
                .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MdStripInfoPill(
            text = "DECK ${snapshot.opponent.deckCount}",
            accent = if (snapshot.opponent.deckCount <= 5) EraDuelTheme.CrimsonAttack else EraDuelTheme.OppRed,
            enabled = false,
            onClick = {},
        )
        MdStripInfoPill(
            text = "敌墓${snapshot.opponent.gyCount}·除${snapshot.opponent.banishCount}",
            accent = EraDuelTheme.OppRedBright,
            enabled = enabled,
            onClick = onClickOppGy,
        )
        MdStripInfoPill(
            text = "EX ${snapshot.opponent.extraCount.coerceAtLeast(0)}",
            accent = EraDuelTheme.ImaginaryViolet,
            enabled = false,
            onClick = {},
        )
        if (snapshot.opponent.fieldSpellName.isNotBlank()) {
            MdStripInfoPill(
                text = "✦${snapshot.opponent.fieldSpellName.take(8)}",
                accent = EraDuelTheme.EmeraldOk,
                enabled = false,
                onClick = {},
            )
        }
        if (snapshot.isRidingDuel) {
            MdStripInfoPill(
                text = "敌Sp${snapshot.opponent.counters.speed}",
                accent = EraDuelTheme.OppRed,
                enabled = enabled,
                onClick = { onDispatch("556") },
            )
        }
        if (snapshot.opponent.counters.hasAny) {
            MdCounterMiniBox("敌", snapshot.opponent.counters, EraDuelTheme.OppRed)
        }
    }
}

@Composable
private fun MdPortraitSelfResourceAndPhaseStrip(
    snapshot: EraDuelSnapshot,
    buttonByValue: Map<String, TurnButtonItem>,
    phaseActionButtons: List<TurnButtonItem>,
    phaseMenuOpen: Boolean,
    enabled: Boolean,
    onClickSelfExtra: () -> Unit,
    onClickSelfGy: () -> Unit,
    onTapPhaseAction: () -> Unit,
    onDispatch: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(32.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val selfExtraCount = snapshot.self.extraCount.coerceAtLeast(0)
            MdStripInfoPill(
                text = if (snapshot.extraActivatable) "✦EX $selfExtraCount" else "EX $selfExtraCount",
                accent = if (snapshot.extraActivatable) EraDuelTheme.GoldGlow else EraDuelTheme.ImaginaryViolet,
                highlighted = snapshot.extraActivatable,
                enabled = enabled,
                onClick = onClickSelfExtra,
            )
            MdStripInfoPill(
                text = "${if (snapshot.gyActivatable) "✦" else ""}墓${snapshot.self.gyCount}·除${snapshot.self.banishCount}",
                accent = if (snapshot.gyActivatable) EraDuelTheme.GoldGlow else EraDuelTheme.PlayerCyan,
                highlighted = snapshot.gyActivatable,
                enabled = enabled,
                onClick = onClickSelfGy,
            )
            MdStripInfoPill(
                text = "DECK ${snapshot.self.deckCount}",
                accent = if (snapshot.self.deckCount <= 5) EraDuelTheme.CrimsonAttack else EraDuelTheme.StarlightSilver,
                enabled = false,
                onClick = {},
            )
            if (snapshot.self.fieldSpellName.isNotBlank()) {
                MdStripInfoPill(
                    text = "✦${snapshot.self.fieldSpellName.take(8)}",
                    accent = EraDuelTheme.EmeraldOk,
                    enabled = false,
                    onClick = {},
                )
            }
            if (snapshot.modeFlag == 2 && buttonByValue.containsKey("9999")) {
                MdStripInfoPill("✓确认", EraDuelTheme.GoldGlow, highlighted = true, enabled = enabled) {
                    onDispatch("9999")
                }
            }
            if (buttonByValue.containsKey("803")) {
                MdStripInfoPill("限制", EraDuelTheme.PlayerCyan, enabled = enabled) { onDispatch("803") }
            }
            if (buttonByValue.containsKey("804")) {
                MdStripInfoPill("纹章", EraDuelTheme.GoldMetallic, enabled = enabled) { onDispatch("804") }
            }
            if (buttonByValue.containsKey("812")) {
                MdStripInfoPill("辞典", EraDuelTheme.StarlightSilver, enabled = enabled) { onDispatch("812") }
            }
            if (buttonByValue.containsKey("815")) {
                MdStripInfoPill("备忘", EraDuelTheme.EmeraldOk, enabled = enabled) { onDispatch("815") }
            }
            if (snapshot.isRidingDuel) {
                MdStripInfoPill(
                    text = "己Sp${snapshot.self.counters.speed}",
                    accent = if (snapshot.ridingBoostReady) EraDuelTheme.GoldGlow else EraDuelTheme.PlayerCyan,
                    highlighted = snapshot.ridingBoostReady,
                    enabled = enabled,
                    onClick = { onDispatch("555") },
                )
            }
        }

        // 右侧固定阶段跃迁主按钮（单手大拇指一按切战阶/结束）
        val phaseAccent =
            when {
                phaseMenuOpen -> EraDuelTheme.GoldGlow
                !snapshot.isSelfTurn -> EraDuelTheme.OppRed
                snapshot.phase == DuelPhase.BATTLE -> EraDuelTheme.CrimsonAttack
                else -> EraDuelTheme.PlayerCyan
            }
        val phaseLabel =
            phaseActionButtons.singleOrNull()?.let { formatCompactPhaseHint(it) }
                ?: if (phaseActionButtons.isNotEmpty()) "${snapshot.phase.shortCode} 切换▸" else snapshot.phase.shortCode
        Box(
            modifier =
                Modifier
                    .height(30.dp)
                    .hsrBevelGlass(
                        cutDp = 6.dp,
                        backgroundBrush =
                            Brush.horizontalGradient(listOf(phaseAccent.copy(alpha = 0.30f), Color(0xD80D1126))),
                        borderBrush = Brush.horizontalGradient(listOf(phaseAccent, EraDuelTheme.GoldMetallic)),
                        borderWidth = 1.dp,
                        accentRim = phaseAccent,
                    )
                    .clickable(enabled = enabled && phaseActionButtons.isNotEmpty(), onClick = onTapPhaseAction)
                    .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = phaseLabel,
                style = tightTextStyle(Color.White, 10.sp, FontWeight.Black, FontFamily.Monospace),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MdStripInfoPill(
    text: String,
    accent: Color,
    highlighted: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .height(24.dp)
                .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        shape = EraDuelTheme.bevelShape(4.dp),
        color = if (highlighted) accent.copy(alpha = 0.24f) else Color(0xB80E1226),
        border = BorderStroke(if (highlighted) 0.9.dp else 0.65.dp, accent.copy(alpha = if (highlighted) 0.92f else 0.52f)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 6.5.dp), contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style =
                    tightTextStyle(
                        color = if (highlighted) accent else EraDuelTheme.TextPrimary,
                        fontSize = 8.8.sp,
                        fontWeight = if (highlighted) FontWeight.Black else FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                    ),
                maxLines = 1,
            )
        }
    }
}

// =============================================================================
// 2. 精简星铁顶栏（横屏单行 / 竖屏双行全显不裁切）
// =============================================================================

@Composable
private fun MdDuelTopBar(
    snapshot: EraDuelSnapshot,
    gameDir: String?,
    buttonByValue: Map<String, TurnButtonItem>,
    autoPassMode: DuelAutoPassMode,
    foilMode: DuelFoilMode,
    superResEnabled: Boolean,
    superResEpoch: Int,
    settingsOpen: Boolean,
    isLandscape: Boolean,
    onCycleAutoPass: () -> Unit,
    onCycleFoil: () -> Unit,
    onClickOpposer: () -> Unit,
    onToggleChain: () -> Unit,
    onToggleSettings: () -> Unit,
    onSurrenderOrEnd: () -> Unit,
) {
    val turnBorder =
        when {
            snapshot.phase == DuelPhase.BATTLE ->
                Brush.horizontalGradient(listOf(EraDuelTheme.CrimsonAttack, EraDuelTheme.GoldGlow, EraDuelTheme.CrimsonAttack))
            snapshot.isSelfTurn -> EraDuelTheme.SelfBorderBrush
            else -> EraDuelTheme.OppBorderBrush
        }

    val chainAccent =
        when (snapshot.chainMode) {
            0 -> EraDuelTheme.GoldGlow
            1 -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.TextMuted
        }
    val autoPassAccent =
        when (autoPassMode) {
            DuelAutoPassMode.AUTO_SMART -> EraDuelTheme.EmeraldOk
            DuelAutoPassMode.COUNTER_ONLY -> EraDuelTheme.PlayerCyan
            DuelAutoPassMode.MANUAL -> EraDuelTheme.TextMuted
        }
    val foilAccent =
        when (foilMode) {
            DuelFoilMode.CRIMSON_25TH -> EraDuelTheme.Crimson25thRuby
            DuelFoilMode.ROYAL_MIRROR -> EraDuelTheme.RoyalPrismCyan
            DuelFoilMode.AUTO_PRESTIGE -> EraDuelTheme.GoldGlow
            DuelFoilMode.OFF -> EraDuelTheme.TextMuted
        }
    val endBtn = buttonByValue["9013"] ?: buttonByValue["999"]
    val isWin = endBtn?.button?.value?.trim() == "9013" && endBtn.label.contains("胜利")
    val endLabel =
        when {
            isWin -> "🏆胜利"
            snapshot.isEraEventDuel -> "结束"
            else -> "认输"
        }
    val endAccent = if (isWin) EraDuelTheme.GoldGlow else EraDuelTheme.OppRed

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxWidth().height(46.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MdDuelistHudPlate(
                player = snapshot.opponent,
                isSelf = false,
                isActiveTurn = !snapshot.isSelfTurn,
                gameDir = gameDir,
                superResEnabled = superResEnabled,
                superResEpoch = superResEpoch,
                onClick = onClickOpposer,
                modifier = Modifier.width(214.dp).fillMaxHeight(),
            )

            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .hsrBevelGlass(
                            cutDp = 9.dp,
                            backgroundBrush = EraDuelTheme.GlassPanelBrush,
                            borderBrush = turnBorder,
                            borderWidth = 1.dp,
                            accentRim = if (snapshot.phase == DuelPhase.BATTLE) EraDuelTheme.CrimsonAttack else EraDuelTheme.GoldMetallic,
                            showCornerTicks = true,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "✦ T%02d".format(snapshot.turn),
                        style = hsrTitleStyle(EraDuelTheme.GoldSoft, 12.sp, FontWeight.Black),
                    )
                    Box(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (snapshot.isSelfTurn) EraDuelTheme.PlayerCyanDeep else EraDuelTheme.OppRedDeep)
                                .border(
                                    0.65.dp,
                                    if (snapshot.isSelfTurn) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed,
                                    RoundedCornerShape(4.dp),
                                )
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                    ) {
                        Text(
                            text = if (snapshot.isSelfTurn) "己方" else "对方",
                            style =
                                tightTextStyle(
                                    if (snapshot.isSelfTurn) EraDuelTheme.PlayerCyanBright else EraDuelTheme.OppRedBright,
                                    9.sp,
                                    FontWeight.ExtraBold,
                                ),
                        )
                    }
                    Text(
                        text = snapshot.phase.label,
                        style =
                            tightTextStyle(
                                if (snapshot.phase == DuelPhase.BATTLE) EraDuelTheme.CrimsonAttack else EraDuelTheme.TextPrimary,
                                11.sp,
                                FontWeight.Bold,
                            ),
                        maxLines = 1,
                    )
                }
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MdTopChip("连锁:" + snapshot.chainModeLabel, chainAccent, snapshot.chainMode != 2, onToggleChain)
                MdTopChip(autoPassMode.chipLabel, autoPassAccent, autoPassMode != DuelAutoPassMode.MANUAL, onCycleAutoPass)
                MdTopChip(foilMode.chipLabel, foilAccent, foilMode != DuelFoilMode.OFF, onCycleFoil)
                MdTopChip(if (settingsOpen) "⚙ 收起" else "⚙ 设定", EraDuelTheme.GoldMetallic, settingsOpen, onToggleSettings)
                if (endBtn != null) {
                    MdTopChip(endLabel, endAccent, active = true, onClick = onSurrenderOrEnd)
                }
            }
        }
    } else {
        // === 竖屏双行顶栏：第 1 行敌方铭牌 + 回合碑；第 2 行 5 核心开关一字排开全显 ===
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(42.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MdDuelistHudPlate(
                    player = snapshot.opponent,
                    isSelf = false,
                    isActiveTurn = !snapshot.isSelfTurn,
                    gameDir = gameDir,
                    superResEnabled = superResEnabled,
                    superResEpoch = superResEpoch,
                    onClick = onClickOpposer,
                    modifier = Modifier.weight(1.45f).fillMaxHeight(),
                )
                Box(
                    modifier =
                        Modifier
                            .weight(0.95f)
                            .fillMaxHeight()
                            .hsrBevelGlass(
                                cutDp = 8.dp,
                                backgroundBrush = EraDuelTheme.GlassPanelBrush,
                                borderBrush = turnBorder,
                                borderWidth = 1.dp,
                                accentRim =
                                    if (snapshot.phase == DuelPhase.BATTLE) {
                                        EraDuelTheme.CrimsonAttack
                                    } else {
                                        EraDuelTheme.GoldMetallic
                                    },
                                showCornerTicks = true,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "✦T%02d".format(snapshot.turn),
                                style = hsrTitleStyle(EraDuelTheme.GoldSoft, 10.5.sp, FontWeight.Black),
                            )
                            Text(
                                text = if (snapshot.isSelfTurn) "己方" else "对方",
                                style =
                                    tightTextStyle(
                                        if (snapshot.isSelfTurn) EraDuelTheme.PlayerCyanBright else EraDuelTheme.OppRedBright,
                                        9.sp,
                                        FontWeight.ExtraBold,
                                    ),
                            )
                        }
                        Text(
                            text = snapshot.phase.label,
                            style =
                                tightTextStyle(
                                    if (snapshot.phase == DuelPhase.BATTLE) EraDuelTheme.CrimsonAttack else EraDuelTheme.TextPrimary,
                                    9.5.sp,
                                    FontWeight.Bold,
                                ),
                            maxLines = 1,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MdTopChip("连锁:" + snapshot.chainModeLabel, chainAccent, snapshot.chainMode != 2, onToggleChain)
                MdTopChip(autoPassMode.chipLabel, autoPassAccent, autoPassMode != DuelAutoPassMode.MANUAL, onCycleAutoPass)
                MdTopChip(foilMode.chipLabel, foilAccent, foilMode != DuelFoilMode.OFF, onCycleFoil)
                MdTopChip(if (settingsOpen) "⚙收起" else "⚙设定", EraDuelTheme.GoldMetallic, settingsOpen, onToggleSettings)
                if (endBtn != null) {
                    MdTopChip(endLabel, endAccent, active = true, onClick = onSurrenderOrEnd)
                }
            }
        }
    }
}

// =============================================================================
// 3. 星铁决斗者铭牌（超分头像 + 鎏金倒角 + 丝滑能量血条）
// =============================================================================

@Composable
private fun MdDuelistHudPlate(
    player: DuelPlayerSummary,
    isSelf: Boolean,
    isActiveTurn: Boolean,
    gameDir: String?,
    superResEnabled: Boolean,
    superResEpoch: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val avatarBmp by rememberDuelAvatarBitmap(
        gameDir = gameDir,
        player = player,
        isSelf = isSelf,
        superResEpoch = superResEpoch,
    )
    val animatedLp by animateIntAsState(
        targetValue = player.lp,
        animationSpec = tween(durationMillis = 480),
        label = if (isSelf) "selfLp" else "oppLp",
    )
    val teamColor = if (isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
    val lpCritical = player.lp <= 2000
    val lpRatio = animatedLp.coerceIn(0, 8000) / 8000f

    Box(
        modifier =
            modifier
                .hsrBevelGlass(
                    cutDp = 8.dp,
                    backgroundBrush = EraDuelTheme.GlassPanelBrush,
                    borderBrush =
                        when {
                            isActiveTurn && isSelf -> EraDuelTheme.SelfBorderBrush
                            isActiveTurn -> EraDuelTheme.OppBorderBrush
                            else -> Brush.horizontalGradient(listOf(teamColor.copy(alpha = 0.42f), Color(0x20FFFFFF)))
                        },
                    borderWidth = if (isActiveTurn) 1.3.dp else 0.75.dp,
                    accentRim = if (isActiveTurn) teamColor else EraDuelTheme.GoldMetallic,
                    showCornerTicks = isActiveTurn,
                )
                .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 3.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (isSelf) EraDuelTheme.PlayerCyanDeep else EraDuelTheme.OppRedDeep)
                        .border(1.1.dp, if (isActiveTurn) EraDuelTheme.GoldGlow else teamColor, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (avatarBmp != null) {
                    Image(
                        bitmap = avatarBmp!!.asImageBitmap(),
                        contentDescription = player.name,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        filterQuality = FilterQuality.High,
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.72f),
                    )
                } else {
                    Text(
                        player.name.take(1).ifEmpty { if (isSelf) "P" else "E" },
                        style = tightTextStyle(EraDuelTheme.TextPrimary, 14.sp, FontWeight.ExtraBold),
                    )
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = player.name,
                        style = tightTextStyle(EraDuelTheme.TextPrimary, 10.5.sp, FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "手${player.handCount}",
                        style = tightTextStyle(EraDuelTheme.GoldSoft, 8.5.sp, FontWeight.Bold, FontFamily.Monospace),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .weight(1f)
                                .height(6.5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0x30FFFFFF))
                                .border(0.45.dp, Color(0x22FFFFFF), RoundedCornerShape(3.dp)),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth(lpRatio.coerceAtLeast(0.02f))
                                    .fillMaxHeight()
                                    .background(
                                        Brush.horizontalGradient(
                                            when {
                                                lpCritical -> listOf(Color(0xFFDC2626), Color(0xFFFF3860), Color(0xFFFFB0C4))
                                                isSelf -> listOf(Color(0xFF0284C7), EraDuelTheme.PlayerCyan, EraDuelTheme.GoldSoft)
                                                else -> listOf(Color(0xFF9F1239), EraDuelTheme.OppRed, EraDuelTheme.GoldSoft)
                                            },
                                        ),
                                    ),
                        )
                    }
                    Text(
                        text = if (animatedLp >= 9_999_999) "9999999+" else animatedLp.toString(),
                        style =
                            tightTextStyle(
                                if (lpCritical) EraDuelTheme.CrimsonAttack else EraDuelTheme.GoldSoft,
                                11.5.sp,
                                FontWeight.Black,
                                FontFamily.Monospace,
                            ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// =============================================================================
// 4. 横屏左右对称侧翼 + 星铁星穹罗盘阶段球
// =============================================================================

@Composable
private fun MdLeftSymmetricFlank(
    snapshot: EraDuelSnapshot,
    buttonByValue: Map<String, TurnButtonItem>,
    pulseProvider: () -> Float,
    enabled: Boolean,
    isLandscape: Boolean,
    onClickOppGy: () -> Unit,
    onClickSelfExtra: () -> Unit,
    onDispatch: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.5.dp),
        ) {
            MdMainDeckPedestal(
                deckCount = snapshot.opponent.deckCount,
                isSelf = false,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 29.dp else 24.dp),
            )
            MdGraveBanishPedestal(
                gyCount = snapshot.opponent.gyCount,
                banishCount = snapshot.opponent.banishCount,
                isSelf = false,
                gyActivatable = false,
                pulseProvider = pulseProvider,
                enabled = enabled,
                onClick = onClickOppGy,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 39.dp else 34.dp),
            )
        }

        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(3.5.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (snapshot.modeFlag == 2 && buttonByValue.containsKey("9999")) {
                MdRailButton(
                    label = "✓ 确认结束",
                    accent = EraDuelTheme.GoldGlow,
                    highlighted = true,
                    pulseProvider = pulseProvider,
                    enabled = enabled,
                ) { onDispatch("9999") }
            }
            if (snapshot.isRidingDuel) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    MdMiniRailChip("敌Sp" + snapshot.opponent.counters.speed, EraDuelTheme.OppRed, enabled, Modifier.weight(1f)) {
                        onDispatch("556")
                    }
                    MdMiniRailChip(
                        "己Sp" + snapshot.self.counters.speed,
                        if (snapshot.ridingBoostReady) EraDuelTheme.GoldGlow else EraDuelTheme.PlayerCyan,
                        enabled,
                        Modifier.weight(1f),
                    ) { onDispatch("555") }
                }
            }
            if (snapshot.opponent.counters.hasAny) {
                MdCounterMiniBox("敌", snapshot.opponent.counters, EraDuelTheme.OppRed)
            }
            if (snapshot.self.counters.hasAny) {
                MdCounterMiniBox("己", snapshot.self.counters, EraDuelTheme.PlayerCyan)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.5.dp)) {
                MdMiniRailChip("限制", EraDuelTheme.PlayerCyan, enabled && buttonByValue.containsKey("803"), Modifier.weight(1f)) {
                    onDispatch("803")
                }
                MdMiniRailChip("纹章", EraDuelTheme.GoldMetallic, enabled && buttonByValue.containsKey("804"), Modifier.weight(1f)) {
                    onDispatch("804")
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.5.dp)) {
                MdMiniRailChip("辞典", EraDuelTheme.StarlightSilver, enabled && buttonByValue.containsKey("812"), Modifier.weight(1f)) {
                    onDispatch("812")
                }
                if (buttonByValue.containsKey("815")) {
                    MdMiniRailChip("备忘", EraDuelTheme.EmeraldOk, enabled, Modifier.weight(1f)) {
                        onDispatch("815")
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.5.dp),
        ) {
            MdFieldZonePedestal(
                fieldSpellName = snapshot.self.fieldSpellName,
                isSelf = true,
                pulseProvider = pulseProvider,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 24.dp else 20.dp),
            )
            MdExtraDeckPedestal(
                count = snapshot.self.extraCount,
                isSelf = true,
                activatable = snapshot.extraActivatable,
                pulseProvider = pulseProvider,
                enabled = enabled,
                onClick = onClickSelfExtra,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 44.dp else 36.dp),
            )
        }
    }
}

@Composable
private fun MdRightSymmetricFlank(
    snapshot: EraDuelSnapshot,
    phaseActionButtons: List<TurnButtonItem>,
    phaseMenuOpen: Boolean,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    enabled: Boolean,
    isLandscape: Boolean,
    onClickSelfGy: () -> Unit,
    onTapPhaseOrb: () -> Unit,
    onPickPhaseAction: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.5.dp),
        ) {
            MdExtraDeckPedestal(
                count = snapshot.opponent.extraCount,
                isSelf = false,
                activatable = false,
                pulseProvider = pulseProvider,
                enabled = false,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 37.dp else 30.dp),
            )
            MdFieldZonePedestal(
                fieldSpellName = snapshot.opponent.fieldSpellName,
                isSelf = false,
                pulseProvider = pulseProvider,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 24.dp else 20.dp),
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MdPhaseControlOrb(
                phase = snapshot.phase,
                isSelfTurn = snapshot.isSelfTurn,
                actionCount = phaseActionButtons.size,
                singleActionHint = phaseActionButtons.singleOrNull()?.let { formatCompactPhaseHint(it) },
                isOpen = phaseMenuOpen,
                pulseProvider = pulseProvider,
                sweepProvider = sweepProvider,
                enabled = enabled && phaseActionButtons.isNotEmpty(),
                sizeDp = if (isLandscape) 68 else 56,
                onClick = onTapPhaseOrb,
            )
            val showQuickPhase = isLandscape && phaseActionButtons.size >= 2 && enabled && !phaseMenuOpen
            if (showQuickPhase) {
                val primaryNext = phaseActionButtons.first()
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(21.dp)
                            .hsrBevelGlass(
                                cutDp = 5.dp,
                                backgroundBrush =
                                    Brush.horizontalGradient(listOf(Color(0xD9591128), Color(0xD92B0C1C))),
                                borderBrush =
                                    Brush.horizontalGradient(listOf(EraDuelTheme.CrimsonAttack, EraDuelTheme.GoldMetallic)),
                                borderWidth = 0.85.dp,
                                accentRim = EraDuelTheme.CrimsonAttack,
                            )
                            .clickable { onPickPhaseAction(primaryNext) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatCompactPhaseHint(primaryNext),
                        style = tightTextStyle(Color(0xFFFFD4DF), 8.5.sp, FontWeight.ExtraBold),
                        maxLines = 1,
                    )
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.5.dp),
        ) {
            MdGraveBanishPedestal(
                gyCount = snapshot.self.gyCount,
                banishCount = snapshot.self.banishCount,
                isSelf = true,
                gyActivatable = snapshot.gyActivatable,
                pulseProvider = pulseProvider,
                enabled = enabled,
                onClick = onClickSelfGy,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 39.dp else 34.dp),
            )
            MdMainDeckPedestal(
                deckCount = snapshot.self.deckCount,
                isSelf = true,
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 29.dp else 24.dp),
            )
        }
    }
}

/** 星穹罗盘阶段控制球（6 扇区星轨刻度 + 反向旋转鎏金内环 + 核心四芒星）。 */
@Composable
private fun MdPhaseControlOrb(
    phase: DuelPhase,
    isSelfTurn: Boolean,
    actionCount: Int,
    singleActionHint: String?,
    isOpen: Boolean,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    enabled: Boolean,
    sizeDp: Int,
    onClick: () -> Unit,
) {
    val activeAccent =
        when {
            !isSelfTurn -> EraDuelTheme.OppRed
            phase == DuelPhase.BATTLE -> EraDuelTheme.CrimsonAttack
            else -> EraDuelTheme.PlayerCyan
        }
    val glowColor = if (isOpen) EraDuelTheme.GoldGlow else activeAccent

    Box(
        modifier =
            Modifier
                .size(sizeDp.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val pulseAlpha = pulseProvider()
            val sweep = sweepProvider()
            val r = size.minDimension * 0.5f
            val c = Offset(size.width * 0.5f, size.height * 0.5f)
            if (enabled) {
                drawCircle(
                    brush =
                        Brush.radialGradient(
                            listOf(glowColor.copy(alpha = 0.28f + 0.34f * pulseAlpha), Color.Transparent),
                            center = c,
                            radius = r * 1.36f,
                        ),
                    radius = r * 1.36f,
                    center = c,
                )
            }
            drawCircle(
                brush = Brush.radialGradient(listOf(Color(0xFF1F2242), Color(0xFF070917)), c, r),
                radius = r,
                center = c,
            )
            val strokeW = 3.2.dp.toPx()
            val inset = strokeW * 0.9f
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            DuelPhase.entries.forEachIndexed { idx, p ->
                val isCurrent = p == phase
                val segColor =
                    when {
                        isCurrent -> glowColor.copy(alpha = 0.74f + 0.26f * pulseAlpha)
                        idx < phase.ordinal -> EraDuelTheme.GoldMetallic.copy(alpha = 0.45f)
                        else -> Color(0x28FFFFFF)
                    }
                drawArc(
                    color = segColor,
                    startAngle = -90f + idx * 60f + 5f,
                    sweepAngle = 50f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round),
                )
            }
            rotate(degrees = sweep * 360f, pivot = c) {
                drawArc(
                    color = EraDuelTheme.GoldGlow.copy(alpha = 0.65f),
                    startAngle = 0f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(7.dp.toPx(), 7.dp.toPx()),
                    size = Size(size.width - 14.dp.toPx(), size.height - 14.dp.toPx()),
                    style = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round),
                )
                drawArc(
                    color = EraDuelTheme.GoldGlow.copy(alpha = 0.45f),
                    startAngle = 180f,
                    sweepAngle = 72f,
                    useCenter = false,
                    topLeft = Offset(7.dp.toPx(), 7.dp.toPx()),
                    size = Size(size.width - 14.dp.toPx(), size.height - 14.dp.toPx()),
                    style = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = phase.shortCode,
                style =
                    tightTextStyle(
                        if (phase == DuelPhase.BATTLE) EraDuelTheme.CrimsonAttack else EraDuelTheme.TextPrimary,
                        if (sizeDp >= 64) 15.5.sp else 12.5.sp,
                        FontWeight.Black,
                        FontFamily.Monospace,
                    ),
            )
            val subText =
                when {
                    singleActionHint != null -> singleActionHint
                    actionCount > 1 -> "切换 ▸"
                    else -> if (isSelfTurn) "己方" else "对方"
                }
            Text(
                text = subText,
                style = tightTextStyle(if (enabled) EraDuelTheme.GoldSoft else EraDuelTheme.TextMuted, 8.sp, FontWeight.Bold),
                maxLines = 1,
            )
        }
    }
}

// =============================================================================
// 5. 底部手卡展台（横屏：左右并排；竖屏：上层铭牌+Tab，下层 100% 全宽大扇形手卡！）
// =============================================================================

@Composable
private fun MdBottomHandDock(
    snapshot: EraDuelSnapshot,
    gameDir: String?,
    buttonByValue: Map<String, TurnButtonItem>,
    recentLog: String?,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float,
    foilMode: DuelFoilMode,
    superResEnabled: Boolean,
    superResEpoch: Int,
    enabled: Boolean,
    isLandscape: Boolean,
    onClickSelfPlate: () -> Unit,
    onSwitchTab: (String) -> Unit,
    onPagePrev: () -> Unit,
    onPageNext: () -> Unit,
    onClickCard: (DuelPileCard) -> Unit,
) {
    val totalInTab = if (snapshot.bottomTab == 1) snapshot.self.gyCount else snapshot.self.handCount
    val canPagePrev = snapshot.pageOffset > 0 && buttonByValue.containsKey("8080")
    val canPageNext = (snapshot.pageOffset + 20) < totalInTab && buttonByValue.containsKey("9090")
    val density = LocalDensity.current.density

    val handTrayContent: @Composable (Modifier) -> Unit = { trayMod ->
        Box(
            modifier =
                trayMod.hsrBevelGlass(
                    cutDp = 10.dp,
                    cutBottomLeft = false,
                    cutBottomRight = false,
                    backgroundBrush =
                        Brush.verticalGradient(listOf(Color(0xB8141730), Color(0xD9070916))),
                    borderBrush =
                        if (snapshot.bottomTab == 1) {
                            Brush.horizontalGradient(listOf(EraDuelTheme.ImaginaryViolet, EraDuelTheme.GoldHairline))
                        } else {
                            EraDuelTheme.SelfBorderBrush
                        },
                    borderWidth = 0.9.dp,
                    accentRim = if (snapshot.bottomTab == 1) EraDuelTheme.VioletAccent else EraDuelTheme.PlayerCyan,
                ),
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canPagePrev) MdPageArrowChip("‹", enabled, onPagePrev)

                if (snapshot.bottomCards.isEmpty()) {
                    Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Text(
                            if (snapshot.bottomTab == 1) "墓地暂无卡片" else "手卡为空",
                            style = tightTextStyle(EraDuelTheme.TextMuted, 11.sp),
                        )
                    }
                } else {
                    val count = snapshot.bottomCards.size
                    val mid = (count - 1) * 0.5f
                    LazyRow(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (count >= 8) 3.dp else 6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        itemsIndexed(
                            snapshot.bottomCards,
                            key = { _, card -> "${snapshot.bottomTab}_${card.index}_${card.cardId}" },
                        ) { idx, card ->
                            val fanNorm = if (count in 2..9) ((idx - mid) / maxOf(mid, 1f)).coerceIn(-1f, 1f) else 0f
                            val isLive = card.canActivate || card.canSummon || card.canMaxSummon
                            Box(
                                modifier =
                                    Modifier.graphicsLayer {
                                        rotationZ = fanNorm * 2.6f
                                        val arcDrop = abs(fanNorm) * 4.0f * density
                                        val liveLift = if (isLive) -3.5f * density else 0f
                                        translationY = arcDrop + liveLift
                                    },
                            ) {
                                MdHandCardTile(
                                    card = card,
                                    gameDir = gameDir,
                                    pulseProvider = pulseProvider,
                                    sweepProvider = sweepProvider,
                                    timeProvider = timeProvider,
                                    foilMode = foilMode,
                                    superResEnabled = superResEnabled,
                                    superResEpoch = superResEpoch,
                                    cardWidth = if (isLandscape) 72.dp else 68.dp,
                                    cardHeight = if (isLandscape) 96.dp else 92.dp,
                                    onClick = { if (enabled) onClickCard(card) },
                                )
                            }
                        }
                    }
                }

                if (canPageNext) MdPageArrowChip("›", enabled, onPageNext)
            }
        }
    }

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxWidth().height(104.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Column(
                modifier = Modifier.width(208.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                MdDuelistHudPlate(
                    player = snapshot.self,
                    isSelf = true,
                    isActiveTurn = snapshot.isSelfTurn,
                    gameDir = gameDir,
                    superResEnabled = superResEnabled,
                    superResEpoch = superResEpoch,
                    onClick = onClickSelfPlate,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                )
                Row(modifier = Modifier.fillMaxWidth().height(27.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MdBottomTabPill(
                        label = "手卡(" + snapshot.self.handCount + ")",
                        selected = snapshot.bottomTab == 0,
                        activatable = snapshot.handActivatable,
                        onClick = { onSwitchTab("8081") },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    MdBottomTabPill(
                        label = "墓地(" + snapshot.self.gyCount + ")",
                        selected = snapshot.bottomTab == 1,
                        activatable = snapshot.gyActivatable,
                        onClick = { onSwitchTab("8082") },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                if (!recentLog.isNullOrBlank()) {
                    Text(
                        recentLog,
                        style = tightTextStyle(EraDuelTheme.TextMuted, 8.5.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    )
                } else {
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }

            handTrayContent(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        // === 竖屏双层手卡底座：上层己方铭牌 + 手卡/墓地切页；下层 100% 全宽大扇形手卡！===
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(42.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MdDuelistHudPlate(
                    player = snapshot.self,
                    isSelf = true,
                    isActiveTurn = snapshot.isSelfTurn,
                    gameDir = gameDir,
                    superResEnabled = superResEnabled,
                    superResEpoch = superResEpoch,
                    onClick = onClickSelfPlate,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                MdBottomTabPill(
                    label = "手卡(${snapshot.self.handCount})",
                    selected = snapshot.bottomTab == 0,
                    activatable = snapshot.handActivatable,
                    onClick = { onSwitchTab("8081") },
                    modifier = Modifier.width(66.dp).height(34.dp),
                )
                MdBottomTabPill(
                    label = "墓地(${snapshot.self.gyCount})",
                    selected = snapshot.bottomTab == 1,
                    activatable = snapshot.gyActivatable,
                    onClick = { onSwitchTab("8082") },
                    modifier = Modifier.width(64.dp).height(34.dp),
                )
            }
            if (!recentLog.isNullOrBlank()) {
                Text(
                    recentLog,
                    style = tightTextStyle(EraDuelTheme.TextMuted, 8.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp),
                )
            }
            handTrayContent(Modifier.fillMaxWidth().height(98.dp))
        }
    }
}

// =============================================================================
// 6. 星铁折叠视觉/功能设定浮窗 + 辅助芯片与原文兜底抽屉
// =============================================================================

@Composable
private fun MdHsrSettingsPopover(
    snapshot: EraDuelSnapshot,
    hasDebugBtn: Boolean,
    foilMode: DuelFoilMode,
    superResEnabled: Boolean,
    tilt3d: Boolean,
    vfxEnabled: Boolean,
    onCycleFoil: () -> Unit,
    onToggleSuperRes: () -> Unit,
    onToggle3d: () -> Unit,
    onToggleVfx: () -> Unit,
    onToggleShortName: () -> Unit,
    onOpenRaw: () -> Unit,
    onOpenDebug: () -> Unit,
    onClose: () -> Unit,
) {
    val artStats = remember(superResEnabled, foilMode) { EraDuelCardArtLoader.stats() }
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x4A000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                )
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                .displayCutoutPadding()
                .padding(top = 52.dp, end = 10.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        Column(
            modifier =
                Modifier
                    .width(248.dp)
                    .hsrBevelGlass(
                        cutDp = 10.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = EraDuelTheme.GoldBorderBrush,
                        borderWidth = 1.1.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                        showCornerTicks = true,
                    )
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("✦ 星穹决斗视觉设定", style = hsrTitleStyle(EraDuelTheme.GoldSoft, 11.5.sp))
                Text(
                    text = "✕",
                    color = EraDuelTheme.OppRedBright,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(onClick = onClose).padding(horizontal = 4.dp),
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MdSettingTile(
                    label = foilMode.chipLabel,
                    accent = if (foilMode == DuelFoilMode.CRIMSON_25TH) EraDuelTheme.Crimson25thRuby else EraDuelTheme.GoldGlow,
                    active = foilMode != DuelFoilMode.OFF,
                    modifier = Modifier.weight(1f),
                    onClick = onCycleFoil,
                )
                MdSettingTile(
                    label = if (superResEnabled) "超分:开" else "超分:关",
                    accent = EraDuelTheme.EmeraldOk,
                    active = superResEnabled,
                    modifier = Modifier.weight(1f),
                    onClick = onToggleSuperRes,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MdSettingTile(
                    label = if (tilt3d) "3D视角:开" else "平面视角",
                    accent = EraDuelTheme.ImaginaryViolet,
                    active = tilt3d,
                    modifier = Modifier.weight(1f),
                    onClick = onToggle3d,
                )
                MdSettingTile(
                    label = if (vfxEnabled) "粒子特效:开" else "粒子特效:关",
                    accent = EraDuelTheme.PlayerCyan,
                    active = vfxEnabled,
                    modifier = Modifier.weight(1f),
                    onClick = onToggleVfx,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MdSettingTile(
                    label = if (snapshot.shortNameMode) "卡名:简称" else "卡名:全名",
                    accent = EraDuelTheme.StarlightSilver,
                    active = snapshot.shortNameMode,
                    modifier = Modifier.weight(1f),
                    onClick = onToggleShortName,
                )
                MdSettingTile(
                    label = "📜 原文盘面",
                    accent = EraDuelTheme.GoldSoft,
                    active = false,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenRaw,
                )
            }
            if (hasDebugBtn) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MdSettingTile(
                        label = if (snapshot.debugEnabled) "⚙ DBG 调试面板" else "● 开启 DBG 指令",
                        accent = EraDuelTheme.GoldGlow,
                        active = snapshot.debugEnabled,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenDebug,
                    )
                }
            }

            Text(
                text = "EMZ 共享双 EX 槽 · 超分 ${artStats.upscaledCount} 张 · 缓存 ${artStats.cachedMb}/${artStats.maxMb} MB",
                style =
                    tightTextStyle(
                        color = EraDuelTheme.TextMuted,
                        fontSize = 8.2.sp,
                        fontWeight = FontWeight.Normal,
                        fontFamily = FontFamily.Monospace,
                    ),
            )
        }
    }
}

@Composable
private fun MdSettingTile(
    label: String,
    accent: Color,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier.height(30.dp).clickable(onClick = onClick),
        shape = EraDuelTheme.bevelShape(6.dp),
        color = if (active) accent.copy(alpha = 0.22f) else Color(0x99101326),
        border = BorderStroke(0.8.dp, if (active) accent.copy(alpha = 0.88f) else EraDuelTheme.GoldHairline),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(
                text = label,
                style = tightTextStyle(if (active) accent else EraDuelTheme.TextSecondary, 9.5.sp, FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MdTopChip(
    label: String,
    accent: Color,
    active: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(26.dp).clickable(onClick = onClick),
        shape = EraDuelTheme.bevelShape(5.dp),
        color = if (active) accent.copy(alpha = 0.20f) else EraDuelTheme.PanelDark,
        border = BorderStroke(0.8.dp, if (active) accent.copy(alpha = 0.85f) else EraDuelTheme.GoldHairline),
    ) {
        Box(modifier = Modifier.padding(horizontal = 7.5.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                style =
                    tightTextStyle(
                        if (active) accent else EraDuelTheme.TextSecondary,
                        9.2.sp,
                        if (active) FontWeight.Bold else FontWeight.Medium,
                    ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MdRailButton(
    label: String,
    accent: Color,
    highlighted: Boolean = false,
    pulseProvider: () -> Float = { 0.7f },
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = EraDuelTheme.bevelShape(5.dp)
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .drawBehind {
                    if (highlighted) {
                        val p = pulseProvider()
                        drawRoundRect(
                            color = accent.copy(alpha = (0.55f + 0.45f * p).coerceIn(0f, 1f)),
                            style = Stroke(width = 1.1.dp.toPx()),
                            cornerRadius = CornerRadius(5.dp.toPx()),
                        )
                    }
                }
                .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = if (highlighted) accent.copy(alpha = 0.24f) else EraDuelTheme.PanelDark,
        border = if (highlighted) null else BorderStroke(0.75.dp, accent.copy(alpha = 0.55f)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 3.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                style =
                    tightTextStyle(
                        if (enabled) accent else EraDuelTheme.TextMuted.copy(alpha = 0.5f),
                        8.5.sp,
                        FontWeight.Bold,
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MdMiniRailChip(
    label: String,
    accent: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier.height(22.dp).clickable(enabled = enabled, onClick = onClick),
        shape = EraDuelTheme.bevelShape(4.dp),
        color = if (enabled) accent.copy(alpha = 0.14f) else Color(0x550B0D1D),
        border = BorderStroke(0.65.dp, if (enabled) accent.copy(alpha = 0.58f) else Color(0x22FFFFFF)),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 2.dp)) {
            Text(
                label,
                style =
                    tightTextStyle(
                        if (enabled) accent else EraDuelTheme.TextMuted.copy(alpha = 0.45f),
                        8.sp,
                        FontWeight.SemiBold,
                    ),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MdCounterMiniBox(
    prefix: String,
    counters: DuelPlayerCounters,
    accent: Color,
) {
    val tags =
        buildList {
            if (counters.countdown != 21) add("☠" + counters.countdown)
            if (counters.drug != 0) add("药" + counters.drug)
            if (counters.evil != 0) add("恶" + counters.evil)
            if (counters.poison != 0) add("毒" + counters.poison)
        }.joinToString(" ")
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(accent.copy(alpha = 0.16f))
                .border(0.6.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                .padding(horizontal = 5.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            prefix + ":" + tags,
            style = tightTextStyle(Color.White, 7.8.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MdBottomTabPill(
    label: String,
    selected: Boolean,
    activatable: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = if (activatable) EraDuelTheme.GoldGlow else EraDuelTheme.PlayerCyan
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = EraDuelTheme.bevelShape(5.dp),
        color = if (selected) accent.copy(alpha = 0.24f) else EraDuelTheme.PanelDark,
        border =
            BorderStroke(
                if (selected || activatable) 1.dp else 0.7.dp,
                when {
                    selected -> accent
                    activatable -> EraDuelTheme.GoldGlow.copy(alpha = 0.78f)
                    else -> EraDuelTheme.GoldHairline
                },
            ),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text(
                if (activatable) "✦" + label else label,
                style =
                    tightTextStyle(
                        if (selected || activatable) accent else EraDuelTheme.TextSecondary,
                        9.2.sp,
                        if (selected) FontWeight.Bold else FontWeight.Medium,
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MdPageArrowChip(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.width(24.dp).height(56.dp).clickable(enabled = enabled, onClick = onClick),
        shape = EraDuelTheme.bevelShape(5.dp),
        color = EraDuelTheme.PlayerCyan.copy(alpha = 0.18f),
        border = BorderStroke(0.8.dp, EraDuelTheme.PlayerCyan.copy(alpha = 0.72f)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(symbol, color = EraDuelTheme.PlayerCyanBright, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun MdDebugQuickDrawer(
    buttons: List<TurnButtonItem>,
    onPick: (TurnButtonItem) -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x66000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth(0.76f)
                    .hsrBevelGlass(
                        cutDp = 10.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = EraDuelTheme.GoldBorderBrush,
                        borderWidth = 1.1.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                        showCornerTicks = true,
                    )
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("⚙ Debug 调试指令", style = hsrTitleStyle(EraDuelTheme.GoldSoft, 12.sp))
                MdTopChip("关闭 ✕", EraDuelTheme.OppRed, active = true, onClick = onClose)
            }
            Column(
                modifier = Modifier.height(210.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                buttons.chunked(3).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { btn ->
                            Surface(
                                modifier = Modifier.weight(1f).height(34.dp).clickable { onPick(btn) },
                                shape = EraDuelTheme.bevelShape(6.dp),
                                color = Color(0xCC181B34),
                                border = BorderStroke(0.75.dp, EraDuelTheme.GoldMetallic.copy(alpha = 0.55f)),
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                    Text(
                                        btn.label,
                                        style = tightTextStyle(EraDuelTheme.TextPrimary, 10.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MdStalledPromptRecoveryBar(
    modifier: Modifier = Modifier,
    onTapAdvance: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onOpenRaw: () -> Unit,
) {
    Row(
        modifier =
            modifier
                .hsrBevelGlass(
                    cutDp = 8.dp,
                    backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                    borderBrush = EraDuelTheme.GoldBorderBrush,
                    borderWidth = 1.dp,
                    accentRim = EraDuelTheme.GoldGlow,
                )
                .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "⚠ 引擎等待响应",
            style = tightTextStyle(EraDuelTheme.GoldSoft, 10.5.sp, FontWeight.Bold),
            maxLines = 1,
        )
        MdTopChip("▶ 继续", EraDuelTheme.PlayerCyan, active = true, onClick = onTapAdvance)
        MdTopChip("✓ 确定", EraDuelTheme.EmeraldOk, active = true, onClick = onConfirm)
        MdTopChip("↩ 返回", EraDuelTheme.GoldSoft, active = false, onClick = onCancel)
        MdTopChip("📜 原文", EraDuelTheme.TextSecondary, active = false, onClick = onOpenRaw)
    }
}

@Composable
private fun MdRawFallbackSheet(
    rawLines: List<TurnDisplayLine>,
    activeButtons: List<TurnButtonItem>,
    isAwaitingTap: Boolean,
    generation: Long,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onRawCommand: (String) -> Unit,
    onTapAdvance: () -> Unit,
    onClose: () -> Unit,
) {
    val filtered =
        remember(rawLines) {
            rawLines.takeLast(140).filterNot { line ->
                val t = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
                EraDuelProtocolParser.isDuelProtocolLine(t)
            }
        }
    val listState = rememberLazyListState()
    LaunchedEffect(filtered.size) {
        if (filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }
    Box(modifier = Modifier.fillMaxSize().background(Color(0xEB050610)).padding(12.dp)) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "📜 Emuera 原版盘面与输出（点击内联按钮或下方快捷指令）",
                    style = hsrTitleStyle(EraDuelTheme.GoldSoft, 11.5.sp),
                )
                MdTopChip("返回星穹盘面 ✕", EraDuelTheme.PlayerCyan, active = true, onClick = onClose)
            }
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xCC090B18))
                        .border(0.7.dp, EraDuelTheme.PanelBorderSubtle, RoundedCornerShape(10.dp))
                        .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(filtered, key = { "raw_${it.uid}" }) { line ->
                    EraRichLine(
                        line = line,
                        generation = generation,
                        interactive = true,
                        onButtonClick = onPickInlineButton,
                        onBackgroundTap = {
                            if (isAwaitingTap) onTapAdvance()
                        },
                    )
                }
            }
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isAwaitingTap) {
                    item(key = "raw_tap_advance") {
                        MdTopChip("▶ 点击继续 (WAIT)", EraDuelTheme.PlayerCyan, active = true, onClick = onTapAdvance)
                    }
                }
                if (activeButtons.isNotEmpty()) {
                    items(activeButtons.take(20), key = { "raw_btn_${it.button.value}_${it.label}" }) { btn ->
                        val chipLabel =
                            btn.label.trim().ifEmpty { "[${btn.button.value.trim()}]" }.take(16)
                        MdTopChip(chipLabel, EraDuelTheme.GoldSoft, active = true) {
                            onPickButton(btn)
                        }
                    }
                } else if (!isAwaitingTap) {
                    item(key = "raw_safe_continue") {
                        MdTopChip("▶ 继续", EraDuelTheme.PlayerCyan, active = false, onClick = onTapAdvance)
                    }
                    item(key = "raw_safe_9999") {
                        MdTopChip("✓ 确定 [9999]", EraDuelTheme.EmeraldOk, active = false) {
                            onRawCommand("9999")
                        }
                    }
                    item(key = "raw_safe_100") {
                        MdTopChip("↩ 返回 [100]", EraDuelTheme.GoldSoft, active = false) {
                            onRawCommand("100")
                        }
                    }
                }
            }
        }
    }
}

internal fun formatPhaseButtonLabel(btn: TurnButtonItem): String {
    val code = btn.button.value.trim()
    val raw = btn.label.trim()
    return when (code) {
        "900" -> if (raw.contains("没有行动")) "⚔ 进入对方战阶" else "⚔ 进入战斗阶段"
        "950" -> if (raw.contains("没有行动")) "▶ 进入对方主阶2" else "▶ 进入主要阶段2"
        "1000" -> if (raw.contains("没有行动")) "⏭ 跳过并结束" else "⏭ 回合结束"
        "700" -> "▷▷ 继续对方回合"
        "9013" -> "🏆 胜利条件达成"
        "9999" -> "✓ 确认结束"
        else -> raw
    }
}

internal fun formatCompactPhaseHint(btn: TurnButtonItem): String =
    when (btn.button.value.trim()) {
        "900" -> "⚔ 战阶"
        "950" -> "▶ 主2"
        "1000" -> "⏭ 结束"
        "700" -> "▷▷ 继续"
        "9013" -> "🏆 胜利"
        "9999" -> "✓ 完成"
        else -> btn.label.take(4)
    }
