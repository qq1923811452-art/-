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
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 将怪兽槽位（`0..4` 主怪兽区，`5` 中轴左 EX，`6` 中轴右 EX）映射为全屏归一化坐标。
 */
internal fun monsterSlotNormalizedOffset(
    slot: Int,
    isSelf: Boolean,
    isLandscape: Boolean,
): Offset {
    val startX = if (isLandscape) 0.21f else 0.20f
    val stepX = if (isLandscape) 0.145f else 0.148f
    return when (slot) {
        EX_LEFT_SLOT -> Offset(startX + 1 * stepX, 0.475f)
        EX_RIGHT_SLOT -> Offset(startX + 3 * stepX, 0.475f)
        else -> Offset(startX + slot.coerceIn(0, 4) * stepX, if (isSelf) 0.59f else 0.35f)
    }
}

/**
 * 将脉冲斜切描边完全下沉到 Draw 阶段：enabled == false 时零开销，enabled == true 时 0 次重组。
 */
internal fun Modifier.bevelPulseBorder(
    shape: Shape,
    enabled: Boolean,
    color: Color,
    strokeDp: Dp = 1.4.dp,
    minAlpha: Float = 0.58f,
    pulseProvider: () -> Float,
): Modifier =
    if (!enabled) {
        this
    } else {
        drawWithContent {
            drawContent()
            val p = pulseProvider()
            val outline = shape.createOutline(size, layoutDirection, this)
            drawOutline(
                outline = outline,
                color = color.copy(alpha = (minAlpha + (1f - minAlpha) * p).coerceIn(0f, 1f)),
                style = Stroke(width = strokeDp.toPx()),
            )
        }
    }

// =============================================================================
// 1. 崩坏：星穹铁道 · 模拟宇宙 3D 决斗场全景画布（精准对齐 5×4 + 双 EX 连接怪兽区）
// =============================================================================

@Composable
internal fun MdEnhancedArenaBackdrop(
    isSelfTurn: Boolean,
    isBattlePhase: Boolean,
    pulseProvider: () -> Float,
    vfxEnabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val infinite = rememberInfiniteTransition(label = "hsrArenaClock")
    val ambientClockState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 16_000, easing = LinearEasing)),
            label = "hsrAmbientClock",
        )
    val astrolabeSpinState =
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 36_000, easing = LinearEasing)),
            label = "hsrAstrolabeSpin",
        )

    val turnAccent =
        when {
            isBattlePhase -> EraDuelTheme.CrimsonAttack
            isSelfTurn -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.OppRed
        }

    Canvas(modifier = modifier.fillMaxSize()) {
        val ambientClock = ambientClockState.value
        val astrolabeSpin = astrolabeSpinState.value
        val pulseAlpha = if (vfxEnabled) pulseProvider() else 0.65f
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.475f

        // 1. 深邃星海午夜底色（战斗阶段切入星核绯红星云）
        drawRect(
            brush =
                Brush.verticalGradient(
                    colors =
                        if (isBattlePhase) {
                            listOf(Color(0xFF14050E), Color(0xFF1D0919), Color(0xFF0A0814))
                        } else {
                            listOf(EraDuelTheme.ArenaTop, EraDuelTheme.ArenaMid, EraDuelTheme.ArenaBottom)
                        },
                ),
        )

        // 2. 双极阵营星云弥散光斑 + 虚数星紫角落深空光
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors =
                        listOf(
                            EraDuelTheme.OppRed.copy(alpha = if (isBattlePhase) 0.25f else 0.15f),
                            EraDuelTheme.ImaginaryViolet.copy(alpha = 0.06f),
                            Color.Transparent,
                        ),
                    center = Offset(cx, h * 0.08f),
                    radius = w * 0.54f,
                ),
            radius = w * 0.54f,
            center = Offset(cx, h * 0.08f),
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors =
                        listOf(
                            EraDuelTheme.PlayerCyan.copy(alpha = 0.16f),
                            EraDuelTheme.GoldMetallic.copy(alpha = 0.05f),
                            Color.Transparent,
                        ),
                    center = Offset(cx, h * 0.88f),
                    radius = w * 0.56f,
                ),
            radius = w * 0.56f,
            center = Offset(cx, h * 0.88f),
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(EraDuelTheme.ImaginaryViolet.copy(alpha = 0.11f), Color.Transparent),
                    center = Offset(w * 0.90f, h * 0.48f),
                    radius = h * 0.48f,
                ),
            radius = h * 0.48f,
            center = Offset(w * 0.90f, h * 0.48f),
        )

        // 3. 远景深空星群（32 颗微闪烁恒星）
        for (s in 0 until 32) {
            val sx = ((s * 0.6180339f * 13.7f) % 1f) * w
            val sy = ((s * 0.3819660f * 19.3f) % 1f) * h
            val twinkle =
                if (vfxEnabled) {
                    0.22f + 0.55f * (0.5f + 0.5f * sin(ambientClock * 6.2831f * (1f + s % 3) + s * 1.9f))
                } else {
                    0.35f
                }
            val r = (0.7f + (s % 3) * 0.45f) * density
            val starCol =
                when (s % 4) {
                    0 -> EraDuelTheme.GoldSoft
                    1 -> EraDuelTheme.PlayerCyanBright
                    2 -> EraDuelTheme.StarlightSilver
                    else -> Color.White
                }
            drawCircle(color = starCol.copy(alpha = twinkle * 0.55f), radius = r, center = Offset(sx, sy))
        }

        // 4. 模拟宇宙大浑仪星轨（居中背景旋转，零抢戏但质感极高）
        val outerRingR = h * 0.36f
        if (vfxEnabled) {
            rotate(degrees = astrolabeSpin * 0.5f, pivot = Offset(cx, cy)) {
                drawCircle(
                    color = EraDuelTheme.GoldMetallic.copy(alpha = 0.11f),
                    radius = outerRingR,
                    center = Offset(cx, cy),
                    style =
                        Stroke(
                            width = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(28f, 14f, 6f, 14f), 0f),
                        ),
                )
            }
            rotate(degrees = -astrolabeSpin * 0.85f, pivot = Offset(cx, cy)) {
                drawOval(
                    color = turnAccent.copy(alpha = 0.14f + 0.06f * pulseAlpha),
                    topLeft = Offset(cx - outerRingR * 1.38f, cy - outerRingR * 0.42f),
                    size = Size(outerRingR * 2.76f, outerRingR * 0.84f),
                    style = Stroke(width = 1.1.dp.toPx()),
                )
            }
            rotate(degrees = astrolabeSpin * 1.1f + 35f, pivot = Offset(cx, cy)) {
                drawOval(
                    color = EraDuelTheme.GoldGlow.copy(alpha = 0.10f),
                    topLeft = Offset(cx - outerRingR * 1.15f, cy - outerRingR * 0.32f),
                    size = Size(outerRingR * 2.30f, outerRingR * 0.64f),
                    style = Stroke(width = 0.85.dp.toPx()),
                )
            }
        }

        // 5. 精准对齐中央 5×4 + 双 EX 连接怪兽区的星穹透视牌桌台面
        val matTop = h * 0.105f
        val matBottom = h * 0.838f
        val topLeftX = w * 0.095f
        val topRightX = w * 0.905f
        val botLeftX = w * 0.072f
        val botRightX = w * 0.928f
        val cutTop = 14.dp.toPx()

        val matPath =
            Path().apply {
                moveTo(topLeftX + cutTop, matTop)
                lineTo(topRightX - cutTop, matTop)
                lineTo(topRightX, matTop + cutTop)
                lineTo(botRightX, matBottom - cutTop)
                lineTo(botRightX - cutTop, matBottom)
                lineTo(botLeftX + cutTop, matBottom)
                lineTo(botLeftX, matBottom - cutTop)
                lineTo(topLeftX, matTop + cutTop)
                close()
            }

        // 牌桌半透黑曜内垫
        drawPath(
            path = matPath,
            brush =
                Brush.verticalGradient(
                    colors =
                        listOf(
                            Color(0x7815132C),
                            Color(0x880B0E20),
                            Color(0x880B1024),
                            Color(0x78111B36),
                        ),
                    startY = matTop,
                    endY = matBottom,
                ),
        )

        // 牌桌鎏金+阵营透视外框
        drawPath(
            path = matPath,
            brush =
                Brush.verticalGradient(
                    colors =
                        listOf(
                            EraDuelTheme.OppRed.copy(alpha = 0.56f),
                            EraDuelTheme.GoldMetallic.copy(alpha = 0.72f),
                            EraDuelTheme.PlayerCyan.copy(alpha = 0.62f),
                        ),
                    startY = matTop,
                    endY = matBottom,
                ),
            style = Stroke(width = 1.4.dp.toPx()),
        )

        // 5 列精准透视轨道分割线（严格对齐 5 个怪兽/魔陷列）
        val laneColor = EraDuelTheme.GoldMetallic.copy(alpha = 0.11f)
        for (col in 1..4) {
            val f = col / 5f
            val tx = topLeftX + (topRightX - topLeftX) * f
            val bx = botLeftX + (botRightX - botLeftX) * f
            drawLine(laneColor, Offset(tx, matTop + 4f), Offset(bx, matBottom - 4f), strokeWidth = 1f)
        }
        // 横向四区界线（敌魔陷 | 敌怪兽 | EX中轴 | 己怪兽 | 己魔陷）
        for (rowFrac in listOf(0.22f, 0.42f, 0.58f, 0.78f)) {
            val y = matTop + (matBottom - matTop) * rowFrac
            val lx = topLeftX + (botLeftX - topLeftX) * rowFrac
            val rx = topRightX + (botRightX - topRightX) * rowFrac
            drawLine(
                color = turnAccent.copy(alpha = 0.11f),
                start = Offset(lx + 4f, y),
                end = Offset(rx - 4f, y),
                strokeWidth = 1f,
            )
        }

        // 6. 中央星轨徽记 + 能量中轴线 + 左/右 EX 连接槽底座微光
        val midY = matTop + (matBottom - matTop) * 0.50f
        val midLeftX = (topLeftX + botLeftX) * 0.5f
        val midRightX = (topRightX + botRightX) * 0.5f
        drawLine(
            brush =
                Brush.horizontalGradient(
                    listOf(
                        Color.Transparent,
                        turnAccent.copy(alpha = 0.30f + 0.30f * pulseAlpha),
                        EraDuelTheme.GoldSoft.copy(alpha = 0.85f),
                        turnAccent.copy(alpha = 0.30f + 0.30f * pulseAlpha),
                        Color.Transparent,
                    ),
                ),
            start = Offset(midLeftX, midY),
            end = Offset(midRightX, midY),
            strokeWidth = 2.dp.toPx(),
        )

        // 左 EX（第 2 列中心）与 右 EX（第 4 列中心）星穹光晕衬底
        val leftExX = midLeftX + (midRightX - midLeftX) * 0.30f
        val rightExX = midLeftX + (midRightX - midLeftX) * 0.70f
        for (exX in listOf(leftExX, rightExX)) {
            drawCircle(
                brush =
                    Brush.radialGradient(
                        listOf(
                            EraDuelTheme.ExZoneGold.copy(alpha = 0.14f + 0.08f * pulseAlpha),
                            Color.Transparent,
                        ),
                        center = Offset(exX, midY),
                        radius = 44.dp.toPx(),
                    ),
                radius = 44.dp.toPx(),
                center = Offset(exX, midY),
            )
        }

        // 中央星铁六边形罗盘 + 中心四芒星
        val centerR = h * 0.115f
        if (vfxEnabled) {
            rotate(degrees = -astrolabeSpin * 1.2f, pivot = Offset(cx, midY)) {
                val hex =
                    Path().apply {
                        for (k in 0 until 6) {
                            val a = (k * 60.0 * PI / 180.0).toFloat()
                            val px = cx + cos(a) * centerR
                            val py = midY + sin(a) * centerR
                            if (k == 0) moveTo(px, py) else lineTo(px, py)
                        }
                        close()
                    }
                drawPath(hex, color = EraDuelTheme.GoldMetallic.copy(alpha = 0.22f), style = Stroke(1.dp.toPx()))
            }
        }
        drawHsrStarlight(
            center = Offset(cx, midY),
            radius = 11.dp.toPx(),
            color = EraDuelTheme.GoldGlow,
            alpha = 0.55f + 0.35f * pulseAlpha,
            withHalo = true,
        )

        // 7. 漂浮星尘与跃迁金芒微粒（26 枚）
        if (vfxEnabled) {
            val pColorA = if (isBattlePhase) EraDuelTheme.CrimsonAttack else turnAccent
            val pColorB = EraDuelTheme.GoldSoft
            for (i in 0 until 26) {
                val seed = i * 0.6180339f
                val life = (ambientClock * (0.75f + (i % 5) * 0.22f) + seed) % 1f
                val rawX = (seed * 8.1f + sin(life * 6.2831f + i) * 0.025f) % 1f
                val px = (if (rawX < 0f) rawX + 1f else rawX) * w
                val py = h * (0.96f - life * 0.90f)
                val fade = sin(life * PI.toFloat()).coerceIn(0f, 1f)
                val col = if (i % 3 == 0) pColorB else pColorA

                if (i % 6 == 0) {
                    drawHsrStarlight(
                        center = Offset(px, py),
                        radius = (3.4f + (i % 3) * 1.2f) * density,
                        color = col,
                        alpha = fade * 0.72f,
                        withHalo = false,
                    )
                } else {
                    val radius = (1.5f + (i % 3) * 0.95f) * density
                    drawCircle(
                        brush =
                            Brush.radialGradient(
                                listOf(col.copy(alpha = fade * 0.70f), Color.Transparent),
                                center = Offset(px, py),
                                radius = radius * 3.0f,
                            ),
                        radius = radius * 3.0f,
                        center = Offset(px, py),
                    )
                }
            }
        }
    }
}

// =============================================================================
// 2. 四大星铁全息立体台座（EX 额外 / 墓地与除外 / 主卡组 DECK / 场地魔法）
// =============================================================================

@Composable
internal fun MdExtraDeckPedestal(
    count: Int,
    isSelf: Boolean,
    activatable: Boolean,
    pulseProvider: () -> Float,
    enabled: Boolean,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val baseAccent = if (isSelf) EraDuelTheme.ImaginaryViolet else EraDuelTheme.OppRed
    val shape = EraDuelTheme.bevelShape(7.dp)

    Box(
        modifier =
            modifier
                .hsrBevelGlass(
                    cutDp = 7.dp,
                    backgroundBrush =
                        Brush.verticalGradient(
                            if (activatable) {
                                listOf(Color(0xEB2F1B52), Color(0xF2150D2C))
                            } else {
                                listOf(Color(0xDC181430), Color(0xE80A0C1B))
                            },
                        ),
                    borderBrush =
                        if (activatable) {
                            EraDuelTheme.GoldBorderBrush
                        } else {
                            Brush.linearGradient(listOf(baseAccent.copy(0.72f), Color(0x28FFFFFF)))
                        },
                    borderWidth = if (activatable) 1.2.dp else 0.85.dp,
                    accentRim = if (activatable) EraDuelTheme.GoldGlow else baseAccent,
                    showCornerTicks = activatable,
                )
                .bevelPulseBorder(
                    shape = shape,
                    enabled = activatable,
                    color = EraDuelTheme.GoldGlow,
                    strokeDp = 1.4.dp,
                    pulseProvider = pulseProvider,
                )
                .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cw = w * 0.44f
            val ch = h * 0.66f
            val left = w * 0.08f
            val top = (h - ch) * 0.54f
            val layers =
                when {
                    count > 10 -> 4
                    count > 4 -> 3
                    count != 0 -> 2
                    else -> 1
                }
            for (l in (layers - 1) downTo 0) {
                val dx = l * 1.8.dp.toPx()
                val dy = -l * 1.3.dp.toPx()
                drawRoundRect(
                    brush =
                        Brush.linearGradient(
                            if (l == 0) {
                                listOf(Color(0xFF33205C), Color(0xFF15102B))
                            } else {
                                listOf(Color(0xFF1C1333), Color(0xFF0E0B1E))
                            },
                        ),
                    topLeft = Offset(left + dx, top + dy),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(2.5.dp.toPx()),
                )
                drawRoundRect(
                    color =
                        (if (activatable) EraDuelTheme.GoldGlow else baseAccent)
                            .copy(alpha = if (l == 0) 0.92f else 0.42f),
                    topLeft = Offset(left + dx, top + dy),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(2.5.dp.toPx()),
                    style = Stroke(width = 0.9.dp.toPx()),
                )
            }
            // 顶层微星芒
            drawHsrStarlight(
                center = Offset(left + cw * 0.5f, top + ch * 0.5f),
                radius = minOf(cw, ch) * 0.24f,
                color = if (activatable) EraDuelTheme.GoldGlow else EraDuelTheme.StarlightSilver,
                alpha = if (activatable) 0.85f else 0.55f,
                withHalo = activatable,
            )
            if (activatable) {
                val p = pulseProvider()
                drawCircle(
                    brush =
                        Brush.radialGradient(
                            listOf(EraDuelTheme.GoldGlow.copy(alpha = 0.22f + 0.26f * p), Color.Transparent),
                            center = Offset(w * 0.5f, h * 0.5f),
                            radius = maxOf(w, h) * 0.68f,
                        ),
                    radius = maxOf(w, h) * 0.68f,
                    center = Offset(w * 0.5f, h * 0.5f),
                )
            }
        }

        Column(
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        ) {
            Text(
                text = if (activatable) "✦EX" else "EX",
                style =
                    tightTextStyle(
                        if (activatable) EraDuelTheme.GoldGlow else baseAccent,
                        8.5.sp,
                        FontWeight.Black,
                        FontFamily.Monospace,
                    ),
            )
            Text(
                text = if (count >= 0) count.toString() else "额外",
                style =
                    tightTextStyle(
                        if (activatable) EraDuelTheme.GoldSoft else EraDuelTheme.TextPrimary,
                        11.5.sp,
                        FontWeight.ExtraBold,
                        FontFamily.Monospace,
                    ),
            )
        }
    }
}

@Composable
internal fun MdGraveBanishPedestal(
    gyCount: Int,
    banishCount: Int,
    isSelf: Boolean,
    gyActivatable: Boolean,
    pulseProvider: () -> Float,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val teamColor = if (isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
    val shape = EraDuelTheme.bevelShape(7.dp)

    Box(
        modifier =
            modifier
                .hsrBevelGlass(
                    cutDp = 7.dp,
                    backgroundBrush = EraDuelTheme.GlassPanelBrush,
                    borderBrush =
                        if (gyActivatable) {
                            EraDuelTheme.GoldBorderBrush
                        } else {
                            Brush.horizontalGradient(
                                listOf(teamColor.copy(alpha = 0.68f), EraDuelTheme.ImaginaryViolet.copy(alpha = 0.62f)),
                            )
                        },
                    borderWidth = if (gyActivatable) 1.2.dp else 0.85.dp,
                    accentRim = if (gyActivatable) EraDuelTheme.GoldGlow else teamColor,
                )
                .bevelPulseBorder(
                    shape = shape,
                    enabled = gyActivatable,
                    color = EraDuelTheme.GoldGlow,
                    strokeDp = 1.4.dp,
                    pulseProvider = pulseProvider,
                )
                .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 3.5.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 墓地灵魂光井
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    (if (gyActivatable) EraDuelTheme.GoldGlow else teamColor).copy(
                                        alpha = if (gyActivatable) 0.24f else 0.14f,
                                    ),
                                    Color(0x55080B18),
                                ),
                            ),
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = gyCount.toString(),
                        style =
                            tightTextStyle(
                                if (gyActivatable) EraDuelTheme.GoldGlow else EraDuelTheme.TextPrimary,
                                10.5.sp,
                                FontWeight.ExtraBold,
                                FontFamily.Monospace,
                            ),
                    )
                    Text(
                        text = if (gyActivatable) "✦墓" else "墓地",
                        style =
                            tightTextStyle(
                                if (gyActivatable) EraDuelTheme.GoldSoft else teamColor,
                                7.5.sp,
                                FontWeight.Bold,
                            ),
                    )
                }
            }
            // 除外虚数裂隙槽
            Box(
                modifier =
                    Modifier
                        .weight(0.88f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0x4D5B21B6), Color(0x55120A24)),
                            ),
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = banishCount.toString(),
                        style =
                            tightTextStyle(
                                EraDuelTheme.TextPrimary,
                                10.5.sp,
                                FontWeight.Bold,
                                FontFamily.Monospace,
                            ),
                    )
                    Text(
                        text = "除外",
                        style = tightTextStyle(EraDuelTheme.VioletAccent, 7.5.sp, FontWeight.Bold),
                    )
                }
            }
        }
    }
}

@Composable
internal fun MdMainDeckPedestal(
    deckCount: Int,
    isSelf: Boolean,
    modifier: Modifier = Modifier,
) {
    val accent = if (isSelf) EraDuelTheme.PlayerCyan else EraDuelTheme.OppRed
    val critical = deckCount <= 5

    Box(
        modifier =
            modifier.hsrBevelGlass(
                cutDp = 6.dp,
                backgroundBrush = EraDuelTheme.GlassPanelBrush,
                borderBrush =
                    if (critical) {
                        Brush.horizontalGradient(listOf(EraDuelTheme.CrimsonAttack, EraDuelTheme.GoldGlow))
                    } else {
                        Brush.horizontalGradient(listOf(accent.copy(alpha = 0.65f), EraDuelTheme.GoldHairline))
                    },
                borderWidth = if (critical) 1.1.dp else 0.8.dp,
                accentRim = if (critical) EraDuelTheme.CrimsonAttack else EraDuelTheme.GoldMetallic,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cw = w * 0.42f
            val ch = h * 0.66f
            val left = w * 0.09f
            val top = (h - ch) * 0.56f
            val thickness = (deckCount / 10).coerceIn(1, 4)
            for (l in thickness downTo 0) {
                val dx = l * 0.9.dp.toPx()
                val dy = -l * 1.3.dp.toPx()
                drawRoundRect(
                    brush =
                        Brush.linearGradient(
                            if (l == 0) {
                                listOf(Color(0xFF281F3D), Color(0xFF141022))
                            } else {
                                listOf(Color(0xFF3E3020), Color(0xFF1E1718))
                            },
                        ),
                    topLeft = Offset(left + dx, top + dy),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(2.2.dp.toPx()),
                )
                drawRoundRect(
                    color = EraDuelTheme.GoldMetallic.copy(alpha = if (l == 0) 0.90f else 0.45f),
                    topLeft = Offset(left + dx, top + dy),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(2.2.dp.toPx()),
                    style = Stroke(width = 0.85.dp.toPx()),
                )
            }
            drawHsrStarlight(
                center = Offset(left + cw * 0.5f, top + ch * 0.5f),
                radius = minOf(cw, ch) * 0.22f,
                color = EraDuelTheme.GoldMetallic,
                alpha = 0.72f,
                withHalo = false,
            )
        }
        Column(
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        ) {
            Text(
                text = "DECK",
                style = tightTextStyle(accent, 7.sp, FontWeight.Black, FontFamily.Monospace),
            )
            Text(
                text = deckCount.toString(),
                style =
                    tightTextStyle(
                        if (critical) EraDuelTheme.CrimsonAttack else EraDuelTheme.TextPrimary,
                        11.sp,
                        FontWeight.ExtraBold,
                        FontFamily.Monospace,
                    ),
            )
        }
    }
}

@Composable
internal fun MdFieldZonePedestal(
    fieldSpellName: String,
    isSelf: Boolean,
    pulseProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    val active = fieldSpellName.isNotBlank()
    val accent =
        when {
            active -> EraDuelTheme.FrameSpell
            isSelf -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.OppRed
        }
    val shape = EraDuelTheme.bevelShape(6.dp)
    Box(
        modifier =
            modifier
                .hsrBevelGlass(
                    cutDp = 6.dp,
                    backgroundBrush =
                        if (active) {
                            Brush.horizontalGradient(listOf(Color(0xD90B322C), Color(0xD9101E2E)))
                        } else {
                            Brush.verticalGradient(listOf(Color(0x88111428), Color(0xA6080B16)))
                        },
                    borderBrush =
                        if (active) {
                            Brush.horizontalGradient(listOf(EraDuelTheme.EmeraldOk, EraDuelTheme.GoldMetallic))
                        } else {
                            Brush.horizontalGradient(listOf(accent.copy(alpha = 0.35f), Color(0x20FFFFFF)))
                        },
                    borderWidth = if (active) 1.dp else 0.7.dp,
                    accentRim = accent,
                )
                .bevelPulseBorder(
                    shape = shape,
                    enabled = active,
                    color = EraDuelTheme.EmeraldOk,
                    strokeDp = 1.2.dp,
                    pulseProvider = pulseProvider,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 1.5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = if (active) "✦ 场地" else "FIELD",
                style =
                    tightTextStyle(
                        if (active) EraDuelTheme.EmeraldOk else EraDuelTheme.TextMuted.copy(alpha = 0.65f),
                        7.5.sp,
                        FontWeight.Bold,
                        FontFamily.Monospace,
                    ),
            )
            if (active) {
                Text(
                    text = fieldSpellName,
                    style = tightTextStyle(EraDuelTheme.TextPrimary, 8.sp, FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// =============================================================================
// 3. 星铁终结技风格：回合切换 & 战斗阶段斜切星轨全屏转场
// =============================================================================

@Composable
internal fun MdTurnPhaseSplashOverlay(
    turn: Int,
    isSelfTurn: Boolean,
    phase: DuelPhase,
    enabled: Boolean = true,
) {
    if (!enabled) return

    var lastTurnKey by remember { mutableStateOf("$turn|$isSelfTurn") }
    var lastPhase by remember { mutableStateOf(phase) }
    var activeSplash by remember { mutableStateOf<Triple<String, String, Color>?>(null) }
    var splashSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(turn, isSelfTurn, phase) {
        val nextTurnKey = "$turn|$isSelfTurn"
        if (nextTurnKey != lastTurnKey) {
            lastTurnKey = nextTurnKey
            lastPhase = phase
            activeSplash =
                if (isSelfTurn) {
                    Triple("TURN %02d · ASTRAL PHASE".format(turn), "YOUR TURN · 己方回合", EraDuelTheme.PlayerCyan)
                } else {
                    Triple("TURN %02d · OPPOSER PHASE".format(turn), "OPPONENT TURN · 对方回合", EraDuelTheme.OppRed)
                }
            splashSeq++
        } else if (phase != lastPhase) {
            lastPhase = phase
            if (phase == DuelPhase.BATTLE) {
                activeSplash = Triple("STELLARON CLASH · BATTLE", "⚔ 战斗阶段开始 ⚔", EraDuelTheme.CrimsonAttack)
                splashSeq++
            }
        }
    }

    val splash = activeSplash ?: return
    val enterAnim = remember(splashSeq) { Animatable(0f) }
    val sweepAnim = remember(splashSeq) { Animatable(0f) }
    LaunchedEffect(splashSeq) {
        enterAnim.snapTo(0f)
        sweepAnim.snapTo(0f)
        launch { enterAnim.animateTo(1f, tween(durationMillis = 175, easing = FastOutSlowInEasing)) }
        launch { sweepAnim.animateTo(1f, tween(durationMillis = 760, easing = LinearEasing)) }
        delay(620)
        enterAnim.animateTo(0f, tween(durationMillis = 200))
        activeSplash = null
    }

    val p = enterAnim.value
    val s = sweepAnim.value
    val (sub, title, accent) = splash
    val shadow = remember { Shadow(Color(0xF0000000), Offset(0f, 2f), 10f) }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(78.dp)
                    .graphicsLayer {
                        alpha = p
                        scaleY = 0.60f + 0.40f * p
                    },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawRect(
                    brush =
                        Brush.horizontalGradient(
                            listOf(
                                Color.Transparent,
                                Color(0xEB070816),
                                Color(0xF5111329),
                                Color(0xEB070816),
                                Color.Transparent,
                            ),
                        ),
                )
                // 斜向星轨高速流线
                for (k in 0 until 6) {
                    val y = h * (0.18f + k * 0.13f)
                    val x = ((s * 1.4f + k * 0.19f) % 1.2f - 0.1f) * w
                    drawLine(
                        brush = Brush.horizontalGradient(listOf(Color.Transparent, accent.copy(0.65f), Color.Transparent)),
                        start = Offset(x - 90.dp.toPx(), y),
                        end = Offset(x + 90.dp.toPx(), y),
                        strokeWidth = 1.3.dp.toPx(),
                    )
                }
                // 上下香槟鎏金 + 阵营光轨边
                val edge =
                    Brush.horizontalGradient(
                        listOf(Color.Transparent, accent, EraDuelTheme.GoldSoft, accent, Color.Transparent),
                    )
                drawLine(edge, Offset(0f, 2.dp.toPx()), Offset(w, 2.dp.toPx()), strokeWidth = 2.dp.toPx())
                drawLine(edge, Offset(0f, h - 2.dp.toPx()), Offset(w, h - 2.dp.toPx()), strokeWidth = 2.dp.toPx())

                // 左右星铁四芒星耀斑
                drawHsrStarlight(Offset(w * 0.20f, h * 0.5f), (12f + p * 8f) * density, EraDuelTheme.GoldGlow, alpha = p * 0.88f)
                drawHsrStarlight(Offset(w * 0.80f, h * 0.5f), (12f + p * 8f) * density, EraDuelTheme.GoldGlow, alpha = p * 0.88f)
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer { translationX = (1f - p) * 56f },
            ) {
                Text(
                    text = sub,
                    color = EraDuelTheme.GoldSoft,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 2.6.sp,
                )
                Text(
                    text = title,
                    style =
                        TextStyle(
                            color = accent,
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Serif,
                            letterSpacing = 1.8.sp,
                            shadow = shadow,
                        ),
                )
            }
        }
    }
}

// =============================================================================
// 4. LP 伤害 / 恢复：星核爆裂冲击波 + 14 枚放射碎晶火花 + 弹性跳字
// =============================================================================

@Composable
internal fun MdLpDeltaVfxOverlay(
    selfLp: Int,
    oppLp: Int,
    enabled: Boolean = true,
    onDamageImpact: (isSelf: Boolean, amount: Int) -> Unit = { _, _ -> },
) {
    if (!enabled) return

    var prevSelfLp by remember { mutableIntStateOf(selfLp) }
    var prevOppLp by remember { mutableIntStateOf(oppLp) }
    var selfPopup by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var oppPopup by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var seq by remember { mutableIntStateOf(0) }

    LaunchedEffect(selfLp) {
        val diff = selfLp - prevSelfLp
        prevSelfLp = selfLp
        if (diff != 0 && abs(diff) < 500_000) {
            seq++
            selfPopup = diff to seq
            if (diff < 0) onDamageImpact(true, -diff)
        }
    }
    LaunchedEffect(oppLp) {
        val diff = oppLp - prevOppLp
        prevOppLp = oppLp
        if (diff != 0 && abs(diff) < 500_000) {
            seq++
            oppPopup = diff to seq
            if (diff < 0) onDamageImpact(false, -diff)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        oppPopup?.let { (delta, id) ->
            MdFloatingLpBurst(
                delta = delta,
                seq = id,
                alignment = Alignment.TopCenter,
                modifier = Modifier.padding(top = 56.dp),
                onDone = { if (oppPopup?.second == id) oppPopup = null },
            )
        }
        selfPopup?.let { (delta, id) ->
            MdFloatingLpBurst(
                delta = delta,
                seq = id,
                alignment = Alignment.BottomCenter,
                modifier = Modifier.padding(bottom = 112.dp),
                onDone = { if (selfPopup?.second == id) selfPopup = null },
            )
        }
    }
}

@Composable
private fun MdFloatingLpBurst(
    delta: Int,
    seq: Int,
    alignment: Alignment,
    modifier: Modifier = Modifier,
    onDone: () -> Unit,
) {
    val progress = remember(seq) { Animatable(0f) }
    LaunchedEffect(seq) {
        progress.snapTo(0f)
        progress.animateTo(1f, tween(durationMillis = 980, easing = FastOutSlowInEasing))
        onDone()
    }
    val p = progress.value
    val isDamage = delta < 0
    val color = if (isDamage) EraDuelTheme.CrimsonAttack else EraDuelTheme.StatBuff
    val alpha = if (p < 0.7f) 1f else ((1f - p) / 0.3f).coerceIn(0f, 1f)
    val scale = if (p < 0.22f) 0.50f + (p / 0.22f) * 0.80f else 1.30f - ((p - 0.22f) * 0.30f)
    val shadow = remember { Shadow(Color(0xFF000000), Offset(0f, 2f), 12f) }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = alignment) {
        Box(
            modifier =
                modifier
                    .offset(y = (-p * 38f).dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.size(160.dp, 64.dp)) {
                val c = Offset(size.width * 0.5f, size.height * 0.5f)
                val ring1 = (16f + p * 54f) * density
                val ring2 = (8f + p * 36f) * density
                drawCircle(
                    color = color.copy(alpha = (1f - p) * 0.65f),
                    radius = ring1,
                    center = c,
                    style = Stroke(width = (3.2f * (1f - p) + 0.8f) * density),
                )
                drawCircle(
                    color = EraDuelTheme.GoldSoft.copy(alpha = (1f - p) * 0.50f),
                    radius = ring2,
                    center = c,
                    style = Stroke(width = 1.4.dp.toPx()),
                )
                // 14 枚放射星核碎晶火花
                for (i in 0 until 14) {
                    val a = (i * (360.0 / 14.0) * PI / 180.0).toFloat()
                    val dist = (14f + p * (48f + (i % 3) * 18f)) * density
                    val sparkPt = Offset(c.x + cos(a) * dist, c.y + sin(a) * dist * 0.68f)
                    val sparkCol = if (i % 2 == 0) color else EraDuelTheme.GoldSoft
                    val sparkR = (2.6f * (1f - p) + 0.8f) * density
                    drawCircle(color = sparkCol.copy(alpha = (1f - p) * 0.90f), radius = sparkR, center = sparkPt)
                }
            }
            Text(
                text = if (isDamage) "$delta LP" else "+$delta LP",
                style =
                    TextStyle(
                        color = color,
                        fontSize = 25.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        shadow = shadow,
                    ),
            )
        }
    }
}

// =============================================================================
// 5. 盘面卡牌登场 / 发动 / 翻转星芒爆闪特效层（支持主怪兽 0..4 + 共享 EX 5/6 + 魔陷 0..4）
// =============================================================================

private data class CardSlotBurst(
    val id: Int,
    val normX: Float,
    val normY: Float,
    val color: Color,
    val isEpic: Boolean,
)

@Composable
internal fun MdCardActionBurstVfxLayer(
    snapshot: EraDuelSnapshot,
    enabled: Boolean = true,
) {
    if (!enabled) return

    var prevSelfM by remember { mutableStateOf(snapshot.selfMonsters) }
    var prevOppM by remember { mutableStateOf(snapshot.oppMonsters) }
    var prevSelfSt by remember { mutableStateOf(snapshot.selfSpellTraps) }
    var prevOppSt by remember { mutableStateOf(snapshot.oppSpellTraps) }
    var burstSeq by remember { mutableIntStateOf(0) }
    val activeBursts = remember { mutableStateListOf<CardSlotBurst>() }

    fun spawnBurst(
        colSlot: Int,
        normY: Float,
        color: Color,
        isEpic: Boolean,
    ) {
        burstSeq++
        val normX = 0.21f + colSlot.coerceIn(0, 4) * 0.145f
        if (activeBursts.size >= 6) activeBursts.removeAt(0)
        activeBursts += CardSlotBurst(burstSeq, normX, normY, color, isEpic)
    }

    LaunchedEffect(snapshot.lineUid) {
        // 1. 双方主怪兽区 (0..4) + 魔陷区 (0..4)
        for (i in 0 until MAIN_MONSTER_SLOT_COUNT) {
            val oldS = prevSelfM.getOrNull(i)
            val newS = snapshot.selfMonsters.getOrNull(i)
            if (shouldTriggerMonsterBurst(oldS, newS) && newS != null) {
                val isExtraFrame =
                    newS.frameKind in
                        setOf(
                            DuelCardFrameKind.LINK,
                            DuelCardFrameKind.XYZ,
                            DuelCardFrameKind.SYNCHRO,
                            DuelCardFrameKind.FUSION,
                        )
                val col = if (isExtraFrame) EraDuelTheme.GoldGlow else EraDuelTheme.PlayerCyan
                spawnBurst(i, 0.59f, col, isEpic = newS.atk >= 2200 || newS.frameKind == DuelCardFrameKind.LINK)
            }
            val oldO = prevOppM.getOrNull(i)
            val newO = snapshot.oppMonsters.getOrNull(i)
            if (shouldTriggerMonsterBurst(oldO, newO) && newO != null) {
                spawnBurst(i, 0.36f, EraDuelTheme.OppRed, isEpic = newO.atk >= 2200 || newO.frameKind == DuelCardFrameKind.LINK)
            }
            val oldSS = prevSelfSt.getOrNull(i)
            val newSS = snapshot.selfSpellTraps.getOrNull(i)
            if (shouldTriggerSpellTrapBurst(oldSS, newSS, flippedUp = oldSS?.isFaceDown == true && newSS?.isFaceDown == false)) {
                spawnBurst(i, 0.74f, EraDuelTheme.FrameSpell, isEpic = false)
            }
            val oldOS = prevOppSt.getOrNull(i)
            val newOS = snapshot.oppSpellTraps.getOrNull(i)
            if (shouldTriggerSpellTrapBurst(oldOS, newOS, flippedUp = oldOS?.hidden == true && newOS?.hidden == false)) {
                spawnBurst(i, 0.21f, EraDuelTheme.FrameTrap, isEpic = false)
            }
        }

        // 2. 中轴真·共享双 EX 怪兽槽（槽 5 对齐第 2 列 col=1，槽 6 对齐第 4 列 col=3）
        val exSlotCols = listOf(EX_LEFT_SLOT to 1, EX_RIGHT_SLOT to 3)
        for ((exSlot, colIdx) in exSlotCols) {
            val oldSelfEx = prevSelfM.getOrNull(exSlot)
            val newSelfEx = snapshot.selfMonsters.getOrNull(exSlot)
            if (shouldTriggerMonsterBurst(oldSelfEx, newSelfEx) && newSelfEx != null) {
                spawnBurst(colIdx, 0.475f, EraDuelTheme.GoldGlow, isEpic = true)
            }
            val oldOppEx = prevOppM.getOrNull(exSlot)
            val newOppEx = snapshot.oppMonsters.getOrNull(exSlot)
            if (shouldTriggerMonsterBurst(oldOppEx, newOppEx) && newOppEx != null) {
                spawnBurst(colIdx, 0.475f, EraDuelTheme.OppRed, isEpic = true)
            }
        }

        prevSelfM = snapshot.selfMonsters
        prevOppM = snapshot.oppMonsters
        prevSelfSt = snapshot.selfSpellTraps
        prevOppSt = snapshot.oppSpellTraps
    }

    Box(modifier = Modifier.fillMaxSize()) {
        activeBursts.toList().forEach { burst ->
            androidx.compose.runtime.key(burst.id) {
                MdSingleSlotBurstCanvas(
                    burst = burst,
                    onFinished = { activeBursts.removeAll { it.id == burst.id } },
                )
            }
        }
    }
}

@Composable
private fun MdSingleSlotBurstCanvas(
    burst: CardSlotBurst,
    onFinished: () -> Unit,
) {
    val anim = remember(burst.id) { Animatable(0f) }
    LaunchedEffect(burst.id) {
        anim.animateTo(1f, tween(durationMillis = if (burst.isEpic) 560 else 420, easing = FastOutSlowInEasing))
        onFinished()
    }
    val p = anim.value
    Canvas(modifier = Modifier.fillMaxSize()) {
        val c = Offset(size.width * burst.normX, size.height * burst.normY)
        val maxR = (if (burst.isEpic) 76f else 54f) * density
        val fade = (1f - p).coerceIn(0f, 1f)

        drawCircle(
            color = burst.color.copy(alpha = fade * 0.75f),
            radius = 12.dp.toPx() + p * maxR,
            center = c,
            style = Stroke(width = (3.0f * fade + 0.6f) * density),
        )
        drawHsrStarlight(
            center = c,
            radius = (18f + p * 34f) * density,
            color = if (burst.isEpic) EraDuelTheme.GoldGlow else burst.color,
            alpha = fade * 0.85f,
            withHalo = true,
        )
        val rays = if (burst.isEpic) 10 else 6
        for (k in 0 until rays) {
            val a = (k * (360.0 / rays) * PI / 180.0).toFloat()
            val d = (14f + p * maxR * 1.15f)
            val pt = Offset(c.x + cos(a) * d, c.y + sin(a) * d)
            drawCircle(
                color = EraDuelTheme.GoldSoft.copy(alpha = fade * 0.90f),
                radius = (2.4f * fade + 0.6f) * density,
                center = pt,
            )
        }
    }
}

// =============================================================================
// 6. 攻击宣言实时星轨锁定激光 + 旋转星环准星层（全面支持 0..4 主区与 5/6 共享 EX 槽）
// =============================================================================

@Composable
internal fun MdAttackLaserBeamLayer(
    state: DuelAttackTargetState,
    isLandscape: Boolean,
    pulseAlpha: Float,
) {
    if (state.attackerSlot !in 0 until TOTAL_MONSTER_SLOT_COUNT) return

    val infinite = rememberInfiniteTransition(label = "hsrAtkLaser")
    val flow by
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 48f,
            animationSpec = infiniteRepeatable(tween(380, easing = LinearEasing)),
            label = "atkLaserFlow",
        )
    val reticleSpin by
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(2200, easing = LinearEasing)),
            label = "atkReticleSpin",
        )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }
        val hPx = with(density) { maxHeight.toPx() }
        val originNorm = monsterSlotNormalizedOffset(state.attackerSlot, isSelf = true, isLandscape = isLandscape)
        val origin = Offset(originNorm.x * wPx, originNorm.y * hPx)

        Canvas(modifier = Modifier.fillMaxSize()) {
            state.validOppSlots.forEach { oppSlot ->
                val targetNorm = monsterSlotNormalizedOffset(oppSlot, isSelf = false, isLandscape = isLandscape)
                val target = Offset(targetNorm.x * wPx, targetNorm.y * hPx)
                drawHsrTargetingBeam(origin, target, EraDuelTheme.CrimsonAttack, flow, reticleSpin, pulseAlpha)
            }
            if (state.directAttackButton != null) {
                val directTarget = Offset(wPx * 0.50f, hPx * 0.14f)
                drawHsrTargetingBeam(origin, directTarget, EraDuelTheme.GoldGlow, flow, reticleSpin, pulseAlpha)
            }
        }
    }
}

private fun DrawScope.drawHsrTargetingBeam(
    start: Offset,
    end: Offset,
    color: Color,
    flow: Float,
    reticleSpin: Float,
    pulseAlpha: Float,
) {
    val dx = end.x - start.x
    val dy = end.y - start.y
    val dist = hypot(dx, dy).coerceAtLeast(1f)
    val lift = (dist * 0.13f).coerceIn(14f * density, 44f * density)
    val ctrl =
        Offset(
            (start.x + end.x) * 0.5f - (dy / dist) * lift,
            (start.y + end.y) * 0.5f + (dx / dist) * lift,
        )
    val path =
        Path().apply {
            moveTo(start.x, start.y)
            quadraticTo(ctrl.x, ctrl.y, end.x, end.y)
        }
    // 1. 柔光宽辉轨
    drawPath(
        path = path,
        color = color.copy(alpha = 0.24f + 0.20f * pulseAlpha),
        style = Stroke(width = 12f * density, cap = StrokeCap.Round),
    )
    // 2. 高速能量虚线脉冲轨
    drawPath(
        path = path,
        brush = Brush.linearGradient(listOf(EraDuelTheme.GoldSoft, color, Color.White), start, end),
        style =
            Stroke(
                width = 3.4f * density,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f * density, 10f * density), -flow * density),
            ),
    )
    // 3. 炽白等离子核心细线
    drawPath(
        path = path,
        color = Color.White.copy(alpha = 0.80f),
        style =
            Stroke(
                width = 1.2f * density,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f * density, 18f * density), -flow * density),
            ),
    )

    // 4. 沿贝塞尔弧飞驰的光弹星芒
    val t = (flow / 48f).coerceIn(0f, 1f)
    val inv = 1f - t
    val boltX = inv * inv * start.x + 2f * inv * t * ctrl.x + t * t * end.x
    val boltY = inv * inv * start.y + 2f * inv * t * ctrl.y + t * t * end.y
    drawHsrStarlight(Offset(boltX, boltY), 8.dp.toPx(), Color.White, alpha = 0.95f, withHalo = true)

    // 5. 目标端旋转星铁准星锁环
    val retR = (18f + 4f * pulseAlpha) * density
    rotate(degrees = reticleSpin, pivot = end) {
        for (k in 0 until 4) {
            drawArc(
                color = color.copy(alpha = 0.85f),
                startAngle = k * 90f + 12f,
                sweepAngle = 60f,
                useCenter = false,
                topLeft = Offset(end.x - retR, end.y - retR),
                size = Size(retR * 2f, retR * 2f),
                style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
            )
        }
    }
    drawHsrStarlight(start, 6.dp.toPx(), EraDuelTheme.GoldGlow, alpha = 0.90f, withHalo = true)
}

private fun shouldTriggerMonsterBurst(
    oldSlot: DuelMonsterSlot?,
    newSlot: DuelMonsterSlot?,
): Boolean {
    if (oldSlot == null || newSlot == null || newSlot.isEmpty) return false
    val appeared = oldSlot.isEmpty || oldSlot.cardId != newSlot.cardId
    val revealed = oldSlot.hidden && !newSlot.hidden
    return appeared || revealed
}

private fun shouldTriggerSpellTrapBurst(
    oldSlot: DuelSpellTrapSlot?,
    newSlot: DuelSpellTrapSlot?,
    flippedUp: Boolean,
): Boolean {
    if (oldSlot == null || newSlot == null || newSlot.isEmpty) return false
    return oldSlot.isEmpty || oldSlot.cardId != newSlot.cardId || flippedUp
}
