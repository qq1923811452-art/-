@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.combat

import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.AffixRuleEngine
import com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel
import com.mistbell.tavern.v3.feature.era.combat.engine.AolaUnitStats
import com.mistbell.tavern.v3.feature.era.combat.engine.BuildEvalContext
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatAction
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatOutcome
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatSession
import com.mistbell.tavern.v3.feature.era.combat.engine.DamagePipeline
import com.mistbell.tavern.v3.feature.era.combat.engine.EnemyDefenseSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentStatAggregator
import com.mistbell.tavern.v3.feature.era.combat.engine.SanStateMachine
import com.mistbell.tavern.v3.feature.era.combat.engine.SanTier
import com.mistbell.tavern.v3.feature.era.combat.engine.SelfConvergenceEngine
import com.mistbell.tavern.v3.feature.era.combat.engine.StatusManager
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.AffixEntry
import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import com.mistbell.tavern.v3.feature.era.combat.model.ElementType
import com.mistbell.tavern.v3.feature.era.combat.model.EliteSkill
import com.mistbell.tavern.v3.feature.era.combat.model.EnemyDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSetSlots
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.combat.model.StatusType
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ui.CharaCsvMeta
import com.mistbell.tavern.v3.feature.era.ui.CharaSkillImplStatus
import com.mistbell.tavern.v3.feature.era.ui.EraCharaPanelTarget
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.buildCharaProfileSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class SelfConvergenceAndWorldsTest {
    private fun resolveGameDir(): File {
        val candidates =
            listOfNotNull(
                System.getProperty("ggz.gameDir"),
                "/sdcard/Dsh/era-games/圣痕诸天录",
                "era-games/圣痕诸天录",
                "../era-games/圣痕诸天录",
            ).map { File(it) }
        return candidates.firstOrNull { File(it, "data").isDirectory }
            ?: error("找不到游戏目录 data/: ${candidates.joinToString { it.path }}")
    }

    private fun loadCatalog(): GearCatalog = GearCatalogLoader.loadFromGameDir(resolveGameDir())

    private fun fakeLine(text: String): TurnDisplayLine =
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

    @Test
    fun test01_AllTwelveWorldsAndPromotionTreesLoadZeroWarnings() {
        val catalog = loadCatalog()
        assertTrue("加载警告应为空: ${catalog.loadWarnings}", catalog.loadWarnings.isEmpty())

        val allWorlds =
            listOf(
                "ggz",
                "touhou",
                "fgo",
                "aola",
                "aola_web",
                "date_a_live",
                "campione",
                "mondaiji",
                "hsr",
                "black_souls",
                "genshin",
                "dragon_raja",
            )
        assertEquals("应加载全部 12 个作品世界", 12, catalog.worlds.size)
        for (wid in allWorlds) {
            val world = catalog.worlds[wid]
            assertNotNull("应包含作品世界 $wid", world)
            assertTrue("$wid 应声明时空收束最终 BOSS", world!!.finalBossId.isNotBlank())
            assertNotNull("$wid 最终 BOSS ${world.finalBossId} 应存在于 enemies 表", catalog.enemies[world.finalBossId])
            assertTrue("$wid 应加载独立晋升体系", catalog.progressionOfWorld(wid).isNotEmpty())
        }

        // 校验三部新作品晋升阶位树
        val bsStages = catalog.progressionOfWorld("black_souls").filter { it.trackAbl == "不死魂阶" }.map { it.stage }
        val giStages = catalog.progressionOfWorld("genshin").filter { it.trackAbl == "神座阶位" }.map { it.stage }
        val drStages = catalog.progressionOfWorld("dragon_raja").filter { it.trackAbl == "龙血阶位" }.map { it.stage }
        assertEquals("BLACK SOULS 应为 5 阶晋升", listOf(1, 2, 3, 4, 5), bsStages)
        assertEquals("原神应为 5 阶神座", listOf(1, 2, 3, 4, 5), giStages)
        assertEquals("龙族应为 4 阶龙血", listOf(1, 2, 3, 4), drStages)
    }

    @Test
    fun test02_YogSixStarConvergeAndPanicExecute() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_out_starter", listOf("ggz_2884", "ggz_21198", "ggz_2886")),
            )
        val status = StatusManager(isBoss = false)
        status.applyStatus(StatusType.PANIC, 60)

        val build =
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx =
                    BuildEvalContext(
                        activeWeaponSlot = 0,
                        targetStatusManager = status,
                        yogWaitStacksByWeaponId = mapOf("ggz_2884" to 5),
                    ),
            )!!
        // 聚合时空：继承顺位第1件(丧恸哀光: 火/13975攻)、第2件(银之键: 8攻速/19弹) + 银之键门之匙(+1200攻/+800弹/+120%攻速)
        assertEquals(ElementType.FIRE, build.weapon.element)
        assertEquals(BigSci.of(13975), build.weapon.baseAtk)
        assertTrue("银之键门之匙应提供 >=1200 固定攻击", build.flatAtk >= 1200.0)
        assertTrue("银之键门之匙应提供 +800 载弹量", build.effectiveAmmo >= 819)
        assertEquals("6★ 门之主应发射 3 颗能量球", 3, build.effectiveHitCount)
        assertEquals("5层未出手蓄层应提供 +2000% 攻击力桶", 2000.0, build.atkPctBuckets["yog_wait_atk"] ?: 0.0, 0.01)

        // 命中恐慌普通敌：1200真伤 + 直接击败
        val mob = catalog.enemies["ggz_mob_zombie"]!!
        val def = EnemyDefenseSnapshot(mob, mob.maxHp, 0, status, emptyMap(), 0.0)
        val hit = DamagePipeline.calculateHit(build, def, deterministicCrit = true)
        assertTrue("门之主命中恐慌敌人应附加 >=1200 真伤", hit.trueDamageBypass >= BigSci.of(1200))
        assertTrue("门之主命中恐慌普通敌应直接击败", hit.executed)
    }

    @Test
    fun test03_YogSevenStarMultiElementOrbsAndTenStatusTrueDmg() {
        val catalog = loadCatalog()
        // 主套：7★尤格 + 丧恸哀光(火) + 仲夏冰点(冰) -> 聚合 2 种属性，发射 2*3 = 6 颗能量球
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_out_starter", listOf("ggz_4357", "ggz_21198", "ggz_21183")),
            )
        val status = StatusManager(isBoss = true)
        status.applyStatus(StatusType.BURN, 80)
        status.applyStatus(StatusType.BLEED, 80)
        status.applyStatus(StatusType.POISON, 80)
        status.applyStatus(StatusType.FROSTBITE, 80)
        status.applyStatus(StatusType.VULNERABLE, 80)
        status.applyStatus(StatusType.PANIC, 80)
        val distinct = status.distinctAbnormalCount()
        assertEquals(6, distinct)

        val build =
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx = BuildEvalContext(activeWeaponSlot = 0, targetStatusManager = status),
            )!!
        assertEquals("7★ 原初收束应聚合火与冰两种攻击属性", setOf(ElementType.FIRE, ElementType.ICE), build.convergedElements)
        assertEquals("7★ 混沌泡影应发射 属性数(2)×3 = 6 颗能量球", 6, build.effectiveHitCount)
        assertTrue("7★ 应继承其余武器 120% 攻击力之和", build.weapon.baseAtk >= BigSci.of((13975 + 3338) * 1.19))

        val boss = catalog.enemies["ggz_boss_will"]!!
        val def = EnemyDefenseSnapshot(boss, boss.maxHp, 0, status, emptyMap(), 0.0)
        val hit = DamagePipeline.calculateHit(build, def, deterministicCrit = true)
        assertEquals("每种异常应造成 1200 真伤 (6×1200=7200)", 7200.0, hit.trueDamageBypass.toDoubleSafe(), 1.0)
        assertFalse("BOSS 不应被普通/精英斩杀词条直接斩杀", hit.executed)
    }

    @Test
    fun test04a_SelfConvergenceCrossWorldGate() {
        val catalog = loadCatalog()
        val unitBefore =
            AolaUnitStats(
                name = "观测者",
                originWorld = "ggz",
                selfConvergence = true,
                convergedWorlds = emptySet(),
                ablLevels = mapOf("崩坏能同调" to 5, "神座阶位" to 5),
            )
        val resLocked =
            AolaDamageModel.evaluateCrossWorldProgression(
                unit = unitBefore,
                catalog = catalog,
                activeWorldId = "ggz",
                enforceConvergenceGate = true,
            )
        assertTrue("本世界 ggz 体系应生效", "ggz" in resLocked.activeWorldIds)
        assertFalse("未收束的 genshin 体系在 ggz 不应跨界生效", "genshin" in resLocked.activeWorldIds)

        val unitAfter = unitBefore.copy(convergedWorlds = setOf("genshin"))
        val resConverged =
            AolaDamageModel.evaluateCrossWorldProgression(
                unit = unitAfter,
                catalog = catalog,
                activeWorldId = "ggz",
                enforceConvergenceGate = true,
            )
        assertTrue("完成时空收束后 genshin 体系应在 ggz 跨界全额生效", "genshin" in resConverged.activeWorldIds)
        assertTrue("收束后总乘区应远大于收束前", resConverged.totalIndependentMul > resLocked.totalIndependentMul)
        assertTrue("时空收束独立终极乘区应 > 1", resConverged.convergenceBonusMul > BigSci.ONE)
    }

    @Test
    fun test04b_CausalImmunityAndZeroWorldRejection() {
        val catalog = loadCatalog()
        val unitAfter =
            AolaUnitStats(
                name = "观测者",
                originWorld = "ggz",
                selfConvergence = true,
                convergedWorlds = setOf("genshin"),
            )
        val reflectEnemy =
            EnemyDef(
                id = "test_reflect",
                name = "反射测试靶",
                isBoss = true,
                maxHp = BigSci.of(1e9),
                atk = BigSci.ZERO,
                eliteSkills = setOf(EliteSkill.REFLECT),
            )
        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_out_starter", listOf("ggz_ak47", null, null)))
        val penaltyRules =
            listOf(AffixEntry("world_suppress", "异界法则压制-90%", AffixOp.FinalMul(0.1)))
        val session =
            CombatSession(
                catalog = catalog,
                loadout = loadout,
                enemyDef = reflectEnemy,
                worldRules = penaltyRules,
                unitStats = unitAfter,
                selfConvergence = true,
            )
        val hpBefore = session.playerHp
        val report = session.step(CombatAction.AttackWeapon(0))
        assertEquals("具备时空收束时应免疫反射伤害", hpBefore, session.playerHp)
        assertTrue("战报应记录因果唯一性免反震", report.logs.any { it.contains("时空收束") })

        val buildWithZeroReject =
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx = BuildEvalContext(activeWeaponSlot = 0, selfConvergence = true),
                worldRules = penaltyRules,
            )!!
        assertEquals("世界排斥力归零应忽略负向 FinalMul 压制", BigSci.ONE, buildWithZeroReject.finalMulFactor)
    }

    @Test
    fun test05_VariantResonanceGeometricMultiplier() {
        // 雷电芽衣(2) + 黄泉(2221) + 雷电将军(2406) = 3位雷电同位体 -> 2^(3-1) = ×4.0
        val raiden3 = SelfConvergenceEngine.evaluateVariantResonance(setOf(2, 2221, 2406))
        assertEquals(4.0, raiden3.totalMultiplier, 0.001)
        assertEquals(1, raiden3.activeGroups.size)

        // 再叠加 大慈树王(2401) + 纳西妲(2404) = ×2.0 -> 合计 ×8.0
        val dualGroup = SelfConvergenceEngine.evaluateVariantResonance(setOf(2, 2221, 2406, 2401, 2404))
        assertEquals(8.0, dualGroup.totalMultiplier, 0.001)
        assertEquals(2, dualGroup.activeGroups.size)

        // 玩家(0) + 尤格·索托斯(2131) -> 门与观测者同源 ×2.0
        val yogOrigin = SelfConvergenceEngine.evaluateVariantResonance(setOf(2131), includePlayerOrigin = true)
        assertEquals(2.0, yogOrigin.totalMultiplier, 0.001)
    }

    @Test
    fun test06a_DirectDeathAndActionAdvance() {
        val catalog = loadCatalog()
        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_out_starter", listOf("bs_wep_alice_clock", null, null)))

        // 1. 直死（若娜瓦 2402 / 上杉绘梨衣 2502）直接抹除 BOSS 的根性与复活
        val immortalBoss =
            EnemyDef(
                id = "test_immortal_boss",
                name = "不灭测试魔王",
                isBoss = true,
                maxHp = BigSci.of(50_000),
                atk = BigSci.ZERO,
                eliteSkills = setOf(EliteSkill.GUTS, EliteSkill.REVIVE_ORB),
            )
        val deathSession =
            CombatSession(
                catalog = catalog,
                loadout = loadout,
                enemyDef = immortalBoss,
                companionIds = setOf(2402),
                rng = Random(42),
            )
        val deathReport = deathSession.step(CombatAction.AttackWeapon(0))
        assertEquals("直死应抹除根性与复活直接击杀目标", CombatOutcome.WIN, deathReport.outcome)
        assertTrue(deathReport.logs.any { it.contains("直死裁定") })

        // 2. 拉条（伊斯塔露 2403 + 苏恩曦 2506）缩短切套与奥义冷却并追加段数
        val dualLoadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_out_starter", listOf("bs_wep_alice_clock", null, null)),
                subSet = GearSetSlots("ggz_out_starter", listOf("bs_wep_alice_clock", null, null)),
            )
        val advanceSession =
            CombatSession(
                catalog = catalog,
                loadout = dualLoadout,
                enemyDef = catalog.enemies["dummy_std"]!!,
                isDummyMode = true,
                companionIds = setOf(2403, 2506),
            )
        advanceSession.step(CombatAction.SwapGearSet) // 切套进入 80 ticks 冷却
        val cdAfterSwap = advanceSession.swapCdTicks
        val advReport = advanceSession.step(CombatAction.AttackWeapon(0))
        assertTrue(
            "双拉条携行应大幅缩减切套冷却 (原:$cdAfterSwap 现:${advanceSession.swapCdTicks})",
            advanceSession.swapCdTicks <= cdAfterSwap - 30,
        )
        assertTrue(advReport.logs.any { it.contains("时流拉条") })
    }

    @Test
    fun test06b_DualFormCollapseAndMirrorPupilCopy() {
        val catalog = loadCatalog()
        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_out_starter", listOf("bs_wep_alice_clock", null, null)))

        // 3. 双形态零成本切换（夏弥 2501：常态 <-> 大地与山之王完全体）
        val formSession =
            CombatSession(
                catalog = catalog,
                loadout = loadout,
                enemyDef = catalog.enemies["dummy_std"]!!,
                isDummyMode = true,
                companionIds = setOf(2501),
            )
        assertTrue("携行夏弥应启用形态坍缩开关", formSession.canToggleCollapseForm)
        val tickBefore = formSession.tick
        val toggleReport = formSession.step(CombatAction.ToggleCollapseForm)
        assertEquals("形态坍缩切换应为零成本不消耗回合 Tick", tickBefore, formSession.tick)
        assertTrue(formSession.collapseFormActive)
        assertTrue(toggleReport.logs.any { it.contains("大地与山之王") })

        // 4. 镜瞳复制（零 2504）：自动复制最高独立词条桶
        val mirrorBuild =
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx = BuildEvalContext(activeWeaponSlot = 0, companionIds = setOf(2504)),
            )!!
        val copied = mirrorBuild.mulBuckets["mirror_pupil_copy"] ?: 0.0
        assertTrue("言灵·镜瞳应复制当前最高独立词条 >=460% (实得:$copied)", copied >= 460.0)
        assertEquals("言灵·镜瞳应提供 +1 镜影追击段数", 1, mirrorBuild.companionExtraHits)
    }

    @Test
    fun test07_CombatProtocolParsesSelfConvergenceFields() {
        val beginLine =
            "@MBCOMBAT|BEGIN|MODE=BATTLE|ENEMY=ggz_boss_will|WORLD=ggz|MIT_LV=15" +
                "|COMPANIONS=2131,2406,2221|MARRIED=1|TSP=1000|STAR_BUFF=0"
        val unitLine =
            "@MBCOMBAT|UNIT|DIV=5|MAGICS=2|WORLD=ggz|SELF_CONV=1" +
                "|CONVERGED=ggz,genshin,dragon_raja|FORM=1|ABLS=崩坏能同调:5,神座阶位:5"
        val lines =
            listOf(
                fakeLine(beginLine),
                fakeLine("@MBCOMBAT|EQUIP|M_OUT=ggz_out_starter|M_WEP=ggz_4357,ggz_21198,ggz_2886"),
                fakeLine(unitLine),
                fakeLine("@MBCOMBAT|END"),
            )
        val req = CombatProtocolParser.parseCombatRequest(lines)
        assertNotNull(req)
        assertTrue(req!!.selfConvergence)
        assertEquals(setOf("ggz", "genshin", "dragon_raja"), req.convergedWorlds)
        assertTrue(req.initialCollapseForm)
        assertEquals(setOf(2131, 2406, 2221), req.companionIds)
        assertEquals(1, req.marriedCount)
    }

    @Test
    fun test08_YogSevenStarRealStatsAndExclusiveAuthorityMultipliers() {
        val catalog = loadCatalog()
        val yog7 = catalog.weapons["ggz_4357"]!!
        assertTrue("7★ 尤格不应停留在占位白值 1", yog7.baseAtk >= BigSci.of(4800))
        assertTrue("7★ 尤格技能倍率应 >= 180%", yog7.skillPct >= 180.0)
        assertTrue("7★ 尤格攻速应 >= 4.0", yog7.fireRate >= 4.0)
        assertTrue("7★ 尤格载弹应 >= 60", yog7.ammo >= 60)

        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_out_starter", listOf("ggz_4357", "ggz_21198", "ggz_21183")),
            )
        val build =
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx = BuildEvalContext(activeWeaponSlot = 0),
            )!!
        assertEquals("7★ 原初权能独立乘区应生效 (+350%)", 350.0, build.mulBuckets["yog7_primordial"] ?: 0.0, 0.01)
        assertEquals("7★ 双属性聚合独立乘区应为 +240%", 240.0, build.mulBuckets["yog7_multi_elem"] ?: 0.0, 0.01)
        assertTrue("7★ 暴击率应包含基础25% + 权能35%", build.critRatePct >= 60.0)
        assertTrue("7★ 暴伤应包含基础200% + 权能120%", build.critDmgPct >= 320.0)
        assertTrue("7★ 移速加成应生效", build.moveSpeedPct >= 25.0)
        assertNotNull("应生成尤格实时继承快照", build.yogConvergence)
        assertEquals(2, build.yogConvergence!!.allSourceWeaponNames.size)
    }

    @Test
    fun test09_RandolphCarterSanStateMachineAndCombatSettlement() {
        val catalog = loadCatalog()
        // 验证行内 SAN_STATE 解析同步支持
        val inlineSan = GearCatalogLoader.parseInlineAffix("test_san", "SAN_STATE:60:60:55:375:18908.2")
        assertNotNull("GearCatalogLoader 应支持行内 SAN_STATE 解析", inlineSan)
        assertTrue(inlineSan!!.op is AffixOp.SanState)

        // 验证伦道夫·卡特已加载真实 SAN_STATE 词条
        val carter = catalog.outfits["ggz_50023"]!!
        assertTrue("伦道夫·卡特应挂载 SAN_STATE 词条", carter.affixes.any { it.op is AffixOp.SanState })
        val previewDef = EquipmentStatAggregator.outfitPreviewDefenseSummary(carter)
        assertTrue("伦道夫服装摘要应展示真实高SAN减伤与闪避而非减伤0%: $previewDef", previewDef.contains("减伤55%") && previewDef.contains("闪避60%"))

        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_50023", listOf("ggz_21198", null, null)))
        val highBuild = AffixRuleEngine.compileForWeapon(catalog, loadout, BuildEvalContext(activeWeaponSlot = 0, sanValue = 100.0))!!
        val lowBuild = AffixRuleEngine.compileForWeapon(catalog, loadout, BuildEvalContext(activeWeaponSlot = 0, sanValue = 20.0))!!
        val zeroBuild = AffixRuleEngine.compileForWeapon(catalog, loadout, BuildEvalContext(activeWeaponSlot = 0, sanValue = 0.0))!!

        assertEquals(SanTier.HIGH_SAN, highBuild.sanSnapshot!!.tier)
        assertEquals(60.0, highBuild.evadePct, 0.01)
        assertEquals(0.45, highBuild.mitigationFactor, 0.01)

        assertEquals(SanTier.LOW_SAN, lowBuild.sanSnapshot!!.tier)
        assertTrue("低SAN应提供高额独立全伤桶", (lowBuild.mulBuckets["san_state_dmg"] ?: 0.0) >= 250.0)

        assertEquals(SanTier.MADNESS, zeroBuild.sanSnapshot!!.tier)
        assertEquals(400.0, zeroBuild.mulBuckets["san_state_dmg"] ?: 0.0, 0.01)
        assertEquals(0.0, zeroBuild.evadePct, 0.01)

        val def = EnemyDefenseSnapshot(catalog.enemies["dummy_std"]!!, BigSci.parse("1e60"), 0, StatusManager(), emptyMap(), 0.0)
        val highHit = DamagePipeline.calculateHit(highBuild, def, deterministicCrit = true)
        val lowHit = DamagePipeline.calculateHit(lowBuild, def, deterministicCrit = true)
        assertTrue("低SAN独立增伤应显著高于高SAN同条件单发", lowHit.totalDamage > highHit.totalDamage * 3.0)

        // 战中 SAN=0 疯狂倍率判定与实时状态追踪
        val session =
            CombatSession(
                catalog = catalog,
                loadout = loadout,
                enemyDef = catalog.enemies["dummy_std"]!!,
                isDummyMode = true,
                rng = Random(2026),
            )
        assertEquals(SanStateMachine.DEFAULT_SAN, session.currentSan, 0.01)
        session.playerStatus.setMeter("san", 0.0)
        val madReport = session.step(CombatAction.AttackWeapon(0))
        val rolled = session.lastSanMadnessMul
        assertNotNull("SAN=0 攻击应记录疯狂倍率", rolled)
        assertTrue("疯狂倍率应在 [0.01, 18908.2] 范围内 (实得:$rolled)", rolled!! in 0.01..18908.2)
        assertTrue("战报应包含疯狂赌局日志", madReport.logs.any { it.contains("疯狂赌局") })
    }

    @Test
    fun test10_EquipmentStatAggregatorAndSkillImplFacts() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_50023", listOf("ggz_2884", "ggz_21198", "ggz_2886")),
                subSet = GearSetSlots("ggz_4559", listOf("ggz_4357", "ggz_21183", null)),
                familiarId = "ggz_7239",
                starSpiritId = "ggz_4454",
                activeBadgeIds = listOf("ggz_4287", "ggz_4498"),
            )
        val agg =
            EquipmentStatAggregator.aggregate(
                catalog = catalog,
                loadout = loadout,
                baseCtx = BuildEvalContext(companionIds = setOf(2131), selfConvergence = true),
                marriedCount = 1,
                overrideBaseHp = 2500,
            )
        assertTrue("总生命应包含基础+服装并乘算誓约", agg.totalMaxHp > 9000)
        assertTrue("高SAN下总减伤应 >= 55%", agg.totalMitigationPct >= 55.0)
        assertTrue("高SAN下闪避应 >= 60%", agg.evadePct >= 60.0)
        assertNotNull("应包含伦道夫 SAN 快照", agg.sanSnapshot)
        assertTrue("应包含主/副套尤格继承快照", agg.yogSnapshots.size >= 2)
        assertTrue("理论单发基准应 > 0", agg.previewSingleHit.isPositive)
        assertTrue("同源共鸣(玩家+尤格)应生效 ×2", agg.variantResonanceMul >= 2.0)

        // 空武器槽场景也必须稳定聚合服装与被动
        val emptyWepLoadout = LoadoutState(mainSet = GearSetSlots("ggz_50023", listOf(null, null, null)))
        val passiveAgg = EquipmentStatAggregator.aggregate(catalog = catalog, loadout = emptyWepLoadout)
        assertEquals(6879, passiveAgg.totalMaxHp)
        assertEquals(55.0, passiveAgg.totalMitigationPct, 0.1)

        // 验证角色面板能力实装标签严格符合代码事实
        val playerCsv =
            CharaCsvMeta(
                charaId = 0,
                fullName = "圣痕观测者",
                callName = "你",
                authority = "时空收束·唯一性坍缩（免疫时间回溯/历史抹杀/因果即死，异界排斥归零）",
                abilities = listOf("战斗能力" to 60, "崩坏能同调" to 5),
                talents = listOf("时空收束"),
                selfConverged = true,
                collapseForms = "观测者常态|时空收束完全体|1|全伤爆发",
            )
        val profile =
            buildCharaProfileSnapshot(
                target = EraCharaPanelTarget.Player,
                hud = EraHud(),
                csvMeta = playerCsv,
                catalog = catalog,
                loadout = loadout,
                allButtons = emptyList(),
            )
        val selfConvSkill = profile.skills.first { it.name == "时空收束·自身收束" }
        val collapseSkill = profile.skills.first { it.name == "观测者形态坍缩" }
        val progAblSkill = profile.skills.first { it.name == "崩坏能同调" }
        val loreAblSkill = profile.skills.first { it.name == "战斗能力" }
        assertEquals(CharaSkillImplStatus.ACTIVE_NUMERIC, selfConvSkill.implStatus)
        assertEquals(CharaSkillImplStatus.ACTIVE_NUMERIC, collapseSkill.implStatus)
        assertEquals(CharaSkillImplStatus.ACTIVE_NUMERIC, progAblSkill.implStatus)
        assertEquals(CharaSkillImplStatus.LORE_NARRATIVE, loreAblSkill.implStatus)
    }

    @Test
    fun `old character skill list includes all 12 world progression tracks`() {
        CombatProtocolParser.clearLiveStatCache()
        val catalog = loadCatalog()
        assertEquals("应加载 12 个世界养成体系", 12, catalog.progressionByWorld.size)

        val kianaCsv =
            CharaCsvMeta(
                charaId = 1,
                fullName = "琪亚娜·卡斯兰娜",
                callName = "琪亚娜",
                abilities = listOf("战斗能力" to 25, "崩坏能同调" to 3),
            )
        val profile =
            buildCharaProfileSnapshot(
                target = EraCharaPanelTarget.Character("琪亚娜"),
                hud = EraHud(),
                csvMeta = kianaCsv,
                catalog = catalog,
                loadout = null,
                allButtons = emptyList(),
                liveAbl = CombatProtocolParser.liveAblForChara(1, emptyList()),
            )
        val allTracks = catalog.progressionByWorld.values.flatten().map { it.trackAbl }.distinct()
        val skillNames = profile.skills.map { it.name }.toSet()
        for (track in allTracks) {
            assertTrue("旧角色能力页应包含体系轨道 $track", track in skillNames)
        }
        val genshinCard = profile.skills.first { it.name == "神座阶位" }
        val bsCard = profile.skills.first { it.name == "不死魂阶" }
        val drCard = profile.skills.first { it.name == "龙血阶位" }
        assertTrue(genshinCard.subtitle.contains("0/5 · 未修炼"))
        assertTrue(bsCard.subtitle.contains("0/5 · 未修炼"))
        assertTrue(drCard.subtitle.contains("0/4 · 未修炼"))
        assertEquals(CharaSkillImplStatus.LORE_NARRATIVE, genshinCard.implStatus)

        val genshinProg = profile.worldProgressions.first { it.worldId == "genshin" }
        assertFalse(genshinProg.isTrained)
        assertEquals("未修炼", genshinProg.multiplierText)
    }

    @Test
    fun `live MBSTAT protocol frame caches and overrides csv abl in panel`() {
        CombatProtocolParser.clearLiveStatCache()
        val catalog = loadCatalog()
        val kianaCsv =
            CharaCsvMeta(
                charaId = 1,
                fullName = "琪亚娜·卡斯兰娜",
                callName = "琪亚娜",
                abilities = listOf("战斗能力" to 25, "崩坏能同调" to 3),
            )
        val statLines =
            listOf(
                fakeLine("@MBSTAT|BEGIN"),
                fakeLine("@MBSTAT|CHARA|1"),
                fakeLine("@MBSTAT|ABL|崩坏能同调=5|魂卡槽位阶=2|神座阶位=3"),
                fakeLine("@MBSTAT|ABL|不死魂阶=2|龙血阶位=1"),
                fakeLine("@MBSTAT|END"),
            )
        val liveAbl = CombatProtocolParser.liveAblForChara(1, statLines)
        assertEquals(5, liveAbl["崩坏能同调"])
        assertEquals(2, liveAbl["魂卡槽位阶"])
        assertEquals(3, liveAbl["神座阶位"])
        assertEquals(1, liveAbl["龙血阶位"])

        val cachedAbl = CombatProtocolParser.liveAblForChara(1, emptyList())
        assertEquals(3, cachedAbl["神座阶位"])

        val syncedProfile =
            buildCharaProfileSnapshot(
                target = EraCharaPanelTarget.Character("琪亚娜"),
                hud = EraHud(),
                csvMeta = kianaCsv,
                catalog = catalog,
                loadout = null,
                allButtons = emptyList(),
                liveAbl = cachedAbl,
            )
        val genshinCard = syncedProfile.skills.first { it.name == "神座阶位" }
        assertEquals(CharaSkillImplStatus.ACTIVE_NUMERIC, genshinCard.implStatus)
        assertEquals("3/5", genshinCard.levelTag)

        val genshinProg = syncedProfile.worldProgressions.first { it.worldId == "genshin" }
        assertTrue(genshinProg.isTrained)
        assertTrue(genshinProg.trackDetails.any { it == "神座阶位 3/5" })
        CombatProtocolParser.clearLiveStatCache()
    }
}
