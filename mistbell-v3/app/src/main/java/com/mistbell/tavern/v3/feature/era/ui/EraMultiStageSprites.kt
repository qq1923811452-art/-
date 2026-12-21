@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.EraCardImageSource
import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private data class StageActor(
    val key: String,
    val displayName: String,
    val charaNo: Int?,
    val isPrimary: Boolean,
    val customCard: CustomCharaCard? = null,
)

private val NON_CHARA_WORDS =
    setOf(
        "移动", "移動", "散步", "散歩", "会话", "聊天", "泡茶", "扫除", "料理", "休憩", "能力", "状态",
        "背景", "日志", "菜单", "返回", "取消", "外出", "同行", "约会", "推倒", "道具",
        "存档", "读档", "设置", "CONFIG", "SETTING", "Status", "Palam", "Look", "你",
        "晴", "雪", "雨", "雾", "<<", ">>", "< <", "> >", "＜＜", "＞＞",
    )

private val RANDOM_NPC_NAMES =
    setOf("モブ子", "路人", "路人子", "随机角色", "无名", "無名", "あなた", "你")

private val HEADER_CLOCK_REGEX = Regex("""(\d{1,2})\s*时\s*(\d{1,2})\s*分""")
private val HEADER_DATE_REGEX =
    Regex("""([春夏秋冬]之月\s*\d{1,2}\s*日|\d{1,2}\s*月\s*\d{1,2}\s*日)""")
private val MOVE_MINUTE_SUFFIX = Regex("""\d+\s*分$""")

private val MOVE_SCREEN_EXCLUDE_TOKENS =
    listOf("魔法DLC", "实用设置", "设定完毕", "能力编辑", "种族编辑", "素质编辑", "CONFIG", "SETTING")

private val MOVE_SCREEN_DIRECT_TOKENS =
    listOf("移动至其他地域", "他の地域", "地图切换", "切换目的地", "目的地显示", "返回私室")

private val MOVE_PROMPT_HINTS =
    listOf("要去哪里呢", "どこへ行きますか", "移动地点选择", "选择目的地")

private val ITEM_PRICE_PATTERN = Regex("""(?:[(（]\s*\$\s*\d+|\d+\s*(?:円|￥|DP)\b|\$\s*\d{2,})""")

private val ITEM_OR_ROOM_CONTEXT_HINTS =
    listOf(
        "調教用道具", "调教用道具", "所持道具", "道具确认", "道具一覧", "道具一览", "保有道具",
        "入手管理", "入居管理", "部屋一覧", "住人一覧", "房间一览", "本館", "別館",
        "切換住処", "ペントハウス", "空室", "编辑卡组", "卡组编成", "卡组选择",
    )

private val ITEM_OR_ROOM_BUTTON_HINTS =
    listOf(
        "別館に切り替える", "本館に切り替える", "入居管理", "(空室)", "（空室）",
        "调教用道具", "消耗品", "特性用", "药物", "売切", "売り切れ",
        "ペントハウス", "回到房间管理", "道具一览",
    )

private val MOVE_WORLD_REGION_TOKENS =
    listOf("博丽神社", "命莲寺", "人间之里", "红魔馆", "永远亭", "魔法之森", "地灵殿", "月之都")

private val DAILY_CORE_IDS = setOf("300", "301", "302", "350", "803", "804", "10000")

/** 识别 eraOCG2 / eraTW 的道具购买列表、持有道具清单、宿舍/房间管理界面，绝不误判为地图导航页。 */
internal fun looksLikeItemOrRoomListScreen(
    allButtons: List<TurnButtonItem>,
    contextTexts: List<String>,
): Boolean {
    if (allButtons.isEmpty()) return false
    val blockedByStageOrMap =
        allButtons.any { btn ->
            val v = btn.button.value.trim()
            v in DAILY_CORE_IDS ||
                v == "29999" ||
                btn.label.startsWith("@MBMAP|") ||
                MOVE_SCREEN_DIRECT_TOKENS.any { btn.label.contains(it) }
        }
    val pricedButtons = allButtons.count { ITEM_PRICE_PATTERN.containsMatchIn(it.label) }
    val emptyRoomButtons = allButtons.count { it.label.contains("空室") || it.label.contains("号室") }
    val buttonHintHit =
        allButtons.any { btn -> ITEM_OR_ROOM_BUTTON_HINTS.any { btn.label.contains(it) } }
    val contextJoined = contextTexts.takeLast(50).joinToString("\n")
    val contextHit = ITEM_OR_ROOM_CONTEXT_HINTS.any { contextJoined.contains(it) }
    val pricedLinesInContext = ITEM_PRICE_PATTERN.findAll(contextJoined).take(4).count()

    return !blockedByStageOrMap &&
        (
            buttonHintHit ||
                pricedButtons >= 2 ||
                emptyRoomButtons >= 2 ||
                (contextHit && allButtons.size >= 2) ||
                pricedLinesInContext >= 3
        )
}

/** `TurnDisplayLine` 重载：供 `EraScreenKind` 直接复用。 */
@JvmName("looksLikeItemOrRoomListScreenFromLines")
internal fun looksLikeItemOrRoomListScreen(
    allButtons: List<TurnButtonItem>,
    contextLines: List<TurnDisplayLine>,
): Boolean =
    looksLikeItemOrRoomListScreen(
        allButtons = allButtons,
        contextTexts =
            contextLines.map { line ->
                line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            },
    )

/** 严格识别移动选单画面（通过引擎提示语与结构按钮判定，排除道具购买/房间管理列表） */
internal fun isMoveNavigationScreen(
    allButtons: List<TurnButtonItem>,
    contextLines: List<TurnDisplayLine> = emptyList(),
): Boolean {
    if (allButtons.isEmpty()) return false
    val excluded = allButtons.any { btn -> MOVE_SCREEN_EXCLUDE_TOKENS.any { btn.label.contains(it) } }
    val hasDirect = allButtons.any { btn -> MOVE_SCREEN_DIRECT_TOKENS.any { btn.label.contains(it) } }
    val isProtocolMap =
        hasMistbellMapProtocol(contextLines) ||
            allButtons.any { it.button.value.trim() == "29999" || it.label.startsWith("@MBMAP|") }
    val blockedByItemOrRoom =
        !isProtocolMap && !hasDirect && looksLikeItemOrRoomListScreen(allButtons, contextLines)
    val hasCancel = allButtons.any { it.isMapCancelOrBack() }
    val timeRooms = allButtons.count { MOVE_MINUTE_SUFFIX.containsMatchIn(it.label.trim()) }
    val worldHits = allButtons.count { btn -> MOVE_WORLD_REGION_TOKENS.any { btn.label.contains(it) } }
    val hasDailyCore = allButtons.any { it.button.value.trim() in DAILY_CORE_IDS }
    val roomBtnCount =
        allButtons.count {
            val id = it.button.value.trim().toIntOrNull()
            val isRoomId = id != null && id in 1..1199 && !it.isMapCancelOrBack()
            it.label.trim().all { ch -> ch.isDigit() } || isRoomId
        }
    val hasPrompt =
        !hasDailyCore &&
            contextLines.any { line ->
                val txt = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
                MOVE_PROMPT_HINTS.any { txt.contains(it) } ||
                    (txt.contains("当前位置→") && roomBtnCount >= 2 && hasCancel)
            }
    val hasMapMode =
        allButtons.any {
            val v = it.button.value.trim()
            it.label.contains("地图模式") || it.label.contains("マップ") || v.equals("C", ignoreCase = true)
        }
    val hasAutoTsp995 =
        allButtons.any {
            it.label.contains("自动时停移动") ||
                (it.button.value.trim() == "995" && it.label.contains("时停"))
        }
    return when {
        excluded || blockedByItemOrRoom -> false
        isProtocolMap || hasDirect -> true
        timeRooms >= 2 && hasCancel -> true
        worldHits >= 4 && hasCancel -> true
        hasPrompt -> true
        else -> (hasMapMode || hasAutoTsp995) && roomBtnCount >= 2
    }
}

internal fun isSameCharacterName(
    a: String,
    b: String,
): Boolean {
    if (a.isEmpty() || b.isEmpty()) return false
    if (a.equals(b, ignoreCase = true)) return true
    val longer = if (a.length >= b.length) a else b
    val shorter = if (a.length >= b.length) b else a
    if (longer.endsWith(" $shorter") || longer.endsWith("　$shorter") || longer.endsWith("・$shorter")) {
        return true
    }
    return shorter.length >= 2 && (longer.endsWith(shorter) || longer.startsWith(shorter))
}

internal const val PORTRAIT_PACK_RESET_SENTINEL = "__RESET_DEFAULT_PACK__"

private val IMG_ALT_PACK_REGEX =
    Regex(
        """^(?:別立ち絵?|別顔絵?|別絵|别立|别颜)(\d*)_(?:.*_0*(\d{1,4})|0*(\d{1,4})_.*)$""",
        RegexOption.IGNORE_CASE,
    )
private val IMG_DEFAULT_PACK_REGEX =
    Regex(
        """^(?:highres_0*(\d{1,4})_(?:本体|立ち絵|立絵|顔絵|服)(?:_.*)?|(?:立ち絵|立絵|顔絵|颜绘)_(?:.*_0*(\d{1,4})|0*(\d{1,4})_.*))$""",
        RegexOption.IGNORE_CASE,
    )

/**
 * 仅从引擎输出的 <img src> 提取角色当前选中的立绘套数（"DEFAULT" 或 "ALT:<编号>"），
 * 不直接使用 <img src> 本体，既能感知游戏内立绘切换，又绝不会把局部胸/表情碎片当立绘。
 */
private fun extractCharacterPackSelectors(lines: List<TurnDisplayLine>): Map<Int, String> {
    if (lines.isEmpty()) return emptyMap()
    val out = HashMap<Int, String>(8)
    val startIdx = (lines.size - 120).coerceAtLeast(0)
    for (i in lines.lastIndex downTo startIdx) {
        for (entry in lines[i].entries) {
            for (seg in entry.segments) {
                val src = seg.image?.src?.trim().orEmpty()
                if (src.isEmpty()) continue
                val altMatch = IMG_ALT_PACK_REGEX.matchEntire(src)
                if (altMatch != null) {
                    val altNum = altMatch.groupValues[1]
                    val cid =
                        altMatch.groupValues.getOrNull(2)?.toIntOrNull()
                            ?: altMatch.groupValues.getOrNull(3)?.toIntOrNull()
                            ?: continue
                    if (cid in 1..2000 && !out.containsKey(cid)) {
                        out[cid] = "ALT:$altNum"
                    }
                    continue
                }
                val defMatch = IMG_DEFAULT_PACK_REGEX.matchEntire(src)
                if (defMatch != null) {
                    val cid =
                        defMatch.groupValues.getOrNull(1)?.toIntOrNull()
                            ?: defMatch.groupValues.getOrNull(2)?.toIntOrNull()
                            ?: defMatch.groupValues.getOrNull(3)?.toIntOrNull()
                            ?: continue
                    if (cid in 1..2000 && !out.containsKey(cid)) {
                        out[cid] = "DEFAULT"
                    }
                }
            }
        }
    }
    return out
}

private val EXPLICIT_PACK_TOKEN_REGEX = Regex("""(別立ち絵?\d*|別顔絵?\d*|別絵\d*|别立\d*|别颜\d*)""")

private val PORTRAIT_SWITCH_KEYWORDS =
    listOf(
        "立绘", "立繪", "立ち絵", "立絵", "顔絵", "颜绘",
        "別立ち", "別顔", "別絵", "别立", "别颜",
        "画像", "差分", "绘师", "繪師", "画风", "換装", "换装", "着装",
    )

internal fun isPortraitSwitchCommand(label: String): Boolean {
    val clean = label.trim()
    if (clean.isEmpty()) return false
    return PORTRAIT_SWITCH_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
}

internal fun isPortraitContextLines(lines: List<TurnDisplayLine>): Boolean {
    if (lines.isEmpty()) return false
    return lines.any { line ->
        val txt = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
        txt.contains("立绘") || txt.contains("立繪") || txt.contains("立ち絵") ||
            txt.contains("顔絵") || txt.contains("別立ち") || txt.contains("画像") || txt.contains("差分")
    }
}

internal fun extractPortraitPackFromAction(label: String): String? {
    val clean =
        label.trim()
            .removeSurrounding("[", "]")
            .removeSurrounding("［", "］")
            .removeSurrounding("【", "】")
            .trim()
    if (clean.isEmpty()) return null
    if (clean.contains("默认") || clean.contains("标准") || clean.contains("標準") || clean.contains("通常立绘")) {
        return PORTRAIT_PACK_RESET_SENTINEL
    }
    EXPLICIT_PACK_TOKEN_REGEX.find(clean)?.groupValues?.getOrNull(1)?.let { return it }
    return when {
        clean.contains("顔絵") || clean.contains("颜绘") -> "顔絵"
        clean.contains("立ち絵") -> "立ち絵"
        clean.contains("旧立绘") -> "旧立绘"
        clean.contains("新立绘") -> "新立绘"
        clean.contains("高清立绘") -> "高清立绘"
        else -> null
    }
}

@Composable
internal fun EraMultiStageSprites(
    gameDir: String?,
    lines: List<TurnDisplayLine> = emptyList(),
    hudName: String?,
    hud: EraHud? = null,
    effectivePlace: String? = hud?.place,
    summonedCards: List<CustomCharaCard> = emptyList(),
    isLandscape: Boolean = true,
    intimate: Boolean = false,
    ambient: Color? = null,
    availableButtons: List<TurnButtonItem> = emptyList(),
    allButtons: List<TurnButtonItem> = emptyList(),
    lastPickedCommand: TurnButtonItem? = null,
    lastPickedSeq: Int = 0,
    onPickCommand: ((TurnButtonItem) -> Unit)? = null,
    onSaveCustomCardState: ((CustomCharaCard, PortraitInteractionState) -> Unit)? = null,
    gameReady: Boolean = true,
    portraitPack: String? = null,
    portraitVariants: List<String> = emptyList(),
    portraitRevision: Int = 0,
    freezeStage: Boolean = false,
    touchEnabled: Boolean = true,
) {
    // 关键隔离（#5）：未正式进入游戏（标题/开局设置/建档/读档阶段）绝不提前读取和渲染立绘及自建角色
    if (gameDir == null || !gameReady) return

    val isOcgGame =
        remember(gameDir) {
            com.mistbell.tavern.v3.feature.era.EraGameProfileDetector.detectForDirectory(gameDir) ==
                com.mistbell.tavern.v3.feature.era.EraGameProfile.ERAOCG
        }
    val cardMark = remember(gameDir) { mutableStateOf(0L) }
    val lastPrimaryName = remember(gameDir) { mutableStateOf<String?>(null) }
    val lastNonBlankClean = remember(gameDir) { mutableStateOf<String?>(null) }
    val lastPlace = remember(gameDir) { mutableStateOf<String?>(null) }
    val lastCardSrc = remember(gameDir) { mutableStateOf<Pair<String, String?>?>(null) }

    val roomSlotOrder = remember(gameDir) { mutableStateListOf<String>() }
    val knownButtonCharaIds = remember(gameDir) { java.util.concurrent.ConcurrentHashMap<String, Int>() }

    val activePlace = effectivePlace?.takeIf { it.isNotBlank() } ?: hud?.place
    val stableCastState = remember(gameDir) { mutableStateOf<List<StageActor>>(emptyList()) }

    LaunchedEffect(hudName, activePlace, freezeStage) {
        if (freezeStage) return@LaunchedEffect
        val clean = EraSpriteStore.cleanCharacterName(hudName)
        val placeChanged = activePlace != null && lastPlace.value != null && activePlace != lastPlace.value
        if (placeChanged) {
            roomSlotOrder.clear()
            lastCardSrc.value = null
            stableCastState.value = emptyList()
            if (clean.isEmpty()) {
                lastPrimaryName.value = null
                lastNonBlankClean.value = null
            }
            lastPlace.value = activePlace
        }
        if (clean.isNotEmpty()) {
            if (lastNonBlankClean.value != null && !isSameCharacterName(lastNonBlankClean.value!!, clean)) {
                cardMark.value = lines.lastOrNull()?.uid ?: 0L
                lastCardSrc.value = null
            }
            lastNonBlankClean.value = clean
            lastPrimaryName.value = hudName
            if (activePlace != null) lastPlace.value = activePlace
        } else if (activePlace != null && lastPlace.value == null) {
            lastPlace.value = activePlace
        }
    }

    val activeSummoned =
        remember(summonedCards, gameReady) {
            if (!gameReady) emptyList() else summonedCards.filter { it.summoned && it.accompanyInRoom }
        }
    val activePrimary =
        hudName?.takeIf { it.isNotBlank() }
            ?: lastPrimaryName.value

    val isMoveScreen = remember(allButtons) { isMoveNavigationScreen(allButtons) }
    val lastRoomNames = remember(gameDir) { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    val roomNamesFromText by
        produceState(
            lastRoomNames.value,
            gameDir,
            lines.lastOrNull()?.uid,
            allButtons,
            isMoveScreen,
            freezeStage,
            isOcgGame,
        ) {
            if ((freezeStage || isMoveScreen || allButtons.isEmpty()) && lastRoomNames.value.isNotEmpty()) {
                value = lastRoomNames.value
                return@produceState
            }
            val computed =
                withContext(Dispatchers.IO) {
                    val names = LinkedHashMap<String, Int>()

                    fun recordExactName(
                        raw: String,
                        allowSingleChar: Boolean,
                    ) {
                        val cl = EraSpriteStore.cleanCharacterName(raw)
                        if (cl.isEmpty() || cl.any { it.isDigit() } || cl.any { it in "<>＜＞" }) return
                        if (!allowSingleChar && (cl.length < 2 || cl in NON_CHARA_WORDS)) return
                        if (allowSingleChar && cl in NON_CHARA_WORDS) return
                        val primaryClean = EraSpriteStore.cleanCharacterName(activePrimary)
                        val id =
                            when {
                                primaryClean.isNotEmpty() && isSameCharacterName(primaryClean, cl) ->
                                    EraCharaTable.idForExact(gameDir, primaryClean)
                                        ?: EraCharaTable.idFor(gameDir, primaryClean)
                                knownButtonCharaIds[cl] != null -> knownButtonCharaIds[cl]
                                else -> EraCharaTable.idForExact(gameDir, cl)
                            } ?: return
                        val isCustomId = id in EraCustomCharaStore.CUSTOM_ID_MIN..EraCustomCharaStore.CUSTOM_ID_MAX
                        if (!isOcgGame && isCustomId) return
                        if (names.values.none { it == id } && names.keys.none { isSameCharacterName(it, cl) }) {
                            names[cl] = id
                        }
                    }

                    for (item in allButtons) {
                        val rawLabel = item.label.trim()
                        val btnId = item.button.value.trim().toIntOrNull()
                        // 兼容 2000+ 扩展角色番号的 1000+NO / 4000+NO 切人按钮
                        val isTwSwitchRange = btnId != null && btnId in 1001..7999
                        val looksOcgCharaBtn =
                            isOcgGame &&
                                (
                                    rawLabel.startsWith("【") ||
                                        rawLabel.startsWith("[") ||
                                        (btnId != null && btnId in 1..9999)
                                )
                        if (!isTwSwitchRange && !looksOcgCharaBtn) continue

                        val cl = EraSpriteStore.cleanCharacterName(rawLabel)
                        if (cl.isEmpty() || cl.any { it.isDigit() } || cl.any { it in "<>＜＞" }) continue
                        if (cl in NON_CHARA_WORDS) continue
                        val tableId = EraCharaTable.idForExact(gameDir, cl) ?: continue
                        val useTwOffset = !isOcgGame && isTwSwitchRange && cl.length == 1 && btnId != null
                        val cid =
                            if (useTwOffset) {
                                val offsetId = if (btnId in 1001..1999) btnId - 1000 else btnId - 4000
                                if (offsetId in 1..250 &&
                                    EraSpriteStore.hasStandingPortraitAssets(gameDir, null, offsetId)
                                ) {
                                    offsetId
                                } else {
                                    tableId
                                }
                            } else {
                                tableId
                            }
                        if (!isOcgGame && cid in EraCustomCharaStore.CUSTOM_ID_MIN..EraCustomCharaStore.CUSTOM_ID_MAX) {
                            continue
                        }
                        knownButtonCharaIds[cl] = cid
                        if (names.values.none { it == cid } && names.keys.none { isSameCharacterName(it, cl) }) {
                            names[cl] = cid
                        }
                    }

                    // 先剔除协议块与折行续行，再取最近 100 条真实画面行
                    val tailLines = filterOutProtocolLines(lines.takeLast(800)).takeLast(100)
                    var headerIdx = -1
                    if (!isOcgGame) {
                        for (i in tailLines.indices.reversed()) {
                            val t =
                                tailLines[i].entries.joinToString("") { e ->
                                    e.segments.joinToString("") { it.text }
                                }
                            if (HEADER_CLOCK_REGEX.containsMatchIn(t) && HEADER_DATE_REGEX.containsMatchIn(t)) {
                                headerIdx = i
                                break
                            }
                        }
                    }
                    val startIdx =
                        when {
                            headerIdx >= 0 -> (headerIdx - 3).coerceAtLeast(0)
                            isOcgGame -> (tailLines.size - 60).coerceAtLeast(0)
                            else -> (tailLines.size - 60).coerceAtLeast(0)
                        }
                    val currentTurnSlice = tailLines.subList(startIdx, tailLines.size)

                    for (line in currentTurnSlice) {
                        val text =
                            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
                        if (text.isEmpty()) continue
                        if (text.contains("Act_COM", ignoreCase = true)) break

                        if (isOcgGame) {
                            Regex("""【([^】\n]{2,16})】""").findAll(text).forEach { m ->
                                recordExactName(m.groupValues[1], allowSingleChar = false)
                            }
                        }

                        if (text.contains("待在这里")) {
                            val prefix = text.substringBefore("正待在这里").substringBefore("待在这里")
                            prefix.split('、', '，', ' ', '\u3000', '/', '／', '和', '与', '[', ']', '［', '］')
                                .forEach { token -> recordExactName(token, allowSingleChar = true) }
                        }

                        val roomHint =
                            text.contains("同行中") || text.contains("同室") ||
                                text.contains("在场") || text.contains("这里有")
                        if (roomHint) {
                            if (text.contains("同行中")) {
                                val beforeCompanion =
                                    text.substringBefore("同行中")
                                        .substringAfterLast('：')
                                        .substringAfterLast(':')
                                beforeCompanion
                                    .split('、', '，', ' ', '\u3000', '/', '／', '[', ']', '［', '］', '和', '与')
                                    .forEach { token -> recordExactName(token, allowSingleChar = true) }
                            }
                            val body =
                                text.substringAfter("同行中", text)
                                    .substringAfter("同室", text)
                                    .substringAfter("在场", text)
                                    .substringAfter("这里有", text)
                            body.split('、', '，', ' ', '\u3000', '/', '／', '：', ':', '[', ']', '［', '］')
                                .forEach { token -> recordExactName(token, allowSingleChar = true) }
                        }
                    }
                    names.entries.take(6).map { it.key to it.value }
                }
            lastRoomNames.value = computed
            value = computed
        }

    val detectedPrimaryCardSrc =
        remember(lines, cardMark.value, activePrimary) {
            if (activePrimary.isNullOrBlank()) return@remember null
            var found: String? = null
            var foundBtn: String? = null
            val from = (lines.size - 400).coerceAtLeast(0)
            for (i in lines.indices.reversed()) {
                if (i < from) break
                if (cardMark.value > 0L && lines[i].uid <= cardMark.value) break
                for (entry in lines[i].entries) {
                    for (seg in entry.segments) {
                        val src = seg.image?.src
                        if (src != null &&
                            (src.contains("DUEL", ignoreCase = true) || src.endsWith("_TARGET", ignoreCase = true))
                        ) {
                            found = src
                            foundBtn = entry.button?.value?.trim()
                        }
                    }
                }
                if (found != null) break
            }
            found?.let { it to foundBtn }
        }
    LaunchedEffect(detectedPrimaryCardSrc) {
        if (detectedPrimaryCardSrc != null) lastCardSrc.value = detectedPrimaryCardSrc
    }
    val primaryCardHit = detectedPrimaryCardSrc ?: lastCardSrc.value

    val computedCast =
        remember(
            gameDir,
            activePrimary,
            hud?.characters,
            activeSummoned,
            roomNamesFromText,
            isLandscape,
        ) {
            val result = ArrayList<StageActor>()
            val primaryClean = EraSpriteStore.cleanCharacterName(activePrimary)

            fun tryAddGameActor(
                raw: String?,
                primary: Boolean,
                charaNoIn: Int? = null,
            ) {
                val clean = EraSpriteStore.cleanCharacterName(raw)
                if (clean.isEmpty() || clean.any { it in "<>＜＞" }) return
                if (clean in RANDOM_NPC_NAMES) return
                if (activeSummoned.any {
                        EraSpriteStore.cleanCharacterName(it.name).equals(clean, ignoreCase = true) ||
                            EraSpriteStore.cleanCharacterName(it.callName).equals(clean, ignoreCase = true)
                    }
                ) {
                    return
                }
                val matchedExisting =
                    result.firstOrNull { it.customCard == null && isSameCharacterName(it.displayName, clean) }
                val rawResolved =
                    charaNoIn
                        ?: matchedExisting?.charaNo
                        ?: knownButtonCharaIds[clean]
                        ?: EraCharaTable.idForExact(gameDir, clean)
                        ?: EraCharaTable.idFor(gameDir, clean)
                val resolvedNo =
                    if (isOcgGame) {
                        rawResolved
                    } else {
                        rawResolved?.takeIf {
                            it !in EraCustomCharaStore.CUSTOM_ID_MIN..EraCustomCharaStore.CUSTOM_ID_MAX
                        }
                    }
                if (resolvedNo == null) return

                val isTargetPrimary =
                    primary || (primaryClean.isNotEmpty() && isSameCharacterName(primaryClean, clean))
                val hasCompleteStanding = EraSpriteStore.hasStandingPortraitAssets(gameDir, clean, resolvedNo)
                val hasOcgDuelAsset =
                    isOcgGame &&
                        com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader.hasOcgCharacterAsset(
                            context = null,
                            gameDir = gameDir,
                            charaNo = resolvedNo,
                        )
                val allowOcgCard = hasOcgDuelAsset || (isTargetPrimary && primaryCardHit != null)
                if (!hasCompleteStanding && !allowOcgCard) {
                    return
                }
                val stableKey = "id:$resolvedNo"
                val dup =
                    result.indexOfFirst {
                        it.customCard == null &&
                            (
                                it.key == stableKey ||
                                    (resolvedNo != null && it.charaNo == resolvedNo) ||
                                    isSameCharacterName(it.displayName, clean)
                            )
                    }
                if (dup >= 0) {
                    val old = result[dup]
                    val longerName =
                        if (clean.length > old.displayName.length) clean else old.displayName
                    result[dup] =
                        old.copy(
                            key = if (old.key.startsWith("id:")) old.key else stableKey,
                            displayName = longerName,
                            charaNo = old.charaNo ?: resolvedNo,
                            isPrimary = old.isPrimary || isTargetPrimary,
                        )
                    return
                }
                result +=
                    StageActor(
                        key = stableKey,
                        displayName = clean,
                        charaNo = resolvedNo,
                        isPrimary = isTargetPrimary,
                        customCard = null,
                    )
            }

            tryAddGameActor(activePrimary, primary = true)

            activeSummoned.forEach { card ->
                val clean = EraSpriteStore.cleanCharacterName(card.name).ifEmpty { card.name }
                val customKey = "custom:${card.id}"
                if (result.none { it.key == customKey }) {
                    result +=
                        StageActor(
                            key = customKey,
                            displayName = clean,
                            charaNo = card.charaNo,
                            isPrimary = result.none { it.isPrimary },
                            customCard = card,
                        )
                }
            }

            roomNamesFromText.forEach { (n, id) ->
                tryAddGameActor(n, primary = result.isEmpty(), charaNoIn = id)
            }
            hud?.characters.orEmpty().forEach { ch ->
                tryAddGameActor(ch.name, primary = result.isEmpty())
            }

            val capped = result.take(if (isLandscape) 6 else 5)
            capped.forEach { actor ->
                if (actor.key !in roomSlotOrder) {
                    roomSlotOrder.add(actor.key)
                }
            }
            val summary =
                buildString {
                    append("primary=").append(activePrimary ?: "-")
                    append(
                        " hudChars=",
                    ).append(hud?.characters.orEmpty().joinToString(",") { "${it.name}${if (it.isCompanion) "*" else ""}" })
                    append(" cast=").append(capped.joinToString(",") { "${it.displayName}#${it.charaNo ?: "?"}" })
                }
            EraSpriteStore.recordStageSummary(summary)
            capped.sortedBy { actor ->
                val idx = roomSlotOrder.indexOf(actor.key)
                if (idx >= 0) idx else 999
            }
        }

    val hasRoomHudContext =
        activePlace != null || hud?.target != null || hud?.characters?.isNotEmpty() == true
    LaunchedEffect(
        computedCast,
        allButtons.isNotEmpty(),
        isMoveScreen,
        activeSummoned,
        hasRoomHudContext,
        activePlace,
        freezeStage,
    ) {
        if (freezeStage && stableCastState.value.isNotEmpty()) return@LaunchedEffect
        if (stableCastState.value.isEmpty() || (allButtons.isNotEmpty() && !isMoveScreen && hasRoomHudContext)) {
            stableCastState.value = computedCast
        } else {
            val customIds = activeSummoned.map { it.id }.toSet()
            val curCustomIds = stableCastState.value.mapNotNull { it.customCard?.id }.toSet()
            if (customIds != curCustomIds) {
                stableCastState.value = computedCast
            }
        }
    }
    val cast = stableCastState.value.ifEmpty { computedCast }
    val primaryFavorTier = remember(hud?.target?.favor, intimate) { parseEraFavorTier(hud?.target?.favor, intimate) }

    if (cast.isEmpty()) return

    val interactions = remember(gameDir) { mutableStateMapOf<String, PortraitInteractionState>() }
    val frameCache = remember(gameDir) { LinkedHashMap<String, Bitmap>(16, 0.75f, true) }
    val rememberedPackSelectors = remember(gameDir) { mutableStateMapOf<Int, String>() }
    val latestPackSelectors =
        remember(lines.lastOrNull()?.uid, gameDir) {
            extractCharacterPackSelectors(lines)
        }
    val primaryActor = remember(cast) { cast.firstOrNull { it.isPrimary } }
    val hudMatchesPrimary =
        remember(hud?.target?.name, primaryActor?.displayName) {
            val t = hud?.target?.name?.trim().orEmpty()
            val p = primaryActor?.displayName.orEmpty()
            t.isNotEmpty() && p.isNotEmpty() && isSameCharacterName(t, p)
        }
    LaunchedEffect(latestPackSelectors, portraitPack, primaryActor?.charaNo, hudMatchesPrimary, freezeStage) {
        if (freezeStage) return@LaunchedEffect
        latestPackSelectors.forEach { (cid, selector) ->
            rememberedPackSelectors[cid] = selector
        }
        val pid = primaryActor?.charaNo
        if (pid != null && hudMatchesPrimary && !portraitPack.isNullOrBlank()) {
            rememberedPackSelectors[pid] = portraitPack
        }
    }
    LaunchedEffect(portraitRevision) {
        val pKey = primaryActor?.key
        if (portraitRevision > 0 && pKey != null) {
            frameCache.keys.removeAll { it.startsWith("$pKey|") }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val total = cast.size
        // 竖屏专属底部抬升：稳稳站在全宽对话框（bottom ~208dp）正上方中央黄金主视觉区，绝不被糊脸！
        val portraitBaseLiftDp =
            if (isLandscape) {
                0.dp
            } else {
                (maxHeight * 0.215f).coerceIn(182.dp, 224.dp)
            }

        cast.forEachIndexed { index, actor ->
            key(actor.key) {
                val state =
                    interactions.getOrPut(actor.key) {
                        PortraitInteractionState().also { st ->
                            when (actor.customCard?.save?.clothingTag) {
                                "裸" -> st.clothingState = EraClothingState.NUDE
                                "下着" -> st.clothingState = EraClothingState.DISHEVELED
                                "半裸" -> st.clothingState = EraClothingState.LOOSENED
                            }
                        }
                    }

                LaunchedEffect(
                    intimate,
                    actor.key,
                    hud?.target?.clothesTop,
                    hud?.target?.clothesBottom,
                ) {
                    if (actor.isPrimary) state.syncFromHud(hud, intimate)
                }
                LaunchedEffect(lastPickedSeq, actor.key) {
                    if (actor.isPrimary && lastPickedSeq > 0 && lastPickedCommand != null) {
                        state.onCommandPicked(lastPickedCommand, intimate, actor.displayName)
                    }
                }

                val aiVisualDirective = EraDialogueBridge.latestVisualDirective
                LaunchedEffect(aiVisualDirective?.seq, actor.key) {
                    val dir = aiVisualDirective ?: return@LaunchedEffect
                    val speakerName = dir.speaker?.trim().orEmpty()
                    val matchesActor =
                        if (speakerName.isNotEmpty()) {
                            isSameCharacterName(actor.displayName, speakerName)
                        } else {
                            actor.isPrimary
                        }
                    if (!matchesActor) return@LaunchedEffect
                    dir.expression?.let { expr ->
                        state.expression = expr
                    }
                    dir.action?.takeIf { it != PortraitActionType.NONE }?.let { act ->
                        state.triggerAction(act)
                    }
                }

                val slotOffsetDp =
                    if (total == 1) {
                        if (isLandscape) -(maxWidth * 0.06f) else 0.dp
                    } else {
                        val spacing =
                            if (isLandscape) {
                                (maxWidth * (if (total > 4) 0.15f else 0.20f)).coerceAtMost(220.dp)
                            } else {
                                (maxWidth * (if (total > 3) 0.19f else 0.26f)).coerceAtMost(140.dp)
                            }
                        spacing * (index - (total - 1) / 2f)
                    }

                val baseHeightDp =
                    if (isLandscape) {
                        if (actor.customCard != null) {
                            maxHeight * 0.88f
                        } else {
                            maxHeight * (if (actor.isPrimary) 0.82f else 0.72f)
                        }
                    } else {
                        // 竖屏黄金主视觉占比（头顶留状态栏星空呼吸感，脚底贴合对话框上沿）
                        if (actor.customCard != null) {
                            maxHeight * 0.58f
                        } else {
                            maxHeight * (if (actor.isPrimary) 0.56f else 0.47f)
                        }
                    }

                val verticalOffsetDp =
                    if (isLandscape) {
                        0.dp
                    } else {
                        -(portraitBaseLiftDp + if (!actor.isPrimary && total > 1) 12.dp else 0.dp)
                    }

                val dimFactor = 1f

                val isCurrentEngineTarget =
                    remember(hud?.target?.name, actor.displayName) {
                        val t = hud?.target?.name?.trim().orEmpty()
                        t.isNotEmpty() && isSameCharacterName(t, actor.displayName)
                    }
                val switchBtn =
                    remember(allButtons, actor.displayName, actor.charaNo, isCurrentEngineTarget) {
                        if (isCurrentEngineTarget || actor.customCard != null) {
                            null
                        } else {
                            val nameMatches =
                                allButtons.filter { item ->
                                    val cl = EraSpriteStore.cleanCharacterName(item.label)
                                    cl.isNotEmpty() && !cl.any { it in "<>＜＞" } &&
                                        isSameCharacterName(actor.displayName, cl)
                                }
                            nameMatches.firstOrNull { item ->
                                val id = item.button.value.trim().toIntOrNull()
                                id != null && (id in 1001..1999 || id in 4001..4999)
                            } ?: allButtons.firstOrNull { item ->
                                val id = item.button.value.trim().toIntOrNull()
                                actor.charaNo != null &&
                                    (id == 1000 + actor.charaNo || id == 4000 + actor.charaNo)
                            } ?: nameMatches.firstOrNull()
                        }
                    }

                val actorCardHint =
                    remember(lines.lastOrNull()?.uid, actor.key) {
                        if (actor.isPrimary || actor.customCard != null) {
                            null
                        } else {
                            var hit: String? = null
                            outer@ for (line in lines.takeLast(400).asReversed()) {
                                for (entry in line.entries) {
                                    if (entry.button == null) continue
                                    val label = entry.segments.joinToString("") { it.text }
                                    val cl = EraSpriteStore.cleanCharacterName(label)
                                    if (cl.length >= 2 && isSameCharacterName(actor.displayName, cl)) {
                                        for (seg in entry.segments) {
                                            val src = seg.image?.src
                                            if (src != null && (src.contains("DUEL") || src.endsWith("_TARGET"))) {
                                                hit = src
                                                break@outer
                                            }
                                        }
                                    }
                                }
                            }
                            hit
                        }
                    }

                val effectiveActorPack =
                    if (actor.isPrimary) {
                        val ownImgPack = actor.charaNo?.let { cid -> latestPackSelectors[cid] }
                        val livePrimaryPack = if (hudMatchesPrimary) portraitPack else null
                        val savedPack = actor.charaNo?.let { cid -> rememberedPackSelectors[cid] }
                        ownImgPack ?: livePrimaryPack ?: savedPack ?: "DEFAULT"
                    } else {
                        actor.charaNo?.let { cid ->
                            latestPackSelectors[cid] ?: rememberedPackSelectors[cid]
                        } ?: "DEFAULT"
                    }
                SingleActorStageLayer(
                    actor = actor,
                    gameDir = gameDir,
                    primaryCardHit =
                        if (actor.isPrimary && actor.customCard == null) {
                            primaryCardHit
                        } else {
                            actorCardHint?.let { it to null }
                        },
                    baseHeightDp = baseHeightDp,
                    maxWidth = maxWidth,
                    slotOffsetDp = slotOffsetDp,
                    verticalOffsetDp = verticalOffsetDp,
                    isLandscape = isLandscape,
                    totalActors = total,
                    dimFactor = dimFactor,
                    isPrimary = actor.isPrimary,
                    isCurrentTarget = isCurrentEngineTarget,
                    isOcgGame = isOcgGame,
                    intimate = intimate,
                    ambient = ambient,
                    interactionState = state,
                    frameCache = frameCache,
                    availableButtons = availableButtons,
                    switchButton = switchBtn,
                    portraitPack = effectiveActorPack,
                    portraitVariants = portraitVariants,
                    portraitRevision = if (actor.isPrimary) portraitRevision else 0,
                    freezeStage = freezeStage,
                    favorTier = primaryFavorTier,
                    touchEnabled = touchEnabled,
                    onPickCommand = { cmd ->
                        onPickCommand?.invoke(cmd)
                        actor.customCard?.let { onSaveCustomCardState?.invoke(it, state) }
                    },
                    onAfterInteract = { actor.customCard?.let { onSaveCustomCardState?.invoke(it, state) } },
                )
            }
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun BoxWithConstraintsScope.SingleActorStageLayer(
    actor: StageActor,
    gameDir: String,
    primaryCardHit: Pair<String, String?>?,
    baseHeightDp: Dp,
    maxWidth: Dp,
    slotOffsetDp: Dp,
    verticalOffsetDp: Dp,
    isLandscape: Boolean,
    totalActors: Int,
    dimFactor: Float,
    isPrimary: Boolean,
    isCurrentTarget: Boolean = isPrimary,
    isOcgGame: Boolean = false,
    intimate: Boolean,
    ambient: Color?,
    interactionState: PortraitInteractionState,
    frameCache: MutableMap<String, Bitmap>,
    availableButtons: List<TurnButtonItem>,
    switchButton: TurnButtonItem?,
    portraitPack: String? = null,
    portraitVariants: List<String> = emptyList(),
    portraitRevision: Int = 0,
    freezeStage: Boolean = false,
    favorTier: EraFavorTier = EraFavorTier.LOW,
    touchEnabled: Boolean = true,
    onPickCommand: (TurnButtonItem) -> Unit,
    onAfterInteract: () -> Unit,
) {
    val context = LocalContext.current
    val heightPx = with(LocalDensity.current) { baseHeightDp.roundToPx() }
    val bitmapState = remember(gameDir, actor.key) { mutableStateOf<Bitmap?>(null) }

    val variantKey = remember(portraitVariants) { portraitVariants.sorted().joinToString(",") }
    val cacheKey =
        "${actor.key}|${actor.charaNo}|${actor.customCard?.portraitPath}|" +
            "${interactionState.clothingState.spriteTag}|${interactionState.expression.name}|" +
            "$intimate|$heightPx|${primaryCardHit?.first}|" +
            "${portraitPack.orEmpty()}|$variantKey|$portraitRevision"

    LaunchedEffect(cacheKey, freezeStage) {
        if (freezeStage && bitmapState.value != null && !bitmapState.value!!.isRecycled) {
            return@LaunchedEffect
        }
        if (actor.customCard == null && actor.charaNo == null) {
            bitmapState.value = null
            return@LaunchedEffect
        }
        val cached = frameCache[cacheKey]
        if (cached != null && !cached.isRecycled) {
            if (bitmapState.value !== cached) {
                bitmapState.value = cached
            }
            return@LaunchedEffect
        }

        val loaded =
            runCatching {
                withContext(Dispatchers.IO) {
                    val customCard = actor.customCard
                    if (customCard != null) {
                        val customPath = customCard.portraitPath
                        if (!customPath.isNullOrBlank()) {
                            val file = File(customPath)
                            if (file.isFile) {
                                val raw = EraSpriteStore.decodeBounded(file, 2048)
                                if (raw != null) {
                                    val cut =
                                        EraAnimeCutout.processIfOpaque(
                                            context,
                                            "custom|${actor.key}|${file.lastModified()}",
                                            raw,
                                            forceCard = true,
                                        )
                                    val trimmed = trimPortraitMargins(cut)
                                    if (cut !== raw && cut !== trimmed) cut.recycle()
                                    return@withContext trimmed
                                }
                            }
                        }

                        val customNo = customCard.charaNo
                        val assetDefault =
                            runCatching {
                                context.assets.open("era-custom/${customNo}_default.webp").use { stream ->
                                    android.graphics.BitmapFactory.decodeStream(stream)
                                }
                            }.getOrNull()
                                ?: runCatching {
                                    context.assets.open("era-custom/default.webp").use { stream ->
                                        android.graphics.BitmapFactory.decodeStream(stream)
                                    }
                                }.getOrNull()
                        if (assetDefault != null) {
                            return@withContext trimPortraitMargins(
                                EraAnimeCutout.processIfOpaque(
                                    context,
                                    "asset|$customNo",
                                    assetDefault,
                                    forceCard = false,
                                ),
                            )
                        }
                        return@withContext null
                    }

                    val safeCharaNo =
                        actor.charaNo?.takeIf {
                            it !in EraCustomCharaStore.CUSTOM_ID_MIN..EraCustomCharaStore.CUSTOM_ID_MAX
                        }
                    val activeMoods =
                        when {
                            interactionState.expression != EraExpression.NORMAL -> interactionState.expression.keywords
                            intimate || interactionState.clothingState == EraClothingState.NUDE ->
                                EraExpression.AROUSED.keywords
                            else -> EraExpression.NORMAL.keywords
                        }
                    val portrait =
                        runCatching {
                            EraSpriteStore.loadPortrait(
                                gameDir = gameDir,
                                name = actor.displayName,
                                charaNoHint = safeCharaNo,
                                heightPx = heightPx,
                                intimate = interactionState.clothingState == EraClothingState.NUDE,
                                clothingTag = interactionState.clothingState.spriteTag,
                                preferredMoods = activeMoods,
                                portraitPack = portraitPack,
                                variantHints = portraitVariants,
                            )
                        }.getOrNull()
                    if (portrait != null) {
                        val cutoutKey =
                            "$gameDir|${actor.key}|${portrait.alias}|${portrait.file.name}|" +
                                "${portrait.crop?.toShortString().orEmpty()}|" +
                                "${interactionState.clothingState.spriteTag}|$intimate|${portraitPack.orEmpty()}"
                        val unboxed =
                            EraAnimeCutout.processIfOpaque(
                                context,
                                cutoutKey,
                                portrait.bitmap,
                            )
                        val trimmed = trimPortraitMargins(unboxed)
                        if (trimmed.height < 100 || trimmed.width > (trimmed.height * 1.45f).toInt()) {
                            return@withContext null
                        }
                        return@withContext trimmed
                    }

                    if (isOcgGame) {
                        val ocgId =
                            actor.charaNo
                                ?: EraCharaTable.idForExact(gameDir, actor.displayName)
                                ?: EraCharaTable.idFor(gameDir, actor.displayName)
                                ?: EraCardImageSource.characterIdByName(context, actor.displayName)
                        if (ocgId != null && ocgId > 0) {
                            val hit =
                                com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader
                                    .loadOcgStagePortraitDuelFirst(
                                        context = context,
                                        gameDir = gameDir,
                                        charaNo = ocgId,
                                        maxDim = 1024,
                                    )
                            if (hit != null) {
                                val cut =
                                    EraAnimeCutout.processIfOpaque(
                                        context = context,
                                        sourceKey = "ocg_duel_v3|$gameDir|$ocgId|${hit.sourceTag}",
                                        raw = hit.bitmap,
                                        forceCard = true,
                                    )
                                return@withContext trimPortraitMargins(cut)
                            }
                        }
                    }

                    if (!actor.isPrimary && !isOcgGame) return@withContext null

                    val cid =
                        safeCharaNo
                            ?: EraSpriteStore.resolveCharacterId(gameDir, actor.displayName)
                                ?.takeIf { it !in EraCustomCharaStore.CUSTOM_ID_MIN..EraCustomCharaStore.CUSTOM_ID_MAX }
                            ?: EraCardImageSource.characterIdByName(context, actor.displayName)
                    val fallbackCard =
                        when {
                            cid != null -> "DUEL/${cid}_DUEL.webp"
                            else -> primaryCardHit?.first
                        }
                    if (fallbackCard != null) {
                        val cardRaw =
                            EraSpriteStore.loadCardImage(
                                gameDir = gameDir,
                                src = fallbackCard,
                                fallbackName = actor.displayName,
                                context = context,
                                buttonValue = primaryCardHit?.second,
                                characterName = actor.displayName,
                            )
                        if (cardRaw != null) {
                            return@withContext EraAnimeCutout.processIfOpaque(
                                context,
                                "$gameDir|$fallbackCard|${cid ?: actor.displayName}",
                                cardRaw,
                                forceCard = true,
                            )
                        }
                    }
                    null
                }
            }.getOrNull()

        if (loaded != null) {
            frameCache[cacheKey] = loaded
            var totalBytes = frameCache.values.sumOf { it.allocationByteCount.toLong() }
            val iter = frameCache.entries.iterator()
            while ((frameCache.size > 12 || totalBytes > 48L * 1024 * 1024) && iter.hasNext()) {
                val oldest = iter.next()
                if (oldest.key == cacheKey) break
                totalBytes -= oldest.value.allocationByteCount.toLong()
                iter.remove()
            }
            bitmapState.value = loaded
        } else if (bitmapState.value?.isRecycled == true) {
            bitmapState.value = null
        }
    }

    val bmp = bitmapState.value
    val depthSourceKey =
        "$gameDir|${actor.key}|${actor.charaNo}|${interactionState.clothingState.spriteTag}|" +
            "${portraitPack.orEmpty()}|${actor.customCard?.portraitPath.orEmpty()}"
    val depthBmp by
        produceState<Bitmap?>(initialValue = null, bmp, depthSourceKey) {
            val active = bmp
            if (active == null || active.isRecycled) {
                value = null
                return@produceState
            }
            if (!isPrimary) delay(180L)
            value = EraDepthEstimator.estimateOrLoad(context, depthSourceKey, active)
        }
    val handleTap: (PortraitHitZone) -> Unit = { zone ->
        interactionState.onTap(
            zone = zone,
            characterName = actor.displayName,
            intimate = intimate,
            availableButtons = if (isCurrentTarget) availableButtons else emptyList(),
            onTriggerCommand = onPickCommand,
            favorTier = favorTier,
        )
        onAfterInteract()
        if (!isCurrentTarget && switchButton != null) {
            onPickCommand(switchButton)
        }
    }
    val handleLongPress: (PortraitHitZone) -> Boolean = { zone ->
        interactionState.onLongPressHeartbeat(
            zone = zone,
            characterName = actor.displayName,
            intimate = intimate,
            availableButtons = if (isCurrentTarget) availableButtons else emptyList(),
            onTriggerCommand = onPickCommand,
            favorTier = favorTier,
        ).also { onAfterInteract() }
    }
    val handleSwipe: (PortraitHitZone, Boolean) -> Unit = { zone, up ->
        interactionState.onVerticalSwipe(
            zone,
            up,
            actor.displayName,
            intimate,
            if (isCurrentTarget) availableButtons else emptyList(),
            favorTier,
        )
        onAfterInteract()
        if (!isCurrentTarget && switchButton != null) {
            onPickCommand(switchButton)
        }
    }

    if (bmp != null) {
        val aspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
        val widthCap =
            if (isLandscape) {
                when {
                    actor.customCard != null -> 0.52f
                    isPrimary -> 0.45f
                    else -> 0.34f
                }
            } else {
                // 竖屏解放立绘宽度，告别小方块压缩！
                when {
                    actor.customCard != null -> 0.86f
                    isPrimary && totalActors <= 1 -> 0.86f
                    isPrimary -> 0.72f
                    else -> 0.56f
                }
            }
        val lowResCap = if (isLandscape) 190.dp else 260.dp
        val heightLimit =
            if (actor.customCard == null && bmp.height < 260) {
                minOf(baseHeightDp, lowResCap)
            } else {
                baseHeightDp
            }
        val fitted = minOf(heightLimit, maxWidth * widthCap / aspect.coerceAtLeast(0.2f))
        val zOrder = if (isPrimary) 2f else 1f
        CrispPortraitCanvas(
            bitmap = bmp,
            renderHeightDp = fitted,
            ambient = ambient,
            animate = true,
            touchEnabled = touchEnabled,
            intimate = intimate,
            dimFactor = dimFactor,
            interactionState = interactionState,
            onCharacterTap = handleTap,
            onCharacterLongPressTick = handleLongPress,
            onCharacterVerticalSwipe = handleSwipe,
            depthBitmap = depthBmp,
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(zOrder)
                    .offset(x = slotOffsetDp, y = verticalOffsetDp),
        )
    }
}
