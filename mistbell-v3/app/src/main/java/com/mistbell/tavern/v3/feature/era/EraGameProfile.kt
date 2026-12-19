@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "ReturnCount")

package com.mistbell.tavern.v3.feature.era

import com.mistbell.tavern.v3.feature.era.ui.EraGameKind
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

internal enum class EraGameProfile {
    ERATW,
    ERAOCG,
    ERABLUE,
    GENERIC,
    ;

    fun toGameKind(): EraGameKind =
        when (this) {
            ERAOCG -> EraGameKind.OCG
            ERABLUE -> EraGameKind.ERABLUE
            ERATW, GENERIC -> EraGameKind.ERATW
        }

    /** 仅 eraTW 允许注入 MISTBELL_UNIFIED_MAP / 魔法DLC / GMF / 路人店员 等 eraTW 专属补丁。 */
    val allowsEraTwPatches: Boolean
        get() = this == ERATW

    /** 仅 eraOCG 允许注入 97.デュエルUI / 11.チェーン関連 等 OCG 决斗与场景协议补丁。 */
    val allowsEraOcgPatches: Boolean
        get() = this == ERAOCG
}

/**
 * 基于真实脚本、GameBase.csv 与资源特征的游戏指纹识别器：
 * - `ERAOCG` 采用严格多重验证（GameBase/DUEL.ERB/多份 OCG 核心 ERB），杜绝误伤非目标游戏与 `eraTW`；
 * - `ERATW`（含蛇版）保留原有特征识别通道，保证热补丁作用域独立稳定。
 */
internal object EraGameProfileDetector {
    private val dirCache = ConcurrentHashMap<String, EraGameProfile>()
    private val zipCache = ConcurrentHashMap<String, EraGameProfile>()

    fun clearCache() {
        dirCache.clear()
        zipCache.clear()
    }

    @Suppress("CyclomaticComplexMethod")
    fun detectForZip(
        zipFile: File?,
        nameHint: String? = null,
    ): EraGameProfile {
        if (zipFile == null || !zipFile.isFile) {
            return detectFromHint(nameHint)
        }
        val key = "${zipFile.absolutePath}|${zipFile.length()}|${zipFile.lastModified()}"
        zipCache[key]?.let { return it }

        val detected =
            runCatching {
                openZipSmart(zipFile).use { zf ->
                    var coreOcgFileHits = 0
                    var verifiedDuelErb = false
                    var gameBaseIsOcg = false
                    var gameBaseIsTw = false
                    var gameBaseIsBlue = false
                    var sawTw = false
                    var sawBlue = false
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val norm = entry.name.replace('\\', '/').lowercase()
                        when {
                            norm.endsWith("/gamebase.csv") || norm == "gamebase.csv" -> {
                                val csv = readHeadText { zf.getInputStream(entry) }
                                if (isOcgGameBase(csv)) gameBaseIsOcg = true
                                if (isGameBaseMatch(csv, "eratw", "the world", "theworld", "蛇版")) gameBaseIsTw = true
                                if (isGameBaseMatch(csv, "erablue", "碧蓝")) gameBaseIsBlue = true
                            }
                            norm.endsWith("/duel.erb") || norm == "duel.erb" -> {
                                val duelText = readHeadText { zf.getInputStream(entry) }
                                if (isVerifiedOcgDuelErb(duelText)) {
                                    verifiedDuelErb = true
                                }
                            }
                            matchesCoreOcgErbSignature(norm) -> coreOcgFileHits++
                            matchesBlueSignature(norm) -> sawBlue = true
                            matchesTwSignature(norm) -> sawTw = true
                        }
                    }
                    val strictOcg = isStrictOcgEvidence(gameBaseIsOcg, verifiedDuelErb, coreOcgFileHits)
                    when {
                        sawTw || gameBaseIsTw -> if (strictOcg && gameBaseIsOcg) EraGameProfile.ERAOCG else EraGameProfile.ERATW
                        sawBlue || gameBaseIsBlue -> EraGameProfile.ERABLUE
                        strictOcg -> EraGameProfile.ERAOCG
                        else -> detectFromHint(nameHint ?: zipFile.nameWithoutExtension)
                    }
                }
            }.getOrElse { detectFromHint(nameHint ?: zipFile.nameWithoutExtension) }

        zipCache[key] = detected
        return detected
    }

    fun detectForDirectory(
        gameDir: String?,
        nameHint: String? = null,
    ): EraGameProfile {
        if (gameDir.isNullOrBlank()) return detectFromHint(nameHint)
        dirCache[gameDir]?.let { return it }

        val root = File(gameDir)
        if (!root.isDirectory) return detectFromHint(nameHint ?: gameDir)

        val detected = detectDirUncached(root, gameDir, nameHint)
        dirCache[gameDir] = detected
        return detected
    }

    @Suppress("CyclomaticComplexMethod")
    private fun detectDirUncached(
        root: File,
        gameDir: String,
        nameHint: String?,
    ): EraGameProfile {
        return runCatching {
            val csvDir = findChildIgnoreCase(root, "csv")
            val gameBaseFile = csvDir?.let { findChildIgnoreCase(it, "gamebase.csv") }
            val gameBaseText =
                gameBaseFile?.takeIf { it.isFile }?.let { f -> readHeadText { f.inputStream() } }.orEmpty()
            val gameBaseIsOcg = isOcgGameBase(gameBaseText)
            val gameBaseIsTw = isGameBaseMatch(gameBaseText, "eratw", "the world", "theworld", "蛇版")
            val gameBaseIsBlue = isGameBaseMatch(gameBaseText, "erablue", "碧蓝")

            val erbDir = findChildIgnoreCase(root, "erb")
            var coreOcgFileHits = 0
            var verifiedDuelErb = false
            var sawTw = false
            var sawBlue = false

            if (erbDir != null) {
                val erbChildren = erbDir.listFiles().orEmpty()
                if (erbChildren.any { it.isDirectory && it.name.equals("MOVEMENTS", ignoreCase = true) }) {
                    sawTw = true
                }
                erbDir.walkTopDown().maxDepth(4).forEach { f ->
                    if (!f.isFile) return@forEach
                    val norm = f.invariantSeparatorsPath.lowercase()
                    when {
                        f.name.equals("duel.erb", ignoreCase = true) -> {
                            if (isVerifiedOcgDuelErb(readHeadText { f.inputStream() })) {
                                verifiedDuelErb = true
                            }
                        }
                        matchesCoreOcgErbSignature(norm) -> coreOcgFileHits++
                        matchesBlueSignature(norm) -> sawBlue = true
                        matchesTwSignature(norm) -> sawTw = true
                    }
                }
            }

            val strictOcg = isStrictOcgEvidence(gameBaseIsOcg, verifiedDuelErb, coreOcgFileHits)
            when {
                sawTw || gameBaseIsTw -> if (strictOcg && gameBaseIsOcg) EraGameProfile.ERAOCG else EraGameProfile.ERATW
                sawBlue || gameBaseIsBlue -> EraGameProfile.ERABLUE
                strictOcg -> EraGameProfile.ERAOCG
                else -> detectFromHint(nameHint ?: root.name)
            }
        }.getOrElse { detectFromHint(nameHint ?: gameDir) }
    }

    fun detectFromHint(hint: String?): EraGameProfile {
        val h = hint.orEmpty().lowercase()
        return when {
            h.contains("erablue") || h.contains("碧蓝") ->
                EraGameProfile.ERABLUE
            h.contains("eratw") || h.contains("theworld") || h.contains("东方") ||
                h.contains("東方") || h.contains("蛇版") ->
                EraGameProfile.ERATW
            h.contains("eraocg") || h.contains("era_ocg") || h.contains("ocg2") ||
                h.contains("ocgⅡ") || h.contains("eraｏｃｇ") ->
                EraGameProfile.ERAOCG
            else -> EraGameProfile.GENERIC
        }
    }

    internal fun matchesOcgSignature(normLower: String): Boolean = matchesCoreOcgErbSignature(normLower)

    internal fun matchesTwSignature(normLower: String): Boolean =
        normLower.contains("/movements/") ||
            normLower.contains("dlc/魔法dlc/") ||
            normLower.contains("キャラデータ") ||
            normLower.contains("gmf_") ||
            normLower.contains("highreschara")

    internal fun matchesBlueSignature(normLower: String): Boolean {
        return normLower.contains("erablue") || normLower.contains("キヴォトス")
    }
}

private const val MAX_HEADER_PROBE_BYTES = 16_384

private fun matchesCoreOcgErbSignature(normLower: String): Boolean {
    if (!normLower.endsWith(".erb")) return false
    return normLower.contains("10.デュエル関連") ||
        normLower.contains("97.デュエルui関連") ||
        normLower.contains("11.チェーン関連.erb") ||
        normLower.contains("04.display_cards_onboard.erb") ||
        normLower.contains("01.print_state_duel.erb") ||
        normLower.contains("00.カードフィルタ.erb") ||
        normLower.contains("31.情報更新") ||
        normLower.contains("dueldeck_thumb.erb")
}

private fun isStrictOcgEvidence(
    gameBaseIsOcg: Boolean,
    verifiedDuelErb: Boolean,
    coreOcgFileHits: Int,
): Boolean =
    coreOcgFileHits >= 2 ||
        (verifiedDuelErb && coreOcgFileHits >= 1) ||
        (gameBaseIsOcg && (verifiedDuelErb || coreOcgFileHits >= 1))

private fun isGameBaseMatch(
    csvText: String,
    vararg tokens: String,
): Boolean {
    if (csvText.isBlank()) return false
    val lower = csvText.lowercase()
    return tokens.any { lower.contains(it) }
}

private fun isOcgGameBase(csvText: String): Boolean {
    if (csvText.isBlank()) return false
    val lower = csvText.lowercase()
    val hasTitle = lower.contains("eraocg") || lower.contains("eraｏｃｇ")
    val hasCode7153 = lower.contains("7153") && (lower.contains("コード") || lower.contains("code"))
    return hasTitle || hasCode7153
}

private fun isVerifiedOcgDuelErb(duelText: String): Boolean {
    if (duelText.isBlank()) return false
    return duelText.contains("@DUEL_SYSTEM") ||
        duelText.contains("@DUEL_PLAYER_UI") ||
        duelText.contains("@CARD_LOADUP") ||
        duelText.contains("@RESET_DUEL_END")
}

private inline fun readHeadText(openStream: () -> java.io.InputStream): String =
    runCatching {
        openStream().use { stream ->
            val buf = ByteArray(MAX_HEADER_PROBE_BYTES)
            val n = stream.read(buf)
            if (n <= 0) {
                ""
            } else {
                val slice = buf.copyOf(n)
                val utf8 = String(slice, Charsets.UTF_8)
                if (utf8.contains('\uFFFD')) String(slice, Charset.forName("MS932")) else utf8
            }
        }
    }.getOrDefault("")

private fun findChildIgnoreCase(
    parent: File,
    name: String,
): File? = parent.listFiles()?.firstOrNull { it.name.equals(name, ignoreCase = true) }

private fun openZipSmart(zipFile: File): ZipFile =
    runCatching { ZipFile(zipFile, Charsets.UTF_8) }
        .recoverCatching { ZipFile(zipFile, Charset.forName("MS932")) }
        .getOrElse { ZipFile(zipFile) }
