@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.chat

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.ui.TavernBackground
import com.mistbell.tavern.v3.ui.tavern.TavernGlyph
import com.mistbell.tavern.v3.ui.tavern.TavernGlyphName
import com.mistbell.tavern.v3.ui.tavern.TavernIconButton
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Full-screen portrait stage paired with a right-side sliding Gaussian-blur glass chat drawer.
 *
 * Portrait phones expand to a clean 100% symmetric translucent glass surface (no awkward side gap),
 * while landscape and wide tablets split into left standing stage + right frosted panel.
 */
@Composable
internal fun ChatDrawerLayout(
    portraitState: ChatPortraitStageState?,
    drawerExpanded: Boolean,
    onDrawerExpandedChange: (Boolean) -> Unit,
    onBackToSessions: () -> Unit,
    modifier: Modifier = Modifier,
    characterCard: CharacterCard? = null,
    recentDialogueSnippet: String = "",
    drawerContent: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val haptic = LocalHapticFeedback.current
    val currentExpanded by rememberUpdatedState(drawerExpanded)
    val currentOnExpandedChange by rememberUpdatedState(onDrawerExpandedChange)

    val drawerProgress = remember { Animatable(if (drawerExpanded) 1f else 0f) }
    val stageEnterProgress = remember { Animatable(0f) }
    val stageGraphicsLayer = rememberGraphicsLayer()
    var lastZoneInteract by remember(portraitState?.characterName) {
        mutableStateOf<Pair<Int, ChatPortraitZone>?>(null)
    }

    LaunchedEffect(Unit) {
        stageEnterProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = STAGE_ENTER_DURATION_MS, easing = FastOutSlowInEasing),
        )
    }

    LaunchedEffect(drawerExpanded) {
        if (!drawerExpanded) {
            focusManager.clearFocus()
            keyboardController?.hide()
        } else {
            lastZoneInteract = null
        }
        val target = if (drawerExpanded) 1f else 0f
        if (abs(drawerProgress.value - target) > PROGRESS_SETTLE_EPSILON) {
            drawerProgress.animateTo(
                targetValue = target,
                animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
            )
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val screenWidthDp = maxWidth
        val screenHeightDp = maxHeight
        val isLandscape = screenWidthDp > screenHeightDp
        val drawerWidthDp = computeDrawerWidth(screenWidthDp, isLandscape)
        val isFullWidthDrawer = (screenWidthDp - drawerWidthDp) < FULL_WIDTH_TOLERANCE
        val screenWidthPx = with(density) { screenWidthDp.toPx() }.coerceAtLeast(1f)
        val drawerWidthPx = with(density) { drawerWidthDp.toPx() }.coerceAtLeast(1f)
        val handleWidthPx = with(density) { HANDLE_TAB_WIDTH.toPx() }
        val handleHitWidthPx = with(density) { HANDLE_HIT_WIDTH.toPx() }

        val progress = drawerProgress.value.coerceIn(0f, 1f)
        val enter = stageEnterProgress.value
        val drawerLeftPx = screenWidthPx - drawerWidthPx * progress
        val portraitOffsetXDp = computePortraitShift(screenWidthDp, drawerWidthDp, progress)
        val supportsBackdropBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val needsBlurCapture = supportsBackdropBlur && progress > BLUR_VISIBLE_EPSILON
        val blurCaptureTick by
            if (needsBlurCapture) {
                val captureClock = rememberInfiniteTransition(label = "drawerBlurCaptureClock")
                captureClock.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec =
                        infiniteRepeatable(
                            animation = tween(durationMillis = BLUR_CAPTURE_CYCLE_MS, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart,
                        ),
                    label = "drawerBlurCaptureTick",
                )
            } else {
                remember { mutableStateOf(0f) }
            }
        val animateStage = !(isFullWidthDrawer && progress > 0.99f && !supportsBackdropBlur)

        // Layer 1: Native draw while closed (120Hz live portrait & tap reactions); GPU capture only when blurring.
        val stageCaptureModifier =
            if (needsBlurCapture) {
                Modifier.drawWithContent {
                    if (blurCaptureTick >= 0f) {
                        stageGraphicsLayer.record {
                            this@drawWithContent.drawContent()
                        }
                        drawLayer(stageGraphicsLayer)
                    }
                }
            } else {
                Modifier
            }
        Box(modifier = Modifier.fillMaxSize().then(stageCaptureModifier)) {
            TavernBackground {
                if (portraitState != null) {
                    ChatPortraitStage(
                        state = portraitState,
                        stageOffsetXDp = portraitOffsetXDp,
                        animate = animateStage,
                        touchEnabled = !drawerExpanded && progress < PURE_STAGE_TOUCH_THRESHOLD,
                        onZoneInteract = { zone ->
                            val nextSeq = (lastZoneInteract?.first ?: 0) + 1
                            lastZoneInteract = nextSeq to zone
                        },
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    alpha = enter
                                    val enterScale = 0.965f + 0.035f * enter
                                    scaleX = enterScale
                                    scaleY = enterScale
                                },
                    )
                }
            }
        }

        // Layer 2: Click exposed left-side portrait area on wide/landscape screens to collapse drawer.
        val exposedLeftWidthDp = with(density) { (drawerLeftPx - handleWidthPx).coerceAtLeast(0f).toDp() }
        if (!isFullWidthDrawer && progress > 0.55f && exposedLeftWidthDp > 12.dp) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.CenterStart)
                        .width(exposedLeftWidthDp)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "收起聊天面板",
                            role = Role.Button,
                            onClick = { currentOnExpandedChange(false) },
                        ),
            )
        }

        // Layer 3: Real-time clipped Gaussian blur backing the translucent glass chat panel.
        val cornerRadiusDp = if (isFullWidthDrawer) 0.dp else DRAWER_CORNER_RADIUS
        if (needsBlurCapture) {
            DrawerBackdropBlurLayer(
                stageLayer = stageGraphicsLayer,
                drawerLeftPx = drawerLeftPx,
                cornerRadiusDp = cornerRadiusDp,
            )
        }

        // Layer 4: Right-side translucent glass drawer holding TopBar + transcript + composer.
        val drawerShape =
            RoundedCornerShape(
                topStart = cornerRadiusDp,
                bottomStart = cornerRadiusDp,
            )
        val glassTintBrush = if (supportsBackdropBlur) GLASS_TINT_BLUR_BRUSH else GLASS_TINT_FALLBACK_BRUSH
        if (progress > BLUR_VISIBLE_EPSILON) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .width(drawerWidthDp)
                        .fillMaxHeight()
                        .graphicsLayer {
                            translationX = drawerWidthPx * (1f - progress)
                        }
                        .clip(drawerShape)
                        .background(brush = glassTintBrush, shape = drawerShape)
                        .background(brush = GLASS_SHEEN_BRUSH, shape = drawerShape),
            ) {
                drawerContent()

                if (!isFullWidthDrawer) {
                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.CenterStart)
                                .width(1.dp)
                                .fillMaxHeight()
                                .background(GLASS_LEFT_EDGE_BRUSH),
                    )
                }
            }
        }

        // Layer 5: Pure-portrait chrome — top-left back button + bottom-left mind & reaction overlay.
        val stageUiAlpha = ((1f - progress * 2.2f).coerceIn(0f, 1f)) * enter
        if (stageUiAlpha > 0.02f) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(start = 14.dp, top = 10.dp)
                        .graphicsLayer { alpha = stageUiAlpha },
            ) {
                TavernIconButton(
                    glyph = TavernGlyphName.Back,
                    onClick = onBackToSessions,
                    contentDescription = "返回会话列表",
                    size = STAGE_BACK_BUTTON_SIZE,
                    tint = TavernPalette.TextPrimary,
                )
            }
            if (portraitState != null) {
                ChatStageMindOverlay(
                    characterName = portraitState.characterName,
                    characterCard = characterCard,
                    recentDialogueSnippet = recentDialogueSnippet,
                    lastZoneInteract = lastZoneInteract,
                    visible = !drawerExpanded,
                    alpha = stageUiAlpha,
                )
            }
        }

        fun applyDragDelta(rootDeltaX: Float) {
            val next = (drawerProgress.value - rootDeltaX / drawerWidthPx).coerceIn(0f, 1f)
            scope.launch { drawerProgress.snapTo(next) }
        }

        fun settleAfterDrag(velocityX: Float) {
            val targetExpanded =
                resolveTargetExpanded(
                    currentProgress = drawerProgress.value,
                    wasExpanded = currentExpanded,
                    velocityX = velocityX,
                )
            val targetProgress = if (targetExpanded) 1f else 0f
            if (targetExpanded != currentExpanded) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
            currentOnExpandedChange(targetExpanded)
            scope.launch {
                drawerProgress.animateTo(
                    targetValue = targetProgress,
                    animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                )
            }
        }

        // Layer 6: Sliding glass pull-tab (visible at right screen edge when closed, or on left edge of split drawer).
        val handleVisibilityAlpha =
            (
                if (isFullWidthDrawer) {
                    1f - ((progress - 0.72f) / 0.28f).coerceIn(0f, 1f)
                } else {
                    1f
                }
            ) * enter
        if (handleVisibilityAlpha > 0.02f) {
            val handleHitLeftPx = (drawerLeftPx - handleHitWidthPx).coerceAtLeast(0f)
            DrawerPullHandle(
                progress = progress,
                alpha = handleVisibilityAlpha,
                offsetXPx = handleHitLeftPx,
                drawerWidthPx = drawerWidthPx,
                onDragDelta = ::applyDragDelta,
                onDragSettled = ::settleAfterDrag,
                onToggleTap = {
                    val targetExpanded = drawerProgress.value < 0.5f
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    currentOnExpandedChange(targetExpanded)
                    scope.launch {
                        drawerProgress.animateTo(
                            targetValue = if (targetExpanded) 1f else 0f,
                            animationSpec = spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                        )
                    }
                },
                modifier = Modifier.align(BiasAlignment(horizontalBias = -1f, verticalBias = HANDLE_VERTICAL_BIAS)),
            )
        }

        // Layer 7: Invisible left-edge swipe-right zone in full-width mode to slide the glass panel away smoothly.
        if (isFullWidthDrawer && progress > 0.85f) {
            FullWidthCollapseEdgeZone(
                drawerWidthPx = drawerWidthPx,
                onDragDelta = ::applyDragDelta,
                onDragSettled = ::settleAfterDrag,
                modifier = Modifier.align(BiasAlignment(horizontalBias = -1f, verticalBias = HANDLE_VERTICAL_BIAS)),
            )
        }
    }
}

@Composable
private fun FullWidthCollapseEdgeZone(
    drawerWidthPx: Float,
    onDragDelta: (Float) -> Unit,
    onDragSettled: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)
    val currentOnDragSettled by rememberUpdatedState(onDragSettled)
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    Box(
        modifier =
            modifier
                .width(FULL_WIDTH_EDGE_SWIPE_WIDTH)
                .height(HANDLE_HIT_HEIGHT)
                .systemGestureExclusion()
                .onGloballyPositioned { coords = it }
                .pointerInput(drawerWidthPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startLayout = coords ?: return@awaitEachGesture
                        val startRoot = startLayout.localToRoot(down.position)
                        var lastRootX = startRoot.x
                        var draggingRight = false
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, startRoot)

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (draggingRight) change.consume()
                                break
                            }
                            val activeLayout = coords ?: break
                            val curRoot = activeLayout.localToRoot(change.position)
                            val stepX = curRoot.x - lastRootX
                            val netX = curRoot.x - startRoot.x
                            val netY = curRoot.y - startRoot.y
                            tracker.addPosition(change.uptimeMillis, curRoot)

                            if (!draggingRight && hypot(netX, netY) > touchSlop) {
                                if (netX > 0f && abs(netX) >= abs(netY) * 0.8f) {
                                    draggingRight = true
                                } else {
                                    break
                                }
                            }
                            if (draggingRight) {
                                change.consume()
                                currentOnDragDelta(stepX)
                            }
                            lastRootX = curRoot.x
                        }

                        if (draggingRight) {
                            currentOnDragSettled(tracker.calculateVelocity().x)
                        }
                    }
                },
    )
}

@Composable
private fun DrawerBackdropBlurLayer(
    stageLayer: GraphicsLayer,
    drawerLeftPx: Float,
    cornerRadiusDp: Dp,
) {
    val density = LocalDensity.current
    val blurRadiusPx = remember(density) { with(density) { DRAWER_BLUR_RADIUS.toPx() } }
    val blurEffect =
        remember(blurRadiusPx) {
            BlurEffect(
                radiusX = blurRadiusPx,
                radiusY = blurRadiusPx,
                edgeTreatment = TileMode.Clamp,
            )
        }
    val cornerPx = with(density) { cornerRadiusDp.toPx() }
    val clipPath = remember { Path() }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .drawWithContent {
                    val clampedLeft = drawerLeftPx.coerceIn(0f, size.width)
                    if (clampedLeft < size.width) {
                        clipPath.reset()
                        clipPath.addRoundRect(
                            RoundRect(
                                left = clampedLeft,
                                top = 0f,
                                right = size.width,
                                bottom = size.height,
                                topLeftCornerRadius = CornerRadius(cornerPx, cornerPx),
                                bottomLeftCornerRadius = CornerRadius(cornerPx, cornerPx),
                            ),
                        )
                        clipPath(clipPath) {
                            this@drawWithContent.drawContent()
                        }
                    }
                },
    ) {
        Canvas(
            modifier =
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        renderEffect = blurEffect
                    },
        ) {
            if (stageLayer.size.width > 0 && stageLayer.size.height > 0) {
                drawLayer(stageLayer)
            }
        }
    }
}

@Composable
private fun DrawerPullHandle(
    progress: Float,
    alpha: Float,
    offsetXPx: Float,
    drawerWidthPx: Float,
    onDragDelta: (Float) -> Unit,
    onDragSettled: (Float) -> Unit,
    onToggleTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val currentOnDragDelta by rememberUpdatedState(onDragDelta)
    val currentOnDragSettled by rememberUpdatedState(onDragSettled)
    val currentOnToggleTap by rememberUpdatedState(onToggleTap)
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    val pulseTransition = rememberInfiniteTransition(label = "drawerHandleGlow")
    val glowAlpha by pulseTransition.animateFloat(
        initialValue = 0.34f,
        targetValue = 0.72f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = HANDLE_GLOW_DURATION_MS),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "drawerHandleGlowAlpha",
    )

    val label = if (progress > 0.5f) "收起聊天面板" else "展开聊天面板"
    val borderAlpha = if (progress < 0.1f) glowAlpha else 0.45f
    val borderBrush =
        Brush.verticalGradient(
            listOf(
                TavernPalette.PurpleSoft.copy(alpha = borderAlpha),
                TavernPalette.Gold.copy(alpha = borderAlpha * 0.75f),
                TavernPalette.PurpleSoft.copy(alpha = borderAlpha * 0.85f),
            ),
        )

    Box(
        modifier =
            modifier
                .offset { IntOffset(x = offsetXPx.roundToInt(), y = 0) }
                .width(HANDLE_HIT_WIDTH)
                .height(HANDLE_HIT_HEIGHT)
                .systemGestureExclusion()
                .onGloballyPositioned { coords = it }
                .graphicsLayer { this.alpha = alpha }
                .semantics {
                    contentDescription = label
                    role = Role.Button
                }
                .pointerInput(drawerWidthPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startLayout = coords ?: return@awaitEachGesture
                        val startRoot = startLayout.localToRoot(down.position)
                        var lastRootX = startRoot.x
                        var totalDistance = 0f
                        var horizontalDragging = false
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, startRoot)

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val activeLayout = coords ?: break
                            val curRoot = activeLayout.localToRoot(change.position)
                            val stepX = curRoot.x - lastRootX
                            val netX = curRoot.x - startRoot.x
                            val netY = curRoot.y - startRoot.y
                            totalDistance += hypot(stepX, curRoot.y - startRoot.y)
                            tracker.addPosition(change.uptimeMillis, curRoot)

                            if (!horizontalDragging && hypot(netX, netY) > touchSlop) {
                                if (abs(netX) >= abs(netY) * 0.65f) {
                                    horizontalDragging = true
                                } else {
                                    break
                                }
                            }
                            if (horizontalDragging) {
                                change.consume()
                                currentOnDragDelta(stepX)
                            }
                            lastRootX = curRoot.x
                        }

                        if (horizontalDragging) {
                            currentOnDragSettled(tracker.calculateVelocity().x)
                        } else if (totalDistance <= touchSlop * 1.5f) {
                            currentOnToggleTap()
                        }
                    }
                },
        contentAlignment = Alignment.CenterEnd,
    ) {
        Box(
            modifier =
                Modifier
                    .width(HANDLE_TAB_WIDTH)
                    .height(HANDLE_TAB_HEIGHT)
                    .clip(HANDLE_TAB_SHAPE)
                    .background(brush = HANDLE_TAB_BG_BRUSH, shape = HANDLE_TAB_SHAPE)
                    .border(width = 1.dp, brush = borderBrush, shape = HANDLE_TAB_SHAPE),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .width(2.5.dp)
                            .height(26.dp)
                            .clip(CircleShape)
                            .background(TavernPalette.PurpleSoft.copy(alpha = 0.72f)),
                )
                TavernGlyph(
                    name = TavernGlyphName.Back,
                    tint = TavernPalette.TextPrimary,
                    strokeWidth = 1.8.dp,
                    modifier =
                        Modifier
                            .size(11.dp)
                            .graphicsLayer {
                                rotationZ = 180f * progress
                            },
                )
            }
        }
    }
}

private fun computeDrawerWidth(
    screenWidthDp: Dp,
    isLandscape: Boolean,
): Dp =
    when {
        isLandscape -> LANDSCAPE_DRAWER_WIDTH.coerceAtMost(screenWidthDp * LANDSCAPE_MAX_FRACTION)
        screenWidthDp >= WIDE_PORTRAIT_MIN_WIDTH ->
            (screenWidthDp * WIDE_PORTRAIT_FRACTION).coerceIn(MIN_WIDE_DRAWER_WIDTH, MAX_WIDE_DRAWER_WIDTH)
        else -> screenWidthDp
    }

private fun computePortraitShift(
    screenWidthDp: Dp,
    drawerWidthDp: Dp,
    progress: Float,
): Dp {
    val exposedLeftDp = (screenWidthDp - drawerWidthDp).coerceAtLeast(0.dp)
    val fullShiftDp =
        when {
            exposedLeftDp >= WIDE_EXPOSED_STAGE_WIDTH -> -(drawerWidthDp / 2f)
            exposedLeftDp >= MIN_EXPOSED_STAGE_WIDTH -> -(drawerWidthDp * PORTRAIT_SHIFT_FRACTION)
            else -> 0.dp
        }
    return fullShiftDp * progress
}

private fun resolveTargetExpanded(
    currentProgress: Float,
    wasExpanded: Boolean,
    velocityX: Float,
): Boolean =
    when {
        velocityX < -FLING_VELOCITY_THRESHOLD_PX -> true
        velocityX > FLING_VELOCITY_THRESHOLD_PX -> false
        wasExpanded -> currentProgress >= COLLAPSE_KEEP_OPEN_THRESHOLD
        else -> currentProgress > EXPAND_OPEN_THRESHOLD
    }

private const val PROGRESS_SETTLE_EPSILON = 0.001f
private const val BLUR_VISIBLE_EPSILON = 0.002f
private const val PURE_STAGE_TOUCH_THRESHOLD = 0.05f
private const val LANDSCAPE_MAX_FRACTION = 0.68f
private const val WIDE_PORTRAIT_FRACTION = 0.65f
private const val PORTRAIT_SHIFT_FRACTION = 0.22f
private const val HANDLE_VERTICAL_BIAS = 0.16f
private const val HANDLE_GLOW_DURATION_MS = 2200
private const val BLUR_CAPTURE_CYCLE_MS = 1000
private const val STAGE_ENTER_DURATION_MS = 320
private const val FLING_VELOCITY_THRESHOLD_PX = 650f
private const val COLLAPSE_KEEP_OPEN_THRESHOLD = 0.72f
private const val EXPAND_OPEN_THRESHOLD = 0.22f

private val LANDSCAPE_DRAWER_WIDTH = 420.dp
private val WIDE_PORTRAIT_MIN_WIDTH = 600.dp
private val MIN_WIDE_DRAWER_WIDTH = 360.dp
private val MAX_WIDE_DRAWER_WIDTH = 460.dp
private val FULL_WIDTH_TOLERANCE = 8.dp
private val WIDE_EXPOSED_STAGE_WIDTH = 180.dp
private val MIN_EXPOSED_STAGE_WIDTH = 30.dp
private val DRAWER_CORNER_RADIUS = 24.dp
private val DRAWER_BLUR_RADIUS = 26.dp
private val STAGE_BACK_BUTTON_SIZE = 38.dp
private val HANDLE_TAB_WIDTH = 26.dp
private val HANDLE_TAB_HEIGHT = 82.dp
private val HANDLE_HIT_WIDTH = 48.dp
private val HANDLE_HIT_HEIGHT = 148.dp
private val FULL_WIDTH_EDGE_SWIPE_WIDTH = 22.dp

private val HANDLE_TAB_SHAPE = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp)

private val GLASS_TINT_BLUR_BRUSH =
    Brush.verticalGradient(
        listOf(Color(0x3B130B22), Color(0x4D0C0717)),
    )
private val GLASS_TINT_FALLBACK_BRUSH =
    Brush.verticalGradient(
        listOf(Color(0xDB160E24), Color(0xE80D0718)),
    )
private val GLASS_SHEEN_BRUSH =
    Brush.verticalGradient(
        listOf(Color(0x18FFFFFF), Color(0x04FFFFFF), Color(0x00FFFFFF)),
    )
private val GLASS_LEFT_EDGE_BRUSH =
    Brush.verticalGradient(
        listOf(
            Color.Transparent,
            Color(0x5CD8B4FE),
            Color(0x42FFCE8A),
            Color(0x4AD8B4FE),
            Color.Transparent,
        ),
    )
private val HANDLE_TAB_BG_BRUSH =
    Brush.verticalGradient(
        listOf(Color(0xBA221536), Color(0xBA130A20)),
    )
