@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "FunctionNaming",
    "TooManyFunctions",
    "MagicNumber",
    "MatchingDeclarationName",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.util.Log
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
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.combat.bridge.LoadoutProtocolRequest
import com.mistbell.tavern.v3.feature.era.combat.bridge.LoadoutRemovedOwned
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.BuildEvalContext
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentAggregateSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentStatAggregator
import com.mistbell.tavern.v3.feature.era.combat.engine.SelfConvergenceEngine
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSetSlots
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 配装编辑器四大分区。 */
internal enum class LoadoutEditorTab(
    val label: String,
    val symbol: String,
) {
    WEAPON("武器", "⚔"),
    OUTFIT("服装", "🛡"),
    BADGE("徽章", "✦"),
    FAMILIAR("使魔", "◈"),
}

/** 将装备槽位枚举映射为配装编辑器对应分区。 */
internal fun GearSlotCategory.toLoadoutEditorTab(): LoadoutEditorTab =
    when (this) {
        GearSlotCategory.WEAPON -> LoadoutEditorTab.WEAPON
        GearSlotCategory.OUTFIT -> LoadoutEditorTab.OUTFIT
        GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT -> LoadoutEditorTab.BADGE
        GearSlotCategory.FAMILIAR -> LoadoutEditorTab.FAMILIAR
    }

private const val WEAPON_SLOT_COUNT = 3
private const val LANDSCAPE_GRID_COLS = 2
private const val PORTRAIT_GRID_COLS = 1
private const val LOADOUT_LOG_TAG = "EraLoadoutSheet"
private const val UNKNOWN_GEAR_TITLE = "⚠ 未收录装备"
private const val UNKNOWN_GEAR_SUBTITLE = "图鉴未收录该条目，建议移除清理"
private const val LOADING_GEAR_TITLE = "加载中…"

private val CheckBoxSize = 17.dp
private val LoadoutSlotIconSize = 36.dp
private val LoadoutListIconSize = 38.dp

/** 配装列表单条展示模型（未收录条目隐藏裸 ID，提供移除入口）。 */
private data class LoadoutDisplayItem(
    val id: String,
    val iconItemId: String,
    val title: String,
    val subtitle: String,
    val rarity: String?,
    val category: GearSlotCategory,
    val world: String?,
    val accent: Color,
    val statusTags: List<String>,
    val selectedInCurrent: Boolean,
    val isUnknown: Boolean = false,
)

/** 当前配装面板中检测到的失效/未收录装备汇总。 */
private data class InvalidGearSummary(
    val removedOwned: LoadoutRemovedOwned,
    val invalidEquipCount: Int,
) {
    val ownedCount: Int
        get() =
            removedOwned.weapons.size +
                removedOwned.outfits.size +
                removedOwned.badges.size +
                removedOwned.familiars.size

    val totalCount: Int
        get() = ownedCount + invalidEquipCount
}

/** 当前长按或点击详情打开的装备详情浮层状态。 */
private data class LoadoutDetailModalState(
    val target: EraGearDetailTarget,
    val editingSubSet: Boolean = false,
    val onToggleEquip: () -> Unit,
)

/**
 * 星铁风「左装右库」通透磨砂战备编辑器：
 * - 横屏取消全部顶部大标题与多层堆叠，左侧 66dp 竖轨 + 240dp 配装控制塔 + 右侧 100% 通高装备库；
 * - 完整保留四分区双套配装、实时总加成明细、长按详情与失效装备一键清理。
 */
@Composable
@Suppress("LongParameterList")
internal fun EraLoadoutSheet(
    request: LoadoutProtocolRequest,
    sessionKey: String,
    gameDir: String?,
    initialTab: LoadoutEditorTab = LoadoutEditorTab.WEAPON,
    isLandscape: Boolean,
    onSave: (LoadoutState, LoadoutRemovedOwned) -> Boolean,
    onCancel: () -> Boolean,
) {
    val normalizedOwnedWeapons = remember(sessionKey, request.ownedWeapons) { normalizeIdList(request.ownedWeapons) }
    val normalizedOwnedOutfits = remember(sessionKey, request.ownedOutfits) { normalizeIdList(request.ownedOutfits) }
    val normalizedOwnedBadges = remember(sessionKey, request.ownedBadges) { normalizeIdList(request.ownedBadges) }
    val normalizedOwnedFamiliars = remember(sessionKey, request.ownedFamiliars) { normalizeIdList(request.ownedFamiliars) }

    var ownedWeapons by remember(sessionKey, normalizedOwnedWeapons) { mutableStateOf(normalizedOwnedWeapons) }
    var ownedOutfits by remember(sessionKey, normalizedOwnedOutfits) { mutableStateOf(normalizedOwnedOutfits) }
    var ownedBadges by remember(sessionKey, normalizedOwnedBadges) { mutableStateOf(normalizedOwnedBadges) }
    var ownedFamiliars by remember(sessionKey, normalizedOwnedFamiliars) { mutableStateOf(normalizedOwnedFamiliars) }
    var draft by remember(sessionKey) { mutableStateOf(normalizeLoadoutSlots(request.loadout)) }
    var activeTab by remember(sessionKey, initialTab) { mutableStateOf(initialTab) }
    var weaponSetIsSub by remember(sessionKey) { mutableStateOf(false) }
    var selectedWeaponSlot by remember(sessionKey) { mutableIntStateOf(0) }
    var outfitSetIsSub by remember(sessionKey) { mutableStateOf(false) }
    var badgeSetIsSub by remember(sessionKey) { mutableStateOf(false) }
    var submitting by remember(sessionKey) { mutableStateOf(false) }
    var detailModal by remember(sessionKey) { mutableStateOf<LoadoutDetailModalState?>(null) }
    var totalStatsDialogOpen by remember(sessionKey) { mutableStateOf(false) }

    LaunchedEffect(initialTab) { activeTab = initialTab }

    val catalog by
        produceState<GearCatalog?>(initialValue = null, gameDir) {
            value = withContext(Dispatchers.IO) { EraCharaCatalogCache.getOrLoad(gameDir) }
        }

    LaunchedEffect(sessionKey, catalog) {
        val loaded = catalog ?: return@LaunchedEffect
        logUnresolvedGearDiagnostics(
            catalog = loaded,
            ownedWeapons = normalizedOwnedWeapons,
            ownedOutfits = normalizedOwnedOutfits,
            ownedBadges = normalizedOwnedBadges,
            ownedFamiliars = normalizedOwnedFamiliars,
            loadout = normalizeLoadoutSlots(request.loadout),
        )
    }

    val totalStatsSnapshot =
        remember(catalog, draft, request.meta) {
            val loaded = catalog ?: return@remember null
            val meta = request.meta
            EquipmentStatAggregator.aggregate(
                catalog = loaded,
                loadout = draft,
                baseCtx =
                    BuildEvalContext(
                        companionIds = meta.companionIds,
                        selfConvergence = meta.selfConvergence,
                        collapseFormActive = meta.collapseFormActive,
                    ),
                achievementBonus = meta.achievementBonus,
                marriedCount = meta.marriedCount,
                activeWorldId = meta.worldId,
                overrideBaseHp = meta.baseHp,
                fallbackAbls = meta.ablLevels,
                fallbackConvergedWorlds = meta.convergedWorlds,
            )
        }

    val invalidSummary =
        remember(catalog, ownedWeapons, ownedOutfits, ownedBadges, ownedFamiliars, draft) {
            collectInvalidGearSummary(
                catalog = catalog,
                ownedWeapons = ownedWeapons,
                ownedOutfits = ownedOutfits,
                ownedBadges = ownedBadges,
                ownedFamiliars = ownedFamiliars,
                draft = draft,
            )
        }

    val removeSingleInvalid: (GearSlotCategory, String) -> Unit = { category, targetId ->
        if (!submitting) {
            val cleanedDraft = stripGearIdFromLoadout(draft, category, targetId)
            val removed =
                when (category) {
                    GearSlotCategory.WEAPON -> {
                        ownedWeapons = ownedWeapons.filterNot { it == targetId }
                        LoadoutRemovedOwned(weapons = listOf(targetId))
                    }
                    GearSlotCategory.OUTFIT -> {
                        ownedOutfits = ownedOutfits.filterNot { it == targetId }
                        LoadoutRemovedOwned(outfits = listOf(targetId))
                    }
                    GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT -> {
                        ownedBadges = ownedBadges.filterNot { it == targetId }
                        LoadoutRemovedOwned(badges = listOf(targetId))
                    }
                    GearSlotCategory.FAMILIAR -> {
                        ownedFamiliars = ownedFamiliars.filterNot { it == targetId }
                        LoadoutRemovedOwned(familiars = listOf(targetId))
                    }
                }
            draft = cleanedDraft
            if (onSave(cleanedDraft, removed)) {
                submitting = true
            }
        }
    }

    val purgeAllInvalid: () -> Unit = {
        val loaded = catalog
        if (!submitting && loaded != null && invalidSummary.totalCount > 0) {
            val removed = invalidSummary.removedOwned
            val cleanedDraft = stripInvalidGearFromLoadout(draft, loaded)
            ownedWeapons = ownedWeapons.filterNot { it in removed.weapons }
            ownedOutfits = ownedOutfits.filterNot { it in removed.outfits }
            ownedBadges = ownedBadges.filterNot { it in removed.badges }
            ownedFamiliars = ownedFamiliars.filterNot { it in removed.familiars }
            draft = cleanedDraft
            if (onSave(cleanedDraft, removed)) {
                submitting = true
            }
        }
    }

    val distinctOwnedBadges = remember(ownedBadges) { ownedBadges.distinct() }
    val hasCatalogSubBadges =
        remember(distinctOwnedBadges, catalog) {
            distinctOwnedBadges.any { GearCatalogLoader.resolveBadge(catalog, it)?.worksInSubSet == true }
        }

    val currentDisplayItems =
        remember(
            activeTab,
            ownedWeapons,
            ownedOutfits,
            distinctOwnedBadges,
            ownedFamiliars,
            draft,
            catalog,
            weaponSetIsSub,
            outfitSetIsSub,
            badgeSetIsSub,
            hasCatalogSubBadges,
        ) {
            when (activeTab) {
                LoadoutEditorTab.WEAPON -> buildWeaponDisplayItems(ownedWeapons, draft, catalog, weaponSetIsSub)
                LoadoutEditorTab.OUTFIT -> buildOutfitDisplayItems(ownedOutfits, draft, catalog, outfitSetIsSub)
                LoadoutEditorTab.BADGE ->
                    buildBadgeDisplayItems(distinctOwnedBadges, draft, catalog, badgeSetIsSub, hasCatalogSubBadges)
                LoadoutEditorTab.FAMILIAR -> buildFamiliarDisplayItems(ownedFamiliars, draft, catalog)
            }
        }

    val currentEmptyHint =
        when (activeTab) {
            LoadoutEditorTab.WEAPON -> "当前暂无已拥有的武器"
            LoadoutEditorTab.OUTFIT -> "当前暂无已拥有的服装"
            LoadoutEditorTab.BADGE -> if (badgeSetIsSub) "当前暂无已拥有的副套徽章" else "当前暂无已拥有的徽章"
            LoadoutEditorTab.FAMILIAR -> "当前暂无已拥有的使魔"
        }

    val handleToggleItem: (String) -> Unit = { itemId ->
        when (activeTab) {
            LoadoutEditorTab.WEAPON -> {
                val (next, nextSlot) = toggleWeaponSelection(draft, weaponSetIsSub, selectedWeaponSlot, itemId)
                draft = next
                selectedWeaponSlot = nextSlot
            }
            LoadoutEditorTab.OUTFIT -> {
                val cur = if (outfitSetIsSub) draft.subSet.outfitId else draft.mainSet.outfitId
                draft = setOutfitForSet(draft, outfitSetIsSub, if (cur == itemId) null else itemId)
            }
            LoadoutEditorTab.BADGE -> {
                draft = toggleBadgeSelection(draft, catalog, badgeSetIsSub, hasCatalogSubBadges, itemId)
            }
            LoadoutEditorTab.FAMILIAR -> {
                draft = draft.copy(familiarId = if (draft.familiarId == itemId) null else itemId)
            }
        }
    }

    val handleInspectItem: (LoadoutDisplayItem) -> Unit = { item ->
        val editingSub =
            when (activeTab) {
                LoadoutEditorTab.WEAPON -> weaponSetIsSub
                LoadoutEditorTab.OUTFIT -> outfitSetIsSub
                LoadoutEditorTab.BADGE -> badgeSetIsSub
                LoadoutEditorTab.FAMILIAR -> false
            }
        val locationLabel =
            item.statusTags.takeIf { it.isNotEmpty() }?.joinToString(" / ")
                ?: if (item.selectedInCurrent && activeTab == LoadoutEditorTab.FAMILIAR) "出战使魔位" else null
        detailModal =
            LoadoutDetailModalState(
                target =
                    EraGearDetailTarget(
                        itemId = item.id,
                        category = item.category,
                        fallbackName = item.title,
                        fallbackRarity = item.rarity,
                        isEquipped = item.selectedInCurrent,
                        equippedLocationLabel = locationLabel,
                        canToggleEquip = !item.isUnknown || item.selectedInCurrent,
                    ),
                editingSubSet = editingSub,
                onToggleEquip = { handleToggleItem(item.id) },
            )
    }

    val handleCancel: () -> Unit = {
        if (!submitting && onCancel()) submitting = true
    }
    val handleSave: () -> Unit = {
        if (!submitting && onSave(draft, LoadoutRemovedOwned())) submitting = true
    }

    StigmaAtmosphericBackdrop(
        modifier =
            Modifier
                .fillMaxSize()
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        accentGlow = tabAccent(activeTab),
        secondaryGlow = StigmaPalette.HonkaiViolet,
    ) {
        if (isLandscape) {
            Row(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .displayCutoutPadding()
                        .padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 1. 最左 66dp 磨砂分类竖轨（内置极简返回与全卸）
                LoadoutLeftNavRail(
                    activeTab = activeTab,
                    draft = draft,
                    submitting = submitting,
                    onSelectTab = { activeTab = it },
                    onUnequipAll = { draft = emptyLoadoutFrom(draft) },
                    onCancel = handleCancel,
                )

                // 2. 中左通透配装台（当前槽位 + 精简总加成 + 保存主按钮）
                LoadoutActiveConsoleColumn(
                    activeTab = activeTab,
                    draft = draft,
                    catalog = catalog,
                    gameDir = gameDir,
                    weaponSetIsSub = weaponSetIsSub,
                    selectedWeaponSlot = selectedWeaponSlot,
                    outfitSetIsSub = outfitSetIsSub,
                    badgeSetIsSub = badgeSetIsSub,
                    hasCatalogSubBadges = hasCatalogSubBadges,
                    totalStats = totalStatsSnapshot,
                    submitting = submitting,
                    onToggleWeaponSet = { isSub ->
                        weaponSetIsSub = isSub
                        selectedWeaponSlot = firstEmptyWeaponSlot(draft, isSub)
                    },
                    onSelectWeaponSlot = { selectedWeaponSlot = it },
                    onToggleOutfitSet = { outfitSetIsSub = it },
                    onToggleBadgeSet = { badgeSetIsSub = it },
                    onUpdateDraft = { next, nextSlot ->
                        draft = next
                        if (nextSlot != null) selectedWeaponSlot = nextSlot
                    },
                    onInspectSlot = { target, isSub, toggle ->
                        detailModal = LoadoutDetailModalState(target, isSub, toggle)
                    },
                    onOpenTotalStats = { totalStatsDialogOpen = true },
                    onSave = handleSave,
                    modifier = Modifier.weight(0.37f).fillMaxHeight(),
                )

                // 3. 右侧 100% 通高装备库
                Column(
                    modifier = Modifier.weight(0.63f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (invalidSummary.totalCount > 0) {
                        InvalidGearWarningBanner(
                            invalidCount = invalidSummary.totalCount,
                            submitting = submitting,
                            onPurgeAll = purgeAllInvalid,
                        )
                    }
                    LoadoutOwnedGrid(
                        items = currentDisplayItems,
                        gameDir = gameDir,
                        emptyHint = currentEmptyHint,
                        isLandscape = true,
                        onToggleItem = handleToggleItem,
                        onLongClickItem = handleInspectItem,
                        onRemoveInvalid = { id ->
                            val cat =
                                when (activeTab) {
                                    LoadoutEditorTab.WEAPON -> GearSlotCategory.WEAPON
                                    LoadoutEditorTab.OUTFIT -> GearSlotCategory.OUTFIT
                                    LoadoutEditorTab.BADGE -> GearSlotCategory.BADGE
                                    LoadoutEditorTab.FAMILIAR -> GearSlotCategory.FAMILIAR
                                }
                            removeSingleInvalid(cat, id)
                        },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
        } else {
            // 竖屏精简排版：单行顶栏 + 紧凑槽位区 + 通高装备库 + 底部保存栏
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .displayCutoutPadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(30.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StigmaCompactBackButton(onClick = handleCancel)
                    Row(
                        modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        LoadoutEditorTab.entries.forEach { tab ->
                            StigmaTabPill(
                                label = tab.label,
                                selected = tab == activeTab,
                                count = tabCountNumber(tab, draft),
                                accent = tabAccent(tab),
                                height = 28.dp,
                                onClick = { activeTab = tab },
                            )
                        }
                    }
                    StigmaActionChip(
                        label = "全卸",
                        onClick = { draft = emptyLoadoutFrom(draft) },
                        enabled = !submitting,
                        accent = StigmaPalette.Crimson,
                        backgroundColor = StigmaPalette.CrimsonSoft,
                        height = 26.dp,
                        shape = StigmaShape.Pill,
                    )
                }
                if (invalidSummary.totalCount > 0) {
                    InvalidGearWarningBanner(
                        invalidCount = invalidSummary.totalCount,
                        submitting = submitting,
                        onPurgeAll = purgeAllInvalid,
                    )
                }
                totalStatsSnapshot?.let { snap ->
                    LoadoutCompactStatsCard(
                        snapshot = snap,
                        onOpenDetail = { totalStatsDialogOpen = true },
                    )
                }
                LoadoutActiveSlotPanel(
                    activeTab = activeTab,
                    draft = draft,
                    catalog = catalog,
                    gameDir = gameDir,
                    weaponSetIsSub = weaponSetIsSub,
                    selectedWeaponSlot = selectedWeaponSlot,
                    outfitSetIsSub = outfitSetIsSub,
                    badgeSetIsSub = badgeSetIsSub,
                    hasCatalogSubBadges = hasCatalogSubBadges,
                    horizontalWeaponRow = true,
                    onToggleWeaponSet = { isSub ->
                        weaponSetIsSub = isSub
                        selectedWeaponSlot = firstEmptyWeaponSlot(draft, isSub)
                    },
                    onSelectWeaponSlot = { selectedWeaponSlot = it },
                    onToggleOutfitSet = { outfitSetIsSub = it },
                    onToggleBadgeSet = { badgeSetIsSub = it },
                    onUpdateDraft = { next, nextSlot ->
                        draft = next
                        if (nextSlot != null) selectedWeaponSlot = nextSlot
                    },
                    onInspectSlot = { target, isSub, toggle ->
                        detailModal = LoadoutDetailModalState(target, isSub, toggle)
                    },
                )
                LoadoutOwnedGrid(
                    items = currentDisplayItems,
                    gameDir = gameDir,
                    emptyHint = currentEmptyHint,
                    isLandscape = false,
                    onToggleItem = handleToggleItem,
                    onLongClickItem = handleInspectItem,
                    onRemoveInvalid = { id ->
                        val cat =
                            when (activeTab) {
                                LoadoutEditorTab.WEAPON -> GearSlotCategory.WEAPON
                                LoadoutEditorTab.OUTFIT -> GearSlotCategory.OUTFIT
                                LoadoutEditorTab.BADGE -> GearSlotCategory.BADGE
                                LoadoutEditorTab.FAMILIAR -> GearSlotCategory.FAMILIAR
                            }
                        removeSingleInvalid(cat, id)
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StigmaButton(
                        label = "取消",
                        onClick = handleCancel,
                        enabled = !submitting,
                        style = StigmaButtonStyle.Glass,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(0.8f).height(36.dp),
                    )
                    StigmaButton(
                        label = if (submitting) "保存中…" else "✦ 保存配装",
                        onClick = handleSave,
                        enabled = !submitting,
                        style = StigmaButtonStyle.Gold,
                        compact = true,
                        shape = StigmaShape.Chip,
                        modifier = Modifier.weight(1.4f).height(36.dp),
                    )
                }
            }
        }

        detailModal?.let { modal ->
            EraGearDetailOverlay(
                target = modal.target,
                catalog = catalog,
                gameDir = gameDir,
                isLandscape = isLandscape,
                loadout = draft,
                editingSubSet = modal.editingSubSet,
                onToggleEquip = {
                    modal.onToggleEquip()
                    detailModal = null
                },
                onDismiss = { detailModal = null },
            )
        }
        if (totalStatsDialogOpen && totalStatsSnapshot != null) {
            EraTotalStatsDetailDialog(
                snapshot = totalStatsSnapshot,
                isLandscape = isLandscape,
                onDismiss = { totalStatsDialogOpen = false },
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun LoadoutLeftNavRail(
    activeTab: LoadoutEditorTab,
    draft: LoadoutState,
    submitting: Boolean,
    onSelectTab: (LoadoutEditorTab) -> Unit,
    onUnequipAll: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier.width(66.dp).fillMaxHeight(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        StigmaCompactBackButton(
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth(),
        )
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush = StigmaBrushes.HairlineBorder,
                        borderWidth = 0.65.dp,
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 6.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            LoadoutEditorTab.entries.forEach { tab ->
                StigmaVerticalNavItem(
                    symbol = tab.symbol,
                    label = tab.label,
                    selected = tab == activeTab,
                    count = tabCountNumber(tab, draft),
                    accent = tabAccent(tab),
                    onClick = { onSelectTab(tab) },
                )
            }
        }
        StigmaActionChip(
            label = "全卸",
            onClick = onUnequipAll,
            enabled = !submitting,
            accent = StigmaPalette.Crimson,
            backgroundColor = StigmaPalette.CrimsonSoft,
            height = 28.dp,
            shape = StigmaShape.Chip,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun LoadoutActiveConsoleColumn(
    activeTab: LoadoutEditorTab,
    draft: LoadoutState,
    catalog: GearCatalog?,
    gameDir: String?,
    weaponSetIsSub: Boolean,
    selectedWeaponSlot: Int,
    outfitSetIsSub: Boolean,
    badgeSetIsSub: Boolean,
    hasCatalogSubBadges: Boolean,
    totalStats: EquipmentAggregateSnapshot?,
    submitting: Boolean,
    onToggleWeaponSet: (Boolean) -> Unit,
    onSelectWeaponSlot: (Int) -> Unit,
    onToggleOutfitSet: (Boolean) -> Unit,
    onToggleBadgeSet: (Boolean) -> Unit,
    onUpdateDraft: (LoadoutState, Int?) -> Unit,
    onInspectSlot: (EraGearDetailTarget, Boolean, () -> Unit) -> Unit,
    onOpenTotalStats: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // 上中段：当前分区已装配槽位卡（可滚动防极端矮屏截断）
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            LoadoutActiveSlotPanel(
                activeTab = activeTab,
                draft = draft,
                catalog = catalog,
                gameDir = gameDir,
                weaponSetIsSub = weaponSetIsSub,
                selectedWeaponSlot = selectedWeaponSlot,
                outfitSetIsSub = outfitSetIsSub,
                badgeSetIsSub = badgeSetIsSub,
                hasCatalogSubBadges = hasCatalogSubBadges,
                horizontalWeaponRow = false,
                onToggleWeaponSet = onToggleWeaponSet,
                onSelectWeaponSlot = onSelectWeaponSlot,
                onToggleOutfitSet = onToggleOutfitSet,
                onToggleBadgeSet = onToggleBadgeSet,
                onUpdateDraft = onUpdateDraft,
                onInspectSlot = onInspectSlot,
            )
        }

        // 下段：紧凑两行磨砂战备总加成摘要（点击展开完整明细）
        totalStats?.let { snap ->
            LoadoutCompactStatsCard(
                snapshot = snap,
                onOpenDetail = onOpenTotalStats,
            )
        }

        // 底部：主保存 CTA
        StigmaButton(
            label = if (submitting) "保存中…" else "✦ 保存配装",
            onClick = onSave,
            enabled = !submitting,
            style = StigmaButtonStyle.Gold,
            compact = true,
            shape = StigmaShape.Button,
            modifier = Modifier.fillMaxWidth().height(38.dp),
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun LoadoutActiveSlotPanel(
    activeTab: LoadoutEditorTab,
    draft: LoadoutState,
    catalog: GearCatalog?,
    gameDir: String?,
    weaponSetIsSub: Boolean,
    selectedWeaponSlot: Int,
    outfitSetIsSub: Boolean,
    badgeSetIsSub: Boolean,
    hasCatalogSubBadges: Boolean,
    horizontalWeaponRow: Boolean,
    onToggleWeaponSet: (Boolean) -> Unit,
    onSelectWeaponSlot: (Int) -> Unit,
    onToggleOutfitSet: (Boolean) -> Unit,
    onToggleBadgeSet: (Boolean) -> Unit,
    onUpdateDraft: (LoadoutState, Int?) -> Unit,
    onInspectSlot: (EraGearDetailTarget, Boolean, () -> Unit) -> Unit,
) {
    when (activeTab) {
        LoadoutEditorTab.WEAPON -> {
            val mainCount = draft.mainSet.weaponIds.count { !it.isNullOrBlank() }
            val subCount = draft.subSet.weaponIds.count { !it.isNullOrBlank() }
            SetSwitcherToolbar(
                editingSubSet = weaponSetIsSub,
                mainLabel = "主套 $mainCount/3",
                subLabel = "副套 $subCount/3",
                onToggleSet = onToggleWeaponSet,
                onClearCurrentSet = { onUpdateDraft(clearWeaponSet(draft, weaponSetIsSub), 0) },
            )
            val slots = if (weaponSetIsSub) draft.subSet.weaponIds else draft.mainSet.weaponIds
            val setPrefix = if (weaponSetIsSub) "副" else "主"
            val slotAccent = if (weaponSetIsSub) StigmaPalette.StarlightHighlight else StigmaPalette.Crimson
            if (horizontalWeaponRow) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (idx in 0 until WEAPON_SLOT_COUNT) {
                        val equippedId = slots.getOrNull(idx)
                        val def = GearCatalogLoader.resolveWeapon(catalog, equippedId)
                        val displayName = resolveSlotDisplayName(equippedId, def?.name, catalog != null)
                        SlotPillCard(
                            slotLabel = "$setPrefix·${idx + 1}",
                            equippedName = displayName,
                            category = GearSlotCategory.WEAPON,
                            equippedId = def?.id ?: equippedId,
                            equippedRarity = def?.rarity,
                            equippedWorld = def?.world,
                            gameDir = gameDir,
                            selected = idx == selectedWeaponSlot,
                            accent = slotAccent,
                            onClick = { onSelectWeaponSlot(idx) },
                            onLongClick = {
                                onInspectSlot(
                                    EraGearDetailTarget(
                                        itemId = def?.id ?: equippedId,
                                        category = GearSlotCategory.WEAPON,
                                        fallbackName = displayName,
                                        fallbackRarity = def?.rarity,
                                        isEquipped = equippedId != null,
                                        equippedLocationLabel = "${setPrefix}套·${idx + 1}号位",
                                        canToggleEquip = equippedId != null,
                                    ),
                                    weaponSetIsSub,
                                ) {
                                    if (equippedId != null) {
                                        onUpdateDraft(setWeaponAt(draft, weaponSetIsSub, idx, null), idx)
                                    }
                                }
                            },
                            onClear =
                                if (equippedId != null) {
                                    { onUpdateDraft(setWeaponAt(draft, weaponSetIsSub, idx, null), idx) }
                                } else {
                                    null
                                },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (idx in 0 until WEAPON_SLOT_COUNT) {
                        val equippedId = slots.getOrNull(idx)
                        val def = GearCatalogLoader.resolveWeapon(catalog, equippedId)
                        val displayName = resolveSlotDisplayName(equippedId, def?.name, catalog != null)
                        SlotPillCard(
                            slotLabel = "${setPrefix}套·${idx + 1}号位",
                            equippedName = displayName,
                            category = GearSlotCategory.WEAPON,
                            equippedId = def?.id ?: equippedId,
                            equippedRarity = def?.rarity,
                            equippedWorld = def?.world,
                            gameDir = gameDir,
                            selected = idx == selectedWeaponSlot,
                            accent = slotAccent,
                            onClick = { onSelectWeaponSlot(idx) },
                            onLongClick = {
                                onInspectSlot(
                                    EraGearDetailTarget(
                                        itemId = def?.id ?: equippedId,
                                        category = GearSlotCategory.WEAPON,
                                        fallbackName = displayName,
                                        fallbackRarity = def?.rarity,
                                        isEquipped = equippedId != null,
                                        equippedLocationLabel = "${setPrefix}套·${idx + 1}号位",
                                        canToggleEquip = equippedId != null,
                                    ),
                                    weaponSetIsSub,
                                ) {
                                    if (equippedId != null) {
                                        onUpdateDraft(setWeaponAt(draft, weaponSetIsSub, idx, null), idx)
                                    }
                                }
                            },
                            onClear =
                                if (equippedId != null) {
                                    { onUpdateDraft(setWeaponAt(draft, weaponSetIsSub, idx, null), idx) }
                                } else {
                                    null
                                },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        LoadoutEditorTab.OUTFIT -> {
            val mainDef = GearCatalogLoader.resolveOutfit(catalog, draft.mainSet.outfitId)
            val subDef = GearCatalogLoader.resolveOutfit(catalog, draft.subSet.outfitId)
            val mainName = resolveSlotDisplayName(draft.mainSet.outfitId, mainDef?.name, catalog != null)
            val subName = resolveSlotDisplayName(draft.subSet.outfitId, subDef?.name, catalog != null)
            SetSwitcherToolbar(
                editingSubSet = outfitSetIsSub,
                mainLabel = if (mainName != null) "主套 ✓" else "主套 空",
                subLabel = if (subName != null) "副套 ✓" else "副套 空",
                onToggleSet = onToggleOutfitSet,
                onClearCurrentSet = { onUpdateDraft(setOutfitForSet(draft, outfitSetIsSub, null), null) },
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SlotPillCard(
                    slotLabel = "主套服装",
                    equippedName = mainName,
                    category = GearSlotCategory.OUTFIT,
                    equippedId = mainDef?.id ?: draft.mainSet.outfitId,
                    equippedRarity = mainDef?.rarity,
                    equippedWorld = mainDef?.world,
                    gameDir = gameDir,
                    selected = !outfitSetIsSub,
                    accent = StigmaPalette.CyanGlow,
                    onClick = { onToggleOutfitSet(false) },
                    onLongClick = {
                        val id = mainDef?.id ?: draft.mainSet.outfitId
                        onInspectSlot(
                            EraGearDetailTarget(
                                itemId = id,
                                category = GearSlotCategory.OUTFIT,
                                fallbackName = mainName,
                                fallbackRarity = mainDef?.rarity,
                                isEquipped = id != null,
                                equippedLocationLabel = "主套服装",
                                canToggleEquip = id != null,
                            ),
                            false,
                        ) {
                            if (id != null) onUpdateDraft(setOutfitForSet(draft, false, null), null)
                        }
                    },
                    onClear = if (mainName != null) ({ onUpdateDraft(setOutfitForSet(draft, false, null), null) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                SlotPillCard(
                    slotLabel = "副套服装",
                    equippedName = subName,
                    category = GearSlotCategory.OUTFIT,
                    equippedId = subDef?.id ?: draft.subSet.outfitId,
                    equippedRarity = subDef?.rarity,
                    equippedWorld = subDef?.world,
                    gameDir = gameDir,
                    selected = outfitSetIsSub,
                    accent = StigmaPalette.StarlightHighlight,
                    onClick = { onToggleOutfitSet(true) },
                    onLongClick = {
                        val id = subDef?.id ?: draft.subSet.outfitId
                        onInspectSlot(
                            EraGearDetailTarget(
                                itemId = id,
                                category = GearSlotCategory.OUTFIT,
                                fallbackName = subName,
                                fallbackRarity = subDef?.rarity,
                                isEquipped = id != null,
                                equippedLocationLabel = "副套服装",
                                canToggleEquip = id != null,
                            ),
                            true,
                        ) {
                            if (id != null) onUpdateDraft(setOutfitForSet(draft, true, null), null)
                        }
                    },
                    onClear = if (subName != null) ({ onUpdateDraft(setOutfitForSet(draft, true, null), null) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        LoadoutEditorTab.BADGE -> {
            val (mainCount, subCount) = computeBadgeCounts(draft, catalog, hasCatalogSubBadges)
            val starDef = GearCatalogLoader.resolveBadge(catalog, draft.starSpiritId)
            val starName = resolveSlotDisplayName(draft.starSpiritId, starDef?.name, catalog != null)
            SetSwitcherToolbar(
                editingSubSet = badgeSetIsSub,
                mainLabel = "主套 $mainCount",
                subLabel = if (hasCatalogSubBadges) "副套 $subCount" else "主轴 $subCount",
                onToggleSet = onToggleBadgeSet,
                onClearCurrentSet = {
                    onUpdateDraft(clearBadgeSubset(draft, catalog, badgeSetIsSub, hasCatalogSubBadges), null)
                },
            )
            SlotPillCard(
                slotLabel = "星灵主轴 (STAR)",
                equippedName = starName,
                category = GearSlotCategory.STAR_SPIRIT,
                equippedId = starDef?.id ?: draft.starSpiritId,
                equippedRarity = starDef?.rarity,
                equippedWorld = starDef?.world,
                gameDir = gameDir,
                selected = starName != null,
                accent = StigmaPalette.StigmaGold,
                onClick = {},
                onLongClick = {
                    val sid = starDef?.id ?: draft.starSpiritId
                    onInspectSlot(
                        EraGearDetailTarget(
                            itemId = sid,
                            category = GearSlotCategory.STAR_SPIRIT,
                            fallbackName = starName,
                            fallbackRarity = starDef?.rarity,
                            isEquipped = sid != null,
                            equippedLocationLabel = "星灵主轴",
                            canToggleEquip = sid != null,
                        ),
                        badgeSetIsSub,
                    ) {
                        if (sid != null) onUpdateDraft(draft.copy(starSpiritId = null), null)
                    }
                },
                onClear = if (starName != null) ({ onUpdateDraft(draft.copy(starSpiritId = null), null) }) else null,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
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
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "共鸣池已激活", color = StigmaPalette.TextSecondary, fontSize = 10.5.sp)
                Text(
                    text = "${draft.activeBadgeIds.size} 枚",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        LoadoutEditorTab.FAMILIAR -> {
            val currentDef = GearCatalogLoader.resolveFamiliar(catalog, draft.familiarId)
            val currentName = resolveSlotDisplayName(draft.familiarId, currentDef?.name, catalog != null)
            SlotPillCard(
                slotLabel = "当前出战使魔",
                equippedName = currentName,
                category = GearSlotCategory.FAMILIAR,
                equippedId = currentDef?.id ?: draft.familiarId,
                equippedRarity = currentDef?.rarity,
                equippedWorld = currentDef?.world,
                gameDir = gameDir,
                selected = currentName != null,
                accent = StigmaPalette.StarlightHighlight,
                onClick = {},
                onLongClick = {
                    val fid = currentDef?.id ?: draft.familiarId
                    onInspectSlot(
                        EraGearDetailTarget(
                            itemId = fid,
                            category = GearSlotCategory.FAMILIAR,
                            fallbackName = currentName,
                            fallbackRarity = currentDef?.rarity,
                            isEquipped = fid != null,
                            equippedLocationLabel = "出战使魔位",
                            canToggleEquip = fid != null,
                        ),
                        false,
                    ) {
                        if (fid != null) onUpdateDraft(draft.copy(familiarId = null), null)
                    }
                },
                onClear = if (currentName != null) ({ onUpdateDraft(draft.copy(familiarId = null), null) }) else null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 精简两行磨砂战备总加成卡（替代顶部厚重大横幅，点击展开完整总加成明细）。 */
@Composable
private fun LoadoutCompactStatsCard(
    snapshot: EquipmentAggregateSnapshot,
    onOpenDetail: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hitStr = if (snapshot.previewSingleHit.isPositive) snapshot.previewSingleHit.formatCn(1) else "—"
    val mulStr = "×${snapshot.totalCombinedMultiplier.formatCn(1)}"
    val atkVal = if (snapshot.totalPatk >= snapshot.totalMatk) snapshot.totalPatk else snapshot.totalMatk

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush = StigmaBrushes.GoldBorder,
                    borderWidth = 0.7.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                    showSpecularSheen = false,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onOpenDetail)
                .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "✦ 单发 $hitStr",
                color = StigmaPalette.StigmaGoldBright,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "明细 ›",
                color = StigmaPalette.CyanGlow,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "HP ${snapshot.totalMaxHp}",
                color = StigmaPalette.Emerald,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = "攻 ${atkVal.formatCn(1)}",
                color = StigmaPalette.Crimson,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = "乘区 $mulStr",
                color = StigmaPalette.StarlightHighlight,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

/** 失效装备轻告警条。 */
@Composable
private fun InvalidGearWarningBanner(
    invalidCount: Int,
    submitting: Boolean,
    onPurgeAll: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaFrostedGlass(
                    shape = StigmaShape.Chip,
                    backgroundBrush = Brush.horizontalGradient(listOf(StigmaPalette.CrimsonSoft, Color(0x9E1C0D1B))),
                    borderBrush = Brush.horizontalGradient(listOf(StigmaPalette.CrimsonBorder, Color(0x28FFFFFF))),
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.Crimson,
                    showSpecularSheen = false,
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "⚠ 发现 $invalidCount 件未收录失效装备",
            color = StigmaPalette.TextPrimary,
            style = EraStigmaTypography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        StigmaActionChip(
            label = "一键清理",
            onClick = onPurgeAll,
            enabled = !submitting,
            accent = StigmaPalette.Crimson,
            backgroundColor = Color(0x99120A16),
            height = 22.dp,
            shape = StigmaShape.Pill,
        )
    }
}

@Composable
private fun SetSwitcherToolbar(
    editingSubSet: Boolean,
    mainLabel: String,
    subLabel: String,
    onToggleSet: (Boolean) -> Unit,
    onClearCurrentSet: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        StigmaActionChip(
            label = mainLabel,
            onClick = { onToggleSet(false) },
            accent = if (!editingSubSet) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
            backgroundColor = if (!editingSubSet) StigmaPalette.StigmaGoldSoft else Color(0x52161529),
            height = 26.dp,
            shape = StigmaShape.Chip,
            modifier = Modifier.weight(1f),
        )
        StigmaActionChip(
            label = subLabel,
            onClick = { onToggleSet(true) },
            accent = if (editingSubSet) StigmaPalette.StarlightHighlight else StigmaPalette.TextSecondary,
            backgroundColor = if (editingSubSet) StigmaPalette.HonkaiVioletSoft else Color(0x52161529),
            height = 26.dp,
            shape = StigmaShape.Chip,
            modifier = Modifier.weight(1f),
        )
        StigmaActionChip(
            label = "清空",
            onClick = onClearCurrentSet,
            accent = StigmaPalette.TextSecondary,
            backgroundColor = Color(0x52161529),
            height = 26.dp,
            shape = StigmaShape.Chip,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
@Suppress("LongParameterList")
private fun SlotPillCard(
    slotLabel: String,
    equippedName: String?,
    category: GearSlotCategory,
    equippedId: String?,
    equippedRarity: String?,
    equippedWorld: String?,
    gameDir: String?,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onClear: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (selected) {
            Brush.horizontalGradient(listOf(accent.copy(alpha = 0.22f), Color(0x9E16152B)))
        } else {
            StigmaBrushes.InsetPanel
        }
    val borderBrush =
        when {
            selected -> Brush.linearGradient(listOf(accent.copy(alpha = 0.85f), accent.copy(alpha = 0.30f)))
            equippedName != null -> Brush.linearGradient(listOf(accent.copy(alpha = 0.42f), Color(0x1CFFFFFF)))
            else -> StigmaBrushes.HairlineBorder
        }
    Row(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (selected) 0.95.dp else 0.65.dp,
                    accentRim = accent,
                    showSpecularSheen = selected,
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        EraGearIcon(
            category = category,
            rarity = equippedRarity,
            gameDir = gameDir,
            itemId = equippedId,
            world = equippedWorld,
            size = LoadoutSlotIconSize,
            dimmed = equippedId == null,
            contentDescription = equippedName ?: slotLabel,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = slotLabel,
                color = if (selected) accent else StigmaPalette.TextTertiary,
                fontSize = 9.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
            Text(
                text = equippedName ?: "未装备",
                color = if (equippedName != null) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
                style = EraStigmaTypography.labelMedium,
                fontWeight = if (equippedName != null) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onClear != null) {
            Box(
                modifier =
                    Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(StigmaPalette.CrimsonSoft)
                        .clickable(onClick = onClear),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "✕", color = StigmaPalette.Crimson, fontSize = 9.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun LoadoutOwnedGrid(
    items: List<LoadoutDisplayItem>,
    gameDir: String?,
    emptyHint: String,
    isLandscape: Boolean,
    onToggleItem: (String) -> Unit,
    onLongClickItem: (LoadoutDisplayItem) -> Unit,
    onRemoveInvalid: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = emptyHint,
                color = StigmaPalette.TextTertiary,
                style = EraStigmaTypography.bodyMedium,
            )
        }
        return
    }
    val columns = if (isLandscape) LANDSCAPE_GRID_COLS else PORTRAIT_GRID_COLS
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
        contentPadding = PaddingValues(top = 1.dp, bottom = 6.dp),
    ) {
        items(items, key = { it.id }) { item ->
            LoadoutSelectableRow(
                item = item,
                gameDir = gameDir,
                onClick = {
                    if (!item.isUnknown || item.selectedInCurrent) {
                        onToggleItem(item.id)
                    }
                },
                onLongClick = { onLongClickItem(item) },
                onRemoveInvalid = if (item.isUnknown) ({ onRemoveInvalid(item.id) }) else null,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LoadoutSelectableRow(
    item: LoadoutDisplayItem,
    gameDir: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRemoveInvalid: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        when {
            item.isUnknown -> Brush.horizontalGradient(listOf(StigmaPalette.CrimsonSoft, Color(0x9E190C18)))
            item.selectedInCurrent ->
                Brush.horizontalGradient(listOf(item.accent.copy(alpha = 0.20f), Color(0x9E151428)))
            else -> StigmaBrushes.FrostedFloat
        }
    val borderBrush =
        when {
            item.isUnknown -> Brush.linearGradient(listOf(StigmaPalette.Crimson, StigmaPalette.Crimson.copy(alpha = 0.3f)))
            item.selectedInCurrent -> Brush.linearGradient(listOf(item.accent.copy(alpha = 0.80f), Color(0x24FFFFFF)))
            else -> StigmaBrushes.HairlineBorder
        }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (item.selectedInCurrent || item.isUnknown) 0.9.dp else 0.65.dp,
                    accentRim = item.accent,
                    showSpecularSheen = item.selectedInCurrent,
                )
                .combinedClickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LoadoutCheckIndicator(checked = item.selectedInCurrent, accent = item.accent)
            EraGearIcon(
                category = item.category,
                rarity = item.rarity,
                gameDir = gameDir,
                itemId = if (item.isUnknown) null else item.iconItemId,
                world = item.world,
                size = LoadoutListIconSize,
                dimmed = item.isUnknown,
                contentDescription = item.title,
            )
            LoadoutItemTextColumn(
                item = item,
                modifier = Modifier.weight(1f),
            )
            if (onRemoveInvalid != null) {
                StigmaActionChip(
                    label = "移除",
                    onClick = onRemoveInvalid,
                    accent = StigmaPalette.Crimson,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                    height = 22.dp,
                    shape = StigmaShape.Pill,
                )
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item.statusTags.forEach { tag ->
                        StigmaBadge(
                            label = tag,
                            accent = item.accent,
                            backgroundColor = Color(0x880C0B1A),
                        )
                    }
                    Text(
                        text = "›",
                        color = StigmaPalette.StigmaGold.copy(alpha = 0.78f),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .clickable(onClick = onLongClick)
                                .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadoutItemTextColumn(
    item: LoadoutDisplayItem,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = item.title,
                color = if (item.isUnknown) StigmaPalette.Crimson else StigmaPalette.TextPrimary,
                style = EraStigmaTypography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            item.rarity?.let { r ->
                Text(
                    text = r,
                    color = rarityVisualFor(r).primary,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
        if (item.subtitle.isNotEmpty()) {
            Text(
                text = item.subtitle,
                color = StigmaPalette.TextSecondary.copy(alpha = 0.88f),
                fontSize = 10.sp,
                lineHeight = 13.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LoadoutCheckIndicator(
    checked: Boolean,
    accent: Color,
) {
    Box(
        modifier =
            Modifier
                .size(CheckBoxSize)
                .clip(CircleShape)
                .background(if (checked) accent else Color(0x400A0916))
                .border(0.9.dp, if (checked) accent else Color(0x4DFFFFFF), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Text(
                text = "✓",
                color = StigmaPalette.TextOnGold,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

private fun normalizeIdList(raw: List<String>): List<String> =
    raw.map { GearCatalogLoader.normalizeGearId(it) }.filter { it.isNotEmpty() }.distinct()

private fun normalizeNullableGearId(raw: String?): String? = GearCatalogLoader.normalizeGearId(raw).ifEmpty { null }

private fun normalizeLoadoutSlots(raw: LoadoutState): LoadoutState {
    val mWeps =
        (raw.mainSet.weaponIds.map { normalizeNullableGearId(it) } + List(WEAPON_SLOT_COUNT) { null })
            .take(WEAPON_SLOT_COUNT)
    val sWeps =
        (raw.subSet.weaponIds.map { normalizeNullableGearId(it) } + List(WEAPON_SLOT_COUNT) { null })
            .take(WEAPON_SLOT_COUNT)
    return raw.copy(
        mainSet = raw.mainSet.copy(outfitId = normalizeNullableGearId(raw.mainSet.outfitId), weaponIds = mWeps),
        subSet = raw.subSet.copy(outfitId = normalizeNullableGearId(raw.subSet.outfitId), weaponIds = sWeps),
        familiarId = normalizeNullableGearId(raw.familiarId),
        starSpiritId = normalizeNullableGearId(raw.starSpiritId),
        activeBadgeIds = normalizeIdList(raw.activeBadgeIds),
    )
}

private fun resolveSlotDisplayName(
    equippedId: String?,
    resolvedName: String?,
    catalogLoaded: Boolean,
): String? =
    when {
        equippedId.isNullOrBlank() -> null
        resolvedName != null -> resolvedName
        catalogLoaded -> UNKNOWN_GEAR_TITLE
        else -> LOADING_GEAR_TITLE
    }

@Suppress("LongParameterList")
private fun logUnresolvedGearDiagnostics(
    catalog: GearCatalog,
    ownedWeapons: List<String>,
    ownedOutfits: List<String>,
    ownedBadges: List<String>,
    ownedFamiliars: List<String>,
    loadout: LoadoutState,
) {
    ownedWeapons.filter { GearCatalogLoader.resolveWeapon(catalog, it) == null }.forEach { id ->
        Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=weapon, source=owned")
    }
    ownedOutfits.filter { GearCatalogLoader.resolveOutfit(catalog, it) == null }.forEach { id ->
        Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=outfit, source=owned")
    }
    ownedBadges.filter { GearCatalogLoader.resolveBadge(catalog, it) == null }.forEach { id ->
        Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=badge, source=owned")
    }
    ownedFamiliars.filter { GearCatalogLoader.resolveFamiliar(catalog, it) == null }.forEach { id ->
        Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=familiar, source=owned")
    }
    (loadout.mainSet.weaponIds + loadout.subSet.weaponIds)
        .filterNotNull()
        .distinct()
        .filter { GearCatalogLoader.resolveWeapon(catalog, it) == null }
        .forEach { id -> Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=weapon, source=equip") }
    listOfNotNull(loadout.mainSet.outfitId, loadout.subSet.outfitId)
        .distinct()
        .filter { GearCatalogLoader.resolveOutfit(catalog, it) == null }
        .forEach { id -> Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=outfit, source=equip") }
    (listOfNotNull(loadout.starSpiritId) + loadout.activeBadgeIds)
        .distinct()
        .filter { GearCatalogLoader.resolveBadge(catalog, it) == null }
        .forEach { id -> Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=badge, source=equip") }
    loadout.familiarId
        ?.takeIf { GearCatalogLoader.resolveFamiliar(catalog, it) == null }
        ?.let { id -> Log.w(LOADOUT_LOG_TAG, "未收录装备 ID: id=$id, category=familiar, source=equip") }
}

@Suppress("LongParameterList")
private fun collectInvalidGearSummary(
    catalog: GearCatalog?,
    ownedWeapons: List<String>,
    ownedOutfits: List<String>,
    ownedBadges: List<String>,
    ownedFamiliars: List<String>,
    draft: LoadoutState,
): InvalidGearSummary {
    if (catalog == null) return InvalidGearSummary(LoadoutRemovedOwned(), 0)
    val invalidWep = ownedWeapons.filter { GearCatalogLoader.resolveWeapon(catalog, it) == null }
    val invalidOut = ownedOutfits.filter { GearCatalogLoader.resolveOutfit(catalog, it) == null }
    val invalidBdg = ownedBadges.filter { GearCatalogLoader.resolveBadge(catalog, it) == null }
    val invalidFam = ownedFamiliars.filter { GearCatalogLoader.resolveFamiliar(catalog, it) == null }
    val invalidOwnedAll = (invalidWep + invalidOut + invalidBdg + invalidFam).toSet()
    val extraEquipInvalid =
        buildSet {
            (draft.mainSet.weaponIds + draft.subSet.weaponIds).filterNotNull().forEach { id ->
                if (GearCatalogLoader.resolveWeapon(catalog, id) == null && id !in invalidOwnedAll) add("w:$id")
            }
            listOfNotNull(draft.mainSet.outfitId, draft.subSet.outfitId).forEach { id ->
                if (GearCatalogLoader.resolveOutfit(catalog, id) == null && id !in invalidOwnedAll) add("o:$id")
            }
            (listOfNotNull(draft.starSpiritId) + draft.activeBadgeIds).forEach { id ->
                if (GearCatalogLoader.resolveBadge(catalog, id) == null && id !in invalidOwnedAll) add("b:$id")
            }
            draft.familiarId?.let { id ->
                if (GearCatalogLoader.resolveFamiliar(catalog, id) == null && id !in invalidOwnedAll) add("f:$id")
            }
        }
    return InvalidGearSummary(
        removedOwned =
            LoadoutRemovedOwned(
                weapons = invalidWep,
                outfits = invalidOut,
                badges = invalidBdg,
                familiars = invalidFam,
            ),
        invalidEquipCount = extraEquipInvalid.size,
    )
}

private fun stripGearIdFromLoadout(
    draft: LoadoutState,
    category: GearSlotCategory,
    targetId: String,
): LoadoutState =
    when (category) {
        GearSlotCategory.WEAPON ->
            draft.copy(
                mainSet = draft.mainSet.copy(weaponIds = draft.mainSet.weaponIds.map { if (it == targetId) null else it }),
                subSet = draft.subSet.copy(weaponIds = draft.subSet.weaponIds.map { if (it == targetId) null else it }),
            )
        GearSlotCategory.OUTFIT ->
            draft.copy(
                mainSet = draft.mainSet.copy(outfitId = draft.mainSet.outfitId.takeUnless { it == targetId }),
                subSet = draft.subSet.copy(outfitId = draft.subSet.outfitId.takeUnless { it == targetId }),
            )
        GearSlotCategory.BADGE, GearSlotCategory.STAR_SPIRIT ->
            draft.copy(
                starSpiritId = draft.starSpiritId.takeUnless { it == targetId },
                activeBadgeIds = draft.activeBadgeIds.filterNot { it == targetId },
            )
        GearSlotCategory.FAMILIAR ->
            draft.copy(familiarId = draft.familiarId.takeUnless { it == targetId })
    }

private fun stripInvalidGearFromLoadout(
    draft: LoadoutState,
    catalog: GearCatalog,
): LoadoutState =
    draft.copy(
        mainSet =
            draft.mainSet.copy(
                outfitId = draft.mainSet.outfitId?.takeIf { GearCatalogLoader.resolveOutfit(catalog, it) != null },
                weaponIds = draft.mainSet.weaponIds.map { id -> id?.takeIf { GearCatalogLoader.resolveWeapon(catalog, it) != null } },
            ),
        subSet =
            draft.subSet.copy(
                outfitId = draft.subSet.outfitId?.takeIf { GearCatalogLoader.resolveOutfit(catalog, it) != null },
                weaponIds = draft.subSet.weaponIds.map { id -> id?.takeIf { GearCatalogLoader.resolveWeapon(catalog, it) != null } },
            ),
        familiarId = draft.familiarId?.takeIf { GearCatalogLoader.resolveFamiliar(catalog, it) != null },
        starSpiritId = draft.starSpiritId?.takeIf { GearCatalogLoader.resolveBadge(catalog, it) != null },
        activeBadgeIds = draft.activeBadgeIds.filter { GearCatalogLoader.resolveBadge(catalog, it) != null },
    )

private fun emptyWeaponList(): List<String?> = List(WEAPON_SLOT_COUNT) { null }

private fun emptyLoadoutFrom(current: LoadoutState): LoadoutState =
    current.copy(
        mainSet = GearSetSlots(outfitId = null, weaponIds = emptyWeaponList()),
        subSet = GearSetSlots(outfitId = null, weaponIds = emptyWeaponList()),
        familiarId = null,
        starSpiritId = null,
        activeBadgeIds = emptyList(),
    )

private fun firstEmptyWeaponSlot(
    draft: LoadoutState,
    isSubSet: Boolean,
): Int {
    val slots = if (isSubSet) draft.subSet.weaponIds else draft.mainSet.weaponIds
    val idx = slots.indexOfFirst { it.isNullOrBlank() }
    return if (idx >= 0) idx else 0
}

private fun clearWeaponSet(
    draft: LoadoutState,
    isSubSet: Boolean,
): LoadoutState =
    if (isSubSet) {
        draft.copy(subSet = draft.subSet.copy(weaponIds = emptyWeaponList()))
    } else {
        draft.copy(mainSet = draft.mainSet.copy(weaponIds = emptyWeaponList()))
    }

private fun setWeaponAt(
    draft: LoadoutState,
    isSubSet: Boolean,
    slotIdx: Int,
    weaponId: String?,
): LoadoutState {
    val safeIdx = slotIdx.coerceIn(0, WEAPON_SLOT_COUNT - 1)
    val curSet = if (isSubSet) draft.subSet else draft.mainSet
    val updated = curSet.weaponIds.toMutableList()
    while (updated.size < WEAPON_SLOT_COUNT) updated += null
    updated[safeIdx] = weaponId
    val nextSet = curSet.copy(weaponIds = updated.take(WEAPON_SLOT_COUNT))
    return if (isSubSet) draft.copy(subSet = nextSet) else draft.copy(mainSet = nextSet)
}

private fun toggleWeaponSelection(
    draft: LoadoutState,
    isSubSet: Boolean,
    selectedSlotIdx: Int,
    weaponId: String,
): Pair<LoadoutState, Int> {
    val slots = if (isSubSet) draft.subSet.weaponIds else draft.mainSet.weaponIds
    val existingIdx = slots.indexOf(weaponId)
    if (existingIdx >= 0) {
        return setWeaponAt(draft, isSubSet, existingIdx, null) to existingIdx
    }
    val safeSelected = selectedSlotIdx.coerceIn(0, WEAPON_SLOT_COUNT - 1)
    val targetSlot =
        when {
            slots.getOrNull(safeSelected).isNullOrBlank() -> safeSelected
            else -> slots.indexOfFirst { it.isNullOrBlank() }.takeIf { it >= 0 } ?: safeSelected
        }
    val nextDraft = setWeaponAt(draft, isSubSet, targetSlot, weaponId)
    val nextEmpty = firstEmptyWeaponSlot(nextDraft, isSubSet)
    return nextDraft to nextEmpty
}

private fun setOutfitForSet(
    draft: LoadoutState,
    isSubSet: Boolean,
    outfitId: String?,
): LoadoutState =
    if (isSubSet) {
        draft.copy(subSet = draft.subSet.copy(outfitId = outfitId))
    } else {
        draft.copy(mainSet = draft.mainSet.copy(outfitId = outfitId))
    }

private fun computeBadgeCounts(
    draft: LoadoutState,
    catalog: GearCatalog?,
    hasCatalogSubBadges: Boolean,
): Pair<Int, Int> {
    if (!hasCatalogSubBadges) {
        val starCount = if (draft.starSpiritId.isNullOrBlank()) 0 else 1
        return draft.activeBadgeIds.size to starCount
    }
    val subCount = draft.activeBadgeIds.count { GearCatalogLoader.resolveBadge(catalog, it)?.worksInSubSet == true }
    return (draft.activeBadgeIds.size - subCount) to subCount
}

private fun clearBadgeSubset(
    draft: LoadoutState,
    catalog: GearCatalog?,
    editingSubSet: Boolean,
    hasCatalogSubBadges: Boolean,
): LoadoutState {
    if (!hasCatalogSubBadges) {
        return if (editingSubSet) {
            draft.copy(starSpiritId = null)
        } else {
            draft.copy(activeBadgeIds = emptyList())
        }
    }
    val remaining =
        draft.activeBadgeIds.filter { id ->
            val isSub = GearCatalogLoader.resolveBadge(catalog, id)?.worksInSubSet == true
            isSub != editingSubSet
        }
    return if (editingSubSet) {
        draft.copy(activeBadgeIds = remaining)
    } else {
        draft.copy(starSpiritId = null, activeBadgeIds = remaining)
    }
}

private fun toggleBadgeSelection(
    draft: LoadoutState,
    catalog: GearCatalog?,
    editingSubSet: Boolean,
    hasCatalogSubBadges: Boolean,
    badgeId: String,
): LoadoutState {
    val def = GearCatalogLoader.resolveBadge(catalog, badgeId)
    val isStarMode = (def?.isStarSpirit == true) || (!hasCatalogSubBadges && editingSubSet)
    if (isStarMode) {
        val nextStar = if (draft.starSpiritId == badgeId) null else badgeId
        val cleanedPool = draft.activeBadgeIds.filterNot { it == badgeId }
        return draft.copy(starSpiritId = nextStar, activeBadgeIds = cleanedPool)
    }
    val nextPool =
        if (badgeId in draft.activeBadgeIds) {
            draft.activeBadgeIds.filterNot { it == badgeId }
        } else {
            draft.activeBadgeIds + badgeId
        }
    return draft.copy(activeBadgeIds = nextPool)
}

private fun buildWeaponDisplayItems(
    ownedIds: List<String>,
    draft: LoadoutState,
    catalog: GearCatalog?,
    editingSubSet: Boolean,
): List<LoadoutDisplayItem> =
    ownedIds.distinct().map { id ->
        val def = GearCatalogLoader.resolveWeapon(catalog, id)
        val isUnknown = catalog != null && def == null
        val mainIdx = draft.mainSet.weaponIds.indexOf(id)
        val subIdx = draft.subSet.weaponIds.indexOf(id)
        val tags =
            buildList {
                if (mainIdx >= 0) add("主·${mainIdx + 1}")
                if (subIdx >= 0) add("副·${subIdx + 1}")
            }
        val subtitle =
            when {
                def != null -> {
                    val slotIds = if (editingSubSet) draft.subSet.weaponIds else draft.mainSet.weaponIds
                    val activeSlot = if (editingSubSet) subIdx else mainIdx
                    val yogSnap =
                        catalog?.let { cat ->
                            SelfConvergenceEngine.resolveYogConvergenceSnapshot(def, slotIds, activeSlot, cat)
                        }
                    if (yogSnap != null && yogSnap.allSourceWeaponNames.isNotEmpty()) {
                        val elems = yogSnap.convergedElements.joinToString("/") { it.cnName }
                        "继承 $elems · 攻${yogSnap.resolvedWeapon.baseAtk.formatCn(1)} · ${yogSnap.effectiveHitCount}球 · ${def.desc}"
                    } else {
                        listOf(def.weaponClass.cnName, def.element.cnName, def.desc)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                    }
                }
                isUnknown -> UNKNOWN_GEAR_SUBTITLE
                else -> LOADING_GEAR_TITLE
            }
        LoadoutDisplayItem(
            id = id,
            iconItemId = def?.id ?: id,
            title = def?.name ?: if (isUnknown) UNKNOWN_GEAR_TITLE else LOADING_GEAR_TITLE,
            subtitle = subtitle,
            rarity = def?.rarity,
            category = GearSlotCategory.WEAPON,
            world = def?.world,
            accent =
                when {
                    isUnknown -> StigmaPalette.Crimson
                    editingSubSet -> StigmaPalette.StarlightHighlight
                    else -> StigmaPalette.Crimson
                },
            statusTags = tags,
            selectedInCurrent = if (editingSubSet) subIdx >= 0 else mainIdx >= 0,
            isUnknown = isUnknown,
        )
    }

private fun buildOutfitDisplayItems(
    ownedIds: List<String>,
    draft: LoadoutState,
    catalog: GearCatalog?,
    editingSubSet: Boolean,
): List<LoadoutDisplayItem> =
    ownedIds.distinct().map { id ->
        val def = GearCatalogLoader.resolveOutfit(catalog, id)
        val isUnknown = catalog != null && def == null
        val inMain = draft.mainSet.outfitId == id
        val inSub = draft.subSet.outfitId == id
        val tags =
            buildList {
                if (inMain) add("主套")
                if (inSub) add("副套")
            }
        val subtitle =
            when {
                def != null -> {
                    val defSummary = EquipmentStatAggregator.outfitPreviewDefenseSummary(def)
                    val stats = "HP ${def.maxHp} · $defSummary"
                    if (def.desc.isNotBlank()) "$stats · ${def.desc}" else stats
                }
                isUnknown -> UNKNOWN_GEAR_SUBTITLE
                else -> LOADING_GEAR_TITLE
            }
        LoadoutDisplayItem(
            id = id,
            iconItemId = def?.id ?: id,
            title = def?.name ?: if (isUnknown) UNKNOWN_GEAR_TITLE else LOADING_GEAR_TITLE,
            subtitle = subtitle,
            rarity = def?.rarity,
            category = GearSlotCategory.OUTFIT,
            world = def?.world,
            accent =
                when {
                    isUnknown -> StigmaPalette.Crimson
                    editingSubSet -> StigmaPalette.StarlightHighlight
                    else -> StigmaPalette.CyanGlow
                },
            statusTags = tags,
            selectedInCurrent = if (editingSubSet) inSub else inMain,
            isUnknown = isUnknown,
        )
    }

private fun buildBadgeDisplayItems(
    ownedIds: List<String>,
    draft: LoadoutState,
    catalog: GearCatalog?,
    editingSubSet: Boolean,
    hasCatalogSubBadges: Boolean,
): List<LoadoutDisplayItem> {
    val filtered =
        if (hasCatalogSubBadges) {
            ownedIds.filter { id ->
                val def = GearCatalogLoader.resolveBadge(catalog, id)
                if (def == null) !editingSubSet else def.worksInSubSet == editingSubSet
            }
        } else {
            ownedIds
        }
    return filtered.map { id ->
        val def = GearCatalogLoader.resolveBadge(catalog, id)
        val isUnknown = catalog != null && def == null
        val isStar = draft.starSpiritId == id
        val inPool = id in draft.activeBadgeIds
        val tags =
            buildList {
                if (isStar) add("主轴")
                if (inPool) add(if (def?.worksInSubSet == true) "副套" else "共鸣")
            }
        val subtitle =
            when {
                def != null -> listOf(def.category, def.desc).filter { it.isNotBlank() }.joinToString(" · ")
                isUnknown -> UNKNOWN_GEAR_SUBTITLE
                else -> LOADING_GEAR_TITLE
            }
        val selectedNow =
            when {
                def?.isStarSpirit == true -> isStar
                !hasCatalogSubBadges && editingSubSet -> isStar
                else -> inPool
            }
        val badgeCat =
            if (isStar || def?.isStarSpirit == true) {
                GearSlotCategory.STAR_SPIRIT
            } else {
                GearSlotCategory.BADGE
            }
        LoadoutDisplayItem(
            id = id,
            iconItemId = def?.id ?: id,
            title = def?.name ?: if (isUnknown) UNKNOWN_GEAR_TITLE else LOADING_GEAR_TITLE,
            subtitle = subtitle,
            rarity = def?.rarity,
            category = badgeCat,
            world = def?.world,
            accent =
                when {
                    isUnknown -> StigmaPalette.Crimson
                    isStar || def?.isStarSpirit == true -> StigmaPalette.StigmaGold
                    else -> StigmaPalette.Emerald
                },
            statusTags = tags,
            selectedInCurrent = selectedNow,
            isUnknown = isUnknown,
        )
    }
}

private fun buildFamiliarDisplayItems(
    ownedIds: List<String>,
    draft: LoadoutState,
    catalog: GearCatalog?,
): List<LoadoutDisplayItem> =
    ownedIds.distinct().map { id ->
        val def = GearCatalogLoader.resolveFamiliar(catalog, id)
        val isUnknown = catalog != null && def == null
        val equipped = draft.familiarId == id
        val subtitle =
            when {
                def != null -> listOf("${def.element.cnName}系", def.desc).filter { it.isNotBlank() }.joinToString(" · ")
                isUnknown -> UNKNOWN_GEAR_SUBTITLE
                else -> LOADING_GEAR_TITLE
            }
        LoadoutDisplayItem(
            id = id,
            iconItemId = def?.id ?: id,
            title = def?.name ?: if (isUnknown) UNKNOWN_GEAR_TITLE else LOADING_GEAR_TITLE,
            subtitle = subtitle,
            rarity = def?.rarity,
            category = GearSlotCategory.FAMILIAR,
            world = def?.world,
            accent = if (isUnknown) StigmaPalette.Crimson else StigmaPalette.StarlightHighlight,
            statusTags = if (equipped) listOf("出战") else emptyList(),
            selectedInCurrent = equipped,
            isUnknown = isUnknown,
        )
    }

private fun tabCountNumber(
    tab: LoadoutEditorTab,
    draft: LoadoutState,
): Int =
    when (tab) {
        LoadoutEditorTab.WEAPON ->
            draft.mainSet.weaponIds.count { !it.isNullOrBlank() } +
                draft.subSet.weaponIds.count { !it.isNullOrBlank() }
        LoadoutEditorTab.OUTFIT -> listOfNotNull(draft.mainSet.outfitId, draft.subSet.outfitId).size
        LoadoutEditorTab.BADGE -> draft.activeBadgeIds.size + if (!draft.starSpiritId.isNullOrBlank()) 1 else 0
        LoadoutEditorTab.FAMILIAR -> if (draft.familiarId != null) 1 else 0
    }

private fun tabAccent(tab: LoadoutEditorTab): Color =
    when (tab) {
        LoadoutEditorTab.WEAPON -> StigmaPalette.Crimson
        LoadoutEditorTab.OUTFIT -> StigmaPalette.CyanGlow
        LoadoutEditorTab.BADGE -> StigmaPalette.StigmaGold
        LoadoutEditorTab.FAMILIAR -> StigmaPalette.StarlightHighlight
    }
