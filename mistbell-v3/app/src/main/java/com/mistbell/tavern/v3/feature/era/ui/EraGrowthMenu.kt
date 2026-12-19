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

import android.graphics.Bitmap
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 培育台世界筛选与轨道选择记忆：使用道具刷新列表后保持停留在当前世界，绝不跳回「全部」。 */
internal object EraGrowthFilterMemory {
    var selectedMaterialTag by mutableStateOf("全部")
    var selectedTrackTitle by mutableStateOf<String?>(null)
}

/** 单条培育素材按钮解析模型。 */
internal data class EraGrowthMaterialItem(
    val button: TurnButtonItem,
    val worldTag: String?,
    val name: String,
    val countText: String?,
    val effectText: String?,
)

/** 单条世界养成进度线（例如 手游线 / 星铁线 / 崩2线）。 */
internal data class EraGrowthTrackGroup(
    val title: String,
    val multiplierText: String?,
    val nodes: List<EraGrowthTrackNode>,
)

internal data class EraGrowthTrackNode(
    val label: String,
    val current: Int,
    val max: Int,
    val note: String?,
)

/** 通用 Era 角色培育台模型。 */
internal data class EraGrowthMenuModel(
    val headerTitle: String,
    val targetName: String,
    val raceText: String?,
    val elementText: String?,
    val divinityLv: Int,
    val peakPowerText: String?,
    val oathMulText: String?,
    val sixDimStats: List<Pair<String, String>>,
    val tracks: List<EraGrowthTrackGroup>,
    val currencies: List<Pair<String, String>>,
    val materials: List<EraGrowthMaterialItem>,
    val switchTargetButton: TurnButtonItem?,
    val divinityButton: TurnButtonItem?,
    val ringButton: TurnButtonItem?,
    val profileButton: TurnButtonItem?,
    val mapButton: TurnButtonItem?,
    val extraActionButtons: List<TurnButtonItem>,
    val feedbackMessage: String? = null,
)

private const val GROWTH_TOAST_DISMISS_MS = 2_400L

private const val DIVINITY_MAX_LV = 5

private val GROWTH_HEADER_KEYWORDS = listOf("道具培育台", "道具培育", "角色养成", "突破培养")
private val GROWTH_EXCLUDE_KEYWORDS =
    listOf("共鸣屋", "补给站", "补给商店", "全装备图鉴采购", "全装备图鉴", "商店", "商城", "SHOP")
private val TARGET_NAME_REGEX = Regex("""当前对象\s*[:：]\s*【([^】]+)】""")
private val DIVINITY_LV_REGEX = Regex("""神性\s*[:：]?\s*Lv\.?\s*(\d+)""", RegexOption.IGNORE_CASE)
private val TRACK_LINE_REGEX = Regex("""^([^\s:：]{2,6}线)\s*[:：]\s*(.+)$""")
private val TRACK_NODE_REGEX = Regex("""([^\s｜|]+)\s+(?:Lv\.?)?(\d+)\s*/\s*(\d+)(?:\(([^)]+)\))?""")
private val MATERIAL_TAG_REGEX = Regex("""^[\[【]([^\]】]{1,6})[\]】]\s*(.+)$""")
private val MATERIAL_COUNT_REGEX = Regex("""[×xX]\s*(\d+)""")
private val MATERIAL_ABL_DELTA_REGEX = Regex("""^([^\s+/]+)\s*[+＋]\s*(\d+)""")
private val GROWTH_SIX_DIM_REGEX = Regex("""(体力|体|物攻|魔攻|物防|魔防|速度|速)\s*[:：]?\s*(\d[\d.,eE+]*)""")
private val GROWTH_CURRENCY_REGEX = Regex("""(水晶|共鸣之尘|法则碎片|星灵结晶)\s*[:：]?\s*(\d[\d,]*)""")

private val TRACK_NODE_ABL_ALIASES =
    mapOf(
        "突破阶段" to "突破",
        "天赋阶位" to "天赋",
        "契合度星级" to "契合",
        "逆元阶位" to "逆元",
        "超进化觉醒" to "超进化",
        "星灵等级" to "星灵",
        "同调阶段" to "同调",
        "宙域阶位" to "宙域",
        "技巧潜力" to "技巧",
        "神示星昇阶" to "神示星昇",
        "魂卡槽位阶" to "魂卡",
        "页游星级时代" to "星级时代",
        "学习力总阶" to "学习力",
        "页游天赋阶" to "天赋",
        "性格重塑阶" to "性格",
        "页游铭文阶" to "铭文",
        "专属钻装阶" to "钻装",
        "魂卡魂座阶" to "魂座",
        "史诗魂器阶" to "魂器",
        "灵结晶谐振" to "灵结晶",
        "随意领域精度" to "随意领域",
        "质点深度同步" to "质点同步",
        "显现装置强化" to "显现装置",
        "反转掌控度" to "反转掌控",
        "灵格升阶" to "灵格",
        "太阳主权烙印" to "太阳主权",
        "模拟创星图阶" to "模拟创星图",
        "主办者权限阶" to "主办者权限",
        "篡夺权能掌握" to "篡夺权能",
    )

/**
 * 尝试将当前自适应菜单解析为通用「角色培育与进阶」界面；非培育台返回 null。
 */
internal fun parseEraGrowthMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
): EraGrowthMenuModel? {
    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val nonToastTexts = contextTexts.filterNot { it.startsWith("▸") || it.startsWith("⚠") }
    val joinedNonToast = (listOf(title) + nonToastTexts).joinToString("\n")
    // 明确排除商店界面，避免购买反馈里的「前往道具培育台」误劫持商店
    if (GROWTH_EXCLUDE_KEYWORDS.any { joinedNonToast.contains(it, ignoreCase = true) }) return null
    if (!GROWTH_HEADER_KEYWORDS.any { joinedNonToast.contains(it, ignoreCase = true) }) return null

    val merged = mergeWrappedGrowthLines(contextTexts)
    var targetName = "当前角色"
    var race: String? = null
    var element: String? = null
    var divinityLv = 0
    var peakPower: String? = null
    var oathMul: String? = null
    val sysMulMap = HashMap<String, String>()
    val sixDim = LinkedHashMap<String, String>()
    val tracks = ArrayList<EraGrowthTrackGroup>()
    val currencies = LinkedHashMap<String, String>()
    var feedbackMessage: String? = null

    for (line in merged) {
        if (line.startsWith("▸")) {
            feedbackMessage = line
            continue
        }
        TARGET_NAME_REGEX.find(line)?.groupValues?.getOrNull(1)?.let { targetName = it.trim() }
        if (line.startsWith("种族")) {
            DIVINITY_LV_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                divinityLv = it
            }
            line.split('｜', '|').map { it.trim() }.forEach { seg ->
                when {
                    seg.startsWith("种族") -> race = seg.substringAfter("种族").trimStart(':', '：', ' ')
                    seg.startsWith("系别") -> element = seg.substringAfter("系别").trimStart(':', '：', ' ')
                    seg.startsWith("巅峰战力") -> peakPower = seg.substringAfter("巅峰战力").trimStart(':', '：', ' ')
                }
            }
            continue
        }
        DIVINITY_LV_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            divinityLv = it
        }
        if (line.contains("誓约全属性乘区") || line.contains("誓约乘区")) {
            Regex("""[×xX]\d+(?:\.\d+)?""").find(line)?.value?.let { oathMul = it }
        }
        if (line.startsWith("跨界体系乘区")) {
            line.substringAfter("跨界体系乘区").trimStart(':', '：', ' ').split('｜', '|').forEach { seg ->
                val parts = seg.trim().split(Regex("""\s+"""), limit = 2)
                if (parts.size == 2) {
                    sysMulMap[parts[0].trim()] = parts[1].trim()
                }
            }
            continue
        }
        if (line.startsWith("六维")) {
            for (m in GROWTH_SIX_DIM_REGEX.findAll(line)) {
                val std =
                    when (m.groupValues[1]) {
                        "体" -> "体力"
                        "速" -> "速度"
                        else -> m.groupValues[1]
                    }
                sixDim[std] = m.groupValues[2]
            }
            continue
        }
        if (line.startsWith("当前持有")) {
            for (m in GROWTH_CURRENCY_REGEX.findAll(line)) {
                currencies[m.groupValues[1]] = m.groupValues[2]
            }
            continue
        }
        TRACK_LINE_REGEX.find(line)?.let { tm ->
            val trackTitle = tm.groupValues[1].trim()
            val body = tm.groupValues[2].trim()
            val nodes = ArrayList<EraGrowthTrackNode>()
            body.split('｜', '|').map { it.trim() }.forEach { seg ->
                TRACK_NODE_REGEX.find(seg)?.let { nm ->
                    val nLabel = nm.groupValues[1].trim()
                    val cur = nm.groupValues[2].toIntOrNull() ?: 0
                    val max = nm.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
                    val note = nm.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }
                    nodes += EraGrowthTrackNode(nLabel, cur, max, note)
                }
            }
            if (nodes.isNotEmpty()) {
                val basePrefix = trackTitle.removeSuffix("线")
                val mul = sysMulMap.entries.firstOrNull { it.key.startsWith(basePrefix) }?.value
                tracks += EraGrowthTrackGroup(trackTitle, mul, nodes)
            }
        }
    }

    val materials = ArrayList<EraGrowthMaterialItem>()
    var switchBtn: TurnButtonItem? = null
    var divBtn: TurnButtonItem? = null
    var ringBtn: TurnButtonItem? = null
    var profileBtn: TurnButtonItem? = null
    var mapBtn: TurnButtonItem? = null
    val extraActions = ArrayList<TurnButtonItem>()

    for (item in items) {
        if (isSectionHeaderLabel(item.label)) continue
        val clean = item.label.trim().removeSurrounding("[", "]").trim()
        val btnVal = item.button.value.trim()
        when {
            // 先识别带 [世界] 或 ×数量 的培育道具，避免「狂气誓约残印」等含“誓约”二字的道具被误判为婚戒按钮
            MATERIAL_TAG_REGEX.containsMatchIn(clean) || MATERIAL_COUNT_REGEX.containsMatchIn(clean) -> {
                materials += parseGrowthMaterial(item, clean)
            }
            clean.contains("切换培育对象") || clean.contains("切换对象") -> switchBtn = item
            clean.contains("晋升神性") -> divBtn = item
            btnVal == "81" || clean.contains("婚戒") || clean.contains("缔结誓约") || clean.contains("誓约已成") -> {
                ringBtn = item
            }
            clean.contains("完整档案") || clean.contains("查看该角色") -> profileBtn = item
            clean.contains("打开地图") || clean.contains("地图移动") -> mapBtn = item
            else -> extraActions += item
        }
    }

    return EraGrowthMenuModel(
        headerTitle = "角色培育台",
        targetName = targetName,
        raceText = race,
        elementText = element,
        divinityLv = divinityLv,
        peakPowerText = peakPower,
        oathMulText = oathMul,
        sixDimStats = sixDim.entries.map { it.key to it.value },
        tracks = tracks,
        currencies = currencies.entries.map { it.key to it.value },
        materials = materials,
        switchTargetButton = switchBtn,
        divinityButton = divBtn,
        ringButton = ringBtn,
        profileButton = profileBtn,
        mapButton = mapBtn,
        extraActionButtons = extraActions,
        feedbackMessage = feedbackMessage,
    )
}

private fun mergeWrappedGrowthLines(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    val startRegex =
        Regex("""^(?:◈|▸|种族|誓约|跨界体系|六维|当前持有|[^\s:：]{2,6}线\s*[:：])""")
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

private fun parseGrowthMaterial(
    item: TurnButtonItem,
    clean: String,
): EraGrowthMaterialItem {
    val tagMatch = MATERIAL_TAG_REGEX.find(clean)
    val tag = tagMatch?.groupValues?.getOrNull(1)?.trim()
    val body = tagMatch?.groupValues?.getOrNull(2)?.trim() ?: clean

    val parenIdx = body.lastIndexOf('(').takeIf { it > 0 } ?: body.lastIndexOf('（').takeIf { it > 0 }
    val beforeParen = if (parenIdx != null) body.substring(0, parenIdx).trim() else body
    val effect =
        if (parenIdx != null) {
            body.substring(parenIdx + 1).trimEnd(')', '）', ' ').trim()
        } else {
            null
        }
    val count = MATERIAL_COUNT_REGEX.find(beforeParen)?.groupValues?.getOrNull(1)?.let { "×$it" }
    val name = MATERIAL_COUNT_REGEX.replace(beforeParen, "").trim().ifEmpty { beforeParen }

    return EraGrowthMaterialItem(
        button = item,
        worldTag = tag,
        name = name,
        countText = count,
        effectText = effect,
    )
}

/** 将规范化后的世界筛选名压成紧凑不截断的展示短名（内部过滤仍走规范名，测试 100% 兼容）。 */
internal fun shortGrowthChipDisplay(canonicalTag: String): String =
    when (canonicalTag) {
        "奥拉星手游" -> "奥拉手游"
        "奥拉星页游" -> "奥拉页游"
        "约会大作战" -> "约战"
        "东方幻想乡" -> "幻想乡"
        "崩坏学园2" -> "崩坏2"
        "箱庭世界" -> "箱庭"
        "BLACK SOULS" -> "黑魂"
        "Fate·型月" -> "型月"
        else -> canonicalTag
    }

/** 根据选中的素材世界标签，自动匹配左侧对应的养成体系轨道标题。 */
private fun findMatchingTrackTitle(
    canonicalWorldTag: String,
    tracks: List<EraGrowthTrackGroup>,
    catalog: GearCatalog?,
): String? {
    if (canonicalWorldTag == "全部") return null
    return tracks.firstOrNull { track ->
        val trackWorld = normalizeGrowthWorldTag(track.title.removeSuffix("线"), catalog)
        trackWorld == canonicalWorldTag ||
            formatGrowthTrackChipLabel(track.title) == canonicalWorldTag
    }?.title
}

/**
 * 星铁风通透磨砂角色培育台：
 * - 使用道具后通过 `EraGrowthFilterMemory` 牢记当前世界筛选与养成轨道，绝不跳回「全部」；
 * - 取消顶部三层堆叠，反馈改悬浮轻 Toast，左侧角色立绘+阶位展台，右侧单行筛选货币+磨砂素材流。
 */
@Composable
internal fun EraGrowthMenuBody(
    model: EraGrowthMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shortName = model.targetName.substringAfter('·', model.targetName).trim()
    val portrait by
        produceState<Bitmap?>(initialValue = null, gameDir, model.targetName) {
            value =
                withContext(Dispatchers.IO) {
                    val cid =
                        EraCharaTable.idFor(gameDir, shortName)
                            ?: EraCharaTable.idFor(gameDir, model.targetName)
                    loadCharaPanelPortrait(gameDir, cid, null)
                }
        }

    val catalog by
        produceState<GearCatalog?>(initialValue = null, gameDir) {
            value = withContext(Dispatchers.IO) { EraCharaCatalogCache.getOrLoad(gameDir) }
        }

    val effectiveTracks =
        remember(model.tracks, catalog) {
            mergeCatalogGrowthTracks(model.tracks, catalog)
        }
    val usableMaterials =
        remember(model.materials, effectiveTracks, model.divinityLv, catalog) {
            filterUsableGrowthMaterials(
                materials = model.materials,
                tracks = effectiveTracks,
                divinityLv = model.divinityLv,
                catalog = catalog,
            )
        }
    val materialTags =
        remember(model.materials, catalog) {
            buildDynamicGrowthWorldTags(model.materials, catalog)
        }

    // 读取持久记忆：即使道具数量变更或阶位刷新，始终停留在玩家刚才选中的世界
    val storedTag = EraGrowthFilterMemory.selectedMaterialTag
    val effectiveMaterialTag =
        if (storedTag == "全部" || materialTags.isEmpty() || storedTag !in materialTags) {
            "全部"
        } else {
            storedTag
        }

    val storedTrackTitle = EraGrowthFilterMemory.selectedTrackTitle
    val effectiveTrackIdx =
        remember(effectiveTracks, storedTrackTitle) {
            if (effectiveTracks.isEmpty()) {
                0
            } else {
                val idx = storedTrackTitle?.let { t -> effectiveTracks.indexOfFirst { it.title == t } } ?: -1
                if (idx >= 0) idx else 0
            }
        }

    val shownMaterials =
        remember(usableMaterials, effectiveMaterialTag, materialTags, catalog) {
            if (effectiveMaterialTag == "全部" || materialTags.isEmpty()) {
                usableMaterials
            } else {
                usableMaterials.filter { mat ->
                    normalizeGrowthWorldTag(mat.worldTag, catalog) == effectiveMaterialTag
                }
            }
        }

    var dismissedFeedback by remember { mutableStateOf<String?>(null) }
    val activeFeedback = model.feedbackMessage?.takeIf { it != dismissedFeedback }
    LaunchedEffect(activeFeedback) {
        val msg = activeFeedback ?: return@LaunchedEffect
        delay(GROWTH_TOAST_DISMISS_MS)
        dismissedFeedback = msg
    }

    val onSelectMaterialTag: (String) -> Unit = { tag ->
        EraGrowthFilterMemory.selectedMaterialTag = tag
        // 选中特定世界素材时，自动联动左侧对应养成轨道
        findMatchingTrackTitle(tag, effectiveTracks, catalog)?.let { matchedTrack ->
            EraGrowthFilterMemory.selectedTrackTitle = matchedTrack
        }
    }
    val onSelectTrackIdx: (Int) -> Unit = { idx ->
        effectiveTracks.getOrNull(idx)?.let { track ->
            EraGrowthFilterMemory.selectedTrackTitle = track.title
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        if (isLandscape) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GrowthCharacterAndTracksColumn(
                    model = model,
                    portrait = portrait,
                    tracks = effectiveTracks,
                    selectedTrackIdx = effectiveTrackIdx,
                    onSelectTrack = onSelectTrackIdx,
                    onPick = onPick,
                    modifier = Modifier.weight(0.45f).fillMaxHeight(),
                )
                GrowthMaterialsColumn(
                    model = model,
                    materialTags = materialTags,
                    selectedTag = effectiveMaterialTag,
                    onSelectTag = onSelectMaterialTag,
                    shownMaterials = shownMaterials,
                    showCurrenciesInBar = true,
                    onPick = onPick,
                    modifier = Modifier.weight(0.55f).fillMaxHeight(),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                GrowthCharacterAndTracksColumn(
                    model = model,
                    portrait = portrait,
                    tracks = effectiveTracks,
                    selectedTrackIdx = effectiveTrackIdx,
                    onSelectTrack = onSelectTrackIdx,
                    onPick = onPick,
                    modifier = Modifier.fillMaxWidth().weight(0.46f),
                )
                GrowthMaterialsColumn(
                    model = model,
                    materialTags = materialTags,
                    selectedTag = effectiveMaterialTag,
                    onSelectTag = onSelectMaterialTag,
                    shownMaterials = shownMaterials,
                    showCurrenciesInBar = false,
                    onPick = onPick,
                    modifier = Modifier.fillMaxWidth().weight(0.54f),
                )
            }
        }

        // 悬浮轻 Toast：使用反馈 2.4 秒自动淡出，不再占据固定一整行
        activeFeedback?.let { raw ->
            val cleanMsg = raw.removePrefix("▸").trim()
            val isWarn =
                cleanMsg.contains("不足") ||
                    cleanMsg.contains("已达") ||
                    cleanMsg.contains("未消耗") ||
                    cleanMsg.contains("暂无")
            StigmaFloatingToast(
                message = cleanMsg,
                accent = if (isWarn) StigmaPalette.Crimson else StigmaPalette.Emerald,
                onDismiss = { dismissedFeedback = raw },
                modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 6.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 480.dp),
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun GrowthCharacterAndTracksColumn(
    model: EraGrowthMenuModel,
    portrait: Bitmap?,
    tracks: List<EraGrowthTrackGroup>,
    selectedTrackIdx: Int,
    onSelectTrack: (Int) -> Unit,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 1. 角色立绘身份磨砂卡（集成了切换对象与六维，替代原先一整条顶部横幅）
        StigmaGlassPanel(
            modifier = Modifier.fillMaxWidth(),
            shape = StigmaShape.CardSmall,
            backgroundBrush = StigmaBrushes.FrostedFloat,
            borderBrush = StigmaBrushes.GoldBorder,
            borderWidth = 0.8.dp,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(Color(0x881A1832))
                                .border(1.dp, StigmaPalette.StigmaGoldBright.copy(alpha = 0.78f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (portrait != null && !portrait.isRecycled) {
                            Image(
                                bitmap = portrait.asImageBitmap(),
                                contentDescription = model.targetName,
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                text = model.targetName.take(1),
                                color = StigmaPalette.StigmaGoldBright,
                                style = EraStigmaTypography.titleSmall,
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = model.targetName,
                                color = StigmaPalette.TextPrimary,
                                style = EraStigmaTypography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            StigmaBadge(
                                label = "神性 ${model.divinityLv}/5",
                                accent = StigmaPalette.StigmaGoldBright,
                                backgroundColor = StigmaPalette.StigmaGoldSoft,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            model.peakPowerText?.let { pwr ->
                                Text(
                                    text = "战力 $pwr",
                                    color = StigmaPalette.StigmaGoldBright,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            model.oathMulText?.let { mul ->
                                Text(
                                    text = "♥ $mul",
                                    color = StigmaPalette.RoseAccent,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            model.raceText?.let { race ->
                                Text(
                                    text = race,
                                    color = StigmaPalette.TextTertiary,
                                    fontSize = 9.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    model.switchTargetButton?.let { btn ->
                        StigmaActionChip(
                            label = "切换",
                            onClick = { onPick(btn) },
                            accent = StigmaPalette.CyanGlow,
                            backgroundColor = StigmaPalette.CyanSoft,
                            height = 24.dp,
                            shape = StigmaShape.Pill,
                        )
                    }
                }

                if (model.sixDimStats.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        model.sixDimStats.chunked(3).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                rowItems.forEach { (k, v) ->
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(text = k, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
                                        Text(
                                            text = v,
                                            color = StigmaPalette.StigmaGoldBright,
                                            fontSize = 10.sp,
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
        }

        // 2. 跨体系养成进度磨砂卡
        if (tracks.isNotEmpty()) {
            val safeIdx = selectedTrackIdx.coerceIn(0, tracks.lastIndex)
            val activeTrack = tracks[safeIdx]
            StigmaGlassPanel(
                modifier = Modifier.fillMaxWidth().weight(1f),
                shape = StigmaShape.CardSmall,
                backgroundBrush = StigmaBrushes.InsetPanel,
                borderBrush = StigmaBrushes.HairlineBorder,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        tracks.forEachIndexed { idx, track ->
                            val active = idx == safeIdx
                            StigmaActionChip(
                                label = shortGrowthChipDisplay(formatGrowthTrackChipLabel(track.title)),
                                onClick = { onSelectTrack(idx) },
                                accent = if (active) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                                backgroundColor = if (active) StigmaPalette.StigmaGoldSoft else Color(0x47161529),
                                height = 22.dp,
                                shape = StigmaShape.Pill,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "✦ ${activeTrack.title}阶位",
                            color = StigmaPalette.TextPrimary,
                            style = EraStigmaTypography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        activeTrack.multiplierText?.let { mul ->
                            StigmaBadge(
                                label = "乘区 $mul",
                                accent = StigmaPalette.Emerald,
                                backgroundColor = StigmaPalette.EmeraldSoft,
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        activeTrack.nodes.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                pair.forEach { node ->
                                    val ratio = (node.current.toFloat() / node.max.coerceAtLeast(1)).coerceIn(0f, 1f)
                                    val isDone = ratio >= 1f
                                    val isUntouched = node.current <= 0
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = if (node.note != null) "${node.label}(${node.note})" else node.label,
                                                color =
                                                    if (isUntouched) {
                                                        StigmaPalette.TextTertiary
                                                    } else {
                                                        StigmaPalette.TextPrimary
                                                    },
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = "${node.current}/${node.max}",
                                                color =
                                                    when {
                                                        isDone -> StigmaPalette.Emerald
                                                        isUntouched -> StigmaPalette.TextTertiary
                                                        else -> StigmaPalette.StigmaGoldBright
                                                    },
                                                fontSize = 9.5.sp,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.Bold,
                                            )
                                        }
                                        StigmaProgressBar(
                                            progress = ratio,
                                            height = 4.dp,
                                            startColor = if (isDone) StigmaPalette.Emerald else StigmaPalette.HonkaiViolet,
                                            endColor = if (isDone) StigmaPalette.CyanGlow else StigmaPalette.StigmaGoldBright,
                                        )
                                    }
                                }
                                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun GrowthMaterialsColumn(
    model: EraGrowthMenuModel,
    materialTags: List<String>,
    selectedTag: String,
    onSelectTag: (String) -> Unit,
    shownMaterials: List<EraGrowthMaterialItem>,
    showCurrenciesInBar: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // 顶部单行融合：世界筛选胶囊 + 右侧精简货币胶囊
        Row(
            modifier = Modifier.fillMaxWidth().height(28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (materialTags.isNotEmpty()) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    materialTags.forEach { tag ->
                        val active = tag == selectedTag
                        StigmaTabPill(
                            label = shortGrowthChipDisplay(tag),
                            selected = active,
                            accent = StigmaPalette.Emerald,
                            height = 26.dp,
                            onClick = { onSelectTag(tag) },
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }
            if (showCurrenciesInBar && model.currencies.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    model.currencies.take(2).forEachIndexed { idx, (k, v) ->
                        val accent = if (idx == 0) StigmaPalette.CyanGlow else StigmaPalette.StigmaGoldBright
                        val shortK = if (k.contains("碎片")) "碎片" else k
                        Row(
                            modifier =
                                Modifier
                                    .height(25.dp)
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.Pill,
                                        backgroundBrush = StigmaBrushes.InsetPanel,
                                        borderBrush =
                                            Brush.horizontalGradient(
                                                listOf(accent.copy(alpha = 0.50f), Color(0x1CFFFFFF)),
                                            ),
                                        borderWidth = 0.6.dp,
                                        accentRim = accent,
                                        showSpecularSheen = false,
                                    )
                                    .padding(horizontal = 7.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = shortK, color = StigmaPalette.TextTertiary, fontSize = 8.5.sp)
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

        // 中部通透磨砂培育素材流
        if (shownMaterials.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .stigmaFrostedGlass(
                            shape = StigmaShape.CardSmall,
                            backgroundBrush = StigmaBrushes.InsetPanel,
                            borderBrush = StigmaBrushes.HairlineBorder,
                            borderWidth = 0.65.dp,
                            showSpecularSheen = false,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (selectedTag == "全部") "暂无持有养成道具，可前往补给商店兑换" else "该世界暂无持有养成道具",
                    color = StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.bodySmall,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(7.dp),
                contentPadding = PaddingValues(vertical = 1.dp),
            ) {
                itemsIndexed(
                    items = shownMaterials,
                    key = { idx, m -> "${idx}_${m.button.button.value}\u0000${m.name}" },
                ) { _, mat ->
                    GrowthMaterialCard(item = mat, onUse = { onPick(mat.button) })
                }
            }
        }

        // 底部晋升 / 誓约 / 档案快捷操作条
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            model.divinityButton?.let { btn ->
                val isMaxDiv = model.divinityLv >= 5
                val divLabel =
                    if (isMaxDiv) {
                        "✦ 神性满阶 Lv.5"
                    } else {
                        "✦ 晋升神性 Lv.${model.divinityLv}→${model.divinityLv + 1}"
                    }
                StigmaActionChip(
                    label = divLabel,
                    onClick = { onPick(btn) },
                    accent = if (isMaxDiv) StigmaPalette.TextTertiary else StigmaPalette.StigmaGoldBright,
                    backgroundColor = if (isMaxDiv) Color(0x47161529) else StigmaPalette.StigmaGoldSoft,
                    height = 28.dp,
                    shape = StigmaShape.Chip,
                )
            }
            model.ringButton?.let { btn ->
                val isMarried = btn.label.contains("已成")
                StigmaActionChip(
                    label = if (isMarried) "♥ 誓约已成" else "♥ 婚戒誓约",
                    onClick = { onPick(btn) },
                    accent = StigmaPalette.RoseAccent,
                    backgroundColor = StigmaPalette.RoseSoft,
                    height = 28.dp,
                    shape = StigmaShape.Chip,
                )
            }
            model.profileButton?.let { btn ->
                StigmaActionChip(
                    label = "角色档案",
                    onClick = { onPick(btn) },
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                    height = 28.dp,
                    shape = StigmaShape.Chip,
                )
            }
            model.mapButton?.let { btn ->
                StigmaActionChip(
                    label = "星图移动",
                    onClick = { onPick(btn) },
                    accent = StigmaPalette.CyanGlow,
                    backgroundColor = StigmaPalette.CyanSoft,
                    height = 28.dp,
                    shape = StigmaShape.Chip,
                )
            }
            model.extraActionButtons.forEach { btn ->
                StigmaActionChip(
                    label = btn.label.trim().removeSurrounding("[", "]").trim(),
                    onClick = { onPick(btn) },
                    accent = StigmaPalette.TextSecondary,
                    backgroundColor = Color(0x52161529),
                    height = 28.dp,
                    shape = StigmaShape.Chip,
                )
            }
        }
    }
}

@Composable
private fun GrowthMaterialCard(
    item: EraGrowthMaterialItem,
    onUse: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.FrostedFloat,
                    borderBrush = StigmaBrushes.HairlineBorder,
                    borderWidth = 0.7.dp,
                    accentRim = StigmaPalette.Emerald,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onUse)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .width(2.5.dp)
                    .height(26.dp)
                    .clip(StigmaShape.Pill)
                    .background(StigmaPalette.Emerald),
        )
        Box(
            modifier =
                Modifier
                    .size(28.dp)
                    .clip(StigmaShape.Chip)
                    .background(StigmaPalette.EmeraldSoft)
                    .border(0.65.dp, StigmaPalette.EmeraldBorder, StigmaShape.Chip),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = item.worldTag?.take(2) ?: "育",
                color = StigmaPalette.Emerald,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.name,
                    color = StigmaPalette.TextPrimary,
                    style = EraStigmaTypography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                item.countText?.let { cnt ->
                    Text(
                        text = cnt,
                        color = StigmaPalette.StigmaGoldBright,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            item.effectText?.let { eff ->
                Text(
                    text = eff,
                    color = StigmaPalette.TextSecondary.copy(alpha = 0.88f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        StigmaButton(
            label = "使用",
            onClick = onUse,
            style = StigmaButtonStyle.Gold,
            compact = true,
            shape = StigmaShape.Chip,
            modifier = Modifier.height(28.dp),
        )
    }
}

/** 从 catalog.progressionByWorld 动态生成培育素材世界筛选标签（统一归一化并按最终展示名去重，保留顺序）。 */
internal fun buildDynamicGrowthWorldTags(
    materials: List<EraGrowthMaterialItem>,
    catalog: GearCatalog?,
): List<String> {
    val ordered = ArrayList<String>()
    val seenCanonical = HashSet<String>()
    val seenDisplay = HashSet<String>()

    fun appendTag(raw: String?) {
        val canonical = normalizeGrowthWorldTag(raw, catalog) ?: return
        val display = shortGrowthChipDisplay(canonical)
        if (seenCanonical.add(canonical) && seenDisplay.add(display)) {
            ordered += canonical
        }
    }

    catalog?.progressionByWorld?.keys?.forEach { wid -> appendTag(wid) }
    materials.forEach { mat -> appendTag(mat.worldTag) }
    if (ordered.size < 2) return emptyList()
    return listOf("全部") + ordered
}

private fun canonicalWorldTagOrNull(clean: String): String? =
    when (clean.lowercase()) {
        "黑魂", "黑魂童话", "black souls", "black_souls" -> "BLACK SOULS"
        "原神", "原神神座", "genshin" -> "原神"
        "龙族", "龙族龙血", "dragon_raja" -> "龙族"
        "手游", "奥拉手游", "奥拉星手游", "奥拉星", "aola" -> "奥拉星手游"
        "页游", "奥拉页游", "奥拉星页游", "aola_web" -> "奥拉星页游"
        "约战", "约会大作战", "date_a_live" -> "约会大作战"
        "箱庭", "箱庭世界", "问题儿童", "mondaiji" -> "箱庭世界"
        "弑神", "弑神者", "campione" -> "弑神者"
        "幻想乡", "东方", "东方幻想乡", "touhou" -> "东方幻想乡"
        "型月", "fate·型月", "型月圣杯", "fgo" -> "Fate·型月"
        "崩2", "崩坏2", "崩坏学园2", "ggz" -> "崩坏学园2"
        "星铁", "星穹铁道", "崩坏：星穹铁道", "hsr" -> "星穹铁道"
        else -> null
    }

/** 将 ERB 道具短标签（如 [黑魂]/[原神]/[龙族]/[手游]）与世界 ID 统一归一为中文规范世界名。 */
internal fun normalizeGrowthWorldTag(
    rawTag: String?,
    catalog: GearCatalog? = null,
): String? {
    val clean = rawTag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    canonicalWorldTagOrNull(clean)?.let { return it }
    val display = formatEraWorldDisplayName(clean, catalog)
    return canonicalWorldTagOrNull(display) ?: display
}

/** 将 ERB 轨道标题（如「黑魂童话线」「原神神座线」「龙族龙血线」）规整为紧凑世界筛选名。 */
internal fun formatGrowthTrackChipLabel(trackTitle: String): String {
    val base = trackTitle.removeSuffix("线").trim()
    return canonicalWorldTagOrNull(base) ?: base
}

/** 查询指定养成轨道在 catalog 中的最大阶位上限（用于兜底防止误把 4 阶体系截成 3 阶）。 */
private fun catalogMaxStageForTrack(
    ablName: String,
    worldTag: String?,
    catalog: GearCatalog?,
): Int? {
    val byWorld = catalog?.progressionByWorld ?: return null
    val normWorld = normalizeGrowthWorldTag(worldTag, catalog)
    val scopedTiers =
        if (normWorld != null) {
            byWorld.entries
                .filter { (wid, _) -> normalizeGrowthWorldTag(wid, catalog) == normWorld }
                .flatMap { it.value }
        } else {
            emptyList()
        }
    val candidates =
        (scopedTiers.ifEmpty { byWorld.values.flatten() })
            .filter { it.trackAbl == ablName || TRACK_NODE_ABL_ALIASES[it.trackAbl] == ablName }
    return candidates.maxOfOrNull { it.stage }
}

/**
 * 过滤掉目标阶位已满（current >= effectiveMax）的养成道具。
 * 注意：仅在满阶（如龙血 4/4）时隐藏；未满阶（如龙血 3/4 使用 +2 圣骸龙心）必须保留可见且可用。
 */
internal fun filterUsableGrowthMaterials(
    materials: List<EraGrowthMaterialItem>,
    tracks: List<EraGrowthTrackGroup>,
    divinityLv: Int = 0,
    catalog: GearCatalog? = null,
): List<EraGrowthMaterialItem> =
    materials.filterNot { mat ->
        isGrowthMaterialMaxed(mat, tracks, divinityLv, catalog)
    }

internal fun isGrowthMaterialMaxed(
    mat: EraGrowthMaterialItem,
    tracks: List<EraGrowthTrackGroup>,
    divinityLv: Int = 0,
    catalog: GearCatalog? = null,
): Boolean {
    val effect = mat.effectText ?: return false
    val targetAbl = MATERIAL_ABL_DELTA_REGEX.find(effect)?.groupValues?.getOrNull(1)?.trim() ?: return false
    if (targetAbl == "神性等级") {
        return divinityLv >= DIVINITY_MAX_LV
    }
    val aliasLabel = TRACK_NODE_ABL_ALIASES[targetAbl]
    val matWorld = normalizeGrowthWorldTag(mat.worldTag, catalog)
    val worldTracks =
        if (matWorld != null) {
            tracks.filter { normalizeGrowthWorldTag(it.title.removeSuffix("线"), catalog) == matWorld }
        } else {
            emptyList()
        }
    val searchTracks = worldTracks.ifEmpty { tracks }
    val matchedNode =
        searchTracks
            .flatMap { it.nodes }
            .firstOrNull { node ->
                node.label == targetAbl || (aliasLabel != null && node.label == aliasLabel)
            } ?: return false
    val catalogMax = catalogMaxStageForTrack(targetAbl, mat.worldTag, catalog) ?: 0
    val effectiveMax = maxOf(matchedNode.max, catalogMax)
    return matchedNode.current >= effectiveMax
}

/** 用 catalog.progressionByWorld 补齐 ERB 未输出的养成体系轨道，并校对最大阶位上限。 */
internal fun mergeCatalogGrowthTracks(
    parsedTracks: List<EraGrowthTrackGroup>,
    catalog: GearCatalog?,
): List<EraGrowthTrackGroup> {
    val byWorld = catalog?.progressionByWorld ?: return parsedTracks
    if (byWorld.isEmpty()) return parsedTracks
    val upgradedTracks =
        parsedTracks.map { track ->
            val trackWorld = normalizeGrowthWorldTag(track.title.removeSuffix("线"), catalog)
            val updatedNodes =
                track.nodes.map { node ->
                    val catMax = catalogMaxStageForTrack(node.label, trackWorld, catalog) ?: 0
                    if (catMax > node.max) node.copy(max = catMax) else node
                }
            track.copy(nodes = updatedNodes)
        }
    val existingAblNames = upgradedTracks.flatMap { t -> t.nodes.map { it.label } }.toHashSet()
    val existingWorldNames =
        upgradedTracks
            .mapNotNull { normalizeGrowthWorldTag(it.title.removeSuffix("线"), catalog) }
            .toHashSet()
    val merged = ArrayList(upgradedTracks)
    for ((worldId, tiers) in byWorld) {
        val grouped = tiers.groupBy { it.trackAbl }
        val worldName = normalizeGrowthWorldTag(worldId, catalog) ?: formatEraWorldDisplayName(worldId, catalog)
        if (grouped.keys.any { it in existingAblNames } || worldName in existingWorldNames) continue
        val nodes =
            grouped.map { (ablName, trackTiers) ->
                EraGrowthTrackNode(
                    label = ablName,
                    current = 0,
                    max = trackTiers.maxOfOrNull { it.stage } ?: 1,
                    note = null,
                )
            }
        if (nodes.isNotEmpty()) {
            existingWorldNames += worldName
            merged +=
                EraGrowthTrackGroup(
                    title = "${worldName}线",
                    multiplierText = "未修炼",
                    nodes = nodes,
                )
        }
    }
    return merged
}
