package com.mistbell.tavern.v3.feature.memory

import com.mistbell.tavern.v3.core.memory.EligibleConversationTurn
import com.mistbell.tavern.v3.core.memory.MemoryBatchPolicy
import java.security.MessageDigest

/** Queue state transitions are persisted before work is dispatched. */
@Suppress("TooManyFunctions") // Keep queue transitions and claim validation behind the same shared lock.
class MemoryExtractionJobRepository(
    private val store: MemoryExtractionJobPersistence,
    private val scopeRegistry: MemoryExtractionScopeRegistry = store.scopeRegistry ?: InMemoryExtractionScopeRegistry(),
) {
    fun enqueue(job: MemoryExtractionJob): Boolean =
        synchronized(QUEUE_LOCK) {
            check(!scopeBlocked(job.conversationId)) { "Extraction scope has migrated or migration is pending." }
            val jobs = read()
            val existing = jobs.firstOrNull { it.id == job.id }
            if (existing != null) {
                require(existing == job) { "Extraction job ID collision." }
                return false
            }
            val incomingTurns = job.turnIds.toSet()
            val overlapsExisting =
                jobs.any { other ->
                    other.historyScopeId == job.historyScopeId &&
                        other.turnIds.any { it in incomingTurns }
                }
            if (overlapsExisting) return false
            val compacted =
                if (jobs.size >= MemoryExtractionJobCodec.MAX_JOBS) {
                    pruneOldestTerminalJobs(jobs, targetSize = MemoryExtractionJobCodec.MAX_JOBS - 1)
                } else {
                    jobs
                }
            require(compacted.size < MemoryExtractionJobCodec.MAX_JOBS) { "Extraction queue is full." }
            store.save(compacted + job)
            return true
        }

    /**
     * Atomically plans and enqueues the next unclaimed batch for [historyScopeId] under [QUEUE_LOCK].
     * Set [flushPartialBatch] to true when switching chats, leaving a session, or triggering a manual
     * flush so trailing 1-2 turns are not stranded waiting for a full 3-turn batch.
     *
     * Permanently failed jobs remain in [covered] so a single dead-letter batch never deadlocks
     * subsequent turns by repeatedly hitting the same deterministic `plan.id`. Use
     * [retryPermanentFailures] to explicitly resurrect dead-letter batches.
     */
    @Suppress("LongParameterList")
    fun enqueueNextBatch(
        memoryScopeId: String,
        historyScopeId: String,
        orderedTurns: List<EligibleConversationTurn>,
        providerProfileId: String,
        credentialHandle: String?,
        now: Long,
        batchSize: Int = MemoryBatchPolicy.DEFAULT_BATCH_SIZE,
        flushPartialBatch: Boolean = false,
        completedThroughTurnId: String? = null,
    ): MemoryExtractionJob? =
        synchronized(QUEUE_LOCK) {
            require(now >= 0L)
            if (scopeBlocked(memoryScopeId)) return null
            val jobs = read()
            val cursorOrdinal =
                completedThroughTurnId
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let { cursorId -> orderedTurns.firstOrNull { it.id == cursorId }?.ordinal }
            val coveredByCursor =
                if (cursorOrdinal != null) {
                    orderedTurns
                        .asSequence()
                        .filter { it.ordinal <= cursorOrdinal }
                        .map(EligibleConversationTurn::id)
                        .toSet()
                } else {
                    emptySet()
                }
            val covered =
                jobs
                    .filter { it.historyScopeId == historyScopeId }
                    .flatMap { it.turnIds }
                    .toSet() + coveredByCursor
            val plan =
                MemoryBatchPolicy.nextBatch(
                    conversationId = memoryScopeId,
                    orderedTurns = orderedTurns,
                    claimedTurnIds = covered,
                    batchSize = batchSize,
                    flushPartialBatch = flushPartialBatch,
                ) ?: return null
            // Do not silently resurrect an existing identical plan; use retryPermanentFailures for that.
            if (jobs.any { it.id == plan.id }) return null
            val job =
                MemoryExtractionJob(
                    id = plan.id,
                    conversationId = memoryScopeId,
                    historyScopeId = historyScopeId,
                    turnIds = plan.turns.map(EligibleConversationTurn::id),
                    providerProfileId = providerProfileId,
                    credentialHandle = credentialHandle,
                    createdAtEpochMillis = now,
                    nextAttemptAtEpochMillis = now,
                )
            val compacted =
                if (jobs.size >= MemoryExtractionJobCodec.MAX_JOBS) {
                    pruneOldestTerminalJobs(jobs, targetSize = MemoryExtractionJobCodec.MAX_JOBS - 1)
                } else {
                    jobs
                }
            require(compacted.size < MemoryExtractionJobCodec.MAX_JOBS) { "Extraction queue is full." }
            store.save(compacted + job)
            return job
        }

    /**
     * Removes any queued, running, completed, or failed jobs for [historyScopeId] whose turns
     * intersect deleted, edited, or rerolled [turnIds].
     *
     * Removing an in-flight RUNNING job also revokes its claim so `commitIfCurrent()` rejects any
     * late network response from the old timeline.
     */
    fun invalidateTurns(
        historyScopeId: String,
        turnIds: Set<String>,
    ): Int =
        synchronized(QUEUE_LOCK) {
            require(historyScopeId.isNotBlank()) { "History scope ID must not be blank." }
            val cleanTurns = turnIds.map(String::trim).filter(String::isNotEmpty).toSet()
            if (cleanTurns.isEmpty()) return 0
            val jobs = read()
            val remaining =
                jobs.filterNot { job ->
                    job.historyScopeId == historyScopeId && job.turnIds.any { it in cleanTurns }
                }
            val removed = jobs.size - remaining.size
            if (removed > 0) store.save(remaining)
            return removed
        }

    /** Removes all jobs associated with [historyScopeId] (used when clearing, deleting, or replacing history). */
    fun invalidateHistoryScope(historyScopeId: String): Int =
        synchronized(QUEUE_LOCK) {
            require(historyScopeId.isNotBlank()) { "History scope ID must not be blank." }
            val jobs = read()
            val remaining = jobs.filterNot { it.historyScopeId == historyScopeId }
            val removed = jobs.size - remaining.size
            if (removed > 0) store.save(remaining)
            return removed
        }

    fun claimDue(now: Long): MemoryExtractionJob? =
        synchronized(QUEUE_LOCK) {
            require(now >= 0L)
            val jobs = read()
            // Expire every due job whose retry budget is exhausted before selecting work.
            var changed = false
            val eligible =
                jobs.map { job ->
                    val due = isJobDue(job, now)
                    if (due && job.migrationRoleScopeId == null &&
                        job.attemptCount >= MemoryExtractionJob.MAX_ATTEMPTS
                    ) {
                        changed = true
                        job.copy(
                            state = MemoryExtractionJob.State.PERMANENT_FAILURE,
                            lastSafeError = job.lastSafeError ?: "Retry limit reached.",
                        )
                    } else {
                        job
                    }
                }
            if (changed) store.save(eligible)
            val index =
                eligible.indices.filter { i ->
                    val job = eligible[i]
                    val due =
                        (
                            job.state == MemoryExtractionJob.State.PENDING ||
                                job.state == MemoryExtractionJob.State.RETRY_WAIT
                        ) && job.nextAttemptAtEpochMillis <= now
                    // Compare all outstanding jobs by chronological key so a later batch cannot overtake an earlier retry.
                    val hasEarlierOutstandingJob =
                        eligible.any { earlier ->
                            blocksLaterJob(earlier, job)
                        }
                    due && job.migrationRoleScopeId == null &&
                        !scopeBlocked(job.conversationId) && !hasEarlierOutstandingJob
                }.minWithOrNull(
                    compareBy<Int> { eligible[it].createdAtEpochMillis }.thenBy { eligible[it].id },
                ) ?: return null
            val job = eligible[index]
            val claimed = job.copy(state = MemoryExtractionJob.State.RUNNING, attemptCount = job.attemptCount + 1)
            store.save(eligible.toMutableList().also { it[index] = claimed })
            return claimed
        }

    /**
     * Earliest scheduled attempt timestamp among runnable (non-blocked, non-fenced) jobs,
     * honoring per-conversation head-of-line ordering. Returns null when no job can be scheduled.
     */
    fun nextScheduledAttemptAtMillis(): Long? =
        synchronized(QUEUE_LOCK) {
            val active =
                read().filter { job ->
                    job.migrationRoleScopeId == null &&
                        !scopeBlocked(job.conversationId) &&
                        (
                            job.state == MemoryExtractionJob.State.PENDING ||
                                job.state == MemoryExtractionJob.State.RUNNING ||
                                job.state == MemoryExtractionJob.State.RETRY_WAIT
                        )
                }
            active.groupBy(MemoryExtractionJob::conversationId)
                .values
                .mapNotNull { jobs ->
                    jobs.minWithOrNull(
                        compareBy<MemoryExtractionJob> { it.createdAtEpochMillis }.thenBy { it.id },
                    )
                }
                .minOfOrNull(MemoryExtractionJob::nextAttemptAtEpochMillis)
        }

    fun complete(id: String): Boolean =
        synchronized(QUEUE_LOCK) {
            update(id) { job ->
                if (job.state == MemoryExtractionJob.State.RUNNING) {
                    job.copy(state = MemoryExtractionJob.State.COMPLETED, lastSafeError = null)
                } else {
                    job
                }
            }
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun fail(
        id: String,
        now: Long,
        safeError: String,
        permanent: Boolean = false,
        bisectMultiTurn: Boolean = false,
    ): Boolean =
        synchronized(QUEUE_LOCK) {
            require(now >= 0L)
            // Never persist arbitrary exception text: it can contain request URLs, prompts, or credentials.
            val safe =
                when (safeError.trim().lowercase()) {
                    "network" -> "Network request failed."
                    "timeout" -> "Request timed out."
                    "rate_limit" -> "Provider rate limit reached."
                    "server" -> "Provider server error."
                    "response" -> "Provider response failed validation."
                    "truncated" -> "Provider response was truncated."
                    "client" -> "Provider rejected the request."
                    "config" -> "Memory extraction configuration is incomplete."
                    "credential" -> "Saved memory credential is unavailable."
                    "source_unavailable" -> "Source chat history is temporarily unavailable."
                    else -> "Extraction attempt failed."
                }
            val jobs = read()
            val index = jobs.indexOfFirst { it.id == id }
            if (index < 0) return false
            val job = jobs[index]
            if (job.state != MemoryExtractionJob.State.RUNNING) return false

            val wouldBePermanent = permanent || job.attemptCount >= MemoryExtractionJob.MAX_ATTEMPTS
            if (wouldBePermanent && bisectMultiTurn && job.turnIds.size > 1) {
                val mid = job.turnIds.size / 2
                val leftTurns = job.turnIds.subList(0, mid)
                val rightTurns = job.turnIds.subList(mid, job.turnIds.size)
                val basePath = extractBisectPath(job.id)
                val leftId = bisectedJobId(job.conversationId, leftTurns, "${basePath}a")
                val rightId = bisectedJobId(job.conversationId, rightTurns, "${basePath}b")
                val remaining = jobs.filterNot { it.id == job.id || it.id == leftId || it.id == rightId }
                val compacted =
                    if (remaining.size + 2 > MemoryExtractionJobCodec.MAX_JOBS) {
                        pruneOldestTerminalJobs(remaining, targetSize = MemoryExtractionJobCodec.MAX_JOBS - 2)
                    } else {
                        remaining
                    }
                if (compacted.size + 2 <= MemoryExtractionJobCodec.MAX_JOBS) {
                    val leftChild =
                        job.copy(
                            id = leftId,
                            turnIds = leftTurns,
                            attemptCount = 0,
                            nextAttemptAtEpochMillis = now,
                            state = MemoryExtractionJob.State.PENDING,
                            lastSafeError = null,
                        )
                    val rightChild =
                        job.copy(
                            id = rightId,
                            turnIds = rightTurns,
                            attemptCount = 0,
                            nextAttemptAtEpochMillis = now,
                            state = MemoryExtractionJob.State.PENDING,
                            lastSafeError = null,
                        )
                    store.save(compacted + leftChild + rightChild)
                    return true
                }
            }

            val next =
                if (wouldBePermanent) {
                    job.copy(state = MemoryExtractionJob.State.PERMANENT_FAILURE, lastSafeError = safe)
                } else {
                    val exponent = (job.attemptCount - 1).coerceIn(0, 10)
                    val delay = (30_000L shl exponent).coerceAtMost(MAX_RETRY_DELAY_MILLIS)
                    job.copy(
                        state = MemoryExtractionJob.State.RETRY_WAIT,
                        nextAttemptAtEpochMillis = if (Long.MAX_VALUE - now < delay) Long.MAX_VALUE else now + delay,
                        lastSafeError = safe,
                    )
                }
            if (next == job) return false
            store.save(jobs.toMutableList().also { it[index] = next })
            return true
        }

    fun recoverInterrupted(now: Long): Int =
        synchronized(QUEUE_LOCK) {
            require(now >= 0L)
            val jobs = read()
            var recovered = 0
            val next =
                jobs.map { job ->
                    if (job.state != MemoryExtractionJob.State.RUNNING || job.migrationRoleScopeId != null) {
                        job
                    } else {
                        recovered++
                        job.copy(
                            state = MemoryExtractionJob.State.RETRY_WAIT,
                            nextAttemptAtEpochMillis = now,
                            lastSafeError = "Previous attempt was interrupted.",
                        )
                    }
                }
            if (recovered > 0) store.save(next)
            return recovered
        }

    /** Re-arms permanently failed batches after the user fixes configuration or installs a fix. */
    fun retryPermanentFailures(
        conversationId: String,
        now: Long,
        credentialHandle: String?,
    ): Int =
        synchronized(QUEUE_LOCK) {
            require(credentialHandle == null || (credentialHandle.isNotBlank() && credentialHandle.length <= MAX_CREDENTIAL_HANDLE_CHARS))
            require(conversationId.isNotBlank())
            require(now >= 0L)
            val jobs = read()
            var retried = 0
            val next =
                jobs.map { job ->
                    if (job.conversationId == conversationId &&
                        job.state == MemoryExtractionJob.State.PERMANENT_FAILURE
                    ) {
                        retried++
                        job.copy(
                            state = MemoryExtractionJob.State.RETRY_WAIT,
                            attemptCount = 0,
                            credentialHandle = credentialHandle,
                            nextAttemptAtEpochMillis = now,
                            lastSafeError = null,
                        )
                    } else {
                        job
                    }
                }
            if (retried > 0) store.save(next)
            return retried
        }

    /**
     * Copies memory and rebinds only the selected conversation as one queue/commit critical section.
     * The callback must return true only after a durable, retry-safe migration succeeds (including
     * the existing-role/no-copy case). Failure leaves a durable fence; retry this same migration
     * before allowing further work. The fence also covers a crash between copy and queue save.
     * Call on IO before exposing role memory or scheduling work for this conversation.
     */
    fun migrateScope(
        legacyMemoryScopeId: String,
        roleMemoryScopeId: String,
        historyScopeId: String,
        migrate: () -> Boolean,
    ): Int =
        synchronized(QUEUE_LOCK) {
            require(legacyMemoryScopeId.isNotBlank() && roleMemoryScopeId.isNotBlank() && historyScopeId.isNotBlank())
            if (legacyMemoryScopeId == roleMemoryScopeId) return 0
            val jobs = read()
            // Validate before the copy can change any store.
            jobs.filter { it.conversationId == legacyMemoryScopeId }.forEach { job ->
                require(job.historyScopeId == legacyMemoryScopeId || job.historyScopeId == historyScopeId) {
                    "Legacy extraction job belongs to a different history scope."
                }
            }
            val bindings = scopeRegistry.load()
            val previous = bindings.firstOrNull { it.legacyScopeId == legacyMemoryScopeId }
            validateScopeBinding(previous, roleMemoryScopeId, historyScopeId)
            val binding =
                MemoryExtractionScopeBinding(legacyMemoryScopeId, roleMemoryScopeId, historyScopeId, pending = true)
            val pendingBindings = bindings.filterNot { it.legacyScopeId == legacyMemoryScopeId } + binding
            scopeRegistry.save(pendingBindings)
            // Persist a fence BEFORE touching memory files. If copy or final queue persistence fails,
            // a restarted worker must not resume writing the old store. The same migration can retry.
            val fenced =
                jobs.map { job ->
                    if (job.conversationId == legacyMemoryScopeId && legacyMemoryScopeId != roleMemoryScopeId) {
                        require(job.migrationRoleScopeId == null || job.migrationRoleScopeId == roleMemoryScopeId)
                        job.copy(migrationRoleScopeId = roleMemoryScopeId)
                    } else {
                        job
                    }
                }
            if (fenced != jobs) store.save(fenced)
            check(migrate()) { "Memory scope migration did not complete." }
            var rebound = 0
            val next =
                fenced.map { job ->
                    if (job.conversationId != legacyMemoryScopeId || legacyMemoryScopeId == roleMemoryScopeId) {
                        job
                    } else {
                        require(job.historyScopeId == legacyMemoryScopeId || job.historyScopeId == historyScopeId) {
                            "Legacy extraction job belongs to a different history scope."
                        }
                        rebound++
                        rebindMigratedJob(job, legacyMemoryScopeId, roleMemoryScopeId, historyScopeId)
                    }
                }
            if (rebound > 0) store.save(next)
            scopeRegistry.save(
                pendingBindings.map { activateScopeBinding(it, legacyMemoryScopeId) },
            )
            rebound
        }

    /** Held through fact/text writes AND their completion callback, against scope migration. */
    fun commitIfCurrent(
        claim: MemoryExtractionJob,
        commit: () -> Unit,
    ): Boolean =
        synchronized(QUEUE_LOCK) {
            if (scopeBlocked(claim.conversationId)) return false
            if (claim.state != MemoryExtractionJob.State.RUNNING || claim.migrationRoleScopeId != null ||
                read().none { it == claim }
            ) {
                return false
            }
            commit()
            true
        }

    fun complete(claim: MemoryExtractionJob): Boolean =
        synchronized(QUEUE_LOCK) {
            if (scopeBlocked(claim.conversationId) || read().none { it == claim }) false else complete(claim.id)
        }

    fun fail(
        claim: MemoryExtractionJob,
        now: Long,
        safeError: String,
        permanent: Boolean = false,
        bisectMultiTurn: Boolean = false,
    ): Boolean =
        synchronized(QUEUE_LOCK) {
            if (scopeBlocked(claim.conversationId) || read().none { it == claim }) {
                false
            } else {
                fail(claim.id, now, safeError, permanent, bisectMultiTurn)
            }
        }

    /**
     * Includes queued, running, completed, and permanently failed batches so dead-letter batches
     * never overlap with or deadlock subsequent turns. Permanently failed batches are explicitly
     * resurrected via [retryPermanentFailures].
     */
    fun coveredTurnIds(historyScopeId: String): Set<String> =
        synchronized(QUEUE_LOCK) {
            read().filter { it.historyScopeId == historyScopeId }
                .flatMap { it.turnIds }.toSet()
        }

    fun list(): List<MemoryExtractionJob> = synchronized(QUEUE_LOCK) { read() }

    private fun extractBisectPath(jobId: String): String {
        if (!jobId.startsWith(BISECT_ID_PREFIX)) return ""
        val afterPrefix = jobId.removePrefix(BISECT_ID_PREFIX)
        val path = afterPrefix.substringBefore(':')
        return if (path.length <= MAX_BISECT_PATH_CHARS && path.all { it == 'a' || it == 'b' }) path else ""
    }

    private fun bisectedJobId(
        conversationId: String,
        turnIds: List<String>,
        path: String,
    ): String {
        val identity = "$conversationId|$path|${turnIds.joinToString("|")}"
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(identity.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
                .take(BISECT_HASH_CHARS)
        // Lexicographical path (`a` < `b`, `aa` < `ab` < `b`) preserves strict turn order on same timestamp.
        return "$BISECT_ID_PREFIX$path:$digest"
    }

    private fun pruneOldestTerminalJobs(
        jobs: List<MemoryExtractionJob>,
        targetSize: Int,
    ): List<MemoryExtractionJob> {
        val excess = jobs.size - targetSize
        if (excess <= 0) return jobs
        val removableIds =
            jobs
                .filter {
                    it.state == MemoryExtractionJob.State.COMPLETED ||
                        it.state == MemoryExtractionJob.State.PERMANENT_FAILURE
                }
                .sortedWith(
                    compareBy<MemoryExtractionJob> { it.state != MemoryExtractionJob.State.COMPLETED }
                        .thenBy { it.createdAtEpochMillis }
                        .thenBy { it.id },
                )
                .take(excess)
                .mapTo(HashSet()) { it.id }
        return if (removableIds.isEmpty()) jobs else jobs.filterNot { it.id in removableIds }
    }

    private fun scopeBlocked(scopeId: String): Boolean =
        scopeRegistry.load().any {
            it.legacyScopeId == scopeId || (it.pending && it.roleScopeId == scopeId)
        }

    private fun blocksLaterJob(
        earlier: MemoryExtractionJob,
        job: MemoryExtractionJob,
    ): Boolean =
        earlier.id != job.id &&
            earlier.conversationId == job.conversationId &&
            (
                earlier.createdAtEpochMillis < job.createdAtEpochMillis ||
                    (earlier.createdAtEpochMillis == job.createdAtEpochMillis && earlier.id < job.id)
            ) &&
            (
                earlier.state == MemoryExtractionJob.State.PENDING ||
                    earlier.state == MemoryExtractionJob.State.RUNNING ||
                    earlier.state == MemoryExtractionJob.State.RETRY_WAIT
            )

    private fun update(
        id: String,
        transform: (MemoryExtractionJob) -> MemoryExtractionJob,
    ): Boolean {
        val jobs = read()
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) return false
        val next = transform(jobs[index])
        return if (next == jobs[index]) {
            false
        } else {
            store.save(jobs.toMutableList().also { it[index] = next })
            true
        }
    }

    private fun read(): List<MemoryExtractionJob> =
        when (val result = store.load()) {
            MemoryExtractionJobLoadResult.Missing -> emptyList()
            is MemoryExtractionJobLoadResult.Loaded -> result.jobs
            is MemoryExtractionJobLoadResult.Corrupt -> error(result.safeReason)
        }

    companion object {
        const val MAX_RETRY_DELAY_MILLIS = 21_600_000L
        private const val MAX_CREDENTIAL_HANDLE_CHARS = 256
        private const val BISECT_ID_PREFIX = "memory:bisect:"
        private const val BISECT_HASH_CHARS = 32
        private const val MAX_BISECT_PATH_CHARS = 12

        // Worker, scheduler and UI each create repositories for the same queue file.
        private val QUEUE_LOCK = Any()
    }
}

private fun rebindMigratedJob(
    job: MemoryExtractionJob,
    legacyMemoryScopeId: String,
    roleMemoryScopeId: String,
    historyScopeId: String,
): MemoryExtractionJob =
    job.copy(
        conversationId = roleMemoryScopeId,
        historyScopeId = historyScopeId,
        legacyHistoryScopeId = job.legacyHistoryScopeId ?: legacyMemoryScopeId,
        migrationRoleScopeId = null,
        attemptCount =
            if (job.state == MemoryExtractionJob.State.RUNNING) {
                (job.attemptCount - 1).coerceAtLeast(0)
            } else {
                job.attemptCount
            },
        // An in-flight request has stores and input bound to the old scope. Revoke it;
        // its late response cannot commit or change the rebound job's retry state.
        state =
            if (job.state == MemoryExtractionJob.State.RUNNING) {
                MemoryExtractionJob.State.RETRY_WAIT
            } else {
                job.state
            },
    )

private fun isJobDue(
    job: MemoryExtractionJob,
    now: Long,
): Boolean =
    (job.state == MemoryExtractionJob.State.PENDING || job.state == MemoryExtractionJob.State.RETRY_WAIT) &&
        job.nextAttemptAtEpochMillis <= now

private fun validateScopeBinding(
    previous: MemoryExtractionScopeBinding?,
    roleMemoryScopeId: String,
    historyScopeId: String,
) {
    require(
        previous == null ||
            (previous.roleScopeId == roleMemoryScopeId && previous.historyScopeId == historyScopeId),
    )
}

private fun activateScopeBinding(
    binding: MemoryExtractionScopeBinding,
    legacyMemoryScopeId: String,
): MemoryExtractionScopeBinding = if (binding.legacyScopeId == legacyMemoryScopeId) binding.copy(pending = false) else binding
