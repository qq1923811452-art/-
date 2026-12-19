@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
    "NestedBlockDepth",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.*
import kotlin.math.min
import kotlin.random.Random

private const val STAR_POWER_CD_TICKS = 30
private const val STAR_POWER_DURATION_TICKS = 20
private const val STAR_POWER_FAM_REDUCE_TICKS = 50
private const val STAR_POWER_HEAL_RATIO = 0.20
private const val STAR_POWER_VULN_PCT = 150.0
private const val HIGH_FREQ_WINDOW_DIVISOR = 3
private const val STATUS_ROLL_SCALE = 100.0
private const val IMPRINT_BURST_MUL = 1.2
private const val TURN_DELTA_TICKS = 10

sealed interface CombatAction {
    data class AttackWeapon(val slotIndex: Int) : CombatAction

    data class DualSwapAttack(val slotA: Int, val slotB: Int) : CombatAction

    data object SwapGearSet : CombatAction

    data object CastFamiliarUlt : CombatAction

    data class ToggleSpray(val slotIndex: Int) : CombatAction

    data object CastStarSpiritPower : CombatAction

    /** 观测者形态坍缩：战中零成本在常态与巅峰形态间切换（不推进敌方反击回合） */
    data object ToggleCollapseForm : CombatAction

    data class UpdateDummy(val planeMitLv: Int, val eliteSkills: Set<EliteSkill>) : CombatAction

    data object Retreat : CombatAction
}

enum class CombatOutcome { ONGOING, WIN, LOSE, RETREAT, DUMMY_DONE }

data class CombatTurnReport(
    val tick: Int,
    val outcome: CombatOutcome,
    val turnDamage: BigSci,
    val maxSingleHit: BigSci,
    val maxCritTier: Int,
    val enemyHp: BigSci,
    val enemyMaxHp: BigSci,
    val playerHp: Int,
    val playerMaxHp: Int,
    val activeSetIsSub: Boolean,
    val swapCdTicks: Int,
    // 严禁含中文引号「」，避免污染 Mistbell 对话气泡
    val logs: List<String>,
    val warnings: List<String>,
)

/**
 * 10-Tick 战术节拍战斗状态机（每回合推进 10 Tick = 1.0 秒）
 * 内置全部通用命名机制插件：夜光杯自动喷雾 / 欲求之镰损血斩杀 / 阿卡夏四阶生长与执律汲养 /
 * 奥拉属性阶梯 / 无冕黑白棋 / 锁灵维界 / 天之幼子刻印录伤 / 伦道夫SAN检定 / FGO冠位对兽容器
 */
class CombatSession(
    internal val catalog: GearCatalog,
    internal val loadout: LoadoutState,
    enemyDef: EnemyDef,
    val isDummyMode: Boolean = false,
    initialPlaneMitLv: Int = enemyDef.defaultPlaneMitLv,
    internal val worldRules: List<AffixEntry> = emptyList(),
    internal val companionIds: Set<Int> = emptySet(),
    private val config: DamageEngineConfig = DamageEngineConfig(),
    internal val rng: Random = Random.Default,
    internal val unitStats: AolaUnitStats? = null,
    internal val achievementBonus: AchievementBonus = AchievementBonus.NONE,
    /** 已结婚配偶人数（统一接入 DamagePipeline.marriageMultiplier） */
    internal val marriedCount: Int = 0,
    /** 主界面星灵权能蓄能（为 true 时首拍零冷却爆发） */
    starPowerPrecharged: Boolean = false,
    /** 已习得型月五大法数量（每习得1法提供额外独立阶段增幅） */
    internal val learnedMagicsCount: Int = 0,
    /** 当前战斗所属世界 ID（用于跨世界时空收束门控判定；null 时默认兼容全量生效） */
    internal val activeWorldId: String? = null,
    /** 是否启用时空收束跨界门控（true 时异世界修炼体系需完成收束才跨界生效） */
    internal val enforceConvergenceGate: Boolean = false,
    /** 玩家/主战角色是否具备【时空收束·自身收束】权能 */
    internal val selfConvergence: Boolean = unitStats?.selfConvergence ?: false,
    /** 初始形态坍缩状态（true=巅峰坍缩态） */
    initialCollapseForm: Boolean = (unitStats?.activeFormIndex ?: 0) > 0,
    internal val baseHp: Int = 0,
) {
    val crossWorldProgression: CrossWorldProgressionResult? =
        unitStats?.let {
            AolaDamageModel.evaluateCrossWorldProgression(
                unit = it,
                catalog = catalog,
                activeWorldId = activeWorldId,
                enforceConvergenceGate = enforceConvergenceGate,
            )
        }

    val crossWorldIndependentMul: BigSci
        get() = crossWorldProgression?.totalIndependentMul ?: BigSci.ONE

    var currentEnemy: EnemyDef = enemyDef
        private set
    var enemyHp: BigSci = enemyDef.maxHp
        internal set
    var planeMitLv: Int = initialPlaneMitLv
        private set

    val playerStatus = StatusManager(isBoss = false)
    val enemyStatus = StatusManager(isBoss = enemyDef.isBoss)

    var tick: Int = 0
        private set
    var outcome: CombatOutcome = CombatOutcome.ONGOING
        internal set
    var activeSetIsSub: Boolean = false
        private set
    var swapCdTicks: Int = 0
        private set
    var dualOutfitSnapshotTicks: Int = 0
        private set
    var familiarUltCdTicks: Int = 0
        internal set
    var toggleSprayActive: Boolean = false
        internal set
    var starPowerCdTicks: Int = 0
        private set
    var starPowerActiveTicks: Int = 0
        private set
    var starPowerPrechargedReady: Boolean = starPowerPrecharged
        private set
    var supportResonanceTicks: Int = 0
        internal set
    var silverKeyCritTicks: Int = 0
        internal set
    var collapseFormActive: Boolean = initialCollapseForm
        internal set
    val convergedWorldsCount: Int
        get() = unitStats?.convergedWorlds?.size ?: 0
    internal val companionSupportSummary: CompanionSupportAggregate =
        SelfConvergenceEngine.evaluateCompanionSupports(companionIds)
    val variantResonance: VariantResonanceResult =
        SelfConvergenceEngine.evaluateVariantResonance(
            partyCharaIds = companionIds,
            includePlayerOrigin = selfConvergence,
        )
    val canToggleCollapseForm: Boolean
        get() = selfConvergence || companionSupportSummary.dualFormDisplayName != null
    val collapseFormPeakLabel: String
        get() = companionSupportSummary.dualFormDisplayName ?: "时空收束完全体"
    internal var deathImmunityConsumed: Boolean = false
    internal val yogWaitTicksByWeapon = LinkedHashMap<String, Double>()
    private val firedWeaponsThisTurn = HashSet<String>()
    var lastSanMadnessMul: Double? = null
        internal set

    val currentSan: Double
        get() = playerStatus.getMeter("san", SanStateMachine.DEFAULT_SAN)

    val hasSanMechanism: Boolean
        get() = resolveActiveSanConfig() != null

    var enemyShieldRemaining: BigSci =
        if (enemyDef.shieldKind == ShieldKind.BARRIER) enemyDef.shieldValue else BigSci.ZERO
        internal set
    var enemyShieldCount: Int =
        if (enemyDef.shieldKind == ShieldKind.COUNT) enemyDef.shieldValue.toDoubleSafe().toInt().coerceAtLeast(0) else 0
        internal set
    var enemyToughShellCharges: Int =
        if (EliteSkill.TOUGH_SHELL in enemyDef.eliteSkills) 1 else 0
        internal set
    var enemyGutsTriggered: Boolean = false
        internal set
    var enemyReviveTriggered: Boolean = false
        internal set

    val hasActiveEnemyShield: Boolean
        get() =
            (currentEnemy.shieldKind == ShieldKind.BARRIER && enemyShieldRemaining.isPositive) ||
                (currentEnemy.shieldKind == ShieldKind.COUNT && enemyShieldCount > 0)

    internal data class ActiveVulnEntry(
        val pct: Double,
        var remainingTicks: Int,
        val limitWeaponClass: WeaponClass? = null,
        val limitElement: ElementType? = null,
    )

    private fun computePlayerMaxHp(): Int {
        val activeSet = if (activeSetIsSub) loadout.subSet else loadout.mainSet
        val outfitHp = GearCatalogLoader.resolveOutfit(catalog, activeSet.outfitId)?.maxHp ?: 5000
        val rawHp = if (baseHp > 0) baseHp + outfitHp else outfitHp
        val progHpMul = 1.0 + ((crossWorldProgression?.hpPctSum ?: 0.0) / 100.0).coerceAtLeast(0.0)
        val total = rawHp.toDouble() * progHpMul * DamagePipeline.marriageMultiplier(marriedCount)
        return total.coerceIn(1.0, Int.MAX_VALUE.toDouble()).toInt()
    }

    private fun applyCooldownReduce(baseTicks: Int): Int {
        val cdRed = compileActiveDefenseSnapshot().cooldownReducePct.coerceIn(0.0, 85.0)
        return (baseTicks * (1.0 - cdRed / 100.0)).toInt().coerceAtLeast(10)
    }

    private fun BigSci.capInfinityThreshold(): BigSci =
        if (!isInfinite && isPositive && exp >= BigSci.INFINITY_THRESHOLD_EXP) BigSci.INFINITY else this

    var playerMaxHp: Int = computePlayerMaxHp()
        private set
    var playerHp: Int = playerMaxHp
        internal set

    internal var firstWeaponUsed: String? = null
    internal var firstElementUsed: ElementType? = null
    private var nightmareAdapted: ElementType? = null
    internal val enemyVulns = LinkedHashMap<String, ActiveVulnEntry>()
    internal var enemyCritDmgVuln: Pair<Double, Int> = 0.0 to 0
    private var imprintRecordedDmg: BigSci = BigSci.ZERO
    private var imprintTicks: Int = 0

    var peakSingleHit: BigSci = BigSci.ZERO
        private set
    var peakDps: BigSci = BigSci.ZERO
        private set
    var peakCritTier: Int = 0
        private set
    var totalDamageDealt: BigSci = BigSci.ZERO
        private set

    init {
        playerStatus.setMeter("san", SanStateMachine.DEFAULT_SAN)
        playerStatus.setMeter("akasha_phase", 0.0) // 0=萌芽, 1=青苗, 2=叶茂, 3=花繁
        playerStatus.setMeter("black_chess", 2.0)
    }

    fun step(action: CombatAction): CombatTurnReport {
        if (outcome != CombatOutcome.ONGOING) {
            return buildReport(BigSci.ZERO, BigSci.ZERO, 0, listOf("▸ 战斗已结束"), emptyList())
        }
        val logs = ArrayList<String>()
        val warnings = ArrayList<String>()

        when (action) {
            is CombatAction.Retreat -> {
                outcome = if (isDummyMode) CombatOutcome.DUMMY_DONE else CombatOutcome.RETREAT
                logs += if (isDummyMode) "▸ 结束木桩测伤，已记录最高战绩。" else "▸ 战术撤离至安全区。"
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.UpdateDummy -> {
                if (isDummyMode) {
                    planeMitLv = action.planeMitLv.coerceIn(0, 50)
                    currentEnemy = currentEnemy.copy(eliteSkills = action.eliteSkills)
                    enemyHp = currentEnemy.maxHp
                    logs += "▸ 已更新木桩设置：位面减伤 Lv.$planeMitLv，精英技能 ${action.eliteSkills.size} 项。"
                }
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.SwapGearSet -> {
                if (swapCdTicks > 0) {
                    logs += "▸ 切套冷却中（剩余 ${swapCdTicks / 10.0} 秒）。"
                    return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
                }
                val hpRatio = playerHp.toDouble() / playerMaxHp.coerceAtLeast(1)
                activeSetIsSub = !activeSetIsSub
                playerMaxHp = computePlayerMaxHp()
                playerHp = (playerMaxHp * hpRatio).toInt().coerceIn(1, playerMaxHp)
                swapCdTicks = applyCooldownReduce(if (2 in companionIds) 30 else 80)
                dualOutfitSnapshotTicks = 50
                logs += "▸ 切换至【${if (activeSetIsSub) "备用套" else "主套"}】，触发 5 秒双服装异名快照（最大生命 $playerMaxHp）。"
                advanceWorldTicks(TURN_DELTA_TICKS, logs)
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.CastFamiliarUlt -> {
                if (familiarUltCdTicks > 0) {
                    logs += "▸ 使魔奥义冷却中。"
                    return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
                }
                val fam = GearCatalogLoader.resolveFamiliar(catalog, loadout.familiarId)
                familiarUltCdTicks = applyCooldownReduce(fam?.ultCdTicks ?: 150)
                enemyVulns["fam_ult"] = ActiveVulnEntry(200.0, 100)
                val hasRainbow = EliteSkill.RAINBOW_FIELD in currentEnemy.eliteSkills
                fam?.ultAffixes?.forEach { entry ->
                    when (val op = entry.op) {
                        is AffixOp.VulnBucket ->
                            enemyVulns[op.bucket] = ActiveVulnEntry(op.pct, op.durationTicks, op.limitWeaponClass, op.limitElement)
                        is AffixOp.EnemyCritDmgVuln -> enemyCritDmgVuln = op.pct to op.durationTicks
                        is AffixOp.ApplyStatus ->
                            if (rng.nextDouble() * STATUS_ROLL_SCALE < op.chancePct) {
                                enemyStatus.applyStatus(op.status, op.durationTicks, op.stacks, hasRainbowField = hasRainbow)
                            }
                        else -> Unit
                    }
                }
                if (fam?.mechanicIds?.contains("mark_record_detonate") == true) {
                    imprintRecordedDmg = BigSci.ZERO
                    imprintTicks = 30
                    logs += "▸ 使魔【${fam.name}】发动奥义：展开 3 秒【刻印】录伤与易伤！"
                } else {
                    logs += "▸ 释放使魔奥义【${fam?.name ?: "支援"}】，施加全场增益与易伤。"
                }
                if (enemyToughShellCharges > 0) {
                    enemyToughShellCharges = 0
                    logs += "▸ 使魔奥义震碎了敌方【强韧外壳】！"
                }
                advanceWorldTicks(TURN_DELTA_TICKS, logs)
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.CastStarSpiritPower -> {
                if (starPowerCdTicks > 0 && !starPowerPrechargedReady) {
                    logs += "▸ 星灵权能冷却中（剩余 ${starPowerCdTicks / 10}s）。"
                    return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
                }
                val usedPrecharge = starPowerPrechargedReady
                starPowerPrechargedReady = false
                starPowerCdTicks = if (usedPrecharge) 0 else applyCooldownReduce(STAR_POWER_CD_TICKS)
                starPowerActiveTicks = STAR_POWER_DURATION_TICKS
                swapCdTicks = 0
                familiarUltCdTicks = (familiarUltCdTicks - STAR_POWER_FAM_REDUCE_TICKS).coerceAtLeast(0)
                val heal = (playerMaxHp * STAR_POWER_HEAL_RATIO).toInt().coerceAtLeast(1)
                playerHp = min(playerMaxHp, playerHp + heal)
                enemyVulns["star_power"] = ActiveVulnEntry(STAR_POWER_VULN_PCT, STAR_POWER_DURATION_TICKS)
                if (enemyToughShellCharges > 0) {
                    enemyToughShellCharges = 0
                    logs += "▸ 星灵权能·时空断裂击碎了敌方【强韧外壳】！"
                }
                val preTag = if (usedPrecharge) "（消耗主界面蓄能，零冷却）" else "（冷却 3s）"
                logs += "▸ 发动【星灵权能·时空断裂】$preTag：回复 +$heal HP，清空切套冷却，2 秒内全伤×2 且敌方易伤+150%！"
                if (hasSanMechanism) {
                    val nextSan = SanStateMachine.applySanRecovery(currentSan)
                    playerStatus.setMeter("san", nextSan)
                    logs += "▸ 【理智稳固】星灵权能安抚心神，SAN 恢复至 ${nextSan.toInt()}/100。"
                }
                advanceWorldTicks(TURN_DELTA_TICKS, logs)
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.ToggleCollapseForm -> {
                collapseFormActive = !collapseFormActive
                if (collapseFormActive) {
                    logs += "▸ 【观测者形态坍缩】零成本切入【$collapseFormPeakLabel】：独立全伤 +150%、暴伤 +150% 并穿透常规护盾！"
                } else {
                    val heal = (playerMaxHp * 0.15).toInt().coerceAtLeast(1)
                    playerHp = min(playerMaxHp, playerHp + heal)
                    logs += "▸ 【观测者形态坍缩】零成本回切常态均衡姿态：回复 +$heal HP 并稳固防线。"
                }
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.ToggleSpray -> {
                toggleSprayActive = !toggleSprayActive
                logs += if (toggleSprayActive) "▸ 激活持续型喷雾：全伤与攻速飙升！" else "▸ 取消激活喷雾：进入曲终长息回复并缩减冷却。"
                if (!toggleSprayActive) {
                    playerHp = min(playerMaxHp, playerHp + (playerMaxHp * 0.25).toInt())
                    familiarUltCdTicks = (familiarUltCdTicks / 2).coerceAtLeast(0)
                }
                advanceWorldTicks(TURN_DELTA_TICKS, logs)
                return buildReport(BigSci.ZERO, BigSci.ZERO, 0, logs, warnings)
            }
            is CombatAction.AttackWeapon -> {
                return executeAttackTurn(listOf(action.slotIndex), rateBoost = 1.0, logs = logs, warnings = warnings)
            }
            is CombatAction.DualSwapAttack -> {
                return executeAttackTurn(listOf(action.slotA, action.slotB), rateBoost = 1.6, logs = logs, warnings = warnings)
            }
        }
    }

    private fun executeAttackTurn(
        slots: List<Int>,
        rateBoost: Double,
        logs: ArrayList<String>,
        warnings: ArrayList<String>,
    ): CombatTurnReport {
        var turnTotal = BigSci.ZERO
        var turnMaxSingle = BigSci.ZERO
        var turnMaxCrit = 0
        var performedAttack = false

        firedWeaponsThisTurn.clear()
        for (slotIdx in slots) {
            val build = compileSlotBuild(slotIdx) ?: continue
            warnings += build.conflictsAndWarnings
            enemyStatus.setVirtualAuras(build.virtualAuras)
            if (firstWeaponUsed == null) firstWeaponUsed = build.weapon.id
            if (firstElementUsed == null) firstElementUsed = build.weapon.element

            if (build.weapon.isNonAttackSupport()) {
                handleNonAttackSupportWeapon(build, logs)
            } else {
                performedAttack = true
                firedWeaponsThisTurn += build.weapon.id
                val (slotDmg, singleDmg, critTier) = resolveWeaponHit(slotIdx, build, rateBoost, logs)
                if ("yog_converge_6star" in build.activeMechanics || "yog_converge_7star" in build.activeMechanics) {
                    yogWaitTicksByWeapon[build.weapon.id] = 0.0
                }
                turnTotal += slotDmg
                if (singleDmg > turnMaxSingle) turnMaxSingle = singleDmg
                if (critTier > turnMaxCrit) turnMaxCrit = critTier
            }
        }

        if (performedAttack) {
            settleAttackOutcome(turnTotal, turnMaxSingle, turnMaxCrit, logs)
        } else {
            advanceWorldTicks(TURN_DELTA_TICKS, logs)
        }
        return buildReport(turnTotal, turnMaxSingle, turnMaxCrit, logs, warnings)
    }

    private fun compileSlotBuild(slotIdx: Int): CompiledBuildSnapshot? =
        AffixRuleEngine.compileForWeapon(catalog, loadout, buildLiveEvalContext(slotIdx), worldRules)

    private fun resolveWeaponHit(
        slotIdx: Int,
        build: CompiledBuildSnapshot,
        rateBoost: Double,
        logs: ArrayList<String>,
    ): Triple<BigSci, BigSci, Int> {
        val phaseEval = resolveSlotPluginsAndPhaseMul(slotIdx, build, logs)
        val rawHits = build.fireRatePerSec * rateBoost * build.effectiveHitCount + build.companionExtraHits
        if (build.actionAdvanceTicks > 0) {
            swapCdTicks = (swapCdTicks - build.actionAdvanceTicks).coerceAtLeast(0)
            familiarUltCdTicks = (familiarUltCdTicks - build.actionAdvanceTicks).coerceAtLeast(0)
            starPowerCdTicks = (starPowerCdTicks - build.actionAdvanceTicks).coerceAtLeast(0)
            logs += "▸ 【时流拉条】全技能冷却缩减 ${build.actionAdvanceTicks / 10.0}s，额外追加 +${build.companionExtraHits} 段连击！"
        }
        val hits =
            if (config.fpsHitRateCap > 0.0) {
                min(rawHits, config.fpsHitRateCap).toInt().coerceAtLeast(1)
            } else {
                rawHits.toInt().coerceAtLeast(1)
            }
        val toughShellNow = enemyToughShellCharges > 0 && !phaseEval.ignoreShield
        val filteredVulns =
            enemyVulns
                .filterValues { v ->
                    (v.limitWeaponClass == null || v.limitWeaponClass == build.weapon.weaponClass) &&
                        (v.limitElement == null || v.limitElement in build.convergedElements)
                }
                .mapValues { it.value.pct }
        val defSnap =
            EnemyDefenseSnapshot(
                enemy = currentEnemy,
                currentHp = enemyHp,
                planeMitLv = planeMitLv,
                statusManager = enemyStatus,
                activeVulnBuckets = filteredVulns,
                activeEnemyCritDmgVulnPct = enemyCritDmgVuln.first,
                toughShellActive = toughShellNow,
                reflectActive = EliteSkill.REFLECT in currentEnemy.eliteSkills,
                nightmareAdaptedElement = nightmareAdapted,
                highFreqHitsInWindow = hits / HIGH_FREQ_WINDOW_DIVISOR,
            )
        val hitRes =
            DamagePipeline.calculateHit(
                build = build,
                defense = defSnap,
                config = config,
                ignoreShield = phaseEval.ignoreShield,
                extraStageMul = phaseEval.extraPhaseMul,
                rng = rng,
                crossWorldProgression = crossWorldProgression,
                achievementBonus = achievementBonus,
                marriedCount = marriedCount,
                raceDivinityTable = catalog.raceDivinityTable,
            )
        if (toughShellNow && hitRes.blockedBy == "强韧外壳") {
            enemyToughShellCharges = (enemyToughShellCharges - 1).coerceAtLeast(0)
            logs += "▸ 敌方【强韧外壳】抵御了【${build.weapon.name}】本次常规攻击，外壳出现裂纹已击碎！"
        }
        val bleedExecute =
            !hitRes.executed &&
                !currentEnemy.isBoss &&
                playerStatus.getMeter("hp_loss_execute_ready", 0.0) >= 1.0
        if (bleedExecute) {
            playerStatus.setMeter("hp_loss_execute_ready", 0.0)
            logs += "▸ 【生命残痕·斩杀】直接终结了普通/精英目标！"
        }
        val effectiveExecuted = hitRes.executed || bleedExecute
        val rawMulti =
            if (effectiveExecuted) {
                enemyHp
            } else {
                (hitRes.totalDamage * hits.toDouble()).capInfinityThreshold()
            }
        val multiHitDmg =
            applyEnemyShieldMitigation(
                rawDmg = rawMulti,
                bypassDmg = (hitRes.trueDamageBypass + hitRes.percentHpBypass) * hits.toDouble(),
                hits = hits,
                ignoreShield = phaseEval.ignoreShield || effectiveExecuted,
                logs = logs,
            )
        applyHitEffectsAndLog(build, hitRes, hits, multiHitDmg, logs)
        return Triple(multiHitDmg, hitRes.totalDamage, hitRes.critTiers)
    }

    private fun applyHitEffectsAndLog(
        build: CompiledBuildSnapshot,
        hitRes: HitResult,
        hits: Int,
        multiHitDmg: BigSci,
        logs: ArrayList<String>,
    ) {
        val hasRainbow = EliteSkill.RAINBOW_FIELD in currentEnemy.eliteSkills
        build.onHitApplyStatuses.forEach { st ->
            if (rng.nextDouble() * STATUS_ROLL_SCALE < st.chancePct) {
                enemyStatus.applyStatus(st.status, st.durationTicks, st.stacks, hasRainbowField = hasRainbow)
            }
        }
        build.onHitVulns.forEach { v ->
            enemyVulns[v.bucket] = ActiveVulnEntry(v.pct, v.durationTicks, v.limitWeaponClass, v.limitElement)
        }
        build.onHitEnemyCritDmgVulns.forEach { v -> enemyCritDmgVuln = v.pct to v.durationTicks }
        if (EliteSkill.NIGHTMARE_MEMORY in currentEnemy.eliteSkills && nightmareAdapted == null) {
            nightmareAdapted = hitRes.element
        }
        if (build.lifestealPct > 0.0 && multiHitDmg.isPositive) {
            val heal = (multiHitDmg.mulPercent(build.lifestealPct).toDoubleSafe()).toInt().coerceIn(0, playerMaxHp)
            playerHp = min(playerMaxHp, playerHp + heal)
        }
        val critTag = if (hitRes.critTiers > 0) " ✦${hitRes.critTiers}重超爆" else ""
        val blockTag = hitRes.blockedBy?.let { " [受阻:$it]" }.orEmpty()
        logs += "▸ 【${build.weapon.name}】${hits}段$critTag：单段 ${hitRes.totalDamage.formatCn()} | 合计 ${multiHitDmg.formatCn()}$blockTag"
        logs += "  物理当量：${ScaleBenchmarks.describe(hitRes.totalDamage)}"
    }

    private fun settleAttackOutcome(
        turnTotal: BigSci,
        turnMaxSingle: BigSci,
        turnMaxCrit: Int,
        logs: ArrayList<String>,
    ) {
        if (imprintTicks > 0) imprintRecordedDmg += turnTotal
        totalDamageDealt += turnTotal
        if (turnMaxSingle > peakSingleHit) peakSingleHit = turnMaxSingle
        if (turnTotal > peakDps) peakDps = turnTotal
        if (turnMaxCrit > peakCritTier) peakCritTier = turnMaxCrit

        if (!isDummyMode) {
            if (settleEnemyHpAndReflect(turnTotal, logs)) return
            resolveEnemyCounter(logs)
        }
        advanceWorldTicks(TURN_DELTA_TICKS, logs)
    }

    private fun resolveEnemyCounter(logs: ArrayList<String>) {
        val blackChess = playerStatus.getMeter("black_chess", 0.0)
        if (blackChess >= 1.0 && currentEnemy.atk.isPositive) {
            playerStatus.addMeter("black_chess", -1.0)
            logs += "▸ 黑棋发动：完整抵挡敌方整次攻击！（剩余黑棋 ${blackChess.toInt() - 1} 枚）"
            return
        }
        val rawIncoming = currentEnemy.atk.toDoubleSafe().coerceAtMost(playerMaxHp * 2.0)
        if (rawIncoming <= 0.0) return
        val defBuild = compileActiveDefenseSnapshot()
        if (defBuild.evadePct > 0.0 && rng.nextDouble() * STATUS_ROLL_SCALE < defBuild.evadePct) {
            val sanTag = defBuild.sanSnapshot?.let { " [${it.tier.shortLabel} SAN=${it.san.toInt()}]" }.orEmpty()
            logs += "▸ 触发【闪避】（闪避率 ${defBuild.evadePct.toInt()}%$sanTag），完美规避 ${currentEnemy.name} 反击！"
            return
        }
        val mitigated = (rawIncoming * defBuild.mitigationFactor) - defBuild.flatBlock
        val dmg = mitigated.toInt().coerceAtLeast(1)
        playerHp = (playerHp - dmg).coerceAtLeast(0)
        val mitPct = ((1.0 - defBuild.mitigationFactor) * STATUS_ROLL_SCALE).toInt().coerceIn(0, 99)
        val mitNote = if (mitPct > 0 || defBuild.flatBlock > 0) "（减伤 $mitPct% / 格挡 ${defBuild.flatBlock}）" else ""
        logs += "▸ 受到 ${currentEnemy.name} 反击 -$dmg HP$mitNote（剩余 $playerHp/$playerMaxHp）。"
        if (hasSanMechanism && currentSan > 0.0) {
            val nextSan = SanStateMachine.applyHitSanLoss(currentSan)
            playerStatus.setMeter("san", nextSan)
            logs += "▸ 【精神震荡】受击损失理智，当前 SAN=${nextSan.toInt()}/100。"
        }
        if (playerHp <= 0 && companionSupportSummary.hasDeathImmunityOnce && !deathImmunityConsumed) {
            deathImmunityConsumed = true
            playerHp = (playerMaxHp * 0.30).toInt().coerceAtLeast(1)
            logs += "▸ 【篝火庇护/樱花替身】触发致命免死，保留 $playerHp HP 继续迎战！"
            return
        }
        if (playerHp <= 0) {
            outcome = CombatOutcome.LOSE
            logs += "▸ 【撤退】生命归零，被紧急传送回安全区。"
        }
    }

    private fun advanceWorldTicks(
        delta: Int,
        logs: ArrayList<String>,
    ) {
        tick += delta
        swapCdTicks = (swapCdTicks - delta).coerceAtLeast(0)
        dualOutfitSnapshotTicks = (dualOutfitSnapshotTicks - delta).coerceAtLeast(0)
        familiarUltCdTicks = (familiarUltCdTicks - delta).coerceAtLeast(0)
        starPowerCdTicks = (starPowerCdTicks - delta).coerceAtLeast(0)
        starPowerActiveTicks = (starPowerActiveTicks - delta).coerceAtLeast(0)
        supportResonanceTicks = (supportResonanceTicks - delta).coerceAtLeast(0)
        silverKeyCritTicks = (silverKeyCritTicks - delta).coerceAtLeast(0)
        advanceYogIdleStacks(delta)

        // DoT 持续伤害结算（灼烧/流血/剧毒/冻伤）
        val activeDots = enemyStatus.activeDots()
        if (activeDots.isNotEmpty() && outcome == CombatOutcome.ONGOING) {
            val dotBuild = compileActiveDefenseSnapshot()
            val dotBaseAtk = (dotBuild.weapon.baseAtk + BigSci.of(dotBuild.flatAtk)).coerceAtLeast(BigSci.of(500))
            var dotTotal = BigSci.ZERO
            for (dot in activeDots) {
                dotTotal += dotBaseAtk.mulPercent(dot.dotAtkScalePct) * dot.stacks.toDouble()
            }
            dotTotal = (dotTotal * crossWorldIndependentMul).ascendToScale().capInfinityThreshold()
            if (dotTotal.isPositive) {
                totalDamageDealt += dotTotal
                if (imprintTicks > 0) imprintRecordedDmg += dotTotal
                if (!isDummyMode) enemyHp = (enemyHp - dotTotal).coerceAtLeast(BigSci.ZERO)
                logs += "▸ 持续异常（${activeDots.joinToString("/") { it.type.cnName }}）造成 ${dotTotal.formatCn()} 持续伤害！"
                if (!isDummyMode && enemyHp <= BigSci.ZERO) {
                    SelfConvergenceEngine.resolveLethalEnemyOutcome(this, logs, 0.5)
                }
            }
        }

        if (imprintTicks > 0) {
            imprintTicks = (imprintTicks - delta).coerceAtLeast(0)
            if (imprintTicks == 0 && imprintRecordedDmg.isPositive) {
                val burst = (imprintRecordedDmg * IMPRINT_BURST_MUL).capInfinityThreshold()
                totalDamageDealt += burst
                if (!isDummyMode) enemyHp = (enemyHp - burst).coerceAtLeast(BigSci.ZERO)
                logs += "▸ 【刻印】结束引爆：追加造成 ${burst.formatCn()} 伤害！"
                imprintRecordedDmg = BigSci.ZERO
                if (!isDummyMode && outcome == CombatOutcome.ONGOING && enemyHp <= BigSci.ZERO) {
                    SelfConvergenceEngine.resolveLethalEnemyOutcome(this, logs, 0.5)
                }
            }
        }

        val vIter = enemyVulns.entries.iterator()
        while (vIter.hasNext()) {
            val e = vIter.next()
            val nextT = e.value.remainingTicks - delta
            if (nextT <= 0) vIter.remove() else e.value.remainingTicks = nextT
        }
        if (enemyCritDmgVuln.second > 0) {
            val nt = (enemyCritDmgVuln.second - delta).coerceAtLeast(0)
            enemyCritDmgVuln = if (nt == 0) 0.0 to 0 else enemyCritDmgVuln.first to nt
        }
        playerStatus.tickAdvance(delta)
        enemyStatus.tickAdvance(delta)
        firedWeaponsThisTurn.clear()
    }

    private fun advanceYogIdleStacks(delta: Int) {
        val activeSet = if (activeSetIsSub) loadout.subSet else loadout.mainSet
        val hasSilverKey = activeSet.weaponIds.any { it == "ggz_2886" }
        val speedScale = if (hasSilverKey) 2.2 else 1.0
        activeSet.weaponIds.forEach { wid ->
            val w = wid?.let { catalog.weapons[it] } ?: return@forEach
            val isYog = "yog_converge_6star" in w.mechanicIds || "yog_converge_7star" in w.mechanicIds
            if (isYog && w.id !in firedWeaponsThisTurn) {
                val cur = yogWaitTicksByWeapon[w.id] ?: 0.0
                yogWaitTicksByWeapon[w.id] = (cur + delta * speedScale).coerceAtMost(100.0)
            }
        }
    }

    private fun buildReport(
        turnDmg: BigSci,
        maxSingle: BigSci,
        maxCrit: Int,
        logs: List<String>,
        warnings: List<String>,
    ): CombatTurnReport =
        CombatTurnReport(
            tick = tick,
            outcome = outcome,
            turnDamage = turnDmg,
            maxSingleHit = maxSingle,
            maxCritTier = maxCrit,
            enemyHp = enemyHp,
            enemyMaxHp = currentEnemy.maxHp,
            playerHp = playerHp,
            playerMaxHp = playerMaxHp,
            activeSetIsSub = activeSetIsSub,
            swapCdTicks = swapCdTicks,
            logs = logs,
            warnings = warnings.distinct(),
        )
}
