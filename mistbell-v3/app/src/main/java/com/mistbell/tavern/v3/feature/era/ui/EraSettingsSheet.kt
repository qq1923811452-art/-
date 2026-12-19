@file:Suppress(
    "CyclomaticComplexMethod",
    "FunctionNaming",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem

private const val SETTINGS_LANDSCAPE_WIDTH_FRAC = 0.72f
private const val SETTINGS_PORTRAIT_WIDTH_FRAC = 0.92f
private const val SETTINGS_MAX_HEIGHT_FRAC = 0.86f
private val SettingsMaxWidthLandscape = 620.dp
private val SettingsMaxWidthPortrait = 480.dp

private val SAVE_CMD_KEYWORDS = listOf("存档管理", "存档", "读档", "セーブ", "ロード", "SAVE")
private val TEST_SUPPLY_KEYWORDS = listOf("测试补给", "测试资源", "补给测试")
private val ABILITY_SHOW_KEYWORDS = listOf("能力显示", "角色档案", "能力表示")
private val BUILD_OVERVIEW_KEYWORDS = listOf("构筑总览", "自机能力", "能力显示(主角)")
private val GRAPHICS_CMD_KEYWORDS = listOf("绘图设置", "立绘设置", "立绘种类", "显示设定", "背景图片设置", "CONFIG", "SETTING")

/** 从当前回合按钮中解析所有归属于「设置面板」收编的系统指令集合。 */
internal data class EraSettingsResolvedButtons(
    val saveManager: TurnButtonItem?,
    val testSupply: TurnButtonItem?,
    val abilityShow: TurnButtonItem?,
    val buildOverview: TurnButtonItem?,
    val graphicsSetting: TurnButtonItem?,
) {
    /** 返回已由设置面板收编的按钮键集合（"value|label"），供底部栏与快捷设置过滤去重。 */
    fun managedKeys(): Set<String> =
        listOfNotNull(saveManager, testSupply, abilityShow, buildOverview, graphicsSetting)
            .map { "${it.button.value.trim()}|${it.label}" }
            .toSet()
}

private fun cleanSettingsLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

/** 解析归入设置面板的游戏系统按钮（通用匹配：兼容圣痕诸天录与任意标准 Era 作品）。 */
internal fun resolveSettingsButtons(allButtons: List<TurnButtonItem>): EraSettingsResolvedButtons {
    if (allButtons.isEmpty()) {
        return EraSettingsResolvedButtons(null, null, null, null, null)
    }
    val used = HashSet<String>()

    fun pickByIdOrKeywords(
        ids: Set<String>,
        keywords: List<String>,
    ): TurnButtonItem? =
        allButtons.firstOrNull { btn ->
            val v = btn.button.value.trim()
            if (v in used) return@firstOrNull false
            val clean = cleanSettingsLabel(btn.label)
            val hit = v in ids || keywords.any { clean.contains(it, ignoreCase = true) }
            if (hit) used.add(v)
            hit
        }

    val save = pickByIdOrKeywords(setOf("10000"), SAVE_CMD_KEYWORDS)
    val supply = pickByIdOrKeywords(setOf("997"), TEST_SUPPLY_KEYWORDS)
    val ability = pickByIdOrKeywords(setOf("803"), ABILITY_SHOW_KEYWORDS)
    val build = pickByIdOrKeywords(setOf("804"), BUILD_OVERVIEW_KEYWORDS)
    val graphics = pickByIdOrKeywords(emptySet(), GRAPHICS_CMD_KEYWORDS)
    return EraSettingsResolvedButtons(
        saveManager = save,
        testSupply = supply,
        abilityShow = ability,
        buildOverview = build,
        graphicsSetting = graphics,
    )
}

/**
 * 统一系统设置面板（B3 收编）：
 * 集中收纳 存档管理 / 测试补给 / 能力显示 / 构筑总览 / 背景 / 日志 / 绘图设置，
 * 保持主舞台底部纯图标栏清爽无冗余。
 */
@Composable
internal fun EraSettingsOverlay(
    gameDir: String?,
    isLandscape: Boolean,
    autoAdvance: Boolean,
    resolvedButtons: EraSettingsResolvedButtons,
    onPickCommand: (TurnButtonItem) -> Unit,
    onOpenBackground: () -> Unit,
    onOpenLog: () -> Unit,
    onOpenStartupLog: () -> Unit,
    onToggleOrientation: () -> Unit,
    onToggleAutoAdvance: () -> Unit,
    onRefreshPortraits: () -> Unit,
    onOpenGrimoire: () -> Unit,
    onDismiss: () -> Unit,
) {
    val maxWidth = if (isLandscape) SettingsMaxWidthLandscape else SettingsMaxWidthPortrait
    val widthFrac = if (isLandscape) SETTINGS_LANDSCAPE_WIDTH_FRAC else SETTINGS_PORTRAIT_WIDTH_FRAC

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
                    .fillMaxHeight(SETTINGS_MAX_HEIGHT_FRAC)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = StigmaShape.Dialog,
            backgroundBrush = StigmaBrushes.HeroCard,
            borderBrush = StigmaBrushes.GoldBorder,
            borderWidth = 1.dp,
            contentPadding = PaddingValues(14.dp),
            shimmerEnabled = true,
            animateEnter = true,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EraFuncIcon(
                    iconKey = EraIconKey.SETTINGS,
                    gameDir = gameDir,
                    size = 24.dp,
                    accent = StigmaPalette.StarlightHighlight,
                )
                StigmaSectionTitle(
                    title = "系统设置",
                    trailingText = "系统指令与绘图管理",
                    modifier = Modifier.weight(1f),
                )
                StigmaActionChip(
                    label = "关闭 ✕",
                    onClick = onDismiss,
                    accent = StigmaPalette.Crimson,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                    height = 26.dp,
                    shape = StigmaShape.Chip,
                )
            }

            StigmaDivider(modifier = Modifier.padding(vertical = 8.dp))

            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 分组 1：游戏系统项（存档管理 / 测试补给 / 能力显示 / 构筑总览）
                SettingsGroupCard(title = "游戏系统") {
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.GALLERY,
                                title = "存档管理",
                                subtitle = if (resolvedButtons.saveManager != null) "保存或读取当前进度" else "当前回合不可用",
                                accent = StigmaPalette.StigmaGoldBright,
                                enabled = resolvedButtons.saveManager != null,
                                onClick = {
                                    resolvedButtons.saveManager?.let {
                                        onDismiss()
                                        onPickCommand(it)
                                    }
                                },
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.GROWTH,
                                title = "测试补给",
                                subtitle = if (resolvedButtons.testSupply != null) "发放测试资源与满状态" else "当前作品未开放",
                                accent = StigmaPalette.Emerald,
                                enabled = resolvedButtons.testSupply != null,
                                onClick = {
                                    resolvedButtons.testSupply?.let {
                                        onDismiss()
                                        onPickCommand(it)
                                    }
                                },
                            ),
                        gameDir = gameDir,
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.CHARA,
                                title = "能力显示",
                                subtitle = if (resolvedButtons.abilityShow != null) "查看角色档案与誓约" else "当前回合不可用",
                                accent = StigmaPalette.StarlightHighlight,
                                enabled = resolvedButtons.abilityShow != null,
                                onClick = {
                                    resolvedButtons.abilityShow?.let {
                                        onDismiss()
                                        onPickCommand(it)
                                    }
                                },
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.LOADOUT,
                                title = "构筑总览",
                                subtitle = if (resolvedButtons.buildOverview != null) "查看构筑预设与战绩" else "当前作品未开放",
                                accent = StigmaPalette.CyanGlow,
                                enabled = resolvedButtons.buildOverview != null,
                                onClick = {
                                    resolvedButtons.buildOverview?.let {
                                        onDismiss()
                                        onPickCommand(it)
                                    }
                                },
                            ),
                        gameDir = gameDir,
                    )
                }

                // 分组 2：背景与日志
                SettingsGroupCard(title = "舞台与日志") {
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.BACKGROUND,
                                title = "舞台背景",
                                subtitle = "切换内置或自定义背景图",
                                accent = StigmaPalette.CyanGlow,
                                enabled = true,
                                onClick = {
                                    onDismiss()
                                    onOpenBackground()
                                },
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.LOG,
                                title = "运行日志",
                                subtitle = "查看剧情记录与立绘诊断",
                                accent = StigmaPalette.StigmaGold,
                                enabled = true,
                                onClick = {
                                    onDismiss()
                                    onOpenLog()
                                },
                            ),
                        gameDir = gameDir,
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.LOG,
                                title = "启动警告日志",
                                subtitle = "检查脚本加载与解析报告",
                                accent = StigmaPalette.TextSecondary,
                                enabled = true,
                                onClick = {
                                    onDismiss()
                                    onOpenStartupLog()
                                },
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.GALLERY,
                                title = "全指令绘卷",
                                subtitle = "浏览完整分页指令库",
                                accent = StigmaPalette.StarlightHighlight,
                                enabled = true,
                                onClick = {
                                    onDismiss()
                                    onOpenGrimoire()
                                },
                            ),
                        gameDir = gameDir,
                    )
                }

                // 分组 3：绘图设置与偏好
                SettingsGroupCard(title = "绘图设置") {
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.BACKGROUND,
                                title = if (isLandscape) "画面方向：横屏" else "画面方向：竖屏",
                                subtitle = "点击切换横屏 / 竖屏布局",
                                accent = StigmaPalette.CyanGlow,
                                enabled = true,
                                onClick = onToggleOrientation,
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.AUTO,
                                title = if (autoAdvance) "自动推进：已开启" else "自动推进：手动",
                                subtitle = "控制等待点击时的推进方式",
                                accent = if (autoAdvance) StigmaPalette.Emerald else StigmaPalette.TextSecondary,
                                enabled = true,
                                onClick = onToggleAutoAdvance,
                            ),
                        gameDir = gameDir,
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    SettingsActionGridRow(
                        left =
                            SettingsTileSpec(
                                iconKey = EraIconKey.OUTFIT,
                                title = "刷新立绘绘图缓存",
                                subtitle = "重载角色高清立绘与差分资源",
                                accent = StigmaPalette.RoseAccent,
                                enabled = true,
                                onClick = {
                                    onRefreshPortraits()
                                    onDismiss()
                                },
                            ),
                        right =
                            SettingsTileSpec(
                                iconKey = EraIconKey.SETTINGS,
                                title = "游戏绘图设定",
                                subtitle =
                                    resolvedButtons.graphicsSetting?.let { cleanSettingsLabel(it.label) }
                                        ?: "当前作品未开放",
                                accent = StigmaPalette.StigmaGoldBright,
                                enabled = resolvedButtons.graphicsSetting != null,
                                onClick = {
                                    resolvedButtons.graphicsSetting?.let {
                                        onDismiss()
                                        onPickCommand(it)
                                    }
                                },
                            ),
                        gameDir = gameDir,
                    )
                }
            }
        }
    }
}

private data class SettingsTileSpec(
    val iconKey: EraIconKey,
    val title: String,
    val subtitle: String,
    val accent: Color,
    val enabled: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable () -> Unit,
) {
    StigmaCard(
        shape = StigmaShape.CardSmall,
        backgroundBrush = StigmaBrushes.GlassCard,
        borderBrush = StigmaBrushes.HairlineBorder,
        elevation = 1.dp,
        contentPadding = PaddingValues(10.dp),
    ) {
        StigmaSectionTitle(title = title)
        Spacer(modifier = Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun SettingsActionGridRow(
    left: SettingsTileSpec,
    right: SettingsTileSpec,
    gameDir: String?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsActionTile(spec = left, gameDir = gameDir, modifier = Modifier.weight(1f))
        SettingsActionTile(spec = right, gameDir = gameDir, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SettingsActionTile(
    spec: SettingsTileSpec,
    gameDir: String?,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val borderColor =
        if (spec.enabled) spec.accent.copy(alpha = 0.56f) else StigmaPalette.StarlightSoft.copy(alpha = 0.28f)
    Surface(
        modifier =
            modifier
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.96f)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = spec.enabled,
                    onClick = spec.onClick,
                ),
        shape = StigmaShape.Chip,
        color = if (spec.enabled) StigmaPalette.SurfaceCard.copy(alpha = 0.88f) else StigmaPalette.GlassSoft,
        border = BorderStroke(0.8.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EraFuncIcon(
                iconKey = spec.iconKey,
                gameDir = gameDir,
                size = 28.dp,
                accent = if (spec.enabled) spec.accent else StigmaPalette.TextTertiary,
                contentDescription = spec.title,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = spec.title,
                    color = if (spec.enabled) StigmaPalette.TextPrimary else StigmaPalette.TextTertiary,
                    style = EraStigmaTypography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = spec.subtitle,
                    color = StigmaPalette.TextTertiary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
