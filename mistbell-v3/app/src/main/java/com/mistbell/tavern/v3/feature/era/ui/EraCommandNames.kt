@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.era.ui

import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 游戏 CSV 里的「编号 → 名称」表。
 *
 * era 系列把指令编号写在 CSV 里（`CSV/COMF.csv` 这类），格式基本是
 * `编号,名称,...`，也可能带表头。这里统一扫 `CSV` 目录下所有 csv，
 * 只收「第一列是整数」的行，拿第二列当名字。
 *
 * 用途：当按钮文本里只有数字（没有名字）时，用它补上可读的名字。
 */
internal object EraCommandNames {
    private val cache = ConcurrentHashMap<String, Map<Long, String>>()

    fun lookup(
        gameDir: String?,
        id: Long,
    ): String? {
        if (gameDir == null) return null
        return cache.getOrPut(gameDir) { load(gameDir) }[id]
    }

    private fun load(gameDir: String): Map<Long, String> {
        val map = HashMap<Long, String>()
        val csvDirs = listOf(File(gameDir, "CSV"), File(gameDir, "csv"))
        for (dir in csvDirs) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.filter { it.isFile && it.extension.equals("csv", true) }?.forEach { file ->
                runCatching {
                    file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        for (line in lines) {
                            if (line.isBlank() || line.startsWith(";")) continue
                            val cols = line.split(',')
                            if (cols.size < 2) continue
                            val id = cols[0].trim().toLongOrNull() ?: continue
                            val name = cols[1].trim().trim('"')
                            if (name.isNotEmpty() && !map.containsKey(id)) map[id] = name
                        }
                    }
                }.onFailure { Log.w("EraCsv", "读取 ${file.name} 失败: $it") }
            }
        }
        return map
    }

    fun clear() = cache.clear()
}
