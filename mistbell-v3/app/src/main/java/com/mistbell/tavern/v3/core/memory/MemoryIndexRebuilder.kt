@file:Suppress("ReturnCount")

package com.mistbell.tavern.v3.core.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The configured local embedding runtime. Metadata must describe the model actually loaded,
 * not a desired model or a hard-coded guess.
 */
interface PassageEmbeddingRuntime : IdentifiedQueryEmbeddingProvider {
    /** Uses document/passage formatting, which can differ from query formatting for retrieval models. */
    suspend fun embedPassage(text: String): List<Float> = embed(text)

    /** Optional title-aware single-passage embedding; defaults to untitled [embedPassage]. */
    suspend fun embedPassage(
        text: String,
        title: String?,
    ): List<Float> = embedPassage(text)

    /**
     * Largest number of passages a single inference call accepts. 1 keeps the original
     * one-passage-at-a-time contract; runtimes that expose a real batch API raise it.
     */
    val passageBatchSize: Int get() = 1

    /**
     * Embeds passages in order. The default preserves the single-passage contract, so a runtime
     * that cannot batch stays correct without implementing this.
     */
    suspend fun embedPassages(texts: List<String>): List<List<Float>> = texts.map { embedPassage(it) }

    /**
     * Optional title-aware batch embedding for models whose document instruction accepts a title
     * (such as EmbeddingGemma 2's `title: {title} | text: {content}`). Defaults to [embedPassages]
     * so existing implementations and test doubles stay compatible without changes.
     */
    suspend fun embedPassagesWithTitles(
        texts: List<String>,
        titles: List<String?>,
    ): List<List<Float>> = embedPassages(texts)
}

/**
 * Deterministically extracts a compact, single-line document title from [MemoryTextRecord] without
 * altering persisted text schemas or content hashes:
 * - `fact:` (subject predicate: value) -> (subject · predicate)
 * - `scene:` ([剧情脉络] summary) -> (剧情脉络 · summary)
 * - `era-scene:` (bracketed header) -> header text
 * - Unrecognized records -> `null` (preserving `title: none`).
 */
object MemoryPassageTitleExtractor {
    private const val FACT_PREFIX = "fact:"
    private const val SCENE_PREFIX = "scene:"
    private const val ERA_SCENE_PREFIX = "era-scene:"
    private const val SCENE_HEADER_TAG = "[剧情脉络]"
    private const val MAX_HEADER_SCAN_CHARS = 120
    private const val MAX_TITLE_CHARS = 64
    private const val MAX_SCENE_SUMMARY_TITLE_CHARS = 48
    private val WHITESPACE_REGEX = Regex("\\s+")

    @Suppress("ReturnCount")
    fun extract(record: MemoryTextRecord): String? {
        val text = record.text.trim()
        if (text.isEmpty()) return null
        return when {
            record.id.startsWith(FACT_PREFIX) -> extractFactTitle(text)
            record.id.startsWith(SCENE_PREFIX) -> extractSceneTitle(text)
            record.id.startsWith(ERA_SCENE_PREFIX) -> extractEraSceneTitle(text)
            else -> null
        }
    }

    @Suppress("ReturnCount")
    private fun extractFactTitle(text: String): String? {
        val colonIdx =
            text.indexOf(": ").takeIf { it > 0 }
                ?: text.indexOf(':').takeIf { it > 0 }
                ?: return null
        if (colonIdx > MAX_HEADER_SCAN_CHARS) return null
        val header = singleLine(text.substring(0, colonIdx))
        if (header.isEmpty()) return null
        val splitIdx = header.lastIndexOf(' ')
        val formatted =
            if (splitIdx > 0 && splitIdx < header.lastIndex) {
                "${header.substring(0, splitIdx).trim()} · ${header.substring(splitIdx + 1).trim()}"
            } else {
                header
            }
        return safeTake(formatted, MAX_TITLE_CHARS).takeIf(String::isNotBlank)
    }

    private fun extractSceneTitle(text: String): String {
        val firstLine = singleLine(text.substringBefore('\n').substringBefore('\r'))
        val body =
            if (firstLine.startsWith(SCENE_HEADER_TAG)) {
                firstLine.removePrefix(SCENE_HEADER_TAG).trim()
            } else {
                firstLine
            }
        val summary = safeTake(body, MAX_SCENE_SUMMARY_TITLE_CHARS)
        return if (summary.isEmpty()) "剧情脉络" else "剧情脉络 · $summary"
    }

    private fun extractEraSceneTitle(text: String): String? {
        if (!text.startsWith('[')) return null
        val closeIdx = text.indexOf(']')
        if (closeIdx !in 2..MAX_HEADER_SCAN_CHARS) return null
        val inside = singleLine(text.substring(1, closeIdx))
        return safeTake(inside, MAX_TITLE_CHARS).takeIf(String::isNotBlank)
    }

    private fun singleLine(raw: String): String = raw.replace('\r', ' ').replace('\n', ' ').replace(WHITESPACE_REGEX, " ").trim()

    @Suppress("ReturnCount")
    private fun safeTake(
        text: String,
        maxChars: Int,
    ): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return ""
        val end =
            if (Character.isHighSurrogate(text[maxChars - 1]) && Character.isLowSurrogate(text[maxChars])) {
                maxChars - 1
            } else {
                maxChars
            }
        return text.substring(0, end).trim()
    }
}

/** Counts reported once per rebuild so diagnostics can show how much work was avoided. */
data class MemoryIndexRebuildProgress(
    val reusedRecords: Int,
    val embeddedRecords: Int,
    /** Calls to embedPassages, not native inference calls (which may split or hit a cache). */
    val embeddingRequests: Int,
)

/** Result of rebuilding the durable source-text/vector pair. */
sealed interface MemoryIndexRebuildResult {
    data class Success(val indexedRecords: Int, val modelId: String, val dimensions: Int) :
        MemoryIndexRebuildResult

    data class Failed(val stage: Stage, val reason: String) : MemoryIndexRebuildResult

    enum class Stage {
        INVALID_INPUT,
        EMBEDDING,
        SOURCE_TEXT_SAVE,
        SNAPSHOT_SAVE,
    }
}

/**
 * Detached copy of a V3 quantized vector: frees any reference to the previous mmap ByteBuffer
 * while using ~3.5x less heap than `FloatArray(768)` and avoiding int8 -> float32 -> int8
 * dequantize/requantize churn during index rebuilds and compactions.
 */
@Suppress("LongParameterList")
private class DetachedRawV3Vector(
    override val dimensions: Int,
    override val coarseDimensions: Int,
    private val coarseBytes: ByteArray,
    private val tailBytes: ByteArray,
    override val coarseScale: Float,
    override val coarseByteNorm: Float,
    override val tailScale: Float,
    override val tailByteNorm: Float,
) : AbstractList<Float>(), FloatVectorView, RawV3VectorView {
    override val size: Int get() = dimensions

    override fun get(index: Int): Float {
        if (index !in 0 until dimensions) throw IndexOutOfBoundsException(index)
        return if (index < coarseDimensions) {
            coarseBytes[index].toFloat() * coarseScale
        } else {
            tailBytes[index - coarseDimensions].toFloat() * tailScale
        }
    }

    override fun fillInto(
        destination: FloatArray,
        destinationOffset: Int,
    ) {
        require(destinationOffset >= 0 && destinationOffset <= destination.size - dimensions) {
            "Destination array is too small for the vector."
        }
        for (i in 0 until coarseDimensions) {
            destination[destinationOffset + i] = coarseBytes[i].toFloat() * coarseScale
        }
        for (j in tailBytes.indices) {
            destination[destinationOffset + coarseDimensions + j] = tailBytes[j].toFloat() * tailScale
        }
    }

    override fun copyCoarseBytes(destination: ByteArray) {
        coarseBytes.copyInto(destination)
    }

    override fun copyTailBytes(destination: ByteArray) {
        if (tailBytes.isNotEmpty()) tailBytes.copyInto(destination)
    }
}

/**
 * Builds a complete replacement snapshot (or lightweight incremental delta) before touching persistence.
 *
 * Optimizations:
 * - Zero-dequantize V3 raw copy for reused vectors (no int8 -> float -> int8 round-trip).
 * - Multi-batch length grouping in [embedPending] to reduce SM8650 HTP graph switching between
 *   128/256/512-token shapes and yield cleanly between chunks via `ensureActive()`.
 * - Optional Base + Delta incremental writes via [rebuildIncremental] with automatic compaction.
 */
class MemoryIndexRebuilder(
    private val runtime: PassageEmbeddingRuntime,
    private val saveSourceTexts: (List<MemoryTextRecord>) -> Unit,
    private val saveSnapshot: (VectorSnapshot) -> Unit,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val onProgress: (MemoryIndexRebuildProgress) -> Unit = {},
) {
    @Suppress("LongMethod", "ReturnCount", "TooGenericExceptionCaught")
    suspend fun rebuild(
        records: List<MemoryTextRecord>,
        previous: VectorSnapshot? = null,
    ): MemoryIndexRebuildResult {
        val modelId = runtime.modelId
        val dimensions = runtime.dimensions
        metadataFailure(records, modelId, dimensions)?.let { return it }
        sourceTextFailure(records)?.let { return it }
        val timestamp =
            try {
                clockMillis().also { require(it >= 0L) }
            } catch (_: Exception) {
                return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                    "A valid index timestamp is unavailable.",
                )
            }

        val ordered = records.sortedBy(MemoryTextRecord::id)
        val reusedById = reusedVectors(ordered, previous, modelId, dimensions)
        val pending = ordered.filterNot { reusedById.containsKey(it.id) }
        val embedded =
            when (val outcome = embedPending(pending, dimensions, timestamp)) {
                is EmbeddingOutcome.Ready -> outcome
                EmbeddingOutcome.Failed -> return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.EMBEDDING,
                    "Local embedding failed or returned an invalid vector; no data was saved.",
                )
            }
        onProgress(
            MemoryIndexRebuildProgress(
                reusedRecords = reusedById.size,
                embeddedRecords = embedded.vectors.size,
                embeddingRequests = embedded.batches,
            ),
        )

        val snapshot =
            assembleSnapshot(modelId, dimensions, ordered, reusedById, embedded.vectors)
                ?: return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                    "The generated snapshot failed validation.",
                )

        try {
            saveSourceTexts(ordered)
        } catch (_: Exception) {
            return MemoryIndexRebuildResult.Failed(
                MemoryIndexRebuildResult.Stage.SOURCE_TEXT_SAVE,
                "Source text could not be saved; vector snapshot was not changed.",
            )
        }

        try {
            saveSnapshot(snapshot)
        } catch (_: Exception) {
            return MemoryIndexRebuildResult.Failed(
                MemoryIndexRebuildResult.Stage.SNAPSHOT_SAVE,
                "Vector snapshot could not be saved. Source hashes prevent stale vectors from matching changed text; retry the rebuild.",
            )
        }

        return MemoryIndexRebuildResult.Success(
            indexedRecords = snapshot.records.size,
            modelId = snapshot.modelId,
            dimensions = snapshot.dimensions,
        )
    }

    /**
     * Incremental Base + Delta update:
     * - When [base] matches the loaded model/dimensions and the delta stays below compaction
     *   thresholds, writes ONLY the small [VectorDeltaSegment] via [saveDelta] without rewriting [base].
     * - When [base] is missing/incompatible or the delta grows past compaction thresholds, compacts
     *   atomically via [saveSnapshot] and invokes [clearDelta].
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "NestedBlockDepth", "ReturnCount", "TooGenericExceptionCaught")
    suspend fun rebuildIncremental(
        records: List<MemoryTextRecord>,
        base: VectorSnapshot?,
        existingDelta: VectorDeltaSegment? = null,
        saveDelta: (VectorDeltaSegment) -> Unit,
        clearDelta: () -> Unit = {},
        baseSnapshotSha256: String? = null,
    ): MemoryIndexRebuildResult {
        val modelId = runtime.modelId
        val dimensions = runtime.dimensions
        metadataFailure(records, modelId, dimensions)?.let { return it }
        sourceTextFailure(records)?.let { return it }

        val usableBase = base?.takeIf { it.modelId == modelId && it.dimensions == dimensions }
        if (usableBase == null || usableBase.records.isEmpty()) {
            val fullResult = rebuild(records, previous = usableBase)
            if (fullResult is MemoryIndexRebuildResult.Success) runCatching { clearDelta() }
            return fullResult
        }

        val timestamp =
            try {
                clockMillis().also { require(it >= 0L) }
            } catch (_: Exception) {
                return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                    "A valid index timestamp is unavailable.",
                )
            }

        val ordered = records.sortedBy(MemoryTextRecord::id)
        val orderedIds = ordered.mapTo(HashSet(ordered.size), MemoryTextRecord::id)
        val usableDelta = existingDelta?.takeIf { it.modelId == modelId && it.dimensions == dimensions }
        val deltaById = usableDelta?.upserts?.associateBy(StoredVector::id).orEmpty()

        val baseHashById = HashMap<String, String>(usableBase.records.size)
        val col = usableBase.columnarIndex
        if (col != null) {
            for (i in 0 until col.count) {
                baseHashById[col.idAt(i)] = col.sourceTextSha256At(i)
            }
        } else {
            for (record in usableBase.records) {
                baseHashById[record.id] = record.sourceTextSha256
            }
        }

        var reusedInBaseCount = 0
        val keptDeltaUpserts = mutableListOf<StoredVector>()
        val pending = mutableListOf<MemoryTextRecord>()

        for (record in ordered) {
            val baseHash = baseHashById[record.id]
            if (baseHash != null && baseHash == record.sourceTextSha256) {
                reusedInBaseCount++
                continue
            }
            val deltaCandidate =
                deltaById[record.id]?.takeIf { it.sourceTextSha256 == record.sourceTextSha256 }
            val detachedDelta =
                deltaCandidate?.let { candidate ->
                    runCatching {
                        StoredVector(
                            id = record.id,
                            sourceTextSha256 = record.sourceTextSha256,
                            createdAtEpochMillis = candidate.createdAtEpochMillis,
                            values = copyValues(candidate.values, dimensions),
                        )
                    }.getOrNull()
                }
            if (detachedDelta != null) {
                keptDeltaUpserts += detachedDelta
            } else {
                pending += record
            }
        }

        val embedded =
            when (val outcome = embedPending(pending, dimensions, timestamp)) {
                is EmbeddingOutcome.Ready -> outcome
                EmbeddingOutcome.Failed -> return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.EMBEDDING,
                    "Local embedding failed or returned an invalid vector; no data was saved.",
                )
            }
        onProgress(
            MemoryIndexRebuildProgress(
                reusedRecords = reusedInBaseCount + keptDeltaUpserts.size,
                embeddedRecords = embedded.vectors.size,
                embeddingRequests = embedded.batches,
            ),
        )

        val nextUpserts = (keptDeltaUpserts + embedded.vectors.values).sortedBy(StoredVector::id)
        val nextTombstones = baseHashById.keys.filterNot { it in orderedIds }.toSet()
        val nextDelta =
            VectorDeltaSegment(
                modelId = modelId,
                dimensions = dimensions,
                upserts = nextUpserts,
                tombstoneIds = nextTombstones,
                baseSnapshotSha256 = baseSnapshotSha256,
            )

        val shouldCompact = IncrementalVectorIndexPolicy.shouldCompact(usableBase.records.size, nextDelta)
        val compactedSnapshot =
            if (shouldCompact) {
                val shadowed = nextDelta.shadowedBaseIds()
                val detachedBaseRecords = ArrayList<StoredVector>(usableBase.records.size)
                for (i in usableBase.records.indices) {
                    val baseId = col?.idAt(i) ?: usableBase.records[i].id
                    if (baseId in shadowed) continue
                    val record = usableBase.records[i]
                    detachedBaseRecords +=
                        StoredVector(
                            id = record.id,
                            sourceTextSha256 = record.sourceTextSha256,
                            createdAtEpochMillis = record.createdAtEpochMillis,
                            values = copyValues(record.values, dimensions),
                        )
                }
                val mergedRecords = (detachedBaseRecords + nextUpserts).sortedBy(StoredVector::id)
                try {
                    VectorSnapshot(modelId = modelId, dimensions = dimensions, records = mergedRecords)
                } catch (_: IllegalArgumentException) {
                    return MemoryIndexRebuildResult.Failed(
                        MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                        "The generated snapshot failed validation.",
                    )
                }
            } else {
                null
            }

        try {
            saveSourceTexts(ordered)
        } catch (_: Exception) {
            return MemoryIndexRebuildResult.Failed(
                MemoryIndexRebuildResult.Stage.SOURCE_TEXT_SAVE,
                "Source text could not be saved; vector snapshot was not changed.",
            )
        }

        try {
            if (compactedSnapshot != null) {
                saveSnapshot(compactedSnapshot)
                runCatching { clearDelta() }
            } else {
                saveDelta(nextDelta)
            }
        } catch (_: Exception) {
            return MemoryIndexRebuildResult.Failed(
                MemoryIndexRebuildResult.Stage.SNAPSHOT_SAVE,
                "Vector snapshot could not be saved. Source hashes prevent stale vectors from matching changed text; retry the rebuild.",
            )
        }

        return MemoryIndexRebuildResult.Success(
            indexedRecords = ordered.size,
            modelId = modelId,
            dimensions = dimensions,
        )
    }

    private fun metadataFailure(
        records: List<MemoryTextRecord>,
        modelId: String,
        dimensions: Int,
    ): MemoryIndexRebuildResult.Failed? =
        if (modelId.isBlank() ||
            dimensions !in 1..VectorSnapshotCodec.MAX_DIMENSIONS ||
            records.size > MemoryTextCodec.MAX_RECORDS
        ) {
            MemoryIndexRebuildResult.Failed(
                MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                "Model metadata or source record set is invalid.",
            )
        } else {
            null
        }

    @Suppress("ReturnCount")
    private fun sourceTextFailure(records: List<MemoryTextRecord>): MemoryIndexRebuildResult.Failed? {
        val seenIds = HashSet<String>(records.size)
        var sourceTextBytes = 0L
        for (record in records) {
            if (!seenIds.add(record.id)) {
                return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                    "Model metadata or source record set is invalid.",
                )
            }
            sourceTextBytes += record.text.toByteArray(Charsets.UTF_8).size.toLong()
            if (sourceTextBytes > MemoryTextCodec.MAX_STORE_BYTES) {
                return MemoryIndexRebuildResult.Failed(
                    MemoryIndexRebuildResult.Stage.INVALID_INPUT,
                    "Source text exceeds the persistence size limit.",
                )
            }
        }
        return null
    }

    private sealed interface EmbeddingOutcome {
        data class Ready(val vectors: Map<String, StoredVector>, val batches: Int) : EmbeddingOutcome

        data object Failed : EmbeddingOutcome
    }

    /**
     * Embeds uncached passages in configured batches. When spanning multiple batches, sorts by
     * text length so similar lengths run consecutively (reducing SM8650 HTP graph switching between
     * 128/256/512-token shapes and preparing for batched native runtimes). Extracts deterministic
     * document titles via [MemoryPassageTitleExtractor] and checks cancellation between chunks.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun embedPending(
        pending: List<MemoryTextRecord>,
        dimensions: Int,
        timestamp: Long,
    ): EmbeddingOutcome {
        val batchSize = runtime.passageBatchSize.coerceAtLeast(1)
        val embedded = LinkedHashMap<String, StoredVector>(pending.size)
        val orderedForBatching =
            if (pending.size > batchSize) {
                pending.sortedWith(compareBy<MemoryTextRecord> { it.text.length }.thenBy { it.id })
            } else {
                pending
            }
        var batches = 0
        try {
            for (chunk in orderedForBatching.chunked(batchSize)) {
                currentCoroutineContext().ensureActive()
                val vectors =
                    runtime.embedPassagesWithTitles(
                        texts = chunk.map { it.text },
                        titles = chunk.map(MemoryPassageTitleExtractor::extract),
                    )
                batches++
                require(vectors.size == chunk.size) {
                    "Embedding runtime returned a mismatched batch size."
                }
                chunk.forEachIndexed { index, record ->
                    embedded[record.id] = storedVector(record, vectors[index], dimensions, timestamp)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return EmbeddingOutcome.Failed
        }
        return EmbeddingOutcome.Ready(embedded, batches)
    }

    private fun storedVector(
        record: MemoryTextRecord,
        vector: List<Float>,
        dimensions: Int,
        timestamp: Long,
    ): StoredVector {
        require(vector.size == dimensions) { "Embedding dimension does not match the loaded model." }
        require(vector.isNotEmpty() && vector.all(Float::isFinite)) {
            "Embedding output contains invalid values."
        }
        require(vector.any { it != 0f }) { "Embedding output is a zero vector." }
        return StoredVector(
            id = record.id,
            sourceTextSha256 = record.sourceTextSha256,
            createdAtEpochMillis = timestamp,
            values = vector.toFloatArray().asList(),
        )
    }

    private fun assembleSnapshot(
        modelId: String,
        dimensions: Int,
        ordered: List<MemoryTextRecord>,
        reusedById: Map<String, StoredVector>,
        embeddedById: Map<String, StoredVector>,
    ): VectorSnapshot? {
        val records =
            ordered.map { record ->
                reusedById[record.id] ?: embeddedById.getValue(record.id)
            }
        return try {
            VectorSnapshot(modelId = modelId, dimensions = dimensions, records = records)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    @Suppress("ReturnCount")
    private fun reusedVectors(
        ordered: List<MemoryTextRecord>,
        previous: VectorSnapshot?,
        modelId: String,
        dimensions: Int,
    ): Map<String, StoredVector> {
        val usable =
            previous?.takeIf { it.modelId == modelId && it.dimensions == dimensions }
                ?: return emptyMap()
        val col = usable.columnarIndex
        if (col != null) {
            val indexById = HashMap<String, Int>(col.count)
            for (i in 0 until col.count) indexById[col.idAt(i)] = i
            return ordered.mapNotNull { record ->
                val idx = indexById[record.id] ?: return@mapNotNull null
                if (col.sourceTextSha256At(idx) != record.sourceTextSha256) return@mapNotNull null
                runCatching {
                    val candidate = usable.records[idx]
                    StoredVector(
                        id = record.id,
                        sourceTextSha256 = record.sourceTextSha256,
                        createdAtEpochMillis = candidate.createdAtEpochMillis,
                        values = copyValues(candidate.values, dimensions),
                    )
                }.getOrNull()
            }.associateBy(StoredVector::id)
        }

        val byId = usable.records.associateBy(StoredVector::id)
        return ordered.mapNotNull { record ->
            val candidate =
                byId[record.id]
                    ?.takeIf { it.sourceTextSha256 == record.sourceTextSha256 }
                    ?: return@mapNotNull null
            runCatching {
                StoredVector(
                    id = record.id,
                    sourceTextSha256 = record.sourceTextSha256,
                    createdAtEpochMillis = candidate.createdAtEpochMillis,
                    values = copyValues(candidate.values, dimensions),
                )
            }.getOrNull()
        }.associateBy(StoredVector::id)
    }

    @Suppress("ComplexCondition", "ReturnCount")
    private fun copyValues(
        values: List<Float>,
        dimensions: Int,
    ): List<Float> {
        if (values is RawV3VectorView && values.dimensions == dimensions) {
            require(
                values.coarseScale.isFinite() && values.coarseScale > 0f &&
                    values.tailScale.isFinite() && values.tailScale > 0f &&
                    values.coarseByteNorm.isFinite() && values.tailByteNorm.isFinite() &&
                    (values.coarseByteNorm > 0f || values.tailByteNorm > 0f),
            ) {
                "Stored quantized vector metadata is invalid."
            }
            val coarseBytes = ByteArray(values.coarseDimensions)
            val tailBytes = ByteArray(dimensions - values.coarseDimensions)
            values.copyCoarseBytes(coarseBytes)
            values.copyTailBytes(tailBytes)
            return DetachedRawV3Vector(
                dimensions = dimensions,
                coarseDimensions = values.coarseDimensions,
                coarseBytes = coarseBytes,
                tailBytes = tailBytes,
                coarseScale = values.coarseScale,
                coarseByteNorm = values.coarseByteNorm,
                tailScale = values.tailScale,
                tailByteNorm = values.tailByteNorm,
            )
        }

        require(values.size == dimensions) { "Stored vector dimension does not match the model." }
        val copy = FloatArray(dimensions)
        if (values is FloatVectorView) {
            values.fillInto(copy)
        } else {
            for (position in copy.indices) copy[position] = values[position]
        }
        require(copy.all(Float::isFinite)) { "Stored vector contains invalid values." }
        require(copy.any { it != 0f }) { "Stored vector is a zero vector." }
        return copy.asList()
    }
}
