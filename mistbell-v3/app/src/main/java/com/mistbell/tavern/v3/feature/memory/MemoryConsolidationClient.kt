@file:Suppress(
    "ComplexCondition",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
)

package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.ConsolidationCandidateGroup
import com.mistbell.tavern.v3.core.memory.ConsolidationPlan
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.MemoryFactConsolidator
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryOverridePersistence
import com.mistbell.tavern.v3.core.storage.MemoryTextPersistence
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactPersistence
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface MemoryConsolidationGroupOutcome {
    data class Ready(val plan: ConsolidationPlan) : MemoryConsolidationGroupOutcome

    data object NoReductionNeeded : MemoryConsolidationGroupOutcome

    data class Failed(val safeMessage: String, val httpStatus: Int? = null) : MemoryConsolidationGroupOutcome
}

data class MemoryConsolidationSummary(
    val localRetracted: Int,
    val llmRetracted: Int,
    val llmMergedCreated: Int,
    val remainingFragmentedGroups: Int,
    val warnings: List<String> = emptyList(),
)

/**
 * LLM-backed deep memory consolidation client.
 *
 * Merges fragmented additive facts (for example dozens of scattered `event` or `note` entries for
 * one subject) into compact, high-density durable facts while:
 * - Validating strict alias provenance so unreferenced or user-curated facts are never touched.
 * - Keeping matching source facts in-place and assigning `consolidated:` lineage IDs to newly
 *   synthesized facts so 2P-Set tombstone collisions can never lose memories.
 * - Disabling or lowering reasoning effort, streaming SSE keepalives, and escalating budget or
 *   bisecting oversized groups on truncation.
 */
class MemoryConsolidationClient(
    private val providers: ProviderProfileSet,
    private val credentials: MemoryCredentialResolver,
    client: OkHttpClient = SHARED_HTTP_CLIENT,
    private val options: MemoryExtractionOptions = MemoryExtractionOptions(useJsonMode = true, useStreaming = true),
    private val onDiagnostic: (String, String) -> Unit = { _, _ -> },
) {
    private val httpClient =
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(MemoryExtractionClient.DEFAULT_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(MemoryExtractionTimeouts.CALL_MILLIS, TimeUnit.MILLISECONDS)
            .build()

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    suspend fun consolidateGroup(
        conversationId: String,
        group: ConsolidationCandidateGroup,
        nowEpochMillis: Long = System.currentTimeMillis(),
    ): MemoryConsolidationGroupOutcome =
        withContext(Dispatchers.IO) {
            if (group.facts.size < 2) return@withContext MemoryConsolidationGroupOutcome.NoReductionNeeded
            val profile =
                providers.profileFor(ProviderKind.MEMORY_EXTRACTION)
                    ?: return@withContext MemoryConsolidationGroupOutcome.Failed(
                        "No enabled memory-extraction provider is configured.",
                    )
            val validation = EndpointPolicy.validateBaseUrl(profile.baseUrl)
            val baseUrl =
                validation.normalizedBaseUrl
                    ?: return@withContext MemoryConsolidationGroupOutcome.Failed(
                        validation.reason ?: "Memory provider base URL is invalid.",
                    )
            if (profile.modelId.isBlank()) {
                return@withContext MemoryConsolidationGroupOutcome.Failed("Memory model ID is required.")
            }
            val uri = URI(baseUrl)
            val host = uri.host?.trim('[', ']')?.lowercase(Locale.ROOT)
            val localHttp =
                uri.scheme.equals("http", ignoreCase = true) &&
                    host != null && host in LOOPBACK_HOSTS
            val key =
                profile.credentialHandle?.takeIf(String::isNotBlank)?.let { handle ->
                    credentials.resolve(handle)?.trim()?.takeIf(String::isNotEmpty)
                        ?: return@withContext MemoryConsolidationGroupOutcome.Failed(
                            "Saved memory credential is unavailable.",
                        )
                }
            if (key == null && !localHttp) {
                return@withContext MemoryConsolidationGroupOutcome.Failed("A credential is required.")
            }

            val capability = MemoryProviderCompatibility.resolveCapability(baseUrl, profile.modelId)
            val initialConfig =
                MemoryProviderCompatibility.initialAttemptConfig(
                    capability = capability,
                    requestedMaxTokens = options.maxTokens,
                    requestedJsonMode = options.useJsonMode,
                    requestedStreaming = options.useStreaming,
                )
            consolidateWithRecovery(
                conversationId = conversationId,
                group = group,
                nowEpochMillis = nowEpochMillis,
                baseUrl = baseUrl,
                modelId = profile.modelId,
                key = key,
                capability = capability,
                initialConfig = initialConfig,
                bisectionDepth = 0,
            )
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    private suspend fun consolidateWithRecovery(
        conversationId: String,
        group: ConsolidationCandidateGroup,
        nowEpochMillis: Long,
        baseUrl: String,
        modelId: String,
        key: String?,
        capability: MemoryProviderCapability,
        initialConfig: MemoryRequestAttemptConfig,
        bisectionDepth: Int,
    ): MemoryConsolidationGroupOutcome {
        val messages = buildMessages(group)
        var config = initialConfig
        var retriedCompat = false
        var retriedJson = false
        var retriedStream = false
        var escalations = 0

        runCatching {
            onDiagnostic(
                "memory.consolidation.request.started",
                "model=$modelId; predicate=${group.canonicalPredicate}; facts=${group.facts.size}; " +
                    "stream=${config.useStreaming}; maxTokens=${config.maxTokens}; " +
                    "thinking=${capability.thinkingControl.name}",
            )
        }

        while (true) {
            when (val http = executeRequest(baseUrl, modelId, key, messages, capability, config)) {
                is HttpOutcome.TransportError -> {
                    if (http.timedOut && !config.useStreaming && !retriedStream) {
                        retriedStream = true
                        runCatching { onDiagnostic("memory.consolidation.stream.fallback", "trigger=timeout") }
                        config = config.copy(useStreaming = true)
                        continue
                    }
                    return MemoryConsolidationGroupOutcome.Failed(http.safeMessage)
                }
                is HttpOutcome.HttpError -> {
                    if (http.code in MemoryProviderCompatibility.COMPAT_FALLBACK_STATUSES) {
                        val hasExtraControls =
                            config.useThinkingControl || config.useMaxCompletionTokens || !config.sendTemperature
                        if (hasExtraControls && !retriedCompat) {
                            retriedCompat = true
                            runCatching { onDiagnostic("memory.consolidation.compat_params.fallback", "status=${http.code}") }
                            config =
                                config.copy(
                                    useThinkingControl = false,
                                    useMaxCompletionTokens = false,
                                    sendTemperature = true,
                                )
                            continue
                        }
                        if (config.useJsonMode && !retriedJson) {
                            retriedJson = true
                            runCatching { onDiagnostic("memory.consolidation.json_mode.fallback", "status=${http.code}") }
                            config = config.copy(useJsonMode = false)
                            continue
                        }
                    }
                    if (http.code in MemoryProviderCompatibility.RELAY_TIMEOUT_STATUSES &&
                        !config.useStreaming &&
                        !retriedStream
                    ) {
                        retriedStream = true
                        runCatching { onDiagnostic("memory.consolidation.stream.fallback", "trigger=http_${http.code}") }
                        config = config.copy(useStreaming = true)
                        continue
                    }
                    return MemoryConsolidationGroupOutcome.Failed(
                        "Memory consolidation returned HTTP ${http.code}.",
                        httpStatus = http.code,
                    )
                }
                is HttpOutcome.Parsed -> {
                    when (val outcome = parsePlan(http.response, conversationId, group, nowEpochMillis, config.maxTokens)) {
                        is ParsePlanOutcome.Resolved -> return outcome.result
                        is ParsePlanOutcome.Truncated -> {
                            val nextBudget = MemoryProviderCompatibility.nextBudgetTier(config.maxTokens)
                            if (nextBudget != null && escalations < MAX_BUDGET_ESCALATIONS) {
                                escalations++
                                val nextJsonMode = if (outcome.blankOrSpaceContent) false else config.useJsonMode
                                runCatching {
                                    onDiagnostic(
                                        "memory.consolidation.truncation.escalate",
                                        "reason=${outcome.reason}; fromMaxTokens=${config.maxTokens}; " +
                                            "toMaxTokens=$nextBudget; jsonMode=$nextJsonMode; stream=true",
                                    )
                                }
                                config =
                                    config.copy(
                                        maxTokens = nextBudget,
                                        useJsonMode = nextJsonMode,
                                        useStreaming = true,
                                    )
                                continue
                            }
                            if (group.facts.size >= MIN_BISECTABLE_GROUP_SIZE && bisectionDepth < MAX_BISECTION_DEPTH) {
                                runCatching {
                                    onDiagnostic(
                                        "memory.consolidation.truncation.bisect",
                                        "reason=${outcome.reason}; facts=${group.facts.size}; depth=$bisectionDepth",
                                    )
                                }
                                val mid = group.facts.size / 2
                                val leftGroup = group.copy(facts = group.facts.subList(0, mid))
                                val rightGroup = group.copy(facts = group.facts.subList(mid, group.facts.size))
                                val left =
                                    consolidateWithRecovery(
                                        conversationId,
                                        leftGroup,
                                        nowEpochMillis,
                                        baseUrl,
                                        modelId,
                                        key,
                                        capability,
                                        config.copy(useStreaming = true),
                                        bisectionDepth + 1,
                                    )
                                val right =
                                    consolidateWithRecovery(
                                        conversationId,
                                        rightGroup,
                                        nowEpochMillis,
                                        baseUrl,
                                        modelId,
                                        key,
                                        capability,
                                        config.copy(useStreaming = true),
                                        bisectionDepth + 1,
                                    )
                                return mergeBisectedOutcomes(left, right)
                            }
                            return MemoryConsolidationGroupOutcome.Failed(
                                "Memory consolidation response was truncated (${outcome.reason}).",
                            )
                        }
                    }
                }
            }
        }
    }

    private fun mergeBisectedOutcomes(
        left: MemoryConsolidationGroupOutcome,
        right: MemoryConsolidationGroupOutcome,
    ): MemoryConsolidationGroupOutcome {
        val plans =
            listOfNotNull(
                (left as? MemoryConsolidationGroupOutcome.Ready)?.plan,
                (right as? MemoryConsolidationGroupOutcome.Ready)?.plan,
            )
        if (plans.isNotEmpty()) {
            val retractIds = linkedSetOf<String>()
            val merged = mutableListOf<TemporalFactObservation>()
            plans.forEach { plan ->
                retractIds += plan.retractFactIds
                merged += plan.mergedObservations
            }
            return MemoryConsolidationGroupOutcome.Ready(ConsolidationPlan(retractIds, merged))
        }
        return when {
            left is MemoryConsolidationGroupOutcome.Failed -> left
            right is MemoryConsolidationGroupOutcome.Failed -> right
            else -> MemoryConsolidationGroupOutcome.NoReductionNeeded
        }
    }

    private sealed interface HttpOutcome {
        data class Parsed(val response: ParsedCompletionResponse) : HttpOutcome

        data class HttpError(val code: Int) : HttpOutcome

        data class TransportError(val safeMessage: String, val timedOut: Boolean = false) : HttpOutcome
    }

    private sealed interface ParsePlanOutcome {
        data class Resolved(val result: MemoryConsolidationGroupOutcome) : ParsePlanOutcome

        data class Truncated(val reason: String, val blankOrSpaceContent: Boolean) : ParsePlanOutcome
    }

    @Suppress("LongParameterList")
    private suspend fun executeRequest(
        baseUrl: String,
        modelId: String,
        key: String?,
        messages: JSONArray,
        capability: MemoryProviderCapability,
        config: MemoryRequestAttemptConfig,
    ): HttpOutcome =
        suspendCancellableCoroutine { continuation ->
            val bodyJson =
                MemoryProviderCompatibility.buildChatCompletionPayload(
                    modelId = modelId,
                    temperature = CONSOLIDATION_TEMPERATURE,
                    messages = messages,
                    capability = capability,
                    config = config,
                )
            val builder =
                Request.Builder()
                    .url(MemoryProviderCompatibility.completionsUrl(baseUrl))
                    .header("Accept", if (config.useStreaming) "text/event-stream" else "application/json")
                    .header("Content-Type", "application/json")
                    .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            if (key != null) builder.header("Authorization", "Bearer $key")
            val call = httpClient.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (continuation.isActive) {
                            val timedOut = MemoryProviderCompatibility.isTimeoutException(e)
                            continuation.resume(
                                HttpOutcome.TransportError(
                                    safeMessage =
                                        if (timedOut) {
                                            "Memory consolidation request timed out."
                                        } else {
                                            "Memory consolidation request failed."
                                        },
                                    timedOut = timedOut,
                                ),
                            )
                        }
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            try {
                                response.use { opened ->
                                    if (!opened.isSuccessful) {
                                        HttpOutcome.HttpError(opened.code)
                                    } else {
                                        val parsed = MemoryProviderCompatibility.readCompletionResponse(opened)
                                        if (parsed == null) {
                                            HttpOutcome.TransportError(
                                                "Memory consolidation response is empty or too large.",
                                            )
                                        } else {
                                            HttpOutcome.Parsed(parsed)
                                        }
                                    }
                                }
                            } catch (error: IOException) {
                                val timedOut = MemoryProviderCompatibility.isTimeoutException(error)
                                HttpOutcome.TransportError(
                                    safeMessage =
                                        if (timedOut) {
                                            "Memory consolidation request timed out."
                                        } else {
                                            "Memory consolidation response could not be processed."
                                        },
                                    timedOut = timedOut,
                                )
                            } catch (_: Exception) {
                                HttpOutcome.TransportError("Memory consolidation response could not be processed.")
                            }
                        if (continuation.isActive) continuation.resume(result)
                    }
                },
            )
        }

    private fun buildMessages(group: ConsolidationCandidateGroup): JSONArray {
        val items = JSONArray()
        group.facts.forEachIndexed { index, fact ->
            items.put(
                JSONObject()
                    .put("alias", "f${index + 1}")
                    .put("subject", fact.subject)
                    .put("predicate", fact.predicate)
                    .put("value", fact.value),
            )
        }
        val systemPrompt =
            """
            You consolidate fragmented long-term memory facts for a single entity and category.
            Merge overlapping, repetitive, or overly granular facts into fewer, concise, high-density
            atomic facts while preserving every distinct durable detail, relationship, item, or outcome.
            Do NOT invent new facts or drop unique important facts.
            Return exactly one JSON object:
            {
              "merged_facts": [
                {"subject": "...", "predicate": "...", "value": "...", "replaces": ["f1", "f3"]}
              ],
              "drop_ids": ["f2"]
            }
            Rules:
            - "replaces" must list 2 or more input aliases merged into that single concise fact.
            - "drop_ids" (optional) lists pure duplicate aliases already fully covered by another kept fact.
            - Unmentioned aliases stay untouched.
            - Return {"merged_facts":[],"drop_ids":[]} if no safe reduction is possible.
            Return JSON directly without Markdown fences or commentary.
            """.trimIndent()
        val userPayload =
            JSONObject()
                .put("subject", group.subject)
                .put("category", group.canonicalPredicate)
                .put("facts", items)
        return JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPayload.toString()))
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private fun parsePlan(
        response: ParsedCompletionResponse,
        conversationId: String,
        group: ConsolidationCandidateGroup,
        nowEpochMillis: Long,
        requestedMaxTokens: Int,
    ): ParsePlanOutcome {
        if (response.streamError) {
            return ParsePlanOutcome.Resolved(
                MemoryConsolidationGroupOutcome.Failed("Memory consolidation provider returned an error."),
            )
        }

        val preTrunc =
            MemoryProviderCompatibility.detectTruncationReason(
                parsed = response,
                requestedMaxTokens = requestedMaxTokens,
                parseFailed = false,
            )
        var candidateText = response.content
        if (preTrunc == "cot_exhausted_empty_content" &&
            !response.finishReason.equals("length", ignoreCase = true) &&
            response.reasoning.isNotBlank()
        ) {
            val reasoningJson = parseJsonObject(response.reasoning)
            if (reasoningJson != null && (reasoningJson.has("merged_facts") || reasoningJson.has("drop_ids"))) {
                candidateText = response.reasoning
            } else {
                return ParsePlanOutcome.Truncated(preTrunc, blankOrSpaceContent = true)
            }
        } else if (preTrunc != null) {
            return ParsePlanOutcome.Truncated(preTrunc, blankOrSpaceContent = response.content.isBlank())
        }

        val jsonObject = parseJsonObject(candidateText)
        if (jsonObject == null) {
            val postTrunc =
                MemoryProviderCompatibility.detectTruncationReason(
                    parsed = response,
                    requestedMaxTokens = requestedMaxTokens,
                    parseFailed = true,
                )
            return if (postTrunc != null) {
                ParsePlanOutcome.Truncated(postTrunc, blankOrSpaceContent = response.content.isBlank())
            } else {
                ParsePlanOutcome.Resolved(
                    MemoryConsolidationGroupOutcome.Failed("Memory consolidation response failed validation."),
                )
            }
        }
        if (jsonObject.has("error") && !jsonObject.isNull("error")) {
            return ParsePlanOutcome.Resolved(
                MemoryConsolidationGroupOutcome.Failed("Memory consolidation provider returned an error."),
            )
        }

        val byAlias = group.facts.mapIndexed { index, fact -> "f${index + 1}" to fact }.toMap()
        val retractIds = linkedSetOf<String>()
        val keptInPlaceIds = linkedSetOf<String>()
        val mergedObservations = mutableListOf<TemporalFactObservation>()

        val mergedArray = jsonObject.optJSONArray("merged_facts")
        if (mergedArray != null) {
            val count = minOf(mergedArray.length(), MAX_MERGED_FACTS)
            for (index in 0 until count) {
                val item = mergedArray.optJSONObject(index) ?: continue
                val rawSubject = item.optNonBlankString("subject")?.trim().orEmpty()
                val subject =
                    if (rawSubject.isNotBlank() && normalize(rawSubject) == normalize(group.subject)) {
                        rawSubject
                    } else {
                        group.subject
                    }
                val rawPredicate = item.optNonBlankString("predicate")?.trim().orEmpty()
                val predicate =
                    if (rawPredicate.isNotBlank() &&
                        TemporalFactLedger.isAdditivePredicate(rawPredicate) &&
                        MemoryFactConsolidator.canonicalConsolidatableGroup(rawPredicate) == group.canonicalPredicate
                    ) {
                        rawPredicate
                    } else {
                        group.canonicalPredicate
                    }
                val value = item.optNonBlankString("value")?.trim().orEmpty()
                val replacesArray = item.optJSONArray("replaces") ?: continue
                val replacedFacts =
                    (0 until replacesArray.length()).mapNotNull { rIndex ->
                        val alias = replacesArray.optString(rIndex).trim().lowercase(Locale.ROOT)
                        byAlias[alias]
                    }.distinctBy { it.factId }
                // Require merging at least 2 distinct source facts to guarantee actual compaction.
                if (replacedFacts.size < 2) continue
                if (subject.length > MAX_FIELD_CHARS || predicate.length > MAX_FIELD_CHARS ||
                    value.isBlank() || value.length > MAX_FIELD_CHARS
                ) {
                    continue
                }

                // Keep-in-Place: if the consolidated triple matches an existing replaced source
                // verbatim (after NFKC/case normalization), keep that source active and only retract
                // the redundant peers so we never collide with a 2P-Set tombstone ID.
                val targetTriple = normalizedTriple(subject, predicate, value)
                val identicalSource =
                    replacedFacts.firstOrNull { source ->
                        source.factId !in retractIds &&
                            normalizedTriple(source.subject, source.predicate, source.value) == targetTriple
                    }
                if (identicalSource != null) {
                    keptInPlaceIds += identicalSource.factId
                    replacedFacts
                        .filter { it.factId != identicalSource.factId && it.factId !in keptInPlaceIds }
                        .forEach { retractIds += it.factId }
                    continue
                }

                val newestSource =
                    replacedFacts.maxByOrNull { it.observedAtEpochMillis } ?: replacedFacts.last()
                val eligibleToRetract =
                    replacedFacts.filter { it.factId !in keptInPlaceIds && it.factId !in retractIds }
                if (eligibleToRetract.size < 2) continue
                eligibleToRetract.forEach { retractIds += it.factId }
                // Use a deterministic consolidation-namespaced sourceTurnId instead of reusing
                // newestSource.sourceTurnId so newly synthesized facts can never collide with
                // tombstoned turn-based fact IDs in TemporalFactLedger.
                val consolidationTurnId =
                    MemoryFactConsolidator.consolidatedSourceTurnId(
                        replacedFactIds = eligibleToRetract.map { it.factId },
                        disambiguator = "${targetTriple.first}|${targetTriple.second}|${targetTriple.third}",
                    )
                mergedObservations +=
                    TemporalFactObservation(
                        conversationId = conversationId,
                        sourceTurnId = consolidationTurnId,
                        subject = subject,
                        predicate = predicate,
                        value = value,
                        observedAtEpochMillis = maxOf(nowEpochMillis, newestSource.observedAtEpochMillis),
                    )
            }
        }

        val dropArray = jsonObject.optJSONArray("drop_ids")
        if (dropArray != null) {
            val count = minOf(dropArray.length(), group.facts.size)
            for (index in 0 until count) {
                val alias = dropArray.optString(index).trim().lowercase(Locale.ROOT)
                val target = byAlias[alias] ?: continue
                if (target.factId in keptInPlaceIds) continue
                // Never allow drop_ids to wipe the entire group without leaving at least one fact.
                if (retractIds.size + 1 < group.facts.size || mergedObservations.isNotEmpty() || keptInPlaceIds.isNotEmpty()) {
                    retractIds += target.factId
                }
            }
        }

        if (retractIds.isEmpty() || retractIds.size <= mergedObservations.size) {
            return ParsePlanOutcome.Resolved(MemoryConsolidationGroupOutcome.NoReductionNeeded)
        }
        runCatching {
            onDiagnostic(
                "memory.consolidation.plan.ready",
                "predicate=${group.canonicalPredicate}; retract=${retractIds.size}; " +
                    "merged=${mergedObservations.size}; keptInPlace=${keptInPlaceIds.size}",
            )
        }
        return ParsePlanOutcome.Resolved(
            MemoryConsolidationGroupOutcome.Ready(ConsolidationPlan(retractIds, mergedObservations)),
        )
    }

    private fun parseJsonObject(text: String): JSONObject? =
        MemoryJsonRecovery.parseObjectWithRecovery(
            rawText = text,
            preferredKeys = CONSOLIDATION_PREFERRED_KEYS,
        )

    private fun normalizedTriple(
        subject: String,
        predicate: String,
        value: String,
    ): Triple<String, String, String> = Triple(normalize(subject), normalize(predicate), normalize(value))

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun JSONObject.optNonBlankString(name: String): String? {
        if (!has(name) || isNull(name)) return null
        val raw = opt(name)
        return if (raw is String && raw.isNotBlank()) raw else null
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SHARED_HTTP_CLIENT = OkHttpClient()
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
        private val CONSOLIDATION_PREFERRED_KEYS = setOf("merged_facts", "drop_ids", "error")
        private const val CONSOLIDATION_TEMPERATURE = 0.1
        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 60L
        private const val MAX_MERGED_FACTS = 40
        private const val MAX_FIELD_CHARS = 2_000
        private const val MAX_BUDGET_ESCALATIONS = 2
        private const val MAX_BISECTION_DEPTH = 2
        private const val MIN_BISECTABLE_GROUP_SIZE = 4
    }
}

/**
 * End-to-end memory consolidation coordinator:
 * 1. Performs zero-cost local deduplication of redundant additive facts.
 * 2. Optionally pre-clusters large fragmented subject groups using EmbeddingGemma 2's `CLUSTERING`
 *    vectors (via [clusteringEmbedder]) so only tight overlapping topic clusters reach the LLM.
 * 3. Commits reductions atomically while preserving manual overrides and refreshing [memoryTextStore].
 */
@Suppress("LongParameterList")
class MemoryConsolidationCoordinator(
    private val factStore: TemporalFactPersistence,
    private val memoryTextStore: MemoryTextPersistence,
    private val overrideStore: MemoryOverridePersistence,
    private val consolidationClient: MemoryConsolidationClient? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val clusteringEmbedder: (suspend (List<String>) -> List<List<Float>>)? = null,
    private val onTextsMutated: (scopeId: String) -> Unit = {},
) {
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    suspend fun consolidateScope(
        scopeId: String,
        fragmentThreshold: Int = MemoryFactConsolidator.DEFAULT_FRAGMENT_THRESHOLD,
        maxLlmGroups: Int = DEFAULT_MAX_LLM_GROUPS,
    ): MemoryConsolidationSummary =
        withContext(Dispatchers.IO) {
            val warnings = mutableListOf<String>()
            var localRetracted = 0
            var llmRetracted = 0
            var llmMergedCreated = 0

            // Phase 1: Zero-API local deduplication inside strict lock order (overrideStore -> factStore).
            runCatching {
                overrideStore.update { overrides ->
                    factStore.update { facts ->
                        val localPlan = MemoryFactConsolidator.planLocalDeduplication(facts, overrides, scopeId)
                        if (localPlan.retractFactIds.isEmpty()) return@update facts
                        val before = facts.count { it.conversationId == scopeId && it.isCurrent }
                        val after =
                            MemoryFactConsolidator.applyConsolidationPlan(
                                existingFacts = facts,
                                overrides = overrides,
                                conversationId = scopeId,
                                plan = localPlan,
                                appliedAtEpochMillis = clockMillis().coerceAtLeast(0L),
                            )
                        localRetracted = (before - after.count { it.conversationId == scopeId && it.isCurrent }).coerceAtLeast(0)
                        after
                    }
                    overrides
                }
            }.onFailure { warnings += "本地记忆去重跳过：${it::class.java.simpleName}" }

            // Phase 2: Snapshot fragmented candidates outside locks, optionally pre-cluster by
            // semantic topic using local CLUSTERING embeddings, and consolidate via LLM.
            val client = consolidationClient
            if (client != null && maxLlmGroups > 0) {
                val report = loadReport(scopeId, fragmentThreshold)
                val targetGroups =
                    if (clusteringEmbedder != null) {
                        report.candidates
                            .flatMap { candidate ->
                                MemoryConsolidationClusterer.splitIntoClusters(
                                    group = candidate,
                                    embedClustering = clusteringEmbedder,
                                )
                            }
                            .take(maxLlmGroups)
                    } else {
                        report.candidates.take(maxLlmGroups)
                    }
                for (group in targetGroups) {
                    val outcome =
                        try {
                            client.consolidateGroup(scopeId, group, clockMillis().coerceAtLeast(0L))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            MemoryConsolidationGroupOutcome.Failed("Consolidation request failed.")
                        }
                    when (outcome) {
                        is MemoryConsolidationGroupOutcome.Ready -> {
                            runCatching {
                                overrideStore.update { overrides ->
                                    factStore.update { facts ->
                                        val beforeActiveIds =
                                            facts
                                                .filter { it.conversationId == scopeId && it.isCurrent }
                                                .mapTo(HashSet()) { it.id }
                                        val after =
                                            MemoryFactConsolidator.applyConsolidationPlan(
                                                existingFacts = facts,
                                                overrides = overrides,
                                                conversationId = scopeId,
                                                plan = outcome.plan,
                                                appliedAtEpochMillis = clockMillis().coerceAtLeast(0L),
                                                requireAllRetractsActive = true,
                                            )
                                        val afterActiveIds =
                                            after
                                                .filter { it.conversationId == scopeId && it.isCurrent }
                                                .mapTo(HashSet()) { it.id }
                                        llmRetracted += (beforeActiveIds - afterActiveIds).size
                                        llmMergedCreated += (afterActiveIds - beforeActiveIds).size
                                        after
                                    }
                                    overrides
                                }
                            }.onFailure { warnings += "归并结果落盘失败：${it::class.java.simpleName}" }
                        }
                        MemoryConsolidationGroupOutcome.NoReductionNeeded -> Unit
                        is MemoryConsolidationGroupOutcome.Failed -> warnings += outcome.safeMessage
                    }
                }
            }

            if (localRetracted > 0 || llmRetracted > 0 || llmMergedCreated > 0) {
                val sync = TemporalFactTextSynchronizer(factStore, memoryTextStore, overrideStore).synchronize()
                when {
                    sync is TemporalFactTextSyncResult.Skipped -> warnings += sync.safeReason
                    sync is TemporalFactTextSyncResult.Synchronized && sync.changed ->
                        runCatching { onTextsMutated(scopeId) }
                }
            }

            val remaining = loadReport(scopeId, fragmentThreshold).candidates.size
            MemoryConsolidationSummary(
                localRetracted = localRetracted,
                llmRetracted = llmRetracted,
                llmMergedCreated = llmMergedCreated,
                remainingFragmentedGroups = remaining,
                warnings = warnings,
            )
        }

    private fun loadReport(
        scopeId: String,
        fragmentThreshold: Int,
    ) = runCatching {
        val facts =
            (factStore.load() as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
                .filter { it.conversationId == scopeId }
        val overrides =
            (overrideStore.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
                .filter { it.scopeId == scopeId }
        MemoryFactConsolidator.analyze(
            memories = EffectiveMemoryResolver.resolve(facts, overrides),
            fragmentThreshold = fragmentThreshold,
        )
    }.getOrDefault(MemoryFactConsolidator.analyze(emptyList(), fragmentThreshold))

    companion object {
        const val DEFAULT_MAX_LLM_GROUPS = 3

        /**
         * Opportunistic `CLUSTERING` embedder reusing the already-loaded process engine without
         * cold-starting a native runtime; fails open cleanly when no engine is loaded.
         */
        fun processClusteringEmbedder(): suspend (List<String>) -> List<List<Float>> =
            { texts ->
                @Suppress("UseCheckOrError")
                val activeEngine =
                    EmbeddingEngineProcessHolder.currentEngineOrNull()
                        ?: throw IllegalStateException("Embedding engine is not currently loaded.")
                EmbeddingGemma2RuntimeAdapter(
                    engine = activeEngine,
                    configuredBatchSize = EmbeddingGemma2RuntimeAdapter.MAX_CONFIGURED_BATCH_SIZE,
                )
                    .embedByTask(texts, EmbeddingTaskType.CLUSTERING)
                    .vectors
            }
    }
}
