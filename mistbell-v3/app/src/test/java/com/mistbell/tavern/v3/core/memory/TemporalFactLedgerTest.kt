package com.mistbell.tavern.v3.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemporalFactLedgerTest {
    @Test
    fun changedValueClosesPreviousFactButPreservesHistoryAndProvenance() {
        val first = observation(turn = "turn-1", value = "tea", at = 100L)
        val changed = observation(turn = "turn-2", value = "coffee", at = 200L)

        val afterFirst = TemporalFactLedger.apply(emptyList(), listOf(first))
        val afterChange = TemporalFactLedger.apply(afterFirst, listOf(changed))

        assertEquals(2, afterChange.size)
        val old = afterChange.single { it.value == "tea" }
        val current = afterChange.single { it.value == "coffee" }
        assertEquals("turn-1", old.sourceTurnId)
        assertEquals(200L, old.validUntilEpochMillis)
        assertFalse(old.isCurrent)
        assertEquals("turn-2", current.sourceTurnId)
        assertEquals(200L, current.validFromEpochMillis)
        assertNull(current.validUntilEpochMillis)
        assertTrue(current.isCurrent)
    }

    @Test
    fun replayingSameObservationIsIdempotent() {
        val item = observation(turn = "turn-1", value = "tea", at = 100L)
        val once = TemporalFactLedger.apply(emptyList(), listOf(item))
        val twice = TemporalFactLedger.apply(once, listOf(item))

        assertEquals(once, twice)
    }

    @Test
    fun sameCurrentValueDoesNotCreateDuplicateCurrentFact() {
        val first = observation(turn = "turn-1", subject = "User", predicate = "Likes", value = "Tea", at = 100L)
        val repeated = observation(turn = "turn-2", subject = " user ", predicate = "LIKES", value = "tea", at = 200L)

        val facts = TemporalFactLedger.apply(emptyList(), listOf(first, repeated))

        assertEquals(1, facts.size)
        assertTrue(facts.single().isCurrent)
        assertEquals("turn-1", facts.single().sourceTurnId)
    }

    @Test
    fun factsFromDifferentConversationsDoNotCloseEachOthersHistory() {
        val firstConversation =
            observation(
                turn = "turn-1",
                conversation = "conversation-1",
                value = "tea",
                at = 100L,
            )
        val secondConversation =
            observation(
                turn = "turn-2",
                conversation = "conversation-2",
                value = "coffee",
                at = 200L,
            )

        val facts =
            TemporalFactLedger.apply(
                TemporalFactLedger.apply(emptyList(), listOf(firstConversation)),
                listOf(secondConversation),
            )

        assertEquals(2, facts.size)
        assertTrue(facts.all { it.isCurrent })
        assertEquals(setOf("conversation-1", "conversation-2"), facts.map { it.conversationId }.toSet())
        assertNull(facts.single { it.conversationId == "conversation-1" }.validUntilEpochMillis)
        assertNull(facts.single { it.conversationId == "conversation-2" }.validUntilEpochMillis)
    }

    @Test
    fun conflictingObservationsAtSameMillisecondDoNotCreateZeroLengthHistory() {
        val tea = observation(turn = "turn-1", value = "tea", at = 100L)
        val coffee = observation(turn = "turn-2", value = "coffee", at = 100L)

        val forward = TemporalFactLedger.apply(emptyList(), listOf(tea, coffee))
        val reversed = TemporalFactLedger.apply(emptyList(), listOf(coffee, tea))

        assertEquals(1, forward.size)
        assertEquals(forward, reversed)
        assertEquals("tea", forward.single().value)
        assertTrue(forward.single().isCurrent)
        assertNull(forward.single().validUntilEpochMillis)
        assertEquals(forward, TemporalFactLedger.apply(forward, listOf(coffee)))
    }

    @Test
    fun sourceTurnContributesToStableIdentity() {
        val first = observation(turn = "turn-1", value = "tea", at = 100L)
        val second = observation(turn = "turn-2", value = "tea", at = 100L)

        assertNotEquals(TemporalFactLedger.stableId(first), TemporalFactLedger.stableId(second))
    }

    @Test
    fun stableIdentityIsUnambiguousWhenIdentifiersContainNul() {
        val first =
            observation(
                turn = "turn",
                conversation = "conversation\u0000part",
                value = "tea",
                at = 100L,
            )
        val second =
            observation(
                turn = "part\u0000turn",
                conversation = "conversation",
                value = "tea",
                at = 100L,
            )

        assertNotEquals(TemporalFactLedger.stableId(first), TemporalFactLedger.stableId(second))
    }

    @Test
    fun indexedReductionPreservesIndependentPredicatesAcrossLargeBatch() {
        val observations =
            (1..1_000).map { index ->
                observation(
                    turn = "turn-$index",
                    subject = if (index % 2 == 0) "user" else "assistant",
                    predicate = if (index % 3 == 0) "location" else "role",
                    value = "value-$index",
                    at = index.toLong(),
                )
            }

        val facts = TemporalFactLedger.apply(emptyList(), observations)

        assertEquals(1_000, facts.size)
        assertEquals(1_000, facts.map { it.id }.toSet().size)
        assertEquals(4, facts.count { it.isCurrent })
        assertTrue(facts.all { it.validUntilEpochMillis == null || it.validUntilEpochMillis >= it.validFromEpochMillis })
    }

    @Test
    fun additivePredicateKeepsEveryDistinctCurrentValue() {
        val sword = observation(turn = "turn-1", predicate = "has_item", value = "sword", at = 100L)
        val shield = observation(turn = "turn-2", predicate = "has_item", value = "shield", at = 200L)

        val facts = TemporalFactLedger.apply(TemporalFactLedger.apply(emptyList(), listOf(sword)), listOf(shield))

        assertEquals(2, facts.size)
        assertTrue(facts.all(TemporalMemoryFact::isCurrent))
        assertEquals(setOf("sword", "shield"), facts.map { it.value }.toSet())

        val potion = observation(turn = "turn-3", predicate = "has_item", value = "potion", at = 100L)
        val map = observation(turn = "turn-4", predicate = "has_item", value = "map", at = 100L)
        val sameMoment = TemporalFactLedger.apply(facts, listOf(potion, map))
        assertEquals(4, sameMoment.size)
        assertTrue(sameMoment.all(TemporalMemoryFact::isCurrent))
    }

    @Test
    fun additivePredicateStillSkipsDuplicateCurrentValue() {
        val first = observation(turn = "turn-1", predicate = "has_item", value = "sword", at = 100L)
        val repeated = observation(turn = "turn-2", predicate = "has_item", value = "SWORD", at = 200L)

        val facts = TemporalFactLedger.apply(TemporalFactLedger.apply(emptyList(), listOf(first)), listOf(repeated))

        assertEquals(1, facts.size)
        assertEquals("turn-1", facts.single().sourceTurnId)
    }

    @Test
    fun chineseAdditivePredicateKeepsMultipleSkills() {
        val sword = observation(turn = "turn-1", predicate = "技能", value = "剑术", at = 100L)
        val shield = observation(turn = "turn-2", predicate = "技能", value = "盾术", at = 200L)

        val facts = TemporalFactLedger.apply(TemporalFactLedger.apply(emptyList(), listOf(sword)), listOf(shield))

        assertEquals(2, facts.size)
        assertTrue(facts.all(TemporalMemoryFact::isCurrent))
    }

    @Suppress("LongParameterList")
    private fun observation(
        turn: String,
        conversation: String = "conversation-1",
        subject: String = "user",
        predicate: String = "location",
        value: String,
        at: Long,
    ) = TemporalFactObservation(
        conversationId = conversation,
        sourceTurnId = turn,
        subject = subject,
        predicate = predicate,
        value = value,
        observedAtEpochMillis = at,
    )
}
