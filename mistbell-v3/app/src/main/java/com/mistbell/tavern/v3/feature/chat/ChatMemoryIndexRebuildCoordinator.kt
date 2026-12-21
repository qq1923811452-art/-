@file:Suppress(
    "LongMethod",
)

package com.mistbell.tavern.v3.feature.chat

import android.content.Context
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuildResult
import com.mistbell.tavern.v3.core.memory.MemoryIndexRebuilder
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.PassageEmbeddingRuntime
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.core.storage.VectorSnapshotLoadResult
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionQueueWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns background index rebuild scheduling and guarded Base + Delta persistence.
 *
 * When an Android [appContext] is available and a compatible base snapshot exists on disk, writes
 * small updates into a base-bound `.delta` overlay via [MemoryIndexRebuilder.rebuildIncremental]
 * and compacts automatically once thresholds are reached.
 */
@Suppress("LongParameterList")
internal class ChatMemoryIndexRebuildCoordinator(
    private val coroutineScope: CoroutineScope,
    private val diagnosticStore: DiagnosticLogStore,
    private val memoryScopeId: String,
    private val isInFlight: () -> Boolean,
    private val setInFlight: (Boolean) -> Unit,
    private val isBusy: () -> Boolean,
    private val setStatus: (String) -> Unit,
    private val appContext: Context? = null,
) {
    fun schedule(
        records: List<MemoryTextRecord>,
        runtime: PassageEmbeddingRuntime,
        memoryTextStore: AtomicMemoryTextStore,
        vectorSnapshotStore: AtomicVectorSnapshotStore,
        reason: String,
    ) {
        if (records.isEmpty()) {
            diagnosticStore.info("memory.index.rebuild_not_needed", "reason=empty_source; scope=${memoryScopeId.take(8)}")
            if (!isInFlight()) {
                setInFlight(true)
                coroutineScope.launch(Dispatchers.IO) {
                    try {
                        val dirtyAtBefore = readVectorDirtyAtMillis()
                        val vectorFile = resolveVectorFile()
                        val deltaFile = vectorFile?.let(IncrementalVectorIndexPolicy::deltaFileFor)
                        runCatching {
                            memoryTextStore.commitIndexIfCurrent(emptyList()) {
                                vectorSnapshotStore.delete()
                                deltaFile?.delete()
                            }
                            clearVectorDirtyIfUnchanged(dirtyAtBefore)
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) {
                            setInFlight(false)
                        }
                    }
                }
            }
            return
        }
        if (isInFlight()) {
            diagnosticStore.info("memory.index.rebuild_already_running", "scope=${memoryScopeId.take(8)}")
            return
        }
        setInFlight(true)
        val scopePrefix = memoryScopeId.take(8)
        diagnosticStore.info(
            "memory.index.rebuild_scheduled",
            "reason=$reason; records=${records.size}; scope=$scopePrefix",
        )
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val dirtyAtBefore = readVectorDirtyAtMillis()
                val loaded = vectorSnapshotStore.load(runtime.modelId, runtime.dimensions)
                val previous = (loaded as? VectorSnapshotLoadResult.Loaded)?.snapshot
                val rebuilder =
                    MemoryIndexRebuilder(
                        runtime = runtime,
                        // Source text is already durable; validate it and save vectors under one lock.
                        saveSourceTexts = { },
                        saveSnapshot = { snapshot ->
                            memoryTextStore.commitIndexIfCurrent(records) { vectorSnapshotStore.save(snapshot) }
                        },
                        onProgress = { progress ->
                            diagnosticStore.info(
                                "memory.index.rebuild_work",
                                "reused=${progress.reusedRecords}; embedded=${progress.embeddedRecords}; " +
                                    "embeddingRequests=${progress.embeddingRequests}; scope=$scopePrefix",
                            )
                        },
                    )

                val vectorFile = resolveVectorFile()
                val deltaFile = vectorFile?.let(IncrementalVectorIndexPolicy::deltaFileFor)
                val result =
                    if (vectorFile != null && deltaFile != null) {
                        val existingDelta =
                            if (previous != null) {
                                IncrementalVectorIndexPolicy.loadMatchingDelta(vectorFile, deltaFile)
                            } else {
                                null
                            }
                        val baseSha256 =
                            if (previous != null) {
                                IncrementalVectorIndexPolicy.readSnapshotChecksum(vectorFile)
                            } else {
                                null
                            }
                        rebuilder.rebuildIncremental(
                            records = records,
                            base = previous,
                            existingDelta = existingDelta,
                            saveDelta = { delta ->
                                memoryTextStore.commitIndexIfCurrent(records) {
                                    IncrementalVectorIndexPolicy.writeDeltaAtomically(delta, deltaFile)
                                }
                            },
                            clearDelta = { runCatching { deltaFile.delete() } },
                            baseSnapshotSha256 = baseSha256,
                        )
                    } else {
                        rebuilder.rebuild(records, previous)
                    }

                val hasDelta = deltaFile?.isFile == true
                if (result is MemoryIndexRebuildResult.Success) {
                    clearVectorDirtyIfUnchanged(dirtyAtBefore)
                }
                withContext(Dispatchers.Main) {
                    when (result) {
                        is MemoryIndexRebuildResult.Success -> {
                            diagnosticStore.info(
                                "memory.index.background_rebuild_succeeded",
                                "records=${result.indexedRecords}; dimensions=${result.dimensions}; " +
                                    "hasDelta=$hasDelta; scope=$scopePrefix",
                            )
                            if (!isBusy()) {
                                setStatus(
                                    if (hasDelta) {
                                        "后台记忆索引增量刷新完成：${result.indexedRecords} 条。"
                                    } else {
                                        "后台记忆索引重建完成：${result.indexedRecords} 条。"
                                    },
                                )
                            }
                        }
                        is MemoryIndexRebuildResult.Failed -> {
                            diagnosticStore.warn(
                                "memory.index.background_rebuild_failed",
                                "stage=${result.stage}; reason=${result.reason}; scope=$scopePrefix",
                            )
                            if (!isBusy()) {
                                setStatus(
                                    "本地记忆索引重建失败（${result.stage}）；" +
                                        "本轮不会注入记忆，聊天仍可继续。",
                                )
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    setInFlight(false)
                }
            }
        }
    }

    private fun resolveVectorFile(): File? {
        val ctx = appContext ?: return null
        val fileName = MemoryScopeFileNames.forScope(AtomicVectorSnapshotStore.DEFAULT_FILE_NAME, memoryScopeId)
        return File(ctx.filesDir, fileName)
    }

    private fun readVectorDirtyAtMillis(): Long {
        val ctx = appContext ?: return 0L
        return runCatching {
            ctx.getSharedPreferences(MemoryExtractionQueueWorker.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
                .getLong("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_AT_PREFIX}$memoryScopeId", 0L)
        }.getOrDefault(0L)
    }

    private fun clearVectorDirtyIfUnchanged(dirtyAtBefore: Long) {
        val ctx = appContext ?: return
        runCatching {
            val prefs = ctx.getSharedPreferences(MemoryExtractionQueueWorker.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
            val currentDirtyAt =
                prefs.getLong("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_AT_PREFIX}$memoryScopeId", 0L)
            if (currentDirtyAt <= dirtyAtBefore) {
                MemoryExtractionQueueWorker.clearVectorIndexDirty(ctx, memoryScopeId)
            }
        }
    }
}
