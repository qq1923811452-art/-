@file:Suppress("LongMethod", "MagicNumber")

package com.mistbell.tavern.v3.feature.embedding

import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuildResult
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuilder
import com.mistbell.tavern.v3.core.memory.MemoryPassageTitleExtractor
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.VectorDeltaSegment
import com.mistbell.tavern.v3.core.memory.VectorMemoryRetriever
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import com.mistbell.tavern.v3.feature.worldbook.WorldbookSemanticSoftGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class P0TitleAndEraVectorTest {
    @Test
    fun policyVersion3InvalidatesLegacyPolicy2SnapshotIdentity() {
        val sha = "a".repeat(64)
        assertEquals(3, EmbeddingGemma2TextPolicy.POLICY_VERSION)
        val currentId = EmbeddingGemma2MemoryRuntime.snapshotIdentity(EmbeddingGemma2TextPolicy.MODEL_ID, sha)
        val legacyId =
            EmbeddingGemma2MemoryRuntime.snapshotIdentity(
                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                modelSha256 = sha,
                policyVersion = 2,
            )
        assertTrue(currentId.contains(";policy=3;"))
        assertFalse(currentId == legacyId)
    }

    @Test
    fun memoryPassageTitleExtractorFormatsFactsScenesAndEraEpisodesAsSingleLine() {
        val factRecord = MemoryTextRecord("fact:f1", "艾琳 has_item: 银钥匙")
        assertEquals("艾琳 · has_item", MemoryPassageTitleExtractor.extract(factRecord))

        val sceneRecord =
            MemoryTextRecord(
                "scene:abc:chunk:0",
                "[剧情脉络] 艾琳在矿道找到旧地图\n[片段] User: 我们去看看",
            )
        assertEquals("剧情脉络 · 艾琳在矿道找到旧地图", MemoryPassageTitleExtractor.extract(sceneRecord))

        val eraRecord =
            MemoryTextRecord(
                "era-scene:t9",
                "[第3日 14:00 · 博丽神社 · 日常 · 角色:灵梦] 互动:闲聊 | 你:喝茶 → 灵梦:坐下吧",
            )
        assertEquals(
            "第3日 14:00 · 博丽神社 · 日常 · 角色:灵梦",
            MemoryPassageTitleExtractor.extract(eraRecord),
        )

        val genericRecord = MemoryTextRecord("custom:1", "普通文本记录")
        assertNull(MemoryPassageTitleExtractor.extract(genericRecord))
    }

    @Test
    fun rebuilderAndEraBaseDeltaLifecycleForwardRealDocumentTitles() =
        runBlocking {
            EmbeddingVectorCache.clear()
            val capturedInputs = CopyOnWriteArrayList<String>()
            val fakeEngine =
                object : EmbeddingGemma2InferenceEngine {
                    override val runtimeId: String = "fake-p0-engine"

                    override suspend fun infer(formattedInputs: List<String>): EmbeddingBatch {
                        capturedInputs += formattedInputs
                        val vectors =
                            formattedInputs.map { formatted ->
                                FloatArray(EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) { dim ->
                                    when {
                                        dim == 0 && formatted.contains("银钥匙") -> 1f
                                        dim == 1 && formatted.contains("博丽神社") -> 1f
                                        dim == 2 && formatted.contains("红魔馆") -> 1f
                                        dim == 3 -> 0.01f
                                        else -> 0f
                                    }
                                }.asList()
                            }
                        return EmbeddingBatch(
                            vectors = vectors,
                            status =
                                InferenceRuntimeStatus(
                                    phase = InferencePhase.READY,
                                    modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                                    backend = InferenceBackend.CPU,
                                    runtimeId = runtimeId,
                                    backendEvidence = BackendEvidence.CONFIGURED_ONLY,
                                ),
                        )
                    }
                }

            val adapter = EmbeddingGemma2RuntimeAdapter(engine = fakeEngine, outputDimensions = 256)
            val runtime = EmbeddingGemma2MemoryRuntime(adapter, verifiedModelSha256 = "b".repeat(64))

            val tempDir = Files.createTempDirectory("p0-era-vector-test").toFile()
            try {
                val baseFile = File(tempDir, "era-vectors.bin")
                val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(baseFile)
                var persistedBase: VectorSnapshot? = null
                var persistedDelta: VectorDeltaSegment? = null

                val initialRecords =
                    listOf(
                        MemoryTextRecord("fact:1", "艾琳 has_item: 银钥匙"),
                        MemoryTextRecord(
                            "era-scene:ep1",
                            "[第1日 09:00 · 博丽神社 · 日常 · 角色:灵梦] 互动:喝茶 | 灵梦:欢迎来到神社",
                        ),
                    )
                val rebuilder =
                    MemoryIndexRebuilder(
                        runtime = runtime,
                        saveSourceTexts = { },
                        saveSnapshot = { snapshot ->
                            IncrementalVectorIndexPolicy.writeSnapshotAtomically(snapshot, baseFile)
                            persistedBase = snapshot
                        },
                    )
                val firstResult =
                    rebuilder.rebuildIncremental(
                        records = initialRecords,
                        base = null,
                        saveDelta = { delta ->
                            IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile)
                            persistedDelta = delta
                        },
                        clearDelta = { deltaFile.delete() },
                    )
                assertTrue(firstResult is MemoryIndexRebuildResult.Success)
                assertNotNull(persistedBase)
                assertTrue(
                    capturedInputs.any { it.startsWith("title: 艾琳 · has_item | text: ") },
                )
                assertTrue(
                    capturedInputs.any {
                        it.startsWith("title: 第1日 09:00 · 博丽神社 · 日常 · 角色:灵梦 | text: ")
                    },
                )

                // Incremental Era episode update writes a base-bound .delta without rewriting base.
                val updatedRecords =
                    initialRecords +
                        MemoryTextRecord(
                            "era-scene:ep2",
                            "[第2日 15:00 · 红魔馆 · 日常 · 角色:咲夜] 互动:闲聊 | 咲夜:红茶已经泡好了",
                        )
                val baseSha = IncrementalVectorIndexPolicy.readSnapshotChecksum(baseFile)
                val secondResult =
                    rebuilder.rebuildIncremental(
                        records = updatedRecords,
                        base = persistedBase,
                        existingDelta = persistedDelta,
                        saveDelta = { delta ->
                            IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile)
                            persistedDelta = delta
                        },
                        clearDelta = { deltaFile.delete() },
                        baseSnapshotSha256 = baseSha,
                    )
                assertTrue(secondResult is MemoryIndexRebuildResult.Success)
                val loadedDelta = IncrementalVectorIndexPolicy.loadMatchingDelta(baseFile, deltaFile)
                assertNotNull(loadedDelta)
                assertEquals(1, loadedDelta!!.upserts.size)
                assertTrue(
                    capturedInputs.any {
                        it.startsWith("title: 第2日 15:00 · 红魔馆 · 日常 · 角色:咲夜 | text: ")
                    },
                )

                // Vector retrieval over Base + Delta finds the newly appended Era episode.
                val queryForRedMansion = FloatArray(256) { if (it == 2) 1f else 0f }.asList()
                val hits =
                    VectorMemoryRetriever.retrieve(
                        snapshot = persistedBase!!,
                        queryVector = queryForRedMansion,
                        texts = updatedRecords,
                        limit = 2,
                        minimumScore = 0.5,
                        delta = loadedDelta,
                    )
                assertEquals("era-scene:ep2", hits.first().id)
            } finally {
                EmbeddingVectorCache.clear()
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun worldbookSoftGateExtractsTitlesAndIsolatesCacheByNamespaceAndDimensions() =
        runBlocking {
            WorldbookSemanticSoftGate.clearCache()
            val entryComment =
                WorldBookEntry(
                    id = "wb-1",
                    bookId = "book-1",
                    comment = "红魔馆设定",
                    keys = listOf("红魔馆", "蕾米莉亚"),
                    content = "红魔馆坐落在雾之湖畔。",
                )
            val entryKeysOnly =
                WorldBookEntry(
                    id = "wb-2",
                    bookId = "book-1",
                    comment = "",
                    keys = listOf("博丽神社", "灵梦", "结界", "多余键"),
                    content = "位于幻想乡东缘的神社。",
                )
            val entryContentFallback =
                WorldBookEntry(
                    id = "wb-3",
                    bookId = "book-1",
                    comment = "",
                    keys = emptyList(),
                    content = "魔法森林深处的雾雨魔法店\n第二行详细描述",
                )
            assertEquals("红魔馆设定", WorldbookSemanticSoftGate.titleFor(entryComment))
            assertEquals("博丽神社 / 灵梦 / 结界", WorldbookSemanticSoftGate.titleFor(entryKeysOnly))
            assertEquals("魔法森林深处的雾雨魔法店", WorldbookSemanticSoftGate.titleFor(entryContentFallback))

            val embedCalls = AtomicInteger(0)
            val seenTitles = CopyOnWriteArrayList<String?>()
            val selectedV3 =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(entryComment, entryKeysOnly),
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = { docs, titles ->
                        embedCalls.incrementAndGet()
                        seenTitles += titles
                        docs.map { listOf(1f, 0f, 0f, 0f) }
                    },
                    remainingBudget = 1_000,
                    cacheNamespace = "model;policy=3|dims=4",
                )
            assertEquals(2, selectedV3.size)
            assertEquals(listOf("红魔馆设定", "博丽神社 / 灵梦 / 结界"), seenTitles.toList())
            assertEquals(1, embedCalls.get())

            // Same namespace + dims hits cache without re-embedding.
            WorldbookSemanticSoftGate.selectWithTitles(
                candidates = listOf(entryComment, entryKeysOnly),
                queryVector = listOf(1f, 0f, 0f, 0f),
                embedDocuments = { docs, _ ->
                    embedCalls.incrementAndGet()
                    docs.map { listOf(1f, 0f, 0f, 0f) }
                },
                remainingBudget = 1_000,
                cacheNamespace = "model;policy=3|dims=4",
            )
            assertEquals(1, embedCalls.get())

            // Switching policy/model namespace or dimensions invalidates cache cleanly.
            WorldbookSemanticSoftGate.selectWithTitles(
                candidates = listOf(entryComment, entryKeysOnly),
                queryVector = listOf(1f, 0f, 0f, 0f),
                embedDocuments = { docs, _ ->
                    embedCalls.incrementAndGet()
                    docs.map { listOf(1f, 0f, 0f, 0f) }
                },
                remainingBudget = 1_000,
                cacheNamespace = "model;policy=4|dims=4",
            )
            assertEquals(2, embedCalls.get())

            WorldbookSemanticSoftGate.clearCache()
        }
}
