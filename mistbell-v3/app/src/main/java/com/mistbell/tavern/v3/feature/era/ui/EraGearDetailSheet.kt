@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.AffixRuleEngine
import com.mistbell.tavern.v3.feature.era.combat.engine.BuildEvalContext
import com.mistbell.tavern.v3.feature.era.combat.engine.CompiledBuildSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.MechanicRegistry
import com.mistbell.tavern.v3.feature.era.combat.engine.SanEvalSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.SanStateMachine
import com.mistbell.tavern.v3.feature.era.combat.engine.SanTier
import com.mistbell.tavern.v3.feature.era.combat.engine.SelfConvergenceEngine
import com.mistbell.tavern.v3.feature.era.combat.engine.YogConvergenceSnapshot
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.AffixCondition
import com.mistbell.tavern.v3.feature.era.combat.model.AffixEntry
import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import com.mistbell.tavern.v3.feature.era.combat.model.BadgeDef
import com.mistbell.tavern.v3.feature.era.combat.model.FamiliarDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.combat.model.OutfitDef
import com.mistbell.tavern.v3.feature.era.combat.model.ScaleSource
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponDef
import java.util.Locale

private const val PLACEHOLDER_NONE = "暂无"
private const val DETAIL_LANDSCAPE_WIDTH_FRAC = 0.72f
private const val DETAIL_PORTRAIT_WIDTH_FRAC = 0.92f
private const val DETAIL_MAX_HEIGHT_FRAC = 0.86f
private val DetailMaxWidthLandscape = 620.dp
private val DetailMaxWidthPortrait = 480.dp
private val DetailIconSize = 62.dp

/** 长按装备槽或配装条目时传入的装备详情目标快照。 */
internal data class EraGearDetailTarget(
    val itemId: String?,
    val category: GearSlotCategory,
    val fallbackName: String? = null,
    val fallbackRarity: String? = null,
    val isEquipped: Boolean = false,
    val equippedLocationLabel: String? = null,
    val statusLabel: String? = null,
    val actionButtonLabel: String? = null,
    val canToggleEquip: Boolean = true,
)

private data class ResolvedGearDetailModel(
    val iconItemId: String?,
    val name: String,
    val rarity: String,
    val categoryLabel: String,
    val category: GearSlotCategory,
    val worldId: String?,
    val worldLabel: String,
    val sixDimStats: List<Pair<String, String>>,
    val combatStats: List<Pair<String, String>>,
    val affixes: List<FormattedAffixRow>,
    val descriptionFull: String,
    val mechanicMetas: List<MechanicRegistry.MechanicMeta>,
    val yogSnapshot: YogConvergenceSnapshot? = null,
    val yogCompiledBuild: CompiledBuildSnapshot? = null,
    val sanSnapshot: SanEvalSnapshot? = null,
    val catalogMissing: Boolean,
    val uncataloguedNotice: String?,
)

private data class FormattedAffixRow(
    val tag: String?,
    val title: String,
    val valueText: String,
    val conditionText: String?,
)

/**
 * 通用装备详情浮层（长按触发）：
 * - 读取 GearCatalog 中的 WeaponDef / OutfitDef / BadgeDef / FamiliarDef 与 AffixModels；
 * - 缺字段自动显示「暂无」，无图鉴或未收录时展示基础信息 + 未收录提示；
 * - 底部提供「装备 / 卸下」按钮直接完成操作。
 */
@Composable
internal fun EraGearDetailOverlay(
    target: EraGearDetailTarget,
    catalog: GearCatalog?,
    gameDir: String?,
    isLandscape: Boolean,
    onToggleEquip: (() -> Unit)?,
    onDismiss: () -> Unit,
    loadout: LoadoutState? = null,
    editingSubSet: Boolean = false,
    liveSanValue: Double? = null,
    liveLastMadnessMul: Double? = null,
) {
    val detail =
        remember(target, catalog, loadout, editingSubSet, liveSanValue, liveLastMadnessMul) {
            resolveGearDetailModel(
                target = target,
                catalog = catalog,
                loadout = loadout,
                editingSubSet = editingSubSet,
                liveSanValue = liveSanValue,
                liveLastMadnessMul = liveLastMadnessMul,
            )
        }
    val rarityVisual = remember(detail.rarity) { rarityVisualFor(detail.rarity) }
    val maxWidth = if (isLandscape) DetailMaxWidthLandscape else DetailMaxWidthPortrait
    val widthFrac = if (isLandscape) DETAIL_LANDSCAPE_WIDTH_FRAC else DETAIL_PORTRAIT_WIDTH_FRAC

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
                        .fillMaxHeight(DETAIL_MAX_HEIGHT_FRAC)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                shape = StigmaShape.CardSmall,
                backgroundBrush = StigmaBrushes.HeroCard,
                borderBrush = rarityVisual.borderBrush,
                borderWidth = 1.dp,
                contentPadding = PaddingValues(12.dp),
                shimmerEnabled = rarityVisual.tier == EraRarityTier.MYTHIC || rarityVisual.tier == EraRarityTier.GOLD,
                ornamental = true,
                ornamentColor = rarityVisual.primary,
                animateEnter = true,
            ) {
                GearDetailHeader(
                    detail = detail,
                    target = target,
                    rarityVisual = rarityVisual,
                    gameDir = gameDir,
                    onDismiss = onDismiss,
                )
                StigmaDivider(modifier = Modifier.padding(vertical = 6.dp))
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    detail.uncataloguedNotice?.let { notice ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = StigmaShape.Chip,
                            color = StigmaPalette.StigmaGoldSoft,
                            border = BorderStroke(0.8.dp, StigmaPalette.StigmaGoldBorder),
                        ) {
                            Text(
                                text = "⚠ $notice",
                                color = StigmaPalette.StigmaGoldBright,
                                style = EraStigmaTypography.bodySmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                    GearSixDimSection(
                        sixDimStats = detail.sixDimStats,
                        combatStats = detail.combatStats,
                    )
                    detail.yogSnapshot?.let { yogSnap ->
                        GearYogInheritanceSection(
                            snapshot = yogSnap,
                            compiled = detail.yogCompiledBuild,
                        )
                    }
                    detail.sanSnapshot?.let { sanSnap ->
                        GearSanStateSection(snapshot = sanSnap)
                    }
                    GearAffixSection(affixes = detail.affixes)
                    GearDescriptionSection(
                        description = detail.descriptionFull,
                        mechanics = detail.mechanicMetas,
                    )
                }
                StigmaDivider(modifier = Modifier.padding(vertical = 6.dp))
                GearDetailFooter(
                    target = target,
                    onToggleEquip = onToggleEquip,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun GearDetailHeader(
    detail: ResolvedGearDetailModel,
    target: EraGearDetailTarget,
    rarityVisual: EraRarityVisual,
    gameDir: String?,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        EraGearIcon(
            category = detail.category,
            rarity = detail.rarity.takeUnless { it == PLACEHOLDER_NONE },
            gameDir = gameDir,
            itemId = detail.iconItemId,
            world = detail.worldId,
            size = DetailIconSize,
            dimmed = detail.catalogMissing && detail.iconItemId == null,
            contentDescription = detail.name,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = detail.name,
                    color = StigmaPalette.TextPrimary,
                    style = EraStigmaTypography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StigmaActionChip(
                    label = "✕",
                    onClick = onDismiss,
                    accent = StigmaPalette.Crimson,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                    height = 24.dp,
                    shape = StigmaShape.Chip,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StigmaBadge(
                    label = "稀有度 ${detail.rarity}",
                    accent = rarityVisual.primary,
                    backgroundColor = rarityVisual.badgeBg,
                )
                StigmaBadge(
                    label = detail.categoryLabel,
                    accent = StigmaPalette.CyanGlow,
                    backgroundColor = StigmaPalette.GlassSoft,
                )
                StigmaBadge(
                    label = detail.worldLabel,
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                )
            }
            val statusText =
                target.statusLabel?.takeIf { it.isNotBlank() }
                    ?: if (target.isEquipped) {
                        val loc = target.equippedLocationLabel?.takeIf { it.isNotBlank() }
                        if (loc != null) "已装备 · $loc" else "已装备"
                    } else {
                        val loc = target.equippedLocationLabel?.takeIf { it.isNotBlank() }
                        if (loc != null) "未装备 · $loc" else "未装备"
                    }
            StigmaBadge(
                label = statusText,
                accent = if (target.isEquipped) StigmaPalette.Emerald else StigmaPalette.StigmaGoldBright,
                backgroundColor = if (target.isEquipped) StigmaPalette.EmeraldSoft else StigmaPalette.StigmaGoldSoft,
            )
        }
    }
}

@Composable
private fun GearSixDimSection(
    sixDimStats: List<Pair<String, String>>,
    combatStats: List<Pair<String, String>>,
) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(title = "六维加成与基础属性")
        Spacer(modifier = Modifier.height(7.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            sixDimStats.chunked(3).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowItems.forEach { (label, value) ->
                        val hasVal = value != PLACEHOLDER_NONE
                        Column(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .clip(StigmaShape.Chip)
                                    .background(StigmaPalette.GlassBottom)
                                    .border(0.6.dp, StigmaPalette.StarlightSoft, StigmaShape.Chip)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = label,
                                color = StigmaPalette.TextTertiary,
                                style = EraStigmaTypography.labelSmall,
                                maxLines = 1,
                            )
                            Text(
                                text = value,
                                color = if (hasVal) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (hasVal) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - rowItems.size) { Spacer(modifier = Modifier.weight(1f)) }
                }
            }
        }
        if (combatStats.isNotEmpty()) {
            StigmaDivider(modifier = Modifier.padding(vertical = 7.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                combatStats.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        pair.forEach { (k, v) ->
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = k,
                                    color = StigmaPalette.TextTertiary,
                                    style = EraStigmaTypography.bodySmall,
                                )
                                Text(
                                    text = v,
                                    color = StigmaPalette.TextPrimary,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun GearAffixSection(affixes: List<FormattedAffixRow>) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "词条列表",
            trailingText = if (affixes.isEmpty()) PLACEHOLDER_NONE else "${affixes.size} 条",
        )
        Spacer(modifier = Modifier.height(6.dp))
        if (affixes.isEmpty()) {
            Text(
                text = PLACEHOLDER_NONE,
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.bodySmall,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                affixes.forEach { row ->
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(StigmaShape.Chip)
                                .background(StigmaPalette.GlassBottom)
                                .border(0.6.dp, StigmaPalette.StigmaGoldHairline, StigmaShape.Chip)
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            row.tag?.let { tag ->
                                StigmaBadge(
                                    label = tag,
                                    accent = StigmaPalette.CyanGlow,
                                    backgroundColor = StigmaPalette.GlassSoft,
                                )
                            }
                            Text(
                                text = row.title,
                                color = StigmaPalette.TextPrimary,
                                style = EraStigmaTypography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = row.valueText,
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        row.conditionText?.let { cond ->
                            Text(
                                text = "条件：$cond",
                                color = StigmaPalette.TextTertiary,
                                style = EraStigmaTypography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GearYogInheritanceSection(
    snapshot: YogConvergenceSnapshot,
    compiled: CompiledBuildSnapshot?,
) {
    val title = if (snapshot.isSevenStar) "当前继承快照 · 7★原初收束" else "当前继承快照 · 6★聚合时空"
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.GoldBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = title,
            trailingText = if (snapshot.allSourceWeaponNames.isEmpty()) "待配装继承" else "实时生效",
        )
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val resAtkStr = snapshot.resolvedWeapon.baseAtk.formatCn(1)
            val resRateStr = formatNum(snapshot.resolvedWeapon.fireRate)
            val resAmmo = snapshot.resolvedWeapon.ammo
            if (snapshot.allSourceWeaponNames.isEmpty()) {
                val emptyText =
                    if (snapshot.isSevenStar) {
                        "当前套装暂无其他武器，暂按 7★ 自身白值生效（攻 $resAtkStr · $resRateStr/秒 · ${resAmmo}发）。" +
                            "装配其余武器后实时叠加 120% 攻/速/弹与全属性弹道。"
                    } else {
                        "当前套装暂无其他武器，暂按基础白值生效。在同套装配置顺位第 1、2 件武器后，实时继承第 1 件攻击属性/攻击力与第 2 件攻速/载弹。"
                    }
                Text(
                    text = emptyText,
                    color = StigmaPalette.TextSecondary,
                    style = EraStigmaTypography.bodySmall,
                )
            } else if (!snapshot.isSevenStar) {
                val src1 = snapshot.primaryAtkSourceName ?: "—"
                val src2 = snapshot.secondaryRateAmmoSourceName ?: "—"
                SnapshotStatLine(
                    label = "顺位第1件（属性/攻击）",
                    value = "$src1 → ${snapshot.resolvedWeapon.element.cnName} / $resAtkStr",
                )
                SnapshotStatLine(
                    label = "顺位第2件（攻速/载弹）",
                    value = "$src2 → $resRateStr/秒 · ${resAmmo}发",
                )
            } else {
                val elemsStr = snapshot.convergedElements.joinToString("/") { it.cnName }
                val bonusStr = formatNum(snapshot.multiElementBonusPct)
                SnapshotStatLine(
                    label = "聚合来源武器",
                    value = snapshot.allSourceWeaponNames.joinToString(" + "),
                )
                SnapshotStatLine(
                    label = "聚合属性与弹道",
                    value = "$elemsStr · ${snapshot.effectiveHitCount} 颗穿透球（独立+$bonusStr%）",
                )
                SnapshotStatLine(
                    label = "白值+120%聚合面板",
                    value = "攻 $resAtkStr · $resRateStr/秒 · ${resAmmo}发",
                )
            }
            if (compiled != null) {
                val finalAtkStr = (compiled.weapon.baseAtk + BigSci.of(compiled.flatAtk)).formatCn(1)
                val ammoStr = if (compiled.infiniteAmmo) "无限" else "${compiled.effectiveAmmo}发"
                val finalRateStr = formatNum(compiled.fireRatePerSec)
                val finalCritStr = formatNum(compiled.critRatePct)
                SnapshotStatLine(
                    label = "含共鸣最终实战面板",
                    value = "攻 $finalAtkStr · $finalRateStr/秒 · $ammoStr · 暴率$finalCritStr%",
                )
            }
            if (snapshot.hasSilverKeyResonance) {
                Text(
                    text = "✦ 门之匙共鸣生效：银之键额外提供 +1200 固攻、+800 载弹、+120% 攻速，蓄层速度 ×2.2",
                    color = StigmaPalette.CyanGlow,
                    style = EraStigmaTypography.labelSmall,
                )
            }
            Text(
                text = "◈ 未出手蓄层：每 2 秒叠 1 层 +400% 攻击力（上限 5 层 = +2000% 攻击力，受攻速/门之匙加速）",
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.labelSmall,
            )
        }
    }
}

@Composable
private fun GearSanStateSection(snapshot: SanEvalSnapshot) {
    val accent = sanTierAccent(snapshot.tier)
    val cfg = snapshot.config
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.GoldBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(
            title = "SAN 值动态状态机 · 实时档位",
            trailingText = "SAN ${snapshot.san.toInt()}/100 · ${snapshot.tier.shortLabel}",
        )
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val evStr = formatNum(snapshot.evadePct)
            val mitStr = formatNum(snapshot.mitigationPct)
            val dmgStr = formatNum(snapshot.dmgBucketPct)
            SnapshotStatLine("当前生效档位", snapshot.tier.label)
            SnapshotStatLine("当前实时加成", "闪避 +$evStr% · 减伤 +$mitStr% · 独立全伤 +$dmgStr%")
            if (snapshot.madnessActive) {
                val lastStr = snapshot.lastMadnessMul?.let { "末次 ×${formatNum(it)}" } ?: "下次出手触发"
                val minPct = formatNum(snapshot.madnessMinMul * 100)
                val maxPct = formatNum(snapshot.madnessMaxMul * 100)
                SnapshotStatLine("SAN=0 疯狂倍率", "$minPct% ~ $maxPct%（$lastStr）")
            }
            StigmaDivider(modifier = Modifier.padding(vertical = 3.dp))
            val hiTh = cfg.highThreshold.toInt()
            val hiEv = "${formatNum(cfg.highEvadeMinPct)}%~${formatNum(cfg.highEvadeMaxPct)}%"
            val hiMit = "${formatNum(cfg.highMitMinPct)}%~${formatNum(cfg.highMitMaxPct)}%"
            val lowDmg = "+${formatNum(cfg.lowDmgMinPct)}%~+${formatNum(cfg.lowDmgMaxPct)}%"
            val madBase = formatNum(cfg.madnessBaseDmgPct)
            val madRange = "${formatNum(cfg.madnessMinMul * 100)}%~${formatNum(cfg.madnessMaxMul * 100)}%"
            Text(
                text = "▸ 高SAN (≥$hiTh)：闪避 $hiEv，减伤 $hiMit",
                color = if (snapshot.tier == SanTier.HIGH_SAN) accent else StigmaPalette.TextSecondary,
                fontSize = 10.sp,
            )
            Text(
                text = "▸ 低SAN (1~${hiTh - 1})：防御衰减，独立全伤随 SAN 下降线性飙升 $lowDmg",
                color = if (snapshot.tier == SanTier.LOW_SAN) accent else StigmaPalette.TextSecondary,
                fontSize = 10.sp,
            )
            Text(
                text = "▸ SAN = 0（疯狂）：闪避/减伤归零，独立全伤 +$madBase%，每次出手掷出 $madRange 疯狂倍率",
                color = if (snapshot.tier == SanTier.MADNESS) accent else StigmaPalette.TextSecondary,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun SnapshotStatLine(
    label: String,
    value: String,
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
            modifier = Modifier.weight(0.42f),
        )
        Text(
            text = value,
            color = StigmaPalette.StigmaGoldBright,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.58f),
        )
    }
}

@Composable
private fun GearDescriptionSection(
    description: String,
    mechanics: List<MechanicRegistry.MechanicMeta>,
) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(title = "技能与描述全文")
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = description,
            color = if (description == PLACEHOLDER_NONE) StigmaPalette.TextTertiary else StigmaPalette.TextPrimary,
            style = EraStigmaTypography.bodySmall,
            lineHeight = 18.sp,
        )
        if (mechanics.isNotEmpty()) {
            Spacer(modifier = Modifier.height(7.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                mechanics.forEach { mech ->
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
                            lineHeight = 14.5.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GearDetailFooter(
    target: EraGearDetailTarget,
    onToggleEquip: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val toggleLabel =
        target.actionButtonLabel
            ?: if (target.isEquipped) "卸下" else "装备"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StigmaButton(
            label = "关闭",
            onClick = onDismiss,
            modifier = Modifier.weight(1f).height(38.dp),
            style = StigmaButtonStyle.Glass,
            compact = true,
            shape = StigmaShape.Chip,
        )
        if (onToggleEquip != null && target.canToggleEquip) {
            StigmaButton(
                label = toggleLabel,
                onClick = onToggleEquip,
                modifier = Modifier.weight(1.3f).height(38.dp),
                style = if (target.isEquipped) StigmaButtonStyle.Danger else StigmaButtonStyle.Gold,
                compact = true,
                shape = StigmaShape.Chip,
            )
        }
    }
}

private fun resolveGearDetailModel(
    target: EraGearDetailTarget,
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    editingSubSet: Boolean,
    liveSanValue: Double?,
    liveLastMadnessMul: Double?,
): ResolvedGearDetailModel {
    val id = target.itemId?.takeIf { it.isNotBlank() }
    if (catalog != null && id != null) {
        val weapon =
            when (target.category) {
                GearSlotCategory.WEAPON -> GearCatalogLoader.resolveWeapon(catalog, id)
                else -> null
            }
        val outfit =
            when (target.category) {
                GearSlotCategory.OUTFIT -> GearCatalogLoader.resolveOutfit(catalog, id)
                else -> null
            }
        val badge =
            when (target.category) {
                GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT -> GearCatalogLoader.resolveBadge(catalog, id)
                else -> null
            }
        val familiar =
            when (target.category) {
                GearSlotCategory.FAMILIAR -> GearCatalogLoader.resolveFamiliar(catalog, id)
                else -> null
            }

        weapon?.let { return buildWeaponDetail(it, catalog, loadout, editingSubSet) }
        outfit?.let { return buildOutfitDetail(it, liveSanValue, liveLastMadnessMul) }
        badge?.let { return buildBadgeDetail(it) }
        familiar?.let { return buildFamiliarDetail(it) }

        // 若槽位类型与目录不完全一致，按全表兜底检索一次
        GearCatalogLoader.resolveWeapon(catalog, id)?.let { return buildWeaponDetail(it, catalog, loadout, editingSubSet) }
        GearCatalogLoader.resolveOutfit(catalog, id)?.let { return buildOutfitDetail(it, liveSanValue, liveLastMadnessMul) }
        GearCatalogLoader.resolveBadge(catalog, id)?.let { return buildBadgeDetail(it) }
        GearCatalogLoader.resolveFamiliar(catalog, id)?.let { return buildFamiliarDetail(it) }
    }

    val notice =
        when {
            id == null -> "当前槽位未装备具体条目，点击下方按钮可前往配装调整。"
            catalog == null -> "当前作品未加载 GearCatalog 图鉴数据，仅展示基础槽位信息。"
            else -> "图鉴暂未收录该条目，仅展示基础槽位信息。"
        }
    return ResolvedGearDetailModel(
        iconItemId = id,
        name = target.fallbackName?.takeIf { it.isNotBlank() } ?: "未收录装备",
        rarity = target.fallbackRarity?.takeIf { it.isNotBlank() } ?: PLACEHOLDER_NONE,
        categoryLabel = gearCategoryCnLabel(target.category),
        category = target.category,
        worldId = null,
        worldLabel = PLACEHOLDER_NONE,
        sixDimStats = defaultSixDimStats(),
        combatStats = emptyList(),
        affixes = emptyList(),
        descriptionFull = PLACEHOLDER_NONE,
        mechanicMetas = emptyList(),
        catalogMissing = true,
        uncataloguedNotice = notice,
    )
}

private fun buildWeaponDetail(
    def: WeaponDef,
    catalog: GearCatalog,
    loadout: LoadoutState?,
    editingSubSet: Boolean,
): ResolvedGearDetailModel {
    val activeSlotIds =
        when {
            loadout == null -> emptyList()
            editingSubSet -> loadout.subSet.weaponIds
            else -> loadout.mainSet.weaponIds
        }
    val equippedSlotIdx =
        activeSlotIds.indexOfFirst { sid ->
            sid != null && GearCatalogLoader.resolveWeapon(catalog, sid)?.id == def.id
        }
    val yogSnap =
        SelfConvergenceEngine.resolveYogConvergenceSnapshot(
            raw = def,
            slotIds = activeSlotIds,
            activeSlot = equippedSlotIdx,
            catalog = catalog,
        )
    val yogCompiled =
        if (yogSnap != null && loadout != null && equippedSlotIdx >= 0) {
            AffixRuleEngine.compileForWeapon(
                catalog = catalog,
                loadout = loadout,
                ctx = BuildEvalContext(activeSetIsSub = editingSubSet, activeWeaponSlot = equippedSlotIdx),
            )
        } else {
            null
        }
    val effectiveDef = yogSnap?.resolvedWeapon ?: def
    val effectiveAtk =
        if (yogCompiled != null) {
            yogCompiled.weapon.baseAtk + BigSci.of(yogCompiled.flatAtk)
        } else {
            effectiveDef.baseAtk
        }
    val atkText = if (effectiveAtk.isPositive) "+${effectiveAtk.formatCn(1)}" else PLACEHOLDER_NONE
    val isPhysical = effectiveDef.element.countsAsPhysical()
    val defFromAffix = extractDefenseBonus(def.affixes)
    val speedFromAffix = extractMoveSpeedBonus(def.affixes)
    val sixDim =
        listOf(
            "体力" to PLACEHOLDER_NONE,
            "物攻" to if (isPhysical) atkText else PLACEHOLDER_NONE,
            "魔攻" to if (!isPhysical) atkText else PLACEHOLDER_NONE,
            "物防" to (defFromAffix ?: PLACEHOLDER_NONE),
            "魔防" to (defFromAffix ?: PLACEHOLDER_NONE),
            "速度" to (speedFromAffix ?: PLACEHOLDER_NONE),
        )
    val elemDisplay =
        if (yogSnap != null && yogSnap.convergedElements.size > 1) {
            yogSnap.convergedElements.joinToString("/") { it.cnName }
        } else {
            effectiveDef.element.cnName
        }
    val shownRate = yogCompiled?.fireRatePerSec ?: effectiveDef.fireRate
    val shownAmmo = yogCompiled?.effectiveAmmo ?: effectiveDef.ammo
    val shownHits = yogSnap?.effectiveHitCount ?: effectiveDef.hitCount
    val shownCrit = yogCompiled?.critRatePct ?: (effectiveDef.critRateBase + sumFlatCritRate(def.affixes))
    val combatStats =
        listOf(
            "武器类别" to effectiveDef.weaponClass.cnName,
            "伤害属性" to "$elemDisplay · ${effectiveDef.damageForm.cnName}",
            "技能倍率" to "${formatNum(effectiveDef.skillPct)}%",
            "单发段数" to "$shownHits 段",
            "攻速" to "${formatNum(shownRate)}/秒",
            "暴击率" to "${formatNum(shownCrit)}%",
            "弹药容量" to if (shownAmmo < 0) "无限" else "$shownAmmo",
            "系列" to effectiveDef.series.ifBlank { PLACEHOLDER_NONE },
        )
    return ResolvedGearDetailModel(
        iconItemId = def.id,
        name = def.name,
        rarity = def.rarity.ifBlank { PLACEHOLDER_NONE },
        categoryLabel = "武器 · ${def.weaponClass.cnName}",
        category = GearSlotCategory.WEAPON,
        worldId = def.world.takeIf { it.isNotBlank() },
        worldLabel = formatWorldLabel(def.world),
        sixDimStats = sixDim,
        combatStats = combatStats,
        affixes = def.affixes.map { formatAffixEntry(it, tag = null) },
        descriptionFull = def.desc.ifBlank { PLACEHOLDER_NONE },
        mechanicMetas = def.mechanicIds.map { MechanicRegistry.describe(it) },
        yogSnapshot = yogSnap,
        yogCompiledBuild = yogCompiled,
        catalogMissing = false,
        uncataloguedNotice = null,
    )
}

private fun buildOutfitDetail(
    def: OutfitDef,
    liveSanValue: Double?,
    liveLastMadnessMul: Double?,
): ResolvedGearDetailModel {
    val sanCfg =
        def.affixes.firstNotNullOfOrNull { it.op as? AffixOp.SanState }
            ?: if ("san_check_gamble" in def.mechanicIds) AffixOp.SanState() else null
    val sanSnap =
        sanCfg?.let {
            SanStateMachine.evaluate(
                san = liveSanValue ?: SanStateMachine.DEFAULT_SAN,
                config = it,
                lastMadnessMul = liveLastMadnessMul,
            )
        }
    val totalMoveSpeed = def.moveSpeedBonusPct + sumMoveSpeedPct(def.affixes)
    val effectiveMitPct =
        computeOutfitEffectiveMitPct(def.mitigationPct, def.affixes, sanSnap?.mitigationPct ?: 0.0)
    val effectiveEvadePct =
        (sumEvadePct(def.affixes) + (sanSnap?.evadePct ?: 0.0)).coerceAtMost(95.0)
    val defVal =
        when {
            def.flatBlock > 0 && effectiveMitPct > 0.0 -> "+${def.flatBlock} / 减伤${formatNum(effectiveMitPct)}%"
            effectiveMitPct > 0.0 && effectiveEvadePct > 0.0 -> "减伤${formatNum(effectiveMitPct)}% / 闪${formatNum(effectiveEvadePct)}%"
            def.flatBlock > 0 -> "+${def.flatBlock}"
            effectiveMitPct > 0.0 -> "减伤${formatNum(effectiveMitPct)}%"
            effectiveEvadePct > 0.0 -> "闪避${formatNum(effectiveEvadePct)}%"
            else -> PLACEHOLDER_NONE
        }
    val sixDim =
        listOf(
            "体力" to if (def.maxHp > 0) "+${def.maxHp}" else PLACEHOLDER_NONE,
            "物攻" to (extractFlatAtkBonus(def.affixes) ?: PLACEHOLDER_NONE),
            "魔攻" to (extractFlatAtkBonus(def.affixes) ?: PLACEHOLDER_NONE),
            "物防" to defVal,
            "魔防" to defVal,
            "速度" to if (totalMoveSpeed != 0.0) "+${formatNum(totalMoveSpeed)}%" else PLACEHOLDER_NONE,
        )
    val combatStats =
        listOf(
            "护盾" to if (def.shieldValue > 0) "${def.shieldKind.name} ${def.shieldValue}" else PLACEHOLDER_NONE,
            "实时减伤" to "${formatNum(effectiveMitPct)}%",
            "实时闪避" to if (effectiveEvadePct > 0.0) "${formatNum(effectiveEvadePct)}%" else PLACEHOLDER_NONE,
            "固定格挡" to if (def.flatBlock > 0) "${def.flatBlock}" else PLACEHOLDER_NONE,
            "系列" to def.series.ifBlank { PLACEHOLDER_NONE },
        )
    return ResolvedGearDetailModel(
        iconItemId = def.id,
        name = def.name,
        rarity = def.rarity.ifBlank { PLACEHOLDER_NONE },
        categoryLabel = "服装",
        category = GearSlotCategory.OUTFIT,
        worldId = def.world.takeIf { it.isNotBlank() },
        worldLabel = formatWorldLabel(def.world),
        sixDimStats = sixDim,
        combatStats = combatStats,
        affixes = def.affixes.map { formatAffixEntry(it, tag = null) },
        descriptionFull = def.desc.ifBlank { PLACEHOLDER_NONE },
        mechanicMetas = def.mechanicIds.map { MechanicRegistry.describe(it) },
        sanSnapshot = sanSnap,
        catalogMissing = false,
        uncataloguedNotice = null,
    )
}

private fun buildBadgeDetail(def: BadgeDef): ResolvedGearDetailModel {
    val flatAtk = extractFlatAtkBonus(def.affixes)
    val defText = extractDefenseBonus(def.affixes)
    val spdText = extractMoveSpeedBonus(def.affixes)
    val sixDim =
        listOf(
            "体力" to PLACEHOLDER_NONE,
            "物攻" to (flatAtk ?: PLACEHOLDER_NONE),
            "魔攻" to (flatAtk ?: PLACEHOLDER_NONE),
            "物防" to (defText ?: PLACEHOLDER_NONE),
            "魔防" to (defText ?: PLACEHOLDER_NONE),
            "速度" to (spdText ?: PLACEHOLDER_NONE),
        )
    val cat = if (def.isStarSpirit) GearSlotCategory.STAR_SPIRIT else GearSlotCategory.BADGE
    val combatStats =
        listOf(
            "徽章分类" to def.category.ifBlank { PLACEHOLDER_NONE },
            "备用套生效" to if (def.worksInSubSet) "是" else "否",
            "神系" to def.pantheon.ifBlank { PLACEHOLDER_NONE },
            "系列" to def.series.ifBlank { PLACEHOLDER_NONE },
        )
    return ResolvedGearDetailModel(
        iconItemId = def.id,
        name = def.name,
        rarity = def.rarity.ifBlank { PLACEHOLDER_NONE },
        categoryLabel = if (def.isStarSpirit) "星灵主轴" else "徽章 · ${def.category}",
        category = cat,
        worldId = def.world.takeIf { it.isNotBlank() },
        worldLabel = formatWorldLabel(def.world),
        sixDimStats = sixDim,
        combatStats = combatStats,
        affixes = def.affixes.map { formatAffixEntry(it, tag = null) },
        descriptionFull = def.desc.ifBlank { PLACEHOLDER_NONE },
        mechanicMetas = def.mechanicIds.map { MechanicRegistry.describe(it) },
        catalogMissing = false,
        uncataloguedNotice = null,
    )
}

private fun buildFamiliarDetail(def: FamiliarDef): ResolvedGearDetailModel {
    val atkText = if (def.baseAtk.isPositive) "+${def.baseAtk.formatCn(1)}" else PLACEHOLDER_NONE
    val allAffixes = def.passiveAffixes + def.ultAffixes + def.autoAffixes
    val sixDim =
        listOf(
            "体力" to PLACEHOLDER_NONE,
            "物攻" to atkText,
            "魔攻" to atkText,
            "物防" to (extractDefenseBonus(allAffixes) ?: PLACEHOLDER_NONE),
            "魔防" to (extractDefenseBonus(allAffixes) ?: PLACEHOLDER_NONE),
            "速度" to (extractMoveSpeedBonus(allAffixes) ?: PLACEHOLDER_NONE),
        )
    val combatStats =
        listOf(
            "属性" to def.element.cnName,
            "攻速" to "${formatNum(def.fireRate)}/秒",
            "基础暴率" to "${formatNum(def.critRateBase)}%",
            "奥义冷却" to "${formatNum(def.ultCdTicks / 10.0)} 秒",
        )
    val formattedAffixes =
        def.passiveAffixes.map { formatAffixEntry(it, "被动") } +
            def.ultAffixes.map { formatAffixEntry(it, "奥义") } +
            def.autoAffixes.map { formatAffixEntry(it, "自动") }
    return ResolvedGearDetailModel(
        iconItemId = def.id,
        name = def.name,
        rarity = def.rarity.ifBlank { PLACEHOLDER_NONE },
        categoryLabel = "使魔",
        category = GearSlotCategory.FAMILIAR,
        worldId = def.world.takeIf { it.isNotBlank() },
        worldLabel = formatWorldLabel(def.world),
        sixDimStats = sixDim,
        combatStats = combatStats,
        affixes = formattedAffixes,
        descriptionFull = def.desc.ifBlank { PLACEHOLDER_NONE },
        mechanicMetas = def.mechanicIds.map { MechanicRegistry.describe(it) },
        catalogMissing = false,
        uncataloguedNotice = null,
    )
}

private fun defaultSixDimStats(): List<Pair<String, String>> =
    listOf(
        "体力" to PLACEHOLDER_NONE,
        "物攻" to PLACEHOLDER_NONE,
        "魔攻" to PLACEHOLDER_NONE,
        "物防" to PLACEHOLDER_NONE,
        "魔防" to PLACEHOLDER_NONE,
        "速度" to PLACEHOLDER_NONE,
    )

private fun extractFlatAtkBonus(affixes: List<AffixEntry>): String? {
    val flat = affixes.mapNotNull { (it.op as? AffixOp.FlatAtk)?.value }.sum()
    val pct = affixes.mapNotNull { (it.op as? AffixOp.AtkPct)?.pct }.sum()
    return when {
        flat != 0.0 && pct != 0.0 -> "+${formatNum(flat)} / +${formatNum(pct)}%"
        flat != 0.0 -> "+${formatNum(flat)}"
        pct != 0.0 -> "+${formatNum(pct)}%"
        else -> null
    }
}

private fun extractDefenseBonus(affixes: List<AffixEntry>): String? {
    val mit = affixes.mapNotNull { (it.op as? AffixOp.MitigationNegMul)?.pct }.sum()
    val block = affixes.mapNotNull { (it.op as? AffixOp.FlatBlockAdd)?.value }.sum()
    return when {
        block > 0 && mit > 0.0 -> "+$block / 减伤${formatNum(mit)}%"
        block > 0 -> "+$block"
        mit > 0.0 -> "减伤${formatNum(mit)}%"
        else -> null
    }
}

private fun sumMoveSpeedPct(affixes: List<AffixEntry>): Double = affixes.mapNotNull { (it.op as? AffixOp.MoveSpeedAdd)?.pct }.sum()

private fun sumEvadePct(affixes: List<AffixEntry>): Double =
    affixes.filter { it.conditions.isEmpty() }.mapNotNull { (it.op as? AffixOp.EvadeAdd)?.pct }.sum()

private fun sumFlatCritRate(affixes: List<AffixEntry>): Double =
    affixes.filter { it.conditions.isEmpty() }
        .mapNotNull { (it.op as? AffixOp.CritRateMod)?.takeIf { !it.isMultiplicative }?.pct }
        .sum()

private fun computeOutfitEffectiveMitPct(
    baseMitPct: Double,
    affixes: List<AffixEntry>,
    sanMitPct: Double,
): Double {
    var remain = 1.0 - baseMitPct.coerceIn(0.0, 99.0) / 100.0
    affixes.filter { it.conditions.isEmpty() }.forEach { entry ->
        val op = entry.op
        if (op is AffixOp.MitigationNegMul) {
            remain *= (1.0 - op.pct.coerceIn(0.0, 99.0) / 100.0)
        }
    }
    if (sanMitPct > 0.0) {
        remain *= (1.0 - sanMitPct.coerceIn(0.0, 99.0) / 100.0)
    }
    return ((1.0 - remain) * 100.0).coerceIn(0.0, 99.0)
}

private fun extractMoveSpeedBonus(affixes: List<AffixEntry>): String? {
    val spd = sumMoveSpeedPct(affixes)
    return if (spd != 0.0) "+${formatNum(spd)}%" else null
}

private fun formatAffixEntry(
    entry: AffixEntry,
    tag: String?,
): FormattedAffixRow =
    FormattedAffixRow(
        tag = tag,
        title = entry.label.ifBlank { entry.id },
        valueText = formatAffixOp(entry.op),
        conditionText =
            entry.conditions
                .map { formatAffixCondition(it) }
                .filter { it.isNotBlank() }
                .takeIf { it.isNotEmpty() }
                ?.joinToString("；"),
    )

private fun formatAffixOp(op: AffixOp): String =
    when (op) {
        is AffixOp.FlatAtk -> "攻击 ${signedNum(op.value)}"
        is AffixOp.ElemAdd -> {
            val elem = if (op.allElements) "全属性" else (op.element?.cnName ?: "全伤")
            "$elem ${signedNum(op.pct)}%"
        }
        is AffixOp.MulBucket -> "独立乘区 ${signedNum(op.pct)}%"
        is AffixOp.AtkPct -> "攻击力 ${signedNum(op.pct)}%"
        is AffixOp.FinalMul -> "最终倍率 ×${formatNum(op.factor)}"
        is AffixOp.ExpMulStep ->
            "每${formatNum(op.stepSize)}${scaleSourceLabel(op.source)} 累乘+${formatNum(op.pctPerStep)}%（上限${op.maxSteps}层）"
        is AffixOp.LinearScale ->
            "每${formatNum(op.stepSize)}${scaleSourceLabel(op.source)} ${signedNum(op.valuePerStep)}（上限${formatNum(op.maxTotalValue)}）"
        is AffixOp.CrossStatMul -> "交叉乘区 ×${formatNum(op.coeff)}"
        is AffixOp.CritRateMod ->
            if (op.isMultiplicative) "暴击率 ×(1${signedNum(op.pct)}%)" else "暴击率 ${signedNum(op.pct)}%"
        is AffixOp.CritDmgMod ->
            if (op.isMultiplicative) "暴击伤害 ×(1${signedNum(op.pct)}%)" else "暴击伤害 ${signedNum(op.pct)}%"
        is AffixOp.CritRecalc -> "阶梯超爆（衰减${formatNum(op.decayPct)}% / 保底${formatNum(op.floorPct)}%）"
        is AffixOp.VulnBucket -> "敌方易伤 +${formatNum(op.pct)}%"
        is AffixOp.EnemyCritDmgVuln -> "敌方暴伤易伤 +${formatNum(op.pct)}%"
        is AffixOp.FireRateMul -> "攻速 ${signedNum(op.pct)}%"
        is AffixOp.FlatAmmo -> "固定载弹 ${signedNum(op.value.toDouble())}"
        is AffixOp.AmmoMod ->
            if (op.infiniteAmmo) {
                "无限弹药"
            } else if (op.isMultiplicative) {
                "载弹乘算 ${signedNum(op.pct)}%"
            } else {
                "载弹 ${signedNum(op.pct)}%"
            }
        is AffixOp.MoveSpeedAdd -> "移速 ${signedNum(op.pct)}%"
        is AffixOp.ChargeTimeReduce -> "蓄力缩短 ${formatNum(op.pct)}%"
        is AffixOp.CooldownReduce -> "冷却缩减 ${formatNum(op.pct)}%"
        is AffixOp.ApplyStatus -> "${op.status.name} ${formatNum(op.chancePct)}%"
        is AffixOp.VirtualStatusAura -> "虚拟异常光环(${op.statuses.size}种)"
        is AffixOp.ExtraTrueDmg ->
            if (op.perTargetStatus) "每异常真伤 +${formatNum(op.flatValue)}" else "附加真伤 +${formatNum(op.flatValue)}"
        is AffixOp.ExtraPercentHp -> "比例扣血 ${formatNum(op.pct)}%"
        is AffixOp.ExtraProcDmg -> "派生${op.element.cnName}伤 ${formatNum(op.atkPct)}%×${op.hits}"
        is AffixOp.ExecuteThreshold -> "斩杀阈值 ≤${formatNum(op.hpPct)}%"
        is AffixOp.MitigationNegMul -> "减伤 ${formatNum(op.pct)}%"
        is AffixOp.FlatBlockAdd -> "固定格挡 +${op.value}"
        is AffixOp.EvadeAdd -> "闪避 ${signedNum(op.pct)}%"
        is AffixOp.LifestealAdd -> "吸血 ${formatNum(op.pct)}%"
        is AffixOp.StatusImmunity -> if (op.enabled) "异常免疫" else "关闭异常免疫"
        is AffixOp.FirstUseLock -> "首武锁定 攻+${formatNum(op.firstWepAtkPct)}% 伤+${formatNum(op.firstElemDmgPct)}%"
        is AffixOp.MechanicHook -> MechanicRegistry.describe(op.mechanicId).title
        is AffixOp.SanState ->
            "SAN三段：高SAN闪${formatNum(op.highEvadeMaxPct)}%/减${formatNum(op.highMitMaxPct)}% · 低SAN伤+${formatNum(op.lowDmgMaxPct)}% · 0SAN疯狂"
    }

private fun formatAffixCondition(cond: AffixCondition): String =
    when (cond) {
        is AffixCondition.WeaponClassIn -> "仅${cond.classes.joinToString("/") { it.cnName }}"
        is AffixCondition.WeaponSubTagHas -> "含标签 ${cond.tag}"
        is AffixCondition.WeaponSeriesIs -> "系列 ${cond.series}"
        is AffixCondition.ElementMatches ->
            if (cond.anyElemental) "任意元素伤害" else "属性 ${cond.element?.cnName ?: "任意"}"
        is AffixCondition.OnlyWeaponClasses -> "纯度限定 ${cond.allowedClasses.joinToString("/") { it.cnName }}"
        is AffixCondition.HasWeaponClasses -> "同时携带 ${cond.requiredClasses.joinToString("+") { it.cnName }}"
        is AffixCondition.DistinctWeaponClassCount ->
            when {
                cond.exact != null -> "武器大类恰好 ${cond.exact} 种"
                cond.min != null -> "武器大类 ≥ ${cond.min} 种"
                else -> ""
            }
        is AffixCondition.SlotIndexIs -> "${cond.slotIndex + 1}号槽位"
        is AffixCondition.HoldState ->
            when {
                cond.requireSubSet == true -> "位于备用套"
                cond.requireHeld == true -> "手持生效"
                cond.requireHeld == false -> "非手持生效"
                else -> ""
            }
        is AffixCondition.HitFormIs -> if (cond.negate) "非${cond.form.cnName}" else cond.form.cnName
        is AffixCondition.TargetStatusCheck ->
            if (cond.requiredStatus != null) "目标含异常 ${cond.requiredStatus.name}" else "目标异常 ≥ ${cond.minDistinctStatuses} 种"
        is AffixCondition.StatThreshold -> "阈值 ${cond.metric}"
        is AffixCondition.HasGearId -> "共鸣装备 ${cond.targetId}"
    }

private fun scaleSourceLabel(source: ScaleSource): String =
    when (source) {
        ScaleSource.EXTRA_AMMO_PCT -> "额外载弹%"
        ScaleSource.TOTAL_AMMO_FLAT -> "弹药上限"
        ScaleSource.CRIT_RATE_PCT -> "暴击率%"
        ScaleSource.OVERFLOW_CRIT_PCT -> "溢出暴率%"
        ScaleSource.BASE_ATK_FLAT -> "基础攻击"
        ScaleSource.FIRE_RATE_SEC -> "攻速"
        ScaleSource.SAME_PANTHEON_COUNT -> "同神系件数"
        ScaleSource.SAME_CLASS_EXTRA -> "同类武器数"
        ScaleSource.SPRAY_COUNT -> "喷雾件数"
        ScaleSource.DOLL_OR_SPRAY_COUNT -> "人形/喷雾数"
        ScaleSource.MAX_SERIES_LEVEL -> "系列等级"
        ScaleSource.MAX_AFFINITY_WEP -> "满亲密武器"
        ScaleSource.MAX_AFFINITY_OUTFIT -> "满亲密服装"
        ScaleSource.MAX_AFFINITY_BADGE -> "满亲密徽章"
        ScaleSource.TARGET_STATUS_COUNT -> "目标异常数"
        ScaleSource.ACTIVE_STACKS -> "叠层"
        ScaleSource.CHARGE_TENTHS_SEC -> "蓄力0.1秒"
        ScaleSource.SAN_VALUE -> "当前SAN值"
    }

private fun gearCategoryCnLabel(category: GearSlotCategory): String =
    when (category) {
        GearSlotCategory.WEAPON -> "武器"
        GearSlotCategory.OUTFIT -> "服装"
        GearSlotCategory.BADGE -> "徽章"
        GearSlotCategory.FAMILIAR -> "使魔"
        GearSlotCategory.STAR_SPIRIT -> "星灵主轴"
    }

private fun formatWorldLabel(world: String?): String {
    val clean = world?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (clean.isEmpty()) return PLACEHOLDER_NONE
    return when (clean) {
        "ggz" -> "崩坏学园2"
        "aola" -> "奥拉星手游"
        "aola_web" -> "奥拉星页游"
        "date_a_live" -> "约会大作战"
        "campione" -> "弑神者"
        "mondaiji" -> "问题儿童·箱庭"
        "touhou" -> "东方幻想乡"
        "fgo" -> "Fate·型月"
        "hsr" -> "星穹铁道"
        "black_souls" -> "BLACK SOULS"
        "genshin" -> "原神"
        "dragon_raja" -> "龙族"
        else -> clean
    }
}

private fun signedNum(value: Double): String {
    val formatted = formatNum(value)
    return if (value >= 0.0) "+$formatted" else formatted
}

private fun formatNum(value: Double): String {
    val longVal = value.toLong()
    return if (value == longVal.toDouble()) {
        longVal.toString()
    } else {
        String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    }
}
