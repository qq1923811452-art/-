@file:Suppress(
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.*
import kotlin.math.max
import kotlin.math.pow
import kotlin.random.Random

data class DamageEngineConfig(
    /** true = 基准线性衰减 (C0 - C0*decay*m)；false = 前次等比衰减 (C0*(1-decay)^m) */
    val critLinearDecay: Boolean = true,
    /** true = 日服Wiki口径攻击力%独立乘算；false = 同池加算 */
    val atkPctMultiplicative: Boolean = true,
    /** 实战攻速帧限（单秒最大命中次数，0 = 不限制） */
    val fpsHitRateCap: Double = 60.0,
)

data class EnemyDefenseSnapshot(
    val enemy: EnemyDef,
    val currentHp: BigSci,
    val planeMitLv: Int,
    val statusManager: StatusManager,
    val activeVulnBuckets: Map<String, Double>,
    val activeEnemyCritDmgVulnPct: Double,
    val nightmareAdaptedElement: ElementType? = null,
    val highFreqHitsInWindow: Int = 0,
    val reflectActive: Boolean = false,
    val toughShellActive: Boolean = false,
)

data class AchievementBonus(
    /** 成就全伤加算 %（并入属性/全伤加算池） */
    val allDmgPct: Double = 0.0,
    /** 成就暴击伤害加算 %（并入最终暴伤） */
    val critDmgPct: Double = 0.0,
    /** 成就独立乘区 %（按 1.0 + indMulPct / 100.0 独立乘算） */
    val indMulPct: Double = 0.0,
) {
    val independentMul: Double
        get() = (1.0 + indMulPct / 100.0).coerceAtLeast(0.0)

    val isEmpty: Boolean
        get() = allDmgPct == 0.0 && critDmgPct == 0.0 && indMulPct == 0.0

    companion object {
        val NONE = AchievementBonus()
    }
}

data class HitResult(
    val finalDamage: BigSci,
    val trueDamageBypass: BigSci,
    val percentHpBypass: BigSci,
    val totalDamage: BigSci,
    val critTiers: Int,
    val element: ElementType,
    val form: DamageForm,
    val executed: Boolean = false,
    val blockedBy: String? = null,
    val physicsLabel: String = "",
)

/**
 * 崩坏学园2 + 诸天万界全链路伤害管线（纯 BigSci，零溢出）
 */
object DamagePipeline {
    private const val MARRIAGE_BONUS_PER_SPOUSE = 0.10

    /**
     * 结婚系统统一乘区函数（对应 ERB 侧 GGZ_MARRIAGE_MUL()）：
     * 每名配偶线性叠加 +10%，供全属性、伤害乘区、暴击率与暴击伤害乘算统一调用。
     */
    fun marriageMultiplier(marriedCount: Int): Double = 1.0 + MARRIAGE_BONUS_PER_SPOUSE * marriedCount.coerceAtLeast(0)

    fun calculateHit(
        build: CompiledBuildSnapshot,
        defense: EnemyDefenseSnapshot,
        config: DamageEngineConfig = DamageEngineConfig(),
        skillPctOverride: Double? = null,
        elementOverride: ElementType? = null,
        formOverride: DamageForm? = null,
        ignoreShield: Boolean = false,
        extraStageMul: Double = 1.0,
        deterministicCrit: Boolean = false,
        rng: Random = Random.Default,
        crossWorldProgression: CrossWorldProgressionResult? = null,
        crossWorldMul: BigSci = crossWorldProgression?.totalIndependentMul ?: BigSci.ONE,
        achievementBonus: AchievementBonus = AchievementBonus.NONE,
        applyAscensionCap: Boolean = true,
        marriedCount: Int = 0,
        raceDivinityTable: RaceDivinityTable? = null,
    ): HitResult {
        val elem = elementOverride ?: build.weapon.element
        val elemPool =
            if (elementOverride != null) {
                setOf(elementOverride)
            } else if (build.convergedElements.isNotEmpty()) {
                build.convergedElements
            } else {
                setOf(elem)
            }
        val form = formOverride ?: build.weapon.damageForm
        val skillPct = skillPctOverride ?: build.weapon.skillPct
        val elites = defense.enemy.eliteSkills

        // 强韧外壳直接免疫常规伤害与异常
        if (defense.toughShellActive && form != DamageForm.TRUE_DMG && form != DamageForm.PERCENT_HP) {
            return HitResult(BigSci.ZERO, BigSci.ZERO, BigSci.ZERO, BigSci.ZERO, 0, elem, form, blockedBy = "强韧外壳")
        }

        // 1. 固定攻击基数 -> 技能倍率 -> 攻击力乘区（并接入修炼体系 patkPct / matkPct 加成）
        var dmg = (build.weapon.baseAtk + BigSci.of(build.flatAtk)).mulPercent(skillPct)
        if (config.atkPctMultiplicative) {
            build.atkPctBuckets.values.forEach { pct -> dmg = dmg.mulPercentDelta(pct) }
        } else {
            dmg = dmg.mulPercentDelta(build.atkPctBuckets.values.sum())
        }
        crossWorldProgression?.let { prog ->
            val hasPhys = elemPool.any { it.countsAsPhysical() }
            val hasElem = elemPool.any { !it.countsAsPhysical() }
            val progAtkPct =
                when {
                    hasPhys && hasElem -> max(prog.patkPctSum, prog.matkPctSum)
                    hasPhys -> prog.patkPctSum
                    else -> prog.matkPctSum
                }
            if (progAtkPct > 0.0) {
                dmg = dmg.mulPercentDelta(progAtkPct)
            }
        }

        // 2. 属性/元素单一加算池（并入成就全伤加算 %）
        dmg = dmg.mulPercentDelta(build.elemAddPct + achievementBonus.allDmgPct)

        // 3. 异名独立乘区桶 + 高次幂累乘 + 阶段倍率 + 成就独立乘区 + 结婚统一乘区 + 同源收束几何级数共鸣
        val marriageMul = marriageMultiplier(marriedCount)
        build.mulBuckets.values.forEach { pct -> dmg = dmg.mulPercentDelta(pct) }
        dmg *= build.expMulFactor
        dmg *= extraStageMul
        if (achievementBonus.indMulPct != 0.0) {
            dmg *= achievementBonus.independentMul
        }
        if (marriedCount > 0) {
            dmg *= marriageMul
        }
        if (build.variantResonanceMul > 1.0) {
            dmg *= build.variantResonanceMul
        }

        // 4. 暴击与阶梯暴击再计算（默认基准线性衰减，官方保底 200%，并入成就暴伤加算 % 与结婚暴率/暴伤乘算）
        val baseCritDmgPct =
            if (achievementBonus.critDmgPct != 0.0) {
                (build.critDmgPct + achievementBonus.critDmgPct).coerceAtLeast(100.0)
            } else {
                build.critDmgPct
            }
        val effectiveCritRatePct =
            if (marriedCount > 0) {
                build.critRatePct * marriageMul
            } else {
                build.critRatePct
            }
        val effectiveCritDmgPct =
            if (marriedCount > 0) {
                baseCritDmgPct * marriageMul
            } else {
                baseCritDmgPct
            }
        val (critTiers, critFactor) =
            computeCritMultiplier(
                critRatePct = effectiveCritRatePct,
                critDmgPct = effectiveCritDmgPct,
                recalc = build.critRecalc,
                linearDecay = config.critLinearDecay,
                deterministic = deterministicCrit,
                rng = rng,
            )
        dmg *= critFactor

        // 5. 敌方易伤独立乘区 + 敌方暴伤易伤（如极乐之星）+ 最终乘区（FINAL_MUL 终极累乘徽章 × 跨界9世界独立乘区）
        defense.activeVulnBuckets.values.forEach { pct -> dmg = dmg.mulPercentDelta(pct) }
        if (critTiers > 0 && defense.activeEnemyCritDmgVulnPct > 0.0) {
            dmg = dmg.mulPercentDelta(defense.activeEnemyCritDmgVulnPct)
        }
        dmg *= build.finalMulFactor
        dmg *= crossWorldMul

        // 5.5 神性等级乘区 + 附加间伤(ExtraProcDmg) + 神性真伤转化（免护盾与位面减伤）
        val atkDivLv = (crossWorldProgression?.upgradedStats?.divinityLv ?: 0).coerceIn(0, 5)
        if (atkDivLv > 0) {
            dmg *= AolaDamageModel.computeDivinityMultiplier(atkDivLv, 0, raceDivinityTable)
        }

        var extraProcTrue = BigSci.ZERO
        var extraProcNormal = BigSci.ZERO
        if (build.extraProcs.isNotEmpty() && dmg.isPositive) {
            val baseSkill = skillPct.coerceAtLeast(1.0)
            for (proc in build.extraProcs) {
                val procVal = dmg * (proc.atkPct / baseSkill) * proc.hits.coerceAtLeast(1).toDouble()
                if (proc.form == DamageForm.TRUE_DMG) {
                    extraProcTrue += procVal
                } else {
                    extraProcNormal += procVal
                }
            }
            dmg += extraProcNormal
        }

        var divinityTrueBypass = BigSci.ZERO
        if (atkDivLv > 0 && dmg.isPositive && form != DamageForm.TRUE_DMG && form != DamageForm.PERCENT_HP) {
            val divTruePct =
                raceDivinityTable?.divinityRuleOf(atkDivLv)?.trueConvertPct
                    ?: when (atkDivLv) {
                        2 -> 5.0
                        3 -> 10.0
                        4 -> 18.0
                        5 -> 25.0
                        else -> 0.0
                    }
            if (divTruePct > 0.0) {
                val ratio = (divTruePct / 100.0).coerceIn(0.0, 1.0)
                divinityTrueBypass = dmg * ratio
                dmg *= (1.0 - ratio)
            }
        }

        // 6. 敌方常规防线、精英技能盾与位面减伤（真伤/比例伤旁路跳过）
        var blockedBy: String? = null
        if (form != DamageForm.TRUE_DMG && form != DamageForm.PERCENT_HP) {
            // 和谐 / 混沌力场（支持 7★ 尤格多属性聚合池）
            if (EliteSkill.HARMONY_FIELD in elites && elemPool.none { it.countsAsPhysical() }) {
                dmg = BigSci.ZERO
                blockedBy = "和谐力场(仅物理)"
            } else if (EliteSkill.CHAOS_FIELD in elites && elemPool.all { it.countsAsPhysical() }) {
                dmg = BigSci.ZERO
                blockedBy = "混沌力场(免物理)"
            }

            // 五属性盾（除非无视护盾，如阿卡夏花繁/万象圣堂/穿透能量球）
            if (!ignoreShield && !dmg.isZero) {
                val shieldFactor = elemPool.maxOf { evaluateElementShield(elites, it) }
                if (shieldFactor <= 0.0) {
                    dmg = BigSci.ZERO
                    blockedBy = "属性盾克制"
                } else {
                    dmg *= shieldFactor
                }
            }

            // 暗黑力场（需要目标持有至少 1 种常规异常，虚拟光环也可激活！）
            if (EliteSkill.DARK_FIELD in elites && defense.statusManager.distinctAbnormalCount() <= 0) {
                dmg *= 0.05
            }

            // 梦魇之记忆（适应同属性后减伤 90%；适配 7★ 尤格多属性）
            if (EliteSkill.NIGHTMARE_MEMORY in elites &&
                defense.nightmareAdaptedElement != null &&
                elemPool.all { it == defense.nightmareAdaptedElement }
            ) {
                dmg *= 0.1
            }

            // 高频结界（连续受击递增衰减）
            if (EliteSkill.HIGH_FREQ_BARRIER in elites && defense.highFreqHitsInWindow > 0) {
                dmg *= 0.85.pow(defense.highFreqHitsInWindow.coerceAtMost(30).toDouble())
            }

            // 定力（被挂减速触发高额减伤）
            if (EliteSkill.STEADY_WILL in elites && defense.statusManager.hasStatus(StatusType.SLOW)) {
                dmg *= 0.1
            }

            // 位面减伤：10^(-0.7 * lv)（Lv.10 = 10^-7）
            if (defense.planeMitLv > 0) {
                dmg *= BigSci.pow10(-0.7 * defense.planeMitLv)
            }

            // 结晶 / 铁壁单次伤害硬上限
            if (EliteSkill.CRYSTAL in elites && dmg > BigSci.ONE) {
                dmg = BigSci.ONE
            } else if (EliteSkill.IRON_WALL in elites && defense.enemy.ironWallCap.isPositive && dmg > defense.enemy.ironWallCap) {
                dmg = defense.enemy.ironWallCap
            }
        }

        // 7. 真伤与比例扣血旁路通道（合并神性真伤转化 + 附加真伤 + 额外固定真伤）
        var trueBypass = divinityTrueBypass + extraProcTrue
        val statusCount = defense.statusManager.distinctAbnormalCount()
        for (td in build.extraTrueDmgs) {
            val v = if (td.perTargetStatus) td.flatValue * statusCount.coerceAtMost(td.maxStatusCount) else td.flatValue
            trueBypass += BigSci.of(v)
        }
        var pctBypass = BigSci.ZERO
        for (ph in build.extraPercentHps) {
            val baseHp = if (ph.ofMaxHp) defense.enemy.maxHp else defense.currentHp
            pctBypass += baseHp.mulPercent(ph.pct)
        }

        // 8. 斩杀判定（可绕过铁壁/结晶/根性）
        var executed = false
        for (ex in build.executes) {
            if (ex.normalAndEliteOnly && defense.enemy.isBoss) continue
            val hpRatio = if (defense.enemy.maxHp.isPositive) (defense.currentHp / defense.enemy.maxHp).toDoubleSafe() * 100.0 else 100.0
            if (hpRatio <= ex.hpPct) {
                executed = true
                break
            }
        }

        val rawTotal = if (executed) defense.currentHp else (dmg + trueBypass + pctBypass)
        val total = if (applyAscensionCap) rawTotal.ascendToScale() else rawTotal
        val finalDmgOut = if (applyAscensionCap) dmg.ascendToScale() else dmg
        return HitResult(
            finalDamage = finalDmgOut,
            trueDamageBypass = trueBypass,
            percentHpBypass = pctBypass,
            totalDamage = total,
            critTiers = critTiers,
            element = elem,
            form = form,
            executed = executed,
            blockedBy = blockedBy,
            physicsLabel = ScaleBenchmarks.describe(total),
        )
    }

    internal fun computeCritMultiplier(
        critRatePct: Double,
        critDmgPct: Double,
        recalc: AffixOp.CritRecalc?,
        linearDecay: Boolean,
        deterministic: Boolean,
        rng: Random,
    ): Pair<Int, BigSci> {
        if (critRatePct <= 0.0) return 0 to BigSci.ONE

        if (recalc == null) {
            val clamped = critRatePct.coerceIn(0.0, 100.0)
            return if (deterministic) {
                val expected = 1.0 + (clamped / 100.0) * ((critDmgPct / 100.0) - 1.0)
                (if (clamped >= 100.0) 1 else 0) to BigSci.of(expected)
            } else {
                if (rng.nextDouble() * 100.0 < clamped) 1 to BigSci.of(critDmgPct / 100.0) else 0 to BigSci.ONE
            }
        }

        val guaranteed = (critRatePct / 100.0).toInt()
        val rem = critRatePct - guaranteed * 100.0
        val extra =
            if (deterministic) {
                0
            } else if (rem > 0.0 && rng.nextDouble() * 100.0 < rem) {
                1
            } else {
                0
            }
        val tiers = guaranteed + extra

        var total = BigSci.ONE
        for (m in 0 until tiers) {
            val stepPct = stepCritDmgPct(critDmgPct, recalc.decayPct, recalc.floorPct, m, linearDecay)
            total *= (stepPct / 100.0)
        }
        if (deterministic && rem > 0.0) {
            val nextStepPct = stepCritDmgPct(critDmgPct, recalc.decayPct, recalc.floorPct, tiers, linearDecay)
            val expectedExtra = 1.0 + (rem / 100.0) * ((nextStepPct / 100.0) - 1.0)
            total *= expectedExtra
        }
        return tiers to total
    }

    private fun stepCritDmgPct(
        c0: Double,
        decayPct: Double,
        floorPct: Double,
        tierIndex: Int,
        linearDecay: Boolean,
    ): Double {
        val raw =
            if (linearDecay) {
                c0 * (1.0 - (decayPct / 100.0) * tierIndex)
            } else {
                c0 * (1.0 - decayPct / 100.0).pow(tierIndex.toDouble())
            }
        return max(floorPct, raw)
    }

    private fun evaluateElementShield(
        elites: Set<EliteSkill>,
        elem: ElementType,
    ): Double {
        val required =
            when {
                EliteSkill.SHIELD_ICE in elites -> ElementType.ICE
                EliteSkill.SHIELD_FIRE in elites -> ElementType.FIRE
                EliteSkill.SHIELD_LIGHTNING in elites -> ElementType.LIGHTNING
                EliteSkill.SHIELD_POISON in elites -> ElementType.POISON
                EliteSkill.SHIELD_ENERGY in elites -> ElementType.ENERGY
                else -> return 1.0
            }
        return if (elem == required || elem == ElementType.LAW) 1.0 else 0.05
    }
}
