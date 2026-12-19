package com.mistbell.tavern.v3.feature.chat

import android.content.Context
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.MemoryTextRecord
import com.mistbell.tavern.v3.core.memory.PassageEmbeddingRuntime
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps chat-screen memory scheduling in one cohesive coordinator.
 *
 * This class intentionally delegates persistence, extraction, and index-building work to the
 * existing specialized coordinators; it only wires the shared screen lifecycle dependencies.
 */
@Suppress("LongParameterList")
internal class ChatMemoryOperationsCoordinator(
    private val context: Context,
    private val memoryCredentialStore: AndroidKeystoreMemoryCredentialStore,
    private val historyStore: SqliteChatHistoryRepository,
    private val historySaveMutex: Mutex,
    private val coroutineScope: CoroutineScope,
    private val diagnosticStore: DiagnosticLogStore,
    private val memoryScopeId: String,
    private val historyScopeId: String,
    private val isIndexRebuildInFlight: () -> Boolean,
    private val setIndexRebuildInFlight: (Boolean) -> Unit,
    private val isChatBusy: () -> Boolean,
    private val setStatus: (String) -> Unit,
    private val historySaveRevision: AtomicLong,
) {
    fun createIndexRebuildCoordinator(): ChatMemoryIndexRebuildCoordinator =
        ChatMemoryIndexRebuildCoordinator(
            coroutineScope = coroutineScope,
            diagnosticStore = diagnosticStore,
            memoryScopeId = memoryScopeId,
            isInFlight = isIndexRebuildInFlight,
            setInFlight = setIndexRebuildInFlight,
            isBusy = isChatBusy,
            setStatus = setStatus,
            appContext = context.applicationContext,
        )

    fun scheduleIndexRebuild(
        records: List<MemoryTextRecord>,
        runtime: PassageEmbeddingRuntime,
        memoryTextStore: AtomicMemoryTextStore,
        vectorSnapshotStore: AtomicVectorSnapshotStore,
        reason: String,
    ) {
        createIndexRebuildCoordinator().schedule(records, runtime, memoryTextStore, vectorSnapshotStore, reason)
    }

    fun scheduleExtractionIfDue(
        providers: ProviderProfileSet,
        history: List<ChatLine>,
    ) {
        ChatMemoryExtractionSchedulingCoordinator(
            context = context,
            memoryCredentialStore = memoryCredentialStore,
            historyStore = historyStore,
            historySaveMutex = historySaveMutex,
            coroutineScope = coroutineScope,
            diagnosticStore = diagnosticStore,
            memoryScopeId = memoryScopeId,
            historyScopeId = historyScopeId,
            setStatus = setStatus,
            historySaveRevision = historySaveRevision,
        ).schedule(providers, history)
    }
}
