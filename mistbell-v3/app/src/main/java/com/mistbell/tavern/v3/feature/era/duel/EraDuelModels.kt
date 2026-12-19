@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

internal const val MAIN_MONSTER_SLOT_COUNT = 5
internal const val EX_LEFT_SLOT = 5
internal const val EX_RIGHT_SLOT = 6
internal const val TOTAL_MONSTER_SLOT_COUNT = 7

internal enum class DuelPhase(
    val shortCode: String,
    val label: String,
) {
    DRAW("DP", "抽卡阶段"),
    STANDBY("SP", "准备阶段"),
    MAIN1("M1", "主要阶段1"),
    BATTLE("BP", "战斗阶段"),
    MAIN2("M2", "主要阶段2"),
    END("EP", "结束阶段"),
    ;

    companion object {
        fun fromCode(raw: String): DuelPhase =
            when (raw.trim().uppercase()) {
                "DP", "DRAW" -> DRAW
                "SP", "STANDBY" -> STANDBY
                "M1", "MAIN1" -> MAIN1
                "BP", "BATTLE" -> BATTLE
                "M2", "MAIN2" -> MAIN2
                "EP", "END" -> END
                else -> MAIN1
            }
    }
}

internal enum class DuelAttribute(
    val id: Int,
    val label: String,
) {
    UNKNOWN(0, "？"),
    LIGHT(1, "光"),
    DARK(2, "暗"),
    EARTH(3, "地"),
    WATER(4, "水"),
    FIRE(5, "炎"),
    WIND(6, "风"),
    DIVINE(7, "神"),
    NONE(9, "无"),
    ;

    companion object {
        fun fromId(id: Int): DuelAttribute = entries.firstOrNull { it.id == id } ?: UNKNOWN
    }
}

internal enum class DuelCardFrameKind(
    val label: String,
    val isMonster: Boolean,
) {
    UNKNOWN("未知", false),
    EFFECT("效果", true),
    NORMAL("通常", true),
    RITUAL("仪式", true),
    FUSION("融合", true),
    SYNCHRO("同调", true),
    XYZ("超量", true),
    LINK("连接", true),
    HYPER("超次元", true),
    SPELL("魔法", false),
    TRAP("陷阱", false),
    ;

    companion object {
        fun fromKindId(kindId: Int): DuelCardFrameKind =
            when {
                kindId == 1 -> EFFECT
                kindId == 2 -> NORMAL
                kindId == 3 -> RITUAL
                kindId == 4 -> FUSION
                kindId == 5 -> SYNCHRO
                kindId == 6 -> XYZ
                kindId == 7 -> LINK
                kindId == 9 -> HYPER
                kindId in 20..29 -> SPELL
                kindId >= 30 -> TRAP
                else -> UNKNOWN
            }
    }
}

internal data class DuelPlayerCounters(
    val countdown: Int = 21,
    val drug: Int = 0,
    val evil: Int = 0,
    val poison: Int = 0,
    val speed: Int = 0,
) {
    val hasAny: Boolean
        get() = countdown != 21 || drug != 0 || evil != 0 || poison != 0
}

internal data class DuelPlayerSummary(
    val name: String,
    val lp: Int,
    val deckCount: Int,
    val handCount: Int,
    val gyCount: Int,
    val banishCount: Int,
    val extraCount: Int = -1,
    val fieldSpellName: String = "",
    val charaNo: Int = -1,
    val avatarIndex: Int = 0,
    val customFace: Boolean = false,
    val altArt: Int = 0,
    val counters: DuelPlayerCounters = DuelPlayerCounters(),
)

internal data class DuelMonsterSlot(
    val isSelf: Boolean,
    val slot: Int,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val position: Int,
    val hidden: Boolean,
    val locked: Boolean,
    val kindId: Int,
    val splitId: Int,
    val attributeId: Int,
    val level: Int,
    val atk: Int,
    val def: Int,
    val baseAtk: Int,
    val baseDef: Int,
    val isTuner: Boolean,
    val xyzMaterials: Int,
    val magicCounter: Int,
    val evilCounter: Int,
    val customCounter: Int,
    val negated: Boolean,
    val cannotActivate: Boolean,
    val berserk: Boolean,
    val touchable: Boolean,
    val canActivate: Boolean,
    val canAttack: Boolean,
    val attacksLeft: Int,
    val maxPart: Boolean,
    val renamed: Boolean,
    val name: String,
) {
    val isEmpty: Boolean get() = cardId <= 0 && !locked
    val isExZone: Boolean get() = slot == EX_LEFT_SLOT || slot == EX_RIGHT_SLOT
    val buttonValue: String get() = (if (isSelf) 2000 + slot else 5000 + slot).toString()
    val frameKind: DuelCardFrameKind get() = DuelCardFrameKind.fromKindId(kindId)
    val attribute: DuelAttribute get() = DuelAttribute.fromId(attributeId)
    val isPendulum: Boolean get() = splitId == 24
    val isDefensePosition: Boolean get() = position == 2 || position == 3
    val isFaceDown: Boolean get() = position == 3
}

internal data class DuelSpellTrapSlot(
    val isSelf: Boolean,
    val slot: Int,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val position: Int,
    val hidden: Boolean,
    val kindId: Int,
    val splitId: Int,
    val negated: Boolean,
    val magicCounter: Int,
    val evilCounter: Int,
    val customCounter: Int,
    val canActivate: Boolean,
    val renamed: Boolean,
    val name: String,
) {
    val isEmpty: Boolean get() = cardId <= 0
    val buttonValue: String get() = (if (isSelf) 3000 + slot else 6000 + slot).toString()
    val frameKind: DuelCardFrameKind get() = DuelCardFrameKind.fromKindId(kindId)
    val isFaceDown: Boolean get() = position >= 2
    val isPendulum: Boolean get() = splitId == 24
}

internal data class DuelPileCard(
    val index: Int,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val kindId: Int,
    val splitId: Int,
    val attributeId: Int,
    val level: Int,
    val atk: Int,
    val def: Int,
    val canActivate: Boolean,
    val canSummon: Boolean,
    val canMaxSummon: Boolean,
    val isRevealed: Boolean,
    val name: String,
) {
    val buttonValue: String get() = index.toString()
    val frameKind: DuelCardFrameKind get() = DuelCardFrameKind.fromKindId(kindId)
    val attribute: DuelAttribute get() = DuelAttribute.fromId(attributeId)
    val isPendulum: Boolean get() = splitId == 24
}

internal data class EraDuelSnapshot(
    val lineUid: Long,
    val turn: Int,
    val isSelfTurn: Boolean,
    val phase: DuelPhase,
    val modeFlag: Int,
    val bottomTab: Int,
    val pageOffset: Int,
    val self: DuelPlayerSummary,
    val opponent: DuelPlayerSummary,
    val selfMonsters: List<DuelMonsterSlot>,
    val oppMonsters: List<DuelMonsterSlot>,
    val selfSpellTraps: List<DuelSpellTrapSlot>,
    val oppSpellTraps: List<DuelSpellTrapSlot>,
    val bottomCards: List<DuelPileCard>,
    val extraActivatable: Boolean,
    val gyActivatable: Boolean,
    val handActivatable: Boolean,
    val chainMode: Int,
    val shortNameMode: Boolean,
    val isRidingDuel: Boolean,
    val ridingBoostReady: Boolean,
    val debugEnabled: Boolean,
    val isEraEventDuel: Boolean,
) {
    val chainModeLabel: String
        get() =
            when (chainMode) {
                0 -> "全"
                1 -> "康"
                else -> "关"
            }

    /** 己方 5 个主怪兽区（槽位 0..4）。 */
    val selfMainMonsters: List<DuelMonsterSlot>
        get() = selfMonsters.take(MAIN_MONSTER_SLOT_COUNT)

    /** 对方 5 个主怪兽区（槽位 0..4）。 */
    val oppMainMonsters: List<DuelMonsterSlot>
        get() = oppMonsters.take(MAIN_MONSTER_SLOT_COUNT)

    /** 中轴左共享 EX 怪兽区（槽位 5，双方互斥占据）。 */
    val sharedLeftEx: DuelMonsterSlot?
        get() =
            selfMonsters.getOrNull(EX_LEFT_SLOT)?.takeUnless { it.isEmpty }
                ?: oppMonsters.getOrNull(EX_LEFT_SLOT)?.takeUnless { it.isEmpty }

    /** 中轴右共享 EX 怪兽区（槽位 6，双方互斥占据）。 */
    val sharedRightEx: DuelMonsterSlot?
        get() =
            selfMonsters.getOrNull(EX_RIGHT_SLOT)?.takeUnless { it.isEmpty }
                ?: oppMonsters.getOrNull(EX_RIGHT_SLOT)?.takeUnless { it.isEmpty }

    val isSelfMaximumActive: Boolean
        get() =
            selfMonsters.getOrNull(1)?.maxPart == true &&
                selfMonsters.getOrNull(2)?.maxPart == true &&
                selfMonsters.getOrNull(3)?.maxPart == true

    val isOppMaximumActive: Boolean
        get() =
            oppMonsters.getOrNull(1)?.maxPart == true &&
                oppMonsters.getOrNull(2)?.maxPart == true &&
                oppMonsters.getOrNull(3)?.maxPart == true
}

internal data class DuelCardInspectState(
    val sourceKind: String,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val owner: String,
    val zone: String,
    val slotIndex: Int,
    val headerTitle: String,
    val detailLines: List<TurnDisplayLine>,
    val actionButtons: List<TurnButtonItem>,
    val enchantButtons: List<TurnButtonItem>,
    val backButton: TurnButtonItem?,
)

internal data class DuelAttackTargetState(
    val attackerSlot: Int,
    val attackerCardId: Int,
    val validOppSlots: Set<Int>,
    val targetButtonsBySlot: Map<Int, TurnButtonItem>,
    val directAttackButton: TurnButtonItem?,
    val directAttackDisabledReason: String?,
    val cancelButton: TurnButtonItem?,
)

internal sealed interface EraDuelUiOverlay {
    data object None : EraDuelUiOverlay

    data class CardInspector(val detail: DuelCardInspectState) : EraDuelUiOverlay

    data class AttackTarget(val state: DuelAttackTargetState) : EraDuelUiOverlay

    data class ChoiceModal(
        val title: String,
        val contextLines: List<TurnDisplayLine>,
        val items: List<TurnButtonItem>,
        val navItems: List<TurnButtonItem>,
        val choiceMeta: Map<String, Pair<Int, String>> = emptyMap(),
    ) : EraDuelUiOverlay

    data class NarrationWait(val lines: List<String>) : EraDuelUiOverlay

    /** 正在堆叠连锁：顶部连锁栈 + 底部实卡连锁确认条（不挡盘面连锁光环）。 */
    data class ChainPrompt(val state: DuelChainPromptState) : EraDuelUiOverlay
}

internal data class EraDuelUiState(
    val active: Boolean,
    val snapshot: EraDuelSnapshot?,
    val overlay: EraDuelUiOverlay,
    val recentLogLines: List<String>,
    val activeChain: DuelChainSnapshot? = null,
    val hasBoardButtons: Boolean = false,
    val awaitingWithoutPrompt: Boolean = false,
)
