@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "LongParameterList",
)

package com.mistbell.tavern.v3.feature.era.ocg

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.EraRichLine
import com.mistbell.tavern.v3.feature.era.duel.EraDuelProtocolParser
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText

/**
 * 公共立绘差分切换条：
 * 1. 支持 `hd_portraits/<id>/差分N.*` 与 `DUEL/FACE` 的本地 `差分0..N` 秒切；
 * 2. 同时保留引擎原生立绘开关按钮（如 `2003/2004`、`颜立切替`、`简易颜表示`），点选同步通知引擎。
 */
@Composable
internal fun EraOcgDiffSelectorBar(
    availableDiffs: List<Int>,
    selectedDiff: Int,
    engineDiffButtons: List<TurnButtonItem>,
    onSelectLocalDiff: (Int) -> Unit,
    onPickEngineButton: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val diffChoices =
        remember(availableDiffs, selectedDiff) {
            val base = (availableDiffs + listOf(0, 1, 2, selectedDiff)).distinct().sorted()
            base.take(8)
        }
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "立绘差分",
            color = StigmaPalette.TextTertiary,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
        )
        diffChoices.forEach { diffIdx ->
            val selected = diffIdx == selectedDiff
            val label = if (diffIdx == 0) "通常" else "差分$diffIdx"
            val accent = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary
            Surface(
                modifier = Modifier.height(24.dp).clickable { onSelectLocalDiff(diffIdx) },
                shape = StigmaShape.Pill,
                color = if (selected) StigmaPalette.StigmaGoldSoft else Color(0x6616142A),
                border =
                    BorderStroke(
                        width = if (selected) 0.9.dp else 0.6.dp,
                        color = if (selected) StigmaPalette.StigmaGold else Color(0x30FFFFFF),
                    ),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = accent,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
        engineDiffButtons.take(4).forEach { btn ->
            val clean =
                btn.label.trim()
                    .removeSurrounding("[", "]")
                    .removeSurrounding("【", "】")
                    .take(8)
            StigmaActionChip(
                label = clean,
                onClick = { onPickEngineButton(btn) },
                accent = StigmaPalette.StarlightHighlight,
                backgroundColor = Color(0x701E1938),
                height = 24.dp,
                shape = StigmaShape.Pill,
            )
        }
    }
}

/**
 * 公共原文与内联按钮兜底抽屉（与决斗盘 `MdRawFallbackSheet` 体验一致）。
 */
@Composable
internal fun EraOcgRawFallbackOverlay(
    title: String,
    rawLines: List<TurnDisplayLine>,
    generation: Long,
    onPickInlineButton: (TurnButton) -> Unit,
    onClose: () -> Unit,
) {
    val filtered =
        remember(rawLines) {
            rawLines.takeLast(140).filterNot { line ->
                val t = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
                EraOcgSceneParser.isOcgSceneProtocolLine(t) ||
                    EraDuelProtocolParser.isDuelProtocolLine(t) ||
                    isFontLoadFailureText(t)
            }
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0xE8070612))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                )
                .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth(0.94f)
                    .fillMaxHeight(0.90f)
                    .clip(StigmaShape.Dialog)
                    .background(Color(0xF2100E20))
                    .border(0.9.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Dialog)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "📜 $title · 原版输出（点击内联按钮可直接操作）",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StigmaActionChip(
                    label = "返回界面 ✕",
                    onClick = onClose,
                    accent = StigmaPalette.CyanGlow,
                    backgroundColor = StigmaPalette.CyanSoft,
                    height = 28.dp,
                )
            }
            LazyColumn(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xC0080714))
                        .border(0.6.dp, StigmaPalette.StigmaGoldHairline, RoundedCornerShape(10.dp))
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(filtered, key = { "ocg_raw_${it.uid}" }) { line ->
                    EraRichLine(
                        line = line,
                        generation = generation,
                        interactive = true,
                        onButtonClick = { btn ->
                            onClose()
                            onPickInlineButton(btn)
                        },
                        onBackgroundTap = {},
                    )
                }
            }
        }
    }
}
