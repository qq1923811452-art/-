@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import com.mistbell.tavern.v3.feature.era.EraCardImageSource
import com.mistbell.tavern.v3.feature.era.EraTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap

internal data class EraSpriteTarget(
    val file: File,
    val crop: Rect?,
    val override: Boolean = false,
    val posX: Int = 0,
    val posY: Int = 0,
)

internal data class EraSpriteStats(
    val files: Int,
    val aliases: Int,
    val resolveCalls: Int,
    val resolveHits: Int,
)

internal data class EraPortrait(
    val bitmap: Bitmap,
    val alias: String,
    val file: File,
    val crop: Rect?,
    val faceAlias: String? = null,
)

internal object EraSpriteStore {
    internal fun traceImg(
        context: android.content.Context?,
        line: String,
    ) {
        val ctx = context ?: return
        runCatching {
            val f = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "era-img.log")
            if (f.length() > 512 * 1024) f.delete()
            f.appendText(line + "\n")
        }
    }

    @Volatile
    var activeZipPath: String? = null

    private var zipHandle: java.util.zip.ZipFile? = null
    private var zipHandlePath: String? = null

    @Volatile
    private var zipNames: List<String>? = null

    private fun openZip(path: String): java.util.zip.ZipFile? =
        synchronized(this) {
            if (zipHandle != null && zipHandlePath == path) return zipHandle
            runCatching { zipHandle?.close() }
            zipHandle = null
            zipHandlePath = null
            zipNames = null
            val zf =
                runCatching { java.util.zip.ZipFile(java.io.File(path), java.nio.charset.Charset.forName("MS932")) }
                    .recoverCatching { java.util.zip.ZipFile(java.io.File(path)) }
                    .getOrNull()
            zipHandle = zf
            zipHandlePath = path
            zf
        }

    private fun zipEntryNames(zip: java.util.zip.ZipFile): List<String> =
        zipNames ?: synchronized(this) {
            zipNames ?: runCatching {
                zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            }.getOrDefault(emptyList()).also { zipNames = it }
        }

    private fun loadFromZip(
        fileName: String,
        maxDim: Int,
    ): Bitmap? {
        val path = activeZipPath ?: return null
        val zip = openZip(path) ?: return null
        val base = fileName.substringBeforeLast('.').lowercase()
        val wanted =
            listOf(fileName.lowercase(), "$base.png", "$base.webp", "$base.jpg", "$base.jpeg")
        val entryName =
            runCatching {
                zipEntryNames(zip).firstOrNull { name ->
                    val n = name.replace('\\', '/').lowercase()
                    val leaf = n.substringAfterLast('/')
                    wanted.any { w -> leaf == w || n.endsWith("/$w") }
                }
            }.getOrNull() ?: return null
        val entry = zip.getEntry(entryName) ?: return null
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            synchronized(this) { zip.getInputStream(entry)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) } }
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
            synchronized(this) {
                zip.getInputStream(entry)?.use {
                    android.graphics.BitmapFactory.decodeStream(
                        it,
                        null,
                        android.graphics.BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        },
                    )
                }
            }
        }.getOrNull()
    }

    const val VIRTUAL_WIDTH = 1800f

    private const val MAX_DECODE_PIXELS = 4_000_000
    private const val MAX_INDEXED_IMAGES = 60_000
    private const val MAX_CSV_FILES = 10_000
    private const val MAX_CSV_BYTES = 4L * 1024 * 1024
    private const val BLANK_GRID = 12
    private const val MAX_CARD_DIM = 2048
    private const val MAX_SHEET_DIM = 4096

    private val duelCache = java.util.concurrent.ConcurrentHashMap<String, List<File>>()

    /** 缓存解码后的大图集，避免切换表情时重复从磁盘解码整张 WebP 导致卡顿 1 秒。 */
    private val sheetCache =
        object : LruCache<String, Pair<Bitmap, Float>>(40 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Pair<Bitmap, Float>,
            ): Int = value.first.byteCount
        }

    private class GameAssets(
        val aliases: Map<String, EraSpriteTarget>,
        val files: Map<String, File>,
        val byCharaId: Map<Int, List<Pair<String, EraSpriteTarget>>>,
    )

    private val assets = ConcurrentHashMap<String, GameAssets>()

    @Volatile
    private var extraRoot: File? = null

    fun registerExtraRoot(dir: File?) {
        extraRoot = dir
        assets.clear()
    }

    private val bitmapCache =
        object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.byteCount
        }

    private val SKIP_DIRS =
        setOf(
            "sav", "save", "erb", "font", "sound", "plugins", ".git", "csv", "obj", "bin", "debug", "log",
            ".pak_cache", "初期立绘", "初期立絵", "初期立ち絵", "readmes", ".log",
        )

    private val IMAGE_EXT = setOf("png", "webp", "jpg", "jpeg", "bmp")

    @Volatile
    private var statFiles = 0

    @Volatile
    private var statAliases = 0

    @Volatile
    private var statCalls = 0

    @Volatile
    private var statHits = 0

    @Volatile
    private var report: String? = null

    @Volatile
    private var cropNote: String? = null

    @Volatile
    private var stageSummary: String? = null

    fun recordStageSummary(summary: String) {
        stageSummary = summary
    }

    fun stageSummary(): String? = stageSummary

    internal fun cleanCharacterName(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim()
            .substringBefore("同行中")
            .substringBefore("帯同中")
            .substringBefore("随行中")
            .removePrefix("◇").trim()
            .removeSurrounding("【", "】")
            .removeSurrounding("[", "]")
            .removeSurrounding("［", "］")
            .removeSurrounding("「", "」")
            .removeSurrounding("『", "』")
            .trim('[', ']', '［', '］', '【', '】')
            .trimStart('★', '☆', '●', '○', '♥', '♡', '◇', '◆')
            .substringBefore("(")
            .substringBefore("（")
            .trim()
    }

    private val PART_OVERLAY_TOKENS =
        listOf(
            "表情_", "エフェクト", "断面", "_胸", "胸_", "バスト",
            "陰毛", "照れ", "汗", "涙", "吐息", "パンツ", "PANTS",
            "ICON", "アイコン", "MAP_", "BG_", "UI_", "BUTTON",
            "CUTIN", "ITEM_", "EFFECT", "GAUGE", "FRAME",
        )

    private fun isPartOverlayAlias(alias: String): Boolean {
        val clean = alias.trim()
        if (clean.isEmpty()) return true
        if (clean.contains("_本体_", ignoreCase = true) &&
            !clean.contains("表情_") && !clean.contains("エフェクト") && !clean.contains("断面")
        ) {
            return false
        }
        return PART_OVERLAY_TOKENS.any { clean.contains(it, ignoreCase = true) }
    }

    private fun isValidPortraitCrop(crop: Rect?): Boolean {
        if (crop == null) return true
        val w = crop.width()
        val h = crop.height()
        if (w < 80 || h < 100) return false
        return w <= (h * 1.45f).toInt()
    }

    private fun isValidPortraitBitmap(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 80 || h < 100) return false
        return w <= (h * 1.45f).toInt()
    }

    internal fun hasStandingPortraitAssets(
        gameDir: String,
        rawName: String?,
        charaNoHint: Int? = null,
    ): Boolean {
        val clean = cleanCharacterName(rawName)
        val id = charaNoHint ?: resolveCharacterId(gameDir, clean) ?: return false
        if (File(gameDir, "hd_portraits/$id").isDirectory) return true
        val game = assetsOf(gameDir)
        return !game.byCharaId[id].isNullOrEmpty()
    }

    private val csvNameIndex = ConcurrentHashMap<String, Map<String, Int>>()
    private val csvQuickIndex = ConcurrentHashMap<String, Map<String, Int>>()
    private val csvBuilding = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun resolveCharacterId(
        gameDir: String,
        rawName: String?,
    ): Int? {
        if (rawName.isNullOrBlank()) return null
        val clean = cleanCharacterName(rawName)
        if (clean.isEmpty()) return null
        EraCharaTable.idFor(gameDir, clean)?.let { return it }
        EraCharaTable.idFor(gameDir, rawName.trim())?.let { return it }
        val key = clean.replace(" ", "").replace("　", "").lowercase()

        val quick = csvQuickIndex.getOrPut(gameDir) { buildQuickFilenameIndex(gameDir) }
        quick[key]?.let { return it }

        csvNameIndex[gameDir]?.let { full ->
            full[key]?.let { return it }
            if (key.length >= 2) {
                full.entries.firstOrNull { (k, _) -> k.length >= 2 && (k.contains(key) || key.contains(k)) }?.let {
                    return it.value
                }
            }
        }
        if (csvBuilding.add(gameDir)) {
            Thread {
                runCatching { csvNameIndex[gameDir] = buildCsvNameIndex(gameDir) }
                csvBuilding.remove(gameDir)
            }.start()
        }
        if (key.length < 2) return null
        return quick.entries
            .firstOrNull { (k, _) -> k.length >= 2 && (k.contains(key) || key.contains(k)) }
            ?.value
    }

    private fun buildQuickFilenameIndex(gameDir: String): Map<String, Int> {
        val out = HashMap<String, Int>(4096)
        val csvRoot = File(gameDir, "CSV")
        if (!csvRoot.isDirectory) return out
        val fileRegex = Regex("""(?i)chara0*(\d{1,6})[_\-\s]*(.*)""")
        runCatching {
            csvRoot.walkTopDown().filter { it.isFile && it.extension.equals("csv", true) }.forEach { f ->
                val m = fileRegex.matchEntire(f.nameWithoutExtension) ?: return@forEach
                val id = m.groupValues[1].toIntOrNull() ?: return@forEach
                val n = cleanCharacterName(m.groupValues[2]).replace(" ", "").replace("　", "").lowercase()
                if (n.isNotEmpty()) out.putIfAbsent(n, id)
            }
        }
        return out
    }

    private fun buildCsvNameIndex(gameDir: String): Map<String, Int> {
        val out = HashMap<String, Int>(4096)
        val csvRoot = File(gameDir, "CSV")
        if (!csvRoot.isDirectory) return out
        val fileRegex = Regex("""(?i)chara0*(\d{1,6})[_\-\s]*(.*)""")
        runCatching {
            csvRoot.walkTopDown().filter { it.isFile && it.extension.equals("csv", true) }.forEach { f ->
                val m = fileRegex.matchEntire(f.nameWithoutExtension)
                val id = m?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                m.groupValues.getOrNull(2)?.let { n ->
                    val k = cleanCharacterName(n).replace(" ", "").replace("　", "").lowercase()
                    if (k.isNotEmpty()) out.putIfAbsent(k, id)
                }
                val lines =
                    runCatching { f.readLines(Charsets.UTF_8) }
                        .recoverCatching { f.readLines(Charset.forName("MS932")) }
                        .getOrDefault(emptyList())
                for (line in lines.take(80)) {
                    val parts = line.trim().removePrefix("\uFEFF").substringBefore(';').split(',')
                    if (parts.size < 2) continue
                    if (parts[0].trim() in setOf("名前", "呼び名", "名称", "カード名")) {
                        val n =
                            cleanCharacterName(parts[1])
                                .replace(" ", "").replace("　", "").lowercase()
                        if (n.isNotEmpty()) out.putIfAbsent(n, id)
                    }
                }
            }
        }
        return out
    }

    fun stats(): EraSpriteStats = EraSpriteStats(statFiles, statAliases, statCalls, statHits)

    fun lastReport(): String? = report

    private fun assetsOf(gameDir: String): GameAssets {
        assets[gameDir]?.let { return it }
        val loaded = load(gameDir)
        if (loaded.files.isEmpty() || loaded.aliases.isEmpty()) return loaded
        assets[gameDir] = loaded
        return loaded
    }

    fun invalidate() {
        assets.clear()
        bitmapCache.evictAll()
        sheetCache.evictAll()
        statFiles = 0
        statAliases = 0
    }

    /** 切换立绘包/差分时按需清空缓存；bitmapCache 已按文件路径与裁切框隔离，默认保留以免重复解码。 */
    fun invalidatePortraitCache(clearAssets: Boolean = false) {
        if (clearAssets) {
            bitmapCache.evictAll()
            sheetCache.evictAll()
            assets.clear()
        }
    }

    private val ALIAS_HIGHRES_ID = Regex("""^highres_0*(\d{1,4})_""", RegexOption.IGNORE_CASE)
    private val ALIAS_TRAILING_ID = Regex("""_0*(\d{1,4})$""")
    private val ALIAS_MID_ID =
        Regex("""^(?:立ち絵|立絵|顔絵|颜绘|別立ち\d*|別顔\d*|別絵\d*)_0*(\d{1,4})_""", RegexOption.IGNORE_CASE)

    private fun extractPortraitCharaId(alias: String): Int? =
        ALIAS_HIGHRES_ID.find(alias)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: ALIAS_TRAILING_ID.find(alias)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: ALIAS_MID_ID.find(alias)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun load(gameDir: String): GameAssets {
        val aliases = HashMap<String, EraSpriteTarget>(4096)
        val files = HashMap<String, File>(16384)
        val byCharaId = HashMap<Int, MutableList<Pair<String, EraSpriteTarget>>>(256)
        val root = File(gameDir)
        if (!root.isDirectory) {
            Log.w("EraSprite", "游戏目录不存在: $gameDir")
            return GameAssets(emptyMap(), emptyMap(), emptyMap())
        }

        val hasPak = EraResourcePak.hasPak(gameDir)
        statFiles = indexImages(root, files)
        if (hasPak) {
            statFiles += indexPakImages(root, files)
        }
        statAliases = indexCsv(root, aliases, files, byCharaId)
        if (hasPak) {
            statAliases += indexPakCsv(root, aliases, files, byCharaId)
        }

        extraRoot?.let { extra ->
            if (extra.isDirectory) {
                statFiles += indexImages(extra, files)
                statAliases += indexCsv(extra, aliases, files, byCharaId, isOverride = true)
            }
        }

        Log.i("EraSprite", "资源索引: 图片 $statFiles 个，别名 $statAliases 条，角色包 ${byCharaId.size} 人（$gameDir）")
        return GameAssets(aliases, files, byCharaId)
    }

    private fun indexImages(
        root: File,
        files: MutableMap<String, File>,
    ): Int {
        var count = 0
        root.walkTopDown()
            .onEnter { dir -> dir == root || dir.name.lowercase() !in SKIP_DIRS }
            .filter { it.isFile && it.extension.lowercase() in IMAGE_EXT }
            .take(MAX_INDEXED_IMAGES)
            .forEach { file ->
                count++
                val rel =
                    runCatching { file.relativeTo(root).path }.getOrNull()
                        ?.replace('\\', '/')
                        ?.lowercase()
                        ?: file.name.lowercase()
                files[rel] = file
                files[rel.substringBeforeLast('.', rel)] = file
                val name = file.name.lowercase()
                files[name] = file
                files[name.substringBeforeLast('.', name)] = file
            }
        return count
    }

    private fun indexCsv(
        root: File,
        aliases: MutableMap<String, EraSpriteTarget>,
        files: Map<String, File>,
        byCharaId: MutableMap<Int, MutableList<Pair<String, EraSpriteTarget>>>,
        isOverride: Boolean = false,
    ): Int {
        var count = 0
        root.walkTopDown()
            .onEnter { dir -> dir == root || dir.name.lowercase() !in SKIP_DIRS }
            .filter { it.isFile && it.extension.equals("csv", true) && it.length() in 1..MAX_CSV_BYTES }
            .take(MAX_CSV_FILES)
            .forEach { csv ->
                runCatching { parseCsv(csv, root, files, aliases, byCharaId, isOverride) }
                    .onFailure { Log.w("EraSprite", "解析 ${csv.name} 失败: $it") }
                count++
            }
        return count
    }

    private fun indexPakImages(
        root: File,
        files: MutableMap<String, File>,
    ): Int {
        var count = 0
        val entries =
            EraResourcePak.imageEntries(root.absolutePath).sortedBy { entry ->
                when {
                    entry.contains("/highreschara/", ignoreCase = true) -> 0
                    else -> 1
                }
            }
        for (entry in entries) {
            val fullRel = entry.replace('\\', '/').removePrefix("/").lowercase()
            val rel = fullRel.removePrefix("resources/")
            val placeholder = File(root, entry)
            EraResourcePak.register(root.absolutePath, placeholder.absolutePath, entry)
            files[fullRel] = placeholder
            files[fullRel.substringBeforeLast('.', fullRel)] = placeholder
            files[rel] = placeholder
            files[rel.substringBeforeLast('.', rel)] = placeholder
            val name = fullRel.substringAfterLast('/')
            // 裸文件名仅 putIfAbsent（highresChara 已排最前优先占住默认裸名，其他画师包走各自的相对目录路径）
            files.putIfAbsent(name, placeholder)
            files.putIfAbsent(name.substringBeforeLast('.', name), placeholder)
            count++
        }
        return count
    }

    private fun indexPakCsv(
        root: File,
        aliases: MutableMap<String, EraSpriteTarget>,
        files: Map<String, File>,
        byCharaId: MutableMap<Int, MutableList<Pair<String, EraSpriteTarget>>>,
    ): Int {
        var count = 0
        val csvList =
            EraResourcePak.csvEntries(root.absolutePath)
                .sortedBy { if (it.contains("/highreschara/", ignoreCase = true)) 0 else 1 }
                .take(MAX_CSV_FILES)
        for (entry in csvList) {
            val bytes = EraResourcePak.materializeBytes(root.absolutePath, entry) ?: continue
            val csv = File(root, entry)
            runCatching { parseCsvText(decodeText(bytes), csv.parentFile, root, files, aliases, byCharaId, false) }
                .onFailure { Log.w("EraSprite", "解析 pak $entry 失败: $it") }
            count++
        }
        return count
    }

    private fun parseCsv(
        csv: File,
        root: File,
        files: Map<String, File>,
        aliases: MutableMap<String, EraSpriteTarget>,
        byCharaId: MutableMap<Int, MutableList<Pair<String, EraSpriteTarget>>>,
        isOverride: Boolean,
    ) {
        parseCsvText(decodeText(csv.readBytes()), csv.parentFile, root, files, aliases, byCharaId, isOverride)
    }

    private fun parseCsvText(
        text: String,
        csvDir: File?,
        root: File,
        files: Map<String, File>,
        aliases: MutableMap<String, EraSpriteTarget>,
        byCharaId: MutableMap<Int, MutableList<Pair<String, EraSpriteTarget>>>,
        isOverride: Boolean,
    ) {
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().removePrefix("\uFEFF").trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("//") || line.startsWith("#")) continue
            val cols = line.split(',')
            if (cols.size < 2) continue
            val name = cols[0].trim().trim('"')
            if (name.isEmpty() || cols[1].isBlank()) continue
            val target = resolveFile(cols[1].trim().trim('"'), csvDir, root, files) ?: continue
            val crop =
                if (cols.size >= 6) {
                    val x = cols[2].trim().toIntOrNull()
                    val y = cols[3].trim().toIntOrNull()
                    val w = cols[4].trim().toIntOrNull()
                    val h = cols[5].trim().toIntOrNull()
                    if (x != null && y != null && w != null && h != null && w > 0 && h > 0) {
                        Rect(x, y, x + w, y + h)
                    } else {
                        null
                    }
                } else {
                    null
                }
            val posX = if (cols.size >= 8) cols[6].trim().toIntOrNull() ?: 0 else 0
            val posY = if (cols.size >= 8) cols[7].trim().toIntOrNull() ?: 0 else 0
            val spec = EraSpriteTarget(target, crop, isOverride, posX, posY)
            if (!isOverride) {
                aliases.putIfAbsent(name, spec)
                aliases.putIfAbsent(name.lowercase(), spec)
            } else {
                aliases[name] = spec
                aliases[name.lowercase()] = spec
            }
            val cid = extractPortraitCharaId(name)
            if (cid != null && cid in 1..2000 && !isDummyFile(target) && !isPartOverlayAlias(name) && isValidPortraitCrop(crop)) {
                byCharaId.getOrPut(cid) { ArrayList() }.add(name to spec)
            }
        }
    }

    private fun normalizeRelativeSegments(path: String): String {
        val stack = ArrayList<String>()
        for (seg in path.replace('\\', '/').split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                else -> stack += seg
            }
        }
        return stack.joinToString("/")
    }

    private fun resolveFile(
        raw: String,
        csvDir: File?,
        root: File,
        files: Map<String, File>,
    ): File? {
        val rel = raw.replace('\\', '/').trimStart('.', '/')
        // 1. 最高优先级：在 CSV 自身所在子目录内查找（同时支持磁盘文件与 resources.pak 内各画师子目录！）
        if (csvDir != null) {
            File(csvDir, rel).takeIf { it.isFile }?.let { return it }
            val rootPath = root.absolutePath.replace('\\', '/').trimEnd('/')
            val dirPath = csvDir.absolutePath.replace('\\', '/').trimEnd('/')
            val csvRelRoot = dirPath.removePrefix(rootPath).trimStart('/')
            if (csvRelRoot.isNotEmpty()) {
                val candidateFull = normalizeRelativeSegments("$csvRelRoot/$rel").lowercase()
                files[candidateFull]?.let { return it }
                files[candidateFull.substringBeforeLast('.', candidateFull)]?.let { return it }
                val candidateRes = candidateFull.removePrefix("resources/")
                files[candidateRes]?.let { return it }
                files[candidateRes.substringBeforeLast('.', candidateRes)]?.let { return it }
            }
        }
        // 2. 次优先级：相对于游戏根目录或 resources/ 的显式路径
        File(root, rel).takeIf { it.isFile }?.let { return it }
        val normRel = normalizeRelativeSegments(rel).lowercase()
        files[normRel]?.let { return it }
        val withoutExt = normRel.substringBeforeLast('.', normRel)
        files[withoutExt]?.let { return it }
        // 3. 兜底：全局裸文件名
        files[File(normRel).name]?.let { return it }
        return null
    }

    private fun decodeText(bytes: ByteArray): String {
        val (body, utf16) =
            when {
                bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                    bytes.copyOfRange(3, bytes.size) to false
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                    bytes.copyOfRange(2, bytes.size) to true
                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                    bytes.copyOfRange(2, bytes.size) to true
                else -> bytes to false
            }
        val order =
            when {
                utf16 -> listOf(Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.UTF_8, shiftJis(), gbk())
                looksUtf16(body) -> listOf(Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.UTF_8, shiftJis(), gbk())
                else -> listOf(Charsets.UTF_8, shiftJis(), gbk())
            }
        for (charset in order) {
            val decoded =
                runCatching {
                    charset
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(body))
                        .toString()
                }.getOrNull()
            if (decoded != null && !decoded.contains('\uFFFD') && decoded.none { it == '\u0000' }) return decoded
        }
        return String(body, Charsets.UTF_8)
    }

    private fun looksUtf16(bytes: ByteArray): Boolean {
        val sample = minOf(bytes.size, 64)
        if (sample < 4) return false
        var zeros = 0
        for (i in 0 until sample) if (bytes[i] == 0.toByte()) zeros++
        return zeros * 4 >= sample
    }

    private fun shiftJis(): Charset = runCatching { Charset.forName("Shift_JIS") }.getOrDefault(Charsets.US_ASCII)

    private fun gbk(): Charset = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)

    suspend fun decodeFull(
        target: EraSpriteTarget,
        targetHeightPx: Int,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            val resolved = EraResourcePak.resolve(target.file)
            val key = resolved.absolutePath + "#" + targetHeightPx
            bitmapCache.get(key)?.let { if (!it.isRecycled) return@withContext it }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(resolved.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sample = 1
            while ((bounds.outWidth / sample) * (bounds.outHeight / sample) > MAX_DECODE_PIXELS) sample *= 2
            while (bounds.outHeight / (sample * 2) >= targetHeightPx.coerceAtLeast(1) * 2) sample *= 2
            val opts =
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            val bitmap = BitmapFactory.decodeFile(resolved.absolutePath, opts) ?: return@withContext null
            bitmapCache.put(key, bitmap)
            bitmap
        }

    /** 解码整张图集并缓存到 sheetCache，避免表情差分合成时每次重读磁盘。 */
    private fun decodeSheet(rawFile: File): Pair<Bitmap, Float>? {
        val file = EraResourcePak.resolve(rawFile)
        val cacheKey = file.absolutePath
        sheetCache.get(cacheKey)?.let { cached ->
            if (!cached.first.isRecycled) return cached
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        var sample = 1
        while (srcW / sample > MAX_SHEET_DIM || srcH / sample > MAX_SHEET_DIM) sample *= 2
        val sheet =
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            ) ?: return null
        return (sheet to (sheet.width.toFloat() / srcW)).also { sheetCache.put(cacheKey, it) }
    }

    private fun cropOf(
        sheet: Bitmap,
        rect: Rect,
        ratio: Float,
    ): Bitmap? {
        val left = (rect.left * ratio).toInt().coerceIn(0, sheet.width - 1)
        val top = (rect.top * ratio).toInt().coerceIn(0, sheet.height - 1)
        val width = (rect.width() * ratio).toInt().coerceIn(1, sheet.width - left)
        val height = (rect.height() * ratio).toInt().coerceIn(1, sheet.height - top)
        return runCatching { Bitmap.createBitmap(sheet, left, top, width, height) }.getOrNull()
    }

    private suspend fun composePortrait(
        body: EraSpriteTarget,
        face: EraSpriteTarget?,
        targetHeightPx: Int,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            val bodyRect = body.crop ?: return@withContext null
            val faceRect = face?.crop
            val key =
                "compose|${body.file.absolutePath}|${bodyRect.left},${bodyRect.top}," +
                    "${bodyRect.width()},${bodyRect.height()}|${face?.file?.absolutePath}|" +
                    "${faceRect?.left},${faceRect?.top},${faceRect?.width()},${faceRect?.height()}|" +
                    "${face?.posX},${face?.posY}|$targetHeightPx"
            bitmapCache.get(key)?.let { if (!it.isRecycled) return@withContext it }

            val sheet = decodeSheet(body.file) ?: return@withContext null
            val ratio = sheet.second
            cropNote =
                "sheet=${sheet.first.width}x${sheet.first.height} " +
                "body=${bodyRect.left},${bodyRect.top},${bodyRect.width()},${bodyRect.height()} " +
                "posY=${body.posY} " +
                "cropBottom=${bodyRect.bottom} clamp=${bodyRect.bottom > sheet.first.height}"
            val bodyBitmap = cropOf(sheet.first, bodyRect, ratio) ?: return@withContext null
            var merged = bodyBitmap
            if (face != null && faceRect != null) {
                val faceSheet = if (face.file.absolutePath == body.file.absolutePath) sheet else decodeSheet(face.file)
                val faceBitmap = faceSheet?.let { cropOf(it.first, faceRect, ratio) }
                if (faceBitmap != null) {
                    val dx = (face.posX - body.posX) * ratio
                    val dy = (face.posY - body.posY) * ratio
                    val out = Bitmap.createBitmap(bodyBitmap.width, bodyBitmap.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    val paint =
                        android.graphics.Paint().apply {
                            isFilterBitmap = false
                            isDither = false
                        }
                    canvas.drawBitmap(bodyBitmap, 0f, 0f, paint)
                    canvas.drawBitmap(faceBitmap, dx, dy, paint)
                    val faceFromCache = faceSheet.first === faceBitmap
                    val faceIsBody = faceBitmap === bodyBitmap
                    if (bodyBitmap !== sheet.first) bodyBitmap.recycle()
                    if (!faceFromCache && !faceIsBody) faceBitmap.recycle()
                    merged = out
                }
            }
            bitmapCache.put(key, merged)
            merged
        }

    suspend fun loadCardImage(
        gameDir: String,
        src: String?,
        fallbackName: String? = null,
        context: android.content.Context? = null,
        buttonValue: String? = null,
        characterName: String? = null,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            val cleanSrc =
                src?.trim()?.replace('\\', '/')?.substringAfterLast("src='")?.trim('\'', '"')
            val key = "card|$gameDir|${cleanSrc.orEmpty()}|${fallbackName.orEmpty()}"
            bitmapCache.get(key)?.let { if (!it.isRecycled) return@withContext it }

            val isSyntheticGdi =
                com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader.isSyntheticGdiSpriteName(cleanSrc)
            val looksLikePath =
                !isSyntheticGdi &&
                    cleanSrc != null &&
                    (cleanSrc.contains('/') || Regex("""\.(png|webp|jpg|jpeg)$""", RegexOption.IGNORE_CASE).containsMatchIn(cleanSrc))
            if (looksLikePath) {
                val leaf = cleanSrc!!.substringAfterLast('/')
                val numericId = Regex("""(\d{2,6})""").find(leaf)?.groupValues?.get(1)
                if (numericId != null) {
                    val byNo =
                        listOf(
                            File(gameDir, "resources/DUEL/${numericId}_DUEL.webp"),
                            File(gameDir, "resources/${numericId}_DUEL.webp"),
                        ).firstOrNull { it.isFile }
                            ?: EraResourcePak.materializeFirst(gameDir) {
                                it.contains("DUEL") && it.substringAfterLast('/').startsWith("${numericId}_DUEL")
                            }
                    val bmp = byNo?.let { decodeBounded(it, MAX_CARD_DIM) }
                    if (bmp != null) {
                        bitmapCache.put(key, bmp)
                        return@withContext bmp
                    }
                }
                val direct =
                    listOf(
                        File(gameDir, "resources/$cleanSrc"),
                        File(gameDir, cleanSrc),
                        File(gameDir, "resources/DUEL/$leaf"),
                        File(gameDir, "resources/$leaf"),
                        File(gameDir, leaf),
                    ).firstOrNull { it.isFile }
                val stem = leaf.substringBeforeLast('.')
                val bmp =
                    (direct?.let { decodeBounded(it, MAX_CARD_DIM) })
                        ?: context?.let { EraCardImageSource.load(it, leaf, MAX_CARD_DIM) }
                        ?: loadFromZip(leaf, MAX_CARD_DIM)
                        ?: loadFromZip(cleanSrc, MAX_CARD_DIM)
                        ?: findDuelFileByName(gameDir, stem)?.let { decodeBounded(it, MAX_CARD_DIM) }
                        ?: EraResourcePak.loadBitmap(
                            gameDir,
                            listOf(
                                "resources/$cleanSrc",
                                "resources/DUEL/$leaf",
                                "resources/$leaf",
                                "DUEL/$leaf",
                            ),
                            MAX_CARD_DIM,
                        )
                        ?: context?.let {
                            EraCardImageSource.load(it, "$stem.png", MAX_CARD_DIM)
                                ?: EraCardImageSource.load(it, "$stem.webp", MAX_CARD_DIM)
                        }
                        ?: loadFromZip("$stem.png", MAX_CARD_DIM)
                        ?: loadFromZip("$stem.webp", MAX_CARD_DIM)
                if (bmp != null) {
                    bitmapCache.put(key, bmp)
                    return@withContext bmp
                }
            }

            // eraOCG2 的 GDI 槽号（2001_DUEL / 2001_FACE 等）不是卡片 ID：直接改走角色立绘表
            if (isSyntheticGdi && context != null && characterName != null) {
                val ocgId = EraCardImageSource.characterIdByName(context, characterName)
                if (ocgId != null) {
                    val portrait =
                        com.mistbell.tavern.v3.feature.era.duel.EraDuelCardArtLoader.loadOcgStagePortrait(
                            context = context,
                            gameDir = gameDir,
                            charaNo = ocgId,
                            maxDim = MAX_CARD_DIM,
                        )
                    if (portrait != null) {
                        bitmapCache.put(key, portrait)
                        return@withContext portrait
                    }
                }
            }

            val syntheticDigits = if (isSyntheticGdi) null else cleanSrc?.replace(Regex("[^0-9]"), "")
            val derivedNames =
                buildList {
                    val v = buttonValue?.toIntOrNull()
                    if (v != null && v >= 1000) {
                        val id = v % 100000
                        val alt = v / 100000
                        if (alt >= 2) add("${id}_DUEL_$alt")
                        add("${id}_DUEL")
                        add("$id")
                    }
                    syntheticDigits?.takeIf { it.length in 3..7 }?.let {
                        add("${it}_DUEL")
                        add(it)
                    }
                }.distinct()
            if (context != null && characterName != null) {
                val cid = EraCardImageSource.characterIdByName(context, characterName)
                if (cid != null) {
                    val names =
                        listOf(
                            "${cid}_DUEL.webp",
                            "${cid}_新妻.webp",
                            "${cid}_新妻.png",
                            "${cid}_女仆.webp",
                            "${cid}_女仆.png",
                            "${cid}_SE.png",
                        )
                    val hit =
                        names.firstNotNullOfOrNull { n ->
                            EraCardImageSource.load(context, n, MAX_CARD_DIM)
                                ?: loadFromZip(n, MAX_CARD_DIM)
                        }
                    if (hit != null) {
                        bitmapCache.put(key, hit)
                        return@withContext hit
                    }
                }
            }
            if (derivedNames.isNotEmpty()) {
                val hit =
                    derivedNames.firstNotNullOfOrNull { n ->
                        val name = "$n.webp"
                        (context?.let { EraCardImageSource.load(it, name, MAX_CARD_DIM) })
                            ?: loadFromZip(name, MAX_CARD_DIM)
                    }
                if (hit != null) {
                    bitmapCache.put(key, hit)
                    return@withContext hit
                }
            }
            val zipName = cleanSrc?.substringAfterLast('/').orEmpty()
            val fromZip =
                loadFromZip(zipName, MAX_CARD_DIM)
                    ?: fallbackName?.let { loadFromZip(it, MAX_CARD_DIM) }
            if (fromZip != null) {
                bitmapCache.put(key, fromZip)
                return@withContext fromZip
            }
            if (context != null) {
                val name = cleanSrc?.substringAfterLast('/')
                val fromTree =
                    EraCardImageSource.load(context, name.orEmpty(), MAX_CARD_DIM)
                        ?: fallbackName?.let { EraCardImageSource.load(context, it, MAX_CARD_DIM) }
                if (fromTree != null) {
                    bitmapCache.put(key, fromTree)
                    return@withContext fromTree
                }
            }
            var file: File? = null
            if (!cleanSrc.isNullOrBlank()) {
                val direct =
                    listOf(
                        File(gameDir, "resources/$cleanSrc"),
                        File(gameDir, cleanSrc),
                        File(gameDir, "resources/DUEL/${cleanSrc.substringAfterLast('/')}"),
                    )
                file =
                    direct.firstOrNull { it.isFile }
                        ?: findCaseInsensitive(File(gameDir), "resources/$cleanSrc")
                        ?: findCaseInsensitive(File(gameDir), cleanSrc)
                        ?: findDuelFileByName(
                            gameDir,
                            cleanSrc.substringAfterLast('/').substringBeforeLast('.'),
                        )
            }
            if (file == null && !fallbackName.isNullOrBlank()) {
                file = findDuelFileByName(gameDir, fallbackName)
            }
            val target =
                file ?: run {
                    traceImg(context, "MISS src=$cleanSrc btn=$buttonValue")
                    return@withContext null
                }
            traceImg(context, "HIT src=$cleanSrc btn=$buttonValue file=${target.absolutePath}")
            val bmp = decodeBounded(target, MAX_CARD_DIM) ?: return@withContext null
            bitmapCache.put(key, bmp)
            bmp
        }

    private fun findCaseInsensitive(
        root: File,
        relative: String,
    ): File? {
        var cur = root
        for (seg in relative.split('/', '\\')) {
            if (seg.isEmpty() || seg == ".") continue
            val exact = File(cur, seg)
            cur =
                if (exact.exists()) {
                    exact
                } else {
                    cur.listFiles()?.firstOrNull { it.name.equals(seg, ignoreCase = true) } ?: return null
                }
        }
        return if (cur.isFile) cur else null
    }

    private fun findDuelFileByName(
        gameDir: String,
        targetName: String,
    ): File? {
        val clean = targetName.trim()
        if (clean.isEmpty()) return null
        val resDir =
            File(gameDir).listFiles()?.firstOrNull { it.isDirectory && it.name.equals("resources", true) }
                ?: return null
        val duelDir =
            resDir.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("DUEL", true) }
                ?: return null
        val files =
            duelCache.getOrPut(duelDir.absolutePath) {
                duelDir.walkTopDown().filter { it.isFile }.toList()
            }
        return files.firstOrNull { it.nameWithoutExtension.equals(clean, ignoreCase = true) }
            ?: files.firstOrNull { it.nameWithoutExtension.contains(clean, ignoreCase = true) }
    }

    fun decodeBounded(
        file: File,
        maxDim: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    private fun faceCandidates(
        gameDir: String,
        id: Int,
        nude: Boolean,
    ): List<Pair<String, EraSpriteTarget>> {
        val game = assetsOf(gameDir)
        val prefixes = if (nude) listOf("表情_裸_", "表情_") else listOf("表情_", "表情_裸_")
        val defaultMoods = listOf("通常", "笑い", "発情", "愛撫")
        val out = ArrayList<Pair<String, EraSpriteTarget>>()
        val seenAliases = HashSet<String>()
        for (prefix in prefixes) {
            val fullPrefix = "highres_${id}_$prefix"
            val aliases =
                defaultMoods.map { fullPrefix + it } +
                    game.aliases.keys.filter { alias ->
                        alias.startsWith(fullPrefix, ignoreCase = true) &&
                            (prefix != "表情_" || !alias.startsWith("${fullPrefix}裸_", ignoreCase = true))
                    }.sorted()
            for (alias in aliases) {
                val target = game.aliases[alias] ?: game.aliases[alias.lowercase()] ?: continue
                if (target.crop == null || isDummyFile(target.file)) continue
                if (!seenAliases.add(alias.lowercase())) continue
                out += alias to target
            }
        }
        return out
    }

    private fun isAlt1Alias(alias: String): Boolean =
        alias.startsWith("別立ち_", ignoreCase = true) ||
            alias.startsWith("別立ち1_", ignoreCase = true) ||
            alias.startsWith("別絵_", ignoreCase = true) ||
            alias.startsWith("別絵1_", ignoreCase = true) ||
            alias.startsWith("別顔_", ignoreCase = true) ||
            alias.startsWith("別顔1_", ignoreCase = true)

    private fun packScoreBonus(
        alias: String,
        target: EraSpriteTarget,
        portraitPack: String?,
        variantHints: List<String>,
    ): Int {
        var delta = 0
        val filePath = target.file.invariantSeparatorsPath
        val pack = portraitPack?.trim().orEmpty()
        if (pack.equals("DEFAULT", ignoreCase = true)) {
            if (alias.startsWith("別立ち") || alias.startsWith("別顔") || alias.startsWith("別絵")) {
                delta += 220
            } else if (alias.startsWith("highres_") || alias.startsWith("立ち絵_")) {
                delta -= 260
            }
        } else if (pack.startsWith("ALT:", ignoreCase = true)) {
            val altNum = pack.substringAfter(':').trim()
            val isAlt1 = altNum.isEmpty() || altNum == "1"
            val matchesStand =
                if (isAlt1) {
                    alias.startsWith("別立ち_", true) ||
                        alias.startsWith("別立ち1_", true) ||
                        alias.startsWith("別絵_", true) ||
                        alias.startsWith("別絵1_", true)
                } else {
                    alias.startsWith("別立ち${altNum}_", true) ||
                        alias.startsWith("別絵${altNum}_", true)
                }
            val matchesFace =
                if (isAlt1) {
                    alias.startsWith("別顔_", true) || alias.startsWith("別顔1_", true)
                } else {
                    alias.startsWith("別顔${altNum}_", true)
                }
            when {
                matchesStand -> delta -= 680
                matchesFace -> delta -= 820
                isAlt1 && !alias.startsWith("highres_", true) &&
                    (alias.startsWith("立ち絵_", true) || alias.startsWith("顔絵_", true)) ->
                    delta -= 420
                else -> delta += 220
            }
        } else if (pack.isNotEmpty()) {
            val wantsFace =
                pack.contains("顔絵") || pack.contains("颜绘") ||
                    pack.contains("別顔") || pack.contains("别颜")
            val wantsAlt =
                pack.contains("別立ち") || pack.contains("别立") ||
                    pack.contains("別絵") || pack.contains("別顔") || pack.contains("别颜")
            val wantsDefault =
                pack == "立ち絵" || pack == "立绘" || pack == "默认" || pack == "标准" || pack == "標準"

            val directHit =
                alias.contains(pack, ignoreCase = true) ||
                    filePath.contains(pack, ignoreCase = true)
            when {
                directHit -> delta -= 560
                wantsAlt && isAlt1Alias(alias) -> delta -= 420
                wantsFace && (alias.contains("顔絵") || alias.contains("別顔") || alias.contains("颜绘")) -> delta -= 620
                wantsDefault && (alias.startsWith("highres_") || alias.startsWith("立ち絵_")) -> delta -= 260
            }
            if (!wantsAlt && (alias.startsWith("別立ち") || alias.startsWith("別顔") || alias.startsWith("別絵"))) {
                delta += 80
            }
        } else {
            if (alias.startsWith("別立ち") || alias.startsWith("別顔") || alias.startsWith("別絵")) {
                delta += 80
            }
        }
        for (variant in variantHints) {
            val v = variant.trim()
            if (v.isEmpty()) continue
            val stem = v.removeSuffix("差分").trim()
            val matchesStem =
                stem.length >= 2 &&
                    (alias.contains(stem, ignoreCase = true) || filePath.contains(stem, ignoreCase = true))
            if (alias.contains(v, ignoreCase = true) || filePath.contains(v, ignoreCase = true) || matchesStem) {
                delta -= 90
            }
        }
        return delta
    }

    suspend fun loadPortrait(
        gameDir: String?,
        name: String?,
        charaNoHint: Int? = null,
        heightPx: Int,
        intimate: Boolean = false,
        clothingTag: String? = null,
        preferredMoods: List<String> = emptyList(),
        portraitPack: String? = null,
        variantHints: List<String> = emptyList(),
    ): EraPortrait? =
        withContext(Dispatchers.IO) {
            if (gameDir == null || (name.isNullOrBlank() && charaNoHint == null)) return@withContext null
            statCalls++
            EraTrace.mark("portrait:start $name intimate=$intimate pack=${portraitPack.orEmpty()}")
            val id =
                charaNoHint
                    ?: EraCharaTable.idFor(gameDir, name)
                    ?: resolveCharacterId(gameDir, name)
                    ?: run {
                        report = "$name → id=null（角色表没命中，角色表 ${EraCharaTable.size(gameDir)} 条）"
                        return@withContext null
                    }
            val rawCandidates =
                (
                    portraitCandidates(gameDir, id, intimate, portraitPack) +
                        portraitCandidates(gameDir, id, !intimate, portraitPack)
                ).distinctBy { "${it.first.lowercase()}|${it.second.file.absolutePath}" }
            val hasUnderwearSprite =
                rawCandidates.any { (alias, _) ->
                    alias.contains("下着") || alias.contains("半裸") ||
                        alias.contains("内衣") || alias.contains("バスタオル") || alias.contains("泳")
                }
            val candidates =
                rawCandidates.sortedBy { (alias, target) ->
                    var score = 0
                    val isHighresBody = alias.startsWith("highres_${id}_本体_", ignoreCase = true)
                    val isHighresStanding =
                        alias.startsWith("highres_${id}_立ち絵_", ignoreCase = true) ||
                            alias.startsWith("highres_${id}_立絵_", ignoreCase = true)
                    val isHighresFace =
                        alias.startsWith("highres_${id}_顔絵_", ignoreCase = true) ||
                            alias.startsWith("highres_${id}_颜绘_", ignoreCase = true)
                    val isFaceOnly =
                        isHighresFace ||
                            alias.contains("顔絵") || alias.contains("颜绘") ||
                            alias.startsWith("別顔", ignoreCase = true)
                    val isHighresOther = alias.startsWith("highres_${id}_", ignoreCase = true) && !isHighresFace
                    val isStanding =
                        !isFaceOnly &&
                            (
                                isHighresStanding ||
                                    alias.contains("立ち絵") || alias.contains("立絵") ||
                                    alias.startsWith("別立ち", ignoreCase = true) ||
                                    alias.startsWith("別絵", ignoreCase = true)
                            )

                    when {
                        isHighresBody -> score -= 280
                        isHighresStanding -> score -= 240
                        isHighresOther -> score -= 160
                        isStanding -> score -= 120
                        isFaceOnly -> score += 240
                    }
                    if ((target.crop?.height() ?: 0) >= 400) score -= 40

                    score += packScoreBonus(alias, target, portraitPack, variantHints)

                    val isNudeAlias = alias.contains("_裸") || alias.endsWith("裸")
                    val isUnderwearAlias =
                        alias.contains("下着") || alias.contains("半裸") ||
                            alias.contains("内衣") || alias.contains("バスタオル") || alias.contains("泳")
                    val isClothedAlias =
                        !isNudeAlias && !isUnderwearAlias &&
                            (alias.contains("服") || alias.contains("本体_通常") || alias.contains("普段"))

                    when (clothingTag) {
                        "裸" -> {
                            when {
                                isNudeAlias -> score -= 180
                                isUnderwearAlias -> score -= 80
                                isClothedAlias -> score += 120
                            }
                        }
                        "下着" -> {
                            when {
                                isUnderwearAlias -> score -= 180
                                intimate && !hasUnderwearSprite && isNudeAlias -> score -= 150
                                intimate && isNudeAlias -> score -= 60
                                isClothedAlias -> if (intimate) score += 80 else score -= 120
                                isNudeAlias -> score += 140
                            }
                        }
                        "半裸" -> {
                            when {
                                isUnderwearAlias -> score -= 160
                                isClothedAlias -> score -= 110
                                isNudeAlias -> score += if (intimate) 40 else 160
                            }
                        }
                        else -> {
                            when {
                                isClothedAlias -> score -= 160
                                isUnderwearAlias -> score += 100
                                isNudeAlias -> score += 160
                            }
                        }
                    }

                    val moodIdx = preferredMoods.indexOfFirst { alias.contains(it) }
                    if (moodIdx >= 0) score -= (12 - moodIdx.coerceAtMost(8))
                    score
                }
            if (candidates.isEmpty()) {
                report = "$name → id=$id，没有任何立绘候选（别名 $statAliases 条 / 图片 $statFiles 个）"
                return@withContext null
            }
            val log = StringBuilder("$name → id=$id pack=${portraitPack.orEmpty()}")
            for ((alias, target) in candidates) {
                val resolved = EraResourcePak.resolve(target.file, gameDir)
                val exists = resolved.isFile
                val rect =
                    target.crop?.let { "${it.left},${it.top},${it.width()},${it.height()}" } ?: "无"
                log.append(" | ").append(alias).append(' ').append(target.file.name)
                    .append("(exists=").append(exists).append(") crop=").append(rect)
                if (!exists) continue
                val needsFaceOverlay = alias.contains("_本体_", ignoreCase = true)
                val face =
                    if (needsFaceOverlay) {
                        val nude = alias.contains("裸")
                        val faces = faceCandidates(gameDir, id, nude)
                        faces.sortedBy { (fAlias, _) ->
                            val idx = preferredMoods.indexOfFirst { fAlias.contains(it) }
                            if (idx >= 0) idx else 99
                        }.firstOrNull()
                    } else {
                        null
                    }
                val bmp =
                    if (target.crop == null) {
                        decodeFull(target, heightPx)
                    } else {
                        composePortrait(target, face?.second, heightPx)
                    }
                if (bmp == null) {
                    log.append(" → 解码失败")
                    continue
                }
                if (isBlankBitmap(bmp)) {
                    log.append(" → 空白块(${bmp.width}x${bmp.height})跳过")
                    continue
                }
                if (!isValidPortraitBitmap(bmp)) {
                    log.append(" → 局部碎片(${bmp.width}x${bmp.height})跳过")
                    continue
                }
                cropNote?.let { log.append(" [").append(it).append("]") }
                log.append(" + ").append(face?.first ?: "整图")
                log.append(" → ${bmp.width}x${bmp.height}")
                statHits++
                report = log.toString()
                EraTrace.mark("portrait:ok $alias face=${face?.first} ${bmp.width}x${bmp.height}")
                return@withContext EraPortrait(bmp, alias, target.file, target.crop, face?.first)
            }
            report = "$log | 全部候选都是空白/失败"
            EraTrace.mark("portrait:blank-or-missing id=$id")
            null
        }

    private fun portraitCandidates(
        gameDir: String,
        id: Int,
        intimate: Boolean = false,
        portraitPack: String? = null,
    ): List<Pair<String, EraSpriteTarget>> {
        val out = ArrayList<Pair<String, EraSpriteTarget>>(24)
        hdPortrait(gameDir, id, portraitPack)?.let { (alias, target) -> out += alias to target }
        if (!portraitPack.isNullOrBlank()) {
            hdPortrait(gameDir, id, null)?.let { (alias, target) -> out += alias to target }
        }
        val game = assetsOf(gameDir)
        val bodyOrder =
            if (intimate) {
                listOf("highres_${id}_本体_裸", "highres_${id}_本体_通常")
            } else {
                listOf("highres_${id}_本体_通常", "highres_${id}_本体_裸")
            }
        val preferred =
            bodyOrder +
                listOf(
                    "highres_${id}_立ち絵_立ち絵",
                    "highres_${id}_服_通常",
                    "立ち絵_服_通常_$id",
                    "立ち絵_服_笑顔_$id",
                    "別立ち_服_通常_$id",
                    "別立ち2_服_通常_$id",
                    "highres_${id}_顔絵_顔絵",
                    "顔絵_服_通常_$id",
                    "別顔_服_通常_$id",
                )
        for (alias in preferred) {
            val target = game.aliases[alias] ?: game.aliases[alias.lowercase()] ?: continue
            if (isDummyFile(target.file) || isPartOverlayAlias(alias) || !isValidPortraitCrop(target.crop)) continue
            out += alias to target
        }
        game.byCharaId[id]?.forEach { pair -> out += pair }
        return out.distinctBy { "${it.first.lowercase()}|${it.second.file.absolutePath}" }
    }

    @Suppress("NestedBlockDepth")
    private fun hdPortrait(
        gameDir: String,
        id: Int,
        portraitPack: String? = null,
    ): Pair<String, EraSpriteTarget>? {
        val pack = portraitPack?.trim().orEmpty()
        val safePack =
            pack.takeIf { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && !it.contains("..") }

        // 1) 旧约定：hd_portraits/<pack>/<id>/（如 hd_portraits/ALT:3/2131/通常.png）
        if (safePack != null) {
            val relDir = "hd_portraits/$safePack/$id"
            preferredPortraitFile(File(gameDir, relDir))?.let { return relDir to it }
        }

        // 2) 新约定：hd_portraits/<id>/差分<N>.* / alt<N>.* / <N>.*，供 UI「差分切换」使用
        if (pack.startsWith("ALT:", ignoreCase = true)) {
            val num = pack.substringAfter(':').trim()
            val relDir = "hd_portraits/$id"
            val dir = File(gameDir, relDir)
            if (num.isNotEmpty() && dir.isDirectory) {
                val stems = listOf("差分$num", "差分 $num", "alt$num", "ALT$num", "variant$num", num)
                for (stem in stems) {
                    portraitFileByStem(dir, stem)?.let { return "$relDir/$stem" to it }
                }
                val sub = File(dir, "差分$num")
                preferredPortraitFile(sub)?.let { return "$relDir/差分$num" to it }
            }
        }

        // 3) 默认：hd_portraits/<id>/
        val relDir = "hd_portraits/$id"
        val target = preferredPortraitFile(File(gameDir, relDir)) ?: return null
        return relDir to target
    }

    private fun preferredPortraitFile(dir: File): EraSpriteTarget? {
        if (!dir.isDirectory) return null
        val file =
            listOf("通常.png", "通常.webp", "default.png", "default.webp")
                .map { File(dir, it) }
                .firstOrNull { it.isFile }
                ?: dir.listFiles()
                    ?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXT }
                    ?.minByOrNull { it.name }
                ?: return null
        return EraSpriteTarget(file, null, false)
    }

    private fun portraitFileByStem(
        dir: File,
        stem: String,
    ): EraSpriteTarget? {
        for (ext in IMAGE_EXT) {
            val file = File(dir, "$stem.$ext")
            if (file.isFile) return EraSpriteTarget(file, null, false)
        }
        val hit =
            dir.listFiles()?.firstOrNull {
                it.isFile &&
                    it.extension.lowercase() in IMAGE_EXT &&
                    it.nameWithoutExtension.equals(stem, ignoreCase = true)
            }
        return hit?.let { EraSpriteTarget(it, null, false) }
    }

    fun describePortrait(
        gameDir: String?,
        name: String?,
    ): String {
        if (gameDir == null || name.isNullOrBlank()) return "无角色"
        val id =
            EraCharaTable.idFor(gameDir, name)
                ?: return "$name → id=null（角色表没命中，角色表 ${EraCharaTable.size(gameDir)} 条）"
        val candidates = portraitCandidates(gameDir, id)
        if (candidates.isEmpty()) {
            return "$name → id=$id，没有立绘别名（别名 $statAliases 条 / 图片 $statFiles 个）"
        }
        val (alias, target) = candidates.first()
        val resolved = EraResourcePak.resolve(target.file, gameDir)
        val rect = target.crop?.let { "${it.left},${it.top},${it.width()},${it.height()}" } ?: "无"
        return "$name → id=$id · 候选 ${candidates.size} · $alias · ${target.file.name}" +
            "(exists=${resolved.isFile}) · crop=$rect · ${resolved.absolutePath}"
    }

    private fun isDummyFile(file: File): Boolean {
        val lowered = file.name.lowercase()
        return DUMMY_NAMES.any { lowered.contains(it) }
    }

    private val DUMMY_NAMES = listOf("dummy", "white", "blank", "transparent")

    private fun isBlankBitmap(bmp: Bitmap): Boolean {
        val small =
            runCatching { Bitmap.createScaledBitmap(bmp, BLANK_GRID, BLANK_GRID, true) }.getOrNull()
                ?: return false
        val pixels = IntArray(BLANK_GRID * BLANK_GRID)
        small.getPixels(pixels, 0, BLANK_GRID, 0, 0, BLANK_GRID, BLANK_GRID)
        if (small !== bmp) small.recycle()
        var transparent = 0
        var same = 0
        val first = pixels[0]
        for (p in pixels) {
            if ((p ushr 24) < 40) transparent++
            if (colorNear(p, first)) same++
        }
        if (transparent * 100 >= pixels.size * 97) return true
        return same * 100 >= pixels.size * 98
    }

    private fun colorNear(
        a: Int,
        b: Int,
    ): Boolean {
        val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
        val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return dr * dr + dg * dg + db * db <= 36
    }

    fun clear() {
        bitmapCache.evictAll()
        sheetCache.evictAll()
        assets.clear()
    }
}
