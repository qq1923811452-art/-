package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.core.memory.RetrievalIntentGate
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** High-level RP atmosphere / intent categories routed by EmbeddingGemma 2 `CLASSIFICATION`. */
enum class TurnSceneCategory(
    val wireName: String,
    val worldbookTags: Set<String>,
) {
    NEUTRAL(
        wireName = "neutral",
        worldbookTags = emptySet(),
    ),
    DAILY_SLICE_OF_LIFE(
        wireName = "daily",
        worldbookTags = setOf("日常", "生活", "休闲", "饮食", "逛街", "daily", "slice_of_life", "casual"),
    ),
    COMBAT_TENSION(
        wireName = "combat",
        worldbookTags = setOf("战斗", "冲突", "危机", "技能", "武器", "敌人", "作战", "combat", "battle", "fight"),
    ),
    INTIMATE_AFFECTION(
        wireName = "intimate",
        worldbookTags = setOf("亲密", "暧昧", "恋爱", "约会", "害羞", "告白", "感情", "intimate", "romance", "affection"),
    ),
    MYSTERY_INQUIRY(
        wireName = "inquiry",
        worldbookTags = setOf("线索", "调查", "悬疑", "秘密", "历史", "考据", "谜团", "真相", "mystery", "lore", "clue"),
    ),
    EMOTIONAL_COMFORT(
        wireName = "comfort",
        worldbookTags = setOf("安慰", "治愈", "悲伤", "情绪", "心事", "陪伴", "comfort", "emotional"),
    ),
    HUMOR_PLAYFUL(
        wireName = "playful",
        worldbookTags = setOf("搞笑", "玩闹", "吐槽", "玩笑", "趣味", "humor", "playful", "comedy"),
    ),
}

/** Reactive visual directive applied to [ChatPortraitStageState] when a non-neutral scene is routed. */
data class TurnPortraitDirective(
    val blushLevel: Float,
    val intimateBreath: Boolean,
    val action: ChatPortraitAction,
)

/** Result of one zero-shot `CLASSIFICATION` routing pass (~9ms hot NPU, 0ms on cache hit/fast-path). */
data class TurnRouteDecision(
    val scene: TurnSceneCategory,
    val confidence: Double,
    val margin: Double,
    val suppressMemoryRetrieval: Boolean,
    val preferQuestionAnswering: Boolean,
    val portraitDirective: TurnPortraitDirective?,
    val scores: Map<TurnSceneCategory, Double> = emptyMap(),
    val elapsedMs: Long = 0L,
    val routeReason: String = "classified",
) {
    companion object {
        fun skipped(
            reason: String,
            suppressMemoryRetrieval: Boolean,
        ): TurnRouteDecision =
            TurnRouteDecision(
                scene = TurnSceneCategory.NEUTRAL,
                confidence = 0.0,
                margin = 0.0,
                suppressMemoryRetrieval = suppressMemoryRetrieval,
                preferQuestionAnswering = false,
                portraitDirective = null,
                scores = emptyMap(),
                elapsedMs = 0L,
                routeReason = reason,
            )
    }
}

/** Applies a routed [TurnRouteDecision] to [ChatPortraitStageState] without disturbing neutral turns. */
fun ChatPortraitStageState.applyTurnRoute(decision: TurnRouteDecision): ChatPortraitStageState {
    val directive = decision.portraitDirective ?: return this
    val shouldTriggerAction = directive.action != ChatPortraitAction.NONE
    return copy(
        blushLevel = directive.blushLevel.coerceIn(0f, 1f),
        intimateBreath = directive.intimateBreath,
        action = if (shouldTriggerAction) directive.action else action,
        actionSeq = if (shouldTriggerAction) actionSeq + 1 else actionSeq,
    )
}

/**
 * Zero-shot on-device turn router powered by EmbeddingGemma 2's `CLASSIFICATION` task prefix.
 *
 * A single 9ms query embedding evaluates both:
 * 1. **Retrieval intent upgrade** — skips noisy memory search on short chitchat fillers missed by
 *    static word lists (under strict safety guards) and promotes implicit inquiries to `QUESTION_ANSWERING`.
 * 2. **RP scenario routing** — classifies turns into 6 atmosphere buckets to gently boost matching
 *    dynamic worldbook entries (never touching static `SYSTEM`) and drive standing portrait reactions.
 */
@Suppress("TooManyFunctions")
object TurnClassificationRouter {
    private data class PrototypeSpec(
        val key: String,
        val scene: TurnSceneCategory?,
        val text: String,
    )

    private data class PrototypeBank(
        val dimensions: Int,
        val sceneVectors: Map<TurnSceneCategory, List<List<Float>>>,
        val chitchatVectors: List<List<Float>>,
        val substantiveVectors: List<List<Float>>,
    )

    private const val KEY_CHITCHAT = "intent:chitchat"
    private const val KEY_SUBSTANTIVE = "intent:substantive"
    private const val DEFAULT_CACHE_NAMESPACE = "default"
    private const val DEFAULT_EMBED_BATCH_SIZE = 16
    private const val MAX_CACHED_PROFILES = 4
    private const val NANOS_PER_MILLI = 1_000_000L

    private const val MIN_SCENE_CONFIDENCE = 0.46
    private const val MIN_SCENE_MARGIN = 0.028
    private const val CHITCHAT_SUPPRESS_MIN_SCORE = 0.54
    private const val CHITCHAT_SUPPRESS_MIN_MARGIN = 0.10
    private const val QA_UPGRADE_MIN_SCORE = 0.50
    private const val QA_UPGRADE_MIN_MARGIN = 0.03
    private const val QA_STRONG_MIN_SCORE = 0.55
    private const val QA_CHITCHAT_MIN_MARGIN = 0.08
    private const val WORLDBOOK_SCENE_BOOST = 0.06
    private const val WORLDBOOK_BOOST_MIN_CONFIDENCE = 0.48

    private const val INTIMATE_BLUSH_LEVEL = 0.58f
    private const val COMFORT_BLUSH_LEVEL = 0.25f
    private const val PLAYFUL_BLUSH_LEVEL = 0.15f

    // 15 compact prototypes (<= 16 maxBatchSize): warms up in 1 batch call once per process.
    private val PROTOTYPE_SPECS: List<PrototypeSpec> =
        listOf(
            PrototypeSpec(
                key = "daily:zh",
                scene = TurnSceneCategory.DAILY_SLICE_OF_LIFE,
                text = "日常闲聊、吃饭喝茶、逛街散步、天气作息与轻松平静的日常生活互动",
            ),
            PrototypeSpec(
                key = "daily:en",
                scene = TurnSceneCategory.DAILY_SLICE_OF_LIFE,
                text = "casual slice of life daily routine, meals, tea, walking, resting and relaxed conversation",
            ),
            PrototypeSpec(
                key = "combat:zh",
                scene = TurnSceneCategory.COMBAT_TENSION,
                text = "战斗冲突、拔剑交锋、施放技能、强敌袭击、受伤危机与紧张危险的对峙逃亡",
            ),
            PrototypeSpec(
                key = "combat:en",
                scene = TurnSceneCategory.COMBAT_TENSION,
                text = "combat battle fight, weapons, magic attack, enemy ambush, danger tension and urgent escape",
            ),
            PrototypeSpec(
                key = "intimate:zh",
                scene = TurnSceneCategory.INTIMATE_AFFECTION,
                text = "亲密贴近、拥抱牵手、靠在怀里、耳边低语、告白爱意与暧昧升温的浪漫互动",
            ),
            PrototypeSpec(
                key = "intimate:shy",
                scene = TurnSceneCategory.INTIMATE_AFFECTION,
                text = "脸红害羞、撒娇粘人、摸摸头蹭蹭脸、心跳过快与温柔宠溺的亲昵互动",
            ),
            PrototypeSpec(
                key = "intimate:en",
                scene = TurnSceneCategory.INTIMATE_AFFECTION,
                text = "intimate closeness, hugging, holding hands, blushing shy affection, whispering softly and romantic confession",
            ),
            PrototypeSpec(
                key = "inquiry:zh",
                scene = TurnSceneCategory.MYSTERY_INQUIRY,
                text = "追问真相、调查线索、回忆过往约定、询问人物身份、物品来历与世界观秘密考据",
            ),
            PrototypeSpec(
                key = "inquiry:en",
                scene = TurnSceneCategory.MYSTERY_INQUIRY,
                text = "questioning past memories, asking who what why when, investigating mysteries, lore and clues",
            ),
            PrototypeSpec(
                key = "comfort:zh",
                scene = TurnSceneCategory.EMOTIONAL_COMFORT,
                text = "难过委屈、疲惫失落、倾诉心事烦恼、眼眶泛红与需要温柔安慰陪伴的治愈时刻",
            ),
            PrototypeSpec(
                key = "comfort:en",
                scene = TurnSceneCategory.EMOTIONAL_COMFORT,
                text = "sadness grief, feeling lonely or tired, venting worries, crying and seeking gentle emotional comfort",
            ),
            PrototypeSpec(
                key = "playful:zh",
                scene = TurnSceneCategory.HUMOR_PLAYFUL,
                text = "开心雀跃、哈哈大笑、调侃吐槽、开玩笑恶作剧与活泼欢快的逗趣互动",
            ),
            PrototypeSpec(
                key = "playful:en",
                scene = TurnSceneCategory.HUMOR_PLAYFUL,
                text = "playful teasing, laughing jokes, cheerful excitement, funny banter and lighthearted mischief",
            ),
            PrototypeSpec(
                key = KEY_CHITCHAT,
                scene = null,
                text = "简短寒暄附和、纯语气词感叹、好耶真棒哈哈笑死加油晚安等不含具体记忆线索的客套话",
            ),
            PrototypeSpec(
                key = KEY_SUBSTANTIVE,
                scene = null,
                text = "涉及具体人物、过去发生的事件、承诺约定、物品位置、设定背景或需要回忆前文的实质内容",
            ),
        )

    private val prototypeCache = ConcurrentHashMap<String, PrototypeBank>()

    internal fun clearCache() {
        prototypeCache.clear()
    }

    suspend fun classifyWithAdapter(
        userMessage: String,
        adapter: EmbeddingGemma2RuntimeAdapter,
        activeEntityNames: Set<String> = emptySet(),
        cacheNamespace: String = DEFAULT_CACHE_NAMESPACE,
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): TurnRouteDecision =
        classify(
            userMessage = userMessage,
            activeEntityNames = activeEntityNames,
            embedClassification = { texts ->
                embedClassificationBatched(adapter, texts)
            },
            cacheNamespace = cacheNamespace,
            embedBatchSize = adapter.model.maxBatchSize,
            onDiagnostic = onDiagnostic,
        )

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    suspend fun classify(
        userMessage: String,
        activeEntityNames: Set<String> = emptySet(),
        embedClassification: suspend (List<String>) -> List<List<Float>>,
        cacheNamespace: String = DEFAULT_CACHE_NAMESPACE,
        embedBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): TurnRouteDecision {
        val trimmed = userMessage.trim()
        if (RetrievalIntentGate.isBlankOrPunctuationOnly(trimmed)) {
            return TurnRouteDecision.skipped(reason = "blank_or_punctuation", suppressMemoryRetrieval = true)
        }
        val hasEntity = RetrievalIntentGate.hasActiveEntityMention(trimmed, activeEntityNames)
        if (!hasEntity && RetrievalIntentGate.isExactPureFiller(trimmed)) {
            return TurnRouteDecision.skipped(reason = "exact_pure_filler", suppressMemoryRetrieval = true)
        }

        val startedAt = System.nanoTime()
        val queryVector = embedClassification(listOf(trimmed)).firstOrNull()
        val queryNorm = queryVector?.let(::norm) ?: 0.0
        if (queryVector == null || queryVector.isEmpty() || queryNorm == 0.0) {
            return TurnRouteDecision.skipped(reason = "invalid_query_vector", suppressMemoryRetrieval = false)
        }

        val bank =
            ensurePrototypeBank(
                embedClassification = embedClassification,
                cacheNamespace = cacheNamespace,
                dimensions = queryVector.size,
                embedBatchSize = embedBatchSize.coerceAtLeast(1),
            ) ?: return TurnRouteDecision.skipped(reason = "prototype_embed_failed", suppressMemoryRetrieval = false)

        val sceneScores = LinkedHashMap<TurnSceneCategory, Double>(bank.sceneVectors.size)
        for ((scene, vectors) in bank.sceneVectors) {
            sceneScores[scene] = maxCosine(queryVector, queryNorm, vectors)
        }
        val rankedScenes =
            sceneScores.entries.sortedWith(compareByDescending<Map.Entry<TurnSceneCategory, Double>> { it.value }.thenBy { it.key.ordinal })
        val topEntry = rankedScenes.firstOrNull()
        val runnerUpScore = rankedScenes.getOrNull(1)?.value ?: 0.0
        val topScore = topEntry?.value ?: 0.0
        val margin = (topScore - runnerUpScore).coerceAtLeast(0.0)
        val resolvedScene =
            if (topEntry != null && topScore >= MIN_SCENE_CONFIDENCE && margin >= MIN_SCENE_MARGIN) {
                topEntry.key
            } else {
                TurnSceneCategory.NEUTRAL
            }

        val chitchatScore = maxCosine(queryVector, queryNorm, bank.chitchatVectors)
        val substantiveAnchor = maxCosine(queryVector, queryNorm, bank.substantiveVectors)
        val inquiryScore = sceneScores[TurnSceneCategory.MYSTERY_INQUIRY] ?: 0.0
        val substantiveScore = maxOf(substantiveAnchor, inquiryScore)
        val eligibleForSuppression =
            RetrievalIntentGate.isEligibleForSemanticFillerSuppression(trimmed, activeEntityNames)
        val suppressMemory =
            eligibleForSuppression &&
                chitchatScore >= CHITCHAT_SUPPRESS_MIN_SCORE &&
                (chitchatScore - substantiveScore) >= CHITCHAT_SUPPRESS_MIN_MARGIN

        val preferQa =
            !suppressMemory &&
                (
                    (
                        resolvedScene == TurnSceneCategory.MYSTERY_INQUIRY &&
                            topScore >= QA_UPGRADE_MIN_SCORE &&
                            margin >= QA_UPGRADE_MIN_MARGIN
                    ) ||
                        (
                            inquiryScore >= QA_STRONG_MIN_SCORE &&
                                (inquiryScore - chitchatScore) >= QA_CHITCHAT_MIN_MARGIN
                        )
                )

        val elapsedMs = ((System.nanoTime() - startedAt) / NANOS_PER_MILLI).coerceAtLeast(0L)
        val directive = portraitDirectiveFor(resolvedScene)
        val decision =
            TurnRouteDecision(
                scene = resolvedScene,
                confidence = topScore,
                margin = margin,
                suppressMemoryRetrieval = suppressMemory,
                preferQuestionAnswering = preferQa,
                portraitDirective = directive,
                scores = sceneScores,
                elapsedMs = elapsedMs,
                routeReason = if (resolvedScene == TurnSceneCategory.NEUTRAL) "below_threshold" else "classified",
            )
        runCatching {
            onDiagnostic(
                "turn.classification.routed",
                "scene=${decision.scene.wireName}; top=${topEntry?.key?.wireName ?: "none"}; " +
                    "conf=${"%.3f".format(Locale.ROOT, decision.confidence)}; " +
                    "margin=${"%.3f".format(Locale.ROOT, decision.margin)}; " +
                    "chitchat=${"%.3f".format(Locale.ROOT, chitchatScore)}; " +
                    "substantive=${"%.3f".format(Locale.ROOT, substantiveScore)}; " +
                    "suppressMem=${decision.suppressMemoryRetrieval}; qa=${decision.preferQuestionAnswering}; " +
                    "reason=${decision.routeReason}; elapsedMs=${decision.elapsedMs}",
            )
        }
        return decision
    }

    /**
     * Returns a gentle soft-gate score boost when [entry] declares a tag matching the routed
     * high-confidence scenario in its `comment`, `groupName`, or `keys`.
     */
    @Suppress("ReturnCount")
    fun worldbookScoreBoost(
        entry: WorldBookEntry,
        decision: TurnRouteDecision?,
    ): Double {
        if (decision == null ||
            decision.scene == TurnSceneCategory.NEUTRAL ||
            decision.confidence < WORLDBOOK_BOOST_MIN_CONFIDENCE
        ) {
            return 0.0
        }
        val tags = decision.scene.worldbookTags
        if (tags.isEmpty()) return 0.0
        val searchableHeader =
            buildString {
                append(entry.comment)
                append(' ')
                append(entry.groupName)
                for (key in entry.keys) {
                    append(' ')
                    append(key)
                }
            }.lowercase(Locale.ROOT)
        return if (tags.any { tag -> matchesWorldbookTag(searchableHeader, tag) }) WORLDBOOK_SCENE_BOOST else 0.0
    }

    @Suppress("ReturnCount")
    private fun matchesWorldbookTag(
        searchableHeader: String,
        tag: String,
    ): Boolean {
        val isAsciiTag = tag.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '_' }
        if (!isAsciiTag) return searchableHeader.contains(tag)
        var start = searchableHeader.indexOf(tag)
        while (start >= 0) {
            val end = start + tag.length
            val leftOk = start == 0 || !searchableHeader[start - 1].isAsciiWordChar()
            val rightOk = end == searchableHeader.length || !searchableHeader[end].isAsciiWordChar()
            if (leftOk && rightOk) return true
            start = searchableHeader.indexOf(tag, start + 1)
        }
        return false
    }

    private fun Char.isAsciiWordChar(): Boolean = this in 'a'..'z' || this in '0'..'9' || this == '_'

    internal fun portraitDirectiveFor(scene: TurnSceneCategory): TurnPortraitDirective? =
        when (scene) {
            TurnSceneCategory.NEUTRAL -> null
            TurnSceneCategory.INTIMATE_AFFECTION ->
                TurnPortraitDirective(
                    blushLevel = INTIMATE_BLUSH_LEVEL,
                    intimateBreath = true,
                    action = ChatPortraitAction.SHY_FIDGET,
                )
            TurnSceneCategory.COMBAT_TENSION ->
                TurnPortraitDirective(
                    blushLevel = 0f,
                    intimateBreath = false,
                    action = ChatPortraitAction.STARTLE_JUMP,
                )
            TurnSceneCategory.HUMOR_PLAYFUL ->
                TurnPortraitDirective(
                    blushLevel = PLAYFUL_BLUSH_LEVEL,
                    intimateBreath = false,
                    action = ChatPortraitAction.HAPPY_HOP,
                )
            TurnSceneCategory.EMOTIONAL_COMFORT ->
                TurnPortraitDirective(
                    blushLevel = COMFORT_BLUSH_LEVEL,
                    intimateBreath = false,
                    action = ChatPortraitAction.NOD_BOW,
                )
            TurnSceneCategory.DAILY_SLICE_OF_LIFE,
            TurnSceneCategory.MYSTERY_INQUIRY,
            ->
                TurnPortraitDirective(
                    blushLevel = 0f,
                    intimateBreath = false,
                    action = ChatPortraitAction.NONE,
                )
        }

    @Suppress("ReturnCount")
    private suspend fun ensurePrototypeBank(
        embedClassification: suspend (List<String>) -> List<List<Float>>,
        cacheNamespace: String,
        dimensions: Int,
        embedBatchSize: Int,
    ): PrototypeBank? {
        val cacheKey = "$cacheNamespace|$dimensions"
        prototypeCache[cacheKey]?.takeIf { it.dimensions == dimensions }?.let { return it }

        val allTexts = PROTOTYPE_SPECS.map(PrototypeSpec::text)
        val embedded = ArrayList<List<Float>>(allTexts.size)
        var offset = 0
        while (offset < allTexts.size) {
            val end = minOf(offset + embedBatchSize, allTexts.size)
            val batchVectors = embedClassification(allTexts.subList(offset, end))
            if (batchVectors.size != end - offset) return null
            embedded += batchVectors
            offset = end
        }
        if (embedded.any { it.size != dimensions }) return null

        val byScene = LinkedHashMap<TurnSceneCategory, MutableList<List<Float>>>()
        val chitchat = mutableListOf<List<Float>>()
        val substantive = mutableListOf<List<Float>>()
        PROTOTYPE_SPECS.forEachIndexed { index, spec ->
            val vecCopy = embedded[index].toFloatArray().asList()
            when {
                spec.scene != null -> byScene.getOrPut(spec.scene) { mutableListOf() }.add(vecCopy)
                spec.key == KEY_CHITCHAT -> chitchat += vecCopy
                spec.key == KEY_SUBSTANTIVE -> substantive += vecCopy
            }
        }
        val bank =
            PrototypeBank(
                dimensions = dimensions,
                sceneVectors = byScene,
                chitchatVectors = chitchat,
                substantiveVectors = substantive,
            )
        if (prototypeCache.size >= MAX_CACHED_PROFILES) {
            prototypeCache.clear()
        }
        prototypeCache[cacheKey] = bank
        return bank
    }

    private suspend fun embedClassificationBatched(
        adapter: EmbeddingGemma2RuntimeAdapter,
        texts: List<String>,
    ): List<List<Float>> {
        if (texts.isEmpty()) return emptyList()
        val batchSize = adapter.model.maxBatchSize.coerceAtLeast(1)
        val result = ArrayList<List<Float>>(texts.size)
        var offset = 0
        while (offset < texts.size) {
            val end = minOf(offset + batchSize, texts.size)
            result += adapter.embedByTask(texts.subList(offset, end), EmbeddingTaskType.CLASSIFICATION).vectors
            offset = end
        }
        return result
    }

    private fun maxCosine(
        query: List<Float>,
        queryNorm: Double,
        candidates: List<List<Float>>,
    ): Double {
        var best = 0.0
        for (candidate in candidates) {
            val score = cosine(query, candidate, queryNorm)
            if (score > best) best = score
        }
        return best
    }

    private fun norm(vector: List<Float>): Double {
        var squared = 0.0
        for (value in vector) squared += value.toDouble() * value.toDouble()
        return sqrt(squared)
    }

    private fun cosine(
        left: List<Float>,
        right: List<Float>,
        leftNorm: Double,
    ): Double {
        if (left.size != right.size) return 0.0
        var dot = 0.0
        var rightSquared = 0.0
        for (index in left.indices) {
            val a = left[index].toDouble()
            val b = right[index].toDouble()
            dot += a * b
            rightSquared += b * b
        }
        val rightNorm = sqrt(rightSquared)
        return if (rightNorm == 0.0) 0.0 else (dot / (leftNorm * rightNorm)).coerceIn(-1.0, 1.0)
    }
}
