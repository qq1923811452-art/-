@file:Suppress("CyclomaticComplexMethod", "MagicNumber")

package com.mistbell.tavern.v3.core.memory

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sqrt

/** A semantic match with cosine similarity in the inclusive range [-1.0, 1.0]. */
data class VectorSearchHit(
    val id: String,
    val score: Double,
    val sourceTextSha256: String,
    val createdAtEpochMillis: Long,
)

/**
 * Deterministic in-memory nearest-neighbour search over a validated snapshot.
 *
 * Scoring paths:
 * - V3 columnar snapshots (zero-copy ARM64 NEON SDOT via [NativeVectorKernel] when available,
 *   transparent pure-Kotlin fallback on JVM tests / non-NDK builds):
 *   - 256d (129..256d): contiguous 128d int8 x int8 coarse scan -> exact dual-scale refine.
 *   - 512d / 768d (>256d): exact full-dimension dual-scale int8 x int8 scan -> exact refine.
 *   - Small snapshots / <=128d / negative threshold: exact dual-scale scan.
 * - Legacy V2 byte-quantized snapshots: scale-invariant byte-space cosine.
 * - Legacy V1 float32 snapshots: dequantizing float32 cosine.
 */
@Suppress("TooManyFunctions")
object VectorSimilaritySearch {
    fun search(
        snapshot: VectorSnapshot,
        query: List<Float>,
        limit: Int = DEFAULT_RESULT_LIMIT,
        minimumScore: Double = DEFAULT_MINIMUM_SCORE,
    ): List<VectorSearchHit> =
        searchInternal(
            snapshot = snapshot,
            query = query,
            limit = limit,
            minimumScore = minimumScore,
            excludedIds = emptySet(),
        )

    @Suppress("ReturnCount")
    fun searchMerged(
        base: VectorSnapshot?,
        delta: VectorDeltaSegment?,
        query: List<Float>,
        limit: Int = DEFAULT_RESULT_LIMIT,
        minimumScore: Double = DEFAULT_MINIMUM_SCORE,
    ): List<VectorSearchHit> {
        if (delta == null || delta.isEmpty) {
            return if (base == null) emptyList() else search(base, query, limit, minimumScore)
        }
        val baseHits =
            if (base != null && base.records.isNotEmpty()) {
                searchInternal(
                    snapshot = base,
                    query = query,
                    limit = limit,
                    minimumScore = minimumScore,
                    excludedIds = delta.shadowedBaseIds(),
                )
            } else {
                emptyList()
            }
        val deltaHits =
            if (delta.upserts.isNotEmpty()) {
                searchInternal(
                    snapshot = delta.asSnapshot(),
                    query = query,
                    limit = limit,
                    minimumScore = minimumScore,
                    excludedIds = emptySet(),
                )
            } else {
                emptyList()
            }
        if (baseHits.isEmpty()) return deltaHits
        if (deltaHits.isEmpty()) return baseHits
        return (baseHits + deltaHits)
            .sortedWith(BEST_FIRST)
            .take(limit)
    }

    @Suppress("ReturnCount")
    internal fun pairwiseCosine(
        snapshot: VectorSnapshot,
        indexA: Int,
        indexB: Int,
    ): Double {
        if (indexA == indexB) return 1.0
        val col = snapshot.columnarIndex
        if (col != null) return col.vectorCosine(indexA, indexB)
        val vecA = snapshot.records[indexA].values
        val vecB = snapshot.records[indexB].values
        val normA = snapshot.norms[indexA]
        val normB = snapshot.norms[indexB]
        if (normA == 0.0 || normB == 0.0) return 0.0
        var dot = 0.0
        for (i in 0 until snapshot.dimensions) {
            dot += vecA[i].toDouble() * vecB[i].toDouble()
        }
        return (dot / (normA * normB)).coerceIn(-1.0, 1.0)
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList", "LoopWithTooManyJumpStatements", "ReturnCount")
    private fun searchInternal(
        snapshot: VectorSnapshot,
        query: List<Float>,
        limit: Int,
        minimumScore: Double,
        excludedIds: Set<String>,
    ): List<VectorSearchHit> {
        require(query.size == snapshot.dimensions) {
            "Query vector dimension does not match the stored snapshot."
        }
        require(query.isNotEmpty() && query.all(Float::isFinite)) {
            "Query vector must contain finite values."
        }
        require(limit in 1..MAX_RESULT_LIMIT) {
            "Result limit must be between 1 and $MAX_RESULT_LIMIT."
        }
        require(minimumScore.isFinite() && minimumScore in -1.0..1.0) {
            "Minimum similarity must be finite and between -1 and 1."
        }

        val queryArray = query.toFloatArray()
        val queryNorm = norm(queryArray)
        require(queryNorm > 0.0) { "Query vector must not be a zero vector." }

        val columnar = snapshot.columnarIndex
        if (columnar != null) {
            return searchColumnar(columnar, queryArray, queryNorm, limit, minimumScore, excludedIds)
        }

        val scorer = Scorer(snapshot, queryArray, queryNorm)
        if (snapshot.dimensions > COARSE_DIMENSIONS && snapshot.records.size > COARSE_SHORTLIST_MIN &&
            minimumScore >= 0.0
        ) {
            val shortlist = coarseShortlistLegacy(snapshot, queryArray, limit + excludedIds.size)
            if (shortlist != null) {
                return refineShortlistLegacy(snapshot, scorer, shortlist, limit, minimumScore, excludedIds)
            }
        }

        val best = PriorityQueue(limit, WORST_FIRST)
        for (index in snapshot.records.indices) {
            val record = snapshot.records[index]
            if (excludedIds.isNotEmpty() && record.id in excludedIds) continue
            val score = scorer.score(index)
            if (score.isNaN() || score < minimumScore) continue
            offer(best, record, score, limit)
        }
        return best.sortedWith(BEST_FIRST).take(limit)
    }

    @Suppress("ComplexCondition", "CyclomaticComplexMethod", "LongParameterList", "LoopWithTooManyJumpStatements", "ReturnCount")
    private fun searchColumnar(
        col: ColumnarVectorIndex,
        query: FloatArray,
        queryNorm: Double,
        limit: Int,
        minimumScore: Double,
        excludedIds: Set<String>,
    ): List<VectorSearchHit> {
        if (col.count == 0) return emptyList()

        // Tier 1 (e.g. 256d): 128d covers 50% of dimensions -> contiguous 128d int8 x int8 coarse scan.
        if (minimumScore >= 0.0 &&
            col.dimensions in (COARSE_DIMENSIONS + 1)..MAX_COARSE_ELIGIBLE_DIMENSIONS &&
            col.count > COARSE_SHORTLIST_MIN
        ) {
            val shortlist = coarseInt8Shortlist(col, query, limit, excludedIds.size)
            if (shortlist != null) {
                return refineColumnarShortlist(col, query, queryNorm, shortlist, limit, minimumScore, excludedIds)
            }
        }

        // Tier 2 (512d / 768d): exact full-dimension dual-scale int8 x int8 scan (NEON SDOT when loaded).
        if (minimumScore >= 0.0 &&
            col.dimensions > MAX_COARSE_ELIGIBLE_DIMENSIONS &&
            col.count > COARSE_SHORTLIST_MIN
        ) {
            val shortlist = fullInt8Shortlist(col, query, queryNorm, limit, excludedIds.size)
            return refineColumnarShortlist(col, query, queryNorm, shortlist, limit, minimumScore, excludedIds)
        }

        // Tier 3: small snapshots, <=128d, or negative threshold -> exact dual-scale scan.
        val best = PriorityQueue(limit, WORST_FIRST)
        for (index in 0 until col.count) {
            val score = col.fullCosine(index, query, queryNorm)
            if (score.isNaN() || score < minimumScore) continue
            if (best.size >= limit && score < best.peek()!!.score) continue
            val id = col.idAt(index)
            if (excludedIds.isNotEmpty() && id in excludedIds) continue
            offerColumnar(best, col, index, id, score, limit)
        }
        return best.sortedWith(BEST_FIRST).take(limit)
    }

    @Suppress("ReturnCount")
    private fun coarseInt8Shortlist(
        col: ColumnarVectorIndex,
        query: FloatArray,
        limit: Int,
        excludedPadding: Int,
    ): IntArray? {
        val coarseDims = col.coarseDimensions
        var maxAbs = 0f
        for (i in 0 until coarseDims) {
            val v = abs(query[i])
            if (v > maxAbs) maxAbs = v
        }
        if (maxAbs == 0f) return null
        val qScale = maxAbs / 127f
        val qBytes = ByteArray(coarseDims)
        val qInt = IntArray(coarseDims)
        var qNormSq = 0L
        for (i in 0 until coarseDims) {
            val q = round(query[i] / qScale).toInt().coerceIn(-127, 127)
            qBytes[i] = q.toByte()
            qInt[i] = q
            qNormSq += q.toLong() * q.toLong()
        }
        val qNorm = sqrt(qNormSq.toDouble())
        if (qNorm == 0.0) return null

        val capacity = shortlistCapacityFor(col.count, limit, excludedPadding, minFloor = COARSE_SHORTLIST_MIN)
        NativeVectorKernel.coarseInt8Shortlist(col, qBytes, qNorm, capacity)?.let { return it }

        val best = PriorityQueue<CoarseIndexCandidate>(capacity, WORST_FIRST_INDEX)
        for (index in 0 until col.count) {
            val cNorm = col.coarseByteNormAt(index).toDouble()
            if (cNorm == 0.0) continue
            val dot = col.coarseByteDot(index, qInt)
            val score = (dot.toDouble() / (qNorm * cNorm)).coerceIn(-1.0, 1.0)
            if (best.size < capacity) {
                best.add(CoarseIndexCandidate(index, score))
            } else {
                val worst = best.peek()!!
                if (score > worst.score || (score == worst.score && index < worst.index)) {
                    best.poll()
                    best.add(CoarseIndexCandidate(index, score))
                }
            }
        }
        val result = IntArray(best.size)
        var pos = 0
        for (candidate in best) result[pos++] = candidate.index
        return result
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private fun fullInt8Shortlist(
        col: ColumnarVectorIndex,
        query: FloatArray,
        queryNorm: Double,
        limit: Int,
        excludedPadding: Int,
    ): IntArray {
        val coarseDims = col.coarseDimensions
        val tailDims = col.tailDimensions

        var cMax = 0f
        for (i in 0 until coarseDims) {
            val v = abs(query[i])
            if (v > cMax) cMax = v
        }
        val qCoarseScale = if (cMax == 0f) 0.0 else (cMax / 127f).toDouble()
        val qCoarseBytes = ByteArray(coarseDims)
        val qCoarseInt = IntArray(coarseDims)
        if (qCoarseScale > 0.0) {
            for (i in 0 until coarseDims) {
                val q = round(query[i] / qCoarseScale).toInt().coerceIn(-127, 127)
                qCoarseBytes[i] = q.toByte()
                qCoarseInt[i] = q
            }
        }

        var tMax = 0f
        for (j in 0 until tailDims) {
            val v = abs(query[coarseDims + j])
            if (v > tMax) tMax = v
        }
        val qTailScale = if (tMax == 0f) 0.0 else (tMax / 127f).toDouble()
        val qTailBytes = ByteArray(tailDims)
        val qTailInt = IntArray(tailDims)
        if (qTailScale > 0.0) {
            for (j in 0 until tailDims) {
                val q = round(query[coarseDims + j] / qTailScale).toInt().coerceIn(-127, 127)
                qTailBytes[j] = q.toByte()
                qTailInt[j] = q
            }
        }

        val capacity = shortlistCapacityFor(col.count, limit, excludedPadding, minFloor = 64)
        NativeVectorKernel.fullInt8Shortlist(
            col = col,
            queryCoarseBytes = qCoarseBytes,
            queryCoarseScale = qCoarseScale,
            queryTailBytes = qTailBytes,
            queryTailScale = qTailScale,
            queryNorm = queryNorm,
            capacity = capacity,
        )?.let { return it }

        val best = PriorityQueue<CoarseIndexCandidate>(capacity, WORST_FIRST_INDEX)
        for (index in 0 until col.count) {
            val fullNorm = col.fullNormAt(index)
            if (fullNorm == 0.0) continue
            val cDot = if (qCoarseScale > 0.0) col.coarseByteDot(index, qCoarseInt) else 0
            val tDot = if (qTailScale > 0.0) col.tailByteDot(index, qTailInt) else 0
            val dot =
                qCoarseScale * col.coarseScaleAt(index).toDouble() * cDot.toDouble() +
                    qTailScale * col.tailScaleAt(index).toDouble() * tDot.toDouble()
            val score = (dot / (queryNorm * fullNorm)).coerceIn(-1.0, 1.0)
            if (best.size < capacity) {
                best.add(CoarseIndexCandidate(index, score))
            } else {
                val worst = best.peek()!!
                if (score > worst.score || (score == worst.score && index < worst.index)) {
                    best.poll()
                    best.add(CoarseIndexCandidate(index, score))
                }
            }
        }
        val result = IntArray(best.size)
        var pos = 0
        for (candidate in best) result[pos++] = candidate.index
        return result
    }

    private fun shortlistCapacityFor(
        count: Int,
        limit: Int,
        excludedPadding: Int,
        minFloor: Int,
    ): Int {
        val scaleFloor =
            when {
                count >= 50_000 -> 512
                count >= 10_000 -> 256
                count >= 1_000 -> 128
                else -> minFloor
            }
        return minOf(
            count,
            maxOf(scaleFloor, limit * COARSE_SHORTLIST_MULTIPLIER) + excludedPadding,
        )
    }

    @Suppress("LongParameterList", "LoopWithTooManyJumpStatements")
    private fun refineColumnarShortlist(
        col: ColumnarVectorIndex,
        query: FloatArray,
        queryNorm: Double,
        shortlist: IntArray,
        limit: Int,
        minimumScore: Double,
        excludedIds: Set<String>,
    ): List<VectorSearchHit> {
        val refined = PriorityQueue(limit, WORST_FIRST)
        for (index in shortlist) {
            val score = col.fullCosine(index, query, queryNorm)
            if (score.isNaN() || score <= 0.0 || score < minimumScore) continue
            if (refined.size >= limit && score < refined.peek()!!.score) continue
            val id = col.idAt(index)
            if (excludedIds.isNotEmpty() && id in excludedIds) continue
            offerColumnar(refined, col, index, id, score, limit)
        }
        return refined.sortedWith(BEST_FIRST).take(limit)
    }

    @Suppress("LongParameterList")
    private fun offerColumnar(
        best: PriorityQueue<VectorSearchHit>,
        col: ColumnarVectorIndex,
        index: Int,
        id: String,
        score: Double,
        limit: Int,
    ) {
        if (best.size >= limit) {
            val worst = best.peek()!!
            if (score < worst.score || (score == worst.score && id >= worst.id)) return
            best.poll()
        }
        best.add(
            VectorSearchHit(
                id = id,
                score = score,
                sourceTextSha256 = col.sourceTextSha256At(index),
                createdAtEpochMillis = col.createdAtAt(index),
            ),
        )
    }

    @Suppress("LongParameterList", "LoopWithTooManyJumpStatements")
    private fun refineShortlistLegacy(
        snapshot: VectorSnapshot,
        scorer: Scorer,
        shortlist: IntArray,
        limit: Int,
        minimumScore: Double,
        excludedIds: Set<String>,
    ): List<VectorSearchHit> {
        val refined = PriorityQueue(limit, WORST_FIRST)
        for (index in shortlist) {
            val record = snapshot.records[index]
            if (excludedIds.isNotEmpty() && record.id in excludedIds) continue
            val score = scorer.score(index)
            if (score.isNaN() || score < minimumScore) continue
            offer(refined, record, score, limit)
        }
        return refined.sortedWith(BEST_FIRST).take(limit)
    }

    private fun coarseShortlistLegacy(
        snapshot: VectorSnapshot,
        query: FloatArray,
        limit: Int,
    ): IntArray? {
        val queryPrefixNorm = prefixNorm(query, COARSE_DIMENSIONS)
        if (queryPrefixNorm == 0.0) return null
        val capacity =
            minOf(
                snapshot.records.size,
                maxOf(COARSE_SHORTLIST_MIN, limit * COARSE_SHORTLIST_MULTIPLIER),
            )
        val best = PriorityQueue<CoarseCandidate>(capacity, WORST_FIRST_COARSE)
        snapshot.records.forEachIndexed { index, record ->
            val score = coarseScore(record.values, query, queryPrefixNorm)
            if (!score.isNaN()) {
                offerCoarse(best, CoarseCandidate(index, score, record.id), capacity)
            }
        }
        return best.sortedWith(BEST_FIRST_COARSE).map(CoarseCandidate::index).toIntArray()
    }

    private fun coarseScore(
        values: List<Float>,
        query: FloatArray,
        queryNorm: Double,
    ): Double =
        if (values is QuantizedVectorView && values.isQuantized) {
            val recordNorm = values.prefixByteNorm(COARSE_DIMENSIONS)
            if (recordNorm == 0.0) {
                Double.NaN
            } else {
                (values.dotPrefix(query, COARSE_DIMENSIONS) / (queryNorm * recordNorm)).coerceIn(-1.0, 1.0)
            }
        } else {
            var dot = 0.0
            var squared = 0.0
            for (index in 0 until COARSE_DIMENSIONS) {
                val value = values[index].toDouble()
                dot += value * query[index]
                squared += value * value
            }
            val recordNorm = sqrt(squared)
            if (recordNorm == 0.0) Double.NaN else (dot / (queryNorm * recordNorm)).coerceIn(-1.0, 1.0)
        }

    private fun offerCoarse(
        best: PriorityQueue<CoarseCandidate>,
        candidate: CoarseCandidate,
        capacity: Int,
    ) {
        if (best.size < capacity) {
            best.add(candidate)
        } else if (BEST_FIRST_COARSE.compare(candidate, best.peek()) < 0) {
            best.poll()
            best.add(candidate)
        }
    }

    private fun prefixNorm(
        query: FloatArray,
        dimensions: Int,
    ): Double {
        var squared = 0.0
        for (index in 0 until dimensions) {
            val value = query[index].toDouble()
            squared += value * value
        }
        return sqrt(squared)
    }

    private fun offer(
        best: PriorityQueue<VectorSearchHit>,
        record: StoredVector,
        score: Double,
        limit: Int,
    ) {
        val hit =
            VectorSearchHit(
                id = record.id,
                score = score,
                sourceTextSha256 = record.sourceTextSha256,
                createdAtEpochMillis = record.createdAtEpochMillis,
            )
        if (best.size < limit) {
            best.add(hit)
        } else if (BEST_FIRST.compare(hit, best.peek()) < 0) {
            best.poll()
            best.add(hit)
        }
    }

    private class Scorer(
        private val snapshot: VectorSnapshot,
        private val query: FloatArray,
        val queryNorm: Double,
    ) {
        private var legacyValues: FloatArray? = null
        private var legacyNorms: DoubleArray? = null

        fun score(index: Int): Double {
            val values = snapshot.records[index].values
            return if (values is QuantizedVectorView && values.isQuantized) {
                quantizedScore(values)
            } else {
                legacyScore(values, index)
            }
        }

        private fun quantizedScore(values: QuantizedVectorView): Double {
            val recordNorm = values.byteNorm()
            return if (recordNorm == 0.0) {
                Double.NaN
            } else {
                (values.dot(query) / (queryNorm * recordNorm)).coerceIn(-1.0, 1.0)
            }
        }

        private fun legacyScore(
            values: List<Float>,
            index: Int,
        ): Double {
            val scratch = legacyValues ?: FloatArray(snapshot.dimensions).also { legacyValues = it }
            if (values is FloatVectorView) {
                values.fillInto(scratch)
            } else {
                for (position in scratch.indices) scratch[position] = values[position]
            }
            val recordNorm = (legacyNorms ?: snapshot.norms.also { legacyNorms = it })[index]
            return if (recordNorm == 0.0) {
                Double.NaN
            } else {
                var dot = 0.0
                for (position in query.indices) {
                    dot += query[position].toDouble() * scratch[position].toDouble()
                }
                (dot / (queryNorm * recordNorm)).coerceIn(-1.0, 1.0)
            }
        }
    }

    private fun norm(vector: FloatArray): Double {
        var squared = 0.0
        for (value in vector) squared += value.toDouble() * value.toDouble()
        return sqrt(squared)
    }

    const val COARSE_DIMENSIONS = 128
    const val COARSE_SHORTLIST_MIN = 32
    private const val COARSE_SHORTLIST_MULTIPLIER = 4
    private const val MAX_COARSE_ELIGIBLE_DIMENSIONS = 128
    const val DEFAULT_RESULT_LIMIT = 5
    const val MAX_RESULT_LIMIT = 100
    const val DEFAULT_MINIMUM_SCORE = 0.35

    private val BEST_FIRST = compareByDescending<VectorSearchHit> { it.score }.thenBy { it.id }
    private val WORST_FIRST = compareBy<VectorSearchHit> { it.score }.thenByDescending { it.id }
    private val BEST_FIRST_COARSE = compareByDescending<CoarseCandidate> { it.score }.thenBy { it.id }
    private val WORST_FIRST_COARSE = compareBy<CoarseCandidate> { it.score }.thenByDescending { it.id }
    private val WORST_FIRST_INDEX = compareBy<CoarseIndexCandidate> { it.score }.thenByDescending { it.index }
}

private data class CoarseCandidate(
    val index: Int,
    val score: Double,
    val id: String,
)

private data class CoarseIndexCandidate(
    val index: Int,
    val score: Double,
)
