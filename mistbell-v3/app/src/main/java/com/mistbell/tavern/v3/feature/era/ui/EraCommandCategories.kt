@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem

private val UI_NOISE =
    listOf(
        Regex("""^\s*[▼▲]"""),
        Regex("""^\s*[\[［(（]?\s*[-+＋－]\s*[\]］)）]?\s*$"""),
        Regex("""[▼▲]\s*[\[［]\s*[-+]\s*[\]］]"""),
        Regex("""Status|Palam|Look|表示位置|立绘种类|显示设定|立绘显示"""),
        Regex("""^\s*[\[［]\s*[-+]\s*[\]］]"""),
    )

private val PAGE_TAB_NAMES =
    setOf(
        "★", "【★】", "V", "A", "SM", "侍奉", "性骚扰", "家务", "剧本", "自定义",
        "站立式", "锁门",
        "CONFIG", "SETTING", "背景音乐设置", "背景图片设置", "地图模式", "逆推",
        "自动装备避孕套", "自动喘息",
    )

internal fun isPageTab(label: String): Boolean {
    val core =
        label.trim()
            .removePrefix("[").removePrefix("【").removePrefix("［")
            .removeSuffix("]").removeSuffix("】").removeSuffix("］")
            .trim()
    return core in PAGE_TAB_NAMES
}

private val SECTION_HEADER_REGEX =
    Regex("""^\s*([□■▪▫◆◇★☆])\s*[^□■▪▫\n]{1,80}\s*\1[\s─━\-=]*$""")

/** 识别能力/属性/商店/出击/培育页的分区标题（如 □ 能力 □、□ 誓约信物专柜（500 共鸣之尘） □），不参与按钮网格。 */
internal fun isSectionHeaderLabel(label: String): Boolean {
    val trimmed = label.trim()
    if (trimmed.isEmpty()) return false
    if (SECTION_HEADER_REGEX.matches(trimmed)) return true
    // 兼容超长折行被截断尾符号的 □ 分区头（例如「□ 誓约信物专柜 (500 共鸣之尘…」）
    return trimmed.startsWith("□ ") || trimmed.startsWith("■ ")
}

private val JUNK_PATTERNS =
    listOf(
        Regex("""^\s*\[\s*[-+]\s*]"""),
        Regex("""^\s*(>>|<<|< <|> >|<|>|＜|＞|‹|›|\^|∨|▲|▼)\s*$"""),
        Regex("""画像尺寸|显示人数|表示人数|文字大小|字体大小|窗口尺寸|ウィンドウ|画面サイズ"""),
        Regex("""^Ver[.．\s]*[vV]?[\d.]+"""),
        Regex("""^\[?\s*[-+]?\s*]\s*$"""),
        Regex("""^[|｜│─━\-=\s]+$"""),
    )

/** 非主舞台弹窗菜单专用噪声过滤：只剔除纯空壳符号/分隔线，绝不误删任何设定页合法开关或尺寸项。 */
private val SHEET_NOISE_PATTERNS =
    listOf(
        Regex("""^\s*[\[［(（]?\s*[-+＋－]?\s*[\]］)）]?\s*$"""),
        Regex("""^\s*(\^|∨|▲|▼)\s*$"""),
        Regex("""^Ver[.．\s]*[vV]?[\d.]+$"""),
        Regex("""^[|｜│─━\-=\s]+$"""),
    )

internal fun isJunkCommand(label: String): Boolean =
    label.isBlank() ||
        isPageTab(label) ||
        isSectionHeaderLabel(label) ||
        UI_NOISE.any { it.containsMatchIn(label) } ||
        JUNK_PATTERNS.any { it.containsMatchIn(label) }

internal fun isSheetControlNoise(label: String): Boolean =
    label.isBlank() ||
        SHEET_NOISE_PATTERNS.any { it.matches(label.trim()) }

private val STATE_TOGGLE =
    listOf(
        Regex("""[\[［(（]\s*(ON|OFF|on|off)\s*[\]］)）]"""),
        Regex("""(差分|开关|切换|模式)$"""),
        Regex("""差分"""),
        Regex("""显示立绘|显示设定|显示自机立绘|立绘显示"""),
        Regex("""自动装备|自动喘息|站立式|自室施錠|施锁"""),
    )

internal fun isStateToggle(label: String): Boolean = label.isNotBlank() && STATE_TOGGLE.any { it.containsMatchIn(label) }

private val CAPSULE_BLOCKED =
    listOf(
        Regex("""CONFIG|SETTING|设置|設定|背景音乐|BGM|音量"""),
        Regex("""Ex_COM|EX_COM"""),
        Regex("""污渍显示|接触显示|色欲探知|所在地察觉|脏房间察觉|能力显示|道具确认|变更对象|跳过当日|幻想乡之主|一键扫除"""),
        Regex("""自动扫除|自动时停|自动装备|站立式|搬起|放下"""),
        Regex("""即时存档|快速读档|存档位置|读档位置"""),
        Regex("""开始游戏|继续游戏|新的游戏|新游戏|回到标题|返回标题|标题画面"""),
        Regex("""^日历$|确认手上的胖次"""),
        Regex("""上一页|下一页|上页|下页|返回|取消|退出|结束游戏"""),
    )

private fun hasUnresolvedMacro(text: String): Boolean = text.contains('%') || (text.contains('{') && text.contains('}'))

private val TRAILING_DURATION_PARENS = Regex("""\s*[（(]\s*\d+\s*分\s*[)）]\s*$""")

internal fun isCapsuleEligible(label: String): Boolean {
    val text = label.replace(TRAILING_DURATION_PARENS, "").trim()
    if (isJunkCommand(text)) return false
    if (text.length !in 2..6) return false
    if (text.all { it.isDigit() || it.isWhitespace() }) return false
    if (text.any { it in "[]［］{}%()（）<>《》↑↓" }) return false
    if (hasUnresolvedMacro(text)) return false
    if (isStateToggle(text)) return false
    return CAPSULE_BLOCKED.none { it.containsMatchIn(text) }
}

internal enum class EraTab(val label: String) {
    INTERACT("互动"),
    INTIMATE("亲密"),
    LIFE("生活"),
    UTILITY("功能"),
    MAGIC("魔法"),
    CARESS("爱抚"),
    POSE("体位"),
    TOY("情趣"),
}

internal val EraTab.accent: Color
    get() =
        when (this) {
            EraTab.INTERACT -> Color(0xFFD9B664)
            EraTab.INTIMATE, EraTab.CARESS, EraTab.POSE, EraTab.TOY -> Color(0xFFF472B6)
            EraTab.LIFE -> Color(0xFF34D399)
            EraTab.UTILITY -> Color(0xFFA78BFA)
            EraTab.MAGIC -> Color(0xFF5CE1E6)
        }

internal val DAILY_TABS =
    listOf(EraTab.INTERACT, EraTab.INTIMATE, EraTab.LIFE, EraTab.UTILITY, EraTab.MAGIC)

internal val INTIMATE_TABS = listOf(EraTab.CARESS, EraTab.POSE, EraTab.TOY, EraTab.UTILITY)

private val LABEL_WHITELIST =
    setOf(
        "移动", "移動", "散步", "散歩", "会话", "聊天", "泡茶", "劝酒", "扫除", "料理", "吃饭", "休憩",
        "眺望", "收音机", "采集", "钓鱼", "道具", "日历", "摄像", "查看相册",
        "时间停止可", "时间停止", "催眠发动可", "催眠发动", "舞", "使用魔法",
    )

private val PINNED_ORDER =
    mapOf(
        EraTab.INTERACT to listOf(300, 301, 302, 303, 304, 351, 992, 641, 9072),
        EraTab.INTIMATE to listOf(350, 302, 311, 310, 353),
        EraTab.LIFE to listOf(410, 413, 414, 403, 411, 416),
        EraTab.UTILITY to listOf(999, 400, 604, 405, 605, 355, 995, 996, 10000),
        EraTab.MAGIC to listOf(950, 9512, 666),
    )

internal fun sortByPinnedOrder(
    tab: EraTab,
    items: List<TurnButtonItem>,
): List<TurnButtonItem> {
    val order = PINNED_ORDER[tab].orEmpty().map { it.toString() }
    if (order.isEmpty()) return items
    val byValue = items.groupBy { it.button.value.trim() }
    val head = order.mapNotNull { byValue[it]?.firstOrNull() }
    val headValues = head.map { it.button.value.trim() }.toSet()
    return head + items.filterNot { it.button.value.trim() in headValues }
}

internal fun tabFor(
    label: String,
    value: String,
    intimate: Boolean,
): EraTab? =
    tabForRaw(label, value, intimate)?.let { tab ->
        if (intimate && tab !in INTIMATE_TABS) EraTab.UTILITY else tab
    }

@Suppress("LongMethod")
private fun tabForRaw(
    label: String,
    value: String,
    intimate: Boolean,
): EraTab? {
    val clean = label.trim().removeSurrounding("[", "]").removeSurrounding("［", "］").trim()
    val numericId = value.trim().toIntOrNull()

    if (numericId == null && clean.length <= 1 && clean !in LABEL_WHITELIST) return null
    if (numericId != null && numericId in 1000..1999) return null

    if (intimate && numericId != null && numericId in 0..199) return intimateSubTab(numericId)
    if (intimate) {
        if (listOf("位", "插入", "性交", "骑乘", "后背", "座位", "素股", "口交", "乳交", "手淫", "足交", "侍奉").any {
                clean.contains(it)
            }
        ) {
            return EraTab.POSE
        }
    }

    if (clean.contains("时间停止") || clean.contains("时停")) return EraTab.UTILITY
    if (listOf("魔法", "咏唱", "魔力", "隙间", "催眠").any { clean.contains(it) } && numericId != 996) {
        return EraTab.MAGIC
    }

    val id = numericId
    if (id == null) {
        if (clean !in LABEL_WHITELIST) return null
        return when {
            clean in setOf("会话", "聊天", "泡茶", "劝酒", "舞") -> EraTab.INTERACT
            clean in setOf("扫除", "料理", "吃饭", "休憩", "眺望", "收音机", "采集", "钓鱼") -> EraTab.LIFE
            else -> EraTab.UTILITY
        }
    }

    if (id == 666 || id in 950..982 || id in 9500..9599) return EraTab.MAGIC

    if (intimate && id in 0..199) return intimateSubTab(id)
    if (intimate && (id in 820..826 || id == 9012 || id == 9228 || id == 429)) return intimateSubTab(id)
    if (intimate && id in 300..340) return EraTab.CARESS

    if (id == 400 || id == 405 || id == 604 || id == 605 || id in 460..464 ||
        id == 490 || id == 770 || id == 771 || id == 801 || id in 803..805 ||
        id in 811..812 || id == 816 || id == 991 || id == 993 || id == 995 ||
        id == 996 || id == 998 || id in 10000..10999
    ) {
        return EraTab.UTILITY
    }

    // [302] 邀请同行/解除同行、[303] 约会、[304] 亲吻 归入互动分页（保留 eraTW [302] 身体接触 归亲密）
    val isInteractCmd =
        clean.contains("同行") ||
            (id == 303 && clean.contains("约会")) ||
            (id == 304 && clean.contains("亲吻"))
    if (isInteractCmd) {
        return EraTab.INTERACT
    }

    if (id == 302 || id == 310 || id == 311 || id in 313..323 || id == 350 ||
        id == 312 || id == 353 || id == 354 || id == 356 || id in 820..826 || id == 9012 || id == 9228
    ) {
        return EraTab.INTIMATE
    }

    if (id in 300..301 || id in 303..309 || id in 330..337 || id == 351 ||
        id == 352 || id in 360..365 || id in 600..699 || id == 9000 ||
        id == 9072 || id == 9076 || id == 9101 || id == 992
    ) {
        return EraTab.INTERACT
    }

    if (id in 401..403 || id in 410..421 || id in 425..432 || id == 436 || id in 440..451 ||
        id == 470 || id in 480..484 || id == 495 || id == 496 || id == 415 || id == 417
    ) {
        return EraTab.LIFE
    }

    return EraTab.UTILITY
}

private fun intimateSubTab(id: Int): EraTab =
    when {
        id in 60..139 || id == 9228 -> EraTab.POSE
        id in 40..59 || id in 140..199 || id in 820..826 || id == 9012 || id == 429 -> EraTab.TOY
        else -> EraTab.CARESS
    }

internal val SAVE_SLOT_LABEL =
    Regex("""(\d{4}[/年]\d{1,2}[/月]\d{1,2}|^[-\s—─=＿－]{2,}$|^第\d+日)""")

internal fun looksLikeSaveScreen(items: List<TurnButtonItem>): Boolean {
    if (items.size < 2) return false
    if (items.any { it.label.contains("存档位置") || it.label.contains("读档位置") }) return true
    val slots = items.count { SAVE_SLOT_LABEL.containsMatchIn(it.label) }
    if (slots >= 3) return true
    return slots >= 2 && slots * 2 >= items.size
}
