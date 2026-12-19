package com.mistbell.tavern.v3.feature.embedding

import java.security.MessageDigest

/** Requested native multimodal encoder towers for [LiteRtLmEmbeddingGemma2Engine]. */
data class EmbeddingModalityConfig(
    val enableVision: Boolean = false,
    val enableAudio: Boolean = false,
) {
    /** True when this configuration already covers every modality required by [required]. */
    fun satisfies(required: EmbeddingModalityConfig): Boolean =
        (!required.enableVision || enableVision) && (!required.enableAudio || enableAudio)

    /** Union of active and newly requested modalities so upgrading never drops an active tower. */
    fun merge(other: EmbeddingModalityConfig): EmbeddingModalityConfig =
        EmbeddingModalityConfig(
            enableVision = enableVision || other.enableVision,
            enableAudio = enableAudio || other.enableAudio,
        )

    val isTextOnly: Boolean get() = !enableVision && !enableAudio

    companion object {
        val TEXT_ONLY = EmbeddingModalityConfig(enableVision = false, enableAudio = false)
        val VISION = EmbeddingModalityConfig(enableVision = true, enableAudio = false)
        val AUDIO = EmbeddingModalityConfig(enableVision = false, enableAudio = true)
        val ALL = EmbeddingModalityConfig(enableVision = true, enableAudio = true)
    }
}

/** Runtime-verified modality towers actually initialized on the active engine instance. */
data class EmbeddingModalityCapabilities(
    val visionReady: Boolean = false,
    val audioReady: Boolean = false,
)

/**
 * SDK-neutral multimodal input part so upper layers and JVM unit tests stay decoupled from
 * `com.google.ai.edge.litertlm.InputData`.
 *
 * - [Image.bytes]: encoded PNG or JPEG bytes.
 * - [Audio.wavBytes]: mono 16 kHz 16-bit PCM WAV bytes (EmbeddingGemma 2 audio encoder contract).
 */
sealed interface EmbeddingInputPart {
    data class Text(val text: String) : EmbeddingInputPart {
        init {
            require(text.isNotBlank()) { "Text embedding part must not be blank." }
        }
    }

    class Image(
        val bytes: ByteArray,
    ) : EmbeddingInputPart {
        init {
            require(bytes.isNotEmpty()) { "Image embedding bytes must not be empty." }
        }

        val sha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) { sha256Hex(bytes) }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Image && sha256 == other.sha256 && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = sha256.hashCode()
    }

    class Audio(
        val wavBytes: ByteArray,
    ) : EmbeddingInputPart {
        init {
            require(wavBytes.isNotEmpty()) { "Audio embedding bytes must not be empty." }
        }

        val sha256: String by lazy(LazyThreadSafetyMode.PUBLICATION) { sha256Hex(wavBytes) }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Audio && sha256 == other.sha256 && wavBytes.contentEquals(other.wavBytes))

        override fun hashCode(): Int = sha256.hashCode()
    }
}

/** One item (single modality or interleaved text/image/audio parts) producing one 768d vector. */
data class MultimodalEmbeddingItem(
    val parts: List<EmbeddingInputPart>,
) {
    init {
        require(parts.isNotEmpty()) { "Multimodal embedding item must contain at least one part." }
    }

    val containsImage: Boolean get() = parts.any { it is EmbeddingInputPart.Image }
    val containsAudio: Boolean get() = parts.any { it is EmbeddingInputPart.Audio }

    companion object {
        fun image(bytes: ByteArray): MultimodalEmbeddingItem = MultimodalEmbeddingItem(listOf(EmbeddingInputPart.Image(bytes)))

        fun audio(wavBytes: ByteArray): MultimodalEmbeddingItem = MultimodalEmbeddingItem(listOf(EmbeddingInputPart.Audio(wavBytes)))

        fun interleaved(vararg parts: EmbeddingInputPart): MultimodalEmbeddingItem = MultimodalEmbeddingItem(parts.toList())
    }
}

/** Optional engine extension implemented by runtimes supporting native image/audio embeddings. */
interface MultimodalEmbeddingGemma2Engine : EmbeddingGemma2InferenceEngine {
    fun capabilities(): EmbeddingModalityCapabilities

    suspend fun inferMultimodal(
        items: List<MultimodalEmbeddingItem>,
        highPriority: Boolean = items.size == 1,
    ): EmbeddingBatch
}

private const val BYTE_MASK = 0xff

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and BYTE_MASK) }
