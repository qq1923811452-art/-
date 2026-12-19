package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.TemporalFactObservation
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import org.junit.Assert.assertEquals
import org.junit.Test

/** Verifies optimistic CAS protection for lock-free semantic deduplication. */
class TemporalFactExtractionDedupCasTest {
    private val rawObs =
        listOf(
            TemporalFactObservation(
                conversationId = "role-1",
                sourceTurnId = "t2",
                subject = "用户",
                predicate = "enjoys",
                value = "红茶",
                observedAtEpochMillis = 2_000L,
            ),
        )

    private val alignedObs =
        listOf(
            rawObs.single().copy(predicate = "likes", value = "乌龙茶"),
        )

    private val factA =
        TemporalMemoryFact(
            id = "fact-a",
            conversationId = "role-1",
            sourceTurnId = "t1",
            subject = "用户",
            predicate = "likes",
            value = "乌龙茶",
            observedAtEpochMillis = 1_000L,
            validFromEpochMillis = 1_000L,
        )

    @Test
    fun lockFreeDedupAppliesWhenActiveFactSetMatchesBaseline() {
        val chosen =
            TemporalFactExtractionPipeline.resolveObservationsWithCas(
                currentFacts = listOf(factA),
                rawObservations = rawObs,
                deduplicatedObservations = alignedObs,
                dedupBaselineActiveIds = setOf("fact-a"),
            )
        assertEquals(alignedObs, chosen)
    }

    @Test
    fun lockFreeDedupFallsBackToRawObservationsWhenConcurrentDeleteOccurs() {
        // User deleted fact-a while lock-free embedding was running.
        val deletedFactA = factA.copy(validUntilEpochMillis = 1_500L)
        val chosen =
            TemporalFactExtractionPipeline.resolveObservationsWithCas(
                currentFacts = listOf(deletedFactA),
                rawObservations = rawObs,
                deduplicatedObservations = alignedObs,
                dedupBaselineActiveIds = setOf("fact-a"),
            )
        assertEquals(rawObs, chosen)
    }

    @Test
    fun lockFreeDedupFallsBackToRawObservationsWhenConcurrentInsertOccurs() {
        val concurrentFactB =
            TemporalMemoryFact(
                id = "fact-b",
                conversationId = "role-1",
                sourceTurnId = "t1b",
                subject = "用户",
                predicate = "likes",
                value = "绿茶",
                observedAtEpochMillis = 1_500L,
                validFromEpochMillis = 1_500L,
            )
        val chosen =
            TemporalFactExtractionPipeline.resolveObservationsWithCas(
                currentFacts = listOf(factA.copy(validUntilEpochMillis = 1_500L), concurrentFactB),
                rawObservations = rawObs,
                deduplicatedObservations = alignedObs,
                dedupBaselineActiveIds = setOf("fact-a"),
            )
        assertEquals(rawObs, chosen)
    }
}
