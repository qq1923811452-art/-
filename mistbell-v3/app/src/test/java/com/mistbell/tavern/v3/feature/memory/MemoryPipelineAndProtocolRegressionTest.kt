@file:Suppress("LargeClass", "LongMethod", "LongParameterList", "MaxLineLength", "ktlint:standard:max-line-length")

package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.ConsolidationCandidateGroup
import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.EligibleConversationTurn
import com.mistbell.tavern.v3.core.memory.MemoryFactConsolidator
import com.mistbell.tavern.v3.core.memory.MemoryLogicalKey
import com.mistbell.tavern.v3.core.memory.MemoryOrigin
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.storage.MemoryTextLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryTextPersistence
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactPersistence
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MemoryPipelineAndProtocolRegressionTest {
    @Test
    fun rt01ConsolidationClientKeepsIdenticalSourceInPlaceAndNamespacesSynthesizedFacts() =
        runBlocking {
            val f1 = makeFact("conv-1", "t10", "用户", "trait", "喜欢弹吉他", 1_000L)
            val f2 = makeFact("conv-1", "t25", "用户", "trait", "喜欢弹吉他和唱歌", 2_000L)
            val f3 = makeFact("conv-1", "t30", "用户", "trait", "周末爬山", 3_000L)
            val f4 = makeFact("conv-1", "t35", "用户", "trait", "周末露营", 4_000L)
            val group =
                ConsolidationCandidateGroup(
                    subject = "用户",
                    canonicalPredicate = "trait",
                    facts =
                        listOf(f1, f2, f3, f4).map { f ->
                            EffectiveMemory(
                                factId = f.id,
                                subject = f.subject,
                                predicate = f.predicate,
                                value = f.value,
                                origin = MemoryOrigin.AUTOMATIC,
                                revision = 0L,
                                sourceTurnId = f.sourceTurnId,
                                observedAtEpochMillis = f.observedAtEpochMillis,
                                updatedAtEpochMillis = null,
                                isCurrent = true,
                            )
                        },
                )

            val responseJson =
                """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "content": "{\"merged_facts\":[{\"subject\":\"用户\",\"predicate\":\"trait\",\"value\":\"喜欢弹吉他和唱歌\",\"replaces\":[\"f1\",\"f2\"]},{\"subject\":\"用户\",\"predicate\":\"trait\",\"value\":\"周末喜欢爬山和露营\",\"replaces\":[\"f3\",\"f4\"]}],\"drop_ids\":[]}"
                    }
                  }]
                }
                """.trimIndent()
            val client =
                MemoryConsolidationClient(
                    providers = localProviders("test-model"),
                    credentials = MemoryCredentialResolver { null },
                    client = interceptedClient { chain -> jsonResponse(chain, responseJson) },
                    options = MemoryExtractionOptions(useJsonMode = true, useStreaming = false),
                )

            val outcome = client.consolidateGroup("conv-1", group, nowEpochMillis = 5_000L)
            assertTrue(outcome is MemoryConsolidationGroupOutcome.Ready)
            val plan = (outcome as MemoryConsolidationGroupOutcome.Ready).plan
            // f2 matches verbatim -> kept in place (not retracted); f1, f3, f4 retracted.
            assertFalse(f2.id in plan.retractFactIds)
            assertTrue(f1.id in plan.retractFactIds)
            assertTrue(f3.id in plan.retractFactIds)
            assertTrue(f4.id in plan.retractFactIds)
            assertEquals(1, plan.mergedObservations.size)
            assertTrue(plan.mergedObservations.single().sourceTurnId.startsWith("consolidated:"))

            val ledgerAfter =
                MemoryFactConsolidator.applyConsolidationPlan(
                    existingFacts = listOf(f1, f2, f3, f4),
                    overrides = emptyList(),
                    conversationId = "conv-1",
                    plan = plan,
                    appliedAtEpochMillis = 5_000L,
                )
            val activeValues = ledgerAfter.filter(TemporalMemoryFact::isCurrent).map { it.value }.toSet()
            assertEquals(setOf("喜欢弹吉他和唱歌", "周末喜欢爬山和露营"), activeValues)
        }

    @Test
    fun rt02PermanentFailureDoesNotDeadlockQueueAndSupportsControlledRetryAndBisection() {
        val store = InMemoryJobStore()
        val repo = MemoryExtractionJobRepository(store)
        val turns = (1..6).map { EligibleConversationTurn("t$it", it.toLong()) }

        // Enqueue and permanently fail ("t1", "t2") on a single-pass non-bisect failure.
        val first =
            repo.enqueueNextBatch(
                memoryScopeId = "scope-1",
                historyScopeId = "hist-1",
                orderedTurns = turns,
                providerProfileId = "p1",
                credentialHandle = "h1",
                now = 1_000L,
                batchSize = 2,
            )
        assertNotNull(first)
        val claimedFirst = repo.claimDue(1_000L)
        assertNotNull(claimedFirst)
        assertTrue(repo.fail(claimedFirst!!, now = 1_100L, safeError = "client", permanent = true))
        assertEquals(MemoryExtractionJob.State.PERMANENT_FAILURE, repo.list().single().state)

        // coveredTurnIds must include permanent failures; next enqueue must advance to ("t3", "t4").
        assertEquals(setOf("t1", "t2"), repo.coveredTurnIds("hist-1"))
        val second =
            repo.enqueueNextBatch(
                memoryScopeId = "scope-1",
                historyScopeId = "hist-1",
                orderedTurns = turns,
                providerProfileId = "p1",
                credentialHandle = "h1",
                now = 2_000L,
                batchSize = 2,
            )
        assertNotNull("Queue must not deadlock after a permanent failure", second)
        assertEquals(listOf("t3", "t4"), second!!.turnIds)

        // retryPermanentFailures explicitly resurrects ("t1", "t2").
        val retried = repo.retryPermanentFailures("scope-1", now = 2_500L, credentialHandle = "h2")
        assertEquals(1, retried)
        val resurrected = repo.list().first { it.turnIds == listOf("t1", "t2") }
        assertEquals(MemoryExtractionJob.State.RETRY_WAIT, resurrected.state)
        assertEquals(0, resurrected.attemptCount)

        // Multi-turn response failure via QueueRunner bisects into two ordered PENDING children.
        val runner = MemoryExtractionQueueRunner(repo, clockMillis = { 3_000L })
        var finishedState: MemoryExtractionJob.State? = null
        runner.runNext(
            buildInput = { it },
            execute = { _, _, complete ->
                complete(
                    MemoryExtractionFailurePolicy.classify(
                        safeMessage = "Memory-extraction response failed validation.",
                        httpStatus = null,
                    ),
                )
            },
            observer = { result ->
                if (result is MemoryExtractionQueueRunner.Result.Finished) finishedState = result.state
            },
        )
        assertEquals(MemoryExtractionJob.State.PENDING, finishedState)
        val bisected = repo.list().filter { it.id.startsWith("memory:bisect:") }.sortedBy { it.id }
        assertEquals(2, bisected.size)
        assertEquals(listOf("t1"), bisected[0].turnIds)
        assertEquals(listOf("t2"), bisected[1].turnIds)
    }

    @Test
    fun rt03ProviderCapabilitiesMistralArrayBomSseAndStreamError() {
        // Capability checks
        val deepseekCap = MemoryProviderCompatibility.resolveCapability("https://api.deepseek.com/v1", "deepseek-chat")
        assertEquals(ThinkingControlMode.DEEPSEEK_THINKING_DISABLED, deepseekCap.thinkingControl)
        val o3Cap = MemoryProviderCompatibility.resolveCapability("https://api.openai.com/v1", "o3-mini")
        assertTrue(o3Cap.useMaxCompletionTokens)
        assertFalse(o3Cap.sendTemperature)
        val genericCap = MemoryProviderCompatibility.resolveCapability("http://127.0.0.1:18080/v1", "gpt-4o-mini")
        assertEquals(ThinkingControlMode.NONE, genericCap.thinkingControl)
        assertTrue(genericCap.sendTemperature)

        // BOM + : OPENROUTER PROCESSING + Mistral thinking/text array -> plain string transition
        val sseBody =
            "\uFEFF: OPENROUTER PROCESSING\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":[{\"type\":\"thinking\",\"thinking\":[{\"type\":\"text\",\"text\":\"{bad draft}\"}]},{\"type\":\"text\",\"text\":\"{\\\"facts\\\":[{\\\"subject\\\":\\\"艾琳\\\",\"}]}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"\\\"predicate\\\":\\\"likes\\\",\\\"value\\\":\\\"乌龙茶\\\",\\\"source_turn_id\\\":\\\"t1\\\"}]}\"},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n"
        val mistralClient =
            MemoryExtractionClient(
                providers = remoteProviders("https://api.mistral.ai/v1", "mistral-large-4"),
                credentials = MemoryCredentialResolver { "sk-test-token" },
                client = interceptedClient { chain -> sseResponse(chain, sseBody) },
                options = MemoryExtractionOptions(useStreaming = true),
            )
        val outcome = runExtractSync(mistralClient, singleTurnInput("t1"))
        assertTrue(outcome is MemoryExtractionOutcome.Success)
        val facts = (outcome as MemoryExtractionOutcome.Success).result.facts
        assertEquals(1, facts.size)
        assertEquals("乌龙茶", facts.single().value)

        // Mid-stream SSE error must fail cleanly instead of succeeding empty.
        val errorSse =
            ": OPENROUTER PROCESSING\n\n" +
                "data: {\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"error\"}]}\n\n" +
                "data: [DONE]\n\n"
        val errClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client = interceptedClient { chain -> sseResponse(chain, errorSse) },
                options = MemoryExtractionOptions(useStreaming = true),
            )
        val errOutcome = runExtractSync(errClient, singleTurnInput("t1"))
        assertTrue(errOutcome is MemoryExtractionOutcome.Failure)
    }

    @Test
    fun rt03TruncationEscalationDeepSeekSpacesGeminiPseudoStopAndStreamTimeoutFallback() {
        // 1) finish_reason=length at 4096 -> escalates to 8192 with stream=true and succeeds.
        val seenRequests = CopyOnWriteArrayList<JSONObject>()
        val lengthClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        val req = readJsonBody(chain)
                        seenRequests += req
                        if (seenRequests.size == 1) {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"length","message":{"content":"{\"facts\":[{\"sub"}}]}""",
                            )
                        } else {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[]}"}}]}""",
                            )
                        }
                    },
                options = MemoryExtractionOptions(useJsonMode = true, maxTokens = 4_096, useStreaming = false),
            )
        assertTrue(runExtractSync(lengthClient, singleTurnInput("t1")) is MemoryExtractionOutcome.Success)
        assertEquals(2, seenRequests.size)
        assertEquals(4_096, seenRequests[0].getInt("max_tokens"))
        assertEquals(8_192, seenRequests[1].getInt("max_tokens"))
        assertTrue(seenRequests[1].getBoolean("stream"))

        // 2) DeepSeek all-spaces json_object response -> disables response_format + escalates budget.
        val dsRequests = CopyOnWriteArrayList<JSONObject>()
        val dsClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        val req = readJsonBody(chain)
                        dsRequests += req
                        if (dsRequests.size == 1) {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"stop","message":{"content":"     "}}]}""",
                            )
                        } else {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[]}"}}]}""",
                            )
                        }
                    },
                options = MemoryExtractionOptions(useJsonMode = true, maxTokens = 4_096, useStreaming = false),
            )
        assertTrue(runExtractSync(dsClient, singleTurnInput("t1")) is MemoryExtractionOutcome.Success)
        assertTrue(dsRequests[0].has("response_format"))
        assertFalse(dsRequests[1].has("response_format"))

        // 3) Gemini pseudo-"stop" (completion_tokens >= max_tokens + truncated JSON) -> escalates.
        val gemAttempts = AtomicInteger(0)
        val gemClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        if (gemAttempts.incrementAndGet() == 1) {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[{\"sub"}}],"usage":{"completion_tokens":4096}}""",
                            )
                        } else {
                            jsonResponse(
                                chain,
                                """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[]}"}}]}""",
                            )
                        }
                    },
                options = MemoryExtractionOptions(maxTokens = 4_096, useStreaming = false),
            )
        assertTrue(runExtractSync(gemClient, singleTurnInput("t1")) is MemoryExtractionOutcome.Success)
        assertEquals(2, gemAttempts.get())

        // 4) Non-streaming SocketTimeoutException -> automatically falls back to stream=true.
        val timeoutReqs = CopyOnWriteArrayList<JSONObject>()
        val timeoutClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        val req = readJsonBody(chain)
                        timeoutReqs += req
                        if (timeoutReqs.size == 1) throw SocketTimeoutException("Read timed out")
                        sseResponse(
                            chain,
                            "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"facts\\\":[]}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                        )
                    },
                options = MemoryExtractionOptions(useStreaming = false),
            )
        assertTrue(runExtractSync(timeoutClient, singleTurnInput("t1")) is MemoryExtractionOutcome.Success)
        assertFalse(timeoutReqs[0].getBoolean("stream"))
        assertTrue(timeoutReqs[1].getBoolean("stream"))
    }

    @Test
    fun rt03LargeSseOver256KiBAndInFlightBisectionSucceed() {
        // 1) > 350 KiB raw SSE wire stream with long reasoning_content parses cleanly.
        val hugeSse =
            buildString {
                val pad = "思考".repeat(120)
                repeat(1_200) {
                    append("data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"").append(pad).append("\"}}]}\n\n")
                }
                append(
                    """data: {"choices":[{"delta":{"content":"{\"facts\":[{\"subject\":\"用户\",\"predicate\":\"likes\",\"value\":\"红茶\",\"source_turn_id\":\"t1\"}]}"},"finish_reason":"stop"}]}""" + "\n\n",
                )
                append("data: [DONE]\n\n")
            }
        assertTrue(hugeSse.toByteArray(Charsets.UTF_8).size > 350 * 1024)
        val sseClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client = interceptedClient { chain -> sseResponse(chain, hugeSse) },
                options = MemoryExtractionOptions(useStreaming = true),
            )
        val sseOutcome = runExtractSync(sseClient, singleTurnInput("t1"))
        assertTrue(sseOutcome is MemoryExtractionOutcome.Success)
        assertEquals("红茶", (sseOutcome as MemoryExtractionOutcome.Success).result.facts.single().value)

        // 2) Persistent truncation at max budget (16384) bisects 2-turn batch and merges both halves.
        val bisectInput =
            MemoryExtractionInput(
                conversationId = "conv-bisect",
                turns =
                    listOf(
                        EligibleConversationTurn("t1", 1L),
                        EligibleConversationTurn("t2", 2L),
                    ),
                textByTurnId =
                    mapOf(
                        "t1" to "User: 我喜欢绿茶。\nAssistant: 记住了。",
                        "t2" to "User: 我住在京都。\nAssistant: 好的。",
                    ),
            )
        val bisectCalls = AtomicInteger(0)
        val bisectClient =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        val bodyText = readJsonBody(chain).toString()
                        val step = bisectCalls.incrementAndGet()
                        when {
                            step == 1 ->
                                jsonResponse(
                                    chain,
                                    """{"choices":[{"finish_reason":"length","message":{"content":"{\"facts\":["}}]}""",
                                )
                            bodyText.contains("绿茶") ->
                                jsonResponse(
                                    chain,
                                    """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[{\"subject\":\"用户\",\"predicate\":\"likes\",\"value\":\"绿茶\",\"source_turn_id\":\"t1\"}]}"}}]}""",
                                )
                            else ->
                                jsonResponse(
                                    chain,
                                    """{"choices":[{"finish_reason":"stop","message":{"content":"{\"facts\":[{\"subject\":\"用户\",\"predicate\":\"location\",\"value\":\"京都\",\"source_turn_id\":\"t2\"}]}"}}]}""",
                                )
                        }
                    },
                options = MemoryExtractionOptions(maxTokens = 16_384, useStreaming = true),
            )
        val merged = runExtractSync(bisectClient, bisectInput)
        assertTrue(merged is MemoryExtractionOutcome.Success)
        val values = (merged as MemoryExtractionOutcome.Success).result.facts.map { it.value }.toSet()
        assertEquals(setOf("绿茶", "京都"), values)
        assertEquals(3, bisectCalls.get())
    }

    @Test
    fun rt06LlmSceneSummaryRecordTracksAllTurnsAcrossOverflowAndSpecialCharacters() {
        val longTurns = (1..20).map { i -> "turn-${i.toString().padStart(2, '0')}-${"x".repeat(200)}" }
        val id = LlmSceneSummaryRecord.recordId("conv-overflow", longTurns)
        assertTrue("Record ID must stay within MemoryTextCodec 4096-byte limit", id.toByteArray(Charsets.UTF_8).size <= 4_096)
        assertTrue(id.contains(":overflow:"))
        // Both early inline turns and late overflow turns must match on rollback.
        assertTrue(LlmSceneSummaryRecord.referencesAnyTurn(id, setOf(longTurns.first())))
        assertTrue(LlmSceneSummaryRecord.referencesAnyTurn(id, setOf(longTurns[17])))
        assertTrue(LlmSceneSummaryRecord.referencesAnyTurn(id, setOf(longTurns.last())))
        assertFalse(LlmSceneSummaryRecord.referencesAnyTurn(id, setOf("unrelated-turn")))

        // Percent and comma escaping must be bijective.
        val specialTurns = listOf("turn,1", "turn%2C2", "turn%253")
        val specialId = LlmSceneSummaryRecord.recordId("conv-special", specialTurns)
        for (turn in specialTurns) {
            assertTrue("Special turn ID not matched: $turn", LlmSceneSummaryRecord.referencesAnyTurn(specialId, setOf(turn)))
        }
    }

    @Test
    fun rt04AndRt09SemanticDedupPolarityAndOffThreadPipelineApplyBatch() =
        runBlocking {
            val existing = listOf(makeFact("conv-1", "t1", "用户", "note", "喜欢乌龙茶", 1_000L))
            val incomingBenign = TemporalFactObservation("conv-1", "t2", "用户", "note", "非常喜欢乌龙茶", 2_000L)
            val incomingNegated = TemporalFactObservation("conv-1", "t3", "用户", "note", "不喜欢乌龙茶", 3_000L)

            val deduped =
                MemorySemanticDeduplicator.deduplicateObservations(
                    observations = listOf(incomingBenign, incomingNegated),
                    existingCurrent = existing,
                    embedSimilarity = { texts -> List(texts.size) { listOf(1f, 0f, 0f, 0f) } },
                )
            // "非常" is benign -> aligns to existing "喜欢乌龙茶"; "不" is real negation -> preserved!
            assertEquals("喜欢乌龙茶", deduped[0].value)
            assertEquals("不喜欢乌龙茶", deduped[1].value)

            // Pipeline runs off OkHttp callback thread and applies same-ms add->retract->add causally.
            val factStore = InMemoryTemporalFactStore()
            val textStore = InMemoryTextStore()
            val responseJson =
                """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "content": "{\"facts\":[{\"subject\":\"用户\",\"predicate\":\"location\",\"value\":\"北京\",\"source_turn_id\":\"t1\"},{\"subject\":\"用户\",\"predicate\":\"location\",\"value\":\"北京\",\"source_turn_id\":\"t3\"}],\"retractions\":[{\"subject\":\"用户\",\"predicate\":\"location\",\"value\":\"北京\",\"source_turn_id\":\"t2\"}]}"
                    }
                  }]
                }
                """.trimIndent()
            val client =
                MemoryExtractionClient(
                    providers = localProviders("test-model"),
                    credentials = MemoryCredentialResolver { null },
                    client = interceptedClient { chain -> jsonResponse(chain, responseJson) },
                )
            val pipeline =
                TemporalFactExtractionPipeline(
                    client = client,
                    factStore = factStore,
                    memoryTextStore = textStore,
                )
            val sameTs = 1_700_000_000_000L
            val batchInput =
                MemoryExtractionInput(
                    conversationId = "conv-pipe",
                    turns =
                        listOf(
                            EligibleConversationTurn("t1", 1L),
                            EligibleConversationTurn("t2", 2L),
                            EligibleConversationTurn("t3", 3L),
                        ),
                    textByTurnId =
                        mapOf(
                            "t1" to "User: 我住在北京。\nAssistant: 好。",
                            "t2" to "User: 我搬离北京了。\nAssistant: 好。",
                            "t3" to "User: 我又回北京了。\nAssistant: 好。",
                        ),
                    turnObservedAtEpochMillis = mapOf("t1" to sameTs, "t2" to sameTs, "t3" to sameTs),
                )
            val latch = CountDownLatch(1)
            val commitThreadName = AtomicReference<String>("")
            val outcomeRef = AtomicReference<TemporalFactPipelineOutcome>()
            pipeline.extractAndPersist(
                input = batchInput,
                commitGate = { commit ->
                    commitThreadName.set(Thread.currentThread().name)
                    commit()
                },
            ) { outcome ->
                outcomeRef.set(outcome)
                latch.countDown()
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertTrue(commitThreadName.get().startsWith("memory-extraction-pipeline-"))
            val saved = outcomeRef.get() as TemporalFactPipelineOutcome.Saved
            assertEquals(1, saved.retractedFacts)
            assertEquals(1, saved.currentFacts)
            val loadedFacts = (factStore.load() as TemporalFactLoadResult.Loaded).facts
            assertEquals("t3", loadedFacts.single(TemporalMemoryFact::isCurrent).sourceTurnId)
        }

    @Test
    fun rt07JsonRecoveryHandlesUnbalancedPreambleTrailingEmptyObjectAndTrailingCommas() {
        val raw =
            "<think>草稿 {未闭合\n" +
                "</think>先思考一下 { 不完整前缀\n" +
                "```json\n" +
                "{\"facts\": [{\"subject\": \"用户\", \"predicate\": \"likes\", \"value\": \"抹茶\", \"source_turn_id\": \"t1\",},],}\n" +
                "```\n" +
                "补充说明：{}"
        val client =
            MemoryExtractionClient(
                providers = localProviders("test-model"),
                credentials = MemoryCredentialResolver { null },
                client =
                    interceptedClient { chain ->
                        val payload =
                            JSONObject()
                                .put(
                                    "choices",
                                    org.json.JSONArray().put(
                                        JSONObject()
                                            .put("finish_reason", "stop")
                                            .put("message", JSONObject().put("content", raw)),
                                    ),
                                )
                        jsonResponse(chain, payload.toString())
                    },
                options = MemoryExtractionOptions(useJsonMode = false, useStreaming = false),
            )
        val outcome = runExtractSync(client, singleTurnInput("t1"))
        assertTrue(outcome is MemoryExtractionOutcome.Success)
        val facts = (outcome as MemoryExtractionOutcome.Success).result.facts
        assertEquals(1, facts.size)
        assertEquals("抹茶", facts.single().value)
    }

    @Test
    fun rt08RollbackRespectsSurvivingRetractionsAndManualDeletesWhileSynonymsShareLogicalKey() {
        val f1 = makeFact("conv-1", "t1", "用户", "居住", "北京", 1_000L)
        val closedByManual = f1.copy(validUntilEpochMillis = 2_000L, closedByTurnId = "manual:delete")
        val f2 = makeFact("conv-1", "t2", "用户", "location", "上海", 3_000L)
        val afterRollback = TemporalFactLedger.rollbackTurns(listOf(closedByManual, f2), "conv-1", setOf("t2"))
        // Manual deletion must stay closed even when t2 is rolled back.
        assertFalse(afterRollback.single { it.id == f1.id }.isCurrent)
        assertEquals(
            MemoryLogicalKey.of("用户", "location"),
            MemoryLogicalKey.of("用户", "居住"),
        )
    }

    @Test
    fun rt09ConsolidationConstrainsHallucinatedPredicateAndQueueRunnerBisectsPoisonBuildInput() =
        runBlocking {
            val f1 = makeFact("conv-1", "t1", "用户", "likes", "喝绿茶", 1_000L)
            val f2 = makeFact("conv-1", "t2", "用户", "likes", "喝乌龙茶", 2_000L)
            val f3 = makeFact("conv-1", "t3", "用户", "likes", "喝红茶", 3_000L)
            val group =
                ConsolidationCandidateGroup(
                    subject = "用户",
                    canonicalPredicate = "likes",
                    facts =
                        listOf(f1, f2, f3).map { f ->
                            EffectiveMemory(
                                factId = f.id,
                                subject = f.subject,
                                predicate = f.predicate,
                                value = f.value,
                                origin = MemoryOrigin.AUTOMATIC,
                                revision = 0L,
                                sourceTurnId = f.sourceTurnId,
                                observedAtEpochMillis = f.observedAtEpochMillis,
                                updatedAtEpochMillis = null,
                                isCurrent = true,
                            )
                        },
                )
            val badPayload =
                """
                {
                  "choices": [{
                    "finish_reason": "stop",
                    "message": {
                      "content": "{\"merged_facts\":[{\"subject\":\"别人\",\"predicate\":\"location\",\"value\":\"喜欢喝各类中式茶\",\"replaces\":[\"f1\",\"f2\",\"f3\"]}],\"drop_ids\":[]}"
                    }
                  }]
                }
                """.trimIndent()
            val client =
                MemoryConsolidationClient(
                    providers = localProviders("test-model"),
                    credentials = MemoryCredentialResolver { null },
                    client = interceptedClient { chain -> jsonResponse(chain, badPayload) },
                    options = MemoryExtractionOptions(useJsonMode = true, useStreaming = false),
                )
            val outcome = client.consolidateGroup("conv-1", group, nowEpochMillis = 4_000L)
            assertTrue(outcome is MemoryConsolidationGroupOutcome.Ready)
            val merged = (outcome as MemoryConsolidationGroupOutcome.Ready).plan.mergedObservations.single()
            assertEquals("用户", merged.subject)
            assertEquals("likes", merged.predicate)

            // QueueRunner bisects a multi-turn job when buildInput fails permanently on one turn.
            val jobStore = InMemoryJobStore()
            val jobRepo = MemoryExtractionJobRepository(jobStore)
            jobRepo.enqueueNextBatch(
                memoryScopeId = "scope-b",
                historyScopeId = "hist-b",
                orderedTurns = listOf(EligibleConversationTurn("t1", 1L), EligibleConversationTurn("t2", 2L)),
                providerProfileId = "p1",
                credentialHandle = null,
                now = 1_000L,
                batchSize = 2,
            )
            val runner = MemoryExtractionQueueRunner(jobRepo, clockMillis = { 2_000L })
            runner.runNext<Unit>(
                buildInput = { throw IllegalArgumentException("poison turn") },
                execute = { _, _, _ -> error("should not execute") },
                observer = {},
            )
            val bisected = jobRepo.list().filter { it.id.startsWith("memory:bisect:") }
            assertEquals(2, bisected.size)
        }

    private fun runExtractSync(
        client: MemoryExtractionClient,
        input: MemoryExtractionInput,
    ): MemoryExtractionOutcome {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<MemoryExtractionOutcome>()
        client.extract(input) { outcome ->
            ref.set(outcome)
            latch.countDown()
        }
        assertTrue("Extraction timed out in unit test", latch.await(10, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun singleTurnInput(turnId: String): MemoryExtractionInput =
        MemoryExtractionInput(
            conversationId = "conv-test",
            turns = listOf(EligibleConversationTurn(turnId, 1L)),
            textByTurnId = mapOf(turnId to "User: 我喜欢乌龙茶。\nAssistant: 记住了。"),
        )

    private fun localProviders(modelId: String): ProviderProfileSet =
        ProviderProfileSet(
            profiles =
                listOf(
                    ProviderProfile(
                        id = "mem-local",
                        kind = ProviderKind.MEMORY_EXTRACTION,
                        baseUrl = "http://127.0.0.1:18080/v1",
                        modelId = modelId,
                        credentialHandle = null,
                    ),
                ),
            selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to "mem-local"),
        )

    private fun remoteProviders(
        baseUrl: String,
        modelId: String,
    ): ProviderProfileSet =
        ProviderProfileSet(
            profiles =
                listOf(
                    ProviderProfile(
                        id = "mem-remote",
                        kind = ProviderKind.MEMORY_EXTRACTION,
                        baseUrl = baseUrl,
                        modelId = modelId,
                        credentialHandle = "test-handle",
                    ),
                ),
            selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to "mem-remote"),
        )

    private fun interceptedClient(handler: (Interceptor.Chain) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor(handler)).build()

    private fun readJsonBody(chain: Interceptor.Chain): JSONObject {
        val buffer = Buffer()
        chain.request().body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    private fun jsonResponse(
        chain: Interceptor.Chain,
        body: String,
        code: Int = 200,
    ): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun sseResponse(
        chain: Interceptor.Chain,
        body: String,
    ): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body(body.toResponseBody("text/event-stream; charset=utf-8".toMediaType()))
            .build()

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

    private class InMemoryJobStore : MemoryExtractionJobPersistence {
        private var jobs: List<MemoryExtractionJob> = emptyList()

        override fun save(jobs: List<MemoryExtractionJob>) {
            this.jobs = jobs.toList()
        }

        override fun load(): MemoryExtractionJobLoadResult =
            if (jobs.isEmpty()) MemoryExtractionJobLoadResult.Missing else MemoryExtractionJobLoadResult.Loaded(jobs)
    }

    private class InMemoryTemporalFactStore : TemporalFactPersistence {
        private var facts: List<TemporalMemoryFact> = emptyList()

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
            val updated = transform(records)
            records = updated.toList()
            return updated
        }

        override fun loadMemoryTexts(): List<MemoryTextRecord> = records
    }
}
