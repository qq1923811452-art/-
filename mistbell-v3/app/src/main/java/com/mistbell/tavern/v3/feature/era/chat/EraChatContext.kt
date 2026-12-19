@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.chat

import android.content.Context
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.feature.character.CharacterCardLibraryStore
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.cleanStoryLines
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.memory.EraAuthoritativeFact
import com.mistbell.tavern.v3.feature.era.memory.EraAuthoritativeMemory
import com.mistbell.tavern.v3.feature.era.memory.EraSaveBranch
import com.mistbell.tavern.v3.feature.era.ui.EraCharaTable
import com.mistbell.tavern.v3.feature.era.ui.EraFavorTier
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.isJunkCommand
import com.mistbell.tavern.v3.feature.era.ui.isPageTab
import com.mistbell.tavern.v3.feature.era.ui.isSameCharacterName
import com.mistbell.tavern.v3.feature.era.ui.isStateToggle
import com.mistbell.tavern.v3.feature.era.ui.parseEraFavorTier
import java.io.File

internal data class EraRoomMember(
    val id: String,
    val name: String,
    val charaNo: Int?,
    val isPrimary: Boolean,
    val isCompanion: Boolean,
    val favorTier: EraFavorTier,
    val brief: String,
    val matchedCard: CharacterCard? = null,
)

internal data class EraChatContext(
    val gameKey: String,
    val gameDir: String?,
    val branch: EraSaveBranch,
    val screenKind: EraScreenKind,
    val intimate: Boolean,
    val place: String?,
    val date: String?,
    val clock: String?,
    val period: String?,
    val weather: String?,
    val members: List<EraRoomMember>,
    val authoritativeFacts: List<EraAuthoritativeFact>,
    val recentPlayerActions: List<String>,
    val lastCommandId: Int?,
    val recentEngineLines: List<String>,
    val availableActionLabels: List<String>,
)

/**
 * 构建 Era 实时场景上下文：
 * - 彻底清洗引擎台词中的 PALAM 进度条、着装重复头、立绘设置行与 `[300]` 菜单按钮；
 * - 注入玩家近期在舞台上亲手点击的指令与触碰动作（`EraPlayerActionLog`）；
 * - 组建在场角色名册并自动匹配酒馆角色卡。
 */
internal class EraChatContextBuilder(
    context: Context,
) {
    private val appContext = context.applicationContext

    @Volatile
    private var cachedCards: List<CharacterCard> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    fun build(
        gameKey: String,
        gameDir: String?,
        branch: EraSaveBranch,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
    ): EraChatContext {
        val libraryCards = loadLibraryCardsCached()
        val members = buildRoomMembers(gameDir, hud, intimate, summonedCards, libraryCards)
        val presentNames = members.map { it.name }
        val authoritativeFacts =
            EraAuthoritativeMemory.buildFromHud(
                hud = hud,
                effectivePlace = effectivePlace,
                intimate = intimate,
                presentNames = presentNames,
            )

        val recentStory = extractCleanNarrativeLines(lines)
        val recentActions = EraPlayerActionLog.recent(RECENT_PLAYER_ACTION_LIMIT)
        val presentNamesLower = presentNames.map { it.lowercase() }.toSet()

        val actionLabels =
            availableButtons
                .mapNotNull { item -> cleanActionForPrompt(item, presentNamesLower) }
                .distinct()
                .take(MAX_PROMPT_ACTIONS)

        return EraChatContext(
            gameKey = gameKey,
            gameDir = gameDir,
            branch = branch,
            screenKind = screenKind,
            intimate = intimate,
            place = effectivePlace?.takeIf(String::isNotBlank) ?: hud?.place,
            date = hud?.date,
            clock = hud?.clock,
            period = hud?.period,
            weather = hud?.weather,
            members = members,
            authoritativeFacts = authoritativeFacts,
            recentPlayerActions = recentActions,
            lastCommandId = EraPlayerActionLog.lastCommandId,
            recentEngineLines = recentStory,
            availableActionLabels = actionLabels,
        )
    }

    private fun buildRoomMembers(
        gameDir: String?,
        hud: EraHud?,
        intimate: Boolean,
        summonedCards: List<CustomCharaCard>,
        libraryCards: List<CharacterCard>,
    ): List<EraRoomMember> {
        val result = ArrayList<EraRoomMember>(8)
        val target = hud?.target
        val targetClean = EraSpriteStore.cleanCharacterName(target?.name)

        fun addMember(
            rawName: String?,
            charaNoHint: Int?,
            isPrimary: Boolean,
            isCompanion: Boolean,
            favorRaw: String?,
            extraBrief: String,
        ) {
            val clean = EraSpriteStore.cleanCharacterName(rawName)
            if (clean.isEmpty()) return
            val existingIdx = result.indexOfFirst { isSameCharacterName(it.name, clean) }
            val resolvedNo = charaNoHint ?: EraCharaTable.idFor(gameDir, clean)
            val card = findMatchingCard(clean, libraryCards)
            val tier = parseEraFavorTier(favorRaw, intimate)
            val stableId =
                when {
                    resolvedNo != null && resolvedNo > 0 -> "chara:$resolvedNo"
                    else -> "name:$clean"
                }
            if (existingIdx >= 0) {
                val old = result[existingIdx]
                val betterName = if (clean.length > old.name.length) clean else old.name
                val mergedBrief =
                    if (old.isPrimary && extraBrief.startsWith("同室在场")) {
                        old.brief
                    } else {
                        listOf(old.brief, extraBrief)
                            .filter(String::isNotBlank)
                            .distinct()
                            .joinToString("；")
                    }
                result[existingIdx] =
                    old.copy(
                        name = betterName,
                        charaNo = old.charaNo ?: resolvedNo,
                        isPrimary = old.isPrimary || isPrimary,
                        isCompanion = old.isCompanion || isCompanion,
                        favorTier = if (tier.ordinal > old.favorTier.ordinal) tier else old.favorTier,
                        brief = mergedBrief,
                        matchedCard = old.matchedCard ?: card,
                    )
                return
            }
            result +=
                EraRoomMember(
                    id = stableId,
                    name = clean,
                    charaNo = resolvedNo,
                    isPrimary = isPrimary,
                    isCompanion = isCompanion,
                    favorTier = tier,
                    brief = extraBrief,
                    matchedCard = card,
                )
        }

        if (target != null && targetClean.isNotEmpty()) {
            val isTargetCompanion =
                hud.companions.any { isSameCharacterName(targetClean, it.name) }
            val briefParts =
                buildList {
                    if (isTargetCompanion) add("同行中")
                    target.favor?.let { add("好感$it") }
                    target.trust?.let { add("信赖$it") }
                    target.desire?.let { add("欲求$it%") }
                    val clothes = listOfNotNull(target.clothesTop, target.clothesBottom).joinToString("/")
                    if (clothes.isNotBlank()) add("着装:$clothes")
                    target.work?.takeIf(String::isNotBlank)?.let { add("日程:$it") }
                }
            addMember(
                rawName = target.name,
                charaNoHint = null,
                isPrimary = true,
                isCompanion = isTargetCompanion,
                favorRaw = target.favor,
                extraBrief = briefParts.joinToString("，"),
            )
        }

        hud?.characters.orEmpty().forEach { ch ->
            val brief =
                listOfNotNull(
                    if (ch.isCompanion) "同行中" else "同室在场",
                    ch.favor?.let { "好感$it" },
                ).joinToString("，")
            addMember(
                rawName = ch.name,
                charaNoHint = null,
                isPrimary = result.isEmpty(),
                isCompanion = ch.isCompanion,
                favorRaw = ch.favor,
                extraBrief = brief,
            )
        }

        summonedCards
            .filter { it.summoned && it.accompanyInRoom }
            .forEach { card ->
                val brief =
                    listOfNotNull(
                        "自建召唤角色",
                        card.title.takeIf(String::isNotBlank),
                        "好感${card.save.favor}",
                    ).joinToString("，")
                addMember(
                    rawName = card.name,
                    charaNoHint = card.charaNo,
                    isPrimary = result.isEmpty(),
                    isCompanion = true,
                    favorRaw = card.save.favor.toString(),
                    extraBrief = brief,
                )
            }

        return result.take(MAX_GROUP_MEMBERS)
    }

    @Suppress("LoopWithTooManyJumpStatements")
    internal fun extractCleanNarrativeLines(lines: List<TurnDisplayLine>): List<String> {
        val out = ArrayList<String>(RECENT_ENGINE_LINE_LIMIT)
        for (line in cleanStoryLines(lines).asReversed()) {
            val text =
                line.entries
                    .joinToString("") { entry -> entry.segments.joinToString("") { seg -> seg.text } }
                    .trim()
            if (text.isEmpty() || text.startsWith("@MBMAP|") || text.startsWith("@DUEL|")) continue

            val hasSpeechQuotes =
                (text.contains("「") && text.contains("」")) ||
                    (text.contains("『") && text.contains("』")) ||
                    (text.contains("“") && text.contains("”"))
            val hasButton = line.entries.any { it.button != null }
            if (hasButton && !hasSpeechQuotes) continue
            if (!hasSpeechQuotes && isUiNoiseLineForPrompt(text)) continue
            if (out.lastOrNull() == text) continue

            out += text
            if (out.size >= RECENT_ENGINE_LINE_LIMIT) break
        }
        return out.asReversed()
    }

    private fun isUiNoiseLineForPrompt(text: String): Boolean {
        if (BRACKET_ID_MENU_REGEX.containsMatchIn(text)) return true
        if (PALAM_GAUGE_REGEX.containsMatchIn(text)) return true
        if (PALAM_CALC_LINE_REGEX.containsMatchIn(text)) return true
        if (CLOTHES_HEADER_REGEX.containsMatchIn(text)) return true
        if (UI_CONFIG_NOISE_WORDS.any { text.contains(it, ignoreCase = true) }) return true
        val bracketCount = text.count { it == '[' || it == '［' }
        if (bracketCount >= 2 && text.length <= 42) return true
        return false
    }

    private fun cleanActionForPrompt(
        item: TurnButtonItem,
        presentNamesLower: Set<String>,
    ): String? {
        val id = item.button.value.trim().toIntOrNull()
        val isSystemButtonRange =
            id != null && (id in SYSTEM_BUTTON_RANGES_A || id in SYSTEM_BUTTON_RANGES_B || id >= SYSTEM_BUTTON_MIN)
        if (isSystemButtonRange) return null
        val raw = item.label.trim()
        if (raw.isEmpty() || raw.startsWith("@MBMAP|") || raw.startsWith("@DUEL|")) return null
        if (isJunkCommand(raw) || isPageTab(raw) || isStateToggle(raw)) return null
        if (raw.any { it in "＜＞<>«»《》‹›" }) return null

        val clean =
            raw.removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removePrefix("[+]")
                .removePrefix("[-]")
                .replace("（子选单）", "")
                .replace("(子选单)", "")
                .trim()
        if (clean.length < 2) return null
        if (clean.lowercase() in presentNamesLower) return null
        if (PROMPT_SYSTEM_ACTION_WORDS.any { clean.contains(it, ignoreCase = true) }) return null
        return clean
    }

    private fun loadLibraryCardsCached(): List<CharacterCard> {
        val now = System.currentTimeMillis()
        if (now - cachedAtMs < CARD_CACHE_TTL_MS && cachedCards.isNotEmpty()) {
            return cachedCards
        }
        val candidates =
            listOf(
                File(appContext.filesDir, "characters"),
                File(appContext.filesDir, "character-cards"),
                File(appContext.filesDir, "character_cards"),
            )
        val loaded =
            candidates
                .filter(File::isDirectory)
                .flatMap { dir ->
                    runCatching { CharacterCardLibraryStore(dir).list().map { it.card } }
                        .getOrDefault(emptyList())
                }
                .distinctBy { it.name.trim().lowercase() }
        cachedCards = loaded
        cachedAtMs = now
        return loaded
    }

    private fun findMatchingCard(
        cleanName: String,
        cards: List<CharacterCard>,
    ): CharacterCard? {
        if (cards.isEmpty()) return null
        val normTarget = normalizeForCardMatch(cleanName)
        if (normTarget.length < 2) return null
        return cards.firstOrNull { normalizeForCardMatch(it.name) == normTarget }
            ?: cards.firstOrNull { card ->
                val normCard = normalizeForCardMatch(card.name)
                normCard.length >= 2 && (normCard.contains(normTarget) || normTarget.contains(normCard))
            }
    }

    private fun normalizeForCardMatch(raw: String): String =
        raw.trim()
            .replace(" ", "")
            .replace("\u3000", "")
            .replace("·", "")
            .replace("・", "")
            .lowercase()

    private companion object {
        const val RECENT_ENGINE_LINE_LIMIT = 14
        const val RECENT_PLAYER_ACTION_LIMIT = 6
        const val MAX_PROMPT_ACTIONS = 20
        const val MAX_GROUP_MEMBERS = 8
        const val CARD_CACHE_TTL_MS = 30_000L
        val SYSTEM_BUTTON_RANGES_A = 1000..1999
        val SYSTEM_BUTTON_RANGES_B = 4000..4999
        const val SYSTEM_BUTTON_MIN = 10000

        val BRACKET_ID_MENU_REGEX = Regex("""[\[［]\s*-?\d{1,5}\s*[\]］]""")
        val PALAM_GAUGE_REGEX = Regex("""(?:Lv\s*\d+|[\u2580-\u259F■□▬▭▰▱]{2,})""")
        val CLOTHES_HEADER_REGEX = Regex("""^【(?:上半身|下半身|内衣|衣装|穿戴|能力|素质|经验)】""")
        val PALAM_CALC_LINE_REGEX = Regex("""\d+\s+[+\-＋－]\s+\d+\s*=\s*\d+""")
        val UI_CONFIG_NOISE_WORDS =
            listOf(
                "立绘种类", "表示位置", "边框显示", "巨乳差分", "通用拟声词", "XRAY", "差分[",
                "工作情报", "工作地点", "现在位置", "現在位置", "清洁度", "清潔度", "TSP",
                "时间停止可", "催眠发动可", "使用魔法", "即时存档", "快速读档", "能力显示",
                "少女折寿中", "是否要读取", "读取该存档", "剧本选择", "剧本运作", "CFLAG",
                "角色数量", "受影响的角色", "无剧本角色", "今日运势", "携行中", "<幸运>",
                "读取存档", "保存存档", "存档位置", "读档位置",
                "少女移动中", "无法停止时间", "后宫别墅",
            )
        val PROMPT_SYSTEM_ACTION_WORDS =
            listOf(
                "能力显示", "道具确认", "污渍显示", "变更对象", "测定仪", "查看相册", "摄像",
                "日历", "自动时停移动", "幻想乡之主", "一键扫除", "时间停止可", "催眠发动可",
                "使用魔法", "即时存档", "快速读档", "CONFIG", "SETTING", "踏上归途",
                "显示动画", "通常", "ＳＭ",
            )
    }
}
