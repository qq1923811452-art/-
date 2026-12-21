package com.mistbell.tavern.v3.feature.character

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.R
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2MemoryRuntime
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2ModelAssetManager
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.ui.CharacterAvatar
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogActions
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.TavernSubScreenScaffold
import com.mistbell.tavern.v3.ui.tavern.rememberTavernListState
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private const val MAX_CHARACTER_ART_BYTES = 8 * 1024 * 1024

@Suppress("LongMethod", "ThrowsCount", "CyclomaticComplexMethod", "FunctionNaming", "TooGenericExceptionCaught")
@Composable
fun CharacterCardLibraryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { CharacterCardLibraryStore(File(context.filesDir, "characters")) }
    val artStore = remember(context) { CharacterArtStore(CharacterArtStore.directoryOf(context.filesDir)) }
    var cards by remember { mutableStateOf(emptyList<StoredCharacterCard>()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<StoredCharacterCard?>(null) }
    var exportTarget by remember { mutableStateOf<StoredCharacterCard?>(null) }
    var status by remember { mutableStateOf("角色卡保存在应用私有目录；导入/导出使用 SillyTavern JSON 格式。") }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var personality by remember { mutableStateOf("") }
    var scenario by remember { mutableStateOf("") }
    var firstMessage by remember { mutableStateOf("") }
    var exampleDialogue by remember { mutableStateOf("") }
    var creatorNotes by remember { mutableStateOf("") }
    var systemPrompt by remember { mutableStateOf("") }
    var postHistoryInstructions by remember { mutableStateOf("") }
    val alternateGreetings = remember { mutableStateListOf<String>() }
    var characterBookJson by remember { mutableStateOf("") }
    var characterBookError by remember { mutableStateOf<String?>(null) }
    var tagsText by remember { mutableStateOf("") }
    var creator by remember { mutableStateOf("") }
    var visualSearchQuery by remember { mutableStateOf("") }
    var visualSearchBusy by remember { mutableStateOf(false) }
    var visualSearchResults by remember { mutableStateOf<List<VisualCharacterMatch>?>(null) }
    val visualSearchSeq = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    var visualSearchJob by remember { mutableStateOf<Job?>(null) }
    var expressionTarget by remember { mutableStateOf<StoredCharacterCard?>(null) }
    val diagnostics = remember(context) { DiagnosticLogStore(context.applicationContext.filesDir) }

    fun refresh() {
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { store.list() } }
                .onSuccess { cards = it }
                .onFailure { status = "读取角色卡失败：${it.message ?: it::class.java.simpleName}" }
        }
    }

    val expressionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val target = expressionTarget
            expressionTarget = null
            if (uris.isNotEmpty() && target != null) {
                scope.launch {
                    runCatching {
                        val existingCount = target.card.expressionPortraitFileNames.size
                        val remainingSlots =
                            (CharacterCardJsonCodec.MAX_EXPRESSION_PORTRAITS - existingCount).coerceAtLeast(0)
                        require(remainingSlots > 0) {
                            "最多支持 ${CharacterCardJsonCodec.MAX_EXPRESSION_PORTRAITS} 张表情差分，请先清理后再添加。"
                        }
                        val counts =
                            withContext(Dispatchers.IO) {
                                val savedInBatch = mutableListOf<String>()
                                try {
                                    uris.take(remainingSlots).forEach { uri ->
                                        val bytes =
                                            context.contentResolver.openInputStream(uri)?.use { input ->
                                                val output = java.io.ByteArrayOutputStream()
                                                val buffer = ByteArray(8192)
                                                while (true) {
                                                    val count = input.read(buffer)
                                                    if (count < 0) break
                                                    require(output.size() + count <= MAX_CHARACTER_ART_BYTES) {
                                                        "单张表情差分图片超过 8 MiB 限制。"
                                                    }
                                                    output.write(buffer, 0, count)
                                                }
                                                output.toByteArray()
                                            } ?: return@forEach
                                        savedInBatch += artStore.save(CharacterArtKind.Expression, target.card.name, bytes)
                                    }
                                    val merged = (target.card.expressionPortraitFileNames + savedInBatch).distinct()
                                    store.save(target.id, target.card.copy(expressionPortraitFileNames = merged))
                                    (merged.size - existingCount) to merged.size
                                } catch (failure: Throwable) {
                                    if (savedInBatch.isNotEmpty()) {
                                        runCatching {
                                            orphanedArtNames(store.list(), savedInBatch).forEach { artStore.delete(it) }
                                        }
                                    }
                                    throw failure
                                }
                            }
                        counts
                    }.onSuccess { (addedCount, totalCount) ->
                        refresh()
                        CharacterLibraryRevision.bump()
                        status = "已为 ${target.card.name} 添加 $addedCount 张表情差分（共 $totalCount 张）。"
                    }.onFailure {
                        status = "添加表情差分失败：${it.message ?: it::class.java.simpleName}"
                    }
                }
            }
        }

    fun runVisualSearch() {
        val query = visualSearchQuery.trim()
        if (query.isEmpty()) {
            visualSearchResults = null
            return
        }
        if (visualSearchBusy) return
        val searchSeq = visualSearchSeq.incrementAndGet()
        visualSearchBusy = true
        status = "正在用本地 EmbeddingGemma 2 执行视觉以文搜图……"
        visualSearchJob?.cancel()
        visualSearchJob =
            scope.launch {
                try {
                    val settings = context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
                    val assets =
                        EmbeddingGemma2ModelAssetManager(
                            modelDirectory = File(context.filesDir, "models"),
                            preferQualcommSm8650Model = settings.getBoolean("embedding_qualcomm_sm8650_model", false),
                            allowCustomModel = settings.getBoolean("embedding_allow_custom_model", false),
                        )
                    val installed = withContext(Dispatchers.IO) { assets.verifyInstalled() }
                    if (visualSearchSeq.get() != searchSeq) return@launch
                    if (installed == null) {
                        status = "本地向量模型未安装，无法执行视觉以文搜图；已仅按角色名/标签筛选。"
                        visualSearchResults = null
                        return@launch
                    }
                    val dims =
                        settings.getInt("embedding_output_dimensions", EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS)
                            .takeIf { it in EmbeddingGemma2TextPolicy.supportedDimensions }
                            ?: EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS
                    val engine =
                        EmbeddingEngineProcessHolder.acquire(
                            context = context.applicationContext,
                            modelFile = installed.file,
                            npuModelCompatible = installed.isQualcommSm8650Optimized,
                            diagnostics = diagnostics,
                            modalities = EmbeddingModalityConfig.VISION,
                        )
                    if (visualSearchSeq.get() != searchSeq) return@launch
                    val adapter = EmbeddingGemma2RuntimeAdapter(engine = engine, outputDimensions = dims)
                    if (!adapter.supportsVision) {
                        status = "当前本地模型未启用视觉编码器（可能为纯文本模型包），暂不支持以文搜图。"
                        visualSearchResults = null
                        return@launch
                    }
                    val cacheNs =
                        "${EmbeddingGemma2MemoryRuntime.snapshotIdentity(adapter.model.modelId, installed.sha256)}|dims=$dims"
                    val matches =
                        CharacterVisualIndex.searchCharactersByVisualQuery(
                            cards = cards,
                            query = query,
                            loadArtBytes = { fileName -> CharacterArtMemory.getOrLoad(context.filesDir, fileName) },
                            embedQuery = { q -> adapter.embedQueries(listOf(q)).vectors.single() },
                            embedImages = { batch -> adapter.embedImages(batch).vectors },
                            cacheNamespace = cacheNs,
                            diskCacheDir = CharacterVisualIndex.defaultCacheDir(context),
                            onDiagnostic = { event, detail -> diagnostics.info(event, detail) },
                        )
                    if (visualSearchSeq.get() != searchSeq || visualSearchQuery.trim() != query) return@launch
                    visualSearchResults = matches
                    status = "以文搜图完成：命中 ${matches.size} 张角色卡。"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (visualSearchSeq.get() == searchSeq) {
                        status = "视觉搜图失败：${error.message ?: error::class.java.simpleName}"
                        visualSearchResults = null
                    }
                } finally {
                    if (visualSearchSeq.get() == searchSeq) {
                        visualSearchBusy = false
                    }
                }
            }
    }

    fun beginEdit(item: StoredCharacterCard?) {
        editingId = item?.id
        val card = item?.card
        name = card?.name.orEmpty()
        description = card?.description.orEmpty()
        personality = card?.personality.orEmpty()
        scenario = card?.scenario.orEmpty()
        firstMessage = card?.firstMessage.orEmpty()
        exampleDialogue = card?.exampleDialogue.orEmpty()
        creatorNotes = card?.creatorNotes.orEmpty()
        systemPrompt = card?.systemPrompt.orEmpty()
        postHistoryInstructions = card?.postHistoryInstructions.orEmpty()
        alternateGreetings.clear()
        alternateGreetings.addAll(card?.alternateGreetings.orEmpty())
        characterBookJson = card?.characterBookJson.orEmpty()
        characterBookError = null
        tagsText = card?.tags.orEmpty().joinToString(", ")
        creator = card?.creator.orEmpty()
        showEditor = true
    }

    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val bytes =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    val output = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(output.size() + count <= MAX_CHARACTER_ART_BYTES) {
                                            "角色卡文件超过 8 MiB 限制。"
                                        }
                                        output.write(buffer, 0, count)
                                    }
                                    output.toByteArray()
                                } ?: throw IllegalStateException("无法读取所选文件。")
                            }
                        val png = PngCharacterCardCodec.isPng(bytes)
                        val raw =
                            if (png) {
                                PngCharacterCardCodec.extractCardJson(bytes)
                                    ?: throw IllegalArgumentException("PNG 中未找到 chara/ccv3 角色卡数据。")
                            } else {
                                bytes.toString(Charsets.UTF_8)
                            }
                        val card = LegacyCharacterCardImporter.import(raw)
                        withContext(Dispatchers.IO) {
                            if (!png) {
                                store.save(null, card).card
                            } else {
                                val avatar = artStore.save(CharacterArtKind.Avatar, card.name, bytes)
                                val portrait = artStore.save(CharacterArtKind.Portrait, card.name, bytes)
                                store.save(
                                    null,
                                    card.copy(
                                        avatarFileName = avatar,
                                        portraitFileName = portrait,
                                    ),
                                ).card
                            }
                        }
                    }.onSuccess {
                        refresh()
                        CharacterLibraryRevision.bump()
                        status = "已导入角色：${it.name}"
                    }.onFailure {
                        status = "导入失败：${it.message ?: it::class.java.simpleName}"
                    }
                }
            }
        }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val target = exportTarget
            exportTarget = null
            if (uri != null && target != null) {
                scope.launch {
                    runCatching {
                        val json = CharacterCardJsonCodec.export(target.card)
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openOutputStream(uri)
                                ?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                                ?: error("无法写入所选导出位置。")
                        }
                    }.onSuccess { status = "已导出角色：${target.card.name}" }
                        .onFailure { status = "导出失败：${it.message ?: it::class.java.simpleName}" }
                }
            }
        }

    var artTarget by remember { mutableStateOf<Pair<StoredCharacterCard, CharacterArtKind>?>(null) }
    val artLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val target = artTarget
            artTarget = null
            if (uri != null && target != null) {
                scope.launch {
                    runCatching {
                        val bytes =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    val output = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(output.size() + count <= MAX_CHARACTER_ART_BYTES) { "图片超过 8 MiB 限制。" }
                                        output.write(buffer, 0, count)
                                    }
                                    output.toByteArray()
                                } ?: error("无法读取所选图片。")
                            }
                        val (item, kind) = target
                        val previousFileName =
                            when (kind) {
                                CharacterArtKind.Avatar -> item.card.avatarFileName
                                CharacterArtKind.Portrait -> item.card.portraitFileName
                                CharacterArtKind.Expression -> null
                            }
                        if (kind == CharacterArtKind.Expression) {
                            require(
                                item.card.expressionPortraitFileNames.size < CharacterCardJsonCodec.MAX_EXPRESSION_PORTRAITS,
                            ) {
                                "最多支持 ${CharacterCardJsonCodec.MAX_EXPRESSION_PORTRAITS} 张表情差分，请先清理后再添加。"
                            }
                        }
                        val fileName = withContext(Dispatchers.IO) { artStore.save(kind, item.card.name, bytes) }
                        val updated =
                            when (kind) {
                                CharacterArtKind.Avatar -> item.card.copy(avatarFileName = fileName)
                                CharacterArtKind.Portrait -> item.card.copy(portraitFileName = fileName)
                                CharacterArtKind.Expression ->
                                    item.card.copy(
                                        expressionPortraitFileNames =
                                            (item.card.expressionPortraitFileNames + fileName)
                                                .distinct()
                                                .take(CharacterCardJsonCodec.MAX_EXPRESSION_PORTRAITS),
                                    )
                            }
                        withContext(Dispatchers.IO) {
                            store.save(item.id, updated)
                            orphanedArtNames(store.list(), listOf(previousFileName)).forEach { artStore.delete(it) }
                        }
                    }.onSuccess {
                        refresh()
                        CharacterLibraryRevision.bump()
                        status = "已更新角色形象：${target.first.card.name}"
                    }.onFailure {
                        status = "设置形象失败：${it.message ?: it::class.java.simpleName}"
                    }
                }
            }
        }

    LaunchedEffect(Unit) { refresh() }

    TavernSubScreenScaffold(
        title = if (showEditor) "编辑角色卡" else "角色管理",
        subtitle = if (showEditor) name.ifBlank { "新建角色" } else "共 ${cards.size} 张角色卡",
        backgroundDrawable = R.drawable.bg_tavern,
        onBack = { if (showEditor) showEditor = false else onBack() },
        trailing = {
            if (!showEditor) {
                TavernPill(label = "+ 新建角色", filled = true, onClick = { beginEdit(null) })
            }
        },
    ) {
        if (showEditor) {
            LazyColumn(
                state = rememberTavernListState("card_editor"),
                modifier = Modifier.fillMaxSize().imePadding(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    val editorCard = cards.firstOrNull { it.id == editingId }
                    TavernGlassCard(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "基础信息与形象",
                                color = TavernPalette.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CharacterAvatar(
                                    name = name.ifBlank { "?" },
                                    avatarFileName = editorCard?.card?.avatarFileName,
                                    size = 56.dp,
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val expressionCount = editorCard?.card?.expressionPortraitFileNames?.size ?: 0
                                    Text(
                                        text =
                                            (if (editorCard?.card?.portraitFileName == null) "立绘未设置" else "立绘已设置") +
                                                " · 表情差分 $expressionCount 张",
                                        color = TavernPalette.TextSecondary,
                                        fontSize = 12.sp,
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    ) {
                                        TavernPill(
                                            label = "头像",
                                            enabled = editorCard != null,
                                            onClick = {
                                                if (editorCard != null) {
                                                    artTarget = editorCard to CharacterArtKind.Avatar
                                                    artLauncher.launch(arrayOf("image/*"))
                                                }
                                            },
                                        )
                                        TavernPill(
                                            label = "立绘",
                                            enabled = editorCard != null,
                                            onClick = {
                                                if (editorCard != null) {
                                                    artTarget = editorCard to CharacterArtKind.Portrait
                                                    artLauncher.launch(arrayOf("image/*"))
                                                }
                                            },
                                        )
                                        TavernPill(
                                            label = "添加差分",
                                            enabled = editorCard != null,
                                            onClick = {
                                                if (editorCard != null) {
                                                    expressionTarget = editorCard
                                                    expressionLauncher.launch(arrayOf("image/*"))
                                                }
                                            },
                                        )
                                        if (editorCard != null && expressionCount > 0) {
                                            TavernPill(
                                                label = "清差分",
                                                danger = true,
                                                onClick = {
                                                    scope.launch {
                                                        runCatching {
                                                            withContext(Dispatchers.IO) {
                                                                val previous = editorCard.card.expressionPortraitFileNames
                                                                store.save(
                                                                    editorCard.id,
                                                                    editorCard.card.copy(expressionPortraitFileNames = emptyList()),
                                                                )
                                                                orphanedArtNames(store.list(), previous).forEach { artStore.delete(it) }
                                                            }
                                                        }.onSuccess {
                                                            refresh()
                                                            CharacterLibraryRevision.bump()
                                                            status = "已清空 ${editorCard.card.name} 的表情差分。"
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    if (editorCard == null) {
                                        Text(
                                            text = "先保存一次，再设置头像与立绘",
                                            color = TavernPalette.TextTertiary,
                                            fontSize = 11.sp,
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = name,
                                onValueChange = { name = it },
                                label = { Text("角色名称 *") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = description,
                                onValueChange = { description = it },
                                label = { Text("描述") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = personality,
                                onValueChange = { personality = it },
                                label = { Text("性格") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = scenario,
                                onValueChange = { scenario = it },
                                label = { Text("场景") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = firstMessage,
                                onValueChange = { firstMessage = it },
                                label = { Text("开场白") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = exampleDialogue,
                                onValueChange = { exampleDialogue = it },
                                label = { Text("示例对话") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = creatorNotes,
                                onValueChange = { creatorNotes = it },
                                label = { Text("创作者备注") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = systemPrompt,
                                onValueChange = { systemPrompt = it },
                                label = { Text("系统提示词") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = postHistoryInstructions,
                                onValueChange = { postHistoryInstructions = it },
                                label = { Text("历史后置指令") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "备用开场白（${alternateGreetings.size} 条，支持多行段落）",
                                    color = TavernPalette.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                TavernPill(label = "+ 添加一条", onClick = { alternateGreetings.add("") })
                            }
                            alternateGreetings.forEachIndexed { idx, greetingValue ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    OutlinedTextField(
                                        value = greetingValue,
                                        onValueChange = { alternateGreetings[idx] = it },
                                        label = { Text("备用开场白 #${idx + 1}") },
                                        modifier = Modifier.weight(1f),
                                        minLines = 2,
                                        shape = TavernShape.CardSmall,
                                        colors = tavernTextFieldColors(),
                                    )
                                    TavernPill(
                                        label = "删",
                                        danger = true,
                                        onClick = { alternateGreetings.removeAt(idx) },
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = characterBookJson,
                                onValueChange = {
                                    characterBookJson = it
                                    characterBookError = null
                                },
                                label = { Text("角色内嵌世界书 JSON（可选）") },
                                isError = characterBookError != null,
                                supportingText = characterBookError?.let { err -> { Text(err) } },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = tagsText,
                                onValueChange = { tagsText = it },
                                label = { Text("标签（逗号分隔）") },
                                modifier = Modifier.fillMaxWidth(),
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            OutlinedTextField(
                                value = creator,
                                onValueChange = { creator = it },
                                label = { Text("创作者") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = TavernShape.CardSmall,
                                colors = tavernTextFieldColors(),
                            )
                            Spacer(Modifier.height(4.dp))
                            TavernPill(
                                label = "保存角色卡",
                                filled = true,
                                enabled = name.isNotBlank(),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val trimmedBook = characterBookJson.trim().takeIf(String::isNotEmpty)
                                    if (trimmedBook != null &&
                                        runCatching { org.json.JSONObject(trimmedBook.removePrefix("\uFEFF")) }.isFailure
                                    ) {
                                        characterBookError = "JSON 格式无效，请检查引号、逗号或括号后再保存。"
                                        status = "保存失败：内嵌世界书 JSON 格式无效。"
                                        return@TavernPill
                                    }
                                    scope.launch {
                                        runCatching {
                                            val existingCard = cards.firstOrNull { it.id == editingId }?.card
                                            val card =
                                                CharacterCard(
                                                    name = name.trim(),
                                                    description = description,
                                                    personality = personality,
                                                    scenario = scenario,
                                                    firstMessage = firstMessage,
                                                    exampleDialogue = exampleDialogue,
                                                    creatorNotes = creatorNotes,
                                                    systemPrompt = systemPrompt,
                                                    postHistoryInstructions = postHistoryInstructions,
                                                    alternateGreetings =
                                                        alternateGreetings.map { it.trim() }.filter(String::isNotEmpty),
                                                    tags = tagsText.split(',').map { it.trim() }.filter(String::isNotEmpty),
                                                    creator = creator,
                                                    characterBookJson = trimmedBook,
                                                    avatarFileName = existingCard?.avatarFileName,
                                                    portraitFileName = existingCard?.portraitFileName,
                                                    redlines = existingCard?.redlines.orEmpty(),
                                                    expressionPortraitFileNames = existingCard?.expressionPortraitFileNames.orEmpty(),
                                                    extensionsJson = existingCard?.extensionsJson,
                                                    characterVersion = existingCard?.characterVersion.orEmpty(),
                                                    nickname = existingCard?.nickname.orEmpty(),
                                                    groupOnlyGreetings = existingCard?.groupOnlyGreetings.orEmpty(),
                                                )
                                            require(card.name.isNotBlank()) { "角色名称不能为空。" }
                                            withContext(Dispatchers.IO) { store.save(editingId, card) }
                                            card
                                        }.onSuccess {
                                            showEditor = false
                                            refresh()
                                            CharacterLibraryRevision.bump()
                                            status = "已保存角色：${it.name}"
                                        }.onFailure {
                                            status = "保存失败：${it.message ?: it::class.java.simpleName}"
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                state = rememberTavernListState("character_library"),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        text = status,
                        color = TavernPalette.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = visualSearchQuery,
                            onValueChange = {
                                visualSearchQuery = it
                                visualSearchResults = null
                                visualSearchSeq.incrementAndGet()
                                visualSearchJob?.cancel()
                                visualSearchJob = null
                                visualSearchBusy = false
                            },
                            label = { Text("以文搜图 / 搜角色") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            shape = TavernShape.CardSmall,
                            colors = tavernTextFieldColors(),
                        )
                        TavernPill(
                            label = if (visualSearchBusy) "搜图中…" else "视觉搜图",
                            filled = true,
                            enabled = !visualSearchBusy && visualSearchQuery.isNotBlank() && cards.isNotEmpty(),
                            onClick = ::runVisualSearch,
                        )
                    }
                    if (visualSearchResults != null) {
                        TavernPill(
                            label = "清除搜图筛选",
                            onClick = {
                                visualSearchSeq.incrementAndGet()
                                visualSearchJob?.cancel()
                                visualSearchJob = null
                                visualSearchBusy = false
                                visualSearchQuery = ""
                                visualSearchResults = null
                                status = "已清除视觉搜索筛选。"
                            },
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        TavernPill(
                            label = "+ 新建角色",
                            filled = true,
                            onClick = { beginEdit(null) },
                            modifier = Modifier.weight(1f),
                        )
                        TavernPill(
                            label = "导入 JSON / PNG",
                            onClick = {
                                importLauncher.launch(arrayOf("application/json", "text/json", "image/png", "*/*"))
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                val cardsById = cards.associateBy(StoredCharacterCard::id)
                val matchByCardId = visualSearchResults?.associateBy { it.storedCard.id }.orEmpty()
                val displayedCards =
                    when {
                        visualSearchResults != null ->
                            visualSearchResults!!.mapNotNull { match -> cardsById[match.storedCard.id] }
                        visualSearchQuery.isNotBlank() -> {
                            val q = visualSearchQuery.trim()
                            cards.filter {
                                it.card.name.contains(q, ignoreCase = true) ||
                                    it.card.tags.any { tag -> tag.contains(q, ignoreCase = true) }
                            }
                        }
                        else -> cards
                    }
                if (displayedCards.isEmpty()) {
                    item {
                        TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    text = if (cards.isEmpty()) "还没有角色卡" else "没有匹配的角色卡",
                                    color = TavernPalette.TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text =
                                        if (cards.isEmpty()) {
                                            "可以新建角色，或导入已有的 SillyTavern JSON / PNG 角色卡。"
                                        } else {
                                            "可尝试更换描述词，或点击“清除搜图筛选”。"
                                        },
                                    color = TavernPalette.TextSecondary,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                }
                items(displayedCards, key = StoredCharacterCard::id) { item ->
                    TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CharacterAvatar(
                                    name = item.card.name,
                                    avatarFileName = item.card.avatarFileName,
                                    size = 52.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.card.name,
                                        color = TavernPalette.TextPrimary,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    val visualMatch = matchByCardId[item.id]
                                    val exprCount = item.card.expressionPortraitFileNames.size
                                    val subtitle =
                                        buildString {
                                            append(if (item.card.portraitFileName == null) "未设置立绘" else "已设置立绘")
                                            if (exprCount > 0) append(" · 差分 $exprCount 张")
                                            if (visualMatch != null) {
                                                if (visualMatch.matchedArtFileName != null && visualMatch.score > 0.0) {
                                                    append(" · 视觉匹配 ${"%.2f".format(Locale.ROOT, visualMatch.score)}")
                                                } else if (visualMatch.matchedByText) {
                                                    append(" · 名称/标签匹配")
                                                }
                                            }
                                        }
                                    Text(
                                        text = subtitle,
                                        color = TavernPalette.TextTertiary,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                            if (item.card.description.isNotBlank()) {
                                Text(
                                    text = item.card.description,
                                    color = TavernPalette.TextSecondary,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    maxLines = 3,
                                )
                            }
                            if (item.card.tags.isNotEmpty()) {
                                Text(
                                    text = item.card.tags.joinToString(" · "),
                                    color = TavernPalette.PurpleSoft,
                                    fontSize = 11.sp,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            ) {
                                TavernPill(
                                    label = "头像",
                                    onClick = {
                                        artTarget = item to CharacterArtKind.Avatar
                                        artLauncher.launch(arrayOf("image/*"))
                                    },
                                )
                                TavernPill(
                                    label = "立绘",
                                    onClick = {
                                        artTarget = item to CharacterArtKind.Portrait
                                        artLauncher.launch(arrayOf("image/*"))
                                    },
                                )
                                TavernPill(
                                    label = "差分",
                                    onClick = {
                                        expressionTarget = item
                                        expressionLauncher.launch(arrayOf("image/*"))
                                    },
                                )
                                TavernPill(label = "编辑", filled = true, onClick = { beginEdit(item) })
                                TavernPill(
                                    label = "导出",
                                    onClick = {
                                        exportTarget = item
                                        exportLauncher.launch("${item.card.name}.json")
                                    },
                                )
                                TavernPill(
                                    label = "删除",
                                    danger = true,
                                    onClick = { deleteTarget = item },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        TavernDialog(onDismissRequest = { deleteTarget = null }) {
            TavernDialogTitle(
                title = "删除角色卡？",
                subtitle = "将从本机角色库删除“${target.card.name}”。此操作不会删除已导出的文件。",
            )
            TavernDialogActions(
                confirmLabel = "删除",
                dangerConfirm = true,
                onDismiss = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                require(store.delete(target.id)) { "角色卡删除失败。" }
                                orphanedArtNames(
                                    store.list(),
                                    listOf(target.card.avatarFileName, target.card.portraitFileName) +
                                        target.card.expressionPortraitFileNames,
                                ).forEach { artStore.delete(it) }
                            }
                        }.onSuccess {
                            refresh()
                            CharacterLibraryRevision.bump()
                            status = "已删除角色：${target.card.name}"
                        }
                            .onFailure { status = "删除失败：${it.message ?: it::class.java.simpleName}" }
                    }
                },
            )
        }
    }
}

private fun orphanedArtNames(
    remaining: List<StoredCharacterCard>,
    candidates: List<String?>,
): List<String> {
    val stillUsed =
        remaining.flatMap { stored ->
            buildList {
                stored.card.avatarFileName?.let(::add)
                stored.card.portraitFileName?.let(::add)
                addAll(stored.card.expressionPortraitFileNames)
            }
        }.toSet()
    return candidates.filterNotNull().distinct().filterNot(stillUsed::contains)
}
