package com.mistbell.tavern.v3.feature.chat

import android.content.SharedPreferences
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.settings.getIntCompat
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.feature.worldbook.LocalWorldBookService
import com.mistbell.tavern.v3.feature.worldbook.WorldBookActivationReport
import com.mistbell.tavern.v3.feature.worldbook.WorldBookActivationState
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry
import com.mistbell.tavern.v3.feature.worldbook.WorldBookParser
import java.security.MessageDigest

/**
 * Owns the existing per-turn worldbook activation and activation-state persistence.
 */
internal class ChatWorldBookActivationCoordinator(
    private val settings: SharedPreferences,
    private val diagnosticStore: DiagnosticLogStore,
) {
    fun activate(
        localEntries: List<WorldBookEntry>,
        selectedCard: CharacterCard?,
        scanText: String,
        recentTexts: List<String>,
        state: WorldBookActivationState,
        stateKey: String,
        onBudgetExceeded: (Int) -> Unit,
    ): WorldBookActivationReport {
        val effectiveBudget =
            settings
                .getIntCompat("worldbook_max_chars", LocalWorldBookService.DEFAULT_MAX_BUDGET)
                .coerceIn(LocalWorldBookService.MIN_MAX_BUDGET, LocalWorldBookService.MAX_MAX_BUDGET)
        val report =
            LocalWorldBookService().activateEntriesWithReport(
                entries = localEntries + embeddedEntries(selectedCard),
                scanText = scanText,
                recentTexts = recentTexts,
                maxDepth = recentTexts.size.coerceAtLeast(LocalWorldBookService.DEFAULT_SCAN_DEPTH),
                maxBudget = effectiveBudget,
                state = state,
            )
        diagnosticStore.info(
            "worldbook.activated",
            "count=${report.activatedEntries.size}; " +
                "chars=${report.activatedEntries.sumOf { it.entry.content.length }}; " +
                "effectiveBudget=$effectiveBudget; dropped=${report.droppedByBudget}; source=${localEntries.size}",
        )
        if (report.droppedByBudget > 0) {
            diagnosticStore.warn(
                "worldbook.budget_dropped",
                "count=${report.droppedByBudget}; effectiveBudget=$effectiveBudget",
            )
            onBudgetExceeded(report.droppedByBudget)
        }
        runCatching {
            val stateJson =
                org.json.JSONObject()
                    .put("turn", state.turn)
                    .put("lastActivatedTurn", org.json.JSONObject(state.lastActivatedTurn.mapValues { it.value as Any }))
                    .put("stickyUntilTurn", org.json.JSONObject(state.stickyUntilTurn.mapValues { it.value as Any }))
                    .put("delayedUntilTurn", org.json.JSONObject(state.delayedUntilTurn.mapValues { it.value as Any }))
            settings.edit().putString(stateKey, stateJson.toString()).apply()
        }.onFailure { error ->
            diagnosticStore.warn(
                "worldbook.state_persist_failed",
                "reason=${error::class.java.simpleName}",
            )
        }
        return report
    }

    private fun embeddedEntries(selectedCard: CharacterCard?): List<WorldBookEntry> =
        selectedCard?.let(CharacterBookEntryCache::entries).orEmpty()
}

/** Parses a character's embedded worldbook once per (cardName, rawJson) with deterministic bookId. */
private object CharacterBookEntryCache {
    private const val MAX_ENTRIES = 8
    private const val CACHE_LOAD_FACTOR = 0.75f
    private const val BOOK_HASH_CHARS = 16

    private val cache =
        object : LinkedHashMap<Pair<String, String>, List<WorldBookEntry>>(MAX_ENTRIES, CACHE_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, List<WorldBookEntry>>?): Boolean =
                size > MAX_ENTRIES
        }

    @Synchronized
    fun entries(card: CharacterCard): List<WorldBookEntry> {
        val raw = card.characterBookJson?.takeIf(String::isNotBlank) ?: return emptyList()
        val key = card.name to raw
        return cache[key] ?: run {
            val bookHash =
                MessageDigest.getInstance("SHA-256")
                    .digest(raw.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                    .take(BOOK_HASH_CHARS)
            val stableBookId = "character-book:${card.name}:$bookHash"
            runCatching {
                WorldBookParser.parse(raw, "角色卡：${card.name}")?.entries.orEmpty().map { entry ->
                    entry.copy(
                        id = "character-book:${card.name}:${entry.id}",
                        bookId = stableBookId,
                    )
                }
            }.getOrDefault(emptyList()).also { cache[key] = it }
        }
    }
}
