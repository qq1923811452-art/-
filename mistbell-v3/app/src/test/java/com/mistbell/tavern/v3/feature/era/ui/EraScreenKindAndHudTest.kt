@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.cleanStoryLines
import com.mistbell.tavern.v3.feature.era.engine.EraButtonScanner
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.extractSpokenDialogueLines
import com.mistbell.tavern.v3.feature.era.extractTurnRichContextLines
import com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType
import com.mistbell.tavern.v3.feature.era.synthesizePlainTextMenuItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EraScreenKindAndHudTest {
    private val awaitingInt =
        TurnAwaiting(
            inputType = "IntValue",
            waitDurationMs = null,
            waitDisplayTime = false,
            waitTimeUpMessage = null,
            waitTimedOut = false,
            endedTerminal = null,
        )

    private fun seg(text: String): TurnPrintSegment = TurnPrintSegment(text, null, false, false, false, false, false)

    private fun line(
        uid: Long,
        text: String,
    ): TurnDisplayLine =
        TurnDisplayLine(
            uid = uid,
            entries = listOf(TurnDisplayEntry(segments = listOf(seg(text)), button = null)),
            align = null,
            isLineEnd = true,
        )

    private fun btnLine(
        uid: Long,
        btnVal: String,
        btnText: String,
        tailText: String? = null,
    ): TurnDisplayLine {
        val entries = ArrayList<TurnDisplayEntry>()
        entries +=
            TurnDisplayEntry(
                segments = listOf(seg(btnText)),
                button = TurnButton(value = btnVal, isInteger = btnVal.toIntOrNull() != null, generation = 1L),
            )
        if (tailText != null) {
            entries += TurnDisplayEntry(segments = listOf(seg(tailText)), button = null)
        }
        return TurnDisplayLine(uid = uid, entries = entries, align = null, isLineEnd = true)
    }

    private fun btn(
        value: String,
        label: String,
    ): TurnButtonItem =
        TurnButtonItem(
            label = label,
            button = TurnButton(value = value, isInteger = value.toIntOrNull() != null, generation = 1L),
        )

    @Test
    fun itemShopListIsContentNotMapEvenWithStatusBarContext() {
        val buttons =
            listOf(
                btn("0", "跳蛋 ($ 1500)"),
                btn("1", "润滑液 ($ 200)"),
                btn("40", "媚药 ($ 2000)"),
                btn("9999", "返回"),
            )
        val contextLines =
            listOf(
                line(1L, "春月 第 1天  7点 0分   現在位置：自宅"),
                line(2L, "□调教用道具  □消耗品"),
            )

        val kind =
            classifyEraScreenKind(
                allButtons = buttons,
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = contextLines,
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
            )

        assertEquals(EraScreenKind.CONTENT, kind)
        assertFalse(isMoveNavigationScreen(buttons, contextLines))
    }

    @Test
    fun mansionRoomManagementListIsContentNotMap() {
        val buttons =
            listOf(
                btn("201", "(空室)"),
                btn("202", "(空室)"),
                btn("100", "別館に切り替える"),
                btn("8000", "ペントハウス（302号室と切り替え）"),
                btn("0", "返回"),
            )
        val contextLines =
            listOf(
                line(1L, "現在位置：自宅"),
                line(2L, "──【本館】──"),
                line(3L, "入居管理"),
            )

        val kind =
            classifyEraScreenKind(
                allButtons = buttons,
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = contextLines,
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
            )

        assertEquals(EraScreenKind.CONTENT, kind)
        assertFalse(detectWorldRegionList(buttons))
        assertFalse(isMoveNavigationScreen(buttons, contextLines))
    }

    @Test
    fun genuineMapNavigationAndNewOcgScenePrioritiesWorkCorrectly() {
        val mapButtons =
            listOf(
                btn("11", "正门 2分"),
                btn("22", "参道 5分"),
                btn("0", "取消"),
            )
        val mapContext = listOf(line(1L, "要去哪里呢？"))
        assertEquals(
            EraScreenKind.MOVE_LOCAL,
            classifyEraScreenKind(
                allButtons = mapButtons,
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = mapContext,
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
            ),
        )

        val titleButtons = listOf(btn("0", "最初开始"), btn("1", "继续游戏"))
        assertEquals(
            EraScreenKind.TITLE,
            classifyEraScreenKind(
                allButtons = titleButtons,
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = emptyList(),
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
                ocgSceneType = OcgSpecialSceneType.MORNING_EVENT,
            ),
        )

        assertEquals(
            EraScreenKind.PUSHDOWN_EVENT,
            classifyEraScreenKind(
                allButtons = listOf(btn("350", "推倒"), btn("999", "放弃")),
                dockButtons = emptyList(),
                synthesizedTextItems = emptyList(),
                richContextLines = emptyList(),
                hud = EraHud(),
                awaiting = awaitingInt,
                pendingContentCommand = false,
                ocgSceneType = OcgSpecialSceneType.PUSHDOWN_EVENT,
            ),
        )
    }

    @Test
    fun hudParsesOcgClockAndRejectsRoomOrItemListAsPlace() {
        val lines =
            listOf(
                line(1L, "春月 第 1天  7点 0分"),
                line(2L, "──【本館】──"),
                line(3L, "[201] (空室)"),
                line(4L, "[99] 地图"),
            )
        val hud = parseEraHud(lines)
        assertEquals("春之月 1日", hud.date)
        assertEquals("07:00", hud.clock)
        assertNull(hud.place)
        assertNull(extractPlaceFromLine("──【本館】──"))
        assertNull(extractPlaceFromLine("道具店 ($ 500)"))
    }

    @Test
    fun buttonScannerAndParsingHideFontLoadFailureEntries() {
        val lines =
            listOf(
                btnLine(1L, "1", "[01]", " - 灵梦"),
                btnLine(2L, "4", "[04]", " フォント読み込み失敗。fontフォルダを确认してください。"),
                line(3L, "[05] - フォント読み込み失敗。fontフォルダを确认してください。"),
                line(4L, "灵梦：「おはようございます。」"),
            )

        val scanned = EraButtonScanner.scan(lines, 0L)
        assertEquals(listOf("灵梦"), scanned.map { it.label })

        val synth = synthesizePlainTextMenuItems(lines, 0L, scanned, 1L)
        assertFalse(synth.any { it.label.contains("フォント") || it.label.contains("font", ignoreCase = true) })

        val ctx = extractTurnRichContextLines(lines, 0L)
        assertFalse(ctx.any { it.entries.any { e -> e.segments.any { s -> s.text.contains("失敗") } } })

        val story = cleanStoryLines(lines)
        assertFalse(story.any { it.entries.any { e -> e.segments.any { s -> s.text.contains("失敗") } } })

        val spoken = extractSpokenDialogueLines(lines)
        assertEquals(1, spoken.size)
        assertTrue(isFontLoadFailureText("04 フォント読み込み失敗。fontフォルダを确认してください。"))
    }
}
