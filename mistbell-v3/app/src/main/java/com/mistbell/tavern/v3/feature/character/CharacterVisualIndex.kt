package com.mistbell.tavern.v3.feature.character

import android.content.Context
import com.mistbell.tavern.v3.core.memory.FloatVectorView
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Result of matching a dialogue turn / scene against a character's portrait gallery (1A). */
data class PortraitMatchResult(
    val selectedFileName: String?,
    val bestScore: Double,
    val changed: Boolean,
    val candidatesScored: Int,
    val elapsedMs: Long,
)

/** One ranked character card returned by cross-modal text-to-image search (1B). */
data class VisualCharacterMatch(
    val storedCard: StoredCharacterCard,
    val score: Double,
    val matchedArtFileName: String? = null,
    val matchedByText: Boolean = false,
)

/**
 * Local multimodal visual index for character artwork (avatar, standing portrait, and expression
 * variants) backed by a V3 int8 disk cache under `noBackupFilesDir/character-visual-vectors`.
 *
 * Powers both:
 * - **1A**: Zero-tag expression portrait auto-switching during chat turns & replies.
 * - **1B**: Cross-modal text-to-image search across the character card library.
 */
@Suppress("TooManyFunctions")
object CharacterVisualIndex {
    const val CACHE_SUBDIR = "character-visual-vectors"
    private const val MAX_MEMORY_ENTRIES = 512
    private const val MAX_DISK_ENTRIES = 1_024
    private const val MAX_CACHE_FILE_BYTES = 8L * 1024L * 1024L
    private const val DEFAULT_EMBED_BATCH_SIZE = 8
    private const val NAMESPACE_HASH_CHARS = 12
    private const val NANOS_PER_MILLI = 1_000_000L
    private const val FILE_PREFIX = "char-vis-"
    private const val FILE_SUFFIX = ".bin"
    private const val BYTE_MASK = 0xff

    /** Hysteresis margin prevents flickering when two expressions have nearly equal similarity. */
    const val DEFAULT_SWITCH_HYSTERESIS = 0.025
    const val DEFAULT_MIN_PORTRAIT_SIMILARITY = 0.22
    const val DEFAULT_MIN_VISUAL_SEARCH_SCORE = 0.20

    private val CONTENT_ADDRESSED_HASH_PREFIX = Regex("^([0-9a-f]{64})-.+")

    private data class PreparedArt(
        val fileName: String,
        val bytesHash: String,
        val cacheKey: String,
    )

    private val memoryCache = ConcurrentHashMap<String, List<Float>>()
    private val diskLock = Any()

    fun defaultCacheDir(context: Context): File {
        val appContext = context.applicationContext
        return File(appContext.noBackupFilesDir ?: appContext.cacheDir, CACHE_SUBDIR)
    }

    internal fun clearCache() {
        memoryCache.clear()
    }

    /**
     * Picks the visually best-matching portrait from [card]'s base portrait + expression gallery
     * for [dialogueContext]. Returns immediately with zero vision work when no expressions exist.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    suspend fun matchBestPortrait(
        card: CharacterCard,
        dialogueContext: String,
        currentPortraitFileName: String?,
        loadArtBytes: (fileName: String) -> ByteArray?,
        embedQuery: suspend (String) -> List<Float>,
        embedImages: suspend (List<ByteArray>) -> List<List<Float>>,
        cacheNamespace: String = "default",
        diskCacheDir: File? = null,
        embedBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
        minSimilarity: Double = DEFAULT_MIN_PORTRAIT_SIMILARITY,
        switchHysteresis: Double = DEFAULT_SWITCH_HYSTERESIS,
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): PortraitMatchResult {
        val candidates =
            buildList {
                card.portraitFileName?.takeIf(String::isNotBlank)?.let(::add)
                card.expressionPortraitFileNames.filter(String::isNotBlank).forEach(::add)
            }.distinct()
        val fallback = currentPortraitFileName ?: card.portraitFileName
        if (candidates.size <= 1 || dialogueContext.isBlank()) {
            return PortraitMatchResult(
                selectedFileName = fallback,
                bestScore = 0.0,
                changed = false,
                candidatesScored = candidates.size,
                elapsedMs = 0L,
            )
        }

        val startedAt = System.nanoTime()
        val queryVector = embedQuery(dialogueContext.trim())
        val queryNorm = norm(queryVector)
        if (queryVector.isEmpty() || queryNorm == 0.0) {
            return PortraitMatchResult(fallback, 0.0, changed = false, candidatesScored = 0, elapsedMs = 0L)
        }

        val vectors =
            ensureArtVectors(
                fileNames = candidates,
                loadArtBytes = loadArtBytes,
                embedImages = embedImages,
                cacheNamespace = cacheNamespace,
                dimensions = queryVector.size,
                diskCacheDir = diskCacheDir,
                embedBatchSize = embedBatchSize.coerceAtLeast(1),
            )
        if (vectors.isEmpty()) {
            return PortraitMatchResult(fallback, 0.0, changed = false, candidatesScored = 0, elapsedMs = 0L)
        }

        var bestName: String? = null
        var bestScore = Double.NEGATIVE_INFINITY
        var currentScore = Double.NEGATIVE_INFINITY
        for (name in candidates) {
            val vec = vectors[name] ?: continue
            val score = cosine(queryVector, vec, queryNorm)
            if (name == currentPortraitFileName) currentScore = score
            if (score > bestScore) {
                bestScore = score
                bestName = name
            }
        }
        val elapsedMs = ((System.nanoTime() - startedAt) / NANOS_PER_MILLI).coerceAtLeast(0L)
        val shouldSwitch =
            bestName != null &&
                bestScore >= minSimilarity &&
                (
                    currentPortraitFileName == null ||
                        bestName == currentPortraitFileName ||
                        currentScore == Double.NEGATIVE_INFINITY ||
                        bestScore - currentScore >= switchHysteresis
                )
        val chosen = if (shouldSwitch) bestName else fallback
        val changed = chosen != null && chosen != currentPortraitFileName
        runCatching {
            onDiagnostic(
                "portrait.visual_match.completed",
                "candidates=${vectors.size}; bestScore=${"%.3f".format(Locale.ROOT, bestScore.coerceAtLeast(0.0))}; " +
                    "changed=$changed; elapsedMs=$elapsedMs",
            )
        }
        return PortraitMatchResult(
            selectedFileName = chosen,
            bestScore = if (bestScore.isFinite()) bestScore else 0.0,
            changed = changed,
            candidatesScored = vectors.size,
            elapsedMs = elapsedMs,
        )
    }

    /**
     * Ranks [cards] by cross-modal text-to-image cosine similarity across each card's portrait,
     * avatar, and expression gallery (MaxSim per card).
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    suspend fun searchCharactersByVisualQuery(
        cards: List<StoredCharacterCard>,
        query: String,
        loadArtBytes: (fileName: String) -> ByteArray?,
        embedQuery: suspend (String) -> List<Float>,
        embedImages: suspend (List<ByteArray>) -> List<List<Float>>,
        cacheNamespace: String = "default",
        diskCacheDir: File? = null,
        embedBatchSize: Int = DEFAULT_EMBED_BATCH_SIZE,
        minScore: Double = DEFAULT_MIN_VISUAL_SEARCH_SCORE,
        onDiagnostic: (String, String) -> Unit = { _, _ -> },
    ): List<VisualCharacterMatch> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || cards.isEmpty()) return emptyList()

        val startedAt = System.nanoTime()
        val queryVector = embedQuery(trimmed)
        val queryNorm = norm(queryVector)
        if (queryVector.isEmpty() || queryNorm == 0.0) return emptyList()

        val artByCardId =
            cards.associate { item ->
                val files =
                    buildList {
                        item.card.portraitFileName?.takeIf(String::isNotBlank)?.let(::add)
                        item.card.avatarFileName?.takeIf(String::isNotBlank)?.let(::add)
                        item.card.expressionPortraitFileNames.filter(String::isNotBlank).forEach(::add)
                    }.distinct()
                item.id to files
            }
        val allFileNames = artByCardId.values.flatten().distinct()
        val vectors =
            if (allFileNames.isEmpty()) {
                emptyMap()
            } else {
                ensureArtVectors(
                    fileNames = allFileNames,
                    loadArtBytes = loadArtBytes,
                    embedImages = embedImages,
                    cacheNamespace = cacheNamespace,
                    dimensions = queryVector.size,
                    diskCacheDir = diskCacheDir,
                    embedBatchSize = embedBatchSize.coerceAtLeast(1),
                )
            }
        val lowerQuery = trimmed.lowercase(Locale.ROOT)
        val matches =
            cards.mapNotNull { item ->
                val files = artByCardId[item.id].orEmpty()
                var bestFile: String? = null
                var bestScore = Double.NEGATIVE_INFINITY
                for (file in files) {
                    val vec = vectors[file] ?: continue
                    val score = cosine(queryVector, vec, queryNorm)
                    if (score > bestScore) {
                        bestScore = score
                        bestFile = file
                    }
                }
                val textMatched =
                    item.card.name.lowercase(Locale.ROOT).contains(lowerQuery) ||
                        item.card.tags.any { tag -> tag.lowercase(Locale.ROOT).contains(lowerQuery) }
                val visualMatched = bestFile != null && bestScore.isFinite() && bestScore >= minScore
                if (visualMatched || textMatched) {
                    VisualCharacterMatch(
                        storedCard = item,
                        score = if (visualMatched) bestScore else 0.0,
                        matchedArtFileName = if (visualMatched) bestFile else null,
                        matchedByText = textMatched,
                    )
                } else {
                    null
                }
            }.sortedWith(
                compareByDescending<VisualCharacterMatch> { it.score }
                    .thenByDescending { it.matchedByText }
                    .thenBy { it.storedCard.card.name },
            )

        val elapsedMs = ((System.nanoTime() - startedAt) / NANOS_PER_MILLI).coerceAtLeast(0L)
        runCatching {
            onDiagnostic(
                "character.visual_search.completed",
                "cards=${cards.size}; imagesIndexed=${vectors.size}; hits=${matches.size}; elapsedMs=$elapsedMs",
            )
        }
        return matches
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "LoopWithTooManyJumpStatements", "NestedBlockDepth")
    private suspend fun ensureArtVectors(
        fileNames: List<String>,
        loadArtBytes: (fileName: String) -> ByteArray?,
        embedImages: suspend (List<ByteArray>) -> List<List<Float>>,
        cacheNamespace: String,
        dimensions: Int,
        diskCacheDir: File?,
        embedBatchSize: Int,
    ): Map<String, List<Float>> {
        val prepared =
            withContext(Dispatchers.IO) {
                fileNames.mapNotNull { fileName ->
                    val hashFromName = CONTENT_ADDRESSED_HASH_PREFIX.matchEntire(fileName)?.groupValues?.get(1)
                    val digest =
                        hashFromName
                            ?: loadArtBytes(fileName)?.takeIf(ByteArray::isNotEmpty)?.let(::sha256Hex)
                            ?: return@mapNotNull null
                    val key = "$cacheNamespace|$dimensions|$fileName|$digest"
                    PreparedArt(fileName = fileName, bytesHash = digest, cacheKey = key)
                }
            }
        if (prepared.isEmpty()) return emptyMap()

        val resolvedByKey = HashMap<String, List<Float>>(prepared.size)
        val missingInMemory = mutableListOf<PreparedArt>()
        for (art in prepared) {
            val cached = memoryCache[art.cacheKey]
            if (cached != null) {
                resolvedByKey[art.cacheKey] = cached
            } else {
                missingInMemory += art
            }
        }

        if (missingInMemory.isNotEmpty() && diskCacheDir != null) {
            val diskHits =
                withContext(Dispatchers.IO) {
                    val diskMap = loadDiskCache(diskCacheDir, cacheNamespace, dimensions)
                    val hits = HashMap<String, List<Float>>()
                    for (art in missingInMemory) {
                        val hit = diskMap[art.fileName] ?: continue
                        if (hit.first == art.bytesHash && hit.second.size == dimensions) {
                            putMemoryCache(art.cacheKey, hit.second)
                            hits[art.cacheKey] = hit.second
                        }
                    }
                    hits
                }
            resolvedByKey.putAll(diskHits)
        }

        val stillMissing = missingInMemory.filter { it.cacheKey !in resolvedByKey }.distinctBy { it.cacheKey }
        if (stillMissing.isNotEmpty()) {
            val diskUpdates = mutableListOf<Triple<String, String, List<Float>>>()
            for (batch in stillMissing.chunked(embedBatchSize)) {
                val encodedPair =
                    withContext(Dispatchers.IO) {
                        batch.mapNotNull { art ->
                            val raw = loadArtBytes(art.fileName)?.takeIf(ByteArray::isNotEmpty) ?: return@mapNotNull null
                            val encoded = encodeCharacterArtForVision(raw) ?: raw
                            art to encoded
                        }
                    }
                if (encodedPair.isEmpty()) continue
                val vectors = embedImages(encodedPair.map { it.second })
                if (vectors.size != encodedPair.size) continue
                encodedPair.forEachIndexed { idx, (art, _) ->
                    val vectorCopy = vectors[idx].toFloatArray().asList()
                    if (vectorCopy.size == dimensions && vectorCopy.all(Float::isFinite)) {
                        putMemoryCache(art.cacheKey, vectorCopy)
                        resolvedByKey[art.cacheKey] = vectorCopy
                        diskUpdates += Triple(art.fileName, art.bytesHash, vectorCopy)
                    }
                }
            }
            if (diskCacheDir != null && diskUpdates.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    saveDiskCache(diskCacheDir, cacheNamespace, dimensions, diskUpdates)
                }
            }
        }

        val resolved = LinkedHashMap<String, List<Float>>(prepared.size)
        for (art in prepared) {
            resolvedByKey[art.cacheKey]?.let { resolved[art.fileName] = it }
        }
        return resolved
    }

    private fun putMemoryCache(
        key: String,
        vector: List<Float>,
    ) {
        if (memoryCache.size >= MAX_MEMORY_ENTRIES) {
            memoryCache.clear()
        }
        memoryCache[key] = vector
    }

    @Suppress("LoopWithTooManyJumpStatements", "ReturnCount")
    private fun loadDiskCache(
        cacheDir: File,
        cacheNamespace: String,
        dimensions: Int,
    ): Map<String, Pair<String, List<Float>>> {
        val file = cacheFile(cacheDir, cacheNamespace, dimensions)
        synchronized(diskLock) {
            if (!file.isFile) return emptyMap()
            val length = file.length()
            if (length <= 0L || length > MAX_CACHE_FILE_BYTES) {
                runCatching { file.delete() }
                return emptyMap()
            }
            val expectedModelId = snapshotModelId(cacheNamespace, dimensions)
            val snapshot =
                runCatching { VectorSnapshotCodec.decode(file.readBytes()) }.getOrElse {
                    runCatching { file.delete() }
                    return emptyMap()
                }
            if (snapshot.modelId != expectedModelId || snapshot.dimensions != dimensions) {
                runCatching { file.delete() }
                return emptyMap()
            }
            val result = HashMap<String, Pair<String, List<Float>>>(snapshot.records.size)
            val scratch = FloatArray(dimensions)
            for (record in snapshot.records) {
                val values = record.values
                if (values.size != dimensions) continue
                if (values is FloatVectorView) {
                    values.fillInto(scratch)
                } else {
                    for (i in 0 until dimensions) scratch[i] = values[i]
                }
                if (scratch.any { !it.isFinite() }) continue
                result[record.id] = record.sourceTextSha256 to scratch.copyOf().asList()
            }
            return result
        }
    }

    private fun saveDiskCache(
        cacheDir: File,
        cacheNamespace: String,
        dimensions: Int,
        updates: List<Triple<String, String, List<Float>>>,
    ) {
        val file = cacheFile(cacheDir, cacheNamespace, dimensions)
        val modelId = snapshotModelId(cacheNamespace, dimensions)
        synchronized(diskLock) {
            runCatching {
                val merged = LinkedHashMap<String, StoredVector>()
                if (file.isFile && file.length() in 1L..MAX_CACHE_FILE_BYTES) {
                    runCatching { VectorSnapshotCodec.decode(file.readBytes()) }
                        .getOrNull()
                        ?.takeIf { it.modelId == modelId && it.dimensions == dimensions }
                        ?.records
                        ?.forEach { existing -> merged[existing.id] = existing }
                }
                val now = System.currentTimeMillis().coerceAtLeast(0L)
                for ((fileName, bytesHash, vector) in updates) {
                    if (fileName.isBlank() || vector.size != dimensions) continue
                    merged[fileName] =
                        StoredVector(
                            id = fileName,
                            sourceTextSha256 = bytesHash,
                            createdAtEpochMillis = now,
                            values = vector.toFloatArray().asList(),
                        )
                }
                if (merged.isEmpty()) return@runCatching
                val bounded =
                    merged.values
                        .sortedByDescending(StoredVector::createdAtEpochMillis)
                        .take(MAX_DISK_ENTRIES)
                        .sortedBy(StoredVector::id)
                val snapshot = VectorSnapshot(modelId = modelId, dimensions = dimensions, records = bounded)
                IncrementalVectorIndexPolicy.writeSnapshotAtomically(snapshot, file)
            }
        }
    }

    private fun cacheFile(
        cacheDir: File,
        cacheNamespace: String,
        dimensions: Int,
    ): File {
        val hash = sha256Hex("$cacheNamespace|$dimensions".toByteArray(Charsets.UTF_8)).take(NAMESPACE_HASH_CHARS)
        return File(cacheDir, "$FILE_PREFIX$hash$FILE_SUFFIX")
    }

    private fun snapshotModelId(
        cacheNamespace: String,
        dimensions: Int,
    ): String = "char-vis:$cacheNamespace|dims=$dimensions"

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and BYTE_MASK) }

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
        return if (rightNorm == 0.0) 0.0 else (dot / (leftNorm * rightNorm)).coerceIn(-1.0, 1.0)
    }
}
