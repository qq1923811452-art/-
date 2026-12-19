@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooManyFunctions",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolRequest
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatAction
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatOutcome
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatSession
import com.mistbell.tavern.v3.feature.era.combat.engine.CombatTurnReport
import com.mistbell.tavern.v3.feature.era.combat.engine.SanTier
import com.mistbell.tavern.v3.feature.era.combat.engine.aggregateLiveStats
import com.mistbell.tavern.v3.feature.era.combat.engine.currentSanSnapshot
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.EliteSkill
import com.mistbell.tavern.v3.feature.era.combat.model.EnemyDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponClass
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponDef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val DUMMY_TUNABLE_SKILLS =
    listOf(
        EliteSkill.DARK_FIELD,
        EliteSkill.NIGHTMARE_MEMORY,
        EliteSkill.CRYSTAL,
        EliteSkill.RAINBOW_FIELD,
        EliteSkill.IRON_WALL,
        EliteSkill.HARMONY_FIELD,
        EliteSkill.CHAOS_FIELD,
    )

/**
 * 通用 `@MBCOMBAT` 实时战术战斗与 BOSS 房测伤界面：
 * 直接驱动既有 CombatSession 数值引擎（零改动数值逻辑），结束时调用 encodeCombatResult 回传 ERB。
 */
@Composable
internal fun EraCombatArenaSheet(
    request: CombatProtocolRequest,
    sessionKey: String,
    gameDir: String?,
    isLandscape: Boolean,
    canSubmit: Boolean = true,
    onFinish: (String) -> Boolean,
) {
    val catalog by
        produceState<GearCatalog?>(initialValue = null, gameDir) {
            value = withContext(Dispatchers.IO) { EraCharaCatalogCache.getOrLoad(gameDir) }
        }
    val isDummy = request.mode.equals("DUMMY", ignoreCase = true)

    val loadedCatalog = catalog
    val combatSession =
        remember(sessionKey, loadedCatalog) {
            val cat = loadedCatalog ?: return@remember null
            val enemy =
                cat.enemies[request.enemyId]
                    ?: EnemyDef(
                        id = request.enemyId,
                        name = if (isDummy) "无限测伤靶标" else "未知强敌",
                        world = request.worldId,
                        isBoss = !isDummy,
                        isDummy = isDummy,
                        maxHp = if (isDummy) BigSci.of(1e30) else BigSci.of(10000),
                        defaultPlaneMitLv = request.planeMitLv,
                    )
            CombatSession(
                catalog = cat,
                loadout = request.loadout,
                enemyDef = enemy,
                isDummyMode = isDummy,
                initialPlaneMitLv = request.planeMitLv,
                companionIds = request.companionIds,
                unitStats = request.unitStats,
                achievementBonus = request.achievementBonus,
                marriedCount = request.marriedCount,
                starPowerPrecharged = request.starPowerPrecharged,
                learnedMagicsCount = request.learnedMagicsCount,
                activeWorldId = request.worldId,
                // 若后期需要“非木桩且未自身收束时锁异界”，可改为 !isDummy && !request.selfConvergence
                enforceConvergenceGate = false,
                selfConvergence = request.selfConvergence,
                initialCollapseForm = request.initialCollapseForm,
                baseHp = request.baseHp,
            )
        }

    var turnSeq by remember(sessionKey) { mutableIntStateOf(0) }
    var lastReport by remember(sessionKey) { mutableStateOf<CombatTurnReport?>(null) }
    val combatLogs = remember(sessionKey) { mutableStateListOf<String>() }
    var submitting by remember(sessionKey) { mutableStateOf(false) }
    var pendingImmediateExit by remember(sessionKey) { mutableStateOf(false) }
    var totalStatsDialogOpen by remember(sessionKey) { mutableStateOf(false) }

    LaunchedEffect(combatSession) {
        if (combatSession != null && combatLogs.isEmpty()) {
            val modeLabel = if (isDummy) "BOSS 房测伤已就绪" else "遭遇目标【${combatSession.currentEnemy.name}】"
            combatLogs += "▸ $modeLabel，点击下方武器发起攻击或双切连携！"
        }
    }

    val dispatchAction: (CombatAction) -> Unit = { action ->
        val s = combatSession
        if (s != null && s.outcome == CombatOutcome.ONGOING && !submitting) {
            val report = s.step(action)
            lastReport = report
            turnSeq++
            report.logs.forEach { line ->
                combatLogs += line
                if (combatLogs.size > 40) combatLogs.removeAt(0)
            }
            report.warnings.forEach { warn ->
                combatLogs += "⚠ $warn"
                if (combatLogs.size > 40) combatLogs.removeAt(0)
            }
        }
    }

    val submitSettlement: () -> Boolean = submit@{
        if (submitting) return@submit true
        val s = combatSession
        val payload =
            if (s != null) {
                val outcomeCode =
                    when (s.outcome) {
                        CombatOutcome.WIN -> "WIN"
                        CombatOutcome.LOSE -> "LOSE"
                        CombatOutcome.DUMMY_DONE -> "DUMMY"
                        CombatOutcome.RETREAT, CombatOutcome.ONGOING -> if (isDummy) "DUMMY" else "RETREAT"
                    }
                val crystal = if (outcomeCode == "WIN") s.currentEnemy.crystalReward else 0
                val drops = if (outcomeCode == "WIN") s.currentEnemy.drops else emptyList()
                CombatProtocolParser.encodeCombatResult(
                    outcome = outcomeCode,
                    enemyName = s.currentEnemy.name,
                    peakSingleHit = s.peakSingleHit,
                    peakDps = s.peakDps,
                    peakCritTier = s.peakCritTier,
                    ticks = s.tick,
                    crystal = crystal,
                    drops = drops,
                )
            } else {
                CombatProtocolParser.encodeCombatResult(
                    outcome = if (isDummy) "DUMMY" else "RETREAT",
                    enemyName = request.enemyId,
                    peakSingleHit = BigSci.ZERO,
                    peakDps = BigSci.ZERO,
                    peakCritTier = 0,
                    ticks = 0,
                    crystal = 0,
                    drops = emptyList(),
                )
            }
        val sent = onFinish(payload)
        if (sent) {
            submitting = true
            pendingImmediateExit = false
        }
        sent
    }

    val requestImmediateExit: () -> Unit = {
        if (!submitting) {
            val s = combatSession
            if (s != null && s.outcome == CombatOutcome.ONGOING) {
                dispatchAction(CombatAction.Retreat)
            }
            if (!submitSettlement()) {
                pendingImmediateExit = true
            }
        }
    }

    LaunchedEffect(pendingImmediateExit, canSubmit, submitting) {
        if (pendingImmediateExit && canSubmit && !submitting) {
            submitSettlement()
        }
    }

    // 通过读取 turnSeq 触发每回合（含结算态）UI 重绘
    val seqSnapshot = turnSeq

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(StigmaBrushes.HeroCard)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = if (isLandscape) 14.dp else 10.dp, vertical = 8.dp),
        ) {
            if (combatSession == null || loadedCatalog == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "正在同步星穹战备图鉴与战斗引擎……",
                            color = StigmaPalette.StigmaGoldBright,
                            style = EraStigmaTypography.titleSmall,
                        )
                        StigmaActionChip(
                            label = if (isDummy) "结束测伤" else "战术撤离",
                            onClick = requestImmediateExit,
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                            height = 28.dp,
                            shape = StigmaShape.Chip,
                        )
                    }
                }
            } else {
                val enemy = combatSession.currentEnemy
                val hpRatio =
                    if (isDummy) {
                        1f
                    } else if (enemy.maxHp.isPositive) {
                        (combatSession.enemyHp / enemy.maxHp).toDoubleSafe().toFloat().coerceIn(0f, 1f)
                    } else {
                        0f
                    }

                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // 顶部敌方状态与血条（含护盾/强韧外壳/根性/复活状态 + 战中总加成入口）
                    CombatEnemyHeader(
                        session = combatSession,
                        enemy = enemy,
                        enemyHp = combatSession.enemyHp,
                        hpRatio = hpRatio,
                        planeMitLv = combatSession.planeMitLv,
                        isDummy = isDummy,
                        tick = combatSession.tick,
                        marriedCount = request.marriedCount,
                        gameDir = gameDir,
                        onOpenTotalStats = { totalStatsDialogOpen = true },
                        onRetreat = requestImmediateExit,
                    )

                    // 中央战况与实时伤害展示区
                    if (isLandscape) {
                        Row(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CombatTelemetryPanel(
                                session = combatSession,
                                lastReport = lastReport,
                                isDummy = isDummy,
                                seqSnapshot = seqSnapshot,
                                onUpdateDummy = { lv, skills ->
                                    dispatchAction(CombatAction.UpdateDummy(lv, skills))
                                },
                                modifier = Modifier.weight(1.1f).fillMaxHeight(),
                            )
                            CombatFeedPanel(
                                logs = combatLogs,
                                modifier = Modifier.weight(0.95f).fillMaxHeight(),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CombatTelemetryPanel(
                                session = combatSession,
                                lastReport = lastReport,
                                isDummy = isDummy,
                                seqSnapshot = seqSnapshot,
                                onUpdateDummy = { lv, skills ->
                                    dispatchAction(CombatAction.UpdateDummy(lv, skills))
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            CombatFeedPanel(
                                logs = combatLogs,
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    }

                    StigmaDivider()

                    // 底部战术操作面板：玩家血条 + 3把武器卡 + 双切/切套/星灵权能/使魔奥义/喷雾 + SAN/总加成入口
                    CombatActionDeck(
                        session = combatSession,
                        loadout = request.loadout,
                        catalog = loadedCatalog,
                        gameDir = gameDir,
                        seqSnapshot = seqSnapshot,
                        onOpenTotalStats = { totalStatsDialogOpen = true },
                        onAction = dispatchAction,
                    )
                }
            }
        }

        if (totalStatsDialogOpen && combatSession != null) {
            val liveStats = remember(combatSession, seqSnapshot) { combatSession.aggregateLiveStats() }
            EraTotalStatsDetailDialog(
                snapshot = liveStats,
                isLandscape = isLandscape,
                onDismiss = { totalStatsDialogOpen = false },
            )
        }

        // 结算覆盖层：置于外层 Box 之上（不能放在 StigmaCard 的 Column 内部，否则会被 fillMaxSize() 挤到 0 高度不可见）
        val activeSession = combatSession
        val activeCatalog = loadedCatalog
        if (activeSession != null && activeCatalog != null) {
            val isSettled = seqSnapshot >= 0 && activeSession.outcome != CombatOutcome.ONGOING
            if (isSettled) {
                CombatSettlementOverlay(
                    session = activeSession,
                    catalog = activeCatalog,
                    isDummy = isDummy,
                    submitting = submitting,
                    onConfirm = { submitSettlement() },
                )
            }
        }
    }
}

@Composable
private fun CombatEnemyHeader(
    session: CombatSession,
    enemy: EnemyDef,
    enemyHp: BigSci,
    hpRatio: Float,
    planeMitLv: Int,
    isDummy: Boolean,
    tick: Int,
    marriedCount: Int,
    gameDir: String?,
    onOpenTotalStats: () -> Unit,
    onRetreat: () -> Unit,
) {
    val accent = if (isDummy) StigmaPalette.CyanGlow else StigmaPalette.Crimson
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(StigmaShape.CardSmall)
                .background(StigmaBrushes.InsetPanel)
                .border(0.85.dp, accent.copy(alpha = 0.55f), StigmaShape.CardSmall)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EraFuncIcon(
                iconKey = if (isDummy) EraIconKey.DUMMY else EraIconKey.COMBAT,
                gameDir = gameDir,
                size = 28.dp,
                accent = accent,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = enemy.name,
                        color = StigmaPalette.TextPrimary,
                        style = EraStigmaTypography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val modeLabel =
                        when {
                            isDummy -> "BOSS 房靶标"
                            enemy.isBoss -> "BOSS"
                            else -> "战区目标"
                        }
                    StigmaBadge(
                        label = modeLabel,
                        accent = accent,
                        backgroundColor = accent.copy(alpha = 0.16f),
                    )
                    if (planeMitLv > 0) {
                        StigmaBadge(
                            label = "位面减伤 Lv.$planeMitLv",
                            accent = StigmaPalette.StarlightHighlight,
                            backgroundColor = StigmaPalette.HonkaiVioletSoft,
                        )
                    }
                    if (marriedCount > 0) {
                        StigmaBadge(
                            label = "♥ 誓约共振 ×${100 + 10 * marriedCount}%",
                            accent = StigmaPalette.RoseAccent,
                            backgroundColor = StigmaPalette.RoseSoft,
                        )
                    }
                    if (session.selfConvergence || session.convergedWorldsCount > 0) {
                        StigmaBadge(
                            label = "◈ 时空收束 ${session.convergedWorldsCount}/12",
                            accent = StigmaPalette.StarlightHighlight,
                            backgroundColor = StigmaPalette.HonkaiVioletSoft,
                        )
                    }
                    if (session.variantResonance.totalMultiplier > 1.0) {
                        StigmaBadge(
                            label = "✦ 同源共鸣 ×${formatBigPctText(session.variantResonance.totalMultiplier)}",
                            accent = StigmaPalette.StigmaGoldBright,
                            backgroundColor = StigmaPalette.StigmaGoldSoft,
                        )
                    }
                    if (!isDummy && session.enemyShieldRemaining.isPositive) {
                        StigmaBadge(
                            label = "耐久盾 ${session.enemyShieldRemaining.formatCn()}",
                            accent = StigmaPalette.CyanGlow,
                            backgroundColor = StigmaPalette.CyanSoft,
                        )
                    } else if (!isDummy && session.enemyShieldCount > 0) {
                        StigmaBadge(
                            label = "次数盾 ${session.enemyShieldCount}层",
                            accent = StigmaPalette.CyanGlow,
                            backgroundColor = StigmaPalette.CyanSoft,
                        )
                    }
                    if (session.enemyToughShellCharges > 0) {
                        StigmaBadge(
                            label = "强韧外壳",
                            accent = StigmaPalette.StigmaGoldBright,
                            backgroundColor = StigmaPalette.StigmaGoldSoft,
                        )
                    }
                }
                if (enemy.eliteSkills.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        enemy.eliteSkills.forEach { sk ->
                            Text(
                                text = sk.cnName,
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 8.5.sp,
                                modifier =
                                    Modifier
                                        .clip(StigmaShape.Pill)
                                        .background(StigmaPalette.StigmaGoldSoft)
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
            Text(
                text = "T+${tick / 10}.${tick % 10}s",
                color = StigmaPalette.TextTertiary,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
            StigmaActionChip(
                label = "✦ 总加成",
                onClick = onOpenTotalStats,
                accent = StigmaPalette.StigmaGoldBright,
                backgroundColor = StigmaPalette.StigmaGoldSoft,
                height = 26.dp,
                shape = StigmaShape.Chip,
            )
            StigmaActionChip(
                label = if (isDummy) "结束测伤" else "战术撤离",
                onClick = onRetreat,
                accent = StigmaPalette.Crimson,
                backgroundColor = StigmaPalette.CrimsonSoft,
                height = 26.dp,
                shape = StigmaShape.Chip,
            )
        }
        // HP 血条
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StigmaProgressBar(
                progress = hpRatio,
                height = 7.dp,
                startColor = if (isDummy) StigmaPalette.CyanGlow else StigmaPalette.Crimson,
                endColor = if (isDummy) StigmaPalette.Emerald else StigmaPalette.StigmaGoldBright,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (isDummy) "∞ 无限生命靶标" else "${enemyHp.formatCn(2)} / ${enemy.maxHp.formatCn(2)}",
                color = if (isDummy) StigmaPalette.CyanGlow else StigmaPalette.TextPrimary,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun CombatTelemetryPanel(
    session: CombatSession,
    lastReport: CombatTurnReport?,
    isDummy: Boolean,
    seqSnapshot: Int,
    onUpdateDummy: (Int, Set<EliteSkill>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val peakText = if (session.peakSingleHit.isPositive) session.peakSingleHit.formatCn(2) else "—"
    val dpsText = if (session.peakDps.isPositive) session.peakDps.formatCn(2) else "—"
    val lastTurnText =
        lastReport?.turnDamage?.takeIf { it.isPositive }?.formatCn(2)
            ?: if (seqSnapshot > 0) "0" else "等待出手"
    val scaleDesc =
        if (session.peakSingleHit.isPositive) {
            ScaleBenchmarks.describe(session.peakSingleHit)
        } else {
            "点击武器发起攻击以校准当量"
        }

    Column(
        modifier =
            modifier
                .clip(StigmaShape.CardSmall)
                .background(StigmaBrushes.InsetPanel)
                .border(0.75.dp, StigmaPalette.StigmaGoldHairline, StigmaShape.CardSmall)
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // 核心伤害展示台
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(StigmaShape.Chip)
                    .background(
                        Brush.horizontalGradient(
                            listOf(StigmaPalette.HonkaiVioletSoft, StigmaPalette.SurfaceCard, StigmaPalette.StigmaGoldSoft),
                        ),
                    )
                    .border(0.8.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Chip)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "本拍合计伤害",
                        color = StigmaPalette.TextTertiary,
                        style = EraStigmaTypography.labelSmall,
                    )
                    if (session.peakCritTier > 0) {
                        StigmaBadge(
                            label = "✦ 最高 ${session.peakCritTier} 重超爆",
                            accent = StigmaPalette.StigmaGoldBright,
                            backgroundColor = StigmaPalette.StigmaGoldSoft,
                        )
                    }
                }
                Text(
                    text = lastTurnText,
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 19.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "物理当量：$scaleDesc",
                    color = StigmaPalette.CyanGlow,
                    style = EraStigmaTypography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 峰值统计双格
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CombatMetricBox("单发峰值", peakText, StigmaPalette.StigmaGoldBright, Modifier.weight(1f))
            CombatMetricBox("秒伤峰值 (DPS)", dpsText, StigmaPalette.Crimson, Modifier.weight(1f))
        }

        // BOSS 房专属实时靶标调控台（减伤等级 + 精英力场）
        if (isDummy) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "位面减伤",
                        color = StigmaPalette.TextTertiary,
                        style = EraStigmaTypography.labelSmall,
                    )
                    StigmaActionChip("-5", {
                        onUpdateDummy((session.planeMitLv - 5).coerceAtLeast(0), session.currentEnemy.eliteSkills)
                    }, accent = StigmaPalette.CyanGlow, height = 22.dp, shape = StigmaShape.Chip)
                    StigmaActionChip("-1", {
                        onUpdateDummy((session.planeMitLv - 1).coerceAtLeast(0), session.currentEnemy.eliteSkills)
                    }, accent = StigmaPalette.CyanGlow, height = 22.dp, shape = StigmaShape.Chip)
                    Text(
                        text = "Lv.${session.planeMitLv}",
                        color = StigmaPalette.StigmaGoldBright,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    StigmaActionChip("+1", {
                        onUpdateDummy((session.planeMitLv + 1).coerceAtMost(50), session.currentEnemy.eliteSkills)
                    }, accent = StigmaPalette.StigmaGoldBright, height = 22.dp, shape = StigmaShape.Chip)
                    StigmaActionChip("+5", {
                        onUpdateDummy((session.planeMitLv + 5).coerceAtMost(50), session.currentEnemy.eliteSkills)
                    }, accent = StigmaPalette.Crimson, height = 22.dp, shape = StigmaShape.Chip)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    DUMMY_TUNABLE_SKILLS.forEach { sk ->
                        val active = sk in session.currentEnemy.eliteSkills
                        StigmaActionChip(
                            label = sk.cnName,
                            onClick = {
                                val next =
                                    if (active) {
                                        session.currentEnemy.eliteSkills - sk
                                    } else {
                                        session.currentEnemy.eliteSkills + sk
                                    }
                                onUpdateDummy(session.planeMitLv, next)
                            },
                            accent = if (active) StigmaPalette.TextOnGold else StigmaPalette.TextSecondary,
                            backgroundColor = if (active) StigmaPalette.StigmaGoldBright else StigmaPalette.GlassSoft,
                            height = 23.dp,
                            shape = StigmaShape.Pill,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CombatMetricBox(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = StigmaShape.Chip,
        color = StigmaPalette.SurfaceCard.copy(alpha = 0.85f),
        border = BorderStroke(0.65.dp, accent.copy(alpha = 0.42f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
            Text(
                text = value,
                color = accent,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CombatFeedPanel(
    logs: List<String>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.scrollToItem(logs.lastIndex)
        }
    }
    Column(
        modifier =
            modifier
                .clip(StigmaShape.CardSmall)
                .background(StigmaBrushes.InsetPanel)
                .border(0.7.dp, StigmaPalette.StarlightSoft, StigmaShape.CardSmall)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        StigmaSectionTitle(title = "战况实录", trailingText = "${logs.size} 条")
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            itemsIndexed(logs) { idx, line ->
                val isRecent = idx >= logs.size - 2
                val color =
                    when {
                        line.startsWith("⚠") -> StigmaPalette.Crimson
                        line.contains("超爆") || line.contains("讨伐成功") -> StigmaPalette.StigmaGoldBright
                        line.contains("物理当量") -> StigmaPalette.CyanGlow
                        isRecent -> StigmaPalette.TextPrimary
                        else -> StigmaPalette.TextSecondary
                    }
                Text(
                    text = line,
                    color = color,
                    fontSize = 10.5.sp,
                    lineHeight = 14.5.sp,
                )
            }
        }
    }
}

@Composable
private fun CombatActionDeck(
    session: CombatSession,
    loadout: com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState,
    catalog: GearCatalog,
    gameDir: String?,
    seqSnapshot: Int,
    onOpenTotalStats: () -> Unit,
    onAction: (CombatAction) -> Unit,
) {
    val activeSet = if (session.activeSetIsSub) loadout.subSet else loadout.mainSet
    val weapons: List<WeaponDef?> =
        (0 until 3).map { idx ->
            activeSet.weaponIds.getOrNull(idx)?.let { GearCatalogLoader.resolveWeapon(catalog, it) }
        }
    val validAttackSlots =
        weapons.mapIndexedNotNull { idx, w ->
            if (w != null && !w.isNonAttackSupport()) idx else null
        }
    val spraySlot =
        weapons.indexOfFirst { it?.triggerMode == com.mistbell.tavern.v3.feature.era.combat.model.TriggerMode.TOGGLE_SPRAY }
            .takeIf { it >= 0 }
            ?: weapons.indexOfFirst { it?.weaponClass == WeaponClass.SPRAY }.takeIf { it >= 0 }
    val familiarDef = loadout.familiarId?.let { GearCatalogLoader.resolveFamiliar(catalog, it) }
    val playerHpRatio = (session.playerHp.toFloat() / session.playerMaxHp.coerceAtLeast(1)).coerceIn(0f, 1f)
    val sanSnap = remember(session, seqSnapshot) { session.currentSanSnapshot() }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // 玩家生命条与当前套装/增益状态
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StigmaBadge(
                label = if (session.activeSetIsSub) "备用套" else "主套",
                accent = if (session.activeSetIsSub) StigmaPalette.StarlightHighlight else StigmaPalette.StigmaGoldBright,
                backgroundColor = if (session.activeSetIsSub) StigmaPalette.HonkaiVioletSoft else StigmaPalette.StigmaGoldSoft,
            )
            if (session.dualOutfitSnapshotTicks > 0) {
                StigmaBadge(
                    label = "双服 ${session.dualOutfitSnapshotTicks / 10.0}s",
                    accent = StigmaPalette.Emerald,
                    backgroundColor = StigmaPalette.EmeraldSoft,
                )
            }
            if (session.starPowerActiveTicks > 0) {
                StigmaBadge(
                    label = "✦ 星灵断裂 ${session.starPowerActiveTicks / 10.0}s",
                    accent = StigmaPalette.StigmaGoldBright,
                    backgroundColor = StigmaPalette.StigmaGoldSoft,
                )
            }
            if (session.toggleSprayActive) {
                StigmaBadge(
                    label = "喷雾激活",
                    accent = StigmaPalette.CyanGlow,
                    backgroundColor = StigmaPalette.CyanSoft,
                )
            }
            if (session.collapseFormActive) {
                StigmaBadge(
                    label = "◈ ${session.collapseFormPeakLabel}",
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                )
            }
            if (sanSnap != null) {
                val sanAccent = sanTierAccent(sanSnap.tier)
                val sanDetail =
                    when (sanSnap.tier) {
                        SanTier.HIGH_SAN -> "闪${sanSnap.evadePct.toInt()}%/减${sanSnap.mitigationPct.toInt()}%"
                        SanTier.LOW_SAN -> "伤+${sanSnap.dmgBucketPct.toInt()}%"
                        SanTier.MADNESS ->
                            sanSnap.lastMadnessMul?.let { "末次×%.1f".format(it) } ?: "疯狂赌局"
                    }
                StigmaActionChip(
                    label = "SAN ${sanSnap.san.toInt()} · ${sanSnap.tier.shortLabel}($sanDetail)",
                    onClick = onOpenTotalStats,
                    accent = sanAccent,
                    backgroundColor = sanAccent.copy(alpha = 0.16f),
                    height = 22.dp,
                    shape = StigmaShape.Pill,
                )
            }
            StigmaProgressBar(
                progress = playerHpRatio,
                height = 6.dp,
                startColor = StigmaPalette.Emerald,
                endColor = StigmaPalette.CyanGlow,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "HP ${session.playerHp} / ${session.playerMaxHp}",
                color = StigmaPalette.Emerald,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
            )
        }

        // 3 武器位 + 右侧连携/切套/星灵权能/使魔/喷雾战术区
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            weapons.forEachIndexed { slotIdx, wep ->
                CombatWeaponCard(
                    slotIndex = slotIdx,
                    weapon = wep,
                    toggleSprayActive = session.toggleSprayActive,
                    gameDir = gameDir,
                    onAttack = { onAction(CombatAction.AttackWeapon(slotIdx)) },
                    modifier = Modifier.weight(1f),
                )
            }
            // 战术指令区
            Column(
                modifier = Modifier.weight(1.1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    val canDual = validAttackSlots.size >= 2
                    StigmaButton(
                        label = "✦ 双切连携",
                        onClick = {
                            if (canDual) {
                                onAction(CombatAction.DualSwapAttack(validAttackSlots[0], validAttackSlots[1]))
                            }
                        },
                        enabled = canDual,
                        style = StigmaButtonStyle.Gold,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(1f).height(29.dp),
                    )
                    val swapLabel =
                        if (session.swapCdTicks > 0) "切套 ${session.swapCdTicks / 10}s" else "◈ 切套"
                    StigmaButton(
                        label = swapLabel,
                        onClick = { onAction(CombatAction.SwapGearSet) },
                        enabled = session.swapCdTicks == 0,
                        style = StigmaButtonStyle.Primary,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(0.75f).height(29.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    val starReady = session.starPowerCdTicks == 0 || session.starPowerPrechargedReady
                    val starLabel =
                        when {
                            session.starPowerPrechargedReady -> "✦ 星灵权能(蓄)"
                            session.starPowerActiveTicks > 0 -> "✦ 断裂中"
                            session.starPowerCdTicks > 0 -> "星灵 ${session.starPowerCdTicks / 10}s"
                            else -> "✦ 星灵权能"
                        }
                    StigmaButton(
                        label = starLabel,
                        onClick = { onAction(CombatAction.CastStarSpiritPower) },
                        enabled = starReady,
                        style = if (session.starPowerPrechargedReady) StigmaButtonStyle.Gold else StigmaButtonStyle.Primary,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(1f).height(28.dp),
                    )
                    val ultLabel =
                        if (session.familiarUltCdTicks > 0) {
                            "奥义 ${session.familiarUltCdTicks / 10}s"
                        } else {
                            "★ ${familiarDef?.name?.take(3) ?: "奥义"}"
                        }
                    StigmaButton(
                        label = ultLabel,
                        onClick = { onAction(CombatAction.CastFamiliarUlt) },
                        enabled = session.familiarUltCdTicks == 0,
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(0.85f).height(28.dp),
                    )
                    if (spraySlot != null) {
                        StigmaButton(
                            label = if (session.toggleSprayActive) "喷雾·开" else "喷雾·关",
                            onClick = { onAction(CombatAction.ToggleSpray(spraySlot)) },
                            style = if (session.toggleSprayActive) StigmaButtonStyle.Gold else StigmaButtonStyle.Glass,
                            compact = true,
                            shape = StigmaShape.Chip,
                            modifier = Modifier.weight(0.75f).height(28.dp),
                        )
                    }
                }
            }
        }

        // 双形态坍缩独立入口：不受喷雾槽位挤压，仅在存在双形态/自身收束时显示
        if (session.canToggleCollapseForm) {
            val currentFormName = if (session.collapseFormActive) session.collapseFormPeakLabel else "常态"
            val collapseBtnLabel =
                if (session.collapseFormActive) {
                    "◈ 坍缩态 · $currentFormName（点击回切常态）"
                } else {
                    "◇ 坍缩态 · $currentFormName（点击切换：${session.collapseFormPeakLabel}）"
                }
            StigmaButton(
                label = collapseBtnLabel,
                onClick = { onAction(CombatAction.ToggleCollapseForm) },
                style = if (session.collapseFormActive) StigmaButtonStyle.Gold else StigmaButtonStyle.Primary,
                compact = true,
                shape = StigmaShape.Chip,
                modifier = Modifier.fillMaxWidth().height(26.dp),
            )
        }
    }
}

@Composable
private fun CombatWeaponCard(
    slotIndex: Int,
    weapon: WeaponDef?,
    toggleSprayActive: Boolean,
    gameDir: String?,
    onAttack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val rarityVisual = rarityVisualFor(weapon?.rarity)
    val enabled = weapon != null
    val isSupport = weapon?.isNonAttackSupport() == true
    val isToggleSpray =
        weapon?.triggerMode == com.mistbell.tavern.v3.feature.era.combat.model.TriggerMode.TOGGLE_SPRAY
    val actionHint =
        when {
            isToggleSpray && toggleSprayActive -> "辅助·已激活"
            isToggleSpray -> "点击激活辅助"
            isSupport -> "点击辅助增益"
            else -> "点击出手"
        }
    val actionColor =
        when {
            isSupport -> StigmaPalette.Emerald
            else -> StigmaPalette.StigmaGoldBright
        }
    Surface(
        modifier =
            modifier
                .height(62.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .alpha(if (enabled) 1f else 0.45f)
                .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onAttack),
        shape = StigmaShape.Chip,
        color = if (isSupport) StigmaPalette.EmeraldSoft.copy(alpha = 0.55f) else StigmaPalette.SurfaceCard.copy(alpha = 0.92f),
        border =
            BorderStroke(
                width = if (enabled) 0.9.dp else 0.65.dp,
                color =
                    when {
                        !enabled -> StigmaPalette.StarlightSoft
                        isSupport -> StigmaPalette.Emerald.copy(alpha = 0.72f)
                        else -> rarityVisual.primary.copy(alpha = 0.72f)
                    },
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 7.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EraGearIcon(
                category = GearSlotCategory.WEAPON,
                rarity = weapon?.rarity,
                gameDir = gameDir,
                itemId = weapon?.id,
                world = weapon?.world,
                size = 42.dp,
                dimmed = !enabled,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = weapon?.name ?: "空槽位 ${slotIndex + 1}",
                    color = if (enabled) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (weapon != null) {
                    Text(
                        text = "${weapon.weaponClass.cnName} · ${weapon.element.cnName}",
                        color = if (isSupport) StigmaPalette.CyanGlow else rarityVisual.primary,
                        fontSize = 9.sp,
                        maxLines = 1,
                    )
                    Text(
                        text = actionHint,
                        color = actionColor,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun CombatSettlementOverlay(
    session: CombatSession,
    catalog: GearCatalog,
    isDummy: Boolean,
    submitting: Boolean,
    onConfirm: () -> Unit,
) {
    val isWin = session.outcome == CombatOutcome.WIN
    val title =
        when {
            isWin -> "✦ 讨伐成功"
            isDummy -> "◈ 测伤结算"
            session.outcome == CombatOutcome.LOSE -> "战线失守 · 紧急撤离"
            else -> "战术撤离结算"
        }
    val accent =
        when {
            isWin -> StigmaPalette.StigmaGoldBright
            isDummy -> StigmaPalette.CyanGlow
            else -> StigmaPalette.Crimson
        }
    val dropNames =
        remember(session.currentEnemy.drops, isWin, catalog) {
            if (!isWin) {
                emptyList()
            } else {
                session.currentEnemy.drops.mapNotNull { id ->
                    GearCatalogLoader.resolveWeapon(catalog, id)?.name
                        ?: GearCatalogLoader.resolveOutfit(catalog, id)?.name
                        ?: GearCatalogLoader.resolveBadge(catalog, id)?.name
                        ?: GearCatalogLoader.resolveFamiliar(catalog, id)?.name
                }
            }
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(StigmaPalette.Scrim),
        contentAlignment = Alignment.Center,
    ) {
        StigmaCard(
            modifier = Modifier.widthIn(min = 320.dp, max = 460.dp).fillMaxWidth(0.86f),
            shape = StigmaShape.Dialog,
            backgroundBrush = StigmaBrushes.HeroCard,
            borderBrush = Brush.linearGradient(listOf(accent, StigmaPalette.StigmaGold)),
            borderWidth = 1.2.dp,
            contentPadding = PaddingValues(16.dp),
            shimmerEnabled = true,
            ornamental = true,
            ornamentColor = accent,
            animateEnter = true,
        ) {
            Text(
                text = title,
                color = accent,
                style = EraStigmaTypography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "目标：${session.currentEnemy.name}",
                color = StigmaPalette.TextSecondary,
                style = EraStigmaTypography.bodySmall,
                modifier = Modifier.padding(top = 2.dp),
            )
            StigmaDivider(modifier = Modifier.padding(vertical = 10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                CombatMetricBox("单发峰值", session.peakSingleHit.formatCn(2), StigmaPalette.StigmaGoldBright, Modifier.weight(1f))
                CombatMetricBox("秒伤峰值", session.peakDps.formatCn(2), StigmaPalette.CyanGlow, Modifier.weight(1f))
                CombatMetricBox("最高超爆", "${session.peakCritTier} 重", StigmaPalette.Crimson, Modifier.weight(0.8f))
            }
            Spacer(modifier = Modifier.height(7.dp))
            Text(
                text = "物理当量：${ScaleBenchmarks.describe(session.peakSingleHit)}",
                color = StigmaPalette.StarlightHighlight,
                style = EraStigmaTypography.bodySmall,
            )
            if (isWin && (session.currentEnemy.crystalReward > 0 || dropNames.isNotEmpty())) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (session.currentEnemy.crystalReward > 0) {
                        StigmaBadge(
                            label = "◈ 水晶 +${session.currentEnemy.crystalReward}",
                            accent = StigmaPalette.StigmaGoldBright,
                            backgroundColor = StigmaPalette.StigmaGoldSoft,
                        )
                    }
                    dropNames.forEach { d ->
                        StigmaBadge(
                            label = "✦ $d",
                            accent = StigmaPalette.Emerald,
                            backgroundColor = StigmaPalette.EmeraldSoft,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            StigmaButton(
                label = if (submitting) "同步战果中…" else "✦ 确认并返回",
                onClick = onConfirm,
                enabled = !submitting,
                style = StigmaButtonStyle.Gold,
                compact = true,
                shape = StigmaShape.Chip,
                modifier = Modifier.fillMaxWidth().height(38.dp),
            )
        }
    }
}
