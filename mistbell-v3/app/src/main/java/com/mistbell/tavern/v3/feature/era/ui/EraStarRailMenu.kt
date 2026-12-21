@file:Suppress(
    "LongMethod",
    "FunctionNaming",
    "MagicNumber",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
    "LongParameterList",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.EraRichLine
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

private val STAR_RAIL_PURE_DIVIDER = Regex("""^[═─━\-_=~·•*★☆✦\s]+$""")
private val STAR_RAIL_TITLE_BRACKET = Regex("""【([^】]{2,32})】""")
private val STAR_RAIL_PAREN_BADGE = Regex("""[（(]([^)）]{1,18})[)）]\s*$""")
private val STAR_RAIL_ON_OFF_BADGE = Regex("""\[(ON|OFF)\]\s*$""", RegexOption.IGNORE_CASE)
private val STAR_RAIL_DASH_SPLIT = Regex("""^(.+?)\s+[—\-–]\s+(.+)$""")

private data class StarRailParsedAction(
    val title: String,
    val subtitle: String?,
    val badge: String?,
    val iconKey: EraIconKey,
    val accent: Color,
    val isActiveHighlight: Boolean,
)

private fun parseStarRailAction(label: String): StarRailParsedAction {
    val clean = label.trim().removeSurrounding("[", "]").trim()
    var work = clean
    var badge: String? = null
    var subtitle: String? = null
    var isActiveHighlight = false

    STAR_RAIL_ON_OFF_BADGE.find(work)?.let { m ->
        val st = m.groupValues[1].uppercase()
        badge = st
        isActiveHighlight = st == "ON"
        work = work.removeRange(m.range).trim().trimEnd('：', ':')
    }
    if (badge == null) {
        STAR_RAIL_PAREN_BADGE.find(work)?.let { m ->
            val inside = m.groupValues[1].trim()
            work = work.removeRange(m.range).trim()
            if (inside.length <= 6) {
                badge = inside
            } else {
                subtitle = inside
            }
        }
    }
    if (work.contains("★") || work.contains("当前使用")) {
        isActiveHighlight = true
    }
    STAR_RAIL_DASH_SPLIT.find(work)?.let { m ->
        work = m.groupValues[1].trim()
        subtitle = m.groupValues[2].trim()
    }

    val iconKey = inferStarRailIconKey(clean)
    val accent =
        when {
            badge == "ON" -> StigmaPalette.Emerald
            badge == "OFF" -> StigmaPalette.TextTertiary
            isActiveHighlight -> StigmaPalette.StigmaGoldBright
            else -> iconKey.defaultAccent
        }

    return StarRailParsedAction(
        title = work.ifEmpty { clean },
        subtitle = subtitle,
        badge = badge,
        iconKey = iconKey,
        accent = accent,
        isActiveHighlight = isActiveHighlight,
    )
}

private fun inferStarRailIconKey(label: String): EraIconKey =
    when {
        label.contains("魔法") || label.contains("符咒") || label.contains("魔导") ||
            label.contains("永恒") || label.contains("隙间") || label.contains("法强") ||
            label.contains("魔力") -> EraIconKey.SUMMON
        label.contains("弹幕") || label.contains("武道") || label.contains("攻击") ||
            label.contains("符卡") || label.contains("恶魔轮盘") || label.contains("开枪") ->
            EraIconKey.COMBAT
        label.contains("商店") || label.contains("购") || label.contains("售") ||
            label.contains("宝藏") || label.contains("骰子") || label.contains("硬币") ||
            label.contains("金") -> EraIconKey.SHOP
        label.contains("换装") || label.contains("立绘") || label.contains("差分") ||
            label.contains("全裸") || label.contains("半裸") || label.contains("常服") ||
            label.contains("粉红") || label.contains("魅") || label.contains("性纹") ->
            EraIconKey.OUTFIT
        label.contains("地图") || label.contains("移动") || label.contains("搬家") ||
            label.contains("地域") || label.contains("神社") || label.contains("红魔馆") ||
            label.contains("人间之里") || label.contains("寻人") -> EraIconKey.MAP
        label.contains("钓鱼") || label.contains("采集") || label.contains("伐木") ||
            label.contains("农田") || label.contains("种地") || label.contains("养蜂") ||
            label.contains("酿酒") || label.contains("酒") || label.contains("药") ||
            label.contains("料理") || label.contains("恢复") -> EraIconKey.GROWTH
        label.contains("读书") || label.contains("研读") || label.contains("指南") ||
            label.contains("口上") || label.contains("日记") || label.contains("育儿") ->
            EraIconKey.LOG
        label.contains("神签") || label.contains("祈愿") || label.contains("宴会") ||
            label.contains("成就") || label.contains("委托") -> EraIconKey.ACHIEVEMENT
        label.contains("留宿") || label.contains("休憩") || label.contains("清醒") ->
            EraIconKey.REST
        label.contains("设置") || label.contains("设定") || label.contains("开关") ||
            label.contains("无限") || label.contains("倍率") -> EraIconKey.SETTINGS
        else -> EraIconKey.LOADOUT
    }

private fun extractDisplayLineText(line: TurnDisplayLine): String =
    line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()

/**
 * 通用星铁风格全屏多级菜单正文（取代老式漂浮弹窗 + 右上角 3 颗药丸 + 底部大返回栏）。
 * 托管于 EraAdaptiveMenu 的星铁全屏零顶栏壳，支持 1~5 级菜单全屏无缝钻取与左上角 `<` 逐级回退。
 */
@Composable
internal fun EraStarRailMenuBody(
    title: String,
    richContextLines: List<TurnDisplayLine>,
    items: List<TurnButtonItem>,
    generation: Long,
    gameDir: String?,
    isLandscape: Boolean,
    onPickItem: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cleanContext =
        remember(richContextLines) {
            richContextLines.filter { line ->
                val txt = extractDisplayLineText(line)
                txt.isNotEmpty() && !STAR_RAIL_PURE_DIVIDER.matches(txt)
            }
        }

    // 优先提取正文首条 `【...】` 作为精准页面标题
    val resolvedTitle =
        remember(title, cleanContext) {
            val fromCtx =
                cleanContext.firstNotNullOfOrNull { line ->
                    STAR_RAIL_TITLE_BRACKET.find(extractDisplayLineText(line))?.groupValues?.getOrNull(1)
                }?.trim()
            val fallback = title.removePrefix("◈").trim()
            fromCtx?.takeIf { it.isNotEmpty() } ?: fallback.ifEmpty { "菜单" }
        }

    val actionableCount = remember(items) { items.count { !isSectionHeaderLabel(it.label) } }
    val showSearch = actionableCount >= 10
    var searchQuery by remember(resolvedTitle) { mutableStateOf("") }

    val filteredItems =
        remember(items, searchQuery) {
            val q = searchQuery.trim()
            if (q.isEmpty()) {
                items
            } else {
                items.filter { !isSectionHeaderLabel(it.label) && it.label.contains(q, ignoreCase = true) }
            }
        }

    val contextPane: @Composable (Modifier) -> Unit = { boxMod ->
        val scroll = rememberScrollState()
        LaunchedEffect(cleanContext.firstOrNull()?.uid, cleanContext.lastOrNull()?.uid) {
            scroll.scrollTo(0)
        }
        Column(
            modifier =
                boxMod
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush = StigmaBrushes.HairlineBorder,
                        borderWidth = 0.65.dp,
                        showSpecularSheen = false,
                    )
                    .verticalScroll(scroll)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            cleanContext.forEach { line ->
                EraRichLine(
                    line = line,
                    generation = generation,
                    interactive = true,
                    onButtonClick = onPickInlineButton,
                    onBackgroundTap = {},
                )
            }
        }
    }

    val gridPane: @Composable (Modifier) -> Unit = { gridMod ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = if (isLandscape) 186.dp else 156.dp),
            modifier = gridMod,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            itemsIndexed(
                items = filteredItems,
                key = { idx, item -> "${item.button.value}\u0000${item.label}\u0000$idx" },
                span = { _, item ->
                    if (isSectionHeaderLabel(item.label)) {
                        GridItemSpan(maxLineSpan)
                    } else {
                        GridItemSpan(1)
                    }
                },
            ) { _, item ->
                if (isSectionHeaderLabel(item.label)) {
                    StarRailSectionBanner(label = item.label)
                } else {
                    StarRailActionCard(
                        item = item,
                        gameDir = gameDir,
                        onClick = { onPickItem(item) },
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 顶部精简星铁标题 + 可选搜索栏（零 3 药丸噪音）
        Row(
            modifier = Modifier.fillMaxWidth().height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = !showSearch),
            ) {
                Box(
                    modifier =
                        Modifier
                            .width(3.dp)
                            .height(14.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(StigmaPalette.StigmaGoldBright),
                )
                Text(
                    text = resolvedTitle,
                    color = StigmaPalette.StigmaGoldBright,
                    fontFamily = FontFamily.Serif,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (actionableCount > 0) {
                    Text(
                        text = "($actionableCount)",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.5.sp,
                    )
                }
            }

            if (showSearch) {
                Row(
                    modifier =
                        Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(15.dp))
                            .background(StigmaPalette.GlassSoft)
                            .border(0.75.dp, StigmaPalette.StigmaGoldHairline, RoundedCornerShape(15.dp))
                            .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "⌕",
                        color = StigmaPalette.StigmaGoldBright,
                        fontSize = 11.5.sp,
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "筛选选项 (${filteredItems.size}/$actionableCount)",
                                color = StigmaPalette.TextTertiary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle =
                                TextStyle(
                                    color = StigmaPalette.TextPrimary,
                                    fontSize = 10.5.sp,
                                ),
                            cursorBrush = SolidColor(StigmaPalette.StigmaGoldBright),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        Text(
                            text = "✕",
                            color = StigmaPalette.TextSecondary,
                            fontSize = 10.sp,
                            modifier = Modifier.clickable { searchQuery = "" }.padding(2.dp),
                        )
                    }
                }
            }
        }

        // 主体内容：横屏左情报/右星铁网格，竖屏上摘要/下网格
        when {
            filteredItems.isEmpty() && cleanContext.isNotEmpty() -> {
                contextPane(Modifier.weight(1f).fillMaxWidth())
            }
            cleanContext.isEmpty() -> {
                gridPane(Modifier.weight(1f).fillMaxWidth())
            }
            isLandscape -> {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    contextPane(Modifier.weight(0.36f).fillMaxHeight())
                    gridPane(Modifier.weight(0.64f).fillMaxHeight())
                }
            }
            else -> {
                contextPane(Modifier.fillMaxWidth().heightIn(max = 150.dp))
                gridPane(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun StarRailSectionBanner(label: String) {
    val clean = label.trim().trim('─', '━', '-', '=', '═', ' ')
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "✦ $clean",
            color = StigmaPalette.StigmaGoldBright,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(0.75.dp)
                    .background(StigmaPalette.StigmaGoldHairline),
        )
    }
}

@Composable
private fun StarRailActionCard(
    item: TurnButtonItem,
    gameDir: String?,
    onClick: () -> Unit,
) {
    val parsed = remember(item.label) { parseStarRailAction(item.label) }
    val interaction = remember { MutableInteractionSource() }
    val borderBrush =
        if (parsed.isActiveHighlight) {
            StigmaBrushes.GoldBorder
        } else {
            Brush.linearGradient(
                listOf(parsed.accent.copy(alpha = 0.42f), StigmaPalette.StigmaGoldHairline),
            )
        }

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush =
                        if (parsed.isActiveHighlight) {
                            Brush.horizontalGradient(
                                listOf(
                                    parsed.accent.copy(alpha = 0.20f),
                                    StigmaPalette.GlassTop.copy(alpha = 0.84f),
                                ),
                            )
                        } else {
                            StigmaBrushes.FrostedFloat
                        },
                    borderBrush = borderBrush,
                    borderWidth = if (parsed.isActiveHighlight) 1.dp else 0.75.dp,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        EraFuncIcon(
            iconKey = parsed.iconKey,
            gameDir = gameDir,
            size = 32.dp,
            accent = parsed.accent,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = parsed.title,
                color = if (parsed.isActiveHighlight) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            parsed.subtitle?.let { sub ->
                Text(
                    text = sub,
                    color = StigmaPalette.TextTertiary,
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        parsed.badge?.let { badgeText ->
            val badgeBg =
                when (badgeText) {
                    "ON" -> StigmaPalette.Emerald.copy(alpha = 0.22f)
                    "OFF" -> StigmaPalette.GlassSoft
                    else -> parsed.accent.copy(alpha = 0.16f)
                }
            Text(
                text = badgeText,
                color = parsed.accent,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}
