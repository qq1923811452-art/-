@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "NestedBlockDepth",
    "CyclomaticComplexMethod",
    "LongMethod",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class KojoVariantMeta(
    val variant: String,
    val label: String,
    val entriesExported: Int,
    val sayLinesExported: Int,
    val byCategory: Map<String, Int>,
)

internal data class KojoCharacterIndex(
    val charaId: Int,
    val charaName: String,
    val callName: String,
    val dirPath: String,
    val variants: List<KojoVariantMeta>,
)

internal data class KojoTextLine(
    val isSpeech: Boolean,
    val text: String,
)

internal data class KojoBranchSection(
    val conditionLabel: String?,
    val lines: List<KojoTextLine>,
)

internal data class KojoStoryEntry(
    val hook: String,
    val displayTitle: String,
    val category: String,
    val sayCount: Int,
    val sections: List<KojoBranchSection>,
)

/**
 * 读取 `<gameDir>/data/kojo/` 中已清洗的结构化口上 JSON，
 * 供会话栏抽屉内的「📖 口上剧情」直接浏览与全文阅读（带内存缓存，零阻塞主线程）。
 */
internal object EraKojoLibraryReader {
    private val charaDirCache = LruCache<String, KojoCharacterIndex>(64)
    private val categoryCache = LruCache<String, List<KojoStoryEntry>>(24)

    val categories: List<Pair<String, String>> =
        listOf(
            "daily" to "日常",
            "events" to "事件",
            "intimacy" to "亲密",
            "counter" to "反击",
            "other" to "其他",
        )

    fun hasKojoLibrary(gameDir: String?): Boolean {
        if (gameDir.isNullOrBlank()) return false
        return File(gameDir, "data/kojo").isDirectory
    }

    suspend fun loadCharacterIndex(
        gameDir: String?,
        charaNo: Int?,
        characterName: String?,
    ): KojoCharacterIndex? =
        withContext(Dispatchers.IO) {
            if (gameDir.isNullOrBlank()) return@withContext null
            val kojoRoot = File(gameDir, "data/kojo")
            if (!kojoRoot.isDirectory) return@withContext null

            val resolvedNo =
                charaNo?.takeIf { it > 0 }
                    ?: characterName?.let { EraCharaTable.idFor(gameDir, it) }
            val cacheKey = "$gameDir#${resolvedNo ?: -1}#${characterName.orEmpty()}"
            charaDirCache.get(cacheKey)?.let { return@withContext it }

            val targetDir = findCharacterDir(kojoRoot, resolvedNo, characterName) ?: return@withContext null
            val indexFile = File(targetDir, "index.json")
            if (!indexFile.isFile) return@withContext null

            val parsed =
                runCatching { parseCharacterIndex(targetDir, JSONObject(indexFile.readText(Charsets.UTF_8))) }
                    .getOrNull() ?: return@withContext null
            charaDirCache.put(cacheKey, parsed)
            parsed
        }

    suspend fun loadCategoryEntries(
        charaIndex: KojoCharacterIndex,
        variant: String,
        category: String,
    ): List<KojoStoryEntry> =
        withContext(Dispatchers.IO) {
            val cacheKey = "${charaIndex.dirPath}|$variant|$category"
            categoryCache.get(cacheKey)?.let { return@withContext it }

            val file = File(File(charaIndex.dirPath, variant), "$category.json")
            if (!file.isFile) return@withContext emptyList()

            val entries =
                runCatching {
                    val root = JSONObject(file.readText(Charsets.UTF_8))
                    val arr = root.optJSONArray("entries") ?: return@runCatching emptyList()
                    val out = ArrayList<KojoStoryEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        parseStoryEntry(arr.optJSONObject(i), charaIndex, category)?.let { out += it }
                    }
                    out
                }.getOrDefault(emptyList())

            categoryCache.put(cacheKey, entries)
            entries
        }

    private fun parseStoryEntry(
        obj: JSONObject?,
        charaIndex: KojoCharacterIndex,
        category: String,
    ): KojoStoryEntry? {
        if (obj == null) return null
        val hook = obj.optString("hook").trim()
        val nodes = obj.optJSONArray("nodes")
        if (hook.isEmpty() || nodes == null) return null
        val sections = ArrayList<KojoBranchSection>(8)
        collectSections(
            nodes = nodes,
            conditionPath = emptyList(),
            charaName = charaIndex.callName.ifBlank { charaIndex.charaName },
            out = sections,
        )
        if (sections.isEmpty()) return null
        return KojoStoryEntry(
            hook = hook,
            displayTitle = friendlyHookTitle(hook),
            category = category,
            sayCount = obj.optInt("sayCount", sections.sumOf { it.lines.size }),
            sections = sections,
        )
    }

    private fun findCharacterDir(
        kojoRoot: File,
        charaNo: Int?,
        characterName: String?,
    ): File? {
        val dirs = kojoRoot.listFiles()?.filter { it.isDirectory } ?: return null
        if (charaNo != null && charaNo > 0) {
            val prefix3 = "%03d_".format(charaNo)
            dirs.firstOrNull { it.name.startsWith(prefix3) }?.let { return it }
            val prefixPlain = "${charaNo}_"
            dirs.firstOrNull { it.name.startsWith(prefixPlain) }?.let { return it }
        }
        val cleanName = characterName?.trim().orEmpty()
        if (cleanName.isNotEmpty()) {
            for (dir in dirs) {
                val idx = File(dir, "index.json")
                if (!idx.isFile) continue
                val head = runCatching { idx.readText(Charsets.UTF_8).take(420) }.getOrNull().orEmpty()
                if (head.contains("\"$cleanName\"")) return dir
            }
        }
        return null
    }

    private fun parseCharacterIndex(
        dir: File,
        json: JSONObject,
    ): KojoCharacterIndex {
        val variantsArr = json.optJSONArray("variants") ?: JSONArray()
        val variants = ArrayList<KojoVariantMeta>(variantsArr.length())
        for (i in 0 until variantsArr.length()) {
            val v = variantsArr.optJSONObject(i)
            val id = v?.optString("variant")?.trim().orEmpty()
            if (v != null && id.isNotEmpty()) {
                val byCatObj = v.optJSONObject("byCategory")
                val byCat = LinkedHashMap<String, Int>()
                if (byCatObj != null) {
                    val keys = byCatObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        byCat[k] = byCatObj.optInt(k, 0)
                    }
                }
                variants +=
                    KojoVariantMeta(
                        variant = id,
                        label = v.optString("label").ifBlank { id },
                        entriesExported = v.optInt("entriesExported", 0),
                        sayLinesExported = v.optInt("sayLinesExported", 0),
                        byCategory = byCat,
                    )
            }
        }
        return KojoCharacterIndex(
            charaId = json.optInt("charaId", 0),
            charaName = json.optString("charaName"),
            callName = json.optString("callName"),
            dirPath = dir.absolutePath,
            variants = variants,
        )
    }

    private fun collectSections(
        nodes: JSONArray,
        conditionPath: List<String>,
        charaName: String,
        out: MutableList<KojoBranchSection>,
    ) {
        if (out.size >= MAX_SECTIONS_PER_ENTRY) return
        val directLines = ArrayList<KojoTextLine>()

        fun flushDirect() {
            if (directLines.isNotEmpty() && out.size < MAX_SECTIONS_PER_ENTRY) {
                val cond = conditionPath.filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
                out += KojoBranchSection(conditionLabel = cond, lines = directLines.toList())
                directLines.clear()
            }
        }

        for (i in 0 until nodes.length()) {
            if (out.size >= MAX_SECTIONS_PER_ENTRY) break
            val node = nodes.optJSONObject(i)
            if (node != null) {
                when (node.optString("t")) {
                    "say" -> {
                        val raw = node.optString("text")
                        val text = formatKojoText(raw, charaName)
                        if (text.isNotEmpty()) {
                            val isSpeech =
                                node.optString("k") == "speech" ||
                                    text.startsWith("「") || text.startsWith("『")
                            directLines += KojoTextLine(isSpeech = isSpeech, text = text)
                        }
                    }
                    "if" -> {
                        flushDirect()
                        val branches = node.optJSONArray("branches")
                        if (branches != null) {
                            for (b in 0 until branches.length()) {
                                val br = branches.optJSONObject(b)
                                val body = br?.optJSONArray("body")
                                if (br != null && body != null) {
                                    val label = friendlyConditionTag(br.optJSONArray("tags"), br.optString("raw"))
                                    val nextPath = if (label != null) conditionPath + label else conditionPath
                                    collectSections(body, nextPath, charaName, out)
                                }
                            }
                        }
                    }
                    "rand" -> {
                        flushDirect()
                        val cases = node.optJSONArray("cases")
                        if (cases != null) {
                            for (c in 0 until cases.length()) {
                                val caseNodes = cases.optJSONArray(c)
                                if (caseNodes != null) {
                                    val tag = if (cases.length() > 1) "随机分支 ${c + 1}" else null
                                    val nextPath = if (tag != null) conditionPath + tag else conditionPath
                                    collectSections(caseNodes, nextPath, charaName, out)
                                }
                            }
                        }
                    }
                }
            }
        }
        flushDirect()
    }

    private fun friendlyConditionTag(
        tags: JSONArray?,
        raw: String,
    ): String? {
        if (tags != null) {
            val mapped = ArrayList<String>()
            for (i in 0 until tags.length()) {
                val tag = tags.optString(i)
                when (tag) {
                    "lover" -> mapped += "恋人"
                    "love" -> mapped += "恋慕"
                    "yearning" -> mapped += "思慕"
                    "sex_friend" -> mapped += "炮友"
                    "timestop" -> mapped += "时停"
                    "first" -> mapped += "初次"
                    "sleep" -> mapped += "睡眠中"
                    "drunk" -> mapped += "醉酒"
                    "date" -> mapped += "约会中"
                    "else" -> mapped += "其他"
                }
            }
            if (mapped.isNotEmpty()) return mapped.distinct().joinToString("/")
        }
        val clean = raw.trim()
        return when {
            clean.isEmpty() || clean == "ELSE" -> null
            clean.contains("妊娠") -> "孕期"
            clean.contains("恋人") -> "恋人"
            clean.contains("恋慕") -> "恋慕"
            clean.contains("思慕") -> "思慕"
            clean.contains("時停") || clean.contains("时间停止") || clean.contains("FLAG:70") -> "时停"
            else -> clean.take(24)
        }
    }

    private fun formatKojoText(
        raw: String,
        charaName: String,
    ): String =
        raw.replace("{master}", "你")
            .replace("{master_nick}", "你")
            .replace("{chara}", charaName)
            .replace("{callname}", charaName)
            .replace(Regex("""\{[a-z_0-9:]+\}""", RegexOption.IGNORE_CASE), "")
            .trim()

    private fun friendlyHookTitle(hook: String): String =
        when (hook.uppercase()) {
            "ENCOUNTER" -> "初遇 · 邂逅"
            "COM_300" -> "日常 · 会话"
            "COM_301" -> "日常 · 泡茶"
            "COM_302" -> "日常 · 身体接触"
            "COM_303" -> "日常 · 道歉"
            "COM_304" -> "日常 · 帮忙工作"
            "COM_305" -> "日常 · 膝枕"
            "COM_307" -> "日常 · 捏脸颊"
            "COM_309" -> "日常 · 摸头"
            "COM_310" -> "日常 · 摸屁股"
            "COM_311" -> "日常 · 拥抱"
            "COM_312" -> "日常 · 接吻"
            "COM_313" -> "日常 · 胸爱抚"
            "COM_330" -> "日常 · 掀裙子"
            "COM_332" -> "日常 · 劝酒"
            "COM_350" -> "日常 · 推倒"
            "COM_351" -> "日常 · 邀请同行"
            "COM_352" -> "日常 · 告白"
            "COM_354" -> "日常 · 陪睡"
            "COM_603" -> "外出 · 牵手"
            "COM_610" -> "外出 · 约会用餐"
            "COM_615" -> "外出 · 吃便当"
            "COM_617" -> "外出 · 甜品店"
            "COM_DANMAKU" -> "弹幕胜负"
            "EVENT_1" -> "事件 · 晨起/相遇"
            "EVENT_2" -> "事件 · 早安/共眠"
            "EVENT_3" -> "事件 · 道别/返家"
            "SPEVENT_1" -> "特殊事件 · 约会归途"
            "COUNTER_1" -> "反击 · 靠近距离"
            "COUNTER_11" -> "反击 · 娇羞凝视"
            "COM_0" -> "亲密 · 爱抚"
            "COM_1" -> "亲密 · 舔阴"
            "COM_3" -> "亲密 · 指插"
            "COM_6" -> "亲密 · 揉胸"
            "COM_7" -> "亲密 · 玩弄乳头"
            "COM_20" -> "亲密 · 浓厚接吻"
            "COM_60" -> "亲密 · 正常位"
            "COM_61" -> "亲密 · 后背位"
            "COM_65" -> "亲密 · 骑乘位"
            "COM_80" -> "亲密 · 手淫"
            "COM_81" -> "亲密 · 口交"
            "PALAMCNG_B" -> "亲密 · 绝顶反应"
            "PALAMCNG_A_1" -> "亲密 · 多重绝顶"
            else -> hook
        }

    private const val MAX_SECTIONS_PER_ENTRY = 48
}
