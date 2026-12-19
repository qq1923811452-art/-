@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
    "TooManyFunctions",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

/** 单条 Build 预设快捷切换项。 */
internal data class EraBuildPresetOption(
    val button: TurnButtonItem,
    val badgeTag: String,
    val title: String,
)

/** 当前生效配装的单个槽位分组展示。 */
internal data class EraBuildEquippedGroup(
    val label: String,
    val accent: Color,
    val names: List<String>,
)

/** 通用 Era 构筑总览与预设切换解析模型。 */
internal data class EraBuildOverviewMenuModel(
    val headerTitle: String,
    val observerTitle: String?,
    val winCountText: String?,
    val oathSummary: String?,
    val oathMulText: String?,
    val resources: List<Pair<String, String>>,
    val peakSingleHit: String?,
    val peakDps: String?,
    val peakCritTier: String?,
    val equippedGroups: List<EraBuildEquippedGroup>,
    val rawLoadoutFallback: String?,
    val recentBattleSummary: String?,
    val extraNotes: List<Pair<String, String>>,
    val presets: List<EraBuildPresetOption>,
    val utilityButtons: List<TurnButtonItem>,
)

private val BUILD_HEADER_KEYWORDS =
    listOf("构筑与里程碑总览", "构筑总览", "配装总览", "里程碑总览", "Build 预设", "Build总览", "构筑方案")
private val BUILD_EXCLUDE_KEYWORDS =
    listOf("成就与伤害词条", "已解锁进度", "角色档案", "角色完整档案", "道具培育台")
private val PRESET_BUTTON_KEYWORDS =
    listOf("预设", "Build", "构筑方案", "流派", "配装方案")
private val BUILD_RESOURCE_REGEX =
    Regex("""(水晶|共鸣之尘|星灵结晶|法则碎片|金币|积分|点数)\s*[:：]?\s*(\d[\d,]*)""")
private val BUILD_PRESET_SPLIT_REGEX =
    Regex("""^(预设\s*\d+|方案\s*\d+|Build\s*\d+)\s*[·・:：\-—]\s*(.+)$""", RegexOption.IGNORE_CASE)
private val BUILD_TITLE_BRACKET_REGEX = Regex("""【([^】]+)】""")
private val BUILD_WIN_REGEX = Regex("""胜场\s*[:：]?\s*(\d+)""")
private val BUILD_MUL_REGEX = Regex("""乘区\s*[:：]\s*([^\s｜|]+)""")

/**
 * 尝试将当前自适应菜单解析为通用「构筑总览与预设切换」界面；
 * 优先级高于成就页，避免「构筑与里程碑总览」被成就关键词抢先误判。
 */
internal fun parseEraBuildOverviewMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    catalog: GearCatalog?,
): EraBuildOverviewMenuModel? {
    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val cleanItems = items.filterNot { isSectionHeaderLabel(it.label) }
    val joinedContext = (listOf(title) + contextTexts).joinToString("\n")
    val joinedAll = (listOf(joinedContext) + cleanItems.map { it.label }).joinToString("\n")

    if (BUILD_EXCLUDE_KEYWORDS.any { joinedAll.contains(it, ignoreCase = true) }) return null

    val hasBuildHeader = BUILD_HEADER_KEYWORDS.any { joinedContext.contains(it, ignoreCase = true) }
    val hasPresetButtons =
        cleanItems.any { item ->
            PRESET_BUTTON_KEYWORDS.any { kw -> item.label.contains(kw, ignoreCase = true) }
        }
    val hasBuildContext =
        joinedContext.contains("构筑") || joinedContext.contains("当前生效配装") || joinedContext.contains("配装")
    if (!hasBuildHeader && !(hasBuildContext && hasPresetButtons)) return null

    val merged = mergeWrappedBuildLines(contextTexts)
    var observerTitle: String? = null
    var winCountText: String? = null
    var oathSummary: String? = null
    var oathMulText: String? = null
    val resources = LinkedHashMap<String, String>()
    var peakSingleHit: String? = null
    var peakDps: String? = null
    var peakCritTier: String? = null
    var equippedGroups: List<EraBuildEquippedGroup> = emptyList()
    var rawLoadoutFallback: String? = null
    var recentBattleSummary: String? = null
    val extraNotes = ArrayList<Pair<String, String>>()

    for (line in merged) {
        if (line.startsWith("◈") && (line.contains("总览") || line.contains("构筑"))) continue

        if (line.contains("观测者称号") || line.contains("称号")) {
            BUILD_TITLE_BRACKET_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                observerTitle = it
            }
            BUILD_WIN_REGEX.find(line)?.groupValues?.getOrNull(1)?.let { winCountText = "$it 胜" }
            continue
        }
        if (line.contains("誓约配偶") || (line.contains("配偶") && line.contains("乘区"))) {
            val parts = line.split('｜', '|').map { it.trim() }
            parts.firstOrNull { it.contains("配偶") }?.let { seg ->
                oathSummary = seg.substringAfter("：", seg.substringAfter(":", seg)).trim()
            }
            BUILD_MUL_REGEX.find(line)?.groupValues?.getOrNull(1)?.let { oathMulText = it.trim() }
            continue
        }
        if (line.startsWith("资源") || BUILD_RESOURCE_REGEX.findAll(line).count() >= 2) {
            for (m in BUILD_RESOURCE_REGEX.findAll(line)) {
                resources[m.groupValues[1]] = m.groupValues[2]
            }
            continue
        }
        if (line.contains("BOSS 房记录") || line.contains("木桩记录") || line.contains("单发峰值")) {
            line.split('｜', '|').map { it.trim() }.forEach { seg ->
                when {
                    seg.contains("单发峰值") ->
                        peakSingleHit = seg.substringAfter("单发峰值").trimStart(':', '：', ' ').ifEmpty { null }
                    seg.contains("秒伤峰值") ->
                        peakDps = seg.substringAfter("秒伤峰值").trimStart(':', '：', ' ').ifEmpty { null }
                    seg.contains("最高超爆") ->
                        peakCritTier = seg.substringAfter("最高超爆").trimStart(':', '：', ' ').ifEmpty { null }
                }
            }
            continue
        }
        if (line.startsWith("当前生效配装") || line.startsWith("当前配装")) {
            val payload = line.substringAfter("：", line.substringAfter(":", "")).trim()
            val parsed = parseBuildLoadoutSummary(payload, catalog)
            if (parsed.isNotEmpty()) {
                equippedGroups = parsed
            } else if (payload.isNotEmpty()) {
                rawLoadoutFallback = payload
            }
            continue
        }
        if (line.startsWith("最近战报")) {
            recentBattleSummary = line.substringAfter("：", line.substringAfter(":", "")).trim().ifEmpty { null }
            continue
        }
        val colonIdx = line.indexOf('：').takeIf { it in 1..10 } ?: line.indexOf(':').takeIf { it in 1..10 }
        if (colonIdx != null) {
            val key = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            if (value.isNotBlank()) {
                extraNotes += key to value
            }
        }
    }

    val presets = ArrayList<EraBuildPresetOption>()
    val utilities = ArrayList<TurnButtonItem>()
    for (item in cleanItems) {
        val clean = item.label.trim().removeSurrounding("[", "]").trim()
        if (clean.isEmpty()) continue
        val isPreset = PRESET_BUTTON_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
        if (isPreset) {
            val m = BUILD_PRESET_SPLIT_REGEX.find(clean)
            val tag = m?.groupValues?.getOrNull(1)?.trim() ?: "预设 ${presets.size + 1}"
            val name = m?.groupValues?.getOrNull(2)?.trim()?.ifEmpty { clean } ?: clean
            presets += EraBuildPresetOption(button = item, badgeTag = tag, title = name)
        } else {
            utilities += item
        }
    }

    return EraBuildOverviewMenuModel(
        headerTitle = "构筑总览",
        observerTitle = observerTitle,
        winCountText = winCountText,
        oathSummary = oathSummary,
        oathMulText = oathMulText,
        resources = resources.entries.map { it.key to it.value },
        peakSingleHit = peakSingleHit,
        peakDps = peakDps,
        peakCritTier = peakCritTier,
        equippedGroups = equippedGroups,
        rawLoadoutFallback = rawLoadoutFallback,
        recentBattleSummary = recentBattleSummary,
        extraNotes = extraNotes,
        presets = presets,
        utilityButtons = utilities,
    )
}

private fun mergeWrappedBuildLines(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    val startRegex =
        Regex("""^(?:◈|观测者称号|誓约配偶|时空收束|资源|BOSS\s*房记录|木桩记录|当前生效配装|当前配装|最近战报|□)""")
    for (raw in lines) {
        val t = raw.trim()
        if (t.isEmpty()) continue
        if (out.isEmpty() || startRegex.containsMatchIn(t)) {
            out += t
        } else {
            out[out.lastIndex] = out.last() + t
        }
    }
    return out
}

private fun parseBuildLoadoutSummary(
    rawPayload: String,
    catalog: GearCatalog?,
): List<EraBuildEquippedGroup> {
    if (!rawPayload.contains("=")) return emptyList()
    val kv = LinkedHashMap<String, String>()
    rawPayload.split('|').forEach { token ->
        val idx = token.indexOf('=')
        if (idx > 0) {
            kv[token.substring(0, idx).trim().uppercase()] = token.substring(idx + 1).trim()
        }
    }
    if (kv.isEmpty()) return emptyList()

    fun resolveIds(
        csv: String?,
        resolver: (String) -> String?,
    ): List<String> =
        csv.orEmpty()
            .split(',')
            .map { GearCatalogLoader.normalizeGearId(it) }
            .filter { it.isNotEmpty() }
            .mapNotNull { id -> resolver(id) ?: id.takeIf { catalog == null } }

    val groups = ArrayList<EraBuildEquippedGroup>()
    val mainWeapons = resolveIds(kv["M_WEP"]) { GearCatalogLoader.resolveWeapon(catalog, it)?.name }
    if (mainWeapons.isNotEmpty()) {
        groups += EraBuildEquippedGroup("主套武器", StigmaPalette.StigmaGoldBright, mainWeapons)
    }
    val mainOutfit = resolveIds(kv["M_OUT"]) { GearCatalogLoader.resolveOutfit(catalog, it)?.name }
    if (mainOutfit.isNotEmpty()) {
        groups += EraBuildEquippedGroup("主套服装", StigmaPalette.CyanGlow, mainOutfit)
    }
    val subWeapons = resolveIds(kv["S_WEP"]) { GearCatalogLoader.resolveWeapon(catalog, it)?.name }
    if (subWeapons.isNotEmpty()) {
        groups += EraBuildEquippedGroup("备用武器", StigmaPalette.StarlightHighlight, subWeapons)
    }
    val subOutfit = resolveIds(kv["S_OUT"]) { GearCatalogLoader.resolveOutfit(catalog, it)?.name }
    if (subOutfit.isNotEmpty()) {
        groups += EraBuildEquippedGroup("备用服装", StigmaPalette.Emerald, subOutfit)
    }
    val badges = resolveIds(kv["BADGES"]) { GearCatalogLoader.resolveBadge(catalog, it)?.name }
    if (badges.isNotEmpty()) {
        groups += EraBuildEquippedGroup("圣痕徽章", StigmaPalette.StigmaGold, badges)
    }
    val familiar = resolveIds(kv["FAM"]) { GearCatalogLoader.resolveFamiliar(catalog, it)?.name }
    if (familiar.isNotEmpty()) {
        groups += EraBuildEquippedGroup("出战使魔", StigmaPalette.RoseAccent, familiar)
    }
    return groups
}

private fun shortBuildResourceName(raw: String): String =
    when {
        raw.contains("尘") -> "尘"
        raw.contains("星灵") -> "星灵"
        raw.contains("碎片") -> "碎片"
        else -> raw
    }

/**
 * 星铁风构筑总览与 Build 预设展台：
 * - 顶部单行融合观测者头衔、誓约与 4 项资源胶囊；
 * - 下半均衡双栏：左栏完整呈现当前生效配装与战报（零截断），右栏承载峰值三联卡 + 通透磨砂预设卡 + 维护入口（零黑空）。
 */
@Composable
internal fun EraBuildOverviewMenuBody(
    model: EraBuildOverviewMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 1. 顶部单行磨砂观测者与资产条
        BuildObserverBannerBar(
            model = model,
            gameDir = gameDir,
            compactResources = isLandscape,
        )

        // 2. 下半均衡双栏（竖屏纵向顺排）
        if (isLandscape) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BuildLoadoutShowcaseColumn(
                    model = model,
                    scrollable = true,
                    modifier = Modifier.weight(1.12f).fillMaxHeight(),
                )
                BuildPresetsAndPeakColumn(
                    model = model,
                    onPick = onPick,
                    scrollable = true,
                    modifier = Modifier.weight(0.95f).fillMaxHeight(),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BuildPresetsAndPeakColumn(
                    model = model,
                    onPick = onPick,
                    scrollable = false,
                    modifier = Modifier.fillMaxWidth(),
                )
                BuildLoadoutShowcaseColumn(
                    model = model,
                    scrollable = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun BuildObserverBannerBar(
    model: EraBuildOverviewMenuModel,
    gameDir: String?,
    compactResources: Boolean,
) {
    StigmaGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.FrostedFloat,
        borderBrush = StigmaBrushes.GoldBorder,
        borderWidth = 0.75.dp,
        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            EraFuncIcon(
                iconKey = EraIconKey.LOADOUT,
                gameDir = gameDir,
                size = 26.dp,
                accent = StigmaPalette.StigmaGoldBright,
                showFrame = false,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = model.observerTitle ?: "星穹观测者",
                        color = StigmaPalette.StigmaGoldBright,
                        style = EraStigmaTypography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    model.winCountText?.let { win ->
                        StigmaBadge(
                            label = win,
                            accent = StigmaPalette.Emerald,
                            backgroundColor = StigmaPalette.EmeraldSoft,
                        )
                    }
                    model.oathMulText?.let { mul ->
                        StigmaBadge(
                            label = "♥ $mul",
                            accent = StigmaPalette.RoseAccent,
                            backgroundColor = StigmaPalette.RoseSoft,
                        )
                    }
                    model.oathSummary?.let { oath ->
                        Text(
                            text = "· $oath",
                            color = StigmaPalette.TextSecondary,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (compactResources && model.resources.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    model.resources.take(4).forEachIndexed { idx, (label, amount) ->
                        val accent =
                            when (idx % 4) {
                                0 -> StigmaPalette.StigmaGoldBright
                                1 -> StigmaPalette.StarlightHighlight
                                2 -> StigmaPalette.CyanGlow
                                else -> StigmaPalette.Emerald
                            }
                        Row(
                            modifier =
                                Modifier
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.Pill,
                                        backgroundBrush = StigmaBrushes.InsetPanel,
                                        borderBrush =
                                            Brush.horizontalGradient(
                                                listOf(accent.copy(alpha = 0.45f), Color(0x1CFFFFFF)),
                                            ),
                                        borderWidth = 0.6.dp,
                                        accentRim = accent,
                                        showSpecularSheen = false,
                                    )
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = shortBuildResourceName(label),
                                color = StigmaPalette.TextTertiary,
                                fontSize = 9.sp,
                            )
                            Text(
                                text = amount,
                                color = accent,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BuildLoadoutShowcaseColumn(
    model: EraBuildOverviewMenuModel,
    scrollable: Boolean,
    modifier: Modifier = Modifier,
) {
    val colMod = if (scrollable) modifier.verticalScroll(rememberScrollState()) else modifier
    Column(
        modifier = colMod,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (model.equippedGroups.isNotEmpty() || model.rawLoadoutFallback != null) {
            StigmaGlassPanel(
                modifier = Modifier.fillMaxWidth(),
                shape = StigmaShape.CardSmall,
                backgroundBrush = StigmaBrushes.InsetPanel,
                borderBrush = StigmaBrushes.HairlineBorder,
                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 9.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    StigmaSectionTitle(title = "当前生效配装")
                    if (model.equippedGroups.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            model.equippedGroups.forEach { group ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .width(2.5.dp)
                                                .height(14.dp)
                                                .clip(StigmaShape.Pill)
                                                .background(group.accent),
                                    )
                                    Text(
                                        text = group.label,
                                        color = group.accent,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        modifier = Modifier.width(46.dp),
                                    )
                                    Row(
                                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        group.names.forEach { gearName ->
                                            Text(
                                                text = gearName,
                                                color = StigmaPalette.TextPrimary,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                modifier =
                                                    Modifier
                                                        .stigmaFrostedGlass(
                                                            shape = StigmaShape.Pill,
                                                            backgroundBrush =
                                                                Brush.horizontalGradient(
                                                                    listOf(
                                                                        group.accent.copy(alpha = 0.16f),
                                                                        Color(0x66121124),
                                                                    ),
                                                                ),
                                                            borderBrush =
                                                                Brush.horizontalGradient(
                                                                    listOf(
                                                                        group.accent.copy(alpha = 0.45f),
                                                                        Color(0x1CFFFFFF),
                                                                    ),
                                                                ),
                                                            borderWidth = 0.6.dp,
                                                            accentRim = group.accent,
                                                            showSpecularSheen = false,
                                                        )
                                                        .padding(horizontal = 8.dp, vertical = 2.5.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = model.rawLoadoutFallback.orEmpty(),
                            color = StigmaPalette.TextSecondary,
                            style = EraStigmaTypography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (model.recentBattleSummary != null || model.extraNotes.isNotEmpty()) {
            StigmaGlassPanel(
                modifier = Modifier.fillMaxWidth(),
                shape = StigmaShape.CardSmall,
                backgroundBrush = StigmaBrushes.InsetPanel,
                borderBrush = StigmaBrushes.HairlineBorder,
                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 9.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    StigmaSectionTitle(title = "近期战报与记录")
                    model.recentBattleSummary?.let { summary ->
                        Text(
                            text = summary,
                            color = StigmaPalette.TextSecondary,
                            style = EraStigmaTypography.bodySmall,
                            lineHeight = 16.sp,
                        )
                    }
                    model.extraNotes.forEach { (k, v) ->
                        Text(
                            text = "$k：$v",
                            color = StigmaPalette.TextSecondary,
                            style = EraStigmaTypography.bodySmall,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BuildPresetsAndPeakColumn(
    model: EraBuildOverviewMenuModel,
    onPick: (TurnButtonItem) -> Unit,
    scrollable: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 右栏顶部：BOSS 房峰值三联磨砂卡片（填补原右侧黑空、释放左栏高度）
        if (model.peakSingleHit != null || model.peakDps != null || model.peakCritTier != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BuildStatTile("单发峰值", model.peakSingleHit ?: "—", StigmaPalette.StigmaGoldBright, Modifier.weight(1f))
                BuildStatTile("秒伤峰值", model.peakDps ?: "—", StigmaPalette.CyanGlow, Modifier.weight(1f))
                BuildStatTile("最高超爆", model.peakCritTier ?: "—", StigmaPalette.Crimson, Modifier.weight(0.85f))
            }
        }

        // 中部：去套娃通透磨砂 Build 预设速切流
        StigmaSectionTitle(title = "Build 预设速切", trailingText = "${model.presets.size} 套")
        if (model.presets.isEmpty()) {
            Box(
                modifier =
                    if (scrollable) {
                        Modifier.fillMaxWidth().weight(1f)
                    } else {
                        Modifier.fillMaxWidth().padding(vertical = 12.dp)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "暂无可切换的构筑预设",
                    color = StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.bodySmall,
                )
            }
        } else if (scrollable) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                itemsIndexed(
                    items = model.presets,
                    key = { idx, p -> "${idx}_${p.button.button.value}\u0000${p.title}" },
                ) { idx, preset ->
                    BuildPresetCard(preset = preset, index = idx, onPick = { onPick(preset.button) })
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                model.presets.forEachIndexed { idx, preset ->
                    BuildPresetCard(preset = preset, index = idx, onPick = { onPick(preset.button) })
                }
            }
        }

        // 底部维护工具入口
        if (model.utilityButtons.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                model.utilityButtons.forEach { btn ->
                    val label = btn.label.trim().removeSurrounding("[", "]").trim()
                    StigmaButton(
                        label = label,
                        onClick = { onPick(btn) },
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.fillMaxWidth().height(34.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BuildPresetCard(
    preset: EraBuildPresetOption,
    index: Int,
    onPick: () -> Unit,
) {
    val accent =
        when (index % 3) {
            0 -> StigmaPalette.StigmaGoldBright
            1 -> StigmaPalette.CyanGlow
            else -> StigmaPalette.StarlightHighlight
        }
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush =
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.16f), Color(0x94151428), Color(0xA60E0D1D)),
                        ),
                    borderBrush = Brush.linearGradient(listOf(accent.copy(alpha = 0.62f), Color(0x20FFFFFF))),
                    borderWidth = 0.8.dp,
                    accentRim = accent,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onPick)
                .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .width(2.5.dp)
                    .height(26.dp)
                    .clip(StigmaShape.Pill)
                    .background(accent),
        )
        Box(
            modifier =
                Modifier
                    .size(width = 42.dp, height = 26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = preset.badgeTag,
                color = accent,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        Text(
            text = preset.title,
            color = StigmaPalette.TextPrimary,
            style = EraStigmaTypography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "切换 ›",
            color = accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun BuildStatTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush = Brush.linearGradient(listOf(accent.copy(alpha = 0.45f), Color(0x1CFFFFFF))),
                    borderWidth = 0.65.dp,
                    accentRim = accent,
                    showSpecularSheen = false,
                )
                .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
        Text(
            text = value,
            color = accent,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
