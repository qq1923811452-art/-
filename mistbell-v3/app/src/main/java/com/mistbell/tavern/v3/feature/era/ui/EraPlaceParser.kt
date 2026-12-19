@file:Suppress(
    "MagicNumber",
    "TooManyFunctions",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

internal val PLACE_LENTICULAR = Regex("""【\s*([^】\n]{2,20}?)\s*】""")
internal val PLACE_SQUARE = Regex("""[\[［]\s*([^\]］\n]{2,16}?)\s*[\]］]""")
internal val PLACE_NAMED =
    Regex("""(?:現在位置|现在位置|所在地|当前位置|现在地|現在地)(?:[:：\s]*|→(?:\[\s*\d+\s*\])?\s*)([^\n【】\[\]()（）]{2,20})""")
internal val PLACE_CLEANLINESS =
    Regex("""^[\s■◆◇📍]*([^\s\n【】\[\]()（）<>:：]{2,16}?)(?:\s*[（(]?\s*(?:清洁度|清潔度|积雪量|積雪量)\s*[:：])""")
internal val PLACE_DASH_SUBPLACE =
    Regex("""^\s*([^\s\n【】\[\]()（）<>:：\-]{2,12})\s+-\s*([^\n【】\[\]()（）<>:：\-]{2,16}?)\s*-\s*$""")

internal val PLACE_SUFFIXES =
    listOf(
        "神社", "之里", "森林", "之森", "洋馆", "竹林", "亭", "山", "湖", "花田",
        "寺", "庙", "道", "川", "邸", "城", "都", "界", "冢", "塚", "地狱", "庭", "鸟居",
        "平原", "瀑布", "窟", "洞", "室", "间", "間", "廊", "堂", "院", "门", "門",
        "口", "边", "側", "侧", "屋", "店", "馆", "館", "楼", "樓", "台", "池", "桥", "橋",
        "社", "殿", "阁", "閣", "房", "厨", "浴", "厕", "庫", "库", "场", "場",
        "内", "外", "前", "后", "後", "下", "上", "树", "樹", "迹", "跡", "墅", "箱", "泉",
        "所", "橱", "户", "笼", "籠", "汤", "湯", "厅", "廳", "舍", "舎", "置", "入",
    )

internal val SHORT_PLACE_NAMES =
    setOf(
        "走廊", "玄关", "客厅", "厨房", "浴室", "浴场", "大浴场", "卫浴", "厕所",
        "私室", "仓库", "庭院", "本堂", "境内", "鸟居", "正门", "大门", "参道",
        "大厅", "后院", "露台", "阳台", "中庭", "书房", "卧室", "寝室",
        "起居室", "餐厅", "食堂", "会客室", "会客厅", "更衣室", "脱衣所",
        "地下室", "二楼", "二楼走廊", "一楼走廊", "温泉", "大浴室",
    )

internal val NON_PLACE_BRACKETS =
    setOf(
        "上半身", "下半身", "Status", "Palam", "Look", "★", "V", "A", "SM",
        "侍奉", "性骚扰", "家务", "剧本", "自定义", "站立式", "锁门",
        "时间停止可", "时间停止", "使用魔法", "催眠发动可", "催眠发动",
        "欢落五子棋", "画蛇添足版", "变更", "你", "舞", "START", "DEMO",
        "绕道", "道中", "途中", "约会道中", "不明", "归途", "当前区域",
    )

internal val INVALID_PLACE_KEYWORDS =
    listOf(
        "画蛇添足", "五子棋", "版", "The World", "ERA", "DLC", "补丁",
        "设定", "设置", "模式", "编辑", "能力", "素质", "经验", "特征",
        "好感", "信赖", "欲求", "清洁度", "清潔度", "积雪量", "積雪量",
        "行动", "体力", "气力", "工作情报", "工作地点", "携行中",
        "绕道", "道中", "途中", "不明", "踏上归途",
        "异常", "大成功", "成功", "失败", "失敗", "发情", "睡眠", "疲劳",
        "无法", "不能", "禁止", "时间", "時間", "停止", "不足",
        "地图", "地図", "本馆", "本館", "别馆", "別館", "空室", "入居",
        "道具", "商店", "购买", "購入", "消耗品", "调教用", "药物",
        "卡组", "词典", "辞典", "图鉴", "一覧", "一览", "物品", "所持",
    )

private val POLLUTED_PLACE_LINE_HINTS =
    listOf("工作情报", "工作地点", "携行中", "移动了", "来到了", "正待在这里", "同行中", "约会中", "好感度")

internal fun isAcceptablePlaceName(cand: String): Boolean {
    if (cand.length !in 2..16) return false
    if (cand in NON_PLACE_BRACKETS) return false
    if (INVALID_PLACE_KEYWORDS.any { cand.contains(it, ignoreCase = true) }) return false
    if (cand.all { it.isDigit() }) return false
    if (cand.contains('：') || cand.contains(':') || cand.contains('（') || cand.contains('(')) return false
    return cand.any { it.code in 0x4E00..0x9FFF }
}

private val NON_PLACE_LINE_MARKERS = listOf("──", "($", "（$", "(空室)", "売切", "入居管理")

internal fun extractPlaceFromLine(text: String): String? {
    if (text.contains("「") || text.contains("」") || text.contains("『") || text.contains("』")) return null
    if (text.contains("eraThe World", ignoreCase = true)) return null
    if (SAVE_TIMESTAMP.containsMatchIn(text)) return null
    if (NON_PLACE_LINE_MARKERS.any { text.contains(it) }) return null
    // 1. 「现在位置：神社走廊」或「当前位置→[22]参道」
    PLACE_NAMED.find(text)?.groupValues?.get(1)?.trim()?.let { rawNamed ->
        val trimmed =
            rawNamed
                .substringBefore("清洁度")
                .substringBefore("清潔度")
                .substringBefore("积雪量")
                .substringBefore("積雪量")
                .substringBefore("气温")
                .trim()
        val parts = trimmed.split('·', '・', ' ', '\u3000').map { it.trim() }.filter { it.isNotEmpty() }
        val specific = parts.lastOrNull { isAcceptablePlaceName(it) }
        if (specific != null) return specific
        if (isAcceptablePlaceName(trimmed)) return trimmed
    }

    // 2. 「起居室 清洁度:高」或「参道 积雪量:较小」
    PLACE_CLEANLINESS.find(text)?.groupValues?.get(1)?.trim()?.let { beforeClean ->
        if (isPlausiblePlace(beforeClean) || beforeClean in SHORT_PLACE_NAMES) {
            return beforeClean
        }
    }

    if (POLLUTED_PLACE_LINE_HINTS.any { text.contains(it) }) return null

    // 3. 「迷途竹林  - 永远亭的内院 -」
    PLACE_DASH_SUBPLACE.find(text)?.let { m ->
        val sub = m.groupValues[2].trim()
        val main = m.groupValues[1].trim()
        if (isAcceptablePlaceName(sub)) return sub
        if (isAcceptablePlaceName(main)) return main
    }

    // 4. 全角方头括号【神社走廊】
    for (m in PLACE_LENTICULAR.findAll(text)) {
        val raw = m.groupValues[1].trim()
        val sub =
            if (raw.contains('·') || raw.contains('・')) {
                raw.split('·', '・').lastOrNull()?.trim().orEmpty()
            } else {
                raw
            }
        if (isPlausiblePlace(sub) || sub in SHORT_PLACE_NAMES) return sub
        if (isPlausiblePlace(raw) || raw in SHORT_PLACE_NAMES) return raw
    }

    // 5. 方括号 [神社走廊]
    for (m in PLACE_SQUARE.findAll(text)) {
        val cand = m.groupValues[1].trim()
        if (isPlausiblePlace(cand)) return cand
    }

    // 6. 独立地点行（如单独一行 "起居室" / "灵梦私室" / "樱花道的鸟居"）
    val bare = text.trim().trimStart('■', '◆', '◇', ' ')
    val isBarePlace =
        bare.length in 2..16 &&
            !bare.any { it.isDigit() } &&
            (EraStageBackgroundBgi.isKnownPlace(bare) || bare in SHORT_PLACE_NAMES || isPlausiblePlace(bare))
    if (isBarePlace) {
        return bare
    }

    // 7. 时钟行内夹带地名
    if (matchClockText(text) != null) {
        EraStageBackgroundBgi.matchPlaceInStatusLine(text)?.let { return it }
    }
    return null
}

internal fun isPlausiblePlace(text: String): Boolean {
    if (!isAcceptablePlaceName(text)) return false
    if (EraStageBackgroundBgi.isKnownPlace(text) || text in SHORT_PLACE_NAMES) return true
    return PLACE_SUFFIXES.any { text.endsWith(it) || text.contains("的$it") || text.contains("之$it") }
}
