@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.duel.EraDuelProtocolParser
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraCharaTable
import com.mistbell.tavern.v3.feature.era.ui.EraClothingState
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
import com.mistbell.tavern.v3.feature.era.ui.EraFavorTier
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import com.mistbell.tavern.v3.feature.era.ui.parseEraFavorTier
import com.mistbell.tavern.v3.feature.era.ui.stripFontLoadFailureText

private val SEPARATOR_REGEX = Regex("""^[\s\u3000\u2500-\u257F\u2010-\u2015\uFE30-\uFE4F_=＝＿\-－*~～￣‾・·]+$""")
private val PALAM_NOISE_REGEX = Regex("""[■□▪▫▬▭▰▱█▓▒░▅▆▇▄▃▂|｜│┃\s\u3000]+""")
private val FOLD_SECTION_REGEX = Regex("""^[▼▲▽△▶▷]\s*[\[［][+\-＋－][\]］]""")
private val OCG_STAMINA_REGEX =
    Regex("""(?:【\s*体力\s*】|体力)\s*[^\d\n(（]{0,20}[(（]\s*([\d,]+)\s*/\s*([\d,]+)\s*[)）]""")
private val OCG_ENERGY_REGEX =
    Regex("""(?:【\s*(?:精气|精気|气力|気力)\s*】|精气|精気|气力|気力)\s*[^\d\n(（]{0,20}[(（]\s*([\d,]+)\s*/\s*([\d,]+)\s*[)）]""")
private val OCG_DESIRE_REGEX =
    Regex("""(?:欲求不满度?|欲求不満度?|兴奋度?|興奮度?|发情度?)\s*[:：]?\s*(\d{1,3})\s*%?""")
private val SPEAKER_QUOTE_REGEX = Regex("""^([^\s「『“：:]{1,14})[：:]?\s*([「『“].+[」』”])$""")
private val QUOTED_ONLY_REGEX = Regex("""^([「『“].+[」』”])$""")
private val FRACTION_PAIR_REGEX = Regex("""([\d,]+)\s*/\s*([\d,]+)""")
private val CLOCK_HOURS_MINS_REGEX = Regex("""(\d{1,2})\s*[:：点時]\s*(\d{1,2})""")
private val DIFF_NUM_REGEX = Regex("""差分\s*[\[［(（:：]?\s*(\d+)""")
private val CHANCE_PCT_REGEX = Regex("""(?:逆推|推倒)(?:概率|几率|確率)[^\d]{0,8}(\d{1,3})\s*%""")

private val SCENE_RETURN_TO_DUEL_KEYWORDS =
    listOf("返回决斗", "デュエルに戻る", "决斗に戻る", "结束接触", "结束调教", "停止触摸", "返回牌桌")
private val TAKE_CONTROL_KEYWORDS =
    listOf(
        "取回主导位", "取回主导权", "夺回主导", "主导位", "主导权", "反客为主",
        "解除推倒", "停止推倒", "挣脱", "离开被窝", "停止猥亵", "放开她",
        "结束调教", "调教结束", "停止调教",
    )
private val QUICK_REPEAT_KEYWORDS =
    listOf("上次调教指令", "上上次调教指令", "上次指令", "前回コマンド")
private val MORNING_REVERSE_KEYWORDS =
    listOf("逆推", "被推倒", "跨坐", "压倒", "按住", "骑在身上", "推倒了你", "无法动弹", "晨勃", "醒来时已经被")
private val PUSHDOWN_REFUSE_KEYWORDS =
    listOf("无法推倒", "推倒失败", "被推开了", "拒绝了", "现在不行", "还不可以", "甩开了你的手")
private val SYSTEM_TOGGLE_CODES =
    setOf("2000", "2001", "2002", "2003", "2004", "2010", "2011", "2015", "2016", "8000", "8001")

/** 构建「触摸怪兽 (CARD_REACT)」UI 状态。 */
internal fun buildOcgCardReactState(
    proto: OcgParsedProtocolFrame?,
    turnSlice: List<TurnDisplayLine>,
    tailSlice: List<TurnDisplayLine>,
    allButtons: List<TurnButtonItem>,
    awaiting: TurnAwaiting,
    hud: EraHud,
    gameDir: String?,
): OcgCardReactUiState {
    val f = proto?.fields.orEmpty()
    val protoCardId = f.getOrNull(3)?.toIntOrNull() ?: 0
    val protoArtId = f.getOrNull(4)?.toIntOrNull() ?: protoCardId
    val protoAltArt = f.getOrNull(5)?.toIntOrNull() ?: 0
    val protoCharaNo = f.getOrNull(6)?.toIntOrNull() ?: -1
    val protoSlot = f.getOrNull(7)?.toIntOrNull() ?: -1
    val protoSelf = f.getOrNull(8) != "O"
    val protoFavor = f.getOrNull(9)?.takeIf { it.isNotBlank() && it != "-1" }
    val protoStam = f.getOrNull(10)?.toIntOrNull()
    val protoMaxStam = f.getOrNull(11)?.toIntOrNull()
    val protoEne = f.getOrNull(12)?.toIntOrNull()
    val protoMaxEne = f.getOrNull(13)?.toIntOrNull()
    val protoArousal = f.getOrNull(14)?.toIntOrNull() ?: 0
    val protoClothes = f.getOrNull(15)?.toIntOrNull() ?: 0
    val protoDiff = f.getOrNull(16)?.toIntOrNull() ?: 0
    val protoName = f.getOrNull(17)?.trim().orEmpty()

    val target = hud.target
    val resolvedName =
        protoName.ifEmpty {
            target?.name?.takeIf { it.isNotBlank() }
                ?: hud.characters.firstOrNull()?.name
                ?: "怪兽对象"
        }
    val cleanName = EraSpriteStore.cleanCharacterName(resolvedName).ifEmpty { resolvedName }
    val resolvedCharaNo =
        when {
            protoCharaNo > 0 -> protoCharaNo
            !gameDir.isNullOrBlank() ->
                EraCharaTable.idFor(gameDir, cleanName)
                    ?: EraSpriteStore.resolveCharacterId(gameDir, cleanName)
                    ?: protoCardId
            else -> protoCardId
        }

    val (hudStamCur, hudStamMax) = parseFraction(target?.body ?: hud.stamina)
    val (hudEneCur, hudEneMax) = parseFraction(target?.qi)
    val (rawStamCur, rawStamMax) = extractLatestFractionByRegex(tailSlice, OCG_STAMINA_REGEX)
    val (rawEneCur, rawEneMax) = extractLatestFractionByRegex(tailSlice, OCG_ENERGY_REGEX)
    val rawDesire = extractLatestIntByRegex(tailSlice, OCG_DESIRE_REGEX)

    val stamCur = protoStam?.takeIf { it > 0 } ?: hudStamCur ?: rawStamCur
    val stamMax = protoMaxStam?.takeIf { it > 0 } ?: hudStamMax ?: rawStamMax
    val eneCur = protoEne?.takeIf { it > 0 } ?: hudEneCur ?: rawEneCur
    val eneMax = protoMaxEne?.takeIf { it > 0 } ?: hudEneMax ?: rawEneMax
    val resolvedArousal =
        maxOf(protoArousal, target?.desire?.toIntOrNull() ?: 0, rawDesire ?: 0).coerceIn(0, 100)

    val beats = extractScriptBeats(turnSlice.ifEmpty { tailSlice.takeLast(24) })
    val spoken = beats.filter { it.isDialogue }.map { it.text }.takeLast(4)
    val narrative = beats.filterNot { it.isDialogue }.map { it.text }.takeLast(6)
    val combinedText = (spoken + narrative).joinToString("\n")

    // 1) 返回决斗按钮
    val returnBtn =
        allButtons.firstOrNull { btn ->
            SCENE_RETURN_TO_DUEL_KEYWORDS.any { btn.label.contains(it, ignoreCase = true) }
        }
    val returnKey = returnBtn?.let { "${it.button.value}|${it.label}" }

    // 2) 主导权 / 脱身置顶按钮（取回主导位、解除推倒、挣脱等，绝不淹没在底部列表）
    val takeControlBtns =
        allButtons.filter { btn ->
            val k = "${btn.button.value}|${btn.label}"
            if (k == returnKey) return@filter false
            val l = btn.label.trim()
            val v = btn.button.value.trim()
            TAKE_CONTROL_KEYWORDS.any { l.contains(it) } || (v == "850" && l.length <= 8)
        }
    val takeControlKeys = takeControlBtns.map { "${it.button.value}|${it.label}" }.toSet()

    // 3) 仅收录真正的立绘/差分切换按钮（彻底剔除 ▼[+][MASTER] / ▼[-][TARGET] 折叠头）
    val diffButtons =
        allButtons.filter { btn ->
            val l = btn.label.trim()
            if (FOLD_SECTION_REGEX.containsMatchIn(l) || l.contains("[MASTER]") || l.contains("[TARGET]")) {
                return@filter false
            }
            l.contains("差分") || l.contains("颜立切替") || l.contains("简易颜表示") || l.contains("立绘")
        }
    val diffKeys = diffButtons.map { "${it.button.value}|${it.label}" }.toSet()

    // 4) 快捷重复指令与常规操作、系统折叠分流（0..999 指令永不误判进 systemButtons）
    val quickRepeatBtns = ArrayList<TurnButtonItem>()
    val systemButtons = ArrayList<TurnButtonItem>()
    val actionButtons = ArrayList<TurnButtonItem>()
    for (btn in allButtons) {
        val k = "${btn.button.value}|${btn.label}"
        if (k == returnKey || k in takeControlKeys || k in diffKeys) continue
        val code = btn.button.value.trim()
        val l = btn.label.trim()
        val numId = code.toIntOrNull()
        val isGameComId = numId != null && numId in 0..999
        val isUiDisplayToggle = isOcgUiDisplayToggleButton(btn)
        when {
            QUICK_REPEAT_KEYWORDS.any { l.contains(it) } -> quickRepeatBtns += btn
            !isGameComId &&
                (
                    isUiDisplayToggle ||
                        FOLD_SECTION_REGEX.containsMatchIn(l) ||
                        code in SYSTEM_TOGGLE_CODES ||
                        l.contains("[MASTER]") || l.contains("[TARGET]") || l.contains("[EX_COM]") ||
                        l.contains("能力表示") || l.contains("状态") || l.contains("说明") ||
                        l.contains("履历") || l.contains("设定") || l.contains("CONFIG", true)
                ) -> systemButtons += btn
            else -> actionButtons += btn
        }
    }

    val isReversed =
        takeControlBtns.any {
            it.label.contains("主导") || it.label.contains("挣脱") || it.label.contains("反客")
        } || allButtons.any { it.label.contains("任凭摆布") }

    return OcgCardReactUiState(
        sceneUid = proto?.uid ?: turnSlice.lastOrNull()?.uid ?: 0L,
        charaName = cleanName,
        charaNo = resolvedCharaNo,
        cardId = protoCardId,
        artId = if (protoArtId > 0) protoArtId else resolvedCharaNo,
        altArt = protoAltArt,
        diffIndex = if (protoDiff > 0) protoDiff else extractDiffIndexFromHud(hud, tailSlice),
        slot = protoSlot,
        isSelfMonster = protoSelf,
        favorText = protoFavor ?: target?.favor,
        staminaCur = stamCur,
        staminaMax = stamMax,
        energyCur = eneCur,
        energyMax = eneMax,
        arousal = resolvedArousal,
        emotionStars = target?.emotion ?: 0,
        reasonStars = target?.reason ?: 3,
        clothingState =
            resolveClothingState(
                protoClothesCode = protoClothes,
                clothesTop = target?.clothesTop,
                clothesBottom = target?.clothesBottom,
                contextText = combinedText,
                intimate = true,
            ),
        clothesTop = target?.clothesTop,
        clothesBottom = target?.clothesBottom,
        expression =
            inferExpressionFromContext(
                text = combinedText,
                arousal = resolvedArousal,
                isPushdown = false,
                isRefused = false,
            ),
        palams = cleanOcgPalams(target?.palams.orEmpty()),
        marks = target?.marks.orEmpty(),
        specialStates = target?.specialStates.orEmpty(),
        lastActionResult = target?.lastActionResult,
        statDeltas = target?.recentStatDeltas.orEmpty(),
        spokenLines = spoken,
        narrativeLines = narrative,
        actionButtons = actionButtons,
        systemButtons = systemButtons,
        diffToggleButtons = diffButtons,
        returnToDuelButton = returnBtn,
        takeControlButtons = takeControlBtns,
        quickRepeatButtons = quickRepeatBtns,
        isReversedControl = isReversed,
        awaitingTapAdvance = awaiting.isTapToAdvance && allButtons.isEmpty(),
        fromProtocol = proto != null,
    )
}

/** 构建「起床 / 起床被逆推 (MORNING_EVENT)」UI 状态。 */
internal fun buildOcgMorningState(
    proto: OcgParsedProtocolFrame?,
    turnSlice: List<TurnDisplayLine>,
    tailSlice: List<TurnDisplayLine>,
    allButtons: List<TurnButtonItem>,
    awaiting: TurnAwaiting,
    hud: EraHud,
    gameDir: String?,
): OcgMorningEventUiState {
    val f = proto?.fields.orEmpty()
    val protoCharaNo = f.getOrNull(3)?.toIntOrNull() ?: -1
    val t5 = f.getOrNull(4)?.toIntOrNull() ?: 0
    val t70 = f.getOrNull(5)?.toIntOrNull() ?: 0
    val t109 = f.getOrNull(6)?.toIntOrNull() ?: 0
    val f2015 = f.getOrNull(7)?.toIntOrNull() ?: 0
    val protoDiff = f.getOrNull(8)?.toIntOrNull() ?: 0
    val protoAlt = f.getOrNull(9)?.toIntOrNull() ?: 0
    val protoName = f.getOrNull(10)?.trim().orEmpty()

    val beats = extractScriptBeats(turnSlice.ifEmpty { tailSlice.takeLast(20) })
    val joined = beats.joinToString("\n") { it.text }
    val speakerFromBeats = beats.lastOrNull { !it.speaker.isNullOrBlank() }?.speaker
    val rawName =
        protoName.ifEmpty {
            hud.target?.name?.takeIf { it.isNotBlank() }
                ?: speakerFromBeats
                ?: hud.characters.firstOrNull()?.name
                ?: "来访角色"
        }
    val cleanName = EraSpriteStore.cleanCharacterName(rawName).ifEmpty { rawName }
    val charaNo =
        when {
            protoCharaNo > 0 -> protoCharaNo
            !gameDir.isNullOrBlank() ->
                EraCharaTable.idFor(gameDir, cleanName)
                    ?: EraSpriteStore.resolveCharacterId(gameDir, cleanName)
                    ?: -1
            else -> -1
        }

    val isReverse =
        t5 >= 2 ||
            t109 > 0 ||
            MORNING_REVERSE_KEYWORDS.any { joined.contains(it) } ||
            allButtons.any { it.label.contains("挣脱") || it.label.contains("逆推") || it.label.contains("反推") }

    val diffButtons =
        allButtons.filter { btn ->
            val l = btn.label
            l.contains("差分") || l.contains("立绘") || l.contains("颜立切替")
        }
    val diffKeys = diffButtons.map { "${it.button.value}|${it.label}" }.toSet()
    val choices = allButtons.filterNot { "${it.button.value}|${it.label}" in diffKeys }

    return OcgMorningEventUiState(
        sceneUid = proto?.uid ?: turnSlice.lastOrNull()?.uid ?: 0L,
        title = if (isReverse) "晨间逆推事件" else "晨间互动事件",
        dateText = hud.date,
        clockText = hud.clock,
        placeText = hud.place,
        charaName = cleanName,
        charaNo = charaNo,
        altArt = protoAlt,
        diffIndex = if (protoDiff > 0) protoDiff else extractDiffIndexFromHud(hud, tailSlice),
        favorText = hud.target?.favor ?: hud.characters.firstOrNull { it.name == cleanName }?.favor,
        isReversePushdown = isReverse,
        pushdownFlagT5 = if (t5 > 0) t5 else (if (isReverse) 2 else 0),
        cannotPushdownT70 = t70,
        pushedStartTimeT109 = t109,
        globalPushdownF2015 = f2015,
        expression =
            inferExpressionFromContext(
                text = joined,
                arousal = if (isReverse) 80 else 25,
                isPushdown = isReverse,
                isRefused = false,
            ),
        clothingState =
            resolveClothingState(
                protoClothesCode = if (isReverse) 1 else 0,
                clothesTop = hud.target?.clothesTop,
                clothesBottom = hud.target?.clothesBottom,
                contextText = joined,
                intimate = isReverse,
            ),
        beats = beats,
        choiceButtons = choices,
        diffToggleButtons = diffButtons,
        awaitingTapAdvance = awaiting.isTapToAdvance && choices.isEmpty(),
        fromProtocol = proto != null,
    )
}

/** 构建「推倒 (PUSHDOWN_EVENT)」UI 状态。 */
internal fun buildOcgPushdownState(
    proto: OcgParsedProtocolFrame?,
    turnSlice: List<TurnDisplayLine>,
    tailSlice: List<TurnDisplayLine>,
    allButtons: List<TurnButtonItem>,
    awaiting: TurnAwaiting,
    hud: EraHud,
    gameDir: String?,
): OcgPushdownUiState {
    val f = proto?.fields.orEmpty()
    val protoCharaNo = f.getOrNull(3)?.toIntOrNull() ?: -1
    val t5 = f.getOrNull(4)?.toIntOrNull() ?: 0
    val t70 = f.getOrNull(5)?.toIntOrNull() ?: 0
    val t109 = f.getOrNull(6)?.toIntOrNull() ?: 0
    val f2015 = f.getOrNull(7)?.toIntOrNull() ?: 0
    val protoChance = f.getOrNull(8)?.toIntOrNull()
    val protoTimeMin = f.getOrNull(9)?.toIntOrNull()
    val protoDiff = f.getOrNull(10)?.toIntOrNull() ?: 0
    val protoAlt = f.getOrNull(11)?.toIntOrNull() ?: 0
    val protoStr1350 = f.getOrNull(12)?.trim().orEmpty().ifEmpty { "推倒" }
    val protoName = f.getOrNull(13)?.trim().orEmpty()

    val beats = extractScriptBeats(turnSlice.ifEmpty { tailSlice.takeLast(20) })
    val joined = beats.joinToString("\n") { it.text }
    val target = hud.target
    val rawName =
        protoName.ifEmpty {
            target?.name?.takeIf { it.isNotBlank() }
                ?: beats.lastOrNull { !it.speaker.isNullOrBlank() }?.speaker
                ?: hud.characters.firstOrNull()?.name
                ?: "目标角色"
        }
    val cleanName = EraSpriteStore.cleanCharacterName(rawName).ifEmpty { rawName }
    val charaNo =
        when {
            protoCharaNo > 0 -> protoCharaNo
            !gameDir.isNullOrBlank() ->
                EraCharaTable.idFor(gameDir, cleanName)
                    ?: EraSpriteStore.resolveCharacterId(gameDir, cleanName)
                    ?: -1
            else -> -1
        }

    val isRefused = t70 > 0 || PUSHDOWN_REFUSE_KEYWORDS.any { joined.contains(it) }
    val isReverse =
        !isRefused &&
            (
                t5 == 2 ||
                    (t5 != 1 && t109 > 0) ||
                    joined.contains("逆推") ||
                    joined.contains("被推倒") ||
                    allButtons.any { it.label.contains("任凭摆布") || it.label.contains("挣脱") }
            )
    val isPlayerDom = !isRefused && !isReverse && (t5 == 1 || joined.contains("推倒了"))
    val role =
        when {
            isRefused -> OcgPushdownRole.REFUSED
            isReverse -> OcgPushdownRole.REVERSE_DOM
            isPlayerDom -> OcgPushdownRole.PLAYER_DOM
            else -> OcgPushdownRole.INITIATING
        }

    val chanceBoosted = joined.contains("逆推的概率上升") || target?.specialStates?.any { it.contains("发情") } == true
    val parsedChanceFromText = CHANCE_PCT_REGEX.find(joined)?.groupValues?.getOrNull(1)?.toIntOrNull()
    val desireVal = target?.desire?.toIntOrNull()
    val emotionStars = target?.emotion ?: 0
    val reasonStars = target?.reason ?: 3
    val estimatedChance =
        when {
            isRefused -> 0
            protoChance != null && protoChance in 0..100 -> protoChance
            parsedChanceFromText != null -> parsedChanceFromText.coerceIn(0, 100)
            else -> estimatePushdownChancePct(target?.favor, desireVal, emotionStars, reasonStars, chanceBoosted)
        }

    val refuseReason =
        if (isRefused) {
            beats.lastOrNull { b -> PUSHDOWN_REFUSE_KEYWORDS.any { b.text.contains(it) } }?.text
                ?: "当前条件未满足（TFLAG:70 无法推倒）"
        } else {
            null
        }

    val diffButtons =
        allButtons.filter { btn ->
            btn.label.contains("差分") || btn.label.contains("立绘") || btn.label.contains("颜立切替")
        }
    val diffKeys = diffButtons.map { "${it.button.value}|${it.label}" }.toSet()
    val interactiveBtns = allButtons.filterNot { "${it.button.value}|${it.label}" in diffKeys }

    val primaryBtns = ArrayList<TurnButtonItem>()
    val secondaryBtns = ArrayList<TurnButtonItem>()
    for (btn in interactiveBtns) {
        val l = btn.label
        val isSecondary =
            l.contains("放弃") || l.contains("取消") || l.contains("返回") ||
                l.contains("挣脱") || l.contains("推开") || l.contains("解除推倒") ||
                l.contains("拒绝")
        if (isSecondary) secondaryBtns += btn else primaryBtns += btn
    }
    if (primaryBtns.isEmpty() && secondaryBtns.isNotEmpty()) {
        primaryBtns += secondaryBtns
        secondaryBtns.clear()
    }

    return OcgPushdownUiState(
        sceneUid = proto?.uid ?: turnSlice.lastOrNull()?.uid ?: 0L,
        role = role,
        str1350Label = protoStr1350,
        charaName = cleanName,
        charaNo = charaNo,
        altArt = protoAlt,
        diffIndex = if (protoDiff > 0) protoDiff else extractDiffIndexFromHud(hud, tailSlice),
        favorText = target?.favor,
        trustText = target?.trust,
        desireValue = desireVal,
        emotionStars = emotionStars,
        reasonStars = reasonStars,
        pushdownFlagT5 =
            if (t5 > 0) {
                t5
            } else {
                when (role) {
                    OcgPushdownRole.PLAYER_DOM -> 1
                    OcgPushdownRole.REVERSE_DOM -> 2
                    else -> 0
                }
            },
        cannotPushdownT70 =
            if (t70 > 0) {
                t70
            } else if (isRefused) {
                1
            } else {
                0
            },
        pushedStartTimeT109 = t109,
        currentTimeMin = protoTimeMin ?: parseClockToMinutes(hud.clock),
        globalPushdownF2015 = f2015,
        estimatedChancePct = estimatedChance,
        chanceBoostedHint = chanceBoosted,
        refuseReason = refuseReason,
        expression =
            inferExpressionFromContext(
                text = joined,
                arousal = desireVal ?: if (isReverse) 85 else 60,
                isPushdown = !isRefused,
                isRefused = isRefused,
            ),
        clothingState =
            resolveClothingState(
                protoClothesCode = if (isPlayerDom || isReverse) 1 else 0,
                clothesTop = target?.clothesTop,
                clothesBottom = target?.clothesBottom,
                contextText = joined,
                intimate = isPlayerDom || isReverse,
            ),
        statDeltas = target?.recentStatDeltas.orEmpty(),
        specialStates = target?.specialStates.orEmpty(),
        beats = beats,
        primaryButtons = primaryBtns,
        secondaryButtons = secondaryBtns,
        diffToggleButtons = diffButtons,
        awaitingTapAdvance = awaiting.isTapToAdvance && interactiveBtns.isEmpty(),
        fromProtocol = proto != null,
    )
}

@Suppress("LoopWithTooManyJumpStatements")
private fun extractScriptBeats(lines: List<TurnDisplayLine>): List<OcgScriptBeat> {
    val out = ArrayList<OcgScriptBeat>(16)
    for (line in lines) {
        val rawOriginal = EraOcgSceneParser.lineText(line).trim()
        if (rawOriginal.isEmpty()) continue
        if (EraOcgSceneParser.isOcgSceneProtocolLine(rawOriginal) || EraDuelProtocolParser.isDuelProtocolLine(rawOriginal)) continue
        if (isFontLoadFailureText(rawOriginal)) continue
        val raw = stripFontLoadFailureText(rawOriginal).trim()
        if (isOcgScriptNoiseLine(raw)) continue
        if (FOLD_SECTION_REGEX.containsMatchIn(raw) || raw.contains("[PALAM]")) continue
        val allBtns = line.entries.isNotEmpty() && line.entries.all { it.button != null }
        if (allBtns && !raw.contains("「") && !raw.contains("『")) continue
        if (raw.contains("[MASTER]") || raw.contains("[TARGET]") || raw.contains("简易颜表示")) continue

        val speakerMatch = SPEAKER_QUOTE_REGEX.matchEntire(raw)
        if (speakerMatch != null) {
            out +=
                OcgScriptBeat(
                    uid = line.uid,
                    speaker = EraSpriteStore.cleanCharacterName(speakerMatch.groupValues[1]),
                    text = speakerMatch.groupValues[2].trim(),
                    isDialogue = true,
                )
            continue
        }
        if (QUOTED_ONLY_REGEX.matches(raw) || (raw.contains("「") && raw.contains("」"))) {
            out +=
                OcgScriptBeat(
                    uid = line.uid,
                    speaker = null,
                    text = raw,
                    isDialogue = true,
                )
            continue
        }
        val isNotice =
            raw.startsWith("【") || raw.startsWith("▸") ||
                raw.contains("概率上升") || raw.contains("好感度") || raw.contains("体力")
        out +=
            OcgScriptBeat(
                uid = line.uid,
                speaker = null,
                text = raw,
                isDialogue = false,
                isSystemNotice = isNotice,
            )
    }
    return out.takeLast(14)
}

private fun parseFraction(raw: String?): Pair<Int?, Int?> {
    if (raw.isNullOrBlank()) return null to null
    val m = FRACTION_PAIR_REGEX.find(raw) ?: return null to null
    val cur = m.groupValues[1].replace(",", "").toIntOrNull()
    val max = m.groupValues[2].replace(",", "").toIntOrNull()
    return cur to max
}

private fun extractLatestFractionByRegex(
    lines: List<TurnDisplayLine>,
    regex: Regex,
): Pair<Int?, Int?> {
    for (line in lines.asReversed()) {
        val m = regex.find(EraOcgSceneParser.lineText(line)) ?: continue
        val cur = m.groupValues[1].replace(",", "").toIntOrNull()
        val max = m.groupValues[2].replace(",", "").toIntOrNull()
        if (cur != null && max != null && max > 0) return cur to max
    }
    return null to null
}

private fun extractLatestIntByRegex(
    lines: List<TurnDisplayLine>,
    regex: Regex,
): Int? {
    for (line in lines.asReversed()) {
        val m = regex.find(EraOcgSceneParser.lineText(line)) ?: continue
        m.groupValues[1].toIntOrNull()?.let { return it }
    }
    return null
}

private fun parseClockToMinutes(clock: String?): Int? {
    if (clock.isNullOrBlank()) return null
    val m = CLOCK_HOURS_MINS_REGEX.find(clock) ?: return null
    val h = m.groupValues[1].toIntOrNull() ?: return null
    val mins = m.groupValues[2].toIntOrNull() ?: return null
    return h * 60 + mins
}

private fun extractDiffIndexFromHud(
    hud: EraHud,
    tailSlice: List<TurnDisplayLine>,
): Int {
    val pack = hud.portraitPack.orEmpty()
    if (pack.startsWith("ALT:", ignoreCase = true)) {
        pack.substringAfter(':').trim().toIntOrNull()?.let { return it }
    }
    for (line in tailSlice.asReversed()) {
        val m = DIFF_NUM_REGEX.find(EraOcgSceneParser.lineText(line)) ?: continue
        m.groupValues[1].toIntOrNull()?.let { return it }
    }
    return 0
}

private fun estimatePushdownChancePct(
    favor: String?,
    desire: Int?,
    emotionStars: Int,
    reasonStars: Int,
    boosted: Boolean,
): Int {
    val tierBase =
        when (parseEraFavorTier(favor, intimate = false)) {
            EraFavorTier.HIGH -> 55
            EraFavorTier.MEDIUM -> 32
            EraFavorTier.LOW -> 14
        }
    val desireBonus = ((desire ?: 30) * 0.28f).toInt()
    val emotionBonus = emotionStars * 5
    val reasonPenalty = (reasonStars - 2).coerceAtLeast(0) * 7
    val boostBonus = if (boosted) 15 else 0
    return (tierBase + desireBonus + emotionBonus - reasonPenalty + boostBonus).coerceIn(5, 99)
}

private fun resolveClothingState(
    protoClothesCode: Int,
    clothesTop: String?,
    clothesBottom: String?,
    contextText: String,
    intimate: Boolean,
): EraClothingState {
    if (protoClothesCode >= 3) return EraClothingState.NUDE
    if (protoClothesCode == 2) return EraClothingState.DISHEVELED
    val combined = "${clothesTop.orEmpty()}${clothesBottom.orEmpty()}$contextText"
    return when {
        combined.contains("全裸") || combined.contains("赤裸") || combined.contains("一丝不挂") ->
            EraClothingState.NUDE
        combined.contains("内衣") || combined.contains("下着") || combined.contains("半裸") ->
            EraClothingState.DISHEVELED
        protoClothesCode == 1 || intimate || combined.contains("衣衫不整") || combined.contains("敞开") ->
            EraClothingState.LOOSENED
        else -> EraClothingState.CLOTHED
    }
}

private fun inferExpressionFromContext(
    text: String,
    arousal: Int,
    isPushdown: Boolean,
    isRefused: Boolean,
): EraExpression =
    when {
        isRefused || text.contains("生气") || text.contains("怒") || text.contains("推开") ->
            EraExpression.ANGRY
        text.contains("绝顶") || text.contains("喘") || text.contains("融化") ||
            text.contains("发情") || arousal >= 75 ->
            EraExpression.AROUSED
        text.contains("惊") || text.contains("吓") || text.contains("突然") || text.contains("！？") ->
            EraExpression.SURPRISED
        isPushdown || text.contains("脸红") || text.contains("害羞") || text.contains("羞耻") || text.contains("♥") ->
            EraExpression.BLUSH
        text.contains("笑") || text.contains("开心") || text.contains("早安") || text.contains("温柔") ->
            EraExpression.SMILE
        else -> EraExpression.NORMAL
    }

/** 清洗 PALAM 名称里的块状进度条与竖线（如 `"■■■■■■ | 优越"` -> `"优越"`）。 */
internal fun cleanOcgPalamName(raw: String): String = PALAM_NOISE_REGEX.replace(raw, "").trim()

/** 批量清洗 PALAM 列表并丢弃清洗后为空的噪声条目。 */
internal fun cleanOcgPalams(palams: List<Pair<String, Int>>): List<Pair<String, Int>> =
    palams.mapNotNull { (k, lv) ->
        val clean = cleanOcgPalamName(k)
        if (clean.isNotEmpty()) clean to lv else null
    }

/** 判断剧本/台词行是否为分隔线、切换表示或同居者折叠噪声。 */
internal fun isOcgScriptNoiseLine(raw: String): Boolean {
    val t = raw.trim()
    return t.isEmpty() ||
        SEPARATOR_REGEX.matches(t) ||
        t.contains("[切換表示]") ||
        t.contains("[切换表示]") ||
        t.contains("同居者:") ||
        t.contains("同居者：") ||
        t.contains("[EX_COM]")
}

/** 判断按钮是否为 `#2023 切換表示` 等 UI 显示切换开关。 */
internal fun isOcgUiDisplayToggleButton(btn: TurnButtonItem): Boolean {
    val id = btn.button.value.trim().toIntOrNull()
    val l = btn.label.trim()
    return (id != null && id in 2000..2099) ||
        l.contains("切換表示") ||
        l.contains("切换表示")
}

/** 将触摸怪兽指令按渲染层规则分流为主操作按钮与系统/显示切换按钮。 */
internal fun partitionOcgTouchButtons(
    actionButtons: List<TurnButtonItem>,
    systemButtons: List<TurnButtonItem>,
    diffToggleButtons: List<TurnButtonItem>,
): Pair<List<TurnButtonItem>, List<TurnButtonItem>> {
    val act = ArrayList<TurnButtonItem>(actionButtons.size)
    val sys = ArrayList<TurnButtonItem>(systemButtons.size + diffToggleButtons.size + 4)
    sys += systemButtons
    sys += diffToggleButtons
    for (btn in actionButtons) {
        if (isOcgUiDisplayToggleButton(btn)) sys += btn else act += btn
    }
    return act to sys
}

/** 判断触摸怪兽状态卡是否存在需要折叠展开的额外详情（超 6 项 PALAM、刻印或着装描述）。 */
internal fun hasMonsterTouchExtraStatusDetails(
    cleanPalamCount: Int,
    marks: List<String>,
    clothesTop: String?,
    clothesBottom: String?,
): Boolean =
    cleanPalamCount > 6 ||
        marks.isNotEmpty() ||
        !clothesTop.isNullOrBlank() ||
        !clothesBottom.isNullOrBlank()

/** 生成顶栏差分折叠胶囊标题。 */
internal fun monsterTouchDiffChipLabel(diffIndex: Int): String = if (diffIndex == 0) "差分 ▾" else "差分$diffIndex ▾"
