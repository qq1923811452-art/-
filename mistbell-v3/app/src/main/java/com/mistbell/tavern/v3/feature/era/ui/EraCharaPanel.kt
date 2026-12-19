@file:Suppress("FunctionNaming", "TooManyFunctions", "MagicNumber", "LongMethod")

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.bridge.LoadoutSnapshotMeta
import com.mistbell.tavern.v3.feature.era.combat.engine.BuildEvalContext
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentAggregateSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentStatAggregator
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 角色面板只读状态入参聚合，避免长参数列表。 */
internal data class EraCharaPanelInput(
    val gameDir: String?,
    val hud: EraHud,
    val lines: List<TurnDisplayLine>,
    val allButtons: List<TurnButtonItem>,
    val customCards: List<CustomCharaCard>,
    val roomCharacters: List<EraCharacter>,
    val isLandscape: Boolean,
    val capabilities: EraUiCapabilities = EraUiCapabilities(),
    val overrideLoadout: LoadoutState? = null,
)

/** 角色面板交互回调聚合。 */
internal data class EraCharaPanelCallbacks(
    val canSwitchCharacter: (EraCharacter) -> Boolean,
    val onSwitchCharacter: (EraCharacter) -> Unit,
    val onOpenLoadout: (GearSlotCategory?) -> Unit,
    val onPickCommand: (TurnButtonItem) -> Unit = {},
    val onClose: () -> Unit,
)

/** 星铁式角色详情左侧导航分栏。 */
private enum class CharaDetailTab(
    val symbol: String,
    val label: String,
) {
    DETAILS("✦", "详情"),
    SKILLS("⚔", "能力"),
    LOADOUT("🛡", "配装"),
}

private val PortraitCompactHeight = 168.dp
private val VitalBarHeight = 5.dp
private val StarEmptyColor = Color(0x28FFFFFF)
private val EmotionStarColor = Color(0xFFFFD670)
private val ReasonStarColor = Color(0xFF8CD6FF)
private const val STAR_GAUGE_MAX = 5
private const val LANDSCAPE_SHOWCASE_WEIGHT = 0.34f
private const val LANDSCAPE_DATA_WEIGHT = 0.66f

private data class ResolvedCharaPanelState(
    val profile: CharaProfileSnapshot,
    val portrait: Bitmap?,
    val catalog: GearCatalog?,
    val loadout: LoadoutState?,
    val totalStats: EquipmentAggregateSnapshot?,
    val activeRoomCharacter: EraCharacter?,
    val canSwitchToActive: Boolean,
)

@Composable
private fun rememberResolvedCharaState(
    activeTarget: EraCharaPanelTarget,
    input: EraCharaPanelInput,
    callbacks: EraCharaPanelCallbacks,
): ResolvedCharaPanelState {
    val resolvedCharaId = rememberResolvedCharaId(input.gameDir, activeTarget)
    val matchedCustomCard =
        remember(activeTarget, input.customCards) {
            val name = (activeTarget as? EraCharaPanelTarget.Character)?.name ?: return@remember null
            input.customCards.firstOrNull { isSameCharacterName(it.name, name) }
        }
    val csvMeta = rememberOptionalCsvMeta(input.gameDir, resolvedCharaId, input.capabilities.hasCharaCsv)
    val catalog = rememberOptionalGearCatalog(input.gameDir, input.capabilities.hasGearCatalog)
    val loadout =
        remember(input.lines, input.overrideLoadout) {
            input.overrideLoadout ?: extractLatestLoadoutState(input.lines)
        }
    val loadoutMeta: LoadoutSnapshotMeta =
        remember(input.lines) {
            CombatProtocolParser.parseLatestLoadoutSnapshotAndMeta(input.lines).second
        }
    val totalStats =
        remember(activeTarget, catalog, loadout, loadoutMeta, csvMeta) {
            if (activeTarget !is EraCharaPanelTarget.Player || catalog == null || loadout == null) {
                null
            } else {
                EquipmentStatAggregator.aggregate(
                    catalog = catalog,
                    loadout = loadout,
                    baseCtx =
                        BuildEvalContext(
                            companionIds = loadoutMeta.companionIds,
                            selfConvergence = loadoutMeta.selfConvergence || (csvMeta?.selfConverged == true),
                            collapseFormActive = loadoutMeta.collapseFormActive,
                        ),
                    achievementBonus = loadoutMeta.achievementBonus,
                    marriedCount = loadoutMeta.marriedCount,
                    activeWorldId = loadoutMeta.worldId,
                    overrideBaseHp = loadoutMeta.baseHp,
                )
            }
        }
    val liveAbl =
        remember(input.lines, resolvedCharaId) {
            CombatProtocolParser.liveAblForChara(resolvedCharaId, input.lines)
        }
    val profile =
        remember(activeTarget, input.hud, csvMeta, catalog, loadout, input.allButtons, matchedCustomCard, liveAbl) {
            buildCharaProfileSnapshot(
                target = activeTarget,
                hud = input.hud,
                csvMeta = csvMeta,
                catalog = catalog,
                loadout = loadout,
                allButtons = input.allButtons,
                customCard = matchedCustomCard,
                liveAbl = liveAbl,
            )
        }
    val shouldLoadPortrait = input.capabilities.hasHdPortraits || !profile.customPortraitPath.isNullOrBlank()
    val portrait =
        rememberOptionalPortrait(input.gameDir, profile.charaId, profile.customPortraitPath, shouldLoadPortrait)
    val activeRoomChara =
        remember(activeTarget, input.roomCharacters) {
            val name = (activeTarget as? EraCharaPanelTarget.Character)?.name ?: return@remember null
            input.roomCharacters.firstOrNull { isSameCharacterName(it.name, name) } ?: EraCharacter(name = name)
        }
    val canSwitch =
        remember(activeRoomChara, callbacks) {
            activeRoomChara != null && callbacks.canSwitchCharacter(activeRoomChara)
        }
    return ResolvedCharaPanelState(profile, portrait, catalog, loadout, totalStats, activeRoomChara, canSwitch)
}

@Composable
private fun rememberResolvedCharaId(
    gameDir: String?,
    activeTarget: EraCharaPanelTarget,
): Int? {
    val state by
        produceState<Int?>(initialValue = null, gameDir, activeTarget) {
            value =
                withContext(Dispatchers.IO) {
                    when (activeTarget) {
                        EraCharaPanelTarget.Player -> 0
                        is EraCharaPanelTarget.Character -> EraCharaTable.idFor(gameDir, activeTarget.name)
                    }
                }
        }
    return state
}

@Composable
private fun rememberOptionalCsvMeta(
    gameDir: String?,
    charaId: Int?,
    enabled: Boolean,
): CharaCsvMeta? {
    val state by
        produceState<CharaCsvMeta?>(initialValue = null, gameDir, charaId, enabled) {
            value =
                if (enabled) {
                    withContext(Dispatchers.IO) { EraCharaCsvProfileLoader.loadForId(gameDir, charaId) }
                } else {
                    null
                }
        }
    return state
}

@Composable
private fun rememberOptionalGearCatalog(
    gameDir: String?,
    enabled: Boolean,
): GearCatalog? {
    val state by
        produceState<GearCatalog?>(initialValue = null, gameDir, enabled) {
            value =
                if (enabled) {
                    withContext(Dispatchers.IO) { EraCharaCatalogCache.getOrLoad(gameDir) }
                } else {
                    null
                }
        }
    return state
}

@Composable
private fun rememberOptionalPortrait(
    gameDir: String?,
    charaId: Int?,
    customPortraitPath: String?,
    enabled: Boolean,
): Bitmap? {
    val state by
        produceState<Bitmap?>(initialValue = null, gameDir, charaId, customPortraitPath, enabled) {
            value =
                if (enabled) {
                    withContext(Dispatchers.IO) { loadCharaPanelPortrait(gameDir, charaId, customPortraitPath) }
                } else {
                    null
                }
        }
    return state
}

/**
 * 星铁风全屏通透磨砂角色面板：
 * - 星穹磨砂氛围幕布 + 无标题极简顶栏（返回 + 在场角色切换胶囊）；
 * - 左侧磨砂竖向导航轨 + 中部通透立绘展柜 + 右侧去套娃磨砂卡片流。
 */
@Composable
internal fun EraCharaPanel(
    visible: Boolean,
    initialTarget: EraCharaPanelTarget,
    input: EraCharaPanelInput,
    callbacks: EraCharaPanelCallbacks,
) {
    if (!visible) return

    var activeTarget by remember(initialTarget) { mutableStateOf(initialTarget) }
    var activeTab by remember(activeTarget) { mutableStateOf(CharaDetailTab.DETAILS) }
    var skillFilter by remember(activeTarget) { mutableStateOf<CharaSkillType?>(null) }
    var inspectingGearSlot by remember(activeTarget) { mutableStateOf<CharaGearSlotSummary?>(null) }
    var inspectingSkill by remember(activeTarget) { mutableStateOf<CharaSkillEntry?>(null) }
    var totalStatsDialogOpen by remember(activeTarget) { mutableStateOf(false) }
    LaunchedEffect(initialTarget) { activeTarget = initialTarget }

    val clock = rememberCharaPanelAnimClock()
    val resolved = rememberResolvedCharaState(activeTarget, input, callbacks)
    val availableTabs =
        remember(
            input.capabilities.supportsLoadoutProtocol,
            resolved.profile.isPlayer,
            resolved.profile.skills.size,
            resolved.profile.worldProgressions.size,
        ) {
            buildList {
                add(CharaDetailTab.DETAILS)
                if (resolved.profile.skills.isNotEmpty() || resolved.profile.worldProgressions.isNotEmpty()) {
                    add(CharaDetailTab.SKILLS)
                }
                if (input.capabilities.supportsLoadoutProtocol || resolved.profile.isPlayer) {
                    add(CharaDetailTab.LOADOUT)
                }
            }
        }
    val safeTab = if (activeTab in availableTabs) activeTab else CharaDetailTab.DETAILS

    StigmaAtmosphericBackdrop(
        modifier =
            Modifier
                .fillMaxSize()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        accentGlow = StigmaPalette.StigmaGold,
        secondaryGlow = StigmaPalette.HonkaiViolet,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .displayCutoutPadding()
                    .padding(horizontal = if (input.isLandscape) 12.dp else 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HsrCharaTopBar(
                activeTarget = activeTarget,
                roomCharacters = input.roomCharacters,
                onSelectTarget = { activeTarget = it },
                onClose = callbacks.onClose,
            )
            if (input.isLandscape) {
                HsrCharaLandscapeBody(
                    availableTabs = availableTabs,
                    activeTab = safeTab,
                    onSelectTab = { activeTab = it },
                    resolved = resolved,
                    gameDir = input.gameDir,
                    capabilities = input.capabilities,
                    clock = clock,
                    skillFilter = skillFilter,
                    onSelectSkillFilter = { skillFilter = it },
                    onInspectGearSlot = { inspectingGearSlot = it },
                    onInspectSkill = { inspectingSkill = it },
                    onOpenTotalStats = { totalStatsDialogOpen = true },
                    callbacks = callbacks,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            } else {
                HsrCharaPortraitBody(
                    availableTabs = availableTabs,
                    activeTab = safeTab,
                    onSelectTab = { activeTab = it },
                    resolved = resolved,
                    gameDir = input.gameDir,
                    capabilities = input.capabilities,
                    clock = clock,
                    skillFilter = skillFilter,
                    onSelectSkillFilter = { skillFilter = it },
                    onInspectGearSlot = { inspectingGearSlot = it },
                    onInspectSkill = { inspectingSkill = it },
                    onOpenTotalStats = { totalStatsDialogOpen = true },
                    callbacks = callbacks,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }

        EraCharaPanelModals(
            inspectingGearSlot = inspectingGearSlot,
            inspectingSkill = inspectingSkill,
            totalStatsDialogOpen = totalStatsDialogOpen,
            resolved = resolved,
            input = input,
            callbacks = callbacks,
            onDismissGear = { inspectingGearSlot = null },
            onDismissSkill = { inspectingSkill = null },
            onDismissTotalStats = { totalStatsDialogOpen = false },
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun EraCharaPanelModals(
    inspectingGearSlot: CharaGearSlotSummary?,
    inspectingSkill: CharaSkillEntry?,
    totalStatsDialogOpen: Boolean,
    resolved: ResolvedCharaPanelState,
    input: EraCharaPanelInput,
    callbacks: EraCharaPanelCallbacks,
    onDismissGear: () -> Unit,
    onDismissSkill: () -> Unit,
    onDismissTotalStats: () -> Unit,
) {
    inspectingGearSlot?.let { slot ->
        EraGearDetailOverlay(
            target =
                EraGearDetailTarget(
                    itemId = slot.equippedItemId,
                    category = slot.category,
                    fallbackName = slot.primaryName,
                    fallbackRarity = slot.rarityTag,
                    isEquipped = slot.equipped,
                    equippedLocationLabel = slot.equippedLocationLabel ?: slot.slotTitle,
                    actionButtonLabel = if (slot.equipped) "卸下 / 调整配装" else "前往装备",
                    canToggleEquip = input.capabilities.canTriggerLoadoutNow,
                ),
            catalog = resolved.catalog,
            gameDir = input.gameDir,
            isLandscape = input.isLandscape,
            loadout = resolved.loadout,
            onToggleEquip = {
                val cat = slot.category
                onDismissGear()
                callbacks.onOpenLoadout(cat)
            },
            onDismiss = onDismissGear,
        )
    }

    inspectingSkill?.let { skill ->
        EraSkillDetailDialog(
            skill = skill,
            isLandscape = input.isLandscape,
            onTriggerAction =
                skill.actionButton?.let { btn ->
                    {
                        onDismissSkill()
                        callbacks.onPickCommand(btn)
                    }
                },
            onDismiss = onDismissSkill,
        )
    }

    if (totalStatsDialogOpen && resolved.totalStats != null) {
        EraTotalStatsDetailDialog(
            snapshot = resolved.totalStats,
            isLandscape = input.isLandscape,
            onDismiss = onDismissTotalStats,
        )
    }
}

@Composable
private fun HsrCharaTopBar(
    activeTarget: EraCharaPanelTarget,
    roomCharacters: List<EraCharacter>,
    onSelectTarget: (EraCharaPanelTarget) -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().height(30.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StigmaCompactBackButton(onClick = onClose)
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val playerSelected = activeTarget is EraCharaPanelTarget.Player
            HsrCharaSwitcherTab(
                label = "✦ 自机",
                selected = playerSelected,
                accent = StigmaPalette.StigmaGoldBright,
                onClick = { onSelectTarget(EraCharaPanelTarget.Player) },
            )
            roomCharacters.forEach { ch ->
                val selected =
                    activeTarget is EraCharaPanelTarget.Character &&
                        isSameCharacterName(activeTarget.name, ch.name)
                val accent = if (ch.isCompanion) StigmaPalette.Emerald else StigmaPalette.StigmaGoldBright
                val prefix = if (ch.isCompanion) "🤝 " else ""
                HsrCharaSwitcherTab(
                    label = "$prefix${ch.name}",
                    selected = selected,
                    accent = accent,
                    onClick = { onSelectTarget(EraCharaPanelTarget.Character(ch.name)) },
                )
            }
        }
    }
}

@Composable
private fun HsrCharaSwitcherTab(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (selected) {
            Brush.verticalGradient(listOf(accent.copy(alpha = 0.22f), accent.copy(alpha = 0.08f)))
        } else {
            Brush.verticalGradient(listOf(Color(0x521C1A33), Color(0x66100F20)))
        }
    val borderBrush =
        if (selected) {
            Brush.horizontalGradient(listOf(accent.copy(alpha = 0.72f), accent.copy(alpha = 0.28f)))
        } else {
            StigmaBrushes.HairlineBorder
        }
    Box(
        modifier =
            Modifier
                .height(28.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.94f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (selected) 0.85.dp else 0.6.dp,
                    accentRim = accent,
                    showSpecularSheen = selected,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) accent else StigmaPalette.TextSecondary,
            style = EraStigmaTypography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun HsrCharaLandscapeBody(
    availableTabs: List<CharaDetailTab>,
    activeTab: CharaDetailTab,
    onSelectTab: (CharaDetailTab) -> Unit,
    resolved: ResolvedCharaPanelState,
    gameDir: String?,
    capabilities: EraUiCapabilities,
    clock: CharaPanelAnimClock,
    skillFilter: CharaSkillType?,
    onSelectSkillFilter: (CharaSkillType?) -> Unit,
    onInspectGearSlot: (CharaGearSlotSummary) -> Unit,
    onInspectSkill: (CharaSkillEntry) -> Unit,
    onOpenTotalStats: () -> Unit,
    callbacks: EraCharaPanelCallbacks,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // 1. 左侧极简通透磨砂竖轨
        Column(
            modifier =
                Modifier
                    .width(66.dp)
                    .fillMaxHeight()
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush = StigmaBrushes.HairlineBorder,
                        borderWidth = 0.65.dp,
                    )
                    .padding(vertical = 8.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            availableTabs.forEach { tab ->
                StigmaVerticalNavItem(
                    symbol = tab.symbol,
                    label = tab.label,
                    selected = tab == activeTab,
                    onClick = { onSelectTab(tab) },
                )
            }
        }

        // 2. 中部角色展示区
        if (resolved.portrait != null) {
            CharaPortraitShowcase(
                profile = resolved.profile,
                portrait = resolved.portrait,
                clock = clock,
                canSwitchToThis = resolved.canSwitchToActive,
                onSwitchToThis = { resolved.activeRoomCharacter?.let(callbacks.onSwitchCharacter) },
                modifier = Modifier.weight(LANDSCAPE_SHOWCASE_WEIGHT).fillMaxHeight(),
            )
        } else {
            HsrEmblemShowcase(
                profile = resolved.profile,
                canSwitchToThis = resolved.canSwitchToActive,
                onSwitchToThis = { resolved.activeRoomCharacter?.let(callbacks.onSwitchCharacter) },
                modifier = Modifier.weight(LANDSCAPE_SHOWCASE_WEIGHT).fillMaxHeight(),
            )
        }

        // 3. 右侧去套娃磨砂数据流
        Column(
            modifier =
                Modifier
                    .weight(LANDSCAPE_DATA_WEIGHT)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            HsrTabContentRouter(
                activeTab = activeTab,
                profile = resolved.profile,
                totalStats = resolved.totalStats,
                gameDir = gameDir,
                capabilities = capabilities,
                clock = clock,
                skillFilter = skillFilter,
                onSelectSkillFilter = onSelectSkillFilter,
                twoColumnSkills = true,
                onOpenLoadout = callbacks.onOpenLoadout,
                onInspectGearSlot = onInspectGearSlot,
                onInspectSkill = onInspectSkill,
                onOpenTotalStats = onOpenTotalStats,
                onPickCommand = callbacks.onPickCommand,
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun HsrCharaPortraitBody(
    availableTabs: List<CharaDetailTab>,
    activeTab: CharaDetailTab,
    onSelectTab: (CharaDetailTab) -> Unit,
    resolved: ResolvedCharaPanelState,
    gameDir: String?,
    capabilities: EraUiCapabilities,
    clock: CharaPanelAnimClock,
    skillFilter: CharaSkillType?,
    onSelectSkillFilter: (CharaSkillType?) -> Unit,
    onInspectGearSlot: (CharaGearSlotSummary) -> Unit,
    onInspectSkill: (CharaSkillEntry) -> Unit,
    onOpenTotalStats: () -> Unit,
    callbacks: EraCharaPanelCallbacks,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (resolved.portrait != null) {
            CharaPortraitShowcase(
                profile = resolved.profile,
                portrait = resolved.portrait,
                clock = clock,
                canSwitchToThis = resolved.canSwitchToActive,
                onSwitchToThis = { resolved.activeRoomCharacter?.let(callbacks.onSwitchCharacter) },
                compactHeight = PortraitCompactHeight,
            )
        } else {
            CharaCompactIdentityHeader(
                profile = resolved.profile,
                canSwitchToThis = resolved.canSwitchToActive,
                onSwitchToThis = { resolved.activeRoomCharacter?.let(callbacks.onSwitchCharacter) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            availableTabs.forEach { tab ->
                val selected = tab == activeTab
                StigmaTabPill(
                    label = "${tab.symbol} ${tab.label}",
                    selected = selected,
                    accent = StigmaPalette.StigmaGoldBright,
                    height = 28.dp,
                    onClick = { onSelectTab(tab) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        HsrTabContentRouter(
            activeTab = activeTab,
            profile = resolved.profile,
            totalStats = resolved.totalStats,
            gameDir = gameDir,
            capabilities = capabilities,
            clock = clock,
            skillFilter = skillFilter,
            onSelectSkillFilter = onSelectSkillFilter,
            twoColumnSkills = false,
            onOpenLoadout = callbacks.onOpenLoadout,
            onInspectGearSlot = onInspectGearSlot,
            onInspectSkill = onInspectSkill,
            onOpenTotalStats = onOpenTotalStats,
            onPickCommand = callbacks.onPickCommand,
        )
    }
}

/** 无高清立绘时的星铁磨砂身份铭牌。 */
@Composable
private fun HsrEmblemShowcase(
    profile: CharaProfileSnapshot,
    canSwitchToThis: Boolean,
    onSwitchToThis: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .stigmaFrostedGlass(
                    shape = StigmaShape.Card,
                    backgroundBrush = StigmaBrushes.FrostedFloat,
                    borderBrush = StigmaBrushes.GoldBorder,
                    borderWidth = 0.85.dp,
                )
                .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val stars = profile.rarityStars?.coerceIn(1, 5) ?: 5
            Text(
                text = "★".repeat(stars),
                color = StigmaPalette.StigmaGoldBright,
                fontSize = 11.sp,
                letterSpacing = 2.sp,
            )
            profile.subtitleTag?.let { tag ->
                StigmaBadge(
                    label = tag,
                    accent = StigmaPalette.StigmaGoldBright,
                    backgroundColor = StigmaPalette.StigmaGoldSoft,
                )
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                listOf(StigmaPalette.StigmaGoldSoft, Color(0x88161529)),
                            ),
                        )
                        .border(1.dp, StigmaPalette.StigmaGoldBright.copy(alpha = 0.68f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = profile.callName.take(1).ifBlank { "✦" },
                    color = StigmaPalette.StigmaGoldBright,
                    fontFamily = FontFamily.Serif,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = profile.displayName,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            profile.title?.let { t ->
                Text(
                    text = t,
                    color = StigmaPalette.TextSecondary,
                    style = EraStigmaTypography.bodySmall,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            StigmaDivider()
            profile.battle?.let { rating ->
                HsrMetaLine(label = "战斗评级", value = rating, valueColor = StigmaPalette.StigmaGoldBright)
            }
            profile.work?.let { work ->
                HsrMetaLine(label = "身份履历", value = work)
            }
            profile.clothesSummary?.let { clothes ->
                HsrMetaLine(label = "当前着装", value = clothes)
            }
            if (canSwitchToThis) {
                Spacer(modifier = Modifier.height(2.dp))
                StigmaButton(
                    label = "✦ 切换为当前互动角色",
                    onClick = onSwitchToThis,
                    style = StigmaButtonStyle.Gold,
                    compact = true,
                    shape = StigmaShape.Chip,
                    modifier = Modifier.fillMaxWidth().height(30.dp),
                )
            }
        }
    }
}

@Composable
private fun HsrMetaLine(
    label: String,
    value: String,
    valueColor: Color = StigmaPalette.TextPrimary,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 10.sp, maxLines = 1)
        Text(
            text = value,
            color = valueColor,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun HsrTabContentRouter(
    activeTab: CharaDetailTab,
    profile: CharaProfileSnapshot,
    totalStats: EquipmentAggregateSnapshot?,
    gameDir: String?,
    capabilities: EraUiCapabilities,
    clock: CharaPanelAnimClock,
    skillFilter: CharaSkillType?,
    onSelectSkillFilter: (CharaSkillType?) -> Unit,
    twoColumnSkills: Boolean,
    onOpenLoadout: (GearSlotCategory?) -> Unit,
    onInspectGearSlot: (CharaGearSlotSummary) -> Unit,
    onInspectSkill: (CharaSkillEntry) -> Unit,
    onOpenTotalStats: () -> Unit,
    onPickCommand: (TurnButtonItem) -> Unit,
) {
    when (activeTab) {
        CharaDetailTab.DETAILS -> {
            HsrVitalsSection(profile = profile)
            totalStats?.let { snap ->
                EraTotalStatsSummaryBar(
                    snapshot = snap,
                    titlePrefix = "装备与权柄总加成",
                    onOpenDetail = onOpenTotalStats,
                )
            }
            if (profile.skills.any { it.actionButton != null }) {
                HsrQuickAbilitiesStrip(
                    skills = profile.skills.filter { it.actionButton != null },
                    onPickCommand = onPickCommand,
                )
            }
        }
        CharaDetailTab.SKILLS -> {
            if (profile.worldProgressions.isNotEmpty()) {
                CrossWorldProgressionSection(
                    worldProgressions = profile.worldProgressions,
                    twoColumns = twoColumnSkills,
                )
            }
            SkillsSection(
                skills = profile.skills,
                clock = clock,
                selectedFilter = skillFilter,
                onSelectFilter = onSelectSkillFilter,
                twoColumns = twoColumnSkills,
                onInspectSkill = onInspectSkill,
            )
        }
        CharaDetailTab.LOADOUT -> {
            if (capabilities.supportsLoadoutProtocol) {
                LoadoutSection(
                    gearSlots = profile.gearSlots,
                    gameDir = gameDir,
                    canTriggerNow = capabilities.canTriggerLoadoutNow,
                    onOpenLoadout = onOpenLoadout,
                    onInspectGearSlot = onInspectGearSlot,
                )
            } else {
                LoadoutProtocolUnavailableCard()
            }
        }
    }
}

@Composable
private fun HsrQuickAbilitiesStrip(
    skills: List<CharaSkillEntry>,
    onPickCommand: (TurnButtonItem) -> Unit,
) {
    StigmaGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.InsetPanel,
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            StigmaSectionTitle(title = "快捷能力调度", trailingText = "点击直达")
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                skills.forEach { sk ->
                    val btn = sk.actionButton ?: return@forEach
                    StigmaActionChip(
                        label = "${sk.type.badgeSymbol} ${sk.name} ▸",
                        onClick = { onPickCommand(btn) },
                        accent = sk.type.accent,
                        backgroundColor = sk.type.accent.copy(alpha = 0.14f),
                        height = 28.dp,
                        shape = StigmaShape.Chip,
                    )
                }
            }
        }
    }
}

@Composable
private fun HsrVitalsSection(profile: CharaProfileSnapshot) {
    StigmaGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.FrostedFloat,
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            StigmaSectionTitle(
                title = "角色属性与状态",
                trailingText = profile.battle ?: if (profile.isPlayer) "自机状态" else null,
            )
            if (profile.vitals.isEmpty()) {
                Text(
                    text = "当前回合暂无四维刻度数值",
                    color = StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.bodySmall,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    profile.vitals.forEachIndexed { idx, entry ->
                        VitalGaugeRow(entry = entry, tinted = idx % 2 == 0)
                    }
                }
            }
            if (hasRelationshipStats(profile)) {
                StigmaDivider(modifier = Modifier.padding(vertical = 2.dp))
                RelationshipStatsRow(profile = profile)
            }
            if (profile.flags.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    profile.flags.forEach { flag ->
                        StigmaBadge(
                            label = flag,
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                        )
                    }
                }
            }
        }
    }
}

private fun hasRelationshipStats(profile: CharaProfileSnapshot): Boolean =
    !profile.isPlayer ||
        profile.favor != null ||
        profile.trust != null ||
        profile.desire != null ||
        profile.emotion > 0 ||
        profile.reason > 0

@Composable
private fun VitalGaugeRow(
    entry: CharaVitalEntry,
    tinted: Boolean,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(StigmaShape.Chip)
                .background(if (tinted) Color(0x0DFFFFFF) else Color.Transparent)
                .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = entry.label,
            color = if (entry.isTsp) StigmaPalette.CyanGlow else StigmaPalette.StigmaGoldBright,
            style = EraStigmaTypography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.width(30.dp),
        )
        StigmaProgressBar(
            progress = entry.fillRatio,
            height = VitalBarHeight,
            startColor = entry.barStart,
            endColor = entry.barEnd,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = entry.displayValue,
            color = if (entry.isTsp) StigmaPalette.CyanGlow else StigmaPalette.TextPrimary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun RelationshipStatsRow(profile: CharaProfileSnapshot) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val favorDisplay = profile.favor ?: if (!profile.isPlayer) "0" else null
        favorDisplay?.let {
            StigmaBadge(label = "♥ 好感 $it", accent = StigmaPalette.RoseAccent, backgroundColor = StigmaPalette.RoseSoft)
        }
        val trustDisplay = profile.trust ?: if (!profile.isPlayer) "0" else null
        trustDisplay?.let {
            StigmaBadge(label = "✦ 信赖 $it", accent = StigmaPalette.CyanGlow, backgroundColor = StigmaPalette.GlassSoft)
        }
        profile.desire?.let {
            StigmaBadge(
                label = "欲求 $it%",
                accent = StigmaPalette.StigmaGold,
                backgroundColor = StigmaPalette.StigmaGoldSoft,
            )
        }
        if (!profile.isPlayer || profile.emotion > 0 || profile.reason > 0) {
            CharaStarGauge(label = "情", filled = profile.emotion, color = EmotionStarColor)
            CharaStarGauge(label = "理", filled = profile.reason, color = ReasonStarColor)
        }
    }
}

@Composable
private fun CharaStarGauge(
    label: String,
    filled: Int,
    color: Color,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(text = label, color = StigmaPalette.TextTertiary, style = EraStigmaTypography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            repeat(STAR_GAUGE_MAX) { idx ->
                Box(
                    modifier =
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (idx < filled) color else StarEmptyColor),
                )
            }
        }
    }
}

/**
 * 跨世界体系乘区：默认精简为单行横向磨砂胶囊，不把下方技能卡顶出首屏，点击可展开全部 12 界网格。
 */
@Suppress("CyclomaticComplexMethod")
@Composable
private fun CrossWorldProgressionSection(
    worldProgressions: List<CharaWorldProgressionSummary>,
    twoColumns: Boolean,
) {
    var expanded by remember(worldProgressions) { mutableStateOf(false) }
    val trainedCount = remember(worldProgressions) { worldProgressions.count { it.isTrained } }
    val ordered =
        remember(worldProgressions) {
            worldProgressions.sortedByDescending { it.isTrained }
        }
    val cols = if (twoColumns) 3 else 2

    StigmaGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.InsetPanel,
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "✦ 跨界体系",
                    color = StigmaPalette.StigmaGoldBright,
                    style = EraStigmaTypography.labelSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "$trainedCount/${worldProgressions.size} 界已修",
                    color = StigmaPalette.TextTertiary,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (expanded) "收起 ▴" else "全部 ▾",
                    color = StigmaPalette.StarlightHighlight,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier =
                        Modifier
                            .clip(StigmaShape.Pill)
                            .clickable { expanded = !expanded }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            if (!expanded) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    ordered.forEach { item ->
                        val accent = if (item.isTrained) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary
                        Row(
                            modifier =
                                Modifier
                                    .clip(StigmaShape.Pill)
                                    .background(
                                        if (item.isTrained) StigmaPalette.StigmaGoldSoft else Color(0x38151428),
                                    )
                                    .border(
                                        width = 0.55.dp,
                                        color =
                                            if (item.isTrained) {
                                                StigmaPalette.StigmaGoldBorder
                                            } else {
                                                Color(0x1CFFFFFF)
                                            },
                                        shape = StigmaShape.Pill,
                                    )
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = item.worldDisplayName,
                                color = if (item.isTrained) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                            )
                            Text(
                                text = item.multiplierText,
                                color = accent,
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (item.isTrained) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                            )
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ordered.chunked(cols).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            rowItems.forEach { item ->
                                val accent =
                                    if (item.isTrained) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary
                                Column(
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .clip(StigmaShape.Chip)
                                            .background(Color(0x52121124))
                                            .border(
                                                0.55.dp,
                                                if (item.isTrained) {
                                                    StigmaPalette.StigmaGoldHairline
                                                } else {
                                                    Color(0x18FFFFFF)
                                                },
                                                StigmaShape.Chip,
                                            )
                                            .padding(horizontal = 7.dp, vertical = 5.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = item.worldDisplayName,
                                            color =
                                                if (item.isTrained) {
                                                    StigmaPalette.TextPrimary
                                                } else {
                                                    StigmaPalette.TextSecondary
                                                },
                                            fontSize = 9.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "${item.activeTrackCount}/${item.totalTrackCount}",
                                            color = StigmaPalette.TextTertiary,
                                            fontSize = 8.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    }
                                    Text(
                                        text = item.multiplierText,
                                        color = accent,
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (item.isTrained) FontWeight.Bold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            repeat(cols - rowItems.size) { Spacer(modifier = Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

/** 去套娃技能区：筛选条与通透磨砂技能卡直接呼吸在星穹氛围底上，不再外包一层大盒子。 */
@Composable
@Suppress("LongParameterList")
private fun SkillsSection(
    skills: List<CharaSkillEntry>,
    clock: CharaPanelAnimClock,
    selectedFilter: CharaSkillType?,
    onSelectFilter: (CharaSkillType?) -> Unit,
    twoColumns: Boolean,
    onInspectSkill: (CharaSkillEntry) -> Unit,
) {
    val shown =
        remember(skills, selectedFilter) {
            if (selectedFilter == null) skills else skills.filter { it.type == selectedFilter }
        }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        SkillTypeFilterRow(skills = skills, selected = selectedFilter, onSelect = onSelectFilter)
        SkillCardList(
            shown = shown,
            clock = clock,
            twoColumns = twoColumns,
            onInspectSkill = onInspectSkill,
        )
    }
}

@Composable
private fun SkillCardList(
    shown: List<CharaSkillEntry>,
    clock: CharaPanelAnimClock,
    twoColumns: Boolean,
    onInspectSkill: (CharaSkillEntry) -> Unit,
) {
    if (shown.isEmpty()) {
        Text(
            text = "当前筛选类型下暂无已记录技能",
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.bodySmall,
            modifier = Modifier.padding(vertical = 12.dp),
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (twoColumns) {
            shown.chunked(2).forEach { pair ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    pair.forEach { skill ->
                        CharaSkillEffectCard(
                            skill = skill,
                            clock = clock,
                            onInspectSkill = onInspectSkill,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        } else {
            shown.forEach { skill ->
                CharaSkillEffectCard(
                    skill = skill,
                    clock = clock,
                    onInspectSkill = onInspectSkill,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun SkillTypeFilterRow(
    skills: List<CharaSkillEntry>,
    selected: CharaSkillType?,
    onSelect: (CharaSkillType?) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val allActive = selected == null
        StigmaActionChip(
            label = "全部 ${skills.size}",
            onClick = { onSelect(null) },
            accent = if (allActive) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
            backgroundColor = if (allActive) StigmaPalette.StigmaGoldSoft else Color(0x5218172D),
            height = 24.dp,
        )
        CharaSkillType.entries.forEach { type ->
            val count = skills.count { it.type == type }
            if (count > 0 || selected == type) {
                val active = selected == type
                StigmaActionChip(
                    label = "${type.badgeSymbol} ${type.label} $count",
                    onClick = { onSelect(if (active) null else type) },
                    accent = if (active) type.accent else StigmaPalette.TextSecondary,
                    backgroundColor = if (active) type.accent.copy(alpha = 0.20f) else Color(0x5218172D),
                    height = 24.dp,
                )
            }
        }
    }
}

/**
 * 星铁风磨砂技能卡：
 * - 通透黑曜磨砂底 + 左侧 2.5dp 类型光条 + 柔和方向受光细边（告别高饱和荧光粗边框）；
 * - 精炼三层排版（名称与生效状态点 / 核心数值高亮 / 单行描述），零标签堆砌、零光效压字。
 */
@Composable
private fun CharaSkillEffectCard(
    skill: CharaSkillEntry,
    clock: CharaPanelAnimClock,
    onInspectSkill: (CharaSkillEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val type = skill.type
    val isActiveNumeric = skill.implStatus == CharaSkillImplStatus.ACTIVE_NUMERIC
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        Brush.horizontalGradient(
            listOf(
                type.accent.copy(alpha = if (isActiveNumeric) 0.14f else 0.06f),
                Color(0x94151428),
                Color(0xA60E0D1D),
            ),
        )
    val borderBrush =
        Brush.linearGradient(
            listOf(
                type.accent.copy(alpha = if (isActiveNumeric) 0.44f else 0.22f),
                Color(0x20FFFFFF),
                Color(0x10FFFFFF),
            ),
        )
    Box(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = 0.75.dp,
                    accentRim = type.accent,
                    showSpecularSheen = isActiveNumeric,
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                ) { onInspectSkill(skill) },
    ) {
        CharaSkillEffectCanvas(type = type, clock = clock, modifier = Modifier.matchParentSize())
        // 左侧星铁微光竖条
        Box(
            modifier =
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(vertical = 10.dp, horizontal = 3.dp)
                    .width(2.5.dp)
                    .height(28.dp)
                    .clip(StigmaShape.Pill)
                    .background(type.accent.copy(alpha = if (isActiveNumeric) 0.92f else 0.42f)),
        )
        SkillCardTextBody(skill = skill)
    }
}

@Composable
private fun SkillCardTextBody(skill: CharaSkillEntry) {
    val type = skill.type
    val isActiveNumeric = skill.implStatus == CharaSkillImplStatus.ACTIVE_NUMERIC
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 第 1 行：类型徽记 + 技能名 + 生效微光点 + 右侧阶位
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = type.badgeSymbol,
                color = type.accent,
                fontSize = 11.sp,
            )
            Text(
                text = skill.name,
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Box(
                modifier =
                    Modifier
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(
                            if (isActiveNumeric) StigmaPalette.Emerald else StigmaPalette.TextTertiary.copy(alpha = 0.45f),
                        ),
            )
            Spacer(modifier = Modifier.weight(1f))
            skill.levelTag?.let { lv ->
                Text(
                    text = lv,
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
        // 第 2 行：核心实算数值高亮（替代满屏重复绿色大胶囊）+ 极简右箭头
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (skill.numericBadge != null) {
                Text(
                    text = skill.numericBadge,
                    color = if (isActiveNumeric) StigmaPalette.CyanGlow else StigmaPalette.TextSecondary,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier
                            .clip(StigmaShape.Pill)
                            .background(
                                if (isActiveNumeric) Color(0x285CE5BE) else Color(0x1EFFFFFF),
                            )
                            .padding(horizontal = 6.dp, vertical = 1.5.dp)
                            .weight(1f, fill = false),
                )
            } else {
                Text(
                    text = skill.activeStateLabel,
                    color = StigmaPalette.TextTertiary,
                    fontSize = 9.sp,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "›",
                color = StigmaPalette.StigmaGold.copy(alpha = 0.72f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        // 第 3 行：精简摘要
        Text(
            text = skill.subtitle,
            color = StigmaPalette.TextSecondary.copy(alpha = 0.88f),
            style = EraStigmaTypography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 能力与技能点击详情弹窗：无截断展示完整说明、触发条件、真实公式数值与实装状态标签。 */
@Composable
private fun EraSkillDetailDialog(
    skill: CharaSkillEntry,
    isLandscape: Boolean,
    onTriggerAction: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val isActiveNumeric = skill.implStatus == CharaSkillImplStatus.ACTIVE_NUMERIC
    val statusAccent = if (isActiveNumeric) StigmaPalette.Emerald else StigmaPalette.StigmaGoldBright
    val statusBg = if (isActiveNumeric) StigmaPalette.EmeraldSoft else StigmaPalette.StigmaGoldSoft
    val maxWidth = if (isLandscape) 560.dp else 440.dp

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
                        .fillMaxWidth(if (isLandscape) 0.70f else 0.90f)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                shape = StigmaShape.Card,
                backgroundBrush = StigmaBrushes.HeroCard,
                borderBrush = Brush.linearGradient(listOf(skill.type.accent.copy(alpha = 0.85f), statusAccent.copy(alpha = 0.55f))),
                borderWidth = 0.9.dp,
                contentPadding = PaddingValues(14.dp),
                shimmerEnabled = isActiveNumeric,
                ornamental = true,
                ornamentColor = skill.type.accent,
                animateEnter = true,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "${skill.type.badgeSymbol} ${skill.name}",
                            color = StigmaPalette.TextPrimary,
                            style = EraStigmaTypography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StigmaBadge(
                                label = "【${skill.implStatus.badgeLabel}】",
                                accent = statusAccent,
                                backgroundColor = statusBg,
                            )
                            StigmaBadge(
                                label = skill.activeStateLabel,
                                accent = StigmaPalette.CyanGlow,
                                backgroundColor = StigmaPalette.GlassSoft,
                            )
                            skill.levelTag?.let { lv ->
                                StigmaBadge(
                                    label = lv,
                                    accent = StigmaPalette.StigmaGoldBright,
                                    backgroundColor = StigmaPalette.StigmaGoldSoft,
                                )
                            }
                        }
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
                StigmaDivider(modifier = Modifier.padding(vertical = 8.dp))
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SkillDetailBlock(title = "完整描述", content = skill.fullDescription, contentColor = StigmaPalette.TextPrimary)
                    SkillDetailBlock(title = "触发条件与生效范围", content = skill.triggerCondition, contentColor = StigmaPalette.TextSecondary)
                    SkillDetailBlock(
                        title = if (isActiveNumeric) "战斗公式与实算数值明细" else "实装核查说明",
                        content = skill.numericFormula,
                        contentColor = if (isActiveNumeric) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                    )
                }
                StigmaDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StigmaButton(
                        label = "关闭",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(34.dp),
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                    )
                    if (onTriggerAction != null) {
                        StigmaButton(
                            label = "立即触发 ▸",
                            onClick = onTriggerAction,
                            modifier = Modifier.weight(1.2f).height(34.dp),
                            style = StigmaButtonStyle.Gold,
                            compact = true,
                            shape = StigmaShape.Chip,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillDetailBlock(
    title: String,
    content: String,
    contentColor: Color,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaFrostedGlass(
                    shape = StigmaShape.Chip,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush = StigmaBrushes.HairlineBorder,
                    borderWidth = 0.6.dp,
                    showSpecularSheen = false,
                )
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = content,
            color = contentColor,
            style = EraStigmaTypography.bodySmall,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun LoadoutSection(
    gearSlots: List<CharaGearSlotSummary>,
    gameDir: String?,
    canTriggerNow: Boolean,
    onOpenLoadout: (GearSlotCategory?) -> Unit,
    onInspectGearSlot: (CharaGearSlotSummary) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StigmaSectionTitle(
                title = "战备配装",
                trailingText = "长按看详情",
                modifier = Modifier.weight(1f),
            )
            StigmaActionChip(
                label = if (canTriggerNow) "调整配装 ▸" else "当前不可调",
                onClick = { onOpenLoadout(null) },
                enabled = canTriggerNow,
                accent = if (canTriggerNow) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                backgroundColor = if (canTriggerNow) StigmaPalette.StigmaGoldSoft else StigmaPalette.GlassSoft,
                height = 26.dp,
                shape = StigmaShape.Chip,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            gearSlots.chunked(2).forEach { rowSlots ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowSlots.forEach { slot ->
                        GearSlotTile(
                            slot = slot,
                            gameDir = gameDir,
                            enabled = canTriggerNow,
                            onClick = { onOpenLoadout(slot.category) },
                            onLongClick = { onInspectGearSlot(slot) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (rowSlots.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadoutProtocolUnavailableCard() {
    StigmaGlassPanel(
        modifier = Modifier.fillMaxWidth(),
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.InsetPanel,
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StigmaSectionTitle(title = "战备配装", trailingText = "未启用")
            Text(
                text = "本作未提供配装协议",
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.bodySmall,
            )
        }
    }
}

@Suppress("LongParameterList")
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GearSlotTile(
    slot: CharaGearSlotSummary,
    gameDir: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent =
        when (slot.category) {
            GearSlotCategory.WEAPON -> StigmaPalette.Crimson
            GearSlotCategory.OUTFIT -> StigmaPalette.CyanGlow
            GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT -> StigmaPalette.StigmaGold
            GearSlotCategory.FAMILIAR -> StigmaPalette.StarlightHighlight
        }
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (slot.equipped) {
            Brush.horizontalGradient(listOf(accent.copy(alpha = 0.14f), Color(0x9416152B), Color(0xA60E0D1D)))
        } else {
            StigmaBrushes.InsetPanel
        }
    val borderBrush =
        if (slot.equipped) {
            Brush.linearGradient(listOf(accent.copy(alpha = 0.56f), Color(0x22FFFFFF)))
        } else {
            StigmaBrushes.HairlineBorder
        }
    Row(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.96f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = 0.75.dp,
                    accentRim = accent,
                    showSpecularSheen = slot.equipped,
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = { if (enabled) onClick() else onLongClick() },
                    onLongClick = onLongClick,
                )
                .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        EraGearIcon(
            category = slot.category,
            rarity = slot.rarityTag,
            gameDir = gameDir,
            itemId = slot.equippedItemId,
            size = 38.dp,
            dimmed = !slot.equipped,
            contentDescription = slot.primaryName,
        )
        GearSlotTileBody(slot = slot, accent = accent, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun GearSlotTileBody(
    slot: CharaGearSlotSummary,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = slot.slotTitle,
                color = accent,
                style = EraStigmaTypography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            (slot.rarityTag ?: slot.countBadge)?.let { badge ->
                Text(
                    text = badge,
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
        Text(
            text = slot.primaryName,
            color = if (slot.equipped) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
            style = EraStigmaTypography.labelMedium,
            fontWeight = if (slot.equipped) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = slot.detailText,
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
