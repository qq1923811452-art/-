package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.MemoryLogicalKey
import com.mistbell.tavern.v3.core.memory.MemoryOverride
import com.mistbell.tavern.v3.core.memory.TemporalFactLedger
import com.mistbell.tavern.v3.core.memory.TemporalMemoryFact
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryOverridePersistence
import com.mistbell.tavern.v3.core.storage.MemoryTextPersistence
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactPersistence

sealed interface SessionMemoryLoadResult {
    data class Loaded(
        val entries: List<EffectiveMemory>,
        val revision: Long,
        val overrideIssue: String? = null,
    ) : SessionMemoryLoadResult

    data object Missing : SessionMemoryLoadResult

    data class Unavailable(val safeReason: String) : SessionMemoryLoadResult
}

data class MemoryEditDraft(val subject: String, val predicate: String, val value: String)

sealed interface SessionMemorySaveResult {
    data class Saved(
        val entry: EffectiveMemory,
        val revision: Long,
        val projectionWarning: String? = null,
    ) : SessionMemorySaveResult

    data class Conflict(val currentRevision: Long) : SessionMemorySaveResult

    data object NotFound : SessionMemorySaveResult

    data class Invalid(val safeReason: String) : SessionMemorySaveResult

    data class Failed(val safeReason: String) : SessionMemorySaveResult
}

sealed interface SessionMemoryDeleteResult {
    data class Deleted(
        val factId: String,
        val projectionWarning: String? = null,
    ) : SessionMemoryDeleteResult

    data object NotFound : SessionMemoryDeleteResult

    data class Failed(val safeReason: String) : SessionMemoryDeleteResult
}

sealed interface SessionMemoryRollbackResult {
    data class RolledBack(
        val removedFacts: Int,
        val restoredFacts: Int,
        val removedSceneSummaries: Int,
        val projectionWarning: String? = null,
    ) : SessionMemoryRollbackResult

    data class Failed(val safeReason: String) : SessionMemoryRollbackResult
}

/** Manual revisions never mutate the extraction ledger. All writers use the override path lock. */
class SessionMemoryRepository(
    private val factStore: TemporalFactPersistence,
    private val memoryTextStore: MemoryTextPersistence,
    private val overrideStore: MemoryOverridePersistence,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    fun load(scopeId: String): SessionMemoryLoadResult {
        val loaded = factStore.load()
        if (loaded is TemporalFactLoadResult.Corrupt) {
            return SessionMemoryLoadResult.Unavailable(loaded.safeReason)
        }
        val facts =
            (loaded as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
                .filter { it.conversationId == scopeId }
        val overrides = overrideStore.load()
        val items =
            (overrides as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
                .filter { it.scopeId == scopeId }
        val issue = (overrides as? MemoryOverrideLoadResult.Corrupt)?.safeReason
        return if (facts.isEmpty() && items.isEmpty() && issue == null) {
            SessionMemoryLoadResult.Missing
        } else {
            SessionMemoryLoadResult.Loaded(
                EffectiveMemoryResolver.resolve(facts, items),
                items.maxOfOrNull(MemoryOverride::revision) ?: 0L,
                issue,
            )
        }
    }

    fun saveEdit(
        scopeId: String,
        factId: String,
        expectedRevision: Long,
        draft: MemoryEditDraft,
    ): SessionMemorySaveResult {
        val clean = MemoryEditDraft(draft.subject.trim(), draft.predicate.trim(), draft.value.trim())
        return validateFields(clean) ?: commit(EditRequest(factId, expectedRevision, scopeId, clean))
    }

    /** Keep a revision tombstone: resetting to automatic must not revive stale edit tokens. */
    fun revert(
        factId: String,
        expectedRevision: Long,
    ): SessionMemorySaveResult = commit(EditRequest(factId, expectedRevision))

    /** Scope-checked variant of [revert] for callers working across multiple scopes. */
    fun revert(
        scopeId: String,
        factId: String,
        expectedRevision: Long,
    ): SessionMemorySaveResult = commit(EditRequest(factId, expectedRevision, scopeId))

    /**
     * Soft-deletes (forgets) an active fact so it no longer appears in active memory or prompt
     * retrieval. The closed record stays in the ledger as a tombstone preventing job replay from
     * resurrecting a hallucinated fact.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun deleteFact(
        scopeId: String,
        factId: String,
    ): SessionMemoryDeleteResult {
        val cleanScope = scopeId.trim()
        val cleanFactId = factId.trim()
        if (cleanScope.isEmpty() || cleanFactId.isEmpty()) return SessionMemoryDeleteResult.NotFound

        var deleted = false
        try {
            // Acquire overrideStore lock outer to factStore to preserve strict global lock ordering.
            overrideStore.update { existingOverrides ->
                var targetFact: TemporalMemoryFact? = null
                var allFactsBefore: List<TemporalMemoryFact> = emptyList()
                factStore.update { existingFacts ->
                    allFactsBefore = existingFacts
                    val found =
                        existingFacts.firstOrNull {
                            it.id == cleanFactId && it.conversationId == cleanScope && it.isCurrent
                        } ?: return@update existingFacts
                    targetFact = found
                    deleted = true
                    TemporalFactLedger.retractByIds(
                        existing = existingFacts,
                        conversationId = cleanScope,
                        factIds = setOf(cleanFactId),
                        retractedAtEpochMillis = clockMillis().coerceAtLeast(0L),
                        closedByTurnId = MANUAL_DELETE_TURN_ID,
                    )
                }
                val removed = targetFact ?: return@update existingOverrides
                // Neutralize any active override for the deleted single-valued logical key so a
                // future re-extracted fact on the same key is not overwritten by stale manual text.
                val factsById = allFactsBefore.associateBy(TemporalMemoryFact::id)
                val isAdditive = TemporalFactLedger.isAdditivePredicate(removed.predicate)
                val key = MemoryLogicalKey.of(removed.subject, removed.predicate)
                val matchingGroup =
                    if (isAdditive) {
                        existingOverrides.filter { it.scopeId == cleanScope && it.factId == removed.id }
                    } else {
                        existingOverrides.filter { override ->
                            override.scopeId == cleanScope &&
                                (
                                    override.factId == removed.id ||
                                        (
                                            factsById[override.factId]?.let { origin ->
                                                !TemporalFactLedger.isAdditivePredicate(origin.predicate)
                                            } != false &&
                                                EffectiveMemoryResolver.originalKey(override, factsById) == key
                                        )
                                )
                        }
                    }
                if (matchingGroup.isEmpty() || matchingGroup.all(MemoryOverride::reverted)) {
                    existingOverrides
                } else {
                    val revision = matchingGroup.maxOf(MemoryOverride::revision)
                    if (revision == Long.MAX_VALUE) {
                        existingOverrides
                    } else {
                        val tombstone =
                            MemoryOverride(
                                scopeId = cleanScope,
                                factId = removed.id,
                                subject = removed.subject,
                                predicate = removed.predicate,
                                value = removed.value,
                                revision = revision + 1L,
                                updatedAtEpochMillis = clockMillis().coerceAtLeast(0L),
                                sourceLogicalKey = key,
                                reverted = true,
                            )
                        existingOverrides.filterNot { it in matchingGroup } + tombstone
                    }
                }
            }
        } catch (_: IllegalStateException) {
            return SessionMemoryDeleteResult.Failed("记忆存储不可用，原数据已保留。")
        } catch (_: java.io.IOException) {
            return SessionMemoryDeleteResult.Failed("记忆文件写入失败。")
        } catch (_: IllegalArgumentException) {
            return SessionMemoryDeleteResult.Failed("记忆删除操作校验失败，原数据已保留。")
        }

        if (!deleted) return SessionMemoryDeleteResult.NotFound
        val sync = TemporalFactTextSynchronizer(factStore, memoryTextStore, overrideStore).synchronize()
        return SessionMemoryDeleteResult.Deleted(
            factId = cleanFactId,
            projectionWarning =
                if (sync is TemporalFactTextSyncResult.Skipped) {
                    "记忆已停用，但检索文本尚未同步；同步恢复前不会注入旧记忆。"
                } else {
                    null
                },
        )
    }

    /**
     * Rewinds memories extracted from deleted, edited, or rerolled chat turns.
     *
     * Removes facts originated from [turnIds], restores the latest prior surviving single-valued
     * fact when applicable, cleans up overrides tied to removed fact IDs, removes LLM scene
     * summaries referencing those turns, and re-synchronizes the derived memory text projection.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun rollbackTurns(
        scopeId: String,
        turnIds: Set<String>,
    ): SessionMemoryRollbackResult {
        val cleanScope = scopeId.trim()
        val cleanTurnIds = turnIds.map(String::trim).filter(String::isNotEmpty).toSet()
        if (cleanScope.isEmpty() || cleanTurnIds.isEmpty()) {
            return SessionMemoryRollbackResult.RolledBack(0, 0, 0)
        }

        var removedFactCount = 0
        var restoredFactCount = 0
        try {
            overrideStore.update { existingOverrides ->
                var removedFactIds: Set<String> = emptySet()
                factStore.update { existingFacts ->
                    val removed =
                        existingFacts.filter {
                            it.conversationId == cleanScope && it.sourceTurnId in cleanTurnIds
                        }
                    val hasClosedByRollback =
                        existingFacts.any {
                            it.conversationId == cleanScope && !it.isCurrent && it.closedByTurnId in cleanTurnIds
                        }
                    if (removed.isEmpty() && !hasClosedByRollback) return@update existingFacts
                    removedFactIds = removed.mapTo(HashSet(), TemporalMemoryFact::id)
                    removedFactCount = removed.size
                    val currentBeforeIds =
                        existingFacts
                            .filter { it.conversationId == cleanScope && it.isCurrent }
                            .mapTo(HashSet(), TemporalMemoryFact::id)
                    val rolled = TemporalFactLedger.rollbackTurns(existingFacts, cleanScope, cleanTurnIds)
                    restoredFactCount =
                        rolled.count {
                            it.conversationId == cleanScope && it.isCurrent && it.id !in currentBeforeIds
                        }
                    rolled
                }
                if (removedFactIds.isEmpty()) {
                    existingOverrides
                } else {
                    existingOverrides.filterNot { it.scopeId == cleanScope && it.factId in removedFactIds }
                }
            }
        } catch (_: IllegalStateException) {
            return SessionMemoryRollbackResult.Failed("记忆回滚失败：存储不可用，原数据已保留。")
        } catch (_: java.io.IOException) {
            return SessionMemoryRollbackResult.Failed("记忆回滚失败：文件写入异常。")
        } catch (_: IllegalArgumentException) {
            return SessionMemoryRollbackResult.Failed("记忆回滚校验失败，原数据已保留。")
        }

        val sync = TemporalFactTextSynchronizer(factStore, memoryTextStore, overrideStore).synchronize()
        var removedSummaries = 0
        val summaryRemovalSucceeded =
            runCatching {
                memoryTextStore.update { existingTexts ->
                    val filtered =
                        existingTexts.filterNot { record ->
                            LlmSceneSummaryRecord.referencesAnyTurn(record.id, cleanTurnIds)
                        }
                    removedSummaries = existingTexts.size - filtered.size
                    filtered
                }
            }.isSuccess

        val warning =
            when {
                sync is TemporalFactTextSyncResult.Skipped ->
                    "记忆账本已回滚，但检索文本尚未同步；同步恢复前不会注入旧记忆。"
                !summaryRemovalSucceeded ->
                    "记忆事实已回滚，但部分剧情摘要未能同步清理。"
                else -> null
            }
        return SessionMemoryRollbackResult.RolledBack(
            removedFacts = removedFactCount,
            restoredFacts = restoredFactCount,
            removedSceneSummaries = removedSummaries,
            projectionWarning = warning,
        )
    }

    private data class EditRequest(
        val factId: String,
        val expectedRevision: Long,
        val scopeId: String? = null,
        val draft: MemoryEditDraft? = null,
    )

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private fun commit(request: EditRequest): SessionMemorySaveResult {
        var result: SessionMemorySaveResult = SessionMemorySaveResult.NotFound
        try {
            overrideStore.update { existing ->
                val loaded = factStore.load()
                if (loaded is TemporalFactLoadResult.Corrupt) {
                    result = SessionMemorySaveResult.Failed(loaded.safeReason)
                    return@update existing
                }
                val facts = (loaded as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
                val fact =
                    facts.firstOrNull { it.id == request.factId && it.isCurrent }
                        ?: return@update existing
                if (request.scopeId != null && fact.conversationId != request.scopeId) return@update existing
                val isAdditive = TemporalFactLedger.isAdditivePredicate(fact.predicate)
                val key = MemoryLogicalKey.of(fact.subject, fact.predicate)
                val factsById = facts.associateBy(TemporalMemoryFact::id)
                // Additive predicates allow multiple concurrent current facts with the same
                // (subject, predicate); isolate their overrides per factId so sibling items stay intact.
                val group =
                    if (isAdditive) {
                        existing.filter { it.scopeId == fact.conversationId && it.factId == fact.id }
                    } else {
                        existing.filter { override ->
                            override.scopeId == fact.conversationId &&
                                (
                                    override.factId == fact.id ||
                                        (
                                            factsById[override.factId]?.let { origin ->
                                                !TemporalFactLedger.isAdditivePredicate(origin.predicate)
                                            } != false &&
                                                EffectiveMemoryResolver.originalKey(override, factsById) == key
                                        )
                                )
                        }
                    }
                val revision = group.maxOfOrNull(MemoryOverride::revision) ?: 0L
                if (revision != request.expectedRevision) {
                    result = SessionMemorySaveResult.Conflict(revision)
                    return@update existing
                }
                if (revision == Long.MAX_VALUE) {
                    result = SessionMemorySaveResult.Failed("记忆修订号已达上限。")
                    return@update existing
                }
                val draft = request.draft ?: MemoryEditDraft(fact.subject, fact.predicate, fact.value)
                val replacement =
                    MemoryOverride(
                        scopeId = fact.conversationId,
                        factId = fact.id,
                        subject = draft.subject,
                        predicate = draft.predicate,
                        value = draft.value,
                        revision = revision + 1L,
                        updatedAtEpochMillis = clockMillis().coerceAtLeast(0L),
                        sourceLogicalKey = key,
                        reverted = request.draft == null,
                    )
                val updated = existing.filterNot { it in group } + replacement
                val entry = EffectiveMemoryResolver.resolve(facts, updated).first { it.factId == fact.id }
                result = SessionMemorySaveResult.Saved(entry, replacement.revision)
                updated
            }
        } catch (_: IllegalStateException) {
            return SessionMemorySaveResult.Failed("记忆修订存储不可用，原数据已保留。")
        } catch (_: java.io.IOException) {
            return SessionMemorySaveResult.Failed("记忆修订文件写入失败。")
        } catch (_: IllegalArgumentException) {
            return SessionMemorySaveResult.Failed("记忆修订超出存储限制，原数据已保留。")
        }
        val committed = result as? SessionMemorySaveResult.Saved ?: return result
        // Re-read inside the shared override lock; never project the pre-commit facts/overrides.
        val sync = TemporalFactTextSynchronizer(factStore, memoryTextStore, overrideStore).synchronize()
        return committed.copy(
            projectionWarning =
                if (sync is TemporalFactTextSyncResult.Skipped) {
                    "修订已保存，但检索文本尚未同步；同步恢复前不会注入旧记忆。"
                } else {
                    null
                },
        )
    }

    private fun validateFields(draft: MemoryEditDraft): SessionMemorySaveResult.Invalid? {
        val values = listOf(draft.subject, draft.predicate, draft.value)
        return when {
            values.any(String::isEmpty) -> SessionMemorySaveResult.Invalid("主体、关系、内容都不能为空。")
            values.any { it.length > MemoryOverride.MAX_FIELD_CHARS } ->
                SessionMemorySaveResult.Invalid("单个字段最多 ${MemoryOverride.MAX_FIELD_CHARS} 字符。")
            else -> null
        }
    }

    companion object {
        /** Sentinel closedByTurnId ensuring user-deleted single-valued facts are never resurrected by turn rollback. */
        internal const val MANUAL_DELETE_TURN_ID = "manual:delete"
    }
}
