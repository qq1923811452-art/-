@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.ProgressionTierDef
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EraGrowthMenuTest {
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

    private fun btn(
        value: String,
        label: String,
    ): TurnButtonItem =
        TurnButtonItem(
            label = label,
            button = TurnButton(value = value, isInteger = value.toIntOrNull() != null, generation = 1L),
        )

    private fun dragonProgressionCatalog(): GearCatalog {
        val dragonTiers =
            (1..4).map { stage ->
                ProgressionTierDef(
                    world = "dragon_raja",
                    systemName = "龙族四阶龙血体系",
                    trackAbl = "龙血阶位",
                    stage = stage,
                )
            } +
                (1..5).map { stage ->
                    ProgressionTierDef(
                        world = "dragon_raja",
                        systemName = "龙族四阶龙血体系",
                        trackAbl = "言灵序位",
                        stage = stage,
                    )
                }
        return GearCatalog(
            worlds = emptyMap(),
            weapons = emptyMap(),
            outfits = emptyMap(),
            badges = emptyMap(),
            familiars = emptyMap(),
            enemies = emptyMap(),
            sharedRules = emptyMap(),
            progressionByWorld = mapOf("dragon_raja" to dragonTiers),
        )
    }

    private fun dragonBloodTestButtons(): List<TurnButtonItem> =
        listOf(
            btn("317", "[龙族]高纯度龙血精华 ×2 (龙血阶位+1 / 战力+1280)"),
            btn("318", "[龙族]至高龙王·圣骸龙心 ×1 (龙血阶位+2 / 战力+3100)"),
            btn("319", "[龙族]龙文言灵炼金卷 ×1 (言灵序位+1 / 战力+980)"),
            btn("81", "使用「婚戒」缔结誓约（持有 0 ｜ 好感 0/300）"),
        )

    @Test
    fun dragonBloodStage3KeepsStage4ItemsVisibleAndHidesOnlyAtStage4() {
        val catalog = dragonProgressionCatalog()
        val buttons = dragonBloodTestButtons()
        val stage3Lines =
            listOf(
                line(1L, "◈ 诸天跨体系道具培育台 · 当前对象：【零】 ◈"),
                line(2L, "龙族龙血线：龙血阶位 3/4(三阶·初代种·四大君主完全体) ｜ 言灵序位 0/5 ｜ 尼伯龙根权域 0/5"),
            )
        val stage3Model = parseEraGrowthMenu("道具培育台", buttons, stage3Lines)!!
        val stage3Tracks = mergeCatalogGrowthTracks(stage3Model.tracks, catalog)
        val stage3Usable =
            filterUsableGrowthMaterials(
                materials = stage3Model.materials,
                tracks = stage3Tracks,
                divinityLv = stage3Model.divinityLv,
                catalog = catalog,
            )
        assertEquals(
            listOf("高纯度龙血精华", "至高龙王·圣骸龙心", "龙文言灵炼金卷"),
            stage3Usable.map { it.name },
        )

        val stage4Lines =
            listOf(
                line(1L, "◈ 诸天跨体系道具培育台 · 当前对象：【零】 ◈"),
                line(2L, "龙族龙血线：龙血阶位 4/4(四阶·白王·黑王级至高龙神) ｜ 言灵序位 0/5 ｜ 尼伯龙根权域 0/5"),
            )
        val stage4Model = parseEraGrowthMenu("道具培育台", buttons, stage4Lines)!!
        val stage4Tracks = mergeCatalogGrowthTracks(stage4Model.tracks, catalog)
        val stage4Usable =
            filterUsableGrowthMaterials(
                materials = stage4Model.materials,
                tracks = stage4Tracks,
                divinityLv = stage4Model.divinityLv,
                catalog = catalog,
            )
        assertEquals(listOf("龙文言灵炼金卷"), stage4Usable.map { it.name })
    }

    @Test
    fun dragonBloodCatalogMaxStagePreventsFalseStage3Cap() {
        val catalog = dragonProgressionCatalog()
        val buttons = dragonBloodTestButtons()
        val stage3Lines =
            listOf(
                line(1L, "◈ 诸天跨体系道具培育台 · 当前对象：【零】 ◈"),
                line(2L, "龙族龙血线：龙血阶位 3/3(三阶·初代种·四大君主完全体) ｜ 言灵序位 0/5"),
            )
        val stage3Model = parseEraGrowthMenu("道具培育台", buttons, stage3Lines)!!
        val upgradedTracks = mergeCatalogGrowthTracks(stage3Model.tracks, catalog)
        assertEquals(4, upgradedTracks.first().nodes.first { it.label == "龙血阶位" }.max)
        val usableWithFallback =
            filterUsableGrowthMaterials(
                materials = stage3Model.materials,
                tracks = stage3Model.tracks,
                divinityLv = 0,
                catalog = catalog,
            )
        assertTrue(usableWithFallback.any { it.name == "至高龙王·圣骸龙心" })
    }

    @Test
    fun worldFilterTagsNormalizeAndDeduplicateByFinalDisplayLabelInOrder() {
        val mixedWorldKeys =
            listOf(
                "fgo",
                "ggz",
                "hsr",
                "black_souls",
                "genshin",
                "dragon_raja",
                "奥拉手游",
                "奥拉页游",
                "约战",
            )
        val progressionByWorld =
            mixedWorldKeys.associateWith { wid ->
                listOf(ProgressionTierDef(world = wid, systemName = wid, trackAbl = "轨道_$wid", stage = 1))
            }
        val catalog =
            GearCatalog(
                worlds = emptyMap(),
                weapons = emptyMap(),
                outfits = emptyMap(),
                badges = emptyMap(),
                familiars = emptyMap(),
                enemies = emptyMap(),
                sharedRules = emptyMap(),
                progressionByWorld = progressionByWorld,
            )
        val materials =
            listOf(
                EraGrowthMaterialItem(btn("201", "a"), worldTag = "手游", name = "初级经验果", countText = "×5", effectText = null),
                EraGrowthMaterialItem(btn("202", "b"), worldTag = "页游", name = "超系传奇进化核", countText = "×2", effectText = null),
                EraGrowthMaterialItem(btn("203", "c"), worldTag = "约战", name = "灵结晶微片", countText = "×3", effectText = null),
                EraGrowthMaterialItem(btn("204", "d"), worldTag = "黑魂", name = "狂气誓约残印", countText = "×1", effectText = null),
            )

        val tags = buildDynamicGrowthWorldTags(materials, catalog)
        val displayLabels = tags.map { if (it == "全部") it else shortGrowthChipDisplay(it) }

        assertEquals(
            listOf("全部", "型月", "崩坏2", "星穹铁道", "黑魂", "原神", "龙族", "奥拉手游", "奥拉页游", "约战"),
            displayLabels,
        )
        assertEquals(displayLabels.size, displayLabels.distinct().size)

        // 选中去重后的「奥拉手游 / 奥拉页游 / 约战」标签时，能准确匹配 ERB 短标签 [手游]/[页游]/[约战]
        assertTrue(tags.contains(normalizeGrowthWorldTag("手游", catalog)))
        assertTrue(tags.contains(normalizeGrowthWorldTag("页游", catalog)))
        assertTrue(tags.contains(normalizeGrowthWorldTag("约战", catalog)))
    }

    @Test
    fun mergeCatalogGrowthTracksDeduplicatesAliasWorlds() {
        val catalog =
            GearCatalog(
                worlds = emptyMap(),
                weapons = emptyMap(),
                outfits = emptyMap(),
                badges = emptyMap(),
                familiars = emptyMap(),
                enemies = emptyMap(),
                sharedRules = emptyMap(),
                progressionByWorld =
                    mapOf(
                        "aola" to listOf(ProgressionTierDef("aola", "奥拉", "突破阶段", 1)),
                        "aola_web" to listOf(ProgressionTierDef("aola_web", "页游", "页游星级时代", 1)),
                        "date_a_live" to listOf(ProgressionTierDef("date_a_live", "约战", "灵结晶谐振", 1)),
                    ),
            )
        val mergedTracks =
            mergeCatalogGrowthTracks(
                parsedTracks =
                    listOf(
                        EraGrowthTrackGroup("手游线", null, listOf(EraGrowthTrackNode("突破", 1, 3, null))),
                        EraGrowthTrackGroup("页游线", null, listOf(EraGrowthTrackNode("星级时代", 1, 8, null))),
                        EraGrowthTrackGroup("约战线", null, listOf(EraGrowthTrackNode("灵结晶", 1, 5, null))),
                    ),
                catalog = catalog,
            )
        val trackDisplays = mergedTracks.map { shortGrowthChipDisplay(formatGrowthTrackChipLabel(it.title)) }
        assertEquals(listOf("奥拉手游", "奥拉页游", "约战"), trackDisplays)
    }

    @Test
    fun blackSoulsMadnessCovenantItemsAppearInGrowthListAndDoNotHijackRingButton() {
        val buttons =
            listOf(
                btn("305", "[黑魂]浓稠黑魂结晶 ×2 (不死魂阶+1 / 战力+1100)"),
                btn("307", "[黑魂]狂气誓约残印 ×1 (狂气誓约+1 / 战力+920)"),
                btn("308", "[黑魂]深渊誓约王冠 ×1 (狂气誓约+2 / 战力+2280)"),
                btn("81", "使用「婚戒」缔结誓约（持有 1 ｜ 好感 120/300）"),
                btn("999", "返回"),
            )
        val contextLines =
            listOf(
                line(1L, "◈ 诸天跨体系道具培育台 · 当前对象：【小红帽】 ◈"),
                line(2L, "黑魂童话线：不死魂阶 2/5(二阶·黑魂汲取者) ｜ 狂气誓约 2/5 ｜ 童话概念核 1/5"),
            )

        val model = parseEraGrowthMenu("道具培育台", buttons, contextLines)
        assertNotNull(model)
        assertEquals("81", model!!.ringButton?.button?.value)
        assertEquals(
            listOf("浓稠黑魂结晶", "狂气誓约残印", "深渊誓约王冠"),
            model.materials.map { it.name },
        )
        assertTrue(model.materials.all { normalizeGrowthWorldTag(it.worldTag) == "BLACK SOULS" })
        assertEquals(listOf("305", "307", "308"), model.materials.map { it.button.button.value })

        val usableAt2 = filterUsableGrowthMaterials(model.materials, model.tracks)
        assertEquals(
            listOf("浓稠黑魂结晶", "狂气誓约残印", "深渊誓约王冠"),
            usableAt2.map { it.name },
        )

        val maxedTracks =
            listOf(
                EraGrowthTrackGroup(
                    title = "黑魂童话线",
                    multiplierText = null,
                    nodes =
                        listOf(
                            EraGrowthTrackNode("不死魂阶", 2, 5, null),
                            EraGrowthTrackNode("狂气誓约", 5, 5, null),
                        ),
                ),
            )
        val usableAt5 = filterUsableGrowthMaterials(model.materials, maxedTracks)
        assertEquals(listOf("浓稠黑魂结晶"), usableAt5.map { it.name })
    }
}
