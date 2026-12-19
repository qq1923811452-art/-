@file:Suppress(
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.ConsolidationCandidateGroup
import kotlinx.coroutines.CancellationException
import kotlin.math.sqrt

/**
 * Pre-clusters large fragmented [ConsolidationCandidateGroup]s using EmbeddingGemma 2's
 * `CLUSTERING` task vectors before sending compact topic clusters to the consolidation LLM.
 *
 * Benefits:
 * - Cuts LLM prompt/output tokens and prevents truncation on 20-40 fact groups.
 * - Drops true singleton facts (cosine below [similarityThreshold] to every peer) so unique
 *   plot details are never sent to LLM compaction or risked for over-compression.
 * - Fails open to the original [group] if the local embedding runtime is unavailable or fails.
 */
internal object MemoryConsolidationClusterer {
    const val DEFAULT_MIN_GROUP_SIZE_FOR_CLUSTERING = 6
    const val DEFAULT_SIMILARITY_THRESHOLD = 0.72
    const val DEFAULT_MAX_CLUSTER_SIZE = 8
    private const val DEFAULT_EMBED_BATCH_SIZE = 16

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "NestedBlockDepth")
    suspend fun splitIntoClusters(
        group: ConsolidationCandidateGroup,
        embedClustering: suspend (List<String>) -> List<List<Float>>,
        minGroupSize: Int = DEFAULT_MIN_GROUP_SIZE_FOR_CLUSTERING,
        similarityThreshold: Double = DEFAULT_SIMILARITY_THRESHOLD,
        maxClusterSize: Int = DEFAULT_MAX_CLUSTER_SIZE,
        maxBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
    ): List<ConsolidationCandidateGroup> {
        require(minGroupSize >= 2) { "Minimum group size for clustering must be at least 2." }
        require(similarityThreshold.isFinite() && similarityThreshold in -1.0..1.0) {
            "Clustering similarity threshold is invalid."
        }
        require(maxClusterSize >= 2) { "Maximum cluster size must be at least 2." }
        require(maxBatchSize >= 1) { "Clustering embedding batch size must be positive." }

        val facts = group.facts
        if (facts.size < minGroupSize) return listOf(group)

        val texts = facts.map { fact -> "${fact.subject} ${fact.predicate}: ${fact.value}" }
        val vectors = embedChunked(embedClustering, texts, maxBatchSize) ?: return listOf(group)
        if (vectors.size != facts.size) return listOf(group)

        val dims = vectors.firstOrNull()?.size ?: return listOf(group)
        if (dims <= 0) return listOf(group)
        val norms = DoubleArray(vectors.size)
        for (i in vectors.indices) {
            val vec = vectors[i]
            if (vec.size != dims) return listOf(group)
            var normSq = 0.0
            for (v in vec) {
                if (!v.isFinite()) return listOf(group)
                normSq += v.toDouble() * v.toDouble()
            }
            val n = sqrt(normSq)
            if (n <= 0.0) return listOf(group)
            norms[i] = n
        }

        // Deterministic bounded anchor clustering: prevents single-linkage topic drift and caps
        // every cluster at [maxClusterSize] while leaving unrelated singletons untouched.
        val assigned = BooleanArray(facts.size)
        val clusters = mutableListOf<ConsolidationCandidateGroup>()
        for (anchor in facts.indices) {
            if (assigned[anchor]) continue
            val neighbors = mutableListOf<Pair<Int, Double>>()
            for (peer in (anchor + 1) until facts.size) {
                if (assigned[peer]) continue
                val sim = cosine(vectors[anchor], norms[anchor], vectors[peer], norms[peer])
                if (sim >= similarityThreshold) {
                    neighbors += peer to sim
                }
            }
            assigned[anchor] = true
            if (neighbors.isEmpty()) continue

            neighbors.sortWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
            val selectedIndices = ArrayList<Int>(minOf(maxClusterSize, neighbors.size + 1))
            selectedIndices += anchor
            for ((peerIdx, _) in neighbors.take(maxClusterSize - 1)) {
                assigned[peerIdx] = true
                selectedIndices += peerIdx
            }
            selectedIndices.sort()
            val clusterFacts = selectedIndices.map { facts[it] }
            clusters +=
                ConsolidationCandidateGroup(
                    subject = group.subject,
                    canonicalPredicate = group.canonicalPredicate,
                    facts = clusterFacts,
                )
        }

        return clusters.sortedWith(
            compareByDescending<ConsolidationCandidateGroup> { it.facts.size }
                .thenBy { it.facts.firstOrNull()?.factId.orEmpty() },
        )
    }

    private suspend fun embedChunked(
        embed: suspend (List<String>) -> List<List<Float>>,
        texts: List<String>,
        maxBatchSize: Int,
    ): List<List<Float>>? {
        if (texts.isEmpty()) return emptyList()
        val result = ArrayList<List<Float>>(texts.size)
        for (chunk in texts.chunked(maxBatchSize)) {
            val batch =
                try {
                    embed(chunk)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return null
                }
            if (batch.size != chunk.size) return null
            result += batch
        }
        return result
    }

    private fun cosine(
        left: List<Float>,
        leftNorm: Double,
        right: List<Float>,
        rightNorm: Double,
    ): Double {
        var dot = 0.0
        for (i in left.indices) {
            dot += left[i].toDouble() * right[i].toDouble()
        }
        val denom = leftNorm * rightNorm
        return if (denom <= 0.0) 0.0 else (dot / denom).coerceIn(-1.0, 1.0)
    }
}
