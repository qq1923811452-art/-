@file:Suppress("ComplexCondition")

package com.mistbell.tavern.v3.feature.memory

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.diagnostics.bestEffortDiagnostic
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.EligibleConversationTurn
import com.mistbell.tavern.v3.core.memory.MemoryBatchPolicy
import com.mistbell.tavern.v3.core.memory.MemorySalienceScorer
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryOverrideStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicTemporalFactStore
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.core.storage.MemoryTextLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import com.mistbell.tavern.v3.feature.character.CharacterCardLibraryStore
import com.mistbell.tavern.v3.feature.chat.ChatHistoryLoadResult
import com.mistbell.tavern.v3.feature.chat.ChatHistoryStore
import com.mistbell.tavern.v3.feature.chat.MemoryExtractionBatchInputFactory
import com.mistbell.tavern.v3.feature.chat.SqliteChatHistoryRepository
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingTaskType
import com.mistbell.tavern.v3.feature.sessions.SessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Process-resilient queue consumer. The queue and source history are both persisted privately;
 * API credentials are resolved from Android Keystore using the opaque handle stored in the job.
 */
@Suppress("TooGenericExceptionCaught")
class MemoryExtractionQueueWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = executeQueue()

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun executeQueue(): Result =
        workerExecutionMutex.withLock {
            val runStartedNanos = System.nanoTime()
            val repository = MemoryExtractionJobRepository(MemoryExtractionJobStore(applicationContext))
            val runner = MemoryExtractionQueueRunner(repository)
            val diagnostics = DiagnosticLogStore(applicationContext.filesDir)
            val queuedAtStart = runCatching { repository.list() }.getOrNull()
            bestEffortDiagnostic {
                diagnostics.info(
                    "memory.extraction.worker.started",
                    "total=${queuedAtStart?.size ?: -1}; " +
                        "active=${queuedAtStart?.count { it.state in ACTIVE_STATES } ?: -1}",
                )
            }
            try {
                runner.recoverInterrupted()
                val credentialStore = AndroidKeystoreMemoryCredentialStore(applicationContext)
                var processedJobs = 0
                while (!isStopped &&
                    processedJobs < MAX_JOBS_PER_RUN &&
                    ((System.nanoTime() - runStartedNanos) / NANOS_PER_MILLI) < MAX_RUN_DURATION_MILLIS
                ) {
                    val attempt = MemoryExtractionAttempt()
                    val completion = attempt.completion
                    runner.runNext(
                        buildInput = { job -> buildExtractionInput(job, repository, diagnostics) },
                        execute = { job, prepared, complete ->
                            attempt.bindCompletion(complete)
                            val (input, profile, extractionOptions) = prepared
                            val providers =
                                ProviderProfileSet(
                                    profiles = listOf(profile),
                                    selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to profile.id),
                                )
                            val pipeline =
                                TemporalFactExtractionPipeline(
                                    client =
                                        MemoryExtractionClient(
                                            providers = providers,
                                            credentials = MemoryCredentialResolver(credentialStore::resolve),
                                            onDiagnostic = { event, detail ->
                                                bestEffortDiagnostic {
                                                    diagnostics.info(event, "job=${job.id.take(JOB_ID_PREFIX_CHARS)}; $detail")
                                                }
                                            },
                                            options = extractionOptions,
                                        ),
                                    factStore =
                                        AtomicTemporalFactStore(
                                            applicationContext,
                                            MemoryScopeFileNames.forScope(
                                                AtomicTemporalFactStore.DEFAULT_FILE_NAME,
                                                job.conversationId,
                                            ),
                                        ),
                                    memoryTextStore =
                                        AtomicMemoryTextStore(
                                            applicationContext,
                                            MemoryScopeFileNames.forScope(
                                                AtomicMemoryTextStore.DEFAULT_FILE_NAME,
                                                job.conversationId,
                                            ),
                                        ),
                                    overrideStore =
                                        AtomicMemoryOverrideStore(
                                            applicationContext,
                                            MemoryScopeFileNames.forScope(
                                                AtomicMemoryOverrideStore.DEFAULT_FILE_NAME,
                                                job.conversationId,
                                            ),
                                        ),
                                    // Reuse an already-loaded local embedding engine for lock-free
                                    // semantic deduplication without cold-starting a 740 MB model.
                                    similarityEmbedder = { texts ->

                                        @Suppress("UseCheckOrError")
                                        val activeEngine =
                                            EmbeddingEngineProcessHolder.currentEngineOrNull()
                                                ?: throw IllegalStateException("Embedding engine is not currently loaded.")
                                        EmbeddingGemma2RuntimeAdapter(
                                            engine = activeEngine,
                                            configuredBatchSize = EmbeddingGemma2RuntimeAdapter.MAX_CONFIGURED_BATCH_SIZE,
                                        )
                                            .embedByTask(texts, EmbeddingTaskType.SEMANTIC_SIMILARITY)
                                            .vectors
                                    },
                                )
                            val jobPrefix = job.id.take(JOB_ID_PREFIX_CHARS)
                            val call =
                                pipeline.extractAndPersist(input, commitGate = { commit ->
                                    attempt.commit {
                                        if (!repository.commitIfCurrent(job, commit)) {
                                            // Migration or turn rollback revoked this request while on the network.
                                            // Wake the worker; any rebound job remains due for a new claim.
                                            complete(MemoryExtractionQueueRunner.ExecutionResult.Failure())
                                        }
                                    }
                                }) { outcome ->
                                    when (outcome) {
                                        is TemporalFactPipelineOutcome.Saved -> {
                                            if (outcome.extractedFacts > 0 ||
                                                outcome.retractedFacts > 0 ||
                                                outcome.savedSceneSummary
                                            ) {
                                                markVectorIndexDirty(applicationContext, job.conversationId)
                                            }
                                            bestEffortDiagnostic {
                                                diagnostics.info(
                                                    "memory.extraction.job.saved",
                                                    "job=$jobPrefix; " +
                                                        "extracted=${outcome.extractedFacts}; " +
                                                        "retracted=${outcome.retractedFacts}; " +
                                                        "summary=${outcome.savedSceneSummary}; " +
                                                        "current=${outcome.currentFacts}; " +
                                                        "indexed=${outcome.indexedTextRecords}; " +
                                                        "warning=${outcome.indexingWarning ?: "none"}",
                                                )
                                            }
                                            complete(MemoryExtractionQueueRunner.ExecutionResult.Success)
                                        }
                                        is TemporalFactPipelineOutcome.Failed -> {
                                            val failure =
                                                MemoryExtractionFailurePolicy.classify(
                                                    safeMessage = outcome.safeMessage,
                                                    httpStatus = outcome.httpStatus,
                                                )
                                            bestEffortDiagnostic {
                                                diagnostics.warn(
                                                    "memory.extraction.job.failed",
                                                    "job=$jobPrefix; category=${failure.safeCategory}; " +
                                                        "permanent=${failure.permanent}; " +
                                                        "bisect=${failure.bisectMultiTurn}; " +
                                                        "httpStatus=${outcome.httpStatus ?: "none"}; " +
                                                        "detail=${outcome.safeMessage.take(ERROR_DETAIL_CHARS)}",
                                                )
                                            }
                                            complete(failure)
                                        }
                                    }
                                }
                            attempt.attachCall(call)
                        },
                        observer = { result ->
                            when (result) {
                                MemoryExtractionQueueRunner.Result.Idle -> {
                                    bestEffortDiagnostic {
                                        diagnostics.info("memory.extraction.worker.idle")
                                    }
                                    completion.complete(false)
                                }
                                is MemoryExtractionQueueRunner.Result.Finished -> {
                                    val finishedJob = repository.list().firstOrNull { it.id == result.jobId }
                                    val nextInMs =
                                        finishedJob?.let {
                                            (it.nextAttemptAtEpochMillis - System.currentTimeMillis())
                                                .coerceAtLeast(0L)
                                        } ?: -1L
                                    bestEffortDiagnostic {
                                        diagnostics.info(
                                            "memory.extraction.job.finished",
                                            "job=${result.jobId.take(JOB_ID_PREFIX_CHARS)}; state=${result.state}; " +
                                                "attempts=${finishedJob?.attemptCount ?: -1}; " +
                                                "nextInMs=$nextInMs; " +
                                                "safeError=${finishedJob?.lastSafeError ?: "none"}",
                                        )
                                    }
                                    val completedJob =
                                        if (result.state == MemoryExtractionJob.State.COMPLETED) {
                                            finishedJob
                                        } else {
                                            null
                                        }
                                    val turnId = completedJob?.turnIds?.lastOrNull()
                                    // The turn cursor belongs to one conversation, not to the
                                    // memory scope: a shared scope must not make switching back
                                    // to an older conversation re-extract its whole history.
                                    val scopeId =
                                        completedJob?.run {
                                            historyScopeId.takeIf(String::isNotBlank) ?: conversationId
                                        }
                                    if (turnId != null && !scopeId.isNullOrBlank()) {
                                        advanceTurnCursorMonotonically(scopeId, completedJob, turnId)
                                    }
                                    completion.complete(true)
                                }
                                is MemoryExtractionQueueRunner.Result.PersistenceFailure ->
                                    completion.completeExceptionally(
                                        IllegalStateException("Queue state could not be persisted."),
                                    )
                                is MemoryExtractionQueueRunner.Result.Started -> Unit
                            }
                        },
                    )
                    val hasJob = attempt.await()
                    if (!hasJob) break
                    processedJobs += 1
                }
                val retryDelay = scheduleNextRetry(repository)
                bestEffortDiagnostic {
                    diagnostics.info(
                        "memory.extraction.worker.completed",
                        "processed=$processedJobs; retryInMs=$retryDelay; " +
                            "elapsedMs=${(System.nanoTime() - runStartedNanos) / NANOS_PER_MILLI}",
                    )
                }
                Result.success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                bestEffortDiagnostic {
                    diagnostics.error("memory.extraction.worker.retry", "reason=${error::class.java.simpleName}")
                }
                Result.retry()
            }
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun buildExtractionInput(
        job: MemoryExtractionJob,
        repository: MemoryExtractionJobRepository,
        diagnostics: DiagnosticLogStore,
    ): Triple<MemoryExtractionInput, ProviderProfile, MemoryExtractionOptions> =
        try {
            val preferences =
                applicationContext.getSharedPreferences(
                    SETTINGS_PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
            val credentialStore = AndroidKeystoreMemoryCredentialStore(applicationContext)
            val modelId =
                preferences.getString("memory_model_id", null)
                    ?.trim()?.takeIf(String::isNotEmpty)
                    ?: error("Memory extraction model is no longer configured.")
            val baseUrl =
                preferences.getString("memory_api_base_url", DEFAULT_MEMORY_API_BASE_URL)
                    ?.trim()?.takeIf(String::isNotEmpty)
                    ?: error("Memory extraction endpoint is no longer configured.")
            val isLoopback = EndpointPolicy.isLoopbackHttp(baseUrl)
            val jobHandle = job.credentialHandle?.trim()?.takeIf(String::isNotEmpty)
            val activeHandle =
                preferences.getString("memory_api_credential_handle", null)
                    ?.trim()?.takeIf(String::isNotEmpty)
            val handle =
                try {
                    when {
                        jobHandle != null && credentialStore.contains(jobHandle) -> jobHandle
                        activeHandle != null && credentialStore.contains(activeHandle) -> activeHandle
                        isLoopback -> null
                        else -> throw IllegalArgumentException("Saved memory credential is unavailable.")
                    }
                } catch (missing: IllegalArgumentException) {
                    throw missing
                } catch (keystoreError: Exception) {
                    // Keystore can be temporarily unavailable when the device is locked; retry later.
                    throw MemoryExtractionQueueRunner.RetryableInputException(keystoreError)
                }

            val historyScopeId = job.historyScopeId
            val legacyScopeId =
                (job.legacyHistoryScopeId ?: job.conversationId)
                    .takeIf { it.isNotBlank() && it != historyScopeId }
            val historyRepository =
                SqliteChatHistoryRepository(
                    applicationContext,
                    historyScopeId,
                    ChatHistoryStore(
                        applicationContext,
                        MemoryScopeFileNames.forScope(
                            ChatHistoryStore.DEFAULT_FILE_NAME,
                            historyScopeId,
                        ),
                    ),
                    legacyScopeId = legacyScopeId,
                    legacyFileStore =
                        legacyScopeId?.let { scope ->
                            ChatHistoryStore(
                                applicationContext,
                                MemoryScopeFileNames.forScope(
                                    ChatHistoryStore.DEFAULT_FILE_NAME,
                                    scope,
                                ),
                            )
                        },
                )
            val history =
                try {
                    when (val loaded = historyRepository.load()) {
                        is ChatHistoryLoadResult.Loaded -> loaded.messages
                        ChatHistoryLoadResult.Missing ->
                            error("Persisted source chat history is missing.")
                        ChatHistoryLoadResult.Corrupt ->
                            error("Persisted source chat history is corrupt.")
                        ChatHistoryLoadResult.Unavailable ->
                            throw MemoryExtractionQueueRunner.RetryableInputException()
                    }
                } finally {
                    historyRepository.close()
                }
            val factory = MemoryExtractionBatchInputFactory()
            val baseInput = factory.create(job, history)
            val context =
                buildExtractionContext(
                    job = job,
                    repository = repository,
                    preferences = preferences,
                    priorTurnProvider = { previousJob ->
                        runCatching {
                            val previousInput = factory.create(previousJob, history)
                            previousJob.turnIds.lastOrNull()?.let { previousInput.textByTurnId[it] }
                        }.getOrNull()
                    },
                )
            val extractionOptions = readExtractionOptions(preferences)
            val profile =
                ProviderProfile(
                    id = job.providerProfileId,
                    kind = ProviderKind.MEMORY_EXTRACTION,
                    baseUrl = baseUrl,
                    modelId = modelId,
                    credentialHandle = handle,
                )
            Triple(baseInput.copy(context = context), profile, extractionOptions)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            bestEffortDiagnostic {
                diagnostics.warn(
                    "memory.extraction.input_unavailable",
                    "job=${job.id.take(JOB_ID_PREFIX_CHARS)}; reason=${error::class.java.simpleName}: " +
                        (error.message ?: "none").take(ERROR_DETAIL_CHARS),
                )
            }
            throw error
        }

    @Suppress("LongMethod")
    private fun buildExtractionContext(
        job: MemoryExtractionJob,
        repository: MemoryExtractionJobRepository,
        preferences: android.content.SharedPreferences,
        priorTurnProvider: (MemoryExtractionJob) -> String?,
    ): MemoryExtractionContext =
        runCatching {
            val scopeId = job.conversationId
            val userName =
                (
                    preferences.getString("memory_user_display_name_${job.historyScopeId}", null)
                        ?: preferences.getString("memory_user_display_name_$scopeId", null)
                        ?: preferences.getString("memory_user_display_name", null)
                )?.trim()?.take(MemoryExtractionContext.MAX_NAME_CHARS)?.takeIf(String::isNotEmpty)
            val characterName =
                (
                    preferences.getString("memory_character_display_name_${job.historyScopeId}", null)
                        ?: preferences.getString("memory_character_display_name_$scopeId", null)
                        ?: preferences.getString("memory_character_display_name", null)
                        ?: resolveCharacterNameFromStore(job.historyScopeId)
                )?.trim()?.take(MemoryExtractionContext.MAX_NAME_CHARS)?.takeIf(String::isNotEmpty)

            val factStore =
                AtomicTemporalFactStore(
                    applicationContext,
                    MemoryScopeFileNames.forScope(AtomicTemporalFactStore.DEFAULT_FILE_NAME, scopeId),
                )
            val overrideStore =
                AtomicMemoryOverrideStore(
                    applicationContext,
                    MemoryScopeFileNames.forScope(AtomicMemoryOverrideStore.DEFAULT_FILE_NAME, scopeId),
                )
            val facts =
                (factStore.load() as? TemporalFactLoadResult.Loaded)?.facts.orEmpty()
                    .filter { it.conversationId == scopeId }
            val overrides =
                (overrideStore.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
                    .filter { it.scopeId == scopeId }
            val existingFacts =
                MemorySalienceScorer.selectExtractionContextFacts(
                    memories = EffectiveMemoryResolver.resolve(facts, overrides),
                    nowEpochMillis = System.currentTimeMillis(),
                    limit = EXTRACTION_CONTEXT_FACT_LIMIT,
                    maxLineChars = MemoryExtractionContext.MAX_FACT_LINE_CHARS,
                )

            // Resolve the immediately preceding turn text from the prior completed batch (or fall
            // back ONLY to the scene summary belonging to that exact prior batch) so pronouns like
            // "她/那把剑" stay grounded without ever pulling an unrelated/cross-chat summary.
            val previousCompleted =
                repository.list()
                    .filter {
                        it.id != job.id &&
                            it.historyScopeId == job.historyScopeId &&
                            it.state == MemoryExtractionJob.State.COMPLETED &&
                            (
                                it.createdAtEpochMillis < job.createdAtEpochMillis ||
                                    (it.createdAtEpochMillis == job.createdAtEpochMillis && it.id < job.id)
                            )
                    }
                    .maxWithOrNull(
                        compareBy<MemoryExtractionJob> { it.createdAtEpochMillis }.thenBy { it.id },
                    )
            val priorTurnRaw =
                previousCompleted?.let { previous ->
                    priorTurnProvider(previous) ?: sceneSummaryForJob(scopeId, previous)
                }
            val priorTurn =
                priorTurnRaw
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let { safeTakeTail(it, EXTRACTION_PRIOR_TURN_CHARS) }

            MemoryExtractionContext(
                userDisplayName = userName,
                characterDisplayName = characterName,
                existingFacts = existingFacts,
                priorTurnContext = priorTurn,
            )
        }.getOrDefault(MemoryExtractionContext.EMPTY)

    private fun sceneSummaryForJob(
        scopeId: String,
        previousJob: MemoryExtractionJob,
    ): String? =
        runCatching {
            val turnIdSet = previousJob.turnIds.toSet()
            if (turnIdSet.isEmpty()) return@runCatching null
            val textStore =
                AtomicMemoryTextStore(
                    applicationContext,
                    MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, scopeId),
                )
            val records = (textStore.load() as? MemoryTextLoadResult.Loaded)?.records.orEmpty()
            val exactId = LlmSceneSummaryRecord.recordId(scopeId, previousJob.turnIds)
            records.firstOrNull { it.id == exactId }?.text
                ?: records.firstOrNull { record ->
                    LlmSceneSummaryRecord.referencesAnyTurn(record.id, turnIdSet)
                }?.text
        }.getOrNull()

    private fun readExtractionOptions(preferences: android.content.SharedPreferences): MemoryExtractionOptions {
        val useJsonMode = preferences.getBoolean(PREF_USE_JSON_MODE, true)
        val useStreaming = preferences.getBoolean(PREF_USE_STREAMING, true)
        val maxTokens =
            preferences.getInt(PREF_MAX_TOKENS, MemoryExtractionOptions.DEFAULT_MAX_TOKENS)
                .coerceIn(MemoryExtractionOptions.MIN_MAX_TOKENS, MemoryExtractionOptions.MAX_ALLOWED_TOKENS)
        val customPrompt =
            preferences.getString(PREF_CUSTOM_PROMPT, null)
                ?.trim()
                ?.take(MemoryExtractionOptions.MAX_CUSTOM_PROMPT_CHARS)
                ?.takeIf(String::isNotEmpty)
        return MemoryExtractionOptions(
            useJsonMode = useJsonMode,
            maxTokens = maxTokens,
            customSystemPromptAppend = customPrompt,
            useStreaming = useStreaming,
        )
    }

    /** Takes the tail of a prior turn (pronouns reference the end, not the start). */
    private fun safeTakeTail(
        text: String,
        maxChars: Int,
    ): String {
        if (text.length <= maxChars) return text
        var start = text.length - maxChars
        if (start > 0 && Character.isHighSurrogate(text[start - 1]) && Character.isLowSurrogate(text[start])) {
            start++
        }
        return text.substring(start)
    }

    /**
     * Schedules the next due or delayed extraction pass without ever calling `REPLACE` on the
     * currently executing unique work name (which would cancel this Worker before it returns
     * `Result.success()`). Alternates across [UNIQUE_WORK_NAME] and [UNIQUE_RETRY_WORK_NAME]
     * using `KEEP`, and only replaces a non-running delayed retry when an earlier due time arrives.
     */
    private fun resolveCharacterNameFromStore(historyScopeId: String): String? =
        runCatching {
            val session = SessionStore(applicationContext).list().firstOrNull { it.id == historyScopeId } ?: return@runCatching null
            if (session.roleId.isBlank()) return@runCatching null
            CharacterCardLibraryStore(File(applicationContext.filesDir, "characters"))
                .list()
                .firstOrNull { it.id == session.roleId }
                ?.card
                ?.name
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        }.getOrNull()

    private fun advanceTurnCursorMonotonically(
        historyScopeId: String,
        completedJob: MemoryExtractionJob,
        newTurnId: String,
    ) {
        val prefs = applicationContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
        val cursorKey = "memory_extraction_last_success_turn_id_$historyScopeId"
        val currentCursor = prefs.getString(cursorKey, null)?.trim()?.takeIf(String::isNotEmpty)
        if (currentCursor == null || currentCursor == newTurnId) {
            prefs.edit().putString(cursorKey, newTurnId).apply()
            return
        }
        val legacyScopeId =
            (completedJob.legacyHistoryScopeId ?: completedJob.conversationId)
                .takeIf { it.isNotBlank() && it != historyScopeId }
        val shouldAdvance =
            runCatching {
                val repo =
                    SqliteChatHistoryRepository(
                        applicationContext,
                        historyScopeId,
                        ChatHistoryStore(
                            applicationContext,
                            MemoryScopeFileNames.forScope(ChatHistoryStore.DEFAULT_FILE_NAME, historyScopeId),
                        ),
                        legacyScopeId = legacyScopeId,
                        legacyFileStore =
                            legacyScopeId?.let { scope ->
                                ChatHistoryStore(
                                    applicationContext,
                                    MemoryScopeFileNames.forScope(ChatHistoryStore.DEFAULT_FILE_NAME, scope),
                                )
                            },
                    )
                try {
                    val messages = (repo.load() as? ChatHistoryLoadResult.Loaded)?.messages.orEmpty()
                    val oldIdx = messages.indexOfFirst { it.id == currentCursor }
                    val newIdx = messages.indexOfFirst { it.id == newTurnId }
                    oldIdx < 0 || newIdx >= oldIdx
                } finally {
                    repo.close()
                }
            }.getOrDefault(true)
        if (shouldAdvance) {
            prefs.edit().putString(cursorKey, newTurnId).apply()
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun scheduleNextRetry(repository: MemoryExtractionJobRepository): Long {
        val nextTime = repository.nextScheduledAttemptAtMillis() ?: return -1L
        val now = System.currentTimeMillis()
        val delay = (nextTime - now).coerceAtLeast(0L)
        val workManager = WorkManager.getInstance(applicationContext)
        val runningImmediateChain = UNIQUE_WORK_NAME in tags
        // Never schedule long backoff timers onto UNIQUE_WORK_NAME so immediate enqueue() calls are never starved.
        val targetWorkName =
            if (delay > CONTINUATION_DELAY_MILLIS) {
                UNIQUE_RETRY_WORK_NAME
            } else if (runningImmediateChain) {
                UNIQUE_RETRY_WORK_NAME
            } else {
                UNIQUE_WORK_NAME
            }
        val effectiveDelay = if (delay == 0L) CONTINUATION_DELAY_MILLIS else delay

        val prefs = applicationContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
        val previousScheduledAt = prefs.getLong(PREF_NEXT_RETRY_AT_PREFIX + targetWorkName, Long.MAX_VALUE)
        val existingInfos =
            runCatching { workManager.getWorkInfosForUniqueWork(targetWorkName).get() }.getOrDefault(emptyList())
        val targetRunning = existingInfos.any { it.state == WorkInfo.State.RUNNING }
        val hasPendingEnqueued = existingInfos.any { it.state == WorkInfo.State.ENQUEUED }
        val shouldShortenTimer =
            !targetRunning && (nextTime + MIN_RESCHEDULE_IMPROVEMENT_MILLIS < previousScheduledAt)

        val request =
            OneTimeWorkRequestBuilder<MemoryExtractionQueueWorker>()
                .setInitialDelay(effectiveDelay, TimeUnit.MILLISECONDS)
                .addTag(targetWorkName)
                .build()
        val policy = if (shouldShortenTimer) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(targetWorkName, policy, request)
        if (policy == ExistingWorkPolicy.REPLACE || (!targetRunning && !hasPendingEnqueued)) {
            prefs.edit().putLong(PREF_NEXT_RETRY_AT_PREFIX + targetWorkName, now + effectiveDelay).apply()
        }
        return delay
    }

    companion object {
        internal const val SETTINGS_PREFS_NAME = "mistbell-v3-settings"
        internal const val DEFAULT_MEMORY_API_BASE_URL = "https://api.odys.work/v1"
        const val PREF_USE_JSON_MODE = "memory_extraction_json_mode"
        const val PREF_USE_STREAMING = "memory_extraction_use_streaming"
        const val PREF_MAX_TOKENS = "memory_extraction_max_tokens"
        const val PREF_CUSTOM_PROMPT = "memory_extraction_custom_prompt"
        internal const val PREF_VECTOR_DIRTY_PREFIX = "memory_vector_dirty_"
        internal const val PREF_VECTOR_DIRTY_AT_PREFIX = "memory_vector_dirty_at_"
        private const val PREF_NEXT_RETRY_AT_PREFIX = "memory_extraction_next_retry_at_"

        private const val UNIQUE_WORK_NAME = "mistbell-memory-extraction-queue"
        private const val UNIQUE_RETRY_WORK_NAME = "mistbell-memory-extraction-queue-retry"
        private const val MAX_JOBS_PER_RUN = 10

        // Keep well below Android WorkManager's 10-minute execution limit (4m + 3.5m attempt < 10m).
        private const val MAX_RUN_DURATION_MILLIS = 4 * 60_000L
        private const val CONTINUATION_DELAY_MILLIS = 1_000L
        private const val MIN_RESCHEDULE_IMPROVEMENT_MILLIS = 5_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val JOB_ID_PREFIX_CHARS = 8
        private const val ERROR_DETAIL_CHARS = 180
        private const val EXTRACTION_CONTEXT_FACT_LIMIT = 20
        private const val EXTRACTION_PRIOR_TURN_CHARS = 600
        private val workerExecutionMutex = Mutex()
        private val ACTIVE_STATES =
            setOf(
                MemoryExtractionJob.State.PENDING,
                MemoryExtractionJob.State.RUNNING,
                MemoryExtractionJob.State.RETRY_WAIT,
            )

        fun enqueue(context: Context) {
            val appCtx = context.applicationContext
            val workManager = WorkManager.getInstance(appCtx)
            // Replace an ENQUEUED delayed timer on UNIQUE_WORK_NAME so new jobs or manual retries
            // start immediately, while never cancelling an already-RUNNING worker.
            val immediateRunning =
                runCatching {
                    workManager.getWorkInfosForUniqueWork(UNIQUE_WORK_NAME).get()
                        .any { it.state == WorkInfo.State.RUNNING }
                }.getOrDefault(false)
            val request =
                OneTimeWorkRequestBuilder<MemoryExtractionQueueWorker>()
                    .addTag(UNIQUE_WORK_NAME)
                    .build()
            workManager.enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                if (immediateRunning) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
                request,
            )
            if (!immediateRunning) {
                appCtx.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(PREF_NEXT_RETRY_AT_PREFIX + UNIQUE_WORK_NAME)
                    .apply()
            }
        }

        /**
         * Plans and immediately schedules any trailing unclaimed turns (including < 3 turns)
         * when switching conversations, leaving chat, or tapping manual "Extract now".
         */
        @Suppress("LongParameterList")
        fun enqueuePartialFlush(
            context: Context,
            memoryScopeId: String,
            historyScopeId: String,
            orderedTurns: List<EligibleConversationTurn>,
            providerProfileId: String,
            credentialHandle: String?,
            batchSize: Int = MemoryBatchPolicy.DEFAULT_BATCH_SIZE,
        ): MemoryExtractionJob? {
            val appContext = context.applicationContext
            val repository = MemoryExtractionJobRepository(MemoryExtractionJobStore(appContext))
            val completedCursor =
                appContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                    .getString("memory_extraction_last_success_turn_id_$historyScopeId", null)
            val enqueued =
                repository.enqueueNextBatch(
                    memoryScopeId = memoryScopeId,
                    historyScopeId = historyScopeId,
                    orderedTurns = orderedTurns,
                    providerProfileId = providerProfileId,
                    credentialHandle = credentialHandle,
                    now = System.currentTimeMillis(),
                    batchSize = batchSize,
                    flushPartialBatch = true,
                    completedThroughTurnId = completedCursor,
                )
            if (enqueued != null) enqueue(appContext)
            return enqueued
        }

        /**
         * One-stop Tavern timeline rollback for deleted, edited, or rerolled chat turns:
         * 1. Invalidates queue jobs referencing [turnIds] (revoking any in-flight HTTP commit).
         * 2. Rolls back ledger facts, restores prior single-valued & retracted facts, removes LLM summaries.
         * 3. Clears stale turn cursor if affected and marks vector index dirty for rebuild.
         */
        fun rollbackTurns(
            context: Context,
            memoryScopeId: String,
            historyScopeId: String,
            turnIds: Set<String>,
        ): SessionMemoryRollbackResult {
            val appContext = context.applicationContext
            val cleanTurns = turnIds.map(String::trim).filter(String::isNotEmpty).toSet()
            if (cleanTurns.isEmpty()) return SessionMemoryRollbackResult.RolledBack(0, 0, 0)

            val jobRepository = MemoryExtractionJobRepository(MemoryExtractionJobStore(appContext))
            val invalidatedJobs = runCatching { jobRepository.invalidateTurns(historyScopeId, cleanTurns) }.getOrDefault(0)

            val sessionRepository =
                SessionMemoryRepository(
                    factStore =
                        AtomicTemporalFactStore(
                            appContext,
                            MemoryScopeFileNames.forScope(AtomicTemporalFactStore.DEFAULT_FILE_NAME, memoryScopeId),
                        ),
                    memoryTextStore =
                        AtomicMemoryTextStore(
                            appContext,
                            MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, memoryScopeId),
                        ),
                    overrideStore =
                        AtomicMemoryOverrideStore(
                            appContext,
                            MemoryScopeFileNames.forScope(AtomicMemoryOverrideStore.DEFAULT_FILE_NAME, memoryScopeId),
                        ),
                )
            val result = sessionRepository.rollbackTurns(memoryScopeId, cleanTurns)
            val prefs = appContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
            val cursorKey = "memory_extraction_last_success_turn_id_$historyScopeId"
            val currentCursor = prefs.getString(cursorKey, null)
            val affectedMemory =
                result is SessionMemoryRollbackResult.RolledBack &&
                    (result.removedFacts > 0 || result.restoredFacts > 0 || result.removedSceneSummaries > 0)
            if (currentCursor != null && (currentCursor in cleanTurns || invalidatedJobs > 0 || affectedMemory)) {
                prefs.edit().remove(cursorKey).apply()
            }
            if (affectedMemory) {
                markVectorIndexDirty(appContext, memoryScopeId)
            }
            return result
        }

        fun markVectorIndexDirty(
            context: Context,
            scopeId: String,
        ) {
            context.applicationContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("$PREF_VECTOR_DIRTY_PREFIX$scopeId", true)
                .putLong("$PREF_VECTOR_DIRTY_AT_PREFIX$scopeId", System.currentTimeMillis())
                .apply()
        }

        fun clearVectorIndexDirty(
            context: Context,
            scopeId: String,
        ) {
            context.applicationContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("$PREF_VECTOR_DIRTY_PREFIX$scopeId", false)
                .remove("$PREF_VECTOR_DIRTY_AT_PREFIX$scopeId")
                .apply()
        }

        fun isVectorIndexDirty(
            context: Context,
            scopeId: String,
        ): Boolean =
            context.applicationContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("$PREF_VECTOR_DIRTY_PREFIX$scopeId", false)
    }
}
