@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
    "UnusedParameter",
)

package com.mistbell.tavern.v3.feature.era

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.ui.EraCharacter
import com.mistbell.tavern.v3.feature.era.ui.EraFuncIcon
import com.mistbell.tavern.v3.feature.era.ui.EraIconKey
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTypography
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaCard
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaSectionTitle
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.findLoadoutTriggerButton
import com.mistbell.tavern.v3.feature.era.ui.isSameCharacterName
import com.mistbell.tavern.v3.feature.era.ui.stigmaFrostedGlass
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * 舞台顶部角色切换与同行状态栏：采用通透黑曜磨砂胶囊 + 方向性受光香槟金棱边。
 */
@Suppress("ReturnCount")
@Composable
internal fun EraCharacterBar(
    characters: List<EraCharacter>,
    currentTargetName: String? = null,
    onPickCharacter: ((EraCharacter) -> Unit)? = null,
    onOpenCompanions: (() -> Unit)? = null,
) {
    val companions = characters.filter { it.isCompanion }
    val cleanTarget = currentTargetName?.trim().orEmpty()
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (companions.isNotEmpty() && onOpenCompanions != null) {
            val compInteraction = remember { MutableInteractionSource() }
            Row(
                modifier =
                    Modifier
                        .stigmaPressScale(interactionSource = compInteraction, pressedScale = 0.94f)
                        .stigmaFrostedGlass(
                            shape = StigmaShape.Pill,
                            backgroundBrush =
                                Brush.horizontalGradient(
                                    listOf(StigmaPalette.EmeraldSoft, Color(0x8810252C)),
                                ),
                            borderBrush =
                                Brush.horizontalGradient(
                                    listOf(StigmaPalette.EmeraldBorder, Color(0x28FFFFFF)),
                                ),
                            borderWidth = 0.75.dp,
                            accentRim = StigmaPalette.Emerald,
                            showSpecularSheen = false,
                        )
                        .clickable(
                            interactionSource = compInteraction,
                            indication = null,
                            onClick = onOpenCompanions,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "◈ 同行(${companions.size}) ›",
                    color = StigmaPalette.Emerald,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
        characters.take(8).forEachIndexed { index, character ->
            val chipInteraction = remember { MutableInteractionSource() }
            val isActiveTarget =
                if (cleanTarget.isNotEmpty()) {
                    isSameCharacterName(cleanTarget, character.name)
                } else {
                    index == 0
                }
            val bgBrush =
                when {
                    character.isCompanion ->
                        Brush.horizontalGradient(listOf(StigmaPalette.EmeraldSoft, Color(0x9411222C)))
                    isActiveTarget -> StigmaBrushes.FrostedFloat
                    else -> Brush.horizontalGradient(listOf(Color(0x5E141326), Color(0x700B0B17)))
                }
            val borderBrush =
                when {
                    character.isCompanion ->
                        Brush.horizontalGradient(listOf(StigmaPalette.EmeraldBorder, Color(0x28FFFFFF)))
                    isActiveTarget -> StigmaBrushes.GoldBorder
                    else -> StigmaBrushes.HairlineBorder
                }
            val nameColor =
                when {
                    character.isCompanion -> StigmaPalette.Emerald
                    isActiveTarget -> StigmaPalette.StigmaGoldBright
                    else -> StigmaPalette.TextSecondary
                }
            val rimColor =
                when {
                    character.isCompanion -> StigmaPalette.Emerald
                    isActiveTarget -> StigmaPalette.StigmaGoldBright
                    else -> Color.White
                }
            Row(
                modifier =
                    Modifier
                        .stigmaPressScale(interactionSource = chipInteraction, pressedScale = 0.94f)
                        .stigmaFrostedGlass(
                            shape = StigmaShape.Pill,
                            backgroundBrush = bgBrush,
                            borderBrush = borderBrush,
                            borderWidth = if (isActiveTarget || character.isCompanion) 0.75.dp else 0.55.dp,
                            accentRim = rimColor,
                            showSpecularSheen = isActiveTarget,
                        )
                        .clickable(
                            interactionSource = chipInteraction,
                            indication = null,
                            enabled = onPickCharacter != null,
                        ) { onPickCharacter?.invoke(character) }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (character.isCompanion) {
                    Text(
                        text = "◈ ",
                        color = StigmaPalette.Emerald,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                    )
                } else if (isActiveTarget) {
                    Text(
                        text = "✦ ",
                        color = StigmaPalette.StigmaGoldBright,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                    )
                }
                Text(
                    text = character.name,
                    color = nameColor,
                    fontSize = 11.5.sp,
                    fontWeight = if (isActiveTarget || character.isCompanion) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                )
                character.favor?.let { favor ->
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "♥$favor",
                        color = StigmaPalette.RoseAccent,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 极简舞台侧栏：平时 100% 净空释放角色立绘，仅在满足幽会条件或处于幽会态时浮现磨砂胶囊。
 */
@Composable
internal fun EraSideRails(
    intimate: Boolean,
    currentPlace: String? = null,
    talk: TurnButtonItem?,
    companion: TurnButtonItem? = null,
    companionCount: Int = 0,
    date: TurnButtonItem? = null,
    intimateEntry: TurnButtonItem?,
    exitIntimate: TurnButtonItem?,
    onPick: (TurnButtonItem) -> Unit,
    onOpenCompanions: (() -> Unit)? = null,
    onOpenMap: (() -> Unit)? = null,
    onOpenItems: (() -> Unit)? = null,
) {
    val hasLeftAction = if (intimate) (talk != null || exitIntimate != null) else intimateEntry != null
    if (!hasLeftAction) return

    val pulse by
        rememberInfiniteTransition(label = "intimatePulse").animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
            label = "intimatePulseAlpha",
        )

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 14.dp)
                    .displayCutoutPadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {},
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!intimate) {
                intimateEntry?.let { entry ->
                    SideRailPill(
                        icon = "♥",
                        label = "进入幽会",
                        accent = StigmaPalette.RoseAccent.copy(alpha = pulse),
                        enabled = true,
                        bgColor = StigmaPalette.RoseSoft,
                    ) { onPick(entry) }
                }
            } else {
                talk?.let {
                    SideRailPill(
                        icon = "✦",
                        label = "耳语",
                        accent = StigmaPalette.RoseAccent,
                        enabled = true,
                        bgColor = StigmaPalette.GlassSoft,
                    ) { onPick(it) }
                }
                exitIntimate?.let {
                    SideRailPill(
                        icon = "‹",
                        label = it.label.take(4),
                        accent = StigmaPalette.Crimson,
                        enabled = true,
                        bgColor = StigmaPalette.CrimsonSoft,
                    ) { onPick(it) }
                }
            }
        }
    }
}

/** 舞台侧栏通透磨砂胶囊按钮。 */
@Composable
internal fun SideRailPill(
    icon: String,
    label: String,
    accent: Color,
    enabled: Boolean,
    bgColor: Color = StigmaPalette.GlassSoft,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier =
            Modifier
                .height(32.dp)
                .shadow(6.dp, StigmaShape.Pill, ambientColor = accent.copy(alpha = 0.35f))
                .stigmaPressScale(interactionSource = interactionSource, pressedScale = 0.94f)
                .alpha(if (enabled) 1f else 0.45f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush =
                        Brush.horizontalGradient(listOf(bgColor, Color(0x9E0E0D1E))),
                    borderBrush =
                        Brush.horizontalGradient(listOf(accent, accent.copy(alpha = 0.30f))),
                    borderWidth = 0.8.dp,
                    accentRim = accent,
                )
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                )
                .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(text = icon, color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Text(
            text = label,
            color = StigmaPalette.TextPrimary,
            style = EraStigmaTypography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** 主界面功能纯图标条目（商店 / 战备 / BOSS房 / 出击 / 成就 / 休憩 / 培育 / 换装，原指令值不变）。 */
internal data class EraMainFeatureEntry(
    val iconKey: EraIconKey,
    val shortLabel: String,
    val accent: Color,
    val button: TurnButtonItem,
)

private val SHOP_FEATURE_KEYWORDS =
    listOf("商店", "商城", "兑换所", "补给站", "补给商店", "杂货店", "道具屋", "军械库", "SHOP")
private val COMBAT_FEATURE_KEYWORDS =
    listOf("区域出击", "战斗出击", "探索出击", "讨伐出击", "副本出击", "出击", "出擊", "开始战斗")
private val DUMMY_FEATURE_KEYWORDS =
    listOf("BOSS 房", "BOSS房", "无限木桩", "木桩测伤", "练习木桩", "训练木桩", "木桩", "测伤", "打桩", "DUMMY")
private val ACHIEVEMENT_FEATURE_KEYWORDS =
    listOf("成就词条", "成就", "里程碑", "奖杯", "勋章")
private val REST_FEATURE_KEYWORDS =
    listOf("休憩", "休息", "休整")
private val GROWTH_FEATURE_KEYWORDS =
    listOf("道具培育", "培育", "养成", "突破培养")
private val OUTFIT_FEATURE_KEYWORDS =
    listOf("换装差分", "换装", "更衣", "服装切换")
private val FEATURE_EXCLUDE_KEYWORDS =
    listOf("说明", "帮助", "日志", "记录", "履历", "能力", "设置", "设定", "测试补给")

private fun cleanFeatureLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

/** 从当前回合按钮按通用语义提取 商店/战备/BOSS房/出击/成就/休憩/培育/换装 八大功能图标入口。 */
internal fun resolveMainFeatureEntries(allButtons: List<TurnButtonItem>): List<EraMainFeatureEntry> {
    if (allButtons.isEmpty()) return emptyList()
    val entries = ArrayList<EraMainFeatureEntry>(8)
    val usedValues = HashSet<String>()

    fun findMatch(
        keywords: List<String>,
        preferredIds: Set<String> = emptySet(),
        extraExcludes: List<String> = emptyList(),
    ): TurnButtonItem? =
        allButtons.firstOrNull { btn ->
            val v = btn.button.value.trim()
            if (v in usedValues) return@firstOrNull false
            val clean = cleanFeatureLabel(btn.label)
            if (clean.isEmpty()) return@firstOrNull false
            val hit = (v in preferredIds) || keywords.any { clean.contains(it, ignoreCase = true) }
            val blocked =
                FEATURE_EXCLUDE_KEYWORDS.any { clean.contains(it, ignoreCase = true) } ||
                    extraExcludes.any { clean.contains(it, ignoreCase = true) }
            hit && !blocked
        }

    findMatch(SHOP_FEATURE_KEYWORDS, preferredIds = setOf("801"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.SHOP, "商店", StigmaPalette.StigmaGoldBright, btn)
    }
    findLoadoutTriggerButton(allButtons)?.takeIf { it.button.value.trim() !in usedValues }?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.LOADOUT, "战备", StigmaPalette.StarlightHighlight, btn)
    }
    findMatch(DUMMY_FEATURE_KEYWORDS, preferredIds = setOf("411"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.DUMMY, "BOSS房", StigmaPalette.CyanGlow, btn)
    }
    findMatch(
        COMBAT_FEATURE_KEYWORDS,
        preferredIds = setOf("410"),
        extraExcludes = listOf("木桩", "测伤", "BOSS 房", "BOSS房"),
    )?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.COMBAT, "出击", StigmaPalette.Crimson, btn)
    }
    findMatch(ACHIEVEMENT_FEATURE_KEYWORDS, preferredIds = setOf("413"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.ACHIEVEMENT, "成就", StigmaPalette.StigmaGold, btn)
    }
    findMatch(REST_FEATURE_KEYWORDS, preferredIds = setOf("403"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.REST, "休憩", StigmaPalette.Emerald, btn)
    }
    findMatch(GROWTH_FEATURE_KEYWORDS, preferredIds = setOf("412"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.GROWTH, "培育", StigmaPalette.Emerald, btn)
    }
    findMatch(OUTFIT_FEATURE_KEYWORDS, preferredIds = setOf("429"))?.let { btn ->
        usedValues.add(btn.button.value.trim())
        entries += EraMainFeatureEntry(EraIconKey.OUTFIT, "换装", StigmaPalette.RoseAccent, btn)
    }
    return entries
}

/**
 * 右下角上排星铁磨砂功能栏：
 * - 彻底移除 8 个刺眼彩色圆圈描边，所有图标通透悬浮于 38dp 黑曜磨砂玻璃胶囊中；
 * - 按「商店·战备｜BOSS房·出击·成就｜休憩·培育·换装」三段微金丝分隔，按压触发径向星辉光斑。
 */
@Composable
internal fun EraMainFeatureDock(
    entries: List<EraMainFeatureEntry>,
    gameDir: String?,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    Row(
        modifier =
            modifier
                .height(38.dp)
                .shadow(
                    elevation = 8.dp,
                    shape = StigmaShape.Pill,
                    ambientColor = Color(0x70000000),
                    spotColor = Color(0x55000000),
                )
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush =
                        Brush.verticalGradient(
                            listOf(Color(0x8F1B1A33), Color(0xAD100F22), Color(0xBF0B0B18)),
                        ),
                    borderBrush = StigmaBrushes.HairlineBorder,
                    borderWidth = 0.7.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                )
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        entries.forEachIndexed { idx, entry ->
            FeatureDockIconSlot(
                entry = entry,
                gameDir = gameDir,
                onClick = { onPick(entry.button) },
            )
            val isGroupBreak =
                idx < entries.lastIndex &&
                    (entry.iconKey == EraIconKey.LOADOUT || entry.iconKey == EraIconKey.ACHIEVEMENT)
            if (isGroupBreak) {
                Box(
                    modifier =
                        Modifier
                            .padding(horizontal = 3.dp)
                            .width(0.75.dp)
                            .height(14.dp)
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color.Transparent,
                                        StigmaPalette.StigmaGold.copy(alpha = 0.36f),
                                        Color.Transparent,
                                    ),
                                ),
                            ),
                )
            }
        }
    }
}

@Composable
private fun FeatureDockIconSlot(
    entry: EraMainFeatureEntry,
    gameDir: String?,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val glowAlpha by animateFloatAsState(
        targetValue = if (pressed) 0.38f else 0.08f,
        animationSpec = tween(durationMillis = 160),
        label = "featureIconGlow",
    )

    Box(
        modifier =
            Modifier
                .size(32.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.86f)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(entry.accent.copy(alpha = glowAlpha), Color.Transparent),
                        center = c,
                        radius = size.minDimension * 0.54f,
                    ),
                radius = size.minDimension * 0.54f,
                center = c,
            )
        }
        EraFuncIcon(
            iconKey = entry.iconKey,
            gameDir = gameDir,
            size = 20.dp,
            accent = entry.accent,
            showFrame = false,
            contentDescription = entry.shortLabel,
        )
    }
}

/** 同行名单弹窗：星铁磨砂卡片容器 + 衬线标题 + 金线描边操作按钮。 */
@Composable
internal fun EraCompanionRosterDialog(
    characters: List<EraCharacter>,
    currentTargetName: String?,
    dismissButton: TurnButtonItem?,
    inviteButton: TurnButtonItem?,
    dateButton: TurnButtonItem? = null,
    forceDismissEnabled: Boolean = false,
    onForceDismissAll: (() -> Unit)? = null,
    canSwitchCharacter: (EraCharacter) -> Boolean,
    onSwitchCharacter: (EraCharacter) -> Unit,
    onDismissCompanion: (EraCharacter) -> Unit,
    onPickCompanionAction: (TurnButtonItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val companions = characters.filter { it.isCompanion }
    val sameRoomOthers = characters.filterNot { it.isCompanion }
    val cleanCurrentTarget = currentTargetName?.trim().orEmpty()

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
                    .widthIn(min = 320.dp, max = 500.dp)
                    .fillMaxWidth(0.86f)
                    .heightIn(max = 380.dp)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = StigmaShape.Dialog,
            borderBrush = StigmaBrushes.GoldBorder,
            contentPadding = PaddingValues(16.dp),
            shimmerEnabled = true,
            ornamental = true,
            animateEnter = true,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StigmaSectionTitle(
                    title = "同行名单 (${companions.size})",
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

            Spacer(modifier = Modifier.height(10.dp))

            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (companions.isEmpty()) {
                    Text(
                        text = "当前没有正在同行的角色。",
                        color = StigmaPalette.TextTertiary,
                        style = EraStigmaTypography.bodyMedium,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    companions.forEach { ch ->
                        val isCurrent =
                            cleanCurrentTarget.isNotEmpty() && isSameCharacterName(cleanCurrentTarget, ch.name)
                        val switchable = canSwitchCharacter(ch)
                        val canDismiss = forceDismissEnabled || dismissButton != null || (!isCurrent && switchable)
                        CompanionRosterRow(
                            character = ch,
                            isCurrentTarget = isCurrent,
                            switchable = switchable && !isCurrent,
                            dismissible = canDismiss,
                            onSwitch = { onSwitchCharacter(ch) },
                            onDismissCompanion = { onDismissCompanion(ch) },
                        )
                    }
                }
                if (sameRoomOthers.isNotEmpty()) {
                    Text(
                        text = "同室其他角色 (${sameRoomOthers.size})",
                        color = StigmaPalette.StarlightHighlight,
                        style = EraStigmaTypography.labelSmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    sameRoomOthers.forEach { ch ->
                        val isCurrent =
                            cleanCurrentTarget.isNotEmpty() && isSameCharacterName(cleanCurrentTarget, ch.name)
                        CompanionRosterRow(
                            character = ch,
                            isCurrentTarget = isCurrent,
                            switchable = canSwitchCharacter(ch) && !isCurrent,
                            dismissible = false,
                            onSwitch = { onSwitchCharacter(ch) },
                            onDismissCompanion = {},
                        )
                    }
                }
            }

            if (onForceDismissAll != null && companions.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                StigmaButton(
                    label = "解除全部同行 (${companions.size})",
                    onClick = onForceDismissAll,
                    modifier = Modifier.fillMaxWidth().height(36.dp),
                    style = StigmaButtonStyle.Danger,
                    compact = true,
                    shape = StigmaShape.Chip,
                )
            }

            val primaryBtn = dismissButton ?: inviteButton
            val isPrimaryDismiss = dismissButton != null
            if (primaryBtn != null || dateButton != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    primaryBtn?.let { btn ->
                        val btnText = if (isPrimaryDismiss) "解除同行" else "✦ ${btn.label}"
                        StigmaButton(
                            label = btnText,
                            onClick = { onPickCompanionAction(btn) },
                            modifier = Modifier.weight(1f).height(36.dp),
                            style = if (isPrimaryDismiss) StigmaButtonStyle.Danger else StigmaButtonStyle.Primary,
                            compact = true,
                            shape = StigmaShape.Chip,
                        )
                    }
                    dateButton?.let { btn ->
                        StigmaButton(
                            label = "♥ ${btn.label}",
                            onClick = { onPickCompanionAction(btn) },
                            modifier = Modifier.weight(1f).height(36.dp),
                            style = StigmaButtonStyle.Gold,
                            compact = true,
                            shape = StigmaShape.Chip,
                        )
                    }
                }
            } else if (companions.isNotEmpty() && onForceDismissAll == null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "当前回合未开放同行/解除指令；可先点「切换」切到同行角色再试",
                    color = StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun CompanionRosterRow(
    character: EraCharacter,
    isCurrentTarget: Boolean,
    switchable: Boolean,
    dismissible: Boolean,
    onSwitch: () -> Unit,
    onDismissCompanion: () -> Unit,
) {
    val accent = if (character.isCompanion) StigmaPalette.Emerald else StigmaPalette.StigmaGold
    val bgBrush =
        if (character.isCompanion) {
            Brush.horizontalGradient(listOf(StigmaPalette.EmeraldSoft, Color(0x94121928)))
        } else {
            StigmaBrushes.FrostedFloat
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush =
                        Brush.horizontalGradient(
                            listOf(
                                accent.copy(alpha = if (character.isCompanion) 0.65f else 0.35f),
                                Color(0x1CFFFFFF),
                            ),
                        ),
                    borderWidth = 0.7.dp,
                    accentRim = accent,
                    showSpecularSheen = character.isCompanion,
                )
                .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier.weight(1f),
        ) {
            Box(
                modifier =
                    Modifier
                        .width(2.5.dp)
                        .height(18.dp)
                        .clip(StigmaShape.Pill)
                        .background(accent),
            )
            Text(
                text = character.name,
                color = if (character.isCompanion) StigmaPalette.Emerald else StigmaPalette.TextPrimary,
                fontSize = 12.sp,
                fontWeight = if (character.isCompanion) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isCurrentTarget) {
                Text(
                    text = "当前",
                    color = StigmaPalette.StigmaGoldBright,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
            character.favor?.let { fav ->
                Text(text = "♥$fav", color = StigmaPalette.RoseAccent, fontSize = 11.sp, maxLines = 1)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (switchable) {
                StigmaActionChip(
                    label = "切换",
                    onClick = onSwitch,
                    accent = accent,
                    backgroundColor = accent.copy(alpha = 0.16f),
                    height = 25.dp,
                    shape = StigmaShape.Chip,
                )
            }
            if (dismissible) {
                StigmaActionChip(
                    label = "解除",
                    onClick = onDismissCompanion,
                    accent = StigmaPalette.Crimson,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                    height = 25.dp,
                    shape = StigmaShape.Chip,
                )
            }
        }
    }
}
