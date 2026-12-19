@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

// =============================================================================
// 1. 星铁 × MD 盘面空间连锁星环齿轮与能量弧层（纯视觉，不拦截盘面触摸）
// =============================================================================

@Composable
internal fun MdChainPlaymatVfxLayer(
    chain: DuelChainSnapshot?,
    pulseProvider: () -> Float,
    isLandscape: Boolean,
    modifier: Modifier = Modifier,
) {
    if (chain == null || chain.links.isEmpty()) return

    val infinite = rememberInfiniteTransition(label = "hsrChainVfx")
    val gearSpinState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
            label = "chainGearSpin",
        )
    val dashFlowState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 56f,
            animationSpec = infiniteRepeatable(tween(480, easing = LinearEasing)),
            label = "chainDashFlow",
        )

    val popScale = remember { Animatable(1f) }
    val resolveShockwave = remember { Animatable(0f) }

    LaunchedEffect(chain.uid, chain.phase, chain.resolvingLink, chain.links.size) {
        if (chain.phase == DuelChainPhase.RESOLVING && chain.resolvingLink > 0) {
            launch {
                popScale.snapTo(1.30f)
                popScale.animateTo(1f, spring(dampingRatio = 0.50f, stiffness = 420f))
            }
            launch {
                resolveShockwave.snapTo(0.01f)
                resolveShockwave.animateTo(1f, tween(durationMillis = 480, easing = FastOutSlowInEasing))
                resolveShockwave.snapTo(0f)
            }
        } else {
            resolveShockwave.snapTo(0f)
            popScale.snapTo(0.32f)
            popScale.animateTo(1f, spring(dampingRatio = 0.46f, stiffness = 460f))
        }
    }

    val density = LocalDensity.current
    val ringDiameterDp = if (isLandscape) 46.dp else 38.dp
    val ringRadiusPx = with(density) { (ringDiameterDp * 0.5f).toPx() }
    val numShadow =
        remember {
            Shadow(color = Color(0xFF000000), offset = Offset(0f, 1.5f), blurRadius = 7f)
        }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val anchors =
            remember(chain.links, widthPx, heightPx, isLandscape) {
                computeChainAnchors(chain.links, widthPx, heightPx, isLandscape, density.density)
            }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val gearSpin = gearSpinState.value
            val dashFlow = dashFlowState.value
            val pulseAlpha = pulseProvider()
            val isResolving = chain.phase == DuelChainPhase.RESOLVING
            val flowPhase = if (isResolving) dashFlow else -dashFlow

            for (i in 0 until chain.links.lastIndex) {
                val fromLink = chain.links[i]
                val toLink = chain.links[i + 1]
                val p0 = anchors[i]
                val p1 = anchors[i + 1]

                val segResolved =
                    isResolving && chain.resolvingLink > 0 && toLink.linkNo > chain.resolvingLink
                val segActive =
                    isResolving && (toLink.linkNo == chain.resolvingLink || fromLink.linkNo == chain.resolvingLink)
                val segAlpha =
                    when {
                        segResolved -> 0.18f
                        segActive -> 0.98f
                        else -> 0.80f
                    }

                val fromColor = if (fromLink.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
                val toColor = if (toLink.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed

                drawHsrEnergyChainArc(
                    start = p0,
                    end = p1,
                    startColor = fromColor,
                    endColor = toColor,
                    alpha = segAlpha,
                    flowPhase = flowPhase,
                    isActiveBurst = segActive,
                )
            }

            chain.links.forEachIndexed { idx, link ->
                val center = anchors[idx]
                val isNewestBuild = !isResolving && idx == chain.links.lastIndex
                val isResolvingNow = link.status == DuelChainLinkStatus.RESOLVING_NOW
                val scale =
                    when {
                        isResolvingNow -> popScale.value * (1.08f + 0.08f * pulseAlpha)
                        isNewestBuild -> popScale.value
                        link.status == DuelChainLinkStatus.RESOLVED -> 0.78f
                        else -> 1f
                    }
                val nodeAlpha = if (link.status == DuelChainLinkStatus.RESOLVED) 0.28f else 1f
                drawHsrChainAstrolabeNode(
                    center = center,
                    radius = ringRadiusPx * scale,
                    link = link,
                    gearSpin = gearSpin,
                    pulseAlpha = pulseAlpha,
                    nodeAlpha = nodeAlpha,
                    shockwaveProgress = if (isResolvingNow) resolveShockwave.value else 0f,
                )
            }
        }

        chain.links.forEachIndexed { idx, link ->
            val center = anchors[idx]
            val halfPx = ringRadiusPx
            val isResolvingNow = link.status == DuelChainLinkStatus.RESOLVING_NOW
            val isNewestBuild = chain.phase == DuelChainPhase.BUILDING && idx == chain.links.lastIndex
            val textAlpha = if (link.status == DuelChainLinkStatus.RESOLVED) 0.30f else 1f
            val numColor =
                when (link.status) {
                    DuelChainLinkStatus.NEGATED -> EraDuelTheme.CrimsonAttack
                    DuelChainLinkStatus.RESOLVING_NOW -> EraDuelTheme.GoldSoft
                    else -> EraDuelTheme.TextPrimary
                }

            Box(
                modifier =
                    Modifier
                        .offset {
                            IntOffset(
                                x = (center.x - halfPx).roundToInt(),
                                y = (center.y - halfPx).roundToInt(),
                            )
                        }
                        .size(ringDiameterDp)
                        .graphicsLayer {
                            val s =
                                when {
                                    isResolvingNow -> popScale.value * (1.06f + 0.06f * pulseProvider())
                                    isNewestBuild -> popScale.value
                                    link.status == DuelChainLinkStatus.RESOLVED -> 0.80f
                                    else -> 1f
                                }
                            scaleX = s
                            scaleY = s
                            alpha = textAlpha
                        },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${link.linkNo}",
                    style =
                        TextStyle(
                            color = numColor,
                            fontSize = if (isLandscape) 18.sp else 15.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            shadow = numShadow,
                        ),
                )
                if (link.status == DuelChainLinkStatus.NEGATED) {
                    Text(
                        text = "无效",
                        color = Color(0xFFFFB4C2),
                        fontSize = 7.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier =
                            Modifier
                                .align(Alignment.BottomCenter)
                                .offset(y = 5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xEB6B0B24))
                                .padding(horizontal = 3.5.dp),
                    )
                } else if (isResolvingNow) {
                    Text(
                        text = "处理",
                        color = EraDuelTheme.GoldSoft,
                        fontSize = 7.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        modifier =
                            Modifier
                                .align(Alignment.BottomCenter)
                                .offset(y = 5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xEB0D2E4A))
                                .padding(horizontal = 3.5.dp),
                    )
                }
            }
        }
    }
}

// =============================================================================
// 2. 右上缘滑入式星铁连锁发动 / 结算 Cut-in 简报卡（绝不遮挡中央战场与底部手卡）
// =============================================================================

@Composable
internal fun MdChainCutInBanner(
    chain: DuelChainSnapshot?,
    gameDir: String?,
    superResEnabled: Boolean = true,
) {
    val focus = chain?.focusLink ?: return
    val triggerKey = "${chain.uid}|${chain.phase}|${chain.resolvingLink}|${focus.linkNo}|${focus.cardId}"

    var visible by remember { mutableStateOf(false) }
    val slideProgress = remember { Animatable(0f) }

    LaunchedEffect(triggerKey) {
        visible = true
        slideProgress.snapTo(0f)
        slideProgress.animateTo(1f, tween(durationMillis = 165, easing = FastOutSlowInEasing))
        delay(680)
        slideProgress.animateTo(0f, tween(durationMillis = 190))
        visible = false
    }

    if (!visible) return

    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = focus.artId,
        altArt = focus.altArt,
        maxDim = 384,
    )

    val isResolve = chain.phase == DuelChainPhase.RESOLVING
    val accent =
        when {
            focus.negated -> EraDuelTheme.CrimsonAttack
            isResolve -> EraDuelTheme.GoldGlow
            focus.isSelf -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.OppRed
        }
    val p = slideProgress.value

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                .displayCutoutPadding()
                .padding(top = 52.dp, end = 10.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        Box(
            modifier =
                Modifier
                    .widthIn(min = 216.dp, max = 278.dp)
                    .height(54.dp)
                    .graphicsLayer {
                        alpha = p
                        translationX = (1f - p) * 110f
                        scaleY = 0.90f + 0.10f * p
                    }
                    .hsrBevelGlass(
                        cutDp = 9.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = Brush.horizontalGradient(listOf(accent, EraDuelTheme.GoldMetallic)),
                        borderWidth = 1.25.dp,
                        accentRim = accent,
                        showCornerTicks = true,
                    ),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                listOf(accent.copy(alpha = 0.24f), Color.Transparent, accent.copy(alpha = 0.12f)),
                            ),
                        )
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .border(1.dp, accent, RoundedCornerShape(5.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = focus.name,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            filterQuality = FilterQuality.High,
                            modifier = Modifier.fillMaxSize().ocgCardSuperRes(enabled = superResEnabled),
                        )
                    } else {
                        MdCardBackCanvas(accentColor = accent, modifier = Modifier.fillMaxSize())
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val badgeLabel =
                            when {
                                focus.negated -> "✕ 无效 C${focus.linkNo}"
                                isResolve -> "✦ 结算 C${focus.linkNo}"
                                else -> "⛓ CHAIN ${focus.linkNo}"
                            }
                        Text(
                            text = badgeLabel,
                            style = tightTextStyle(accent, 10.5.sp, FontWeight.Black, FontFamily.Monospace),
                        )
                        Text(
                            text = "[${if (focus.isSelf) "己" else "敌"}·${focus.zone.shortLabel}]",
                            style = tightTextStyle(EraDuelTheme.TextSecondary, 8.5.sp, FontWeight.SemiBold),
                        )
                    }
                    Text(
                        text = focus.name,
                        style = tightTextStyle(EraDuelTheme.TextPrimary, 11.5.sp, FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// =============================================================================
// 3. 右侧停靠式非交互连锁进程追踪器（连锁逆序结算期间在右侧展示实时链条）
// =============================================================================

@Composable
internal fun MdChainRightResolveTracker(
    chain: DuelChainSnapshot?,
    gameDir: String?,
    superResEnabled: Boolean = true,
    onInspectLink: (String) -> Unit = {},
) {
    if (chain == null || chain.links.isEmpty() || chain.waitingPrompt) return

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                .displayCutoutPadding()
                .padding(top = 112.dp, end = 8.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        Column(
            modifier =
                Modifier
                    .width(196.dp)
                    .hsrBevelGlass(
                        cutDp = 8.dp,
                        backgroundBrush = EraDuelTheme.GlassPanelBrush,
                        borderBrush = EraDuelTheme.GoldBorderBrush,
                        borderWidth = 0.9.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (chain.phase == DuelChainPhase.RESOLVING) "✦ 逆序结算中" else "⛓ 连锁构筑",
                    style = tightTextStyle(EraDuelTheme.GoldSoft, 9.5.sp, FontWeight.ExtraBold),
                )
                Text(
                    text = "C${chain.links.size}",
                    style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 9.5.sp, FontWeight.Black, FontFamily.Monospace),
                )
            }
            // 逆序展示（最新在最上，贴合逆序结算直觉）
            chain.links.asReversed().take(5).forEach { link ->
                MdRightChainStackRow(
                    link = link,
                    gameDir = gameDir,
                    superResEnabled = superResEnabled,
                    onClick = { onInspectLink(link.inspectButtonCode) },
                )
            }
        }
    }
}

// =============================================================================
// 4. 【核心改造】右侧滑入式星铁连锁确认交互侧栏（完全移除屏幕中下挡牌设计！）
// =============================================================================

@Composable
internal fun MdChainPromptOverlay(
    state: DuelChainPromptState,
    gameDir: String?,
    pulseAlpha: Float,
    isLandscape: Boolean,
    superResEnabled: Boolean = true,
    foilMode: DuelFoilMode = DuelFoilMode.AUTO_PRESTIGE,
    timeProvider: () -> Float = { 0f },
    onPickButton: (TurnButtonItem) -> Unit,
    onRawCommand: (String) -> Unit,
) {
    var collapsedForPeek by remember(state.chain.uid, state.optionCards.size) { mutableStateOf(false) }

    val enterAnim = remember(state.chain.uid, state.optionCards.size) { Animatable(0f) }
    LaunchedEffect(state.chain.uid, state.optionCards.size) {
        enterAnim.snapTo(0f)
        enterAnim.animateTo(1f, tween(durationMillis = 190, easing = FastOutSlowInEasing))
    }

    // 折叠看盘态：仅在最右侧停靠一枚极窄鎏金展开拉耳，100% 释放全盘面与手卡
    if (collapsedForPeek) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End))
                    .displayCutoutPadding()
                    .padding(end = 8.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(
                modifier =
                    Modifier
                        .width(44.dp)
                        .height(116.dp)
                        .hsrBevelGlass(
                            cutDp = 8.dp,
                            cutTopRight = false,
                            cutBottomRight = false,
                            backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                            borderBrush = EraDuelTheme.GoldBorderBrush,
                            borderWidth = 1.1.dp,
                            accentRim = EraDuelTheme.GoldGlow,
                        )
                        .clickable { collapsedForPeek = false },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("⛓", color = EraDuelTheme.GoldGlow, fontSize = 14.sp)
                    Text(
                        text = "展开\n连锁",
                        style = tightTextStyle(EraDuelTheme.GoldSoft, 9.5.sp, FontWeight.Bold),
                    )
                    Text(
                        text = "(${state.optionCards.size})",
                        style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 9.sp, FontWeight.Black, FontFamily.Monospace),
                    )
                }
            }
        }
        return
    }

    val panelWidth = if (isLandscape) 276.dp else 236.dp
    val slideX = (1f - enterAnim.value) * 140f

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End),
                )
                .displayCutoutPadding()
                .padding(top = 50.dp, bottom = 10.dp, end = 8.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier =
                Modifier
                    .width(panelWidth)
                    .fillMaxHeight()
                    .graphicsLayer {
                        alpha = enterAnim.value
                        translationX = slideX
                    }
                    .shadow(
                        elevation = 14.dp,
                        shape = EraDuelTheme.bevelShape(11.dp),
                        ambientColor = EraDuelTheme.GoldGlow.copy(alpha = 0.25f),
                    )
                    .hsrBevelGlass(
                        cutDp = 11.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush =
                            Brush.verticalGradient(
                                listOf(
                                    EraDuelTheme.GoldGlow.copy(alpha = 0.65f + 0.35f * pulseAlpha),
                                    EraDuelTheme.PlayerCyan.copy(alpha = 0.55f),
                                    EraDuelTheme.GoldMetallic.copy(alpha = 0.70f),
                                ),
                            ),
                        borderWidth = 1.25.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                        showCornerTicks = true,
                    )
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(horizontal = 9.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // 1. 顶部标题与连锁开关 + 折叠看盘
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text =
                            if (state.chain.links.isEmpty()) {
                                "✦ 效果发动确认"
                            } else {
                                "⛓ 连锁确认 · C${state.chain.links.size} → C${state.chain.links.size + 1}"
                            },
                        style = hsrTitleStyle(EraDuelTheme.GoldSoft, 11.5.sp, FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (state.optionCards.isNotEmpty()) "可选发动 ${state.optionCards.size} 张" else "当前无追加连锁",
                        style = tightTextStyle(EraDuelTheme.TextMuted, 8.5.sp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    state.toggleSettingButton?.let { toggleBtn ->
                        Surface(
                            modifier = Modifier.height(23.dp).clickable { onPickButton(toggleBtn) },
                            shape = EraDuelTheme.bevelShape(4.dp),
                            color = EraDuelTheme.PlayerCyanDeep.copy(alpha = 0.78f),
                            border = BorderStroke(0.75.dp, EraDuelTheme.PlayerCyan),
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text = state.chain.chainSettingLabel,
                                    style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 9.sp, FontWeight.Black, FontFamily.Monospace),
                                )
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier.height(23.dp).clickable { collapsedForPeek = true },
                        shape = EraDuelTheme.bevelShape(4.dp),
                        color = Color(0xCC1B1E38),
                        border = BorderStroke(0.7.dp, EraDuelTheme.GoldHairline),
                    ) {
                        Box(modifier = Modifier.padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = "收起 ▸",
                                style = tightTextStyle(EraDuelTheme.TextSecondary, 9.sp, FontWeight.SemiBold),
                            )
                        }
                    }
                }
            }

            // 2. 当前已堆叠连锁栈（紧凑竖排，点击单环查看卡面）
            if (state.chain.links.isNotEmpty()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 96.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x99070916))
                            .border(0.65.dp, EraDuelTheme.GoldHairline, RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        itemsIndexed(
                            state.chain.links.asReversed(),
                            key = { _, link -> "rstack_${link.linkNo}_${link.cardId}" },
                        ) { _, link ->
                            MdRightChainStackRow(
                                link = link,
                                gameDir = gameDir,
                                superResEnabled = superResEnabled,
                                onClick = { onRawCommand(link.inspectButtonCode) },
                            )
                        }
                    }
                }
            }

            // 3. 可发动卡片竖向列表（大图超分 + 镜碎/红碎流光 + 右手好点）
            if (state.optionCards.isEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color(0x66080B18)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "当前无可用连锁卡片",
                        style = tightTextStyle(EraDuelTheme.TextMuted, 10.5.sp),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(
                        state.optionCards,
                        key = { idx, opt -> "copt_r_${idx}_${opt.button.button.value}_${opt.cardId}" },
                    ) { idx, opt ->
                        MdRightChainOptionRow(
                            option = opt,
                            index = idx,
                            gameDir = gameDir,
                            pulseAlpha = pulseAlpha,
                            superResEnabled = superResEnabled,
                            foilMode = foilMode,
                            timeProvider = timeProvider,
                            onClick = { onPickButton(opt.button) },
                        )
                    }
                }
            }

            // 4. 底部确认结算 / 跳过时机大按钮
            state.confirmButton?.let { confirmBtn ->
                val hasLinks = state.chain.links.isNotEmpty()
                val btnAccent = if (hasLinks) EraDuelTheme.PlayerCyanBright else EraDuelTheme.OppRed
                val btnBg =
                    if (hasLinks) {
                        Brush.horizontalGradient(listOf(Color(0xEB0E3B5C), Color(0xEB152544)))
                    } else {
                        Brush.horizontalGradient(listOf(Color(0xEB52122A), Color(0xEB2A0D1D)))
                    }
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .hsrBevelGlass(
                                cutDp = 8.dp,
                                backgroundBrush = btnBg,
                                borderBrush = Brush.horizontalGradient(listOf(btnAccent, EraDuelTheme.GoldMetallic)),
                                borderWidth = 1.15.dp,
                                accentRim = btnAccent,
                            )
                            .clickable { onPickButton(confirmBtn) },
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (hasLinks) "✦ 确定结算" else "✕ 不发动",
                            style = tightTextStyle(Color.White, 12.sp, FontWeight.ExtraBold),
                        )
                        Text(
                            text = if (hasLinks) "逆序处理 C${state.chain.links.size}→1" else "跳过时机",
                            style = tightTextStyle(btnAccent, 9.sp, FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MdRightChainStackRow(
    link: DuelChainLinkItem,
    gameDir: String?,
    superResEnabled: Boolean,
    onClick: () -> Unit,
) {
    val bmp by rememberDuelCardBitmap(gameDir = gameDir, artId = link.artId, altArt = link.altArt, maxDim = 256)
    val isResolvingNow = link.status == DuelChainLinkStatus.RESOLVING_NOW
    val isResolved = link.status == DuelChainLinkStatus.RESOLVED
    val accent =
        when {
            link.negated -> EraDuelTheme.CrimsonAttack
            isResolvingNow -> EraDuelTheme.GoldGlow
            link.isSelf -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.OppRed
        }

    val bgAlpha =
        when {
            isResolvingNow -> 0.24f
            isResolved -> 0.06f
            else -> 0.12f
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(26.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(accent.copy(alpha = bgAlpha))
                .border(0.65.dp, accent.copy(alpha = if (isResolved) 0.28f else 0.78f), RoundedCornerShape(4.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "C${link.linkNo}",
            style = tightTextStyle(if (isResolvingNow) EraDuelTheme.GoldSoft else accent, 9.5.sp, FontWeight.Black, FontFamily.Monospace),
        )
        Box(
            modifier =
                Modifier
                    .size(18.dp)
                    .clip(RoundedCornerShape(3.dp)),
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = link.name,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    filterQuality = FilterQuality.Medium,
                    modifier = Modifier.fillMaxSize().ocgCardSuperRes(enabled = superResEnabled),
                )
            } else {
                MdCardBackCanvas(accentColor = accent, modifier = Modifier.fillMaxSize())
            }
        }
        Text(
            text = link.name,
            style =
                tightTextStyle(
                    if (isResolved) EraDuelTheme.TextMuted else EraDuelTheme.TextPrimary,
                    9.5.sp,
                    if (isResolvingNow) FontWeight.Bold else FontWeight.Medium,
                ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text =
                when (link.status) {
                    DuelChainLinkStatus.NEGATED -> "无效"
                    DuelChainLinkStatus.RESOLVING_NOW -> "处理"
                    DuelChainLinkStatus.RESOLVED -> "完"
                    DuelChainLinkStatus.WAITING -> link.zone.shortLabel
                },
            style = tightTextStyle(accent, 8.sp, FontWeight.Bold),
        )
    }
}

@Composable
private fun MdRightChainOptionRow(
    option: DuelChainOptionCard,
    index: Int,
    gameDir: String?,
    pulseAlpha: Float,
    superResEnabled: Boolean,
    foilMode: DuelFoilMode,
    timeProvider: () -> Float,
    onClick: () -> Unit,
) {
    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = option.cardId,
        altArt = 0,
        maxDim = 384,
    )
    val foilKind =
        when (foilMode) {
            DuelFoilMode.OFF -> DuelCardFoilKind.NONE
            DuelFoilMode.CRIMSON_25TH -> DuelCardFoilKind.CRIMSON_25TH
            DuelFoilMode.ROYAL_MIRROR, DuelFoilMode.AUTO_PRESTIGE -> DuelCardFoilKind.ROYAL_MIRROR
        }

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(62.dp)
                .hsrBevelGlass(
                    cutDp = 7.dp,
                    backgroundBrush = Brush.horizontalGradient(listOf(Color(0xEB1A2142), Color(0xEB0E1226))),
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(
                                EraDuelTheme.GoldGlow.copy(alpha = 0.58f + 0.42f * pulseAlpha),
                                EraDuelTheme.PlayerCyan.copy(alpha = 0.65f),
                            ),
                        ),
                    borderWidth = 1.1.dp,
                    accentRim = EraDuelTheme.GoldGlow,
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 6.dp, vertical = 5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 超分 + 镜碎实卡缩略图
            Box(
                modifier =
                    Modifier
                        .width(38.dp)
                        .height(52.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .border(0.95.dp, EraDuelTheme.GoldMetallic, RoundedCornerShape(4.dp))
                        .mdCardFoilOverlay(
                            foilKind = foilKind,
                            seed = ((option.cardId * 0.017f) + index * 0.29f) % 1f,
                            timeProvider = timeProvider,
                            cornerDp = 4.dp,
                            intensity = 0.88f,
                        ),
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = option.button.label,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        filterQuality = FilterQuality.High,
                        modifier = Modifier.fillMaxSize().ocgCardSuperRes(enabled = superResEnabled),
                    )
                } else {
                    MdCardBackCanvas(modifier = Modifier.fillMaxSize())
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(3.dp))
                                .background(EraDuelTheme.GoldGlow.copy(alpha = 0.20f))
                                .border(0.55.dp, EraDuelTheme.GoldMetallic.copy(alpha = 0.65f), RoundedCornerShape(3.dp))
                                .padding(horizontal = 4.5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "✦ ${option.zone.shortLabel}",
                            style = tightTextStyle(EraDuelTheme.GoldSoft, 8.sp, FontWeight.Bold),
                        )
                    }
                    Text(
                        text = "点击发动 ▸",
                        style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 8.sp, FontWeight.SemiBold),
                    )
                }
                Text(
                    text = option.button.label.trim(),
                    style = tightTextStyle(EraDuelTheme.TextPrimary, 10.sp, FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// =============================================================================
// 5. 坐标映射与星铁星环齿轮 / 能量弧绘制（全面支持主怪兽区 0..4 与共享 EX 槽 5/6）
// =============================================================================

internal fun computeChainAnchors(
    links: List<DuelChainLinkItem>,
    widthPx: Float,
    heightPx: Float,
    isLandscape: Boolean,
    density: Float,
): List<Offset> {
    val slotCounts = HashMap<String, Int>()
    return links.map { link ->
        val norm = baseNormalizedAnchor(link, isLandscape)
        val bucketKey =
            link.isSelf.toString() + "|" + link.zone + "|" +
                if (link.zone == DuelChainZone.MONSTER || link.zone == DuelChainZone.SPELL_TRAP) link.slot else 0
        val dupIndex = slotCounts.getOrDefault(bucketKey, 0)
        slotCounts[bucketKey] = dupIndex + 1

        val nudgeX =
            when {
                dupIndex == 0 -> 0f
                link.zone == DuelChainZone.HAND ->
                    (if (dupIndex % 2 == 1) 1 else -1) * ((dupIndex + 1) / 2) * 44f * density
                else -> -dupIndex * 26f * density
            }
        val nudgeY =
            when {
                dupIndex == 0 -> 0f
                link.zone == DuelChainZone.HAND -> -dupIndex * 10f * density
                else -> (if (link.isSelf) -1 else 1) * dupIndex * 20f * density
            }

        Offset(
            x = (norm.x * widthPx + nudgeX).coerceIn(28f * density, widthPx - 28f * density),
            y = (norm.y * heightPx + nudgeY).coerceIn(32f * density, heightPx - 32f * density),
        )
    }
}

internal fun baseNormalizedAnchor(
    link: DuelChainLinkItem,
    isLandscape: Boolean,
): Offset {
    val slotStartX = if (isLandscape) 0.21f else 0.20f
    val slotStepX = if (isLandscape) 0.145f else 0.148f
    val stSlotX = slotStartX + link.slot.coerceIn(0, 4) * slotStepX

    return when (link.zone) {
        DuelChainZone.MONSTER -> monsterSlotNormalizedOffset(link.slot, link.isSelf, isLandscape)
        DuelChainZone.SPELL_TRAP -> Offset(stSlotX, if (link.isSelf) 0.74f else 0.21f)
        DuelChainZone.HAND -> if (link.isSelf) Offset(0.56f, 0.89f) else Offset(0.18f, 0.08f)
        DuelChainZone.EXTRA -> if (link.isSelf) Offset(0.065f, 0.72f) else Offset(0.935f, 0.19f)
        DuelChainZone.GRAVEYARD -> if (link.isSelf) Offset(0.91f, 0.67f) else Offset(0.06f, 0.24f)
        DuelChainZone.BANISH -> if (link.isSelf) Offset(0.95f, 0.67f) else Offset(0.09f, 0.24f)
        DuelChainZone.DECK -> if (link.isSelf) Offset(0.93f, 0.77f) else Offset(0.065f, 0.16f)
        DuelChainZone.CREST_OR_OTHER -> Offset(0.46f, if (link.isSelf) 0.60f else 0.32f)
    }
}

private fun DrawScope.drawHsrEnergyChainArc(
    start: Offset,
    end: Offset,
    startColor: Color,
    endColor: Color,
    alpha: Float,
    flowPhase: Float,
    isActiveBurst: Boolean,
) {
    val dx = end.x - start.x
    val dy = end.y - start.y
    val dist = hypot(dx, dy).coerceAtLeast(1f)
    val arch = (dist * 0.16f).coerceIn(14f * density, 54f * density)
    val nx = -dy / dist
    val ny = dx / dist
    val ctrl = Offset((start.x + end.x) * 0.5f + nx * arch, (start.y + end.y) * 0.5f + ny * arch)

    val path =
        Path().apply {
            moveTo(start.x, start.y)
            quadraticTo(ctrl.x, ctrl.y, end.x, end.y)
        }

    val brush =
        Brush.linearGradient(
            colors =
                listOf(
                    startColor.copy(alpha = alpha),
                    EraDuelTheme.GoldSoft.copy(alpha = alpha),
                    endColor.copy(alpha = alpha),
                ),
            start = start,
            end = end,
        )

    drawPath(
        path = path,
        brush = brush,
        alpha = alpha * if (isActiveBurst) 0.44f else 0.22f,
        style = Stroke(width = (if (isActiveBurst) 11f else 8f) * density, cap = StrokeCap.Round),
    )
    drawPath(
        path = path,
        brush = brush,
        alpha = alpha,
        style =
            Stroke(
                width = (if (isActiveBurst) 4.0f else 3.0f) * density,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f * density, 10f * density), flowPhase * density),
            ),
    )
    drawPath(
        path = path,
        color = Color.White.copy(alpha = alpha * 0.76f),
        style =
            Stroke(
                width = 1.2f * density,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f * density, 18f * density), flowPhase * density),
            ),
    )
}

private fun DrawScope.drawHsrChainAstrolabeNode(
    center: Offset,
    radius: Float,
    link: DuelChainLinkItem,
    gearSpin: Float,
    pulseAlpha: Float,
    nodeAlpha: Float,
    shockwaveProgress: Float,
) {
    val primary =
        when (link.status) {
            DuelChainLinkStatus.NEGATED -> EraDuelTheme.CrimsonAttack
            DuelChainLinkStatus.RESOLVING_NOW -> EraDuelTheme.GoldGlow
            else -> if (link.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
        }

    // 逆序结算冲击波 + 10 枚星芒火花炸裂
    if (shockwaveProgress in 0.01f..0.99f) {
        val waveR = radius * (1.0f + shockwaveProgress * 1.65f)
        val waveAlpha = (1f - shockwaveProgress) * 0.88f
        drawCircle(
            color = primary.copy(alpha = waveAlpha),
            radius = waveR,
            center = center,
            style = Stroke(width = (3.4f * (1f - shockwaveProgress) + 0.9f) * density),
        )
        for (k in 0 until 10) {
            val a = (k * 36.0 * PI / 180.0).toFloat()
            val d = radius * (0.95f + shockwaveProgress * 1.45f)
            val spark = Offset(center.x + cos(a) * d, center.y + sin(a) * d)
            drawCircle(
                color = EraDuelTheme.GoldSoft.copy(alpha = waveAlpha),
                radius = (2.2f * (1f - shockwaveProgress) + 0.6f) * density,
                center = spark,
            )
        }
    }

    drawCircle(
        brush =
            Brush.radialGradient(
                colors =
                    listOf(
                        primary.copy(alpha = (0.38f + 0.25f * pulseAlpha) * nodeAlpha),
                        Color.Transparent,
                    ),
                center = center,
                radius = radius * 1.70f,
            ),
        radius = radius * 1.70f,
        center = center,
    )

    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(Color(0xF2191E3A), Color(0xF6070916)),
                center = center,
                radius = radius * 0.82f,
            ),
        radius = radius * 0.82f,
        center = center,
        alpha = nodeAlpha,
    )

    rotate(degrees = gearSpin, pivot = center) {
        val arcSize = Size(radius * 2f, radius * 2f)
        val topLeft = Offset(center.x - radius, center.y - radius)
        for (k in 0 until 6) {
            drawArc(
                color = primary.copy(alpha = (0.74f + 0.26f * pulseAlpha) * nodeAlpha),
                startAngle = k * 60f + 8f,
                sweepAngle = 42f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = 3.0f * density, cap = StrokeCap.Round),
            )
        }
    }

    rotate(degrees = -gearSpin * 1.45f, pivot = center) {
        drawCircle(
            color = EraDuelTheme.GoldSoft.copy(alpha = 0.82f * nodeAlpha),
            radius = radius * 0.72f,
            center = center,
            style =
                Stroke(
                    width = 1.35f * density,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f * density, 6f * density), 0f),
                ),
        )
    }

    if (link.status == DuelChainLinkStatus.NEGATED) {
        val slash = radius * 0.66f
        drawLine(
            color = EraDuelTheme.CrimsonAttack,
            start = Offset(center.x - slash, center.y - slash),
            end = Offset(center.x + slash, center.y + slash),
            strokeWidth = 3.2f * density,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = EraDuelTheme.CrimsonAttack,
            start = Offset(center.x + slash, center.y - slash),
            end = Offset(center.x - slash, center.y + slash),
            strokeWidth = 3.2f * density,
            cap = StrokeCap.Round,
        )
    }
}
