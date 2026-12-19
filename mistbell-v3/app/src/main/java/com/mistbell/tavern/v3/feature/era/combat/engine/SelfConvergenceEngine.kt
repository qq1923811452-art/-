@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import com.mistbell.tavern.v3.feature.era.combat.model.ElementType
import com.mistbell.tavern.v3.feature.era.combat.model.EliteSkill
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.StatusType
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponDef
import kotlin.math.pow

/** 激活的单个【同源收束】共鸣组快照 */
data class ActiveVariantGroup(
    val groupId: String,
    val displayName: String,
    val memberIds: List<Int>,
    val multiplier: Double,
)

/** 全部【同源收束】几何级数共鸣汇算结果 */
data class VariantResonanceResult(
    val totalMultiplier: Double = 1.0,
    val activeGroups: List<ActiveVariantGroup> = emptyList(),
)

/** 同伴携行特殊机制与词条汇总（覆盖 BLACK SOULS / 原神 / 龙族 / 尤格等高维机制） */
data class CompanionSupportAggregate(
    val critRateAdd: Double = 0.0,
    val critDmgAdd: Double = 0.0,
    val fireRateMulPct: Double = 0.0,
    val moveSpeedPct: Double = 0.0,
    val evadePct: Double = 0.0,
    val lifestealPct: Double = 0.0,
    val cdReducePct: Double = 0.0,
    val mitigationPct: Double = 0.0,
    val elemAddAllPct: Double = 0.0,
    val extraHits: Int = 0,
    val actionAdvanceTicks: Int = 0,
    val mulBuckets: Map<String, Double> = emptyMap(),
    val extraTrueDmgs: List<AffixOp.ExtraTrueDmg> = emptyList(),
    val extraPercentHps: List<AffixOp.ExtraPercentHp> = emptyList(),
    val onHitStatuses: List<AffixOp.ApplyStatus> = emptyList(),
    val onHitVulns: List<AffixOp.VulnBucket> = emptyList(),
    val statusImmune: Boolean = false,
    val hasDirectDeath: Boolean = false,
    val hasMirrorPupilCopy: Boolean = false,
    val hasMirrorReflect: Boolean = false,
    val hasDeathImmunityOnce: Boolean = false,
    val dualFormDisplayName: String? = null,
)

/** 6★/7★ 尤格·索托斯实时聚合继承快照（供 AffixRuleEngine / EquipmentStatAggregator / UI 共享单一真源） */
data class YogConvergenceSnapshot(
    val isSevenStar: Boolean,
    val rawWeapon: WeaponDef,
    val resolvedWeapon: WeaponDef,
    val convergedElements: Set<ElementType>,
    val effectiveHitCount: Int,
    val primaryAtkSourceName: String? = null,
    val primaryAtkSourceId: String? = null,
    val primaryAtkInherited: BigSci? = null,
    val primaryElementInherited: ElementType? = null,
    val secondaryRateAmmoSourceName: String? = null,
    val secondaryRateAmmoSourceId: String? = null,
    val secondaryFireRateInherited: Double? = null,
    val secondaryAmmoInherited: Int? = null,
    val allSourceWeaponNames: List<String> = emptyList(),
    val hasSilverKeyResonance: Boolean = false,
    val multiElementBonusPct: Double = 0.0,
)

/** 单名角色在战斗引擎中实装的携行数值摘要（供角色面板基于代码事实生成实装标签）。 */
data class CompanionCombatEffectSummary(
    val charaId: Int,
    val formulas: List<String>,
    val shortBadge: String,
    val variantGroupName: String?,
    val dualFormLabel: String?,
)

/**
 * 【时空收束·自身收束】同源羁绊共鸣 + 携行特殊机制引擎：
 * - 同位体映射组（VariantGroupId）：多版本同台触发 2^(k-1) 几何级数独立共鸣乘区；
 * - 携行支援词条：直死（若娜瓦/绘梨衣）、拉条（伊斯塔露/苏恩曦/多萝西）、
 *   双形态坍缩（夏弥/爱丽丝/芙宁娜/白王/尤格）、镜瞳复制（零）、魔镜反射（白雪）等。
 */
object SelfConvergenceEngine {
    private const val VARIANT_GEO_BASE = 2.0
    private const val MAX_VARIANT_MUL = 1_000_000.0
    private const val MIRROR_PUPIL_MIN_PCT = 120.0

    private data class VariantGroupMeta(
        val groupId: String,
        val displayName: String,
    )

    private val CHARA_TO_VARIANT_GROUP: Map<Int, VariantGroupMeta> =
        mapOf(
            // 雷电同位体：崩2芽衣 / 星铁黄泉 / 原神雷电将军
            2 to VariantGroupMeta("raiden", "雷电同源"),
            2221 to VariantGroupMeta("raiden", "雷电同源"),
            2406 to VariantGroupMeta("raiden", "雷电同源"),
            // 布洛妮娅同位体：崩2布洛妮娅 / 星铁布洛妮娅 / 星铁银狼
            3 to VariantGroupMeta("bronya", "银狼布洛妮娅同源"),
            2211 to VariantGroupMeta("bronya", "银狼布洛妮娅同源"),
            2208 to VariantGroupMeta("bronya", "银狼布洛妮娅同源"),
            // 希儿同位体：崩2希儿 / 星铁希儿
            4 to VariantGroupMeta("seele", "量子希儿同源"),
            2212 to VariantGroupMeta("seele", "量子希儿同源"),
            // 烈焰红发同位体：崩2姬子 / 星铁姬子 / 原神玛薇卡
            2101 to VariantGroupMeta("himeko", "焚炎烈阳同源"),
            2206 to VariantGroupMeta("himeko", "焚炎烈阳同源"),
            2408 to VariantGroupMeta("himeko", "焚炎烈阳同源"),
            // 圣女贞德同位体：型月贞德 / 黑贞 / 梅塔特隆贞德 / 黑魂贞德
            2002 to VariantGroupMeta("jeanne", "圣女贞德同源"),
            2024 to VariantGroupMeta("jeanne", "圣女贞德同源"),
            2058 to VariantGroupMeta("jeanne", "圣女贞德同源"),
            2304 to VariantGroupMeta("jeanne", "圣女贞德同源"),
            // 爱丽丝同位体：东方爱丽丝 / BLACK SOULS 爱丽丝
            1907 to VariantGroupMeta("alice", "仙境爱丽丝同源"),
            2301 to VariantGroupMeta("alice", "仙境爱丽丝同源"),
            // 世界树草神同源：大慈树王 / 纳西妲
            2401 to VariantGroupMeta("rukka_nahida", "世界树草神同源"),
            2404 to VariantGroupMeta("rukka_nahida", "世界树草神同源"),
            // 死之权能同源：星铁遐蝶 / 死之执政若娜瓦 / 上杉绘梨衣
            2203 to VariantGroupMeta("death_authority", "死之权能同源"),
            2402 to VariantGroupMeta("death_authority", "死之权能同源"),
            2502 to VariantGroupMeta("death_authority", "死之权能同源"),
            // 至高龙王同源：夏弥（大地与山之王） / 白王·伊邪那美
            2501 to VariantGroupMeta("dragon_monarch", "至高龙神同源"),
            2510 to VariantGroupMeta("dragon_monarch", "至高龙神同源"),
            // 门与观测者同源：玩家观测者 / 尤格·索托斯
            0 to VariantGroupMeta("yog_origin", "门与观测者同源"),
            2131 to VariantGroupMeta("yog_origin", "门与观测者同源"),
        )

    private val DUAL_FORM_COMPANION_LABELS: Map<Int, String> =
        mapOf(
            2501 to "大地与山之王·耶梦加得",
            2301 to "梦境之主·爱丽丝",
            2407 to "水神·芙卡洛斯",
            2510 to "至高白王·伊邪那美",
            2131 to "渎白之渊·尤格·索托斯",
        )

    fun variantGroupOf(charaId: Int): String? = CHARA_TO_VARIANT_GROUP[charaId]?.groupId

    fun variantGroupDisplayNameOf(charaId: Int): String? = CHARA_TO_VARIANT_GROUP[charaId]?.displayName

    /** 基于战斗引擎真实实现，查询指定角色 ID 是否已实装携行/共鸣/双态战斗数值及精确明细。 */
    fun describeCompanionCombatEffects(charaId: Int): CompanionCombatEffectSummary? {
        val formulas = ArrayList<String>()
        val badges = ArrayList<String>()
        when (charaId) {
            1 -> {
                formulas += "暴击率 +15%、附加真实伤害 +2500"
                badges += "暴率+15%/真伤+2500"
            }
            2 -> {
                formulas += "切套冷却由 8.0s 缩减至 3.0s"
                badges += "切套CD→3s"
            }
            3 -> {
                formulas += "狙击/火箭/放置武器载弹量 +30%"
                badges += "重武载弹+30%"
            }
            5 -> {
                formulas += "技能冷却缩减 +15%"
                badges += "减CD+15%"
            }
            2131 -> {
                formulas += "暴击率 +35%、独立乘区(yog_companion_gate) +150%、35% 概率施加恐慌"
                badges += "独立+150%/暴率+35%"
            }
        }
        val sup = evaluateCompanionSupports(setOf(charaId))
        if (sup.mulBuckets.isNotEmpty()) {
            val totalBucket = sup.mulBuckets.values.sum().toInt()
            sup.mulBuckets.forEach { (k, v) -> formulas += "独立乘区($k) +${v.toInt()}%" }
            badges += "独立+$totalBucket%"
        }
        if (sup.critRateAdd > 0.0) {
            formulas += "暴击率 +${sup.critRateAdd.toInt()}%"
            badges += "暴率+${sup.critRateAdd.toInt()}%"
        }
        if (sup.critDmgAdd > 0.0) {
            formulas += "暴击伤害 +${sup.critDmgAdd.toInt()}%"
            badges += "暴伤+${sup.critDmgAdd.toInt()}%"
        }
        if (sup.elemAddAllPct > 0.0) {
            formulas += "全属性/元素伤害加算 +${sup.elemAddAllPct.toInt()}%"
            badges += "全属+${sup.elemAddAllPct.toInt()}%"
        }
        if (sup.fireRateMulPct > 0.0) formulas += "攻速 +${sup.fireRateMulPct.toInt()}%"
        if (sup.moveSpeedPct > 0.0) formulas += "移速 +${sup.moveSpeedPct.toInt()}%"
        if (sup.evadePct > 0.0) formulas += "闪避率 +${sup.evadePct.toInt()}%"
        if (sup.mitigationPct > 0.0) formulas += "全伤减免 +${sup.mitigationPct.toInt()}%"
        if (sup.lifestealPct > 0.0) formulas += "吸血 +${sup.lifestealPct.toInt()}%"
        if (sup.cdReducePct > 0.0) formulas += "冷却缩减 +${sup.cdReducePct.toInt()}%"
        if (sup.extraHits > 0) formulas += "额外追击段数 +${sup.extraHits}"
        if (sup.actionAdvanceTicks > 0) {
            formulas += "时流拉条：全冷却缩减 ${sup.actionAdvanceTicks / 10.0}s"
            badges += "拉条-${sup.actionAdvanceTicks / 10.0}s"
        }
        sup.extraTrueDmgs.forEach { td ->
            formulas +=
                if (td.perTargetStatus) {
                    "敌方每种异常附加 +${td.flatValue.toInt()} 真伤（上限 ${td.maxStatusCount} 种）"
                } else {
                    "附加真实伤害 +${td.flatValue.toInt()}"
                }
        }
        sup.extraPercentHps.forEach { ph ->
            formulas += "附加比例真伤 ${ph.pct}%（${if (ph.ofMaxHp) "最大生命" else "当前生命"}）"
        }
        sup.onHitVulns.forEach { v -> formulas += "命中施加独立易伤(${v.bucket}) +${v.pct.toInt()}%" }
        sup.onHitStatuses.forEach { st -> formulas += "命中 ${st.chancePct.toInt()}% 施加异常 ${st.status.name}" }
        if (sup.statusImmune) {
            formulas += "常驻全异常免疫"
            badges += "免异常"
        }
        if (sup.hasDirectDeath) {
            formulas += "直死裁定：普通/精英 100% 斩杀并抹除 BOSS 根性/复活"
            badges += "直死破根性"
        }
        if (sup.hasMirrorPupilCopy) {
            formulas += "言灵·镜瞳：复刻当前构筑最高独立乘区桶（保底 +120%）"
            badges += "镜瞳复刻≥+120%"
        }
        if (sup.hasMirrorReflect) {
            formulas += "魔镜反射：免疫敌方【反射】并反伤 50,000 真实伤害"
            badges += "魔镜反伤"
        }
        if (sup.hasDeathImmunityOnce) {
            formulas += "致命免死 1 次（保留 30% 最大生命）"
            badges += "免死1次"
        }
        val variantName = CHARA_TO_VARIANT_GROUP[charaId]?.displayName
        val dualLabel = DUAL_FORM_COMPANION_LABELS[charaId]
        if (variantName != null) {
            formulas += "同源收束组【$variantName】：与同组角色同台激活 2^(k-1) 几何独立乘区"
        }
        if (dualLabel != null) {
            formulas += "双形态坍缩【$dualLabel】：战中零成本切换巅峰态（+150% 独立全伤、+150% 暴伤、无视常规护盾）"
        }
        if (formulas.isEmpty()) return null
        val shortBadge =
            badges.take(2).joinToString(" · ")
                .ifEmpty { variantName?.let { "$it ×2^(k-1)" } ?: "携行生效" }
        return CompanionCombatEffectSummary(
            charaId = charaId,
            formulas = formulas,
            shortBadge = shortBadge,
            variantGroupName = variantName,
            dualFormLabel = dualLabel,
        )
    }

    /**
     * 计算【同源收束】几何级数共鸣乘区：
     * - 同一映射组内每同时出战 k>=2 名同位体，激活 2^(k-1) 独立倍率；
     * - 多个同位体组同时激活时相互累乘。
     */
    fun evaluateVariantResonance(
        partyCharaIds: Set<Int>,
        includePlayerOrigin: Boolean = false,
    ): VariantResonanceResult {
        val ids = if (includePlayerOrigin) partyCharaIds + 0 else partyCharaIds
        val grouped = LinkedHashMap<VariantGroupMeta, MutableList<Int>>()
        for (cid in ids) {
            val meta = CHARA_TO_VARIANT_GROUP[cid] ?: continue
            grouped.getOrPut(meta) { ArrayList() }.add(cid)
        }
        val active = ArrayList<ActiveVariantGroup>()
        var total = 1.0
        for ((meta, members) in grouped) {
            if (members.size >= 2) {
                val mul = VARIANT_GEO_BASE.pow((members.size - 1).toDouble())
                total = (total * mul).coerceAtMost(MAX_VARIANT_MUL)
                active += ActiveVariantGroup(meta.groupId, meta.displayName, members.sorted(), mul)
            }
        }
        return VariantResonanceResult(totalMultiplier = total, activeGroups = active)
    }

    /** 汇总出战/携行同伴带来的全部携行词条与特殊战斗机制 */
    fun evaluateCompanionSupports(companionIds: Set<Int>): CompanionSupportAggregate {
        if (companionIds.isEmpty()) return CompanionSupportAggregate()

        var critRateAdd = 0.0
        var critDmgAdd = 0.0
        var fireRateMulPct = 0.0
        var moveSpeedPct = 0.0
        var evadePct = 0.0
        var lifestealPct = 0.0
        var cdReducePct = 0.0
        var mitigationPct = 0.0
        var elemAddAllPct = 0.0
        var extraHits = 0
        var actionAdvanceTicks = 0
        val mulBuckets = LinkedHashMap<String, Double>()
        val extraTrueDmgs = ArrayList<AffixOp.ExtraTrueDmg>()
        val extraPercentHps = ArrayList<AffixOp.ExtraPercentHp>()
        val onHitStatuses = ArrayList<AffixOp.ApplyStatus>()
        val onHitVulns = ArrayList<AffixOp.VulnBucket>()
        var statusImmune = false
        var hasDirectDeath = false
        var hasMirrorPupilCopy = false
        var hasMirrorReflect = false
        var hasDeathImmunityOnce = false
        var dualFormDisplayName: String? = null

        fun addBucket(
            key: String,
            pct: Double,
        ) {
            mulBuckets[key] = (mulBuckets[key] ?: 0.0) + pct
        }

        for (cid in companionIds) {
            DUAL_FORM_COMPANION_LABELS[cid]?.let { label ->
                if (dualFormDisplayName == null) dualFormDisplayName = label
            }
            when (cid) {
                // ---------- BLACK SOULS (2301..2312) ----------
                2301 -> { // 爱丽丝：梦境改写 + 双形态
                    addBucket("bs_alice_dream", 140.0)
                    critDmgAdd += 80.0
                }
                2302 -> { // 普利凯特：篝火庇护（回血+免死一次）
                    lifestealPct += 6.0
                    mitigationPct += 15.0
                    hasDeathImmunityOnce = true
                }
                2303 -> { // 小红帽：猎杀时刻（暴击+流血）
                    critRateAdd += 45.0
                    critDmgAdd += 90.0
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.BLEED, 80.0, 60)
                }
                2304 -> { // 贞德：圣火壁垒（减伤+灼烧）
                    mitigationPct += 25.0
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.BURN, 100.0, 60)
                }
                2305 -> { // 诺德：精神污染（恐慌+诅咒）
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.PANIC, 75.0, 60)
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.CURSE, 100.0, 60)
                }
                2306 -> { // 玛丽·安：空间折叠（减CD+攻速）
                    cdReducePct += 20.0
                    fireRateMulPct += 35.0
                }
                2307 -> { // 维多利亚：王权鼓舞（全伤独立乘区）
                    addBucket("bs_victoria_royal", 110.0)
                    fireRateMulPct += 25.0
                }
                2308 -> { // 多萝西：奥兹飓风（拉条+移速+段数）
                    moveSpeedPct += 45.0
                    actionAdvanceTicks += 10
                    extraHits += 1
                }
                2309 -> { // 白雪公主：魔镜反射（反弹反震+剧毒）
                    hasMirrorReflect = true
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.POISON, 100.0, 60)
                }
                2310 -> { // 梅贝尔：全知解析（易伤+暴击）
                    critRateAdd += 35.0
                    onHitVulns += AffixOp.VulnBucket("bs_mabel_omniscience", 150.0, 60)
                }
                2311 -> { // 温蒂：永无乡结界（免控+吸血）
                    statusImmune = true
                    lifestealPct += 5.0
                }
                2312 -> { // 柴郡猫：虚实隐匿（闪避+暴伤）
                    evadePct += 35.0
                    critRateAdd += 30.0
                    critDmgAdd += 100.0
                }

                // ---------- 原神 (2401..2410) ----------
                2401 -> { // 大慈树王：世界树复苏（回血+独立全伤）
                    lifestealPct += 8.0
                    addBucket("gi_irminsul_revive", 140.0)
                }
                2402 -> { // 死之执政·若娜瓦：死亡宣告（直死+破根性复活+比例真伤）
                    hasDirectDeath = true
                    extraPercentHps += AffixOp.ExtraPercentHp(6.0, ofMaxHp = true)
                    extraTrueDmgs += AffixOp.ExtraTrueDmg(80_000.0)
                }
                2403 -> { // 时间执政·伊斯塔露：时之回响（强力拉条+减CD+追加段数）
                    actionAdvanceTicks += 15
                    cdReducePct += 25.0
                    fireRateMulPct += 50.0
                    extraHits += 1
                }
                2404 -> { // 纳西妲：蕴种印传导（元素伤+异常真伤）
                    elemAddAllPct += 240.0
                    extraTrueDmgs += AffixOp.ExtraTrueDmg(8_000.0, perTargetStatus = true, maxStatusCount = 10)
                }
                2405 -> { // 哥伦比娅：深渊圣歌（多异常+易伤）
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.PANIC, 65.0, 60)
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.FROSTBITE, 100.0, 60)
                    onHitVulns += AffixOp.VulnBucket("gi_columbina_hymn", 180.0, 60)
                }
                2406 -> { // 雷电将军：无想一刀（暴伤+独立雷斩）
                    addBucket("gi_raiden_musou", 160.0)
                    critDmgAdd += 120.0
                }
                2407 -> { // 芙卡洛斯/芙宁娜：普世欢腾（独立全伤+双形态）
                    addBucket("gi_furina_fanfare", 150.0)
                    lifestealPct += 6.0
                }
                2408 -> { // 玛薇卡：不熄圣火（灼烧+火伤爆伤）
                    elemAddAllPct += 200.0
                    critDmgAdd += 110.0
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.BURN, 100.0, 80)
                }
                2409 -> { // 丝柯克：吞星剑技（真伤+高暴率）
                    critRateAdd += 40.0
                    extraTrueDmgs += AffixOp.ExtraTrueDmg(95_000.0)
                }
                2410 -> { // 莱茵多特（黄金）：原初创生（全维独立乘区）
                    addBucket("gi_rhinedottir_genesis", 175.0)
                    critRateAdd += 25.0
                    critDmgAdd += 90.0
                }

                // ---------- 龙族 (2501..2510) ----------
                2501 -> { // 夏弥：君焰与大地崩裂（灼烧+独立乘区+双形态）
                    addBucket("dr_xiami_monarch", 165.0)
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.BURN, 100.0, 80)
                }
                2502 -> { // 上杉绘梨衣：言灵·审判（直死+破根性复活+高额真伤）
                    hasDirectDeath = true
                    extraPercentHps += AffixOp.ExtraPercentHp(6.0, ofMaxHp = true)
                    extraTrueDmgs += AffixOp.ExtraTrueDmg(100_000.0)
                }
                2503 -> { // 诺诺：深度侧写（高暴率+弱点易伤）
                    critRateAdd += 65.0
                    onHitVulns += AffixOp.VulnBucket("dr_nono_profile", 140.0, 60)
                }
                2504 -> { // 零：言灵·镜瞳（复制最高独立词条+镜影追击）
                    hasMirrorPupilCopy = true
                    extraHits += 1
                }
                2505 -> { // 酒德麻衣：言灵·冥照（高闪避+暴伤）
                    evadePct += 40.0
                    critDmgAdd += 130.0
                    fireRateMulPct += 30.0
                }
                2506 -> { // 苏恩曦：言灵·天演（强力拉条+减CD+追加段数）
                    actionAdvanceTicks += 15
                    cdReducePct += 25.0
                    extraHits += 1
                }
                2507 -> { // 苏茜：言灵·剑御（高频多段+真伤）
                    fireRateMulPct += 45.0
                    extraHits += 2
                    extraTrueDmgs += AffixOp.ExtraTrueDmg(40_000.0)
                }
                2508 -> { // 樱井小暮：言灵·阴流（吸血+易伤）
                    lifestealPct += 10.0
                    onHitVulns += AffixOp.VulnBucket("dr_sakurai_yin", 130.0, 60)
                }
                2509 -> { // 矢吹樱：樱花替身（免死一次+闪避暴击）
                    hasDeathImmunityOnce = true
                    evadePct += 25.0
                    critRateAdd += 30.0
                }
                2510 -> { // 白王·伊邪那美：精神权能（多异常+独立乘区+双形态）
                    addBucket("dr_white_king_psyche", 180.0)
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.PANIC, 80.0, 60)
                    onHitStatuses += AffixOp.ApplyStatus(StatusType.VULNERABLE, 100.0, 60)
                }
            }
        }

        return CompanionSupportAggregate(
            critRateAdd = critRateAdd,
            critDmgAdd = critDmgAdd,
            fireRateMulPct = fireRateMulPct,
            moveSpeedPct = moveSpeedPct,
            evadePct = evadePct,
            lifestealPct = lifestealPct,
            cdReducePct = cdReducePct,
            mitigationPct = mitigationPct,
            elemAddAllPct = elemAddAllPct,
            extraHits = extraHits,
            actionAdvanceTicks = actionAdvanceTicks,
            mulBuckets = mulBuckets,
            extraTrueDmgs = extraTrueDmgs,
            extraPercentHps = extraPercentHps,
            onHitStatuses = onHitStatuses,
            onHitVulns = onHitVulns,
            statusImmune = statusImmune,
            hasDirectDeath = hasDirectDeath,
            hasMirrorPupilCopy = hasMirrorPupilCopy,
            hasMirrorReflect = hasMirrorReflect,
            hasDeathImmunityOnce = hasDeathImmunityOnce,
            dualFormDisplayName = dualFormDisplayName,
        )
    }

    /** 镜瞳复制：取当前构筑独立桶中最高乘区值（保底 +120%）进行镜像复刻 */
    fun computeMirrorPupilCopyPct(existingMulBuckets: Map<String, Double>): Double {
        val highest = existingMulBuckets.values.maxOrNull() ?: 0.0
        return highest.coerceAtLeast(MIRROR_PUPIL_MIN_PCT)
    }

    /**
     * 解析 6★/7★ 尤格·索托斯的完整聚合继承快照（供引擎结算与 UI 详情共用单一真源）：
     * - 6★：继承同套其余武器中顺位第 1 件的攻击属性与攻击力、第 2 件的攻速与载弹量，发射 3 颗穿透能量球；
     * - 7★：继承同套其余所有武器的攻击属性集合，于自身 7★ 白值之上叠加 120% 攻击/攻速/载弹之和，
     *   每聚合 1 种属性额外提供 +120% 独立全伤并轨入乘区，发射「属性数×弹道数」颗穿透能量球。
     */
    fun resolveYogConvergenceSnapshot(
        raw: WeaponDef,
        slotIds: List<String?>,
        activeSlot: Int,
        catalog: GearCatalog,
    ): YogConvergenceSnapshot? {
        val isYog6 = "yog_converge_6star" in raw.mechanicIds
        val isYog7 = "yog_converge_7star" in raw.mechanicIds
        if (!isYog6 && !isYog7) return null

        val effectiveActiveSlot =
            if (activeSlot in slotIds.indices) {
                activeSlot
            } else {
                slotIds.indexOfFirst { id ->
                    id != null && GearCatalogLoader.resolveWeapon(catalog, id)?.id == raw.id
                }
            }
        val others =
            slotIds.mapIndexedNotNull { idx, id ->
                if (idx == effectiveActiveSlot || id.isNullOrBlank()) {
                    null
                } else {
                    catalog.weapons[id] ?: GearCatalogLoader.resolveWeapon(catalog, id)
                }
            }
        val hasSilverKey = others.any { it.id == "ggz_2886" || "门之匙" in it.subTags }

        if (others.isEmpty()) {
            val baseElems = linkedSetOf(raw.element)
            val baseMultiBonus = if (isYog7) baseElems.size * 120.0 else 0.0
            return YogConvergenceSnapshot(
                isSevenStar = isYog7,
                rawWeapon = raw,
                resolvedWeapon = raw,
                convergedElements = baseElems,
                effectiveHitCount = if (isYog7) baseElems.size * raw.hitCount else raw.hitCount,
                allSourceWeaponNames = emptyList(),
                hasSilverKeyResonance = false,
                multiElementBonusPct = baseMultiBonus,
            )
        }

        if (isYog6) {
            val first = others[0]
            val second = others.getOrElse(1) { first }
            val inheritedElem = if (first.element != ElementType.NONE) first.element else raw.element
            val inheritedAtk = if (first.baseAtk.isPositive) first.baseAtk else raw.baseAtk
            val inheritedRate = second.fireRate.coerceAtLeast(raw.fireRate)
            val inheritedAmmo = if (second.ammo > 0) second.ammo else raw.ammo
            val resolved =
                raw.copy(
                    element = inheritedElem,
                    baseAtk = inheritedAtk,
                    fireRate = inheritedRate,
                    ammo = inheritedAmmo,
                )
            return YogConvergenceSnapshot(
                isSevenStar = false,
                rawWeapon = raw,
                resolvedWeapon = resolved,
                convergedElements = setOf(inheritedElem),
                effectiveHitCount = resolved.hitCount,
                primaryAtkSourceName = first.name,
                primaryAtkSourceId = first.id,
                primaryAtkInherited = inheritedAtk,
                primaryElementInherited = inheritedElem,
                secondaryRateAmmoSourceName = second.name,
                secondaryRateAmmoSourceId = second.id,
                secondaryFireRateInherited = inheritedRate,
                secondaryAmmoInherited = inheritedAmmo,
                allSourceWeaponNames = others.map { it.name },
                hasSilverKeyResonance = hasSilverKey,
                multiElementBonusPct = 0.0,
            )
        }

        val elemSet =
            others.map { it.element }
                .filter { it != ElementType.NONE }
                .toCollection(LinkedHashSet())
                .ifEmpty { linkedSetOf(raw.element) }
        var sumAtk = BigSci.ZERO
        var sumRate = 0.0
        var sumAmmo = 0
        for (o in others) {
            sumAtk += o.baseAtk
            sumRate += o.fireRate
            if (o.ammo > 0) sumAmmo += o.ammo
        }
        val atk120 = if (sumAtk.isPositive) raw.baseAtk + (sumAtk * 1.2) else raw.baseAtk
        val rate120 = (raw.fireRate + sumRate * 1.2).coerceAtLeast(raw.fireRate)
        val ammo120 =
            if (sumAmmo > 0) {
                (raw.ammo.coerceAtLeast(0) + (sumAmmo * 1.2).toInt()).coerceAtLeast(1)
            } else {
                raw.ammo
            }
        val resolved =
            raw.copy(
                element = elemSet.first(),
                baseAtk = atk120,
                fireRate = rate120,
                ammo = ammo120,
            )
        val orbCount = elemSet.size.coerceAtLeast(1) * raw.hitCount
        return YogConvergenceSnapshot(
            isSevenStar = true,
            rawWeapon = raw,
            resolvedWeapon = resolved,
            convergedElements = elemSet,
            effectiveHitCount = orbCount,
            primaryAtkSourceName = others.joinToString(" + ") { it.name },
            primaryAtkInherited = atk120,
            primaryElementInherited = elemSet.first(),
            secondaryRateAmmoSourceName = others.joinToString(" + ") { it.name },
            secondaryFireRateInherited = rate120,
            secondaryAmmoInherited = ammo120,
            allSourceWeaponNames = others.map { it.name },
            hasSilverKeyResonance = hasSilverKey,
            multiElementBonusPct = elemSet.size * 120.0,
        )
    }

    /**
     * 解析 6★/7★ 尤格·索托斯的聚合武器面板（聚合时空 / 原初收束 / 混沌泡影）：
     * 直接复用 resolveYogConvergenceSnapshot 确保引擎结算与界面快照完全一致。
     */
    fun resolveConvergedWeapon(
        raw: WeaponDef,
        slotIds: List<String?>,
        activeSlot: Int,
        catalog: GearCatalog,
    ): Triple<WeaponDef, Set<ElementType>, Int> {
        val snap =
            resolveYogConvergenceSnapshot(raw, slotIds, activeSlot, catalog)
                ?: return Triple(raw, setOf(raw.element), raw.hitCount)
        return Triple(snap.resolvedWeapon, snap.convergedElements, snap.effectiveHitCount)
    }

    /** 结算敌方归零血量时的根性/复活与直死抹除判定 */
    internal fun resolveLethalEnemyOutcome(
        session: CombatSession,
        logs: ArrayList<String>,
        reviveHpRatio: Double,
    ): Boolean {
        val bypassRevive = session.companionSupportSummary.hasDirectDeath
        val hasGuts = EliteSkill.GUTS in session.currentEnemy.eliteSkills
        val hasRevive = EliteSkill.REVIVE_ORB in session.currentEnemy.eliteSkills
        return when {
            !bypassRevive && hasGuts && !session.enemyGutsTriggered -> {
                session.enemyGutsTriggered = true
                session.enemyHp = BigSci.ONE
                logs += "▸ 敌方触发【根性】：强行锁住 1 点生命抵御了致命一击！"
                false
            }
            !bypassRevive && hasRevive && !session.enemyReviveTriggered -> {
                session.enemyReviveTriggered = true
                session.enemyHp = session.currentEnemy.maxHp * reviveHpRatio
                logs += "▸ 敌方触发【复活】：重塑躯体并恢复 50% 生命（${session.enemyHp.formatCn()}）！"
                false
            }
            else -> {
                if (bypassRevive && (hasGuts || hasRevive)) {
                    logs += "▸ 【直死裁定】抹除敌方【根性/复活】因果，直接终结目标！"
                }
                session.outcome = CombatOutcome.WIN
                logs += "▸ 【讨伐成功】已击败 ${session.currentEnemy.name}！"
                true
            }
        }
    }
}
