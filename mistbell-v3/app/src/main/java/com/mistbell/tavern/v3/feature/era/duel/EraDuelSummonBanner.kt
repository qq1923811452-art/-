@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class DuelSummonStyle(
    val enTitle: String,
    val cnTitle: String,
    val primaryColor: Color,
    val secondaryColor: Color,
    val isEpic: Boolean,
) {
    FUSION("FUSION SUMMON", "融合召唤", Color(0xFFB465DB), Color(0xFFF687C7), true),
    SYNCHRO("SYNCHRO SUMMON", "同调召唤", Color(0xFF5CE5BE), Color(0xFFF6FAFF), true),
    XYZ("XYZ SUMMON", "超量召唤", Color(0xFFFFE49E), Color(0xFF6CE2FF), true),
    LINK("LINK SUMMON", "连接召唤", Color(0xFF3898FF), Color(0xFF6CE2FF), true),
    RITUAL("RITUAL SUMMON", "仪式召唤", Color(0xFF5A92E6), Color(0xFFE6C882), true),
    HYPER("HYPER SUMMON", "超次元召唤", Color(0xFFFF2F5B), Color(0xFFC084FC), true),
    PENDULUM("PENDULUM SUMMON", "灵摆召唤", Color(0xFF24BA96), Color(0xFFFFE49E), true),
    MAXIMUM("MAXIMUM SUMMON", "极限召唤！！", Color(0xFFFFE49E), Color(0xFFFF2F5B), true),
    ACE("ACE MONSTER", "王牌降临", Color(0xFFE6C882), Color(0xFF6CE2FF), true),
    SPECIAL("SPECIAL SUMMON", "特殊召唤", Color(0xFF6CE2FF), Color(0xFFDAD5F5), false),
    NORMAL("NORMAL SUMMON", "通常召唤", Color(0xFFE6C882), Color(0xFFFFF4D1), false),
}

internal data class DuelSummonEvent(
    val uid: Long,
    val isSelf: Boolean,
    val summonTag: String,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val kindId: Int,
    val splitId: Int,
    val attributeId: Int,
    val level: Int,
    val atk: Int,
    val def: Int,
    val name: String,
) {
    val frameKind: DuelCardFrameKind get() = DuelCardFrameKind.fromKindId(kindId)
    val attribute: DuelAttribute get() = DuelAttribute.fromId(attributeId)
    val isPendulum: Boolean get() = splitId == 24

    val style: DuelSummonStyle
        get() =
            when {
                summonTag == "MAX" -> DuelSummonStyle.MAXIMUM
                frameKind == DuelCardFrameKind.FUSION -> DuelSummonStyle.FUSION
                frameKind == DuelCardFrameKind.SYNCHRO -> DuelSummonStyle.SYNCHRO
                frameKind == DuelCardFrameKind.XYZ -> DuelSummonStyle.XYZ
                frameKind == DuelCardFrameKind.LINK -> DuelSummonStyle.LINK
                frameKind == DuelCardFrameKind.RITUAL -> DuelSummonStyle.RITUAL
                frameKind == DuelCardFrameKind.HYPER -> DuelSummonStyle.HYPER
                isPendulum -> DuelSummonStyle.PENDULUM
                atk >= 2400 || level >= 7 -> DuelSummonStyle.ACE
                summonTag == "NS" -> DuelSummonStyle.NORMAL
                else -> DuelSummonStyle.SPECIAL
            }
}

/**
 * 召唤特效队列托管组件（支持协议 `@DUEL|SUMMON|` 与盘面增量双驱动去重）。
 */
@Composable
internal fun MdDuelSummonBannerHost(
    snapshot: EraDuelSnapshot,
    rawLines: List<TurnDisplayLine>,
    gameDir: String?,
    isLandscape: Boolean,
    superResEnabled: Boolean = EraDuelCardArtLoader.superResEnabled,
    foilMode: DuelFoilMode = DuelFoilMode.AUTO_PRESTIGE,
) {
    var lastLineUid by remember { mutableLongStateOf(rawLines.lastOrNull()?.uid ?: 0L) }
    var prevSelfMonsters by remember { mutableStateOf(snapshot.selfMonsters) }
    var prevOppMonsters by remember { mutableStateOf(snapshot.oppMonsters) }
    val recentSeenMs = remember { HashMap<String, Long>() }
    val queue = remember { mutableStateListOf<DuelSummonEvent>() }
    var activeEvent by remember { mutableStateOf<DuelSummonEvent?>(null) }

    fun enqueueIfFresh(ev: DuelSummonEvent) {
        if (ev.cardId <= 0 || ev.cardId == 999990) return
        val now = System.currentTimeMillis()
        val dedupKey = "${ev.isSelf}|${ev.cardId}"
        val prevMs = recentSeenMs[dedupKey]
        if (prevMs != null && now - prevMs < 2200L) return
        recentSeenMs[dedupKey] = now
        if (recentSeenMs.size > 40) {
            recentSeenMs.entries.removeAll { now - it.value > 5000L }
        }
        if (queue.size >= 3) {
            val dropIdx = queue.indexOfFirst { !it.style.isEpic }
            if (dropIdx >= 0) queue.removeAt(dropIdx) else queue.removeAt(0)
        }
        queue += ev
    }

    @Suppress("LoopWithTooManyJumpStatements")
    LaunchedEffect(rawLines.lastOrNull()?.uid) {
        val newest = rawLines.lastOrNull()?.uid ?: return@LaunchedEffect
        if (newest < lastLineUid) {
            lastLineUid = newest
            return@LaunchedEffect
        }
        var startIdx = rawLines.size
        while (startIdx > 0 && rawLines[startIdx - 1].uid > lastLineUid) {
            startIdx--
        }
        lastLineUid = newest
        for (i in startIdx until rawLines.size) {
            val line = rawLines[i]
            val first = line.entries.firstOrNull()?.segments?.firstOrNull()?.text ?: continue
            if (!first.startsWith("@DUEL|SUMMON|")) continue
            val txt = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
            parseSummonProtocolLine(line.uid, txt)?.let(::enqueueIfFresh)
        }
    }

    LaunchedEffect(snapshot.lineUid) {
        detectNewMonstersFromDiff(prevSelfMonsters, snapshot.selfMonsters, snapshot.lineUid)
            .forEach(::enqueueIfFresh)
        detectNewMonstersFromDiff(prevOppMonsters, snapshot.oppMonsters, snapshot.lineUid)
            .forEach(::enqueueIfFresh)
        prevSelfMonsters = snapshot.selfMonsters
        prevOppMonsters = snapshot.oppMonsters
    }

    LaunchedEffect(activeEvent, queue.size) {
        if (activeEvent == null && queue.isNotEmpty()) {
            activeEvent = queue.removeAt(0)
        }
    }

    val current = activeEvent ?: return
    if (current.style.isEpic) {
        MdEpicSummonCutIn(
            event = current,
            gameDir = gameDir,
            isLandscape = isLandscape,
            superResEnabled = superResEnabled,
            foilMode = foilMode,
            onFinished = { activeEvent = null },
        )
    } else {
        MdCompactSummonRibbon(
            event = current,
            gameDir = gameDir,
            superResEnabled = superResEnabled,
            foilMode = foilMode,
            onFinished = { activeEvent = null },
        )
    }
}

// =============================================================================
// 1. 崩坏：星穹铁道「终结技大招」级王牌召唤 Cut-In（1280px 超分 + 3D 红碎猛砸登场）
// =============================================================================

@Composable
private fun MdEpicSummonCutIn(
    event: DuelSummonEvent,
    gameDir: String?,
    isLandscape: Boolean,
    superResEnabled: Boolean,
    foilMode: DuelFoilMode,
    onFinished: () -> Unit,
) {
    val style = event.style
    val primary =
        if (style == DuelSummonStyle.ACE) {
            if (event.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
        } else {
            style.primaryColor
        }
    val secondary = if (style == DuelSummonStyle.ACE) EraDuelTheme.GoldGlow else style.secondaryColor

    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = event.artId,
        altArt = event.altArt,
        maxDim = EraDuelCardArtLoader.INSPECT_ART_MAX_DIM,
    )

    val cardFoil =
        when (foilMode) {
            DuelFoilMode.OFF -> DuelCardFoilKind.NONE
            DuelFoilMode.ROYAL_MIRROR -> DuelCardFoilKind.ROYAL_MIRROR
            DuelFoilMode.CRIMSON_25TH, DuelFoilMode.AUTO_PRESTIGE -> DuelCardFoilKind.CRIMSON_25TH
        }

    val enterAnim = remember(event.uid) { Animatable(0f) }
    val slamScale = remember(event.uid) { Animatable(1.42f) }
    val vfxPhase = remember(event.uid) { Animatable(0f) }
    val flashAlpha = remember(event.uid) { Animatable(0.82f) }
    val exitAlpha = remember(event.uid) { Animatable(1f) }

    LaunchedEffect(event.uid) {
        launch { enterAnim.animateTo(1f, tween(durationMillis = 190, easing = FastOutSlowInEasing)) }
        launch { slamScale.animateTo(1f, spring(dampingRatio = 0.56f, stiffness = Spring.StiffnessMediumLow)) }
        launch { flashAlpha.animateTo(0f, tween(durationMillis = 280, easing = FastOutSlowInEasing)) }
        launch { vfxPhase.animateTo(1f, tween(durationMillis = 1220, easing = LinearEasing)) }
        delay(980)
        exitAlpha.animateTo(0f, tween(durationMillis = 230))
        onFinished()
    }

    val enter = enterAnim.value
    val phase = vfxPhase.value
    val alphaAll = enter * exitAlpha.value
    val density = LocalDensity.current.density
    val bannerHeight = if (isLandscape) 144.dp else 150.dp
    val titleShadow =
        remember {
            Shadow(color = Color(0xF2000000), offset = Offset(0f, 2.5f), blurRadius = 10f)
        }
    val foilTimeProvider: () -> Float = remember(vfxPhase) { { vfxPhase.value * 4.5f } }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x6604050D).copy(alpha = alphaAll * 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onFinished,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(bannerHeight)
                    .graphicsLayer {
                        alpha = alphaAll
                        scaleY = 0.68f + 0.32f * enter
                    },
        ) {
            // 背景星轨大阵 + 放射碎晶火花 + 双金刃边轨
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawRect(
                    brush =
                        Brush.verticalGradient(
                            colors =
                                listOf(
                                    Color(0x0004050E),
                                    Color(0xF0080A18),
                                    Color(0xF70E1128),
                                    Color(0xF0080A18),
                                    Color(0x0004050E),
                                ),
                        ),
                )
                drawRect(
                    brush =
                        Brush.horizontalGradient(
                            colors =
                                listOf(
                                    Color.Transparent,
                                    primary.copy(alpha = 0.36f),
                                    secondary.copy(alpha = 0.24f),
                                    primary.copy(alpha = 0.34f),
                                    Color.Transparent,
                                ),
                        ),
                    topLeft = Offset(0f, h * 0.09f),
                    size = Size(w, h * 0.82f),
                )

                // 专属召唤方式几何星阵
                drawHsrSummonSignatureVfx(
                    style = style,
                    primary = primary,
                    secondary = secondary,
                    phase = phase,
                )

                // 22 枚从卡牌位置放射爆散的星铁碎晶火花
                val burstOrigin = Offset(w * 0.33f, h * 0.5f)
                for (k in 0 until 22) {
                    val a = (k * (360.0 / 22.0) * PI / 180.0).toFloat()
                    val speed = (0.35f + (k % 5) * 0.24f)
                    val dist = (24f + phase * 195f * speed) * density
                    val sx = burstOrigin.x + cos(a) * dist * 1.45f
                    val sy = burstOrigin.y + sin(a) * dist * 0.62f
                    val fade = (1f - phase).coerceIn(0f, 1f)
                    val col =
                        when {
                            k % 3 == 0 -> EraDuelTheme.GoldSoft
                            k % 2 == 0 -> primary
                            else -> secondary
                        }
                    if (k % 5 == 0) {
                        drawHsrStarlight(Offset(sx, sy), (4f + fade * 4f) * density, col, alpha = fade * 0.90f, withHalo = false)
                    } else {
                        drawCircle(col.copy(alpha = fade * 0.85f), (1.8f + (k % 3) * 0.8f) * density, Offset(sx, sy))
                    }
                }

                // 上下香槟鎏金 × 机制主题双锋刃边轨
                val edgeBrush =
                    Brush.horizontalGradient(
                        listOf(Color.Transparent, primary, EraDuelTheme.GoldSoft, secondary, primary, Color.Transparent),
                    )
                drawLine(edgeBrush, Offset(0f, h * 0.08f), Offset(w, h * 0.08f), strokeWidth = 2.4.dp.toPx())
                drawLine(edgeBrush, Offset(0f, h * 0.92f), Offset(w, h * 0.92f), strokeWidth = 2.4.dp.toPx())

                // 登场瞬间白金耀斑闪击
                if (flashAlpha.value > 0.01f) {
                    drawRect(color = EraDuelTheme.GoldSoft.copy(alpha = flashAlpha.value * 0.42f))
                }
            }

            // 前景：3D 猛砸落位 1280px 超分红碎卡面 + 典籍衬线召唤大标
            Row(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth(if (isLandscape) 0.80f else 0.94f)
                        .fillMaxHeight()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
            ) {
                val cardSlide = (1f - enter) * (if (event.isSelf) -120f else 120f) + phase * 10f
                val cardRotY = (1f - enter) * (if (event.isSelf) -28f else 28f) + (if (event.isSelf) 6f else -6f)
                Box(
                    modifier =
                        Modifier
                            .width(if (isLandscape) 94.dp else 82.dp)
                            .fillMaxHeight()
                            .graphicsLayer {
                                translationX = cardSlide
                                rotationY = cardRotY
                                rotationZ = if (event.isSelf) -3.2f else 3.2f
                                cameraDistance = 16f * density
                                scaleX = slamScale.value
                                scaleY = slamScale.value
                            }
                            .shadow(
                                elevation = 18.dp,
                                shape = RoundedCornerShape(9.dp),
                                ambientColor = primary,
                                spotColor = secondary,
                            )
                            .clip(RoundedCornerShape(9.dp))
                            .background(EraDuelTheme.frameBrushFor(event.frameKind, event.isPendulum))
                            .border(2.dp, EraDuelTheme.GoldGlow, RoundedCornerShape(9.dp))
                            .padding(2.dp)
                            .mdCardFoilOverlay(
                                foilKind = cardFoil,
                                seed = ((event.cardId * 0.019f) % 1f).let { if (it < 0f) it + 1f else it },
                                timeProvider = foilTimeProvider,
                                cornerDp = 7.dp,
                                intensity = 1.08f,
                            ),
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = event.name,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            filterQuality = FilterQuality.High,
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(7.dp))
                                    .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.84f, vibrance = 0.11f),
                        )
                    } else {
                        MdCardBackCanvas(accentColor = secondary, modifier = Modifier.fillMaxSize())
                    }

                    // 高速对角闪光掠过
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val sweepX = (phase * 2.2f - 0.5f) * size.width
                        drawLine(
                            brush =
                                Brush.linearGradient(
                                    listOf(Color.Transparent, Color.White.copy(alpha = 0.62f), Color.Transparent),
                                    start = Offset(sweepX - 24f, 0f),
                                    end = Offset(sweepX + 24f, size.height),
                                ),
                            start = Offset(sweepX - 18f, 0f),
                            end = Offset(sweepX + 28f, size.height),
                            strokeWidth = 22f * density,
                        )
                    }
                }

                val textSlide = (1f - enter) * (if (event.isSelf) 95f else -95f)
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .graphicsLayer { translationX = textSlide },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "✦ ${style.enTitle}",
                            style =
                                tightTextStyle(
                                    color = EraDuelTheme.GoldSoft,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                ).copy(letterSpacing = 1.8.sp),
                        )
                        Box(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(if (event.isSelf) EraDuelTheme.PlayerCyanDeep else EraDuelTheme.OppRedDeep)
                                    .border(
                                        0.75.dp,
                                        if (event.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed,
                                        RoundedCornerShape(4.dp),
                                    )
                                    .padding(horizontal = 6.dp, vertical = 1.5.dp),
                        ) {
                            Text(
                                text = if (event.isSelf) "己方" else "对方",
                                style = tightTextStyle(Color.White, 8.5.sp, FontWeight.Bold),
                            )
                        }
                    }

                    Text(
                        text = style.cnTitle,
                        style =
                            TextStyle(
                                color = primary,
                                fontSize = if (isLandscape) 15.5.sp else 14.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Serif,
                                shadow = titleShadow,
                            ),
                        maxLines = 1,
                    )
                    Text(
                        text = event.name,
                        style =
                            TextStyle(
                                color = EraDuelTheme.TextPrimary,
                                fontSize = if (isLandscape) 22.sp else 18.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Serif,
                                shadow = titleShadow,
                            ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(Color(0xD9070916))
                                    .border(0.8.dp, EraDuelTheme.GoldMetallic.copy(alpha = 0.78f), RoundedCornerShape(5.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(EraDuelTheme.attributeColorFor(event.attribute)),
                            )
                            val lvLabel =
                                when (event.frameKind) {
                                    DuelCardFrameKind.LINK -> "LINK-" + event.level
                                    DuelCardFrameKind.XYZ -> "RANK " + event.level
                                    else -> "LV " + event.level
                                }
                            Text(
                                text = lvLabel,
                                style = tightTextStyle(EraDuelTheme.GoldSoft, 10.sp, FontWeight.ExtraBold, FontFamily.Monospace),
                            )
                        }

                        val statText =
                            if (event.frameKind == DuelCardFrameKind.LINK) {
                                "ATK " + formatCompactStat(event.atk)
                            } else {
                                "ATK " + formatCompactStat(event.atk) + "  /  DEF " + formatCompactStat(event.def)
                            }
                        Text(
                            text = statText,
                            style =
                                TextStyle(
                                    color = EraDuelTheme.GoldSoft,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                    shadow = titleShadow,
                                ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// 2. 常规通召/特召精简星铁简报卡（右上缘滑入，绝不遮挡敌方与 EX 中轴）
// =============================================================================

@Composable
private fun MdCompactSummonRibbon(
    event: DuelSummonEvent,
    gameDir: String?,
    superResEnabled: Boolean,
    foilMode: DuelFoilMode,
    onFinished: () -> Unit,
) {
    val bmp by rememberDuelCardBitmap(gameDir = gameDir, artId = event.artId, altArt = event.altArt, maxDim = 384)
    val accent = if (event.isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
    val anim = remember(event.uid) { Animatable(0f) }

    LaunchedEffect(event.uid) {
        anim.animateTo(1f, tween(durationMillis = 150, easing = FastOutSlowInEasing))
        delay(480)
        anim.animateTo(0f, tween(durationMillis = 150))
        onFinished()
    }

    val p = anim.value
    val foilKind =
        when (foilMode) {
            DuelFoilMode.OFF -> DuelCardFoilKind.NONE
            DuelFoilMode.CRIMSON_25TH -> DuelCardFoilKind.CRIMSON_25TH
            DuelFoilMode.ROYAL_MIRROR, DuelFoilMode.AUTO_PRESTIGE -> DuelCardFoilKind.ROYAL_MIRROR
        }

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
                    .widthIn(min = 216.dp, max = 286.dp)
                    .height(52.dp)
                    .graphicsLayer {
                        alpha = p
                        translationX = (1f - p) * 90f
                    }
                    .hsrBevelGlass(
                        cutDp = 9.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = Brush.horizontalGradient(listOf(accent, EraDuelTheme.GoldMetallic)),
                        borderWidth = 1.15.dp,
                        accentRim = accent,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onFinished,
                    ),
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .border(0.95.dp, accent, RoundedCornerShape(5.dp))
                            .mdCardFoilOverlay(
                                foilKind = foilKind,
                                seed = ((event.cardId * 0.013f) % 1f).let { if (it < 0f) it + 1f else it },
                                timeProvider = { p * 2.5f },
                                cornerDp = 5.dp,
                                intensity = 0.85f,
                            ),
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = event.name,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            filterQuality = FilterQuality.High,
                            modifier = Modifier.fillMaxSize().ocgCardSuperRes(enabled = superResEnabled),
                        )
                    } else {
                        MdCardBackCanvas(accentColor = accent, modifier = Modifier.fillMaxSize())
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                    Text(
                        text = "✦ ${event.style.cnTitle} · ${if (event.isSelf) "己方" else "对方"}",
                        style = tightTextStyle(accent, 9.sp, FontWeight.ExtraBold),
                    )
                    Text(
                        text = event.name,
                        style = tightTextStyle(EraDuelTheme.TextPrimary, 11.5.sp, FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "ATK " + formatCompactStat(event.atk),
                    style = tightTextStyle(EraDuelTheme.GoldSoft, 10.sp, FontWeight.Black, FontFamily.Monospace),
                )
            }
        }
    }
}

// =============================================================================
// 3. 9 种召唤方式星铁级专属几何大阵绘制
// =============================================================================

private fun DrawScope.drawHsrSummonSignatureVfx(
    style: DuelSummonStyle,
    primary: Color,
    secondary: Color,
    phase: Float,
) {
    val w = size.width
    val h = size.height
    val cx = w * 0.34f
    val cy = h * 0.5f
    val spin = phase * 240f

    when (style) {
        DuelSummonStyle.FUSION -> {
            rotate(degrees = spin, pivot = Offset(cx, cy)) {
                for (i in 0 until 4) {
                    val r = h * (0.28f + i * 0.14f)
                    drawArc(
                        color = (if (i % 2 == 0) primary else secondary).copy(alpha = 0.62f - i * 0.10f),
                        startAngle = i * 88f,
                        sweepAngle = 215f,
                        useCenter = false,
                        topLeft = Offset(cx - r * 1.35f, cy - r * 0.72f),
                        size = Size(r * 2.70f, r * 1.44f),
                        style = Stroke(width = (3.4f - i * 0.5f) * density, cap = StrokeCap.Round),
                    )
                }
            }
            drawHsrStarlight(Offset(cx, cy), h * 0.24f, EraDuelTheme.GoldGlow, alpha = 0.75f * (1f - phase * 0.4f))
        }

        DuelSummonStyle.SYNCHRO -> {
            for (i in 0 until 3) {
                val r = h * (0.28f + i * 0.16f + phase * 0.14f)
                drawCircle(
                    color = primary.copy(alpha = (0.74f - i * 0.18f).coerceAtLeast(0.14f)),
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.6f * density),
                )
            }
            for (k in 0 until 6) {
                val y = h * (0.16f + k * 0.135f)
                val shift = phase * w * 0.42f
                drawLine(
                    brush = Brush.horizontalGradient(listOf(Color.Transparent, secondary.copy(alpha = 0.60f), Color.Transparent)),
                    start = Offset((k * 90f + shift) % w - w * 0.3f, y),
                    end = Offset((k * 90f + shift) % w + w * 0.38f, y),
                    strokeWidth = 1.8f * density,
                )
            }
        }

        DuelSummonStyle.XYZ -> {
            drawCircle(
                brush =
                    Brush.radialGradient(
                        listOf(Color(0xFF03040A), primary.copy(alpha = 0.44f), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = h * 0.90f,
                    ),
                radius = h * 0.90f,
                center = Offset(cx, cy),
            )
            rotate(degrees = -spin * 0.6f, pivot = Offset(cx, cy)) {
                drawCircle(
                    color = EraDuelTheme.GoldGlow.copy(alpha = 0.45f),
                    radius = h * 0.48f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 10f), 0f)),
                )
            }
            for (i in 0 until 3) {
                val angle = (phase * 2.8 * PI + i * (2.0 * PI / 3.0)).toFloat()
                val ox = cx + cos(angle) * h * 0.54f * (1f - phase * 0.25f)
                val oy = cy + sin(angle) * h * 0.36f * (1f - phase * 0.25f)
                drawHsrStarlight(Offset(ox, oy), 13.dp.toPx(), primary, alpha = 0.92f)
            }
        }

        DuelSummonStyle.LINK -> {
            val hexR = h * 0.46f
            rotate(degrees = spin * 0.35f, pivot = Offset(cx, cy)) {
                val hex =
                    Path().apply {
                        for (i in 0 until 6) {
                            val a = (i * 60.0 * PI / 180.0).toFloat()
                            val px = cx + cos(a) * hexR
                            val py = cy + sin(a) * hexR
                            if (i == 0) moveTo(px, py) else lineTo(px, py)
                        }
                        close()
                    }
                drawPath(hex, color = secondary.copy(alpha = 0.78f), style = Stroke(width = 2.4f * density))
            }
            rotate(degrees = -spin * 0.55f, pivot = Offset(cx, cy)) {
                val innerHex =
                    Path().apply {
                        for (i in 0 until 6) {
                            val a = (i * 60.0 * PI / 180.0).toFloat()
                            val px = cx + cos(a) * hexR * 0.68f
                            val py = cy + sin(a) * hexR * 0.68f
                            if (i == 0) moveTo(px, py) else lineTo(px, py)
                        }
                        close()
                    }
                drawPath(innerHex, color = EraDuelTheme.GoldGlow.copy(alpha = 0.58f), style = Stroke(width = 1.3f * density))
            }
            for (i in 0 until 8) {
                val a = (i * 45.0 * PI / 180.0).toFloat()
                val start = Offset(cx + cos(a) * hexR * 0.88f, cy + sin(a) * hexR * 0.88f)
                val reach = hexR + 34f * density * (0.35f + phase)
                val end = Offset(cx + cos(a) * reach, cy + sin(a) * reach)
                drawLine(secondary.copy(alpha = 0.72f), start, end, strokeWidth = 2.4f * density, cap = StrokeCap.Round)
            }
        }

        DuelSummonStyle.RITUAL -> {
            val r = h * 0.48f
            drawCircle(primary.copy(alpha = 0.70f), r, Offset(cx, cy), style = Stroke(width = 2f * density))
            drawCircle(
                color = secondary.copy(alpha = 0.42f),
                radius = r * 1.18f,
                center = Offset(cx, cy),
                style =
                    Stroke(
                        width = 1.1f * density,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                    ),
            )
            rotate(degrees = spin * 0.45f, pivot = Offset(cx, cy)) {
                for (offsetDeg in listOf(0.0, 60.0)) {
                    val tri =
                        Path().apply {
                            for (i in 0 until 3) {
                                val a = ((i * 120.0 + offsetDeg) * PI / 180.0).toFloat()
                                val px = cx + cos(a) * r
                                val py = cy + sin(a) * r
                                if (i == 0) moveTo(px, py) else lineTo(px, py)
                            }
                            close()
                        }
                    drawPath(tri, secondary.copy(alpha = 0.68f), style = Stroke(width = 1.6f * density))
                }
            }
        }

        DuelSummonStyle.PENDULUM -> {
            drawArc(
                brush = Brush.horizontalGradient(listOf(primary, secondary)),
                startAngle = 15f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = Offset(cx - h * 0.72f, cy - h * 0.66f),
                size = Size(h * 1.44f, h * 1.32f),
                style = Stroke(width = 3.2f * density, cap = StrokeCap.Round),
            )
            val swingAngle = (90f + sin(phase * PI * 2.0).toFloat() * 52f) * (PI.toFloat() / 180f)
            val bob = Offset(cx + cos(swingAngle) * h * 0.66f, cy - h * 0.05f + sin(swingAngle) * h * 0.54f)
            drawHsrStarlight(bob, 14.dp.toPx(), secondary, alpha = 0.95f)
        }

        DuelSummonStyle.MAXIMUM,
        DuelSummonStyle.HYPER,
        DuelSummonStyle.ACE,
        DuelSummonStyle.SPECIAL,
        DuelSummonStyle.NORMAL,
        -> {
            // 星铁大招星轨浑仪 + 高速动感流线
            rotate(degrees = spin * 0.4f, pivot = Offset(cx, cy)) {
                drawCircle(
                    color = EraDuelTheme.GoldGlow.copy(alpha = 0.42f),
                    radius = h * 0.52f,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5f * density, pathEffect = PathEffect.dashPathEffect(floatArrayOf(22f, 10f), 0f)),
                )
            }
            for (i in 0 until 10) {
                val y = h * (0.12f + i * 0.085f)
                val speed = (0.65f + (i % 3) * 0.35f) * w * phase
                val xStart = ((i * 117f + speed) % (w * 1.2f)) - w * 0.2f
                val len = (80f + (i % 4) * 38f) * density
                drawLine(
                    color = (if (i % 2 == 0) primary else secondary).copy(alpha = 0.46f),
                    start = Offset(xStart, y),
                    end = Offset(xStart + len, y),
                    strokeWidth = (1.6f + (i % 2)) * density,
                    cap = StrokeCap.Round,
                )
            }
            drawHsrStarlight(Offset(cx, cy), h * 0.32f, EraDuelTheme.GoldGlow, alpha = 0.65f * (1f - phase * 0.35f))
        }
    }
}

internal fun parseSummonProtocolLine(
    uid: Long,
    raw: String,
): DuelSummonEvent? {
    // @DUEL|SUMMON|S/O|NS/SS/EX|cardId|artId|altArt|kindId|splitId|attrId|level|atk|def|name
    val p = raw.split('|', limit = 14)
    if (p.size < 14) return null
    val isSelf = p[2] == "S"
    val summonTag = p[3].trim().uppercase()
    val cardId = p[4].toIntOrNull() ?: return null
    if (cardId <= 0) return null
    return DuelSummonEvent(
        uid = uid,
        isSelf = isSelf,
        summonTag = summonTag,
        cardId = cardId,
        artId = p[5].toIntOrNull() ?: cardId,
        altArt = p[6].toIntOrNull() ?: 0,
        kindId = p[7].toIntOrNull() ?: 1,
        splitId = p[8].toIntOrNull() ?: 0,
        attributeId = p[9].toIntOrNull() ?: 0,
        level = p[10].toIntOrNull() ?: 0,
        atk = p[11].toIntOrNull() ?: 0,
        def = p[12].toIntOrNull() ?: 0,
        name = p[13].trim().ifEmpty { "#$cardId" },
    )
}

@Suppress("LoopWithTooManyJumpStatements")
internal fun detectNewMonstersFromDiff(
    prev: List<DuelMonsterSlot>,
    curr: List<DuelMonsterSlot>,
    snapshotUid: Long,
): List<DuelSummonEvent> {
    val out = ArrayList<DuelSummonEvent>(2)
    for (i in 0 until minOf(prev.size, curr.size)) {
        val old = prev[i]
        val now = curr[i]
        val visible = !now.isEmpty && !now.locked && !now.hidden && now.cardId > 0
        val newlyAppeared = old.isEmpty || old.hidden || old.cardId != now.cardId
        val newlyMaximum = !old.maxPart && now.maxPart && i == 2
        val isMaxOffCenter = now.maxPart && i != 2
        val shouldEmit = visible && !isMaxOffCenter && (newlyAppeared || newlyMaximum)
        if (shouldEmit) {
            out +=
                DuelSummonEvent(
                    uid = snapshotUid * 10 + i,
                    isSelf = now.isSelf,
                    summonTag = if (now.maxPart) "MAX" else "SS",
                    cardId = now.cardId,
                    artId = now.artId,
                    altArt = now.altArt,
                    kindId = now.kindId,
                    splitId = now.splitId,
                    attributeId = now.attributeId,
                    level = now.level,
                    atk = now.atk,
                    def = now.def,
                    name = now.name.ifBlank { "#" + now.cardId },
                )
        }
    }
    return out
}
