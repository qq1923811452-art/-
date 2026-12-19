@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
)

package com.mistbell.tavern.v3.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.feature.companion.requestShortAiThought
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Pure-portrait-stage mind & reaction overlay.
 *
 * Shows subtle typewriter reaction bubbles when tapping/patting zones of the standing portrait,
 * plus a minimal bottom-left capsule that lets the user peek at an in-character inner thought.
 */
@Composable
internal fun ChatStageMindOverlay(
    characterName: String,
    characterCard: CharacterCard?,
    recentDialogueSnippet: String,
    lastZoneInteract: Pair<Int, ChatPortraitZone>?,
    visible: Boolean,
    alpha: Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var fullBubbleText by remember(characterName) { mutableStateOf<String?>(null) }
    var visibleChars by remember(characterName) { mutableIntStateOf(0) }
    var bubbleSeq by remember(characterName) { mutableIntStateOf(0) }
    var isInnerThought by remember(characterName) { mutableStateOf(false) }
    var loadingThought by remember(characterName) { mutableStateOf(false) }
    var lineCursor by remember(characterName) { mutableIntStateOf(0) }

    fun publishBubble(
        text: String,
        thoughtStyle: Boolean,
    ) {
        fullBubbleText = text
        visibleChars = 0
        isInnerThought = thoughtStyle
        bubbleSeq += 1
    }

    // Respond immediately when the user pats or taps a zone on the standing portrait.
    LaunchedEffect(lastZoneInteract?.first) {
        val zone = lastZoneInteract?.second ?: return@LaunchedEffect
        val pool = zoneReactionLines(zone)
        val picked = pool[lineCursor % pool.size]
        lineCursor += 1
        publishBubble(picked, thoughtStyle = false)
    }

    // Gentle typewriter reveal followed by auto-dismiss so the standing art stays clean.
    LaunchedEffect(bubbleSeq) {
        val target = fullBubbleText ?: return@LaunchedEffect
        for (i in 1..target.length) {
            visibleChars = i
            delay(TYPEWRITER_CHAR_DELAY_MS)
        }
        delay(BUBBLE_HOLD_DURATION_MS)
        if (!loadingThought) {
            fullBubbleText = null
        }
    }

    fun requestCharacterMind() {
        if (loadingThought) return
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        loadingThought = true
        scope.launch {
            val snippet = recentDialogueSnippet.trim()
            val situation =
                buildString {
                    append("用户正静静地看着你的立绘，想听听你此刻的心声。")
                    if (snippet.isNotEmpty()) {
                        append("你们最近的对话片段：$snippet。")
                    }
                    append("请用第一人称说出此刻一句 22 字以内的内心独白或轻声呢喃。")
                }
            val generated =
                requestShortAiThought(
                    context = context,
                    personaName = characterName,
                    personaPrompt = characterCard?.stableDefinition().orEmpty(),
                    situation = situation,
                )
            loadingThought = false
            val line =
                generated ?: fallbackMindLines(characterName).let { pool ->
                    val chosen = pool[lineCursor % pool.size]
                    lineCursor += 1
                    chosen
                }
            publishBubble(line, thoughtStyle = true)
        }
    }

    val pulse = rememberInfiniteTransition(label = "stageMindPulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 0.42f,
        targetValue = 1.0f,
        animationSpec =
            infiniteRepeatable(
                animation = tween(durationMillis = DOT_PULSE_MS),
                repeatMode = RepeatMode.Reverse,
            ),
        label = "stageMindDotAlpha",
    )

    if (!visible || alpha <= 0.02f) return

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 52.dp, bottom = 14.dp)
                .graphicsLayer { this.alpha = alpha },
    ) {
        Column(
            modifier = Modifier.align(Alignment.BottomStart),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            val activeText = fullBubbleText
            AnimatedVisibility(
                visible = activeText != null,
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 3 },
                exit = fadeOut(tween(240)) + slideOutVertically(tween(240)) { it / 4 },
            ) {
                val rendered = activeText?.take(visibleChars.coerceAtLeast(1)).orEmpty()
                StageMindBubble(
                    characterName = characterName,
                    text = rendered,
                    isInnerThought = isInnerThought,
                )
            }

            // Minimal bottom-left heart/mind trigger capsule.
            Row(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(CAPSULE_BG_BRUSH)
                        .border(1.dp, CAPSULE_BORDER_COLOR, CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "听听${characterName}的心声",
                            onClick = ::requestCharacterMind,
                        )
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                (if (loadingThought) TavernPalette.Gold else TavernPalette.PurpleSoft)
                                    .copy(alpha = dotAlpha),
                            ),
                )
                Text(
                    text =
                        if (loadingThought) {
                            "$characterName · 正在倾听心声…"
                        } else {
                            "$characterName · 心声"
                        },
                    color = TavernPalette.TextPrimary.copy(alpha = 0.90f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StageMindBubble(
    characterName: String,
    text: String,
    isInnerThought: Boolean,
) {
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 18.dp, bottomStart = 6.dp)
    val borderColor =
        if (isInnerThought) {
            TavernPalette.Gold.copy(alpha = 0.42f)
        } else {
            TavernPalette.PurpleSoft.copy(alpha = 0.42f)
        }
    Column(
        modifier =
            Modifier
                .widthIn(min = 120.dp, max = 286.dp)
                .clip(shape)
                .background(MIND_BUBBLE_BG_BRUSH)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = if (isInnerThought) "$characterName 的心声" else characterName,
            color = if (isInnerThought) TavernPalette.Gold else TavernPalette.PurpleSoft,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            text = if (isInnerThought) "“$text”" else text,
            color = TavernPalette.TextPrimary,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            fontStyle = if (isInnerThought) FontStyle.Italic else FontStyle.Normal,
        )
    }
}

private fun zoneReactionLines(zone: ChatPortraitZone): List<String> =
    when (zone) {
        ChatPortraitZone.HEAD ->
            listOf(
                "唔……头发要被你揉乱啦。",
                "再多摸一会儿，也不是不行哦。",
                "嗯？怎么突然这么温柔地摸头呀。",
                "手心暖暖的……感觉有点舒服。",
            )
        ChatPortraitZone.CHEEK ->
            listOf(
                "呀……干嘛突然戳人家的脸！",
                "别、别一直盯着看，脸要发烫了……",
                "软软的对吧？但也只准戳一下哦。",
                "呜……靠得这么近犯规啦。",
            )
        ChatPortraitZone.BUST ->
            listOf(
                "等、等一下！手往哪儿放呢……",
                "呼哇！吓我一跳，心跳都乱了啦。",
                "真是拿你没办法……别太调皮哦。",
                "唔……这么突然，人家会害羞的。",
            )
        ChatPortraitZone.HANDS ->
            listOf(
                "要牵着手一起聊会儿天吗？",
                "指尖碰到了呢……不准松开哦。",
                "嗯，我就在这里，随时听你说。",
            )
        ChatPortraitZone.SKIRT ->
            listOf(
                "裙摆被风吹起来啦，别乱拽呀。",
                "这身衣服很好看吧？专门穿给你看的。",
                "哎呀，小心别把蕾丝勾坏了哦。",
            )
    }

private fun fallbackMindLines(name: String): List<String> {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val timeThought =
        when (hour) {
            in 0..5 -> "这么晚还不睡……是在想陪我多待一会儿吗？"
            in 6..10 -> "新的一天开始了，真高兴醒来就能见到你。"
            in 11..14 -> "午后的光线暖洋洋的，有点想靠在你身边发呆。"
            in 18..23 -> "夜色真安静呀，只要你在身边就很安心。"
            else -> "就这么静静看着彼此，好像也挺好的呢。"
        }
    return listOf(
        timeThought,
        "其实一直在等你开口和我说话呢。",
        "如果把右侧聊天拉出来，你会跟我说什么呢？",
        "此刻的空气里，好像飘着一点点甜意……",
        "就算什么都不说，$name 也很喜欢陪在你身旁。",
    )
}

private const val TYPEWRITER_CHAR_DELAY_MS = 28L
private const val BUBBLE_HOLD_DURATION_MS = 4000L
private const val DOT_PULSE_MS = 1800

private val CAPSULE_BG_BRUSH =
    Brush.horizontalGradient(listOf(Color(0xA6190F29), Color(0x8A110A1C)))
private val CAPSULE_BORDER_COLOR = Color(0x4AD8B4FE)
private val MIND_BUBBLE_BG_BRUSH =
    Brush.verticalGradient(listOf(Color(0xC9211435), Color(0xBD120B1F)))
