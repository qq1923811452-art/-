@file:Suppress(
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.core.memory

import java.security.MessageDigest

/** One completed user/assistant pair used for macro scene summaries. */
data class MacroDialogueTurn(
    val turnId: String,
    val userText: String,
    val assistantText: String,
)

/**
 * Groups completed dialogue turns into macro scenes and splits each scene into overlapping chunks.
 * Records use the `scene:` prefix so the fact-text synchronizer preserves them.
 *
 * Default budgets (`<=80` summary + `<=380` body -> `<=473` record chars / `<=493` formatted chars)
 * utilize the 512-token SM8650 NPU bucket efficiently while staying safely below the 1024-token
 * latency cliff (~540+ chars), nearly halving chunk count vs 220-char slicing.
 */
@Suppress("TooManyFunctions")
object MacroSceneChunker {
    const val MAX_INDEXABLE_SCENE_CHARS = 520

    @Suppress("NestedBlockDepth")
    fun chunkDialogueTurns(
        conversationId: String,
        turns: List<MacroDialogueTurn>,
        targetMinChars: Int = DEFAULT_MIN_CHARS,
        targetMaxChars: Int = DEFAULT_MAX_CHARS,
        overlapTurns: Int = DEFAULT_OVERLAP_TURNS,
    ): List<MemoryTextRecord> =
        chunkDialogueTurns(
            conversationId = conversationId,
            turns = turns,
            targetMinChars = targetMinChars,
            targetMaxChars = targetMaxChars,
            overlapTurns = overlapTurns,
            summaryProvider = { null },
        )

    /**
     * Overload that accepts an optional LLM-generated episodic summary per 6-turn scene via
     * [summaryProvider], falling back to the deterministic compact summary when unavailable.
     */
    @Suppress("LongParameterList", "NestedBlockDepth")
    fun chunkDialogueTurns(
        conversationId: String,
        turns: List<MacroDialogueTurn>,
        targetMinChars: Int = DEFAULT_MIN_CHARS,
        targetMaxChars: Int = DEFAULT_MAX_CHARS,
        overlapTurns: Int = DEFAULT_OVERLAP_TURNS,
        summaryProvider: (List<MacroDialogueTurn>) -> String?,
    ): List<MemoryTextRecord> {
        require(conversationId.isNotBlank()) { "Conversation ID must not be blank." }
        require(targetMinChars > 0 && targetMaxChars >= targetMinChars) { "Chunk character budget is invalid." }
        require(overlapTurns >= 0) { "Overlap turns must not be negative." }
        val records = mutableListOf<MemoryTextRecord>()
        turns.chunked(SCENE_TURNS).forEach { scene ->
            if (scene.size < SCENE_TURNS) return@forEach
            val groupId = sceneGroupId(conversationId, scene)
            val providedSummary =
                runCatching { summaryProvider(scene) }.getOrNull()
                    ?.let(::singleLine)
                    ?.takeIf(String::isNotEmpty)
                    ?.let { safeTake(it, SUMMARY_MAX_CHARS) }
            val summary = providedSummary ?: compactSummary(scene)
            val header = "$SCENE_SUMMARY_PREFIX$summary$SCENE_FRAGMENT_SEPARATOR"
            val bodyByteBudget =
                (MAX_RECORD_UTF8_BYTES - header.toByteArray(Charsets.UTF_8).size)
                    .coerceAtLeast(MIN_BODY_UTF8_BYTES)
            var chunkIndex = 0
            splitScene(scene, targetMinChars, targetMaxChars, overlapTurns).forEach { turnGroup ->
                val rawBody = turnGroup.joinToString("\n") { "User: ${it.userText}\nAssistant: ${it.assistantText}" }
                // Split any single oversized RP turn into overlapping <= targetMaxChars sub-chunks
                // so no record spills into the 1024-token NPU bucket while preserving full recall.
                splitOversizedBody(rawBody, targetMaxChars).forEach { slice ->
                    val safeBody = truncateUtf8(slice, bodyByteBudget)
                    if (safeBody.isNotBlank()) {
                        records +=
                            MemoryTextRecord(
                                id = "$SCENE_PREFIX$groupId:chunk:${chunkIndex++}",
                                text = header + safeBody,
                            )
                    }
                }
            }
        }
        return records
    }

    /**
     * Produces a PII-free diagnostic breakdown of records exceeding [thresholdChars], grouped by
     * record type prefix (`fact`, `scene`, `scene_llm`, `era_scene`, `other`). Returns null when
     * every record is already within budget.
     */
    fun describeOversizedRecords(
        records: List<MemoryTextRecord>,
        thresholdChars: Int = MAX_INDEXABLE_SCENE_CHARS,
    ): String? {
        val oversized = records.filter { it.text.length > thresholdChars }
        if (oversized.isEmpty()) return null
        val countsByType = LinkedHashMap<String, Int>()
        var maxChars = 0
        for (record in oversized) {
            if (record.text.length > maxChars) maxChars = record.text.length
            val type = classifyRecordType(record.id)
            countsByType[type] = (countsByType[type] ?: 0) + 1
        }
        val byType = countsByType.entries.joinToString(",") { (type, count) -> "$type:$count" }
        return "count=${oversized.size}; maxChars=$maxChars; byType=$byType"
    }

    /**
     * One-time idempotent migration that splits legacy oversized `scene:` chunks (> 520 chars)
     * into overlapping 380-char sub-chunks so their tail content is no longer truncated at the
     * 2,048-byte limit and every chunk stays inside the 512-token SM8650 NPU bucket.
     *
     * Leaves `fact:`, `scene:llm:`, `era-scene:`, and already-bounded records untouched.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    fun rechunkOversizedSceneRecords(
        records: List<MemoryTextRecord>,
        maxSceneChars: Int = MAX_INDEXABLE_SCENE_CHARS,
    ): List<MemoryTextRecord> {
        val hasOversizedScene =
            records.any { record ->
                isRechunkableLegacyScene(record, maxSceneChars)
            }
        if (!hasOversizedScene) return records

        val usedIds = records.mapTo(HashSet(records.size), MemoryTextRecord::id)
        val result = ArrayList<MemoryTextRecord>(records.size)
        for (record in records) {
            if (!isRechunkableLegacyScene(record, maxSceneChars)) {
                result += record
                continue
            }
            val expanded = splitLegacySceneRecord(record, usedIds)
            if (result.size + expanded.size > MemoryTextCodec.MAX_RECORDS) {
                result += record
            } else {
                result += expanded
            }
        }
        return result
    }

    private fun isRechunkableLegacyScene(
        record: MemoryTextRecord,
        maxSceneChars: Int,
    ): Boolean =
        record.id.startsWith(SCENE_PREFIX) &&
            !record.id.startsWith(LLM_SCENE_PREFIX) &&
            record.text.length > maxSceneChars

    private fun splitLegacySceneRecord(
        record: MemoryTextRecord,
        usedIds: MutableSet<String>,
    ): List<MemoryTextRecord> {
        val trimmed = record.text.trim()
        val hasSeparator = trimmed.contains(SCENE_FRAGMENT_SEPARATOR)
        val header: String
        val body: String
        if (hasSeparator) {
            val rawHeader = trimmed.substringBefore(SCENE_FRAGMENT_SEPARATOR)
            val rawSummary = singleLine(rawHeader.removePrefix(SCENE_SUMMARY_PREFIX))
            val safeSummary = safeTake(rawSummary, SUMMARY_MAX_CHARS)
            header = "$SCENE_SUMMARY_PREFIX$safeSummary$SCENE_FRAGMENT_SEPARATOR"
            body = trimmed.substringAfter(SCENE_FRAGMENT_SEPARATOR).trim()
        } else {
            header = ""
            body = trimmed
        }
        val bodyByteBudget =
            (MAX_RECORD_UTF8_BYTES - header.toByteArray(Charsets.UTF_8).size)
                .coerceAtLeast(MIN_BODY_UTF8_BYTES)
        val slices =
            splitOversizedBody(body, DEFAULT_MAX_CHARS)
                .map { slice -> truncateUtf8(slice, bodyByteBudget) }
                .filter(String::isNotBlank)
        if (slices.isEmpty()) return listOf(record)
        if (slices.size == 1) {
            return listOf(MemoryTextRecord(id = record.id, text = header + slices.single()))
        }
        usedIds.remove(record.id)
        var subIdx = 0
        return slices.map { slice ->
            var candidateId = "${record.id}$SUB_CHUNK_MARKER$subIdx"
            while (!usedIds.add(candidateId)) {
                subIdx++
                candidateId = "${record.id}$SUB_CHUNK_MARKER$subIdx"
            }
            subIdx++
            MemoryTextRecord(id = candidateId, text = header + slice)
        }
    }

    private fun classifyRecordType(id: String): String =
        when {
            id.startsWith("fact:") -> "fact"
            id.startsWith(LLM_SCENE_PREFIX) -> "scene_llm"
            id.startsWith(SCENE_PREFIX) -> "scene"
            id.startsWith("era-scene:") -> "era_scene"
            else -> "other"
        }

    @Suppress("ComplexCondition")
    private fun splitScene(
        scene: List<MacroDialogueTurn>,
        targetMinChars: Int,
        targetMaxChars: Int,
        overlapTurns: Int,
    ): List<List<MacroDialogueTurn>> {
        val chunks = mutableListOf<List<MacroDialogueTurn>>()
        var start = 0
        while (start < scene.size) {
            val chunk = mutableListOf<MacroDialogueTurn>()
            var chars = 0
            var cursor = start
            while (cursor < scene.size) {
                val length = turnText(scene[cursor]).length
                if (chunk.isNotEmpty() && chars + length > targetMaxChars &&
                    (chars >= targetMinChars || length > targetMaxChars)
                ) {
                    break
                }
                chunk += scene[cursor]
                chars += length
                cursor++
            }
            if (chunk.isEmpty()) cursor = start + 1
            chunks += chunk
            if (cursor >= scene.size) break
            start = maxOf(start + 1, cursor - overlapTurns)
        }
        return chunks
    }

    /** Splits an oversized single-turn body into surrogate-safe overlapping slices <= [maxChars]. */
    @Suppress("ComplexCondition")
    private fun splitOversizedBody(
        body: String,
        maxChars: Int,
    ): List<String> {
        if (body.length <= maxChars) return listOf(body)
        val slices = mutableListOf<String>()
        val overlap = minOf(OVERSIZED_CHAR_OVERLAP, maxChars / 4)
        var start = 0
        while (start < body.length) {
            var end = minOf(body.length, start + maxChars)
            if (end in (start + 1) until body.length &&
                Character.isHighSurrogate(body[end - 1]) &&
                Character.isLowSurrogate(body[end])
            ) {
                end = if (end - 1 > start) end - 1 else minOf(body.length, end + 1)
            }
            slices += body.substring(start, end)
            if (end >= body.length) break
            var nextStart = maxOf(start + 1, end - overlap)
            if (nextStart in 1 until body.length &&
                Character.isHighSurrogate(body[nextStart - 1]) &&
                Character.isLowSurrogate(body[nextStart])
            ) {
                nextStart = minOf(body.length, nextStart + 1)
            }
            start = nextStart
        }
        return slices
    }

    private fun compactSummary(scene: List<MacroDialogueTurn>): String {
        val picks =
            listOf(scene.first(), scene[scene.size / 2], scene.last())
                .distinctBy(MacroDialogueTurn::turnId)
        val joined =
            picks.joinToString(" / ") { turn ->
                val userPart = safeTake(singleLine(turn.userText), SUMMARY_PART_CHARS)
                val assistantPart = safeTake(singleLine(turn.assistantText), SUMMARY_PART_CHARS)
                "$userPart→$assistantPart"
            }
        return safeTake(joined, SUMMARY_MAX_CHARS)
    }

    private fun singleLine(text: String): String = text.replace('\r', ' ').replace('\n', ' ').trim()

    @Suppress("ReturnCount")
    private fun safeTake(
        text: String,
        maxChars: Int,
    ): String {
        if (text.length <= maxChars) return text
        if (maxChars <= 0) return ""
        val end =
            if (Character.isHighSurrogate(text[maxChars - 1]) && Character.isLowSurrogate(text[maxChars])) {
                maxChars - 1
            } else {
                maxChars
            }
        return text.substring(0, end)
    }

    private fun truncateUtf8(
        text: String,
        maxBytes: Int,
    ): String {
        var charIndex = 0
        var byteCount = 0
        while (charIndex < text.length) {
            val codePoint = Character.codePointAt(text, charIndex)
            val chars = Character.charCount(codePoint)
            val bytes = utf8ByteCount(codePoint)
            if (byteCount + bytes > maxBytes) {
                return text.substring(0, charIndex)
            }
            byteCount += bytes
            charIndex += chars
        }
        return text
    }

    private fun utf8ByteCount(codePoint: Int): Int =
        when {
            codePoint in SURROGATE_MIN..SURROGATE_MAX -> 1
            codePoint <= UTF8_ONE_BYTE_MAX -> 1
            codePoint <= UTF8_TWO_BYTE_MAX -> 2
            codePoint <= UTF8_THREE_BYTE_MAX -> 3
            else -> 4
        }

    private fun sceneGroupId(
        conversationId: String,
        scene: List<MacroDialogueTurn>,
    ): String {
        val identity = conversationId + "|" + scene.joinToString("|") { it.turnId }
        return MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(GROUP_HASH_CHARS)
    }

    private fun turnText(turn: MacroDialogueTurn): String = "User: ${turn.userText}\nAssistant: ${turn.assistantText}"

    private const val SCENE_TURNS = 6
    private const val DEFAULT_MIN_CHARS = 260
    private const val DEFAULT_MAX_CHARS = 380
    private const val DEFAULT_OVERLAP_TURNS = 1
    private const val OVERSIZED_CHAR_OVERLAP = 40
    private const val SUMMARY_MAX_CHARS = 80
    private const val SUMMARY_PART_CHARS = 12
    private const val MAX_RECORD_UTF8_BYTES = 30 * 1024
    private const val MIN_BODY_UTF8_BYTES = 256
    private const val GROUP_HASH_CHARS = 16
    private const val SCENE_PREFIX = "scene:"
    private const val LLM_SCENE_PREFIX = "scene:llm:"
    private const val SUB_CHUNK_MARKER = ":sub:"
    private const val SCENE_SUMMARY_PREFIX = "[剧情脉络] "
    private const val SCENE_FRAGMENT_SEPARATOR = "\n[片段] "
    private const val UTF8_ONE_BYTE_MAX = 0x7F
    private const val UTF8_TWO_BYTE_MAX = 0x7FF
    private const val UTF8_THREE_BYTE_MAX = 0xFFFF
    private const val SURROGATE_MIN = 0xD800
    private const val SURROGATE_MAX = 0xDFFF
}
