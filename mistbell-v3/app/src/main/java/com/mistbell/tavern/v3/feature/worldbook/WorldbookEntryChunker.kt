package com.mistbell.tavern.v3.feature.worldbook

/**
 * Configuration for splitting oversized worldbook entries into EmbeddingGemma 2-safe chunks.
 *
 * Defaults align with `EmbeddingGemma2TextPolicy` (`MAX_SAFE_FORMATTED_INPUT_BYTES = 2048`,
 * `MAX_EMBED_CHARS = 2000`) while keeping each multi-chunk slice around 1,536 UTF-8 bytes
 * (~512 Chinese chars) so it stays inside the SM8650 512-token NPU bucket with zero truncation.
 */
data class WorldbookChunkConfig(
    val maxFormattedBytes: Int = DEFAULT_MAX_FORMATTED_BYTES,
    val maxEmbedChars: Int = DEFAULT_MAX_EMBED_CHARS,
    val targetChunkBytes: Int = DEFAULT_TARGET_CHUNK_BYTES,
    val overlapBytes: Int = DEFAULT_OVERLAP_BYTES,
    val maxChunksPerEntry: Int = DEFAULT_MAX_CHUNKS_PER_ENTRY,
) {
    init {
        require(maxFormattedBytes >= MIN_FORMATTED_BYTES) { "Max formatted bytes is too small." }
        require(maxEmbedChars >= MIN_CHUNK_CHARS) { "Max embed chars is too small." }
        require(targetChunkBytes >= MIN_CHUNK_UTF8_BYTES) { "Target chunk bytes is too small." }
        require(overlapBytes >= 0) { "Chunk overlap bytes must not be negative." }
        require(maxChunksPerEntry >= 1) { "Max chunks per entry must be positive." }
    }

    companion object {
        const val DEFAULT_MAX_FORMATTED_BYTES = 2_048
        const val DEFAULT_MAX_EMBED_CHARS = 2_000
        const val DEFAULT_TARGET_CHUNK_BYTES = 1_536
        const val DEFAULT_OVERLAP_BYTES = 240
        const val DEFAULT_MAX_CHUNKS_PER_ENTRY = 16
        private const val MIN_FORMATTED_BYTES = 384
        internal const val MIN_CHUNK_UTF8_BYTES = 128
        internal const val MIN_CHUNK_CHARS = 64
    }
}

/** One retrievable slice of a worldbook entry; offsets are relative to `entry.content.trim()`. */
data class WorldbookChunk(
    val chunkIndex: Int,
    val totalChunks: Int,
    val text: String,
    val startCharIndex: Int,
    val endCharIndex: Int,
)

/**
 * Deterministic, boundary-aware chunker for oversized worldbook entries.
 *
 * Entries that fit within one formatted document pass return a single chunk unchanged, keeping
 * 100% cache compatibility with existing single-vector disk caches. Only entries that would be
 * truncated by the 2,048-byte document budget are split into overlapping semantic slices.
 */
@Suppress("TooManyFunctions")
object WorldbookEntryChunker {
    const val MIN_EXCERPT_CHARS = 160
    private const val MIN_EXCERPT_BODY_CHARS = 60
    private const val SAFETY_MARGIN_BYTES = 16
    private const val FIXED_DOCUMENT_OVERHEAD_BYTES = 16 // "title: " (7) + " | text: " (9)
    private const val MIN_TITLE_BUDGET_BYTES = 16
    private const val MIN_SPLIT_RATIO_NUM = 55
    private const val MIN_SPLIT_RATIO_DEN = 100
    private const val OVERLAP_BUDGET_DIVISOR = 3
    private const val UTF8_ONE_BYTE_MAX = 0x7F
    private const val UTF8_TWO_BYTE_MAX = 0x7FF
    private const val UTF8_THREE_BYTE_MAX = 0xFFFF
    private const val SURROGATE_MIN = 0xD800
    private const val SURROGATE_MAX = 0xDFFF
    private const val UTF8_ONE_BYTE = 1
    private const val UTF8_TWO_BYTES = 2
    private const val UTF8_THREE_BYTES = 3
    private const val UTF8_FOUR_BYTES = 4
    private const val EXCERPT_PREFIX_START = "[节选] "
    private const val EXCERPT_PREFIX_CLIPPED = "[节选] …"
    private const val EXCERPT_SUFFIX_CLIPPED = "…"

    private data class DocumentPrefixMetrics(
        val byteLength: Int,
        val charLength: Int,
    )

    private data class RawSpan(
        val start: Int,
        val end: Int,
        val text: String,
    )

    @Suppress("ReturnCount")
    fun chunk(
        content: String,
        title: String? = null,
        config: WorldbookChunkConfig = WorldbookChunkConfig(),
    ): List<WorldbookChunk> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return emptyList()

        val prefix = documentPrefixMetrics(title, config.maxFormattedBytes, config.maxEmbedChars)
        val exactMaxBytes =
            (config.maxFormattedBytes - prefix.byteLength)
                .coerceAtLeast(WorldbookChunkConfig.MIN_CHUNK_UTF8_BYTES)
        val exactMaxChars =
            minOf(config.maxEmbedChars, config.maxFormattedBytes - prefix.charLength)
                .coerceAtLeast(WorldbookChunkConfig.MIN_CHUNK_CHARS)

        if (utf8ByteLength(trimmed) <= exactMaxBytes && trimmed.length <= exactMaxChars) {
            return listOf(
                WorldbookChunk(
                    chunkIndex = 0,
                    totalChunks = 1,
                    text = trimmed,
                    startCharIndex = 0,
                    endCharIndex = trimmed.length,
                ),
            )
        }

        val chunkMaxBytes =
            minOf(exactMaxBytes - SAFETY_MARGIN_BYTES, config.targetChunkBytes)
                .coerceAtLeast(WorldbookChunkConfig.MIN_CHUNK_UTF8_BYTES)
        val chunkMaxChars =
            minOf(exactMaxChars - SAFETY_MARGIN_BYTES, chunkMaxBytes)
                .coerceAtLeast(WorldbookChunkConfig.MIN_CHUNK_CHARS)
        val effectiveOverlapBytes = config.overlapBytes.coerceIn(0, chunkMaxBytes / OVERLAP_BUDGET_DIVISOR)

        val spans = splitIntoSpans(trimmed, chunkMaxBytes, chunkMaxChars, effectiveOverlapBytes, config.maxChunksPerEntry)
        val total = spans.size
        return spans.mapIndexed { index, span ->
            WorldbookChunk(
                chunkIndex = index,
                totalChunks = total,
                text = span.text,
                startCharIndex = span.start,
                endCharIndex = span.end,
            )
        }
    }

    /**
     * Builds a budget-compliant excerpt centered on [bestChunkIndex] when a multi-chunk entry
     * matches semantically but its full content exceeds the remaining worldbook character budget.
     */
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
    fun buildFocusedExcerpt(
        content: String,
        chunks: List<WorldbookChunk>,
        bestChunkIndex: Int,
        maxChars: Int,
    ): String? {
        if (maxChars < MIN_EXCERPT_CHARS) return null
        val trimmed = content.trim()
        val best = chunks.getOrNull(bestChunkIndex) ?: return null
        if (trimmed.isEmpty()) return null

        var leftIdx = bestChunkIndex
        var rightIdx = bestChunkIndex
        var winStart = best.startCharIndex.coerceIn(0, trimmed.length)
        var winEnd = best.endCharIndex.coerceIn(winStart, trimmed.length)

        var expandRight = true
        while (leftIdx > 0 || rightIdx < chunks.lastIndex) {
            val tryRight = (expandRight && rightIdx < chunks.lastIndex) || leftIdx == 0
            val candidateLeft = if (tryRight) leftIdx else leftIdx - 1
            val candidateRight = if (tryRight) rightIdx + 1 else rightIdx
            val candidateStart = chunks[candidateLeft].startCharIndex.coerceIn(0, trimmed.length)
            val candidateEnd = chunks[candidateRight].endCharIndex.coerceIn(candidateStart, trimmed.length)
            if (framedLength(candidateStart, candidateEnd, trimmed.length) <= maxChars) {
                leftIdx = candidateLeft
                rightIdx = candidateRight
                winStart = candidateStart
                winEnd = candidateEnd
                expandRight = !expandRight
            } else if (tryRight && leftIdx > 0) {
                expandRight = false
                val altStart = chunks[leftIdx - 1].startCharIndex.coerceIn(0, trimmed.length)
                if (framedLength(altStart, winEnd, trimmed.length) <= maxChars) {
                    leftIdx -= 1
                    winStart = altStart
                } else {
                    break
                }
            } else if (!tryRight && rightIdx < chunks.lastIndex) {
                expandRight = true
                val altEnd = chunks[rightIdx + 1].endCharIndex.coerceIn(winStart, trimmed.length)
                if (framedLength(winStart, altEnd, trimmed.length) <= maxChars) {
                    rightIdx += 1
                    winEnd = altEnd
                } else {
                    break
                }
            } else {
                break
            }
        }

        val prefix = if (winStart > 0) EXCERPT_PREFIX_CLIPPED else EXCERPT_PREFIX_START
        val naturallyClippedEnd = winEnd < trimmed.length
        val initialSuffix = if (naturallyClippedEnd) EXCERPT_SUFFIX_CLIPPED else ""
        if (prefix.length + (winEnd - winStart) + initialSuffix.length <= maxChars) {
            val body = trimmed.substring(winStart, winEnd).trim()
            return if (body.isEmpty()) null else prefix + body + initialSuffix
        }

        val clippedSuffix = EXCERPT_SUFFIX_CLIPPED
        val bodyBudget = maxChars - prefix.length - clippedSuffix.length
        if (bodyBudget < MIN_EXCERPT_BODY_CHARS) return null
        val safeEnd = safeUtf16End(trimmed, minOf(winStart + bodyBudget, trimmed.length))
        val body = trimmed.substring(winStart, safeEnd).trimEnd()
        return if (body.isEmpty()) null else prefix + body + clippedSuffix
    }

    @Suppress("LoopWithTooManyJumpStatements")
    private fun splitIntoSpans(
        text: String,
        chunkMaxBytes: Int,
        chunkMaxChars: Int,
        overlapBytes: Int,
        maxChunks: Int,
    ): List<RawSpan> {
        val spans = mutableListOf<RawSpan>()
        var cursor = 0
        while (cursor < text.length && spans.size < maxChunks) {
            while (cursor < text.length && text[cursor].isWhitespace()) cursor++
            if (cursor >= text.length) break

            val hardEnd = advanceByBudget(text, cursor, chunkMaxBytes, chunkMaxChars)
            val isFinal = hardEnd >= text.length
            val splitEnd =
                if (isFinal) {
                    text.length
                } else {
                    val minSplit = computeMinSplit(text, cursor, hardEnd)
                    findBestSplitPoint(text, minSplit, hardEnd)
                }

            val trimmedEnd = trimTrailingWhitespaceIndex(text, cursor, splitEnd)
            if (trimmedEnd > cursor) {
                spans += RawSpan(cursor, trimmedEnd, text.substring(cursor, trimmedEnd))
            }
            if (isFinal || splitEnd >= text.length) break

            cursor = computeNextCursor(text, cursor, splitEnd, overlapBytes)
        }
        return spans
    }

    private fun computeMinSplit(
        text: String,
        cursor: Int,
        hardEnd: Int,
    ): Int {
        val rawMin = cursor + ((hardEnd - cursor) * MIN_SPLIT_RATIO_NUM / MIN_SPLIT_RATIO_DEN).coerceAtLeast(1)
        val clamped = rawMin.coerceAtMost(hardEnd)
        return if (clamped < hardEnd && Character.isLowSurrogate(text[clamped])) clamped + 1 else clamped
    }

    @Suppress("ReturnCount")
    private fun findBestSplitPoint(
        text: String,
        minSplit: Int,
        hardEnd: Int,
    ): Int {
        if (minSplit >= hardEnd) return hardEnd

        for (i in (hardEnd - 1) downTo (minSplit + 1)) {
            if (text[i] == '\n' && text[i - 1] == '\n') return i + 1
        }
        for (i in (hardEnd - 1) downTo minSplit) {
            if (text[i] == '\n') return i + 1
        }
        for (i in (hardEnd - 1) downTo minSplit) {
            if (isSentenceBoundary(text, i, hardEnd)) return i + 1
        }
        for (i in (hardEnd - 1) downTo minSplit) {
            if (isClauseOrSpaceBoundary(text[i])) return i + 1
        }
        return hardEnd
    }

    @Suppress("ComplexCondition", "ReturnCount")
    private fun isSentenceBoundary(
        text: String,
        index: Int,
        hardEnd: Int,
    ): Boolean {
        val ch = text[index]
        if (ch == '。' || ch == '！' || ch == '？' || ch == '；') return true
        if (ch == '.' || ch == '!' || ch == '?' || ch == ';') {
            return index + 1 >= hardEnd || text[index + 1].isWhitespace()
        }
        return false
    }

    private fun isClauseOrSpaceBoundary(ch: Char): Boolean = ch == '，' || ch == '、' || ch == '：' || ch.isWhitespace()

    private fun computeNextCursor(
        text: String,
        cursor: Int,
        splitEnd: Int,
        overlapBytes: Int,
    ): Int {
        val minNext = safeCodePointStart(text, cursor + ((splitEnd - cursor) / 2).coerceAtLeast(1), splitEnd)
        if (overlapBytes <= 0) return maxOf(splitEnd, minNext)

        val rawOverlapStart = walkBackByBytes(text, splitEnd, overlapBytes)
        val boundedStart = maxOf(rawOverlapStart, minNext)
        val snapped = snapForwardToCleanStart(text, boundedStart, splitEnd)
        return snapped.coerceIn(cursor + 1, splitEnd)
    }

    @Suppress("ComplexCondition", "ReturnCount")
    private fun snapForwardToCleanStart(
        text: String,
        start: Int,
        splitEnd: Int,
    ): Int {
        val maxSnap = start + (splitEnd - start) / 2
        if (maxSnap <= start) return start
        for (i in start until maxSnap) {
            val ch = text[i]
            if (ch == '\n' || ch == '。' || ch == '！' || ch == '？' || ch == '；') {
                return i + 1
            }
        }
        for (i in start until maxSnap) {
            if (text[i].isWhitespace()) return i + 1
        }
        return start
    }

    private fun walkBackByBytes(
        text: String,
        endIndex: Int,
        maxBytes: Int,
    ): Int {
        var pos = endIndex
        var bytes = 0
        while (pos > 0) {
            val codePoint = Character.codePointBefore(text, pos)
            val chars = Character.charCount(codePoint)
            val cpBytes = utf8ByteCount(codePoint)
            if (bytes + cpBytes > maxBytes) break
            bytes += cpBytes
            pos -= chars
        }
        return pos
    }

    private fun advanceByBudget(
        text: String,
        start: Int,
        maxBytes: Int,
        maxChars: Int,
    ): Int {
        var pos = start
        var bytes = 0
        val charLimit = minOf(text.length, start + maxChars)
        while (pos < charLimit) {
            val codePoint = Character.codePointAt(text, pos)
            val chars = Character.charCount(codePoint)
            val cpBytes = utf8ByteCount(codePoint)
            if (pos + chars > charLimit || bytes + cpBytes > maxBytes) {
                break
            }
            bytes += cpBytes
            pos += chars
        }
        if (pos == start && start < text.length) {
            pos += Character.charCount(Character.codePointAt(text, start))
        }
        return pos
    }

    private fun documentPrefixMetrics(
        title: String?,
        maxFormattedBytes: Int,
        maxEmbedChars: Int,
    ): DocumentPrefixMetrics {
        val rawTitle = title?.trim()?.takeIf(String::isNotEmpty) ?: "none"
        val titleByteBudget = ((maxFormattedBytes - FIXED_DOCUMENT_OVERHEAD_BYTES) / 2).coerceAtLeast(MIN_TITLE_BUDGET_BYTES)
        val safeTitleEnd = advanceByBudget(rawTitle, 0, titleByteBudget, maxEmbedChars)
        val safeTitle = rawTitle.substring(0, safeTitleEnd).ifBlank { "none" }
        val prefix = "title: $safeTitle | text: "
        return DocumentPrefixMetrics(
            byteLength = utf8ByteLength(prefix),
            charLength = prefix.length,
        )
    }

    private fun framedLength(
        start: Int,
        end: Int,
        totalLength: Int,
    ): Int {
        val prefixLen = if (start > 0) EXCERPT_PREFIX_CLIPPED.length else EXCERPT_PREFIX_START.length
        val suffixLen = if (end < totalLength) EXCERPT_SUFFIX_CLIPPED.length else 0
        return prefixLen + (end - start) + suffixLen
    }

    private fun trimTrailingWhitespaceIndex(
        text: String,
        start: Int,
        end: Int,
    ): Int {
        var pos = end
        while (pos > start && text[pos - 1].isWhitespace()) pos--
        return pos
    }

    private fun safeCodePointStart(
        text: String,
        index: Int,
        limit: Int,
    ): Int {
        val clamped = index.coerceIn(0, limit)
        return if (clamped < limit && Character.isLowSurrogate(text[clamped])) clamped + 1 else clamped
    }

    private fun safeUtf16End(
        text: String,
        end: Int,
    ): Int {
        if (end <= 0 || end >= text.length) return end.coerceIn(0, text.length)
        return if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end - 1 else end
    }

    internal fun utf8ByteLength(text: String): Int {
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            index += Character.charCount(codePoint)
            bytes += utf8ByteCount(codePoint)
        }
        return bytes
    }

    private fun utf8ByteCount(codePoint: Int): Int =
        when {
            codePoint in SURROGATE_MIN..SURROGATE_MAX -> UTF8_ONE_BYTE
            codePoint <= UTF8_ONE_BYTE_MAX -> UTF8_ONE_BYTE
            codePoint <= UTF8_TWO_BYTE_MAX -> UTF8_TWO_BYTES
            codePoint <= UTF8_THREE_BYTE_MAX -> UTF8_THREE_BYTES
            else -> UTF8_FOUR_BYTES
        }
}
