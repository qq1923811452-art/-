@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "NestedBlockDepth",
    "ReturnCount",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.LruCache
import androidx.annotation.RequiresApi
import androidx.compose.animation.Crossfade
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.mistbell.tavern.v3.feature.character.CharacterArtMemory
import com.mistbell.tavern.v3.feature.character.applyExifOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Reserved body-motion triggers for Phase 2/3 wardrobe & AI expression hooks. */
enum class ChatPortraitAction {
    NONE,
    HAPPY_HOP,
    SHY_FIDGET,
    STARTLE_JUMP,
    NOD_BOW,
}

/**
 * Unified stage model for a chat character portrait.
 *
 * Phase 1 uses [portraitFileName] directly; Phase 2/3 can drive outfits, layered face overlays,
 * [blushLevel], [wardrobeWaveSeq], [intimateBreath] and [action] without changing the renderer.
 */
data class ChatPortraitStageState(
    val characterName: String,
    val portraitFileName: String?,
    val faceOverlayFileName: String? = null,
    val faceOverlayOffsetX: Float = 0f,
    val faceOverlayOffsetY: Float = 0f,
    val blushLevel: Float = 0f,
    val intimateBreath: Boolean = false,
    val wardrobeWaveSeq: Int = 0,
    val actionSeq: Int = 0,
    val action: ChatPortraitAction = ChatPortraitAction.NONE,
)

internal enum class ChatPortraitZone {
    HEAD,
    CHEEK,
    BUST,
    HANDS,
    SKIRT,
}

internal data class DecodedStagePortrait(
    val cacheKey: String,
    val bitmap: Bitmap,
    val hasAlphaBackdrop: Boolean,
)

private data class StageTapParticle(
    val id: Int,
    val startUv: Offset,
    val vx: Float,
    val vy: Float,
    val scale: Float,
    val zone: ChatPortraitZone,
    val phaseOffset: Float,
)

internal object ChatStagePortraitCache {
    private val cache =
        object : LruCache<String, DecodedStagePortrait>(STAGE_CACHE_MAX_BYTES) {
            override fun sizeOf(
                key: String,
                value: DecodedStagePortrait,
            ): Int = value.bitmap.byteCount.coerceAtLeast(1)
        }

    fun get(key: String): DecodedStagePortrait? = cache.get(key)?.takeUnless { it.bitmap.isRecycled }

    fun put(
        key: String,
        value: DecodedStagePortrait,
    ) {
        cache.put(key, value)
    }

    fun clear() {
        cache.evictAll()
    }
}

/**
 * Full-screen character standing stage adapted from the Era AGSL renderer.
 *
 * Transparent cutouts get margin trimming, bottom-aligned standing layout above the navigation
 * bar, rim light, feathering, Live2D-style breathing and zone-aware tap/head-pat feedback.
 */
@Composable
internal fun ChatPortraitStage(
    state: ChatPortraitStageState,
    stageOffsetXDp: Dp,
    animate: Boolean,
    touchEnabled: Boolean,
    modifier: Modifier = Modifier,
    ambient: Color = DEFAULT_STAGE_AMBIENT,
    onZoneInteract: ((ChatPortraitZone) -> Unit)? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val navBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }

    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .clipToBounds(),
    ) {
        val maxDimPx =
            remember(maxWidth, maxHeight, density) {
                val longestPx = max(with(density) { maxWidth.toPx() }, with(density) { maxHeight.toPx() })
                longestPx.roundToInt().coerceIn(MIN_DECODE_DIM_PX, MAX_DECODE_DIM_PX)
            }
        val decoded by produceState<DecodedStagePortrait?>(
            initialValue = null,
            key1 = state.portraitFileName,
            key2 = state.faceOverlayFileName,
            key3 = maxDimPx,
        ) {
            value = loadStagePortrait(context.filesDir, state, maxDimPx)
        }

        Crossfade(
            targetState = decoded,
            animationSpec = tween(durationMillis = CROSSFADE_DURATION_MS),
            label = "chatStagePortraitCrossfade",
            modifier = Modifier.fillMaxSize(),
        ) { portrait ->
            if (portrait != null && !portrait.bitmap.isRecycled) {
                val isLandscape = maxWidth > maxHeight
                val imgAspect = portrait.bitmap.width.toFloat() / portrait.bitmap.height.coerceAtLeast(1)
                val placement =
                    computeStagePlacement(
                        boxWidth = maxWidth,
                        boxHeight = maxHeight,
                        navBottomInset = navBottomDp,
                        imageAspect = imgAspect,
                        hasAlphaBackdrop = portrait.hasAlphaBackdrop,
                        isLandscape = isLandscape,
                        requestedOffsetX = stageOffsetXDp,
                    )
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(bottom = placement.bottomPadding),
                    contentAlignment = placement.alignment,
                ) {
                    StagePortraitCanvas(
                        bitmap = portrait.bitmap,
                        hasAlphaBackdrop = portrait.hasAlphaBackdrop,
                        renderWidthDp = placement.width,
                        renderHeightDp = placement.height,
                        stageOffsetXDp = placement.offsetX,
                        state = state,
                        ambient = ambient,
                        animate = animate,
                        touchEnabled = touchEnabled,
                        onZoneInteract = onZoneInteract,
                    )
                }
            }
        }
    }
}

private data class StagePlacement(
    val width: Dp,
    val height: Dp,
    val alignment: Alignment,
    val offsetX: Dp,
    val bottomPadding: Dp,
)

private fun computeStagePlacement(
    boxWidth: Dp,
    boxHeight: Dp,
    navBottomInset: Dp,
    imageAspect: Float,
    hasAlphaBackdrop: Boolean,
    isLandscape: Boolean,
    requestedOffsetX: Dp,
): StagePlacement {
    if (hasAlphaBackdrop) {
        val usableHeight = (boxHeight - navBottomInset).coerceAtLeast(1.dp)
        val heightFraction = if (isLandscape) LANDSCAPE_STANDING_HEIGHT else PORTRAIT_STANDING_HEIGHT
        val baseHeight = usableHeight * heightFraction
        val maxAllowedWidth = boxWidth * STANDING_MAX_WIDTH_FRACTION
        val computedWidth = baseHeight * imageAspect
        val (width, height) =
            if (computedWidth > maxAllowedWidth) {
                maxAllowedWidth to (maxAllowedWidth / imageAspect)
            } else {
                computedWidth to baseHeight
            }
        return StagePlacement(
            width = width,
            height = height,
            alignment = Alignment.BottomCenter,
            offsetX = requestedOffsetX,
            bottomPadding = navBottomInset,
        )
    }

    val boxAspect = boxWidth.value.coerceAtLeast(1f) / boxHeight.value.coerceAtLeast(1f)
    val overscan = FULL_BLEED_OVERSCAN
    val (width, height) =
        if (imageAspect > boxAspect) {
            (boxHeight * imageAspect * overscan) to (boxHeight * overscan)
        } else {
            (boxWidth * overscan) to (boxWidth / imageAspect * overscan)
        }
    val horizontalSlack = ((width - boxWidth) / 2f).coerceAtLeast(0.dp)
    val clampedOffset = requestedOffsetX.coerceIn(-horizontalSlack, horizontalSlack)
    return StagePlacement(
        width = width,
        height = height,
        alignment = BiasAlignment(horizontalBias = 0f, verticalBias = FULL_BLEED_VERTICAL_BIAS),
        offsetX = clampedOffset,
        bottomPadding = 0.dp,
    )
}

@Composable
private fun StagePortraitCanvas(
    bitmap: Bitmap,
    hasAlphaBackdrop: Boolean,
    renderWidthDp: Dp,
    renderHeightDp: Dp,
    stageOffsetXDp: Dp,
    state: ChatPortraitStageState,
    ambient: Color,
    animate: Boolean,
    touchEnabled: Boolean,
    onZoneInteract: ((ChatPortraitZone) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentBitmap by rememberUpdatedState(bitmap)
    val currentBaseBlush by rememberUpdatedState(state.blushLevel.coerceIn(0f, 1f))
    val currentOnZoneInteract by rememberUpdatedState(onZoneInteract)

    val timeState =
        if (!animate) {
            remember { mutableStateOf(0f) }
        } else {
            val infinite = rememberInfiniteTransition(label = "chatLive2dClock")
            infinite.animateFloat(
                initialValue = 0f,
                targetValue = (20.0 * PI).toFloat(),
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = CLOCK_CYCLE_MS, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                label = "chatStageTime",
            )
        }

    val animatedOffsetXDp by animateFloatAsState(
        targetValue = stageOffsetXDp.value,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessLow),
        label = "chatStageWalkX",
    )

    val tapWave = remember { Animatable(0f) }
    val blushAnim = remember { Animatable(state.blushLevel.coerceIn(0f, 1f)) }
    val wardrobeWave = remember { Animatable(0f) }
    val springScaleY = remember { Animatable(1f) }
    val springTiltZ = remember { Animatable(0f) }
    val actionJumpY = remember { Animatable(0f) }

    var lastTapUv by remember { mutableStateOf(Offset(0.5f, 0.4f)) }
    var lastHitZone by remember { mutableStateOf(ChatPortraitZone.HEAD) }
    var particleSeq by remember { mutableIntStateOf(0) }
    val particles = remember { mutableStateListOf<StageTapParticle>() }
    var reactionJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(state.blushLevel) {
        blushAnim.animateTo(state.blushLevel.coerceIn(0f, 1f), tween(BLUSH_ANIM_MS))
    }

    LaunchedEffect(state.wardrobeWaveSeq) {
        if (!animate || state.wardrobeWaveSeq == 0) return@LaunchedEffect
        wardrobeWave.snapTo(0.001f)
        wardrobeWave.animateTo(1f, tween(durationMillis = WARDROBE_WAVE_MS, easing = FastOutSlowInEasing))
        wardrobeWave.snapTo(0f)
    }

    LaunchedEffect(state.actionSeq) {
        if (!animate || state.actionSeq == 0 || state.action == ChatPortraitAction.NONE) return@LaunchedEffect
        playPortraitAction(state.action, springScaleY, springTiltZ, actionJumpY, blushAnim, state.blushLevel)
    }

    val holder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val targetHeightPx = with(density) { renderHeightDp.toPx() }.coerceAtLeast(1f)
            val scale = (targetHeightPx / bitmap.height.coerceAtLeast(1)).coerceAtLeast(1f)
            val sharpness = ((scale - 1f) * 0.14f + 0.24f).coerceIn(0.24f, 0.50f)
            rememberChatPortraitShader(
                bitmap = bitmap,
                ambient = ambient,
                sharpness = sharpness,
                intimateBreath = state.intimateBreath,
                fullBleed = !hasAlphaBackdrop,
            )
        } else {
            null
        }

    fun triggerZoneReaction(
        uvX: Float,
        uvY: Float,
        zone: ChatPortraitZone,
    ) {
        currentOnZoneInteract?.invoke(zone)
        lastTapUv = Offset(uvX, uvY)
        lastHitZone = zone
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        particles.clear()
        val count = if (zone == ChatPortraitZone.CHEEK || zone == ChatPortraitZone.BUST) 7 else 6
        repeat(count) { index ->
            val angle = (-PI * 0.80 + (PI * 0.60) * (index.toFloat() / (count - 1).coerceAtLeast(1))).toFloat()
            val speed = 0.09f + Random.nextFloat() * 0.065f
            particles +=
                StageTapParticle(
                    id = ++particleSeq,
                    startUv = Offset(uvX + (Random.nextFloat() - 0.5f) * 0.08f, uvY),
                    vx = cos(angle) * speed * 0.65f,
                    vy = sin(angle) * speed - 0.055f,
                    scale = 0.85f + Random.nextFloat() * 0.45f,
                    zone = zone,
                    phaseOffset = Random.nextFloat() * 6.28f,
                )
        }
        reactionJob?.cancel()
        reactionJob =
            scope.launch {
                launch {
                    playZoneMotion(
                        zone = zone,
                        springScaleY = springScaleY,
                        springTiltZ = springTiltZ,
                        actionJumpY = actionJumpY,
                        blushAnim = blushAnim,
                        baseBlush = currentBaseBlush,
                    )
                }
                tapWave.snapTo(0.001f)
                tapWave.animateTo(1f, tween(durationMillis = TAP_WAVE_DURATION_MS, easing = FastOutSlowInEasing))
                tapWave.snapTo(0f)
                particles.clear()
            }
    }

    val interactiveModifier =
        if (animate && touchEnabled) {
            Modifier.pointerInput(touchEnabled, hasAlphaBackdrop) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (down.isConsumed) return@awaitEachGesture
                    val w = size.width.coerceAtLeast(1).toFloat()
                    val h = size.height.coerceAtLeast(1).toFloat()
                    val uvX = (down.position.x / w).coerceIn(0f, 1f)
                    val uvY = (down.position.y / h).coerceIn(0f, 1f)
                    val bmp = currentBitmap
                    if (bmp.isRecycled || bmp.config == Bitmap.Config.HARDWARE) return@awaitEachGesture
                    if (hasAlphaBackdrop) {
                        val bmpX = (uvX * (bmp.width - 1)).toInt().coerceIn(0, bmp.width - 1)
                        val bmpY = (uvY * (bmp.height - 1)).toInt().coerceIn(0, bmp.height - 1)
                        if (!isBitmapOpaqueNear(bmp, bmpX, bmpY)) return@awaitEachGesture
                    }

                    val zone = resolveChatPortraitZone(uvX, uvY)
                    val canPat = zone == ChatPortraitZone.HEAD || zone == ChatPortraitZone.CHEEK
                    var totalDrag = 0f
                    var totalDragX = 0f
                    var patTriggered = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (change.isConsumed) return@awaitEachGesture
                        if (!change.pressed) {
                            if (patTriggered || totalDrag <= touchSlop) {
                                change.consume()
                            }
                            break
                        }
                        val delta = change.positionChange()
                        totalDrag += hypot(delta.x, delta.y)
                        totalDragX += abs(delta.x)
                        if (canPat && totalDrag > touchSlop && abs(delta.x) > 1.0f) {
                            change.consume()
                            val curUvX = (change.position.x / w).coerceIn(0f, 1f)
                            val curUvY = (change.position.y / h).coerceIn(0f, 1f)
                            val tiltTarget = ((curUvX - 0.5f) * 6.4f).coerceIn(-3.2f, 3.2f)
                            scope.launch { springTiltZ.snapTo(tiltTarget) }
                            if (totalDragX > HEAD_PAT_TRIGGER_PX && !patTriggered) {
                                patTriggered = true
                                triggerZoneReaction(curUvX, curUvY, zone)
                            }
                        }
                    }

                    if (patTriggered) {
                        scope.launch {
                            springTiltZ.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 280f))
                        }
                    } else if (totalDrag <= touchSlop) {
                        triggerZoneReaction(uvX, uvY, zone)
                    }
                }
            }
        } else {
            Modifier
        }

    val walkDelta = stageOffsetXDp.value - animatedOffsetXDp
    val walkBobPx =
        if (hasAlphaBackdrop && abs(walkDelta) > 0.8f) {
            -abs(sin(animatedOffsetXDp * 0.18f)) * 6f
        } else {
            0f
        }
    val walkLeanDeg =
        if (hasAlphaBackdrop) {
            (walkDelta * 0.032f).coerceIn(-1.6f, 1.6f)
        } else {
            0f
        }

    val stageModifier =
        Modifier
            .requiredSize(width = renderWidthDp, height = renderHeightDp)
            .offset {
                IntOffset(
                    x = with(density) { animatedOffsetXDp.dp.toPx() }.roundToInt(),
                    y = (actionJumpY.value + walkBobPx).roundToInt(),
                )
            }
            .then(interactiveModifier)
            .graphicsLayer {
                scaleY = springScaleY.value
                scaleX = 1f - (springScaleY.value - 1f) * 0.38f
                rotationZ = springTiltZ.value + walkLeanDeg
                transformOrigin = TransformOrigin(0.5f, if (hasAlphaBackdrop) 1.0f else 0.5f)
            }

    Box(modifier = stageModifier) {
        if (holder != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val timeSec = if (animate) timeState.value else 0f
                val wave = tapWave.value
                val zoneCode =
                    when (lastHitZone) {
                        ChatPortraitZone.HEAD, ChatPortraitZone.CHEEK -> 1f
                        ChatPortraitZone.BUST, ChatPortraitZone.HANDS -> 2f
                        ChatPortraitZone.SKIRT -> 3f
                    }
                holder.shader.setFloatUniform("uDstSize", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                holder.shader.setFloatUniform("uTime", timeSec)
                holder.shader.setFloatUniform("uTap", lastTapUv.x, lastTapUv.y, wave, zoneCode)
                holder.shader.setFloatUniform("uBlush", blushAnim.value)
                holder.shader.setFloatUniform("uWardrobeWave", wardrobeWave.value)
                holder.paint.shader = holder.shader
                drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, holder.paint)

                if (animate) drawStageAmbientMotes(timeSec, state.intimateBreath)
                if (wave > 0.001f) drawStageTapFeedback(lastTapUv, wave, lastHitZone, particles)
            }
        } else {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = state.characterName,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier =
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawLegacyStagePortrait(ambient, featherBottom = hasAlphaBackdrop)
                            if (animate) drawStageAmbientMotes(timeState.value, state.intimateBreath)
                            val wave = tapWave.value
                            if (wave > 0.001f) drawStageTapFeedback(lastTapUv, wave, lastHitZone, particles)
                        },
            )
        }
    }
}

private fun resolveChatPortraitZone(
    uvX: Float,
    uvY: Float,
): ChatPortraitZone =
    when {
        uvY < 0.23f -> ChatPortraitZone.HEAD
        uvY < 0.34f && uvX in 0.30f..0.70f -> ChatPortraitZone.CHEEK
        uvY < 0.56f && uvX in 0.32f..0.68f -> ChatPortraitZone.BUST
        uvY < 0.66f -> ChatPortraitZone.HANDS
        else -> ChatPortraitZone.SKIRT
    }

private suspend fun playZoneMotion(
    zone: ChatPortraitZone,
    springScaleY: Animatable<Float, *>,
    springTiltZ: Animatable<Float, *>,
    actionJumpY: Animatable<Float, *>,
    blushAnim: Animatable<Float, *>,
    baseBlush: Float,
) {
    kotlinx.coroutines.coroutineScope {
        when (zone) {
            ChatPortraitZone.HEAD -> {
                launch {
                    springScaleY.animateTo(0.955f, tween(130))
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 360f))
                }
                launch {
                    actionJumpY.animateTo(12f, tween(130))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.48f, stiffness = 340f))
                }
                launch {
                    springTiltZ.animateTo(1.8f, tween(140))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.48f, stiffness = 280f))
                }
                launch {
                    blushAnim.animateTo(max(baseBlush, 0.40f), tween(180))
                    blushAnim.animateTo(baseBlush, tween(1100))
                }
            }
            ChatPortraitZone.CHEEK -> {
                launch {
                    springTiltZ.animateTo(-2.8f, tween(150))
                    springTiltZ.animateTo(2.3f, tween(180))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 280f))
                }
                launch {
                    blushAnim.animateTo(max(baseBlush, 0.92f), tween(160))
                    blushAnim.animateTo(baseBlush, tween(1450))
                }
            }
            ChatPortraitZone.BUST -> {
                launch {
                    actionJumpY.animateTo(-22f, tween(95, easing = FastOutSlowInEasing))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.36f, stiffness = 460f))
                }
                launch {
                    springScaleY.snapTo(1.048f)
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.36f, stiffness = 460f))
                }
                launch {
                    blushAnim.animateTo(max(baseBlush, 0.72f), tween(160))
                    blushAnim.animateTo(baseBlush, tween(1200))
                }
            }
            ChatPortraitZone.HANDS -> {
                launch {
                    actionJumpY.animateTo(-16f, tween(110, easing = FastOutSlowInEasing))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 400f))
                }
                launch {
                    springScaleY.snapTo(1.032f)
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.44f, stiffness = 380f))
                }
            }
            ChatPortraitZone.SKIRT -> {
                launch {
                    actionJumpY.animateTo(-12f, tween(110, easing = FastOutSlowInEasing))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 380f))
                }
                launch {
                    springTiltZ.animateTo(-1.9f, tween(150))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 300f))
                }
            }
        }
    }
}

private suspend fun playPortraitAction(
    action: ChatPortraitAction,
    springScaleY: Animatable<Float, *>,
    springTiltZ: Animatable<Float, *>,
    actionJumpY: Animatable<Float, *>,
    blushAnim: Animatable<Float, *>,
    baseBlush: Float,
) {
    when (action) {
        ChatPortraitAction.HAPPY_HOP -> {
            actionJumpY.animateTo(-20f, tween(120, easing = FastOutSlowInEasing))
            actionJumpY.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 400f))
        }
        ChatPortraitAction.SHY_FIDGET -> {
            blushAnim.animateTo(max(baseBlush, 0.80f), tween(180))
            springTiltZ.animateTo(-2.2f, tween(170))
            springTiltZ.animateTo(1.8f, tween(190))
            springTiltZ.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 280f))
            blushAnim.animateTo(baseBlush.coerceIn(0f, 1f), tween(1100))
        }
        ChatPortraitAction.STARTLE_JUMP -> {
            springScaleY.snapTo(1.042f)
            actionJumpY.animateTo(-22f, tween(95, easing = FastOutSlowInEasing))
            actionJumpY.animateTo(0f, spring(dampingRatio = 0.36f, stiffness = 460f))
            springScaleY.animateTo(1f, spring(dampingRatio = 0.36f, stiffness = 460f))
        }
        ChatPortraitAction.NOD_BOW -> {
            springScaleY.animateTo(0.965f, tween(140))
            springScaleY.animateTo(1f, spring(dampingRatio = 0.50f, stiffness = 340f))
        }
        ChatPortraitAction.NONE -> Unit
    }
}

private suspend fun loadStagePortrait(
    filesDir: File,
    state: ChatPortraitStageState,
    maxDimPx: Int,
): DecodedStagePortrait? =
    withContext(Dispatchers.IO) {
        val baseName = state.portraitFileName?.takeIf(String::isNotBlank) ?: return@withContext null
        val faceName = state.faceOverlayFileName?.takeIf(String::isNotBlank)
        val key = "$baseName|${faceName.orEmpty()}|${state.faceOverlayOffsetX},${state.faceOverlayOffsetY}|$maxDimPx"
        ChatStagePortraitCache.get(key)?.let { return@withContext it }

        val baseBytes = CharacterArtMemory.getOrLoad(filesDir, baseName) ?: return@withContext null
        var decoded = decodeArgbBitmap(baseBytes, maxDimPx) ?: return@withContext null

        if (faceName != null) {
            val faceBytes = CharacterArtMemory.getOrLoad(filesDir, faceName)
            val faceBmp = faceBytes?.let { decodeArgbBitmap(it, maxDimPx) }
            if (faceBmp != null) {
                val composed = composeOverlayBitmap(decoded, faceBmp, state.faceOverlayOffsetX, state.faceOverlayOffsetY)
                if (composed !== decoded) decoded.recycle()
                faceBmp.recycle()
                decoded = composed
            }
        }

        val hasAlpha = hasTransparentBackdrop(decoded)
        val processed = if (hasAlpha) trimPortraitMargins(decoded) else decoded
        if (processed !== decoded) decoded.recycle()
        DecodedStagePortrait(
            cacheKey = key,
            bitmap = processed,
            hasAlphaBackdrop = hasAlpha,
        ).also { result ->
            ChatStagePortraitCache.put(key, result)
        }
    }

private fun decodeArgbBitmap(
    bytes: ByteArray,
    maxDimPx: Int,
): Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDimPx || bounds.outHeight / sample > maxDimPx) {
            sample *= 2
        }
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        applyExifOrientation(bytes, decoded)
    }.getOrNull()

private fun composeOverlayBitmap(
    base: Bitmap,
    overlay: Bitmap,
    offsetX: Float,
    offsetY: Float,
): Bitmap =
    runCatching {
        val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val paint =
            android.graphics.Paint().apply {
                isFilterBitmap = true
                isDither = false
            }
        canvas.drawBitmap(base, 0f, 0f, paint)
        canvas.drawBitmap(overlay, offsetX, offsetY, paint)
        out
    }.getOrDefault(base)

/** Samples perimeter pixels to tell transparent character cutouts apart from full-bleed cards. */
private fun hasTransparentBackdrop(bitmap: Bitmap): Boolean {
    if (!bitmap.hasAlpha() || bitmap.width < 8 || bitmap.height < 8) return false
    val w = bitmap.width - 1
    val h = bitmap.height - 1
    var transparentCount = 0
    var totalSamples = 0
    val steps = 8
    for (i in 0..steps) {
        val x = (w * i) / steps
        val y = (h * i) / steps
        val samples =
            intArrayOf(
                bitmap.getPixel(x, 0),
                bitmap.getPixel(0, y),
                bitmap.getPixel(w, y),
            )
        for (px in samples) {
            totalSamples++
            if ((px ushr 24) < ALPHA_TRANSPARENT_THRESHOLD) transparentCount++
        }
    }
    return transparentCount * 4 >= totalSamples
}

/** Trims excess transparent padding while keeping symmetric horizontal margins and bottom grounding. */
private fun trimPortraitMargins(src: Bitmap): Bitmap {
    val w = src.width
    val h = src.height
    if (w <= 8 || h <= 8) return src
    val rowPixels = IntArray(w)
    var top = h
    var bottom = -1
    var left = w
    var right = -1

    for (y in 0 until h) {
        src.getPixels(rowPixels, 0, w, 0, y, w, 1)
        var rowHasOpaque = false
        for (x in 0 until w) {
            if ((rowPixels[x] ushr 24) > 8) {
                rowHasOpaque = true
                if (x < left) left = x
                if (x > right) right = x
            }
        }
        if (rowHasOpaque) {
            if (y < top) top = y
            bottom = y
        }
    }
    if (bottom < top || right < left) return src

    val safeBottom = (bottom + 2).coerceAtMost(h - 1)
    val symHPad = minOf(left, w - 1 - right)
    val innerW = (w - symHPad * 2).coerceAtLeast(1)
    val innerH = (safeBottom - top + 1).coerceAtLeast(1)
    val padX = maxOf(14, innerW / 40)
    val padTop = maxOf(14, innerH / 40)

    return runCatching {
        val out = Bitmap.createBitmap(innerW + padX * 2, innerH + padTop, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val srcRect = android.graphics.Rect(symHPad, top, symHPad + innerW, top + innerH)
        val dstRect = android.graphics.Rect(padX, padTop, padX + innerW, padTop + innerH)
        canvas.drawBitmap(src, srcRect, dstRect, null)
        out
    }.getOrDefault(src)
}

private fun isBitmapOpaqueNear(
    bmp: Bitmap,
    cx: Int,
    cy: Int,
): Boolean {
    val maxX = bmp.width - 1
    val maxY = bmp.height - 1
    for (dy in -2..2 step 2) {
        for (dx in -2..2 step 2) {
            val x = (cx + dx).coerceIn(0, maxX)
            val y = (cy + dy).coerceIn(0, maxY)
            if (((bmp.getPixel(x, y) ushr 24) and 0xFF) > 16) return true
        }
    }
    return false
}

private fun DrawScope.drawStageAmbientMotes(
    timeSec: Float,
    intimate: Boolean,
) {
    val baseColor = if (intimate) Color(0xFFFF94C2) else Color(0xFFFFDF8E)
    for (i in 0 until AMBIENT_MOTE_COUNT) {
        val seed = i * 1.618f
        val xNorm = 0.14f + 0.72f * ((sin(timeSec * 0.32f + seed * 3.1f) + 1f) * 0.5f)
        val yCycle = (timeSec * (0.042f + i * 0.005f) + seed) % 1.0f
        val yNorm = 0.90f - yCycle * 0.76f
        val pulse = (sin(timeSec * 2.1f + seed * 5f) + 1f) * 0.5f
        val edgeFade = sin(yCycle * PI.toFloat()).coerceIn(0f, 1f)
        val alpha = (0.14f + 0.26f * pulse) * edgeFade
        val radius = (2.2f + (i % 3) * 1.1f) * density
        val center = Offset(xNorm * size.width, yNorm * size.height)
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(baseColor.copy(alpha = alpha), Color.Transparent),
                    center = center,
                    radius = radius * 2.4f,
                ),
            radius = radius * 2.4f,
            center = center,
        )
    }
}

private fun DrawScope.drawStageTapFeedback(
    tapUv: Offset,
    progress: Float,
    zone: ChatPortraitZone,
    particles: List<StageTapParticle>,
) {
    val center = Offset(tapUv.x * size.width, tapUv.y * size.height)
    val (ringColor, haloColor) =
        when (zone) {
            ChatPortraitZone.HEAD -> Color(0xFFFFD54F) to Color(0xFF7C3AED)
            ChatPortraitZone.CHEEK -> Color(0xFFFF7AA8) to Color(0xFF9D174D)
            ChatPortraitZone.BUST -> Color(0xFFFF6B9E) to Color(0xFF831843)
            ChatPortraitZone.HANDS -> Color(0xFF6EE7B7) to Color(0xFF065F46)
            ChatPortraitZone.SKIRT -> Color(0xFF7DD3FC) to Color(0xFF1E3A8A)
        }

    val ringAlpha = (1f - progress).coerceIn(0f, 1f) * 0.68f
    val ringRadius = (18f + progress * 74f) * density
    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(Color.Transparent, ringColor.copy(alpha = ringAlpha), Color.Transparent),
                center = center,
                radius = ringRadius,
            ),
        radius = ringRadius,
        center = center,
    )

    val fade = sin(progress * PI.toFloat()).coerceIn(0f, 1f)
    particles.forEach { p ->
        val px = (p.startUv.x + p.vx * progress + sin(progress * 5f + p.phaseOffset) * 0.015f) * size.width
        val py = (p.startUv.y + p.vy * progress) * size.height
        val pos = Offset(px, py)
        val r = 7.2f * density * p.scale * (0.65f + 0.35f * fade)

        // Soft contrasting halo so particles stay crisp even over bright white hair or lace.
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(haloColor.copy(alpha = fade * 0.45f), Color.Transparent),
                    center = pos,
                    radius = r * 1.9f,
                ),
            radius = r * 1.9f,
            center = pos,
        )

        when (p.zone) {
            ChatPortraitZone.CHEEK, ChatPortraitZone.BUST ->
                drawMiniHeart(pos, r, ringColor.copy(alpha = fade * 0.96f))
            ChatPortraitZone.HEAD, ChatPortraitZone.HANDS ->
                drawMiniSparkle(pos, r * 1.18f, ringColor.copy(alpha = fade * 0.98f))
            ChatPortraitZone.SKIRT ->
                drawCircle(
                    color = ringColor.copy(alpha = fade * 0.92f),
                    radius = r * 0.62f,
                    center = pos,
                )
        }
    }
}

private fun DrawScope.drawMiniHeart(
    c: Offset,
    r: Float,
    color: Color,
) {
    val path =
        Path().apply {
            moveTo(c.x, c.y + r * 0.85f)
            cubicTo(c.x - r * 1.5f, c.y - r * 0.1f, c.x - r * 0.75f, c.y - r * 1.2f, c.x, c.y - r * 0.35f)
            cubicTo(c.x + r * 0.75f, c.y - r * 1.2f, c.x + r * 1.5f, c.y - r * 0.1f, c.x, c.y + r * 0.85f)
            close()
        }
    drawPath(path, color)
}

private fun DrawScope.drawMiniSparkle(
    c: Offset,
    r: Float,
    color: Color,
) {
    val inner = r * 0.32f
    val path =
        Path().apply {
            moveTo(c.x, c.y - r)
            quadraticTo(c.x + inner, c.y - inner, c.x + r, c.y)
            quadraticTo(c.x + inner, c.y + inner, c.x, c.y + r)
            quadraticTo(c.x - inner, c.y + inner, c.x - r, c.y)
            quadraticTo(c.x - inner, c.y - inner, c.x, c.y - r)
            close()
        }
    drawPath(path, color)
}

private fun ContentDrawScope.drawLegacyStagePortrait(
    ambient: Color,
    featherBottom: Boolean,
) {
    drawContent()
    drawRect(color = ambient.copy(alpha = 0.10f), blendMode = BlendMode.SrcAtop)
    if (featherBottom) {
        val fadeTop = size.height * 0.96f
        drawRect(
            brush =
                Brush.verticalGradient(
                    colors = listOf(Color.Black, Color.Transparent),
                    startY = fadeTop,
                    endY = size.height,
                ),
            topLeft = Offset(0f, fadeTop),
            size = Size(size.width, size.height - fadeTop),
            blendMode = BlendMode.DstIn,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class ChatPortraitShaderHolder(
    val shader: RuntimeShader,
    val paint: android.graphics.Paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG),
)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun rememberChatPortraitShader(
    bitmap: Bitmap,
    ambient: Color,
    sharpness: Float,
    intimateBreath: Boolean,
    fullBleed: Boolean,
): ChatPortraitShaderHolder? {
    val holder =
        remember {
            runCatching {
                val runtimeShader =
                    RuntimeShader(CHAT_PORTRAIT_AGSL).apply {
                        setFloatUniform("uFeatherStart", 0.965f)
                        setFloatUniform("uTime", 0f)
                        setFloatUniform("uTap", 0.5f, 0.4f, 0f, 1f)
                        setFloatUniform("uBlush", 0f)
                        setFloatUniform("uWardrobeWave", 0f)
                        setFloatUniform("uFullBleed", 0f)
                    }
                ChatPortraitShaderHolder(runtimeShader)
            }.getOrNull()
        } ?: return null

    remember(holder, bitmap) {
        val texShader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        holder.shader.setInputShader("uTex", texShader)
        holder.shader.setFloatUniform("uSrcSize", bitmap.width.toFloat(), bitmap.height.toFloat())
        true
    }

    remember(holder, ambient, sharpness, intimateBreath, fullBleed) {
        holder.shader.setFloatUniform("uAmbient", ambient.red, ambient.green, ambient.blue, 0.14f)
        holder.shader.setFloatUniform("uSharpness", sharpness)
        holder.shader.setFloatUniform("uBreathRate", if (intimateBreath) 2.4f else 1.70f)
        holder.shader.setFloatUniform("uFullBleed", if (fullBleed) 1f else 0f)
        true
    }

    return holder
}

private const val STAGE_CACHE_MAX_BYTES = 24 * 1024 * 1024
private const val MIN_DECODE_DIM_PX = 1024
private const val MAX_DECODE_DIM_PX = 2048
private const val ALPHA_TRANSPARENT_THRESHOLD = 24
private const val CROSSFADE_DURATION_MS = 340
private const val CLOCK_CYCLE_MS = 125_664
private const val BLUSH_ANIM_MS = 450
private const val WARDROBE_WAVE_MS = 860
private const val TAP_WAVE_DURATION_MS = 820
private const val HEAD_PAT_TRIGGER_PX = 36f
private const val AMBIENT_MOTE_COUNT = 6
private const val PORTRAIT_STANDING_HEIGHT = 0.87f
private const val LANDSCAPE_STANDING_HEIGHT = 0.95f
private const val STANDING_MAX_WIDTH_FRACTION = 1.15f
private const val FULL_BLEED_OVERSCAN = 1.03f
private const val FULL_BLEED_VERTICAL_BIAS = -0.28f

private val DEFAULT_STAGE_AMBIENT = Color(0xFFB39DDB)

private const val CHAT_PORTRAIT_AGSL = """
uniform shader uTex;
uniform float2 uSrcSize;
uniform float2 uDstSize;
uniform float4 uAmbient;
uniform float uSharpness;
uniform float uFeatherStart;
uniform float uTime;
uniform float4 uTap;
uniform float uBlush;
uniform float uBreathRate;
uniform float uWardrobeWave;
uniform float uFullBleed;

float mitchell(float x) {
    float ax = abs(x);
    if (ax < 1.0) {
        return 1.5 * ax * ax * ax - 2.5 * ax * ax + 1.0;
    } else if (ax < 2.0) {
        return -0.5 * ax * ax * ax + 2.5 * ax * ax - 4.0 * ax + 2.0;
    }
    return 0.0;
}

half4 sampleTexel(float2 ij) {
    float2 p = clamp(ij, float2(0.0), uSrcSize - 1.0) + 0.5;
    return uTex.eval(p);
}

half4 sampleBilinear(float2 pos) {
    float2 f = fract(pos);
    float2 b = floor(pos);
    half4 c00 = sampleTexel(b);
    half4 c10 = sampleTexel(b + float2(1.0, 0.0));
    half4 c01 = sampleTexel(b + float2(0.0, 1.0));
    half4 c11 = sampleTexel(b + float2(1.0, 1.0));
    return mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
}

float3 sampleRgbSafe(float2 pos, float3 fallbackRgb) {
    half4 c = sampleBilinear(pos);
    if (float(c.a) <= 0.05) return fallbackRgb;
    return float3(c.rgb) / float(c.a);
}

float luma(float3 c) {
    return dot(c, float3(0.299, 0.587, 0.114));
}

half4 main(float2 fragCoord) {
    float2 rawUv = fragCoord / max(uDstSize, float2(1.0));
    float aspect = uDstSize.x / max(uDstSize.y, 1.0);
    float cutoutWeight = 1.0 - uFullBleed;

    float breath = sin(uTime * uBreathRate);
    float swaySlow = cos(uTime * 1.05);

    float liftMask = (1.0 - smoothstep(0.18, 0.88, rawUv.y));
    float dyBreath = -breath * 0.0075 * liftMask * cutoutWeight;
    float dxIdle = swaySlow * 0.0038 * (1.0 - smoothstep(0.20, 0.90, rawUv.y)) * cutoutWeight;

    float dyChest = (rawUv.y - 0.44) / 0.14;
    float chestMask = exp(-dyChest * dyChest) * smoothstep(0.26, 0.36, rawUv.y);
    float dxBreath = -(rawUv.x - 0.5) * chestMask * (breath * 0.5 + 0.5) * 0.014 * cutoutWeight;

    float sideDist = abs(rawUv.x - 0.5);
    float swayMask = smoothstep(0.22, 0.86, rawUv.y) *
                     smoothstep(0.07, 0.26, sideDist + max(0.0, rawUv.y - 0.52) * 0.40);
    float windWave = sin(uTime * 2.3 - rawUv.y * 5.0 + rawUv.x * 2.0) +
                     0.38 * sin(uTime * 3.8 - rawUv.y * 8.0);
    float dxSway = windWave * swayMask * 0.0070 * cutoutWeight;
    float dySway = cos(uTime * 2.3 - rawUv.y * 5.0) * swayMask * 0.0022 * cutoutWeight;

    float2 fullBleedCenter = float2(0.5, 0.35);
    float fullBleedScale = 1.0 + breath * 0.0045 * uFullBleed;
    float2 baseUv = mix(rawUv, (rawUv - fullBleedCenter) / fullBleedScale + fullBleedCenter, uFullBleed);

    float2 tapDisp = float2(0.0);
    float tapRippleLight = 0.0;
    if (uTap.z > 0.001 && uTap.z < 0.999) {
        float t = uTap.z;
        float damp = exp(-t * 4.0) * (1.0 - t);
        float2 d = (rawUv - uTap.xy) * float2(aspect, 1.0);
        float dist = length(d);
        float2 dir = d / max(dist, 0.001);
        if (uTap.w > 1.5 && uTap.w < 2.5) {
            float jellyEnv = exp(-dist * dist / 0.032);
            float osc = sin(t * 26.0 - dist * 16.0);
            tapDisp = -dir * osc * damp * jellyEnv * 0.020 * cutoutWeight;
            tapDisp.y += cos(t * 20.0) * damp * jellyEnv * 0.013 * cutoutWeight;
        } else if (uTap.w < 1.5) {
            float headEnv = exp(-dist * dist / 0.045);
            tapDisp.y = -sin(t * 12.56) * damp * headEnv * 0.014 * cutoutWeight;
            tapDisp.x = -dir.x * sin(t * 18.8) * damp * headEnv * 0.008 * cutoutWeight;
        } else {
            float skirtEnv = exp(-dist * dist / 0.055);
            tapDisp.x = sin(t * 20.0 - rawUv.y * 10.0) * damp * skirtEnv * 0.022 * cutoutWeight;
        }
        float waveFront = t * 0.55;
        float rw = (dist - waveFront) / 0.045;
        tapRippleLight = exp(-(rw * rw)) * damp * 0.24;
    }

    float wardrobeLight = 0.0;
    if (uWardrobeWave > 0.001 && uWardrobeWave < 0.999) {
        float bandY = 0.20 + uWardrobeWave * 0.74;
        float distY = rawUv.y - bandY;
        float silkEnv = exp(-(distY * distY) / 0.0065) * sin(uWardrobeWave * 3.14159);
        tapDisp.x += sin(rawUv.y * 24.0 - uWardrobeWave * 14.0) * silkEnv * 0.012 * cutoutWeight;
        wardrobeLight = silkEnv * 0.32;
    }

    float2 uv = clamp(
        baseUv + float2(dxIdle + dxBreath + dxSway, dyBreath + dySway) + tapDisp,
        float2(0.0),
        float2(1.0)
    );

    float2 srcPos = uv * uSrcSize - 0.5;
    float2 base = floor(srcPos);
    float2 fracPos = srcPos - base;

    float4 wx = float4(
        mitchell(fracPos.x + 1.0),
        mitchell(fracPos.x),
        mitchell(1.0 - fracPos.x),
        mitchell(2.0 - fracPos.x)
    );
    float4 wy = float4(
        mitchell(fracPos.y + 1.0),
        mitchell(fracPos.y),
        mitchell(1.0 - fracPos.y),
        mitchell(2.0 - fracPos.y)
    );

    float4 sum = float4(0.0);
    for (int j = -1; j <= 2; j++) {
        float wj = (j == -1) ? wy.x : (j == 0) ? wy.y : (j == 1) ? wy.z : wy.w;
        float4 row =
            float4(sampleTexel(base + float2(-1.0, float(j)))) * wx.x +
            float4(sampleTexel(base + float2( 0.0, float(j)))) * wx.y +
            float4(sampleTexel(base + float2( 1.0, float(j)))) * wx.z +
            float4(sampleTexel(base + float2( 2.0, float(j)))) * wx.w;
        sum += row * wj;
    }

    float outA = clamp(sum.a, 0.0, 1.0);
    if (outA <= 0.01) {
        return half4(0.0);
    }
    float3 safeRgb = clamp(sum.rgb, float3(0.0), float3(outA));
    float3 baseRgb = safeRgb / outA;

    half4 q00 = sampleTexel(base);
    half4 q10 = sampleTexel(base + float2(1.0, 0.0));
    half4 q01 = sampleTexel(base + float2(0.0, 1.0));
    half4 q11 = sampleTexel(base + float2(1.0, 1.0));
    float qA = min(min(float(q00.a), float(q10.a)), min(float(q01.a), float(q11.a)));
    if (qA > 0.25) {
        float3 qmn = min(
            min(float3(q00.rgb) / float(q00.a), float3(q10.rgb) / float(q10.a)),
            min(float3(q01.rgb) / float(q01.a), float3(q11.rgb) / float(q11.a))
        );
        float3 qmx = max(
            max(float3(q00.rgb) / float(q00.a), float3(q10.rgb) / float(q10.a)),
            max(float3(q01.rgb) / float(q01.a), float3(q11.rgb) / float(q11.a))
        );
        baseRgb = mix(clamp(baseRgb, qmn, qmx), baseRgb, 0.25);
    }

    float3 avg4 =
        (sampleRgbSafe(srcPos + float2( 0.55,  0.55), baseRgb) +
         sampleRgbSafe(srcPos + float2(-0.55,  0.55), baseRgb) +
         sampleRgbSafe(srcPos + float2( 0.55, -0.55), baseRgb) +
         sampleRgbSafe(srcPos + float2(-0.55, -0.55), baseRgb)) * 0.25;
    float3 detail = clamp((baseRgb - avg4) * uSharpness, float3(-0.10), float3(0.10));
    baseRgb += detail * smoothstep(0.45, 0.90, outA);

    float nearA = min(min(float(q00.a), float(q10.a)), min(float(q01.a), float(q11.a)));
    float farA = min(
        float(sampleBilinear(srcPos + float2(-2.2, -1.8)).a),
        float(sampleBilinear(srcPos + float2( 2.2, -1.8)).a)
    );
    float rimEdge = max(outA - nearA, (outA - farA) * 0.75);
    float rimFactor = clamp(rimEdge, 0.0, 1.0) *
                      smoothstep(0.08, 0.82, 1.0 - rawUv.y) * cutoutWeight;
    float3 rimColor = mix(float3(1.0, 0.91, 0.80), uAmbient.rgb, 0.40);
    baseRgb += rimColor * rimFactor * (0.15 + 0.05 * breath);

    float skinWarmth = clamp((baseRgb.r - baseRgb.b) * 1.8, 0.0, 1.0) *
                       smoothstep(0.45, 0.88, luma(baseRgb));
    baseRgb = mix(baseRgb, baseRgb * float3(1.025, 0.99, 0.97) + float3(0.015, 0.004, 0.005), skinWarmth * 0.50);

    if (uBlush > 0.01) {
        float2 bL = (uv - float2(0.420, 0.265)) / float2(0.085, 0.048);
        float2 bR = (uv - float2(0.580, 0.265)) / float2(0.085, 0.048);
        float skinOnly = smoothstep(0.55, 0.86, luma(baseRgb)) * smoothstep(0.08, 0.32, baseRgb.g);
        float cheekMask = min(1.0, exp(-dot(bL, bL)) + exp(-dot(bR, bR))) * skinOnly;
        baseRgb = mix(baseRgb, float3(1.0, 0.42, 0.56), cheekMask * uBlush * 0.30);
    }
    baseRgb += float3(1.0, 0.88, 0.94) * (tapRippleLight + wardrobeLight);

    float maxAmb = max(max(uAmbient.r, uAmbient.g), max(uAmbient.b, 0.001));
    float3 ambHue = clamp(uAmbient.rgb / maxAmb * 0.90, float3(0.50), float3(1.0));
    float envStrength = uAmbient.a * (1.0 - skinWarmth * 0.45);
    float3 tinted = mix(baseRgb, baseRgb * ambHue, envStrength);
    float feather = mix(1.0 - smoothstep(uFeatherStart, 1.0, rawUv.y), 1.0, uFullBleed);
    float finalA = outA * feather;

    return half4(half3(clamp(tinted, float3(0.0), float3(1.0)) * finalA), half(finalA));
}
"""
