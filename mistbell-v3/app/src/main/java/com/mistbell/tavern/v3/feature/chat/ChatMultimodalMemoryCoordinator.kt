package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.VectorDeltaSegment
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCache
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCodec
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import com.mistbell.tavern.v3.core.storage.VectorSnapshotLoadResult
import com.mistbell.tavern.v3.feature.character.encodeCharacterArtForVision
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingInputPart
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.embedding.MultimodalEmbeddingItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Result of persisting chat image/audio attachments into cross-modal long-term memory. */
data class MultimodalMemoryIngestResult(
    val ingestedCount: Int,
    val skippedCount: Int,
    val compacted: Boolean,
)

/** Narrow persistence seam allowing JVM unit tests to verify commit/rollback/compaction without Android Context. */
internal interface MultimodalMemoryPersistence {
    fun updateTexts(transform: (List<MemoryTextRecord>) -> List<MemoryTextRecord>): List<MemoryTextRecord>

    fun commitIndexIfCurrent(
        expected: List<MemoryTextRecord>,
        commit: () -> Unit,
    )

    fun loadSnapshot(
        expectedModelId: String,
        expectedDimensions: Int,
    ): VectorSnapshotLoadResult

    fun saveSnapshot(snapshot: VectorSnapshot)
}

private class AtomicMultimodalMemoryPersistence(
    private val memoryTextStore: AtomicMemoryTextStore,
    private val vectorSnapshotStore: AtomicVectorSnapshotStore,
) : MultimodalMemoryPersistence {
    override fun updateTexts(transform: (List<MemoryTextRecord>) -> List<MemoryTextRecord>): List<MemoryTextRecord> =
        memoryTextStore.update(transform)

    override fun commitIndexIfCurrent(
        expected: List<MemoryTextRecord>,
        commit: () -> Unit,
    ) = memoryTextStore.commitIndexIfCurrent(expected, commit)

    override fun loadSnapshot(
        expectedModelId: String,
        expectedDimensions: Int,
    ): VectorSnapshotLoadResult = vectorSnapshotStore.load(expectedModelId, expectedDimensions)

    override fun saveSnapshot(snapshot: VectorSnapshot) = vectorSnapshotStore.save(snapshot)
}

/**
 * Bridges chat image/audio attachments with EmbeddingGemma 2's unified cross-modal vector space:
 * 1. Builds a cross-modal query vector for the current turn (image/audio -> text/media recall).
 * 2. Ingests sent images/voice notes into the conversation scope's `AtomicMemoryTextStore` +
 *    Base/Delta `VectorSnapshot` so future plain-text queries recall them via NEON SDOT in 2-4ms.
 */
@Suppress("LargeClass", "TooManyFunctions")
object ChatMultimodalMemoryCoordinator {
    private const val MEDIA_ID_PREFIX = "media:"
    private const val MAX_CAPTION_CHARS = 120
    private const val MAX_ERROR_CHARS = 120
    private const val HASH_TAG_CHARS = 8
    private const val HALF_SECOND_MS = 500L
    private const val MILLIS_PER_SECOND = 1_000L
    private const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm"
    private const val MAX_COMMIT_RETRIES = 2
    private const val MAX_REVOKED_IDS_PER_SCOPE = 2_048

    private val ingestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mediaIndexDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "mistbell-chat-media-io").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    private val mediaIndexScope = CoroutineScope(SupervisorJob() + mediaIndexDispatcher)
    private val scopeLocks = ConcurrentHashMap<String, Mutex>()
    private val scopeGenerations = ConcurrentHashMap<String, AtomicLong>()
    private val activeJobsByScope = ConcurrentHashMap<String, MutableSet<Job>>()
    private val revokedRecordIdsByScope = ConcurrentHashMap<String, MutableSet<String>>()

    /** Captures the current scope generation before suspending work starts. */
    fun currentGeneration(scopeId: String): Long =
        if (scopeId.isBlank()) 0L else scopeGenerations.computeIfAbsent(scopeId) { AtomicLong(0L) }.get()

    /** Cancels in-flight multimodal ingestion for [scopeId] and invalidates stale writes. */
    fun invalidateScope(scopeId: String) {
        if (scopeId.isBlank()) return
        scopeGenerations.computeIfAbsent(scopeId) { AtomicLong(0L) }.incrementAndGet()
        revokedRecordIdsByScope.remove(scopeId)
        activeJobsByScope.remove(scopeId)?.forEach { job -> runCatching { job.cancel() } }
    }

    /**
     * Cancels in-flight jobs for [scopeId] and waits until any currently running blocking disk write
     * exits its per-scope lock, guaranteeing deleted scope files cannot be resurrected.
     */
    suspend fun invalidateAndDrainScope(scopeId: String) {
        if (scopeId.isBlank()) return
        invalidateScope(scopeId)
        scopeLocks.computeIfAbsent(scopeId) { Mutex() }.withLock {
            // Acquisition alone drains any in-flight critical section for this scope.
        }
    }

    /** Marks deleted attachments synchronously so even 0ms races with in-flight ingest are blocked. */
    fun markRevokedAttachments(
        scopeId: String,
        attachments: Collection<ChatMediaAttachment>,
    ) {
        if (scopeId.isBlank() || attachments.isEmpty()) return
        val set = revokedRecordIdsByScope.computeIfAbsent(scopeId) { ConcurrentHashMap.newKeySet() }
        if (set.size > MAX_REVOKED_IDS_PER_SCOPE) set.clear()
        attachments.forEach { attachment -> set.add(mediaRecordId(attachment)) }
    }

    /** Runs a short detached I/O operation (e.g. cleanup/index persist) unaffected by UI disposal. */
    fun launchDetachedIo(block: suspend () -> Unit): Job =
        ingestScope.launch {
            runCatching { block() }
        }

    /**
     * Enqueues a chat-media sidecar index write/delete or orphan cleanup on a single-threaded FIFO
     * queue so rapid send -> delete/clear sequences can never reorder or delete an active file.
     */
    fun launchMediaIndexTask(block: () -> Unit): Job =
        mediaIndexScope.launch {
            runCatching { block() }
        }

    /** Runs a media-index or orphan-cleanup block on the same strict FIFO queue as [launchMediaIndexTask]. */
    suspend fun <T> withMediaIndexIo(block: () -> T): T = withContext(mediaIndexDispatcher) { block() }

    /** Serializes a scope-bound maintenance action behind any active multimodal ingest for [scopeId]. */
    fun launchSerializedForScope(
        scopeId: String,
        block: suspend () -> Unit,
    ): Job =
        ingestScope.launch {
            if (scopeId.isBlank()) {
                runCatching { block() }
            } else {
                scopeLocks.computeIfAbsent(scopeId) { Mutex() }.withLock {
                    runCatching { block() }
                }
            }
        }

    /** Serializes background ingestion per [scopeId] and binds writes to [expectedGeneration] or current generation. */
    fun launchIngest(
        scopeId: String,
        expectedGeneration: Long? = null,
        block: suspend (isStale: () -> Boolean) -> Unit,
    ): Job {
        val genCounter = scopeGenerations.computeIfAbsent(scopeId) { AtomicLong(0L) }
        val capturedGen = expectedGeneration ?: genCounter.get()
        val mutex = scopeLocks.computeIfAbsent(scopeId) { Mutex() }
        val jobSet = activeJobsByScope.computeIfAbsent(scopeId) { ConcurrentHashMap.newKeySet() }
        val job =
            ingestScope.launch {
                mutex.withLock {
                    if (genCounter.get() != capturedGen) return@withLock
                    block { genCounter.get() != capturedGen }
                }
            }
        jobSet.add(job)
        job.invokeOnCompletion { jobSet.remove(job) }
        return job
    }

    /**
     * Marks [attachments] as revoked for [scopeId], then removes any already-persisted `media:`
     * text anchors under the same per-scope lock as [launchIngest].
     */
    suspend fun revokeAndRemoveMediaMemories(
        scopeId: String,
        memoryTextStore: AtomicMemoryTextStore,
        attachments: List<ChatMediaAttachment>,
    ): Int {
        if (attachments.isEmpty()) return 0
        markRevokedAttachments(scopeId, attachments)
        return if (scopeId.isBlank()) {
            removeMediaMemories(memoryTextStore, attachments)
        } else {
            scopeLocks.computeIfAbsent(scopeId) { Mutex() }.withLock {
                removeMediaMemories(memoryTextStore, attachments)
            }
        }
    }

    /**
     * Removes `media:` text anchors when a message with attachments is deleted, and best-effort
     * erases/tombstones the matching vectors in Base/Delta so dead embeddings do not linger.
     */
    fun removeMediaMemories(
        memoryTextStore: AtomicMemoryTextStore,
        attachments: List<ChatMediaAttachment>,
        vectorFile: File? = null,
        deltaFile: File? = vectorFile?.let(IncrementalVectorIndexPolicy::deltaFileFor),
    ): Int {
        if (attachments.isEmpty()) return 0
        val idsToRemove = attachments.mapTo(HashSet(attachments.size), ::mediaRecordId)
        var removed = 0
        var updatedTexts: List<MemoryTextRecord>? = null
        runCatching {
            updatedTexts =
                memoryTextStore.update { current ->
                    val filtered = current.filterNot { it.id in idsToRemove }
                    removed = current.size - filtered.size
                    filtered
                }
        }
        val textsAfterDelete = updatedTexts
        if (removed > 0 && textsAfterDelete != null) {
            if (vectorFile != null && deltaFile != null) {
                tombstoneMediaVectorsBestEffort(
                    idsToRemove = idsToRemove,
                    expectedTexts = textsAfterDelete,
                    commitIfCurrent = memoryTextStore::commitIndexIfCurrent,
                    vectorFile = vectorFile,
                    deltaFile = deltaFile,
                )
            }
        }
        return removed
    }

    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount")
    internal fun tombstoneMediaVectorsBestEffort(
        idsToRemove: Set<String>,
        expectedTexts: List<MemoryTextRecord>,
        commitIfCurrent: (List<MemoryTextRecord>, () -> Unit) -> Unit,
        vectorFile: File,
        deltaFile: File,
    ) {
        if (idsToRemove.isEmpty()) return
        runCatching {
            val existingDelta = IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
            val baseExists = vectorFile.isFile
            if (existingDelta != null) {
                val filteredUpserts = existingDelta.upserts.filterNot { it.id in idsToRemove }
                val nextTombstones =
                    if (baseExists) {
                        existingDelta.tombstoneIds + idsToRemove
                    } else {
                        existingDelta.tombstoneIds - idsToRemove
                    }
                val unchanged =
                    filteredUpserts.size == existingDelta.upserts.size &&
                        nextTombstones == existingDelta.tombstoneIds
                if (unchanged) return@runCatching
                commitIfCurrent(expectedTexts) {
                    if (filteredUpserts.isEmpty() && nextTombstones.isEmpty()) {
                        runCatching { deltaFile.delete() }
                    } else {
                        val nextDelta =
                            existingDelta.copy(
                                upserts = filteredUpserts,
                                tombstoneIds = nextTombstones,
                            )
                        IncrementalVectorIndexPolicy.writeDeltaAtomically(nextDelta, deltaFile)
                    }
                }
                return@runCatching
            }
            if (!baseExists || vectorFile.length() > VectorSnapshotCodec.MAX_SNAPSHOT_BYTES) return@runCatching
            val base = VectorSnapshotCache.loadOrMap(vectorFile)
            val baseCol = base.columnarIndex
            val hasAnyTarget =
                if (baseCol != null) {
                    (0 until baseCol.count).any { baseCol.idAt(it) in idsToRemove }
                } else {
                    base.records.any { it.id in idsToRemove }
                }
            if (!hasAnyTarget) return@runCatching
            val baseSha = IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile)
            val tombstoneDelta =
                VectorDeltaSegment(
                    modelId = base.modelId,
                    dimensions = base.dimensions,
                    upserts = emptyList(),
                    tombstoneIds = idsToRemove,
                    baseSnapshotSha256 = baseSha,
                )
            commitIfCurrent(expectedTexts) {
                IncrementalVectorIndexPolicy.writeDeltaAtomically(tombstoneDelta, deltaFile)
            }
        }
    }

    /** Computes minimal engine modality requirement for a batch of outgoing attachments. */
    fun requiredModalities(attachments: List<ChatMediaAttachment>): EmbeddingModalityConfig {
        if (attachments.isEmpty()) return EmbeddingModalityConfig.TEXT_ONLY
        return EmbeddingModalityConfig(
            enableVision = attachments.any { it.kind == ChatMediaKind.IMAGE },
            enableAudio = attachments.any { it.kind == ChatMediaKind.AUDIO },
        )
    }

    /**
     * Produces one unified cross-modal query vector from the turn's attachments (and optional
     * user text caption) so `VectorMemoryContextService` can retrieve related past memories
     * across text, image, and audio modalities.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun computeTurnQueryVector(
        attachments: List<ChatMediaAttachment>,
        userCaption: String?,
        mediaStore: ChatMediaStore,
        adapter: EmbeddingGemma2RuntimeAdapter,
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): List<Float>? {
        val parts = buildQueryParts(attachments, userCaption, mediaStore, adapter)
        if (parts.isEmpty()) return null
        val item = MultimodalEmbeddingItem(parts)
        return try {
            val batch =
                adapter.embedMultimodal(
                    items = listOf(item),
                    textTask = EmbeddingTaskType.RETRIEVAL_QUERY,
                    highPriority = true,
                )
            val vec = batch.vectors.singleOrNull()
            if (vec != null) {
                runCatching {
                    onDiagnostic(
                        "memory.multimodal.query_embedded",
                        "parts=${parts.size}; dims=${vec.size}; hasImage=${item.containsImage}; " +
                            "hasAudio=${item.containsAudio}",
                    )
                }
            }
            vec
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            runCatching {
                onDiagnostic(
                    "memory.multimodal.query_failed",
                    "${error::class.java.simpleName}: ${error.message.orEmpty().take(MAX_ERROR_CHARS)}",
                )
            }
            null
        }
    }

    /** Convenience overload using a fixed [adapter] instance (for tests and direct callers). */
    @Suppress("LongParameterList")
    suspend fun ingestAttachments(
        attachments: List<ChatMediaAttachment>,
        userCaption: String?,
        mediaStore: ChatMediaStore,
        adapter: EmbeddingGemma2RuntimeAdapter,
        snapshotModelId: String,
        memoryTextStore: AtomicMemoryTextStore,
        vectorSnapshotStore: AtomicVectorSnapshotStore,
        vectorFile: File,
        deltaFile: File,
        nowEpochMillis: Long = System.currentTimeMillis(),
        scopeId: String = "",
        isStale: () -> Boolean = { false },
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): MultimodalMemoryIngestResult =
        ingestAttachments(
            attachments = attachments,
            userCaption = userCaption,
            mediaStore = mediaStore,
            acquireAdapter = { adapter },
            snapshotModelId = snapshotModelId,
            memoryTextStore = memoryTextStore,
            vectorSnapshotStore = vectorSnapshotStore,
            vectorFile = vectorFile,
            deltaFile = deltaFile,
            nowEpochMillis = nowEpochMillis,
            scopeId = scopeId,
            isStale = isStale,
            onDiagnostic = onDiagnostic,
        )

    /**
     * Indexes sent image/audio attachments into `memoryTextStore` + Base/Delta `VectorSnapshot`.
     * Runs AFTER current-turn retrieval so a newly uploaded photo never echoes back to itself,
     * and acquires a live engine adapter via [acquireAdapter] so modality upgrades or background
     * trims never leave ingestion holding a closed engine.
     */
    @Suppress("LongParameterList")
    suspend fun ingestAttachments(
        attachments: List<ChatMediaAttachment>,
        userCaption: String?,
        mediaStore: ChatMediaStore,
        acquireAdapter: suspend () -> EmbeddingGemma2RuntimeAdapter?,
        snapshotModelId: String,
        memoryTextStore: AtomicMemoryTextStore,
        vectorSnapshotStore: AtomicVectorSnapshotStore,
        vectorFile: File,
        deltaFile: File,
        nowEpochMillis: Long = System.currentTimeMillis(),
        scopeId: String = "",
        isStale: () -> Boolean = { false },
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): MultimodalMemoryIngestResult =
        ingestAttachmentsWithPersistence(
            attachments = attachments,
            userCaption = userCaption,
            mediaStore = mediaStore,
            acquireAdapter = acquireAdapter,
            snapshotModelId = snapshotModelId,
            persistence = AtomicMultimodalMemoryPersistence(memoryTextStore, vectorSnapshotStore),
            vectorFile = vectorFile,
            deltaFile = deltaFile,
            nowEpochMillis = nowEpochMillis,
            scopeId = scopeId,
            isStale = isStale,
            onDiagnostic = onDiagnostic,
        )

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount", "TooGenericExceptionCaught")
    internal suspend fun ingestAttachmentsWithPersistence(
        attachments: List<ChatMediaAttachment>,
        userCaption: String?,
        mediaStore: ChatMediaStore,
        acquireAdapter: suspend () -> EmbeddingGemma2RuntimeAdapter?,
        snapshotModelId: String,
        persistence: MultimodalMemoryPersistence,
        vectorFile: File,
        deltaFile: File,
        nowEpochMillis: Long = System.currentTimeMillis(),
        scopeId: String = "",
        isStale: () -> Boolean = { false },
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): MultimodalMemoryIngestResult {
        if (attachments.isEmpty() || isStale()) {
            return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        }
        val activeAttachments = attachments.filterNot { isRecordRevoked(scopeId, mediaRecordId(it)) }
        if (activeAttachments.isEmpty()) {
            return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        }
        val adapter =
            acquireAdapter() ?: return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        if (isStale()) return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)

        val dimensions = adapter.model.dimensions
        val prepared = mutableListOf<Pair<MemoryTextRecord, MultimodalEmbeddingItem>>()
        var skipped = attachments.size - activeAttachments.size
        for (attachment in activeAttachments) {
            val item = buildDocumentItem(attachment, mediaStore, adapter)
            if (item == null) {
                skipped++
                continue
            }
            val record =
                MemoryTextRecord(
                    id = mediaRecordId(attachment),
                    text = formatMediaAnchorText(attachment, userCaption, nowEpochMillis),
                )
            prepared += record to item
        }
        if (prepared.isEmpty()) return MultimodalMemoryIngestResult(0, skipped, compacted = false)

        val vectors =
            try {
                adapter.embedMultimodal(
                    items = prepared.map { it.second },
                    textTask = EmbeddingTaskType.RETRIEVAL_DOCUMENT,
                    highPriority = false,
                ).vectors
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                runCatching {
                    onDiagnostic(
                        "memory.multimodal.ingest_embed_failed",
                        "${error::class.java.simpleName}: ${error.message.orEmpty().take(MAX_ERROR_CHARS)}",
                    )
                }
                return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
            }
        if (vectors.size != prepared.size || isStale()) {
            return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        }

        val safeTimestamp = nowEpochMillis.coerceAtLeast(0L)
        val survivingPairs =
            prepared.mapIndexedNotNull { idx, (record, _) ->
                if (isRecordRevoked(scopeId, record.id)) {
                    null
                } else {
                    record to
                        StoredVector(
                            id = record.id,
                            sourceTextSha256 = record.sourceTextSha256,
                            createdAtEpochMillis = safeTimestamp,
                            values = vectors[idx].toFloatArray().asList(),
                        )
                }
            }
        if (survivingPairs.isEmpty()) {
            return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        }
        val newRecords = survivingPairs.map { it.first }
        val newVectors = survivingPairs.map { it.second }
        val newIdSet = newRecords.mapTo(HashSet(newRecords.size), MemoryTextRecord::id)

        val persisted =
            persistIntoBaseOrDelta(
                newRecords = newRecords,
                newVectors = newVectors,
                newIdSet = newIdSet,
                snapshotModelId = snapshotModelId,
                dimensions = dimensions,
                persistence = persistence,
                vectorFile = vectorFile,
                deltaFile = deltaFile,
                isStale = { isStale() || newIdSet.any { id -> isRecordRevoked(scopeId, id) } },
                onDiagnostic = onDiagnostic,
            )
        if (!persisted.first) {
            return MultimodalMemoryIngestResult(0, attachments.size, compacted = false)
        }
        runCatching {
            onDiagnostic(
                "memory.multimodal.ingested",
                "count=${newRecords.size}; skipped=${attachments.size - newRecords.size}; " +
                    "compacted=${persisted.second}; dims=$dimensions",
            )
        }
        return MultimodalMemoryIngestResult(
            ingestedCount = newRecords.size,
            skippedCount = attachments.size - newRecords.size,
            compacted = persisted.second,
        )
    }

    internal fun mediaRecordId(attachment: ChatMediaAttachment): String = "$MEDIA_ID_PREFIX${attachment.kind.idPrefix}:${attachment.id}"

    internal fun formatMediaAnchorText(
        attachment: ChatMediaAttachment,
        userCaption: String?,
        epochMillis: Long,
    ): String {
        val dateText = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.ROOT).format(Date(epochMillis.coerceAtLeast(0L)))
        val hashTag = attachment.fileName.substringBefore('.').take(HASH_TAG_CHARS)
        val cleanCaption =
            userCaption
                ?.replace('\r', ' ')
                ?.replace('\n', ' ')
                ?.trim()
                ?.take(MAX_CAPTION_CHARS)
                ?.takeIf(String::isNotEmpty)
        return when (attachment.kind) {
            ChatMediaKind.IMAGE ->
                if (cleanCaption != null) {
                    "[图片记忆 $dateText #$hashTag] 用户发送了图片：$cleanCaption"
                } else {
                    "[图片记忆 $dateText #$hashTag] 用户发送了一张图片"
                }
            ChatMediaKind.AUDIO -> {
                val seconds = ((attachment.durationMillis + HALF_SECOND_MS) / MILLIS_PER_SECOND).coerceAtLeast(1L)
                if (cleanCaption != null) {
                    "[语音记忆 $dateText ${seconds}s #$hashTag] 用户发送了语音：$cleanCaption"
                } else {
                    "[语音记忆 $dateText ${seconds}s #$hashTag] 用户发送了一段${seconds}秒语音"
                }
            }
        }
    }

    private fun isRecordRevoked(
        scopeId: String,
        recordId: String,
    ): Boolean = scopeId.isNotBlank() && revokedRecordIdsByScope[scopeId]?.contains(recordId) == true

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LongParameterList",
        "LoopWithTooManyJumpStatements",
        "NestedBlockDepth",
        "ReturnCount",
    )
    private fun persistIntoBaseOrDelta(
        newRecords: List<MemoryTextRecord>,
        newVectors: List<StoredVector>,
        newIdSet: Set<String>,
        snapshotModelId: String,
        dimensions: Int,
        persistence: MultimodalMemoryPersistence,
        vectorFile: File,
        deltaFile: File,
        isStale: () -> Boolean,
        onDiagnostic: (String, String) -> Unit,
    ): Pair<Boolean, Boolean> {
        val writtenById = newRecords.associateBy(MemoryTextRecord::id)
        var insertedIntoTextStore = false
        try {
            for (attempt in 0..MAX_COMMIT_RETRIES) {
                if (isStale()) return false to false
                // Pre-check snapshot usability before mutating memoryTextStore so corrupt/incompatible
                // snapshots never leave unindexed media placeholder anchors behind.
                when (persistence.loadSnapshot(snapshotModelId, dimensions)) {
                    is VectorSnapshotLoadResult.Corrupt,
                    is VectorSnapshotLoadResult.Incompatible,
                    -> {
                        runCatching {
                            onDiagnostic("memory.multimodal.ingest_skipped", "reason=snapshot_corrupt_or_incompatible")
                        }
                        return false to false
                    }
                    is VectorSnapshotLoadResult.Loaded,
                    VectorSnapshotLoadResult.Missing,
                    -> Unit
                }

                val updatedTexts =
                    persistence.updateTexts { current ->
                        (current.filterNot { it.id in newIdSet } + newRecords).sortedBy(MemoryTextRecord::id)
                    }
                insertedIntoTextStore = true
                if (isStale()) return false to false

                var committed = false
                var compacted = false
                var snapshotUnavailable = false
                try {
                    when (val loaded = persistence.loadSnapshot(snapshotModelId, dimensions)) {
                        is VectorSnapshotLoadResult.Loaded -> {
                            val base = loaded.snapshot
                            val existingDelta = IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                            val baseSha = IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile)
                            val mergedUpserts =
                                (
                                    existingDelta?.upserts.orEmpty().filterNot { it.id in newIdSet } + newVectors
                                ).sortedBy(StoredVector::id)
                            val nextTombstones = existingDelta?.tombstoneIds.orEmpty() - newIdSet
                            val nextDelta =
                                VectorDeltaSegment(
                                    modelId = snapshotModelId,
                                    dimensions = dimensions,
                                    upserts = mergedUpserts,
                                    tombstoneIds = nextTombstones,
                                    baseSnapshotSha256 = baseSha,
                                )
                            compacted = IncrementalVectorIndexPolicy.shouldCompact(base.records.size, nextDelta)
                            persistence.commitIndexIfCurrent(updatedTexts) {
                                if (compacted) {
                                    val mergedSnapshot = IncrementalVectorIndexPolicy.mergeForCompaction(base, nextDelta)
                                    persistence.saveSnapshot(mergedSnapshot)
                                    runCatching { deltaFile.delete() }
                                } else {
                                    IncrementalVectorIndexPolicy.writeDeltaAtomically(nextDelta, deltaFile)
                                }
                                committed = true
                            }
                        }
                        VectorSnapshotLoadResult.Missing -> {
                            val standaloneDelta =
                                IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                                    ?.takeIf {
                                        it.baseSnapshotSha256 == null &&
                                            it.modelId == snapshotModelId &&
                                            it.dimensions == dimensions
                                    }
                            val mergedRecords =
                                (
                                    standaloneDelta?.upserts.orEmpty().filterNot { it.id in newIdSet } + newVectors
                                ).sortedBy(StoredVector::id)
                            val initial =
                                VectorSnapshot(
                                    modelId = snapshotModelId,
                                    dimensions = dimensions,
                                    records = mergedRecords,
                                )
                            compacted = true
                            persistence.commitIndexIfCurrent(updatedTexts) {
                                persistence.saveSnapshot(initial)
                                runCatching { deltaFile.delete() }
                                committed = true
                            }
                        }
                        is VectorSnapshotLoadResult.Corrupt,
                        is VectorSnapshotLoadResult.Incompatible,
                        -> {
                            snapshotUnavailable = true
                        }
                    }
                } catch (_: IllegalStateException) {
                    // AtomicMemoryTextStore.commitIndexIfCurrent throws IllegalStateException when
                    // another writer updated memory texts concurrently; retry with the latest view.
                    committed = false
                }

                if (committed) {
                    insertedIntoTextStore = false
                    return true to compacted
                }
                if (snapshotUnavailable) {
                    runCatching {
                        onDiagnostic("memory.multimodal.ingest_skipped", "reason=snapshot_corrupt_or_incompatible")
                    }
                    return false to false
                }
                if (attempt == MAX_COMMIT_RETRIES) {
                    runCatching {
                        onDiagnostic("memory.multimodal.ingest_commit_conflict", "retries=$MAX_COMMIT_RETRIES")
                    }
                }
            }
            return false to false
        } finally {
            if (insertedIntoTextStore) {
                rollbackInsertedRecords(persistence, writtenById)
            }
        }
    }

    private fun rollbackInsertedRecords(
        persistence: MultimodalMemoryPersistence,
        writtenById: Map<String, MemoryTextRecord>,
    ) {
        if (writtenById.isEmpty()) return
        runCatching {
            persistence.updateTexts { current ->
                current.filterNot { record ->
                    val written = writtenById[record.id]
                    written != null && written.sourceTextSha256 == record.sourceTextSha256
                }
            }
        }
    }

    private fun buildQueryParts(
        attachments: List<ChatMediaAttachment>,
        userCaption: String?,
        mediaStore: ChatMediaStore,
        adapter: EmbeddingGemma2RuntimeAdapter,
    ): List<EmbeddingInputPart> {
        val parts = mutableListOf<EmbeddingInputPart>()
        userCaption?.trim()?.takeIf(String::isNotEmpty)?.let { parts += EmbeddingInputPart.Text(it) }
        for (attachment in attachments) {
            loadMediaPart(attachment, mediaStore, adapter)?.let(parts::add)
        }
        val hasMedia = parts.any { it is EmbeddingInputPart.Image || it is EmbeddingInputPart.Audio }
        return if (hasMedia) parts else emptyList()
    }

    private fun buildDocumentItem(
        attachment: ChatMediaAttachment,
        mediaStore: ChatMediaStore,
        adapter: EmbeddingGemma2RuntimeAdapter,
    ): MultimodalEmbeddingItem? {
        val mediaPart = loadMediaPart(attachment, mediaStore, adapter) ?: return null
        return MultimodalEmbeddingItem(listOf(mediaPart))
    }

    private fun loadMediaPart(
        attachment: ChatMediaAttachment,
        mediaStore: ChatMediaStore,
        adapter: EmbeddingGemma2RuntimeAdapter,
    ): EmbeddingInputPart? =
        when (attachment.kind) {
            ChatMediaKind.IMAGE -> {
                if (!adapter.supportsVision) {
                    null
                } else {
                    val raw = mediaStore.loadBytes(attachment.fileName) ?: return null
                    val prepared = encodeCharacterArtForVision(raw) ?: raw
                    EmbeddingInputPart.Image(prepared)
                }
            }
            ChatMediaKind.AUDIO -> {
                if (!adapter.supportsAudio) {
                    null
                } else {
                    val wav = mediaStore.loadBytes(attachment.fileName) ?: return null
                    if (WavAudioCodec.isValidMono16kWav(wav)) EmbeddingInputPart.Audio(wav) else null
                }
            }
        }
}
