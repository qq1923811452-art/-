package com.mistbell.tavern.v3.feature.era.combat.model

/** 同名技能处理规则（崩2 默认同名退化为加算，极少数如现世之绊例外乘算） */
enum class SameNameRule {
    ADD,
    MUL,
}

/** 契约不满足时的后果 */
enum class ContractFailAction {
    DISABLE, // 该词条不生效
    RESET_STACK, // 清空叠层（如矛盾空间直击清零）
    APPLY_PENALTY, // 触发负收益（如破契减伤/其他属性 -90%）
}

/** 声明式条件（用于所有武器纯度、槽位、神系、亲密、异常、血量与跨界共鸣契约） */
sealed interface AffixCondition {
    /** 生效武器大类过滤（如仅对 狙击 / 近战 / 放置 生效） */
    data class WeaponClassIn(val classes: Set<WeaponClass>) : AffixCondition

    /** 生效武器细分标签（如 爆发人形 / 炮台 / 多头 / 电锯） */
    data class WeaponSubTagHas(val tag: String) : AffixCondition

    /** 生效武器系列（如 空想神话） */
    data class WeaponSeriesIs(val series: String) : AffixCondition

    /** 生效伤害属性（如 物理 / 火 / 全元素） */
    data class ElementMatches(val element: ElementType?, val anyElemental: Boolean = false) : AffixCondition

    /** 武器纯度契约：当前套全部武器只能属于 allowedClasses（如 疾恶波动仅近战/喷雾、天蝎仅狙击/喷雾） */
    data class OnlyWeaponClasses(val allowedClasses: Set<WeaponClass>, val requireAllListed: Boolean = false) : AffixCondition

    /** 同时携带指定武器大类（如 天蝎同时携带狙击和喷雾、红叶带近战解锁可爱） */
    data class HasWeaponClasses(val requiredClasses: Set<WeaponClass>) : AffixCondition

    /** 当前套携带武器大类种类数（爱神 1/2/3 类、魂引 3 种不同武器） */
    data class DistinctWeaponClassCount(val exact: Int? = null, val min: Int? = null) : AffixCondition

    /** 指定武器槽位（0=一号位, 1=二号位, 2=三号位，支持飘飘巢伴/仲夏冰点） */
    data class SlotIndexIs(val slotIndex: Int) : AffixCondition

    /** 手持 / 非手持 / 位于备用套 */
    data class HoldState(val requireHeld: Boolean? = null, val requireSubSet: Boolean? = null) : AffixCondition

    /** 伤害形态要求（如 矛盾空间要求非直击） */
    data class HitFormIs(val form: DamageForm, val negate: Boolean = false) : AffixCondition

    /** 敌方需持有异常（或异常数量 >= minCount） */
    data class TargetStatusCheck(val requiredStatus: StatusType? = null, val minDistinctStatuses: Int = 0) : AffixCondition

    /** 玩家阈值条件（暴击率 > 600% 触发塞可全伤、总载弹 > 100 触发枪弹天使、全原装满亲密等） */
    data class StatThreshold(
        // "CRIT_RATE" / "TOTAL_AMMO" / "SHIELD_PCT" / "HP_PCT" / "ALL_AFFINITY_MAX" / "BREAKTHROUGH_LV"
        val metric: String,
        val minVal: Double = Double.NEGATIVE_INFINITY,
        val maxVal: Double = Double.POSITIVE_INFINITY,
    ) : AffixCondition

    /** 跨界法则共鸣：同时持有/激活了目标装备或徽章 ID */
    data class HasGearId(val targetId: String) : AffixCondition
}

/** 动态数量/数值来源（给线性缩放与幂次累乘原语使用） */
enum class ScaleSource {
    EXTRA_AMMO_PCT, // 额外载弹量%（天蝎每25%累乘15%，枪弹天使每100%）
    TOTAL_AMMO_FLAT, // 当前武器弹药上限枚数（晨星伯利恒上限60枚）
    CRIT_RATE_PCT, // 当前暴击率%（海滨每200%累乘200%、塞可每50%加爆伤、月蛾）
    OVERFLOW_CRIT_PCT, // 溢出100%的暴击率%（晨星每1%加1.8%爆伤）
    BASE_ATK_FLAT, // 武器面板攻击力（丧恸哀光每100点加10%）
    FIRE_RATE_SEC, // 武器攻速/秒（尤姆·卡克斯每50/秒加100%）
    SAME_PANTHEON_COUNT, // 同神系装备件数（亚巴顿）
    SAME_CLASS_EXTRA, // 额外同类型武器件数（灾祸残留信仰）
    SPRAY_COUNT, // 携带喷雾件数（奥吉莉亚、鸣立之盾）
    DOLL_OR_SPRAY_COUNT, // 放置人形或喷雾件数（冥夜士气章）
    MAX_SERIES_LEVEL, // 同系列最高等级（灾祸99级×1.8%）
    MAX_AFFINITY_WEP, // 满亲密武器数（结缘樱树下）
    MAX_AFFINITY_OUTFIT, // 满亲密服装数
    MAX_AFFINITY_BADGE, // 满亲密徽章数（结缘樱树下乘算载弹）
    TARGET_STATUS_COUNT, // 敌方异常种类数（盛夏清忆、尤格真伤）
    ACTIVE_STACKS, // 当前词条自身叠层（焚恶填充、狮子屏障、A.C.C期权等）
    CHARGE_TENTHS_SEC, // 蓄力时间（单位 0.1 秒，天蝎死光/仲夏/牵引狙击）
    SAN_VALUE, // 当前 SAN 值（0..100，伦道夫·卡特等克苏鲁理智机制）
}

/** 词条原子运算原语（覆盖全崩2 + 诸天扩展，零装备硬编码） */
sealed interface AffixOp {
    /** 1. 固定攻击加值（最先线性加到基础白值） */
    data class FlatAtk(val value: Double) : AffixOp

    /** 2. 属性/元素伤害加算池（与同池元素伤加算） */
    data class ElemAdd(val element: ElementType?, val pct: Double, val allElements: Boolean = false) : AffixOp

    /** 3. 独立乘算桶（跨桶乘算；同桶或同名技能内部加算） */
    data class MulBucket(
        val bucket: String,
        val pct: Double,
        val sameNameGroup: String? = null,
        val sameNameRule: SameNameRule = SameNameRule.ADD,
    ) : AffixOp

    /** 4. 攻击力百分比（受引擎配置支持独立乘算或同池加算） */
    data class AtkPct(val pct: Double, val bucket: String) : AffixOp

    /** 5. 最终乘算系数 / 负收益惩罚（如 0.1 = -90% 伤，用于尤姆·卡克斯非首属性或杏减全伤） */
    data class FinalMul(val factor: Double) : AffixOp

    /**
     * 6. 幂次累乘步进（340 涧核心引擎！）：
     * steps = floor(min(sourceVal, capSource) / stepSize)
     * 最终乘以 (1 + pctPerStep / 100.0)^steps
     * 示例：天蝎α/β stepSize=25, pctPerStep=15, capSource=1700 → 1.15^68 ≈ 13411 倍
     * 示例：海滨霸主 stepSize=200, pctPerStep=200, capSource=1000 → 3^5 = 243 倍
     * 示例：结缘樱树下对载弹 stepSize=1, pctPerStep=150, target="AMMO" → 2.5^N 倍
     */
    data class ExpMulStep(
        val source: ScaleSource,
        val stepSize: Double,
        val pctPerStep: Double,
        val maxSteps: Int,
        // "DMG" / "AMMO" / "ATK"
        val target: String = "DMG",
    ) : AffixOp

    /** 7. 线性属性缩放（每 stepSize 点 source 提供 pctPerStep，如塞可每50%暴率+35%爆伤上限1000%） */
    data class LinearScale(
        val source: ScaleSource,
        val stepSize: Double,
        val valuePerStep: Double,
        val maxTotalValue: Double,
        // "DMG_BUCKET" / "ATK_PCT" / "CRIT_RATE" / "CRIT_DMG" / "AMMO_ADD" / "FIRE_RATE" / "MOVE_SPEED"
        val target: String,
        val bucket: String = "linear_scale",
    ) : AffixOp

    /** 8. 交叉属性乘区（如蕾米娅：factor=0.06 × 暴击率 × 暴击伤害 → 全伤桶） */
    data class CrossStatMul(
        // "CRIT_RATE"
        val leftStat: String,
        // "CRIT_DMG"
        val rightStat: String,
        // 0.06
        val coeff: Double,
        val bucket: String,
    ) : AffixOp

    /** 9. 暴击率与暴击伤害（支持加算与爱神/红叶类独立乘算） */
    data class CritRateMod(val pct: Double, val isMultiplicative: Boolean = false) : AffixOp

    data class CritDmgMod(val pct: Double, val isMultiplicative: Boolean = false) : AffixOp

    /** 10. 阶梯暴击再计算（衰减率 25%，官方保底 200%，同类冲突自动检测） */
    data class CritRecalc(
        val decayPct: Double = 25.0,
        val floorPct: Double = 200.0,
        val exclusiveGroup: String = "CRIT_RECALC_TIER",
    ) : AffixOp

    /** 11. 敌方易伤独立乘区（支持限定属性/武器类） */
    data class VulnBucket(
        val bucket: String,
        val pct: Double,
        val durationTicks: Int = 50,
        val limitWeaponClass: WeaponClass? = null,
        val limitElement: ElementType? = null,
    ) : AffixOp

    /** 12. 敌方暴击伤害易伤（极乐之星：使敌人受到的暴击伤害 +300%） */
    data class EnemyCritDmgVuln(val pct: Double, val durationTicks: Int = 80) : AffixOp

    /** 13. 攻速 / 弹药 / 移速 / 蓄力时间 / 冷却缩减 */
    data class FireRateMul(val pct: Double) : AffixOp

    data class FlatAmmo(val value: Int) : AffixOp

    data class AmmoMod(val pct: Double, val isMultiplicative: Boolean = false, val infiniteAmmo: Boolean = false) : AffixOp

    data class MoveSpeedAdd(val pct: Double) : AffixOp

    data class ChargeTimeReduce(val pct: Double) : AffixOp

    data class CooldownReduce(val pct: Double) : AffixOp

    /** 14. 异常施加 & 虚拟状态识别光环（幻梦境 11 种虚拟异常 / 魂引虚拟减速） */
    data class ApplyStatus(val status: StatusType, val chancePct: Double, val durationTicks: Int, val stacks: Int = 1) : AffixOp

    data class VirtualStatusAura(val statuses: Set<StatusType>) : AffixOp

    /** 15. 特殊伤害旁路（真伤 / 比例扣血 / 派生间伤 / 斩杀） */
    data class ExtraTrueDmg(val flatValue: Double, val perTargetStatus: Boolean = false, val maxStatusCount: Int = 10) : AffixOp

    data class ExtraPercentHp(val pct: Double, val ofMaxHp: Boolean = false) : AffixOp

    data class ExtraProcDmg(
        val element: ElementType,
        val form: DamageForm,
        val atkPct: Double,
        val hits: Int = 1,
    ) : AffixOp

    data class ExecuteThreshold(val hpPct: Double, val normalAndEliteOnly: Boolean = true, val bypassLimits: Boolean = true) : AffixOp

    /** 16. 防御与续航 */
    data class MitigationNegMul(val pct: Double) : AffixOp

    data class FlatBlockAdd(val value: Int) : AffixOp

    data class EvadeAdd(val pct: Double) : AffixOp

    data class LifestealAdd(val pct: Double) : AffixOp

    data class StatusImmunity(val enabled: Boolean = true) : AffixOp

    /** 17. 首用单核锁定（尤姆·卡克斯：锁定首武器/首属性，其余大幅惩罚） */
    data class FirstUseLock(
        val firstWepAtkPct: Double,
        val firstWepRatePct: Double,
        val otherWepRatePenaltyPct: Double,
        val firstElemDmgPct: Double,
        val otherElemPenaltyPct: Double,
    ) : AffixOp

    /** 18. 可复用命名特殊机制插件（夜光杯自动喷雾 / 欲求之镰损血斩杀 / 伦道夫SAN / 天之幼子刻印 / 纯澈圣梦双态等） */
    data class MechanicHook(val mechanicId: String, val params: Map<String, String> = emptyMap()) : AffixOp

    /** 19. 0-100 SAN 值三段动态结算（高SAN闪避减伤 / 低SAN独立全伤 / SAN=0疯狂倍率判定） */
    data class SanState(
        val highThreshold: Double = 60.0,
        val highEvadeMinPct: Double = 20.0,
        val highEvadeMaxPct: Double = 60.0,
        val highMitMinPct: Double = 25.0,
        val highMitMaxPct: Double = 55.0,
        val lowDmgMinPct: Double = 80.0,
        val lowDmgMaxPct: Double = 375.0,
        val madnessBaseDmgPct: Double = 400.0,
        val madnessMinMul: Double = 0.01,
        val madnessMaxMul: Double = 18908.2,
    ) : AffixOp
}

/** 一条完整的声明式词条（支持条件契约、叠层上限与破契反噬） */
data class AffixEntry(
    val id: String,
    val label: String,
    val op: AffixOp,
    val conditions: List<AffixCondition> = emptyList(),
    val onFail: ContractFailAction = ContractFailAction.DISABLE,
    val failPenaltyOp: AffixOp? = null,
    val activeWhenSubSet: Boolean = false,
)
