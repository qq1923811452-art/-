@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.core.memory

import kotlin.math.ln

/** One labeled evaluation query (ideally embedded with the real on-device EmbeddingGemma 2 model). */
data class LabeledRetrievalQuery(
    val queryText: String,
    val queryVector: List<Float>,
    val relevantRecordIds: Set<String>,
) {
    init {
        require(queryText.isNotBlank()) { "Evaluation query text must not be blank." }
        require(queryVector.isNotEmpty()) { "Evaluation query vector must not be empty." }
        require(relevantRecordIds.isNotEmpty()) { "Evaluation query must label at least one relevant record ID." }
    }
}

data class RetrievalParameterCandidate(
    val minimumScore: Double,
    val keywordWeight: Double,
    val mmrLambda: Double,
)

data class RetrievalEvaluationMetrics(
    val candidate: RetrievalParameterCandidate,
    val recallAtK: Double,
    val mrr: Double,
    val ndcgAtK: Double,
    val emptyRate: Double,
    val avgReturnedCount: Double,
) {
    fun summaryLine(): String =
        "minScore=%.2f, kwWeight=%.2f, mmr=%.2f -> NDCG=%.4f, Recall=%.4f, MRR=%.4f, empty=%.2f%%, avgRet=%.2f".format(
            candidate.minimumScore,
            candidate.keywordWeight,
            candidate.mmrLambda,
            ndcgAtK,
            recallAtK,
            mrr,
            emptyRate * 100.0,
            avgReturnedCount,
        )
}

/**
 * Offline grid-search evaluator for calibrating retrieval hyperparameters (`minimumScore`,
 * `keywordWeight`, `mmrLambda`) on real device-generated EmbeddingGemma 2 vectors.
 */
object RetrievalParameterTuner {
    private val LN2 = ln(2.0)

    @Suppress("LongParameterList")
    fun evaluate(
        snapshot: VectorSnapshot,
        texts: List<MemoryTextRecord>,
        queries: List<LabeledRetrievalQuery>,
        candidate: RetrievalParameterCandidate,
        limit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
        delta: VectorDeltaSegment? = null,
        salienceBoostById: Map<String, Double> = emptyMap(),
    ): RetrievalEvaluationMetrics {
        require(queries.isNotEmpty()) { "Evaluation query set must not be empty." }
        require(limit >= 1) { "Evaluation limit must be positive." }

        var recallSum = 0.0
        var mrrSum = 0.0
        var ndcgSum = 0.0
        var emptyCount = 0
        var returnedSum = 0

        for (query in queries) {
            val hits =
                VectorMemoryRetriever.retrieve(
                    snapshot = snapshot,
                    queryVector = query.queryVector,
                    texts = texts,
                    limit = limit,
                    minimumScore = candidate.minimumScore,
                    queryText = query.queryText,
                    keywordWeight = candidate.keywordWeight,
                    delta = delta,
                    mmrLambda = candidate.mmrLambda,
                    salienceBoostById = salienceBoostById,
                )
            returnedSum += hits.size
            if (hits.isEmpty()) emptyCount++

            var relevantHitCount = 0
            var firstRelevantRank = 0
            var dcg = 0.0
            hits.forEachIndexed { index, hit ->
                if (hit.id in query.relevantRecordIds) {
                    val rank = index + 1
                    relevantHitCount++
                    if (firstRelevantRank == 0) firstRelevantRank = rank
                    dcg += 1.0 / log2(rank + 1.0)
                }
            }
            val idealCount = minOf(limit, query.relevantRecordIds.size)
            var idcg = 0.0
            for (rank in 1..idealCount) {
                idcg += 1.0 / log2(rank + 1.0)
            }
            recallSum += relevantHitCount.toDouble() / idealCount.toDouble()
            if (firstRelevantRank > 0) mrrSum += 1.0 / firstRelevantRank.toDouble()
            if (idcg > 0.0) ndcgSum += dcg / idcg
        }

        val count = queries.size.toDouble()
        return RetrievalEvaluationMetrics(
            candidate = candidate,
            recallAtK = recallSum / count,
            mrr = mrrSum / count,
            ndcgAtK = ndcgSum / count,
            emptyRate = emptyCount.toDouble() / count,
            avgReturnedCount = returnedSum.toDouble() / count,
        )
    }

    @Suppress("LongParameterList")
    fun gridSearch(
        snapshot: VectorSnapshot,
        texts: List<MemoryTextRecord>,
        queries: List<LabeledRetrievalQuery>,
        minimumScores: List<Double> = listOf(0.25, 0.30, 0.35, 0.40),
        keywordWeights: List<Double> = listOf(0.3, 0.5, 0.8, 1.0),
        mmrLambdas: List<Double> = listOf(0.75, 0.85, 0.95, 1.0),
        limit: Int = VectorSimilaritySearch.DEFAULT_RESULT_LIMIT,
        delta: VectorDeltaSegment? = null,
        salienceBoostById: Map<String, Double> = emptyMap(),
    ): List<RetrievalEvaluationMetrics> {
        val results = mutableListOf<RetrievalEvaluationMetrics>()
        for (minScore in minimumScores) {
            for (kwWeight in keywordWeights) {
                for (mmr in mmrLambdas) {
                    val candidate = RetrievalParameterCandidate(minScore, kwWeight, mmr)
                    results +=
                        evaluate(
                            snapshot = snapshot,
                            texts = texts,
                            queries = queries,
                            candidate = candidate,
                            limit = limit,
                            delta = delta,
                            salienceBoostById = salienceBoostById,
                        )
                }
            }
        }
        return results.sortedWith(
            compareByDescending<RetrievalEvaluationMetrics> { it.ndcgAtK }
                .thenByDescending { it.recallAtK }
                .thenByDescending { it.mrr },
        )
    }

    private fun log2(value: Double): Double = ln(value) / LN2
}
