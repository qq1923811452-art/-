@file:Suppress(
    "LongMethod",
)

package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuildResult
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuilder
import com.mistbell.tavern.v3.core.memory.MemoryOrigin
import com.mistbell.tavern.v3.core.memory.MemoryProjection
import com.mistbell.tavern.v3.core.memory.MemoryTextProvider
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.PassageEmbeddingRuntime
import com.mistbell.tavern.v3.core.memory.QueryEmbeddingProvider
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.VectorDeltaProvider
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextService
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotProvider
import com.mistbell.tavern.v3.core.memory.VectorSnapshotReadResult
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import com.mistbell.tavern.v3.feature.worldbook.WorldbookSemanticSoftGate
import com.mistbell.tavern.v3.feature.worldbook.WorldbookVectorDiskCache
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class P1RetrievalAndWorldbookCacheTest {
    @Test
    fun p1QueryEnhancerCarriesContextIntoLegacyPromptWhilePreservingSystemPrefix() =
        runBlocking {
            val daggerRecord = MemoryTextRecord("fact:f2", "艾琳 has_item: 霜刃短剑")
            val snapshot =
                VectorSnapshot(
                    modelId = "m1",
                    dimensions = 4,
                    records = listOf(StoredVector("fact:f2", daggerRecord.sourceTextSha256, 1_000L, listOf(1f, 0f, 0f, 0f))),
                )
            val seenQuery = AtomicReference<String>("")
            val contextService =
                VectorMemoryContextService(
                    snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Loaded(snapshot) },
                    embeddings =
                        QueryEmbeddingProvider { query ->
                            seenQuery.set(query)
                            listOf(1f, 0f, 0f, 0f)
                        },
                    textProvider = MemoryTextProvider { listOf(daggerRecord) },
                )

            val capturedMessages = AtomicReference<List<PromptMessage>>(emptyList())
            val request =
                MemoryAwareChatRequest(
                    chatClient = fakeChatClient(),
                    memoryContext = contextService,
                    onRequestMessages = { capturedMessages.set(it) },
                )
            val inputMessages =
                listOf(
                    PromptMessage(PromptRole.SYSTEM, "STABLE_SYSTEM_PREFIX"),
                    PromptMessage(PromptRole.USER, "把那个拿出来"),
                )
            runStreamSync(
                request = request,
                messages = inputMessages,
                memoryQuery = "把那个拿出来",
                recentTurnSnippets = listOf("Assistant: 艾琳把霜刃短剑放进了铁匣里。"),
                activeEntityNames = setOf("艾琳", "霜刃短剑"),
                useStructuredPrompt = false,
            )

            assertTrue("Query enhancer must append prior context", seenQuery.get().contains("上文:"))
            assertTrue("Query enhancer must carry over entity", seenQuery.get().contains("霜刃短剑"))
            val sent = capturedMessages.get()
            assertEquals("STABLE_SYSTEM_PREFIX", sent.first().content)
            assertTrue(sent.last().content.contains(VectorMemoryPromptComposer.MEMORY_SECTION_HEADER))
            assertTrue(sent.last().content.contains("霜刃短剑"))
        }

    @Test
    fun p1StructuredPromptFlagEnablesPinnedCoreTimeTagsAndOneHopGraphWithoutMutatingSystem() =
        runBlocking {
            val now = 1_700_500_000_000L
            val threeDaysAgo = now - 3L * 24L * 3_600_000L
            val pinnedMemory =
                EffectiveMemory(
                    factId = "f1",
                    subject = "艾琳",
                    predicate = "boundary",
                    value = "禁止外人触碰地下铁匣",
                    origin = MemoryOrigin.MANUAL,
                    revision = 1L,
                    sourceTurnId = "t1",
                    observedAtEpochMillis = threeDaysAgo,
                    updatedAtEpochMillis = threeDaysAgo,
                    isCurrent = true,
                )
            val retrievedMemory =
                EffectiveMemory(
                    factId = "f2",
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
            val oneHopMemory =
                EffectiveMemory(
                    factId = "f3",
                    subject = "霜刃短剑",
                    predicate = "origin",
                    value = "领航员在北境矿道赠予艾琳",
                    origin = MemoryOrigin.AUTOMATIC,
                    revision = 0L,
                    sourceTurnId = "t3",
                    observedAtEpochMillis = threeDaysAgo,
                    updatedAtEpochMillis = null,
                    isCurrent = true,
                )

            val allMemories = listOf(pinnedMemory, retrievedMemory, oneHopMemory)
            val rec1 = MemoryTextRecord(MemoryProjection.factRecordId("f1"), pinnedMemory.displayText)
            val rec2 = MemoryTextRecord(MemoryProjection.factRecordId("f2"), retrievedMemory.displayText)
            val rec3 = MemoryTextRecord(MemoryProjection.factRecordId("f3"), oneHopMemory.displayText)
            // Only f1 and f2 match the query vector; f3 is orthogonal and can only enter via 1-hop graph.
            val snapshot =
                VectorSnapshot(
                    modelId = "m1",
                    dimensions = 4,
                    records =
                        listOf(
                            StoredVector(rec1.id, rec1.sourceTextSha256, threeDaysAgo, listOf(1f, 0f, 0f, 0f)),
                            StoredVector(rec2.id, rec2.sourceTextSha256, threeDaysAgo, listOf(0.95f, 0.31f, 0f, 0f)),
                            StoredVector(rec3.id, rec3.sourceTextSha256, threeDaysAgo, listOf(0f, 0f, 1f, 0f)),
                        ),
                )

            val contextService =
                VectorMemoryContextService(
                    snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Loaded(snapshot) },
                    embeddings = QueryEmbeddingProvider { listOf(1f, 0f, 0f, 0f) },
                    textProvider = MemoryTextProvider { listOf(rec1, rec2, rec3) },
                )
            val capturedMessages = AtomicReference<List<PromptMessage>>(emptyList())
            val capturedNotice = AtomicReference<String>("")
            val request =
                MemoryAwareChatRequest(
                    chatClient = fakeChatClient(),
                    memoryContext = contextService,
                    onMemoryStatus = { capturedNotice.set(it) },
                    onRequestMessages = { capturedMessages.set(it) },
                )
            val inputMessages =
                listOf(
                    PromptMessage(PromptRole.SYSTEM, "STABLE_SYSTEM_PREFIX"),
                    PromptMessage(PromptRole.USER, "她拿着什么武器？"),
                )
            runStreamSync(
                request = request,
                messages = inputMessages,
                memoryQuery = "她拿着什么武器？",
                activeMemories = allMemories,
                activeEntityNames = setOf("艾琳"),
                useStructuredPrompt = true,
                nowEpochMillis = now,
            )

            val sent = capturedMessages.get()
            assertEquals("STABLE_SYSTEM_PREFIX", sent.first().content)
            val userTail = sent.last().content
            assertTrue(userTail.contains("[核心记忆]"))
            assertTrue(userTail.contains("禁止外人触碰地下铁匣"))
            assertTrue(userTail.contains("[相关回忆]"))
            assertTrue(userTail.contains("[3天前] 艾琳 has_item: 霜刃短剑"))
            assertTrue(userTail.contains("[关联线索]"))
            assertTrue(userTail.contains("领航员在北境矿道赠予艾琳"))
            // Pinned core must not be duplicated inside [相关回忆].
            assertEquals(1, userTail.split("禁止外人触碰地下铁匣").size - 1)
            assertTrue(capturedNotice.get().contains("结构化记忆"))
        }

    @Test
    fun p1IncrementalBasePlusDeltaUpdatesDeltaWithoutRewritingBase() =
        runBlocking {
            val tempDir = Files.createTempDirectory("p1-base-delta-test").toFile()
            try {
                val baseFile = File(tempDir, "vectors.bin")
                val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(baseFile)
                val runtime =
                    object : PassageEmbeddingRuntime {
                        override val modelId: String = "m1"
                        override val dimensions: Int = 4

                        override suspend fun embed(text: String): List<Float> =
                            when {
                                text.contains("茶") -> listOf(1f, 0f, 0f, 0f)
                                text.contains("剑") -> listOf(0f, 1f, 0f, 0f)
                                else -> listOf(0f, 0f, 1f, 0f)
                            }
                    }

                val r1 = MemoryTextRecord("fact:1", "艾琳 likes: 乌龙茶")
                val rebuilder =
                    MemoryIndexRebuilder(
                        runtime = runtime,
                        saveSourceTexts = { },
                        saveSnapshot = { snap -> IncrementalVectorIndexPolicy.writeSnapshotAtomically(snap, baseFile) },
                    )
                val first =
                    rebuilder.rebuildIncremental(
                        records = listOf(r1),
                        base = null,
                        saveDelta = { delta -> IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile) },
                        clearDelta = { deltaFile.delete() },
                    )
                assertTrue(first is MemoryIndexRebuildResult.Success)
                val baseChecksumBefore = IncrementalVectorIndexPolicy.readSnapshotChecksum(baseFile)
                assertNotNull(baseChecksumBefore)
                assertFalse(deltaFile.exists())

                val r2 = MemoryTextRecord("fact:2", "艾琳 has_item: 霜刃短剑")
                val loadedBase = com.mistbell.tavern.v3.core.memory.VectorSnapshotCodec.decode(baseFile.readBytes())
                val second =
                    rebuilder.rebuildIncremental(
                        records = listOf(r1, r2),
                        base = loadedBase,
                        saveDelta = { delta -> IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile) },
                        clearDelta = { deltaFile.delete() },
                        baseSnapshotSha256 = baseChecksumBefore,
                    )
                assertTrue(second is MemoryIndexRebuildResult.Success)
                assertTrue("Small incremental update must write .delta", deltaFile.isFile)
                assertEquals(baseChecksumBefore, IncrementalVectorIndexPolicy.readSnapshotChecksum(baseFile))

                val service =
                    VectorMemoryContextService(
                        snapshots = VectorSnapshotProvider { VectorSnapshotReadResult.Loaded(loadedBase) },
                        embeddings = runtime,
                        textProvider = MemoryTextProvider { listOf(r1, r2) },
                        deltaProvider =
                            VectorDeltaProvider {
                                IncrementalVectorIndexPolicy.loadMatchingDelta(baseFile, deltaFile)
                            },
                    )
                val result = service.retrieveForQuery("霜刃短剑在哪里")
                assertTrue(result is com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult.Ready)
                val ready = result as com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult.Ready
                assertEquals(null, ready.degradedReason)
                assertEquals("fact:2", ready.memories.first().id)
            } finally {
                tempDir.deleteRecursively()
            }
        }

    @Test
    fun p1WorldbookDiskCacheReusesAcrossColdStartsInvalidatesOnDeleteAndEnforcesLru() =
        runBlocking {
            val cacheDir = Files.createTempDirectory("p1-wb-disk-cache-test").toFile()
            WorldbookSemanticSoftGate.clearCache()
            try {
                val bookId = "11111111-1111-1111-1111-111111111111"
                val e1 =
                    WorldBookEntry(
                        id = "e1",
                        bookId = bookId,
                        comment = "红魔馆",
                        content = "红魔馆位于雾之湖畔。",
                    )
                val e2 =
                    WorldBookEntry(
                        id = "e2",
                        bookId = bookId,
                        comment = "博丽神社",
                        content = "位于幻想乡东缘的神社。",
                    )

                val embedCalls = AtomicInteger(0)
                val embeddedTexts = CopyOnWriteArrayList<String>()
                val embedder: suspend (List<String>, List<String?>) -> List<List<Float>> = { texts, _ ->
                    embedCalls.incrementAndGet()
                    embeddedTexts += texts
                    texts.map { text ->
                        if (text.contains("红魔馆")) listOf(1f, 0f, 0f, 0f) else listOf(0f, 1f, 0f, 0f)
                    }
                }

                val firstHit =
                    WorldbookSemanticSoftGate.selectWithTitles(
                        candidates = listOf(e1, e2),
                        queryVector = listOf(1f, 0f, 0f, 0f),
                        embedDocuments = embedder,
                        remainingBudget = 1_000,
                        cacheNamespace = "model;policy=3",
                        diskCacheDir = cacheDir,
                    )
                assertEquals(listOf("e1"), firstHit.map { it.id })
                assertEquals(1, embedCalls.get())

                // Simulate cold process restart: wipe in-memory cache; disk cache must serve with 0 embeds.
                WorldbookSemanticSoftGate.clearCache()
                val coldRestartHit =
                    WorldbookSemanticSoftGate.selectWithTitles(
                        candidates = listOf(e1, e2),
                        queryVector = listOf(1f, 0f, 0f, 0f),
                        embedDocuments = embedder,
                        remainingBudget = 1_000,
                        cacheNamespace = "model;policy=3",
                        diskCacheDir = cacheDir,
                    )
                assertEquals(listOf("e1"), coldRestartHit.map { it.id })
                assertEquals("Cold restart must hit disk cache with zero embeds", 1, embedCalls.get())

                // Editing only e1's title (comment) re-embeds ONLY e1, keeping e2 from disk.
                WorldbookSemanticSoftGate.clearCache()
                embeddedTexts.clear()
                val editedE1 = e1.copy(comment = "红魔馆洋馆")
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(editedE1, e2),
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = embedder,
                    remainingBudget = 1_000,
                    cacheNamespace = "model;policy=3",
                    diskCacheDir = cacheDir,
                )
                assertEquals(2, embedCalls.get())
                assertEquals(listOf(editedE1.content), embeddedTexts.toList())

                // Deleting the book removes all disk cache files and invalidates memory cache.
                WorldbookSemanticSoftGate.invalidateBook(bookId)
                val deletedFiles = WorldbookVectorDiskCache.deleteForBook(cacheDir, bookId)
                assertEquals(1, deletedFiles)
                assertEquals(0, WorldbookVectorDiskCache.deleteForBook(cacheDir, bookId))

                // LRU eviction keeps at most MAX_CACHED_FILES on disk.
                repeat(WorldbookVectorDiskCache.MAX_CACHED_FILES + 4) { idx ->
                    val syntheticBook =
                        WorldBookEntry(
                            id = "entry-$idx",
                            bookId = "book-$idx",
                            comment = "标题$idx",
                            content = "内容$idx",
                        )
                    WorldbookSemanticSoftGate.selectWithTitles(
                        candidates = listOf(syntheticBook),
                        queryVector = listOf(1f, 0f, 0f, 0f),
                        embedDocuments = { texts, _ -> texts.map { listOf(1f, 0f, 0f, 0f) } },
                        remainingBudget = 1_000,
                        cacheNamespace = "model;policy=3",
                        diskCacheDir = cacheDir,
                    )
                }
                val binFiles =
                    cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }.orEmpty()
                assertTrue(
                    "Disk cache exceeded LRU cap: ${binFiles.size}",
                    binFiles.size <= WorldbookVectorDiskCache.MAX_CACHED_FILES,
                )
            } finally {
                WorldbookSemanticSoftGate.clearCache()
                cacheDir.deleteRecursively()
            }
        }

    private fun fakeChatClient(): OpenAiCompatibleChatClient {
        val profile =
            ProviderProfile(
                id = "chat-local",
                kind = ProviderKind.CHAT,
                baseUrl = "http://127.0.0.1:18080/v1",
                modelId = "test-chat",
                credentialHandle = null,
            )
        val providers =
            ProviderProfileSet(
                profiles = listOf(profile),
                selectedProfileIds = mapOf(ProviderKind.CHAT to profile.id),
            )
        val httpClient =
            OkHttpClient.Builder()
                .addInterceptor(
                    Interceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(
                                """{"choices":[{"finish_reason":"stop","message":{"content":"好的"}}]}"""
                                    .toResponseBody("application/json; charset=utf-8".toMediaType()),
                            )
                            .build()
                    },
                )
                .build()
        return OpenAiCompatibleChatClient(
            providers = providers,
            credentials = CredentialResolver { null },
            client = httpClient,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun runStreamSync(
        request: MemoryAwareChatRequest,
        messages: List<PromptMessage>,
        memoryQuery: String,
        recentTurnSnippets: List<String> = emptyList(),
        activeMemories: List<EffectiveMemory> = emptyList(),
        activeEntityNames: Set<String> = emptySet(),
        useStructuredPrompt: Boolean = false,
        nowEpochMillis: Long = System.currentTimeMillis(),
    ) {
        val latch = CountDownLatch(1)
        val observer =
            object : ChatStreamObserver {
                override fun onDelta(text: String) = Unit

                override fun onComplete() = latch.countDown()

                override fun onFailure(failure: ChatStreamFailure) = latch.countDown()
            }
        request.stream(
            messages = messages,
            observer = observer,
            options = ChatGenerationOptions(stream = false),
            memoryQuery = memoryQuery,
            recentTurnSnippets = recentTurnSnippets,
            activeMemories = activeMemories,
            activeEntityNames = activeEntityNames,
            useStructuredPrompt = useStructuredPrompt,
            nowEpochMillis = nowEpochMillis,
        )
        assertTrue("Chat stream did not complete in test", latch.await(10, TimeUnit.SECONDS))
    }
}
