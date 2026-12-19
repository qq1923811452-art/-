@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import java.io.File

/**
 * 从背景图取一个「环境主色」：缩到 8×8 取平均，够用且几乎不耗时。
 * 立绘叠一层极轻的 Multiply 就能融进夜景，不再是「大白天贴纸」。
 */
internal object EraAmbient {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Color>()

    fun of(file: File?): Color? {
        if (file == null) return null
        cache[file.absolutePath]?.let { return it }
        if (!file.isFile) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 64) sample *= 2
            val bmp =
                BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.RGB_565
                    },
                ) ?: return null
            val small = Bitmap.createScaledBitmap(bmp, 8, 8, true)
            val pixels = IntArray(64)
            small.getPixels(pixels, 0, 8, 0, 0, 8, 8)
            var r = 0
            var g = 0
            var b = 0
            for (p in pixels) {
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                b += p and 0xFF
            }
            val color = Color(r / 64, g / 64, b / 64).also { cache[file.absolutePath] = it }
            if (small !== bmp) small.recycle()
            bmp.recycle()
            color
        }.getOrNull()
    }
}
