@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.EraRichLine
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.parseHexColor
import kotlinx.coroutines.launch

// =============================================================================
// 1. 星铁光锥通透鉴赏卡片详情面板（外框透明轻盈 · 仅文字区留半透底 · 竖屏三段零遮挡）
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MdCardInspectorOverlay(
    detail: DuelCardInspectState,
    gameDir: String?,
    pulseAlpha: Float,
    onPickButton: (TurnButtonItem) -> Unit,
    onRawCommand: (String) -> Unit,
    isLandscape: Boolean = true,
    superResEnabled: Boolean = EraDuelCardArtLoader.superResEnabled,
) {
    var zoomArtOpen by remember(detail.cardId, detail.artId) { mutableStateOf(false) }
    var inspectFoil by remember(detail.cardId, detail.artId) {
        mutableStateOf(
            if (detail.sourceKind == "FIELD") DuelCardFoilKind.CRIMSON_25TH else DuelCardFoilKind.ROYAL_MIRROR,
        )
    }

    val artBmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (detail.cardId == 999990) 0 else detail.artId,
        altArt = detail.altArt,
        maxDim = EraDuelCardArtLoader.INSPECT_ART_MAX_DIM,
    )

    val foilClock =
        rememberInfiniteTransition(label = "inspectorFoilClock").animateFloat(
            initialValue = 0f,
            targetValue = 60f,
            animationSpec = infiniteRepeatable(tween(60_000, easing = LinearEasing)),
            label = "inspectorFoilSec",
        )
    val foilTimeProvider: () -> Float = remember(foilClock) { { foilClock.value } }
    val cardSeed = remember(detail.cardId) { ((detail.cardId * 0.0179f) % 1f).let { if (it < 0f) it + 1f else it } }

    val dismissBack: () -> Unit = {
        val back =
            detail.backButton
                ?: detail.actionButtons.firstOrNull {
                    it.button.value.trim() in setOf("100", "9999") ||
                        it.label.contains("返回") ||
                        it.label.contains("否")
                }
        if (back != null) {
            onPickButton(back)
        } else {
            onRawCommand("100")
        }
    }

    val isOpp = detail.owner == "对方"
    val ownerAccent = if (isOpp) EraDuelTheme.OppRed else EraDuelTheme.PlayerCyan
    val transparentShellBrush =
        remember {
            Brush.verticalGradient(listOf(Color(0x160E132C), Color(0x0A050712)))
        }
    val cycleInspectFoil: () -> Unit = {
        inspectFoil =
            when (inspectFoil) {
                DuelCardFoilKind.CRIMSON_25TH -> DuelCardFoilKind.ROYAL_MIRROR
                DuelCardFoilKind.ROYAL_MIRROR -> DuelCardFoilKind.NONE
                DuelCardFoilKind.NONE -> DuelCardFoilKind.CRIMSON_25TH
            }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x4D04050D))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = dismissBack,
                )
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .displayCutoutPadding()
                .padding(horizontal = if (isLandscape) 12.dp else 10.dp, vertical = 9.dp),
    ) {
        if (!isLandscape) {
            // === 竖屏模式：上下三段通透布局（顶卡面悬浮 → 全宽半透效果文字区 → 底部 2 列悬浮指令）===
            Column(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxSize()
                        .widthIn(max = 520.dp)
                        .hsrBevelGlass(
                            cutDp = 12.dp,
                            backgroundBrush = transparentShellBrush,
                            borderBrush = if (isOpp) EraDuelTheme.OppBorderBrush else EraDuelTheme.SelfBorderBrush,
                            borderWidth = 1.dp,
                            accentRim = ownerAccent.copy(alpha = 0.72f),
                            showCornerTicks = true,
                        )
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                // 1. 顶栏悬浮标题 + 碎闪切档 + 返回
                MdInspectorHeaderRow(
                    detail = detail,
                    isOpp = isOpp,
                    inspectFoil = inspectFoil,
                    onCycleFoil = cycleInspectFoil,
                    onDismiss = dismissBack,
                )

                // 2. 卡面鉴赏 + ID/Buff 标签（纯透明背景，实卡浮空）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    MdInspectorCardArtTile(
                        artBmp = artBmp,
                        title = detail.headerTitle,
                        inspectFoil = inspectFoil,
                        cardSeed = cardSeed,
                        foilTimeProvider = foilTimeProvider,
                        superResEnabled = superResEnabled,
                        onOpenZoom = { zoomArtOpen = true },
                        modifier = Modifier.width(104.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (detail.cardId > 0 && detail.cardId != 999990) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(0x8A080C1C),
                                    border = BorderStroke(0.65.dp, EraDuelTheme.GoldHairline),
                                ) {
                                    Text(
                                        text = "ID ${detail.cardId}",
                                        style = tightTextStyle(EraDuelTheme.GoldSoft, 9.sp, FontWeight.Bold, FontFamily.Monospace),
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (artBmp != null) {
                                Surface(
                                    modifier = Modifier.clickable { zoomArtOpen = true },
                                    shape = RoundedCornerShape(4.dp),
                                    color = ownerAccent.copy(alpha = 0.20f),
                                    border = BorderStroke(0.65.dp, ownerAccent.copy(alpha = 0.75f)),
                                ) {
                                    Text(
                                        text = "✦ 3D 赏卡",
                                        style = tightTextStyle(Color.White, 9.sp, FontWeight.Bold),
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        if (detail.enchantButtons.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                detail.enchantButtons.forEach { chip ->
                                    val chipColor = parseHexColor(chip.color) ?: EraDuelTheme.PlayerCyanBright
                                    Surface(
                                        modifier = Modifier.height(23.dp).clickable { onPickButton(chip) },
                                        shape = EraDuelTheme.bevelShape(4.dp),
                                        color = Color(0xAA0A0D1E),
                                        border = BorderStroke(0.7.dp, chipColor.copy(alpha = 0.80f)),
                                    ) {
                                        Box(modifier = Modifier.padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
                                            Text(
                                                text = chip.label,
                                                style = tightTextStyle(chipColor, 9.sp, FontWeight.SemiBold),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = "点击左侧卡面可全屏 3D 倾角赏卡",
                                style = tightTextStyle(EraDuelTheme.TextSecondary.copy(alpha = 0.85f), 9.sp),
                            )
                        }
                    }
                }

                // 3. 中部全宽效果阅读区（唯一保留半透暗色阅读填充，字宽舒展零遮挡！）
                LazyColumn(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(Color(0xB3060814))
                            .border(0.75.dp, EraDuelTheme.GoldHairline, RoundedCornerShape(9.dp))
                            .padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    items(detail.detailLines, key = { "ins_p_${it.uid}" }) { line ->
                        EraRichLine(
                            line = line,
                            generation = 0L,
                            interactive = false,
                            onButtonClick = {},
                            onBackgroundTap = {},
                        )
                    }
                }

                // 4. 底部全宽悬浮操作按钮区（2 列自动排布 + 返回盘面）
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    detail.actionButtons.chunked(2).forEach { rowBtns ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            rowBtns.forEach { btn ->
                                MdInspectorActionButton(
                                    btn = btn,
                                    pulseAlpha = pulseAlpha,
                                    onClick = { onPickButton(btn) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (rowBtns.size == 1 && detail.actionButtons.size > 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .hsrBevelGlass(
                                    cutDp = 8.dp,
                                    backgroundBrush = Brush.horizontalGradient(listOf(Color(0xB5101326), Color(0xB50A0C1A))),
                                    borderBrush =
                                        Brush.horizontalGradient(listOf(EraDuelTheme.TextMuted.copy(0.65f), EraDuelTheme.GoldHairline)),
                                    borderWidth = 0.8.dp,
                                    accentRim = EraDuelTheme.GoldMetallic,
                                )
                                .clickable(onClick = dismissBack),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "↩ 返回盘面",
                            style = tightTextStyle(EraDuelTheme.TextSecondary, 11.sp, FontWeight.SemiBold),
                        )
                    }
                }
            }
        } else {
            // === 横屏模式：左通透详情框（仅文字区留半透底）+ 右侧悬浮行动指令列 ===
            Column(
                modifier =
                    Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxHeight()
                        .fillMaxWidth(0.58f)
                        .widthIn(min = 300.dp, max = 500.dp)
                        .hsrBevelGlass(
                            cutDp = 12.dp,
                            backgroundBrush = transparentShellBrush,
                            borderBrush = if (isOpp) EraDuelTheme.OppBorderBrush else EraDuelTheme.SelfBorderBrush,
                            borderWidth = 1.1.dp,
                            accentRim = ownerAccent.copy(alpha = 0.78f),
                            showCornerTicks = true,
                        )
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        .padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MdInspectorHeaderRow(
                    detail = detail,
                    isOpp = isOpp,
                    inspectFoil = inspectFoil,
                    onCycleFoil = cycleInspectFoil,
                    onDismiss = dismissBack,
                )

                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.width(120.dp).fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        MdInspectorCardArtTile(
                            artBmp = artBmp,
                            title = detail.headerTitle,
                            inspectFoil = inspectFoil,
                            cardSeed = cardSeed,
                            foilTimeProvider = foilTimeProvider,
                            superResEnabled = superResEnabled,
                            onOpenZoom = { zoomArtOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (artBmp != null) {
                            Text(
                                text = "✦ 点击 3D 赏卡",
                                style = tightTextStyle(EraDuelTheme.GoldSoft, 9.sp, FontWeight.SemiBold),
                            )
                        }
                        if (detail.cardId > 0 && detail.cardId != 999990) {
                            Text(
                                text = "ID ${detail.cardId}",
                                style = tightTextStyle(EraDuelTheme.TextSecondary, 8.5.sp, FontWeight.Medium, FontFamily.Monospace),
                            )
                        }
                    }

                    // 文字填充区：清晰半透暗色阅读底衬
                    LazyColumn(
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xB3060814))
                                .border(0.7.dp, EraDuelTheme.GoldHairline, RoundedCornerShape(8.dp))
                                .padding(horizontal = 9.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.5.dp),
                    ) {
                        items(detail.detailLines, key = { "ins_${it.uid}" }) { line ->
                            EraRichLine(
                                line = line,
                                generation = 0L,
                                interactive = false,
                                onButtonClick = {},
                                onBackgroundTap = {},
                            )
                        }
                    }
                }

                if (detail.enchantButtons.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        detail.enchantButtons.forEach { chip ->
                            val chipColor = parseHexColor(chip.color) ?: EraDuelTheme.PlayerCyanBright
                            Surface(
                                modifier = Modifier.height(24.dp).clickable { onPickButton(chip) },
                                shape = EraDuelTheme.bevelShape(4.dp),
                                color = Color(0xA6080B1A),
                                border = BorderStroke(0.7.dp, chipColor.copy(alpha = 0.78f)),
                            ) {
                                Box(modifier = Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = chip.label,
                                        style = tightTextStyle(chipColor, 9.5.sp, FontWeight.SemiBold),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 10.dp)
                        .widthIn(min = 176.dp, max = 224.dp)
                        .verticalScroll(rememberScrollState())
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.End,
            ) {
                detail.actionButtons.forEach { btn ->
                    MdInspectorActionButton(
                        btn = btn,
                        pulseAlpha = pulseAlpha,
                        onClick = { onPickButton(btn) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(35.dp)
                            .hsrBevelGlass(
                                cutDp = 8.dp,
                                backgroundBrush = Brush.horizontalGradient(listOf(Color(0xA8101326), Color(0xA8090B18))),
                                borderBrush =
                                    Brush.horizontalGradient(listOf(EraDuelTheme.TextMuted.copy(0.6f), EraDuelTheme.GoldHairline)),
                                borderWidth = 0.8.dp,
                                accentRim = EraDuelTheme.GoldMetallic,
                            )
                            .clickable(onClick = dismissBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "↩ 返回盘面",
                        style = tightTextStyle(EraDuelTheme.TextSecondary, 11.sp, FontWeight.SemiBold),
                    )
                }
            }
        }

        // 全屏 3D 触摸倾角超清赏卡模式
        if (zoomArtOpen && artBmp != null) {
            MdFullScreen3dFoilZoomViewer(
                bitmap = artBmp!!,
                title = detail.headerTitle,
                cardId = detail.cardId,
                cardSeed = cardSeed,
                foilKind = inspectFoil,
                superResEnabled = superResEnabled,
                baseTimeProvider = foilTimeProvider,
                onCycleFoil = cycleInspectFoil,
                onClose = { zoomArtOpen = false },
            )
        }
    }
}

@Composable
private fun MdInspectorHeaderRow(
    detail: DuelCardInspectState,
    isOpp: Boolean,
    inspectFoil: DuelCardFoilKind,
    onCycleFoil: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            modifier = Modifier.weight(1f).padding(end = 6.dp),
            shape = EraDuelTheme.bevelShape(5.dp),
            color = Color(0x8F080C1C),
            border =
                BorderStroke(
                    0.7.dp,
                    (if (isOpp) EraDuelTheme.OppRed else EraDuelTheme.PlayerCyan).copy(alpha = 0.65f),
                ),
        ) {
            Text(
                text = "✦ ${detail.headerTitle}",
                style = hsrTitleStyle(if (isOpp) EraDuelTheme.OppRedBright else EraDuelTheme.PlayerCyanBright, 12.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val foilLabel =
                when (inspectFoil) {
                    DuelCardFoilKind.CRIMSON_25TH -> "✦红碎"
                    DuelCardFoilKind.ROYAL_MIRROR -> "✦镜碎"
                    DuelCardFoilKind.NONE -> "原画"
                }
            val foilColor =
                when (inspectFoil) {
                    DuelCardFoilKind.CRIMSON_25TH -> EraDuelTheme.Crimson25thRuby
                    DuelCardFoilKind.ROYAL_MIRROR -> EraDuelTheme.RoyalPrismCyan
                    DuelCardFoilKind.NONE -> EraDuelTheme.TextMuted
                }
            Surface(
                modifier = Modifier.height(25.dp).clickable(onClick = onCycleFoil),
                shape = EraDuelTheme.bevelShape(5.dp),
                color = Color(0x9E090D1E),
                border = BorderStroke(0.75.dp, foilColor.copy(alpha = 0.85f)),
            ) {
                Box(modifier = Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    Text(foilLabel, style = tightTextStyle(foilColor, 9.5.sp, FontWeight.Bold))
                }
            }
            Surface(
                modifier = Modifier.height(25.dp).clickable(onClick = onDismiss),
                shape = EraDuelTheme.bevelShape(5.dp),
                color = Color(0xB84B1024),
                border = BorderStroke(0.8.dp, EraDuelTheme.OppRed.copy(alpha = 0.85f)),
            ) {
                Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                    Text("返回 ✕", style = tightTextStyle(EraDuelTheme.OppRedBright, 9.5.sp, FontWeight.Bold))
                }
            }
        }
    }
}

@Composable
private fun MdInspectorCardArtTile(
    artBmp: android.graphics.Bitmap?,
    title: String,
    inspectFoil: DuelCardFoilKind,
    cardSeed: Float,
    foilTimeProvider: () -> Float,
    superResEnabled: Boolean,
    onOpenZoom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val frameAccent =
        when (inspectFoil) {
            DuelCardFoilKind.CRIMSON_25TH -> EraDuelTheme.Crimson25thRuby
            DuelCardFoilKind.ROYAL_MIRROR -> EraDuelTheme.GoldMetallic
            DuelCardFoilKind.NONE -> EraDuelTheme.GoldHairline
        }
    Box(
        modifier =
            modifier
                .aspectRatio(0.71f)
                .shadow(
                    elevation = 10.dp,
                    shape = RoundedCornerShape(8.dp),
                    ambientColor = frameAccent,
                    spotColor = frameAccent,
                )
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0A0D1B))
                .border(1.35.dp, frameAccent.copy(alpha = 0.90f), RoundedCornerShape(8.dp))
                .mdCardFoilOverlay(
                    foilKind = inspectFoil,
                    seed = cardSeed,
                    timeProvider = foilTimeProvider,
                    cornerDp = 8.dp,
                    intensity = 0.96f,
                )
                .clickable(enabled = artBmp != null, onClick = onOpenZoom),
        contentAlignment = Alignment.Center,
    ) {
        if (artBmp != null) {
            Image(
                bitmap = artBmp.asImageBitmap(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                filterQuality = FilterQuality.High,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.80f, vibrance = 0.09f),
            )
        } else {
            MdCardBackCanvas(modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun MdInspectorActionButton(
    btn: TurnButtonItem,
    pulseAlpha: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = resolveCardActionAccent(btn)
    val code = btn.button.value.trim()
    val isHot = code in setOf("3", "4", "5", "9", "69")
    val bgBrush =
        when {
            code == "69" || btn.label.contains("触摸") || btn.label.contains("触碰") ->
                Brush.horizontalGradient(listOf(Color(0xCC5E133D), Color(0xCC240C24)))
            isHot ->
                Brush.horizontalGradient(listOf(accent.copy(alpha = 0.34f), Color(0xCC111428)))
            else ->
                Brush.horizontalGradient(listOf(Color(0xB8141832), Color(0xB80A0D1E)))
        }

    Box(
        modifier =
            modifier
                .height(41.dp)
                .then(
                    if (isHot) {
                        Modifier.shadow(
                            elevation = (5f + 5f * pulseAlpha).dp,
                            shape = EraDuelTheme.bevelShape(9.dp),
                            ambientColor = accent,
                            spotColor = accent,
                        )
                    } else {
                        Modifier
                    },
                )
                .hsrBevelGlass(
                    cutDp = 9.dp,
                    backgroundBrush = bgBrush,
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(
                                accent.copy(alpha = if (isHot) 0.70f + 0.30f * pulseAlpha else 0.80f),
                                EraDuelTheme.GoldMetallic.copy(alpha = 0.55f),
                            ),
                        ),
                    borderWidth = if (isHot) 1.35.dp else 0.9.dp,
                    accentRim = accent,
                    showCornerTicks = isHot,
                )
                .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatCardActionLabel(btn),
                style = tightTextStyle(Color.White, 11.5.sp, FontWeight.ExtraBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "▸",
                color = accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Black,
            )
        }
    }
}

/**
 * 全屏 3D 触摸倾角赏卡器：
 * 手指在卡面上滑动可实时 3D 旋转倾角并驱动 AGSL 镜碎/红碎光源折射角度，松手柔和弹簧回正！
 */
@Composable
private fun MdFullScreen3dFoilZoomViewer(
    bitmap: android.graphics.Bitmap,
    title: String,
    cardId: Int,
    cardSeed: Float,
    foilKind: DuelCardFoilKind,
    superResEnabled: Boolean,
    baseTimeProvider: () -> Float,
    onCycleFoil: () -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val tiltX = remember { Animatable(0f) }
    val tiltY = remember { Animatable(0f) }

    val interactiveTimeProvider: () -> Float =
        remember(baseTimeProvider) {
            { baseTimeProvider() + tiltY.value * 0.085f + tiltX.value * 0.065f }
        }

    val borderAccent =
        when (foilKind) {
            DuelCardFoilKind.CRIMSON_25TH -> EraDuelTheme.Crimson25thRuby
            DuelCardFoilKind.ROYAL_MIRROR -> EraDuelTheme.RoyalPrismCyan
            DuelCardFoilKind.NONE -> EraDuelTheme.GoldMetallic
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0xEB04050C))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width * 0.5f, size.height * 0.5f)
            drawCircle(
                brush = Brush.radialGradient(listOf(borderAccent.copy(alpha = 0.22f), Color.Transparent), c, size.minDimension * 0.56f),
                radius = size.minDimension * 0.56f,
                center = c,
            )
        }

        Box(
            modifier =
                Modifier
                    .fillMaxHeight(0.86f)
                    .aspectRatio(0.69f)
                    .graphicsLayer {
                        rotationX = tiltX.value
                        rotationY = tiltY.value
                        cameraDistance = 16f * density
                    }
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragEnd = {
                                scope.launch {
                                    launch { tiltX.animateTo(0f, spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMediumLow)) }
                                    launch { tiltY.animateTo(0f, spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMediumLow)) }
                                }
                            },
                            onDragCancel = {
                                scope.launch {
                                    launch { tiltX.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)) }
                                    launch { tiltY.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)) }
                                }
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            scope.launch {
                                tiltY.snapTo((tiltY.value + dragAmount.x * 0.14f).coerceIn(-20f, 20f))
                                tiltX.snapTo((tiltX.value - dragAmount.y * 0.14f).coerceIn(-18f, 18f))
                            }
                        }
                    }
                    .shadow(
                        elevation = 22.dp,
                        shape = RoundedCornerShape(12.dp),
                        ambientColor = borderAccent,
                        spotColor = borderAccent,
                    )
                    .clip(RoundedCornerShape(12.dp))
                    .border(2.dp, borderAccent, RoundedCornerShape(12.dp))
                    .mdCardFoilOverlay(
                        foilKind = foilKind,
                        seed = cardSeed,
                        timeProvider = interactiveTimeProvider,
                        cornerDp = 12.dp,
                        intensity = 1.05f,
                    ),
        ) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                filterQuality = FilterQuality.High,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.84f, vibrance = 0.10f),
            )
        }

        Row(
            modifier =
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val foilText =
                when (foilKind) {
                    DuelCardFoilKind.CRIMSON_25TH -> "✦ 25周年红碎"
                    DuelCardFoilKind.ROYAL_MIRROR -> "✦ MD镜碎"
                    DuelCardFoilKind.NONE -> "原画模式"
                }
            Surface(
                modifier = Modifier.height(30.dp).clickable(onClick = onCycleFoil),
                shape = EraDuelTheme.bevelShape(6.dp),
                color = borderAccent.copy(alpha = 0.22f),
                border = BorderStroke(0.9.dp, borderAccent),
            ) {
                Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text(foilText, style = tightTextStyle(Color.White, 10.5.sp, FontWeight.Bold))
                }
            }
            Surface(
                modifier = Modifier.height(30.dp).clickable(onClick = onClose),
                shape = EraDuelTheme.bevelShape(6.dp),
                color = Color(0xCC4B1024),
                border = BorderStroke(0.9.dp, EraDuelTheme.OppRed),
            ) {
                Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Text("关闭 ✕", style = tightTextStyle(EraDuelTheme.OppRedBright, 10.5.sp, FontWeight.Bold))
                }
            }
        }

        Text(
            text = "✦ 拖动卡面可 3D 倾斜折射碎闪 · 点击空白处退出" + if (cardId > 0) " · ID $cardId" else "",
            style = tightTextStyle(EraDuelTheme.GoldSoft.copy(alpha = 0.85f), 10.sp, FontWeight.Medium),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        )
    }
}

// =============================================================================
// 2. 星铁战斗锁定攻击目标覆盖层
// =============================================================================

@Composable
internal fun MdAttackTargetOverlay(
    state: DuelAttackTargetState,
    oppName: String,
    pulseAlpha: Float,
    onPickButton: (TurnButtonItem) -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 46.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier =
                    Modifier.hsrBevelGlass(
                        cutDp = 8.dp,
                        backgroundBrush = Brush.horizontalGradient(listOf(Color(0xEB3B091A), Color(0xEB1D0816))),
                        borderBrush =
                            Brush.horizontalGradient(
                                listOf(
                                    EraDuelTheme.CrimsonAttack.copy(alpha = 0.65f + 0.35f * pulseAlpha),
                                    EraDuelTheme.GoldGlow,
                                    EraDuelTheme.CrimsonAttack.copy(alpha = 0.65f + 0.35f * pulseAlpha),
                                ),
                            ),
                        borderWidth = 1.15.dp,
                        accentRim = EraDuelTheme.CrimsonAttack,
                    ),
            ) {
                Text(
                    text = "⚔ 攻击宣言 · 点击场上星环锁定的攻击目标",
                    style = tightTextStyle(Color(0xFFFFD8E2), 11.sp, FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 5.5.dp),
                )
            }

            state.directAttackButton?.let { directBtn ->
                Box(
                    modifier =
                        Modifier
                            .height(40.dp)
                            .shadow(
                                elevation = (7f + 6f * pulseAlpha).dp,
                                shape = EraDuelTheme.bevelShape(9.dp),
                                ambientColor = EraDuelTheme.CrimsonAttack,
                                spotColor = EraDuelTheme.GoldGlow,
                            )
                            .hsrBevelGlass(
                                cutDp = 9.dp,
                                backgroundBrush =
                                    Brush.horizontalGradient(listOf(Color(0xF299123B), Color(0xF25C0B27), Color(0xF299123B))),
                                borderBrush =
                                    Brush.horizontalGradient(
                                        listOf(EraDuelTheme.GoldGlow, Color.White, EraDuelTheme.GoldGlow),
                                    ),
                                borderWidth = 1.5.dp,
                                accentRim = EraDuelTheme.GoldGlow,
                                showCornerTicks = true,
                            )
                            .clickable { onPickButton(directBtn) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "⚔ 直接攻击 $oppName · DIRECT ATTACK",
                        style = hsrTitleStyle(Color.White, 12.5.sp, FontWeight.Black),
                        modifier = Modifier.padding(horizontal = 22.dp),
                    )
                }
            } ?: state.directAttackDisabledReason?.let { reason ->
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Color(0xCC0C0E1E),
                    border = BorderStroke(0.65.dp, EraDuelTheme.GoldHairline),
                ) {
                    Text(
                        text = "直接攻击不可：$reason",
                        style = tightTextStyle(EraDuelTheme.TextMuted, 9.5.sp),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.5.dp),
                    )
                }
            }
        }

        Row(
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
                    .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            state.targetButtonsBySlot.forEach { (slot, btn) ->
                val slotTag =
                    when (slot) {
                        EX_LEFT_SLOT -> "EX-L"
                        EX_RIGHT_SLOT -> "EX-R"
                        else -> "#${slot + 1}"
                    }
                Box(
                    modifier =
                        Modifier
                            .height(35.dp)
                            .hsrBevelGlass(
                                cutDp = 7.dp,
                                backgroundBrush = Brush.horizontalGradient(listOf(Color(0xEB66102B), Color(0xEB2F0A1B))),
                                borderBrush = Brush.horizontalGradient(listOf(EraDuelTheme.CrimsonAttack, EraDuelTheme.GoldMetallic)),
                                borderWidth = 1.dp,
                                accentRim = EraDuelTheme.CrimsonAttack,
                            )
                            .clickable { onPickButton(btn) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "⚔ $slotTag ${btn.label.take(10)}",
                        style = tightTextStyle(Color.White, 11.sp, FontWeight.Bold),
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
            state.cancelButton?.let { cancelBtn ->
                Box(
                    modifier =
                        Modifier
                            .height(35.dp)
                            .hsrBevelGlass(
                                cutDp = 7.dp,
                                backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                                borderBrush = EraDuelTheme.SelfBorderBrush,
                                borderWidth = 1.dp,
                                accentRim = EraDuelTheme.PlayerCyan,
                            )
                            .clickable { onPickButton(cancelBtn) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "✕ 取消攻击",
                        style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 11.5.sp, FontWeight.Bold),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }
}

// =============================================================================
// 3. 星铁黑曜磨砂通用选卡 / 额外卡组 / 墓地除外 / 召唤限制 / 纹章弹窗
// =============================================================================

@Composable
internal fun MdChoiceAndListOverlay(
    title: String,
    contextLines: List<TurnDisplayLine>,
    items: List<TurnButtonItem>,
    navItems: List<TurnButtonItem>,
    generation: Long,
    isLandscape: Boolean,
    onPickButton: (TurnButtonItem) -> Unit,
    onPickInlineButton: (TurnButton) -> Unit,
    gameDir: String? = null,
    snapshot: EraDuelSnapshot? = null,
    choiceMeta: Map<String, Pair<Int, String>> = emptyMap(),
) {
    var peekBoard by remember(title, items.size) { mutableStateOf(false) }

    if (peekBoard) {
        Box(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .height(38.dp)
                        .hsrBevelGlass(
                            cutDp = 9.dp,
                            backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                            borderBrush = EraDuelTheme.GoldBorderBrush,
                            borderWidth = 1.2.dp,
                            accentRim = EraDuelTheme.GoldGlow,
                        )
                        .clickable { peekBoard = false },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "↩ 返回「$title」",
                    style = tightTextStyle(EraDuelTheme.GoldSoft, 11.5.sp, FontWeight.Bold),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
        return
    }

    val isCompactConfirm = items.size <= 3 && contextLines.size <= 5 && navItems.isEmpty()

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x9604050E)),
        contentAlignment = Alignment.Center,
    ) {
        val panelSizeModifier =
            if (isCompactConfirm) {
                Modifier.widthIn(min = 320.dp, max = 460.dp).fillMaxWidth(0.72f)
            } else {
                Modifier
                    .widthIn(max = if (isLandscape) 800.dp else 520.dp)
                    .fillMaxWidth(if (isLandscape) 0.90f else 0.94f)
                    .fillMaxHeight(if (isLandscape) 0.86f else 0.82f)
            }
        Column(
            modifier =
                panelSizeModifier
                    .shadow(
                        elevation = 16.dp,
                        shape = EraDuelTheme.bevelShape(12.dp),
                        ambientColor = EraDuelTheme.GoldGlow.copy(alpha = 0.22f),
                    )
                    .hsrBevelGlass(
                        cutDp = 12.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = EraDuelTheme.GoldBorderBrush,
                        borderWidth = 1.15.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                        showCornerTicks = true,
                    )
                    .padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val countSuffix = if (items.isNotEmpty()) " (${items.size})" else ""
                Text(
                    text = "✦ $title$countSuffix",
                    style = hsrTitleStyle(EraDuelTheme.GoldSoft, 13.sp, FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    modifier = Modifier.height(26.dp).clickable { peekBoard = true },
                    shape = EraDuelTheme.bevelShape(5.dp),
                    color = EraDuelTheme.PlayerCyanDeep.copy(alpha = 0.72f),
                    border = BorderStroke(0.75.dp, EraDuelTheme.PlayerCyan),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = "👁 查看盘面",
                            style = tightTextStyle(EraDuelTheme.PlayerCyanBright, 10.sp, FontWeight.Bold),
                        )
                    }
                }
            }

            if (contextLines.isNotEmpty()) {
                val ctxMod =
                    when {
                        items.isEmpty() -> Modifier.weight(1f).fillMaxWidth()
                        isCompactConfirm -> Modifier.fillMaxWidth().heightIn(max = 112.dp)
                        else -> Modifier.fillMaxWidth().heightIn(max = 98.dp)
                    }
                LazyColumn(
                    modifier =
                        ctxMod
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xBD070916))
                            .border(0.65.dp, EraDuelTheme.GoldHairline, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(contextLines, key = { "mctx_${it.uid}" }) { line ->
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

            if (items.isNotEmpty()) {
                val choiceOptions =
                    remember(items, choiceMeta, snapshot?.lineUid) {
                        EraDuelChoiceOptionResolver.resolveChoiceOptions(
                            items = items,
                            protocolMeta = choiceMeta,
                            snapshot = snapshot,
                        )
                    }
                val hasAnyCardArt = remember(choiceOptions) { choiceOptions.any { it.hasCardArt } }
                val cols =
                    when {
                        isCompactConfirm -> choiceOptions.size.coerceIn(1, 2)
                        hasAnyCardArt -> if (isLandscape) 2 else 1
                        choiceOptions.any { it.displayTitle.length > 16 } -> if (isLandscape) 2 else 1
                        isLandscape -> 3
                        else -> 2
                    }
                val gridMod =
                    if (isCompactConfirm) {
                        Modifier.fillMaxWidth().heightIn(max = 148.dp)
                    } else {
                        Modifier.weight(1f).fillMaxWidth()
                    }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(cols),
                    modifier = gridMod,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    itemsIndexed(
                        choiceOptions,
                        key = { idx, opt -> "${idx}_${opt.code}\u0000${opt.cardId}\u0000${opt.displayTitle}" },
                    ) { _, opt ->
                        MdChoiceOptionCardTile(
                            option = opt,
                            gameDir = gameDir,
                            onClick = { onPickButton(opt.button) },
                        )
                    }
                }
            }

            if (navItems.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    navItems.forEach { nav ->
                        val isReturn =
                            nav.button.value.trim() in setOf("100", "-100", "9999") ||
                                nav.label.contains("返回")
                        val accent = if (isReturn) EraDuelTheme.OppRed else EraDuelTheme.PlayerCyan
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .height(35.dp)
                                    .hsrBevelGlass(
                                        cutDp = 7.dp,
                                        backgroundBrush =
                                            Brush.horizontalGradient(listOf(accent.copy(alpha = 0.24f), Color(0xCC111428))),
                                        borderBrush = Brush.horizontalGradient(listOf(accent, EraDuelTheme.GoldHairline)),
                                        borderWidth = 0.9.dp,
                                        accentRim = accent,
                                    )
                                    .clickable { onPickButton(nav) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = nav.label,
                                style = tightTextStyle(Color.White, 11.5.sp, FontWeight.Bold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MdChoiceOptionCardTile(
    option: DuelChoiceCardOption,
    gameDir: String?,
    onClick: () -> Unit,
) {
    val parsed = parseHexColor(option.button.color)
    val accent = parsed ?: EraDuelTheme.PlayerCyan
    val thumbBmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (option.hasCardArt) (if (option.artId > 0) option.artId else option.cardId) else 0,
        altArt = option.altArt,
        maxDim = EraDuelCardArtLoader.THUMB_ART_MAX_DIM,
    )

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (option.hasCardArt) 58.dp else 42.dp)
                .hsrBevelGlass(
                    cutDp = 7.dp,
                    backgroundBrush =
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.16f), Color(0xCC0D1024)),
                        ),
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.80f), EraDuelTheme.GoldHairline),
                        ),
                    borderWidth = 0.85.dp,
                    accentRim = accent,
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (option.hasCardArt) {
                Box(
                    modifier =
                        Modifier
                            .width(36.dp)
                            .height(50.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xCC070916))
                            .border(0.7.dp, accent.copy(alpha = 0.72f), RoundedCornerShape(4.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    val bmp = thumbBmp
                    if (bmp != null && !bmp.isRecycled) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = option.displayTitle,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            filterQuality = FilterQuality.Medium,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            text = option.zoneTag?.take(2) ?: "CARD",
                            style = tightTextStyle(accent.copy(alpha = 0.8f), 8.sp, FontWeight.Bold),
                            maxLines = 1,
                        )
                    }
                }
            } else {
                Box(
                    modifier =
                        Modifier
                            .width(2.5.dp)
                            .height(18.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(accent),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    option.zoneTag?.let { zone ->
                        Surface(
                            shape = RoundedCornerShape(3.dp),
                            color = accent.copy(alpha = 0.20f),
                            border = BorderStroke(0.55.dp, accent.copy(alpha = 0.72f)),
                        ) {
                            Text(
                                text = zone,
                                style = tightTextStyle(accent, 8.5.sp, FontWeight.Bold),
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Text(
                        text = option.displayTitle,
                        style = tightTextStyle(parsed ?: EraDuelTheme.TextPrimary, 11.5.sp, FontWeight.SemiBold),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                option.effectSummary?.let { summary ->
                    Text(
                        text = summary,
                        style = tightTextStyle(EraDuelTheme.TextMuted, 9.5.sp, FontWeight.Normal),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (option.code.isNotEmpty() && option.code.length <= 5) {
                Text(
                    text = "#${option.code}",
                    style = tightTextStyle(EraDuelTheme.TextMuted, 9.sp, FontWeight.Normal, FontFamily.Monospace),
                )
            }
        }
    }
}

// =============================================================================
// 4. 星铁鎏金双轨决斗演出播报横幅（PRINTW 等待推进）
// =============================================================================

@Composable
internal fun MdDuelNarrationBanner(
    lines: List<String>,
    onTapAdvance: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTapAdvance,
                ),
    ) {
        Column(
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .widthIn(min = 320.dp, max = 620.dp)
                    .fillMaxWidth(0.76f)
                    .shadow(
                        elevation = 14.dp,
                        shape = EraDuelTheme.bevelShape(10.dp),
                        ambientColor = EraDuelTheme.GoldGlow.copy(alpha = 0.25f),
                    )
                    .hsrBevelGlass(
                        cutDp = 10.dp,
                        backgroundBrush = EraDuelTheme.GlassElevatedBrush,
                        borderBrush = EraDuelTheme.GoldBorderBrush,
                        borderWidth = 1.15.dp,
                        accentRim = EraDuelTheme.GoldGlow,
                        showCornerTicks = true,
                    )
                    .padding(horizontal = 18.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val displayLines = lines.ifEmpty { listOf("星穹决斗演算推进中…") }
            displayLines.takeLast(4).forEach { line ->
                Text(
                    text = line,
                    style = tightTextStyle(EraDuelTheme.TextPrimary, 12.sp, FontWeight.Medium),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = "✦ 点击任意处继续 ▸",
                style = tightTextStyle(EraDuelTheme.GoldSoft, 9.5.sp, FontWeight.Bold),
            )
        }
    }
}

internal fun resolveCardActionAccent(btn: TurnButtonItem): Color {
    val code = btn.button.value.trim()
    val l = btn.label
    return when {
        code == "69" || l.contains("触摸") || l.contains("触碰") -> EraDuelTheme.PinkTouch
        code == "9" || l.contains("极限") -> EraDuelTheme.CrimsonAttack
        code == "5" && l.contains("攻击") -> EraDuelTheme.CrimsonAttack
        code in setOf("3", "4", "5") || l.contains("发动") || l.contains("特殊召唤") -> EraDuelTheme.GoldGlow
        code == "6" || l.contains("灵摆") -> EraDuelTheme.FrameSpell
        code == "1" || l.contains("召唤") || l.contains("表示") -> EraDuelTheme.CyanSummon
        code == "2" || l.contains("盖放") -> EraDuelTheme.FrameSpell
        code == "10" || l.contains("生成物") -> EraDuelTheme.VioletAccent
        else -> EraDuelTheme.PlayerCyan
    }
}

internal fun formatCardActionLabel(btn: TurnButtonItem): String {
    val code = btn.button.value.trim()
    val clean = btn.label.trim()
    val icon =
        when {
            code == "69" || clean.contains("触摸") || clean.contains("触碰") -> "❤ "
            code == "5" && clean.contains("攻击") -> "⚔ "
            code == "9" -> "🔥 "
            code in setOf("3", "4", "5") -> "✦ "
            code == "1" && clean.contains("召唤") -> "✦ "
            code == "1" && clean.contains("表示") -> "⟳ "
            code == "2" -> "◧ "
            code == "6" -> "◈ "
            else -> ""
        }
    return "$icon$clean"
}
