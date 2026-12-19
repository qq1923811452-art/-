@file:Suppress("MagicNumber", "ReturnCount", "CyclomaticComplexMethod")

package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** CSV/STR.CSV(室内 1..99 & 8001..9199 与外出 6001..6119 分表隔离) + ERB/DIM.ERH + ERB/MOVEMENTS 地点常量表。 */
internal object EraPlaceTable {
    private val cache = ConcurrentHashMap<String, Map<String, Int>>()
    private val reverseCache = ConcurrentHashMap<String, Map<Int, String>>()
    private val outdoorReverseCache = ConcurrentHashMap<String, Map<Int, String>>()

    private val STR_ROOM_REGEX = Regex("""^\s*(\d{1,4})\s*,\s*([^,\r\n;]+)""")
    private val DIM_CONST_REGEX = Regex("""^\s*#DIM\s+CONST\s+([^\s=]+)\s*=\s*(\d+)\s*$""")
    private val PREFIXED_PLACE_REGEX = Regex("""^P(\d{1,4})_?(.+)$""")
    private val CASE_ROOM_ID_REGEX = Regex("""^\s*CASE\s+(\d{1,4})\s*$""", RegexOption.IGNORE_CASE)
    private val RETURNF_PLACE_REGEX = Regex("""^\s*RETURNF\s+"([^"\r\n]{2,20})"\s*$""", RegexOption.IGNORE_CASE)
    private val MASTER_MACRO_REGEX = Regex("""%(?:CALLNAME|NAME):MASTER%""", RegexOption.IGNORE_CASE)

    private val NON_PLACE_CONST_KEYWORDS =
        listOf(
            "上限", "最大", "最小", "默认", "不可", "颜色", "色彩", "服装", "衣装", "内衣",
            "料理", "天气", "气候", "季节", "素质", "能力", "刻印", "经验", "调试", "测试",
            "日志", "开关", "模式", "标志", "编号", "数量", "人数", "倍率", "系数", "概率",
            "判定", "状态", "类型", "种类", "版本", "窗口", "字体", "画像", "立绘", "差分",
            "音乐", "音效", "指令", "命令", "菜单", "按钮", "分页", "存档", "读档",
        )
    private val EXTRA_ROOM_SUFFIXES =
        listOf(
            "所", "橱", "户", "床", "棚", "坛", "径", "巷", "坡", "岸", "滩",
            "原", "林", "园", "苑", "轩", "斋", "居", "舍", "庵", "祠", "观",
            "塔", "梯", "井", "灶", "笼", "籠", "部屋", "縁側", "台所", "風呂",
        )
    private val JP_ROOM_TRANSLATIONS =
        mapOf(
            "縁側" to "走廊",
            "神社縁側" to "神社走廊",
            "台所" to "厨房",
            "居間" to "客厅",
            "風呂" to "浴室",
            "トイレ" to "厕所",
            "物置" to "仓库",
            "納戸" to "私室(纳户)",
            "小さい納戸" to "小仓库",
            "大きい納戸" to "大仓库",
            "押入れ" to "壁橱",
            "ボロ小屋" to "破旧小屋",
            "手水舎" to "净手池",
            "賽銭箱" to "赛钱箱",
            "神社賽銭箱" to "神社赛钱箱",
            "本堂の裏" to "本堂后面",
            "小人の虫かご" to "小人的虫笼",
            "庭" to "庭院",
            "霊夢私室" to "灵梦私室",
            "桜並木の鳥居" to "樱花道的鸟居",
        )
    private val KANJI_FOLD =
        mapOf(
            '霊' to '灵', '夢' to '梦', '輝' to '辉', '紅' to '红', '東' to '东',
            '風' to '风', '藍' to '蓝', '鈴' to '铃', '愛' to '爱', '華' to '华',
            '聖' to '圣', '蓮' to '莲', '諏' to '诹', '訪' to '访', '隠' to '隐',
            '駒' to '驹', '龍' to '龙', '麗' to '丽', '姫' to '姬', '優' to '优',
            '曇' to '昙', '純' to '纯', '豊' to '丰', '綿' to '绵', '鳥' to '鸟',
            '雲' to '云', '輪' to '轮', '覚' to '觉', '覺' to '觉', '戀' to '恋',
            '傘' to '伞', '響' to '响', '針' to '针', '蛮' to '蛮', '桜' to '樱',
            '黒' to '黑', '雛' to '雏', '萊' to '莱', '烏' to '乌', '橋' to '桥',
            '獣' to '兽', '紗' to '纱', '蘇' to '苏', '聡' to '聪', '見' to '见',
            '蘭' to '兰', '爾' to '尔', '羅' to '罗', '瓔' to '璎', '潤' to '润',
            '徳' to '德', '須' to '须', '飯' to '饭', '綱' to '纲', '孫' to '孙',
            '頭' to '头', '無' to '无', '納' to '纳', '戸' to '户', '縁' to '缘',
            '側' to '侧', '舎' to '舍', '賽' to '赛', '銭' to '钱', '裏' to '里',
            '間' to '间', '室' to '室', '庫' to '库', '処' to '处', '階' to '阶',
            '場' to '场', '衆' to '众', '湯' to '汤', '館' to '馆', '廟' to '庙',
            '園' to '园', '門' to '门', '関' to '关', '倉' to '仓', '蔵' to '藏',
            '経' to '经', '講' to '讲', '薬' to '药', '調' to '调', '鐘' to '钟',
            '樓' to '楼', '廃' to '废', '図' to '图', '書' to '书', '衛' to '卫',
            '氷' to '冰', '値' to '值', '遠' to '远', '陽' to '阳', '診' to '诊',
            '療' to '疗', '霧' to '雾', '棲' to '栖', '塚' to '冢', '庁' to '厅',
            '廳' to '厅', '異' to '异', '長' to '长', '樹' to '树', '沢' to '泽',
            '澤' to '泽', '姉' to '姐', '財' to '财', '伝' to '传', '鷲' to '鹫',
            '臥' to '卧', '枢' to '枢', '樞' to '枢', '浅' to '浅', '淺' to '浅',
            '浄' to '净', '穢' to '秽', '竪' to '竖', '叢' to '丛', '頂' to '顶',
            '竜' to '龙', '滝' to '瀑', '務' to '务', '薔' to '蔷', '熱' to '热',
            '獄' to '狱', '舊' to '旧', '囲' to '围', '兎' to '兔', '広' to '广',
            '廣' to '广', '灘' to '滩', '層' to '层', '寶' to '宝', '涼' to '凉',
            '呂' to '吕',
        )

    internal fun foldPlaceText(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(KANJI_FOLD[ch] ?: ch)
        return sb.toString()
    }

    private fun sanitizeMasterMacro(raw: String): String =
        MASTER_MACRO_REGEX.replace(raw, "你")
            .replace("あなた", "你")
            .replace("%CALLNAME:TARGET%", "")
            .replace("%", "")
            .trim()

    private fun translateJpRoomTerms(raw: String): String {
        JP_ROOM_TRANSLATIONS[raw]?.let { return it }
        var s = foldPlaceText(raw)
        JP_ROOM_TRANSLATIONS[s]?.let { return it }
        s =
            s.replace("露天風呂", "露天温泉")
                .replace("大衆浴場", "大众浴场")
                .replace("大众浴場", "大众浴场")
                .replace("大浴場", "大浴场")
                .replace("手水舎", "净手池")
                .replace("手水舍", "净手池")
                .replace("賽銭箱", "赛钱箱")
                .replace("赛钱箱", "赛钱箱")
                .replace("ボロ小屋", "破旧小屋")
                .replace("押入れ", "壁橱")
                .replace("トイレ", "厕所")
                .replace("台所", "厨房")
                .replace("居間", "客厅")
                .replace("居间", "客厅")
                .replace("縁側", "走廊")
                .replace("缘侧", "走廊")
                .replace("物置", "仓库")
                .replace("納戸", "私室(纳户)")
                .replace("纳户", "私室(纳户)")
        s = s.replace("露天风吕", "露天温泉")
        if (s.endsWith("风吕")) {
            s = s.removeSuffix("风吕") + "浴室"
        }
        return s
    }

    private fun tableOf(gameDir: String): Map<String, Int> {
        cache[gameDir]?.let { return it }
        val loaded = load(gameDir)
        if (loaded.isNotEmpty()) {
            cache[gameDir] = loaded
        }
        return loaded
    }

    fun idOf(
        gameDir: String?,
        place: String?,
    ): Int? {
        val name = place?.trim().orEmpty()
        if (gameDir == null || name.isEmpty()) return null
        val table = tableOf(gameDir)
        table[name]?.let { return it }
        val folded = foldPlaceText(name)
        table[folded]?.let { return it }
        table.entries.firstOrNull { foldPlaceText(it.key) == folded }?.let { return it.value }
        if (folded.length >= 3 && !folded.endsWith("私室") && !folded.endsWith("走廊") && !folded.endsWith("浴室")) {
            table.entries.firstOrNull {
                val k = foldPlaceText(it.key)
                k.length >= 3 && (folded.contains(k) || k.contains(folded))
            }?.let { return it.value }
        }
        return null
    }

    fun nameOf(
        gameDir: String?,
        id: Int,
        preferOutdoor: Boolean = false,
    ): String? {
        if (gameDir == null || id <= 0) return null
        if (reverseCache[gameDir] == null) {
            tableOf(gameDir)
        }
        return if (preferOutdoor) {
            outdoorReverseCache[gameDir]?.get(id) ?: reverseCache[gameDir]?.get(id)
        } else {
            reverseCache[gameDir]?.get(id) ?: outdoorReverseCache[gameDir]?.get(id)
        }
    }

    private fun load(gameDir: String): Map<String, Int> {
        val root = File(gameDir)
        val byId = LinkedHashMap<Int, String>(1024)
        val outdoorById = LinkedHashMap<Int, String>(256)
        val out = LinkedHashMap<String, Int>(1024)

        fun cleanPlaceTerm(rawName: String): String? {
            val macroCleaned = sanitizeMasterMacro(rawName).trim().trim('"')
            val translated = translateJpRoomTerms(macroCleaned)
            if (translated.isEmpty() || translated == "不明") return null
            if (translated.all { it == '-' || it == '─' || it == '—' || it.isDigit() }) return null
            if (!translated.any { it.code in 0x3040..0x30FF || it.code in 0x4E00..0x9FFF }) return null
            return translated
        }

        fun registerRoom(
            roomId: Int,
            rawName: String,
            overwrite: Boolean = false,
        ) {
            if (roomId !in 1..1999) return
            val translated = cleanPlaceTerm(rawName) ?: return
            if (overwrite || !byId.containsKey(roomId)) {
                byId[roomId] = translated
            }
            out.putIfAbsent(translated, roomId)
            val folded = foldPlaceText(translated)
            out.putIfAbsent(folded, roomId)
        }

        fun registerOutdoor(
            outdoorId: Int,
            rawName: String,
        ) {
            if (outdoorId !in 10..1990) return
            val translated = cleanPlaceTerm(rawName) ?: return
            outdoorById.putIfAbsent(outdoorId, translated)
            out.putIfAbsent(translated, outdoorId)
            out.putIfAbsent(foldPlaceText(translated), outdoorId)
        }

        val csvDir = listOf(File(root, "CSV"), File(root, "csv")).firstOrNull { it.isDirectory }
        val strFile =
            listOf(
                File(root, "CSV/STR.CSV"),
                File(root, "CSV/str.csv"),
                File(root, "csv/STR.CSV"),
                File(root, "csv/str.csv"),
            ).firstOrNull { it.isFile }
                ?: csvDir?.listFiles()?.firstOrNull { it.isFile && it.name.equals("STR.CSV", ignoreCase = true) }
        if (strFile != null) {
            val lowRange = ArrayList<Pair<Int, String>>()
            runCatching {
                readTextSmart(strFile).lineSequence().forEach { rawLine ->
                    val line = rawLine.removePrefix("\uFEFF").substringBefore(';').trim()
                    val m = STR_ROOM_REGEX.find(line) ?: return@forEach
                    val idx = m.groupValues[1].toIntOrNull() ?: return@forEach
                    val name = m.groupValues[2].trim()
                    when (idx) {
                        in 8001..9199 -> registerRoom(idx - 8000, name, overwrite = true)
                        in 1..99 -> lowRange += idx to name
                        in 6001..6119 -> registerOutdoor((idx - 6000) * 10, name)
                    }
                }
            }
            lowRange.forEach { (idx, name) -> registerRoom(idx, name, overwrite = false) }
        }

        val erbRoot = listOf(File(root, "ERB"), File(root, "erb")).firstOrNull { it.isDirectory }
        val movementsDir =
            erbRoot?.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("MOVEMENTS", ignoreCase = true) }
        val erhFiles = ArrayList<File>()
        erbRoot?.listFiles()?.firstOrNull { it.isFile && it.name.equals("DIM.ERH", ignoreCase = true) }?.let {
            erhFiles += it
        }
        movementsDir
            ?.walkTopDown()
            ?.filter { it.isFile && it.extension.equals("erh", ignoreCase = true) }
            ?.sortedBy { it.path }
            ?.forEach { erhFiles += it }

        for (file in erhFiles) {
            runCatching {
                readTextSmart(file).lineSequence().forEach { line ->
                    val m = DIM_CONST_REGEX.find(line.substringBefore(';')) ?: return@forEach
                    val rawName = m.groupValues[1].trim()
                    val id = m.groupValues[2].toIntOrNull() ?: return@forEach
                    if (id !in 1..1999) return@forEach
                    val cleanPlace = normalizePlaceConstName(rawName, id) ?: return@forEach
                    registerRoom(id, cleanPlace, overwrite = false)
                }
            }
        }

        movementsDir
            ?.walkTopDown()
            ?.filter { it.isFile && it.extension.equals("erb", ignoreCase = true) }
            ?.sortedBy { it.path }
            ?.forEach { erbFile ->
                runCatching {
                    var pendingCaseId: Int? = null
                    readTextSmart(erbFile).lineSequence().forEach { rawLine ->
                        val line = rawLine.substringBefore(';').trim()
                        if (line.isEmpty()) return@forEach
                        val caseMatch = CASE_ROOM_ID_REGEX.matchEntire(line)
                        if (caseMatch != null) {
                            pendingCaseId = caseMatch.groupValues[1].toIntOrNull()
                            return@forEach
                        }
                        val returnMatch = RETURNF_PLACE_REGEX.matchEntire(line)
                        if (returnMatch != null && pendingCaseId != null) {
                            val cid = pendingCaseId!!
                            if (cid in 1..1199) {
                                registerRoom(cid, returnMatch.groupValues[1].trim(), overwrite = false)
                            }
                            pendingCaseId = null
                        } else if (!line.startsWith("SIF", ignoreCase = true)) {
                            pendingCaseId = null
                        }
                    }
                }
            }

        byId.forEach { (id, name) -> out.putIfAbsent(name, id) }
        reverseCache[gameDir] = byId
        outdoorReverseCache[gameDir] = outdoorById
        return out
    }

    private fun normalizePlaceConstName(
        rawName: String,
        id: Int,
    ): String? {
        val prefixed = PREFIXED_PLACE_REGEX.matchEntire(rawName)
        if (prefixed != null) {
            val prefixId = prefixed.groupValues[1].toIntOrNull() ?: return null
            if (prefixId != id) return null
            val rawBody = prefixed.groupValues[2].trim().trim('_')
            val body = translateJpRoomTerms(rawBody)
            if (body.length !in 1..16) return null
            if (body.none { it.code in 0x3040..0x30FF || it.code in 0x4E00..0x9FFF }) return null
            if (NON_PLACE_CONST_KEYWORDS.any { body.contains(it) }) return null
            return body
        }

        if (rawName.any { it in 'A'..'Z' || it in 'a'..'z' }) return null
        val rawCleaned =
            if (rawName.contains('_')) {
                rawName.substringAfterLast('_').trim()
            } else {
                rawName
            }
        val cleaned = translateJpRoomTerms(rawCleaned)
        if (cleaned.length !in 2..16) return null
        if (NON_PLACE_CONST_KEYWORDS.any { rawName.contains(it) || cleaned.contains(it) }) return null
        val looksLikePlace =
            EraStageBackgroundBgi.isKnownPlace(cleaned) ||
                isPlausiblePlace(cleaned) ||
                EXTRA_ROOM_SUFFIXES.any { cleaned.endsWith(it) }
        return if (looksLikePlace) cleaned else null
    }

    private fun readTextSmart(file: File): String = EraCustomCharaStore.decodeTextSmart(file.readBytes())
}
