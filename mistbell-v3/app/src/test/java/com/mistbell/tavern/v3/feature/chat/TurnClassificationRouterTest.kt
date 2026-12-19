package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.embedding.LiteRtLmEmbeddingGemma2Engine
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import com.mistbell.tavern.v3.feature.worldbook.WorldbookSemanticSoftGate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TurnClassificationRouterTest {
    @Before
    fun setUp() {
        TurnClassificationRouter.clearCache()
        WorldbookSemanticSoftGate.clearCache()
    }

    @After
    fun tearDown() {
        TurnClassificationRouter.clearCache()
        WorldbookSemanticSoftGate.clearCache()
    }

    @Test
    fun blankAndExactPureFillerShortCircuitWithoutEmbedding() =
        runBlocking {
            var calls = 0
            val blank =
                TurnClassificationRouter.classify(
                    userMessage = "……！？",
                    embedClassification = {
                        calls++
                        emptyList()
                    },
                )
            val filler =
                TurnClassificationRouter.classify(
                    userMessage = "嗯嗯",
                    embedClassification = {
                        calls++
                        emptyList()
                    },
                )
            assertEquals(0, calls)
            assertEquals(TurnSceneCategory.NEUTRAL, blank.scene)
            assertTrue(blank.suppressMemoryRetrieval)
            assertEquals(TurnSceneCategory.NEUTRAL, filler.scene)
            assertTrue(filler.suppressMemoryRetrieval)
        }

    @Test
    fun shortUnlistedChitchatSuppressesRetrievalAndRoutesPlayfulPortrait() =
        runBlocking {
            val decision =
                TurnClassificationRouter.classify(
                    userMessage = "好耶太棒了！",
                    embedClassification = ::syntheticRouterVectors,
                    cacheNamespace = "test-playful",
                )
            assertEquals(TurnSceneCategory.HUMOR_PLAYFUL, decision.scene)
            assertTrue("Short pure chitchat should suppress memory retrieval", decision.suppressMemoryRetrieval)
            assertFalse(decision.preferQuestionAnswering)

            val initial = ChatPortraitStageState(characterName = "艾琳", portraitFileName = "p.png")
            val updated = initial.applyTurnRoute(decision)
            assertEquals(ChatPortraitAction.HAPPY_HOP, updated.action)
            assertEquals(1, updated.actionSeq)
        }

    @Test
    fun deicticCallbackAndEntityMentionAreNeverSuppressedBySemanticGate() =
        runBlocking {
            val callback =
                TurnClassificationRouter.classify(
                    userMessage = "之前说好的那个呢",
                    embedClassification = ::chitchatBiasedVectors,
                    cacheNamespace = "test-guard-1",
                )
            val entityMention =
                TurnClassificationRouter.classify(
                    userMessage = "艾琳真棒",
                    activeEntityNames = setOf("艾琳"),
                    embedClassification = ::chitchatBiasedVectors,
                    cacheNamespace = "test-guard-2",
                )
            assertFalse("Deictic callback must never be suppressed", callback.suppressMemoryRetrieval)
            assertFalse("Entity mention must never be suppressed", entityMention.suppressMemoryRetrieval)
        }

    @Test
    fun implicitInquiryUpgradesToQuestionAnsweringWithoutQuestionMark() =
        runBlocking {
            val decision =
                TurnClassificationRouter.classify(
                    userMessage = "给我讲讲旧都钟楼失火的经过",
                    embedClassification = ::syntheticRouterVectors,
                    cacheNamespace = "test-inquiry",
                )
            assertEquals(TurnSceneCategory.MYSTERY_INQUIRY, decision.scene)
            assertFalse(decision.suppressMemoryRetrieval)
            assertTrue("Implicit inquiry should promote to QUESTION_ANSWERING", decision.preferQuestionAnswering)
        }

    @Test
    fun intimateTurnDrivesPortraitBlushAndIntimateBreath() =
        runBlocking {
            val decision =
                TurnClassificationRouter.classify(
                    userMessage = "轻轻抱住你，靠在你肩上听你心跳",
                    embedClassification = ::syntheticRouterVectors,
                    cacheNamespace = "test-intimate",
                )
            assertEquals(TurnSceneCategory.INTIMATE_AFFECTION, decision.scene)
            val stage = ChatPortraitStageState(characterName = "尤格", portraitFileName = "yog.png")
            val updated = stage.applyTurnRoute(decision)
            assertTrue(updated.intimateBreath)
            assertTrue(updated.blushLevel >= 0.5f)
            assertEquals(ChatPortraitAction.SHY_FIDGET, updated.action)
            assertEquals(1, updated.actionSeq)
        }

    @Test
    fun combatRouteBoostsTaggedWorldbookEntryWithoutAffectingUntaggedEntry() =
        runBlocking {
            val combatRoute =
                TurnClassificationRouter.classify(
                    userMessage = "拔剑迎战逼近的强敌！",
                    embedClassification = ::syntheticRouterVectors,
                    cacheNamespace = "test-combat",
                )
            assertEquals(TurnSceneCategory.COMBAT_TENSION, combatRoute.scene)

            val combatEntry =
                WorldBookEntry(
                    id = "wb-combat",
                    bookId = "book-1",
                    comment = "[战斗] 律者武装展开规则",
                    content = "律者武装展开时会消耗大量崩坏能。",
                )
            val dailyEntry =
                WorldBookEntry(
                    id = "wb-daily",
                    bookId = "book-1",
                    comment = "[日常] 学园食堂菜单",
                    content = "周三特供咖喱乌冬面。",
                )
            // Base cosine with query [1, 0, 0, 0] is 0.64 (< 0.68 default threshold) for both entries.
            val borderlineVec = listOf(0.64f, 0.7683749f, 0f, 0f)
            val selected =
                WorldbookSemanticSoftGate.selectWithTitles(
                    candidates = listOf(combatEntry, dailyEntry),
                    queryVector = listOf(1f, 0f, 0f, 0f),
                    embedDocuments = { texts, _ -> List(texts.size) { borderlineVec } },
                    remainingBudget = 1_000,
                    cacheNamespace = "wb-boost-test",
                    entryScoreBoost = { entry -> TurnClassificationRouter.worldbookScoreBoost(entry, combatRoute) },
                )
            assertEquals(listOf("wb-combat"), selected.map(WorldBookEntry::id))
        }

    @Test
    fun lowConfidenceTieFallsBackToNeutralAndCachesPrototypesAcrossTurns() =
        runBlocking {
            var embedCalls = 0
            val uniformEmbed: suspend (List<String>) -> List<List<Float>> = { texts ->
                embedCalls++
                texts.map { listOf(0.5f, 0.5f, 0.5f, 0.5f) }
            }
            val first =
                TurnClassificationRouter.classify(
                    userMessage = "今晚月色不错，我们随便走走吧",
                    embedClassification = uniformEmbed,
                    cacheNamespace = "test-tie",
                )
            assertEquals(TurnSceneCategory.NEUTRAL, first.scene)
            assertNull(first.portraitDirective)
            val callsAfterFirst = embedCalls
            assertEquals(2, callsAfterFirst) // 1 query + 1 prototype batch

            TurnClassificationRouter.classify(
                userMessage = "风有点凉，披上外套吧",
                embedClassification = uniformEmbed,
                cacheNamespace = "test-tie",
            )
            assertEquals("Second turn must reuse cached prototypes", callsAfterFirst + 1, embedCalls)
        }

    @Test
    fun engineMarksSingleClassificationAndFactCheckBatchesAsHighPriority() {
        val classifyFormatted = EmbeddingGemma2TextPolicy.formatTask("拔剑迎战", EmbeddingTaskType.CLASSIFICATION)
        val factCheckFormatted = EmbeddingGemma2TextPolicy.formatTask("角色红线核查", EmbeddingTaskType.FACT_CHECKING)
        assertTrue(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf(classifyFormatted)))
        assertTrue(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf(factCheckFormatted)))
        assertFalse(LiteRtLmEmbeddingGemma2Engine.isInteractiveQueryBatch(listOf(classifyFormatted, classifyFormatted)))
    }

    @Test
    fun englishWorldbookBoostRespectsWordBoundaries() =
        runBlocking {
            val combatRoute =
                TurnClassificationRouter.classify(
                    userMessage = "拔剑迎战逼近的强敌！",
                    embedClassification = ::syntheticRouterVectors,
                    cacheNamespace = "test-combat-boundary",
                )
            val firefighterEntry =
                WorldBookEntry(
                    id = "wb-firefighter",
                    bookId = "book-1",
                    comment = "Firefighter uniform",
                    content = "City rescue team gear.",
                )
            val bossFightEntry =
                WorldBookEntry(
                    id = "wb-boss-fight",
                    bookId = "book-1",
                    comment = "Boss fight phase",
                    content = "Phase two triggers at half HP.",
                )
            assertEquals(0.0, TurnClassificationRouter.worldbookScoreBoost(firefighterEntry, combatRoute), 1e-6)
            assertTrue(TurnClassificationRouter.worldbookScoreBoost(bossFightEntry, combatRoute) > 0.0)
        }

    /** 8D orthogonal basis: [daily, combat, intimate, inquiry, comfort, playful, chitchat, substantive]. */
    @Suppress("CyclomaticComplexMethod")
    private fun syntheticRouterVectors(texts: List<String>): List<List<Float>> =
        texts.map { text ->
            when {
                "日常" in text || "slice of life" in text -> unit(0)
                "战斗" in text || "combat" in text || "拔剑" in text -> unit(1)
                "亲密" in text || "脸红" in text || "抱住" in text || "intimate" in text -> unit(2)
                "追问" in text || "questioning" in text || "钟楼" in text -> unit(3)
                "难过" in text || "sadness" in text -> unit(4)
                "开心" in text || "playful" in text -> unit(5)
                "简短寒暄" in text -> unit(6)
                "涉及具体人物" in text -> unit(7)
                "好耶太棒了" in text -> normalized(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0.66f, 0.75f, 0f))
                else -> unit(0)
            }
        }

    @Suppress("CyclomaticComplexMethod")
    private fun chitchatBiasedVectors(texts: List<String>): List<List<Float>> =
        texts.map { text ->
            when {
                "简短寒暄" in text -> unit(6)
                "涉及具体人物" in text -> unit(7)
                "日常" in text || "slice of life" in text -> unit(0)
                "战斗" in text || "combat" in text || "拔剑" in text -> unit(1)
                "亲密" in text || "脸红" in text || "抱住" in text || "intimate" in text -> unit(2)
                "追问" in text || "questioning" in text || "钟楼" in text -> unit(3)
                "难过" in text || "sadness" in text -> unit(4)
                "开心" in text || "playful" in text -> unit(5)
                else -> unit(6) // intentionally maximal chitchat similarity to verify deterministic guards
            }
        }

    private fun unit(axis: Int): List<Float> = List(8) { index -> if (index == axis) 1f else 0f }

    private fun normalized(values: FloatArray): List<Float> {
        var normSq = 0.0
        for (v in values) normSq += v.toDouble() * v.toDouble()
        val norm = kotlin.math.sqrt(normSq).toFloat()
        return values.map { it / norm }
    }
}
