@file:Suppress(
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.math

/**
 * 物理砸坑量级标尺（绝对锚点：AK-47 单发 ≈ 2,000 J ≡ 5 点伤害 → 1 伤害 ≡ 400 J）
 * 覆盖 G0..G7 物理砸坑 -> G8 多元宇宙当量(U) -> G9 真无限(∞)封顶
 */
object ScaleBenchmarks {
    const val JOULES_PER_DAMAGE: Double = 400.0

    data class BenchmarkTier(
        val code: String,
        val tierName: String,
        val refName: String,
        val refDamage: BigSci,
    )

    private val INFINITY_TIER = BenchmarkTier("G9", "真无限封顶", "理论上限∞", BigSci.INFINITY)

    private val TIERS =
        listOf(
            BenchmarkTier("G0", "枪械凡俗", "AK-47单发", BigSci.of(5)),
            BenchmarkTier("G1", "破墙爆楼", "1吨TNT(爆小楼)", BigSci.of(1.046, 7)),
            BenchmarkTier("G2", "核弹爆城", "广岛核弹", BigSci.of(1.569, 11)),
            BenchmarkTier("G2+", "毁灭都市", "沙皇氢弹", BigSci.of(5.23, 14)),
            BenchmarkTier("G3", "爆国灭表", "灭绝恐龙小行星", BigSci.of(1.05, 21)),
            BenchmarkTier("G4", "碎月级", "月球引力结合能", BigSci.of(3.10, 26)),
            BenchmarkTier("G4+", "爆星级", "地球引力结合能", BigSci.of(5.60, 29)),
            BenchmarkTier("G4++", "巨行星级", "木星引力结合能", BigSci.of(5.00, 33)),
            BenchmarkTier("G5", "爆恒星级", "太阳引力结合能", BigSci.of(5.70, 38)),
            BenchmarkTier("G5+", "超新星级", "标准超新星(1 Foe)", BigSci.of(2.50, 41)),
            BenchmarkTier("G5++", "太阳系级", "太阳全质能", BigSci.of(4.48, 44)),
            BenchmarkTier("G6", "星团银河级", "银河全恒星结合能", BigSci.of(1.25, 50)),
            BenchmarkTier("G6+", "爆银河系", "银河系引力结构", BigSci.of(2.50, 55)),
            BenchmarkTier("G7", "单体宇宙级", "可观测宇宙总质能", BigSci.of(1.00, 69)),
            BenchmarkTier("G8", "多元宇宙级", "平行单体宇宙群(U)", BigSci.of(1.00, 72)),
        )

    fun matchTier(damage: BigSci): BenchmarkTier {
        if (damage.isInfinite) return INFINITY_TIER
        if (damage <= BigSci.ZERO) return TIERS.first()
        var matched = TIERS.first()
        for (tier in TIERS) {
            if (damage >= tier.refDamage) {
                matched = tier
            } else {
                if (damage * 2.0 >= tier.refDamage) return tier
                break
            }
        }
        return matched
    }

    fun describe(damage: BigSci): String {
        if (damage.isInfinite) return "真无限封顶(∞) · 规则命核决战[G9]"
        if (damage <= BigSci.ZERO) return "无有效破坏"
        val tier = matchTier(damage)
        if (tier.code == "G8") {
            val uCount = damage / BigSci.of(1.0, BigSci.UNIVERSE_EXP)
            return "≈ ${uCount.formatCn(2)} 座平行宇宙 · 多元宇宙级[G8]"
        }
        val ratio = damage / tier.refDamage
        val ratioText =
            if (ratio.exp in -2..3) {
                "%.2f".format(ratio.toDoubleSafe())
            } else {
                ratio.formatCn(2)
            }
        return "≈ $ratioText×${tier.refName} · ${tier.tierName}[${tier.code}]"
    }
}
