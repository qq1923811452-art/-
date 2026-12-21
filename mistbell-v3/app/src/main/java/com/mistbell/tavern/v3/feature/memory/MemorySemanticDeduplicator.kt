package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.MemoryPolarityDetector
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import kotlinx.coroutines.CancellationException
import java.text.Normalizer
import java.util.Locale
import kotlin.math.sqrt

/** Aligns paraphrased facts with an existing active fact so the ledger treats them as duplicates. */
@Suppress("TooManyFunctions")
object MemorySemanticDeduplicator {
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "LoopWithTooManyJumpStatements", "ReturnCount")
    suspend fun deduplicateObservations(
        observations: List<TemporalFactObservation>,
        existingCurrent: List<TemporalMemoryFact>,
        embedSimilarity: (suspend (List<String>) -> List<List<Float>>)? = null,
        threshold: Double = DEFAULT_THRESHOLD,
        maxBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
        effectiveTripleByFactId: Map<String, Triple<String, String, String>> = emptyMap(),
    ): List<TemporalFactObservation> {
        val embed = embedSimilarity
        if (embed == null || observations.isEmpty()) return observations
        require(threshold.isFinite() && threshold in -1.0..1.0) { "Similarity threshold is invalid." }
        require(maxBatchSize >= 1) { "Embedding batch size must be positive." }

        val activeExisting = existingCurrent.filter(TemporalMemoryFact::isCurrent)
        if (activeExisting.isEmpty() && observations.size < 2) return observations

        fun effectiveTriple(fact: TemporalMemoryFact): Triple<String, String, String> =
            effectiveTripleByFactId[fact.id] ?: Triple(fact.subject, fact.predicate, fact.value)

        val existingBySubject =
            activeExisting.groupBy { fact ->
                fact.conversationId + "\u0000" + normalize(effectiveTriple(fact).first)
            }
        val replacements = mutableMapOf<Int, Triple<String, String, String>>()

        for ((key, indexed) in observations.withIndex().groupBy { subjectKey(it.value) }) {
            val existing = existingBySubject[key].orEmpty()
            val existingEff = existing.map(::effectiveTriple)
            val hasMergeablePair =
                indexed.any { entry ->
                    existingEff.any { (_, targetPred, targetVal) ->
                        canMerge(entry.value.predicate, entry.value.value, targetPred, targetVal)
                    }
                } ||
                    (
                        indexed.size >= 2 &&
                            indexed.indices.any { later ->
                                (0 until later).any { earlier ->
                                    canMerge(
                                        indexed[later].value.predicate,
                                        indexed[later].value.value,
                                        indexed[earlier].value.predicate,
                                        indexed[earlier].value.value,
                                    )
                                }
                            }
                    )
            if (!hasMergeablePair) continue

            val newTexts = indexed.map { format(it.value) }
            val existingTexts = existingEff.map { (s, p, v) -> "$s $p: $v" }
            val vectors = embedChunked(embed, newTexts + existingTexts, maxBatchSize) ?: continue

            indexed.forEachIndexed { localIndex, entry ->
                val newVector = vectors[localIndex]
                val bestExisting =
                    existing.indices
                        .asSequence()
                        .filter { offset ->
                            val (_, targetPred, targetVal) = existingEff[offset]
                            canMerge(
                                incomingPredicate = entry.value.predicate,
                                incomingValue = entry.value.value,
                                targetPredicate = targetPred,
                                targetValue = targetVal,
                            )
                        }
                        .map { offset -> offset to cosine(newVector, vectors[newTexts.size + offset]) }
                        .filter { (_, score) -> score >= threshold }
                        .maxWithOrNull(compareBy<Pair<Int, Double>> { it.second }.thenBy { -it.first })
                if (bestExisting != null) {
                    val matched = existing[bestExisting.first]
                    replacements[entry.index] = Triple(matched.subject, matched.predicate, matched.value)
                    return@forEachIndexed
                }

                // Intra-batch deduplication against earlier observations in the same subject group.
                val bestEarlier =
                    (0 until localIndex)
                        .asSequence()
                        .filter { earlierLocal ->
                            val earlierEntry = indexed[earlierLocal]
                            val (_, targetPred, targetVal) =
                                replacements[earlierEntry.index]
                                    ?: Triple(
                                        earlierEntry.value.subject,
                                        earlierEntry.value.predicate,
                                        earlierEntry.value.value,
                                    )
                            canMerge(
                                incomingPredicate = entry.value.predicate,
                                incomingValue = entry.value.value,
                                targetPredicate = targetPred,
                                targetValue = targetVal,
                            )
                        }
                        .map { earlierLocal -> earlierLocal to cosine(newVector, vectors[earlierLocal]) }
                        .filter { (_, score) -> score >= threshold }
                        .maxWithOrNull(compareBy<Pair<Int, Double>> { it.second }.thenBy { -it.first })
                if (bestEarlier != null) {
                    val earlierEntry = indexed[bestEarlier.first]
                    val canonical =
                        replacements[earlierEntry.index]
                            ?: Triple(
                                earlierEntry.value.subject,
                                earlierEntry.value.predicate,
                                earlierEntry.value.value,
                            )
                    replacements[entry.index] = canonical
                }
            }
        }

        return observations.mapIndexed { index, observation ->
            replacements[index]?.let { (subject, predicate, value) ->
                observation.copy(subject = subject, predicate = predicate, value = value)
            } ?: observation
        }
    }

    @Suppress("ReturnCount")
    private suspend fun embedChunked(
        embed: suspend (List<String>) -> List<List<Float>>,
        texts: List<String>,
        maxBatchSize: Int,
    ): List<List<Float>>? {
        if (texts.isEmpty()) return emptyList()
        val vectors = ArrayList<List<Float>>(texts.size)
        for (chunk in texts.chunked(maxBatchSize)) {
            val batch =
                try {
                    embed(chunk)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return null
                }
            if (batch.size != chunk.size) return null
            vectors += batch
        }
        return vectors
    }

    /**
     * Guards against three destructive false positives of naive cosine deduplication:
     * 1. Crossing single-valued and additive predicates or unrelated predicate families (e.g. goal vs visited).
     * 2. Reverting legitimate updates on the same single-valued mutable predicate (e.g. location/age changes);
     *    the ledger already supersedes single-valued facts without creating duplicates.
     * 3. Merging negated opposites or values with changed numeric quantities.
     */
    @Suppress("ReturnCount")
    private fun canMerge(
        incomingPredicate: String,
        incomingValue: String,
        targetPredicate: String,
        targetValue: String,
    ): Boolean {
        val incomingAdditive = TemporalFactLedger.isAdditivePredicate(incomingPredicate)
        val targetAdditive = TemporalFactLedger.isAdditivePredicate(targetPredicate)
        if (incomingAdditive != targetAdditive) return false
        // Single-valued mutable state (including synonym predicates) is superseded in TemporalFactLedger;
        // never revert a newer single-valued update back to an older value here.
        if (!incomingAdditive) return false
        val normIncoming = normalize(incomingPredicate)
        val normTarget = normalize(targetPredicate)
        val incomingGroup = PREDICATE_SYNONYM_GROUPS[normIncoming]
        val targetGroup = PREDICATE_SYNONYM_GROUPS[normTarget]
        if (incomingGroup != targetGroup) return false
        if (incomingGroup == null && normIncoming != normTarget) return false
        if (MemoryPolarityDetector.hasNegation(incomingValue) != MemoryPolarityDetector.hasNegation(targetValue)) {
            return false
        }
        if (numericTokens(incomingValue) != numericTokens(targetValue)) return false
        return true
    }

    private fun numericTokens(value: String): List<String> = NUMBER_PATTERN.findAll(normalize(value)).map { it.value }.toList()

    private fun subjectKey(fact: TemporalFactObservation): String = fact.conversationId + "\u0000" + normalize(fact.subject)

    private fun format(observation: TemporalFactObservation): String =
        "${observation.subject} ${observation.predicate}: ${observation.value}"

    private fun cosine(
        left: List<Float>,
        right: List<Float>,
    ): Double {
        if (left.size != right.size || left.isEmpty()) return 0.0
        var dot = 0.0
        var leftSquared = 0.0
        var rightSquared = 0.0
        for (index in left.indices) {
            val a = left[index].toDouble()
            val b = right[index].toDouble()
            dot += a * b
            leftSquared += a * a
            rightSquared += b * b
        }
        val denominator = sqrt(leftSquared * rightSquared)
        return if (denominator == 0.0) 0.0 else (dot / denominator).coerceIn(-1.0, 1.0)
    }

    private fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private const val DEFAULT_THRESHOLD = 0.86
    private const val DEFAULT_EMBED_BATCH_SIZE = 16
    private val NUMBER_PATTERN = Regex("\\d+(?:\\.\\d+)?")
    private val PREDICATE_SYNONYM_GROUPS =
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
}
