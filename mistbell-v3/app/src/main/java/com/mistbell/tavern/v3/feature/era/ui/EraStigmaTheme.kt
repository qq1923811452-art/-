@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * 《崩坏：圣痕诸天录》Era 模块视觉主题色板 —— 「星穹黑曜磨砂 + 圣痕香槟金」。
 *
 * 采用低饱和黑曜半透明玻璃基色 + 方向性受光棱边 + 香槟金克制点缀，
 * 避免实心高饱和紫框造成的厚重表格感。
 */
object StigmaPalette {
    // 核心基准色 —— 低饱和星穹黑曜 + 虚数星紫 + 香槟圣痕金
    val VoidPurple = Color(0xFF111020) // 主色：深空星曜黑
    val HonkaiViolet = Color(0xFF8368FF) // 辅色：通透虚数紫
    val StigmaGold = Color(0xFFE6C882) // 强调金：丝绸香槟金
    val StarlightHighlight = Color(0xFFC9BEFF) // 高光：星芒银紫

    // 黑曜半透明磨砂层级（让背后虚化实景与星云光晕柔和透出）
    val Abyss = Color(0xFF080812)
    val SurfaceDeep = Color(0xB80E0E1C)
    val SurfaceCard = Color(0xA619182D)
    val SurfaceElevated = Color(0xBD24223E)
    val GlassTop = Color(0xA8201E3A)
    val GlassBottom = Color(0xCC0D0C1B)
    val GlassSoft = Color(0x7D161529)
    val GlassSheen = Color(0x38FFF1CC)
    val Scrim = Color(0xB306060F)

    // 新增：高级物理磨砂受光色
    val GlassUltraLight = Color(0x521C1B33)
    val GlassPanelTop = Color(0x9422203E)
    val GlassPanelBottom = Color(0xB80E0E1D)
    val FrostSpecularTop = Color(0x26FFFFFF)
    val FrostSpecularMid = Color(0x0DFFE9B8)
    val FrostRimBright = Color(0x5CEEE7FF)
    val FrostRimGold = Color(0x7AE6C882)
    val FrostRimShadow = Color(0x52000000)
    val BackdropVeilTop = Color(0xB80D0C1A)
    val BackdropVeilMid = Color(0xAD0A0A16)
    val BackdropVeilBottom = Color(0xD6070711)

    // 崩坏紫与圣痕金衍生色
    val HonkaiVioletDeep = Color(0xFF533AC8)
    val HonkaiVioletSoft = Color(0x2E8368FF)
    val HonkaiVioletGlow = Color(0x558368FF)
    val StigmaGoldBright = Color(0xFFFFE9B3)
    val StigmaGoldMuted = Color(0xFFB59858)
    val StigmaGoldBorder = Color(0x88E6C882)
    val StigmaGoldHairline = Color(0x42E6C882)
    val StigmaGoldSoft = Color(0x22E6C882)
    val StarlightSoft = Color(0x24FFFFFF)
    val StarlightBorder = Color(0x52C9BEFF)

    // 文本层级（暖象牙白 + 清透银灰，磨砂底上高对比可读）
    val TextPrimary = Color(0xFFFAF7F0)
    val TextSecondary = Color(0xFFD2CCE0)
    val TextTertiary = Color(0xFF938DAD)
    val TextOnGold = Color(0xFF171320)

    // 语义状态色（降低底色饱和度，保持磨砂清透感）
    val Crimson = Color(0xFFFF7597)
    val CrimsonSoft = Color(0x7A3D1226)
    val CrimsonBorder = Color(0x8CFF7597)
    val Emerald = Color(0xFF5CE5BE)
    val EmeraldSoft = Color(0x6E10322B)
    val EmeraldBorder = Color(0x805CE5BE)
    val CyanGlow = Color(0xFF82EBFF)
    val CyanSoft = Color(0x6E102C3F)
    val RoseAccent = Color(0xFFF78EC8)
    val RoseSoft = Color(0x7A3E1530)
    val DividerGold = Color(0x33E6C882)
}

/** 圣痕主题渐变画刷集合（重点强化玻璃受光方向与透明层次）。 */
object StigmaBrushes {
    /** 标准磨砂玻璃卡片底色（通透黑曜渐变，非死实心填充）。 */
    val GlassCard: Brush =
        Brush.verticalGradient(
            listOf(
                StigmaPalette.GlassPanelTop,
                Color(0xA6141326),
                StigmaPalette.GlassPanelBottom,
            ),
        )

    /** 浮窗与重点卡片磨砂底色（兼具可读性与玻璃通透层次）。 */
    val HeroCard: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color(0xDE1E1C38),
                    Color(0xE6121124),
                    Color(0xF00A0A17),
                ),
            start = Offset(0f, 0f),
            end = Offset(1100f, 750f),
        )

    /** 次级内嵌玻璃槽位（极轻通透暗玻璃，去厚重黑框感）。 */
    val InsetPanel: Brush =
        Brush.verticalGradient(
            listOf(
                Color(0x7A151428),
                Color(0x9C0B0B17),
            ),
        )

    /** 极轻磨砂表面（适合全屏立绘/场景上的悬浮信息层）。 */
    val FrostedFloat: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color(0x8C232142),
                    Color(0x9E141328),
                    Color(0xB30D0D1C),
                ),
            start = Offset(0f, 0f),
            end = Offset(720f, 520f),
        )

    /** 玻璃顶层漫反射光泽（左上受光 → 右下消散）。 */
    val FrostedSheen: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    StigmaPalette.FrostSpecularTop,
                    StigmaPalette.FrostSpecularMid,
                    Color.Transparent,
                ),
            start = Offset(0f, 0f),
            end = Offset(520f, 380f),
        )

    /** 方向性受光香槟金描边（左上亮棱 → 右下柔隐，营造 3D 倒角玻璃感）。 */
    val GoldBorder: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    StigmaPalette.StigmaGoldBright.copy(alpha = 0.78f),
                    StigmaPalette.StigmaGold.copy(alpha = 0.36f),
                    StigmaPalette.StarlightHighlight.copy(alpha = 0.22f),
                    StigmaPalette.StigmaGold.copy(alpha = 0.42f),
                ),
            start = Offset(0f, 0f),
            end = Offset(700f, 500f),
        )

    /** 轻量磨砂玻璃受光细边（左上银白高光 → 右下极淡收尾）。 */
    val HairlineBorder: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color(0x52FFFFFF),
                    Color(0x2EE6C882),
                    Color(0x14FFFFFF),
                ),
            start = Offset(0f, 0f),
            end = Offset(600f, 420f),
        )

    /** 主按钮渐变（通透星紫能量渐变）。 */
    val PrimaryButton: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color(0xD9876DFF),
                    Color(0xE6593FD1),
                ),
            start = Offset(0f, 0f),
            end = Offset(480f, 160f),
        )

    /** 圣痕香槟金丝绸按钮渐变（克制温润，不刺眼）。 */
    val GoldButton: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color(0xFFFBF0CC),
                    Color(0xFFE7C87E),
                    Color(0xFFD2AD5C),
                ),
            start = Offset(0f, 0f),
            end = Offset(480f, 180f),
        )

    /** 磨砂玻璃次级按钮底色。 */
    val GlassButton: Brush =
        Brush.verticalGradient(
            listOf(
                Color(0x8F272447),
                Color(0xAD141328),
            ),
        )

    /** 警示/退出磨砂按钮底色。 */
    val DangerButton: Brush =
        Brush.horizontalGradient(
            listOf(
                Color(0xB3591A37),
                Color(0xC2350E24),
            ),
        )

    /** 舞台微暗角滤镜。 */
    val StageOverlayScrim: Brush =
        Brush.verticalGradient(
            listOf(
                Color(0x6B0D0A1C),
                Color(0x1F141026),
                Color(0x70090715),
            ),
        )

    /** 全屏磨砂氛围幕布渐变（配合背后 GPU 实景模糊呈现通透星穹感）。 */
    val ScreenAtmosphere: Brush =
        Brush.verticalGradient(
            listOf(
                StigmaPalette.BackdropVeilTop,
                StigmaPalette.BackdropVeilMid,
                StigmaPalette.BackdropVeilBottom,
            ),
        )

    /** 金线渐隐分隔条。 */
    val GoldRule: Brush =
        Brush.horizontalGradient(
            listOf(
                StigmaPalette.StigmaGold.copy(alpha = 0.62f),
                StigmaPalette.StarlightHighlight.copy(alpha = 0.22f),
                Color.Transparent,
            ),
        )
}

/** 圣痕主题圆角规范（建筑感利落微圆角）。 */
object StigmaShape {
    val Pill = RoundedCornerShape(999.dp)
    val Chip = RoundedCornerShape(8.dp)
    val Button = RoundedCornerShape(10.dp)
    val CardSmall = RoundedCornerShape(10.dp)
    val Card = RoundedCornerShape(14.dp)
    val Dialog = RoundedCornerShape(16.dp)
}

/** Material 3 色彩方案：星穹黑曜磨砂 + 香槟圣痕金。 */
val EraStigmaColorScheme =
    darkColorScheme(
        primary = StigmaPalette.HonkaiViolet,
        onPrimary = StigmaPalette.TextPrimary,
        primaryContainer = StigmaPalette.VoidPurple,
        onPrimaryContainer = StigmaPalette.StarlightHighlight,
        secondary = StigmaPalette.StigmaGold,
        onSecondary = StigmaPalette.TextOnGold,
        secondaryContainer = StigmaPalette.SurfaceCard,
        onSecondaryContainer = StigmaPalette.StigmaGoldBright,
        tertiary = StigmaPalette.StarlightHighlight,
        onTertiary = StigmaPalette.VoidPurple,
        background = StigmaPalette.Abyss,
        onBackground = StigmaPalette.TextPrimary,
        surface = StigmaPalette.VoidPurple,
        onSurface = StigmaPalette.TextPrimary,
        surfaceVariant = StigmaPalette.SurfaceCard,
        onSurfaceVariant = StigmaPalette.TextSecondary,
        surfaceContainer = StigmaPalette.SurfaceDeep,
        surfaceContainerHigh = StigmaPalette.SurfaceElevated,
        outline = StigmaPalette.StigmaGoldHairline,
        outlineVariant = StigmaPalette.StarlightSoft,
        error = StigmaPalette.Crimson,
        onError = StigmaPalette.VoidPurple,
    )

/**
 * Material 3 字体排版：标题衬线典籍感，正文与数值清爽克制。
 */
val EraStigmaTypography =
    Typography(
        displayLarge =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                fontSize = 32.sp,
                lineHeight = 40.sp,
                letterSpacing = 1.2.sp,
            ),
        headlineLarge =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                fontSize = 26.sp,
                lineHeight = 32.sp,
                letterSpacing = 1.sp,
            ),
        headlineMedium =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
                lineHeight = 28.sp,
                letterSpacing = 0.8.sp,
            ),
        titleLarge =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                lineHeight = 24.sp,
                letterSpacing = 0.6.sp,
            ),
        titleMedium =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                letterSpacing = 0.5.sp,
            ),
        titleSmall =
            TextStyle(
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.4.sp,
            ),
        bodyLarge =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 21.sp,
            ),
        bodyMedium =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Normal,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            ),
        bodySmall =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Normal,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            ),
        labelLarge =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.3.sp,
            ),
        labelMedium =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Medium,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                letterSpacing = 0.3.sp,
            ),
        labelSmall =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Medium,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                letterSpacing = 0.4.sp,
            ),
    )

/** Material 3 形状系统。 */
val EraStigmaShapes =
    Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = StigmaShape.Chip,
        medium = StigmaShape.CardSmall,
        large = StigmaShape.Card,
        extraLarge = StigmaShape.Dialog,
    )

/** Era 圣痕诸天录主题容器。 */
@Composable
fun EraStigmaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = EraStigmaColorScheme,
        typography = EraStigmaTypography,
        shapes = EraStigmaShapes,
        content = content,
    )
}

/**
 * 安全的实景高斯模糊修饰符：Android 12+ 启用原生 GPU RenderEffect 虚化，低版本零开销直通。
 * 用于在打开全屏磨砂面板时柔和虚化背后的舞台场景与立绘，形成真实磨砂玻璃纵深感。
 */
fun Modifier.stigmaBackdropBlur(
    enabled: Boolean,
    radius: Dp = 18.dp,
): Modifier =
    if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        this.blur(radius = radius, edgeTreatment = BlurredEdgeTreatment.Unbounded)
    } else {
        this
    }

/**
 * 多层物理磨砂玻璃修饰符：
 * - 半透明黑曜底色 + 左上受光漫反射光泽 + 极淡斜向霜纹折射带 + 1px 顶部亮棱与底部暗倒角；
 * - 替代生硬的实心纯色块填充，保持极低绘制开销。
 */
fun Modifier.stigmaFrostedGlass(
    shape: Shape = StigmaShape.CardSmall,
    backgroundBrush: Brush = StigmaBrushes.GlassCard,
    borderBrush: Brush = StigmaBrushes.HairlineBorder,
    borderWidth: Dp = 0.75.dp,
    accentRim: Color = StigmaPalette.StigmaGoldBright,
    showSpecularSheen: Boolean = true,
): Modifier =
    this
        .clip(shape)
        .background(backgroundBrush)
        .drawWithContent {
            if (showSpecularSheen) {
                drawFrostedGlassOverlay(accentRim = accentRim)
            }
            drawContent()
        }
        .border(width = borderWidth, brush = borderBrush, shape = shape)

private fun DrawScope.drawFrostedGlassOverlay(accentRim: Color) {
    val w = size.width
    val h = size.height
    if (w <= 2f || h <= 2f) return

    // 1. 左上受光柔白漫反射，模拟真实磨砂玻璃表面散射
    drawRect(
        brush =
            Brush.linearGradient(
                colors =
                    listOf(
                        Color.White.copy(alpha = 0.085f),
                        accentRim.copy(alpha = 0.032f),
                        Color.Transparent,
                    ),
                start = Offset(0f, 0f),
                end = Offset(w * 0.72f, h * 0.78f),
            ),
    )

    // 2. 极轻斜向玻璃折射反光带，消除平面纯色感
    val bandPath =
        Path().apply {
            moveTo(w * 0.08f, 0f)
            lineTo(w * 0.34f, 0f)
            lineTo(w * 0.14f, h)
            lineTo(0f, h)
            close()
        }
    drawPath(
        path = bandPath,
        brush =
            Brush.verticalGradient(
                colors =
                    listOf(
                        Color.White.copy(alpha = 0.042f),
                        Color.White.copy(alpha = 0.012f),
                        Color.Transparent,
                    ),
            ),
    )

    // 3. 顶部 1px 玻璃受光亮棱
    drawLine(
        brush =
            Brush.horizontalGradient(
                colors =
                    listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = 0.24f),
                        accentRim.copy(alpha = 0.34f),
                        Color.White.copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
            ),
        start = Offset(0f, 0.8f),
        end = Offset(w, 0.8f),
        strokeWidth = 1.1f,
    )

    // 4. 底部 1px 暗影倒角，强化玻璃厚度
    drawLine(
        brush =
            Brush.horizontalGradient(
                colors =
                    listOf(
                        Color.Transparent,
                        StigmaPalette.FrostRimShadow,
                        Color.Transparent,
                    ),
            ),
        start = Offset(0f, h - 0.8f),
        end = Offset(w, h - 0.8f),
        strokeWidth = 1.0f,
    )
}

/**
 * 轻量进入动效：淡入 + 轻微上移，仅在图层合成阶段执行，不触发布局重算。
 */
fun Modifier.stigmaEnterMotion(
    delayMillis: Int = 0,
    durationMillis: Int = 300,
    slideOffsetPx: Float = 20f,
): Modifier =
    composed {
        val progress = remember { Animatable(0f) }
        LaunchedEffect(Unit) {
            if (delayMillis > 0) delay(delayMillis.toLong())
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durationMillis, easing = FastOutSlowInEasing),
            )
        }
        graphicsLayer {
            val v = progress.value
            alpha = v
            translationY = (1f - v) * slideOffsetPx
        }
    }

/**
 * 轻量按压缩放动效：监听按压态并平滑回弹。
 */
fun Modifier.stigmaPressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.96f,
): Modifier =
    composed {
        val pressed by interactionSource.collectIsPressedAsState()
        val scale by
            animateFloatAsState(
                targetValue = if (pressed) pressedScale else 1f,
                animationSpec =
                    spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMedium,
                    ),
                label = "stigmaPressScale",
            )
        graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    }

/**
 * 轻量卡片高光扫过动效：柔顺丝光扫过，保持低开销。
 */
fun Modifier.stigmaShimmerSweep(
    enabled: Boolean = true,
    durationMillis: Int = 4600,
    highlightColor: Color = StigmaPalette.StarlightHighlight,
): Modifier =
    if (!enabled) {
        this
    } else {
        composed {
            val transition = rememberInfiniteTransition(label = "stigmaShimmer")
            val phase by
                transition.animateFloat(
                    initialValue = -0.6f,
                    targetValue = 1.6f,
                    animationSpec =
                        infiniteRepeatable(
                            animation = tween(durationMillis = durationMillis, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart,
                        ),
                    label = "stigmaShimmerPhase",
                )
            drawWithContent {
                drawContent()
                val w = size.width
                val h = size.height
                if (w > 0f && h > 0f) {
                    val band = w * 0.38f
                    val centerX = w * phase
                    val brush =
                        Brush.linearGradient(
                            colors =
                                listOf(
                                    Color.Transparent,
                                    highlightColor.copy(alpha = 0.065f),
                                    StigmaPalette.StigmaGoldBright.copy(alpha = 0.055f),
                                    Color.Transparent,
                                ),
                            start = Offset(centerX - band, 0f),
                            end = Offset(centerX + band, h),
                        )
                    drawRect(brush = brush)
                }
            }
        }
    }

/** 圣痕按钮风格枚举。 */
enum class StigmaButtonStyle {
    Primary,
    Gold,
    Glass,
    Danger,
}

/**
 * 星铁建筑感精微角饰：仅在卡片四角轻勾极细鎏金折线，去除原先突兀的内框线与顶边孤点。
 */
fun Modifier.stigmaOrnamentalFrame(
    enabled: Boolean = true,
    accent: Color = StigmaPalette.StigmaGold,
    cornerLengthPx: Float = 13f,
): Modifier =
    if (!enabled) {
        this
    } else {
        drawWithContent {
            drawContent()
            drawOrnamentalCorners(accent = accent, cornerLen = cornerLengthPx)
        }
    }

private fun DrawScope.drawOrnamentalCorners(
    accent: Color,
    cornerLen: Float,
) {
    val w = size.width
    val h = size.height
    if (w < cornerLen * 4f || h < cornerLen * 4f) return
    val inset = 6.5f
    val strokeW = 1.15f
    val cornerColor = accent.copy(alpha = 0.56f)

    val corners =
        listOf(
            Triple(Offset(inset, inset + cornerLen), Offset(inset, inset), Offset(inset + cornerLen, inset)),
            Triple(
                Offset(w - inset - cornerLen, inset),
                Offset(w - inset, inset),
                Offset(w - inset, inset + cornerLen),
            ),
            Triple(
                Offset(inset, h - inset - cornerLen),
                Offset(inset, h - inset),
                Offset(inset + cornerLen, h - inset),
            ),
            Triple(
                Offset(w - inset - cornerLen, h - inset),
                Offset(w - inset, h - inset),
                Offset(w - inset, h - inset - cornerLen),
            ),
        )
    corners.forEach { (p1, p2, p3) ->
        val path =
            Path().apply {
                moveTo(p1.x, p1.y)
                lineTo(p2.x, p2.y)
                lineTo(p3.x, p3.y)
            }
        drawPath(path = path, color = cornerColor, style = Stroke(width = strokeW))
    }
}

/**
 * 全屏星穹磨砂氛围容器：
 * 叠加半透明暗雾幕布 + 柔和香槟金/虚数紫星云光晕 + 极淡星轨几何细线，
 * 配合底层的实景虚化舞台，营造星穹铁道级通透纵深背景。
 */
@Composable
fun StigmaAtmosphericBackdrop(
    modifier: Modifier = Modifier,
    veilBrush: Brush = StigmaBrushes.ScreenAtmosphere,
    accentGlow: Color = StigmaPalette.StigmaGold,
    secondaryGlow: Color = StigmaPalette.HonkaiViolet,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(veilBrush),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            // 右上香槟金柔和氛围光斑
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(accentGlow.copy(alpha = 0.11f), Color.Transparent),
                        center = Offset(w * 0.84f, h * 0.14f),
                        radius = w * 0.44f,
                    ),
                radius = w * 0.44f,
                center = Offset(w * 0.84f, h * 0.14f),
            )
            // 左下虚数星紫氛围光斑
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(secondaryGlow.copy(alpha = 0.14f), Color.Transparent),
                        center = Offset(w * 0.16f, h * 0.86f),
                        radius = w * 0.48f,
                    ),
                radius = w * 0.48f,
                center = Offset(w * 0.16f, h * 0.86f),
            )
            // 极细星轨弧线与建筑感斜切光丝（极低透明，只增质感不抢主视觉）
            val orbitCenter = Offset(w * 0.92f, h * 0.08f)
            drawCircle(
                color = accentGlow.copy(alpha = 0.06f),
                radius = h * 0.56f,
                center = orbitCenter,
                style = Stroke(width = 1.dp.toPx()),
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.035f),
                radius = h * 0.82f,
                center = orbitCenter,
                style = Stroke(width = 0.8.dp.toPx()),
            )
            drawLine(
                brush =
                    Brush.linearGradient(
                        colors =
                            listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.055f),
                                accentGlow.copy(alpha = 0.05f),
                                Color.Transparent,
                            ),
                        start = Offset(w * 0.06f, 0f),
                        end = Offset(w * 0.36f, h),
                    ),
                start = Offset(w * 0.06f, 0f),
                end = Offset(w * 0.36f, h),
                strokeWidth = 0.8.dp.toPx(),
            )
        }
        content()
    }
}

/**
 * 新一代星铁风通透磨砂面板：
 * 比 StigmaCard 更轻盈通透，适合悬浮信息区、侧栏、双栏布局容器，彻底替代粗边框黑盒。
 */
@Composable
fun StigmaGlassPanel(
    modifier: Modifier = Modifier,
    shape: Shape = StigmaShape.CardSmall,
    backgroundBrush: Brush = StigmaBrushes.FrostedFloat,
    borderBrush: Brush = StigmaBrushes.HairlineBorder,
    borderWidth: Dp = 0.75.dp,
    accentRim: Color = StigmaPalette.StigmaGoldBright,
    contentPadding: PaddingValues = PaddingValues(12.dp),
    showCornerTicks: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier =
            modifier
                .stigmaFrostedGlass(
                    shape = shape,
                    backgroundBrush = backgroundBrush,
                    borderBrush = borderBrush,
                    borderWidth = borderWidth,
                    accentRim = accentRim,
                )
                .stigmaOrnamentalFrame(enabled = showCornerTicks, accent = accentRim),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(contentPadding),
            content = content,
        )
    }
}

/**
 * 星铁风极简磨砂返回按钮（替代沉重带大标题的顶栏）。
 */
@Composable
fun StigmaCompactBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    contentDescription: String = "返回",
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier =
            modifier
                .height(30.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.92f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush = StigmaBrushes.GlassButton,
                    borderBrush = StigmaBrushes.HairlineBorder,
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                )
                .semantics { this.contentDescription = contentDescription }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = if (label.isNullOrBlank()) 11.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "‹",
            color = StigmaPalette.StigmaGoldBright,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        if (!label.isNullOrBlank()) {
            Text(
                text = label,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.labelMedium,
                maxLines = 1,
            )
        }
    }
}

/**
 * 轻量悬浮磨砂提示胶囊（用于商店兑换反馈、培育使用反馈，不占用固定行高）。
 */
@Composable
fun StigmaFloatingToast(
    message: String,
    modifier: Modifier = Modifier,
    accent: Color = StigmaPalette.Emerald,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val tintBrush =
        Brush.horizontalGradient(
            listOf(
                accent.copy(alpha = 0.22f),
                Color(0xD9121224),
                Color(0xE00C0C1A),
            ),
        )
    Row(
        modifier =
            modifier
                .shadow(8.dp, StigmaShape.Pill, ambientColor = accent.copy(alpha = 0.45f))
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush = tintBrush,
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.75f), Color(0x38FFFFFF)),
                        ),
                    borderWidth = 0.8.dp,
                    accentRim = accent,
                )
                .then(
                    if (onDismiss != null) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "✦",
            color = accent,
            fontSize = 10.sp,
        )
        Text(
            text = message,
            color = StigmaPalette.TextPrimary,
            style = EraStigmaTypography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            StigmaActionChip(
                label = actionLabel,
                onClick = onAction,
                accent = StigmaPalette.Crimson,
                backgroundColor = StigmaPalette.CrimsonSoft,
                height = 22.dp,
                shape = StigmaShape.Pill,
            )
        }
    }
}

/**
 * 星铁风左侧竖向磨砂导航项（带柔光竖向指示灯与按压反馈）。
 */
@Composable
fun StigmaVerticalNavItem(
    symbol: String,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    count: Int? = null,
    accent: Color = StigmaPalette.StigmaGoldBright,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (selected) {
            Brush.horizontalGradient(
                listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0.06f)),
            )
        } else {
            Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
        }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .clip(StigmaShape.Chip)
                .background(bgBrush)
                .then(
                    if (selected) {
                        Modifier.border(
                            width = 0.65.dp,
                            brush =
                                Brush.horizontalGradient(
                                    listOf(accent.copy(alpha = 0.58f), Color.Transparent),
                                ),
                            shape = StigmaShape.Chip,
                        )
                    } else {
                        Modifier
                    },
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    role = Role.Tab,
                    onClick = onClick,
                )
                .padding(vertical = 8.dp, horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .width(2.5.dp)
                    .height(if (selected) 20.dp else 0.dp)
                    .clip(StigmaShape.Pill)
                    .background(accent),
        )
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = symbol,
                color = if (selected) accent else StigmaPalette.TextTertiary,
                fontSize = 13.sp,
            )
            Text(
                text = label,
                color = if (selected) StigmaPalette.TextPrimary else StigmaPalette.TextSecondary,
                fontSize = 10.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null && count > 0) {
                Text(
                    text = "$count",
                    color = if (selected) accent else StigmaPalette.TextTertiary,
                    fontSize = 8.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/**
 * 磨砂圣痕卡片：多层物理玻璃光泽 + 方向性受光描边 + 可选星铁极细角饰、丝光扫过与入场动效。
 */
@Composable
fun StigmaCard(
    modifier: Modifier = Modifier,
    shape: Shape = StigmaShape.Card,
    backgroundBrush: Brush = StigmaBrushes.GlassCard,
    borderBrush: Brush = StigmaBrushes.GoldBorder,
    borderWidth: Dp = 0.85.dp,
    elevation: Dp = 6.dp,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    shimmerEnabled: Boolean = false,
    ornamental: Boolean = false,
    ornamentColor: Color = StigmaPalette.StigmaGold,
    animateEnter: Boolean = false,
    enterDelayMillis: Int = 0,
    content: @Composable ColumnScope.() -> Unit,
) {
    val enterModifier =
        if (animateEnter) {
            Modifier.stigmaEnterMotion(delayMillis = enterDelayMillis)
        } else {
            Modifier
        }
    Box(
        modifier =
            modifier
                .then(enterModifier)
                .shadow(
                    elevation = elevation,
                    shape = shape,
                    ambientColor = StigmaPalette.HonkaiVioletGlow,
                    spotColor = StigmaPalette.Abyss,
                )
                .stigmaFrostedGlass(
                    shape = shape,
                    backgroundBrush = backgroundBrush,
                    borderBrush = borderBrush,
                    borderWidth = borderWidth,
                    accentRim = ornamentColor,
                )
                .stigmaShimmerSweep(enabled = shimmerEnabled)
                .stigmaOrnamentalFrame(enabled = ornamental, accent = ornamentColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(contentPadding),
            content = content,
        )
    }
}

/** 按钮配色三件套：背景刷、描边刷、文字色。 */
private data class StigmaButtonVisual(
    val background: Brush,
    val border: Brush,
    val textColor: Color,
    val rimColor: Color,
)

private fun resolveButtonVisual(style: StigmaButtonStyle): StigmaButtonVisual =
    when (style) {
        StigmaButtonStyle.Primary ->
            StigmaButtonVisual(
                background = StigmaBrushes.PrimaryButton,
                border =
                    Brush.linearGradient(
                        listOf(
                            Color(0x99FFFFFF),
                            StigmaPalette.StarlightHighlight.copy(alpha = 0.55f),
                            StigmaPalette.StigmaGoldBorder,
                        ),
                    ),
                textColor = StigmaPalette.TextPrimary,
                rimColor = StigmaPalette.StarlightHighlight,
            )
        StigmaButtonStyle.Gold ->
            StigmaButtonVisual(
                background = StigmaBrushes.GoldButton,
                border =
                    Brush.linearGradient(
                        listOf(
                            Color(0xE6FFFFFF),
                            StigmaPalette.StigmaGoldBright,
                            StigmaPalette.StigmaGoldMuted,
                        ),
                    ),
                textColor = StigmaPalette.TextOnGold,
                rimColor = Color.White,
            )
        StigmaButtonStyle.Glass ->
            StigmaButtonVisual(
                background = StigmaBrushes.GlassButton,
                border = StigmaBrushes.HairlineBorder,
                textColor = StigmaPalette.StigmaGoldBright,
                rimColor = StigmaPalette.StigmaGoldBright,
            )
        StigmaButtonStyle.Danger ->
            StigmaButtonVisual(
                background = StigmaBrushes.DangerButton,
                border =
                    Brush.linearGradient(
                        listOf(
                            StigmaPalette.CrimsonBorder,
                            StigmaPalette.Crimson.copy(alpha = 0.32f),
                        ),
                    ),
                textColor = Color(0xFFFFD0DF),
                rimColor = StigmaPalette.Crimson,
            )
    }

/**
 * 圣痕交互按钮：内置按压缩放动效、顶部玻璃受光棱线与丝绸质感渐变。
 */
@Composable
fun StigmaButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: StigmaButtonStyle = StigmaButtonStyle.Primary,
    enabled: Boolean = true,
    compact: Boolean = false,
    shape: Shape = StigmaShape.Button,
    contentDescription: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val visual = resolveButtonVisual(style)
    val horizontalPadding = if (compact) 12.dp else 18.dp
    val verticalPadding = if (compact) 5.dp else 10.dp

    Box(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interactionSource)
                .graphicsLayer { alpha = if (enabled) 1f else 0.44f }
                .stigmaFrostedGlass(
                    shape = shape,
                    backgroundBrush = visual.background,
                    borderBrush = visual.border,
                    borderWidth = 0.8.dp,
                    accentRim = visual.rimColor,
                    showSpecularSheen = style != StigmaButtonStyle.Gold,
                )
                .semantics {
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = visual.textColor,
            style = if (compact) EraStigmaTypography.labelMedium else EraStigmaTypography.labelLarge,
            fontWeight = if (style == StigmaButtonStyle.Gold) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 圣痕分区标题：衬线字体标题 + 星芒徽记 + 右侧渐隐细金线。
 */
@Composable
fun StigmaSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingText: String? = null,
    showRule: Boolean = true,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "✦",
                color = StigmaPalette.StigmaGold,
                fontSize = 10.5.sp,
            )
            Text(
                text = title,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showRule) {
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .height(0.85.dp)
                            .background(StigmaBrushes.GoldRule),
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
            if (trailingText != null) {
                Text(
                    text = trailingText,
                    color = StigmaPalette.StarlightHighlight,
                    style = EraStigmaTypography.labelSmall,
                    maxLines = 1,
                )
            }
        }
        if (subtitle != null) {
            Text(
                text = subtitle,
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.bodySmall,
                modifier = Modifier.padding(top = 3.dp, start = 18.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 圣痕细金线分隔条。 */
@Composable
fun StigmaDivider(modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(0.7.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            StigmaPalette.DividerGold,
                            Color(0x28FFFFFF),
                            Color.Transparent,
                        ),
                    ),
                ),
    )
}

/** 圣痕轻量磨砂徽章标签。 */
@Composable
fun StigmaBadge(
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = StigmaPalette.StigmaGold,
    backgroundColor: Color = StigmaPalette.StigmaGoldSoft,
    onClick: (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickMod =
        if (onClick != null) {
            Modifier
                .stigmaPressScale(interactionSource = interactionSource, pressedScale = 0.94f)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                )
        } else {
            Modifier
        }
    Surface(
        modifier = modifier.then(clickMod),
        shape = StigmaShape.Pill,
        color = backgroundColor,
        border = BorderStroke(0.65.dp, accent.copy(alpha = 0.52f)),
    ) {
        Text(
            text = label,
            color = accent,
            style = EraStigmaTypography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * 圣痕通透磨砂分页标签（带顶部轻反光与底部柔光能量指示条）。
 */
@Composable
fun StigmaTabPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    count: Int? = null,
    accent: Color = StigmaPalette.StigmaGoldBright,
    height: Dp = 30.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (selected) {
            Brush.verticalGradient(
                listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0.08f)),
            )
        } else {
            Brush.verticalGradient(
                listOf(Color(0x661C1A33), Color(0x80100F21)),
            )
        }
    val borderBrush =
        if (selected) {
            Brush.linearGradient(listOf(accent.copy(alpha = 0.82f), accent.copy(alpha = 0.28f)))
        } else {
            StigmaBrushes.HairlineBorder
        }
    Box(
        modifier =
            modifier
                .height(height)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Chip,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (selected) 0.9.dp else 0.65.dp,
                    accentRim = if (selected) accent else Color.White,
                    showSpecularSheen = selected,
                )
                .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (selected) {
                Text(
                    text = "✦",
                    color = accent,
                    fontSize = 8.5.sp,
                )
            }
            Text(
                text = label,
                color = if (selected) accent else StigmaPalette.TextSecondary,
                style = EraStigmaTypography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null && count > 0) {
                Text(
                    text = "$count",
                    color = if (selected) StigmaPalette.TextOnGold else StigmaPalette.TextTertiary,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    modifier =
                        Modifier
                            .clip(StigmaShape.Pill)
                            .background(if (selected) accent else Color(0x2EFFFFFF))
                            .padding(horizontal = 5.dp, vertical = 0.5.dp),
                )
            }
        }
        if (selected) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(0.58f)
                        .height(2.dp)
                        .clip(StigmaShape.Pill)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Transparent, accent, Color.Transparent),
                            ),
                        ),
            )
        }
    }
}

/**
 * 圣痕星轨进度条（通透凹槽 + 柔和渐变 + 末端微光光点）。
 */
@Composable
fun StigmaProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 5.dp,
    startColor: Color = StigmaPalette.HonkaiViolet,
    endColor: Color = StigmaPalette.StigmaGoldBright,
    trackColor: Color = Color(0x26FFFFFF),
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(height)
                .clip(StigmaShape.Pill)
                .background(trackColor)
                .border(0.45.dp, Color(0x1CFFFFFF), StigmaShape.Pill),
    ) {
        if (clamped > 0f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val fillW = (size.width * clamped).coerceAtLeast(size.height)
                drawRect(
                    brush = Brush.horizontalGradient(listOf(startColor, endColor)),
                    size = Size(fillW, size.height),
                )
                // 进度条前沿星芒亮斑
                val tipX = fillW - size.height * 0.5f
                drawCircle(
                    color = Color.White.copy(alpha = 0.85f),
                    radius = size.height * 0.48f,
                    center = Offset(tipX.coerceAtLeast(size.height * 0.5f), size.height * 0.5f),
                )
            }
        }
    }
}

/**
 * 圣痕小尺寸磨砂操作胶囊：轻盈半透玻璃质感 + 按压缩放反馈。
 */
@Composable
fun StigmaActionChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color = StigmaPalette.StigmaGold,
    backgroundColor: Color = StigmaPalette.GlassSoft,
    height: Dp = 28.dp,
    shape: Shape = StigmaShape.Pill,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val chipBrush =
        Brush.verticalGradient(
            listOf(
                backgroundColor.copy(alpha = (backgroundColor.alpha * 1.15f).coerceAtMost(0.92f)),
                backgroundColor.copy(alpha = (backgroundColor.alpha * 0.85f).coerceAtLeast(0.35f)),
            ),
        )
    Box(
        modifier =
            modifier
                .height(height)
                .stigmaPressScale(interactionSource = interactionSource, pressedScale = 0.94f)
                .graphicsLayer { alpha = if (enabled) 1f else 0.42f }
                .stigmaFrostedGlass(
                    shape = shape,
                    backgroundBrush = chipBrush,
                    borderBrush =
                        Brush.linearGradient(
                            listOf(
                                accent.copy(alpha = if (enabled) 0.68f else 0.22f),
                                accent.copy(alpha = if (enabled) 0.28f else 0.12f),
                            ),
                        ),
                    borderWidth = 0.7.dp,
                    accentRim = accent,
                    showSpecularSheen = false,
                )
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = accent,
            style = EraStigmaTypography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 圣痕图标磨砂按钮（返回、设置、输入、关闭）。
 */
@Composable
fun StigmaIconChip(
    symbol: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color = StigmaPalette.StigmaGold,
    backgroundColor: Color = StigmaPalette.GlassSoft,
    active: Boolean = false,
    shape: Shape = StigmaShape.Chip,
    contentDescription: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val fillBrush =
        if (active) {
            Brush.verticalGradient(listOf(accent.copy(alpha = 0.30f), accent.copy(alpha = 0.14f)))
        } else {
            Brush.verticalGradient(listOf(backgroundColor, Color(0xA60E0D1E)))
        }
    val borderBrush =
        Brush.linearGradient(
            listOf(
                if (active) accent else accent.copy(alpha = 0.56f),
                if (active) accent.copy(alpha = 0.55f) else Color(0x22FFFFFF),
            ),
        )
    Box(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interactionSource, pressedScale = 0.92f)
                .stigmaFrostedGlass(
                    shape = shape,
                    backgroundBrush = fillBrush,
                    borderBrush = borderBrush,
                    borderWidth = 0.75.dp,
                    accentRim = accent,
                    showSpecularSheen = active,
                )
                .semantics {
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            color = accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
