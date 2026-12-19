@file:Suppress(
    "LongMethod",
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.core.memory

import java.util.Locale

/** Temporal focus inferred from the user's message so retrieval can weight recency appropriately. */
enum class MemoryTemporalIntent {
    NEUTRAL,
    RECENT,
    HISTORICAL,
}

/** Task intent used to pick between general retrieval and question-answering embedding prefixes. */
enum class MemoryQueryIntent {
    SEARCH,
    QUESTION,
}

data class EnhancedMemoryQuery(
    val originalQuery: String,
    /** Enriched query bounded to <= 120 chars to stay inside EmbeddingGemma 2's 256-token NPU bucket. */
    val effectiveQuery: String,
    val shouldRetrieve: Boolean,
    val temporalIntent: MemoryTemporalIntent,
    val contextAppended: Boolean,
    val matchedEntityNames: Set<String>,
    val queryIntent: MemoryQueryIntent = MemoryQueryIntent.SEARCH,
)

/**
 * Resolves pronoun-heavy and terse RP turns (e.g. "按我们之前说好的办", "把那个拿出来") by
 * appending compact continuity context from the immediately preceding turn(s) while keeping the
 * resulting query short and respecting [RetrievalIntentGate] so greetings still skip retrieval.
 *
 * English pronouns, question words, and temporal cues strictly use `\b` word boundaries so normal
 * English words like "write", "git", "weather", "shell", "history", "theme", and "schema" never
 * false-trigger query rewriting.
 */
object MemoryQueryEnhancer {
    const val DEFAULT_MAX_QUERY_CHARS = 120
    private const val SHORT_QUERY_THRESHOLD_CHARS = 22
    private const val MIN_ENTITY_CHARS = 2
    private const val MAX_CARRYOVER_ENTITIES = 3
    private const val CONTEXT_SEPARATOR = " | 上文: "

    private val CHINESE_DEICTIC_HINTS =
        listOf(
            "那个", "这个", "那件", "这件", "那把", "这把", "那次", "上次", "之前", "说好的", "刚才",
            "他", "她", "它", "他们", "她们", "那里", "这里", "那东西", "那家伙", "那个人",
        )

    private val ENGLISH_DEICTIC_REGEX =
        Regex(
            "\\b(?:that|this|it|its|he|him|his|she|her|hers|they|them|their|theirs|earlier|before|promised)\\b",
            RegexOption.IGNORE_CASE,
        )

    private val CHINESE_RECENT_HINTS =
        listOf(
            "刚才", "刚刚", "方才", "今天", "今日", "昨晚", "昨天", "最近", "上次", "上一轮", "刚说",
        )

    private val ENGLISH_RECENT_REGEX =
        Regex(
            "\\b(?:just now|recently|yesterday|earlier|last time)\\b",
            RegexOption.IGNORE_CASE,
        )

    private val CHINESE_HISTORICAL_HINTS =
        listOf(
            "最初", "一开始", "第一次", "以前", "从前", "很久以前", "当年", "曾经", "最早", "当初",
        )

    private val ENGLISH_HISTORICAL_REGEX =
        Regex(
            "\\b(?:originally|first time|long ago|back when|used to)\\b",
            RegexOption.IGNORE_CASE,
        )

    private val CHINESE_QUESTION_HINTS =
        listOf(
            "什么", "啥", "谁", "哪儿", "哪里", "哪个", "哪位", "哪件", "哪把",
            "为什么", "为何", "怎么", "如何", "多少", "几个", "几次", "几岁", "几点",
            "是否", "是不是", "有没有", "记得吗", "还记得",
        )

    private val CHINESE_QUESTION_SUFFIX_REGEX = Regex("(?:吗|呢)[。！!？?]*$")

    private val ENGLISH_QUESTION_PREFIX_REGEX =
        Regex(
            "^(?:what|who|whom|whose|where|when|why|how|which|" +
                "is|are|was|were|do|does|did|can|could|will|would|have|has|had)\\b",
            RegexOption.IGNORE_CASE,
        )

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun enhance(
        userMessage: String,
        recentTurnSnippets: List<String> = emptyList(),
        activeEntityNames: Set<String> = emptySet(),
        maxQueryChars: Int = DEFAULT_MAX_QUERY_CHARS,
    ): EnhancedMemoryQuery {
        require(maxQueryChars >= 32) { "Enhanced query budget must be at least 32 characters." }
        val trimmed = singleLine(userMessage)
        val matchedInUser = findMentionedEntities(trimmed, activeEntityNames)
        val shouldRetrieve = RetrievalIntentGate.shouldTriggerRetrieval(trimmed, activeEntityNames)
        val temporalIntent = detectTemporalIntent(trimmed)
        val queryIntent = detectQueryIntent(trimmed)

        if (!shouldRetrieve || trimmed.isEmpty()) {
            return EnhancedMemoryQuery(
                originalQuery = userMessage,
                effectiveQuery = trimmed,
                shouldRetrieve = false,
                temporalIntent = temporalIntent,
                contextAppended = false,
                matchedEntityNames = matchedInUser,
                queryIntent = queryIntent,
            )
        }

        val needsContext =
            recentTurnSnippets.isNotEmpty() &&
                (
                    containsDeicticReference(trimmed) ||
                        (trimmed.length <= SHORT_QUERY_THRESHOLD_CHARS && matchedInUser.isEmpty())
                )
        if (!needsContext) {
            return EnhancedMemoryQuery(
                originalQuery = userMessage,
                effectiveQuery = safeTake(trimmed, maxQueryChars),
                shouldRetrieve = true,
                temporalIntent = temporalIntent,
                contextAppended = false,
                matchedEntityNames = matchedInUser,
                queryIntent = queryIntent,
            )
        }

        val cleanedRecent =
            recentTurnSnippets
                .map(::singleLine)
                .filter(String::isNotEmpty)
                .takeLast(2)
        val carryoverEntities =
            cleanedRecent
                .flatMap { snippet -> findMentionedEntities(snippet, activeEntityNames) }
                .filterNot { it in matchedInUser }
                .distinct()
                .take(MAX_CARRYOVER_ENTITIES)
        val combinedEntities = matchedInUser + carryoverEntities

        val basePart = safeTake(trimmed, maxQueryChars / 2)
        val remaining = maxQueryChars - basePart.length - CONTEXT_SEPARATOR.length
        if (remaining < 12 || cleanedRecent.isEmpty()) {
            return EnhancedMemoryQuery(
                originalQuery = userMessage,
                effectiveQuery = safeTake(trimmed, maxQueryChars),
                shouldRetrieve = true,
                temporalIntent = temporalIntent,
                contextAppended = false,
                matchedEntityNames = combinedEntities,
                queryIntent = queryIntent,
            )
        }

        val entityPrefix =
            if (carryoverEntities.isNotEmpty()) {
                carryoverEntities.joinToString("、") + "："
            } else {
                ""
            }
        val latestTailBudget = (remaining - entityPrefix.length).coerceAtLeast(0)
        val latestSnippet = cleanedRecent.last()
        val tailPart =
            if (latestTailBudget > 0) {
                safeTakeTail(latestSnippet, latestTailBudget)
            } else {
                ""
            }
        val contextContent = (entityPrefix + tailPart).trim()
        val effective =
            if (contextContent.isNotEmpty()) {
                safeTake(basePart + CONTEXT_SEPARATOR + contextContent, maxQueryChars)
            } else {
                safeTake(trimmed, maxQueryChars)
            }
        return EnhancedMemoryQuery(
            originalQuery = userMessage,
            effectiveQuery = effective,
            shouldRetrieve = true,
            temporalIntent = temporalIntent,
            contextAppended = contextContent.isNotEmpty(),
            matchedEntityNames = combinedEntities,
            queryIntent = queryIntent,
        )
    }

    fun detectTemporalIntent(text: String): MemoryTemporalIntent {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            CHINESE_RECENT_HINTS.any { it in lower } || ENGLISH_RECENT_REGEX.containsMatchIn(lower) ->
                MemoryTemporalIntent.RECENT
            CHINESE_HISTORICAL_HINTS.any { it in lower } || ENGLISH_HISTORICAL_REGEX.containsMatchIn(lower) ->
                MemoryTemporalIntent.HISTORICAL
            else -> MemoryTemporalIntent.NEUTRAL
        }
    }

    /** Distinguishes direct factual questions (routed to `QUESTION_ANSWERING`) from general statements. */
    fun detectQueryIntent(text: String): MemoryQueryIntent {
        val clean = singleLine(text)
        if (clean.isEmpty()) return MemoryQueryIntent.SEARCH
        val isQuestion =
            '?' in clean ||
                '？' in clean ||
                CHINESE_QUESTION_HINTS.any { it in clean } ||
                CHINESE_QUESTION_SUFFIX_REGEX.containsMatchIn(clean) ||
                ENGLISH_QUESTION_PREFIX_REGEX.containsMatchIn(clean)
        return if (isQuestion) MemoryQueryIntent.QUESTION else MemoryQueryIntent.SEARCH
    }

    private fun containsDeicticReference(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return CHINESE_DEICTIC_HINTS.any { it in lower } || ENGLISH_DEICTIC_REGEX.containsMatchIn(text)
    }

    private fun findMentionedEntities(
        text: String,
        activeEntityNames: Set<String>,
    ): Set<String> =
        activeEntityNames
            .asSequence()
            .map(String::trim)
            .filter { name ->
                name.length >= MIN_ENTITY_CHARS && entityMentionedIn(text, name)
            }
            .toSet()

    private fun entityMentionedIn(
        text: String,
        entityName: String,
    ): Boolean {
        val asciiWordOnly = entityName.all { it.code < 128 && (it.isLetterOrDigit() || it == '_' || it == ' ') }
        return if (asciiWordOnly) {
            Regex("\\b${Regex.escape(entityName)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
        } else {
            text.contains(entityName, ignoreCase = true)
        }
    }

    private fun singleLine(text: String): String = text.replace('\r', ' ').replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

    private fun safeTake(
        text: String,
        maxChars: Int,
    ): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return ""
        val end =
            if (Character.isHighSurrogate(text[maxChars - 1]) && Character.isLowSurrogate(text[maxChars])) {
                maxChars - 1
            } else {
                maxChars
            }
        return text.substring(0, end).trim()
    }

    /** Takes the trailing [maxChars] (where RP replies typically state current items/decisions). */
    private fun safeTakeTail(
        text: String,
        maxChars: Int,
    ): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return ""
        var start = text.length - maxChars
        if (start in 1 until text.length &&
            Character.isHighSurrogate(text[start - 1]) &&
            Character.isLowSurrogate(text[start])
        ) {
            start++
        }
        return text.substring(start).trim()
    }
}
