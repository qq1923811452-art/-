package com.mistbell.tavern.v3.feature.era.combat.model

data class WorldRoomDef(
    val roomId: Int,
    val name: String,
    val travelMinutes: Int = 5,
    val isSafeZone: Boolean = false,
    val features: Set<String> = emptySet(),
    val enemyPool: List<String> = emptyList(),
    val desc: String = "",
)

data class WorldRegionDef(
    val regionId: Int,
    val code: String,
    val name: String,
    val travelMinutes: Int = 15,
    val rooms: List<WorldRoomDef> = emptyList(),
)

data class WorldDef(
    val id: String,
    val name: String,
    val subtitle: String = "",
    val tier: Int = 0,
    val isHomeWorld: Boolean = false,
    val unlockCondition: String = "ALWAYS",
    val defaultRegionId: Int = 1,
    val defaultRoomId: Int = 101,
    val aiStylePrompt: String = "",
    val worldRules: List<AffixEntry> = emptyList(),
    val regions: List<WorldRegionDef> = emptyList(),
    val featuredCharaIds: List<Int> = emptyList(),
    /** 该作品世界时空收束最终 BOSS 敌人 ID */
    val finalBossId: String = "",
    /** 完成本世界时空收束后的最高成就称号 */
    val convergenceTitle: String = "",
    /** 完成时空收束后跨世界通用加成的规则说明 */
    val convergenceDesc: String = "",
) {
    fun findRegion(regionId: Int): WorldRegionDef? = regions.firstOrNull { it.regionId == regionId }

    fun findRoom(roomId: Int): Pair<WorldRegionDef, WorldRoomDef>? {
        for (reg in regions) {
            val room = reg.rooms.firstOrNull { it.roomId == roomId }
            if (room != null) return reg to room
        }
        return null
    }
}

/** 运行时加载完成的全部诸天数据仓库（不可变快照，支持随时热重载） */
data class GearCatalog(
    val worlds: Map<String, WorldDef>,
    val weapons: Map<String, WeaponDef>,
    val outfits: Map<String, OutfitDef>,
    val badges: Map<String, BadgeDef>,
    val familiars: Map<String, FamiliarDef>,
    val enemies: Map<String, EnemyDef>,
    val sharedRules: Map<String, List<AffixEntry>>,
    val growthItems: Map<String, GrowthItemDef> = emptyMap(),
    val raceDivinityTable: RaceDivinityTable = RaceDivinityTable(),
    /** 按作品世界 ID 分组的独立升级体系表（如 "aola" / "ggz" / "dal" -> 全部阶位规则） */
    val progressionByWorld: Map<String, List<ProgressionTierDef>> = emptyMap(),
    val loadWarnings: List<String> = emptyList(),
) {
    fun weaponsOfWorld(worldId: String): List<WeaponDef> = weapons.values.filter { it.world == worldId }

    fun outfitsOfWorld(worldId: String): List<OutfitDef> = outfits.values.filter { it.world == worldId }

    fun badgesOfWorld(worldId: String): List<BadgeDef> = badges.values.filter { it.world == worldId }

    fun enemiesOfWorld(worldId: String): List<EnemyDef> = enemies.values.filter { it.world == worldId }

    fun growthItemsOfWorld(worldId: String): List<GrowthItemDef> = growthItems.values.filter { it.world == worldId }

    fun progressionOfWorld(worldId: String): List<ProgressionTierDef> = progressionByWorld[worldId].orEmpty()

    fun summaryText(): String =
        "已加载 ${worlds.size} 个作品世界 | 武器:${weapons.size} 服装:${outfits.size} " +
            "徽章:${badges.size} 使魔:${familiars.size} 敌人:${enemies.size} " +
            "养成道具:${growthItems.size} 升级体系:${progressionByWorld.size}套" +
            if (loadWarnings.isNotEmpty()) " (警告:${loadWarnings.size})" else ""
}
