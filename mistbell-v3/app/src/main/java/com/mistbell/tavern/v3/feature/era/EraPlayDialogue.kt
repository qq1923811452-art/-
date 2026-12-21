@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
    "UnusedParameter",
)

package com.mistbell.tavern.v3.feature.era

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraDialogueMessage
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale

internal const val HIDE_INLINE_BUTTONS = true
internal const val TAG_BUTTON = "era_btn"

internal val ERA_PLAY_GOLD_TEXT = StigmaPalette.StigmaGold
internal val ERA_LINE_HEIGHT = 15.sp
internal val ERA_TEXT_SIZE = 11.sp
internal val INLINE_BRACKET_NUM = Regex("""^\s*[\[［]\s*(-?\d+)\s*[\]］]""")

/**
 * 舞台左下角独立对话浮层：圣痕金光竖条 + 衬线标题 + 轻按压交互标签。
 */
@Composable
internal fun EraIsolatedDialogueBox(
    spokenLines: List<TurnDisplayLine>,
    kojoStoryLines: List<TurnDisplayLine>,
    bridgeMessages: List<EraDialogueMessage>,
    latestBridgeMsg: EraDialogueMessage?,
    preferEngineStory: Boolean,
    onQuickCommand: (TurnButtonItem) -> Unit,
    onOpenKojo: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    val lineShadow =
        remember {
            Shadow(color = Color(0xDD0B0618), offset = Offset(0f, 1.3f), blurRadius = 3.5f)
        }
    val storySource = if (kojoStoryLines.isNotEmpty()) kojoStoryLines else spokenLines
    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // 圣痕金与崩坏紫纵向微光饰条
        Box(
            modifier =
                Modifier
                    .width(2.5.dp)
                    .fillMaxHeight()
                    .padding(vertical = 2.dp)
                    .clip(StigmaShape.Pill)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                StigmaPalette.StigmaGoldBright,
                                StigmaPalette.HonkaiViolet,
                                StigmaPalette.StigmaGold.copy(alpha = 0.2f),
                            ),
                        ),
                    ),
        )
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = if (preferEngineStory && storySource.isNotEmpty()) "✦ 口上剧情" else "✦ 对话",
                        color = StigmaPalette.StigmaGoldBright,
                        fontFamily = FontFamily.Serif,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp,
                    )
                    if (!preferEngineStory) {
                        latestBridgeMsg?.metaTag?.let { meta ->
                            Text(
                                text = meta,
                                color = StigmaPalette.StarlightHighlight,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    latestBridgeMsg?.quickCommand?.takeIf { !preferEngineStory }?.let { cmd ->
                        val cmdInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier =
                                Modifier
                                    .stigmaPressScale(interactionSource = cmdInteraction, pressedScale = 0.94f)
                                    .clip(StigmaShape.Pill)
                                    .background(StigmaPalette.HonkaiVioletSoft)
                                    .border(0.65.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Pill)
                                    .clickable(
                                        interactionSource = cmdInteraction,
                                        indication = null,
                                    ) { onQuickCommand(cmd) }
                                    .padding(horizontal = 8.dp, vertical = 1.5.dp),
                        ) {
                            Text(
                                text = "▸ ${cmd.label}",
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .clip(StigmaShape.Pill)
                                .background(StigmaPalette.StigmaGoldSoft)
                                .border(0.6.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Pill)
                                .clickable(onClick = onOpenKojo)
                                .padding(horizontal = 7.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "📖 口上",
                            color = StigmaPalette.StigmaGoldBright,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = "历史 ▸",
                        color = StigmaPalette.StarlightHighlight.copy(alpha = 0.9f),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = onOpenHistory),
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.Bottom,
            ) {
                if (preferEngineStory && storySource.isNotEmpty()) {
                    storySource.takeLast(3).forEach { line ->
                        val txt =
                            line.entries.joinToString("") { e ->
                                e.segments.joinToString("") { it.text }
                            }.trim()
                        val isSpeech =
                            txt.contains("「") || txt.contains("『") || txt.contains("“")
                        Text(
                            text = txt,
                            style =
                                TextStyle(
                                    color =
                                        if (isSpeech) {
                                            StigmaPalette.StigmaGoldBright
                                        } else {
                                            StigmaPalette.TextPrimary
                                        },
                                    fontSize = ERA_TEXT_SIZE,
                                    lineHeight = ERA_LINE_HEIGHT,
                                    shadow = lineShadow,
                                ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    val recentBridge = bridgeMessages.takeLast(2)
                    val engineTake = (3 - recentBridge.size).coerceAtLeast(1)
                    storySource.takeLast(engineTake).forEach { line ->
                        val txt =
                            line.entries.joinToString("") { e ->
                                e.segments.joinToString("") { it.text }
                            }.trim()
                        Text(
                            text = txt,
                            style =
                                TextStyle(
                                    color = StigmaPalette.TextPrimary,
                                    fontSize = ERA_TEXT_SIZE,
                                    lineHeight = ERA_LINE_HEIGHT,
                                    shadow = lineShadow,
                                ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    recentBridge.forEach { msg ->
                        val prefix = if (!msg.speaker.isNullOrBlank()) "${msg.speaker}：" else ""
                        Text(
                            text = "$prefix${msg.text}",
                            style =
                                TextStyle(
                                    color =
                                        if (msg.speaker == "你") {
                                            StigmaPalette.CyanGlow
                                        } else {
                                            StigmaPalette.StigmaGoldBright
                                        },
                                    fontSize = ERA_TEXT_SIZE,
                                    lineHeight = ERA_LINE_HEIGHT,
                                    shadow = lineShadow,
                                ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun EraRichLine(
    line: TurnDisplayLine,
    generation: Long,
    interactive: Boolean,
    onButtonClick: (TurnButton) -> Unit,
    onBackgroundTap: () -> Unit,
) {
    val buttonMap = remember(line.uid) { HashMap<String, TurnButton>() }
    val annotated: AnnotatedString =
        remember(line.uid, generation, interactive) {
            buttonMap.clear()
            buildAnnotatedString {
                line.entries.forEachIndexed { entryIdx, entry ->
                    val rawBtn = entry.button
                    val live = interactive && rawBtn != null
                    val tagId = if (live) "b$entryIdx" else null
                    if (tagId != null && rawBtn != null) {
                        val ownText = entry.segments.joinToString("") { it.text }
                        val bracketNum = INLINE_BRACKET_NUM.find(ownText)?.groupValues?.getOrNull(1)
                        val curVal = rawBtn.value.trim()
                        val fixedBtn =
                            if (bracketNum != null && (curVal.isEmpty() || (curVal == "0" && bracketNum != "0"))) {
                                rawBtn.copy(value = bracketNum)
                            } else {
                                rawBtn
                            }
                        buttonMap[tagId] = fixedBtn
                        pushStringAnnotation(tag = TAG_BUTTON, annotation = tagId)
                    }
                    if (HIDE_INLINE_BUTTONS && !interactive && rawBtn != null) {
                        if (tagId != null) pop()
                        return@forEachIndexed
                    }
                    for (seg in entry.segments) {
                        val segColor =
                            parseHexColor(seg.color)
                                ?: if (live) ERA_PLAY_GOLD_TEXT else StigmaPalette.TextPrimary
                        val deco =
                            when {
                                seg.underline && seg.strikeout ->
                                    TextDecoration.combine(
                                        listOf(TextDecoration.Underline, TextDecoration.LineThrough),
                                    )
                                seg.underline || live -> TextDecoration.Underline
                                seg.strikeout -> TextDecoration.LineThrough
                                else -> null
                            }
                        pushStyle(
                            SpanStyle(
                                color = segColor,
                                fontWeight = if (seg.bold) FontWeight.Bold else null,
                                fontStyle = if (seg.italic) FontStyle.Italic else null,
                                textDecoration = deco,
                            ),
                        )
                        append(seg.text)
                        pop()
                    }
                    if (tagId != null) pop()
                }
            }
        }

    var layoutResult by remember(line.uid) { mutableStateOf<TextLayoutResult?>(null) }
    val currentButtonMap by rememberUpdatedState(buttonMap)
    val currentOnButtonClick by rememberUpdatedState(onButtonClick)
    val currentOnBackgroundTap by rememberUpdatedState(onBackgroundTap)
    val align =
        when (line.align) {
            "center" -> TextAlign.Center
            "right" -> TextAlign.End
            else -> TextAlign.Start
        }
    val textModifier =
        if (interactive) {
            Modifier
                .fillMaxWidth()
                .pointerInput(line.uid, annotated, generation) {
                    detectTapGestures { pos ->
                        val layout = layoutResult
                        if (layout != null && currentButtonMap.isNotEmpty()) {
                            val offset = layout.getOffsetForPosition(pos)
                            val hit = annotated.getStringAnnotations(TAG_BUTTON, offset, offset).firstOrNull()
                            val targetBtn = hit?.let { currentButtonMap[it.item] }
                            if (targetBtn != null) {
                                currentOnButtonClick(targetBtn)
                                return@detectTapGestures
                            }
                        }
                        currentOnBackgroundTap()
                    }
                }
        } else {
            Modifier.fillMaxWidth()
        }
    val textStyle =
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = ERA_TEXT_SIZE,
            lineHeight = ERA_LINE_HEIGHT,
            textAlign = align,
        )
    Text(
        text = annotated,
        onTextLayout = { layoutResult = it },
        style = textStyle,
        modifier = textModifier,
    )
}
