package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.detectAdaptiveMenuTitle
import com.mistbell.tavern.v3.feature.era.engine.EraButtonScanner
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EraWhereMenuTest {
    private fun line(text: String): TurnDisplayLine =
        TurnDisplayLine(
            uid = 1L,
            entries =
                listOf(
                    TurnDisplayEntry(
                        segments =
                            listOf(
                                TurnPrintSegment(
                                    text = text,
                                    color = null,
                                    bold = false,
                                    italic = false,
                                    underline = false,
                                    strikeout = false,
                                    hasGraphic = false,
                                ),
                            ),
                        button = null,
                    ),
                ),
            align = null,
            isLineEnd = true,
        )

    private fun btn(
        value: String,
        label: String,
    ): TurnButtonItem = TurnButtonItem(label = label, button = TurnButton(value = value, isInteger = true, generation = 1L))

    @Test
    fun parsesWhereMenuWithRegionsSleepStateAndFiltersEngineTabs() {
        val ctx = listOf(line("【幻想乡寻人 · 全员居場所察知】（可直接在顶部搜索角色名或点击传送）"))
        val items =
            listOf(
                btn("1", "灵梦 · 博丽神社 / 灵梦私室(眠)"),
                btn("11", "魔理沙 · 魔法之森 / 魔理沙宅·寝室"),
                btn("15", "咲夜 · 雾之湖·红魔馆 / 大厅"),
                btn("899", "全幻想乡"),
                btn("900", "博丽神社"),
                btn("905", "魔法之森"),
                btn("800", "按编号追踪"),
                btn("13", "的家"),
            )

        val model = parseEraWhereMenu("◈ 幻想乡寻人", items, ctx)
        assertNotNull(model)
        assertEquals(3, model!!.entries.size)
        assertEquals("灵梦", model.entries[0].charaName)
        assertEquals("博丽神社", model.entries[0].regionName)
        assertEquals("灵梦私室", model.entries[0].roomName)
        assertTrue(model.entries[0].isSleeping)

        assertEquals("魔理沙", model.entries[1].charaName)
        assertEquals("魔法之森", model.entries[1].regionName)
        assertEquals("魔理沙宅·寝室", model.entries[1].roomName)
        assertFalse(model.entries[1].isSleeping)

        assertEquals("雾之湖·红魔馆", model.entries[2].regionName)
        assertEquals("大厅", model.entries[2].roomName)
        assertEquals(1, model.auxButtons.size)
        assertEquals("按编号追踪", model.auxButtons.first().label)
    }

    @Test
    fun whereTitleNotMisclassifiedAsMagicByForestOfMagic() {
        val ctx = listOf(line("【幻想乡寻人 · 全员居場所察知】"), line("魔法之森 · 雾雨魔法店"))
        val items = listOf(btn("905", "魔法之森"))
        assertEquals("◈ 幻想乡寻人", detectAdaptiveMenuTitle(ctx, items, titleLike = false))
    }

    private fun buttonLine(
        uid: Long,
        text: String,
        value: String,
        isInteger: Boolean,
    ): TurnDisplayLine =
        TurnDisplayLine(
            uid = uid,
            entries =
                listOf(
                    TurnDisplayEntry(
                        segments =
                            listOf(
                                TurnPrintSegment(
                                    text = text,
                                    color = null,
                                    bold = false,
                                    italic = false,
                                    underline = false,
                                    strikeout = false,
                                    hasGraphic = false,
                                ),
                            ),
                        button = TurnButton(value = value, isInteger = isInteger, generation = 1L),
                    ),
                ),
            align = null,
            isLineEnd = true,
        )

    @Test
    fun filtersInternalDebugButtonsFromScannedActiveButtons() {
        assertTrue(EraButtonScanner.isInternalDebugButtonValue("__openFileWithDebug__"))
        assertFalse(EraButtonScanner.isInternalDebugButtonValue("0"))

        val lines =
            listOf(
                buttonLine(
                    uid = 1L,
                    text = "警告Lv1:ERB\\イベント関連\\EVENT.ERB:42行目:未定義の変数",
                    value = "__openFileWithDebug__",
                    isInteger = false,
                ),
                buttonLine(
                    uid = 2L,
                    text = "警告Lv2:CSV\\Chara.csv:10行目:重複定義",
                    value = "__debugOpen__",
                    isInteger = false,
                ),
                buttonLine(
                    uid = 3L,
                    text = "[0] 最初からはじめる",
                    value = "0",
                    isInteger = true,
                ),
                buttonLine(
                    uid = 4L,
                    text = "[1] ロードしてはじめる",
                    value = "1",
                    isInteger = true,
                ),
            )

        val scanned = EraButtonScanner.scan(lines, 0L)
        assertTrue(scanned.none { it.button.value.startsWith("__") })
        assertEquals(listOf("0", "1"), scanned.map { it.button.value }.sorted())
    }

    @Test
    fun doesNotMisclassifyStartupWarningsOrDebugButtonsAsWhereMenu() {
        val ctx =
            listOf(
                line("警告Lv1:ERB\\イベント関連\\EVENT.ERB:10行目:未定義の変数"),
                line("eraTW 启动加载完成"),
            )
        val debugWarningItems =
            (1..14).map { idx ->
                TurnButtonItem(
                    label = "警告Lv1:ERB\\イベント関連\\EVENT_$idx.ERB:${idx}行目:警告内容",
                    button = TurnButton(value = "__openFileWithDebug__", isInteger = false, generation = 1L),
                )
            } +
                listOf(
                    btn("0", "最初からはじめる"),
                    btn("1", "ロードしてはじめる"),
                )

        assertNull(parseEraWhereMenu("◈ 游戏标题", debugWarningItems, ctx))
        assertNull(parseEraWhereMenu("◈ 选择操作", debugWarningItems, ctx))

        val numericWarningItems =
            (1..14).map { idx ->
                btn("$idx", "警告Lv1:ERB\\イベント関連\\EVENT_$idx.ERB:${idx}行目:警告内容")
            }
        assertNull(parseEraWhereMenu("◈ 选择操作", numericWarningItems, ctx))

        val whereLikeOnTitle =
            listOf(
                btn("1", "灵梦 · 博丽神社 / 灵梦私室(眠)"),
                btn("11", "魔理沙 · 魔法之森 / 魔理沙宅·寝室"),
                btn("15", "咲夜 · 雾之湖·红魔馆 / 大厅"),
                btn("899", "全幻想乡"),
            )
        assertNull(parseEraWhereMenu("◈ 游戏标题", whereLikeOnTitle, listOf(line("【幻想乡寻人 · 全员居場所察知】"))))
    }
}
