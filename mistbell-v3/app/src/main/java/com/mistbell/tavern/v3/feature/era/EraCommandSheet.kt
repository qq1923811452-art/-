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

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.ui.EraFuncIcon
import com.mistbell.tavern.v3.feature.era.ui.EraIconKey
import com.mistbell.tavern.v3.feature.era.ui.EraTab
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaCard
import com.mistbell.tavern.v3.feature.era.ui.StigmaDivider
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaSectionTitle
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.StigmaTabPill
import com.mistbell.tavern.v3.feature.era.ui.accent
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import com.mistbell.tavern.v3.feature.era.ui.toIconKey

/**
 * 底部星铁风通透磨砂主操作栏：
 * - 取消逐按钮彩色圆环边框，令 11 枚星芒象牙金图标通透悬浮于一体化黑曜磨砂胶囊中；
 * - 仅在按压或激活态亮起柔和径向背光与底部微光指示条，三分组以细金星点丝线优雅分隔。
 */
@Composable
internal fun EraCommandCapsule(
    categories: List<EraTab>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onTabCenter: ((Int, Float) -> Unit)? = null,
    onTalk: (() -> Unit)? = null,
    onOpenMap: (() -> Unit)? = null,
    onOpenSummon: (() -> Unit)? = null,
    onOpenCharaPanel: (() -> Unit)? = null,
    inputOpen: Boolean = false,
    onToggleInput: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    gameDir: String? = null,
) {
    Row(
        modifier =
            Modifier
                .height(42.dp)
                .shadow(
                    elevation = 10.dp,
                    shape = StigmaShape.Pill,
                    ambientColor = Color(0x80000000),
                    spotColor = Color(0x66000000),
                )
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush =
                        Brush.verticalGradient(
                            listOf(Color(0x9E191830), Color(0xBA0F0E20), Color(0xCC0A0A17)),
                        ),
                    borderBrush = StigmaBrushes.HairlineBorder,
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                )
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 1. 常驻核心组：会话 / 地图 / 召唤 / 角色
        DockPureIconButton(
            iconKey = EraIconKey.CHAT,
            gameDir = gameDir,
            accent = StigmaPalette.StarlightHighlight,
            active = false,
            enabled = onTalk != null,
            contentDescription = "会话",
            onClick = { onTalk?.invoke() },
        )
        if (onOpenMap != null) {
            DockPureIconButton(
                iconKey = EraIconKey.MAP,
                gameDir = gameDir,
                accent = StigmaPalette.StigmaGoldBright,
                active = false,
                enabled = true,
                contentDescription = "地图",
                onClick = onOpenMap,
            )
        }
        if (onOpenSummon != null) {
            DockPureIconButton(
                iconKey = EraIconKey.SUMMON,
                gameDir = gameDir,
                accent = StigmaPalette.HonkaiViolet,
                active = false,
                enabled = true,
                contentDescription = "召唤",
                onClick = onOpenSummon,
            )
        }
        if (onOpenCharaPanel != null) {
            DockPureIconButton(
                iconKey = EraIconKey.CHARA,
                gameDir = gameDir,
                accent = StigmaPalette.StigmaGold,
                active = false,
                enabled = true,
                contentDescription = "角色",
                onClick = onOpenCharaPanel,
            )
        }

        DockVerticalDivider()

        // 2. 分页互动组：互动 / 亲密 / 生活 / 功能 / 魔法
        categories.forEachIndexed { index, tabItem ->
            val accent = tabItem.accent
            val active = index == selected
            DockPureIconButton(
                iconKey = tabItem.toIconKey(),
                gameDir = gameDir,
                accent = accent,
                active = active,
                enabled = true,
                contentDescription = tabItem.label,
                modifier =
                    Modifier.onGloballyPositioned { coords ->
                        val bounds = coords.boundsInWindow()
                        onTabCenter?.invoke(index, bounds.center.x)
                    },
                onClick = { onSelect(index) },
            )
        }

        if (onToggleInput != null || onOpenSettings != null) {
            DockVerticalDivider()
        }

        // 3. 工具与设置组：输入 / 系统设置
        if (onToggleInput != null) {
            DockPureIconButton(
                iconKey = EraIconKey.INPUT,
                gameDir = gameDir,
                accent = StigmaPalette.StigmaGoldBright,
                active = inputOpen,
                enabled = true,
                contentDescription = "打开输入栏",
                onClick = onToggleInput,
            )
        }
        if (onOpenSettings != null) {
            DockPureIconButton(
                iconKey = EraIconKey.SETTINGS,
                gameDir = gameDir,
                accent = StigmaPalette.StarlightHighlight,
                active = false,
                enabled = true,
                contentDescription = "设置",
                onClick = onOpenSettings,
            )
        }
    }
}

/** 建筑感渐隐金丝分隔线 + 中心微星点。 */
@Composable
private fun DockVerticalDivider() {
    Box(
        modifier = Modifier.padding(horizontal = 4.dp).width(3.dp).height(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .width(0.8.dp)
                    .height(18.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Transparent,
                                StigmaPalette.StigmaGold.copy(alpha = 0.42f),
                                Color.Transparent,
                            ),
                        ),
                    ),
        )
        Box(
            modifier =
                Modifier
                    .size(2.5.dp)
                    .clip(CircleShape)
                    .background(StigmaPalette.StigmaGoldBright.copy(alpha = 0.72f)),
        )
    }
}

/**
 * 无框星铁图标槽：
 * 常态干净无描边圆圈；按压/激活时绽放柔和径向背光并点亮底部能量细线。
 */
@Composable
private fun DockPureIconButton(
    iconKey: EraIconKey,
    gameDir: String?,
    accent: Color,
    active: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val glowStrength by animateFloatAsState(
        targetValue =
            when {
                active -> 1f
                pressed -> 0.75f
                else -> 0f
            },
        animationSpec = tween(durationMillis = 180),
        label = "dockIconGlow",
    )

    Box(
        modifier =
            modifier
                .size(34.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.88f)
                .alpha(if (enabled) 1f else 0.34f)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (glowStrength > 0.02f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val c = Offset(size.width / 2f, size.height / 2f)
                drawCircle(
                    brush =
                        Brush.radialGradient(
                            colors =
                                listOf(
                                    accent.copy(alpha = 0.32f * glowStrength),
                                    accent.copy(alpha = 0.08f * glowStrength),
                                    Color.Transparent,
                                ),
                            center = c,
                            radius = size.minDimension * 0.54f,
                        ),
                    radius = size.minDimension * 0.54f,
                    center = c,
                )
            }
        }
        EraFuncIcon(
            iconKey = iconKey,
            gameDir = gameDir,
            size = 21.dp,
            accent = if (active) accent else accent.copy(alpha = 0.85f),
            showFrame = false,
            contentDescription = contentDescription,
        )
        if (active) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 2.dp)
                        .width(14.dp)
                        .height(2.dp)
                        .clip(StigmaShape.Pill)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Transparent, accent, Color.Transparent),
                            ),
                        ),
            )
        }
    }
}

/** 星铁通透磨砂存档管理弹窗。 */
@Composable
internal fun EraSaveManagerSheet(
    headerText: String,
    modeItems: List<TurnButtonItem>,
    slotItems: List<TurnButtonItem>,
    pageNavItems: List<TurnButtonItem>,
    exitItem: TurnButtonItem?,
    onPick: (TurnButtonItem) -> Unit,
    onClose: () -> Unit,
) {
    val isOccupiedSlot: (TurnButtonItem) -> Boolean = { item ->
        val l = item.label.trim()
        l.isNotEmpty() && !l.all { it in "-－―─—=＿ " }
    }
    val orderedSlots =
        remember(slotItems) {
            slotItems.sortedBy { it.button.value.trim().toIntOrNull() ?: Int.MAX_VALUE }
        }
    val occupiedCount = remember(orderedSlots) { orderedSlots.count(isOccupiedSlot) }
    val isLoadMode = headerText.contains("读取") || headerText.contains("读档")
    var onlyOccupied by remember(headerText) { mutableStateOf(isLoadMode && occupiedCount > 0) }
    val shownSlots =
        remember(orderedSlots, onlyOccupied) {
            if (onlyOccupied) orderedSlots.filter(isOccupiedSlot) else orderedSlots
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color(0x8C060610))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClose,
                ),
        contentAlignment = Alignment.Center,
    ) {
        StigmaCard(
            modifier =
                Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth(0.90f)
                    .fillMaxHeight(0.86f)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = StigmaShape.Dialog,
            backgroundBrush = StigmaBrushes.HeroCard,
            borderBrush = StigmaBrushes.GoldBorder,
            borderWidth = 0.9.dp,
            contentPadding = PaddingValues(14.dp),
            ornamental = true,
            animateEnter = true,
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StigmaSectionTitle(
                        title = headerText,
                        trailingText = "$occupiedCount/${orderedSlots.size}",
                        modifier = Modifier.weight(1f),
                    )
                    val filterLabel =
                        if (onlyOccupied) {
                            "全部 (${orderedSlots.size})"
                        } else {
                            "已有 ($occupiedCount)"
                        }
                    StigmaActionChip(
                        label = filterLabel,
                        onClick = { onlyOccupied = !onlyOccupied },
                        accent = if (onlyOccupied) StigmaPalette.CyanGlow else StigmaPalette.TextSecondary,
                        backgroundColor = if (onlyOccupied) StigmaPalette.CyanSoft else Color(0x52161529),
                        height = 26.dp,
                        shape = StigmaShape.Pill,
                    )
                    StigmaActionChip(
                        label = "✕",
                        onClick = onClose,
                        accent = StigmaPalette.Crimson,
                        backgroundColor = StigmaPalette.CrimsonSoft,
                        height = 26.dp,
                        shape = StigmaShape.Chip,
                    )
                }

                if (modeItems.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        modeItems.forEach { mode ->
                            val clean = normalizeSaveControlLabel(mode.label)
                            val isSelected =
                                (isLoadMode && (clean.contains("读") || clean.contains("取"))) ||
                                    (!isLoadMode && (clean.contains("存") || clean.contains("保")))
                            StigmaTabPill(
                                label = clean,
                                selected = isSelected,
                                accent = StigmaPalette.StigmaGoldBright,
                                height = 28.dp,
                                onClick = { onPick(mode) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(shownSlots, key = { "${it.button.value}\u0000${it.label}" }) { item ->
                        val occupied = isOccupiedSlot(item)
                        val slotCode = item.button.value.trim()
                        val displayText = if (occupied) item.label else "空存档位"
                        val slotInteraction = remember { MutableInteractionSource() }
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 42.dp)
                                    .stigmaPressScale(interactionSource = slotInteraction, pressedScale = 0.98f)
                                    .stigmaFrostedGlass(
                                        shape = StigmaShape.CardSmall,
                                        backgroundBrush =
                                            if (occupied) StigmaBrushes.FrostedFloat else StigmaBrushes.InsetPanel,
                                        borderBrush =
                                            if (occupied) StigmaBrushes.GoldBorder else StigmaBrushes.HairlineBorder,
                                        borderWidth = if (occupied) 0.75.dp else 0.55.dp,
                                        accentRim = StigmaPalette.StigmaGoldBright,
                                        showSpecularSheen = occupied,
                                    )
                                    .clickable(
                                        interactionSource = slotInteraction,
                                        indication = null,
                                    ) { onPick(item) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .width(2.5.dp)
                                        .height(20.dp)
                                        .clip(StigmaShape.Pill)
                                        .background(
                                            if (occupied) StigmaPalette.StigmaGoldBright else Color(0x28FFFFFF),
                                        ),
                            )
                            Box(
                                modifier =
                                    Modifier
                                        .width(44.dp)
                                        .clip(StigmaShape.Chip)
                                        .background(if (occupied) StigmaPalette.StigmaGoldSoft else Color(0x20FFFFFF))
                                        .padding(vertical = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "#$slotCode",
                                    color = if (occupied) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Text(
                                text = displayText,
                                color = if (occupied) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
                                fontSize = 11.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                if (pageNavItems.isNotEmpty() || exitItem != null) {
                    StigmaDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        pageNavItems.forEach { nav ->
                            val navLabel = normalizeSaveControlLabel(nav.label)
                            StigmaActionChip(
                                label = navLabel,
                                onClick = { onPick(nav) },
                                accent = StigmaPalette.CyanGlow,
                                backgroundColor = StigmaPalette.CyanSoft,
                                height = 34.dp,
                                shape = StigmaShape.Chip,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        exitItem?.let { ex ->
                            StigmaButton(
                                label = "返回游戏",
                                onClick = { onPick(ex) },
                                style = StigmaButtonStyle.Glass,
                                compact = true,
                                shape = StigmaShape.Chip,
                                modifier = Modifier.weight(1.3f).height(34.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
