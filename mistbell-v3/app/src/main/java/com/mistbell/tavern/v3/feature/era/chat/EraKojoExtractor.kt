@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.chat

import android.util.LruCache
import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.ui.EraFavorTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class EraKojoSnippet(
    val comId: Int?,
    val tier: EraFavorTier,
    val isEvent: Boolean,
    val hasSpeechQuote: Boolean,
    val text: String,
)

internal data class EraKojoBundle(
    val personaLines: List<String> = emptyList(),
    val voiceSamples: List<String> = emptyList(),
    val contextualSnippets: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = personaLines.isEmpty() && voiceSamples.isEmpty() && contextualSnippets.isEmpty()
}

private data class EraKojoCharacterIndex(
    val charaNo: Int,
    val personaLines: List<String>,
    val snippets: List<EraKojoSnippet>,
)

/**
 * EraTW 角色人设 ERB + CSV 设定 + 个人口上三合一提取器：
 * 1. `personaLines`（稳定人设）：提取自 `@CHARA_INFO_KOJO_K<id>` / `*EXIST.ERB` / `*設定.ERB` /
 *    全局 `キャラデータ.ERB` 人设函数 + `CSV/Chara/Chara<id>.csv` 的称号、种族、能力、职场与性格素质；
 * 2. `voiceSamples`（稳定口癖范例）：日常会话与事件中最具代表性的角色对白；
 * 3. `contextualSnippets`（动态情境口上）：按玩家刚点击的指令 ID 或当前聊天关键词 + 好感档位精准召回。
 */
internal object EraKojoExtractor {
    private val indexCache = LruCache<String, EraKojoCharacterIndex>(MAX_CACHED_CHARACTERS)

    /** 注意：`[-_\s]` 中 `-` 必须在首位，遵守 Android ICU 正则规范 */
    private val CHARA_CSV_REGEX = Regex("""(?i)^chara[-_\s]*0*(\d+)(?:[\s_-]+.*)?$""")

    private val FUNC_PERSONA_REGEX =
        Regex(
            """^\s*@(?:M_KOJO_.*?)?""" +
                """(?:CHARA_INFO_KOJO|CHARA_INFO|CHARA_MANUAL|CHARA_EXPLAIN|CHARA_PROFILE|KOJO_.*_INFO)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val FUNC_COM_REGEX =
        Regex("""^\s*@M_KOJO_.*?MESSAGE_COM_K0*(\d+)_(\d+)\b""", RegexOption.IGNORE_CASE)
    private val FUNC_EVENT_REGEX =
        Regex("""^\s*@M_KOJO_.*?(?:EVENT|COUNTER|FIRST)_K0*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val FUNC_ANY_REGEX = Regex("""^\s*@[^@]""")
    private val CASE_CHARA_ID_REGEX = Regex("""^\s*CASE\s+0*(\d+)\s*$""", RegexOption.IGNORE_CASE)

    private val PRINT_LINE_REGEX =
        Regex(
            """^\s*(?:PRINTFORM[WLDK]?|PRINT[WLDK]?|DATAFORM|DATA)\s+(.+)$""",
            RegexOption.IGNORE_CASE,
        )
    private val HPH_PRINT_COMPACT_REGEX =
        Regex("""^\s*CALL\s+HPH_PRINT\s*,?\s*\(?\s*@"([^"]+)"""", RegexOption.IGNORE_CASE)
    private val MASTER_MACRO_REGEX =
        Regex("""%(?:CALLNAME:MASTER|MASTERNAME:\d+|CALLNAME:0|NAME:MASTER)%""", RegexOption.IGNORE_CASE)
    private val TARGET_MACRO_REGEX =
        Regex("""%(?:CALLNAME:TARGET|CALLNAME:ARG|CALLNAME:\d+|NAME:TARGET)%""", RegexOption.IGNORE_CASE)
    private val RESIDUAL_MACRO_REGEX = Regex("""%[^%\r\n]{1,28}%""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t\u3000]{2,}""")
    private val MENU_OPTION_LINE_REGEX = Regex("""^\s*[\[［]\s*-?\d+\s*[\]］]""")
    private val CHANGELOG_LINE_REGEX = Regex("""(?i)^(?:v?\d+\.\d+|20\d\d[/.\-]\d|更新|修复|修正|作者|汉化)""")

    suspend fun loadForTurn(
        gameDir: String?,
        charaNo: Int?,
        characterName: String,
        favorTier: EraFavorTier,
        lastCommandId: Int?,
        playerText: String,
        personaMaxChars: Int = 600,
        voiceMaxChars: Int,
        dynamicMaxChars: Int,
    ): EraKojoBundle =
        withContext(Dispatchers.IO) {
            if (gameDir.isNullOrBlank() || charaNo == null || charaNo !in 1..2000) {
                return@withContext EraKojoBundle()
            }
            val cacheKey = "$gameDir#$charaNo"
            val index =
                indexCache.get(cacheKey)
                    ?: buildCharacterIndex(gameDir, charaNo, characterName).also {
                        indexCache.put(cacheKey, it)
                    }
            val fittedPersona = fitBudget(index.personaLines, personaMaxChars, MAX_PERSONA_BLOCKS)
            val voice = selectVoiceSamples(index.snippets, favorTier, voiceMaxChars)
            val usedSet = voice.toSet()
            val dynamic =
                selectContextualSnippets(
                    snippets = index.snippets,
                    favorTier = favorTier,
                    lastCommandId = lastCommandId,
                    playerText = playerText,
                    exclude = usedSet,
                    maxChars = dynamicMaxChars,
                )
            EraKojoBundle(
                personaLines = fittedPersona,
                voiceSamples = voice,
                contextualSnippets = dynamic,
            )
        }

    fun clearCache() {
        indexCache.evictAll()
    }

    private fun buildCharacterIndex(
        gameDir: String,
        charaNo: Int,
        characterName: String,
    ): EraKojoCharacterIndex {
        val root = File(gameDir)
        val personaList = ArrayList<String>(12)
        val seenPersona = HashSet<String>(16)

        // 1. 先从 CSV/Chara/Chara<id>.csv 提取官方称号、种族、能力、工作与核心性格素质
        extractCsvPersona(root, charaNo, personaList, seenPersona)

        val erbDir =
            listOf(File(root, "ERB"), File(root, "erb")).firstOrNull(File::isDirectory)
                ?: return EraKojoCharacterIndex(charaNo, personaList, emptyList())

        // 2. 扫描全局人设 ERB（如 キャラデータ.ERB / CHARA_INFO.ERB / CHARA_MANUAL.ERB）
        extractGlobalErbPersona(erbDir, charaNo, characterName, personaList, seenPersona)

        // 3. 扫描该角色专属口上与人设 ERB（含 EXIST.ERB / 設定.ERB 内的 @CHARA_INFO_KOJO_K<id>）
        val kojoFiles = findKojoFilesForCharacter(erbDir, charaNo)
        val snippets = ArrayList<EraKojoSnippet>(MAX_SNIPPETS_PER_CHARA)
        val seenSnippets = HashSet<String>(MAX_SNIPPETS_PER_CHARA)
        var readBytes = 0L

        for (file in kojoFiles) {
            val len = file.length()
            if (len <= 0L || readBytes + len > MAX_TOTAL_BYTES_PER_CHARA) continue
            readBytes += len
            val text =
                runCatching { EraCustomCharaStore.decodeTextSmart(file.readBytes()) }.getOrNull()
                    ?: continue
            parseKojoAndPersonaFile(
                text = text,
                charaNo = charaNo,
                characterName = characterName,
                personaOut = personaList,
                seenPersona = seenPersona,
                snippetsOut = snippets,
                seenSnippets = seenSnippets,
            )
        }
        return EraKojoCharacterIndex(
            charaNo = charaNo,
            personaLines = personaList,
            snippets = snippets,
        )
    }

    private fun extractCsvPersona(
        root: File,
        charaNo: Int,
        out: MutableList<String>,
        seen: MutableSet<String>,
    ) {
        val csvDir = listOf(File(root, "CSV"), File(root, "csv")).firstOrNull(File::isDirectory) ?: return
        val csvFile =
            csvDir.walkTopDown()
                .filter { it.isFile && it.extension.equals("csv", true) }
                .firstOrNull { file ->
                    val m = CHARA_CSV_REGEX.matchEntire(file.nameWithoutExtension)
                    m?.groupValues?.getOrNull(1)?.toIntOrNull() == charaNo
                } ?: return

        val text = runCatching { EraCustomCharaStore.decodeTextSmart(csvFile.readBytes()) }.getOrNull() ?: return
        val cstrParts = ArrayList<String>(6)
        val traits = ArrayList<String>(14)

        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.removePrefix("\uFEFF").trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";")) continue
            val commentNote =
                trimmed.substringAfter(';', "").trim()
                    .takeIf { it.length in 2..12 && !it.all(Char::isDigit) }
            val clean = trimmed.substringBefore(';').trim()
            val cols = clean.split(',').map { it.trim() }
            if (cols.size < 2) continue
            when (cols[0]) {
                "CSTR" -> {
                    val key = cols.getOrNull(1).orEmpty()
                    val value = cols.getOrNull(2).orEmpty().trim()
                    if (value.length >= 2 && !value.all(Char::isDigit)) {
                        when {
                            key in setOf("10", "称号", "種族", "能力", "解説", "紹介") -> cstrParts += value
                            key in setOf("仕事情報", "工作情報") -> cstrParts += "日常工作：$value"
                            key == "職場" -> cstrParts += "活动场所：$value"
                            key.toIntOrNull() in 11..19 && value.length >= 6 -> cstrParts += value
                        }
                    }
                }
                "素質", "素质" -> {
                    val traitName = cols.getOrNull(1).orEmpty()
                    if (traitName.isNotEmpty() && traitName !in IGNORED_CSV_TRAITS) {
                        val label =
                            if (commentNote != null && !commentNote.contains("Lv", ignoreCase = true)) {
                                "$traitName($commentNote)"
                            } else {
                                traitName
                            }
                        if (traits.size < 14 && label !in traits) {
                            traits += label
                        }
                    }
                }
            }
        }

        if (cstrParts.isNotEmpty()) {
            val line = "官方档案：" + cstrParts.distinct().joinToString("；")
            if (seen.add(line)) out += line
        }
        if (traits.isNotEmpty()) {
            val line = "性格与体质素质：" + traits.joinToString("、")
            if (seen.add(line)) out += line
        }
    }

    private fun extractGlobalErbPersona(
        erbDir: File,
        charaNo: Int,
        characterName: String,
        out: MutableList<String>,
        seen: MutableSet<String>,
    ) {
        val globalFiles =
            erbDir.walkTopDown()
                .onEnter { dir ->
                    val n = dir.name.lowercase()
                    !n.contains("口上") && !n.contains("kojo")
                }
                .filter { file ->
                    if (!file.isFile || !file.extension.equals("erb", true)) return@filter false
                    val n = file.nameWithoutExtension.lowercase()
                    GLOBAL_PERSONA_FILE_HINTS.any { n.contains(it) }
                }
                .take(6)
                .toList()

        val funcForCharaRegex =
            Regex(
                """^\s*@(?:CHARA_INFO|CHARA_MANUAL|CHARA_EXPLAIN|EXIST_キャラデータ|キャラデータ).*?_0*$charaNo\b""",
                RegexOption.IGNORE_CASE,
            )

        for (file in globalFiles) {
            if (out.size >= MAX_PERSONA_BLOCKS) break
            if (file.length() > 800_000L) continue
            val text = runCatching { EraCustomCharaStore.decodeTextSmart(file.readBytes()) }.getOrNull() ?: continue
            var matchingBlock = false
            val blockLines = ArrayList<String>(6)

            fun flushBlock() {
                if (blockLines.isNotEmpty()) {
                    val joined = blockLines.joinToString("；").trim()
                    blockLines.clear()
                    if (joined.length in 10..320 && seen.add(joined.take(48))) {
                        out += joined
                    }
                }
            }

            for (rawLine in text.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith(";")) continue
                if (FUNC_ANY_REGEX.containsMatchIn(trimmed)) {
                    flushBlock()
                    matchingBlock = funcForCharaRegex.containsMatchIn(trimmed)
                    continue
                }
                val caseMatch = CASE_CHARA_ID_REGEX.matchEntire(trimmed.substringBefore(';').trim())
                if (caseMatch != null) {
                    flushBlock()
                    matchingBlock = caseMatch.groupValues[1].toIntOrNull() == charaNo
                    continue
                }
                if (trimmed.startsWith("CASE ", ignoreCase = true) ||
                    trimmed.startsWith("CASEELSE", ignoreCase = true) ||
                    trimmed.startsWith("ENDSELECT", ignoreCase = true)
                ) {
                    flushBlock()
                    matchingBlock = false
                    continue
                }
                if (!matchingBlock) continue
                extractPrintableText(trimmed, characterName)?.let { line ->
                    if (!isNoisePersonaLine(line)) {
                        blockLines += line
                        if (blockLines.size >= 6) flushBlock()
                    }
                }
            }
            flushBlock()
        }
    }

    private fun findKojoFilesForCharacter(
        erbDir: File,
        charaNo: Int,
    ): List<File> {
        val kojoRoots =
            erbDir.listFiles()
                ?.filter { dir ->
                    dir.isDirectory &&
                        (dir.name.contains("口上") || dir.name.contains("kojo", ignoreCase = true))
                }
                .orEmpty()
                .ifEmpty { listOf(erbDir) }

        val dirPrefixRegex = Regex("""^0*$charaNo(?:\D|$)""")
        val fileTokenRegex = Regex("""(?i)(?:^|[_\-\s])K0*$charaNo(?=[_\-\s.]|$)""")
        val candidates = ArrayList<File>(16)

        for (root in kojoRoots) {
            root.walkTopDown()
                .onEnter { dir ->
                    if (dir == root) return@onEnter true
                    val n = dir.name.lowercase()
                    !n.contains("readme") && !n.contains("backup") && !n.contains("old")
                }
                .filter { file ->
                    file.isFile &&
                        file.extension.equals("erb", true) &&
                        !isExcludedKojoFile(file.name)
                }
                .forEach { file ->
                    val nameHit = fileTokenRegex.containsMatchIn(file.nameWithoutExtension)
                    val parentHit =
                        file.parentFile?.name?.let { dirPrefixRegex.containsMatchIn(it) } == true ||
                            file.parentFile?.parentFile?.name?.let { dirPrefixRegex.containsMatchIn(it) } == true
                    if (nameHit || parentHit) {
                        candidates += file
                    }
                }
        }

        return candidates
            .distinctBy { it.absolutePath }
            .sortedBy { filePriorityScore(it.name) }
            .take(MAX_KOJO_FILES_PER_CHARA)
    }

    private fun isExcludedKojoFile(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return EXCLUDED_FILE_KEYWORDS.any { lower.contains(it) }
    }

    private fun filePriorityScore(fileName: String): Int {
        val n = fileName.lowercase()
        return when {
            // 含 @CHARA_INFO_KOJO 人设介绍的 EXIST / 設定 / INFO 文件最高优先级读取！
            n.contains("exist") || n.contains("info") || n.contains("設定") ||
                n.contains("设定") || n.contains("profile") || n.contains("紹介") -> -1
            n.contains("日常") || n.contains("会話") || n.contains("会话") || n.contains("親密") -> 0
            n.contains("イベント") || n.contains("event") || n.contains("事件") -> 1
            n.contains("セクハラ") || n.contains("愛撫") || n.contains("爱抚") -> 2
            n.contains("カウンター") || n.contains("counter") -> 3
            n.contains("性交") || n.contains("奉仕") -> 4
            else -> 5
        }
    }

    private fun parseKojoAndPersonaFile(
        text: String,
        charaNo: Int,
        characterName: String,
        personaOut: MutableList<String>,
        seenPersona: MutableSet<String>,
        snippetsOut: MutableList<EraKojoSnippet>,
        seenSnippets: MutableSet<String>,
    ) {
        var inPersonaFunc = false
        var currentComId: Int? = null
        var currentIsEvent = false
        var currentTier = EraFavorTier.LOW
        val para = ArrayList<String>(8)

        fun flushParagraph() {
            if (para.isEmpty()) return
            if (inPersonaFunc) {
                val joined = para.joinToString(" ").trim()
                para.clear()
                if (joined.length in 10..340 &&
                    personaOut.size < MAX_PERSONA_BLOCKS &&
                    seenPersona.add(joined.take(48))
                ) {
                    personaOut += joined
                }
                return
            }
            if (snippetsOut.size >= MAX_SNIPPETS_PER_CHARA) {
                para.clear()
                return
            }
            val joined = para.joinToString("\n").trim()
            para.clear()
            if (joined.length !in MIN_SNIPPET_CHARS..MAX_SNIPPET_CHARS) return
            val hasQuote =
                (joined.contains("「") && joined.contains("」")) ||
                    (joined.contains("『") && joined.contains("』")) ||
                    (joined.contains("“") && joined.contains("”"))
            val normKey = joined.take(48)
            if (!seenSnippets.add(normKey)) return
            snippetsOut +=
                EraKojoSnippet(
                    comId = currentComId,
                    tier = currentTier,
                    isEvent = currentIsEvent,
                    hasSpeechQuote = hasQuote,
                    text = joined,
                )
        }

        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";")) {
                if (para.isNotEmpty()) flushParagraph()
                continue
            }

            if (FUNC_ANY_REGEX.containsMatchIn(trimmed)) {
                flushParagraph()
                if (FUNC_PERSONA_REGEX.containsMatchIn(trimmed)) {
                    inPersonaFunc = true
                    currentComId = null
                    currentIsEvent = false
                    continue
                }
                inPersonaFunc = false
                val comMatch = FUNC_COM_REGEX.find(trimmed)
                if (comMatch != null && comMatch.groupValues[1].toIntOrNull() == charaNo) {
                    currentComId = comMatch.groupValues[2].toIntOrNull()
                    currentIsEvent = false
                } else {
                    val eventMatch = FUNC_EVENT_REGEX.find(trimmed)
                    currentComId = null
                    currentIsEvent = eventMatch != null && eventMatch.groupValues[1].toIntOrNull() == charaNo
                }
                currentTier = EraFavorTier.LOW
                continue
            }

            val codeUpper = trimmed.substringBefore(';').uppercase()
            if (codeUpper.startsWith("IF ") || codeUpper.startsWith("ELSEIF ")) {
                flushParagraph()
                currentTier =
                    when {
                        trimmed.contains("恋人") || trimmed.contains("恋慕") -> EraFavorTier.HIGH
                        trimmed.contains("思慕") || trimmed.contains("愛欲") -> EraFavorTier.MEDIUM
                        else -> currentTier
                    }
                continue
            }
            if (CONTROL_TERMINATOR_PREFIXES.any { codeUpper.startsWith(it) }) {
                flushParagraph()
                if (codeUpper.startsWith("ELSE")) currentTier = EraFavorTier.LOW
                continue
            }

            val extracted = extractPrintableText(trimmed, characterName)
            if (extracted != null) {
                if (inPersonaFunc && isNoisePersonaLine(extracted)) continue
                para += extracted
                val limit = if (inPersonaFunc) MAX_LINES_PER_PERSONA else MAX_LINES_PER_SNIPPET
                if (para.size >= limit) flushParagraph()
            } else if (para.isNotEmpty()) {
                flushParagraph()
            }
        }
        flushParagraph()
    }

    private fun isNoisePersonaLine(line: String): Boolean {
        if (MENU_OPTION_LINE_REGEX.containsMatchIn(line)) return true
        if (CHANGELOG_LINE_REGEX.containsMatchIn(line)) return true
        return line.contains("口上選択") ||
            line.contains("口上选择") ||
            line.contains("表示設定") ||
            line.contains("显示设定")
    }

    private fun extractPrintableText(
        trimmedLine: String,
        characterName: String,
    ): String? {
        val rawBody =
            HPH_PRINT_COMPACT_REGEX.find(trimmedLine)?.groupValues?.getOrNull(1)
                ?: PRINT_LINE_REGEX.find(trimmedLine)?.groupValues?.getOrNull(1)
                ?: return null

        val cleaned =
            rawBody
                .replace("HPH", "♥")
                .replace(MASTER_MACRO_REGEX, "你")
                .replace(TARGET_MACRO_REGEX, characterName)
                .replace(RESIDUAL_MACRO_REGEX, "")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .trim('"')
        if (cleaned.length < 4) return null
        if (cleaned.all { it in "=-─━*·□■—_+＋|｜.… " }) return null
        if (cleaned.contains("DEBUG", ignoreCase = true) || cleaned.contains("FLAG:")) return null
        return cleaned
    }

    private fun selectVoiceSamples(
        snippets: List<EraKojoSnippet>,
        favorTier: EraFavorTier,
        maxChars: Int,
    ): List<String> {
        if (maxChars <= 0) return emptyList()
        val ranked =
            snippets
                .filter { it.hasSpeechQuote && it.text.length in 16..180 }
                .sortedByDescending { s ->
                    var score = 0
                    if (s.comId == 300) score += 40
                    if (s.comId in setOf(301, 302, 309)) score += 25
                    if (s.isEvent) score += 20
                    if (s.tier == favorTier) score += 18
                    if (s.text.length in 35..120) score += 10
                    score
                }
        return fitBudget(ranked.map { it.text }, maxChars, MAX_VOICE_SAMPLES)
    }

    private fun selectContextualSnippets(
        snippets: List<EraKojoSnippet>,
        favorTier: EraFavorTier,
        lastCommandId: Int?,
        playerText: String,
        exclude: Set<String>,
        maxChars: Int,
    ): List<String> {
        if (maxChars <= 0) return emptyList()
        val keywords = extractKeywords(playerText)
        val ranked =
            snippets
                .asSequence()
                .filter { it.text !in exclude }
                .map { s ->
                    var score = 0
                    if (lastCommandId != null && s.comId == lastCommandId) score += 100
                    if (s.tier == favorTier) score += 20
                    if (s.hasSpeechQuote) score += 10
                    for (kw in keywords) {
                        if (s.text.contains(kw)) score += 18
                    }
                    s to score
                }
                .filter { (_, score) ->
                    score >= MIN_CONTEXTUAL_SCORE || (lastCommandId != null && score >= 80)
                }
                .sortedByDescending { it.second }
                .map { it.first.text }
                .toList()
        return fitBudget(ranked, maxChars, MAX_DYNAMIC_SNIPPETS)
    }

    private fun extractKeywords(text: String): List<String> {
        val clean =
            text.trim()
                .filter { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }
        if (clean.length < 2) return emptyList()
        val out = LinkedHashSet<String>(8)
        for (i in 0 until (clean.length - 1).coerceAtMost(14)) {
            val gram = clean.substring(i, i + 2)
            if (gram !in STOP_BIGRAMS) out += gram
        }
        return out.take(6)
    }

    private fun fitBudget(
        candidates: List<String>,
        maxChars: Int,
        maxCount: Int,
    ): List<String> {
        if (candidates.isEmpty() || maxChars <= 0 || maxCount <= 0) return emptyList()
        val out = ArrayList<String>(maxCount)
        var used = 0
        for (item in candidates) {
            if (out.size >= maxCount) break
            if (used + item.length > maxChars && out.isNotEmpty()) break
            out += if (item.length > maxChars) item.take(maxChars) else item
            used += item.length + 4
        }
        return out
    }

    private const val MAX_CACHED_CHARACTERS = 12
    private const val MAX_KOJO_FILES_PER_CHARA = 12
    private const val MAX_TOTAL_BYTES_PER_CHARA = 2_800_000L
    private const val MAX_PERSONA_BLOCKS = 8
    private const val MAX_SNIPPETS_PER_CHARA = 220
    private const val MAX_LINES_PER_PERSONA = 8
    private const val MAX_LINES_PER_SNIPPET = 5
    private const val MIN_SNIPPET_CHARS = 12
    private const val MAX_SNIPPET_CHARS = 240
    private const val MAX_VOICE_SAMPLES = 3
    private const val MAX_DYNAMIC_SNIPPETS = 3
    private const val MIN_CONTEXTUAL_SCORE = 36

    private val CONTROL_TERMINATOR_PREFIXES =
        listOf("ELSE", "ENDIF", "CASE", "RETURN", "ENDDATA", "SELECTCASE")
    private val EXCLUDED_FILE_KEYWORDS =
        listOf("readme", "更新", "関数", "函数", "util", "config", "bak", "old")
    private val GLOBAL_PERSONA_FILE_HINTS =
        listOf("キャラデータ", "chara_data", "chara_info", "chara_manual", "人物", "紹介", "介绍", "図鑑", "图鉴")
    private val IGNORED_CSV_TRAITS =
        setOf("性別", "性别", "処女", "处女", "伐採Lv", "釣りLv", "採集Lv", "調合Lv")
    private val STOP_BIGRAMS =
        setOf("你好", "什么", "怎么", "可以", "这个", "那个", "一下", "我们", "你们", "不是", "没有", "现在")
}
