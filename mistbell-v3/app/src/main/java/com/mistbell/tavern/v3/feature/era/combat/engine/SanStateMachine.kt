@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.random.Random

/** 0-100 SAN 状态机三段档位。 */
enum class SanTier(
    val label: String,
    val shortLabel: String,
) {
    HIGH_SAN("高SAN·清明庇护", "高SAN"),
    LOW_SAN("低SAN·理智侵蚀", "低SAN"),
    MADNESS("SAN=0·疯狂赌局", "疯狂"),
}

/** 当前 SAN 值实时结算快照（直接驱动 AffixRuleEngine / CombatSession / UI 展示）。 */
data class SanEvalSnapshot(
    val san: Double,
    val tier: SanTier,
    val evadePct: Double,
    val mitigationPct: Double,
    val dmgBucketPct: Double,
    val madnessActive: Boolean,
    val madnessMinMul: Double,
    val madnessMaxMul: Double,
    val lastMadnessMul: Double? = null,
    val config: AffixOp.SanState = AffixOp.SanState(),
)

/** 单次攻击 SAN 检定结果。 */
data class SanCheckOutcome(
    val previousSan: Double,
    val nextSan: Double,
    val delta: Double,
    val roll: Int,
    val passed: Boolean,
    val madnessMul: Double?,
    val snapshot: SanEvalSnapshot,
)

/**
 * 0-100 SAN 值动态状态机（伦道夫·卡特 / san_check_gamble）：
 * - 高 SAN（SAN >= highThreshold，默认 60..100）：
 *   线性提供高闪避（20%~60%）与高减伤（25%~55%），全伤增幅 0%；
 * - 低 SAN（0 < SAN < highThreshold，默认 1..59）：
 *   防御衰减（闪避 0~15%，减伤 0~20%），独立全伤随 SAN 降低线性飙升（+80%~+375%）；
 * - SAN = 0（疯狂赌局）：
 *   闪避/减伤归零，固定独立全伤 +400%，且每次攻击在对数均匀分布上随机触发 1%~1890820%（0.01×~18908.2×）疯狂倍率！
 */
object SanStateMachine {
    const val MIN_SAN = 0.0
    const val MAX_SAN = 100.0
    const val DEFAULT_SAN = 100.0
    const val PASS_SAN_LOSS = 3.0
    const val FAIL_SAN_LOSS_MIN = 8
    const val FAIL_SAN_LOSS_MAX_EXCLUSIVE = 16
    const val HIT_SAN_LOSS = 5.0
    const val STAR_POWER_SAN_RECOVER = 20.0
    private const val LOW_SAN_EVADE_CAP = 15.0
    private const val LOW_SAN_MIT_CAP = 20.0
    private const val SAN_ROLL_MAX_EXCLUSIVE = 101

    fun evaluate(
        san: Double,
        config: AffixOp.SanState = AffixOp.SanState(),
        lastMadnessMul: Double? = null,
    ): SanEvalSnapshot {
        val clamped = san.coerceIn(MIN_SAN, MAX_SAN)
        val threshold = config.highThreshold.coerceIn(1.0, 99.0)
        return when {
            clamped <= MIN_SAN -> {
                SanEvalSnapshot(
                    san = MIN_SAN,
                    tier = SanTier.MADNESS,
                    evadePct = 0.0,
                    mitigationPct = 0.0,
                    dmgBucketPct = config.madnessBaseDmgPct.coerceAtLeast(0.0),
                    madnessActive = true,
                    madnessMinMul = config.madnessMinMul.coerceAtLeast(0.0001),
                    madnessMaxMul = config.madnessMaxMul.coerceAtLeast(config.madnessMinMul),
                    lastMadnessMul = lastMadnessMul,
                    config = config,
                )
            }
            clamped >= threshold -> {
                val span = (MAX_SAN - threshold).coerceAtLeast(1.0)
                val ratio = ((clamped - threshold) / span).coerceIn(0.0, 1.0)
                val evade = config.highEvadeMinPct + (config.highEvadeMaxPct - config.highEvadeMinPct) * ratio
                val mit = config.highMitMinPct + (config.highMitMaxPct - config.highMitMinPct) * ratio
                SanEvalSnapshot(
                    san = clamped,
                    tier = SanTier.HIGH_SAN,
                    evadePct = evade.coerceIn(0.0, 95.0),
                    mitigationPct = mit.coerceIn(0.0, 95.0),
                    dmgBucketPct = 0.0,
                    madnessActive = false,
                    madnessMinMul = config.madnessMinMul,
                    madnessMaxMul = config.madnessMaxMul,
                    lastMadnessMul = lastMadnessMul,
                    config = config,
                )
            }
            else -> {
                val remainRatio = (clamped / threshold).coerceIn(0.0, 1.0)
                val lossRatio = ((threshold - clamped) / (threshold - 1.0).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                val evade = remainRatio * LOW_SAN_EVADE_CAP
                val mit = remainRatio * LOW_SAN_MIT_CAP
                val dmg = config.lowDmgMinPct + (config.lowDmgMaxPct - config.lowDmgMinPct) * lossRatio
                SanEvalSnapshot(
                    san = clamped,
                    tier = SanTier.LOW_SAN,
                    evadePct = evade.coerceIn(0.0, 95.0),
                    mitigationPct = mit.coerceIn(0.0, 95.0),
                    dmgBucketPct = dmg.coerceAtLeast(0.0),
                    madnessActive = false,
                    madnessMinMul = config.madnessMinMul,
                    madnessMaxMul = config.madnessMaxMul,
                    lastMadnessMul = lastMadnessMul,
                    config = config,
                )
            }
        }
    }

    fun performAttackSanCheck(
        currentSan: Double,
        config: AffixOp.SanState = AffixOp.SanState(),
        rng: Random = Random.Default,
    ): SanCheckOutcome {
        val prev = currentSan.coerceIn(MIN_SAN, MAX_SAN)
        val roll = rng.nextInt(1, SAN_ROLL_MAX_EXCLUSIVE)
        val passed = prev > MIN_SAN && roll <= prev
        val loss =
            when {
                prev <= MIN_SAN -> 0.0
                passed -> PASS_SAN_LOSS
                else -> rng.nextInt(FAIL_SAN_LOSS_MIN, FAIL_SAN_LOSS_MAX_EXCLUSIVE).toDouble()
            }
        val next = (prev - loss).coerceIn(MIN_SAN, MAX_SAN)
        val madnessMul =
            if (next <= MIN_SAN) {
                rollMadnessMultiplier(config.madnessMinMul, config.madnessMaxMul, rng)
            } else {
                null
            }
        val snap = evaluate(next, config, lastMadnessMul = madnessMul)
        return SanCheckOutcome(
            previousSan = prev,
            nextSan = next,
            delta = next - prev,
            roll = roll,
            passed = passed,
            madnessMul = madnessMul,
            snapshot = snap,
        )
    }

    fun applyHitSanLoss(
        currentSan: Double,
        loss: Double = HIT_SAN_LOSS,
    ): Double = (currentSan - loss.coerceAtLeast(0.0)).coerceIn(MIN_SAN, MAX_SAN)

    fun applySanRecovery(
        currentSan: Double,
        gain: Double = STAR_POWER_SAN_RECOVER,
    ): Double = (currentSan + gain.coerceAtLeast(0.0)).coerceIn(MIN_SAN, MAX_SAN)

    /** 对数均匀采样疯狂倍率，确保结果严格位于 [minMul, maxMul] 且覆盖低倍率失手到极限爆发全区间。 */
    fun rollMadnessMultiplier(
        minMul: Double,
        maxMul: Double,
        rng: Random = Random.Default,
    ): Double {
        val lo = minMul.coerceAtLeast(0.0001)
        val hi = maxMul.coerceAtLeast(lo)
        if (hi <= lo) return lo
        val exp = rng.nextDouble(log10(lo), log10(hi))
        return 10.0.pow(exp).coerceIn(lo, hi)
    }
}

fun CombatSession.currentSanSnapshot(): SanEvalSnapshot? =
    resolveActiveSanConfig()?.let { cfg ->
        SanStateMachine.evaluate(
            san = currentSan,
            config = cfg,
            lastMadnessMul = lastSanMadnessMul,
        )
    }

internal fun CombatSession.resolveActiveSanConfig(): AffixOp.SanState? {
    val activeSet = if (activeSetIsSub) loadout.subSet else loadout.mainSet
    val subSet = if (activeSetIsSub) loadout.mainSet else loadout.subSet
    val outfits =
        buildList {
            activeSet.outfitId?.let { catalog.outfits[it] }?.let { add(it) }
            if (dualOutfitSnapshotTicks > 0) {
                subSet.outfitId?.let { catalog.outfits[it] }?.let { add(it) }
            }
        }
    val outfitCfg =
        outfits.firstNotNullOfOrNull { o ->
            o.affixes.firstNotNullOfOrNull { it.op as? AffixOp.SanState }
                ?: if ("san_check_gamble" in o.mechanicIds) AffixOp.SanState() else null
        }
    val badges =
        (listOfNotNull(loadout.starSpiritId) + loadout.activeBadgeIds)
            .mapNotNull { catalog.badges[it] }
    return outfitCfg
        ?: badges.firstNotNullOfOrNull { b ->
            b.affixes.firstNotNullOfOrNull { it.op as? AffixOp.SanState }
                ?: if ("san_check_gamble" in b.mechanicIds) AffixOp.SanState() else null
        }
}
