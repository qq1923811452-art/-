@file:Suppress(
    "MagicNumber",
    "MatchingDeclarationName",
    "LongMethod",
    "FunctionNaming",
    "TooGenericExceptionCaught",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.duel

import android.app.Activity
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import kotlinx.coroutines.delay

/**
 * 决斗自动推进三档模式：
 * - [AUTO_SMART]（默认 `⚡无康自动`）：对手回合你手里/场上/墓地/额外无任何可发动卡时自动推进 [700/900/950/1000]，
 *   战斗演出 PRINTW 220ms 顺滑推进，空连锁自动 [9999]；一旦有可发动卡或手坑/盖卡能响应，立即停下高亮！
 * - [COUNTER_ONLY]（`🛡仅康停`）：除上述外，连锁询问时若只有普通自由诱发(2000+)而无康/发动诱发(3000+)或诱发(0..999)，也自动过 [9999]；
 * - [MANUAL]（`✋手动`）：全部停下来由玩家手动点。
 */
internal enum class DuelAutoPassMode(val chipLabel: String) {
    AUTO_SMART("⚡无康自动"),
    COUNTER_ONLY("🛡仅康停"),
    MANUAL("✋手动"),
    ;

    fun next(): DuelAutoPassMode =
        when (this) {
            AUTO_SMART -> COUNTER_ONLY
            COUNTER_ONLY -> MANUAL
            MANUAL -> AUTO_SMART
        }
}

/**
 * 为小米/澎湃/一加/三星/Pixel 等高刷屏主动申请同分辨率最高刷新率（120Hz / 144Hz），
 * 退出页面时自动还原系统原设置，避免 Android 锁死 60Hz。
 */
@Composable
internal fun EraHighRefreshRateEffect(activity: Activity?) {
    DisposableEffect(activity) {
        val window = activity?.window
        if (window == null) {
            return@DisposableEffect onDispose {}
        }
        val prevAttrs = window.attributes
        val prevModeId = prevAttrs.preferredDisplayModeId
        val prevRate = prevAttrs.preferredRefreshRate

        runCatching {
            val display =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    activity.display
                } else {
                    @Suppress("DEPRECATION")
                    activity.windowManager.defaultDisplay
                }
            val currentMode = display?.mode
            val supported = display?.supportedModes.orEmpty()
            val bestMode =
                if (currentMode != null && supported.isNotEmpty()) {
                    supported
                        .filter {
                            it.physicalWidth == currentMode.physicalWidth &&
                                it.physicalHeight == currentMode.physicalHeight
                        }
                        .maxByOrNull { it.refreshRate }
                        ?: supported.maxByOrNull { it.refreshRate }
                } else {
                    null
                }
            if (bestMode != null && bestMode.refreshRate > 65f) {
                val attrs = window.attributes
                attrs.preferredDisplayModeId = bestMode.modeId
                attrs.preferredRefreshRate = bestMode.refreshRate
                window.attributes = attrs
            }
        }

        onDispose {
            runCatching {
                val attrs = window.attributes
                attrs.preferredDisplayModeId = prevModeId
                attrs.preferredRefreshRate = prevRate
                window.attributes = attrs
            }
        }
    }
}

/** 将 ERB 极速模式发射的 `@DUEL|BTN|code|label` 按钮还原为干净显示文本。 */
internal fun normalizeDuelProtocolButtons(allButtons: List<TurnButtonItem>): List<TurnButtonItem> =
    allButtons.map { btn ->
        val raw = btn.label.trim()
        if (raw.startsWith("@DUEL|BTN|")) {
            val p = raw.split('|', limit = 4)
            if (p.size >= 4) btn.copy(label = p[3].trim()) else btn
        } else {
            btn
        }
    }

/**
 * 智能「无康自动推进」副作用控制器：
 * 每帧用 `(generation, revision, snapshotUid, overlayClass)` 去重防连发，绝不误点己方回合或可用康。
 */
@Composable
internal fun MdDuelAutoPassEffect(
    mode: DuelAutoPassMode,
    duelState: EraDuelUiState,
    buttonByValue: Map<String, TurnButtonItem>,
    isAwaitingInput: Boolean,
    generation: Long,
    revision: Long,
    pausedByRawOrMenu: Boolean,
    onPickButton: (TurnButtonItem) -> Unit,
    onRawCommand: (String) -> Unit,
    onTapAdvance: () -> Unit,
) {
    val snapshot = duelState.snapshot ?: return
    var lastFiredKey by remember { mutableStateOf("") }
    val narrationSig =
        (duelState.overlay as? EraDuelUiOverlay.NarrationWait)?.lines?.joinToString("\n")?.hashCode() ?: 0
    val buttonKeysSig =
        remember(buttonByValue) {
            listOf("700", "900", "950", "1000", "9999")
                .filter { buttonByValue.containsKey(it) }
                .joinToString(",")
        }

    LaunchedEffect(
        mode,
        isAwaitingInput,
        duelState.overlay,
        narrationSig,
        buttonKeysSig,
        snapshot.lineUid,
        generation,
        revision,
        pausedByRawOrMenu,
    ) {
        // 引擎未真正进入 WaitInput / BINPUT 时绝不抢跑发指令（避免 DUEL_MESSAGE 期间丢包）
        if (!isAwaitingInput || mode == DuelAutoPassMode.MANUAL || pausedByRawOrMenu) return@LaunchedEffect
        val frameKey =
            "$generation|$revision|${snapshot.lineUid}|${duelState.overlay.javaClass.simpleName}|$narrationSig|$buttonKeysSig"
        if (frameKey == lastFiredKey) return@LaunchedEffect

        when (val ov = duelState.overlay) {
            is EraDuelUiOverlay.NarrationWait -> {
                delay(95)
                lastFiredKey = frameKey
                onTapAdvance()
                // 若 450ms 后仍停在同一帧（首包被合并/丢弃），补发一次
                delay(450)
                onTapAdvance()
            }

            is EraDuelUiOverlay.ChainPrompt -> {
                val confirmBtn = ov.state.confirmButton ?: return@LaunchedEffect
                val options = ov.state.optionCards
                val shouldSkipChain =
                    when {
                        options.isEmpty() -> true
                        snapshot.chainMode == 2 -> true
                        mode == DuelAutoPassMode.COUNTER_ONLY -> {
                            val hasCounterOrTrigger =
                                options.any { opt ->
                                    val code = opt.button.button.value.trim().toIntOrNull() ?: return@any true
                                    code in 0..999 || code in 3000..3999
                                }
                            !hasCounterOrTrigger
                        }
                        else -> false
                    }
                if (shouldSkipChain) {
                    delay(30)
                    lastFiredKey = frameKey
                    onPickButton(confirmBtn)
                    delay(500)
                    onRawCommand(confirmBtn.button.value.trim())
                }
            }

            is EraDuelUiOverlay.ChoiceModal -> {
                // 空诱发确认弹窗（无实际可选卡片，仅剩 [1000] 不发动 / [9999] 确定发动）直接自动确认，消除反复弹空框
                val isEmptyTriggerConfirm =
                    ov.items.isEmpty() &&
                        ov.navItems.size == 1 &&
                        (
                            ov.title.contains("诱发") ||
                                ov.title.contains("发动确认") ||
                                ov.contextLines.any { line ->
                                    val t = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
                                    t.contains("诱发效果")
                                }
                        )
                val singleNav = ov.navItems.firstOrNull()
                if (isEmptyTriggerConfirm && singleNav != null && singleNav.button.value.trim() in setOf("1000", "9999")) {
                    delay(30)
                    lastFiredKey = frameKey
                    onPickButton(singleNav)
                }
            }

            EraDuelUiOverlay.None -> {
                if (snapshot.isSelfTurn || snapshot.modeFlag != 0) return@LaunchedEffect

                val selfResponseParts =
                    listOf(
                        snapshot.handActivatable,
                        snapshot.gyActivatable,
                        snapshot.extraActivatable,
                        snapshot.selfMonsters.any { it.canActivate },
                        snapshot.selfSpellTraps.any { it.canActivate },
                        snapshot.bottomCards.any { it.canActivate },
                    )
                val hasAnySelfResponse = snapshot.chainMode != 2 && selfResponseParts.any { it }
                if (hasAnySelfResponse) return@LaunchedEffect

                val autoStepBtn =
                    buttonByValue["700"]
                        ?: buttonByValue["900"]
                        ?: buttonByValue["950"]
                        ?: buttonByValue["1000"]
                        ?: return@LaunchedEffect

                delay(65)
                lastFiredKey = frameKey
                onPickButton(autoStepBtn)
                // 防偶发 generation 竞态丢包：450ms 后仍在同一帧则用原始指令补发一次
                delay(450)
                onRawCommand(autoStepBtn.button.value.trim())
            }

            is EraDuelUiOverlay.CardInspector,
            is EraDuelUiOverlay.AttackTarget,
            is EraDuelUiOverlay.ChoiceModal,
            -> Unit
        }
    }
}
