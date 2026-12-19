package com.mistbell.tavern.v3.feature.era

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.ConcurrentHashMap

/**
 * 用户自选的 DUEL 卡图目录（SAF 授权，无需 MANAGE_EXTERNAL_STORAGE）。
 *
 * eraOCG 剧本用 `<img src='DUEL/1645.png'>` 指卡图，但游戏是 ZIP 导入的、图不在本地目录里，
 * 所以允许玩家直接把游戏自己的 `resources/DUEL` 选进来，按文件名补图。
 * 只用 ContentResolver + DocumentsContract，不引入额外依赖。
 */
internal object EraCardImageSource {
    private const val PREFS = "era_ui"
    private const val KEY_TREE = "duel_tree_uri"

    private val index = ConcurrentHashMap<String, Uri>()

    fun treeUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun setTree(
        context: Context,
        uri: Uri?,
    ) {
        index.clear()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .apply { if (uri == null) remove(KEY_TREE) else putString(KEY_TREE, uri.toString()) }
            .apply()
    }

    fun displayName(context: Context): String? {
        val tree = treeUri(context) ?: return null
        return runCatching {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
            context.contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    private fun ensureIndex(context: Context) {
        if (index.isNotEmpty()) return
        val tree = treeUri(context) ?: return
        runCatching {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            // 递归遍历（最多 3 层）：选游戏根目录或直接选 DUEL 目录都能用
            walk(context, tree, rootId, 0)
        }
    }

    private fun walk(
        context: Context,
        tree: Uri,
        parentId: String,
        depth: Int,
    ) {
        if (depth > 6) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        context.contentResolver
            .query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null,
                null,
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(context, tree, docId, depth + 1)
                    } else {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                        index.putIfAbsent(name.lowercase(), uri)
                        index.putIfAbsent(name.substringBeforeLast('.').lowercase(), uri)
                    }
                }
            }
    }

    /**
     * 从索引到的角色 CSV 文件名反推角色编号：`Chara5510 蓬莱山 輝夜.csv` → 5510。
     * OCG 的 <img> 只有精灵名，没有文件名，只能靠当时的角色名回到编号。
     */
    fun characterIdByName(
        context: Context,
        name: String?,
    ): Int? {
        if (name.isNullOrBlank()) return null
        ensureIndex(context)
        val target = name.replace(" ", "").replace("　", "").lowercase()
        val regex = Regex("""chara(\d{3,6})[ _](.+)\.csv$""")
        return index.keys.asSequence()
            .mapNotNull { key -> regex.find(key)?.let { it.groupValues[1].toIntOrNull() to it.groupValues[2] } }
            .firstOrNull { (_, n) ->
                val nn = n.replace(" ", "").replace("　", "").lowercase()
                nn == target || nn.contains(target) || target.contains(nn)
            }
            ?.first
    }

    /** 按文件名（含换扩展名）找图并解码，失败返回 null。 */
    fun load(
        context: Context,
        fileName: String,
        maxDim: Int,
    ): Bitmap? {
        if (fileName.isBlank()) return null
        ensureIndex(context)
        val base = fileName.substringBeforeLast('.').lowercase()
        val candidates =
            listOf(fileName.lowercase(), base, "$base.png", "$base.webp", "$base.jpg", "$base.jpeg")
        val uri = candidates.firstNotNullOfOrNull { index[it] } ?: return null
        return runCatching {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
            resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    },
                )
            }
        }.getOrNull()
    }
}
