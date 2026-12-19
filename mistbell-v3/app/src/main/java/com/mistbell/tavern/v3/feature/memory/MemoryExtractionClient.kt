@file:Suppress("ComplexCondition", "LongMethod", "LoopWithTooManyJumpStatements", "ReturnCount", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.EligibleConversationTurn
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Timeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val THINK_BLOCK_REGEX =
    Regex("<think>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val ORPHAN_THINK_CLOSE_REGEX =
    Regex("^.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val MARKDOWN_FENCE_REGEX =
    Regex("```[A-Za-z0-9_-]*\\s*([\\s\\S]*?)```")

/** Removes closed reasoning blocks (and orphan `</think>` prefixes) so their braces cannot break JSON extraction. */
internal fun stripThinkingBlocks(text: String): String {
    val closedRemoved = text.replace(THINK_BLOCK_REGEX, "")
    return if (closedRemoved.contains("</think>", ignoreCase = true)) {
        closedRemoved.replaceFirst(ORPHAN_THINK_CLOSE_REGEX, "")
    } else {
        closedRemoved
    }
}

private val TURN_ALIAS_PATTERN =
    Regex("^(?:turn[_\\-\\s]?|[tT][_\\-\\s]?|#)?(\\d+)$", RegexOption.IGNORE_CASE)
private val JSON_POSITION_REGEX = Regex("at (?:character )?(\\d+)")

/** Accepts the real turn ID or its 1-based short alias (`t1` / `1` / `turn_1`) and maps back to the ID. */
private fun resolveSourceTurnId(
    raw: String,
    turnIdsInOrder: List<String>,
): String? =
    if (raw in turnIdsInOrder) {
        raw
    } else {
        TURN_ALIAS_PATTERN.matchEntire(raw)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
            ?.let { turnIdsInOrder.getOrNull(it - 1) }
    }

/** Strict string read for fields that must never coerce booleans or numbers (subject/predicate/summary). */
private fun JSONObject.optStrictNonBlankString(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return (opt(name) as? String)?.takeIf { it.isNotBlank() }
}

/** String or numeric read for fact values and numeric turn aliases; rejects booleans and JSONObject.NULL. */
private fun JSONObject.optNonBlankValueString(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return when (val raw = opt(name)) {
        is String -> raw.takeIf { it.isNotBlank() }
        is Number -> raw.toString()
        else -> null
    }
}

fun interface MemoryCredentialResolver {
    fun resolve(handle: String): String?
}

/**
 * Formats a completed chat pair without allowing a very long user message to erase the
 * assistant boundary. The total is bounded while both sides retain as much text as possible.
 */
fun formatMemoryExtractionTurn(
    userText: String,
    assistantText: String,
): String {
    val userPrefix = "User: "
    val assistantPrefix = "\nAssistant: "
    val contentBudget =
        MemoryExtractionInput.MAX_TURN_TEXT_CHARS -
            userPrefix.length - assistantPrefix.length
    require(contentBudget >= 0) { "Turn text limit is too small for role boundaries." }

    var userBudget = minOf(userText.length, contentBudget / 2)
    var assistantBudget = minOf(assistantText.length, contentBudget - userBudget)
    userBudget = minOf(userText.length, contentBudget - assistantBudget)

    return userPrefix + userText.take(userBudget) +
        assistantPrefix + assistantText.take(assistantBudget)
}

/**
 * Optional continuity context passed to the extraction prompt to prevent subject drift
 * (`User` vs `我` vs character names), resolve cross-window pronouns, and enable retractions.
 */
data class MemoryExtractionContext(
    val userDisplayName: String? = null,
    val characterDisplayName: String? = null,
    /** Compact snapshot of current active facts so the model reuses subjects/predicates and can retract invalidated ones. */
    val existingFacts: List<String> = emptyList(),
    /** Read-only preceding turn immediately before this batch for pronoun/coreference continuity only. */
    val priorTurnContext: String? = null,
) {
    init {
        require(userDisplayName == null || userDisplayName.length <= MAX_NAME_CHARS) {
            "User display name exceeds the limit."
        }
        require(characterDisplayName == null || characterDisplayName.length <= MAX_NAME_CHARS) {
            "Character display name exceeds the limit."
        }
        require(existingFacts.size <= MAX_EXISTING_FACTS) {
            "Existing fact context exceeds the limit."
        }
        require(existingFacts.all { it.isNotBlank() && it.length <= MAX_FACT_LINE_CHARS }) {
            "Existing fact context contains a blank or oversized entry."
        }
        require(priorTurnContext == null || priorTurnContext.length <= MAX_PRIOR_TURN_CHARS) {
            "Prior turn context exceeds the limit."
        }
    }

    val isEmpty: Boolean
        get() =
            userDisplayName.isNullOrBlank() &&
                characterDisplayName.isNullOrBlank() &&
                existingFacts.isEmpty() &&
                priorTurnContext.isNullOrBlank()

    companion object {
        val EMPTY = MemoryExtractionContext()
        const val MAX_NAME_CHARS = 120
        const val MAX_EXISTING_FACTS = 60
        const val MAX_FACT_LINE_CHARS = 400
        const val MAX_PRIOR_TURN_CHARS = 4_000
    }
}

/** Optional model/protocol tuning for memory extraction requests. */
data class MemoryExtractionOptions(
    /**
     * Sends `response_format: {"type":"json_object"}`. If a proxy/model rejects it with
     * HTTP 400/422, the client automatically retries once without `response_format`.
     */
    val useJsonMode: Boolean = false,
    /** Higher budget gives reasoning models room to finish before emitting JSON. */
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    /** Optional world/role-specific extraction guidance appended to the system prompt. */
    val customSystemPromptAppend: String? = null,
    /**
     * Streams SSE chunks so relays/proxies see continuous keepalive bytes and never drop
     * long-running extraction calls due to idle upstream timeouts.
     */
    val useStreaming: Boolean = false,
) {
    init {
        require(maxTokens in MIN_MAX_TOKENS..MAX_ALLOWED_TOKENS) {
            "Memory extraction max_tokens must be between $MIN_MAX_TOKENS and $MAX_ALLOWED_TOKENS."
        }
        require(customSystemPromptAppend == null || customSystemPromptAppend.length <= MAX_CUSTOM_PROMPT_CHARS) {
            "Custom memory extraction instruction is too long."
        }
    }

    companion object {
        const val DEFAULT_MAX_TOKENS = 4_096
        const val MIN_MAX_TOKENS = 256
        const val MAX_ALLOWED_TOKENS = 16_384
        const val MAX_CUSTOM_PROMPT_CHARS = 1_500
    }
}

data class MemoryExtractionInput(
    val conversationId: String,
    val turns: List<EligibleConversationTurn>,
    val textByTurnId: Map<String, String>,
    /** Durable source-message times; extraction completion order must not define narrative order. */
    val turnObservedAtEpochMillis: Map<String, Long> = emptyMap(),
    /** Optional entity/fact/continuity context; empty preserves the minimal stateless prompt. */
    val context: MemoryExtractionContext = MemoryExtractionContext.EMPTY,
) {
    init {
        require(conversationId.isNotBlank()) { "Conversation ID must not be blank." }
        require(turns.isNotEmpty() && turns.size <= MAX_TURNS) { "Turn count is outside the supported range." }
        require(turns.map(EligibleConversationTurn::id).distinct().size == turns.size) {
            "Turn IDs must be unique."
        }
        require(turns.all { it.id in textByTurnId }) { "Every turn must have source text." }
        require(
            turnObservedAtEpochMillis.keys.all { id -> turns.any { it.id == id } } &&
                turnObservedAtEpochMillis.values.all { it >= 0L },
        ) {
            "Observation times must be nonnegative and belong to source turns."
        }
        require(textByTurnId.values.all { it.isNotBlank() && it.length <= MAX_TURN_TEXT_CHARS }) {
            "Turn text is blank or exceeds the size limit."
        }
    }

    companion object {
        const val MAX_TURNS = 20
        const val MAX_TURN_TEXT_CHARS = 20_000
    }
}

data class ExtractedFactDraft(
    val subject: String,
    val predicate: String,
    val value: String,
    val sourceTurnId: String,
)

/** Explicit retraction emitted when a known item, goal, promise, or fact is lost/completed/negated. */
data class RetractedFactDraft(
    val subject: String,
    val predicate: String,
    val value: String? = null,
    val sourceTurnId: String,
)

data class MemoryExtractionResult(
    val facts: List<ExtractedFactDraft>,
    val retractions: List<RetractedFactDraft> = emptyList(),
    /** Optional 1-2 sentence LLM episodic summary of this batch's narrative/emotional progression. */
    val sceneSummary: String? = null,
)

sealed interface MemoryExtractionOutcome {
    data class Success(val result: MemoryExtractionResult) : MemoryExtractionOutcome

    data class Failure(val safeMessage: String, val httpStatus: Int? = null) : MemoryExtractionOutcome
}

fun interface MemoryExtractionObserver {
    fun onFinished(outcome: MemoryExtractionOutcome)
}

/**
 * Uses only the explicitly selected MEMORY_EXTRACTION profile. This client has its own model,
 * endpoint and credential handle; it never falls back to the chat profile or includes response
 * bodies/credentials in failure messages.
 *
 * Includes provider-aware thinking control, streaming SSE keepalive support (preventing relay
 * idle timeouts), multi-vendor content/reasoning parsing, truncation escalation
 * (`4096 -> 8192 -> 16384`), and automatic turn-batch bisection on persistent truncation.
 */
@Suppress("LargeClass", "TooManyFunctions")
class MemoryExtractionClient(
    private val providers: ProviderProfileSet,
    private val credentials: MemoryCredentialResolver,
    client: OkHttpClient = SHARED_HTTP_CLIENT,
    readTimeoutMillis: Long = DEFAULT_READ_TIMEOUT_MILLIS,
    private val onDiagnostic: (String, String) -> Unit = { _, _ -> },
    private val options: MemoryExtractionOptions = MemoryExtractionOptions(),
) : MemoryFactExtractor {
    private val socketReadTimeoutMillis =
        readTimeoutMillis.also { require(it > 0L) { "Memory extraction read timeout must be positive." } }

    private val httpClient =
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(socketReadTimeoutMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(MemoryExtractionTimeouts.CALL_MILLIS, TimeUnit.MILLISECONDS)
            .build()

    @Suppress("LongMethod")
    override fun extract(
        input: MemoryExtractionInput,
        observer: MemoryExtractionObserver,
    ): Call {
        val profile =
            providers.profileFor(ProviderKind.MEMORY_EXTRACTION)
                ?: error("No enabled memory-extraction provider is explicitly selected.")
        val validation = EndpointPolicy.validateBaseUrl(profile.baseUrl)
        val baseUrl =
            validation.normalizedBaseUrl
                ?: error(validation.reason ?: "Memory provider base URL is invalid.")
        require(profile.modelId.isNotBlank()) { "Memory-extraction model ID is required." }

        val uri = URI(baseUrl)
        val host = uri.host?.trim('[', ']')?.lowercase(Locale.ROOT)
        val localHttp =
            uri.scheme.equals("http", ignoreCase = true) &&
                host != null && host in LOOPBACK_HOSTS
        val key =
            profile.credentialHandle?.takeIf(String::isNotBlank)?.let { handle ->
                credentials.resolve(handle)?.trim()?.takeIf(String::isNotEmpty)
                    ?: error("The selected memory-extraction credential is unavailable.")
            }
        if (key == null && !localHttp) {
            error("A credential is required for a remote memory-extraction provider.")
        }

        val capability = MemoryProviderCompatibility.resolveCapability(baseUrl, profile.modelId)
        val initialConfig =
            MemoryProviderCompatibility.initialAttemptConfig(
                capability = capability,
                requestedMaxTokens = options.maxTokens,
                requestedJsonMode = options.useJsonMode,
                requestedStreaming = options.useStreaming,
            )

        report(
            "memory.extraction.request.started",
            "model=${profile.modelId}; host=${host.orEmpty()}; " +
                "turns=${input.turns.size}; chars=${input.turns.sumOf { input.textByTurnId.getValue(it.id).length }}; " +
                "jsonMode=${initialConfig.useJsonMode}; stream=${initialConfig.useStreaming}; " +
                "maxTokens=${initialConfig.maxTokens}; thinking=${capability.thinkingControl.name}; " +
                "knownFacts=${input.context.existingFacts.size}; " +
                "hasPriorTurn=${!input.context.priorTurnContext.isNullOrBlank()}",
        )

        val startedAtNanos = System.nanoTime()
        val initialCall =
            httpClient.newCall(
                buildRequest(baseUrl, profile.modelId, key, buildMessages(input), capability, initialConfig),
            )
        val handle = DelegatingExtractionCall(initialCall)
        val finished = AtomicBoolean(false)

        fun finish(outcome: MemoryExtractionOutcome) {
            if (finished.compareAndSet(false, true)) observer.onFinished(outcome)
        }

        executeWithRecovery(
            input = input,
            baseUrl = baseUrl,
            modelId = profile.modelId,
            key = key,
            capability = capability,
            initialConfig = initialConfig,
            preBuiltInitialCall = initialCall,
            handle = handle,
            startedAtNanos = startedAtNanos,
            bisectionDepth = 0,
            onDone = ::finish,
        )
        return handle
    }

    private sealed interface ReadResult {
        data class Success(val result: MemoryExtractionResult) : ReadResult

        data class Truncated(
            val reason: String,
            val blankOrSpaceContent: Boolean,
        ) : ReadResult

        data class Failed(
            val safeMessage: String,
            val httpStatus: Int? = null,
        ) : ReadResult
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "NestedBlockDepth")
    private fun executeWithRecovery(
        input: MemoryExtractionInput,
        baseUrl: String,
        modelId: String,
        key: String?,
        capability: MemoryProviderCapability,
        initialConfig: MemoryRequestAttemptConfig,
        preBuiltInitialCall: Call?,
        handle: DelegatingExtractionCall,
        startedAtNanos: Long,
        bisectionDepth: Int,
        onDone: (MemoryExtractionOutcome) -> Unit,
    ) {
        val messages = buildMessages(input)
        var retriedStreamFallback = false
        var retriedCompatExtras = false
        var retriedJsonFallback = false
        var escalationSteps = 0

        fun withinRecoveryDeadline(): Boolean = ((System.nanoTime() - startedAtNanos) / NANOS_PER_MILLI) < MAX_TOTAL_RECOVERY_MILLIS

        fun dispatch(
            config: MemoryRequestAttemptConfig,
            reusedCall: Call? = null,
        ) {
            if (handle.isCanceled()) {
                onDone(MemoryExtractionOutcome.Failure("Memory extraction was cancelled."))
                return
            }
            val call =
                reusedCall
                    ?: httpClient.newCall(
                        buildRequest(baseUrl, modelId, key, messages, capability, config),
                    )
            if (reusedCall == null && !handle.replaceActiveCall(call)) {
                call.cancel()
                onDone(MemoryExtractionOutcome.Failure("Memory extraction was cancelled."))
                return
            }

            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        val timedOut = MemoryProviderCompatibility.isTimeoutException(e)
                        if (timedOut &&
                            !config.useStreaming &&
                            !retriedStreamFallback &&
                            !handle.isCanceled() &&
                            withinRecoveryDeadline()
                        ) {
                            retriedStreamFallback = true
                            report("memory.extraction.stream.fallback", "trigger=socket_timeout")
                            dispatch(config.copy(useStreaming = true))
                            return
                        }
                        onDone(requestFailure(call, e, startedAtNanos))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val statusCode = response.code
                        if (statusCode in MemoryProviderCompatibility.COMPAT_FALLBACK_STATUSES && !handle.isCanceled()) {
                            val hasExtraControls =
                                config.useThinkingControl || config.useMaxCompletionTokens || !config.sendTemperature
                            if (hasExtraControls && !retriedCompatExtras && withinRecoveryDeadline()) {
                                retriedCompatExtras = true
                                runCatching { response.close() }
                                report("memory.extraction.compat_params.fallback", "status=$statusCode")
                                dispatch(
                                    config.copy(
                                        useThinkingControl = false,
                                        useMaxCompletionTokens = false,
                                        sendTemperature = true,
                                    ),
                                )
                                return
                            }
                            if (config.useJsonMode && !retriedJsonFallback && withinRecoveryDeadline()) {
                                retriedJsonFallback = true
                                runCatching { response.close() }
                                report("memory.extraction.json_mode.fallback", "status=$statusCode")
                                dispatch(config.copy(useJsonMode = false))
                                return
                            }
                        }

                        if (statusCode in MemoryProviderCompatibility.RELAY_TIMEOUT_STATUSES &&
                            !config.useStreaming &&
                            !retriedStreamFallback &&
                            !handle.isCanceled() &&
                            withinRecoveryDeadline()
                        ) {
                            retriedStreamFallback = true
                            runCatching { response.close() }
                            report("memory.extraction.stream.fallback", "trigger=http_$statusCode")
                            dispatch(config.copy(useStreaming = true))
                            return
                        }

                        val httpFailure =
                            response.takeUnless { it.isSuccessful }?.let {
                                MemoryExtractionOutcome.Failure(
                                    safeMessage = "Memory-extraction provider returned HTTP ${it.code}.",
                                    httpStatus = it.code,
                                )
                            }
                        val readResult =
                            try {
                                response.use { opened -> readOutcome(opened, input, config.maxTokens) }
                            } catch (failure: IOException) {
                                if (httpFailure != null) {
                                    onDone(httpFailure)
                                    return
                                }
                                if (MemoryProviderCompatibility.isTimeoutException(failure) &&
                                    !config.useStreaming &&
                                    !retriedStreamFallback &&
                                    !handle.isCanceled() &&
                                    withinRecoveryDeadline()
                                ) {
                                    retriedStreamFallback = true
                                    report("memory.extraction.stream.fallback", "trigger=body_timeout")
                                    dispatch(config.copy(useStreaming = true))
                                    return
                                }
                                onDone(requestFailure(call, failure, startedAtNanos))
                                return
                            } catch (_: Exception) {
                                onDone(
                                    httpFailure
                                        ?: MemoryExtractionOutcome.Failure(
                                            "Memory-extraction response could not be processed.",
                                        ),
                                )
                                return
                            }

                        when (readResult) {
                            is ReadResult.Success -> onDone(MemoryExtractionOutcome.Success(readResult.result))
                            is ReadResult.Failed ->
                                onDone(MemoryExtractionOutcome.Failure(readResult.safeMessage, readResult.httpStatus))
                            is ReadResult.Truncated -> {
                                val nextBudget = MemoryProviderCompatibility.nextBudgetTier(config.maxTokens)
                                if (nextBudget != null &&
                                    escalationSteps < MAX_BUDGET_ESCALATIONS &&
                                    !handle.isCanceled() &&
                                    withinRecoveryDeadline()
                                ) {
                                    escalationSteps++
                                    val nextJsonMode = if (readResult.blankOrSpaceContent) false else config.useJsonMode
                                    report(
                                        "memory.extraction.truncation.escalate",
                                        "reason=${readResult.reason}; fromMaxTokens=${config.maxTokens}; " +
                                            "toMaxTokens=$nextBudget; jsonMode=$nextJsonMode; stream=true",
                                    )
                                    dispatch(
                                        config.copy(
                                            maxTokens = nextBudget,
                                            useJsonMode = nextJsonMode,
                                            useStreaming = true,
                                        ),
                                    )
                                    return
                                }

                                if (input.turns.size > 1 &&
                                    bisectionDepth < MAX_BISECTION_DEPTH &&
                                    !handle.isCanceled() &&
                                    withinRecoveryDeadline()
                                ) {
                                    report(
                                        "memory.extraction.truncation.bisect",
                                        "reason=${readResult.reason}; turns=${input.turns.size}; depth=$bisectionDepth",
                                    )
                                    bisectInputAndExtract(
                                        input = input,
                                        baseUrl = baseUrl,
                                        modelId = modelId,
                                        key = key,
                                        capability = capability,
                                        config = config.copy(useStreaming = true),
                                        handle = handle,
                                        startedAtNanos = startedAtNanos,
                                        nextDepth = bisectionDepth + 1,
                                        onDone = onDone,
                                    )
                                    return
                                }

                                report(
                                    "memory.extraction.truncation.exhausted",
                                    "reason=${readResult.reason}; maxTokens=${config.maxTokens}; turns=${input.turns.size}",
                                )
                                onDone(
                                    MemoryExtractionOutcome.Failure(
                                        "Memory-extraction response was truncated (${readResult.reason}).",
                                    ),
                                )
                            }
                        }
                    }
                },
            )
        }

        dispatch(initialConfig, reusedCall = preBuiltInitialCall)
    }

    @Suppress("LongParameterList")
    private fun bisectInputAndExtract(
        input: MemoryExtractionInput,
        baseUrl: String,
        modelId: String,
        key: String?,
        capability: MemoryProviderCapability,
        config: MemoryRequestAttemptConfig,
        handle: DelegatingExtractionCall,
        startedAtNanos: Long,
        nextDepth: Int,
        onDone: (MemoryExtractionOutcome) -> Unit,
    ) {
        val sortedTurns = input.turns.sortedBy(EligibleConversationTurn::ordinal)
        val mid = sortedTurns.size / 2
        val leftInput = sliceInput(input, sortedTurns.subList(0, mid))
        val rightInput = sliceInput(input, sortedTurns.subList(mid, sortedTurns.size))

        executeWithRecovery(
            input = leftInput,
            baseUrl = baseUrl,
            modelId = modelId,
            key = key,
            capability = capability,
            initialConfig = config,
            preBuiltInitialCall = null,
            handle = handle,
            startedAtNanos = startedAtNanos,
            bisectionDepth = nextDepth,
        ) { leftOutcome ->
            when (leftOutcome) {
                is MemoryExtractionOutcome.Failure -> onDone(leftOutcome)
                is MemoryExtractionOutcome.Success -> {
                    executeWithRecovery(
                        input = rightInput,
                        baseUrl = baseUrl,
                        modelId = modelId,
                        key = key,
                        capability = capability,
                        initialConfig = config,
                        preBuiltInitialCall = null,
                        handle = handle,
                        startedAtNanos = startedAtNanos,
                        bisectionDepth = nextDepth,
                    ) { rightOutcome ->
                        when (rightOutcome) {
                            is MemoryExtractionOutcome.Failure -> onDone(rightOutcome)
                            is MemoryExtractionOutcome.Success -> {
                                val mergedSummary =
                                    listOfNotNull(
                                        leftOutcome.result.sceneSummary,
                                        rightOutcome.result.sceneSummary,
                                    ).joinToString(" ").trim().take(MAX_SCENE_SUMMARY_CHARS).ifEmpty { null }
                                onDone(
                                    MemoryExtractionOutcome.Success(
                                        MemoryExtractionResult(
                                            facts = leftOutcome.result.facts + rightOutcome.result.facts,
                                            retractions = leftOutcome.result.retractions + rightOutcome.result.retractions,
                                            sceneSummary = mergedSummary,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun sliceInput(
        input: MemoryExtractionInput,
        turns: List<EligibleConversationTurn>,
    ): MemoryExtractionInput {
        val turnIds = turns.mapTo(HashSet(turns.size), EligibleConversationTurn::id)
        return MemoryExtractionInput(
            conversationId = input.conversationId,
            turns = turns,
            textByTurnId = input.textByTurnId.filterKeys { it in turnIds },
            turnObservedAtEpochMillis = input.turnObservedAtEpochMillis.filterKeys { it in turnIds },
            context = input.context,
        )
    }

    @Suppress("LongParameterList")
    private fun buildRequest(
        baseUrl: String,
        modelId: String,
        key: String?,
        messages: JSONArray,
        capability: MemoryProviderCapability,
        config: MemoryRequestAttemptConfig,
    ): Request {
        val bodyJson =
            MemoryProviderCompatibility.buildChatCompletionPayload(
                modelId = modelId,
                temperature = MEMORY_EXTRACTION_TEMPERATURE,
                messages = messages,
                capability = capability,
                config = config,
            )
        val requestBody = bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE)
        val builder =
            Request.Builder()
                .url(MemoryProviderCompatibility.completionsUrl(baseUrl))
                .header("Accept", if (config.useStreaming) "text/event-stream" else "application/json")
                .header("Content-Type", "application/json")
                .post(requestBody)
        if (key != null) builder.header("Authorization", "Bearer $key")
        return builder.build()
    }

    private fun buildMessages(input: MemoryExtractionInput): JSONArray {
        val turnsJson = JSONArray()
        input.turns.sortedBy(EligibleConversationTurn::ordinal).forEachIndexed { index, turn ->
            turnsJson.put(
                JSONObject()
                    .put("turn_id", turn.id)
                    .put("alias", "t${index + 1}")
                    .put("text", input.textByTurnId.getValue(turn.id)),
            )
        }
        val baseSystemPrompt =
            """
            Extract only durable, explicit facts useful for future conversations.
            Return exactly one JSON object with:
            - "facts": array of {"subject", "predicate", "value", "source_turn_id"}
            - "retractions" (optional): array of {"subject", "predicate", "value", "source_turn_id"} for previously known items/goals/promises/facts explicitly lost, consumed, completed, cancelled, or contradicted in these turns
            - "scene_summary" (optional): 1-2 concise sentences summarizing key plot/emotional progression in the conversation's language, or "" for pure small talk.
            source_turn_id must be one of the supplied turn IDs or its short alias (t1, t2, ...).
            If entity_names or known_facts are supplied, reuse those exact canonical subject names and predicates to avoid duplicate identities.
            If prior_turn_context is supplied, use it ONLY to resolve pronouns/references; never extract facts from it unless restated in turns.
            Do not infer uncertain details, invent facts, include secrets, or repeat transient small talk.
            Return {"facts":[]} when nothing qualifies.
            Write atomic facts: subject is a short entity name, predicate is a short relation,
            value is a concise object. Do not put a full sentence, question, or yes/no answer
            into predicate or value. Skip transient states and assistant suggestions.
            Use single-valued predicates for mutable state (name, location, role).
            Use multi-valued predicates for collections: has_item, owns, visited, skill, ability,
            likes, prefers, event, experienced, promised, boundary, goal, told_user, note, trait.
            Return the JSON object directly as the message content, without Markdown code
            fences, prefixes, or commentary.
            """.trimIndent()
        val systemPrompt =
            options.customSystemPromptAppend
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { "$baseSystemPrompt\nAdditional guidance:\n$it" }
                ?: baseSystemPrompt

        val userPayload =
            JSONObject()
                .put("conversation_id", input.conversationId)
                .put("turns", turnsJson)
        val ctx = input.context
        if (!ctx.isEmpty) {
            val entities = JSONObject()
            ctx.userDisplayName?.trim()?.takeIf(String::isNotEmpty)?.let { entities.put("user", it) }
            ctx.characterDisplayName?.trim()?.takeIf(String::isNotEmpty)?.let { entities.put("assistant", it) }
            if (entities.length() > 0) userPayload.put("entity_names", entities)
            if (ctx.existingFacts.isNotEmpty()) {
                userPayload.put("known_facts", JSONArray(ctx.existingFacts))
            }
            ctx.priorTurnContext?.trim()?.takeIf(String::isNotEmpty)?.let {
                userPayload.put("prior_turn_context", it)
            }
        }

        return JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPayload.toString()))
    }

    /**
     * Socket and overall call expiry are timeouts, not proof of a healthy or generating provider.
     * OkHttp's overall expiry also marks the call cancelled, so recognize it before cancellation.
     * Exception messages are never logged because they can contain request URLs.
     */
    private fun requestFailure(
        call: Call,
        error: IOException,
        startedAtNanos: Long,
    ): MemoryExtractionOutcome.Failure {
        val timedOut = MemoryProviderCompatibility.isTimeoutException(error)
        report(
            "memory.extraction.request_failed",
            "kind=${error::class.java.simpleName}; timedOut=$timedOut; " +
                "elapsedMs=${(System.nanoTime() - startedAtNanos) / NANOS_PER_MILLI}",
        )
        return MemoryExtractionOutcome.Failure(
            when {
                timedOut -> "Memory-extraction request timed out."
                call.isCanceled() -> "Memory extraction was cancelled."
                else -> "Memory-extraction request failed."
            },
        )
    }

    /** Diagnostics are best-effort: a full disk must not turn a valid response into a failure. */
    private fun report(
        event: String,
        detail: String,
    ) {
        runCatching { onDiagnostic(event, detail) }
    }

    /** Only known protocol labels are logged; arbitrary remote tokens can contain private text. */
    private fun safeProviderErrorCode(response: Response): String? =
        runCatching {
            val text = readErrorBody(response)
            val error = text?.let { JSONObject(it).optJSONObject("error") }
            val raw = error?.opt("code") as? String
            val type = error?.opt("type") as? String
            when {
                raw in SAFE_ERROR_CODES -> raw
                type in SAFE_ERROR_CODES -> type
                error != null -> "unrecognized"
                else -> null
            }
        }.getOrNull()

    /** Diagnostic reads have both a byte cap and a fixed total deadline (not per-read timeouts). */
    private fun readErrorBody(response: Response): String? {
        val body = response.body
        if (body == null || body.contentLength() > MAX_ERROR_BODY_BYTES) return null
        val source = body.source()
        val timeout = source.timeout()
        val hadDeadline = timeout.hasDeadline()
        val oldDeadline = if (hadDeadline) timeout.deadlineNanoTime() else 0L
        val diagnosticDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ERROR_BODY_TIMEOUT_MILLIS)
        timeout.deadlineNanoTime(if (hadDeadline) minOf(oldDeadline, diagnosticDeadline) else diagnosticDeadline)
        return try {
            val buffer = okio.Buffer()
            while (buffer.size <= MAX_ERROR_BODY_BYTES) {
                if (System.nanoTime() - diagnosticDeadline >= 0L) throw InterruptedIOException("timeout")
                timeout.throwIfReached()
                val remaining = MAX_ERROR_BODY_BYTES + 1 - buffer.size
                if (source.read(buffer, minOf(RESPONSE_READ_CHUNK_BYTES, remaining)) == -1L) break
            }
            if (buffer.size > MAX_ERROR_BODY_BYTES) null else buffer.readUtf8().takeIf(String::isNotBlank)
        } finally {
            if (hadDeadline) timeout.deadlineNanoTime(oldDeadline) else timeout.clearDeadline()
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount", "TooGenericExceptionCaught")
    private fun readOutcome(
        response: Response,
        input: MemoryExtractionInput,
        requestedMaxTokens: Int,
    ): ReadResult {
        if (!response.isSuccessful) {
            val code = safeProviderErrorCode(response)
            report("memory.extraction.http_error", "status=${response.code}; code=${code ?: "none"}")
            return ReadResult.Failed(
                safeMessage = "Memory-extraction provider returned HTTP ${response.code}.",
                httpStatus = response.code,
            )
        }
        val parsedEnvelope = MemoryProviderCompatibility.readCompletionResponse(response)
        if (parsedEnvelope == null) {
            report("memory.extraction.response_invalid", "reason=empty_or_oversized")
            return ReadResult.Failed("Memory-extraction response is empty or too large.")
        }
        val shape = parsedEnvelope.shapeSummary()
        report("memory.extraction.response_shape", shape)
        if (parsedEnvelope.streamError) {
            report("memory.extraction.response_invalid", "reason=provider_stream_error; $shape")
            return ReadResult.Failed("Memory-extraction provider returned an error.")
        }

        val preParseTruncation =
            MemoryProviderCompatibility.detectTruncationReason(
                parsed = parsedEnvelope,
                requestedMaxTokens = requestedMaxTokens,
                parseFailed = false,
            )
        val turnIdsInOrder = input.turns.sortedBy(EligibleConversationTurn::ordinal).map(EligibleConversationTurn::id)

        // When finish_reason == "stop" (no length truncation) and visible content is blank,
        // some pure reasoning models emit the final JSON inside reasoning_content. Try parsing it
        // cleanly before classifying blank content as truncation.
        if (preParseTruncation == "cot_exhausted_empty_content" &&
            !parsedEnvelope.finishReason.equals("length", ignoreCase = true) &&
            parsedEnvelope.reasoning.isNotBlank()
        ) {
            val fromReasoning =
                runCatching {
                    parseFactsWithFallback(
                        rawContent = parsedEnvelope.reasoning,
                        turnIdsInOrder = turnIdsInOrder,
                        allowBareSingleFactObject = false,
                    )
                }.getOrNull()
            if (fromReasoning != null) {
                report(
                    "memory.extraction.response_parsed",
                    "facts=${fromReasoning.facts.size}; retractions=${fromReasoning.retractions.size}; " +
                        "hasSummary=${fromReasoning.sceneSummary != null}; source=reasoning; " +
                        "contentChars=${parsedEnvelope.reasoning.length}",
                )
                return ReadResult.Success(fromReasoning)
            }
        }

        if (preParseTruncation != null) {
            report("memory.extraction.response_truncated", "reason=$preParseTruncation; $shape")
            return ReadResult.Truncated(
                reason = preParseTruncation,
                blankOrSpaceContent = parsedEnvelope.content.isBlank(),
            )
        }

        return try {
            val parsed = parseFactsWithFallback(parsedEnvelope.content, turnIdsInOrder)
            report(
                "memory.extraction.response_parsed",
                "facts=${parsed.facts.size}; retractions=${parsed.retractions.size}; " +
                    "hasSummary=${parsed.sceneSummary != null}; contentChars=${parsedEnvelope.content.length}",
            )
            ReadResult.Success(parsed)
        } catch (error: Exception) {
            val postParseTruncation =
                MemoryProviderCompatibility.detectTruncationReason(
                    parsed = parsedEnvelope,
                    requestedMaxTokens = requestedMaxTokens,
                    parseFailed = true,
                )
            if (postParseTruncation != null) {
                report("memory.extraction.response_truncated", "reason=$postParseTruncation; $shape")
                return ReadResult.Truncated(
                    reason = postParseTruncation,
                    blankOrSpaceContent = parsedEnvelope.content.isBlank(),
                )
            }
            // Only log exception class, safe classification tag and position; never log raw content.
            val position = JSON_POSITION_REGEX.find(error.message.orEmpty())?.groupValues?.get(1)
            val detailCode = safeParseFailureCode(error)
            report(
                "memory.extraction.response_invalid",
                "reason=${error::class.java.simpleName}; detail=$detailCode; pos=${position ?: "none"}; " +
                    "contentChars=${parsedEnvelope.content.length}; $shape",
            )
            ReadResult.Failed("Memory-extraction response failed validation.")
        }
    }

    private fun safeParseFailureCode(error: Exception): String =
        when (error) {
            is FactValidationException -> error.code
            is JSONException -> "json_syntax"
            else -> "validation"
        }

    /**
     * Tries strict JSON parsing before any text repair so valid Chinese curly quotes (“...”) inside
     * string values are never corrupted into unescaped ASCII double quotes.
     */
    @Suppress("ReturnCount")
    private fun parseFactsWithFallback(
        rawContent: String,
        turnIdsInOrder: List<String>,
        allowBareSingleFactObject: Boolean = true,
    ): MemoryExtractionResult {
        require(rawContent.length <= MAX_RESPONSE_BYTES) { "Memory response is too large." }
        val cleaned = stripThinkingBlocks(rawContent).trim().removePrefix("\uFEFF")
        val candidates = collectJsonCandidates(cleaned)
        if (candidates.isEmpty()) {
            throw FactValidationException("no_json_structure")
        }

        val bareModes = if (allowBareSingleFactObject) listOf(false, true) else listOf(false)
        var lastError: Exception? = null

        fun tryParseAll(transform: (String) -> String?): MemoryExtractionResult? {
            for (allowBare in bareModes) {
                for (candidate in candidates) {
                    val prepared = transform(candidate) ?: continue
                    try {
                        return parseFactsFromJson(prepared, turnIdsInOrder, allowBare)
                    } catch (error: Exception) {
                        lastError = error
                    }
                }
            }
            return null
        }

        // Pass 1: strict JSON (preserves curly quotes and commas inside string values)
        tryParseAll { it }?.let { return it }
        // Pass 2: strip trailing commas outside string literals only
        tryParseAll { candidate ->
            stripTrailingCommasOutsideStrings(candidate).takeIf { it != candidate }
        }?.let { return it }
        // Pass 3: last-resort curly-quote normalization for models that emit curly JSON delimiters
        tryParseAll { candidate ->
            val repaired =
                stripTrailingCommasOutsideStrings(
                    candidate
                        .replace('\u201C', '"').replace('\u201D', '"')
                        .replace('\u2018', '\'').replace('\u2019', '\''),
                )
            repaired.takeIf { it != candidate }
        }?.let { return it }

        throw lastError ?: FactValidationException("json_parse_failed")
    }

    private fun collectJsonCandidates(cleaned: String): List<String> {
        val candidates = LinkedHashSet<String>()
        if (isSingleBalancedJson(cleaned)) {
            candidates += cleaned
        }
        MARKDOWN_FENCE_REGEX.findAll(cleaned).toList().asReversed().forEach { match ->
            val inside = match.groupValues[1].trim()
            if (inside.isNotEmpty()) {
                if (isSingleBalancedJson(inside)) candidates += inside
                extractBalancedJsonSlices(inside).asReversed().forEach(candidates::add)
            }
        }
        if (cleaned.startsWith("```")) {
            val stripped = cleaned.replaceFirst(Regex("^```[A-Za-z0-9_-]*\\s*"), "").trim()
            if (stripped.isNotEmpty()) {
                if (isSingleBalancedJson(stripped)) candidates += stripped
                extractBalancedJsonSlices(stripped).asReversed().forEach(candidates::add)
            }
        }
        extractBalancedJsonSlices(cleaned).asReversed().forEach(candidates::add)
        return candidates.toList()
    }

    private fun isSingleBalancedJson(text: String): Boolean =
        text.isNotEmpty() &&
            (text[0] == '{' || text[0] == '[') &&
            findBalancedEnd(text, 0) == text.lastIndex

    /** Scans balanced top-level `{...}` / `[...]` slices while ignoring brackets inside JSON strings. */
    private fun extractBalancedJsonSlices(text: String): List<String> {
        val slices = mutableListOf<String>()

        @Suppress("LoopWithTooManyJumpStatements")
        var index = 0
        while (index < text.length && slices.size < MAX_JSON_CANDIDATES) {
            val ch = text[index]
            if (ch != '{' && ch != '[') {
                index++
                continue
            }
            val end = findBalancedEnd(text, index)
            if (end > index) {
                slices += text.substring(index, end + 1)
                index = end + 1
            } else {
                val close = if (ch == '{') '}' else ']'
                val lastClose = text.lastIndexOf(close)
                if (lastClose > index) {
                    slices += text.substring(index, lastClose + 1)
                }
                break
            }
        }
        return slices
    }

    @Suppress("NestedBlockDepth")
    private fun findBalancedEnd(
        text: String,
        start: Int,
    ): Int {
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val ch = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return index
                    }
                }
            }
        }
        return -1
    }

    /** Removes trailing commas before `}` or `]` outside quoted string literals. */
    @Suppress("CyclomaticComplexMethod")
    private fun stripTrailingCommasOutsideStrings(json: String): String {
        val out = StringBuilder(json.length)
        var inString = false
        var escaped = false

        @Suppress("LoopWithTooManyJumpStatements")
        var index = 0
        while (index < json.length) {
            val ch = json[index]
            if (inString) {
                out.append(ch)
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                index++
                continue
            }
            if (ch == '"') {
                inString = true
                out.append(ch)
                index++
                continue
            }
            if (ch == ',') {
                var lookahead = index + 1
                while (lookahead < json.length && json[lookahead].isWhitespace()) lookahead++
                if (lookahead < json.length && (json[lookahead] == '}' || json[lookahead] == ']')) {
                    index++
                    continue
                }
            }
            out.append(ch)
            index++
        }
        return out.toString()
    }

    @Suppress("ReturnCount")
    private fun parseFactsFromJson(
        content: String,
        turnIdsInOrder: List<String>,
        allowBareSingleFactObject: Boolean = true,
    ): MemoryExtractionResult {
        require(content.length <= MAX_RESPONSE_BYTES) { "Memory response is too large." }
        val trimmed = content.trim()
        if (trimmed.startsWith('[')) {
            val facts = parseFactArray(JSONArray(trimmed), turnIdsInOrder)
            return MemoryExtractionResult(facts)
        }

        val root = JSONObject(trimmed)
        if (root.has("error") && !root.isNull("error")) {
            throw FactValidationException("provider_error_object")
        }
        val retractions = parseRetractions(root, turnIdsInOrder)
        val sceneSummary = extractSceneSummary(root)
        val factsJson = extractFactsArray(root, allowBareSingleFactObject)
        if (factsJson == null) {
            return if (isExplicitEmptyFactsObject(root) || retractions.isNotEmpty() || sceneSummary != null) {
                MemoryExtractionResult(emptyList(), retractions, sceneSummary)
            } else {
                throw FactValidationException("missing_facts_array")
            }
        }
        val facts = parseFactArray(factsJson, turnIdsInOrder)
        return MemoryExtractionResult(facts, retractions, sceneSummary)
    }

    private fun parseFactArray(
        factsJson: JSONArray,
        turnIdsInOrder: List<String>,
    ): List<ExtractedFactDraft> {
        require(factsJson.length() <= MAX_FACTS) { "Too many extracted facts." }
        val facts =
            (0 until factsJson.length()).mapNotNull { index ->
                val fact = factsJson.optJSONObject(index) ?: return@mapNotNull null
                val subject = fact.optStrictNonBlankString("subject")?.trim().orEmpty()
                val predicate = fact.optStrictNonBlankString("predicate")?.trim().orEmpty()
                val value = fact.optNonBlankValueString("value")?.trim().orEmpty()
                val rawTurnId = fact.optNonBlankValueString("source_turn_id")?.trim().orEmpty()
                val sourceTurnId = resolveSourceTurnId(rawTurnId, turnIdsInOrder)
                // A single hallucinated source turn must not discard every valid fact in the batch.
                if (subject.isBlank() || subject.length > MAX_FIELD_CHARS) return@mapNotNull null
                if (predicate.isBlank() || predicate.length > MAX_FIELD_CHARS) return@mapNotNull null
                if (value.isBlank() || value.length > MAX_FIELD_CHARS) return@mapNotNull null
                if (sourceTurnId == null) return@mapNotNull null
                ExtractedFactDraft(subject, predicate, value, sourceTurnId)
            }
        if (facts.isEmpty() && factsJson.length() > 0) {
            throw FactValidationException("no_valid_facts")
        }
        return facts
    }

    private fun parseRetractions(
        root: JSONObject,
        turnIdsInOrder: List<String>,
    ): List<RetractedFactDraft> {
        val array =
            RETRACTION_ARRAY_KEYS.firstNotNullOfOrNull { key -> root.optJSONArray(key) }
                ?: return emptyList()
        val limit = minOf(array.length(), MAX_RETRACTIONS)
        return (0 until limit).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val subject = item.optStrictNonBlankString("subject")?.trim().orEmpty()
            val predicate = item.optStrictNonBlankString("predicate")?.trim().orEmpty()
            val value = item.optNonBlankValueString("value")?.trim()?.takeIf { it.length <= MAX_FIELD_CHARS }
            val rawTurnId = item.optNonBlankValueString("source_turn_id")?.trim().orEmpty()
            val sourceTurnId = resolveSourceTurnId(rawTurnId, turnIdsInOrder)
            if (subject.isBlank() || subject.length > MAX_FIELD_CHARS) return@mapNotNull null
            if (predicate.isBlank() || predicate.length > MAX_FIELD_CHARS) return@mapNotNull null
            if (sourceTurnId == null) return@mapNotNull null
            RetractedFactDraft(subject, predicate, value, sourceTurnId)
        }
    }

    @Suppress("ReturnCount")
    private fun extractSceneSummary(root: JSONObject): String? {
        val raw =
            root.optStrictNonBlankString("scene_summary")
                ?: root.optStrictNonBlankString("summary")
                ?: return null
        val singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim()
        if (singleLine.isEmpty()) return null
        return if (singleLine.length <= MAX_SCENE_SUMMARY_CHARS) {
            singleLine
        } else {
            val end =
                if (Character.isHighSurrogate(singleLine[MAX_SCENE_SUMMARY_CHARS - 1]) &&
                    Character.isLowSurrogate(singleLine[MAX_SCENE_SUMMARY_CHARS])
                ) {
                    MAX_SCENE_SUMMARY_CHARS - 1
                } else {
                    MAX_SCENE_SUMMARY_CHARS
                }
            singleLine.substring(0, end).trim()
        }
    }

    @Suppress("ReturnCount")
    private fun extractFactsArray(
        root: JSONObject,
        allowBareSingleFactObject: Boolean = true,
    ): JSONArray? {
        root.optJSONArray("facts")?.let { return it }
        for (alias in ALTERNATIVE_ARRAY_KEYS) {
            root.optJSONArray(alias)?.let { return it }
        }
        for (wrapper in WRAPPER_OBJECT_KEYS) {
            val nested = root.optJSONObject(wrapper) ?: continue
            nested.optJSONArray("facts")?.let { return it }
            for (alias in ALTERNATIVE_ARRAY_KEYS) {
                nested.optJSONArray(alias)?.let { return it }
            }
        }
        if (allowBareSingleFactObject && root.has("subject") && root.has("predicate") && root.has("value")) {
            return JSONArray().put(root)
        }
        return null
    }

    private fun isExplicitEmptyFactsObject(root: JSONObject): Boolean = root.length() == 0 || (root.has("facts") && root.isNull("facts"))

    private class FactValidationException(val code: String) : JSONException(code)

    /** Ensures cancellation from callers propagates cleanly across fallback and bisection swaps. */
    private class DelegatingExtractionCall(initial: Call) : Call {
        private val active = AtomicReference(initial)
        private val cancelled = AtomicBoolean(false)

        fun replaceActiveCall(next: Call): Boolean {
            if (cancelled.get()) return false
            active.set(next)
            return if (cancelled.get()) {
                next.cancel()
                false
            } else {
                true
            }
        }

        override fun request(): Request = active.get().request()

        override fun execute(): Response = active.get().execute()

        override fun enqueue(responseCallback: Callback) = active.get().enqueue(responseCallback)

        override fun cancel() {
            cancelled.set(true)
            active.get().cancel()
        }

        override fun isExecuted(): Boolean = active.get().isExecuted()

        override fun isCanceled(): Boolean = cancelled.get() || active.get().isCanceled()

        override fun timeout(): Timeout = active.get().timeout()

        override fun clone(): Call = active.get().clone()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SHARED_HTTP_CLIENT = OkHttpClient()
        private const val MEMORY_EXTRACTION_TEMPERATURE = 0.1
        private const val MAX_JSON_CANDIDATES = 8
        private const val MAX_BUDGET_ESCALATIONS = 2
        private const val MAX_BISECTION_DEPTH = 3
        private const val MAX_TOTAL_RECOVERY_MILLIS = 150_000L
        private val ALTERNATIVE_ARRAY_KEYS = listOf("memories", "items")
        private val RETRACTION_ARRAY_KEYS = listOf("retractions", "invalidations", "remove")
        private val WRAPPER_OBJECT_KEYS = listOf("data", "result")
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
        private const val RESPONSE_READ_CHUNK_BYTES = 8_192L
        private const val MAX_RESPONSE_BYTES = 256 * 1024L
        private const val MAX_FACTS = 100
        private const val MAX_RETRACTIONS = 100
        private const val MAX_FIELD_CHARS = 2_000
        private const val MAX_SCENE_SUMMARY_CHARS = 300
        private const val MAX_ERROR_BODY_BYTES = 8_192L
        private const val ERROR_BODY_TIMEOUT_MILLIS = 1_000L
        private val SAFE_ERROR_CODES =
            setOf(
                "context_length_exceeded", "invalid_request_error", "authentication_error",
                "invalid_api_key", "permission_error", "permission_denied", "not_found_error",
                "model_not_found", "rate_limit_exceeded", "rate_limit_error", "insufficient_quota",
                "server_error", "api_error", "overloaded_error", "content_filter", "content_policy_violation",
            )
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val CONNECT_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 60L

        /**
         * Non-streamed completions return nothing until generation finishes. OkHttp's default
         * 10-second read timeout could abort slow responses; it does not bound the entire call.
         */
        internal const val DEFAULT_READ_TIMEOUT_MILLIS = 120_000L
    }
}
