package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * 新包把 resources/ 收进 resources.pak（标准 ZIP，条目以 resources/ 开头）。
 * 按需把单个条目解到 `<gameDir>/.pak_cache/`，并用一次性构建的 O(1) 哈希索引替代全表线性扫描。
 */
internal object EraResourcePak {
    private class ZipHolder(val zip: ZipFile?)

    private class PakIndex(
        val allNames: Set<String>,
        val exactLower: Map<String, String>,
        val highresByLeaf: Map<String, String>,
        val byLeafAll: Map<String, List<String>>,
        val images: List<String>,
        val csvs: List<String>,
    ) {
        companion object {
            val EMPTY = PakIndex(emptySet(), emptyMap(), emptyMap(), emptyMap(), emptyList(), emptyList())
        }
    }

    private const val INITIAL_NAME_CAPACITY = 4096
    private const val INITIAL_EXACT_CAPACITY = 4096
    private const val INITIAL_HIGHRES_CAPACITY = 1024
    private const val INITIAL_LEAF_CAPACITY = 4096
    private const val INITIAL_IMAGE_CAPACITY = 4096
    private const val INITIAL_CSV_CAPACITY = 256
    private const val INITIAL_LEAF_LIST_CAPACITY = 2

    private val zips = ConcurrentHashMap<String, ZipHolder>()
    private val indexes = ConcurrentHashMap<String, PakIndex>()
    private val pathToEntry = ConcurrentHashMap<String, Pair<String, String>>()
    private val pakLock = Any()

    private val SKIP_PAK_PREFIXES =
        listOf(
            "resources/初期立绘/",
            "resources/初期立絵/",
            "resources/初期立ち絵/",
            "初期立绘/",
            "初期立絵/",
            "初期立ち絵/",
            "resources/readmes/",
            "resources/.log/",
        )

    private fun isSkippedPakEntry(entryName: String): Boolean {
        val norm = entryName.replace('\\', '/').removePrefix("/")
        return SKIP_PAK_PREFIXES.any { norm.startsWith(it, ignoreCase = true) }
    }

    private fun isImageEntry(lowerName: String): Boolean {
        return lowerName.endsWith(".png") ||
            lowerName.endsWith(".webp") ||
            lowerName.endsWith(".jpg") ||
            lowerName.endsWith(".jpeg")
    }

    private fun isCsvEntry(lowerName: String): Boolean {
        return lowerName.endsWith(".csv") && lowerName.startsWith("resources/")
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun indexOf(gameDir: String): PakIndex {
        indexes[gameDir]?.let { return it }
        synchronized(pakLock) {
            indexes[gameDir]?.let { return it }
            val zip = zipOfLocked(gameDir)
            if (zip == null) {
                indexes[gameDir] = PakIndex.EMPTY
                return PakIndex.EMPTY
            }
            val allNames = HashSet<String>(INITIAL_NAME_CAPACITY)
            val exactLower = HashMap<String, String>(INITIAL_EXACT_CAPACITY)
            val highresByLeaf = HashMap<String, String>(INITIAL_HIGHRES_CAPACITY)
            val byLeafAll = HashMap<String, MutableList<String>>(INITIAL_LEAF_CAPACITY)
            val images = ArrayList<String>(INITIAL_IMAGE_CAPACITY)
            val csvs = ArrayList<String>(INITIAL_CSV_CAPACITY)

            val enum = zip.entries()
            while (enum.hasMoreElements()) {
                val rawName = enum.nextElement().name
                allNames.add(rawName)
                val normLower = rawName.replace('\\', '/').removePrefix("/").lowercase()
                exactLower.putIfAbsent(normLower, rawName)
                if (isSkippedPakEntry(normLower)) continue

                val leaf = normLower.substringAfterLast('/')
                if (leaf.isNotEmpty()) {
                    byLeafAll.getOrPut(leaf) { ArrayList(INITIAL_LEAF_LIST_CAPACITY) }.add(rawName)
                    if (normLower.contains("/highreschara/")) {
                        highresByLeaf.putIfAbsent(leaf, rawName)
                    }
                }
                when {
                    isImageEntry(normLower) -> images.add(rawName)
                    isCsvEntry(normLower) -> csvs.add(rawName)
                }
            }

            val built = PakIndex(allNames, exactLower, highresByLeaf, byLeafAll, images, csvs)
            indexes[gameDir] = built
            return built
        }
    }

    private fun zipOfLocked(gameDir: String): ZipFile? {
        zips[gameDir]?.let { return it.zip }
        val file = File(gameDir, "resources.pak")
        val opened = if (file.isFile) runCatching { ZipFile(file) }.getOrNull() else null
        zips[gameDir] = ZipHolder(opened)
        return opened
    }

    private fun extractEntryAtomically(
        gameDir: String,
        entry: String,
    ): File? {
        val out = File(gameDir, ".pak_cache/" + entry.replace('/', '_'))
        if (out.isFile && out.length() > 0L) return out
        synchronized(pakLock) {
            if (out.isFile && out.length() > 0L) return out
            val zip = zipOfLocked(gameDir) ?: return null
            val e = zip.getEntry(entry) ?: return null
            val tmp = File(out.parentFile, "${out.name}.${System.nanoTime()}.tmp")
            return runCatching {
                out.parentFile?.mkdirs()
                zip.getInputStream(e).use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                if (out.exists()) out.delete()
                if (!tmp.renameTo(out)) {
                    tmp.copyTo(out, overwrite = true)
                    tmp.delete()
                }
                out
            }.onFailure {
                tmp.delete()
            }.getOrNull()
        }
    }

    fun zipOf(gameDir: String): ZipFile? {
        zips[gameDir]?.let { return it.zip }
        synchronized(pakLock) { return zipOfLocked(gameDir) }
    }

    fun hasPak(gameDir: String): Boolean = File(gameDir, "resources.pak").isFile

    fun names(gameDir: String): Set<String> = indexOf(gameDir).allNames

    fun findEntry(
        gameDir: String,
        relative: String,
    ): String? {
        val norm = relative.replace('\\', '/').removePrefix("/").lowercase()
        val withoutRes = norm.removePrefix("resources/")
        val idx = indexOf(gameDir)
        idx.exactLower["resources/$withoutRes"]?.let { return it }
        idx.exactLower[norm]?.let { return it }
        val leaf = withoutRes.substringAfterLast('/')
        val candidates = idx.byLeafAll[leaf] ?: return null
        candidates.firstOrNull { it.endsWith("/$withoutRes", true) }?.let { return it }
        idx.highresByLeaf[leaf]?.let { return it }
        return candidates.firstOrNull()
    }

    /** 按相对路径取一张图；磁盘有就直接用，否则从 pak 解出来再解图。 */
    fun loadBitmap(
        gameDir: String,
        relatives: List<String>,
        maxDim: Int,
    ): Bitmap? {
        for (rel in relatives) {
            val disk = File(gameDir, rel)
            if (disk.isFile) {
                decode(disk, maxDim)?.let { return it }
                continue
            }
            val entry = findEntry(gameDir, rel.removePrefix("resources/")) ?: continue
            val out = extractEntryAtomically(gameDir, entry) ?: continue
            decode(out, maxDim)?.let { return it }
        }
        return null
    }

    private fun decode(
        file: File,
        maxDim: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        return runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull()
    }

    fun register(
        gameDir: String,
        absolutePath: String,
        entry: String,
    ) {
        pathToEntry[absolutePath] = gameDir to entry
    }

    fun materializeBytes(
        gameDir: String,
        entry: String,
    ): ByteArray? =
        synchronized(pakLock) {
            runCatching {
                val zip = zipOfLocked(gameDir) ?: return@runCatching null
                val e = zip.getEntry(entry) ?: return@runCatching null
                zip.getInputStream(e).use { it.readBytes() }
            }.getOrNull()
        }

    fun materializeText(
        gameDir: String,
        entry: String,
    ): String? = materializeBytes(gameDir, entry)?.decodeToString()

    private fun inferGameDir(file: File): String? {
        val abs = file.absolutePath
        zips.keys.firstOrNull { dir ->
            abs == dir || abs.startsWith("$dir/") || abs.startsWith("$dir\\")
        }?.let { return it }
        return zips.keys.singleOrNull()
    }

    /** 把索引里的占位路径换成真实文件；pathToEntry 未命中时按相对路径与文件名回查 pak。 */
    fun resolve(
        file: File,
        gameDirHint: String? = null,
    ): File {
        if (file.isFile && file.length() > 0L) return file
        val registered = pathToEntry[file.absolutePath]
        if (registered != null) {
            return extractEntryAtomically(registered.first, registered.second) ?: file
        }
        val dir = gameDirHint ?: inferGameDir(file) ?: return file
        if (!hasPak(dir)) return file
        val rel =
            file.absolutePath
                .removePrefix(dir)
                .replace('\\', '/')
                .trimStart('/')
        val fallbackEntry =
            rel.takeIf { it.isNotEmpty() }?.let { findEntry(dir, it) }
                ?: file.name.takeIf { it.isNotBlank() }?.let { findEntry(dir, it) }
                ?: return file
        pathToEntry[file.absolutePath] = dir to fallbackEntry
        return extractEntryAtomically(dir, fallbackEntry) ?: file
    }

    /** 按关键词找一张 pak 内的图（背景图/立绘），解到缓存目录后返回文件。 */
    fun materializeFirst(
        gameDir: String,
        predicate: (String) -> Boolean,
    ): File? {
        val entry = imageEntries(gameDir).firstOrNull(predicate) ?: return null
        return extractEntryAtomically(gameDir, entry)
    }

    fun imageEntries(gameDir: String): List<String> = indexOf(gameDir).images

    fun csvEntries(gameDir: String): List<String> = indexOf(gameDir).csvs
}
