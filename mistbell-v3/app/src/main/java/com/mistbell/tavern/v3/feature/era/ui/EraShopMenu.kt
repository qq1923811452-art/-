@file:Suppress(
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
    "FunctionNaming",
    "MagicNumber",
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.engine.EraEngineSession
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 商店单个商品条目（完整保留原始 TurnButtonItem，绝不暴露内部裸 ID）。 */
internal data class EraShopGood(
    val button: TurnButtonItem,
    val displayName: String,
    val subtitleTag: String?,
    val priceTag: String?,
    val holdingTag: String?,
    val rarity: String?,
    val categoryName: String,
    val gearCategory: GearSlotCategory?,
    val iconKey: EraIconKey,
    val itemId: String?,
    val world: String?,
    val worldLabel: String?,
    val description: String?,
    val isOwnedOrDisabled: Boolean,
    val isUtilityAction: Boolean = false,
)

/** 批量采购实时进度/结果提示状态（轻量悬浮 Toast 展示，2.2 秒自动淡出）。 */
internal data class EraShopBatchStatus(
    val inProgress: Boolean,
    val message: String,
    val isError: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

/** 商店筛选与批量采购状态记忆：跨详情浮层、采购回传与养成界面返回时保持不重置。 */
internal object EraShopFilterMemory {
    var selectedLocalCat by mutableStateOf("全部")
    var selectedWorld by mutableStateOf("全部")
    var selectedRarity by mutableStateOf("全部")
    var searchQuery by mutableStateOf("")
    var batchStatus by mutableStateOf<EraShopBatchStatus?>(null)
}

private const val BATCH_TURN_TIMEOUT_MS = 5_000L
private const val BATCH_ONE_SHOT_BASE = 1_000_000
private const val BATCH_ONE_SHOT_STRIDE = 1_000
private const val BATCH_ONE_SHOT_EXT_BASE = 10_000_000
private const val BATCH_ONE_SHOT_EXT_STRIDE = 10_000
private const val TOAST_AUTO_DISMISS_MS = 2_400L

private val BATCH_FAIL_KEYWORDS =
    listOf("不足", "已经持有", "已持有", "已经拥有", "已拥有", "无需重复", "已经习得", "已习得", "售罄", "无法购买", "无法兑换", "失败")

private val SHOP_RESULT_TOAST_NOISE =
    listOf(
        "成功保底兑换", "成功共鸣兑换", "成功兑换", "成功习得",
        "已购入", "已批量购入", "已将", "可前往",
        "角色面板", "角色档案", "道具培育", "战备库", "已习得魔法",
    )

/** 无价格按钮若以这些尾句结束，视为购买提示被 Emuera 拆出的假卡片（如「角色面板使用！」）。 */
private val SHOP_RESULT_TOAST_TAILS = listOf("使用！", "使用!", "确认。")

/**
 * 批量采购执行器：
 * 1. 优先发送 ERB 一步批量指令 `1000000 + qty * 1000 + btnId`，1 回合直接完成 99 件兑换；
 * 2. 若目标作品 ERB 未接入一步批量协议（无回传结果行），自动无感回落至逐件循环，保证通用兼容。
 */
internal suspend fun executeEraShopBatchPurchase(
    session: EraEngineSession,
    buttonValue: String,
    count: Int,
    displayName: String,
) {
    val targetCount = count.coerceIn(1, MAX_BATCH_PURCHASE_COUNT)
    val cleanValue = buttonValue.trim()
    val numericBtnId = cleanValue.toIntOrNull()

    // 1. 优先尝试 1 帧一次性批量提交：
    //    - 1..999：兼容 GGZ_SHOP.ERB 高位批量编码 `1000000 + qty * 1000 + btnId`
    //    - 1000..9999：兼容隙间商店等扩展按钮编码 `10000000 + qty * 10000 + btnId`
    if (targetCount > 1 && numericBtnId != null && numericBtnId in 1..9999) {
        val batchCode =
            if (numericBtnId <= 999) {
                (BATCH_ONE_SHOT_BASE + targetCount * BATCH_ONE_SHOT_STRIDE + numericBtnId).toString()
            } else {
                (BATCH_ONE_SHOT_EXT_BASE + targetCount * BATCH_ONE_SHOT_EXT_STRIDE + numericBtnId).toString()
            }
        EraShopFilterMemory.batchStatus =
            EraShopBatchStatus(
                inProgress = true,
                message = "采购【$displayName】×$targetCount…",
            )
        val before = session.state.value
        val prevRev = before.revision
        val prevLastUid = before.lines.lastOrNull()?.uid ?: 0L
        if (session.submitInput(batchCode)) {
            val nextState =
                withTimeoutOrNull(BATCH_TURN_TIMEOUT_MS) {
                    session.state.first { st -> st.revision != prevRev && st.awaiting?.acceptsInput == true }
                }
            if (nextState != null) {
                val resultLine =
                    nextState.lines
                        .filter { it.uid > prevLastUid }
                        .map { extractLineRawText(it) }
                        .lastOrNull { line ->
                            val trimmed = line.trimStart()
                            trimmed.startsWith("▸") || trimmed.startsWith("⚠") || trimmed.startsWith("★")
                        }
                if (resultLine != null) {
                    val isFail = BATCH_FAIL_KEYWORDS.any { kw -> resultLine.contains(kw) }
                    EraShopFilterMemory.batchStatus =
                        EraShopBatchStatus(
                            inProgress = false,
                            message =
                                if (isFail) {
                                    resultLine.trimStart('▸', '⚠', '★', ' ').take(44)
                                } else {
                                    "已购入【$displayName】×$targetCount"
                                },
                            isError = isFail,
                        )
                    return
                }
            }
        }
    }

    // 2. 兜底：未接入一步批量的通用 Era 作品沿用逐件循环
    var succeeded = 0
    EraShopFilterMemory.batchStatus =
        EraShopBatchStatus(
            inProgress = true,
            message = "采购【$displayName】(0/$targetCount)…",
        )
    try {
        for (attempt in 1..targetCount) {
            val before = session.state.value
            val prevRev = before.revision
            val prevLastUid = before.lines.lastOrNull()?.uid ?: 0L
            val submitted = session.submitInput(cleanValue)
            if (!submitted) {
                EraShopFilterMemory.batchStatus =
                    EraShopBatchStatus(
                        inProgress = false,
                        message = "采购中断：成功 $succeeded/$targetCount 件",
                        isError = true,
                    )
                return
            }
            val nextState =
                withTimeoutOrNull(BATCH_TURN_TIMEOUT_MS) {
                    session.state.first { st -> st.revision != prevRev && st.awaiting?.acceptsInput == true }
                }
            if (nextState == null) {
                EraShopFilterMemory.batchStatus =
                    EraShopBatchStatus(
                        inProgress = false,
                        message = "采购超时：成功 $succeeded/$targetCount 件",
                        isError = true,
                    )
                return
            }
            val newTexts =
                nextState.lines
                    .filter { it.uid > prevLastUid }
                    .map { extractLineRawText(it) }
                    .filter { it.isNotBlank() }
            val failLine =
                newTexts.firstOrNull { line ->
                    val trimmed = line.trimStart()
                    (trimmed.startsWith("▸") || trimmed.startsWith("⚠")) &&
                        BATCH_FAIL_KEYWORDS.any { kw -> line.contains(kw) }
                }
            if (failLine != null) {
                val reason = failLine.trimStart('▸', '⚠', ' ').take(36)
                EraShopFilterMemory.batchStatus =
                    EraShopBatchStatus(
                        inProgress = false,
                        message = if (succeeded > 0) "成功 $succeeded 件（$reason）" else reason,
                        isError = true,
                    )
                return
            }
            succeeded++
            if (attempt < targetCount) {
                EraShopFilterMemory.batchStatus =
                    EraShopBatchStatus(
                        inProgress = true,
                        message = "采购【$displayName】($succeeded/$targetCount)…",
                    )
                val stillPresent = nextState.activeButtons.any { it.button.value.trim() == cleanValue }
                if (!stillPresent) {
                    EraShopFilterMemory.batchStatus =
                        EraShopBatchStatus(
                            inProgress = false,
                            message = "已兑换【$displayName】×$succeeded",
                            isError = false,
                        )
                    return
                }
            }
        }
        EraShopFilterMemory.batchStatus =
            EraShopBatchStatus(
                inProgress = false,
                message = "已兑换【$displayName】×$succeeded",
                isError = false,
            )
    } catch (ce: CancellationException) {
        EraShopFilterMemory.batchStatus =
            EraShopBatchStatus(
                inProgress = false,
                message = "已停止：成功 $succeeded/$targetCount 件",
                isError = false,
            )
        throw ce
    }
}

/** 通用 Era 商店界面解析模型。 */
internal data class EraShopMenuModel(
    val headerTitle: String,
    val balances: List<Pair<String, String>>,
    val engineCategoryTabs: List<TurnButtonItem>,
    val goods: List<EraShopGood>,
    val localCategories: List<String>,
    val feedbackMessage: String? = null,
)

private val SHOP_HEADER_KEYWORDS =
    listOf(
        "商店", "商城", "兑换所", "兑换商店", "补给站", "补给商店", "杂货店", "道具屋",
        "军械库", "武装商店", "武装库", "交易所", "共鸣屋", "SHOP", "STORE", "ショップ",
    )

private val SHOP_EXCLUDE_KEYWORDS =
    listOf("CONFIG", "SETTING", "设定完毕", "設定完了", "自定义你的角色", "角色剧本", "口上")

private val SHOP_CATEGORY_EXACT =
    setOf(
        "全部", "全部显示", "所有", "武器", "服装", "衣服", "防具", "护甲", "徽章", "圣痕",
        "使魔", "伙伴", "养成", "材料", "道具", "消耗品", "杂货", "补给", "礼装",
        "装备", "星灵", "特殊", "常驻", "限定", "秘宝", "其他",
        "调教道具", "調教道具", "生活工具", "技能古籍", "丹药甜点", "丹药补给",
        "名酒秘宝", "日常杂货", "日用品", "食材", "酒", "素质", "素質", "魔法",
        "素质秘宝", "魔法秘典", "筹码兑换",
    )

private val RAW_GEAR_ID_REGEX = Regex("""\b([a-z]{2,8}_[a-z0-9_]{2,})\b""", RegexOption.IGNORE_CASE)

private val PRICE_TOKEN_REGEX =
    Regex(
        """(\d[\d,]*(?:\.\d+)?\s*(?:共鸣之尘|法则碎片|星灵结晶|水晶|星石|钻石|金币|信用点|点数|积分|筹码|贝壳|""" +
            """灵石|魔石|碎片|尘|円|￥|¥|元|金|G|PT|PTS|魂|币))""",
        RegexOption.IGNORE_CASE,
    )

private val PAREN_PRICE_REGEX = Regex("""[（(]\s*(\d[\d,]*\s*[￥¥元金G点]?)\s*[)）]""")

private val CURRENCY_SYMBOL_PREFIX_REGEX = Regex("""([￥¥\$]\s*\d[\d,]*)""")

private val HOLDING_COUNT_REGEX = Regex("""(?:现有|持有|库存)\s*[:：]?\s*(\d[\d,]*)""")

private val BALANCE_PAIR_REGEX =
    Regex(
        """(所持金|筹码|水晶|共鸣之尘|法则碎片|星灵结晶|星石|钻石|金币|金钱|资金|信用点|点数|积分|余额)\s*[:：]?\s*(\d[\d,]*)""",
    )

private val OWNED_OR_DONE_KEYWORDS = listOf("已拥有", "已持有", "已兑换", "已购", "售罄", "SOLD")

private val FREE_KEYWORDS = listOf("免费", "无料", "FREE", "赠送")

private val SLOT_PREFIX_REGEX = Regex("""^(?:武器|服装|徽章|使魔|道具|装备)\s*[·・:：\-]\s*""")

private val WORLD_PREFIX_REGEX =
    Regex("""^(?:崩坏2|崩2|东方|约战|弑神者|箱庭|型月|奥拉手游|奥拉页游|星铁|BLACK SOULS|黑魂|原神|龙族)\s*[·・]\s*""")

private const val SHOP_COLS_PORTRAIT = 3
private const val SHOP_COLS_LANDSCAPE = 5
private const val MAX_BATCH_PURCHASE_COUNT = 99

private val CANONICAL_WORLD_ORDER =
    listOf(
        "崩坏2", "奥拉手游", "奥拉页游", "约战", "弑神者", "箱庭",
        "东方", "型月", "星铁", "BLACK SOULS", "原神", "龙族",
    )

private val RARITY_SORT_ORDER =
    listOf("7★", "6★", "UR", "SSR", "5★", "SR", "4★", "R", "3★")

private val UNIT_PRICE_PARSE_REGEX =
    Regex("""(\d[\d,]*)\s*(共鸣之尘|法则碎片|星灵结晶|水晶|星石|钻石|金币|信用点|点数|积分|碎片|尘|筹码|CM|金|币)""")

private data class ShopUnitPrice(
    val amount: Long,
    val currency: String,
)

/**
 * 尝试将当前自适应菜单解析为通用 Era 商店模型；
 * 严格屏蔽被 Emuera 误扫成按钮的兑换结果提示行（如含 `[412]` 的 `▸ 成功保底兑换...`）。
 */
internal fun parseEraShopMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    rawTailLines: List<TurnDisplayLine>,
    catalog: GearCatalog?,
): EraShopMenuModel? {
    if (items.isEmpty()) return null

    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val tailTexts = rawTailLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val joinedContext = (listOf(title) + contextTexts).joinToString("\n")

    if (SHOP_EXCLUDE_KEYWORDS.any { joinedContext.contains(it, ignoreCase = true) }) return null
    val toggleCount = items.count { isStateToggle(it.label) }
    if (toggleCount * 2 >= items.size && items.size >= 3) return null

    val hasShopHeader =
        SHOP_HEADER_KEYWORDS.any { kw ->
            joinedContext.contains(kw, ignoreCase = true) ||
                tailTexts.takeLast(16).any { it.contains(kw, ignoreCase = true) }
        }

    val trailingByValue = extractTrailingTextByButtonValue(rawTailLines)
    val catalogLookup = buildCatalogLookup(catalog)

    val engineTabs = ArrayList<TurnButtonItem>()
    val goods = ArrayList<EraShopGood>()
    var activeSection = ""
    var activeSectionPrice: String? = null

    for (item in items) {
        if (isSectionHeaderLabel(item.label)) {
            activeSection =
                item.label.trim()
                    .trim('□', '■', '▪', '▫', '◆', '◇', '★', '☆', '─', '━', '-', '=', ' ')
            activeSectionPrice = extractPriceTag(activeSection)
            continue
        }
        val clean = normalizeShopLabel(item.label)
        if (clean.isEmpty()) continue
        val trailing = trailingByValue[item.button.value.trim()].orEmpty()
        val combinedText = "$clean $trailing"
        val itemPrice = extractPriceTag(combinedText)
        if (isLeakedResultToastButton(clean, itemPrice != null)) continue

        if (itemPrice == null && isShopCategoryTabLabel(clean)) {
            engineTabs += item
            continue
        }

        val effectivePrice =
            itemPrice ?: activeSectionPrice?.takeUnless { isUtilityShopAction(clean) }
        goods += buildShopGood(item, clean, trailing, activeSection, effectivePrice, catalogLookup)
    }

    if (goods.isEmpty()) return null
    val pricedCount = goods.count { it.priceTag != null }
    val hasShopItems = goods.size >= 2 || pricedCount >= 1 || engineTabs.isNotEmpty()
    val mostlyPriced = pricedCount >= 2 && pricedCount * 2 >= goods.size
    val looksLikeShop = (hasShopHeader && hasShopItems) || mostlyPriced
    if (!looksLikeShop) return null

    val distinctCats = goods.filterNot { it.isUtilityAction }.map { it.categoryName }.distinct()
    val localCategories =
        if (distinctCats.size >= 2) {
            listOf("全部") + distinctCats
        } else {
            emptyList()
        }
    val headerTitle = detectShopTitle(title, contextTexts)
    val balances = detectShopBalances(contextTexts + tailTexts)
    val feedbackMessage =
        (contextTexts + tailTexts)
            .lastOrNull { line ->
                line.startsWith("▸") &&
                    (
                        line.contains("兑换") ||
                            line.contains("购入") ||
                            line.contains("不足") ||
                            line.contains("持有") ||
                            line.contains("习得") ||
                            line.contains("转化") ||
                            line.contains("清理") ||
                            line.contains("婚戒")
                    )
            }

    return EraShopMenuModel(
        headerTitle = headerTitle,
        balances = balances,
        engineCategoryTabs = engineTabs,
        goods = goods,
        localCategories = localCategories,
        feedbackMessage = feedbackMessage,
    )
}

private fun isLeakedResultToastButton(
    clean: String,
    hasPrice: Boolean,
): Boolean {
    if (clean.startsWith("▸") || clean.startsWith("⚠")) return true
    if (!hasPrice && clean.all { it.isDigit() }) return true
    if (!hasPrice && SHOP_RESULT_TOAST_TAILS.any { clean.endsWith(it) }) return true
    return SHOP_RESULT_TOAST_NOISE.any { clean.contains(it) }
}

private data class CatalogMatch(
    val id: String,
    val name: String,
    val world: String,
    val rarity: String?,
    val categoryName: String,
    val gearCategory: GearSlotCategory?,
    val desc: String?,
)

private fun normalizeFuzzyKey(raw: String): String =
    raw.lowercase()
        .replace(Regex("""[\s·・\-—–「」『』（）()\[\]【】]"""), "")

private fun buildCatalogLookup(catalog: GearCatalog?): Map<String, CatalogMatch> {
    if (catalog == null) return emptyMap()
    val map = HashMap<String, CatalogMatch>()

    fun putAllKeys(
        id: String,
        name: String,
        match: CatalogMatch,
    ) {
        map[id.lowercase()] = match
        val trimmedName = name.trim().lowercase()
        map[trimmedName] = match
        map[normalizeFuzzyKey(name)] = match
        val afterDot = name.substringAfter('·', "").trim()
        if (afterDot.length >= 2) {
            map.putIfAbsent(afterDot.lowercase(), match)
            map.putIfAbsent(normalizeFuzzyKey(afterDot), match)
        }
    }
    catalog.weapons.values.forEach { w ->
        val desc =
            listOf(w.weaponClass.cnName, w.element.cnName, w.desc)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
        putAllKeys(w.id, w.name, CatalogMatch(w.id, w.name, w.world, w.rarity, "武器", GearSlotCategory.WEAPON, desc))
    }
    catalog.outfits.values.forEach { o ->
        val stats = "HP ${o.maxHp} · 减伤 ${o.mitigationPct.toInt()}%"
        val desc = if (o.desc.isNotBlank()) "$stats · ${o.desc}" else stats
        putAllKeys(o.id, o.name, CatalogMatch(o.id, o.name, o.world, o.rarity, "服装", GearSlotCategory.OUTFIT, desc))
    }
    catalog.badges.values.forEach { b ->
        val cat = if (b.isStarSpirit) GearSlotCategory.STAR_SPIRIT else GearSlotCategory.BADGE
        val desc = listOf(b.category, b.desc).filter { it.isNotBlank() }.joinToString(" · ")
        putAllKeys(b.id, b.name, CatalogMatch(b.id, b.name, b.world, b.rarity, "徽章", cat, desc))
    }
    catalog.familiars.values.forEach { f ->
        val desc = listOf("${f.element.cnName}系", f.desc).filter { it.isNotBlank() }.joinToString(" · ")
        putAllKeys(f.id, f.name, CatalogMatch(f.id, f.name, f.world, f.rarity, "使魔", GearSlotCategory.FAMILIAR, desc))
    }
    catalog.growthItems.values.forEach { g ->
        putAllKeys(g.id, g.name, CatalogMatch(g.id, g.name, g.world, null, "养成", null, g.desc.ifBlank { g.specialEffect }))
    }
    return map
}

private fun extractTrailingTextByButtonValue(lines: List<TurnDisplayLine>): Map<String, String> {
    val map = HashMap<String, String>()
    for (line in lines) {
        for (i in line.entries.indices) {
            val btn = line.entries[i].button ?: continue
            val value = btn.value.trim()
            if (value.isEmpty()) continue
            val sb = StringBuilder()
            for (j in (i + 1) until line.entries.size) {
                if (line.entries[j].button != null) break
                line.entries[j].segments.forEach { sb.append(it.text) }
            }
            val trailing = sb.toString().trim()
            if (trailing.isNotEmpty()) {
                map[value] = trailing
            }
        }
    }
    return map
}

private fun normalizeShopLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

private fun isUtilityShopAction(clean: String): Boolean =
    listOf("全装备图鉴", "清理失效", "水晶兑换", "转换", "返回").any { clean.contains(it) } &&
        !clean.contains("婚戒")

private fun isShopCategoryTabLabel(clean: String): Boolean {
    val core =
        clean.trimStart('★', '✦', '▸', '▶', '◆', '◇', ' ')
            .substringBefore("(")
            .substringBefore("（")
            .trimEnd('★', '✦', '▸', '▶', ' ')
            .trim()
    if (core.isEmpty() || core.length > 8) return false
    if (core in SHOP_CATEGORY_EXACT) return true
    return core.endsWith("区") || core.endsWith("类") || core.endsWith("商店") || core.endsWith("专区") ||
        core.endsWith("道具") || core.endsWith("工具") || core.endsWith("古籍") ||
        core.endsWith("杂货") || core.endsWith("秘宝") || core.endsWith("补给")
}

private fun extractPriceTag(text: String): String? {
    if (OWNED_OR_DONE_KEYWORDS.any { text.contains(it, ignoreCase = true) }) {
        return OWNED_OR_DONE_KEYWORDS.first { text.contains(it, ignoreCase = true) }
    }
    PRICE_TOKEN_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { return it.replace(" ", "") }
    CURRENCY_SYMBOL_PREFIX_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { return it.replace(" ", "") }
    PAREN_PRICE_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { return it.replace(" ", "") }
    if (FREE_KEYWORDS.any { text.contains(it, ignoreCase = true) }) return "免费"
    return null
}

private fun extractHoldingTag(text: String): String? {
    val m = HOLDING_COUNT_REGEX.find(text) ?: return null
    val num = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
    return "持有 $num"
}

private fun stripShopDisplayName(
    cleanLabel: String,
    priceTag: String?,
    rarity: String?,
): String {
    var name = cleanLabel
    name = RAW_GEAR_ID_REGEX.replace(name, "")
    name = HOLDING_COUNT_REGEX.replace(name, "")
    if (priceTag != null) {
        name = name.replace(priceTag, "", ignoreCase = true)
    }
    name = PRICE_TOKEN_REGEX.replace(name, "")
    name = CURRENCY_SYMBOL_PREFIX_REGEX.replace(name, "")
    name = PAREN_PRICE_REGEX.replace(name, "")
    if (rarity != null) {
        name =
            name.replace("[$rarity]", "", ignoreCase = true)
                .replace("【$rarity】", "", ignoreCase = true)
                .replace("($rarity)", "", ignoreCase = true)
                .replace("（$rarity）", "", ignoreCase = true)
    }
    for (kw in OWNED_OR_DONE_KEYWORDS + FREE_KEYWORDS) {
        name =
            name.replace("[$kw]", "", ignoreCase = true)
                .replace("【$kw】", "", ignoreCase = true)
                .replace("($kw)", "", ignoreCase = true)
                .replace("（$kw）", "", ignoreCase = true)
                .replace(kw, "", ignoreCase = true)
    }
    name = name.replace(Regex("""[（(][\s·・/|,，:：\-—–]*[)）]"""), "")
    name = name.replace(Regex("""[（(][\s·・/|,，:：\-—–]+"""), "（")
    name = name.replace(Regex("""[\s·・/|,，:：\-—–]+[)）]"""), "）")
    name = SLOT_PREFIX_REGEX.replace(name, "")
    val cleaned =
        name.replace(Regex("""\s{2,}"""), " ")
            .replace(Regex("""[\s\-—–·・:：|/]+$"""), "")
            .replace(Regex("""^[\s\-—–·・:：|/]+"""), "")
            .trim()
    return cleaned.ifEmpty { cleanLabel }
}

private fun buildShopGood(
    item: TurnButtonItem,
    cleanLabel: String,
    trailing: String,
    activeSection: String,
    priceTag: String?,
    catalogLookup: Map<String, CatalogMatch>,
): EraShopGood {
    val combined = "$cleanLabel $trailing"
    val extractedId = RAW_GEAR_ID_REGEX.find(combined)?.groupValues?.getOrNull(1)?.lowercase()
    val labelRarity = inferRarityFromText(combined)
    val holdingTag = extractHoldingTag(combined)
    val strippedName = stripShopDisplayName(cleanLabel, priceTag, labelRarity)
    val noWorldPrefixName = WORLD_PREFIX_REGEX.replace(strippedName, "").trim()

    val match =
        extractedId?.let { catalogLookup[it] }
            ?: catalogLookup[strippedName.lowercase()]
            ?: catalogLookup[noWorldPrefixName.lowercase()]
            ?: catalogLookup[normalizeFuzzyKey(strippedName)]
            ?: catalogLookup[normalizeFuzzyKey(noWorldPrefixName)]
            ?: catalogLookup[item.button.value.trim().lowercase()]

    val finalName =
        match?.name?.takeIf { it.isNotBlank() && !isUtilityShopAction(cleanLabel) }
            ?: noWorldPrefixName.ifBlank { strippedName }

    val worldBadge =
        WORLD_PREFIX_REGEX.find(strippedName)?.value?.trim('·', '・', ' ')?.let(::normalizeShopWorldLabel)
            ?: match?.world?.let { shopWorldLabel(it) }
            ?: inferShopWorldFromSection(activeSection)

    val rarity = match?.rarity ?: labelRarity
    val inferredCat = resolveGoodCategory(cleanLabel, activeSection, match)
    val gearCat = match?.gearCategory ?: inferredCat.second
    val iconKey = inferredCat.third
    val isOwned = OWNED_OR_DONE_KEYWORDS.any { combined.contains(it, ignoreCase = true) }

    val cleanTrailing =
        RAW_GEAR_ID_REGEX.replace(trailing, "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    val desc =
        match?.desc?.takeIf { it.isNotBlank() }
            ?: cleanTrailing.takeIf { it.isNotBlank() && it != priceTag }

    return EraShopGood(
        button = item,
        displayName = finalName,
        subtitleTag = worldBadge,
        priceTag = priceTag,
        holdingTag = holdingTag,
        rarity = rarity,
        categoryName = match?.categoryName ?: inferredCat.first,
        gearCategory = gearCat,
        iconKey = iconKey,
        itemId = match?.id,
        world = match?.world,
        worldLabel = worldBadge,
        description = desc,
        isOwnedOrDisabled = isOwned,
        isUtilityAction = isUtilityShopAction(cleanLabel),
    )
}

private fun normalizeShopWorldLabel(raw: String): String? =
    when (raw.trim().lowercase()) {
        "崩2", "崩坏2", "崩坏学园2" -> "崩坏2"
        "奥拉手游", "奥拉星手游" -> "奥拉手游"
        "奥拉页游", "奥拉星页游" -> "奥拉页游"
        "约战", "约会大作战" -> "约战"
        "弑神者" -> "弑神者"
        "箱庭", "问题儿童" -> "箱庭"
        "东方", "幻想乡" -> "东方"
        "型月", "fgo" -> "型月"
        "星铁", "星穹铁道" -> "星铁"
        "black souls", "黑魂" -> "BLACK SOULS"
        "原神", "提瓦特" -> "原神"
        "龙族" -> "龙族"
        else -> raw.trim().ifBlank { null }
    }

private fun inferShopWorldFromSection(section: String): String? {
    if (section.isBlank()) return null
    val s = section.lowercase()
    return when {
        s.contains("崩坏学园2") || s.contains("崩坏2") || s.contains("崩坏核心") -> "崩坏2"
        s.contains("奥拉星手游") || s.contains("奥拉手游") -> "奥拉手游"
        s.contains("奥拉星页游") || s.contains("奥拉页游") -> "奥拉页游"
        s.contains("约会大作战") || s.contains("约战") -> "约战"
        s.contains("弑神者") -> "弑神者"
        s.contains("箱庭") || s.contains("问题儿童") -> "箱庭"
        s.contains("幻想乡") || s.contains("东方") -> "东方"
        s.contains("型月") || s.contains("圣杯") -> "型月"
        s.contains("星穹铁道") || s.contains("星铁") -> "星铁"
        s.contains("black souls") || s.contains("黑魂") || s.contains("不死者") -> "BLACK SOULS"
        s.contains("原神") || s.contains("提瓦特") -> "原神"
        s.contains("龙族") || s.contains("龙血") -> "龙族"
        else -> null
    }
}

private fun parseShopUnitPrice(priceTag: String?): ShopUnitPrice? {
    if (priceTag.isNullOrBlank()) return null
    val m = UNIT_PRICE_PARSE_REGEX.find(priceTag) ?: return null
    val amount = m.groupValues[1].replace(",", "").toLongOrNull()?.takeIf { it > 0L } ?: return null
    val rawCurrency = m.groupValues[2].trim()
    val canonicalCurrency =
        when (rawCurrency) {
            "尘" -> "共鸣之尘"
            "碎片" -> "法则碎片"
            else -> rawCurrency
        }
    return ShopUnitPrice(amount = amount, currency = canonicalCurrency)
}

private fun resolveBalanceForCurrency(
    currency: String,
    balances: List<Pair<String, String>>,
): Long? {
    val hit =
        balances.firstOrNull { (label, _) ->
            label == currency ||
                (currency == "共鸣之尘" && label.contains("尘")) ||
                (currency == "法则碎片" && label.contains("碎片")) ||
                (currency == "水晶" && label.contains("水晶")) ||
                ((currency == "金" || currency == "金币") && (label.contains("所持金") || label.contains("金"))) ||
                ((currency == "CM" || currency == "筹码") && label.contains("筹码"))
        } ?: return null
    return hit.second.replace(",", "").toLongOrNull()
}

private fun resolveMaxBatchQuantity(
    unitPrice: ShopUnitPrice?,
    balances: List<Pair<String, String>>,
): Int {
    if (unitPrice == null || unitPrice.amount <= 0L) return 1
    val balance = resolveBalanceForCurrency(unitPrice.currency, balances) ?: return 1
    if (balance < unitPrice.amount) return 1
    return (balance / unitPrice.amount).coerceIn(1L, MAX_BATCH_PURCHASE_COUNT.toLong()).toInt()
}

private fun shopWorldLabel(world: String): String? =
    when (world.trim().lowercase()) {
        "ggz" -> "崩坏2"
        "aola" -> "奥拉手游"
        "aola_web" -> "奥拉页游"
        "date_a_live" -> "约战"
        "campione" -> "弑神者"
        "mondaiji" -> "箱庭"
        "touhou" -> "东方"
        "fgo" -> "型月"
        "hsr" -> "星铁"
        "black_souls" -> "BLACK SOULS"
        "genshin" -> "原神"
        "dragon_raja" -> "龙族"
        else -> null
    }

private fun resolveGoodCategory(
    name: String,
    section: String,
    match: CatalogMatch?,
): Triple<String, GearSlotCategory?, EraIconKey> {
    if (match != null) {
        val key =
            when (match.gearCategory) {
                GearSlotCategory.WEAPON -> EraIconKey.COMBAT
                GearSlotCategory.OUTFIT -> EraIconKey.OUTFIT
                GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT -> EraIconKey.ACHIEVEMENT
                GearSlotCategory.FAMILIAR -> EraIconKey.SUMMON
                null -> EraIconKey.GROWTH
            }
        return Triple(match.categoryName, match.gearCategory, key)
    }
    val hint = "$section $name".lowercase()
    return when {
        listOf("武器", "枪", "剑", "炮", "弓", "刃", "刀", "镰", "狙", "霰弹", "步枪").any {
            hint.contains(it)
        } -> Triple("武器", GearSlotCategory.WEAPON, EraIconKey.COMBAT)
        listOf("服装", "衣服", "防具", "战衣", "礼装", "裙", "甲", "衣装").any { hint.contains(it) } ->
            Triple("服装", GearSlotCategory.OUTFIT, EraIconKey.OUTFIT)
        listOf("徽章", "圣痕", "星灵", "纹章", "饰品", "奇点印", "破限").any { hint.contains(it) } ->
            Triple("徽章", GearSlotCategory.BADGE, EraIconKey.ACHIEVEMENT)
        listOf("使魔", "宠物", "人偶", "伙伴", "妖精").any { hint.contains(it) } ->
            Triple("使魔", GearSlotCategory.FAMILIAR, EraIconKey.SUMMON)
        listOf("养成", "突破", "强化", "经验", "材料", "培养", "精粹", "结晶", "习得", "魔法").any {
            hint.contains(it)
        } -> Triple("养成", null, EraIconKey.GROWTH)
        listOf("茶", "回复", "药", "食", "体", "气", "补给", "休憩").any { hint.contains(it) } ->
            Triple("补给", null, EraIconKey.REST)
        else -> Triple("道具", null, EraIconKey.SHOP)
    }
}

private fun shopCategorySymbol(cat: String): String =
    when (cat) {
        "全部" -> "✦"
        "武器" -> "⚔"
        "服装" -> "🛡"
        "徽章" -> "◈"
        "使魔" -> "★"
        "养成" -> "❖"
        "补给" -> "✚"
        else -> "◇"
    }

private fun formatCompactShopPrice(raw: String): String =
    raw.replace("共鸣之尘", "尘")
        .replace("法则碎片", "碎片")
        .replace("星灵结晶", "结晶")

private fun detectShopTitle(
    fallbackTitle: String,
    contextTexts: List<String>,
): String {
    val lineHit =
        contextTexts.firstOrNull { line ->
            line.length <= 32 && SHOP_HEADER_KEYWORDS.any { line.contains(it, ignoreCase = true) }
        }
    return lineHit?.trim('─', '━', '=', '□', '■', '◆', '◇', '◈', ' ')?.ifBlank { null }
        ?: if (SHOP_HEADER_KEYWORDS.any { fallbackTitle.contains(it, ignoreCase = true) }) {
            fallbackTitle
        } else {
            "圣痕补给商店"
        }
}

private val BALANCE_LINE_HINTS = listOf("资产", "水晶", "共鸣之尘", "法则碎片", "所持金", "筹码", "金币")

private fun detectShopBalances(lines: List<String>): List<Pair<String, String>> {
    val found = LinkedHashMap<String, String>()
    for (line in lines) {
        if (BALANCE_LINE_HINTS.none { line.contains(it) }) {
            continue
        }
        for (m in BALANCE_PAIR_REGEX.findAll(line)) {
            val k = m.groupValues[1].trim()
            val v = m.groupValues[2].trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                found[k] = v
            }
        }
    }
    return found.entries.take(4).map { it.key to it.value }
}

/**
 * 星铁风高密度磨砂商店：
 * - 单行极简顶栏（搜索/世界/稀有度/工具 + 右侧 3 货币磨砂胶囊），彻底告别 5 层堆叠；
 * - 横屏左侧 70dp 竖向磨砂分类轨 + 右侧 5 列星铁小图标紧凑货架（40dp 图标）；
 * - 兑换反馈与批量进度改顶部自动淡出悬浮轻 Toast，不占用货架高度。
 */
@Composable
internal fun EraShopGridBody(
    model: EraShopMenuModel,
    gameDir: String?,
    catalog: GearCatalog?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
    onBatchPick: ((TurnButtonItem, Int, String) -> Unit)? = null,
    onCancelBatch: (() -> Unit)? = null,
) {
    var inspectingGood by remember(model.goods) { mutableStateOf<EraShopGood?>(null) }
    var dismissedFeedbackText by remember { mutableStateOf<String?>(null) }
    var lastToastKey by remember { mutableLongStateOf(0L) }

    val utilityGoods = remember(model.goods) { model.goods.filter { it.isUtilityAction } }
    val regularGoods = remember(model.goods) { model.goods.filterNot { it.isUtilityAction } }

    val availableWorlds =
        remember(regularGoods) {
            val present = regularGoods.mapNotNull { it.worldLabel }.toSet()
            val ordered = CANONICAL_WORLD_ORDER.filter { it in present }
            val extra = (present - ordered.toSet()).sorted()
            ordered + extra
        }
    val worldCounts =
        remember(regularGoods) {
            regularGoods.mapNotNull { it.worldLabel }.groupingBy { it }.eachCount()
        }
    val availableRarities =
        remember(regularGoods) {
            val present = regularGoods.mapNotNull { it.rarity }.toSet()
            val ordered = RARITY_SORT_ORDER.filter { it in present }
            val extra = (present - ordered.toSet()).sorted()
            ordered + extra
        }
    val rarityCounts =
        remember(regularGoods) {
            regularGoods.mapNotNull { it.rarity }.groupingBy { it }.eachCount()
        }

    val storedCat = EraShopFilterMemory.selectedLocalCat
    val effectiveLocalCat =
        if (storedCat == "全部" || model.localCategories.isEmpty() || storedCat !in model.localCategories) {
            "全部"
        } else {
            storedCat
        }
    val storedWorld = EraShopFilterMemory.selectedWorld
    val effectiveWorld =
        if (storedWorld == "全部" || storedWorld !in availableWorlds) {
            "全部"
        } else {
            storedWorld
        }
    val storedRarity = EraShopFilterMemory.selectedRarity
    val effectiveRarity =
        if (storedRarity == "全部" || storedRarity !in availableRarities) {
            "全部"
        } else {
            storedRarity
        }
    val searchQuery = EraShopFilterMemory.searchQuery
    val trimmedQuery = searchQuery.trim()
    val hasActiveFilter =
        effectiveLocalCat != "全部" ||
            effectiveWorld != "全部" ||
            effectiveRarity != "全部" ||
            trimmedQuery.isNotEmpty()

    val filteredGoods =
        remember(regularGoods, effectiveLocalCat, effectiveWorld, effectiveRarity, trimmedQuery) {
            regularGoods.filter { good ->
                val catOk = effectiveLocalCat == "全部" || good.categoryName == effectiveLocalCat
                val worldOk = effectiveWorld == "全部" || good.worldLabel == effectiveWorld
                val rarityOk = effectiveRarity == "全部" || good.rarity == effectiveRarity
                val queryOk =
                    trimmedQuery.isEmpty() ||
                        good.displayName.contains(trimmedQuery, ignoreCase = true) ||
                        good.worldLabel?.contains(trimmedQuery, ignoreCase = true) == true ||
                        good.description?.contains(trimmedQuery, ignoreCase = true) == true
                catOk && worldOk && rarityOk && queryOk
            }
        }
    val catCounts =
        remember(regularGoods) {
            regularGoods.groupingBy { it.categoryName }.eachCount()
        }

    val batchStatus = EraShopFilterMemory.batchStatus
    val batchBusy = batchStatus?.inProgress == true

    // 购买反馈轻 Toast 自动 2.4 秒淡出，不永久霸占版面
    val activeFeedback =
        model.feedbackMessage?.takeIf { it != dismissedFeedbackText && batchStatus == null }
    LaunchedEffect(batchStatus?.timestampMs, batchBusy) {
        val status = batchStatus ?: return@LaunchedEffect
        if (!status.inProgress) {
            lastToastKey = status.timestampMs
            delay(TOAST_AUTO_DISMISS_MS)
            if (EraShopFilterMemory.batchStatus?.timestampMs == lastToastKey) {
                EraShopFilterMemory.batchStatus = null
            }
        }
    }
    LaunchedEffect(activeFeedback) {
        val fb = activeFeedback ?: return@LaunchedEffect
        delay(TOAST_AUTO_DISMISS_MS)
        dismissedFeedbackText = fb
    }

    val columns = if (isLandscape) SHOP_COLS_LANDSCAPE else SHOP_COLS_PORTRAIT
    val iconSize = if (isLandscape) 40.dp else 38.dp
    val showLeftCategoryRail = isLandscape && (model.localCategories.isNotEmpty() || model.engineCategoryTabs.isNotEmpty())

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // 唯一单行顶栏：精简筛选 + 工具下拉 + 右侧 3 货币磨砂胶囊
            ShopUnifiedTopBar(
                searchQuery = searchQuery,
                onSearchQueryChange = { EraShopFilterMemory.searchQuery = it },
                availableWorlds = availableWorlds,
                worldCounts = worldCounts,
                selectedWorld = effectiveWorld,
                onSelectWorld = { EraShopFilterMemory.selectedWorld = it },
                availableRarities = availableRarities,
                rarityCounts = rarityCounts,
                selectedRarity = effectiveRarity,
                onSelectRarity = { EraShopFilterMemory.selectedRarity = it },
                utilityGoods = utilityGoods,
                balances = model.balances,
                totalCount = regularGoods.size,
                filteredCount = filteredGoods.size,
                hasActiveFilter = hasActiveFilter,
                onResetFilters = {
                    EraShopFilterMemory.selectedLocalCat = "全部"
                    EraShopFilterMemory.selectedWorld = "全部"
                    EraShopFilterMemory.selectedRarity = "全部"
                    EraShopFilterMemory.searchQuery = ""
                },
                onPickUtility = { util ->
                    if (!batchBusy) {
                        EraShopFilterMemory.batchStatus = null
                        onPick(util.button)
                    }
                },
            )

            // 竖屏分类横向条（横屏已收进左侧竖轨）
            if (!showLeftCategoryRail && (model.localCategories.isNotEmpty() || model.engineCategoryTabs.isNotEmpty())) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    model.engineCategoryTabs.forEach { tabBtn ->
                        StigmaTabPill(
                            label = normalizeShopLabel(tabBtn.label),
                            selected = false,
                            accent = StigmaPalette.StarlightHighlight,
                            height = 26.dp,
                            onClick = {
                                if (!batchBusy) {
                                    EraShopFilterMemory.batchStatus = null
                                    onPick(tabBtn)
                                }
                            },
                        )
                    }
                    if (model.engineCategoryTabs.isEmpty()) {
                        model.localCategories.forEach { cat ->
                            val count = if (cat == "全部") regularGoods.size else catCounts[cat]
                            StigmaTabPill(
                                label = cat,
                                selected = cat == effectiveLocalCat,
                                count = count,
                                accent = StigmaPalette.StigmaGoldBright,
                                height = 26.dp,
                                onClick = { EraShopFilterMemory.selectedLocalCat = cat },
                            )
                        }
                    }
                }
            }

            // 主内容区：横屏左分类竖轨 + 右通高货架
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (showLeftCategoryRail) {
                    Column(
                        modifier =
                            Modifier
                                .width(72.dp)
                                .fillMaxHeight()
                                .stigmaFrostedGlass(
                                    shape = StigmaShape.CardSmall,
                                    backgroundBrush = StigmaBrushes.InsetPanel,
                                    borderBrush = StigmaBrushes.HairlineBorder,
                                    borderWidth = 0.65.dp,
                                )
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = 4.dp, horizontal = 3.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        model.engineCategoryTabs.forEach { tabBtn ->
                            val label = normalizeShopLabel(tabBtn.label)
                            StigmaVerticalNavItem(
                                symbol = shopCategorySymbol(label),
                                label = label,
                                selected = false,
                                accent = StigmaPalette.StarlightHighlight,
                                onClick = {
                                    if (!batchBusy) {
                                        EraShopFilterMemory.batchStatus = null
                                        onPick(tabBtn)
                                    }
                                },
                            )
                        }
                        if (model.engineCategoryTabs.isEmpty()) {
                            model.localCategories.forEach { cat ->
                                val count = if (cat == "全部") regularGoods.size else catCounts[cat]
                                StigmaVerticalNavItem(
                                    symbol = shopCategorySymbol(cat),
                                    label = cat,
                                    selected = cat == effectiveLocalCat,
                                    count = count,
                                    accent = StigmaPalette.StigmaGoldBright,
                                    onClick = { EraShopFilterMemory.selectedLocalCat = cat },
                                )
                            }
                        }
                    }
                }

                if (filteredGoods.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (hasActiveFilter) "没有符合当前筛选条件的商品" else "当前分类暂无可兑换商品",
                                color = StigmaPalette.TextTertiary,
                                style = EraStigmaTypography.bodyMedium,
                            )
                            if (hasActiveFilter) {
                                StigmaActionChip(
                                    label = "重置筛选",
                                    onClick = {
                                        EraShopFilterMemory.selectedLocalCat = "全部"
                                        EraShopFilterMemory.selectedWorld = "全部"
                                        EraShopFilterMemory.selectedRarity = "全部"
                                        EraShopFilterMemory.searchQuery = ""
                                    },
                                    accent = StigmaPalette.StigmaGoldBright,
                                    backgroundColor = StigmaPalette.StigmaGoldSoft,
                                    height = 26.dp,
                                    shape = StigmaShape.Chip,
                                )
                            }
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(top = 1.dp, bottom = 6.dp),
                    ) {
                        itemsIndexed(
                            items = filteredGoods,
                            key = { idx, g -> "${idx}_${g.button.button.value}\u0000${g.displayName}" },
                        ) { _, good ->
                            EraShopGridTile(
                                good = good,
                                gameDir = gameDir,
                                iconSize = iconSize,
                                onClick = {
                                    if (batchBusy) return@EraShopGridTile
                                    if (good.isUtilityAction && good.priceTag == null) {
                                        EraShopFilterMemory.batchStatus = null
                                        onPick(good.button)
                                    } else {
                                        inspectingGood = good
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 悬浮轻 Toast：替代原先占满两整行的固定提示栏与批量进度条
        val toastText = batchStatus?.message ?: activeFeedback?.removePrefix("▸")?.trim()
        if (!toastText.isNullOrBlank()) {
            val isErr =
                batchStatus?.isError
                    ?: (toastText.contains("不足") || toastText.contains("已经持有") || toastText.contains("已经习得"))
            val toastAccent =
                when {
                    batchBusy -> StigmaPalette.StigmaGoldBright
                    isErr -> StigmaPalette.Crimson
                    else -> StigmaPalette.Emerald
                }
            StigmaFloatingToast(
                message = toastText,
                accent = toastAccent,
                actionLabel = if (batchBusy && onCancelBatch != null) "停止" else null,
                onAction = onCancelBatch,
                onDismiss = {
                    if (!batchBusy) {
                        EraShopFilterMemory.batchStatus = null
                        dismissedFeedbackText = model.feedbackMessage
                    }
                },
                modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 36.dp, start = 16.dp, end = 16.dp)
                        .widthIn(max = 480.dp),
            )
        }

        inspectingGood?.let { good ->
            if (good.itemId != null && good.gearCategory != null && catalog != null) {
                EraGearDetailOverlay(
                    target =
                        EraGearDetailTarget(
                            itemId = good.itemId,
                            category = good.gearCategory,
                            fallbackName = good.displayName,
                            fallbackRarity = good.rarity,
                            isEquipped = good.isOwnedOrDisabled,
                            equippedLocationLabel =
                                listOfNotNull(good.priceTag?.let { "兑换价 $it" }, good.holdingTag)
                                    .joinToString(" · ")
                                    .ifBlank { null },
                            statusLabel =
                                if (good.isOwnedOrDisabled) {
                                    "✓ 已拥有"
                                } else {
                                    good.priceTag?.let { "未拥有 · 兑换价 $it" } ?: "可兑换"
                                },
                            actionButtonLabel =
                                if (good.isOwnedOrDisabled) {
                                    "已持有 · 确认"
                                } else {
                                    "✦ 共鸣兑换 (${good.priceTag ?: "确认"})"
                                },
                            canToggleEquip = true,
                        ),
                    catalog = catalog,
                    gameDir = gameDir,
                    isLandscape = isLandscape,
                    onToggleEquip = {
                        inspectingGood = null
                        EraShopFilterMemory.batchStatus = null
                        onPick(good.button)
                    },
                    onDismiss = { inspectingGood = null },
                )
            } else {
                EraShopDetailOverlay(
                    good = good,
                    balances = model.balances,
                    gameDir = gameDir,
                    onExchange = { quantity ->
                        inspectingGood = null
                        if (quantity > 1 && onBatchPick != null) {
                            onBatchPick(good.button, quantity, good.displayName)
                        } else {
                            EraShopFilterMemory.batchStatus = null
                            onPick(good.button)
                        }
                    },
                    onClose = { inspectingGood = null },
                )
            }
        }
    }
}

/** 商店唯一单行极简顶栏：搜索 + 世界/稀有度筛选 + 工具下拉 + 右侧 3 货币磨砂胶囊。 */
@Composable
private fun ShopUnifiedTopBar(
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    availableWorlds: List<String>,
    worldCounts: Map<String, Int>,
    selectedWorld: String,
    onSelectWorld: (String) -> Unit,
    availableRarities: List<String>,
    rarityCounts: Map<String, Int>,
    selectedRarity: String,
    onSelectRarity: (String) -> Unit,
    utilityGoods: List<EraShopGood>,
    balances: List<Pair<String, String>>,
    totalCount: Int,
    filteredCount: Int,
    hasActiveFilter: Boolean,
    onResetFilters: () -> Unit,
    onPickUtility: (EraShopGood) -> Unit,
) {
    var worldMenuExpanded by remember { mutableStateOf(false) }
    var rarityMenuExpanded by remember { mutableStateOf(false) }
    var utilityMenuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth().height(30.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 紧凑磨砂搜索框
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .height(28.dp)
                    .stigmaFrostedGlass(
                        shape = StigmaShape.Pill,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush =
                            if (searchQuery.isNotBlank()) StigmaBrushes.GoldBorder else StigmaBrushes.HairlineBorder,
                        borderWidth = 0.7.dp,
                        showSpecularSheen = false,
                    )
                    .padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = "⌕",
                color = if (searchQuery.isNotBlank()) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                fontSize = 11.5.sp,
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (searchQuery.isEmpty()) {
                    Text(
                        text = "搜索 ($filteredCount/$totalCount)",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    singleLine = true,
                    textStyle =
                        TextStyle(
                            color = StigmaPalette.TextPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    cursorBrush = SolidColor(StigmaPalette.StigmaGoldBright),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (searchQuery.isNotEmpty()) {
                Text(
                    text = "✕",
                    color = StigmaPalette.TextSecondary,
                    fontSize = 9.5.sp,
                    modifier = Modifier.clickable { onSearchQueryChange("") }.padding(horizontal = 2.dp),
                )
            }
        }

        // 世界下拉
        if (availableWorlds.isNotEmpty()) {
            Box {
                val active = selectedWorld != "全部"
                StigmaActionChip(
                    label = if (active) "$selectedWorld ▾" else "世界 ▾",
                    onClick = { worldMenuExpanded = true },
                    accent = if (active) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                    backgroundColor = if (active) StigmaPalette.StigmaGoldSoft else Color(0x66161529),
                    height = 28.dp,
                    shape = StigmaShape.Pill,
                )
                DropdownMenu(
                    expanded = worldMenuExpanded,
                    onDismissRequest = { worldMenuExpanded = false },
                    containerColor = Color(0xF5151428),
                    modifier = Modifier.heightIn(max = 260.dp),
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "全部世界 ($totalCount)",
                                color = if (!active) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = if (!active) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            onSelectWorld("全部")
                            worldMenuExpanded = false
                        },
                    )
                    availableWorlds.forEach { w ->
                        val isSel = w == selectedWorld
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "$w (${worldCounts[w] ?: 0})",
                                    color = if (isSel) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                            onClick = {
                                onSelectWorld(w)
                                worldMenuExpanded = false
                            },
                        )
                    }
                }
            }
        }

        // 稀有度下拉
        if (availableRarities.size >= 2) {
            Box {
                val active = selectedRarity != "全部"
                StigmaActionChip(
                    label = if (active) "$selectedRarity ▾" else "星级 ▾",
                    onClick = { rarityMenuExpanded = true },
                    accent = if (active) StigmaPalette.CyanGlow else StigmaPalette.TextSecondary,
                    backgroundColor = if (active) StigmaPalette.CyanSoft else Color(0x66161529),
                    height = 28.dp,
                    shape = StigmaShape.Pill,
                )
                DropdownMenu(
                    expanded = rarityMenuExpanded,
                    onDismissRequest = { rarityMenuExpanded = false },
                    containerColor = Color(0xF5151428),
                    modifier = Modifier.heightIn(max = 240.dp),
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "全部星级",
                                color = if (!active) StigmaPalette.CyanGlow else StigmaPalette.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = if (!active) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            onSelectRarity("全部")
                            rarityMenuExpanded = false
                        },
                    )
                    availableRarities.forEach { r ->
                        val isSel = r == selectedRarity
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "$r (${rarityCounts[r] ?: 0})",
                                    color = if (isSel) StigmaPalette.CyanGlow else StigmaPalette.TextPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                            onClick = {
                                onSelectRarity(r)
                                rarityMenuExpanded = false
                            },
                        )
                    }
                }
            }
        }

        if (hasActiveFilter) {
            StigmaActionChip(
                label = "重置",
                onClick = onResetFilters,
                accent = StigmaPalette.Crimson,
                backgroundColor = StigmaPalette.CrimsonSoft,
                height = 28.dp,
                shape = StigmaShape.Pill,
            )
        }

        // 特殊入口（全装备图鉴 / 清理失效 / 水晶换尘）折叠收进一枚轻量磨砂下拉，彻底释放一行高度
        if (utilityGoods.isNotEmpty()) {
            Box {
                StigmaActionChip(
                    label = "✦ 专柜 ▾",
                    onClick = { utilityMenuExpanded = true },
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                    height = 28.dp,
                    shape = StigmaShape.Pill,
                )
                DropdownMenu(
                    expanded = utilityMenuExpanded,
                    onDismissRequest = { utilityMenuExpanded = false },
                    containerColor = Color(0xF5151428),
                ) {
                    utilityGoods.forEach { util ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "✦ ${util.displayName}",
                                    color =
                                        if (util.displayName.contains("清理")) {
                                            StigmaPalette.Crimson
                                        } else {
                                            StigmaPalette.StigmaGoldBright
                                        },
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = {
                                utilityMenuExpanded = false
                                onPickUtility(util)
                            },
                        )
                    }
                }
            }
        }

        // 右侧精简磨砂货币胶囊
        if (balances.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                balances.take(3).forEachIndexed { idx, (label, amount) ->
                    val accent =
                        when (idx) {
                            0 -> StigmaPalette.CyanGlow
                            1 -> StigmaPalette.StigmaGoldBright
                            else -> StigmaPalette.StarlightHighlight
                        }
                    val shortName =
                        when {
                            label.contains("尘") -> "尘"
                            label.contains("碎片") -> "碎片"
                            else -> label
                        }
                    Row(
                        modifier =
                            Modifier
                                .height(26.dp)
                                .stigmaFrostedGlass(
                                    shape = StigmaShape.Pill,
                                    backgroundBrush = StigmaBrushes.InsetPanel,
                                    borderBrush =
                                        Brush.horizontalGradient(
                                            listOf(accent.copy(alpha = 0.52f), Color(0x20FFFFFF)),
                                        ),
                                    borderWidth = 0.65.dp,
                                    accentRim = accent,
                                    showSpecularSheen = false,
                                )
                                .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(text = shortName, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
                        Text(
                            text = amount,
                            color = accent,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 星铁风紧凑磨砂商品格：
 * - 图标瘦身至 40dp，取消厚底座与高饱和粗红框；
 * - 上半区轻柔稀有度顶光漫反射 + 紧凑双行品名 + 底部一体化磨砂价签带。
 */
@Composable
private fun EraShopGridTile(
    good: EraShopGood,
    gameDir: String?,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val rarityVisual = rarityVisualFor(good.rarity)
    val hasRarity = good.rarity != null
    val cardAccent =
        when {
            good.isOwnedOrDisabled -> StigmaPalette.Emerald
            hasRarity -> rarityVisual.primary
            good.displayName.contains("婚戒") -> StigmaPalette.RoseAccent
            good.categoryName == "养成" -> StigmaPalette.Emerald
            else -> StigmaPalette.StigmaGold
        }
    val topGlow =
        Brush.verticalGradient(
            listOf(
                cardAccent.copy(alpha = if (hasRarity) 0.22f else 0.12f),
                Color(0x88151428),
                Color(0xA60E0D1D),
            ),
        )
    val borderBrush =
        if (hasRarity) {
            Brush.linearGradient(
                listOf(rarityVisual.primary.copy(alpha = 0.72f), rarityVisual.secondary.copy(alpha = 0.26f)),
            )
        } else {
            StigmaBrushes.HairlineBorder
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .alpha(if (good.isOwnedOrDisabled) 0.68f else 1f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = topGlow,
                    borderBrush = borderBrush,
                    borderWidth = if (hasRarity) 0.85.dp else 0.65.dp,
                    accentRim = cardAccent,
                    showSpecularSheen = !good.isOwnedOrDisabled,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
    ) {
        // 上部图标与极简角标
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = 7.dp, bottom = 5.dp, start = 6.dp, end = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            ShopGoodIcon(good = good, gameDir = gameDir, size = iconSize)
            good.rarity?.let { r ->
                Text(
                    text = r,
                    color = rarityVisual.primary,
                    fontSize = 7.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0x99090814))
                            .padding(horizontal = 4.dp, vertical = 0.5.dp),
                )
            }
            if (good.isOwnedOrDisabled) {
                Text(
                    text = "✓",
                    color = StigmaPalette.Emerald,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier =
                        Modifier
                            .align(Alignment.TopEnd)
                            .clip(RoundedCornerShape(4.dp))
                            .background(StigmaPalette.EmeraldSoft)
                            .padding(horizontal = 4.dp, vertical = 0.5.dp),
                )
            } else {
                good.subtitleTag?.let { tag ->
                    Text(
                        text = tag,
                        color = StigmaPalette.TextSecondary,
                        fontSize = 7.5.sp,
                        maxLines = 1,
                        modifier =
                            Modifier
                                .align(Alignment.TopEnd)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0x88090814))
                                .padding(horizontal = 4.dp, vertical = 0.5.dp),
                    )
                }
            }
        }

        // 品名（清晰紧凑 2 行）
        Text(
            text = good.displayName,
            color = StigmaPalette.TextPrimary,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            minLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
        )

        // 一体化底部磨砂价签条（去掉套娃外框按钮感）
        val rawBadge = good.priceTag ?: good.holdingTag ?: good.categoryName
        val footerText = formatCompactShopPrice(rawBadge)
        val footerAccent =
            when {
                good.isOwnedOrDisabled -> StigmaPalette.Emerald
                good.priceTag != null -> StigmaPalette.StigmaGoldBright
                else -> StigmaPalette.StarlightHighlight
            }
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(Color(0x66080814))
                    .padding(horizontal = 5.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = footerText,
                color = footerAccent,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ShopGoodIcon(
    good: EraShopGood,
    gameDir: String?,
    size: Dp,
) {
    val gearCat = good.gearCategory
    if (gearCat != null) {
        EraGearIcon(
            category = gearCat,
            rarity = good.rarity,
            gameDir = gameDir,
            itemId = good.itemId,
            world = good.world,
            size = size,
            dimmed = good.isOwnedOrDisabled,
            contentDescription = good.displayName,
        )
    } else {
        EraFuncIcon(
            iconKey = good.iconKey,
            gameDir = gameDir,
            size = size,
            contentDescription = good.displayName,
        )
    }
}

/** 通用道具/材料商品详情浮层（支持 ×1 / ×5 / ×10 / ×50 / MAX 一键直达批量兑换）。 */
@Composable
private fun EraShopDetailOverlay(
    good: EraShopGood,
    balances: List<Pair<String, String>>,
    gameDir: String?,
    onExchange: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val rarityVisual = rarityVisualFor(good.rarity)
    val unitPrice = remember(good.priceTag) { parseShopUnitPrice(good.priceTag) }
    val maxQty = remember(unitPrice, balances) { resolveMaxBatchQuantity(unitPrice, balances) }
    val supportsBatch = !good.isOwnedOrDisabled && !good.isUtilityAction
    var quantity by remember(good.button.button.value, good.displayName) { mutableIntStateOf(1) }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(StigmaPalette.Scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
            contentAlignment = Alignment.Center,
        ) {
            StigmaCard(
                modifier =
                    Modifier
                        .widthIn(min = 300.dp, max = 450.dp)
                        .fillMaxWidth(0.86f)
                        .heightIn(max = 410.dp)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                shape = StigmaShape.Card,
                backgroundBrush = StigmaBrushes.HeroCard,
                borderBrush = if (good.rarity != null) rarityVisual.borderBrush else StigmaBrushes.GoldBorder,
                borderWidth = 0.9.dp,
                contentPadding = PaddingValues(14.dp),
                shimmerEnabled = true,
                ornamental = true,
                animateEnter = true,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StigmaSectionTitle(title = "补给详情", modifier = Modifier.weight(1f))
                    StigmaActionChip(
                        label = "✕",
                        onClick = onClose,
                        accent = StigmaPalette.TextSecondary,
                        backgroundColor = StigmaPalette.GlassSoft,
                        height = 24.dp,
                        shape = StigmaShape.Chip,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ShopGoodIcon(good = good, gameDir = gameDir, size = 54.dp)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = good.displayName,
                                color = StigmaPalette.TextPrimary,
                                style = EraStigmaTypography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                good.rarity?.let { r ->
                                    StigmaBadge(
                                        label = r,
                                        accent = rarityVisual.primary,
                                        backgroundColor = rarityVisual.badgeBg,
                                    )
                                }
                                StigmaBadge(
                                    label = good.categoryName,
                                    accent = StigmaPalette.StarlightHighlight,
                                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                                )
                                good.holdingTag?.let { hold ->
                                    StigmaBadge(
                                        label = hold,
                                        accent = StigmaPalette.Emerald,
                                        backgroundColor = StigmaPalette.EmeraldSoft,
                                    )
                                }
                            }
                            val priceSummary =
                                if (unitPrice != null && quantity > 1) {
                                    "预计消耗：${unitPrice.amount * quantity}${unitPrice.currency}（单价 ${good.priceTag}）"
                                } else {
                                    "兑换消耗：${good.priceTag ?: "按商店规则结算"}"
                                }
                            Text(
                                text = priceSummary,
                                color = StigmaPalette.StigmaGoldBright,
                                style = EraStigmaTypography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    if (!good.description.isNullOrBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.Chip,
                                        backgroundBrush = StigmaBrushes.InsetPanel,
                                        borderBrush = StigmaBrushes.HairlineBorder,
                                        borderWidth = 0.6.dp,
                                        showSpecularSheen = false,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = good.description,
                                color = StigmaPalette.TextSecondary,
                                style = EraStigmaTypography.bodySmall,
                            )
                        }
                    }
                    if (supportsBatch) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.Chip,
                                        backgroundBrush = StigmaBrushes.InsetPanel,
                                        borderBrush = StigmaBrushes.HairlineBorder,
                                        borderWidth = 0.6.dp,
                                        showSpecularSheen = false,
                                    )
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "采购数量",
                                    color = StigmaPalette.TextSecondary,
                                    style = EraStigmaTypography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "×$quantity（上限 ×$maxQty）",
                                    color = StigmaPalette.StigmaGoldBright,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                val presets =
                                    listOf(
                                        "×1" to 1,
                                        "×5" to 5,
                                        "×10" to 10,
                                        "×50" to 50.coerceAtMost(maxQty),
                                        "MAX" to maxQty,
                                    ).distinctBy { it.second }
                                presets.forEach { (label, targetQty) ->
                                    val selected = quantity == targetQty
                                    val chipLabel = if (label == "MAX" && maxQty > 1) "MAX($maxQty)" else label
                                    StigmaActionChip(
                                        label = chipLabel,
                                        onClick = { quantity = targetQty.coerceAtLeast(1) },
                                        accent =
                                            if (selected) {
                                                StigmaPalette.StigmaGoldBright
                                            } else {
                                                StigmaPalette.TextSecondary
                                            },
                                        backgroundColor =
                                            if (selected) {
                                                StigmaPalette.StigmaGoldSoft
                                            } else {
                                                Color(0x52161529)
                                            },
                                        height = 25.dp,
                                        shape = StigmaShape.Chip,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StigmaButton(
                        label = "取消",
                        onClick = onClose,
                        modifier = Modifier.weight(1f).height(34.dp),
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                    val buyLabel =
                        when {
                            good.isOwnedOrDisabled -> "再次确认"
                            quantity > 1 -> "✦ 一次兑换 ×$quantity"
                            else -> "✦ 立即兑换"
                        }
                    StigmaButton(
                        label = buyLabel,
                        onClick = { onExchange(if (supportsBatch) quantity else 1) },
                        modifier = Modifier.weight(1.4f).height(34.dp),
                        style = StigmaButtonStyle.Gold,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                }
            }
        }
    }
}
