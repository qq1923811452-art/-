@file:Suppress(
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.combat.data

import com.mistbell.tavern.v3.feature.era.combat.math.BigSci
import com.mistbell.tavern.v3.feature.era.combat.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 诸天万界数据包自动加载器：
 * 扫描顺序：data/core/ -> data/worlds/<*>/ -> data/mods/<*>/
 * 支持：weapons / outfits / badges / familiars / enemies* / growth_items /
 *      race_divinity_table / progression_system / rules*.json / world.json
 */
object GearCatalogLoader {
    fun loadFromGameDir(gameDir: File): GearCatalog {
        val dataRoot = File(gameDir, "data")
        val warnings = ArrayList<String>()
        val worlds = LinkedHashMap<String, WorldDef>()
        val rules = LinkedHashMap<String, List<AffixEntry>>()
        val weapons = LinkedHashMap<String, WeaponDef>()
        val outfits = LinkedHashMap<String, OutfitDef>()
        val badges = LinkedHashMap<String, BadgeDef>()
        val familiars = LinkedHashMap<String, FamiliarDef>()
        val enemies = LinkedHashMap<String, EnemyDef>()
        val growthItems = LinkedHashMap<String, GrowthItemDef>()
        val raceRules = LinkedHashMap<String, RaceDivinityRuleDef>()
        val divinityRules = LinkedHashMap<Int, RaceDivinityRuleDef>()
        val progressionByWorld = LinkedHashMap<String, MutableList<ProgressionTierDef>>()

        val orderedDirs = collectOrderedPackDirs(dataRoot)
        for ((packTag, dir) in orderedDirs) {
            listOf("rules_common.json", "rules.json").forEach { fileName ->
                val f = File(dir, fileName)
                if (f.exists()) loadRulesJson(f, rules, warnings)
            }
            val worldFile = File(dir, "world.json")
            if (worldFile.exists()) {
                parseWorldJson(worldFile, packTag, rules, warnings)?.let { w -> worlds[w.id] = w }
            }
        }

        for ((packTag, dir) in orderedDirs) {
            val defaultWorld = worlds.values.firstOrNull { it.id == packTag }?.id ?: packTag
            loadWeaponsCsv(File(dir, "weapons.csv"), defaultWorld, rules, weapons, warnings)
            loadOutfitsCsv(File(dir, "outfits.csv"), defaultWorld, rules, outfits, warnings)
            loadBadgesCsv(File(dir, "badges.csv"), defaultWorld, rules, badges, warnings)
            loadFamiliarsCsv(File(dir, "familiars.csv"), defaultWorld, rules, familiars, warnings)
            loadEnemiesCsv(File(dir, "enemies_dummy.csv"), defaultWorld, enemies, warnings)
            loadEnemiesCsv(File(dir, "enemies.csv"), defaultWorld, enemies, warnings)
            loadGrowthItemsCsv(File(dir, "growth_items.csv"), defaultWorld, growthItems, warnings)
            loadRaceDivinityCsv(File(dir, "race_divinity_table.csv"), raceRules, divinityRules, warnings)
            loadProgressionSystemCsv(File(dir, "progression_system.csv"), defaultWorld, progressionByWorld, warnings)
        }

        return GearCatalog(
            worlds = worlds,
            weapons = weapons,
            outfits = outfits,
            badges = badges,
            familiars = familiars,
            enemies = enemies,
            sharedRules = rules,
            growthItems = growthItems,
            raceDivinityTable = RaceDivinityTable(raceRules = raceRules, divinityRules = divinityRules),
            progressionByWorld = progressionByWorld.mapValues { it.value.toList() },
            loadWarnings = warnings,
        )
    }

    private fun collectOrderedPackDirs(dataRoot: File): List<Pair<String, File>> {
        val out = ArrayList<Pair<String, File>>()
        val coreDir = File(dataRoot, "core")
        if (coreDir.isDirectory) out += "core" to coreDir
        val worldsDir = File(dataRoot, "worlds")
        if (worldsDir.isDirectory) {
            worldsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { out += it.name to it }
        }
        val modsDir = File(dataRoot, "mods")
        if (modsDir.isDirectory) {
            modsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { out += it.name to it }
        }
        return out
    }

    private fun loadGrowthItemsCsv(
        file: File,
        defaultWorld: String,
        out: MutableMap<String, GrowthItemDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for ((idx, row) in CsvParser.parseFile(file).withIndex()) {
            val id = row["id"].orEmpty()
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) {
                warnings += "${file.name}#${idx + 2}: 缺少 id 或 name，已跳过"
                continue
            }
            val legacyAtk = row["atk_gain"]?.toIntOrNull() ?: 0
            val legacyDef = row["def_gain"]?.toIntOrNull() ?: 0
            out[id] =
                GrowthItemDef(
                    id = id,
                    name = name,
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    systemStage = row["system_stage"].orEmpty(),
                    targetAbl = row["target_abl"].orEmpty(),
                    deltaLevel = row["delta_level"]?.toIntOrNull() ?: 1,
                    powerGain = row["power_gain"]?.toIntOrNull() ?: 0,
                    hpGain = row["hp_gain"]?.toIntOrNull() ?: 0,
                    patkGain = row["patk_gain"]?.toIntOrNull() ?: legacyAtk,
                    matkGain = row["matk_gain"]?.toIntOrNull() ?: legacyAtk,
                    pdefGain = row["pdef_gain"]?.toIntOrNull() ?: legacyDef,
                    mdefGain = row["mdef_gain"]?.toIntOrNull() ?: legacyDef,
                    spdGain = row["spd_gain"]?.toIntOrNull() ?: 0,
                    specialEffect = row["special_effect"].orEmpty(),
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadProgressionSystemCsv(
        file: File,
        defaultWorld: String,
        out: MutableMap<String, MutableList<ProgressionTierDef>>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for ((idx, row) in CsvParser.parseFile(file).withIndex()) {
            val trackAbl = row["track_abl"].orEmpty()
            val stage = row["stage"]?.toIntOrNull()
            if (trackAbl.isEmpty() || stage == null) {
                warnings += "${file.name}#${idx + 2}: 缺少 track_abl 或有效 stage，已跳过"
                continue
            }
            val worldId = row["world"].orEmpty().ifEmpty { defaultWorld }
            val list = out.getOrPut(worldId) { ArrayList() }
            list.removeAll { it.trackAbl == trackAbl && it.stage == stage }
            list +=
                ProgressionTierDef(
                    world = worldId,
                    systemName = row["system_name"].orEmpty().ifEmpty { "${worldId}升级体系" },
                    trackAbl = trackAbl,
                    stage = stage,
                    powerBonus = row["power_bonus"]?.toIntOrNull() ?: 0,
                    hpPct = row["hp_pct"]?.toDoubleOrNull() ?: 0.0,
                    patkPct = row["patk_pct"]?.toDoubleOrNull() ?: 0.0,
                    matkPct = row["matk_pct"]?.toDoubleOrNull() ?: 0.0,
                    pdefPct = row["pdef_pct"]?.toDoubleOrNull() ?: 0.0,
                    mdefPct = row["mdef_pct"]?.toDoubleOrNull() ?: 0.0,
                    spdPct = row["spd_pct"]?.toDoubleOrNull() ?: 0.0,
                    sysDmgMulPct = row["sys_dmg_mul_pct"]?.toDoubleOrNull() ?: 0.0,
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadRaceDivinityCsv(
        file: File,
        outRace: MutableMap<String, RaceDivinityRuleDef>,
        outDiv: MutableMap<Int, RaceDivinityRuleDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for ((idx, row) in CsvParser.parseFile(file).withIndex()) {
            val kindRaw = row["kind"].orEmpty().uppercase()
            val key = row["key"].orEmpty()
            if (key.isEmpty()) {
                warnings += "${file.name}#${idx + 2}: 缺少 key，已跳过"
                continue
            }
            val kind =
                when (kindRaw) {
                    "RACE" -> RaceDivinityKind.RACE
                    "DIVINITY" -> RaceDivinityKind.DIVINITY
                    else -> {
                        warnings += "${file.name}#${idx + 2}: 未知 kind '$kindRaw'"
                        continue
                    }
                }
            val def =
                RaceDivinityRuleDef(
                    kind = kind,
                    key = key,
                    cnName = row["cn_name"].orEmpty().ifEmpty { key },
                    dmgMul = row["dmg_mul"]?.toDoubleOrNull() ?: 1.0,
                    penPct = row["pen_pct"]?.toDoubleOrNull() ?: 0.0,
                    trueConvertPct = row["true_convert_pct"]?.toDoubleOrNull() ?: 0.0,
                    extraBonusTag = row["extra_bonus_tag"].orEmpty(),
                    desc = row["desc"].orEmpty(),
                )
            if (kind == RaceDivinityKind.RACE) {
                outRace[key] = def
            } else {
                val lv = key.toIntOrNull()
                if (lv != null) outDiv[lv] = def else warnings += "${file.name}#${idx + 2}: DIVINITY key '$key' 非整数"
            }
        }
    }

    private fun loadWeaponsCsv(
        file: File,
        defaultWorld: String,
        rules: Map<String, List<AffixEntry>>,
        out: MutableMap<String, WeaponDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for ((idx, row) in CsvParser.parseFile(file).withIndex()) {
            val id = normalizeGearId(row["id"])
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) {
                warnings += "${file.name}#${idx + 2}: 缺少 id 或 name，已跳过"
                continue
            }
            out[id] =
                WeaponDef(
                    id = id,
                    no = row["no"]?.toIntOrNull() ?: 0,
                    name = name,
                    rarity = row["rarity"].orEmpty().ifEmpty { "7星" },
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    pantheon = row["pantheon"].orEmpty(),
                    series = row["series"].orEmpty(),
                    isUnique = row["is_unique"]?.lowercase() != "false" && row["is_unique"] != "0",
                    maxLevel = row["max_level"]?.toIntOrNull() ?: 99,
                    weaponClass = WeaponClass.fromCn(row["wep_class"].orEmpty()),
                    subTags = splitSet(row["sub_tags"]),
                    element = ElementType.fromCn(row["element"].orEmpty().ifEmpty { "物理" }),
                    damageForm = DamageForm.fromCn(row["dmg_type"].orEmpty().ifEmpty { "直伤" }),
                    baseAtk = BigSci.parse(row["base_atk"].orEmpty().ifEmpty { "0" }),
                    skillPct = row["skill_pct"]?.toDoubleOrNull() ?: 100.0,
                    hitCount = row["hit_count"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                    ammo = row["ammo"]?.toIntOrNull() ?: -1,
                    fireRate = row["fire_rate"]?.toDoubleOrNull() ?: 1.0,
                    critRateBase = row["crit_rate"]?.toDoubleOrNull() ?: 5.0,
                    deployLimit = row["deploy_limit"]?.toIntOrNull() ?: 0,
                    existDurationSec = row["exist_sec"]?.toDoubleOrNull() ?: 0.0,
                    triggerMode = parseTriggerMode(row["trigger_mode"]),
                    affixes = combineAffixes(id, row["affix_inline"], row["rule_ids"], rules, warnings),
                    mechanicIds = splitList(row["mechanic_ids"]),
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadOutfitsCsv(
        file: File,
        defaultWorld: String,
        rules: Map<String, List<AffixEntry>>,
        out: MutableMap<String, OutfitDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for (row in CsvParser.parseFile(file)) {
            val id = normalizeGearId(row["id"])
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            out[id] =
                OutfitDef(
                    id = id,
                    no = row["no"]?.toIntOrNull() ?: 0,
                    name = name,
                    rarity = row["rarity"].orEmpty().ifEmpty { "7星" },
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    pantheon = row["pantheon"].orEmpty(),
                    series = row["series"].orEmpty(),
                    isUnique = row["is_unique"] == "true" || row["is_unique"] == "1",
                    maxHp = row["hp"]?.toIntOrNull() ?: 5000,
                    shieldKind = parseShieldKind(row["shield_type"]),
                    shieldValue = row["shield_val"]?.toIntOrNull() ?: 0,
                    moveSpeedBonusPct = row["move_spd"]?.toDoubleOrNull() ?: 0.0,
                    mitigationPct = row["mitigation_pct"]?.toDoubleOrNull() ?: 0.0,
                    flatBlock = row["flat_block"]?.toIntOrNull() ?: 0,
                    subTags = splitSet(row["sub_tags"]),
                    affixes = combineAffixes(id, row["affix_inline"], row["rule_ids"], rules, warnings),
                    mechanicIds = splitList(row["mechanic_ids"]),
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadBadgesCsv(
        file: File,
        defaultWorld: String,
        rules: Map<String, List<AffixEntry>>,
        out: MutableMap<String, BadgeDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for (row in CsvParser.parseFile(file)) {
            val id = normalizeGearId(row["id"])
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            val cat = row["category"].orEmpty().ifEmpty { "常规" }
            out[id] =
                BadgeDef(
                    id = id,
                    no = row["no"]?.toIntOrNull() ?: 0,
                    name = name,
                    rarity = row["rarity"].orEmpty().ifEmpty { "7星" },
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    pantheon = row["pantheon"].orEmpty(),
                    series = row["series"].orEmpty(),
                    category = cat,
                    isUnique = row["is_unique"]?.lowercase() != "false" && row["is_unique"] != "0",
                    isStarSpirit = cat.contains("星灵") || row["is_star_spirit"] == "true" || row["is_star_spirit"] == "1",
                    worksInSubSet = row["works_in_sub"] == "true" || row["works_in_sub"] == "1",
                    subTags = splitSet(row["sub_tags"]),
                    affixes = combineAffixes(id, row["affix_inline"], row["rule_ids"], rules, warnings),
                    mechanicIds = splitList(row["mechanic_ids"]),
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadFamiliarsCsv(
        file: File,
        defaultWorld: String,
        rules: Map<String, List<AffixEntry>>,
        out: MutableMap<String, FamiliarDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for (row in CsvParser.parseFile(file)) {
            val id = normalizeGearId(row["id"])
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            out[id] =
                FamiliarDef(
                    id = id,
                    no = row["no"]?.toIntOrNull() ?: 0,
                    name = name,
                    rarity = row["rarity"].orEmpty().ifEmpty { "7星" },
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    element = ElementType.fromCn(row["element"].orEmpty().ifEmpty { "无属性" }),
                    baseAtk = BigSci.parse(row["base_atk"].orEmpty().ifEmpty { "0" }),
                    fireRate = row["fire_rate"]?.toDoubleOrNull() ?: 2.0,
                    critRateBase = row["crit_rate"]?.toDoubleOrNull() ?: 5.0,
                    ultCdTicks = row["ult_cd_ticks"]?.toIntOrNull() ?: 150,
                    autoIntervalTicks = row["auto_interval_ticks"]?.toIntOrNull() ?: 40,
                    passiveAffixes = combineAffixes("${id}_p", row["passive_inline"], row["passive_rule_ids"], rules, warnings),
                    ultAffixes = combineAffixes("${id}_u", row["ult_inline"], row["ult_rule_ids"], rules, warnings),
                    autoAffixes = combineAffixes("${id}_a", row["auto_inline"], row["auto_rule_ids"], rules, warnings),
                    mechanicIds = splitList(row["mechanic_ids"]),
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun loadEnemiesCsv(
        file: File,
        defaultWorld: String,
        out: MutableMap<String, EnemyDef>,
        warnings: MutableList<String>,
    ) {
        if (!file.exists()) return
        for (row in CsvParser.parseFile(file)) {
            val id = row["id"].orEmpty()
            val name = row["name"].orEmpty()
            if (id.isEmpty() || name.isEmpty()) continue
            val elites =
                splitList(row["elite_skills"]).mapNotNull { token ->
                    EliteSkill.fromCn(token).also { if (it == null) warnings += "${file.name}($id): 未知精英技能 '$token'" }
                }.toSet()
            out[id] =
                EnemyDef(
                    id = id,
                    name = name,
                    world = row["world"].orEmpty().ifEmpty { defaultWorld },
                    isBoss = row["is_boss"] == "true" || row["is_boss"] == "1",
                    isDummy = row["is_dummy"] == "true" || row["is_dummy"] == "1",
                    maxHp = BigSci.parse(row["hp_sci"].orEmpty().ifEmpty { "10000" }),
                    atk = BigSci.parse(row["atk_sci"].orEmpty().ifEmpty { "500" }),
                    defaultPlaneMitLv = row["plane_mit_lv"]?.toIntOrNull() ?: 0,
                    shieldKind = parseShieldKind(row["shield_type"]),
                    shieldValue = BigSci.parse(row["shield_val"].orEmpty().ifEmpty { "0" }),
                    eliteSkills = elites,
                    ironWallCap = BigSci.parse(row["iron_wall_cap"].orEmpty().ifEmpty { "0" }),
                    drops = splitList(row["drops"]),
                    crystalReward = row["crystal_reward"]?.toIntOrNull() ?: 500,
                    desc = row["desc"].orEmpty(),
                )
        }
    }

    private fun combineAffixes(
        ownerId: String,
        inlineRaw: String?,
        ruleIdsRaw: String?,
        rules: Map<String, List<AffixEntry>>,
        warnings: MutableList<String>,
    ): List<AffixEntry> {
        val list = ArrayList<AffixEntry>()
        if (!inlineRaw.isNullOrBlank()) {
            for ((idx, expr) in splitList(inlineRaw).withIndex()) {
                parseInlineAffix("${ownerId}_i$idx", expr)?.let { list += it }
                    ?: run { warnings += "$ownerId: 无法解析行内词条 '$expr'" }
            }
        }
        for (ruleId in splitList(ruleIdsRaw)) {
            val resolved = rules[ruleId]
            if (resolved != null) list += resolved else warnings += "$ownerId: 引用了未定义的 rule_id '$ruleId'"
        }
        return list
    }

    internal fun parseInlineAffix(
        id: String,
        raw: String,
    ): AffixEntry? {
        val parts = raw.trim().split(':')
        if (parts.isEmpty()) return null
        val op =
            when (parts[0].uppercase()) {
                "FLAT_ATK" -> AffixOp.FlatAtk(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "ELEM_ADD" -> {
                    val elemToken = parts.getOrNull(1) ?: return null
                    val pct = parts.getOrNull(2)?.toDoubleOrNull() ?: return null
                    val all = elemToken == "全元素" || elemToken.equals("ALL", true)
                    AffixOp.ElemAdd(if (all) null else ElementType.fromCn(elemToken), pct, allElements = all)
                }
                "MUL" -> AffixOp.MulBucket(parts.getOrNull(1) ?: return null, parts.getOrNull(2)?.toDoubleOrNull() ?: return null)
                "ATK_PCT" -> AffixOp.AtkPct(parts.getOrNull(2)?.toDoubleOrNull() ?: return null, parts.getOrNull(1) ?: return null)
                "FINAL_MUL" -> AffixOp.FinalMul(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "CRIT" -> AffixOp.CritRateMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, false)
                "CRIT_MUL" -> AffixOp.CritRateMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, true)
                "CDMG" -> AffixOp.CritDmgMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, false)
                "CDMG_MUL" -> AffixOp.CritDmgMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, true)
                "CRIT_RECALC" ->
                    AffixOp.CritRecalc(
                        parts.getOrNull(1)?.toDoubleOrNull() ?: 25.0,
                        parts.getOrNull(2)?.toDoubleOrNull() ?: 200.0,
                    )
                "VULN" -> {
                    val bucket = parts.getOrNull(1) ?: return null
                    val pct = parts.getOrNull(2)?.toDoubleOrNull() ?: return null
                    val dur = parts.getOrNull(3)?.toIntOrNull() ?: 50
                    val limitCls = parts.getOrNull(4)?.takeIf { it.isNotEmpty() }?.let { WeaponClass.fromCn(it) }
                    AffixOp.VulnBucket(bucket, pct, dur, limitWeaponClass = limitCls)
                }
                "ENEMY_CDMG_VULN" ->
                    AffixOp.EnemyCritDmgVuln(
                        parts.getOrNull(1)?.toDoubleOrNull() ?: return null,
                        parts.getOrNull(2)?.toIntOrNull() ?: 80,
                    )
                "RATE_MUL" -> AffixOp.FireRateMul(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "FLAT_AMMO" -> AffixOp.FlatAmmo(parts.getOrNull(1)?.toIntOrNull() ?: return null)
                "AMMO_ADD" -> AffixOp.AmmoMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, false)
                "AMMO_MUL" -> AffixOp.AmmoMod(parts.getOrNull(1)?.toDoubleOrNull() ?: return null, true)
                "AMMO_INF" -> AffixOp.AmmoMod(0.0, infiniteAmmo = true)
                "MOVE_SPD" -> AffixOp.MoveSpeedAdd(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "CHARGE_RED" -> AffixOp.ChargeTimeReduce(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "CD_RED" -> AffixOp.CooldownReduce(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "APPLY" -> {
                    val st = StatusType.fromCn(parts.getOrNull(1).orEmpty()) ?: return null
                    AffixOp.ApplyStatus(st, parts.getOrNull(2)?.toDoubleOrNull() ?: 100.0, parts.getOrNull(3)?.toIntOrNull() ?: 50)
                }
                "V_STATUS" -> {
                    val set = parts.getOrNull(1).orEmpty().split(',').mapNotNull { StatusType.fromCn(it) }.toSet()
                    if (set.isEmpty()) return null else AffixOp.VirtualStatusAura(set)
                }
                "TRUE_DMG" -> AffixOp.ExtraTrueDmg(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "PCT_HP" -> AffixOp.ExtraPercentHp(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "MIT" -> AffixOp.MitigationNegMul(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "BLOCK" -> AffixOp.FlatBlockAdd(parts.getOrNull(1)?.toIntOrNull() ?: return null)
                "EVADE" -> AffixOp.EvadeAdd(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "LIFESTEAL" -> AffixOp.LifestealAdd(parts.getOrNull(1)?.toDoubleOrNull() ?: return null)
                "STATUS_IMMUNE" -> AffixOp.StatusImmunity(true)
                "MECH" -> {
                    val mechId = parts.getOrNull(1) ?: return null
                    val params =
                        parts.drop(2).mapNotNull {
                                kv ->
                            val i = kv.indexOf('=')
                            if (i > 0) kv.substring(0, i) to kv.substring(i + 1) else null
                        }.toMap()
                    AffixOp.MechanicHook(mechId, params)
                }
                "SAN_STATE" ->
                    AffixOp.SanState(
                        highThreshold = parts.getOrNull(1)?.toDoubleOrNull() ?: 60.0,
                        highEvadeMaxPct = parts.getOrNull(2)?.toDoubleOrNull() ?: 60.0,
                        highMitMaxPct = parts.getOrNull(3)?.toDoubleOrNull() ?: 55.0,
                        lowDmgMaxPct = parts.getOrNull(4)?.toDoubleOrNull() ?: 375.0,
                        madnessMaxMul = parts.getOrNull(5)?.toDoubleOrNull() ?: 18908.2,
                    )
                else -> return null
            }
        return AffixEntry(id = id, label = raw, op = op)
    }

    private fun loadRulesJson(
        file: File,
        out: MutableMap<String, List<AffixEntry>>,
        warnings: MutableList<String>,
    ) {
        val root =
            runCatching { JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF")) }
                .onFailure { warnings += "${file.name}: JSON 解析失败 (${it.message})" }.getOrNull() ?: return
        val keys = root.keys()
        while (keys.hasNext()) {
            val ruleId = keys.next()
            val arr = root.optJSONArray(ruleId) ?: continue
            val entries = ArrayList<AffixEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseAffixJson("${ruleId}_$i", obj)?.let { entries += it }
                    ?: run { warnings += "${file.name}($ruleId[$i]): 无效词条定义" }
            }
            out[ruleId] = entries
        }
    }

    private fun parseWorldJson(
        file: File,
        fallbackId: String,
        rules: Map<String, List<AffixEntry>>,
        warnings: MutableList<String>,
    ): WorldDef? {
        val root =
            runCatching { JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF")) }
                .onFailure { warnings += "${file.path}: world.json 解析失败 (${it.message})" }.getOrNull() ?: return null
        val id = root.optString("id", fallbackId).ifEmpty { fallbackId }
        val regArr = root.optJSONArray("regions") ?: JSONArray()
        val regions = ArrayList<WorldRegionDef>(regArr.length())
        for (i in 0 until regArr.length()) {
            val rObj = regArr.optJSONObject(i) ?: continue
            val roomArr = rObj.optJSONArray("rooms") ?: JSONArray()
            val rooms = ArrayList<WorldRoomDef>(roomArr.length())
            for (j in 0 until roomArr.length()) {
                val rm = roomArr.optJSONObject(j) ?: continue
                rooms +=
                    WorldRoomDef(
                        roomId = rm.optInt("roomId", 101),
                        name = rm.optString("name", "未命名区域"),
                        travelMinutes = rm.optInt("travelMinutes", 5),
                        isSafeZone = rm.optBoolean("isSafeZone", false),
                        features = jsonStringList(rm.optJSONArray("features")).toSet(),
                        enemyPool = jsonStringList(rm.optJSONArray("enemyPool")),
                        desc = rm.optString("desc", ""),
                    )
            }
            regions +=
                WorldRegionDef(
                    regionId = rObj.optInt("regionId", i + 1),
                    code = rObj.optString("code", "reg_${i + 1}"),
                    name = rObj.optString("name", "区域${i + 1}"),
                    travelMinutes = rObj.optInt("travelMinutes", 15),
                    rooms = rooms,
                )
        }
        val worldRuleEntries = ArrayList<AffixEntry>()
        for (rid in jsonStringList(root.optJSONArray("worldRuleIds"))) rules[rid]?.let { worldRuleEntries += it }
        val charaIds = ArrayList<Int>()
        root.optJSONArray("featuredCharaIds")?.let { arr -> for (k in 0 until arr.length()) charaIds += arr.optInt(k) }
        return WorldDef(
            id = id,
            name = root.optString("name", id),
            subtitle = root.optString("subtitle", ""),
            tier = root.optInt("tier", 0),
            isHomeWorld = root.optBoolean("isHomeWorld", false),
            unlockCondition = root.optString("unlockCondition", "ALWAYS"),
            defaultRegionId = root.optInt("defaultRegionId", regions.firstOrNull()?.regionId ?: 1),
            defaultRoomId = root.optInt("defaultRoomId", regions.firstOrNull()?.rooms?.firstOrNull()?.roomId ?: 101),
            aiStylePrompt = root.optString("aiStylePrompt", ""),
            worldRules = worldRuleEntries,
            regions = regions,
            featuredCharaIds = charaIds,
            finalBossId = root.optString("finalBossId", ""),
            convergenceTitle = root.optString("convergenceTitle", ""),
            convergenceDesc = root.optString("convergenceDesc", ""),
        )
    }

    private fun parseAffixJson(
        id: String,
        obj: JSONObject,
    ): AffixEntry? {
        val op = parseOpJson(obj) ?: return null
        val conds = ArrayList<AffixCondition>()
        obj.optJSONArray("conditions")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { parseConditionJson(it) }?.let { conds += it }
        }
        val failAction =
            when (obj.optString("onFail", "DISABLE").uppercase()) {
                "RESET_STACK" -> ContractFailAction.RESET_STACK
                "APPLY_PENALTY" -> ContractFailAction.APPLY_PENALTY
                else -> ContractFailAction.DISABLE
            }
        return AffixEntry(
            id = obj.optString("id", id),
            label = obj.optString("label", id),
            op = op,
            conditions = conds,
            onFail = failAction,
            failPenaltyOp = obj.optJSONObject("failPenalty")?.let { parseOpJson(it) },
            activeWhenSubSet = obj.optBoolean("activeWhenSubSet", false),
        )
    }

    private fun parseOpJson(obj: JSONObject): AffixOp? =
        when (obj.optString("op").uppercase()) {
            "FLAT_ATK" -> AffixOp.FlatAtk(obj.optDouble("value", 0.0))
            "ELEM_ADD" -> {
                val all = obj.optBoolean("allElements", false)
                AffixOp.ElemAdd(if (all) null else ElementType.fromCn(obj.optString("element")), obj.optDouble("pct", 0.0), all)
            }
            "MUL_BUCKET" ->
                AffixOp.MulBucket(
                    obj.optString("bucket", "general"),
                    obj.optDouble("pct", 0.0),
                    obj.optString("sameNameGroup").takeIf { it.isNotEmpty() },
                    if (obj.optString("sameNameRule") == "MUL") SameNameRule.MUL else SameNameRule.ADD,
                )
            "ATK_PCT" -> AffixOp.AtkPct(obj.optDouble("pct", 0.0), obj.optString("bucket", "atk_general"))
            "FINAL_MUL" -> AffixOp.FinalMul(obj.optDouble("factor", 1.0))
            "EXP_MUL_STEP" ->
                AffixOp.ExpMulStep(
                    ScaleSource.valueOf(obj.optString("source")),
                    obj.optDouble("stepSize", 1.0),
                    obj.optDouble("pctPerStep", 0.0),
                    obj.optInt("maxSteps", 1),
                    obj.optString("target", "DMG"),
                )
            "LINEAR_SCALE" ->
                AffixOp.LinearScale(
                    ScaleSource.valueOf(obj.optString("source")),
                    obj.optDouble("stepSize", 1.0),
                    obj.optDouble("valuePerStep", 0.0),
                    obj.optDouble("maxTotalValue", 999999.0),
                    obj.optString("target", "DMG_BUCKET"),
                    obj.optString("bucket", "linear_scale"),
                )
            "CROSS_STAT_MUL" ->
                AffixOp.CrossStatMul(
                    obj.optString("leftStat", "CRIT_RATE"),
                    obj.optString("rightStat", "CRIT_DMG"),
                    obj.optDouble("coeff", 0.06),
                    obj.optString("bucket", "cross_stat"),
                )
            "CRIT_RATE" -> AffixOp.CritRateMod(obj.optDouble("pct", 0.0), obj.optBoolean("mul", false))
            "CRIT_DMG" -> AffixOp.CritDmgMod(obj.optDouble("pct", 0.0), obj.optBoolean("mul", false))
            "CRIT_RECALC" ->
                AffixOp.CritRecalc(
                    obj.optDouble("decayPct", 25.0),
                    obj.optDouble("floorPct", 200.0),
                    obj.optString("exclusiveGroup", "CRIT_RECALC_TIER"),
                )
            "VULN_BUCKET" ->
                AffixOp.VulnBucket(
                    obj.optString(
                        "bucket",
                        "vuln",
                    ),
                    obj.optDouble("pct", 0.0),
                    obj.optInt("durationTicks", 50),
                    obj.optString("limitWeaponClass").takeIf {
                        it.isNotEmpty()
                    }?.let { WeaponClass.fromCn(it) },
                    obj.optString("limitElement").takeIf { it.isNotEmpty() }?.let { ElementType.fromCn(it) },
                )
            "ENEMY_CDMG_VULN" -> AffixOp.EnemyCritDmgVuln(obj.optDouble("pct", 0.0), obj.optInt("durationTicks", 80))
            "FIRE_RATE_MUL" -> AffixOp.FireRateMul(obj.optDouble("pct", 0.0))
            "FLAT_AMMO" -> AffixOp.FlatAmmo(obj.optInt("value", 0))
            "AMMO_MOD" -> AffixOp.AmmoMod(obj.optDouble("pct", 0.0), obj.optBoolean("mul", false), obj.optBoolean("infinite", false))
            "MOVE_SPEED" -> AffixOp.MoveSpeedAdd(obj.optDouble("pct", 0.0))
            "CHARGE_REDUCE" -> AffixOp.ChargeTimeReduce(obj.optDouble("pct", 0.0))
            "CD_REDUCE" -> AffixOp.CooldownReduce(obj.optDouble("pct", 0.0))
            "APPLY_STATUS" ->
                StatusType.fromCn(obj.optString("status"))?.let {
                    AffixOp.ApplyStatus(it, obj.optDouble("chancePct", 100.0), obj.optInt("durationTicks", 50), obj.optInt("stacks", 1))
                }
            "VIRTUAL_STATUS_AURA" ->
                AffixOp.VirtualStatusAura(
                    jsonStringList(obj.optJSONArray("statuses")).mapNotNull {
                        StatusType.fromCn(it)
                    }.toSet(),
                )
            "EXTRA_TRUE_DMG" ->
                AffixOp.ExtraTrueDmg(
                    obj.optDouble("value", 0.0),
                    obj.optBoolean("perTargetStatus", false),
                    obj.optInt("maxStatusCount", 10),
                )
            "EXTRA_PERCENT_HP" -> AffixOp.ExtraPercentHp(obj.optDouble("pct", 0.0), obj.optBoolean("ofMaxHp", false))
            "EXTRA_PROC_DMG" ->
                AffixOp.ExtraProcDmg(
                    ElementType.fromCn(obj.optString("element", "物理")),
                    DamageForm.fromCn(obj.optString("form", "间伤")),
                    obj.optDouble("atkPct", 100.0),
                    obj.optInt("hits", 1),
                )
            "EXECUTE" ->
                AffixOp.ExecuteThreshold(
                    obj.optDouble("hpPct", 100.0),
                    obj.optBoolean("normalAndEliteOnly", true),
                    obj.optBoolean("bypassLimits", true),
                )
            "MITIGATION" -> AffixOp.MitigationNegMul(obj.optDouble("pct", 0.0))
            "FLAT_BLOCK" -> AffixOp.FlatBlockAdd(obj.optInt("value", 0))
            "EVADE" -> AffixOp.EvadeAdd(obj.optDouble("pct", 0.0))
            "LIFESTEAL" -> AffixOp.LifestealAdd(obj.optDouble("pct", 0.0))
            "STATUS_IMMUNE" -> AffixOp.StatusImmunity(obj.optBoolean("enabled", true))
            "FIRST_USE_LOCK" ->
                AffixOp.FirstUseLock(
                    obj.optDouble("firstWepAtkPct", 100.0),
                    obj.optDouble("firstWepRatePct", 100.0),
                    obj.optDouble("otherWepRatePenaltyPct", -90.0),
                    obj.optDouble("firstElemDmgPct", 500.0),
                    obj.optDouble("otherElemPenaltyPct", -90.0),
                )
            "MECHANIC" -> {
                val pObj = obj.optJSONObject("params")
                val params = LinkedHashMap<String, String>()
                if (pObj != null) {
                    val pKeys = pObj.keys()
                    while (pKeys.hasNext()) {
                        val k = pKeys.next()
                        params[k] = pObj.optString(k)
                    }
                }
                AffixOp.MechanicHook(obj.optString("mechanicId"), params)
            }
            "SAN_STATE" ->
                AffixOp.SanState(
                    highThreshold = obj.optDouble("highThreshold", 60.0),
                    highEvadeMinPct = obj.optDouble("highEvadeMinPct", 20.0),
                    highEvadeMaxPct = obj.optDouble("highEvadeMaxPct", 60.0),
                    highMitMinPct = obj.optDouble("highMitMinPct", 25.0),
                    highMitMaxPct = obj.optDouble("highMitMaxPct", 55.0),
                    lowDmgMinPct = obj.optDouble("lowDmgMinPct", 80.0),
                    lowDmgMaxPct = obj.optDouble("lowDmgMaxPct", 375.0),
                    madnessBaseDmgPct = obj.optDouble("madnessBaseDmgPct", 400.0),
                    madnessMinMul = obj.optDouble("madnessMinMul", 0.01),
                    madnessMaxMul = obj.optDouble("madnessMaxMul", 18908.2),
                )
            else -> null
        }

    private fun parseConditionJson(obj: JSONObject): AffixCondition? =
        when (obj.optString("type").uppercase()) {
            "WEP_CLASS_IN" ->
                AffixCondition.WeaponClassIn(
                    jsonStringList(obj.optJSONArray("classes")).map { WeaponClass.fromCn(it) }.toSet(),
                )
            "WEP_SUB_TAG" -> AffixCondition.WeaponSubTagHas(obj.optString("tag"))
            "WEP_SERIES" -> AffixCondition.WeaponSeriesIs(obj.optString("series"))
            "ELEMENT" ->
                AffixCondition.ElementMatches(
                    obj.optString("element").takeIf {
                        it.isNotEmpty()
                    }?.let { ElementType.fromCn(it) },
                    obj.optBoolean("anyElemental", false),
                )
            "ONLY_WEP_CLASSES" ->
                AffixCondition.OnlyWeaponClasses(
                    jsonStringList(obj.optJSONArray("classes")).map {
                        WeaponClass.fromCn(it)
                    }.toSet(),
                    obj.optBoolean("requireAllListed", false),
                )
            "HAS_WEP_CLASSES" ->
                AffixCondition.HasWeaponClasses(
                    jsonStringList(obj.optJSONArray("classes")).map { WeaponClass.fromCn(it) }.toSet(),
                )
            "DISTINCT_CLASS_COUNT" ->
                AffixCondition.DistinctWeaponClassCount(
                    if (obj.has("exact")) obj.optInt("exact") else null,
                    if (obj.has("min")) obj.optInt("min") else null,
                )
            "SLOT_INDEX" -> AffixCondition.SlotIndexIs(obj.optInt("slotIndex", 0))
            "HOLD_STATE" ->
                AffixCondition.HoldState(
                    if (obj.has("requireHeld")) obj.optBoolean("requireHeld") else null,
                    if (obj.has("requireSubSet")) obj.optBoolean("requireSubSet") else null,
                )
            "HIT_FORM" -> AffixCondition.HitFormIs(DamageForm.fromCn(obj.optString("form")), obj.optBoolean("negate", false))
            "TARGET_STATUS" ->
                AffixCondition.TargetStatusCheck(
                    obj.optString("status").takeIf {
                        it.isNotEmpty()
                    }?.let { StatusType.fromCn(it) },
                    obj.optInt("minDistinct", 0),
                )
            "STAT_THRESHOLD" ->
                AffixCondition.StatThreshold(
                    obj.optString("metric"),
                    if (obj.has("min")) obj.optDouble("min") else Double.NEGATIVE_INFINITY,
                    if (obj.has("max")) obj.optDouble("max") else Double.POSITIVE_INFINITY,
                )
            "HAS_GEAR_ID" -> AffixCondition.HasGearId(obj.optString("targetId"))
            else -> null
        }

    private fun parseTriggerMode(raw: String?): TriggerMode =
        when (raw?.trim()?.uppercase()) {
            "CHARGE" -> TriggerMode.CHARGE
            "AUTO_DEPLOY" -> TriggerMode.AUTO_DEPLOY
            "AUTO_SPRAY" -> TriggerMode.AUTO_SPRAY
            "TOGGLE_SPRAY" -> TriggerMode.TOGGLE_SPRAY
            else -> TriggerMode.MANUAL
        }

    private fun parseShieldKind(raw: String?): ShieldKind =
        when (raw?.trim()) {
            "耐久", "BARRIER" -> ShieldKind.BARRIER
            "次数", "COUNT" -> ShieldKind.COUNT
            else -> ShieldKind.NONE
        }

    private fun splitList(raw: String?): List<String> = raw?.split(';', '；')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private fun splitSet(raw: String?): Set<String> = splitList(raw).toSet()

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    /** 标准化装备 ID：去除首尾空白、不可见字符（\u0000、\r、\n、BOM、零宽字符等）并统一小写化。 */
    fun normalizeGearId(raw: String?): String = stripInvisibleChars(raw).trim().lowercase()

    /** 武器查表：原样 → 去空白/不可见字符 → 大小写不敏感 → no 数字字段多级回退。 */
    fun resolveWeapon(
        catalog: GearCatalog?,
        rawId: String?,
    ): WeaponDef? = resolveByFallback(rawId, catalog?.weapons) { it.no }

    /** 服装查表：原样 → 去空白/不可见字符 → 大小写不敏感 → no 数字字段多级回退。 */
    fun resolveOutfit(
        catalog: GearCatalog?,
        rawId: String?,
    ): OutfitDef? = resolveByFallback(rawId, catalog?.outfits) { it.no }

    /** 徽章查表：原样 → 去空白/不可见字符 → 大小写不敏感 → no 数字字段多级回退。 */
    fun resolveBadge(
        catalog: GearCatalog?,
        rawId: String?,
    ): BadgeDef? = resolveByFallback(rawId, catalog?.badges) { it.no }

    /** 使魔查表：原样 → 去空白/不可见字符 → 大小写不敏感 → no 数字字段多级回退。 */
    fun resolveFamiliar(
        catalog: GearCatalog?,
        rawId: String?,
    ): FamiliarDef? = resolveByFallback(rawId, catalog?.familiars) { it.no }

    private fun <T> resolveByFallback(
        rawId: String?,
        table: Map<String, T>?,
        noSelector: (T) -> Int,
    ): T? {
        if (rawId.isNullOrBlank() || table.isNullOrEmpty()) return null
        val exact = table[rawId]
        val stripped = stripInvisibleChars(rawId).replace(WHITESPACE_REGEX, "")
        val normalized = stripped.lowercase()
        return exact
            ?: table[stripped]
            ?: table[normalized]
            ?: table.entries.firstOrNull { normalizeGearId(it.key) == normalized }?.value
            ?: extractNumericNo(normalized)?.let { no -> table.values.firstOrNull { noSelector(it) == no } }
    }

    private fun stripInvisibleChars(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val invisible = ch in INVISIBLE_CHARS || (ch.isISOControl() && !ch.isWhitespace())
            if (!invisible) sb.append(ch)
        }
        return sb.toString()
    }

    private fun extractNumericNo(normalizedId: String): Int? {
        val pure = normalizedId.toIntOrNull()?.takeIf { it > 0 }
        val tail = TRAILING_NO_REGEX.find(normalizedId)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        return pure ?: tail
    }

    private val INVISIBLE_CHARS = setOf('\u0000', '\r', '\n', '\uFEFF', '\u200B', '\u200C', '\u200D')
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TRAILING_NO_REGEX = Regex("""_(\d+)$""")
}
