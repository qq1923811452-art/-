@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.duel.DuelPhase
import com.mistbell.tavern.v3.feature.era.duel.DuelPlayerSummary
import com.mistbell.tavern.v3.feature.era.duel.EraDuelProtocolParser
import com.mistbell.tavern.v3.feature.era.duel.EraDuelSnapshot
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.classifyEraScreenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EraOcgSceneParserTest {
    private val awaitingInt =
        TurnAwaiting(
            inputType = "IntValue",
            waitDurationMs = null,
            waitDisplayTime = false,
            waitTimeUpMessage = null,
            waitTimedOut = false,
            endedTerminal = null,
        )

    private val awaitingTap =
        TurnAwaiting(
            inputType = "EnterKey",
            waitDurationMs = null,
            waitDisplayTime = false,
            waitTimeUpMessage = null,
            waitTimedOut = false,
            endedTerminal = null,
        )

    private fun line(
        uid: Long,
        text: String,
    ): TurnDisplayLine =
        TurnDisplayLine(
            uid = uid,
            entries =
                listOf(
                    TurnDisplayEntry(
                        segments = listOf(TurnPrintSegment(text, null, false, false, false, false, false)),
                        button = null,
                    ),
                ),
            align = null,
            isLineEnd = true,
        )

    private fun btn(
        value: String,
        label: String,
    ): TurnButtonItem =
        TurnButtonItem(
            label = label,
            button = TurnButton(value = value, isInteger = value.toIntOrNull() != null, generation = 1L),
        )

    @Test
    fun parsesCardReactProtocolAndFiltersFontErrorText() {
        val lines =
            listOf(
                line(10L, "@OCG|REACT|BEGIN|1000|1000|0|1000|1|S|1200|1800|2000|900|1200|65|1|2|黑魔导女孩"),
                line(11L, "04 フォント読み込み失敗。fontフォルダを确认してください。"),
                line(12L, "黑魔导女孩：「不要一直盯着这边看啦…」"),
            )
        val buttons =
            listOf(
                btn("04", "04 フォント読み込み失敗。fontフォルダを确认してください。"),
                btn("0", "摸头"),
                btn("312", "轻吻"),
                btn("2000", "返回决斗"),
            )

        val state =
            EraOcgSceneParser.resolveSceneState(
                lines = lines,
                minValidLineUid = 9L,
                allButtons = buttons,
                dockButtons = emptyList(),
                awaiting = awaitingInt,
                hud = EraHud(),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )

        assertEquals(OcgSpecialSceneType.CARD_REACT, state.type)
        val react = state.cardReact
        assertNotNull(react)
        assertEquals("黑魔导女孩", react!!.charaName)
        assertEquals(1000, react.charaNo)
        assertEquals(1, react.slot)
        assertEquals(65, react.arousal)
        assertEquals(2, react.diffIndex)
        assertEquals(2, react.actionButtons.size)
        assertEquals("2000", react.returnToDuelButton?.button?.value)
        assertTrue(state.rawTailLines.none { it.entries.any { e -> e.segments.any { s -> s.text.contains("失敗") } } })
    }

    @Test
    fun parsesMorningReversePushdownProtocol() {
        val lines =
            listOf(
                line(20L, "@OCG|MORNING|BEGIN|2100|2|0|425|3|1|0|灰流丽"),
                line(21L, "清晨醒来时已经被灰流丽跨坐在身上了。"),
                line(22L, "灰流丽：「早安♥ 现在还不能起来哦。」"),
            )
        val buttons = listOf(btn("0", "接受逆推"), btn("1", "挣脱推开"))

        val state =
            EraOcgSceneParser.resolveSceneState(
                lines = lines,
                minValidLineUid = 19L,
                allButtons = buttons,
                dockButtons = emptyList(),
                awaiting = awaitingInt,
                hud = EraHud(date = "春之月 1日", clock = "07:05"),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )

        assertEquals(OcgSpecialSceneType.MORNING_EVENT, state.type)
        val morning = state.morningEvent!!
        assertTrue(morning.isReversePushdown)
        assertEquals("灰流丽", morning.charaName)
        assertEquals(2, morning.pushdownFlagT5)
        assertEquals(425, morning.pushedStartTimeT109)
        assertEquals("07:05", morning.clockText)
        assertEquals(2, morning.choiceButtons.size)
    }

    @Test
    fun parsesPushdownProtocolAndClockWithChineseDian() {
        val lines =
            listOf(
                line(30L, "@OCG|PUSHDOWN|BEGIN|1234|1|0|510|4|78|540|0|0|抱倒|闪刀姬-零衣"),
                line(31L, "你顺势将闪刀姬-零衣按倒在地。"),
            )
        val state =
            EraOcgSceneParser.resolveSceneState(
                lines = lines,
                minValidLineUid = 29L,
                allButtons = emptyList(),
                dockButtons = emptyList(),
                awaiting = awaitingTap,
                hud = EraHud(clock = "7点 0分"),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )

        assertEquals(OcgSpecialSceneType.PUSHDOWN_EVENT, state.type)
        val pd = state.pushdownEvent!!
        assertEquals(OcgPushdownRole.PLAYER_DOM, pd.role)
        assertEquals("抱倒", pd.str1350Label)
        assertEquals(78, pd.estimatedChancePct)
        assertEquals(540, pd.currentTimeMin)
        assertTrue(pd.awaitingTapAdvance)
    }

    @Test
    fun returnsNoneWhenNotEraOcgOrAfterProtocolEnd() {
        val endedLines =
            listOf(
                line(40L, "@OCG|MORNING|BEGIN|1000|0|0|0|0|0|0|灵使"),
                line(41L, "@OCG|MORNING|END"),
            )

        val notOcg =
            EraOcgSceneParser.resolveSceneState(
                lines = listOf(line(40L, "@OCG|MORNING|BEGIN|1000|0|0|0|0|0|0|灵使")),
                minValidLineUid = 39L,
                allButtons = emptyList(),
                dockButtons = emptyList(),
                awaiting = awaitingTap,
                hud = EraHud(),
                gameDir = null,
                isEraOcg = false,
                previous = null,
            )
        assertEquals(OcgSpecialSceneType.NONE, notOcg.type)

        val ended =
            EraOcgSceneParser.resolveSceneState(
                lines = endedLines,
                minValidLineUid = 39L,
                allButtons = listOf(btn("1", "选项")),
                dockButtons = emptyList(),
                awaiting = awaitingInt,
                hud = EraHud(),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )
        assertEquals(OcgSpecialSceneType.NONE, ended.type)
    }

    @Test
    fun stickyMorningHeuristicDoesNotHijackItemOrRoomList() {
        val prevMorning =
            EraOcgSceneParser.resolveSceneState(
                lines = listOf(line(50L, "清晨睁开眼，床边有人。"), line(51L, "早上醒来就被按住了。")),
                minValidLineUid = 49L,
                allButtons = emptyList(),
                dockButtons = emptyList(),
                awaiting = awaitingTap,
                hud = EraHud(period = "清晨"),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )
        assertEquals(OcgSpecialSceneType.MORNING_EVENT, prevMorning.type)

        val roomListState =
            EraOcgSceneParser.resolveSceneState(
                lines = listOf(line(60L, "──【本館】──"), line(61L, "入居管理")),
                minValidLineUid = 59L,
                allButtons = listOf(btn("201", "(空室)"), btn("202", "(空室)"), btn("100", "別館に切り替える"), btn("0", "返回")),
                dockButtons = emptyList(),
                awaiting = awaitingInt,
                hud = EraHud(),
                gameDir = null,
                isEraOcg = true,
                previous = prevMorning,
            )
        assertEquals(OcgSpecialSceneType.NONE, roomListState.type)
    }

    @Test
    fun duelProtocolYieldsToOcgSpecialScenesAndHidesOcgProtocolLines() {
        assertTrue(EraDuelProtocolParser.isDuelProtocolLine("@OCG|REACT|BEGIN|1"))
        val duelState =
            EraDuelProtocolParser.resolveDuelUiState(
                lines = listOf(line(10L, "@OCG|REACT|BEGIN|1000|1000|0|1000|0|S|100|100|100|100|100|20|0|0|Test")),
                minValidLineUid = 9L,
                allButtons = listOf(btn("2000", "返回决斗")),
                awaiting = awaitingInt,
                screenKind = EraScreenKind.CARD_REACT,
                lastKnownSnapshot =
                    EraDuelSnapshot(
                        lineUid = 5L,
                        turn = 1,
                        isSelfTurn = true,
                        phase = DuelPhase.MAIN1,
                        modeFlag = 2,
                        bottomTab = 0,
                        pageOffset = 0,
                        self = DuelPlayerSummary("自己", 8000, 30, 5, 0, 0),
                        opponent = DuelPlayerSummary("对方", 8000, 30, 5, 0, 0),
                        selfMonsters = emptyList(),
                        oppMonsters = emptyList(),
                        selfSpellTraps = emptyList(),
                        oppSpellTraps = emptyList(),
                        bottomCards = emptyList(),
                        extraActivatable = false,
                        gyActivatable = false,
                        handActivatable = false,
                        chainMode = 0,
                        shortNameMode = false,
                        isRidingDuel = false,
                        ridingBoostReady = false,
                        debugEnabled = false,
                        isEraEventDuel = false,
                    ),
            )
        assertFalse(duelState.active)

        val kind =
            classifyEraScreenKind(
                allButtons = listOf(btn("2000", "返回决斗")),
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = emptyList(),
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
                ocgSceneType = OcgSpecialSceneType.CARD_REACT,
            )
        assertEquals(EraScreenKind.CARD_REACT, kind)
        assertTrue(kind.isOcgSpecialScene)
    }
}
