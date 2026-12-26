@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.bridge.LoadoutSnapshotMeta
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.duel.EraOcgRichMenuBody
import com.mistbell.tavern.v3.feature.era.duel.parseOcgRichMenu
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraAchievementMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraBuildOverviewMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraCharaCatalogCache
import com.mistbell.tavern.v3.feature.era.ui.EraDummySelectBody
import com.mistbell.tavern.v3.feature.era.ui.EraGrowthMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraProfileMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraShopGridBody
import com.mistbell.tavern.v3.feature.era.ui.EraSortieMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraStarRailMenuBody
import com.mistbell.tavern.v3.feature.era.ui.EraWhereMenuBody
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaAtmosphericBackdrop
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaCard
import com.mistbell.tavern.v3.feature.era.ui.StigmaCompactBackButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaDivider
import com.mistbell.tavern.v3.feature.era.ui.StigmaFloatingToast
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.isSectionHeaderLabel
import com.mistbell.tavern.v3.feature.era.ui.parseEraAchievementMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraBuildOverviewMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraDummyMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraGrowthMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraProfileMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraShopMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraSortieMenu
import com.mistbell.tavern.v3.feature.era.ui.parseEraWhereMenu
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed

@Composable
@Suppress("UnusedParameter")
internal fun EraAdaptiveMenuSheet(
    title: String,
    richContextLines: List<TurnDisplayLine>,
    rawTailLines: List<TurnDisplayLine>,
    stateRevision: Long = 0L,
    inputHint: String?,
    generation: Long,
    gameDir: String?,
    items: List<TurnButtonItem>,
    scriptTreeGroups: List<EraScriptTreeGroup> = emptyList(),
    navItems: List<TurnButtonItem>,
    isLandscape: Boolean,
    onPickItem: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    onMinimize: () -> Unit,
    overrideLoadout: LoadoutState? = null,
    allLines: List<TurnDisplayLine> = rawTailLines,
    onBatchPickItem: ((TurnButtonItem, Int, String) -> Unit)? = null,
    onCancelShopBatch: (() -> Unit)? = null,
) {
    val hasScriptTree = scriptTreeGroups.isNotEmpty()
    val isTitlePrompt = title.contains("游戏标题")
    val gearCatalog by
        produceState<GearCatalog?>(initialValue = null, gameDir) {
            value = withContext(Dispatchers.IO) { EraCharaCatalogCache.getOrLoad(gameDir) }
        }
    val (passiveLoadout, passiveMeta) =
        remember(allLines, rawTailLines) {
            CombatProtocolParser.parseLatestLoadoutSnapshotAndMeta(allLines)
        }
    val effectiveLoadout = overrideLoadout ?: passiveLoadout
    val effectiveLoadoutMeta: LoadoutSnapshotMeta = passiveMeta

    val ocgRichMenu =
        remember(title, items, navItems, richContextLines, rawTailLines, hasScriptTree, isTitlePrompt) {
            if (hasScriptTree || isTitlePrompt) {
                null
            } else {
                parseOcgRichMenu(
                    title = title,
                    items = items,
                    navItems = navItems,
                    richContextLines = richContextLines,
                    rawTailLines = rawTailLines,
                )
            }
        }
    val buildOverviewMenu =
        remember(title, items, richContextLines, hasScriptTree, ocgRichMenu, gearCatalog) {
            if (hasScriptTree || ocgRichMenu != null) {
                null
            } else {
                parseEraBuildOverviewMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                    catalog = gearCatalog,
                )
            }
        }
    val hasPriorToAchievement = hasScriptTree || ocgRichMenu != null || buildOverviewMenu != null
    val achievementMenu =
        remember(title, items, richContextLines, hasPriorToAchievement) {
            if (hasPriorToAchievement) {
                null
            } else {
                parseEraAchievementMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                )
            }
        }
    val hasPriorToGrowth = hasPriorToAchievement || achievementMenu != null
    val growthMenu =
        remember(title, items, richContextLines, hasPriorToGrowth) {
            if (hasPriorToGrowth) {
                null
            } else {
                parseEraGrowthMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                )
            }
        }
    val hasPriorToProfile = hasPriorToGrowth || growthMenu != null
    val profileMenu =
        remember(title, items, richContextLines, hasPriorToProfile) {
            if (hasPriorToProfile) {
                null
            } else {
                parseEraProfileMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                )
            }
        }
    val hasPriorToDummy = hasPriorToProfile || profileMenu != null
    val dummyMenu =
        remember(title, items, navItems, richContextLines, rawTailLines, hasPriorToDummy, gearCatalog) {
            if (hasPriorToDummy) {
                null
            } else {
                parseEraDummyMenu(
                    title = title,
                    items = items,
                    navItems = navItems,
                    richContextLines = richContextLines,
                    rawTailLines = rawTailLines,
                    catalog = gearCatalog,
                )
            }
        }
    val hasPriorToSortie = hasPriorToDummy || dummyMenu != null
    val sortieMenu =
        remember(title, items, richContextLines, hasPriorToSortie, gearCatalog) {
            if (hasPriorToSortie) {
                null
            } else {
                parseEraSortieMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                    catalog = gearCatalog,
                )
            }
        }
    val hasPriorToShop = hasPriorToSortie || sortieMenu != null
    val shopMenu =
        remember(title, items, richContextLines, rawTailLines, hasPriorToShop, gearCatalog) {
            if (hasPriorToShop) {
                null
            } else {
                parseEraShopMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                    rawTailLines = rawTailLines,
                    catalog = gearCatalog,
                )
            }
        }

    val hasPriorToWhere = hasPriorToShop || shopMenu != null || isTitlePrompt
    val whereMenu =
        remember(title, items, richContextLines, hasPriorToWhere) {
            if (hasPriorToWhere) {
                null
            } else {
                parseEraWhereMenu(
                    title = title,
                    items = items,
                    richContextLines = richContextLines,
                )
            }
        }

    val isOcgRichActive = !isTitlePrompt && ocgRichMenu != null
    val isBuildOverviewActive = !isTitlePrompt && buildOverviewMenu != null
    val isAchievementActive = !isTitlePrompt && achievementMenu != null
    val isGrowthActive = !isTitlePrompt && growthMenu != null
    val isProfileActive = !isTitlePrompt && profileMenu != null
    val isDummyActive = !isTitlePrompt && dummyMenu != null
    val isSortieActive = !isTitlePrompt && sortieMenu != null
    val isShopActive = !isTitlePrompt && shopMenu != null
    val isWhereActive = !isTitlePrompt && whereMenu != null
    val hasSpecializedDedicatedUi =
        isBuildOverviewActive || isAchievementActive || isGrowthActive || isProfileActive ||
            isDummyActive || isSortieActive || isShopActive || isWhereActive
    val isTinyConfirmOnly =
        !hasScriptTree && !isOcgRichActive && items.size <= 3 && richContextLines.size <= 3 && navItems.isEmpty()
    val isStarRailGenericActive =
        !hasSpecializedDedicatedUi && !hasScriptTree && !isOcgRichActive && !isTinyConfirmOnly && !isTitlePrompt
    val isModernDedicatedUi = hasSpecializedDedicatedUi || isStarRailGenericActive

    val currentOnPickItem by rememberUpdatedState(onPickItem)
    val dispatchPick: (TurnButtonItem) -> Unit = { item -> currentOnPickItem(item) }
    val currentDispatch by rememberUpdatedState(dispatchPick)

    if (isModernDedicatedUi) {
        val isBackNav: (TurnButtonItem) -> Boolean = { nav ->
            val l = nav.label.trim()
            val v = nav.button.value.trim()
            v in setOf("999", "9999", "99", "0") ||
                l.contains("返回") ||
                l.contains("退出") ||
                l.contains("关闭") ||
                l.contains("离开") ||
                l.contains("合上") ||
                l.contains("取消")
        }
        val primaryBackNav = navItems.firstOrNull { isBackNav(it) } ?: items.lastOrNull { isBackNav(it) }
        val extraHeaderNavs = navItems.filterNot { it === primaryBackNav }
        val starRailItems =
            if (isStarRailGenericActive && primaryBackNav != null) {
                items.filterNot { it === primaryBackNav }
            } else {
                items
            }
        val handleBack: () -> Unit = {
            if (primaryBackNav != null) {
                currentDispatch(primaryBackNav)
            } else {
                onMinimize()
            }
        }

        // BOSS 房采用全出血无外框画布，预留给全屏背景图/立绘与右下角出击按钮
        if (isDummyActive) {
            StigmaAtmosphericBackdrop(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                accentGlow = StigmaPalette.Crimson,
                secondaryGlow = StigmaPalette.HonkaiViolet,
            ) {
                EraDummySelectBody(
                    model = dummyMenu!!,
                    gameDir = gameDir,
                    isLandscape = isLandscape,
                    onPick = currentDispatch,
                    onFallbackClose = handleBack,
                    showEmbeddedBack = false,
                    catalog = gearCatalog,
                    loadout = effectiveLoadout,
                    loadoutMeta = effectiveLoadoutMeta,
                    modifier = Modifier.fillMaxSize(),
                )
                StigmaCompactBackButton(
                    onClick = handleBack,
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .displayCutoutPadding()
                            .padding(start = 12.dp, top = 10.dp),
                )
                if (!inputHint.isNullOrBlank()) {
                    StigmaFloatingToast(
                        message = inputHint,
                        accent = StigmaPalette.Crimson,
                        modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp, start = 64.dp, end = 64.dp)
                                .widthIn(max = 460.dp),
                    )
                }
            }
            return
        }

        val renderDedicatedBody: @Composable (Modifier) -> Unit = { bodyMod ->
            when {
                isBuildOverviewActive -> {
                    EraBuildOverviewMenuBody(
                        model = buildOverviewMenu!!,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isAchievementActive -> {
                    EraAchievementMenuBody(
                        model = achievementMenu!!,
                        gameDir = gameDir,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isGrowthActive -> {
                    EraGrowthMenuBody(
                        model = growthMenu!!,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isProfileActive -> {
                    EraProfileMenuBody(
                        model = profileMenu!!,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isSortieActive -> {
                    EraSortieMenuBody(
                        model = sortieMenu!!,
                        catalog = gearCatalog,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isShopActive -> {
                    EraShopGridBody(
                        model = shopMenu!!,
                        gameDir = gameDir,
                        catalog = gearCatalog,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                        onBatchPick = onBatchPickItem,
                        onCancelBatch = onCancelShopBatch,
                    )
                }
                isWhereActive -> {
                    EraWhereMenuBody(
                        model = whereMenu!!,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPick = currentDispatch,
                        modifier = bodyMod,
                    )
                }
                isStarRailGenericActive -> {
                    EraStarRailMenuBody(
                        title = title,
                        richContextLines = richContextLines,
                        items = starRailItems,
                        generation = generation,
                        gameDir = gameDir,
                        isLandscape = isLandscape,
                        onPickItem = currentDispatch,
                        onPickInlineButton = onPickInlineButton,
                        modifier = bodyMod,
                    )
                }
            }
        }

        val accentGlow =
            when {
                isSortieActive -> StigmaPalette.Crimson
                isGrowthActive -> StigmaPalette.Emerald
                isProfileActive -> StigmaPalette.RoseAccent
                isWhereActive -> StigmaPalette.CyanGlow
                else -> StigmaPalette.StigmaGold
            }

        StigmaAtmosphericBackdrop(
            modifier =
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            accentGlow = accentGlow,
        ) {
            if (isLandscape) {
                // 横屏零顶栏架构：左侧极简 44dp 返回/分页悬浮轨，右侧 100% 垂直高度归还内容区
                Row(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .displayCutoutPadding()
                            .padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.width(44.dp).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StigmaCompactBackButton(
                            onClick = handleBack,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        extraHeaderNavs.forEachIndexed { navIdx, nav ->
                            key("rail_nav_${nav.button.value}\u0000${nav.label}\u0000$navIdx") {
                                val currentNav by rememberUpdatedState(nav)
                                val shortLabel = formatCompactRailNavLabel(currentNav.label)
                                RailCompactNavChip(
                                    label = shortLabel,
                                    onClick = { currentDispatch(currentNav) },
                                )
                            }
                        }
                    }
                    renderDedicatedBody(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                // 竖屏极简顶角条：仅保留返回与必要翻页，彻底移除页面大标题与分隔线
                Column(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .displayCutoutPadding()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(30.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StigmaCompactBackButton(onClick = handleBack)
                        Spacer(modifier = Modifier.weight(1f))
                        extraHeaderNavs.forEachIndexed { navIdx, nav ->
                            key("hdr_nav_${nav.button.value}\u0000${nav.label}\u0000$navIdx") {
                                val currentNav by rememberUpdatedState(nav)
                                StigmaActionChip(
                                    label = currentNav.label.trim().removeSurrounding("[", "]").trim(),
                                    onClick = { currentDispatch(currentNav) },
                                    accent = StigmaPalette.CyanGlow,
                                    backgroundColor = StigmaPalette.CyanSoft,
                                    height = 26.dp,
                                    shape = StigmaShape.Chip,
                                )
                            }
                        }
                    }
                    renderDedicatedBody(Modifier.weight(1f).fillMaxWidth())
                }
            }

            if (!inputHint.isNullOrBlank()) {
                StigmaFloatingToast(
                    message = inputHint,
                    accent = StigmaPalette.Crimson,
                    modifier =
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp, start = 64.dp, end = 64.dp)
                            .widthIn(max = 460.dp),
                )
            }
        }
        return
    }

    // 以下仅为 OCG 富菜单、剧本树与通用/标题/设置弹窗分支（isModernDedicatedUi 在此恒为 false）
    val effectiveTitle = ocgRichMenu?.headerTitle ?: title
    val hasBody = hasScriptTree || items.isNotEmpty()
    val actionCount =
        when {
            isOcgRichActive -> ocgRichMenu?.itemCount ?: 0
            hasScriptTree -> scriptTreeGroups.size + items.count { !isSectionHeaderLabel(it.label) }
            else -> items.count { !isSectionHeaderLabel(it.label) }
        }
    val hasSpecialBody = hasScriptTree || isOcgRichActive
    val isSmallPrompt = items.size <= 4 && richContextLines.size <= 3 && navItems.isEmpty()
    val isCompactConfirm = !hasSpecialBody && isSmallPrompt
    val needsTallDefault = !isCompactConfirm && (items.size > 4 || richContextLines.size > 4)
    val useTallPanel = isOcgRichActive || hasSpecialBody || needsTallDefault

    var showRawLines by remember { mutableStateOf(false) }
    var expandContext by remember { mutableStateOf(false) }

    val shownContextLines = if (showRawLines) rawTailLines else richContextLines
    val useLandscapeSplit =
        isLandscape && useTallPanel && !expandContext && shownContextLines.isNotEmpty() && hasBody

    val cols =
        when {
            isCompactConfirm -> minOf(2, items.size.coerceAtLeast(1))
            useLandscapeSplit ->
                if (items.any { !isSectionHeaderLabel(it.label) && it.label.length > 12 }) 1 else 2
            !isLandscape || items.any { !isSectionHeaderLabel(it.label) && it.label.length > 14 } -> 2
            else -> 3
        }

    val contextPane: @Composable (Modifier) -> Unit = { boxModifier ->
        val contextScroll = rememberScrollState()
        LaunchedEffect(shownContextLines.firstOrNull()?.uid, shownContextLines.lastOrNull()?.uid, showRawLines) {
            contextScroll.scrollTo(if (showRawLines) contextScroll.maxValue else 0)
        }
        Column(
            modifier =
                boxModifier
                    .stigmaFrostedGlass(
                        shape = StigmaShape.CardSmall,
                        backgroundBrush = StigmaBrushes.InsetPanel,
                        borderBrush = StigmaBrushes.HairlineBorder,
                        borderWidth = 0.65.dp,
                        showSpecularSheen = false,
                    )
                    .verticalScroll(contextScroll)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            shownContextLines.forEach { line ->
                EraRichLine(
                    line = line,
                    generation = generation,
                    interactive = true,
                    onButtonClick = onPickInlineButton,
                    onBackgroundTap = {},
                )
            }
        }
    }

    val bodyPane: @Composable (Modifier) -> Unit = { paneModifier ->
        if (hasScriptTree) {
            LazyColumn(
                modifier = paneModifier,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(
                    scriptTreeGroups,
                    key = { "tree_${it.headerItem.button.value}\u0000${it.headerItem.label}" },
                ) { group ->
                    val header = group.headerItem
                    val code = header.button.value.trim()
                    val headerColor = parseHexColor(header.color) ?: StigmaPalette.TextPrimary
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .stigmaFrostedGlass(
                                    shape = StigmaShape.CardSmall,
                                    backgroundBrush = StigmaBrushes.FrostedFloat,
                                    borderBrush = StigmaBrushes.HairlineBorder,
                                    borderWidth = 0.75.dp,
                                )
                                .padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { currentDispatch(header) },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = header.label,
                                color = headerColor,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (code.isNotEmpty() && code.length <= 5 && code.all { it.isDigit() || it == '-' }) {
                                Text(
                                    text = "#$code",
                                    color = StigmaPalette.StigmaGold.copy(alpha = 0.72f),
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                        group.children.forEach { child ->
                            val childColor = parseHexColor(child.color) ?: StigmaPalette.TextSecondary
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 10.dp)
                                        .then(
                                            if (child.button != null) {
                                                Modifier.clickable { onPickInlineButton(child.button) }
                                            } else {
                                                Modifier
                                            },
                                        ),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = child.prefix,
                                    color = StigmaPalette.StigmaGold.copy(alpha = 0.65f),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    text = child.label,
                                    color = childColor,
                                    fontSize = 11.sp,
                                    lineHeight = 14.5.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                val treeHeaderKeys =
                    scriptTreeGroups.map { it.headerItem.button.value.trim() to it.headerItem.label }.toSet()
                val extraItems =
                    items.filterNot {
                        isSectionHeaderLabel(it.label) ||
                            (it.button.value.trim() to it.label) in treeHeaderKeys
                    }
                if (extraItems.isNotEmpty()) {
                    items(
                        extraItems,
                        key = { "tree_extra_${it.button.value}\u0000${it.label}" },
                    ) { extra ->
                        val currentExtra by rememberUpdatedState(extra)
                        val extraInteraction = remember { MutableInteractionSource() }
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 38.dp)
                                    .stigmaPressScale(interactionSource = extraInteraction, pressedScale = 0.97f)
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.CardSmall,
                                        backgroundBrush = StigmaBrushes.FrostedFloat,
                                        borderBrush = StigmaBrushes.HairlineBorder,
                                        borderWidth = 0.7.dp,
                                    )
                                    .clickable(
                                        interactionSource = extraInteraction,
                                        indication = null,
                                    ) { currentDispatch(currentExtra) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = currentExtra.label,
                                color = parseHexColor(currentExtra.color) ?: StigmaPalette.TextPrimary,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            val extraCode = currentExtra.button.value.trim()
                            if (extraCode.isNotEmpty() && extraCode.length <= 5 &&
                                extraCode.all { it.isDigit() || it == '-' }
                            ) {
                                Text(
                                    text = "#$extraCode",
                                    color = StigmaPalette.StigmaGold.copy(alpha = 0.72f),
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        } else if (items.isNotEmpty()) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                modifier = paneModifier,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                gridItemsIndexed(
                    items = items,
                    key = { idx, item -> "${idx}_${item.button.value}\u0000${item.label}" },
                    span = { _, item ->
                        if (isSectionHeaderLabel(item.label)) GridItemSpan(maxLineSpan) else GridItemSpan(1)
                    },
                ) { _, item ->
                    val currentItem by rememberUpdatedState(item)
                    if (isSectionHeaderLabel(currentItem.label)) {
                        val titleText =
                            currentItem.label.trim()
                                .trim('□', '■', '▪', '▫', '◆', '◇', '★', '☆', '─', '━', '-', '=', ' ')
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "✦ $titleText",
                                color = StigmaPalette.StigmaGold,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                            Box(
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .height(0.8.dp)
                                        .background(StigmaBrushes.GoldRule),
                            )
                        }
                        return@gridItemsIndexed
                    }
                    val parsedColor = parseHexColor(currentItem.color)
                    val isDim = parsedColor != null && isDimButtonColor(parsedColor)
                    val isVivid = parsedColor != null && isVividButtonColor(parsedColor)
                    val itemInteraction = remember { MutableInteractionSource() }

                    val cardBrush =
                        when {
                            isDim -> Brush.verticalGradient(listOf(Color(0x66131222), Color(0x7A0C0B17)))
                            isVivid ->
                                Brush.horizontalGradient(
                                    listOf(parsedColor!!.copy(alpha = 0.20f), Color(0x9E141326)),
                                )
                            else -> StigmaBrushes.FrostedFloat
                        }
                    val borderBrush =
                        when {
                            isDim -> Brush.horizontalGradient(listOf(Color(0x22FFFFFF), Color(0x12FFFFFF)))
                            isVivid ->
                                Brush.linearGradient(
                                    listOf(parsedColor!!.copy(alpha = 0.72f), parsedColor.copy(alpha = 0.24f)),
                                )
                            parsedColor != null -> StigmaBrushes.GoldBorder
                            else -> StigmaBrushes.HairlineBorder
                        }
                    val labelColor =
                        when {
                            isDim -> StigmaPalette.TextTertiary
                            parsedColor != null -> parsedColor
                            else -> StigmaPalette.TextPrimary
                        }
                    val indicatorColor =
                        when {
                            isDim -> StigmaPalette.TextTertiary.copy(alpha = 0.45f)
                            isVivid -> parsedColor!!
                            else -> StigmaPalette.StigmaGold
                        }

                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 40.dp)
                                .stigmaPressScale(interactionSource = itemInteraction, pressedScale = 0.96f)
                                .stigmaFrostedGlass(
                                    shape = StigmaShape.CardSmall,
                                    backgroundBrush = cardBrush,
                                    borderBrush = borderBrush,
                                    borderWidth = if (isVivid) 0.9.dp else 0.7.dp,
                                    accentRim = indicatorColor,
                                    showSpecularSheen = !isDim,
                                )
                                .clickable(
                                    interactionSource = itemInteraction,
                                    indication = null,
                                ) { currentDispatch(currentItem) }
                                .padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .width(2.5.dp)
                                    .height(16.dp)
                                    .clip(StigmaShape.Pill)
                                    .background(indicatorColor),
                        )
                        Text(
                            text = currentItem.label,
                            color = labelColor,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x88060610))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onMinimize,
                ),
        contentAlignment = Alignment.Center,
    ) {
        val sheetModifier =
            when {
                isCompactConfirm ->
                    Modifier
                        .widthIn(min = 320.dp, max = 440.dp)
                        .fillMaxWidth(0.75f)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                useTallPanel ->
                    Modifier
                        .widthIn(max = if (isLandscape) 840.dp else 520.dp)
                        .fillMaxWidth(if (isLandscape) 0.92f else 0.95f)
                        .fillMaxHeight(if (isLandscape) 0.90f else 0.86f)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                else ->
                    Modifier
                        .widthIn(max = if (isLandscape) 740.dp else 520.dp)
                        .fillMaxWidth(if (isLandscape) 0.88f else 0.94f)
                        .heightIn(max = 360.dp)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            }
        StigmaCard(
            modifier = sheetModifier,
            shape = StigmaShape.Dialog,
            backgroundBrush = StigmaBrushes.HeroCard,
            borderBrush = StigmaBrushes.GoldBorder,
            borderWidth = 0.9.dp,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
            shimmerEnabled = isOcgRichActive,
            ornamental = true,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = useTallPanel),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = effectiveTitle,
                            color = StigmaPalette.StigmaGoldBright,
                            fontFamily = FontFamily.Serif,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (actionCount > 0) {
                            Text(
                                text = "($actionCount)",
                                color = StigmaPalette.TextTertiary,
                                fontSize = 10.5.sp,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (shownContextLines.isNotEmpty() && hasBody && useTallPanel) {
                            StigmaActionChip(
                                label =
                                    if (expandContext) {
                                        "返回视图"
                                    } else if (isOcgRichActive) {
                                        "说明"
                                    } else {
                                        "全屏阅读"
                                    },
                                onClick = { expandContext = !expandContext },
                                accent =
                                    if (expandContext) {
                                        StigmaPalette.StigmaGoldBright
                                    } else {
                                        StigmaPalette.TextSecondary
                                    },
                                backgroundColor =
                                    if (expandContext) {
                                        StigmaPalette.StigmaGoldSoft
                                    } else {
                                        StigmaPalette.GlassSoft
                                    },
                                height = 26.dp,
                                shape = StigmaShape.Chip,
                            )
                        }
                        StigmaActionChip(
                            label = if (showRawLines) "返回视图" else "原文",
                            onClick = { showRawLines = !showRawLines },
                            accent = if (showRawLines) StigmaPalette.CyanGlow else StigmaPalette.TextSecondary,
                            backgroundColor =
                                if (showRawLines) {
                                    StigmaPalette.CyanSoft
                                } else {
                                    StigmaPalette.GlassSoft
                                },
                            height = 26.dp,
                            shape = StigmaShape.Chip,
                        )
                        StigmaActionChip(
                            label = "收起",
                            onClick = onMinimize,
                            accent = StigmaPalette.TextPrimary,
                            backgroundColor = StigmaPalette.GlassSoft,
                            height = 26.dp,
                            shape = StigmaShape.Chip,
                        )
                    }
                }

                StigmaDivider()

                if (!inputHint.isNullOrBlank()) {
                    Text(
                        text = inputHint,
                        color = StigmaPalette.Crimson,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                when {
                    expandContext && shownContextLines.isNotEmpty() -> {
                        contextPane(Modifier.weight(1f).fillMaxWidth())
                    }
                    isOcgRichActive && !showRawLines -> {
                        EraOcgRichMenuBody(
                            model = ocgRichMenu!!,
                            gameDir = gameDir,
                            isLandscape = isLandscape,
                            onPick = currentDispatch,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    }
                    useLandscapeSplit -> {
                        Row(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            contextPane(Modifier.weight(1.25f).fillMaxHeight())
                            bodyPane(Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                    else -> {
                        if (shownContextLines.isNotEmpty()) {
                            val ctxMod =
                                when {
                                    !hasBody && useTallPanel -> Modifier.weight(1f).fillMaxWidth()
                                    useTallPanel -> Modifier.weight(0.42f).fillMaxWidth()
                                    isCompactConfirm -> Modifier.fillMaxWidth().heightIn(max = 110.dp)
                                    else -> Modifier.fillMaxWidth().heightIn(max = 140.dp)
                                }
                            contextPane(ctxMod)
                        }
                        if (hasBody) {
                            val bodyMod =
                                when {
                                    useTallPanel && shownContextLines.isNotEmpty() ->
                                        Modifier.weight(0.58f).fillMaxWidth()
                                    useTallPanel -> Modifier.weight(1f).fillMaxWidth()
                                    else -> Modifier.fillMaxWidth().heightIn(max = 180.dp)
                                }
                            bodyPane(bodyMod)
                        } else if (useTallPanel && shownContextLines.isEmpty()) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }

                val showNavFooter = !isOcgRichActive || showRawLines || expandContext
                if (navItems.isNotEmpty() && showNavFooter) {
                    val isPageNavLabel: (String) -> Boolean = { label ->
                        label.contains("页") ||
                            label.contains("首页") ||
                            label.contains("尾页") ||
                            label.any { it in "《》<>＜＞‹›" }
                    }
                    val pageNavs = navItems.filter { isPageNavLabel(it.label) }
                    val actionNavs = navItems.filterNot { isPageNavLabel(it.label) }
                    val navRows =
                        if (!isLandscape && pageNavs.isNotEmpty() && actionNavs.isNotEmpty() && navItems.size > 4) {
                            listOf(pageNavs, actionNavs)
                        } else {
                            listOf(pageNavs + actionNavs)
                        }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        navRows.forEachIndexed { rowIdx, rowNavs ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                rowNavs.forEachIndexed { navIdx, nav ->
                                    key("${nav.button.value}\u0000${nav.label}\u0000$rowIdx\u0000$navIdx") {
                                        val currentNav by rememberUpdatedState(nav)
                                        val navInteraction = remember { MutableInteractionSource() }
                                        val isHomeNav =
                                            currentNav.label.contains("归途") || currentNav.label.contains("帰路")
                                        val isFinish =
                                            (currentNav.button.value.trim() in setOf("999", "9999") && !isHomeNav) ||
                                                currentNav.label.contains("完成") ||
                                                currentNav.label.contains("设定完毕") ||
                                                currentNav.label.contains("设定结束") ||
                                                currentNav.label == "确定" ||
                                                currentNav.label == "决定" ||
                                                currentNav.label == "決定"
                                        val isPageNav = isPageNavLabel(currentNav.label)
                                        val accent =
                                            when {
                                                isFinish -> StigmaPalette.StigmaGoldBright
                                                isPageNav -> StigmaPalette.CyanGlow
                                                else -> StigmaPalette.RoseAccent
                                            }
                                        val bg =
                                            when {
                                                isFinish -> StigmaPalette.StigmaGoldSoft
                                                isPageNav -> StigmaPalette.CyanSoft
                                                else -> StigmaPalette.RoseSoft
                                            }
                                        Box(
                                            modifier =
                                                Modifier
                                                    .weight(1f)
                                                    .height(34.dp)
                                                    .stigmaPressScale(
                                                        interactionSource = navInteraction,
                                                        pressedScale = 0.96f,
                                                    )
                                                    .stigmaFrostedGlass(
                                                        shape = StigmaShape.Chip,
                                                        backgroundBrush =
                                                            Brush.verticalGradient(
                                                                listOf(bg, Color(0x9E0E0D1E)),
                                                            ),
                                                        borderBrush =
                                                            Brush.linearGradient(
                                                                listOf(
                                                                    accent.copy(alpha = 0.72f),
                                                                    accent.copy(alpha = 0.25f),
                                                                ),
                                                            ),
                                                        borderWidth = 0.8.dp,
                                                        accentRim = accent,
                                                    )
                                                    .clickable(
                                                        interactionSource = navInteraction,
                                                        indication = null,
                                                    ) { currentDispatch(currentNav) },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = currentNav.label,
                                                color = accent,
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatCompactRailNavLabel(raw: String): String {
    val clean = raw.trim().removeSurrounding("[", "]").removeSurrounding("［", "］").trim()
    return when {
        clean.contains("上一页") -> "上页"
        clean.contains("下一页") -> "下页"
        clean.contains("跳转首页") || clean.contains("第一页") -> "首页"
        clean.contains("跳转尾页") || clean.contains("最后一页") -> "尾页"
        else -> clean.take(4)
    }
}

@Composable
private fun RailCompactNavChip(
    label: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 32.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.93f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Chip,
                    backgroundBrush =
                        Brush.verticalGradient(listOf(StigmaPalette.CyanSoft, Color(0x9E0D1524))),
                    borderBrush =
                        Brush.linearGradient(
                            listOf(
                                StigmaPalette.CyanGlow.copy(alpha = 0.68f),
                                StigmaPalette.CyanGlow.copy(alpha = 0.22f),
                            ),
                        ),
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.CyanGlow,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = StigmaPalette.CyanGlow,
            fontSize = 10.sp,
            lineHeight = 12.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
