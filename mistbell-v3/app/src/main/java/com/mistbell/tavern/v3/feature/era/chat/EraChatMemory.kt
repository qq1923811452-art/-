@file:Suppress(
    "LongMethod",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.chat

import android.content.Context
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuildResult
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuilder
import com.mistbell.tavern.v3.core.memory.MemoryQueryEnhancer
import com.mistbell.tavern.v3.core.memory.MemoryQueryIntent
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.QueryEmbeddingProvider
import com.mistbell.tavern.v3.core.memory.RetrievedMemory
import com.mistbell.tavern.v3.core.memory.VectorDeltaProvider
import com.mistbell.tavern.v3.core.memory.VectorDeltaSegment
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult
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
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2MemoryRuntime
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2ModelAssetManager
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.era.memory.EraAuthoritativeFact
import com.mistbell.tavern.v3.feature.era.memory.EraAuthoritativeMemory
import com.mistbell.tavern.v3.feature.era.memory.EraConsolidatedEpisode
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionQueueWorker
import com.mistbell.tavern.v3.feature.memory.TemporalFactTextSynchronizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class EraMemoryRetrievalResult(
    val memories: List<RetrievedMemory>,
    val effectiveFacts: List<String> = emptyList(),
    val statusNotice: String,
)

/**
 * Era 独立分支记忆层：
 * - 按 `EraMemoryScope.branchMemoryScopeId` 独立分区落盘，绝不与原版聊天记忆混存；
 * - 接收 `EraMemoryConsolidator` 按“字数 + 场景切点”双门控归并后的高密度情景块，杜绝单轮短句碎片；
 * - 归并落盘后在后台自动走 Base + Delta 增量向量索引构建，就绪后走向量 + 关键词 RRF + MMR 检索（问句自动走 QA 前缀）；
 * - 检索结果统一过 `EraAuthoritativeMemory` 权威事实否决层，压制过期地点/状态幻觉。
 */
internal class EraChatMemory(
    context: Context,
    private val scopeId: String,
) {
    private val appContext = context.applicationContext
    private val settings = appContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val diagnosticStore = DiagnosticLogStore(appContext.filesDir)

    private val textStore =
        AtomicMemoryTextStore(
            appContext,
            MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, scopeId),
        )
    private val factStore =
        AtomicTemporalFactStore(
            appContext,
            MemoryScopeFileNames.forScope(AtomicTemporalFactStore.DEFAULT_FILE_NAME, scopeId),
        )
    private val overrideStore =
        AtomicMemoryOverrideStore(
            appContext,
            MemoryScopeFileNames.forScope(AtomicMemoryOverrideStore.DEFAULT_FILE_NAME, scopeId),
        )
    private val vectorFileName =
        MemoryScopeFileNames.forScope(AtomicVectorSnapshotStore.DEFAULT_FILE_NAME, scopeId)
    private val vectorStore = AtomicVectorSnapshotStore(appContext, vectorFileName)
    private val vectorFile = File(appContext.filesDir, vectorFileName)
    private val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)

    private val indexSupervisor = SupervisorJob()
    private val indexScope = CoroutineScope(indexSupervisor + Dispatchers.IO)
    private val indexMutex = Mutex()
    private val scheduleLock = Any()
    private val resyncRequested = AtomicBoolean(false)
    private val lastSyncReason = AtomicReference("unspecified")

    @Volatile
    private var activeIndexJob: Job? = null

    @Volatile
    private var closed = false

    fun currentEffectiveFacts(): List<EffectiveMemory> {
        val loadedFacts =
            (factStore.load() as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
        if (loadedFacts.isEmpty()) return emptyList()
        val loadedOverrides =
            (overrideStore.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
        return EffectiveMemoryResolver.resolve(loadedFacts, loadedOverrides)
            .filter(EffectiveMemory::isCurrent)
    }

    suspend fun retrieve(
        query: String,
        authoritativeFacts: List<EraAuthoritativeFact>,
        maxCharacters: Int = DEFAULT_RETRIEVAL_MAX_CHARS,
    ): EraMemoryRetrievalResult =
        withContext(Dispatchers.IO) {
            runCatching {
                TemporalFactTextSynchronizer(
                    factStore = factStore,
                    memoryTextStore = textStore,
                    overrideStore = overrideStore,
                ).synchronize()
            }
            val authoritative = EraAuthoritativeMemory { authoritativeFacts }
            val vetoKeys = authoritative.currentFacts().map { it.logicalKey }.toSet()
            val activeFacts =
                currentEffectiveFacts()
                    .filterNot { fact ->
                        com.mistbell.tavern.v3.core.memory.MemoryLogicalKey.of(
                            fact.subject,
                            fact.predicate,
                        ) in vetoKeys
                    }
                    .map { it.displayText }
                    .distinct()

            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty() || maxCharacters <= 0) {
                val factNote = if (activeFacts.isNotEmpty()) "事实 ${activeFacts.size} 条" else ""
                return@withContext EraMemoryRetrievalResult(
                    memories = emptyList(),
                    effectiveFacts = activeFacts,
                    statusNotice = factNote,
                )
            }
            val runtime = tryResolveLocalEmbeddingRuntime()
            if (runtime != null) {
                maybeScheduleBackgroundSync(runtime)
            }
            val service = buildContextService(maxCharacters, runtime)
            val isQuestionQuery =
                MemoryQueryEnhancer.detectQueryIntent(cleanQuery) == MemoryQueryIntent.QUESTION
            val rawResult =
                try {
                    service.retrieveForQuery(
                        query = cleanQuery,
                        activeEntityNames = emptySet(),
                        excludedRecordIds = emptySet(),
                        salienceBoostOverride = null,
                        isQuestionQuery = isQuestionQuery,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    VectorMemoryContextResult.Unavailable(
                        VectorMemoryContextResult.Reason.UNEXPECTED_FAILURE,
                    )
                }
            val filteredMemories =
                when (rawResult) {
                    is VectorMemoryContextResult.Ready -> authoritative.filterConflicting(rawResult.memories)
                    else -> emptyList()
                }
            val noticeParts =
                buildList {
                    if (activeFacts.isNotEmpty()) add("事实 ${activeFacts.size} 条")
                    if (filteredMemories.isNotEmpty()) add("记忆命中 ${filteredMemories.size} 条")
                }
            EraMemoryRetrievalResult(
                memories = filteredMemories,
                effectiveFacts = activeFacts,
                statusNotice = noticeParts.joinToString(" · "),
            )
        }

    /** 将双门控归并完成的高密度情景记忆块持久化到当前分支独立文本库，并异步刷新 Base + Delta 向量索引。 */
    suspend fun saveConsolidatedEpisodes(episodes: List<EraConsolidatedEpisode>) {
        if (episodes.isEmpty()) return
        val newRecords =
            episodes.mapNotNull { ep ->
                val text = ep.summaryText.trim()
                if (text.isEmpty()) null else MemoryTextRecord(id = ep.id, text = text)
            }
        if (newRecords.isEmpty()) return
        val newIds = newRecords.map { it.id }.toSet()
        val persisted =
            withContext(Dispatchers.IO) {
                runCatching {
                    textStore.update { existing ->
                        val filtered = existing.filterNot { it.id in newIds }
                        val nonScene = filtered.filterNot { it.id.startsWith(ERA_SCENE_ID_PREFIX) }
                        val scenes =
                            (filtered.filter { it.id.startsWith(ERA_SCENE_ID_PREFIX) } + newRecords)
                                .sortedBy(MemoryTextRecord::id)
                                .takeLast(MAX_CONSOLIDATED_RECORDS)
                        nonScene + scenes
                    }
                }.isSuccess
            }
        if (persisted) {
            MemoryExtractionQueueWorker.markVectorIndexDirty(appContext, scopeId)
            scheduleIndexSync("episodes_saved")
        }
    }

    /** Persists a final flushed episode off the caller's scope before closing this branch's index worker. */
    fun flushAndClose(episode: EraConsolidatedEpisode?) {
        closed = true
        synchronized(scheduleLock) {
            resyncRequested.set(false)
            activeIndexJob?.cancel()
            activeIndexJob = null
        }
        indexSupervisor.cancel()
        val text = episode?.summaryText?.trim().orEmpty()
        if (episode == null || text.isEmpty()) return
        val record = MemoryTextRecord(id = episode.id, text = text)
        runCatching {
            textStore.update { existing ->
                val filtered = existing.filterNot { it.id == record.id }
                val nonScene = filtered.filterNot { it.id.startsWith(ERA_SCENE_ID_PREFIX) }
                val scenes =
                    (filtered.filter { it.id.startsWith(ERA_SCENE_ID_PREFIX) } + record)
                        .sortedBy(MemoryTextRecord::id)
                        .takeLast(MAX_CONSOLIDATED_RECORDS)
                nonScene + scenes
            }
            MemoryExtractionQueueWorker.markVectorIndexDirty(appContext, scopeId)
        }
    }

    suspend fun clearBranchTexts() {
        synchronized(scheduleLock) {
            resyncRequested.set(false)
            activeIndexJob?.cancel()
            activeIndexJob = null
        }
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                runCatching { textStore.save(emptyList()) }
                runCatching { vectorStore.delete() }
                runCatching { deltaFile.delete() }
                runCatching { MemoryExtractionQueueWorker.clearVectorIndexDirty(appContext, scopeId) }
            }
        }
    }

    /** 切换分支或关闭会话时取消在途的后台索引任务，避免旧分支占用 NPU。 */
    fun close() {
        closed = true
        synchronized(scheduleLock) {
            resyncRequested.set(false)
            activeIndexJob?.cancel()
            activeIndexJob = null
        }
        indexSupervisor.cancel()
    }

    private fun scheduleIndexSync(reason: String) {
        if (closed) return
        lastSyncReason.set(reason)
        synchronized(scheduleLock) {
            if (closed) return
            resyncRequested.set(true)
            val current = activeIndexJob
            if (current != null && current.isActive) return
            activeIndexJob =
                indexScope.launch {
                    while (!closed) {
                        val shouldRun =
                            synchronized(scheduleLock) {
                                if (closed || !resyncRequested.getAndSet(false)) {
                                    activeIndexJob = null
                                    false
                                } else {
                                    true
                                }
                            }
                        if (!shouldRun) break
                        syncVectorIndexNow(lastSyncReason.get())
                    }
                }
        }
    }

    private fun maybeScheduleBackgroundSync(runtime: EmbeddingGemma2MemoryRuntime) {
        if (closed) return
        val records = (textStore.load() as? MemoryTextLoadResult.Loaded)?.records.orEmpty()
        if (records.isEmpty()) return
        val baseLoad = vectorStore.load(runtime.modelId, runtime.dimensions)
        when (baseLoad) {
            VectorSnapshotLoadResult.Missing,
            is VectorSnapshotLoadResult.Incompatible,
            -> scheduleIndexSync("retrieve_missing_or_incompatible")
            is VectorSnapshotLoadResult.Corrupt -> Unit
            is VectorSnapshotLoadResult.Loaded -> {
                val delta = IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                if (!isIndexCurrent(records, baseLoad.snapshot, delta)) {
                    scheduleIndexSync("retrieve_out_of_sync")
                }
            }
        }
    }

    private suspend fun syncVectorIndexNow(reason: String) {
        indexMutex.withLock {
            if (closed) return
            val records =
                when (val loaded = textStore.load()) {
                    MemoryTextLoadResult.Missing -> {
                        clearVectorDirtyIfUnchanged(readVectorDirtyAtMillis())
                        return
                    }
                    is MemoryTextLoadResult.Corrupt -> {
                        logWarn("era.memory.index.skipped", "reason=text_store_corrupt; scope=${scopeId.take(8)}")
                        return
                    }
                    is MemoryTextLoadResult.Loaded -> loaded.records
                }
            if (records.isEmpty()) {
                clearVectorDirtyIfUnchanged(readVectorDirtyAtMillis())
                return
            }

            val runtime = tryResolveLocalEmbeddingRuntime() ?: return
            val dirtyAtBefore = readVectorDirtyAtMillis()

            val baseLoad = vectorStore.load(runtime.modelId, runtime.dimensions)
            if (baseLoad is VectorSnapshotLoadResult.Corrupt) {
                logWarn(
                    "era.memory.index.skipped",
                    "reason=corrupt_snapshot_preserved; scope=${scopeId.take(8)}",
                )
                return
            }
            val usableBase = (baseLoad as? VectorSnapshotLoadResult.Loaded)?.snapshot
            val existingDelta =
                if (usableBase != null) {
                    IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                } else {
                    null
                }
            if (isIndexCurrent(records, usableBase, existingDelta)) {
                clearVectorDirtyIfUnchanged(dirtyAtBefore)
                return
            }
            val baseSha256 =
                if (usableBase != null) {
                    IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile)
                } else {
                    null
                }

            val rebuilder =
                MemoryIndexRebuilder(
                    runtime = runtime,
                    // Source text is already durable in textStore; guard index writes against concurrent updates.
                    saveSourceTexts = { },
                    saveSnapshot = { snapshot ->
                        textStore.commitIndexIfCurrent(records) {
                            vectorStore.save(snapshot)
                        }
                    },
                    onProgress = { progress ->
                        logInfo(
                            "era.memory.index.work",
                            "reason=$reason; scope=${scopeId.take(8)}; " +
                                "reused=${progress.reusedRecords}; embedded=${progress.embeddedRecords}; " +
                                "requests=${progress.embeddingRequests}",
                        )
                    },
                )
            val result =
                rebuilder.rebuildIncremental(
                    records = records,
                    base = usableBase,
                    existingDelta = existingDelta,
                    saveDelta = { delta ->
                        textStore.commitIndexIfCurrent(records) {
                            IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile)
                        }
                    },
                    clearDelta = {
                        runCatching { deltaFile.delete() }
                    },
                    baseSnapshotSha256 = baseSha256,
                )

            when (result) {
                is MemoryIndexRebuildResult.Success -> {
                    clearVectorDirtyIfUnchanged(dirtyAtBefore)
                    logInfo(
                        "era.memory.index.synced",
                        "reason=$reason; scope=${scopeId.take(8)}; records=${result.indexedRecords}; " +
                            "dims=${result.dimensions}; hasDelta=${deltaFile.isFile}",
                    )
                }
                is MemoryIndexRebuildResult.Failed -> {
                    logWarn(
                        "era.memory.index.failed",
                        "reason=$reason; scope=${scopeId.take(8)}; stage=${result.stage}; detail=${result.reason}",
                    )
                }
            }
        }
    }

    private fun isIndexCurrent(
        records: List<MemoryTextRecord>,
        base: VectorSnapshot?,
        delta: VectorDeltaSegment?,
    ): Boolean {
        if (base == null) return false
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

    private fun readVectorDirtyAtMillis(): Long =
        runCatching {
            settings.getLong("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_AT_PREFIX}$scopeId", 0L)
        }.getOrDefault(0L)

    private fun clearVectorDirtyIfUnchanged(dirtyAtBefore: Long) {
        runCatching {
            val currentDirtyAt =
                settings.getLong("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_AT_PREFIX}$scopeId", 0L)
            if (currentDirtyAt <= dirtyAtBefore) {
                MemoryExtractionQueueWorker.clearVectorIndexDirty(appContext, scopeId)
            }
        }
    }

    private fun buildContextService(
        maxCharacters: Int,
        runtime: EmbeddingGemma2MemoryRuntime?,
    ): VectorMemoryContextService {
        val safeBudget = maxCharacters.coerceIn(120, 4_000)
        if (runtime != null) {
            return VectorMemoryContextService(
                snapshots =
                    PersistedVectorSnapshotProvider(
                        store = vectorStore,
                        expectedModelId = { runtime.modelId },
                        expectedDimensions = { runtime.dimensions },
                    ),
                embeddings = runtime,
                textProvider = textStore,
                resultLimit = RETRIEVAL_LIMIT,
                maxCharacters = safeBudget,
                deltaProvider =
                    VectorDeltaProvider {
                        IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                    },
                onDiagnostic = { event, detail ->
                    runCatching { diagnosticStore.info(event, detail) }
                },
            )
        }
        return VectorMemoryContextService(
            snapshots =
                PersistedVectorSnapshotProvider(
                    store = vectorStore,
                    expectedModelId = { null },
                    expectedDimensions = { null },
                ),
            embeddings = QueryEmbeddingProvider { emptyList() },
            textProvider = textStore,
            resultLimit = RETRIEVAL_LIMIT,
            maxCharacters = safeBudget,
            onDiagnostic = { event, detail ->
                runCatching { diagnosticStore.info(event, detail) }
            },
        )
    }

    private suspend fun tryResolveLocalEmbeddingRuntime(): EmbeddingGemma2MemoryRuntime? {
        val dimensions = settings.getInt(KEY_EMBEDDING_DIM, DEFAULT_EMBEDDING_DIM)
        if (dimensions !in SUPPORTED_DIMS || dimensions > EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
            return null
        }
        val assets =
            EmbeddingGemma2ModelAssetManager(
                modelDirectory = File(appContext.filesDir, "models"),
                preferQualcommSm8650Model = settings.getBoolean(KEY_QUALCOMM_MODEL, false),
                allowCustomModel = settings.getBoolean(KEY_ALLOW_CUSTOM_MODEL, false),
            )
        val installed = runCatching { assets.verifyInstalled() }.getOrNull() ?: return null
        return runCatching {
            val engine =
                EmbeddingEngineProcessHolder.acquire(
                    context = appContext,
                    modelFile = installed.file,
                    npuModelCompatible = installed.isQualcommSm8650Optimized,
                    diagnostics = diagnosticStore,
                )
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = engine, outputDimensions = dimensions)
            EmbeddingGemma2MemoryRuntime(adapter, installed.sha256)
        }.getOrNull()
    }

    private fun logInfo(
        event: String,
        detail: String,
    ) {
        runCatching { diagnosticStore.info(event, detail) }
    }

    private fun logWarn(
        event: String,
        detail: String,
    ) {
        runCatching { diagnosticStore.warn(event, detail) }
    }

    private companion object {
        const val SETTINGS_PREFS = "mistbell-v3-settings"
        const val KEY_EMBEDDING_DIM = "embedding_output_dimensions"
        const val KEY_QUALCOMM_MODEL = "embedding_qualcomm_sm8650_model"
        const val KEY_ALLOW_CUSTOM_MODEL = "embedding_allow_custom_model"
        const val DEFAULT_EMBEDDING_DIM = 768
        val SUPPORTED_DIMS = setOf(128, 256, 512, 768)
        const val RETRIEVAL_LIMIT = 6
        const val DEFAULT_RETRIEVAL_MAX_CHARS = 850
        const val MAX_CONSOLIDATED_RECORDS = 240
        const val ERA_SCENE_ID_PREFIX = "era-scene:"
    }
}
