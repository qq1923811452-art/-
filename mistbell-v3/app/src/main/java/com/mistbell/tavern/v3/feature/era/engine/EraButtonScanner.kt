@file:Suppress("MagicNumber", "LoopWithTooManyJumpStatements", "ReturnCount", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.era.engine

import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import com.mistbell.tavern.v3.feature.era.ui.stripFontLoadFailureText

internal object EraButtonScanner {
    val LEADING_INDEX_REGEX = Regex("""^\s*[\[［(（]\s*\d+\s*[\]］)）]\s*""")
    val BRACKET_NUM_EXTRACT = Regex("""^\s*[\[［]\s*(-?\d+|[A-Za-z])\s*[\]］]""")
    val MULTI_SPACE_OR_PIPE =
        Regex(
            """\t|[|｜│]+|(?=[(\[［＜<]\s*(?:-?\d+|[A-Za-z]|\]))|""" +
                """[\s\u3000]{2,}(?!单程\s*\d+\s*分|\d+\s*分|现在地|現在地)""",
        )
    private val INTERNAL_SPACES = Regex("""[\s\u3000]+""")
    private val INTERNAL_DEBUG_BUTTON_VALUE = Regex("""^__[A-Za-z0-9][A-Za-z0-9_.-]*__(?:[\s:|/\\].*)?$""")

    internal fun isInternalDebugButtonValue(rawValue: String): Boolean = INTERNAL_DEBUG_BUTTON_VALUE.matches(rawValue.trim())

    val TABLE_BORDER_ONLY = Regex("""^[|｜│─━\-=_\\/<>v^■□\s]+$""")

    private const val ASCII_MAP_CHARS = "■□▣▤▥▦▧▨▩─━│┃┌┐└┘├┤┬┴┼|\\/v^<>_∏"
    private const val MAP_TERRAIN_GLYPHS = "森林竹木水山草花石道川湖池岩雪墙壁树樹"
    private val REAL_DEST_LINE =
        Regex("""[\[［]\s*\d{1,4}\s*[\]］]\s*[-－—・:：]\s*[\u4E00-\u9FFF\u3040-\u30FF·・]{2,18}""")
    private val REPEATED_TERRAIN_REGEX =
        Regex("""(森{2,}|林{2,}|木{2,}|竹{2,}|山{2,}|水{2,}|草{2,}|石{2,}|花{2,}|川{2,}|道{2,}|岩{2,}|壁{2,}|墙{2,}|树{2,}|樹{2,})""")

    const val MAX_SCAN_BUTTONS = 300

    val SAVE_ROW = Regex("""\d{4}[/年]\d{1,2}[/月]\d{1,2}|^\s*第\d+日""")
    val SAVE_EMPTY_ROW = Regex("""^[-－―─—=＿\s]{2,}$""")

    private val PAGE_TURN_TOKENS =
        setOf(
            "<", ">", "<<", ">>", "< <", "> >", "＜", "＞", "＜＜", "＞＞",
            "‹", "›", "‹‹", "››", "《", "》",
            "上一页", "下一页", "上页", "下页", "前页", "后页",
            "首页", "尾页", "跳转首页", "跳转尾页", "第一页", "最后一页",
            "前へ", "次へ", "最初へ", "最後へ", "Page Up", "Page Down",
        )

    private val NAV_ONLY_TOKENS =
        PAGE_TURN_TOKENS +
            setOf(
                "返回", "取消", "退出", "结束", "終了", "中止", "离开", "閉じる", "終わる",
                "完成", "确定", "决定", "決定", "戻る", "やめる", "キャンセル",
                "Back", "Cancel", "Exit", "Quit", "Done",
                "设定完毕", "設定完了", "设定结束", "設定終了",
            )

    private val PAGE_FRACTION_REGEX = Regex("""^\d+\s*/\s*\d+$""")
    private val TURN_CLOCK_GUARD = Regex("""[春夏秋冬]之月\s*\d{1,2}\s*日.*\d{1,2}\s*时\s*\d{1,2}\s*分""")

    internal fun hasRepeatedTerrainGlyph(text: String): Boolean = REPEATED_TERRAIN_REGEX.containsMatchIn(text)

    internal fun isTerrainOnlySpam(text: String): Boolean {
        val visible = text.filterNot { it.isWhitespace() }
        if (visible.isEmpty()) return false
        if (hasRepeatedTerrainGlyph(visible)) return true
        if (visible.length >= 3) {
            val top = visible.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
            if (top * 10 >= visible.length * 7 && visible.any { it in MAP_TERRAIN_GLYPHS || it in ASCII_MAP_CHARS }) {
                return true
            }
            if (visible.all { it in MAP_TERRAIN_GLYPHS || it in ASCII_MAP_CHARS }) {
                return true
            }
        }
        return false
    }

    /** 判定一整行是否为 DRAW_MAP 字符画地图画布行（排除 `[ N] - 名称` 真实目的地列表行与开关设置行）。 */
    @Suppress("ComplexCondition", "CyclomaticComplexMethod", "NestedBlockDepth")
    internal fun isAsciiMapCanvasLine(
        lineText: String,
        line: TurnDisplayLine? = null,
    ): Boolean {
        val text = lineText.trim()
        if (text.isEmpty()) return false
        if (REAL_DEST_LINE.containsMatchIn(text)) return false
        if (text.contains("[ON]", ignoreCase = true) ||
            text.contains("[OFF]", ignoreCase = true) ||
            text.contains("［ON］", ignoreCase = true) ||
            text.contains("［OFF］", ignoreCase = true)
        ) {
            return false
        }

        val boxCount = text.count { it in "■□▣▤▥▦▧▨▩─━│┃┌┐└┘├┤┬┴┼∏Π" }
        if (boxCount >= 2) return true
        val frameCount = text.count { it in "|｜│\\/＼／─━■□<>_＿" }
        if (frameCount >= 3) return true
        if (hasRepeatedTerrainGlyph(text)) return true
        val terrainCount = text.count { it in MAP_TERRAIN_GLYPHS }
        if (terrainCount >= 2 && text.any { it in "|｜│\\/＼／■□─━_＿∏Π~ゞ" }) return true

        if (line != null) {
            val buttonEntries = line.entries.filter { it.button != null }
            if (buttonEntries.size >= 2) {
                val allBareDigitButtons =
                    buttonEntries.all { entry ->
                        val stripped = cleanButtonLabel(entry.segments.joinToString("") { it.text }.trim())
                        stripped.isNotEmpty() && stripped.all { it.isDigit() }
                    }
                if (allBareDigitButtons) {
                    val nonButtonText =
                        line.entries.filter { it.button == null }
                            .joinToString("") { e -> e.segments.joinToString("") { it.text } }
                    val meaningfulChars =
                        nonButtonText.count { ch ->
                            (ch.code in 0x4E00..0x9FFF || ch.code in 0x3040..0x30FF) && ch !in MAP_TERRAIN_GLYPHS
                        }
                    if (meaningfulChars < 2) return true
                }
            }
        }
        return false
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "UnusedParameter")
    private fun extractLineButtons(
        line: TurnDisplayLine,
        lineText: String,
        isSaveRow: Boolean,
        isMapCanvasLine: Boolean,
        minGen: Long,
    ): List<TurnButtonItem> {
        val out = ArrayList<TurnButtonItem>()
        for (index in line.entries.indices.reversed()) {
            val entry = line.entries[index]
            val rawBtn = entry.button ?: continue
            if (minGen > 0L && rawBtn.generation in 1 until minGen) continue
            if (isInternalDebugButtonValue(rawBtn.value)) continue

            val ownRaw = entry.segments.joinToString("") { it.text }.trim()
            val ownHadFontError = isFontLoadFailureText(ownRaw)
            val own = stripFontLoadFailureText(ownRaw).trim()
            val strippedOwn = cleanButtonLabel(own)
            if (ownHadFontError && (strippedOwn.isEmpty() || strippedOwn.all { it.isDigit() })) continue
            val isSingleLetterKey =
                strippedOwn.length == 1 && strippedOwn[0].isLetter() &&
                    (own.startsWith("[") || own.startsWith("［"))
            val needTrailingText =
                isSaveRow ||
                    (
                        !isMapCanvasLine &&
                            strippedOwn.isNotEmpty() &&
                            (strippedOwn.all { it.isDigit() } || isSingleLetterKey)
                    )

            val trailingEntries =
                if (needTrailingText) {
                    line.entries
                        .drop(index + 1)
                        .takeWhile { it.button == null }
                } else {
                    emptyList()
                }

            var dropBecauseFontError = false
            val rawLabel =
                if (needTrailingText) {
                    val tailOriginal =
                        trailingEntries
                            .joinToString("") { next ->
                                next.segments.joinToString("") { seg -> seg.text }
                            }
                            .trim()
                    val tailHadFontError = isFontLoadFailureText(tailOriginal)
                    val tailRaw = stripFontLoadFailureText(tailOriginal)
                    val tail =
                        if (isSaveRow) {
                            tailRaw
                        } else {
                            tailRaw.split(MULTI_SPACE_OR_PIPE)
                                .firstOrNull()?.trim().orEmpty()
                        }
                    val cleanedTail =
                        tail.trimStart('|', '｜', '│', '─', '-', '－', '—', ':', '：', ' ')
                            .trimEnd('|', '｜', '│', ' ')
                            .replace(INTERNAL_SPACES, " ")
                    val isBareIndex = strippedOwn.all { it.isDigit() } || isSingleLetterKey
                    if (tailHadFontError && cleanedTail.isEmpty() && isBareIndex) {
                        dropBecauseFontError = true
                    }
                    val artCount = cleanedTail.count { it in ASCII_MAP_CHARS }
                    val isPureDividerOrArt =
                        cleanedTail.isEmpty() ||
                            TABLE_BORDER_ONLY.matches(cleanedTail) ||
                            isTerrainOnlySpam(cleanedTail) ||
                            (artCount >= 2 && cleanedTail.length <= 16) ||
                            cleanedTail.startsWith(">__") ||
                            cleanedTail.startsWith("||")
                    if (isSaveRow) {
                        (own + " " + tail).trim()
                    } else if (isPureDividerOrArt) {
                        own
                    } else {
                        (own + " " + cleanedTail).trim()
                    }
                } else {
                    own
                }
            if (dropBecauseFontError) continue

            val entryColor = entry.segments.firstNotNullOfOrNull { it.color }
            val trailColor =
                trailingEntries
                    .flatMap { it.segments }
                    .firstNotNullOfOrNull { it.color }
            val itemColor = entryColor ?: trailColor

            val bracketNum =
                BRACKET_NUM_EXTRACT.find(own)?.groupValues?.getOrNull(1)
                    ?: BRACKET_NUM_EXTRACT.find(rawLabel)?.groupValues?.getOrNull(1)
            val curVal = rawBtn.value.trim()
            val fixedBtn =
                if (bracketNum != null && (curVal.isEmpty() || (curVal == "0" && bracketNum != "0"))) {
                    rawBtn.copy(value = bracketNum)
                } else {
                    rawBtn
                }

            val finalLabel = cleanButtonLabel(rawLabel)
            if (finalLabel.isNotEmpty() && !isFontLoadFailureText(finalLabel)) {
                out += TurnButtonItem(label = finalLabel, button = fixedBtn, color = itemColor)
            }
        }
        return out
    }

    fun scan(
        lines: List<TurnDisplayLine>,
        stopAtUid: Long,
    ): ArrayList<TurnButtonItem> {
        val found = ArrayList<TurnButtonItem>()
        var newestPositiveGen = 0L

        scan@ for (line in lines.asReversed()) {
            if (stopAtUid > 0L && line.uid <= stopAtUid) break@scan

            val linePositiveGens =
                line.entries.mapNotNull { e -> e.button?.generation?.takeIf { it > 0L } }
            if (linePositiveGens.isNotEmpty()) {
                val lineMaxGen = linePositiveGens.maxOrNull() ?: 0L
                if (newestPositiveGen == 0L) {
                    newestPositiveGen = lineMaxGen
                } else if (lineMaxGen < newestPositiveGen) {
                    break@scan
                }
            }

            val lineText =
                line.entries.joinToString("") { next ->
                    next.segments.joinToString("") { seg -> seg.text }
                }
            val bareLine = lineText.replace(LEADING_INDEX_REGEX, "").trim()
            val isSaveRow = SAVE_ROW.containsMatchIn(lineText) || SAVE_EMPTY_ROW.matches(bareLine)
            val isMapCanvasLine = !isSaveRow && isAsciiMapCanvasLine(lineText, line)

            found += extractLineButtons(line, lineText, isSaveRow, isMapCanvasLine, newestPositiveGen)
            if (found.size >= MAX_SCAN_BUTTONS) break@scan
        }
        if (found.isEmpty()) return found
        val newestGen = found.maxOf { it.button.generation }
        return if (newestGen > 0L) {
            ArrayList(found.filter { it.button.generation == newestGen || it.button.generation <= 0L })
        } else {
            found
        }
    }

    private fun stripNavBrackets(raw: String): String =
        raw.trim()
            .removeSurrounding("[", "]")
            .removeSurrounding("［", "］")
            .removeSurrounding("【", "】")
            .trim()

    private fun isPageTurnButton(label: String): Boolean {
        val core = stripNavBrackets(label)
        if (core in PAGE_TURN_TOKENS) return true
        return core.contains("上一页") || core.contains("下一页") ||
            core.contains("跳转首页") || core.contains("跳转尾页")
    }

    private fun isNavOnlyButton(label: String): Boolean {
        val core = stripNavBrackets(label)
        if (core in NAV_ONLY_TOKENS || PAGE_FRACTION_REGEX.matches(core)) return true
        return isPageTurnButton(label) ||
            core.contains("设定完毕") || core.contains("設定完了") ||
            core.contains("回到标题") || core.contains("返回标题") ||
            core.contains("退出设定") || core.contains("返回上级")
    }

    /** 仅当当前扫出的按钮全为导航/翻页键且包含翻页键（0个正文选项）时，才判定发生局部刷新截断。 */
    fun needsPartialRefreshRecovery(batch: List<TurnButtonItem>): Boolean =
        batch.isNotEmpty() &&
            batch.any { isPageTurnButton(it.label) } &&
            batch.all { isNavOnlyButton(it.label) }

    /**
     * 找回被翻页局部刷新截断的同屏主体选项世代：
     * 倒序跳过仅含导航键的局部刷新世代，命中最近一个含主体选项的世代后收完即停，绝不越过 Act_COM / 时钟头。
     */
    @Suppress("CyclomaticComplexMethod")
    fun scanRecoveringPartialRefresh(
        lines: List<TurnDisplayLine>,
        latestNavBatch: List<TurnButtonItem>,
    ): ArrayList<TurnButtonItem> {
        val recovered = ArrayList<TurnButtonItem>()
        var foundContent = false
        var contentGen = 0L

        scan@ for (line in lines.asReversed()) {
            val lineText =
                line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            if (lineText.contains("Act_COM", ignoreCase = true) || TURN_CLOCK_GUARD.containsMatchIn(lineText)) {
                break@scan
            }
            val lineGens = line.entries.mapNotNull { e -> e.button?.generation?.takeIf { it > 0L } }
            val lineMaxGen = lineGens.maxOrNull() ?: 0L
            if (foundContent && contentGen > 0L && lineMaxGen in 1 until contentGen) {
                break@scan
            }
            if (line.entries.none { it.button != null }) continue

            val bareLine = lineText.replace(LEADING_INDEX_REGEX, "").trim()
            val isSaveRow = SAVE_ROW.containsMatchIn(lineText) || SAVE_EMPTY_ROW.matches(bareLine)
            val isMapCanvasLine = !isSaveRow && isAsciiMapCanvasLine(lineText, line)
            val lineItems =
                extractLineButtons(
                    line,
                    lineText,
                    isSaveRow,
                    isMapCanvasLine,
                    if (foundContent) contentGen else 0L,
                )

            if (!foundContent) {
                val hasContentBtn = lineItems.any { !isNavOnlyButton(it.label) }
                if (hasContentBtn) {
                    foundContent = true
                    contentGen = lineMaxGen
                    recovered += lineItems
                }
            } else {
                recovered += lineItems
            }
            if (recovered.size >= MAX_SCAN_BUTTONS) break@scan
        }

        if (recovered.isEmpty()) return ArrayList(latestNavBatch)
        val merged = ArrayList<TurnButtonItem>(latestNavBatch.size + recovered.size)
        merged += latestNavBatch
        merged += recovered
        return merged
    }
}

internal data class TurnButtonItem(
    val label: String,
    val button: TurnButton,
    val color: String? = null,
)

private val BARE_BRACKET_TOKEN = Regex("""^\s*[\[［(（]\s*(-?\d+|[A-Za-z])\s*[\]］)）]\s*$""")
private val BUTTON_NUMBER_PREFIX = Regex("""^\s*[\[［(（]\s*(?:-?\d+|[A-Za-z])\s*[\]］)）]\s*[-－—・:：]?\s*""")
private val BUTTON_NUMBER_SUFFIX = Regex("""\s*[\[［(（]\s*-?\d+\s*[\]］)）]\s*$""")

internal fun cleanButtonLabel(raw: String): String {
    val trimmed = raw.trim()
    BARE_BRACKET_TOKEN.matchEntire(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
    return trimmed
        .replace(BUTTON_NUMBER_PREFIX, "")
        .replace(BUTTON_NUMBER_SUFFIX, "")
        .trim()
        .ifEmpty { trimmed }
}
