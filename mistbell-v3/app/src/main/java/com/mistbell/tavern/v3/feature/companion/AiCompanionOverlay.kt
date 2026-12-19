@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "MatchingDeclarationName",
    "MaxLineLength",
    "NestedBlockDepth",
    "ReturnCount",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "ktlint:standard:argument-list-wrapping",
    "ktlint:standard:max-line-length",
    "ktlint:standard:multiline-expression-wrapping",
)

package com.mistbell.tavern.v3.feature.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.security.ChatCredentialStore
import com.mistbell.tavern.v3.feature.chat.ChatFinishReason
import com.mistbell.tavern.v3.feature.chat.ChatGenerationOptions
import com.mistbell.tavern.v3.feature.chat.ChatGenerationPreferences
import com.mistbell.tavern.v3.feature.chat.ChatRequestClientCoordinator
import com.mistbell.tavern.v3.feature.chat.ChatStreamFailure
import com.mistbell.tavern.v3.feature.chat.ChatStreamObserver
import com.mistbell.tavern.v3.feature.chat.ChatTokenUsage
import com.mistbell.tavern.v3.feature.chat.PromptMessage
import com.mistbell.tavern.v3.feature.chat.PromptRole
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Process-local bridge letting ChatScreen drive live companion reactions without tight coupling. */
object AiCompanionSignals {
    var isUserTyping by mutableStateOf(false)
    var isAiGenerating by mutableStateOf(false)
    var hideForPureStage by mutableStateOf(false)
    var lastReplyCompletedSeq by mutableIntStateOf(0)
    var recentContextSnippet by mutableStateOf("")
}

private enum class CompanionMood {
    IDLE,
    PEEKING,
    THINKING,
    HAPPY,
    SLEEPY,
    DRAGGED,
}

private data class DecodedCompanionArt(
    val image: ImageBitmap,
    val hasAlphaBackdrop: Boolean,
)

/**
 * Floating draggable AI companion mini-portrait hosted at app level.
 *
 * Automatically yields when the user is viewing a full-screen standing portrait, and stays active
 * over the session list, frosted chat drawer and settings screens.
 */
@Composable
fun AiCompanionOverlay(
    onOpenConfig: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val store = remember(context) { AiCompanionStore(context.filesDir) }
    val revision = AiCompanionRevision.value

    val config by produceState(initialValue = store.load(), key1 = revision) {
        value = withContext(Dispatchers.IO) { store.load() }
    }

    val decodedArt by produceState<DecodedCompanionArt?>(null, config.imageFileName, revision) {
        value =
            withContext(Dispatchers.IO) {
                val bytes = store.loadImageBytes(config.imageFileName) ?: return@withContext null
                decodeCompanionArt(bytes)
            }
    }

    val shouldShow = config.enabled && !AiCompanionSignals.hideForPureStage
    var minimized by remember { mutableStateOf(false) }
    var menuVisible by remember { mutableStateOf(false) }
    var speechText by remember { mutableStateOf<String?>(null) }
    var speechSeq by remember { mutableIntStateOf(0) }
    var thinkingRequestInFlight by remember { mutableStateOf(false) }
    var lastLineIndex by remember { mutableIntStateOf(-1) }
    var lastInteractionMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var dragging by remember { mutableStateOf(false) }
    var isRecentHappy by remember { mutableStateOf(false) }
    var isSleepy by remember { mutableStateOf(false) }

    val posX = remember { Animatable(0f) }
    val posY = remember { Animatable(0f) }
    var positionInitialized by remember { mutableStateOf(false) }
    val swingDeg = remember { Animatable(0f) }
    val hopY = remember { Animatable(0f) }
    val popScale = remember { Animatable(1f) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    fun showSpeech(line: String) {
        speechText = line
        speechSeq += 1
        lastInteractionMs = System.currentTimeMillis()
        isSleepy = false
    }

    fun triggerHop() {
        scope.launch {
            launch {
                popScale.snapTo(1.12f)
                popScale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 420f))
            }
            hopY.animateTo(-18f, tween(115, easing = FastOutSlowInEasing))
            hopY.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 420f))
        }
    }

    fun pickLocalLine(kind: CompanionLineKind): String {
        val pool = buildCompanionLines(config, kind)
        val nextIdx =
            if (pool.size <= 1) {
                0
            } else {
                var idx = (lastLineIndex + 1) % pool.size
                if (idx == lastLineIndex) idx = (idx + 1) % pool.size
                idx
            }
        lastLineIndex = nextIdx
        return pool[nextIdx]
    }

    fun triggerAiThought() {
        if (thinkingRequestInFlight) return
        menuVisible = false
        if (!config.aiThoughtEnabled) {
            showSpeech(pickLocalLine(CompanionLineKind.TAP))
            triggerHop()
            return
        }
        thinkingRequestInFlight = true
        showSpeech("让我想想……")
        scope.launch {
            val aiLine =
                requestShortAiThought(
                    context = context,
                    personaName = config.displayName,
                    personaPrompt = config.persona?.promptDefinition().orEmpty(),
                    situation =
                        buildString {
                            append("你现在是一个常驻在手机界面角落的迷你拟人化 AI 桌宠小立绘。")
                            val snippet = AiCompanionSignals.recentContextSnippet.trim()
                            if (snippet.isNotEmpty()) {
                                append("用户刚刚聊到的内容片段：$snippet。")
                            }
                            append("请用符合你性格的语气，自然地说一句 18 字以内的随口心里话或贴心吐槽。")
                        },
                )
            thinkingRequestInFlight = false
            showSpeech(aiLine ?: pickLocalLine(CompanionLineKind.TAP))
            triggerHop()
        }
    }

    // Auto-dismiss speech bubble after a short pause.
    LaunchedEffect(speechSeq) {
        if (speechText != null && !thinkingRequestInFlight) {
            delay(SPEECH_AUTO_HIDE_MS)
            speechText = null
        }
    }

    // Transition to sleepy mood after idle timeout when nothing is active.
    LaunchedEffect(lastInteractionMs, AiCompanionSignals.isUserTyping, AiCompanionSignals.isAiGenerating, shouldShow) {
        isSleepy = false
        if (!shouldShow || AiCompanionSignals.isUserTyping || AiCompanionSignals.isAiGenerating) return@LaunchedEffect
        delay(IDLE_SLEEP_DELAY_MS)
        if (!AiCompanionSignals.isUserTyping && !AiCompanionSignals.isAiGenerating && !dragging) {
            isSleepy = true
        }
    }

    // Celebrate when an AI chat reply completes.
    val replySeq = AiCompanionSignals.lastReplyCompletedSeq
    LaunchedEffect(replySeq) {
        if (replySeq > 0 && shouldShow) {
            isRecentHappy = true
            isSleepy = false
            triggerHop()
            if (!minimized) {
                showSpeech(pickLocalLine(CompanionLineKind.REPLY_DONE))
            }
            delay(HAPPY_STATE_MS)
            isRecentHappy = false
        }
    }

    val mood =
        when {
            dragging -> CompanionMood.DRAGGED
            AiCompanionSignals.isAiGenerating || thinkingRequestInFlight -> CompanionMood.THINKING
            AiCompanionSignals.isUserTyping -> CompanionMood.PEEKING
            isRecentHappy -> CompanionMood.HAPPY
            isSleepy -> CompanionMood.SLEEPY
            else -> CompanionMood.IDLE
        }

    val currentOnOpenConfig by rememberUpdatedState(onOpenConfig)

    AnimatedVisibility(
        visible = shouldShow,
        enter = fadeIn(tween(220)) + scaleIn(initialScale = 0.85f, animationSpec = tween(220)),
        exit = fadeOut(tween(180)) + scaleOut(targetScale = 0.85f, animationSpec = tween(180)),
        modifier = modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val statusTopPx = WindowInsets.statusBars.getTop(density).toFloat()
            val navBottomPx = WindowInsets.navigationBars.getBottom(density).toFloat()
            val widgetSizeDp = if (minimized) MINIMIZED_DOT_SIZE else COMPANION_WIDGET_SIZE
            val widgetSizePx = with(density) { widgetSizeDp.toPx() }
            val edgeMarginPx = with(density) { EDGE_MARGIN.toPx() }
            val screenWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(widgetSizePx + 1f)
            val screenHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(widgetSizePx + 1f)

            val minX = edgeMarginPx
            val maxX = (screenWidthPx - widgetSizePx - edgeMarginPx).coerceAtLeast(minX)
            val minY = statusTopPx + with(density) { TOP_SAFE_EXTRA.toPx() }
            val maxY = (screenHeightPx - navBottomPx - widgetSizePx - with(density) { BOTTOM_SAFE_EXTRA.toPx() })
                .coerceAtLeast(minY)

            LaunchedEffect(maxX, maxY, minimized) {
                if (!positionInitialized) {
                    posX.snapTo(maxX)
                    posY.snapTo((minY + (maxY - minY) * DEFAULT_VERTICAL_FRACTION).coerceIn(minY, maxY))
                    positionInitialized = true
                } else {
                    val snappedX = if (posX.value + widgetSizePx / 2f < screenWidthPx / 2f) minX else maxX
                    posX.snapTo(snappedX.coerceIn(minX, maxX))
                    posY.snapTo(posY.value.coerceIn(minY, maxY))
                }
            }

            val isDockedRight = posX.value + widgetSizePx / 2f >= screenWidthPx / 2f
            val floatTransition = rememberInfiniteTransition(label = "companionFloat")
            val floatOffsetDp by floatTransition.animateFloat(
                initialValue = -3f,
                targetValue = 3f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = FLOAT_CYCLE_MS, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                label = "companionFloatY",
            )
            val blinkPhase by floatTransition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = BLINK_CYCLE_MS),
                        repeatMode = RepeatMode.Restart,
                    ),
                label = "companionBlink",
            )

            // Speech bubble floating cleanly beside the companion without clipping off screen.
            val activeSpeech = speechText
            if (!minimized && activeSpeech != null) {
                val bubbleWidthPx = with(density) { BUBBLE_MAX_WIDTH.toPx() }
                val bubbleX =
                    if (isDockedRight) {
                        (posX.value - bubbleWidthPx - with(density) { 6.dp.toPx() }).coerceAtLeast(edgeMarginPx)
                    } else {
                        (posX.value + widgetSizePx + with(density) { 6.dp.toPx() })
                            .coerceAtMost((screenWidthPx - bubbleWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx))
                    }
                val bubbleY = (posY.value - with(density) { 8.dp.toPx() }).coerceIn(minY, maxY)
                Box(
                    modifier =
                        Modifier
                            .offset { IntOffset(bubbleX.roundToInt(), bubbleY.roundToInt()) }
                            .width(BUBBLE_MAX_WIDTH),
                    contentAlignment = if (isDockedRight) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    CompanionSpeechBubble(
                        speakerName = config.displayName,
                        text = activeSpeech,
                        modifier = Modifier.widthIn(max = BUBBLE_MAX_WIDTH),
                    )
                }
            }

            // Compact action menu toggled via long press.
            if (menuVisible && !minimized) {
                val menuWidthPx = with(density) { MENU_ESTIMATED_WIDTH.toPx() }
                val menuX =
                    if (isDockedRight) {
                        (posX.value - menuWidthPx - with(density) { 8.dp.toPx() }).coerceAtLeast(edgeMarginPx)
                    } else {
                        (posX.value + widgetSizePx + with(density) { 8.dp.toPx() })
                            .coerceAtMost((screenWidthPx - menuWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx))
                    }
                val menuY = (posY.value + with(density) { 8.dp.toPx() }).coerceIn(minY, maxY)
                Box(
                    modifier =
                        Modifier
                            .offset { IntOffset(menuX.roundToInt(), menuY.roundToInt()) }
                            .width(MENU_ESTIMATED_WIDTH),
                    contentAlignment = if (isDockedRight) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    CompanionQuickMenu(
                        onThought = ::triggerAiThought,
                        onConfigure = {
                            menuVisible = false
                            currentOnOpenConfig()
                        },
                        onMinimize = {
                            menuVisible = false
                            speechText = null
                            minimized = true
                        },
                        onDismiss = { menuVisible = false },
                    )
                }
            }

            // The draggable companion body itself.
            val peekTilt = if (mood == CompanionMood.PEEKING) (if (isDockedRight) -6f else 6f) else 0f
            val floatPx = if (dragging) 0f else with(density) { floatOffsetDp.dp.toPx() }
            Box(
                modifier =
                    Modifier
                        .offset {
                            IntOffset(
                                x = posX.value.roundToInt(),
                                y = (posY.value + floatPx + hopY.value).roundToInt(),
                            )
                        }
                        .size(widgetSizeDp)
                        .onGloballyPositioned { coords = it }
                        .graphicsLayer {
                            rotationZ = swingDeg.value + peekTilt
                            scaleX = popScale.value
                            scaleY = popScale.value
                            transformOrigin = TransformOrigin(0.5f, 0.15f)
                        }
                        .pointerInput(minimized, minX, maxX, minY, maxY) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = true)
                                val startLayout = coords ?: return@awaitEachGesture
                                val startRoot = startLayout.localToRoot(down.position)
                                var lastRoot = startRoot
                                var moved = false
                                var longPressTriggered = false
                                val longPressJob =
                                    scope.launch {
                                        delay(LONG_PRESS_MS)
                                        if (!moved) {
                                            longPressTriggered = true
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            if (minimized) {
                                                minimized = false
                                            } else {
                                                menuVisible = !menuVisible
                                            }
                                        }
                                    }

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) {
                                            change.consume()
                                            break
                                        }
                                        val activeLayout = coords ?: break
                                        val curRoot = activeLayout.localToRoot(change.position)
                                        val stepX = curRoot.x - lastRoot.x
                                        val stepY = curRoot.y - lastRoot.y
                                        val netDist = hypot(curRoot.x - startRoot.x, curRoot.y - startRoot.y)
                                        if (!moved && netDist > touchSlop) {
                                            moved = true
                                            dragging = true
                                            menuVisible = false
                                            longPressJob.cancel()
                                        }
                                        if (moved) {
                                            change.consume()
                                            val nextX = (posX.value + stepX).coerceIn(minX, maxX)
                                            val nextY = (posY.value + stepY).coerceIn(minY, maxY)
                                            val targetSwing = (-stepX * 0.45f).coerceIn(-18f, 18f)
                                            scope.launch {
                                                posX.snapTo(nextX)
                                                posY.snapTo(nextY)
                                                swingDeg.snapTo(targetSwing)
                                            }
                                        }
                                        lastRoot = curRoot
                                    }
                                } finally {
                                    longPressJob.cancel()
                                    dragging = false
                                }

                                if (moved) {
                                    val snapTargetX =
                                        if (posX.value + widgetSizePx / 2f < screenWidthPx / 2f) minX else maxX
                                    scope.launch {
                                        launch {
                                            posX.animateTo(
                                                snapTargetX,
                                                spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
                                            )
                                        }
                                        launch {
                                            swingDeg.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 320f))
                                        }
                                    }
                                } else if (!longPressTriggered) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (minimized) {
                                        minimized = false
                                        triggerHop()
                                        showSpeech(pickLocalLine(CompanionLineKind.WAKE))
                                    } else {
                                        menuVisible = false
                                        triggerHop()
                                        showSpeech(pickLocalLine(CompanionLineKind.TAP))
                                    }
                                }
                            }
                        },
                contentAlignment = Alignment.Center,
            ) {
                if (minimized) {
                    MinimizedCompanionOrb()
                } else {
                    CompanionAvatarBody(
                        art = decodedArt,
                        displayName = config.displayName,
                        mood = mood,
                        blinkPhase = blinkPhase,
                    )
                    CompanionMoodBadge(
                        mood = mood,
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }
            }
        }
    }
}

@Composable
private fun CompanionAvatarBody(
    art: DecodedCompanionArt?,
    displayName: String,
    mood: CompanionMood,
    blinkPhase: Float,
) {
    val thinkingRing = mood == CompanionMood.THINKING
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (art != null) {
            if (art.hasAlphaBackdrop) {
                // Transparent Q-version standing cutout floats freely with a soft ground glow.
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush =
                            Brush.radialGradient(
                                colors =
                                    listOf(
                                        (if (thinkingRing) TavernPalette.Gold else TavernPalette.Purple)
                                            .copy(alpha = 0.28f),
                                        Color.Transparent,
                                    ),
                                center = Offset(size.width / 2f, size.height * 0.85f),
                                radius = size.width * 0.46f,
                            ),
                        radius = size.width * 0.46f,
                        center = Offset(size.width / 2f, size.height * 0.85f),
                    )
                }
                Image(
                    bitmap = art.image,
                    contentDescription = displayName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // Opaque image or card portrait framed inside a glowing tavern medallion.
                val borderBrush =
                    if (thinkingRing) {
                        Brush.linearGradient(listOf(TavernPalette.Gold, TavernPalette.PurpleSoft))
                    } else {
                        Brush.linearGradient(listOf(TavernPalette.PurpleSoft.copy(alpha = 0.78f), TavernPalette.Gold))
                    }
                Box(
                    modifier =
                        Modifier
                            .size(OPAQUE_BADGE_SIZE)
                            .clip(CircleShape)
                            .background(TavernPalette.DeepGrape)
                            .border(1.8.dp, borderBrush, CircleShape),
                ) {
                    Image(
                        bitmap = art.image,
                        contentDescription = displayName,
                        contentScale = ContentScale.Crop,
                        alignment = BiasAlignment(0f, -0.25f),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        } else {
            DefaultSpiritSprite(mood = mood, blinkPhase = blinkPhase)
        }
    }
}

@Composable
private fun DefaultSpiritSprite(
    mood: CompanionMood,
    blinkPhase: Float,
) {
    val isBlinking = blinkPhase > 0.94f
    Canvas(modifier = Modifier.size(DEFAULT_SPRITE_SIZE)) {
        val c = Offset(size.width / 2f, size.height * 0.54f)
        val r = size.minDimension * 0.34f

        // Outer ambient halo.
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(TavernPalette.Purple.copy(alpha = 0.42f), Color.Transparent),
                    center = c,
                    radius = size.minDimension * 0.50f,
                ),
            radius = size.minDimension * 0.50f,
            center = c,
        )

        // Glowing spirit orb body.
        drawCircle(
            brush =
                Brush.linearGradient(
                    colors = listOf(Color(0xFFB794F6), Color(0xFF6D28D9)),
                    start = Offset(c.x - r, c.y - r),
                    end = Offset(c.x + r, c.y + r),
                ),
            radius = r,
            center = c,
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.32f),
            radius = r,
            center = c,
            style = Stroke(width = 1.4.dp.toPx()),
        )

        // Little golden bell charm floating above head.
        val bellCenter = Offset(c.x, c.y - r - 5.dp.toPx())
        drawCircle(color = TavernPalette.Gold, radius = 4.dp.toPx(), center = bellCenter)

        // Expressive eyes.
        val eyeY = c.y - r * 0.05f
        val eyeOffsetX = r * 0.34f
        drawSpiritEyes(
            center = c,
            eyeY = eyeY,
            eyeOffsetX = eyeOffsetX,
            mood = mood,
            isBlinking = isBlinking,
        )

        // Soft rosy cheeks.
        val cheekColor = Color(0xFFFF85B3).copy(alpha = 0.45f)
        drawCircle(cheekColor, radius = r * 0.14f, center = Offset(c.x - eyeOffsetX * 1.35f, eyeY + r * 0.24f))
        drawCircle(cheekColor, radius = r * 0.14f, center = Offset(c.x + eyeOffsetX * 1.35f, eyeY + r * 0.24f))
    }
}

private fun DrawScope.drawSpiritEyes(
    center: Offset,
    eyeY: Float,
    eyeOffsetX: Float,
    mood: CompanionMood,
    isBlinking: Boolean,
) {
    val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
    when {
        mood == CompanionMood.SLEEPY || isBlinking -> {
            val half = 3.5.dp.toPx()
            drawLine(Color.White, Offset(center.x - eyeOffsetX - half, eyeY), Offset(center.x - eyeOffsetX + half, eyeY), stroke.width, StrokeCap.Round)
            drawLine(Color.White, Offset(center.x + eyeOffsetX - half, eyeY), Offset(center.x + eyeOffsetX + half, eyeY), stroke.width, StrokeCap.Round)
        }
        mood == CompanionMood.HAPPY -> {
            val arcW = 7.dp.toPx()
            val arcH = 5.dp.toPx()
            drawArc(
                color = Color.White,
                startAngle = 200f,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = Offset(center.x - eyeOffsetX - arcW / 2f, eyeY - arcH / 2f),
                size = Size(arcW, arcH),
                style = stroke,
            )
            drawArc(
                color = Color.White,
                startAngle = 200f,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = Offset(center.x + eyeOffsetX - arcW / 2f, eyeY - arcH / 2f),
                size = Size(arcW, arcH),
                style = stroke,
            )
        }
        else -> {
            val eyeR = 2.7.dp.toPx()
            drawCircle(Color.White, radius = eyeR, center = Offset(center.x - eyeOffsetX, eyeY))
            drawCircle(Color.White, radius = eyeR, center = Offset(center.x + eyeOffsetX, eyeY))
        }
    }
}

@Composable
private fun CompanionMoodBadge(
    mood: CompanionMood,
    modifier: Modifier = Modifier,
) {
    val badge =
        when (mood) {
            CompanionMood.PEEKING -> "?"
            CompanionMood.THINKING -> "···"
            CompanionMood.SLEEPY -> "Zzz"
            CompanionMood.HAPPY -> "✦"
            else -> null
        } ?: return
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .background(Color(0xD91F1432))
                .border(1.dp, TavernPalette.Gold.copy(alpha = 0.55f), CircleShape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = badge,
            color = TavernPalette.Gold,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun MinimizedCompanionOrb() {
    Box(
        modifier =
            Modifier
                .size(MINIMIZED_DOT_SIZE)
                .clip(CircleShape)
                .background(Brush.radialGradient(listOf(TavernPalette.PurpleSoft, TavernPalette.PurpleDeep)))
                .border(1.2.dp, TavernPalette.Gold.copy(alpha = 0.72f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "✦", color = Color.White, fontSize = 11.sp)
    }
}

@Composable
private fun CompanionSpeechBubble(
    speakerName: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            modifier
                .clip(shape)
                .background(BUBBLE_BG_BRUSH)
                .border(1.dp, TavernPalette.PurpleSoft.copy(alpha = 0.42f), shape)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = speakerName,
            color = TavernPalette.Gold,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = text,
            color = TavernPalette.TextPrimary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CompanionQuickMenu(
    onThought: () -> Unit,
    onConfigure: () -> Unit,
    onMinimize: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(Color(0xE6160D26))
                .border(1.dp, TavernPalette.BorderStrong, shape)
                .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        QuickMenuChip(label = "心声", onClick = onThought)
        QuickMenuChip(label = "设置", onClick = onConfigure)
        QuickMenuChip(label = "收边", onClick = onMinimize)
        QuickMenuChip(label = "×", onClick = onDismiss)
    }
}

@Composable
private fun QuickMenuChip(
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(CircleShape)
                .background(TavernPalette.GlassStrong)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = TavernPalette.TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

private enum class CompanionLineKind {
    TAP,
    WAKE,
    REPLY_DONE,
}

private fun buildCompanionLines(
    config: AiCompanionConfig,
    kind: CompanionLineKind,
): List<String> {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val personaLines = config.persona?.openingLines().orEmpty()
    val timeLine =
        when (hour) {
            in 0..5 -> "夜深啦，别聊太晚哦~"
            in 6..10 -> "早安呀，今天想听什么故事？"
            in 11..13 -> "中午好，记得休息一下~"
            in 18..23 -> "晚上好，酒馆的灯为你亮着呢。"
            else -> "我一直在这儿陪着你哦。"
        }
    return when (kind) {
        CompanionLineKind.WAKE -> listOf("呼哇…我没睡着！找我吗？", "唔？刚才打了个小盹~", timeLine)
        CompanionLineKind.REPLY_DONE -> listOf("回复写好啦，快看看~", "这段剧情好有意思！", "接下去要怎么回呢？")
        CompanionLineKind.TAP ->
            (personaLines + listOf("戳我干嘛呀~", "长按我可以换小立绘和角色卡哦！", timeLine, "拖我到别处也可以~"))
                .distinct()
    }
}

private fun decodeCompanionArt(bytes: ByteArray): DecodedCompanionArt? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > COMPANION_DECODE_PX || bounds.outHeight / sample > COMPANION_DECODE_PX) {
            sample *= 2
        }
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val hasAlpha = detectCompanionAlpha(raw)
        val finalBmp = if (hasAlpha) trimCompanionMargins(raw) else raw
        DecodedCompanionArt(image = finalBmp.asImageBitmap(), hasAlphaBackdrop = hasAlpha)
    }.getOrNull()

private fun detectCompanionAlpha(bmp: Bitmap): Boolean {
    if (!bmp.hasAlpha() || bmp.width < 8 || bmp.height < 8) return false
    val w = bmp.width - 1
    val h = bmp.height - 1
    val corners =
        intArrayOf(
            bmp.getPixel(0, 0),
            bmp.getPixel(w, 0),
            bmp.getPixel(0, h),
            bmp.getPixel(w, h),
            bmp.getPixel(w / 2, 0),
            bmp.getPixel(0, h / 2),
            bmp.getPixel(w, h / 2),
        )
    return corners.count { (it ushr 24) < 24 } >= 3
}

private fun trimCompanionMargins(src: Bitmap): Bitmap {
    val w = src.width
    val h = src.height
    val pixels = IntArray(w * h)
    src.getPixels(pixels, 0, w, 0, 0, w, h)
    var top = h
    var bottom = -1
    var left = w
    var right = -1
    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) {
            if ((pixels[row + x] ushr 24) > 12) {
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
    }
    if (bottom < top || right < left) return src
    return runCatching {
        Bitmap.createBitmap(src, left, top, right - left + 1, bottom - top + 1)
    }.getOrDefault(src)
}

/**
 * Fires a lightweight, low-token one-shot prompt using the app's configured chat API so either the
 * floating companion or the full-screen stage portrait can speak an in-character inner thought.
 */
internal suspend fun requestShortAiThought(
    context: Context,
    personaName: String,
    personaPrompt: String,
    situation: String,
): String? =
    withContext(Dispatchers.IO) {
        val settings = context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        val baseUrl =
            settings.getString("chat_api_base_url", "https://api.odys.work/v1") ?: "https://api.odys.work/v1"
        val modelId = settings.getString("chat_model_id", "") ?: ""
        val prefs = ChatGenerationPreferences(settings)
        val credStore = ChatCredentialStore(context)
        val apiKey = prefs.credentialHandle?.let(credStore::resolve).orEmpty()
        if (modelId.isBlank() || apiKey.isBlank()) return@withContext null

        val configuration =
            runCatching {
                ChatRequestClientCoordinator(
                    memoryCredentialStore = AndroidKeystoreMemoryCredentialStore(context.applicationContext),
                    settings = settings,
                    setStatus = {},
                ).create(
                    baseUrl = baseUrl,
                    modelId = modelId,
                    apiKey = apiKey,
                    memoryBaseUrl = "",
                    memoryModelId = "",
                    memoryApiKey = "",
                )
            }.getOrNull() ?: return@withContext null

        val systemRole =
            PromptRole.entries.firstOrNull { it.name.equals("SYSTEM", ignoreCase = true) }
                ?: PromptRole.entries.first()
        val userRole =
            PromptRole.entries.firstOrNull { it.name.equals("USER", ignoreCase = true) }
                ?: PromptRole.entries.last()
        val systemText =
            buildString {
                append("你正在扮演角色「").append(personaName).append("」。")
                if (personaPrompt.isNotBlank()) {
                    append("\n角色设定：\n").append(personaPrompt.take(MAX_PERSONA_PROMPT_CHARS))
                }
                append("\n要求：只输出一句 22 字以内的中文内心独白或口语短句，不要旁白、不要括号、不要引号、不要解释。")
            }
        val messages =
            listOf(
                PromptMessage(systemRole, systemText),
                PromptMessage(userRole, situation),
            )

        withTimeoutOrNull(AI_THOUGHT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val sb = StringBuilder()
                val observer =
                    object : ChatStreamObserver {
                        override fun onDelta(text: String) {
                            sb.append(text)
                        }

                        override fun onFinish(reason: ChatFinishReason) = Unit

                        override fun onUsage(usage: ChatTokenUsage) = Unit

                        override fun onComplete() {
                            if (cont.isActive) {
                                cont.resume(sanitizeThoughtLine(sb.toString()))
                            }
                        }

                        override fun onFailure(failure: ChatStreamFailure) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                val call =
                    configuration.client.stream(
                        messages,
                        observer,
                        ChatGenerationOptions(
                            temperature = 0.85,
                            maxTokens = AI_THOUGHT_MAX_TOKENS,
                            stream = false,
                            thinkingEnabled = false,
                        ),
                    )
                cont.invokeOnCancellation { runCatching { call.cancel() } }
            }
        }
    }

private fun sanitizeThoughtLine(raw: String): String? {
    val withoutThinking = raw.replace(Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE), "")
    val line =
        withoutThinking
            .lineSequence()
            .map { it.trim().trim('"', '“', '”', '「', '」', '\'') }
            .firstOrNull(String::isNotEmpty)
            ?: return null
    return line.take(MAX_THOUGHT_DISPLAY_CHARS)
}

private const val COMPANION_DECODE_PX = 360
private const val FLOAT_CYCLE_MS = 2200
private const val BLINK_CYCLE_MS = 4200
private const val SPEECH_AUTO_HIDE_MS = 4200L
private const val IDLE_SLEEP_DELAY_MS = 32_000L
private const val HAPPY_STATE_MS = 3200L
private const val LONG_PRESS_MS = 450L
private const val DEFAULT_VERTICAL_FRACTION = 0.72f
private const val MAX_PERSONA_PROMPT_CHARS = 900
private const val AI_THOUGHT_TIMEOUT_MS = 12_000L
private const val AI_THOUGHT_MAX_TOKENS = 64
private const val MAX_THOUGHT_DISPLAY_CHARS = 36

private val COMPANION_WIDGET_SIZE = 78.dp
private val OPAQUE_BADGE_SIZE = 70.dp
private val DEFAULT_SPRITE_SIZE = 74.dp
private val MINIMIZED_DOT_SIZE = 28.dp
private val EDGE_MARGIN = 10.dp
private val TOP_SAFE_EXTRA = 56.dp
private val BOTTOM_SAFE_EXTRA = 86.dp
private val BUBBLE_MAX_WIDTH = 196.dp
private val MENU_ESTIMATED_WIDTH = 186.dp

private val BUBBLE_BG_BRUSH =
    Brush.verticalGradient(listOf(Color(0xE0241638), Color(0xD6140C22)))
