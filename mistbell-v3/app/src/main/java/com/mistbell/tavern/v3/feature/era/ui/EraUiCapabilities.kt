@file:Suppress(
    "MagicNumber",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 游戏目录级静态能力快照（纯文件/目录检测，不绑定任何作品标识）。 */
internal data class EraGameDirCapabilities(
    val hasHdPortraits: Boolean = false,
    val hasCharaCsv: Boolean = false,
    val hasGearCatalog: Boolean = false,
    val hasCustomBackgrounds: Boolean = false,
)

/**
 * 通用 Era 容器运行时 UI 能力快照：
 * 综合目录静态资源检测、引擎协议帧检测与当前回合按钮/HUD 文本解析，
 * 供 HUD、角色面板与配装编辑器统一执行「能力存在则启用，缺失则优雅降级」。
 */
internal data class EraUiCapabilities(
    val hasHdPortraits: Boolean = false,
    val hasCharaCsv: Boolean = false,
    val hasGearCatalog: Boolean = false,
    val hasCustomBackgrounds: Boolean = false,
    val hasActiveLoadoutProtocol: Boolean = false,
    val hasSeenLoadoutProtocol: Boolean = false,
    val loadoutTriggerButton: TurnButtonItem? = null,
    val hasHudDateOrClock: Boolean = false,
    val hasHudPlace: Boolean = false,
    val hasHudMoney: Boolean = false,
    val hasHudVitals: Boolean = false,
    val hasHudTarget: Boolean = false,
    val hasHudCharacters: Boolean = false,
) {
    /** 当前游戏是否具备配装协议或战备数据能力。 */
    val supportsLoadoutProtocol: Boolean
        get() =
            hasActiveLoadoutProtocol ||
                hasSeenLoadoutProtocol ||
                hasGearCatalog ||
                loadoutTriggerButton != null

    /** 当前回合是否可直接进入/触发配装编辑器。 */
    val canTriggerLoadoutNow: Boolean
        get() = hasActiveLoadoutProtocol || loadoutTriggerButton != null
}

private const val MAX_PROTOCOL_SCAN_LINES = 1000
private const val MAX_GEAR_SCAN_DEPTH = 4
private const val MAX_CSV_SCAN_DEPTH = 4

private val PROTOCOL_LINE_PREFIXES =
    listOf("@MBMAP|", "@DUEL|", "@OCG|", "@MBLOADOUT|", "@MBCOMBAT|", "@MBSTAT|")

private val FONT_LOAD_FAILURE_REGEX =
    Regex(
        """(?:フォント読[み]?込[み]?失敗|font\s*フォルダ[^\r\n]{0,30}(?:确认|確認|check)|字[体體](?:加[载載]|读[取])失[败敗]|leak\s+of\s+title\s+image)""",
        RegexOption.IGNORE_CASE,
    )

private val FONT_LOAD_FAILURE_TAIL_REGEX =
    Regex(
        """\s*(?:フォント読[み]?込[み]?失敗[。.]?\s*font\s*フォルダ[^\r\n]*|""" +
            """font\s*フォルダ[^\r\n]{0,30}(?:确认|確認|check)[^\r\n]*|字[体體](?:加[载載]|读[取])失[败敗][^\r\n]*|leak\s+of\s+title\s+image[^\r\n]*)""",
        RegexOption.IGNORE_CASE,
    )

/** 判断文本是否包含引擎 Headless 环境下 CHKFONT 返回 0 导致的字体加载失败提示（应在界面与菜单中兜底隐藏）。 */
internal fun isFontLoadFailureText(rawText: String): Boolean {
    if (rawText.isBlank()) return false
    return FONT_LOAD_FAILURE_REGEX.containsMatchIn(rawText)
}

/** 剥离混排在按钮或输出行尾部的字体加载失败提示文本。 */
internal fun stripFontLoadFailureText(rawText: String): String {
    if (rawText.isBlank()) return ""
    if (!FONT_LOAD_FAILURE_REGEX.containsMatchIn(rawText)) return rawText
    return FONT_LOAD_FAILURE_TAIL_REGEX.replace(rawText, "").trim()
}

private val GEAR_CSV_FILENAMES =
    setOf("weapons.csv", "outfits.csv", "badges.csv", "familiars.csv")

private val IMAGE_EXTENSIONS =
    setOf("png", "webp", "jpg", "jpeg")

private val PORTRAIT_CANDIDATE_FILES =
    listOf("通常.png", "通常.webp", "default.png", "default.webp")

private val LOADOUT_BUTTON_KEYWORDS =
    listOf("战备", "戰備", "配装", "配裝", "整备", "整備", "装备配置", "裝備配置", "装備編成", "ロードアウト")

private val LOADOUT_BUTTON_EXCLUDES =
    listOf("说明", "帮助", "测试", "补给", "日志", "设置", "设定", "商店", "购买")

private val PROTOCOL_KV_FRAGMENT_REGEX =
    Regex(
        """(?:^|\|)(?:M_OUT|S_OUT|M_WEP|S_WEP|BADGES|FAM|STAR|COMPANIONS|MARRIED|SELF_CONV|CONVERGED|""" +
            """ALL_DMG_PCT|CRIT_DMG_PCT|IND_MUL_PCT|BASE_HP|ABLS|DIV|MAGICS|MIT_LV|STAR_BUFF)=""",
    )

private val PROTOCOL_CONTINUATION_ASCII_REGEX =
    Regex("""^[A-Za-z0-9_.,|:=+\-/\s]+$""")

private val PROTOCOL_BLOCK_ENDS =
    mapOf(
        "@MBLOADOUT|BEGIN" to "@MBLOADOUT|END",
        "@MBCOMBAT|BEGIN" to "@MBCOMBAT|END",
        "@MBSTAT|BEGIN" to "@MBSTAT|END",
        "@MBMAP|BEGIN" to "@MBMAP|END",
    )

/** 判断一行文本是否为引擎内部协议帧或其折行残片（如 z|ALL_DMG_PCT=...）。 */
internal fun isEngineProtocolLine(rawText: String): Boolean {
    val trimmed = rawText.trimStart()
    if (trimmed.isEmpty()) return false
    if (PROTOCOL_LINE_PREFIXES.any { trimmed.startsWith(it) }) return true
    return PROTOCOL_KV_FRAGMENT_REGEX.containsMatchIn(trimmed)
}

/**
 * 过滤掉整段协议帧（含 @MBLOADOUT/@MBSTAT/@MBCOMBAT/@MBMAP 的 BEGIN..END 块，
 * 以及 SNAPSHOT/META 超长自动折行后的所有续行），避免撑爆 HUD/舞台扫描窗口或泄露进日志。
 */
internal fun filterOutProtocolLines(lines: List<TurnDisplayLine>): List<TurnDisplayLine> {
    if (lines.isEmpty()) return emptyList()
    val out = ArrayList<TurnDisplayLine>(lines.size)
    var activeBlockEnd: String? = null
    var blockSkippedCount = 0
    var inSingleLineProtocol = false

    for (line in lines) {
        val trimmed = extractLineRawText(line)
        val hasButtons = line.entries.any { it.button != null }

        if (activeBlockEnd != null) {
            blockSkippedCount++
            val hitEnd = trimmed == activeBlockEnd || trimmed.contains("Act_COM", ignoreCase = true)
            // 防护：异常未闭合块遇到明确状态栏头或超过 260 行时强制退出，避免误吞后续正文
            val hitSafetyBreak =
                blockSkippedCount > 260 ||
                    trimmed.startsWith("现在位置") ||
                    trimmed.startsWith("同室") ||
                    trimmed.startsWith("▸ ")
            if (hitEnd) {
                activeBlockEnd = null
                blockSkippedCount = 0
                continue
            }
            if (!hitSafetyBreak) {
                continue
            }
            activeBlockEnd = null
            blockSkippedCount = 0
        }

        val matchedEnd = PROTOCOL_BLOCK_ENDS.entries.firstOrNull { trimmed.startsWith(it.key) }?.value
        if (matchedEnd != null) {
            activeBlockEnd = matchedEnd
            blockSkippedCount = 0
            inSingleLineProtocol = false
            continue
        }

        if (isEngineProtocolLine(trimmed)) {
            inSingleLineProtocol = true
            continue
        }

        if (inSingleLineProtocol) {
            val looksLikeWrappedContinuation =
                !hasButtons &&
                    trimmed.isNotEmpty() &&
                    PROTOCOL_CONTINUATION_ASCII_REGEX.matches(trimmed) &&
                    trimmed.any { it in "|=,_:" }
            if (looksLikeWrappedContinuation) {
                continue
            }
            inSingleLineProtocol = false
        }

        out += line
    }
    return out
}

/** 提取单行纯文本内容。 */
internal fun extractLineRawText(line: TurnDisplayLine): String =
    line.entries.joinToString("") { entry -> entry.segments.joinToString("") { it.text } }.trim()

/** 获取最近一条 `@MBLOADOUT|BEGIN` 的行 uid；若不存在返回 -1L。 */
internal fun latestLoadoutBeginUid(lines: List<TurnDisplayLine>): Long {
    val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
    val idx = tail.indexOfLast { extractLineRawText(it).startsWith("@MBLOADOUT|BEGIN") }
    return if (idx >= 0) tail[idx].uid else -1L
}

/** 判断最近一条 `@MBLOADOUT|BEGIN` 之后是否已经收到对应的 `@MBLOADOUT|END`。 */
internal fun hasLoadoutEndAfterBegin(lines: List<TurnDisplayLine>): Boolean {
    val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
    val beginIdx = tail.indexOfLast { extractLineRawText(it).startsWith("@MBLOADOUT|BEGIN") }
    if (beginIdx < 0) return false
    for (i in (beginIdx + 1) until tail.size) {
        if (extractLineRawText(tail[i]) == "@MBLOADOUT|END") return true
    }
    return false
}

/** 获取最近一条 `@MBCOMBAT|BEGIN` 的行 uid；若不存在返回 -1L。 */
internal fun latestCombatBeginUid(lines: List<TurnDisplayLine>): Long {
    val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
    val idx = tail.indexOfLast { extractLineRawText(it).startsWith("@MBCOMBAT|BEGIN") }
    return if (idx >= 0) tail[idx].uid else -1L
}

/** 判断最近一条 `@MBCOMBAT|BEGIN` 之后是否已经收到对应的 `@MBCOMBAT|END`。 */
internal fun hasCombatEndAfterBegin(lines: List<TurnDisplayLine>): Boolean {
    val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
    val beginIdx = tail.indexOfLast { extractLineRawText(it).startsWith("@MBCOMBAT|BEGIN") }
    if (beginIdx < 0) return false
    for (i in (beginIdx + 1) until tail.size) {
        if (extractLineRawText(tail[i]) == "@MBCOMBAT|END") return true
    }
    return false
}

/** 检测近期引擎输出是否出现过 `@MBLOADOUT|` 或 `@MBCOMBAT|` 协议帧。 */
internal fun hasSeenLoadoutProtocolInLines(lines: List<TurnDisplayLine>): Boolean {
    val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
    return tail.any { line ->
        val txt = extractLineRawText(line)
        txt.startsWith("@MBLOADOUT|") || txt.startsWith("@MBCOMBAT|")
    }
}

/** 在当前回合按钮列表中按通用语义查找可打开战备配装的指令按钮（不写死指令编号）。 */
internal fun findLoadoutTriggerButton(allButtons: List<TurnButtonItem>): TurnButtonItem? =
    allButtons.firstOrNull { item ->
        val clean =
            item.label.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removeSurrounding("【", "】")
                .trim()
        clean.isNotEmpty() &&
            LOADOUT_BUTTON_KEYWORDS.any { clean.contains(it, ignoreCase = true) } &&
            LOADOUT_BUTTON_EXCLUDES.none { clean.contains(it, ignoreCase = true) }
    }

/** 检测指定角色是否存在可用的立绘文件（优先 `hd_portraits/<id>/通常.png` 与自定义立绘路径）。 */
internal fun hasPortraitFileForChara(
    gameDir: String?,
    charaId: Int?,
    customPortraitPath: String? = null,
): Boolean {
    if (!gameDir.isNullOrBlank() && charaId != null && charaId >= 0) {
        val dir = File(gameDir, "hd_portraits/$charaId")
        if (dir.isDirectory && PORTRAIT_CANDIDATE_FILES.any { File(dir, it).isFile }) {
            return true
        }
    }
    if (!customPortraitPath.isNullOrBlank() && File(customPortraitPath).isFile) {
        return true
    }
    return false
}

/** 目录级静态能力缓存：按 gameDir 维度复用，避免重组时重复磁盘 I/O。 */
internal object EraUiCapabilitiesDetector {
    private val dirCache = ConcurrentHashMap<String, EraGameDirCapabilities>()

    fun inspectGameDir(gameDir: String?): EraGameDirCapabilities {
        if (gameDir.isNullOrBlank()) return EraGameDirCapabilities()
        dirCache[gameDir]?.let { return it }
        val root = File(gameDir)
        if (!root.isDirectory) return EraGameDirCapabilities()
        val detected =
            EraGameDirCapabilities(
                hasHdPortraits = detectHdPortraits(root),
                hasCharaCsv = detectCharaCsv(root),
                hasGearCatalog = detectGearCatalog(root),
                hasCustomBackgrounds = detectBackgrounds(root),
            )
        dirCache[gameDir] = detected
        return detected
    }

    fun clearCache() {
        dirCache.clear()
    }

    private fun detectHdPortraits(root: File): Boolean =
        runCatching {
            val dir = File(root, "hd_portraits")
            if (!dir.isDirectory) return@runCatching false
            dir.listFiles().orEmpty().any { child ->
                child.isDirectory || child.extension.lowercase() in IMAGE_EXTENSIONS
            }
        }.getOrDefault(false)

    private fun detectCharaCsv(root: File): Boolean =
        runCatching {
            val csvDirs = listOf(File(root, "CSV"), File(root, "csv")).filter { it.isDirectory }
            csvDirs.any { dir ->
                dir.walkTopDown()
                    .maxDepth(MAX_CSV_SCAN_DEPTH)
                    .any { f ->
                        f.isFile &&
                            f.extension.equals("csv", ignoreCase = true) &&
                            (
                                f.nameWithoutExtension.startsWith("chara", ignoreCase = true) ||
                                    f.parentFile?.name.equals("Chara", ignoreCase = true)
                            )
                    }
            }
        }.getOrDefault(false)

    private fun detectGearCatalog(root: File): Boolean =
        runCatching {
            val dataDir = File(root, "data")
            if (!dataDir.isDirectory) return@runCatching false
            dataDir.walkTopDown()
                .maxDepth(MAX_GEAR_SCAN_DEPTH)
                .any { f -> f.isFile && f.name.lowercase() in GEAR_CSV_FILENAMES }
        }.getOrDefault(false)

    private fun detectBackgrounds(root: File): Boolean =
        runCatching {
            val bgDir = File(root, "backgrounds")
            bgDir.isDirectory &&
                bgDir.listFiles().orEmpty().any { f -> f.isFile && f.extension.lowercase() in IMAGE_EXTENSIONS }
        }.getOrDefault(false)
}

/** 汇总静态目录能力与当前回合动态协议/按钮/HUD 能力。 */
internal fun resolveEraUiCapabilities(
    dirCaps: EraGameDirCapabilities,
    lines: List<TurnDisplayLine>,
    allButtons: List<TurnButtonItem>,
    hud: EraHud,
): EraUiCapabilities {
    val activeLoadout = CombatProtocolParser.hasActiveLoadoutProtocol(lines)
    val seenLoadout = activeLoadout || hasSeenLoadoutProtocolInLines(lines)
    val triggerBtn = findLoadoutTriggerButton(allButtons)
    val hasVitals =
        hud.selfBody != null ||
            hud.selfQi != null ||
            hud.selfMana != null ||
            hud.selfSpirit != null ||
            hud.selfTsp != null
    return EraUiCapabilities(
        hasHdPortraits = dirCaps.hasHdPortraits,
        hasCharaCsv = dirCaps.hasCharaCsv,
        hasGearCatalog = dirCaps.hasGearCatalog,
        hasCustomBackgrounds = dirCaps.hasCustomBackgrounds,
        hasActiveLoadoutProtocol = activeLoadout,
        hasSeenLoadoutProtocol = seenLoadout,
        loadoutTriggerButton = triggerBtn,
        hasHudDateOrClock = !hud.date.isNullOrBlank() || !hud.clock.isNullOrBlank(),
        hasHudPlace = !hud.place.isNullOrBlank(),
        hasHudMoney = !hud.money.isNullOrBlank(),
        hasHudVitals = hasVitals,
        hasHudTarget = hud.target != null,
        hasHudCharacters = hud.characters.isNotEmpty() || hud.target != null,
    )
}

/** Compose 便捷订阅：异步扫描目录静态能力并与当前回合动态状态实时合并。 */
@Composable
internal fun rememberEraUiCapabilities(
    gameDir: String?,
    lines: List<TurnDisplayLine>,
    revision: Long,
    allButtons: List<TurnButtonItem>,
    hud: EraHud,
): EraUiCapabilities {
    val dirCaps by
        produceState(initialValue = EraGameDirCapabilities(), gameDir) {
            value = withContext(Dispatchers.IO) { EraUiCapabilitiesDetector.inspectGameDir(gameDir) }
        }
    return remember(dirCaps, lines, revision, allButtons, hud) {
        resolveEraUiCapabilities(
            dirCaps = dirCaps,
            lines = lines,
            allButtons = allButtons,
            hud = hud,
        )
    }
}
