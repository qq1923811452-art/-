package com.mistbell.tavern.v3.feature.worldbook.core

import kotlin.random.Random

/**
 * Deterministic, budgeted worldbook activation.
 *
 * The planner is stateful only through [WorldbookActivationState]; callers keep one state per
 * character/conversation scope so sticky, cooldown and delay are measured in conversation turns.
 * Recursion is bounded by [maxRecursiveDepth] and cycle-safe because an entry can activate once.
 */
@Suppress("MagicNumber", "ReturnCount", "TooManyFunctions")
class WorldbookPlanner(
    private val randomDouble: () -> Double = { Random.nextDouble() },
) {
    data class Plan(
        val activated: List<ActivatedWorldbookEntry>,
        val droppedByBudget: Int,
    )

    data class ActivationLimits(
        val maxScanDepth: Int = DEFAULT_SCAN_DEPTH,
        val maxBudget: Int = DEFAULT_MAX_BUDGET,
        val maxRecursiveDepth: Int = DEFAULT_RECURSIVE_DEPTH,
    )

    class WorldbookActivationState {
        internal var turn: Int = 0
        internal val lastActivatedTurn = mutableMapOf<String, Int>()
        internal val stickyUntilTurn = mutableMapOf<String, Int>()
        internal val delayedUntilTurn = mutableMapOf<String, Int>()

        fun advanceTurn(): Int {
            turn += 1
            return turn
        }

        fun snapshot(): WorldbookActivationState =
            WorldbookActivationState().also { copy ->
                copy.turn = turn
                copy.lastActivatedTurn.putAll(lastActivatedTurn)
                copy.stickyUntilTurn.putAll(stickyUntilTurn)
                copy.delayedUntilTurn.putAll(delayedUntilTurn)
            }
    }

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "NestedBlockDepth",
        "ComplexCondition",
        "ReturnCount",
        "LoopWithTooManyJumpStatements",
    )
    fun activate(
        entries: List<WorldbookEntry>,
        scanText: String,
        recentTexts: List<String> = emptyList(),
        limits: ActivationLimits = ActivationLimits(),
        state: WorldbookActivationState? = null,
    ): Plan {
        require(limits.maxBudget >= 0) { "maxBudget must be non-negative." }
        require(limits.maxScanDepth >= 0) { "maxScanDepth must be non-negative." }
        require(limits.maxRecursiveDepth >= 0) { "maxRecursiveDepth must be non-negative." }

        val turn = state?.advanceTurn() ?: 0
        val ordered = entries.filterNot(WorldbookEntry::disabled).sortedBy(WorldbookEntry::order)
        var corpus = buildCorpus(scanText, recentTexts, limits.maxScanDepth)
        var loweredCorpus = corpus.lowercase()
        val activated = linkedMapOf<String, ActivatedWorldbookEntry>()
        val activatedGroups = mutableSetOf<String>()
        val droppedByBudget = linkedSetOf<String>()
        var usedBudget = 0

        @Suppress("ReturnCount")
        fun tryActivate(
            entry: WorldbookEntry,
            matched: List<String>,
            carried: Boolean,
            matchedThisTurn: Boolean = !carried,
        ): Boolean {
            if (entry.id in activated) return false
            if (entry.groupName.isNotBlank() && entry.groupName in activatedGroups) return false
            if (!carried && !entry.constant && !passesProbability(entry.probability)) return false
            if (usedBudget + entry.content.length > limits.maxBudget) {
                droppedByBudget += entry.id
                return false
            }
            activated[entry.id] = ActivatedWorldbookEntry(entry, matched, carried)
            usedBudget += entry.content.length
            if (entry.groupName.isNotBlank()) activatedGroups += entry.groupName
            if (state != null && (!carried || matchedThisTurn)) {
                state.lastActivatedTurn[entry.id] = turn
                state.delayedUntilTurn.remove(entry.id)
                val stickySpan = entry.effectiveStickyTurns
                if (stickySpan > 0) state.stickyUntilTurn[entry.id] = turn + stickySpan
            }
            return true
        }

        val attemptedThisTurn = mutableSetOf<String>()
        ordered.filter(WorldbookEntry::constant).forEach { entry ->
            attemptedThisTurn += entry.id
            tryActivate(entry, emptyList(), carried = false)
        }
        if (limits.maxRecursiveDepth > 0) {
            val constantRecursive =
                ordered
                    .filter { it.constant && it.recursive && !it.preventRecursion && it.id in activated }
                    .joinToString(separator = "\n") { it.content }
            if (constantRecursive.isNotBlank()) {
                corpus += "\n" + constantRecursive
                loweredCorpus = corpus.lowercase()
            }
        }

        var recursionDepth = 0
        while (true) {
            val passLoweredCorpus = loweredCorpus
            val currentDepth = recursionDepth
            val candidates =
                ordered.filter { entry ->
                    entry.id !in attemptedThisTurn &&
                        isCandidate(entry, corpus, passLoweredCorpus, turn, currentDepth, state, activated.keys)
                }
            if (candidates.isEmpty()) break
            val newlyActivated = mutableListOf<WorldbookEntry>()
            for (entry in candidates) {
                val delayedDue = (state?.delayedUntilTurn?.get(entry.id) ?: Int.MAX_VALUE) <= turn
                if (entry.groupName.isNotBlank() && entry.groupName in activatedGroups) {
                    if (delayedDue) state?.delayedUntilTurn?.remove(entry.id)
                    attemptedThisTurn += entry.id
                    continue
                }
                val carried = isCarriedBySticky(entry, turn, state)
                val matched = matchingKeys(entry.keys, corpus, loweredCorpus, entry.caseSensitive, entry.matchWholeWords)
                val matchedThisTurn =
                    matched.isNotEmpty() &&
                        matchesSecondaryLogic(entry, corpus, loweredCorpus)
                attemptedThisTurn += entry.id
                if (!carried && !delayedDue && !entry.constant && entry.delay > 0 &&
                    state != null && entry.id !in state.delayedUntilTurn
                ) {
                    state.delayedUntilTurn[entry.id] = turn + entry.delay
                    continue
                }
                // Consume the due delay even if probability or budget rejects activation,
                // preventing zombie retries on every subsequent unrelated turn.
                if (delayedDue) {
                    state?.delayedUntilTurn?.remove(entry.id)
                }
                if (tryActivate(entry, matched, carried, matchedThisTurn)) newlyActivated += entry
            }
            if (newlyActivated.isEmpty() || recursionDepth >= limits.maxRecursiveDepth) break
            val recursiveContent =
                newlyActivated
                    .filter { it.recursive && !it.preventRecursion }
                    .joinToString(separator = "\n") { it.content }
            if (recursiveContent.isBlank()) break
            corpus += "\n" + recursiveContent
            loweredCorpus = corpus.lowercase()
            recursionDepth += 1
        }

        return Plan(activated.values.toList(), droppedByBudget.size)
    }

    fun buildCorpus(
        current: String,
        recentTexts: List<String>,
        maxScanDepth: Int,
    ): String =
        buildString {
            appendLine(current)
            recentTexts.takeLast(maxScanDepth.coerceAtLeast(0)).forEach(::appendLine)
        }

    fun matchingKeys(
        keys: List<String>,
        text: String,
    ): List<String> = matchingKeys(keys, text, text.lowercase(), caseSensitive = false, matchWholeWords = false)

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun matchingKeys(
        keys: List<String>,
        text: String,
        loweredText: String,
        caseSensitive: Boolean,
        matchWholeWords: Boolean,
    ): List<String> {
        val haystack = if (caseSensitive) text else loweredText
        return keys.filter { key ->
            val parsedRegex = parseJsRegexLiteral(key)
            if (parsedRegex != null) {
                val (expression, flags) = parsedRegex
                val cacheKey = if (flags.isEmpty()) "raw:$expression" else "raw:$expression/$flags"
                val regex =
                    cachedRegex(cacheKey) {
                        val options =
                            buildSet {
                                if (flags.isEmpty()) {
                                    // Preserve Mistbell default for bare /pattern/ without explicit flags.
                                    if (!caseSensitive) add(RegexOption.IGNORE_CASE)
                                } else {
                                    if ('i' in flags) add(RegexOption.IGNORE_CASE)
                                    if ('m' in flags) add(RegexOption.MULTILINE)
                                    if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
                                }
                            }
                        runCatching { Regex(expression, options) }.getOrNull()
                    }
                val literalTarget = if (caseSensitive) key else key.lowercase()
                return@filter regex?.containsMatchIn(text) ?: haystack.contains(literalTarget)
            }
            val needle = if (caseSensitive) key else key.lowercase()
            when {
                needle.contains('*') -> {
                    val parts = needle.split('*')
                    if (parts.all(String::isEmpty)) return@filter false
                    val expression = parts.joinToString(".*") { Regex.escape(it) }
                    val cacheKey = if (caseSensitive) "wild-cs:$expression" else "wild:$expression"
                    val regex =
                        cachedRegex(cacheKey) {
                            val opts =
                                buildSet {
                                    if (!caseSensitive) add(RegexOption.IGNORE_CASE)
                                    add(RegexOption.DOT_MATCHES_ALL)
                                }
                            runCatching { Regex(expression, opts) }.getOrNull()
                        }
                    regex?.containsMatchIn(haystack) ?: haystack.contains(needle.replace("*", ""))
                }

                matchWholeWords -> containsWholeWordCjkSafe(haystack, needle)
                else -> haystack.contains(needle)
            }
        }
    }

    private fun parseJsRegexLiteral(key: String): Pair<String, String>? {
        if (key.length < 3 || !key.startsWith("/")) return null
        var closingSlash = -1
        var index = key.length - 1
        while (index > 0) {
            val ch = key[index]
            if (ch == '/') {
                // Ensure the closing slash itself is not escaped by an odd number of backslashes.
                var backslashes = 0
                var probe = index - 1
                while (probe >= 0 && key[probe] == '\\') {
                    backslashes++
                    probe--
                }
                if (backslashes % 2 == 0) {
                    closingSlash = index
                    break
                }
            } else if (ch !in JS_REGEX_FLAGS) {
                return null
            }
            index--
        }
        if (closingSlash <= 1) return null
        val expression = key.substring(1, closingSlash)
        val flags = key.substring(closingSlash + 1)
        return expression to flags
    }

    private fun containsWholeWordCjkSafe(
        haystack: String,
        needle: String,
    ): Boolean {
        if (needle.isEmpty()) return false
        val checkStart = isAsciiWordChar(needle.first())
        val checkEnd = isAsciiWordChar(needle.last())
        if (!checkStart && !checkEnd) return haystack.contains(needle)
        var from = 0
        while (true) {
            val idx = haystack.indexOf(needle, from)
            if (idx < 0) return false
            val startOk = !checkStart || idx == 0 || !isAsciiWordChar(haystack[idx - 1])
            val after = idx + needle.length
            val endOk = !checkEnd || after >= haystack.length || !isAsciiWordChar(haystack[after])
            if (startOk && endOk) return true
            from = idx + 1
        }
    }

    private fun isAsciiWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'

    private fun matchesSecondaryLogic(
        entry: WorldbookEntry,
        corpus: String,
        loweredCorpus: String,
    ): Boolean {
        if (!entry.requireSecondaryMatch || entry.secondaryKeys.isEmpty()) return true
        val matched = matchingKeys(entry.secondaryKeys, corpus, loweredCorpus, entry.caseSensitive, entry.matchWholeWords)
        return when (entry.selectiveLogic) {
            SelectiveLogic.AND_ANY -> matched.isNotEmpty()
            SelectiveLogic.AND_ALL -> matched.size == entry.secondaryKeys.size
            SelectiveLogic.NOT_ANY -> matched.isEmpty()
            SelectiveLogic.NOT_ALL -> matched.size < entry.secondaryKeys.size
        }
    }

    fun groupByPosition(activated: List<ActivatedWorldbookEntry>): Map<String, List<ActivatedWorldbookEntry>> =
        activated.groupBy { it.entry.insertPosition }

    fun groupByDepth(activated: List<ActivatedWorldbookEntry>): Map<Pair<Int, String>, List<ActivatedWorldbookEntry>> =
        activated
            .filter { it.entry.insertPosition == WorldbookPositions.DEPTH || it.entry.depth > 0 }
            .groupBy { it.entry.depth.coerceIn(0, MAX_DEPTH) to it.entry.depthRole }

    fun totalCharacters(activated: List<ActivatedWorldbookEntry>): Int = activated.sumOf { it.entry.content.length }

    @Suppress("CyclomaticComplexMethod", "ComplexCondition", "LongParameterList")
    private fun isCandidate(
        entry: WorldbookEntry,
        corpus: String,
        loweredCorpus: String,
        turn: Int,
        recursionDepth: Int,
        state: WorldbookActivationState?,
        activatedIds: Set<String>,
    ): Boolean {
        if (entry.id in activatedIds) return false
        val carried = isCarriedBySticky(entry, turn, state)
        val delayedUntil = state?.delayedUntilTurn?.get(entry.id) ?: Int.MAX_VALUE
        val delayedDue = delayedUntil <= turn
        val delayPending = (state?.delayedUntilTurn?.get(entry.id) ?: Int.MIN_VALUE) > turn
        if (!carried && !delayedDue) {
            if (recursionDepth > 0 && entry.excludeRecursion) return false
            if (recursionDepth == 0 && entry.delayUntilRecursion) return false
        }
        val primaryMatch =
            entry.keys.isNotEmpty() &&
                matchingKeys(entry.keys, corpus, loweredCorpus, entry.caseSensitive, entry.matchWholeWords).isNotEmpty()
        val secondaryMatch = matchesSecondaryLogic(entry, corpus, loweredCorpus)
        val matchesNow = primaryMatch && secondaryMatch
        val lastActivated = state?.lastActivatedTurn?.get(entry.id) ?: Int.MIN_VALUE
        val stickyEnd = state?.stickyUntilTurn?.get(entry.id) ?: Int.MIN_VALUE
        val cooldownAnchor = maxOf(lastActivated, stickyEnd)
        val cooldownOk =
            carried || delayedDue || entry.constant ||
                cooldownAnchor == Int.MIN_VALUE || turn - cooldownAnchor > entry.cooldown
        return (carried || delayedDue || (matchesNow && !delayPending)) && cooldownOk
    }

    private fun isCarriedBySticky(
        entry: WorldbookEntry,
        turn: Int,
        state: WorldbookActivationState?,
    ): Boolean {
        if (entry.effectiveStickyTurns <= 0 || state == null) return false
        val last = state.lastActivatedTurn[entry.id] ?: Int.MIN_VALUE
        val until = state.stickyUntilTurn[entry.id] ?: Int.MIN_VALUE
        return turn > last && turn <= until
    }

    private fun passesProbability(probability: Double): Boolean =
        when {
            probability >= 1.0 -> true
            probability <= 0.0 -> false
            else -> randomDouble() < probability.coerceIn(0.0, 1.0)
        }

    companion object {
        const val DEFAULT_MAX_BUDGET = 16_000
        const val DEFAULT_SCAN_DEPTH = 3
        const val DEFAULT_RECURSIVE_DEPTH = 4
        const val MAX_DEPTH = 10

        private val regexCache =
            object : LinkedHashMap<String, Regex?>(
                CACHE_INITIAL_CAPACITY,
                CACHE_LOAD_FACTOR,
                true,
            ) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex?>?): Boolean = size > MAX_REGEX_CACHE_ENTRIES
            }
        private val regexCacheLock = Any()
        private const val MAX_REGEX_CACHE_ENTRIES = 256
        internal const val MAX_REGEX_CACHE_ENTRIES_FOR_TEST = MAX_REGEX_CACHE_ENTRIES
        private const val CACHE_INITIAL_CAPACITY = 16
        private const val CACHE_LOAD_FACTOR = 0.75f
        private val JS_REGEX_FLAGS = setOf('g', 'i', 'm', 's', 'u', 'y')

        internal fun regexCacheSizeForTest(): Int = synchronized(regexCacheLock) { regexCache.size }

        internal fun regexCacheContainsForTest(key: String): Boolean = synchronized(regexCacheLock) { regexCache.containsKey(key) }

        internal fun clearRegexCacheForTest() {
            synchronized(regexCacheLock) { regexCache.clear() }
        }

        private fun cachedRegex(
            key: String,
            create: () -> Regex?,
        ): Regex? =
            synchronized(regexCacheLock) {
                if (regexCache.containsKey(key)) {
                    regexCache[key]
                } else {
                    create().also { regexCache[key] = it }
                }
            }
    }
}
