@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "TooManyFunctions",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.combat.bridge.CombatProtocolParser
import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel
import com.mistbell.tavern.v3.feature.era.combat.engine.EquipmentStatAggregator
import com.mistbell.tavern.v3.feature.era.combat.engine.MechanicRegistry
import com.mistbell.tavern.v3.feature.era.combat.engine.SanStateMachine
import com.mistbell.tavern.v3.feature.era.combat.engine.SelfConvergenceEngine
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.AffixOp
import com.mistbell.tavern.v3.feature.era.combat.model.GearCatalog
import com.mistbell.tavern.v3.feature.era.combat.model.GearSetSlots
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.combat.model.ProgressionTierDef
import com.mistbell.tavern.v3.feature.era.combat.model.WeaponClass
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.round

/** 角色面板打开目标：当前操作自机 或 指定在场角色。 */
internal sealed interface EraCharaPanelTarget {
    data object Player : EraCharaPanelTarget

    data class Character(val name: String) : EraCharaPanelTarget
}

/**
 * 能力/技能五大类型定义，与二游角色面板光效配色严格对应：
 * - 攻击：绯红脉冲
 * - 防御：青蓝护盾
 * - 辅助：金色星芒
 * - 治疗：翠绿呼吸
 * - 特殊：崩坏星涡
 */
internal enum class CharaSkillType(
    val label: String,
    val badgeSymbol: String,
    val accent: Color,
    val glowSecondary: Color,
    val surfaceTint: Color,
) {
    ATTACK(
        label = "攻击",
        badgeSymbol = "⚔",
        accent = StigmaPalette.Crimson,
        glowSecondary = Color(0xFFFF4D6D),
        surfaceTint = Color(0xCC351126),
    ),
    DEFENSE(
        label = "防御",
        badgeSymbol = "🛡",
        accent = StigmaPalette.CyanGlow,
        glowSecondary = Color(0xFF38BDF8),
        surfaceTint = Color(0xCC102B3D),
    ),
    SUPPORT(
        label = "辅助",
        badgeSymbol = "✦",
        accent = StigmaPalette.StigmaGold,
        glowSecondary = StigmaPalette.StigmaGoldBright,
        surfaceTint = Color(0xCC332614),
    ),
    HEAL(
        label = "治疗",
        badgeSymbol = "✚",
        accent = StigmaPalette.Emerald,
        glowSecondary = Color(0xFF34D399),
        surfaceTint = Color(0xCC113028),
    ),
    SPECIAL(
        label = "特殊",
        badgeSymbol = "◈",
        accent = StigmaPalette.StarlightHighlight,
        glowSecondary = StigmaPalette.HonkaiViolet,
        surfaceTint = Color(0xCC26164A),
    ),
}

/** 面板属性条单项模型（体/气/法/精/TSP）。 */
internal data class CharaVitalEntry(
    val label: String,
    val displayValue: String,
    val fillRatio: Float,
    val barStart: Color,
    val barEnd: Color,
    val isTsp: Boolean = false,
)

/** 技能实装状态枚举（严格基于战斗引擎代码事实判定，禁止人工拍脑袋）。 */
internal enum class CharaSkillImplStatus(
    val badgeLabel: String,
    val shortLabel: String,
) {
    ACTIVE_NUMERIC("已实装·数值生效", "已实装"),
    LORE_NARRATIVE("设定/叙事特性", "设定文案"),
}

/** 角色能力/技能卡片模型（支持点击展开完整详情与真实数值公式）。 */
internal data class CharaSkillEntry(
    val id: String,
    val name: String,
    val subtitle: String,
    val levelTag: String? = null,
    val type: CharaSkillType,
    val actionButton: TurnButtonItem? = null,
    val implStatus: CharaSkillImplStatus = CharaSkillImplStatus.LORE_NARRATIVE,
    val activeStateLabel: String = "世界观设定",
    val fullDescription: String = subtitle,
    val triggerCondition: String = "角色固有设定",
    val numericFormula: String = "纯世界观设定文案，未直接接入战斗伤害公式乘区。",
    val numericBadge: String? = null,
)

/** 角色配装槽位展示摘要（武器/服装/徽章/使魔）。 */
internal data class CharaGearSlotSummary(
    val category: GearSlotCategory,
    val slotTitle: String,
    val symbol: String,
    val primaryName: String,
    val detailText: String,
    val rarityTag: String? = null,
    val countBadge: String? = null,
    val equipped: Boolean = false,
    val equippedItemId: String? = null,
    val equippedLocationLabel: String? = null,
)

/** 从 CSV 静态读取的角色只读扩展档案，不修改任何游戏数值。 */
internal data class CharaCsvMeta(
    val charaId: Int,
    val fullName: String,
    val callName: String,
    val title: String? = null,
    val race: String? = null,
    val elementTag: String? = null,
    val authority: String? = null,
    val exclusiveTrait: String? = null,
    val progressionSystem: String? = null,
    val personaTags: List<String> = emptyList(),
    val clothesTop: String? = null,
    val clothesBottom: String? = null,
    val work: String? = null,
    val initialFavor: Int? = null,
    val initialTrust: Int? = null,
    val baseStats: Map<String, String> = emptyMap(),
    val abilities: List<Pair<String, Int>> = emptyList(),
    val talents: List<String> = emptyList(),
    val selfConverged: Boolean = false,
    val variantGroupId: String? = null,
    val collapseForms: String? = null,
)

/** 单世界跨界养成体系摘要（从 catalog.progressionByWorld 动态生成，未修炼也保留展示）。 */
internal data class CharaWorldProgressionSummary(
    val worldId: String,
    val worldDisplayName: String,
    val systemName: String,
    val activeTrackCount: Int,
    val totalTrackCount: Int,
    val multiplierText: String,
    val isTrained: Boolean,
    val trackDetails: List<String>,
)

/** 角色详情面板完整只读渲染快照。 */
internal data class CharaProfileSnapshot(
    val displayName: String,
    val callName: String,
    val charaId: Int?,
    val title: String?,
    val subtitleTag: String?,
    val rarityStars: Int?,
    val isPlayer: Boolean,
    val isCurrentTarget: Boolean,
    val isCompanion: Boolean,
    val favor: String?,
    val trust: String?,
    val desire: String?,
    val battle: String?,
    val emotion: Int,
    val reason: Int,
    val work: String?,
    val clothesSummary: String?,
    val flags: List<String>,
    val vitals: List<CharaVitalEntry>,
    val skills: List<CharaSkillEntry>,
    val gearSlots: List<CharaGearSlotSummary>,
    val customPortraitPath: String? = null,
    val worldProgressions: List<CharaWorldProgressionSummary> = emptyList(),
)

private const val MAX_PORTRAIT_DIM = 1024
private const val MIN_VITAL_RATIO = 0.06f
private const val MAX_VITAL_RATIO = 1f
private const val FALLBACK_TSP_RATIO = 0.72f
private const val MAX_SKILL_ITEMS = 120
private const val MAX_ABL_ITEMS = 8
private const val MAX_TALENT_FALLBACK = 4
private const val MAX_SCAN_LOADOUT_LINES = 160
private const val WEAPON_SLOT_COUNT = 3
private const val STAR_RATING_MYTHIC = 7
private const val STAR_RATING_SSR = 6
private const val STAR_RATING_SR = 5
private const val HIGH_BATTLE_THRESHOLD = 90
private const val MAX_BADGE_NAMES_SHOWN = 2
private const val UTF8_BOM_LEN = 3
private const val UTF16_BOM_LEN = 2
private const val UTF16_SAMPLE_MAX = 64
private const val UTF16_MIN_SAMPLE = 4
private const val UTF16_ZERO_RATIO_MUL = 4
private const val BOM_EF = 0xEF
private const val BOM_BB = 0xBB
private const val BOM_BF = 0xBF
private const val BOM_FF = 0xFF
private const val BOM_FE = 0xFE
private const val KILO_MULTIPLIER = 1000f
private const val WAN_MULTIPLIER = 10000f

private val HEAL_KEYWORDS =
    listOf("治疗", "回复", "治愈", "汲养", "溯养", "生机", "休憩", "吸血", "恢复", "生命", "花繁", "疗愈")

private val DEFENSE_KEYWORDS =
    listOf("防御", "护盾", "格挡", "减伤", "结界", "守护", "闪避", "屏障", "铁壁", "免伤", "抗性", "龙族", "外壳", "庇护")

private val ATTACK_KEYWORDS =
    listOf(
        "攻击", "战斗", "暴击", "真伤", "彻甲", "枪斗", "剑", "斩", "破界",
        "出击", "伤害", "狙击", "爆发", "穿透", "连击", "超限", "女武神", "物攻", "魔攻",
    )

private val SUPPORT_KEYWORDS =
    listOf(
        "辅助", "支援", "增益", "强化", "同调", "契合", "共鸣", "星灵",
        "天赋", "突破", "养成", "信赖", "激励", "加速", "学习", "刻印", "圣痕",
    )

private val PLAYER_ABILITY_CMDS =
    setOf(
        "星灵权能",
        "使用魔法",
        "时间停止",
        "时间停止可",
        "催眠发动",
        "催眠发动可",
        "区域出击",
        "无限木桩",
        "BOSS 房",
        "BOSS房",
        "休憩",
    )

private val CHARA_CSV_REGEX = Regex("""(?i)^chara[-_\s]*0*(\d+)(?:[\s_-]+(.+))?$""")
private val EQUIP_KV_LINE_REGEX = Regex("""M_OUT=[^\s]*""")

private val VITAL_BODY_START = Color(0xFFFF7597)
private val VITAL_BODY_END = Color(0xFFFFB2C6)
private val VITAL_QI_START = Color(0xFFD9B664)
private val VITAL_QI_END = Color(0xFFF7DC94)
private val VITAL_MANA_START = Color(0xFF6D4AFF)
private val VITAL_MANA_END = Color(0xFFB7A6FF)
private val VITAL_SPIRIT_START = Color(0xFF5CE1B8)
private val VITAL_SPIRIT_END = Color(0xFF9AF5DA)
private val VITAL_TSP_START = Color(0xFF38BDF8)
private val VITAL_TSP_END = Color(0xFF80ECFF)

/** 根据技能名称与描述语义归类为 攻击/防御/辅助/治疗/特殊 五种表现类型。 */
internal fun classifySkillType(
    name: String,
    desc: String = "",
): CharaSkillType {
    val combined = "$name $desc"
    return when {
        HEAL_KEYWORDS.any { combined.contains(it) } -> CharaSkillType.HEAL
        DEFENSE_KEYWORDS.any { combined.contains(it) } -> CharaSkillType.DEFENSE
        ATTACK_KEYWORDS.any { combined.contains(it) } -> CharaSkillType.ATTACK
        SUPPORT_KEYWORDS.any { combined.contains(it) } -> CharaSkillType.SUPPORT
        else -> CharaSkillType.SPECIAL
    }
}

/**
 * 优先加载 `gameDir/hd_portraits/<id>/通常.png`；
 * 读不到时依次回落 `通常.webp` / `default.png` / 自定义角色立绘 / `EraSpriteStore`（`resources.pak` 立绘包），
 * 再失败返回 null 由 UI 绘渐变+首字占位。
 */
internal suspend fun loadCharaPanelPortrait(
    gameDir: String?,
    charaId: Int?,
    customPortraitPath: String? = null,
    charaNameHint: String? = null,
): Bitmap? {
    val candidate = resolvePortraitFile(gameDir, charaId, customPortraitPath)
    if (candidate != null) {
        decodeSampledBitmap(candidate)?.let { return it }
    }
    val validCharaId = charaId?.takeIf { it > 0 }
    val hasSpriteQuery = validCharaId != null || !charaNameHint.isNullOrBlank()
    if (!gameDir.isNullOrBlank() && hasSpriteQuery) {
        EraSpriteStore.loadPortrait(
            gameDir = gameDir,
            name = charaNameHint,
            charaNoHint = validCharaId,
            heightPx = 720,
            intimate = false,
            clothingTag = null,
            preferredMoods = listOf("通常"),
        )?.bitmap?.let { return it }
    }
    return null
}

private fun resolvePortraitFile(
    gameDir: String?,
    charaId: Int?,
    customPortraitPath: String?,
): File? {
    if (!gameDir.isNullOrBlank() && charaId != null && charaId >= 0) {
        val dir = File(gameDir, "hd_portraits/$charaId")
        val primary = File(dir, "通常.png")
        if (primary.isFile) return primary
        val fallbacks = listOf("通常.webp", "default.png", "default.webp")
        fallbacks.map { File(dir, it) }.firstOrNull { it.isFile }?.let { return it }
    }
    if (!customPortraitPath.isNullOrBlank()) {
        val customFile = File(customPortraitPath)
        if (customFile.isFile) return customFile
    }
    return null
}

private fun decodeSampledBitmap(file: File): Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / sample > MAX_PORTRAIT_DIM || bounds.outHeight / sample > MAX_PORTRAIT_DIM) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }.getOrNull()

/** 诸天装备目录只读缓存（按 gameDir 维度复用，不重复扫描磁盘）。 */
internal object EraCharaCatalogCache {
    private val cache = ConcurrentHashMap<String, GearCatalog>()

    fun getOrLoad(gameDir: String?): GearCatalog? {
        if (gameDir.isNullOrBlank()) return null
        cache[gameDir]?.let { return it }
        val root = File(gameDir)
        if (!File(root, "data").isDirectory) return null
        val loaded = runCatching { GearCatalogLoader.loadFromGameDir(root) }.getOrNull() ?: return null
        cache[gameDir] = loaded
        return loaded
    }
}

/** 角色 CSV 只读档案缓存（仅用于展示能力/称号/默认服装，不改写任何游戏数据）。 */
internal object EraCharaCsvProfileLoader {
    private val cache = ConcurrentHashMap<String, Map<Int, CharaCsvMeta>>()

    fun loadForId(
        gameDir: String?,
        charaId: Int?,
    ): CharaCsvMeta? {
        if (gameDir.isNullOrBlank() || charaId == null || charaId < 0) return null
        val map = cache.computeIfAbsent(gameDir) { scanGameCsv(it) }
        return map[charaId]
    }

    private fun scanGameCsv(gameDir: String): Map<Int, CharaCsvMeta> {
        val root = File(gameDir)
        val csvDirs = listOf(File(root, "CSV"), File(root, "csv")).filter { it.isDirectory }
        val out = HashMap<Int, CharaCsvMeta>()
        for (dir in csvDirs) {
            dir.walkTopDown()
                .filter { it.isFile && it.extension.equals("csv", ignoreCase = true) }
                .forEach { file ->
                    runCatching { parseCharaCsv(file) }.getOrNull()?.let { meta ->
                        out[meta.charaId] = meta
                    }
                }
        }
        return out
    }

    private class CsvParseAcc(var id: Int?) {
        var fullName: String = ""
        var callName: String = ""
        var title: String? = null
        var race: String? = null
        var elementTag: String? = null
        var authority: String? = null
        var exclusiveTrait: String? = null
        var progressionSystem: String? = null
        var personaRaw: String? = null
        var clothesTop: String? = null
        var clothesBottom: String? = null
        var work: String? = null
        var initialFavor: Int? = null
        var initialTrust: Int? = null
        val baseStats = LinkedHashMap<String, String>()
        val abilities = ArrayList<Pair<String, Int>>()
        val talents = ArrayList<String>()
        var selfConverged: Boolean = false
        var variantGroupId: String? = null
        var collapseForms: String? = null
    }

    private fun parseCharaCsv(file: File): CharaCsvMeta? {
        val match = CHARA_CSV_REGEX.matchEntire(file.nameWithoutExtension)
        val inCharaDir = file.parentFile?.name?.equals("Chara", ignoreCase = true) == true
        if (match == null && !inCharaDir) return null

        val acc = CsvParseAcc(match?.groupValues?.getOrNull(1)?.toIntOrNull())
        val text = decodeCsvBytes(file.readBytes())
        for (rawLine in text.lineSequence()) {
            val line = rawLine.removePrefix("\uFEFF").substringBefore(';').trim()
            if (line.isEmpty()) continue
            val cells = line.split(',').map { it.trim().trim('"') }
            if (cells.size >= 2) applyCsvCells(acc, cells)
        }
        val charaId = acc.id ?: return null
        val resolvedFull = acc.fullName.ifEmpty { acc.callName.ifEmpty { "角色 #$charaId" } }
        val resolvedCall = acc.callName.ifEmpty { resolvedFull }
        val tags = acc.personaRaw?.split('/', '／')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return CharaCsvMeta(
            charaId = charaId,
            fullName = resolvedFull,
            callName = resolvedCall,
            title = acc.title,
            race = acc.race,
            elementTag = acc.elementTag,
            authority = acc.authority,
            exclusiveTrait = acc.exclusiveTrait,
            progressionSystem = acc.progressionSystem,
            personaTags = tags,
            clothesTop = acc.clothesTop,
            clothesBottom = acc.clothesBottom,
            work = acc.work,
            initialFavor = acc.initialFavor,
            initialTrust = acc.initialTrust,
            baseStats = acc.baseStats,
            abilities = acc.abilities,
            talents = acc.talents,
            selfConverged = acc.selfConverged || acc.talents.any { it.contains("时空收束") },
            variantGroupId = acc.variantGroupId,
            collapseForms = acc.collapseForms,
        )
    }

    private fun applyCsvCells(
        acc: CsvParseAcc,
        cells: List<String>,
    ) {
        when (cells[0]) {
            "番号" -> acc.id = cells[1].toIntOrNull() ?: acc.id
            "名前" -> acc.fullName = cells[1]
            "呼び名" -> acc.callName = cells[1]
            "基礎", "基础" -> if (cells.size >= 3) acc.baseStats[cells[1]] = cells[2]
            "能力" -> {
                val lv = cells.getOrNull(2)?.toIntOrNull() ?: 0
                if (lv > 0) acc.abilities += cells[1] to lv
            }
            "素質", "素质" -> if (cells[1].isNotEmpty()) acc.talents += cells[1]
            "CFLAG" -> applyCflagCell(acc, cells[1], cells.getOrNull(2)?.toIntOrNull())
            "CSTR" -> applyCstrCell(acc, cells[1], cells.drop(2).joinToString(",").trim())
        }
    }

    private fun applyCflagCell(
        acc: CsvParseAcc,
        key: String,
        value: Int?,
    ) {
        if (value == null) return
        when (key) {
            "好感度" -> acc.initialFavor = value
            "信赖度", "信頼度" -> acc.initialTrust = value
            "时空收束" -> acc.selfConverged = value > 0
        }
    }

    private fun applyCstrCell(
        acc: CsvParseAcc,
        key: String,
        value: String,
    ) {
        if (value.isEmpty()) return
        when (key) {
            "称号" -> acc.title = value
            "种族全称" -> acc.race = value
            "亚比系别" -> acc.elementTag = value
            "神性权柄" -> acc.authority = value
            "专属特性" -> acc.exclusiveTrait = value
            "养成体系" -> acc.progressionSystem = value
            "角色人设标签" -> acc.personaRaw = value
            "上半身服装" -> acc.clothesTop = value
            "下半身服装" -> acc.clothesBottom = value
            "工作情报" -> acc.work = value
            "同位体组" -> acc.variantGroupId = value
            "坍缩形态表" -> acc.collapseForms = value
        }
    }

    private fun decodeCsvBytes(bytes: ByteArray): String {
        val utf16Bom =
            bytes.size >= UTF16_BOM_LEN &&
                (
                    (bytes[0] == BOM_FF.toByte() && bytes[1] == BOM_FE.toByte()) ||
                        (bytes[0] == BOM_FE.toByte() && bytes[1] == BOM_FF.toByte())
                )
        val hasUtf8Bom =
            bytes.size >= UTF8_BOM_LEN &&
                bytes[0] == BOM_EF.toByte() &&
                bytes[1] == BOM_BB.toByte() &&
                bytes[2] == BOM_BF.toByte()
        val body =
            when {
                hasUtf8Bom -> bytes.copyOfRange(UTF8_BOM_LEN, bytes.size)
                utf16Bom -> bytes.copyOfRange(UTF16_BOM_LEN, bytes.size)
                else -> bytes
            }
        val sample = minOf(body.size, UTF16_SAMPLE_MAX)
        var zeros = 0
        for (i in 0 until sample) if (body[i] == 0.toByte()) zeros++
        val maybeUtf16 = sample >= UTF16_MIN_SAMPLE && zeros * UTF16_ZERO_RATIO_MUL >= sample
        val order =
            if (utf16Bom || maybeUtf16) {
                listOf(
                    Charsets.UTF_16LE,
                    Charsets.UTF_16BE,
                    Charsets.UTF_8,
                    safeCharset("Shift_JIS"),
                    safeCharset("GBK"),
                )
            } else {
                listOf(Charsets.UTF_8, safeCharset("Shift_JIS"), safeCharset("GBK"))
            }
        for (charset in order) {
            val decoded =
                runCatching {
                    charset.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(body))
                        .toString()
                }.getOrNull()
            if (decoded != null && !decoded.contains('\uFFFD') && decoded.none { it == '\u0000' }) {
                return decoded
            }
        }
        return String(body, Charsets.UTF_8)
    }

    private fun safeCharset(name: String): Charset = runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
}

/** 从近期引擎输出中提取最新战备配装快照（兼容 @MBLOADOUT 协议帧与日常配装摘要行）。 */
internal fun extractLatestLoadoutState(lines: List<TurnDisplayLine>): LoadoutState? {
    CombatProtocolParser.parseLoadoutRequest(lines)?.loadout?.let { return it }
    CombatProtocolParser.parseCombatRequest(lines)?.loadout?.let { return it }
    CombatProtocolParser.parseLatestLoadoutSnapshotAndMeta(lines).first?.let { return it }
    val tail = lines.takeLast(MAX_SCAN_LOADOUT_LINES)
    for (i in tail.indices.reversed()) {
        val text = tail[i].entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
        if (text.isEmpty()) continue
        if (text.startsWith("@MBLOADOUT|EQUIP|") || text.startsWith("@MBLOADOUT|SNAPSHOT|")) {
            return decodeLoadoutTokens(text.split('|').drop(2))
        }
        val inline = EQUIP_KV_LINE_REGEX.find(text)?.value
        if (inline != null) {
            return decodeLoadoutTokens(inline.split('|'))
        }
    }
    return null
}

private fun decodeLoadoutTokens(tokens: List<String>): LoadoutState {
    val kv = LinkedHashMap<String, String>()
    for (token in tokens) {
        val idx = token.indexOf('=')
        if (idx > 0) {
            kv[token.substring(0, idx).trim()] = token.substring(idx + 1).trim()
        }
    }
    val mainWeps = parseSlotWeapons(kv["M_WEP"])
    val subWeps = parseSlotWeapons(kv["S_WEP"])
    val badges = kv["BADGES"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    return LoadoutState(
        mainSet = GearSetSlots(outfitId = kv["M_OUT"]?.ifBlank { null }, weaponIds = mainWeps),
        subSet = GearSetSlots(outfitId = kv["S_OUT"]?.ifBlank { null }, weaponIds = subWeps),
        familiarId = kv["FAM"]?.ifBlank { null },
        starSpiritId = kv["STAR"]?.ifBlank { null },
        activeBadgeIds = badges,
    )
}

private fun parseSlotWeapons(raw: String?): List<String?> {
    val padded = raw.orEmpty().split(',') + List(WEAPON_SLOT_COUNT) { "" }
    return padded.take(WEAPON_SLOT_COUNT).map { it.trim().ifBlank { null } }
}

/** 汇总组装指定角色（或自机）的完整面板快照。 */
@Suppress("LongParameterList")
internal fun buildCharaProfileSnapshot(
    target: EraCharaPanelTarget,
    hud: EraHud,
    csvMeta: CharaCsvMeta?,
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    allButtons: List<TurnButtonItem>,
    customCard: CustomCharaCard? = null,
    liveAbl: Map<String, Int> = emptyMap(),
): CharaProfileSnapshot {
    val isPlayer = target is EraCharaPanelTarget.Player
    val requestedName = (target as? EraCharaPanelTarget.Character)?.name
    val matchedTargetCard = resolveMatchedTargetCard(isPlayer, requestedName, hud)
    val matchedChara = resolveMatchedRoomChara(isPlayer, requestedName, hud)

    val displayName = resolveDisplayName(isPlayer, requestedName, csvMeta, customCard)
    val callName = resolveCallName(isPlayer, requestedName, csvMeta, customCard)
    val title = resolveTitle(csvMeta, customCard)
    val subtitleTag = buildSubtitleTag(csvMeta, matchedChara, isPlayer)
    val rarityStars = computeRarityStars(csvMeta, matchedTargetCard)

    val vitals = buildVitalsList(isPlayer, hud, matchedTargetCard, csvMeta)
    val skills = buildSkillsList(isPlayer, csvMeta, matchedTargetCard, catalog, loadout, allButtons, liveAbl)
    val clothesSummary = buildClothesSummary(matchedTargetCard, csvMeta)
    val gearSlots = buildGearSlots(isPlayer, catalog, loadout, clothesSummary)
    val worldProgressions = buildWorldProgressions(csvMeta, catalog, liveAbl)

    return CharaProfileSnapshot(
        displayName = displayName,
        callName = callName,
        charaId = csvMeta?.charaId ?: if (isPlayer) 0 else customCard?.charaNo,
        title = title,
        subtitleTag = subtitleTag,
        rarityStars = rarityStars,
        isPlayer = isPlayer,
        isCurrentTarget = !isPlayer && matchedTargetCard != null,
        isCompanion = !isPlayer && (matchedChara?.isCompanion == true),
        favor =
            if (isPlayer) {
                null
            } else {
                matchedTargetCard?.favor ?: matchedChara?.favor ?: csvMeta?.initialFavor?.toString() ?: "0"
            },
        trust =
            if (isPlayer) {
                null
            } else {
                matchedTargetCard?.trust ?: csvMeta?.initialTrust?.toString() ?: "0"
            },
        desire = if (isPlayer) null else matchedTargetCard?.desire,
        battle =
            if (isPlayer) {
                resolvePlayerBattleTag(csvMeta)
            } else {
                matchedTargetCard?.battle ?: resolvePlayerBattleTag(csvMeta)
            },
        emotion =
            if (isPlayer) {
                0
            } else {
                matchedTargetCard?.emotion
                    ?: resolveCsvStarGauge(csvMeta?.baseStats?.get("情绪") ?: csvMeta?.baseStats?.get("ムード"))
            },
        reason =
            if (isPlayer) {
                0
            } else {
                matchedTargetCard?.reason ?: resolveCsvStarGauge(csvMeta?.baseStats?.get("理性"))
            },
        work = matchedTargetCard?.work ?: csvMeta?.work,
        clothesSummary = clothesSummary,
        flags =
            buildList {
                addAll(if (isPlayer) hud.flags else matchedTargetCard?.specialStates.orEmpty())
                if (csvMeta?.selfConverged == true && none { it.contains("时空收束") }) {
                    add("时空收束")
                }
                csvMeta?.variantGroupId?.takeIf { it.isNotBlank() }?.let { grp ->
                    add("同位体:$grp")
                }
            },
        vitals = vitals,
        skills = skills,
        gearSlots = gearSlots,
        customPortraitPath = customCard?.portraitPath,
        worldProgressions = worldProgressions,
    )
}

private fun resolveMatchedTargetCard(
    isPlayer: Boolean,
    requestedName: String?,
    hud: EraHud,
): EraTargetCard? {
    if (isPlayer) return null
    val card = hud.target ?: return null
    if (requestedName.isNullOrBlank()) return card
    return card.takeIf { isSameCharacterName(it.name, requestedName) }
}

private fun resolveMatchedRoomChara(
    isPlayer: Boolean,
    requestedName: String?,
    hud: EraHud,
): EraCharacter? {
    if (isPlayer || requestedName.isNullOrBlank()) return null
    return hud.characters.firstOrNull { isSameCharacterName(it.name, requestedName) }
}

private fun resolveDisplayName(
    isPlayer: Boolean,
    requestedName: String?,
    csvMeta: CharaCsvMeta?,
    customCard: CustomCharaCard?,
): String =
    when {
        isPlayer -> csvMeta?.fullName?.ifBlank { null } ?: "主角"
        csvMeta != null -> csvMeta.fullName
        customCard != null -> customCard.name
        !requestedName.isNullOrBlank() -> requestedName
        else -> "未知角色"
    }

private fun resolveCallName(
    isPlayer: Boolean,
    requestedName: String?,
    csvMeta: CharaCsvMeta?,
    customCard: CustomCharaCard?,
): String =
    when {
        isPlayer -> csvMeta?.callName?.ifBlank { null } ?: "你"
        !requestedName.isNullOrBlank() -> requestedName
        csvMeta != null -> csvMeta.callName
        customCard != null -> customCard.callName
        else -> "角色"
    }

private fun resolveTitle(
    csvMeta: CharaCsvMeta?,
    customCard: CustomCharaCard?,
): String? =
    when {
        !csvMeta?.title.isNullOrBlank() -> csvMeta?.title
        !csvMeta?.progressionSystem.isNullOrBlank() -> csvMeta?.progressionSystem
        !customCard?.title.isNullOrBlank() -> customCard?.title
        else -> null
    }

private fun buildSubtitleTag(
    csvMeta: CharaCsvMeta?,
    matchedChara: EraCharacter?,
    isPlayer: Boolean,
): String? {
    val roleTag =
        when {
            isPlayer -> "操作角色"
            matchedChara?.isCompanion == true -> "同行伙伴"
            else -> null
        }
    val parts =
        listOfNotNull(
            csvMeta?.race,
            csvMeta?.elementTag?.let { "${it}系" },
            roleTag,
        )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun computeRarityStars(
    csvMeta: CharaCsvMeta?,
    targetCard: EraTargetCard?,
): Int? {
    if (csvMeta != null) {
        val hasMythic =
            csvMeta.talents.any { it.contains("神示") || it.contains("超限") || it.contains("神性") } ||
                csvMeta.abilities.any { it.first.contains("神性") && it.second > 0 }
        if (hasMythic) return STAR_RATING_MYTHIC
        val battleVal = csvMeta.abilities.firstOrNull { it.first == "战斗能力" }?.second ?: 0
        if (battleVal >= HIGH_BATTLE_THRESHOLD) return STAR_RATING_SSR
        if (battleVal > 0) return STAR_RATING_SR
    }
    val targetRank = targetCard?.battle.orEmpty()
    if (targetRank.startsWith("EX") || targetRank.startsWith("S")) return STAR_RATING_SSR
    if (targetRank.isNotBlank()) return STAR_RATING_SR
    return null
}

private fun resolvePlayerBattleTag(csvMeta: CharaCsvMeta?): String? {
    val lv =
        csvMeta?.abilities
            ?.firstOrNull { it.first == "战斗能力" || it.first == "戦闘能力" }
            ?.second
            ?: return null
    return "Lv.$lv"
}

private fun resolveCsvStarGauge(raw: String?): Int {
    val value = raw?.trim()?.toIntOrNull() ?: return 0
    if (value <= 0) return 0
    return ((value.coerceIn(0, 100) + 10) / 20).coerceIn(0, 5)
}

private fun buildClothesSummary(
    targetCard: EraTargetCard?,
    csvMeta: CharaCsvMeta?,
): String? {
    val top = targetCard?.clothesTop ?: csvMeta?.clothesTop
    val bottom = targetCard?.clothesBottom ?: csvMeta?.clothesBottom
    return listOfNotNull(top, bottom).takeIf { it.isNotEmpty() }?.joinToString(" / ")
}

private fun buildVitalsList(
    isPlayer: Boolean,
    hud: EraHud,
    targetCard: EraTargetCard?,
    csvMeta: CharaCsvMeta?,
): List<CharaVitalEntry> {
    val rawBody =
        if (isPlayer) {
            hud.selfBody ?: csvMeta?.baseStats?.get("体力")
        } else {
            targetCard?.body ?: csvMeta?.baseStats?.get("体力")
        }
    val rawQi =
        if (isPlayer) {
            hud.selfQi ?: csvMeta?.baseStats?.get("気力") ?: csvMeta?.baseStats?.get("气力")
        } else {
            targetCard?.qi ?: csvMeta?.baseStats?.get("気力") ?: csvMeta?.baseStats?.get("气力")
        }
    val rawMana =
        if (isPlayer) {
            hud.selfMana ?: csvMeta?.baseStats?.get("法力") ?: csvMeta?.baseStats?.get("魔力")
        } else {
            targetCard?.mana ?: csvMeta?.baseStats?.get("法力") ?: csvMeta?.baseStats?.get("魔力")
        }
    val rawSpirit =
        if (isPlayer) {
            hud.selfSpirit ?: csvMeta?.baseStats?.get("精力")
        } else {
            targetCard?.spirit ?: csvMeta?.baseStats?.get("精力")
        }
    val rawTsp = if (isPlayer) hud.selfTsp ?: csvMeta?.baseStats?.get("TSP") else hud.selfTsp

    val corePairs =
        listOfNotNull(
            rawBody?.let { Triple("体", it, VITAL_BODY_START to VITAL_BODY_END) },
            rawQi?.let { Triple("气", it, VITAL_QI_START to VITAL_QI_END) },
            rawMana?.let { Triple("法", it, VITAL_MANA_START to VITAL_MANA_END) },
            rawSpirit?.let { Triple("精", it, VITAL_SPIRIT_START to VITAL_SPIRIT_END) },
        )
    val peak = corePairs.mapNotNull { parseNumericVital(it.second) }.maxOrNull()?.coerceAtLeast(1f) ?: 1f

    val list = ArrayList<CharaVitalEntry>(corePairs.size + 1)
    corePairs.forEach { (label, value, colors) ->
        val num = parseNumericVital(value) ?: 0f
        val ratio = (num / peak).coerceIn(MIN_VITAL_RATIO, MAX_VITAL_RATIO)
        list +=
            CharaVitalEntry(
                label = label,
                displayValue = value,
                fillRatio = ratio,
                barStart = colors.first,
                barEnd = colors.second,
            )
    }
    if (!rawTsp.isNullOrBlank()) {
        list +=
            CharaVitalEntry(
                label = "TSP",
                displayValue = rawTsp,
                fillRatio = parseFractionRatio(rawTsp),
                barStart = VITAL_TSP_START,
                barEnd = VITAL_TSP_END,
                isTsp = true,
            )
    }
    return list
}

private fun parseNumericVital(raw: String): Float? {
    val clean = raw.replace(",", "").replace(" ", "").trim()
    if (clean.isEmpty()) return null
    val head = clean.substringBefore('/')
    return when {
        head.endsWith("万") -> head.dropLast(1).toFloatOrNull()?.times(WAN_MULTIPLIER)
        head.endsWith("k", ignoreCase = true) -> head.dropLast(1).toFloatOrNull()?.times(KILO_MULTIPLIER)
        else -> head.toFloatOrNull()
    }
}

private fun parseFractionRatio(raw: String): Float {
    val parts = raw.replace(",", "").split('/')
    if (parts.size == 2) {
        val cur = parts[0].trim().toFloatOrNull()
        val max = parts[1].trim().toFloatOrNull()
        if (cur != null && max != null && max > 0f) {
            return (cur / max).coerceIn(MIN_VITAL_RATIO, MAX_VITAL_RATIO)
        }
    }
    return FALLBACK_TSP_RATIO
}

@Suppress("LongParameterList")
private fun buildSkillsList(
    isPlayer: Boolean,
    csvMeta: CharaCsvMeta?,
    targetCard: EraTargetCard?,
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    allButtons: List<TurnButtonItem>,
    liveAbl: Map<String, Int> = emptyMap(),
): List<CharaSkillEntry> {
    val out = ArrayList<CharaSkillEntry>()
    val seen = HashSet<String>()

    fun addEntry(entry: CharaSkillEntry) {
        val cleanName = entry.name.trim()
        if (cleanName.isEmpty() || !seen.add(cleanName) || out.size >= MAX_SKILL_ITEMS) return
        out += entry.copy(id = "${cleanName}_${out.size}", name = cleanName)
    }

    val effectiveAblMap = mergeEffectiveAblMap(csvMeta, liveAbl)
    appendCsvSkills(csvMeta, catalog, effectiveAblMap, ::addEntry)
    if (isPlayer) {
        appendLoadoutSkills(catalog, loadout, ::addEntry)
        appendPlayerButtonSkills(allButtons, ::addEntry)
    } else {
        appendTargetLiveSkills(targetCard, ::addEntry)
    }
    appendAllWorldProgressionSkills(effectiveAblMap, catalog, ::addEntry)
    return out
}

private fun appendCsvSkills(
    csvMeta: CharaCsvMeta?,
    catalog: GearCatalog?,
    effectiveAblMap: Map<String, Int>,
    emit: (CharaSkillEntry) -> Unit,
) {
    if (csvMeta == null) return
    val compEffect = SelfConvergenceEngine.describeCompanionCombatEffects(csvMeta.charaId)
    val selfConvFormula =
        "• 独立终极乘区：自身收束基础 ×1.25，每完成 1 个世界收束额外 ×1.35^N（AolaDamageModel.evaluateCrossWorldProgression）\n" +
            "• 防御免疫：常驻全异常免疫（statusImmune=true）、免疫敌方【反射】因果反震\n" +
            "• 异界零排斥：自动忽略世界法则中所有负向 FinalMul(<1.0) 压制，已收束世界修炼加成跨界全额生效\n" +
            "• 同源共鸣：与同组角色（如尤格·索托斯）同台触发 2^(k-1) 几何独立乘区"

    csvMeta.authority?.let { raw ->
        val title = raw.substringBefore('·').substringBefore('(').trim().ifEmpty { "神性权柄" }
        val isSelfConvAuth = csvMeta.selfConverged && raw.contains("时空收束")
        when {
            isSelfConvAuth ->
                emit(
                    CharaSkillEntry(
                        id = "",
                        name = title,
                        subtitle = raw,
                        levelTag = "权柄",
                        type = classifySkillType(title, raw),
                        implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                        activeStateLabel = "常驻生效",
                        fullDescription = raw,
                        triggerCondition = "角色持有 CFLAG:时空收束=1 时战斗中自动常驻生效",
                        numericFormula = "$selfConvFormula\n（注：时间回溯/历史抹杀免疫属世界观叙事防护，其余 4 项均已接入伤害管线）",
                        numericBadge = "×1.25·免异常/反射",
                    ),
                )
            compEffect != null ->
                emit(
                    CharaSkillEntry(
                        id = "",
                        name = title,
                        subtitle = raw,
                        levelTag = "权柄",
                        type = classifySkillType(title, raw),
                        implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                        activeStateLabel = "同行/携行生效",
                        fullDescription = raw,
                        triggerCondition = "该角色作为同行伙伴出战时自动计入战斗编译",
                        numericFormula = compEffect.formulas.joinToString("\n") { "• $it" },
                        numericBadge = compEffect.shortBadge,
                    ),
                )
            else ->
                emit(
                    CharaSkillEntry(
                        id = "",
                        name = title,
                        subtitle = raw,
                        levelTag = "权柄",
                        type = classifySkillType(title, raw),
                        implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                        activeStateLabel = "世界观设定",
                        fullDescription = raw,
                        triggerCondition = "角色设定档案（CSTR:神性权柄）",
                        numericFormula = "纯世界观设定权柄文案，当前未直接绑定战斗伤害公式乘区。",
                    ),
                )
        }
    }

    csvMeta.exclusiveTrait?.let { raw ->
        val title = raw.substringBefore('(').substringBefore('（').trim().ifEmpty { "专属特性" }
        val isSelfConvTrait = csvMeta.selfConverged && raw.contains("时空收束")
        if (isSelfConvTrait) {
            emit(
                CharaSkillEntry(
                    id = "",
                    name = title,
                    subtitle = raw,
                    levelTag = "特性",
                    type = classifySkillType(title, raw),
                    implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                    activeStateLabel = "常驻生效",
                    fullDescription = raw,
                    triggerCondition = "天生被动（CFLAG:时空收束=1）常驻生效",
                    numericFormula = selfConvFormula,
                    numericBadge = "×1.25·零排斥",
                ),
            )
        } else {
            emit(
                CharaSkillEntry(
                    id = "",
                    name = title,
                    subtitle = raw,
                    levelTag = "特性",
                    type = classifySkillType(title, raw),
                    implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                    activeStateLabel = "设定特性",
                    fullDescription = raw,
                    triggerCondition = "角色设定档案（CSTR:专属特性）",
                    numericFormula = "纯世界观设定特性文案，暂未单独绑定伤害管线数值乘区。",
                ),
            )
        }
    }

    if (csvMeta.selfConverged) {
        emit(
            CharaSkillEntry(
                id = "",
                name = "时空收束·自身收束",
                subtitle = "唯一性坍缩：独立乘区×1.25(叠加×1.35^N)，常驻免异常与反射，已收束世界体系全界通用",
                levelTag = "收束",
                type = CharaSkillType.SPECIAL,
                implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                activeStateLabel = "常驻生效",
                fullDescription = "抹除平行宇宙分身节点，将无限同位体质量收束于唯一实体。已完整接入 AolaDamageModel、AffixRuleEngine 与 CombatSession 结算链路。",
                triggerCondition = "角色具备时空收束标记（selfConvergence=true）时全战斗常驻生效",
                numericFormula = selfConvFormula,
                numericBadge = "×1.25×1.35^N · 免异常",
            ),
        )
    }

    csvMeta.collapseForms?.let { forms ->
        val parts = forms.split('|')
        if (parts.size >= 2) {
            val baseForm = parts[0].trim()
            val peakForm = parts[1].trim()
            val extraDesc = parts.getOrNull(3)?.trim().orEmpty()
            val fullText =
                buildString {
                    append("双形态切换：$baseForm ↔ $peakForm。")
                    if (extraDesc.isNotEmpty()) append("\n$extraDesc")
                }
            emit(
                CharaSkillEntry(
                    id = "",
                    name = "观测者形态坍缩",
                    subtitle = "$baseForm ↔ $peakForm（巅峰态+150%独立全伤/+150%暴伤/穿盾）",
                    levelTag = "双态",
                    type = CharaSkillType.SPECIAL,
                    implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                    activeStateLabel = "战中零成本切换",
                    fullDescription = fullText,
                    triggerCondition = "战斗中点击「◈ 坍缩态」按钮零成本切换（不消耗回合 Tick，不触发敌方反击）",
                    numericFormula =
                        "• 巅峰坍缩态【$peakForm】：独立乘区桶 observer_collapse_peak +150%（×2.5）、暴击伤害 +150%、攻击无视常规护盾（ignoreShield=true）\n" +
                            "• 回切常态【$baseForm】：立即回复 15% 最大生命并稳固防线",
                    numericBadge = "+150%伤/+150%爆/穿盾",
                ),
            )
        }
    }

    csvMeta.personaTags
        .filter { it.contains(':') || it.contains('：') }
        .forEach { tag ->
            val name = tag.substringBefore(':').substringBefore('：').trim()
            val desc = tag.substringAfter(':', tag.substringAfter('：', "")).trim()
            if (compEffect != null) {
                emit(
                    CharaSkillEntry(
                        id = "",
                        name = name,
                        subtitle = desc,
                        levelTag = "携行",
                        type = classifySkillType(name, desc),
                        implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                        activeStateLabel = "携行生效",
                        fullDescription = "$name：$desc",
                        triggerCondition = "该角色处于同行/携行队列时自动注入战斗编译",
                        numericFormula = compEffect.formulas.joinToString("\n") { "• $it" },
                        numericBadge = compEffect.shortBadge,
                    ),
                )
            } else {
                emit(
                    CharaSkillEntry(
                        id = "",
                        name = name,
                        subtitle = desc,
                        levelTag = "携行",
                        type = classifySkillType(name, desc),
                        implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                        activeStateLabel = "人设标签",
                        fullDescription = "$name：$desc",
                        triggerCondition = "角色人设标签（CSTR:角色人设标签）",
                        numericFormula = "人设背景特性描述，当前未在 SelfConvergenceEngine 中配置战斗携行词条。",
                    ),
                )
            }
        }

    csvMeta.abilities.take(MAX_ABL_ITEMS).forEach { (ablName, lv) ->
        emit(buildCsvAbilityEntry(ablName, effectiveAblMap[ablName] ?: lv, catalog))
    }
    val liveDivinity = effectiveAblMap["神性等级"] ?: 0
    if (liveDivinity > 0 && csvMeta.abilities.none { it.first == "神性等级" }) {
        emit(buildCsvAbilityEntry("神性等级", liveDivinity, catalog))
    }

    csvMeta.talents.take(MAX_TALENT_FALLBACK).forEach { talent ->
        val isSelfConvTalent = csvMeta.selfConverged && talent.contains("时空收束")
        emit(
            CharaSkillEntry(
                id = "",
                name = talent,
                subtitle = if (isSelfConvTalent) "时空收束核心素質（已接入战斗管线）" else "角色固有素質",
                levelTag = "素質",
                type = classifySkillType(talent, ""),
                implStatus = if (isSelfConvTalent) CharaSkillImplStatus.ACTIVE_NUMERIC else CharaSkillImplStatus.LORE_NARRATIVE,
                activeStateLabel = if (isSelfConvTalent) "常驻生效" else "固有素質",
                fullDescription = if (isSelfConvTalent) "时空收束核心素質，激活自身收束全链路免疫与跨界通用乘区。" else "角色固有素質【$talent】，用于 ERB 剧情与日常互动判定。",
                triggerCondition = if (isSelfConvTalent) "常驻生效" else "ERB 日常/剧情判定",
                numericFormula = if (isSelfConvTalent) selfConvFormula else "ERB 角色素質标签，不直接向 Kotlin 伤害管线提供乘区加成。",
                numericBadge = if (isSelfConvTalent) "×1.25·免异常" else null,
            ),
        )
    }
}

private fun buildCsvAbilityEntry(
    ablName: String,
    lv: Int,
    catalog: GearCatalog?,
): CharaSkillEntry {
    if (ablName == "神性等级" && lv > 0) {
        val clamped = lv.coerceIn(1, 5)
        val rule = catalog?.raceDivinityTable?.divinityRuleOf(clamped)
        val dmgMul = rule?.dmgMul ?: AolaDamageModel.computeDivinityMultiplier(clamped, 0, catalog?.raceDivinityTable)
        val penPct = rule?.penPct ?: 0.0
        val truePct = rule?.trueConvertPct ?: 0.0
        val penText = formatBigPctText(penPct)
        val trueText = formatBigPctText(truePct)
        val formula =
            "• 神性伤害乘区：×$dmgMul（神性压制≥2阶时额外 ×1.5 / 5阶 ×2.0）\n" +
                "• 防御穿透：+$penText%（按 50% 系数折减目标双防）\n" +
                "• 真实伤害转化：$trueText%（接入 AolaDamageModel.calculateAolaHit）"
        return CharaSkillEntry(
            id = "",
            name = ablName,
            subtitle = "神性阶位 Lv.$lv · 伤×$dmgMul / 穿防$penText% / 真伤$trueText%",
            levelTag = "Lv.$lv",
            type = CharaSkillType.SPECIAL,
            implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
            activeStateLabel = "常驻生效",
            fullDescription =
                rule?.desc?.ifBlank { "神性阶位 Lv.$lv（已接入神性压制与真伤转化公式）。" }
                    ?: "神性阶位 Lv.$lv（已接入神性压制与真伤转化公式）。",
            triggerCondition = "战斗中依据神性等级自动结算",
            numericFormula = formula,
            numericBadge = "伤×$dmgMul",
        )
    }
    val matchedTier =
        catalog?.progressionByWorld?.values
            ?.flatten()
            ?.filter { it.trackAbl == ablName && it.stage <= lv }
            ?.maxByOrNull { it.stage }
    if (matchedTier != null) {
        val sysDmgText = formatBigPctText(matchedTier.sysDmgMulPct)
        val worldLabel = formatEraWorldDisplayName(matchedTier.world, catalog)
        val maxStage =
            catalog.progressionByWorld[matchedTier.world]
                ?.filter { it.trackAbl == ablName }
                ?.maxOfOrNull { it.stage }
                ?: matchedTier.stage
        val formula =
            buildString {
                append("• 所属体系：${matchedTier.systemName}（$worldLabel · 第 ${matchedTier.stage}/$maxStage 阶）\n")
                append("• 体系独立增伤：+$sysDmgText%（跨世界体系间独立连乘）\n")
                val stats =
                    listOfNotNull(
                        matchedTier.hpPct.takeIf { it > 0 }?.let { "生命+${formatBigPctText(it)}%" },
                        matchedTier.patkPct.takeIf { it > 0 }?.let { "物攻+${formatBigPctText(it)}%" },
                        matchedTier.matkPct.takeIf { it > 0 }?.let { "魔攻+${formatBigPctText(it)}%" },
                        matchedTier.pdefPct.takeIf { it > 0 }?.let { "物防+${formatBigPctText(it)}%" },
                        matchedTier.mdefPct.takeIf { it > 0 }?.let { "魔防+${formatBigPctText(it)}%" },
                        matchedTier.spdPct.takeIf { it > 0 }?.let { "速度+${formatBigPctText(it)}%" },
                    )
                if (stats.isNotEmpty()) append("• 六维成长：${stats.joinToString(" / ")}")
            }
        return CharaSkillEntry(
            id = "",
            name = ablName,
            subtitle = "$worldLabel · ${matchedTier.systemName} $lv/$maxStage · 独立增伤 +$sysDmgText%",
            levelTag = "$lv/$maxStage",
            type = classifySkillType(ablName, matchedTier.desc),
            implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
            activeStateLabel = "体系生效",
            fullDescription = matchedTier.desc.ifBlank { "${matchedTier.systemName} 第 ${matchedTier.stage} 阶养成进度。" },
            triggerCondition = "在本世界或完成时空收束后跨世界自动生效",
            numericFormula = formula,
            numericBadge = "独立+$sysDmgText%",
        )
    }
    return CharaSkillEntry(
        id = "",
        name = ablName,
        subtitle = "当前阶位 Lv.$lv（ERB 面板基础能力）",
        levelTag = "Lv.$lv",
        type = classifySkillType(ablName, ""),
        implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
        activeStateLabel = "面板档案值",
        fullDescription = "角色基础能力【$ablName】当前等级 Lv.$lv，用于 ERB 日常/角色评级展示。",
        triggerCondition = "角色成长档案（ABL）",
        numericFormula = "该项能力属于 ERB 面板基础评级项，未在 progression_system.csv 中绑定独立战斗伤害乘区。",
    )
}

private fun appendLoadoutSkills(
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    emit: (CharaSkillEntry) -> Unit,
) {
    if (catalog == null || loadout == null) return
    loadout.mainSet.weaponIds.forEachIndexed { slotIdx, wid ->
        val wep = wid?.let { GearCatalogLoader.resolveWeapon(catalog, it) } ?: return@forEachIndexed
        val type =
            when (wep.weaponClass) {
                WeaponClass.SPRAY -> CharaSkillType.SUPPORT
                WeaponClass.DEPLOY -> CharaSkillType.SPECIAL
                else -> CharaSkillType.ATTACK
            }
        val yogSnap = SelfConvergenceEngine.resolveYogConvergenceSnapshot(wep, loadout.mainSet.weaponIds, slotIdx, catalog)
        val effWep = yogSnap?.resolvedWeapon ?: wep
        val elemStr =
            if (yogSnap != null && yogSnap.convergedElements.size > 1) {
                yogSnap.convergedElements.joinToString("/") { it.cnName }
            } else {
                effWep.element.cnName
            }
        val formulaLines = ArrayList<String>()
        val atkText = effWep.baseAtk.formatCn(1)
        val hitCnt = yogSnap?.effectiveHitCount ?: effWep.hitCount
        val clsName = effWep.weaponClass.cnName
        val pctText = formatBigPctText(effWep.skillPct)
        formulaLines += "• 基础面板：$clsName / $elemStr / 攻 $atkText / 倍率 $pctText% × $hitCnt 段 / 攻速 ${effWep.fireRate}/s"
        if (yogSnap != null) {
            if (yogSnap.allSourceWeaponNames.isEmpty()) {
                formulaLines += "• 动态继承：当前套暂无其他武器，按自身白值结算"
            } else if (!yogSnap.isSevenStar) {
                val p1 = yogSnap.primaryAtkSourceName
                val p2 = yogSnap.secondaryRateAmmoSourceName
                formulaLines += "• 6★聚合时空：继承顺位第1件【$p1】属性/攻击，第2件【$p2】攻速/载弹"
            } else {
                val sources = yogSnap.allSourceWeaponNames.joinToString("+")
                val elemCnt = yogSnap.convergedElements.size
                val bonusText = formatBigPctText(yogSnap.multiElementBonusPct)
                formulaLines += "• 7★原初收束：叠加【$sources】120%攻/速/弹，${elemCnt}种属性提供 +$bonusText% 独立全伤"
            }
        }
        wep.affixes.forEach { af -> formulaLines += "• 词条【${af.label}】" }
        wep.mechanicIds.forEach { mid ->
            val meta = MechanicRegistry.describe(mid)
            formulaLines += "• 机制【${meta.title}】：${meta.summary}"
        }
        val shortBadge =
            when {
                yogSnap != null && yogSnap.isSevenStar -> "攻${effWep.baseAtk.formatCn(1)} · ${yogSnap.effectiveHitCount}球"
                yogSnap != null -> "继承攻${effWep.baseAtk.formatCn(1)}"
                effWep.isNonAttackSupport() -> "辅助增益"
                else -> "攻${effWep.baseAtk.formatCn(1)} · $pctText%"
            }
        emit(
            CharaSkillEntry(
                id = "",
                name = wep.name,
                subtitle = "${effWep.weaponClass.cnName} · $elemStr · ${wep.desc.ifBlank { "主套武器" }}",
                levelTag = wep.rarity,
                type = type,
                implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                activeStateLabel = "主套·${slotIdx + 1}号位生效",
                fullDescription = wep.desc.ifBlank { "${wep.name}（${wep.weaponClass.cnName} / $elemStr）" },
                triggerCondition = "装备于主套 ${slotIdx + 1} 号武器槽，战斗中实时参与 AffixRuleEngine 与 DamagePipeline 结算",
                numericFormula = formulaLines.joinToString("\n"),
                numericBadge = shortBadge,
            ),
        )
    }

    loadout.mainSet.outfitId?.let { oid ->
        val outfit = GearCatalogLoader.resolveOutfit(catalog, oid) ?: return@let
        val hasHeal = outfit.affixes.any { it.op is AffixOp.LifestealAdd }
        val defSummary = EquipmentStatAggregator.outfitPreviewDefenseSummary(outfit)
        val sanCfg =
            outfit.affixes.firstNotNullOfOrNull { it.op as? AffixOp.SanState }
                ?: if ("san_check_gamble" in outfit.mechanicIds) AffixOp.SanState() else null
        val formulaLines = ArrayList<String>()
        formulaLines += "• 生命加成：+${outfit.maxHp} HP（计入 CombatSession.playerMaxHp）"
        formulaLines += "• 防御摘要：$defSummary"
        if (sanCfg != null) {
            val s100 = SanStateMachine.evaluate(100.0, sanCfg)
            val hiTh = sanCfg.highThreshold.toInt()
            val evRange = "${sanCfg.highEvadeMinPct.toInt()}%~${sanCfg.highEvadeMaxPct.toInt()}%"
            val mitRange = "${sanCfg.highMitMinPct.toInt()}%~${sanCfg.highMitMaxPct.toInt()}%"
            val initStr = "闪${s100.evadePct.toInt()}%/减${s100.mitigationPct.toInt()}%"
            val lowRange = "+${sanCfg.lowDmgMinPct.toInt()}%~+${sanCfg.lowDmgMaxPct.toInt()}%"
            val madRange = "${(sanCfg.madnessMinMul * 100).toInt()}%~${(sanCfg.madnessMaxMul * 100).toInt()}%"
            formulaLines += "• SAN 状态机：高SAN(≥$hiTh) 闪避 $evRange / 减伤 $mitRange（初值100：$initStr）"
            formulaLines += "• 低SAN(1~${hiTh - 1}) 独立全伤 $lowRange；SAN=0 独立全伤 +${sanCfg.madnessBaseDmgPct.toInt()}% 并触发 $madRange 疯狂倍率"
        }
        outfit.affixes.forEach { af -> formulaLines += "• 词条【${af.label}】" }
        emit(
            CharaSkillEntry(
                id = "",
                name = outfit.name,
                subtitle = "生命+${outfit.maxHp} · $defSummary",
                levelTag = outfit.rarity,
                type = if (hasHeal) CharaSkillType.HEAL else CharaSkillType.DEFENSE,
                implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                activeStateLabel = "主套服装生效",
                fullDescription = outfit.desc.ifBlank { "${outfit.name}（生命+${outfit.maxHp} · $defSummary）" },
                triggerCondition = "装备于主套服装位（切套时触发 5 秒双服装异名快照）",
                numericFormula = formulaLines.joinToString("\n"),
                numericBadge = defSummary,
            ),
        )
    }

    loadout.starSpiritId?.let { sid ->
        GearCatalogLoader.resolveBadge(catalog, sid)?.let { spirit ->
            val formulaLines = ArrayList<String>()
            spirit.affixes.forEach { af -> formulaLines += "• 词条【${af.label}】" }
            spirit.mechanicIds.forEach { mid ->
                val meta = MechanicRegistry.describe(mid)
                formulaLines += "• 机制【${meta.title}】：${meta.summary}"
            }
            if (formulaLines.isEmpty()) formulaLines += "• 已挂载于星灵主轴唯一槽，参与构筑词条编译"
            emit(
                CharaSkillEntry(
                    id = "",
                    name = spirit.name,
                    subtitle = spirit.desc.ifEmpty { "空想星灵主轴共鸣" },
                    levelTag = "星灵",
                    type = CharaSkillType.SPECIAL,
                    implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                    activeStateLabel = "主轴激活",
                    fullDescription = spirit.desc.ifEmpty { "空想星灵主轴【${spirit.name}】" },
                    triggerCondition = "装备于星灵主轴唯一槽（全构筑仅允许 1 枚星灵主轴生效）",
                    numericFormula = formulaLines.joinToString("\n"),
                    numericBadge = "词条 ${spirit.affixes.size} 项",
                ),
            )
        }
    }

    loadout.familiarId?.let { fid ->
        GearCatalogLoader.resolveFamiliar(catalog, fid)?.let { fam ->
            val famType = classifySkillType(fam.name, fam.desc)
            val formulaLines = ArrayList<String>()
            formulaLines += "• 使魔奥义：冷却 ${fam.ultCdTicks / 10.0}s，施放施加敌方易伤 +200%（持续 10s）并击碎【强韧外壳】"
            fam.passiveAffixes.forEach { af -> formulaLines += "• 常驻被动【${af.label}】" }
            fam.mechanicIds.forEach { mid ->
                val meta = MechanicRegistry.describe(mid)
                formulaLines += "• 机制【${meta.title}】：${meta.summary}"
            }
            emit(
                CharaSkillEntry(
                    id = "",
                    name = fam.name,
                    subtitle = fam.desc.ifEmpty { "使魔协战奥义" },
                    levelTag = "使魔",
                    type = famType,
                    implStatus = CharaSkillImplStatus.ACTIVE_NUMERIC,
                    activeStateLabel = "出战中",
                    fullDescription = fam.desc.ifEmpty { "出战使魔【${fam.name}】" },
                    triggerCondition = "常驻被动全程生效；奥义在战斗中点击「★ 奥义」施放",
                    numericFormula = formulaLines.joinToString("\n"),
                    numericBadge = "被动${fam.passiveAffixes.size} · 奥义易伤+200%",
                ),
            )
        }
    }
}

private fun appendPlayerButtonSkills(
    allButtons: List<TurnButtonItem>,
    emit: (CharaSkillEntry) -> Unit,
) {
    allButtons.forEach { btn ->
        val clean = btn.label.trim().removeSurrounding("[", "]").removeSurrounding("［", "］").trim()
        if (clean in PLAYER_ABILITY_CMDS) {
            val type =
                when {
                    clean.contains("休憩") -> CharaSkillType.HEAL
                    clean.contains("出击") || clean.contains("木桩") || clean.contains("BOSS") -> CharaSkillType.ATTACK
                    clean.contains("时停") || clean.contains("时间停止") || clean.contains("催眠") -> CharaSkillType.SPECIAL
                    clean.contains("星灵") -> CharaSkillType.SPECIAL
                    else -> CharaSkillType.SUPPORT
                }
            val isStarPower = clean.contains("星灵")
            emit(
                CharaSkillEntry(
                    id = "",
                    name = clean,
                    subtitle = if (isStarPower) "蓄能进入战斗零冷却爆发：全伤×2 · 易伤+150% · 破外壳" else "点击查看说明或直接调度能力",
                    levelTag = "触发 ▸",
                    type = type,
                    actionButton = btn,
                    implStatus = if (isStarPower) CharaSkillImplStatus.ACTIVE_NUMERIC else CharaSkillImplStatus.LORE_NARRATIVE,
                    activeStateLabel = if (isStarPower) "可调度·战斗实装" else "快捷指令入口",
                    fullDescription =
                        if (isStarPower) {
                            "圣痕星灵权能·时空断裂：在大地图发动可将 TSP 充能并激活【时空断裂蓄能】，进入区域出击或 BOSS 房后首拍零冷却爆发。"
                        } else {
                            "主舞台快捷能力调度【$clean】：点击弹窗底部按钮即可直接向引擎发送对应指令。"
                        },
                    triggerCondition = "点击卡片打开详情后，点击「立即触发」执行指令",
                    numericFormula =
                        if (isStarPower) {
                            "• 战斗内释放效果（CombatSession.CastStarSpiritPower）：\n" +
                                "• 回复 +20% 最大生命，清空切套冷却，使魔奥义冷却 -5.0s\n" +
                                "• 2.0 秒内全伤阶段倍率 ×2.0，对敌方施加独立易伤 +150%\n" +
                                "• 立即击碎敌方【强韧外壳】；佩戴伦道夫·卡特时额外恢复 +20 SAN"
                        } else {
                            "系统交互/场景调度指令，本身不直接附带常驻伤害管线乘区。"
                        },
                    numericBadge = if (isStarPower) "全伤×2 · 易伤+150%" else null,
                ),
            )
        }
    }
}

private fun appendTargetLiveSkills(
    targetCard: EraTargetCard?,
    emit: (CharaSkillEntry) -> Unit,
) {
    if (targetCard == null) return
    targetCard.battle?.let { rating ->
        emit(
            CharaSkillEntry(
                id = "",
                name = "战斗能力",
                subtitle = "综合战斗评级 $rating",
                levelTag = rating,
                type = CharaSkillType.ATTACK,
                implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                activeStateLabel = "实时评级",
                fullDescription = "当前目标角色的综合战斗能力评级为 $rating。",
                triggerCondition = "ERB 角色战斗能力综合换算",
                numericFormula = "角色综合评级展示值（非直接伤害乘区）。",
            ),
        )
    }
    targetCard.palams.take(MAX_TALENT_FALLBACK).forEach { (palamName, lv) ->
        emit(
            CharaSkillEntry(
                id = "",
                name = palamName,
                subtitle = "当前状态等级 Lv.$lv",
                levelTag = "Lv.$lv",
                type = classifySkillType(palamName, ""),
                implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                activeStateLabel = "互动状态",
                fullDescription = "当前互动状态【$palamName】等级 Lv.$lv。",
                triggerCondition = "日常互动实时状态",
                numericFormula = "ERB 日常互动参数，不参与战斗伤害管线计算。",
            ),
        )
    }
    targetCard.marks.take(MAX_TALENT_FALLBACK).forEach { mark ->
        emit(
            CharaSkillEntry(
                id = "",
                name = mark.substringBefore(':'),
                subtitle = mark,
                levelTag = "刻印",
                type = CharaSkillType.SPECIAL,
                implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
                activeStateLabel = "角色刻印",
                fullDescription = "角色持有刻印：$mark。",
                triggerCondition = "剧情与互动事件记录",
                numericFormula = "ERB 角色刻印记录，不直接提供伤害管线乘区。",
            ),
        )
    }
}

private fun buildGearSlots(
    isPlayer: Boolean,
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    clothesSummary: String?,
): List<CharaGearSlotSummary> {
    val weaponSlot = buildWeaponSlotSummary(catalog, loadout)
    val outfitSlot = buildOutfitSlotSummary(isPlayer, catalog, loadout, clothesSummary)
    val badgeSlot = buildBadgeSlotSummary(catalog, loadout)
    val familiarSlot = buildFamiliarSlotSummary(catalog, loadout)
    return listOf(weaponSlot, outfitSlot, badgeSlot, familiarSlot)
}

private fun buildWeaponSlotSummary(
    catalog: GearCatalog?,
    loadout: LoadoutState?,
): CharaGearSlotSummary {
    val mainIds = loadout?.mainSet?.weaponIds.orEmpty().filterNotNull()
    val subCount = loadout?.subSet?.weaponIds.orEmpty().count { !it.isNullOrBlank() }
    val resolvedNames = mainIds.map { id -> catalog?.weapons?.get(id)?.name ?: id }
    val primaryWep = mainIds.firstOrNull()?.let { catalog?.weapons?.get(it) }
    val detail =
        when {
            resolvedNames.size > 1 -> resolvedNames.drop(1).joinToString(" · ")
            primaryWep != null -> "${primaryWep.weaponClass.cnName} · ${primaryWep.element.cnName}"
            else -> "主备双套 3+3 武器位 · 点击配装"
        }
    val countText =
        when {
            mainIds.isNotEmpty() && subCount > 0 -> "${mainIds.size}/3 +备$subCount"
            mainIds.isNotEmpty() -> "${mainIds.size}/3"
            else -> "0/3"
        }
    return CharaGearSlotSummary(
        category = GearSlotCategory.WEAPON,
        slotTitle = "武器槽",
        symbol = "⚔",
        primaryName = resolvedNames.firstOrNull() ?: "未配置武器",
        detailText = detail,
        rarityTag = primaryWep?.rarity,
        countBadge = countText,
        equipped = mainIds.isNotEmpty(),
        equippedItemId = mainIds.firstOrNull(),
        equippedLocationLabel = if (mainIds.isNotEmpty()) "主套·1号位" else null,
    )
}

private fun buildOutfitSlotSummary(
    isPlayer: Boolean,
    catalog: GearCatalog?,
    loadout: LoadoutState?,
    clothesSummary: String?,
): CharaGearSlotSummary {
    val outfitId = loadout?.mainSet?.outfitId
    val outfitDef = outfitId?.let { GearCatalogLoader.resolveOutfit(catalog, it) }
    if (outfitDef != null) {
        val defSummary = EquipmentStatAggregator.outfitPreviewDefenseSummary(outfitDef)
        return CharaGearSlotSummary(
            category = GearSlotCategory.OUTFIT,
            slotTitle = "服装槽",
            symbol = "🛡",
            primaryName = outfitDef.name,
            detailText = "HP ${outfitDef.maxHp} · $defSummary",
            rarityTag = outfitDef.rarity,
            countBadge = if (!loadout.subSet.outfitId.isNullOrBlank()) "双套" else "主套",
            equipped = true,
            equippedItemId = outfitDef.id,
            equippedLocationLabel = "主套服装",
        )
    }
    if (!outfitId.isNullOrBlank()) {
        return CharaGearSlotSummary(
            category = GearSlotCategory.OUTFIT,
            slotTitle = "服装槽",
            symbol = "🛡",
            primaryName = outfitId,
            detailText = "当前装备服装 · 点击调整配装",
            equipped = true,
            equippedItemId = outfitId,
            equippedLocationLabel = "主套服装",
        )
    }
    val fallbackClothes = clothesSummary?.takeIf { it.isNotBlank() }
    return CharaGearSlotSummary(
        category = GearSlotCategory.OUTFIT,
        slotTitle = "服装槽",
        symbol = "🛡",
        primaryName = fallbackClothes?.substringBefore(" / ") ?: "未配置服装",
        detailText =
            if (fallbackClothes != null) {
                fallbackClothes
            } else if (isPlayer) {
                "主备 1+1 服装位 · 点击配装"
            } else {
                "常规衣装 · 点击打开配装"
            },
        equipped = fallbackClothes != null,
    )
}

private fun buildBadgeSlotSummary(
    catalog: GearCatalog?,
    loadout: LoadoutState?,
): CharaGearSlotSummary {
    val starId = loadout?.starSpiritId
    val starName = starId?.let { catalog?.badges?.get(it)?.name ?: it }
    val activeIds = loadout?.activeBadgeIds.orEmpty()
    val badgeNames = activeIds.map { id -> catalog?.badges?.get(id)?.name ?: id }
    val totalCount = activeIds.size + if (starId != null) 1 else 0
    val primary = starName ?: badgeNames.firstOrNull() ?: "未激活徽章"
    val detail =
        when {
            starName != null && badgeNames.isNotEmpty() ->
                "星灵主轴 + ${badgeNames.take(MAX_BADGE_NAMES_SHOWN).joinToString(" · ")}"
            badgeNames.size > 1 -> badgeNames.drop(1).take(MAX_BADGE_NAMES_SHOWN).joinToString(" · ")
            starName != null -> "核心主轴已激活"
            else -> "徽章共鸣槽位 · 点击配装"
        }
    val primaryId = starId ?: activeIds.firstOrNull()
    return CharaGearSlotSummary(
        category = if (starId != null) GearSlotCategory.STAR_SPIRIT else GearSlotCategory.BADGE,
        slotTitle = "徽章槽",
        symbol = "✦",
        primaryName = primary,
        detailText = detail,
        rarityTag = if (starName != null) "星灵" else null,
        countBadge = if (totalCount > 0) "共鸣 $totalCount" else "空槽",
        equipped = totalCount > 0,
        equippedItemId = primaryId,
        equippedLocationLabel =
            when {
                starId != null -> "星灵主轴 (STAR)"
                activeIds.isNotEmpty() -> "徽章共鸣池"
                else -> null
            },
    )
}

private fun buildFamiliarSlotSummary(
    catalog: GearCatalog?,
    loadout: LoadoutState?,
): CharaGearSlotSummary {
    val famId = loadout?.familiarId
    val famDef = famId?.let { catalog?.familiars?.get(it) }
    if (famDef != null) {
        return CharaGearSlotSummary(
            category = GearSlotCategory.FAMILIAR,
            slotTitle = "使魔槽",
            symbol = "◈",
            primaryName = famDef.name,
            detailText = "${famDef.element.cnName}系使魔 · 奥义协战",
            rarityTag = famDef.rarity,
            countBadge = "出战中",
            equipped = true,
            equippedItemId = famDef.id,
            equippedLocationLabel = "出战使魔位",
        )
    }
    return CharaGearSlotSummary(
        category = GearSlotCategory.FAMILIAR,
        slotTitle = "使魔槽",
        symbol = "◈",
        primaryName = famId ?: "未配置使魔",
        detailText = if (famId != null) "使魔协战就绪 · 点击调整" else "1 使魔协战位 · 点击配装",
        equipped = !famId.isNullOrBlank(),
        equippedItemId = famId,
        equippedLocationLabel = if (!famId.isNullOrBlank()) "出战使魔位" else null,
    )
}

/** 统一世界 ID 到中文展示名映射（支持 catalog.worlds 动态兜底，避免硬编码九世界）。 */
internal fun formatEraWorldDisplayName(
    worldId: String,
    catalog: GearCatalog? = null,
): String {
    val clean = worldId.trim().lowercase(Locale.ROOT)
    return when (clean) {
        "ggz" -> "崩坏学园2"
        "aola" -> "奥拉星手游"
        "aola_web" -> "奥拉星页游"
        "date_a_live" -> "约会大作战"
        "campione" -> "弑神者"
        "mondaiji" -> "箱庭世界"
        "touhou" -> "东方幻想乡"
        "fgo" -> "Fate·型月"
        "hsr" -> "星穹铁道"
        "black_souls" -> "BLACK SOULS"
        "genshin" -> "原神"
        "dragon_raja" -> "龙族"
        else -> catalog?.worlds?.get(clean)?.name?.takeIf { it.isNotBlank() } ?: worldId
    }
}

/** 超大百分比安全格式化：避免 Double.toInt() 溢出为 2147483647。 */
internal fun formatBigPctText(value: Double): String {
    if (value.isNaN() || value == 0.0) return "0"
    if (value.isInfinite()) return "∞"
    val absVal = abs(value)
    return if (absVal >= 10_000.0) {
        BigSci.of(value).formatCn(1)
    } else {
        val rounded = round(value)
        if (abs(value - rounded) < 1e-6) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
        }
    }
}

/** 合并 CSV 静态 ABL 与 @MBSTAT 实时 ABL（实时帧优先，无帧时回退 CSV）。 */
internal fun mergeEffectiveAblMap(
    csvMeta: CharaCsvMeta?,
    liveAbl: Map<String, Int>,
): Map<String, Int> {
    if (liveAbl.isEmpty()) return csvMeta?.abilities?.toMap().orEmpty()
    val merged = LinkedHashMap<String, Int>()
    csvMeta?.abilities?.forEach { (k, v) -> merged[k] = v }
    liveAbl.forEach { (k, v) -> merged[k] = v }
    return merged
}

/** 遍历 catalog.progressionByWorld 的全部世界轨道，确保所有角色的能力页均覆盖全部世界体系卡。 */
private fun appendAllWorldProgressionSkills(
    effectiveAblMap: Map<String, Int>,
    catalog: GearCatalog?,
    emit: (CharaSkillEntry) -> Unit,
) {
    val byWorld = catalog?.progressionByWorld ?: return
    for ((worldId, tiers) in byWorld) {
        val grouped = tiers.groupBy { it.trackAbl }
        for ((trackAbl, trackTiers) in grouped) {
            val lv = effectiveAblMap[trackAbl] ?: 0
            if (lv > 0) {
                emit(buildCsvAbilityEntry(trackAbl, lv, catalog))
            } else {
                emit(buildUntrainedProgressionEntry(worldId, trackAbl, trackTiers, catalog))
            }
        }
    }
}

private fun buildUntrainedProgressionEntry(
    worldId: String,
    trackAbl: String,
    trackTiers: List<ProgressionTierDef>,
    catalog: GearCatalog?,
): CharaSkillEntry {
    val worldLabel = formatEraWorldDisplayName(worldId, catalog)
    val firstTier = trackTiers.minByOrNull { it.stage }
    val maxTier = trackTiers.maxByOrNull { it.stage }
    val maxStage = maxTier?.stage ?: 1
    val systemName = firstTier?.systemName?.ifBlank { null } ?: worldLabel
    val maxSysDmg = formatBigPctText(maxTier?.sysDmgMulPct ?: 0.0)
    val descHint = maxTier?.desc?.ifBlank { null } ?: "$systemName 跨世界养成轨道"
    return CharaSkillEntry(
        id = "",
        name = trackAbl,
        subtitle = "$worldLabel · $systemName · 0/$maxStage · 未修炼",
        levelTag = "0/$maxStage",
        type = classifySkillType(trackAbl, descHint),
        implStatus = CharaSkillImplStatus.LORE_NARRATIVE,
        activeStateLabel = "未修炼",
        fullDescription = "$worldLabel【$systemName】跨世界体系轨道（当前 0/$maxStage · 未修炼）。满阶效果：$descHint。",
        triggerCondition = "前往 [412] 道具培育台使用对应世界道具即可跨界修习",
        numericFormula =
            "• 所属世界：$worldLabel\n" +
                "• 所属体系：$systemName（共 $maxStage 阶）\n" +
                "• 满阶独立增伤：+$maxSysDmg%（跨世界体系间独立连乘）",
        numericBadge = "0/$maxStage · 未修炼",
    )
}

/** 从 catalog.progressionByWorld 动态构建全世界跨界养成体系摘要（未修炼时保留展示「未修炼」）。 */
internal fun buildWorldProgressions(
    csvMeta: CharaCsvMeta?,
    catalog: GearCatalog?,
    liveAbl: Map<String, Int> = emptyMap(),
): List<CharaWorldProgressionSummary> {
    val byWorld = catalog?.progressionByWorld ?: return emptyList()
    if (byWorld.isEmpty()) return emptyList()
    val ablMap = mergeEffectiveAblMap(csvMeta, liveAbl)
    return byWorld.entries.map { (worldId, tiers) ->
        val grouped = tiers.groupBy { it.trackAbl }
        var activeTracks = 0
        var worldSysPct = BigSci.ZERO
        val details = ArrayList<String>(grouped.size)
        for ((trackAbl, trackTiers) in grouped) {
            val lv = ablMap[trackAbl] ?: 0
            val maxStage = trackTiers.maxOfOrNull { it.stage } ?: 1
            if (lv > 0) {
                activeTracks += 1
                val activeTier = trackTiers.filter { it.stage <= lv }.maxByOrNull { it.stage }
                if (activeTier != null && activeTier.sysDmgMulPct > 0.0) {
                    worldSysPct += BigSci.of(activeTier.sysDmgMulPct)
                }
            }
            details += "$trackAbl $lv/$maxStage"
        }
        val trained = activeTracks > 0 || worldSysPct.isPositive
        val mulText =
            if (!trained) {
                "未修炼"
            } else if (worldSysPct.isPositive) {
                "×${(BigSci.ONE + worldSysPct / 100.0).formatCn(1)}"
            } else {
                "已启蒙"
            }
        CharaWorldProgressionSummary(
            worldId = worldId,
            worldDisplayName = formatEraWorldDisplayName(worldId, catalog),
            systemName = tiers.firstOrNull()?.systemName?.ifBlank { null } ?: formatEraWorldDisplayName(worldId, catalog),
            activeTrackCount = activeTracks,
            totalTrackCount = grouped.size,
            multiplierText = mulText,
            isTrained = trained,
            trackDetails = details,
        )
    }
}
