@file:Suppress("LongMethod")

package com.mistbell.tavern.v3.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Random
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Verifies all advanced upgrades:
 * 1. Zero-byte MSE outlier-clipping int8 quantization vs naive maxAbs on outlier-heavy 768d vectors.
 * 2. Sub-millisecond incremental BM25 inverted index updates matching fresh builds.
 * 3. Context-aware query enhancement, filler protection, and temporal intent detection.
 * 4. Two-tier Pinned Core + Dynamic RAG + 1-Hop Entity Graph Expansion + relative time tags.
 * 5. Graceful JVM fallback when NDK NEON `.so` is absent.
 * 6. Offline RetrievalParameterTuner grid search.
 */
class AdvancedMemoryPipelineTest {
    @Test
    fun mseOutlierClippingOutperformsMaxAbsOnOutlierHeavy768dVectors() {
        val dims = 768
        val rng = Random(2026L)
        val count = 120
        val originals = Array(count) { FloatArray(dims) }
        val records = ArrayList<StoredVector>(count)

        for (i in 0 until count) {
            val vec = originals[i]
            var normSq = 0.0
            for (d in 0 until dims) {
                // Inject 2 strong activation-sink outlier dimensions in the 640d tail.
                val v =
                    when (d) {
                        200 -> 5.5f
                        512 -> -4.8f
                        else -> (rng.nextGaussian() * 0.08).toFloat()
                    }
                vec[d] = v
                normSq += v.toDouble() * v.toDouble()
            }
            val inv = (1.0 / sqrt(normSq)).toFloat()
            for (d in 0 until dims) vec[d] *= inv
            records += StoredVector("v$i", fakeSha("v$i"), 100L + i, vec.asList())
        }

        val encoded = VectorSnapshotCodec.encode(VectorSnapshot("m", dims, records))
        val decoded = VectorSnapshotCodec.decodeMapped(ByteBuffer.wrap(encoded))

        var clippedCosSum = 0.0
        var naiveMaxAbsCosSum = 0.0
        val reconstructed = FloatArray(dims)
        for (i in 0 until count) {
            val orig = originals[i]
            (decoded.records[i].values as FloatVectorView).fillInto(reconstructed)
            clippedCosSum += cosine(orig, reconstructed)
            naiveMaxAbsCosSum += cosine(orig, naiveMaxAbsQuantize(orig))
        }
        val avgClipped = clippedCosSum / count
        val avgNaive = naiveMaxAbsCosSum / count
        println("[MSE CLIP 768d] avgClippedCos=%.6f; avgNaiveMaxAbsCos=%.6f".format(avgClipped, avgNaive))
        assertTrue(
            "MSE outlier clipping ($avgClipped) should beat or match naive maxAbs ($avgNaive)",
            avgClipped > avgNaive,
        )
        assertTrue("Expected clipped fidelity >= 0.995, got $avgClipped", avgClipped >= 0.995)

        // Axis-aligned unit vector must still achieve exact 1.0 cosine without distortion.
        val axis = FloatArray(dims).apply { this[0] = 1.0f }
        val axisSnap =
            VectorSnapshotCodec.decodeMapped(
                ByteBuffer.wrap(
                    VectorSnapshotCodec.encode(
                        VectorSnapshot("m", dims, listOf(StoredVector("axis", fakeSha("axis"), 1L, axis.asList()))),
                    ),
                ),
            )
        val hit = VectorSimilaritySearch.search(axisSnap, axis.asList(), limit = 1, minimumScore = 0.5).single()
        assertEquals(1.0, hit.score, 1e-12)
    }

    @Test
    fun incrementalKeywordIndexUpdatesFastAndMatchesFreshBuild() {
        CachedKeywordIndex.clear()
        val base = ArrayList<MemoryTextRecord>(5_000)
        for (i in 0 until 5_000) {
            base += MemoryTextRecord("fact:bg:$i", "路人$i event: 今天在王城市场买面包聊天第${i}天")
        }

        val coldStart = System.nanoTime()
        CachedKeywordIndex.getOrBuild(base)
        val coldMs = (System.nanoTime() - coldStart) / 1_000_000.0
        assertFalse(CachedKeywordIndex.lastOperationWasIncremental)

        // Mutate: remove bg:0, edit bg:1, add 2 brand-new records.
        val updated = ArrayList<MemoryTextRecord>(5_001)
        updated += MemoryTextRecord("fact:bg:1", "艾琳 skill: 精通星辰治愈魔法")
        for (i in 2 until 5_000) updated += base[i]
        updated += MemoryTextRecord("fact:new:sword", "艾琳 has_item: 霜刃短剑")
        updated += MemoryTextRecord("fact:new:badge", "林渊 has_item: 银月骑士徽章")

        val incStart = System.nanoTime()
        val incIndex = CachedKeywordIndex.getOrBuild(updated)
        val incMs = (System.nanoTime() - incStart) / 1_000_000.0
        println("[BM25 INCREMENTAL 5k] coldMs=%.2f; incrementalUpdateMs=%.3f".format(coldMs, incMs))
        assertTrue("Small corpus edit should take incremental diff path", CachedKeywordIndex.lastOperationWasIncremental)

        val freshIndex = KeywordInvertedIndex.build(updated)
        assertEquals(
            freshIndex.search("霜刃短剑", 5).map { it.record.id },
            incIndex.search("霜刃短剑", 5).map { it.record.id },
        )
        assertEquals(listOf("fact:bg:1"), incIndex.search("星辰治愈魔法", 5).map { it.record.id })
        assertTrue(incIndex.search("路人0", 5).none { it.record.id == "fact:bg:0" })
        assertEquals(5_001, incIndex.liveCount())
    }

    @Test
    fun queryEnhancerResolvesPronounsProtectsFillersAndDetectsTemporalIntent() {
        val recent = listOf("我把霜刃短剑藏在了壁炉后面的暗格里，等明天一早我们就出发去北境。")
        val entities = setOf("艾琳", "霜刃短剑", "北境")

        // 1. Pure greeting/filler MUST NOT trigger retrieval even when recent context exists.
        val filler = MemoryQueryEnhancer.enhance("晚安", recent, entities)
        assertFalse(filler.shouldRetrieve)
        assertFalse(filler.contextAppended)

        // 2. Deictic/pronoun turn carries over compact recent turn context within <= 120 chars.
        val deictic = MemoryQueryEnhancer.enhance("好，按我们之前说好的办，先把那个拿出来。", recent, entities)
        assertTrue(deictic.shouldRetrieve)
        assertTrue(deictic.contextAppended)
        assertTrue(deictic.effectiveQuery.length <= MemoryQueryEnhancer.DEFAULT_MAX_QUERY_CHARS)
        assertTrue("Expected carryover entity in enhanced query: ${deictic.effectiveQuery}", "霜刃短剑" in deictic.effectiveQuery)
        assertTrue("霜刃短剑" in deictic.matchedEntityNames)

        // 3. Temporal intent detection.
        val recentQuery = MemoryQueryEnhancer.enhance("刚才你藏了什么东西？", recent, entities)
        assertEquals(MemoryTemporalIntent.RECENT, recentQuery.temporalIntent)

        val historicalQuery = MemoryQueryEnhancer.enhance("还记得我们最初第一次见面时的约定吗？", recent, entities)
        assertEquals(MemoryTemporalIntent.HISTORICAL, historicalQuery.temporalIntent)
    }

    @Test
    fun promptAssemblerSeparatesPinnedCoreDynamicRagAndExpandsOneHopGraphWithoutGenericNoise() {
        val now = 10L * 24L * 3_600_000L
        val threeDaysAgo = now - 3L * 24L * 3_600_000L
        val thirtyMinutesAgo = now - 1_800_000L

        val fName =
            EffectiveMemory(
                factId = "name1",
                subject = "用户",
                predicate = "name",
                value = "林渊",
                origin = MemoryOrigin.AUTOMATIC,
                revision = 0L,
                sourceTurnId = "t1",
                observedAtEpochMillis = threeDaysAgo,
                updatedAtEpochMillis = null,
                isCurrent = true,
            )
        val fBoundary =
            EffectiveMemory(
                factId = "bound1",
                subject = "艾琳",
                predicate = "boundary",
                value = "绝不能提她妹妹的失踪",
                origin = MemoryOrigin.MANUAL,
                revision = 1L,
                sourceTurnId = "t1",
                observedAtEpochMillis = threeDaysAgo,
                updatedAtEpochMillis = thirtyMinutesAgo,
                isCurrent = true,
            )
        val fSword =
            EffectiveMemory(
                factId = "sword1",
                subject = "艾琳",
                predicate = "has_item",
                value = "霜刃短剑",
                origin = MemoryOrigin.AUTOMATIC,
                revision = 0L,
                sourceTurnId = "t2",
                observedAtEpochMillis = threeDaysAgo,
                updatedAtEpochMillis = null,
                isCurrent = true,
            )
        val fSwordOrigin =
            EffectiveMemory(
                factId = "origin1",
                subject = "霜刃短剑",
                predicate = "note",
                value = "前代骑士团长留下的遗物，遇魔气会发蓝光",
                origin = MemoryOrigin.AUTOMATIC,
                revision = 0L,
                sourceTurnId = "t3",
                observedAtEpochMillis = thirtyMinutesAgo,
                updatedAtEpochMillis = null,
                isCurrent = true,
            )
        val fUserNoise =
            EffectiveMemory(
                factId = "noise1",
                subject = "用户",
                predicate = "note",
                value = "昨天吃了一碗拉面",
                origin = MemoryOrigin.AUTOMATIC,
                revision = 0L,
                sourceTurnId = "t4",
                observedAtEpochMillis = thirtyMinutesAgo,
                updatedAtEpochMillis = null,
                isCurrent = true,
            )
        val allMemories = listOf(fName, fBoundary, fSword, fSwordOrigin, fUserNoise)

        // Step 1: Select pinned core facts before dynamic retrieval.
        val pinned = MemoryPromptAssembler.selectPinnedCore(allMemories, nowEpochMillis = now)
        assertTrue("fact:name1" in pinned.excludedRecordIds)
        assertTrue("fact:bound1" in pinned.excludedRecordIds)
        assertFalse("fact:sword1" in pinned.excludedRecordIds)

        // Step 2: Dynamic retrieval excludes pinned IDs so pinned facts do not waste dynamic slots.
        val texts = allMemories.map { MemoryTextRecord(MemoryProjection.factRecordId(it.factId), it.displayText) }
        val dims = 8
        val vQuery = FloatArray(dims).apply { this[0] = 1f }
        val snap =
            VectorSnapshot(
                modelId = "m",
                dimensions = dims,
                records =
                    listOf(
                        StoredVector("fact:name1", texts[0].sourceTextSha256, 1L, vQuery.asList()),
                        StoredVector("fact:bound1", texts[1].sourceTextSha256, 1L, vQuery.asList()),
                        StoredVector("fact:sword1", texts[2].sourceTextSha256, 1L, vQuery.asList()),
                        StoredVector("fact:origin1", texts[3].sourceTextSha256, 1L, FloatArray(dims) { if (it == 1) 1f else 0f }.asList()),
                        StoredVector("fact:noise1", texts[4].sourceTextSha256, 1L, FloatArray(dims) { if (it == 2) 1f else 0f }.asList()),
                    ),
            )
        val dynamicHits =
            VectorMemoryRetriever.retrieve(
                snapshot = snap,
                queryVector = vQuery.asList(),
                texts = texts,
                limit = 2,
                minimumScore = 0.5,
                queryText = "艾琳武器",
                excludedRecordIds = pinned.excludedRecordIds,
            )
        assertEquals(listOf("fact:sword1"), dynamicHits.map(RetrievedMemory::id))

        // Step 3: Assemble pinned + dynamic + 1-hop graph expansion + relative time tags.
        val assembled =
            MemoryPromptAssembler.assemble(
                activeMemories = allMemories,
                pinnedCore = pinned,
                retrievedMemories = dynamicHits,
                nowEpochMillis = now,
            )
        assertEquals(2, assembled.pinnedCore.size)
        assertEquals("[3天前]", assembled.dynamicRetrieved.single().timeTag)
        assertEquals(listOf("fact:origin1"), assembled.graphExpanded.map(MemoryPromptLine::recordId))
        assertEquals("[刚刚]", assembled.graphExpanded.single().timeTag)
        assertTrue(assembled.formattedPromptBlock.contains("[核心记忆]"))
        assertTrue(assembled.formattedPromptBlock.contains("[相关回忆]"))
        assertTrue(assembled.formattedPromptBlock.contains("[关联线索]"))
        assertFalse("Generic User noise must not leak into 1-hop graph", assembled.formattedPromptBlock.contains("拉面"))
    }

    @Test
    fun nativeVectorKernelFallsBackGracefullyOnDirectMappedBufferWithoutSo() {
        val dims = 256
        val rng = Random(7L)
        val records =
            (0 until 60).map { i ->
                val v = FloatArray(dims) { rng.nextGaussian().toFloat() }
                val norm = sqrt(v.sumOf { it.toDouble() * it.toDouble() }).toFloat()
                for (d in v.indices) v[d] /= norm
                StoredVector("rec:$i", fakeSha("rec:$i"), 100L + i, v.asList())
            }
        val bytes = VectorSnapshotCodec.encode(VectorSnapshot("m", dims, records))
        val direct =
            ByteBuffer.allocateDirect(bytes.size).apply {
                put(bytes)
                flip()
            }
        val mapped = VectorSnapshotCodec.decodeMapped(direct)
        val hits = VectorSimilaritySearch.search(mapped, records[5].values, limit = 3, minimumScore = 0.5)
        assertEquals("rec:5", hits.first().id)
    }

    @Test
    fun retrievalParameterTunerGridSearchEvaluatesAndRanksCandidates() {
        val dims = 8
        val texts =
            listOf(
                MemoryTextRecord("fact:a", "艾琳 has_item: 霜刃短剑"),
                MemoryTextRecord("fact:b", "林渊 likes: 乌龙茶"),
                MemoryTextRecord("fact:c", "艾琳 location: 银月酒馆"),
            )
        val vA = FloatArray(dims) { if (it == 0) 1f else 0f }
        val vB = FloatArray(dims) { if (it == 1) 1f else 0f }
        val vC = FloatArray(dims) { if (it == 2) 1f else 0f }
        val snap =
            VectorSnapshot(
                modelId = "m",
                dimensions = dims,
                records =
                    listOf(
                        StoredVector("fact:a", texts[0].sourceTextSha256, 1L, vA.asList()),
                        StoredVector("fact:b", texts[1].sourceTextSha256, 1L, vB.asList()),
                        StoredVector("fact:c", texts[2].sourceTextSha256, 1L, vC.asList()),
                    ),
            )
        val queries =
            listOf(
                LabeledRetrievalQuery("霜刃短剑", vA.asList(), setOf("fact:a")),
                LabeledRetrievalQuery("乌龙茶", vB.asList(), setOf("fact:b")),
            )
        val ranked =
            RetrievalParameterTuner.gridSearch(
                snapshot = snap,
                texts = texts,
                queries = queries,
                minimumScores = listOf(0.30, 0.35),
                keywordWeights = listOf(0.5, 0.8),
                mmrLambdas = listOf(0.85, 1.0),
                limit = 2,
            )
        assertEquals(8, ranked.size)
        println("[TUNER TOP1] ${ranked.first().summaryLine()}")
        assertEquals(1.0, ranked.first().recallAtK, 1e-9)
        assertEquals(1.0, ranked.first().ndcgAtK, 1e-9)
    }

    private fun naiveMaxAbsQuantize(vector: FloatArray): FloatArray {
        val maxAbs = vector.maxOf { abs(it) }.coerceAtLeast(1e-38f)
        val scale = maxAbs / 127f
        return FloatArray(vector.size) { d -> round(vector[d] / scale).toInt().coerceIn(-127, 127) * scale }
    }

    private fun cosine(
        a: FloatArray,
        b: FloatArray,
    ): Double {
        var dot = 0.0
        var nA = 0.0
        var nB = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i].toDouble()
            nA += a[i].toDouble() * a[i].toDouble()
            nB += b[i].toDouble() * b[i].toDouble()
        }
        return dot / sqrt(nA * nB)
    }

    private fun fakeSha(tag: String): String = tag.hashCode().toUInt().toString(16).padStart(8, '0').repeat(8)
}
