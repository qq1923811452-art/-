@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "LongParameterList",
    "CyclomaticComplexMethod",
    "UnusedParameter",
)

package com.mistbell.tavern.v3.feature.era.ocg

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader
import com.mistbell.tavern.v3.feature.era.duel.drawHsrStarlight
import com.mistbell.tavern.v3.feature.era.duel.ocgCardSuperRes
import com.mistbell.tavern.v3.feature.era.ui.EraClothingState
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.PortraitActionType
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.resolvePortraitHitZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** 扫描 `hd_portraits/<charaNo>/` 下可用的 `差分N.*` 列表。 */
@Composable
internal fun rememberAvailableDiffIndices(
    gameDir: String?,
    charaNo: Int,
): State<List<Int>> =
    produceState(initialValue = listOf(0), gameDir, charaNo) {
        if (gameDir.isNullOrBlank() || charaNo <= 0) {
            value = listOf(0)
            return@produceState
        }
        value =
            withContext(Dispatchers.IO) {
                val found = sortedSetOf(0)
                val dir = File(gameDir, "hd_portraits/$charaNo")
                if (dir.isDirectory) {
                    val diffRegex = Regex("""^(?:差分\s*|alt|variant)?(\d+)$""", RegexOption.IGNORE_CASE)
                    dir.listFiles().orEmpty().forEach { f ->
                        val stem = if (f.isDirectory) f.name else f.nameWithoutExtension
                        diffRegex.matchEntire(stem.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { num ->
                            if (num in 1..20) found += num
                        }
                    }
                }
                found.toList()
            }
    }

/** eraOCG2 专用超清立绘差分加载器（1280px + 自动 2× 超分）。 */
@Composable
internal fun rememberOcgScenePortrait(
    gameDir: String?,
    charaName: String,
    charaNo: Int,
    artId: Int,
    altArt: Int,
    diffIndex: Int,
    intimate: Boolean,
    clothingState: EraClothingState,
    expression: EraExpression,
    refreshSeq: Int = 0,
): State<Bitmap?> {
    val context = LocalContext.current
    return produceState<Bitmap?>(
        initialValue = null,
        gameDir,
        charaName,
        charaNo,
        artId,
        altArt,
        diffIndex,
        intimate,
        clothingState,
        expression,
        refreshSeq,
    ) {
        val pack = if (diffIndex >= 1) "ALT:$diffIndex" else null
        val targetId = if (charaNo > 0) charaNo else artId
        val loaded =
            withContext(Dispatchers.IO) {
                var bmp: Bitmap? = null
                if (!gameDir.isNullOrBlank() && (charaNo > 0 || charaName.isNotBlank())) {
                    val hasHdOrCsv =
                        EraSpriteStore.hasStandingPortraitAssets(
                            gameDir = gameDir,
                            rawName = charaName,
                            charaNoHint = charaNo.takeIf { it > 0 },
                        )
                    if (hasHdOrCsv || diffIndex >= 1) {
                        bmp =
                            EraSpriteStore.loadPortrait(
                                gameDir = gameDir,
                                name = charaName,
                                charaNoHint = charaNo.takeIf { it > 0 },
                                heightPx = 1280,
                                intimate = intimate,
                                clothingTag = clothingState.spriteTag,
                                preferredMoods = expression.keywords,
                                portraitPack = pack,
                            )?.bitmap
                    }
                }
                if (bmp == null && targetId > 0) {
                    val effectiveAlt =
                        when {
                            diffIndex >= 1 -> diffIndex + 1
                            altArt >= 2 -> altArt
                            else -> 0
                        }
                    bmp =
                        EraDuelCardArtLoader.loadOcgStagePortraitDuelFirst(
                            context = context,
                            gameDir = gameDir,
                            charaNo = targetId,
                            altArt = effectiveAlt,
                            maxDim = 1280,
                        )?.bitmap
                }
                bmp
            }
        value = loaded
    }
}

/**
 * 纯净赏析级立绘差分舞台：
 * - **零文字遮挡立绘**：彻底移除盖在角色脸/胸上的文字胶囊；
 * - **全画幅隐形部位直触**：轻触立绘任意部位直接触发对应区域识别 + 指尖星芒波纹反馈；
 * - **可选极简光点**：开启 `showBodyHotspots` 时仅显示 10dp 极细半透明四芒星光点（无任何文字框）；
 * - **智能满框适配 + GPU 实时超分**：方形卡图自动满框铺满消黑边，竖版全身立绘保持完整不裁切，挂载 Adreno 750 CAS 超分。
 */
@Composable
internal fun EraOcgPortraitStage(
    bitmap: Bitmap?,
    charaName: String,
    expression: EraExpression,
    actionType: PortraitActionType,
    actionSeq: Int,
    accentColor: Color = StigmaPalette.RoseAccent,
    showBodyHotspots: Boolean = false,
    selectedBodyPart: OcgTouchBodyPart? = null,
    heartbeatIntensity: Float = 0f,
    superResEnabled: Boolean = EraDuelCardArtLoader.superResEnabled,
    onTapBodyPart: ((OcgTouchBodyPart) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val infinite = rememberInfiniteTransition(label = "ocgPortraitBreath")
    val breathPhase by
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "breath",
        )
    val hotspotPulse by
        infinite.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Reverse),
            label = "hotspotPulse",
        )

    val shakeX = remember { Animatable(0f) }
    val bounceY = remember { Animatable(0f) }
    val popScale = remember { Animatable(1f) }
    var lastRippleUv by remember { mutableStateOf<Offset?>(null) }
    var rippleSeq by remember { mutableIntStateOf(0) }
    val rippleProgress = remember { Animatable(1f) }

    LaunchedEffect(actionSeq) {
        if (actionSeq <= 0 || actionType == PortraitActionType.NONE) return@LaunchedEffect
        when (actionType) {
            PortraitActionType.SHIVER_TREMBLE -> {
                repeat(4) { i ->
                    val s = if (i % 2 == 0) 1f else -1f
                    shakeX.animateTo(s * 7f * (1f - i * 0.18f), tween(42))
                }
                shakeX.animateTo(0f, tween(70))
            }
            PortraitActionType.STARTLE_JUMP -> {
                bounceY.animateTo(-12f, tween(85, easing = FastOutSlowInEasing))
                bounceY.animateTo(0f, tween(170, easing = FastOutSlowInEasing))
            }
            PortraitActionType.SEDUCTIVE_LEAN -> {
                popScale.animateTo(1.04f, tween(160, easing = FastOutSlowInEasing))
                popScale.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
            }
            PortraitActionType.HAPPY_HOP -> {
                bounceY.animateTo(-9f, tween(100))
                bounceY.animateTo(0f, tween(140))
            }
            PortraitActionType.SHY_FIDGET,
            PortraitActionType.PROUD_SWAY,
            -> {
                shakeX.animateTo(-4.5f, tween(90))
                shakeX.animateTo(4.5f, tween(110))
                shakeX.animateTo(0f, tween(100))
            }
            PortraitActionType.NOD_BOW,
            PortraitActionType.DOZE_RELAX,
            -> {
                bounceY.animateTo(6f, tween(120))
                bounceY.animateTo(0f, tween(160))
            }
            PortraitActionType.NONE -> Unit
        }
    }

    LaunchedEffect(rippleSeq) {
        if (rippleSeq <= 0) return@LaunchedEffect
        rippleProgress.snapTo(0f)
        rippleProgress.animateTo(1f, tween(440, easing = FastOutSlowInEasing))
    }

    BoxWithConstraints(
        modifier =
            modifier
                .pointerInput(onTapBodyPart) {
                    if (onTapBodyPart == null) return@pointerInput
                    detectTapGestures { pos ->
                        val uvX = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val uvY = (pos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val hit = resolvePortraitHitZone(uvX, uvY)
                        lastRippleUv = Offset(uvX, uvY)
                        rippleSeq++
                        onTapBodyPart(OcgTouchBodyPart.fromHitZone(hit))
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        // 背景柔和氛围光晕
        Canvas(modifier = Modifier.fillMaxSize()) {
            val glowAlpha = (0.14f + 0.16f * heartbeatIntensity + 0.05f * breathPhase).coerceIn(0.1f, 0.42f)
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = glowAlpha), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.48f),
                        radius = size.minDimension * 0.65f,
                    ),
                radius = size.minDimension * 0.65f,
                center = Offset(size.width * 0.5f, size.height * 0.48f),
            )
        }

        // 立绘本体（零文字遮挡 + GPU 实时超分 + 方形卡图智能满框消除黑边）
        val breathScale = 1f + breathPhase * 0.010f
        val breathShiftY = -breathPhase * 2.5f
        Crossfade(
            targetState = bitmap,
            animationSpec = tween(240),
            label = "ocgPortraitCrossfade",
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val s = breathScale * popScale.value
                        scaleX = s
                        scaleY = s
                        translationX = shakeX.value
                        translationY = breathShiftY + bounceY.value
                    },
        ) { currentBmp ->
            if (currentBmp != null && !currentBmp.isRecycled) {
                // 方形/近方形卡图（如 DUEL 插画）走 Crop 满框呈现彻底消除左右黑边；细长竖版全身立绘走 Fit 保留全身
                val isSquareIllustration = currentBmp.width >= currentBmp.height * 0.80f
                Image(
                    bitmap = currentBmp.asImageBitmap(),
                    contentDescription = charaName,
                    contentScale = if (isSquareIllustration) ContentScale.Crop else ContentScale.Fit,
                    alignment = if (isSquareIllustration) Alignment.TopCenter else Alignment.BottomCenter,
                    filterQuality = FilterQuality.High,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.74f, vibrance = 0.07f),
                )
            } else {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Surface(
                        shape = StigmaShape.Card,
                        color = StigmaPalette.GlassSoft,
                        border = BorderStroke(0.8.dp, accentColor.copy(alpha = 0.5f)),
                    ) {
                        Text(
                            text = charaName.take(6).ifEmpty { "立绘加载中…" },
                            color = StigmaPalette.TextSecondary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }

        // 轻触指尖瞬间星芒波纹（0.44秒自动消散，绝不留字）
        val rippleUv = lastRippleUv
        if (rippleUv != null && rippleProgress.value < 0.99f) {
            val rp = rippleProgress.value
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(rippleUv.x * size.width, rippleUv.y * size.height)
                val maxR = 40.dp.toPx()
                drawCircle(
                    color = accentColor.copy(alpha = (1f - rp) * 0.78f),
                    radius = 7.dp.toPx() + rp * maxR,
                    center = center,
                    style = Stroke(width = (2.2f * (1f - rp) + 0.6f).dp.toPx()),
                )
                drawHsrStarlight(
                    center = center,
                    radius = (10f + rp * 16f) * density.density,
                    color = StigmaPalette.StigmaGoldBright,
                    alpha = (1f - rp) * 0.92f,
                    withHalo = true,
                )
            }
        }

        // 可选极简光点模式（默认关闭；开启时也只画 10dp 极细星芒点，零文字框，绝不挡脸）
        if (showBodyHotspots && onTapBodyPart != null) {
            val halfPx = with(density) { 12.dp.toPx() }
            OcgTouchBodyPart.entries.forEach { part ->
                val isSelected = selectedBodyPart == part
                val dotX = (part.anchorX * boxW - halfPx).roundToInt()
                val dotY = (part.anchorY * boxH - halfPx).roundToInt()
                val pinColor = if (isSelected) StigmaPalette.StigmaGoldBright else accentColor
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset(dotX, dotY) }
                            .size(24.dp)
                            .clip(CircleShape)
                            .clickable {
                                lastRippleUv = Offset(part.anchorX, part.anchorY)
                                rippleSeq++
                                onTapBodyPart(part)
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val c = Offset(size.width * 0.5f, size.height * 0.5f)
                        val alpha = if (isSelected) 0.95f else 0.35f + 0.35f * hotspotPulse
                        drawCircle(
                            color = pinColor.copy(alpha = alpha * 0.55f),
                            radius = if (isSelected) 8.dp.toPx() else 5.5.dp.toPx(),
                            center = c,
                            style = Stroke(width = 1.dp.toPx()),
                        )
                        drawHsrStarlight(
                            center = c,
                            radius = if (isSelected) 6.dp.toPx() else 4.dp.toPx(),
                            color = pinColor,
                            alpha = alpha,
                            withHalo = isSelected,
                        )
                    }
                }
            }
        }
    }
}
