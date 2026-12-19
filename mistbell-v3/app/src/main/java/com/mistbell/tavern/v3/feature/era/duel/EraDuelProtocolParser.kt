@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.isAdaptiveMenuNavButton
import com.mistbell.tavern.v3.feature.era.meaningfulChars
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind

/**
 * 解析 `@DUEL|...` 协议帧、识别当前决斗子界面（主盘面 / 卡片详情 / 攻击目标 / 选卡弹窗 / 战斗播报），
 * 并提供 `@DUEL|` 行过滤工具避免污染日志与 AI 上下文。
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object EraDuelProtocolParser {
    private const val SCAN_WINDOW = 600
    private val DUEL_END_KEYWORDS =
        listOf(
            "决斗胜利", "决斗败北", "决斗结束", "赢得决斗", "输掉了决斗",
            "デュエルに勝利", "デュエルに敗北", "YOU WIN", "YOU LOSE",
        )
    private val ASCII_BOARD_NOISE_REGEX =
        Regex("""^[\s┌┐└┘├┤┬┴┼┏┓┗┛┣┫┳┻╋┯┷│┃｜─━—／＼◎●△▽<>EPR>C<]+$""")
    private val DIRECT_ATTACK_DISABLED_REGEX =
        Regex("""战斗[『\[【]\s*99\s*[』\]】]\s*[:：]\s*(.+)$""")

    fun isDuelProtocolLine(text: String): Boolean {
        val trimmed = text.trimStart()
        return trimmed.startsWith("@DUEL|") || trimmed.startsWith("@OCG|")
    }

    private fun lineText(line: TurnDisplayLine): String {
        return line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
    }

    /** 解析最近一次完整 `@DUEL|BEGIN` … `@DUEL|END` 决斗盘面快照。 */
    @Suppress("NestedBlockDepth")
    private val OPENING_DRAW_REGEX = Regex("""自己将卡组中的『\d+』(.+?)加入手卡。""")

    /** 识别决斗刚开局（起手 5 卡 / 抽卡阶段 / 准备阶段），第 0 秒直接拉起 MD 决斗盘。 */
    private fun tryBuildOpeningDuelSnapshot(
        lines: List<TurnDisplayLine>,
        minValidLineUid: Long,
    ): EraDuelSnapshot? {
        if (lines.isEmpty()) return null
        val startIdx = firstIndexAfterUid(lines, minValidLineUid)
        val slice = lines.subList(startIdx, lines.size)
        var drawCount = 0
        var sawPhaseBanner = false
        val drawnNames = ArrayList<String>(6)

        for (line in slice) {
            val t = lineText(line).trim()
            if (t.contains("『抽卡阶段』") || t.contains("『准备阶段』") || t.contains("『主要阶段")) {
                sawPhaseBanner = true
            }
            OPENING_DRAW_REGEX.find(t)?.groupValues?.getOrNull(1)?.trim()?.let { cardName ->
                drawCount++
                drawnNames += cardName
            }
        }
        if (!sawPhaseBanner && drawCount < 2) return null

        val lastLine = lines.last()
        val synthHand =
            drawnNames.mapIndexed { idx, name ->
                DuelPileCard(
                    index = idx,
                    cardId = 0,
                    artId = 0,
                    altArt = 0,
                    kindId = 1,
                    splitId = 0,
                    attributeId = 0,
                    level = 0,
                    atk = 0,
                    def = 0,
                    canActivate = false,
                    canSummon = false,
                    canMaxSummon = false,
                    isRevealed = false,
                    name = name,
                )
            }
        return EraDuelSnapshot(
            lineUid = lastLine.uid,
            turn = 1,
            isSelfTurn = true,
            phase = DuelPhase.DRAW,
            modeFlag = 1,
            bottomTab = 0,
            pageOffset = 0,
            self = DuelPlayerSummary("PLAYER", 8000, (40 - synthHand.size).coerceAtLeast(20), synthHand.size, 0, 0),
            opponent = DuelPlayerSummary("OPPOSER", 8000, 35, 5, 0, 0),
            selfMonsters = List(TOTAL_MONSTER_SLOT_COUNT) { emptyMonsterSlot(true, it) },
            oppMonsters = List(TOTAL_MONSTER_SLOT_COUNT) { emptyMonsterSlot(false, it) },
            selfSpellTraps = List(5) { emptySpellTrapSlot(true, it) },
            oppSpellTraps = List(5) { emptySpellTrapSlot(false, it) },
            bottomCards = synthHand,
            extraActivatable = false,
            gyActivatable = false,
            handActivatable = false,
            chainMode = 0,
            shortNameMode = false,
            isRidingDuel = false,
            ridingBoostReady = false,
            debugEnabled = false,
            isEraEventDuel = false,
        )
    }

    /** 识别 eraOCG2 常规房间/调教主舞台 HUD（[MASTER]/[TARGET]、简易颜表示、返回决斗）。 */
    private fun looksLikeRoomOrTrainHud(buttons: List<TurnButtonItem>): Boolean {
        if (buttons.size < 6) return false
        val codes = buttons.map { it.button.value.trim() }.toSet()
        val hasHudToggleCodes = ("2003" in codes && "2004" in codes) || ("2015" in codes && "2016" in codes)
        val hasHudLabels =
            buttons.any {
                val l = it.label
                l.contains("[MASTER]") ||
                    l.contains("[TARGET]") ||
                    l.contains("简易颜表示") ||
                    l.contains("颜立切替") ||
                    l.contains("返回决斗")
            }
        return hasHudToggleCodes && hasHudLabels
    }

    private fun hasDuelExitAfter(
        lines: List<TurnDisplayLine>,
        afterUid: Long,
    ): Boolean {
        if (lines.isEmpty()) return false
        val start = firstIndexAfterUid(lines, afterUid)
        for (i in lines.lastIndex downTo start) {
            val head = fastFirstText(lines[i]) ?: continue
            if (!head.contains("@DUEL|EXIT")) continue
            if (lineText(lines[i]).trim().endsWith("@DUEL|EXIT")) return true
        }
        return false
    }

    private fun fastFirstText(line: TurnDisplayLine): String? {
        return line.entries.firstOrNull()?.segments?.firstOrNull()?.text
    }

    /** 倒序 O(新增行数) 定位 uid > minUid 的起始下标，零 List 拷贝。 */
    private fun firstIndexAfterUid(
        lines: List<TurnDisplayLine>,
        minUid: Long,
    ): Int {
        if (minUid <= 0L) return (lines.size - 60).coerceAtLeast(0)
        var idx = lines.size
        while (idx > 0 && lines[idx - 1].uid > minUid) {
            idx--
        }
        return idx
    }

    @Suppress("NestedBlockDepth")
    fun parseLatestSnapshot(lines: List<TurnDisplayLine>): EraDuelSnapshot? {
        if (lines.isEmpty()) return null
        val minScan = (lines.size - SCAN_WINDOW).coerceAtLeast(0)
        var beginIdx = -1
        for (i in lines.lastIndex downTo minScan) {
            val head = fastFirstText(lines[i]) ?: continue
            if (!head.contains("@DUEL|")) continue
            val full = lineText(lines[i]).trim()
            if (full == "@DUEL|EXIT" || full.endsWith("@DUEL|EXIT")) {
                return null
            }
            if (full.startsWith("@DUEL|BEGIN|")) {
                beginIdx = i
                break
            }
        }
        if (beginIdx < 0) return null

        val beginLine = lines[beginIdx]
        val beginParts = lineText(beginLine).trim().split('|')
        if (beginParts.size < 16) return null

        val turn = beginParts.getOrNull(2)?.toIntOrNull() ?: 1
        val isSelfTurn = beginParts.getOrNull(3) == "1"
        val phase = DuelPhase.fromCode(beginParts.getOrNull(4).orEmpty())
        val modeFlag = beginParts.getOrNull(5)?.toIntOrNull() ?: 0
        val bottomTab = beginParts.getOrNull(6)?.toIntOrNull() ?: 0
        val pageOffset = beginParts.getOrNull(7)?.toIntOrNull() ?: 0
        val exAct = beginParts.getOrNull(8) == "1"
        val gyAct = beginParts.getOrNull(9) == "1"
        val handAct = beginParts.getOrNull(10) == "1"
        val chainMode = beginParts.getOrNull(11)?.toIntOrNull() ?: 0
        val shortNameMode = beginParts.getOrNull(12) == "1"
        val isRiding = beginParts.getOrNull(13) == "1"
        val boostReady = beginParts.getOrNull(14) == "1"
        val debugEnabled = beginParts.getOrNull(15) == "1"
        val eraMode = (beginParts.getOrNull(16)?.toIntOrNull() ?: 0) >= 2

        var selfSummary = DuelPlayerSummary("PLAYER", 8000, 40, 0, 0, 0)
        var oppSummary = DuelPlayerSummary("OPPOSER", 8000, 40, 0, 0, 0)
        var selfField = ""
        var oppField = ""

        val selfMonsters = arrayOfNulls<DuelMonsterSlot>(TOTAL_MONSTER_SLOT_COUNT)
        val oppMonsters = arrayOfNulls<DuelMonsterSlot>(TOTAL_MONSTER_SLOT_COUNT)
        val selfSt = arrayOfNulls<DuelSpellTrapSlot>(5)
        val oppSt = arrayOfNulls<DuelSpellTrapSlot>(5)
        val pileCards = ArrayList<DuelPileCard>(20)

        for (i in (beginIdx + 1) until lines.size) {
            val head = fastFirstText(lines[i]) ?: continue
            if (!head.startsWith("@DUEL|")) continue
            val raw = lineText(lines[i]).trim()
            if (raw == "@DUEL|END") break
            if (!raw.startsWith("@DUEL|")) continue
            val tag = raw.split('|', limit = 3).getOrNull(1) ?: continue
            when (tag) {
                "PLAYER" -> {
                    val p = raw.split('|', limit = 19)
                    if (p.size >= 19) {
                        val side = p[2]
                        val summary =
                            DuelPlayerSummary(
                                name = p[18].trim().ifEmpty { if (side == "S") "PLAYER" else "OPPOSER" },
                                lp = p[3].toIntOrNull() ?: 0,
                                deckCount = p[4].toIntOrNull() ?: 0,
                                handCount = p[5].toIntOrNull() ?: 0,
                                gyCount = p[6].toIntOrNull() ?: 0,
                                banishCount = p[7].toIntOrNull() ?: 0,
                                extraCount = p[8].toIntOrNull() ?: -1,
                                charaNo = p[9].toIntOrNull() ?: -1,
                                avatarIndex = p[10].toIntOrNull() ?: 0,
                                customFace = p[11] == "1",
                                altArt = p[12].toIntOrNull() ?: 0,
                                counters =
                                    DuelPlayerCounters(
                                        countdown = p[13].toIntOrNull() ?: 21,
                                        drug = p[14].toIntOrNull() ?: 0,
                                        evil = p[15].toIntOrNull() ?: 0,
                                        poison = p[16].toIntOrNull() ?: 0,
                                        speed = p[17].toIntOrNull() ?: 0,
                                    ),
                            )
                        if (side == "S") selfSummary = summary else oppSummary = summary
                    }
                }
                "FIELD" -> {
                    val p = raw.split('|', limit = 4)
                    if (p.size >= 4) {
                        if (p[2] == "S") selfField = p[3].trim() else oppField = p[3].trim()
                    }
                }
                "MZ" -> {
                    val p = raw.split('|', limit = 33)
                    if (p.size >= 33) {
                        val isSelf = p[2] == "S"
                        val slot = p[3].toIntOrNull() ?: continue
                        if (slot !in 0 until TOTAL_MONSTER_SLOT_COUNT) continue
                        val card =
                            DuelMonsterSlot(
                                isSelf = isSelf,
                                slot = slot,
                                cardId = p[4].toIntOrNull() ?: -1,
                                artId = p[5].toIntOrNull() ?: 0,
                                altArt = p[6].toIntOrNull() ?: 0,
                                position = p[7].toIntOrNull() ?: 1,
                                hidden = p[8] == "1",
                                locked = p[9] == "1",
                                kindId = p[10].toIntOrNull() ?: 0,
                                splitId = p[11].toIntOrNull() ?: 0,
                                attributeId = p[12].toIntOrNull() ?: 0,
                                level = p[13].toIntOrNull() ?: 0,
                                atk = p[14].toIntOrNull() ?: 0,
                                def = p[15].toIntOrNull() ?: 0,
                                baseAtk = p[16].toIntOrNull() ?: 0,
                                baseDef = p[17].toIntOrNull() ?: 0,
                                isTuner = p[18] == "1",
                                xyzMaterials = p[19].toIntOrNull() ?: -1,
                                magicCounter = p[20].toIntOrNull() ?: 0,
                                evilCounter = p[21].toIntOrNull() ?: 0,
                                customCounter = p[22].toIntOrNull() ?: 0,
                                negated = p[23] == "1",
                                cannotActivate = p[24] == "1",
                                berserk = p[25] == "1",
                                touchable = p[26] == "1",
                                canActivate = p[27] == "1",
                                canAttack = p[28] == "1",
                                attacksLeft = p[29].toIntOrNull() ?: 0,
                                maxPart = p[30] == "1",
                                renamed = p[31] == "1",
                                name = p[32].trim(),
                            )
                        if (isSelf) selfMonsters[slot] = card else oppMonsters[slot] = card
                    }
                }
                "ST" -> {
                    val p = raw.split('|', limit = 18)
                    if (p.size >= 18) {
                        val isSelf = p[2] == "S"
                        val slot = p[3].toIntOrNull() ?: continue
                        if (slot !in 0..4) continue
                        val card =
                            DuelSpellTrapSlot(
                                isSelf = isSelf,
                                slot = slot,
                                cardId = p[4].toIntOrNull() ?: -1,
                                artId = p[5].toIntOrNull() ?: 0,
                                altArt = p[6].toIntOrNull() ?: 0,
                                position = p[7].toIntOrNull() ?: 1,
                                hidden = p[8] == "1",
                                kindId = p[9].toIntOrNull() ?: 0,
                                splitId = p[10].toIntOrNull() ?: 0,
                                negated = p[11] == "1",
                                magicCounter = p[12].toIntOrNull() ?: 0,
                                evilCounter = p[13].toIntOrNull() ?: 0,
                                customCounter = p[14].toIntOrNull() ?: 0,
                                canActivate = p[15] == "1",
                                renamed = p[16] == "1",
                                name = p[17].trim(),
                            )
                        if (isSelf) selfSt[slot] = card else oppSt[slot] = card
                    }
                }
                "PILE" -> {
                    val p = raw.split('|', limit = 17)
                    if (p.size >= 17) {
                        pileCards +=
                            DuelPileCard(
                                index = p[2].toIntOrNull() ?: continue,
                                cardId = p[3].toIntOrNull() ?: continue,
                                artId = p[4].toIntOrNull() ?: 0,
                                altArt = p[5].toIntOrNull() ?: 0,
                                kindId = p[6].toIntOrNull() ?: 0,
                                splitId = p[7].toIntOrNull() ?: 0,
                                attributeId = p[8].toIntOrNull() ?: 0,
                                level = p[9].toIntOrNull() ?: 0,
                                atk = p[10].toIntOrNull() ?: 0,
                                def = p[11].toIntOrNull() ?: 0,
                                canActivate = p[12] == "1",
                                canSummon = p[13] == "1",
                                canMaxSummon = p[14] == "1",
                                isRevealed = p[15] == "1",
                                name = p[16].trim(),
                            )
                    }
                }
            }
        }

        val fullSelfMonsters = List(TOTAL_MONSTER_SLOT_COUNT) { idx -> selfMonsters[idx] ?: emptyMonsterSlot(true, idx) }
        val fullOppMonsters = List(TOTAL_MONSTER_SLOT_COUNT) { idx -> oppMonsters[idx] ?: emptyMonsterSlot(false, idx) }
        val fullSelfSt = List(5) { idx -> selfSt[idx] ?: emptySpellTrapSlot(true, idx) }
        val fullOppSt = List(5) { idx -> oppSt[idx] ?: emptySpellTrapSlot(false, idx) }

        return EraDuelSnapshot(
            lineUid = beginLine.uid,
            turn = turn,
            isSelfTurn = isSelfTurn,
            phase = phase,
            modeFlag = modeFlag,
            bottomTab = bottomTab,
            pageOffset = pageOffset,
            self = selfSummary.copy(fieldSpellName = selfField),
            opponent = oppSummary.copy(fieldSpellName = oppField),
            selfMonsters = fullSelfMonsters,
            oppMonsters = fullOppMonsters,
            selfSpellTraps = fullSelfSt,
            oppSpellTraps = fullOppSt,
            bottomCards = pileCards,
            extraActivatable = exAct,
            gyActivatable = gyAct,
            handActivatable = handAct,
            chainMode = chainMode,
            shortNameMode = shortNameMode,
            isRidingDuel = isRiding,
            ridingBoostReady = boostReady,
            debugEnabled = debugEnabled,
            isEraEventDuel = eraMode,
        )
    }

    /** 汇总决斗是否处于激活态以及当前应当挂载的 MD 子界面（主盘面 / 详情 / 攻击目标 / 弹窗 / 播报）。 */
    @Suppress("LongParameterList", "LongMethod")
    fun resolveDuelUiState(
        lines: List<TurnDisplayLine>,
        minValidLineUid: Long,
        allButtons: List<TurnButtonItem>,
        awaiting: TurnAwaiting?,
        screenKind: EraScreenKind,
        lastKnownSnapshot: EraDuelSnapshot?,
    ): EraDuelUiState =
        EraDuelPerfMetrics.measure("resolveDuelUiState") {
            resolveDuelUiStateInternal(
                lines = lines,
                minValidLineUid = minValidLineUid,
                allButtons = allButtons,
                awaiting = awaiting,
                screenKind = screenKind,
                lastKnownSnapshot = lastKnownSnapshot,
            )
        }

    @Suppress("LongParameterList", "LongMethod")
    private fun resolveDuelUiStateInternal(
        lines: List<TurnDisplayLine>,
        minValidLineUid: Long,
        allButtons: List<TurnButtonItem>,
        awaiting: TurnAwaiting?,
        screenKind: EraScreenKind,
        lastKnownSnapshot: EraDuelSnapshot?,
    ): EraDuelUiState {
        val leftDuelScreens =
            screenKind == EraScreenKind.TITLE || screenKind == EraScreenKind.SAVE_LOAD
        val normalizedButtons = normalizeDuelProtocolButtons(allButtons)

        val freshSnapshot = parseLatestSnapshot(lines)
        val hasFreshBoardThisTurn = freshSnapshot != null && freshSnapshot.lineUid > minValidLineUid
        val exitedAfterKnown =
            lastKnownSnapshot != null && hasDuelExitAfter(lines, lastKnownSnapshot.lineUid)
        val exitedThisTurn = hasDuelExitAfter(lines, minValidLineUid) && !hasFreshBoardThisTurn

        val isTrainOrRoomHud =
            !isMainBoardButtons(normalizedButtons) && looksLikeRoomOrTrainHud(normalizedButtons)
        val blockedByMainStage =
            (screenKind.isMainStage || screenKind.isOcgSpecialScene) && !hasFreshBoardThisTurn
        val shouldHideDuelUi = leftDuelScreens || screenKind.isMoveScreen || exitedThisTurn || isTrainOrRoomHud
        if (shouldHideDuelUi) {
            return EraDuelUiState(
                active = false,
                snapshot = null,
                overlay = EraDuelUiOverlay.None,
                recentLogLines = emptyList(),
            )
        }
        if (blockedByMainStage) {
            return EraDuelUiState(
                active = false,
                snapshot = null,
                overlay = EraDuelUiOverlay.None,
                recentLogLines = emptyList(),
            )
        }

        val validLastKnown = if (exitedAfterKnown) null else lastKnownSnapshot
        val snapshot =
            freshSnapshot
                ?: validLastKnown
                ?: tryBuildOpeningDuelSnapshot(lines, minValidLineUid)
                ?: return EraDuelUiState(
                    active = false,
                    snapshot = null,
                    overlay = EraDuelUiOverlay.None,
                    recentLogLines = emptyList(),
                )

        val afterSnapStart = firstIndexAfterUid(lines, snapshot.lineUid)
        val linesAfterSnapshot = lines.subList(afterSnapStart, lines.size)
        val sawEndKeyword =
            linesAfterSnapshot.any { line ->
                val txt = lineText(line)
                DUEL_END_KEYWORDS.any { txt.contains(it, ignoreCase = true) }
            }
        val hasBoardButtons = isMainBoardButtons(normalizedButtons)
        val awaitingTap = awaiting?.isTapToAdvance == true
        val maybeDuelFinished = sawEndKeyword && !hasBoardButtons && normalizedButtons.isNotEmpty() && !awaitingTap
        if (maybeDuelFinished) {
            val looksPostDuel =
                normalizedButtons.any { btn ->
                    val l = btn.label
                    l.contains("返回") && normalizedButtons.size <= 3 && !l.contains("确认")
                } && !linesAfterSnapshot.any { lineText(it).contains("@DUEL|INSPECT|") }
            if (looksPostDuel) {
                return EraDuelUiState(
                    active = false,
                    snapshot = null,
                    overlay = EraDuelUiOverlay.None,
                    recentLogLines = emptyList(),
                )
            }
        }

        // 限制 turnSlice 绝不越过上一次 @DUEL|END，杜绝 [803] 弹窗混入上一轮盘面行
        val endAfterSnapshotIdx =
            lines.indexOfLast { it.uid >= snapshot.lineUid && lineText(it).trim() == "@DUEL|END" }
        val minContentUid =
            maxOf(
                minValidLineUid,
                if (endAfterSnapshotIdx >= 0) lines[endAfterSnapshotIdx].uid else 0L,
            )
        val turnStart = firstIndexAfterUid(lines, minContentUid)
        val turnSlice = lines.subList(turnStart, lines.size)

        val recentLogs = extractDuelNarrativeLogs(linesAfterSnapshot.ifEmpty { turnSlice })
        val activeChain =
            EraDuelChainParser.parseActiveChain(
                lines = lines,
                boardSnapshotUid = snapshot.lineUid,
                boardSnapshotModeFlag = snapshot.modeFlag,
            )

        // 最高优先级：引擎停在 WAIT / PRINTW / PRINTFORMW 时必须优先响应点击继续
        if (awaiting?.isTapToAdvance == true) {
            val waitText = extractDuelNarrativeLogs(turnSlice).takeLast(5)
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay = EraDuelUiOverlay.NarrationWait(waitText),
                recentLogLines = recentLogs,
                activeChain = activeChain,
            )
        }

        if (hasBoardButtons) {
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay = EraDuelUiOverlay.None,
                recentLogLines = recentLogs,
                activeChain = activeChain,
                hasBoardButtons = true,
            )
        }

        val attackTarget = tryParseAttackTarget(turnSlice, normalizedButtons)
        if (attackTarget != null) {
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay = EraDuelUiOverlay.AttackTarget(attackTarget),
                recentLogLines = recentLogs,
                activeChain = activeChain,
            )
        }

        // 4.5 连锁询问确认条（11.チェーン関連.ERB 的 $CHAIN_LOOP / $SKIP_CHECK）
        val chainPrompt = EraDuelChainParser.tryBuildChainPrompt(turnSlice, normalizedButtons, activeChain)
        if (chainPrompt != null) {
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay = EraDuelUiOverlay.ChainPrompt(chainPrompt),
                recentLogLines = recentLogs,
                activeChain = chainPrompt.chain,
            )
        }

        val inspect = tryParseCardInspect(turnSlice, normalizedButtons)
        if (inspect != null) {
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay = EraDuelUiOverlay.CardInspector(inspect),
                recentLogLines = recentLogs,
                activeChain = activeChain,
            )
        }

        // 若当前仅有 8000..8999 的连锁环查看按钮（关连锁时对手自动叠链进入结算），绝不误弹 ChoiceModal
        val onlyPassiveChainLinks =
            normalizedButtons.isNotEmpty() &&
                normalizedButtons.all { btn ->
                    val id = btn.button.value.trim().toIntOrNull()
                    id != null && id in 8000..8999
                }
        if (onlyPassiveChainLinks) {
            val waitText = extractDuelNarrativeLogs(turnSlice).takeLast(4)
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay =
                    if (awaiting?.isTapToAdvance == true) {
                        EraDuelUiOverlay.NarrationWait(waitText)
                    } else {
                        EraDuelUiOverlay.None
                    },
                recentLogLines = recentLogs,
                activeChain = activeChain,
                awaitingWithoutPrompt = awaiting?.acceptsInput == true && !awaiting.isTapToAdvance,
            )
        }

        if (normalizedButtons.isNotEmpty()) {
            val navItems =
                EraDuelChoiceOptionResolver.deduplicateButtons(
                    normalizedButtons.filter { btn ->
                        val v = btn.button.value.trim()
                        val l = btn.label.trim()
                        v in setOf("100", "-100", "9999", "999") ||
                            isAdaptiveMenuNavButton(l, v)
                    },
                )
            val navKeys = navItems.map { "${it.button.value}\u0000${it.label}" }.toSet()
            val bodyItems =
                EraDuelChoiceOptionResolver.deduplicateButtons(
                    normalizedButtons.filterNot { btn ->
                        "${btn.button.value}\u0000${btn.label}" in navKeys ||
                            btn.label.trimStart().startsWith("@DUEL|") ||
                            EraDuelChoiceOptionResolver.isNoiseTriggerHeader(btn.label)
                    },
                )
            if (bodyItems.isEmpty() && navItems.isEmpty()) {
                val waitText = extractDuelNarrativeLogs(turnSlice).takeLast(4)
                return EraDuelUiState(
                    active = true,
                    snapshot = snapshot,
                    overlay =
                        if (awaiting?.isTapToAdvance == true) {
                            EraDuelUiOverlay.NarrationWait(waitText)
                        } else {
                            EraDuelUiOverlay.None
                        },
                    recentLogLines = recentLogs,
                    activeChain = activeChain,
                    awaitingWithoutPrompt = awaiting?.acceptsInput == true && !awaiting.isTapToAdvance,
                )
            }
            val cleanContext =
                turnSlice.filter { line ->
                    val t = lineText(line).trim()
                    t.isNotEmpty() &&
                        !isDuelProtocolLine(t) &&
                        !ASCII_BOARD_NOISE_REGEX.matches(t) &&
                        meaningfulChars(t) >= 2 &&
                        !(line.entries.isNotEmpty() && line.entries.all { it.button != null })
                }.takeLast(80)
            val title = detectDuelModalTitle(cleanContext, normalizedButtons)
            val choiceMeta = EraDuelChoiceOptionResolver.parseChoiceOptionMeta(turnSlice)
            return EraDuelUiState(
                active = true,
                snapshot = snapshot,
                overlay =
                    EraDuelUiOverlay.ChoiceModal(
                        title = title,
                        contextLines = cleanContext,
                        items = bodyItems,
                        navItems = navItems,
                        choiceMeta = choiceMeta,
                    ),
                recentLogLines = recentLogs,
                activeChain = activeChain,
            )
        }

        return EraDuelUiState(
            active = true,
            snapshot = snapshot,
            overlay = EraDuelUiOverlay.None,
            recentLogLines = recentLogs,
            activeChain = activeChain,
            awaitingWithoutPrompt = awaiting?.acceptsInput == true && !awaiting.isTapToAdvance,
        )
    }

    private fun isMainBoardButtons(buttons: List<TurnButtonItem>): Boolean {
        if (buttons.isEmpty()) return false
        val values = buttons.map { it.button.value.trim() }.toSet()
        val hasTabs = "8081" in values && "8082" in values
        val hasInfoMenu = "800" in values && ("801" in values || "802" in values)
        val hasSystem = "811" in values || "810" in values
        val hasDuelistBtns = "1100" in values && "1101" in values
        return hasTabs || (hasInfoMenu && hasSystem) || (hasInfoMenu && hasDuelistBtns)
    }

    @Suppress("NestedBlockDepth")
    private fun tryParseAttackTarget(
        turnSlice: List<TurnDisplayLine>,
        allButtons: List<TurnButtonItem>,
    ): DuelAttackTargetState? {
        var attackerSlot = -1
        var attackerCardId = 0
        var sawAttackBanner = false
        var directDisabledReason: String? = null

        for (line in turnSlice) {
            val txt = lineText(line).trim()
            if (txt.startsWith("@DUEL|ATTACK_TARGET|")) {
                val p = txt.split('|')
                attackerSlot = p.getOrNull(2)?.toIntOrNull() ?: -1
                attackerCardId = p.getOrNull(3)?.toIntOrNull() ?: 0
                sawAttackBanner = true
            } else if (txt.contains("ATTACK TARGET")) {
                sawAttackBanner = true
            } else {
                DIRECT_ATTACK_DISABLED_REGEX.find(txt)?.groupValues?.getOrNull(1)?.trim()?.let { reason ->
                    if (!reason.contains("直接攻击") || reason.contains("不可") || reason.contains("无效")) {
                        directDisabledReason = reason
                    }
                }
            }
        }
        if (!sawAttackBanner) return null

        val targetBySlot = LinkedHashMap<Int, TurnButtonItem>()
        var directBtn: TurnButtonItem? = null
        var cancelBtn: TurnButtonItem? = null

        for (btn in allButtons) {
            val id = btn.button.value.trim().toIntOrNull() ?: continue
            when {
                id == 99 -> directBtn = btn
                id == 9999 || id == 100 -> cancelBtn = btn
                id in 5000..5006 -> targetBySlot[id - 5000] = btn
                id in 2000..2006 -> targetBySlot[id - 2000] = btn
                id in 0..6 -> targetBySlot[id] = btn
            }
        }
        return DuelAttackTargetState(
            attackerSlot = attackerSlot,
            attackerCardId = attackerCardId,
            validOppSlots = targetBySlot.keys,
            targetButtonsBySlot = targetBySlot,
            directAttackButton = directBtn,
            directAttackDisabledReason = directDisabledReason,
            cancelButton = cancelBtn,
        )
    }

    private fun tryParseCardInspect(
        turnSlice: List<TurnDisplayLine>,
        allButtons: List<TurnButtonItem>,
    ): DuelCardInspectState? {
        val idx = turnSlice.indexOfLast { lineText(it).trimStart().startsWith("@DUEL|INSPECT|") }
        if (idx < 0) return null

        // 若当前按钮属于连锁询问(6666+9999)或选卡列表(7777 / 8888)，说明 INSPECT 是上一阶段残留
        val codes = allButtons.map { it.button.value.trim() }.toSet()
        val hasChainPromptButtons = "6666" in codes && "9999" in codes
        val hasListButtons = "7777" in codes || "8888" in codes
        if (hasChainPromptButtons || hasListButtons) {
            return null
        }

        val parts = lineText(turnSlice[idx]).trim().split('|')
        if (parts.size < 9) return null

        val sourceKind = parts[2]
        val cardId = parts[3].toIntOrNull() ?: 0
        val artId = parts[4].toIntOrNull() ?: cardId
        val altArt = parts[5].toIntOrNull() ?: 0
        val owner = parts[6]
        val zone = parts[7]
        val slotIndex = parts[8].toIntOrNull() ?: -1

        val enchantButtons = ArrayList<TurnButtonItem>()
        val actionButtons = ArrayList<TurnButtonItem>()
        var backButton: TurnButtonItem? = null

        val isYesNoConfirm =
            codes == setOf("0", "1") &&
                allButtons.any { it.label.contains("是") } &&
                allButtons.any { it.label.contains("否") }

        for (btn in allButtons) {
            val v = btn.button.value.trim()
            val id = v.toIntOrNull()
            when {
                v == "100" || (v == "0" && btn.label.contains("返回")) || (isYesNoConfirm && v == "1") ->
                    backButton = btn
                v == "1000" && btn.label.isBlank() -> Unit
                v == "9999" && btn.label.contains("确定") -> actionButtons += btn
                id != null && id in 9000..9998 -> enchantButtons += btn
                else -> actionButtons += btn
            }
        }
        if (isYesNoConfirm && backButton != null) {
            actionButtons += backButton
        }

        val detailLines =
            turnSlice.drop(idx + 1).filter { line ->
                val t = lineText(line).trim()
                if (t.isEmpty() || isDuelProtocolLine(t)) return@filter false
                if (ASCII_BOARD_NOISE_REGEX.matches(t)) return@filter false
                val allBtn = line.entries.isNotEmpty() && line.entries.all { it.button != null }
                val actionLine =
                    t.contains("[100]") || t.contains("效果发动") ||
                        t.contains("通常召唤") || t.contains("攻击宣言")
                if (allBtn && actionLine) return@filter false
                meaningfulChars(t) >= 2
            }.take(60)

        val headerTitle =
            when (sourceKind) {
                "FIELD" -> {
                    val sideLabel = if (owner == "对方") "对方" else "己方"
                    when (slotIndex) {
                        EX_LEFT_SLOT -> "$sideLabel · 左 EX 怪兽区"
                        EX_RIGHT_SLOT -> "$sideLabel · 右 EX 怪兽区"
                        else -> "${sideLabel}主怪兽区域"
                    }
                }
                "MAGIC" -> if (owner == "对方") "对方魔法·陷阱区域" else "己方魔法·陷阱区域"
                else -> if (zone.isNotBlank()) "$zone 卡片详情" else "卡片详情"
            }

        return DuelCardInspectState(
            sourceKind = sourceKind,
            cardId = cardId,
            artId = artId,
            altArt = altArt,
            owner = owner,
            zone = zone,
            slotIndex = slotIndex,
            headerTitle = headerTitle,
            detailLines = detailLines,
            actionButtons = actionButtons,
            enchantButtons = enchantButtons,
            backButton = backButton,
        )
    }

    private fun detectDuelModalTitle(
        contextLines: List<TurnDisplayLine>,
        buttons: List<TurnButtonItem>,
    ): String {
        val joined = contextLines.joinToString("\n") { lineText(it) }
        return when {
            joined.contains("墓地•除外") || joined.contains("墓地·除外") ->
                if (joined.contains("对方")) "对方墓地 / 除外区" else "己方墓地 / 除外区"
            joined.contains("召唤限制") -> "召唤限制一览"
            joined.contains("持续显示的卡片") || joined.contains("回合中持续") -> "纹章与持续效果"
            joined.contains("机器性能") -> "骑乘决斗 · 机体性能"
            joined.contains("要中止决斗吗") -> "确认认输 / 中止决斗"
            joined.contains("选择表示形式") -> "选择表示形式"
            joined.contains("额外卡组") || buttons.any { it.label.contains("额外") } -> "额外卡组"
            joined.contains("发动") && buttons.size <= 3 -> "效果发动确认"
            else -> "决斗指令选择"
        }
    }

    private fun extractDuelNarrativeLogs(lines: List<TurnDisplayLine>): List<String> {
        val out = ArrayList<String>(10)
        for (line in lines.asReversed()) {
            val txt = lineText(line).trim()
            if (txt.isEmpty() || isDuelProtocolLine(txt)) continue
            if (ASCII_BOARD_NOISE_REGEX.matches(txt)) continue
            if (EraDuelChoiceOptionResolver.isNoiseTriggerHeader(txt)) continue
            val boilerplate =
                txt.contains("MAGIC / TRAPS") || txt.contains("查看信息") || txt.contains("游戏进程:")
            if (boilerplate) continue
            val scoreLine =
                txt.contains("PLAYER  LP") || txt.contains("OPPOSER LP") ||
                    txt.contains("玩家基本分:") || txt.contains("对手基本分:")
            if (scoreLine) continue
            val buttonLine = line.entries.any { it.button != null }
            val quoted = txt.contains("「") || txt.contains("『")
            if (buttonLine && !quoted) continue
            if (meaningfulChars(txt) < 2) continue
            if (out.lastOrNull() == txt) continue
            out += txt
            if (out.size >= 8) break
        }
        return out.asReversed()
    }

    private fun emptyMonsterSlot(
        isSelf: Boolean,
        slot: Int,
    ): DuelMonsterSlot =
        DuelMonsterSlot(
            isSelf = isSelf,
            slot = slot,
            cardId = -1,
            artId = 0,
            altArt = 0,
            position = 0,
            hidden = false,
            locked = false,
            kindId = 0,
            splitId = 0,
            attributeId = 0,
            level = 0,
            atk = 0,
            def = 0,
            baseAtk = 0,
            baseDef = 0,
            isTuner = false,
            xyzMaterials = -1,
            magicCounter = 0,
            evilCounter = 0,
            customCounter = 0,
            negated = false,
            cannotActivate = false,
            berserk = false,
            touchable = false,
            canActivate = false,
            canAttack = false,
            attacksLeft = 0,
            maxPart = false,
            renamed = false,
            name = "",
        )

    private fun emptySpellTrapSlot(
        isSelf: Boolean,
        slot: Int,
    ): DuelSpellTrapSlot =
        DuelSpellTrapSlot(
            isSelf = isSelf,
            slot = slot,
            cardId = -1,
            artId = 0,
            altArt = 0,
            position = 0,
            hidden = false,
            kindId = 0,
            splitId = 0,
            negated = false,
            magicCounter = 0,
            evilCounter = 0,
            customCounter = 0,
            canActivate = false,
            renamed = false,
            name = "",
        )
}
