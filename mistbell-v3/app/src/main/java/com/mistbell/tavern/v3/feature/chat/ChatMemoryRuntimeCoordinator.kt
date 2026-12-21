package com.mistbell.tavern.v3.feature.chat

import android.content.Context
import android.os.Handler
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MacroSceneChunker
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.VectorDeltaProvider
import com.mistbell.tavern.v3.core.memory.VectorDeltaSegment
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextService
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.storage.AtomicMemoryOverrideStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicTemporalFactStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.core.storage.MemoryTextLoadResult
import com.mistbell.tavern.v3.core.storage.PersistedVectorSnapshotProvider
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.VectorSnapshotLoadResult
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.feature.character.CharacterRedlineOocGuard
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2MemoryRuntime
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2ModelAssetManager
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.memory.TemporalFactExtractionPipeline
import com.mistbell.tavern.v3.feature.memory.TemporalFactTextSyncResult
import com.mistbell.tavern.v3.feature.memory.TemporalFactTextSynchronizer
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import com.mistbell.tavern.v3.feature.worldbook.WorldbookSemanticSoftGate
import com.mistbell.tavern.v3.feature.worldbook.WorldbookVectorDiskCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.File
import java.util.Locale

/**
 * Owns local embedding runtime initialization, Base + Delta memory-store maintenance,
 * legacy oversized scene re-chunking, query enhancement + salience/temporal boosts, opt-in
 * structured prompt assembly, and disk-cached semantic worldbook recall.
 */
@Suppress("LargeClass", "LongParameterList")
internal class ChatMemoryRuntimeCoordinator(
    private val context: Context,
    private val mainHandler: Handler,
    private val diagnosticStore: DiagnosticLogStore,
    private val memoryScopeId: String,
    private val memoryConversationId: String,
    private val indexRebuildCoordinator: ChatMemoryIndexRebuildCoordinator,
    private val setStatus: (String) -> Unit,
    private val setMemoryStatusNotice: (String) -> Unit,
    private val onRequestMessages: (List<PromptMessage>) -> Unit = {},
    private val onTurnRouted: (TurnRouteDecision) -> Unit = {},
) {
    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount", "TooGenericExceptionCaught")
    suspend fun stream(
        client: OpenAiCompatibleChatClient,
        messages: List<PromptMessage>,
        observer: ChatStreamObserver,
        maxTokens: Int,
        memoryQuery: String? = null,
        character: CharacterCard? = null,
        worldbookEntries: List<WorldBookEntry> = emptyList(),
        worldbookBudget: Int = 0,
        worldbookEntriesPreFiltered: Boolean = false,
        userDisplayName: String = "你",
        attachments: List<ChatMediaAttachment> = emptyList(),
        attachmentCaption: String? = null,
        ingestAttachments: Boolean = true,
        canIngest: () -> Boolean = { true },
    ): Call {
        val initialScopeGeneration = ChatMultimodalMemoryCoordinator.currentGeneration(memoryScopeId)
        val generationSwitches = context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        val streamEnabled = generationSwitches.getBoolean("chat_stream_enabled", true)
        val thinkingEnabled = generationSwitches.getBoolean("chat_thinking_enabled", false)
        val temperature =
            runCatching { generationSwitches.getFloat(CHAT_TEMPERATURE_KEY, DEFAULT_CHAT_TEMPERATURE) }
                .getOrDefault(DEFAULT_CHAT_TEMPERATURE)
                .toDouble()
                .coerceIn(MIN_CHAT_TEMPERATURE, MAX_CHAT_TEMPERATURE)
        val embeddingSettings = context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        val modelAssets =
            EmbeddingGemma2ModelAssetManager(
                modelDirectory = File(context.filesDir, "models"),
                preferQualcommSm8650Model =
                    embeddingSettings.getBoolean(
                        "embedding_qualcomm_sm8650_model",
                        false,
                    ),
                allowCustomModel = embeddingSettings.getBoolean("embedding_allow_custom_model", false),
            )
        val installedModelResult =
            runCatching {
                withContext(Dispatchers.IO) { modelAssets.verifyInstalled() }
            }
        val installedModel = installedModelResult.getOrNull()
        val configuredDimensions =
            context.getSharedPreferences(
                "mistbell-v3-settings",
                Context.MODE_PRIVATE,
            ).getInt("embedding_output_dimensions", 768)
        if (installedModel == null ||
            configuredDimensions !in CHAT_EMBEDDING_DIMENSION_OPTIONS ||
            configuredDimensions > EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS
        ) {
            if (installedModel == null) {
                diagnosticStore.warn(
                    "chat.embedding.unavailable",
                    if (installedModelResult.isFailure) "reason=model_asset_verification_failed" else "reason=model_not_installed",
                )
            } else {
                diagnosticStore.warn(
                    "chat.embedding.unavailable",
                    "reason=unsupported_dimension; dimensions=$configuredDimensions; native_max_dimensions=768",
                )
            }
            setStatus(
                if (installedModel == null) {
                    "本地模型未安装或校验失败，继续普通聊天；向量记忆暂不可用。"
                } else {
                    "当前 EmbeddingGemma 2 原生最高支持 768 维；所选 $configuredDimensions 维暂不可用于本地记忆，继续普通聊天。"
                },
            )
            return client.stream(
                messages,
                observer,
                ChatGenerationOptions(
                    temperature = temperature,
                    maxTokens = maxTokens,
                    stream = streamEnabled,
                    thinkingEnabled = thinkingEnabled,
                ),
            )
        } else {
            // The process holder owns native engine lifetime across UI/background transitions.
            val needsPortraitVision = character?.expressionPortraitFileNames?.isNotEmpty() == true
            val requestedModalities =
                ChatMultimodalMemoryCoordinator
                    .requiredModalities(attachments)
                    .merge(if (needsPortraitVision) EmbeddingModalityConfig.VISION else EmbeddingModalityConfig.TEXT_ONLY)
            val engine =
                EmbeddingEngineProcessHolder.acquire(
                    context = context.applicationContext,
                    modelFile = installedModel.file,
                    npuModelCompatible = installedModel.isQualcommSm8650Optimized,
                    diagnostics = diagnosticStore,
                    modalities = requestedModalities,
                )
            val backendStatus = withContext(Dispatchers.IO) { engine.currentStatus() }
            diagnosticStore.info(
                "chat.embedding.backend_initialized",
                "phase=${backendStatus.phase}; backend=${backendStatus.backend}; evidence=${backendStatus.backendEvidence}",
            )
            val adapter =
                EmbeddingGemma2RuntimeAdapter(
                    engine = engine,
                    outputDimensions = configuredDimensions,
                )
            val memoryRuntime = EmbeddingGemma2MemoryRuntime(adapter, installedModel.sha256)
            val memoryTextStore =
                AtomicMemoryTextStore(
                    context,
                    MemoryScopeFileNames.forScope(
                        AtomicMemoryTextStore.DEFAULT_FILE_NAME,
                        memoryScopeId,
                    ),
                )
            val vectorFileName =
                MemoryScopeFileNames.forScope(
                    AtomicVectorSnapshotStore.DEFAULT_FILE_NAME,
                    memoryScopeId,
                )
            val vectorSnapshotStore = AtomicVectorSnapshotStore(context, vectorFileName)
            val vectorFile = File(context.filesDir, vectorFileName)
            val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)
            val scopedOverrideStore =
                AtomicMemoryOverrideStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(
                        AtomicMemoryOverrideStore.DEFAULT_FILE_NAME,
                        memoryScopeId,
                    ),
                )
            val scopedTemporalFactStore =
                AtomicTemporalFactStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(
                        AtomicTemporalFactStore.DEFAULT_FILE_NAME,
                        memoryScopeId,
                    ),
                )
            // Migrate only legacy facts whose recorded conversation ID matches
            // this active session. Never import the old global vector snapshot,
            // because it may contain mixed sessions/roles.
            withContext(Dispatchers.IO) {
                if (scopedTemporalFactStore.load() == TemporalFactLoadResult.Missing) {
                    when (val legacyFacts = AtomicTemporalFactStore(context.applicationContext).load()) {
                        is TemporalFactLoadResult.Loaded -> {
                            val matchingFacts =
                                legacyFacts.facts
                                    .filter { it.conversationId == memoryConversationId }
                                    .map { it.copy(conversationId = memoryScopeId) }
                            if (matchingFacts.isNotEmpty()) {
                                scopedTemporalFactStore.save(matchingFacts)
                                if (memoryTextStore.load() == MemoryTextLoadResult.Missing) {
                                    val currentTexts =
                                        matchingFacts
                                            .filter { it.isCurrent }
                                            .map { fact ->
                                                MemoryTextRecord(
                                                    id = TemporalFactExtractionPipeline.FACT_TEXT_ID_PREFIX + fact.id,
                                                    text = "${fact.subject} ${fact.predicate}: ${fact.value}",
                                                )
                                            }
                                    if (currentTexts.isNotEmpty()) memoryTextStore.save(currentTexts)
                                }
                                diagnosticStore.info(
                                    "memory.scope.legacy_migration_succeeded",
                                    "facts=${matchingFacts.size}; " +
                                        "currentFacts=${matchingFacts.count { it.isCurrent }}; " +
                                        "scope=${memoryScopeId.take(8)}",
                                )
                            }
                        }
                        is TemporalFactLoadResult.Corrupt -> {
                            diagnosticStore.warn(
                                "memory.scope.legacy_migration_skipped",
                                "reason=legacy_fact_store_corrupt",
                            )
                        }
                        TemporalFactLoadResult.Missing -> Unit
                    }
                }
            }
            var indexMaintenanceMessage = ""
            var effectiveTextUnavailable = false
            when (
                val syncResult =
                    withContext(Dispatchers.IO) {
                        TemporalFactTextSynchronizer(
                            factStore = scopedTemporalFactStore,
                            memoryTextStore = memoryTextStore,
                            overrideStore = scopedOverrideStore,
                        ).synchronize()
                    }
            ) {
                TemporalFactTextSyncResult.NoFacts -> Unit
                is TemporalFactTextSyncResult.Synchronized -> {
                    if (syncResult.changed) {
                        diagnosticStore.info(
                            "memory.facts.text_projection_synced",
                            "current_facts=${syncResult.currentFacts}",
                        )
                    }
                }
                is TemporalFactTextSyncResult.Skipped -> {
                    diagnosticStore.warn(
                        "memory.facts.text_projection_skipped",
                        "reason=safe_sync_failure",
                    )
                    effectiveTextUnavailable = true
                    indexMaintenanceMessage = "事实记忆同步暂不可用；本轮不注入旧记忆，原始文件保留。"
                }
            }
            if (effectiveTextUnavailable) {
                setMemoryStatusNotice(indexMaintenanceMessage)
                return client.stream(
                    messages,
                    observer,
                    ChatGenerationOptions(
                        temperature = temperature,
                        maxTokens = maxTokens,
                        stream = streamEnabled,
                        thinkingEnabled = thinkingEnabled,
                    ),
                )
            }

            // One-time self-healing migration: diagnose any oversized (> 520 char) records by type
            // and losslessly re-chunk legacy oversized `scene:` entries into 512-token NPU slices.
            withContext(Dispatchers.IO) {
                runCatching {
                    val loadedTexts = memoryTextStore.load()
                    if (loadedTexts is MemoryTextLoadResult.Loaded) {
                        val oversizedSummary = MacroSceneChunker.describeOversizedRecords(loadedTexts.records)
                        if (oversizedSummary != null) {
                            diagnosticStore.warn(
                                "memory.records.oversized_detected",
                                "$oversizedSummary; scope=${memoryScopeId.take(8)}",
                            )
                            val migrated = MacroSceneChunker.rechunkOversizedSceneRecords(loadedTexts.records)
                            if (migrated != loadedTexts.records) {
                                val updated =
                                    memoryTextStore.update { current ->
                                        MacroSceneChunker.rechunkOversizedSceneRecords(current)
                                    }
                                val remaining = MacroSceneChunker.describeOversizedRecords(updated) ?: "none"
                                diagnosticStore.info(
                                    "memory.scene.legacy_rechunked",
                                    "before=${loadedTexts.records.size}; after=${updated.size}; " +
                                        "remainingOversized=$remaining; scope=${memoryScopeId.take(8)}",
                                )
                            }
                        }
                    }
                }
            }

            when (
                val existingSnapshot =
                    withContext(Dispatchers.IO) {
                        vectorSnapshotStore.load(memoryRuntime.modelId, memoryRuntime.dimensions)
                    }
            ) {
                is VectorSnapshotLoadResult.Loaded -> {
                    when (val sourceTexts = withContext(Dispatchers.IO) { memoryTextStore.load() }) {
                        MemoryTextLoadResult.Missing -> Unit
                        is MemoryTextLoadResult.Corrupt -> {
                            diagnosticStore.warn(
                                "memory.index.refresh_skipped",
                                "reason=source_text_store_corrupt",
                            )
                            indexMaintenanceMessage = "记忆文本存储校验失败，保留现有向量索引，未自动覆盖。"
                        }
                        is MemoryTextLoadResult.Loaded -> {
                            val existingDelta =
                                withContext(Dispatchers.IO) {
                                    IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                                }
                            if (!isBasePlusDeltaCurrent(sourceTexts.records, existingSnapshot.snapshot, existingDelta)) {
                                indexRebuildCoordinator.schedule(
                                    sourceTexts.records,
                                    memoryRuntime,
                                    memoryTextStore,
                                    vectorSnapshotStore,
                                    reason = "source_text_changed",
                                )
                                indexMaintenanceMessage = "索引在后台刷新；本轮不会等待重建，变更记忆可能要到后续轮次生效。"
                            }
                        }
                    }
                }
                is VectorSnapshotLoadResult.Corrupt -> {
                    diagnosticStore.warn(
                        "memory.index.rebuild_skipped",
                        "reason=corrupt_snapshot_preserved",
                    )
                    indexMaintenanceMessage = "现有向量快照损坏，已保留原文件，未自动覆盖。"
                }
                VectorSnapshotLoadResult.Missing,
                is VectorSnapshotLoadResult.Incompatible,
                -> {
                    when (val sourceTexts = withContext(Dispatchers.IO) { memoryTextStore.load() }) {
                        MemoryTextLoadResult.Missing -> Unit
                        is MemoryTextLoadResult.Corrupt -> {
                            diagnosticStore.warn(
                                "memory.index.rebuild_skipped",
                                "reason=source_text_store_corrupt",
                            )
                            indexMaintenanceMessage = "记忆文本存储校验失败，未覆盖原数据。"
                        }
                        is MemoryTextLoadResult.Loaded -> {
                            if (sourceTexts.records.isNotEmpty()) {
                                indexRebuildCoordinator.schedule(
                                    sourceTexts.records,
                                    memoryRuntime,
                                    memoryTextStore,
                                    vectorSnapshotStore,
                                    reason = "snapshot_missing_or_incompatible",
                                )
                                indexMaintenanceMessage = "索引将在后台重建；本轮不会等待重建，记忆注入可能为空。"
                            }
                        }
                    }
                }
            }

            val activeEffectiveMemories =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val facts =
                            (scopedTemporalFactStore.load() as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
                                .filter { it.conversationId == memoryScopeId }
                        val overrides =
                            (scopedOverrideStore.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
                                .filter { it.scopeId == memoryScopeId }
                        EffectiveMemoryResolver.resolve(facts, overrides).filter(EffectiveMemory::isCurrent)
                    }.getOrDefault(emptyList())
                }
            val activeEntityNames = collectActiveEntityNames(character, activeEffectiveMemories)
            val recentTurnSnippets = extractRecentTurnSnippets(messages)
            val useStructuredPrompt =
                embeddingSettings.getBoolean(VectorMemoryPromptComposer.PREF_STRUCTURED_MEMORY_PROMPT, false)

            val memoryContext =
                VectorMemoryContextService(
                    snapshots =
                        PersistedVectorSnapshotProvider(
                            store = vectorSnapshotStore,
                            expectedModelId = { memoryRuntime.modelId },
                            expectedDimensions = { memoryRuntime.dimensions },
                        ),
                    embeddings = memoryRuntime,
                    textProvider = memoryTextStore,
                    deltaProvider =
                        VectorDeltaProvider {
                            IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                        },
                    onDiagnostic = { event, detail ->
                        runCatching { diagnosticStore.info(event, detail) }
                    },
                )
            val worldbookCacheNamespace = "${memoryRuntime.modelId}|dims=${memoryRuntime.dimensions}"
            val worldbookDiskCacheDir = WorldbookVectorDiskCache.defaultDirectory(context.applicationContext)
            val isCaptionlessMediaTurn = attachments.isNotEmpty() && attachmentCaption.isNullOrBlank()
            val effectiveTextQuery =
                if (attachments.isNotEmpty()) {
                    attachmentCaption?.trim()?.takeIf(String::isNotEmpty)
                } else {
                    memoryQuery?.trim()?.takeIf(String::isNotEmpty)
                }
            val turnRoute =
                effectiveTextQuery?.let { query ->
                    try {
                        TurnClassificationRouter.classifyWithAdapter(
                            userMessage = query,
                            adapter = adapter,
                            activeEntityNames = activeEntityNames,
                            cacheNamespace = worldbookCacheNamespace,
                            onDiagnostic = { event, detail ->
                                runCatching { diagnosticStore.info(event, detail) }
                            },
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        runCatching {
                            diagnosticStore.warn(
                                "turn.classification.failed",
                                "${error::class.java.simpleName}: ${error.message.orEmpty().take(MAX_ERROR_DIAGNOSTIC_CHARS)}",
                            )
                        }
                        null
                    }
                }
            // Note: onTurnRouted is posted AFTER MemoryAwareChatRequest.stream() finishes embedding.
            val augmentedMessages =
                if (effectiveTextQuery == null) {
                    messages
                } else {
                    try {
                        augmentRequestMessages(
                            adapter = adapter,
                            messages = messages,
                            userText = effectiveTextQuery,
                            character = character,
                            worldbookEntries = worldbookEntries,
                            worldbookBudget = worldbookBudget,
                            worldbookEntriesPreFiltered = worldbookEntriesPreFiltered,
                            userDisplayName = userDisplayName,
                            worldbookCacheNamespace = worldbookCacheNamespace,
                            worldbookDiskCacheDir = worldbookDiskCacheDir,
                            turnRoute = turnRoute,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        runCatching {
                            diagnosticStore.warn(
                                "chat.augment.failed",
                                "${error::class.java.simpleName}: ${error.message.orEmpty().take(MAX_ERROR_DIAGNOSTIC_CHARS)}",
                            )
                        }
                        messages
                    }
                }
            setStatus(
                "本地记忆检索已接入；后端=${backendStatus.backend}（配置=${backendStatus.acceleratorName}），" +
                    "证据=${backendStatus.backendEvidence}。配置状态不等于芯片级 NPU 实测。" +
                    if (indexMaintenanceMessage.isBlank()) "" else " $indexMaintenanceMessage",
            )
            val mediaStore =
                if (attachments.isNotEmpty()) {
                    ChatMediaStore(ChatMediaStore.directoryOf(context.applicationContext.filesDir))
                } else {
                    null
                }
            val multimodalQueryVector =
                if (mediaStore != null) {
                    withContext(Dispatchers.IO) {
                        ChatMultimodalMemoryCoordinator.computeTurnQueryVector(
                            attachments = attachments,
                            userCaption = effectiveTextQuery,
                            mediaStore = mediaStore,
                            adapter = adapter,
                            onDiagnostic = { event, detail ->
                                runCatching { diagnosticStore.info(event, detail) }
                            },
                        )
                    }
                } else {
                    null
                }
            val call =
                MemoryAwareChatRequest(
                    chatClient = client,
                    memoryContext = memoryContext,
                    diagnosticStore = diagnosticStore,
                    onMemoryStatus = { notice ->
                        embeddingSettings.edit()
                            .putString("memory_last_status_$memoryScopeId", notice)
                            .putLong("memory_last_status_at_$memoryScopeId", System.currentTimeMillis())
                            .apply()
                        mainHandler.post {
                            setMemoryStatusNotice(notice)
                            setStatus(notice)
                        }
                    },
                    onRequestMessages = onRequestMessages,
                ).stream(
                    messages = augmentedMessages,
                    observer = observer,
                    options =
                        ChatGenerationOptions(
                            temperature = temperature,
                            maxTokens = maxTokens,
                            stream = streamEnabled,
                            thinkingEnabled = thinkingEnabled,
                        ),
                    memoryQuery = if (isCaptionlessMediaTurn) "" else effectiveTextQuery,
                    recentTurnSnippets = recentTurnSnippets,
                    activeMemories = activeEffectiveMemories,
                    activeEntityNames = activeEntityNames,
                    useStructuredPrompt = useStructuredPrompt,
                    turnRoute = turnRoute,
                    multimodalQueryVector = multimodalQueryVector,
                    suppressTextFallback = isCaptionlessMediaTurn,
                )
            if (turnRoute != null) {
                mainHandler.post { onTurnRouted(turnRoute) }
            }
            val canRunIngest = ingestAttachments && canIngest()
            if (canRunIngest && mediaStore != null && attachments.isNotEmpty()) {
                val appContext = context.applicationContext
                val ingestModalities = ChatMultimodalMemoryCoordinator.requiredModalities(attachments)
                ChatMultimodalMemoryCoordinator.launchIngest(
                    scopeId = memoryScopeId,
                    expectedGeneration = initialScopeGeneration,
                ) { isStale ->
                    runCatching {
                        ChatMultimodalMemoryCoordinator.ingestAttachments(
                            attachments = attachments,
                            userCaption = effectiveTextQuery,
                            mediaStore = mediaStore,
                            acquireAdapter = {
                                val liveEngine =
                                    EmbeddingEngineProcessHolder.acquire(
                                        context = appContext,
                                        modelFile = installedModel.file,
                                        npuModelCompatible = installedModel.isQualcommSm8650Optimized,
                                        diagnostics = diagnosticStore,
                                        modalities = ingestModalities,
                                    )
                                EmbeddingGemma2RuntimeAdapter(
                                    engine = liveEngine,
                                    outputDimensions = configuredDimensions,
                                )
                            },
                            snapshotModelId = memoryRuntime.modelId,
                            memoryTextStore = memoryTextStore,
                            vectorSnapshotStore = vectorSnapshotStore,
                            vectorFile = vectorFile,
                            deltaFile = deltaFile,
                            scopeId = memoryScopeId,
                            isStale = isStale,
                            onDiagnostic = { event, detail ->
                                runCatching { diagnosticStore.info(event, detail) }
                            },
                        )
                    }.onFailure { error ->
                        runCatching {
                            diagnosticStore.warn(
                                "memory.multimodal.ingest_failed",
                                "${error::class.java.simpleName}: ${error.message.orEmpty().take(MAX_INGEST_ERROR_CHARS)}",
                            )
                        }
                    }
                }
            }
            return call
        }
    }

    private fun isBasePlusDeltaCurrent(
        records: List<MemoryTextRecord>,
        base: VectorSnapshot,
        delta: VectorDeltaSegment?,
    ): Boolean {
        val shadowed = delta?.shadowedBaseIds().orEmpty()
        val indexedHashes = HashMap<String, String>(base.records.size + (delta?.upserts?.size ?: 0))
        val col = base.columnarIndex
        if (col != null) {
            for (i in 0 until col.count) {
                val id = col.idAt(i)
                if (id !in shadowed) indexedHashes[id] = col.sourceTextSha256At(i)
            }
        } else {
            for (record in base.records) {
                if (record.id !in shadowed) indexedHashes[record.id] = record.sourceTextSha256
            }
        }
        delta?.upserts?.forEach { upsert -> indexedHashes[upsert.id] = upsert.sourceTextSha256 }
        return indexedHashes.size == records.size &&
            records.all { record -> indexedHashes[record.id] == record.sourceTextSha256 }
    }

    private fun collectActiveEntityNames(
        character: CharacterCard?,
        activeMemories: List<EffectiveMemory>,
    ): Set<String> =
        buildSet {
            character?.name?.trim()?.takeIf { it.length >= MIN_ENTITY_CHARS }?.let(::add)
            activeMemories
                .asSequence()
                .map { it.subject.trim() }
                .filter { it.length >= MIN_ENTITY_CHARS && it.lowercase(Locale.ROOT) !in GENERIC_ENTITY_NAMES }
                .distinct()
                .take(MAX_ENTITY_HINTS)
                .forEach(::add)
        }

    private fun extractRecentTurnSnippets(messages: List<PromptMessage>): List<String> {
        val lastUserIndex = messages.indexOfLast { it.role == PromptRole.USER }
        val prior = if (lastUserIndex > 0) messages.subList(0, lastUserIndex) else emptyList()
        return prior
            .filter { !it.synthetic && (it.role == PromptRole.USER || it.role == PromptRole.ASSISTANT) }
            .takeLast(2)
            .map { it.content }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    private suspend fun augmentRequestMessages(
        adapter: EmbeddingGemma2RuntimeAdapter,
        messages: List<PromptMessage>,
        userText: String?,
        character: CharacterCard?,
        worldbookEntries: List<WorldBookEntry>,
        worldbookBudget: Int,
        worldbookEntriesPreFiltered: Boolean = false,
        userDisplayName: String = "你",
        worldbookCacheNamespace: String,
        worldbookDiskCacheDir: File,
        turnRoute: TurnRouteDecision? = null,
    ): List<PromptMessage> {
        val text = userText?.trim().orEmpty()
        val lastUserIndex = messages.indexOfLast { it.role == PromptRole.USER }
        if (text.isEmpty() || lastUserIndex < 0) return messages
        val charName = character?.name
        val sections = mutableListOf<String>()
        if (character != null) {
            val previousReply = messages.lastOrNull { !it.synthetic && it.role == PromptRole.ASSISTANT }?.content
            CharacterRedlineOocGuard.evaluate(
                card = character,
                latestUserMessage = text,
                previousAssistantReply = previousReply,
                embed = { texts, task, titles ->
                    adapter.embedByTask(texts, task, titles).vectors
                },
            )?.let { rawReminder ->
                sections += MacroEngine.resolve(rawReminder, charName, userDisplayName)
            }
        }
        if (worldbookEntries.isNotEmpty() && worldbookBudget > 0 && turnRoute?.suppressMemoryRetrieval != true) {
            val queryVector =
                adapter
                    .embedByTask(listOf(text), EmbeddingTaskType.RETRIEVAL_QUERY)
                    .vectors
                    .firstOrNull()
            if (queryVector != null) {
                val candidates =
                    if (worldbookEntriesPreFiltered) {
                        worldbookEntries.filter { it.content.isNotBlank() }
                    } else {
                        val activatedContents = messages.map { it.content }
                        worldbookEntries.filter { entry ->
                            entry.content.isNotBlank() && activatedContents.none { it.contains(entry.content) }
                        }
                    }
                val selected =
                    WorldbookSemanticSoftGate.selectWithTitles(
                        candidates = candidates,
                        queryVector = queryVector,
                        embedDocuments = { documents, titles ->
                            embedDocumentsBatched(adapter, documents, titles)
                        },
                        remainingBudget = worldbookBudget,
                        cacheNamespace = worldbookCacheNamespace,
                        diskCacheDir = worldbookDiskCacheDir,
                        embedBatchSize = adapter.model.maxBatchSize,
                        entryScoreBoost = { entry -> TurnClassificationRouter.worldbookScoreBoost(entry, turnRoute) },
                        onDiagnostic = { event, detail ->
                            runCatching { diagnosticStore.info(event, detail) }
                        },
                    )
                if (selected.isNotEmpty()) {
                    sections +=
                        "[补充世界书设定]\n" +
                        selected.joinToString("\n") { entry ->
                            MacroEngine.resolve(entry.content, charName, userDisplayName)
                        }
                }
            }
        }
        val suffix = sections.joinToString("\n\n")
        return if (sections.isEmpty()) {
            messages
        } else {
            val postHistoryMarker = "\n\n${PromptAssembler.POST_HISTORY_HEADER}\n"
            messages.mapIndexed { index, message ->
                if (index == lastUserIndex) {
                    val markerIndex = message.content.indexOf(postHistoryMarker)
                    val updated =
                        if (markerIndex >= 0) {
                            message.content.substring(0, markerIndex).trimEnd() +
                                "\n\n" + suffix +
                                message.content.substring(markerIndex)
                        } else {
                            message.content.trimEnd() + "\n\n" + suffix
                        }
                    message.copy(content = updated)
                } else {
                    message
                }
            }
        }
    }

    private suspend fun embedDocumentsBatched(
        adapter: EmbeddingGemma2RuntimeAdapter,
        documents: List<String>,
        titles: List<String?>,
    ): List<List<Float>> {
        if (documents.isEmpty()) return emptyList()
        val batchSize = adapter.model.maxBatchSize.coerceAtLeast(1)
        val result = ArrayList<List<Float>>(documents.size)
        var offset = 0
        while (offset < documents.size) {
            val end = minOf(offset + batchSize, documents.size)
            result +=
                adapter
                    .embedByTask(
                        texts = documents.subList(offset, end),
                        task = EmbeddingTaskType.RETRIEVAL_DOCUMENT,
                        titles = titles.subList(offset, end),
                    ).vectors
            offset = end
        }
        return result
    }
}

private const val CHAT_TEMPERATURE_KEY = "chat_temperature"
private const val DEFAULT_CHAT_TEMPERATURE = 0.7f
private const val MIN_CHAT_TEMPERATURE = 0.0
private const val MAX_CHAT_TEMPERATURE = 2.0
private const val MIN_ENTITY_CHARS = 2
private const val MAX_ENTITY_HINTS = 64
private const val MAX_ERROR_DIAGNOSTIC_CHARS = 160
private const val MAX_INGEST_ERROR_CHARS = 120
private val GENERIC_ENTITY_NAMES =
    setOf("user", "assistant", "player", "character", "narrator", "system", "用户", "玩家", "助手", "角色", "主角")
