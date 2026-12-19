@file:Suppress("CyclomaticComplexMethod")

package com.mistbell.tavern.v3.feature.era.combat.engine

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.EliteSkill
import com.mistbell.tavern.v3.feature.era.combat.model.ShieldKind
import com.mistbell.tavern.v3.feature.era.combat.model.StatusType
import com.mistbell.tavern.v3.feature.era.combat.model.TriggerMode
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponClass
import kotlin.math.min

private const val SUPPORT_HEAL_RATIO = 0.12
private const val TOGGLE_SPRAY_HEAL_RATIO = 0.25
private const val SUPPORT_RESONANCE_TICKS = 20
private const val SUPPORT_TURN_TICK_COMPENSATION = 10
private const val SILVER_KEY_CRIT_TICKS = 100
private const val SUPPORT_RESONANCE_MUL = 1.5
private const val STAR_POWER_MUL = 2.0
private const val TOGGLE_SPRAY_MUL = 11.0
private const val LEARNED_MAGIC_BONUS_STEP = 1.2
private const val REVIVE_HP_RATIO = 0.5
private const val COUNT_SHIELD_MIT_RATIO = 0.1
private const val REFLECT_DAMAGE_RATIO = 0.12
private const val MIRROR_REFLECT_TRUE_DMG = 50_000.0
private const val HP_LOSS_RATIO = 0.30
private const val HP_LOSS_BLEED_THRESHOLD = 5000.0
private const val BLEED_TICKS = 80
private const val BLEED_DOT_PCT = 500.0
private const val AKASHA_BASE_SPIRIT = 25.0
private const val AKASHA_HP_DIVISOR = 50.0
private const val AKASHA_SPIRIT_MAX = 400.0
private const val AKASHA_PHASE_STEP = 100.0
private const val AKASHA_MAX_PHASE = 3
private const val AKASHA_PHASE_MUL_STEP = 0.8
private const val PERCENT_SCALE = 100.0

internal data class PhaseEvalResult(
    val extraPhaseMul: Double,
    val ignoreShield: Boolean,
)

internal fun CombatSession.resolveSlotPluginsAndPhaseMul(
    slotIdx: Int,
    build: CompiledBuildSnapshot,
    logs: ArrayList<String>,
): PhaseEvalResult {
    triggerOffhandSprays(slotIdx, build, logs)
    val selfLostHp = resolveSelfHpLoss(build, logs)
    var ignoreShield = false
    var extraPhaseMul = playerStatus.stageMultiplier("atk")
    if ("growth_phase_meter" in build.activeMechanics) {
        val spiritGain = AKASHA_BASE_SPIRIT + (selfLostHp / AKASHA_HP_DIVISOR)
        val spirit = playerStatus.addMeter("akasha_spirit", spiritGain, max = AKASHA_SPIRIT_MAX)
        val phase = (spirit / AKASHA_PHASE_STEP).toInt().coerceIn(0, AKASHA_MAX_PHASE)
        playerStatus.setMeter("akasha_phase", phase.toDouble())
        extraPhaseMul *= (1.0 + AKASHA_PHASE_MUL_STEP * phase)
        if (phase >= AKASHA_MAX_PHASE) {
            ignoreShield = true
            logs += "▸ 始源树龙进入【花繁】形态：攻击大幅暴涨且无视常规护盾！"
        }
    }
    extraPhaseMul *= resolveSanGambleMul(build, logs)
    if (toggleSprayActive) extraPhaseMul *= TOGGLE_SPRAY_MUL
    if (supportResonanceTicks > 0) extraPhaseMul *= SUPPORT_RESONANCE_MUL
    if (starPowerActiveTicks > 0) extraPhaseMul *= STAR_POWER_MUL
    if (learnedMagicsCount > 0) extraPhaseMul *= (1.0 + LEARNED_MAGIC_BONUS_STEP * learnedMagicsCount)
    if ("yog_converge_6star" in build.activeMechanics || "yog_converge_7star" in build.activeMechanics) {
        ignoreShield = true
    }
    if (collapseFormActive || build.hasDirectDeath) {
        ignoreShield = true
    }
    return PhaseEvalResult(extraPhaseMul, ignoreShield)
}

private fun CombatSession.triggerOffhandSprays(
    slotIdx: Int,
    build: CompiledBuildSnapshot,
    logs: ArrayList<String>,
) {
    if ("auto_trigger_offhand_sprays" !in build.activeMechanics) return
    val curSet = if (activeSetIsSub) loadout.subSet else loadout.mainSet
    val offhandSlots =
        curSet.weaponIds.mapIndexedNotNull { i, id ->
            val w = if (i != slotIdx) GearCatalogLoader.resolveWeapon(catalog, id) else null
            if (w != null && w.weaponClass == WeaponClass.SPRAY && w.triggerMode != TriggerMode.TOGGLE_SPRAY) {
                i to w
            } else {
                null
            }
        }
    if (offhandSlots.isEmpty()) return
    val hasRainbow = EliteSkill.RAINBOW_FIELD in currentEnemy.eliteSkills
    for ((sprayIdx, _) in offhandSlots) {
        val sprayBuild =
            AffixRuleEngine.compileForWeapon(catalog, loadout, buildLiveEvalContext(sprayIdx), worldRules)
                ?: continue
        sprayBuild.onHitApplyStatuses.forEach { st ->
            if (rng.nextDouble() * PERCENT_SCALE < st.chancePct) {
                enemyStatus.applyStatus(st.status, st.durationTicks, st.stacks, hasRainbowField = hasRainbow)
            }
        }
        sprayBuild.onHitVulns.forEach { v ->
            enemyVulns[v.bucket] = CombatSession.ActiveVulnEntry(v.pct, v.durationTicks, v.limitWeaponClass, v.limitElement)
        }
        sprayBuild.onHitEnemyCritDmgVulns.forEach { v -> enemyCritDmgVuln = v.pct to v.durationTicks }
        if ("silver_key_crit_10s" in sprayBuild.activeMechanics) {
            silverKeyCritTicks = SILVER_KEY_CRIT_TICKS
        }
        supportResonanceTicks = maxOf(supportResonanceTicks, SUPPORT_RESONANCE_TICKS)
    }
    logs += "▸ 夜光连携自动触发非手持喷雾：${offhandSlots.joinToString("、") { it.second.name }}（已生效异常/易伤/共鸣）"
}

private fun CombatSession.resolveSelfHpLoss(
    build: CompiledBuildSnapshot,
    logs: ArrayList<String>,
): Int {
    if ("hp_loss_bleed_execute" !in build.activeMechanics) return 0
    val selfLostHp = (playerHp * HP_LOSS_RATIO).toInt().coerceAtLeast(1)
    playerHp = (playerHp - selfLostHp).coerceAtLeast(1)
    val accLoss = playerStatus.addMeter("hp_loss_acc", selfLostHp.toDouble())
    if (accLoss >= HP_LOSS_BLEED_THRESHOLD) {
        playerStatus.setMeter("hp_loss_acc", accLoss - HP_LOSS_BLEED_THRESHOLD)
        playerStatus.setMeter("hp_loss_execute_ready", 1.0)
        enemyStatus.applyStatus(StatusType.BLEED, BLEED_TICKS, dotAtkScalePct = BLEED_DOT_PCT)
        logs += "▸ 生命残痕触发：累计损血达标，施加高额流血并解锁普通/精英斩杀！"
    }
    return selfLostHp
}

private fun CombatSession.resolveSanGambleMul(
    build: CompiledBuildSnapshot,
    logs: ArrayList<String>,
): Double {
    val prevSnap = build.sanSnapshot ?: return 1.0
    val outcome =
        SanStateMachine.performAttackSanCheck(
            currentSan = currentSan,
            config = prevSnap.config,
            rng = rng,
        )
    playerStatus.setMeter("san", outcome.nextSan)
    val nextSnap = outcome.snapshot
    // 若本拍检定导致 SAN 跨档或继续下降，立即补齐独立全伤桶差值，避免延迟一回合生效
    val prevFactor = 1.0 + prevSnap.dmgBucketPct / PERCENT_SCALE
    val nextFactor = 1.0 + nextSnap.dmgBucketPct / PERCENT_SCALE
    val tierDeltaMul = if (prevFactor > 0.0) nextFactor / prevFactor else 1.0
    val madMul = outcome.madnessMul
    return if (madMul != null) {
        lastSanMadnessMul = madMul
        val mulText = "%.2f".format(madMul)
        val pctText = "%.1f%%".format(madMul * PERCENT_SCALE)
        logs += "▸ 【伦道夫·SAN=0 疯狂赌局】理智归零触发疯狂倍率 ×$mulText（$pctText）+ 独立全伤 +${nextSnap.dmgBucketPct.toInt()}%！"
        tierDeltaMul * madMul
    } else {
        lastSanMadnessMul = null
        val checkTag = if (outcome.passed) "成功" else "失守"
        val bonusTag =
            when (nextSnap.tier) {
                SanTier.HIGH_SAN -> "闪避+${nextSnap.evadePct.toInt()}% / 减伤+${nextSnap.mitigationPct.toInt()}%"
                SanTier.LOW_SAN -> "独立全伤+${nextSnap.dmgBucketPct.toInt()}%"
                SanTier.MADNESS -> "疯狂赌局就绪"
            }
        val prevInt = outcome.previousSan.toInt()
        val nextInt = outcome.nextSan.toInt()
        logs += "▸ 【SAN检定$checkTag】d100=${outcome.roll}，SAN $prevInt→$nextInt（${nextSnap.tier.shortLabel}：$bonusTag）"
        tierDeltaMul
    }
}

internal fun CombatSession.handleNonAttackSupportWeapon(
    build: CompiledBuildSnapshot,
    logs: ArrayList<String>,
) {
    if (build.weapon.triggerMode == TriggerMode.TOGGLE_SPRAY) {
        toggleSprayActive = !toggleSprayActive
        if (toggleSprayActive) {
            logs += "▸ 【${build.weapon.name}】开启持续增益形态（不产生攻击伤害）：全伤大幅飙升！"
        } else {
            val heal = (playerMaxHp * TOGGLE_SPRAY_HEAL_RATIO).toInt().coerceAtLeast(1)
            playerHp = min(playerMaxHp, playerHp + heal)
            familiarUltCdTicks = (familiarUltCdTicks / 2).coerceAtLeast(0)
            logs += "▸ 【${build.weapon.name}】关闭进入回复态（不产生攻击伤害）：回复 +$heal HP 并缩减使魔冷却！"
        }
        return
    }
    val hasRainbow = EliteSkill.RAINBOW_FIELD in currentEnemy.eliteSkills
    var statusCount = 0
    build.onHitApplyStatuses.forEach { st ->
        if (rng.nextDouble() * PERCENT_SCALE < st.chancePct) {
            enemyStatus.applyStatus(st.status, st.durationTicks, st.stacks, hasRainbowField = hasRainbow)
            statusCount++
        }
    }
    build.onHitVulns.forEach { v ->
        enemyVulns[v.bucket] =
            CombatSession.ActiveVulnEntry(
                v.pct,
                v.durationTicks + SUPPORT_TURN_TICK_COMPENSATION,
                v.limitWeaponClass,
                v.limitElement,
            )
    }
    build.onHitEnemyCritDmgVulns.forEach { v -> enemyCritDmgVuln = v.pct to (v.durationTicks + SUPPORT_TURN_TICK_COMPENSATION) }
    val heal = (playerMaxHp * SUPPORT_HEAL_RATIO).toInt().coerceAtLeast(1)
    playerHp = min(playerMaxHp, playerHp + heal)
    supportResonanceTicks = SUPPORT_RESONANCE_TICKS + SUPPORT_TURN_TICK_COMPENSATION
    if ("silver_key_crit_10s" in build.activeMechanics) {
        silverKeyCritTicks = SILVER_KEY_CRIT_TICKS + SUPPORT_TURN_TICK_COMPENSATION
        logs += "▸ 【${build.weapon.name}】发动【万物归一】：暴击率 +70%（持续 10 秒），并经【门之匙】共鸣强化尤格·索托斯！"
        return
    }
    val extraNote =
        if (statusCount > 0 || build.onHitVulns.isNotEmpty()) {
            "并施加辅助异常/易伤"
        } else {
            "并激发 2 秒辅助共鸣(+50%伤)"
        }
    logs += "▸ 【${build.weapon.name}】发动辅助效果（零攻击伤害）：回复 +$heal HP，$extraNote！"
}

internal fun CombatSession.applyEnemyShieldMitigation(
    rawDmg: BigSci,
    bypassDmg: BigSci,
    hits: Int,
    ignoreShield: Boolean,
    logs: ArrayList<String>,
): BigSci {
    val skipShield = isDummyMode || ignoreShield || !rawDmg.isPositive
    return when {
        skipShield -> rawDmg
        currentEnemy.shieldKind == ShieldKind.BARRIER -> resolveBarrierShield(rawDmg, bypassDmg, logs)
        currentEnemy.shieldKind == ShieldKind.COUNT -> resolveCountShield(rawDmg, bypassDmg, hits, logs)
        else -> rawDmg
    }
}

private fun CombatSession.resolveBarrierShield(
    rawDmg: BigSci,
    bypassDmg: BigSci,
    logs: ArrayList<String>,
): BigSci {
    if (!enemyShieldRemaining.isPositive) return rawDmg
    val normalPart = (rawDmg - bypassDmg).coerceAtLeast(BigSci.ZERO)
    return if (normalPart <= enemyShieldRemaining) {
        enemyShieldRemaining = (enemyShieldRemaining - normalPart).coerceAtLeast(BigSci.ZERO)
        logs += "▸ 敌方【耐久盾】吸收 ${normalPart.formatCn()}（剩余 ${enemyShieldRemaining.formatCn()}）。"
        bypassDmg
    } else {
        val overflow = normalPart - enemyShieldRemaining
        enemyShieldRemaining = BigSci.ZERO
        logs += "▸ 【护盾击破】${currentEnemy.name} 的耐久护盾已粉碎！"
        overflow + bypassDmg
    }
}

private fun CombatSession.resolveCountShield(
    rawDmg: BigSci,
    bypassDmg: BigSci,
    hits: Int,
    logs: ArrayList<String>,
): BigSci {
    if (enemyShieldCount <= 0) return rawDmg
    val breakHits = hits.coerceAtLeast(1)
    enemyShieldCount = (enemyShieldCount - breakHits).coerceAtLeast(0)
    return if (enemyShieldCount == 0) {
        logs += "▸ 【次数盾击破】${currentEnemy.name} 的次数防线已彻底瓦解！"
        rawDmg
    } else {
        logs += "▸ 敌方【次数盾】抵消常规伤害（剩余 $enemyShieldCount 层）。"
        val normalPart = (rawDmg - bypassDmg).coerceAtLeast(BigSci.ZERO) * COUNT_SHIELD_MIT_RATIO
        normalPart + bypassDmg
    }
}

internal fun CombatSession.settleEnemyHpAndReflect(
    turnTotal: BigSci,
    logs: ArrayList<String>,
): Boolean {
    enemyHp = (enemyHp - turnTotal).coerceAtLeast(BigSci.ZERO)
    var battleEnded =
        if (enemyHp <= BigSci.ZERO) {
            SelfConvergenceEngine.resolveLethalEnemyOutcome(this, logs, REVIVE_HP_RATIO)
        } else {
            false
        }
    if (!battleEnded && EliteSkill.REFLECT in currentEnemy.eliteSkills && turnTotal.isPositive) {
        resolveReflectDamage(logs)
        battleEnded = outcome != CombatOutcome.ONGOING
    }
    return battleEnded
}

private fun CombatSession.resolveReflectDamage(logs: ArrayList<String>) {
    val blackChess = playerStatus.getMeter("black_chess", 0.0)
    when {
        companionSupportSummary.hasMirrorReflect -> {
            val bounce = BigSci.of(MIRROR_REFLECT_TRUE_DMG)
            if (!isDummyMode) {
                enemyHp = (enemyHp - bounce).coerceAtLeast(BigSci.ZERO)
            }
            logs += "▸ 【魔镜反射】折射敌方【反射】因果反震，反伤敌方 ${bounce.formatCn()} 真实伤害！"
            if (!isDummyMode && enemyHp <= BigSci.ZERO) {
                SelfConvergenceEngine.resolveLethalEnemyOutcome(this, logs, REVIVE_HP_RATIO)
            }
        }
        selfConvergence -> {
            logs += "▸ 【时空收束·因果唯一性】免疫敌方【反射】因果反震，本体存在质量毫发无损！"
        }
        blackChess >= 1.0 -> {
            playerStatus.addMeter("black_chess", -1.0)
            logs += "▸ 黑棋抵挡了敌方【反射】反震！（剩余黑棋 ${blackChess.toInt() - 1} 枚）"
        }
        else -> {
            val reflectDmg = (playerMaxHp * REFLECT_DAMAGE_RATIO).toInt().coerceAtLeast(1)
            val minHpFloor = if (starPowerActiveTicks > 0) 1 else 0
            playerHp = (playerHp - reflectDmg).coerceAtLeast(minHpFloor)
            logs += "▸ 敌方触发【反射】：反震造成 -$reflectDmg HP（剩余 $playerHp/$playerMaxHp）。"
            if (playerHp <= 0) {
                outcome = CombatOutcome.LOSE
                logs += "▸ 【撤退】承受反射伤害生命归零，被紧急传送回安全区。"
            }
        }
    }
}
