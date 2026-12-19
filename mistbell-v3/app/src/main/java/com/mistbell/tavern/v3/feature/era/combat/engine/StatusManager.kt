@file:Suppress(
    "CyclomaticComplexMethod",
    "LongParameterList",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.model.*
import kotlin.math.abs
import kotlin.math.pow

data class ActiveStatusInstance(
    val type: StatusType,
    var remainingTicks: Int,
    var stacks: Int = 1,
    var dotAtkScalePct: Double = 100.0,
)

/**
 * 统一状态、虚拟异常、奥拉属性阶梯(-12..+12)与通用资源槽管理器：
 * - 严格执行崩2互斥：控制强互斥(高优先级覆盖)、脆弱↔软弱互斥、缓速去重、Boss免软弱/缓速、DoT完全共存
 * - 支持幻梦境/魂引的「虚拟异常光环」(不走控制互斥，直接满足异常条件计数)
 * - 支持奥拉星 -12..+12 属性阶梯（护属/锁属/清属/反转）与阿卡夏/愚者/伦道夫/无冕通用计数槽
 */
class StatusManager(val isBoss: Boolean = false) {
    private val realStatuses = LinkedHashMap<StatusType, ActiveStatusInstance>()
    private val virtualAuras = LinkedHashSet<StatusType>()

    // 奥拉星六维属性阶梯（atk / def / crit / spd / dmg / pen），默认 -6..+6，破限可达 -12..+12
    val statStages = LinkedHashMap<String, Int>()
    var statStageLimit: Int = 6
    var protectStatDropTicks: Int = 0 // 护属回合
    var lockStatChangeTicks: Int = 0 // 锁属回合（如锁灵维界）

    // 通用命名资源槽（如 "akasha_spirit" / "akasha_phase" / "san" / "white_chess" / "black_chess" / "fear_fill" / "lion_shield" / "fool_locks"）
    val meters = LinkedHashMap<String, Double>()

    fun setVirtualAuras(statuses: Set<StatusType>) {
        virtualAuras.clear()
        virtualAuras.addAll(statuses)
    }

    /** 尝试施加真实异常；返回 true 表示施加或刷新成功 */
    fun applyStatus(
        type: StatusType,
        durationTicks: Int,
        stacks: Int = 1,
        hasRainbowField: Boolean = false,
        statusImmune: Boolean = false,
        dotAtkScalePct: Double = 100.0,
    ): Boolean {
        if (statusImmune && type.group != StatusGroup.MARK) return false
        if (isBoss && (type == StatusType.WEAK || type == StatusType.SLOW)) return false
        if (hasRainbowField && (type.group == StatusGroup.CONTROL || type.group == StatusGroup.DEBUFF)) {
            return false // 七色力场仅免疫控制与减益，DoT 正常生效
        }

        when (type.group) {
            StatusGroup.CONTROL -> {
                val existing = realStatuses.values.firstOrNull { it.type.group == StatusGroup.CONTROL }
                if (existing != null && existing.type != type) {
                    if (type.priority < existing.type.priority) return false
                    realStatuses.remove(existing.type)
                }
            }
            StatusGroup.DEBUFF -> {
                if (type == StatusType.VULNERABLE) realStatuses.remove(StatusType.WEAK)
                if (type == StatusType.WEAK) realStatuses.remove(StatusType.VULNERABLE)
            }
            StatusGroup.DOT, StatusGroup.MARK -> Unit
        }

        val cur = realStatuses[type]
        if (cur != null) {
            cur.remainingTicks = maxOf(cur.remainingTicks, durationTicks)
            cur.stacks = (cur.stacks + stacks).coerceAtMost(type.maxStacks)
            cur.dotAtkScalePct = maxOf(cur.dotAtkScalePct, dotAtkScalePct)
        } else {
            realStatuses[type] =
                ActiveStatusInstance(
                    type = type,
                    remainingTicks = durationTicks,
                    stacks = stacks.coerceIn(1, type.maxStacks),
                    dotAtkScalePct = dotAtkScalePct,
                )
        }
        return true
    }

    fun hasStatus(type: StatusType): Boolean = realStatuses.containsKey(type) || virtualAuras.contains(type)

    fun hasRealStatus(type: StatusType): Boolean = realStatuses.containsKey(type)

    fun getStacks(type: StatusType): Int = realStatuses[type]?.stacks ?: if (virtualAuras.contains(type)) 1 else 0

    fun consumeStatus(type: StatusType): ActiveStatusInstance? = realStatuses.remove(type)

    /** 统计全部不重复常规异常种数（合并真实异常与虚拟光环，排除特殊印记） */
    fun distinctAbnormalCount(): Int {
        val all = HashSet<StatusType>()
        realStatuses.keys.filter { it.group != StatusGroup.MARK }.forEach { all += it }
        virtualAuras.filter { it.group != StatusGroup.MARK }.forEach { all += it }
        return all.size
    }

    fun activeDots(): List<ActiveStatusInstance> = realStatuses.values.filter { it.type.group == StatusGroup.DOT }

    fun activeAllNames(): List<String> {
        val names = LinkedHashSet<String>()
        realStatuses.values.forEach {
            val stackSuffix = if (it.stacks > 1) "×${it.stacks}" else ""
            names += "${it.type.cnName}$stackSuffix"
        }
        virtualAuras.forEach { if (!realStatuses.containsKey(it)) names += "${it.cnName}(虚)" }
        return names.toList()
    }

    /** 奥拉星属性阶梯变更（支持护属/锁属/破限与反转） */
    fun modifyStage(
        stat: String,
        delta: Int,
        ignoreProtect: Boolean = false,
        ignoreLock: Boolean = false,
    ): Int {
        if (lockStatChangeTicks > 0 && !ignoreLock) return statStages[stat] ?: 0
        if (delta < 0 && protectStatDropTicks > 0 && !ignoreProtect) return statStages[stat] ?: 0
        val next = ((statStages[stat] ?: 0) + delta).coerceIn(-statStageLimit, statStageLimit)
        statStages[stat] = next
        return next
    }

    fun clearPositiveStages(ignoreProtect: Boolean = false) {
        if (protectStatDropTicks > 0 && !ignoreProtect) return
        statStages.keys.forEach { k -> if ((statStages[k] ?: 0) > 0) statStages[k] = 0 }
    }

    fun invertStages() {
        statStages.keys.forEach { k -> statStages[k] = -(statStages[k] ?: 0) }
    }

    /** 常规 -6..+6 沿用奥拉经典倍率；破限 ±7..±12 切入受控指数段（封顶 ±12） */
    fun stageMultiplier(stat: String): Double {
        val s = (statStages[stat] ?: 0).coerceIn(-12, 12)
        return when {
            s == 0 -> 1.0
            s in 1..6 -> 1.0 + 0.5 * s
            s > 6 -> 4.0 * 1.5.pow((s - 6).toDouble()) // +12 ≈ 45.56x（收敛可控，不破坏物理标尺）
            s in -6..-1 -> 2.0 / (2.0 + abs(s))
            else -> 0.25 / 1.5.pow((abs(s) - 6).toDouble())
        }
    }

    fun getMeter(
        key: String,
        default: Double = 0.0,
    ): Double = meters[key] ?: default

    fun addMeter(
        key: String,
        delta: Double,
        min: Double = 0.0,
        max: Double = Double.MAX_VALUE,
    ): Double {
        val next = (getMeter(key) + delta).coerceIn(min, max)
        meters[key] = next
        return next
    }

    fun setMeter(
        key: String,
        value: Double,
    ) {
        meters[key] = value
    }

    fun tickAdvance(ticks: Int) {
        val iter = realStatuses.entries.iterator()
        while (iter.hasNext()) {
            val inst = iter.next().value
            inst.remainingTicks -= ticks
            if (inst.remainingTicks <= 0) iter.remove()
        }
        if (protectStatDropTicks > 0) protectStatDropTicks = (protectStatDropTicks - ticks).coerceAtLeast(0)
        if (lockStatChangeTicks > 0) lockStatChangeTicks = (lockStatChangeTicks - ticks).coerceAtLeast(0)
    }
}
