package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.detectAdaptiveMenuTitle
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
}
