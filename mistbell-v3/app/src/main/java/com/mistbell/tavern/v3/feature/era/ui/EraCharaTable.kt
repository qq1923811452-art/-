@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap

/**
 * 原版游戏角色名 → 角色号。
 * 1. 正则严格使用 `[-_\s]`，防止 Android ICU Regex Range 异常导致读档闪退（防复发 #10）；
 * 2. 排除 9001..9999 自建角色 CSV；
 * 3. 按角色号降序/现代正作优先写入单字简称（如「舞」优先指向 122 号丁礼田舞而非 18 号旧作舞，彻底解决 #4）。
 */
internal object EraCharaTable {
    private val cache = ConcurrentHashMap<String, Map<String, Int>>()

    /** 注意：`[-_\s]` 中 `-` 必须在首位，严禁写成 `[_-\s]` 否则 Android ICU 正则引擎会抛 PatternSyntaxException */
    private val CHARA_FILE = Regex("""(?i)^chara[-_\s]*0*(\d+)(?:[\s_-]+(.+))?$""")

    fun idFor(
        gameDir: String?,
        name: String?,
    ): Int? {
        if (gameDir == null || name.isNullOrBlank()) return null
        val table = tableOf(gameDir)
        val key = normalize(name)
        if (key.isEmpty()) return null
        table[key]?.let { return it }
        if (key.contains('・')) {
            for (part in key.split('・')) {
                if (part.isNotEmpty()) table[part]?.let { return it }
            }
        }
        val tail = key.takeLast(2)
        if (tail.length == 2) {
            table[tail]?.let { return it }
            val byTail = table.entries.filter { it.key.contains(tail) }
            if (byTail.size == 1) return byTail.first().value
        }
        val head = key.take(2)
        if (head.length == 2) {
            table[head]?.let { return it }
            val byHead = table.entries.filter { it.key.contains(head) }
            if (byHead.size == 1) return byHead.first().value
        }
        if (key.length >= 2) {
            val fuzzy =
                table.entries
                    .filter { (k, _) -> k.length >= 2 && (k.contains(key) || key.contains(k)) }
                    .maxByOrNull { it.key.length }
            if (fuzzy != null) return fuzzy.value
        }
        return null
    }

    fun idForExact(
        gameDir: String?,
        name: String?,
    ): Int? {
        if (gameDir == null || name.isNullOrBlank()) return null
        val key = normalize(name)
        if (key.isEmpty()) return null
        return tableOf(gameDir)[key]
    }

    fun size(gameDir: String?): Int {
        if (gameDir == null) return 0
        return tableOf(gameDir).size
    }

    private val KANJI_FOLD =
        mapOf(
            '輝' to '辉', '霊' to '灵', '夢' to '梦', '東' to '东', '風' to '风',
            '紅' to '红', '藍' to '蓝', '鈴' to '铃', '愛' to '爱', '華' to '华',
            '聖' to '圣', '蓮' to '莲', '諏' to '诹', '訪' to '访', '隠' to '隐',
            '駒' to '驹', '龍' to '龙', '麗' to '丽', '姫' to '姬', '優' to '优',
            '曇' to '昙', '純' to '纯', '豊' to '丰', '綿' to '绵', '鳥' to '鸟',
            '雲' to '云', '輪' to '轮', '覚' to '觉', '覺' to '觉', '戀' to '恋',
            '傘' to '伞', '響' to '响', '針' to '针', '蛮' to '蛮', '蠻' to '蛮',
            '桜' to '樱', '櫻' to '樱', '黒' to '黑', '悪' to '恶', '雛' to '雏',
            '萊' to '莱', '烏' to '乌', '儀' to '仪', '橋' to '桥', '獣' to '兽',
            '紗' to '纱', '蘇' to '苏', '聡' to '聪', '見' to '见', '蘭' to '兰',
            '爾' to '尔', '羅' to '罗', '瓔' to '璎', '潤' to '润', '徳' to '德',
            '須' to '须', '飯' to '饭', '綱' to '纲', '孫' to '孙', '頭' to '头',
            '無' to '无', '劍' to '剑', '剣' to '剑', '鐵' to '铁', '鉄' to '铁',
        )

    private fun foldKanji(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(KANJI_FOLD[ch] ?: ch)
        return sb.toString()
    }

    private fun normalize(raw: String): String {
        val stripped =
            raw.trim()
                .substringBefore("同行中")
                .substringBefore("帯同中")
                .substringBefore("随行中")
                .replace(" ", "")
                .replace("\u3000", "")
                .replace("\t", "")
                .replace("·", "・")
                .replace("･", "・")
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removeSurrounding("【", "】")
                .trim('[', ']', '［', '］', '【', '】')
                .trimStart('★', '☆', '●', '○', '♥', '♡', '◇', '◆')
                .trim()
        return foldKanji(stripped)
    }

    private fun tableOf(gameDir: String): Map<String, Int> {
        cache[gameDir]?.let { return it }
        val loaded = load(gameDir)
        if (loaded.isNotEmpty()) cache[gameDir] = loaded
        return loaded
    }

    private fun load(gameDir: String): Map<String, Int> {
        val map = HashMap<String, Int>()
        val root = File(gameDir)
        if (!root.isDirectory) return map
        val csvDirs = listOf(File(root, "CSV"), File(root, "csv")).filter { it.isDirectory }
        for (dir in csvDirs) {
            dir.walkTopDown()
                .filter {
                    it.isFile &&
                        it.extension.equals("csv", true) &&
                        !it.nameWithoutExtension.endsWith("_Custom", ignoreCase = true)
                }
                .forEach { file ->
                    runCatching { parse(file, map) }
                        .onFailure { Log.w("EraCsv", "角色表 ${file.name} 解析失败: $it") }
                }
        }
        Log.i("EraChara", "角色名表 ${map.size} 条 / ${map.values.toSet().size} 个角色")
        return map
    }

    private fun parse(
        file: File,
        out: MutableMap<String, Int>,
    ) {
        val match = CHARA_FILE.matchEntire(file.nameWithoutExtension)
        var id = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        val isCharaCsv = match != null || file.parentFile?.name?.equals("Chara", ignoreCase = true) == true
        val names = ArrayList<String>(6)
        match?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { names += it }

        val text = decode(file.readBytes())
        var hasCharaHeader = false
        for (rawLine in text.lineSequence()) {
            val line = rawLine.removePrefix("\uFEFF").substringBefore(';').trim()
            if (line.isEmpty()) continue
            val cells = line.split(',').map { it.trim().trim('"') }
            if (cells.size < 2) continue
            when (cells[0]) {
                "番号" -> id = cells[1].toIntOrNull() ?: id
                "名前", "呼び名", "呼び名2", "呼び名２", "あだ名", "略称", "愛称", "爱称", "名称" -> {
                    hasCharaHeader = true
                    cells[1].takeIf { it.isNotEmpty() }?.let { names += it }
                }
            }
        }

        if (!isCharaCsv && !hasCharaHeader) return
        val charaId = id ?: return
        // _Custom.csv 已在目录扫描时排除，这里不再一刀切拦截 9001..9999，避免误杀 eraOCG2 自带角色
        if (charaId <= 0) return
        val hasCompoundFullName = names.any { it.contains(' ') || it.contains('\u3000') || it.length >= 3 }
        for (name in names) {
            put(out, name, charaId, minLen = 1, preferOverwriteSingle = hasCompoundFullName)
            for (part in name.split(' ', '\u3000', '・', '·', '･')) {
                put(out, part, charaId, minLen = 2, preferOverwriteSingle = false)
            }
        }
    }

    private fun put(
        out: MutableMap<String, Int>,
        raw: String,
        id: Int,
        minLen: Int = 2,
        preferOverwriteSingle: Boolean = false,
    ) {
        val key = normalize(raw)
        if (key.length < minLen) return
        val existing = out[key]
        // 若单字称呼冲突（如 18 号旧作「舞」与 122 号「丁礼田 舞」的简称「舞」），优先采用有完整姓氏的正作角色
        if (existing == null || (key.length == 1 && preferOverwriteSingle && existing in 17..23 && id > 30)) {
            out[key] = id
        }
    }

    private fun decode(bytes: ByteArray): String {
        val utf16Bom =
            bytes.size >= 2 &&
                (
                    (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                        (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
                )
        val body =
            when {
                bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                    bytes.copyOfRange(3, bytes.size)
                utf16Bom -> bytes.copyOfRange(2, bytes.size)
                else -> bytes
            }
        val sample = minOf(body.size, 64)
        var zeros = 0
        for (i in 0 until sample) if (body[i] == 0.toByte()) zeros++
        val maybeUtf16 = sample >= 4 && zeros * 4 >= sample
        val order =
            when {
                utf16Bom -> listOf(Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.UTF_8, shiftJis(), gbk())
                maybeUtf16 -> listOf(Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.UTF_8, shiftJis(), gbk())
                else -> listOf(Charsets.UTF_8, shiftJis(), gbk())
            }
        for (charset in order) {
            val text =
                runCatching {
                    charset
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(body))
                        .toString()
                }.getOrNull()
            if (text != null && !text.contains('\uFFFD') && text.none { it == '\u0000' }) return text
        }
        return String(body, Charsets.UTF_8)
    }

    private fun shiftJis(): Charset = runCatching { Charset.forName("Shift_JIS") }.getOrDefault(Charsets.US_ASCII)

    private fun gbk(): Charset = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)

    fun clear() = cache.clear()
}
