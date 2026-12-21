@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.cleanButtonLabel
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.filterOutProtocolLines
import com.mistbell.tavern.v3.feature.era.ui.isEngineProtocolLine

internal val LEADING_OPTION_PREFIX = Regex("""^\s*[\[［(（]\s*-?\d+\s*[\]］)）]""")
internal val PLAIN_DASH_ENTRY =
    Regex("""[\[［]\s*(\d{1,4})\s*[\]］]\s*[-－—・:：]\s*([^\[\]［］\n\t]{1,24}?)(?=\s{2,}|\t|[\[［]|$)""")
internal val PLAIN_BRACKET_ENTRY =
    Regex("""[\[［]\s*(\d{1,4})\s*[\]］]\s*(?:[-－—・:：]\s*)?([^\[\]［］\n\t]{1,24}?)(?=\s{2,}|\t|[\[［]|$)""")
internal val PLAIN_EXIT_NAV_ENTRY =
    Regex("""[\[［]\s*(1100|999|9999)\s*[\]］]\s*(?:[-－—・:：]\s*)?([^\[\]［］\n\t|｜│]{1,12}?)(?=\s{2,}|\t|[\[［|｜│]|$)""")

internal val STAT_READOUT_LABEL = Regex("""^.+?[:：]\s*(?:[A-Za-z]\s*)?\d+\s*$""")

/** 识别翻页/返回/完成/跳转等导航类按钮，统一收归底部导航栏 */
internal fun isAdaptiveMenuNavButton(
    label: String,
    value: String,
): Boolean {
    val v = value.trim()
    val l = label.trim()
    val core =
        l.removeSurrounding("[", "]")
            .removeSurrounding("［", "］")
            .removeSurrounding("【", "】")
            .trim()
    val isReturnHome = l.contains("归途") || l.contains("帰路") || l.contains("回家")
    if (v == "999" && isReturnHome) return false
    if (v in setOf("999", "9999", "-1")) return true
    if (core in
        setOf(
            "<", ">", "＜", "＞",
            "《", "》", "《》", "<<", ">>", "< <", "> >", "＜＜", "＞＞",
            "‹", "›", "‹‹", "››", "完成", "确定", "决定", "決定", "返回", "取消",
            "退出", "结束", "終了", "中止", "离开", "閉じる", "終わる",
            "前へ", "次へ", "戻る", "最初へ", "最後へ", "やめる", "キャンセル",
            "上一页", "下一页", "上页", "下页", "前页", "后页",
            "首页", "尾页", "跳转首页", "跳转尾页", "第一页", "最后一页",
            "Page Up", "Page Down", "Back", "Cancel", "Exit", "Quit", "Done",
        )
    ) {
        return true
    }
    return l.contains("设定完毕") || l.contains("設定完了") ||
        l.contains("上一页") || l.contains("下一页") ||
        l.contains("跳转首页") || l.contains("跳转尾页") ||
        l.contains("回到标题") || l.contains("返回标题") ||
        l.contains("结束设定") || l.contains("设定结束") || l.contains("設定終了") ||
        l.contains("返回上级") ||
        l.contains("退出设定") || l.contains("退出菜单") ||
        l.contains("退出选择")
}

internal fun isDimButtonColor(color: Color): Boolean {
    val maxC = maxOf(color.red, color.green, color.blue)
    val minC = minOf(color.red, color.green, color.blue)
    val luma = 0.299f * color.red + 0.587f * color.green + 0.114f * color.blue
    return (maxC - minC) < 0.12f && luma < 0.58f
}

internal fun isVividButtonColor(color: Color): Boolean {
    val maxC = maxOf(color.red, color.green, color.blue)
    val minC = minOf(color.red, color.green, color.blue)
    return (maxC - minC) >= 0.15f && maxC >= 0.45f
}

internal fun parseHexColor(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    return runCatching {
        val clean = hex.trim().removePrefix("#")
        val argb =
            when (clean.length) {
                6 -> 0xFF000000L or clean.toLong(16)
                8 -> clean.toLong(16)
                else -> return null
            }
        Color(argb.toInt())
    }.getOrNull()
}

internal fun isNocturnal(hud: EraHud): Boolean {
    val period = hud.period ?: return false
    return period.contains("夜") ||
        period.contains("凌晨") ||
        period.contains("未明") ||
        period == "丑时" ||
        period == "寅时"
}

internal fun meaningfulChars(text: String): Int =
    text.count { ch -> ch.isLetterOrDigit() || ch.code in 0x4E00..0x9FFF || ch.code in 0x3040..0x30FF }

internal val DIVIDER_LINE = Regex("""^[\s=\-─━*·□■—_+＋|｜＝－～~]+$""")

internal val SAVE_NAV_LABELS =
    setOf(
        "上一页", "下一页", "上页", "下页", "前页", "后页", "返回", "取消", "回到标题", "回标题",
        "前へ", "次へ", "戻る", "上へ", "下へ", "キャンセル", "ページアップ", "ページダウン",
        "Page Up", "Page Down", "Back", "Cancel",
    )

private val SAVE_MODE_LABELS =
    setOf("存档", "读档", "删档", "注释存档", "保存", "读取", "删除", "セーブ", "ロード")

private val SAVE_EXIT_LABELS =
    setOf("EXIT", "ＥＸＩＴ", "返回", "取消", "退出", "关闭", "戻る", "やめる", "キャンセル", "回到标题", "回标题")

internal fun normalizeSaveControlLabel(raw: String): String =
    raw.replace(" ", "")
        .replace("\u3000", "")
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

internal fun String.isSaveModeTab(): Boolean = normalizeSaveControlLabel(this) in SAVE_MODE_LABELS

internal fun String.isSaveExit(): Boolean = normalizeSaveControlLabel(this).uppercase() in SAVE_EXIT_LABELS

internal fun String.isSavePageArrow(): Boolean {
    val norm = normalizeSaveControlLabel(this)
    if (norm in SAVE_NAV_LABELS && !isSaveExit()) return true
    return norm.isNotEmpty() && norm.all { it in "<>＜＞‹›《》" }
}

internal fun String.isSaveNav(): Boolean = isSavePageArrow() || isSaveExit() || isSaveModeTab()

internal fun extractSaveHeaderText(lines: List<TurnDisplayLine>): String {
    for (line in lines.takeLast(80).asReversed()) {
        val txt = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
        if (txt.contains("请选择要") || txt.contains("存档位置") || txt.contains("读档位置")) {
            return txt
        }
    }
    return "存档管理"
}

internal fun isDebugDivider(text: String): Boolean {
    if (text.contains("Act_COM", ignoreCase = true)) return true
    if (text.startsWith("□") || text.startsWith("■") || text.startsWith("★")) return false
    val equals = text.count { it == '=' }
    if (equals >= 3 && equals * 3 >= text.length) return true
    val rails = text.count { it == '-' || it == '─' || it == '━' || it == '=' }
    return rails >= 6 && rails * 2 >= text.length
}

internal fun isAsciiMapArtLine(text: String): Boolean {
    if (text.contains("「") || text.contains("」") || text.contains("『") || text.contains("』")) return false
    if (com.mistbell.tavern.v3.feature.era.engine.EraButtonScanner.hasRepeatedTerrainGlyph(text)) return true
    val trimmed = text.trim()
    val meaningful = meaningfulChars(trimmed)
    val looksLikeInfoOrHeader =
        meaningful >= 2 &&
            (
                trimmed.startsWith("□") || trimmed.startsWith("■") || trimmed.startsWith("★") ||
                    trimmed.contains("：") || trimmed.contains(":") ||
                    trimmed.contains("（") || trimmed.contains("(") ||
                    trimmed.contains("/")
            )
    val terrainCount = trimmed.count { it in "森林竹木水山草花石道" }
    if (terrainCount >= 5) return true
    val mapCornerCount = trimmed.count { it in "┌┐└┘├┤┬┴┼▣▤▥▦▧▨▩∏Π" }
    val boxCount = trimmed.count { it in "■□─━│┃┌┐└┘├┤┬┴┼▣▤▥▦▧▨▩∏Π" }
    val asciiSymbols = trimmed.count { it in "|｜│\\/＼／∏Πゞ~～_＿+-*" }
    if (terrainCount >= 2 && (boxCount >= 1 || asciiSymbols >= 2)) return true
    if (looksLikeInfoOrHeader && mapCornerCount == 0 && terrainCount < 2) return false
    if (mapCornerCount >= 2 && meaningful < 6) return true
    if (boxCount >= 4 && meaningful < 4) return true
    return false
}

internal val STATUS_HINTS =
    listOf(
        "之月", "气温", "法力", "饥饿值", "行动", "体(", "气(", "法(", "酒(", "精(", "显示人数",
        "存档位置", "读档位置", "<上回指令", "上回指令", "好感度", "信赖度", "欲求不满", "情緒", "情绪",
    )

internal val KOJO_NON_STORY_PREFIXES =
    listOf(
        "现在位置", "現在位置", "体力(", "你 体(", "同行中:", "同室:", "【上半身】", "【下半身】",
        "工作情报:", "差分[", "快感槽:", "所持金", "【", "◈", "▸", "──", "══", "<时间停止", "<疲劳", "<要睡眠",
        "警告", "(无法显示", "Now Loading",
    )

internal fun extractSpokenDialogueLines(lines: List<TurnDisplayLine>): List<TurnDisplayLine> =
    lines.filter { line ->
        if (line.entries.any { it.button != null }) return@filter false
        val text =
            line.entries.joinToString("") { entry -> entry.segments.joinToString("") { it.text } }.trim()
        if (text.isEmpty() || meaningfulChars(text) < 2) return@filter false
        if (isEngineProtocolLine(text) || com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(text)) {
            return@filter false
        }
        val hasSpeechQuotes =
            (text.contains("「") && text.contains("」")) ||
                (text.contains("『") && text.contains("』")) ||
                (text.contains("“") && text.contains("”"))
        if (!hasSpeechQuotes) return@filter false
        if (STATUS_HINTS.any { text.contains(it) }) return@filter false
        true
    }

private val SHOP_RECEIPT_HINTS =
    listOf("剩余所持金", "已购入【", "已批量购入【", "★ 已购入", "▸ 已购入", "▸ 已批量购入", "▸ 已兑换", "▸ 已卖出")

private fun isShopReceiptLine(text: String): Boolean = SHOP_RECEIPT_HINTS.any { text.contains(it) }

/**
 * 提取完整口上剧情行（同时保留对白「…」与口上旁白叙述，严格剔除 HUD/按钮/分隔线/系统提示）。
 */
internal fun extractKojoStoryLines(lines: List<TurnDisplayLine>): List<TurnDisplayLine> =
    lines.filter { line ->
        if (line.entries.any { it.button != null }) return@filter false
        val text =
            line.entries.joinToString("") { entry -> entry.segments.joinToString("") { it.text } }.trim()
        if (text.isEmpty() || meaningfulChars(text) < 3) return@filter false
        if (isEngineProtocolLine(text) || com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(text)) {
            return@filter false
        }
        if (DIVIDER_LINE.matches(text) || isDebugDivider(text) || isAsciiMapArtLine(text)) {
            return@filter false
        }
        if (LEADING_OPTION_PREFIX.containsMatchIn(text)) return@filter false
        if (STATUS_HINTS.any { text.contains(it) }) return@filter false
        if (KOJO_NON_STORY_PREFIXES.any { text.startsWith(it) }) return@filter false
        if (isShopReceiptLine(text)) return@filter false
        if (text.contains("好感度") && text.contains("信赖度")) return@filter false
        if (text.startsWith("情绪:") || text.startsWith("情緒:")) return@filter false
        val hasSpeechQuotes =
            (text.contains("「") && text.contains("」")) ||
                (text.contains("『") && text.contains("』")) ||
                (text.contains("“") && text.contains("”"))
        val looksLikeNarration =
            text.length >= 6 &&
                !text.contains("│") &&
                !text.contains("｜") &&
                (
                    text.endsWith("。") || text.endsWith("！") || text.endsWith("？") ||
                        text.endsWith("…") || text.endsWith("♪") || text.endsWith("♥") ||
                        text.contains("，") || text.contains("、") || text.contains("……")
                )
        hasSpeechQuotes || looksLikeNarration
    }

/** 从纯文本行中合成 `[ 1] - 灵梦` 等角色/选项卡片 */
@Suppress("ComplexCondition")
internal fun synthesizePlainTextMenuItems(
    lines: List<TurnDisplayLine>,
    minValidLineUid: Long,
    existing: List<TurnButtonItem>,
    generation: Long,
): List<TurnButtonItem> {
    if (lines.isEmpty()) return emptyList()
    val afterMark = if (minValidLineUid > 0L) lines.filter { it.uid > minValidLineUid } else emptyList()
    val source = if (afterMark.size >= 2) afterMark else lines.takeLast(60)
    val existingValues = existing.map { it.button.value.trim() }.toSet()
    val onlyNavButtons = existing.isNotEmpty() && existing.all { isAdaptiveMenuNavButton(it.label, it.button.value) }
    val regex = if (onlyNavButtons) PLAIN_BRACKET_ENTRY else PLAIN_DASH_ENTRY

    val out = ArrayList<TurnButtonItem>()
    val seenValues = HashSet<String>(existingValues)
    var hasSynthesizedExit = false

    for (line in source) {
        val rawText = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
        if (rawText.isEmpty() ||
            isEngineProtocolLine(rawText) ||
            com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(rawText) ||
            rawText.startsWith("警告") ||
            rawText.startsWith("(无法显示") ||
            rawText.contains(".ERB", ignoreCase = true) ||
            rawText.contains(".csv", ignoreCase = true) ||
            rawText.contains("「") ||
            rawText.contains("」")
        ) {
            continue
        }
        if (Regex("""^\[\d{2}:\d{2}:""").containsMatchIn(rawText)) continue
        val lineColor = line.entries.firstNotNullOfOrNull { e -> e.segments.firstNotNullOfOrNull { it.color } }

        for (exitMatch in PLAIN_EXIT_NAV_ENTRY.findAll(rawText)) {
            val exitNum = exitMatch.groupValues[1].trim()
            val exitLabel = exitMatch.groupValues[2].trim().trimEnd('|', '｜', '│', ' ').trim()
            if (exitNum.isEmpty() || exitLabel.isEmpty()) continue
            if (!isAdaptiveMenuNavButton(exitLabel, exitNum)) continue
            if (!seenValues.add(exitNum)) continue
            out +=
                TurnButtonItem(
                    label = exitLabel,
                    button = TurnButton(value = exitNum, isInteger = true, generation = generation),
                    color = lineColor,
                )
            hasSynthesizedExit = true
        }

        for (m in regex.findAll(rawText)) {
            val num = m.groupValues[1].trim()
            val name = m.groupValues[2].trim().trimEnd('|', '｜', '│', ' ').trim()
            if (num.isEmpty() || name.isEmpty() || name.all { it.isDigit() || it in "|-+=." }) continue
            if (isAdaptiveMenuNavButton(name, num)) continue
            if (!seenValues.add(num)) continue
            out +=
                TurnButtonItem(
                    label = name,
                    button = TurnButton(value = num, isInteger = true, generation = generation),
                    color = lineColor,
                )
        }
    }
    return if (out.size >= 2 || onlyNavButtons || hasSynthesizedExit) out else emptyList()
}

internal data class EraScriptTreeChild(
    val prefix: String,
    val label: String,
    val button: TurnButton? = null,
    val color: String? = null,
)

internal data class EraScriptTreeGroup(
    val headerItem: TurnButtonItem,
    val children: List<EraScriptTreeChild>,
)

private val SCRIPT_TREE_CHILD_REGEX = Regex("""^\s*(?:[│┃|]\s*)?([├└┣┗┠┖])[─━\-]?\s*(.+)$""")

internal fun isScriptTreeChildLine(rawText: String): Boolean = SCRIPT_TREE_CHILD_REGEX.matches(rawText.trimEnd())

/**
 * 解析角色剧本页的树状结构：将「[N] 角色名」与其下方紧跟的「├ / └ 剧本名」归组。
 */
internal fun extractScriptTreeGroups(
    lines: List<TurnDisplayLine>,
    minValidLineUid: Long,
    generation: Long,
): List<EraScriptTreeGroup> {
    if (lines.isEmpty()) return emptyList()
    val afterMark = if (minValidLineUid > 0L) lines.filter { it.uid > minValidLineUid } else emptyList()
    val source = if (afterMark.size >= 2) afterMark else lines.takeLast(80)

    val treeLineCount =
        source.count { line ->
            val raw = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            isScriptTreeChildLine(raw)
        }
    if (treeLineCount < 2) return emptyList()

    val groups = ArrayList<Pair<TurnButtonItem, MutableList<EraScriptTreeChild>>>()
    var current: Pair<TurnButtonItem, MutableList<EraScriptTreeChild>>? = null
    val seenHeaderValues = HashSet<String>()

    for (line in source) {
        val rawText = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trimEnd()
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(trimmed)) continue

        val childMatch = SCRIPT_TREE_CHILD_REGEX.matchEntire(rawText)
        if (childMatch != null) {
            val active = current ?: continue
            val glyph = if (childMatch.groupValues[1] in setOf("└", "┗", "┖")) "└" else "├"
            val childText = childMatch.groupValues[2].trim()
            if (childText.isNotEmpty()) {
                val childBtn = line.entries.firstOrNull { it.button != null }?.button
                val childColor =
                    line.entries
                        .flatMap { it.segments }
                        .firstOrNull { it.text.trim().isNotEmpty() && it.color != null }
                        ?.color
                active.second += EraScriptTreeChild(glyph, childText, childBtn, childColor)
            }
            continue
        }

        if (DIVIDER_LINE.matches(trimmed) || isDebugDivider(trimmed)) {
            current = null
            continue
        }

        val buttonEntries = line.entries.filter { it.button != null }
        val nonNavButtons =
            buttonEntries.mapNotNull { entry ->
                val btn = entry.button ?: return@mapNotNull null
                val own = entry.segments.joinToString("") { it.text }.trim()
                val label = cleanButtonLabel(own)
                if (label.isEmpty() || isAdaptiveMenuNavButton(label, btn.value)) return@mapNotNull null
                TurnButtonItem(
                    label = label,
                    button = btn,
                    color = entry.segments.firstNotNullOfOrNull { it.color },
                )
            }

        if (nonNavButtons.size == 1) {
            val item = nonNavButtons.first()
            val v = item.button.value.trim()
            if (seenHeaderValues.add(v)) {
                current = item to ArrayList()
                groups += current
            }
            continue
        }

        if (buttonEntries.isEmpty()) {
            val plain = PLAIN_BRACKET_ENTRY.find(trimmed)
            if (plain != null) {
                val num = plain.groupValues[1].trim()
                val name = plain.groupValues[2].trim().trimEnd('|', '｜', '│', ' ').trim()
                if (num.isNotEmpty() && name.isNotEmpty() &&
                    !isAdaptiveMenuNavButton(name, num) && seenHeaderValues.add(num)
                ) {
                    val color = line.entries.firstNotNullOfOrNull { e -> e.segments.firstNotNullOfOrNull { it.color } }
                    val item =
                        TurnButtonItem(
                            label = name,
                            button = TurnButton(value = num, isInteger = true, generation = generation),
                            color = color,
                        )
                    current = item to ArrayList()
                    groups += current
                    continue
                }
            }
        }

        if (current != null && current.second.isNotEmpty()) {
            current = null
        }
    }

    if (groups.none { it.second.isNotEmpty() }) return emptyList()
    return groups.map { EraScriptTreeGroup(it.first, it.second) }
}

internal fun extractTurnRichContextLines(
    lines: List<TurnDisplayLine>,
    minValidLineUid: Long,
    hasSynthesizedTextItems: Boolean = false,
    hasScriptTree: Boolean = false,
): List<TurnDisplayLine> {
    if (lines.isEmpty()) return emptyList()
    val cleanLines = filterOutProtocolLines(lines)
    val afterMark = if (minValidLineUid > 0L) cleanLines.filter { it.uid > minValidLineUid } else emptyList()
    val source = if (afterMark.size >= 2) afterMark else cleanLines.takeLast(260)
    return source.filter { line ->
        val rawText =
            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
        if (rawText.isEmpty() || meaningfulChars(rawText) < 2) return@filter false
        if (isEngineProtocolLine(rawText) || com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(rawText)) {
            return@filter false
        }
        if (rawText.all { it.isDigit() || it.isWhitespace() }) return@filter false
        if (DIVIDER_LINE.matches(rawText) || isDebugDivider(rawText) || isAsciiMapArtLine(rawText)) return@filter false
        if (rawText.startsWith("警告") || rawText.startsWith("(无法显示") || rawText.contains("字典加载完毕")) {
            return@filter false
        }
        val allButtons = line.entries.isNotEmpty() && line.entries.all { it.button != null }
        if (allButtons) return@filter false
        if (LEADING_OPTION_PREFIX.containsMatchIn(rawText)) return@filter false
        if (hasSynthesizedTextItems && PLAIN_DASH_ENTRY.containsMatchIn(rawText)) return@filter false
        if (hasScriptTree && isScriptTreeChildLine(rawText)) return@filter false
        true
    }.takeLast(260)
}

internal fun detectAdaptiveMenuTitle(
    contextLines: List<TurnDisplayLine>,
    items: List<TurnButtonItem>,
    titleLike: Boolean,
): String {
    if (titleLike) return "◈ 游戏标题"
    val joined =
        contextLines.joinToString("\n") { line ->
            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
        }
    return when {
        joined.contains("居場所察知") || joined.contains("居场所察知") || joined.contains("幻想乡寻人") ->
            "◈ 幻想乡寻人"
        joined.contains("可以设定住处") || joined.contains("想住在哪里呢") ||
            (items.any { it.button.value.trim() == "1999" } && items.any { it.button.value.trim() == "2000" }) ->
            "◈ 选择住处"
        joined.contains("自定义你的角色") || items.any { it.label.contains("设定完毕") } -> "◈ 角色自定义"
        items.any { it.label.contains("魔法DLC") || it.label.contains("实用设置") } -> "◈ 开局补丁与DLC设定"
        joined.contains("身体情报") || joined.contains("陷落状态") || joined.contains("服装&能力") ||
            items.any { it.label.contains("身体情报") || it.label.contains("陷落状态") } -> "◈ 角色状态与情报"
        joined.contains("口上") || joined.contains("剧本") || items.any { it.label.contains("跳转首页") } -> "◈ 角色剧本设定"
        (joined.contains("魔法") && !joined.contains("魔法之森")) ||
            items.any { it.label.contains("魔法") && !it.label.contains("魔法之森") } ->
            "◈ 魔法与秘术设定"
        joined.contains("BOSS 房") || joined.contains("BOSS房") ||
            joined.contains("无限木桩") || joined.contains("木桩") ||
            items.any { it.label.contains("BOSS 房") || it.label.contains("BOSS房") || it.label.contains("木桩") } ->
            "◈ BOSS 房"
        joined.contains("商店") || joined.contains("商城") || joined.contains("兑换所") ||
            joined.contains("补给站") || joined.contains("SHOP", ignoreCase = true) ->
            "◈ 补给商店"
        joined.contains("能力") || joined.contains("素质") -> "◈ 能力与属性菜单"
        joined.contains("CONFIG") || items.any { it.label.contains("设定") } -> "◈ 系统设定菜单"
        else -> "◈ 选项菜单"
    }
}

internal fun cleanStoryLines(lines: List<TurnDisplayLine>): List<TurnDisplayLine> =
    filterOutProtocolLines(lines).filter { line ->
        val text =
            line.entries.joinToString("") { entry -> entry.segments.joinToString("") { it.text } }.trim()
        if (text.isEmpty()) return@filter false
        if (isEngineProtocolLine(text) || com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText(text)) {
            return@filter false
        }
        if (meaningfulChars(text) < 2) return@filter false
        if (DIVIDER_LINE.matches(text)) return@filter false
        if (isDebugDivider(text)) return@filter false
        if (isAsciiMapArtLine(text)) return@filter false
        if (isRepeatedGlyphs(text)) return@filter false
        if (STATUS_HINTS.any { text.contains(it) }) return@filter false
        if (line.entries.isNotEmpty() && line.entries.all { it.button != null }) return@filter false
        meaningfulChars(text) >= 2
    }

internal fun isRepeatedGlyphs(text: String): Boolean {
    val visible = text.filterNot { it.isWhitespace() }
    if (visible.length < 4) return false
    val top = visible.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
    return top * 10 >= visible.length * 7
}
