@file:Suppress(
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.AffixEntry
import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import com.mistbell.tavern.v3.feature.era.combat.model.EnemyDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.combat.model.OutfitDef
import java.util.Locale

/** 特殊机制人类可读说明注册表（消除裸 ID，供详情页/总加成面板共用）。 */
object MechanicRegistry {
    data class MechanicMeta(
        val id: String,
        val title: String,
        val summary: String,
    )

    fun describe(mechanicId: String): MechanicMeta =
        when (mechanicId) {
            "yog_converge_6star" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "聚合时空 · 6★动态继承",
                    summary = "继承同套顺位第1件攻击属性与攻击力、第2件攻速与载弹；每2秒未出手下次+400%攻(叠5层)；发射3颗穿透能量球，命中恐慌敌附1200真伤并直杀普通/精英。",
                )
            "yog_converge_7star" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "原初收束 · 7★全属性聚合",
                    summary = "于自身7★白值上叠加同套其余武器所有属性及120%攻/速/弹之和，每多1属性+120%独立全伤；发射「属性数×3」颗穿透能量球，敌每异常附1200真伤(限10种)。",
                )
            "san_check_gamble" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "理智检定 · 0-100 SAN三段状态机",
                    summary = "高SAN(≥60)提供20%~60%闪避与25%~55%减伤；低SAN(1~59)提供+80%~+375%独立全伤；SAN=0独立全伤+400%并每次攻击触发1%~1890820%疯狂倍率。",
                )
            "silver_key_crit_10s" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "万物归一 · 门之匙共鸣",
                    summary = "使用后暴击率+70%持续10秒；装备时为泡泡/尤格武器提供+1200固攻、+800载弹与+120%攻速，并使尤格蓄层速率×2.2。",
                )
            "hp_loss_bleed_execute" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "生命残痕 · 损血斩杀",
                    summary = "每次攻击自损30%当前生命，累计损血满5000施加高额流血并解锁普通/精英斩杀。",
                )
            "toggle_spray_dual_phase" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "纯澈圣梦 · 双态喷雾",
                    summary = "开启态不产生攻击伤害，提供全伤×11与攻速飙升；关闭态回复25%最大生命并使使魔奥义冷却减半。",
                )
            "growth_phase_meter" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "阿卡夏四阶生长 · 执律汲养",
                    summary = "每次行动积攒灵能推进0→3阶形态（最高【花繁】），每阶全伤+80%，满阶无视常规护盾。",
                )
            "auto_trigger_offhand_sprays" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "夜光连携 · 自动喷雾",
                    summary = "主武器出手时自动联携触发同套非手持喷雾辅助效果。",
                )
            "mark_record_detonate" ->
                MechanicMeta(
                    id = mechanicId,
                    title = "天之幼子 · 刻印录伤引爆",
                    summary = "使魔奥义展开3秒【刻印】记录总伤，结束时按120%追加引爆。",
                )
            else ->
                MechanicMeta(
                    id = mechanicId,
                    title = mechanicId,
                    summary = "已接入战斗状态机的命名特殊机制。",
                )
        }
}

/** 单个武器槽位编译摘要（供总加成面板逐槽核对）。 */
data class WeaponSlotAggregate(
    val slotIndex: Int,
    val isSubSet: Boolean,
    val weaponId: String,
    val weaponName: String,
    val rarity: String,
    val isSupport: Boolean,
    val elementLabel: String,
    val effectiveAtk: BigSci,
    val fireRatePerSec: Double,
    val effectiveAmmo: Int,
    val infiniteAmmo: Boolean,
    val effectiveHitCount: Int,
    val critRatePct: Double,
    val critDmgPct: Double,
    val yogConvergence: YogConvergenceSnapshot? = null,
)

/** 独立乘区条目（用于面板逐条透明展示）。 */
data class NamedMultiplierEntry(
    val source: String,
    val label: String,
    val detail: String,
    val factor: Double,
)

/**
 * 统一战备总加成聚合快照（供配装编辑器、BOSS 房战前/战中、角色详情面板共用）：
 * 所有数值 100% 来源于 AffixRuleEngine / SelfConvergenceEngine / SanStateMachine / AolaDamageModel / DamagePipeline。
 */
data class EquipmentAggregateSnapshot(
    val activeSetIsSub: Boolean,
    val isLiveCombat: Boolean,
    // 1. 生存与六维总面板
    val baseHp: Int,
    val outfitHp: Int,
    val totalMaxHp: Int,
    val currentHp: Int?,
    val totalPatk: BigSci,
    val totalMatk: BigSci,
    val totalPdef: Double,
    val totalMdef: Double,
    val totalMitigationPct: Double,
    val flatBlock: Int,
    val evadePct: Double,
    val moveSpeedPct: Double,
    val lifestealPct: Double,
    val cooldownReducePct: Double,
    val statusImmune: Boolean,
    // 2. 暴击与核心伤害乘区
    val primaryWeaponName: String?,
    val primaryElementLabel: String,
    val critRatePct: Double,
    val critDmgPct: Double,
    val critRecalcActive: Boolean,
    val critRecalcSummary: String,
    val atkPctBuckets: Map<String, Double>,
    val combinedAtkPctMul: Double,
    val elemAddPct: Double,
    val achievementAllDmgPct: Double,
    val mulBuckets: Map<String, Double>,
    val combinedMulBucketsFactor: Double,
    val expMulFactor: BigSci,
    val finalMulFactor: BigSci,
    val variantResonanceMul: Double,
    val activeVariantGroups: List<String>,
    val crossWorldMul: BigSci,
    val convergenceBonusMul: BigSci,
    val activeWorldIds: Set<String>,
    val marriageMul: Double,
    val marriedCount: Int,
    val achievementIndMul: Double,
    val selfConvergenceActive: Boolean,
    val collapseFormActive: Boolean,
    val totalCombinedMultiplier: BigSci,
    val previewSingleHit: BigSci,
    val previewPhysicsLabel: String,
    // 3. 槽位、继承与机制明细
    val mainWeaponSummaries: List<WeaponSlotAggregate>,
    val subWeaponSummaries: List<WeaponSlotAggregate>,
    val mainOutfitName: String?,
    val subOutfitName: String?,
    val starSpiritName: String?,
    val activeBadgeNames: List<String>,
    val familiarName: String?,
    val yogSnapshots: List<YogConvergenceSnapshot>,
    val sanSnapshot: SanEvalSnapshot?,
    val activeResonances: List<String>,
    val activeMechanics: List<MechanicRegistry.MechanicMeta>,
    val warnings: List<String>,
)

/**
 * 统一战备属性聚合计算器：
 *
 * 聚合顺序（5 阶段严格对齐真实战斗管线）：
 * 1. 基础属性与跨界养成层：读取角色基础六维（AolaUnitStats / HUD 基础体力），计算跨世界体系倍率与时空收束独立乘区；
 * 2. 武器聚合与三阶段词条编译层：解析 6★/7★ 尤格实时继承快照，经 AffixRuleEngine 编译主/副武器 + 服装 + 星灵 + 无限徽章 + 使魔 + 同伴携行 + 权柄被动；
 * 3. SAN 状态机与攻防生存汇总层：应用 0-100 SAN 三段闪避/减伤/增伤、负乘总减伤%、固定格挡、闪避%、誓约全属性倍率；
 * 4. 暴击与独立乘区汇算层：汇总暴率/暴伤/阶梯超爆、攻击力%桶、元素/全伤加算池、异名独立桶、高次幂、最终乘区、同源共鸣与跨界乘区；
 * 5. 基准单发校验与机制清单层：调用 DamagePipeline.calculateHit(Lv.0 基准靶) 计算真实理论单发期望，并整理共鸣/继承/SAN/机制与冲突警告。
 */
object EquipmentStatAggregator {
    private val BENCHMARK_DUMMY =
        EnemyDef(
            id = "__stat_preview_dummy__",
            name = "零减伤基准靶",
            world = "ggz",
            isBoss = false,
            isDummy = true,
            maxHp = BigSci.parse("1e60"),
            atk = BigSci.ZERO,
            defaultPlaneMitLv = 0,
        )

    fun aggregate(
        catalog: GearCatalog,
        loadout: LoadoutState,
        baseCtx: BuildEvalContext = BuildEvalContext(),
        unitStats: AolaUnitStats? = null,
        achievementBonus: AchievementBonus = AchievementBonus.NONE,
        marriedCount: Int = 0,
        worldRules: List<AffixEntry> = emptyList(),
        activeWorldId: String? = null,
        enforceConvergenceGate: Boolean = false,
        overrideBaseHp: Int? = null,
        overrideCurrentHp: Int? = null,
        isLiveCombat: Boolean = false,
        config: DamageEngineConfig = DamageEngineConfig(),
        fallbackAbls: Map<String, Int> = emptyMap(),
        fallbackConvergedWorlds: Set<String> = emptySet(),
    ): EquipmentAggregateSnapshot {
        // ---------- Stage 1：基础属性与跨世界养成 / 时空收束 ----------
        val effectiveUnit =
            unitStats
                ?: if (
                    baseCtx.selfConvergence ||
                    (overrideBaseHp ?: 0) > 0 ||
                    fallbackAbls.isNotEmpty() ||
                    fallbackConvergedWorlds.isNotEmpty()
                ) {
                    AolaUnitStats(
                        name = "观测者",
                        originWorld = activeWorldId ?: "ggz",
                        maxHp = overrideBaseHp ?: 0,
                        patk = 0.0,
                        matk = 0.0,
                        pdef = 0.0,
                        mdef = 0.0,
                        divinityLv = (fallbackAbls["神性等级"] ?: 0).coerceIn(0, 5),
                        ablLevels = fallbackAbls,
                        selfConvergence = baseCtx.selfConvergence,
                        convergedWorlds = fallbackConvergedWorlds,
                    )
                } else {
                    null
                }
        val crossWorldProg =
            effectiveUnit?.let {
                AolaDamageModel.evaluateCrossWorldProgression(
                    unit = it,
                    catalog = catalog,
                    activeWorldId = activeWorldId,
                    enforceConvergenceGate = enforceConvergenceGate,
                )
            }
        val upgradedUnit = crossWorldProg?.upgradedStats ?: effectiveUnit
        val marriageMul = DamagePipeline.marriageMultiplier(marriedCount)

        // ---------- Stage 2：编译主/副套全部武器槽位 + 选定主核快照 ----------
        val mainCompiles = ArrayList<Pair<Int, CompiledBuildSnapshot>>()
        for (slotIdx in 0 until 3) {
            val ctx = baseCtx.copy(activeSetIsSub = false, activeWeaponSlot = slotIdx)
            AffixRuleEngine.compileForWeapon(catalog, loadout, ctx, worldRules)?.let { snap ->
                mainCompiles += slotIdx to snap
            }
        }
        val subCompiles = ArrayList<Pair<Int, CompiledBuildSnapshot>>()
        for (slotIdx in 0 until 3) {
            val ctx = baseCtx.copy(activeSetIsSub = true, activeWeaponSlot = slotIdx)
            AffixRuleEngine.compileForWeapon(catalog, loadout, ctx, worldRules)?.let { snap ->
                subCompiles += slotIdx to snap
            }
        }

        val activeCompiles = if (baseCtx.activeSetIsSub) subCompiles else mainCompiles
        val primaryPair =
            activeCompiles.firstOrNull { !it.second.weapon.isNonAttackSupport() }
                ?: activeCompiles.firstOrNull()
        val primaryBuild =
            primaryPair?.second
                ?: AffixRuleEngine.compilePassiveSummary(catalog, loadout, baseCtx, worldRules)
        val hasPrimaryWeapon = primaryPair != null

        // ---------- Stage 3：生存与六维最终面板 ----------
        val activeSet = if (baseCtx.activeSetIsSub) loadout.subSet else loadout.mainSet
        val activeOutfit: OutfitDef? = activeSet.outfitId?.let { GearCatalogLoader.resolveOutfit(catalog, it) }
        val outfitHpRaw = activeOutfit?.maxHp ?: 0
        val unitBaseHp =
            when {
                isLiveCombat -> 0
                unitStats != null -> upgradedUnit?.maxHp ?: 0
                else -> (overrideBaseHp ?: 0).coerceAtLeast(0)
            }
        val totalMaxHp =
            if (isLiveCombat && overrideBaseHp != null) {
                overrideBaseHp
            } else {
                val rawHp = (unitBaseHp + outfitHpRaw).coerceAtLeast(if (outfitHpRaw > 0) outfitHpRaw else unitBaseHp)
                (rawHp * marriageMul).toInt()
            }

        val basePatk = BigSci.of((upgradedUnit?.patk ?: 0.0) * marriageMul)
        val baseMatk = BigSci.of((upgradedUnit?.matk ?: 0.0) * marriageMul)
        val weaponAtkTotal =
            if (hasPrimaryWeapon) {
                primaryBuild.weapon.baseAtk + BigSci.of(primaryBuild.flatAtk)
            } else {
                BigSci.of(primaryBuild.flatAtk)
            }
        val isPrimaryPhys = primaryBuild.weapon.element.countsAsPhysical()
        val totalPatk = if (isPrimaryPhys) basePatk + weaponAtkTotal else basePatk
        val totalMatk = if (!isPrimaryPhys) baseMatk + weaponAtkTotal else baseMatk

        val totalMitigationPct = ((1.0 - primaryBuild.mitigationFactor) * 100.0).coerceIn(0.0, 99.0)
        val totalPdef = (upgradedUnit?.pdef ?: 0.0) * marriageMul + primaryBuild.flatBlock
        val totalMdef = (upgradedUnit?.mdef ?: 0.0) * marriageMul + primaryBuild.flatBlock

        // ---------- Stage 4：暴击与全部乘区汇算 ----------
        val effectiveCritRate = primaryBuild.critRatePct * marriageMul
        val effectiveCritDmg =
            (primaryBuild.critDmgPct + achievementBonus.critDmgPct).coerceAtLeast(100.0) * marriageMul
        // Stage 4：用 BigSci 折叠所有攻击力%桶与独立乘区桶，杜绝 Double 溢出成假 ∞
        val combinedAtkPctBig =
            if (config.atkPctMultiplicative) {
                primaryBuild.atkPctBuckets.values.fold(BigSci.ONE) { acc, pct -> acc.mulPercentDelta(pct) }
            } else {
                BigSci.ONE.mulPercentDelta(primaryBuild.atkPctBuckets.values.sum())
            }
        val combinedMulBucketsBig =
            primaryBuild.mulBuckets.values.fold(BigSci.ONE) { acc, pct -> acc.mulPercentDelta(pct) }
        val combinedAtkPctMul = combinedAtkPctBig.toDoubleSafe()
        val combinedMulBuckets = combinedMulBucketsBig.toDoubleSafe()
        val crossWorldMul = crossWorldProg?.totalIndependentMul ?: BigSci.ONE
        val convergenceBonusMul = crossWorldProg?.convergenceBonusMul ?: BigSci.ONE
        val progAtkFactor =
            crossWorldProg?.let { prog ->
                val pct = if (isPrimaryPhys) prog.patkPctSum else prog.matkPctSum
                BigSci.ONE.mulPercentDelta(pct.coerceAtLeast(0.0))
            } ?: BigSci.ONE
        val divLv = (upgradedUnit?.divinityLv ?: 0).coerceIn(0, 5)
        val divMul = if (divLv > 0) AolaDamageModel.computeDivinityMultiplier(divLv, 0, catalog.raceDivinityTable) else 1.0

        val totalCombinedMultiplier =
            combinedAtkPctBig *
                progAtkFactor *
                BigSci.ONE.mulPercentDelta(primaryBuild.elemAddPct + achievementBonus.allDmgPct) *
                combinedMulBucketsBig *
                primaryBuild.expMulFactor *
                primaryBuild.finalMulFactor *
                primaryBuild.variantResonanceMul *
                crossWorldMul *
                divMul *
                marriageMul *
                achievementBonus.independentMul

        val critRecalcConflict = primaryBuild.conflictsAndWarnings.any { it.contains("同类阶梯暴击冲突") }
        val critRecalcSummary =
            when {
                critRecalcConflict -> "冲突失效"
                primaryBuild.critRecalc != null ->
                    "已激活（衰减${formatClean(primaryBuild.critRecalc.decayPct)}%/保底${formatClean(primaryBuild.critRecalc.floorPct)}%）"
                else -> "未激活"
            }

        // ---------- Stage 5：基准单发期望 + 共鸣/继承/SAN/机制清单 ----------
        val previewHit =
            if (hasPrimaryWeapon && !primaryBuild.weapon.isNonAttackSupport()) {
                val previewDef =
                    EnemyDefenseSnapshot(
                        enemy = BENCHMARK_DUMMY,
                        currentHp = BENCHMARK_DUMMY.maxHp,
                        planeMitLv = 0,
                        statusManager = StatusManager(isBoss = false),
                        activeVulnBuckets = emptyMap(),
                        activeEnemyCritDmgVulnPct = 0.0,
                    )
                DamagePipeline.calculateHit(
                    build = primaryBuild,
                    defense = previewDef,
                    config = config,
                    deterministicCrit = true,
                    crossWorldProgression = crossWorldProg,
                    achievementBonus = achievementBonus,
                    marriedCount = marriedCount,
                    raceDivinityTable = catalog.raceDivinityTable,
                )
            } else {
                null
            }

        val mainSummaries = mainCompiles.map { (idx, b) -> toSlotAggregate(idx, isSubSet = false, b, marriageMul) }
        val subSummaries = subCompiles.map { (idx, b) -> toSlotAggregate(idx, isSubSet = true, b, marriageMul) }
        val yogSnapshots =
            (mainCompiles + subCompiles)
                .mapNotNull { it.second.yogConvergence }
                .distinctBy { "${it.rawWeapon.id}_${it.isSevenStar}_${it.allSourceWeaponNames}" }

        val starSpiritName = loadout.starSpiritId?.let { GearCatalogLoader.resolveBadge(catalog, it)?.name ?: it }
        val activeBadgeNames =
            loadout.activeBadgeIds.map { id -> GearCatalogLoader.resolveBadge(catalog, id)?.name ?: id }
        val familiarName = loadout.familiarId?.let { GearCatalogLoader.resolveFamiliar(catalog, it)?.name ?: it }

        val resonances = ArrayList<String>()
        if (starSpiritName != null) resonances += "星灵主轴：$starSpiritName"
        if (primaryBuild.activeVariantGroups.isNotEmpty()) {
            resonances += "同源收束（×${formatClean(primaryBuild.variantResonanceMul)}）：${primaryBuild.activeVariantGroups.joinToString("、")}"
        }
        if (baseCtx.selfConvergence) {
            val convCnt = effectiveUnit?.convergedWorlds?.size ?: 0
            resonances += "时空收束·自身收束（×${formatClean(convergenceBonusMul.toDoubleSafe())} · 已收束 $convCnt 世界 · 免异常/反射）"
        }
        if (baseCtx.collapseFormActive) {
            resonances += "观测者形态坍缩·巅峰态（独立全伤+150% / 暴伤+150% / 无视常规护盾）"
        }
        if (marriedCount > 0) {
            resonances += "誓约共振（$marriedCount 位配偶 · 全属性/伤害/暴率/暴伤 ×${formatClean(marriageMul)}）"
        }
        if (yogSnapshots.any { it.hasSilverKeyResonance }) {
            resonances += "门之匙共鸣：银之键强化尤格·索托斯（+1200固攻 / +800载弹 / +120%攻速 / 蓄层×2.2）"
        }
        if (primaryBuild.sanSnapshot != null && "ggz_4287" in loadout.activeBadgeIds) {
            resonances += "幻梦境空间共鸣：伦道夫·卡特常驻免疫全部常规异常"
        }

        val allMechIds = LinkedHashSet<String>()
        allMechIds.addAll(primaryBuild.activeMechanics.keys)
        mainCompiles.forEach { allMechIds.addAll(it.second.activeMechanics.keys) }
        subCompiles.forEach { allMechIds.addAll(it.second.activeMechanics.keys) }
        val mechanics = allMechIds.map { MechanicRegistry.describe(it) }

        val allWarnings = LinkedHashSet<String>()
        allWarnings.addAll(primaryBuild.conflictsAndWarnings)
        mainCompiles.forEach { allWarnings.addAll(it.second.conflictsAndWarnings) }

        val primaryElemLabel =
            if (!hasPrimaryWeapon) {
                "无主武器"
            } else if (primaryBuild.convergedElements.size > 1) {
                primaryBuild.convergedElements.joinToString("/") { it.cnName }
            } else {
                primaryBuild.weapon.element.cnName
            }

        return EquipmentAggregateSnapshot(
            activeSetIsSub = baseCtx.activeSetIsSub,
            isLiveCombat = isLiveCombat,
            baseHp = unitBaseHp,
            outfitHp = outfitHpRaw,
            totalMaxHp = totalMaxHp,
            currentHp = overrideCurrentHp,
            totalPatk = totalPatk,
            totalMatk = totalMatk,
            totalPdef = totalPdef,
            totalMdef = totalMdef,
            totalMitigationPct = totalMitigationPct,
            flatBlock = primaryBuild.flatBlock,
            evadePct = primaryBuild.evadePct,
            moveSpeedPct = primaryBuild.moveSpeedPct,
            lifestealPct = primaryBuild.lifestealPct,
            cooldownReducePct = primaryBuild.cooldownReducePct,
            statusImmune = primaryBuild.statusImmune,
            primaryWeaponName = if (hasPrimaryWeapon) primaryBuild.weapon.name else null,
            primaryElementLabel = primaryElemLabel,
            critRatePct = effectiveCritRate,
            critDmgPct = effectiveCritDmg,
            critRecalcActive = primaryBuild.critRecalc != null,
            critRecalcSummary = critRecalcSummary,
            atkPctBuckets = primaryBuild.atkPctBuckets,
            combinedAtkPctMul = combinedAtkPctMul,
            elemAddPct = primaryBuild.elemAddPct,
            achievementAllDmgPct = achievementBonus.allDmgPct,
            mulBuckets = primaryBuild.mulBuckets,
            combinedMulBucketsFactor = combinedMulBuckets,
            expMulFactor = primaryBuild.expMulFactor,
            finalMulFactor = primaryBuild.finalMulFactor,
            variantResonanceMul = primaryBuild.variantResonanceMul,
            activeVariantGroups = primaryBuild.activeVariantGroups,
            crossWorldMul = crossWorldMul,
            convergenceBonusMul = convergenceBonusMul,
            activeWorldIds = crossWorldProg?.activeWorldIds ?: emptySet(),
            marriageMul = marriageMul,
            marriedCount = marriedCount,
            achievementIndMul = achievementBonus.independentMul,
            selfConvergenceActive = baseCtx.selfConvergence,
            collapseFormActive = baseCtx.collapseFormActive,
            totalCombinedMultiplier = totalCombinedMultiplier,
            previewSingleHit = previewHit?.totalDamage ?: BigSci.ZERO,
            previewPhysicsLabel =
                previewHit?.let { ScaleBenchmarks.describe(it.totalDamage) }
                    ?: "装配输出武器后显示单发物理当量",
            mainWeaponSummaries = mainSummaries,
            subWeaponSummaries = subSummaries,
            mainOutfitName = loadout.mainSet.outfitId?.let { GearCatalogLoader.resolveOutfit(catalog, it)?.name ?: it },
            subOutfitName = loadout.subSet.outfitId?.let { GearCatalogLoader.resolveOutfit(catalog, it)?.name ?: it },
            starSpiritName = starSpiritName,
            activeBadgeNames = activeBadgeNames,
            familiarName = familiarName,
            yogSnapshots = yogSnapshots,
            sanSnapshot = primaryBuild.sanSnapshot,
            activeResonances = resonances,
            activeMechanics = mechanics,
            warnings = allWarnings.toList(),
        )
    }

    /** 计算单件服装在不进战时的实时防御摘要（兼容 SAN 初始 100 档位与无条件减伤/闪避词条）。 */
    fun outfitPreviewDefenseSummary(
        outfit: OutfitDef,
        sanValue: Double = SanStateMachine.DEFAULT_SAN,
    ): String {
        val sanCfg =
            outfit.affixes.firstNotNullOfOrNull { it.op as? AffixOp.SanState }
                ?: if ("san_check_gamble" in outfit.mechanicIds) AffixOp.SanState() else null
        var mitRemain = 1.0 - outfit.mitigationPct.coerceIn(0.0, 99.0) / 100.0
        var evade = 0.0
        outfit.affixes.forEach { entry ->
            if (entry.conditions.isEmpty()) {
                when (val op = entry.op) {
                    is AffixOp.MitigationNegMul -> mitRemain *= (1.0 - op.pct.coerceIn(0.0, 99.0) / 100.0)
                    is AffixOp.EvadeAdd -> evade = (evade + op.pct).coerceAtMost(95.0)
                    else -> Unit
                }
            }
        }
        if (sanCfg != null) {
            val eval = SanStateMachine.evaluate(sanValue, sanCfg)
            mitRemain *= (1.0 - eval.mitigationPct.coerceIn(0.0, 99.0) / 100.0)
            evade = (evade + eval.evadePct).coerceAtMost(95.0)
            val totalMit = ((1.0 - mitRemain) * 100.0).toInt()
            return "SAN${eval.san.toInt()} 减伤$totalMit%/闪避${evade.toInt()}%"
        }
        val totalMit = ((1.0 - mitRemain) * 100.0).toInt()
        return when {
            totalMit > 0 && evade > 0.0 -> "减伤 $totalMit% · 闪避 ${evade.toInt()}%"
            evade > 0.0 -> "闪避 ${evade.toInt()}%"
            outfit.flatBlock > 0 -> "减伤 $totalMit% · 格挡 ${outfit.flatBlock}"
            else -> "减伤 $totalMit%"
        }
    }

    private fun toSlotAggregate(
        slotIndex: Int,
        isSubSet: Boolean,
        build: CompiledBuildSnapshot,
        marriageMul: Double,
    ): WeaponSlotAggregate {
        val elemLabel =
            if (build.convergedElements.size > 1) {
                build.convergedElements.joinToString("/") { it.cnName }
            } else {
                build.weapon.element.cnName
            }
        return WeaponSlotAggregate(
            slotIndex = slotIndex,
            isSubSet = isSubSet,
            weaponId = build.weapon.id,
            weaponName = build.weapon.name,
            rarity = build.weapon.rarity,
            isSupport = build.weapon.isNonAttackSupport(),
            elementLabel = elemLabel,
            effectiveAtk = build.weapon.baseAtk + BigSci.of(build.flatAtk),
            fireRatePerSec = build.fireRatePerSec,
            effectiveAmmo = build.effectiveAmmo,
            infiniteAmmo = build.infiniteAmmo,
            effectiveHitCount = build.effectiveHitCount,
            critRatePct = build.critRatePct * marriageMul,
            critDmgPct = build.critDmgPct * marriageMul,
            yogConvergence = build.yogConvergence,
        )
    }

    private fun formatClean(v: Double): String {
        val longV = v.toLong()
        return if (v == longV.toDouble()) longV.toString() else String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    }
}

private const val SESSION_PERCENT_SCALE = 100.0
private const val SESSION_YOG_WAIT_STEP = 20.0
private const val SESSION_YOG_MAX_STACKS = 5

internal fun CombatSession.buildLiveEvalContext(slotIdx: Int = 0): BuildEvalContext {
    val yogStacks =
        yogWaitTicksByWeapon.mapValues { (_, ticks) ->
            (ticks / SESSION_YOG_WAIT_STEP).toInt().coerceIn(0, SESSION_YOG_MAX_STACKS)
        }
    return BuildEvalContext(
        activeSetIsSub = activeSetIsSub,
        activeWeaponSlot = slotIdx,
        isDualOutfitSnapshot = dualOutfitSnapshotTicks > 0,
        firstWeaponIdUsed = firstWeaponUsed,
        firstElementUsed = firstElementUsed,
        playerHpPct = playerHp * SESSION_PERCENT_SCALE / playerMaxHp.coerceAtLeast(1),
        targetStatusManager = enemyStatus,
        companionIds = companionIds,
        yogWaitStacksByWeaponId = yogStacks,
        silverKeyCritActive = silverKeyCritTicks > 0,
        selfConvergence = selfConvergence,
        collapseFormActive = collapseFormActive,
        sanValue = currentSan,
        lastSanMadnessMul = lastSanMadnessMul,
    )
}

internal fun CombatSession.compileActiveDefenseSnapshot(): CompiledBuildSnapshot {
    val activeSet = if (activeSetIsSub) loadout.subSet else loadout.mainSet
    val firstSlot = activeSet.weaponIds.indexOfFirst { !it.isNullOrBlank() }
    val slotBuild =
        if (firstSlot >= 0) {
            AffixRuleEngine.compileForWeapon(catalog, loadout, buildLiveEvalContext(firstSlot), worldRules)
        } else {
            null
        }
    return slotBuild ?: AffixRuleEngine.compilePassiveSummary(catalog, loadout, buildLiveEvalContext(0), worldRules)
}

/** 汇总当前战斗实时总加成快照（含活体 SAN / 尤格继承 / 坍缩态 / 跨界乘区 / 誓约 / 成就）。 */
fun CombatSession.aggregateLiveStats(): EquipmentAggregateSnapshot =
    EquipmentStatAggregator.aggregate(
        catalog = catalog,
        loadout = loadout,
        baseCtx = buildLiveEvalContext(0),
        unitStats = unitStats,
        achievementBonus = achievementBonus,
        marriedCount = marriedCount,
        worldRules = worldRules,
        activeWorldId = activeWorldId,
        enforceConvergenceGate = enforceConvergenceGate,
        overrideBaseHp = playerMaxHp,
        overrideCurrentHp = playerHp,
        isLiveCombat = true,
    )
