@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

internal enum class MapLayerTab(val title: String) {
    OUTDOOR_PLACES("区域散步"),
    LOCAL_ROOMS("室内房间"),
    WORLD_REGIONS("跨区移动"),
}

@Suppress("UnusedParameter")
@Composable
internal fun EraUnifiedMapModal(
    suppressAutoMove: Boolean = false,
    gameKind: EraGameKind = EraGameKind.ERATW,
    gameDir: String? = null,
    currentPlaceName: String,
    targetCharacterName: String?,
    mapFile: File?,
    allButtons: List<TurnButtonItem>,
    lines: List<TurnDisplayLine> = emptyList(),
    minValidLineUid: Long = 0L,
    onPickButton: (TurnButtonItem) -> Unit,
    onRawCommand: (String) -> Unit = {},
    onDestinationPicked: (String) -> Unit = {},
    onLocationTransition: () -> Unit = {},
    onSyncCurrentPlace: (String) -> Unit = {},
    onClose: () -> Unit,
) {
    val isWorldList = remember(allButtons) { detectWorldRegionList(allButtons) }
    val protocolMap =
        remember(lines, minValidLineUid) {
            parseMistbellMapProtocol(lines, minValidLineUid)
        }
    val isProtocolLocked = protocolMap?.lockedReason != null
    val useProtocol = protocolMap != null && !isProtocolLocked
    val privateRoomAction = protocolMap?.privateRoomBtn
    val detourAction = protocolMap?.detourBtn
    val dismissCompanionAction = protocolMap?.dismissCompanionBtn
    var activeTab by remember { mutableStateOf(MapLayerTab.LOCAL_ROOMS) }
    var clickReady by remember { mutableStateOf(false) }
    var lastTabSwitchMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        delay(280)
        clickReady = true
    }
    var initialTabSynced by remember { mutableStateOf(false) }
    LaunchedEffect(isWorldList, useProtocol, protocolMap?.isIndoor, protocolMap?.outdoorItems?.size) {
        if (isWorldList) {
            activeTab = MapLayerTab.WORLD_REGIONS
        } else if (useProtocol && protocolMap != null && !initialTabSynced) {
            initialTabSynced = true
            activeTab =
                when {
                    !protocolMap.isIndoor && protocolMap.outdoorItems.isNotEmpty() ->
                        MapLayerTab.OUTDOOR_PLACES
                    protocolMap.localItems.isNotEmpty() ->
                        MapLayerTab.LOCAL_ROOMS
                    else ->
                        MapLayerTab.OUTDOOR_PLACES
                }
        }
    }
    var pendingAfterBack by remember { mutableStateOf<String?>(null) }

    val localMoveBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                val v = it.button.value.trim()
                val l = it.label.trim()
                l == "移动" || l == "移動" || l == "散步" || l == "散歩" ||
                    l == "时停移动" || l == "時停移動" || l == "散策" ||
                    (
                        (v == "400" || v == "604") &&
                            (
                                l.contains("移动") || l.contains("移動") ||
                                    l.contains("散步") || l.contains("散歩") || l.contains("散策")
                            )
                    )
            }
        }
    val escapePinnedBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                val v = it.button.value.trim()
                val l = it.label.trim()
                v == "850" || l == "挣脱" || l.contains("离开被窝") ||
                    l.contains("解除推倒") || l.contains("结束幽会") || l.contains("停止猥亵")
            }
        }
    val inviteCompanionBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.button.value.trim() == "351" || it.label.contains("同行") || it.label.contains("带出去")
            }
        }
    val inviteDateBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("邀请去约会") || it.label.contains("约会") ||
                    (it.button.value.trim() == "992" && it.label.contains("邀请"))
            }
        }
    val autoTspBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("自动时停移动") ||
                    (it.button.value.trim() == "995" && it.label.contains("时停"))
            }
        }
    val goHomeBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("归途") || it.label.contains("回家")
            }
        }
    val goHomeAction = protocolMap?.goHomeBtn ?: goHomeBtn
    val mapModeToggleBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("地图模式") || it.label.contains("地图切换") ||
                    it.label.contains("マップ") || it.label.contains("表示切替")
            }
        }
    val prevSubMapBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                val l = it.label.trim()
                l == "＜" || l == "<" || l == "＜]"
            }
        }
    val nextSubMapBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                val l = it.label.trim()
                l == "＞" || l == ">" || l == "[＞"
            }
        }
    val destDisplayToggleBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.button.value.trim().equals("C", ignoreCase = true) ||
                    it.label.contains("切换目的地显示") ||
                    it.label.contains("目的地显示")
            }
        }
    val radarWhereBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("所在地察觉") ||
                    (it.button.value.trim() == "811" && it.label.contains("察觉"))
            }
        }
    val radarDirtBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                it.label.contains("脏房间察觉") ||
                    (it.button.value.trim() == "812" && it.label.contains("察觉"))
            }
        }

    val stillInDailyHub =
        remember(allButtons, localMoveBtn, isWorldList, lines, useProtocol, isProtocolLocked) {
            val hasDailyButtons =
                allButtons.any {
                    val v = it.button.value.trim()
                    val l = it.label.trim()
                    v in setOf("300", "803", "804", "10000") ||
                        l == "会话" || l.contains("CONFIG") || l.contains("时间停止可")
                }
            when {
                useProtocol || isProtocolLocked -> false
                hasDailyButtons -> true
                isWorldList || isMoveNavigationScreen(allButtons, lines.takeLast(25)) -> false
                looksLikeMoveScreen(allButtons) -> false
                else -> localMoveBtn != null || escapePinnedBtn != null
            }
        }

    val cancelButton =
        remember(allButtons, protocolMap, stillInDailyHub, isProtocolLocked) {
            when {
                isProtocolLocked -> null
                protocolMap?.cancelBtn != null -> protocolMap.cancelBtn
                stillInDailyHub -> null
                else -> allButtons.firstOrNull { it.isMapCancelOrBack() }
            }
        }

    val outMapBtn =
        remember(allButtons, stillInDailyHub) {
            allButtons.firstOrNull {
                val v = it.button.value.trim()
                val l = it.label.trim()
                l.contains("外出") ||
                    l.contains("移动至其他地域") ||
                    l.contains("他の地域") ||
                    (stillInDailyHub && (v == "405" || l == "约会" || l == "約会"))
            }
        }

    var rememberedLocalMoveCode by remember { mutableStateOf("400") }
    LaunchedEffect(localMoveBtn) {
        localMoveBtn?.button?.value?.trim()?.takeIf { it.isNotEmpty() }?.let {
            rememberedLocalMoveCode = it
        }
    }

    var autoSent by remember { mutableStateOf(false) }

    LaunchedEffect(
        allButtons,
        stillInDailyHub,
        pendingAfterBack,
        suppressAutoMove,
        escapePinnedBtn,
        isProtocolLocked,
        useProtocol,
    ) {
        if (isProtocolLocked || useProtocol) return@LaunchedEffect
        val cmd = pendingAfterBack
        if (cmd != null) {
            if (!stillInDailyHub) return@LaunchedEffect
            pendingAfterBack = null
            if (gameKind == EraGameKind.ERATW) {
                if (escapePinnedBtn == null) runCatching { onRawCommand("99000") }
                return@LaunchedEffect
            }
            val target =
                if (cmd == "405") {
                    outMapBtn ?: allButtons.firstOrNull { it.button.value.trim() == "405" }
                } else {
                    localMoveBtn
                }
            if (target != null) {
                runCatching { onPickButton(target) }
            } else if (escapePinnedBtn == null) {
                val fallbackCode = if (cmd == "400") rememberedLocalMoveCode else cmd
                runCatching { onRawCommand(fallbackCode) }
            }
            return@LaunchedEffect
        }
        if (stillInDailyHub && !autoSent) {
            autoSent = true
            if (!suppressAutoMove && escapePinnedBtn == null) {
                if (gameKind == EraGameKind.ERATW) {
                    runCatching { onRawCommand("99000") }
                } else if (localMoveBtn != null) {
                    runCatching { onPickButton(localMoveBtn) }
                } else {
                    runCatching { onRawCommand(rememberedLocalMoveCode) }
                }
            }
        }
        if (gameKind == EraGameKind.ERATW && stillInDailyHub && escapePinnedBtn == null) {
            delay(650)
            if (stillInDailyHub && !useProtocol && !isProtocolLocked) {
                runCatching { onRawCommand("99000") }
            }
        }
    }

    val mapParseResult =
        remember(
            lines,
            minValidLineUid,
            allButtons,
            stillInDailyHub,
            gameDir,
            isWorldList,
            currentPlaceName,
            isProtocolLocked,
        ) {
            if (stillInDailyHub || isProtocolLocked) {
                MapDestinationParseResult(destinations = emptyList(), hasAsciiTiles = false)
            } else {
                buildValidatedMapDestinations(
                    lines = lines,
                    minValidLineUid = minValidLineUid,
                    allButtons = allButtons,
                    gameDir = gameDir,
                    isWorldList = isWorldList,
                    currentPlaceName = currentPlaceName,
                )
            }
        }
    val hasAsciiTilesInRaw = mapParseResult.hasAsciiTiles
    val isChoiceEventPollution =
        remember(allButtons) {
            allButtons.any { btn ->
                btn.label.contains("保持原样") ||
                    btn.label.contains("口上推荐") ||
                    btn.label.contains("矛盾素质")
            }
        }
    val whereAction = protocolMap?.whereBtn
    val dirtAction = protocolMap?.dirtBtn

    val destinations =
        when {
            useProtocol && protocolMap != null ->
                when (activeTab) {
                    MapLayerTab.OUTDOOR_PLACES -> protocolMap.outdoorItems
                    MapLayerTab.LOCAL_ROOMS -> protocolMap.localItems
                    MapLayerTab.WORLD_REGIONS -> protocolMap.worldItems
                }
            isChoiceEventPollution -> emptyList()
            else -> mapParseResult.destinations
        }
    val validDestinationIds =
        remember(destinations) {
            destinations.mapNotNull { it.button.value.trim().toIntOrNull() }.toSet()
        }

    // 三个页签在“还没有目的地”时都自动读取一次，省掉玩家再点一次按钮
    var autoLoadedTab by remember { mutableStateOf<MapLayerTab?>(null) }
    LaunchedEffect(activeTab, destinations.size, useProtocol) {
        if (useProtocol || isProtocolLocked || escapePinnedBtn != null) return@LaunchedEffect
        if (destinations.isNotEmpty() || autoLoadedTab == activeTab) return@LaunchedEffect
        autoLoadedTab = activeTab
        runCatching {
            when (activeTab) {
                MapLayerTab.WORLD_REGIONS -> {
                    val target = outMapBtn ?: allButtons.firstOrNull { it.button.value.trim() == "405" }
                    if (target != null) onPickButton(target) else onRawCommand("405")
                }
                MapLayerTab.LOCAL_ROOMS, MapLayerTab.OUTDOOR_PLACES -> {
                    val target = localMoveBtn
                    if (target != null) onPickButton(target) else onRawCommand(rememberedLocalMoveCode)
                }
            }
        }
    }

    val effectivePlaceName =
        remember(currentPlaceName, protocolMap, destinations) {
            val protoName = protocolMap?.curPlaceName?.trim().orEmpty()
            when {
                protoName.isNotEmpty() && protoName != "不明" -> protoName
                currentPlaceName.isNotBlank() && currentPlaceName != "当前区域" && currentPlaceName != "绕道" ->
                    currentPlaceName
                destinations.any { it.label.contains("神社") || it.label.contains("鸟居") } -> "博丽神社"
                destinations.any { it.label.contains("永远") || it.label.contains("竹林") } -> "迷途竹林 · 永远亭"
                destinations.any { it.label.contains("红魔") } -> "红魔馆"
                destinations.any { it.label.contains("命莲寺") } -> "命莲寺"
                else -> currentPlaceName
            }
        }

    LaunchedEffect(protocolMap?.curPlaceName, useProtocol) {
        val protoPlace = protocolMap?.curPlaceName?.trim().orEmpty()
        val looksValid =
            protoPlace.isNotEmpty() && protoPlace != "不明" && !protoPlace.contains("途中")
        if (useProtocol && looksValid) {
            onSyncCurrentPlace(protoPlace)
        }
    }

    val bitmap by
        produceState<Bitmap?>(initialValue = null, mapFile?.absolutePath, gameDir) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val f =
                            mapFile ?: gameDir?.let { dir ->
                                EraResourcePak.materializeFirst(dir) { name -> name.contains("/背景图/") }
                            } ?: return@runCatching null
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(f.absolutePath, bounds)
                        var sample = 1
                        while (
                            bounds.outWidth / sample > 1600 ||
                            bounds.outHeight / sample > 1600
                        ) {
                            sample *= 2
                        }
                        BitmapFactory.decodeFile(
                            f.absolutePath,
                            BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.RGB_565
                            },
                        )
                    }.getOrNull()
                }
        }

    var selectedPrefix by remember(activeTab) { mutableStateOf("全部") }

    // 当房间或跨区节点较多且含「主区·子点」重复集群时，自动提供二级分区筛选胶囊，避免零散单条按钮刷屏
    val prefixGroups =
        remember(destinations) {
            if (destinations.size <= 10) {
                emptyList()
            } else {
                val counts = LinkedHashMap<String, Int>()
                destinations.forEach { item ->
                    val clean = stripMapCardTitle(item.label)
                    val dotIdx = clean.indexOf('·')
                    if (dotIdx in 1..10) {
                        val prefix = clean.substring(0, dotIdx).trim()
                        counts[prefix] = (counts[prefix] ?: 0) + 1
                    }
                }
                val clustered = counts.filterValues { it >= 2 }.keys.toList()
                if (clustered.size >= 2) listOf("全部") + clustered else emptyList()
            }
        }
    val visibleDestinations =
        remember(destinations, selectedPrefix, prefixGroups) {
            if (selectedPrefix == "全部" || prefixGroups.isEmpty()) {
                destinations
            } else {
                destinations.filter { stripMapCardTitle(it.label).startsWith("$selectedPrefix·") }
            }
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(StigmaBrushes.HeroCard)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            bitmap?.let { bmp ->
                if (activeTab == MapLayerTab.LOCAL_ROOMS) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = effectivePlaceName,
                        contentScale = ContentScale.Crop,
                        alpha = 0.20f,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    StigmaPalette.GlassTop.copy(alpha = 0.90f),
                                    StigmaPalette.VoidPurple.copy(alpha = 0.86f),
                                    StigmaPalette.GlassBottom.copy(alpha = 0.96f),
                                ),
                            ),
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                // 顶栏：星图徽记 + 分页切换 + 当前位置胶囊 + 关闭按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        EraFuncIcon(
                            iconKey = EraIconKey.MAP,
                            gameDir = gameDir,
                            size = 26.dp,
                        )
                        val visibleTabs =
                            MapLayerTab.entries.filter { tab ->
                                !useProtocol ||
                                    protocolMap == null ||
                                    tab != MapLayerTab.OUTDOOR_PLACES ||
                                    protocolMap.outdoorItems.isNotEmpty()
                            }
                        visibleTabs.forEach { tab ->
                            val selected = activeTab == tab
                            val tabCount =
                                if (useProtocol && protocolMap != null) {
                                    when (tab) {
                                        MapLayerTab.OUTDOOR_PLACES -> protocolMap.outdoorItems.size
                                        MapLayerTab.LOCAL_ROOMS -> protocolMap.localItems.size
                                        MapLayerTab.WORLD_REGIONS -> protocolMap.worldItems.size
                                    }
                                } else {
                                    0
                                }
                            StigmaTabPill(
                                label = tab.title,
                                selected = selected,
                                count = tabCount.takeIf { it > 0 },
                                accent =
                                    if (tab == MapLayerTab.WORLD_REGIONS) {
                                        StigmaPalette.CyanGlow
                                    } else {
                                        StigmaPalette.StigmaGoldBright
                                    },
                                onClick = {
                                    if (isProtocolLocked) return@StigmaTabPill
                                    if (activeTab == tab && destinations.isNotEmpty()) return@StigmaTabPill
                                    lastTabSwitchMs = System.currentTimeMillis()
                                    activeTab = tab
                                    if (useProtocol) return@StigmaTabPill
                                    if (gameKind == EraGameKind.ERATW) {
                                        if (stillInDailyHub && escapePinnedBtn == null) {
                                            runCatching { onRawCommand("99000") }
                                        } else if (cancelButton != null) {
                                            pendingAfterBack = "99000"
                                            onPickButton(cancelButton)
                                        }
                                        return@StigmaTabPill
                                    }
                                    when (tab) {
                                        MapLayerTab.WORLD_REGIONS -> {
                                            if (!isWorldList) {
                                                if (outMapBtn != null) {
                                                    onPickButton(outMapBtn)
                                                } else if (cancelButton != null) {
                                                    pendingAfterBack = "405"
                                                    onPickButton(cancelButton)
                                                } else {
                                                    onRawCommand("405")
                                                }
                                            }
                                        }
                                        MapLayerTab.LOCAL_ROOMS, MapLayerTab.OUTDOOR_PLACES -> {
                                            if (isWorldList) {
                                                if (cancelButton != null) {
                                                    pendingAfterBack = "400"
                                                    onPickButton(cancelButton)
                                                } else if (localMoveBtn != null) {
                                                    onPickButton(localMoveBtn)
                                                } else {
                                                    onRawCommand("400")
                                                }
                                            } else if (stillInDailyHub && escapePinnedBtn == null) {
                                                if (localMoveBtn != null) {
                                                    onPickButton(localMoveBtn)
                                                } else {
                                                    onRawCommand("400")
                                                }
                                            }
                                        }
                                    }
                                },
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            shape = StigmaShape.Pill,
                            color = StigmaPalette.StigmaGoldSoft,
                            border = BorderStroke(0.7.dp, StigmaPalette.StigmaGoldHairline),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    modifier =
                                        Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(StigmaPalette.StigmaGoldBright),
                                )
                                Text(
                                    text = effectivePlaceName,
                                    color = StigmaPalette.StigmaGoldBright,
                                    style = EraStigmaTypography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        StigmaActionChip(
                            label = "关闭 ✕",
                            onClick = {
                                cancelButton?.let(onPickButton)
                                onClose()
                            },
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                            height = 28.dp,
                            shape = StigmaShape.Chip,
                        )
                    }
                }

                StigmaDivider()

                // 子分区快速筛选栏（当某世界房间超过 10 间且带「主区·地名」结构时出现）
                if (prefixGroups.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        prefixGroups.forEach { prefix ->
                            val active = selectedPrefix == prefix
                            StigmaActionChip(
                                label = prefix,
                                onClick = { selectedPrefix = prefix },
                                accent = if (active) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
                                backgroundColor =
                                    if (active) StigmaPalette.StigmaGoldSoft else StigmaPalette.GlassSoft,
                                height = 25.dp,
                                shape = StigmaShape.Pill,
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (visibleDestinations.isEmpty()) {
                        val asciiModeToggle = destDisplayToggleBtn ?: mapModeToggleBtn
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                when {
                                    protocolMap?.lockedReason != null -> {
                                        Text(
                                            text = protocolMap.lockedReason,
                                            color = StigmaPalette.Crimson,
                                            style = EraStigmaTypography.bodyMedium,
                                        )
                                        val esc = protocolMap.escapeCode
                                        if (!esc.isNullOrBlank()) {
                                            MapAuxChip("一键脱身", StigmaPalette.Crimson) {
                                                onRawCommand(esc)
                                                onClose()
                                            }
                                        }
                                    }
                                    escapePinnedBtn != null -> {
                                        Text(
                                            text = "当前处于亲密互动状态，需先结束后再移动",
                                            color = StigmaPalette.RoseAccent,
                                            style = EraStigmaTypography.bodyMedium,
                                        )
                                        MapAuxChip("先执行：${escapePinnedBtn.label}", StigmaPalette.RoseAccent) {
                                            onPickButton(escapePinnedBtn)
                                            onClose()
                                        }
                                    }
                                    hasAsciiTilesInRaw && asciiModeToggle != null -> {
                                        Text(
                                            text = "当前处于字符画小地图模式，可切换显示中文房间列表",
                                            color = StigmaPalette.StigmaGoldBright,
                                            style = EraStigmaTypography.bodyMedium,
                                        )
                                        MapAuxChip("切换显示 (${asciiModeToggle.label})", StigmaPalette.Emerald) {
                                            onPickButton(asciiModeToggle)
                                        }
                                    }
                                    activeTab == MapLayerTab.WORLD_REGIONS -> {
                                        Text(
                                            text = "正在展开跨区域星图坐标……",
                                            color = StigmaPalette.StigmaGoldBright,
                                            style = EraStigmaTypography.bodyMedium,
                                        )
                                        MapAuxChip("立即展开跨区域星图", StigmaPalette.CyanGlow) {
                                            if (outMapBtn != null) onPickButton(outMapBtn) else onRawCommand("405")
                                        }
                                    }
                                    else -> {
                                        Text(
                                            text = "正在读取当前区域可前往地点……",
                                            color = StigmaPalette.StigmaGoldBright,
                                            style = EraStigmaTypography.bodyMedium,
                                        )
                                        MapAuxChip("立即读取本区地点", StigmaPalette.Emerald) {
                                            if (gameKind == EraGameKind.ERATW) {
                                                onRawCommand("99000")
                                            } else if (localMoveBtn != null) {
                                                onPickButton(localMoveBtn)
                                            } else {
                                                onRawCommand("99000")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val colCount =
                            when {
                                visibleDestinations.size == 1 -> 1
                                visibleDestinations.size <= 4 -> 2
                                else -> 3
                            }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(colCount),
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                            contentPadding = PaddingValues(top = 2.dp, bottom = 6.dp),
                        ) {
                            itemsIndexed(
                                items = visibleDestinations,
                                key = { idx, item -> "${idx}_${item.button.value}\u0000${item.label}" },
                            ) { _, item ->
                                val btnVal = item.button.value.trim()
                                val cleanPlaceLabel = stripMapCardTitle(item.label)
                                val travelMinutes = extractTravelMinutesTag(item.label)
                                val isReturnPrivateRoom =
                                    btnVal == "0" &&
                                        (item.label.contains("私室") || item.label.contains("自室"))
                                val isDateArriveCard = btnVal == "29996"
                                val isLockedRoom = item.label.startsWith("🔒")
                                val isSamePlace =
                                    effectivePlaceName.isNotBlank() &&
                                        effectivePlaceName != "当前区域" &&
                                        cleanPlaceLabel == effectivePlaceName
                                val hasHereTag =
                                    item.label.contains("现在地") || item.label.contains("現在地")
                                val isCurrent =
                                    if (useProtocol) {
                                        hasHereTag
                                    } else {
                                        !isReturnPrivateRoom && (hasHereTag || isSamePlace)
                                    }
                                val meta = resolveRegionMeta(cleanPlaceLabel)
                                val dotIdx = cleanPlaceLabel.indexOf('·')
                                val hasSplitPrefix = dotIdx in 1..10 && dotIdx + 1 < cleanPlaceLabel.length
                                val cardPrimaryTitle =
                                    if (hasSplitPrefix) {
                                        cleanPlaceLabel.substring(dotIdx + 1).trim()
                                    } else {
                                        cleanPlaceLabel
                                    }
                                val cardSubGroup =
                                    if (hasSplitPrefix) {
                                        cleanPlaceLabel.substring(0, dotIdx).trim()
                                    } else {
                                        null
                                    }
                                val accent =
                                    when {
                                        isDateArriveCard -> StigmaPalette.CyanGlow
                                        isCurrent -> StigmaPalette.StigmaGoldBright
                                        activeTab == MapLayerTab.WORLD_REGIONS -> meta.accent
                                        else -> StigmaPalette.StarlightHighlight
                                    }
                                val subText =
                                    when {
                                        isDateArriveCard -> "推进约会路程 · 抵达目的地"
                                        isCurrent -> "✦ 当前所在"
                                        isLockedRoom -> "暂不可进入"
                                        isReturnPrivateRoom -> "快捷返回私室"
                                        activeTab == MapLayerTab.WORLD_REGIONS -> meta.tag
                                        cardSubGroup != null -> cardSubGroup
                                        else -> "可传送锚点"
                                    }
                                MapWaypointCard(
                                    title = cardPrimaryTitle.ifEmpty { cleanPlaceLabel },
                                    subtitle = subText,
                                    travelMinutes = if (isCurrent) null else travelMinutes,
                                    isCurrent = isCurrent,
                                    isLocked = isLockedRoom,
                                    accent = accent,
                                    onClick = {
                                        val coolingDown = System.currentTimeMillis() - lastTabSwitchMs < 220L
                                        if (!clickReady || coolingDown) return@MapWaypointCard
                                        if (useProtocol) {
                                            val shouldUpdatePlace =
                                                activeTab != MapLayerTab.WORLD_REGIONS &&
                                                    !isDateArriveCard &&
                                                    !isLockedRoom &&
                                                    cleanPlaceLabel.isNotEmpty()
                                            if (shouldUpdatePlace) {
                                                onDestinationPicked(cleanPlaceLabel)
                                            } else if (
                                                activeTab == MapLayerTab.WORLD_REGIONS ||
                                                isDateArriveCard
                                            ) {
                                                onLocationTransition()
                                            }
                                            onPickButton(item)
                                            onClose()
                                            return@MapWaypointCard
                                        }
                                        if (!verifyDestinationClick(
                                                item = item,
                                                allowedDestinationIds = validDestinationIds,
                                                gameDir = gameDir,
                                                isWorldList = isWorldList,
                                            )
                                        ) {
                                            return@MapWaypointCard
                                        }
                                        val shouldUpdatePlace = !isWorldList && !isReturnPrivateRoom
                                        val validPlaceText = cleanPlaceLabel.isNotEmpty() && !hasHereTag
                                        if (shouldUpdatePlace && validPlaceText) {
                                            onDestinationPicked(cleanPlaceLabel)
                                        }
                                        onPickButton(item)
                                        onClose()
                                    },
                                )
                            }
                        }
                    }
                }

                if (!isProtocolLocked) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(StigmaShape.Chip)
                                .background(StigmaBrushes.InsetPanel)
                                .border(0.65.dp, StigmaPalette.StigmaGoldHairline, StigmaShape.Chip)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (!useProtocol) {
                                prevSubMapBtn?.let {
                                    MapAuxChip("‹ 上一图", StigmaPalette.StigmaGoldBright) { onPickButton(it) }
                                }
                                mapModeToggleBtn?.let {
                                    MapAuxChip("◈ ${it.label}", StigmaPalette.StigmaGoldBright) { onPickButton(it) }
                                }
                                nextSubMapBtn?.let {
                                    MapAuxChip("下一图 ›", StigmaPalette.StigmaGoldBright) { onPickButton(it) }
                                }
                                destDisplayToggleBtn?.let {
                                    MapAuxChip("✦ ${it.label}", StigmaPalette.Emerald) { onPickButton(it) }
                                }
                                radarWhereBtn?.let {
                                    MapAuxChip("✦ 寻人", StigmaPalette.CyanGlow) {
                                        onPickButton(it)
                                        onClose()
                                    }
                                }
                                radarDirtBtn?.let {
                                    MapAuxChip("◈ 脏房", StigmaPalette.Emerald) {
                                        onPickButton(it)
                                        onClose()
                                    }
                                }
                                autoTspBtn?.let {
                                    MapAuxChip("◈ 时停移动", StigmaPalette.StarlightHighlight) {
                                        onPickButton(it)
                                        onClose()
                                    }
                                }
                            } else {
                                whereAction?.let {
                                    MapAuxChip("✦ ${it.label}", StigmaPalette.CyanGlow) {
                                        onPickButton(it)
                                        onClose()
                                    }
                                }
                                dirtAction?.let {
                                    MapAuxChip("◈ ${it.label}", StigmaPalette.Emerald) {
                                        onPickButton(it)
                                        onClose()
                                    }
                                }
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (!useProtocol) {
                                inviteCompanionBtn?.let {
                                    MapAuxChip("✦ 邀${targetCharacterName ?: "她"}同行", StigmaPalette.StigmaGold) {
                                        onPickButton(it)
                                    }
                                }
                                inviteDateBtn?.let {
                                    MapAuxChip("♥ 邀约会", StigmaPalette.RoseAccent) {
                                        onPickButton(it)
                                        activeTab = MapLayerTab.WORLD_REGIONS
                                    }
                                }
                            }
                            detourAction?.let {
                                MapAuxChip("♥ ${it.label}", StigmaPalette.RoseAccent) {
                                    onPickButton(it)
                                    onClose()
                                }
                            }
                            dismissCompanionAction?.let {
                                MapAuxChip("✕ ${it.label}", StigmaPalette.Crimson) {
                                    onPickButton(it)
                                    onClose()
                                }
                            }
                            privateRoomAction?.let {
                                MapAuxChip("◈ 返回私室", StigmaPalette.Emerald) {
                                    onLocationTransition()
                                    onPickButton(it)
                                    onClose()
                                }
                            }
                            val effectiveGoHome = if (useProtocol) protocolMap?.goHomeBtn else goHomeAction
                            effectiveGoHome?.let {
                                MapAuxChip("✦ ${it.label}", StigmaPalette.StigmaGoldBright) {
                                    onLocationTransition()
                                    onPickButton(it)
                                    onClose()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun stripMapCardTitle(raw: String): String =
    raw.replace(ROOM_TRAVEL_MINUTES, "")
        .replace("现在地", "")
        .replace("現在地", "")
        .removePrefix("🚀 ")
        .removePrefix("🔒 ")
        .trim()

private fun extractTravelMinutesTag(raw: String): String? {
    val m = ROOM_TRAVEL_MINUTES.find(raw.trim()) ?: return null
    val digits = m.value.filter { it.isDigit() }
    return if (digits.isNotEmpty()) "${digits}分" else null
}

@Composable
private fun MapWaypointCard(
    title: String,
    subtitle: String,
    travelMinutes: String?,
    isCurrent: Boolean,
    isLocked: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        when {
            isCurrent ->
                Brush.horizontalGradient(
                    listOf(StigmaPalette.StigmaGold.copy(alpha = 0.24f), StigmaPalette.SurfaceElevated),
                )
            isLocked ->
                Brush.verticalGradient(
                    listOf(StigmaPalette.SurfaceDeep.copy(alpha = 0.7f), StigmaPalette.Abyss.copy(alpha = 0.85f)),
                )
            else ->
                Brush.verticalGradient(
                    listOf(StigmaPalette.SurfaceCard.copy(alpha = 0.92f), StigmaPalette.GlassBottom),
                )
        }
    val borderColor =
        when {
            isCurrent -> StigmaPalette.StigmaGoldBright
            isLocked -> StigmaPalette.TextTertiary.copy(alpha = 0.28f)
            else -> accent.copy(alpha = 0.44f)
        }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.97f)
                .clip(StigmaShape.CardSmall)
                .background(bgBrush)
                .border(width = if (isCurrent) 1.2.dp else 0.75.dp, color = borderColor, shape = StigmaShape.CardSmall)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = !isCurrent && !isLocked,
                    onClick = onClick,
                ),
    ) {
        // 左侧星标色条
        Box(
            modifier =
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(vertical = 10.dp)
                    .size(width = 3.dp, height = 30.dp)
                    .clip(StigmaShape.Pill)
                    .background(if (isLocked) StigmaPalette.TextTertiary.copy(alpha = 0.4f) else accent),
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 13.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    color =
                        when {
                            isCurrent -> StigmaPalette.StigmaGoldBright
                            isLocked -> StigmaPalette.TextTertiary
                            else -> StigmaPalette.TextPrimary
                        },
                    style = EraStigmaTypography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (travelMinutes != null) {
                    Text(
                        text = travelMinutes,
                        color = accent,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        modifier =
                            Modifier
                                .padding(start = 6.dp)
                                .clip(StigmaShape.Pill)
                                .background(accent.copy(alpha = 0.14f))
                                .border(0.6.dp, accent.copy(alpha = 0.45f), StigmaShape.Pill)
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                    )
                }
            }
            Text(
                text = subtitle,
                color = if (isCurrent) StigmaPalette.StigmaGoldBright.copy(alpha = 0.9f) else StigmaPalette.TextTertiary,
                style = EraStigmaTypography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MapAuxChip(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    StigmaActionChip(
        label = label,
        onClick = onClick,
        accent = accent,
        backgroundColor = accent.copy(alpha = 0.14f),
        height = 28.dp,
        shape = StigmaShape.Chip,
    )
}
