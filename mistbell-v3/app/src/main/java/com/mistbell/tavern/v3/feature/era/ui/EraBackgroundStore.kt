@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.era.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 玩家自备的场景背景图（AI 出的图）。
 *
 * 位置：App 里选一个文件夹（SAF 授权一次即持久化），把图丢进去就行。
 * 命名：
 *   `博丽神社.jpg`        按地点
 *   `博丽神社_夜.png`     可选：时段变体（昼 / 夜）
 *   `default.jpg`         兜底，找不到地点时用
 * 支持 jpg / jpeg / png / webp。
 *
 * 查找顺序：`地点_时段` → `地点` → `地区`（「樱花道的鸟居」→「樱花道」）→ `default`。
 */
internal object EraBackgroundStore {
    private const val PREFS = "era_backgrounds"
    private const val KEY_CUSTOM = "custom_image_path"

    /** 玩家自己选的一张背景图（复制到应用私有目录，重启仍生效）。 */
    fun customPath(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM, null)
            ?.takeIf { File(it).isFile }

    fun setCustomPath(
        context: Context,
        path: String?,
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .apply { if (path == null) remove(KEY_CUSTOM) else putString(KEY_CUSTOM, path) }
            .apply()
    }

    /** 把系统选择器给的图片复制进私有目录并返回路径。 */
    fun importCustomImage(
        context: Context,
        uri: android.net.Uri,
    ): String? =
        runCatching {
            val dir = File(context.filesDir, "custom-bg").apply { mkdirs() }
            val out = File(dir, "custom_${System.currentTimeMillis()}.img")
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }
            } ?: return null
            out.absolutePath
        }.getOrNull()

    private const val KEY_TREE = "tree_uri"

    /** 目录列表缓存：同一个 folder 名表 60 秒内不重查。 */
    private val nameCache = ConcurrentHashMap<String, CachedListing>()

    private data class CachedListing(
        val names: List<String>,
        val at: Long,
    )

    private val EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp")

    fun folder(context: Context): String? = prefs(context).getString(KEY_TREE, null)

    fun setFolder(
        context: Context,
        uri: Uri?,
    ) {
        prefs(context).edit().putString(KEY_TREE, uri?.toString()).apply()
        nameCache.clear()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 找一张背景：返回可直接给 Coil/自定义解码用的 Uri。
     * @param scene 地点名（可能带「的XX」后缀）
     * @param nocturnal 是否夜间
     */
    fun find(
        context: Context,
        scene: String?,
        nocturnal: Boolean,
    ): Uri? {
        val tree = folder(context) ?: return null
        val names = listNames(context, tree) ?: return null
        if (names.isEmpty()) return null
        val candidates = buildCandidates(scene, nocturnal)
        for (candidate in candidates) {
            for (ext in EXTENSIONS) {
                val hit = names.firstOrNull { it.equals(candidate + ext, ignoreCase = true) }
                if (hit != null) return docUri(tree, context, hit)
            }
        }
        return null
    }

    /**
     * 游戏目录里的 `backgrounds/`（兼容 `bg/`）：按地点名匹配，夜里优先 `_夜`。
     * 这条路不需要任何系统授权，比 SAF 选目录顺畅得多。
     */
    fun findInGame(
        gameDir: String?,
        scene: String?,
        nocturnal: Boolean,
    ): File? {
        if (gameDir == null || scene.isNullOrBlank()) return null
        val key = normalizeName(scene)
        if (key.length < 2) return null
        for (dirName in listOf("backgrounds", "bg", "背景")) {
            val dir = File(gameDir, dirName)
            if (!dir.isDirectory) continue
            val files =
                dir.listFiles()
                    ?.filter { it.isFile && EXTENSIONS.any { ext -> it.name.endsWith(ext, ignoreCase = true) } }
                    ?.filter { normalizeName(it.nameWithoutExtension).contains(key) }
                    .orEmpty()
            if (files.isEmpty()) continue
            if (nocturnal) {
                files.firstOrNull { it.nameWithoutExtension.contains("夜") || it.nameWithoutExtension.contains("night") }
                    ?.let { return it }
            }
            files.firstOrNull { !it.nameWithoutExtension.contains("夜") && !it.nameWithoutExtension.contains("night") }
                ?.let { return it }
            return files.first()
        }
        return null
    }

    /** 游戏目录 backgrounds/ 下的全部图片，给应用内画廊用。 */
    fun listInGame(gameDir: String?): List<File> {
        if (gameDir == null) return emptyList()
        return listOf("backgrounds", "bg", "背景")
            .map { File(gameDir, it) }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles()?.toList().orEmpty() }
            .filter { it.isFile && EXTENSIONS.any { ext -> it.name.endsWith(ext, ignoreCase = true) } }
            .sortedBy { it.name }
    }

    private fun normalizeName(raw: String): String = raw.replace(" ", "").replace("·", "").replace("・", "").replace("　", "")

    private fun buildCandidates(
        scene: String?,
        nocturnal: Boolean,
    ): List<String> {
        val result = ArrayList<String>()
        val suffix = if (nocturnal) "_夜" else "_昼"
        if (!scene.isNullOrBlank()) {
            val clean = scene.trim()
            result += clean + suffix
            result += clean
            // 「樱花道的鸟居」→「樱花道」「鸟居」
            if (clean.contains('的')) {
                val head = clean.substringBefore('的')
                val tail = clean.substringAfter('的')
                result += head + suffix
                result += head
                if (tail.length >= 2) result += tail
            }
            // 「蓬莱山 辉夜」这种带空格的，取第一段
            if (clean.contains(' ')) result += clean.substringBefore(' ')
        }
        result += "default$suffix"
        result += "default"
        return result
    }

    private fun listNames(
        context: Context,
        tree: String,
    ): List<String>? {
        val cached = nameCache[tree]
        if (cached != null && System.currentTimeMillis() - cached.at < 60_000L) return cached.names
        return try {
            val treeUri = Uri.parse(tree)
            val children =
                DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri),
                )
            val names = ArrayList<String>()
            context.contentResolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let { names += it }
                }
            }
            nameCache[tree] = CachedListing(names, System.currentTimeMillis())
            names
        } catch (e: Exception) {
            Log.w("EraBg", "读取背景目录失败: $e")
            null
        }
    }

    /** 按显示名找子文档 Uri（树里的文件）。 */
    private fun docUri(
        tree: String,
        context: Context,
        displayName: String,
    ): Uri? {
        return try {
            val treeUri = Uri.parse(tree)
            val children =
                DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri),
                )
            var docId: String? = null
            context.contentResolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1).equals(displayName, ignoreCase = true)) {
                        docId = cursor.getString(0)
                        break
                    }
                }
            }
            docId?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it) }
        } catch (e: Exception) {
            Log.w("EraBg", "定位背景文件失败: $e")
            null
        }
    }

    fun clearCache() = nameCache.clear()
}

/** 把玩家自备的场景图铺满舞台；没配或没图就什么都不画（保留游戏自带背景）。 */
@Composable
internal fun EraCustomBackground(
    scene: String?,
    nocturnal: Boolean,
    refreshKey: Int,
    gameDir: String? = null,
    manualPath: String? = null,
) {
    // 优先：手动锁定的那张；其次按地点名在 backgrounds/ 里匹配（都不需要系统授权）
    val local =
        remember(gameDir, scene, nocturnal, refreshKey, manualPath) {
            manualPath?.let { path -> File(path).takeIf { it.isFile } }
                ?: EraBackgroundStore.findInGame(gameDir, scene, nocturnal)
        }
    if (local != null) {
        val localBitmap by
            produceState<Bitmap?>(initialValue = null, local.absolutePath) {
                value =
                    withContext(Dispatchers.IO) {
                        runCatching { BitmapFactory.decodeFile(local.absolutePath) }.getOrNull()
                    }
            }
        localBitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(0.92f),
            )
        }
        return
    }

    val context = LocalContext.current
    val uri = remember(scene, nocturnal, refreshKey) { EraBackgroundStore.find(context, scene, nocturnal) }
    if (uri == null) return
    val bitmap by
        produceState<Bitmap?>(initialValue = null, uri) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                }
        }
    bitmap?.let { bmp ->
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().alpha(0.92f),
        )
    }
}
