@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.duel.EraDuelProtocolParser
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.isDailyStageButtons
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import com.mistbell.tavern.v3.feature.era.ui.isTitleScreenButtons
import com.mistbell.tavern.v3.feature.era.ui.looksLikeItemOrRoomListScreen
import com.mistbell.tavern.v3.feature.era.ui.looksLikeSaveScreen

/**
 * eraOCG2 三大专用场景双层解析器：
 * 1. 优先解析补丁发射的 `@OCG|REACT|*` / `@OCG|MORNING|*` / `@OCG|PUSHDOWN|*` 协议帧；
 * 2. 无协议帧时，在 `isEraOcg == true` 下启用精确启发式兜底，兼容未打补丁或读档直入场景；
 * 3. 严格避开标题页、存读档、常规日常主舞台、道具/房间列表、完整多指令幽会舞台与决斗主盘面，不破坏其他任何画面。
 */
internal object EraOcgSceneParser {
    private const val PROTOCOL_SCAN_WINDOW = 260

    private val REACT_HUD_LABELS =
        listOf("[MASTER]", "[TARGET]", "简易颜表示", "颜立切替", "接触调教", "触摸怪兽")

    private val REACT_ACTION_KEYWORDS =
        listOf(
            "摸头", "亲吻", "接吻", "胸", "揉", "爱抚", "舔", "口交", "侍奉", "手指",
            "插入", "脱", "推倒", "掀裙", "屁股", "秘处", "跳蛋", "振动", "骑乘", "正常位", "后背位",
        )

    private val MORNING_CONTEXT_KEYWORDS =
        listOf(
            "早晨", "清晨", "早上醒来", "睁开眼", "刚睡醒", "刚醒", "起床", "早安",
            "被窝里", "跨坐在", "压在身上", "晨间", "朝イベント", "MORNING",
        )

    private val MORNING_REVERSE_KEYWORDS =
        listOf("逆推", "被推倒", "跨坐", "压倒", "按住", "骑在身上", "推倒了你", "无法动弹", "晨勃", "醒来时已经被")

    private val PUSHDOWN_CONTEXT_KEYWORDS =
        listOf(
            "推倒", "逆推", "被推倒", "押し倒", "无法推倒", "逆推的概率上升",
            "推倒了", "按倒", "扑倒", "反推", "压在身下",
        )

    fun isOcgSceneProtocolLine(text: String): Boolean = text.trimStart().startsWith("@OCG|")

    internal fun lineText(line: TurnDisplayLine): String = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }

    /** 主入口：结合协议帧、当前按钮、等待态、HUD 与上一帧粘性状态解析当前特殊场景。 */
    fun resolveSceneState(
        lines: List<TurnDisplayLine>,
        minValidLineUid: Long,
        allButtons: List<TurnButtonItem>,
        dockButtons: List<TurnButtonItem>,
        awaiting: TurnAwaiting?,
        hud: EraHud,
        gameDir: String?,
        isEraOcg: Boolean,
        previous: EraOcgSpecialSceneState?,
    ): EraOcgSpecialSceneState {
        if (!isEraOcg || lines.isEmpty()) return EraOcgSpecialSceneState()
        if (awaiting == null || awaiting.isEnded) return EraOcgSpecialSceneState()

        val cleanButtons = allButtons.filterNot { isFontLoadFailureText(it.label) }
        val cleanDockButtons = dockButtons.filterNot { isFontLoadFailureText(it.label) }

        if (isTitleScreenButtons(cleanButtons, hud) || looksLikeSaveScreen(cleanButtons)) {
            return EraOcgSpecialSceneState()
        }

        // 若本回合已经回到正常日常舞台或全新决斗主盘面，强制结束任何特殊演出
        if (hasFreshTagAfter(lines, minValidLineUid, "@DUEL|BEGIN|")) {
            return EraOcgSpecialSceneState()
        }

        val isNormalDaily =
            cleanButtons.isNotEmpty() &&
                !hasReturnToDuelButton(cleanButtons) &&
                isDailyStageButtons(cleanDockButtons, cleanButtons)
        if (isNormalDaily) {
            return EraOcgSpecialSceneState()
        }

        val turnStart = firstIndexAfterUid(lines, minValidLineUid)
        val turnSlice = lines.subList(turnStart, lines.size)
        val tailSlice = lines.takeLast(120)
        val rawTailLines =
            tailSlice.filterNot {
                val t = lineText(it)
                isOcgSceneProtocolLine(t) ||
                    EraDuelProtocolParser.isDuelProtocolLine(t) ||
                    isFontLoadFailureText(t)
            }

        // 1. 优先扫描协议帧（最近且尚未 END 的活跃场景）
        val proto = scanActiveProtocol(lines)
        if (proto != null) {
            return when (proto.type) {
                OcgSpecialSceneType.CARD_REACT ->
                    EraOcgSpecialSceneState(
                        type = OcgSpecialSceneType.CARD_REACT,
                        cardReact =
                            buildOcgCardReactState(
                                proto,
                                turnSlice,
                                tailSlice,
                                cleanButtons,
                                awaiting,
                                hud,
                                gameDir,
                            ),
                        rawTailLines = rawTailLines,
                    )
                OcgSpecialSceneType.MORNING_EVENT ->
                    EraOcgSpecialSceneState(
                        type = OcgSpecialSceneType.MORNING_EVENT,
                        morningEvent =
                            buildOcgMorningState(
                                proto,
                                turnSlice,
                                tailSlice,
                                cleanButtons,
                                awaiting,
                                hud,
                                gameDir,
                            ),
                        rawTailLines = rawTailLines,
                    )
                OcgSpecialSceneType.PUSHDOWN_EVENT ->
                    EraOcgSpecialSceneState(
                        type = OcgSpecialSceneType.PUSHDOWN_EVENT,
                        pushdownEvent =
                            buildOcgPushdownState(
                                proto,
                                turnSlice,
                                tailSlice,
                                cleanButtons,
                                awaiting,
                                hud,
                                gameDir,
                            ),
                        rawTailLines = rawTailLines,
                    )
                OcgSpecialSceneType.NONE -> EraOcgSpecialSceneState()
            }
        }

        // 道具购买、房间管理等列表页面绝不触发特殊演出启发式或粘性保留
        val tailContextTexts = rawTailLines.takeLast(45).map { lineText(it) }
        if (looksLikeItemOrRoomListScreen(cleanButtons, tailContextTexts)) {
            return EraOcgSpecialSceneState()
        }

        // 2. 启发式检测：接触调教（CARD_REACT）
        if (looksLikeCardReactHeuristic(cleanButtons, tailSlice, previous)) {
            return EraOcgSpecialSceneState(
                type = OcgSpecialSceneType.CARD_REACT,
                cardReact =
                    buildOcgCardReactState(
                        null,
                        turnSlice,
                        tailSlice,
                        cleanButtons,
                        awaiting,
                        hud,
                        gameDir,
                    ),
                rawTailLines = rawTailLines,
            )
        }

        // 3. 启发式检测：起床 / 起床被逆推（MORNING_EVENTS / MORNING_COMMUNICATION）
        if (looksLikeMorningEventHeuristic(turnSlice, cleanButtons, awaiting, hud, previous)) {
            return EraOcgSpecialSceneState(
                type = OcgSpecialSceneType.MORNING_EVENT,
                morningEvent =
                    buildOcgMorningState(
                        null,
                        turnSlice,
                        tailSlice,
                        cleanButtons,
                        awaiting,
                        hud,
                        gameDir,
                    ),
                rawTailLines = rawTailLines,
            )
        }

        // 4. 启发式检测：推倒 / 逆推流程（TFLAG 5/70/109、FLAG 2015、Str 1350）
        if (looksLikePushdownEventHeuristic(turnSlice, cleanButtons, awaiting, hud, previous)) {
            return EraOcgSpecialSceneState(
                type = OcgSpecialSceneType.PUSHDOWN_EVENT,
                pushdownEvent =
                    buildOcgPushdownState(
                        null,
                        turnSlice,
                        tailSlice,
                        cleanButtons,
                        awaiting,
                        hud,
                        gameDir,
                    ),
                rawTailLines = rawTailLines,
            )
        }

        return EraOcgSpecialSceneState()
    }

    private fun scanActiveProtocol(lines: List<TurnDisplayLine>): OcgParsedProtocolFrame? {
        val minScan = (lines.size - PROTOCOL_SCAN_WINDOW).coerceAtLeast(0)
        val endedTypes = HashSet<OcgSpecialSceneType>(3)
        for (i in lines.lastIndex downTo minScan) {
            val head = firstText(lines[i]) ?: continue
            if (!head.contains("@OCG|") && !head.contains("@DUEL|BEGIN|")) continue
            val raw = lineText(lines[i]).trim()
            if (raw.startsWith("@DUEL|BEGIN|")) {
                endedTypes += OcgSpecialSceneType.CARD_REACT
                continue
            }
            if (!raw.startsWith("@OCG|")) continue
            val parts = raw.split('|')
            val kind = parts.getOrNull(1)?.uppercase().orEmpty()
            val action = parts.getOrNull(2)?.uppercase().orEmpty()
            val sceneType =
                when (kind) {
                    "REACT" -> OcgSpecialSceneType.CARD_REACT
                    "MORNING" -> OcgSpecialSceneType.MORNING_EVENT
                    "PUSHDOWN" -> OcgSpecialSceneType.PUSHDOWN_EVENT
                    else -> continue
                }
            if (action == "END") {
                endedTypes += sceneType
                continue
            }
            if (sceneType in endedTypes) continue
            if (action == "BEGIN" || action == "STATE") {
                return OcgParsedProtocolFrame(type = sceneType, uid = lines[i].uid, fields = parts)
            }
        }
        return null
    }

    private fun looksLikeCardReactHeuristic(
        allButtons: List<TurnButtonItem>,
        tailSlice: List<TurnDisplayLine>,
        previous: EraOcgSpecialSceneState?,
    ): Boolean {
        if (hasReturnToDuelButton(allButtons)) return true

        val codes = allButtons.map { it.button.value.trim() }.toSet()
        val hasOcgTrainHud =
            (("2003" in codes && "2004" in codes) || ("2015" in codes && "2016" in codes)) &&
                allButtons.any { btn -> REACT_HUD_LABELS.any { btn.label.contains(it) } }
        val touchCmdHits =
            allButtons.count { btn ->
                REACT_ACTION_KEYWORDS.any { btn.label.contains(it) }
            }
        val tailJoined = tailSlice.takeLast(45).joinToString("\n") { lineText(it) }
        val hasReactContext =
            tailJoined.contains("接触调教") ||
                tailJoined.contains("触摸怪兽") ||
                tailJoined.contains("调教对象") ||
                (tailJoined.contains("快Ｃ") && tailJoined.contains("快Ｂ")) ||
                (tailJoined.contains("快C") && tailJoined.contains("快B"))

        if (hasOcgTrainHud && (touchCmdHits >= 2 || hasReactContext)) return true
        if (previous?.type == OcgSpecialSceneType.CARD_REACT && allButtons.isEmpty()) {
            val exited =
                tailJoined.contains("回到了决斗") ||
                    tailJoined.contains("决斗继续") ||
                    tailJoined.contains("结束了调教")
            if (!exited) return true
        }
        return false
    }

    private fun looksLikeMorningEventHeuristic(
        turnSlice: List<TurnDisplayLine>,
        allButtons: List<TurnButtonItem>,
        awaiting: TurnAwaiting,
        hud: EraHud,
        previous: EraOcgSpecialSceneState?,
    ): Boolean {
        if (allButtons.size > 10) return false
        val turnText = turnSlice.joinToString("\n") { lineText(it) }
        val morningHits = MORNING_CONTEXT_KEYWORDS.count { turnText.contains(it) }
        val reverseHits = MORNING_REVERSE_KEYWORDS.count { turnText.contains(it) }
        val isMorningPeriod = hud.period in setOf("清晨", "早上", "黎明", "上午")

        if (previous?.type == OcgSpecialSceneType.MORNING_EVENT) {
            val stillNarrativeOrChoice =
                (awaiting.isTapToAdvance && allButtons.isEmpty()) ||
                    (allButtons.size in 1..6 && !looksLikeSettingsOrMenu(allButtons))
            if (stillNarrativeOrChoice) return true
        }

        val hasChoiceOrWait =
            (awaiting.isTapToAdvance && allButtons.isEmpty() && turnSlice.size >= 2) ||
                (allButtons.size in 1..6 && !looksLikeSettingsOrMenu(allButtons))
        if (!hasChoiceOrWait) return false

        return (morningHits >= 2) ||
            (morningHits >= 1 && reverseHits >= 1) ||
            (isMorningPeriod && reverseHits >= 1)
    }

    private fun looksLikePushdownEventHeuristic(
        turnSlice: List<TurnDisplayLine>,
        allButtons: List<TurnButtonItem>,
        awaiting: TurnAwaiting,
        hud: EraHud,
        previous: EraOcgSpecialSceneState?,
    ): Boolean {
        if (allButtons.size > 10) return false
        val turnText = turnSlice.joinToString("\n") { lineText(it) }
        val pushHits = PUSHDOWN_CONTEXT_KEYWORDS.count { turnText.contains(it) }
        val hasPushChoice =
            allButtons.any { btn ->
                val l = btn.label.trim()
                val v = btn.button.value.trim()
                l.contains("推倒") || l.contains("逆推") || l.contains("解除推倒") ||
                    l.contains("任凭摆布") || (v == "850" && l.contains("挣脱")) ||
                    l.contains("反推") || l.contains("顺从") || l.contains("推开")
            }

        if (previous?.type == OcgSpecialSceneType.PUSHDOWN_EVENT) {
            val stillInFlow =
                (awaiting.isTapToAdvance && allButtons.isEmpty()) ||
                    (allButtons.size in 1..6 && !looksLikeSettingsOrMenu(allButtons))
            if (stillInFlow) return true
        }

        val hasChoiceOrWait =
            (awaiting.isTapToAdvance && allButtons.isEmpty() && turnSlice.size >= 1) ||
                (allButtons.size in 1..6 && !looksLikeSettingsOrMenu(allButtons))
        if (!hasChoiceOrWait) return false

        return (pushHits >= 1 && (hasPushChoice || awaiting.isTapToAdvance)) ||
            (hasPushChoice && allButtons.size <= 5 && hud.target != null)
    }

    /** 将接触调教命令归类到 6 个操作页签，方便部位联动与快速选择。 */
    fun classifyTouchButtonTab(
        btn: TurnButtonItem,
        selectedPart: OcgTouchBodyPart?,
    ): OcgTouchActionTab {
        val l = btn.label.trim()
        if (selectedPart != null && selectedPart.matchKeywords.any { l.contains(it) }) {
            return OcgTouchActionTab.PART
        }
        return when {
            l.contains("脱") || l.contains("衣") || l.contains("换装") || l.contains("裙") || l.contains("姿势") ->
                OcgTouchActionTab.CLOTHES
            l.contains("正常位") || l.contains("后背") || l.contains("骑乘") || l.contains("座位") ||
                l.contains("面对面") || l.contains("背面") || l.contains("立位") || l.contains("屈曲") ||
                l.contains("侧位") || l.contains("体位") || l.contains("插入") || l.contains("抽插") ||
                l.contains("口交") || l.contains("乳交") || l.contains("素股") || l.contains("侍奉") ||
                l.contains("手淫") || l.contains("足交") || l.contains("跳蛋") || l.contains("振动") ||
                l.contains("秘处") || l.contains("肛") || l.contains("强奸") || l.contains("中出") ||
                l.contains("足") ->
                OcgTouchActionTab.SERVICE
            l.contains("差分") || l.contains("立绘") || l.contains("状态") || l.contains("能力") || l.contains("设定") ->
                OcgTouchActionTab.SYSTEM
            else -> OcgTouchActionTab.CARESS
        }
    }
}

private val SCENE_EXIT_DUEL_KEYWORDS =
    listOf("返回决斗", "デュエルに戻る", "决斗に戻る", "结束接触", "结束调教", "停止触摸", "返回牌桌")

private fun firstText(line: TurnDisplayLine): String? = line.entries.firstOrNull()?.segments?.firstOrNull()?.text

private fun firstIndexAfterUid(
    lines: List<TurnDisplayLine>,
    minUid: Long,
): Int {
    if (minUid <= 0L) return (lines.size - 80).coerceAtLeast(0)
    var idx = lines.size
    while (idx > 0 && lines[idx - 1].uid > minUid) {
        idx--
    }
    return idx
}

private fun hasFreshTagAfter(
    lines: List<TurnDisplayLine>,
    minUid: Long,
    prefix: String,
): Boolean {
    val start = firstIndexAfterUid(lines, minUid)
    for (i in lines.lastIndex downTo start) {
        val head = firstText(lines[i]) ?: continue
        if (head.contains(prefix)) return true
    }
    return false
}

private fun hasReturnToDuelButton(buttons: List<TurnButtonItem>): Boolean =
    buttons.any { btn ->
        val l = btn.label.trim()
        SCENE_EXIT_DUEL_KEYWORDS.any { l.contains(it, ignoreCase = true) }
    }

private fun looksLikeSettingsOrMenu(buttons: List<TurnButtonItem>): Boolean =
    buttons.any { btn ->
        val l = btn.label
        l.contains("CONFIG", true) || l.contains("设置") || l.contains("设定") ||
            l.contains("卡组") || l.contains("商店") || l.contains("存档") ||
            l.contains("读档") || l.contains("辞典") || l.contains("图鉴") ||
            l.contains("本馆") || l.contains("本館") || l.contains("别馆") ||
            l.contains("別館") || l.contains("入居") || l.contains("空室") ||
            l.contains("道具") || l.contains("购买") || l.contains("编辑") ||
            l.contains("地図") || l.contains("地图") || l.contains("移動") ||
            l.contains("移动")
    }
