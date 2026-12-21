@file:Suppress("ComplexCondition", "CyclomaticComplexMethod", "LongMethod", "MagicNumber", "ReturnCount", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.memory

import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.util.Locale

internal enum class ThinkingControlMode {
    NONE,
    DEEPSEEK_THINKING_DISABLED,
    ENABLE_THINKING_FALSE,
    REASONING_EFFORT_NONE,
    REASONING_EFFORT_LOW,
    OPENROUTER_REASONING_DISABLED,
    OPENROUTER_REASONING_LOW,
}

internal data class MemoryProviderCapability(
    val thinkingControl: ThinkingControlMode = ThinkingControlMode.NONE,
    val useMaxCompletionTokens: Boolean = false,
    val sendTemperature: Boolean = true,
    val supportsJsonObjectMode: Boolean = true,
    val forceStream: Boolean = false,
    val recommendedMinMaxTokens: Int = 0,
)

internal data class MemoryRequestAttemptConfig(
    val maxTokens: Int,
    val useJsonMode: Boolean,
    val useStreaming: Boolean,
    val useThinkingControl: Boolean,
    val useMaxCompletionTokens: Boolean,
    val sendTemperature: Boolean,
)

internal data class ExtractedContentParts(
    val text: String,
    val thinking: String,
)

internal data class ParsedCompletionResponse(
    val content: String,
    val reasoning: String,
    val finishReason: String?,
    val completionTokens: Int?,
    val reasoningTokens: Int?,
    val isSse: Boolean,
    val streamError: Boolean,
    val topLevelKeys: String,
    val rawCharLength: Int,
) {
    fun shapeSummary(): String =
        buildString {
            append("sse=").append(isSse)
            if (!isSse) append("; keys=").append(topLevelKeys.ifEmpty { "unparsable" })
            append("; chars=").append(rawCharLength)
            append("; finish=").append(finishReason ?: "none")
            append("; reasoning=").append(reasoning.isNotBlank() || (reasoningTokens ?: 0) > 0)
            if (completionTokens != null) append("; completionTokens=").append(completionTokens)
            if (reasoningTokens != null) append("; reasoningTokens=").append(reasoningTokens)
            if (streamError) append("; streamError=true")
        }
}

/**
 * Shared provider-compatibility layer for memory extraction and consolidation clients:
 * - Selects safe thinking-disable / minimal-effort parameters per vendor and model.
 * - Parses both streaming WHATWG SSE responses (skipping `: keepalive` comments and intercepting
 *   mid-stream errors without raw-wire 256 KiB truncation) and plain JSON responses.
 * - Handles polymorphic `content` arrays (e.g. Mistral thinking + text blocks) and multi-vendor
 *   reasoning field names (`reasoning_content`, `reasoning`, `thinking`).
 * - Detects budget truncation across `finish_reason == "length"`, blank/all-spaces content
 *   (DeepSeek `json_object` fallback), pseudo-`"stop"` saturation (`completion_tokens >= max_tokens`),
 *   and CoT budget exhaustion (`completion_tokens - reasoning_tokens <= 4`).
 */
@Suppress("LargeClass")
internal object MemoryProviderCompatibility {
    private val OPENAI_O_SERIES_REGEX = Regex("(^|[/:_-])o[134]($|[-_])")
    private val OPENAI_GPT_REASONING_REGEX = Regex("(^|[/:_-])gpt-[56]($|[-_.])")
    private val BUDGET_LADDER = intArrayOf(4_096, 8_192, 16_384)

    const val MAX_SSE_LINE_CHARS = 512 * 1024
    const val MAX_SSE_WIRE_BYTES = 8L * 1024L * 1024L
    const val MAX_JSON_RESPONSE_BYTES = 1024 * 1024L
    const val MAX_CONTENT_CHARS = 256 * 1024
    const val MAX_REASONING_CHARS = 512 * 1024
    private const val READ_CHUNK_BYTES = 8_192L
    private const val SHAPE_KEY_LIMIT = 8
    private const val MIN_VISIBLE_TOKENS_AFTER_COT = 4
    private const val PEEK_PREFIX_BYTES = 64L

    val RELAY_TIMEOUT_STATUSES = setOf(504, 524)
    val COMPAT_FALLBACK_STATUSES = setOf(400, 422)

    fun completionsUrl(baseUrl: String): String {
        val trimmed = baseUrl.trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun resolveCapability(
        baseUrl: String,
        modelId: String,
    ): MemoryProviderCapability {
        val url = baseUrl.lowercase(Locale.ROOT)
        val model = modelId.lowercase(Locale.ROOT)

        val isOpenRouter = url.contains("openrouter.ai")
        val isOpenAiOfficial = url.contains("api.openai.com")
        val isDeepSeekHost = url.contains("deepseek.com")
        val isDashScope = url.contains("dashscope") || url.contains("aliyuncs")
        val isArk = url.contains("volces") || url.contains("volcengine") || url.contains("ark.cn-") || url.contains("byteplus")
        val isBigModel = url.contains("bigmodel.cn")
        val isSiliconFlow = url.contains("siliconflow")
        val isGeminiHost = url.contains("generativelanguage.googleapis.com")
        val isMistralHost = url.contains("mistral.ai")
        val isAnthropicHost = url.contains("anthropic.com")

        val isOSeries = OPENAI_O_SERIES_REGEX.containsMatchIn(model)
        val isGpt5Plus = OPENAI_GPT_REASONING_REGEX.containsMatchIn(model)
        val isGptProOrAstra = isGpt5Plus && (model.contains("pro") || model.contains("astra"))
        val isDeepSeekPureReasoner =
            model.contains("deepseek-r1") ||
                (model.contains("deepseek-reasoner") && !model.contains("v3.2") && !model.contains("v4"))
        val isDeepSeekModel = model.contains("deepseek")
        val isGeminiModel = model.contains("gemini-2.5") || model.contains("gemini-3") || model.contains("gemini-4")
        val isGeminiPro = isGeminiModel && (model.contains("pro") || model.contains("ultra"))
        val isQwen3Model = model.contains("qwen3") || model.contains("qwen-3")
        val isQwqModel = model.contains("qwq") || model.contains("qvq")
        val isGlmHybridModel =
            model.contains("glm-4.5") || model.contains("glm-4.6") ||
                model.contains("glm-5") || model.contains("glm-z1")
        val isGlmMandatoryThinking = model.contains("glm-z1") || model.contains("glm-5-3") || model.contains("glm-5.3")
        val isMistralReasoning =
            model.contains("mistral-large-4") || model.contains("mistral-small-2603") || model.contains("magistral")
        val isClaudeModel = model.contains("claude-")

        if (isOpenRouter) {
            val mandatoryThinking =
                isOSeries || isGptProOrAstra || isDeepSeekPureReasoner ||
                    isGeminiPro || isQwqModel || isGlmMandatoryThinking || isMistralReasoning
            val hybridThinking =
                isDeepSeekModel || isGeminiModel || isQwen3Model || isGlmHybridModel || isGpt5Plus || isClaudeModel
            return when {
                mandatoryThinking ->
                    MemoryProviderCapability(
                        thinkingControl = ThinkingControlMode.OPENROUTER_REASONING_LOW,
                        sendTemperature = !isOSeries && !isGpt5Plus,
                        recommendedMinMaxTokens = 8_192,
                    )
                hybridThinking ->
                    MemoryProviderCapability(
                        thinkingControl = ThinkingControlMode.OPENROUTER_REASONING_DISABLED,
                        sendTemperature = !isOSeries && !isGpt5Plus,
                        recommendedMinMaxTokens = 8_192,
                    )
                else -> MemoryProviderCapability()
            }
        }

        if (isDashScope) {
            val mandatoryStream =
                isQwqModel || model.contains("qwen3.5-122b") || model.contains("qwen3.5-27b")
            return MemoryProviderCapability(
                thinkingControl =
                    if (isQwqModel || isDeepSeekPureReasoner) {
                        ThinkingControlMode.NONE
                    } else {
                        ThinkingControlMode.ENABLE_THINKING_FALSE
                    },
                forceStream = mandatoryStream,
                recommendedMinMaxTokens = if (isQwqModel || isDeepSeekPureReasoner) 8_192 else 4_096,
            )
        }

        if (isArk) {
            return MemoryProviderCapability(
                thinkingControl = if (isDeepSeekPureReasoner) ThinkingControlMode.NONE else ThinkingControlMode.DEEPSEEK_THINKING_DISABLED,
                recommendedMinMaxTokens = if (isDeepSeekPureReasoner) 8_192 else 4_096,
            )
        }

        if (isSiliconFlow) {
            return MemoryProviderCapability(
                thinkingControl =
                    if (isDeepSeekPureReasoner || isQwqModel) {
                        ThinkingControlMode.NONE
                    } else {
                        ThinkingControlMode.ENABLE_THINKING_FALSE
                    },
                recommendedMinMaxTokens = if (isDeepSeekPureReasoner || isQwqModel) 8_192 else 4_096,
            )
        }

        if (isDeepSeekHost || isDeepSeekModel) {
            return if (isDeepSeekPureReasoner) {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.NONE,
                    sendTemperature = false,
                    recommendedMinMaxTokens = 8_192,
                )
            } else {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.DEEPSEEK_THINKING_DISABLED,
                    recommendedMinMaxTokens = 4_096,
                )
            }
        }

        if (isGeminiHost || isGeminiModel) {
            return if (isGeminiPro) {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.REASONING_EFFORT_LOW,
                    recommendedMinMaxTokens = 8_192,
                )
            } else {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.REASONING_EFFORT_NONE,
                    recommendedMinMaxTokens = 8_192,
                )
            }
        }

        if (isBigModel || isGlmHybridModel) {
            return if (isGlmMandatoryThinking) {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.REASONING_EFFORT_LOW,
                    recommendedMinMaxTokens = 8_192,
                )
            } else {
                MemoryProviderCapability(
                    thinkingControl = ThinkingControlMode.DEEPSEEK_THINKING_DISABLED,
                    recommendedMinMaxTokens = 4_096,
                )
            }
        }

        if (isMistralHost || isMistralReasoning) {
            return MemoryProviderCapability(
                thinkingControl = if (isMistralReasoning) ThinkingControlMode.REASONING_EFFORT_LOW else ThinkingControlMode.NONE,
                recommendedMinMaxTokens = if (isMistralReasoning) 8_192 else 0,
            )
        }

        if (isAnthropicHost) {
            return MemoryProviderCapability(
                thinkingControl = ThinkingControlMode.NONE,
                supportsJsonObjectMode = false,
                recommendedMinMaxTokens = 8_192,
            )
        }

        if (isOSeries || isGpt5Plus) {
            val mandatoryReasoning = isOSeries || isGptProOrAstra
            return MemoryProviderCapability(
                thinkingControl =
                    if (mandatoryReasoning) {
                        ThinkingControlMode.REASONING_EFFORT_LOW
                    } else {
                        ThinkingControlMode.REASONING_EFFORT_NONE
                    },
                useMaxCompletionTokens = isOpenAiOfficial || isOSeries || isGpt5Plus,
                sendTemperature = false,
                recommendedMinMaxTokens = if (mandatoryReasoning) 16_384 else 8_192,
            )
        }

        if (isQwqModel) {
            return MemoryProviderCapability(
                thinkingControl = ThinkingControlMode.NONE,
                recommendedMinMaxTokens = 8_192,
            )
        }

        if (isQwen3Model) {
            return MemoryProviderCapability(
                thinkingControl = ThinkingControlMode.ENABLE_THINKING_FALSE,
                recommendedMinMaxTokens = 8_192,
            )
        }

        return MemoryProviderCapability()
    }

    fun initialAttemptConfig(
        capability: MemoryProviderCapability,
        requestedMaxTokens: Int,
        requestedJsonMode: Boolean,
        requestedStreaming: Boolean,
    ): MemoryRequestAttemptConfig {
        val effectiveMaxTokens =
            maxOf(requestedMaxTokens, capability.recommendedMinMaxTokens)
                .coerceIn(MemoryExtractionOptions.MIN_MAX_TOKENS, MemoryExtractionOptions.MAX_ALLOWED_TOKENS)
        return MemoryRequestAttemptConfig(
            maxTokens = effectiveMaxTokens,
            useJsonMode = requestedJsonMode && capability.supportsJsonObjectMode,
            useStreaming = requestedStreaming || capability.forceStream,
            useThinkingControl = capability.thinkingControl != ThinkingControlMode.NONE,
            useMaxCompletionTokens = capability.useMaxCompletionTokens,
            sendTemperature = capability.sendTemperature,
        )
    }

    fun nextBudgetTier(
        currentMaxTokens: Int,
        maxAllowedTokens: Int = MemoryExtractionOptions.MAX_ALLOWED_TOKENS,
    ): Int? {
        for (tier in BUDGET_LADDER) {
            if (tier > currentMaxTokens && tier <= maxAllowedTokens) return tier
        }
        return if (currentMaxTokens < maxAllowedTokens) maxAllowedTokens else null
    }

    fun buildChatCompletionPayload(
        modelId: String,
        temperature: Double,
        messages: JSONArray,
        capability: MemoryProviderCapability,
        config: MemoryRequestAttemptConfig,
    ): JSONObject {
        val body =
            JSONObject()
                .put("model", modelId)
                .put("stream", config.useStreaming)
                .put("messages", messages)
        if (config.sendTemperature) {
            body.put("temperature", temperature)
        }
        if (config.useMaxCompletionTokens) {
            body.put("max_completion_tokens", config.maxTokens)
        } else {
            body.put("max_tokens", config.maxTokens)
        }
        if (config.useJsonMode) {
            body.put("response_format", JSONObject().put("type", "json_object"))
        }
        if (config.useThinkingControl) {
            when (capability.thinkingControl) {
                ThinkingControlMode.NONE -> Unit
                ThinkingControlMode.DEEPSEEK_THINKING_DISABLED ->
                    body.put("thinking", JSONObject().put("type", "disabled"))
                ThinkingControlMode.ENABLE_THINKING_FALSE ->
                    body.put("enable_thinking", false)
                ThinkingControlMode.REASONING_EFFORT_NONE ->
                    body.put("reasoning_effort", "none")
                ThinkingControlMode.REASONING_EFFORT_LOW ->
                    body.put("reasoning_effort", "low")
                ThinkingControlMode.OPENROUTER_REASONING_DISABLED ->
                    body.put("reasoning", JSONObject().put("enabled", false))
                ThinkingControlMode.OPENROUTER_REASONING_LOW ->
                    body.put("reasoning", JSONObject().put("effort", "low"))
            }
        }
        return body
    }

    /**
     * Detects truncation/budget exhaustion across all known vendor quirks:
     * 1. Explicit `finish_reason == "length"` / `"max_tokens"`.
     * 2. Blank or all-whitespace `content` (e.g. CoT exhaustion or DeepSeek `json_object` space fill).
     * 3. Pseudo-`"stop"` saturation where `completion_tokens >= requestedMaxTokens`.
     * 4. CoT exhaustion where `completion_tokens - reasoning_tokens <= 4`.
     */
    @Suppress("ReturnCount")
    fun detectTruncationReason(
        parsed: ParsedCompletionResponse,
        requestedMaxTokens: Int,
        parseFailed: Boolean = false,
    ): String? {
        val finish = parsed.finishReason?.lowercase(Locale.ROOT)
        if (finish == "length" || finish == "max_tokens") {
            return "finish_length"
        }
        if (parsed.content.isBlank()) {
            val hadReasoning = parsed.reasoning.isNotBlank() || (parsed.reasoningTokens ?: 0) > 0
            return if (hadReasoning) "cot_exhausted_empty_content" else "blank_or_whitespace_content"
        }
        val completionTokens = parsed.completionTokens
        val reasoningTokens = parsed.reasoningTokens
        if (completionTokens != null && requestedMaxTokens > 0 && completionTokens >= requestedMaxTokens && parseFailed) {
            return "completion_reached_max_tokens"
        }
        if (completionTokens != null &&
            reasoningTokens != null &&
            reasoningTokens > 0 &&
            (completionTokens - reasoningTokens) <= MIN_VISIBLE_TOKENS_AFTER_COT &&
            parseFailed
        ) {
            return "reasoning_exhausted_budget"
        }
        return null
    }

    /**
     * Reads either a streaming SSE response or a regular JSON completion response directly from
     * [response]'s [BufferedSource] without buffering multi-megabyte SSE frames into a 256 KiB cap.
     */
    @Suppress("ReturnCount")
    fun readCompletionResponse(response: Response): ParsedCompletionResponse? {
        val body = response.body ?: return null
        val contentType = response.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
        val source = body.source()
        val lookAsSse = contentType.contains("text/event-stream") || peekLooksLikeSse(source)
        return if (lookAsSse) {
            readSseResponse(source)
        } else {
            val contentLength = body.contentLength()
            if (contentLength > MAX_JSON_RESPONSE_BYTES) return null
            val raw = readBoundedUtf8(source, MAX_JSON_RESPONSE_BYTES) ?: return null
            parseNonSseJsonResponse(raw)
        }
    }

    private fun peekLooksLikeSse(source: BufferedSource): Boolean {
        val peek = source.peek()
        val buffer = okio.Buffer()
        var readTotal = 0L
        while (readTotal < PEEK_PREFIX_BYTES) {
            val count = peek.read(buffer, PEEK_PREFIX_BYTES - readTotal)
            if (count <= 0L) break
            readTotal += count
        }
        val sample = buffer.readUtf8().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return sample.startsWith("data:") ||
            sample.startsWith(":") ||
            sample.startsWith("event:") ||
            sample.startsWith("id:") ||
            sample.startsWith("retry:")
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LoopWithTooManyJumpStatements", "NestedBlockDepth", "ReturnCount")
    private fun readSseResponse(source: BufferedSource): ParsedCompletionResponse? {
        val contentBuilder = StringBuilder()
        val reasoningBuilder = StringBuilder()
        val fallbackJsonBuilder = StringBuilder()
        val pendingData = StringBuilder()

        var sawSseFrame = false
        var streamError = false
        var finishReason: String? = null
        var completionTokens: Int? = null
        var reasoningTokens: Int? = null
        var totalWireBytes = 0L
        var sawDone = false

        fun flushDataEvent(): Boolean {
            if (pendingData.isEmpty()) return false
            val payload = pendingData.toString().trim()
            pendingData.setLength(0)
            if (payload.isEmpty()) return false
            if (payload == "[DONE]") {
                sawDone = true
                return true
            }
            val event = runCatching { JSONObject(payload) }.getOrNull() ?: return false
            if (event.has("error") && !event.isNull("error")) {
                streamError = true
                return true
            }
            event.optJSONObject("usage")?.let { usage ->
                extractUsageTokens(usage).let { (comp, reas) ->
                    if (comp != null) completionTokens = comp
                    if (reas != null) reasoningTokens = reas
                }
            }
            val choice = event.optJSONArray("choices")?.optJSONObject(0)
            if (choice != null) {
                choice.optNonBlankStringCompat("finish_reason")?.let { reason ->
                    finishReason = reason
                    if (reason.equals("error", ignoreCase = true)) {
                        streamError = true
                        return true
                    }
                }
                val container = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                val parts = extractPolymorphicContent(container, "content")
                appendBounded(contentBuilder, parts.text, MAX_CONTENT_CHARS)
                appendBounded(reasoningBuilder, parts.thinking, MAX_REASONING_CHARS)
                val extraReasoning = extractReasoningFields(container)
                appendBounded(reasoningBuilder, extraReasoning, MAX_REASONING_CHARS)
            } else if ((event.has("facts") || event.has("retractions") || event.has("merged_facts") || event.has("drop_ids")) &&
                !event.has("error")
            ) {
                appendBounded(contentBuilder, event.toString(), MAX_CONTENT_CHARS)
            }
            return false
        }

        while (!source.exhausted()) {
            val rawLine = source.readUtf8Line() ?: break
            val line = if (totalWireBytes == 0L) rawLine.removePrefix("\uFEFF") else rawLine
            if (line.length > MAX_SSE_LINE_CHARS) return null
            totalWireBytes += line.length.toLong() + 1L
            if (totalWireBytes > MAX_SSE_WIRE_BYTES) return null

            if (line.isEmpty()) {
                if (flushDataEvent() && (sawDone || streamError)) break
                continue
            }
            if (line.startsWith(":")) {
                // WHATWG SSE comment / keepalive (e.g. ": OPENROUTER PROCESSING").
                sawSseFrame = true
                continue
            }
            if (line.startsWith("data:")) {
                sawSseFrame = true
                val afterColon = line.substring(5)
                // WHATWG SSE spec: strip at most ONE single leading space after ':'.
                val value = if (afterColon.startsWith(' ')) afterColon.substring(1) else afterColon
                if (pendingData.isNotEmpty()) {
                    val existingTrimmed = pendingData.toString().trim()
                    // Some relays omit blank lines between consecutive JSON `data:` chunks.
                    if (existingTrimmed == "[DONE]" ||
                        (existingTrimmed.startsWith("{") && existingTrimmed.endsWith("}"))
                    ) {
                        if (flushDataEvent() && (sawDone || streamError)) break
                    } else {
                        pendingData.append('\n')
                    }
                }
                pendingData.append(value)
                continue
            }
            if (line.startsWith("event:") || line.startsWith("id:") || line.startsWith("retry:")) {
                sawSseFrame = true
                continue
            }
            if (!sawSseFrame) {
                // Server sent `Content-Type: text/event-stream` or non-SSE body containing raw JSON.
                appendBounded(fallbackJsonBuilder, line, MAX_JSON_RESPONSE_BYTES.toInt())
                appendBounded(fallbackJsonBuilder, "\n", MAX_JSON_RESPONSE_BYTES.toInt())
            }
        }
        if (!sawDone && !streamError) {
            flushDataEvent()
        }
        if (!sawSseFrame && fallbackJsonBuilder.isNotEmpty()) {
            return parseNonSseJsonResponse(fallbackJsonBuilder.toString())
        }
        return ParsedCompletionResponse(
            content = contentBuilder.toString(),
            reasoning = reasoningBuilder.toString(),
            finishReason = finishReason,
            completionTokens = completionTokens,
            reasoningTokens = reasoningTokens,
            isSse = true,
            streamError = streamError,
            topLevelKeys = "",
            rawCharLength = totalWireBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    @Suppress("NestedBlockDepth", "ReturnCount")
    private fun parseNonSseJsonResponse(raw: String): ParsedCompletionResponse? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val root = runCatching { JSONObject(trimmed) }.getOrNull()
        if (root == null) {
            // If a relay unexpectedly sent SSE without header and peek missed it due to BOM/padding.
            if (trimmed.startsWith("data:") || trimmed.startsWith(":")) {
                val buf = okio.Buffer().writeUtf8(trimmed)
                return readSseResponse(buf)
            }
            return ParsedCompletionResponse(
                content = "",
                reasoning = "",
                finishReason = null,
                completionTokens = null,
                reasoningTokens = null,
                isSse = false,
                streamError = false,
                topLevelKeys = "unparsable",
                rawCharLength = raw.length,
            )
        }

        val keys = root.keys().asSequence().take(SHAPE_KEY_LIMIT).joinToString(",")
        if (root.has("error") && !root.isNull("error")) {
            return ParsedCompletionResponse(
                content = "",
                reasoning = "",
                finishReason = "error",
                completionTokens = null,
                reasoningTokens = null,
                isSse = false,
                streamError = true,
                topLevelKeys = keys,
                rawCharLength = raw.length,
            )
        }

        val (completionTokens, reasoningTokens) =
            root.optJSONObject("usage")?.let(::extractUsageTokens) ?: (null to null)

        val choice = root.optJSONArray("choices")?.optJSONObject(0)
        val finishReason =
            choice?.optNonBlankStringCompat("finish_reason")
                ?: root.optJSONArray("candidates")?.optJSONObject(0)?.optNonBlankStringCompat("finishReason")

        val message = choice?.optJSONObject("message") ?: choice?.optJSONObject("delta")
        val contentParts = extractPolymorphicContent(message, "content")
        val extraReasoning = extractReasoningFields(message)
        val combinedReasoning =
            buildString {
                if (contentParts.thinking.isNotEmpty()) append(contentParts.thinking)
                if (extraReasoning.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(extraReasoning)
                }
            }

        var visibleContent = contentParts.text
        var finalReasoning = combinedReasoning
        if (visibleContent.isEmpty() && message == null) {
            // Support Gemini native candidates or bare JSON root object.
            val candidateParts =
                root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
            if (candidateParts != null) {
                val extracted = extractArrayContentParts(candidateParts)
                visibleContent = extracted.text
                if (extracted.thinking.isNotEmpty()) {
                    finalReasoning =
                        if (finalReasoning.isEmpty()) extracted.thinking else "$finalReasoning\n${extracted.thinking}"
                }
            } else if (root.has("facts") || root.has("retractions") ||
                root.has("merged_facts") || root.has("drop_ids")
            ) {
                visibleContent = root.toString()
            }
        }

        return ParsedCompletionResponse(
            content = visibleContent,
            reasoning = finalReasoning,
            finishReason = finishReason,
            completionTokens = completionTokens,
            reasoningTokens = reasoningTokens,
            isSse = false,
            streamError = finishReason.equals("error", ignoreCase = true),
            topLevelKeys = keys,
            rawCharLength = raw.length,
        )
    }

    /**
     * Extracts polymorphic OpenAI/Mistral `content` fields:
     * - Plain `String` goes to `text`.
     * - `JSONArray` separates `type == "thinking"/"reasoning"` blocks into `thinking` while
     *   joining visible `text` parts into `text`, preventing thinking traces from corrupting JSON.
     */
    fun extractPolymorphicContent(
        container: JSONObject?,
        key: String,
    ): ExtractedContentParts {
        if (container == null || !container.has(key) || container.isNull(key)) {
            return ExtractedContentParts("", "")
        }
        return when (val raw = container.opt(key)) {
            is String -> ExtractedContentParts(text = raw, thinking = "")
            is JSONArray -> extractArrayContentParts(raw)
            is JSONObject -> extractSingleBlockContent(raw)
            else -> ExtractedContentParts("", "")
        }
    }

    private fun extractArrayContentParts(array: JSONArray): ExtractedContentParts {
        val text = StringBuilder()
        val thinking = StringBuilder()
        for (index in 0 until array.length()) {
            when (val part = array.opt(index)) {
                is String -> text.append(part)
                is JSONObject -> {
                    val block = extractSingleBlockContent(part)
                    text.append(block.text)
                    thinking.append(block.thinking)
                }
            }
        }
        return ExtractedContentParts(text.toString(), thinking.toString())
    }

    private fun extractSingleBlockContent(part: JSONObject): ExtractedContentParts {
        val type = part.optString("type", "").trim().lowercase(Locale.ROOT)
        if (type == "thinking" || type == "reasoning" || type == "thought" || part.optBoolean("thought", false)) {
            val nestedThinking =
                when (val nested = part.opt("thinking")) {
                    is String -> nested
                    is JSONArray -> extractNestedTextOnly(nested)
                    is JSONObject -> extractNestedTextOnly(nested)
                    else -> ""
                }
            val directText =
                part.optRawStringCompat("text")
                    ?: part.optRawStringCompat("content")
                    ?: part.optRawStringCompat("reasoning")
                    ?: ""
            val combined = if (nestedThinking.isNotEmpty()) nestedThinking else directText
            return ExtractedContentParts(text = "", thinking = combined)
        }
        val visible =
            part.optRawStringCompat("text")
                ?: part.optRawStringCompat("content")
                ?: ""
        return ExtractedContentParts(text = visible, thinking = "")
    }

    private fun extractNestedTextOnly(node: Any?): String =
        when (node) {
            is String -> node
            is JSONArray ->
                buildString {
                    for (i in 0 until node.length()) {
                        append(extractNestedTextOnly(node.opt(i)))
                    }
                }
            is JSONObject ->
                node.optRawStringCompat("text")
                    ?: node.optRawStringCompat("content")
                    ?: node.optRawStringCompat("thinking")
                    ?: ""
            else -> ""
        }

    /** Reads multi-vendor reasoning fields in priority order: `reasoning_content` -> `reasoning` -> `thinking`. */
    fun extractReasoningFields(container: JSONObject?): String {
        if (container == null) return ""
        val keys = listOf("reasoning_content", "reasoning", "thinking")
        for (key in keys) {
            if (!container.has(key) || container.isNull(key)) continue
            val extracted = extractNestedTextOnly(container.opt(key))
            if (extracted.isNotEmpty()) return extracted
        }
        return ""
    }

    private fun extractUsageTokens(usage: JSONObject): Pair<Int?, Int?> {
        val completion =
            when {
                usage.has("completion_tokens") && !usage.isNull("completion_tokens") ->
                    usage.optInt("completion_tokens", -1).takeIf { it >= 0 }
                usage.has("output_tokens") && !usage.isNull("output_tokens") ->
                    usage.optInt("output_tokens", -1).takeIf { it >= 0 }
                else -> null
            }
        val details = usage.optJSONObject("completion_tokens_details")
        val reasoning =
            when {
                details != null && details.has("reasoning_tokens") && !details.isNull("reasoning_tokens") ->
                    details.optInt("reasoning_tokens", -1).takeIf { it >= 0 }
                usage.has("reasoning_tokens") && !usage.isNull("reasoning_tokens") ->
                    usage.optInt("reasoning_tokens", -1).takeIf { it >= 0 }
                else -> null
            }
        return completion to reasoning
    }

    private fun readBoundedUtf8(
        source: BufferedSource,
        maxBytes: Long,
    ): String? {
        val out = ByteArrayOutputStream()
        val buffer = okio.Buffer()
        while (out.size() <= maxBytes) {
            val remaining = maxBytes + 1L - out.size()
            val count = source.read(buffer, minOf(READ_CHUNK_BYTES, remaining))
            if (count < 0L) break
            out.write(buffer.readByteArray(count))
        }
        return if (out.size() > maxBytes) null else out.toString(Charsets.UTF_8.name()).takeIf(String::isNotBlank)
    }

    private fun appendBounded(
        builder: StringBuilder,
        chunk: String,
        maxChars: Int,
    ) {
        if (chunk.isEmpty()) return
        val remaining = maxChars - builder.length
        if (remaining <= 0) return
        if (chunk.length <= remaining) {
            builder.append(chunk)
        } else {
            builder.append(chunk, 0, remaining)
        }
    }

    private fun JSONObject.optRawStringCompat(name: String): String? {
        if (!has(name) || isNull(name)) return null
        val raw = opt(name)
        return if (raw is String && raw.isNotEmpty()) raw else null
    }

    private fun JSONObject.optNonBlankStringCompat(name: String): String? {
        if (!has(name) || isNull(name)) return null
        val raw = opt(name)
        return if (raw is String && raw.isNotBlank() && raw != "null") raw else null
    }

    fun isTimeoutException(error: Throwable): Boolean =
        error is java.net.SocketTimeoutException ||
            (error is InterruptedIOException && error.message == "timeout")
}
