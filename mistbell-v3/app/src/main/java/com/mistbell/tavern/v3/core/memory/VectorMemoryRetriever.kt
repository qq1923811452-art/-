@file:Suppress(
    "CyclomaticComplexMethod",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.core.memory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.math.sqrt

/** Text stored separately from the vector snapshot; the content hash binds text to its vector. */
data class MemoryTextRecord(
    val id: String,
    val text: String,
) {
    init {
        require(id.isNotBlank()) { "Memory text ID must not be blank." }
        require(text.isNotBlank()) { "Memory text must not be blank." }
    }

    /** Hashed once per record; retrieval reads this property several times per query. */
    val sourceTextSha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) { sha256Text(text) }
}

enum class MemoryRetrievalSource {
    VECTOR,
    KEYWORD,
    HYBRID,
}

/** A memory passage selected for prompt injection, ordered by descending fused relevance. */
data class RetrievedMemory(
    val id: String,
    val text: String,
    val similarity: Double,
    val source: MemoryRetrievalSource = MemoryRetrievalSource.VECTOR,
)

private data class RankedCandidate(
    val source: MemoryTextRecord,
    val similarity: Double,
    var rrfScore: Double = 0.0,
    var hasVectorMatch: Boolean = false,
    var hasKeywordMatch: Boolean = false,
    var vectorId: String? = null,
)

/** Unified vector handle across Base snapshot and Delta overlay for exact MMR pairwise cosine. */
private sealed interface OverlayVectorRef {
    data class BaseIndex(val index: Int) : OverlayVectorRef

    data class DirectVector(val values: FloatArray, val norm: Double) : OverlayVectorRef
}

/**
 * Joins vector search hits to their source text using SHA-256, never by vector ID alone.
 * This prevents stale vectors from injecting text that has changed since embedding.
 *
 * Optimizations:
 * - Dynamic vector candidate pool (`minOf(100, maxOf(limit * 4, 24))`) instead of fixed 100.
 * - Cached BM25 inverted index ([CachedKeywordIndex]) replacing O(N) per-query regex scans.
 * - Optional Base + Delta merged vector search with Delta-first overlay MMR reranking.
 * - Thresholded MMR diversity reranking + optional salience boost.
 */
@Suppress("TooManyFunctions")
object VectorMemoryRetriever {
    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LongParameterList",
        "LoopWithTooManyJumpStatements",
        "NestedBlockDepth",
        "ReturnCount",
    )
    fun retrieve(
        snapshot: VectorSnapshot,
        queryVector: List<Float>,
        texts: List<MemoryTextRecord>,
        limit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
        minimumScore: Double = VectorSimilaritySearch.DEFAULT_MINIMUM_SCORE,
        maxCharacters: Int = DEFAULT_MAX_CHARACTERS,
        queryText: String? = null,
        rrfConstant: Int = DEFAULT_RRF_CONSTANT,
        vectorWeight: Double = DEFAULT_VECTOR_WEIGHT,
        keywordWeight: Double = DEFAULT_KEYWORD_WEIGHT,
        delta: VectorDeltaSegment? = null,
        mmrLambda: Double = DEFAULT_MMR_LAMBDA,
        salienceBoostById: Map<String, Double> = emptyMap(),
        excludedRecordIds: Set<String> = emptySet(),
        minimumKeywordCoverage: Double = DEFAULT_MIN_KEYWORD_COVERAGE,
    ): List<RetrievedMemory> {
        require(rrfConstant in 1..MAX_RRF_CONSTANT) { "RRF constant must be between 1 and $MAX_RRF_CONSTANT." }
        require(vectorWeight.isFinite() && vectorWeight > 0.0) { "Vector RRF weight must be finite and positive." }
        require(keywordWeight.isFinite() && keywordWeight > 0.0) { "Keyword RRF weight must be finite and positive." }
        require(maxCharacters in 1..MAX_CHARACTERS) {
            "Memory character budget must be between 1 and $MAX_CHARACTERS."
        }
        require(limit >= 1) { "Result limit must be at least 1." }
        require(mmrLambda.isFinite() && mmrLambda in 0.0..1.0) {
            "MMR lambda must be finite and between 0.0 and 1.0."
        }
        require(minimumKeywordCoverage.isFinite() && minimumKeywordCoverage in 0.0..1.0) {
            "Minimum keyword coverage must be finite and between 0.0 and 1.0."
        }

        val keywordIndex = CachedKeywordIndex.getOrBuild(texts)
        val textByHash = keywordIndex.textByHash
        val candidateLimit =
            minOf(
                VectorSimilaritySearch.MAX_RESULT_LIMIT,
                maxOf(limit * CANDIDATE_EXPANSION_FACTOR, MIN_CANDIDATE_POOL) + excludedRecordIds.size,
            )

        val candidatesByHash = linkedMapOf<String, RankedCandidate>()
        val vectorHits =
            if (delta != null && !delta.isEmpty) {
                VectorSimilaritySearch.searchMerged(
                    base = snapshot,
                    delta = delta,
                    query = queryVector,
                    limit = candidateLimit,
                    minimumScore = minimumScore,
                )
            } else {
                VectorSimilaritySearch.search(
                    snapshot = snapshot,
                    query = queryVector,
                    limit = candidateLimit,
                    minimumScore = minimumScore,
                )
            }
        var vectorRank = 0
        val seenVectorHashes = mutableSetOf<String>()
        for (hit in vectorHits) {
            if (!seenVectorHashes.add(hit.sourceTextSha256)) continue
            val source = textByHash[hit.sourceTextSha256] ?: continue
            vectorRank++
            val candidate =
                candidatesByHash.getOrPut(hit.sourceTextSha256) {
                    RankedCandidate(source, hit.score, vectorId = hit.id)
                }
            candidate.hasVectorMatch = true
            candidate.vectorId = candidate.vectorId ?: hit.id
            candidate.rrfScore += vectorWeight / (rrfConstant + vectorRank)
        }

        if (!queryText.isNullOrBlank()) {
            val bm25Hits = keywordIndex.search(queryText, limit = candidateLimit)
            val seenKeywordHashes = mutableSetOf<String>()
            var keywordRank = 0
            for (hit in bm25Hits) {
                val hash = hit.record.sourceTextSha256
                if (!seenKeywordHashes.add(hash)) continue
                val source = textByHash[hash] ?: continue
                val existing = candidatesByHash[hash]
                if (existing == null && !passesKeywordGate(hit, minimumKeywordCoverage)) continue
                keywordRank++
                val candidate =
                    existing ?: RankedCandidate(source, similarity = 0.0).also {
                        candidatesByHash[hash] = it
                    }
                candidate.hasKeywordMatch = true
                candidate.rrfScore += keywordWeight / (rrfConstant + keywordRank)
            }
        }

        if (salienceBoostById.isNotEmpty()) {
            for (candidate in candidatesByHash.values) {
                val boost = salienceBoostById[candidate.source.id] ?: continue
                if (boost.isFinite()) {
                    candidate.rrfScore *= boost.coerceIn(MIN_SALIENCE_MULTIPLIER, MAX_SALIENCE_MULTIPLIER)
                }
            }
        }

        val excludedHashes =
            if (excludedRecordIds.isEmpty()) {
                emptySet()
            } else {
                texts
                    .asSequence()
                    .filter { it.id in excludedRecordIds }
                    .mapTo(HashSet()) { it.sourceTextSha256 }
            }
        val orderedPool =
            candidatesByHash.values
                .sortedWith(compareByDescending<RankedCandidate> { it.rrfScore }.thenBy { it.source.id })
        val eligiblePool = mutableListOf<Pair<RankedCandidate, String>>()
        val seenSceneGroups = mutableSetOf<String>()
        for (candidate in orderedPool) {
            if (excludedRecordIds.isNotEmpty() &&
                (candidate.source.id in excludedRecordIds || candidate.source.sourceTextSha256 in excludedHashes)
            ) {
                continue
            }
            val sceneGroup = sceneGroupKey(candidate.source)
            if (sceneGroup != null && !seenSceneGroups.add(sceneGroup)) continue
            val normalizedText = candidate.source.text.trim()
            if (normalizedText.isEmpty()) continue
            val selectedSourceText = if (sceneGroup != null) compactSceneText(normalizedText) else normalizedText
            eligiblePool += candidate to selectedSourceText
            if (eligiblePool.size >= candidateLimit) break
        }
        if (eligiblePool.isEmpty()) return emptyList()

        val overlayVectors =
            if (mmrLambda < 1.0 && eligiblePool.size > 1) {
                buildOverlayVectorLookup(snapshot, delta, eligiblePool)
            } else {
                emptyMap()
            }

        val maxRrf = eligiblePool.first().first.rrfScore.coerceAtLeast(1e-12)
        val remainingIndices = eligiblePool.indices.toMutableList()
        val chosenIndices = mutableListOf<Int>()
        val result = mutableListOf<RetrievedMemory>()
        var usedCharacters = 0

        while (remainingIndices.isNotEmpty() && result.size < limit) {
            val pickPosition =
                if (chosenIndices.isEmpty() || mmrLambda >= 1.0) {
                    0
                } else {
                    selectNextMmrPosition(
                        eligiblePool = eligiblePool,
                        remainingIndices = remainingIndices,
                        chosenIndices = chosenIndices,
                        maxRrf = maxRrf,
                        mmrLambda = mmrLambda,
                        snapshot = snapshot,
                        overlayVectors = overlayVectors,
                    )
                }
            val poolIndex = remainingIndices.removeAt(pickPosition)
            val (candidate, selectedSourceText) = eligiblePool[poolIndex]
            val remainingBudget = maxCharacters - usedCharacters
            if (remainingBudget <= 0) break
            val end = safeTruncationEnd(selectedSourceText, remainingBudget)
            if (end <= 0) continue
            val selectedText = selectedSourceText.substring(0, end)
            val source =
                when {
                    candidate.hasVectorMatch && candidate.hasKeywordMatch -> MemoryRetrievalSource.HYBRID
                    candidate.hasKeywordMatch -> MemoryRetrievalSource.KEYWORD
                    else -> MemoryRetrievalSource.VECTOR
                }
            result +=
                RetrievedMemory(
                    id = candidate.source.id,
                    text = selectedText,
                    similarity = candidate.similarity,
                    source = source,
                )
            chosenIndices += poolIndex
            usedCharacters += selectedText.length
        }
        return result
    }

    /**
     * Pure BM25 keyword fallback for callers without a usable vector snapshot or query vector.
     *
     * Similarity stays 0.0 because no vector search ran. Pass [minimumKeywordCoverage] > 0.0 on
     * degraded paths so weak 1-bigram noise is filtered out instead of polluting prompt context.
     */
    @Suppress("LongParameterList")
    fun retrieveKeywordOnly(
        texts: List<MemoryTextRecord>,
        queryText: String,
        limit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
        maxCharacters: Int = DEFAULT_MAX_CHARACTERS,
        excludedRecordIds: Set<String> = emptySet(),
        minimumKeywordCoverage: Double = 0.0,
    ): List<RetrievedMemory> =
        retrieveKeywordOnlyDetailed(
            texts = texts,
            queryText = queryText,
            limit = limit,
            maxCharacters = maxCharacters,
            excludedRecordIds = excludedRecordIds,
            minimumKeywordCoverage = minimumKeywordCoverage,
        ).memories

    internal data class KeywordFallbackOutcome(
        val memories: List<RetrievedMemory>,
        val minCoverage: Double?,
        val maxCoverage: Double?,
    )

    @Suppress("LongParameterList")
    internal fun retrieveKeywordOnlyDetailed(
        texts: List<MemoryTextRecord>,
        queryText: String,
        limit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
        maxCharacters: Int = DEFAULT_MAX_CHARACTERS,
        excludedRecordIds: Set<String> = emptySet(),
        minimumKeywordCoverage: Double = 0.0,
    ): KeywordFallbackOutcome {
        require(maxCharacters in 1..MAX_CHARACTERS) {
            "Memory character budget must be between 1 and $MAX_CHARACTERS."
        }
        require(limit >= 1) { "Result limit must be at least 1." }
        require(minimumKeywordCoverage.isFinite() && minimumKeywordCoverage in 0.0..1.0) {
            "Minimum keyword coverage must be finite and between 0.0 and 1.0."
        }
        val keywordIndex = CachedKeywordIndex.getOrBuild(texts)
        if (texts.isEmpty() || queryText.isBlank()) {
            return KeywordFallbackOutcome(emptyList(), null, null)
        }
        val candidateLimit =
            minOf(
                VectorSimilaritySearch.MAX_RESULT_LIMIT,
                maxOf(limit * CANDIDATE_EXPANSION_FACTOR, MIN_CANDIDATE_POOL) + excludedRecordIds.size,
            )
        val excludedHashes =
            if (excludedRecordIds.isEmpty()) {
                emptySet()
            } else {
                texts
                    .asSequence()
                    .filter { it.id in excludedRecordIds }
                    .mapTo(HashSet()) { it.sourceTextSha256 }
            }
        val ranked = keywordIndex.search(queryText, limit = candidateLimit)
        return buildKeywordResults(
            ranked = ranked,
            limit = limit,
            maxCharacters = maxCharacters,
            excludedRecordIds = excludedRecordIds,
            excludedHashes = excludedHashes,
            minimumKeywordCoverage = minimumKeywordCoverage,
        )
    }

    @Suppress("LongParameterList", "NestedBlockDepth")
    private fun selectNextMmrPosition(
        eligiblePool: List<Pair<RankedCandidate, String>>,
        remainingIndices: List<Int>,
        chosenIndices: List<Int>,
        maxRrf: Double,
        mmrLambda: Double,
        snapshot: VectorSnapshot,
        overlayVectors: Map<String, OverlayVectorRef>,
    ): Int {
        var bestPos = 0
        var bestMmr = Double.NEGATIVE_INFINITY
        for (pos in remainingIndices.indices) {
            val poolIndex = remainingIndices[pos]
            val (candidate, candidateText) = eligiblePool[poolIndex]
            val candidateRef = overlayVectors[candidateLookupKey(candidate)]
            val normRel = (candidate.rrfScore / maxRrf).coerceIn(0.0, 1.0)
            var maxSim = 0.0
            for (chosenPoolIdx in chosenIndices) {
                val (chosen, chosenText) = eligiblePool[chosenPoolIdx]
                val chosenRef = overlayVectors[candidateLookupKey(chosen)]
                val sim =
                    if (candidateRef != null && chosenRef != null) {
                        overlayCosine(snapshot, candidateRef, chosenRef)
                    } else {
                        KeywordInvertedIndex.lexicalCosine(candidateText, chosenText)
                    }
                if (sim > maxSim) maxSim = sim
            }
            val excessRedundancy =
                ((maxSim - MMR_REDUNDANCY_THRESHOLD) / (1.0 - MMR_REDUNDANCY_THRESHOLD)).coerceIn(0.0, 1.0)
            val mmrScore = mmrLambda * normRel - (1.0 - mmrLambda) * excessRedundancy
            if (mmrScore > bestMmr) {
                bestMmr = mmrScore
                bestPos = pos
            }
        }
        return bestPos
    }

    private fun candidateLookupKey(candidate: RankedCandidate): String = candidate.vectorId ?: candidate.source.id

    /**
     * Builds a Delta-first overlay vector lookup for all MMR candidates:
     * 1. Resolves matching vectors from [delta] first (so updated/newly inserted Delta records
     *    never fall back to stale Base vectors or lexical-only similarity).
     * 2. Resolves remaining unshadowed IDs from [snapshot], verifying SHA-256 equality. Uses a
     *    linear scan for small snapshots (`<= 4,096`) and O(K log N) binary search for large
     *    sorted snapshots (`> 4,096`) so exact vector MMR stays fast even at 100k scale.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ReturnCount")
    private fun buildOverlayVectorLookup(
        snapshot: VectorSnapshot,
        delta: VectorDeltaSegment?,
        eligiblePool: List<Pair<RankedCandidate, String>>,
    ): Map<String, OverlayVectorRef> {
        val expectedHashById = HashMap<String, String>(eligiblePool.size)
        for ((candidate, _) in eligiblePool) {
            expectedHashById[candidateLookupKey(candidate)] = candidate.source.sourceTextSha256
        }
        if (expectedHashById.isEmpty()) return emptyMap()

        val result = HashMap<String, OverlayVectorRef>(expectedHashById.size)

        // Step 1: Delta takes strict precedence over Base.
        if (delta != null && delta.upserts.isNotEmpty() && delta.dimensions == snapshot.dimensions) {
            for (record in delta.upserts) {
                val expectedSha = expectedHashById[record.id] ?: continue
                if (record.sourceTextSha256 != expectedSha) continue
                val materialized = materializeDirectVector(record.values, snapshot.dimensions) ?: continue
                result[record.id] = materialized
            }
        }

        val shadowedBaseIds = delta?.shadowedBaseIds().orEmpty()
        val remainingIds =
            expectedHashById.keys.filterTo(HashSet()) { id ->
                id !in result && id !in shadowedBaseIds
            }
        if (remainingIds.isEmpty()) return result

        // Step 2: Resolve remaining unshadowed IDs from Base snapshot.
        val col = snapshot.columnarIndex
        val totalCount = col?.count ?: snapshot.records.size
        if (totalCount == 0) return result

        if (totalCount <= EXACT_MMR_LINEAR_MAX_RECORDS) {
            for (i in 0 until totalCount) {
                val id = col?.idAt(i) ?: snapshot.records[i].id
                if (id !in remainingIds) continue
                val sha = col?.sourceTextSha256At(i) ?: snapshot.records[i].sourceTextSha256
                if (sha == expectedHashById[id]) {
                    result[id] = OverlayVectorRef.BaseIndex(i)
                    remainingIds.remove(id)
                    if (remainingIds.isEmpty()) break
                }
            }
        } else {
            for (targetId in remainingIds) {
                val idx = binarySearchSnapshotId(snapshot, col, targetId)
                if (idx >= 0) {
                    val sha = col?.sourceTextSha256At(idx) ?: snapshot.records[idx].sourceTextSha256
                    if (sha == expectedHashById[targetId]) {
                        result[targetId] = OverlayVectorRef.BaseIndex(idx)
                    }
                }
            }
        }
        return result
    }

    private fun binarySearchSnapshotId(
        snapshot: VectorSnapshot,
        col: ColumnarVectorIndex?,
        targetId: String,
    ): Int {
        var low = 0
        var high = (col?.count ?: snapshot.records.size) - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midId = col?.idAt(mid) ?: snapshot.records[mid].id
            val cmp = midId.compareTo(targetId)
            when {
                cmp < 0 -> low = mid + 1
                cmp > 0 -> high = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun materializeDirectVector(
        values: List<Float>,
        dimensions: Int,
    ): OverlayVectorRef.DirectVector? {
        if (values.size != dimensions) return null
        val floats = FloatArray(dimensions)
        if (values is FloatVectorView) {
            values.fillInto(floats)
        } else {
            for (i in 0 until dimensions) floats[i] = values[i]
        }
        var normSq = 0.0
        for (v in floats) {
            if (!v.isFinite()) return null
            normSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(normSq)
        return if (norm > 0.0) OverlayVectorRef.DirectVector(floats, norm) else null
    }

    private fun overlayCosine(
        snapshot: VectorSnapshot,
        left: OverlayVectorRef,
        right: OverlayVectorRef,
    ): Double =
        when {
            left is OverlayVectorRef.BaseIndex && right is OverlayVectorRef.BaseIndex ->
                VectorSimilaritySearch.pairwiseCosine(snapshot, left.index, right.index)
            left is OverlayVectorRef.DirectVector && right is OverlayVectorRef.DirectVector ->
                directPairwiseCosine(left, right)
            left is OverlayVectorRef.BaseIndex && right is OverlayVectorRef.DirectVector ->
                baseToDirectCosine(snapshot, left.index, right)
            left is OverlayVectorRef.DirectVector && right is OverlayVectorRef.BaseIndex ->
                baseToDirectCosine(snapshot, right.index, left)
            else -> 0.0
        }

    private fun directPairwiseCosine(
        a: OverlayVectorRef.DirectVector,
        b: OverlayVectorRef.DirectVector,
    ): Double {
        if (a.norm == 0.0 || b.norm == 0.0 || a.values.size != b.values.size) return 0.0
        var dot = 0.0
        for (i in a.values.indices) {
            dot += a.values[i].toDouble() * b.values[i].toDouble()
        }
        return (dot / (a.norm * b.norm)).coerceIn(-1.0, 1.0)
    }

    private fun baseToDirectCosine(
        snapshot: VectorSnapshot,
        baseIndex: Int,
        direct: OverlayVectorRef.DirectVector,
    ): Double {
        if (direct.norm == 0.0) return 0.0
        val col = snapshot.columnarIndex
        if (col != null) {
            val score = col.fullCosine(baseIndex, direct.values, direct.norm)
            return if (score.isNaN()) 0.0 else score
        }
        val baseNorm = snapshot.norms[baseIndex]
        if (baseNorm == 0.0) return 0.0
        val baseValues = snapshot.records[baseIndex].values
        var dot = 0.0
        for (i in direct.values.indices) {
            dot += baseValues[i].toDouble() * direct.values[i].toDouble()
        }
        return (dot / (baseNorm * direct.norm)).coerceIn(-1.0, 1.0)
    }

    @Suppress("ComplexCondition", "LongParameterList", "LoopWithTooManyJumpStatements")
    private fun buildKeywordResults(
        ranked: List<Bm25Hit>,
        limit: Int,
        maxCharacters: Int,
        excludedRecordIds: Set<String> = emptySet(),
        excludedHashes: Set<String> = emptySet(),
        minimumKeywordCoverage: Double = 0.0,
    ): KeywordFallbackOutcome {
        var usedCharacters = 0
        val result = mutableListOf<RetrievedMemory>()
        val selectedCoverages = mutableListOf<Double>()
        val seenHashes = mutableSetOf<String>()
        val seenSceneGroups = mutableSetOf<String>()
        for (hit in ranked) {
            if (result.size >= limit) break
            if (!passesKeywordGate(hit, minimumKeywordCoverage)) continue
            val record = hit.record
            if (excludedRecordIds.isNotEmpty() &&
                (record.id in excludedRecordIds || record.sourceTextSha256 in excludedHashes)
            ) {
                continue
            }
            val selectedSourceText = keywordCandidateText(record, seenHashes, seenSceneGroups) ?: continue
            val remaining = maxCharacters - usedCharacters
            if (remaining <= 0) break
            val end = safeTruncationEnd(selectedSourceText, remaining)
            if (end <= 0) continue
            val selectedText = selectedSourceText.substring(0, end)
            result +=
                RetrievedMemory(
                    id = record.id,
                    text = selectedText,
                    similarity = 0.0,
                    source = MemoryRetrievalSource.KEYWORD,
                )
            selectedCoverages += hit.idfCoverage
            usedCharacters += selectedText.length
        }
        return KeywordFallbackOutcome(
            memories = result,
            minCoverage = selectedCoverages.minOrNull(),
            maxCoverage = selectedCoverages.maxOrNull(),
        )
    }

    private fun passesKeywordGate(
        hit: Bm25Hit,
        minimumKeywordCoverage: Double,
    ): Boolean {
        if (minimumKeywordCoverage <= 0.0) return true
        if (hit.idfCoverage < minimumKeywordCoverage) return false
        return !(
            hit.queryTermCount >= MIN_MULTI_TERM_QUERY_SIZE &&
                hit.matchedTerms < 2 &&
                hit.idfCoverage < SINGLE_TERM_OVERRIDE_COVERAGE
        )
    }

    private fun keywordCandidateText(
        record: MemoryTextRecord,
        seenHashes: MutableSet<String>,
        seenSceneGroups: MutableSet<String>,
    ): String? =
        if (!seenHashes.add(record.sourceTextSha256)) {
            null
        } else {
            val sceneGroup = sceneGroupKey(record)
            val sceneAllowed = sceneGroup == null || seenSceneGroups.add(sceneGroup)
            val normalizedText = record.text.trim()
            when {
                !sceneAllowed || normalizedText.isEmpty() -> null
                sceneGroup != null -> compactSceneText(normalizedText)
                else -> normalizedText
            }
        }

    private fun sceneGroupKey(record: MemoryTextRecord): String? =
        if (record.id.startsWith(SCENE_ID_PREFIX)) {
            record.id.substringBeforeLast(SCENE_CHUNK_MARKER, record.id)
        } else {
            null
        }

    /** Keep both the scene summary and the matched fragment body within a bounded per-scene cap. */
    private fun compactSceneText(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length <= MAX_SCENE_INJECT_CHARS) return trimmed
        val end = safeTruncationEnd(trimmed, MAX_SCENE_INJECT_CHARS)
        return trimmed.substring(0, end).trim()
    }

    /** Never leave half of a UTF-16 surrogate pair at the truncation boundary. */
    private fun safeTruncationEnd(
        text: String,
        budget: Int,
    ): Int {
        val proposedEnd = minOf(text.length, budget)
        return if (proposedEnd in 1 until text.length && Character.isHighSurrogate(text[proposedEnd - 1])) {
            proposedEnd - 1
        } else {
            proposedEnd
        }
    }

    internal fun keywordScanPrefix(text: String): String = KeywordInvertedIndex.keywordScanPrefix(text)

    const val DEFAULT_MAX_CHARACTERS = 6_000
    const val MAX_CHARACTERS = 100_000
    const val DEFAULT_RRF_CONSTANT = 60
    const val MAX_RRF_CONSTANT = 1_000
    const val DEFAULT_VECTOR_WEIGHT = 1.0

    /** Keeps hybrid matches above vector-only rank 1 while preventing 1-bigram keyword noise from beating strong vector hits. */
    const val DEFAULT_KEYWORD_WEIGHT = 0.5
    const val DEFAULT_MMR_LAMBDA = 0.85
    const val DEFAULT_MIN_KEYWORD_COVERAGE = 0.25
    const val MAX_KEYWORD_QUERY_TERMS = KeywordInvertedIndex.MAX_KEYWORD_QUERY_TERMS
    const val MAX_KEYWORD_SCAN_CHARACTERS = KeywordInvertedIndex.MAX_KEYWORD_SCAN_CHARACTERS

    private const val CANDIDATE_EXPANSION_FACTOR = 4
    private const val MIN_CANDIDATE_POOL = 24
    private const val MMR_REDUNDANCY_THRESHOLD = 0.78
    private const val EXACT_MMR_LINEAR_MAX_RECORDS = 4_096
    private const val MIN_SALIENCE_MULTIPLIER = 0.5
    private const val MAX_SALIENCE_MULTIPLIER = 1.5
    private const val MIN_MULTI_TERM_QUERY_SIZE = 3
    private const val SINGLE_TERM_OVERRIDE_COVERAGE = 0.50
    private const val SCENE_ID_PREFIX = "scene:"
    private const val SCENE_CHUNK_MARKER = ":chunk:"
    private const val MAX_SCENE_INJECT_CHARS = 520
}

private fun sha256Text(text: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }
