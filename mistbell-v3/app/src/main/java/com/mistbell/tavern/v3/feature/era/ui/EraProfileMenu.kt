@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
    "MatchingDeclarationName",
    "ComplexCondition",
    "TooManyFunctions",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 通用 Era 角色档案与誓约界面解析模型。 */
internal data class EraProfileMenuModel(
    val headerTitle: String,
    val charaName: String,
    val favorText: String?,
    val favorCurrent: Int?,
    val favorTarget: Int,
    val trustText: String?,
    val oathStatus: String?,
    val isMarried: Boolean,
    val oathMulText: String?,
    val combatPowerText: String?,
    val peakPowerText: String?,
    val locationText: String?,
    val raceText: String?,
    val elementText: String?,
    val divinityText: String?,
    val sixDimStats: List<Pair<String, String>>,
    val detailRows: List<Pair<String, String>>,
    val ringButton: TurnButtonItem?,
    val growthButton: TurnButtonItem?,
    val otherButtons: List<TurnButtonItem>,
)

private val PROFILE_HEADER_REGEX = Regex("""角色(?:完整)?档案\s*[:：]\s*(.+?)(?:\s*[◈◇◆]|$)""")
private val FAVOR_REGEX = Regex("""好感度?\s*[:：]?\s*(\d+)(?:\s*[（(]([^)）]+)[)）])?""")
private val FAVOR_RATIO_REGEX = Regex("""好感\s*(\d+)\s*/\s*(\d+)""")
private val TRUST_REGEX = Regex("""信赖度?\s*[:：]?\s*(\d+)(?:\s*[（(]([^)）]+)[)）])?""")
private val OATH_MUL_REGEX = Regex("""誓约(?:全属性)?乘区\s*[:：]?\s*([×xX]?\d+(?:\.\d+)?)""")
private val SIX_DIM_PAIR_REGEX =
    Regex("""(体力|体|气力|法力|物攻|魔攻|物防|魔防|速度|速|战斗能力|教养|话术|清扫|料理|音乐|技巧|欲望)\s*[:：]?\s*(\d[\d.,eE+/]*)""")
private val GENERIC_KV_LINE_REGEX = Regex("""^[\u4e00-\u9fa5A-Za-z0-9]{1,8}\s*[:：]""")

/**
 * 尝试将当前自适应菜单解析为通用「角色档案与誓约」界面；非档案页返回 null。
 */
internal fun parseEraProfileMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
): EraProfileMenuModel? {
    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val joined = (listOf(title) + contextTexts).joinToString("\n")
    // 排除培育台界面（培育台优先由 EraGrowthMenu 处理）
    if (joined.contains("培育台") || joined.contains("道具培育台")) return null

    val headerMatch = contextTexts.firstNotNullOfOrNull { PROFILE_HEADER_REGEX.find(it) }
    val hasProfileSignals =
        headerMatch != null ||
            (joined.contains("好感度") && joined.contains("誓约状态"))
    if (!hasProfileSignals) return null

    val charaName = headerMatch?.groupValues?.getOrNull(1)?.trim('◈', '◇', '◆', '【', '】', ' ') ?: "角色档案"
    var favorText: String? = null
    var favorCur: Int? = null
    var favorTarget = 300
    var trustText: String? = null
    var oathStatus: String? = null
    var isMarried = false
    var oathMul: String? = null
    var combatPower: String? = null
    var peakPower: String? = null
    var location: String? = null
    var race: String? = null
    var element: String? = null
    var divinity: String? = null
    val sixDim = LinkedHashMap<String, String>()
    val detailRows = ArrayList<Pair<String, String>>()

    // 先将可能因行宽被 Emuera 折行的连续行重新拼接（例如 "速\n度 1260" / "六维..."）
    val mergedLines = mergeWrappedProfileLines(contextTexts)

    for (line in mergedLines) {
        // 自动过滤原始管道分隔的 AI 状态摘要行（例如 世界:ggz|地点:...|手游×1|...）
        if (line.startsWith("状态摘要") || line.count { it == '|' } >= 3) continue
        if (PROFILE_HEADER_REGEX.containsMatchIn(line)) continue

        FAVOR_REGEX.find(line)?.let { m ->
            val num = m.groupValues[1]
            val rank = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
            favorCur = num.toIntOrNull() ?: favorCur
            favorText = if (rank != null) "$num ($rank)" else num
        }
        FAVOR_RATIO_REGEX.find(line)?.let { m ->
            favorCur = m.groupValues[1].toIntOrNull() ?: favorCur
            favorTarget = m.groupValues[2].toIntOrNull() ?: favorTarget
        }
        TRUST_REGEX.find(line)?.let { m ->
            val num = m.groupValues[1]
            val rank = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
            trustText = if (rank != null) "$num ($rank)" else num
        }
        if (line.contains("誓约状态")) {
            val part = line.substringAfter("誓约状态").trimStart(':', '：', ' ').substringBefore("｜").trim()
            oathStatus = part
            isMarried = part.contains("已缔结") || part.contains("已婚")
        }
        OATH_MUL_REGEX.find(line)?.let { m ->
            val raw = m.groupValues[1]
            oathMul = if (raw.startsWith("×")) raw else "×$raw"
        }

        // 解析由 ｜ 分隔的通用字段（保留未命中固定槽位的其余键值项，避免吞掉教养/话术/所属地域等字段）
        if (line.contains("战斗能力") || line.contains("所在地") || line.contains("种族") || line.contains("巅峰战力")) {
            val extraPairs = ArrayList<Pair<String, String>>()
            line.split('｜', '|').map { it.trim() }.forEach { seg ->
                when {
                    seg.startsWith("战斗能力") -> {
                        val v = seg.substringAfter("战斗能力").trimStart(':', '：', ' ')
                        combatPower = v
                        if (v.isNotBlank()) sixDim["战斗能力"] = v
                    }
                    seg.startsWith("所在地") -> location = seg.substringAfter("所在地").trimStart(':', '：', ' ')
                    seg.startsWith("所属地域") -> {
                        val v = seg.substringAfter("所属地域").trimStart(':', '：', ' ')
                        if (v.isNotBlank()) {
                            if (race == null) race = v else extraPairs += "所属地域" to v
                        }
                    }
                    seg.startsWith("种族") -> race = seg.substringAfter("种族").trimStart(':', '：', ' ')
                    seg.startsWith("系别") -> element = seg.substringAfter("系别").trimStart(':', '：', ' ')
                    seg.startsWith("神性") -> divinity = seg.substringAfter("神性").trimStart(':', '：', ' ')
                    seg.startsWith("巅峰战力") -> peakPower = seg.substringAfter("巅峰战力").trimStart(':', '：', ' ')
                    else -> {
                        val m = SIX_DIM_PAIR_REGEX.find(seg)
                        if (m != null && seg.startsWith(m.groupValues[1])) {
                            sixDim[m.groupValues[1]] = m.groupValues[2]
                        } else {
                            val cIdx = seg.indexOf('：').takeIf { it in 1..10 } ?: seg.indexOf(':').takeIf { it in 1..10 }
                            if (cIdx != null) {
                                val k = seg.substring(0, cIdx).trim()
                                val v = seg.substring(cIdx + 1).trim()
                                if (k.isNotEmpty() && v.isNotEmpty()) extraPairs += k to v
                            }
                        }
                    }
                }
            }
            detailRows += extraPairs
            continue
        }

        if (line.startsWith("六维") || (line.startsWith("体力") && line.contains("气力"))) {
            for (m in SIX_DIM_PAIR_REGEX.findAll(line)) {
                val rawKey = m.groupValues[1]
                val stdKey =
                    when (rawKey) {
                        "体" -> "体力"
                        "速" -> "速度"
                        else -> rawKey
                    }
                sixDim[stdKey] = m.groupValues[2]
            }
            continue
        }

        if (line.contains('｜')) {
            var parsedAny = false
            line.split('｜').map { it.trim() }.forEach { seg ->
                val cIdx = seg.indexOf('：').takeIf { it in 1..10 } ?: seg.indexOf(':').takeIf { it in 1..10 }
                if (cIdx != null) {
                    val key = seg.substring(0, cIdx).trim()
                    val value = seg.substring(cIdx + 1).trim()
                    if (key !in setOf("好感度", "信赖度", "誓约状态", "状态摘要") && value.isNotBlank()) {
                        detailRows += key to value
                        parsedAny = true
                    }
                }
            }
            if (parsedAny) continue
        }

        val colonIdx = line.indexOf('：').takeIf { it in 1..10 } ?: line.indexOf(':').takeIf { it in 1..10 }
        if (colonIdx != null) {
            val key = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            if (key !in setOf("好感度", "信赖度", "誓约状态", "状态摘要") && value.isNotBlank()) {
                detailRows += key to value
            }
        }
    }

    var ringBtn: TurnButtonItem? = null
    var growthBtn: TurnButtonItem? = null
    val others = ArrayList<TurnButtonItem>()
    for (item in items) {
        if (isSectionHeaderLabel(item.label)) continue
        val clean = item.label.trim().removeSurrounding("[", "]").trim()
        when {
            clean.contains("婚戒") || clean.contains("誓约") -> ringBtn = item
            clean.contains("培育") || clean.contains("养成") -> growthBtn = item
            else -> others += item
        }
    }

    return EraProfileMenuModel(
        headerTitle = "角色档案 · $charaName",
        charaName = charaName,
        favorText = favorText,
        favorCurrent = favorCur,
        favorTarget = favorTarget,
        trustText = trustText,
        oathStatus = oathStatus,
        isMarried = isMarried,
        oathMulText = oathMul,
        combatPowerText = combatPower,
        peakPowerText = peakPower,
        locationText = location,
        raceText = race,
        elementText = element,
        divinityText = divinity,
        sixDimStats = sixDim.entries.map { it.key to it.value },
        detailRows = detailRows,
        ringButton = ringBtn,
        growthButton = growthBtn,
        otherButtons = others,
    )
}

private fun mergeWrappedProfileLines(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    val startKeyRegex =
        Regex(
            """^(?:◈|好感度?|誓约|时空收束|同位体映射组|战斗能力|种族|六维|养成|星铁线|黑魂童话线|原神神座线|龙族龙血线|""" +
                """神性权柄|专属特性|技能|已习得魔法|人设与支援|状态摘要|跨世界|所在地|所属地域|体力|气力|法力|""" +
                """基本状态|日常作息|累计绝顶|角色简介|当前口上|所持素质|着装状态|工作情报)""",
        )
    for (raw in lines) {
        val t = raw.trim()
        if (t.isEmpty()) continue
        if (out.isEmpty() || startKeyRegex.containsMatchIn(t) || GENERIC_KV_LINE_REGEX.containsMatchIn(t)) {
            out += t
        } else {
            out[out.lastIndex] = out.last() + t
        }
    }
    return out
}

/**
 * 原神角色属性与誓约界面主体：
 * 左侧立绘展柜 + 誓约进度心标，右侧六维属性矩阵 + 养成/人设情报卡 + 婚戒誓约/培育快捷入口。
 */
@Composable
internal fun EraProfileMenuBody(
    model: EraProfileMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val portrait by
        produceState<Bitmap?>(initialValue = null, gameDir, model.charaName) {
            value =
                withContext(Dispatchers.IO) {
                    val cid = EraCharaTable.idFor(gameDir, model.charaName)
                    loadCharaPanelPortrait(gameDir, cid, null, charaNameHint = model.charaName)
                }
        }

    if (isLandscape) {
        Row(
            modifier = modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProfilePortraitColumn(
                model = model,
                portrait = portrait,
                modifier = Modifier.weight(0.38f).fillMaxHeight(),
            )
            ProfileDossierColumn(
                model = model,
                onPick = onPick,
                modifier = Modifier.weight(0.62f).fillMaxHeight(),
            )
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProfilePortraitColumn(
                model = model,
                portrait = portrait,
                modifier = Modifier.fillMaxWidth().height(200.dp),
            )
            ProfileDossierColumn(
                model = model,
                onPick = onPick,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ProfilePortraitColumn(
    model: EraProfileMenuModel,
    portrait: Bitmap?,
    modifier: Modifier = Modifier,
) {
    val oathAccent = if (model.isMarried) StigmaPalette.RoseAccent else StigmaPalette.StigmaGoldBright
    StigmaCard(
        modifier = modifier,
        shape = StigmaShape.Card,
        backgroundBrush =
            Brush.verticalGradient(
                listOf(
                    if (model.isMarried) StigmaPalette.RoseSoft else StigmaPalette.SurfaceElevated,
                    StigmaPalette.VoidPurple,
                    StigmaPalette.Abyss,
                ),
            ),
        borderBrush =
            Brush.linearGradient(
                listOf(oathAccent.copy(alpha = 0.85f), StigmaPalette.StarlightHighlight.copy(alpha = 0.45f)),
            ),
        borderWidth = 1.dp,
        contentPadding = PaddingValues(0.dp),
        ornamental = true,
        ornamentColor = oathAccent,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (portrait != null) {
                val isTransparentSprite = portrait.hasAlpha()
                Image(
                    bitmap = portrait.asImageBitmap(),
                    contentDescription = model.charaName,
                    contentScale = if (isTransparentSprite) ContentScale.Fit else ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .then(if (isTransparentSprite) Modifier.padding(top = 8.dp, bottom = 52.dp) else Modifier),
                )
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Transparent,
                                        Color(0x330A0916),
                                        Color(0xEC0A0916),
                                    ),
                                ),
                            ),
                )
            } else {
                // 无立绘时使用星穹圣痕徽章居中展示
                Box(
                    modifier = Modifier.fillMaxSize().padding(bottom = 64.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(74.dp)
                                .clip(CircleShape)
                                .background(oathAccent.copy(alpha = 0.14f))
                                .border(1.2.dp, oathAccent.copy(alpha = 0.72f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = model.charaName.take(1),
                            color = oathAccent,
                            style = EraStigmaTypography.headlineLarge,
                        )
                    }
                }
            }

            // 顶部誓约/所在地浮标
            Row(
                modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.divinityText?.let { div ->
                    StigmaBadge(
                        label = "神性 $div",
                        accent = StigmaPalette.StigmaGoldBright,
                        backgroundColor = StigmaPalette.Abyss.copy(alpha = 0.82f),
                    )
                }
                if (model.isMarried) {
                    StigmaBadge(
                        label = "♥ 永恒誓约",
                        accent = StigmaPalette.RoseAccent,
                        backgroundColor = StigmaPalette.RoseSoft,
                    )
                }
            }

            // 底部角色铭牌 + 誓约好感进度条
            Column(
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = model.charaName,
                    color = StigmaPalette.TextPrimary,
                    style = EraStigmaTypography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    model.raceText?.let {
                        StigmaBadge(
                            label = it,
                            accent = StigmaPalette.StarlightHighlight,
                            backgroundColor = StigmaPalette.Abyss.copy(alpha = 0.78f),
                        )
                    }
                    model.elementText?.let {
                        StigmaBadge(
                            label = "${it}系",
                            accent = StigmaPalette.CyanGlow,
                            backgroundColor = StigmaPalette.Abyss.copy(alpha = 0.78f),
                        )
                    }
                    model.locationText?.let {
                        StigmaBadge(
                            label = it,
                            accent = StigmaPalette.StigmaGoldBright,
                            backgroundColor = StigmaPalette.Abyss.copy(alpha = 0.78f),
                        )
                    }
                }
                // 誓约/好感进度条
                val favCur = model.favorCurrent
                if (favCur != null && !model.isMarried) {
                    val ratio = (favCur.toFloat() / model.favorTarget.coerceAtLeast(1)).coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "♥ 誓约契合度",
                                color = StigmaPalette.RoseAccent,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "$favCur / ${model.favorTarget}",
                                color = StigmaPalette.TextPrimary,
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        StigmaProgressBar(
                            progress = ratio,
                            height = 5.dp,
                            startColor = StigmaPalette.RoseAccent,
                            endColor = StigmaPalette.StigmaGoldBright,
                        )
                    }
                } else if (model.oathStatus != null) {
                    Text(
                        text = "♥ ${model.oathStatus}",
                        color = StigmaPalette.RoseAccent,
                        style = EraStigmaTypography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileDossierColumn(
    model: EraProfileMenuModel,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 羁绊与巅峰战力概览条
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                model.peakPowerText?.let { pwr ->
                    ProfileHighlightChip(
                        label = "巅峰战力",
                        value = pwr,
                        accent = StigmaPalette.StigmaGoldBright,
                        modifier = Modifier.weight(1.1f),
                    )
                }
                model.favorText?.let { fav ->
                    ProfileHighlightChip(
                        label = "好感度",
                        value = fav,
                        accent = StigmaPalette.RoseAccent,
                        modifier = Modifier.weight(1f),
                    )
                }
                model.trustText?.let { tr ->
                    ProfileHighlightChip(
                        label = "信赖度",
                        value = tr,
                        accent = StigmaPalette.CyanGlow,
                        modifier = Modifier.weight(1f),
                    )
                }
                model.oathMulText?.let { mul ->
                    ProfileHighlightChip(
                        label = "誓约乘区",
                        value = mul,
                        accent = StigmaPalette.Emerald,
                        modifier = Modifier.weight(0.9f),
                    )
                }
            }

            // 六维属性 2×3 矩阵
            if (model.sixDimStats.isNotEmpty()) {
                StigmaCard(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush = StigmaBrushes.HairlineBorder,
                    elevation = 1.dp,
                    contentPadding = PaddingValues(10.dp),
                ) {
                    StigmaSectionTitle(
                        title = "核心能力与属性",
                        trailingText = model.combatPowerText?.let { "战斗能力 $it" },
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        model.sixDimStats.chunked(3).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rowItems.forEach { (k, v) ->
                                    Column(
                                        modifier =
                                            Modifier
                                                .weight(1f)
                                                .clip(StigmaShape.Chip)
                                                .background(StigmaPalette.SurfaceCard.copy(alpha = 0.85f))
                                                .border(0.6.dp, StigmaPalette.StarlightSoft, StigmaShape.Chip)
                                                .padding(horizontal = 8.dp, vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = k,
                                            color = StigmaPalette.TextTertiary,
                                            fontSize = 9.5.sp,
                                            maxLines = 1,
                                        )
                                        Text(
                                            text = v,
                                            color = StigmaPalette.StigmaGoldBright,
                                            fontSize = 12.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                repeat(3 - rowItems.size) { Spacer(modifier = Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }

            // 养成、体系、技能、人设情报卡片
            if (model.detailRows.isNotEmpty()) {
                StigmaCard(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush = StigmaBrushes.HairlineBorder,
                    elevation = 1.dp,
                    contentPadding = PaddingValues(10.dp),
                ) {
                    StigmaSectionTitle(title = "角色档案与状态记录")
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        model.detailRows.forEach { (k, v) ->
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(StigmaShape.Chip)
                                        .background(StigmaPalette.SurfaceCard.copy(alpha = 0.65f))
                                        .padding(horizontal = 9.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = k,
                                    color = StigmaPalette.StarlightHighlight,
                                    style = EraStigmaTypography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                                Text(
                                    text = v,
                                    color = StigmaPalette.TextSecondary,
                                    style = EraStigmaTypography.bodySmall,
                                    lineHeight = 16.sp,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 底部誓约与培育快捷操作栏（零裸 #81 / #412 编号）
        val hasActions = model.ringButton != null || model.growthButton != null || model.otherButtons.isNotEmpty()
        if (hasActions) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                model.ringButton?.let { btn ->
                    val clean = btn.label.trim().removeSurrounding("[", "]").trim()
                    StigmaButton(
                        label = "♥ $clean",
                        onClick = { onPick(btn) },
                        modifier = Modifier.weight(1.3f).height(36.dp),
                        style = StigmaButtonStyle.Danger,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                }
                model.growthButton?.let { btn ->
                    val clean = btn.label.trim().removeSurrounding("[", "]").trim()
                    StigmaButton(
                        label = "✦ $clean",
                        onClick = { onPick(btn) },
                        modifier = Modifier.weight(1f).height(36.dp),
                        style = StigmaButtonStyle.Gold,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                }
                model.otherButtons.take(2).forEach { btn ->
                    val clean = btn.label.trim().removeSurrounding("[", "]").trim()
                    StigmaButton(
                        label = clean,
                        onClick = { onPick(btn) },
                        modifier = Modifier.weight(0.9f).height(36.dp),
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileHighlightChip(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = StigmaShape.Chip,
        color = StigmaPalette.SurfaceCard.copy(alpha = 0.88f),
        border = BorderStroke(0.7.dp, accent.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
            Text(
                text = value,
                color = accent,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
