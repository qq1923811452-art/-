@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.combat.model

/** 养成/升级道具定义（读取自 growth_items.csv，六维完全拆分对齐 ERB） */
data class GrowthItemDef(
    val id: String,
    val name: String,
    val world: String = "aola",
    val systemStage: String,
    val targetAbl: String,
    val deltaLevel: Int = 1,
    val powerGain: Int = 0,
    val hpGain: Int = 0,
    val patkGain: Int = 0,
    val matkGain: Int = 0,
    val pdefGain: Int = 0,
    val mdefGain: Int = 0,
    val spdGain: Int = 0,
    val specialEffect: String = "",
    val desc: String = "",
)

/**
 * 单个作品世界的养成阶位公式行（读取自 data/worlds/<world>/progression_system.csv）：
 * - 同世界内各阶提供六维百分比加成与本世界体系独立乘区增量
 * - 不同作品世界之间严格「独立乘算」，任何世界的角色均可跨界修习并叠加多世界乘区
 */
data class ProgressionTierDef(
    val world: String,
    val systemName: String,
    val trackAbl: String,
    val stage: Int,
    val powerBonus: Int = 0,
    val hpPct: Double = 0.0,
    val patkPct: Double = 0.0,
    val matkPct: Double = 0.0,
    val pdefPct: Double = 0.0,
    val mdefPct: Double = 0.0,
    val spdPct: Double = 0.0,
    val sysDmgMulPct: Double = 0.0,
    val desc: String = "",
)

enum class RaceDivinityKind {
    RACE,
    DIVINITY,
}

/** 种族倍率与神性等级规则行（读取自 race_divinity_table.csv） */
data class RaceDivinityRuleDef(
    val kind: RaceDivinityKind,
    val key: String,
    val cnName: String,
    val dmgMul: Double = 1.0,
    val penPct: Double = 0.0,
    val trueConvertPct: Double = 0.0,
    val extraBonusTag: String = "",
    val desc: String = "",
)

/** 汇总后的种族与神性查表索引 */
data class RaceDivinityTable(
    val raceRules: Map<String, RaceDivinityRuleDef> = emptyMap(),
    val divinityRules: Map<Int, RaceDivinityRuleDef> = emptyMap(),
) {
    fun raceRuleOf(raceKey: String): RaceDivinityRuleDef? = raceRules[raceKey]

    fun divinityRuleOf(lv: Int): RaceDivinityRuleDef? = divinityRules[lv.coerceIn(0, 5)]
}
