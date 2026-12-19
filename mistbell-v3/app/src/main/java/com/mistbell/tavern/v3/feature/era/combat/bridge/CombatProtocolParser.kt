@file:Suppress(
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "FunctionOnlyReturningConstant",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.combat.bridge

import com.mistbell.tavern.v3.feature.era.combat.data.GearCatalogLoader
import com.mistbell.tavern.v3.feature.era.combat.engine.AchievementBonus
import com.mistbell.tavern.v3.feature.era.combat.engine.AolaUnitStats
import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.math.ScaleBenchmarks
import com.mistbell.tavern.v3.feature.era.combat.model.GearSetSlots
import com.mistbell.tavern.v3.feature.era.combat.model.LoadoutState
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import java.util.concurrent.ConcurrentHashMap

/** 战备与 BOSS 房战前共享的实时上下文元信息（兼容缺省，全部字段可选）。 */
data class LoadoutSnapshotMeta(
    val companionIds: Set<Int> = emptySet(),
    val marriedCount: Int = 0,
    val selfConvergence: Boolean = false,
    val collapseFormActive: Boolean = false,
    val worldId: String? = null,
    val convergedWorlds: Set<String> = emptySet(),
    val achievementBonus: AchievementBonus = AchievementBonus.NONE,
    val baseHp: Int = 0,
    val ablLevels: Map<String, Int> = emptyMap(),
    val divinityLv: Int = 0,
)

data class LoadoutProtocolRequest(
    val ownedWeapons: List<String>,
    val ownedOutfits: List<String>,
    val ownedBadges: List<String>,
    val ownedFamiliars: List<String>,
    val loadout: LoadoutState,
    val meta: LoadoutSnapshotMeta = LoadoutSnapshotMeta(),
)

/** 待从 ERB 四类拥有列表中同步移除的失效装备 ID 集合。 */
data class LoadoutRemovedOwned(
    val weapons: List<String> = emptyList(),
    val outfits: List<String> = emptyList(),
    val badges: List<String> = emptyList(),
    val familiars: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = weapons.isEmpty() && outfits.isEmpty() && badges.isEmpty() && familiars.isEmpty()
}

data class CombatProtocolRequest(
    // "BATTLE" or "DUMMY"
    val mode: String,
    val enemyId: String,
    val worldId: String,
    val planeMitLv: Int,
    val companionIds: Set<Int>,
    val loadout: LoadoutState,
    val achievementBonus: AchievementBonus = AchievementBonus.NONE,
    /** 已结婚配偶人数（来自 @MBCOMBAT|BEGIN 的可选字段 MARRIED=N，缺省 0） */
    val marriedCount: Int = 0,
    /** 主界面充能状态与 TSP（来自 @MBCOMBAT|BEGIN 可选字段 TSP / STAR_BUFF） */
    val tsp: Int = 1000,
    val starPowerPrecharged: Boolean = false,
    /** 跨世界养成进度与神性快照（来自 @MBCOMBAT|UNIT，缺省 null 兼容旧协议） */
    val unitStats: AolaUnitStats? = null,
    /** 已习得型月五大法数量（来自 @MBCOMBAT|UNIT 可选字段 MAGICS=N） */
    val learnedMagicsCount: Int = 0,
    /** 【时空收束】觉醒状态与已收束世界集合（来自 @MBCOMBAT|UNIT 可选字段） */
    val selfConvergence: Boolean = false,
    val convergedWorlds: Set<String> = emptySet(),
    val initialCollapseForm: Boolean = false,
    val baseHp: Int = 0,
)

/**
 * 复刻 Mistbell 原生 @MBMAP 协议模式，零入侵接入 @MBLOADOUT 与 @MBCOMBAT。
 * - ERB 发出协议帧后进入 INPUTS
 * - Kotlin 解析后弹出原生 Compose 战备/战斗界面，结束时调用 encode* 生成回传串交给 TurnWireCommand.input()
 */
object CombatProtocolParser {
    private const val MAX_PROTOCOL_SCAN_LINES = 1000
    private const val WEAPON_SLOT_COUNT = 3
    private const val MAX_DIVINITY_LV = 5
    private const val DEFAULT_TSP = 1000
    private const val LOADOUT_PREFIX = "@MBLOADOUT|"
    private const val COMBAT_PREFIX = "@MBCOMBAT|"
    private const val STAT_PREFIX = "@MBSTAT|"
    private val liveStatCache = ConcurrentHashMap<Int, Map<String, Int>>()
    private val SINGLE_LINE_WRAP_ASCII = Regex("""^[A-Za-z0-9_.,|:=+\-/\s]+$""")

    /** 拼接单条非 BEGIN..END 协议行（如 SNAPSHOT / META / BEGIN 头行）后紧跟的 Emuera 自动折行续行。 */
    private fun stitchWrappedLine(
        tail: List<TurnDisplayLine>,
        startIdx: Int,
    ): Pair<String, Int> {
        val sb = StringBuilder(rawLine(tail[startIdx]))
        var idx = startIdx
        while (idx + 1 < tail.size) {
            val nextLine = tail[idx + 1]
            val nextTrimmed = rawLine(nextLine)
            if (nextTrimmed.isEmpty() || nextTrimmed.startsWith("@")) break
            if (nextLine.entries.any { it.button != null }) break
            val looksWrapped =
                SINGLE_LINE_WRAP_ASCII.matches(nextTrimmed) &&
                    nextTrimmed.any { it in "|=,_:" }
            if (!looksWrapped) break
            sb.append(rawLineUntrimmed(nextLine).replace("\r", "").replace("\n", ""))
            idx++
        }
        return sb.toString() to idx
    }

    private fun rawLine(line: TurnDisplayLine): String =
        line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()

    private fun rawLineUntrimmed(line: TurnDisplayLine): String =
        line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }

    internal fun hasActiveLoadoutProtocol(lines: List<TurnDisplayLine>): Boolean =
        hasActivePrefix(lines, "@MBLOADOUT|BEGIN", "@MBLOADOUT|EXIT|")

    internal fun hasActiveCombatProtocol(lines: List<TurnDisplayLine>): Boolean =
        hasActivePrefix(lines, "@MBCOMBAT|BEGIN", "@MBCOMBAT|EXIT|")

    private fun hasActivePrefix(
        lines: List<TurnDisplayLine>,
        beginPrefix: String,
        exitPrefix: String,
    ): Boolean {
        val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
        val beginIdx = tail.indexOfLast { rawLine(it).startsWith(beginPrefix) }
        if (beginIdx < 0) return false
        var active = true
        for (i in (beginIdx + 1) until tail.size) {
            val t = rawLine(tail[i])
            if (t.startsWith(exitPrefix) || t.contains("Act_COM", ignoreCase = true)) {
                active = false
                break
            }
        }
        return active
    }

    /**
     * 合并被 Emuera 控制台按列宽自动折行的协议续行，确保单条长协议记录不被拦腰截断（如 ggz_4640 断成 ggz_46）。
     */
    private fun collectLogicalRecords(
        tail: List<TurnDisplayLine>,
        beginIdx: Int,
        prefix: String,
        endMarker: String,
    ): List<String> {
        val records = ArrayList<String>()
        for (i in (beginIdx + 1) until tail.size) {
            val trimmed = rawLine(tail[i])
            if (trimmed == endMarker) break
            if (trimmed.startsWith(prefix)) {
                records += trimmed
            } else if (records.isNotEmpty() && trimmed.isNotEmpty()) {
                val continuation = rawLineUntrimmed(tail[i]).replace("\r", "").replace("\n", "")
                records[records.lastIndex] = records.last() + continuation
            }
        }
        return records
    }

    internal fun parseLoadoutRequest(lines: List<TurnDisplayLine>): LoadoutProtocolRequest? {
        if (!hasActiveLoadoutProtocol(lines)) return null
        val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
        val beginIdx = tail.indexOfLast { rawLine(it).startsWith("@MBLOADOUT|BEGIN") }
        if (beginIdx < 0) return null

        val ownedWep = LinkedHashSet<String>()
        val ownedOut = LinkedHashSet<String>()
        val ownedBdg = LinkedHashSet<String>()
        val ownedFam = LinkedHashSet<String>()
        val equipKv = LinkedHashMap<String, String>()
        val equipBadges = LinkedHashSet<String>()
        var meta = LoadoutSnapshotMeta()

        for (record in collectLogicalRecords(tail, beginIdx, LOADOUT_PREFIX, "@MBLOADOUT|END")) {
            val parts = record.split('|')
            when (parts.getOrNull(1)) {
                "OWNED_WEP" -> ownedWep += splitNormalizedCsv(parts.getOrNull(2))
                "OWNED_OUTFIT" -> ownedOut += splitNormalizedCsv(parts.getOrNull(2))
                "OWNED_BADGE" -> ownedBdg += splitNormalizedCsv(parts.getOrNull(2))
                "OWNED_FAM" -> ownedFam += splitNormalizedCsv(parts.getOrNull(2))
                "EQUIP" -> mergeEquipTokens(parts.drop(2), equipKv, equipBadges)
                "META" -> meta = mergeLoadoutMeta(meta, parts.drop(2))
            }
        }
        meta = attachLiveAbls(meta, lines)
        return LoadoutProtocolRequest(
            ownedWeapons = ownedWep.toList(),
            ownedOutfits = ownedOut.toList(),
            ownedBadges = ownedBdg.toList(),
            ownedFamiliars = ownedFam.toList(),
            loadout = buildLoadoutFromKv(equipKv, equipBadges),
            meta = meta,
        )
    }

    /** 从历史输出行中提取最新被动的 `@MBLOADOUT|SNAPSHOT` 与 `@MBLOADOUT|META`（不触发配装弹窗）。 */
    internal fun parseLatestLoadoutSnapshotAndMeta(lines: List<TurnDisplayLine>): Pair<LoadoutState?, LoadoutSnapshotMeta> {
        val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
        val equipKv = LinkedHashMap<String, String>()
        val equipBadges = LinkedHashSet<String>()
        var hasEquip = false
        var meta = LoadoutSnapshotMeta()

        val lastSnapIdx =
            tail.indexOfLast {
                val t = rawLine(it)
                t.startsWith("@MBLOADOUT|SNAPSHOT|") && t.contains("M_OUT=")
            }
        if (lastSnapIdx >= 0) {
            var i = lastSnapIdx
            var scanning = true
            while (i < tail.size && scanning) {
                val t = rawLine(tail[i])
                when {
                    t.startsWith("@MBLOADOUT|SNAPSHOT|") -> {
                        val (full, endIdx) = stitchWrappedLine(tail, i)
                        mergeEquipTokens(full.split('|').drop(2), equipKv, equipBadges)
                        hasEquip = true
                        i = endIdx
                    }
                    t.startsWith("@MBLOADOUT|META|") -> {
                        val (full, endIdx) = stitchWrappedLine(tail, i)
                        meta = mergeLoadoutMeta(meta, full.split('|').drop(2))
                        i = endIdx
                    }
                    t.startsWith("@") -> scanning = false
                }
                i++
            }
        }
        val lastMetaIdx = tail.indexOfLast { rawLine(it).startsWith("@MBLOADOUT|META|") }
        if (lastMetaIdx >= 0) {
            // 向上回溯找到本批次连续 @MBLOADOUT|META| 的第一行（跳过中间可能的折行续行）
            var startMetaIdx = lastMetaIdx
            var cursor = lastMetaIdx - 1
            while (cursor >= 0) {
                val t = rawLine(tail[cursor])
                when {
                    t.startsWith("@MBLOADOUT|META|") -> {
                        startMetaIdx = cursor
                        cursor--
                    }
                    t.isNotEmpty() && !t.startsWith("@") &&
                        tail[cursor].entries.none { it.button != null } &&
                        SINGLE_LINE_WRAP_ASCII.matches(t) && t.any { it in "|=,_:" } -> cursor--
                    else -> break
                }
            }
            var mergedMeta = LoadoutSnapshotMeta()
            var j = startMetaIdx
            while (j <= lastMetaIdx) {
                if (rawLine(tail[j]).startsWith("@MBLOADOUT|META|")) {
                    val (full, endIdx) = stitchWrappedLine(tail, j)
                    mergedMeta = mergeLoadoutMeta(mergedMeta, full.split('|').drop(2))
                    j = endIdx
                }
                j++
            }
            meta = mergedMeta
        }
        val loadout = if (hasEquip) buildLoadoutFromKv(equipKv, equipBadges) else null
        return loadout to attachLiveAbls(meta, lines)
    }

    /**
     * 解析并缓存所有完整的 `@MBSTAT|BEGIN` ... `@MBSTAT|END` 实时角色 ABL 协议帧。
     * 返回当前已缓存的「角色番号 -> ABL 映射」快照；无帧时对应角色不在 map 中（由调用方回退 CSV）。
     */
    internal fun parseLiveStatFrames(lines: List<TurnDisplayLine>): Map<Int, Map<String, Int>> {
        val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
        var i = 0
        while (i < tail.size) {
            if (rawLine(tail[i]) == "@MBSTAT|BEGIN") {
                val frame = parseSingleStatFrame(tail, i)
                if (frame != null) {
                    val (charaNo, ablMap, endIdx) = frame
                    liveStatCache[charaNo] = ablMap
                    i = endIdx + 1
                    continue
                }
            }
            i++
        }
        return liveStatCache.toMap()
    }

    /** 获取指定角色番号的最新实时 ABL 映射（同步扫描近期输出并更新缓存，无帧时返回空表）。 */
    internal fun liveAblForChara(
        charaNo: Int?,
        lines: List<TurnDisplayLine>,
    ): Map<String, Int> {
        if (charaNo == null) return emptyMap()
        parseLiveStatFrames(lines)
        return liveStatCache[charaNo].orEmpty()
    }

    /** 清空实时 ABL 缓存（供单元测试或会话重置使用）。 */
    internal fun clearLiveStatCache() {
        liveStatCache.clear()
    }

    private fun parseSingleStatFrame(
        tail: List<TurnDisplayLine>,
        beginIdx: Int,
    ): Triple<Int, Map<String, Int>, Int>? {
        var endIdx = -1
        for (j in (beginIdx + 1) until tail.size) {
            if (rawLine(tail[j]) == "@MBSTAT|END") {
                endIdx = j
                break
            }
        }
        if (endIdx < 0) return null
        val records = collectLogicalRecords(tail, beginIdx, STAT_PREFIX, "@MBSTAT|END")
        var charaNo: Int? = null
        val ablMap = LinkedHashMap<String, Int>()
        for (record in records) {
            val parts = record.split('|')
            when (parts.getOrNull(1)) {
                "CHARA" -> charaNo = parts.getOrNull(2)?.trim()?.toIntOrNull()
                "ABL" -> mergeStatAblTokens(parts.drop(2), ablMap)
            }
        }
        val resolvedNo = charaNo ?: return null
        return Triple(resolvedNo, ablMap, endIdx)
    }

    private fun mergeStatAblTokens(
        tokens: List<String>,
        target: MutableMap<String, Int>,
    ) {
        for ((k, v) in parseKv(tokens)) {
            val parsed = v.toIntOrNull()
            if (k.isNotEmpty() && parsed != null) {
                target[k] = parsed
            }
        }
    }

    private fun mergeLoadoutMeta(
        prev: LoadoutSnapshotMeta,
        tokens: List<String>,
    ): LoadoutSnapshotMeta {
        val kv = parseKv(tokens)
        val extraCompanions = splitCsv(kv["COMPANIONS"]).mapNotNull { it.toIntOrNull() }.toSet()
        val extraConverged =
            splitCsv(kv["CONVERGED"])
                .map { com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(it) }
                .filter { it.isNotEmpty() }
                .toSet()
        val nextAch =
            AchievementBonus(
                allDmgPct = kv["ALL_DMG_PCT"]?.toDoubleOrNull() ?: prev.achievementBonus.allDmgPct,
                critDmgPct = kv["CRIT_DMG_PCT"]?.toDoubleOrNull() ?: prev.achievementBonus.critDmgPct,
                indMulPct = kv["IND_MUL_PCT"]?.toDoubleOrNull() ?: prev.achievementBonus.indMulPct,
            )
        return prev.copy(
            companionIds = prev.companionIds + extraCompanions,
            marriedCount = kv["MARRIED"]?.toIntOrNull()?.coerceAtLeast(0) ?: prev.marriedCount,
            selfConvergence = kv["SELF_CONV"]?.toIntOrNull()?.let { it > 0 } ?: prev.selfConvergence,
            collapseFormActive = kv["FORM"]?.toIntOrNull()?.let { it > 0 } ?: prev.collapseFormActive,
            worldId =
                kv["WORLD"]?.takeIf { it.isNotBlank() }?.let {
                    com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(it)
                } ?: prev.worldId,
            convergedWorlds = prev.convergedWorlds + extraConverged,
            achievementBonus = nextAch,
            baseHp = kv["BASE_HP"]?.toIntOrNull()?.coerceAtLeast(0) ?: prev.baseHp,
        )
    }

    private fun attachLiveAbls(
        meta: LoadoutSnapshotMeta,
        lines: List<TurnDisplayLine>,
    ): LoadoutSnapshotMeta {
        parseLiveStatFrames(lines)
        val liveAbls = liveStatCache[0].orEmpty().filterValues { it > 0 }
        if (liveAbls.isEmpty()) return meta
        val divLv = maxOf(meta.divinityLv, liveAbls["神性等级"] ?: 0).coerceIn(0, MAX_DIVINITY_LV)
        return meta.copy(ablLevels = liveAbls, divinityLv = divLv)
    }

    internal fun parseCombatRequest(lines: List<TurnDisplayLine>): CombatProtocolRequest? {
        if (!hasActiveCombatProtocol(lines)) return null
        val tail = lines.takeLast(MAX_PROTOCOL_SCAN_LINES)
        val beginIdx = tail.indexOfLast { rawLine(it).startsWith("@MBCOMBAT|BEGIN") }
        if (beginIdx < 0) return null

        // 拼接可能折行的 @MBCOMBAT|BEGIN 头行，同时刷新 @MBSTAT 实时缓存
        val (fullBegin, beginEndIdx) = stitchWrappedLine(tail, beginIdx)
        val headerKv = parseKv(fullBegin.split('|').drop(2))
        val worldId =
            com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(
                headerKv["WORLD"] ?: "ggz",
            ).ifEmpty { "ggz" }

        val parsedBody =
            parseCombatBody(
                collectLogicalRecords(tail, beginEndIdx, COMBAT_PREFIX, "@MBCOMBAT|END"),
                worldId,
            )

        // 若 @MBCOMBAT|UNIT 未传 ABLS 或只传了部分字段，用最近 @MBSTAT|CHARA|0 实时 ABL 兜底补齐
        parseLiveStatFrames(lines)
        val livePlayerAbls = liveStatCache[0].orEmpty()
        val latestMeta = parseLatestLoadoutSnapshotAndMeta(lines).second
        val mergedUnit = mergeFallbackUnitStats(parsedBody.unitStats, livePlayerAbls, latestMeta, worldId)
        val resolvedBaseHp =
            maxOf(
                headerKv["BASE_HP"]?.toIntOrNull() ?: 0,
                parsedBody.baseHp,
                latestMeta.baseHp,
            ).coerceAtLeast(0)
        val companions =
            splitCsv(headerKv["COMPANIONS"]).mapNotNull { it.toIntOrNull() }.toSet() +
                parsedBody.unitCompanions

        return CombatProtocolRequest(
            mode = headerKv["MODE"] ?: "BATTLE",
            enemyId = headerKv["ENEMY"] ?: "dummy_std",
            worldId = worldId,
            planeMitLv = headerKv["MIT_LV"]?.toIntOrNull() ?: 0,
            companionIds = companions,
            loadout = buildLoadoutFromKv(parsedBody.equipKv, parsedBody.equipBadges),
            achievementBonus = parsedBody.achievementBonus,
            marriedCount = (headerKv["MARRIED"]?.toIntOrNull() ?: 0).coerceAtLeast(0),
            tsp = (headerKv["TSP"]?.toIntOrNull() ?: DEFAULT_TSP).coerceAtLeast(0),
            starPowerPrecharged = (headerKv["STAR_BUFF"]?.toIntOrNull() ?: 0) > 0,
            unitStats = mergedUnit,
            learnedMagicsCount = parsedBody.learnedMagicsCount,
            selfConvergence = mergedUnit?.selfConvergence ?: latestMeta.selfConvergence,
            convergedWorlds = mergedUnit?.convergedWorlds.orEmpty(),
            initialCollapseForm = (mergedUnit?.activeFormIndex ?: 0) > 0,
            baseHp = resolvedBaseHp,
        )
    }

    private fun mergeFallbackUnitStats(
        parsedUnit: AolaUnitStats?,
        livePlayerAbls: Map<String, Int>,
        latestMeta: LoadoutSnapshotMeta,
        worldId: String,
    ): AolaUnitStats? {
        val mergedAbls = LinkedHashMap<String, Int>()
        // 先填 @MBSTAT 缓存，再由本场 @MBCOMBAT|UNIT 显式值覆盖（保证最新值优先且不漏项）
        livePlayerAbls.forEach { (k, v) -> if (v > 0) mergedAbls[k] = v }
        parsedUnit?.ablLevels?.forEach { (k, v) -> if (v > 0) mergedAbls[k] = v }

        val divLv =
            maxOf(
                parsedUnit?.divinityLv ?: 0,
                mergedAbls["神性等级"] ?: 0,
            ).coerceIn(0, MAX_DIVINITY_LV)
        val converged =
            (parsedUnit?.convergedWorlds.orEmpty() + latestMeta.convergedWorlds)
                .map { com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(it) }
                .filter { it.isNotEmpty() }
                .toSet()
        val selfConv = (parsedUnit?.selfConvergence == true) || latestMeta.selfConvergence
        val formIdx = parsedUnit?.activeFormIndex ?: if (latestMeta.collapseFormActive) 1 else 0

        if (parsedUnit == null && mergedAbls.isEmpty() && divLv == 0 && !selfConv && converged.isEmpty()) {
            return null
        }
        return (parsedUnit ?: AolaUnitStats(name = "观测者", originWorld = worldId)).copy(
            originWorld =
                com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(
                    parsedUnit?.originWorld ?: worldId,
                ).ifEmpty { worldId },
            divinityLv = divLv,
            ablLevels = mergedAbls,
            selfConvergence = selfConv,
            convergedWorlds = converged,
            activeFormIndex = formIdx,
        )
    }

    private data class ParsedCombatBody(
        val equipKv: Map<String, String>,
        val equipBadges: Set<String>,
        val achievementBonus: AchievementBonus,
        val unitStats: AolaUnitStats?,
        val learnedMagicsCount: Int,
        val baseHp: Int,
        val unitCompanions: Set<Int>,
    )

    private fun parseCombatBody(
        records: List<String>,
        worldId: String,
    ): ParsedCombatBody {
        val equipKv = LinkedHashMap<String, String>()
        val equipBadges = LinkedHashSet<String>()
        var achievementBonus = AchievementBonus.NONE
        var unitStats: AolaUnitStats? = null
        var learnedMagicsCount = 0
        var baseHp = 0
        val unitCompanions = LinkedHashSet<Int>()
        for (record in records) {
            val parts = record.split('|')
            when (parts.getOrNull(1)) {
                "EQUIP" -> mergeEquipTokens(parts.drop(2), equipKv, equipBadges)
                "ACHIEVEMENT" -> achievementBonus = mergeAchievementKv(achievementBonus, parts.drop(2))
                "UNIT" -> {
                    val kv = parseKv(parts.drop(2))
                    baseHp = maxOf(baseHp, kv["BASE_HP"]?.toIntOrNull() ?: 0)
                    unitCompanions += splitCsv(kv["COMPANIONS"]).mapNotNull { it.toIntOrNull() }
                    val (parsedUnit, magics) = decodeUnitKv(parts.drop(2), worldId)
                    learnedMagicsCount = maxOf(learnedMagicsCount, magics)
                    if (parsedUnit != null) {
                        val prev = unitStats
                        unitStats =
                            if (prev == null) {
                                parsedUnit
                            } else {
                                prev.copy(
                                    originWorld = parsedUnit.originWorld.ifBlank { prev.originWorld },
                                    divinityLv = maxOf(prev.divinityLv, parsedUnit.divinityLv),
                                    ablLevels = prev.ablLevels + parsedUnit.ablLevels,
                                    selfConvergence = prev.selfConvergence || parsedUnit.selfConvergence,
                                    convergedWorlds = prev.convergedWorlds + parsedUnit.convergedWorlds,
                                    activeFormIndex = maxOf(prev.activeFormIndex, parsedUnit.activeFormIndex),
                                )
                            }
                    }
                }
            }
        }
        return ParsedCombatBody(equipKv, equipBadges, achievementBonus, unitStats, learnedMagicsCount, baseHp, unitCompanions)
    }

    /** 组装回传给 ERB `INPUTS` 的配装保存串（可选附带需从拥有列表剔除的失效装备 ID）。 */
    fun encodeLoadoutSave(
        loadout: LoadoutState,
        removed: LoadoutRemovedOwned = LoadoutRemovedOwned(),
    ): String {
        val mWep = (0 until WEAPON_SLOT_COUNT).joinToString(",") { loadout.mainSet.weaponIds.getOrNull(it).orEmpty() }
        val sWep = (0 until WEAPON_SLOT_COUNT).joinToString(",") { loadout.subSet.weaponIds.getOrNull(it).orEmpty() }
        val badges = loadout.activeBadgeIds.joinToString(",")
        val base =
            "SAVE|M_OUT=${loadout.mainSet.outfitId.orEmpty()}|S_OUT=${loadout.subSet.outfitId.orEmpty()}" +
                "|M_WEP=$mWep|S_WEP=$sWep|FAM=${loadout.familiarId.orEmpty()}|STAR=${loadout.starSpiritId.orEmpty()}|BADGES=$badges"
        if (removed.isEmpty()) return base
        val extra =
            buildList {
                if (removed.weapons.isNotEmpty()) add("RM_WEP=${removed.weapons.joinToString(",")}")
                if (removed.outfits.isNotEmpty()) add("RM_OUT=${removed.outfits.joinToString(",")}")
                if (removed.badges.isNotEmpty()) add("RM_BDG=${removed.badges.joinToString(",")}")
                if (removed.familiars.isNotEmpty()) add("RM_FAM=${removed.familiars.joinToString(",")}")
            }
        return if (extra.isEmpty()) base else "$base|${extra.joinToString("|")}"
    }

    fun encodeLoadoutCancel(): String = "CANCEL"

    /** 组装回传给 ERB `INPUTS` 的战斗结算串（含物理砸坑当量与酒馆 AI 无引号摘要） */
    fun encodeCombatResult(
        // WIN / LOSE / RETREAT / DUMMY
        outcome: String,
        enemyName: String,
        peakSingleHit: BigSci,
        peakDps: BigSci,
        peakCritTier: Int,
        ticks: Int,
        crystal: Int,
        drops: List<String>,
    ): String {
        val dmgText = peakSingleHit.formatCn(2)
        val dpsText = peakDps.formatCn(2)
        val scale = ScaleBenchmarks.describe(peakSingleHit)
        val summary =
            "对战${enemyName}结果$outcome，单发峰值$dmgText($scale)，最高${peakCritTier}重超爆，秒伤$dpsText"
                .replace("|", "/")
                .replace("「", "")
                .replace("」", "")
        return "RESULT|$outcome|MAX_DMG=$dmgText|MAX_DPS=$dpsText|MAX_CRIT=$peakCritTier|TICKS=$ticks" +
            "|CRYSTAL=$crystal|DROPS=${drops.joinToString(",")}|SUMMARY=$summary"
    }

    private fun mergeAchievementKv(
        prev: AchievementBonus,
        tokens: List<String>,
    ): AchievementBonus {
        val kv = parseKv(tokens)
        return AchievementBonus(
            allDmgPct = kv["ALL_DMG_PCT"]?.toDoubleOrNull() ?: prev.allDmgPct,
            critDmgPct = kv["CRIT_DMG_PCT"]?.toDoubleOrNull() ?: prev.critDmgPct,
            indMulPct = kv["IND_MUL_PCT"]?.toDoubleOrNull() ?: prev.indMulPct,
        )
    }

    private fun decodeUnitKv(
        tokens: List<String>,
        fallbackWorld: String,
    ): Pair<AolaUnitStats?, Int> {
        val kv = parseKv(tokens)
        val divLv = (kv["DIV"]?.toIntOrNull() ?: 0).coerceIn(0, MAX_DIVINITY_LV)
        val magics = (kv["MAGICS"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val world =
            com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(
                kv["WORLD"]?.takeIf { it.isNotBlank() } ?: fallbackWorld,
            ).ifEmpty { fallbackWorld }
        val selfConv = (kv["SELF_CONV"]?.toIntOrNull() ?: 0) > 0
        val converged =
            splitCsv(kv["CONVERGED"])
                .map { com.mistbell.tavern.v3.feature.era.combat.engine.AolaDamageModel.normalizeWorldId(it) }
                .filter { it.isNotEmpty() }
                .toSet()
        val formIdx = (kv["FORM"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val ablMap = parseUnitAblMap(kv["ABLS"].orEmpty())
        val resolvedDiv = maxOf(divLv, ablMap["神性等级"] ?: 0).coerceIn(0, MAX_DIVINITY_LV)
        val hasProgress = ablMap.isNotEmpty() || resolvedDiv > 0
        val hasConvergence = selfConv || converged.isNotEmpty()
        val unit =
            if (hasProgress || hasConvergence) {
                AolaUnitStats(
                    name = "观测者",
                    originWorld = world,
                    divinityLv = resolvedDiv,
                    ablLevels = ablMap,
                    selfConvergence = selfConv,
                    convergedWorlds = converged,
                    activeFormIndex = formIdx,
                )
            } else {
                null
            }
        return unit to magics
    }

    private fun parseUnitAblMap(raw: String): Map<String, Int> {
        if (raw.isBlank()) return emptyMap()
        val ablMap = LinkedHashMap<String, Int>()
        raw.split(',', '，').forEach { pair ->
            val idx = maxOf(pair.lastIndexOf(':'), pair.lastIndexOf('：'))
            if (idx > 0 && idx < pair.length - 1) {
                val key = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim().toIntOrNull() ?: 0
                if (key.isNotEmpty() && value > 0) {
                    ablMap[key] = value
                }
            }
        }
        return ablMap
    }

    private fun mergeEquipTokens(
        tokens: List<String>,
        targetKv: MutableMap<String, String>,
        targetBadges: MutableSet<String>,
    ) {
        val parsed = parseKv(tokens)
        for ((k, v) in parsed) {
            if (k == "BADGES") {
                targetBadges += splitNormalizedCsv(v)
            } else {
                targetKv[k] = v
            }
        }
    }

    private fun buildLoadoutFromKv(
        kv: Map<String, String>,
        badges: Set<String>,
    ): LoadoutState {
        val mWeps = parseWeaponSlots(kv["M_WEP"])
        val sWeps = parseWeaponSlots(kv["S_WEP"])
        return LoadoutState(
            mainSet = GearSetSlots(outfitId = normalizeNullableId(kv["M_OUT"]), weaponIds = mWeps),
            subSet = GearSetSlots(outfitId = normalizeNullableId(kv["S_OUT"]), weaponIds = sWeps),
            familiarId = normalizeNullableId(kv["FAM"]),
            starSpiritId = normalizeNullableId(kv["STAR"]),
            activeBadgeIds = badges.toList(),
        )
    }

    private fun parseWeaponSlots(raw: String?): List<String?> =
        (raw.orEmpty().split(',') + List(WEAPON_SLOT_COUNT) { "" })
            .take(WEAPON_SLOT_COUNT)
            .map { normalizeNullableId(it) }

    private fun normalizeNullableId(raw: String?): String? = GearCatalogLoader.normalizeGearId(raw).ifEmpty { null }

    private fun parseKv(tokens: List<String>): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (t in tokens) {
            val idx = t.indexOf('=')
            if (idx > 0) map[t.substring(0, idx).trim()] = t.substring(idx + 1).trim()
        }
        return map
    }

    private fun splitCsv(raw: String?): List<String> = raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private fun splitNormalizedCsv(raw: String?): List<String> =
        raw?.split(',')?.map { GearCatalogLoader.normalizeGearId(it) }?.filter { it.isNotEmpty() }.orEmpty()
}
