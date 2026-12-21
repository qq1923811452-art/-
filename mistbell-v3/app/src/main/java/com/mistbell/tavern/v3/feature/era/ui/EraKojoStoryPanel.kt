@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "FunctionNaming",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

private enum class KojoViewerMode(val label: String) {
    LIVE_STORY("📜 本局剧情"),
    LIBRARY("📚 角色口上全文"),
}

/**
 * 会话栏抽屉内置「📖 口上剧情」面板：
 * - 模式 1「📜 本局剧情」：完整呈现当前游玩触发的对白与旁白（不丢叙述行、不被触摸短句挤占），支持搜索与一键复制；
 * - 模式 2「📚 角色口上全文」：直接读取 `<gameDir>/data/kojo/` 清洗口上库，支持切人/切口上版本/切分类/展开阅读全文。
 */
@Composable
internal fun EraKojoStoryPanel(
    gameDir: String?,
    members: List<EraDrawerMember>,
    currentTargetName: String?,
    kojoStoryLines: List<TurnDisplayLine>,
    modifier: Modifier = Modifier,
) {
    val hasLib = remember(gameDir) { EraKojoLibraryReader.hasKojoLibrary(gameDir) }
    var mode by remember(hasLib) {
        mutableStateOf(
            if (kojoStoryLines.isNotEmpty() || !hasLib) KojoViewerMode.LIVE_STORY else KojoViewerMode.LIBRARY,
        )
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KojoViewerMode.entries.forEach { m ->
                if (m == KojoViewerMode.LIBRARY && !hasLib) return@forEach
                val selected = mode == m
                val label =
                    if (m == KojoViewerMode.LIVE_STORY && kojoStoryLines.isNotEmpty()) {
                        "${m.label}(${kojoStoryLines.size})"
                    } else {
                        m.label
                    }
                Surface(
                    modifier = Modifier.height(26.dp).clickable { mode = m },
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) Color(0x38E5C170) else Color(0x1EFFFFFF),
                    border = BorderStroke(0.65.dp, if (selected) Color(0xFFE5C170) else Color(0x2EFFFFFF)),
                ) {
                    Box(modifier = Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = label,
                            color = if (selected) Color(0xFFFFE19C) else Color(0xFFD0C9DF),
                            fontSize = 10.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }

        when (mode) {
            KojoViewerMode.LIVE_STORY -> LiveKojoTranscriptView(kojoStoryLines = kojoStoryLines)
            KojoViewerMode.LIBRARY ->
                KojoLibraryBrowserView(
                    gameDir = gameDir,
                    members = members,
                    currentTargetName = currentTargetName,
                )
        }
    }
}

@Composable
private fun LiveKojoTranscriptView(kojoStoryLines: List<TurnDisplayLine>) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val texts =
        remember(kojoStoryLines) {
            kojoStoryLines.map { line ->
                line.uid to line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
            }.filter { it.second.isNotEmpty() }
        }
    val filtered =
        remember(texts, query) {
            val q = query.trim()
            if (q.isEmpty()) texts else texts.filter { it.second.contains(q, ignoreCase = true) }
        }

    LaunchedEffect(filtered.size, query) {
        if (query.isEmpty() && filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KojoSearchBox(
                query = query,
                placeholder = "搜索本局口上对白/旁白…",
                onQueryChange = { query = it },
                modifier = Modifier.weight(1f),
            )
            Surface(
                modifier =
                    Modifier
                        .height(27.dp)
                        .clickable(enabled = filtered.isNotEmpty()) {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val text = filtered.takeLast(60).joinToString("\n") { it.second }
                            cm?.setPrimaryClip(ClipData.newPlainText("era-kojo-story", text))
                            copied = true
                        },
                shape = RoundedCornerShape(8.dp),
                color = if (copied) Color(0x3334D399) else Color(0x28E5C170),
                border = BorderStroke(0.6.dp, if (copied) Color(0xFF6EE7B7) else Color(0x88E5C170)),
            ) {
                Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (copied) "✓ 已复制" else "复制近段",
                        color = if (copied) Color(0xFF6EE7B7) else Color(0xFFF6D992),
                        fontSize = 10.sp,
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "暂无已触发的口上剧情；点击会话、泡茶、摸头或幽会后将完整显示于此",
                    color = Color(0xFF9C93AE),
                    fontSize = 11.sp,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items(filtered, key = { "ks_${it.first}" }) { (_, txt) ->
                    val isSpeech = txt.contains("「") || txt.contains("『") || txt.contains("“")
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (isSpeech) Color(0x88241838) else Color(0x660E091A))
                                .border(
                                    0.55.dp,
                                    if (isSpeech) Color(0x55E5C170) else Color(0x22FFFFFF),
                                    RoundedCornerShape(9.dp),
                                )
                                .padding(horizontal = 10.dp, vertical = 6.5.dp),
                    ) {
                        Text(
                            text = txt,
                            color = if (isSpeech) Color(0xFFFFE7A8) else Color(0xFFEDE8F5),
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KojoLibraryBrowserView(
    gameDir: String?,
    members: List<EraDrawerMember>,
    currentTargetName: String?,
) {
    val initialName = currentTargetName?.takeIf { it.isNotBlank() } ?: members.firstOrNull()?.name
    var selectedName by remember(initialName) { mutableStateOf(initialName) }
    var charaIndex by remember { mutableStateOf<KojoCharacterIndex?>(null) }
    var loadingIndex by remember { mutableStateOf(false) }
    var selectedVariant by remember { mutableStateOf<String?>(null) }
    var selectedCategory by remember { mutableStateOf("daily") }
    var entries by remember { mutableStateOf<List<KojoStoryEntry>>(emptyList()) }
    var loadingEntries by remember { mutableStateOf(false) }
    var expandedHook by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }

    val selectedMember = remember(members, selectedName) { members.firstOrNull { it.name == selectedName } }
    val selectedCharaNo =
        remember(selectedMember) {
            selectedMember?.id?.removePrefix("chara:")?.toIntOrNull()
        }

    LaunchedEffect(gameDir, selectedCharaNo, selectedName) {
        loadingIndex = true
        val idx = EraKojoLibraryReader.loadCharacterIndex(gameDir, selectedCharaNo, selectedName)
        charaIndex = idx
        selectedVariant = idx?.variants?.firstOrNull()?.variant
        expandedHook = null
        loadingIndex = false
    }

    LaunchedEffect(charaIndex, selectedVariant, selectedCategory) {
        val idx = charaIndex
        val variant = selectedVariant
        if (idx == null || variant == null) {
            entries = emptyList()
            return@LaunchedEffect
        }
        loadingEntries = true
        entries = EraKojoLibraryReader.loadCategoryEntries(idx, variant, selectedCategory)
        expandedHook = entries.firstOrNull()?.hook
        loadingEntries = false
    }

    val filteredEntries =
        remember(entries, query) {
            val q = query.trim()
            if (q.isEmpty()) {
                entries
            } else {
                entries.filter { entry ->
                    entry.displayTitle.contains(q, ignoreCase = true) ||
                        entry.hook.contains(q, ignoreCase = true) ||
                        entry.sections.any { sec ->
                            sec.conditionLabel?.contains(q, ignoreCase = true) == true ||
                                sec.lines.any { it.text.contains(q, ignoreCase = true) }
                        }
                }
            }
        }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (members.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                members.forEach { member ->
                    val active = member.name == selectedName
                    KojoFilterChip(
                        label = member.name,
                        selected = active,
                        accent = Color(0xFFE5C170),
                        onClick = { selectedName = member.name },
                    )
                }
            }
        }

        val idx = charaIndex
        if (idx != null && idx.variants.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                idx.variants.forEach { v ->
                    KojoFilterChip(
                        label = "${v.label} (${v.sayLinesExported}行)",
                        selected = v.variant == selectedVariant,
                        accent = Color(0xFF5CE1E6),
                        onClick = { selectedVariant = v.variant },
                    )
                }
            }
        }

        val activeVariantMeta = idx?.variants?.firstOrNull { it.variant == selectedVariant }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            EraKojoLibraryReader.categories.forEach { (catId, catLabel) ->
                val cnt = activeVariantMeta?.byCategory?.get(catId) ?: 0
                KojoFilterChip(
                    label = if (cnt > 0) "$catLabel($cnt)" else catLabel,
                    selected = selectedCategory == catId,
                    accent = Color(0xFFF472B6),
                    onClick = { selectedCategory = catId },
                )
            }
        }

        KojoSearchBox(
            query = query,
            placeholder = "筛选事件名或台词关键词…",
            onQueryChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
        )

        when {
            loadingIndex || loadingEntries -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在读取口上剧本…", color = Color(0xFFD5CFE2), fontSize = 11.5.sp)
                }
            }
            idx == null -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "当前角色【${selectedName ?: "未选择"}】暂未收录个人口上 JSON",
                        color = Color(0xFF9C93AE),
                        fontSize = 11.5.sp,
                    )
                }
            }
            filteredEntries.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "该分类下暂无匹配口上条目",
                        color = Color(0xFF9C93AE),
                        fontSize = 11.5.sp,
                    )
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(
                        filteredEntries,
                        key = { index, item -> "${item.hook}_$index" },
                    ) { _, entry ->
                        val expanded = expandedHook == entry.hook
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (expanded) Color(0x99201634) else Color(0x66120D22))
                                    .border(
                                        0.65.dp,
                                        if (expanded) Color(0x88E5C170) else Color(0x2EFFFFFF),
                                        RoundedCornerShape(10.dp),
                                    )
                                    .clickable { expandedHook = if (expanded) null else entry.hook }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${if (expanded) "▾" else "▸"} ${entry.displayTitle}",
                                    color = if (expanded) Color(0xFFFFE19C) else Color(0xFFF3EFFA),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${entry.sayCount}行",
                                    color = Color(0xFFA79EB8),
                                    fontSize = 9.5.sp,
                                )
                            }
                            if (expanded) {
                                entry.sections.forEach { sec ->
                                    Column(
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(Color(0x660B0714))
                                                .padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        sec.conditionLabel?.let { cond ->
                                            Text(
                                                text = "✦ $cond",
                                                color = Color(0xFF5CE1E6),
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                        sec.lines.forEach { line ->
                                            Text(
                                                text = line.text,
                                                color = if (line.isSpeech) Color(0xFFFFE7A8) else Color(0xFFE6E0F0),
                                                fontSize = 11.sp,
                                                lineHeight = 16.sp,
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

@Composable
private fun KojoFilterChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(24.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = if (selected) accent.copy(alpha = 0.24f) else Color(0x1EFFFFFF),
        border = BorderStroke(0.6.dp, if (selected) accent else Color(0x2EFFFFFF)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                color = if (selected) accent else Color(0xFFD0C9DF),
                fontSize = 9.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun KojoSearchBox(
    query: String,
    placeholder: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .height(27.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x990B0714))
                .border(0.6.dp, Color(0x44E5C170), RoundedCornerShape(14.dp))
                .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text("⌕", color = Color(0xFFE5C170), fontSize = 11.sp)
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(placeholder, color = Color(0xFF8C82A0), fontSize = 10.sp, maxLines = 1)
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(color = Color(0xFFF6F2FA), fontSize = 10.5.sp),
                cursorBrush = SolidColor(Color(0xFFE5C170)),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Text(
                text = "✕",
                color = Color(0xFFABA2BE),
                fontSize = 10.sp,
                modifier = Modifier.clickable { onQueryChange("") }.padding(2.dp),
            )
        }
    }
}
