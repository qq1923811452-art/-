@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LoopWithTooManyJumpStatements",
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.model.EnemyDef
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 单个出击目标关卡条目。 */
internal data class EraSortieStage(
    val button: TurnButtonItem,
    val name: String,
    val groupTitle: String,
    val gradeTag: String?,
    val scaleLabel: String?,
    val hpText: String?,
    val mitText: String?,
    val mechanics: List<String>,
    val matchedEnemy: EnemyDef?,
)

/** 出击战区分组。 */
internal data class EraSortieGroup(
    val title: String,
    val shortTab: String,
    val isCurrentWorld: Boolean,
    val stages: List<EraSortieStage>,
    val worldId: String? = null,
)

/** 通用 Era 出击选关解析模型。 */
internal data class EraSortieMenuModel(
    val headerTitle: String,
    val currentWorldLabel: String?,
    val groups: List<EraSortieGroup>,
)

private const val MAX_SORTIE_BG_DIM = 1920
private val SORTIE_BG_EXTENSIONS = listOf("png", "webp", "jpg", "jpeg")

private val SORTIE_HEADER_KEYWORDS = listOf("出击目标", "出击", "战区", "讨伐", "征讨", "副本选择", "挑战目标")
private val SORTIE_EXCLUDE_KEYWORDS = listOf("商店", "商城", "培育", "养成", "成就", "角色档案", "CONFIG", "SETTING")
private val GRADE_REGEX = Regex("""(G\d\+{0,2})""", RegexOption.IGNORE_CASE)
private val MIT_LV_REGEX = Regex("""Lv\.?\s*(\d+)""", RegexOption.IGNORE_CASE)
private val WORLD_CODE_REGEX = Regex("""当前世界\s*[:：]\s*([a-z0-9_]+)""", RegexOption.IGNORE_CASE)
private val CLEAN_HP_TOKEN_REGEX = Regex("""^(\d[\d.,]*(?:[eE][+\-]?\d+)?[万亿兆京垓秭穰沟涧正载极]?)""")

/**
 * 尝试将当前自适应菜单解析为通用「出击选关」界面；非出击选关返回 null。
 */
internal fun parseEraSortieMenu(
    title: String,
    items: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    catalog: GearCatalog?,
): EraSortieMenuModel? {
    if (items.size < 2) return null
    val contextTexts = richContextLines.map { extractLineRawText(it) }.filter { it.isNotEmpty() }
    val joinedContext = (listOf(title) + contextTexts).joinToString("\n")
    if (SORTIE_EXCLUDE_KEYWORDS.any { joinedContext.contains(it, ignoreCase = true) }) return null

    val hasSortieHeader = SORTIE_HEADER_KEYWORDS.any { joinedContext.contains(it, ignoreCase = true) }
    val gradeHits = items.count { !isSectionHeaderLabel(it.label) && GRADE_REGEX.containsMatchIn(it.label) }
    if (!hasSortieHeader && gradeHits < 3) return null

    val enemyLookup = buildEnemyLookup(catalog)
    val groupMap = LinkedHashMap<String, MutableList<EraSortieStage>>()
    val groupCurrent = HashMap<String, Boolean>()
    var activeGroup = "全部战区"
    var activeIsCurrent = false

    for (item in items) {
        if (isSectionHeaderLabel(item.label)) {
            val cleaned =
                item.label.trim()
                    .trim('□', '■', '▪', '▫', '◆', '◇', '─', '━', '-', '=', ' ')
            activeIsCurrent = cleaned.contains("★") || cleaned.contains("当前世界")
            activeGroup =
                cleaned.replace("★", "")
                    .replace("当前世界·", "")
                    .replace("当前世界", "")
                    .trim('·', ' ', '：', ':')
                    .ifEmpty { "当前战区" }
            groupCurrent[activeGroup] = activeIsCurrent
            continue
        }
        val clean =
            item.label.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .trim()
        if (clean.isEmpty()) continue
        val stage = parseSortieStage(item, clean, activeGroup, enemyLookup)
        groupMap.getOrPut(activeGroup) { ArrayList() } += stage
        groupCurrent.putIfAbsent(activeGroup, activeIsCurrent)
    }

    val groups =
        groupMap.entries
            .filter { it.value.isNotEmpty() }
            .map { (gTitle, list) ->
                val resolvedWorld =
                    list.firstNotNullOfOrNull { it.matchedEnemy?.world?.takeIf { w -> w.isNotBlank() } }
                        ?: inferWorldIdFromTitle(gTitle)
                EraSortieGroup(
                    title = gTitle,
                    shortTab = shortenGroupTab(gTitle),
                    isCurrentWorld = groupCurrent[gTitle] == true,
                    stages = list,
                    worldId = resolvedWorld,
                )
            }
    if (groups.isEmpty()) return null

    val worldCode = WORLD_CODE_REGEX.find(joinedContext)?.groupValues?.getOrNull(1)
    val worldLabel = worldCode?.let { sortieWorldName(it) }

    return EraSortieMenuModel(
        headerTitle = "诸天战区出击",
        currentWorldLabel = worldLabel,
        groups = groups,
    )
}

private fun buildEnemyLookup(catalog: GearCatalog?): List<EnemyDef> = catalog?.enemies?.values?.filterNot { it.isDummy }.orEmpty()

private fun parseSortieStage(
    item: TurnButtonItem,
    cleanLabel: String,
    groupTitle: String,
    enemies: List<EnemyDef>,
): EraSortieStage {
    val parenIdx = cleanLabel.lastIndexOf('(').takeIf { it > 0 } ?: cleanLabel.lastIndexOf('（').takeIf { it > 0 }
    val name =
        if (parenIdx != null) {
            cleanLabel.substring(0, parenIdx).trim()
        } else {
            cleanLabel
        }
    val meta =
        if (parenIdx != null) {
            cleanLabel.substring(parenIdx + 1).trimEnd(')', '）', ' ').trim()
        } else {
            ""
        }

    val grade = GRADE_REGEX.find(meta)?.groupValues?.getOrNull(1)?.uppercase()
    val mitLv = MIT_LV_REGEX.find(meta)?.groupValues?.getOrNull(1)?.let { "Lv.$it" }

    val metaWithoutGrade = GRADE_REGEX.replace(meta, "").trim()
    val parts = metaWithoutGrade.split('·', '+', '＋').map { it.trim() }.filter { it.isNotEmpty() }
    var scaleLabel: String? = null
    var rawHpToken: String? = null
    val mechanics = ArrayList<String>()

    parts.forEachIndexed { idx, token ->
        when {
            MIT_LV_REGEX.matches(token) -> Unit
            token.any { it.isDigit() } && rawHpToken == null -> rawHpToken = token
            idx == 0 && scaleLabel == null && !token.contains('/') -> scaleLabel = token
            else -> {
                token.split('/').map { it.trim() }.filter { it.isNotEmpty() && !MIT_LV_REGEX.matches(it) }
                    .forEach { mechanics += it }
            }
        }
    }

    val fuzzyName = name.replace(Regex("""[·・\s「」『』（）()]"""), "").lowercase()
    val matched =
        enemies.firstOrNull { e ->
            val eFuzzy = e.name.replace(Regex("""[·・\s「」『』（）()]"""), "").lowercase()
            eFuzzy == fuzzyName || eFuzzy.contains(fuzzyName) || fuzzyName.contains(eFuzzy)
        }

    // 优先采用图鉴真实数值，兜底剥离 "25血验证AK-47=5" 等调试尾缀
    val cleanHp =
        matched?.maxHp?.formatCn(1)
            ?: rawHpToken?.let { cleanSortieHpToken(it) }

    return EraSortieStage(
        button = item,
        name = name.ifEmpty { cleanLabel },
        groupTitle = groupTitle,
        gradeTag = grade,
        scaleLabel = scaleLabel,
        hpText = cleanHp,
        mitText = mitLv ?: matched?.defaultPlaneMitLv?.takeIf { it > 0 }?.let { "Lv.$it" },
        mechanics =
            if (mechanics.isNotEmpty()) {
                mechanics
            } else {
                matched?.eliteSkills?.map { it.cnName }.orEmpty()
            },
        matchedEnemy = matched,
    )
}

private fun cleanSortieHpToken(raw: String): String {
    val trimmed = raw.trim().removePrefix("HP").removePrefix("hp").trim()
    val m = CLEAN_HP_TOKEN_REGEX.find(trimmed)
    return m?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: trimmed
}

private fun shortenGroupTab(title: String): String {
    val bracket = Regex("""《([^》]+)》""").find(title)?.groupValues?.getOrNull(1)
    val base = bracket ?: title
    return base
        .replace("Project·幻想乡", "幻想乡")
        .replace("崩坏：星穹铁道", "星穹铁道")
        .replace("崩坏学园2", "崩坏2")
        .replace("问题儿童·箱庭", "箱庭")
        .replace("战区", "")
        .replace("五大星域", "")
        .trim('!', '！', '·', ' ')
        .take(8)
}

private fun inferWorldIdFromTitle(title: String): String? {
    val s = title.lowercase()
    return when {
        s.contains("崩坏2") || s.contains("崩坏学园") -> "ggz"
        s.contains("奥拉") && s.contains("页游") -> "aola_web"
        s.contains("奥拉") -> "aola"
        s.contains("约会") || s.contains("约战") -> "date_a_live"
        s.contains("弑神") -> "campione"
        s.contains("箱庭") -> "mondaiji"
        s.contains("幻想乡") || s.contains("东方") -> "touhou"
        s.contains("fate") || s.contains("型月") -> "fgo"
        s.contains("星穹") || s.contains("星铁") -> "hsr"
        s.contains("black") || s.contains("黑魂") -> "black_souls"
        s.contains("原神") -> "genshin"
        s.contains("龙族") -> "dragon_raja"
        else -> null
    }
}

private fun sortieWorldName(code: String): String =
    when (code.lowercase()) {
        "ggz" -> "崩坏学园2"
        "aola" -> "奥拉星手游"
        "aola_web" -> "奥拉星页游"
        "date_a_live" -> "约会大作战"
        "campione" -> "弑神者"
        "mondaiji" -> "问题儿童·箱庭"
        "touhou" -> "东方幻想乡"
        "fgo" -> "Fate·型月"
        "hsr" -> "星穹铁道"
        "black_souls" -> "BLACK SOULS"
        "genshin" -> "原神"
        "dragon_raja" -> "龙族"
        else -> code
    }

private fun gradeAccentColor(grade: String?): Color =
    when {
        grade == null -> StigmaPalette.StarlightHighlight
        grade.startsWith("G7") || grade.startsWith("G6") -> StigmaPalette.Crimson
        grade.startsWith("G5") -> Color(0xFFFF9A76)
        grade.startsWith("G4") -> StigmaPalette.StigmaGoldBright
        grade.startsWith("G3") -> StigmaPalette.StarlightHighlight
        grade.startsWith("G2") -> StigmaPalette.CyanGlow
        else -> StigmaPalette.Emerald
    }

/** 热加载战区全屏氛围图（支持按世界 ID 分图或通用背景图，无图则用星穹星轨动态底）。 */
private fun loadSortieWorldArtwork(
    gameDir: String?,
    worldId: String?,
): Bitmap? {
    if (gameDir.isNullOrBlank()) return null
    val root = File(gameDir)
    if (!root.isDirectory) return null
    val stems =
        buildList {
            if (!worldId.isNullOrBlank()) {
                add("resources/ui/sortie_$worldId")
                add("backgrounds/sortie_$worldId")
            }
            add("resources/ui/sortie_bg")
            add("backgrounds/sortie_bg")
        }
    val file =
        stems.firstNotNullOfOrNull { stem ->
            SORTIE_BG_EXTENSIONS.firstNotNullOfOrNull { ext ->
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
        while (w / sample > MAX_SORTIE_BG_DIM || h / sample > MAX_SORTIE_BG_DIM) {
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
 * 星铁风诸天战区出击界面：
 * - 单行世界标签 + 开放式全屏战区舞台（支持世界原画热加载）+ 底部横向星轨关卡节点流 + 右下角流光出击大按钮；
 * - 彻底告别「左表格列表 + 右大黑框」的后台表单感。
 */
@Composable
internal fun EraSortieMenuBody(
    model: EraSortieMenuModel,
    catalog: GearCatalog?,
    gameDir: String?,
    isLandscape: Boolean,
    onPick: (TurnButtonItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (model.groups.isEmpty()) return

    var selectedGroupIdx by remember(model.groups) { mutableIntStateOf(0) }
    val safeGroupIdx = selectedGroupIdx.coerceIn(0, model.groups.lastIndex)
    val activeGroup = model.groups[safeGroupIdx]

    var selectedStageIdx by remember(safeGroupIdx, activeGroup.stages) { mutableIntStateOf(0) }
    val safeStageIdx = selectedStageIdx.coerceIn(0, activeGroup.stages.lastIndex)
    val activeStage = activeGroup.stages[safeStageIdx]
    val stageAccent by animateColorAsState(
        targetValue = gradeAccentColor(activeStage.gradeTag),
        animationSpec = tween(durationMillis = 320),
        label = "sortieStageAccent",
    )

    val worldArt by
        produceState<Bitmap?>(initialValue = null, gameDir, activeGroup.worldId) {
            value = withContext(Dispatchers.IO) { loadSortieWorldArtwork(gameDir, activeGroup.worldId) }
        }
    val nodeListState = rememberLazyListState()
    LaunchedEffect(safeGroupIdx) {
        nodeListState.scrollToItem(0)
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1. 开放式全屏战区氛围背景（支持自定义世界原画，无图走星轨氛围）
        if (worldArt != null && !worldArt!!.isRecycled) {
            Image(
                bitmap = worldArt!!.asImageBitmap(),
                contentDescription = activeGroup.shortTab,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(StigmaShape.Card),
            )
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .clip(StigmaShape.Card)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x88080814),
                                0.45f to Color(0x52080814),
                                1.0f to Color(0xCC060610),
                            ),
                        ),
            )
        } else {
            SortieStarTrackBackdrop(
                accent = stageAccent,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. 前景三段式星铁排版：顶世界条 + 中开放式目标情报与出击 CTA + 底星轨节点带
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 单行世界切换胶囊（修复双星号 ✦ ★ 问题）
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.groups.forEachIndexed { idx, group ->
                    val active = idx == safeGroupIdx
                    val tabLabel =
                        if (group.isCurrentWorld && !active) {
                            "● ${group.shortTab}"
                        } else {
                            group.shortTab
                        }
                    StigmaTabPill(
                        label = tabLabel,
                        selected = active,
                        count = group.stages.size,
                        accent = if (group.isCurrentWorld) StigmaPalette.StigmaGoldBright else StigmaPalette.CyanGlow,
                        height = 28.dp,
                        onClick = { selectedGroupIdx = idx },
                    )
                }
            }

            // 中央开放式目标展示区（去黑框，直接浮在战区光影上）
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .stigmaFrostedGlass(
                            shape = StigmaShape.Card,
                            backgroundBrush =
                                Brush.linearGradient(
                                    colors =
                                        listOf(
                                            stageAccent.copy(alpha = 0.14f),
                                            Color(0x78131226),
                                            Color(0x990A0A17),
                                        ),
                                ),
                            borderBrush =
                                Brush.linearGradient(
                                    listOf(stageAccent.copy(alpha = 0.56f), Color(0x20FFFFFF)),
                                ),
                            borderWidth = 0.8.dp,
                            accentRim = stageAccent,
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (isLandscape) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        SortieHeroDossier(
                            stage = activeStage,
                            accent = stageAccent,
                            catalog = catalog,
                            modifier = Modifier.weight(1f).fillMaxSize(),
                        )
                        SortieDeployCtaButton(
                            stage = activeStage,
                            accent = stageAccent,
                            onDeploy = { onPick(activeStage.button) },
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        SortieHeroDossier(
                            stage = activeStage,
                            accent = stageAccent,
                            catalog = catalog,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                        SortieDeployCtaButton(
                            stage = activeStage,
                            accent = stageAccent,
                            onDeploy = { onPick(activeStage.button) },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                }
            }

            // 底部星铁「星轨节点」横向选关带（彻底取代左侧竖排表格）
            Box(
                modifier = Modifier.fillMaxWidth().height(if (isLandscape) 80.dp else 76.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                // 贯穿全部关卡节点的星轨细光连线
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.Transparent,
                                        stageAccent.copy(alpha = 0.42f),
                                        StigmaPalette.StigmaGold.copy(alpha = 0.35f),
                                        Color.Transparent,
                                    ),
                                ),
                            ),
                )
                LazyRow(
                    state = nodeListState,
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    itemsIndexed(
                        items = activeGroup.stages,
                        key = { idx, s -> "${idx}_${s.button.button.value}\u0000${s.name}" },
                    ) { idx, stage ->
                        SortieStarTrackNodeCard(
                            stage = stage,
                            index = idx,
                            selected = idx == safeStageIdx,
                            onClick = { selectedStageIdx = idx },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SortieStarTrackBackdrop(
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val focal = Offset(w * 0.78f, h * 0.34f)
        val r = maxOf(w, h) * 0.42f
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.16f), Color.Transparent),
                    center = focal,
                    radius = r,
                ),
            radius = r,
            center = focal,
        )
        drawCircle(
            color = accent.copy(alpha = 0.14f),
            radius = minOf(w, h) * 0.28f,
            center = focal,
            style = Stroke(width = 0.9.dp.toPx()),
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.06f),
            radius = minOf(w, h) * 0.44f,
            center = focal,
            style = Stroke(width = 0.75.dp.toPx()),
        )
    }
}

@Composable
private fun SortieHeroDossier(
    stage: EraSortieStage,
    accent: Color,
    catalog: GearCatalog?,
    modifier: Modifier = Modifier,
) {
    val enemy = stage.matchedEnemy
    val titleShadow =
        remember {
            Shadow(color = Color(0xBA000000), offset = Offset(0f, 1.5f), blurRadius = 6f)
        }
    val dropNames =
        remember(enemy?.drops, catalog) {
            enemy?.drops.orEmpty().mapNotNull { dropId ->
                GearCatalogLoader.resolveWeapon(catalog, dropId)?.name
                    ?: GearCatalogLoader.resolveOutfit(catalog, dropId)?.name
                    ?: GearCatalogLoader.resolveBadge(catalog, dropId)?.name
                    ?: GearCatalogLoader.resolveFamiliar(catalog, dropId)?.name
            }
        }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 顶部评级纹章 + 大号衬线敌方名
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(44.dp)
                        .stigmaFrostedGlass(
                            shape = CircleShape,
                            backgroundBrush =
                                Brush.radialGradient(
                                    listOf(accent.copy(alpha = 0.28f), Color(0x9E0E0D1E)),
                                ),
                            borderBrush =
                                Brush.linearGradient(
                                    listOf(accent.copy(alpha = 0.90f), accent.copy(alpha = 0.30f)),
                                ),
                            borderWidth = 1.dp,
                            accentRim = accent,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stage.gradeTag ?: if (enemy?.isBoss == true) "BOSS" else "战区",
                    color = accent,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stage.name,
                        style =
                            TextStyle(
                                color = StigmaPalette.TextPrimary,
                                fontFamily = FontFamily.Serif,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                shadow = titleShadow,
                            ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (enemy?.isBoss == true) {
                        StigmaBadge(
                            label = "首领",
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                        )
                    }
                    stage.scaleLabel?.let { sc ->
                        StigmaBadge(
                            label = sc,
                            accent = accent,
                            backgroundColor = accent.copy(alpha = 0.16f),
                        )
                    }
                }
                // 紧凑单行磨砂数值胶囊（替代大块空黑盒）
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SortieInlineMetricPill("生命", stage.hpText ?: "未知", StigmaPalette.Crimson)
                    SortieInlineMetricPill("位面减伤", stage.mitText ?: "Lv.0", StigmaPalette.StarlightHighlight)
                    if (enemy != null && enemy.crystalReward > 0) {
                        SortieInlineMetricPill("讨伐奖励", "+${enemy.crystalReward} 水晶", StigmaPalette.StigmaGoldBright)
                    }
                }
            }
        }

        // 敌方情报文案
        enemy?.desc?.takeIf { it.isNotBlank() }?.let { desc ->
            Text(
                text = desc,
                color = StigmaPalette.TextSecondary,
                style = EraStigmaTypography.bodySmall,
                lineHeight = 16.5.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 力场机制与掉落预览（紧凑横排，不撑高页面）
        if (stage.mechanics.isNotEmpty() || dropNames.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                stage.mechanics.forEach { mech ->
                    StigmaBadge(
                        label = "◈ $mech",
                        accent = StigmaPalette.CyanGlow,
                        backgroundColor = StigmaPalette.CyanSoft,
                    )
                }
                dropNames.forEach { drop ->
                    StigmaBadge(
                        label = "✦ 掉落·$drop",
                        accent = StigmaPalette.StigmaGoldBright,
                        backgroundColor = StigmaPalette.StigmaGoldSoft,
                    )
                }
            }
        }
    }
}

@Composable
private fun SortieInlineMetricPill(
    label: String,
    value: String,
    accent: Color,
) {
    Row(
        modifier =
            Modifier
                .stigmaFrostedGlass(
                    shape = StigmaShape.Pill,
                    backgroundBrush = StigmaBrushes.InsetPanel,
                    borderBrush =
                        Brush.horizontalGradient(listOf(accent.copy(alpha = 0.50f), Color(0x20FFFFFF))),
                    borderWidth = 0.65.dp,
                    accentRim = accent,
                    showSpecularSheen = false,
                )
                .padding(horizontal = 9.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, color = StigmaPalette.TextTertiary, fontSize = 9.5.sp)
        Text(
            text = value,
            color = accent,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** 底部横向星轨关卡节点卡。 */
@Composable
private fun SortieStarTrackNodeCard(
    stage: EraSortieStage,
    index: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val accent = gradeAccentColor(stage.gradeTag)
    val interaction = remember { MutableInteractionSource() }
    val bgBrush =
        if (selected) {
            Brush.verticalGradient(
                listOf(accent.copy(alpha = 0.28f), Color(0xBD151428), Color(0xCC0D0D1C)),
            )
        } else {
            StigmaBrushes.FrostedFloat
        }
    val borderBrush =
        if (selected) {
            Brush.linearGradient(listOf(accent, StigmaPalette.StigmaGoldBright.copy(alpha = 0.55f)))
        } else {
            StigmaBrushes.HairlineBorder
        }

    Box(
        modifier =
            Modifier
                .width(156.dp)
                .height(72.dp)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.95f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.CardSmall,
                    backgroundBrush = bgBrush,
                    borderBrush = borderBrush,
                    borderWidth = if (selected) 1.dp else 0.65.dp,
                    accentRim = accent,
                    showSpecularSheen = selected,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = stage.gradeTag ?: "0${index + 1}",
                        color = accent,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.ExtraBold,
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(accent.copy(alpha = 0.18f))
                                .padding(horizontal = 4.5.dp, vertical = 0.5.dp),
                    )
                    stage.mitText?.let { mit ->
                        Text(
                            text = mit,
                            color = StigmaPalette.StarlightHighlight,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Box(
                    modifier =
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (selected) accent else Color(0x38FFFFFF)),
                )
            }
            Text(
                text = stage.name,
                color = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                style = EraStigmaTypography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stage.scaleLabel ?: if (stage.matchedEnemy?.isBoss == true) "首领" else "常规",
                    color = accent.copy(alpha = 0.9f),
                    fontSize = 9.sp,
                    maxLines = 1,
                )
                stage.hpText?.let { hp ->
                    Text(
                        text = "HP $hp",
                        color = StigmaPalette.TextSecondary,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 右下角星铁风「发起出击」流光主按钮。 */
@Composable
private fun SortieDeployCtaButton(
    stage: EraSortieStage,
    accent: Color,
    onDeploy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val isBoss = stage.matchedEnemy?.isBoss == true
    val bgBrush =
        if (isBoss) {
            Brush.linearGradient(listOf(Color(0xE6D13262), Color(0xF08B1A45), Color(0xF254102E)))
        } else {
            StigmaBrushes.GoldButton
        }
    val textColor = if (isBoss) StigmaPalette.TextPrimary else StigmaPalette.TextOnGold
    val subColor = if (isBoss) Color(0xD9FFD4E2) else Color(0xBF171320)
    val subTag =
        listOfNotNull(stage.gradeTag, stage.scaleLabel).joinToString(" · ").ifEmpty { "立即开战" }

    Box(
        modifier =
            modifier
                .widthIn(min = 158.dp)
                .height(46.dp)
                .shadow(
                    elevation = 10.dp,
                    shape = StigmaShape.Button,
                    ambientColor = accent.copy(alpha = 0.55f),
                )
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.94f)
                .stigmaFrostedGlass(
                    shape = StigmaShape.Button,
                    backgroundBrush = bgBrush,
                    borderBrush = Brush.linearGradient(listOf(Color(0xEBFFFFFF), accent.copy(alpha = 0.8f))),
                    borderWidth = 0.95.dp,
                    accentRim = Color.White,
                    showSpecularSheen = false,
                )
                .stigmaShimmerSweep(enabled = true, durationMillis = 3600, highlightColor = Color.White)
                .clickable(interactionSource = interaction, indication = null, onClick = onDeploy)
                .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = "✦ 发起出击",
                color = textColor,
                style = EraStigmaTypography.labelLarge,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp,
                maxLines = 1,
            )
            Text(
                text = subTag,
                color = subColor,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}
