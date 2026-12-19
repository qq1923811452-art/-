@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.embedding

import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import kotlin.math.abs

/**
 * Narrow engine boundary for a real local EmbeddingGemma 2 implementation.
 * Implementations must return native 768-dimensional outputs and an explicit backend evidence level.
 * A configured backend label alone must not be presented as proof of device-level execution.
 */
interface EmbeddingGemma2InferenceEngine {
    val runtimeId: String

    /** Stable model-profile identity; native adapters should include the installed model file identity. */
    val cacheProfileId: String get() = EmbeddingGemma2TextPolicy.MODEL_ID

    suspend fun infer(formattedInputs: List<String>): EmbeddingBatch
}

/**
 * Applies model-specific query/document formatting and output normalization around an actual engine.
 * This adapter itself does not load a model, download assets, or claim a backend is available.
 */
@Suppress("TooManyFunctions")
class EmbeddingGemma2RuntimeAdapter(
    private val engine: EmbeddingGemma2InferenceEngine,
    private val outputDimensions: Int = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
    configuredBatchSize: Int = 16,
    private val onDiagnostic: (String, String) -> Unit = { event, detail -> EmbeddingVectorCache.log(event, detail) },
) : LocalEmbeddingRuntime {
    private data class PendingEntry(
        val nativeKey: String,
        val indexes: MutableList<Int> = mutableListOf(),
    )

    companion object {
        const val MAX_CONFIGURED_BATCH_SIZE = 256
        const val MAX_FORMATTED_INPUT_BYTES = EmbeddingGemma2TextPolicy.MAX_SAFE_FORMATTED_INPUT_BYTES
        const val BATCH_SIZE = 8
        private const val UNIT_NORM_SQUARED_TOLERANCE = 1e-5
        private const val UTF8_ONE_BYTE_MAX = 0x7F
        private const val UTF8_TWO_BYTE_MAX = 0x7FF
        private const val UTF8_THREE_BYTE_MAX = 0xFFFF
        private const val SURROGATE_MIN = 0xD800
        private const val SURROGATE_MAX = 0xDFFF

        @Suppress("ComplexCondition")
        private fun isStructurallyUsableCache(
            entry: EmbeddingVectorCache.Entry?,
            dimensions: Int,
        ): Boolean =
            entry != null &&
                entry.vector.size == dimensions &&
                entry.status.modelId == EmbeddingGemma2TextPolicy.MODEL_ID &&
                entry.policyVersion == EmbeddingGemma2TextPolicy.POLICY_VERSION &&
                !entry.status.runtimeId.isNullOrBlank() &&
                entry.status.backend != InferenceBackend.UNKNOWN &&
                entry.status.backendEvidence != BackendEvidence.NOT_AVAILABLE &&
                (
                    entry.status.phase == InferencePhase.READY ||
                        entry.status.phase == InferencePhase.RUNNING ||
                        entry.status.phase == InferencePhase.FALLBACK
                )

        private fun nativeCacheKeyFromDigest(
            textDigest: String,
            modelProfileId: String,
        ): String =
            EmbeddingVectorCache.keyFromDigest(
                textSha256 = textDigest,
                modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                dimensions = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
                policyVersion = EmbeddingGemma2TextPolicy.POLICY_VERSION,
                modelProfileId = modelProfileId,
            )

        private fun cachedNativeEntryByDigest(
            textDigest: String,
            modelProfileId: String,
        ): EmbeddingVectorCache.Entry? {
            val nativeKey = nativeCacheKeyFromDigest(textDigest, modelProfileId)
            val native = EmbeddingVectorCache.get(nativeKey)
            return when {
                native == null -> null
                !isStructurallyUsableCache(native, EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) -> {
                    EmbeddingVectorCache.remove(nativeKey)
                    null
                }
                else -> native
            }
        }

        private fun formatQueryForCache(
            query: String,
            task: EmbeddingTaskType = EmbeddingTaskType.RETRIEVAL_QUERY,
        ): String {
            val bounded = EmbeddingGemma2TextPolicy.truncateInput(query.trim())
            return EmbeddingGemma2TextPolicy.truncateFormattedInput(
                EmbeddingGemma2TextPolicy.formatTask(bounded, task),
            )
        }

        private fun utf8ByteLength(text: String): Int {
            var bytes = 0
            var index = 0
            while (index < text.length) {
                val codePoint = Character.codePointAt(text, index)
                index += Character.charCount(codePoint)
                bytes +=
                    when {
                        codePoint in SURROGATE_MIN..SURROGATE_MAX -> 1
                        codePoint <= UTF8_ONE_BYTE_MAX -> 1
                        codePoint <= UTF8_TWO_BYTE_MAX -> 2
                        codePoint <= UTF8_THREE_BYTE_MAX -> 3
                        else -> 4
                    }
            }
            return bytes
        }

        /**
         * Avoids re-allocating a 768-float array when the native engine already returned a finite
         * unit-normalized vector (`EmbeddingOptions(normalize = true)`), while still normalizing
         * unnormalized vectors from test doubles or custom engines.
         */
        @Suppress("ReturnCount")
        private fun ensureNormalizedNative(vector: List<Float>): List<Float> {
            require(vector.size == EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                "Expected a native ${EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS}-dimensional EmbeddingGemma 2 vector."
            }
            var normSquared = 0.0
            for (index in 0 until EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                val value = vector[index]
                require(value.isFinite()) { "Embedding vector contains non-finite values." }
                val d = value.toDouble()
                normSquared += d * d
            }
            require(normSquared.isFinite() && normSquared > 0.0) {
                "Embedding vector must have a finite non-zero norm."
            }
            if (abs(normSquared - 1.0) <= UNIT_NORM_SQUARED_TOLERANCE) {
                return vector
            }
            return EmbeddingGemma2TextPolicy.truncateAndNormalize(
                vector,
                EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
            )
        }

        /**
         * Returns a cached query result without acquiring or initializing a native engine.
         *
         * For Matryoshka tiers (< 768d), truncates the cached native 768d vector on the fly
         * instead of storing a second duplicate entry, doubling effective LRU capacity.
         */
        fun cachedQuery(
            query: String,
            outputDimensions: Int = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
            modelProfileId: String = EmbeddingGemma2TextPolicy.MODEL_ID,
            onDiagnostic: (String, String) -> Unit = { event, detail -> EmbeddingVectorCache.log(event, detail) },
        ): EmbeddingBatch? =
            cachedQueryForTask(
                query = query,
                task = EmbeddingTaskType.RETRIEVAL_QUERY,
                outputDimensions = outputDimensions,
                modelProfileId = modelProfileId,
                onDiagnostic = onDiagnostic,
            )

        /**
         * Returns a cached query result for any supported query task (such as `RETRIEVAL_QUERY`
         * or `QUESTION_ANSWERING`) without acquiring or initializing a native engine.
         */
        @Suppress("ReturnCount")
        fun cachedQueryForTask(
            query: String,
            task: EmbeddingTaskType,
            outputDimensions: Int = EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS,
            modelProfileId: String = EmbeddingGemma2TextPolicy.MODEL_ID,
            onDiagnostic: (String, String) -> Unit = { event, detail -> EmbeddingVectorCache.log(event, detail) },
        ): EmbeddingBatch? {
            if (query.isBlank() || outputDimensions !in EmbeddingGemma2TextPolicy.supportedDimensions) return null
            val formatted = formatQueryForCache(query, task)
            val textDigest = EmbeddingVectorCache.textDigest(formatted)
            val key =
                EmbeddingVectorCache.keyFromDigest(
                    textSha256 = textDigest,
                    modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
                    dimensions = outputDimensions,
                    policyVersion = EmbeddingGemma2TextPolicy.POLICY_VERSION,
                    modelProfileId = modelProfileId,
                )
            val cached = EmbeddingVectorCache.get(key)
            if (isStructurallyUsableCache(cached, outputDimensions)) {
                onDiagnostic(
                    "embedding.cache.hit",
                    "modelId=${EmbeddingGemma2TextPolicy.MODEL_ID}; dimensions=$outputDimensions; " +
                        "task=${task.name}; engineInitializationSkipped=true",
                )
                return EmbeddingBatch(
                    listOf(cached!!.vector),
                    cached.status.copy(lastExecutionMillis = null, isCachedResult = true),
                )
            }
            if (cached != null) EmbeddingVectorCache.remove(key)
            if (outputDimensions < EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                val native = cachedNativeEntryByDigest(textDigest, modelProfileId)
                if (native != null) {
                    val vector = EmbeddingGemma2TextPolicy.truncateAndNormalize(native.vector, outputDimensions)
                    onDiagnostic(
                        "embedding.cache.hit",
                        "modelId=${EmbeddingGemma2TextPolicy.MODEL_ID}; dimensions=$outputDimensions; " +
                            "parentDimensions=${EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS}; " +
                            "task=${task.name}; engineInitializationSkipped=true",
                    )
                    return EmbeddingBatch(
                        listOf(vector),
                        native.status.copy(lastExecutionMillis = null, isCachedResult = true),
                    )
                }
            }
            return null
        }
    }

    init {
        require(outputDimensions in EmbeddingGemma2TextPolicy.supportedDimensions) {
            "Unsupported embedding output dimension for EmbeddingGemma 2: $outputDimensions. " +
                "Choose 128, 256, 512, or 768."
        }
        require(engine.runtimeId.isNotBlank()) { "Engine runtime ID must not be blank." }
        require(configuredBatchSize in 1..MAX_CONFIGURED_BATCH_SIZE) {
            "Configured embedding batch size must be between 1 and $MAX_CONFIGURED_BATCH_SIZE."
        }
    }

    override val model =
        EmbeddingModelSpec(
            modelId = EmbeddingGemma2TextPolicy.MODEL_ID,
            dimensions = outputDimensions,
            maxBatchSize = configuredBatchSize,
            localOnly = true,
        )
    override val runtimeId: String = engine.runtimeId

    override suspend fun embed(texts: List<String>): EmbeddingBatch = embedDocuments(texts)

    suspend fun embedQueries(queries: List<String>): EmbeddingBatch =
        inferAndValidate(queries) { text, _ -> EmbeddingGemma2TextPolicy.formatSearchQuery(text) }

    suspend fun embedDocuments(
        texts: List<String>,
        titles: List<String?>? = null,
    ): EmbeddingBatch {
        if (titles != null && titles.size != texts.size) {
            throw EmbeddingOutputException("Document title count must match input count.")
        }
        return inferAndValidate(texts) { text, index ->
            EmbeddingGemma2TextPolicy.formatDocument(text, titles?.getOrNull(index))
        }
    }

    suspend fun embedByTask(
        texts: List<String>,
        task: EmbeddingTaskType,
        titles: List<String?>? = null,
    ): EmbeddingBatch {
        if (titles != null && titles.size != texts.size) {
            throw EmbeddingOutputException("Task title count must match input count.")
        }
        return inferAndValidate(texts) { text, index ->
            EmbeddingGemma2TextPolicy.formatTask(text, task, titles?.getOrNull(index))
        }
    }

    suspend fun embedBatch(texts: List<String>): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        if (texts.any(String::isBlank)) throw EmbeddingOutputException("Input text must not be blank.")
        val chunkSize = minOf(BATCH_SIZE, model.maxBatchSize).coerceAtLeast(1)
        val result = ArrayList<FloatArray>(texts.size)
        for (chunk in texts.chunked(chunkSize)) {
            result += embedDocuments(chunk).vectors.map { it.toFloatArray() }
        }
        return result
    }

    val supportsVision: Boolean
        get() = (engine as? MultimodalEmbeddingGemma2Engine)?.capabilities()?.visionReady == true

    val supportsAudio: Boolean
        get() = (engine as? MultimodalEmbeddingGemma2Engine)?.capabilities()?.audioReady == true

    /** Embeds raw PNG/JPEG images without any text task prefix (EmbeddingGemma 2 cross-modal contract). */
    suspend fun embedImages(images: List<ByteArray>): EmbeddingBatch = embedMultimodal(images.map(MultimodalEmbeddingItem::image))

    /** Embeds 16 kHz mono 16-bit PCM WAV clips without any text task prefix. */
    suspend fun embedAudioClips(wavClips: List<ByteArray>): EmbeddingBatch = embedMultimodal(wavClips.map(MultimodalEmbeddingItem::audio))

    /**
     * Embeds single-modality media or interleaved `[Text, Image, Audio]` items with Matryoshka
     * truncation, unit normalization, and digest-isolated LRU caching.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ThrowsCount")
    suspend fun embedMultimodal(
        items: List<MultimodalEmbeddingItem>,
        textTask: EmbeddingTaskType = EmbeddingTaskType.RETRIEVAL_DOCUMENT,
        highPriority: Boolean = items.size == 1,
    ): EmbeddingBatch {
        if (items.isEmpty()) throw EmbeddingOutputException("Multimodal input batch must not be empty.")
        if (items.size > model.maxBatchSize) {
            throw EmbeddingOutputException("Input batch exceeds the configured limit.")
        }
        val multimodalEngine =
            engine as? MultimodalEmbeddingGemma2Engine
                ?: throw UnsupportedOperationException("Active embedding engine does not support multimodal inputs.")
        val caps = multimodalEngine.capabilities()
        if (items.any(MultimodalEmbeddingItem::containsImage) && !caps.visionReady) {
            throw UnsupportedOperationException("Vision encoder is unavailable for the active embedding model.")
        }
        if (items.any(MultimodalEmbeddingItem::containsAudio) && !caps.audioReady) {
            throw UnsupportedOperationException("Audio encoder is unavailable for the active embedding model.")
        }

        val preparedItems =
            items.map { item ->
                var taskPrefixApplied = false
                val formattedParts =
                    item.parts.map { part ->
                        when (part) {
                            is EmbeddingInputPart.Text -> {
                                val bounded = EmbeddingGemma2TextPolicy.truncateInput(part.text.trim())
                                val formatted =
                                    if (!taskPrefixApplied) {
                                        taskPrefixApplied = true
                                        EmbeddingGemma2TextPolicy.formatTask(bounded, textTask)
                                    } else {
                                        bounded
                                    }
                                val safe = EmbeddingGemma2TextPolicy.truncateFormattedInput(formatted)
                                EmbeddingInputPart.Text(safe)
                            }
                            is EmbeddingInputPart.Image -> part
                            is EmbeddingInputPart.Audio -> part
                        }
                    }
                MultimodalEmbeddingItem(formattedParts)
            }

        val profileId = engine.cacheProfileId
        val output = arrayOfNulls<List<Float>>(preparedItems.size)
        val pendingByKey = linkedMapOf<String, PendingEntry>()
        val cachedStatuses = mutableListOf<InferenceRuntimeStatus>()

        preparedItems.forEachIndexed { index, item ->
            val digest = multimodalDigest(item)
            val key =
                EmbeddingVectorCache.keyFromDigest(
                    textSha256 = digest,
                    modelId = model.modelId,
                    dimensions = model.dimensions,
                    policyVersion = EmbeddingGemma2TextPolicy.POLICY_VERSION,
                    modelProfileId = profileId,
                )
            val cached = EmbeddingVectorCache.get(key)
            if (isStructurallyUsableCache(cached, model.dimensions)) {
                onDiagnostic("embedding.cache.hit", "modality=multimodal; dimensions=${model.dimensions}")
                output[index] = cached!!.vector
                cachedStatuses += cached.status.copy(isCachedResult = true)
            } else {
                if (cached != null) EmbeddingVectorCache.remove(key)
                val native = nativeCacheEntryByDigest(digest, profileId)
                if (native != null) {
                    val vector = EmbeddingGemma2TextPolicy.truncateAndNormalize(native.vector, model.dimensions)
                    onDiagnostic("embedding.cache.hit", "modality=multimodal; parentDimensions=768")
                    output[index] = vector
                    cachedStatuses += native.status.copy(isCachedResult = true)
                } else {
                    val nativeKey =
                        if (outputDimensions == EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                            key
                        } else {
                            nativeCacheKeyFromDigest(digest, profileId)
                        }
                    pendingByKey.getOrPut(key) { PendingEntry(nativeKey) }.indexes.add(index)
                }
            }
        }

        var lastStatus: InferenceRuntimeStatus? = null
        val engineBatchSize = minOf(BATCH_SIZE, model.maxBatchSize).coerceAtLeast(1)
        for (batch in pendingByKey.values.toList().chunked(engineBatchSize)) {
            val raw =
                multimodalEngine.inferMultimodal(
                    items = batch.map { entry -> preparedItems[entry.indexes.first()] },
                    highPriority = highPriority,
                )
            validateRawBatch(raw, batch.size)
            val cacheableStatus = raw.status.backend != InferenceBackend.UNKNOWN
            batch.forEachIndexed { resultIndex, entry ->
                val nativeVector = ensureNormalizedNative(raw.vectors[resultIndex])
                if (cacheableStatus) {
                    EmbeddingVectorCache.put(
                        entry.nativeKey,
                        nativeVector,
                        raw.status,
                        EmbeddingGemma2TextPolicy.POLICY_VERSION,
                    )
                }
                val vector =
                    if (outputDimensions == EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                        nativeVector
                    } else {
                        EmbeddingGemma2TextPolicy.truncateAndNormalize(nativeVector, outputDimensions)
                    }
                entry.indexes.forEach { originalIndex -> output[originalIndex] = vector }
            }
            lastStatus = raw.status
        }

        val status =
            lastStatus ?: cachedStatuses.firstOrNull()?.copy(lastExecutionMillis = null, isCachedResult = true)
                ?: throw EmbeddingOutputException("Multimodal embedding cache did not provide a usable status.")
        return EmbeddingBatch(
            vectors =
                output.mapIndexed { index, vector ->
                    vector ?: throw EmbeddingOutputException("Multimodal embedding $index was not produced.")
                },
            status = status,
        )
    }

    private fun multimodalDigest(item: MultimodalEmbeddingItem): String {
        val signature =
            item.parts.joinToString("\u001e") { part ->
                when (part) {
                    is EmbeddingInputPart.Text -> "txt:${EmbeddingVectorCache.textDigest(part.text)}"
                    is EmbeddingInputPart.Image -> "img:${part.sha256}"
                    is EmbeddingInputPart.Audio -> "aud:${part.sha256}"
                }
            }
        return EmbeddingVectorCache.textDigest("mm:v1\u0000$signature")
    }

    @Suppress("ComplexCondition", "CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ThrowsCount")
    private suspend fun inferAndValidate(
        texts: List<String>,
        formatter: (String, Int) -> String,
    ): EmbeddingBatch {
        if (texts.isEmpty()) throw EmbeddingOutputException("Input batch must not be empty.")
        if (texts.size > model.maxBatchSize) throw EmbeddingOutputException("Input batch exceeds the configured limit.")
        if (texts.any(String::isBlank)) throw EmbeddingOutputException("Input text must not be blank.")

        val formattedInputs =
            texts.mapIndexed { index, original ->
                val trimmed = original.trim()
                val bounded = EmbeddingGemma2TextPolicy.truncateInput(trimmed)
                val formatted = formatter(bounded, index)
                val safeFormatted = EmbeddingGemma2TextPolicy.truncateFormattedInput(formatted)
                val payloadDropped = !safeFormatted.endsWith(bounded)
                if (safeFormatted.length < formatted.length || bounded.length < trimmed.length || payloadDropped) {
                    onDiagnostic(
                        "embedding.input.truncated",
                        "originalLength=${original.length}; truncatedLength=${safeFormatted.length}",
                    )
                }
                safeFormatted
            }
        formattedInputs.forEachIndexed { index, formatted ->
            if (utf8ByteLength(formatted) > MAX_FORMATTED_INPUT_BYTES) {
                throw EmbeddingOutputException(
                    "Formatted input $index exceeds the $MAX_FORMATTED_INPUT_BYTES-byte model input limit; split the" +
                        " text into smaller passages.",
                )
            }
        }

        val profileId = engine.cacheProfileId
        val output = arrayOfNulls<List<Float>>(texts.size)
        val pendingByKey = linkedMapOf<String, PendingEntry>()
        val cachedStatuses = mutableListOf<InferenceRuntimeStatus>()
        formattedInputs.forEachIndexed { index, formatted ->
            val textDigest = EmbeddingVectorCache.textDigest(formatted)
            val key =
                EmbeddingVectorCache.keyFromDigest(
                    textSha256 = textDigest,
                    modelId = model.modelId,
                    dimensions = model.dimensions,
                    policyVersion = EmbeddingGemma2TextPolicy.POLICY_VERSION,
                    modelProfileId = profileId,
                )
            val cached = EmbeddingVectorCache.get(key)
            if (isStructurallyUsableCache(cached, model.dimensions)) {
                onDiagnostic("embedding.cache.hit", "modelId=${model.modelId}; dimensions=${model.dimensions}")
                output[index] = cached!!.vector
                cachedStatuses += cached.status.copy(isCachedResult = true)
            } else {
                if (cached != null && !isStructurallyUsableCache(cached, model.dimensions)) {
                    EmbeddingVectorCache.remove(key)
                }
                val native = nativeCacheEntryByDigest(textDigest, profileId)
                if (native != null) {
                    val vector = EmbeddingGemma2TextPolicy.truncateAndNormalize(native.vector, model.dimensions)
                    onDiagnostic(
                        "embedding.cache.hit",
                        "modelId=${model.modelId}; dimensions=${model.dimensions}; " +
                            "parentDimensions=${EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS}",
                    )
                    output[index] = vector
                    cachedStatuses += native.status.copy(isCachedResult = true)
                } else {
                    onDiagnostic("embedding.cache.miss", "modelId=${model.modelId}; dimensions=${model.dimensions}")
                    val nativeKey =
                        if (outputDimensions == EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                            key
                        } else {
                            nativeCacheKeyFromDigest(textDigest, profileId)
                        }
                    pendingByKey.getOrPut(key) { PendingEntry(nativeKey) }.indexes.add(index)
                }
            }
        }

        var lastStatus: InferenceRuntimeStatus? = null
        val engineBatchSize = minOf(BATCH_SIZE, model.maxBatchSize).coerceAtLeast(1)
        val pendingEntries = pendingByKey.values.toList()
        // Group consecutive native calls by formatted length to reduce HTP graph-shape switching
        // across 128/256/512-token buckets while preserving exact order for single-batch calls.
        val orderedPending =
            if (pendingEntries.size > engineBatchSize) {
                pendingEntries.sortedBy { entry -> formattedInputs[entry.indexes.first()].length }
            } else {
                pendingEntries
            }

        for (batch in orderedPending.chunked(engineBatchSize)) {
            val raw = engine.infer(batch.map { entry -> formattedInputs[entry.indexes.first()] })
            validateRawBatch(raw, batch.size)
            val cacheableStatus = raw.status.backend != InferenceBackend.UNKNOWN
            batch.forEachIndexed { resultIndex, entry ->
                val nativeVector = ensureNormalizedNative(raw.vectors[resultIndex])
                if (cacheableStatus) {
                    EmbeddingVectorCache.put(
                        entry.nativeKey,
                        nativeVector,
                        raw.status,
                        EmbeddingGemma2TextPolicy.POLICY_VERSION,
                    )
                }
                val vector =
                    if (outputDimensions == EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
                        nativeVector
                    } else {
                        EmbeddingGemma2TextPolicy.truncateAndNormalize(nativeVector, outputDimensions)
                    }
                entry.indexes.forEach { originalIndex -> output[originalIndex] = vector }
            }
            lastStatus = raw.status
        }

        val status =
            lastStatus ?: cachedStatuses.firstOrNull()?.copy(lastExecutionMillis = null, isCachedResult = true)
                ?: throw EmbeddingOutputException("Embedding cache did not provide a usable result status.")
        return EmbeddingBatch(
            vectors =
                output.mapIndexed { index, vector ->
                    vector ?: throw EmbeddingOutputException("Embedding result $index was not produced.")
                },
            status = status,
        )
    }

    private fun nativeCacheEntryByDigest(
        textDigest: String,
        profileId: String,
    ): EmbeddingVectorCache.Entry? =
        if (outputDimensions >= EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS) {
            null
        } else {
            cachedNativeEntryByDigest(textDigest, profileId)
        }

    @Suppress("ComplexCondition", "ThrowsCount")
    private fun validateRawBatch(
        raw: EmbeddingBatch,
        expectedCount: Int,
    ) {
        if (raw.vectors.size != expectedCount ||
            raw.vectors.any { it.size != EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS }
        ) {
            throw EmbeddingOutputException("Engine must return one native 768-dimensional vector per input.")
        }
        if (raw.status.modelId != EmbeddingGemma2TextPolicy.MODEL_ID) {
            throw EmbeddingOutputException("Engine status does not identify EmbeddingGemma 2.")
        }
        if (raw.status.runtimeId != engine.runtimeId || raw.status.runtimeId.isNullOrBlank() ||
            raw.status.backendEvidence == BackendEvidence.NOT_AVAILABLE
        ) {
            throw EmbeddingOutputException("Engine did not report a runtime ID and backend evidence.")
        }
        if (raw.status.phase != InferencePhase.READY && raw.status.phase != InferencePhase.RUNNING &&
            raw.status.phase != InferencePhase.FALLBACK
        ) {
            throw EmbeddingOutputException("Engine did not report an active inference phase.")
        }
    }
}
