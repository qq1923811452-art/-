@file:Suppress(
    "MagicNumber",
    "TooManyFunctions",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.runtime.getValue
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

internal val DATE_SEASON_MONTH =
    Regex("""([春夏秋冬])(?:之?月)\s*(?:第\s*)?(\d{1,2})\s*[日天](?:[(（]([日一二三四五六火水木金土月])[)）])?""")
internal val DATE_MONTH_DAY =
    Regex("""(\d{1,2})\s*月\s*(\d{1,2})\s*日(?:[(（]([日一二三四五六火水木金土])[)）])?""")
internal val DATE_FULL = Regex("""(\d{1,4})\s*年\s*(\d{1,2})\s*月\s*(\d{1,2})\s*日""")
internal val CLOCK_JP = Regex("""(\d{1,2})\s*[时時点]\s*(\d{1,2})\s*分""")
internal val CLOCK_COLON = Regex("""(?:^|\s)(\d{1,2}):(\d{2})(?:\s|$)""")
internal val SAVE_TIMESTAMP = Regex("""\d{4}[/年]\d{1,2}[/月]\d{1,2}""")
internal val PERIOD =
    Regex(
        """(清晨|早上|上午|中午|下午|傍晚|晚上|深夜|夜晚|凌晨|黎明|未明|丑时|寅时|卯时|辰时|""" +
            """巳时|午时|未时|申时|酉时|戌时|亥时|子时)""",
    )
internal val WEATHER =
    Regex("""(晴转多云|多云转晴|小雨|中雨|大雨|暴雨|雷雨|阵雨|阴天|多云|晴朗|晴天|小雪|大雪|雾|雪|晴)""")
internal val TEMPERATURE = Regex("""气温\s*(-?\d+(?:\.\d+)?)\s*℃""")
internal val STAMINA_FRACTION =
    Regex("""(?:体力|體力|体|體)\s*[（(]?\s*([\d,]+)\s*/\s*([\d,]+)""")
internal val STAMINA_COMPACT =
    Regex("""(?:体力|體力|体|體)\s*[（(]\s*([\d,.]+)\s*([kK万]?)\s*[)）]""")
internal val MANA = Regex("""法力\s*[（(]\s*([\d,]+)\s*/\s*([\d,]+)""")

internal val FLAG_BLOCK = Regex("""<([^<>]{1,40})>""")
internal val NEGATIVE_FLAGS =
    listOf("饥饿", "要睡眠", "睡眠不足", "发情", "疲劳", "口渴", "生病", "受伤", "月经", "醉酒")
internal val SELF_BODY = Regex("""体\s*[（(]\s*([\d,.]+\s*[kK万]?)""")
internal val SELF_QI = Regex("""气\s*[（(]\s*([\d,.]+\s*[kK万]?)""")
internal val SELF_MANA = Regex("""法\s*[（(]\s*([\d,.]+\s*[kK万]?)""")
internal val SELF_SPIRIT = Regex("""精\s*[（(]\s*([\d,.]+\s*[kK万]?)""")
internal val SELF_TSP = Regex("""TSP\s*([\d,]+)\s*/\s*([\d,]+)""")

internal val FAVOR =
    Regex("""好感度[:：]?\s*([A-Za-z]{1,2})?\s*[（(]?\s*([-\d,]{1,10})?\s*[)）]?""")
internal val TRUST =
    Regex("""信赖度[:：]?\s*([A-Za-z]{1,2})?\s*[（(]?\s*([-\d,]{1,10})?\s*[)）]?""")
private val STICKY_RANK_SCORE_REGEX = Regex("""^([A-Za-z]{1,2})([-\d,]+)$""")

/** 将「S 351」或粘连的「S351」统一格式化为「S·351」，兼容 parseEraFavorTier 的前缀判定。 */
internal fun formatHudRankScore(
    rankRaw: String,
    scoreRaw: String = "",
): String? {
    val cleanRank = rankRaw.trim()
    val cleanScore = scoreRaw.trim().trimEnd(',')
    if (cleanRank.isNotEmpty() && cleanScore.isNotEmpty()) {
        return "$cleanRank·$cleanScore"
    }
    val single = cleanRank.ifEmpty { cleanScore }
    if (single.isEmpty()) return null
    val sticky = STICKY_RANK_SCORE_REGEX.matchEntire(single)
    return if (sticky != null) {
        "${sticky.groupValues[1]}·${sticky.groupValues[2]}"
    } else {
        single
    }
}

internal val DESIRE = Regex("""欲求不满度[:：]?\s*(\d{1,3})""")
internal val BATTLE = Regex("""战斗能力[:：]?\s*([A-Z])\s*(\d{1,3})""")
internal val EMOTION = Regex("""情绪[:：]?\s*([★☆]+)""")
internal val REASON = Regex("""理性[:：]?\s*([★☆]+)""")
internal val CLOTHES_TOP = Regex("""【上半身】\s*(.+)$""")
internal val CLOTHES_BOTTOM = Regex("""【下半身】\s*(.+)$""")
internal val WORK = Regex("""工作情报[:：]\s*(.+?)(?:\s*工作地点|\s*战斗能力|$)""")
internal val PALAM = Regex("""([^\s]{1,8}?)Lv\s*(\d{1,3})""")
internal val MARK_ITEM_REGEX =
    Regex("""(苦痛刻印|快楽刻印|快乐刻印|不埒刻印|屈服刻印|反発刻印|反发刻印|時姦刻印|时奸刻印)\s*(?:Lv|:|：)?\s*([0-3])""")
internal val ACTION_RESULT_REGEX =
    Regex("""(?:^|[\s【\[（(])(大成功|成功|失败|失敗)(?:[\s】\]）)]|$)""")
internal val STAT_DELTA_REGEX =
    Regex("""(好感度|信赖度|信賴度|欲求不满|情绪|理性|体力|气力|気力|反感)\s*([+\-＋－]\s*\d+)""")
internal val SPECIAL_PHYSIOLOGY_KEYWORDS =
    listOf(
        "发情", "發情", "睡眠中", "烂醉", "微醺", "醉酒", "蓓蕾已经勃起", "乳头勃起",
        "真空", "没穿内裤", "湿透", "精液", "膣内精液", "肛内精液",
        "跳蛋", "振动棒", "肛塞", "乳头夹", "项圈", "眼罩", "口球", "束缚",
    )

internal val MONEY =
    Regex("""(?:所持金|持有金|金钱|金币|資金|资金|お金)[:：\s]*([\d,，]{2,12})""")

internal val CHARA_FAVOR =
    Regex("""([^\s()（）:：]{1,10}(?:\s[^\s()（）:：]{1,10})?)\s*[（(]\s*好感度[:：]?\s*([^,，、)）\s]+)""")

internal val SAME_ROOM_LINE = Regex("""(?:同室|在场|这里有)[／/：:\s]\s*([^\n]{1,60})""")

private val COMPANION_TAGGED_NAME =
    Regex(
        """([^\s、，,／/：:()（）\[\]［］【】<>＜＞]{1,12})\s*""" +
            """(?:[\[［(（<＜]?\s*好感度[:：]?[^)）\]］>＞]{1,14}[\]］)）>＞])?\s*""" +
            """[\[［(（<＜]\s*(?:同行中?|帯同中?|随行中?)\s*[\]］)）>＞]""",
    )
private val COMPANION_COLON_SUFFIX =
    Regex("""(?:同行中|同行者|同行|帯同中|随行中)\s*[】\]］>＞：:]\s*([^\n]{1,60})""")
private val COMPANION_SLASH_SUFFIX =
    Regex("""^\s*(?:同行中|同行者|同行|帯同中|随行中)[／/\s]+([^\n]{1,60})""")
private val COMPANION_PREFIX_MARKER =
    Regex("""(?:正与你|与你|和你|正在|正)?(?:同行中|帯同中|随行中)""")
private val STANDALONE_COMPANION_TAG =
    Regex("""(?:^|[\s<＜\[［(（【])(?:同行中|帯同中|随行中)(?:$|[\s>＞\]］)）】])""")
private val INLINE_FAVOR_PARENS = Regex("""[（(]\s*好感度[:：]?[^)）]{1,16}[)）]""")

private val COMPANION_COMMAND_NOISE =
    listOf("邀请", "请求", "解除", "停止", "结束", "中止", "取消", "不再", "放弃", "带出去", "无法", "不能")

private val NON_CHARACTER_NAMES =
    setOf(
        "你", "あなた", "MASTER", "Status", "Palam", "Look",
        "同行中", "同行", "同行者", "帯同中", "随行中", "同室", "在场", "这里有",
        "无", "無", "没有", "なし", "空", "没人", "无人", "谁", "大家", "所有人",
        "约会中", "时间停止", "清洁度", "气温", "体力", "气力", "法力",
        "好感度", "信赖度", "欲求", "情绪", "理性", "现在位置", "所在地",
    )

private val COMPANION_STOP_WORDS =
    listOf("同室", "在场", "这里有", "清洁度", "清潔度", "气温", "体力", "气力", "法力", "TSP")

private data class CompanionLineResult(
    val names: List<String>,
    val sameRoomAfterSlash: List<String> = emptyList(),
    val standaloneTag: Boolean = false,
)

private fun splitCandidateNames(rawSegment: String): List<String> {
    var trimmed = rawSegment
    for (stop in COMPANION_STOP_WORDS) {
        val idx = trimmed.indexOf(stop)
        if (idx >= 0) trimmed = trimmed.substring(0, idx)
    }
    val noFavor = INLINE_FAVOR_PARENS.replace(trimmed, " ")
    return noFavor
        .split('、', '，', ',', '／', '/', ' ', '\u3000', '[', ']', '［', '］', '【', '】', '(', ')', '（', '）', '<', '>', '＜', '＞', '和', '与')
        .map { it.trim() }
        .filter { name ->
            name.length in 1..10 &&
                !name.any { it.isDigit() } &&
                name !in NON_CHARACTER_NAMES &&
                COMPANION_COMMAND_NOISE.none { name.contains(it) }
        }
}

private fun extractCompanionsFromLine(text: String): CompanionLineResult {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return CompanionLineResult(emptyList())
    if (trimmed.contains("「") || trimmed.contains("」") ||
        trimmed.contains("『") || trimmed.contains("』") ||
        trimmed.contains("“") || trimmed.contains("”")
    ) {
        return CompanionLineResult(emptyList())
    }
    if (COMPANION_COMMAND_NOISE.any { trimmed.contains(it) }) {
        return CompanionLineResult(emptyList())
    }

    // 1. 逐人标记：灵梦(同行中)、早苗[同行中]、博丽灵梦(好感度:120)(同行中)
    val tagged =
        COMPANION_TAGGED_NAME.findAll(trimmed)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() && !it.any(Char::isDigit) && it !in NON_CHARACTER_NAMES }
            .toList()
    if (tagged.isNotEmpty()) {
        return CompanionLineResult(tagged)
    }

    // 2. 明确冒号/括号后缀：同行中：灵梦、魔理沙 / 【同行中】灵梦 / 行首「同行中/灵梦」
    val suffixBody =
        COMPANION_COLON_SUFFIX.find(trimmed)?.groupValues?.get(1)
            ?: COMPANION_SLASH_SUFFIX.find(trimmed)?.groupValues?.get(1)
    if (suffixBody != null) {
        val suffixNames = splitCandidateNames(suffixBody)
        if (suffixNames.isNotEmpty()) {
            return CompanionLineResult(suffixNames)
        }
    }

    // 3. 前置人名：灵梦、魔理沙 同行中 / 灵梦与你同行中 / [灵梦]同行中
    val prefixMatch = COMPANION_PREFIX_MARKER.find(trimmed)
    if (prefixMatch != null) {
        val rawPrefix =
            trimmed.substring(0, prefixMatch.range.first)
                .substringAfterLast('：')
                .substringAfterLast(':')
                .trim()
        val prefixNames = splitCandidateNames(rawPrefix)
        if (prefixNames.isNotEmpty()) {
            val afterMarker =
                trimmed.substring(prefixMatch.range.last + 1)
                    .trimStart(')', '）', ']', '］', '>', '＞', ' ', '\u3000')
            val sameRoomAfter =
                if (afterMarker.startsWith("／") || afterMarker.startsWith("/")) {
                    splitCandidateNames(afterMarker.substring(1))
                } else {
                    emptyList()
                }
            return CompanionLineResult(
                names = prefixNames,
                sameRoomAfterSlash = sameRoomAfter,
            )
        }
    }

    // 4. 独立 <同行中> 标签（名字在相邻目标行上）
    if (STANDALONE_COMPANION_TAG.containsMatchIn(trimmed)) {
        return CompanionLineResult(emptyList(), standaloneTag = true)
    }
    return CompanionLineResult(emptyList())
}

private val PORTRAIT_DIFF_INDEX_REGEX =
    Regex("""(?:^|[\s　])差分\s*[\[［(（:：]\s*([^\]］)）\s　]{1,16})\s*[\]］)）]?""")

private val PORTRAIT_PACK_DECL =
    Regex(
        """(?:立绘包|立繪包|立绘类型|立绘风格|画像种类|画像種類|立ち絵種類|当前立绘|現在立絵|立绘切换|立绘模式)""" +
            """\s*[：:／/\[［(（【]\s*([^\]］)）】\n\s,，|｜]{1,18})""",
    )
private val ALT_PACK_ON_REGEX =
    Regex(
        """(別立ち絵?\d*|別顔絵?\d*|別絵\d*|别立\d*|别颜\d*|旧立绘|新立绘|高清立绘)""" +
            """\s*(?:[\[［(（]\s*ON\s*[\]］)）]|[:：]\s*ON|使用中|启用中|生效中)""",
        RegexOption.IGNORE_CASE,
    )
private val VARIANT_DIFF_ON_REGEX =
    Regex(
        """([^\s\[\]［］()（）<>＜＞|｜:：]{1,8}差分)\s*[\[［(（]\s*ON\s*[\]］)）]""",
        RegexOption.IGNORE_CASE,
    )
private val IGNORED_PACK_VALUES =
    setOf("切换", "变更", "设定", "设置", "設定", "OFF", "off", "无", "無", "なし", "关闭", "关")

private fun extractPortraitPackFromLine(text: String): String? {
    if (text.contains("「") || text.contains("」") || text.contains("『") || text.contains("』")) return null
    // 1. 最高优先级：画蛇添足版状态栏上的 `差分[0]` / `差分[1]` / `差分[2]` / `差分[3]`
    PORTRAIT_DIFF_INDEX_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.let { rawDiff ->
        val cleanDiff = rawDiff.trimEnd(']', '］', ')', '）', '】')
        val diffNum = cleanDiff.toIntOrNull()
        when {
            diffNum != null && diffNum <= 0 -> return "DEFAULT"
            diffNum != null && diffNum >= 1 -> return "ALT:$diffNum"
            cleanDiff == "通常" || cleanDiff == "默认" || cleanDiff == "標準" -> return "DEFAULT"
            cleanDiff.isNotEmpty() && cleanDiff !in IGNORED_PACK_VALUES -> return cleanDiff
        }
    }
    // 2. 次优先级：显式 `別立ち[ON]` / `別顔2[ON]`
    ALT_PACK_ON_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim()?.let { alt ->
        if (alt.isNotEmpty()) return alt
    }
    // 3. 显式立绘包声明（不再把 `立绘种类[颜绘]` 当成画师包名，防止锁死在颜绘）
    PORTRAIT_PACK_DECL.find(text)?.groupValues?.getOrNull(1)?.trim()?.let { raw ->
        val clean = raw.trimEnd(']', '］', ')', '）', '】', ' ', ':', '：')
        if (clean.isNotEmpty() && clean !in IGNORED_PACK_VALUES) return clean
    }
    return null
}

private fun extractPortraitVariantsFromLine(text: String): List<String> {
    if (text.contains("「") || text.contains("」") || text.contains("『") || text.contains("』")) return emptyList()
    return VARIANT_DIFF_ON_REGEX.findAll(text)
        .map { it.groupValues[1].trim() }
        .filter { it.isNotEmpty() }
        .toList()
}

private const val HUD_RAW_SCAN_LINES = 800
private const val HUD_SCAN_LINES = 100

internal fun matchClockText(text: String): String? {
    if (SAVE_TIMESTAMP.containsMatchIn(text)) return null
    val jp = CLOCK_JP.find(text)
    if (jp != null) {
        val h = jp.groupValues[1].toIntOrNull() ?: 0
        val min = jp.groupValues[2].toIntOrNull() ?: 0
        return "%02d:%02d".format(h, min)
    }
    val colon = CLOCK_COLON.find(text)
    if (colon != null) {
        val h = colon.groupValues[1].toIntOrNull() ?: 0
        val min = colon.groupValues[2].toIntOrNull() ?: 0
        if (h in 0..23 && min in 0..59) {
            return "%02d:%02d".format(h, min)
        }
    }
    return null
}

private val MACRO_REGION_NAMES =
    setOf(
        "博丽神社", "命莲寺", "人间之里", "雾之湖", "红魔馆", "雾之湖～红魔馆",
        "迷途竹林", "魔法之森", "三途之川", "冥界", "三途之川～冥界",
        "妖怪之山", "妖怪之山山麓", "妖怪之山山顶", "妖怪之山·麓", "妖怪之山·顶",
        "地底", "梦的世界", "月之都", "梦的世界～月", "魔界",
    )

internal fun isMacroRegionName(place: String): Boolean = place.trim() in MACRO_REGION_NAMES

/** 从状态栏行提取真实地点：允许同行末尾附带按钮，仅拒绝 100% 纯按钮命令行。 */
private fun extractPlaceFromStatusLine(line: TurnDisplayLine): String? {
    val fullText = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
    if (fullText.isBlank()) return null
    val allButtons = line.entries.isNotEmpty() && line.entries.all { it.button != null }
    if (allButtons) {
        // 仅当整行有明确「现在位置/当前位置」标签时才放行，绝不误抓纯指令按钮行
        return if (PLACE_NAMED.containsMatchIn(fullText)) extractPlaceFromLine(fullText) else null
    }
    val nonButtonText =
        line.entries
            .filter { it.button == null }
            .joinToString("") { e -> e.segments.joinToString("") { it.text } }
            .trim()
    if (nonButtonText.isNotEmpty()) {
        extractPlaceFromLine(nonButtonText)?.let { return it }
    }
    return extractPlaceFromLine(fullText)
}

internal fun parseEraHud(lines: List<TurnDisplayLine>): EraHud {
    if (lines.isEmpty()) return EraHud()
    val tail = filterOutProtocolLines(lines.takeLast(HUD_RAW_SCAN_LINES)).takeLast(HUD_SCAN_LINES)
    if (tail.isEmpty()) return EraHud()
    val tailTexts =
        tail.map { line ->
            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
        }

    // 定位最新时钟头（兼容日期+时间同行或相邻两行），绝不跨到上一回合的旧房间
    var latestHeaderIdx = -1
    for (i in tailTexts.indices.reversed()) {
        val t = tailTexts[i]
        val hasClock = matchClockText(t) != null
        val hasDateHere = parseDate(t) != null
        val hasDateNear =
            hasDateHere ||
                (i > 0 && parseDate(tailTexts[i - 1]) != null) ||
                (i + 1 < tailTexts.size && parseDate(tailTexts[i + 1]) != null)
        if (hasClock && (hasDateNear || PERIOD.containsMatchIn(t))) {
            latestHeaderIdx = i
            break
        }
    }

    val placeStartIdx = if (latestHeaderIdx >= 0) (latestHeaderIdx - 24).coerceAtLeast(0) else 0
    val charaStartIdx = if (latestHeaderIdx >= 0) (latestHeaderIdx - 2).coerceAtLeast(0) else 0
    val recentLines = tail.subList(charaStartIdx, tail.size).asReversed()
    val texts =
        recentLines.map { line ->
            line.entries.joinToString("") { entry -> entry.segments.joinToString("") { it.text } }
        }

    var date: String? = null
    var clock: String? = null
    var period: String? = null
    var weather: String? = null
    var temperature: String? = null
    var place: String? = null

    if (latestHeaderIdx >= 0) {
        var macroFallback: String? = null
        val scanEnd = minOf(tailTexts.lastIndex, latestHeaderIdx + 8)
        // 1. 先扫时钟行下方 1..8 行，优先锁定具体细分房间名
        for (i in (latestHeaderIdx + 1)..scanEnd) {
            val t = tailTexts[i]
            val hitStopLine =
                t.contains("工作情报") || t.contains("工作地点") ||
                    t.contains("好感度") || t.contains("Status") || t.contains("Look")
            if (hitStopLine) break
            val cand = extractPlaceFromStatusLine(tail[i]) ?: continue
            if (!isMacroRegionName(cand)) {
                place = cand
                break
            } else if (macroFallback == null) {
                macroFallback = cand
            }
        }
        // 2. 下方未命中细分房间时，再查时钟行本身
        if (place == null) {
            val headerCand = extractPlaceFromStatusLine(tail[latestHeaderIdx])
            if (headerCand != null) {
                if (!isMacroRegionName(headerCand)) {
                    place = headerCand
                } else if (macroFallback == null) {
                    macroFallback = headerCand
                }
            }
        }
        // 3. 均无细分房间时回落宏观大区域名
        if (place == null) {
            place = macroFallback
        }
    }
    var stamina: String? = null
    var mana: String? = null
    var flags: List<String> = emptyList()
    val characters = ArrayList<EraCharacter>()
    var money: String? = null
    var selfBody: String? = null
    var selfQi: String? = null
    var selfMana: String? = null
    var selfSpirit: String? = null
    var selfTsp: String? = null
    // 预提取 targetName，避免倒序遍历先遇到「目标 体/气/法/精」行时 targetName 仍为 null
    var targetName: String? =
        texts.firstNotNullOfOrNull { t ->
            if (FAVOR.containsMatchIn(t)) {
                t.substringBefore("(好感度").substringBefore("（好感度")
                    .trim()
                    .takeIf { it.length in 1..12 && it !in NON_CHARACTER_NAMES }
            } else {
                null
            }
        }
    var favor: String? = null
    var trust: String? = null
    var desire: String? = null
    var battle: String? = null
    var emotion = 0
    var reason = 0
    var tBody: String? = null
    var tQi: String? = null
    var tMana: String? = null
    var tSpirit: String? = null
    var clothesTop: String? = null
    var clothesBottom: String? = null
    var work: String? = null
    val palams = LinkedHashMap<String, Int>()
    val marks = LinkedHashMap<String, Int>()
    val specialStates = LinkedHashSet<String>()
    var lastActionResult: String? = null
    val statDeltas = ArrayList<String>(6)
    var sawStandaloneCompanionTag = false
    var portraitPack: String? = null
    val portraitVariants = LinkedHashSet<String>()

    fun addCharacterIfAbsent(
        rawName: String,
        fav: String? = null,
        isCompanion: Boolean = false,
    ) {
        val clean =
            rawName.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removeSurrounding("【", "】")
                .trimStart('★', '☆', '●', '○', '♥', '♡', '◇', '◆')
                .substringBefore("(")
                .substringBefore("（")
                .trim()
        if (clean.isEmpty() || clean.length > 12 || clean.any { it in "<>＜＞" }) return
        if (clean in NON_CHARACTER_NAMES || COMPANION_COMMAND_NOISE.any { clean.contains(it) }) return
        val existingIdx =
            characters.indexOfFirst { isSameCharacterName(it.name, clean) }
        if (existingIdx < 0) {
            if (isCompanion || characters.size < 10) {
                characters += EraCharacter(name = clean, favor = fav, isCompanion = isCompanion)
            }
        } else {
            val old = characters[existingIdx]
            val bestName = if (clean.length > old.name.length) clean else old.name
            val bestFav = old.favor ?: fav
            val mergedCompanion = old.isCompanion || isCompanion
            characters[existingIdx] = old.copy(name = bestName, favor = bestFav, isCompanion = mergedCompanion)
        }
    }

    for (idx in texts.indices) {
        val text = texts[idx]
        val hasButtons = recentLines[idx].entries.any { it.button != null }
        if (date == null) date = parseDate(text)
        if (portraitPack == null) {
            portraitPack = extractPortraitPackFromLine(text)
        }
        extractPortraitVariantsFromLine(text).forEach { portraitVariants += it }
        if (clock == null) clock = matchClockText(text)
        if (period == null) period = PERIOD.find(text)?.value
        if (weather == null) weather = WEATHER.find(text)?.value
        if (temperature == null) {
            temperature = TEMPERATURE.find(text)?.let { "${it.groupValues[1]}℃" }
        }
        // 在最新回合内优先从底部往上找最新地点（含独立地点行与「走廊 清洁度:高」）
        if (place == null && latestHeaderIdx >= 0 && !hasButtons) {
            place = extractPlaceFromLine(text)
        }
        if (stamina == null) {
            val frac = STAMINA_FRACTION.find(text)
            stamina =
                if (frac != null) {
                    "${frac.groupValues[1]}/${frac.groupValues[2]}"
                } else {
                    STAMINA_COMPACT.find(text)?.let { m ->
                        m.groupValues[1].replace(" ", "") + m.groupValues[2]
                    }
                }
        }
        if (mana == null) {
            MANA.find(text)?.let { mana = "${it.groupValues[1]}/${it.groupValues[2]}" }
        }
        if (flags.isEmpty()) {
            val found = ArrayList<String>()
            for (block in FLAG_BLOCK.findAll(text)) {
                for (word in block.groupValues[1].split(' ', '\u3000')) {
                    val w = cleanHungerBar(word.trim())
                    if (w.isNotEmpty() && NEGATIVE_FLAGS.any { w.contains(it) } && !found.contains(w)) found += w
                }
            }
            flags = found
        }
        if (money == null) money = MONEY.find(text)?.groupValues?.get(1)?.replace("，", ",")
        val isExplicitTargetLine =
            !text.contains("TSP") &&
                targetName != null &&
                text.contains(targetName) &&
                SELF_BODY.containsMatchIn(text)
        val selfLine = !isExplicitTargetLine && (text.contains("TSP") || text.contains("精(") || text.contains("精（"))
        val targetLine = isExplicitTargetLine
        if (selfLine) {
            if (selfBody == null) selfBody = SELF_BODY.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (selfQi == null) selfQi = SELF_QI.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (selfMana == null) selfMana = SELF_MANA.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (selfSpirit == null) selfSpirit = SELF_SPIRIT.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (selfTsp == null) {
                SELF_TSP.find(text)?.let { selfTsp = "${it.groupValues[1]}/${it.groupValues[2]}" }
            }
        }
        if (targetLine) {
            if (tBody == null) tBody = SELF_BODY.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (tQi == null) tQi = SELF_QI.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (tMana == null) tMana = SELF_MANA.find(text)?.groupValues?.get(1)?.replace(",", "")
            if (tSpirit == null) tSpirit = SELF_SPIRIT.find(text)?.groupValues?.get(1)?.replace(",", "")
        }
        if (favor == null) {
            FAVOR.find(text)?.let { m ->
                val formatted = formatHudRankScore(m.groupValues[1], m.groupValues[2])
                if (formatted != null) {
                    favor = formatted
                    targetName =
                        targetName ?: text.substringBefore("(好感度").substringBefore("（好感度")
                            .trim().takeIf { it.length in 1..12 }
                }
            }
        }
        if (trust == null) {
            TRUST.find(text)?.let { m ->
                trust = formatHudRankScore(m.groupValues[1], m.groupValues[2])
            }
        }
        if (desire == null) desire = DESIRE.find(text)?.groupValues?.get(1)
        if (battle == null) {
            BATTLE.find(text)?.let { battle = "${it.groupValues[1]} ${it.groupValues[2]}" }
        }
        if (emotion == 0) emotion = EMOTION.find(text)?.groupValues?.get(1)?.count { it == '★' } ?: 0
        if (reason == 0) reason = REASON.find(text)?.groupValues?.get(1)?.count { it == '★' } ?: 0
        if (clothesTop == null) clothesTop = CLOTHES_TOP.find(text)?.groupValues?.get(1)?.trim()
        if (clothesBottom == null) clothesBottom = CLOTHES_BOTTOM.find(text)?.groupValues?.get(1)?.trim()
        if (work == null) work = WORK.find(text)?.groupValues?.get(1)?.trim()

        if (palams.size < 40) {
            for (m in PALAM.findAll(text)) {
                val lv = m.groupValues[2].toIntOrNull() ?: 0
                if (lv > 0) palams.putIfAbsent(m.groupValues[1].trim(), lv)
            }
            for (m in MARK_ITEM_REGEX.findAll(text)) {
                val markName =
                    m.groupValues[1]
                        .replace("快楽", "快乐")
                        .replace("反発", "反发")
                        .replace("時姦", "时奸")
                val lv = m.groupValues[2].toIntOrNull() ?: 0
                marks.putIfAbsent(markName, lv)
            }
            if (lastActionResult == null && !hasButtons) {
                ACTION_RESULT_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { res ->
                    lastActionResult = res.replace("失敗", "失败")
                }
            }
            if (statDeltas.size < 6 && !hasButtons) {
                for (m in STAT_DELTA_REGEX.findAll(text)) {
                    val deltaItem = "${m.groupValues[1]}${m.groupValues[2].replace(" ", "")}"
                    if (deltaItem !in statDeltas) statDeltas += deltaItem
                }
            }
            for (kw in SPECIAL_PHYSIOLOGY_KEYWORDS) {
                if (text.contains(kw)) {
                    specialStates += kw.replace("發情", "发情")
                }
            }
        }
        CHARA_FAVOR.find(text)?.let { m ->
            val formattedFav = formatHudRankScore(m.groupValues[2].trim())
            addCharacterIfAbsent(m.groupValues[1], formattedFav)
        }
        val companionResult = extractCompanionsFromLine(text)
        if (companionResult.names.isNotEmpty()) {
            companionResult.names.forEach { name ->
                addCharacterIfAbsent(name, isCompanion = true)
            }
            companionResult.sameRoomAfterSlash.forEach { name ->
                addCharacterIfAbsent(name, isCompanion = false)
            }
        } else if (companionResult.standaloneTag) {
            sawStandaloneCompanionTag = true
        }
        SAME_ROOM_LINE.find(text)?.let { m ->
            for (name in splitCandidateNames(m.groupValues[1])) {
                addCharacterIfAbsent(name, isCompanion = false)
            }
        }
    }

    // 若时钟行下方未找到地点，在时钟行上方 placeStartIdx..charaStartIdx 范围内查找，遇到上一回合时钟行立刻停止
    if (place == null && latestHeaderIdx > placeStartIdx) {
        for (i in (charaStartIdx - 1) downTo placeStartIdx) {
            val t = tailTexts[i]
            if (i < latestHeaderIdx && matchClockText(t) != null && parseDate(t) != null) break
            extractPlaceFromStatusLine(tail[i])?.let {
                place = it
                break
            }
        }
    }

    val currentTurnLines = tail.subList(charaStartIdx, tail.size)
    val (colorMood, colorReason) = parseMoodAndReasonByColor(currentTurnLines)
    if (colorMood != null) emotion = colorMood
    if (colorReason != null) reason = colorReason

    if (sawStandaloneCompanionTag && characters.none { it.isCompanion }) {
        val fallbackTarget = targetName ?: characters.firstOrNull()?.name
        if (!fallbackTarget.isNullOrBlank()) {
            addCharacterIfAbsent(fallbackTarget, fav = favor, isCompanion = true)
        }
    }
    return EraHud(
        date = date,
        clock = clock,
        period = period,
        weather = weather,
        temperature = temperature,
        place = place,
        stamina = stamina,
        mana = mana,
        flags = flags,
        characters = characters,
        money = money,
        selfBody = selfBody,
        selfQi = selfQi,
        selfMana = selfMana,
        selfSpirit = selfSpirit,
        selfTsp = selfTsp,
        target =
            if (targetName != null && (favor != null || trust != null || desire != null)) {
                EraTargetCard(
                    name = targetName ?: "",
                    favor = favor,
                    trust = trust,
                    desire = desire,
                    battle = battle,
                    emotion = emotion,
                    reason = reason,
                    body = tBody,
                    qi = tQi,
                    mana = tMana,
                    spirit = tSpirit,
                    clothesTop = clothesTop,
                    clothesBottom = clothesBottom,
                    work = work,
                    palams = palams.map { it.key to it.value },
                    marks = marks.map { "${it.key}:Lv${it.value}" },
                    specialStates = specialStates.toList(),
                    lastActionResult = lastActionResult,
                    recentStatDeltas = statDeltas.asReversed(),
                )
            } else {
                null
            },
        portraitPack = portraitPack,
        portraitVariants = portraitVariants.toList(),
    )
}

internal fun parseDate(text: String): String? {
    DATE_SEASON_MONTH.find(text)?.let {
        val week = it.groupValues[3]
        return "${it.groupValues[1]}之月 ${it.groupValues[2]}日" + if (week.isNotEmpty()) "($week)" else ""
    }
    DATE_MONTH_DAY.find(text)?.let {
        val week = it.groupValues[3]
        return "${it.groupValues[1]}月${it.groupValues[2]}日" + if (week.isNotEmpty()) "($week)" else ""
    }
    DATE_FULL.find(text)?.let {
        return "${it.groupValues[1]}年${it.groupValues[2]}月${it.groupValues[3]}日"
    }
    return null
}

internal val HUNGER_BAR = Regex("""[\u2580-\u259F\u2500-\u257F■□▬▭▰▱=\-]+""")

internal fun cleanHungerBar(text: String): String {
    val cleaned = HUNGER_BAR.replace(text, "").trim().trimEnd(':', '：')
    return if (cleaned == "饥饿值" || cleaned == "空腹度") "" else cleaned
}

internal val GAUGE_FILLED_CHARS = setOf('★', '❤', '♥', '●', '█', '▉', '▊', '▋', '▌', '▆', '▇', '▅')
internal val GAUGE_EMPTY_CHARS = setOf('☆', '♡', '○', '□', '▁', '▂', '░', '▒', '▓', '▃', '▄')

internal fun parseMoodAndReasonByColor(lines: List<TurnDisplayLine>): Pair<Int?, Int?> {
    var mood: Int? = null
    var reason: Int? = null
    var mode = 0
    var lit = 0
    var total = 0

    fun flush() {
        when {
            mode == 1 && total > 0 -> mood = ((lit * 5 + total / 2) / total).coerceIn(0, 5)
            mode == 2 && total > 0 -> reason = ((lit * 5 + total / 2) / total).coerceIn(0, 5)
        }
        lit = 0
        total = 0
    }

    for (line in lines.takeLast(HUD_SCAN_LINES)) {
        val lineText =
            line.entries.joinToString("") { e ->
                e.segments.joinToString("") { seg -> seg.text }
            }
        if (lineText.contains("「") || lineText.contains("」") ||
            lineText.contains("『") || lineText.contains("』")
        ) {
            continue
        }
        if (!lineText.contains("情绪") && !lineText.contains("情緒") &&
            !lineText.contains("理性") && !lineText.contains("ムード")
        ) {
            continue
        }
        for (entry in line.entries) {
            for (seg in entry.segments) {
                val text = seg.text
                val isMoodLabel = text.contains("情绪") || text.contains("情緒") || text.contains("ムード")
                val isReasonLabel = text.contains("理性")
                if (isMoodLabel || isReasonLabel) {
                    val labelKey =
                        when {
                            isMoodLabel && text.contains("情绪") -> "情绪"
                            isMoodLabel && text.contains("情緒") -> "情緒"
                            isMoodLabel -> "ムード"
                            else -> "理性"
                        }
                    if (mode != 0) {
                        val (preL, preT) = countGaugeChars(text.substringBefore(labelKey), seg.color)
                        lit += preL
                        total += preT
                    }
                    flush()
                    mode = if (isMoodLabel) 1 else 2
                    val after =
                        when {
                            isMoodLabel && text.contains("情绪") -> text.substringAfter("情绪")
                            isMoodLabel && text.contains("情緒") -> text.substringAfter("情緒")
                            isMoodLabel -> text.substringAfter("ムード")
                            else -> text.substringAfter("理性")
                        }
                    val (l, t) = countGaugeChars(after, seg.color)
                    lit += l
                    total += t
                    continue
                }
                if (mode == 0) continue
                if (listOf("愤怒", "怒り", "清醒", "好感", "信赖", "欲求", "体力", "气力").any { text.contains(it) }) {
                    flush()
                    mode = 0
                    continue
                }
                val (l, t) = countGaugeChars(text, seg.color)
                lit += l
                total += t
            }
        }
        if (mode != 0) flush()
        mode = 0
    }
    flush()
    return mood to reason
}

internal fun countGaugeChars(
    text: String,
    hexColor: String?,
): Pair<Int, Int> {
    if (text.isEmpty()) return 0 to 0
    val isBright = isLitSegmentColor(hexColor)
    var lit = 0
    var total = 0
    for (ch in text) {
        when {
            ch in GAUGE_FILLED_CHARS -> {
                total++
                if (isBright) lit++
            }
            ch in GAUGE_EMPTY_CHARS -> total++
        }
    }
    return lit to total
}

internal fun isLitSegmentColor(hex: String?): Boolean {
    if (hex.isNullOrBlank()) return true
    val clean = hex.trim().removePrefix("#")
    if (clean.length == 3) {
        val expanded = buildString { clean.forEach { append(it).append(it) } }
        return isLitSegmentColor(expanded)
    }
    if (clean.length < 6) return true
    val rgb = clean.takeLast(6).toLongOrNull(16) ?: return true
    val r = ((rgb shr 16) and 0xFF).toInt()
    val g = ((rgb shr 8) and 0xFF).toInt()
    val b = (rgb and 0xFF).toInt()
    val maxC = maxOf(r, g, b)
    val minC = minOf(r, g, b)
    val luma = (r * 299 + g * 587 + b * 114) / 1000
    return luma > 75 && (maxC > 140 || (maxC - minC) > 45)
}
