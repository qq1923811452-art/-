@file:Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.worldbook

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.R
import com.mistbell.tavern.v3.feature.worldbook.core.SelectiveLogic
import com.mistbell.tavern.v3.ui.tavern.TavernCheck
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogActions
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.TavernSubScreenScaffold
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

private val PLACEMENT_CHOICES =
    listOf(
        WorldBookPlacement.POSITION_BEFORE_PROMPT to "角色前",
        WorldBookPlacement.POSITION_AFTER_PROMPT to "角色后",
        WorldBookPlacement.POSITION_DEPTH to "指定深度",
        WorldBookPlacement.POSITION_AN_BEFORE to "AN 前",
        WorldBookPlacement.POSITION_AN_AFTER to "AN 后",
        WorldBookPlacement.POSITION_EM_BEFORE to "示例前",
        WorldBookPlacement.POSITION_EM_AFTER to "示例后",
    )

private val DEPTH_ROLE_CHOICES =
    listOf(
        WorldBookPlacement.DEPTH_ROLE_SYSTEM to "system",
        WorldBookPlacement.DEPTH_ROLE_USER to "user",
        WorldBookPlacement.DEPTH_ROLE_ASSISTANT to "assistant",
    )

@Composable
fun WorldBookLibraryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { WorldBookLibraryStore(File(context.filesDir, "worldbooks")) }
    val settings =
        remember(context) {
            context.getSharedPreferences("mistbell-v3-settings", android.content.Context.MODE_PRIVATE)
        }
    var activeBookId by remember(settings) {
        mutableStateOf(settings.getString("active_worldbook_id", "") ?: "")
    }
    var books by remember { mutableStateOf(emptyList<WorldBook>()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var editingEntryId by remember { mutableStateOf<String?>(null) }
    var requireSecondaryMatch by remember { mutableStateOf(false) }
    var recursive by remember { mutableStateOf(false) }
    var showBookDialog by remember { mutableStateOf(false) }
    var showEntryDialog by remember { mutableStateOf(false) }
    var deleteBook by remember { mutableStateOf<WorldBook?>(null) }
    var newBookName by remember { mutableStateOf("") }
    var comment by remember { mutableStateOf("") }
    var keys by remember { mutableStateOf("") }
    var secondaryKeys by remember { mutableStateOf("") }
    var orderText by remember { mutableStateOf("0") }
    var insertPosition by remember { mutableStateOf(WorldBookPlacement.POSITION_BEFORE_PROMPT) }
    var depthText by remember { mutableStateOf("0") }
    var probabilityText by remember { mutableStateOf("100") }
    var depthRole by remember { mutableStateOf(WorldBookPlacement.DEPTH_ROLE_SYSTEM) }
    var groupName by remember { mutableStateOf("") }
    var sticky by remember { mutableStateOf(false) }
    var cooldownText by remember { mutableStateOf("0") }
    var delayText by remember { mutableStateOf("0") }
    var content by remember { mutableStateOf("") }
    var constant by remember { mutableStateOf(false) }
    var disabled by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("本机世界书；支持 SillyTavern World Info JSON 导入导出。") }
    val selected = books.firstOrNull { it.id == selectedId }

    fun refresh(select: String? = selectedId) {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { store.list() } }
                .onSuccess {
                    books = it
                    selectedId = select?.takeIf { id -> it.any { book -> book.id == id } }
                }
                .onFailure { status = "读取失败：" + (it.message ?: it::class.java.simpleName) }
        }
    }

    fun editEntry(entry: WorldBookEntry?) {
        editingEntryId = entry?.id
        requireSecondaryMatch = entry?.requireSecondaryMatch ?: false
        recursive = entry?.recursive ?: false
        comment = entry?.comment.orEmpty()
        keys = entry?.keys.orEmpty().joinToString(", ")
        secondaryKeys = entry?.secondaryKeys.orEmpty().joinToString(", ")
        orderText = (entry?.order ?: 0).toString()
        insertPosition = entry?.insertPosition ?: WorldBookPlacement.POSITION_BEFORE_PROMPT
        depthText = (entry?.depth ?: 0).toString()
        probabilityText = ((entry?.probability ?: 1.0) * 100.0).roundToInt().coerceIn(0, 100).toString()
        depthRole = entry?.depthRole ?: WorldBookPlacement.DEPTH_ROLE_SYSTEM
        groupName = entry?.groupName.orEmpty()
        sticky = entry?.sticky ?: false
        cooldownText = (entry?.cooldown ?: 0).toString()
        delayText = (entry?.delay ?: 0).toString()
        content = entry?.content.orEmpty()
        constant = entry?.constant ?: false
        disabled = entry?.disable ?: false
        showEntryDialog = true
    }

    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val raw =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    val output = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(output.size() + count <= 5 * 1024 * 1024) { "世界书 JSON 超过 5 MiB。" }
                                        output.write(buffer, 0, count)
                                    }
                                    output.toByteArray().toString(Charsets.UTF_8)
                                } ?: error("无法读取文件")
                            }
                        val parsed = WorldBookParser.parse(raw, "导入的世界书") ?: error("JSON 格式无效")
                        withContext(Dispatchers.IO) { store.save(parsed.copy(id = UUID.randomUUID().toString())) }
                        parsed
                    }.onSuccess {
                        status = "已导入：" + it.name
                        refresh()
                    }
                        .onFailure { status = "导入失败：" + (it.message ?: it::class.java.simpleName) }
                }
            }
        }

    val exportTarget = remember { mutableStateOf<WorldBook?>(null) }
    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val target = exportTarget.value
            exportTarget.value = null
            if (uri != null && target != null) {
                scope.launch {
                    runCatching {
                        val json = store.export(target)
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                                ?: error("无法写入文件")
                        }
                    }.onSuccess { status = "已导出：" + target.name }
                        .onFailure { status = "导出失败：" + (it.message ?: it::class.java.simpleName) }
                }
            }
        }

    LaunchedEffect(Unit) { refresh(null) }

    TavernSubScreenScaffold(
        title = selected?.name ?: "世界书管理",
        subtitle = if (selected != null) "${selected.entries.size} 个条目" else "共 ${books.size} 本世界书",
        backgroundDrawable = R.drawable.bg_tavern,
        onBack = { if (selectedId != null) selectedId = null else onBack() },
        trailing = {
            if (selected != null) {
                TavernPill(label = "+ 添加条目", filled = true, onClick = { editEntry(null) })
            } else {
                TavernPill(
                    label = "导入 JSON",
                    onClick = { importLauncher.launch(arrayOf("application/json", "text/json", "*/*")) },
                )
            }
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    text = status,
                    color = TavernPalette.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
            if (selected == null) {
                item {
                    TavernPill(
                        label = "+ 新建世界书",
                        filled = true,
                        onClick = {
                            newBookName = ""
                            showBookDialog = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                items(books, key = WorldBook::id) { book ->
                    val isActive = activeBookId == book.id
                    TavernGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        borderColor = if (isActive) TavernPalette.Purple.copy(alpha = 0.65f) else TavernPalette.Border,
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = book.name,
                                    color = TavernPalette.TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (isActive) "全局启用中" else "未启用",
                                    color = if (isActive) TavernPalette.Success else TavernPalette.TextTertiary,
                                    fontSize = 11.sp,
                                )
                            }
                            Text(
                                text = "${book.entries.size} 个条目 · ${book.entries.count { !it.disable }} 个启用",
                                color = TavernPalette.TextSecondary,
                                fontSize = 12.sp,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TavernPill(label = "管理条目", filled = true, onClick = { selectedId = book.id })
                                TavernPill(
                                    label = if (isActive) "停用聊天" else "启用聊天",
                                    onClick = {
                                        activeBookId = if (isActive) "" else book.id
                                        settings.edit().apply {
                                            if (activeBookId.isBlank()) {
                                                remove("active_worldbook_id")
                                            } else {
                                                putString("active_worldbook_id", activeBookId)
                                            }
                                        }.apply()
                                        status =
                                            if (activeBookId == book.id) {
                                                "聊天已启用世界书：${book.name}"
                                            } else {
                                                "已停用外部世界书"
                                            }
                                    },
                                )
                                TavernPill(
                                    label = "导出",
                                    onClick = {
                                        exportTarget.value = book
                                        exportLauncher.launch(book.name + ".json")
                                    },
                                )
                                TavernPill(
                                    label = "删除",
                                    danger = true,
                                    onClick = { deleteBook = book },
                                )
                            }
                        }
                    }
                }
            } else {
                items(selected.entries.sortedBy { it.order }, key = WorldBookEntry::id) { entry ->
                    TavernGlassCard(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = entry.comment.ifBlank { entry.keys.joinToString(", ").ifBlank { "未命名条目" } },
                                    color = TavernPalette.TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text =
                                        when {
                                            entry.disable -> "已停用"
                                            entry.constant -> "常驻"
                                            else -> "关键词"
                                        },
                                    color =
                                        when {
                                            entry.disable -> TavernPalette.TextTertiary
                                            entry.constant -> TavernPalette.PurpleSoft
                                            else -> TavernPalette.Success
                                        },
                                    fontSize = 11.sp,
                                )
                            }
                            if (entry.keys.isNotEmpty()) {
                                Text(
                                    text = "词条：${entry.keys.joinToString(", ")}",
                                    color = TavernPalette.TextTertiary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = entry.content,
                                color = TavernPalette.TextSecondary,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TavernPill(
                                    label = if (entry.disable) "启用" else "停用",
                                    onClick = {
                                        scope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) {
                                                    store.save(
                                                        selected.copy(
                                                            entries =
                                                                selected.entries.map {
                                                                    if (it.id == entry.id) it.copy(disable = !it.disable) else it
                                                                },
                                                        ),
                                                    )
                                                }
                                            }.onSuccess {
                                                refresh(selected.id)
                                                status = "条目状态已更新"
                                            }
                                                .onFailure { status = "更新失败：" + (it.message ?: it::class.java.simpleName) }
                                        }
                                    },
                                )
                                TavernPill(label = "编辑", filled = true, onClick = { editEntry(entry) })
                                TavernPill(
                                    label = "删除",
                                    danger = true,
                                    onClick = {
                                        scope.launch {
                                            runCatching {
                                                withContext(Dispatchers.IO) {
                                                    store.save(selected.copy(entries = selected.entries.filterNot { it.id == entry.id }))
                                                }
                                            }.onSuccess {
                                                refresh(selected.id)
                                                status = "条目已删除"
                                            }
                                                .onFailure { status = "删除失败：" + (it.message ?: it::class.java.simpleName) }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBookDialog) {
        TavernDialog(onDismissRequest = { showBookDialog = false }) {
            TavernDialogTitle(title = "新建世界书", subtitle = "创建后可添加常驻或关键词条目")
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = newBookName,
                onValueChange = { newBookName = it },
                label = { Text("世界书名称") },
                singleLine = true,
                shape = TavernShape.CardSmall,
                colors = tavernTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            TavernDialogActions(
                confirmLabel = "创建",
                confirmEnabled = newBookName.isNotBlank(),
                onDismiss = { showBookDialog = false },
                onConfirm = {
                    showBookDialog = false
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                store.save(WorldBook(UUID.randomUUID().toString(), newBookName.trim(), emptyList()))
                            }
                        }.onSuccess {
                            refresh(it.id)
                            status = "世界书已创建"
                        }
                            .onFailure { status = "创建失败：" + (it.message ?: it::class.java.simpleName) }
                    }
                },
            )
        }
    }

    if (showEntryDialog && selected != null) {
        TavernDialog(onDismissRequest = { showEntryDialog = false }) {
            TavernDialogTitle(
                title = if (editingEntryId == null) "新建条目" else "编辑条目",
                subtitle = selected.name,
            )
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it },
                    label = { Text("条目名称") },
                    singleLine = true,
                    shape = TavernShape.CardSmall,
                    colors = tavernTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = keys,
                    onValueChange = { keys = it },
                    label = { Text("关键词（逗号分隔，支持 /正则/）") },
                    shape = TavernShape.CardSmall,
                    colors = tavernTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secondaryKeys,
                    onValueChange = { secondaryKeys = it },
                    label = { Text("二级关键词（逗号分隔）") },
                    shape = TavernShape.CardSmall,
                    colors = tavernTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                EntryCheckRow("要求匹配二级关键词", requireSecondaryMatch) { requireSecondaryMatch = it }
                EntryCheckRow("递归扫描新内容", recursive) { recursive = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = orderText,
                        onValueChange = { orderText = it.filter(Char::isDigit).take(6) },
                        label = { Text("插入顺序") },
                        singleLine = true,
                        shape = TavernShape.CardSmall,
                        colors = tavernTextFieldColors(),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = probabilityText,
                        onValueChange = { probabilityText = it.filter(Char::isDigit).take(3) },
                        label = { Text("概率 0-100%") },
                        singleLine = true,
                        shape = TavernShape.CardSmall,
                        colors = tavernTextFieldColors(),
                        modifier = Modifier.weight(1f),
                    )
                }
                Text("插入位置", color = TavernPalette.TextSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PLACEMENT_CHOICES.forEach { (value, label) ->
                        TavernPill(
                            label = label,
                            filled = insertPosition == value,
                            onClick = { insertPosition = value },
                        )
                    }
                }
                if (insertPosition == WorldBookPlacement.POSITION_DEPTH) {
                    OutlinedTextField(
                        value = depthText,
                        onValueChange = { depthText = it.filter(Char::isDigit).take(2) },
                        label = { Text("深度（0-10）") },
                        singleLine = true,
                        shape = TavernShape.CardSmall,
                        colors = tavernTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("深度角色", color = TavernPalette.TextSecondary, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DEPTH_ROLE_CHOICES.forEach { (value, label) ->
                            TavernPill(
                                label = label,
                                filled = depthRole == value,
                                onClick = { depthRole = value },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = groupName,
                    onValueChange = { groupName = it },
                    label = { Text("互斥组名称（可选）") },
                    singleLine = true,
                    shape = TavernShape.CardSmall,
                    colors = tavernTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = cooldownText,
                        onValueChange = { cooldownText = it.filter(Char::isDigit).take(4) },
                        label = { Text("冷却轮数") },
                        singleLine = true,
                        shape = TavernShape.CardSmall,
                        colors = tavernTextFieldColors(),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = delayText,
                        onValueChange = { delayText = it.filter(Char::isDigit).take(4) },
                        label = { Text("延迟轮数") },
                        singleLine = true,
                        shape = TavernShape.CardSmall,
                        colors = tavernTextFieldColors(),
                        modifier = Modifier.weight(1f),
                    )
                }
                EntryCheckRow("粘性触发", sticky) { sticky = it }
                EntryCheckRow("常驻注入", constant) { constant = it }
                EntryCheckRow("停用条目", disabled) { disabled = it }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("条目内容 *") },
                    minLines = 4,
                    shape = TavernShape.CardSmall,
                    colors = tavernTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TavernDialogActions(
                confirmLabel = "保存",
                confirmEnabled = content.isNotBlank(),
                onDismiss = { showEntryDialog = false },
                onConfirm = {
                    val normalizedPosition = insertPosition.trim().lowercase(Locale.ROOT)
                    val entryPosition =
                        normalizedPosition.takeIf { pos -> PLACEMENT_CHOICES.any { it.first == pos } }
                            ?: WorldBookPlacement.POSITION_BEFORE_PROMPT
                    val entryDepth =
                        if (entryPosition == WorldBookPlacement.POSITION_DEPTH) {
                            depthText.toIntOrNull()?.coerceIn(0, 10) ?: 0
                        } else {
                            0
                        }
                    val normalizedRole = depthRole.trim().lowercase(Locale.ROOT)
                    val existingEntry = selected.entries.firstOrNull { it.id == editingEntryId }
                    val stickyTurns =
                        if (sticky) {
                            existingEntry?.effectiveStickyTurns?.coerceAtLeast(1) ?: 1
                        } else {
                            0
                        }
                    val entry =
                        WorldBookEntry(
                            id = editingEntryId ?: UUID.randomUUID().toString(),
                            bookId = selected.id,
                            comment = comment.trim(),
                            keys = WorldBookParser.splitKeywordString(keys),
                            content = content,
                            requireSecondaryMatch = requireSecondaryMatch,
                            recursive = recursive,
                            constant = constant,
                            disable = disabled,
                            secondaryKeys = WorldBookParser.splitKeywordString(secondaryKeys),
                            order = orderText.toIntOrNull()?.coerceIn(0, 999999) ?: 0,
                            insertPosition = entryPosition,
                            depth = entryDepth,
                            probability = (probabilityText.toIntOrNull() ?: 100).coerceIn(0, 100) / 100.0,
                            depthRole =
                                normalizedRole.takeIf { r -> DEPTH_ROLE_CHOICES.any { it.first == r } }
                                    ?: WorldBookPlacement.DEPTH_ROLE_SYSTEM,
                            groupName = groupName.trim(),
                            sticky = sticky,
                            stickyTurns = stickyTurns,
                            cooldown = cooldownText.toIntOrNull()?.coerceIn(0, 9999) ?: 0,
                            delay = delayText.toIntOrNull()?.coerceIn(0, 9999) ?: 0,
                            selectiveLogic = existingEntry?.selectiveLogic ?: SelectiveLogic.AND_ANY,
                            preventRecursion = existingEntry?.preventRecursion ?: false,
                            excludeRecursion = existingEntry?.excludeRecursion ?: false,
                            delayUntilRecursion = existingEntry?.delayUntilRecursion ?: false,
                            caseSensitive = existingEntry?.caseSensitive ?: false,
                            matchWholeWords = existingEntry?.matchWholeWords ?: false,
                        )
                    showEntryDialog = false
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                val latest = store.list().firstOrNull { it.id == selected.id } ?: selected
                                store.save(latest.copy(entries = latest.entries.filterNot { it.id == entry.id } + entry))
                            }
                        }.onSuccess {
                            refresh(selected.id)
                            status = "条目已保存"
                        }
                            .onFailure { status = "保存失败：" + (it.message ?: it::class.java.simpleName) }
                    }
                },
            )
        }
    }

    deleteBook?.let { target ->
        TavernDialog(onDismissRequest = { deleteBook = null }) {
            TavernDialogTitle(
                title = "删除世界书？",
                subtitle = "将从本机删除“${target.name}”。",
            )
            TavernDialogActions(
                confirmLabel = "删除",
                dangerConfirm = true,
                onDismiss = { deleteBook = null },
                onConfirm = {
                    deleteBook = null
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { store.delete(target.id) } }
                            .onSuccess {
                                if (activeBookId == target.id) {
                                    activeBookId = ""
                                    settings.edit().remove("active_worldbook_id").apply()
                                }
                                refresh(null)
                                status = "世界书已删除"
                            }
                            .onFailure { status = "删除失败：" + (it.message ?: it::class.java.simpleName) }
                    }
                },
            )
        }
    }
}

@Composable
private fun EntryCheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onCheckedChange(!checked) }
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TavernCheck(checked = checked)
        Text(text = label, color = TavernPalette.TextPrimary, fontSize = 13.sp)
    }
}
