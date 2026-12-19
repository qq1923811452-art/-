@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
    "ReturnCount",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.duel

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.EraCardImageSource
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.parseHexColor
import com.mistbell.tavern.v3.feature.era.ui.EraCharaTable
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

internal sealed interface OcgRichMenuModel {
    val headerTitle: String
    val itemCount: Int

    data class MonsterList(
        override val headerTitle: String,
        val deckTabs: List<TurnButtonItem>,
        val filterTools: List<TurnButtonItem>,
        val characters: List<OcgCharaCardEntry>,
        val pageButtons: List<TurnButtonItem>,
        val footerActions: List<TurnButtonItem>,
    ) : OcgRichMenuModel {
        override val itemCount: Int get() = characters.size
    }

    data class DeckList(
        override val headerTitle: String,
        val isOpponentDeck: Boolean,
        val pageText: String?,
        val modeTabs: List<TurnButtonItem>,
        val utilityTools: List<TurnButtonItem>,
        val decks: List<OcgDeckCardEntry>,
        val pageButtons: List<TurnButtonItem>,
        val footerActions: List<TurnButtonItem>,
    ) : OcgRichMenuModel {
        override val itemCount: Int get() = decks.size
    }
}

internal data class OcgCharaCardEntry(
    val button: TurnButtonItem,
    val code: String,
    val displayName: String,
    val lookupName: String,
    val barKind: String?,
    val barCur: Int?,
    val barMax: Int?,
    val affectionRank: String?,
    val statusBadge: String?,
    val isFavorite: Boolean,
    val isInHome: Boolean,
    val hasKojo: Boolean,
    val isUnowned: Boolean,
    val accentColor: Color?,
)

internal data class OcgDeckCardEntry(
    val button: TurnButtonItem,
    val code: String,
    val deckName: String,
    val subtitle: String?,
    val repCards: List<String>,
    val isLastUsed: Boolean,
    val isUnusable: Boolean,
    val accentColor: Color?,
)

private object OcgRichMenuParser {
    private val MONSTER_TOOL_CODES =
        setOf("9970", "9971", "9979", "9980", "9981", "9982", "9983", "9984", "9985", "9986", "9987", "9988", "9989", "9990")
    private val MONSTER_PAGE_CODES = setOf("7776", "7775", "7778", "7777")
    private val DECK_TAB_CODES = setOf("6666", "6667", "6668", "6669", "6670", "6671")

    private val LEADING_INDEX_REGEX = Regex("""^[\[\(（<＜]\s*(-?\d+)\s*[\]\)）>＞]\s*[-=＝：:]*\s*""")
    private val BAR_STAT_REGEX =
        Regex("""【\s*(体力|精气)\s*】[^()（）\n]*[\(（]\s*(\d+)\s*/\s*(\d+)\s*[\)）]""")
    private val HEART_RANK_REGEX = Regex("""❤\s*[:：]\s*([A-Za-z0-9+★☆\-]+)""")
    private val BLOCK_CHARS_REGEX = Regex("""[▅█▓▒░▆▇▄▃▂■□▪▫]+""")
    private val TOKEN_BRACKET_REGEX = Regex("""(\[[^\[\]]+\]|（[^（）]+）|【[^【】]+】)""")
    private val PAGE_INFO_REGEX = Regex("""PAGES\s*[（(]\s*(\d+)\s*/\s*(\d+)\s*[）)]""")
    private val REP_CARD_TAG_REGEX = Regex("""\[([^\[\]]+)\]""")

    private fun lineText(line: TurnDisplayLine): String {
        return line.entries.joinToString("") { e -> e.segments.joinToString("") { seg -> seg.text } }
    }

    fun parse(
        title: String,
        items: List<TurnButtonItem>,
        navItems: List<TurnButtonItem>,
        richContextLines: List<TurnDisplayLine>,
        rawTailLines: List<TurnDisplayLine>,
    ): OcgRichMenuModel? {
        val cleanItems = items.filterNot { isFontLoadFailureText(it.label) }
        val cleanNavItems = navItems.filterNot { isFontLoadFailureText(it.label) }
        val all = cleanItems + cleanNavItems
        if (all.isEmpty()) return null
        val codeSet = all.map { it.button.value.trim() }.toSet()
        val contextJoined =
            (richContextLines + rawTailLines.takeLast(30))
                .joinToString("\n") { lineText(it) }

        val toolHitCount = MONSTER_TOOL_CODES.count { it in codeSet }
        val hasPageMarkers = MONSTER_PAGE_CODES.any { it in codeSet }
        val hasConfirmMarkers = "1000" in codeSet || "2000" in codeSet
        val statLikeItems =
            cleanItems.count { btn ->
                val l = btn.label
                l.contains("【体力】") || l.contains("【精气】") ||
                    l.contains("呼び出し") || l.contains("未持有卡片")
            }
        val hasToolControls = toolHitCount >= 3
        val hasPagingControls = hasPageMarkers && hasConfirmMarkers
        val hasStatControls = statLikeItems >= 3
        val hasMonsterControls = hasToolControls || hasPagingControls || hasStatControls
        if (hasMonsterControls) {
            return buildMonsterListModel(all, contextJoined)
        }

        val hasDeckTabs =
            "6666" in codeSet && "6667" in codeSet &&
                all.any { it.button.value.trim() == "6666" && it.label.contains("卡组") }
        val hasSelectDeckPaging =
            ("8500" in codeSet || "8501" in codeSet) &&
                (contextJoined.contains("卡组选择") || all.any { it.label.contains("我的卡组") })
        if (hasDeckTabs || hasSelectDeckPaging) {
            return buildDeckListModel(title, all, contextJoined)
        }

        return null
    }

    private fun buildMonsterListModel(
        all: List<TurnButtonItem>,
        contextJoined: String,
    ): OcgRichMenuModel.MonsterList {
        val deckTabs = ArrayList<TurnButtonItem>()
        val filterTools = ArrayList<TurnButtonItem>()
        val pageButtons = ArrayList<TurnButtonItem>()
        val footerActions = ArrayList<TurnButtonItem>()
        val characters = ArrayList<OcgCharaCardEntry>()
        val seenCodes = HashSet<String>()

        @Suppress("LoopWithTooManyJumpStatements")
        for (btn in all) {
            val code = btn.button.value.trim()
            val isPaddingRow = code == "3000" && btn.label.trim().all { ch -> ch == '—' || ch == '―' || ch == '-' }
            if (isPaddingRow) continue
            if (!seenCodes.add("$code\u0000${btn.label.trim()}")) continue
            val num = code.toIntOrNull()
            when {
                code in DECK_TAB_CODES -> deckTabs += btn
                code in MONSTER_TOOL_CODES -> filterTools += btn
                code in MONSTER_PAGE_CODES -> pageButtons += btn
                code in setOf("1000", "2000", "9999") -> footerActions += btn
                num != null && (num == -1 || num in 0..999) -> characters += parseCharaCard(btn, code)
                else -> filterTools += btn
            }
        }

        val orderedPages =
            listOf("7776", "7775", "7778", "7777").mapNotNull { c ->
                pageButtons.firstOrNull { it.button.value.trim() == c }
            }
        val orderedFooter =
            listOf("2000", "1000", "9999").mapNotNull { c ->
                footerActions.firstOrNull { it.button.value.trim() == c }
            } + footerActions.filterNot { it.button.value.trim() in setOf("2000", "1000", "9999") }

        val headerTitle =
            when {
                deckTabs.isNotEmpty() -> "对战对手卡组"
                contextJoined.contains("怪兽召唤") -> "怪兽召唤 · 角色列表"
                contextJoined.contains("角　色　列　表") -> "角色列表"
                else -> "角色选择"
            }

        return OcgRichMenuModel.MonsterList(
            headerTitle = headerTitle,
            deckTabs = deckTabs,
            filterTools = filterTools,
            characters = characters,
            pageButtons = orderedPages,
            footerActions = orderedFooter,
        )
    }

    private fun parseCharaCard(
        btn: TurnButtonItem,
        code: String,
    ): OcgCharaCardEntry {
        var work = btn.label.trim()
        work = LEADING_INDEX_REGEX.replaceFirst(work, "").trim()

        var barKind: String? = null
        var barCur: Int? = null
        var barMax: Int? = null
        BAR_STAT_REGEX.find(work)?.let { m ->
            barKind = m.groupValues[1]
            barCur = m.groupValues[2].toIntOrNull()
            barMax = m.groupValues[3].toIntOrNull()
            work = work.removeRange(m.range).trim()
        }

        var affectionRank: String? = null
        HEART_RANK_REGEX.find(work)?.let { m ->
            affectionRank = m.groupValues[1]
            work = work.removeRange(m.range).trim()
        }

        work = BLOCK_CHARS_REGEX.replace(work, " ").trim()

        var statusBadge: String? = null
        val bracketMatches = TOKEN_BRACKET_REGEX.findAll(work).toList()
        if (bracketMatches.isNotEmpty()) {
            val last = bracketMatches.last()
            val inner = last.value.trim('[', ']', '（', '）', '【', '】').trim()
            val looksLikeStatus =
                inner.contains("呼び出し") || inner.contains("未持有") || inner.contains("打工") ||
                    inner.contains("选择") || inner.contains("情報") || inner.contains("价格") ||
                    inner.contains("购买") || inner.contains("恋慕") || inner.contains("卡片") ||
                    inner.contains("卡组") || inner.contains("貯蔵") || inner.contains("シフト") ||
                    inner.contains("招待") || inner.contains("？")
            if (looksLikeStatus || last.range.first > 0) {
                statusBadge = formatStatusBadge(inner)
                work = work.removeRange(last.range).trim()
            }
        }

        work = work.replace(Regex("""[\s\u3000]+"""), " ").trim(' ', '|', '｜', '┃', '▽', '―', '—')
        val displayName = work.ifEmpty { btn.label.trim().take(16) }
        val lookupName =
            EraSpriteStore.cleanCharacterName(displayName.trimEnd('…', '.'))
                .ifEmpty { displayName.trimEnd('…', '.') }

        val parsedColor = parseHexColor(btn.color)
        val hexUpper = btn.color?.trim()?.uppercase().orEmpty()
        val isFavorite = hexUpper.endsWith("D4AF37") || hexUpper.endsWith("FFD700")
        val isInHome =
            hexUpper.endsWith("90EE90") ||
                hexUpper.endsWith("00FF00") ||
                statusBadge == "已在场"
        val hasKojo = hexUpper.endsWith("66FFFF") || hexUpper.endsWith("51DCF8")
        val isUnowned =
            hexUpper.endsWith("404040") ||
                hexUpper.endsWith("777777") ||
                statusBadge == "未持有" ||
                statusBadge == "无号码" ||
                statusBadge == "未公开"

        return OcgCharaCardEntry(
            button = btn,
            code = code,
            displayName = displayName,
            lookupName = lookupName,
            barKind = barKind,
            barCur = barCur,
            barMax = barMax,
            affectionRank = affectionRank,
            statusBadge = statusBadge,
            isFavorite = isFavorite,
            isInHome = isInHome,
            hasKojo = hasKojo,
            isUnowned = isUnowned,
            accentColor = parsedColor,
        )
    }

    private fun formatStatusBadge(raw: String): String =
        when {
            raw.contains("呼び出し済み") -> "已在场"
            raw.contains("呼び出し可能") -> "可召唤"
            raw.contains("未持有卡片") -> "未持有"
            raw.contains("未持有电话") -> "无号码"
            raw.contains("正兼职打工") -> "打工中"
            raw.contains("选择可能") -> "可选"
            raw.contains("情報确认") -> "查看"
            raw.contains("？？") -> "未公开"
            raw.contains("自定义卡组") -> "自定义卡组"
            raw.startsWith("价格：") -> raw.removePrefix("价格：")
            else -> raw.take(12)
        }

    private fun buildDeckListModel(
        title: String,
        all: List<TurnButtonItem>,
        contextJoined: String,
    ): OcgRichMenuModel.DeckList {
        val modeTabs = ArrayList<TurnButtonItem>()
        val utilityTools = ArrayList<TurnButtonItem>()
        val pageButtons = ArrayList<TurnButtonItem>()
        val footerActions = ArrayList<TurnButtonItem>()
        val deckByCode = LinkedHashMap<String, OcgDeckCardEntry>()

        for (btn in all) {
            val code = btn.button.value.trim()
            val num = code.toIntOrNull()
            when {
                code in DECK_TAB_CODES -> {
                    if (modeTabs.none { it.button.value.trim() == code }) modeTabs += btn
                }
                code in setOf("8500", "8501", "7776", "7777") -> {
                    if (pageButtons.none { it.button.value.trim() == code }) pageButtons += btn
                }
                code in setOf("9985", "9986", "8600", "8888") -> {
                    if (utilityTools.none { it.button.value.trim() == code }) utilityTools += btn
                }
                code == "9999" -> {
                    if (footerActions.none { it.button.value.trim() == code }) footerActions += btn
                }
                num != null && num in 0..1999 -> {
                    val parsed = parseDeckCard(btn, code)
                    val prev = deckByCode[code]
                    if (prev == null) {
                        deckByCode[code] = parsed
                    } else if (parsed.isLastUsed && !prev.isLastUsed) {
                        deckByCode[code] = prev.copy(isLastUsed = true, accentColor = parsed.accentColor ?: prev.accentColor)
                    }
                }
                else -> footerActions += btn
            }
        }

        val sortedDecks =
            deckByCode.values.sortedWith(
                compareByDescending<OcgDeckCardEntry> { it.isLastUsed }
                    .thenBy { it.code.toIntOrNull() ?: 9999 },
            )
        val pageMatch = PAGE_INFO_REGEX.find(contextJoined)
        val pageText = pageMatch?.let { "第 ${it.groupValues[1]} / ${it.groupValues[2]} 页" }
        val isOpp = contextJoined.contains("对方卡组选择")

        return OcgRichMenuModel.DeckList(
            headerTitle = if (isOpp) "对方卡组选择" else title.takeIf { it.contains("卡组") } ?: "卡组选择",
            isOpponentDeck = isOpp,
            pageText = pageText,
            modeTabs = modeTabs,
            utilityTools = utilityTools,
            decks = sortedDecks,
            pageButtons = listOf("8500", "8501").mapNotNull { c -> pageButtons.firstOrNull { it.button.value.trim() == c } },
            footerActions = footerActions,
        )
    }

    private fun parseDeckCard(
        btn: TurnButtonItem,
        code: String,
    ): OcgDeckCardEntry {
        var work = btn.label.trim()
        val parsedColor = parseHexColor(btn.color)
        val hexUpper = btn.color?.trim()?.uppercase().orEmpty()
        val isLastUsed = work.contains("[★]") || hexUpper.endsWith("D4AF37")
        val isUnusable = work.contains("决斗使用不可") || hexUpper.endsWith("404040")

        work = work.replace("[★]", "").trim()
        work = LEADING_INDEX_REGEX.replaceFirst(work, "").trim()

        val repCards = ArrayList<String>(3)
        var subtitle: String? = null
        val deckName: String
        when {
            work.contains("[ 代表卡片 ]") -> {
                val left = work.substringBefore("[ 代表卡片 ]").trim()
                val right = work.substringAfter("[ 代表卡片 ]").trim()
                deckName = left.trim('【', '】', ' ', '-', '　')
                REP_CARD_TAG_REGEX.findAll(right).forEach { m ->
                    val name = m.groupValues[1].trim()
                    if (name.isNotEmpty() && repCards.size < 3) repCards += name
                }
            }
            work.contains("[决斗使用不可]") -> {
                deckName = work.substringBefore("[决斗使用不可]").trim('【', '】', ' ', '-', '　')
                subtitle = "卡片不足 · 不可使用"
            }
            work.contains("】-") -> {
                deckName = work.substringBefore("】-").trim('【', '】', ' ', '-', '　')
                subtitle = work.substringAfter("】-").trim('-', ' ')
            }
            else -> {
                deckName = work.trim('【', '】', ' ', '-', '　')
            }
        }

        return OcgDeckCardEntry(
            button = btn,
            code = code,
            deckName = deckName.ifEmpty { "卡组 #$code" },
            subtitle = subtitle?.takeIf { it.isNotBlank() },
            repCards = repCards,
            isLastUsed = isLastUsed,
            isUnusable = isUnusable,
            accentColor = parsedColor,
        )
    }
}

internal fun parseOcgRichMenu(
    title: String,
    items: List<TurnButtonItem>,
    navItems: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    rawTailLines: List<TurnDisplayLine>,
): OcgRichMenuModel? = OcgRichMenuParser.parse(title, items, navItems, richContextLines, rawTailLines)

// =========================================================================
// 角色编号异步查表缓存（不阻塞主线程，支持滚 60+ 角色零卡顿）
// =========================================================================
private val charaNameIdCache = ConcurrentHashMap<String, Int>()

@Composable
private fun rememberResolvedOcgCharaNo(
    gameDir: String?,
    lookupName: String,
): State<Int> {
    val context = LocalContext.current
    val key = "${gameDir.orEmpty()}|$lookupName"
    val state =
        remember(key) {
            mutableIntStateOf(charaNameIdCache[key] ?: 0)
        }
    LaunchedEffect(key) {
        if (lookupName.isBlank() || state.intValue != 0) return@LaunchedEffect
        val resolved =
            withContext(Dispatchers.IO) {
                resolveCharaNoIo(context, gameDir, lookupName)
            }
        charaNameIdCache[key] = resolved
        state.intValue = resolved
    }
    return state
}

private fun resolveCharaNoIo(
    context: Context,
    gameDir: String?,
    name: String,
): Int {
    if (name.isBlank()) return -1
    if (!gameDir.isNullOrBlank()) {
        EraCharaTable.idForExact(gameDir, name)?.let { if (it > 0) return it }
    }
    EraCardImageSource.characterIdByName(context, name)?.let { if (it > 0) return it }
    return -1
}

// =========================================================================
// 主渲染入口：嵌入 EraAdaptiveMenuSheet 弹窗主体
// =========================================================================
@Composable
internal fun EraOcgRichMenuBody(
    model: OcgRichMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (model) {
        is OcgRichMenuModel.MonsterList ->
            OcgMonsterListGridBody(
                model = model,
                gameDir = gameDir,
                isLandscape = isLandscape,
                onPick = onPick,
                modifier = modifier,
            )
        is OcgRichMenuModel.DeckList ->
            OcgDeckListGridBody(
                model = model,
                gameDir = gameDir,
                isLandscape = isLandscape,
                onPick = onPick,
                modifier = modifier,
            )
    }
}

@Composable
private fun OcgMonsterListGridBody(
    model: OcgRichMenuModel.MonsterList,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentPick by rememberUpdatedState(onPick)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (model.deckTabs.isNotEmpty()) {
            OcgHorizontalChipRow(
                buttons = model.deckTabs,
                formatLabel = { it.label.trim('[', ']', ' ') },
                onPick = { currentPick(it) },
            )
        }

        if (model.filterTools.isNotEmpty()) {
            OcgHorizontalChipRow(
                buttons = model.filterTools,
                formatLabel = ::formatMonsterToolChipLabel,
                onPick = { currentPick(it) },
            )
        }

        if (model.characters.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x660B0714)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "当前筛选条件下没有符合的角色（可点击上方「重置筛选」或「含未持有」）",
                    color = Color(0xFF9890A8),
                    fontSize = 11.5.sp,
                )
            }
        } else {
            val cols = if (isLandscape) 3 else 2
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                itemsIndexed(
                    model.characters,
                    key = { idx, c -> "mc_${idx}_${c.code}_${c.displayName}" },
                ) { _, entry ->
                    OcgCharaGridCard(
                        entry = entry,
                        gameDir = gameDir,
                        onClick = { currentPick(entry.button) },
                    )
                }
            }
        }

        if (model.pageButtons.isNotEmpty() || model.footerActions.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.pageButtons.forEach { pg ->
                    val pgCode = pg.button.value.trim()
                    val pgLabel =
                        when (pgCode) {
                            "7776" -> "⏮ 上2页"
                            "7775" -> "◀ 上页"
                            "7778" -> "下页 ▶"
                            "7777" -> "下2页 ⏭"
                            else -> pg.label
                        }
                    val dim = isDimColor(parseHexColor(pg.color))
                    OcgFooterButton(
                        label = pgLabel,
                        accent = if (dim) Color(0xFF6B647A) else Color(0xFF5CE1E6),
                        dim = dim,
                        modifier = Modifier.weight(0.85f),
                        onClick = { currentPick(pg) },
                    )
                }
                model.footerActions.forEach { act ->
                    val actCode = act.button.value.trim()
                    val isBack = actCode == "1000" || actCode == "9999"
                    val label =
                        when (actCode) {
                            "1000", "9999" -> "↩ 返回"
                            "2000" -> "↻ 更新"
                            else -> act.label.trim()
                        }
                    OcgFooterButton(
                        label = label,
                        accent = if (isBack) Color(0xFFFF9DBB) else Color(0xFFD9B664),
                        dim = false,
                        modifier = Modifier.weight(if (isBack) 1.1f else 0.9f),
                        onClick = { currentPick(act) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OcgCharaGridCard(
    entry: OcgCharaCardEntry,
    gameDir: String?,
    onClick: () -> Unit,
) {
    val charaNo by rememberResolvedOcgCharaNo(gameDir = gameDir, lookupName = entry.lookupName)
    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (charaNo > 0) charaNo else 0,
        altArt = 0,
        maxDim = 256,
    )

    val borderCol =
        when {
            entry.isFavorite -> Color(0xFFD4AF37)
            entry.isInHome -> Color(0xFF34D399)
            entry.hasKojo -> Color(0xFF5CE1E6).copy(alpha = 0.72f)
            entry.isUnowned -> Color(0x339890A8)
            else -> Color(0x55D9B664)
        }
    val bgCol =
        when {
            entry.isFavorite -> Color(0xE02A2116)
            entry.isInHome -> Color(0xDF132924)
            entry.isUnowned -> Color(0x99141020)
            else -> Color(0xDF1E1833)
        }
    val nameCol =
        when {
            entry.isFavorite -> Color(0xFFFEF08A)
            entry.isInHome -> Color(0xFF86EFAC)
            entry.hasKojo -> Color(0xFF8BE9FD)
            entry.isUnowned -> Color(0xFF9A92AA)
            else -> Color(0xFFF5F2FA)
        }

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(62.dp)
                .alpha(if (entry.isUnowned) 0.72f else 1f)
                .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = bgCol,
        border = BorderStroke(if (entry.isFavorite || entry.isInHome) 1.dp else 0.7.dp, borderCol),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0xFF100C1C))
                        .border(0.85.dp, borderCol.copy(alpha = 0.85f), RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = entry.displayName,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        filterQuality = FilterQuality.High,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = entry.displayName.take(1),
                        color = nameCol.copy(alpha = 0.7f),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (entry.isFavorite) {
                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.TopStart)
                                .background(Color(0xCC2A1B04), RoundedCornerShape(bottomEnd = 4.dp))
                                .padding(horizontal = 2.5.dp),
                    ) {
                        Text("★", color = Color(0xFFFACC15), fontSize = 8.sp, fontWeight = FontWeight.Black)
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = entry.displayName,
                        color = nameCol,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "#${entry.code}",
                        color = Color(0x88D9B664),
                        fontSize = 8.5.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }

                if (entry.barCur != null && entry.barMax != null && entry.barMax > 0) {
                    val ratio = (entry.barCur.toFloat() / entry.barMax.toFloat()).coerceIn(0f, 1f)
                    val isEnergy = entry.barKind == "精气"
                    val barColors =
                        if (isEnergy) {
                            listOf(Color(0xFF10B981), Color(0xFF6EE7B7))
                        } else {
                            listOf(Color(0xFFE11D48), Color(0xFFFB7185))
                        }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = entry.barKind ?: "体力",
                                color = if (isEnergy) Color(0xFF6EE7B7) else Color(0xFFFDA4AF),
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "${entry.barCur}/${entry.barMax}",
                                color = Color(0xFFD6CFE4),
                                fontSize = 8.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color(0x33FFFFFF)),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .fillMaxWidth(ratio.coerceAtLeast(0.03f))
                                        .fillMaxHeight()
                                        .background(Brush.horizontalGradient(barColors)),
                            )
                        }
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        entry.affectionRank?.let { rank ->
                            OcgTinyBadge(
                                text = "❤ $rank",
                                bg = Color(0x38F472B6),
                                fg = Color(0xFFF9A8D4),
                            )
                        }
                        entry.statusBadge?.let { st ->
                            val (bg, fg) =
                                when (st) {
                                    "已在场" -> Color(0x3834D399) to Color(0xFF6EE7B7)
                                    "可召唤", "可选" -> Color(0x3338BDF8) to Color(0xFF7DD3FC)
                                    "未持有", "无号码", "未公开" -> Color(0x289890A8) to Color(0xFF9890A8)
                                    else -> Color(0x33D9B664) to Color(0xFFFEF08A)
                                }
                            OcgTinyBadge(text = st, bg = bg, fg = fg)
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// 选卡组网格视图（@DECK_LIST / @SELECTDECK）
// =========================================================================
@Composable
private fun OcgDeckListGridBody(
    model: OcgRichMenuModel.DeckList,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentPick by rememberUpdatedState(onPick)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (model.modeTabs.isNotEmpty() || model.pageText != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (model.modeTabs.isNotEmpty()) {
                    Box(modifier = Modifier.weight(1f)) {
                        OcgHorizontalChipRow(
                            buttons = model.modeTabs,
                            formatLabel = { it.label.trim('[', ']', ' ') },
                            onPick = { currentPick(it) },
                        )
                    }
                }
                model.pageText?.let { pg ->
                    Text(
                        text = pg,
                        color = Color(0xFFD9B664),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }

        if (model.utilityTools.isNotEmpty()) {
            OcgHorizontalChipRow(
                buttons = model.utilityTools,
                formatLabel = { btn ->
                    when (btn.button.value.trim()) {
                        "9985" -> "🔍 搜索: ${btn.label.trim('【', '】', ' ').ifBlank { "关键词" }}"
                        "9986" -> "✕ 清除搜索"
                        "8600" -> "🎲 随机卡组"
                        "8888" -> "↩ 重选己方卡组"
                        else -> btn.label.trim()
                    }
                },
                onPick = { currentPick(it) },
            )
        }

        val hasRepCards = model.decks.any { it.repCards.isNotEmpty() }
        val cols =
            when {
                !isLandscape -> if (hasRepCards) 1 else 2
                hasRepCards -> 2
                else -> 3
            }

        LazyVerticalGrid(
            columns = GridCells.Fixed(cols),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            itemsIndexed(
                model.decks,
                key = { idx, d -> "dk_${idx}_${d.code}_${d.deckName}" },
            ) { _, deck ->
                OcgDeckGridCard(
                    entry = deck,
                    gameDir = gameDir,
                    isOpponent = model.isOpponentDeck,
                    onClick = { currentPick(deck.button) },
                )
            }
        }

        if (model.pageButtons.isNotEmpty() || model.footerActions.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.pageButtons.forEach { pg ->
                    val dim = isDimColor(parseHexColor(pg.color))
                    val label =
                        when (pg.button.value.trim()) {
                            "8500" -> "◀ 上一页"
                            "8501" -> "下一页 ▶"
                            else -> pg.label.trim()
                        }
                    OcgFooterButton(
                        label = label,
                        accent = if (dim) Color(0xFF6B647A) else Color(0xFF5CE1E6),
                        dim = dim,
                        modifier = Modifier.weight(1f),
                        onClick = { currentPick(pg) },
                    )
                }
                model.footerActions.forEach { act ->
                    val isBack = act.button.value.trim() == "9999"
                    OcgFooterButton(
                        label = if (isBack) "↩ 返回" else act.label.trim(),
                        accent = if (isBack) Color(0xFFFF9DBB) else Color(0xFFD9B664),
                        dim = false,
                        modifier = Modifier.weight(if (isBack) 1.2f else 1f),
                        onClick = { currentPick(act) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OcgDeckGridCard(
    entry: OcgDeckCardEntry,
    gameDir: String?,
    isOpponent: Boolean,
    onClick: () -> Unit,
) {
    val coverLookup =
        remember(entry.repCards, entry.deckName) {
            entry.repCards.firstOrNull()?.let { EraSpriteStore.cleanCharacterName(it) }
                ?: EraSpriteStore.cleanCharacterName(entry.deckName)
        }
    val coverId by rememberResolvedOcgCharaNo(gameDir = gameDir, lookupName = coverLookup)
    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (coverId > 0) coverId else 0,
        altArt = 0,
        maxDim = 256,
    )

    val teamAccent = if (isOpponent) Color(0xFFFB7185) else Color(0xFF38BDF8)
    val borderCol =
        when {
            entry.isLastUsed -> Color(0xFFFACC15)
            entry.isUnusable -> Color(0x339890A8)
            else -> teamAccent.copy(alpha = 0.62f)
        }
    val bgCol =
        when {
            entry.isLastUsed -> Color(0xE62B2214)
            entry.isUnusable -> Color(0x99141020)
            else -> Color(0xDF1B1630)
        }

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (entry.repCards.isNotEmpty()) 64.dp else 46.dp)
                .alpha(if (entry.isUnusable) 0.65f else 1f)
                .clickable(onClick = onClick),
        shape = RoundedCornerShape(10.dp),
        color = bgCol,
        border = BorderStroke(if (entry.isLastUsed) 1.2.dp else 0.75.dp, borderCol),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (bmp != null || entry.repCards.isNotEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFF100C1E))
                            .border(0.8.dp, borderCol.copy(alpha = 0.8f), RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = entry.deckName,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            filterQuality = FilterQuality.High,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        MdCardBackCanvas(accentColor = borderCol, modifier = Modifier.fillMaxSize())
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (entry.isLastUsed) {
                            OcgTinyBadge("★ 常用", Color(0x40FACC15), Color(0xFFFEF08A))
                        }
                        Text(
                            text = entry.deckName,
                            color = if (entry.isLastUsed) Color(0xFFFEF08A) else Color(0xFFF5F2FA),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "#${entry.code}",
                        color = Color(0x88D9B664),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }

                if (entry.repCards.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        entry.repCards.forEach { rep ->
                            OcgTinyBadge(
                                text = rep.take(9),
                                bg = Color(0x2838BDF8),
                                fg = Color(0xFFBAE6FD),
                            )
                        }
                    }
                } else if (!entry.subtitle.isNullOrBlank()) {
                    Text(
                        text = entry.subtitle,
                        color = Color(0xFF9890A8),
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// =========================================================================
// 公共紧凑控件
// =========================================================================
@Composable
private fun OcgHorizontalChipRow(
    buttons: List<TurnButtonItem>,
    formatLabel: (TurnButtonItem) -> String,
    onPick: (TurnButtonItem) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        buttons.forEach { btn ->
            val parsed = parseHexColor(btn.color)
            val active = parsed != null && !isDimColor(parsed) && !isPlainWhite(parsed)
            val accent = if (active) parsed!! else Color(0xFFD6CFE4)
            Surface(
                modifier = Modifier.height(27.dp).clickable { onPick(btn) },
                shape = RoundedCornerShape(7.dp),
                color = if (active) accent.copy(alpha = 0.22f) else Color(0xCC211B36),
                border = BorderStroke(0.75.dp, if (active) accent.copy(alpha = 0.85f) else Color(0x40D9B664)),
            ) {
                Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = formatLabel(btn),
                        color = accent,
                        fontSize = 10.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun OcgTinyBadge(
    text: String,
    bg: Color,
    fg: Color,
) {
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(bg)
                .padding(horizontal = 5.dp, vertical = 1.5.dp),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OcgFooterButton(
    label: String,
    accent: Color,
    dim: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier.height(32.dp).alpha(if (dim) 0.5f else 1f).clickable(onClick = onClick),
        shape = RoundedCornerShape(9.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(0.75.dp, accent.copy(alpha = 0.65f)),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(
                text = label,
                color = accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatMonsterToolChipLabel(btn: TurnButtonItem): String {
    val clean = btn.label.trim(' ', '　', '[', ']', '【', '】', '▷').replace(Regex("""[\s\u3000]+"""), "")
    return when (btn.button.value.trim()) {
        "9985" -> "🔍 ${clean.ifEmpty { "搜索" }}"
        "9986" -> "✕ 重置"
        "9990" -> if (clean.contains("□")) "👁 含未持有" else "👁 仅已持有"
        "9980" -> if (clean.contains("所有")) "👁 全部角色" else "👁 已公开卡组"
        "9971" -> "📊 $clean"
        "9970" -> "🏷 $clean"
        else -> clean.ifEmpty { btn.label.trim() }
    }
}

private fun isDimColor(color: Color?): Boolean {
    if (color == null) return false
    val lum = 0.299f * color.red + 0.587f * color.green + 0.114f * color.blue
    return lum < 0.45f
}

private fun isPlainWhite(color: Color): Boolean =
    color.red > 0.72f && color.green > 0.72f && color.blue > 0.72f &&
        kotlin.math.abs(color.red - color.green) < 0.08f &&
        kotlin.math.abs(color.green - color.blue) < 0.08f
