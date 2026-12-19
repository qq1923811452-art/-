package com.mistbell.tavern.v3.core.memory

import kotlinx.coroutines.CancellationException

/** Storage adapter result for loading a validated vector snapshot. */
sealed interface VectorSnapshotReadResult {
    data object Missing : VectorSnapshotReadResult

    data class Loaded(val snapshot: VectorSnapshot) : VectorSnapshotReadResult

    data class Incompatible(val reason: String) : VectorSnapshotReadResult

    data class Corrupt(val reason: String) : VectorSnapshotReadResult
}

/** The local embedding runtime implementation must report failures instead of returning fake vectors. */
fun interface QueryEmbeddingProvider {
    suspend fun embed(text: String): List<Float>
}

/** Optional metadata contract for runtimes that can identify the loaded model and vector size. */
interface IdentifiedQueryEmbeddingProvider : QueryEmbeddingProvider {
    val modelId: String
    val dimensions: Int

    /** Optional question-answering query embedding; defaults to general search [embed]. */
    suspend fun embedQuestion(text: String): List<Float> = embed(text)
}

/** Supplies the current source passages corresponding to stored vector content hashes. */
fun interface MemoryTextProvider {
    fun loadMemoryTexts(): List<MemoryTextRecord>
}

/** Loads a validated snapshot, allowing storage to report missing, corrupt, or incompatible data. */
fun interface VectorSnapshotProvider {
    fun loadSnapshot(): VectorSnapshotReadResult
}

/** Optional provider for a small incremental delta segment layered over the base snapshot. */
fun interface VectorDeltaProvider {
    fun loadDelta(): VectorDeltaSegment?
}

sealed interface VectorMemoryContextResult {
    data class Ready(
        val memories: List<RetrievedMemory>,
        /** Non-null when recall succeeded via keyword fallback after a vector-path failure/mismatch. */
        val degradedReason: Reason? = null,
    ) : VectorMemoryContextResult

    data class Unavailable(val reason: Reason) : VectorMemoryContextResult

    data object NoRelevantMemories : VectorMemoryContextResult

    enum class Reason {
        SNAPSHOT_MISSING,
        SNAPSHOT_CORRUPT,
        SNAPSHOT_INCOMPATIBLE,
        EMBEDDING_FAILED,
        SOURCE_TEXT_UNAVAILABLE,
        INVALID_QUERY_VECTOR,
        UNEXPECTED_FAILURE,
    }
}

/**
 * Coordinates query embedding, snapshot/delta loading, BM25 + vector RRF + MMR retrieval,
 * pinned-ID exclusion, temporal-intent weighting, and source-text validation.
 */
@Suppress("LongParameterList")
class VectorMemoryContextService(
    private val snapshots: VectorSnapshotProvider,
    private val embeddings: QueryEmbeddingProvider,
    private val textProvider: MemoryTextProvider,
    private val resultLimit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
    private val minimumScore: Double = VectorSimilaritySearch.DEFAULT_MINIMUM_SCORE,
    private val maxCharacters: Int = VectorMemoryRetriever.DEFAULT_MAX_CHARACTERS,
    private val vectorRrfWeight: Double = VectorMemoryRetriever.DEFAULT_VECTOR_WEIGHT,
    private val keywordRrfWeight: Double = VectorMemoryRetriever.DEFAULT_KEYWORD_WEIGHT,
    private val deltaProvider: VectorDeltaProvider? = null,
    private val mmrLambda: Double = VectorMemoryRetriever.DEFAULT_MMR_LAMBDA,
    private val salienceBoostProvider: (() -> Map<String, Double>)? = null,
    private val minimumKeywordCoverage: Double = VectorMemoryRetriever.DEFAULT_MIN_KEYWORD_COVERAGE,
    private val onDiagnostic: (String, String) -> Unit = { _, _ -> },
) {
    init {
        require(resultLimit in 1..VectorSimilaritySearch.MAX_RESULT_LIMIT)
        require(minimumScore.isFinite() && minimumScore in -1.0..1.0)
        require(maxCharacters in 1..VectorMemoryRetriever.MAX_CHARACTERS)
        require(vectorRrfWeight.isFinite() && vectorRrfWeight > 0.0)
        require(keywordRrfWeight.isFinite() && keywordRrfWeight > 0.0)
        require(mmrLambda.isFinite() && mmrLambda in 0.0..1.0)
        require(minimumKeywordCoverage.isFinite() && minimumKeywordCoverage in 0.0..1.0)
    }

    suspend fun retrieveForQuery(query: String): VectorMemoryContextResult = retrieveForQuery(query, emptySet())

    suspend fun retrieveForQuery(
        query: String,
        activeEntityNames: Set<String>,
    ): VectorMemoryContextResult =
        retrieveForQuery(
            query = query,
            activeEntityNames = activeEntityNames,
            excludedRecordIds = emptySet(),
            salienceBoostOverride = null,
            isQuestionQuery = false,
        )

    @Suppress(
        "ComplexCondition",
        "CyclomaticComplexMethod",
        "LongMethod",
        "LongParameterList",
        "ReturnCount",
        "TooGenericExceptionCaught",
    )
    suspend fun retrieveForQuery(
        query: String,
        activeEntityNames: Set<String>,
        excludedRecordIds: Set<String>,
        salienceBoostOverride: Map<String, Double>? = null,
        isQuestionQuery: Boolean = false,
        queryVectorOverride: List<Float>? = null,
    ): VectorMemoryContextResult {
        val hasVectorOverride = queryVectorOverride != null
        if (!hasVectorOverride && query.isBlank()) {
            return VectorMemoryContextResult.Unavailable(
                VectorMemoryContextResult.Reason.INVALID_QUERY_VECTOR,
            )
        }
        if (!hasVectorOverride && !RetrievalIntentGate.shouldTriggerRetrieval(query, activeEntityNames)) {
            return VectorMemoryContextResult.NoRelevantMemories
        }

        val identifiedRuntime = embeddings as? IdentifiedQueryEmbeddingProvider

        var activeDelta: VectorDeltaSegment? = null
        val snapshot =
            when (val loaded = snapshots.loadSnapshot()) {
                VectorSnapshotReadResult.Missing -> {
                    val rawDelta = runCatching { deltaProvider?.loadDelta() }.getOrNull()
                    val standaloneDelta =
                        rawDelta?.takeIf {
                            !it.isEmpty &&
                                it.baseSnapshotSha256 == null &&
                                (
                                    identifiedRuntime == null ||
                                        (
                                            identifiedRuntime.modelId == it.modelId &&
                                                identifiedRuntime.dimensions == it.dimensions
                                        )
                                )
                        }
                    if (standaloneDelta != null) {
                        standaloneDelta.asSnapshot()
                    } else {
                        return keywordFallback(query, VectorMemoryContextResult.Reason.SNAPSHOT_MISSING, excludedRecordIds)
                    }
                }
                is VectorSnapshotReadResult.Corrupt ->
                    return keywordFallback(query, VectorMemoryContextResult.Reason.SNAPSHOT_CORRUPT, excludedRecordIds)
                is VectorSnapshotReadResult.Incompatible ->
                    return keywordFallback(query, VectorMemoryContextResult.Reason.SNAPSHOT_INCOMPATIBLE, excludedRecordIds)
                is VectorSnapshotReadResult.Loaded -> {
                    val rawDelta = runCatching { deltaProvider?.loadDelta() }.getOrNull()
                    val baseSha = loaded.snapshot.trailerSha256
                    activeDelta =
                        rawDelta?.takeIf { delta ->
                            !delta.isEmpty &&
                                delta.modelId == loaded.snapshot.modelId &&
                                delta.dimensions == loaded.snapshot.dimensions &&
                                (delta.baseSnapshotSha256 == null || baseSha == null || delta.baseSnapshotSha256 == baseSha)
                        }
                    loaded.snapshot
                }
            }

        if (identifiedRuntime != null &&
            (
                identifiedRuntime.modelId != snapshot.modelId ||
                    identifiedRuntime.dimensions != snapshot.dimensions
            )
        ) {
            return keywordFallback(query, VectorMemoryContextResult.Reason.SNAPSHOT_INCOMPATIBLE, excludedRecordIds)
        }

        val usedQaTask = !hasVectorOverride && isQuestionQuery && identifiedRuntime != null
        val embedStart = System.nanoTime()
        val queryVector =
            if (queryVectorOverride != null) {
                queryVectorOverride
            } else {
                try {
                    if (usedQaTask) {
                        identifiedRuntime!!.embedQuestion(query)
                    } else {
                        embeddings.embed(query)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return keywordFallback(query, VectorMemoryContextResult.Reason.EMBEDDING_FAILED, excludedRecordIds)
                }
            }
        val embedMs = (System.nanoTime() - embedStart) / NANOS_PER_MILLI
        if (queryVector.size != snapshot.dimensions ||
            queryVector.isEmpty() ||
            queryVector.any { !it.isFinite() } ||
            queryVector.all { it == 0f }
        ) {
            return keywordFallback(query, VectorMemoryContextResult.Reason.INVALID_QUERY_VECTOR, excludedRecordIds)
        }

        val texts =
            try {
                textProvider.loadMemoryTexts()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return VectorMemoryContextResult.Unavailable(
                    VectorMemoryContextResult.Reason.SOURCE_TEXT_UNAVAILABLE,
                )
            }
        val salienceBoosts =
            salienceBoostOverride ?: runCatching { salienceBoostProvider?.invoke() }.getOrNull().orEmpty()
        val searchStart = System.nanoTime()
        val retrieved =
            try {
                VectorMemoryRetriever.retrieve(
                    snapshot = snapshot,
                    queryVector = queryVector,
                    texts = texts,
                    limit = resultLimit,
                    minimumScore = minimumScore,
                    maxCharacters = maxCharacters,
                    queryText = query.takeIf(String::isNotBlank),
                    vectorWeight = vectorRrfWeight,
                    keywordWeight = keywordRrfWeight,
                    delta = activeDelta,
                    mmrLambda = mmrLambda,
                    salienceBoostById = salienceBoosts,
                    excludedRecordIds = excludedRecordIds,
                    minimumKeywordCoverage = minimumKeywordCoverage,
                )
            } catch (_: IllegalArgumentException) {
                return VectorMemoryContextResult.Unavailable(
                    VectorMemoryContextResult.Reason.SOURCE_TEXT_UNAVAILABLE,
                )
            }
        val searchMs = (System.nanoTime() - searchStart) / NANOS_PER_MILLI
        val vectorHits = retrieved.count { it.source == MemoryRetrievalSource.VECTOR }
        val keywordHits = retrieved.count { it.source == MemoryRetrievalSource.KEYWORD }
        val hybridHits = retrieved.count { it.source == MemoryRetrievalSource.HYBRID }
        val taskLabel =
            when {
                hasVectorOverride -> "multimodal"
                usedQaTask -> "qa"
                else -> "retrieval"
            }
        runCatching {
            onDiagnostic(
                "memory.retrieval.completed",
                "kernel=${NativeVectorKernel.activeBackendLabel()}; " +
                    "task=$taskLabel; " +
                    "dims=${snapshot.dimensions}; base=${snapshot.records.size}; " +
                    "delta=${activeDelta?.upserts?.size ?: 0}; " +
                    "embedMs=$embedMs; searchMs=$searchMs; " +
                    "hits=${retrieved.size}; vector=$vectorHits; keyword=$keywordHits; hybrid=$hybridHits; degraded=none",
            )
        }
        return if (retrieved.isEmpty()) {
            VectorMemoryContextResult.NoRelevantMemories
        } else {
            VectorMemoryContextResult.Ready(retrieved)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun keywordFallback(
        query: String,
        reason: VectorMemoryContextResult.Reason,
        excludedRecordIds: Set<String>,
    ): VectorMemoryContextResult {
        val fallbackStart = System.nanoTime()
        val minCoverage = minimumKeywordCoverage
        val outcome =
            try {
                val texts = textProvider.loadMemoryTexts()
                VectorMemoryRetriever.retrieveKeywordOnlyDetailed(
                    texts = texts,
                    queryText = query,
                    limit = resultLimit,
                    maxCharacters = maxCharacters,
                    excludedRecordIds = excludedRecordIds,
                    minimumKeywordCoverage = minCoverage,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return VectorMemoryContextResult.Unavailable(reason)
            }
        val retrieved = outcome.memories
        val fallbackMs = (System.nanoTime() - fallbackStart) / NANOS_PER_MILLI
        val coverageSummary =
            if (outcome.minCoverage != null && outcome.maxCoverage != null) {
                "; minKwCoverage=${"%.3f".format(outcome.minCoverage)}; " +
                    "maxKwCoverage=${"%.3f".format(outcome.maxCoverage)}"
            } else {
                ""
            }
        runCatching {
            onDiagnostic(
                "memory.retrieval.degraded",
                "reason=$reason; hits=${retrieved.size}; minThreshold=${"%.2f".format(minCoverage)}$coverageSummary; " +
                    "searchMs=$fallbackMs; kernel=${NativeVectorKernel.activeBackendLabel()}",
            )
        }
        return if (retrieved.isEmpty()) {
            VectorMemoryContextResult.Unavailable(reason)
        } else {
            VectorMemoryContextResult.Ready(retrieved, degradedReason = reason)
        }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val MIN_RAW_SALIENCE = 1.0
        private const val SALIENCE_RANGE = 4.5
        private const val MAX_EXTRA_BOOST = 0.25
        private const val MILLIS_PER_DAY = 86_400_000.0
        private const val RECENT_HALF_LIFE_DAYS = 3.0
        private const val RECENT_EXTRA_BOOST = 0.20
        private const val HISTORICAL_AGE_DAYS = 7.0
        private const val HISTORICAL_EXTRA_BOOST = 0.15

        fun buildSalienceBoosts(
            memories: List<EffectiveMemory>,
            nowEpochMillis: Long = System.currentTimeMillis(),
        ): Map<String, Double> =
            buildRetrievalBoosts(
                memories = memories,
                temporalIntent = MemoryTemporalIntent.NEUTRAL,
                nowEpochMillis = nowEpochMillis,
            )

        /**
         * Combines [MemorySalienceScorer] with [temporalIntent] into gentle `[1.0, 1.45]` RRF
         * multipliers keyed by `fact:<factId>`.
         */
        fun buildRetrievalBoosts(
            memories: List<EffectiveMemory>,
            temporalIntent: MemoryTemporalIntent,
            nowEpochMillis: Long = System.currentTimeMillis(),
        ): Map<String, Double> {
            if (memories.isEmpty()) return emptyMap()
            val boosts = HashMap<String, Double>(memories.size)
            for (memory in memories) {
                if (!memory.isCurrent) continue
                val raw = MemorySalienceScorer.score(memory, nowEpochMillis)
                val normalized = ((raw - MIN_RAW_SALIENCE) / SALIENCE_RANGE).coerceIn(0.0, 1.0)
                val effectiveTime = memory.updatedAtEpochMillis ?: memory.observedAtEpochMillis
                val ageDays = ((nowEpochMillis - effectiveTime).coerceAtLeast(0L)).toDouble() / MILLIS_PER_DAY
                val temporalBonus =
                    when (temporalIntent) {
                        MemoryTemporalIntent.NEUTRAL -> 0.0
                        MemoryTemporalIntent.RECENT ->
                            RECENT_EXTRA_BOOST / (1.0 + ageDays / RECENT_HALF_LIFE_DAYS)
                        MemoryTemporalIntent.HISTORICAL ->
                            if (ageDays >= HISTORICAL_AGE_DAYS) HISTORICAL_EXTRA_BOOST else 0.0
                    }
                boosts[MemoryProjection.factRecordId(memory.factId)] =
                    1.0 + normalized * MAX_EXTRA_BOOST + temporalBonus
            }
            return boosts
        }
    }
}
