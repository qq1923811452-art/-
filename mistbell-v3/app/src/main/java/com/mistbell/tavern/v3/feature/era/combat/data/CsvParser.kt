@file:Suppress(
    "CyclomaticComplexMethod",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.combat.data

import java.io.File

/**
 * 轻量零依赖 CSV 解析器：
 * - 自动剥离 UTF-8 BOM
 * - 支持双引号包裹含逗号/换行的字段及 "" 转义
 * - 忽略空行与 # 开头注释行
 * - 按表头列名映射为 Map<String, String>，后续加新列完全向后兼容
 */
object CsvParser {
    fun parseFile(file: File): List<Map<String, String>> {
        if (!file.exists() || !file.isFile) return emptyList()
        return parseText(file.readText(Charsets.UTF_8))
    }

    fun parseText(raw: String): List<Map<String, String>> {
        val text = raw.removePrefix("\uFEFF")
        val rows = splitRows(text)
        if (rows.isEmpty()) return emptyList()

        val headers = rows.first().map { it.trim() }
        if (headers.all { it.isEmpty() }) return emptyList()

        val result = ArrayList<Map<String, String>>(rows.size)
        for (i in 1 until rows.size) {
            val cols = rows[i]
            if (cols.isEmpty() || (cols.size == 1 && cols[0].isBlank())) continue
            if (cols[0].trimStart().startsWith("#")) continue
            val map = LinkedHashMap<String, String>(headers.size)
            for (c in headers.indices) {
                val key = headers[c]
                if (key.isNotEmpty()) {
                    map[key] = cols.getOrNull(c)?.trim().orEmpty()
                }
            }
            result += map
        }
        return result
    }

    private fun splitRows(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var currentRow = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val len = text.length

        while (i < len) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow += field.toString()
                        field.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < len && text[i + 1] == '\n') i++
                        currentRow += field.toString()
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) rows += currentRow
                        currentRow = ArrayList()
                    }
                    '\n' -> {
                        currentRow += field.toString()
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) rows += currentRow
                        currentRow = ArrayList()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow += field.toString()
            if (currentRow.any { it.isNotBlank() }) rows += currentRow
        }
        return rows
    }
}
