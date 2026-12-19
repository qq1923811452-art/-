package com.mistbell.tavern.v3.feature.chat

import android.content.Context
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.MacroDialogueTurn
import com.mistbell.tavern.v3.core.memory.MacroSceneChunker
import com.mistbell.tavern.v3.core.memory.MemoryBatchPolicy
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionJob
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionJobRepository
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionJobStore
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionQueueWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the existing turn batching and durable enqueue flow for memory extraction.
 */
@Suppress("LongParameterList")
internal class ChatMemoryExtractionSchedulingCoordinator(
    private val context: Context,
    private val memoryCredentialStore: AndroidKeystoreMemoryCredentialStore,
    private val historyStore: SqliteChatHistoryRepository,
    private val historySaveMutex: Mutex,
    private val coroutineScope: CoroutineScope,
    private val diagnosticStore: DiagnosticLogStore,
    private val memoryScopeId: String,
    private val historyScopeId: String,
    private val setStatus: (String) -> Unit,
    private val historySaveRevision: AtomicLong,
) {
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun schedule(
        providers: ProviderProfileSet,
        history: List<ChatLine>,
    ) {
        val profile = providers.profileFor(ProviderKind.MEMORY_EXTRACTION) ?: return
        val preferences = context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        val credentialHandle =
            preferences.getString("memory_api_credential_handle", null)
                ?.takeIf(memoryCredentialStore::contains)
        if (credentialHandle == null) {
            setStatus("记忆整理任务尚未排队：请先安全保存独立记忆 API Key。")
            return
        }

        val pairs = mutableListOf<Pair<ChatLine, ChatLine>>()
        var index = 0
        while (index + 1 < history.size) {
            val user = history[index]
            val assistant = history[index + 1]
            if (user.role == "user" && assistant.role == "assistant" &&
                assistant.deliveryState == PersistedChatMessage.DeliveryState.COMPLETE
            ) {
                pairs += user to assistant
            }
            index += 1
        }
        val lastSuccessfulTurnId =
            preferences.getString(
                "memory_extraction_last_success_turn_id_$historyScopeId",
                null,
            )
        val previousIndex = pairs.indexOfLast { it.first.id == lastSuccessfulTurnId }
        val pending = if (previousIndex >= 0) pairs.drop(previousIndex + 1) else pairs
        if (pending.size < MemoryBatchPolicy.DEFAULT_BATCH_SIZE) return

        val conversationId = memoryScopeId
        val snapshotRevision = historySaveRevision.get()
        val historySnapshot = ChatHistorySnapshotFactory.create(history)
        coroutineScope.launch {
            val queuedOutcome =
                runCatching {
                    withContext(Dispatchers.IO) {
                        // Share the same mutex as history saves: commit the source snapshot before
                        // a worker can observe jobs that reference its turn IDs.
                        historySaveMutex.withLock {
                            // A newer save or deletion supersedes this immutable UI-thread snapshot.
                            if (snapshotRevision != historySaveRevision.get()) return@withLock 0 to false
                            historyStore.save(historySnapshot)
                            persistMacroScenes(pending, conversationId)
                            val repository =
                                MemoryExtractionJobRepository(
                                    MemoryExtractionJobStore(context.applicationContext),
                                )
                            val existingJobs = repository.list()
                            // A failed or still-running batch keeps its turns pending. Without this
                            // filter every new turn would enqueue another growing batch that overlaps
                            // the unfinished one, so the queue would accumulate duplicate work.
                            val activeTurnIds = repository.coveredTurnIds(historyScopeId)
                            val jobs =
                                pending
                                    .filterNot { it.first.id in activeTurnIds }
                                    .chunked(MemoryBatchPolicy.DEFAULT_BATCH_SIZE)
                                    .filter { it.size >= MemoryBatchPolicy.DEFAULT_BATCH_SIZE }
                                    .mapIndexed { batchIndex, batch ->
                                        val turnIds = batch.map { it.first.id }
                                        val stableId =
                                            UUID.nameUUIDFromBytes(
                                                (conversationId + "|" + turnIds.joinToString("|")).toByteArray(Charsets.UTF_8),
                                            ).toString()
                                        MemoryExtractionJob(
                                            id = stableId,
                                            conversationId = conversationId,
                                            historyScopeId = historyScopeId,
                                            turnIds = turnIds,
                                            providerProfileId = profile.id,
                                            credentialHandle = credentialHandle,
                                            createdAtEpochMillis =
                                                (System.currentTimeMillis().coerceAtLeast(0L) + batchIndex)
                                                    .coerceAtMost(Long.MAX_VALUE),
                                        )
                                    }
                            var added = 0
                            jobs.forEach { job ->
                                val existing = existingJobs.firstOrNull { it.id == job.id }
                                if (existing == null && repository.enqueue(job)) added += 1
                            }
                            val now = System.currentTimeMillis()
                            val hasDueExisting =
                                existingJobs.any { job ->
                                    job.state == MemoryExtractionJob.State.PENDING ||
                                        (
                                            job.state == MemoryExtractionJob.State.RETRY_WAIT &&
                                                job.nextAttemptAtEpochMillis <= now
                                        )
                                }
                            added to (added > 0 || hasDueExisting)
                        }
                    }
                }.getOrElse { error ->
                    diagnosticStore.warn(
                        "memory.extraction.queue_enqueue_failed",
                        "reason=${error::class.java.simpleName}",
                    )
                    setStatus("记忆整理任务未能安全入队；聊天记录仍保留，稍后可重试。")
                    return@launch
                }
            val (queuedCount, shouldWakeWorker) = queuedOutcome
            if (shouldWakeWorker) {
                MemoryExtractionQueueWorker.enqueue(context.applicationContext)
            }
            diagnosticStore.info("memory.extraction.queue_enqueued", "jobs=$queuedCount")
            setStatus(
                if (queuedCount > 0) {
                    "已将 $queuedCount 批记忆整理任务写入持久化队列；后台任务会独立重试，不影响聊天回复。"
                } else {
                    "记忆整理队列已检查；已有任务不会重复入队。"
                },
            )
        }
    }

    private fun persistMacroScenes(
        pending: List<Pair<ChatLine, ChatLine>>,
        conversationId: String,
    ) {
        val scenes =
            MacroSceneChunker.chunkDialogueTurns(
                conversationId = conversationId,
                turns =
                    pending.map { (user, assistant) ->
                        MacroDialogueTurn(user.id, user.content, assistant.content)
                    },
            )
        if (scenes.isEmpty()) return
        runCatching {
            val memoryTextStore =
                AtomicMemoryTextStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, conversationId),
                )
            memoryTextStore.update { existing ->
                val groupPrefixes = scenes.map { it.id.substringBeforeLast(":chunk:") + ":" }.toSet()
                existing.filterNot { record -> groupPrefixes.any(record.id::startsWith) } + scenes
            }
        }.onFailure { error ->
            diagnosticStore.warn(
                "memory.scene.persist_failed",
                "reason=${error::class.java.simpleName}",
            )
        }
    }
}
