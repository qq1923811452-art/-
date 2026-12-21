package com.mistbell.tavern.v3.core.memory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * Shared two-stage Chinese + English polarity detector used by consolidation and semantic
 * deduplication. Masks common benign Chinese compounds containing characters like 不/没/无/非/未/别
 * before checking negation markers, and avoids bare single-character matches for 非/别/未 so phrases
 * such as "未婚妻/出没/不锈钢/无花果/特别" are never misclassified as negative statements.
 */
object MemoryPolarityDetector {
    private val BENIGN_CHINESE_COMPOUNDS =
        Regex(
            "(?:" +
                "不错|不仅|不只|不止|不同|不得了|不断|不久|不如|不愧|不凡|不俗|不赖|不朽|不屈|不懈|" +
                "不舍|不绝|不息|不时|不妨|不料|不经意|不由得|不由自主|不知不觉|不可思议|不可多得|" +
                "不计其数|不胜枚举|不可或缺|不约而同|不言而喻|不假思索|不亦乐乎|不二|不菲|不列颠|" +
                "不锈钢|不动产|不死鸟|不死族|不夜城|不老泉|不周山|不毛之地|不停|不然|不过|" +
                "忍不住|情不自禁|迫不及待|美不胜收|爱不释手|赞不绝口|乐此不疲|数不胜数|毫无疑问|" +
                "神出鬼没|全军覆没|出没|淹没|沉没|没收|吞没|埋没|隐没|覆没|湮没|没落|没顶|" +
                "没问题|没错|没事|没关系|没说的|没得说|没话说|没准儿|没准|" +
                "无所谓|无数|无限|无比|无疑|无妨|无愧|无敌|无双|无价|无垠|无尽|无边|无暇|无私|" +
                "无微不至|无懈可击|无与伦比|无忧无虑|无拘无束|无话不说|无所不能|无所畏惧|无坚不摧|" +
                "无花果|无名指|无名|无论|无奈|无辜|无意中|无极|无常|" +
                "菲律宾|南非|非洲|是非|非遗|莫非|除非|" +
                "非常|非凡|非同一般|非同小可|非比寻常|非但|" +
                "未婚妻|未婚夫|未来|未央|未时|未雨绸缪|" +
                "别担心|别着急|别紧张|别介意|别客气|别见怪|" +
                "天壤之别|特别|别人|区别|类别|级别|性别|分别|告别|离别|送别|道别|辨别|识别|鉴别|" +
                "派别|国别|组别|个别|久别|永别|诀别|辞别|挥别|话别|别致|别具|别出心裁|别开生面|" +
                "别有洞天|别墅|别院|别馆|别针|别名|别号|别称|别离|别后|别处|别家|别样|" +
                "勿忘我|莫名|莫大|莫逆|莫测|莫过于|莫属" +
                ")",
        )

    private val NEGATION_PATTERN =
        Regex(
            "(?:不再|并不|并非|绝非|决非|非法|非卖品|非自愿|非人类|非本人|非公开|" +
                "从不|绝不|决不|毫不|很不|不太|不够|不能|不会|不想|不要|不用|不必|不可|" +
                "不敢|不愿|不肯|不曾|不是|没有|没能|未曾|未能|尚未|从未|还未|仍未|暂未|" +
                "未完成|未实现|未解决|未决定|未确认|未通过|未收到|未到达|未出发|未开放|" +
                "未满|未见|未闻|未得|未果|未成|未婚|" +
                "毫无|绝无|无法|无权|无意|无需|请勿|切勿|别再|" +
                "讨厌|厌恶|反感|拒绝|禁止|忌讳|过敏|排斥|反对|放弃|取消|停止|失去|遗失|丢失|弄丢|丢了|丢弃|" +
                "(?:^|[\\s,，;；。！？!?:：])别|" +
                "不|没|无|勿|" +
                "\\b(?:not|no|never|none|neither|nor|without|dislike|hate|avoid|refuse|forbid|forbidden|" +
                "prohibit|don't|doesn't|didn't|won't|wouldn't|can't|cannot|couldn't|shouldn't|" +
                "isn't|aren't|wasn't|weren't|haven't|hasn't|hadn't)\\b)",
            RegexOption.IGNORE_CASE,
        )

    fun hasNegation(value: String): Boolean {
        val normalized = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        val masked = BENIGN_CHINESE_COMPOUNDS.replace(normalized, " ")
        return NEGATION_PATTERN.containsMatchIn(masked)
    }
}

/**
 * Deterministic salience scoring without changing the persisted binary ledger format.
 *
 * Prioritizes durable identity/boundary facts and manually curated entries over transient
 * episodic notes while applying gentle recency decay for tie-breaking.
 */
object MemorySalienceScorer {
    private const val MILLIS_PER_DAY = 86_400_000.0
    private const val RECENCY_HALF_LIFE_DAYS = 14.0
    private const val MANUAL_BOOST = 1.5
    private const val TIER_CORE = 3.0
    private const val TIER_DURABLE = 2.0
    private const val TIER_CUSTOM = 1.5
    private const val TIER_EPISODIC = 1.0
    const val DEFAULT_CONTEXT_FACT_LIMIT = 40
    const val DEFAULT_MAX_LINE_CHARS = 360

    private val CORE_PREDICATES =
        setOf("name", "role", "boundary", "promised", "姓名", "名字", "身份", "边界", "承诺")
    private val DURABLE_PREDICATES =
        setOf(
            "location", "likes", "prefers", "has_item", "owns", "skill", "ability", "goal", "trait",
            "地点", "位置", "喜欢", "偏好", "持有", "拥有", "技能", "目标", "特征",
        )
    private val EPISODIC_PREDICATES =
        setOf("event", "experienced", "visited", "told_user", "note", "事件", "经历", "去过", "备注")

    fun score(
        memory: EffectiveMemory,
        nowEpochMillis: Long,
    ): Double {
        val predicateWeight =
            when (normalize(memory.predicate)) {
                in CORE_PREDICATES -> TIER_CORE
                in DURABLE_PREDICATES -> TIER_DURABLE
                in EPISODIC_PREDICATES -> TIER_EPISODIC
                else -> TIER_CUSTOM
            }
        val manualBoost = if (memory.origin == MemoryOrigin.MANUAL) MANUAL_BOOST else 0.0
        val effectiveTime = memory.updatedAtEpochMillis ?: memory.observedAtEpochMillis
        val ageDays = ((nowEpochMillis - effectiveTime).coerceAtLeast(0L)).toDouble() / MILLIS_PER_DAY
        val recencyBoost = 1.0 / (1.0 + ageDays / RECENCY_HALF_LIFE_DAYS)
        return predicateWeight + manualBoost + recencyBoost
    }

    /** Selects the top-K active facts formatted as compact context lines for extraction prompts. */
    fun selectExtractionContextFacts(
        memories: List<EffectiveMemory>,
        nowEpochMillis: Long,
        limit: Int = DEFAULT_CONTEXT_FACT_LIMIT,
        maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): List<String> {
        if (memories.isEmpty() || limit <= 0) return emptyList()
        return memories
            .asSequence()
            .filter(EffectiveMemory::isCurrent)
            .sortedWith(
                compareByDescending<EffectiveMemory> { score(it, nowEpochMillis) }
                    .thenByDescending { it.updatedAtEpochMillis ?: it.observedAtEpochMillis }
                    .thenBy { it.factId },
            )
            .take(limit)
            .map { entry -> safeTruncate(entry.displayText.replace('\r', ' ').replace('\n', ' ').trim(), maxLineChars) }
            .filter(String::isNotBlank)
            .toList()
    }

    @Suppress("ReturnCount")
    private fun safeTruncate(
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

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
}

/** One subject + additive-predicate category that has accumulated enough fragments to consolidate. */
data class ConsolidationCandidateGroup(
    val subject: String,
    val canonicalPredicate: String,
    val facts: List<EffectiveMemory>,
)

data class ConsolidationReport(
    val totalCurrentFacts: Int,
    val candidates: List<ConsolidationCandidateGroup>,
) {
    val recommended: Boolean get() = candidates.isNotEmpty()
}

/** Validated consolidation diff applied atomically to [TemporalFactLedger]. */
data class ConsolidationPlan(
    val retractFactIds: Set<String>,
    val mergedObservations: List<TemporalFactObservation> = emptyList(),
)

/**
 * Pure consolidation analyzer and local/LLM compaction reducer.
 *
 * Manual user edits ([MemoryOrigin.MANUAL]) are always excluded from automatic retraction so
 * background consolidation can never discard or rewrite a user's curated memory.
 */
object MemoryFactConsolidator {
    const val DEFAULT_FRAGMENT_THRESHOLD = 12
    const val MAX_FACTS_PER_LLM_GROUP = 40
    private const val CONSOLIDATED_SOURCE_PREFIX = "consolidated:"
    private const val CONSOLIDATED_HASH_CHARS = 16

    private val CONSOLIDATABLE_GROUPS =
        mapOf(
            "event" to "event",
            "experienced" to "event",
            "事件" to "event",
            "经历" to "event",
            "note" to "note",
            "told_user" to "note",
            "备注" to "note",
            "trait" to "trait",
            "特征" to "trait",
            "has_item" to "has_item",
            "owns" to "has_item",
            "持有" to "has_item",
            "拥有" to "has_item",
            "skill" to "skill",
            "ability" to "skill",
            "技能" to "skill",
            "visited" to "visited",
            "去过" to "visited",
            "goal" to "goal",
            "目标" to "goal",
        )

    private val LOCAL_DEDUP_GROUPS =
        CONSOLIDATABLE_GROUPS +
            mapOf(
                "likes" to "likes",
                "prefers" to "likes",
                "enjoys" to "likes",
                "loves" to "likes",
                "favors" to "likes",
                "favorite" to "likes",
                "喜欢" to "likes",
                "偏好" to "likes",
                "爱" to "likes",
                "热爱" to "likes",
                "promised" to "promised",
                "承诺" to "promised",
                "boundary" to "boundary",
                "边界" to "boundary",
            )

    fun canonicalConsolidatableGroup(predicate: String): String? = CONSOLIDATABLE_GROUPS[normalize(predicate)]

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val TRAILING_PUNCT_REGEX = Regex("[。．.！!？?，,；;、]+$")

    /** Identifies subjects whose automatic additive facts exceed [fragmentThreshold]. */
    fun analyze(
        memories: List<EffectiveMemory>,
        fragmentThreshold: Int = DEFAULT_FRAGMENT_THRESHOLD,
    ): ConsolidationReport {
        require(fragmentThreshold >= 2) { "Consolidation fragment threshold must be at least 2." }
        val current = memories.filter(EffectiveMemory::isCurrent)
        val grouped =
            current
                .filter { it.origin == MemoryOrigin.AUTOMATIC }
                .mapNotNull { entry ->
                    val canonicalPredicate = CONSOLIDATABLE_GROUPS[normalize(entry.predicate)] ?: return@mapNotNull null
                    (normalize(entry.subject) to canonicalPredicate) to entry
                }
                .groupBy({ it.first }, { it.second })

        val candidates =
            grouped.entries
                .filter { (_, groupFacts) -> groupFacts.size >= fragmentThreshold }
                .sortedByDescending { (_, groupFacts) -> groupFacts.size }
                .map { (logicalKey, groupFacts) ->
                    val canonicalPredicate = logicalKey.second
                    val sortedFacts =
                        groupFacts.sortedWith(
                            compareBy<EffectiveMemory> { it.observedAtEpochMillis }.thenBy { it.factId },
                        )
                    ConsolidationCandidateGroup(
                        subject = sortedFacts.last().subject,
                        canonicalPredicate = canonicalPredicate,
                        facts = sortedFacts.take(MAX_FACTS_PER_LLM_GROUP),
                    )
                }
        return ConsolidationReport(totalCurrentFacts = current.size, candidates = candidates)
    }

    /**
     * Zero-API local cleanup: closes ONLY strict canonical duplicates (including cross-synonym
     * predicates such as `owns: 银钥匙` vs `has_item: 银钥匙。`) within each
     * `(subject, consolidatableGroup)` bucket in O(N log N) time.
     *
     * Bare substring subsumption (`short in long`) is intentionally disabled because it destroys
     * semantically distinct facts (e.g. "爱吃苹果" vs "爱吃苹果派", "用Java" vs "以前用Java现在转Kotlin").
     * Near-duplicate/overlapping fragments are left for semantic/LLM consolidation.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun planLocalDeduplication(
        facts: List<TemporalMemoryFact>,
        overrides: List<MemoryOverride>,
        conversationId: String,
    ): ConsolidationPlan {
        if (facts.size < 2) return ConsolidationPlan(emptySet())
        val scopeFactIds =
            facts
                .asSequence()
                .filter { it.conversationId == conversationId }
                .mapTo(HashSet(facts.size), TemporalMemoryFact::id)
        if (scopeFactIds.size < 2) return ConsolidationPlan(emptySet())

        val effective = EffectiveMemoryResolver.resolve(facts, overrides)
        val activeAutomatic =
            effective.filter { entry ->
                entry.isCurrent &&
                    entry.origin == MemoryOrigin.AUTOMATIC &&
                    entry.factId in scopeFactIds
            }
        if (activeAutomatic.isEmpty()) return ConsolidationPlan(emptySet())

        val activeManualKeys =
            effective
                .asSequence()
                .filter { it.isCurrent && it.origin == MemoryOrigin.MANUAL && it.factId in scopeFactIds }
                .mapNotNull { entry ->
                    val group = LOCAL_DEDUP_GROUPS[normalize(entry.predicate)] ?: return@mapNotNull null
                    Triple(normalize(entry.subject), group, canonicalValue(entry.value))
                }
                .toHashSet()
        if (activeAutomatic.size < 2 && activeManualKeys.isEmpty()) return ConsolidationPlan(emptySet())

        val retractIds = LinkedHashSet<String>()
        val buckets =
            activeAutomatic
                .mapNotNull { entry ->
                    val group = LOCAL_DEDUP_GROUPS[normalize(entry.predicate)] ?: return@mapNotNull null
                    (normalize(entry.subject) to group) to entry
                }
                .groupBy({ it.first }, { it.second })

        for ((bucketKey, entries) in buckets) {
            if (entries.size < 2 && activeManualKeys.isEmpty()) continue
            val ordered =
                entries.sortedWith(
                    compareByDescending<EffectiveMemory> { it.value.trim().length }
                        .thenByDescending { it.observedAtEpochMillis }
                        .thenBy { it.factId },
                )
            val seenCanonicalValues = HashSet<String>(ordered.size)
            for (candidate in ordered) {
                val canonical = canonicalValue(candidate.value)
                if (canonical.isEmpty()) continue
                val coveredByManual = Triple(bucketKey.first, bucketKey.second, canonical) in activeManualKeys
                if (coveredByManual || !seenCanonicalValues.add(canonical)) {
                    retractIds += candidate.factId
                }
            }
        }
        return ConsolidationPlan(retractFactIds = retractIds)
    }

    /**
     * Applies [plan] atomically to [existingFacts] with three safety guarantees:
     * 1. **Manual-edit protection**: manually curated facts are never retracted.
     * 2. **Keep-in-Place + Consolidation-Namespaced ID**: if a merged observation matches an
     *    existing retractable source fact, that source fact stays active in-place; if a new
     *    synthesized observation would collide with any historical 2P-Set tombstone ID in
     *    `existingFacts`, its `sourceTurnId` is re-namespaced under `consolidated:` so `apply()`
     *    can never silently drop it after retraction.
     * 3. **Write-First + Invariant Guard**: new merged facts are applied before source facts are
     *    retracted, and the resulting ledger is verified to contain an active representation of
     *    every merged observation before committing; otherwise [existingFacts] is returned unchanged.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    fun applyConsolidationPlan(
        existingFacts: List<TemporalMemoryFact>,
        overrides: List<MemoryOverride>,
        conversationId: String,
        plan: ConsolidationPlan,
        appliedAtEpochMillis: Long,
        requireAllRetractsActive: Boolean = false,
    ): List<TemporalMemoryFact> {
        require(conversationId.isNotBlank()) { "Conversation ID must not be blank." }
        require(appliedAtEpochMillis >= 0L) { "Consolidation timestamp must not be negative." }
        if (plan.retractFactIds.isEmpty() && plan.mergedObservations.isEmpty()) return existingFacts
        // Consolidation only operates on additive facts; reject plans attempting to emit
        // single-valued predicates that could supersede unrelated active/manual facts.
        if (plan.mergedObservations.any { !TemporalFactLedger.isAdditivePredicate(it.predicate) }) {
            return existingFacts
        }

        val manualFactIds =
            EffectiveMemoryResolver.resolve(existingFacts, overrides)
                .filter { it.origin == MemoryOrigin.MANUAL }
                .mapTo(HashSet(), EffectiveMemory::factId)

        if (requireAllRetractsActive && plan.retractFactIds.isNotEmpty()) {
            val activeAutomaticIds =
                existingFacts
                    .asSequence()
                    .filter { it.conversationId == conversationId && it.isCurrent && it.id !in manualFactIds }
                    .mapTo(HashSet()) { it.id }
            // CAS guard: abort cleanly if any source fact was deleted, rolled back, or manually edited
            // while the asynchronous LLM consolidation call was in flight.
            if (!plan.retractFactIds.all { it in activeAutomaticIds }) {
                return existingFacts
            }
        }

        val safeRetractIds = (plan.retractFactIds - manualFactIds).toMutableSet()

        val retractableFacts =
            existingFacts.filter { fact ->
                fact.conversationId == conversationId && fact.isCurrent && fact.id in safeRetractIds
            }
        val allExistingIds = existingFacts.mapTo(HashSet(existingFacts.size), TemporalMemoryFact::id)
        val keptInPlaceIds = HashSet<String>()
        val reservedMergedIds = HashSet<String>(plan.mergedObservations.size)
        val observationsToInsert = ArrayList<TemporalFactObservation>(plan.mergedObservations.size)

        for (rawObs in plan.mergedObservations) {
            val obsKey = normalizedTriple(rawObs.subject, rawObs.predicate, rawObs.value)
            val matchingSource =
                retractableFacts.firstOrNull { source ->
                    source.id !in keptInPlaceIds &&
                        source.conversationId == rawObs.conversationId &&
                        normalizedTriple(source.subject, source.predicate, source.value) == obsKey
                }
            if (matchingSource != null) {
                // Keep-in-Place: avoid retracting + re-inserting an identical fact (which triggers
                // 2P-Set tombstone collisions and discards original turn provenance).
                keptInPlaceIds += matchingSource.id
                safeRetractIds.remove(matchingSource.id)
                continue
            }

            val collisionSafeObs =
                ensureFreshObservationId(
                    observation = rawObs,
                    retractIds = safeRetractIds,
                    blockedIds = allExistingIds + reservedMergedIds,
                )
            reservedMergedIds += TemporalFactLedger.stableId(collisionSafeObs)
            observationsToInsert += collisionSafeObs
        }

        if (safeRetractIds.isEmpty() && observationsToInsert.isEmpty()) return existingFacts

        // Write-First: apply new consolidated observations before closing replaced sources.
        val afterInsert =
            if (observationsToInsert.isEmpty()) {
                existingFacts
            } else {
                TemporalFactLedger.apply(existingFacts, observationsToInsert)
            }
        val candidateResult =
            if (safeRetractIds.isEmpty()) {
                afterInsert
            } else {
                TemporalFactLedger.retractByIds(
                    existing = afterInsert,
                    conversationId = conversationId,
                    factIds = safeRetractIds,
                    retractedAtEpochMillis = appliedAtEpochMillis,
                )
            }

        // Invariant guard: every merged observation (kept-in-place or newly inserted) must remain
        // represented by an active fact after compaction; otherwise abort safely with zero loss.
        val activeNormalizedKeys =
            candidateResult
                .asSequence()
                .filter { it.conversationId == conversationId && it.isCurrent }
                .mapTo(HashSet()) { normalizedTriple(it.subject, it.predicate, it.value) }
        val allMergedPreserved =
            plan.mergedObservations.all { obs ->
                obs.conversationId != conversationId ||
                    normalizedTriple(obs.subject, obs.predicate, obs.value) in activeNormalizedKeys
            }
        return if (allMergedPreserved) candidateResult else existingFacts
    }

    /** Builds a deterministic `consolidated:` sourceTurnId derived from the sorted replaced IDs. */
    fun consolidatedSourceTurnId(
        replacedFactIds: Collection<String>,
        disambiguator: String = "",
    ): String {
        val canonical =
            buildString {
                append(replacedFactIds.sorted().joinToString(","))
                if (disambiguator.isNotEmpty()) {
                    append('|')
                    append(disambiguator)
                }
            }
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
                .take(CONSOLIDATED_HASH_CHARS)
        return "$CONSOLIDATED_SOURCE_PREFIX$hash"
    }

    private fun ensureFreshObservationId(
        observation: TemporalFactObservation,
        retractIds: Set<String>,
        blockedIds: Set<String>,
    ): TemporalFactObservation {
        if (TemporalFactLedger.stableId(observation) !in blockedIds) {
            return observation
        }
        val baseSeed =
            "${observation.conversationId}|${normalize(observation.subject)}|" +
                "${normalize(observation.predicate)}|${normalize(observation.value)}"
        var attempt = 0
        while (true) {
            val disambiguator = if (attempt == 0) baseSeed else "$baseSeed#$attempt"
            val candidate =
                observation.copy(
                    sourceTurnId = consolidatedSourceTurnId(retractIds, disambiguator),
                )
            if (TemporalFactLedger.stableId(candidate) !in blockedIds) {
                return candidate
            }
            attempt++
        }
    }

    private fun normalizedTriple(
        subject: String,
        predicate: String,
        value: String,
    ): Triple<String, String, String> = Triple(normalize(subject), normalize(predicate), normalize(value))

    private fun canonicalValue(value: String): String =
        normalize(value)
            .replace(WHITESPACE_REGEX, " ")
            .replace(TRAILING_PUNCT_REGEX, "")
            .trim()

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
}
