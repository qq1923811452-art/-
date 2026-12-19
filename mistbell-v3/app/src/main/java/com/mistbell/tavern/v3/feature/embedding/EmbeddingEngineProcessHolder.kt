@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.embedding

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.core.memory.CachedKeywordIndex
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCache
import com.mistbell.tavern.v3.feature.character.CharacterRedlineOocGuard
import com.mistbell.tavern.v3.feature.character.CharacterVisualIndex
import com.mistbell.tavern.v3.feature.chat.ChatMediaThumbnailMemory
import com.mistbell.tavern.v3.feature.chat.TurnClassificationRouter
import com.mistbell.tavern.v3.feature.worldbook.WorldbookSemanticSoftGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Owns one initialized native engine for the process, independent of Activity lifecycle. */
@Suppress("TooManyFunctions")
object EmbeddingEngineProcessHolder : ComponentCallbacks2 {
    private data class EngineKey(
        val canonicalPath: String,
        val sizeBytes: Long,
        val lastModified: Long,
        val npuModelCompatible: Boolean,
    )

    private data class Entry(
        val key: EngineKey,
        val attemptedModalities: EmbeddingModalityConfig,
        val engine: LiteRtLmEmbeddingGemma2Engine,
    )

    enum class CloseReason { MODEL_CHANGED, MEMORY_PRESSURE, IDLE_TIMEOUT, EXPLICIT }

    private const val IDLE_RELEASE_DELAY_MS = 120_000L
    private const val BUSY_TRIM_RETRY_DELAY_MS = 10_000L
    private const val CACHE_LOG_BATCH_THRESHOLD = 64
    private const val UPGRADE_BUSY_WAIT_STEP_MS = 25L
    private const val UPGRADE_BUSY_WAIT_MAX_ATTEMPTS = 80

    private val mutex = Mutex()
    private val stateLock = Any()
    private val pendingCacheHits = AtomicInteger(0)
    private val pendingCacheMisses = AtomicInteger(0)
    private val maintenanceExecutor =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "embedding-engine-maintenance").apply { isDaemon = true }
        }

    @Volatile private var current: Entry? = null
    private var lastRequestedKey: EngineKey? = null

    @Volatile private var registeredContext: Context? = null

    @Volatile private var lastActivityEpochMillis: Long = 0L
    private var pendingDeferredClose: ScheduledFuture<*>? = null
    private var memoryGeneration = 0L

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    suspend fun acquire(
        context: Context,
        modelFile: File,
        npuModelCompatible: Boolean,
        diagnostics: DiagnosticLogStore = DiagnosticLogStore(context.applicationContext.filesDir),
        modalities: EmbeddingModalityConfig = EmbeddingModalityConfig.TEXT_ONLY,
    ): LiteRtLmEmbeddingGemma2Engine {
        val appContext = context.applicationContext
        installCacheLogger(diagnostics)
        registerCallbacks(appContext)
        noteActivity()
        val key =
            withContext(Dispatchers.IO) {
                EngineKey(modelFile.canonicalPath, modelFile.length(), modelFile.lastModified(), npuModelCompatible)
            }
        mutex.lock()
        try {
            val existing = synchronized(stateLock) { current?.takeIf { it.key == key } }
            val modalitiesCovered = existing?.attemptedModalities?.satisfies(modalities) == true
            val reusable =
                if (existing != null && modalitiesCovered) {
                    withContext(Dispatchers.IO) { existing.engine.isUsable() }
                } else {
                    false
                }
            if (reusable && existing != null) {
                noteActivity()
                return existing.engine
            }
            val mergedModalities =
                existing?.attemptedModalities?.merge(modalities) ?: modalities
            if (existing != null) {
                var waited = 0
                while (existing.engine.isBusy() && waited < UPGRADE_BUSY_WAIT_MAX_ATTEMPTS) {
                    delay(UPGRADE_BUSY_WAIT_STEP_MS)
                    waited++
                }
                synchronized(stateLock) {
                    if (current === existing) current = null
                }
                withContext(Dispatchers.IO) { runCatching { existing.engine.close() } }
            }
            val modelChanged =
                synchronized(stateLock) {
                    val changed = lastRequestedKey != null && lastRequestedKey != key
                    lastRequestedKey = key
                    changed
                }
            val replaced = detachCurrent(clearCache = modelChanged)
            if (replaced != null) {
                withContext(Dispatchers.IO) { runCatching { replaced.engine.close() } }
            }
            val generationAtStart = synchronized(stateLock) { memoryGeneration }
            val engine =
                withContext(Dispatchers.IO) {
                    LiteRtLmEmbeddingGemma2Engine(
                        context = appContext,
                        modelFile = modelFile,
                        npuModelCompatible = npuModelCompatible,
                        diagnostics = diagnostics,
                        requestedModalities = mergedModalities,
                    )
                }
            try {
                engine.initialize()
            } catch (failure: Throwable) {
                withContext(Dispatchers.IO) { runCatching { engine.close() } }
                throw failure
            }
            val retained =
                synchronized(stateLock) {
                    if (generationAtStart != memoryGeneration) {
                        false
                    } else {
                        current = Entry(key, mergedModalities, engine)
                        cancelPendingDeferredCloseLocked()
                        true
                    }
                }
            if (!retained) {
                withContext(Dispatchers.IO) { runCatching { engine.close() } }
                error("Embedding engine was released during initialization; retry after memory pressure.")
            }
            noteActivity()
            return engine
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Status of the engine already owned by this process, or null when nothing is loaded.
     * Never initializes the runtime: opening a settings screen must not start native inference.
     */
    suspend fun currentStatusOrNull(
        modelFile: File,
        npuModelCompatible: Boolean,
    ): InferenceRuntimeStatus? =
        withContext(Dispatchers.IO) {
            val key =
                EngineKey(
                    modelFile.canonicalPath,
                    modelFile.length(),
                    modelFile.lastModified(),
                    npuModelCompatible,
                )
            val entry = synchronized(stateLock) { current?.takeIf { it.key == key } } ?: return@withContext null
            // currentStatus shares the native inference lock; never wait for it on the UI thread.
            val status = entry.engine.currentStatus()
            synchronized(stateLock) { status.takeIf { current === entry } }
        }

    /**
     * Returns the already-loaded usable engine for opportunistic background work (such as semantic
     * deduplication), or null without cold-starting the native runtime.
     */
    suspend fun currentEngineOrNull(): LiteRtLmEmbeddingGemma2Engine? =
        withContext(Dispatchers.IO) {
            val entry = synchronized(stateLock) { current } ?: return@withContext null
            if (entry.engine.isUsable()) {
                synchronized(stateLock) { entry.engine.takeIf { current === entry } }
                    ?.also { noteActivity() }
            } else {
                null
            }
        }

    /** Records inference activity so background idle timers never tear down an active engine. */
    internal fun noteActivity() {
        lastActivityEpochMillis = System.currentTimeMillis()
        synchronized(stateLock) {
            cancelPendingDeferredCloseLocked()
        }
    }

    fun close(reason: CloseReason = CloseReason.EXPLICIT) {
        val old = detachForClose(reason)
        old?.let { runCatching { it.engine.close() } }
    }

    /**
     * Aggregates per-item batch cache hits/misses into periodic summary events so a 310-record
     * rebuild writes ~5 log entries instead of 310, while keeping interactive cachedQuery() hits
     * and truncation warnings immediate.
     */
    private fun installCacheLogger(diagnostics: DiagnosticLogStore) {
        EmbeddingVectorCache.setLogger { event, detail ->
            when {
                event == "embedding.cache.hit" && "engineInitializationSkipped=true" in detail ->
                    runCatching { diagnostics.info(event, detail) }
                event == "embedding.cache.hit" -> {
                    val hits = pendingCacheHits.incrementAndGet()
                    if (hits + pendingCacheMisses.get() >= CACHE_LOG_BATCH_THRESHOLD) {
                        flushCacheLogSummary(diagnostics)
                    }
                }
                event == "embedding.cache.miss" -> {
                    val misses = pendingCacheMisses.incrementAndGet()
                    if (pendingCacheHits.get() + misses >= CACHE_LOG_BATCH_THRESHOLD) {
                        flushCacheLogSummary(diagnostics)
                    }
                }
                else -> runCatching { diagnostics.info(event, detail) }
            }
        }
    }

    private fun flushCacheLogSummary(diagnostics: DiagnosticLogStore) {
        val hits = pendingCacheHits.getAndSet(0)
        val misses = pendingCacheMisses.getAndSet(0)
        if (hits == 0 && misses == 0) return
        runCatching {
            diagnostics.info("embedding.cache.summary", "hits=$hits; misses=$misses")
        }
    }

    /** Detaches immediately so callers stop reusing the engine, then releases native resources off the UI thread. */
    private fun closeAsync(reason: CloseReason) {
        val old = detachForClose(reason) ?: return
        runCatching {
            maintenanceExecutor.execute { runCatching { old.engine.close() } }
        }.onFailure {
            runCatching { old.engine.close() }
        }
    }

    private fun scheduleDeferredClose(
        expected: Entry,
        delayMs: Long,
        reason: CloseReason,
    ) {
        synchronized(stateLock) {
            if (current !== expected) return
            cancelPendingDeferredCloseLocked()
            pendingDeferredClose =
                runCatching {
                    maintenanceExecutor.schedule(
                        { runDeferredClose(expected, reason) },
                        delayMs.coerceAtLeast(1_000L),
                        TimeUnit.MILLISECONDS,
                    )
                }.getOrNull()
        }
    }

    @Suppress("ReturnCount")
    private fun runDeferredClose(
        expected: Entry,
        reason: CloseReason,
    ) {
        val active = synchronized(stateLock) { current } ?: return
        if (active !== expected) return
        if (expected.engine.isBusy()) {
            scheduleDeferredClose(expected, BUSY_TRIM_RETRY_DELAY_MS, reason)
            return
        }
        if (reason == CloseReason.IDLE_TIMEOUT) {
            val idleMs = System.currentTimeMillis() - lastActivityEpochMillis
            if (idleMs < IDLE_RELEASE_DELAY_MS) {
                scheduleDeferredClose(expected, IDLE_RELEASE_DELAY_MS - idleMs, reason)
                return
            }
        }
        val detached =
            synchronized(stateLock) {
                if (current !== expected) return
                memoryGeneration++
                cancelPendingDeferredCloseLocked()
                current = null
                expected
            }
        runCatching { detached.engine.close() }
    }

    private fun detachForClose(reason: CloseReason): Entry? {
        synchronized(stateLock) {
            memoryGeneration++
            cancelPendingDeferredCloseLocked()
            if (reason == CloseReason.MODEL_CHANGED) lastRequestedKey = null
        }
        return detachCurrent(clearCache = reason == CloseReason.MODEL_CHANGED)
    }

    private fun detachCurrent(clearCache: Boolean = false): Entry? {
        val old = synchronized(stateLock) { current.also { current = null } }
        if (clearCache) EmbeddingVectorCache.clear()
        return old
    }

    private fun cancelPendingDeferredCloseLocked() {
        pendingDeferredClose?.cancel(false)
        pendingDeferredClose = null
    }

    private fun registerCallbacks(context: Context) {
        synchronized(stateLock) {
            if (registeredContext == null) {
                context.registerComponentCallbacks(this)
                registeredContext = context
            }
        }
    }

    private fun clearAuxiliaryCachesAsync() {
        val task =
            Runnable {
                runCatching { EmbeddingVectorCache.clear() }
                runCatching { CachedKeywordIndex.clear() }
                runCatching { VectorSnapshotCache.clear() }
                runCatching { WorldbookSemanticSoftGate.clearCache() }
                runCatching { CharacterRedlineOocGuard.clearCache() }
                runCatching { TurnClassificationRouter.clearCache() }
                runCatching { CharacterVisualIndex.clearCache() }
                runCatching { ChatMediaThumbnailMemory.clear() }
            }
        runCatching { maintenanceExecutor.execute(task) }.onFailure { task.run() }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        // ComponentCallbacks2 runs on the main thread; never block it waiting on the native inference lock.
        val entry = synchronized(stateLock) { current }
        when {
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                clearAuxiliaryCachesAsync()
                if (entry != null) closeAsync(CloseReason.MEMORY_PRESSURE)
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                    clearAuxiliaryCachesAsync()
                }
                if (entry != null) {
                    if (entry.engine.isBusy()) {
                        scheduleDeferredClose(entry, BUSY_TRIM_RETRY_DELAY_MS, CloseReason.MEMORY_PRESSURE)
                    } else {
                        closeAsync(CloseReason.MEMORY_PRESSURE)
                    }
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                if (entry != null) {
                    scheduleDeferredClose(entry, IDLE_RELEASE_DELAY_MS, CloseReason.IDLE_TIMEOUT)
                }
            }
        }
    }

    override fun onLowMemory() {
        clearAuxiliaryCachesAsync()
        closeAsync(CloseReason.MEMORY_PRESSURE)
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit
}
