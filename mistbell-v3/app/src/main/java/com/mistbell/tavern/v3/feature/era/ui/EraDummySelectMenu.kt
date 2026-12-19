@file:Suppress(
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
    "FunctionNaming",
    "MagicNumber",
    "TooManyFunctions",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.combat.bridge.LoadoutSnapshotMeta
import com.mistbell.tavern.v3.feature.era.combat.engine.BuildEvalContext
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentAggregateSnapshot
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentStatAggregator
import com.mistbell.tavern.v3.feature.era.combat.model.EnemyDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** BOSS 房三档难度视觉层级：标准 / 高难 / 深渊。 */
internal enum class EraDummyTier(
    val shortTitle: String,
    val shortLabel: String,
    val fileSuffix: String,
    val badgeTag: String,
    val numeral: String,
    val accent: Color,
    val secondary: Color,
    val defaultDesc: String,
    val buttonStyle: StigmaButtonStyle,
    val sortOrder: Int,
) {
    STANDARD(
        shortTitle = "标准 BOSS 房",
        shortLabel = "标准",
        fileSuffix = "std",
        badgeTag = "STANDARD",
        numeral = "I",
        accent = StigmaPalette.CyanGlow,
        secondary = StigmaPalette.Emerald,
        defaultDesc = "零减伤基准靶标，校准单发输出与构筑循环。",
        buttonStyle = StigmaButtonStyle.Primary,
        sortOrder = 0,
    ),
    HARD(
        shortTitle = "高难 BOSS 房",
        shortLabel = "高难",
        fileSuffix = "hard",
        badgeTag = "HARD",
        numeral = "II",
        accent = StigmaPalette.StigmaGoldBright,
        secondary = StigmaPalette.HonkaiViolet,
        defaultDesc = "附带位面减伤检验，验证中后期高倍率配装。",
        buttonStyle = StigmaButtonStyle.Gold,
        sortOrder = 1,
    ),
    ABYSS(
        shortTitle = "深渊 BOSS 房",
        shortLabel = "深渊",
        fileSuffix = "abyss",
        badgeTag = "ABYSS",
        numeral = "III",
        accent = StigmaPalette.Crimson,
        secondary = Color(0xFFFFD86F),
        defaultDesc = "高压位面抗性与精英力场，压测终局极限上限。",
        buttonStyle = StigmaButtonStyle.Danger,
        sortOrder = 2,
    ),
}

/** 单个木桩难度卡片数据（完整保留原 TurnButtonItem，发送原按钮值）。 */
internal data class EraDummyOption(
    val button: TurnButtonItem,
    val tier: EraDummyTier,
    val title: String,
    val description: String,
    val metaBadges: List<String>,
)

/** BOSS 房 / 无限木桩选择界面的解析模型。 */
internal data class EraDummyMenuModel(
    val headerTitle: String,
    val subtitle: String?,
    val cards: List<EraDummyOption>,
    val extraButtons: List<TurnButtonItem>,
    val backButton: TurnButtonItem?,
)

private const val MAX_BOSS_BG_DIM = 1920
private val BOSS_BG_EXTENSIONS = listOf("png", "webp", "jpg", "jpeg")

private val DUMMY_HEADER_KEYWORDS = listOf("BOSS 房搏击场", "BOSS房搏击场", "无限木桩", "木桩测伤", "测试靶", "BOSS 房（", "BOSS房（")
private val DUMMY_BUTTON_KEYWORDS = listOf("BOSS 房", "BOSS房", "木桩", "测伤", "打桩", "DUMMY")
private val DUMMY_EXCLUDE_KEYWORDS = listOf("成就", "里程碑", "奖杯", "档位·", "汇总存档", "已解锁进度")
private val PROTOCOL_NOISE_REGEX = Regex("""\|[A-Z_]+=|UNLOCKED=|@MB""")
private val STANDARD_KEYWORDS = listOf("标准", "普通", "常规", "基础", "初级", "std", "normal")
private val HARD_KEYWORDS = listOf("高难", "困难", "精英", "进阶", "高阶", "hard", "elite")
private val ABYSS_KEYWORDS = listOf("深渊", "终极", "地狱", "梦魇", "超限", "abyss", "extreme")
private val BACK_KEYWORDS = listOf("返回", "退出", "取消", "离开", "关闭", "戻る", "back", "exit")

/**
 * 尝试将当前菜单识别为「BOSS 房 / 无限木桩」难度选择界面；
 * 优先按按钮标题主体判档位，彻底避免说明文案里的「极限单发」误抢深渊槽位。
 */
internal fun parseEraDummyMenu(
    title: String,
    items: List<TurnButtonItem>,
    navItems: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    rawTailLines: List<TurnDisplayLine>,
    catalog: GearCatalog?,
): EraDummyMenuModel? {
    val cleanItems = items.filterNot { isSectionHeaderLabel(it.label) }
    if (cleanItems.isEmpty() || cleanItems.size > 8) return null

    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val joinedAll = (listOf(title) + contextTexts + cleanItems.map { it.label }).joinToString("\n")
    if (DUMMY_EXCLUDE_KEYWORDS.any { joinedAll.contains(it, ignoreCase = true) }) return null

    val hasExplicitHeader =
        DUMMY_HEADER_KEYWORDS.any { kw ->
            title.contains(kw, ignoreCase = true) || contextTexts.any { it.contains(kw, ignoreCase = true) }
        }
    val dummyButtonHits =
        cleanItems.count { item ->
            DUMMY_BUTTON_KEYWORDS.any { kw -> item.label.contains(kw, ignoreCase = true) }
        }
    if (!hasExplicitHeader && dummyButtonHits < 2) return null

    val trailingByValue = extractDummyTrailingByValue(rawTailLines)
    val dummyEnemies = catalog?.enemies?.values?.filter { it.isDummy }.orEmpty()

    val tierBuckets = LinkedHashMap<EraDummyTier, EraDummyOption>()
    val unmatched = ArrayList<TurnButtonItem>()
    var inlineBack: TurnButtonItem? = null

    for (item in cleanItems) {
        val clean = normalizeDummyLabel(item.label)
        if (clean.isEmpty()) continue
        if (BACK_KEYWORDS.any { clean.equals(it, ignoreCase = true) || clean.startsWith(it) }) {
            if (inlineBack == null) inlineBack = item
            continue
        }
        val tier = matchDummyTier(clean)
        if (tier != null && !tierBuckets.containsKey(tier)) {
            tierBuckets[tier] = buildDummyOption(item, clean, tier, trailingByValue, dummyEnemies)
        } else {
            unmatched += item
        }
    }

    if (tierBuckets.isEmpty() && unmatched.size in 2..3) {
        val order = listOf(EraDummyTier.STANDARD, EraDummyTier.HARD, EraDummyTier.ABYSS)
        unmatched.forEachIndexed { idx, item ->
            val tier = order[idx]
            val clean = normalizeDummyLabel(item.label)
            tierBuckets[tier] = buildDummyOption(item, clean, tier, trailingByValue, dummyEnemies)
        }
        unmatched.clear()
    }

    if (tierBuckets.size < 2) return null

    val orderedCards = tierBuckets.values.sortedBy { it.tier.sortOrder }
    val backBtn =
        navItems.firstOrNull { nav ->
            val l = normalizeDummyLabel(nav.label)
            BACK_KEYWORDS.any { l.contains(it, ignoreCase = true) }
        } ?: inlineBack

    val subtitle =
        contextTexts.firstOrNull { line ->
            line.length in 6..64 &&
                !line.all { it in "─━=- " } &&
                !PROTOCOL_NOISE_REGEX.containsMatchIn(line)
        }?.trim('◈', '◇', '◆', ' ')

    return EraDummyMenuModel(
        headerTitle = "BOSS 房试炼场",
        subtitle = subtitle,
        cards = orderedCards,
        extraButtons = unmatched,
        backButton = backBtn,
    )
}

private fun normalizeDummyLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

private fun extractDummyTitleHead(cleanLabel: String): String =
    cleanLabel
        .substringBefore("（")
        .substringBefore("(")
        .substringBefore(" - ")
        .substringBefore("—")
        .trim()

private fun matchTierFromSegment(segment: String): EraDummyTier? =
    when {
        STANDARD_KEYWORDS.any { segment.contains(it, ignoreCase = true) } -> EraDummyTier.STANDARD
        HARD_KEYWORDS.any { segment.contains(it, ignoreCase = true) } -> EraDummyTier.HARD
        ABYSS_KEYWORDS.any { segment.contains(it, ignoreCase = true) } -> EraDummyTier.ABYSS
        else -> null
    }

private fun matchDummyTier(cleanLabel: String): EraDummyTier? {
    val head = extractDummyTitleHead(cleanLabel)
    return matchTierFromSegment(head) ?: matchTierFromSegment(cleanLabel)
}

private fun extractDummyTrailingByValue(lines: List<TurnDisplayLine>): Map<String, String> {
    val map = HashMap<String, String>()
    for (line in lines.takeLast(60)) {
        for (i in line.entries.indices) {
            val btn = line.entries[i].button ?: continue
            val value = btn.value.trim()
            if (value.isEmpty()) continue
            val sb = StringBuilder()
            for (j in (i + 1) until line.entries.size) {
                if (line.entries[j].button != null) break
                line.entries[j].segments.forEach { sb.append(it.text) }
            }
            val text = sb.toString().trim().trimStart('-', '—', '–', '·', ':', '：', '|', ' ')
            if (text.isNotEmpty()) map[value] = text
        }
    }
    return map
}

private fun buildDummyOption(
    item: TurnButtonItem,
    cleanLabel: String,
    tier: EraDummyTier,
    trailingByValue: Map<String, String>,
    dummyEnemies: List<EnemyDef>,
): EraDummyOption {
    val splitTitle = extractDummyTitleHead(cleanLabel).ifEmpty { tier.shortTitle }
    val inlineNote =
        when {
            cleanLabel.contains("（") -> cleanLabel.substringAfter("（").substringBefore("）").trim()
            cleanLabel.contains("(") -> cleanLabel.substringAfter("(").substringBefore(")").trim()
            cleanLabel.contains(" - ") -> cleanLabel.substringAfter(" - ").trim()
            cleanLabel.contains("—") -> cleanLabel.substringAfter("—").trim()
            else -> ""
        }
    val trailingNote = trailingByValue[item.button.value.trim()].orEmpty()
    val matchedEnemy = matchDummyEnemy(tier, splitTitle, dummyEnemies)

    val badges = ArrayList<String>()
    matchedEnemy?.let { enemy ->
        if (enemy.defaultPlaneMitLv > 0) {
            badges += "减伤 Lv.${enemy.defaultPlaneMitLv}"
        } else {
            badges += "零减伤基准"
        }
        if (enemy.eliteSkills.isNotEmpty()) {
            badges += "精英力场 ${enemy.eliteSkills.size}"
        }
    }
    if (badges.isEmpty()) {
        badges +=
            when (tier) {
                EraDummyTier.STANDARD -> "零减伤基准"
                EraDummyTier.HARD -> "位面减伤"
                EraDummyTier.ABYSS -> "终局压测"
            }
    }

    val desc =
        listOf(inlineNote, trailingNote, matchedEnemy?.desc.orEmpty())
            .firstOrNull { it.length >= 4 && !PROTOCOL_NOISE_REGEX.containsMatchIn(it) }
            ?: tier.defaultDesc

    return EraDummyOption(
        button = item,
        tier = tier,
        title = splitTitle,
        description = desc,
        metaBadges = badges,
    )
}

private fun matchDummyEnemy(
    tier: EraDummyTier,
    title: String,
    dummies: List<EnemyDef>,
): EnemyDef? {
    if (dummies.isEmpty()) return null
    dummies.firstOrNull { it.id.equals("dummy_${tier.fileSuffix}", ignoreCase = true) }?.let { return it }
    dummies.firstOrNull { it.name.contains(title) || title.contains(it.name) }?.let { return it }
    val keywords =
        when (tier) {
            EraDummyTier.STANDARD -> STANDARD_KEYWORDS
            EraDummyTier.HARD -> HARD_KEYWORDS
            EraDummyTier.ABYSS -> ABYSS_KEYWORDS
        }
    return dummies.firstOrNull { e ->
        keywords.any { kw -> e.id.contains(kw, true) || e.name.contains(kw, true) }
    }
}

/**
 * 热加载 BOSS 房全屏背景图/立绘：
 * 按「分难度专属图 → 通用 BOSS 房背景图」顺序自动扫描 `resources/ui/` 与 `backgrounds/`，
 * 无图时安全回落内置深空星穹仪大气背景。
 */
private fun loadBossRoomArtwork(
    gameDir: String?,
    tier: EraDummyTier,
): Bitmap? {
    if (gameDir.isNullOrBlank()) return null
    val root = File(gameDir)
    if (!root.isDirectory) return null
    val stems =
        listOf(
            "resources/ui/boss_room_${tier.fileSuffix}",
            "resources/ui/boss_${tier.fileSuffix}",
            "backgrounds/boss_room_${tier.fileSuffix}",
            "backgrounds/BOSS房_${tier.shortLabel}",
            "resources/ui/boss_room_bg",
            "resources/ui/boss_room",
            "backgrounds/boss_room_bg",
            "backgrounds/boss_room",
            "backgrounds/BOSS房",
        )
    val file =
        stems.firstNotNullOfOrNull { stem ->
            BOSS_BG_EXTENSIONS.firstNotNullOfOrNull { ext ->
                File(root, "$stem.$ext").takeIf { it.isFile }
            }
        } ?: return null

    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return@runCatching null
        var sample = 1
        while (w / sample > MAX_BOSS_BG_DIM || h / sample > MAX_BOSS_BG_DIM) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }.getOrNull()
}

/**
 * 星铁风全屏 BOSS 房试炼界面：
 * 全屏原画/立绘背景 + 右上角紧凑战前总加成胶囊 + 左下角磨砂难度切换与情报 + 右下角流光「开始试炼」出击按钮。
 */
@Composable
internal fun EraDummySelectBody(
    model: EraDummyMenuModel,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    onFallbackClose: () -> Unit,
    showEmbeddedBack: Boolean = false,
    catalog: GearCatalog? = null,
    loadout: LoadoutState? = null,
    loadoutMeta: LoadoutSnapshotMeta = LoadoutSnapshotMeta(),
    modifier: Modifier = Modifier,
) {
    if (model.cards.isEmpty()) return

    var selectedIdx by remember(model.cards) { mutableIntStateOf(0) }
    val safeIdx = selectedIdx.coerceIn(0, model.cards.lastIndex)
    val activeOption = model.cards[safeIdx]
    val activeTier = activeOption.tier

    var totalStatsDialogOpen by remember { mutableStateOf(false) }
    val preBattleStats =
        remember(catalog, loadout, loadoutMeta) {
            val cat = catalog ?: return@remember null
            val lo = loadout ?: return@remember null
            EquipmentStatAggregator.aggregate(
                catalog = cat,
                loadout = lo,
                baseCtx =
                    BuildEvalContext(
                        companionIds = loadoutMeta.companionIds,
                        selfConvergence = loadoutMeta.selfConvergence,
                        collapseFormActive = loadoutMeta.collapseFormActive,
                    ),
                achievementBonus = loadoutMeta.achievementBonus,
                marriedCount = loadoutMeta.marriedCount,
                activeWorldId = loadoutMeta.worldId,
                overrideBaseHp = loadoutMeta.baseHp,
            )
        }

    val artwork by
        produceState<Bitmap?>(initialValue = null, gameDir, activeTier) {
            value = withContext(Dispatchers.IO) { loadBossRoomArtwork(gameDir, activeTier) }
        }
    val animatedAccent by animateColorAsState(
        targetValue = activeTier.accent,
        animationSpec = tween(durationMillis = 360),
        label = "bossTierAccent",
    )
    val animatedSecondary by animateColorAsState(
        targetValue = activeTier.secondary,
        animationSpec = tween(durationMillis = 360),
        label = "bossTierSecondary",
    )

    Box(modifier = modifier.fillMaxSize()) {
        // 1. 全屏原画背景（支持自定义图片热替换，未放图时以深空星穹仪氛围底兜底）
        if (artwork != null && !artwork!!.isRecycled) {
            Image(
                bitmap = artwork!!.asImageBitmap(),
                contentDescription = activeOption.title,
                contentScale = ContentScale.Crop,
                alignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
            )
            // 仅压暗边缘与底部操作区，完整保留画幅中央立绘/场景原貌
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x4D070712),
                                0.35f to Color.Transparent,
                                0.68f to Color(0x66080814),
                                1.0f to Color(0xE0060610),
                            ),
                        ),
            )
        } else {
            BossArenaAtmosphericBackdrop(
                accent = animatedAccent,
                secondary = animatedSecondary,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. 可选内嵌返回键（外层无返回键时兜底）
        if (showEmbeddedBack) {
            val backBtn = model.backButton
            StigmaCompactBackButton(
                onClick = { if (backBtn != null) onPick(backBtn) else onFallbackClose() },
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .displayCutoutPadding()
                        .padding(start = 12.dp, top = 10.dp),
            )
        }

        // 3. 右上角紧凑磨砂战前总加成角标（点击展开完整明细，不再横占顶栏一整块）
        preBattleStats?.let { snap ->
            BossPreBattleStatsPill(
                snapshot = snap,
                onClick = { totalStatsDialogOpen = true },
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .displayCutoutPadding()
                        .padding(end = 14.dp, top = 10.dp),
            )
        }

        // 4. 底部悬浮控制带：左下难度切换与情报 + 右下角星铁大出击按钮
        if (isLandscape) {
            Row(
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .displayCutoutPadding()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                BossDifficultyControlCluster(
                    cards = model.cards,
                    selectedIdx = safeIdx,
                    activeOption = activeOption,
                    accent = animatedAccent,
                    extraButtons = model.extraButtons,
                    onSelectIdx = { selectedIdx = it },
                    onPickExtra = onPick,
                    modifier = Modifier.widthIn(max = 460.dp).weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(16.dp))
                BossLaunchCtaButton(
                    option = activeOption,
                    accent = animatedAccent,
                    onLaunch = { onPick(activeOption.button) },
                )
            }
        } else {
            Column(
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .displayCutoutPadding()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BossDifficultyControlCluster(
                    cards = model.cards,
                    selectedIdx = safeIdx,
                    activeOption = activeOption,
                    accent = animatedAccent,
                    extraButtons = model.extraButtons,
                    onSelectIdx = { selectedIdx = it },
                    onPickExtra = onPick,
                    modifier = Modifier.fillMaxWidth(),
                )
                BossLaunchCtaButton(
                    option = activeOption,
                    accent = animatedAccent,
                    onLaunch = { onPick(activeOption.button) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (totalStatsDialogOpen && preBattleStats != null) {
        EraTotalStatsDetailDialog(
            snapshot = preBattleStats,
            isLandscape = isLandscape,
            onDismiss = { totalStatsDialogOpen = false },
        )
    }
}

/** 未配置自定义图片时的全屏星穹试炼殿大气氛围底（随难度丝滑变色）。 */
@Composable
private fun BossArenaAtmosphericBackdrop(
    accent: Color,
    secondary: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        val focal = Offset(w * 0.56f, h * 0.42f)
        val radius = maxOf(w, h) * 0.52f

        // 中心主光源星晕
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors =
                        listOf(
                            accent.copy(alpha = 0.20f),
                            secondary.copy(alpha = 0.08f),
                            Color.Transparent,
                        ),
                    center = focal,
                    radius = radius,
                ),
            radius = radius,
            center = focal,
        )

        // 星穹仪同心细轨圆环
        val ringBase = minOf(w, h) * 0.30f
        drawCircle(
            color = accent.copy(alpha = 0.22f),
            radius = ringBase,
            center = focal,
            style = Stroke(width = 1.2.dp.toPx()),
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.08f),
            radius = ringBase * 1.42f,
            center = focal,
            style = Stroke(width = 0.8.dp.toPx()),
        )
        drawCircle(
            color = accent.copy(alpha = 0.12f),
            radius = ringBase * 0.62f,
            center = focal,
            style = Stroke(width = 0.9.dp.toPx()),
        )

        // 地平线微光与建筑感斜切星轨
        drawLine(
            brush =
                Brush.horizontalGradient(
                    listOf(Color.Transparent, accent.copy(alpha = 0.28f), Color.Transparent),
                ),
            start = Offset(w * 0.12f, focal.y),
            end = Offset(w * 0.96f, focal.y),
            strokeWidth = 0.9.dp.toPx(),
        )
        drawLine(
            brush =
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color.White.copy(alpha = 0.12f), Color.Transparent),
                ),
            start = Offset(focal.x, h * 0.08f),
            end = Offset(focal.x, h * 0.84f),
            strokeWidth = 0.8.dp.toPx(),
        )

        // 底部柔和暗景托底，保障前景悬浮文字与胶囊清晰度
        drawRect(
            brush =
                Brush.verticalGradient(
                    0.0f to Color.Transparent,
                    0.55f to Color(0x33080814),
                    1.0f to Color(0xCC060610),
                ),
        )
    }
}

@Composable
private fun BossPreBattleStatsPill(
    snapshot: EquipmentAggregateSnapshot,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hitStr = if (snapshot.previewSingleHit.isPositive) snapshot.previewSingleHit.formatCn(1) else "—"
    val mulStr = "×${snapshot.totalCombinedMultiplier.formatCn(1)}"

    Row(
        modifier =
            modifier
                .height(30.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush = StigmaBrushes.FrostedFloat,
                    borderBrush = StigmaBrushes.GoldBorder,
                    borderWidth = 0.75.dp,
                    accentRim = StigmaPalette.StigmaGoldBright,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            text = "✦ 战备单发",
            color = StigmaPalette.TextTertiary,
            fontSize = 9.5.sp,
        )
        Text(
            text = hitStr,
            color = StigmaPalette.StigmaGoldBright,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "·",
            color = StigmaPalette.TextTertiary,
            fontSize = 10.sp,
        )
        Text(
            text = mulStr,
            color = StigmaPalette.StarlightHighlight,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "明细 ›",
            color = StigmaPalette.CyanGlow,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun BossDifficultyControlCluster(
    cards: List<EraDummyOption>,
    selectedIdx: Int,
    activeOption: EraDummyOption,
    accent: Color,
    extraButtons: List<TurnButtonItem>,
    onSelectIdx: (Int) -> Unit,
    onPickExtra: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleShadow =
        remember {
            Shadow(color = Color(0xCC000000), offset = Offset(0f, 2f), blurRadius = 8f)
        }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 选中难度的浮空星铁风主标题与词条（直接呼吸在原画之上，不做厚盒子）
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StigmaBadge(
                    label = "${activeOption.tier.numeral} · ${activeOption.tier.badgeTag}",
                    accent = accent,
                    backgroundColor = accent.copy(alpha = 0.18f),
                )
                activeOption.metaBadges.forEach { badge ->
                    StigmaBadge(
                        label = badge,
                        accent = StigmaPalette.StigmaGoldBright,
                        backgroundColor = Color(0x88100F22),
                    )
                }
            }
            Text(
                text = activeOption.title,
                style =
                    TextStyle(
                        color = StigmaPalette.TextPrimary,
                        fontFamily = FontFamily.Serif,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        shadow = titleShadow,
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = activeOption.description,
                style =
                    TextStyle(
                        color = StigmaPalette.TextSecondary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        shadow = titleShadow,
                    ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 三档通透磨砂难度切换胶囊
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            cards.forEachIndexed { idx, option ->
                val selected = idx == selectedIdx
                val pillAccent = option.tier.accent
                val interaction = remember { MutableInteractionSource() }
                val bgBrush =
                    if (selected) {
                        Brush.verticalGradient(
                            listOf(pillAccent.copy(alpha = 0.26f), Color(0xB8111022)),
                        )
                    } else {
                        Brush.verticalGradient(listOf(Color(0x7016152B), Color(0x8C0C0C1A)))
                    }
                val borderBrush =
                    if (selected) {
                        Brush.linearGradient(listOf(pillAccent, pillAccent.copy(alpha = 0.35f)))
                    } else {
                        StigmaBrushes.HairlineBorder
                    }
                Box(
                    modifier =
                        Modifier
                            .height(32.dp)
                            .stigmaPressScale(interactionSource = interaction, pressedScale = 0.94f)
                            .stigmaFrostedGlass(
                                shape = StigmaShape.Chip,
                                backgroundBrush = bgBrush,
                                borderBrush = borderBrush,
                                borderWidth = if (selected) 1.dp else 0.65.dp,
                                accentRim = pillAccent,
                                showSpecularSheen = selected,
                            )
                            .clickable(interactionSource = interaction, indication = null) { onSelectIdx(idx) }
                            .padding(horizontal = 13.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = option.tier.numeral,
                            color = if (selected) pillAccent else StigmaPalette.TextTertiary,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = option.tier.shortLabel,
                            color = if (selected) StigmaPalette.TextPrimary else StigmaPalette.TextSecondary,
                            style = EraStigmaTypography.labelMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // 若存在额外扩展入口，紧凑排列在下方
        if (extraButtons.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                extraButtons.forEach { btn ->
                    StigmaActionChip(
                        label = normalizeDummyLabel(btn.label),
                        onClick = { onPickExtra(btn) },
                        accent = StigmaPalette.StarlightHighlight,
                        backgroundColor = StigmaPalette.HonkaiVioletSoft,
                        height = 26.dp,
                        shape = StigmaShape.Chip,
                    )
                }
            }
        }
    }
}

/** 右下角星铁式主出击按钮：按当前档位呈现柔和丝光高光与明确主行动重心。 */
@Composable
private fun BossLaunchCtaButton(
    option: EraDummyOption,
    accent: Color,
    onLaunch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val isAbyss = option.tier == EraDummyTier.ABYSS
    val bgBrush =
        when (option.tier) {
            EraDummyTier.ABYSS ->
                Brush.linearGradient(
                    listOf(Color(0xE6C82D5C), Color(0xF08B1A45), Color(0xF254102E)),
                )
            EraDummyTier.HARD -> StigmaBrushes.GoldButton
            EraDummyTier.STANDARD ->
                Brush.linearGradient(
                    listOf(Color(0xE67CE8FF), Color(0xF045B8DC), Color(0xF22D88B8)),
                )
        }
    val textColor = if (isAbyss) StigmaPalette.TextPrimary else StigmaPalette.TextOnGold
    val subColor = if (isAbyss) Color(0xD9FFD4E2) else Color(0xBF171320)

    Box(
        modifier =
            modifier
                .widthIn(min = 168.dp)
                .height(48.dp)
                .shadow(
                    elevation = 12.dp,
                    shape = StigmaShape.Button,
                    ambientColor = accent.copy(alpha = 0.65f),
                    spotColor = accent.copy(alpha = 0.55f),
                )
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.94f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Button,
                    backgroundBrush = bgBrush,
                    borderBrush =
                        Brush.linearGradient(
                            listOf(Color(0xEBFFFFFF), accent.copy(alpha = 0.85f)),
                        ),
                    borderWidth = 1.dp,
                    accentRim = Color.White,
                    showSpecularSheen = false,
                )
                .stigmaShimmerSweep(enabled = true, durationMillis = 3600, highlightColor = Color.White)
                .clickable(interactionSource = interaction, indication = null, onClick = onLaunch)
                .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = "✦ 进入试炼",
                color = textColor,
                style = EraStigmaTypography.labelLarge,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp,
                maxLines = 1,
            )
            Text(
                text = "零消耗 · ${option.tier.shortLabel}靶标",
                color = subColor,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}
