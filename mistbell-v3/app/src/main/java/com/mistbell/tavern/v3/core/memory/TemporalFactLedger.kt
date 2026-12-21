package com.mistbell.tavern.v3.core.memory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * An immutable, provenance-bearing fact observation. Historical values are retained when a newer
 * observation changes the current value; validUntilEpochMillis is exclusive.
 */
data class TemporalMemoryFact(
    val id: String,
    val conversationId: String,
    val sourceTurnId: String,
    val subject: String,
    val predicate: String,
    val value: String,
    val observedAtEpochMillis: Long,
    val validFromEpochMillis: Long,
    val validUntilEpochMillis: Long? = null,
    /** Turn ID that explicitly retracted or superseded this fact, enabling exact turn rollback. */
    val closedByTurnId: String? = null,
) {
    init {
        require(id.isNotBlank() && conversationId.isNotBlank() && sourceTurnId.isNotBlank())
        require(subject.isNotBlank() && predicate.isNotBlank() && value.isNotBlank())
        require(observedAtEpochMillis >= 0L && validFromEpochMillis >= 0L)
        require(validUntilEpochMillis == null || validUntilEpochMillis >= validFromEpochMillis)
        require(closedByTurnId == null || closedByTurnId.isNotBlank())
    }

    val isCurrent: Boolean get() = validUntilEpochMillis == null

    /** Bi-temporal point-in-time validity check (handles future invalidation timestamps safely). */
    fun isEffectiveAt(referenceEpochMillis: Long): Boolean =
        validFromEpochMillis <= referenceEpochMillis &&
            (validUntilEpochMillis == null || validUntilEpochMillis > referenceEpochMillis)
}

/** Input shape intentionally mirrors the validated API result without coupling to networking. */
data class TemporalFactObservation(
    val conversationId: String,
    val sourceTurnId: String,
    val subject: String,
    val predicate: String,
    val value: String,
    val observedAtEpochMillis: Long,
    /** Optional chronological turn ordinal so same-millisecond updates preserve narrative order. */
    val sourceTurnOrdinal: Long? = null,
) {
    init {
        require(conversationId.isNotBlank() && sourceTurnId.isNotBlank())
        require(subject.isNotBlank() && predicate.isNotBlank() && value.isNotBlank())
        require(observedAtEpochMillis >= 0L)
        require(sourceTurnOrdinal == null || sourceTurnOrdinal >= 0L)
    }
}

/**
 * Explicit invalidation of a previously active fact (lost/used item, completed goal, cancelled
 * promise, or contradicted claim). Historical records are closed rather than deleted.
 */
data class TemporalFactRetraction(
    val conversationId: String,
    val sourceTurnId: String,
    val subject: String,
    val predicate: String,
    /** When non-null, closes only matching value(s); when null, closes all active facts for (subject, predicate). */
    val value: String? = null,
    val observedAtEpochMillis: Long,
    val sourceTurnOrdinal: Long? = null,
) {
    init {
        require(conversationId.isNotBlank() && sourceTurnId.isNotBlank())
        require(subject.isNotBlank() && predicate.isNotBlank())
        require(value == null || value.isNotBlank())
        require(observedAtEpochMillis >= 0L)
        require(sourceTurnOrdinal == null || sourceTurnOrdinal >= 0L)
    }
}

/** Result of applying an interleaved batch of observations and retractions in causal order. */
data class TemporalFactBatchResult(
    val facts: List<TemporalMemoryFact>,
    val retractedCount: Int,
)

/**
 * Deterministic temporal fact reducer.
 *
 * - Replaying the same observation is idempotent.
 * - Repeating an already-current value does not create duplicate current facts.
 * - A changed value closes the previous fact's validity interval but never deletes its history.
 * - Subject/predicate comparison is Unicode-normalized and case-insensitive.
 *
 * Persistence is deliberately kept outside this pure reducer so callers can commit the complete
 * replacement atomically before updating vector indexes.
 */
@Suppress("TooManyFunctions")
object TemporalFactLedger {
    const val MAX_FACTS = 50_000
    private const val MAX_FIELD_CHARS = 2_000
    private const val MIN_SUBSTRING_RETRACTION_CHARS = 2

    /** Predicates whose different values coexist instead of superseding each other. */
    private val ADDITIVE_PREDICATES =
        setOf(
            "has_item", "owns", "visited", "skill", "ability", "event", "experienced",
            "promised", "boundary", "goal", "told_user", "note", "trait",
            "likes", "prefers", "enjoys", "loves", "favors", "favorite",
            "持有", "拥有", "去过", "技能", "事件", "经历",
            "承诺", "边界", "目标", "特征", "备注",
            "喜欢", "偏好", "爱", "热爱",
        )

    private val SINGLE_VALUED_SYNONYM_GROUPS =
        mapOf(
            "location" to "location",
            "lives_in" to "location",
            "resides_in" to "location",
            "located_in" to "location",
            "居住" to "location",
            "地点" to "location",
            "位置" to "location",
            "role" to "role",
            "job" to "role",
            "occupation" to "role",
            "works_as" to "role",
            "身份" to "role",
            "职业" to "role",
            "name" to "name",
            "姓名" to "name",
            "名字" to "name",
        )

    private val RETRACTION_SYNONYM_GROUPS =
        SINGLE_VALUED_SYNONYM_GROUPS +
            mapOf(
                "has_item" to "possession",
                "owns" to "possession",
                "持有" to "possession",
                "拥有" to "possession",
                "skill" to "skill",
                "ability" to "skill",
                "技能" to "skill",
                "event" to "event",
                "experienced" to "event",
                "事件" to "event",
                "经历" to "event",
                "likes" to "preference",
                "prefers" to "preference",
                "enjoys" to "preference",
                "loves" to "preference",
                "favors" to "preference",
                "favorite" to "preference",
                "喜欢" to "preference",
                "偏好" to "preference",
                "爱" to "preference",
                "热爱" to "preference",
                "visited" to "visited",
                "去过" to "visited",
                "promised" to "promised",
                "承诺" to "promised",
                "boundary" to "boundary",
                "边界" to "boundary",
                "goal" to "goal",
                "目标" to "goal",
                "trait" to "trait",
                "特征" to "trait",
                "note" to "note",
                "told_user" to "note",
                "备注" to "note",
            )

    private data class PredicateKey(
        val conversationId: String,
        val subject: String,
        val predicate: String,
    )

    private sealed interface BatchEvent {
        val observedAtEpochMillis: Long
        val sourceTurnOrdinal: Long?
        val sourceTurnId: String
        val kindOrder: Int
        val tieBreaker: String

        data class Retraction(
            val retraction: TemporalFactRetraction,
            override val tieBreaker: String,
        ) : BatchEvent {
            override val observedAtEpochMillis: Long get() = retraction.observedAtEpochMillis
            override val sourceTurnOrdinal: Long? get() = retraction.sourceTurnOrdinal
            override val sourceTurnId: String get() = retraction.sourceTurnId

            // Within the exact same turn, apply retractions before new observations so a turn
            // that replaces/re-acquires an item closes the old one before creating the new one.
            override val kindOrder: Int get() = 0
        }

        data class Observation(
            val observation: TemporalFactObservation,
            val id: String,
        ) : BatchEvent {
            override val observedAtEpochMillis: Long get() = observation.observedAtEpochMillis
            override val sourceTurnOrdinal: Long? get() = observation.sourceTurnOrdinal
            override val sourceTurnId: String get() = observation.sourceTurnId
            override val kindOrder: Int get() = 1
            override val tieBreaker: String get() = id
        }
    }

    /** Shared single source of truth so overrides and deduplication agree with ledger cardinality. */
    fun isAdditivePredicate(predicate: String): Boolean = normalize(predicate) in ADDITIVE_PREDICATES

    /** Canonicalizes single-valued predicate synonyms (e.g. `lives_in`/`居住` -> `location`). */
    fun canonicalSingleValuedPredicate(predicate: String): String {
        val norm = normalize(predicate)
        return if (norm in ADDITIVE_PREDICATES) {
            norm
        } else {
            SINGLE_VALUED_SYNONYM_GROUPS[norm] ?: norm
        }
    }

    fun apply(
        existing: List<TemporalMemoryFact>,
        observations: List<TemporalFactObservation>,
    ): List<TemporalMemoryFact> = applyBatch(existing, observations, emptyList()).facts

    /**
     * Applies [observations] and [retractions] together in strict causal order
     * `(observedAtEpochMillis, sourceTurnOrdinal, sourceTurnId, Retraction before Observation)`.
     *
     * Handles same-millisecond gain -> lose -> regain sequences cleanly without letting an earlier
     * retraction kill a later turn's newly established fact or causing a later re-establishment to
     * be skipped as a duplicate before an intermediate retraction runs.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    fun applyBatch(
        existing: List<TemporalMemoryFact>,
        observations: List<TemporalFactObservation>,
        retractions: List<TemporalFactRetraction>,
    ): TemporalFactBatchResult {
        require(existing.size <= MAX_FACTS && observations.size <= MAX_FACTS)
        require(existing.map(TemporalMemoryFact::id).distinct().size == existing.size)
        require(
            observations.all {
                it.subject.length <= MAX_FIELD_CHARS &&
                    it.predicate.length <= MAX_FIELD_CHARS &&
                    it.value.length <= MAX_FIELD_CHARS
            },
        )
        if (observations.isEmpty() && retractions.isEmpty()) {
            return TemporalFactBatchResult(existing, 0)
        }

        val facts = existing.toMutableList()
        val knownIds = existing.mapTo(HashSet(existing.size + observations.size), TemporalMemoryFact::id)
        val currentByPredicate = HashMap<PredicateKey, MutableList<Int>>()
        val batchOrdinalByFactId = HashMap<String, Long>()
        val insertedInThisBatchIds = HashSet<String>()

        facts.forEachIndexed { index, fact ->
            if (fact.isCurrent) {
                currentByPredicate
                    .getOrPut(predicateKey(fact.conversationId, fact.subject, fact.predicate)) { mutableListOf() }
                    .add(index)
            }
        }

        val events = ArrayList<BatchEvent>(observations.size + retractions.size)
        retractions.forEachIndexed { idx, retraction ->
            val key =
                "${normalize(retraction.subject)}|${normalize(retraction.predicate)}|" +
                    "${retraction.value?.let(::normalize).orEmpty()}|$idx"
            events += BatchEvent.Retraction(retraction, key)
        }
        observations.forEach { observation ->
            events += BatchEvent.Observation(observation, stableId(observation))
        }
        events.sortWith(
            compareBy<BatchEvent> { it.observedAtEpochMillis }
                .thenBy { it.sourceTurnOrdinal ?: Long.MAX_VALUE }
                .thenBy { it.sourceTurnId }
                .thenBy { it.kindOrder }
                .thenBy { it.tieBreaker },
        )

        var retractedCount = 0
        for (event in events) {
            when (event) {
                is BatchEvent.Retraction -> {
                    val retraction = event.retraction
                    val targetSubject = normalize(retraction.subject)
                    val targetPredicate = normalize(retraction.predicate)
                    val targetGroup = RETRACTION_SYNONYM_GROUPS[targetPredicate]
                    val candidateIndices =
                        facts.indices.filter { index ->
                            val fact = facts[index]
                            fact.isCurrent &&
                                fact.conversationId == retraction.conversationId &&
                                isCausallyPrior(
                                    fact = fact,
                                    retraction = retraction,
                                    factOrdinalById = batchOrdinalByFactId,
                                    insertedInThisBatchIds = insertedInThisBatchIds,
                                ) &&
                                normalize(fact.subject) == targetSubject &&
                                predicateMatchesForRetraction(normalize(fact.predicate), targetPredicate, targetGroup)
                        }
                    if (candidateIndices.isEmpty()) continue
                    val matchedIndices = selectRetractionTargets(facts, candidateIndices, retraction.value)
                    retractedCount +=
                        closeCurrentFacts(
                            facts = facts,
                            indices = matchedIndices,
                            closedAtEpochMillis = retraction.observedAtEpochMillis,
                            closedByTurnId = retraction.sourceTurnId,
                            currentByPredicate = currentByPredicate,
                        )
                }
                is BatchEvent.Observation -> {
                    val observation = event.observation
                    val id = event.id
                    if (id in knownIds) continue

                    val key = predicateKey(observation.conversationId, observation.subject, observation.predicate)
                    val currentIndices = currentByPredicate[key].orEmpty()
                    val currentForPredicate =
                        currentIndices.mapNotNull(facts::getOrNull).filter(TemporalMemoryFact::isCurrent)
                    val additive = isAdditivePredicate(observation.predicate)
                    if (!additive) {
                        val blockedByNewerOrEqual =
                            currentForPredicate.any { existingFact ->
                                when {
                                    existingFact.validFromEpochMillis > observation.observedAtEpochMillis -> true
                                    existingFact.validFromEpochMillis < observation.observedAtEpochMillis -> false
                                    else -> {
                                        val existingOrdinal = batchOrdinalByFactId[existingFact.id]
                                        val incomingOrdinal = observation.sourceTurnOrdinal
                                        existingOrdinal == null || incomingOrdinal == null || incomingOrdinal <= existingOrdinal
                                    }
                                }
                            }
                        if (blockedByNewerOrEqual) continue
                    }
                    val valueKey = normalize(observation.value)
                    if (currentForPredicate.any { normalize(it.value) == valueKey }) {
                        continue
                    }
                    if (!additive) {
                        closeCurrentFacts(
                            facts = facts,
                            indices = currentIndices,
                            closedAtEpochMillis = observation.observedAtEpochMillis,
                            closedByTurnId = observation.sourceTurnId,
                            currentByPredicate = currentByPredicate,
                        )
                        currentByPredicate.remove(key)
                    }

                    facts +=
                        TemporalMemoryFact(
                            id = id,
                            conversationId = observation.conversationId,
                            sourceTurnId = observation.sourceTurnId,
                            subject = observation.subject.trim(),
                            predicate = observation.predicate.trim(),
                            value = observation.value.trim(),
                            observedAtEpochMillis = observation.observedAtEpochMillis,
                            validFromEpochMillis = observation.observedAtEpochMillis,
                        )
                    knownIds.add(id)
                    insertedInThisBatchIds.add(id)
                    observation.sourceTurnOrdinal?.let { batchOrdinalByFactId[id] = it }
                    currentByPredicate.getOrPut(key) { mutableListOf() }.add(facts.lastIndex)
                    require(facts.size <= MAX_FACTS) { "Temporal fact ledger exceeds the size limit." }
                }
            }
        }
        val sorted = facts.sortedWith(compareBy<TemporalMemoryFact> { it.validFromEpochMillis }.thenBy { it.id })
        return TemporalFactBatchResult(sorted, retractedCount)
    }

    /**
     * Closes active facts matched by model-reported [retractions]. Delayed retractions older than
     * a fact's `validFromEpochMillis` (or causally earlier by [factOrdinalById] on the same
     * millisecond) are ignored so stale retries never erase newer knowledge.
     */
    fun applyRetractions(
        existing: List<TemporalMemoryFact>,
        retractions: List<TemporalFactRetraction>,
        factOrdinalById: Map<String, Long> = emptyMap(),
    ): List<TemporalMemoryFact> {
        if (existing.isEmpty() || retractions.isEmpty()) return existing
        require(existing.map(TemporalMemoryFact::id).distinct().size == existing.size)
        val facts = existing.toMutableList()
        val ordered =
            retractions.sortedWith(
                compareBy<TemporalFactRetraction> { it.observedAtEpochMillis }
                    .thenBy { it.sourceTurnOrdinal ?: Long.MAX_VALUE }
                    .thenBy { it.sourceTurnId },
            )
        for (retraction in ordered) {
            val targetSubject = normalize(retraction.subject)
            val targetPredicate = normalize(retraction.predicate)
            val targetGroup = RETRACTION_SYNONYM_GROUPS[targetPredicate]
            val candidateIndices =
                facts.indices.filter { index ->
                    val fact = facts[index]
                    fact.isCurrent &&
                        fact.conversationId == retraction.conversationId &&
                        isCausallyPrior(
                            fact = fact,
                            retraction = retraction,
                            factOrdinalById = factOrdinalById,
                            insertedInThisBatchIds = emptySet(),
                        ) &&
                        normalize(fact.subject) == targetSubject &&
                        predicateMatchesForRetraction(normalize(fact.predicate), targetPredicate, targetGroup)
                }
            if (candidateIndices.isEmpty()) continue
            val matchedIndices = selectRetractionTargets(facts, candidateIndices, retraction.value)
            closeCurrentFacts(
                facts = facts,
                indices = matchedIndices,
                closedAtEpochMillis = retraction.observedAtEpochMillis,
                closedByTurnId = retraction.sourceTurnId,
            )
        }
        return facts.sortedWith(compareBy<TemporalMemoryFact> { it.validFromEpochMillis }.thenBy { it.id })
    }

    /**
     * Soft-deletes active facts by ID while retaining historical rows as replay tombstones.
     * Used by manual user deletion and memory consolidation.
     */
    fun retractByIds(
        existing: List<TemporalMemoryFact>,
        conversationId: String,
        factIds: Set<String>,
        retractedAtEpochMillis: Long,
        closedByTurnId: String? = null,
    ): List<TemporalMemoryFact> {
        require(conversationId.isNotBlank()) { "Conversation ID must not be blank." }
        require(retractedAtEpochMillis >= 0L) { "Retraction timestamp must not be negative." }
        require(closedByTurnId == null || closedByTurnId.isNotBlank())
        if (existing.isEmpty() || factIds.isEmpty()) return existing
        return existing.map { fact ->
            if (fact.conversationId == conversationId && fact.isCurrent && fact.id in factIds) {
                fact.copy(
                    validUntilEpochMillis = maxOf(fact.validFromEpochMillis, retractedAtEpochMillis),
                    closedByTurnId = closedByTurnId ?: fact.closedByTurnId,
                )
            } else {
                fact
            }
        }
    }

    /**
     * Rewinds facts originated from or closed by deleted, edited, or rerolled conversation turns.
     *
     * - Facts whose `sourceTurnId` is in [turnIds] are removed so edited turns can be re-extracted cleanly.
     * - Surviving additive facts closed specifically by [turnIds] (`closedByTurnId in turnIds`) are
     *   restored to active unless an equivalent active value already exists.
     * - Surviving single-valued `(subject, predicate)` groups affected by removal or retraction
     *   restore their newest surviving historical fact when no surviving fact is already active.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun rollbackTurns(
        existing: List<TemporalMemoryFact>,
        conversationId: String,
        turnIds: Set<String>,
    ): List<TemporalMemoryFact> {
        require(conversationId.isNotBlank()) { "Conversation ID must not be blank." }
        if (existing.isEmpty() || turnIds.isEmpty()) return existing

        val (removed, survivingImmutable) =
            existing.partition { it.conversationId == conversationId && it.sourceTurnId in turnIds }
        val hasClosedByRollback =
            survivingImmutable.any {
                it.conversationId == conversationId && !it.isCurrent && it.closedByTurnId in turnIds
            }
        if (removed.isEmpty() && !hasClosedByRollback) return existing

        val surviving = survivingImmutable.toMutableList()
        val affectedSingleValuedKeys = LinkedHashSet<PredicateKey>()

        for (fact in removed) {
            if (!isAdditivePredicate(fact.predicate)) {
                affectedSingleValuedKeys += predicateKey(fact.conversationId, fact.subject, fact.predicate)
            }
        }

        // Restore additive facts explicitly retracted by rolled-back turns, and mark affected
        // single-valued keys for newest-survivor restoration.
        for (index in surviving.indices) {
            val fact = surviving[index]
            if (fact.conversationId != conversationId || fact.isCurrent) continue
            if (fact.closedByTurnId == null || fact.closedByTurnId !in turnIds) continue

            if (isAdditivePredicate(fact.predicate)) {
                val factKey = predicateKey(fact.conversationId, fact.subject, fact.predicate)
                val factValueNorm = normalize(fact.value)
                val alreadyActive =
                    surviving.any { other ->
                        other.isCurrent &&
                            predicateKey(other.conversationId, other.subject, other.predicate) == factKey &&
                            normalize(other.value) == factValueNorm
                    }
                if (!alreadyActive) {
                    surviving[index] = fact.copy(validUntilEpochMillis = null, closedByTurnId = null)
                }
            } else {
                affectedSingleValuedKeys += predicateKey(fact.conversationId, fact.subject, fact.predicate)
            }
        }

        for (key in affectedSingleValuedKeys) {
            val matchingIndices =
                surviving.indices.filter { index ->
                    val fact = surviving[index]
                    predicateKey(fact.conversationId, fact.subject, fact.predicate) == key
                }
            if (matchingIndices.isEmpty()) continue
            if (matchingIndices.any { surviving[it].isCurrent }) continue
            val restorableIndices =
                matchingIndices.filter { index ->
                    val closedBy = surviving[index].closedByTurnId
                    closedBy == null || closedBy in turnIds
                }
            val restoreIndex =
                restorableIndices.maxWithOrNull(
                    compareBy<Int> { surviving[it].validFromEpochMillis }.thenBy { surviving[it].id },
                ) ?: continue
            surviving[restoreIndex] = surviving[restoreIndex].copy(validUntilEpochMillis = null, closedByTurnId = null)
        }
        return surviving.sortedWith(compareBy<TemporalMemoryFact> { it.validFromEpochMillis }.thenBy { it.id })
    }

    private fun isCausallyPrior(
        fact: TemporalMemoryFact,
        retraction: TemporalFactRetraction,
        factOrdinalById: Map<String, Long>,
        insertedInThisBatchIds: Set<String>,
    ): Boolean =
        when {
            fact.validFromEpochMillis < retraction.observedAtEpochMillis -> true
            fact.validFromEpochMillis > retraction.observedAtEpochMillis -> false
            else -> {
                val factOrdinal = factOrdinalById[fact.id]
                val retractionOrdinal = retraction.sourceTurnOrdinal
                when {
                    factOrdinal != null && retractionOrdinal != null -> factOrdinal < retractionOrdinal
                    fact.id in insertedInThisBatchIds -> fact.sourceTurnId < retraction.sourceTurnId
                    else -> true
                }
            }
        }

    private fun predicateKey(
        conversationId: String,
        subject: String,
        predicate: String,
    ): PredicateKey {
        val normPredicate = normalize(predicate)
        val canonicalPredicate =
            if (normPredicate in ADDITIVE_PREDICATES) {
                normPredicate
            } else {
                SINGLE_VALUED_SYNONYM_GROUPS[normPredicate] ?: normPredicate
            }
        return PredicateKey(conversationId, normalize(subject), canonicalPredicate)
    }

    private fun predicateMatchesForRetraction(
        factPredicate: String,
        targetPredicate: String,
        targetGroup: String?,
    ): Boolean =
        factPredicate == targetPredicate ||
            (targetGroup != null && RETRACTION_SYNONYM_GROUPS[factPredicate] == targetGroup)

    @Suppress("ReturnCount")
    private fun selectRetractionTargets(
        facts: List<TemporalMemoryFact>,
        candidateIndices: List<Int>,
        rawValue: String?,
    ): List<Int> {
        if (rawValue == null) return candidateIndices
        val targetValue = normalize(rawValue)
        val exact = candidateIndices.filter { normalize(facts[it].value) == targetValue }
        if (exact.isNotEmpty()) return exact
        if (targetValue.length < MIN_SUBSTRING_RETRACTION_CHARS) return emptyList()
        // Allow unambiguous partial match (e.g. retracting "银钥匙" closes "一把银钥匙")
        // only when it uniquely identifies one active fact.
        val partial =
            candidateIndices.filter { index ->
                val existingValue = normalize(facts[index].value)
                existingValue.contains(targetValue) || targetValue.contains(existingValue)
            }
        return if (partial.size == 1) partial else emptyList()
    }

    private fun closeCurrentFacts(
        facts: MutableList<TemporalMemoryFact>,
        indices: List<Int>,
        closedAtEpochMillis: Long,
        closedByTurnId: String? = null,
        currentByPredicate: MutableMap<PredicateKey, MutableList<Int>>? = null,
    ): Int {
        var closed = 0
        for (index in indices.toList()) {
            val fact = facts[index]
            if (fact.isCurrent) {
                facts[index] =
                    fact.copy(
                        validUntilEpochMillis = maxOf(fact.validFromEpochMillis, closedAtEpochMillis),
                        closedByTurnId = closedByTurnId ?: fact.closedByTurnId,
                    )
                closed++
                if (currentByPredicate != null) {
                    val key = predicateKey(fact.conversationId, fact.subject, fact.predicate)
                    currentByPredicate[key]?.remove(index)
                }
            }
        }
        return closed
    }

    fun stableId(observation: TemporalFactObservation): String {
        val fields =
            listOf(
                observation.conversationId,
                observation.sourceTurnId,
                normalize(observation.subject),
                normalize(observation.predicate),
                normalize(observation.value),
            )
        // Length-prefix each field so embedded separators (including NUL) cannot make two
        // different field tuples produce the same canonical byte sequence.
        val canonical =
            buildString {
                fields.forEach { field ->
                    append(field.length).append(':').append(field)
                }
            }
        return sha256(canonical)
    }

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
}
