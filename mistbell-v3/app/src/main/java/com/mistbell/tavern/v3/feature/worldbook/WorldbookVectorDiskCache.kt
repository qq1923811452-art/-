@file:Suppress(
    "CyclomaticComplexMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.worldbook

import android.content.Context
import com.mistbell.tavern.v3.core.memory.FloatVectorView
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.StoredVector
import com.mistbell.tavern.v3.core.memory.VectorSnapshot
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCodec
import java.io.File
import java.security.MessageDigest

internal data class CachedWorldbookVector(
    val entryId: String,
    val entryHash: String,
    val vector: List<Float>,
)

/**
 * Disk-backed LRU cache of worldbook entry embeddings stored under `noBackupFilesDir/worldbook-vectors`.
 *
 * Files are partitioned by `(bookId, cacheNamespace, dimensions)` as `wb-<bookHash>-<nsHash>.bin`,
 * encoded with V3 columnar int8 quantization and SHA-256 integrity checks. Corrupt or incompatible
 * cache files are discarded safely so chat retrieval never fails because of disposable cache state.
 */
object WorldbookVectorDiskCache {
    const val CACHE_SUBDIR = "worldbook-vectors"
    const val MAX_CACHED_FILES = 16
    private const val MAX_ENTRIES_PER_BOOK = 8_192
    private const val MAX_CACHE_FILE_BYTES = 16L * 1024L * 1024L
    private const val BOOK_HASH_CHARS = 16
    private const val NAMESPACE_HASH_CHARS = 12
    private const val FILE_PREFIX = "wb-"
    private const val FILE_SUFFIX = ".bin"

    private val diskLock = Any()

    @Volatile
    private var registeredDefaultDir: File? = null

    fun defaultDirectory(context: Context): File {
        val appContext = context.applicationContext
        val dir = File(appContext.noBackupFilesDir ?: appContext.cacheDir, CACHE_SUBDIR)
        registeredDefaultDir = dir
        return dir
    }

    internal fun defaultDirectoryOrNull(worldbooksDirectory: File): File? {
        registeredDefaultDir?.let { return it }
        val appRoot = worldbooksDirectory.parentFile?.parentFile ?: return null
        val noBackup = File(appRoot, "no_backup/$CACHE_SUBDIR")
        if (noBackup.isDirectory) return noBackup
        val cache = File(appRoot, "cache/$CACHE_SUBDIR")
        return cache.takeIf(File::isDirectory)
    }

    @Suppress("ReturnCount")
    internal fun load(
        cacheDirectory: File,
        bookId: String,
        cacheNamespace: String,
        dimensions: Int,
    ): Map<String, CachedWorldbookVector> {
        if (bookId.isBlank() || dimensions <= 0) return emptyMap()
        val file = cacheFile(cacheDirectory, bookId, cacheNamespace, dimensions)
        synchronized(diskLock) {
            if (!file.isFile) return emptyMap()
            val length = file.length()
            if (length <= 0L || length > MAX_CACHE_FILE_BYTES) {
                runCatching { file.delete() }
                return emptyMap()
            }
            val expectedModelId = snapshotModelId(bookId, cacheNamespace, dimensions)
            val snapshot =
                runCatching { VectorSnapshotCodec.decode(file.readBytes()) }.getOrElse {
                    runCatching { file.delete() }
                    return emptyMap()
                }
            if (snapshot.modelId != expectedModelId || snapshot.dimensions != dimensions) {
                runCatching { file.delete() }
                return emptyMap()
            }
            // Refresh mtime for LRU ordering without touching the main conversation VectorSnapshotCache.
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            val result = HashMap<String, CachedWorldbookVector>(snapshot.records.size)
            val scratch = FloatArray(dimensions)
            for (record in snapshot.records) {
                val materialized = materializeFloats(record.values, scratch, dimensions) ?: continue
                result[record.id] =
                    CachedWorldbookVector(
                        entryId = record.id,
                        entryHash = record.sourceTextSha256,
                        vector = materialized,
                    )
            }
            return result
        }
    }

    internal fun save(
        cacheDirectory: File,
        bookId: String,
        cacheNamespace: String,
        dimensions: Int,
        updates: List<CachedWorldbookVector>,
        nowEpochMillis: Long = System.currentTimeMillis(),
    ) {
        if (bookId.isBlank() || dimensions <= 0 || updates.isEmpty()) return
        val file = cacheFile(cacheDirectory, bookId, cacheNamespace, dimensions)
        val modelId = snapshotModelId(bookId, cacheNamespace, dimensions)
        synchronized(diskLock) {
            runCatching {
                val mergedById = LinkedHashMap<String, StoredVector>()
                if (file.isFile && file.length() in 1L..MAX_CACHE_FILE_BYTES) {
                    runCatching { VectorSnapshotCodec.decode(file.readBytes()) }
                        .getOrNull()
                        ?.takeIf { it.modelId == modelId && it.dimensions == dimensions }
                        ?.records
                        ?.forEach { existing -> mergedById[existing.id] = existing }
                }
                val safeTimestamp = nowEpochMillis.coerceAtLeast(0L)
                for (update in updates) {
                    if (update.entryId.isBlank() || update.vector.size != dimensions) continue
                    if (update.vector.any { !it.isFinite() }) continue
                    mergedById[update.entryId] =
                        StoredVector(
                            id = update.entryId,
                            sourceTextSha256 = update.entryHash,
                            createdAtEpochMillis = safeTimestamp,
                            values = update.vector.toFloatArray().asList(),
                        )
                }
                if (mergedById.isEmpty()) return@runCatching
                val boundedRecords =
                    mergedById.values
                        .sortedByDescending(StoredVector::createdAtEpochMillis)
                        .take(MAX_ENTRIES_PER_BOOK)
                        .sortedBy(StoredVector::id)
                val snapshot =
                    VectorSnapshot(
                        modelId = modelId,
                        dimensions = dimensions,
                        records = boundedRecords,
                    )
                IncrementalVectorIndexPolicy.writeSnapshotAtomically(snapshot, file)
                pruneLruLocked(cacheDirectory, keepFile = file)
            }
        }
    }

    /** Deletes all cached vector files across every model/dimension variant for [bookId]. */
    fun deleteForBook(
        cacheDirectory: File,
        bookId: String,
    ): Int {
        if (bookId.isBlank() || !cacheDirectory.isDirectory) return 0
        val prefix = "$FILE_PREFIX${bookHash(bookId)}-"
        synchronized(diskLock) {
            val targets =
                cacheDirectory.listFiles { candidate ->
                    candidate.isFile && candidate.name.startsWith(prefix)
                }.orEmpty()
            var deleted = 0
            for (target in targets) {
                if (runCatching { target.delete() }.getOrDefault(false)) deleted++
            }
            return deleted
        }
    }

    private fun pruneLruLocked(
        cacheDirectory: File,
        keepFile: File,
    ) {
        val keepCanonical = runCatching { keepFile.canonicalPath }.getOrElse { keepFile.absolutePath }
        val files =
            cacheDirectory.listFiles { candidate ->
                candidate.isFile &&
                    candidate.name.startsWith(FILE_PREFIX) &&
                    candidate.name.endsWith(FILE_SUFFIX)
            }.orEmpty()
        if (files.size <= MAX_CACHED_FILES) return
        val sorted = files.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        var kept = 0
        for (candidate in sorted) {
            val isCurrent = runCatching { candidate.canonicalPath == keepCanonical }.getOrDefault(false)
            if (isCurrent || kept < MAX_CACHED_FILES) {
                kept++
            } else {
                runCatching { candidate.delete() }
            }
        }
    }

    private fun materializeFloats(
        values: List<Float>,
        scratch: FloatArray,
        dimensions: Int,
    ): List<Float>? {
        if (values.size != dimensions) return null
        if (values is FloatVectorView) {
            values.fillInto(scratch)
        } else {
            for (i in 0 until dimensions) scratch[i] = values[i]
        }
        if (scratch.any { !it.isFinite() }) return null
        return scratch.copyOf().asList()
    }

    private fun cacheFile(
        cacheDirectory: File,
        bookId: String,
        cacheNamespace: String,
        dimensions: Int,
    ): File {
        val bHash = bookHash(bookId)
        val nsHash = sha256Hex("$cacheNamespace|$dimensions").take(NAMESPACE_HASH_CHARS)
        return File(cacheDirectory, "$FILE_PREFIX$bHash-$nsHash$FILE_SUFFIX")
    }

    private fun snapshotModelId(
        bookId: String,
        cacheNamespace: String,
        dimensions: Int,
    ): String = "wb:$bookId|$cacheNamespace|dims=$dimensions"

    private fun bookHash(bookId: String): String = sha256Hex(bookId).take(BOOK_HASH_CHARS)

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
}
