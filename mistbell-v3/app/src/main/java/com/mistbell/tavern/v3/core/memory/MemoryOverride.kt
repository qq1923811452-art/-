package com.mistbell.tavern.v3.core.memory

import java.text.Normalizer
import java.util.Locale

/**
 * A user revision layered over one automatically extracted fact.
 *
 * The original ledger entry stays untouched so the extraction provenance (source turn, AI value,
 * observation time) is never rewritten by a person editing text. The revision counter is the
 * optimistic-concurrency token: a save must present the revision it saw, otherwise the write is
 * rejected instead of silently overwriting a newer edit.
 */
data class MemoryOverride(
    val scopeId: String,
    val factId: String,
    val subject: String,
    val predicate: String,
    val value: String,
    val revision: Long,
    val updatedAtEpochMillis: Long,
    /** Original ledger identity, not the editable wording. Null supports the version-1 format. */
    val sourceLogicalKey: String? = null,
    /** A reset retains its revision, so an old edit can never pass a reused token (ABA). */
    val reverted: Boolean = false,
) {
    init {
        require(scopeId.isNotBlank() && factId.isNotBlank())
        require(subject.isNotBlank() && predicate.isNotBlank() && value.isNotBlank())
        require(
            subject.length <= MAX_FIELD_CHARS && predicate.length <= MAX_FIELD_CHARS &&
                value.length <= MAX_FIELD_CHARS,
        )
        require(revision >= 1L && updatedAtEpochMillis >= 0L)
    }

    /** Same key the ledger uses, so a re-extracted fact with a new ID keeps the user's wording. */
    val logicalKey: String get() = MemoryLogicalKey.of(subject, predicate)

    companion object {
        /** Mirrors TemporalFactLedger.MAX_FIELD_CHARS; a manual edit may not exceed the ledger limit. */
        const val MAX_FIELD_CHARS = 2_000
    }
}

/** Normalization shared with the fact ledger: NFKC, trimmed, case-folded with the root locale. */
object MemoryLogicalKey {
    /** Scope is already implied by the per-scope store; adding it would only risk aliasing bugs. */
    fun of(
        subject: String,
        predicate: String,
    ): String {
        val normalizedSubject = normalize(subject)
        val canonicalPredicate = TemporalFactLedger.canonicalSingleValuedPredicate(predicate)
        return "${normalizedSubject.length}:$normalizedSubject$canonicalPredicate"
    }

    /** Legacy non-synonymized key format retained for backward read compatibility with old overrides. */
    internal fun legacyOf(
        subject: String,
        predicate: String,
    ): String {
        val normalizedSubject = normalize(subject)
        return "${normalizedSubject.length}:$normalizedSubject${normalize(predicate)}"
    }

    fun normalize(value: String): String {
        return Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    }
}

enum class MemoryOrigin { AUTOMATIC, MANUAL }

/** What the user sees and what prompt retrieval uses, after applying overrides over the ledger. */
data class EffectiveMemory(
    val factId: String,
    val subject: String,
    val predicate: String,
    val value: String,
    val origin: MemoryOrigin,
    val revision: Long,
    val sourceTurnId: String,
    val observedAtEpochMillis: Long,
    val updatedAtEpochMillis: Long?,
    val isCurrent: Boolean,
) {
    val displayText: String get() = MemoryProjection.textFor(subject, predicate, value)
}

/** One projection used by UI, text storage and prompt retrieval; never re-implemented per caller. */
object MemoryProjection {
    fun textFor(
        subject: String,
        predicate: String,
        value: String,
    ): String = "$subject $predicate: $value"

    fun factRecordId(factId: String): String = FACT_TEXT_ID_PREFIX + factId

    const val FACT_TEXT_ID_PREFIX = "fact:"
}

object EffectiveMemoryResolver {
    /**
     * Multi-valued (additive) facts and historical facts match strictly by fact ID so editing one
     * item/trait/event never overwrites sibling entries that share the same `(subject, predicate)`.
     * Single-valued current facts match by fact ID first, then fall back to logical key so a
     * re-extracted value does not resurface under a brand-new ID after a manual correction.
     */
    @Suppress("LongMethod")
    fun resolve(
        facts: List<TemporalMemoryFact>,
        overrides: List<MemoryOverride>,
    ): List<EffectiveMemory> {
        val byFactId = overrides.groupBy(MemoryOverride::factId)
        val factsById = facts.associateBy(TemporalMemoryFact::id)
        val byLogicalKey =
            overrides
                .filter { override ->
                    val origin = factsById[override.factId]
                    origin == null || !TemporalFactLedger.isAdditivePredicate(origin.predicate)
                }
                .groupBy { originalKey(it, factsById) }
        val resolved =
            facts.map { fact ->
                val directOverride =
                    byFactId[fact.id]
                        ?.filter { it.scopeId == fact.conversationId }
                        ?.maxByOrNull(MemoryOverride::revision)
                val override =
                    if (!fact.isCurrent || TemporalFactLedger.isAdditivePredicate(fact.predicate)) {
                        directOverride
                    } else {
                        val canonicalKey = MemoryLogicalKey.of(fact.subject, fact.predicate)
                        val legacyKey = MemoryLogicalKey.legacyOf(fact.subject, fact.predicate)
                        val logicalCandidates =
                            buildList {
                                byLogicalKey[canonicalKey]?.let(::addAll)
                                if (legacyKey != canonicalKey) {
                                    byLogicalKey[legacyKey]?.let(::addAll)
                                }
                            }
                        val logicalOverride =
                            logicalCandidates
                                .filter { it.scopeId == fact.conversationId }
                                .maxByOrNull(MemoryOverride::revision)
                        when {
                            directOverride == null -> logicalOverride
                            logicalOverride == null -> directOverride
                            logicalOverride.revision > directOverride.revision -> logicalOverride
                            else -> directOverride
                        }
                    }
                if (override == null || override.reverted) {
                    EffectiveMemory(
                        factId = fact.id,
                        subject = fact.subject,
                        predicate = fact.predicate,
                        value = fact.value,
                        origin = MemoryOrigin.AUTOMATIC,
                        revision = override?.revision ?: 0L,
                        sourceTurnId = fact.sourceTurnId,
                        observedAtEpochMillis = fact.observedAtEpochMillis,
                        updatedAtEpochMillis = null,
                        isCurrent = fact.isCurrent,
                    )
                } else {
                    EffectiveMemory(
                        factId = fact.id,
                        subject = override.subject,
                        predicate = override.predicate,
                        value = override.value,
                        origin = MemoryOrigin.MANUAL,
                        revision = override.revision,
                        sourceTurnId = fact.sourceTurnId,
                        observedAtEpochMillis = fact.observedAtEpochMillis,
                        updatedAtEpochMillis = override.updatedAtEpochMillis,
                        isCurrent = fact.isCurrent,
                    )
                }
            }
        return resolved.sortedWith(
            compareByDescending<EffectiveMemory> { it.isCurrent }
                .thenByDescending { it.updatedAtEpochMillis ?: it.observedAtEpochMillis }
                .thenBy { it.factId },
        )
    }

    @Suppress("ReturnCount")
    fun originalKey(
        override: MemoryOverride,
        factsById: Map<String, TemporalMemoryFact>,
    ): String {
        factsById[override.factId]?.let { origin ->
            return MemoryLogicalKey.of(origin.subject, origin.predicate)
        }
        val persisted = override.sourceLogicalKey
        if (persisted != null) {
            val canonicalized = canonicalizePersistedKey(persisted)
            if (canonicalized != null) return canonicalized
            return persisted
        }
        return override.logicalKey
    }

    @Suppress("ReturnCount")
    private fun canonicalizePersistedKey(raw: String): String? {
        val colon = raw.indexOf(':')
        if (colon <= 0) return null
        val subjectLen = raw.substring(0, colon).toIntOrNull() ?: return null
        val predicateStart = colon + 1 + subjectLen
        if (subjectLen < 0 || predicateStart > raw.length) return null
        val subjectPart = raw.substring(colon + 1, predicateStart)
        val predicatePart = raw.substring(predicateStart)
        if (predicatePart.isEmpty()) return null
        val canonicalPredicate = TemporalFactLedger.canonicalSingleValuedPredicate(predicatePart)
        return "$subjectLen:$subjectPart$canonicalPredicate"
    }

    /** Current effective facts only, in the exact text form prompt retrieval consumes. */
    fun currentTexts(
        facts: List<TemporalMemoryFact>,
        overrides: List<MemoryOverride>,
    ): List<MemoryTextRecord> =
        resolve(facts, overrides)
            .filter(EffectiveMemory::isCurrent)
            .map { MemoryTextRecord(MemoryProjection.factRecordId(it.factId), it.displayText) }
}
