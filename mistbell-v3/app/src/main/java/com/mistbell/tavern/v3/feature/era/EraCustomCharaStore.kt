@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era

import android.content.Context
import android.net.Uri
import com.mistbell.tavern.v3.feature.era.duel.EraDuelChainPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelEmzPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelErbPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelLoadupPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelPatchBase
import com.mistbell.tavern.v3.feature.era.duel.EraDuelScanPerfPatcher
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

internal data class CustomCharaSaveData(
    val favor: Int = 0,
    val trust: Int = 0,
    val desire: Int = 0,
    val intimacyExp: Int = 0,
    val clothingTag: String = "服",
    val homeLocation: String = "随行同室",
    val memo: String = "",
    val updatedAtMs: Long = System.currentTimeMillis(),
)

internal data class CustomCharaCard(
    val id: String,
    val charaNo: Int,
    val name: String,
    val callName: String,
    val title: String = "自建旅人",
    val rawCsv: String,
    val portraitPath: String? = null,
    val summoned: Boolean = false,
    val accompanyInRoom: Boolean = true,
    val save: CustomCharaSaveData = CustomCharaSaveData(),
)

internal data class CsvValidationResult(
    val valid: Boolean,
    val normalizedCsv: String,
    val warnings: List<String>,
    val errors: List<String>,
    val parsedNo: Int?,
    val parsedName: String?,
    val parsedCallName: String?,
)

private data class DecodedScript(
    val text: String,
    val charset: Charset,
    val bom: ByteArray,
)

internal object EraCustomCharaStore {
    const val CUSTOM_ID_MIN = 9001
    const val CUSTOM_ID_MAX = 9999
    const val PATCH_REVISION = 61

    private const val MANIFEST_NAME = ".mistbell_custom_csv_manifest.json"
    private const val ZIP_BUFFER = 64 * 1024

    private val CN_TO_JP_DIRECTIVE =
        mapOf(
            "编号" to "番号", "番号" to "番号",
            "名字" to "名前", "姓名" to "名前", "名称" to "名前", "名前" to "名前",
            "称呼" to "呼び名", "昵称" to "呼び名", "呼び名" to "呼び名",
            "基础" to "基礎", "基礎" to "基礎", "能力" to "能力",
            "素质" to "素質", "素質" to "素質",
            "经验" to "経験", "経験" to "経験", "相性" to "相性",
            "标志" to "フラグ", "フラグ" to "フラグ",
        )

    private fun gameKey(gameKeyHint: String?): String {
        val raw = (gameKeyHint ?: "default").trim()
        return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").takeLast(48).ifEmpty { "default" }
    }

    private fun rootDir(
        context: Context,
        gameKeyHint: String?,
    ): File = File(context.filesDir, "era-custom-chars/${gameKey(gameKeyHint)}").apply { mkdirs() }

    private fun cardsFile(
        context: Context,
        gameKeyHint: String?,
    ): File = File(rootDir(context, gameKeyHint), "cards.json")

    private fun saveFileFor(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
    ): File {
        val dir = File(rootDir(context, gameKeyHint), "saves").apply { mkdirs() }
        return File(dir, "card_${cardId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.json")
    }

    fun loadAll(
        context: Context,
        gameKeyHint: String?,
    ): List<CustomCharaCard> {
        val f = cardsFile(context, gameKeyHint)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").ifBlank { return@mapNotNull null }
                CustomCharaCard(
                    id = id,
                    charaNo = o.optInt("charaNo", CUSTOM_ID_MIN + i),
                    name = o.optString("name", "无名旅人"),
                    callName = o.optString("callName", "旅人"),
                    title = o.optString("title", "自建旅人"),
                    rawCsv = o.optString("rawCsv"),
                    portraitPath = o.optString("portraitPath").takeIf { it.isNotBlank() && File(it).isFile },
                    summoned = o.optBoolean("summoned", false),
                    accompanyInRoom = o.optBoolean("accompanyInRoom", true),
                    save = loadIsolatedSave(context, gameKeyHint, id),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun loadAllWithFallback(
        context: Context,
        gameKeyHint: String?,
        legacyKeyHint: String?,
    ): List<CustomCharaCard> {
        val primary = loadAll(context, gameKeyHint)
        if (primary.isNotEmpty() || legacyKeyHint == null || legacyKeyHint == gameKeyHint) return primary
        val legacy = loadAll(context, legacyKeyHint)
        if (legacy.isNotEmpty()) {
            legacy.forEach { saveCard(context, gameKeyHint, it) }
        }
        return legacy
    }

    fun saveCard(
        context: Context,
        gameKeyHint: String?,
        card: CustomCharaCard,
    ): List<CustomCharaCard> {
        val list = loadAll(context, gameKeyHint).toMutableList()
        val idx = list.indexOfFirst { it.id == card.id }
        if (idx >= 0) list[idx] = card else list.add(card)
        persistCardsList(context, gameKeyHint, list)
        saveIsolatedSave(context, gameKeyHint, card.id, card.save)
        return list
    }

    fun deleteCard(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
    ): List<CustomCharaCard> {
        val list = loadAll(context, gameKeyHint).filterNot { it.id == cardId }
        persistCardsList(context, gameKeyHint, list)
        saveFileFor(context, gameKeyHint, cardId).delete()
        return list
    }

    fun loadIsolatedSave(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
    ): CustomCharaSaveData {
        val f = saveFileFor(context, gameKeyHint, cardId)
        if (!f.isFile) return CustomCharaSaveData()
        return runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            CustomCharaSaveData(
                favor = o.optInt("favor", 0),
                trust = o.optInt("trust", 0),
                desire = o.optInt("desire", 0),
                intimacyExp = o.optInt("intimacyExp", 0),
                clothingTag = o.optString("clothingTag", "服"),
                homeLocation = o.optString("homeLocation", "随行同室"),
                memo = o.optString("memo", ""),
                updatedAtMs = o.optLong("updatedAtMs", System.currentTimeMillis()),
            )
        }.getOrDefault(CustomCharaSaveData())
    }

    fun saveIsolatedSave(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
        save: CustomCharaSaveData,
    ) {
        val o =
            JSONObject()
                .put("favor", save.favor)
                .put("trust", save.trust)
                .put("desire", save.desire)
                .put("intimacyExp", save.intimacyExp)
                .put("clothingTag", save.clothingTag)
                .put("homeLocation", save.homeLocation)
                .put("memo", save.memo)
                .put("updatedAtMs", System.currentTimeMillis())
        saveFileFor(context, gameKeyHint, cardId).writeText(o.toString(2), Charsets.UTF_8)
    }

    fun resetIsolatedSave(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
    ): List<CustomCharaCard> {
        saveIsolatedSave(context, gameKeyHint, cardId, CustomCharaSaveData())
        return loadAll(context, gameKeyHint)
    }

    private fun persistCardsList(
        context: Context,
        gameKeyHint: String?,
        list: List<CustomCharaCard>,
    ) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("charaNo", c.charaNo)
                    .put("name", c.name)
                    .put("callName", c.callName)
                    .put("title", c.title)
                    .put("rawCsv", c.rawCsv)
                    .put("portraitPath", c.portraitPath.orEmpty())
                    .put("summoned", c.summoned)
                    .put("accompanyInRoom", c.accompanyInRoom),
            )
        }
        cardsFile(context, gameKeyHint).writeText(arr.toString(2), Charsets.UTF_8)
    }

    fun importPortrait(
        context: Context,
        gameKeyHint: String?,
        cardId: String,
        uri: Uri,
    ): String? =
        runCatching {
            val dir = File(rootDir(context, gameKeyHint), "portraits").apply { mkdirs() }
            val out = File(dir, "chara_${cardId}_${System.currentTimeMillis()}.img")
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }
            } ?: return null
            out.absolutePath
        }.getOrNull()

    fun allocateSafeId(
        context: Context,
        gameKeyHint: String?,
        gameDir: String?,
    ): Int {
        val used = HashSet<Int>()
        loadAll(context, gameKeyHint).forEach { used += it.charaNo }
        if (!gameDir.isNullOrBlank()) {
            val charaDir = File(gameDir, "CSV/Chara")
            if (charaDir.isDirectory) {
                val regex = Regex("""(?i)chara0*(\d{1,6})""")
                charaDir.walkTopDown().filter { it.isFile && it.extension.equals("csv", true) }.forEach { f ->
                    regex.find(f.nameWithoutExtension)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { used += it }
                }
            }
        }
        for (id in CUSTOM_ID_MIN..CUSTOM_ID_MAX) if (id !in used) return id
        return CUSTOM_ID_MIN + (used.size % 900)
    }

    fun buildTemplateCsv(
        charaNo: Int,
        name: String,
        callName: String,
        gender: Int = 1,
        stamina: Int = 2200,
        energy: Int = 2000,
        speechSkill: Int = 2,
        traits: List<String> = listOf("素質,魅力,1"),
        extraLines: List<String> = emptyList(),
    ): String =
        buildString {
            appendLine("\uFEFF; Mistbell Custom Character CSV · eraTW 标准无警告模板")
            appendLine("番号,$charaNo")
            appendLine("名前,$name,")
            appendLine("呼び名,$callName,")
            appendLine("基礎,体力,$stamina")
            appendLine("基礎,気力,$energy")
            appendLine("基礎,勃起,1500")
            appendLine("基礎,精力,10000")
            appendLine("基礎,法力,4000")
            appendLine("基礎,理性,1000")
            appendLine("基礎,工作量,0")
            appendLine("基礎,深度,1000")
            appendLine("基礎,酒気,1900")
            appendLine("素質,処女,1")
            appendLine("素質,性別,$gender")
            appendLine("素質,开朗／阴郁,1;开朗")
            appendLine("素質,一線越えない,1")
            appendLine("素質,貞操,-1;不在乎貞操")
            appendLine("素質,痛覚,-1;不怕痛")
            appendLine("素質,酒耐性,1")
            appendLine("素質,人类,1")
            appendLine("素質,追加種族,1;神格")
            appendLine("能力,清掃技能,1")
            appendLine("能力,話術技能,$speechSkill")
            appendLine("能力,戦闘能力,4")
            appendLine("能力,教養,5")
            appendLine("能力,料理技能,1")
            appendLine("能力,音楽技能,0")
            appendLine("素質,伐採Lv,0")
            appendLine("素質,釣りLv,0")
            appendLine("素質,採集Lv,1")
            appendLine("素質,調合Lv,0")
            appendLine("フラグ,基本服装セット,${charaNo + 100};服装")
            appendLine("フラグ,地位,5000;地位")
            appendLine("フラグ,初期位置,15;開始位置")
            appendLine("フラグ,来訪時間,540;9時")
            appendLine("フラグ,帰宅時間,1140;19時")
            appendLine("フラグ,就寝時間,1380;23時")
            appendLine("フラグ,起床時間,360;6時")
            appendLine("フラグ,自宅位置,40")
            appendLine("フラグ,固有指令,1")
            appendLine("フラグ,よく行く地域,0")
            appendLine("フラグ,弾幕特能,0")
            appendLine("フラグ,産休タイプ,2;60日目から休む")
            appendLine("フラグ,口調,0")
            appendLine("フラグ,別顔有,0")
            appendLine("フラグ,別立ち有,0")
            appendLine("CSTR,仕事情報,自建角色的日常工作")
            appendLine("CSTR,職場,自建角色")
            appendLine("CSTR,9,自建角色")
            appendLine("CSTR,10,～自建角色～　●种族：人类　●能力：自定义")
            traits.filter { it.isNotBlank() && !it.contains("処女") }.forEach { appendLine(it.trim()) }
            extraLines.filter { it.isNotBlank() }.forEach { appendLine(it.trim()) }
        }

    fun decodeTextSmart(bytes: ByteArray): String = decodeScriptWithMeta(bytes).text

    /** 严格检测原编码及 BOM，保证修补 ERB/ERH 写回时不破坏任何日文/中文编码 */
    private fun decodeScriptWithMeta(bytes: ByteArray): DecodedScript {
        if (bytes.isEmpty()) return DecodedScript("", Charsets.UTF_8, ByteArray(0))
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return DecodedScript(
                text = String(bytes, 3, bytes.size - 3, Charsets.UTF_8),
                charset = Charsets.UTF_8,
                bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            )
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return DecodedScript(
                text = String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE),
                charset = Charsets.UTF_16LE,
                bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
            )
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return DecodedScript(
                text = String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE),
                charset = Charsets.UTF_16BE,
                bom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()),
            )
        }

        val strictUtf8 = tryStrictDecode(bytes, Charsets.UTF_8)
        if (strictUtf8 != null) {
            return DecodedScript(strictUtf8, Charsets.UTF_8, ByteArray(0))
        }

        val gbk = runCatching { Charset.forName("GBK") }.getOrNull()
        val sjis = runCatching { Charset.forName("MS932") }.getOrNull()
        val gbkText = gbk?.let { tryStrictDecode(bytes, it) }
        val sjisText = sjis?.let { tryStrictDecode(bytes, it) }
        if (sjisText != null && gbkText == null) {
            return DecodedScript(sjisText, sjis, ByteArray(0))
        }
        if (gbkText != null && sjisText == null) {
            return DecodedScript(gbkText, gbk, ByteArray(0))
        }
        if (gbkText != null && sjisText != null) {
            val kanaCount = sjisText.count { it in '\u3040'..'\u30FF' }
            return if (kanaCount >= 8) {
                DecodedScript(sjisText, sjis, ByteArray(0))
            } else {
                DecodedScript(gbkText, gbk, ByteArray(0))
            }
        }
        return DecodedScript(String(bytes, Charsets.UTF_8), Charsets.UTF_8, ByteArray(0))
    }

    private fun tryStrictDecode(
        bytes: ByteArray,
        charset: Charset,
    ): String? =
        runCatching {
            charset
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()?.takeIf { !it.contains('\uFFFD') }

    private fun encodeScriptWithMeta(
        decoded: DecodedScript,
        newText: String,
    ): ByteArray {
        val body = newText.toByteArray(decoded.charset)
        if (decoded.bom.isEmpty()) return body
        return decoded.bom + body
    }

    fun validateAndNormalizeCsv(
        raw: String,
        fallbackNo: Int,
    ): CsvValidationResult {
        val warnings = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val rawLines = raw.lines().map { it.trimEnd() }
        val filteredLines = ArrayList<String>(rawLines.size)
        val seenTraits = HashSet<String>()

        var no: Int? = null
        var name: String? = null
        var callName: String? = null
        var hasStamina = false
        var hasEnergy = false
        var translated = false

        rawLines.forEachIndexed { idx, line ->
            val commentPart = if (line.contains(';')) ";" + line.substringAfter(';') else ""
            val clean = line.trim().removePrefix("\uFEFF").substringBefore(';').trim()
            if (clean.isEmpty()) {
                filteredLines += line
                return@forEachIndexed
            }
            val parts = clean.split(',').map { it.trim() }.toMutableList()
            if (parts.size < 2) {
                warnings += "第 ${idx + 1} 行缺少逗号分隔"
                return@forEachIndexed
            }
            val mapped = CN_TO_JP_DIRECTIVE[parts[0]]
            if (mapped != null && mapped != parts[0]) {
                parts[0] = mapped
                translated = true
            }
            if (parts[0] == "基礎" && parts[1] == "气力") {
                parts[1] = "気力"
                translated = true
            }
            if (parts[0] == "基礎" && parts[1] in setOf("情緒", "情绪", "憤怒", "愤怒")) {
                return@forEachIndexed
            }
            if (parts[0] == "素質" && parts[1] == "謎之魅力") {
                parts[1] = "謎の魅力"
            }
            if (parts[0] == "素質") {
                if (!seenTraits.add(parts[1])) return@forEachIndexed
            }
            when (parts[0]) {
                "番号" -> {
                    val parsed = parts[1].toIntOrNull()
                    if (parsed == null) {
                        errors += "第 ${idx + 1} 行『番号』必须为整数"
                    } else if (parsed !in CUSTOM_ID_MIN..CUSTOM_ID_MAX) {
                        warnings += "编号 $parsed 超出孤立保留号段 ($CUSTOM_ID_MIN..$CUSTOM_ID_MAX)，已自动重映射为 $fallbackNo"
                        parts[1] = fallbackNo.toString()
                        no = fallbackNo
                    } else {
                        no = parsed
                    }
                }
                "名前" -> name = parts[1]
                "呼び名" -> callName = parts[1]
                "基礎" -> {
                    if (parts[1] == "体力" || parts[1] == "0") hasStamina = true
                    if (parts[1] == "気力" || parts[1] == "1") hasEnergy = true
                }
            }
            filteredLines += parts.joinToString(",") + commentPart
        }

        if (translated) warnings += "已将中文别名指令自动规范化为 Emuera 标准日文 CSV 指令"
        if (no == null) {
            warnings += "未检测到『番号』，已自动补充：番号,$fallbackNo"
            filteredLines.add(0, "番号,$fallbackNo")
            no = fallbackNo
        }
        if (name.isNullOrBlank()) errors += "缺少『名前』字段（示例：名前,自建角色）"
        if (callName.isNullOrBlank() && !name.isNullOrBlank()) {
            warnings += "未填写『呼び名』，已默认与『名前』相同"
            filteredLines.add("呼び名,$name")
            callName = name
        }
        if (!hasStamina) {
            warnings += "缺少『基礎,体力』，已自动补充 2000 防止除零或昏厥"
            filteredLines.add("基礎,体力,2000")
        }
        if (!hasEnergy) {
            warnings += "缺少『基礎,気力』，已自动补充 2000"
            filteredLines.add("基礎,気力,2000")
        }
        val body = filteredLines.joinToString("\n").trimStart('\uFEFF')
        return CsvValidationResult(
            errors.isEmpty(),
            "\uFEFF" + body,
            warnings,
            errors,
            no,
            name,
            callName,
        )
    }

    private fun isTargetMagicErbPath(normLowerPath: String): Boolean =
        normLowerPath.endsWith("dlc/魔法dlc/使用魔法.erb") ||
            normLowerPath.endsWith("dlc/魔法dlc/魔法相关函数.erb") ||
            normLowerPath.endsWith("魔法dlc/使用魔法.erb") ||
            normLowerPath.endsWith("魔法dlc/魔法相关函数.erb")

    private fun isTargetUsercomErbPath(normLowerPath: String): Boolean =
        normLowerPath == "usercom.erb" || normLowerPath.endsWith("/usercom.erb")

    private fun isTargetToolkitsErbPath(normLowerPath: String): Boolean =
        normLowerPath == "toolkits.erb" || normLowerPath.endsWith("/toolkits.erb")

    private fun isTargetResourceComposeErbPath(normLowerPath: String): Boolean =
        normLowerPath == "リソース作成.erb" || normLowerPath.endsWith("/リソース作成.erb")

    private val STATIC_TEMP_OR_LCOUNT_REGEX =
        Regex(
            """^([ \t]*#DIM)[ \t]+(TEMP|L_COUNT)([ \t]*)$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )
    private val DO_OR_WHILE_PAT_REGEX =
        Regex(
            """^([ \t]*)(DO[ \t]*$|WHILE[ \t]+PAT:)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )

    /** 修补 リソース作成.ERB 中 TEMP 与 L_COUNT 未声明 DYNAMIC 且循环前未清零导致的跨次调用累加越界（14+13+3=30）。 */
    private fun patchResourceComposeErbText(text: String): String {
        if (text.contains(";MISTBELL_COMPOSE_PATCHED")) return text
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        var next =
            STATIC_TEMP_OR_LCOUNT_REGEX.replace(text) { mr ->
                "${mr.groupValues[1]} DYNAMIC ${mr.groupValues[2]}${mr.groupValues[3]}"
            }
        next =
            DO_OR_WHILE_PAT_REGEX.replace(next) { mr ->
                val indent = mr.groupValues[1]
                val stmt = mr.groupValues[2]
                "$indent;MISTBELL_COMPOSE_PATCHED$lineSep" +
                    "${indent}TEMP = 0$lineSep" +
                    "${indent}L_COUNT = 0$lineSep" +
                    "$indent$stmt"
            }
        return next
    }

    private val TOOLKITS_IMG_DIV_REGEX =
        Regex(
            """(\bIMG_W_PX\s*=\s*)SPRITEWIDTH\(([^)]+)\)\s*\*\s*IMG_H_PX\s*/\s*SPRITEHEIGHT\(\2\)""",
            RegexOption.IGNORE_CASE,
        )
    private val RAW_SPRITE_DIV_REGEX =
        Regex("""/\s*(SPRITE(?:HEIGHT|WIDTH)\([^)]+\))""", RegexOption.IGNORE_CASE)

    /** 修补 Toolkits.ERB (@IMG_TALK / @QOL_SPTALK / @LAYOUT_IMG_TEXT) 缺图除零与负宽度崩溃。 */
    private fun patchToolkitsErbText(text: String): String {
        if (text.contains("MAX(GETCONFIG(\"一行の高さ\"), 1)")) return text
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        var next =
            TOOLKITS_IMG_DIV_REGEX.replace(text) { mr ->
                val lhs = mr.groupValues[1]
                val res = mr.groupValues[2]
                "$lhs(SPRITEHEIGHT($res) > 0 && SPRITEWIDTH($res) > 0) ? " +
                    "(SPRITEWIDTH($res) * MAX(IMG_H_PX, 180) / MAX(SPRITEHEIGHT($res), 1)) # MAX(IMG_H_PX, 180)"
            }
        next =
            RAW_SPRITE_DIV_REGEX.replace(next) { mr ->
                val call = mr.groupValues[1]
                "/ MAX($call, 1)"
            }
        next =
            next.replace(
                "LINE_H = GETCONFIG(\"一行の高さ\")",
                "LINE_H = MAX(GETCONFIG(\"一行の高さ\"), 1)$lineSep" +
                    "SIF IMG_H_PX <= 0$lineSep\tIMG_H_PX = LINE_H * MAX(STRCOUNT(TEXT, \"<br>\") + 1, 1)",
            )
        next =
            next.replace(
                "DIV_W_PX = CLIENTWIDTH() - IMG_W_PX - 30",
                "DIV_W_PX = MAX(CLIENTWIDTH() - IMG_W_PX - 30, 200)",
            )
        return next
    }

    private val DIMF_DECL_REGEX = Regex("""^\s*#DIMF\b(?:\s+DYNAMIC\b)?\s+([^\s,;]+)""", RegexOption.IGNORE_CASE)

    private val OLD_USERCOM_HOOK_REGEX =
        Regex(
            """(?:;MISTBELL_USERCOM_HOOK_V\d+\r?\n)?""" +
                """IF RESULT == 99000[\s\S]*?""" +
                """(?:;MISTBELL_USERCOM_HOOK_END|RETURN RESULT\r?\nENDIF)(?:\r?\n)?""",
        )

    /** 在 USERCOM.ERB 的 Add_Custom_USERCOM 之前注入/升级 99000/99001 统一地图与解除同行 V4 钩子。 */
    private fun patchUsercomErbText(text: String): String {
        if (text.contains(";MISTBELL_USERCOM_HOOK_V5")) return text
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        val hook =
            listOf(
                ";MISTBELL_USERCOM_HOOK_V5",
                "IF RESULT == 99000",
                "\tCALL MISTBELL_UNIFIED_MAP",
                "\tIF RESULT == 400 || RESULT == 811 || RESULT == 812",
                "\t\tGOTO LOOP_USERCOM",
                "\tELSEIF RESULT == 605",
                "\t\tDOTRAIN 605",
                "\t\tRETURN 1",
                "\tENDIF",
                "\tTFLAG:Info表示中 = 0",
                "\tRETURN RESULT",
                "ELSEIF RESULT == 99001",
                "\tCALL MISTBELL_DISMISS_COMPANIONS(0)",
                "\tTFLAG:Info表示中 = 0",
                "\tRETURN 1",
                "ELSEIF INRANGE(RESULT, 99101, 99899)",
                "\tCALL MISTBELL_DISMISS_COMPANIONS(RESULT - 99100)",
                "\tTFLAG:Info表示中 = 0",
                "\tRETURN 1",
                "ENDIF",
                ";MISTBELL_USERCOM_HOOK_END",
                "",
            ).joinToString(lineSep)
        if (OLD_USERCOM_HOOK_REGEX.containsMatchIn(text)) {
            return OLD_USERCOM_HOOK_REGEX.replaceFirst(text, Regex.escapeReplacement(hook))
        }
        val anchor = "CALL Add_Custom_USERCOM(RESULT)"
        val anchorIdx = text.indexOf(anchor)
        if (anchorIdx >= 0) {
            return text.substring(0, anchorIdx) + hook + text.substring(anchorIdx)
        }
        val fallbackMarker = "\$LOOP_USERCOM"
        val fallbackIdx = text.indexOf(fallbackMarker)
        if (fallbackIdx >= 0) {
            return text.substring(0, fallbackIdx) + hook + text.substring(fallbackIdx)
        }
        return text
    }

    private val DLC_OPTION_WHILE_REGEX =
        Regex("""WHILE\s+行数统计\s*<\s*30\s*\*\s*ARG\s*\+\s*30[\s\S]*?WEND""")

    /** 修复 4.981 DLC/OPTIONPRINT.ERB 中 @DLCOPTIONPRINT 未重置静态 LOCAL 导致翻页 2 次后全空 */
    private val MOB_CLERK_ANCHOR_REGEX =
        Regex("""(@路人店員画像作成[^\r\n]*[\s\S]{0,600}?#DIM\s+店員番号)(\r?\n)""")

    /**
     * .pak 版把 resources/ 收进 resources.pak 后，CSV 预注册的路人固定框（MOB_90..95）在
     * SPRITECREATED() 里可能返回 0，于是 顔絵表示.ERB 会误入 @路人店員画像作成(93)，
     * 而該函数只支持 0..39（路人子店員最大枠 = 40）→ 種族:93 数组越界崩溃。
     * 这里在函数入口加边界守卫：越界直接 RETURN 0，让调用方安全跳过该路人头像。
     */
    internal fun patchMobClerkErbText(text: String): String {
        if (text.contains(";MISTBELL_MOB_CLERK_BOUNDS_V1")) return text
        if (!text.contains("@路人店員画像作成")) return text
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        val guard =
            ";MISTBELL_MOB_CLERK_BOUNDS_V1$lineSep" +
                "SIF !INRANGE(店員番号, 0, 路人子店員最大枠 - 1)$lineSep" +
                "\tRETURN 0$lineSep"
        val match = MOB_CLERK_ANCHOR_REGEX.find(text) ?: return text
        val insertAt = match.range.last + 1
        return text.substring(0, insertAt) + guard + text.substring(insertAt)
    }

    internal fun patchOptionPrintErbText(text: String): String {
        if (text.contains(";MISTBELL_OPTIONPRINT_FIX_V1")) return text
        if (!text.contains("@DLCOPTIONPRINT") || !DLC_OPTION_WHILE_REGEX.containsMatchIn(text)) return text
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        var out =
            text.replaceFirst(
                "#DIM DYNAMIC 行数统计",
                "#DIM DYNAMIC 行数统计$lineSep#DIM DYNAMIC L_BEFORE_LINE",
            )
        val fixedLoop =
            listOf(
                ";MISTBELL_OPTIONPRINT_FIX_V1",
                "LOCAL = 0",
                "WHILE 行数统计 < 30*ARG + 30",
                "\tIF LOCAL < VARSIZE(\"DLC_Toggle\")",
                "\t\tL_BEFORE_LINE = LINECOUNT",
                "\t\tTRYCCALLFORM OPTION_PRINT_DLC_{LOCAL}",
                "\t\t\t行数统计 ++",
                "\t\t\tSIF 行数统计 <= 30*ARG && LINECOUNT > L_BEFORE_LINE",
                "\t\t\t\tCLEARLINE LINECOUNT - L_BEFORE_LINE",
                "\t\tCATCH",
                "\t\t\tIF ERDNAME(DLC_Toggle,LOCAL,1) != \"\"",
                "\t\t\t\t行数统计 ++",
                "\t\t\t\tSIF 行数统计 > 30*ARG",
                "\t\t\t\t\tCALL Pt01(DLC_Toggle:LOCAL:0,LOCAL,ERDNAME(DLC_Toggle,LOCAL,1))",
                "\t\t\tELSEIF GETMETHS(@\"DLC_NAME_{LOCAL}\",\"\") != \"\"",
                "\t\t\t\t行数统计 ++",
                "\t\t\t\tSIF 行数统计 > 30*ARG",
                "\t\t\t\t\tCALL Pt01(DLC_Toggle:LOCAL:0,LOCAL,GETMETHS(@\"DLC_NAME_{LOCAL}\",\"\"))",
                "\t\t\tENDIF",
                "\t\tENDCATCH",
                "\tELSE",
                "\t\t行数统计 ++",
                "\t\tPRINTL",
                "\tENDIF",
                "\tLOCAL ++",
                "WEND",
            ).joinToString(lineSep)
        out = DLC_OPTION_WHILE_REGEX.replaceFirst(out, Regex.escapeReplacement(fixedLoop))
        return out
    }

    private val OLD_GMF_FORCE_PATCH_REGEX =
        Regex(
            """;MISTBELL_GMF_FORCE_BIGMAP\r?\nIF [^\r\n]+\r?\n""" +
                """(?:\tSETBIT [^\r\n]+\r?\n)?\tRETURNF 1\r?\nENDIF\r?\n?""",
        )

    private val OLD_GMF_SMART_V2_REGEX =
        Regex(
            """;MISTBELL_GMF_SMART_BIGMAP_V2\r?\nIF [^\r\n]+\r?\n""" +
                """\tSIF GMF_MAP_FORCE_MODE == 2\r?\n\t\tRETURNF 1\r?\n""" +
                """\tSIF GMF_MAP_FORCE_MODE == 1\r?\n\t\tRETURNF 0\r?\nENDIF\r?\n?""",
        )

    /**
     * V3：彻底撤销对 @GMF_GETBIT 的劫持！
     * 原版 GMF 靠 GMF_MAP_MODE（而非关闭 GMF_GETBIT）在大小地图间切换，
     * GMF_MAP_FORCE_MODE 仅用于 @SET_DATE 免弹窗选择落地模式。
     */
    private fun patchGmfBigMapErbText(text: String): String {
        var out = text
        if (OLD_GMF_FORCE_PATCH_REGEX.containsMatchIn(out)) {
            out = OLD_GMF_FORCE_PATCH_REGEX.replace(out, "")
        }
        if (OLD_GMF_SMART_V2_REGEX.containsMatchIn(out)) {
            out = OLD_GMF_SMART_V2_REGEX.replace(out, "")
        }
        return out
    }

    /** 精确字节预筛：仅匹配函数定义 `@gmf_getbit`（带 `@` 符号），绝不会被调用点误触发！ */
    @Suppress("NestedBlockDepth")
    private fun bytesMayContainGmfGetbitDef(rawBytes: ByteArray): Boolean {
        val needle = "@gmf_getbit"
        val nLen = needle.length
        if (rawBytes.size < nLen) return false
        outer@ for (i in 0..(rawBytes.size - nLen)) {
            for (j in 0 until nLen) {
                val b = rawBytes[i + j].toInt() and 0xFF
                val lower = if (b in 'A'.code..'Z'.code) b + 32 else b
                if (lower != needle[j].code) continue@outer
            }
            return true
        }
        if (rawBytes.size >= nLen * 2) {
            outer16@ for (i in 0..(rawBytes.size - nLen * 2)) {
                for (j in 0 until nLen) {
                    val b = rawBytes[i + j * 2].toInt() and 0xFF
                    val lower = if (b in 'A'.code..'Z'.code) b + 32 else b
                    if (lower != needle[j].code) continue@outer16
                }
                return true
            }
        }
        return false
    }

    /**
     * 彻底修补魔法 DLC 两个 ERB 脚本：
     * 1. 使用魔法.ERB：LOCALF 改为高精度百分位整数 LOCAL:98，经验获取改为 (LOCAL:98 / 100)；
     * 2. 魔法相关函数.ERB & 使用魔法.ERB：将 #DIMF 改为 #DIM，并在含小数的函数体中自动转为 x100 定点整数运算。
     */
    private fun patchMagicErbText(text: String): String {
        val lineSep = if (text.contains("\r\n")) "\r\n" else "\n"
        val lines = text.split(Regex("""\r?\n""")).toMutableList()
        var changed = false

        for (i in lines.indices) {
            val l = lines[i]
            if (!l.contains("LOCALF")) continue
            val next =
                l
                    .replace("LOCALF = 0.0", "LOCAL:98 = 0")
                    .replace("LOCALF += YOGORE:(LOCAL) * 0.01", "LOCAL:98 += YOGORE:(LOCAL)")
                    .replace("TOINT(LOCALF)", "(LOCAL:98 / 100)")
                    .replace("LOCALF", "(LOCAL:98 / 100)")
            if (next != l) {
                lines[i] = next
                changed = true
            }
        }

        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            if (trimmed.startsWith("@")) {
                val funcStart = idx
                var funcEnd = lines.size
                for (k in (funcStart + 1) until lines.size) {
                    val t = lines[k].trim()
                    if (t.startsWith("@") && !t.startsWith("@@")) {
                        funcEnd = k
                        break
                    }
                }
                if (patchFunctionDimfBlock(lines, funcStart, funcEnd)) {
                    changed = true
                }
                idx = funcEnd
            } else {
                idx++
            }
        }

        for (i in lines.indices) {
            val l = lines[i]
            if (Regex("""^\s*#DIMF\b""", RegexOption.IGNORE_CASE).containsMatchIn(l)) {
                lines[i] = l.replaceFirst(Regex("""#DIMF\b""", RegexOption.IGNORE_CASE), "#DIM")
                changed = true
            }
        }

        return if (changed) lines.joinToString(lineSep) else text
    }

    private fun patchFunctionDimfBlock(
        lines: MutableList<String>,
        start: Int,
        endExclusive: Int,
    ): Boolean {
        val dimfVars = ArrayList<String>()
        var blockChanged = false
        for (i in start until endExclusive) {
            val m = DIMF_DECL_REGEX.find(lines[i]) ?: continue
            val varName = m.groupValues[1].trim()
            if (varName.isNotEmpty() && !varName.contains(',')) {
                dimfVars += varName
            }
            lines[i] = lines[i].replaceFirst(Regex("""#DIMF\b""", RegexOption.IGNORE_CASE), "#DIM")
            blockChanged = true
        }
        if (dimfVars.isEmpty()) return blockChanged

        val bound = """(?<![A-Za-z0-9_\u4e00-\u9fff])"""
        for (varName in dimfVars) {
            val quoted = Regex.escape(varName)
            val varDecimalPattern = Regex("""$quoted\s*(?:=|\+=|-=|\*=|/=|>|<|>=|<=|==|!=)\s*\d+\.\d+""")
            val hasDecimals =
                (start until endExclusive).any { idx ->
                    val code = lines[idx].substringBefore(';')
                    varDecimalPattern.containsMatchIn(code)
                }
            if (!hasDecimals) continue

            for (i in start until endExclusive) {
                val orig = lines[i]
                val commentIdx = orig.indexOf(';')
                var code = if (commentIdx >= 0) orig.substring(0, commentIdx) else orig
                val comment = if (commentIdx >= 0) orig.substring(commentIdx) else ""
                val before = code

                code =
                    Regex("""($bound$quoted\s*(?:=|\+=|-=|>=|<=|>|<|==|!=)\s*)(\d+)(?:\.(\d+))?(?!\d)""")
                        .replace(code) { mr ->
                            val prefix = mr.groupValues[1]
                            val intPart = mr.groupValues[2].toIntOrNull() ?: 0
                            val fracRaw = mr.groupValues[3]
                            val scaled =
                                if (fracRaw.isEmpty()) {
                                    intPart * 100
                                } else {
                                    val dec = "$intPart.$fracRaw".toDoubleOrNull() ?: intPart.toDouble()
                                    (dec * 100.0).roundToInt()
                                }
                            "$prefix$scaled"
                        }

                code =
                    Regex("""($bound$quoted)\s*\*=\s*(\d+)(?:\.(\d+))?""")
                        .replace(code) { mr ->
                            val v = mr.groupValues[1]
                            val dec = "${mr.groupValues[2]}.${mr.groupValues[3].ifEmpty { "0" }}".toDoubleOrNull() ?: 1.0
                            val factor = (dec * 100.0).roundToInt()
                            "$v = $v * $factor / 100"
                        }

                code =
                    Regex("""($bound$quoted)\s*/=\s*(\d+)(?:\.(\d+))?""")
                        .replace(code) { mr ->
                            val v = mr.groupValues[1]
                            val dec = "${mr.groupValues[2]}.${mr.groupValues[3].ifEmpty { "0" }}".toDoubleOrNull() ?: 1.0
                            val div = (dec * 100.0).roundToInt().coerceAtLeast(1)
                            "$v = $v * 100 / $div"
                        }

                code =
                    Regex("""^(\s*)([^-\s*=+/]+)\s*\*=\s*$quoted\s*$""")
                        .replace(code) { mr ->
                            "${mr.groupValues[1]}${mr.groupValues[2]} = (${mr.groupValues[2]}) * $varName / 100"
                        }

                if (!code.contains("/ 100") && !code.contains("/100")) {
                    code =
                        Regex("""\*\s*$quoted(?![A-Za-z0-9_\u4e00-\u9fff])""")
                            .replace(code) { "* $varName / 100" }
                }

                code =
                    Regex("""^(\s*RETURNF\s+)$quoted\s*$""")
                        .replace(code) { mr ->
                            "${mr.groupValues[1]}($varName / 100)"
                        }

                if (code != before) {
                    lines[i] = code + comment
                    blockChanged = true
                }
            }
        }
        return blockChanged
    }

    /** 修补磁盘字节并保持原始编码与 BOM；无需改写时返回 null */
    fun patchErbBytesIfNeeded(
        pathLower: String,
        rawBytes: ByteArray,
        profile: EraGameProfile = EraGameProfile.ERATW,
    ): ByteArray? {
        var decoded: DecodedScript? = null
        var curText: String? = null

        fun ensureDecoded(): Pair<DecodedScript, String> {
            val d = decoded ?: decodeScriptWithMeta(rawBytes).also { decoded = it }
            val t = curText ?: d.text.also { curText = it }
            return d to t
        }

        // === 分支 1：eraOCG2 专属补丁通道（绝不触碰任何 eraTW 补丁！）===
        if (profile.allowsEraOcgPatches) {
            // 阶段一：协议 / 极速性能 / 场景钩子
            when {
                // 第 1 批：盘面 / 卡片 / 连锁 / 立绘直通
                EraDuelErbPatcher.isDuelBoardErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelErbPatcher.patchBoardErbIfNeeded(t)
                }
                EraDuelErbPatcher.isDuelCardErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelErbPatcher.patchCardErbIfNeeded(t)
                }
                EraDuelChainPatcher.isChainErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelChainPatcher.patchChainErbIfNeeded(t)
                }
                EraDuelErbPatcher.isDisplayCardsOnboardErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelErbPatcher.patchDisplayCardsOnboardErbIfNeeded(t)
                }
                EraDuelErbPatcher.isDuelThumbnailGraphErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(t)
                }
                EraDuelErbPatcher.isPrintStateDuelErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelErbPatcher.patchPrintStateDuelErbIfNeeded(t)
                }

                // 第 2 批：Loadup 50× 加速 / 回合重置 / ENSLAVE_RELEASE / CARD_NEGATE
                EraDuelLoadupPatcher.isDuelMainErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelLoadupPatcher.patchDuelMainErbIfNeeded(t)
                }
                EraDuelLoadupPatcher.isLoadupErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelLoadupPatcher.patchLoadupErbIfNeeded(t)
                }
                EraDuelLoadupPatcher.isLoadupVarErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelLoadupPatcher.patchLoadupVarErbIfNeeded(t)
                }
                EraDuelLoadupPatcher.isTurnProgressErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelLoadupPatcher.patchTurnProgressErbIfNeeded(t)
                }
                EraDuelLoadupPatcher.isCommonUtilErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelLoadupPatcher.patchCommonUtilErbIfNeeded(t)
                }

                // 第 3 批：滤卡 / 存在性早退 / 已发动计数 / 诱发全家桶 / 对手 AI / 额外卡组
                EraDuelScanPerfPatcher.isFilterErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchFilterErbIfNeeded(t)
                }
                EraDuelScanPerfPatcher.isCheckAdvErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchCheckAdvErbIfNeeded(t)
                }
                EraDuelScanPerfPatcher.isCurValErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchCurValErbIfNeeded(t)
                }
                EraDuelScanPerfPatcher.isTriggerErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchTriggerErbIfNeeded(t)
                }
                EraDuelScanPerfPatcher.isEnemyTurnErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchEnemyTurnErbIfNeeded(t)
                }
                EraDuelScanPerfPatcher.isCardMoveErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = EraDuelScanPerfPatcher.patchCardMoveErbIfNeeded(t)
                }

                // 第 4 批：接触调教 / 早晨事件 / 推倒场景非侵入协议钩子 + 无头字体报错静默
                com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.isCardReactErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.patchCardReactErbIfNeeded(t)
                }
                com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.isMorningEventErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.patchMorningEventErbIfNeeded(t)
                }
                com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.isPushdownErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.patchPushdownErbIfNeeded(t)
                }
                com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.isXonFontErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.patchXonFontErbIfNeeded(t)
                }
                com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.isDisplayImageErbPath(pathLower) -> {
                    val (_, t) = ensureDecoded()
                    curText = com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher.patchDisplayImageErbIfNeeded(t)
                }
            }

            // 阶段二：真·共享双 EX 怪兽区（EMZ）独立叠加管线（对阶段一产物与原生 ERB/ERH 无缝接力）
            if (EraDuelEmzPatcher.isEmzTargetPath(pathLower)) {
                val (_, baseText) = ensureDecoded()
                val stage2Input = curText ?: baseText
                curText = EraDuelEmzPatcher.patchIfNeeded(pathLower, stage2Input)
            }

            val ocgDecoded = decoded ?: return null
            val ocgFinal = curText ?: return null
            return if (ocgFinal == ocgDecoded.text) null else encodeScriptWithMeta(ocgDecoded, ocgFinal)
        }

        // === 分支 2：非 eraTW 游戏（eraBlue / 通用 era）零侵入直通 ===
        if (!profile.allowsEraTwPatches) return null

        // === 分支 3：eraTW 专属补丁通道 ===
        when {
            isTargetMagicErbPath(pathLower) -> {
                val (_, t) = ensureDecoded()
                curText = patchMagicErbText(t)
            }
            isTargetUsercomErbPath(pathLower) -> {
                val (_, t) = ensureDecoded()
                curText = patchUsercomErbText(t)
            }
            isTargetToolkitsErbPath(pathLower) -> {
                val (_, t) = ensureDecoded()
                curText = patchToolkitsErbText(t)
            }
            isTargetResourceComposeErbPath(pathLower) -> {
                val (_, t) = ensureDecoded()
                curText = patchResourceComposeErbText(t)
            }
            pathLower.contains("optionprint") -> {
                val (_, t) = ensureDecoded()
                curText = patchOptionPrintErbText(t)
            }
            pathLower.contains("モブ店員関連") -> {
                val (_, t) = ensureDecoded()
                curText = patchMobClerkErbText(t)
            }
        }

        if (pathLower.endsWith(".erb") && (curText ?: decoded?.text).orEmpty().contains("@路人店員画像作成")) {
            val (_, t) = ensureDecoded()
            val patched = patchMobClerkErbText(curText ?: t)
            if (patched != (curText ?: t)) curText = patched
        }

        if (pathLower.endsWith(".erb") && bytesMayContainGmfGetbitDef(rawBytes)) {
            val (_, t) = ensureDecoded()
            curText = patchGmfBigMapErbText(t)
        }

        val d = decoded ?: return null
        val finalText = curText ?: return null
        if (finalText == d.text) return null
        return encodeScriptWithMeta(d, finalText)
    }

    /**
     * 在引擎启动前预修补 ZIP 包：
     * eraTW：修补魔法 DLC + USERCOM V5 钩子 + MISTBELL_UNIFIED_MAP.ERB；
     * eraOCG2：两阶段（极速协议 + 真·共享双 EX 怪兽区）热补丁，含 `.erb` 与 `.erh`（`DECK.ERH`）+ `MISTBELL_OCG_DUEL_FAST.ERB`。
     */
    fun patchZipBeforeEngineStart(
        sourceZip: File,
        cacheDir: File,
    ): File {
        if (!sourceZip.isFile) return sourceZip
        val profile = EraGameProfileDetector.detectForZip(sourceZip)
        val outDir = File(cacheDir, "era-patched-zips").apply { mkdirs() }
        val stamp =
            "${sourceZip.nameWithoutExtension}_${sourceZip.length()}_${sourceZip.lastModified()}_" +
                "${profile.name.lowercase()}_v$PATCH_REVISION.zip"
        val cachedZip = File(outDir, stamp)
        if (cachedZip.isFile && cachedZip.length() > 0L) {
            return cachedZip
        }

        val ocgHelperLower = EraDuelPatchBase.HELPER_ERB_FILENAME.lowercase()
        val pendingPatches = HashMap<String, ByteArray>()
        var erbRootPrefix: String? = null
        var hasUnifiedMapEntry = false
        var hasOcgHelperEntry = false
        val openResult =
            runCatching {
                openZipSmart(sourceZip).use { zf ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val norm = entry.name.replace('\\', '/').lowercase()
                        if (norm.endsWith("mistbell_unified_map.erb")) {
                            hasUnifiedMapEntry = true
                            if (profile.allowsEraTwPatches) {
                                pendingPatches[entry.name] =
                                    ("\uFEFF" + MISTBELL_UNIFIED_MAP_ERB).toByteArray(Charsets.UTF_8)
                            }
                            continue
                        }
                        if (norm.endsWith(ocgHelperLower)) {
                            hasOcgHelperEntry = true
                            if (profile.allowsEraOcgPatches) {
                                pendingPatches[entry.name] =
                                    EraDuelPatchBase.buildHelperErbText().toByteArray(Charsets.UTF_8)
                            }
                            continue
                        }
                        if (erbRootPrefix == null) {
                            val erbIdx = norm.indexOf("erb/")
                            if (erbIdx == 0 || (erbIdx > 0 && norm[erbIdx - 1] == '/')) {
                                erbRootPrefix = entry.name.replace('\\', '/').substring(0, erbIdx + 4)
                            }
                        }
                        val isScriptEntry =
                            norm.endsWith(".erb") || (profile.allowsEraOcgPatches && norm.endsWith(".erh"))
                        if (!isScriptEntry) continue
                        val raw = zf.getInputStream(entry).use { it.readBytes() }
                        val patched = patchErbBytesIfNeeded(norm, raw, profile)
                        if (patched != null) {
                            pendingPatches[entry.name] = patched
                        }
                    }
                }
            }
        val shouldInjectMap = profile.allowsEraTwPatches && !hasUnifiedMapEntry && erbRootPrefix != null
        val shouldStripLegacyMap = !profile.allowsEraTwPatches && hasUnifiedMapEntry
        val shouldInjectOcgHelper = profile.allowsEraOcgPatches && !hasOcgHelperEntry && erbRootPrefix != null
        val shouldStripOcgHelper = !profile.allowsEraOcgPatches && hasOcgHelperEntry
        val nothingToDo =
            pendingPatches.isEmpty() &&
                !shouldInjectMap &&
                !shouldStripLegacyMap &&
                !shouldInjectOcgHelper &&
                !shouldStripOcgHelper
        if (openResult.isFailure || nothingToDo) {
            return sourceZip
        }

        val temp = File(outDir, "$stamp.${System.nanoTime()}.part")
        try {
            openZipSmart(sourceZip).use { src ->
                ZipOutputStream(BufferedOutputStream(temp.outputStream(), ZIP_BUFFER)).use { out ->
                    out.setLevel(Deflater.NO_COMPRESSION)
                    val buf = ByteArray(ZIP_BUFFER)
                    val entries = src.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val lowerName = entry.name.replace('\\', '/').lowercase()
                        if (shouldStripLegacyMap && lowerName.endsWith("mistbell_unified_map.erb")) {
                            continue
                        }
                        if (shouldStripOcgHelper && lowerName.endsWith(ocgHelperLower)) {
                            continue
                        }
                        val newEntry = ZipEntry(entry.name)
                        out.putNextEntry(newEntry)
                        if (!entry.isDirectory) {
                            val patchedBytes = pendingPatches[entry.name]
                            if (patchedBytes != null) {
                                out.write(patchedBytes)
                            } else {
                                src.getInputStream(entry).use { input ->
                                    var read = input.read(buf)
                                    while (read >= 0) {
                                        out.write(buf, 0, read)
                                        read = input.read(buf)
                                    }
                                }
                            }
                        }
                        out.closeEntry()
                    }
                    if (shouldInjectMap && erbRootPrefix != null) {
                        out.putNextEntry(ZipEntry("${erbRootPrefix}MISTBELL_UNIFIED_MAP.ERB"))
                        out.write(("\uFEFF" + MISTBELL_UNIFIED_MAP_ERB).toByteArray(Charsets.UTF_8))
                        out.closeEntry()
                    }
                    if (shouldInjectOcgHelper && erbRootPrefix != null) {
                        out.putNextEntry(
                            ZipEntry("${erbRootPrefix}${EraDuelPatchBase.HELPER_ERB_FILENAME}"),
                        )
                        out.write(EraDuelPatchBase.buildHelperErbText().toByteArray(Charsets.UTF_8))
                        out.closeEntry()
                    }
                }
            }
            if (cachedZip.exists()) cachedZip.delete()
            if (!temp.renameTo(cachedZip)) {
                return sourceZip
            }
            outDir.listFiles { f -> f != cachedZip && f.name.endsWith(".zip") }?.forEach { it.delete() }
            return cachedZip
        } catch (_: Throwable) {
            temp.delete()
            return sourceZip
        }
    }

    private fun openZipSmart(zipFile: File): ZipFile =
        runCatching { ZipFile(zipFile, Charsets.UTF_8) }
            .recoverCatching { ZipFile(zipFile, Charset.forName("MS932")) }
            .getOrElse { ZipFile(zipFile) }

    fun patchWorkspaceScriptsIfNeeded(gameDir: String?) {
        if (gameDir.isNullOrBlank()) return
        val root = File(gameDir)
        if (!root.isDirectory || !root.canWrite()) return
        val profile = EraGameProfileDetector.detectForDirectory(gameDir)
        runCatching {
            val erbDir =
                listOf(File(root, "ERB"), File(root, "erb")).firstOrNull { it.isDirectory }
                    ?: return@runCatching
            val ocgHelperLower = EraDuelPatchBase.HELPER_ERB_FILENAME.lowercase()
            erbDir.walkTopDown()
                .filter { f ->
                    f.isFile &&
                        (f.extension.equals("erb", true) || (profile.allowsEraOcgPatches && f.extension.equals("erh", true)))
                }
                .forEach { erb ->
                    if (!erb.canWrite()) return@forEach
                    val norm = erb.invariantSeparatorsPath.lowercase()
                    if (norm.endsWith(ocgHelperLower)) return@forEach
                    val raw = erb.readBytes()
                    val patched = patchErbBytesIfNeeded(norm, raw, profile)
                    if (patched != null) {
                        erb.writeBytes(patched)
                    }
                }
            val mapFile = File(erbDir, "MISTBELL_UNIFIED_MAP.ERB")
            if (profile.allowsEraTwPatches) {
                if (erbDir.canWrite()) {
                    mapFile.writeText("\uFEFF" + MISTBELL_UNIFIED_MAP_ERB, Charsets.UTF_8)
                }
            } else if (mapFile.isFile) {
                runCatching { mapFile.delete() }
            }

            val ocgHelperFile = File(erbDir, EraDuelPatchBase.HELPER_ERB_FILENAME)
            if (profile.allowsEraOcgPatches) {
                if (erbDir.canWrite()) {
                    ocgHelperFile.writeText(EraDuelPatchBase.buildHelperErbText(), Charsets.UTF_8)
                }
            } else if (ocgHelperFile.isFile) {
                runCatching { ocgHelperFile.delete() }
            }
        }
    }

    @Suppress("UnusedParameter")
    fun syncSummonedToWorkspace(
        context: Context,
        gameKeyHint: String?,
        gameDir: String?,
        cards: List<CustomCharaCard>,
    ): String {
        if (gameDir.isNullOrBlank()) return "已保存至应用独立隔离库（待游戏工作区挂载后自动同步）"
        val dir = File(gameDir)
        if (!dir.isDirectory || !dir.canWrite()) {
            return "当前游戏工作区只读；已在前端舞台同步呈现，完整引擎加载需经打包器重新导入"
        }
        patchWorkspaceScriptsIfNeeded(gameDir)
        val charaDir = File(dir, "CSV/Chara").apply { mkdirs() }
        val manifestFile = File(charaDir, MANIFEST_NAME)
        val previous =
            if (manifestFile.isFile) {
                runCatching {
                    val arr = JSONArray(manifestFile.readText(Charsets.UTF_8))
                    (0 until arr.length()).map { arr.getString(it) }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        previous.forEach { rel -> runCatching { File(charaDir, rel).delete() } }

        val active = cards.filter { it.summoned }
        val created = JSONArray()
        active.forEach { card ->
            val fileName = "Chara${card.charaNo}_Custom.csv"
            val normalized = validateAndNormalizeCsv(card.rawCsv, card.charaNo).normalizedCsv
            val body = normalized.trimStart('\uFEFF')
            File(charaDir, fileName).writeText("\uFEFF" + body, Charsets.UTF_8)
            created.put(fileName)
        }
        manifestFile.writeText(created.toString(), Charsets.UTF_8)
        val erbDir = File(dir, "ERB")
        val writeShim = EraGameProfileDetector.detectForDirectory(gameDir).allowsEraTwPatches
        if (writeShim && erbDir.isDirectory && erbDir.canWrite()) {
            val shimDir = File(erbDir, "CUSTOM_SUMMON").apply { mkdirs() }
            File(shimDir, "CUSTOM_CHARA_SUMMON.ERB").writeText(DEFAULT_ERB_SHIM, Charsets.UTF_8)
        }
        return "已同步 ${active.size} 名自建 CSV 角色至孤立号段（$CUSTOM_ID_MIN..$CUSTOM_ID_MAX）"
    }

    fun createNewCard(
        context: Context,
        gameKeyHint: String?,
        gameDir: String?,
        name: String,
        callName: String,
        title: String,
        rawCsv: String,
        portraitPath: String?,
    ): Pair<CustomCharaCard, CsvValidationResult> {
        val allocNo = allocateSafeId(context, gameKeyHint, gameDir)
        val check = validateAndNormalizeCsv(rawCsv, allocNo)
        val card =
            CustomCharaCard(
                id = UUID.randomUUID().toString(),
                charaNo = check.parsedNo ?: allocNo,
                name = check.parsedName ?: name.ifBlank { "自建角色$allocNo" },
                callName = check.parsedCallName ?: callName.ifBlank { name.ifBlank { "旅人" } },
                title = title.ifBlank { "自建CSV角色" },
                rawCsv = check.normalizedCsv,
                portraitPath = portraitPath,
                summoned = true,
                accompanyInRoom = true,
            )
        return card to check
    }

    const val DEFAULT_ERB_SHIM: String =
        """;====================================================================
; Mistbell 通用自建 CSV 召唤与存档隔离桥接脚本
;====================================================================
@CUSTOM_SUMMON_SYNC
#DIM L_NO
#DIM L_IDX
FOR L_NO, 9001, 10000
    SIF !EXISTCSV(L_NO)
        CONTINUE
    L_IDX = FINDCHARA(NO, L_NO)
    IF L_IDX < 0
        ADDCHARA L_NO
        L_IDX = CHARANUM - 1
        SIF MAXBASE:L_IDX:体力 <= 0
            MAXBASE:L_IDX:体力 = 2000
        SIF MAXBASE:L_IDX:気力 <= 0
            MAXBASE:L_IDX:気力 = 2000
        BASE:L_IDX:体力 = MAXBASE:L_IDX:体力
        BASE:L_IDX:気力 = MAXBASE:L_IDX:気力
    ENDIF
    IF L_IDX >= 0
        CFLAG:L_IDX:現在位置 = CFLAG:MASTER:現在位置
    ENDIF
NEXT
RETURN 1
"""

    const val MISTBELL_UNIFIED_MAP_ERB: String =
        """;====================================================================
; Mistbell 统一地图指令 99000（v9：原生对齐 GMF_MAP_MODE/GMF_現在拠点位置账本 + 400↔604 真闭合 + 自愈旧存档）
;====================================================================
@MBMAP_IS_VALID_NAME(ARGS_NAME)
#FUNCTION
#DIMS ARGS_NAME
SIF ARGS_NAME == "" || ARGS_NAME == "不明" || ARGS_NAME == "-" || ARGS_NAME == "--" || ARGS_NAME == "---" || ARGS_NAME == "？"
	RETURNF 0
SIF STRFIND(ARGS_NAME, "错误") >= 0 || STRFIND(ARGS_NAME, "エラー") >= 0 || STRFIND(ARGS_NAME, "途中") >= 0
	RETURNF 0
RETURNF 1

@MBMAP_INDOOR_NAME(ARG_ID, ARG_IS_MAIN)
#FUNCTIONS
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_ID
#DIM ARG_IS_MAIN
#DIMS DYNAMIC L_RES
SIF ARG_ID <= 0 || (ARG_ID % 100) == 0 || (ARG_ID % 100) >= 97
	RETURNF ""
IF ARG_IS_MAIN && IN_HOME(ARG_ID) == 1
	L_RES = %NAME_FROM_PLACE(ARG_ID)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
ENDIF
IF INRANGE(ARG_ID, 1, 1199)
	L_RES = %STR_TR(8000 + ARG_ID)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
	SIF MBMAP_IS_VALID_NAME(STR:(8000 + ARG_ID))
		RETURNF STR:(8000 + ARG_ID)
ENDIF
IF INRANGE(ARG_ID, 1, 96)
	L_RES = %STR_TR(ARG_ID)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
	SIF MBMAP_IS_VALID_NAME(STR:ARG_ID)
		RETURNF STR:ARG_ID
ENDIF
IF (ARG_ID % 10) != 0
	L_RES = %NAME_FROM_PLACE(ARG_ID)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
ENDIF
RETURNF ""

@MBMAP_OUTDOOR_NAME(ARG_ID)
#FUNCTIONS
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_ID
#DIMS DYNAMIC L_RES
SIF ARG_ID <= 0 || (ARG_ID % 100) == 0 || (ARG_ID % 100) >= 97
	RETURNF ""
IF ARG_ID >= 10 && (ARG_ID % 10 == 0) && INRANGE(ARG_ID / 10, 1, 199)
	L_RES = %STR_TR(6000 + ARG_ID / 10)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
	L_RES = %STR:(6000 + ARG_ID / 10)%
	SIF MBMAP_IS_VALID_NAME(L_RES)
		RETURNF L_RES
ENDIF
L_RES = %NAME_FROM_PLACE(ARG_ID)%
SIF MBMAP_IS_VALID_NAME(L_RES)
	RETURNF L_RES
RETURNF ""

@MBMAP_ROOM_NAME(ARG_ID, ARG_INDOOR)
#FUNCTIONS
#DIM ARG_ID
#DIM ARG_INDOOR
SIF ARG_INDOOR
	RETURNF MBMAP_INDOOR_NAME(ARG_ID, GET_MAPID(ARG_ID) == MAIN_MAP)
RETURNF MBMAP_OUTDOOR_NAME(ARG_ID)

@MBMAP_IS_VALID_INDOOR_ID(ARG_ID, ARG_MAP)
#FUNCTION
#DIM ARG_ID
#DIM ARG_MAP
#DIM DYNAMIC L_MAX
SIF ARG_ID <= 0 || GET_MAPID(ARG_ID) != ARG_MAP
	RETURNF 0
SIF !INRANGE(ARG_ID % 100, 1, 96)
	RETURNF 0
IF GMF_GETBIT("幻想乡大地图") && GMF_MAXROOM:ARG_MAP > ARG_MAP * 100
	L_MAX = MIN(GMF_MAXROOM:ARG_MAP, ARG_MAP * 100 + 97)
	SIF ARG_ID >= L_MAX
		RETURNF 0
ELSEIF ARG_MAP == MAIN_MAP && MAXROOM > ARG_MAP * 100
	SIF ARG_ID >= MIN(MAXROOM, ARG_MAP * 100 + 97)
		RETURNF 0
ENDIF
SIF MBMAP_INDOOR_NAME(ARG_ID, ARG_MAP == MAIN_MAP) != ""
	RETURNF 1
RETURNF 0

@MBMAP_IS_VALID_ROOM_POS(ARG_POS, ARG_MAP)
#FUNCTION
#DIM ARG_POS
#DIM ARG_MAP
SIF ARG_POS <= 0 || GET_MAPID(ARG_POS) != ARG_MAP
	RETURNF 0
SIF !INRANGE(ARG_POS % 100, 1, 96)
	RETURNF 0
SIF GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(ARG_MAP) && GMF_MAXROOM:ARG_MAP > ARG_MAP * 100
	RETURNF MBMAP_IS_VALID_INDOOR_ID(ARG_POS, ARG_MAP)
SIF MBMAP_INDOOR_NAME(ARG_POS, ARG_MAP == MAIN_MAP) != "" || MBMAP_OUTDOOR_NAME(ARG_POS) != ""
	RETURNF 1
RETURNF 0

@MBMAP_FIND_ENTRY_POS(ARG_MAP, ARG_INDOOR)
#FUNCTION
#DIM ARG_MAP
#DIM ARG_INDOOR
#DIM DYNAMIC L_K
#DIM DYNAMIC L_POS
#DIM DYNAMIC L_MAX
IF !ARG_INDOOR
	FOR L_K, 1, 10
		L_POS = ARG_MAP * 100 + L_K * 10
		SIF MBMAP_OUTDOOR_NAME(L_POS) != ""
			RETURNF L_POS
	NEXT
ENDIF
SIF GMF_GETBIT("幻想乡大地图") && MBMAP_IS_VALID_INDOOR_ID(GMF_ENTRANCE:ARG_MAP, ARG_MAP)
	RETURNF GMF_ENTRANCE:ARG_MAP
L_MAX = (GMF_GETBIT("幻想乡大地图") && GMF_MAXROOM:ARG_MAP > ARG_MAP * 100) ? MIN(GMF_MAXROOM:ARG_MAP - ARG_MAP * 100, 97) # 97
FOR L_K, 1, L_MAX
	L_POS = ARG_MAP * 100 + L_K
	SIF MBMAP_IS_VALID_INDOOR_ID(L_POS, ARG_MAP)
		RETURNF L_POS
NEXT
FOR L_K, 1, 10
	L_POS = ARG_MAP * 100 + L_K * 10
	SIF MBMAP_OUTDOOR_NAME(L_POS) != ""
		RETURNF L_POS
NEXT
RETURNF ARG_MAP * 100 + (ARG_INDOOR ? 1 # 10)

; 判定真实老家：GMF 始终维持 MAIN_MAP == GMF_HOME_MAP，未初始化 GMF 时直接回退 MAIN_MAP，杜绝非 0 号老家被误判为博丽神社
@MBMAP_RESOLVE_HOME()
#FUNCTION
SIF GMF_GETBIT("幻想乡大地图") && INRANGE(GMF_HOME_MAP, 0, MAXHOME - 1) && GET_EXISTMAP(GMF_HOME_MAP) && GMF_MAXROOM:GMF_HOME_MAP > 0
	RETURNF GMF_HOME_MAP
RETURNF MAIN_MAP

; 统一判定同行/约会伴侣（纳入 IS_DATING_WITH_PLAYER，剔除睡眠/衰弱/出禁，绝不误捕非约会路人）
@MBMAP_IS_COMPANION(ARG_CHARA, ARG_CUR_MAP, ARG_HOME_MAP)
#FUNCTION
#DIM ARG_CHARA
#DIM ARG_CUR_MAP
#DIM ARG_HOME_MAP
SIF ARG_CHARA <= 0 || ARG_CHARA >= CHARANUM
	RETURNF 0
SIF CFLAG:ARG_CHARA:出禁 || CFLAG:ARG_CHARA:睡眠 || CFLAG:ARG_CHARA:衰弱
	RETURNF 0
SIF CFLAG:ARG_CHARA:同行 > 0
	RETURNF 1
SIF IS_DATING_WITH_PLAYER(ARG_CHARA)
	RETURNF 1
SIF CHK_DATENOW(CFLAG:ARG_CHARA:约会中)
	RETURNF 1
RETURNF 0

; 仅用于判断当前坐标是否处于有效大地图室内态（同时拦截 #480 超界与 #810 空房号）
@MBMAP_IS_CURRENTLY_INDOOR(ARG_POS, ARG_CUR_MAP, ARG_HOME_MAP)
#FUNCTION
#DIM ARG_POS
#DIM ARG_CUR_MAP
#DIM ARG_HOME_MAP
SIF ARG_POS <= 0 || (ARG_POS % 100) >= 97 || (ARG_POS % 100) == 0
	RETURNF 0
IF GMF_GETBIT("幻想乡大地图") && GMF_MAXROOM:ARG_CUR_MAP > ARG_CUR_MAP * 100
	SIF !GMF_IS_ODEKAKE(-1) && MBMAP_IS_VALID_INDOOR_ID(ARG_POS, ARG_CUR_MAP)
		RETURNF 1
	RETURNF 0
ENDIF
SIF ARG_CUR_MAP == ARG_HOME_MAP && MBMAP_IS_VALID_INDOOR_ID(ARG_POS, ARG_CUR_MAP)
	RETURNF 1
RETURNF 0

@MBMAP_SAFE_WALK_COST(ARG_FROM, ARG_TO)
#FUNCTION
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_FROM
#DIM ARG_TO
SIF ARG_FROM <= 0 || ARG_TO <= 0
	RETURNF 10
SIF ARG_FROM == ARG_TO
	RETURNF 0
SIF GROUPMATCH(ARG_FROM, OMANEKIBEYA(), SUKIMA()) || GROUPMATCH(ARG_TO, OMANEKIBEYA(), SUKIMA())
	RETURNF 10
SIF (ARG_FROM % 10 != 0) || (ARG_TO % 10 != 0)
	RETURNF 10
IF !GMF_GETBIT("幻想乡大地图")
	SIF GET_MAPID(ARG_FROM) == MAIN_MAP || GET_MAPID(ARG_TO) == MAIN_MAP
		RETURNF 10
ENDIF
RETURNF MAX(散步所要時間(ARG_FROM, ARG_TO, 0), 1)

; 同步单个同伴的 GMF 账本（与 @GMF_JOINT_MOVE 语义 100% 一致）
@MBMAP_SYNC_COMP_LEDGER(ARG_CHARA, ARG_POS, ARG_IS_INDOOR)
#DIM ARG_CHARA
#DIM ARG_POS
#DIM ARG_IS_INDOOR
#DIM DYNAMIC L_INV
SIF !GMF_GETBIT("幻想乡大地图")
	RETURN
IF ARG_IS_INDOOR
	CFLAG:ARG_CHARA:GMF_現在拠点位置 = ARG_POS
ELSE
	L_INV = GMF_GET_MAP_REPLACEMENT_INVERSE(ARG_POS)
	SIF MBMAP_IS_VALID_INDOOR_ID(L_INV, GET_MAPID(L_INV))
		CFLAG:ARG_CHARA:GMF_現在拠点位置 = L_INV
ENDIF

; 确保 GMF 全地图房间表已就绪（仅在从未开过大地图的旧存档上首次切外地大地图时触发一次）
@MBMAP_ENSURE_GMF_READY(ARG_MAP)
#DIM ARG_MAP
IF !GMF_GETBIT("幻想乡大地图")
	CALL GMF_SETBIT("幻想乡大地图")
ENDIF
IF GMF_MAXROOM:ARG_MAP <= ARG_MAP * 100
	CALL GMF_ALL_MAP_ROOMSETTING
	CALL GRAPH_DB_REBUILD_ALL
ENDIF

; 干净解除同行/约会（严格按原版 MOVEMENT2 逻辑清标，绝不在外地重调 SET_DATE 冲垮坐标/触发弹窗）
@MISTBELL_DISMISS_COMPANIONS(ARG_NO)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_NO
#DIM DYNAMIC L_C
#DIM DYNAMIC L_IDX
#DIM DYNAMIC L_HOME
#DIM DYNAMIC L_CUR_MAP
#DIM DYNAMIC L_REMAIN
L_HOME = MBMAP_RESOLVE_HOME()
L_CUR_MAP = GET_MAPID(CFLAG:MASTER:現在位置)
IF ARG_NO > 0
	L_IDX = FINDCHARA(NO, ARG_NO)
	IF L_IDX > 0 && L_IDX < CHARANUM
		CFLAG:L_IDX:同行 = 0
		CFLAG:L_IDX:同行準備 = 0
		TEQUIP:L_IDX:相合伞 = 0
		CFLAG:L_IDX:约会中 = L_HOME
		SIF MOREDATE
			CALL REMOVE_FROM_GROUP_DATE(L_IDX)
		SIF FLAG:约会的对象 == L_IDX
			CALL CLEAR_DATE_PARTNER()
	ENDIF
ELSE
	FOR L_C, 1, CHARANUM
		IF MBMAP_IS_COMPANION(L_C, L_CUR_MAP, L_HOME)
			CFLAG:L_C:同行 = 0
			CFLAG:L_C:同行準備 = 0
			TEQUIP:L_C:相合伞 = 0
			CFLAG:L_C:约会中 = L_HOME
			SIF MOREDATE
				CALL REMOVE_FROM_GROUP_DATE(L_C)
		ENDIF
	NEXT
ENDIF
L_REMAIN = 0
FOR L_C, 1, CHARANUM
	SIF MBMAP_IS_COMPANION(L_C, L_CUR_MAP, L_HOME)
		L_REMAIN += 1
NEXT
IF L_REMAIN == 0
	CFLAG:MASTER:同行 = 0
	TFLAG:约会道中 = 0
	TFLAG:约会前好感度 = 0
	CALL CLEAR_DATE_PARTNER()
	IF MOREDATE
		NumberOfDates = 0
		VARSET Datees, 0
		VARSET DatesPrevLike, 0
	ENDIF
	SIF L_CUR_MAP == L_HOME
		CFLAG:MASTER:约会中 = L_HOME
ENDIF
TRYCALL TARGETSET_CHACK
RETURN 1

@MISTBELL_UNIFIED_MAP
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM DYNAMIC L_CUR_MAP
#DIM DYNAMIC L_HOME_MAP
#DIM DYNAMIC L_INDOOR
#DIM DYNAMIC L_START
#DIM DYNAMIC L_END
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_BASE_ID
#DIM DYNAMIC L_CUR
#DIM DYNAMIC L_LOCKED
#DIM DYNAMIC L_CAN_ENTER
#DIM DYNAMIC L_COST
#DIM DYNAMIC L_WALK_MIN
#DIM DYNAMIC L_TSP_COST
#DIM DYNAMIC L_OUT_FROM
#DIM DYNAMIC L_INV_POS
#DIM DYNAMIC L_REG
#DIM DYNAMIC L_WARP
#DIM DYNAMIC L_WARP_DUP
#DIM DYNAMIC L_ESC
#DIM DYNAMIC L_CAN_PRIVATE
#DIM DYNAMIC L_CAN_HOME
#DIM DYNAMIC L_TARGET
#DIM DYNAMIC L_DEST_POS
#DIM DYNAMIC L_DID_SWITCH
#DIM DYNAMIC L_LAND_INDOOR
#DIM DYNAMIC L_TSP_JUMP
#DIM DYNAMIC L_FALLBACK_SOLO
#DIM DYNAMIC L_COMP_ONE
#DIM DYNAMIC L_COMP_CNT
#DIM DYNAMIC L_COMP_LIST, 200
#DIM DYNAMIC L_C
#DIM DYNAMIC L_I
#DIM DYNAMIC L_HAS_COMP
#DIM DYNAMIC L_IS_DATE_ROAD
#DIM DYNAMIC L_ROAD_MIN
#DIM DYNAMIC L_TIME_BEFORE
#DIMS DYNAMIC L_NAME
#DIMS DYNAMIC L_BASE_NAME

; 1. 强状态锁检查
IF CFLAG:诶嘿嘿
	L_ESC = (CFLAG:诶嘿嘿 == 2) ? 850 # 999
	PRINTFORML @MBMAP|LOCKED|当前处于幽会或被推倒状态，请先脱身后再移动|{L_ESC}
	RETURN 0
ENDIF
IF CFLAG:MASTER:恶作剧
	PRINTL @MBMAP|LOCKED|当前处于恶作剧状态，无法移动|999
	RETURN 0
ENDIF
IF CFLAG:MASTER:陪睡中
	PRINTL @MBMAP|LOCKED|当前处于陪睡状态，请先离开被窝|999
	RETURN 0
ENDIF
IF TFLAG:妄想中
	PRINTL @MBMAP|LOCKED|当前处于妄想事件状态，暂时无法移动|0
	RETURN 0
ENDIF
IF CFLAG:MASTER:現在位置 == OMANEKIBEYA() && !IS_GAP_GUEST(MASTER)
	PRINTL @MBMAP|LOCKED|当前位于招待房间内，无法直接打开地图|0
	RETURN 0
ENDIF

; 2. 解析真实老家与当前区域
L_HOME_MAP = MBMAP_RESOLVE_HOME()

L_IS_DATE_ROAD = (TFLAG:约会道中 > 0) ? 1 # 0
L_ROAD_MIN = 0
IF L_IS_DATE_ROAD
	L_ROAD_MIN = (TFLAG:约会道中 > 1000) ? (TFLAG:约会道中 - 1000) # TFLAG:约会道中
	SIF L_ROAD_MIN < 0
		L_ROAD_MIN = 10
ENDIF

L_CUR_MAP = GET_MAPID(CFLAG:MASTER:現在位置)
IF !INRANGE(L_CUR_MAP, 0, MAXHOME - 1) || !GET_EXISTMAP(L_CUR_MAP)
	L_CUR_MAP = (CHK_DATENOW(CFLAG:MASTER:约会中) && INRANGE(CFLAG:MASTER:约会中, 0, MAXHOME - 1)) ? CFLAG:MASTER:约会中 # L_HOME_MAP
ENDIF
IF L_IS_DATE_ROAD && CHK_DATENOW(CFLAG:MASTER:约会中) && INRANGE(CFLAG:MASTER:约会中, 0, MAXHOME - 1) && GET_EXISTMAP(CFLAG:MASTER:约会中)
	L_CUR_MAP = CFLAG:MASTER:约会中
ENDIF

; 3. 快照全部同行/约会伴侣
L_COMP_ONE = 0
L_COMP_CNT = 0
FOR L_C, 1, CHARANUM
	IF MBMAP_IS_COMPANION(L_C, L_CUR_MAP, L_HOME_MAP)
		SIF L_COMP_ONE == 0
			L_COMP_ONE = L_C
		IF L_COMP_CNT < 200
			L_COMP_LIST:L_COMP_CNT = L_C
			L_COMP_CNT += 1
		ENDIF
	ENDIF
NEXT
L_HAS_COMP = (L_COMP_CNT > 0) ? 1 # 0

; 4. 救出 97/99(隙间)/0 异常落点，并判定当前室内外模式
L_INDOOR = 0
IF !L_IS_DATE_ROAD
	IF (CFLAG:MASTER:現在位置 % 100) == 97 || (!IS_GAP_GUEST(MASTER) && ((CFLAG:MASTER:現在位置 % 100) == 99 || CFLAG:MASTER:現在位置 == 0))
		SIF L_CUR_MAP == L_HOME_MAP && GMF_GETBIT("幻想乡大地图")
			GMF_MAP_MODE = 0
		L_LAND_INDOOR = (L_CUR_MAP == L_HOME_MAP) || (GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1))
		L_DEST_POS = MBMAP_FIND_ENTRY_POS(L_CUR_MAP, L_LAND_INDOOR)
		CFLAG:MASTER:現在位置 = L_DEST_POS
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			CFLAG:L_C:現在位置 = L_DEST_POS
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, L_DEST_POS, L_LAND_INDOOR)
		NEXT
	ENDIF
	L_INDOOR = MBMAP_IS_CURRENTLY_INDOOR(CFLAG:MASTER:現在位置, L_CUR_MAP, L_HOME_MAP)
ENDIF

IF L_IS_DATE_ROAD
	L_NAME = %GET_MAPNAME(L_CUR_MAP)%
	SIF !MBMAP_IS_VALID_NAME(L_NAME)
		L_NAME = 目的地
	PRINTFORML @MBMAP|BEGIN|{L_CUR_MAP}|{CFLAG:MASTER:現在位置}|前往%L_NAME%途中（余{L_ROAD_MIN}分）|0
ELSE
	L_NAME = %MBMAP_ROOM_NAME(CFLAG:MASTER:現在位置, L_INDOOR)%
	SIF L_NAME == ""
		L_NAME = %GET_MAPNAME(L_CUR_MAP)%
	PRINTFORML @MBMAP|BEGIN|{L_CUR_MAP}|{CFLAG:MASTER:現在位置}|%L_NAME%|{L_INDOOR}
ENDIF

; 5. 输出大地图室内房间 LOCAL (10000+ID) 与小地图散步点 OUTDOOR (15000+ID)
IF L_IS_DATE_ROAD
	PRINTBUTTON @"@MBMAP|LOCAL|29996|立即赶往%L_NAME%（余{L_ROAD_MIN}分）|{L_ROAD_MIN}|0|0", 29996
	PRINTL
ELSE
	L_START = L_CUR_MAP * 100 + 1
	L_END = L_CUR_MAP * 100 + 97
	IF GMF_GETBIT("幻想乡大地图") && GMF_MAXROOM:L_CUR_MAP > L_CUR_MAP * 100
		L_END = MIN(GMF_MAXROOM:L_CUR_MAP, L_CUR_MAP * 100 + 97)
	ELSEIF L_CUR_MAP == MAIN_MAP
		L_START = MINROOM()
		L_END = MIN(MAXROOM, L_CUR_MAP * 100 + 97)
	ENDIF
	SIF L_START < L_CUR_MAP * 100 + 1 || L_START >= L_CUR_MAP * 100 + 97
		L_START = L_CUR_MAP * 100 + 1
	SIF L_END <= L_START
		L_END = L_CUR_MAP * 100 + 97

	FOR L_ID, L_START, L_END
		SIF !MBMAP_IS_VALID_INDOOR_ID(L_ID, L_CUR_MAP)
			CONTINUE
		L_NAME = %MBMAP_INDOOR_NAME(L_ID, L_CUR_MAP == MAIN_MAP)%
		SIF L_NAME == ""
			CONTINUE
		IF L_ID % 10 != 0
			L_BASE_ID = (L_ID / 10) * 10
			L_BASE_NAME = %MBMAP_INDOOR_NAME(L_BASE_ID, L_CUR_MAP == MAIN_MAP)%
			IF L_BASE_ID > L_CUR_MAP * 100 && L_BASE_NAME != "" && L_NAME == L_BASE_NAME && MBMAP_INDOOR_NAME(L_BASE_ID + 1, L_CUR_MAP == MAIN_MAP) == L_BASE_NAME && MBMAP_INDOOR_NAME(L_BASE_ID + 2, L_CUR_MAP == MAIN_MAP) == L_BASE_NAME
				CONTINUE
			ENDIF
		ENDIF
		L_CUR = (L_INDOOR && L_ID == CFLAG:MASTER:現在位置) ? 1 # 0
		L_LOCKED = 0
		IF L_CUR == 0 && L_INDOOR
			IF L_CUR_MAP == MAIN_MAP && IN_HOME(L_ID) == 1
				L_LOCKED = (MAP_CAN_MOVE(L_ID, MASTER) == 0) ? 1 # 0
			ELSEIF GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1) && GMF_IN_HOME(L_ID) == 1
				L_LOCKED = (GMF_MAP_METHODF(L_ID, 2, "MAP_CAN_MOVE", 1, L_ID, MASTER) == 0) ? 1 # 0
			ENDIF
			TFLAG:移動不能メッセージ = 0
		ENDIF
		PRINTBUTTON @"@MBMAP|LOCAL|{L_ID}|%L_NAME%|0|{L_CUR}|{L_LOCKED}", 10000 + L_ID
		PRINTL
	NEXT

	; 非真老家时输出小地图散步点（若当前在大地图，先映射出对应小地图节点再算步行时间）
	IF L_CUR_MAP != L_HOME_MAP
		IF L_INDOOR
			L_OUT_FROM = GETMETH(@"MAP_SEARCH_REPLACEMENT_{L_CUR_MAP}", CFLAG:MASTER:現在位置, CFLAG:MASTER:現在位置)
		ELSE
			L_OUT_FROM = CFLAG:MASTER:現在位置
		ENDIF
		FOR L_C, 1, 10
			L_ID = L_CUR_MAP * 100 + L_C * 10
			L_NAME = %MBMAP_OUTDOOR_NAME(L_ID)%
			SIF L_NAME == ""
				CONTINUE
			L_CUR = (!L_INDOOR && L_ID == CFLAG:MASTER:現在位置) ? 1 # 0
			L_COST = L_CUR ? 0 # MBMAP_SAFE_WALK_COST(L_OUT_FROM, L_ID)
			PRINTBUTTON @"@MBMAP|OUTDOOR|{L_ID}|%L_NAME%|{L_COST}|{L_CUR}|0", 15000 + L_ID
			PRINTL
		NEXT
		L_WARP = 0
		IF !L_INDOOR && CFLAG:MASTER:現在位置 % 10 == 0
			L_WARP = ODEKAKEMAP_SETTING(CFLAG:MASTER:現在位置, "特殊ワープ")
		ENDIF
		L_WARP_DUP = (L_WARP / 100 == L_CUR_MAP && L_WARP % 10 == 0 && INRANGE((L_WARP % 100) / 10, 1, 9)) ? 1 # 0
		IF L_WARP > 0 && !L_WARP_DUP && MBMAP_OUTDOOR_NAME(L_WARP) != ""
			L_NAME = %MBMAP_OUTDOOR_NAME(L_WARP)%
			PRINTBUTTON @"@MBMAP|OUTDOOR|{L_WARP}|%L_NAME%|10|0|0", 15000 + L_WARP
			PRINTL
		ENDIF
	ENDIF
ENDIF

; 6. 输出全部跨区域大地图
FOR L_REG, 0, MAXHOME
	SIF !GET_EXISTMAP(L_REG)
		CONTINUE
	L_CUR = (!L_IS_DATE_ROAD && L_REG == L_CUR_MAP) ? 1 # 0
	IF L_CUR
		L_COST = 0
	ELSEIF FLAG:時間停止 || (GETBIT(FLAG:瞬間移動, AT_HOME(MASTER)) && !L_HAS_COMP)
		L_COST = TIME_REQUIRED(L_CUR_MAP, L_REG) * 3
	ELSE
		L_COST = TIME_REQUIRED(L_CUR_MAP, L_REG)
	ENDIF
	PRINTBUTTON @"@MBMAP|WORLD|{L_REG}|%GET_MAPNAME(L_REG)%|{L_COST}|{L_CUR}|0", 20000 + L_REG
	PRINTL
NEXT

IF L_IS_DATE_ROAD
	PRINTBUTTON "@MBMAP|ACTION|DETOUR|约会绕道", 29995
	PRINTL
ENDIF
IF L_HAS_COMP
	PRINTBUTTON @"@MBMAP|ACTION|DISMISS|解除同行({L_COMP_CNT}人)", 29994
	PRINTL
ENDIF
L_CAN_PRIVATE = (!L_IS_DATE_ROAD && L_INDOOR && CFLAG:MASTER:現在位置 != CFLAG:MASTER:初期位置 && L_CUR_MAP == L_HOME_MAP) ? 1 # 0
IF L_CAN_PRIVATE
	PRINTBUTTON "@MBMAP|ACTION|PRIVATE|返回私室", 29997
	PRINTL
ENDIF
L_CAN_HOME = (L_IS_DATE_ROAD || !AT_HOME(MASTER) || CHK_DATENOW(CFLAG:MASTER:约会中) || L_CUR_MAP != L_HOME_MAP) ? 1 # 0
IF L_CAN_HOME
	PRINTBUTTON "@MBMAP|ACTION|HOME|踏上归途", 29998
	PRINTL
ENDIF
; 寻人：不设素质门禁，任何存档常驻显示（内部按原版 QOL_HITOSAGASI 语义处理）
PRINTBUTTON "@MBMAP|ACTION|WHERE|寻人", 29993
PRINTL
IF (TALENT:MASTER:汚部屋察知 && AT_HOME(MASTER)) || MAGIC_IS_CLAIR()
	PRINTBUTTON "@MBMAP|ACTION|DIRT|脏房", 29992
	PRINTL
ENDIF
PRINTBUTTON "@MBMAP|ACTION|CANCEL|返回", 29999
PRINTL
PRINTL @MBMAP|END

INPUT

IF RESULT == 29999 || RESULT == -1
	PRINTL @MBMAP|EXIT|CANCEL
	RETURN 0
ENDIF

IF RESULT == 29994
	CALL MISTBELL_DISMISS_COMPANIONS(0)
	PRINTL @MBMAP|EXIT|DISMISS
	RETURN 1
ENDIF

; 寻人（不依赖 居場所察知/千里眼）：直接按原版 811 分支的语义内联执行
IF RESULT == 29993
	PRINTL @MBMAP|EXIT|WHERE
	TFLAG:206 = CFLAG:MASTER:現在位置
	CALL QOL_HITOSAGASI(, 1)
	IF RESULT > 0 && !(CFLAG:诶嘿嘿 || CFLAG:恶作剧 || CFLAG:陪睡中)
		TFLAG:指定移动目的地 = RESULT
		RETURN 400
	ENDIF
	RETURN 1
ENDIF

; 脏房（汚部屋察知，仅在家）：交回 USERCOM 的 812 原版分支
IF RESULT == 29992 && ((TALENT:MASTER:汚部屋察知 && AT_HOME(MASTER)) || MAGIC_IS_CLAIR())
	PRINTL @MBMAP|EXIT|DIRT
	RETURN 812
ENDIF

IF RESULT == 29995 && L_IS_DATE_ROAD
	SIF TFLAG:约会道中 > 1000
		TFLAG:约会道中 = L_ROAD_MIN
	PRINTL @MBMAP|EXIT|DETOUR
	RETURN 605
ENDIF

; 约会道中一键直达
IF RESULT == 29996 && L_IS_DATE_ROAD
	TIME += L_ROAD_MIN
	TFLAG:约会道中 = 0
	IF !MBMAP_IS_VALID_ROOM_POS(CFLAG:MASTER:現在位置, L_CUR_MAP)
		SIF GMF_GETBIT("幻想乡大地图") && GMF_MAP_FORCE_MODE == 0
			GMF_MAP_FORCE_MODE = 1
		CALL SET_DATE(L_CUR_MAP, L_COMP_ONE, 0)
		TFLAG:约会道中 = 0
	ENDIF
	L_LAND_INDOOR = GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1)
	IF !MBMAP_IS_VALID_ROOM_POS(CFLAG:MASTER:現在位置, L_CUR_MAP)
		CFLAG:MASTER:現在位置 = MBMAP_FIND_ENTRY_POS(L_CUR_MAP, L_LAND_INDOOR)
	ENDIF
	IF L_HAS_COMP
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		CFLAG:MASTER:约会中 = L_CUR_MAP
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = CFLAG:MASTER:現在位置
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, CFLAG:MASTER:現在位置, L_LAND_INDOOR)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
			CFLAG:L_C:约会中 = L_CUR_MAP
		NEXT
	ENDIF
	TRYCALL TARGETSET_CHACK
	L_NAME = %MBMAP_ROOM_NAME(CFLAG:MASTER:現在位置, L_LAND_INDOOR)%
	SIF L_NAME != ""
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
	PRINTL @MBMAP|EXIT|OK
	RETURN 1
ENDIF

IF RESULT == 29997 && L_CAN_PRIVATE
	IF IN_HOME(CFLAG:MASTER:初期位置) != 1
		CFLAG:MASTER:初期位置 = 默认初期位置
	ENDIF
	L_TARGET = CFLAG:MASTER:初期位置
	SIF !MBMAP_IS_VALID_INDOOR_ID(L_TARGET, L_HOME_MAP)
		L_TARGET = MBMAP_FIND_ENTRY_POS(L_HOME_MAP, 1)
	IF FLAG:時間停止 && L_HAS_COMP
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTFORMW 要和女孩子一起移动的话请解除时间停止
		RETURN 0
	ENDIF
	IF FLAG:時間停止 && BASE:MASTER:TSP < 2
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTW TSP不足
		RETURN 0
	ENDIF
	SIF GMF_GETBIT("幻想乡大地图")
		GMF_MAP_MODE = 0
	GMF_MAP_FORCE_MODE = 0
	CFLAG:MASTER:現在位置 = L_TARGET
	IF L_HAS_COMP
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = L_TARGET
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, L_TARGET, 1)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
		NEXT
	ENDIF
	IF FLAG:時間停止
		BASE:MASTER:TSP -= 2
	ELSE
		TIME += 2
	ENDIF
	SIF GMF_GETBIT("幻想乡大地图")
		TFLAG:地圖切換 = MAP_AREASELECT(L_HOME_MAP, L_TARGET)
	TRYCALL TARGETSET_CHACK
	L_NAME = %MBMAP_INDOOR_NAME(L_TARGET, 1)%
	SIF L_NAME != ""
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(L_TARGET)}|{L_TARGET}|%L_NAME%
	PRINTL @MBMAP|EXIT|OK
	RETURN 1
ENDIF

IF RESULT == 29998 && L_CAN_HOME
	IF FLAG:時間停止 && L_HAS_COMP
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTFORMW 要和女孩子一起回去的话请解除时间停止
		RETURN 0
	ENDIF
	TFLAG:约会道中 = 0
	CALL 从外面回家
	SIF GMF_GETBIT("幻想乡大地图")
		GMF_MAP_MODE = 0
	GMF_MAP_FORCE_MODE = 0
	IF !MBMAP_IS_VALID_INDOOR_ID(CFLAG:MASTER:現在位置, L_HOME_MAP)
		CFLAG:MASTER:現在位置 = MBMAP_FIND_ENTRY_POS(L_HOME_MAP, 1)
	ENDIF
	TRYCALL TARGETSET_CHACK
	L_NAME = %NAME_FROM_PLACE(CFLAG:MASTER:現在位置)%
	SIF !MBMAP_IS_VALID_NAME(L_NAME)
		L_NAME = %MBMAP_INDOOR_NAME(CFLAG:MASTER:現在位置, 1)%
	SIF MBMAP_IS_VALID_NAME(L_NAME)
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
	PRINTL @MBMAP|EXIT|HOME
	RETURN 1
ENDIF

; A. 点击【大地图：室内房间 (10001..11999)】（真 604→400 切换 + GMF 账本双写 + GMF_MAP_METHODF 门禁 + 不重复叠 TIME）
IF INRANGE(RESULT, 10001, 11999)
	L_TARGET = RESULT - 10000
	IF (L_TARGET % 100) >= 97 || (L_INDOOR && L_TARGET == CFLAG:MASTER:現在位置)
		PRINTL @MBMAP|EXIT|NOOP
		RETURN 0
	ENDIF
	IF FLAG:時間停止 && L_HAS_COMP
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTFORMW 要和女孩子一起移动的话请解除时间停止
		RETURN 0
	ENDIF
	IF FLAG:時間停止 && BASE:MASTER:TSP < 2
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTW TSP不足
		RETURN 0
	ENDIF

	L_DID_SWITCH = 0
	L_TIME_BEFORE = TIME
	IF L_CUR_MAP != L_HOME_MAP
		; 1) 懒初始化 GMF 全图数据（防旧存档 GMF_MAXROOM==0 被 GMF_LOCATION_FIX 全扔隙间）
		CALL MBMAP_ENSURE_GMF_READY(L_CUR_MAP)
		IF !MBMAP_IS_VALID_INDOOR_ID(L_TARGET, L_CUR_MAP)
			PRINTL @MBMAP|EXIT|NOOP
			RETURN 0
		ENDIF
		; 2) 仅当确实处于小地图模式（或异常小地图坐标）时，才调一次 GMF_604_TO_400
		IF GMF_IS_ODEKAKE(-1) || !MBMAP_IS_VALID_INDOOR_ID(CFLAG:MASTER:現在位置, L_CUR_MAP)
			L_INV_POS = GMF_GET_MAP_REPLACEMENT_INVERSE(CFLAG:MASTER:現在位置)
			SIF !MBMAP_IS_VALID_INDOOR_ID(L_INV_POS, L_CUR_MAP)
				L_INV_POS = MBMAP_FIND_ENTRY_POS(L_CUR_MAP, 1)
			; 切换前先把同行/约会伴侣的 GMF 账本对齐到落地入口，防 GMF_LOCATION_ODEKAKE_TO_HOME 把人拉回旧房间
			FOR L_I, 0, L_COMP_CNT
				L_C = L_COMP_LIST:L_I
				SIF L_C <= 0 || L_C >= CHARANUM
					CONTINUE
				CFLAG:L_C:GMF_現在拠点位置 = L_INV_POS
			NEXT
			CALL GMF_604_TO_400
			L_DID_SWITCH = 1
		ENDIF
		GMF_MAP_FORCE_MODE = 2
	ELSE
		IF GMF_GETBIT("幻想乡大地图") && GMF_IS_ODEKAKE(-1)
			L_INV_POS = GMF_GET_MAP_REPLACEMENT_INVERSE(CFLAG:MASTER:現在位置)
			SIF !MBMAP_IS_VALID_INDOOR_ID(L_INV_POS, L_CUR_MAP)
				L_INV_POS = MBMAP_FIND_ENTRY_POS(L_CUR_MAP, 1)
			FOR L_I, 0, L_COMP_CNT
				L_C = L_COMP_LIST:L_I
				SIF L_C <= 0 || L_C >= CHARANUM
					CONTINUE
				CFLAG:L_C:GMF_現在拠点位置 = L_INV_POS
			NEXT
			CALL GMF_604_TO_400
			L_DID_SWITCH = 1
		ENDIF
		SIF GMF_GETBIT("幻想乡大地图")
			GMF_MAP_MODE = 0
		GMF_MAP_FORCE_MODE = 0
	ENDIF

	; 3) 切换后先把伴侣对齐入口并刷新 TARGETSET_CHACK（使 CFLAG:同室==1），再验私室门禁
	IF L_HAS_COMP && L_DID_SWITCH
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = CFLAG:MASTER:現在位置
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, CFLAG:MASTER:現在位置, 1)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
			SIF L_CUR_MAP != L_HOME_MAP
				CFLAG:L_C:约会中 = L_CUR_MAP
		NEXT
		TRYCALL TARGETSET_CHACK
	ENDIF

	; 4) GMF 感知门禁校验（先发 @MBMAP|EXIT|LOCKED 再打 CANNOT_MOVE_MESSAGE，绝不让 PRINTW 泄露协议串）
	L_CAN_ENTER = 1
	IF L_CUR_MAP == MAIN_MAP && IN_HOME(L_TARGET) == 1
		L_CAN_ENTER = MAP_CAN_MOVE(L_TARGET, MASTER)
	ELSEIF GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1) && GMF_IN_HOME(L_TARGET) == 1
		L_CAN_ENTER = GMF_MAP_METHODF(L_TARGET, 2, "MAP_CAN_MOVE", 1, L_TARGET, MASTER)
	ENDIF
	IF L_CAN_ENTER == 0
		IF L_DID_SWITCH
			L_NAME = %MBMAP_INDOOR_NAME(CFLAG:MASTER:現在位置, 1)%
			SIF L_NAME != ""
				PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
		ENDIF
		PRINTL @MBMAP|EXIT|LOCKED
		TRYCALL CANNOT_MOVE_MESSAGE(L_TARGET)
		TFLAG:移動不能メッセージ = 0
		TRYCALL TARGETSET_CHACK
		RETURN L_DID_SWITCH
	ENDIF

	; 5) 原子更新 MASTER 与伴侣（現在位置 + GMF_現在拠点位置账本 + 同行 + 约会中）
	CFLAG:MASTER:現在位置 = L_TARGET
	IF L_HAS_COMP
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		SIF L_CUR_MAP != L_HOME_MAP
			CFLAG:MASTER:约会中 = L_CUR_MAP
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = L_TARGET
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, L_TARGET, 1)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
			SIF L_CUR_MAP != L_HOME_MAP
				CFLAG:L_C:约会中 = L_CUR_MAP
		NEXT
	ENDIF
	; GMF_604_TO_400 自身已扣时间/TSP；仅在未切模式（或耗时为0）时补扣 2 分钟/2 TSP
	IF !L_DID_SWITCH
		IF FLAG:時間停止
			BASE:MASTER:TSP -= 2
		ELSE
			TIME += 2
		ENDIF
	ELSEIF TIME == L_TIME_BEFORE && !FLAG:時間停止
		TIME += 2
	ENDIF
	SIF GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1)
		TFLAG:地圖切換 = MAP_AREASELECT(L_CUR_MAP, L_TARGET)
	TRYCALL TARGETSET_CHACK
	L_NAME = %MBMAP_INDOOR_NAME(L_TARGET, 1)%
	SIF L_NAME != ""
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(L_TARGET)}|{L_TARGET}|%L_NAME%
	PRINTL @MBMAP|EXIT|OK
	RETURN 1
ENDIF

; B. 点击【小地图：区域散步地点 (15001..16999)】（先验 TSP 再 400→604 真闭合 + 同步 GMF 账本）
IF INRANGE(RESULT, 15001, 16999)
	L_TARGET = RESULT - 15000
	IF (L_TARGET % 100) >= 97 || (!L_INDOOR && L_TARGET == CFLAG:MASTER:現在位置) || L_CUR_MAP == L_HOME_MAP
		PRINTL @MBMAP|EXIT|NOOP
		RETURN 0
	ENDIF
	IF FLAG:時間停止 && L_HAS_COMP
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTFORMW 要和女孩子一起移动的话请解除时间停止
		RETURN 0
	ENDIF

	; 先在变动任何状态前计算步行/TSP 耗时并做校验
	IF L_INDOOR
		L_OUT_FROM = GETMETH(@"MAP_SEARCH_REPLACEMENT_{L_CUR_MAP}", CFLAG:MASTER:現在位置, CFLAG:MASTER:現在位置)
	ELSE
		L_OUT_FROM = CFLAG:MASTER:現在位置
	ENDIF
	L_WALK_MIN = MBMAP_SAFE_WALK_COST(L_OUT_FROM, L_TARGET)
	L_TSP_COST = L_WALK_MIN * 3
	L_TSP_JUMP = 0
	IF !L_HAS_COMP
		IF FLAG:時間停止
			IF BASE:MASTER:TSP < L_TSP_COST
				PRINTL @MBMAP|EXIT|BLOCKED
				PRINTW TSP不足
				RETURN 0
			ENDIF
			L_TSP_JUMP = 1
		ELSEIF GETBIT(FLAG:瞬間移動, AT_HOME(MASTER)) && BASE:MASTER:TSP >= L_TSP_COST
			L_TSP_JUMP = 1
		ENDIF
	ENDIF

	; 若当前处于 GMF 大地图模式，用 GMF 原生 400→604 闭合退回小地图（GMF_GETBIT 保持 1！）
	IF GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1)
		CALL GMF_400_TO_604
	ENDIF
	GMF_MAP_FORCE_MODE = 1

	CALL SANSAKU_UNIQUEPLACE(L_TARGET)
	SIF RESULT >= 10 && (RESULT % 100) < 97
		L_TARGET = RESULT

	; 若特殊传送点直接跨回了真老家，走完整归家收尾
	IF GET_MAPID(L_TARGET) == L_HOME_MAP
		TFLAG:约会道中 = 0
		CALL 从外面回家
		SIF GMF_GETBIT("幻想乡大地图")
			GMF_MAP_MODE = 0
		GMF_MAP_FORCE_MODE = 0
		IF !MBMAP_IS_VALID_INDOOR_ID(CFLAG:MASTER:現在位置, L_HOME_MAP)
			CFLAG:MASTER:現在位置 = MBMAP_FIND_ENTRY_POS(L_HOME_MAP, 1)
		ENDIF
		TRYCALL TARGETSET_CHACK
		L_NAME = %NAME_FROM_PLACE(CFLAG:MASTER:現在位置)%
		SIF !MBMAP_IS_VALID_NAME(L_NAME)
			L_NAME = %MBMAP_INDOOR_NAME(CFLAG:MASTER:現在位置, 1)%
		SIF MBMAP_IS_VALID_NAME(L_NAME)
			PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
		PRINTL @MBMAP|EXIT|HOME
		RETURN 1
	ENDIF

	CFLAG:MASTER:現在位置 = L_TARGET
	CFLAG:MASTER:约会中 = GET_MAPID(L_TARGET)
	IF L_HAS_COMP
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = L_TARGET
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, L_TARGET, 0)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
			CFLAG:L_C:约会中 = GET_MAPID(L_TARGET)
		NEXT
		TIME += L_WALK_MIN
	ELSEIF L_TSP_JUMP
		BASE:MASTER:TSP -= L_TSP_COST
	ELSE
		TIME += L_WALK_MIN
	ENDIF
	TRYCALL TARGETSET_CHACK
	L_NAME = %MBMAP_OUTDOOR_NAME(L_TARGET)%
	SIF L_NAME != ""
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(L_TARGET)}|{L_TARGET}|%L_NAME%
	PRINTL @MBMAP|EXIT|OK
	RETURN 1
ENDIF

; C. 跨区域移动 (20000 + 区域ID)（防 SET_DATE 弹窗 + 同步 GMF 账本）
IF INRANGE(RESULT, 20000, 20000 + MAXHOME - 1)
	L_REG = RESULT - 20000
	IF !GET_EXISTMAP(L_REG) || (!L_IS_DATE_ROAD && L_REG == L_CUR_MAP)
		PRINTL @MBMAP|EXIT|NOOP
		RETURN 0
	ENDIF
	IF L_REG == L_HOME_MAP
		IF FLAG:時間停止 && L_HAS_COMP
			PRINTL @MBMAP|EXIT|BLOCKED
			PRINTFORMW 要和女孩子一起回去的话请解除时间停止
			RETURN 0
		ENDIF
		TFLAG:约会道中 = 0
		CALL 从外面回家
		SIF GMF_GETBIT("幻想乡大地图")
			GMF_MAP_MODE = 0
		GMF_MAP_FORCE_MODE = 0
		IF !MBMAP_IS_VALID_INDOOR_ID(CFLAG:MASTER:現在位置, L_HOME_MAP)
			CFLAG:MASTER:現在位置 = MBMAP_FIND_ENTRY_POS(L_HOME_MAP, 1)
		ENDIF
		TRYCALL TARGETSET_CHACK
		L_NAME = %NAME_FROM_PLACE(CFLAG:MASTER:現在位置)%
		SIF !MBMAP_IS_VALID_NAME(L_NAME)
			L_NAME = %MBMAP_INDOOR_NAME(CFLAG:MASTER:現在位置, 1)%
		SIF MBMAP_IS_VALID_NAME(L_NAME)
			PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
		PRINTL @MBMAP|EXIT|HOME
		RETURN 1
	ENDIF
	IF FLAG:時間停止 && L_HAS_COMP
		PRINTL @MBMAP|EXIT|BLOCKED
		PRINTFORMW 要和女孩子一起外出的话请解除时间停止
		RETURN 0
	ENDIF

	IF L_COMP_CNT == 0
		CFLAG:MASTER:同行 = 0
		L_HAS_COMP = 0
	ENDIF

	L_COST = TIME_REQUIRED(L_CUR_MAP, L_REG)
	L_TSP_JUMP = 0
	L_FALLBACK_SOLO = 0
	L_TIME_BEFORE = TIME
	TFLAG:约会道中 = 0

	; 避免 @SET_DATE 在 GMF_MAP_FORCE_MODE == 0 时弹出 [0]原版地图/[1]GMF地图 的 INPUT 卡住协议
	IF GMF_GETBIT("幻想乡大地图") && GMF_MAP_FORCE_MODE == 0
		GMF_MAP_FORCE_MODE = 1
	ENDIF

	IF !L_HAS_COMP
		IF FLAG:時間停止
			IF BASE:MASTER:TSP < L_COST * 3
				PRINTL @MBMAP|EXIT|BLOCKED
				PRINTW TSP不足!
				RETURN 0
			ENDIF
			L_TSP_JUMP = 1
		ELSEIF GETBIT(FLAG:瞬間移動, AT_HOME(MASTER)) && BASE:MASTER:TSP >= L_COST * 3
			L_TSP_JUMP = 1
		ENDIF
		SIF !L_TSP_JUMP
			CALL Add_UmbrellaUse
		CALL SET_DATE(L_REG, 0, L_COST, L_TSP_JUMP)
	ELSEIF L_COMP_ONE > 0
		CALL SET_DATE(L_REG, L_COMP_ONE, L_COST)
	ELSE
		CALL SET_DATE(L_REG, 0, L_COST, 0)
		L_FALLBACK_SOLO = 1
	ENDIF

	IF TFLAG:约会道中 <= 0 && (CFLAG:MASTER:現在位置 % 100) != 97 && !MBMAP_IS_VALID_ROOM_POS(CFLAG:MASTER:現在位置, L_REG)
		CALL SET_DATE(L_REG, 0, 0, 0)
		L_FALLBACK_SOLO = 1
	ENDIF

	IF TFLAG:约会道中 > 0
		L_ROAD_MIN = (TFLAG:约会道中 > 1000) ? (TFLAG:约会道中 - 1000) # TFLAG:约会道中
		SIF L_ROAD_MIN < 0
			L_ROAD_MIN = L_COST
		SIF TIME == L_TIME_BEFORE && !L_TSP_JUMP
			TIME += L_ROAD_MIN
		TFLAG:约会道中 = 0
	ELSEIF TIME == L_TIME_BEFORE && L_COST > 0 && !L_TSP_JUMP
		TIME += L_COST
	ENDIF

	L_LAND_INDOOR = GMF_GETBIT("幻想乡大地图") && !GMF_IS_ODEKAKE(-1)
	IF !MBMAP_IS_VALID_ROOM_POS(CFLAG:MASTER:現在位置, L_REG)
		CFLAG:MASTER:現在位置 = MBMAP_FIND_ENTRY_POS(L_REG, L_LAND_INDOOR)
	ENDIF
	CFLAG:MASTER:约会中 = L_REG

	IF L_HAS_COMP && L_COMP_CNT > 0
		CFLAG:MASTER:同行 = MAX(CFLAG:MASTER:同行, 60)
		FOR L_I, 0, L_COMP_CNT
			L_C = L_COMP_LIST:L_I
			SIF L_C <= 0 || L_C >= CHARANUM
				CONTINUE
			CFLAG:L_C:現在位置 = CFLAG:MASTER:現在位置
			CALL MBMAP_SYNC_COMP_LEDGER(L_C, CFLAG:MASTER:現在位置, L_LAND_INDOOR)
			CFLAG:L_C:同行 = MAX(CFLAG:L_C:同行, 60)
			SIF !L_FALLBACK_SOLO
				CFLAG:L_C:约会中 = L_REG
		NEXT
	ENDIF
	TRYCALL TARGETSET_CHACK
	L_NAME = %MBMAP_ROOM_NAME(CFLAG:MASTER:現在位置, L_LAND_INDOOR)%
	SIF L_NAME != ""
		PRINTFORML @MBMAP|ARRIVED|{GET_MAPID(CFLAG:MASTER:現在位置)}|{CFLAG:MASTER:現在位置}|%L_NAME%
	PRINTL @MBMAP|EXIT|OK
	RETURN 1
ENDIF

PRINTL @MBMAP|EXIT|NOOP
RETURN 0
"""
}
