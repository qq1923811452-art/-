@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ocg

import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.duel.EraDuelTheme
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.EraTargetCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EraOcgIconDeckAndCleanTest {
    private val awaitingInt =
        TurnAwaiting(
            inputType = "IntValue",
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
    fun resolveOcgActionGlyphMapsAllTwelveSemanticsAndCleansLabels() {
        val fallback = Color.Cyan
        val samples =
            listOf(
                "取回主导位" to OcgActionGlyphKind.DOMINATE_FLIP,
                "挣脱束缚" to OcgActionGlyphKind.BREAK_FREE,
                "正常位" to OcgActionGlyphKind.POSITION_DEEP,
                "轻吻" to OcgActionGlyphKind.LIPS_KISS,
                "下着姿" to OcgActionGlyphKind.DRESS_CLOTHES,
                "胸爱抚" to OcgActionGlyphKind.HEART_CARESS,
                "拥抱" to OcgActionGlyphKind.EMBRACE_HUG,
                "摸头" to OcgActionGlyphKind.HAND_TOUCH,
                "跳蛋" to OcgActionGlyphKind.TOY_ITEM,
                "助手视角" to OcgActionGlyphKind.EYE_VIEW,
                "早安打招呼" to OcgActionGlyphKind.CHAT_TALK,
                "未知动作" to OcgActionGlyphKind.STAR_DEFAULT,
            )

        val resolvedKinds =
            samples.map { (label, expected) ->
                val (kind, _) = resolveOcgActionGlyph(label, fallback)
                assertEquals("Expected glyph kind for $label", expected, kind)
                kind
            }.toSet()

        assertEquals(OcgActionGlyphKind.entries.size, resolvedKinds.size)
        assertEquals(fallback, resolveOcgActionGlyph("未知动作", fallback).second)

        assertEquals("轻吻", formatCompactIconLabel("[轻吻]"))
        assertEquals("拥抱", formatCompactIconLabel("【拥抱】"))
        assertEquals("助手视角", formatCompactIconLabel("<助手視点にする>"))
        assertEquals("摸头", formatCompactIconLabel("<上次调教指令：摸头>"))
        assertEquals("胸爱抚", formatCompactIconLabel("＜上上次调教指令:胸爱抚＞"))
    }

    @Test
    fun textCleaningHelpersStripPalamBlocksAndScriptNoise() {
        assertEquals("优越", cleanOcgPalamName("■■■■■■ | 优越"))
        assertEquals("好意", cleanOcgPalamName("｜ 好意"))
        assertEquals("", cleanOcgPalamName("■■■ | │"))

        val cleanedPalams =
            cleanOcgPalams(
                listOf(
                    "■■■■■■ | 优越" to 4,
                    "■■■ |" to 2,
                    "  | 好意 " to 3,
                ),
            )
        assertEquals(listOf("优越" to 4, "好意" to 3), cleanedPalams)

        assertTrue(isOcgScriptNoiseLine("——同居者: [切換表示]"))
        assertTrue(isOcgScriptNoiseLine("同居者：[切换表示]"))
        assertTrue(isOcgScriptNoiseLine("＿＿＿＿＿＿＿＿＿＿"))
        assertTrue(isOcgScriptNoiseLine("──────────"))
        assertTrue(isOcgScriptNoiseLine("[EX_COM]"))
        assertFalse(isOcgScriptNoiseLine("黑魔导女孩：「早安，决斗者。」"))
    }

    @Test
    fun cardReactParserCleansPalamsBeatsAndMovesToggleToSystemButtons() {
        val lines =
            listOf(
                line(1L, "@OCG|REACT|BEGIN|1000|1000|0|1000|0|S|1200|1500|2000|900|1200|50|0|0|黑魔导女孩"),
                line(2L, "＿＿＿＿＿＿＿＿＿＿"),
                line(3L, "——同居者: [切換表示]"),
                line(4L, "───══───"),
                line(5L, "黑魔导女孩：「不要突然碰那里啦…」"),
            )
        val buttons =
            listOf(
                btn("0", "摸头"),
                btn("2023", "切換表示"),
                btn("2000", "返回决斗"),
            )
        val hud =
            EraHud(
                target =
                    EraTargetCard(
                        name = "黑魔导女孩",
                        palams = listOf("■■■■■■ | 优越" to 3, "| 好意" to 2, "■■■|" to 1),
                    ),
            )

        val scene =
            EraOcgSceneParser.resolveSceneState(
                lines = lines,
                minValidLineUid = 0L,
                allButtons = buttons,
                dockButtons = emptyList(),
                awaiting = awaitingInt,
                hud = hud,
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )

        val react = scene.cardReact!!
        assertEquals(listOf("优越" to 3, "好意" to 2), react.palams)
        assertEquals(listOf("摸头"), react.actionButtons.map { it.label })
        assertTrue(react.systemButtons.any { it.button.value == "2023" && it.label == "切換表示" })
        assertTrue(react.narrativeLines.none { isOcgScriptNoiseLine(it) })
        assertEquals(listOf("「不要突然碰那里啦…」"), react.spokenLines)
    }

    @Test
    fun collapsibleAndButtonPartitionHelpersWorkDeterministically() {
        val actionBtns =
            listOf(
                btn("0", "摸头"),
                btn("2023", "切換表示"),
                btn("2050", "自定义显示"),
                btn("99", "切换表示"),
            )
        val sysBtns = listOf(btn("8000", "能力表示"))
        val diffBtns = listOf(btn("2010", "颜立切替"))

        val (cleanAct, cleanSys) = partitionOcgTouchButtons(actionBtns, sysBtns, diffBtns)
        assertEquals(listOf("摸头"), cleanAct.map { it.label })
        assertEquals(listOf("8000", "2010", "2023", "2050", "99"), cleanSys.map { it.button.value })
        assertEquals(EraDuelTheme.GoldGlow, resolveOcgActionGlyph("反推", EraDuelTheme.PinkTouch).second)

        assertFalse(hasMonsterTouchExtraStatusDetails(cleanPalamCount = 6, marks = emptyList(), clothesTop = null, clothesBottom = ""))
        assertTrue(hasMonsterTouchExtraStatusDetails(cleanPalamCount = 7, marks = emptyList(), clothesTop = null, clothesBottom = null))
        assertTrue(hasMonsterTouchExtraStatusDetails(cleanPalamCount = 1, marks = listOf("刻印"), clothesTop = null, clothesBottom = null))
        assertTrue(hasMonsterTouchExtraStatusDetails(cleanPalamCount = 0, marks = emptyList(), clothesTop = "连衣裙", clothesBottom = null))

        assertEquals("差分 ▾", monsterTouchDiffChipLabel(0))
        assertEquals("差分2 ▾", monsterTouchDiffChipLabel(2))
        assertEquals("--:--", formatMinutesClock(0))
        assertEquals("07:05", formatMinutesClock(425))
    }
}
