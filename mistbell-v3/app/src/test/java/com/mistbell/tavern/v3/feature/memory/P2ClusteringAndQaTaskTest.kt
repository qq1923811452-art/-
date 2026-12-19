@file:Suppress(
    "LongMethod",
    "LongParameterList",
    "MaxLineLength",
    "ktlint:standard:max-line-length",
)

package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.core.memory.ConsolidationCandidateGroup
import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.MemoryOrigin
import com.mistbell.tavern.v3.core.memory.MemoryOverride
import com.mistbell.tavern.v3.core.memory.MemoryQueryEnhancer
import com.mistbell.tavern.v3.core.memory.MemoryQueryIntent
import com.mistbell.tavern.v3.core.memory.MemoryTextProvider
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextService
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotProvider
import com.mistbell.tavern.v3.core.memory.VectorSnapshotReadResult
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryOverridePersistence
import com.mistbell.tavern.v3.core.storage.MemoryTextLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryTextPersistence
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactPersistence
import com.mistbell.tavern.v3.feature.embedding.EmbeddingBatch
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2InferenceEngine
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2MemoryRuntime
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingVectorCache
import com.mistbell.tavern.v3.feature.embedding.LiteRtLmEmbeddingGemma2Engine
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class P2ClusteringAndQaTaskTest {
    @Test
    fun p2ClustererSplitsTopicsDropsSingletonsCapsSizeAndFailsOpen() =
        runBlocking {
            val facts =
                listOf(
                    effective("f1", "矿道坍塌封锁北路", 1_000L),
                    effective("f2", "商队因矿道坍塌改道", 2_000L),
                    effective("f3", "矿道入口立了警戒牌", 3_000L),
                    effective("f4", "药师带来干薄荷", 4_000L),
                    effective("f5", "用干薄荷换取蓝墨水", 5_000L),
                    effective("f6", "每周三收购草药", 6_000L),
                    effective("f7", "旧都钟楼曾发生大火", 7_000L),
                    effective("f8", "学徒修好了门廊提灯", 8_000L),
                )
            val group = ConsolidationCandidateGroup("艾琳", "event", facts)
            val embedder: suspend (List<String>) -> List<List<Float>> = { texts ->
                texts.map { text ->
                    when {
                        "矿道" in text -> listOf(1f, 0f, 0f, 0f)
                        "薄荷" in text || "草药" in text -> listOf(0f, 1f, 0f, 0f)
                        "钟楼" in text -> listOf(0f, 0f, 1f, 0f)
                        else -> listOf(0f, 0f, 0f, 1f)
                    }
                }
            }

            val clusters = MemoryConsolidationClusterer.splitIntoClusters(group, embedder)
            assertEquals(2, clusters.size)
            assertEquals(listOf(3, 3), clusters.map { it.facts.size })
            val clusteredIds = clusters.flatMap { cluster -> cluster.facts.map { it.factId } }.toSet()
            assertEquals(setOf("f1", "f2", "f3", "f4", "f5", "f6"), clusteredIds)
            assertFalse("f7" in clusteredIds)
            assertFalse("f8" in clusteredIds)

            // Cluster size cap enforces <= maxClusterSize.
            val capped =
                MemoryConsolidationClusterer.splitIntoClusters(
                    group = group,
                    embedClustering = { texts -> texts.map { listOf(1f, 0f, 0f, 0f) } },
                    maxClusterSize = 3,
                )
            assertTrue(capped.all { it.facts.size <= 3 })

            // Embedder failure fails open to the original group.
            val fallback =
                MemoryConsolidationClusterer.splitIntoClusters(
                    group = group,
                    embedClustering = { throw IllegalStateException("engine not loaded") },
                )
            assertEquals(listOf(group), fallback)
        }

    @Test
    fun p2ConsolidationCoordinatorPreClustersGroupsAndProtectsUniqueSingletons() =
        runBlocking {
            val scopeId = "conv-p2-cluster"
            val initialFacts =
                listOf(
                    makeFact(scopeId, "t1", "艾琳", "event", "矿道坍塌封锁北路", 1_000L),
                    makeFact(scopeId, "t2", "艾琳", "event", "商队因矿道坍塌改道峡谷", 2_000L),
                    makeFact(scopeId, "t3", "艾琳", "event", "矿道入口竖起木制警戒牌", 3_000L),
                    makeFact(scopeId, "t4", "艾琳", "event", "矿道抢修队已进驻北境", 4_000L),
                    makeFact(scopeId, "t5", "艾琳", "event", "药师每周三送来干薄荷", 5_000L),
                    makeFact(scopeId, "t6", "艾琳", "event", "艾琳用蓝墨水交换薄荷与蜂蜜", 6_000L),
                    makeFact(scopeId, "t7", "艾琳", "event", "阁楼药柜囤积了三箱干薄荷", 7_000L),
                    makeFact(scopeId, "t8", "艾琳", "event", "草药配比记在铁匣账本里", 8_000L),
                    makeFact(scopeId, "t9", "艾琳", "event", "星象师遗落黄铜罗盘", 9_000L),
                    makeFact(scopeId, "t10", "艾琳", "event", "领航员对海盐过敏", 10_000L),
                    makeFact(scopeId, "t11", "艾琳", "event", "城西桥墩出现裂缝", 11_000L),
                    makeFact(scopeId, "t12", "艾琳", "event", "老船长留下泛黄海图", 12_000L),
                )
            val factStore = InMemoryTemporalFactStore(initialFacts)
            val textStore = InMemoryTextStore()
            val overrideStore = InMemoryOverrideStore()

            val llmFactBatchSizes = CopyOnWriteArrayList<Int>()
            val httpClient =
                OkHttpClient.Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            val buf = Buffer()
                            chain.request().body!!.writeTo(buf)
                            val userMsg = JSONObject(buf.readUtf8()).getJSONArray("messages").getJSONObject(1).getString("content")
                            val factsArr = JSONObject(userMsg).getJSONArray("facts")
                            llmFactBatchSizes += factsArr.length()
                            val firstVal = factsArr.getJSONObject(0).getString("value")
                            val mergedValue = if ("矿道" in firstVal) "北境矿道坍塌导致商队改道，现已设警戒牌并进驻抢修队" else "药师定期带干薄荷与蜂蜜来换蓝墨水，配比记在铁匣账本"
                            val payload =
                                """{"choices":[{"finish_reason":"stop","message":{"content":"{\"merged_facts\":[{\"subject\":\"艾琳\",\"predicate\":\"event\",\"value\":\"$mergedValue\",\"replaces\":[\"f1\",\"f2\",\"f3\",\"f4\"]}],\"drop_ids\":[]}"}}]}"""
                            Response.Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .body(payload.toResponseBody("application/json; charset=utf-8".toMediaType()))
                                .build()
                        },
                    )
                    .build()

            val providers =
                ProviderProfileSet(
                    profiles =
                        listOf(
                            ProviderProfile(
                                id = "mem-local",
                                kind = ProviderKind.MEMORY_EXTRACTION,
                                baseUrl = "http://127.0.0.1:18080/v1",
                                modelId = "test-model",
                                credentialHandle = null,
                            ),
                        ),
                    selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to "mem-local"),
                )
            val client =
                MemoryConsolidationClient(
                    providers = providers,
                    credentials = MemoryCredentialResolver { null },
                    client = httpClient,
                    options = MemoryExtractionOptions(useJsonMode = true, useStreaming = false),
                )
            val clusteringEmbedder: suspend (List<String>) -> List<List<Float>> = { texts ->
                texts.mapIndexed { idx, text ->
                    when {
                        "矿道" in text -> listOf(1f, 0f, 0f, 0f, 0f, 0f)
                        "薄荷" in text || "草药" in text -> listOf(0f, 1f, 0f, 0f, 0f, 0f)
                        else -> FloatArray(6) { dim -> if (dim == 2 + (idx % 4)) 1f else 0f }.asList()
                    }
                }
            }

            val coordinator =
                MemoryConsolidationCoordinator(
                    factStore = factStore,
                    memoryTextStore = textStore,
                    overrideStore = overrideStore,
                    consolidationClient = client,
                    clockMillis = { 20_000L },
                    clusteringEmbedder = clusteringEmbedder,
                )
            val summary = coordinator.consolidateScope(scopeId, fragmentThreshold = 12, maxLlmGroups = 3)

            // Only the 2 dense 4-fact clusters reached the LLM; the 4 singletons were skipped safely.
            assertEquals(listOf(4, 4), llmFactBatchSizes.toList())
            assertEquals(8, summary.llmRetracted)
            assertEquals(2, summary.llmMergedCreated)
            val activeValues =
                (factStore.load() as TemporalFactLoadResult.Loaded).facts
                    .filter(TemporalMemoryFact::isCurrent)
                    .map { it.value }
                    .toSet()
            assertEquals(6, activeValues.size)
            assertTrue("星象师遗落黄铜罗盘" in activeValues)
            assertTrue("领航员对海盐过敏" in activeValues)
            assertTrue("城西桥墩出现裂缝" in activeValues)
            assertTrue("老船长留下泛黄海图" in activeValues)
        }

    @Test
    fun p2QueryEnhancerDetectsChineseAndEnglishQuestionIntents() {
        val questions =
            listOf(
                "艾琳把霜刃短剑放哪了？",
                "领航员对什么过敏",
                "你记得我喜欢喝乌龙茶吗",
                "城西桥墩怎么了",
                "Where did we leave the compass",
                "What is her favorite tea?",
                "Did Erin lock the chest",
            )
        for (query in questions) {
            assertEquals("Expected QUESTION for: $query", MemoryQueryIntent.QUESTION, MemoryQueryEnhancer.detectQueryIntent(query))
        }

        val statements =
            listOf(
                "我们今天去博丽神社喝茶吧",
                "把那个拿出来",
                "Write a Python script for weather data",
                "艾琳擦拭着玻璃杯沿",
            )
        for (query in statements) {
            assertEquals("Expected SEARCH for: $query", MemoryQueryIntent.SEARCH, MemoryQueryEnhancer.detectQueryIntent(query))
        }
    }

    @Test
    fun p2QuestionQueriesUseQaTaskPrefixAndHighPriorityPreemption() =
        runBlocking {
            EmbeddingVectorCache.clear()
            val capturedInputs = CopyOnWriteArrayList<String>()
            val fakeEngine =
                object : EmbeddingGemma2InferenceEngine {
                    override val runtimeId: String = "fake-p2-qa-engine"

                    override suspend fun infer(formattedInputs: List<String>): EmbeddingBatch {
                        capturedInputs += formattedInputs
                        val vectors =
                            formattedInputs.map {
                                FloatArray(EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) { dim ->
                                    if (dim == 0) 1f else 0f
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
            val runtime = EmbeddingGemma2MemoryRuntime(adapter, verifiedModelSha256 = "c".repeat(64))

            val record = MemoryTextRecord("fact:tea", "艾琳 likes: 乌龙茶")
            val snapshot =
                VectorSnapshot(
                    modelId = runtime.modelId,
                    dimensions = 256,
                    records =
                        listOf(
                            StoredVector(
                                id = record.id,
                                sourceTextSha256 = record.sourceTextSha256,
                                createdAtEpochMillis = 1_000L,
                                values = FloatArray(256) { if (it == 0) 1f else 0f }.asList(),
                            ),
                        ),
                )
            val diagnostics = CopyOnWriteArrayList<String>()
            val service =
                VectorMemoryContextService(
                    snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Loaded(snapshot) },
                    embeddings = runtime,
                    textProvider = MemoryTextProvider { listOf(record) },
                    onDiagnostic = { event, detail -> diagnostics += "$event|$detail" },
                )

            val qaRes =
                service.retrieveForQuery(
                    query = "艾琳喜欢什么茶？",
                    activeEntityNames = setOf("艾琳"),
                    excludedRecordIds = emptySet(),
                    salienceBoostOverride = null,
                    isQuestionQuery = true,
                )
            assertTrue(qaRes is VectorMemoryContextResult.Ready)
            assertTrue(capturedInputs.any { it == "task: question answering | query: 艾琳喜欢什么茶？" })
            assertTrue(diagnostics.any { "task=qa;" in it })

            val searchRes =
                service.retrieveForQuery(
                    query = "艾琳今天在酒馆泡茶",
                    activeEntityNames = setOf("艾琳"),
                    excludedRecordIds = emptySet(),
                    salienceBoostOverride = null,
                    isQuestionQuery = false,
                )
            assertTrue(searchRes is VectorMemoryContextResult.Ready)
            assertTrue(capturedInputs.any { it == "task: search result | query: 艾琳今天在酒馆泡茶" })
            assertTrue(diagnostics.any { "task=retrieval;" in it })

            // Both search and QA foreground queries must qualify for high-priority NPU preemption.
            assertTrue(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf("task: search result | query: 茶")))
            assertTrue(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf("task: question answering | query: 茶？")))
            assertFalse(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf("title: 艾琳 | text: 乌龙茶")))
            EmbeddingVectorCache.clear()
        }

    private fun effective(
        factId: String,
        value: String,
        ts: Long,
    ): EffectiveMemory =
        EffectiveMemory(
            factId = factId,
            subject = "艾琳",
            predicate = "event",
            value = value,
            origin = MemoryOrigin.AUTOMATIC,
            revision = 0L,
            sourceTurnId = "t_$factId",
            observedAtEpochMillis = ts,
            updatedAtEpochMillis = null,
            isCurrent = true,
        )

    private fun makeFact(
        conversationId: String,
        turnId: String,
        subject: String,
        predicate: String,
        value: String,
        ts: Long,
    ): TemporalMemoryFact =
        TemporalMemoryFact(
            id =
                TemporalFactLedger.stableId(
                    TemporalFactObservation(conversationId, turnId, subject, predicate, value, ts),
                ),
            conversationId = conversationId,
            sourceTurnId = turnId,
            subject = subject,
            predicate = predicate,
            value = value,
            observedAtEpochMillis = ts,
            validFromEpochMillis = ts,
        )

    private class InMemoryTemporalFactStore(initial: List<TemporalMemoryFact>) : TemporalFactPersistence {
        private var facts: List<TemporalMemoryFact> = initial.toList()

        override fun save(facts: List<TemporalMemoryFact>) {
            this.facts = facts.toList()
        }

        override fun load(): TemporalFactLoadResult =
            if (facts.isEmpty()) TemporalFactLoadResult.Missing else TemporalFactLoadResult.Loaded(facts)
    }

    private class InMemoryTextStore : MemoryTextPersistence {
        private var records: List<MemoryTextRecord> = emptyList()

        override fun save(records: List<MemoryTextRecord>) {
            this.records = records.toList()
        }

        override fun load(): MemoryTextLoadResult =
            if (records.isEmpty()) MemoryTextLoadResult.Missing else MemoryTextLoadResult.Loaded(records)

        override fun update(transform: (List<MemoryTextRecord>) -> List<MemoryTextRecord>): List<MemoryTextRecord> {
            records = transform(records)
            return records
        }

        override fun loadMemoryTexts(): List<MemoryTextRecord> = records
    }

    private class InMemoryOverrideStore : MemoryOverridePersistence {
        private var overrides: List<MemoryOverride> = emptyList()

        override fun load(): MemoryOverrideLoadResult =
            if (overrides.isEmpty()) MemoryOverrideLoadResult.Missing else MemoryOverrideLoadResult.Loaded(overrides)

        override fun update(transform: (List<MemoryOverride>) -> List<MemoryOverride>): List<MemoryOverride> {
            overrides = transform(overrides)
            return overrides
        }
    }
}
