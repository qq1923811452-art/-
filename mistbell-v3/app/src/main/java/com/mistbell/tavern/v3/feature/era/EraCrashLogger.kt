package com.mistbell.tavern.v3.feature.era

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 把未捕获异常写进外部私有目录的 era-crash.log，并额外落一份到公共「下载」目录。
 *
 * 引擎跑在 :era 子进程、崩溃不一定留下可见痕迹；加上真机没有 adb 时，
 * 这是唯一能拿到 Java 层崩溃栈的手段。
 *
 * 落 Download 的原因：Android/data 下的文件普通工具读不到，
 * 而 `mistbell-crash-*.txt` 放在 Download 里可以直接翻出来看。
 */
internal object EraCrashLogger {
    const val FILE_NAME = "era-crash.log"

    private const val DOWNLOAD_PREFIX = "mistbell-crash-"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val text =
                buildString {
                    appendLine("=== ${System.currentTimeMillis()} thread=${thread.name}")
                    appendLine(Log.getStackTraceString(error))
                    appendLine("--- 面包屑（最后走的几步）---")
                    appendLine(EraTrace.dump())
                }
            runCatching {
                val dir = app.getExternalFilesDir(null) ?: app.filesDir
                File(dir, FILE_NAME).appendText(text)
            }
            runCatching { saveToDownloads(app, text) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** 公共下载目录里再存一份，崩溃栈才拿得出来。 */
    private fun saveToDownloads(
        context: Context,
        text: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val values =
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$DOWNLOAD_PREFIX${System.currentTimeMillis()}.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
        val uri =
            context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return
        context.contentResolver.openOutputStream(uri)?.use { output ->
            output.write(text.toByteArray())
            output.flush()
        }
    }
}
