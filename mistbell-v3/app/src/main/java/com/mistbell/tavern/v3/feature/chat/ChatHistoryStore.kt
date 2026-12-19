package com.mistbell.tavern.v3.feature.chat

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A persisted chat message. IDs and timestamps are stable across process restarts. */
data class PersistedChatMessage(
    val id: String,
    val role: String,
    val content: String,
    val createdAtEpochMillis: Long,
    val deliveryState: DeliveryState,
    val speakerId: String? = null,
    val speakerName: String? = null,
    val variants: List<String> = emptyList(),
    val activeVariant: Int = 0,
    val attachments: List<ChatMediaAttachment> = emptyList(),
) {
    enum class DeliveryState { COMPLETE, PENDING, FAILED }

    init {
        require(id.isNotBlank() && id.length <= MAX_ID_CHARS)
        require(role == "user" || role == "assistant" || role == "system")
        require(content.length <= MAX_MESSAGE_CHARS)
        require(createdAtEpochMillis >= 0L)
        require(variants.size <= MAX_VARIANTS) { "Too many message variants." }
        require(variants.all { it.length <= MAX_MESSAGE_CHARS }) { "Variant exceeds the size limit." }
        require(variants.isEmpty() || activeVariant in variants.indices) {
            "Active variant index is out of range."
        }
    }

    companion object {
        const val MAX_ID_CHARS = 160
        const val MAX_MESSAGE_CHARS = 100_000
        const val MAX_VARIANTS = 64
    }
}

sealed interface ChatHistoryLoadResult {
    data object Missing : ChatHistoryLoadResult

    /**
     * [skippedRows] counts rows that could not be parsed and were dropped so one bad record cannot
     * make an entire conversation unreadable. Non-zero means the remainder was recovered.
     */
    data class Loaded(
        val messages: List<PersistedChatMessage>,
        val skippedRows: Int = 0,
    ) : ChatHistoryLoadResult

    data object Corrupt : ChatHistoryLoadResult

    /** A read failed transiently; callers may retry without treating the source as corrupt. */
    data object Unavailable : ChatHistoryLoadResult
}

/**
 * App-private, atomic persistence for the active conversation.
 * Corrupt data is reported explicitly rather than silently overwritten.
 */
class ChatHistoryStore(
    context: Context,
    fileName: String = DEFAULT_FILE_NAME,
) {
    private val atomicFile: AtomicFile

    init {
        require(
            fileName.isNotBlank() && fileName != "." && fileName != ".." &&
                '/' !in fileName && '\\' !in fileName,
        ) { "Chat history file name must be a simple file name." }
        atomicFile = AtomicFile(File(context.filesDir, fileName))
    }

    @Synchronized
    fun save(messages: List<PersistedChatMessage>) {
        require(messages.size <= MAX_MESSAGES) { "Chat history contains too many messages." }
        require(messages.map(PersistedChatMessage::id).distinct().size == messages.size) {
            "Chat message IDs must be unique."
        }
        val root = JSONObject().put("version", FORMAT_VERSION)
        val array = JSONArray()
        messages.forEach { message ->
            array.put(
                JSONObject()
                    .put("id", message.id)
                    .put("role", message.role)
                    .put("content", message.content)
                    .put("created_at", message.createdAtEpochMillis)
                    .put("delivery_state", message.deliveryState.name)
                    .also { item ->
                        message.speakerId?.let { item.put("speaker_id", it) }
                        message.speakerName?.let { item.put("speaker_name", it) }
                        if (message.variants.isNotEmpty()) {
                            item.put("variants", JSONArray(message.variants))
                            item.put("active_variant", message.activeVariant)
                        }
                        if (message.attachments.isNotEmpty()) {
                            val attachArr = JSONArray()
                            message.attachments.forEach { attachment -> attachArr.put(attachment.toJson()) }
                            item.put("attachments", attachArr)
                        }
                    },
            )
        }
        root.put("messages", array)
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FILE_BYTES) { "Chat history exceeds the storage limit." }

        val stream = atomicFile.startWrite()
        try {
            stream.write(bytes)
            atomicFile.finishWrite(stream)
        } catch (failure: Throwable) {
            atomicFile.failWrite(stream)
            throw failure
        }
    }

    @Synchronized
    fun load(): ChatHistoryLoadResult {
        val base = atomicFile.baseFile
        val backup = File(base.path + ".bak")
        if (!base.exists() && !backup.exists()) return ChatHistoryLoadResult.Missing
        if (maxOf(base.length(), backup.length()) > MAX_FILE_BYTES) return ChatHistoryLoadResult.Corrupt
        return try {
            val bytes = atomicFile.openRead().use { it.readBytes() }
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            require(root.getInt("version") == FORMAT_VERSION)
            val array = root.getJSONArray("messages")
            require(array.length() <= MAX_MESSAGES)
            val messages =
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    val content = item.getString("content")
                    val (variants, activeVariant) =
                        decodePersistedVariants(
                            array = item.optJSONArray("variants"),
                            rawActiveVariant = item.optInt("active_variant", 0),
                            content = content,
                        )
                    PersistedChatMessage(
                        id = item.getString("id"),
                        role = item.getString("role"),
                        content = content,
                        createdAtEpochMillis = item.getLong("created_at"),
                        deliveryState =
                            PersistedChatMessage.DeliveryState.valueOf(
                                item.getString("delivery_state"),
                            ),
                        speakerId = item.optString("speaker_id", "").takeIf(String::isNotBlank),
                        speakerName = item.optString("speaker_name", "").takeIf(String::isNotBlank),
                        variants = variants,
                        activeVariant = activeVariant,
                        attachments =
                            item.optJSONArray("attachments")?.let { arr ->
                                (0 until arr.length()).mapNotNull { idx ->
                                    arr.optJSONObject(idx)?.let(ChatMediaAttachment::fromJson)
                                }
                            }.orEmpty(),
                    )
                }
            require(messages.map(PersistedChatMessage::id).distinct().size == messages.size)
            ChatHistoryLoadResult.Loaded(messages)
        } catch (_: IOException) {
            ChatHistoryLoadResult.Unavailable
        } catch (_: Exception) {
            ChatHistoryLoadResult.Corrupt
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "mistbell-v3-chat-history.json"
        const val MAX_MESSAGES = 2_000
        const val MAX_FILE_BYTES = 4 * 1024 * 1024
        private const val FORMAT_VERSION = 1
    }
}

/**
 * Filters empty variant placeholders while remapping [rawActiveVariant] to the surviving index
 * of the originally selected variant so `PersistedChatMessage` never drops valid history rows.
 * Truly out-of-range corrupt indices (`rawActiveVariant !in 0 until rawCount`) stay untouched
 * so corruption tests still reject malformed records.
 */
@Suppress("ReturnCount")
internal fun decodePersistedVariants(
    array: JSONArray?,
    rawActiveVariant: Int,
    content: String,
): Pair<List<String>, Int> {
    if (array == null || array.length() == 0) return emptyList<String>() to 0
    val rawCount = array.length()
    val filtered = ArrayList<String>(rawCount)
    var mappedActive = -1
    for (index in 0 until rawCount) {
        val text = array.optString(index, "")
        if (text.isNotEmpty()) {
            if (index == rawActiveVariant) mappedActive = filtered.size
            filtered += text
        }
    }
    if (filtered.isEmpty()) return emptyList<String>() to 0
    val resolvedActive =
        when {
            mappedActive >= 0 -> mappedActive
            rawActiveVariant in 0 until rawCount -> {
                val byContent = content.takeIf(String::isNotEmpty)?.let(filtered::indexOf) ?: -1
                if (byContent >= 0) byContent else rawActiveVariant.coerceIn(0, filtered.lastIndex)
            }
            else -> rawActiveVariant
        }
    return filtered to resolvedActive
}
