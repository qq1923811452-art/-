@file:Suppress("LongMethod", "LongParameterList")

package com.mistbell.tavern.v3.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class MemoryAndVectorRegressionTest {
    @Test
    fun rt01KeepInPlaceAvoidsTombstoneMemoryLoss() {
        val f1 =
            TemporalMemoryFact(
                id =
                    TemporalFactLedger.stableId(
                        TemporalFactObservation("conv-1", "t10", "用户", "trait", "喜欢弹吉他", 1_000L),
                    ),
                conversationId = "conv-1",
                sourceTurnId = "t10",
                subject = "用户",
                predicate = "trait",
                value = "喜欢弹吉他",
                observedAtEpochMillis = 1_000L,
                validFromEpochMillis = 1_000L,
            )
        val f2 =
            TemporalMemoryFact(
                id =
                    TemporalFactLedger.stableId(
                        TemporalFactObservation("conv-1", "t25", "用户", "trait", "喜欢弹吉他和唱歌", 2_000L),
                    ),
                conversationId = "conv-1",
                sourceTurnId = "t25",
                subject = "用户",
                predicate = "trait",
                value = "喜欢弹吉他和唱歌",
                observedAtEpochMillis = 2_000L,
                validFromEpochMillis = 2_000L,
            )

        val plan =
            ConsolidationPlan(
                retractFactIds = setOf(f1.id, f2.id),
                mergedObservations =
                    listOf(
                        TemporalFactObservation(
                            conversationId = "conv-1",
                            sourceTurnId = "t25",
                            subject = "用户",
                            predicate = "trait",
                            value = "喜欢弹吉他和唱歌",
                            observedAtEpochMillis = 3_000L,
                        ),
                    ),
            )

        val updated =
            MemoryFactConsolidator.applyConsolidationPlan(
                existingFacts = listOf(f1, f2),
                overrides = emptyList(),
                conversationId = "conv-1",
                plan = plan,
                appliedAtEpochMillis = 3_000L,
            )

        val active = updated.filter(TemporalMemoryFact::isCurrent)
        assertEquals(1, active.size)
        assertEquals(f2.id, active.single().id)
        assertEquals("喜欢弹吉他和唱歌", active.single().value)
        assertFalse(updated.first { it.id == f1.id }.isCurrent)
    }

    @Test
    fun rt01TombstoneCollisionReNamespacesSynthesizedConsolidatedFact() {
        val tombstoned =
            TemporalMemoryFact(
                id =
                    TemporalFactLedger.stableId(
                        TemporalFactObservation("conv-1", "t25", "用户", "trait", "喜欢弹吉他和唱歌", 500L),
                    ),
                conversationId = "conv-1",
                sourceTurnId = "t25",
                subject = "用户",
                predicate = "trait",
                value = "喜欢弹吉他和唱歌",
                observedAtEpochMillis = 500L,
                validFromEpochMillis = 500L,
                validUntilEpochMillis = 900L,
            )
        val f1 =
            TemporalMemoryFact(
                id =
                    TemporalFactLedger.stableId(
                        TemporalFactObservation("conv-1", "t10", "用户", "trait", "喜欢弹吉他", 1_000L),
                    ),
                conversationId = "conv-1",
                sourceTurnId = "t10",
                subject = "用户",
                predicate = "trait",
                value = "喜欢弹吉他",
                observedAtEpochMillis = 1_000L,
                validFromEpochMillis = 1_000L,
            )
        val f2 =
            TemporalMemoryFact(
                id =
                    TemporalFactLedger.stableId(
                        TemporalFactObservation("conv-1", "t20", "用户", "trait", "喜欢唱歌", 2_000L),
                    ),
                conversationId = "conv-1",
                sourceTurnId = "t20",
                subject = "用户",
                predicate = "trait",
                value = "喜欢唱歌",
                observedAtEpochMillis = 2_000L,
                validFromEpochMillis = 2_000L,
            )

        val plan =
            ConsolidationPlan(
                retractFactIds = setOf(f1.id, f2.id),
                mergedObservations =
                    listOf(
                        TemporalFactObservation(
                            conversationId = "conv-1",
                            sourceTurnId = "t25",
                            subject = "用户",
                            predicate = "trait",
                            value = "喜欢弹吉他和唱歌",
                            observedAtEpochMillis = 3_000L,
                        ),
                    ),
            )

        val updated =
            MemoryFactConsolidator.applyConsolidationPlan(
                existingFacts = listOf(tombstoned, f1, f2),
                overrides = emptyList(),
                conversationId = "conv-1",
                plan = plan,
                appliedAtEpochMillis = 3_000L,
            )

        val active = updated.filter(TemporalMemoryFact::isCurrent)
        assertEquals(1, active.size)
        assertEquals("喜欢弹吉他和唱歌", active.single().value)
        assertTrue(active.single().sourceTurnId.startsWith("consolidated:"))
        assertFalse(updated.first { it.id == f1.id }.isCurrent)
        assertFalse(updated.first { it.id == f2.id }.isCurrent)
    }

    @Test
    fun rt04LocalDeduplicationAvoidsSubstringFalsePositivesAndRetractsExactDuplicates() {
        val trapPairs =
            listOf(
                "喜欢猫" to "不喜欢猫",
                "爱吃苹果" to "爱吃苹果派",
                "学英语" to "讨厌学英语",
                "在北京" to "曾在北京出差三天",
                "用Java" to "以前用Java现在转Kotlin",
                "去过东京" to "想去东京",
            )
        val trapFacts =
            trapPairs.flatMapIndexed { idx, (shortVal, longVal) ->
                listOf(
                    fact("conv-1", "t${idx * 2 + 1}", "用户", "note", shortVal, (idx * 2 + 1) * 100L),
                    fact("conv-1", "t${idx * 2 + 2}", "用户", "note", longVal, (idx * 2 + 2) * 100L),
                )
            }
        val trapPlan = MemoryFactConsolidator.planLocalDeduplication(trapFacts, emptyList(), "conv-1")
        assertTrue("Substring traps must never be auto-retracted", trapPlan.retractFactIds.isEmpty())

        val exactDupA = fact("conv-1", "t1", "用户", "has_item", "银钥匙", 100L)
        val exactDupB = fact("conv-1", "t2", "用户", "owns", "银钥匙。", 200L)
        val exactPlan =
            MemoryFactConsolidator.planLocalDeduplication(
                facts = listOf(exactDupA, exactDupB),
                overrides = emptyList(),
                conversationId = "conv-1",
            )
        assertEquals(1, exactPlan.retractFactIds.size)

        // Single automatic duplicate covered by an identical manual fact must still be cleaned up.
        val manualOrigin = fact("conv-1", "t3", "用户", "has_item", "旧钥匙", 300L)
        val autoMirror = fact("conv-1", "t4", "用户", "owns", "银钥匙", 400L)
        val manualOverride =
            MemoryOverride(
                scopeId = "conv-1",
                factId = manualOrigin.id,
                subject = "用户",
                predicate = "has_item",
                value = "银钥匙",
                revision = 1L,
                updatedAtEpochMillis = 500L,
            )
        val manualCoveredPlan =
            MemoryFactConsolidator.planLocalDeduplication(
                facts = listOf(manualOrigin, autoMirror),
                overrides = listOf(manualOverride),
                conversationId = "conv-1",
            )
        assertEquals(setOf(autoMirror.id), manualCoveredPlan.retractFactIds)
    }

    @Test
    fun rt04ChinesePolarityDetectorHasZeroFalsePositivesOnBenignCompounds() {
        val benignWords =
            listOf(
                "味道不错", "不仅会画画", "不只一次", "不止如此", "风格不同", "厉害得不得了",
                "不断练习", "不久之前", "不如去散步", "非常喜欢猫", "天赋非凡", "完全没问题",
                "没错就是她", "没事别担心", "没关系", "无所谓", "无数星星", "无限可能",
                "开心无比", "毫无疑问", "规划未来", "特别喜欢乌龙茶", "别人送的", "区别很大",
                "这是类别", "最高级别", "性别女", "莫名开心", "去过非洲", "住在别馆",
                "海边别墅", "认识莫妮卡", "去过莫斯科", "不可思议", "照顾无微不至", "爱不释手",
            )
        for (phrase in benignWords) {
            assertFalse("Benign phrase misclassified as negation: $phrase", MemoryPolarityDetector.hasNegation(phrase))
        }

        val trueNegations =
            listOf(
                "不喜欢猫",
                "没去过京都",
                "尚未完成任务",
                "别碰铁匣",
                "讨厌下雨",
                "对海盐过敏",
                "do not like coffee",
                "never visited Paris",
            )
        for (phrase in trueNegations) {
            assertTrue("Real negation missed: $phrase", MemoryPolarityDetector.hasNegation(phrase))
        }
    }

    @Test
    fun rt04LocalDeduplicationScalesLinearlyAt1000Facts() {
        val facts =
            (0 until 1_000).map { index ->
                fact(
                    conversationId = "conv-scale",
                    turnId = "t$index",
                    subject = "角色${index % 5}",
                    predicate = "note",
                    value = "独立记录条目_$index",
                    ts = index.toLong() + 1L,
                )
            }
        val startedNanos = System.nanoTime()
        val plan = MemoryFactConsolidator.planLocalDeduplication(facts, emptyList(), "conv-scale")
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L
        assertTrue(plan.retractFactIds.isEmpty())
        assertTrue("Expected fast O(N log N) local dedup, took ${elapsedMillis}ms", elapsedMillis < 2_000L)
    }

    @Test
    fun rt05SameMillisecondCausalOrderingAndExactTurnRollback() {
        val sameTs = 1_700_000_000_000L
        val batch =
            TemporalFactLedger.applyBatch(
                existing = emptyList(),
                observations =
                    listOf(
                        TemporalFactObservation("conv-1", "t10", "用户", "location", "北京", sameTs, 10L),
                        TemporalFactObservation("conv-1", "t12", "用户", "location", "北京", sameTs, 12L),
                    ),
                retractions =
                    listOf(
                        TemporalFactRetraction("conv-1", "t11", "用户", "location", "北京", sameTs, 11L),
                    ),
            )
        assertEquals(1, batch.retractedCount)
        val currentAfterBatch = batch.facts.filter(TemporalMemoryFact::isCurrent)
        assertEquals(1, currentAfterBatch.size)
        assertEquals("t12", currentAfterBatch.single().sourceTurnId)
        val closedT10 = batch.facts.first { it.sourceTurnId == "t10" }
        assertFalse(closedT10.isCurrent)
        assertEquals("t11", closedT10.closedByTurnId)

        // Single-valued overwrite rollback restores t5 when t20 is rolled back.
        val overwritten =
            TemporalFactLedger.apply(
                existing = emptyList(),
                observations =
                    listOf(
                        TemporalFactObservation("conv-1", "t5", "用户", "location", "北京", 1_000L, 5L),
                        TemporalFactObservation("conv-1", "t20", "用户", "location", "上海", 2_000L, 20L),
                    ),
            )
        val rolledSingle = TemporalFactLedger.rollbackTurns(overwritten, "conv-1", setOf("t20"))
        assertEquals("北京", rolledSingle.single { it.isCurrent }.value)

        // Rolling back middle turn t10 must NOT resurrect t5 alongside surviving current t15.
        val threeVersions =
            TemporalFactLedger.apply(
                existing = emptyList(),
                observations =
                    listOf(
                        TemporalFactObservation("conv-1", "t5", "用户", "location", "北京", 1_000L, 5L),
                        TemporalFactObservation("conv-1", "t10", "用户", "location", "上海", 2_000L, 10L),
                        TemporalFactObservation("conv-1", "t15", "用户", "location", "广州", 3_000L, 15L),
                    ),
            )
        val rolledMiddle = TemporalFactLedger.rollbackTurns(threeVersions, "conv-1", setOf("t10"))
        val currentAfterMiddle = rolledMiddle.filter(TemporalMemoryFact::isCurrent)
        assertEquals(1, currentAfterMiddle.size)
        assertEquals("广州", currentAfterMiddle.single().value)

        // Explicit retraction of an additive item (with no new fact in t20) restores cleanly on t20 rollback.
        val itemAdded =
            TemporalFactLedger.apply(
                existing = emptyList(),
                observations =
                    listOf(
                        TemporalFactObservation("conv-1", "t5", "用户", "has_item", "银钥匙", 1_000L, 5L),
                    ),
            )
        val itemRetracted =
            TemporalFactLedger.applyRetractions(
                existing = itemAdded,
                retractions =
                    listOf(
                        TemporalFactRetraction("conv-1", "t20", "用户", "has_item", "银钥匙", 2_000L, 20L),
                    ),
            )
        assertTrue(itemRetracted.none(TemporalMemoryFact::isCurrent))

        // V2 codec preserves closedByTurnId across persistence round-trip.
        val decoded = TemporalFactCodec.decode(TemporalFactCodec.encode(itemRetracted))
        assertEquals("t20", decoded.single().closedByTurnId)
        assertTrue(decoded.single().isEffectiveAt(1_500L))
        assertFalse(decoded.single().isEffectiveAt(2_000L))

        val rolledAdditive = TemporalFactLedger.rollbackTurns(decoded, "conv-1", setOf("t20"))
        assertEquals(1, rolledAdditive.count(TemporalMemoryFact::isCurrent))
        assertEquals("银钥匙", rolledAdditive.single().value)
    }

    @Test
    fun rt07BasePlusDeltaOverlayMmrPenalizesRedundantBaseHitAgainstDeltaAndShadowedUpsert() {
        val textA = MemoryTextRecord("fact:a", "爱丽丝偏爱乌龙茶")
        val textB = MemoryTextRecord("fact:b", "角色酷爱冻顶茶饮")
        val textC = MemoryTextRecord("fact:c", "角色住在红魔馆东翼")

        val base =
            VectorSnapshot(
                modelId = "test-model",
                dimensions = 4,
                records =
                    listOf(
                        StoredVector("fact:b", textB.sourceTextSha256, 1_000L, listOf(0.999f, 0.0447f, 0f, 0f)),
                        StoredVector("fact:c", textC.sourceTextSha256, 1_000L, listOf(0.70f, 0.714f, 0f, 0f)),
                    ),
            )
        val delta =
            VectorDeltaSegment(
                modelId = "test-model",
                dimensions = 4,
                upserts =
                    listOf(
                        StoredVector("fact:a", textA.sourceTextSha256, 2_000L, listOf(1f, 0f, 0f, 0f)),
                    ),
            )

        val retrieved =
            VectorMemoryRetriever.retrieve(
                snapshot = base,
                queryVector = listOf(1f, 0f, 0f, 0f),
                texts = listOf(textA, textB, textC),
                limit = 2,
                minimumScore = 0.5,
                delta = delta,
                mmrLambda = 0.6,
            )
        assertEquals(listOf("fact:a", "fact:c"), retrieved.map(RetrievedMemory::id))

        // Delta upsert shadowing an orthogonal stale Base vector must also use the Delta vector for MMR.
        val staleBaseWithOldA =
            VectorSnapshot(
                modelId = "test-model",
                dimensions = 4,
                records =
                    listOf(
                        StoredVector("fact:a", textA.sourceTextSha256, 500L, listOf(0f, 0f, 1f, 0f)),
                        StoredVector("fact:b", textB.sourceTextSha256, 1_000L, listOf(0.999f, 0.0447f, 0f, 0f)),
                        StoredVector("fact:c", textC.sourceTextSha256, 1_000L, listOf(0.70f, 0.714f, 0f, 0f)),
                    ),
            )
        val shadowedRetrieved =
            VectorMemoryRetriever.retrieve(
                snapshot = staleBaseWithOldA,
                queryVector = listOf(1f, 0f, 0f, 0f),
                texts = listOf(textA, textB, textC),
                limit = 2,
                minimumScore = 0.5,
                delta = delta,
                mmrLambda = 0.6,
            )
        assertEquals(listOf("fact:a", "fact:c"), shadowedRetrieved.map(RetrievedMemory::id))
    }

    @Test
    fun rt08QueryEnhancerUsesEnglishWordBoundariesWithZeroFalsePositives() {
        val recent = listOf("Assistant: We left the silver compass inside the oak chest.")
        val nonPronounEnglishQueries =
            listOf(
                "Write a Python script for weather data",
                "Fix the shell history issue",
                "Check git commit status",
                "Build a theme switcher in Android",
                "Update database schema migration",
                "Edit the hero item position",
                "Run whitebox benchmark suite",
                "Verify exit code handling",
            )
        for (query in nonPronounEnglishQueries) {
            val enhanced = MemoryQueryEnhancer.enhance(query, recentTurnSnippets = recent)
            assertTrue(enhanced.shouldRetrieve)
            assertFalse("Non-pronoun English query falsely appended context: $query", enhanced.contextAppended)
        }

        val realPronounEnglishQueries =
            listOf(
                "Why did he move to Shanghai?",
                "Can you give it back to her?",
                "Do what we promised earlier",
                "Tell them about this plan",
            )
        for (query in realPronounEnglishQueries) {
            val enhanced = MemoryQueryEnhancer.enhance(query, recentTurnSnippets = recent)
            assertTrue(enhanced.shouldRetrieve)
            assertTrue("Pronoun query failed to trigger context carryover: $query", enhanced.contextAppended)
        }

        val chineseDeictic = MemoryQueryEnhancer.enhance("把那个拿出来看看", recentTurnSnippets = recent)
        assertTrue(chineseDeictic.contextAppended)
        val greeting = MemoryQueryEnhancer.enhance("你好", recentTurnSnippets = recent)
        assertFalse(greeting.shouldRetrieve)
    }

    @Test
    fun rt10VectorSnapshotCacheDetectsSameSecondAtomicReplacement() {
        val tempDir = Files.createTempDirectory("mb-snapshot-cache-test").toFile()
        VectorSnapshotCache.clear()
        try {
            val target = File(tempDir, "vectors.bin")
            val sha1 = "a".repeat(64)
            val sha2 = "b".repeat(64)
            val snap1 =
                VectorSnapshot(
                    modelId = "m1",
                    dimensions = 4,
                    records = listOf(StoredVector("v1", sha1, 1_000L, listOf(1f, 0f, 0f, 0f))),
                )
            val snap2 =
                VectorSnapshot(
                    modelId = "m1",
                    dimensions = 4,
                    records = listOf(StoredVector("v2", sha2, 1_000L, listOf(0f, 1f, 0f, 0f))),
                )

            IncrementalVectorIndexPolicy.writeSnapshotAtomically(snap1, target)
            val firstLoaded = VectorSnapshotCache.loadOrMap(target)
            assertEquals("v1", firstLoaded.records.single().id)

            // Replace atomically within the same second without calling VectorSnapshotCache.invalidate,
            // keeping identical byte length to defeat legacy (length, File.lastModified()) keys.
            val replacementTemp = File(tempDir, "vectors.bin.next")
            replacementTemp.outputStream().use { VectorSnapshotCodec.encodeTo(snap2, it) }
            assertEquals(target.length(), replacementTemp.length())
            Files.move(
                replacementTemp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )

            val secondLoaded = VectorSnapshotCache.loadOrMap(target)
            assertEquals("v2", secondLoaded.records.single().id)
        } finally {
            VectorSnapshotCache.clear()
            tempDir.deleteRecursively()
        }
    }

    private fun fact(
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
}
