@file:Suppress("MagicNumber", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.chat

import android.annotation.SuppressLint
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.mistbell.tavern.v3.feature.character.decodeCharacterArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ChatMediaKind(
    val wireName: String,
    val idPrefix: String,
) {
    IMAGE(wireName = "image", idPrefix = "img"),
    AUDIO(wireName = "audio", idPrefix = "aud"),
    ;

    companion object {
        fun fromWireName(raw: String): ChatMediaKind? = entries.firstOrNull { it.wireName == raw }
    }
}

/** One persisted image or 16 kHz mono WAV voice attachment bound to a chat message. */
data class ChatMediaAttachment(
    val id: String = UUID.randomUUID().toString(),
    val kind: ChatMediaKind,
    val fileName: String,
    val durationMillis: Long = 0L,
    val sizeBytes: Long = 0L,
) {
    init {
        require(id.isNotBlank()) { "Attachment ID must not be blank." }
        require(
            fileName.isNotBlank() &&
                fileName == File(fileName).name &&
                fileName != "." &&
                fileName != "..",
        ) { "Attachment file name must be a simple file name." }
        require(durationMillis >= 0L) { "Attachment duration must not be negative." }
        require(sizeBytes >= 0L) { "Attachment size must not be negative." }
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("kind", kind.wireName)
            .put("file_name", fileName)
            .put("duration_ms", durationMillis)
            .put("size_bytes", sizeBytes)

    companion object {
        fun fromJson(node: JSONObject): ChatMediaAttachment? =
            runCatching {
                val kind = ChatMediaKind.fromWireName(node.getString("kind")) ?: return@runCatching null
                ChatMediaAttachment(
                    id = node.getString("id"),
                    kind = kind,
                    fileName = node.getString("file_name"),
                    durationMillis = node.optLong("duration_ms", 0L).coerceAtLeast(0L),
                    sizeBytes = node.optLong("size_bytes", 0L).coerceAtLeast(0L),
                )
            }.getOrNull()
    }
}

/**
 * Pure Kotlin RIFF/WAVE codec targeting EmbeddingGemma 2's exact audio encoder contract:
 * 16 kHz, mono (1 channel), 16-bit signed little-endian PCM.
 */
object WavAudioCodec {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8
    const val BYTE_RATE = SAMPLE_RATE_HZ * CHANNELS * BYTES_PER_SAMPLE
    const val HEADER_BYTES = 44
    const val MIN_DURATION_MS = 300L
    const val MAX_DURATION_MS = 30_000L
    const val MAX_PCM_BYTES = (MAX_DURATION_MS * BYTE_RATE / 1_000L).toInt()
    const val MAX_WAV_BYTES = HEADER_BYTES + MAX_PCM_BYTES

    fun encodePcm16Mono16k(pcmBytes: ByteArray): ByteArray {
        require(pcmBytes.isNotEmpty() && pcmBytes.size % BYTES_PER_SAMPLE == 0) {
            "PCM payload must be non-empty 16-bit aligned samples."
        }
        require(pcmBytes.size <= MAX_PCM_BYTES) {
            "Voice clip exceeds the ${MAX_DURATION_MS / 1_000L}s limit."
        }
        val total = ByteArray(HEADER_BYTES + pcmBytes.size)
        val header = ByteBuffer.wrap(total, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        header.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        header.putInt(36 + pcmBytes.size)
        header.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        header.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        header.putInt(16) // PCM fmt chunk size
        header.putShort(1) // AudioFormat = 1 (PCM)
        header.putShort(CHANNELS.toShort())
        header.putInt(SAMPLE_RATE_HZ)
        header.putInt(BYTE_RATE)
        header.putShort((CHANNELS * BYTES_PER_SAMPLE).toShort())
        header.putShort(BITS_PER_SAMPLE.toShort())
        header.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        header.putInt(pcmBytes.size)
        pcmBytes.copyInto(total, destinationOffset = HEADER_BYTES)
        return total
    }

    @Suppress("ComplexCondition", "ReturnCount")
    fun isValidMono16kWav(wavBytes: ByteArray): Boolean {
        if (wavBytes.size <= HEADER_BYTES || wavBytes.size > MAX_WAV_BYTES) return false
        val header = ByteBuffer.wrap(wavBytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        val fmt = String(wavBytes, 12, 4, Charsets.US_ASCII)
        val dataTag = String(wavBytes, 36, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE" || fmt != "fmt " || dataTag != "data") return false
        val audioFormat = header.getShort(20).toInt()
        val channels = header.getShort(22).toInt()
        val sampleRate = header.getInt(24)
        val bitsPerSample = header.getShort(34).toInt()
        val dataSize = header.getInt(40)
        return audioFormat == 1 &&
            channels == CHANNELS &&
            sampleRate == SAMPLE_RATE_HZ &&
            bitsPerSample == BITS_PER_SAMPLE &&
            dataSize > 0 &&
            dataSize % BYTES_PER_SAMPLE == 0 &&
            dataSize == wavBytes.size - HEADER_BYTES
    }

    fun durationMillis(wavBytes: ByteArray): Long {
        if (!isValidMono16kWav(wavBytes)) return 0L
        val pcmBytes = (wavBytes.size - HEADER_BYTES).toLong()
        return (pcmBytes * 1_000L / BYTE_RATE).coerceAtLeast(0L)
    }
}

/** Content-addressed private file store for chat images and 16 kHz mono WAV voice notes. */
class ChatMediaStore(private val directory: File) {
    fun saveImage(bytes: ByteArray): ChatMediaAttachment {
        require(bytes.isNotEmpty() && bytes.size <= MAX_IMAGE_BYTES) { "图片为空或超过 8 MiB 限制。" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法解码所选图片。" }
        val fileName = "${sha256Hex(bytes)}.img"
        writeAtomically(fileName, bytes)
        return ChatMediaAttachment(
            kind = ChatMediaKind.IMAGE,
            fileName = fileName,
            sizeBytes = bytes.size.toLong(),
        )
    }

    fun saveAudioWav(wavBytes: ByteArray): ChatMediaAttachment {
        require(WavAudioCodec.isValidMono16kWav(wavBytes)) { "语音格式须为 16 kHz 单声道 WAV。" }
        val durationMs = WavAudioCodec.durationMillis(wavBytes)
        require(durationMs >= WavAudioCodec.MIN_DURATION_MS) { "语音时长过短，请至少录制 0.3 秒。" }
        val fileName = "${sha256Hex(wavBytes)}.wav"
        writeAtomically(fileName, wavBytes)
        return ChatMediaAttachment(
            kind = ChatMediaKind.AUDIO,
            fileName = fileName,
            durationMillis = durationMs,
            sizeBytes = wavBytes.size.toLong(),
        )
    }

    fun loadBytes(fileName: String): ByteArray? {
        val file = safeFile(fileName) ?: return null
        return runCatching {
            if (file.isFile && file.length() in 1L..MAX_IMAGE_BYTES.toLong()) file.readBytes() else null
        }.getOrNull()
    }

    fun resolveFile(fileName: String): File? = safeFile(fileName)?.takeIf(File::isFile)

    fun deleteFile(fileName: String): Boolean {
        ChatMediaThumbnailMemory.forget(fileName)
        return runCatching { safeFile(fileName)?.delete() == true }.getOrDefault(false)
    }

    private fun writeAtomically(
        fileName: String,
        bytes: ByteArray,
    ) {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法创建聊天媒体目录。" }
        val target = File(directory, fileName)
        if (target.isFile && target.length() == bytes.size.toLong()) return
        val temp = File(directory, "$fileName.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                target.writeBytes(bytes)
            }
        } finally {
            temp.delete()
        }
    }

    private fun safeFile(fileName: String): File? =
        fileName.takeIf { it.isNotBlank() && it == File(it).name && it != "." && it != ".." }
            ?.let { File(directory, it) }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    companion object {
        const val DIRECTORY_NAME = "chat-media"
        const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

        fun directoryOf(filesDir: File): File = File(filesDir, DIRECTORY_NAME)
    }
}

/**
 * Atomic sidecar index mapping `messageId -> List<ChatMediaAttachment>` per conversation.
 * Decoupled from SQLite schema migrations so existing conversation databases stay untouched.
 */
class ChatMediaAttachmentIndexStore(private val directory: File) {
    @Suppress("ReturnCount")
    @Synchronized
    fun loadForConversation(conversationId: String): Map<String, List<ChatMediaAttachment>> {
        val file = indexFile(conversationId) ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, List<ChatMediaAttachment>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val messageId = keys.next()
                val arr = root.optJSONArray(messageId) ?: continue
                val items =
                    (0 until arr.length()).mapNotNull { idx ->
                        arr.optJSONObject(idx)?.let(ChatMediaAttachment::fromJson)
                    }
                if (items.isNotEmpty()) result[messageId] = items
            }
            result
        }.getOrDefault(emptyMap())
    }

    @Synchronized
    fun putMessageAttachments(
        conversationId: String,
        messageId: String,
        attachments: List<ChatMediaAttachment>,
    ) {
        if (conversationId.isBlank() || messageId.isBlank() || attachments.isEmpty()) return
        val current = loadForConversation(conversationId).toMutableMap()
        current[messageId] = attachments.take(MAX_ATTACHMENTS_PER_MESSAGE)
        saveLocked(conversationId, current)
    }

    @Synchronized
    fun removeMessageAttachments(
        conversationId: String,
        messageId: String,
    ) {
        if (conversationId.isBlank() || messageId.isBlank()) return
        val current = loadForConversation(conversationId).toMutableMap()
        if (current.remove(messageId) != null) {
            saveLocked(conversationId, current)
        }
    }

    @Synchronized
    fun deleteConversation(conversationId: String) {
        val file = indexFile(conversationId) ?: return
        runCatching { file.delete() }
    }

    @Synchronized
    fun allReferencedFileNames(): Set<String> {
        if (!directory.isDirectory) return emptySet()
        val files =
            directory.listFiles { f -> f.isFile && f.name.startsWith("index-") && f.name.endsWith(".json") }.orEmpty()
        val referenced = HashSet<String>()
        for (file in files) {
            runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val keys = root.keys()
                while (keys.hasNext()) {
                    val arr = root.optJSONArray(keys.next()) ?: continue
                    for (idx in 0 until arr.length()) {
                        arr.optJSONObject(idx)?.optString("file_name")?.takeIf(String::isNotBlank)?.let(referenced::add)
                    }
                }
            }
        }
        return referenced
    }

    private fun saveLocked(
        conversationId: String,
        mapping: Map<String, List<ChatMediaAttachment>>,
    ) {
        val file = indexFile(conversationId) ?: return
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) return
        val root = JSONObject()
        mapping.forEach { (messageId, list) ->
            if (list.isNotEmpty()) {
                val array = JSONArray()
                list.forEach { attachment -> array.put(attachment.toJson()) }
                root.put(messageId, array)
            }
        }
        val payload = root.toString().toByteArray(Charsets.UTF_8)
        val temp = File(directory, "${file.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        try {
            temp.writeBytes(payload)
            if (!temp.renameTo(file)) {
                file.writeBytes(payload)
            }
        } finally {
            temp.delete()
        }
    }

    private fun indexFile(conversationId: String): File? {
        if (conversationId.isBlank()) return null
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(conversationId.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
                .take(16)
        return File(directory, "index-$hash.json")
    }

    companion object {
        const val MAX_ATTACHMENTS_PER_MESSAGE = 4
    }
}

/** Deletes media files no longer referenced by any conversation index or pending composer tray. */
internal fun cleanupOrphanedChatMediaFiles(
    mediaStore: ChatMediaStore,
    indexStore: ChatMediaAttachmentIndexStore,
    candidateFileNames: Collection<String>,
    pendingFileNames: Set<String> = emptySet(),
): Int {
    if (candidateFileNames.isEmpty()) return 0
    val stillReferenced = indexStore.allReferencedFileNames() + pendingFileNames
    var deleted = 0
    for (name in candidateFileNames.distinct()) {
        if (name !in stillReferenced && mediaStore.deleteFile(name)) deleted++
    }
    return deleted
}

/** Records a mono 16 kHz 16-bit PCM voice note suitable for EmbeddingGemma 2 `InputData.Audio`. */
class WavVoiceNoteRecorder {
    private class RecordingSession(
        val recorder: AudioRecord,
    ) {
        val pcm: ByteArrayOutputStream = ByteArrayOutputStream()
        val active: AtomicBoolean = AtomicBoolean(true)
        val manualStop: AtomicBoolean = AtomicBoolean(false)
        val recorderLock: Any = Any()
        var released: Boolean = false

        @Volatile
        var thread: Thread? = null

        fun stopIfNotReleased() {
            synchronized(recorderLock) {
                if (!released) {
                    runCatching { recorder.stop() }
                }
            }
        }

        fun releaseOnce() {
            synchronized(recorderLock) {
                if (!released) {
                    released = true
                    runCatching { recorder.stop() }
                    runCatching { recorder.release() }
                }
            }
        }
    }

    private val currentSession = AtomicReference<RecordingSession?>(null)

    @Volatile
    private var lastError: String? = null

    val isRecording: Boolean get() = currentSession.get()?.active?.get() == true

    @Suppress(
        "CyclomaticComplexMethod",
        "LongMethod",
        "LoopWithTooManyJumpStatements",
        "NestedBlockDepth",
        "ReturnCount",
        "TooGenericExceptionCaught",
    )
    @SuppressLint("MissingPermission")
    fun start(onUnexpectedStop: ((wavBytes: ByteArray?, errorMessage: String?) -> Unit)? = null): Boolean {
        if (currentSession.get() != null) return false
        lastError = null
        val minBuf =
            AudioRecord.getMinBufferSize(
                WavAudioCodec.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        if (minBuf <= 0) {
            lastError = "设备不支持 16 kHz 单声道录音。"
            return false
        }
        val bufferSize = maxOf(minBuf * 2, 4_096)
        val recorder =
            runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    WavAudioCodec.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            }.getOrNull()
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder?.release() }
            lastError = "麦克风初始化失败，请确认已授予录音权限。"
            return false
        }
        val session = RecordingSession(recorder = recorder)
        if (!currentSession.compareAndSet(null, session)) {
            runCatching { recorder.release() }
            return false
        }

        val thread =
            Thread(
                {
                    var autoCapped = false
                    var sessionError: String? = null
                    try {
                        var started = false
                        synchronized(session.recorderLock) {
                            if (!session.released && session.active.get()) {
                                session.recorder.startRecording()
                                started = session.recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                            }
                        }
                        if (!started) {
                            if (!session.manualStop.get() && session.active.get()) {
                                sessionError = "麦克风启动失败，可能已被其他应用占用。"
                            }
                            session.active.set(false)
                        } else {
                            val readBuf = ByteArray(bufferSize)
                            var consecutiveZeroReads = 0
                            while (session.active.get()) {
                                val count = session.recorder.read(readBuf, 0, readBuf.size)
                                if (count > 0) {
                                    consecutiveZeroReads = 0
                                    val remaining =
                                        synchronized(session.pcm) {
                                            val allowed = WavAudioCodec.MAX_PCM_BYTES - session.pcm.size()
                                            val toWrite = minOf(count, allowed)
                                            if (toWrite > 0) session.pcm.write(readBuf, 0, toWrite)
                                            WavAudioCodec.MAX_PCM_BYTES - session.pcm.size()
                                        }
                                    if (remaining <= 0) {
                                        autoCapped = true
                                        session.active.set(false)
                                        break
                                    }
                                } else if (count == 0) {
                                    consecutiveZeroReads++
                                    if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                                        if (!session.manualStop.get()) {
                                            sessionError = "麦克风无音频输入，请检查权限或静音开关。"
                                        }
                                        session.active.set(false)
                                        break
                                    }
                                    runCatching { Thread.sleep(ZERO_READ_BACKOFF_MS) }
                                } else {
                                    if (!session.manualStop.get()) sessionError = "录音读取中断（code=$count）。"
                                    session.active.set(false)
                                    break
                                }
                            }
                        }
                    } catch (error: Exception) {
                        if (!session.manualStop.get()) {
                            sessionError = error.message ?: error::class.java.simpleName
                        }
                        session.active.set(false)
                    } finally {
                        session.active.set(false)
                        session.releaseOnce()
                        val stillCurrent = currentSession.compareAndSet(session, null)
                        if (stillCurrent && sessionError != null) {
                            lastError = sessionError
                        }
                        if (stillCurrent && !session.manualStop.get() && onUnexpectedStop != null) {
                            val wav = if (autoCapped) encodeSessionWavOrNull(session) else null
                            onUnexpectedStop(wav, sessionError)
                        }
                    }
                },
                "mistbell-wav-recorder",
            )
        session.thread = thread
        thread.start()
        return true
    }

    sealed interface VoiceStopOutcome {
        data class Encoded(val wavBytes: ByteArray) : VoiceStopOutcome

        data object Empty : VoiceStopOutcome

        data object AlreadyStopped : VoiceStopOutcome
    }

    /** Call from Dispatchers.IO; distinguishes already-auto-stopped sessions from empty captures. */
    fun stopAndEncodeOutcome(): VoiceStopOutcome {
        val session = currentSession.getAndSet(null) ?: return VoiceStopOutcome.AlreadyStopped
        session.manualStop.set(true)
        session.active.set(false)
        session.stopIfNotReleased()
        runCatching { session.thread?.join(1_500L) }
        val wav = encodeSessionWavOrNull(session)
        return if (wav != null) VoiceStopOutcome.Encoded(wav) else VoiceStopOutcome.Empty
    }

    /** Call from Dispatchers.IO; waits briefly for the capture thread and encodes WAV. */
    fun stopAndEncodeWav(): ByteArray? = (stopAndEncodeOutcome() as? VoiceStopOutcome.Encoded)?.wavBytes

    /** Non-blocking cancel safe to invoke from UI/main-thread `onDispose`. */
    fun cancel() {
        val session = currentSession.getAndSet(null) ?: return
        session.manualStop.set(true)
        session.active.set(false)
        session.stopIfNotReleased()
    }

    fun lastErrorOrNull(): String? = lastError

    private fun encodeSessionWavOrNull(session: RecordingSession): ByteArray? {
        val pcm = synchronized(session.pcm) { session.pcm.toByteArray() }
        val evenLength = pcm.size - (pcm.size % WavAudioCodec.BYTES_PER_SAMPLE)
        if (evenLength <= 0) return null
        val aligned = if (evenLength == pcm.size) pcm else pcm.copyOf(evenLength)
        return runCatching { WavAudioCodec.encodePcm16Mono16k(aligned) }.getOrNull()
    }

    companion object {
        private const val ZERO_READ_BACKOFF_MS = 15L
        private const val MAX_CONSECUTIVE_ZERO_READS = 40
    }
}

/** Lightweight local WAV player backed by a shared [playingAttachmentId] flow for all bubbles. */
object WavVoiceNotePlayer {
    private var player: MediaPlayer? = null
    private val mutablePlayingId = MutableStateFlow<String?>(null)
    val playingAttachmentId: StateFlow<String?> = mutablePlayingId.asStateFlow()

    @Synchronized
    fun play(
        attachmentId: String,
        file: File,
    ) {
        stop()
        if (!file.isFile) return
        mutablePlayingId.value = attachmentId
        var created: MediaPlayer? = null
        runCatching {
            val mp = MediaPlayer()
            created = mp
            FileInputStream(file).use { fis -> mp.setDataSource(fis.fd) }
            mp.setOnPreparedListener { readyPlayer ->
                synchronized(this@WavVoiceNotePlayer) {
                    if (player === readyPlayer) readyPlayer.start()
                }
            }
            mp.setOnCompletionListener { completed -> stopIfActive(completed) }
            mp.setOnErrorListener { failed, _, _ ->
                stopIfActive(failed)
                true
            }
            player = mp
            mp.prepareAsync()
        }.onFailure {
            if (created != null && player !== created) {
                runCatching { created?.release() }
            }
            stop()
        }
    }

    @Synchronized
    private fun stopIfActive(target: MediaPlayer) {
        if (player === target) stop()
    }

    @Synchronized
    fun stop() {
        val active = player
        player = null
        mutablePlayingId.value = null
        runCatching { active?.stop() }
        runCatching { active?.release() }
    }
}

/** Bounded in-memory LRU cache of decoded chat image thumbnails to prevent LazyColumn scroll flicker. */
object ChatMediaThumbnailMemory {
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
    private const val BYTES_PER_PIXEL = 4

    private val cache =
        object : LruCache<String, ImageBitmap>(MAX_CACHE_BYTES) {
            override fun sizeOf(
                key: String,
                value: ImageBitmap,
            ): Int = (value.width * value.height * BYTES_PER_PIXEL).coerceAtLeast(1)
        }

    fun peek(
        fileName: String,
        maxDimensionPx: Int,
    ): ImageBitmap? = cache.get(cacheKey(fileName, maxDimensionPx))

    fun put(
        fileName: String,
        maxDimensionPx: Int,
        bitmap: ImageBitmap,
    ) {
        cache.put(cacheKey(fileName, maxDimensionPx), bitmap)
    }

    fun forget(fileName: String) {
        val prefix = "$fileName|"
        val snapshotKeys = cache.snapshot().keys.filter { it.startsWith(prefix) }
        snapshotKeys.forEach(cache::remove)
    }

    fun clear() {
        cache.evictAll()
    }

    private fun cacheKey(
        fileName: String,
        maxDimensionPx: Int,
    ): String = "$fileName|$maxDimensionPx"
}

suspend fun loadChatMediaThumbnail(
    filesDir: File,
    fileName: String,
    maxDimensionPx: Int = 512,
): ImageBitmap? {
    ChatMediaThumbnailMemory.peek(fileName, maxDimensionPx)?.let { return it }
    return withContext(Dispatchers.IO) {
        val bytes = ChatMediaStore(ChatMediaStore.directoryOf(filesDir)).loadBytes(fileName) ?: return@withContext null
        decodeCharacterArt(bytes, maxDimensionPx)?.asImageBitmap()?.also { bitmap ->
            ChatMediaThumbnailMemory.put(fileName, maxDimensionPx, bitmap)
        }
    }
}
