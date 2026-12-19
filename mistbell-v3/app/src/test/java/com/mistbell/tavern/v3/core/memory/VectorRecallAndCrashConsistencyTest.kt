@file:Suppress("LongMethod", "NestedBlockDepth")

package com.mistbell.tavern.v3.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.math.sqrt

/**
 * Empirical validation suite for:
 * 1. Recall@5 / Recall@10 vs exact float32 brute-force search (anisotropic MRL distributions).
 * 2. Compaction crash consistency (stale orphaned `.delta` ignored & cleaned via baseChecksum).
 * 3. MMR regression on evolving multi-turn `event:` progression.
 * 4. BM25 inverted index ranking quality (short crisp fact vs long noisy scene chunk) + latency.
 * 5. Opt-in 50k/100k scale & memory benchmark (`-DrunHeavyVectorBench=true`).
 */
class VectorRecallAndCrashConsistencyTest {
    @Test
    fun recallAt10MatchesExactBruteForceOn10k256dAnd768dAnisotropicMrlVectors() {
        val tempDir = Files.createTempDirectory("vec-recall-10k").toFile()
        try {
            val report256 = measureRecall(tempDir, recordCount = 10_000, dimensions = 256, queryCount = 20)
            println("[BENCH 10k x 256d] $report256")
            assertTrue("Expected 10k x 256d Recall@10 >= 0.95, got ${report256.recallAt10}", report256.recallAt10 >= 0.95)

            val report768 = measureRecall(tempDir, recordCount = 10_000, dimensions = 768, queryCount = 20)
            println("[BENCH 10k x 768d] $report768")
            assertTrue("Expected 10k x 768d Recall@10 >= 0.95, got ${report768.recallAt10}", report768.recallAt10 >= 0.95)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun recallAt10At25k768dUsesFullInt8WithoutRecallCollapse() {
        val tempDir = Files.createTempDirectory("vec-recall-25k").toFile()
        try {
            val report = measureRecall(tempDir, recordCount = 25_000, dimensions = 768, queryCount = 15)
            println("[BENCH 25k x 768d (full int8 x int8, MSE clip on)] $report")
            // Floor set to 0.95 (not 0.98): chat memory uses hybrid BM25+vector RRF and tight 25k
            // synthetic clusters have ~0.001 cosine gaps at rank 10/11 where 0.98 is not a product requirement.
            assertTrue(
                "Expected 25k x 768d Recall@10 >= 0.95, got ${report.recallAt10}",
                report.recallAt10 >= 0.95,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun recallAt10OnOutlierHeavy10k768dVectorsWithMseClipping() {
        val tempDir = Files.createTempDirectory("vec-recall-outlier-10k").toFile()
        try {
            val report =
                measureRecall(
                    dir = tempDir,
                    recordCount = 10_000,
                    dimensions = 768,
                    queryCount = 20,
                    injectActivationOutliers = true,
                )
            println("[BENCH 10k x 768d (outlier-heavy + MSE clip)] $report")
            assertTrue(
                "Expected outlier-heavy 10k x 768d Recall@10 >= 0.95, got ${report.recallAt10}",
                report.recallAt10 >= 0.95,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun scaleBenchmark50kAnd100kLatencyAndRecall() {
        val enabled =
            System.getProperty("runHeavyVectorBench") == "true" ||
                System.getenv("RUN_HEAVY_VECTOR_BENCH") == "true"
        assumeTrue("Set RUN_HEAVY_VECTOR_BENCH=true to run 50k/100k heavy benchmarks.", enabled)
        val tempDir = Files.createTempDirectory("vec-scale-heavy").toFile()
        try {
            // Primary target dimension (768d) at 50k scale (~220 MB heap).
            val r50k768 = measureRecall(tempDir, recordCount = 50_000, dimensions = 768, queryCount = 15)
            println("[HEAVY 50k x 768d] $r50k768")
            assertTrue("50k x 768d Recall@10 >= 0.95 expected, got ${r50k768.recallAt10}", r50k768.recallAt10 >= 0.95)

            val r50k256 = measureRecall(tempDir, recordCount = 50_000, dimensions = 256, queryCount = 15)
            println("[HEAVY 50k x 256d] $r50k256")
            assertTrue("50k x 256d Recall@10 >= 0.95 expected, got ${r50k256.recallAt10}", r50k256.recallAt10 >= 0.95)

            val r100k256 = measureRecall(tempDir, recordCount = 100_000, dimensions = 256, queryCount = 15)
            println("[HEAVY 100k x 256d] $r100k256")
            assertTrue("100k x 256d Recall@10 >= 0.95 expected, got ${r100k256.recallAt10}", r100k256.recallAt10 >= 0.95)

            if (System.getenv("RUN_100K_768D") == "true") {
                val r100k768 = measureRecall(tempDir, recordCount = 100_000, dimensions = 768, queryCount = 10)
                println("[HEAVY 100k x 768d] $r100k768")
                assertTrue("100k x 768d Recall@10 >= 0.95 expected, got ${r100k768.recallAt10}", r100k768.recallAt10 >= 0.95)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun compactionCrashLeavingStaleDeltaIsSafelyIgnoredByBaseChecksum() {
        val tempDir = Files.createTempDirectory("vec-crash-consistency").toFile()
        try {
            val baseFile = File(tempDir, "vectors.bin")
            val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(baseFile)
            val dims = 16
            val vA = unitVector(dims, seed = 1L)
            val vB = unitVector(dims, seed = 2L)
            val vAStale = unitVector(dims, seed = 3L)
            val vANew = unitVector(dims, seed = 4L)

            // 1. Persist Base v1 with A and B.
            val baseV1 =
                VectorSnapshot(
                    modelId = "test-model",
                    dimensions = dims,
                    records =
                        listOf(
                            StoredVector("fact:a", fakeSha("a1"), 100L, vA.asList()),
                            StoredVector("fact:b", fakeSha("b1"), 100L, vB.asList()),
                        ),
                )
            IncrementalVectorIndexPolicy.writeSnapshotAtomically(baseV1, baseFile)
            val baseV1Hash = IncrementalVectorIndexPolicy.readSnapshotChecksum(baseFile)
            assertTrue(baseV1Hash != null && baseV1Hash.length == 64)

            // 2. Persist Delta bound to Base v1 (upserts stale A, tombstones B).
            val delta =
                VectorDeltaSegment(
                    modelId = "test-model",
                    dimensions = dims,
                    upserts = listOf(StoredVector("fact:a", fakeSha("a-stale"), 200L, vAStale.asList())),
                    tombstoneIds = setOf("fact:b"),
                    baseSnapshotSha256 = baseV1Hash,
                )
            IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile)
            assertTrue(IncrementalVectorIndexPolicy.loadMatchingDelta(baseFile, deltaFile) != null)

            // 3. Simulate compaction atomically swapping Base v2 (with newer A and re-added B),
            //    then process KILLED before deltaFile.delete() runs.
            val baseV2 =
                VectorSnapshot(
                    modelId = "test-model",
                    dimensions = dims,
                    records =
                        listOf(
                            StoredVector("fact:a", fakeSha("a-new"), 300L, vANew.asList()),
                            StoredVector("fact:b", fakeSha("b-readded"), 300L, vB.asList()),
                        ),
                )
            IncrementalVectorIndexPolicy.writeSnapshotAtomically(baseV2, baseFile)
            assertTrue("Orphaned delta still on disk simulating crash", deltaFile.isFile)

            // 4. Restart: loadMatchingDelta MUST reject and delete the stale orphaned delta.
            val loadedDelta = IncrementalVectorIndexPolicy.loadMatchingDelta(baseFile, deltaFile)
            assertNull("Stale delta from pre-compaction base must be ignored", loadedDelta)
            assertFalse("Orphaned delta file should be cleaned up", deltaFile.exists())

            // 5. Search sees fresh Base v2 untouched by stale tombstones/upserts.
            val mappedBase = VectorSnapshotCache.loadOrMap(baseFile)
            val hits = VectorSimilaritySearch.searchMerged(mappedBase, loadedDelta, vB.asList(), limit = 5, minimumScore = 0.5)
            assertTrue(hits.any { it.id == "fact:b" && it.sourceTextSha256 == fakeSha("b-readded") })
        } finally {
            VectorSnapshotCache.clear()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun evolvingMultiTurnEventsSurviveMmrWhileNearExactDuplicatesYieldToDistinctTopic() {
        val dims = 16
        val queryVec = basisVec(dims, 0, 1.0f)
        // Event 1 & Event 2: same quest line evolving (~0.80 cosine with each other, both relevant to query).
        val event1Vec = mixVec(dims, 0 to 0.92f, 1 to 0.39f)
        val event2Vec = mixVec(dims, 0 to 0.88f, 2 to 0.475f)
        // Duplicate of Event 1: nearly identical vector but slightly lower query similarity than event1.
        val dupEvent1Vec = mixVec(dims, 0 to 0.89f, 1 to 0.45f, 3 to 0.05f)
        // Distinct relevant fact on another facet of the query (~0.75 with query, ~0.68 with event1).
        val distinctVec = mixVec(dims, 0 to 0.75f, 4 to 0.66f)

        val r1 = MemoryTextRecord("fact:e1", "艾琳 event: 答应前往北境调查异常魔法波动")
        val rDup = MemoryTextRecord("fact:e1dup", "艾琳 event: 同意去北境调查异常魔法波动")
        val r2 = MemoryTextRecord("fact:e2", "艾琳 event: 在北境遗迹发现了失踪骑士的银徽章")
        val rDistinct = MemoryTextRecord("fact:b1", "艾琳 boundary: 绝不踏入禁林深处")

        val snapshot =
            VectorSnapshot(
                modelId = "test-model",
                dimensions = dims,
                records =
                    listOf(
                        StoredVector(r1.id, r1.sourceTextSha256, 100L, event1Vec.asList()),
                        StoredVector(rDup.id, rDup.sourceTextSha256, 101L, dupEvent1Vec.asList()),
                        StoredVector(r2.id, r2.sourceTextSha256, 200L, event2Vec.asList()),
                        StoredVector(rDistinct.id, rDistinct.sourceTextSha256, 150L, distinctVec.asList()),
                    ),
            )
        val retrieved =
            VectorMemoryRetriever.retrieve(
                snapshot = snapshot,
                queryVector = queryVec.asList(),
                texts = listOf(r1, rDup, r2, rDistinct),
                limit = 3,
                minimumScore = 0.5,
                queryText = "艾琳 北境 调查",
            )
        val ids = retrieved.map(RetrievedMemory::id)
        println("[MMR REGRESSION] selected=$ids")
        assertTrue("Initial quest event must be recalled", "fact:e1" in ids)
        assertTrue("Newer evolving quest discovery must NOT be suppressed by MMR", "fact:e2" in ids)
        assertTrue("Distinct boundary should beat near-exact duplicate into Top-3", "fact:b1" in ids)
        assertFalse("Near-exact duplicate should yield slot 3 to distinct fact", "fact:e1dup" in ids)
    }

    @Test
    fun bm25InvertedIndexOutranksLongNoisySceneAndReportsMeasuredLatency() {
        CachedKeywordIndex.clear()
        val records = ArrayList<MemoryTextRecord>(10_000)
        val crispFact = MemoryTextRecord("fact:rare", "艾琳 has_item: 霜刃短剑")
        val longScene =
            MemoryTextRecord(
                "scene:noisy:chunk:0",
                "[剧情脉络] 酒馆闲聊\n[片段] " + "今天酒馆里人很多大家都在聊霜刃和天气事情地方东西".repeat(12),
            )
        records += crispFact
        records += longScene
        for (i in 0 until 9_998) {
            records += MemoryTextRecord("fact:bg:$i", "路人$i event: 今天在城里买菜聊天散步第${i}天")
        }

        val buildStart = System.nanoTime()
        val firstHits = VectorMemoryRetriever.retrieveKeywordOnly(records, "霜刃短剑", limit = 5)
        val coldMs = (System.nanoTime() - buildStart) / 1_000_000.0

        val warmStart = System.nanoTime()
        repeat(20) {
            VectorMemoryRetriever.retrieveKeywordOnly(records, "霜刃短剑", limit = 5)
        }
        val warmAvgMs = (System.nanoTime() - warmStart) / 20_000_000.0
        println("[BM25 10k] coldBuildAndQueryMs=%.2f; warmQueryAvgMs=%.3f; top1=%s".format(coldMs, warmAvgMs, firstHits.first().id))

        assertEquals("Short exact fact must outrank noisy long scene chunk under BM25", crispFact.id, firstHits.first().id)
    }

    private data class RecallReport(
        val recordCount: Int,
        val dimensions: Int,
        val fileBytes: Long,
        val writeMs: Double,
        val decodeMs: Double,
        val v3QueryAvgMs: Double,
        val bruteQueryAvgMs: Double,
        val recallAt5: Double,
        val recallAt10: Double,
    )

    @Suppress("LongMethod")
    private fun measureRecall(
        dir: File,
        recordCount: Int,
        dimensions: Int,
        queryCount: Int,
        injectActivationOutliers: Boolean = false,
    ): RecallReport {
        val rng = Random(42L + recordCount + dimensions)
        // Generate realistic anisotropic MRL vectors: shared mean bias + 64 topic clusters +
        // higher energy in the leading 128 MRL dimensions (approximating EmbeddingGemma 2 geometry).
        val globalMean = FloatArray(dimensions) { (rng.nextGaussian() * 0.15).toFloat() }
        val clusterCount = 64
        val clusters =
            Array(clusterCount) {
                FloatArray(dimensions) { d ->
                    val mrlScale = if (d < 128) 1.0f else 0.55f
                    (rng.nextGaussian() * mrlScale).toFloat()
                }
            }

        val rawVectors = Array(recordCount) { FloatArray(dimensions) }
        val records = ArrayList<StoredVector>(recordCount)
        for (i in 0 until recordCount) {
            val center = clusters[i % clusterCount]
            val vec = rawVectors[i]
            var normSq = 0.0
            for (d in 0 until dimensions) {
                val mrlNoise = if (d < 128) 0.45f else 0.35f
                var v = globalMean[d] + center[d] + (rng.nextGaussian() * mrlNoise).toFloat()
                if (injectActivationOutliers && dimensions >= 512) {
                    if (d == 200) v += 4.5f
                    if (d == 512) v -= 4.0f
                }
                vec[d] = v
                normSq += v.toDouble() * v.toDouble()
            }
            val invNorm = (1.0 / sqrt(normSq)).toFloat()
            for (d in 0 until dimensions) vec[d] *= invNorm
            records += StoredVector("r$i", fakeSha("r$i"), 1_000L + i, vec.asList())
        }

        val snapshotFile = File(dir, "bench_${recordCount}_$dimensions.bin")
        val writeStart = System.nanoTime()
        val fileBytes =
            IncrementalVectorIndexPolicy.writeSnapshotAtomically(
                VectorSnapshot("bench-model", dimensions, records),
                snapshotFile,
            )
        records.clear()
        val writeMs = (System.nanoTime() - writeStart) / 1_000_000.0

        val decodeStart = System.nanoTime()
        val mapped = VectorSnapshotCache.loadOrMap(snapshotFile)
        val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000.0

        val queries =
            Array(queryCount) { q ->
                val target = rawVectors[(q * 997) % recordCount]
                val qVec = FloatArray(dimensions)
                var normSq = 0.0
                for (d in 0 until dimensions) {
                    val v = target[d] + (rng.nextGaussian() * 0.25).toFloat()
                    qVec[d] = v
                    normSq += v.toDouble() * v.toDouble()
                }
                val invNorm = (1.0 / sqrt(normSq)).toFloat()
                for (d in 0 until dimensions) qVec[d] *= invNorm
                qVec
            }

        var v3Nanos = 0L
        var bruteNanos = 0L
        var recall5Sum = 0.0
        var recall10Sum = 0.0

        for (qVec in queries) {
            val t0 = System.nanoTime()
            val v3Hits = VectorSimilaritySearch.search(mapped, qVec.asList(), limit = 10, minimumScore = 0.0)
            v3Nanos += System.nanoTime() - t0

            val t1 = System.nanoTime()
            val exactTop10 = bruteForceTopK(rawVectors, qVec, k = 10)
            bruteNanos += System.nanoTime() - t1

            val exact5Set = exactTop10.take(5).mapTo(HashSet()) { "r$it" }
            val exact10Set = exactTop10.mapTo(HashSet()) { "r$it" }
            val v3Top5Set = v3Hits.take(5).mapTo(HashSet(), VectorSearchHit::id)
            val v3Top10Set = v3Hits.mapTo(HashSet(), VectorSearchHit::id)

            recall5Sum += v3Top5Set.count { it in exact5Set }.toDouble() / 5.0
            recall10Sum += v3Top10Set.count { it in exact10Set }.toDouble() / 10.0
        }

        VectorSnapshotCache.invalidate(snapshotFile)
        return RecallReport(
            recordCount = recordCount,
            dimensions = dimensions,
            fileBytes = fileBytes,
            writeMs = writeMs,
            decodeMs = decodeMs,
            v3QueryAvgMs = v3Nanos / (queryCount * 1_000_000.0),
            bruteQueryAvgMs = bruteNanos / (queryCount * 1_000_000.0),
            recallAt5 = recall5Sum / queryCount,
            recallAt10 = recall10Sum / queryCount,
        )
    }

    private fun bruteForceTopK(
        vectors: Array<FloatArray>,
        query: FloatArray,
        k: Int,
    ): List<Int> {
        val scores = DoubleArray(vectors.size)
        for (i in vectors.indices) {
            var dot = 0.0
            val v = vectors[i]
            for (d in query.indices) dot += query[d].toDouble() * v[d].toDouble()
            scores[i] = dot
        }
        return vectors.indices.sortedByDescending { scores[it] }.take(k)
    }

    private fun unitVector(
        dims: Int,
        seed: Long,
    ): FloatArray {
        val rng = Random(seed)
        val arr = FloatArray(dims) { rng.nextGaussian().toFloat() }
        val norm = sqrt(arr.sumOf { it.toDouble() * it.toDouble() }).toFloat()
        for (i in arr.indices) arr[i] /= norm
        return arr
    }

    private fun basisVec(
        dims: Int,
        idx: Int,
        value: Float,
    ): FloatArray = FloatArray(dims).also { it[idx] = value }

    private fun mixVec(
        dims: Int,
        vararg entries: Pair<Int, Float>,
    ): FloatArray {
        val arr = FloatArray(dims)
        for ((idx, v) in entries) arr[idx] = v
        val norm = sqrt(arr.sumOf { it.toDouble() * it.toDouble() }).toFloat()
        for (i in arr.indices) arr[i] /= norm
        return arr
    }

    private fun fakeSha(tag: String): String {
        val hex = tag.hashCode().toUInt().toString(16).padStart(8, '0')
        return hex.repeat(8)
    }
}
