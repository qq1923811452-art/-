@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraClothingState
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
import com.mistbell.tavern.v3.feature.era.ui.PortraitHitZone

internal enum class OcgSpecialSceneType {
    NONE,
    CARD_REACT,
    MORNING_EVENT,
    PUSHDOWN_EVENT,
}

/** 接触调教身体热区（与 PortraitHitZone 双向映射，并细化调教部位语义）。 */
internal enum class OcgTouchBodyPart(
    val title: String,
    val shortLabel: String,
    val hitZone: PortraitHitZone,
    val anchorX: Float,
    val anchorY: Float,
    val matchKeywords: List<String>,
) {
    HEAD(
        title = "头部 · 发梢",
        shortLabel = "头部",
        hitZone = PortraitHitZone.HEAD,
        anchorX = 0.50f,
        anchorY = 0.14f,
        matchKeywords = listOf("摸头", "头", "发", "梳", "耳", "颈", "角", "顺毛"),
    ),
    FACE(
        title = "脸颊 · 唇舌",
        shortLabel = "唇颊",
        hitZone = PortraitHitZone.CHEEK,
        anchorX = 0.50f,
        anchorY = 0.25f,
        matchKeywords = listOf("吻", "接吻", "亲", "唇", "嘴", "口", "舌", "脸", "颊", "口交", "含", "舔", "会话", "说话", "耳语"),
    ),
    CHEST(
        title = "胸口 · 敏感带",
        shortLabel = "胸部",
        hitZone = PortraitHitZone.BUST,
        anchorX = 0.50f,
        anchorY = 0.42f,
        matchKeywords = listOf("胸", "乳", "揉", "吸", "夹", "胸爱抚", "心口", "乳头", "乳房", "胸交"),
    ),
    HANDS(
        title = "手腕 · 拥抱",
        shortLabel = "手腰",
        hitZone = PortraitHitZone.HANDS,
        anchorX = 0.26f,
        anchorY = 0.52f,
        matchKeywords = listOf("手", "拥抱", "抱", "牵", "腰", "触", "爱抚", "身体接触", "侍奉", "手淫", "脱", "衣", "换装"),
    ),
    LOWER(
        title = "裙摆 · 秘处",
        shortLabel = "下身",
        hitZone = PortraitHitZone.SKIRT,
        anchorX = 0.50f,
        anchorY = 0.68f,
        matchKeywords =
            listOf(
                "正常位", "后背", "骑乘", "座位", "面对面", "背面", "立位", "屈曲", "侧位", "体位",
                "插入", "抽插", "中出", "素股", "阴", "膣", "穴", "指", "肛", "脚", "足",
                "跳蛋", "振动", "屁股", "臀", "裙", "秘处", "股", "腿",
            ),
    ),
    ;

    companion object {
        fun fromHitZone(zone: PortraitHitZone): OcgTouchBodyPart = entries.firstOrNull { it.hitZone == zone } ?: HEAD
    }
}

/** 接触调教命令分类标签。 */
internal enum class OcgTouchActionTab(val label: String) {
    ALL("全部"),
    PART("部位推荐"),
    CARESS("爱抚亲密"),
    SERVICE("侍奉深入"),
    CLOTHES("衣着姿态"),
    SYSTEM("状态差分"),
}

/** 触摸怪兽（CARD_REACT）专用页面状态。 */
internal data class OcgCardReactUiState(
    val sceneUid: Long,
    val charaName: String,
    val charaNo: Int,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val diffIndex: Int,
    val slot: Int,
    val isSelfMonster: Boolean,
    val favorText: String?,
    val staminaCur: Int?,
    val staminaMax: Int?,
    val energyCur: Int?,
    val energyMax: Int?,
    val arousal: Int,
    val emotionStars: Int,
    val reasonStars: Int,
    val clothingState: EraClothingState,
    val clothesTop: String?,
    val clothesBottom: String?,
    val expression: EraExpression,
    val palams: List<Pair<String, Int>>,
    val marks: List<String>,
    val specialStates: List<String>,
    val lastActionResult: String?,
    val statDeltas: List<String>,
    val spokenLines: List<String>,
    val narrativeLines: List<String>,
    val actionButtons: List<TurnButtonItem>,
    val systemButtons: List<TurnButtonItem>,
    val diffToggleButtons: List<TurnButtonItem>,
    val returnToDuelButton: TurnButtonItem?,
    /** 置顶主导权 / 脱身核心指令（取回主导位、夺回主导权、解除推倒、挣脱、停止调教等，永不埋入滚动区）。 */
    val takeControlButtons: List<TurnButtonItem> = emptyList(),
    /** 快捷重复指令（<上次调教指令: ...> / <上上次调教指令: ...>）。 */
    val quickRepeatButtons: List<TurnButtonItem> = emptyList(),
    /** 是否处于被逆推/失去主导位状态（用于顶部徽标与高亮色自适应）。 */
    val isReversedControl: Boolean = false,
    val awaitingTapAdvance: Boolean,
    val fromProtocol: Boolean,
)

/** 剧本台词条（用于起床事件 & 推倒演出）。 */
internal data class OcgScriptBeat(
    val uid: Long,
    val speaker: String?,
    val text: String,
    val isDialogue: Boolean,
    val isSystemNotice: Boolean = false,
)

/** 起床事件（MORNING_EVENTS / MORNING_COMMUNICATION）专用演出状态。 */
internal data class OcgMorningEventUiState(
    val sceneUid: Long,
    val title: String,
    val dateText: String?,
    val clockText: String?,
    val placeText: String?,
    val charaName: String,
    val charaNo: Int,
    val altArt: Int,
    val diffIndex: Int,
    val favorText: String?,
    val isReversePushdown: Boolean,
    val pushdownFlagT5: Int,
    val cannotPushdownT70: Int,
    val pushedStartTimeT109: Int,
    val globalPushdownF2015: Int,
    val expression: EraExpression,
    val clothingState: EraClothingState,
    val beats: List<OcgScriptBeat>,
    val choiceButtons: List<TurnButtonItem>,
    val diffToggleButtons: List<TurnButtonItem>,
    val awaitingTapAdvance: Boolean,
    val fromProtocol: Boolean,
)

/** 推倒主导方态势。 */
internal enum class OcgPushdownRole(val label: String) {
    INITIATING("推倒判定"),
    PLAYER_DOM("主动推倒"),
    REVERSE_DOM("被逆推中"),
    REFUSED("无法推倒"),
}

/** 推倒（TFLAG 5/70/109、FLAG 2015、Str 1350）专用演出与交互状态。 */
internal data class OcgPushdownUiState(
    val sceneUid: Long,
    val role: OcgPushdownRole,
    val str1350Label: String,
    val charaName: String,
    val charaNo: Int,
    val altArt: Int,
    val diffIndex: Int,
    val favorText: String?,
    val trustText: String?,
    val desireValue: Int?,
    val emotionStars: Int,
    val reasonStars: Int,
    val pushdownFlagT5: Int,
    val cannotPushdownT70: Int,
    val pushedStartTimeT109: Int,
    val currentTimeMin: Int?,
    val globalPushdownF2015: Int,
    /** 0..100：协议直接提供或由好感/欲求/理性/情绪/TFLAG70综合推导的推倒/逆推概率估计。 */
    val estimatedChancePct: Int,
    val chanceBoostedHint: Boolean,
    val refuseReason: String?,
    val expression: EraExpression,
    val clothingState: EraClothingState,
    val statDeltas: List<String>,
    val specialStates: List<String>,
    val beats: List<OcgScriptBeat>,
    val primaryButtons: List<TurnButtonItem>,
    val secondaryButtons: List<TurnButtonItem>,
    val diffToggleButtons: List<TurnButtonItem>,
    val awaitingTapAdvance: Boolean,
    val fromProtocol: Boolean,
)

/** 汇总解析结果（与 EraPlayScreen 顶层状态同步）。 */
internal data class EraOcgSpecialSceneState(
    val type: OcgSpecialSceneType = OcgSpecialSceneType.NONE,
    val cardReact: OcgCardReactUiState? = null,
    val morningEvent: OcgMorningEventUiState? = null,
    val pushdownEvent: OcgPushdownUiState? = null,
    val rawTailLines: List<TurnDisplayLine> = emptyList(),
) {
    val isActive: Boolean get() = type != OcgSpecialSceneType.NONE
}

internal data class OcgParsedProtocolFrame(
    val type: OcgSpecialSceneType,
    val uid: Long,
    val fields: List<String>,
)
