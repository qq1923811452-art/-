package com.mistbell.tavern.v3.feature.character

import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.feature.embedding.EmbeddingBatch
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingInputPart
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityCapabilities
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.embedding.EmbeddingVectorCache
import com.mistbell.tavern.v3.feature.embedding.MultimodalEmbeddingGemma2Engine
import com.mistbell.tavern.v3.feature.embedding.MultimodalEmbeddingItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MultimodalEmbeddingAndVisualIndexTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        CharacterVisualIndex.clearCache()
        EmbeddingVectorCache.clear()
        tempDir = Files.createTempDirectory("char-visual-test").toFile()
    }

    @After
    fun tearDown() {
        CharacterVisualIndex.clearCache()
        EmbeddingVectorCache.clear()
        tempDir.deleteRecursively()
    }

    @Test
    fun modalityConfigSatisfiesAndMergesMonotonically() {
        assertTrue(EmbeddingModalityConfig.VISION.satisfies(EmbeddingModalityConfig.TEXT_ONLY))
        assertFalse(EmbeddingModalityConfig.TEXT_ONLY.satisfies(EmbeddingModalityConfig.VISION))
        assertEquals(
            EmbeddingModalityConfig.ALL,
            EmbeddingModalityConfig.VISION.merge(EmbeddingModalityConfig.AUDIO),
        )
    }

    @Test
    fun adapterEmbedsImagesAudioAndInterleavedWithCachingAndMatryoshkaTruncation() =
        runBlocking {
            val fakeEngine = FakeMultimodalEngine(visionReady = true, audioReady = true)
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = fakeEngine, outputDimensions = 256)
            assertTrue(adapter.supportsVision)
            assertTrue(adapter.supportsAudio)

            val imgBytes = "fake-png-portrait-smile".toByteArray()
            val wavBytes = "RIFF-fake-16khz-wav".toByteArray()
            val imgBatch = adapter.embedImages(listOf(imgBytes))
            val audBatch = adapter.embedAudioClips(listOf(wavBytes))
            val mixedBatch =
                adapter.embedMultimodal(
                    listOf(
                        MultimodalEmbeddingItem.interleaved(
                            EmbeddingInputPart.Text("温柔微笑的少女"),
                            EmbeddingInputPart.Image(imgBytes),
                        ),
                    ),
                )
            assertEquals(256, imgBatch.vectors.single().size)
            assertEquals(256, audBatch.vectors.single().size)
            assertEquals(256, mixedBatch.vectors.single().size)
            assertEquals(3, fakeEngine.multimodalCalls)

            // Repeated image call must hit process cache with 0 native calls.
            val cachedImg = adapter.embedImages(listOf(imgBytes))
            assertEquals(3, fakeEngine.multimodalCalls)
            assertTrue(cachedImg.status.isCachedResult)
        }

    @Test
    fun adapterRejectsVisionWhenEngineLacksVisionTower() =
        runBlocking {
            val textOnlyEngine = FakeMultimodalEngine(visionReady = false, audioReady = false)
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = textOnlyEngine)
            assertFalse(adapter.supportsVision)
            var rejected = false
            try {
                adapter.embedImages(listOf("img".toByteArray()))
            } catch (_: UnsupportedOperationException) {
                rejected = true
            }
            assertTrue("Expected UnsupportedOperationException when vision tower is inactive", rejected)
        }

    @Test
    fun characterCardJsonCodecRoundTripsExpressionPortraits() {
        val original =
            CharacterCard(
                name = "艾琳",
                portraitFileName = "base-portrait.img",
                expressionPortraitFileNames = listOf("expr-happy.img", "expr-shy.img", "expr-angry.img"),
            )
        val encoded = CharacterCardJsonCodec.export(original)
        val decoded = CharacterCardJsonCodec.parse(encoded)
        assertNotNull(decoded)
        assertEquals(original.expressionPortraitFileNames, decoded?.expressionPortraitFileNames)
    }

    @Suppress("LongMethod")
    @Test
    fun portraitMatcherSelectsBestExpressionAppliesHysteresisAndHitsDiskCache() =
        runBlocking {
            val card =
                CharacterCard(
                    name = "艾琳",
                    portraitFileName = "base.img",
                    expressionPortraitFileNames = listOf("shy.img", "battle.img"),
                )
            val artBytes =
                mapOf(
                    "base.img" to "neutral-standing".toByteArray(),
                    "shy.img" to "blushing-shy-portrait".toByteArray(),
                    "battle.img" to "sword-battle-portrait".toByteArray(),
                )
            val vectorByPayload =
                mapOf(
                    "neutral-standing" to listOf(1f, 0f, 0f, 0f),
                    "blushing-shy-portrait" to listOf(0f, 1f, 0f, 0f),
                    "sword-battle-portrait" to listOf(0f, 0f, 1f, 0f),
                )

            var imageEmbedCalls = 0
            val first =
                CharacterVisualIndex.matchBestPortrait(
                    card = card,
                    dialogueContext = "脸红害羞地贴近你",
                    currentPortraitFileName = "base.img",
                    loadArtBytes = { artBytes[it] },
                    embedQuery = { listOf(0f, 1f, 0f, 0f) },
                    embedImages = { batch ->
                        imageEmbedCalls++
                        batch.map { bytes -> vectorByPayload.getValue(bytes.decodeToString()) }
                    },
                    cacheNamespace = "vis-test",
                    diskCacheDir = tempDir,
                )
            assertEquals("shy.img", first.selectedFileName)
            assertTrue(first.changed)
            assertEquals(1, imageEmbedCalls)

            // Cold start must reuse V3 int8 disk cache with 0 vision embeddings.
            CharacterVisualIndex.clearCache()
            val second =
                CharacterVisualIndex.matchBestPortrait(
                    card = card,
                    dialogueContext = "拔剑迎战！",
                    currentPortraitFileName = "shy.img",
                    loadArtBytes = { artBytes[it] },
                    embedQuery = { listOf(0f, 0f, 1f, 0f) },
                    embedImages = { _ -> error("Disk cache should have served portrait embeddings") },
                    cacheNamespace = "vis-test",
                    diskCacheDir = tempDir,
                )
            assertEquals("battle.img", second.selectedFileName)
            assertTrue(second.changed)

            // Marginal score lead (< 0.025 switchHysteresis) must hold current portrait without flicker.
            val jitter =
                CharacterVisualIndex.matchBestPortrait(
                    card = card,
                    dialogueContext = "略有动摇但仍握剑戒备",
                    currentPortraitFileName = "battle.img",
                    loadArtBytes = { artBytes[it] },
                    embedQuery = { listOf(0f, 0.714f, 0.700f, 0f) },
                    embedImages = { _ -> error("Disk cache should have served portrait embeddings") },
                    cacheNamespace = "vis-test",
                    diskCacheDir = tempDir,
                )
            assertEquals("battle.img", jitter.selectedFileName)
            assertFalse(jitter.changed)
        }

    @Test
    fun visualLibrarySearchRanksCardsByCrossModalMaxSim() =
        runBlocking {
            val knight =
                StoredCharacterCard(
                    id = "11111111-1111-1111-1111-111111111111",
                    card = CharacterCard(name = "圣殿骑士", portraitFileName = "knight.img"),
                )
            val maid =
                StoredCharacterCard(
                    id = "22222222-2222-2222-2222-222222222222",
                    card = CharacterCard(name = "红茶女仆", portraitFileName = "maid.img"),
                )
            val artMap =
                mapOf(
                    "knight.img" to "silver-armor-sword".toByteArray(),
                    "maid.img" to "tea-apron-smile".toByteArray(),
                )
            val matches =
                CharacterVisualIndex.searchCharactersByVisualQuery(
                    cards = listOf(knight, maid),
                    query = "身穿银色铠甲持剑的骑士",
                    loadArtBytes = { artMap[it] },
                    embedQuery = { listOf(1f, 0f, 0f, 0f) },
                    embedImages = { batch ->
                        batch.map { bytes ->
                            if ("armor" in bytes.decodeToString()) listOf(0.95f, 0.3122499f, 0f, 0f) else listOf(0.1f, 0.9949874f, 0f, 0f)
                        }
                    },
                    cacheNamespace = "search-test",
                    diskCacheDir = tempDir,
                )
            assertEquals(1, matches.size)
            assertEquals(knight.id, matches.single().storedCard.id)
            assertEquals("knight.img", matches.single().matchedArtFileName)
        }

    @Test
    fun textOnlyMatchWithNegativeVisualCosineDoesNotShowVisualMatchOrSortBelowImagelessCard() =
        runBlocking {
            val withImage =
                StoredCharacterCard(
                    id = "11111111-1111-1111-1111-111111111111",
                    card = CharacterCard(name = "艾琳·旅人", portraitFileName = "erin.img"),
                )
            val withoutImage =
                StoredCharacterCard(
                    id = "22222222-2222-2222-2222-222222222222",
                    card = CharacterCard(name = "艾琳·暗影", portraitFileName = null),
                )
            val matches =
                CharacterVisualIndex.searchCharactersByVisualQuery(
                    cards = listOf(withoutImage, withImage),
                    query = "艾琳",
                    loadArtBytes = { if (it == "erin.img") "erin-art".toByteArray() else null },
                    embedQuery = { listOf(1f, 0f, 0f, 0f) },
                    embedImages = { batch -> List(batch.size) { listOf(-0.25f, 0.9682458f, 0f, 0f) } },
                    cacheNamespace = "neg-cos-test",
                    diskCacheDir = tempDir,
                )
            assertEquals(2, matches.size)
            val imageCardMatch = matches.first { it.storedCard.id == withImage.id }
            assertEquals(null, imageCardMatch.matchedArtFileName)
            assertEquals(0.0, imageCardMatch.score, 1e-6)
            assertTrue(imageCardMatch.matchedByText)
            // With negative visual score zeroed, alphabetical tie-break ("旅" < "暗") puts withImage first.
            assertEquals(listOf(withImage.id, withoutImage.id), matches.map { it.storedCard.id })
        }

    @Test
    fun interleavedMultimodalPrefixesOnlyFirstTextPart() =
        runBlocking {
            val fakeEngine = FakeMultimodalEngine(visionReady = true, audioReady = true)
            val adapter = EmbeddingGemma2RuntimeAdapter(engine = fakeEngine, outputDimensions = 768)
            adapter.embedMultimodal(
                items =
                    listOf(
                        MultimodalEmbeddingItem.interleaved(
                            EmbeddingInputPart.Text("第一段描述"),
                            EmbeddingInputPart.Image("img".toByteArray()),
                            EmbeddingInputPart.Text("第二段补充"),
                        ),
                    ),
                textTask = EmbeddingTaskType.RETRIEVAL_QUERY,
            )
            val textParts = fakeEngine.lastReceivedItems.single().parts.filterIsInstance<EmbeddingInputPart.Text>()
            assertEquals(2, textParts.size)
            assertTrue(textParts[0].text.startsWith("task: search result | query: "))
            assertFalse(textParts[1].text.startsWith("task: search result | query: "))
        }

    private class FakeMultimodalEngine(
        private val visionReady: Boolean,
        private val audioReady: Boolean,
    ) : MultimodalEmbeddingGemma2Engine {
        override val runtimeId: String = "fake-multimodal"
        var multimodalCalls: Int = 0
        var lastReceivedItems: List<MultimodalEmbeddingItem> = emptyList()

        override fun capabilities(): EmbeddingModalityCapabilities =
            EmbeddingModalityCapabilities(visionReady = visionReady, audioReady = audioReady)

        override suspend fun infer(formattedInputs: List<String>): EmbeddingBatch =
            EmbeddingBatch(
                vectors = formattedInputs.map { axisVector(0) },
                status = readyStatus(),
            )

        override suspend fun inferMultimodal(
            items: List<MultimodalEmbeddingItem>,
            highPriority: Boolean,
        ): EmbeddingBatch {
            multimodalCalls++
            lastReceivedItems = items
            val vectors =
                items.map { item ->
                    when {
                        item.containsAudio -> axisVector(2)
                        item.containsImage -> axisVector(1)
                        else -> axisVector(0)
                    }
                }
            return EmbeddingBatch(vectors = vectors, status = readyStatus())
        }

        private fun axisVector(axis: Int): List<Float> =
            FloatArray(EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) { idx -> if (idx == axis) 1f else 0f }.asList()

        private fun readyStatus(): InferenceRuntimeStatus =
            InferenceRuntimeStatus(
                phase = InferencePhase.READY,
                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                backend = InferenceBackend.CPU,
                runtimeId = runtimeId,
                backendEvidence = BackendEvidence.CONFIGURED_ONLY,
                lastExecutionMillis = 1L,
            )
    }
}
