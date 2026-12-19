@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.*
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class AttackDamageKind {
    PHYSICAL, // 物攻 vs 目标物防
    MAGICAL, // 魔攻 vs 目标魔防
    HYBRID, // 双生形态：取 max(物攻, 魔攻) vs min(物防, 魔防)
}

/** 六维完全拆分的跨世界通用角色战斗面板（任何世界角色均可跨界修习多世界升级体系） */
data class AolaUnitStats(
    val name: String,
    val originWorld: String = "aola",
    val level: Int = 120,
    val power: Int = 15000,
    val maxHp: Int = 2800,
    val patk: Double = 1000.0,
    val matk: Double = 1000.0,
    val pdef: Double = 1000.0,
    val mdef: Double = 1000.0,
    val speedStat: Double = 1200.0,
    val pierce: Double = 160.0,
    val resist: Double = 120.0,
    val races: Set<String> = emptySet(),
    val divinityLv: Int = 0,
    val typeAdaptPct: Double = 100.0,
    val hasShield: Boolean = false,
    /** 已解锁的满额主修世界体系槽位数（默认 1 个，通过终局升阶可扩展至 2~3 个） */
    val coreSystemSlots: Int = 1,
    /** 该角色在各作品世界已修习的养成阶位 */
    val ablLevels: Map<String, Int> = emptyMap(),
    /** 【时空收束·自身收束】权能觉醒标记 */
    val selfConvergence: Boolean = false,
    /** 已完成时空收束的作品世界 ID 集合（其修炼加成跨世界全额通用） */
    val convergedWorlds: Set<String> = emptySet(),
    /** 同位体映射组 ID（同台出战触发【同源收束】几何级数共鸣） */
    val variantGroupId: String = "",
    /** 观测者形态坍缩当前形态索引（0=常态，1=巅峰坍缩形态） */
    val activeFormIndex: Int = 0,
)

/** 跨世界多体系防爆炸汇算结果（主修全额 + 辅修渐进次幂收敛） */
data class CrossWorldProgressionResult(
    val upgradedStats: AolaUnitStats,
    val rawWorldMultipliers: Map<String, Double>,
    val effectiveWorldMultipliers: Map<String, Double>,
    val totalIndependentMul: BigSci,
    /** 已生效的时空收束独立终极乘区（无限同位体质量叠加） */
    val convergenceBonusMul: BigSci = BigSci.ONE,
    /** 当前战斗环境中成功跨界生效的世界体系 ID 集合 */
    val activeWorldIds: Set<String> = effectiveWorldMultipliers.keys,
    val hpPctSum: Double = 0.0,
    val patkPctSum: Double = 0.0,
    val matkPctSum: Double = 0.0,
    val pdefPctSum: Double = 0.0,
    val mdefPctSum: Double = 0.0,
    val spdPctSum: Double = 0.0,
)

data class AolaHitOutput(
    val normalDamage: BigSci,
    val trueDamage: BigSci,
    val totalDamage: BigSci,
    val raceMultiplier: Double,
    val divinityMultiplier: Double,
    val crossWorldSystemMul: BigSci,
    val physicsLabel: String,
)

/** 终局真无限 ∞ vs ∞ 规则命核削减结果（彻底避免叠阿列夫盒子） */
data class InfinityCoreHitResult(
    val coresBroken: Int,
    val remainingCores: Int,
    val defeated: Boolean,
    val detail: String,
)

/**
 * 拆六维种族值伤害公式 + 突破阶段公式 + 跨世界主辅防爆炸体系 + 多元升阶与真无限 ∞ 命核引擎
 */
object AolaDamageModel {
    private val FALLBACK_RACE_MUL =
        mapOf(
            "创世母神" to 1.80,
            "龙族" to 1.45,
            "魔族混沌族" to 1.42,
            "神族" to 1.40,
            "星灵星辰族" to 1.35,
            "天使圣灵族" to 1.30,
            "机械数据族" to 1.28,
            "妖精精灵族" to 1.25,
            "灵兽狐仙族" to 1.22,
        )
    private val FALLBACK_DIV_MUL = doubleArrayOf(1.00, 1.35, 1.85, 2.60, 4.00, 6.50)
    private val FALLBACK_DIV_TRUE = doubleArrayOf(0.0, 0.0, 5.0, 10.0, 18.0, 25.0)
    private val FALLBACK_DIV_PEN = doubleArrayOf(0.0, 10.0, 20.0, 35.0, 50.0, 70.0)

    fun normalizeWorldId(raw: String?): String =
        when (val key = raw?.trim()?.lowercase().orEmpty()) {
            "dal" -> "date_a_live"
            "bs" -> "black_souls"
            "gi" -> "genshin"
            "dr" -> "dragon_raja"
            else -> key
        }

    fun applyGrowthItem(
        unit: AolaUnitStats,
        item: GrowthItemDef,
        count: Int = 1,
    ): AolaUnitStats {
        val n = count.coerceAtLeast(1)
        val levelAdd = if (item.targetAbl == "亚比等级") item.deltaLevel * n else 0
        val nextAbls = unit.ablLevels.toMutableMap()
        if (item.targetAbl.isNotEmpty() && item.targetAbl != "亚比等级") {
            nextAbls[item.targetAbl] = (nextAbls[item.targetAbl] ?: 0) + item.deltaLevel * n
        }
        return unit.copy(
            level = (unit.level + levelAdd).coerceAtMost(120),
            power = unit.power + item.powerGain * n,
            maxHp = unit.maxHp + item.hpGain * n,
            patk = unit.patk + item.patkGain * n,
            matk = unit.matk + item.matkGain * n,
            pdef = unit.pdef + item.pdefGain * n,
            mdef = unit.mdef + item.mdefGain * n,
            speedStat = unit.speedStat + item.spdGain * n,
            ablLevels = nextAbls,
        )
    }

    fun applyBreakthrough(
        unit: AolaUnitStats,
        stage: Int,
        catalog: GearCatalog? = null,
        worldId: String = "aola",
    ): AolaUnitStats {
        val clamped = stage.coerceIn(0, 3)
        if (clamped == 0) return unit
        val tier =
            catalog?.progressionOfWorld(worldId)
                ?.filter { it.trackAbl == "突破阶段" && it.stage <= clamped }
                ?.maxByOrNull { it.stage }
                ?: fallbackBreakthroughTier(clamped)
        val nextAbls = unit.ablLevels.toMutableMap().apply { put("突破阶段", clamped) }
        return unit.copy(
            power = unit.power + tier.powerBonus,
            maxHp = (unit.maxHp * (1.0 + tier.hpPct / 100.0)).roundToInt(),
            patk = unit.patk * (1.0 + tier.patkPct / 100.0),
            matk = unit.matk * (1.0 + tier.matkPct / 100.0),
            pdef = unit.pdef * (1.0 + tier.pdefPct / 100.0),
            mdef = unit.mdef * (1.0 + tier.mdefPct / 100.0),
            speedStat = unit.speedStat * (1.0 + tier.spdPct / 100.0),
            ablLevels = nextAbls,
        )
    }

    /**
     * 诸天跨世界多体系独立乘算汇算器（纯 BigSci 零溢出）：
     * 1) 每个作品世界内部各养成线汇总为本世界体系倍率 M_w = 1 + Σ(sysDmgMulPct) / 100；
     * 2) 9 个作品世界之间严格独立乘算（等价 log10 空间无损加算），不再对辅修世界做幂次折损；
     * 3) 最终由 BigSci.ascendToScale() 在 10^69 以上做 1/5 多元曲率阻尼并在 raw >= 10^414 封顶真无限 ∞。
     */
    fun evaluateCrossWorldProgression(
        unit: AolaUnitStats,
        catalog: GearCatalog,
        coreSlots: Int = unit.coreSystemSlots,
        activeWorldId: String? = null,
        enforceConvergenceGate: Boolean = false,
    ): CrossWorldProgressionResult {
        var hpPctSum = 0.0
        var patkPctSum = 0.0
        var matkPctSum = 0.0
        var pdefPctSum = 0.0
        var mdefPctSum = 0.0
        var spdPctSum = 0.0
        var powerSum = 0
        val rawWorldMuls = LinkedHashMap<String, Double>()
        val rawWorldBigMuls = LinkedHashMap<String, BigSci>()
        val eligibleWorldIds = LinkedHashSet<String>()

        val normActive = activeWorldId?.let { normalizeWorldId(it) }?.ifEmpty { null }
        val normOrigin = normalizeWorldId(unit.originWorld)
        val normConverged = unit.convergedWorlds.map { normalizeWorldId(it) }.filter { it.isNotEmpty() }.toSet()

        for ((rawWorldId, tiers) in catalog.progressionByWorld) {
            val worldId = normalizeWorldId(rawWorldId)
            val isNativeOrCurrent =
                normActive == null || worldId == normActive || worldId == normOrigin
            val isConverged = worldId in normConverged
            val crossWorldAllowed = !enforceConvergenceGate || isNativeOrCurrent || isConverged
            val byTrack = tiers.groupBy { it.trackAbl }
            var worldSysPct = BigSci.ZERO
            for ((track, rows) in byTrack) {
                val curLv = unit.ablLevels[track] ?: 0
                if (curLv <= 0) continue
                val activeTier = rows.filter { it.stage <= curLv }.maxByOrNull { it.stage } ?: continue
                if (crossWorldAllowed) {
                    powerSum += activeTier.powerBonus
                    hpPctSum += activeTier.hpPct
                    patkPctSum += activeTier.patkPct
                    matkPctSum += activeTier.matkPct
                    pdefPctSum += activeTier.pdefPct
                    mdefPctSum += activeTier.mdefPct
                    spdPctSum += activeTier.spdPct
                }
                if (activeTier.sysDmgMulPct > 0.0) {
                    worldSysPct += BigSci.of(activeTier.sysDmgMulPct)
                }
            }
            if (worldSysPct.isPositive) {
                val worldMul = BigSci.ONE + (worldSysPct / 100.0)
                rawWorldBigMuls[worldId] = worldMul
                rawWorldMuls[worldId] = worldMul.toDoubleSafe()
                if (crossWorldAllowed) {
                    eligibleWorldIds += worldId
                }
            }
        }

        // 已解锁跨界体系严格独立乘算；未收束且开启门控的异界体系不跨界生效
        val sorted = rawWorldBigMuls.entries.sortedByDescending { it.value }
        val effMuls = LinkedHashMap<String, Double>()
        var totalMul = BigSci.ONE
        val unusedSlots = coreSlots.coerceAtLeast(1)

        for ((worldId, rawBig) in sorted) {
            if (unusedSlots > 0 && worldId in eligibleWorldIds) {
                effMuls[worldId] = rawBig.toDoubleSafe()
                totalMul *= rawBig
            }
        }

        // 时空收束·无限同位体质量叠加（独立终极乘区）
        var convergenceBonus = BigSci.ONE
        if (unit.selfConvergence) {
            convergenceBonus *= 1.25
        }
        val convergedCount = unit.convergedWorlds.size
        if (convergedCount > 0) {
            convergenceBonus *= BigSci.of(1.35).pow(convergedCount.toDouble())
        }
        totalMul *= convergenceBonus

        val upgraded =
            unit.copy(
                power = unit.power + powerSum,
                maxHp = (unit.maxHp * (1.0 + hpPctSum / 100.0)).roundToInt(),
                patk = unit.patk * (1.0 + patkPctSum / 100.0),
                matk = unit.matk * (1.0 + matkPctSum / 100.0),
                pdef = unit.pdef * (1.0 + pdefPctSum / 100.0),
                mdef = unit.mdef * (1.0 + mdefPctSum / 100.0),
                speedStat = unit.speedStat * (1.0 + spdPctSum / 100.0),
            )
        return CrossWorldProgressionResult(
            upgradedStats = upgraded,
            rawWorldMultipliers = rawWorldMuls,
            effectiveWorldMultipliers = effMuls,
            totalIndependentMul = totalMul,
            convergenceBonusMul = convergenceBonus,
            activeWorldIds = eligibleWorldIds,
            hpPctSum = hpPctSum,
            patkPctSum = patkPctSum,
            matkPctSum = matkPctSum,
            pdefPctSum = pdefPctSum,
            mdefPctSum = mdefPctSum,
            spdPctSum = spdPctSum,
        )
    }

    /**
     * 终局「真无限 ∞ vs ∞」法则命核削减引擎：
     * - 必须由真无限 (∞) 攻击触发；有限攻击对 ∞ 护壳仅造成 0 命核削减（除非特定破格技）
     * - 削减量由「有效命中段数 × 破盾完整度 × 跨界共鸣系数」决定，保证终局仍具配装策略深度
     */
    fun resolveInfinityCoreDamage(
        attackDamage: BigSci,
        currentCores: Int,
        hitCount: Int,
        shieldBroken: Boolean,
        synergyCount: Int = 0,
    ): InfinityCoreHitResult {
        if (currentCores <= 0) {
            return InfinityCoreHitResult(0, 0, true, "目标法则命核已归零")
        }
        if (!attackDamage.isInfinite) {
            return InfinityCoreHitResult(0, currentCores, false, "非真无限输出，无法击穿终焉 ∞ 护壳")
        }
        val shieldFactor = if (shieldBroken) 1.0 else 0.25
        val synergyFactor = 1.0 + 0.35 * synergyCount.coerceIn(0, 6)
        val broken = max(1, (hitCount.coerceIn(1, 20) * shieldFactor * synergyFactor).roundToInt())
        val remain = (currentCores - broken).coerceAtLeast(0)
        return InfinityCoreHitResult(
            coresBroken = broken,
            remainingCores = remain,
            defeated = remain == 0,
            detail = "真无限(∞)贯通削减法则命核 -$broken（剩余 $remain 格）",
        )
    }

    fun computeRaceMultiplier(
        attacker: AolaUnitStats,
        defender: AolaUnitStats,
        table: RaceDivinityTable? = null,
        targetAbnormalCount: Int = 0,
    ): Double {
        val muls = attacker.races.mapNotNull { key -> table?.raceRuleOf(key)?.dmgMul ?: FALLBACK_RACE_MUL[key] }.sortedDescending()
        if (muls.isEmpty()) return 1.0
        var total = muls.first()
        for (i in 1 until muls.size) total *= (1.0 + (muls[i] - 1.0) * 0.30)
        if ("神族" in attacker.races && "魔族混沌族" in defender.races) total *= 1.25
        if ("天使圣灵族" in attacker.races && attacker.hasShield) total *= 1.25
        if ("妖精精灵族" in attacker.races && targetAbnormalCount > 0) total *= (1.0 + 0.12 * targetAbnormalCount.coerceAtMost(10))
        return total
    }

    fun computeDivinityMultiplier(
        atkDivLv: Int,
        defDivLv: Int,
        table: RaceDivinityTable? = null,
    ): Double {
        val a = atkDivLv.coerceIn(0, 5)
        val d = defDivLv.coerceIn(0, 5)
        var mul = table?.divinityRuleOf(a)?.dmgMul ?: FALLBACK_DIV_MUL[a]
        if (a - d >= 2) mul *= if (a >= 5) 2.0 else 1.5
        return mul
    }

    fun calculateAolaHit(
        attacker: AolaUnitStats,
        defender: AolaUnitStats,
        skillPower: Double,
        attackKind: AttackDamageKind = if (attacker.patk >= attacker.matk) AttackDamageKind.PHYSICAL else AttackDamageKind.MAGICAL,
        catalog: GearCatalog? = null,
        table: RaceDivinityTable? = catalog?.raceDivinityTable,
        atkStageMul: Double = 1.0,
        defStageMul: Double = 1.0,
        typeEffectiveness: Double = 1.0,
        isCrit: Boolean = false,
        critDmgPct: Double = 150.0,
        extraFinalMul: BigSci = BigSci.ONE,
        targetAbnormalCount: Int = 0,
        crossWorldMul: BigSci? = null,
        achievementBonus: AchievementBonus = AchievementBonus.NONE,
        applyAscensionCap: Boolean = true,
    ): AolaHitOutput {
        val prog = catalog?.let { evaluateCrossWorldProgression(attacker, it) }
        val effUnit = prog?.upgradedStats ?: attacker
        val sysMul = crossWorldMul ?: (prog?.totalIndependentMul ?: BigSci.ONE)

        val aDiv = effUnit.divinityLv.coerceIn(0, 5)
        val divPenPct = table?.divinityRuleOf(aDiv)?.penPct ?: FALLBACK_DIV_PEN[aDiv]
        val divTruePct = table?.divinityRuleOf(aDiv)?.trueConvertPct ?: FALLBACK_DIV_TRUE[aDiv]

        val rawAtk =
            when (attackKind) {
                AttackDamageKind.PHYSICAL -> effUnit.patk
                AttackDamageKind.MAGICAL -> effUnit.matk
                AttackDamageKind.HYBRID -> max(effUnit.patk, effUnit.matk)
            }
        val rawDef =
            when (attackKind) {
                AttackDamageKind.PHYSICAL -> defender.pdef
                AttackDamageKind.MAGICAL -> defender.mdef
                AttackDamageKind.HYBRID -> min(defender.pdef, defender.mdef)
            }

        val effAtk = max(1.0, rawAtk * atkStageMul)
        val penBypass = 1.0 - (divPenPct / 100.0) * 0.5
        val effDef = max(100.0, rawDef * defStageMul * penBypass)

        val pierceFactor = (1.0 + (effUnit.pierce - defender.resist) / 400.0).coerceIn(0.35, 2.2)
        val ratioFactor = ((effAtk / effDef) * pierceFactor).coerceIn(0.15, 4.5)
        val adaptFactor =
            if (typeEffectiveness > 1.0 && effUnit.typeAdaptPct > 100.0) {
                effUnit.typeAdaptPct.coerceIn(70.0, 150.0) / 100.0
            } else {
                1.0
            }

        val raceMul = computeRaceMultiplier(effUnit, defender, table, targetAbnormalCount)
        val divMul = computeDivinityMultiplier(effUnit.divinityLv, defender.divinityLv, table)
        val critMul =
            if (isCrit) {
                val raceCdBonus = if ("魔族混沌族" in effUnit.races) 40.0 else 0.0
                (critDmgPct + raceCdBonus + achievementBonus.critDmgPct).coerceAtLeast(100.0) / 100.0
            } else {
                1.0
            }

        var rawUncapped =
            BigSci.of((effAtk * skillPower / 100.0) * ratioFactor * typeEffectiveness * adaptFactor) *
                raceMul * divMul * critMul
        if (achievementBonus.allDmgPct != 0.0) {
            rawUncapped = rawUncapped.mulPercentDelta(achievementBonus.allDmgPct)
        }
        if (achievementBonus.indMulPct != 0.0) {
            rawUncapped *= achievementBonus.independentMul
        }
        rawUncapped *= sysMul
        rawUncapped *= extraFinalMul
        val raw = if (applyAscensionCap) rawUncapped.ascendToScale() else rawUncapped

        val trueRatio = divTruePct / 100.0
        val truePart = if (raw.isInfinite) BigSci.INFINITY else raw * trueRatio
        val normalPart = if (raw.isInfinite) BigSci.INFINITY else raw * (1.0 - trueRatio)
        val total = if (raw.isInfinite) BigSci.INFINITY else (normalPart + truePart)

        return AolaHitOutput(
            normalDamage = normalPart,
            trueDamage = truePart,
            totalDamage = total,
            raceMultiplier = raceMul,
            divinityMultiplier = divMul,
            crossWorldSystemMul = sysMul,
            physicsLabel = ScaleBenchmarks.describe(total),
        )
    }

    private fun fallbackBreakthroughTier(stage: Int): ProgressionTierDef =
        when (stage) {
            1 -> ProgressionTierDef("aola", "奥拉星养成体系", "突破阶段", 1, 300, 8.0, 8.0, 8.0, 6.0, 6.0, 5.0, 15.0)
            2 -> ProgressionTierDef("aola", "奥拉星养成体系", "突破阶段", 2, 650, 18.0, 18.0, 18.0, 14.0, 14.0, 10.0, 35.0)
            else -> ProgressionTierDef("aola", "奥拉星养成体系", "突破阶段", 3, 1100, 32.0, 32.0, 32.0, 24.0, 24.0, 18.0, 65.0)
        }
}
