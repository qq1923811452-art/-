package com.mistbell.tavern.v3.core.memory

import java.util.Locale

/** Cheap pre-retrieval gate: skip embedding work for greetings and punctuation-only messages. */
object RetrievalIntentGate {
    private val NON_WORD = Regex("[\\p{P}\\p{Z}\\p{So}\\p{Cn}\\s]+")
    private val QUESTION_HINTS =
        listOf(
            "?", "？", "吗", "呢", "什么", "啥", "谁", "哪", "为什么", "怎么", "如何", "多少", "记得",
        )
    private val MEMORY_CALLBACK_HINTS =
        listOf(
            "之前", "上次", "刚才", "刚刚", "说好的", "答应", "约定", "那个", "那件", "那把", "那次",
            "从前", "以前", "当年", "曾经", "最初", "第一次", "想起", "回忆", "忘了", "忘记",
        )
    private val ENGLISH_CALLBACK_REGEX =
        Regex(
            "\\b(?:remember|forgot|earlier|before|promised|last time|back when|used to|what|who|where|why|how)\\b",
            RegexOption.IGNORE_CASE,
        )
    private val PURE_FILLERS =
        setOf(
            "早", "早安", "早上好", "午安", "晚安", "你好", "您好", "哈喽", "嗨",
            "嗯", "嗯嗯", "嗯啊", "哦", "哦哦", "噢", "啊", "好", "好的", "好吧", "行", "行吧",
            "收到", "明白", "了解", "知道了", "哈哈", "哈哈哈", "呵呵", "嘿嘿", "继续", "然后呢",
            "接着说", "hi", "hello", "hey", "ok", "okay", "yes", "no", "lol", "hmm",
        )

    fun isBlankOrPunctuationOnly(userMessage: String): Boolean = userMessage.replace(NON_WORD, "").isEmpty()

    fun isExactPureFiller(userMessage: String): Boolean {
        val normalized = userMessage.replace(NON_WORD, "").lowercase(Locale.ROOT)
        return normalized.isNotEmpty() && normalized in PURE_FILLERS
    }

    fun hasActiveEntityMention(
        userMessage: String,
        activeEntityNames: Set<String>,
    ): Boolean =
        activeEntityNames.any { name ->
            name.length >= MIN_ENTITY_NAME_CHARS && userMessage.contains(name, ignoreCase = true)
        }

    /**
     * Conservative safety guard for zero-shot semantic filler suppression: only short turns
     * without entity mentions, question words, or memory-callback cues may be suppressed by the
     * `CLASSIFICATION` router, preventing false negatives on real recall queries.
     */
    @Suppress("ReturnCount")
    fun isEligibleForSemanticFillerSuppression(
        userMessage: String,
        activeEntityNames: Set<String> = emptySet(),
    ): Boolean {
        val trimmed = userMessage.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_SEMANTIC_FILLER_CHARS) return false
        if (isBlankOrPunctuationOnly(trimmed) || isExactPureFiller(trimmed)) return false
        if (hasActiveEntityMention(trimmed, activeEntityNames)) return false
        if (QUESTION_HINTS.any { it in trimmed }) return false
        if (MEMORY_CALLBACK_HINTS.any { it in trimmed }) return false
        if (ENGLISH_CALLBACK_REGEX.containsMatchIn(trimmed)) return false
        return true
    }

    fun shouldTriggerRetrieval(
        userMessage: String,
        activeEntityNames: Set<String> = emptySet(),
    ): Boolean {
        val normalized = userMessage.replace(NON_WORD, "").lowercase(Locale.ROOT)
        val entityMentioned = hasActiveEntityMention(userMessage, activeEntityNames)
        return when {
            normalized.isEmpty() -> false
            entityMentioned -> true
            // Check pure fillers before QUESTION_HINTS so phrases like "然后呢" are actually skipped.
            normalized in PURE_FILLERS -> false
            QUESTION_HINTS.any { it in userMessage } -> true
            else -> true
        }
    }

    private const val MIN_ENTITY_NAME_CHARS = 2
    private const val MAX_SEMANTIC_FILLER_CHARS = 24
}
