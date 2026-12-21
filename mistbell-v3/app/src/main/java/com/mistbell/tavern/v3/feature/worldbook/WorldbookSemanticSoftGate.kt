@file:Suppress(
    "MagicNumber",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.worldbook

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Soft semantic recall for worldbook entries that keyword activation did not hard-trigger.
 *
 * Entries that fit within one document budget keep a single vector keyed by `entry.id` for 100%
 * compatibility with existing disk caches. Oversized entries (> 2,048 UTF-8 bytes formatted) are
 * automatically split via [WorldbookEntryChunker] into overlapping slices (`entry.id::chunk:i`)
 * and scored by parent-entry MaxSim, removing the ~660-Chinese-char truncation blind spot.
 */
@Suppress("TooManyFunctions")
object WorldbookSemanticSoftGate {
    private data class CacheEntry(
        val bookId: String,
        val vector: List<Float>,
    )

    private data class PreparedEntry(
        val entry: WorldBookEntry,
        val chunks: List<WorldbookChunk>,
        val items: List<KeyedChunk>,
    )

    private data class KeyedChunk(
        val entry: WorldBookEntry,
        val title: String?,
        val chunk: WorldbookChunk,
        val diskRecordId: String,
        val contentHash: String,
        val cacheKey: String,
    )

    private data class ScoredEntry(
        val entry: WorldBookEntry,
        val score: Double,
        val chunks: List<WorldbookChunk>,
        val bestChunkIndex: Int,
    )

    private data class VectorResolution(
        val vectors: Map<String, List<Float>>,
        val diskHits: Int,
        val embeddedCount: Int,
    )

    private data class FitOutcome(
        val selected: List<WorldBookEntry>,
        val excerptedCount: Int,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val WHITESPACE_REGEX = Regex("\\s+")

    @Suppress("LongParameterList")
    suspend fun select(
        candidates: List<WorldBookEntry>,
        queryVector: List<Float>,
        embedDocuments: suspend (List<String>) -> List<List<Float>>,
        remainingBudget: Int,
        minSimilarity: Double = DEFAULT_MIN_SIMILARITY,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
    ): List<WorldBookEntry> =
        selectWithTitles(
            candidates = candidates,
            queryVector = queryVector,
            embedDocuments = { texts, _ -> embedDocuments(texts) },
            remainingBudget = remainingBudget,
            minSimilarity = minSimilarity,
            maxEntries = maxEntries,
            cacheNamespace = "untitled",
        )

    @Suppress("LongParameterList")
    suspend fun selectWithTitles(
        candidates: List<WorldBookEntry>,
        queryVector: List<Float>,
        embedDocuments: suspend (texts: List<String>, titles: List<String?>) -> List<List<Float>>,
        remainingBudget: Int,
        minSimilarity: Double = DEFAULT_MIN_SIMILARITY,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        cacheNamespace: String = "",
        diskCacheDir: File? = null,
        embedBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
        chunkConfig: WorldbookChunkConfig = WorldbookChunkConfig(),
        allowExcerptOnBudgetOverflow: Boolean = true,
        entryScoreBoost: (WorldBookEntry) -> Double = { 0.0 },
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): List<WorldBookEntry> {
        val eligible = eligible(candidates)
        val queryNorm = norm(queryVector)
        val invalidQuery = queryVector.isEmpty() || !queryNorm.isFinite() || queryNorm == 0.0
        val invalidBudget = remainingBudget <= 0 || maxEntries <= 0
        if (eligible.isEmpty() || invalidQuery || invalidBudget) return emptyList()

        val startedAt = System.nanoTime()
        val dimensions = queryVector.size
        val prepared = prepareEntries(eligible, cacheNamespace, dimensions, chunkConfig)
        val allItems = prepared.flatMap(PreparedEntry::items)
        if (allItems.isEmpty()) return emptyList()

        val resolution =
            ensureVectors(
                items = allItems,
                embedDocuments = embedDocuments,
                cacheNamespace = cacheNamespace,
                dimensions = dimensions,
                diskCacheDir = diskCacheDir,
                embedBatchSize = embedBatchSize.coerceAtLeast(1),
            ) ?: return emptyList()

        val (ranked, maxObservedScore) =
            rankEntries(prepared, resolution.vectors, queryVector, queryNorm, minSimilarity, entryScoreBoost)
        val fit = fitBudget(ranked, remainingBudget, maxEntries, allowExcerptOnBudgetOverflow)
        val elapsedMs = ((System.nanoTime() - startedAt) / NANOS_PER_MILLI).coerceAtLeast(0L)
        val multiChunkEntries = prepared.count { it.chunks.size > 1 }
        runCatching {
            onDiagnostic(
                "worldbook.soft_gate.completed",
                "candidates=${prepared.size}; multiChunkEntries=$multiChunkEntries; chunks=${allItems.size}; " +
                    "diskHits=${resolution.diskHits}; embedded=${resolution.embeddedCount}; " +
                    "matched=${ranked.size}; selected=${fit.selected.size}; " +
                    "topScore=${"%.3f".format(Locale.ROOT, maxObservedScore.coerceAtLeast(0.0))}; " +
                    "excerpted=${fit.excerptedCount}; elapsedMs=$elapsedMs",
            )
        }
        return fit.selected
    }

    /**
     * Derives a single-line retrieval title for [entry]:
     * 1. `entry.comment` (SillyTavern lorebook entry label)
     * 2. Top 3 non-blank `entry.keys` joined by `" / "`
     * 3. First non-blank line of `entry.content` (bounded to 48 chars)
     */
    fun titleFor(entry: WorldBookEntry): String? {
        sanitizeTitle(entry.comment, MAX_TITLE_CHARS)?.let { return it }
        val keysTitle = entry.keys.asSequence().map(String::trim).filter(String::isNotEmpty).take(3).joinToString(" / ")
        sanitizeTitle(keysTitle, MAX_TITLE_CHARS)?.let { return it }
        val firstLine = entry.content.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty()
        return sanitizeTitle(firstLine, MAX_CONTENT_FALLBACK_TITLE_CHARS)
    }

    /** Evicts all in-memory cached embeddings (including multi-chunk slices) belonging to [bookId]. */
    fun invalidateBook(bookId: String) {
        if (bookId.isBlank()) return
        val keysToRemove = cache.entries.filter { it.value.bookId == bookId }.map { it.key }
        keysToRemove.forEach(cache::remove)
    }

    internal fun clearCache() {
        cache.clear()
    }

    private fun eligible(candidates: List<WorldBookEntry>): List<WorldBookEntry> =
        candidates.filter { entry ->
            !entry.disable && !entry.constant && entry.probability > 0.0 && entry.content.isNotBlank()
        }

    private fun prepareEntries(
        eligible: List<WorldBookEntry>,
        cacheNamespace: String,
        dimensions: Int,
        chunkConfig: WorldbookChunkConfig,
    ): List<PreparedEntry> =
        eligible.mapNotNull { entry ->
            val title = titleFor(entry)
            val chunks = WorldbookEntryChunker.chunk(entry.content, title, chunkConfig)
            if (chunks.isEmpty()) {
                null
            } else {
                val items =
                    chunks.map { chunk ->
                        val diskRecordId = diskRecordIdFor(entry.id, chunk)
                        val hash = contentHashFor(title, entry.content, chunk)
                        val key = cacheKey(entry.bookId, diskRecordId, hash, cacheNamespace, dimensions)
                        KeyedChunk(
                            entry = entry,
                            title = title,
                            chunk = chunk,
                            diskRecordId = diskRecordId,
                            contentHash = hash,
                            cacheKey = key,
                        )
                    }
                PreparedEntry(entry = entry, chunks = chunks, items = items)
            }
        }

    @Suppress("LongParameterList")
    private fun rankEntries(
        prepared: List<PreparedEntry>,
        vectors: Map<String, List<Float>>,
        queryVector: List<Float>,
        queryNorm: Double,
        minSimilarity: Double,
        entryScoreBoost: (WorldBookEntry) -> Double,
    ): Pair<List<ScoredEntry>, Double> {
        var maxObservedScore = Double.NEGATIVE_INFINITY
        val scored =
            prepared.mapNotNull { candidate ->
                var bestScore = Double.NEGATIVE_INFINITY
                var bestChunkIdx = 0
                for (item in candidate.items) {
                    val vector = vectors[item.cacheKey] ?: continue
                    val score = cosine(queryVector, vector, queryNorm)
                    if (score > bestScore) {
                        bestScore = score
                        bestChunkIdx = item.chunk.chunkIndex
                    }
                }
                if (bestScore > maxObservedScore) {
                    maxObservedScore = bestScore
                }
                val boost =
                    if (bestScore >= MIN_BASE_SIMILARITY_FOR_BOOST) {
                        entryScoreBoost(candidate.entry)
                            .takeIf(Double::isFinite)
                            ?.coerceIn(0.0, MAX_ENTRY_SCORE_BOOST)
                            ?: 0.0
                    } else {
                        0.0
                    }
                val adjustedScore = (bestScore + boost).coerceAtMost(1.0)
                if (adjustedScore < minSimilarity) {
                    null
                } else {
                    ScoredEntry(
                        entry = candidate.entry,
                        score = adjustedScore,
                        chunks = candidate.chunks,
                        bestChunkIndex = bestChunkIdx,
                    )
                }
            }.sortedWith(compareByDescending<ScoredEntry> { it.score }.thenBy { it.entry.id })
        return scored to maxObservedScore
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "NestedBlockDepth")
    private suspend fun ensureVectors(
        items: List<KeyedChunk>,
        embedDocuments: suspend (texts: List<String>, titles: List<String?>) -> List<List<Float>>,
        cacheNamespace: String,
        dimensions: Int,
        diskCacheDir: File?,
        embedBatchSize: Int,
    ): VectorResolution? {
        val resolved = HashMap<String, List<Float>>(items.size)
        val missingInMemory = mutableListOf<KeyedChunk>()
        val seenMissing = HashSet<String>()
        for (item in items) {
            val cached = cache[item.cacheKey]
            if (cached != null) {
                resolved[item.cacheKey] = cached.vector
            } else if (seenMissing.add(item.cacheKey)) {
                missingInMemory += item
            }
        }
        var diskHits = 0

        if (missingInMemory.isNotEmpty() && diskCacheDir != null) {
            val byBook = missingInMemory.filter { it.entry.bookId.isNotBlank() }.groupBy { it.entry.bookId }
            if (byBook.isNotEmpty()) {
                val loaded = loadFromDiskCache(byBook, diskCacheDir, cacheNamespace, dimensions)
                diskHits = loaded.size
                resolved.putAll(loaded)
            }
        }

        for (item in missingInMemory) {
            if (item.cacheKey !in resolved) {
                cache[item.cacheKey]?.let { resolved[item.cacheKey] = it.vector }
            }
        }

        val stillMissing = missingInMemory.filter { item -> item.cacheKey !in resolved }
        if (stillMissing.isNotEmpty()) {
            val embedded =
                embedAndPersistMissing(
                    stillMissing = stillMissing,
                    embedDocuments = embedDocuments,
                    cacheNamespace = cacheNamespace,
                    dimensions = dimensions,
                    diskCacheDir = diskCacheDir,
                    embedBatchSize = embedBatchSize,
                ) ?: return null
            resolved.putAll(embedded)
        }

        return VectorResolution(
            vectors = resolved,
            diskHits = diskHits,
            embeddedCount = stillMissing.size,
        )
    }

    private suspend fun loadFromDiskCache(
        byBook: Map<String, List<KeyedChunk>>,
        diskCacheDir: File,
        cacheNamespace: String,
        dimensions: Int,
    ): Map<String, List<Float>> =
        withContext(Dispatchers.IO) {
            val hits = HashMap<String, List<Float>>()
            for ((bookId, bookItems) in byBook) {
                val diskEntries = WorldbookVectorDiskCache.load(diskCacheDir, bookId, cacheNamespace, dimensions)
                if (diskEntries.isEmpty()) continue
                for (item in bookItems) {
                    val hit = diskEntries[item.diskRecordId] ?: continue
                    if (hit.entryHash == item.contentHash && hit.vector.size == dimensions) {
                        putMemoryCache(item.cacheKey, bookId, hit.vector)
                        hits[item.cacheKey] = hit.vector
                    }
                }
            }
            hits
        }

    @Suppress("LongParameterList", "NestedBlockDepth")
    private suspend fun embedAndPersistMissing(
        stillMissing: List<KeyedChunk>,
        embedDocuments: suspend (texts: List<String>, titles: List<String?>) -> List<List<Float>>,
        cacheNamespace: String,
        dimensions: Int,
        diskCacheDir: File?,
        embedBatchSize: Int,
    ): Map<String, List<Float>>? {
        val orderedForBatching =
            if (stillMissing.size > embedBatchSize) {
                stillMissing.sortedWith(compareBy<KeyedChunk> { it.chunk.text.length }.thenBy { it.diskRecordId })
            } else {
                stillMissing
            }
        val computed = HashMap<String, List<Float>>(stillMissing.size)
        val newlyComputedByBook = LinkedHashMap<String, MutableList<CachedWorldbookVector>>()
        for (batch in orderedForBatching.chunked(embedBatchSize)) {
            val vectors = embedDocuments(batch.map { it.chunk.text }, batch.map { it.title })
            if (vectors.size != batch.size) return null
            batch.forEachIndexed { index, item ->
                val vectorCopy = vectors[index].toFloatArray().asList()
                val validVector = vectorCopy.size == dimensions && norm(vectorCopy).let { it.isFinite() && it > 0.0 }
                if (validVector) {
                    putMemoryCache(item.cacheKey, item.entry.bookId, vectorCopy)
                    computed[item.cacheKey] = vectorCopy
                    if (diskCacheDir != null && item.entry.bookId.isNotBlank() && item.diskRecordId.isNotBlank()) {
                        newlyComputedByBook
                            .getOrPut(item.entry.bookId) { mutableListOf() }
                            .add(CachedWorldbookVector(item.diskRecordId, item.contentHash, vectorCopy))
                    }
                }
            }
        }
        if (diskCacheDir != null && newlyComputedByBook.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                for ((bookId, bookUpdates) in newlyComputedByBook) {
                    WorldbookVectorDiskCache.save(
                        cacheDirectory = diskCacheDir,
                        bookId = bookId,
                        cacheNamespace = cacheNamespace,
                        dimensions = dimensions,
                        updates = bookUpdates,
                    )
                }
            }
        }
        return computed
    }

    private fun putMemoryCache(
        key: String,
        bookId: String,
        vector: List<Float>,
    ) {
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        cache[key] = CacheEntry(bookId, vector)
    }

    private fun fitBudget(
        ranked: List<ScoredEntry>,
        remainingBudget: Int,
        maxEntries: Int,
        allowExcerptOnBudgetOverflow: Boolean,
    ): FitOutcome {
        val selected = mutableListOf<WorldBookEntry>()
        var used = 0
        var excerpted = 0
        for (candidate in ranked) {
            if (selected.size >= maxEntries) break
            val available = remainingBudget - used
            val fullLength = candidate.entry.content.length
            if (fullLength <= available) {
                selected += candidate.entry
                used += fullLength
            } else if (allowExcerptOnBudgetOverflow &&
                candidate.chunks.size > 1 &&
                available >= WorldbookEntryChunker.MIN_EXCERPT_CHARS
            ) {
                val excerpt =
                    WorldbookEntryChunker.buildFocusedExcerpt(
                        content = candidate.entry.content,
                        chunks = candidate.chunks,
                        bestChunkIndex = candidate.bestChunkIndex,
                        maxChars = available,
                    )
                if (!excerpt.isNullOrBlank() && excerpt.length <= available) {
                    selected += candidate.entry.copy(content = excerpt)
                    used += excerpt.length
                    excerpted++
                }
            }
        }
        return FitOutcome(selected = selected, excerptedCount = excerpted)
    }

    private fun diskRecordIdFor(
        entryId: String,
        chunk: WorldbookChunk,
    ): String =
        if (chunk.totalChunks == 1) {
            entryId
        } else {
            "$entryId$CHUNK_ID_MARKER${chunk.chunkIndex}"
        }

    private fun contentHashFor(
        title: String?,
        fullContent: String,
        chunk: WorldbookChunk,
    ): String =
        if (chunk.totalChunks == 1) {
            entryContentHash(title, fullContent)
        } else {
            chunkContentHash(title, chunk.text, chunk.chunkIndex, chunk.totalChunks)
        }

    private fun entryContentHash(
        title: String?,
        content: String,
    ): String {
        val payload = "${title.orEmpty()}\u0000$content"
        return sha256Hex(payload)
    }

    private fun chunkContentHash(
        title: String?,
        chunkText: String,
        chunkIndex: Int,
        totalChunks: Int,
    ): String {
        val payload = "chunk:v1\u0000$chunkIndex/$totalChunks\u0000${title.orEmpty()}\u0000$chunkText"
        return sha256Hex(payload)
    }

    private fun sha256Hex(payload: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun cacheKey(
        bookId: String,
        diskRecordId: String,
        contentHash: String,
        cacheNamespace: String,
        dimensions: Int,
    ): String = "$cacheNamespace|$dimensions|$bookId|$diskRecordId|$contentHash"

    private fun sanitizeTitle(
        raw: String,
        maxChars: Int,
    ): String? {
        val singleLine = raw.replace('\r', ' ').replace('\n', ' ').replace(WHITESPACE_REGEX, " ").trim()
        if (singleLine.isEmpty()) return null
        if (singleLine.length <= maxChars) return singleLine
        val end =
            if (Character.isHighSurrogate(singleLine[maxChars - 1]) && Character.isLowSurrogate(singleLine[maxChars])) {
                maxChars - 1
            } else {
                maxChars
            }
        return singleLine.substring(0, end).trim().takeIf(String::isNotEmpty)
    }

    private fun norm(vector: List<Float>): Double {
        var squared = 0.0
        for (value in vector) squared += value.toDouble() * value.toDouble()
        return sqrt(squared)
    }

    private fun cosine(
        left: List<Float>,
        right: List<Float>,
        leftNorm: Double,
    ): Double {
        if (left.size != right.size) return 0.0
        var dot = 0.0
        var rightSquared = 0.0
        for (index in left.indices) {
            val a = left[index].toDouble()
            val b = right[index].toDouble()
            dot += a * b
            rightSquared += b * b
        }
        val rightNorm = sqrt(rightSquared)
        return if (!dot.isFinite() || !rightNorm.isFinite() || rightNorm == 0.0) {
            0.0
        } else {
            (dot / (leftNorm * rightNorm)).coerceIn(-1.0, 1.0)
        }
    }

    private const val DEFAULT_MIN_SIMILARITY = 0.68
    private const val DEFAULT_MAX_ENTRIES = 3
    private const val DEFAULT_EMBED_BATCH_SIZE = 16
    private const val MAX_TITLE_CHARS = 64
    private const val MAX_CONTENT_FALLBACK_TITLE_CHARS = 48
    private const val MAX_CACHE_ENTRIES = 4_096
    private const val NANOS_PER_MILLI = 1_000_000L
    private const val CHUNK_ID_MARKER = "::chunk:"
    private const val MIN_BASE_SIMILARITY_FOR_BOOST = 0.45
    private const val MAX_ENTRY_SCORE_BOOST = 0.12
}
