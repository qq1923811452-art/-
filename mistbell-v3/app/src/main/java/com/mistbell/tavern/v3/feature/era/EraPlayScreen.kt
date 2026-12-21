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

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mistbell.tavern.v3.feature.era.chat.EraChatCallbacks
import com.mistbell.tavern.v3.feature.era.chat.EraChatSession
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.engine.EraEngineManager
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.memory.EraBranchStore
import com.mistbell.tavern.v3.feature.era.ocg.EraMonsterTouchScreen
import com.mistbell.tavern.v3.feature.era.ocg.EraMorningEventScreen
import com.mistbell.tavern.v3.feature.era.ocg.EraOcgSceneParser
import com.mistbell.tavern.v3.feature.era.ocg.EraOcgSpecialSceneState
import com.mistbell.tavern.v3.feature.era.ocg.EraPushdownEventScreen
import com.mistbell.tavern.v3.feature.era.ui.DAILY_TABS
import com.mistbell.tavern.v3.feature.era.ui.EraAmbient
import com.mistbell.tavern.v3.feature.era.ui.EraBackgroundStore
import com.mistbell.tavern.v3.feature.era.ui.EraCharaPanel
import com.mistbell.tavern.v3.feature.era.ui.EraCharaPanelCallbacks
import com.mistbell.tavern.v3.feature.era.ui.EraCharaPanelInput
import com.mistbell.tavern.v3.feature.era.ui.EraCharaPanelTarget
import com.mistbell.tavern.v3.feature.era.ui.EraCharaTable
import com.mistbell.tavern.v3.feature.era.ui.EraCharacter
import com.mistbell.tavern.v3.feature.era.ui.EraChatDrawer
import com.mistbell.tavern.v3.feature.era.ui.EraCombatArenaSheet
import com.mistbell.tavern.v3.feature.era.ui.EraCommandNames
import com.mistbell.tavern.v3.feature.era.ui.EraCustomBackground
import com.mistbell.tavern.v3.feature.era.ui.EraDialogueBridge
import com.mistbell.tavern.v3.feature.era.ui.EraDrawerMember
import com.mistbell.tavern.v3.feature.era.ui.EraLoadoutSheet
import com.mistbell.tavern.v3.feature.era.ui.EraQuickCommands
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.EraSettingsOverlay
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.EraStatusBar
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTheme
import com.mistbell.tavern.v3.feature.era.ui.EraUnifiedMapModal
import com.mistbell.tavern.v3.feature.era.ui.INTIMATE_TABS
import com.mistbell.tavern.v3.feature.era.ui.LoadoutEditorTab
import com.mistbell.tavern.v3.feature.era.ui.PORTRAIT_PACK_RESET_SENTINEL
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaFloatingToast
import com.mistbell.tavern.v3.feature.era.ui.StigmaIconChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.accent
import com.mistbell.tavern.v3.feature.era.ui.classifyEraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.extractPortraitPackFromAction
import com.mistbell.tavern.v3.feature.era.ui.findSceneMapFile
import com.mistbell.tavern.v3.feature.era.ui.hasCombatEndAfterBegin
import com.mistbell.tavern.v3.feature.era.ui.hasLoadoutEndAfterBegin
import com.mistbell.tavern.v3.feature.era.ui.isCapsuleEligible
import com.mistbell.tavern.v3.feature.era.ui.isContentOpeningCommand
import com.mistbell.tavern.v3.feature.era.ui.isDailyStageButtons
import com.mistbell.tavern.v3.feature.era.ui.isEngineProtocolLine
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import com.mistbell.tavern.v3.feature.era.ui.isIntimateStageButtons
import com.mistbell.tavern.v3.feature.era.ui.isJunkCommand
import com.mistbell.tavern.v3.feature.era.ui.isMapCancelOrBack
import com.mistbell.tavern.v3.feature.era.ui.isPageTab
import com.mistbell.tavern.v3.feature.era.ui.isPortraitContextLines
import com.mistbell.tavern.v3.feature.era.ui.isPortraitSwitchCommand
import com.mistbell.tavern.v3.feature.era.ui.isPureInlineToggle
import com.mistbell.tavern.v3.feature.era.ui.isSameCharacterName
import com.mistbell.tavern.v3.feature.era.ui.isSheetControlNoise
import com.mistbell.tavern.v3.feature.era.ui.isStateToggle
import com.mistbell.tavern.v3.feature.era.ui.latestCombatBeginUid
import com.mistbell.tavern.v3.feature.era.ui.latestLoadoutBeginUid
import com.mistbell.tavern.v3.feature.era.ui.rememberEraHud
import com.mistbell.tavern.v3.feature.era.ui.rememberEraUiCapabilities
import com.mistbell.tavern.v3.feature.era.ui.rememberQuickCommands
import com.mistbell.tavern.v3.feature.era.ui.resolveSettingsButtons
import com.mistbell.tavern.v3.feature.era.ui.sortByPinnedOrder
import com.mistbell.tavern.v3.feature.era.ui.stigmaBackdropBlur
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import com.mistbell.tavern.v3.feature.era.ui.stigmaShimmerSweep
import com.mistbell.tavern.v3.feature.era.ui.tabFor
import com.mistbell.tavern.v3.feature.era.ui.toLoadoutEditorTab
import com.mistbell.tavern.v3.feature.era.ui.toggleQuickCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun EraPlayScreen(
    game: EraGameInstall,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val session = remember { EraEngineManager.get(context) }
    val activity = remember(context) { context.findActivity() }
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val isLandscape = configuration.screenWidthDp > configuration.screenHeightDp
    var pagedHubOpen by remember { mutableStateOf(false) }
    var initialHubPage by remember { mutableStateOf<com.mistbell.tavern.v3.feature.era.ui.HubPageId?>(null) }
    var initialHubLevel3 by remember { mutableStateOf(com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE) }
    var inputOpen by remember { mutableStateOf(false) }
    var dialogueHistoryOpen by remember { mutableStateOf(false) }
    var dialogueDrawerTab by remember { mutableStateOf(com.mistbell.tavern.v3.feature.era.ui.EraDrawerTab.AI_GROUP) }
    var pendingAutoReactCmd by remember { mutableStateOf<String?>(null) }
    var preCommandLineUid by remember { mutableLongStateOf(0L) }
    var customCards by remember {
        mutableStateOf(
            com.mistbell.tavern.v3.feature.era.EraCustomCharaStore.loadAll(context, game.name),
        )
    }
    var landscape by remember {
        mutableStateOf(
            context.getSharedPreferences("era_ui", android.content.Context.MODE_PRIVATE)
                .getBoolean("landscape", true),
        )
    }
    LaunchedEffect(activity, landscape) {
        activity?.requestedOrientation =
            if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
    }
    DisposableEffect(activity) {
        val previous = activity?.requestedOrientation
        val window = activity?.window
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        window?.decorView?.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, true)
            }
            activity?.requestedOrientation = previous ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    val state by session.state.collectAsStateWithLifecycle()
    var enteredGame by remember(state.gameDir) { mutableStateOf(false) }
    val gameProfile =
        remember(state.gameDir, game.zipPath, game.name) {
            if (state.gameDir != null) {
                com.mistbell.tavern.v3.feature.era.EraGameProfileDetector.detectForDirectory(
                    state.gameDir,
                    game.name,
                )
            } else {
                com.mistbell.tavern.v3.feature.era.EraGameProfileDetector.detectForZip(
                    game.zipPath,
                    game.name,
                )
            }
        }
    val gameKind = remember(gameProfile) { gameProfile.toGameKind() }
    val isEraOcg = gameProfile == com.mistbell.tavern.v3.feature.era.EraGameProfile.ERAOCG
    var lastOcgSceneState by remember(state.gameDir) {
        mutableStateOf<EraOcgSpecialSceneState?>(null)
    }
    com.mistbell.tavern.v3.feature.era.EraStartupLogStore.attach(context)
    LaunchedEffect(state.gameDir, state.connected, state.awaiting != null) {
        val dir = state.gameDir
        val engineReady = state.connected && state.awaiting != null
        if (dir != null && engineReady && customCards.isNotEmpty()) {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                com.mistbell.tavern.v3.feature.era.EraCustomCharaStore.syncSummonedToWorkspace(
                    context,
                    dir,
                    dir,
                    customCards,
                )
            }
        }
    }
    LaunchedEffect(state.gameDir) {
        com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader.clear()
        com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader.prewarmIndexAsync(state.gameDir)
        EraDialogueBridge.clear()
        com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.clear()
        com.mistbell.tavern.v3.feature.era.chat.EraKojoExtractor.clearCache()
        customCards =
            com.mistbell.tavern.v3.feature.era.EraCustomCharaStore.loadAllWithFallback(
                context,
                state.gameDir ?: game.name,
                game.name,
            )
    }
    LaunchedEffect(game.name, state.gameDir) {
        com.mistbell.tavern.v3.feature.era.EraStartupLogStore.startSession(context, game.name, state.gameDir)
    }
    LaunchedEffect(state.lines, state.revision) {
        com.mistbell.tavern.v3.feature.era.EraStartupLogStore.ingestEngineLines(state.lines)
    }
    LaunchedEffect(Unit) { EraTrace.mark("play:enter name=${game.name}") }
    LaunchedEffect(state.gameDir) { EraTrace.mark("play:gameDir=${state.gameDir}") }
    var autoAdvance by remember { mutableStateOf(true) }

    com.mistbell.tavern.v3.feature.era.duel.EraHighRefreshRateEffect(activity)

    DisposableEffect(activity) {
        val decor = activity?.window?.decorView
        val listener =
            android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (hasFocus) {
                    decor?.systemUiVisibility =
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    activity?.window?.let { w ->
                        WindowCompat.getInsetsController(w, w.decorView).hide(WindowInsetsCompat.Type.systemBars())
                    }
                }
            }
        decor?.viewTreeObserver?.addOnWindowFocusChangeListener(listener)
        onDispose { decor?.viewTreeObserver?.removeOnWindowFocusChangeListener(listener) }
    }
    val insetsController =
        remember(activity) {
            activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        }
    LaunchedEffect(state.generation) {
        insetsController?.hide(WindowInsetsCompat.Type.systemBars())
    }
    LaunchedEffect(state.awaiting, activity) {
        insetsController?.hide(WindowInsetsCompat.Type.systemBars())
    }

    LaunchedEffect(game.name, game.importedAtEpochMillis, game.zipPath) {
        session.ensureStarted(game)
    }
    DisposableEffect(session) {
        onDispose { session.detachUiSocket() }
    }

    val bgColor = remember(state.bgColor) { parseHexColor(state.bgColor) ?: StigmaPalette.VoidPurple }
    val hud by rememberEraHud(state.lines, state.revision)

    var stablePlace by remember(state.gameDir) { mutableStateOf<String?>(null) }
    var placeLockedByMap by remember(state.gameDir) { mutableStateOf(false) }
    var lastArrivedUid by remember(state.gameDir) { mutableLongStateOf(0L) }
    val latestArrived =
        remember(state.lines, state.revision) {
            com.mistbell.tavern.v3.feature.era.ui.extractLatestArrivedPlace(state.lines)
        }
    LaunchedEffect(latestArrived) {
        val (uid, arrivedPlace) = latestArrived ?: return@LaunchedEffect
        if (uid > lastArrivedUid) {
            lastArrivedUid = uid
            stablePlace = arrivedPlace
            placeLockedByMap = !com.mistbell.tavern.v3.feature.era.ui.isMacroRegionName(arrivedPlace)
        }
    }
    var stableNocturnal by remember(state.gameDir) { mutableStateOf(false) }
    var stableSeasonCode by remember(state.gameDir) { mutableIntStateOf(1) }
    var stableWeather by remember(state.gameDir) { mutableStateOf<String?>(null) }
    var stablePortraitPack by remember(state.gameDir) { mutableStateOf<String?>(null) }
    var stablePortraitVariants by remember(state.gameDir) { mutableStateOf<List<String>>(emptyList()) }
    var manualPortraitPack by remember(state.gameDir) { mutableStateOf<String?>(null) }
    var portraitRefreshSeq by remember(state.gameDir) { mutableIntStateOf(0) }

    LaunchedEffect(hud.place, hud.period, hud.date, hud.weather) {
        val nextPlace = hud.place
        if (!nextPlace.isNullOrBlank()) {
            val isMacro = com.mistbell.tavern.v3.feature.era.ui.isMacroRegionName(nextPlace)
            if (!isMacro) {
                stablePlace = nextPlace
                placeLockedByMap = false
            } else if (!placeLockedByMap || stablePlace.isNullOrBlank()) {
                stablePlace = nextPlace
            }
        }
        if (!hud.period.isNullOrBlank()) {
            stableNocturnal = isNocturnal(hud)
        }
        if (!hud.date.isNullOrBlank()) {
            stableSeasonCode = hud.seasonCode
        }
        if (!hud.weather.isNullOrBlank()) {
            stableWeather = hud.weather
        }
    }

    val effectivePlace =
        remember(hud.place, stablePlace, placeLockedByMap) {
            val hp = hud.place
            when {
                hp.isNullOrBlank() -> stablePlace
                placeLockedByMap && !stablePlace.isNullOrBlank() &&
                    com.mistbell.tavern.v3.feature.era.ui.isMacroRegionName(hp) -> stablePlace
                else -> hp
            }
        }

    val ambientColor by
        produceState<Color?>(initialValue = null, state.gameDir, effectivePlace, stableNocturnal) {
            if (effectivePlace.isNullOrBlank() && value != null) return@produceState
            value =
                withContext(Dispatchers.IO) {
                    EraAmbient.of(EraBackgroundStore.findInGame(state.gameDir, effectivePlace, stableNocturnal))
                }
        }
    var logOpen by remember { mutableStateOf(false) }
    var galleryOpen by remember { mutableStateOf(false) }
    var manualBg by remember { mutableStateOf(EraBackgroundStore.customPath(context)) }
    val bgPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                EraBackgroundStore.importCustomImage(context, uri)?.let { path ->
                    EraBackgroundStore.setCustomPath(context, path)
                    manualBg = path
                }
            }
        }
    var menuOpen by remember { mutableStateOf(false) }
    var dockLeftX by remember { mutableFloatStateOf(0f) }
    var dockRightX by remember { mutableFloatStateOf(0f) }

    val activeNow =
        remember(state.lines, state.generation, state.awaiting, state.gameDir, state.revision, state.minValidLineUid) {
            state.activeButtons
        }
    val lastMainStageKind = remember(state.gameDir) { mutableStateOf<EraScreenKind?>(null) }
    var pendingContentCommand by remember(state.gameDir) { mutableStateOf(false) }

    val computedIntimate = remember(activeNow) { isIntimateStageButtons(activeNow) }
    val intimateForLookup =
        if (activeNow.isEmpty()) {
            lastMainStageKind.value == EraScreenKind.INTIMATE
        } else {
            computedIntimate
        }

    val allButtons =
        remember(activeNow, intimateForLookup) {
            activeNow
                .filterNot { isFontLoadFailureText(it.label) }
                .map { item ->
                    val digitsOnly = intimateForLookup && item.label.isNotEmpty() && item.label.all { it.isDigit() }
                    val csvName =
                        if (digitsOnly && item.button.isInteger) {
                            item.button.value.toLongOrNull()?.let { EraCommandNames.lookup(state.gameDir, it) }
                        } else {
                            null
                        }
                    if (csvName != null) item.copy(label = csvName) else item
                }
                .distinctBy { "${it.button.value}|${it.label}" }
        }

    val pageTabs = remember(allButtons) { allButtons.filter { isPageTab(it.label) } }
    val promptButtons =
        remember(allButtons) {
            allButtons.filter { it.label.contains("UPDATE") || it.label.startsWith("请在") }
        }
    val exitStateButtons =
        remember(allButtons) {
            allButtons.filter {
                it.label.contains("时停解除") || it.label.contains("时间停止解除") ||
                    it.label.contains("解除时停") || it.label.contains("解除时间停止") ||
                    it.label.contains("停止猥亵") || it.label.contains("结束幽会") ||
                    it.label.contains("解除推倒") || it.label.contains("离开被窝") ||
                    it.label == "放开她" || it.label == "挣脱"
            }
        }
    val dockButtons =
        remember(allButtons, intimateForLookup, gameKind) {
            val isEraOcg = gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.OCG
            val specialLabels =
                (promptButtons + exitStateButtons + pageTabs).map { it.label }.toSet()
            allButtons.filterNot {
                val v = it.button.value.trim()
                val hideLegacyMove =
                    gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.ERATW &&
                        v in setOf("400", "604")
                hideLegacyMove || isJunkCommand(it.label) || isStateToggle(it.label) || it.label in specialLabels
            }.filter { isEraOcg || tabFor(it.label, it.button.value, intimateForLookup) != null }
        }

    val isMainStageRaw =
        remember(dockButtons, allButtons, computedIntimate) {
            computedIntimate || isDailyStageButtons(dockButtons, allButtons)
        }
    val promptSetForSheet = remember(promptButtons) { promptButtons.map { it.label }.toSet() }
    val rawSheetItems =
        remember(allButtons, promptSetForSheet, isMainStageRaw) {
            if (isMainStageRaw) {
                emptyList()
            } else {
                allButtons
                    .filterNot {
                        isSheetControlNoise(it.label) ||
                            isFontLoadFailureText(it.label) ||
                            it.label in promptSetForSheet
                    }
                    .map { it.copy(label = it.label.trim().trimEnd('|', '｜', '│').trim()) }
                    .filter { it.label.isNotEmpty() }
            }
        }
    val synthesizedTextItems =
        remember(state.lines, state.minValidLineUid, state.revision, rawSheetItems, state.generation, isMainStageRaw) {
            if (isMainStageRaw) {
                emptyList()
            } else {
                synthesizePlainTextMenuItems(
                    lines = state.lines,
                    minValidLineUid = state.minValidLineUid,
                    existing = rawSheetItems,
                    generation = state.generation,
                )
            }
        }
    val scriptTreeGroups =
        remember(state.lines, state.minValidLineUid, state.revision, state.generation, isMainStageRaw) {
            if (isMainStageRaw) {
                emptyList()
            } else {
                extractScriptTreeGroups(
                    lines = state.lines,
                    minValidLineUid = state.minValidLineUid,
                    generation = state.generation,
                )
            }
        }
    val turnRichContext =
        remember(state.lines, state.minValidLineUid, state.revision, synthesizedTextItems, scriptTreeGroups, isMainStageRaw) {
            if (isMainStageRaw) {
                emptyList()
            } else {
                extractTurnRichContextLines(
                    lines = state.lines,
                    minValidLineUid = state.minValidLineUid,
                    hasSynthesizedTextItems = synthesizedTextItems.isNotEmpty(),
                    hasScriptTree = scriptTreeGroups.isNotEmpty(),
                )
            }
        }

    val ocgSceneState =
        remember(
            state.lines,
            state.minValidLineUid,
            state.revision,
            allButtons,
            dockButtons,
            state.awaiting,
            hud,
            state.gameDir,
            isEraOcg,
            lastOcgSceneState,
        ) {
            EraOcgSceneParser.resolveSceneState(
                lines = state.lines,
                minValidLineUid = state.minValidLineUid,
                allButtons = allButtons,
                dockButtons = dockButtons,
                awaiting = state.awaiting,
                hud = hud,
                gameDir = state.gameDir,
                isEraOcg = isEraOcg,
                previous = lastOcgSceneState,
            )
        }
    LaunchedEffect(
        ocgSceneState.type,
        ocgSceneState.cardReact?.sceneUid,
        ocgSceneState.morningEvent?.sceneUid,
        ocgSceneState.pushdownEvent?.sceneUid,
    ) {
        lastOcgSceneState = if (ocgSceneState.isActive) ocgSceneState else null
    }

    val screenKind =
        remember(
            allButtons,
            dockButtons,
            synthesizedTextItems,
            turnRichContext,
            hud,
            state.awaiting,
            pendingContentCommand,
            ocgSceneState.type,
        ) {
            classifyEraScreenKind(
                allButtons = allButtons,
                dockButtons = dockButtons,
                synthesizedTextItems = synthesizedTextItems,
                richContextLines = turnRichContext,
                hud = hud,
                awaiting = state.awaiting,
                pendingContentCommand = pendingContentCommand,
                ocgSceneType = ocgSceneState.type,
            )
        }

    LaunchedEffect(state.lines.lastOrNull()?.uid, autoAdvance, state.awaiting, ocgSceneState.isActive) {
        if (dialogueHistoryOpen || ocgSceneState.isActive) return@LaunchedEffect
        if (!autoAdvance || state.awaiting != null) return@LaunchedEffect
        if (state.activeButtons.isNotEmpty()) return@LaunchedEffect
        if (CombatProtocolParser.hasActiveLoadoutProtocol(state.lines)) return@LaunchedEffect
        if (CombatProtocolParser.hasActiveCombatProtocol(state.lines)) return@LaunchedEffect
        kotlinx.coroutines.delay(900)
        val shouldAdvance =
            autoAdvance &&
                state.awaiting == null &&
                state.activeButtons.isEmpty() &&
                !ocgSceneState.isActive &&
                !CombatProtocolParser.hasActiveLoadoutProtocol(state.lines) &&
                !CombatProtocolParser.hasActiveCombatProtocol(state.lines)
        if (shouldAdvance) {
            session.submitAdvance()
        }
    }

    val effectivePortraitPack =
        if (screenKind.isMainStage) {
            hud.portraitPack ?: stablePortraitPack ?: manualPortraitPack
        } else {
            stablePortraitPack ?: manualPortraitPack
        }
    val effectivePortraitVariants =
        if (screenKind.isMainStage && hud.portraitVariants.isNotEmpty()) {
            hud.portraitVariants
        } else {
            stablePortraitVariants
        }

    LaunchedEffect(hud.portraitPack, hud.portraitVariants, hud.isEmpty, screenKind) {
        if (!screenKind.isMainStage) return@LaunchedEffect
        val nextPack = hud.portraitPack
        if (!nextPack.isNullOrBlank() && nextPack != stablePortraitPack) {
            stablePortraitPack = nextPack
            manualPortraitPack = null
            EraSpriteStore.invalidatePortraitCache()
        }
        if (!hud.isEmpty && hud.portraitVariants != stablePortraitVariants) {
            stablePortraitVariants = hud.portraitVariants
            EraSpriteStore.invalidatePortraitCache()
        }
    }

    var lastDuelSnapshot by remember(state.gameDir) {
        mutableStateOf<com.mistbell.tavern.v3.feature.era.duel.EraDuelSnapshot?>(null)
    }
    val duelUiState =
        remember(
            state.lines,
            state.minValidLineUid,
            state.revision,
            allButtons,
            state.awaiting,
            screenKind,
            lastDuelSnapshot,
        ) {
            com.mistbell.tavern.v3.feature.era.duel.EraDuelProtocolParser.resolveDuelUiState(
                lines = state.lines,
                minValidLineUid = state.minValidLineUid,
                allButtons = allButtons,
                awaiting = state.awaiting,
                screenKind = screenKind,
                lastKnownSnapshot = lastDuelSnapshot,
            )
        }
    LaunchedEffect(duelUiState.active, duelUiState.snapshot?.lineUid) {
        lastDuelSnapshot = if (duelUiState.active) duelUiState.snapshot else null
    }
    LaunchedEffect(screenKind) {
        if (screenKind.isMainStage) {
            lastMainStageKind.value = screenKind
        } else if (screenKind == EraScreenKind.TITLE) {
            lastMainStageKind.value = null
            stablePlace = null
            placeLockedByMap = false
        } else if (screenKind == EraScreenKind.SAVE_LOAD) {
            stablePlace = null
            placeLockedByMap = false
        }
    }

    val titleLike = screenKind == EraScreenKind.TITLE
    val saveScreen = screenKind == EraScreenKind.SAVE_LOAD
    val moveScreen = screenKind.isMoveScreen
    val intimate =
        screenKind == EraScreenKind.INTIMATE ||
            (screenKind == EraScreenKind.LOADING && !pendingContentCommand && lastMainStageKind.value == EraScreenKind.INTIMATE)
    val dailyHub =
        screenKind == EraScreenKind.DAILY ||
            (screenKind == EraScreenKind.LOADING && !pendingContentCommand && lastMainStageKind.value == EraScreenKind.DAILY)

    val tabCenters = remember(intimate) { mutableStateMapOf<Int, Float>() }
    var tabCenterX by remember(intimate) { mutableFloatStateOf(0f) }

    var tabIndex by remember(intimate) { mutableStateOf(0) }
    var popoverPage by remember(tabIndex, intimate) { mutableStateOf(0) }
    var mapOpen by remember { mutableStateOf(false) }
    var mapAutoMoveAlreadySent by remember { mutableStateOf(false) }
    var mapClosing by remember { mutableStateOf(false) }
    var pickedMapDestination by remember { mutableStateOf(false) }
    var sheetMinimized by remember(state.generation, state.revision) { mutableStateOf(false) }
    LaunchedEffect(state.gameDir) {
        mapAutoMoveAlreadySent = false
        mapClosing = false
        pickedMapDestination = false
    }
    var companionRosterOpen by remember { mutableStateOf(false) }
    var charaPanelOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var charaPanelTarget by remember { mutableStateOf<EraCharaPanelTarget>(EraCharaPanelTarget.Player) }
    var pendingConfirmDismiss99 by remember(state.gameDir) { mutableStateOf(false) }
    var pendingDismiss99Steps by remember(state.gameDir) { mutableIntStateOf(0) }
    var pendingSwitchDismissTarget by remember(state.gameDir) { mutableStateOf<String?>(null) }
    var pendingSwitchDismissSteps by remember(state.gameDir) { mutableIntStateOf(0) }

    val uiCapabilities =
        rememberEraUiCapabilities(
            gameDir = state.gameDir,
            lines = state.lines,
            revision = state.revision,
            allButtons = allButtons,
            hud = hud,
        )
    val hasActiveLoadoutProtocol =
        remember(state.lines, state.revision) {
            CombatProtocolParser.hasActiveLoadoutProtocol(state.lines)
        }
    val loadoutBeginUid =
        remember(state.lines, state.revision, hasActiveLoadoutProtocol) {
            if (hasActiveLoadoutProtocol) latestLoadoutBeginUid(state.lines) else -1L
        }
    val loadoutHasEnd =
        remember(state.lines, state.revision, hasActiveLoadoutProtocol) {
            if (hasActiveLoadoutProtocol) hasLoadoutEndAfterBegin(state.lines) else false
        }
    val loadoutRequest =
        remember(state.lines, state.revision, hasActiveLoadoutProtocol) {
            if (hasActiveLoadoutProtocol) CombatProtocolParser.parseLoadoutRequest(state.lines) else null
        }
    var submittedLoadoutBeginUid by remember(state.gameDir) { mutableLongStateOf(-1L) }
    var pendingLoadoutInitialTab by remember(state.gameDir) { mutableStateOf(LoadoutEditorTab.WEAPON) }
    var lastSavedLoadout by remember(state.gameDir) { mutableStateOf<LoadoutState?>(null) }
    val loadoutOpen =
        hasActiveLoadoutProtocol &&
            loadoutRequest != null &&
            loadoutBeginUid >= 0L &&
            loadoutBeginUid != submittedLoadoutBeginUid
    val hasActiveCombatProtocol =
        remember(state.lines, state.revision) {
            CombatProtocolParser.hasActiveCombatProtocol(state.lines)
        }
    val combatBeginUid =
        remember(state.lines, state.revision, hasActiveCombatProtocol) {
            if (hasActiveCombatProtocol) latestCombatBeginUid(state.lines) else -1L
        }
    val combatHasEnd =
        remember(state.lines, state.revision, hasActiveCombatProtocol) {
            if (hasActiveCombatProtocol) hasCombatEndAfterBegin(state.lines) else false
        }
    val combatRequest =
        remember(state.lines, state.revision, hasActiveCombatProtocol) {
            if (hasActiveCombatProtocol) CombatProtocolParser.parseCombatRequest(state.lines) else null
        }
    var submittedCombatBeginUid by remember(state.gameDir) { mutableLongStateOf(-1L) }
    val combatOpen =
        hasActiveCombatProtocol &&
            combatRequest != null &&
            combatBeginUid >= 0L &&
            combatBeginUid != submittedCombatBeginUid
    LaunchedEffect(loadoutBeginUid) {
        if (loadoutBeginUid >= 0L && loadoutBeginUid != submittedLoadoutBeginUid) {
            lastSavedLoadout = null
        }
    }

    val collapseOverlaysForContent: () -> Unit = {
        pagedHubOpen = false
        initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE
        menuOpen = false
        mapOpen = false
        mapClosing = false
        mapAutoMoveAlreadySent = false
        inputOpen = false
        companionRosterOpen = false
        charaPanelOpen = false
        settingsOpen = false
        dialogueHistoryOpen = false
        logOpen = false
        galleryOpen = false
        sheetMinimized = false
    }

    LaunchedEffect(loadoutOpen, combatOpen) {
        if (loadoutOpen || combatOpen) {
            collapseOverlaysForContent()
        }
    }

    val openCharaPanel: (EraCharaPanelTarget) -> Unit = { target ->
        if (!loadoutOpen && !combatOpen) {
            collapseOverlaysForContent()
            charaPanelTarget = target
            charaPanelOpen = true
        }
    }

    LaunchedEffect(screenKind, state.generation, state.revision) {
        when (screenKind) {
            EraScreenKind.CONTENT,
            EraScreenKind.SETTINGS,
            EraScreenKind.SAVE_LOAD,
            EraScreenKind.TITLE,
            -> {
                collapseOverlaysForContent()
            }
            EraScreenKind.DAILY,
            EraScreenKind.INTIMATE,
            EraScreenKind.MOVE_LOCAL,
            EraScreenKind.MOVE_WORLD,
            -> {
                pendingContentCommand = false
            }
            EraScreenKind.CARD_REACT,
            EraScreenKind.MORNING_EVENT,
            EraScreenKind.PUSHDOWN_EVENT,
            -> {
                pendingContentCommand = false
                collapseOverlaysForContent()
            }
            EraScreenKind.WAIT_ADVANCE,
            EraScreenKind.LOADING,
            -> Unit
        }
    }

    LaunchedEffect(autoAdvance, state.awaiting, state.generation, state.revision, screenKind, loadoutOpen, combatOpen) {
        if (duelUiState.active || loadoutOpen || combatOpen) return@LaunchedEffect
        if (screenKind.isOcgSpecialScene) return@LaunchedEffect
        if (dialogueHistoryOpen) return@LaunchedEffect
        if (!autoAdvance) return@LaunchedEffect
        if (screenKind == EraScreenKind.CONTENT) return@LaunchedEffect
        val awaiting = state.awaiting ?: return@LaunchedEffect
        if (!awaiting.isTapToAdvance || awaiting.needsTextValue) return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        session.submitInput("")
    }

    val scope = rememberCoroutineScope()
    var shopBatchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val branchStore = remember(context) { EraBranchStore(context) }
    val chatGameKey = state.gameDir ?: game.name
    val eraChatSession =
        remember(chatGameKey) {
            EraChatSession(
                context = context,
                scope = scope,
                engineSession = session,
                branchStore = branchStore,
                gameKeyRaw = chatGameKey,
                callbacks =
                    EraChatCallbacks(
                        onStreamUpdate = { speaker, visibleText, metaTag ->
                            mainHandler.post {
                                EraDialogueBridge.upsertAiStreamReply(
                                    speaker = speaker,
                                    visibleText = visibleText,
                                    metaTag = metaTag,
                                )
                            }
                        },
                        onReplyFinished = { speaker, directive, metaTag, candidates ->
                            mainHandler.post {
                                EraDialogueBridge.upsertAiStreamReply(
                                    speaker = speaker,
                                    visibleText = directive.visibleText,
                                    metaTag = metaTag,
                                    quickCommand = candidates.firstOrNull(),
                                )
                                EraDialogueBridge.finishAiStreamReply()
                            }
                        },
                        onVisualDirective = { speaker, expression, action ->
                            mainHandler.post {
                                EraDialogueBridge.pushVisualDirective(speaker, expression, action)
                            }
                        },
                    ),
            )
        }
    val eraChatState by eraChatSession.uiState.collectAsStateWithLifecycle()
    DisposableEffect(eraChatSession) {
        onDispose { eraChatSession.close() }
    }
    LaunchedEffect(eraChatSession) {
        eraChatSession.initialize(hud.date, hud.clock)
    }

    LaunchedEffect(state.revision, screenKind) {
        val cmdLabel = pendingAutoReactCmd ?: return@LaunchedEffect
        if (!screenKind.isMainStage || state.awaiting?.acceptsInput != true) return@LaunchedEffect
        val afterUid = preCommandLineUid
        if ((state.lines.lastOrNull()?.uid ?: 0L) <= afterUid) return@LaunchedEffect
        pendingAutoReactCmd = null
        val newTurnLines =
            com.mistbell.tavern.v3.feature.era.cleanStoryLines(state.lines.filter { it.uid > afterUid })
                .map { line ->
                    line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
                }
                .filter { txt ->
                    txt.isNotEmpty() &&
                        !isEngineProtocolLine(txt) &&
                        ((txt.contains("「") && txt.contains("」")) || !txt.contains("["))
                }
        eraChatSession.onStageCommandExecuted(
            commandLabel = cmdLabel,
            engineTurnLines = newTurnLines,
            gameDir = state.gameDir,
            screenKind = screenKind,
            hud = hud,
            effectivePlace = effectivePlace,
            intimate = intimate,
            lines = state.lines,
            availableButtons = allButtons,
            summonedCards = customCards,
        )
    }

    var wasOnSaveScreen by remember(chatGameKey) { mutableStateOf(false) }
    var saveScreenIsLoadMode by remember(chatGameKey) { mutableStateOf(false) }
    var lastPickedSaveSlot by remember(chatGameKey) { mutableStateOf<Int?>(null) }
    LaunchedEffect(screenKind, hud.date, hud.clock) {
        if (screenKind == EraScreenKind.SAVE_LOAD) {
            lastSavedLoadout = null
            wasOnSaveScreen = true
            val header = extractSaveHeaderText(state.lines)
            if (header.contains("读取") || header.contains("读档") || header.contains("ロード")) {
                saveScreenIsLoadMode = true
            } else if (header.contains("保存") || header.contains("存档") || header.contains("セーブ")) {
                saveScreenIsLoadMode = false
            }
        } else if (wasOnSaveScreen && screenKind.isMainStage) {
            wasOnSaveScreen = false
            val pickedSlot = lastPickedSaveSlot
            lastPickedSaveSlot = null
            if (pickedSlot != null) {
                if (saveScreenIsLoadMode) {
                    eraChatSession.onGameLoaded(
                        saveSlot = pickedSlot,
                        observedDate = hud.date,
                        observedClock = hud.clock,
                    )
                } else {
                    eraChatSession.onGameSaved(
                        saveSlot = pickedSlot,
                        observedDate = hud.date,
                        observedClock = hud.clock,
                    )
                }
            }
        }
    }
    val mainFeatureEntries =
        remember(allButtons, intimateForLookup) {
            if (intimateForLookup) emptyList() else resolveMainFeatureEntries(allButtons)
        }
    val promotedFeatureKeys =
        remember(mainFeatureEntries) {
            mainFeatureEntries.map { "${it.button.button.value.trim()}|${it.button.label}" }.toSet()
        }
    val settingsResolvedButtons =
        remember(allButtons) {
            resolveSettingsButtons(allButtons)
        }
    val settingsManagedKeys =
        remember(settingsResolvedButtons) {
            settingsResolvedButtons.managedKeys()
        }
    val popoverDockButtons =
        remember(dockButtons, promotedFeatureKeys, settingsManagedKeys, gameKind) {
            dockButtons.filterNot { btn ->
                val key = "${btn.button.value.trim()}|${btn.label}"
                val id = btn.button.value.trim().toIntOrNull()
                key in promotedFeatureKeys ||
                    key in settingsManagedKeys ||
                    com.mistbell.tavern.v3.feature.era.ui.isMovementCommand(gameKind, id, btn.label)
            }
        }
    val quick = rememberQuickCommands()
    LaunchedEffect(Unit) {
        val cleaned = quick.filter { isCapsuleEligible(it) }
        if (cleaned.size != quick.size) {
            quick.clear()
            quick.addAll(cleaned)
            EraQuickCommands.save(context, cleaned)
        }
    }

    val tabs = remember(intimate) { if (intimate) INTIMATE_TABS else DAILY_TABS }
    val tab = tabs[tabIndex.coerceIn(0, tabs.lastIndex)]
    val menuItems =
        remember(popoverDockButtons, intimate, tabIndex, quick.toList(), gameKind) {
            val isEraOcg = gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.OCG
            val ordered =
                sortByPinnedOrder(
                    tab,
                    popoverDockButtons.filter {
                        val mapped = tabFor(it.label, it.button.value, intimate)
                        mapped == tab || (isEraOcg && mapped == null && tab == tabs.first())
                    },
                )
            val pinnedSet = quick.toSet()
            ordered.filter { it.label in pinnedSet } + ordered.filterNot { it.label in pinnedSet }
        }

    LaunchedEffect(
        hud.clock,
        hud.date,
        hud.place,
        hud.target,
        hud.characters,
        screenKind,
        titleLike,
        saveScreen,
        state.awaiting?.inputType,
    ) {
        if (titleLike) {
            enteredGame = false
        } else {
            val hasClockInfo = hud.clock != null && (hud.date != null || hud.place != null)
            val looksLikeStage =
                screenKind.isMainStage ||
                    screenKind.isMoveScreen ||
                    screenKind.isOcgSpecialScene ||
                    hud.target != null ||
                    hud.characters.isNotEmpty()
            val ready = !saveScreen && state.awaiting != null && (looksLikeStage || hasClockInfo)
            if (ready) {
                enteredGame = true
            }
        }
    }

    LaunchedEffect(enteredGame) {
        if (enteredGame) {
            EraStartupLogStore.markBootComplete()
        }
    }

    LaunchedEffect(allButtons, dailyHub, moveScreen, mapClosing) {
        if (dailyHub || !moveScreen) {
            mapClosing = false
        } else if (mapClosing) {
            delay(1200)
            if (mapClosing && !dailyHub && moveScreen) {
                val cancelBtn = allButtons.firstOrNull { it.isMapCancelOrBack() }
                if (cancelBtn != null) {
                    session.submitButton(cancelBtn.button)
                }
                mapClosing = false
            }
        }
    }

    var lastPickedCommand by remember { mutableStateOf<TurnButtonItem?>(null) }
    var lastPickedSeq by remember { mutableIntStateOf(0) }
    val openMapModal: () -> Unit = openMap@{
        if (loadoutOpen) return@openMap
        val hasEventChoices =
            allButtons.any {
                it.label.contains("保持原样") || it.label.contains("口上推荐") || it.label.contains("矛盾素质")
            }
        if (hasEventChoices || screenKind == EraScreenKind.CONTENT || screenKind == EraScreenKind.SETTINGS) {
            sheetMinimized = false
            return@openMap
        }
        mapClosing = false
        pickedMapDestination = false
        charaPanelOpen = false
        pagedHubOpen = false
        if (dailyHub && gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.ERATW) {
            mapAutoMoveAlreadySent = true
            mapAutoMoveAlreadySent = session.submitInput("99000")
        } else {
            val localMove =
                allButtons.firstOrNull {
                    val v = it.button.value.trim()
                    val l = it.label.trim()
                    v == "400" || v == "604" || l == "移动" || l == "散步"
                }
            if (dailyHub && localMove != null) {
                mapAutoMoveAlreadySent = true
                session.submitButton(localMove.button)
            } else {
                mapAutoMoveAlreadySent = false
            }
        }
        mapOpen = true
    }

    val submitCommand: (TurnButtonItem, Boolean) -> Unit = submit@{ item, fromMap ->
        val v = item.button.value.trim()
        val l = item.label
        val isLegacyMapEntry =
            !fromMap &&
                dailyHub &&
                gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.ERATW
        if (isLegacyMapEntry && v in setOf("400", "405", "604")) {
            openMapModal()
            return@submit
        }
        if (fromMap && !item.isMapCancelOrBack() && v != "29999") {
            pickedMapDestination = true
        }
        val isTapContinueItem = v.isEmpty() && state.awaiting?.isTapToAdvance == true
        if (isTapContinueItem) {
            pendingContentCommand = false
            session.submitInput("")
        } else {
            val idInt = v.toIntOrNull()
            val isProtocolInfoCmd = fromMap && idInt in setOf(29992, 29993)
            val isProtocolMapCmd =
                fromMap &&
                    !isProtocolInfoCmd &&
                    (l.startsWith("@MBMAP|") || (idInt != null && idInt in 10001..29999))
            val opensContent =
                isProtocolInfoCmd || (!isProtocolMapCmd && isContentOpeningCommand(item, fromMap = fromMap))
            val isMoveTrigger =
                com.mistbell.tavern.v3.feature.era.ui.isMovementCommand(
                    gameKind,
                    v.toIntOrNull(),
                    l,
                )
            if (opensContent) {
                pendingContentCommand = true
                collapseOverlaysForContent()
            } else if (!fromMap && !isPureInlineToggle(item)) {
                pendingContentCommand = false
            }
            if (!fromMap && dailyHub && !mapOpen && isMoveTrigger && state.gameDir != null) {
                mapClosing = false
                pickedMapDestination = false
                mapAutoMoveAlreadySent = true
                mapOpen = true
            }
            if (!fromMap && (dailyHub || intimate)) {
                lastPickedCommand = item
                lastPickedSeq++
                com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.recordCommand(
                    clock = hud.clock,
                    targetName = hud.target?.name,
                    commandLabel = l,
                    commandValue = v,
                )
                val isSystemOrSwitch =
                    opensContent ||
                        isMoveTrigger ||
                        isPureInlineToggle(item) ||
                        (idInt != null && (idInt in 1000..1999 || idInt in 4000..4999 || idInt >= 10000))
                if (!isSystemOrSwitch) {
                    preCommandLineUid = state.lines.lastOrNull()?.uid ?: 0L
                    pendingAutoReactCmd = l
                }
            }
            val isNavBackLabel = l.contains("返回") || l.contains("退出") || l.contains("取消") || l.contains("完成")
            val inPortraitSettings =
                screenKind == EraScreenKind.SETTINGS && !isNavBackLabel && isPortraitContextLines(turnRichContext)
            if ((!isNavBackLabel && isPortraitSwitchCommand(l)) || inPortraitSettings) {
                val pickedPack = extractPortraitPackFromAction(l)
                if (pickedPack == PORTRAIT_PACK_RESET_SENTINEL) {
                    manualPortraitPack = null
                    stablePortraitPack = null
                } else if (pickedPack != null) {
                    manualPortraitPack = pickedPack
                }
                com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore.invalidatePortraitCache()
                portraitRefreshSeq++
            }
            session.submitButton(item.button)
            menuOpen = false
        }
    }
    val pick: (TurnButtonItem) -> Unit = { item -> submitCommand(item, false) }

    val hasAnyCompanion = hud.companions.isNotEmpty()
    val targetIsCompanion =
        remember(hud.target?.name, hud.companions) {
            val tName = hud.target?.name?.trim().orEmpty()
            tName.isNotEmpty() && hud.companions.any { isSameCharacterName(tName, it.name) }
        }
    val companionDismissBtn =
        remember(allButtons, targetIsCompanion, hasAnyCompanion) {
            val dismissKeywords =
                listOf(
                    "解除同行", "同行解除", "停止同行", "结束同行", "解散同行", "取消同行", "不再同行",
                    "同行終了", "同行中止", "連れ出し解除", "独自行动", "単独行動",
                    "分别", "分別", "道别", "道別", "别离", "別れる", "解散",
                )
            allButtons.firstOrNull { btn ->
                val l = btn.label.trim()
                !l.contains("被窝") && !l.contains("房间") && !l.contains("地图") &&
                    dismissKeywords.any { l.contains(it) }
            } ?: if (targetIsCompanion || hasAnyCompanion) {
                allButtons.firstOrNull {
                    it.button.value.trim() in setOf("302", "351") || it.label.contains("带出去") || it.label.contains("同行")
                }
            } else {
                null
            }
        }
    val companionInviteBtn =
        remember(allButtons, targetIsCompanion, hasAnyCompanion) {
            if (targetIsCompanion || hasAnyCompanion) {
                null
            } else {
                allButtons.firstOrNull {
                    it.button.value.trim() == "351" ||
                        (it.button.value.trim() == "302" && it.label.contains("同行")) ||
                        it.label.contains("同行") ||
                        it.label.contains("带出去")
                }
            }
        }
    val dateActionBtn =
        remember(allButtons) {
            allButtons.firstOrNull {
                val v = it.button.value.trim()
                val l = it.label.trim()
                v == "992" || v == "303" ||
                    l.contains("邀请去约会") || l.contains("邀请约会") ||
                    l == "约会" || l == "約会" || l.contains("デート")
            }
        }
    val findCharacterSwitchButton: (EraCharacter) -> TurnButtonItem? = { ch ->
        val cleanTarget = EraSpriteStore.cleanCharacterName(ch.name)
        val nameMatched =
            allButtons.filter { btn ->
                val cl = EraSpriteStore.cleanCharacterName(btn.label)
                cl.isNotEmpty() && !cl.any { it in "<>＜＞" } &&
                    isSameCharacterName(cleanTarget, cl)
            }
        nameMatched.firstOrNull { btn ->
            val id = btn.button.value.trim().toIntOrNull()
            id != null && (id in 1001..1999 || id in 4001..4999)
        } ?: nameMatched.firstOrNull()
    }

    LaunchedEffect(pendingConfirmDismiss99, allButtons, state.generation, state.revision, screenKind) {
        if (!pendingConfirmDismiss99) return@LaunchedEffect
        val dismiss99Btn =
            allButtons.firstOrNull { btn ->
                val v = btn.button.value.trim()
                val l = btn.label.trim()
                (v == "99" && (l.contains("解除") || l.contains("同行"))) ||
                    l == "同行解除" || l == "解除同行"
            }
        if (dismiss99Btn != null) {
            pendingConfirmDismiss99 = false
            pendingDismiss99Steps = 0
            pick(dismiss99Btn)
            return@LaunchedEffect
        }
        pendingDismiss99Steps++
        if (pendingDismiss99Steps >= 2 || (screenKind == EraScreenKind.DAILY && hud.companions.isEmpty())) {
            pendingConfirmDismiss99 = false
            pendingDismiss99Steps = 0
        }
    }

    LaunchedEffect(
        pendingSwitchDismissTarget,
        allButtons,
        hud.target?.name,
        state.generation,
        state.revision,
        screenKind,
    ) {
        val target = pendingSwitchDismissTarget ?: return@LaunchedEffect
        if (!screenKind.isMainStage && screenKind != EraScreenKind.LOADING) {
            pendingSwitchDismissTarget = null
            pendingSwitchDismissSteps = 0
            return@LaunchedEffect
        }
        val curTarget = hud.target?.name?.trim().orEmpty()
        if (curTarget.isNotEmpty() && isSameCharacterName(curTarget, target)) {
            val realBtn = companionDismissBtn
            pendingSwitchDismissTarget = null
            pendingSwitchDismissSteps = 0
            if (realBtn != null) {
                if (realBtn.button.value.trim() == "351" && hud.companions.size <= 1) {
                    pendingConfirmDismiss99 = true
                    pendingDismiss99Steps = 0
                }
                pick(realBtn)
            }
        } else {
            pendingSwitchDismissSteps++
            if (pendingSwitchDismissSteps >= 2) {
                pendingSwitchDismissTarget = null
                pendingSwitchDismissSteps = 0
            }
        }
    }

    val showDock =
        !saveScreen && !titleLike && !loadoutOpen && !combatOpen &&
            (dailyHub || intimate) &&
            state.awaiting?.isTapToAdvance != true
    val showAdaptiveSheet =
        (
            screenKind == EraScreenKind.TITLE ||
                screenKind == EraScreenKind.SETTINGS ||
                screenKind == EraScreenKind.CONTENT ||
                screenKind.isMoveScreen
        ) &&
            !loadoutOpen && !combatOpen && !mapOpen && !mapClosing && !pagedHubOpen && !charaPanelOpen && !settingsOpen

    val saveModeItems = remember(allButtons) { allButtons.filter { it.label.isSaveModeTab() } }
    val saveExitItem = remember(allButtons) { allButtons.firstOrNull { it.label.isSaveExit() } }
    val savePageNavItems =
        remember(allButtons) {
            allButtons.filter { it.label.isSavePageArrow() && !it.label.isSaveExit() }
        }
    val slotItems =
        remember(allButtons) {
            allButtons.filterNot { it.label.isSaveNav() }
        }
    val hasSaveSlots = slotItems.isNotEmpty() || savePageNavItems.isNotEmpty()
    val hasSaveEntries = hasSaveSlots || saveExitItem != null

    LaunchedEffect(mapOpen, titleLike, saveScreen) {
        if (mapOpen && (titleLike || saveScreen)) {
            mapOpen = false
        }
    }

    BackHandler {
        when {
            duelUiState.active -> {
                when (val ov = duelUiState.overlay) {
                    is com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.CardInspector ->
                        ov.detail.backButton?.let(pick) ?: session.submitInput("100")
                    is com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.AttackTarget ->
                        ov.state.cancelButton?.let(pick) ?: session.submitInput("9999")
                    is com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.ChoiceModal ->
                        ov.navItems.lastOrNull()?.let(pick)
                    is com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.ChainPrompt ->
                        ov.state.confirmButton?.let(pick) ?: session.submitInput("9999")
                    is com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.NarrationWait ->
                        session.submitInput("")
                    com.mistbell.tavern.v3.feature.era.duel.EraDuelUiOverlay.None -> Unit
                }
            }
            screenKind.isOcgSpecialScene -> {
                when {
                    dialogueHistoryOpen -> dialogueHistoryOpen = false
                    screenKind == EraScreenKind.CARD_REACT && ocgSceneState.cardReact?.returnToDuelButton != null ->
                        pick(ocgSceneState.cardReact.returnToDuelButton)
                    state.awaiting?.isTapToAdvance == true && allButtons.isEmpty() ->
                        session.submitInput("")
                    else -> Unit
                }
            }
            loadoutOpen -> {
                val sent = session.submitInput(CombatProtocolParser.encodeLoadoutCancel())
                if (sent) {
                    submittedLoadoutBeginUid = loadoutBeginUid
                    pendingLoadoutInitialTab = LoadoutEditorTab.WEAPON
                }
            }
            combatOpen -> {
                val isDummy = combatRequest?.mode.equals("DUMMY", ignoreCase = true)
                val outcomeTag = if (isDummy) "DUMMY" else "RETREAT"
                val summary = if (isDummy) "已提前结束测伤" else "已战术撤离"
                val fallback =
                    "RESULT|$outcomeTag|MAX_DMG=0|MAX_DPS=0|MAX_CRIT=0|TICKS=0|CRYSTAL=0|DROPS=|SUMMARY=$summary"
                if (session.submitInput(fallback)) {
                    submittedCombatBeginUid = combatBeginUid
                }
            }
            dialogueHistoryOpen -> dialogueHistoryOpen = false
            logOpen -> logOpen = false
            galleryOpen -> galleryOpen = false
            settingsOpen -> settingsOpen = false
            charaPanelOpen -> charaPanelOpen = false
            companionRosterOpen -> companionRosterOpen = false
            saveScreen && saveExitItem != null -> pick(saveExitItem)
            mapOpen -> {
                if (moveScreen) {
                    mapClosing = true
                    allButtons.firstOrNull { it.isMapCancelOrBack() }?.let { submitCommand(it, true) }
                }
                mapOpen = false
                mapAutoMoveAlreadySent = false
            }
            pagedHubOpen -> {
                if (moveScreen) {
                    mapClosing = true
                    allButtons.firstOrNull { it.isMapCancelOrBack() }?.let { submitCommand(it, true) }
                }
                pagedHubOpen = false
                initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE
            }
            showAdaptiveSheet && !sheetMinimized -> {
                sheetMinimized = true
            }
            inputOpen -> inputOpen = false
            menuOpen -> menuOpen = false
            else -> onBack()
        }
    }

    val spokenEngineLines =
        remember(state.lines, state.revision) {
            extractSpokenDialogueLines(state.lines)
        }
    val kojoStoryLines =
        remember(state.lines, state.revision) {
            extractKojoStoryLines(state.lines)
        }
    val bridgeMessages = EraDialogueBridge.messages
    val bridgeUpdateMs = EraDialogueBridge.lastUpdatedAtMs
    val lastSpokenUid = kojoStoryLines.lastOrNull()?.uid ?: spokenEngineLines.lastOrNull()?.uid ?: 0L
    var lastEngineStoryMs by remember(state.gameDir) { mutableLongStateOf(0L) }
    LaunchedEffect(lastSpokenUid) {
        if (lastSpokenUid > 0L) {
            lastEngineStoryMs = System.currentTimeMillis()
        }
    }
    val preferEngineStory = kojoStoryLines.isNotEmpty() && lastEngineStoryMs >= bridgeUpdateMs

    var dialogueActive by remember { mutableStateOf(true) }
    var manualWakeTimeMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lastSpokenUid, bridgeUpdateMs, manualWakeTimeMs) {
        dialogueActive = true
        delay(3500)
        dialogueActive = false
    }
    val dialogueAlpha by animateFloatAsState(
        targetValue = if (dialogueActive) 0.98f else 0.58f,
        animationSpec = tween(durationMillis = 650),
        label = "dialogueFade",
    )

    LaunchedEffect(screenKind, showDock, saveScreen, dockButtons.size) {
        EraTrace.mark("play:route kind=$screenKind dock=$showDock save=$saveScreen buttons=${dockButtons.size}")
    }
    if (duelUiState.active && duelUiState.snapshot != null) {
        EraStigmaTheme {
            Box(modifier = Modifier.fillMaxSize()) {
                com.mistbell.tavern.v3.feature.era.duel.EraDuelBoardScreen(
                    duelState = duelUiState,
                    allButtons = allButtons,
                    rawLines = state.lines,
                    generation = state.generation,
                    gameDir = state.gameDir,
                    isLandscape = isLandscape,
                    onPickButton = pick,
                    onPickInlineButton = { btn -> session.submitButton(btn) },
                    onRawCommand = { value -> session.submitInput(value) },
                    onTapAdvance = { session.submitInput("") },
                    revision = state.revision,
                    isAwaitingInput = state.awaiting != null,
                )
                state.error?.let { message ->
                    Box(modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp)) {
                        EraErrorBanner(message = message, onRetry = { session.retry(game) })
                    }
                }
            }
        }
        return
    }
    if (screenKind.isOcgSpecialScene && ocgSceneState.isActive) {
        EraStigmaTheme {
            Box(modifier = Modifier.fillMaxSize()) {
                when (screenKind) {
                    EraScreenKind.CARD_REACT -> {
                        ocgSceneState.cardReact?.let { reactState ->
                            EraMonsterTouchScreen(
                                state = reactState,
                                rawTailLines = ocgSceneState.rawTailLines,
                                generation = state.generation,
                                gameDir = state.gameDir,
                                isLandscape = isLandscape,
                                onPickButton = pick,
                                onPickInlineButton = { btn -> session.submitButton(btn) },
                                onTapAdvance = { session.submitInput("") },
                                onOpenDialogueHistory = { dialogueHistoryOpen = true },
                            )
                        }
                    }
                    EraScreenKind.MORNING_EVENT -> {
                        ocgSceneState.morningEvent?.let { morningState ->
                            EraMorningEventScreen(
                                state = morningState,
                                rawTailLines = ocgSceneState.rawTailLines,
                                generation = state.generation,
                                gameDir = state.gameDir,
                                isLandscape = isLandscape,
                                onPickButton = pick,
                                onPickInlineButton = { btn -> session.submitButton(btn) },
                                onTapAdvance = { session.submitInput("") },
                                onOpenDialogueHistory = { dialogueHistoryOpen = true },
                            )
                        }
                    }
                    EraScreenKind.PUSHDOWN_EVENT -> {
                        ocgSceneState.pushdownEvent?.let { pushdownState ->
                            EraPushdownEventScreen(
                                state = pushdownState,
                                rawTailLines = ocgSceneState.rawTailLines,
                                generation = state.generation,
                                gameDir = state.gameDir,
                                isLandscape = isLandscape,
                                onPickButton = pick,
                                onPickInlineButton = { btn -> session.submitButton(btn) },
                                onTapAdvance = { session.submitInput("") },
                                onOpenDialogueHistory = { dialogueHistoryOpen = true },
                            )
                        }
                    }
                    else -> Unit
                }

                if (dialogueHistoryOpen) {
                    val activeSceneName =
                        ocgSceneState.cardReact?.charaName
                            ?: ocgSceneState.morningEvent?.charaName
                            ?: ocgSceneState.pushdownEvent?.charaName
                    val sceneMembers =
                        remember(activeSceneName, state.gameDir) {
                            val clean = EraSpriteStore.cleanCharacterName(activeSceneName)
                            if (clean.isEmpty()) {
                                emptyList()
                            } else {
                                val cid = EraCharaTable.idFor(state.gameDir, clean)
                                listOf(
                                    EraDrawerMember(
                                        id = if (cid != null && cid > 0) "chara:$cid" else "name:$clean",
                                        name = clean,
                                        isCompanion = true,
                                    ),
                                )
                            }
                        }
                    EraChatDrawer(
                        uiState = eraChatState,
                        members = sceneMembers,
                        spokenEngineLines = spokenEngineLines,
                        allowsAiActions = screenKind.allowsAiActions,
                        isLandscape = isLandscape,
                        onSelectSpeaker = { eraChatSession.selectSpeaker(it) },
                        onSend = { text ->
                            EraDialogueBridge.pushPlayerLine(text)
                            eraChatSession.sendUserMessage(
                                playerText = text,
                                gameDir = state.gameDir,
                                screenKind = screenKind,
                                hud = hud,
                                effectivePlace = effectivePlace,
                                intimate = true,
                                lines = state.lines,
                                availableButtons = allButtons,
                                summonedCards = customCards,
                            )
                        },
                        onTriggerNextSpeaker = {
                            eraChatSession.triggerNextSpeaker(
                                gameDir = state.gameDir,
                                screenKind = screenKind,
                                hud = hud,
                                effectivePlace = effectivePlace,
                                intimate = true,
                                lines = state.lines,
                                availableButtons = allButtons,
                                summonedCards = customCards,
                            )
                        },
                        onStop = { eraChatSession.cancel() },
                        onToggleAiActions = { eraChatSession.toggleAiActions(it) },
                        onPickCommand = { cmd ->
                            dialogueHistoryOpen = false
                            pick(cmd)
                        },
                        onClearBranch = {
                            EraDialogueBridge.clear()
                            eraChatSession.clearCurrentBranch()
                        },
                        onClose = { dialogueHistoryOpen = false },
                        onToggleAutoReact = { eraChatSession.toggleAutoReactToStageCommands(it) },
                        onToggleKojo = { eraChatSession.toggleKojoEnabled(it) },
                        onCycleBudgetTier = { eraChatSession.cycleBudgetTier() },
                        onCycleReplyLength = { eraChatSession.cycleReplyLengthPreset() },
                        onRequestPromptPreview = {
                            eraChatSession.refreshLivePromptPreview(
                                gameDir = state.gameDir,
                                screenKind = screenKind,
                                hud = hud,
                                effectivePlace = effectivePlace,
                                intimate = true,
                                lines = state.lines,
                                availableButtons = allButtons,
                                summonedCards = customCards,
                            )
                        },
                    )
                }

                state.error?.let { message ->
                    Box(modifier = Modifier.align(Alignment.Center).padding(horizontal = 24.dp)) {
                        EraErrorBanner(message = message, onRetry = { session.retry(game) })
                    }
                }
            }
        }
        return
    }
    val hideMainStageChrome =
        combatOpen ||
            loadoutOpen ||
            charaPanelOpen ||
            mapOpen ||
            (showAdaptiveSheet && !sheetMinimized) ||
            (saveScreen && hasSaveEntries)
    val blurStageBackdrop =
        hideMainStageChrome ||
            pagedHubOpen ||
            settingsOpen ||
            companionRosterOpen ||
            dialogueHistoryOpen ||
            galleryOpen ||
            logOpen
    EraStigmaTheme {
        Box(modifier = Modifier.fillMaxSize().background(bgColor)) {
            remember(state.gameDir) { EraTrace.mark("play:stage dir=${state.gameDir}") }

            val summonedNames = customCards.filter { it.summoned && it.accompanyInRoom }.map { it.name }
            val stageReady = enteredGame && !titleLike && !saveScreen
            val anyOverlayOpen =
                blurStageBackdrop || menuOpen || inputOpen || !showDock

            // 1. 底层实景舞台：打开任意全屏页或弹层时柔和虚化，托起前景半透明磨砂玻璃
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .stigmaBackdropBlur(enabled = blurStageBackdrop, radius = 18.dp),
            ) {
                // 1) 先画游戏内置背景兜底，再画玩家自定义背景覆盖
                if (stageReady && manualBg == null) {
                    com.mistbell.tavern.v3.feature.era.ui.EraStageBackground(
                        gameDir = state.gameDir,
                        place = effectivePlace,
                        seasonCode = stableSeasonCode,
                        nocturnal = stableNocturnal,
                        weather = stableWeather,
                    )
                }
                EraCustomBackground(
                    scene = effectivePlace,
                    nocturnal = stableNocturnal,
                    refreshKey = 0,
                    gameDir = state.gameDir,
                    manualPath = manualBg,
                )
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(StigmaBrushes.StageOverlayScrim),
                )
                if (stageReady) {
                    com.mistbell.tavern.v3.feature.era.ui.EraMultiStageSprites(
                        gameDir = state.gameDir,
                        lines = state.lines,
                        hudName = hud.target?.name ?: hud.characters.firstOrNull()?.name,
                        hud = hud,
                        effectivePlace = effectivePlace,
                        summonedCards = customCards,
                        gameReady = stageReady,
                        portraitPack = effectivePortraitPack,
                        portraitVariants = effectivePortraitVariants,
                        portraitRevision = portraitRefreshSeq,
                        freezeStage = !screenKind.isMainStage || blurStageBackdrop,
                        touchEnabled = showDock && !anyOverlayOpen,
                        isLandscape = isLandscape,
                        intimate = intimate,
                        ambient = ambientColor,
                        availableButtons = if (showDock) dockButtons else emptyList(),
                        allButtons = allButtons,
                        lastPickedCommand = lastPickedCommand,
                        lastPickedSeq = lastPickedSeq,
                        onPickCommand = pick,
                        onSaveCustomCardState = { card, st ->
                            val nextCard =
                                card.copy(
                                    save =
                                        card.save.copy(
                                            favor = card.save.favor + 1,
                                            clothingTag = st.clothingState.spriteTag,
                                        ),
                                )
                            customCards = customCards.map { if (it.id == nextCard.id) nextCard else it }
                            scope.launch(Dispatchers.IO) {
                                com.mistbell.tavern.v3.feature.era.EraCustomCharaStore.saveCard(
                                    context,
                                    state.gameDir ?: game.name,
                                    nextCard,
                                )
                            }
                        },
                    )
                }
            }

            val tapContinue =
                !hideMainStageChrome &&
                    state.awaiting?.isTapToAdvance == true &&
                    dockButtons.isEmpty()
            if (tapContinue) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { session.submitInput("") },
                )
            }

            if (!hideMainStageChrome) {
                if (stageReady && summonedNames.isNotEmpty()) {
                    Row(
                        modifier =
                            Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 24.dp, top = 150.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        summonedNames.take(2).forEach { n ->
                            Surface(
                                shape = StigmaShape.Pill,
                                color = StigmaPalette.GlassSoft,
                                border = BorderStroke(0.8.dp, StigmaPalette.EmeraldBorder),
                            ) {
                                Text(
                                    text = "✦ $n",
                                    color = StigmaPalette.Emerald,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                if (showDock && !mapOpen && !saveScreen) {
                    val talk =
                        allButtons.firstOrNull {
                            it.button.value.trim() == "300" || it.label == "会话" || it.label == "聊天"
                        }
                    val intimateEntry =
                        allButtons.firstOrNull {
                            val v = it.button.value.trim()
                            v in setOf("350", "354", "356") ||
                                it.label.contains("推倒") || it.label.contains("阴暗处") ||
                                it.label.contains("被窝") || it.label.contains("抱住") || it.label.contains("陪睡")
                        }
                    EraSideRails(
                        intimate = intimate,
                        talk = talk,
                        intimateEntry = intimateEntry,
                        exitIntimate = exitStateButtons.firstOrNull(),
                        onPick = pick,
                    )
                }

                Column(
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color(0x990A0916),
                                        Color(0x330A0916),
                                        Color.Transparent,
                                    ),
                                ),
                            )
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(
                                    WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
                                ),
                            )
                            .displayCutoutPadding(),
                ) {
                    val stageCharacters =
                        remember(hud.characters, hud.target) {
                            val list = ArrayList<EraCharacter>(hud.characters.size + 1)
                            list.addAll(hud.characters)
                            val t = hud.target
                            if (t != null && list.none { isSameCharacterName(it.name, t.name) }) {
                                list.add(0, EraCharacter(name = t.name, favor = t.favor))
                            }
                            list
                        }
                    EraStatusBar(
                        hud =
                            if (effectivePlace != null && hud.place != effectivePlace) {
                                hud.copy(place = effectivePlace)
                            } else {
                                hud
                            },
                        statusText = state.statusText,
                        connected = state.connected,
                        onOpenLog = {
                            charaPanelOpen = false
                            logOpen = true
                        },
                        onPickBackground = {
                            charaPanelOpen = false
                            galleryOpen = true
                        },
                        onOpenPlace = openMapModal,
                        onOpenStatus = {
                            collapseOverlaysForContent()
                            initialHubPage = null
                            initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE
                            pagedHubOpen = true
                        },
                        onOpenPlayerPanel = { openCharaPanel(EraCharaPanelTarget.Player) },
                        onOpenSettings = {
                            collapseOverlaysForContent()
                            settingsOpen = true
                        },
                        autoAdvance = autoAdvance,
                        onToggleAuto = { autoAdvance = !autoAdvance },
                        intimate = intimate,
                        capabilities = uiCapabilities,
                        gameDir = state.gameDir,
                    )
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(0.65.dp)
                                .background(StigmaBrushes.GoldRule),
                    )
                    if (stageReady && (stageCharacters.isNotEmpty() || hud.companions.isNotEmpty())) {
                        EraCharacterBar(
                            characters = stageCharacters,
                            currentTargetName = hud.target?.name,
                            onPickCharacter = { ch ->
                                val currentTarget = hud.target?.name?.trim().orEmpty()
                                val alreadyTarget =
                                    currentTarget.isNotEmpty() && isSameCharacterName(currentTarget, ch.name)
                                if (!alreadyTarget) {
                                    findCharacterSwitchButton(ch)?.let(pick)
                                }
                            },
                            onOpenCompanions = {
                                charaPanelOpen = false
                                companionRosterOpen = true
                            },
                        )
                    }
                }
            }

            val hasAnyDialogue =
                kojoStoryLines.isNotEmpty() || spokenEngineLines.isNotEmpty() || bridgeMessages.isNotEmpty()
            val dialogueVisible =
                !hideMainStageChrome &&
                    stageReady &&
                    hasAnyDialogue &&
                    !dialogueHistoryOpen &&
                    !settingsOpen
            val latestBridgeMsg = bridgeMessages.lastOrNull()
            // 竖屏底部操作胶囊占高，确保对话框独立停靠在胶囊正上方零重叠
            val portraitDockClearance =
                when {
                    !showDock -> 14.dp
                    mainFeatureEntries.isNotEmpty() -> 114.dp
                    else -> 66.dp
                }
            if (dialogueVisible) {
                val dialogueBoxModifier =
                    if (isLandscape) {
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 16.dp, bottom = 12.dp)
                            .width(372.dp)
                            .height(108.dp)
                    } else {
                        Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                            .padding(start = 12.dp, end = 12.dp, bottom = portraitDockClearance)
                            .fillMaxWidth()
                            .height(108.dp)
                    }
                Box(
                    modifier =
                        dialogueBoxModifier
                            .alpha(dialogueAlpha)
                            .stigmaFrostedGlass(
                                shape = StigmaShape.CardSmall,
                                backgroundBrush = StigmaBrushes.FrostedFloat,
                                borderBrush =
                                    Brush.horizontalGradient(
                                        listOf(
                                            StigmaPalette.StigmaGoldBorder,
                                            StigmaPalette.StarlightBorder,
                                            Color.Transparent,
                                        ),
                                    ),
                                borderWidth = 0.8.dp,
                                accentRim = StigmaPalette.StigmaGoldBright,
                            )
                            .stigmaShimmerSweep(
                                enabled = dialogueActive,
                                durationMillis = 5200,
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                manualWakeTimeMs = System.currentTimeMillis()
                                if (tapContinue && !autoAdvance) {
                                    session.submitInput("")
                                } else {
                                    dialogueDrawerTab =
                                        if (preferEngineStory) {
                                            com.mistbell.tavern.v3.feature.era.ui.EraDrawerTab.KOJO_STORY
                                        } else {
                                            com.mistbell.tavern.v3.feature.era.ui.EraDrawerTab.AI_GROUP
                                        }
                                    dialogueHistoryOpen = true
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    EraIsolatedDialogueBox(
                        spokenLines = spokenEngineLines,
                        kojoStoryLines = kojoStoryLines,
                        bridgeMessages = bridgeMessages,
                        latestBridgeMsg = latestBridgeMsg,
                        preferEngineStory = preferEngineStory,
                        onQuickCommand = { cmd -> pick(cmd) },
                        onOpenKojo = {
                            manualWakeTimeMs = System.currentTimeMillis()
                            dialogueDrawerTab = com.mistbell.tavern.v3.feature.era.ui.EraDrawerTab.KOJO_STORY
                            dialogueHistoryOpen = true
                        },
                        onOpenHistory = {
                            manualWakeTimeMs = System.currentTimeMillis()
                            dialogueDrawerTab = com.mistbell.tavern.v3.feature.era.ui.EraDrawerTab.AI_GROUP
                            dialogueHistoryOpen = true
                        },
                    )
                }
            }

            if (tapContinue) {
                Text(
                    text = "✦ 点击屏幕继续 ▸",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 12.sp,
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                            .padding(
                                bottom =
                                    if (isLandscape) {
                                        128.dp
                                    } else if (dialogueVisible) {
                                        portraitDockClearance + 104.dp
                                    } else {
                                        128.dp
                                    },
                            )
                            .clip(StigmaShape.Pill)
                            .background(StigmaPalette.GlassTop)
                            .border(0.75.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Pill)
                            .padding(horizontal = 15.dp, vertical = 6.dp),
                )
            }

            state.error?.let { message ->
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
                ) {
                    EraErrorBanner(message = message, onRetry = { session.retry(game) })
                }
            }

            if (!hideMainStageChrome && showDock) {
                val latestActionLog =
                    remember(state.lines, state.minValidLineUid, state.revision) {
                        val turnLines =
                            if (state.minValidLineUid > 0L) {
                                state.lines.filter { it.uid > state.minValidLineUid }
                            } else {
                                state.lines.takeLast(30)
                            }
                        turnLines
                            .map { line ->
                                line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
                            }
                            .lastOrNull { it.startsWith("▸") }
                    }
                var dismissedActionKey by remember { mutableStateOf<String?>(null) }
                val actionToastKey =
                    if (!latestActionLog.isNullOrBlank()) "${state.revision}|$latestActionLog" else null
                LaunchedEffect(actionToastKey) {
                    val key = actionToastKey ?: return@LaunchedEffect
                    delay(2600L)
                    dismissedActionKey = key
                }
                if (actionToastKey != null && dismissedActionKey != actionToastKey && latestActionLog != null) {
                    val isWarn =
                        latestActionLog.contains("不足") ||
                            latestActionLog.contains("无法") ||
                            latestActionLog.contains("失败")
                    StigmaFloatingToast(
                        message = latestActionLog.removePrefix("▸").trim(),
                        accent = if (isWarn) StigmaPalette.Crimson else StigmaPalette.StigmaGoldBright,
                        onDismiss = { dismissedActionKey = actionToastKey },
                        modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 54.dp, start = 16.dp, end = 16.dp)
                                .widthIn(max = 540.dp),
                    )
                }
            }

            if (showDock) {
                val dockContainerMod =
                    if (isLandscape) {
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 14.dp, bottom = 10.dp)
                    } else {
                        Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    }
                Column(
                    modifier =
                        dockContainerMod
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {}
                            .onGloballyPositioned { coords ->
                                val bounds = coords.boundsInWindow()
                                dockLeftX = bounds.left
                                dockRightX = bounds.right
                            },
                    horizontalAlignment = if (isLandscape) Alignment.End else Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val awaiting = state.awaiting
                    if (menuOpen) {
                        val density = LocalDensity.current
                        val pages = ((menuItems.size + 7) / 8).coerceAtLeast(1)
                        val safePage = popoverPage.coerceIn(0, pages - 1)
                        val visible = (menuItems.size - safePage * 8).coerceIn(1, 8)
                        val cols = minOf(4, visible)
                        val popWidthDp =
                            maxOf(
                                if (menuItems.isEmpty() || pages > 1) 120 else 0,
                                cols * 44 + (cols - 1).coerceAtLeast(0) * 7,
                            ).dp
                        val popWidth = with(density) { popWidthDp.toPx() }
                        val unshiftedLeft = dockRightX - popWidth
                        val minLeft = minOf(dockLeftX, unshiftedLeft)
                        val anchor = tabCenters[tabIndex] ?: if (tabCenterX > 0f) tabCenterX else dockRightX
                        val left = (anchor - popWidth / 2f).coerceIn(minLeft, unshiftedLeft)
                        val shift = if (isLandscape) left - unshiftedLeft else 0f
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(modifier = Modifier.offset { IntOffset(shift.roundToInt(), 0) }) {
                                EraDockPopover(
                                    modifier = Modifier.width(popWidthDp),
                                    tab = tab,
                                    items = menuItems,
                                    pinned = quick,
                                    page = popoverPage,
                                    onPage = { popoverPage = it },
                                    onPick = pick,
                                    onPin = { item ->
                                        if (isCapsuleEligible(item.label)) toggleQuickCommand(context, quick, item.label)
                                    },
                                    onClose = { menuOpen = false },
                                )
                            }
                            Canvas(
                                modifier =
                                    Modifier
                                        .width(popWidthDp)
                                        .height(5.dp)
                                        .offset { IntOffset(shift.roundToInt(), 0) },
                            ) {
                                val x =
                                    if (isLandscape) {
                                        (anchor - left).coerceIn(8.dp.toPx(), size.width - 8.dp.toPx())
                                    } else {
                                        size.width * 0.5f
                                    }
                                val path =
                                    androidx.compose.ui.graphics.Path().apply {
                                        moveTo(x - 6.dp.toPx(), 0f)
                                        lineTo(x + 6.dp.toPx(), 0f)
                                        lineTo(x, size.height)
                                        close()
                                    }
                                drawPath(path, tab.accent.copy(alpha = 0.8f))
                            }
                        }
                    }
                    if (awaiting?.isTapToAdvance == true && !autoAdvance) {
                        StigmaButton(
                            label = "继续 ▸",
                            onClick = { session.submitInput("") },
                            style = StigmaButtonStyle.Gold,
                            compact = true,
                            shape = StigmaShape.Pill,
                        )
                    }
                    exitStateButtons.forEach { item ->
                        val exitInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier =
                                Modifier
                                    .stigmaPressScale(interactionSource = exitInteraction, pressedScale = 0.94f)
                                    .clip(StigmaShape.Pill)
                                    .background(StigmaPalette.CrimsonSoft)
                                    .border(0.75.dp, StigmaPalette.CrimsonBorder, StigmaShape.Pill)
                                    .clickable(
                                        interactionSource = exitInteraction,
                                        indication = null,
                                    ) { pick(item) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = item.label,
                                color = StigmaPalette.Crimson,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                        }
                    }
                    if (mainFeatureEntries.isNotEmpty()) {
                        EraMainFeatureDock(
                            entries = mainFeatureEntries,
                            gameDir = state.gameDir,
                            onPick = pick,
                        )
                    }
                    val talkButton =
                        remember(allButtons) {
                            allButtons.firstOrNull {
                                it.button.value.trim() == "300" || it.label.contains("会话") || it.label.contains("聊天")
                            }
                        }
                    EraCommandCapsule(
                        categories = tabs,
                        selected = if (menuOpen) tabIndex else -1,
                        onSelect = { index ->
                            if (menuOpen && tabIndex == index) {
                                menuOpen = false
                            } else {
                                tabIndex = index
                                menuOpen = true
                            }
                        },
                        onTabCenter = { index, x ->
                            tabCenters[index] = x
                            if (index == tabIndex) tabCenterX = x
                        },
                        onTalk = {
                            if (talkButton != null) {
                                pick(talkButton)
                            } else {
                                dialogueHistoryOpen = true
                            }
                        },
                        onOpenMap = if (!intimate) openMapModal else null,
                        onOpenSummon = {
                            collapseOverlaysForContent()
                            initialHubPage = com.mistbell.tavern.v3.feature.era.ui.HubPageId.ABILITY_CAST
                            initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.SUMMON
                            pagedHubOpen = true
                        },
                        onOpenCharaPanel = {
                            val targetName = hud.target?.name
                            if (!targetName.isNullOrBlank()) {
                                openCharaPanel(EraCharaPanelTarget.Character(targetName))
                            } else {
                                openCharaPanel(EraCharaPanelTarget.Player)
                            }
                        },
                        inputOpen = inputOpen,
                        onToggleInput = { inputOpen = !inputOpen },
                        onOpenSettings = {
                            collapseOverlaysForContent()
                            settingsOpen = true
                        },
                        gameDir = state.gameDir,
                    )
                }
            } else if (saveScreen && hasSaveEntries) {
                val saveHeader = remember(state.lines, state.revision) { extractSaveHeaderText(state.lines) }
                EraSaveManagerSheet(
                    headerText = saveHeader,
                    modeItems = saveModeItems,
                    slotItems = slotItems,
                    pageNavItems = savePageNavItems,
                    exitItem = saveExitItem,
                    onPick = { item ->
                        if (item.label.isSaveModeTab()) {
                            val cleanMode = normalizeSaveControlLabel(item.label)
                            if (cleanMode.contains("读") || cleanMode.contains("ロード")) {
                                saveScreenIsLoadMode = true
                            } else if (cleanMode.contains("存") || cleanMode.contains("保") || cleanMode.contains("セーブ")) {
                                saveScreenIsLoadMode = false
                            }
                        } else if (!item.label.isSaveNav()) {
                            lastPickedSaveSlot = item.button.value.trim().toIntOrNull()
                        }
                        pick(item)
                    },
                    onClose = { saveExitItem?.let(pick) },
                )
            } else if (showAdaptiveSheet) {
                val combinedSheetItems =
                    remember(synthesizedTextItems, rawSheetItems) {
                        (synthesizedTextItems + rawSheetItems).distinctBy { "${it.button.value.trim()}\u0000${it.label}" }
                    }
                val finishNavItems =
                    remember(combinedSheetItems) {
                        combinedSheetItems.filter { isAdaptiveMenuNavButton(it.label, it.button.value) }
                    }
                val finishSet = remember(finishNavItems) { finishNavItems.map { "${it.button.value}|${it.label}" }.toSet() }

                val hasInlineStepControls =
                    remember(turnRichContext) {
                        turnRichContext.any { line ->
                            line.entries.any { e ->
                                val t = e.segments.joinToString("") { it.text }.trim()
                                e.button != null && (
                                    t.contains("－") || t.contains("＋") ||
                                        t.contains("-") || t.contains("+") || t.contains("变更")
                                )
                            }
                        }
                    }

                val bodySheetItems =
                    remember(combinedSheetItems, finishSet, hasInlineStepControls, scriptTreeGroups) {
                        val treeHeaderValues =
                            scriptTreeGroups.map { it.headerItem.button.value.trim() to it.headerItem.label }.toSet()
                        val rest =
                            combinedSheetItems.filterNot {
                                "${it.button.value}|${it.label}" in finishSet ||
                                    (treeHeaderValues.isNotEmpty() && (it.button.value.trim() to it.label) in treeHeaderValues)
                            }
                        if (hasInlineStepControls) {
                            rest.filterNot { item ->
                                val id = item.button.value.trim().toIntOrNull()
                                id != null && id in 0..99 && STAT_READOUT_LABEL.matches(item.label.trim())
                            }
                        } else {
                            rest
                        }
                    }

                val effectiveNavItems =
                    if (finishNavItems.isEmpty() && bodySheetItems.isEmpty() && state.awaiting?.isTapToAdvance == true) {
                        listOf(
                            TurnButtonItem(
                                label = "继续 ▸",
                                button = TurnButton(value = "", isInteger = false, generation = state.generation),
                            ),
                        )
                    } else {
                        finishNavItems
                    }

                val rawTailLines =
                    remember(state.lines, state.minValidLineUid, state.revision) {
                        val turnSlice =
                            if (state.minValidLineUid > 0L) {
                                state.lines.filter { it.uid > state.minValidLineUid }
                            } else {
                                emptyList()
                            }
                        val source = if (turnSlice.size >= 4) turnSlice else state.lines.takeLast(260)
                        source.filterNot { line ->
                            val txt = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
                            isEngineProtocolLine(txt) || isFontLoadFailureText(txt)
                        }.takeLast(260)
                    }
                val detectedTitle =
                    remember(turnRichContext, combinedSheetItems, titleLike) {
                        detectAdaptiveMenuTitle(turnRichContext, combinedSheetItems, titleLike)
                    }

                if (combinedSheetItems.isNotEmpty() || effectiveNavItems.isNotEmpty() || scriptTreeGroups.isNotEmpty()) {
                    if (sheetMinimized) {
                        Box(
                            modifier =
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 16.dp, bottom = 16.dp),
                        ) {
                            StigmaButton(
                                label = "✦ 展开菜单 (${combinedSheetItems.size})",
                                onClick = { sheetMinimized = false },
                                style = StigmaButtonStyle.Primary,
                                compact = true,
                                shape = StigmaShape.Pill,
                            )
                        }
                    } else {
                        EraAdaptiveMenuSheet(
                            title = detectedTitle,
                            richContextLines = turnRichContext,
                            rawTailLines = rawTailLines,
                            inputHint = state.inputHint,
                            generation = state.generation,
                            gameDir = state.gameDir,
                            items = bodySheetItems,
                            scriptTreeGroups = scriptTreeGroups,
                            navItems = effectiveNavItems,
                            isLandscape = isLandscape,
                            onPickItem = pick,
                            onPickInlineButton = { btn ->
                                if (screenKind == EraScreenKind.SETTINGS || isPortraitContextLines(turnRichContext)) {
                                    com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore.invalidatePortraitCache()
                                    portraitRefreshSeq++
                                }
                                session.submitButton(btn)
                            },
                            onMinimize = { sheetMinimized = true },
                            overrideLoadout = lastSavedLoadout,
                            allLines = state.lines,
                            onBatchPickItem = { item, count, displayName ->
                                shopBatchJob?.cancel()
                                shopBatchJob =
                                    scope.launch {
                                        com.mistbell.tavern.v3.feature.era.ui.executeEraShopBatchPurchase(
                                            session = session,
                                            buttonValue = item.button.value,
                                            count = count,
                                            displayName = displayName,
                                        )
                                    }
                            },
                            onCancelShopBatch = {
                                shopBatchJob?.cancel()
                                shopBatchJob = null
                            },
                        )
                    }
                }
            } else if (state.awaiting?.isTapToAdvance == true && !autoAdvance) {
                Box(modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp)) {
                    StigmaButton(
                        label = "点击继续 ▸",
                        onClick = { session.submitInput("") },
                        style = StigmaButtonStyle.Gold,
                        compact = true,
                        shape = StigmaShape.Pill,
                    )
                }
            }

            if (!hideMainStageChrome && promptButtons.isNotEmpty() && !saveScreen) {
                Row(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 96.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    promptButtons.forEach { item ->
                        val promptInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier =
                                Modifier
                                    .stigmaPressScale(interactionSource = promptInteraction, pressedScale = 0.94f)
                                    .clip(StigmaShape.Pill)
                                    .background(StigmaPalette.GlassTop)
                                    .border(0.8.dp, StigmaPalette.StigmaGoldBorder, StigmaShape.Pill)
                                    .clickable(
                                        interactionSource = promptInteraction,
                                        indication = null,
                                    ) { pick(item) }
                                    .padding(horizontal = 14.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "✦ ${item.label}",
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 11.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            val floatingInputBottom =
                when {
                    isLandscape -> if (showDock) 96.dp else 12.dp
                    dialogueVisible -> portraitDockClearance + 104.dp
                    else -> portraitDockClearance
                }
            Box(
                modifier =
                    Modifier
                        .align(if (isLandscape) Alignment.BottomEnd else Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                        .padding(
                            start = if (isLandscape) 0.dp else 12.dp,
                            end = if (isLandscape) 14.dp else 12.dp,
                            bottom = floatingInputBottom,
                        ),
            ) {
                val isTextOnlyPrompt = state.awaiting?.inputType == "StrValue"
                val hasBlockingModal =
                    loadoutOpen ||
                        combatOpen ||
                        mapOpen ||
                        saveScreen ||
                        charaPanelOpen ||
                        settingsOpen ||
                        pagedHubOpen ||
                        dialogueHistoryOpen ||
                        companionRosterOpen ||
                        logOpen ||
                        galleryOpen
                val showFloatingInput =
                    !inputOpen &&
                        !showDock &&
                        !hasBlockingModal &&
                        (!showAdaptiveSheet || sheetMinimized || isTextOnlyPrompt)
                if (showFloatingInput) {
                    StigmaIconChip(
                        symbol = "✎",
                        onClick = { inputOpen = true },
                        modifier = Modifier.size(38.dp),
                        accent = StigmaPalette.StigmaGoldBright,
                        backgroundColor = StigmaPalette.GlassTop,
                        shape = StigmaShape.Chip,
                        contentDescription = "打开输入栏",
                    )
                } else if (inputOpen) {
                    Row(
                        modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(0.92f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            EraCommandInput(
                                numericOnly = false,
                                placeholder = "输入文字对话或指令编号…",
                                onSend = { rawValue ->
                                    val trimmed = rawValue.trim()
                                    if (trimmed.isEmpty()) {
                                        session.submitInput("")
                                        inputOpen = false
                                        return@EraCommandInput
                                    }
                                    val isPureNumber = trimmed.all { it.isDigit() || it == '-' }
                                    if (isPureNumber || state.awaiting?.inputType == "StrValue") {
                                        session.submitInput(trimmed)
                                    } else {
                                        EraDialogueBridge.pushPlayerLine(trimmed)
                                        eraChatSession.sendUserMessage(
                                            playerText = trimmed,
                                            gameDir = state.gameDir,
                                            screenKind = screenKind,
                                            hud = hud,
                                            effectivePlace = effectivePlace,
                                            intimate = intimate,
                                            lines = state.lines,
                                            availableButtons = allButtons,
                                            summonedCards = customCards,
                                        )
                                    }
                                    inputOpen = false
                                },
                            )
                        }
                        StigmaIconChip(
                            symbol = "×",
                            onClick = { inputOpen = false },
                            modifier = Modifier.size(34.dp),
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                            shape = StigmaShape.Chip,
                            contentDescription = "关闭输入栏",
                        )
                    }
                }
            }

            if (state.awaiting?.isEnded == true && state.error == null) {
                Box(modifier = Modifier.align(Alignment.Center)) {
                    StigmaButton(
                        label = "✦ 重新开始",
                        onClick = { session.retry(game) },
                        style = StigmaButtonStyle.Gold,
                        shape = StigmaShape.Pill,
                    )
                }
            }
        }

        if (combatOpen && combatRequest != null) {
            EraCombatArenaSheet(
                request = combatRequest,
                sessionKey = "${combatBeginUid}_$combatHasEnd",
                gameDir = state.gameDir,
                isLandscape = isLandscape,
                canSubmit = state.awaiting?.acceptsInput == true,
                onFinish = { resultPayload ->
                    val sent = session.submitInput(resultPayload)
                    if (sent) {
                        submittedCombatBeginUid = combatBeginUid
                    }
                    sent
                },
            )
        }

        if (loadoutOpen && loadoutRequest != null && !combatOpen) {
            EraLoadoutSheet(
                request = loadoutRequest,
                sessionKey = "${loadoutBeginUid}_$loadoutHasEnd",
                gameDir = state.gameDir,
                initialTab = pendingLoadoutInitialTab,
                isLandscape = isLandscape,
                onSave = { savedLoadout, removedOwned ->
                    val payload = CombatProtocolParser.encodeLoadoutSave(savedLoadout, removedOwned)
                    val sent = session.submitInput(payload)
                    if (sent) {
                        submittedLoadoutBeginUid = loadoutBeginUid
                        lastSavedLoadout = savedLoadout
                        pendingLoadoutInitialTab = LoadoutEditorTab.WEAPON
                    }
                    sent
                },
                onCancel = {
                    val sent = session.submitInput(CombatProtocolParser.encodeLoadoutCancel())
                    if (sent) {
                        submittedLoadoutBeginUid = loadoutBeginUid
                        pendingLoadoutInitialTab = LoadoutEditorTab.WEAPON
                    }
                    sent
                },
            )
        }

        if (charaPanelOpen && !loadoutOpen) {
            val panelRoomCharacters =
                remember(hud.characters, hud.target) {
                    val list = ArrayList<EraCharacter>(hud.characters.size + 1)
                    list.addAll(hud.characters)
                    val t = hud.target
                    if (t != null && list.none { isSameCharacterName(it.name, t.name) }) {
                        list.add(0, EraCharacter(name = t.name, favor = t.favor))
                    }
                    list
                }
            EraCharaPanel(
                visible = true,
                initialTarget = charaPanelTarget,
                input =
                    EraCharaPanelInput(
                        gameDir = state.gameDir,
                        hud = hud,
                        lines = state.lines,
                        allButtons = allButtons,
                        customCards = customCards,
                        roomCharacters = panelRoomCharacters,
                        isLandscape = isLandscape,
                        capabilities = uiCapabilities,
                        overrideLoadout = lastSavedLoadout,
                    ),
                callbacks =
                    EraCharaPanelCallbacks(
                        canSwitchCharacter = { ch -> findCharacterSwitchButton(ch) != null },
                        onSwitchCharacter = { ch ->
                            charaPanelOpen = false
                            findCharacterSwitchButton(ch)?.let(pick)
                        },
                        onOpenLoadout = { slotCategory ->
                            pendingLoadoutInitialTab = slotCategory?.toLoadoutEditorTab() ?: LoadoutEditorTab.WEAPON
                            collapseOverlaysForContent()
                            if (hasActiveLoadoutProtocol) {
                                submittedLoadoutBeginUid = -1L
                            } else {
                                uiCapabilities.loadoutTriggerButton?.let(pick)
                            }
                        },
                        onPickCommand = { btn ->
                            charaPanelOpen = false
                            pick(btn)
                        },
                        onClose = { charaPanelOpen = false },
                    ),
            )
        }

        if (mapOpen && !loadoutOpen && state.gameDir != null) {
            EraUnifiedMapModal(
                suppressAutoMove = mapAutoMoveAlreadySent,
                gameKind = gameKind,
                gameDir = state.gameDir,
                currentPlaceName = effectivePlace ?: "当前区域",
                targetCharacterName = hud.target?.name,
                mapFile = findSceneMapFile(state.gameDir, effectivePlace),
                allButtons = allButtons,
                lines = state.lines,
                minValidLineUid = state.minValidLineUid,
                onPickButton = { item -> submitCommand(item, true) },
                onRawCommand = { value -> session.submitInput(value) },
                onDestinationPicked = { pickedName ->
                    pickedMapDestination = true
                    com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.recordMove(
                        clock = hud.clock,
                        placeName = pickedName,
                    )
                },
                onLocationTransition = {
                    pickedMapDestination = true
                    stablePlace = null
                    placeLockedByMap = false
                },
                onSyncCurrentPlace = { actualPlace ->
                    if (actualPlace.isNotBlank() && actualPlace != "不明" && !actualPlace.contains("途中")) {
                        stablePlace = actualPlace
                        placeLockedByMap = !com.mistbell.tavern.v3.feature.era.ui.isMacroRegionName(actualPlace)
                    }
                },
                onClose = {
                    if (!pickedMapDestination) {
                        mapClosing = true
                    }
                    pickedMapDestination = false
                    mapOpen = false
                    mapAutoMoveAlreadySent = false
                },
            )
        }

        if (dialogueHistoryOpen && !loadoutOpen) {
            val drawerMembers =
                remember(hud.target, hud.characters, customCards, state.gameDir) {
                    val list = ArrayList<EraDrawerMember>(8)
                    val seen = HashSet<String>()

                    fun addOne(
                        rawName: String?,
                        isCompanion: Boolean,
                    ) {
                        val clean = com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore.cleanCharacterName(rawName)
                        if (clean.isEmpty() || !seen.add(clean.lowercase())) return
                        val cid = com.mistbell.tavern.v3.feature.era.ui.EraCharaTable.idFor(state.gameDir, clean)
                        val id = if (cid != null && cid > 0) "chara:$cid" else "name:$clean"
                        list += EraDrawerMember(id = id, name = clean, isCompanion = isCompanion)
                    }

                    hud.target?.let { t ->
                        val comp = hud.companions.any { isSameCharacterName(t.name, it.name) }
                        addOne(t.name, comp)
                    }
                    hud.characters.forEach { addOne(it.name, it.isCompanion) }
                    customCards.filter { it.summoned && it.accompanyInRoom }.forEach { addOne(it.name, true) }
                    list
                }
            EraChatDrawer(
                uiState = eraChatState,
                members = drawerMembers,
                spokenEngineLines = spokenEngineLines,
                allowsAiActions = screenKind.allowsAiActions,
                isLandscape = isLandscape,
                initialTab = dialogueDrawerTab,
                gameDir = state.gameDir,
                currentTargetName = hud.target?.name,
                kojoStoryLines = kojoStoryLines,
                onSelectSpeaker = { eraChatSession.selectSpeaker(it) },
                onSend = { text ->
                    EraDialogueBridge.pushPlayerLine(text)
                    eraChatSession.sendUserMessage(
                        playerText = text,
                        gameDir = state.gameDir,
                        screenKind = screenKind,
                        hud = hud,
                        effectivePlace = effectivePlace,
                        intimate = intimate,
                        lines = state.lines,
                        availableButtons = allButtons,
                        summonedCards = customCards,
                    )
                },
                onTriggerNextSpeaker = {
                    eraChatSession.triggerNextSpeaker(
                        gameDir = state.gameDir,
                        screenKind = screenKind,
                        hud = hud,
                        effectivePlace = effectivePlace,
                        intimate = intimate,
                        lines = state.lines,
                        availableButtons = allButtons,
                        summonedCards = customCards,
                    )
                },
                onStop = { eraChatSession.cancel() },
                onToggleAiActions = { eraChatSession.toggleAiActions(it) },
                onPickCommand = { cmd ->
                    dialogueHistoryOpen = false
                    pick(cmd)
                },
                onClearBranch = {
                    EraDialogueBridge.clear()
                    com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.clear()
                    eraChatSession.clearCurrentBranch()
                },
                onClose = { dialogueHistoryOpen = false },
                onToggleAutoReact = { eraChatSession.toggleAutoReactToStageCommands(it) },
                onToggleKojo = { eraChatSession.toggleKojoEnabled(it) },
                onCycleBudgetTier = { eraChatSession.cycleBudgetTier() },
                onCycleReplyLength = { eraChatSession.cycleReplyLengthPreset() },
                onRequestPromptPreview = {
                    eraChatSession.refreshLivePromptPreview(
                        gameDir = state.gameDir,
                        screenKind = screenKind,
                        hud = hud,
                        effectivePlace = effectivePlace,
                        intimate = intimate,
                        lines = state.lines,
                        availableButtons = allButtons,
                        summonedCards = customCards,
                    )
                },
            )
        }

        if (companionRosterOpen && !loadoutOpen) {
            val isEratwDirectDismiss = gameKind == com.mistbell.tavern.v3.feature.era.ui.EraGameKind.ERATW
            EraCompanionRosterDialog(
                characters = hud.characters,
                currentTargetName = hud.target?.name,
                dismissButton = companionDismissBtn,
                inviteButton = companionInviteBtn,
                dateButton = dateActionBtn,
                forceDismissEnabled = isEratwDirectDismiss,
                onForceDismissAll =
                    if (isEratwDirectDismiss) {
                        {
                            companionRosterOpen = false
                            session.submitInput("99001")
                        }
                    } else {
                        null
                    },
                canSwitchCharacter = { ch -> findCharacterSwitchButton(ch) != null },
                onSwitchCharacter = { ch ->
                    companionRosterOpen = false
                    findCharacterSwitchButton(ch)?.let(pick)
                },
                onDismissCompanion = { ch ->
                    companionRosterOpen = false
                    if (isEratwDirectDismiss) {
                        val cid = com.mistbell.tavern.v3.feature.era.ui.EraCharaTable.idFor(state.gameDir, ch.name)
                        if (cid != null && cid in 1..799) {
                            session.submitInput("${99100 + cid}")
                        } else {
                            session.submitInput("99001")
                        }
                    } else {
                        val realBtn = companionDismissBtn
                        if (realBtn != null) {
                            if (realBtn.button.value.trim() == "351" && hud.companions.size <= 1) {
                                pendingConfirmDismiss99 = true
                                pendingDismiss99Steps = 0
                            }
                            pick(realBtn)
                        } else {
                            val curTarget = hud.target?.name?.trim().orEmpty()
                            val isCurrent = curTarget.isNotEmpty() && isSameCharacterName(curTarget, ch.name)
                            if (!isCurrent) {
                                findCharacterSwitchButton(ch)?.let { switchBtn ->
                                    pendingSwitchDismissTarget = ch.name
                                    pendingSwitchDismissSteps = 0
                                    pick(switchBtn)
                                }
                            }
                        }
                    }
                },
                onPickCompanionAction = { btn ->
                    companionRosterOpen = false
                    if (btn == companionDismissBtn && btn.button.value.trim() == "351") {
                        pendingConfirmDismiss99 = true
                        pendingDismiss99Steps = 0
                    }
                    pick(btn)
                },
                onDismiss = { companionRosterOpen = false },
            )
        }

        if (pagedHubOpen && !loadoutOpen) {
            com.mistbell.tavern.v3.feature.era.ui.EraPagedCommandHub(
                visible = true,
                context = context,
                gameKeyHint = state.gameDir ?: game.name,
                gameDir = state.gameDir,
                intimate = intimate,
                isLandscape = isLandscape,
                initialPage = initialHubPage,
                initialLevel3 = initialHubLevel3,
                hud = hud,
                allButtons = allButtons,
                customCards = customCards,
                onCardsChanged = { customCards = it },
                onPickButton = { item -> submitCommand(item, false) },
                onOpenUnifiedMap = openMapModal,
                onClose = {
                    if (moveScreen) {
                        mapClosing = true
                    }
                    pagedHubOpen = false
                    initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE
                },
            )
        }

        if (settingsOpen && !loadoutOpen) {
            EraSettingsOverlay(
                gameDir = state.gameDir,
                isLandscape = isLandscape,
                autoAdvance = autoAdvance,
                resolvedButtons = settingsResolvedButtons,
                onPickCommand = pick,
                onOpenBackground = { galleryOpen = true },
                onOpenLog = { logOpen = true },
                onOpenStartupLog = {
                    initialHubPage = com.mistbell.tavern.v3.feature.era.ui.HubPageId.SYSTEM
                    initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.LOGS
                    pagedHubOpen = true
                },
                onToggleOrientation = {
                    landscape = !landscape
                    context.getSharedPreferences("era_ui", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("landscape", landscape)
                        .apply()
                },
                onToggleAutoAdvance = { autoAdvance = !autoAdvance },
                onRefreshPortraits = {
                    com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore.invalidatePortraitCache(clearAssets = true)
                    portraitRefreshSeq++
                },
                onOpenGrimoire = {
                    initialHubPage = null
                    initialHubLevel3 = com.mistbell.tavern.v3.feature.era.ui.HubNestedLevel3.NONE
                    pagedHubOpen = true
                },
                onDismiss = { settingsOpen = false },
            )
        }

        if (galleryOpen && !loadoutOpen) {
            EraBackgroundGallery(
                gameDir = state.gameDir,
                manualPath = manualBg,
                onPick = {
                    manualBg = it
                    EraBackgroundStore.setCustomPath(context, it)
                },
                onPickFromSystem = { bgPicker.launch(arrayOf("image/*")) },
                onDismiss = { galleryOpen = false },
            )
        }

        if (logOpen && !loadoutOpen) {
            EraLogSheet(
                lines = state.lines,
                portraitDebug =
                    (hud.target?.name ?: hud.characters.firstOrNull()?.name)?.let { name ->
                        if (gameProfile == com.mistbell.tavern.v3.feature.era.EraGameProfile.ERAOCG) {
                            val cid = com.mistbell.tavern.v3.feature.era.ui.EraCharaTable.idFor(state.gameDir, name)
                            val asset =
                                cid?.let {
                                    com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader
                                        .describeOcgStageAsset(state.gameDir, it)
                                } ?: "未命中编号"
                            "$name → id=$cid · $asset"
                        } else {
                            EraSpriteStore.describePortrait(state.gameDir, name)
                        }
                    },
                decodeReport = EraSpriteStore.lastReport(),
                onDismiss = { logOpen = false },
            )
        }
    }
}
