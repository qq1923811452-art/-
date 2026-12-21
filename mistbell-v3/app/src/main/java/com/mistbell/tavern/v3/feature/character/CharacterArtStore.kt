@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.character

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Which picture of a character is being stored. */
enum class CharacterArtKind(val suffix: String) {
    Avatar("avatar"),
    Portrait("portrait"),
    Expression("expression"),
}

/**
 * Private-file store for per-character artwork.
 *
 * Content-addressed files keep same-name cards independent and make artwork replacement observable
 * to Compose readers. Identical images share a file without overwriting another card's artwork.
 */
class CharacterArtStore(private val directory: File) {
    fun save(
        kind: CharacterArtKind,
        characterName: String,
        bytes: ByteArray,
    ): String {
        require(characterName.isNotBlank()) { "Character name is required." }
        require(bytes.isNotEmpty()) { "Character art data is empty." }
        require(bytes.size <= MAX_ART_BYTES) { "图片超过 8 MiB 限制。" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法解码所选图片。" }
        check(directory.isDirectory || directory.mkdirs()) { "Character art directory could not be created." }
        val fileName = characterArtFileName(kind, bytes)
        val target = File(directory, fileName)
        val temporary = File(directory, "$fileName.${UUID.randomUUID()}.tmp")
        var moved = false
        try {
            temporary.writeBytes(bytes)
            check(temporary.renameTo(target)) { "Character art could not be stored." }
            moved = true
        } finally {
            if (!moved) runCatching { temporary.delete() }
        }
        CharacterArtMemory.remember(directory, fileName, bytes)
        return fileName
    }

    fun load(fileName: String?): ByteArray? {
        val file = safeFile(fileName) ?: return null
        return runCatching {
            if (file.isFile && file.length() in 1..MAX_ART_BYTES.toLong()) file.readBytes() else null
        }.getOrNull()
    }

    fun exists(fileName: String?): Boolean = safeFile(fileName)?.isFile == true

    fun delete(fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        CharacterArtMemory.forget(directory, fileName)
        return runCatching { safeFile(fileName)?.delete() == true }.getOrDefault(false)
    }

    private fun safeFile(fileName: String?): File? =
        fileName?.takeIf { it.isNotBlank() && it == File(it).name && it != "." && it != ".." }
            ?.let { File(directory, it) }

    private fun characterArtFileName(
        kind: CharacterArtKind,
        bytes: ByteArray,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.joinToString("") { byte -> "%02x".format(byte) }
        return "$hex-${kind.suffix}.img"
    }

    companion object {
        /** Directory under `filesDir` shared by every reader in the app. */
        const val DIRECTORY_NAME = "characters/art"
        const val MAX_ART_BYTES = 8 * 1024 * 1024

        fun directoryOf(filesDir: File): File = File(filesDir, DIRECTORY_NAME)
    }
}

/**
 * Process-wide bounded cache of artwork bytes. Missing files are cached as misses to stop repeated
 * disk probes, and the byte budget prevents a large library from retaining every original image.
 */
object CharacterArtMemory {
    private val cache =
        object : LruCache<String, ByteArray>(16 * 1024 * 1024) {
            override fun sizeOf(
                key: String,
                value: ByteArray,
            ): Int = value.size.coerceAtLeast(1)
        }

    private fun scopedKey(
        directory: File,
        fileName: String,
    ): String {
        val dirPath = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
        return "$dirPath/$fileName"
    }

    fun peek(fileName: String?): ByteArray? = fileName?.let { cache.get(it)?.takeIf(ByteArray::isNotEmpty) }

    fun getOrLoad(
        filesDir: File,
        fileName: String?,
    ): ByteArray? =
        fileName?.let { name ->
            val dir = CharacterArtStore.directoryOf(filesDir)
            val key = scopedKey(dir, name)
            (
                cache.get(key) ?: CharacterArtStore(dir).load(name)
                    .also { cache.put(key, it ?: MISS) }
            )?.takeIf(ByteArray::isNotEmpty)
        }

    fun remember(
        directory: File,
        fileName: String,
        bytes: ByteArray,
    ) {
        cache.put(scopedKey(directory, fileName), bytes)
    }

    fun remember(
        fileName: String,
        bytes: ByteArray,
    ) {
        cache.put(fileName, bytes)
    }

    fun forget(
        directory: File,
        fileName: String,
    ) {
        cache.remove(scopedKey(directory, fileName))
        cache.remove(fileName)
    }

    fun forget(fileName: String) {
        cache.remove(fileName)
    }

    fun clear() {
        cache.evictAll()
    }

    private val MISS = ByteArray(0)
}

/** Loads and downsamples an image away from the UI thread. */
suspend fun loadCharacterArtBitmap(
    filesDir: File,
    fileName: String?,
    maxDimensionPx: Int,
): ImageBitmap? =
    withContext(Dispatchers.IO) {
        val bytes = CharacterArtMemory.getOrLoad(filesDir, fileName) ?: return@withContext null
        decodeCharacterArt(bytes, maxDimensionPx)?.asImageBitmap()
    }

/** Decodes artwork bytes with a power-of-two sample size and EXIF orientation correction. */
internal fun decodeCharacterArt(
    bytes: ByteArray,
    maxDimensionPx: Int,
): Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDimensionPx || bounds.outHeight / sampleSize > maxDimensionPx) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        applyExifOrientation(bytes, decoded)
    }.getOrNull()

@Suppress("CyclomaticComplexMethod")
internal fun applyExifOrientation(
    bytes: ByteArray,
    bitmap: Bitmap,
): Bitmap {
    val orientation =
        runCatching {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        else -> return bitmap
    }
    return runCatching {
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        rotated
    }.getOrDefault(bitmap)
}

/**
 * Downsamples character artwork or chat photos to a bounded image payload suitable for LiteRT-LM's
 * `InputData.Image`, preserving PNG transparency when alpha is present and using JPEG otherwise.
 */
internal fun encodeCharacterArtForVision(
    bytes: ByteArray,
    maxDimensionPx: Int = 512,
): ByteArray? =
    runCatching {
        val bitmap = decodeCharacterArt(bytes, maxDimensionPx) ?: return@runCatching null
        try {
            val output = ByteArrayOutputStream()
            val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (format == Bitmap.CompressFormat.PNG) 100 else 90
            bitmap.compress(format, quality, output)
            output.toByteArray().takeIf(ByteArray::isNotEmpty)
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()
