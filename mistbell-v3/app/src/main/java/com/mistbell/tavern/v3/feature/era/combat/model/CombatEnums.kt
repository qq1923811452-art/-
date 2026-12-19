package com.mistbell.tavern.v3.feature.era.combat.model

/** 6 具属性 + 无属性 + 诸天扩展法则层 */
enum class ElementType(
    val cnName: String,
    val isElemental: Boolean,
    val piercesNormalShield: Boolean,
) {
    PHYSICAL("物理", isElemental = false, piercesNormalShield = false),
    ICE("冰", isElemental = true, piercesNormalShield = true),
    FIRE("火", isElemental = true, piercesNormalShield = true),
    LIGHTNING("电", isElemental = true, piercesNormalShield = true),
    POISON("毒", isElemental = true, piercesNormalShield = true),
    ENERGY("能量", isElemental = true, piercesNormalShield = true),
    NONE("无属性", isElemental = false, piercesNormalShield = false),
    LAW("法则", isElemental = true, piercesNormalShield = true),
    ;

    /** 按崩2规则：爱神等技能判定中，无属性武器按物理计入 */
    fun countsAsPhysical(): Boolean = this == PHYSICAL || this == NONE

    companion object {
        fun fromCn(raw: String): ElementType =
            when (raw.trim()) {
                "物理" -> PHYSICAL
                "冰", "冰霜" -> ICE
                "火", "灼炎" -> FIRE
                "电", "雷", "雷电" -> LIGHTNING
                "毒", "毒素" -> POISON
                "能量", "秘能", "异能" -> ENERGY
                "法则", "诸天法则" -> LAW
                else -> NONE
            }
    }
}

/** 五大伤害结算形态 */
enum class DamageForm(val cnName: String) {
    DIRECT("直伤"),
    INDIRECT("间伤"),
    TRUE_DMG("真实"),
    PERCENT_HP("比例"),
    FIXED("固定"),
    ;

    companion object {
        fun fromCn(raw: String): DamageForm =
            when (raw.trim()) {
                "直伤", "直接伤害" -> DIRECT
                "间伤", "间接伤害", "持续", "附加" -> INDIRECT
                "真实", "真伤", "真实伤害" -> TRUE_DMG
                "比例", "百分比" -> PERCENT_HP
                "固定", "固定伤害" -> FIXED
                else -> DIRECT
            }
    }
}

/** 崩坏学园2 十大武器大类 */
enum class WeaponClass(val cnName: String) {
    PISTOL("手枪"),
    SHOTGUN("霰弹"),
    RIFLE("步枪"),
    SNIPER("狙击"),
    ROCKET("火箭"),
    MELEE("近战"),
    THROWN("投掷"),
    DEPLOY("放置"),
    SPRAY("喷雾"),
    SPECIAL("特殊"),
    ;

    companion object {
        fun fromCn(raw: String): WeaponClass {
            val s = raw.trim()
            return when {
                s.startsWith("手枪") || s.startsWith("手炮") -> PISTOL
                s.startsWith("霰弹") -> SHOTGUN
                s.startsWith("自动步枪") || s.startsWith("步枪") -> RIFLE
                s.startsWith("狙击") -> SNIPER
                s.startsWith("火箭") || s.startsWith("单兵火箭") -> ROCKET
                s.startsWith("近战") -> MELEE
                s.startsWith("投掷") -> THROWN
                s.startsWith("放置") -> DEPLOY
                s.startsWith("喷雾") -> SPRAY
                else -> SPECIAL
            }
        }
    }
}

enum class TriggerMode {
    MANUAL, // 手动发射/挥砍
    CHARGE, // 蓄力武器（狙击/弓/蓄力近战）
    AUTO_DEPLOY, // 放置类（炮台/人形/领域自动运作）
    AUTO_SPRAY, // 喷雾（可被夜光杯后台自动触发）
    TOGGLE_SPRAY, // 激活型喷雾（如纯澈圣梦）
}

enum class ShieldKind {
    NONE,
    BARRIER, // 耐久护盾（吃减伤与固定格挡，不防比例伤）
    COUNT, // 次数盾（单次免疫，不防比例伤）
}

/** 异常大类：严格对应互斥规则 */
enum class StatusGroup {
    CONTROL, // 强互斥：同一目标同时间仅存 1 种控制
    DEBUFF, // 脆弱↔软弱互斥；缓速合并；Boss免疫软弱与缓速
    DOT, // 完全共存，不受七色力场阻断
    MARK, // 特殊印记（如蜜雪/火焰铭刻/刻印/希露希露），不计常规异常
}

enum class StatusType(
    val cnName: String,
    val group: StatusGroup,
    val dotElement: ElementType? = null,
    val maxStacks: Int = 1,
    val priority: Int = 10,
) {
    // 控制类（强互斥）
    FREEZE("冰冻", StatusGroup.CONTROL, priority = 30),
    PARALYZE("麻痹", StatusGroup.CONTROL, priority = 20),
    ROOT("禁锢", StatusGroup.CONTROL, priority = 25),
    TIME_STOP("时停", StatusGroup.CONTROL, priority = 50),
    FLASH("闪光", StatusGroup.CONTROL, priority = 40), // 可覆盖麻痹
    BLIND("致盲", StatusGroup.CONTROL, priority = 15),
    PANIC("恐慌", StatusGroup.CONTROL, priority = 15),
    SHEEP("变羊", StatusGroup.CONTROL, priority = 35),

    // 减益类
    VULNERABLE("脆弱", StatusGroup.DEBUFF),
    WEAK("软弱", StatusGroup.DEBUFF),
    SLOW("减速", StatusGroup.DEBUFF),
    ELECTRIFIED("感电", StatusGroup.DEBUFF),
    CURSE("诅咒", StatusGroup.DEBUFF, maxStacks = 10),

    // DoT 类（完全共存）
    BURN("灼烧", StatusGroup.DOT, dotElement = ElementType.FIRE),
    BLEED("流血", StatusGroup.DOT, dotElement = ElementType.PHYSICAL),
    POISON("剧毒", StatusGroup.DOT, dotElement = ElementType.POISON, maxStacks = 20),
    FROSTBITE("冻伤", StatusGroup.DOT, dotElement = ElementType.ICE, maxStacks = 10),

    // 特殊标记类（不计入常规异常互斥）
    MARK_HONEY_SNOW("蜜雪", StatusGroup.MARK, maxStacks = 10),
    MARK_FLAME_ENGRAVE("火焰铭刻", StatusGroup.MARK, maxStacks = 20),
    MARK_IMPRINT("刻印", StatusGroup.MARK, maxStacks = 1),
    MARK_FEAR_FILL("焚恶填充", StatusGroup.MARK, maxStacks = 6),
    MARK_XILU("希露希露", StatusGroup.MARK, maxStacks = 1),
    ;

    companion object {
        fun fromCn(raw: String): StatusType? = entries.firstOrNull { it.cnName == raw.trim() }
    }
}

/** 敌方精英技能（制约无脑堆数值的核心门锁） */
enum class EliteSkill(val cnName: String) {
    HARMONY_FIELD("和谐力场"), // 仅物理有效
    CHAOS_FIELD("混沌力场"), // 免疫物理
    SHIELD_ICE("凝寒之盾"), // 需冰伤
    SHIELD_FIRE("灼热之盾"), // 需火伤
    SHIELD_LIGHTNING("雷棘之盾"), // 需电伤
    SHIELD_POISON("暗毒之盾"), // 需毒伤
    SHIELD_ENERGY("源能之盾"), // 需能量伤
    RAINBOW_FIELD("七色力场"), // 免疫常规控制与减益（不免疫DoT）
    DARK_FIELD("暗黑力场"), // 需目标处于负面异常才能造成全额伤害
    IRON_WALL("铁壁"), // 单次伤害硬上限
    CRYSTAL("结晶"), // 单次仅扣 1 血，逼出高频段数
    GUTS("根性"), // 间隔期内仅受 1 次伤
    HIGH_FREQ_BARRIER("高频结界"), // 连续攻击伤害递增衰减
    LOW_FREQ_BARRIER("低频结界"), // 不连续命中伤害极低
    NIGHTMARE_MEMORY("梦魇之记忆"), // 免疫首击并大幅减免该属性后续伤害
    TOUGH_SHELL("强韧外壳"), // 破壳前免疫伤害与异常
    REFLECT("反射"), // 闪烁期反击无视护盾的真伤
    REVIVE_ORB("复活"), // 死后化为结晶+根性黄球
    STEADY_WILL("定力"), // 被乱挂减速时触发高额减伤
    ;

    companion object {
        fun fromCn(raw: String): EliteSkill? = entries.firstOrNull { it.cnName == raw.trim() }
    }
}
