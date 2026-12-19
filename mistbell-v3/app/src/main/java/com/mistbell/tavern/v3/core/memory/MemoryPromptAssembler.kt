@file:Suppress("LongMethod", "LoopWithTooManyJumpStatements", "ReturnCount")

package com.mistbell.tavern.v3.core.memory

import java.text.Normalizer
import java.util.Locale

enum class MemoryPromptTier {
    PINNED_CORE,
    DYNAMIC_RETRIEVED,
    GRAPH_EXPANDED,
}

data class MemoryPromptLine(
    val recordId: String,
    val text: String,
    val tier: MemoryPromptTier,
    val timeTag: String? = null,
) {
    fun render(): String = if (timeTag.isNullOrBlank()) "- $text" else "- $timeTag $text"
}

/** Pinned core selection returned before dynamic RAG so RAG can exclude already-pinned IDs. */
data class PinnedCoreSelection(
    val lines: List<MemoryPromptLine>,
    val excludedRecordIds: Set<String>,
)

data class AssembledMemoryPrompt(
    val pinnedCore: List<MemoryPromptLine>,
    val dynamicRetrieved: List<MemoryPromptLine>,
    val graphExpanded: List<MemoryPromptLine>,
    val formattedPromptBlock: String,
) {
    val isEmpty: Boolean
        get() = pinnedCore.isEmpty() && dynamicRetrieved.isEmpty() && graphExpanded.isEmpty()
}

/**
 * Two-tier + 1-hop graph memory prompt assembler:
 * 1. **Pinned Core**: always injects high-salience identity/boundary/promise facts and `MANUAL`
 *    user edits so character persona never breaks when a turn has low lexical overlap.
 * 2. **Dynamic Retrieved**: fills remaining slots with RAG results (deduplicated against pinned IDs)
 *    tagged with concise relative time markers (`[刚刚]` / `[3天前]` / `[早期]`).
 * 3. **Zero-cost 1-Hop Entity Graph Expansion**: bridges from retrieved facts' objects/named entities
 *    into linked triples in [EffectiveMemory] (e.g. `艾琳 has_item: 霜刃短剑` -> `霜刃短剑 origin: ...`)
 *    with zero extra LLM or embedding calls.
 */
@Suppress("TooManyFunctions")
object MemoryPromptAssembler {
    const val DEFAULT_MAX_PINNED_COUNT = 6
    const val DEFAULT_MAX_PINNED_CHARS = 300
    const val DEFAULT_MAX_GRAPH_COUNT = 2
    const val DEFAULT_MAX_GRAPH_CHARS = 200
    const val DEFAULT_MAX_TOTAL_CHARS = 1_800

    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 24 * HOUR_MS
    private const val WEEK_DAYS = 7L
    private const val MONTH_DAYS = 30L
    private const val MIN_GRAPH_ENTITY_CHARS = 2

    private val CORE_PINNED_PREDICATES =
        setOf("name", "role", "boundary", "promised", "姓名", "名字", "身份", "边界", "承诺")

    /** Generic subjects/pronouns excluded from 1-hop expansion so it stays high-precision. */
    private val GENERIC_GRAPH_ENTITIES =
        setOf(
            "user", "assistant", "player", "character", "narrator", "system",
            "用户", "玩家", "助手", "角色", "主角", "我", "你", "他", "她", "它", "我们", "你们", "他们",
        )

    /**
     * Step 1: Select pinned core memories before running vector retrieval, then pass
     * [PinnedCoreSelection.excludedRecordIds] to [VectorMemoryContextService.retrieveForQuery].
     */
    fun selectPinnedCore(
        activeMemories: List<EffectiveMemory>,
        nowEpochMillis: Long = System.currentTimeMillis(),
        maxPinnedCount: Int = DEFAULT_MAX_PINNED_COUNT,
        maxPinnedChars: Int = DEFAULT_MAX_PINNED_CHARS,
    ): PinnedCoreSelection {
        if (activeMemories.isEmpty() || maxPinnedCount <= 0 || maxPinnedChars <= 0) {
            return PinnedCoreSelection(emptyList(), emptySet())
        }
        val candidates =
            activeMemories
                .asSequence()
                .filter { entry ->
                    entry.isCurrent &&
                        (
                            entry.origin == MemoryOrigin.MANUAL ||
                                normalize(entry.predicate) in CORE_PINNED_PREDICATES
                        )
                }
                .sortedWith(
                    compareByDescending<EffectiveMemory> { it.origin == MemoryOrigin.MANUAL }
                        .thenByDescending { MemorySalienceScorer.score(it, nowEpochMillis) }
                        .thenBy { it.factId },
                )

        val lines = mutableListOf<MemoryPromptLine>()
        val excludedIds = LinkedHashSet<String>()
        val seenTexts = HashSet<String>()
        var usedChars = 0
        for (entry in candidates) {
            if (lines.size >= maxPinnedCount) break
            val text = entry.displayText.trim()
            if (text.isEmpty() || usedChars + text.length > maxPinnedChars) continue
            if (!seenTexts.add(normalize(text))) continue
            val recordId = MemoryProjection.factRecordId(entry.factId)
            lines += MemoryPromptLine(recordId = recordId, text = text, tier = MemoryPromptTier.PINNED_CORE)
            excludedIds += recordId
            usedChars += text.length
        }
        return PinnedCoreSelection(lines, excludedIds)
    }

    /**
     * Step 2: Combine pinned core, dynamic RAG hits, and 1-hop graph neighbors into a bounded,
     * time-tagged prompt block ready for chat system-prompt injection.
     */
    @Suppress("LongMethod", "LongParameterList")
    fun assemble(
        activeMemories: List<EffectiveMemory>,
        pinnedCore: PinnedCoreSelection,
        retrievedMemories: List<RetrievedMemory>,
        queryEntities: Set<String> = emptySet(),
        nowEpochMillis: Long = System.currentTimeMillis(),
        maxGraphCount: Int = DEFAULT_MAX_GRAPH_COUNT,
        maxGraphChars: Int = DEFAULT_MAX_GRAPH_CHARS,
        maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
    ): AssembledMemoryPrompt {
        val currentMemories = activeMemories.filter(EffectiveMemory::isCurrent)
        val memoryByRecordId =
            currentMemories.associateBy { MemoryProjection.factRecordId(it.factId) }

        val seenRecordIds = LinkedHashSet<String>(pinnedCore.excludedRecordIds)
        val seenTexts = pinnedCore.lines.mapTo(HashSet()) { normalize(it.text) }
        val dynamicLines = mutableListOf<MemoryPromptLine>()
        for (hit in retrievedMemories) {
            if (!seenRecordIds.add(hit.id)) continue
            val cleanText = hit.text.trim()
            if (cleanText.isEmpty() || !seenTexts.add(normalize(cleanText))) continue
            val memory = memoryByRecordId[hit.id]
            val timeTag =
                memory?.let {
                    formatRelativeTimeTag(it.updatedAtEpochMillis ?: it.observedAtEpochMillis, nowEpochMillis)
                }
            dynamicLines +=
                MemoryPromptLine(
                    recordId = hit.id,
                    text = cleanText,
                    tier = MemoryPromptTier.DYNAMIC_RETRIEVED,
                    timeTag = timeTag,
                )
        }

        val graphLines =
            expandOneHopGraph(
                currentMemories = currentMemories,
                memoryByRecordId = memoryByRecordId,
                dynamicLines = dynamicLines,
                queryEntities = queryEntities,
                alreadySelectedIds = seenRecordIds,
                seenTexts = seenTexts,
                nowEpochMillis = nowEpochMillis,
                maxGraphCount = maxGraphCount,
                maxGraphChars = maxGraphChars,
            )

        return formatBlock(pinnedCore.lines, dynamicLines, graphLines, maxTotalChars)
    }

    /** Formats a compact Chinese relative time label for episodic clarity. */
    fun formatRelativeTimeTag(
        timestampEpochMillis: Long,
        nowEpochMillis: Long,
    ): String? {
        if (timestampEpochMillis <= 0L || nowEpochMillis <= 0L || timestampEpochMillis > nowEpochMillis) return null
        val ageMs = nowEpochMillis - timestampEpochMillis
        val ageDays = ageMs / DAY_MS
        return when {
            ageMs < HOUR_MS -> "[刚刚]"
            ageDays < 1L -> "[今日]"
            ageDays < WEEK_DAYS -> "[${ageDays}天前]"
            ageDays < MONTH_DAYS -> "[${ageDays / WEEK_DAYS}周前]"
            else -> "[早期]"
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList", "NestedBlockDepth")
    private fun expandOneHopGraph(
        currentMemories: List<EffectiveMemory>,
        memoryByRecordId: Map<String, EffectiveMemory>,
        dynamicLines: List<MemoryPromptLine>,
        queryEntities: Set<String>,
        alreadySelectedIds: Set<String>,
        seenTexts: MutableSet<String>,
        nowEpochMillis: Long,
        maxGraphCount: Int,
        maxGraphChars: Int,
    ): List<MemoryPromptLine> {
        if (maxGraphCount <= 0 || maxGraphChars <= 0 || currentMemories.isEmpty()) return emptyList()

        // Collect specific non-generic entities from retrieved facts' values/subjects and query entities.
        val seedEntities = LinkedHashSet<String>()
        for (entity in queryEntities) {
            val norm = normalize(entity)
            if (isSpecificEntity(norm)) seedEntities += norm
        }
        for (line in dynamicLines) {
            val fact = memoryByRecordId[line.recordId] ?: continue
            val normValue = normalize(fact.value)
            if (isSpecificEntity(normValue)) seedEntities += normValue
            val normSubject = normalize(fact.subject)
            if (isSpecificEntity(normSubject)) seedEntities += normSubject
        }
        if (seedEntities.isEmpty()) return emptyList()

        val candidates =
            currentMemories
                .asSequence()
                .filter { entry ->
                    MemoryProjection.factRecordId(entry.factId) !in alreadySelectedIds
                }
                .mapNotNull { entry ->
                    val subjectNorm = normalize(entry.subject)
                    val valueNorm = normalize(entry.value)
                    val hopPriority =
                        when {
                            // Strongest 1-hop: a retrieved fact's object/entity IS this fact's subject.
                            isSpecificEntity(subjectNorm) &&
                                seedEntities.any { seed -> subjectNorm == seed || seed.contains(subjectNorm) } -> 2.0
                            // Secondary 1-hop: another fact explicitly mentions a specific retrieved entity.
                            seedEntities.any { seed ->
                                seed.length >= MIN_GRAPH_ENTITY_CHARS &&
                                    (valueNorm.contains(seed) || subjectNorm.contains(seed))
                            } -> 1.0
                            else -> 0.0
                        }
                    if (hopPriority > 0.0) {
                        val score = hopPriority * 2.0 + MemorySalienceScorer.score(entry, nowEpochMillis)
                        entry to score
                    } else {
                        null
                    }
                }
                .sortedWith(compareByDescending<Pair<EffectiveMemory, Double>> { it.second }.thenBy { it.first.factId })

        val result = mutableListOf<MemoryPromptLine>()
        var usedChars = 0
        for ((entry, _) in candidates) {
            if (result.size >= maxGraphCount) break
            val text = entry.displayText.trim()
            if (text.isEmpty() || usedChars + text.length > maxGraphChars) continue
            if (!seenTexts.add(normalize(text))) continue
            val timeTag =
                formatRelativeTimeTag(entry.updatedAtEpochMillis ?: entry.observedAtEpochMillis, nowEpochMillis)
            result +=
                MemoryPromptLine(
                    recordId = MemoryProjection.factRecordId(entry.factId),
                    text = text,
                    tier = MemoryPromptTier.GRAPH_EXPANDED,
                    timeTag = timeTag,
                )
            usedChars += text.length
        }
        return result
    }

    private fun formatBlock(
        pinned: List<MemoryPromptLine>,
        dynamic: List<MemoryPromptLine>,
        graph: List<MemoryPromptLine>,
        maxTotalChars: Int,
    ): AssembledMemoryPrompt {
        val builder = StringBuilder()

        fun appendSection(
            title: String,
            lines: List<MemoryPromptLine>,
        ): List<MemoryPromptLine> {
            if (lines.isEmpty()) return emptyList()
            val header = if (builder.isEmpty()) "$title\n" else "\n\n$title\n"
            if (builder.length + header.length >= maxTotalChars) return emptyList()
            val written = mutableListOf<MemoryPromptLine>()
            for (line in lines) {
                val rendered = line.render()
                val prefix = if (written.isEmpty()) header else "\n"
                if (builder.length + prefix.length + rendered.length > maxTotalChars) break
                builder.append(prefix).append(rendered)
                written += line
            }
            return written
        }

        val writtenPinned = appendSection("[核心记忆]", pinned)
        val writtenDynamic = appendSection("[相关回忆]", dynamic)
        val writtenGraph = appendSection("[关联线索]", graph)
        return AssembledMemoryPrompt(
            pinnedCore = writtenPinned,
            dynamicRetrieved = writtenDynamic,
            graphExpanded = writtenGraph,
            formattedPromptBlock = builder.toString().trimEnd(),
        )
    }

    private fun isSpecificEntity(normalized: String): Boolean =
        normalized.length >= MIN_GRAPH_ENTITY_CHARS && normalized !in GENERIC_GRAPH_ENTITIES

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
}
