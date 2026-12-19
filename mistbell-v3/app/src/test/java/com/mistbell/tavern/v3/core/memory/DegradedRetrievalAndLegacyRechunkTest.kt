package com.mistbell.tavern.v3.core.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DegradedRetrievalAndLegacyRechunkTest {
    @Test
    fun degradedKeywordFallbackRejectsWeakSingleBigramNoiseDuringRebuildWindow() =
        runBlocking {
            val corpus =
                (1..40).map { idx ->
                    MemoryTextRecord(
                        id = "fact:noise_$idx",
                        text = "角色$idx event: 之后看着窗外雨滴落下来，时候不早便收起灯盏休息",
                    )
                }
            val diagnostics = CopyOnWriteArrayList<String>()
            val service =
                VectorMemoryContextService(
                    snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Incompatible("policy=2 -> 3") },
                    embeddings = QueryEmbeddingProvider { listOf(1f, 0f, 0f, 0f) },
                    textProvider = MemoryTextProvider { corpus },
                    minimumScore = 0.35,
                    onDiagnostic = { event, detail -> diagnostics += "$event|$detail" },
                )

            // Shares only weak filler bigrams ("看着", "之后", "时候") while core entities are absent.
            val result = service.retrieveForQuery("黄铜罗盘还在地下蓄水池吗，刚才看着之后时候不早了")
            assertTrue(
                "Weak single-bigram noise must not be injected during degraded rebuild window",
                result is VectorMemoryContextResult.Unavailable &&
                    result.reason == VectorMemoryContextResult.Reason.SNAPSHOT_INCOMPATIBLE,
            )
            assertTrue(diagnostics.any { "memory.retrieval.degraded" in it && "hits=0;" in it })
        }

    @Test
    fun degradedKeywordFallbackKeepsStrongKeywordMatchesAndDropsWeakTail() =
        runBlocking {
            val noiseCorpus =
                (1..40).map { idx ->
                    MemoryTextRecord(
                        id = "fact:noise_$idx",
                        text = "角色$idx event: 之后看着窗外雨滴落下来，时候不早便收起灯盏休息",
                    )
                }
            val strongMatch =
                MemoryTextRecord(
                    id = "fact:compass",
                    text = "星象师 note: 留下的黄铜罗盘藏在地下蓄水池暗门背后",
                )
            val diagnostics = CopyOnWriteArrayList<String>()
            val service =
                VectorMemoryContextService(
                    snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Incompatible("policy=2 -> 3") },
                    embeddings = QueryEmbeddingProvider { listOf(1f, 0f, 0f, 0f) },
                    textProvider = MemoryTextProvider { noiseCorpus + strongMatch },
                    minimumScore = 0.35,
                    onDiagnostic = { event, detail -> diagnostics += "$event|$detail" },
                )

            val result = service.retrieveForQuery("黄铜罗盘还在地下蓄水池吗，刚才看着之后时候不早了")
            assertTrue(result is VectorMemoryContextResult.Ready)
            val ready = result as VectorMemoryContextResult.Ready
            assertEquals(VectorMemoryContextResult.Reason.SNAPSHOT_INCOMPATIBLE, ready.degradedReason)
            // Only the genuine strong match passes the degraded threshold; the 40 weak noise docs are dropped.
            assertEquals(listOf("fact:compass"), ready.memories.map(RetrievedMemory::id))
            assertTrue(diagnostics.any { "memory.retrieval.degraded" in it && "minKwCoverage=" in it })
        }

    @Test
    fun legacyOversizedSceneRecordsAreRechunkedLosslesslyAndIdempotently() {
        val tailMarker = "TAIL_SECRET_MARKER_北境密道钥匙"
        val longBody =
            buildString {
                repeat(95) { idx ->
                    append("User: 第").append(idx).append("段探索记事，穿过矿道与石阶继续向前。")
                    append("Assistant: 艾琳记下通道走向并提醒注意潮湿石壁。\n")
                }
                append("User: 最终在尽头找到").append(tailMarker)
            }
        assertTrue(longBody.length > 3_000)

        val oversizedScene =
            MemoryTextRecord(
                id = "scene:abcd1234abcd1234:chunk:0",
                text = "[剧情脉络] 艾琳与旅人深入北境矿道探索旧址\n[片段] $longBody",
            )
        val normalScene =
            MemoryTextRecord(
                id = "scene:1111222233334444:chunk:0",
                text = "[剧情脉络] 酒馆闲聊\n[片段] User: 喝杯茶\nAssistant: 好。",
            )
        val factRecord = MemoryTextRecord("fact:f1", "艾琳 likes: 乌龙茶")
        val llmSummary = MemoryTextRecord("scene:llm:9999aaaa:turns:t1,t2", "[剧情脉络] 两人约好明日出发")
        val input = listOf(oversizedScene, normalScene, factRecord, llmSummary)

        val diagnostic = MacroSceneChunker.describeOversizedRecords(input)
        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.contains("count=1;"))
        assertTrue(diagnostic.contains("byType=scene:1"))

        val migrated = MacroSceneChunker.rechunkOversizedSceneRecords(input)
        assertNull(MacroSceneChunker.describeOversizedRecords(migrated))

        val rechunkedChildren = migrated.filter { it.id.startsWith("scene:abcd1234abcd1234:chunk:0:sub:") }
        assertTrue("Oversized scene must split into multiple 512-token-safe chunks", rechunkedChildren.size >= 8)
        assertTrue(rechunkedChildren.all { it.text.length <= MacroSceneChunker.MAX_INDEXABLE_SCENE_CHARS })
        assertTrue(rechunkedChildren.all { it.text.startsWith("[剧情脉络] ") && it.text.contains("\n[片段] ") })
        assertTrue(
            "Tail content beyond 725 chars must be preserved across sub-chunks",
            rechunkedChildren.any { tailMarker in it.text },
        )

        // Non-oversized scene, facts, and LLM summaries stay untouched.
        assertTrue(normalScene in migrated)
        assertTrue(factRecord in migrated)
        assertTrue(llmSummary in migrated)

        // Re-running migration is strictly idempotent.
        assertEquals(migrated, MacroSceneChunker.rechunkOversizedSceneRecords(migrated))
    }
}
