@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.content.Context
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.EraStartupLogEmbeddedPanel
import com.mistbell.tavern.v3.feature.era.EraSummonEmbeddedPanel
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem

@Composable
internal fun EraPagedCommandHub(
    visible: Boolean,
    context: Context,
    gameKeyHint: String?,
    gameDir: String?,
    intimate: Boolean,
    isLandscape: Boolean,
    initialPage: HubPageId? = null,
    initialLevel3: HubNestedLevel3 = HubNestedLevel3.NONE,
    hud: EraHud,
    allButtons: List<TurnButtonItem>,
    customCards: List<CustomCharaCard>,
    onCardsChanged: (List<CustomCharaCard>) -> Unit,
    onPickButton: (TurnButtonItem) -> Unit,
    onClose: () -> Unit,
    onOpenUnifiedMap: (() -> Unit)? = null,
) {
    if (!visible) return
    val pages = remember(intimate) { if (intimate) INTIMATE_HUB_PAGES else DAILY_HUB_PAGES }
    var selectedIdx by remember(intimate, initialPage) {
        val idx = initialPage?.let { pages.indexOf(it).takeIf { i -> i >= 0 } } ?: 0
        mutableIntStateOf(idx)
    }
    var level3 by remember { mutableStateOf(initialLevel3) }
    LaunchedEffect(initialLevel3) { level3 = initialLevel3 }
    val currentPage = pages[selectedIdx.coerceIn(0, pages.lastIndex)]
    val kind = remember(gameKeyHint) { detectEraGameKind(gameKeyHint) }
    val inMoveScreen = remember(allButtons) { looksLikeMoveScreen(allButtons) }
    val cancelMoveBtn = remember(allButtons) { allButtons.firstOrNull { it.isMapCancelOrBack() } }

    val cleanButtons =
        remember(allButtons, kind, inMoveScreen) {
            allButtons.filterNot { isJunkCommand(it.label) }
                .filterNot {
                    val id = it.button.value.trim().toIntOrNull()
                    // 在移动画面中保留全部房间节点，避免 405 等房间号被当成移动指令误删
                    (!inMoveScreen && isMovementCommand(kind, id, it.label)) ||
                        (kind == EraGameKind.ERABLUE && id != null && id in 9000..9049)
                }
                .distinctBy { "${it.button.value}\u0000${it.label}" }
        }
    val grouped =
        remember(cleanButtons, intimate, kind) {
            cleanButtons.groupBy { hubPageForCommand(it, intimate, kind) }
        }
    val currentItems = grouped[currentPage].orEmpty()

    // 关键修复：若在 Hub 内打开过 MAP_LOCAL 触发了 400，关闭或返回时自动点一次「返回」退出 @COM400，彻底杜绝残留弹窗
    val exitMoveAndClose: () -> Unit = {
        if (inMoveScreen && cancelMoveBtn != null) {
            onPickButton(cancelMoveBtn)
        }
        onClose()
    }

    Box(
        modifier =
            Modifier.fillMaxSize().background(Color(0xA607050E))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                    if (level3 != HubNestedLevel3.NONE) {
                        level3 = HubNestedLevel3.NONE
                    } else {
                        exitMoveAndClose()
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier =
                Modifier.widthIn(max = if (isLandscape) 780.dp else 540.dp)
                    .fillMaxWidth(if (isLandscape) 0.90f else 0.95f)
                    .fillMaxHeight(if (isLandscape) 0.88f else 0.82f)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = RoundedCornerShape(16.dp),
            color = Color(0xF5151025),
            border = BorderStroke(0.9.dp, currentPage.accent.copy(alpha = 0.75f)),
        ) {
            Box(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val target = hud.target
                        Text(
                            text =
                                if (target != null) {
                                    "◈ ${target.name}（好感 ${target.favor ?: "-"}）"
                                } else {
                                    "◈ ${hud.place ?: "幻想乡"} · 全功能分页 (2级)"
                                },
                            color = Color(0xFFD9B664),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            modifier = Modifier.height(28.dp).clickable(onClick = exitMoveAndClose),
                            shape = RoundedCornerShape(8.dp),
                            color = Color(0xCC3A1928),
                            border = BorderStroke(0.6.dp, Color(0x88F472B6)),
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                Text("返回舞台 ✕", color = Color(0xFFFFB4D2), fontSize = 11.sp)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pages.forEachIndexed { idx, p ->
                            val active = idx == selectedIdx && level3 == HubNestedLevel3.NONE
                            val count = grouped[p]?.size ?: 0
                            Surface(
                                modifier =
                                    Modifier.height(32.dp).clickable {
                                        selectedIdx = idx
                                        level3 = HubNestedLevel3.NONE
                                    },
                                shape = RoundedCornerShape(9.dp),
                                color = if (active) p.accent.copy(alpha = 0.22f) else Color(0xCC1B152A),
                                border = BorderStroke(0.75.dp, if (active) p.accent else Color(0x2EFFFFFF)),
                            ) {
                                Box(modifier = Modifier.padding(horizontal = 11.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        if (count > 0) "${p.title}($count)" else p.title,
                                        color = if (active) p.accent else Color(0xFFECE8F2),
                                        fontSize = 11.5.sp,
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier =
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xCC1C1630))
                                .border(0.6.dp, Color(0x2AFFFFFF), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HubToolChip(
                            "✦ 召唤CSV角色(${customCards.count { it.summoned }}) ▸",
                            Color(0xFF34D399),
                        ) { level3 = HubNestedLevel3.SUMMON }
                        HubToolChip("🗺️ 地点与大地图 ▸", Color(0xFFD9B664)) {
                            onClose()
                            onOpenUnifiedMap?.invoke()
                        }
                        HubToolChip("⚠ 启动警告日志 ▸", Color(0xFFFFCF70)) { level3 = HubNestedLevel3.LOGS }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (currentItems.isEmpty()) {
                            Text(
                                "当前回合「${currentPage.title}」暂无可执行指令。",
                                color = Color(0xFF9890A8),
                                fontSize = 12.sp,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        } else {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(if (isLandscape) 4 else 2),
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(currentItems, key = { "${it.button.value}\u0000${it.label}" }) { item ->
                                    Surface(
                                        modifier =
                                            Modifier
                                                .height(42.dp)
                                                .fillMaxWidth()
                                                .clickable {
                                                    onPickButton(item)
                                                    if (!isPureInlineToggle(item)) onClose()
                                                },
                                        shape = RoundedCornerShape(10.dp),
                                        color = Color(0xD919132B),
                                        border = BorderStroke(0.65.dp, currentPage.accent.copy(alpha = 0.52f)),
                                    ) {
                                        Box(
                                            modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            Text(
                                                item.label,
                                                color = Color(0xFFF5F2FA),
                                                fontSize = 11.5.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (level3 != HubNestedLevel3.NONE) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xF5120D22))
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                                .border(0.9.dp, Color(0x88D9B664), RoundedCornerShape(12.dp))
                                .padding(12.dp),
                    ) {
                        when (level3) {
                            HubNestedLevel3.SUMMON ->
                                EraSummonEmbeddedPanel(
                                    context = context,
                                    gameKeyHint = gameKeyHint,
                                    gameDir = gameDir,
                                    cards = customCards,
                                    onCardsChanged = onCardsChanged,
                                    onBack = { level3 = HubNestedLevel3.NONE },
                                )
                            HubNestedLevel3.LOGS ->
                                EraStartupLogEmbeddedPanel(
                                    context = context,
                                    onBack = { level3 = HubNestedLevel3.NONE },
                                )
                            HubNestedLevel3.NONE -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HubToolChip(
    text: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(27.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(7.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.6f)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
            Text(text, color = accent, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
        }
    }
}
