package com.mistbell.tavern.v3.feature.worldbook

import com.mistbell.tavern.v3.feature.worldbook.core.WorldbookEntry
import com.mistbell.tavern.v3.feature.worldbook.core.WorldbookPlanner
import com.mistbell.tavern.v3.feature.worldbook.core.WorldbookPositions
import kotlin.random.Random

/**
 * Per-conversation activation history. Keep one instance per character/session scope.
 * Sticky entries carry for one subsequent turn; delay and cooldown are measured in turns.
 */
class WorldBookActivationState internal constructor() {
    internal val plannerState = WorldbookPlanner.WorldbookActivationState()

    internal var turn: Int
        get() = plannerState.turn
        set(value) {
            plannerState.turn = value
        }

    internal val lastActivatedTurn: MutableMap<String, Int>
        get() = plannerState.lastActivatedTurn

    internal val stickyUntilTurn: MutableMap<String, Int>
        get() = plannerState.stickyUntilTurn

    internal val delayedUntilTurn: MutableMap<String, Int>
        get() = plannerState.delayedUntilTurn

    internal fun advanceTurn(): Int = plannerState.advanceTurn()

    internal fun reset() {
        plannerState.turn = 0
        plannerState.lastActivatedTurn.clear()
        plannerState.stickyUntilTurn.clear()
        plannerState.delayedUntilTurn.clear()
    }

    internal fun snapshot(): WorldBookActivationState =
        WorldBookActivationState().also { copy ->
            copy.turn = turn
            copy.lastActivatedTurn.putAll(lastActivatedTurn)
            copy.stickyUntilTurn.putAll(stickyUntilTurn)
            copy.delayedUntilTurn.putAll(delayedUntilTurn)
        }
}

data class WorldBookActivationReport(
    val activatedEntries: List<ActivatedWorldBookEntry>,
    val droppedByBudget: Int,
)

/** Keyword activation and budget handling, backed by the independent 3.0 planner. */
class LocalWorldBookService(
    private val randomDouble: () -> Double = { Random.nextDouble() },
) {
    private val planner = WorldbookPlanner(randomDouble)

    fun activateEntries(
        entries: List<WorldBookEntry>,
        scanText: String,
        maxBudget: Int = DEFAULT_MAX_BUDGET,
        recentTexts: List<String> = emptyList(),
        maxDepth: Int = DEFAULT_SCAN_DEPTH,
        maxRecursiveDepth: Int = DEFAULT_RECURSIVE_DEPTH,
        state: WorldBookActivationState? = null,
    ): List<ActivatedWorldBookEntry> =
        activateEntriesWithReport(
            entries,
            scanText,
            maxBudget,
            recentTexts,
            maxDepth,
            maxRecursiveDepth,
            state,
        ).activatedEntries

    fun activateEntriesWithReport(
        entries: List<WorldBookEntry>,
        scanText: String,
        maxBudget: Int = DEFAULT_MAX_BUDGET,
        recentTexts: List<String> = emptyList(),
        maxDepth: Int = DEFAULT_SCAN_DEPTH,
        maxRecursiveDepth: Int = DEFAULT_RECURSIVE_DEPTH,
        state: WorldBookActivationState? = null,
    ): WorldBookActivationReport {
        val limits =
            WorldbookPlanner.ActivationLimits(
                maxScanDepth = maxDepth,
                maxBudget = maxBudget,
                maxRecursiveDepth = maxRecursiveDepth,
            )
        val bookIdByEntryId = entries.associate { it.id to it.bookId }
        val plan =
            planner.activate(
                entries = entries.mapNotNull(::toPlannerEntry),
                scanText = scanText,
                recentTexts = recentTexts,
                limits = limits,
                state = state?.plannerState,
            )
        return WorldBookActivationReport(
            activatedEntries =
                plan.activated.map { activated ->
                    ActivatedWorldBookEntry(
                        fromPlannerEntry(activated.entry, bookIdByEntryId[activated.entry.id].orEmpty()),
                        activated.matchedKeys,
                    )
                },
            droppedByBudget = plan.droppedByBudget,
        )
    }

    fun matchingKeys(
        keys: List<String>,
        text: String,
    ): List<String> = planner.matchingKeys(keys, text)

    fun buildScanCorpus(
        current: String,
        recentTexts: List<String> = emptyList(),
        maxDepth: Int = DEFAULT_SCAN_DEPTH,
    ): String = planner.buildCorpus(current, recentTexts, maxDepth)

    fun groupByPlacement(entries: List<ActivatedWorldBookEntry>): Map<String, List<ActivatedWorldBookEntry>> =
        entries.groupBy { it.entry.insertPosition }

    fun groupByDepth(entries: List<ActivatedWorldBookEntry>): Map<Pair<Int, String>, List<ActivatedWorldBookEntry>> =
        entries
            .filter { it.entry.insertPosition == WorldBookPlacement.POSITION_DEPTH || it.entry.depth > 0 }
            .groupBy { it.entry.depth.coerceIn(0, 10) to it.entry.depthRole }

    fun calculateTotalChars(entries: List<ActivatedWorldBookEntry>): Int = entries.sumOf { it.entry.content.length }

    fun buildScanText(
        userMessage: String,
        recentMessages: List<String> = emptyList(),
        maxMessages: Int = 5,
    ): String =
        buildString {
            appendLine(userMessage)
            appendLine()
            recentMessages.takeLast(maxMessages.coerceAtLeast(0)).forEach(::appendLine)
        }

    private fun toPlannerEntry(entry: WorldBookEntry): WorldbookEntry? {
        if (entry.id.isBlank() || entry.content.isBlank()) return null
        val position =
            entry.insertPosition.takeIf { it in WorldbookPositions.supportedPositions }
                ?: WorldbookPositions.BEFORE_PROMPT
        val depthRole =
            when (entry.depthRole) {
                WorldbookPositions.ROLE_USER -> WorldbookPositions.ROLE_USER
                WorldbookPositions.ROLE_ASSISTANT -> WorldbookPositions.ROLE_ASSISTANT
                else -> WorldbookPositions.ROLE_SYSTEM
            }
        return WorldbookEntry(
            id = entry.id,
            comment = entry.comment,
            keys = entry.keys.map(String::trim).filter(String::isNotEmpty),
            secondaryKeys = entry.secondaryKeys.map(String::trim).filter(String::isNotEmpty),
            requireSecondaryMatch = entry.requireSecondaryMatch,
            recursive = entry.recursive,
            content = entry.content,
            constant = entry.constant,
            disabled = entry.disable,
            order = entry.order,
            insertPosition = position,
            depth = entry.depth.coerceAtLeast(0),
            probability = entry.probability.takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 1.0,
            depthRole = depthRole,
            sticky = entry.effectiveStickyTurns > 0,
            stickyTurns = entry.effectiveStickyTurns,
            cooldown = entry.cooldown.coerceAtLeast(0),
            delay = entry.delay.coerceAtLeast(0),
            groupName = entry.groupName,
            selectiveLogic = entry.selectiveLogic,
            preventRecursion = entry.preventRecursion,
            excludeRecursion = entry.excludeRecursion,
            delayUntilRecursion = entry.delayUntilRecursion,
            caseSensitive = entry.caseSensitive,
            matchWholeWords = entry.matchWholeWords,
        )
    }

    private fun fromPlannerEntry(
        entry: WorldbookEntry,
        bookId: String,
    ): WorldBookEntry =
        WorldBookEntry(
            id = entry.id,
            bookId = bookId,
            comment = entry.comment,
            keys = entry.keys,
            secondaryKeys = entry.secondaryKeys,
            requireSecondaryMatch = entry.requireSecondaryMatch,
            recursive = entry.recursive,
            content = entry.content,
            constant = entry.constant,
            disable = entry.disabled,
            order = entry.order,
            insertPosition = entry.insertPosition,
            depth = entry.depth,
            probability = entry.probability,
            depthRole = entry.depthRole,
            sticky = entry.effectiveStickyTurns > 0,
            stickyTurns = entry.effectiveStickyTurns,
            cooldown = entry.cooldown,
            delay = entry.delay,
            groupName = entry.groupName,
            selectiveLogic = entry.selectiveLogic,
            preventRecursion = entry.preventRecursion,
            excludeRecursion = entry.excludeRecursion,
            delayUntilRecursion = entry.delayUntilRecursion,
            caseSensitive = entry.caseSensitive,
            matchWholeWords = entry.matchWholeWords,
        )

    companion object {
        const val DEFAULT_MAX_BUDGET = 16_000
        const val MIN_MAX_BUDGET = 4_000
        const val MAX_MAX_BUDGET = 64_000
        const val DEFAULT_SCAN_DEPTH = 3
        const val DEFAULT_RECURSIVE_DEPTH = 4
    }
}
