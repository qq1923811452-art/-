package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.EligibleConversationTurn
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.memory.TemporalFactRetraction
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryOverridePersistence
import com.mistbell.tavern.v3.core.storage.MemoryTextPersistence
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactPersistence
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

sealed interface TemporalFactPipelineOutcome {
    data class Saved(
        val extractedFacts: Int,
        val currentFacts: Int,
        val indexedTextRecords: Int,
        val indexingWarning: String? = null,
        val retractedFacts: Int = 0,
        val savedSceneSummary: Boolean = false,
    ) : TemporalFactPipelineOutcome

    data class Failed(val safeMessage: String, val httpStatus: Int? = null) : TemporalFactPipelineOutcome
}

/**
 * Deterministic `scene:` record identity for LLM-generated episodic summaries.
 *
 * Uses the `scene:` prefix so [TemporalFactTextSynchronizer] preserves these records when
 * projecting `fact:` rows, and encodes ALL source turn IDs (using compact SHA-256 overflow
 * fingerprints when a batch has unusually long turn IDs) so [SessionMemoryRepository.rollbackTurns]
 * can never miss a summary referencing rolled-back turns.
 */
internal object LlmSceneSummaryRecord {
    const val PREFIX = "scene:llm:"
    private const val TURNS_MARKER = ":turns:"
    private const val OVERFLOW_MARKER = ":overflow:"
    private const val HASH_HEX_CHARS = 16
    private const val OVERFLOW_FINGERPRINT_CHARS = 12

    // MemoryTextCodec.MAX_ID_BYTES = 4,096; reserve headroom for prefix + hash + markers.
    private const val MAX_INLINE_TURNS_UTF8_BYTES = 3_600

    fun recordId(
        conversationId: String,
        orderedTurnIds: List<String>,
    ): String {
        val identity = conversationId + "|" + orderedTurnIds.joinToString("|")
        val hash = sha256Hex(identity).take(HASH_HEX_CHARS)
        if (orderedTurnIds.isEmpty()) return "$PREFIX$hash"

        val encodedInline = mutableListOf<String>()
        val overflowFingerprints = mutableListOf<String>()
        var inlineBytes = 0
        // Reserve enough budget for up to all remaining turns as 13-byte overflow fingerprints.
        for ((index, turnId) in orderedTurnIds.withIndex()) {
            val encoded = encodeTurnToken(turnId)
            val separatorBytes = if (encodedInline.isEmpty()) 0 else 1
            val encodedBytes = encoded.toByteArray(Charsets.UTF_8).size
            val remainingTurnsAfterThis = orderedTurnIds.size - index - 1
            val reservedOverflowBytes =
                if (remainingTurnsAfterThis > 0) {
                    OVERFLOW_MARKER.length + remainingTurnsAfterThis * (OVERFLOW_FINGERPRINT_CHARS + 1)
                } else {
                    0
                }
            if (overflowFingerprints.isEmpty() &&
                inlineBytes + separatorBytes + encodedBytes + reservedOverflowBytes <= MAX_INLINE_TURNS_UTF8_BYTES
            ) {
                encodedInline += encoded
                inlineBytes += separatorBytes + encodedBytes
            } else {
                overflowFingerprints += turnFingerprint(turnId)
            }
        }

        return buildString {
            append(PREFIX).append(hash)
            if (encodedInline.isNotEmpty()) {
                append(TURNS_MARKER).append(encodedInline.joinToString(","))
            }
            if (overflowFingerprints.isNotEmpty()) {
                append(OVERFLOW_MARKER).append(overflowFingerprints.joinToString(","))
            }
        }
    }

    @Suppress("ReturnCount")
    fun referencesAnyTurn(
        recordId: String,
        turnIds: Set<String>,
    ): Boolean {
        if (!recordId.startsWith(PREFIX) || turnIds.isEmpty()) return false
        val overflowIndex = recordId.indexOf(OVERFLOW_MARKER)
        val turnsIndex = recordId.indexOf(TURNS_MARKER)

        if (turnsIndex >= 0) {
            val turnsEnd = if (overflowIndex > turnsIndex) overflowIndex else recordId.length
            val encodedList = recordId.substring(turnsIndex + TURNS_MARKER.length, turnsEnd)
            if (encodedList.isNotEmpty() &&
                encodedList.split(',').any { raw -> decodeTurnToken(raw) in turnIds }
            ) {
                return true
            }
        }
        if (overflowIndex >= 0) {
            val overflowList = recordId.substring(overflowIndex + OVERFLOW_MARKER.length)
            if (overflowList.isNotEmpty()) {
                val overflowSet = overflowList.split(',').toHashSet()
                if (turnIds.any { turnId -> turnFingerprint(turnId) in overflowSet }) {
                    return true
                }
            }
        }
        return false
    }

    fun formatText(summary: String): String = "[剧情脉络] ${summary.trim()}"

    private fun encodeTurnToken(turnId: String): String = turnId.replace("%", "%25").replace(",", "%2C")

    private fun decodeTurnToken(raw: String): String = raw.replace("%2C", ",").replace("%25", "%")

    private fun turnFingerprint(turnId: String): String = sha256Hex(turnId).take(OVERFLOW_FINGERPRINT_CHARS)

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * Persists validated extraction output as an append-preserving temporal ledger, applies model
 * retractions in causal order, mirrors current facts into the vector source-text store, and
 * persists any LLM episodic scene summary. Failure is surfaced and must not fail chat.
 */
class TemporalFactExtractionPipeline(
    private val client: MemoryExtractionClient,
    private val factStore: TemporalFactPersistence,
    private val memoryTextStore: MemoryTextPersistence,
    /** Manual revisions are re-applied to the projection so extraction never restores edited values. */
    private val overrideStore: MemoryOverridePersistence? = null,
    private val similarityEmbedder: (suspend (List<String>) -> List<List<Float>>)? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    @Suppress("LongMethod")
    fun extractAndPersist(
        input: MemoryExtractionInput,
        commitGate: (() -> Unit) -> Unit = { it() },
        observer: (TemporalFactPipelineOutcome) -> Unit,
    ): Call =
        client.extract(
            input,
            MemoryExtractionObserver { outcome ->
                // Offload semantic deduplication (local native embedding) and disk persistence off
                // OkHttp's Dispatcher callback thread so network threads are never stalled.
                runCatching {
                    PIPELINE_EXECUTOR.execute {
                        processExtractionOutcome(input, outcome, commitGate, observer)
                    }
                }.onFailure {
                    // Fallback inline only if executor unexpectedly rejects work.
                    processExtractionOutcome(input, outcome, commitGate, observer)
                }
            },
        )

    @Suppress("LongMethod")
    private fun processExtractionOutcome(
        input: MemoryExtractionInput,
        outcome: MemoryExtractionOutcome,
        commitGate: (() -> Unit) -> Unit,
        observer: (TemporalFactPipelineOutcome) -> Unit,
    ) {
        // Run optional embedding-based deduplication BEFORE acquiring commit/queue/file locks
        // so native inference never stalls UI status reads or races with attempt timeouts.
        val prepared =
            if (outcome is MemoryExtractionOutcome.Success) {
                prepareOutsideLocks(input, outcome.result)
            } else {
                null
            }
        commitGate commit@{
            when (outcome) {
                is MemoryExtractionOutcome.Failure ->
                    observer(
                        TemporalFactPipelineOutcome.Failed(outcome.safeMessage, outcome.httpStatus),
                    )
                is MemoryExtractionOutcome.Success -> {
                    var retractedCount = 0
                    val persisted =
                        runCatching {
                            val observedAt =
                                prepared?.observedAt ?: clockMillis().also { require(it >= 0L) }
                            val rawObservations =
                                prepared?.rawObservations
                                    ?: buildObservations(input, outcome.result, observedAt)
                            val deduplicatedObservations =
                                prepared?.deduplicatedObservations ?: rawObservations
                            val retractions =
                                buildRetractions(input, outcome.result, observedAt)
                            persistFactsAndRetractions(
                                rawObservations = rawObservations,
                                deduplicatedObservations = deduplicatedObservations,
                                dedupBaselineActiveIds = prepared?.dedupBaselineActiveIds,
                                retractions = retractions,
                            ).also { (_, count) ->
                                retractedCount = count
                            }.first
                        }
                    if (persisted.isFailure) {
                        observer(
                            TemporalFactPipelineOutcome.Failed(
                                "Extracted facts could not be safely persisted; " +
                                    "existing history was preserved.",
                            ),
                        )
                        return@commit
                    }

                    val facts = persisted.getOrThrow()
                    val currentFacts = facts.filter { it.isCurrent }
                    val textUpdate =
                        TemporalFactTextSynchronizer(
                            factStore,
                            memoryTextStore,
                            overrideStore,
                        ).synchronize()
                    val summarySaved = persistSceneSummaryIfPresent(input, outcome.result.sceneSummary)
                    observer(
                        TemporalFactPipelineOutcome.Saved(
                            extractedFacts = outcome.result.facts.size,
                            currentFacts = currentFacts.size,
                            indexedTextRecords =
                                (textUpdate as? TemporalFactTextSyncResult.Synchronized)
                                    ?.currentFacts ?: 0,
                            indexingWarning =
                                if (textUpdate is TemporalFactTextSyncResult.Skipped) {
                                    "Facts were saved, but vector source text could not be updated; local" +
                                        " index refresh is required."
                                } else {
                                    null
                                },
                            retractedFacts = retractedCount,
                            savedSceneSummary = summarySaved,
                        ),
                    )
                }
            }
        }
    }

    private data class PreparedExtraction(
        val observedAt: Long,
        val rawObservations: List<TemporalFactObservation>,
        val deduplicatedObservations: List<TemporalFactObservation>,
        /** Active fact IDs snapshotted prior to lock-free dedup; null when dedup did not run. */
        val dedupBaselineActiveIds: Set<String>?,
    )

    @Suppress("ReturnCount")
    private fun prepareOutsideLocks(
        input: MemoryExtractionInput,
        result: MemoryExtractionResult,
    ): PreparedExtraction? {
        val observedAt = runCatching { clockMillis().also { require(it >= 0L) } }.getOrNull() ?: return null
        val observations = runCatching { buildObservations(input, result, observedAt) }.getOrNull() ?: return null
        val embedder = similarityEmbedder ?: return PreparedExtraction(observedAt, observations, observations, null)
        if (observations.isEmpty()) return PreparedExtraction(observedAt, observations, observations, null)
        val allLoadedFacts =
            runCatching {
                (factStore.load() as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
            }.getOrDefault(emptyList())
        val existingCurrent = allLoadedFacts.filter(TemporalMemoryFact::isCurrent)
        val overrides =
            runCatching {
                (overrideStore?.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
            }.getOrDefault(emptyList())
        val effectiveTripleByFactId =
            if (overrides.isEmpty()) {
                emptyMap()
            } else {
                EffectiveMemoryResolver.resolve(allLoadedFacts, overrides)
                    .filter { it.isCurrent }
                    .associate { it.factId to Triple(it.subject, it.predicate, it.value) }
            }
        val baselineActiveIds = existingCurrent.mapTo(HashSet(existingCurrent.size), TemporalMemoryFact::id)
        val deduplicated =
            try {
                kotlinx.coroutines.runBlocking {
                    MemorySemanticDeduplicator.deduplicateObservations(
                        observations = observations,
                        existingCurrent = existingCurrent,
                        embedSimilarity = embedder,
                        effectiveTripleByFactId = effectiveTripleByFactId,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                observations
            }
        return PreparedExtraction(
            observedAt = observedAt,
            rawObservations = observations,
            deduplicatedObservations = deduplicated,
            dedupBaselineActiveIds = baselineActiveIds,
        )
    }

    private fun persistFactsAndRetractions(
        rawObservations: List<TemporalFactObservation>,
        deduplicatedObservations: List<TemporalFactObservation>,
        dedupBaselineActiveIds: Set<String>?,
        retractions: List<TemporalFactRetraction>,
    ): Pair<List<TemporalMemoryFact>, Int> {
        var totalRetracted = 0
        val updated =
            factStore.update { existing ->
                val observations =
                    resolveObservationsWithCas(
                        currentFacts = existing,
                        rawObservations = rawObservations,
                        deduplicatedObservations = deduplicatedObservations,
                        dedupBaselineActiveIds = dedupBaselineActiveIds,
                    )
                val batchResult =
                    TemporalFactLedger.applyBatch(
                        existing = existing,
                        observations = observations,
                        retractions = retractions,
                    )
                totalRetracted = batchResult.retractedCount
                batchResult.facts
            }
        return updated to totalRetracted
    }

    private fun persistSceneSummaryIfPresent(
        input: MemoryExtractionInput,
        sceneSummary: String?,
    ): Boolean {
        val clean = sceneSummary?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val orderedTurnIds =
            input.turns.sortedBy(EligibleConversationTurn::ordinal).map(EligibleConversationTurn::id)
        val record =
            MemoryTextRecord(
                id = LlmSceneSummaryRecord.recordId(input.conversationId, orderedTurnIds),
                text = LlmSceneSummaryRecord.formatText(clean),
            )
        return runCatching {
            memoryTextStore.update { existingTexts ->
                existingTexts.filterNot { it.id == record.id } + record
            }
        }.isSuccess
    }

    private fun buildObservations(
        input: MemoryExtractionInput,
        result: MemoryExtractionResult,
        observedAt: Long,
    ): List<TemporalFactObservation> {
        val ordinalByTurnId = input.turns.associate { it.id to it.ordinal }
        return result.facts.map { fact ->
            TemporalFactObservation(
                conversationId = input.conversationId,
                sourceTurnId = fact.sourceTurnId,
                subject = fact.subject,
                predicate = fact.predicate,
                value = fact.value,
                observedAtEpochMillis = input.turnObservedAtEpochMillis[fact.sourceTurnId] ?: observedAt,
                sourceTurnOrdinal = ordinalByTurnId[fact.sourceTurnId],
            )
        }
    }

    private fun buildRetractions(
        input: MemoryExtractionInput,
        result: MemoryExtractionResult,
        observedAt: Long,
    ): List<TemporalFactRetraction> {
        val ordinalByTurnId = input.turns.associate { it.id to it.ordinal }
        return result.retractions.map { retraction ->
            TemporalFactRetraction(
                conversationId = input.conversationId,
                sourceTurnId = retraction.sourceTurnId,
                subject = retraction.subject,
                predicate = retraction.predicate,
                value = retraction.value,
                observedAtEpochMillis = input.turnObservedAtEpochMillis[retraction.sourceTurnId] ?: observedAt,
                sourceTurnOrdinal = ordinalByTurnId[retraction.sourceTurnId],
            )
        }
    }

    companion object {
        const val FACT_TEXT_ID_PREFIX = com.mistbell.tavern.v3.core.memory.MemoryProjection.FACT_TEXT_ID_PREFIX

        private val pipelineThreadCounter = AtomicInteger(0)
        private val PIPELINE_EXECUTOR =
            Executors.newFixedThreadPool(2) { runnable ->
                Thread(runnable, "memory-extraction-pipeline-${pipelineThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }

        /**
         * Optimistic CAS guard for lock-free semantic deduplication: applies [deduplicatedObservations]
         * only if the active fact set has not changed since pre-lock snapshot; otherwise falls back
         * safely to [rawObservations] so concurrent user edits/deletions/consolidation are never overwritten.
         */
        internal fun resolveObservationsWithCas(
            currentFacts: List<TemporalMemoryFact>,
            rawObservations: List<TemporalFactObservation>,
            deduplicatedObservations: List<TemporalFactObservation>,
            dedupBaselineActiveIds: Set<String>?,
        ): List<TemporalFactObservation> {
            if (dedupBaselineActiveIds == null) return deduplicatedObservations
            val currentActiveIds =
                currentFacts
                    .asSequence()
                    .filter(TemporalMemoryFact::isCurrent)
                    .mapTo(HashSet(), TemporalMemoryFact::id)
            return if (currentActiveIds == dedupBaselineActiveIds) {
                deduplicatedObservations
            } else {
                rawObservations
            }
        }
    }
}
