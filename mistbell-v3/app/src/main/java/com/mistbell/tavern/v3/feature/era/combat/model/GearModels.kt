@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.combat.model

import com.mistbell.tavern.v3.feature.era.combat.math.BigSci

enum class GearSlotCategory {
    WEAPON,
    OUTFIT,
    BADGE,
    FAMILIAR,
    STAR_SPIRIT,
}

data class WeaponDef(
    val id: String,
    val no: Int = 0,
    val name: String,
    val rarity: String = "7星",
    val world: String = "ggz",
    // 神系（如亚巴顿判定同神系件数）
    val pantheon: String = "",
    // 系列（如 空想神话 / 幻海 / 圣杯）
    val series: String = "",
    val isUnique: Boolean = true,
    val maxLevel: Int = 99,
    val weaponClass: WeaponClass,
    // 如 "电锯","刀剑","炮台","人形","多头","激活","弓","爆发人形"
    val subTags: Set<String> = emptySet(),
    val element: ElementType = ElementType.PHYSICAL,
    val damageForm: DamageForm = DamageForm.DIRECT,
    val baseAtk: BigSci = BigSci.ZERO,
    val skillPct: Double = 100.0,
    val hitCount: Int = 1,
    // -1 = 无限弹药
    val ammo: Int = -1,
    val fireRate: Double = 1.0,
    val critRateBase: Double = 5.0,
    val deployLimit: Int = 0,
    val existDurationSec: Double = 0.0,
    val triggerMode: TriggerMode = TriggerMode.MANUAL,
    val affixes: List<AffixEntry> = emptyList(),
    val mechanicIds: List<String> = emptyList(),
    val desc: String = "",
) {
    /** 判定是否为无攻击属性的纯辅助/喷雾武器（baseAtk=0 且无伤害标签）。 */
    fun isNonAttackSupport(): Boolean =
        baseAtk <= BigSci.ZERO &&
            "伤害" !in subTags &&
            (weaponClass == WeaponClass.SPRAY || weaponClass == WeaponClass.DEPLOY)
}

data class OutfitDef(
    val id: String,
    val no: Int = 0,
    val name: String,
    val rarity: String = "7星",
    val world: String = "ggz",
    val pantheon: String = "",
    val series: String = "",
    val isUnique: Boolean = false,
    val maxHp: Int = 5000,
    val shieldKind: ShieldKind = ShieldKind.NONE,
    val shieldValue: Int = 0,
    val moveSpeedBonusPct: Double = 0.0,
    // 百分比减伤（负乘算）
    val mitigationPct: Double = 0.0,
    // 固定格挡（减伤后扣减）
    val flatBlock: Int = 0,
    val subTags: Set<String> = emptySet(),
    val affixes: List<AffixEntry> = emptyList(),
    val mechanicIds: List<String> = emptyList(),
    val desc: String = "",
)

data class BadgeDef(
    val id: String,
    val no: Int = 0,
    val name: String,
    val rarity: String = "7星",
    val world: String = "ggz",
    val pantheon: String = "",
    val series: String = "",
    // 常规 / 空想星灵 / 备用 / 诸天法则
    val category: String = "常规",
    val isUnique: Boolean = true,
    val isStarSpirit: Boolean = false,
    // 如结缘樱树下、灾祸之兽备用技
    val worksInSubSet: Boolean = false,
    val subTags: Set<String> = emptySet(),
    val affixes: List<AffixEntry> = emptyList(),
    val mechanicIds: List<String> = emptyList(),
    val desc: String = "",
)

data class FamiliarDef(
    val id: String,
    val no: Int = 0,
    val name: String,
    val rarity: String = "7星",
    val world: String = "ggz",
    val element: ElementType = ElementType.NONE,
    val baseAtk: BigSci = BigSci.ZERO,
    val fireRate: Double = 2.0,
    val critRateBase: Double = 5.0,
    // 10 Tick = 1 秒
    val ultCdTicks: Int = 150,
    val autoIntervalTicks: Int = 40,
    val passiveAffixes: List<AffixEntry> = emptyList(),
    val ultAffixes: List<AffixEntry> = emptyList(),
    val autoAffixes: List<AffixEntry> = emptyList(),
    val mechanicIds: List<String> = emptyList(),
    val desc: String = "",
)

data class EnemyDef(
    val id: String,
    val name: String,
    val world: String = "ggz",
    val isBoss: Boolean = false,
    val isDummy: Boolean = false,
    val maxHp: BigSci,
    val atk: BigSci = BigSci.of(500),
    // 位面减伤 Lv.0..50（Lv.10 = 10^-7）
    val defaultPlaneMitLv: Int = 0,
    val shieldKind: ShieldKind = ShieldKind.NONE,
    val shieldValue: BigSci = BigSci.ZERO,
    val eliteSkills: Set<EliteSkill> = emptySet(),
    val ironWallCap: BigSci = BigSci.ZERO,
    val drops: List<String> = emptyList(),
    val crystalReward: Int = 500,
    val desc: String = "",
)

/** 单套槽位（原版 1 服 + 3 武） */
data class GearSetSlots(
    val outfitId: String? = null,
    // index 0=一号位, 1=二号位, 2=三号位
    val weaponIds: List<String?> = listOf(null, null, null),
)

/**
 * 玩家完整战备配装快照：
 * - 严格保留主备双套（2服 + 6武 + 1使魔）
 * - 彻底解除徽章佩戴数量上限（activeBadgeIds 任意数量），但通过星灵主轴 + 契约冲突 + 乘区桶维系构筑深度
 */
data class LoadoutState(
    val mainSet: GearSetSlots = GearSetSlots(),
    val subSet: GearSetSlots = GearSetSlots(),
    val familiarId: String? = null,
    // 空想星灵主轴（仅允许激活 1 枚，如狮子γ/天蝎α/β）
    val starSpiritId: String? = null,
    // 无限徽章共鸣池
    val activeBadgeIds: List<String> = emptyList(),
    // 角色联动（如拉妮艾特/琪亚娜圣痕）
    val characterId: String = "kiana",
    // 结缘樱树下：满亲密度判定
    val allMainAffinityMaxed: Boolean = true,
    val maxAffinityCountWep: Int = 3,
    val maxAffinityCountOutfit: Int = 1,
    val maxAffinityCountBadge: Int = 3,
    // 突破等级（如幻梦境 >=5 解锁减速/致盲）
    val breakthroughLv: Int = 5,
)
