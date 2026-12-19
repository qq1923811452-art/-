@file:Suppress("MagicNumber", "LongMethod", "CyclomaticComplexMethod", "LongParameterList", "ReturnCount")

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.ui.graphics.Color
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem

internal enum class HubPageId(val title: String, val accent: Color) {
    SOCIAL("1·社交", Color(0xFFD9B664)),
    INTIMATE_DAILY("2·亲密", Color(0xFFF472B6)),
    LIFE("3·生活", Color(0xFF34D399)),
    MAGIC("4·魔法", Color(0xFF5CE1E6)),
    ITEMS("5·道具", Color(0xFFFBBF24)),
    ABILITY_CAST("6·人物", Color(0xFFA78BFA)),
    SYSTEM("7·系统", Color(0xFF93C5FD)),
    LOVE_CARESS("1·爱抚", Color(0xFFF472B6)),
    LOVE_POSE("2·体位", Color(0xFFFF85B3)),
    LOVE_SERVICE("3·侍奉", Color(0xFFFF9EBB)),
    LOVE_TOY("4·情趣", Color(0xFFC084FC)),
    LOVE_SYSTEM("5·开关", Color(0xFFA78BFA)),
}

internal enum class EraGameKind { ERATW, ERABLUE, OCG }

internal fun detectEraGameKind(hint: String?): EraGameKind {
    val h = hint.orEmpty().lowercase()
    return when {
        h.contains("erablue") -> EraGameKind.ERABLUE
        h.contains("ocg") -> EraGameKind.OCG
        else -> EraGameKind.ERATW
    }
}

internal fun isMovementCommand(
    kind: EraGameKind,
    id: Int?,
    label: String,
): Boolean {
    val l = label.trim()
    val isExactMoveLabel = l == "移动" || l == "移動" || l == "外出" || l == "散歩" || l == "散步"
    // 9xx 常被各类 era 游戏/MOD 用作自定义指令（如测试补给、战备等），禁止仅凭编号误判为移动/跨区指令
    if (id != null && id in 900..999) {
        return isExactMoveLabel
    }
    val moveById =
        when (kind) {
            EraGameKind.ERATW -> id in setOf(400, 405, 604, 605, 464, 697, 698, 699)
            EraGameKind.ERABLUE -> id in setOf(400, 401, 417, 601)
            EraGameKind.OCG -> id in setOf(400, 435, 460, 465, 472, 600, 601, 610)
        }
    return moveById || isExactMoveLabel
}

private val MOVE_ROOM_TIME_REGEX = Regex("""\d+\s*分$""")

/** 判定当前按钮列表是否处于 @COM400 / 跨区域移动画面 */
internal fun looksLikeMoveScreen(items: List<TurnButtonItem>): Boolean {
    if (items.isEmpty()) return false
    val isDailyScreen =
        items.any {
            val v = it.button.value.trim()
            val l = it.label.trim()
            v in setOf("300", "803", "804", "10000") || l.contains("CONFIG") || l.contains("SETTING")
        }
    if (isDailyScreen) return false
    if (looksLikeItemOrRoomListScreen(items, emptyList<String>())) return false
    if (isMoveNavigationScreen(items) || detectWorldRegionList(items)) return true
    if (items.any { it.label.contains("移动至其他地域") || it.label.contains("他の地域") }) {
        return true
    }
    val timeRooms = items.count { MOVE_ROOM_TIME_REGEX.containsMatchIn(it.label.trim()) }
    return timeRooms >= 2 && items.any { it.isMapCancelOrBack() }
}

internal enum class HubNestedLevel3 { NONE, SUMMON, LOGS }

internal val DAILY_HUB_PAGES =
    listOf(
        HubPageId.SOCIAL,
        HubPageId.INTIMATE_DAILY,
        HubPageId.LIFE,
        HubPageId.MAGIC,
        HubPageId.ITEMS,
        HubPageId.ABILITY_CAST,
        HubPageId.SYSTEM,
    )

internal val INTIMATE_HUB_PAGES =
    listOf(HubPageId.LOVE_CARESS, HubPageId.LOVE_POSE, HubPageId.LOVE_SERVICE, HubPageId.LOVE_TOY, HubPageId.LOVE_SYSTEM)

@Suppress("ComplexCondition")
internal fun hubPageForCommand(
    item: TurnButtonItem,
    intimate: Boolean,
    kind: EraGameKind = EraGameKind.ERATW,
): HubPageId {
    val clean = item.label.trim().removeSurrounding("[", "]").removeSurrounding("［", "］").trim()
    val id = item.button.value.trim().toIntOrNull()
    if (intimate) {
        if (isPageTab(item.label) || isStateToggle(item.label) || clean.contains("CONFIG") || clean.contains("SETTING") ||
            clean.contains("结束幽会") || clean.contains("解除推倒") || clean.contains("离开被窝") ||
            clean.contains("停止猥亵") || clean.contains("时间停止") || clean.contains("催眠发动") ||
            id in 800..819 || (kind == EraGameKind.ERATW && id in 991..10999)
        ) {
            return HubPageId.LOVE_SYSTEM
        }
        return when {
            id in 60..79 || id in 90..139 || id == 9228 -> HubPageId.LOVE_POSE
            id in 80..89 ||
                clean.contains("口交") || clean.contains("手淫") ||
                clean.contains("乳交") || clean.contains("足交") || clean.contains("侍奉") -> HubPageId.LOVE_SERVICE
            id in 40..59 || id in 140..199 || id in 429..490 || id in 820..826 || id == 9012 ||
                clean.contains("按摩") || clean.contains("振动") ||
                clean.contains("避孕套") || clean.contains("换装") -> HubPageId.LOVE_TOY
            else -> HubPageId.LOVE_CARESS
        }
    }
    if (isStateToggle(item.label) || isPageTab(item.label) || clean.contains("CONFIG") || clean.contains("SETTING") ||
        clean.contains("设置") || clean.contains("設定") || clean.contains("存档") || clean.contains("读档") ||
        clean.contains("UPDATE") || (id != null && (id >= 10000 || id == 991 || id == 998))
    ) {
        return HubPageId.SYSTEM
    }
    if (id in listOf(803, 804, 811, 812) || (id != null && id in 1001..1999) ||
        clean.contains("能力显示") || clean.contains("察觉") ||
        clean == "你" || clean == "舞" || (id == null && clean.length == 1)
    ) {
        return HubPageId.ABILITY_CAST
    }
    if (id in listOf(490, 805, 429, 460, 461, 462, 463, 464, 481) ||
        clean.contains("道具") || clean.contains("所持") || clean.contains("换装") ||
        clean.contains("战备") || clean.contains("配装") || clean.contains("补给") ||
        clean.contains("相机") || clean.contains("摄像") || clean.contains("相册") ||
        clean.contains("买") || clean.contains("购买")
    ) {
        return HubPageId.ITEMS
    }
    if (id in 950..982 || id in 9500..9599 || id in listOf(355, 996) ||
        (id == 995 && (clean.contains("时停") || clean.contains("魔法"))) ||
        clean.contains("魔法") || clean.contains("咏唱") || clean.contains("隙间") ||
        clean.contains("星灵权能") ||
        clean.contains("时间停止") || clean.contains("时停") || clean.contains("催眠")
    ) {
        return HubPageId.MAGIC
    }
    // [302] 邀请同行/解除同行 优先归入社交/互动分页
    if (clean.contains("同行")) {
        return HubPageId.SOCIAL
    }
    // 关键修复：日常模式下去掉 id in 0..25，避免 @COM400 的 1..25 号房间被误归入「2·亲密」
    if (id in listOf(302, 310, 311, 312, 330, 350, 353, 354, 356) || id in 313..323 || id in 820..826 ||
        listOf("推倒", "阴暗", "亲密", "接吻", "拥抱", "掀裙", "摸屁股", "身体接触", "膝枕").any {
            clean.contains(it)
        }
    ) {
        return HubPageId.INTIMATE_DAILY
    }
    if (id in 401..403 || id in 410..428 || id in 430..459 || id in 470..484 || id in 495..496 ||
        listOf("扫除", "料理", "吃饭", "休憩", "锻炼", "学习", "演奏", "钓鱼", "采集", "收音机", "眺望").any {
            clean.contains(it)
        }
    ) {
        return HubPageId.LIFE
    }
    val isReturnHome = clean.contains("归途") || clean.contains("帰路")
    val isMoveOrSysId = id in setOf(400, 405, 604, 605, 770, 771, 801, 816, 993, 999)
    if (isMoveOrSysId || clean in setOf("移动", "移動", "散步", "散歩", "外出") || isReturnHome) {
        return HubPageId.SYSTEM
    }
    return HubPageId.SOCIAL
}
