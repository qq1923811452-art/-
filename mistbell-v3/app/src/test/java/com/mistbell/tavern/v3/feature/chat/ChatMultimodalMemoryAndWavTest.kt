package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.VectorDeltaCodec
import com.mistbell.tavern.v3.core.memory.VectorDeltaSegment
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextService
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCodec
import com.mistbell.tavern.v3.core.memory.VectorSnapshotReadResult
import com.mistbell.tavern.v3.core.storage.VectorSnapshotLoadResult
import com.mistbell.tavern.v3.feature.embedding.EmbeddingBatch
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityCapabilities
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.feature.embedding.EmbeddingVectorCache
import com.mistbell.tavern.v3.feature.embedding.MultimodalEmbeddingGemma2Engine
import com.mistbell.tavern.v3.feature.embedding.MultimodalEmbeddingItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChatMultimodalMemoryAndWavTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        EmbeddingVectorCache.clear()
        tempDir = Files.createTempDirectory("chat-mm-test").toFile()
    }

    @After
    fun tearDown() {
        EmbeddingVectorCache.clear()
        tempDir.deleteRecursively()
    }

    @Test
    fun wavAudioCodecEncodesValidMono16kHeaderAndCalculatesDuration() {
        // 1.5 seconds of 16 kHz mono 16-bit PCM = 48,000 bytes
        val pcm = ByteArray(48_000) { idx -> (idx and 0x7F).toByte() }
        val wav = WavAudioCodec.encodePcm16Mono16k(pcm)

        assertEquals(WavAudioCodec.HEADER_BYTES + pcm.size, wav.size)
        assertTrue(WavAudioCodec.isValidMono16kWav(wav))
        assertEquals(1_500L, WavAudioCodec.durationMillis(wav))

        val corrupt = wav.copyOf()
        corrupt[0] = 'X'.code.toByte()
        assertFalse(WavAudioCodec.isValidMono16kWav(corrupt))
    }

    @Test
    fun wavAudioCodecRejectsUnalignedOddDataLength() {
        val pcm = ByteArray(32_000) { 1 }
        val valid = WavAudioCodec.encodePcm16Mono16k(pcm)
        val odd = valid.copyOf(valid.size - 1)
        // Patch data chunk size at offset 40 to match odd payload length.
        java.nio.ByteBuffer.wrap(odd, 40, 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(pcm.size - 1)
        assertFalse(WavAudioCodec.isValidMono16kWav(odd))
    }

    @Test
    fun attachmentJsonRoundTripAndRequiredModalitiesWork() {
        val image =
            ChatMediaAttachment(
                id = "att-1",
                kind = ChatMediaKind.IMAGE,
                fileName = "abcdef0123456789.img",
                sizeBytes = 12_345L,
            )
        val audio =
            ChatMediaAttachment(
                id = "att-2",
                kind = ChatMediaKind.AUDIO,
                fileName = "0123456789abcdef.wav",
                durationMillis = 4_200L,
                sizeBytes = 134_444L,
            )
        assertEquals(image, ChatMediaAttachment.fromJson(image.toJson()))
        assertEquals(audio, ChatMediaAttachment.fromJson(audio.toJson()))

        assertEquals(EmbeddingModalityConfig.TEXT_ONLY, ChatMultimodalMemoryCoordinator.requiredModalities(emptyList()))
        assertEquals(EmbeddingModalityConfig.VISION, ChatMultimodalMemoryCoordinator.requiredModalities(listOf(image)))
        assertEquals(EmbeddingModalityConfig.AUDIO, ChatMultimodalMemoryCoordinator.requiredModalities(listOf(audio)))
        assertEquals(EmbeddingModalityConfig.ALL, ChatMultimodalMemoryCoordinator.requiredModalities(listOf(image, audio)))
    }

    @Test
    fun captionlessDistinctImagesProduceDistinctAnchorHashes() {
        val imgA = ChatMediaAttachment(id = "1", kind = ChatMediaKind.IMAGE, fileName = "aaaa1111bbbb2222.img")
        val imgB = ChatMediaAttachment(id = "2", kind = ChatMediaKind.IMAGE, fileName = "cccc3333dddd4444.img")
        val recA = MemoryTextRecord("media:img:1", ChatMultimodalMemoryCoordinator.formatMediaAnchorText(imgA, null, 1_700_000_000_000L))
        val recB = MemoryTextRecord("media:img:2", ChatMultimodalMemoryCoordinator.formatMediaAnchorText(imgB, null, 1_700_000_000_000L))
        assertTrue(recA.sourceTextSha256 != recB.sourceTextSha256)
    }

    @Test
    fun vectorMemoryContextSupportsCrossModalQueryOverrideEvenWithBlankText() =
        runBlocking {
            val catPhotoRecord =
                MemoryTextRecord(
                    id = "media:img:cat-1",
                    text = "[图片记忆 2026-12-14 08:30 #abcd1234] 用户发送了图片：橘猫在窗台晒太阳",
                )
            val ramenFactRecord =
                MemoryTextRecord(
                    id = "fact:ramen-1",
                    text = "用户 喜欢吃: 豚骨拉面",
                )
            val snapshot =
                VectorSnapshot(
                    modelId = "test-mm-model",
                    dimensions = 4,
                    records =
                        listOf(
                            StoredVector(catPhotoRecord.id, catPhotoRecord.sourceTextSha256, 100L, listOf(1f, 0f, 0f, 0f)),
                            StoredVector(ramenFactRecord.id, ramenFactRecord.sourceTextSha256, 200L, listOf(0f, 1f, 0f, 0f)),
                        ),
                )
            val service =
                VectorMemoryContextService(
                    snapshots = { VectorSnapshotReadResult.Loaded(snapshot) },
                    embeddings = { error("Text embedder should not run when queryVectorOverride is supplied") },
                    textProvider = { listOf(catPhotoRecord, ramenFactRecord) },
                    minimumScore = 0.5,
                )

            // Cross-modal image query (blank text!) recalls matching ramen fact via vector override.
            val result =
                service.retrieveForQuery(
                    query = "",
                    activeEntityNames = emptySet(),
                    excludedRecordIds = emptySet(),
                    queryVectorOverride = listOf(0f, 1f, 0f, 0f),
                )
            assertTrue(result is VectorMemoryContextResult.Ready)
            val memories = (result as VectorMemoryContextResult.Ready).memories
            assertEquals(listOf(ramenFactRecord.id), memories.map { it.id })
        }

    @Test
    fun computeTurnQueryVectorEmbedsAudioAttachmentViaMultimodalAdapter() =
        runBlocking {
            val mediaStore = ChatMediaStore(tempDir)
            val wav = WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 1 })
            val savedAudio = mediaStore.saveAudioWav(wav)

            val fakeEngine = FakeAudioVisionEngine()
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = fakeEngine, outputDimensions = 768)
            val queryVec =
                ChatMultimodalMemoryCoordinator.computeTurnQueryVector(
                    attachments = listOf(savedAudio),
                    userCaption = "听听这段旋律",
                    mediaStore = mediaStore,
                    adapter = adapter,
                )
            assertNotNull(queryVec)
            assertEquals(768, queryVec!!.size)
            assertEquals(1, fakeEngine.calls)
            assertTrue(fakeEngine.lastHadAudio)
        }

    @Test
    fun attachmentSidecarIndexPersistsAndDeletesPerConversation() {
        val indexStore = ChatMediaAttachmentIndexStore(tempDir)
        val att = ChatMediaAttachment(id = "a1", kind = ChatMediaKind.IMAGE, fileName = "face1234.img", sizeBytes = 42L)
        indexStore.putMessageAttachments("conv-1", "msg-1", listOf(att))

        val loaded = indexStore.loadForConversation("conv-1")
        assertEquals(listOf(att), loaded["msg-1"])

        indexStore.removeMessageAttachments("conv-1", "msg-1")
        assertTrue(indexStore.loadForConversation("conv-1").isEmpty())

        indexStore.putMessageAttachments("conv-1", "msg-2", listOf(att))
        indexStore.deleteConversation("conv-1")
        assertTrue(indexStore.loadForConversation("conv-1").isEmpty())

        // Verify IncrementalVectorIndexPolicy file helper stays clean with delta coexistence.
        assertEquals("snap.bin.delta", IncrementalVectorIndexPolicy.deltaFileFor(File(tempDir, "snap.bin")).name)
    }

    @Test
    fun ingestAttachmentsMergesStandaloneDeltaWhenBaseSnapshotIsMissing() =
        runBlocking {
            val mediaStore = ChatMediaStore(tempDir)
            val savedAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 2 }))
            val vectorFile = File(tempDir, "scope-vectors.bin")
            val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)

            val existingFact = MemoryTextRecord("fact:old-1", "用户 喜欢: 乌龙茶")
            val existingVec =
                StoredVector(
                    id = existingFact.id,
                    sourceTextSha256 = existingFact.sourceTextSha256,
                    createdAtEpochMillis = 100L,
                    values = FloatArray(768) { idx -> if (idx == 0) 1f else 0f }.asList(),
                )
            IncrementalVectorIndexPolicy.writeDeltaAtomically(
                VectorDeltaSegment(
                    modelId = "test-model",
                    dimensions = 768,
                    upserts = listOf(existingVec),
                    baseSnapshotSha256 = null,
                ),
                deltaFile,
            )

            val persistence = InMemoryMultimodalPersistence(vectorFile, mutableListOf(existingFact))
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = FakeAudioVisionEngine(), outputDimensions = 768)
            val result =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(savedAudio),
                    userCaption = "喝茶时录的旋律",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = persistence,
                    vectorFile = vectorFile,
                    deltaFile = deltaFile,
                    scopeId = "scope-missing-standalone",
                )

            assertEquals(1, result.ingestedCount)
            assertTrue(result.compacted)
            assertTrue(vectorFile.isFile)
            assertFalse("Standalone delta must be cleaned up after initial snapshot creation", deltaFile.exists())
            val snapshot = VectorSnapshotCodec.decode(vectorFile.readBytes())
            val ids = snapshot.records.map(StoredVector::id).toSet()
            assertTrue("Existing standalone delta vector must be preserved", existingFact.id in ids)
            assertTrue(ChatMultimodalMemoryCoordinator.mediaRecordId(savedAudio) in ids)
        }

    @Test
    @Suppress("LongMethod")
    fun ingestAttachmentsAppendsBaseBoundDeltaAndCompactsAtThreshold() =
        runBlocking {
            val mediaStore = ChatMediaStore(tempDir)
            val vectorFile = File(tempDir, "compact-vectors.bin")
            val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)
            val baseRecords =
                (1..10).map { idx ->
                    MemoryTextRecord("fact:base-$idx", "基础事实 $idx")
                }
            val baseVectors =
                baseRecords.map { rec ->
                    StoredVector(
                        id = rec.id,
                        sourceTextSha256 = rec.sourceTextSha256,
                        createdAtEpochMillis = 10L,
                        values = FloatArray(768) { i -> if (i == 0) 1f else 0f }.asList(),
                    )
                }
            IncrementalVectorIndexPolicy.writeSnapshotAtomically(
                VectorSnapshot(modelId = "test-model", dimensions = 768, records = baseVectors),
                vectorFile,
            )

            val persistence = InMemoryMultimodalPersistence(vectorFile, baseRecords.toMutableList())
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = FakeAudioVisionEngine(), outputDimensions = 768)

            // First audio ingest stays in base-bound delta (1 entry < 16 threshold).
            val firstAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 3 }))
            val firstResult =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(firstAudio),
                    userCaption = "第一段语音",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = persistence,
                    vectorFile = vectorFile,
                    deltaFile = deltaFile,
                    scopeId = "scope-delta-compact",
                )
            assertEquals(1, firstResult.ingestedCount)
            assertFalse(firstResult.compacted)
            assertTrue(deltaFile.isFile)
            val delta = VectorDeltaCodec.decode(deltaFile.readBytes())
            assertEquals(IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile), delta.baseSnapshotSha256)

            // Seed 14 more delta upserts so the next ingest hits 16 entries (16*10 >= 10) and compacts.
            val fillerUpserts =
                (1..14).map { idx ->
                    val rec = MemoryTextRecord("fact:delta-$idx", "增量事实 $idx")
                    persistence.records += rec
                    StoredVector(
                        id = rec.id,
                        sourceTextSha256 = rec.sourceTextSha256,
                        createdAtEpochMillis = 20L,
                        values = FloatArray(768) { i -> if (i == 1) 1f else 0f }.asList(),
                    )
                }
            IncrementalVectorIndexPolicy.writeDeltaAtomically(
                delta.copy(upserts = (delta.upserts + fillerUpserts).sortedBy(StoredVector::id)),
                deltaFile,
            )

            val secondAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 4 }))
            val secondResult =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(secondAudio),
                    userCaption = "触发压缩的语音",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = persistence,
                    vectorFile = vectorFile,
                    deltaFile = deltaFile,
                    scopeId = "scope-delta-compact",
                )
            assertEquals(1, secondResult.ingestedCount)
            assertTrue(secondResult.compacted)
            assertFalse("Compaction must remove obsolete delta file", deltaFile.exists())
            val compacted = VectorSnapshotCodec.decode(vectorFile.readBytes())
            assertEquals(26, compacted.records.size)
        }

    @Test
    fun ingestAttachmentsNeverPollutesTextStoreWhenSnapshotIsCorrupt() =
        runBlocking {
            val mediaStore = ChatMediaStore(tempDir)
            val savedAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 5 }))
            val vectorFile = File(tempDir, "corrupt-vectors.bin")
            val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)
            val persistence =
                InMemoryMultimodalPersistence(
                    vectorFile = vectorFile,
                    forceLoadResult = VectorSnapshotLoadResult.Corrupt("corrupted"),
                )
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = FakeAudioVisionEngine(), outputDimensions = 768)

            val result =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(savedAudio),
                    userCaption = "损坏快照测试",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = persistence,
                    vectorFile = vectorFile,
                    deltaFile = deltaFile,
                    scopeId = "scope-corrupt",
                )
            assertEquals(0, result.ingestedCount)
            assertTrue("Corrupt snapshot must never leave media anchors in text store", persistence.records.isEmpty())
            assertEquals(0, persistence.updateCalls)
        }

    @Test
    fun ingestAttachmentsRetriesCommitConflictAndRollsBackOnExhaustedConflicts() =
        runBlocking {
            val mediaStore = ChatMediaStore(tempDir)
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = FakeAudioVisionEngine(), outputDimensions = 768)
            val concurrentFact = MemoryTextRecord("fact:concurrent", "艾琳 喜欢: 伯爵红茶")

            // Case 1: Single conflict retries and succeeds while keeping concurrent writer's fact.
            val retryVectorFile = File(tempDir, "retry-vectors.bin")
            val retryDeltaFile = IncrementalVectorIndexPolicy.deltaFileFor(retryVectorFile)
            val retryAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 6 }))
            val retryPersistence =
                InMemoryMultimodalPersistence(
                    vectorFile = retryVectorFile,
                    conflictsRemaining = 1,
                    concurrentRecordOnFirstConflict = concurrentFact,
                )
            val retryResult =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(retryAudio),
                    userCaption = "冲突后重试成功",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = retryPersistence,
                    vectorFile = retryVectorFile,
                    deltaFile = retryDeltaFile,
                    scopeId = "scope-retry-ok",
                )
            assertEquals(1, retryResult.ingestedCount)
            val retryIds = retryPersistence.records.map(MemoryTextRecord::id).toSet()
            assertTrue(concurrentFact.id in retryIds)
            assertTrue(ChatMultimodalMemoryCoordinator.mediaRecordId(retryAudio) in retryIds)

            // Case 2: Exhausted conflicts roll back ONLY our media record and preserve concurrentFact.
            val failVectorFile = File(tempDir, "fail-vectors.bin")
            val failDeltaFile = IncrementalVectorIndexPolicy.deltaFileFor(failVectorFile)
            val failAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 7 }))
            val failPersistence =
                InMemoryMultimodalPersistence(
                    vectorFile = failVectorFile,
                    conflictsRemaining = 10,
                    concurrentRecordOnFirstConflict = concurrentFact,
                )
            val failResult =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(failAudio),
                    userCaption = "冲突耗尽回滚",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = failPersistence,
                    vectorFile = failVectorFile,
                    deltaFile = failDeltaFile,
                    scopeId = "scope-retry-fail",
                )
            assertEquals(0, failResult.ingestedCount)
            assertEquals(listOf(concurrentFact.id), failPersistence.records.map(MemoryTextRecord::id))
        }

    @Test
    fun revokedAttachmentSkipsEmbeddingAndInvalidateAndDrainWaitsForInFlightWork() =
        runBlocking {
            val scopeId = "scope-revoke-drain-test"
            val mediaStore = ChatMediaStore(tempDir)
            val savedAudio = mediaStore.saveAudioWav(WavAudioCodec.encodePcm16Mono16k(ByteArray(32_000) { 8 }))
            val fakeEngine = FakeAudioVisionEngine()
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = fakeEngine, outputDimensions = 768)
            val vectorFile = File(tempDir, "revoked-vectors.bin")
            val persistence = InMemoryMultimodalPersistence(vectorFile)

            ChatMultimodalMemoryCoordinator.markRevokedAttachments(scopeId, listOf(savedAudio))
            val result =
                ChatMultimodalMemoryCoordinator.ingestAttachmentsWithPersistence(
                    attachments = listOf(savedAudio),
                    userCaption = "刚发就删",
                    mediaStore = mediaStore,
                    acquireAdapter = { adapter },
                    snapshotModelId = "test-model",
                    persistence = persistence,
                    vectorFile = vectorFile,
                    deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile),
                    scopeId = scopeId,
                )
            assertEquals(0, result.ingestedCount)
            assertEquals(0, fakeEngine.calls)
            assertTrue(persistence.records.isEmpty())

            // Verify invalidateAndDrainScope waits until an active critical section exits.
            val entered = CompletableDeferred<Unit>()
            val allowExit = CompletableDeferred<Unit>()
            var staleObservedInside = false
            ChatMultimodalMemoryCoordinator.launchIngest(scopeId) { isStale ->
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    allowExit.await()
                    staleObservedInside = isStale()
                }
            }
            entered.await()
            val drainDeferred =
                async {
                    ChatMultimodalMemoryCoordinator.invalidateAndDrainScope(scopeId)
                }
            yield()
            assertFalse("Drain must wait for active ingest lock", drainDeferred.isCompleted)
            allowExit.complete(Unit)
            drainDeferred.await()
            assertTrue(staleObservedInside)
        }

    @Test
    fun launchIngestWithStaleExpectedGenerationSkipsAfterScopeInvalidation() =
        runBlocking {
            val scopeId = "scope-late-ingest-test"
            val capturedGen = ChatMultimodalMemoryCoordinator.currentGeneration(scopeId)
            ChatMultimodalMemoryCoordinator.invalidateAndDrainScope(scopeId)

            var executed = false
            val job =
                ChatMultimodalMemoryCoordinator.launchIngest(
                    scopeId = scopeId,
                    expectedGeneration = capturedGen,
                ) {
                    executed = true
                }
            job.join()
            assertFalse("Late ingest captured before scope deletion must not run", executed)
        }

    @Test
    fun tombstoneMediaVectorsErasesDeltaUpsertAndWritesBaseTombstone() {
        val vectorFile = File(tempDir, "tombstone-vectors.bin")
        val deltaFile = IncrementalVectorIndexPolicy.deltaFileFor(vectorFile)
        val baseRec = MemoryTextRecord("fact:keep", "保留的事实")
        val oldMedia = MemoryTextRecord("media:img:old", "[图片记忆 2026-12-14 12:00 #aaaa1111] 旧图")
        val newMedia = MemoryTextRecord("media:img:new", "[图片记忆 2026-12-14 12:05 #bbbb2222] 新图")
        val unitVec = FloatArray(4) { idx -> if (idx == 0) 1f else 0f }.asList()

        IncrementalVectorIndexPolicy.writeSnapshotAtomically(
            VectorSnapshot(
                modelId = "test-model",
                dimensions = 4,
                records =
                    listOf(
                        StoredVector(baseRec.id, baseRec.sourceTextSha256, 1L, unitVec),
                        StoredVector(oldMedia.id, oldMedia.sourceTextSha256, 2L, unitVec),
                    ),
            ),
            vectorFile,
        )
        val baseSha = IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile)
        IncrementalVectorIndexPolicy.writeDeltaAtomically(
            VectorDeltaSegment(
                modelId = "test-model",
                dimensions = 4,
                upserts = listOf(StoredVector(newMedia.id, newMedia.sourceTextSha256, 3L, unitVec)),
                baseSnapshotSha256 = baseSha,
            ),
            deltaFile,
        )

        ChatMultimodalMemoryCoordinator.tombstoneMediaVectorsBestEffort(
            idsToRemove = setOf(oldMedia.id, newMedia.id),
            expectedTexts = listOf(baseRec),
            commitIfCurrent = { _, commit -> commit() },
            vectorFile = vectorFile,
            deltaFile = deltaFile,
        )

        val updatedDelta = VectorDeltaCodec.decode(deltaFile.readBytes())
        assertTrue("Deleted delta upsert must be erased from disk", updatedDelta.upserts.isEmpty())
        assertTrue(oldMedia.id in updatedDelta.tombstoneIds)
        assertTrue(newMedia.id in updatedDelta.tombstoneIds)
        assertEquals(baseSha, updatedDelta.baseSnapshotSha256)
    }

    private class InMemoryMultimodalPersistence(
        private val vectorFile: File,
        val records: MutableList<MemoryTextRecord> = mutableListOf(),
        private val forceLoadResult: VectorSnapshotLoadResult? = null,
        private var conflictsRemaining: Int = 0,
        private val concurrentRecordOnFirstConflict: MemoryTextRecord? = null,
    ) : MultimodalMemoryPersistence {
        var updateCalls: Int = 0
        private var injectedConcurrent = false

        override fun updateTexts(transform: (List<MemoryTextRecord>) -> List<MemoryTextRecord>): List<MemoryTextRecord> {
            updateCalls++
            val next = transform(records.toList())
            records.clear()
            records.addAll(next)
            return next
        }

        override fun commitIndexIfCurrent(
            expected: List<MemoryTextRecord>,
            commit: () -> Unit,
        ) {
            if (conflictsRemaining > 0) {
                conflictsRemaining--
                if (!injectedConcurrent && concurrentRecordOnFirstConflict != null) {
                    injectedConcurrent = true
                    records.add(concurrentRecordOnFirstConflict)
                }
                error("Source text changed during index rebuild.")
            }
            check(records.sortedBy { it.id } == expected.sortedBy { it.id }) {
                "Source text changed during index rebuild."
            }
            commit()
        }

        override fun loadSnapshot(
            expectedModelId: String,
            expectedDimensions: Int,
        ): VectorSnapshotLoadResult =
            when {
                forceLoadResult != null -> forceLoadResult
                !vectorFile.isFile -> VectorSnapshotLoadResult.Missing
                else -> {
                    val snapshot = VectorSnapshotCodec.decode(vectorFile.readBytes())
                    when {
                        snapshot.modelId != expectedModelId -> VectorSnapshotLoadResult.Incompatible("model mismatch")
                        snapshot.dimensions != expectedDimensions -> VectorSnapshotLoadResult.Incompatible("dim mismatch")
                        else -> VectorSnapshotLoadResult.Loaded(snapshot)
                    }
                }
            }

        override fun saveSnapshot(snapshot: VectorSnapshot) {
            IncrementalVectorIndexPolicy.writeSnapshotAtomically(snapshot, vectorFile)
        }
    }

    private class FakeAudioVisionEngine : MultimodalEmbeddingGemma2Engine {
        override val runtimeId: String = "fake-mm-chat"
        var calls: Int = 0
        var lastHadAudio: Boolean = false

        override fun capabilities(): EmbeddingModalityCapabilities = EmbeddingModalityCapabilities(visionReady = true, audioReady = true)

        override suspend fun infer(formattedInputs: List<String>): EmbeddingBatch =
            EmbeddingBatch(
                vectors = formattedInputs.map { axis(0) },
                status = readyStatus(),
            )

        override suspend fun inferMultimodal(
            items: List<MultimodalEmbeddingItem>,
            highPriority: Boolean,
        ): EmbeddingBatch {
            calls++
            lastHadAudio = items.any(MultimodalEmbeddingItem::containsAudio)
            return EmbeddingBatch(
                vectors = items.map { item -> if (item.containsAudio) axis(2) else axis(1) },
                status = readyStatus(),
            )
        }

        private fun axis(index: Int): List<Float> =
            FloatArray(EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) { i -> if (i == index) 1f else 0f }.asList()

        private fun readyStatus(): InferenceRuntimeStatus =
            InferenceRuntimeStatus(
                phase = InferencePhase.READY,
                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                backend = InferenceBackend.CPU,
                runtimeId = runtimeId,
                backendEvidence = BackendEvidence.CONFIGURED_ONLY,
                lastExecutionMillis = 2L,
            )
    }
}
