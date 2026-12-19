@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 崩坏：星穹铁道（Honkai: Star Rail）美学 × Yu-Gi-Oh! Master Duel 决斗视觉 Token 系统。
 *
 * 视觉体系：
 * - 基底：星海黑曜半透明磨砂玻璃（透出背后模拟宇宙星轨与跃迁星尘）
 * - 金属：丝绸香槟鎏金 + 象牙金高光棱边（与主应用 `EraStigmaTheme` 高度统一）
 * - 阵营：己方「星穹跃迁冰青」 vs 对方「星核绯红虚数紫」
 * - 工艺：镜碎冰晶银蓝光晕 + 25 周年红碎炽绯熔金光晕
 */
internal object EraDuelTheme {
    // ---- 1. 星穹空间基底色 ----
    val ArenaTop = Color(0xFF04050E)
    val ArenaMid = Color(0xFF0A0D1E)
    val ArenaBottom = Color(0xFF060814)
    val ArenaBattleTint = Color(0xFF180714)

    // ---- 2. 星铁黑曜磨砂面板层 ----
    val PanelDark = Color(0xE00B0D1D)
    val PanelSurface = Color(0xCC13162B)
    val PanelElevated = Color(0xF0181B34)
    val PanelGlassTop = Color(0xB8212444)
    val PanelGlassBottom = Color(0xE60A0C1A)
    val PanelBorderSubtle = Color(0x4DE6C882)
    val SpecularTopRim = Color(0x3DFFFFFF)

    // ---- 3. 阵营能量色（星穹冰青 vs 星核绯红） ----
    val PlayerCyan = Color(0xFF6CE2FF)
    val PlayerCyanBright = Color(0xFFB5F2FF)
    val PlayerCyanDeep = Color(0xFF0D2E4A)

    val OppRed = Color(0xFFFF6688)
    val OppRedBright = Color(0xFFFFB0C4)
    val OppRedDeep = Color(0xFF4D1025)

    // ---- 4. 圣痕香槟鎏金 & 特效高亮 ----
    val GoldGlow = Color(0xFFFFE49E)
    val GoldMetallic = Color(0xFFE6C882)
    val GoldMuted = Color(0xFF9E844A)
    val GoldSoft = Color(0xFFFFF4D1)
    val GoldHairline = Color(0x52E6C882)

    val StarlightSilver = Color(0xFFE4E0FA)
    val CyanSummon = Color(0xFF4AE8FF)
    val CrimsonAttack = Color(0xFFFF2F5B)
    val CrimsonDeep = Color(0xFF6B0B24)
    val PinkTouch = Color(0xFFF687C7)
    val EmeraldOk = Color(0xFF5CE5BE)
    val VioletAccent = Color(0xFFA78BFA)
    val ImaginaryViolet = Color(0xFF8B6EFF)

    // ---- 5. EX 连接怪兽区 & 碎闪工艺色 ----
    val ExZoneGold = Color(0xFFF5D88E)
    val ExZoneCyan = Color(0xFF5CE6FF)
    val ExZoneFill = Color(0x5912162E)
    val ExZoneBorder = Color(0xA6E6C882)
    val RoyalPrismCyan = Color(0xFF9DF0FF)
    val Crimson25thRuby = Color(0xFFFF2952)

    // ---- 6. 数值与文本色（2K OLED 高对比暖象牙白） ----
    val StatNormal = Color(0xFFFAF7F0)
    val StatBuff = Color(0xFF5CE5BE)
    val StatDebuff = Color(0xFFFF6B8B)
    val StatDefHighlight = Color(0xFF7CE8FF)

    val TextPrimary = Color(0xFFFAF7F0)
    val TextSecondary = Color(0xFFD5D0E6)
    val TextMuted = Color(0xFF8F8BA8)

    // ---- 7. 牌桌空槽磨砂色 ----
    val ZoneEmptyFillSelf = Color(0x380E1E38)
    val ZoneEmptyFillOpp = Color(0x38321024)
    val ZoneEmptyBorderSelf = Color(0x666CE2FF)
    val ZoneEmptyBorderOpp = Color(0x66FF6688)

    // ---- 8. 光锥级高定卡框基色 ----
    val FrameNormal = Color(0xFFE2BE72)
    val FrameEffect = Color(0xFFD87E46)
    val FrameRitual = Color(0xFF5A92E6)
    val FrameFusion = Color(0xFFB465DB)
    val FrameSynchro = Color(0xFFEFF4FC)
    val FrameXyz = Color(0xFF232738)
    val FrameLink = Color(0xFF2B7BF0)
    val FrameHyper = Color(0xFFE9285E)
    val FrameSpell = Color(0xFF24BA96)
    val FrameTrap = Color(0xFFD94A9E)
    val FrameUnknown = Color(0xFF6E7791)

    // ---- 公共星铁磨砂渐变画刷 ----
    val GlassPanelBrush: Brush =
        Brush.verticalGradient(
            listOf(PanelGlassTop, Color(0xCC111428), PanelGlassBottom),
        )

    val GlassElevatedBrush: Brush =
        Brush.linearGradient(
            colors = listOf(Color(0xEB222446), Color(0xF012152A), Color(0xF5090B17)),
            start = Offset(0f, 0f),
            end = Offset(720f, 480f),
        )

    val GoldBorderBrush: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    GoldSoft.copy(alpha = 0.88f),
                    GoldMetallic.copy(alpha = 0.45f),
                    StarlightSilver.copy(alpha = 0.25f),
                    GoldMetallic.copy(alpha = 0.58f),
                ),
            start = Offset(0f, 0f),
            end = Offset(480f, 280f),
        )

    val SelfBorderBrush: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    PlayerCyanBright.copy(alpha = 0.88f),
                    GoldMetallic.copy(alpha = 0.52f),
                    PlayerCyan.copy(alpha = 0.40f),
                ),
            start = Offset(0f, 0f),
            end = Offset(420f, 220f),
        )

    val OppBorderBrush: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    OppRedBright.copy(alpha = 0.88f),
                    ImaginaryViolet.copy(alpha = 0.52f),
                    OppRed.copy(alpha = 0.42f),
                ),
            start = Offset(0f, 0f),
            end = Offset(420f, 220f),
        )

    fun frameColorFor(kind: DuelCardFrameKind): Color =
        when (kind) {
            DuelCardFrameKind.NORMAL -> FrameNormal
            DuelCardFrameKind.EFFECT -> FrameEffect
            DuelCardFrameKind.RITUAL -> FrameRitual
            DuelCardFrameKind.FUSION -> FrameFusion
            DuelCardFrameKind.SYNCHRO -> FrameSynchro
            DuelCardFrameKind.XYZ -> FrameXyz
            DuelCardFrameKind.LINK -> FrameLink
            DuelCardFrameKind.HYPER -> FrameHyper
            DuelCardFrameKind.SPELL -> FrameSpell
            DuelCardFrameKind.TRAP -> FrameTrap
            DuelCardFrameKind.UNKNOWN -> FrameUnknown
        }

    fun frameAccentFor(kind: DuelCardFrameKind): Color =
        when (kind) {
            DuelCardFrameKind.XYZ -> GoldGlow
            DuelCardFrameKind.LINK -> CyanSummon
            DuelCardFrameKind.SYNCHRO -> Color(0xFFFFFFFF)
            else -> frameColorFor(kind)
        }

    /** 星铁光锥级金属光泽卡框画刷（斜向高光 + 鎏金微晕）。 */
    fun frameBrushFor(
        kind: DuelCardFrameKind,
        isPendulum: Boolean,
    ): Brush {
        val top = frameColorFor(kind)
        return when {
            isPendulum ->
                Brush.verticalGradient(
                    listOf(
                        top,
                        top.copy(alpha = 0.90f),
                        GoldMetallic.copy(alpha = 0.82f),
                        FrameSpell,
                        Color(0xFF0E6B58),
                    ),
                )
            kind == DuelCardFrameKind.XYZ ->
                Brush.linearGradient(
                    listOf(
                        Color(0xFF474E6B),
                        Color(0xFF171A29),
                        GoldMetallic.copy(alpha = 0.92f),
                        Color(0xFF1B1F30),
                    ),
                )
            kind == DuelCardFrameKind.LINK ->
                Brush.linearGradient(
                    listOf(
                        Color(0xFF60CFFF),
                        FrameLink,
                        Color(0xFF102E6B),
                        Color(0xFF38BDF8),
                    ),
                )
            kind == DuelCardFrameKind.SYNCHRO ->
                Brush.linearGradient(
                    listOf(
                        Color(0xFFFFFFFF),
                        Color(0xFFDDE7F6),
                        Color(0xFFAEC2DF),
                        Color(0xFFF6FAFF),
                    ),
                )
            kind == DuelCardFrameKind.FUSION ->
                Brush.linearGradient(
                    listOf(
                        Color(0xFFE09EFF),
                        FrameFusion,
                        Color(0xFF531E78),
                        Color(0xFFC084FC),
                    ),
                )
            else ->
                Brush.linearGradient(
                    listOf(
                        top.copy(alpha = 0.98f),
                        top.copy(alpha = 0.78f),
                        Color(0xFF15182B).copy(alpha = 0.82f),
                        top.copy(alpha = 0.88f),
                    ),
                )
        }
    }

    fun attributeColorFor(attr: DuelAttribute): Color =
        when (attr) {
            DuelAttribute.LIGHT -> Color(0xFFFFEA75)
            DuelAttribute.DARK -> Color(0xFFB37BFF)
            DuelAttribute.EARTH -> Color(0xFFE59843)
            DuelAttribute.WATER -> Color(0xFF58D4FF)
            DuelAttribute.FIRE -> Color(0xFFFF595E)
            DuelAttribute.WIND -> Color(0xFF5CE5BE)
            DuelAttribute.DIVINE -> Color(0xFFFFC857)
            DuelAttribute.NONE, DuelAttribute.UNKNOWN -> Color(0xFF9AA3BD)
        }

    private val bevelCache = ConcurrentHashMap<String, Shape>()

    /** 星铁 × MD 建筑感斜切角形状（带缓存，零每帧分配）。 */
    fun bevelShape(
        cutDp: Dp = 8.dp,
        cutTopLeft: Boolean = true,
        cutTopRight: Boolean = true,
        cutBottomRight: Boolean = true,
        cutBottomLeft: Boolean = true,
    ): Shape {
        val key = "${cutDp.value}|$cutTopLeft|$cutTopRight|$cutBottomRight|$cutBottomLeft"
        return bevelCache.getOrPut(key) {
            GenericShape { size, _ ->
                val cut = (size.minDimension * 0.24f).coerceAtMost(cutDp.value * 2.8f)
                addBevelContour(
                    path = this,
                    w = size.width,
                    h = size.height,
                    cut = cut,
                    cutTopLeft = cutTopLeft,
                    cutTopRight = cutTopRight,
                    cutBottomRight = cutBottomRight,
                    cutBottomLeft = cutBottomLeft,
                )
            }
        }
    }
}

internal fun addBevelContour(
    path: Path,
    w: Float,
    h: Float,
    cut: Float,
    cutTopLeft: Boolean = true,
    cutTopRight: Boolean = true,
    cutBottomRight: Boolean = true,
    cutBottomLeft: Boolean = true,
) {
    path.moveTo(if (cutTopLeft) cut else 0f, 0f)
    path.lineTo(if (cutTopRight) w - cut else w, 0f)
    if (cutTopRight) path.lineTo(w, cut)
    path.lineTo(w, if (cutBottomRight) h - cut else h)
    if (cutBottomRight) path.lineTo(w - cut, h)
    path.lineTo(if (cutBottomLeft) cut else 0f, h)
    if (cutBottomLeft) path.lineTo(0f, h - cut)
    path.lineTo(0f, if (cutTopLeft) cut else 0f)
    path.close()
}

/**
 * 星铁风格斜切黑曜磨砂玻璃修饰符：
 * - 通透黑曜渐变 + 左上柔白漫反射 + 顶部 1px 受光棱线 + 斜切金属细边 + 可选鎏金折角饰钉。
 */
internal fun Modifier.hsrBevelGlass(
    cutDp: Dp = 8.dp,
    backgroundBrush: Brush = EraDuelTheme.GlassPanelBrush,
    borderBrush: Brush = EraDuelTheme.GoldBorderBrush,
    borderWidth: Dp = 0.85.dp,
    accentRim: Color = EraDuelTheme.GoldMetallic,
    cutTopLeft: Boolean = true,
    cutTopRight: Boolean = true,
    cutBottomRight: Boolean = true,
    cutBottomLeft: Boolean = true,
    showSpecular: Boolean = true,
    showCornerTicks: Boolean = false,
): Modifier {
    val shape =
        EraDuelTheme.bevelShape(
            cutDp = cutDp,
            cutTopLeft = cutTopLeft,
            cutTopRight = cutTopRight,
            cutBottomRight = cutBottomRight,
            cutBottomLeft = cutBottomLeft,
        )
    return this
        .clip(shape)
        .drawWithContent {
            val w = size.width
            val h = size.height
            if (w > 2f && h > 2f) {
                val cut = (size.minDimension * 0.24f).coerceAtMost(cutDp.value * 2.8f)
                val outline =
                    Path().apply {
                        addBevelContour(
                            path = this,
                            w = w,
                            h = h,
                            cut = cut,
                            cutTopLeft = cutTopLeft,
                            cutTopRight = cutTopRight,
                            cutBottomRight = cutBottomRight,
                            cutBottomLeft = cutBottomLeft,
                        )
                    }
                drawPath(path = outline, brush = backgroundBrush)

                if (showSpecular) {
                    drawRect(
                        brush =
                            Brush.linearGradient(
                                colors =
                                    listOf(
                                        Color.White.copy(alpha = 0.085f),
                                        accentRim.copy(alpha = 0.032f),
                                        Color.Transparent,
                                    ),
                                start = Offset.Zero,
                                end = Offset(w * 0.72f, h * 0.75f),
                            ),
                    )
                    // 顶部玻璃高光亮棱
                    drawLine(
                        brush =
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.White.copy(alpha = 0.28f),
                                    accentRim.copy(alpha = 0.42f),
                                    Color.Transparent,
                                ),
                            ),
                        start = Offset(if (cutTopLeft) cut else 2f, 0.9f),
                        end = Offset(if (cutTopRight) w - cut else w - 2f, 0.9f),
                        strokeWidth = 1.15f,
                    )
                }

                drawContent()

                drawPath(
                    path = outline,
                    brush = borderBrush,
                    style = Stroke(width = borderWidth.toPx()),
                )

                if (showCornerTicks) {
                    drawHsrBevelCornerAccents(w = w, h = h, cut = cut, accent = accentRim)
                }
            } else {
                drawContent()
            }
        }
}

/** 绘制星铁标志性斜切鎏金折角强化线。 */
internal fun DrawScope.drawHsrBevelCornerAccents(
    w: Float,
    h: Float,
    cut: Float,
    accent: Color,
) {
    val seg = (minOf(w, h) * 0.16f).coerceIn(5.dp.toPx(), 12.dp.toPx())
    val strokeW = 1.35.dp.toPx()
    val c = accent.copy(alpha = 0.85f)
    // 左上斜切加亮
    drawLine(c, Offset(0f, cut + seg * 0.5f), Offset(0f, cut), strokeW, StrokeCap.Round)
    drawLine(c, Offset(0f, cut), Offset(cut, 0f), strokeW, StrokeCap.Round)
    drawLine(c, Offset(cut, 0f), Offset(cut + seg, 0f), strokeW, StrokeCap.Round)
    // 右下斜切加亮
    drawLine(c, Offset(w, h - cut - seg * 0.5f), Offset(w, h - cut), strokeW, StrokeCap.Round)
    drawLine(c, Offset(w, h - cut), Offset(w - cut, h), strokeW, StrokeCap.Round)
    drawLine(c, Offset(w - cut, h), Offset(w - cut - seg, h), strokeW, StrokeCap.Round)
}

/**
 * 绘制星铁标志性凹边四芒星 `✦`（常用于回合碑、阶段罗盘、EX 怪兽区、星尘闪点）。
 */
internal fun DrawScope.drawHsrStarlight(
    center: Offset,
    radius: Float,
    color: Color,
    alpha: Float = 1f,
    withHalo: Boolean = true,
) {
    if (radius <= 0.5f || alpha <= 0.01f) return
    val cx = center.x
    val cy = center.y
    if (withHalo) {
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(color.copy(alpha = 0.42f * alpha), Color.Transparent),
                    center = center,
                    radius = radius * 1.65f,
                ),
            radius = radius * 1.65f,
            center = center,
        )
    }
    val inner = radius * 0.24f
    val star =
        Path().apply {
            moveTo(cx, cy - radius)
            quadraticTo(cx + inner * 0.45f, cy - inner * 0.45f, cx + radius, cy)
            quadraticTo(cx + inner * 0.45f, cy + inner * 0.45f, cx, cy + radius)
            quadraticTo(cx - inner * 0.45f, cy + inner * 0.45f, cx - radius, cy)
            quadraticTo(cx - inner * 0.45f, cy - inner * 0.45f, cx, cy - radius)
            close()
        }
    drawPath(path = star, color = color.copy(alpha = alpha))
    drawCircle(color = Color.White.copy(alpha = 0.85f * alpha), radius = radius * 0.18f, center = center)
}

/** 星铁典籍衬线标题样式（用于回合碑、阶段标题、王牌降临）。 */
internal fun hsrTitleStyle(
    color: Color,
    fontSize: TextUnit,
    fontWeight: FontWeight = FontWeight.Bold,
    letterSpacing: TextUnit = 0.6.sp,
): TextStyle =
    TextStyle(
        color = color,
        fontSize = fontSize,
        lineHeight = fontSize * 1.12f,
        fontWeight = fontWeight,
        fontFamily = FontFamily.Serif,
        letterSpacing = letterSpacing,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )

/**
 * 兼容旧入口的静态星穹决斗场画布（新主盘面使用 File 4 的 `MdEnhancedArenaBackdrop`）。
 */
@Composable
internal fun MdArenaBackdropCanvas(
    isSelfTurn: Boolean,
    isBattlePhase: Boolean,
    pulseAlpha: Float,
    modifier: Modifier = Modifier,
) {
    val turnAccent =
        when {
            isBattlePhase -> EraDuelTheme.CrimsonAttack
            isSelfTurn -> EraDuelTheme.PlayerCyan
            else -> EraDuelTheme.OppRed
        }

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.49f

        drawRect(
            brush =
                Brush.verticalGradient(
                    colors = listOf(EraDuelTheme.ArenaTop, EraDuelTheme.ArenaMid, EraDuelTheme.ArenaBottom),
                ),
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(EraDuelTheme.OppRed.copy(alpha = 0.14f), Color.Transparent),
                    center = Offset(cx, h * 0.14f),
                    radius = w * 0.48f,
                ),
            radius = w * 0.48f,
            center = Offset(cx, h * 0.14f),
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(EraDuelTheme.PlayerCyan.copy(alpha = 0.16f), Color.Transparent),
                    center = Offset(cx, h * 0.84f),
                    radius = w * 0.52f,
                ),
            radius = w * 0.52f,
            center = Offset(cx, h * 0.84f),
        )
        drawLine(
            brush =
                Brush.horizontalGradient(
                    colors =
                        listOf(
                            Color.Transparent,
                            turnAccent.copy(alpha = 0.30f + 0.35f * pulseAlpha),
                            EraDuelTheme.GoldSoft.copy(alpha = 0.78f),
                            turnAccent.copy(alpha = 0.30f + 0.35f * pulseAlpha),
                            Color.Transparent,
                        ),
                ),
            start = Offset(w * 0.08f, cy),
            end = Offset(w * 0.92f, cy),
            strokeWidth = 2.dp.toPx(),
        )
        drawHsrStarlight(Offset(cx, cy), h * 0.06f, EraDuelTheme.GoldGlow, alpha = 0.35f + 0.25f * pulseAlpha)
    }
}

/**
 * 博物馆级星铁 × 游戏王「星穹星轨罗盘卡背」：
 * 用于对方里侧怪兽/盖卡、主卡组/额外卡组叠堆以及卡图缺省展示。
 */
@Composable
internal fun MdCardBackCanvas(
    accentColor: Color = EraDuelTheme.GoldMetallic,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 2f || h <= 2f) return@Canvas
        val pad = minOf(w, h) * 0.085f
        val cut = minOf(w, h) * 0.10f

        // 1. 深空黑曜暗星紫底色
        drawRect(
            brush =
                Brush.linearGradient(
                    colors = listOf(Color(0xFF171329), Color(0xFF0A0B18), Color(0xFF21162E)),
                    start = Offset.Zero,
                    end = Offset(w, h),
                ),
        )

        // 2. 外斜切鎏金装饰框
        val outerFrame =
            Path().apply {
                moveTo(pad + cut, pad)
                lineTo(w - pad - cut, pad)
                lineTo(w - pad, pad + cut)
                lineTo(w - pad, h - pad - cut)
                lineTo(w - pad - cut, h - pad)
                lineTo(pad + cut, h - pad)
                lineTo(pad, h - pad - cut)
                lineTo(pad, pad + cut)
                close()
            }
        drawPath(
            path = outerFrame,
            color = accentColor.copy(alpha = 0.72f),
            style = Stroke(width = 1.dp.toPx()),
        )

        // 3. 中央椭圆星穹漩涡
        val cx = w * 0.5f
        val cy = h * 0.5f
        val ow = (w - pad * 2.2f) * 0.70f
        val oh = (h - pad * 2.2f) * 0.68f
        drawOval(
            brush =
                Brush.radialGradient(
                    colors =
                        listOf(
                            Color(0xFF050611),
                            Color(0xFF1A163D),
                            Color(0xFF3A2442),
                            accentColor.copy(alpha = 0.28f),
                        ),
                    center = Offset(cx, cy),
                    radius = maxOf(ow, oh) * 0.58f,
                ),
            topLeft = Offset(cx - ow * 0.5f, cy - oh * 0.5f),
            size = Size(ow, oh),
        )
        drawOval(
            color = accentColor.copy(alpha = 0.68f),
            topLeft = Offset(cx - ow * 0.5f, cy - oh * 0.5f),
            size = Size(ow, oh),
            style = Stroke(width = 0.95.dp.toPx()),
        )

        // 4. 12 宫星轨细刻度与倾斜星环
        val ringR = minOf(ow, oh) * 0.42f
        if (ringR >= 6f) {
            drawCircle(
                color = accentColor.copy(alpha = 0.36f),
                radius = ringR,
                center = Offset(cx, cy),
                style = Stroke(width = 0.7.dp.toPx()),
            )
            for (k in 0 until 12) {
                val a = (k * 30.0 * PI / 180.0).toFloat()
                val r0 = ringR * 0.86f
                val r1 = ringR * 1.06f
                drawLine(
                    color = accentColor.copy(alpha = if (k % 3 == 0) 0.72f else 0.32f),
                    start = Offset(cx + cos(a) * r0, cy + sin(a) * r0),
                    end = Offset(cx + cos(a) * r1, cy + sin(a) * r1),
                    strokeWidth = (if (k % 3 == 0) 1.0f else 0.6f).dp.toPx(),
                )
            }
            rotate(degrees = 24f, pivot = Offset(cx, cy)) {
                drawOval(
                    color = EraDuelTheme.StarlightSilver.copy(alpha = 0.30f),
                    topLeft = Offset(cx - ringR * 1.15f, cy - ringR * 0.38f),
                    size = Size(ringR * 2.30f, ringR * 0.76f),
                    style = Stroke(width = 0.7.dp.toPx()),
                )
            }
            // 5. 中心星铁四芒星徽记
            drawHsrStarlight(
                center = Offset(cx, cy),
                radius = ringR * 0.56f,
                color = accentColor,
                alpha = 0.90f,
                withHalo = true,
            )
        }
    }
}
