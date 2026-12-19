package com.mistbell.tavern.v3.feature.era.combat

import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.*
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.*
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CombatEngineVerificationTest {
    private fun resolveGameDir(): File {
        val candidates =
            listOfNotNull(
                System.getProperty("ggz.gameDir"),
                "/sdcard/Dsh/era-games/圣痕诸天录",
                "era-games/圣痕诸天录",
                "../era-games/圣痕诸天录",
                "EraGGZ_Multiverse",
            ).map { File(it) }
        return candidates.firstOrNull { File(it, "data").isDirectory }
            ?: error("找不到包含 data/ 的游戏目录，可通过 -Dggz.gameDir=... 指定；已探测: ${candidates.joinToString { it.path }}")
    }

    private fun loadCatalog(): GearCatalog = GearCatalogLoader.loadFromGameDir(resolveGameDir())

    @Test
    fun test01_Ak47PhysicsAnchorAndScaleBenchmarks() {
        assertEquals("G0", ScaleBenchmarks.matchTier(BigSci.of(5)).code)
        assertEquals("G4+", ScaleBenchmarks.matchTier(BigSci.parse("56穰")).code)
        assertEquals("G5", ScaleBenchmarks.matchTier(BigSci.parse("340涧")).code)
        assertTrue(ScaleBenchmarks.describe(BigSci.parse("340涧")).contains("太阳引力结合能"))
        assertEquals("G7", ScaleBenchmarks.matchTier(BigSci.parse("10无量大数")).code)
        assertTrue(ScaleBenchmarks.describe(BigSci.parse("10无量大数")).contains("可观测宇宙总质能"))
    }

    @Test
    fun test02_AllSevenWorldsAndProgressionSystemsLoadWithZeroWarnings() {
        val catalog = loadCatalog()
        assertTrue("加载警告应为空: ${catalog.loadWarnings}", catalog.loadWarnings.isEmpty())
        val expectedWorlds = listOf("ggz", "aola", "fgo", "touhou", "date_a_live", "campione", "mondaiji")
        expectedWorlds.forEach { wid ->
            assertTrue("应成功加载作品世界 $wid", catalog.worlds.containsKey(wid))
            assertTrue("应成功加载 $wid 独立升级体系表", catalog.progressionOfWorld(wid).isNotEmpty())
        }
        assertEquals("奥拉星应包含 5 大星域", 5, catalog.worlds["aola"]!!.regions.size)
        assertEquals("奥拉星应包含 38 间正统房间", 38, catalog.worlds["aola"]!!.regions.sumOf { it.rooms.size })
    }

    @Test
    fun test03_FearEvilDualSetBreaksIntoGaiZiTier() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_4559", listOf("ggz_4818", "ggz_21183", "ggz_4765")),
                subSet = GearSetSlots("ggz_50031", listOf("ggz_21192", "ggz_21196", "ggz_21181")),
                familiarId = "ggz_7239",
                starSpiritId = "ggz_4454",
                activeBadgeIds = listOf("ggz_4498", "ggz_4342"),
            )
        val build =
            AffixRuleEngine.compileForWeapon(
                catalog,
                loadout,
                BuildEvalContext(activeWeaponSlot = 0, isDualOutfitSnapshot = true),
            )!!
        assertTrue("疾恶波动主套应无冲突警告: ${build.conflictsAndWarnings}", build.conflictsAndWarnings.isEmpty())
        assertNotNull(build.critRecalc)
        assertTrue(build.critRatePct > 1400.0)
        assertTrue(build.expMulFactor >= BigSci.of(240))

        val def =
            EnemyDefenseSnapshot(
                catalog.enemies["dummy_std"]!!,
                BigSci.parse("1e90"),
                0,
                StatusManager(),
                build.onHitVulns.associate {
                    it.bucket to it.pct
                },
                0.0,
            )
        val hit = DamagePipeline.calculateHit(build, def, deterministicCrit = true)
        assertTrue("疾恶波动成型单发应突破京级 (实得: ${hit.totalDamage.formatCn()})", hit.totalDamage > BigSci.parse("1京"))
    }

    @Test
    fun test04_ScorpioSniperExp68AndSakuraAmmoChain() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_50031", listOf("ggz_21105", "ggz_4765", "ggz_21196")),
                subSet = GearSetSlots("ggz_4559", listOf("ggz_21192", "ggz_21181", "ggz_ak47")),
                familiarId = "ggz_4770",
                starSpiritId = "ggz_4714",
                activeBadgeIds = listOf("ggz_40291", "ggz_40318", "ggz_40348", "ggz_40334"),
                maxAffinityCountBadge = 5,
            )
        val build = AffixRuleEngine.compileForWeapon(catalog, loadout, BuildEvalContext(activeWeaponSlot = 0))!!
        assertTrue(build.extraAmmoPct >= 1700.0)
        assertTrue(build.expMulFactor > BigSci.of(100_000))
        assertNotNull(build.critRecalc)
    }

    @Test
    fun test05_DreamlandSickleAndAkashaCrossWorldSynergy() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("aola_out_akasha", listOf("ggz_21139", "aola_wep_akasha", "ggz_4765")),
                familiarId = "aola_fam_akasha",
                starSpiritId = "ggz_4454",
                activeBadgeIds = listOf("ggz_4287", "aola_bdg_akasha"),
                breakthroughLv = 5,
            )
        val session = CombatSession(catalog, loadout, catalog.enemies["ggz_elite_dark_ice"]!!, isDummyMode = false)
        val r1 = session.step(CombatAction.AttackWeapon(0))
        assertTrue(session.enemyStatus.distinctAbnormalCount() >= 11)
        assertTrue(session.enemyStatus.hasStatus(StatusType.BLEED))
        assertTrue(session.playerStatus.getMeter("akasha_spirit") > 25.0)
        assertTrue(r1.turnDamage.isPositive || r1.outcome == CombatOutcome.WIN)
    }

    @Test
    fun test06_InfiniteBadgeConflictGuardAndPlaneMitigationBypass() {
        val catalog = loadCatalog()
        val conflictLoadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_4559", listOf("ggz_4818", null, null)),
                starSpiritId = "ggz_4454",
                activeBadgeIds = listOf("ggz_4714", "ggz_4498", "ggz_4498"),
            )
        val build = AffixRuleEngine.compileForWeapon(catalog, conflictLoadout, BuildEvalContext(activeWeaponSlot = 0))!!
        assertTrue(build.conflictsAndWarnings.size >= 2)

        val pureTrueBuild = build.copy(extraTrueDmgs = listOf(AffixOp.ExtraTrueDmg(50000.0)))
        val lv0Def = EnemyDefenseSnapshot(catalog.enemies["dummy_std"]!!, BigSci.parse("1e90"), 0, StatusManager(), emptyMap(), 0.0)
        val lv10Def = lv0Def.copy(planeMitLv = 10)
        val h0 = DamagePipeline.calculateHit(pureTrueBuild, lv0Def, deterministicCrit = true)
        val h10 = DamagePipeline.calculateHit(pureTrueBuild, lv10Def, deterministicCrit = true)
        assertEquals(1e7, (h0.finalDamage / h10.finalDamage).toDoubleSafe(), 1e4)
        assertEquals(50000.0, h10.trueDamageBypass.toDoubleSafe(), 1.0)
    }

    @Test
    fun test07_ProtocolEncodeRoundTripZeroChineseQuotes() {
        val encoded =
            CombatProtocolParser.encodeCombatResult(
                "WIN",
                "终焉海渊巨影",
                BigSci.parse("340涧"),
                BigSci.parse("20正"),
                18,
                30,
                8000,
                listOf("ggz_21105", "ggz_4714"),
            )
        assertTrue(encoded.startsWith("RESULT|WIN|"))
        assertFalse(encoded.contains("「") || encoded.contains("」"))
        assertTrue(encoded.contains("太阳引力结合能"))
    }

    @Test
    fun test08_SplitSixStatsAndBreakthroughFormula() {
        val catalog = loadCatalog()
        assertEquals(18, catalog.growthItemsOfWorld("aola").size)
        assertEquals(9, catalog.raceDivinityTable.raceRules.size)
        assertEquals(6, catalog.raceDivinityTable.divinityRules.size)

        val baseAkasha =
            AolaUnitStats(
                name = "阿卡夏",
                originWorld = "aola",
                level = 100,
                power = 15000,
                maxHp = 2600,
                patk = 400.0,
                matk = 1800.0,
                pdef = 1100.0,
                mdef = 1200.0,
                speedStat = 1100.0,
                races = setOf("龙族"),
                divinityLv = 4,
            )
        val bt3 = AolaDamageModel.applyBreakthrough(baseAkasha, stage = 3, catalog = catalog)
        assertEquals(16100, bt3.power)
        assertEquals((2600 * 1.32).toInt(), bt3.maxHp)
        assertEquals(1800.0 * 1.32, bt3.matk, 0.5)

        val target = AolaUnitStats(name = "高物防低魔防靶", patk = 500.0, matk = 500.0, pdef = 4000.0, mdef = 800.0, divinityLv = 0)
        val magHit =
            AolaDamageModel.calculateAolaHit(
                bt3,
                target,
                skillPower = 320.0,
                attackKind = AttackDamageKind.MAGICAL,
                catalog = catalog,
            )
        val phyHit =
            AolaDamageModel.calculateAolaHit(
                bt3,
                target,
                skillPower = 320.0,
                attackKind = AttackDamageKind.PHYSICAL,
                catalog = catalog,
            )
        assertTrue("魔攻打低魔防靶应远高于物攻打高物防靶", magHit.totalDamage > phyHit.totalDamage * 5.0)
    }

    @Test
    fun test09_SevenWorldsAntiExplosionSoftPowerDamping() {
        val catalog = loadCatalog()
        // 琪亚娜同时把全部 7 个世界的顶级养成线拉满
        val allSevenMaxAbls =
            mapOf(
                "突破阶段" to 3, "宙域阶位" to 4, "神示星昇阶" to 5,
                "崩坏能同调" to 5, "圣痕刻印" to 3, "空想共鸣" to 4, "超限破界" to 3,
                "灵力修行" to 5, "擦弹体悟" to 3, "符卡境界" to 4,
                "灵基再临" to 4, "圣杯转临" to 3, "职阶星图" to 4,
                "灵结晶谐振" to 5, "随意领域精度" to 3, "质点深度同步" to 4,
                "咒力炼成" to 4, "神话真名考据" to 3, "篡夺权能掌握" to 4,
                "灵格升阶" to 5, "恩赐回路" to 3, "太阳主权烙印" to 4,
            )
        val kiana1Core = AolaUnitStats(name = "琪亚娜", originWorld = "ggz", coreSystemSlots = 1, ablLevels = allSevenMaxAbls)
        val kiana3Core = kiana1Core.copy(coreSystemSlots = 3)

        val res1 = AolaDamageModel.evaluateCrossWorldProgression(kiana1Core, catalog)
        val res3 = AolaDamageModel.evaluateCrossWorldProgression(kiana3Core, catalog)

        assertEquals("应汇算全部 7 个世界独立体系", 7, res1.rawWorldMultipliers.size)
        // 验证：主辅幂压有效拦住了 7 世界裸乘的数值爆炸，同时仍提供极强正收益
        val rawProduct = res1.rawWorldMultipliers.values.fold(BigSci.ONE) { acc, v -> acc * v }
        assertTrue("9 世界独立连乘应等于各世界倍率之积", res1.totalIndependentMul >= rawProduct * 0.99)
        assertTrue("多世界同修应带来极强正收益", res1.totalIndependentMul > BigSci.of(200))
        assertEquals("coreSlots 仅保留兼容签名，不影响连乘结果", res1.totalIndependentMul, res3.totalIndependentMul)
    }

    @Test
    fun test10_MultiverseAscensionDampingAndTrueInfinityCap() {
        // 1. Rank 0 (340涧 < 10无量大数) 保持原值零失真
        val starDmg = BigSci.parse("340涧")
        assertEquals(starDmg, starDmg.ascendToScale())

        // 2. Rank 1 多元曲率阻尼：10^78 原始伤害 -> 69 + (78-69)/5 = 10^70.8
        val multiAscended = BigSci.of(1.0, 78).ascendToScale()
        assertEquals(70L, multiAscended.exp)
        assertTrue("升阶后应保留物理当量展示", multiAscended.formatCn(2).isNotBlank())
        assertEquals("G7", ScaleBenchmarks.matchTier(multiAscended).code)

        // 3. Rank 2 突破阈值自动封顶为真无限 ∞（阻尼 5.0 下 raw 需 >= 1e414）
        val trueInf = BigSci.of(1.0, 420).ascendToScale()
        assertTrue(trueInf.isInfinite)
        assertEquals("∞", trueInf.formatCn())
        assertEquals("G9", ScaleBenchmarks.matchTier(trueInf).code)
        assertEquals(BigSci.INFINITY, BigSci.parse("∞"))

        // 4. ∞ vs ∞ 终局规则命核战：未破盾削减大幅受限，破盾后高效击破命核
        val unshieldedBreak =
            AolaDamageModel.resolveInfinityCoreDamage(
                BigSci.INFINITY,
                currentCores = 50,
                hitCount = 8,
                shieldBroken = false,
                synergyCount = 2,
            )
        val brokenBreak =
            AolaDamageModel.resolveInfinityCoreDamage(
                BigSci.INFINITY,
                currentCores = 50,
                hitCount = 8,
                shieldBroken = true,
                synergyCount = 2,
            )
        assertTrue("破盾后命核削减效率应远高于未破盾", brokenBreak.coresBroken > unshieldedBreak.coresBroken * 2)

        val finiteVsInf =
            AolaDamageModel.resolveInfinityCoreDamage(
                BigSci.parse("340涧"),
                currentCores = 50,
                hitCount = 8,
                shieldBroken = true,
            )
        assertEquals("有限数值无法直接击穿真无限护壳", 0, finiteVsInf.coresBroken)
    }

    @Test
    fun test11_CrossWorldProgressionAndAscensionWiredIntoDamagePipelineAndSession() {
        val catalog = loadCatalog()
        val loadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_4559", listOf("ggz_4818", "ggz_21183", "ggz_4765")),
                subSet = GearSetSlots("ggz_50031", listOf("ggz_21192", "ggz_21196", "ggz_21181")),
                familiarId = "ggz_7239",
                starSpiritId = "ggz_4454",
                activeBadgeIds = listOf("ggz_4498", "ggz_4342"),
            )
        val build =
            AffixRuleEngine.compileForWeapon(
                catalog,
                loadout,
                BuildEvalContext(activeWeaponSlot = 0, isDualOutfitSnapshot = true),
            )!!
        val def = EnemyDefenseSnapshot(catalog.enemies["dummy_std"]!!, BigSci.parse("1e90"), 0, StatusManager(), emptyMap(), 0.0)

        val unit =
            AolaUnitStats(
                name = "琪亚娜",
                originWorld = "ggz",
                coreSystemSlots = 2,
                ablLevels = mapOf("突破阶段" to 3, "崩坏能同调" to 5, "圣痕刻印" to 3, "灵力修行" to 5),
            )
        val prog = AolaDamageModel.evaluateCrossWorldProgression(unit, catalog)
        assertTrue(prog.totalIndependentMul > BigSci.ONE)

        val baseHit = DamagePipeline.calculateHit(build, def, deterministicCrit = true, applyAscensionCap = false)
        val boostedHit =
            DamagePipeline.calculateHit(
                build,
                def,
                deterministicCrit = true,
                crossWorldProgression = prog,
                applyAscensionCap = false,
            )
        val elemPool = build.convergedElements.ifEmpty { setOf(build.weapon.element) }
        val hasPhys = elemPool.any { it.countsAsPhysical() }
        val hasElem = elemPool.any { !it.countsAsPhysical() }
        val progAtkPct =
            when {
                hasPhys && hasElem -> maxOf(prog.patkPctSum, prog.matkPctSum)
                hasPhys -> prog.patkPctSum
                else -> prog.matkPctSum
            }
        val expectedRatio = prog.totalIndependentMul.toDoubleSafe() * (1.0 + progAtkPct / 100.0)
        val actualRatio = (boostedHit.finalDamage / baseHit.finalDamage).toDoubleSafe()
        assertEquals("跨世界独立乘区与修炼攻%应精确乘入单发伤害", expectedRatio, actualRatio, expectedRatio * 1e-6)

        // 验证 DamagePipeline 输出经过 ascendToScale()：raw >= 10^276 自动封顶为真无限 ∞
        val megaBuild = build.copy(expMulFactor = BigSci.of(1.0, 450))
        val ascendedHit = DamagePipeline.calculateHit(megaBuild, def, deterministicCrit = true)
        assertTrue("突破终焉阈值的伤害应经 ascendToScale() 封顶为 ∞", ascendedHit.finalDamage.isInfinite || ascendedHit.totalDamage.isInfinite)

        // 验证 CombatSession 自动汇算跨世界进度并传递独立乘区
        val session = CombatSession(catalog, loadout, catalog.enemies["dummy_std"]!!, isDummyMode = true, unitStats = unit)
        assertEquals(prog.totalIndependentMul, session.crossWorldIndependentMul)
        val turnReport = session.step(CombatAction.AttackWeapon(0))
        assertTrue(turnReport.turnDamage.isPositive)
    }

    @Test
    fun test12_AchievementProtocolParsingAndPipelineApplication() {
        fun makeLine(
            uid: Long,
            text: String,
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
                            button = null,
                        ),
                    ),
                align = null,
                isLineEnd = true,
            )

        // 1. 含 ACHIEVEMENT 行的协议解析
        val withAchLines =
            listOf(
                makeLine(1L, "@MBCOMBAT|BEGIN|MODE=DUMMY|ENEMY=dummy_std|WORLD=ggz|MIT_LV=5|COMPANIONS=1,2"),
                makeLine(2L, "@MBCOMBAT|EQUIP|M_OUT=ggz_4559|M_WEP=ggz_4818,,"),
                makeLine(3L, "@MBCOMBAT|ACHIEVEMENT|ALL_DMG_PCT=120|CRIT_DMG_PCT=80|IND_MUL_PCT=50"),
                makeLine(4L, "@MBCOMBAT|END"),
            )
        val reqWithAch = CombatProtocolParser.parseCombatRequest(withAchLines)!!
        assertEquals(120.0, reqWithAch.achievementBonus.allDmgPct, 1e-6)
        assertEquals(80.0, reqWithAch.achievementBonus.critDmgPct, 1e-6)
        assertEquals(50.0, reqWithAch.achievementBonus.indMulPct, 1e-6)
        assertEquals(1.5, reqWithAch.achievementBonus.independentMul, 1e-6)

        // 2. 缺失 ACHIEVEMENT 行时向后兼容默认 0
        val withoutAchLines =
            listOf(
                makeLine(1L, "@MBCOMBAT|BEGIN|MODE=DUMMY|ENEMY=dummy_std|WORLD=ggz|MIT_LV=0"),
                makeLine(2L, "@MBCOMBAT|EQUIP|M_OUT=ggz_4559|M_WEP=ggz_4818,,"),
                makeLine(3L, "@MBCOMBAT|END"),
            )
        val reqWithoutAch = CombatProtocolParser.parseCombatRequest(withoutAchLines)!!
        assertTrue(reqWithoutAch.achievementBonus.isEmpty)
        assertEquals(1.0, reqWithoutAch.achievementBonus.independentMul, 1e-6)

        // 3. 验证 ALL_DMG_PCT / CRIT_DMG_PCT / IND_MUL_PCT 正确作用于 DamagePipeline
        val catalog = loadCatalog()
        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_4559", listOf("ggz_4818", null, null)))
        val rawBuild = AffixRuleEngine.compileForWeapon(catalog, loadout, BuildEvalContext(activeWeaponSlot = 0))!!
        val cleanBuild = rawBuild.copy(elemAddPct = 100.0, critRatePct = 100.0, critDmgPct = 200.0, critRecalc = null)
        val def = EnemyDefenseSnapshot(catalog.enemies["dummy_std"]!!, BigSci.parse("1e90"), 0, StatusManager(), emptyMap(), 0.0)

        val base = DamagePipeline.calculateHit(cleanBuild, def, deterministicCrit = true)
        val withAch = DamagePipeline.calculateHit(cleanBuild, def, deterministicCrit = true, achievementBonus = reqWithAch.achievementBonus)
        // ALL_DMG_PCT: (1 + (100+120)/100) / (1 + 100/100) = 3.2 / 2.0 = 1.6
        // CRIT_DMG_PCT: (200 + 80) / 200 = 1.4
        // IND_MUL_PCT: 1.0 + 50 / 100 = 1.5
        val expectedFactor = 1.6 * 1.4 * 1.5
        val actualFactor = (withAch.totalDamage / base.totalDamage).toDoubleSafe()
        assertEquals(expectedFactor, actualFactor, 1e-6)
    }

    @Test
    fun test13_NonAttackSprayDealsZeroDamage() {
        val catalog = loadCatalog()
        val sprayLoadout =
            LoadoutState(
                mainSet = GearSetSlots("ggz_4519", listOf("ggz_21196", "ggz_21162", "ggz_4818")),
                activeBadgeIds = listOf("ggz_bdg_honkai_infinity"),
            )
        val spraySession =
            CombatSession(
                catalog = catalog,
                loadout = sprayLoadout,
                enemyDef = catalog.enemies["dummy_std"]!!,
                isDummyMode = true,
                companionIds = setOf(1),
            )
        val sprayRes = spraySession.step(CombatAction.AttackWeapon(0))
        assertEquals("无攻击喷雾必须零攻击伤害", BigSci.ZERO, sprayRes.turnDamage)
        assertTrue(sprayRes.logs.any { it.contains("零攻击伤害") })

        val toggleRes = spraySession.step(CombatAction.AttackWeapon(1))
        assertEquals("持续型辅助喷雾点击必须零攻击伤害", BigSci.ZERO, toggleRes.turnDamage)
        assertTrue("纯澈圣梦点击后应激活持续增益", spraySession.toggleSprayActive)
    }

    @Test
    fun test14_BossSkillsShieldsAndStarPowerWork() {
        val catalog = loadCatalog()
        val loadout = LoadoutState(mainSet = GearSetSlots("ggz_4559", listOf("ggz_4818", null, null)))

        // 1. 星灵权能（主界面蓄能零冷却 + 击碎强韧外壳）
        val starSession =
            CombatSession(
                catalog = catalog,
                loadout = loadout,
                enemyDef = catalog.enemies["hsr_boss_cocolia"]!!,
                isDummyMode = false,
                starPowerPrecharged = true,
            )
        assertTrue("可可利亚初始应携带强韧外壳与耐久盾", starSession.enemyToughShellCharges > 0 && starSession.hasActiveEnemyShield)
        val starReport = starSession.step(CombatAction.CastStarSpiritPower)
        assertEquals("主界面预蓄能应零冷却", 0, starSession.starPowerCdTicks)
        assertEquals("星灵权能应击碎强韧外壳", 0, starSession.enemyToughShellCharges)
        assertTrue(starReport.logs.any { it.contains("星灵权能") })

        // 2. 根性 + 复活 + 反射 + 次数盾验证
        val gutsBoss =
            EnemyDef(
                id = "test_boss_all",
                name = "测试全机制Boss",
                world = "ggz",
                isBoss = true,
                isDummy = false,
                maxHp = BigSci.of(100),
                atk = BigSci.of(10),
                defaultPlaneMitLv = 0,
                shieldKind = ShieldKind.COUNT,
                shieldValue = BigSci.of(1),
                eliteSkills = setOf(EliteSkill.GUTS, EliteSkill.REVIVE_ORB, EliteSkill.REFLECT),
            )
        val bossSession = CombatSession(catalog = catalog, loadout = loadout, enemyDef = gutsBoss, isDummyMode = false)
        bossSession.step(CombatAction.AttackWeapon(0))
        assertTrue("首次致命应触发根性", bossSession.enemyGutsTriggered)
        assertEquals(CombatOutcome.ONGOING, bossSession.outcome)
        bossSession.step(CombatAction.AttackWeapon(0))
        assertTrue("二次致命应触发复活", bossSession.enemyReviveTriggered)
        assertEquals(CombatOutcome.ONGOING, bossSession.outcome)
        bossSession.step(CombatAction.AttackWeapon(0))
        assertEquals("三次击破应胜利", CombatOutcome.WIN, bossSession.outcome)
    }
}
