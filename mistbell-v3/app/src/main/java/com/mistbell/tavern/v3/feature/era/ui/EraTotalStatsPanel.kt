@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "MagicNumber",
    "TooManyFunctions",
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentAggregateSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.SanEvalSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.SanTier
import com.mistbell.tavern.v3.feature.era.combat.engine.WeaponSlotAggregate
import com.mistbell.tavern.v3.feature.era.combat.engine.YogConvergenceSnapshot
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import java.util.Locale

private const val TOTAL_DIALOG_LANDSCAPE_FRAC = 0.78f
private const val TOTAL_DIALOG_PORTRAIT_FRAC = 0.94f
private const val TOTAL_DIALOG_HEIGHT_FRAC = 0.88f
private val TotalDialogMaxLandscape = 680.dp
private val TotalDialogMaxPortrait = 500.dp

/**
 * 常驻精简「战备总加成条」（同步嵌入战备配装页、BOSS 房战前准备、角色详情与战中状态栏）：
 * 实时展示总HP、主攻、总减伤/闪避、暴击/爆伤、总乘区与 SAN 档位，点击展开完整明细弹窗。
 */
@Composable
internal fun EraTotalStatsSummaryBar(
    snapshot: EquipmentAggregateSnapshot,
    titlePrefix: String = "战备总加成",
    onOpenDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primaryAtk = if (snapshot.totalPatk >= snapshot.totalMatk) snapshot.totalPatk else snapshot.totalMatk
    val atkLabel = if (snapshot.totalPatk >= snapshot.totalMatk) "物攻" else "魔攻"
    val interaction = remember { MutableInteractionSource() }

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.985f)
                .clickable(interactionSource = interaction, indication = null, onClick = onOpenDetail),
        shape = StigmaShape.Chip,
        color = StigmaPalette.SurfaceCard.copy(alpha = 0.90f),
        border = BorderStroke(0.85.dp, StigmaPalette.StigmaGoldBorder),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "✦ $titlePrefix",
                        color = StigmaPalette.StigmaGoldBright,
                        style = EraStigmaTypography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    CompactStatPill("HP", formatHpShort(snapshot), StigmaPalette.Emerald)
                    CompactStatPill(atkLabel, primaryAtk.formatCn(1), StigmaPalette.Crimson)
                    CompactStatPill(
                        "减伤/闪避",
                        "${formatStatNum(snapshot.totalMitigationPct)}%/${formatStatNum(snapshot.evadePct)}%",
                        StigmaPalette.CyanGlow,
                    )
                    CompactStatPill(
                        "暴率/爆伤",
                        "${formatStatNum(snapshot.critRatePct)}%/${formatStatNum(snapshot.critDmgPct)}%",
                        StigmaPalette.StigmaGoldBright,
                    )
                    CompactStatPill(
                        "综合乘区",
                        "×${snapshot.totalCombinedMultiplier.formatCn(1)}",
                        StigmaPalette.StarlightHighlight,
                    )
                    snapshot.sanSnapshot?.let { san ->
                        CompactStatPill(
                            "SAN",
                            "${san.san.toInt()}·${san.tier.shortLabel}",
                            sanTierAccent(san.tier),
                        )
                    }
                }
                if (snapshot.previewSingleHit.isPositive) {
                    val hitStr = snapshot.previewSingleHit.formatCn(2)
                    val mechCnt = snapshot.activeMechanics.size
                    val resCnt = snapshot.activeResonances.size
                    Text(
                        text = "理论单发 $hitStr · 机制 $mechCnt 项 · 共鸣 $resCnt 项",
                        color = StigmaPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            StigmaActionChip(
                label = "明细 ▸",
                onClick = onOpenDetail,
                accent = StigmaPalette.StigmaGoldBright,
                backgroundColor = StigmaPalette.StigmaGoldSoft,
                height = 24.dp,
                shape = StigmaShape.Chip,
            )
        }
    }
}

@Composable
private fun CompactStatPill(
    label: String,
    value: String,
    accent: Color,
) {
    Row(
        modifier =
            Modifier
                .clip(StigmaShape.Pill)
                .background(accent.copy(alpha = 0.12f))
                .border(0.6.dp, accent.copy(alpha = 0.45f), StigmaShape.Pill)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 8.5.sp, maxLines = 1)
        Text(
            text = value,
            color = accent,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** 战备总加成完整明细弹窗（全部数字来源于 EquipmentStatAggregator 真实编译结果）。 */
@Composable
internal fun EraTotalStatsDetailDialog(
    snapshot: EquipmentAggregateSnapshot,
    isLandscape: Boolean,
    onDismiss: () -> Unit,
) {
    val maxWidth = if (isLandscape) TotalDialogMaxLandscape else TotalDialogMaxPortrait
    val widthFrac = if (isLandscape) TOTAL_DIALOG_LANDSCAPE_FRAC else TOTAL_DIALOG_PORTRAIT_FRAC

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(StigmaPalette.Scrim)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            contentAlignment = Alignment.Center,
        ) {
            StigmaCard(
                modifier =
                    Modifier
                        .widthIn(max = maxWidth)
                        .fillMaxWidth(widthFrac)
                        .fillMaxHeight(TOTAL_DIALOG_HEIGHT_FRAC)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                shape = StigmaShape.CardSmall,
                backgroundBrush = StigmaBrushes.HeroCard,
                borderBrush = StigmaBrushes.GoldBorder,
                borderWidth = 1.dp,
                contentPadding = PaddingValues(12.dp),
                shimmerEnabled = true,
                ornamental = true,
                ornamentColor = StigmaPalette.StigmaGoldBright,
                animateEnter = true,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (snapshot.isLiveCombat) "战中实时总加成面板" else "战备与权柄总加成详情",
                            color = StigmaPalette.StigmaGoldBright,
                            style = EraStigmaTypography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        val setLabel = if (snapshot.activeSetIsSub) "当前统计：备用套" else "当前统计：主套"
                        val primaryLabel = snapshot.primaryWeaponName?.let { " · 核心武器：$it (${snapshot.primaryElementLabel})" }.orEmpty()
                        Text(
                            text = "$setLabel$primaryLabel",
                            color = StigmaPalette.TextSecondary,
                            style = EraStigmaTypography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    StigmaActionChip(
                        label = "✕",
                        onClick = onDismiss,
                        accent = StigmaPalette.Crimson,
                        backgroundColor = StigmaPalette.CrimsonSoft,
                        height = 24.dp,
                        shape = StigmaShape.Chip,
                    )
                }
                StigmaDivider(modifier = Modifier.padding(vertical = 6.dp))
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TotalCoreStatsSection(snapshot)
                    TotalMultipliersSection(snapshot)
                    snapshot.sanSnapshot?.let { TotalSanSection(it) }
                    if (snapshot.yogSnapshots.isNotEmpty()) {
                        TotalYogSnapshotsSection(snapshot.yogSnapshots)
                    }
                    TotalWeaponsBreakdownSection(snapshot)
                    TotalResonancesAndMechanicsSection(snapshot)
                }
                StigmaDivider(modifier = Modifier.padding(vertical = 6.dp))
                StigmaButton(
                    label = "关闭",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().height(36.dp),
                    style = StigmaButtonStyle.Glass,
                    compact = true,
                    shape = StigmaShape.Chip,
                )
            }
        }
    }
}

@Composable
private fun TotalCoreStatsSection(snapshot: EquipmentAggregateSnapshot) {
    val hpText =
        if (snapshot.currentHp != null) {
            "${snapshot.currentHp} / ${snapshot.totalMaxHp}"
        } else {
            "${snapshot.totalMaxHp}"
        }
    val cells =
        listOf(
            "总生命 HP" to hpText,
            "最终物攻" to snapshot.totalPatk.formatCn(1),
            "最终魔攻" to snapshot.totalMatk.formatCn(1),
            "总减伤 %" to "${formatStatNum(snapshot.totalMitigationPct)}%",
            "闪避 / 格挡" to "${formatStatNum(snapshot.evadePct)}% / ${snapshot.flatBlock}",
            "移速 / 吸血" to "+${formatStatNum(snapshot.moveSpeedPct)}% / ${formatStatNum(snapshot.lifestealPct)}%",
            "物防 / 魔防" to "${formatStatNum(snapshot.totalPdef)} / ${formatStatNum(snapshot.totalMdef)}",
            "冷却缩减" to "${formatStatNum(snapshot.cooldownReducePct)}%",
            "异常免疫" to if (snapshot.statusImmune) "已免疫" else "未免疫",
        )
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "基础与生存总面板",
            trailingText =
                if (snapshot.baseHp > 0 && snapshot.outfitHp > 0) {
                    "基础${snapshot.baseHp}+服装${snapshot.outfitHp}"
                } else {
                    null
                },
        )
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            cells.chunked(3).forEach { row ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    row.forEach { (k, v) ->
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .clip(StigmaShape.Chip)
                                    .background(StigmaPalette.GlassBottom)
                                    .border(0.6.dp, StigmaPalette.StarlightSoft, StigmaShape.Chip)
                                    .padding(horizontal = 7.dp, vertical = 5.dp),
                        ) {
                            Text(text = k, color = StigmaPalette.TextTertiary, fontSize = 9.sp, maxLines = 1)
                            Text(
                                text = v,
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun TotalMultipliersSection(snapshot: EquipmentAggregateSnapshot) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "暴击与独立乘区明细",
            trailingText = "总乘区 ×${snapshot.totalCombinedMultiplier.formatCn(2)}",
        )
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyValueLine("最终暴击率 / 暴伤", "${formatStatNum(snapshot.critRatePct)}% / ${formatStatNum(snapshot.critDmgPct)}%")
            KeyValueLine("阶梯超爆状态", snapshot.critRecalcSummary)
            KeyValueLine(
                "攻击力% 乘区",
                "×${formatStatNum(snapshot.combinedAtkPctMul)}（${snapshot.atkPctBuckets.size} 桶）",
            )
            val totalElemPool = snapshot.elemAddPct + snapshot.achievementAllDmgPct
            val elemPoolStr = formatStatNum(totalElemPool)
            val gearElemStr = formatStatNum(snapshot.elemAddPct)
            val achElemStr = formatStatNum(snapshot.achievementAllDmgPct)
            KeyValueLine("属性/全伤加算池", "+$elemPoolStr%（装备+$gearElemStr% / 成就+$achElemStr%）")
            KeyValueLine(
                "独立乘区桶合计",
                "×${formatStatNum(snapshot.combinedMulBucketsFactor)}（${snapshot.mulBuckets.size} 个独立桶）",
            )
            if (snapshot.expMulFactor > BigSci.ONE) {
                KeyValueLine("高次幂累乘乘区", "×${snapshot.expMulFactor.formatCn(2)}")
            }
            if (snapshot.finalMulFactor != BigSci.ONE) {
                KeyValueLine("最终乘区 (FINAL_MUL)", "×${snapshot.finalMulFactor.formatCn(2)}")
            }
            if (snapshot.variantResonanceMul > 1.0) {
                KeyValueLine(
                    "同源收束共鸣",
                    "×${formatStatNum(snapshot.variantResonanceMul)}（${snapshot.activeVariantGroups.joinToString("、")}）",
                )
            }
            if (snapshot.crossWorldMul > BigSci.ONE) {
                KeyValueLine(
                    "跨界与时空收束",
                    "×${snapshot.crossWorldMul.formatCn(2)}（收束乘区 ×${snapshot.convergenceBonusMul.formatCn(2)}）",
                )
            }
            if (snapshot.marriedCount > 0) {
                KeyValueLine("誓约共振（${snapshot.marriedCount}人）", "×${formatStatNum(snapshot.marriageMul)}")
            }
            if (snapshot.achievementIndMul != 1.0) {
                KeyValueLine("成就独立乘区", "×${formatStatNum(snapshot.achievementIndMul)}")
            }
            if (snapshot.previewSingleHit.isPositive) {
                StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
                KeyValueLine(
                    "理论单发（Lv.0 靶）",
                    "${snapshot.previewSingleHit.formatCn(2)} · ${snapshot.previewPhysicsLabel}",
                    valueColor = StigmaPalette.CyanGlow,
                )
            }
        }
        if (snapshot.mulBuckets.isNotEmpty() || snapshot.atkPctBuckets.isNotEmpty()) {
            StigmaDivider(modifier = Modifier.padding(vertical = 6.dp))
            Text(
                text = "生效乘区桶清单",
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.labelSmall,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                snapshot.atkPctBuckets.forEach { (k, v) ->
                    KeyValueLine("攻击桶 · $k", "+${formatStatNum(v)}%", valueColor = StigmaPalette.Crimson)
                }
                snapshot.mulBuckets.forEach { (k, v) ->
                    KeyValueLine("独立桶 · $k", "+${formatStatNum(v)}%", valueColor = StigmaPalette.StigmaGoldBright)
                }
            }
        }
    }
}

@Composable
private fun TotalSanSection(san: SanEvalSnapshot) {
    val accent = sanTierAccent(san.tier)
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "SAN 值动态状态机",
            trailingText = "${san.san.toInt()} / 100 · ${san.tier.label}",
        )
        Spacer(modifier = Modifier.height(5.dp))
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            KeyValueLine("当前闪避 / 减伤", "+${formatStatNum(san.evadePct)}% / +${formatStatNum(san.mitigationPct)}%", accent)
            KeyValueLine("当前独立全伤增幅", "+${formatStatNum(san.dmgBucketPct)}%", StigmaPalette.StigmaGoldBright)
            if (san.madnessActive) {
                val lastText = san.lastMadnessMul?.let { "末次 ×${formatStatNum(it)}" } ?: "下次出手触发"
                KeyValueLine(
                    "SAN=0 疯狂赌局",
                    "${formatStatNum(san.madnessMinMul * 100)}% ~ ${formatStatNum(san.madnessMaxMul * 100)}%（$lastText）",
                    StigmaPalette.Crimson,
                )
            }
        }
    }
}

@Composable
private fun TotalYogSnapshotsSection(snapshots: List<YogConvergenceSnapshot>) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(title = "尤格·索托斯实时继承快照", trailingText = "${snapshots.size} 件")
        Spacer(modifier = Modifier.height(5.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            snapshots.forEach { snap ->
                val title = if (snap.isSevenStar) "7★ 原初收束" else "6★ 聚合时空"
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(StigmaShape.Chip)
                            .background(StigmaPalette.GlassBottom)
                            .border(0.6.dp, StigmaPalette.StigmaGoldHairline, StigmaShape.Chip)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "$title · ${snap.rawWeapon.name}",
                        color = StigmaPalette.StigmaGoldBright,
                        style = EraStigmaTypography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    val atkStr = snap.resolvedWeapon.baseAtk.formatCn(1)
                    val rateStr = formatStatNum(snap.resolvedWeapon.fireRate)
                    val ammoVal = snap.resolvedWeapon.ammo
                    if (snap.allSourceWeaponNames.isEmpty()) {
                        Text(
                            text = "当前套装未配置其他武器，暂按基础面板生效（攻 $atkStr）",
                            color = StigmaPalette.TextTertiary,
                            style = EraStigmaTypography.bodySmall,
                        )
                    } else if (!snap.isSevenStar) {
                        val src1 = snap.primaryAtkSourceName ?: "—"
                        val src2 = snap.secondaryRateAmmoSourceName ?: "—"
                        KeyValueLine("顺位第1件（属性/攻击）", "$src1 → ${snap.resolvedWeapon.element.cnName} / $atkStr")
                        KeyValueLine("顺位第2件（攻速/载弹）", "$src2 → $rateStr/秒 · ${ammoVal}发")
                    } else {
                        val elemsStr = snap.convergedElements.joinToString("/") { it.cnName }
                        val bonusStr = formatStatNum(snap.multiElementBonusPct)
                        KeyValueLine("聚合武器源", snap.allSourceWeaponNames.joinToString(" + "))
                        KeyValueLine("聚合属性 / 弹道", "$elemsStr（${snap.effectiveHitCount}颗穿透球 · 独立+$bonusStr%）")
                        KeyValueLine("120% 聚合面板", "攻 $atkStr · $rateStr/秒 · ${ammoVal}发")
                    }
                    if (snap.hasSilverKeyResonance) {
                        Text(
                            text = "✦ 门之匙共鸣激活：额外 +1200 固攻 / +800 载弹 / +120% 攻速 / 蓄层速率×2.2",
                            color = StigmaPalette.CyanGlow,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TotalWeaponsBreakdownSection(snapshot: EquipmentAggregateSnapshot) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(title = "当前配置装备一览")
        Spacer(modifier = Modifier.height(5.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyValueLine("主/副服装", "${snapshot.mainOutfitName ?: "未装备"} / ${snapshot.subOutfitName ?: "未装备"}")
            KeyValueLine("星灵主轴", snapshot.starSpiritName ?: "未激活")
            KeyValueLine("使魔", snapshot.familiarName ?: "未出战")
            KeyValueLine(
                "激活徽章 (${snapshot.activeBadgeNames.size})",
                snapshot.activeBadgeNames.takeIf { it.isNotEmpty() }?.joinToString("、") ?: "无",
            )
            if (snapshot.mainWeaponSummaries.isNotEmpty()) {
                StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
                snapshot.mainWeaponSummaries.forEach { w -> WeaponAggregateRow("主${w.slotIndex + 1}", w) }
            }
            if (snapshot.subWeaponSummaries.isNotEmpty()) {
                StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
                snapshot.subWeaponSummaries.forEach { w -> WeaponAggregateRow("副${w.slotIndex + 1}", w) }
            }
        }
    }
}

@Composable
private fun WeaponAggregateRow(
    slotTag: String,
    w: WeaponSlotAggregate,
) {
    val ammoText = if (w.infiniteAmmo) "无限弹" else "${w.effectiveAmmo}弹"
    val summary =
        if (w.isSupport) {
            "纯辅助 · ${formatStatNum(w.fireRatePerSec)}/s · $ammoText"
        } else {
            "${w.elementLabel} · 攻${w.effectiveAtk.formatCn(1)} · ${formatStatNum(w.fireRatePerSec)}/s×${w.effectiveHitCount}段 · $ammoText"
        }
    KeyValueLine("[$slotTag] ${w.weaponName}", summary, valueColor = StigmaPalette.TextPrimary)
}

@Composable
private fun TotalResonancesAndMechanicsSection(snapshot: EquipmentAggregateSnapshot) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "已激活共鸣与特殊机制",
            trailingText = "${snapshot.activeResonances.size + snapshot.activeMechanics.size} 项",
        )
        Spacer(modifier = Modifier.height(5.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (snapshot.activeResonances.isEmpty() && snapshot.activeMechanics.isEmpty()) {
                Text(
                    text = "当前配装暂无已激活的特殊共鸣或机制",
                    color = StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.bodySmall,
                )
            }
            snapshot.activeResonances.forEach { res ->
                Text(
                    text = "✦ $res",
                    color = StigmaPalette.Emerald,
                    style = EraStigmaTypography.bodySmall,
                )
            }
            snapshot.activeMechanics.forEach { mech ->
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(StigmaShape.Chip)
                            .background(StigmaPalette.GlassBottom)
                            .border(0.6.dp, StigmaPalette.StarlightSoft, StigmaShape.Chip)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "◈ ${mech.title}",
                        color = StigmaPalette.StarlightHighlight,
                        style = EraStigmaTypography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = mech.summary,
                        color = StigmaPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                    )
                }
            }
            if (snapshot.warnings.isNotEmpty()) {
                StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
                snapshot.warnings.forEach { w ->
                    Text(text = "⚠ $w", color = StigmaPalette.Crimson, style = EraStigmaTypography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun KeyValueLine(
    label: String,
    value: String,
    valueColor: Color = StigmaPalette.StigmaGoldBright,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.45f),
        )
        Text(
            text = value,
            color = valueColor,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.55f),
        )
    }
}

internal fun sanTierAccent(tier: SanTier): Color =
    when (tier) {
        SanTier.HIGH_SAN -> StigmaPalette.CyanGlow
        SanTier.LOW_SAN -> StigmaPalette.StigmaGoldBright
        SanTier.MADNESS -> StigmaPalette.Crimson
    }

private fun formatHpShort(snapshot: EquipmentAggregateSnapshot): String =
    if (snapshot.currentHp != null) "${snapshot.currentHp}/${snapshot.totalMaxHp}" else "${snapshot.totalMaxHp}"

private fun formatStatNum(value: Double): String =
    when {
        value.isNaN() -> "0"
        value.isInfinite() -> "∞"
        kotlin.math.abs(value) >= 100_000.0 -> BigSci.of(value).formatCn(1)
        else -> {
            val longVal = value.toLong()
            if (value == longVal.toDouble()) {
                longVal.toString()
            } else {
                String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
            }
        }
    }
