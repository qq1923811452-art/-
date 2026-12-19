@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "NestedBlockDepth",
    "TooManyFunctions",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

/** 单条解析后的成就里程碑。 */
internal data class EraAchievementEntry(
    val unlocked: Boolean,
    val tierLabel: String,
    val name: String,
    val condition: String,
    val bonuses: List<String>,
)

/** 通用 Era 成就与伤害词条总览模型。 */
internal data class EraAchievementMenuModel(
    val headerTitle: String,
    val unlockedCount: Int,
    val totalCount: Int,
    val summaryBonuses: List<Pair<String, String>>,
    val activeFilterLabel: String?,
    val categoryButtons: List<TurnButtonItem>,
    val tierButtons: List<TurnButtonItem>,
    val utilityButtons: List<TurnButtonItem>,
    val entries: List<EraAchievementEntry>,
)

private val ACH_HEADER_KEYWORDS = listOf("成就与伤害词条", "成就词条", "成就总览", "成就完成度", "奖杯")
private val ACH_BUILD_EXCLUDE_KEYWORDS =
    listOf("构筑与里程碑总览", "构筑总览", "配装总览", "一键切换 Build", "Build 预设", "当前生效配装")
private val PROGRESS_REGEX = Regex("""(\d+)\s*/\s*(\d+)""")
private val ACH_ENTRY_REGEX =
    Regex("""\[(已解锁|未解锁)]\s*\[([^\]]+)]\s*【([^】]+)】\s*(?:[｜|]\s*条件\s*[:：]\s*(.+))?""")
private val BONUS_PAIR_REGEX = Regex("""(全伤|暴击伤害|暴伤|独立乘区)\s*([+\-]?\d[\d.,]*[%％]?)""")
private val LEADING_BROKEN_BRACKET_NUM = Regex("""^\s*[\[［【]?\s*-?\d+\s*[\]］】]\s*""")

/** 清洗折行导致的残留前缀编号与孤立括号（如 `00] 全部总览(分页)` → `全部总览(分页)`，孤立 `[` → 空串跳过）。 */
private fun cleanAchievementButtonLabel(raw: String): String {
    val stripped =
        LEADING_BROKEN_BRACKET_NUM
            .replace(raw.trim(), "")
            .trim('[', ']', '［', '］', '【', '】', ' ')
    if (stripped.isEmpty()) return ""
    if (stripped.all { it.isDigit() || it in "[]［］【】()（）·・-—|/ " }) return ""
    return stripped
}

/**
 * 尝试将当前自适应菜单解析为通用「成就与词条里程碑」界面；非成就界面返回 null。
 */
@Suppress("LoopWithTooManyJumpStatements")
internal fun parseEraAchievementMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
): EraAchievementMenuModel? {
    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val joined = (listOf(title) + contextTexts).joinToString("\n")
    val hasAchRows = contextTexts.any { ACH_ENTRY_REGEX.containsMatchIn(it) }
    val hasBuildOverviewSignals =
        ACH_BUILD_EXCLUDE_KEYWORDS.any { joined.contains(it, ignoreCase = true) } ||
            (joined.contains("构筑") && items.any { it.label.contains("预设") })
    if (hasBuildOverviewSignals && !hasAchRows) return null
    val hasAchHeader =
        ACH_HEADER_KEYWORDS.any { joined.contains(it, ignoreCase = true) } ||
            (joined.contains("里程碑") && (joined.contains("成就") || joined.contains("已解锁进度")))
    if (!hasAchHeader && !hasAchRows) return null

    var unlocked = 0
    var total = 0
    val summaryBonuses = LinkedHashMap<String, String>()
    var activeFilter: String? = null
    val entries = ArrayList<EraAchievementEntry>()

    var idx = 0
    while (idx < contextTexts.size) {
        val line = contextTexts[idx]
        if (line.contains("已解锁进度") || (total == 0 && PROGRESS_REGEX.containsMatchIn(line))) {
            PROGRESS_REGEX.find(line)?.let { m ->
                unlocked = m.groupValues[1].toIntOrNull() ?: unlocked
                total = m.groupValues[2].toIntOrNull() ?: total
            }
        }
        if (line.contains("当前生效总加成") || line.contains("总加成")) {
            for (m in BONUS_PAIR_REGEX.findAll(line)) {
                summaryBonuses[m.groupValues[1]] = m.groupValues[2]
            }
        }
        if (line.contains("当前分类") || line.contains("当前难度档位") || line.contains("全部成就总览")) {
            activeFilter = line.trim('□', '■', ' ', '◈')
        }
        val entryMatch = ACH_ENTRY_REGEX.find(line)
        if (entryMatch != null) {
            val isUnlocked = entryMatch.groupValues[1] == "已解锁"
            val tier = entryMatch.groupValues[2].trim()
            val name = entryMatch.groupValues[3].trim()
            val cond = entryMatch.groupValues.getOrNull(4)?.trim().orEmpty()
            val bonuses = ArrayList<String>()
            val nextLine = contextTexts.getOrNull(idx + 1).orEmpty()
            if (nextLine.contains("加成") || BONUS_PAIR_REGEX.containsMatchIn(nextLine)) {
                for (bm in BONUS_PAIR_REGEX.findAll(nextLine)) {
                    bonuses += "${bm.groupValues[1]} ${bm.groupValues[2]}"
                }
                idx++
            }
            entries += EraAchievementEntry(isUnlocked, tier, name, cond, bonuses)
        }
        idx++
    }

    val categories = ArrayList<TurnButtonItem>()
    val tiers = ArrayList<TurnButtonItem>()
    val utilities = ArrayList<TurnButtonItem>()
    for (item in items) {
        if (isSectionHeaderLabel(item.label)) continue
        val clean = cleanAchievementButtonLabel(item.label)
        if (clean.isEmpty()) continue
        val normalizedItem = item.copy(label = clean)
        when {
            clean.startsWith("档位") || clean.contains("全部总览") -> tiers += normalizedItem
            clean.contains("刷新") -> utilities += normalizedItem
            else -> categories += normalizedItem
        }
    }

    return EraAchievementMenuModel(
        headerTitle = "诸天成就与里程碑",
        unlockedCount = unlocked,
        totalCount = total.coerceAtLeast(entries.size),
        summaryBonuses = summaryBonuses.entries.map { it.key to it.value },
        activeFilterLabel = activeFilter,
        categoryButtons = categories,
        tierButtons = tiers,
        utilityButtons = utilities,
        entries = entries,
    )
}

private fun achievementTierAccent(tier: String): Color =
    when {
        tier.contains("真无限") || tier.contains("神话") -> StigmaPalette.Crimson
        tier.contains("地狱") || tier.contains("传说") -> StigmaPalette.StigmaGoldBright
        tier.contains("噩梦") || tier.contains("史诗") -> StigmaPalette.StarlightHighlight
        tier.contains("困难") || tier.contains("精良") -> StigmaPalette.CyanGlow
        else -> StigmaPalette.Emerald
    }

private fun shortenAchievementBonusLabel(rawKey: String): String =
    when (rawKey) {
        "暴击伤害" -> "暴伤"
        "独立乘区" -> "独立"
        else -> rawKey
    }

private fun shortenAchievementCategoryLabel(clean: String): String =
    when (clean) {
        "BLACK SOULS" -> "黑魂"
        "约会大作战" -> "约战"
        "东方幻想乡" -> "幻想乡"
        else -> clean
    }

/**
 * 星穹铁道「成就」风格磨砂界面：
 * - 宽屏左侧 112dp 世界分类磨砂竖轨 + 总完成度进度条，彻底取消横向 13 胶囊截断；
 * - 右侧单行融合「难度档位 + 刷新 + 三大总加成微胶囊」，主区双列通透磨砂成就铭牌。
 */
@Composable
internal fun EraAchievementMenuBody(
    model: EraAchievementMenuModel,
    gameDir: String?,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val progress =
        if (model.totalCount > 0) {
            model.unlockedCount.toFloat() / model.totalCount.toFloat()
        } else {
            0f
        }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isWide = maxWidth >= 560.dp
        val gridCols = if (maxWidth >= 660.dp) 2 else 1

        if (isWide && model.categoryButtons.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 左侧：完成度摘要 + 世界分类磨砂竖轨
                AchievementLeftWorldRail(
                    model = model,
                    progress = progress,
                    gameDir = gameDir,
                    onPick = onPick,
                )

                // 右侧：单行档位与总加成 + 双列通透成就卡
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AchievementTierAndBonusBar(
                        model = model,
                        onPick = onPick,
                    )
                    AchievementCardGrid(
                        entries = model.entries,
                        columns = gridCols,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // 窄屏紧凑单行进度 + 三大加成
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .stigmaFrostedGlass(
                                shape = StigmaShape.CardSmall,
                                backgroundBrush = StigmaBrushes.InsetPanel,
                                borderBrush = StigmaBrushes.HairlineBorder,
                                borderWidth = 0.65.dp,
                            )
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    EraFuncIcon(
                        iconKey = EraIconKey.ACHIEVEMENT,
                        gameDir = gameDir,
                        size = 24.dp,
                        accent = StigmaPalette.StigmaGoldBright,
                        showFrame = false,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = model.activeFilterLabel ?: "诸天成就",
                                color = StigmaPalette.StigmaGoldBright,
                                style = EraStigmaTypography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${model.unlockedCount}/${model.totalCount}",
                                color = StigmaPalette.TextPrimary,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        StigmaProgressBar(progress = progress, height = 4.dp)
                    }
                }

                if (model.categoryButtons.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        model.categoryButtons.forEach { btn ->
                            val selected = model.activeFilterLabel?.contains(btn.label) == true
                            StigmaTabPill(
                                label = shortenAchievementCategoryLabel(btn.label),
                                selected = selected,
                                accent = StigmaPalette.StigmaGoldBright,
                                height = 26.dp,
                                onClick = { onPick(btn) },
                            )
                        }
                    }
                }
                AchievementTierAndBonusBar(model = model, onPick = onPick)
                AchievementCardGrid(
                    entries = model.entries,
                    columns = 1,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}

@Composable
private fun AchievementLeftWorldRail(
    model: EraAchievementMenuModel,
    progress: Float,
    gameDir: String?,
    onPick: (TurnButtonItem) -> Unit,
) {
    Column(
        modifier = Modifier.width(114.dp).fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // 顶部精炼完成度磨砂卡
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.FrostedFloat,
                        borderBrush = StigmaBrushes.GoldBorder,
                        borderWidth = 0.75.dp,
                    )
                    .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                EraFuncIcon(
                    iconKey = EraIconKey.ACHIEVEMENT,
                    gameDir = gameDir,
                    size = 18.dp,
                    accent = StigmaPalette.StigmaGoldBright,
                    showFrame = false,
                )
                Text(
                    text = "${model.unlockedCount} / ${model.totalCount}",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
            }
            StigmaProgressBar(progress = progress, height = 4.dp)
        }

        // 世界分类竖向磨砂列表
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush = StigmaBrushes.HairlineBorder,
                        borderWidth = 0.65.dp,
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp, horizontal = 5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            model.categoryButtons.forEach { btn ->
                val selected = model.activeFilterLabel?.contains(btn.label) == true
                val interaction = remember { MutableInteractionSource() }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .stigmaPressScale(interactionSource = interaction, pressedScale = 0.96f)
                            .clip(StigmaShape.Chip)
                            .background(
                                if (selected) {
                                    Brush.horizontalGradient(
                                        listOf(StigmaPalette.StigmaGoldSoft, Color.Transparent),
                                    )
                                } else {
                                    Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                                },
                            )
                            .clickable(interactionSource = interaction, indication = null) { onPick(btn) }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .width(2.5.dp)
                                .height(if (selected) 15.dp else 0.dp)
                                .clip(StigmaShape.Pill)
                                .background(StigmaPalette.StigmaGoldBright),
                    )
                    Text(
                        text = shortenAchievementCategoryLabel(btn.label),
                        color = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** 单行融合顶栏：左难度档位/刷新 + 右三大生效伤害总加成微胶囊。 */
@Composable
private fun AchievementTierAndBonusBar(
    model: EraAchievementMenuModel,
    onPick: (TurnButtonItem) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            model.tierButtons.forEach { btn ->
                val clean =
                    btn.label
                        .removePrefix("档位·")
                        .replace("(分页)", "")
                        .replace("（分页）", "")
                        .trim()
                val accent = achievementTierAccent(clean)
                val selected = model.activeFilterLabel?.contains(clean) == true
                StigmaActionChip(
                    label = clean,
                    onClick = { onPick(btn) },
                    accent = if (selected) StigmaPalette.TextOnGold else accent,
                    backgroundColor = if (selected) accent else accent.copy(alpha = 0.14f),
                    height = 25.dp,
                    shape = StigmaShape.Pill,
                )
            }
            model.utilityButtons.forEach { btn ->
                StigmaActionChip(
                    label = "↻ 刷新",
                    onClick = { onPick(btn) },
                    accent = StigmaPalette.Emerald,
                    backgroundColor = StigmaPalette.EmeraldSoft,
                    height = 25.dp,
                    shape = StigmaShape.Pill,
                )
            }
        }

        if (model.summaryBonuses.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.summaryBonuses.take(3).forEachIndexed { idx, (k, v) ->
                    val accent =
                        when (idx) {
                            0 -> StigmaPalette.StigmaGoldBright
                            1 -> StigmaPalette.Crimson
                            else -> StigmaPalette.CyanGlow
                        }
                    Row(
                        modifier =
                            Modifier
                                .height(25.dp)
                                .stigmaFrostedGlass(
                                    shape = StigmaShape.Pill,
                                    backgroundBrush = StigmaBrushes.InsetPanel,
                                    borderBrush =
                                        Brush.horizontalGradient(
                                            listOf(accent.copy(alpha = 0.48f), Color(0x1CFFFFFF)),
                                        ),
                                    borderWidth = 0.6.dp,
                                    accentRim = accent,
                                    showSpecularSheen = false,
                                )
                                .padding(horizontal = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = shortenAchievementBonusLabel(k),
                            color = StigmaPalette.TextTertiary,
                            fontSize = 9.sp,
                        )
                        Text(
                            text = v,
                            color = accent,
                            fontSize = 9.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AchievementCardGrid(
    entries: List<EraAchievementEntry>,
    columns: Int,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = "当前筛选下暂无成就条目",
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.bodyMedium,
            )
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        itemsIndexed(
            items = entries,
            key = { idx, e -> "${idx}_${e.name}" },
        ) { _, entry ->
            AchievementPlaqueCard(entry = entry)
        }
    }
}

/** 通透磨砂成就铭牌（去掉厚重表格全包框，已达成微光高亮、未解锁柔和暗退）。 */
@Composable
private fun AchievementPlaqueCard(entry: EraAchievementEntry) {
    val tierAccent = achievementTierAccent(entry.tierLabel)
    val bgBrush =
        if (entry.unlocked) {
            Brush.horizontalGradient(
                listOf(tierAccent.copy(alpha = 0.16f), Color(0x94151428), Color(0xA60D0D1C)),
            )
        } else {
            StigmaBrushes.InsetPanel
        }
    val borderBrush =
        if (entry.unlocked) {
            Brush.linearGradient(listOf(tierAccent.copy(alpha = 0.62f), Color(0x22FFFFFF)))
        } else {
            StigmaBrushes.HairlineBorder
        }

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .alpha(if (entry.unlocked) 1f else 0.72f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (entry.unlocked) 0.85.dp else 0.6.dp,
                    accentRim = tierAccent,
                    showSpecularSheen = entry.unlocked,
                ),
    ) {
        // 左侧柔和档位光条
        Box(
            modifier =
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(vertical = 10.dp, horizontal = 3.dp)
                    .width(2.5.dp)
                    .height(30.dp)
                    .clip(StigmaShape.Pill)
                    .background(if (entry.unlocked) tierAccent else Color(0x30FFFFFF)),
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (entry.unlocked) tierAccent.copy(alpha = 0.22f) else Color(0x400A0916))
                            .border(
                                width = 0.85.dp,
                                color = if (entry.unlocked) tierAccent else Color(0x33FFFFFF),
                                shape = CircleShape,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (entry.unlocked) "✦" else "◇",
                        color = if (entry.unlocked) tierAccent else StigmaPalette.TextTertiary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = entry.name,
                    color = if (entry.unlocked) StigmaPalette.TextPrimary else StigmaPalette.TextSecondary,
                    style = EraStigmaTypography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StigmaBadge(
                    label = entry.tierLabel,
                    accent = tierAccent,
                    backgroundColor = tierAccent.copy(alpha = 0.14f),
                )
            }

            if (entry.condition.isNotBlank()) {
                Text(
                    text = entry.condition,
                    color = StigmaPalette.TextTertiary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (entry.bonuses.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    entry.bonuses.take(3).forEach { b ->
                        Text(
                            text = b,
                            color = if (entry.unlocked) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            modifier =
                                Modifier
                                    .clip(StigmaShape.Pill)
                                    .background(Color(0x5C090814))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
}
