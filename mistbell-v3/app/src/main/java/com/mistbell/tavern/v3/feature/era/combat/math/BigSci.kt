@file:Suppress(
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.combat.math

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * 三阶升阶科学计数超大数（支持 Rank 0 有限物理域 / Rank 1 多元宇宙 U / Rank 2 真无限 ∞ 封顶）：
 * - Rank 0 (exp < 72): 万..无量大数，严格对齐 AK-47=5 (1伤害=400J)，10无量大数(10^69) = 1座单体宇宙
 * - Rank 1 (exp in 72..137): 多元宇宙当量单位 U (1 U = 10^69)，配合 ascendToScale() 做 1/5 曲率阻尼防爆
 * - Rank 2 (isInfinite = true): 理论上限真无限 ∞（原始 raw >= 10^414 经 1/5 阻尼后达到 10^138 = 10^69 U）
 */
class BigSci private constructor(
    val mantissa: Double,
    val exp: Long,
    val isInfinite: Boolean = false,
) : Comparable<BigSci> {
    val isZero: Boolean get() = !isInfinite && mantissa == 0.0
    val isNegative: Boolean get() = !isInfinite && mantissa < 0.0
    val isPositive: Boolean get() = isInfinite || mantissa > 0.0

    fun absValue(): BigSci = if (isNegative) BigSci(-mantissa, exp, false) else this

    operator fun unaryMinus(): BigSci = if (isZero || isInfinite) this else BigSci(-mantissa, exp, false)

    operator fun times(other: BigSci): BigSci {
        if (isZero || other.isZero) return ZERO
        if (isInfinite || other.isInfinite) return INFINITY
        return of(mantissa * other.mantissa, exp + other.exp)
    }

    operator fun times(factor: Double): BigSci {
        if (isZero || factor == 0.0 || factor.isNaN()) return ZERO
        if (isInfinite || factor.isInfinite()) return INFINITY
        return of(mantissa * factor, exp)
    }

    operator fun div(other: BigSci): BigSci {
        if (isZero || other.isZero) return ZERO
        if (isInfinite && other.isInfinite) return ONE
        if (isInfinite) return INFINITY
        if (other.isInfinite) return ZERO
        return of(mantissa / other.mantissa, exp - other.exp)
    }

    operator fun div(divisor: Double): BigSci {
        if (isZero || divisor == 0.0 || divisor.isNaN()) return ZERO
        if (isInfinite) return INFINITY
        if (divisor.isInfinite()) return ZERO
        return of(mantissa / divisor, exp)
    }

    operator fun plus(other: BigSci): BigSci {
        if (isInfinite || other.isInfinite) return INFINITY
        if (isZero) return other
        if (other.isZero) return this
        val (big, small) = if (exp >= other.exp) this to other else other to this
        val diff = big.exp - small.exp
        if (diff > 16L) return big
        val combined = big.mantissa + small.mantissa * 10.0.pow(-diff.toDouble())
        return of(combined, big.exp)
    }

    operator fun minus(other: BigSci): BigSci {
        if (isInfinite) return if (other.isInfinite) ZERO else INFINITY
        if (other.isInfinite) return ZERO
        return plus(-other)
    }

    fun mulPercentDelta(pctDelta: Double): BigSci {
        val factor = 1.0 + pctDelta / 100.0
        return if (factor <= 0.0) ZERO else this * factor
    }

    fun mulPercent(pct: Double): BigSci = if (pct <= 0.0) ZERO else this * (pct / 100.0)

    fun pow(exponent: Double): BigSci {
        if (exponent == 0.0) return ONE
        if (isZero) return ZERO
        if (isInfinite) return if (exponent > 0.0) INFINITY else ZERO
        val log10Val = (log10(abs(mantissa)) + exp.toDouble()) * exponent
        return pow10(log10Val)
    }

    /**
     * 位面升阶压缩与真无限封顶：
     * - 未突破 10 无量大数 (10^69) 前保持 100% 原始物理精确值
     * - 超过 10^69 后，超出部分的指数按 1/5 多元曲率阻尼平滑压缩
     * - 原始 raw 达到 10^414（压缩后 10^138 = 10^69 U，10无量大数座平行宇宙）时正式封顶为真无限 ∞
     */
    fun ascendToScale(): BigSci {
        if (isInfinite) return INFINITY
        if (isZero || isNegative || exp < UNIVERSE_EXP) return this
        val rawLog10 = exp.toDouble() + log10(abs(mantissa))
        val dampedLog10 = UNIVERSE_EXP.toDouble() + (rawLog10 - UNIVERSE_EXP.toDouble()) / MULTIVERSE_DAMPING_DIVISOR
        if (dampedLog10 >= INFINITY_THRESHOLD_EXP.toDouble()) return INFINITY
        return pow10(dampedLog10)
    }

    fun coerceAtLeast(minVal: BigSci): BigSci = if (this < minVal) minVal else this

    fun coerceAtMost(maxVal: BigSci): BigSci = if (this > maxVal) maxVal else this

    fun toDoubleSafe(): Double {
        if (isInfinite) return Double.POSITIVE_INFINITY
        if (isZero) return 0.0
        if (exp > 307L) return if (isNegative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        if (exp < -307L) return 0.0
        return mantissa * 10.0.pow(exp.toDouble())
    }

    override fun compareTo(other: BigSci): Int {
        if (isInfinite && other.isInfinite) return 0
        if (isInfinite) return 1
        if (other.isInfinite) return -1
        if (isZero && other.isZero) return 0
        if (isNegative != other.isNegative) return if (isNegative) -1 else 1
        val sign = if (isNegative) -1 else 1
        if (exp != other.exp) return exp.compareTo(other.exp) * sign
        return abs(mantissa).compareTo(abs(other.mantissa)) * sign
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BigSci) return false
        if (isInfinite != other.isInfinite) return false
        if (isInfinite) return true
        if (isZero && other.isZero) return true
        return exp == other.exp && abs(mantissa - other.mantissa) < 1e-12
    }

    override fun hashCode(): Int {
        if (isInfinite) return Int.MAX_VALUE
        return if (isZero) 0 else (31 * exp.hashCode() + mantissa.toBits().hashCode())
    }

    /**
     * 三阶自适应中文格式化：
     * - Rank 0 (exp < 72): 万..无量大数
     * - Rank 1 (exp in 72..137): 以 1 U = 10^69 (1座单体宇宙) 输出 "<中文大数>U"
     * - Rank 2 (isInfinite): "∞"
     */
    fun formatCn(decimals: Int = 2): String {
        if (isInfinite) return "∞"
        if (isZero) return "0"
        val prefix = if (isNegative) "-" else ""
        val absM = abs(mantissa)
        return when {
            exp < -3L -> "%s%.${decimals}fe%d".format(prefix, absM, exp)
            exp < 4L -> {
                val v = absM * 10.0.pow(exp.toDouble())
                if (exp >= 0L && abs(v - kotlin.math.round(v)) < 1e-6) {
                    "%s%.0f".format(prefix, v)
                } else {
                    "%s%.${decimals}f".format(prefix, v)
                }
            }
            exp < 72L -> formatUnitsTier(prefix, absM, exp, decimals)
            exp < INFINITY_THRESHOLD_EXP -> {
                val uExp = exp - UNIVERSE_EXP
                formatUnitsTier(prefix, absM, uExp, decimals) + "U"
            }
            exp < 100_000L -> "%s%.${decimals}fe+%d".format(prefix, absM, exp)
            else -> "${prefix}e$exp"
        }
    }

    private fun formatUnitsTier(
        prefix: String,
        absM: Double,
        e: Long,
        decimals: Int,
    ): String {
        val tier = (e / 4L).toInt().coerceIn(0, CN_UNITS.lastIndex)
        val rem = (e % 4L).toInt()
        val scaled = absM * 10.0.pow(rem.toDouble())
        val unit = CN_UNITS[tier]
        return "%s%.${decimals}f%s".format(prefix, scaled, unit)
    }

    fun formatSci(decimals: Int = 3): String {
        if (isInfinite) return "∞"
        if (isZero) return "0"
        return "%.${decimals}fe%d".format(mantissa, exp)
    }

    override fun toString(): String = formatCn()

    companion object {
        const val UNIVERSE_EXP: Long = 69L // 10^69 = 10 无量大数 = 1 座可观测单体宇宙质能
        const val MULTIVERSE_DAMPING_DIVISOR: Double = 5.0 // 1/5 多元曲率阻尼（旧值 3.0 -> 5.0，防止未满配随手 ∞）
        const val INFINITY_THRESHOLD_EXP: Long = 138L // 10^69 U（10无量大数座平行宇宙）封顶进入真无限 ∞
        const val RAW_INFINITY_THRESHOLD_EXP: Long = 414L // 对应原始 raw 阈值 69 + (138 - 69) * 5 = 414（旧值 276）

        val ZERO = BigSci(0.0, 0L, false)
        val ONE = BigSci(1.0, 0L, false)
        val INFINITY = BigSci(1.0, Long.MAX_VALUE, true)

        private val CN_UNITS =
            arrayOf(
                "", "万", "亿", "兆", "京", "垓", "秭", "穰", "沟", "涧",
                "正", "载", "极", "恒河沙", "阿僧祇", "那由他", "不可思议", "无量大数",
            )

        fun of(value: Long): BigSci = of(value.toDouble(), 0L)

        fun of(value: Int): BigSci = of(value.toDouble(), 0L)

        fun of(
            mantissa: Double,
            exp: Long = 0L,
        ): BigSci {
            if (mantissa == 0.0 || mantissa.isNaN()) return ZERO
            if (mantissa.isInfinite()) return INFINITY
            var m = mantissa
            var e = exp
            if (abs(m) < 1e-300) {
                m *= 1e200
                e -= 200L
            }
            val shift = floor(log10(abs(m))).toLong()
            m /= 10.0.pow(shift.toDouble())
            e += shift
            if (abs(m) >= 10.0) {
                m /= 10.0
                e += 1L
            } else if (abs(m) < 1.0 && m != 0.0) {
                m *= 10.0
                e -= 1L
            }
            return BigSci(m, e, false)
        }

        fun pow10(log10Value: Double): BigSci {
            if (log10Value.isNaN()) return ZERO
            if (log10Value.isInfinite()) return if (log10Value > 0.0) INFINITY else ZERO
            val newExp = floor(log10Value).toLong()
            val frac = log10Value - newExp.toDouble()
            return of(10.0.pow(frac), newExp)
        }

        /** 解析 "∞" / "无限" / "3.5万U" / "340涧" / "10无量大数" / "2.56e18" */
        fun parse(raw: String): BigSci {
            val clean = raw.trim().replace(",", "").replace("，", "")
            if (clean.isEmpty() || clean == "0") return ZERO
            if (clean == "∞" || clean == "无限" || clean.equals("INF", true) || clean.equals("INFINITY", true)) {
                return INFINITY
            }
            if (clean.endsWith("U", ignoreCase = true) && clean.length >= 2) {
                val inner = parse(clean.dropLast(1))
                return if (inner.isInfinite) INFINITY else inner * of(1.0, UNIVERSE_EXP)
            }
            for (i in CN_UNITS.lastIndex downTo 1) {
                val unit = CN_UNITS[i]
                if (clean.endsWith(unit)) {
                    val numPart = clean.removeSuffix(unit).trim().toDoubleOrNull() ?: return ZERO
                    return of(numPart, i * 4L)
                }
            }
            val eIdx = clean.indexOfFirst { it == 'e' || it == 'E' }
            if (eIdx > 0) {
                val m = clean.substring(0, eIdx).toDoubleOrNull() ?: return ZERO
                val e = clean.substring(eIdx + 1).toLongOrNull() ?: return ZERO
                return of(m, e)
            }
            return of(clean.toDoubleOrNull() ?: 0.0, 0L)
        }
    }
}
