@file:Suppress("FunctionNaming", "TooManyFunctions", "MagicNumber", "MatchingDeclarationName")

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 共享动画时钟：整张面板与全部技能卡片复用同一条 InfiniteTransition，保持低开销流畅帧率。 */
internal class CharaPanelAnimClock(
    val sweepState: State<Float>,
    val pulseState: State<Float>,
    val angleState: State<Float>,
)

private const val SWEEP_DURATION_MS = 4200
private const val PULSE_DURATION_MS = 1900
private const val ANGLE_DURATION_MS = 6400
private const val SWEEP_START = -0.5f
private const val SWEEP_END = 1.5f
private const val PULSE_MIN = 0.25f
private const val PULSE_MAX = 1.0f
private const val FULL_CIRCLE_DEG = 360f
private const val HALF_DIVISOR = 2f
private const val SHIELD_ARC_SWEEP = 72f
private const val SHIELD_ARC_STEP = 120f
private const val SHIELD_ARC_COUNT = 3
private const val HEAL_MOTE_COUNT = 4
private const val STAR_RAY_COUNT = 4
private const val STAR_DIAG_SCALE = 0.52f
private const val RING_INNER_SCALE = 0.64f
private const val REVERSE_SPIN_FACTOR = -0.60f
private const val PORTRAIT_CORNER_DP = 14
private const val PLACEHOLDER_RING_OUTER = 0.40f
private const val PLACEHOLDER_RING_INNER = 0.27f
private const val SWEEP_BAND_RATIO = 0.34f
private const val BORDER_STROKE_DP = 0.95f

private val PortraitPlaceholderBrush =
    Brush.verticalGradient(
        listOf(
            Color(0xCC211C3D),
            Color(0xD9121124),
            Color(0xEB0A0916),
        ),
    )

/**
 * 多段柔暗遮罩：保留角色面部与上半身原画亮度，
 * 在 0.56f 之下平稳过渡至深黑曜底，确保底部称号与履历文字清晰可读。
 */
private val PortraitBottomScrim =
    Brush.verticalGradient(
        0.0f to Color.Transparent,
        0.40f to Color(0x0A0A0916),
        0.56f to Color(0x750A0918),
        0.74f to Color(0xD6080814),
        1.0f to Color(0xF5060610),
    )

private val FrostedOverlayBadgeBg = Color(0x8A0E0D1E)

@Composable
internal fun rememberCharaPanelAnimClock(): CharaPanelAnimClock {
    val transition = rememberInfiniteTransition(label = "charaPanelClock")
    val sweep =
        transition.animateFloat(
            initialValue = SWEEP_START,
            targetValue = SWEEP_END,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = SWEEP_DURATION_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "charaSweep",
        )
    val pulse =
        transition.animateFloat(
            initialValue = PULSE_MIN,
            targetValue = PULSE_MAX,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = PULSE_DURATION_MS),
                    repeatMode = RepeatMode.Reverse,
                ),
            label = "charaPulse",
        )
    val angle =
        transition.animateFloat(
            initialValue = 0f,
            targetValue = FULL_CIRCLE_DEG,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = ANGLE_DURATION_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "charaAngle",
        )
    return remember(sweep, pulse, angle) { CharaPanelAnimClock(sweep, pulse, angle) }
}

/**
 * 技能卡片低干扰磨砂氛围动效层：
 * 将动态几何水印克制地收束至右下边角与极低透明背景光晕，杜绝遮挡右上角等级与「详情 ›」文字。
 */
@Composable
internal fun CharaSkillEffectCanvas(
    type: CharaSkillType,
    clock: CharaPanelAnimClock,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val pulse = clock.pulseState.value
        val sweep = clock.sweepState.value
        val angle = clock.angleState.value
        when (type) {
            CharaSkillType.ATTACK -> drawAttackCrimsonAura(type, pulse, sweep)
            CharaSkillType.DEFENSE -> drawDefenseCyanArc(type, pulse, angle)
            CharaSkillType.SUPPORT -> drawSupportGoldFiligree(type, pulse, sweep)
            CharaSkillType.HEAL -> drawHealEmeraldMotes(type, pulse, angle)
            CharaSkillType.SPECIAL -> drawSpecialVioletOrbit(type, pulse, angle)
        }
    }
}

private fun DrawScope.drawAttackCrimsonAura(
    type: CharaSkillType,
    pulse: Float,
    sweep: Float,
) {
    val origin = Offset(size.width * 0.94f, size.height * 0.86f)
    val maxRadius = size.minDimension * 0.88f
    drawCircle(
        brush =
            Brush.radialGradient(
                colors =
                    listOf(
                        type.glowSecondary.copy(alpha = 0.14f * pulse),
                        type.accent.copy(alpha = 0.05f * pulse),
                        Color.Transparent,
                    ),
                center = origin,
                radius = maxRadius,
            ),
        radius = maxRadius,
        center = origin,
    )
    val ringRadius = maxRadius * (0.34f + 0.44f * pulse)
    drawCircle(
        color = type.accent.copy(alpha = (1f - pulse) * 0.22f + 0.05f),
        radius = ringRadius,
        center = origin,
        style = Stroke(width = 0.9.dp.toPx()),
    )
    val slashX = size.width * sweep
    drawRect(
        brush =
            Brush.linearGradient(
                colors = listOf(Color.Transparent, type.accent.copy(alpha = 0.07f), Color.Transparent),
                start = Offset(slashX - size.width * 0.20f, 0f),
                end = Offset(slashX + size.width * 0.20f, size.height),
            ),
    )
}

private fun DrawScope.drawDefenseCyanArc(
    type: CharaSkillType,
    pulse: Float,
    angle: Float,
) {
    val center = Offset(size.width * 0.94f, size.height * 0.84f)
    val radius = size.minDimension * 0.44f
    val arcBoxSize = Size(radius * HALF_DIVISOR, radius * HALF_DIVISOR)
    val topLeft = Offset(center.x - radius, center.y - radius)
    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(type.accent.copy(alpha = 0.12f * pulse), Color.Transparent),
                center = center,
                radius = radius * 1.5f,
            ),
        radius = radius * 1.5f,
        center = center,
    )
    repeat(SHIELD_ARC_COUNT) { idx ->
        val startAngle = angle + idx * SHIELD_ARC_STEP
        drawArc(
            color = type.accent.copy(alpha = 0.16f + 0.10f * pulse),
            startAngle = startAngle,
            sweepAngle = SHIELD_ARC_SWEEP,
            useCenter = false,
            topLeft = topLeft,
            size = arcBoxSize,
            style = Stroke(width = 1.0.dp.toPx(), cap = StrokeCap.Round),
        )
    }
    drawCircle(
        color = type.glowSecondary.copy(alpha = 0.14f),
        radius = radius * RING_INNER_SCALE,
        center = center,
        style = Stroke(width = 0.7.dp.toPx()),
    )
}

private fun DrawScope.drawSupportGoldFiligree(
    type: CharaSkillType,
    pulse: Float,
    sweep: Float,
) {
    val starCenter = Offset(size.width * 0.94f, size.height * 0.84f)
    val arm = size.minDimension * (0.28f + 0.10f * pulse)
    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(type.glowSecondary.copy(alpha = 0.13f * pulse), Color.Transparent),
                center = starCenter,
                radius = arm * 2.1f,
            ),
        radius = arm * 2.1f,
        center = starCenter,
    )
    repeat(STAR_RAY_COUNT) { idx ->
        val rad = idx * (PI / STAR_RAY_COUNT)
        val scale = if (idx % 2 == 0) 1f else STAR_DIAG_SCALE
        val dx = (cos(rad) * arm * scale).toFloat()
        val dy = (sin(rad) * arm * scale).toFloat()
        drawLine(
            color = type.glowSecondary.copy(alpha = 0.16f + 0.12f * pulse),
            start = Offset(starCenter.x - dx, starCenter.y - dy),
            end = Offset(starCenter.x + dx, starCenter.y + dy),
            strokeWidth = 0.9.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
    val bandX = size.width * sweep
    drawRect(
        brush =
            Brush.linearGradient(
                colors = listOf(Color.Transparent, type.accent.copy(alpha = 0.06f), Color.Transparent),
                start = Offset(bandX - size.width * 0.25f, 0f),
                end = Offset(bandX + size.width * 0.25f, size.height),
            ),
    )
}

private fun DrawScope.drawHealEmeraldMotes(
    type: CharaSkillType,
    pulse: Float,
    angle: Float,
) {
    val breathCenter = Offset(size.width * 0.92f, size.height * 0.82f)
    val breathRadius = size.minDimension * (0.45f + 0.22f * pulse)
    drawCircle(
        brush =
            Brush.radialGradient(
                colors =
                    listOf(
                        type.accent.copy(alpha = 0.15f * pulse),
                        type.glowSecondary.copy(alpha = 0.05f * pulse),
                        Color.Transparent,
                    ),
                center = breathCenter,
                radius = breathRadius,
            ),
        radius = breathRadius,
        center = breathCenter,
    )
    val normProgress = (angle / FULL_CIRCLE_DEG).coerceIn(0f, 1f)
    repeat(HEAL_MOTE_COUNT) { idx ->
        val phase = (normProgress + idx * 0.25f) % 1f
        val x = size.width * (0.72f + idx * 0.065f)
        val y = size.height * (1f - phase)
        val alpha = sin(phase * PI).toFloat().coerceIn(0f, 1f) * 0.34f
        drawCircle(
            color = type.accent.copy(alpha = alpha),
            radius = 1.6.dp.toPx(),
            center = Offset(x, y),
        )
    }
}

private fun DrawScope.drawSpecialVioletOrbit(
    type: CharaSkillType,
    pulse: Float,
    angle: Float,
) {
    val center = Offset(size.width * 0.94f, size.height * 0.84f)
    val outerR = size.minDimension * 0.44f
    val dashOuter = PathEffect.dashPathEffect(floatArrayOf(10f, 6f, 2.5f, 6f), 0f)
    val dashInner = PathEffect.dashPathEffect(floatArrayOf(5f, 7f), 0f)
    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(type.glowSecondary.copy(alpha = 0.14f * pulse), Color.Transparent),
                center = center,
                radius = outerR * 1.8f,
            ),
        radius = outerR * 1.8f,
        center = center,
    )
    rotate(degrees = angle, pivot = center) {
        drawCircle(
            color = type.accent.copy(alpha = 0.24f),
            radius = outerR,
            center = center,
            style = Stroke(width = 0.9.dp.toPx(), pathEffect = dashOuter),
        )
    }
    rotate(degrees = angle * REVERSE_SPIN_FACTOR, pivot = center) {
        drawCircle(
            color = StigmaPalette.StigmaGold.copy(alpha = 0.18f * pulse),
            radius = outerR * RING_INNER_SCALE,
            center = center,
            style = Stroke(width = 0.75.dp.toPx(), pathEffect = dashInner),
        )
    }
}

/**
 * 角色立绘展示卡（星铁风通透磨砂展柜）：
 * - 优先渲染高清立绘，缺失时回落 `PortraitPlaceholderArt` 磨砂星环占位；
 * - 柔顺底部渐变托底 + 流动香槟金细棱描边 + 通透悬浮星级/身份胶囊。
 */
@Composable
@Suppress("LongParameterList")
internal fun CharaPortraitShowcase(
    profile: CharaProfileSnapshot,
    portrait: Bitmap?,
    clock: CharaPanelAnimClock,
    canSwitchToThis: Boolean,
    onSwitchToThis: () -> Unit,
    compactHeight: Dp? = null,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(PORTRAIT_CORNER_DP.dp)
    val sizeMod = if (compactHeight != null) modifier.fillMaxWidth().height(compactHeight) else modifier.fillMaxSize()

    Box(modifier = sizeMod.clip(shape).background(PortraitPlaceholderBrush)) {
        if (portrait != null) {
            Image(
                bitmap = portrait.asImageBitmap(),
                contentDescription = profile.displayName,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            PortraitPlaceholderArt(
                initialChar = profile.callName.firstOrNull()?.toString() ?: "✦",
                clock = clock,
            )
        }
        Box(modifier = Modifier.fillMaxSize().background(PortraitBottomScrim))
        RarityFlowBorderOverlay(clock = clock, cornerDp = PORTRAIT_CORNER_DP.dp)
        PortraitTopBadges(
            profile = profile,
            clock = clock,
            modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(9.dp),
        )
        PortraitBottomMeta(
            profile = profile,
            canSwitchToThis = canSwitchToThis,
            onSwitchToThis = onSwitchToThis,
            showProfileMeta = compactHeight == null,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
        )
    }
}

@Composable
private fun PortraitTopBadges(
    profile: CharaProfileSnapshot,
    clock: CharaPanelAnimClock,
    modifier: Modifier = Modifier,
) {
    val identityLabel =
        when {
            profile.isPlayer -> "✦ 自机"
            profile.isCurrentTarget -> "◈ 焦距"
            profile.isCompanion -> "🤝 同行"
            else -> "同室"
        }
    val identityAccent =
        when {
            profile.isPlayer -> StigmaPalette.StigmaGoldBright
            profile.isCompanion -> StigmaPalette.Emerald
            profile.isCurrentTarget -> StigmaPalette.StarlightHighlight
            else -> StigmaPalette.TextSecondary
        }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val stars = profile.rarityStars
        if (stars != null) {
            RarityStarPill(stars = stars, clock = clock)
        } else {
            Spacer(modifier = Modifier.size(1.dp))
        }
        StigmaBadge(label = identityLabel, accent = identityAccent, backgroundColor = FrostedOverlayBadgeBg)
    }
}

@Composable
private fun PortraitBottomMeta(
    profile: CharaProfileSnapshot,
    canSwitchToThis: Boolean,
    onSwitchToThis: () -> Unit,
    showProfileMeta: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        profile.title?.takeIf { it.isNotBlank() }?.let { titleText ->
            Text(
                text = titleText,
                color = StigmaPalette.StigmaGoldBright,
                style = EraStigmaTypography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = profile.displayName,
            color = StigmaPalette.TextPrimary,
            style = EraStigmaTypography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        profile.subtitleTag?.let { sub ->
            Text(
                text = sub,
                color = StigmaPalette.TextSecondary,
                style = EraStigmaTypography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showProfileMeta) {
            PortraitProfileMetaBlock(profile = profile)
        }
        if (!profile.isPlayer) {
            Spacer(modifier = Modifier.height(3.dp))
            val switchEnabled = canSwitchToThis && !profile.isCurrentTarget
            val btnLabel =
                when {
                    profile.isCurrentTarget -> "✦ 当前操作对象"
                    canSwitchToThis -> "✦ 切换角色"
                    else -> "当前不可切换"
                }
            val btnStyle = if (switchEnabled) StigmaButtonStyle.Gold else StigmaButtonStyle.Glass
            StigmaButton(
                label = btnLabel,
                onClick = onSwitchToThis,
                modifier = Modifier.fillMaxWidth().height(32.dp),
                style = btnStyle,
                enabled = switchEnabled,
                compact = true,
                shape = StigmaShape.Chip,
                contentDescription = "切换当前焦距角色",
            )
        }
    }
}

@Composable
private fun PortraitProfileMetaBlock(profile: CharaProfileSnapshot) {
    val hasAnyMeta =
        !profile.battle.isNullOrBlank() ||
            !profile.work.isNullOrBlank() ||
            !profile.clothesSummary.isNullOrBlank()
    if (!hasAnyMeta) return
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
        profile.battle?.takeIf { it.isNotBlank() }?.let { rating ->
            PortraitMetaLine(label = "战斗评级", value = rating, valueColor = StigmaPalette.StigmaGoldBright)
        }
        profile.work?.takeIf { it.isNotBlank() }?.let { work ->
            PortraitMetaLine(label = "身份履历", value = work)
        }
        profile.clothesSummary?.takeIf { it.isNotBlank() }?.let { clothes ->
            PortraitMetaLine(label = "当前着装", value = clothes)
        }
    }
}

@Composable
private fun PortraitMetaLine(
    label: String,
    value: String,
    valueColor: Color = StigmaPalette.TextPrimary,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = StigmaPalette.TextTertiary,
            fontSize = 10.sp,
            maxLines = 1,
        )
        Text(
            text = value,
            color = valueColor,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 无立绘降级名片头：采用通透磨砂玻璃卡片承载身份摘要与切换角色操作。
 */
@Composable
internal fun CharaCompactIdentityHeader(
    profile: CharaProfileSnapshot,
    canSwitchToThis: Boolean,
    onSwitchToThis: () -> Unit,
    modifier: Modifier = Modifier,
) {
    StigmaGlassPanel(
        modifier = modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.FrostedFloat,
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CompactIdentityMetaColumn(profile = profile, modifier = Modifier.weight(1f))
            if (!profile.isPlayer) {
                CompactSwitchCharacterChip(
                    isCurrentTarget = profile.isCurrentTarget,
                    canSwitch = canSwitchToThis,
                    onClick = onSwitchToThis,
                )
            }
        }
    }
}

@Composable
private fun CompactIdentityMetaColumn(
    profile: CharaProfileSnapshot,
    modifier: Modifier = Modifier,
) {
    val (identityLabel, identityAccent) =
        when {
            profile.isPlayer -> "✦ 自机" to StigmaPalette.StigmaGoldBright
            profile.isCurrentTarget -> "◈ 焦距" to StigmaPalette.StarlightHighlight
            profile.isCompanion -> "🤝 同行" to StigmaPalette.Emerald
            else -> "同室" to StigmaPalette.TextSecondary
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = profile.displayName,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            StigmaBadge(label = identityLabel, accent = identityAccent, backgroundColor = FrostedOverlayBadgeBg)
        }
        val metaLine =
            listOfNotNull(
                profile.title?.takeIf { it.isNotBlank() },
                profile.subtitleTag?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
        if (metaLine.isNotEmpty()) {
            Text(
                text = metaLine,
                color = StigmaPalette.TextSecondary,
                style = EraStigmaTypography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CompactSwitchCharacterChip(
    isCurrentTarget: Boolean,
    canSwitch: Boolean,
    onClick: () -> Unit,
) {
    val enabled = canSwitch && !isCurrentTarget
    val label =
        when {
            isCurrentTarget -> "当前对象"
            canSwitch -> "切换角色"
            else -> "不可切换"
        }
    StigmaActionChip(
        label = label,
        onClick = onClick,
        enabled = enabled,
        accent = if (enabled) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
        backgroundColor = if (enabled) StigmaPalette.StigmaGoldSoft else StigmaPalette.GlassSoft,
        height = 28.dp,
        shape = StigmaShape.Chip,
    )
}

@Composable
private fun PortraitPlaceholderArt(
    initialChar: String,
    clock: CharaPanelAnimClock,
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width / HALF_DIVISOR, size.height * 0.42f)
            val outerR = size.minDimension * PLACEHOLDER_RING_OUTER
            val innerR = size.minDimension * PLACEHOLDER_RING_INNER
            val angle = clock.angleState.value
            val pulse = clock.pulseState.value
            val dash = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(StigmaPalette.HonkaiViolet.copy(alpha = 0.22f * pulse), Color.Transparent),
                        center = c,
                        radius = outerR * 1.45f,
                    ),
                radius = outerR * 1.45f,
                center = c,
            )
            rotate(degrees = angle, pivot = c) {
                drawCircle(
                    color = StigmaPalette.StigmaGold.copy(alpha = 0.34f),
                    radius = outerR,
                    center = c,
                    style = Stroke(width = 1.0.dp.toPx(), pathEffect = dash),
                )
            }
            rotate(degrees = angle * REVERSE_SPIN_FACTOR, pivot = c) {
                drawCircle(
                    color = StigmaPalette.StarlightHighlight.copy(alpha = 0.26f),
                    radius = innerR,
                    center = c,
                    style = Stroke(width = 0.8.dp.toPx()),
                )
            }
        }
        Text(
            text = initialChar,
            color = StigmaPalette.StigmaGoldBright.copy(alpha = 0.84f),
            fontSize = 62.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 32.dp),
        )
    }
}

@Composable
private fun RarityFlowBorderOverlay(
    clock: CharaPanelAnimClock,
    cornerDp: Dp,
) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val sweep = clock.sweepState.value
        val pulse = clock.pulseState.value
        val band = size.width * SWEEP_BAND_RATIO
        val cx = size.width * sweep
        val borderBrush =
            Brush.linearGradient(
                colors =
                    listOf(
                        Color(0x4DFFFFFF),
                        StigmaPalette.StigmaGoldBright.copy(alpha = 0.82f),
                        StigmaPalette.StarlightHighlight.copy(alpha = 0.48f * pulse),
                        Color(0x28FFFFFF),
                    ),
                start = Offset(cx - band, 0f),
                end = Offset(cx + band, size.height),
            )
        val radiusPx = cornerDp.toPx()
        val strokePx = BORDER_STROKE_DP.dp.toPx()
        drawRoundRect(
            brush = borderBrush,
            topLeft = Offset(strokePx / HALF_DIVISOR, strokePx / HALF_DIVISOR),
            size = Size(size.width - strokePx, size.height - strokePx),
            cornerRadius = CornerRadius(radiusPx, radiusPx),
            style = Stroke(width = strokePx),
        )
    }
}

@Composable
private fun RarityStarPill(
    stars: Int,
    clock: CharaPanelAnimClock,
) {
    val safeStars = stars.coerceIn(1, 7)
    val starText = "★".repeat(safeStars)
    val pulse = clock.pulseState.value
    Box(
        modifier =
            Modifier
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush =
                        Brush.verticalGradient(listOf(FrostedOverlayBadgeBg, Color(0xA6080814))),
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(
                                StigmaPalette.StigmaGoldBright.copy(alpha = 0.45f + 0.30f * pulse),
                                Color(0x38FFFFFF),
                            ),
                        ),
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                    showSpecularSheen = false,
                )
                .stigmaShimmerSweep(
                    enabled = true,
                    durationMillis = SWEEP_DURATION_MS,
                    highlightColor = StigmaPalette.StigmaGoldBright,
                )
                .padding(horizontal = 8.dp, vertical = 2.5.dp),
    ) {
        Text(
            text = starText,
            color = StigmaPalette.StigmaGoldBright,
            fontSize = 9.5.sp,
            letterSpacing = 0.8.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}
