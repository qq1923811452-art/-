@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
    "TooManyFunctions",
    "MatchingDeclarationName",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.engine.EraButtonScanner
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.cleanButtonLabel

internal data class RegionMeta(val tag: String, val accent: Color)

internal data class MapDestinationParseResult(
    val destinations: List<TurnButtonItem>,
    val hasAsciiTiles: Boolean,
)

internal data class MistbellMapSnapshot(
    val curMapId: Int,
    val curRoomId: Int,
    val curPlaceName: String,
    val isIndoor: Boolean,
    val localItems: List<TurnButtonItem>,
    val outdoorItems: List<TurnButtonItem> = emptyList(),
    val worldItems: List<TurnButtonItem>,
    val detourBtn: TurnButtonItem? = null,
    val whereBtn: TurnButtonItem? = null,
    val dirtBtn: TurnButtonItem? = null,
    val dismissCompanionBtn: TurnButtonItem? = null,
    val privateRoomBtn: TurnButtonItem?,
    val goHomeBtn: TurnButtonItem?,
    val cancelBtn: TurnButtonItem?,
    val lockedReason: String? = null,
    val escapeCode: String? = null,
)

private fun rawLineText(line: TurnDisplayLine): String =
    line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()

/** 检测当前回合是否处于 @MBMAP 统一地图协议画面（供 EraScreenKind 100% 锁定 MOVE_LOCAL）。 */
internal fun hasMistbellMapProtocol(lines: List<TurnDisplayLine>): Boolean {
    val tail = lines.takeLast(320)
    val beginIdx = tail.indexOfLast { rawLineText(it).startsWith("@MBMAP|BEGIN|") }
    if (beginIdx < 0) return false
    for (i in (beginIdx + 1) until tail.size) {
        val t = rawLineText(tail[i])
        if (t.contains("Act_COM", ignoreCase = true) ||
            t.startsWith("@MBMAP|EXIT|") ||
            t.startsWith("@MBMAP|ARRIVED|")
        ) {
            return false
        }
    }
    return true
}

/** 读取跨区/归途落地后引擎发出的真实房间名（@MBMAP|ARRIVED|mapId|roomId|name）。 */
internal fun extractLatestArrivedPlace(lines: List<TurnDisplayLine>): Pair<Long, String>? {
    for (line in lines.takeLast(60).asReversed()) {
        val txt = rawLineText(line)
        if (!txt.startsWith("@MBMAP|ARRIVED|")) continue
        val name = txt.split('|').getOrNull(4)?.trim().orEmpty()
        if (name.isNotEmpty() && name != "不明" && !name.contains("途中")) {
            return line.uid to name
        }
    }
    return null
}

/** 解析 @MBMAP 统一地图协议（一次拿到本区域全部房间 + 12 个跨区域大地图）。 */

internal fun parseMistbellMapProtocol(
    lines: List<TurnDisplayLine>,
    minValidLineUid: Long,
): MistbellMapSnapshot? {
    if (lines.isEmpty()) return null
    val afterMark = if (minValidLineUid > 0L) lines.filter { it.uid > minValidLineUid } else emptyList()
    val slice = if (afterMark.isNotEmpty()) afterMark else lines.takeLast(320)

    // 先检查是否返回了状态锁提示（仅采纳当前回合新输出，绝不跨回合残留旧锁）
    val lockIdx = slice.indexOfLast { rawLineText(it).startsWith("@MBMAP|LOCKED|") }
    val beginIdx = slice.indexOfLast { rawLineText(it).startsWith("@MBMAP|BEGIN|") }
    val lockIsFresh = lockIdx >= 0 && (minValidLineUid <= 0L || slice[lockIdx].uid > minValidLineUid)
    if (lockIsFresh && lockIdx > beginIdx) {
        val parts = rawLineText(slice[lockIdx]).split('|')
        return MistbellMapSnapshot(
            curMapId = -1,
            curRoomId = -1,
            curPlaceName = "",
            isIndoor = false,
            localItems = emptyList(),
            worldItems = emptyList(),
            detourBtn = null,
            dismissCompanionBtn = null,
            privateRoomBtn = null,
            goHomeBtn = null,
            cancelBtn = null,
            lockedReason = parts.getOrNull(2)?.ifBlank { "当前状态无法移动" } ?: "当前状态无法移动",
            escapeCode = parts.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() && it != "0" },
        )
    }
    if (beginIdx < 0) return null

    // 如果 BEGIN 之后已经回到了日常 Act_COM、或地图指令已经发过 EXIT/ARRIVED，则不再认为停留在地图协议界面
    for (i in (beginIdx + 1) until slice.size) {
        val t = rawLineText(slice[i])
        if (t.contains("Act_COM", ignoreCase = true) ||
            t.startsWith("@MBMAP|EXIT|") ||
            t.startsWith("@MBMAP|ARRIVED|")
        ) {
            return null
        }
    }

    val headerParts = rawLineText(slice[beginIdx]).split('|')
    val curMapId = headerParts.getOrNull(2)?.toIntOrNull() ?: 0
    val curRoomId = headerParts.getOrNull(3)?.toIntOrNull() ?: 0
    val curPlaceName = headerParts.getOrNull(4).orEmpty()
    val isIndoor = headerParts.getOrNull(5) == "1"

    val localItems = ArrayList<TurnButtonItem>()
    val outdoorItems = ArrayList<TurnButtonItem>()
    val worldItems = ArrayList<TurnButtonItem>()
    var detourBtn: TurnButtonItem? = null
    var whereBtn: TurnButtonItem? = null
    var dirtBtn: TurnButtonItem? = null
    var dismissCompanionBtn: TurnButtonItem? = null
    var privateRoomBtn: TurnButtonItem? = null
    var goHomeBtn: TurnButtonItem? = null
    var cancelBtn: TurnButtonItem? = null

    for (i in (beginIdx + 1) until slice.size) {
        val line = slice[i]
        val txt = rawLineText(line)
        if (txt == "@MBMAP|END") break
        if (!txt.startsWith("@MBMAP|")) continue
        val parts = txt.split('|')
        val kind = parts.getOrNull(1) ?: continue
        val btn = line.entries.firstOrNull { it.button != null }?.button
        when (kind) {
            "LOCAL" -> {
                val roomId = parts.getOrNull(2)?.toIntOrNull() ?: continue
                val name = parts.getOrNull(3)?.trim().orEmpty()
                if (name.isEmpty() || name == "不明") continue
                val cost = parts.getOrNull(4)?.toIntOrNull() ?: 0
                val isCur = parts.getOrNull(5) == "1"
                val locked = parts.getOrNull(6) == "1"
                val label =
                    when {
                        roomId == 29996 -> "🚀 $name"
                        isCur -> "$name 现在地"
                        locked -> "🔒 $name"
                        cost > 0 -> "$name $cost 分"
                        else -> name
                    }
                val fallbackVal = if (roomId >= 20000) roomId else 10000 + roomId
                val itemBtn = btn ?: TurnButton(value = fallbackVal.toString(), isInteger = true, generation = 0L)
                localItems += TurnButtonItem(label = label, button = itemBtn)
            }
            "OUTDOOR" -> {
                val roomId = parts.getOrNull(2)?.toIntOrNull() ?: continue
                val name = parts.getOrNull(3)?.trim().orEmpty()
                if (name.isEmpty() || name == "不明") continue
                val cost = parts.getOrNull(4)?.toIntOrNull() ?: 0
                val isCur = parts.getOrNull(5) == "1"
                val locked = parts.getOrNull(6) == "1"
                val label =
                    when {
                        isCur -> "$name 现在地"
                        locked -> "🔒 $name"
                        cost > 0 -> "$name $cost 分"
                        else -> name
                    }
                val itemBtn = btn ?: TurnButton(value = (15000 + roomId).toString(), isInteger = true, generation = 0L)
                outdoorItems += TurnButtonItem(label = label, button = itemBtn)
            }
            "WORLD" -> {
                val regId = parts.getOrNull(2)?.toIntOrNull() ?: continue
                val name = parts.getOrNull(3)?.trim().orEmpty()
                if (name.isEmpty() || name == "不明") continue
                val cost = parts.getOrNull(4)?.toIntOrNull() ?: 0
                val isCur = parts.getOrNull(5) == "1"
                val label =
                    when {
                        isCur -> "$name 现在地"
                        cost > 0 -> "$name 单程 $cost 分"
                        else -> name
                    }
                val itemBtn = btn ?: TurnButton(value = (20000 + regId).toString(), isInteger = true, generation = 0L)
                worldItems += TurnButtonItem(label = label, button = itemBtn)
            }
            "ACTION" -> {
                val action = parts.getOrNull(2).orEmpty()
                val label = parts.getOrNull(3).orEmpty()
                when (action) {
                    "WHERE" ->
                        whereBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "寻人" },
                                button = btn ?: TurnButton("29993", true, 0L),
                            )
                    "DIRT" ->
                        dirtBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "脏房" },
                                button = btn ?: TurnButton("29992", true, 0L),
                            )
                    "DETOUR" ->
                        detourBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "约会绕道" },
                                button = btn ?: TurnButton("29995", true, 0L),
                            )
                    "DISMISS" ->
                        dismissCompanionBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "解除同行" },
                                button = btn ?: TurnButton("29994", true, 0L),
                            )
                    "PRIVATE" ->
                        privateRoomBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "返回私室" },
                                button = btn ?: TurnButton("29997", true, 0L),
                            )
                    "HOME" ->
                        goHomeBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "踏上归途" },
                                button = btn ?: TurnButton("29998", true, 0L),
                            )
                    "CANCEL" ->
                        cancelBtn =
                            TurnButtonItem(
                                label = label.ifEmpty { "返回" },
                                button = btn ?: TurnButton("29999", true, 0L),
                            )
                }
            }
        }
    }

    return MistbellMapSnapshot(
        curMapId = curMapId,
        curRoomId = curRoomId,
        curPlaceName = curPlaceName,
        isIndoor = isIndoor,
        localItems = localItems,
        outdoorItems = outdoorItems,
        worldItems = worldItems,
        detourBtn = detourBtn,
        whereBtn = whereBtn,
        dirtBtn = dirtBtn,
        dismissCompanionBtn = dismissCompanionBtn,
        privateRoomBtn = privateRoomBtn,
        goHomeBtn = goHomeBtn,
        cancelBtn = cancelBtn,
    )
}

private val REALM_ACCENT_POOL =
    listOf(
        Color(0xFFE6C574),
        Color(0xFF7CE8FF),
        Color(0xFFC4B5FF),
        Color(0xFF56E3B8),
        Color(0xFFF687C4),
        Color(0xFFFF9E7D),
    )

internal fun resolveRegionMeta(label: String): RegionMeta {
    val clean =
        label
            .replace(ROOM_TRAVEL_MINUTES, "")
            .replace("现在地", "")
            .replace("現在地", "")
            .trim()
    val dotIdx = clean.indexOf('·')
    if (dotIdx in 1..10) {
        val prefix = clean.substring(0, dotIdx).trim()
        val color = REALM_ACCENT_POOL[(prefix.hashCode() and Int.MAX_VALUE) % REALM_ACCENT_POOL.size]
        return RegionMeta("$prefix · 星域节点", color)
    }
    return when {
        clean.contains("神社") -> RegionMeta("博丽大结界 · 起点", Color(0xFFF472B6))
        clean.contains("命莲寺") -> RegionMeta("星莲船 · 寺院", Color(0xFFA78BFA))
        clean.contains("人间") || clean.contains("人里") -> RegionMeta("人类聚落 · 商街", Color(0xFFE6C574))
        clean.contains("湖") || clean.contains("红魔") -> RegionMeta("雾之湖 · 红魔馆", Color(0xFFE05A6D))
        clean.contains("竹林") || clean.contains("永远") -> RegionMeta("迷途竹林 · 永远亭", Color(0xFF56E3B8))
        clean.contains("森林") || clean.contains("魔法") -> RegionMeta("魔法之森 · 魔研究", Color(0xFF7CE8FF))
        clean.contains("三途") || clean.contains("冥界") -> RegionMeta("彼岸 · 白玉楼", Color(0xFF93C5FD))
        clean.contains("山麓") || clean.contains("·麓") -> RegionMeta("妖怪之山 · 河童谷", Color(0xFF6EE7B7))
        clean.contains("山顶") || clean.contains("·顶") || clean.contains("守矢") ->
            RegionMeta("守矢神社 · 天界", Color(0xFFFBBF24))
        clean.contains("地底") || clean.contains("地灵") -> RegionMeta("旧地狱 · 地灵殿", Color(0xFFF87171))
        clean.contains("梦") || clean.contains("月") -> RegionMeta("槐安通路 · 月之都", Color(0xFFC084FC))
        clean.contains("魔界") || clean.contains("万魔殿") -> RegionMeta("魔界 · 万魔殿", Color(0xFFE879F9))
        else -> RegionMeta("跨区传送锚点", Color(0xFFE6C574))
    }
}

private val PRIVATE_ROOM_TOKENS = listOf("私室", "自室", "房间", "房間")

private val MAP_CANCEL_KEYWORDS =
    listOf(
        "返回上", "取消", "中止", "好了", "算了",
        "停止移动", "结束移动", "戻る", "やめる", "キャンセル",
    )

/** 返回/取消按钮（严格排除 `[0] - 返回私室` 这类回家目的地，兼容协议 `29999`） */
internal fun TurnButtonItem.isMapCancelOrBack(): Boolean {
    val v = button.value.trim()
    val raw = label.trim()
    if (v == "29999" || raw.startsWith("@MBMAP|ACTION|CANCEL|")) return true
    val l = cleanButtonLabel(raw)
    if (PRIVATE_ROOM_TOKENS.any { l.contains(it) }) return false
    val byLabel = l == "返回" || l == "关闭界面" || MAP_CANCEL_KEYWORDS.any { l.contains(it) }
    val byValue = v == "-1" || (v == "999" && !l.contains("归途"))
    return byLabel || byValue
}

internal val ROOM_TRAVEL_MINUTES = Regex("""(?:单程\s*)?\d+\s*分$""")
internal val ASCII_TILE_PATTERN = Regex("""[|｜│■□─━▣▤▥▦▧▨▩\\]|>__|\|\|""")
internal val DIGITS_THEN_SYMBOLS = Regex("""^\d+\s*[|｜│■□─━▣▤▥▦▧▨▩\\/v^<>_]+""")
private val INLINE_DASH_ENTRY =
    Regex(
        """[\[［]\s*(\d{1,4})\s*[\]］]\s*[-－—・:：]\s*""" +
            """([^\[\]［］\n\t＜<]{1,36}?)""" +
            """(?=\s*[\[［＜<]|\t|[\s\u3000]{2,}(?!单程\s*\d+\s*分|\d+\s*分|现在地|現在地)|$)""",
    )
private val COLLAPSE_SPACES = Regex("""[\s\u3000]+""")
private val LEADING_BARE_DIGITS = Regex("""^\s*\d{1,4}\s+""")
private val LEADING_DIGITS_AND_SEP = Regex("""^\s*\d{1,4}\s*[-－—・:：]\s*""")

/** 识别开局「住处选择」页（[2000]..[2011] + [1999] 决定 / 预览图切换） */
internal fun isResidenceSelectScreen(
    buttons: List<TurnButtonItem>,
    contextLines: List<TurnDisplayLine> = emptyList(),
): Boolean {
    if (buttons.isEmpty()) return false
    val hasDecideOrPreview =
        buttons.any {
            val v = it.button.value.trim()
            val l = it.label.trim()
            v == "1999" || l == "决定" || l == "決定" ||
                l.contains("预览图切换") || l.contains("プレビュー")
        }
    val count2000s =
        buttons.count {
            val id = it.button.value.trim().toIntOrNull()
            id != null && id in 2000..2099
        }
    if (hasDecideOrPreview && count2000s >= 2) return true
    if (count2000s >= 4) return true
    if (contextLines.isNotEmpty()) {
        val joined =
            contextLines.joinToString("\n") { line ->
                line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            }
        val hasHint =
            joined.contains("可以设定住处") ||
                joined.contains("想住在哪里呢") ||
                joined.contains("预览图切换")
        if (hasHint || joined.contains("设定住处") || joined.contains("据点设定")) {
            return true
        }
    }
    return false
}

private val LOCAL_MAP_MODE_TOKENS =
    listOf("移动至其他地域", "他の地域", "地图模式", "地图切换", "切换目的地", "返回私室")

private val LOCAL_SHORT_ROOM_TOKENS =
    listOf("境内", "本堂", "走廊", "起居室", "参道", "温泉", "大别墅", "妖精的大树", "三妖精", "梦幻遗迹")

internal fun detectWorldRegionList(buttons: List<TurnButtonItem>): Boolean {
    if (buttons.any { it.button.value.trim() == "29999" || it.label.startsWith("@MBMAP|") }) return false
    if (isResidenceSelectScreen(buttons)) return false
    if (looksLikeItemOrRoomListScreen(buttons, emptyList<String>())) return false
    if (buttons.size < 6) return false
    val roomIdCount =
        buttons.count {
            val id = it.button.value.trim().toIntOrNull()
            id != null && id in 100..1199
        }
    if (roomIdCount >= 2) return false
    if (buttons.any { btn -> LOCAL_MAP_MODE_TOKENS.any { btn.label.contains(it) } }) {
        return false
    }
    val localShortRooms =
        buttons.count { btn -> LOCAL_SHORT_ROOM_TOKENS.any { btn.label.contains(it) } }
    if (localShortRooms >= 2) return false

    val distinctRegions = HashSet<String>()
    for (b in buttons) {
        val l = b.label
        when {
            l.contains("博丽神社") || l == "神社" -> distinctRegions += "shrine"
            l.contains("命莲寺") -> distinctRegions += "temple"
            l.contains("人间") || l.contains("人里") -> distinctRegions += "village"
            l.contains("雾之湖") || l.contains("红魔") -> distinctRegions += "lake"
            l.contains("竹林") || l.contains("永远") -> distinctRegions += "bamboo"
            l.contains("魔法之森") -> distinctRegions += "forest"
            l.contains("三途") || l.contains("冥界") -> distinctRegions += "nether"
            l.contains("山麓") || l.contains("山顶") || l.contains("守矢") -> distinctRegions += "mountain"
            l.contains("地底") || l.contains("地灵") -> distinctRegions += "underworld"
            l.contains("梦") || l.contains("月之都") -> distinctRegions += "moon"
        }
    }
    return distinctRegions.size >= 4
}

internal fun isAsciiMapTileLabel(label: String): Boolean {
    val l = label.trim()
    if (l.isEmpty()) return true
    if (ASCII_TILE_PATTERN.containsMatchIn(l) || DIGITS_THEN_SYMBOLS.containsMatchIn(l)) return true
    val body =
        l.replace(ROOM_TRAVEL_MINUTES, "")
            .replace(LEADING_DIGITS_AND_SEP, "")
            .replace(LEADING_BARE_DIGITS, "")
            .trim()
    return body.isEmpty() || body.all { it.isDigit() } || EraButtonScanner.isTerrainOnlySpam(body)
}

private val NON_DEST_EXACT_LABELS =
    setOf(
        "会话", "聊天", "身体接触", "摸屁股", "拥抱", "接吻", "摸头",
        "泡茶", "推倒", "移动", "移動", "散步", "散歩", "外出", "你",
        "时停移动", "時停移動", "散策", "C", "c",
    )

private val NON_DEST_CONTROL_KEYWORDS =
    listOf(
        "时间停止", "时停", "使用魔法", "催眠", "地图模式", "地图切换", "切换目的地",
        "マップ", "表示切替", "所在地察觉", "脏房间察觉", "居場所察知", "汚部屋察知",
        "邀请同行", "邀请去约会", "归途", "能力显示", "存档", "读档",
        "移动至其他地域", "他の地域", "CONFIG", "SETTING", "设置", "设定", "設定",
        "保持原样", "口上推荐", "矛盾素质", "口上", "推荐", "删除", "保留",
    )

/** 只排除弹窗外框已单独挂载的控制按钮，绝不按地名白名单过滤任何目的地按钮 */
internal fun isNonMapCommandButton(item: TurnButtonItem): Boolean {
    val l = cleanButtonLabel(item.label.trim())
    val v = item.button.value.trim()
    val id = v.toIntOrNull()
    if (v.equals("C", ignoreCase = true)) return true
    if (l.any { it in "<>＜＞|｜│■□─━" } || l.startsWith("[") || l.startsWith("［")) return true
    if (l in NON_DEST_EXACT_LABELS) return true
    if (NON_DEST_CONTROL_KEYWORDS.any { l.contains(it, ignoreCase = true) }) return true
    return id != null && id >= 2000 && !ROOM_TRAVEL_MINUTES.containsMatchIn(l)
}

/** 直接把按钮格式化出来，不做任何地名匹配过滤 */
private fun toDisplayDestinationButton(
    item: TurnButtonItem,
    isWorldList: Boolean,
): TurnButtonItem? {
    val rawLabel = cleanButtonLabel(item.label.trim())
    if (rawLabel.isEmpty()) return null
    val isChromeButton =
        item.isMapCancelOrBack() || isJunkCommand(rawLabel) ||
            isStateToggle(rawLabel) || isPageTab(rawLabel)
    if (isChromeButton || isNonMapCommandButton(item)) return null

    val id = item.button.value.trim().toIntOrNull() ?: return null
    val idInRange = if (isWorldList) id in 0..99 else id in 0..1999
    if (!idInRange) return null

    val normalized =
        rawLabel
            .replace(LEADING_DIGITS_AND_SEP, "")
            .replace(LEADING_BARE_DIGITS, "")
            .replace(COLLAPSE_SPACES, " ")
            .trim()
            .ifEmpty { rawLabel }

    if (normalized.isEmpty() || normalized.all { it.isDigit() } || isAsciiMapTileLabel(normalized)) {
        return null
    }
    return item.copy(label = normalized)
}

private fun collectDashButtonsOnLine(
    line: TurnDisplayLine,
    lineText: String,
    newestGen: Long,
    isWorldList: Boolean,
    out: MutableList<TurnButtonItem>,
) {
    val lineColor = line.entries.firstNotNullOfOrNull { e -> e.segments.firstNotNullOfOrNull { it.color } }
    for (m in INLINE_DASH_ENTRY.findAll(lineText)) {
        val numStr = m.groupValues[1].trim()
        val numId = numStr.toIntOrNull() ?: continue
        val rawName =
            m.groupValues[2].trim()
                .substringBefore("＜")
                .substringBefore("<")
                .trimEnd('|', '｜', '│', ' ', '\u3000')
                .replace(COLLAPSE_SPACES, " ")
                .trim()
        if (numId !in 0..1999 || rawName.isEmpty()) continue
        val synth =
            TurnButtonItem(
                label = rawName,
                button = TurnButton(value = numStr, isInteger = true, generation = newestGen),
                color = lineColor,
            )
        toDisplayDestinationButton(synth, isWorldList)?.let { out += it }
    }
}

private fun isCollectableCanvasTile(candidate: TurnButtonItem): Boolean {
    val id = candidate.button.value.trim().toIntOrNull()
    val validId = id != null && id in 1..1999
    return validId && !candidate.isMapCancelOrBack() && !isNonMapCommandButton(candidate)
}

private fun resolveDirectEntryLabel(
    line: TurnDisplayLine,
    index: Int,
    own: String,
    strippedOwn: String,
    isCanvasLine: Boolean,
): String {
    if (isCanvasLine || strippedOwn.isEmpty() || !strippedOwn.all { it.isDigit() }) {
        return strippedOwn
    }
    val tailRaw =
        line.entries
            .drop(index + 1)
            .takeWhile { it.button == null }
            .joinToString("") { e -> e.segments.joinToString("") { it.text } }
            .trim()
    val tail =
        tailRaw.split(EraButtonScanner.MULTI_SPACE_OR_PIPE)
            .firstOrNull()?.trim().orEmpty()
    return cleanButtonLabel("$own $tail").replace(COLLAPSE_SPACES, " ")
}

private fun collectDirectButtonsOnLine(
    line: TurnDisplayLine,
    isCanvasLine: Boolean,
    newestGen: Long,
    isWorldList: Boolean,
    outButtons: MutableList<TurnButtonItem>,
    canvasButtons: MutableList<TurnButtonItem>,
) {
    for (index in line.entries.indices) {
        val entry = line.entries[index]
        val rawBtn = entry.button ?: continue
        if (newestGen > 0L && rawBtn.generation in 1 until newestGen) continue

        val own = entry.segments.joinToString("") { it.text }.trim()
        val strippedOwn = cleanButtonLabel(own)
        val bracketNum = EraButtonScanner.BRACKET_NUM_EXTRACT.find(own)?.groupValues?.getOrNull(1)
        val curVal = rawBtn.value.trim()
        val needFixVal = curVal.isEmpty() || (curVal == "0" && bracketNum != "0")
        val fixedBtn =
            if (bracketNum != null && needFixVal) {
                rawBtn.copy(value = bracketNum)
            } else {
                rawBtn
            }
        val itemColor = entry.segments.firstNotNullOfOrNull { it.color }
        val labelText = resolveDirectEntryLabel(line, index, own, strippedOwn, isCanvasLine)
        val candidate = TurnButtonItem(label = labelText, button = fixedBtn, color = itemColor)
        if (isCanvasLine) {
            if (!isWorldList && isCollectableCanvasTile(candidate)) {
                canvasButtons += candidate
            }
            continue
        }
        toDisplayDestinationButton(candidate, isWorldList)?.let { outButtons += it }
    }
}

/**
 * 直接按引擎屏幕顺序展示本回合的全部目的地按钮，不做地名白名单筛选，也不让顶部字符画单字/数字格污染列表。
 */
@Suppress("UnusedParameter")
internal fun buildValidatedMapDestinations(
    lines: List<TurnDisplayLine>,
    minValidLineUid: Long,
    allButtons: List<TurnButtonItem>,
    gameDir: String?,
    isWorldList: Boolean,
    currentPlaceName: String = "",
): MapDestinationParseResult {
    var sawAsciiCanvas = allButtons.any { isAsciiMapTileLabel(it.label) }
    val outButtons = ArrayList<TurnButtonItem>()
    val canvasButtons = ArrayList<TurnButtonItem>()

    if (lines.isNotEmpty()) {
        val rawSlice =
            if (minValidLineUid > 0L) {
                val after = lines.filter { it.uid > minValidLineUid }
                if (after.any { l -> l.entries.any { it.button != null } }) after else lines.takeLast(80)
            } else {
                lines.takeLast(80)
            }

        val newestGen =
            rawSlice
                .asSequence()
                .flatMap { it.entries.asSequence() }
                .mapNotNull { it.button?.generation?.takeIf { g -> g > 0L } }
                .maxOrNull()
                ?: 0L

        val lastOldGenIdx =
            if (newestGen > 0L) {
                rawSlice.indexOfLast { line ->
                    line.entries.any { e ->
                        val g = e.button?.generation ?: 0L
                        g in 1 until newestGen
                    }
                }
            } else {
                -1
            }
        val primarySlice =
            if (lastOldGenIdx >= 0 && lastOldGenIdx + 1 < rawSlice.size) {
                rawSlice.subList(lastOldGenIdx + 1, rawSlice.size)
            } else {
                rawSlice
            }

        for (line in primarySlice) {
            val lineText = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            val isCanvasLine = EraButtonScanner.isAsciiMapCanvasLine(lineText, line)
            if (isCanvasLine) sawAsciiCanvas = true
            if (!isCanvasLine) {
                collectDashButtonsOnLine(line, lineText, newestGen, isWorldList, outButtons)
            }
            val hasGenButton =
                line.entries.any { e ->
                    val b = e.button ?: return@any false
                    newestGen <= 0L || b.generation == newestGen || b.generation <= 0L
                }
            if (hasGenButton) {
                collectDirectButtonsOnLine(
                    line = line,
                    isCanvasLine = isCanvasLine,
                    newestGen = newestGen,
                    isWorldList = isWorldList,
                    outButtons = outButtons,
                    canvasButtons = canvasButtons,
                )
            }
        }
    }

    if (outButtons.isEmpty()) {
        allButtons.mapNotNullTo(outButtons) { toDisplayDestinationButton(it, isWorldList) }
    }

    val hasNonZeroNamed = outButtons.any { it.button.value.trim() != "0" }
    if (!isWorldList && !hasNonZeroNamed && canvasButtons.isNotEmpty()) {
        val seenIds = HashSet<Int>()
        val sorted = canvasButtons.sortedBy { it.button.value.trim().toIntOrNull() ?: Int.MAX_VALUE }
        val preferOutdoor = sorted.all { (it.button.value.trim().toIntOrNull() ?: 1) % 10 == 0 }
        for (tile in sorted) {
            val id = tile.button.value.trim().toIntOrNull() ?: continue
            if (!seenIds.add(id)) continue
            val fallbackName = EraPlaceTable.nameOf(gameDir, id, preferOutdoor = preferOutdoor) ?: "#$id"
            outButtons += tile.copy(label = fallbackName)
        }
    }

    return MapDestinationParseResult(
        destinations = deduplicateDestinations(outButtons),
        hasAsciiTiles = sawAsciiCanvas,
    )
}

private fun deduplicateDestinations(items: List<TurnButtonItem>): List<TurnButtonItem> {
    val bestById = LinkedHashMap<String, TurnButtonItem>()
    for (item in items) {
        val id = item.button.value.trim()
        val prev = bestById[id]
        if (prev == null) {
            bestById[id] = item
        } else {
            val prevSingleChar = prev.label.length <= 1 && item.label.length > 1
            val prevHasMin = ROOM_TRAVEL_MINUTES.containsMatchIn(prev.label)
            val curHasMin = ROOM_TRAVEL_MINUTES.containsMatchIn(item.label)
            if (prevSingleChar || (curHasMin && !prevHasMin)) {
                bestById[id] = item
            }
        }
    }
    return bestById.values.toList()
}

@Suppress("UnusedParameter")
internal fun verifyDestinationClick(
    item: TurnButtonItem,
    allowedDestinationIds: Set<Int>,
    gameDir: String?,
    isWorldList: Boolean,
): Boolean {
    val id = item.button.value.trim().toIntOrNull() ?: return false
    return id in allowedDestinationIds
}
