@file:Suppress(
    "LongMethod",
    "FunctionNaming",
    "MagicNumber",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 寻人雷达轻量缩略图缓存 + 并发限流器：
 * - 单张头像裁切缩放至 128px 方形（约 64KB），全部 167 位角色总计不足 11MB，二次进入 0ms 秒出；
 * - Semaphore(2) 限流避免 18 张卡片同时抢占 resources.pak 同步锁导致 UI 卡顿。
 */
private object EraWhereAvatarCache {
    private const val MAX_BYTES = 14 * 1024 * 1024
    private const val AVATAR_PX = 128

    private val semaphore = Semaphore(permits = 2)
    private val cache =
        object : LruCache<String, Bitmap>(MAX_BYTES) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.allocationByteCount.coerceAtLeast(1)
        }

    fun getCached(
        gameDir: String?,
        name: String,
        charaNoHint: Int?,
    ): Bitmap? {
        if (gameDir.isNullOrBlank()) return null
        val key = "$gameDir|$name|${charaNoHint ?: -1}"
        return cache.get(key)?.takeUnless { it.isRecycled }
    }

    suspend fun loadOrFetch(
        gameDir: String?,
        name: String,
        charaNoHint: Int?,
    ): Bitmap? {
        if (gameDir.isNullOrBlank()) return null
        val key = "$gameDir|$name|${charaNoHint ?: -1}"
        cache.get(key)?.takeUnless { it.isRecycled }?.let { return it }

        return semaphore.withPermit {
            cache.get(key)?.takeUnless { it.isRecycled }?.let { return@withPermit it }
            withContext(Dispatchers.IO) {
                // 优先通过 EraCharaTable 按角色名反查 CSV 真实编号，彻底杜绝按钮下标错位
                val resolvedId = EraCharaTable.idFor(gameDir, name) ?: charaNoHint
                val raw =
                    runCatching {
                        EraSpriteStore.loadPortrait(
                            gameDir = gameDir,
                            name = name,
                            charaNoHint = resolvedId,
                            heightPx = 160,
                        )?.bitmap
                    }.getOrNull() ?: return@withContext null

                val thumb = cropTopSquare(raw, AVATAR_PX)
                cache.put(key, thumb)
                thumb
            }
        }
    }

    private fun cropTopSquare(
        src: Bitmap,
        targetPx: Int,
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val side = minOf(w, h)
        val x = ((w - side) / 2).coerceAtLeast(0)
        // 偏向立绘上部 1/3 聚焦人物脸部
        val y = ((h - side) / 8).coerceIn(0, (h - side).coerceAtLeast(0))
        val cropped =
            if (w == h) {
                src
            } else {
                Bitmap.createBitmap(src, x, y, side, side)
            }
        return if (cropped.width > targetPx || cropped.height > targetPx) {
            Bitmap.createScaledBitmap(cropped, targetPx, targetPx, true).also {
                if (cropped !== src && cropped !== it) cropped.recycle()
            }
        } else {
            cropped
        }
    }
}

/** 寻人雷达单条角色卡片模型。 */
internal data class EraWhereEntry(
    val button: TurnButtonItem,
    val charaNo: Int?,
    val charaName: String,
    val regionName: String,
    val roomName: String,
    val isSleeping: Boolean,
)

/** 星铁风格全屏寻人雷达模型。 */
internal data class EraWhereMenuModel(
    val headerTitle: String,
    val entries: List<EraWhereEntry>,
    val regions: List<Pair<String, Int>>,
    val auxButtons: List<TurnButtonItem>,
)

private val WHERE_SPLIT_REGEX = Regex("""^(.+?)\s*(?:·|@|＠|：|:|—|-)\s*(.+)$""")
private val WHERE_SLEEP_REGEX = Regex("""[（(]?\s*(?:眠|睡眠中?|就寝)\s*[)）]?$""")
private val WHERE_HEADER_REGEX = Regex("""【([^】]{2,28})】""")
private val WHERE_REGION_FILTER_IDS = (899..915).toSet()
private val WHERE_INTERNAL_DEBUG_VALUE_REGEX =
    Regex("""^__[A-Za-z0-9][A-Za-z0-9_.-]*__(?:[\s:|/\\].*)?$""")
private val WHERE_WARNING_OR_SYSTEM_PREFIX_REGEX =
    Regex(
        """^(?:警告|エラー|错误|錯誤|注意|提示|调试|調試|系统|系統|(?:error|warning|warn|fatal|debug|info|notice|trace)\b)""",
        RegexOption.IGNORE_CASE,
    )
private val WHERE_DIAGNOSTIC_LOC_REGEX =
    Regex("""(?:\\|\.er[bh]\b|\.csv\b|行目|ERB/|CSV/)""", RegexOption.IGNORE_CASE)

private fun isWhereDiagnosticText(
    charaName: String,
    rawLoc: String,
): Boolean =
    WHERE_WARNING_OR_SYSTEM_PREFIX_REGEX.containsMatchIn(charaName) ||
        WHERE_DIAGNOSTIC_LOC_REGEX.containsMatchIn(rawLoc)

private val KNOWN_GENSOKYO_REGIONS =
    listOf(
        "博丽神社",
        "命莲寺",
        "人间之里",
        "雾之湖·红魔馆",
        "迷途竹林·永远亭",
        "魔法之森",
        "三途川·冥界",
        "妖怪之山·山麓",
        "妖怪之山·山顶",
        "地底·地灵殿",
        "月之都",
        "魔界",
    )

private fun splitRegionAndRoom(cleanLoc: String): Pair<String, String> {
    // 1. 优先精确识别 "地域 / 房间" 分隔符（100% 避免房间自带 · 被拆出碎片地域）
    if (cleanLoc.contains('/')) {
        val reg = cleanLoc.substringBefore('/').trim()
        val rm = cleanLoc.substringAfter('/').trim()
        if (reg.isNotEmpty() && rm.isNotEmpty()) return reg to rm
    }
    // 2. 次优先匹配幻想乡 12 大标准地域前缀
    for (known in KNOWN_GENSOKYO_REGIONS) {
        if (cleanLoc.startsWith(known)) {
            val rest = cleanLoc.removePrefix(known).trimStart('·', '・', '/', ' ', '-')
            return known to rest.ifEmpty { known }
        }
    }
    // 3. 通用兜底拆分
    val locParts = cleanLoc.split('·', '・', ' ').filter { it.isNotBlank() }
    return when {
        locParts.size >= 2 -> locParts.first() to locParts.drop(1).joinToString("·")
        else -> "其他" to cleanLoc
    }
}

/**
 * 识别寻人 / 居場所察知页面，并拆分为角色卡片列表与左侧地域分组。
 * 兼容《幻想乡新生录》与原版 eraTW `QOL_HITOSAGASI`。
 */
internal fun parseEraWhereMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
): EraWhereMenuModel? {
    if (title.contains("游戏标题") || items.size < 4) return null

    val contextTexts =
        richContextLines.map { line ->
            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
        }.filter { it.isNotEmpty() }
    val joined = (listOf(title) + contextTexts).joinToString("\n")
    val hasWhereKeyword =
        joined.contains("居場所察知") ||
            joined.contains("居场所察知") ||
            joined.contains("幻想乡寻人") ||
            joined.contains("全员居場所") ||
            joined.contains("要寻找谁") ||
            joined.contains("所在地察觉")

    val entries = ArrayList<EraWhereEntry>()
    val auxButtons = ArrayList<TurnButtonItem>()
    var hasRegionFilterButton = false
    var structuredLocCount = 0

    for (item in items) {
        val rawVal = item.button.value.trim()
        val label = item.label.trim()
        if (rawVal.isEmpty() || label.isEmpty() || WHERE_INTERNAL_DEBUG_VALUE_REGEX.matches(rawVal)) continue
        val idNum = rawVal.toIntOrNull()

        // 引擎侧地域筛选按钮 (899..915) 交由 UI 本地左侧地域轨瞬时筛选
        if ((idNum != null && idNum in WHERE_REGION_FILTER_IDS) || label == "全幻想乡") {
            hasRegionFilterButton = true
            continue
        }
        if (label.contains("按编号追踪")) {
            auxButtons += item
            continue
        }
        if (idNum == null || idNum !in 1..9999) continue

        val m = WHERE_SPLIT_REGEX.find(label)
        if (m != null) {
            val charaName = m.groupValues[1].trim()
            val rawLoc = m.groupValues[2].trim()
            val cleanLoc = WHERE_SLEEP_REGEX.replace(rawLoc, "").trim()
            if (
                charaName.length in 1..14 &&
                cleanLoc.length in 1..48 &&
                !isWhereDiagnosticText(charaName, rawLoc)
            ) {
                val sleeping = WHERE_SLEEP_REGEX.containsMatchIn(rawLoc)
                val (regionName, roomName) = splitRegionAndRoom(cleanLoc)
                if (regionName != "其他") structuredLocCount++
                entries +=
                    EraWhereEntry(
                        button = item,
                        charaNo = idNum,
                        charaName = charaName,
                        regionName = regionName,
                        roomName = roomName,
                        isSleeping = sleeping,
                    )
            }
        }
    }

    val distinctValues = entries.mapTo(HashSet()) { it.button.button.value.trim() }.size
    val distinctNames = entries.mapTo(HashSet()) { it.charaName }.size
    val isWhereScreen =
        (hasWhereKeyword && entries.size >= 2) ||
            (
                entries.size >= 12 &&
                    entries.size * 2 >= items.size &&
                    distinctValues >= 8 &&
                    distinctNames >= 8 &&
                    (hasRegionFilterButton || structuredLocCount * 2 >= entries.size)
            )
    if (!isWhereScreen) return null

    val regionCounts = LinkedHashMap<String, Int>()
    for (e in entries) {
        regionCounts[e.regionName] = (regionCounts[e.regionName] ?: 0) + 1
    }
    val regions =
        buildList {
            add("全部" to entries.size)
            regionCounts.entries.forEach { (k, v) -> add(k to v) }
        }

    val extractedHeader =
        contextTexts.firstNotNullOfOrNull { WHERE_HEADER_REGEX.find(it)?.groupValues?.getOrNull(1) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "幻想乡寻人"

    return EraWhereMenuModel(
        headerTitle = extractedHeader,
        entries = entries,
        regions = regions,
        auxButtons = auxButtons,
    )
}

/** 星铁风格全屏寻人雷达正文（嵌入 EraAdaptiveMenu 的星铁全屏零顶栏壳）。 */
@Composable
internal fun EraWhereMenuBody(
    model: EraWhereMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedRegion by remember(model.entries.size) { mutableStateOf("全部") }
    var searchQuery by remember { mutableStateOf("") }
    var awakeFilter by remember { mutableStateOf(0) } // 0=全部 1=活跃 2=睡眠

    val filtered =
        remember(model.entries, selectedRegion, searchQuery, awakeFilter) {
            val q = searchQuery.trim()
            model.entries.filter { e ->
                val matchRegion = selectedRegion == "全部" || e.regionName == selectedRegion
                val matchState =
                    when (awakeFilter) {
                        1 -> !e.isSleeping
                        2 -> e.isSleeping
                        else -> true
                    }
                val matchQuery =
                    q.isEmpty() ||
                        e.charaName.contains(q, ignoreCase = true) ||
                        e.regionName.contains(q, ignoreCase = true) ||
                        e.roomName.contains(q, ignoreCase = true)
                matchRegion && matchState && matchQuery
            }
        }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 顶部星铁搜索与状态筛选条
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .weight(1f)
                        .height(32.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(StigmaPalette.GlassSoft)
                        .border(0.75.dp, StigmaPalette.StigmaGoldHairline, RoundedCornerShape(16.dp))
                        .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "⌕",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 12.sp,
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "搜索角色或地点 (${filtered.size}/${model.entries.size})",
                            color = StigmaPalette.TextTertiary,
                            fontSize = 10.5.sp,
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
                                fontSize = 11.sp,
                            ),
                        cursorBrush = SolidColor(StigmaPalette.StigmaGoldBright),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Text(
                        text = "✕",
                        color = StigmaPalette.TextSecondary,
                        fontSize = 10.5.sp,
                        modifier = Modifier.clickable { searchQuery = "" }.padding(2.dp),
                    )
                }
            }

            WhereFilterPill("全部", awakeFilter == 0, StigmaPalette.StigmaGoldBright) { awakeFilter = 0 }
            WhereFilterPill("清醒", awakeFilter == 1, StigmaPalette.Emerald) { awakeFilter = 1 }
            WhereFilterPill("睡眠", awakeFilter == 2, StigmaPalette.CyanGlow) { awakeFilter = 2 }
            model.auxButtons.firstOrNull()?.let { aux ->
                WhereFilterPill("按编号", false, StigmaPalette.RoseAccent) { onPick(aux) }
            }
        }

        if (isLandscape) {
            Row(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LazyColumn(
                    modifier =
                        Modifier
                            .width(126.dp)
                            .fillMaxHeight()
                            .stigmaFrostedGlass(
                                shape = StigmaShape.CardSmall,
                                backgroundBrush = StigmaBrushes.InsetPanel,
                                borderBrush = StigmaBrushes.HairlineBorder,
                                borderWidth = 0.65.dp,
                                showSpecularSheen = false,
                            )
                            .padding(vertical = 6.dp, horizontal = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(model.regions, key = { it.first }) { (reg, cnt) ->
                        WhereRegionRailItem(
                            label = reg,
                            count = cnt,
                            selected = selectedRegion == reg,
                            onClick = { selectedRegion = reg },
                        )
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 166.dp),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    itemsIndexed(
                        filtered,
                        key = { index, entry -> "${index}_${entry.button.button.value}_${entry.charaName}" },
                    ) { _, entry ->
                        EraWhereCharaCard(
                            entry = entry,
                            gameDir = gameDir,
                            onClick = { onPick(entry.button) },
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                model.regions.forEach { (reg, cnt) ->
                    WhereFilterPill(
                        label = "$reg ($cnt)",
                        selected = selectedRegion == reg,
                        accent = StigmaPalette.StigmaGoldBright,
                    ) { selectedRegion = reg }
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 12.dp),
            ) {
                itemsIndexed(
                    filtered,
                    key = { index, entry -> "${index}_${entry.button.button.value}_${entry.charaName}" },
                ) { _, entry ->
                    EraWhereCharaCard(
                        entry = entry,
                        gameDir = gameDir,
                        onClick = { onPick(entry.button) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WhereRegionRailItem(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) StigmaPalette.StigmaGoldSoft else Color.Transparent
    val borderColor = if (selected) StigmaPalette.StigmaGoldHairline else Color.Transparent
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(bg)
                .border(0.75.dp, borderColor, RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
            fontSize = 10.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "$count",
            color = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
            fontSize = 9.5.sp,
        )
    }
}

@Composable
private fun WhereFilterPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) accent.copy(alpha = 0.22f) else StigmaPalette.GlassSoft,
        border = BorderStroke(0.7.dp, if (selected) accent.copy(alpha = 0.72f) else StigmaPalette.StigmaGoldHairline),
        modifier = Modifier.height(28.dp).clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (selected) accent else StigmaPalette.TextSecondary,
                fontSize = 10.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun EraWhereCharaCard(
    entry: EraWhereEntry,
    gameDir: String?,
    onClick: () -> Unit,
) {
    val cached =
        remember(gameDir, entry.charaName, entry.charaNo) {
            EraWhereAvatarCache.getCached(gameDir, entry.charaName, entry.charaNo)
        }
    val portraitBitmap by
        produceState<Bitmap?>(initialValue = cached, gameDir, entry.charaName, entry.charaNo) {
            if (value == null) {
                value = EraWhereAvatarCache.loadOrFetch(gameDir, entry.charaName, entry.charaNo)
            }
        }

    val interaction = remember { MutableInteractionSource() }
    val stateAccent = if (entry.isSleeping) StigmaPalette.CyanGlow else StigmaPalette.Emerald
    val cardBorder =
        if (entry.isSleeping) {
            Brush.linearGradient(listOf(StigmaPalette.CyanGlow.copy(alpha = 0.35f), StigmaPalette.StigmaGoldHairline))
        } else {
            StigmaBrushes.HairlineBorder
        }

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(64.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.FrostedFloat,
                    borderBrush = cardBorder,
                    borderWidth = 0.75.dp,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(StigmaPalette.VoidPurple.copy(alpha = 0.78f))
                    .border(0.8.dp, stateAccent.copy(alpha = 0.55f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = portraitBitmap
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = entry.charaName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = entry.charaName.take(1),
                    color = StigmaPalette.StigmaGoldBright,
                    fontFamily = FontFamily.Serif,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(stateAccent),
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = entry.charaName,
                    color = StigmaPalette.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (entry.isSleeping) {
                    Text(
                        text = "眠",
                        color = StigmaPalette.CyanGlow,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(StigmaPalette.CyanSoft)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = entry.roomName,
                color = StigmaPalette.StigmaGoldBright,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = entry.regionName,
                color = StigmaPalette.TextTertiary,
                fontSize = 9.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
