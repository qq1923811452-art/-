@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "NestedBlockDepth",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.*
import kotlin.math.floor
import kotlin.math.min

private data class SourcedAffixEntry(
    val entry: AffixEntry,
    val sourceSlotIdx: Int,
    val sourceIsHeld: Boolean,
    val sourceLabel: String,
)

/** 战斗/面板评估上下文 */
data class BuildEvalContext(
    val activeSetIsSub: Boolean = false,
    // 0=一号位, 1=二号位, 2=三号位
    val activeWeaponSlot: Int = 0,
    val isDualOutfitSnapshot: Boolean = false,
    val chargeTenthsSec: Int = 0,
    val firstWeaponIdUsed: String? = null,
    val firstElementUsed: ElementType? = null,
    val playerHpPct: Double = 100.0,
    val playerShieldPct: Double = 100.0,
    val activeStacksById: Map<String, Int> = emptyMap(),
    val targetStatusManager: StatusManager? = null,
    val hitFormOverride: DamageForm? = null,
    val companionIds: Set<Int> = emptySet(),
    val yogWaitStacksByWeaponId: Map<String, Int> = emptyMap(),
    val silverKeyCritActive: Boolean = false,
    /** 【时空收束·自身收束】觉醒标记（因果唯一性免疫异常、世界排斥归零） */
    val selfConvergence: Boolean = false,
    /** 观测者形态坍缩：true=巅峰坍缩形态，false=常态 */
    val collapseFormActive: Boolean = false,
    /** 当前 SAN 值（0..100，伦道夫·卡特等理智状态机实时驱动） */
    val sanValue: Double = SanStateMachine.DEFAULT_SAN,
    /** SAN=0 时上一次随机掷出的疯狂倍率（仅展示透传，不影响常规词条编译） */
    val lastSanMadnessMul: Double? = null,
)

/** 单个构筑评估后的透明快照（直接驱动 DamagePipeline 与 Compose 面板展示） */
data class CompiledBuildSnapshot(
    val weapon: WeaponDef,
    val flatAtk: Double,
    val atkPctBuckets: Map<String, Double>,
    val elemAddPct: Double,
    val mulBuckets: Map<String, Double>,
    val expMulFactor: BigSci,
    val finalMulFactor: BigSci,
    val critRatePct: Double,
    val critDmgPct: Double,
    val critRecalc: AffixOp.CritRecalc?,
    val fireRatePerSec: Double,
    val effectiveAmmo: Int,
    val extraAmmoPct: Double,
    val infiniteAmmo: Boolean,
    val moveSpeedPct: Double,
    val chargeReducePct: Double,
    val cooldownReducePct: Double,
    // 负乘后残余承伤系数，例如 0.299 = 70.1%减伤
    val mitigationFactor: Double,
    val flatBlock: Int,
    val evadePct: Double,
    val lifestealPct: Double,
    val statusImmune: Boolean,
    val virtualAuras: Set<StatusType>,
    val onHitApplyStatuses: List<AffixOp.ApplyStatus>,
    val onHitVulns: List<AffixOp.VulnBucket>,
    val onHitEnemyCritDmgVulns: List<AffixOp.EnemyCritDmgVuln>,
    val extraTrueDmgs: List<AffixOp.ExtraTrueDmg>,
    val extraPercentHps: List<AffixOp.ExtraPercentHp>,
    val extraProcs: List<AffixOp.ExtraProcDmg>,
    val executes: List<AffixOp.ExecuteThreshold>,
    val activeMechanics: Map<String, Map<String, String>>,
    val conflictsAndWarnings: List<String>,
    val convergedElements: Set<ElementType> = emptySet(),
    val effectiveHitCount: Int = weapon.hitCount,
    /** 【同源收束】几何级数共鸣乘区（同位体多版本同台联动） */
    val variantResonanceMul: Double = 1.0,
    val activeVariantGroups: List<String> = emptyList(),
    val companionExtraHits: Int = 0,
    val actionAdvanceTicks: Int = 0,
    val hasDirectDeath: Boolean = false,
    val hasMirrorReflect: Boolean = false,
    val hasDeathImmunityOnce: Boolean = false,
    /** 6★/7★ 尤格·索托斯实时继承快照 */
    val yogConvergence: YogConvergenceSnapshot? = null,
    /** 0-100 SAN 值实时状态机结算快照（伦道夫·卡特等） */
    val sanSnapshot: SanEvalSnapshot? = null,
)

/**
 * 声明式三阶段构筑编译器：
 * - Pass 1：收集全部生效词条（主备双套 + 唯一星灵 + 无限徽章 + 使魔 + 世界法则），算基础计数/弹药/暴率/暴伤/防御
 * - Pass 2：结算依赖动态面板的缩放原语（天蝎额外载弹累乘、海滨暴击累乘、蕾米娅暴率×暴伤、塞可/晨星暴率转爆伤）
 * - Pass 3：同名加算桶汇聚、同类超爆冲突失效判定与诊断报告生成
 */
object AffixRuleEngine {
    fun compileForWeapon(
        catalog: GearCatalog,
        loadout: LoadoutState,
        ctx: BuildEvalContext,
        worldRules: List<AffixEntry> = emptyList(),
    ): CompiledBuildSnapshot? {
        val activeSlots = if (ctx.activeSetIsSub) loadout.subSet else loadout.mainSet
        val activeWepId = activeSlots.weaponIds.getOrNull(ctx.activeWeaponSlot) ?: return null
        val rawWeapon = GearCatalogLoader.resolveWeapon(catalog, activeWepId) ?: return null
        return compileWithWeapon(catalog, loadout, ctx, rawWeapon, worldRules)
    }

    /** 在空武器槽场景下仅汇总服装/徽章/星灵/使魔/同伴/权柄被动（供总加成面板与防御结算复用）。 */
    fun compilePassiveSummary(
        catalog: GearCatalog,
        loadout: LoadoutState,
        ctx: BuildEvalContext = BuildEvalContext(),
        worldRules: List<AffixEntry> = emptyList(),
    ): CompiledBuildSnapshot {
        val probe =
            WeaponDef(
                id = "__passive_probe__",
                name = "空武器槽",
                weaponClass = WeaponClass.MELEE,
                element = ElementType.PHYSICAL,
                damageForm = DamageForm.DIRECT,
                baseAtk = BigSci.ZERO,
                skillPct = 100.0,
                hitCount = 1,
                ammo = -1,
                fireRate = 1.0,
                critRateBase = 0.0,
            )
        return compileWithWeapon(catalog, loadout, ctx, probe, worldRules)
    }

    private fun compileWithWeapon(
        catalog: GearCatalog,
        loadout: LoadoutState,
        ctx: BuildEvalContext,
        rawWeapon: WeaponDef,
        worldRules: List<AffixEntry>,
    ): CompiledBuildSnapshot {
        val activeSlots = if (ctx.activeSetIsSub) loadout.subSet else loadout.mainSet
        val subSlots = if (ctx.activeSetIsSub) loadout.mainSet else loadout.subSet

        val activeWeapons = activeSlots.weaponIds.mapNotNull { id -> GearCatalogLoader.resolveWeapon(catalog, id) }
        val yogConvergence =
            SelfConvergenceEngine.resolveYogConvergenceSnapshot(rawWeapon, activeSlots.weaponIds, ctx.activeWeaponSlot, catalog)
        val weapon = yogConvergence?.resolvedWeapon ?: rawWeapon
        val convergedElements = yogConvergence?.convergedElements ?: setOf(rawWeapon.element)
        val effectiveHitCount = yogConvergence?.effectiveHitCount ?: rawWeapon.hitCount
        val activeOutfit = GearCatalogLoader.resolveOutfit(catalog, activeSlots.outfitId)
        val subOutfit = GearCatalogLoader.resolveOutfit(catalog, subSlots.outfitId)
        val familiar = GearCatalogLoader.resolveFamiliar(catalog, loadout.familiarId)
        val warnings = ArrayList<String>()

        // 收集所有启用的徽章（严格校验空想星灵主轴唯一锁）
        val resolvedBadges = ArrayList<BadgeDef>()
        val seenUniqueIds = HashSet<String>()
        GearCatalogLoader.resolveBadge(catalog, loadout.starSpiritId)?.let {
            resolvedBadges += it
            seenUniqueIds += it.id
        }
        for (bid in loadout.activeBadgeIds) {
            val b = GearCatalogLoader.resolveBadge(catalog, bid) ?: continue
            if (b.isStarSpirit && b.id != loadout.starSpiritId) {
                warnings += "星灵主轴冲突：已锁定主轴，额外星灵【${b.name}】未生效"
                continue
            }
            if (b.isUnique && !seenUniqueIds.add(b.id)) {
                warnings += "唯一装备冲突：【${b.name}】重复佩戴，仅保留 1 枚"
                continue
            }
            resolvedBadges += b
        }

        val allGearIds = HashSet<String>()
        activeWeapons.forEach { allGearIds += it.id }
        activeOutfit?.let { allGearIds += it.id }
        subOutfit?.let { allGearIds += it.id }
        familiar?.let { allGearIds += it.id }
        resolvedBadges.forEach { allGearIds += it.id }

        // 统一携带来源槽位与手持状态，绝不在收集阶段用 0 暴率 / 0 弹药 / false 备套提前错杀词条
        val activeEntries = ArrayList<SourcedAffixEntry>()
        val mechanics = LinkedHashMap<String, Map<String, String>>()

        fun collectItem(
            entries: List<AffixEntry>,
            mechIds: List<String>,
            fromSubSet: Boolean,
            sourceTag: String,
        ) {
            mechIds.forEach { m -> mechanics.putIfAbsent(m, emptyMap()) }
            for (entry in entries) {
                if (fromSubSet && !entry.activeWhenSubSet) continue
                activeEntries +=
                    SourcedAffixEntry(
                        entry = entry.copy(id = "${sourceTag}_${entry.id}"),
                        sourceSlotIdx = ctx.activeWeaponSlot,
                        sourceIsHeld = true,
                        sourceLabel = sourceTag,
                    )
            }
        }

        // 主武器词条 + 场上非手持武器被动词条
        activeSlots.weaponIds.forEachIndexed { slotIdx, wid ->
            val w = GearCatalogLoader.resolveWeapon(catalog, wid) ?: return@forEachIndexed
            val isHeld = slotIdx == ctx.activeWeaponSlot
            for (entry in w.affixes) {
                activeEntries +=
                    SourcedAffixEntry(
                        entry = entry,
                        sourceSlotIdx = slotIdx,
                        sourceIsHeld = isHeld,
                        sourceLabel = w.name,
                    )
            }
            w.mechanicIds.forEach { m -> mechanics.putIfAbsent(m, emptyMap()) }
        }

        // 主服装 + 备服装（异名保留双服快照，同名退化加算）
        activeOutfit?.let { o ->
            collectItem(o.affixes, o.mechanicIds, fromSubSet = false, sourceTag = "out_m")
        }
        if (ctx.isDualOutfitSnapshot && subOutfit != null) {
            val isSameName = activeOutfit != null && subOutfit.id == activeOutfit.id
            if (isSameName) {
                warnings += "双套穿着同名服装【${subOutfit.name}】，技能强制退化为同池加算"
            }
            collectItem(subOutfit.affixes, subOutfit.mechanicIds, fromSubSet = false, sourceTag = if (isSameName) "out_m" else "out_s")
        }

        // 无限徽章池 + 使魔常驻 + 世界法则
        resolvedBadges.forEach { b ->
            collectItem(b.affixes, b.mechanicIds, fromSubSet = false, sourceTag = "bdg_${b.id}")
        }
        familiar?.let { f ->
            collectItem(f.passiveAffixes, f.mechanicIds, fromSubSet = false, sourceTag = "fam_${f.id}")
        }
        worldRules.forEach { rule ->
            val isNegativeWorldPenalty =
                ctx.selfConvergence && rule.op is AffixOp.FinalMul && rule.op.factor < 1.0
            if (!isNegativeWorldPenalty) {
                activeEntries +=
                    SourcedAffixEntry(
                        entry = rule,
                        sourceSlotIdx = ctx.activeWeaponSlot,
                        sourceIsHeld = true,
                        sourceLabel = "world_rule",
                    )
            }
        }

        // ---------------- Pass 1：基础统计、弹药、攻速、防御、初步暴击 ----------------
        var flatAtk = 0.0
        var elemAddPct = 0.0
        val atkBuckets = LinkedHashMap<String, Double>()
        val mulBuckets = LinkedHashMap<String, Double>()
        val sameNameAccumulator = LinkedHashMap<String, Double>()
        var finalMul = BigSci.ONE
        var ammoAddPct = 0.0
        var flatAmmoAdd = 0
        var ammoMulFactor = 1.0
        var infiniteAmmo = weapon.ammo < 0
        var critRateAdd = weapon.critRateBase
        var critRateMul = 1.0
        var critDmgAdd = 200.0
        var critDmgMul = 1.0
        var fireRateMul = 1.0
        var moveSpeedPct = activeOutfit?.moveSpeedBonusPct ?: 0.0
        var chargeReducePct = 0.0
        var cdReducePct = 0.0
        var mitRemain = 1.0 - ((activeOutfit?.mitigationPct ?: 0.0).coerceIn(0.0, 99.0) / 100.0)
        var flatBlock = activeOutfit?.flatBlock ?: 0
        var evadePct = 0.0
        var lifestealPct = 0.0
        var statusImmune = ctx.selfConvergence
        val virtualAuras = LinkedHashSet<StatusType>()
        val onHitStatuses = ArrayList<AffixOp.ApplyStatus>()
        val onHitVulns = ArrayList<AffixOp.VulnBucket>()
        val onHitCritVulns = ArrayList<AffixOp.EnemyCritDmgVuln>()
        val extraTrueDmgs = ArrayList<AffixOp.ExtraTrueDmg>()
        val extraPctHps = ArrayList<AffixOp.ExtraPercentHp>()
        val extraProcs = ArrayList<AffixOp.ExtraProcDmg>()
        val executes = ArrayList<AffixOp.ExecuteThreshold>()
        val critRecalcs = ArrayList<AffixOp.CritRecalc>()
        val pass2Entries = ArrayList<SourcedAffixEntry>()
        var sanStateConfig: AffixOp.SanState? = null

        // 同伴携行圣痕支援（轻量化绑定养成与战斗）
        if (1 in ctx.companionIds) { // 琪亚娜·彻甲弹
            critRateAdd += 15.0
            extraTrueDmgs += AffixOp.ExtraTrueDmg(2500.0)
        }
        if (3 in ctx.companionIds && weapon.weaponClass in setOf(WeaponClass.SNIPER, WeaponClass.ROCKET, WeaponClass.DEPLOY)) {
            ammoAddPct += 30.0
        }
        if (5 in ctx.companionIds) cdReducePct += 15.0
        if (2131 in ctx.companionIds) { // 尤格·索托斯（妻子）：门之主恐慌真伤与时空收束共鸣
            critRateAdd += 35.0
            mulBuckets["yog_companion_gate"] = (mulBuckets["yog_companion_gate"] ?: 0.0) + 150.0
            onHitStatuses += AffixOp.ApplyStatus(StatusType.PANIC, 35.0, 60)
        }
        if (ctx.silverKeyCritActive) {
            critRateAdd += 70.0
        }
        if (ctx.collapseFormActive) {
            critDmgAdd += 150.0
            mulBuckets["observer_collapse_peak"] = (mulBuckets["observer_collapse_peak"] ?: 0.0) + 150.0
        }

        // 全世界同伴携行支援词条汇总（BLACK SOULS / 原神 / 龙族 / 特殊机制）
        val compSupport = SelfConvergenceEngine.evaluateCompanionSupports(ctx.companionIds)
        critRateAdd += compSupport.critRateAdd
        critDmgAdd += compSupport.critDmgAdd
        if (compSupport.fireRateMulPct != 0.0) {
            fireRateMul *= (1.0 + compSupport.fireRateMulPct / 100.0)
        }
        moveSpeedPct += compSupport.moveSpeedPct
        evadePct = (evadePct + compSupport.evadePct).coerceAtMost(95.0)
        lifestealPct += compSupport.lifestealPct
        cdReducePct = (cdReducePct + compSupport.cdReducePct).coerceAtMost(85.0)
        if (compSupport.mitigationPct > 0.0) {
            mitRemain *= (1.0 - compSupport.mitigationPct.coerceIn(0.0, 99.0) / 100.0)
        }
        if (compSupport.elemAddAllPct > 0.0) {
            elemAddPct += compSupport.elemAddAllPct
        }
        if (compSupport.statusImmune) statusImmune = true
        compSupport.mulBuckets.forEach { (k, v) ->
            mulBuckets[k] = (mulBuckets[k] ?: 0.0) + v
        }
        extraTrueDmgs += compSupport.extraTrueDmgs
        extraPctHps += compSupport.extraPercentHps
        onHitStatuses += compSupport.onHitStatuses
        onHitVulns += compSupport.onHitVulns
        if (compSupport.hasDirectDeath) {
            executes += AffixOp.ExecuteThreshold(hpPct = 100.0, normalAndEliteOnly = true, bypassLimits = true)
        }
        if ("yog_converge_6star" in weapon.mechanicIds || "yog_converge_7star" in weapon.mechanicIds) {
            val waitStacks = (ctx.yogWaitStacksByWeaponId[weapon.id] ?: 0).coerceIn(0, 5)
            if (waitStacks > 0) {
                atkBuckets["yog_wait_atk"] = (atkBuckets["yog_wait_atk"] ?: 0.0) + waitStacks * 400.0
            }
            if (yogConvergence != null && yogConvergence.isSevenStar && yogConvergence.multiElementBonusPct > 0.0) {
                mulBuckets["yog7_multi_elem"] = (mulBuckets["yog7_multi_elem"] ?: 0.0) + yogConvergence.multiElementBonusPct
            }
        }

        val baseTotalAmmo = activeWeapons.sumOf { if (it.ammo > 0) it.ammo else 0 }

        fun applyBucketAdd(
            targetMap: MutableMap<String, Double>,
            key: String,
            pct: Double,
        ) {
            targetMap[key] = (targetMap[key] ?: 0.0) + pct
        }

        fun applyStandardOp(op: AffixOp) {
            when (op) {
                is AffixOp.FlatAtk -> flatAtk += op.value
                is AffixOp.ElemAdd -> {
                    val match =
                        (op.allElements && convergedElements.any { it.isElemental }) ||
                            (op.element != null && op.element in convergedElements)
                    if (match) elemAddPct += op.pct
                }
                is AffixOp.AtkPct -> applyBucketAdd(atkBuckets, op.bucket, op.pct)
                is AffixOp.MulBucket -> {
                    if (op.sameNameGroup != null && op.sameNameRule == SameNameRule.ADD) {
                        applyBucketAdd(sameNameAccumulator, op.sameNameGroup, op.pct)
                    } else {
                        applyBucketAdd(mulBuckets, op.bucket, op.pct)
                    }
                }
                is AffixOp.FinalMul -> finalMul *= op.factor
                is AffixOp.CritRateMod -> if (op.isMultiplicative) critRateMul *= (1.0 + op.pct / 100.0) else critRateAdd += op.pct
                is AffixOp.CritDmgMod -> if (op.isMultiplicative) critDmgMul *= (1.0 + op.pct / 100.0) else critDmgAdd += op.pct
                is AffixOp.CritRecalc -> critRecalcs += op
                is AffixOp.VulnBucket -> onHitVulns += op
                is AffixOp.EnemyCritDmgVuln -> onHitCritVulns += op
                is AffixOp.FireRateMul -> fireRateMul *= (1.0 + op.pct / 100.0)
                is AffixOp.FlatAmmo -> flatAmmoAdd += op.value
                is AffixOp.AmmoMod -> {
                    if (op.infiniteAmmo) {
                        infiniteAmmo = true
                    } else if (op.isMultiplicative) {
                        ammoMulFactor *= (1.0 + op.pct / 100.0)
                    } else {
                        ammoAddPct += op.pct
                    }
                }
                is AffixOp.MoveSpeedAdd -> moveSpeedPct += op.pct
                is AffixOp.ChargeTimeReduce -> chargeReducePct = (chargeReducePct + op.pct).coerceAtMost(90.0)
                is AffixOp.CooldownReduce -> cdReducePct = (cdReducePct + op.pct).coerceAtMost(85.0)
                is AffixOp.ApplyStatus -> onHitStatuses += op
                is AffixOp.VirtualStatusAura -> virtualAuras.addAll(op.statuses)
                is AffixOp.ExtraTrueDmg -> extraTrueDmgs += op
                is AffixOp.ExtraPercentHp -> extraPctHps += op
                is AffixOp.ExtraProcDmg -> extraProcs += op
                is AffixOp.ExecuteThreshold -> executes += op
                is AffixOp.MitigationNegMul -> mitRemain *= (1.0 - op.pct.coerceIn(0.0, 99.0) / 100.0)
                is AffixOp.FlatBlockAdd -> flatBlock += op.value
                is AffixOp.EvadeAdd -> evadePct = (evadePct + op.pct).coerceAtMost(95.0)
                is AffixOp.LifestealAdd -> lifestealPct += op.pct
                is AffixOp.StatusImmunity -> if (op.enabled) statusImmune = true
                is AffixOp.FirstUseLock -> {
                    if (ctx.firstWeaponIdUsed != null) {
                        if (ctx.firstWeaponIdUsed == weapon.id) {
                            applyBucketAdd(atkBuckets, "first_lock_atk", op.firstWepAtkPct)
                            fireRateMul *= (1.0 + op.firstWepRatePct / 100.0)
                        } else {
                            fireRateMul *= (1.0 + op.otherWepRatePenaltyPct / 100.0).coerceAtLeast(0.05)
                            warnings += "首用单核契约触发：非首个武器攻速 ${op.otherWepRatePenaltyPct.toInt()}%"
                        }
                    }
                    if (ctx.firstElementUsed != null) {
                        if (ctx.firstElementUsed == weapon.element) {
                            elemAddPct += op.firstElemDmgPct
                        } else {
                            finalMul *= (1.0 + op.otherElemPenaltyPct / 100.0).coerceAtLeast(0.05)
                            warnings += "首伤属性契约触发：非首发属性伤害 ${op.otherElemPenaltyPct.toInt()}%"
                        }
                    }
                }
                is AffixOp.MechanicHook -> mechanics[op.mechanicId] = op.params
                is AffixOp.SanState -> {
                    sanStateConfig = op
                    mechanics.putIfAbsent("san_check_gamble", emptyMap())
                }
                else -> Unit
            }
        }

        // Pass 1：使用每条词条自己的 sourceSlotIdx / sourceIsHeld
        for (sourced in activeEntries) {
            val entry = sourced.entry
            val isDeferred =
                entry.op is AffixOp.ExpMulStep ||
                    entry.op is AffixOp.LinearScale ||
                    entry.op is AffixOp.CrossStatMul ||
                    entry.conditions.any { it is AffixCondition.StatThreshold && it.metric in setOf("CRIT_RATE", "TOTAL_AMMO") }
            if (isDeferred) {
                pass2Entries += sourced
                continue
            }
            val passed =
                checkConditions(
                    entry.conditions,
                    weapon,
                    activeWeapons,
                    allGearIds,
                    loadout,
                    ctx,
                    sourced.sourceSlotIdx,
                    sourced.sourceIsHeld,
                    ctx.activeSetIsSub,
                    critRateAdd,
                    baseTotalAmmo,
                )
            if (!passed) {
                if (entry.onFail == ContractFailAction.APPLY_PENALTY && entry.failPenaltyOp != null) {
                    warnings += "契约触发惩罚：【${sourced.sourceLabel}·${entry.label}】"
                    applyStandardOp(entry.failPenaltyOp)
                }
                continue
            }
            applyStandardOp(entry.op)
        }

        // 0-100 SAN 状态机真实结算（优先使用 SAN_STATE 词条配置，兼容旧 san_check_gamble 机械挂钩）
        val activeSanConfig = sanStateConfig ?: if ("san_check_gamble" in mechanics) AffixOp.SanState() else null
        val sanSnapshot =
            activeSanConfig?.let { cfg ->
                SanStateMachine.evaluate(
                    san = ctx.sanValue,
                    config = cfg,
                    lastMadnessMul = ctx.lastSanMadnessMul,
                )
            }
        if (sanSnapshot != null) {
            if (sanSnapshot.mitigationPct > 0.0) {
                mitRemain *= (1.0 - sanSnapshot.mitigationPct.coerceIn(0.0, 99.0) / 100.0)
            }
            if (sanSnapshot.evadePct > 0.0) {
                evadePct = (evadePct + sanSnapshot.evadePct).coerceAtMost(95.0)
            }
            if (sanSnapshot.dmgBucketPct > 0.0) {
                applyBucketAdd(mulBuckets, "san_state_dmg", sanSnapshot.dmgBucketPct)
            }
        }

        // 先结算载弹类的 ExpMulStep（如结缘樱树下：每件满亲密徽章乘算 +150% 载弹）
        for (sourced in pass2Entries) {
            val entry = sourced.entry
            val op = entry.op
            if (op is AffixOp.ExpMulStep && op.target == "AMMO") {
                val passed =
                    checkConditions(
                        entry.conditions,
                        weapon,
                        activeWeapons,
                        allGearIds,
                        loadout,
                        ctx,
                        sourced.sourceSlotIdx,
                        sourced.sourceIsHeld,
                        ctx.activeSetIsSub,
                        critRateAdd * critRateMul,
                        baseTotalAmmo,
                    )
                if (!passed) continue
                val srcVal = resolveScaleSource(op.source, weapon, activeWeapons, resolvedBadges, loadout, ctx, 0.0, 0, 0.0, fireRateMul)
                val steps = floor(srcVal / op.stepSize).toInt().coerceIn(0, op.maxSteps)
                ammoMulFactor *= BigSci.of(1.0 + op.pctPerStep / 100.0).pow(steps.toDouble()).toDoubleSafe().coerceAtMost(1e6)
            }
        }

        val totalAmmoFactor = (1.0 + ammoAddPct / 100.0) * ammoMulFactor
        val extraAmmoPct = ((totalAmmoFactor - 1.0) * 100.0).coerceAtLeast(0.0)
        val effectiveAmmo = if (infiniteAmmo) -1 else ((weapon.ammo + flatAmmoAdd) * totalAmmoFactor).toInt().coerceAtLeast(1)
        val totalAllWeaponsAmmo = ((baseTotalAmmo + flatAmmoAdd) * totalAmmoFactor).toInt()

        // ---------------- Pass 2：动态缩放、高次幂累乘与交叉属性乘区 ----------------
        var expMulFactor = BigSci.ONE
        val deferredCrossOps = ArrayList<SourcedAffixEntry>()

        for (sourced in pass2Entries) {
            val entry = sourced.entry
            val op = entry.op
            if (op is AffixOp.ExpMulStep && op.target == "AMMO") continue
            if (op is AffixOp.CrossStatMul) {
                deferredCrossOps += sourced
                continue
            }
            val currentCR = critRateAdd * critRateMul
            val passed =
                checkConditions(
                    entry.conditions,
                    weapon,
                    activeWeapons,
                    allGearIds,
                    loadout,
                    ctx,
                    sourced.sourceSlotIdx,
                    sourced.sourceIsHeld,
                    ctx.activeSetIsSub,
                    currentCR,
                    totalAllWeaponsAmmo,
                )
            if (!passed) {
                if (entry.onFail == ContractFailAction.APPLY_PENALTY && entry.failPenaltyOp != null) {
                    warnings += "契约触发惩罚：【${sourced.sourceLabel}·${entry.label}】"
                    applyStandardOp(entry.failPenaltyOp)
                }
                continue
            }

            when (op) {
                is AffixOp.ExpMulStep -> {
                    val srcVal =
                        resolveScaleSource(
                            op.source, weapon, activeWeapons, resolvedBadges, loadout, ctx,
                            extraAmmoPct, effectiveAmmo, currentCR, weapon.fireRate * fireRateMul,
                        )
                    val steps = floor(srcVal / op.stepSize).toInt().coerceIn(0, op.maxSteps)
                    if (steps > 0) {
                        val stepFactor = BigSci.of(1.0 + op.pctPerStep / 100.0).pow(steps.toDouble())
                        expMulFactor *= stepFactor
                    }
                }
                is AffixOp.LinearScale -> {
                    val srcVal =
                        resolveScaleSource(
                            op.source, weapon, activeWeapons, resolvedBadges, loadout, ctx,
                            extraAmmoPct, effectiveAmmo, currentCR, weapon.fireRate * fireRateMul,
                        )
                    val steps = floor(srcVal / op.stepSize).coerceAtLeast(0.0)
                    val total = min(steps * op.valuePerStep, op.maxTotalValue)
                    when (op.target) {
                        "DMG_BUCKET" -> applyBucketAdd(mulBuckets, op.bucket, total)
                        "ATK_PCT" -> applyBucketAdd(atkBuckets, op.bucket, total)
                        "CRIT_RATE" -> critRateAdd += total
                        "CRIT_DMG" -> critDmgAdd += total
                        "AMMO_ADD" -> ammoAddPct += total
                        "FIRE_RATE" -> fireRateMul *= (1.0 + total / 100.0)
                        "MOVE_SPEED" -> moveSpeedPct += total
                    }
                }
                else -> applyStandardOp(op)
            }
        }

        // Pass 2 若追加了弹药词条，顺带刷新最终载弹数
        val finalAmmoFactor = (1.0 + ammoAddPct / 100.0) * ammoMulFactor
        val finalExtraAmmoPct = ((finalAmmoFactor - 1.0) * 100.0).coerceAtLeast(0.0)
        val finalEffectiveAmmo = if (infiniteAmmo) -1 else ((weapon.ammo + flatAmmoAdd) * finalAmmoFactor).toInt().coerceAtLeast(1)

        val finalCritRate = (critRateAdd * critRateMul).coerceAtLeast(0.0)
        val finalCritDmg = (critDmgAdd * critDmgMul).coerceAtLeast(100.0)

        // 结算交叉属性乘区（如蕾米娅 6% × 最终暴击率 × 最终暴击伤害；补齐条件检查）
        for (sourced in deferredCrossOps) {
            val entry = sourced.entry
            val passed =
                checkConditions(
                    entry.conditions,
                    weapon,
                    activeWeapons,
                    allGearIds,
                    loadout,
                    ctx,
                    sourced.sourceSlotIdx,
                    sourced.sourceIsHeld,
                    ctx.activeSetIsSub,
                    finalCritRate,
                    totalAllWeaponsAmmo,
                )
            if (!passed) continue
            val op = entry.op as AffixOp.CrossStatMul
            val l = if (op.leftStat == "CRIT_RATE") finalCritRate / 100.0 else finalCritDmg / 100.0
            val r = if (op.rightStat == "CRIT_DMG") finalCritDmg / 100.0 else finalCritRate / 100.0
            val bonusPct = op.coeff * l * r * 100.0
            applyBucketAdd(mulBuckets, op.bucket, bonusPct)
        }

        // ---------------- Pass 3：同名聚合、镜瞳复制、同源收束共鸣 & 同类阶梯超爆冲突检测 ----------------
        sameNameAccumulator.forEach { (grp, pct) -> applyBucketAdd(mulBuckets, "same_$grp", pct) }

        if (compSupport.hasMirrorPupilCopy) {
            val copiedPct = SelfConvergenceEngine.computeMirrorPupilCopyPct(mulBuckets)
            applyBucketAdd(mulBuckets, "mirror_pupil_copy", copiedPct)
        }

        val variantResonance =
            SelfConvergenceEngine.evaluateVariantResonance(
                partyCharaIds = ctx.companionIds,
                includePlayerOrigin = ctx.selfConvergence,
            )

        val activeCritRecalc =
            when {
                critRecalcs.isEmpty() -> null
                critRecalcs.size == 1 -> critRecalcs.first()
                else -> {
                    warnings += "同类阶梯暴击冲突：同时激活 ${critRecalcs.size} 个暴击再计算技能，依据原版规则全部失效！"
                    null
                }
            }

        return CompiledBuildSnapshot(
            weapon = weapon,
            flatAtk = flatAtk,
            atkPctBuckets = atkBuckets,
            elemAddPct = elemAddPct,
            mulBuckets = mulBuckets,
            expMulFactor = expMulFactor,
            finalMulFactor = finalMul,
            critRatePct = finalCritRate,
            critDmgPct = finalCritDmg,
            critRecalc = activeCritRecalc,
            fireRatePerSec = (weapon.fireRate * fireRateMul).coerceAtLeast(0.1),
            effectiveAmmo = finalEffectiveAmmo,
            extraAmmoPct = finalExtraAmmoPct,
            infiniteAmmo = infiniteAmmo,
            moveSpeedPct = moveSpeedPct,
            chargeReducePct = chargeReducePct,
            cooldownReducePct = cdReducePct,
            mitigationFactor = mitRemain,
            flatBlock = flatBlock,
            evadePct = evadePct,
            lifestealPct = lifestealPct,
            statusImmune = statusImmune,
            virtualAuras = virtualAuras,
            onHitApplyStatuses = onHitStatuses,
            onHitVulns = onHitVulns,
            onHitEnemyCritDmgVulns = onHitCritVulns,
            extraTrueDmgs = extraTrueDmgs,
            extraPercentHps = extraPctHps,
            extraProcs = extraProcs,
            executes = executes,
            activeMechanics = mechanics,
            conflictsAndWarnings = warnings,
            convergedElements = convergedElements,
            effectiveHitCount = effectiveHitCount,
            variantResonanceMul = variantResonance.totalMultiplier,
            activeVariantGroups = variantResonance.activeGroups.map { it.displayName },
            companionExtraHits = compSupport.extraHits,
            actionAdvanceTicks = compSupport.actionAdvanceTicks,
            hasDirectDeath = compSupport.hasDirectDeath,
            hasMirrorReflect = compSupport.hasMirrorReflect,
            hasDeathImmunityOnce = compSupport.hasDeathImmunityOnce,
            yogConvergence = yogConvergence,
            sanSnapshot = sanSnapshot,
        )
    }
}

private fun checkConditions(
    conditions: List<AffixCondition>,
    weapon: WeaponDef,
    activeWeapons: List<WeaponDef>,
    allGearIds: Set<String>,
    loadout: LoadoutState,
    ctx: BuildEvalContext,
    slotIdx: Int,
    isHeld: Boolean,
    isSubSet: Boolean,
    curCritRate: Double,
    totalAmmo: Int,
): Boolean {
    for (c in conditions) {
        val ok =
            when (c) {
                is AffixCondition.WeaponClassIn -> weapon.weaponClass in c.classes
                is AffixCondition.WeaponSubTagHas -> c.tag in weapon.subTags
                is AffixCondition.WeaponSeriesIs -> weapon.series == c.series
                is AffixCondition.ElementMatches ->
                    if (c.anyElemental) {
                        weapon.element.isElemental
                    } else if (c.element == ElementType.PHYSICAL) {
                        weapon.element.countsAsPhysical()
                    } else {
                        weapon.element == c.element
                    }
                is AffixCondition.OnlyWeaponClasses -> {
                    val allAllowed = activeWeapons.isNotEmpty() && activeWeapons.all { it.weaponClass in c.allowedClasses }
                    if (!c.requireAllListed) {
                        allAllowed
                    } else {
                        allAllowed && c.allowedClasses.all { req -> activeWeapons.any { it.weaponClass == req } }
                    }
                }
                is AffixCondition.HasWeaponClasses ->
                    c.requiredClasses.all { req -> activeWeapons.any { it.weaponClass == req } }
                is AffixCondition.DistinctWeaponClassCount -> {
                    val cnt = activeWeapons.map { it.weaponClass }.toSet().size
                    (c.exact == null || cnt == c.exact) && (c.min == null || cnt >= c.min)
                }
                is AffixCondition.SlotIndexIs -> slotIdx == c.slotIndex
                is AffixCondition.HoldState ->
                    (c.requireHeld == null || isHeld == c.requireHeld) &&
                        (c.requireSubSet == null || isSubSet == c.requireSubSet)
                is AffixCondition.HitFormIs -> {
                    val actual = ctx.hitFormOverride ?: weapon.damageForm
                    if (c.negate) actual != c.form else actual == c.form
                }
                is AffixCondition.TargetStatusCheck -> {
                    val sm = ctx.targetStatusManager
                    if (sm == null) {
                        false
                    } else {
                        val hasOne = c.requiredStatus == null || sm.hasStatus(c.requiredStatus)
                        val countOk = sm.distinctAbnormalCount() >= c.minDistinctStatuses
                        hasOne && countOk
                    }
                }
                is AffixCondition.StatThreshold -> {
                    val v =
                        when (c.metric) {
                            "CRIT_RATE" -> curCritRate
                            "TOTAL_AMMO" -> totalAmmo.toDouble()
                            "SHIELD_PCT" -> ctx.playerShieldPct
                            "HP_PCT" -> ctx.playerHpPct
                            "ALL_AFFINITY_MAX" -> if (loadout.allMainAffinityMaxed) 1.0 else 0.0
                            "BREAKTHROUGH_LV" -> loadout.breakthroughLv.toDouble()
                            "SAN" -> ctx.sanValue
                            else -> 0.0
                        }
                    v in c.minVal..c.maxVal
                }
                is AffixCondition.HasGearId -> c.targetId in allGearIds
            }
        if (!ok) return false
    }
    return true
}

private fun resolveScaleSource(
    source: ScaleSource,
    weapon: WeaponDef,
    activeWeapons: List<WeaponDef>,
    badges: List<BadgeDef>,
    loadout: LoadoutState,
    ctx: BuildEvalContext,
    extraAmmoPct: Double,
    effectiveAmmo: Int,
    critRatePct: Double,
    fireRateSec: Double,
): Double =
    when (source) {
        ScaleSource.EXTRA_AMMO_PCT -> extraAmmoPct
        ScaleSource.TOTAL_AMMO_FLAT -> if (effectiveAmmo > 0) effectiveAmmo.toDouble() else 0.0
        ScaleSource.CRIT_RATE_PCT -> critRatePct
        ScaleSource.OVERFLOW_CRIT_PCT -> (critRatePct - 100.0).coerceAtLeast(0.0)
        ScaleSource.BASE_ATK_FLAT -> weapon.baseAtk.toDoubleSafe()
        ScaleSource.FIRE_RATE_SEC -> fireRateSec
        ScaleSource.SAME_PANTHEON_COUNT ->
            if (weapon.pantheon.isEmpty()) {
                0.0
            } else {
                (activeWeapons.count { it.pantheon == weapon.pantheon } + badges.count { it.pantheon == weapon.pantheon }).toDouble()
            }
        ScaleSource.SAME_CLASS_EXTRA -> (activeWeapons.count { it.weaponClass == weapon.weaponClass } - 1).coerceAtLeast(0).toDouble()
        ScaleSource.SPRAY_COUNT -> activeWeapons.count { it.weaponClass == WeaponClass.SPRAY }.toDouble()
        ScaleSource.DOLL_OR_SPRAY_COUNT ->
            activeWeapons
                .count { it.weaponClass == WeaponClass.SPRAY || "人形" in it.subTags || "爆发人形" in it.subTags }
                .toDouble()
        ScaleSource.MAX_SERIES_LEVEL ->
            activeWeapons
                .filter { it.series == weapon.series && weapon.series.isNotEmpty() }
                .maxOfOrNull { it.maxLevel }
                ?.toDouble() ?: 0.0
        ScaleSource.MAX_AFFINITY_WEP -> loadout.maxAffinityCountWep.toDouble()
        ScaleSource.MAX_AFFINITY_OUTFIT -> loadout.maxAffinityCountOutfit.toDouble()
        ScaleSource.MAX_AFFINITY_BADGE -> loadout.maxAffinityCountBadge.toDouble()
        ScaleSource.TARGET_STATUS_COUNT -> (ctx.targetStatusManager?.distinctAbnormalCount() ?: 0).toDouble()
        ScaleSource.ACTIVE_STACKS -> (ctx.activeStacksById[weapon.id] ?: 0).toDouble()
        ScaleSource.CHARGE_TENTHS_SEC -> ctx.chargeTenthsSec.toDouble()
        ScaleSource.SAN_VALUE -> ctx.sanValue
    }
