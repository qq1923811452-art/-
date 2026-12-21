@file:Suppress(
    "LargeClass",
)

package com.mistbell.tavern.v3.feature.embedding

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Real Android adapter for LiteRT-LM's EmbeddingEngine.
 *
 * The model bundle must already exist locally. This class never downloads model files or sends
 * embedding input to a network service. Backend status means the LiteRT-LM backend successfully
 * initialized; the SDK does not expose per-operation hardware telemetry, so device-level NPU use
 * still requires a device run and runtime/native logs.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class LiteRtLmEmbeddingGemma2Engine(
    context: Context,
    private val modelFile: File,
    private val preferredBackends: List<InferenceBackend> =
        listOf(
            InferenceBackend.NPU,
            InferenceBackend.GPU,
            InferenceBackend.CPU,
        ),
    private val npuModelCompatible: Boolean = false,
    /** Explicit one-shot diagnostic only; never marks the runtime as verified. */
    private val allowDiagnosticNpuProbe: Boolean = false,
    private val diagnostics: DiagnosticLogStore = DiagnosticLogStore(context.applicationContext.filesDir),
    /** Explicit experimental route for GPU/CPU baselines using the Qualcomm-targeted model. */
    private val allowDiagnosticAlternateBackendProbe: Boolean = false,
    private val requestedModalities: EmbeddingModalityConfig = EmbeddingModalityConfig.TEXT_ONLY,
) : MultimodalEmbeddingGemma2Engine, AutoCloseable {
    private val appContext = context.applicationContext
    private val cacheRootDirectory =
        File(
            appContext.noBackupFilesDir ?: appContext.cacheDir,
            CACHE_SUBDIR_NAME,
        )
    private val cacheDirectory = File(cacheRootDirectory, modelCacheDirectoryName(modelFile))
    private val lock = ReentrantLock(true)
    private val priorityWaiters = AtomicInteger(0)
    private val activeInferences = AtomicInteger(0)

    @Volatile
    private var closePending = false
    private var npuEvidenceVerified = false
    internal var lastNpuEvidenceResult: NpuEvidenceStore.WriteResult? = null
    private var backendAvailability: LiteRtBackendAvailability? = null
    private var backendOrder: List<InferenceBackend> = emptyList()
    private var skippedBackendReasons: List<String> = emptyList()
    private var engine: EmbeddingEngine? = null
    private var selectedBackend = InferenceBackend.UNKNOWN
    private var fallbackReason: String? = null
    private var lastError: String? = null
    private var hasSuccessfulInference = false
    private var npuResourceSnapshotLogged = false

    @Volatile
    private var activeCapabilities = EmbeddingModalityCapabilities()

    @Volatile
    private var activeVisionBackend: InferenceBackend? = null

    @Volatile
    private var activeAudioBackend: InferenceBackend? = null

    override val runtimeId: String = RUNTIME_ID
    override val cacheProfileId: String
        get() = EmbeddingVectorCache.modelProfileId(modelFile, npuModelCompatible)

    init {
        require(modelFile.extension.equals("litertlm", ignoreCase = true)) {
            "EmbeddingGemma 2 model must be a .litertlm bundle."
        }
    }

    private fun refreshBackendPreflight(npuRuntimeValidated: Boolean) {
        val availability = detectBackendAvailability(npuRuntimeValidated)
        backendAvailability = availability
        backendOrder = selectBackendOrder(availability)
        skippedBackendReasons = buildSkippedBackendReasons(availability)
    }

    private fun detectBackendAvailability(npuRuntimeValidated: Boolean): LiteRtBackendAvailability =
        LiteRtBackendAvailability.detect(
            nativeLibraryDir = File(appContext.applicationInfo.nativeLibraryDir),
            isArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" },
            npuModelCompatible = npuModelCompatible,
            npuRuntimeValidated = npuRuntimeValidated,
            apkFiles =
                buildList {
                    add(File(appContext.applicationInfo.sourceDir))
                    appContext.applicationInfo.splitSourceDirs.orEmpty().forEach { add(File(it)) }
                },
            androidApiLevel = Build.VERSION.SDK_INT,
            allowDiagnosticNpuProbe = allowDiagnosticNpuProbe,
        )

    private fun selectBackendOrder(availability: LiteRtBackendAvailability): List<InferenceBackend> =
        preferredBackends
            .filter { it != InferenceBackend.UNKNOWN && availability.isAvailable(it) }
            .filter { !npuModelCompatible || it == InferenceBackend.NPU || allowDiagnosticAlternateBackendProbe }
            .distinct()

    private fun buildSkippedBackendReasons(availability: LiteRtBackendAvailability): List<String> =
        buildList {
            if (InferenceBackend.NPU in preferredBackends && !availability.isAvailable(InferenceBackend.NPU)) {
                add("NPU skipped: " + availability.npuReason)
            }
            if (npuModelCompatible && !allowDiagnosticAlternateBackendProbe) {
                add("Qualcomm SM8650 model is NPU-only in production; GPU/CPU fallback is disabled.")
            } else if (npuModelCompatible && allowDiagnosticAlternateBackendProbe) {
                add("Diagnostic-only alternate backend experiment enabled; this does not enable production fallback.")
            } else if (InferenceBackend.GPU in preferredBackends && !availability.isAvailable(InferenceBackend.GPU)) {
                add("GPU skipped: " + availability.gpuReason)
            }
        }

    fun isUsable(): Boolean = !closePending && lock.withLock { engine != null && selectedBackend != InferenceBackend.UNKNOWN }

    /** True while at least one infer() call is actively in flight or waiting on this engine. */
    fun isBusy(): Boolean = activeInferences.get() > 0

    override fun capabilities(): EmbeddingModalityCapabilities = activeCapabilities

    private data class ModalityBackendPlan(
        val vision: InferenceBackend?,
        val audio: InferenceBackend?,
    )

    private fun buildModalityPlans(textBackend: InferenceBackend): List<ModalityBackendPlan> {
        if (requestedModalities.isTextOnly) {
            return listOf(ModalityBackendPlan(vision = null, audio = null))
        }
        val visionCandidates: List<InferenceBackend?> =
            if (!requestedModalities.enableVision) {
                listOf(null)
            } else {
                buildList {
                    when (textBackend) {
                        InferenceBackend.NPU -> {
                            add(InferenceBackend.NPU)
                            add(InferenceBackend.CPU)
                        }
                        InferenceBackend.GPU -> {
                            add(InferenceBackend.GPU)
                            add(InferenceBackend.CPU)
                        }
                        else -> add(InferenceBackend.CPU)
                    }
                }
            }
        val audioBackend = if (requestedModalities.enableAudio) InferenceBackend.CPU else null
        return buildList {
            for (vision in visionCandidates) {
                add(ModalityBackendPlan(vision = vision, audio = audioBackend))
            }
            if (requestedModalities.enableVision && requestedModalities.enableAudio) {
                for (vision in visionCandidates) {
                    add(ModalityBackendPlan(vision = vision, audio = null))
                }
                add(ModalityBackendPlan(vision = null, audio = audioBackend))
            }
            add(ModalityBackendPlan(vision = null, audio = null))
        }.distinct()
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount", "TooGenericExceptionCaught")
    private fun initializeEngineForBackendLocked(
        backend: InferenceBackend,
        failures: MutableList<String>,
        isFallback: Boolean,
    ): EmbeddingEngine? {
        val modalityPlans = buildModalityPlans(backend)
        val startEvent =
            if (isFallback) "embedding.backend.fallback.initialize.started" else "embedding.backend.initialize.started"
        val failEvent =
            if (isFallback) "embedding.backend.fallback.initialize.failed" else "embedding.backend.initialize.failed"
        for (plan in modalityPlans) {
            logInfo(
                startEvent,
                "backend=${backend.name}; vision=${plan.vision?.name ?: "none"}; " +
                    "audio=${plan.audio?.name ?: "none"}",
            )
            var candidate: EmbeddingEngine? = null
            try {
                val created =
                    EmbeddingEngine(
                        EmbeddingEngineConfig(
                            modelPath = modelFile.absolutePath,
                            backend = backend.toLiteRtBackend(),
                            visionBackend = plan.vision?.toLiteRtBackend(),
                            audioBackend = plan.audio?.toLiteRtBackend(),
                            cacheDir = cacheDirectory.absolutePath,
                        ),
                    )
                candidate = created
                created.initialize()
                engine = created
                selectedBackend = backend
                activeVisionBackend = plan.vision
                activeAudioBackend = plan.audio
                activeCapabilities =
                    EmbeddingModalityCapabilities(
                        visionReady = plan.vision != null,
                        audioReady = plan.audio != null,
                    )
                npuResourceSnapshotLogged = false
                val modalityDegraded =
                    (requestedModalities.enableVision && !activeCapabilities.visionReady) ||
                        (requestedModalities.enableAudio && !activeCapabilities.audioReady)
                if (modalityDegraded) {
                    logWarn(
                        "embedding.modality.fallback",
                        "backend=${backend.name}; requestedVision=${requestedModalities.enableVision}; " +
                            "requestedAudio=${requestedModalities.enableAudio}; " +
                            "visionReady=${activeCapabilities.visionReady}; " +
                            "audioReady=${activeCapabilities.audioReady}",
                    )
                }
                return created
            } catch (cancelled: CancellationException) {
                candidate?.let { runCatching { it.close() } }
                throw cancelled
            } catch (error: Exception) {
                candidate?.let { runCatching { it.close() } }
                val reason = failureDetail(backend, error)
                val hasMorePlans = plan != modalityPlans.last()
                if (hasMorePlans) {
                    logWarn(
                        "embedding.modality.plan_failed",
                        "backend=${backend.name}; vision=${plan.vision?.name ?: "none"}; " +
                            "audio=${plan.audio?.name ?: "none"}; $reason",
                    )
                } else {
                    failures += reason
                    logWarn(failEvent, reason)
                }
            } catch (error: LinkageError) {
                candidate?.let { runCatching { it.close() } }
                val reason = failureDetail(backend, error, fallbackMessage = "native runtime unavailable")
                failures += reason
                logWarn(failEvent, reason)
                break
            }
        }
        return null
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "TooGenericExceptionCaught")
    suspend fun initialize() =
        withContext(Dispatchers.IO) {
            lock.withLock {
                check(engine == null) { "EmbeddingGemma 2 engine is already initialized." }
                closePending = false
                // Evidence validation hashes the installed APK and potentially a large model bundle.
                // Keep it on Dispatchers.IO and defer it until initialization, never construction.
                val evidenceVerified = npuModelCompatible && appContext.hasVerifiedNpuRuntimeManifest()
                npuEvidenceVerified = evidenceVerified
                refreshBackendPreflight(evidenceVerified)
                require(backendOrder.isNotEmpty()) {
                    if (npuModelCompatible) {
                        "The Qualcomm SM8650 model requires a verified NPU runtime. Install a compatible runtime or" +
                            " select the portable EmbeddingGemma model for CPU/GPU testing."
                    } else {
                        "No requested embedding backend is available. Check the packaged GPU runtime; CPU fallback is" +
                            " available only for the portable model."
                    }
                }
                skippedBackendReasons.forEach { logWarn("embedding.backend.skipped.preflight", it) }
                if (allowDiagnosticNpuProbe && npuModelCompatible) {
                    logWarn(
                        "embedding.npu.diagnostic_probe.enabled",
                        "manifestVerified=$npuEvidenceVerified; productionBackendVerification=unchanged",
                    )
                }
                try {
                    check(modelFile.isFile && modelFile.canRead()) {
                        "EmbeddingGemma 2 model bundle is missing or unreadable."
                    }
                    check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
                        "LiteRT-LM cache directory could not be created."
                    }
                    pruneStaleCacheDirectories(cacheRootDirectory, keep = cacheDirectory, maxEntries = MAX_CACHE_DIRS)
                } catch (error: Exception) {
                    lastError =
                        "${error::class.java.simpleName}: ${error.message ?: "runtime initialization failed"}"
                            .take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                    logError("embedding.initialize.preflight.failed", lastError.orEmpty())
                    throw error
                }

                // Preflight skips are diagnostic context, not proof that runtime fallback occurred.
                // Only actual backend initialization/inference failures may set runtimeFallbackApplied.
                val failures = mutableListOf<String>()
                lastError = null
                logInfo(
                    "embedding.initialize.started",
                    "backendOrder=${backendOrder.joinToString(
                        ",",
                    )}; nativeLibraryDir=${appContext.applicationInfo.nativeLibraryDir}; runtimeFallbackApplied=false",
                )
                for (backend in backendOrder) {
                    val created = initializeEngineForBackendLocked(backend, failures, isFallback = false)
                    if (created != null) {
                        hasSuccessfulInference = false
                        fallbackReason =
                            failures.takeIf { it.isNotEmpty() }
                                ?.joinToString("; ")
                                ?.take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                        EmbeddingEngineProcessHolder.noteActivity()
                        logInfo(
                            "embedding.initialize.succeeded",
                            "backend=${backend.name}; vision=${activeVisionBackend?.name ?: "none"}; " +
                                "audio=${activeAudioBackend?.name ?: "none"}; " +
                                "runtimeFallbackApplied=${fallbackReason != null}",
                        )
                        return@withLock
                    }
                }
                selectedBackend = InferenceBackend.UNKNOWN
                lastError =
                    "No configured backend initialized successfully: ${failures.joinToString("; ")}"
                        .take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                logError("embedding.initialize.failed", lastError.orEmpty())
                throw IllegalStateException(lastError)
            }
        }

    override suspend fun infer(formattedInputs: List<String>): EmbeddingBatch =
        infer(formattedInputs, highPriority = isInteractiveQueryBatch(formattedInputs))

    @Suppress("LongMethod", "TooGenericExceptionCaught")
    suspend fun infer(
        formattedInputs: List<String>,
        highPriority: Boolean,
    ): EmbeddingBatch =
        withContext(Dispatchers.IO) {
            require(formattedInputs.isNotEmpty()) { "Embedding input batch must not be empty." }
            require(formattedInputs.all(String::isNotBlank)) { "Embedding inputs must not be blank." }
            activeInferences.incrementAndGet()
            EmbeddingEngineProcessHolder.noteActivity()
            try {
                val subBatches =
                    if (highPriority) {
                        listOf(formattedInputs)
                    } else {
                        planSubBatches(formattedInputs)
                    }
                val startedAt = System.nanoTime()
                val inputCharLengths = formattedInputs.joinToString(",") { it.length.toString() }
                val totalChars = formattedInputs.sumOf(String::length)
                val maxChars = formattedInputs.maxOf(String::length)
                val options =
                    EmbeddingOptions(
                        normalize = true,
                        outputSize = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
                    )
                val collectedVectors = ArrayList<List<Float>>(formattedInputs.size)
                var pinnedBackend = InferenceBackend.UNKNOWN
                var finalStatus: InferenceRuntimeStatus? = null
                var attemptIndex = 0
                while (attemptIndex < subBatches.size) {
                    currentCoroutineContext().ensureActive()
                    if (!highPriority) yieldForHighPriority()
                    val subBatch = subBatches[attemptIndex]
                    val outcome =
                        runSubBatchLocked(
                            subBatch = subBatch,
                            options = options,
                            highPriority = highPriority,
                            batchSize = formattedInputs.size,
                            subBatchCount = subBatches.size,
                            inputCharLengths = inputCharLengths,
                        )
                    if (pinnedBackend != InferenceBackend.UNKNOWN && outcome.backend != pinnedBackend) {
                        // A backend fallback occurred mid-batch; re-run earlier items so every vector
                        // in the returned batch comes from the same backend.
                        collectedVectors.clear()
                        pinnedBackend = outcome.backend
                        attemptIndex = 0
                        continue
                    }
                    pinnedBackend = outcome.backend
                    collectedVectors += outcome.vectors
                    finalStatus = outcome.status
                    attemptIndex++
                }
                EmbeddingEngineProcessHolder.noteActivity()
                val elapsedMillis = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
                val msPerItem = elapsedMillis / formattedInputs.size.coerceAtLeast(1)
                val status =
                    requireNotNull(finalStatus) { "EmbeddingGemma 2 inference returned no status." }
                        .copy(lastExecutionMillis = elapsedMillis)
                logInfo(
                    "embedding.inference.succeeded",
                    "outputCount=${collectedVectors.size}; dimensions=${collectedVectors.firstOrNull()?.size ?: 0}; " +
                        "elapsedMs=$elapsedMillis; msPerItem=$msPerItem; backend=${pinnedBackend.name}; " +
                        "runtimeFallbackApplied=${status.fallbackReason != null}; " +
                        "inputCount=${formattedInputs.size}; batchSize=${formattedInputs.size}; partsPerItem=1; " +
                        "subBatches=${subBatches.size}; maxChars=$maxChars; totalChars=$totalChars; " +
                        "inputCharLengths=$inputCharLengths; tokenLengths=unavailable; " +
                        "backendEvidence=${status.backendEvidence}; hardwareExecutionVerified=false",
                )
                EmbeddingBatch(vectors = collectedVectors, status = status)
            } finally {
                if (activeInferences.decrementAndGet() == 0 && closePending) {
                    closeInternal()
                }
            }
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "TooGenericExceptionCaught")
    override suspend fun inferMultimodal(
        items: List<MultimodalEmbeddingItem>,
        highPriority: Boolean,
    ): EmbeddingBatch =
        withContext(Dispatchers.IO) {
            require(items.isNotEmpty()) { "Multimodal embedding batch must not be empty." }
            val needsVision = items.any(MultimodalEmbeddingItem::containsImage)
            val needsAudio = items.any(MultimodalEmbeddingItem::containsAudio)
            if (needsVision && !requestedModalities.enableVision) {
                throw UnsupportedOperationException("Vision encoder is not enabled on this embedding engine.")
            }
            if (needsAudio && !requestedModalities.enableAudio) {
                throw UnsupportedOperationException("Audio encoder is not enabled on this embedding engine.")
            }
            activeInferences.incrementAndGet()
            EmbeddingEngineProcessHolder.noteActivity()
            try {
                if (!highPriority) yieldForHighPriority()
                val startedAt = System.nanoTime()
                val options =
                    EmbeddingOptions(
                        normalize = true,
                        outputSize = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
                    )
                val litertInputs =
                    items.map { item ->
                        item.parts.map { part ->
                            when (part) {
                                is EmbeddingInputPart.Text -> InputData.Text(part.text)
                                is EmbeddingInputPart.Image -> InputData.Image(part.bytes)
                                is EmbeddingInputPart.Audio -> InputData.Audio(part.wavBytes)
                            }
                        }
                    }
                val outcome =
                    runMultimodalLocked(
                        litertInputs = litertInputs,
                        needsVision = needsVision,
                        needsAudio = needsAudio,
                        options = options,
                        highPriority = highPriority,
                    )
                EmbeddingEngineProcessHolder.noteActivity()
                val elapsedMillis = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
                val status = outcome.status.copy(lastExecutionMillis = elapsedMillis)
                val imageParts = items.sumOf { item -> item.parts.count { it is EmbeddingInputPart.Image } }
                val audioParts = items.sumOf { item -> item.parts.count { it is EmbeddingInputPart.Audio } }
                val textParts = items.sumOf { item -> item.parts.count { it is EmbeddingInputPart.Text } }
                logInfo(
                    "embedding.multimodal.succeeded",
                    "items=${items.size}; images=$imageParts; audios=$audioParts; texts=$textParts; " +
                        "elapsedMs=$elapsedMillis; backend=${outcome.backend.name}; " +
                        "vision=${outcome.visionBackend?.name ?: "none"}; " +
                        "audio=${outcome.audioBackend?.name ?: "none"}",
                )
                EmbeddingBatch(vectors = outcome.vectors, status = status)
            } finally {
                if (activeInferences.decrementAndGet() == 0 && closePending) {
                    closeInternal()
                }
            }
        }

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LongParameterList",
        "LoopWithTooManyJumpStatements",
        "NestedBlockDepth",
        "ReturnCount",
        "ThrowsCount",
        "TooGenericExceptionCaught",
    )
    private fun runMultimodalLocked(
        litertInputs: List<List<InputData>>,
        needsVision: Boolean,
        needsAudio: Boolean,
        options: EmbeddingOptions,
        highPriority: Boolean,
    ): SubBatchOutcome {
        if (highPriority) priorityWaiters.incrementAndGet()
        try {
            return lock.withLock {
                check(engine != null) { "LiteRT-LM embedding engine is not initialized." }
                val startIndex = backendOrder.indexOf(selectedBackend).coerceAtLeast(0)
                val failures = mutableListOf<String>()
                fallbackReason?.let(failures::add)
                var unsupportedOnly = true
                for (index in startIndex until backendOrder.size) {
                    val backend = backendOrder[index]
                    var candidate = engine.takeIf { selectedBackend == backend }
                    if (candidate == null) {
                        clearActiveEngineLocked()
                        candidate = initializeEngineForBackendLocked(backend, failures, isFallback = true)
                        if (candidate == null) {
                            unsupportedOnly = false
                            continue
                        }
                    }
                    val missingModality =
                        when {
                            needsVision && !activeCapabilities.visionReady ->
                                "${backend.name}: Vision encoder is not active on this embedding engine."
                            needsAudio && !activeCapabilities.audioReady ->
                                "${backend.name}: Audio encoder is not active on this embedding engine."
                            else -> null
                        }
                    if (missingModality != null) {
                        failures += missingModality
                        logWarn("embedding.multimodal.modality_unavailable", missingModality)
                        if (index < backendOrder.lastIndex) {
                            clearActiveEngineLocked()
                        }
                        continue
                    }
                    try {
                        val responses = candidate.computeEmbeddingBatch(litertInputs, options)
                        selectedBackend = backend
                        engine = candidate
                        hasSuccessfulInference = true
                        fallbackReason =
                            failures.takeIf { it.isNotEmpty() }?.joinToString("; ")
                                ?.take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                        lastError = null
                        val reported =
                            EmbeddingRuntimeStatusPolicy.report(
                                selected = selectedBackend,
                                runtimeEvidenceVerified = npuEvidenceVerified,
                                activeInProcess = true,
                            )
                        val status =
                            InferenceRuntimeStatus(
                                phase = if (fallbackReason == null) InferencePhase.READY else InferencePhase.FALLBACK,
                                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                                backend = reported.backend,
                                runtimeId = runtimeId,
                                backendEvidence = reported.evidence,
                                acceleratorName = selectedBackend.name,
                                fallbackReason = fallbackReason,
                                lastExecutionMillis = null,
                            )
                        return@withLock SubBatchOutcome(
                            backend = backend,
                            vectors = responses.map { response -> response.embedding.asList() },
                            status = status,
                            visionBackend = activeVisionBackend,
                            audioBackend = activeAudioBackend,
                        )
                    } catch (cancelled: CancellationException) {
                        logWarn("embedding.multimodal.cancelled", "backend=${backend.name}")
                        throw cancelled
                    } catch (error: Exception) {
                        unsupportedOnly = false
                        val reason = failureDetail(backend, error, fallbackMessage = "multimodal inference failed")
                        failures += reason
                        logError("embedding.multimodal.failed", reason)
                        clearActiveEngineLocked()
                    } catch (error: LinkageError) {
                        unsupportedOnly = false
                        val reason = "${backend.name}: native runtime unavailable (${error::class.java.simpleName})"
                        failures += reason
                        logError("embedding.multimodal.failed", reason)
                        clearActiveEngineLocked()
                    }
                }
                val message =
                    "EmbeddingGemma 2 multimodal inference failed on all configured backends: ${failures.joinToString("; ")}"
                        .take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                if (unsupportedOnly) {
                    throw UnsupportedOperationException(message)
                }
                lastError = message
                logError("embedding.multimodal.all_backends_failed", message)
                throw IllegalStateException(message)
            }
        } finally {
            if (highPriority) priorityWaiters.decrementAndGet()
        }
    }

    private fun clearActiveEngineLocked() {
        runCatching { engine?.close() }
            .onFailure { logWarn("embedding.engine.close.failed", it::class.java.simpleName) }
        engine = null
        selectedBackend = InferenceBackend.UNKNOWN
        activeCapabilities = EmbeddingModalityCapabilities()
        activeVisionBackend = null
        activeAudioBackend = null
    }

    private data class SubBatchOutcome(
        val backend: InferenceBackend,
        val vectors: List<List<Float>>,
        val status: InferenceRuntimeStatus,
        val visionBackend: InferenceBackend? = null,
        val audioBackend: InferenceBackend? = null,
    )

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LongParameterList",
        "NestedBlockDepth",
        "ReturnCount",
        "ThrowsCount",
        "TooGenericExceptionCaught",
    )
    private fun runSubBatchLocked(
        subBatch: List<String>,
        options: EmbeddingOptions,
        highPriority: Boolean,
        batchSize: Int,
        subBatchCount: Int,
        inputCharLengths: String,
    ): SubBatchOutcome {
        if (highPriority) priorityWaiters.incrementAndGet()
        try {
            return lock.withLock {
                check(engine != null) { "LiteRT-LM embedding engine is not initialized." }
                val startIndex = backendOrder.indexOf(selectedBackend).coerceAtLeast(0)
                val failures = mutableListOf<String>()
                fallbackReason?.let(failures::add)
                for (index in startIndex until backendOrder.size) {
                    val backend = backendOrder[index]
                    var candidate = engine.takeIf { selectedBackend == backend }
                    if (candidate == null) {
                        runCatching { engine?.close() }
                            .onFailure { logWarn("embedding.engine.close.failed", it::class.java.simpleName) }
                        engine = null
                        selectedBackend = InferenceBackend.UNKNOWN
                        activeCapabilities = EmbeddingModalityCapabilities()
                        activeVisionBackend = null
                        activeAudioBackend = null
                        candidate = initializeEngineForBackendLocked(backend, failures, isFallback = true)
                        if (candidate == null) continue
                        logInfo(
                            "embedding.backend.fallback.initialized",
                            "backend=${backend.name}; vision=${activeVisionBackend?.name ?: "none"}; " +
                                "audio=${activeAudioBackend?.name ?: "none"}",
                        )
                    }
                    val active = candidate ?: continue
                    if (allowDiagnosticNpuProbe || allowDiagnosticAlternateBackendProbe) {
                        logInfo(
                            "embedding.inference.started",
                            "inputCount=${subBatch.size}; batchSize=$batchSize; subBatches=$subBatchCount; " +
                                "partsPerItem=1; backend=${backend.name}; inputCharLengths=$inputCharLengths; " +
                                "tokenLengths=unavailable; normalize=true; " +
                                "outputSize=${EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS}",
                        )
                    }
                    if (backend == InferenceBackend.NPU && (!npuResourceSnapshotLogged || allowDiagnosticNpuProbe)) {
                        val resourceEvidence = runtimeMemoryEvidence().removePrefix("; ")
                        logInfo("embedding.npu.resource_snapshot.before", "backend=NPU; $resourceEvidence")
                        npuResourceSnapshotLogged = true
                    }
                    try {
                        val responses =
                            active.computeEmbeddingBatch(
                                subBatch.map { listOf(InputData.Text(it)) },
                                options,
                            )
                        selectedBackend = backend
                        engine = active
                        hasSuccessfulInference = true
                        fallbackReason =
                            failures.takeIf { it.isNotEmpty() }?.joinToString("; ")
                                ?.take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                        lastError = null
                        val reported =
                            EmbeddingRuntimeStatusPolicy.report(
                                selected = selectedBackend,
                                runtimeEvidenceVerified = npuEvidenceVerified,
                                activeInProcess = true,
                            )
                        val status =
                            InferenceRuntimeStatus(
                                phase = if (fallbackReason == null) InferencePhase.READY else InferencePhase.FALLBACK,
                                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                                backend = reported.backend,
                                runtimeId = runtimeId,
                                backendEvidence = reported.evidence,
                                acceleratorName = selectedBackend.name,
                                fallbackReason = fallbackReason,
                                lastExecutionMillis = null,
                            )
                        return@withLock SubBatchOutcome(
                            backend = backend,
                            vectors = responses.map { response -> response.embedding.asList() },
                            status = status,
                        )
                    } catch (cancelled: CancellationException) {
                        logWarn("embedding.inference.cancelled", "backend=${backend.name}")
                        throw cancelled
                    } catch (error: Exception) {
                        val reason = failureDetail(backend, error, fallbackMessage = "inference failed")
                        failures += reason
                        logError("embedding.inference.failed", reason)
                        runCatching { active.close() }
                        engine = null
                        selectedBackend = InferenceBackend.UNKNOWN
                        activeCapabilities = EmbeddingModalityCapabilities()
                        activeVisionBackend = null
                        activeAudioBackend = null
                    } catch (error: LinkageError) {
                        val reason = "${backend.name}: native runtime unavailable (${error::class.java.simpleName})"
                        failures += reason
                        logError("embedding.inference.failed", reason)
                        runCatching { active.close() }
                        engine = null
                        selectedBackend = InferenceBackend.UNKNOWN
                        activeCapabilities = EmbeddingModalityCapabilities()
                        activeVisionBackend = null
                        activeAudioBackend = null
                    }
                }
                lastError =
                    "EmbeddingGemma 2 inference failed on all configured backends: ${failures.joinToString("; ")}"
                        .take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
                logError("embedding.inference.all_backends_failed", lastError.orEmpty())
                throw IllegalStateException(lastError)
            }
        } finally {
            if (highPriority) priorityWaiters.decrementAndGet()
        }
    }

    private suspend fun yieldForHighPriority() {
        var attempts = 0
        while (priorityWaiters.get() > 0 && attempts < MAX_PRIORITY_YIELD_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            delay(PRIORITY_YIELD_MILLIS)
            attempts++
        }
    }

    /**
     * One-shot, diagnostic-only input-length matrix for Qualcomm model failures.
     *
     * Each case gets a fresh NPU engine so a failed native invocation cannot poison the next
     * sample. Uses non-repeating realistic Chinese/mixed text so BPE compression does not collapse
     * 512/1024-char inputs back into the 128-token signature.
     */
    @Suppress("LongMethod", "LoopWithTooManyJumpStatements", "NestedBlockDepth")
    suspend fun runNpuInputLengthProbe(): List<String> {
        check(allowDiagnosticNpuProbe && npuModelCompatible) {
            "Input-length matrix is restricted to the one-shot Qualcomm NPU diagnostic probe."
        }
        val lengths = listOf(1, 32, 74, 128, 256, 512, 1024)
        val outcomes = mutableListOf<String>()
        val mappedLibrariesObserved = NpuEvidenceStore.captureMappedLibraries().mapValues { false }.toMutableMap()
        logWarn(
            "embedding.npu.input_length_matrix.started",
            "caseLengths=${lengths.joinToString(",")}; modelProfile=QUALCOMM_SM8650; " +
                "corpus=realistic_zh; padding=not_applied; evidenceStatus=pending",
        )
        DiagnosticLogStore.beginNpuMatrix()
        try {
            for (length in lengths) {
                val input = EmbeddingGemma2TextPolicy.formatSearchQuery(buildRealisticProbeText(length))
                try {
                    initialize()
                    val coldResult = infer(listOf(input), highPriority = true)
                    val warmMs =
                        runCatching {
                            infer(listOf(input), highPriority = true).status.lastExecutionMillis ?: -1L
                        }.getOrDefault(-1L)
                    // Capture runtime mappings before close() tears down this fresh engine.
                    NpuEvidenceStore.captureMappedLibraries().forEach { (name, mapped) ->
                        if (mapped) mappedLibrariesObserved[name] = true
                    }
                    val dimensions = coldResult.vectors.firstOrNull()?.size ?: 0
                    val outcome =
                        "chars=$length; result=success; dimensions=$dimensions;" +
                            " elapsedMs=${coldResult.status.lastExecutionMillis ?: -1};" +
                            " warmElapsedMs=$warmMs; formattedChars=${input.length}; corpus=realistic_zh"
                    outcomes += outcome
                    logInfo("embedding.npu.input_length_matrix.case", outcome)
                } catch (cancelled: CancellationException) {
                    logWarn("embedding.npu.input_length_matrix.cancelled", "chars=$length")
                    throw cancelled
                } catch (error: Exception) {
                    val detail = "${error::class.java.simpleName}: ${(error.message ?: "inference failed").take(180)}"
                    val outcome = "chars=$length; result=failed; error=$detail"
                    outcomes += outcome
                    logWarn("embedding.npu.input_length_matrix.case", outcome)
                } finally {
                    close()
                }
            }
        } finally {
            DiagnosticLogStore.endNpuMatrix()
        }
        // Evidence creation hashes the APK and model bundle; never perform it on the UI thread.
        val evidence =
            withContext(Dispatchers.IO) {
                NpuEvidenceStore.write(appContext, modelFile, outcomes, mappedLibrariesObserved)
            }
        lastNpuEvidenceResult = evidence
        logWarn(
            "embedding.npu.input_length_matrix.completed",
            "cases=${outcomes.size}; successes=${evidence.successes}; failures=${outcomes.size - evidence.successes};" +
                " status=${evidence.status}; evidence=${evidence.file.name}; apkSha256MatchesCurrent=${evidence.apkSha256MatchesCurrent}",
        )
        return outcomes
    }

    /**
     * Experimental GPU/CPU baseline using the same Qualcomm model bundle.
     * This is deliberately opt-in and never changes the production backend policy.
     * Each input size gets one warm-up and five timed repeats; p50/p90 use the five measured calls.
     */
    @Suppress("LongMethod", "LoopWithTooManyJumpStatements")
    suspend fun runBackendInputLengthBenchmark(backend: InferenceBackend): List<String> {
        check(allowDiagnosticAlternateBackendProbe && npuModelCompatible) {
            "Alternate-backend benchmark is restricted to the explicit Qualcomm diagnostic experiment."
        }
        require(backend == InferenceBackend.GPU || backend == InferenceBackend.CPU) {
            "Choose GPU or CPU for the alternate-backend benchmark."
        }
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (backendAvailability == null) {
                    refreshBackendPreflight(npuRuntimeValidated = false)
                }
                check(backendOrder == listOf(backend)) {
                    "Create a benchmark engine with preferredBackends=listOf(backend) to prevent fallback."
                }
            }
        }
        val lengths = listOf(1, 32, 74, 128, 256, 512, 1024)
        val outcomes = mutableListOf<String>()
        logWarn(
            "embedding.benchmark.started",
            "backend=${backend.name}; modelProfile=QUALCOMM_SM8650; corpus=realistic_zh; warmup=1; repeats=5",
        )
        for (length in lengths) {
            val input = EmbeddingGemma2TextPolicy.formatSearchQuery(buildRealisticProbeText(length))
            try {
                initialize()
                infer(listOf(input), highPriority = true) // one untimed warm-up
                val samples = mutableListOf<Long>()
                repeat(5) {
                    val result = infer(listOf(input), highPriority = true)
                    samples += result.status.lastExecutionMillis ?: -1L
                }
                val sorted = samples.sorted()
                val p50 = sorted[((kotlin.math.ceil(sorted.size * 0.50).toInt() - 1).coerceAtLeast(0))]
                val p90 = sorted[((kotlin.math.ceil(sorted.size * 0.90).toInt() - 1).coerceAtLeast(0))]
                val outcome =
                    "backend=${backend.name}; payloadChars=$length; " +
                        "formattedChars=${input.length}; warmup=1; repeats=5; " +
                        "p50Ms=$p50; p90Ms=$p90; result=success; " +
                        "dimensions=${EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS}"
                outcomes += outcome
                logInfo("embedding.benchmark.case", outcome)
            } catch (cancelled: CancellationException) {
                logWarn("embedding.benchmark.cancelled", "backend=${backend.name}; payloadChars=$length")
                throw cancelled
            } catch (error: Exception) {
                val reason = "${error::class.java.simpleName}: ${(error.message ?: "benchmark failed").take(180)}"
                val outcome =
                    "backend=${backend.name}; payloadChars=$length; warmup=1; repeats=5; " +
                        "result=failed; error=$reason"
                outcomes += outcome
                logWarn("embedding.benchmark.case", outcome)
            } finally {
                close()
            }
        }
        val successes = outcomes.count { "; result=success;" in it }
        logInfo(
            "embedding.benchmark.completed",
            "backend=${backend.name}; cases=${outcomes.size}; successes=$successes; failures=${outcomes.size - successes}",
        )
        return outcomes
    }

    fun currentStatus(): InferenceRuntimeStatus =
        lock.withLock {
            if (engine == null) {
                return@withLock if (lastError == null) {
                    InferenceRuntimeStatus.idle()
                } else {
                    InferenceRuntimeStatus(
                        phase = InferencePhase.FAILED,
                        modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                        backend = InferenceBackend.UNKNOWN,
                        runtimeId = runtimeId,
                        lastError = lastError,
                    )
                }
            }
            val phase =
                when {
                    lastError != null -> InferencePhase.FAILED
                    !hasSuccessfulInference -> InferencePhase.INITIALIZED
                    fallbackReason == null -> InferencePhase.READY
                    else -> InferencePhase.FALLBACK
                }
            // Initialization alone is not execution evidence for Qualcomm NPU, so the backend label
            // stays UNKNOWN until this process actually ran an inference. The persisted manifest
            // verdict is still reported, otherwise a restart would show a verified runtime as unverified.
            val reported =
                EmbeddingRuntimeStatusPolicy.report(
                    selected = selectedBackend,
                    runtimeEvidenceVerified = npuEvidenceVerified,
                    activeInProcess = phase == InferencePhase.READY || phase == InferencePhase.FALLBACK,
                )
            InferenceRuntimeStatus(
                phase = phase,
                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                backend = reported.backend,
                runtimeId = runtimeId,
                backendEvidence = reported.evidence,
                acceleratorName = selectedBackend.name,
                fallbackReason = fallbackReason,
                lastError = lastError,
            )
        }

    override fun close() {
        closePending = true
        if (activeInferences.get() > 0) {
            logInfo("embedding.engine.close.deferred", "activeInferences=${activeInferences.get()}")
            return
        }
        closeInternal()
    }

    private fun closeInternal() {
        lock.withLock {
            if (activeInferences.get() > 0) return
            val hadEngine = engine != null || selectedBackend != InferenceBackend.UNKNOWN
            runCatching { engine?.close() }.onFailure { logWarn("embedding.engine.close.failed", it::class.java.simpleName) }
            engine = null
            selectedBackend = InferenceBackend.UNKNOWN
            fallbackReason = null
            hasSuccessfulInference = false
            npuResourceSnapshotLogged = false
            activeCapabilities = EmbeddingModalityCapabilities()
            activeVisionBackend = null
            activeAudioBackend = null
            closePending = false
            if (hadEngine) {
                logInfo("embedding.engine.closed")
            }
        }
    }

    /** Keep enough native/JNI context to diagnose model/runtime failures without logging input text. */
    private fun failureDetail(
        backend: InferenceBackend,
        error: Throwable,
        fallbackMessage: String = "runtime failure",
    ): String {
        val message = error.message?.takeIf(String::isNotBlank) ?: fallbackMessage
        val causes =
            generateSequence(error.cause) { it.cause }
                .take(3)
                .joinToString(" <- ") { "${it::class.java.simpleName}: ${it.message ?: "no message"}" }
                .takeIf(String::isNotBlank)
                ?.let { "; causes=$it" }
                .orEmpty()
        val frame =
            error.stackTrace.firstOrNull()?.let {
                "; at ${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})"
            }.orEmpty()
        // Keep resource telemetry in its own bounded event. Appending it after a long
        // JNI message and then truncating the combined string silently discarded the very
        // memory evidence needed to diagnose native tensor-allocation failures.
        val memory = runtimeMemoryEvidence()
        if (memory.isNotBlank()) {
            logWarn(
                "embedding.runtime.resource_snapshot",
                "backend=${backend.name}; ${memory.removePrefix("; ")}",
            )
        }
        // The runtime status is intentionally short, but native errors often put the
        // actionable Qualcomm/QNN cause at the END of a long nested LiteRT-LM message.
        // Preserve a separately bounded tail in the exportable diagnostic log so the
        // status-size limit does not erase the root cause (for example, tensor allocation).
        val diagnosticTail = message.takeLast(300)
        val diagnosticCauses = causes.takeLast(100)
        val diagnosticFrame = frame.takeLast(70)
        logError(
            "embedding.runtime.failure_detail",
            "backend=${backend.name}; exception=${error::class.java.simpleName}; " +
                "messageTail=$diagnosticTail$diagnosticCauses$diagnosticFrame",
        )

        val compactMessage = message.take(260)
        val compactCauses = causes.take(150)
        val compactFrame = frame.take(90)
        val prefix = "${backend.name}: ${error::class.java.simpleName}: "
        val suffix = "$compactCauses$compactFrame"
        val messageBudget = (InferenceRuntimeStatus.MAX_DETAIL_LENGTH - prefix.length - suffix.length).coerceAtLeast(40)
        return (prefix + compactMessage.take(messageBudget) + suffix)
            .take(InferenceRuntimeStatus.MAX_DETAIL_LENGTH)
    }

    /**
     * Snapshot resource indicators when native tensor allocation or inference fails.
     * These are diagnostic clues only; they do not prove that low memory caused the failure.
     */
    private fun runtimeMemoryEvidence(): String =
        runCatching {
            val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memoryInfo)
            val runtime = Runtime.getRuntime()
            val mib = 1024L * 1024L
            val deviceAvailable = memoryInfo.availMem / mib
            val heapUsed = (runtime.totalMemory() - runtime.freeMemory()) / mib
            val heapMax = runtime.maxMemory() / mib
            val modelBytes = modelFile.length().coerceAtLeast(0L)
            val cacheFreeBytes = cacheDirectory.usableSpace.coerceAtLeast(0L)
            "; resources{deviceAvailMiB=$deviceAvailable,lowMemory=${memoryInfo.lowMemory}," +
                "appHeapUsedMiB=$heapUsed,appHeapMaxMiB=$heapMax,modelBytes=$modelBytes,cacheFreeBytes=$cacheFreeBytes}"
        }.getOrDefault("")

    private fun logInfo(
        event: String,
        detail: String = "",
    ) {
        runCatching { diagnostics.info(event, detail) }
    }

    private fun logWarn(
        event: String,
        detail: String = "",
    ) {
        runCatching { diagnostics.warn(event, detail) }
    }

    private fun logError(
        event: String,
        detail: String = "",
    ) {
        runCatching { diagnostics.error(event, detail) }
    }

    private fun Context.hasVerifiedNpuRuntimeManifest(): Boolean = NpuEvidenceStore.hasValidEvidence(this, modelFile)

    private fun InferenceBackend.toLiteRtBackend(): Backend =
        when (this) {
            InferenceBackend.NPU -> Backend.NPU(nativeLibraryDir = appContext.applicationInfo.nativeLibraryDir)
            InferenceBackend.GPU -> Backend.GPU()
            InferenceBackend.CPU -> Backend.CPU()
            InferenceBackend.UNKNOWN -> error("UNKNOWN is not a runnable LiteRT-LM backend.")
        }

    companion object {
        const val RUNTIME_ID = "litert-lm-embeddinggemma2-android"
        private const val CACHE_SUBDIR_NAME = "litertlm-embeddinggemma2"
        private const val CACHE_KEY_BYTES = 12
        private const val MAX_CACHE_DIRS = 3

        /**
         * Bounds continuous native lock hold time while LiteRT-LM 0.18.0 runs batch items
         * sequentially on batch=1 signatures. Short inputs stay grouped in one JNI call while
         * 700-char passages yield the lock every ~220ms for foreground queries and cancellation.
         */
        private const val SUB_BATCH_CHAR_BUDGET = 1_000
        private const val PRIORITY_YIELD_MILLIS = 10L
        private const val MAX_PRIORITY_YIELD_ATTEMPTS = 50
        private const val INTERACTIVE_QUERY_PREFIX = "task: search result | query: "
        private const val INTERACTIVE_QA_PREFIX = "task: question answering | query: "
        private const val INTERACTIVE_CLASSIFICATION_PREFIX = "task: classification | query: "
        private const val INTERACTIVE_FACT_CHECKING_PREFIX = "task: fact checking | query: "

        private const val REALISTIC_PROBE_CORPUS =
            (
                "清晨薄雾还未散尽，酒馆橡木门后传来铜铃轻响。艾琳擦拭着玻璃杯沿，记起昨晚穿灰斗篷的旅人提起北境矿道坍塌、商队改道峡谷渡口的旧事。" +
                    "她把写满草药配比与欠账日期的羊皮账本折好，放进柜台最底层的铁匣里，又顺手添了两块松木进壁炉。窗外石板路湿滑，铁匠铺风箱发出沉闷节拍，" +
                    "码头的搬运工正争论潮汐涨落与盐税新规。中午过后，吟游诗人抱着断弦鲁特琴坐到角落，低声讲述旧都钟楼失火、星象师留下的黄铜罗盘，以及地下蓄水池" +
                    "暗门背后的铭文线索。傍晚暴雨骤降，雨水顺着屋檐铜槽敲打石阶，门廊油灯在风里明灭不定。守夜人推门抖落斗篷水珠，点了一碗热麦粥配熏肉，顺便提醒" +
                    "众人城西桥墩出现裂缝，夜行马车务必绕道南门石桥。入夜后壁炉火光渐弱，艾琳核对完今日收支、客人偏好与禁忌事项：领航员对海盐过敏，学徒忌讳提及" +
                    "家族旧姓，药师习惯在每周三携带干薄荷与蜂蜜前来换取蓝墨水。阁楼木梯吱呀作响，风穿过百叶窗缝隙，卷起几页尚未装订的旅途见闻笔记。" +
                    "次日黎明，雾气沿着河岸缓缓退去，集市摊贩陆续支起帆布棚。面包坊飘出黑麦香气，信使骑着枣红驿马穿过拱门，腰间皮袋装着发往港务厅的蜡封公文。" +
                    "艾琳清点酒窖橡木桶的年份标记，确认三桶陈酿浆果酒与两箱干燥香料尚存，又在木牌背面记下新到访客的口音特征与随身徽记。午后阳光透过彩绘玻璃，" +
                    "在吧台投下细碎光斑，老船长摊开泛黄海图，用炭笔标出暗礁坐标、季风换向月份及补给岛淡水井位置。黄昏钟声敲过六下，学徒提着修好的提灯归来，" +
                    "汇报北街仓库并无异常，只是旧钟表匠的店铺提前落了门闩。晚风渐凉，炉火重新燃旺，酒馆里交织着低语、骰子碰撞声与茶壶沸腾的轻鸣，" +
                    "每一段对话、约定、物件来历与地点变更都被细致记录，等待下一次重逢时准确唤起。"
            )

        internal fun buildRealisticProbeText(length: Int): String {
            require(length > 0) { "Probe text length must be positive." }
            if (length <= REALISTIC_PROBE_CORPUS.length) {
                return REALISTIC_PROBE_CORPUS.substring(0, length)
            }
            val builder = StringBuilder(length)
            var chunkIndex = 0
            while (builder.length < length) {
                val remaining = length - builder.length
                val marker = if (chunkIndex == 0) "" else "[段$chunkIndex]"
                val segment = marker + REALISTIC_PROBE_CORPUS
                builder.append(segment, 0, minOf(remaining, segment.length))
                chunkIndex++
            }
            return builder.toString()
        }

        internal fun isInteractiveQueryBatch(formattedInputs: List<String>): Boolean =
            formattedInputs.size == 1 &&
                (
                    formattedInputs[0].startsWith(INTERACTIVE_QUERY_PREFIX) ||
                        formattedInputs[0].startsWith(INTERACTIVE_QA_PREFIX) ||
                        formattedInputs[0].startsWith(INTERACTIVE_CLASSIFICATION_PREFIX) ||
                        formattedInputs[0].startsWith(INTERACTIVE_FACT_CHECKING_PREFIX)
                )

        internal fun planSubBatches(formattedInputs: List<String>): List<List<String>> {
            if (formattedInputs.size <= 1) return listOf(formattedInputs)
            val result = mutableListOf<List<String>>()
            var current = mutableListOf<String>()
            var currentChars = 0
            for (input in formattedInputs) {
                val inputChars = input.length
                if (current.isNotEmpty() && currentChars + inputChars > SUB_BATCH_CHAR_BUDGET) {
                    result += current
                    current = mutableListOf()
                    currentChars = 0
                }
                current += input
                currentChars += inputChars
            }
            if (current.isNotEmpty()) result += current
            return result
        }

        internal fun modelCacheDirectoryName(modelFile: File): String {
            val identity = "${modelFile.canonicalPath}|${modelFile.length()}|${modelFile.lastModified()}"
            return java.security.MessageDigest.getInstance("SHA-256")
                .digest(identity.toByteArray(Charsets.UTF_8))
                .take(CACHE_KEY_BYTES)
                .joinToString("") { "%02x".format(it) }
        }

        private fun pruneStaleCacheDirectories(
            root: File,
            keep: File,
            maxEntries: Int,
        ) {
            runCatching {
                val keepCanonical = keep.canonicalPath
                val dirs =
                    root.listFiles { candidate -> candidate.isDirectory }
                        .orEmpty()
                        .sortedByDescending(File::lastModified)
                var kept = 0
                for (dir in dirs) {
                    val isCurrent = runCatching { dir.canonicalPath == keepCanonical }.getOrDefault(false)
                    if (isCurrent || kept < maxEntries) {
                        kept++
                    } else {
                        dir.deleteRecursively()
                    }
                }
            }
        }
    }
}
