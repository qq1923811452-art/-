@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

internal enum class EraScreenKind {
    TITLE,
    SAVE_LOAD,
    DAILY,
    INTIMATE,
    MOVE_LOCAL,
    MOVE_WORLD,
    SETTINGS,
    CONTENT,
    WAIT_ADVANCE,
    LOADING,

    /** eraOCG2 接触调教（触摸怪兽 / CARD_REACT）专用页 */
    CARD_REACT,

    /** eraOCG2 起床 / 起床被逆推（MORNING_EVENTS / MORNING_COMMUNICATION）事件演出页 */
    MORNING_EVENT,

    /** eraOCG2 推倒 / 逆推（TFLAG 5/70/109、FLAG 2015、Str 1350）演出与交互页 */
    PUSHDOWN_EVENT,
    ;

    val isMainStage: Boolean
        get() = this == DAILY || this == INTIMATE

    val isMoveScreen: Boolean
        get() = this == MOVE_LOCAL || this == MOVE_WORLD

    val isContentOrSettings: Boolean
        get() = this == CONTENT || this == SETTINGS

    val isOcgSpecialScene: Boolean
        get() = this == CARD_REACT || this == MORNING_EVENT || this == PUSHDOWN_EVENT

    /** 计划书约束：内容页/设置/存读档/标题/纯演出不开放 AI 动作；触摸怪兽页允许只读/互动聊天。 */
    val allowsAiActions: Boolean
        get() = isMainStage || isMoveScreen || this == CARD_REACT
}

private val INLINE_ON_OFF_REGEX = Regex("""[\[［(（]\s*(ON|OFF|on|off)\s*[\]］)）]""")

private val INLINE_TOGGLE_EXACT =
    setOf(
        "★", "V", "A", "SM", "侍奉", "性骚扰", "家务",
        "站立式", "锁门", "自室施錠", "施锁", "逆推",
        "自动装备避孕套", "自动喘息", "显示立绘", "显示自机立绘", "立绘显示",
    )

private val CONTENT_COMMAND_IDS =
    setOf(
        429, 481, 490, 626, 641, 770, 771, 801, 803, 804, 805, 811, 812, 816, 991, 993, 998,
    )

private val MAP_SAFE_INFO_IDS =
    setOf(490, 803, 804, 805, 811, 812, 991, 993, 998)

private val MAP_SAFE_INFO_KEYWORDS =
    listOf(
        "所在地察觉", "脏房间察觉", "能力显示", "道具确认",
        "CONFIG", "SETTING", "设置", "设定", "設定", "剧本", "自定义", "自定義",
        "存档", "读档",
    )

private val CONTENT_KEYWORDS =
    listOf(
        "CONFIG", "SETTING", "UPDATE", "设置", "设定", "設定", "自定义", "自定義",
        "剧本", "口上", "DLC", "补丁", "能力", "道具", "物品", "所持",
        "商店", "商城", "兑换", "补给", "购买", "换装", "战备", "配装", "出击", "木桩",
        "存档", "读档", "保存", "读取", "加载",
        "察觉", "确认", "查看", "一览", "详情", "情报", "关系",
        "相册", "日历", "收集", "胖次", "成就", "图鉴", "履历",
        "任务", "委托", "帮助", "说明", "使用魔法", "魔法DLC", "魔导",
        "立绘种类", "显示设定", "立绘设定", "背景音乐", "背景图片",
        "回到标题", "返回标题",
    )

private val SETTINGS_BUTTON_HINTS =
    listOf(
        "CONFIG", "SETTING", "魔法DLC", "实用设置", "设定完毕", "設定完了",
        "能力编辑", "素质编辑", "种族编辑", "跳转首页", "跳转尾页",
        "角色剧本", "口上", "背景音乐", "背景图片", "立绘显示设定",
    )

private val SETTINGS_CONTEXT_HINTS =
    listOf(
        "自定义你的角色", "CONFIG", "SETTING", "魔法DLC", "实用设置",
        "角色剧本", "口上", "系统设定", "补丁设定",
    )

private val EXACT_DAILY_LABELS =
    setOf(
        "移动", "移動", "散步", "散歩", "会话", "聊天", "会話",
        "泡茶", "扫除", "掃除", "休憩", "外出", "闲逛", "等待",
    )

private val DAILY_ANCHOR_KEYWORDS =
    listOf(
        "移动", "移動", "散步", "散歩", "会话", "聊天", "能力显示",
        "扫除", "掃除", "休憩", "泡茶", "闲逛", "等待", "时间停止",
    )

private fun normalizeCmdLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .trim()

/** 是否会切入新内容页/设置页/存读档页，点选后必须自动收起所有指令面板。 */
internal fun isContentOpeningCommand(
    item: TurnButtonItem,
    fromMap: Boolean = false,
): Boolean {
    val raw = item.label.trim()
    val clean = normalizeCmdLabel(raw)
    if (clean.isEmpty()) return false
    val id = item.button.value.trim().toIntOrNull()

    // 带 [ON]/[OFF] 的内联开关除非明确指向 CONFIG/设置页，否则不视作内容跳转
    if (INLINE_ON_OFF_REGEX.containsMatchIn(raw) &&
        !clean.contains("CONFIG", ignoreCase = true) &&
        !clean.contains("SETTING", ignoreCase = true) &&
        !clean.contains("设置") &&
        !clean.contains("设定") &&
        !clean.contains("設定")
    ) {
        return false
    }

    if (fromMap) {
        if (raw.startsWith("@MBMAP|") || (id != null && id in 10001..29999)) return false
        if (id != null && (id in MAP_SAFE_INFO_IDS || id == 10000)) return true
        return MAP_SAFE_INFO_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
    }

    if (id != null && isContentCommandId(id)) {
        return true
    }
    return CONTENT_KEYWORDS.any { clean.contains(it, ignoreCase = true) }
}

private fun isContentCommandId(id: Int): Boolean {
    if (id in CONTENT_COMMAND_IDS || id in 460..464) return true
    return id in 951..982 || id in 9500..9599 || id in 10000..10999
}

/** 仅用于面板内就地切换而不离开当前页的纯状态开关（保留 Hub/魔导书开启）。 */
internal fun isPureInlineToggle(item: TurnButtonItem): Boolean {
    if (isContentOpeningCommand(item)) return false
    val raw = item.label.trim()
    val clean = normalizeCmdLabel(raw)
    if (INLINE_ON_OFF_REGEX.containsMatchIn(raw)) return true
    if (clean in INLINE_TOGGLE_EXACT) return true
    return clean.contains("差分") && !clean.contains("设定") && !clean.contains("设置")
}

internal fun isIntimateStageButtons(buttons: List<TurnButtonItem>): Boolean =
    buttons.any {
        val v = it.button.value.trim()
        val l = it.label.trim()
        val isSettingOrToggle =
            INLINE_ON_OFF_REGEX.containsMatchIn(l) ||
                l.contains("设置") || l.contains("设定") || l.contains("設定") ||
                l.contains("开关") || l.contains("门槛") || l.contains("避孕") || l.contains("倍率")
        !isSettingOrToggle &&
            (
                l.contains("结束幽会") || l.contains("退出幽会") || l.contains("停止幽会") ||
                    l == "幽会" || l.contains("解除推倒") ||
                    l.contains("离开被窝") || l.contains("停止猥亵") ||
                    (v == "850" && l == "挣脱") || (v == "360" && l.contains("任凭摆布"))
            )
    }

/**
 * 严格判定日常主舞台，避免能力页（多个含“能力”按钮）或设置页（选项编号巧合为 300/400）被误判为日常 Dock。
 */
internal fun isDailyStageButtons(
    dockButtons: List<TurnButtonItem>,
    allButtons: List<TurnButtonItem>,
): Boolean {
    if (dockButtons.isEmpty()) return false
    if (allButtons.any { btn ->
            val l = btn.label.trim()
            l.contains("设定完毕") || l.contains("設定完了") ||
                l.contains("魔法DLC") || l.contains("实用设置") ||
                l.contains("回到标题") || l.contains("返回标题")
        }
    ) {
        return false
    }

    var verifiedCoreHits = 0
    var exactLabelHits = 0
    val matchedAnchors = HashSet<String>()

    for (item in dockButtons) {
        val v = item.button.value.trim()
        val l = normalizeCmdLabel(item.label)
        val isCore =
            (v == "300" && (l.contains("会话") || l.contains("聊天") || l.contains("会話"))) ||
                (v == "301" && l.contains("泡茶")) ||
                (v == "302" && (l.contains("身体") || l.contains("接触") || l.contains("スキンシップ"))) ||
                (v == "350" && (l.contains("推倒") || l.contains("押し倒"))) ||
                (v == "351" && (l.contains("同行") || l.contains("带出去"))) ||
                (v == "400" && (l == "移动" || l == "移動")) ||
                (v == "403" && (l.contains("休憩") || l.contains("休息"))) ||
                (v == "405" && l.contains("外出")) ||
                (v == "410" && (l.contains("扫除") || l.contains("掃除"))) ||
                (v == "490" && l.contains("道具")) ||
                (v == "604" && (l == "散步" || l == "散歩"))
        if (isCore) verifiedCoreHits++
        if (l in EXACT_DAILY_LABELS) exactLabelHits++
        for (kw in DAILY_ANCHOR_KEYWORDS) {
            if (l.contains(kw)) {
                matchedAnchors += kw
                break
            }
        }
    }

    return verifiedCoreHits >= 2 ||
        (verifiedCoreHits >= 1 && matchedAnchors.size >= 2) ||
        exactLabelHits >= 2 ||
        matchedAnchors.size >= 3
}

internal fun isTitleScreenButtons(
    allButtons: List<TurnButtonItem>,
    hud: EraHud,
): Boolean =
    hud.place.isNullOrBlank() && hud.clock.isNullOrBlank() &&
        allButtons.any {
            val l = it.label.trim()
            l == "最初开始" || l == "最初開始" || l == "开始游戏" || l == "開始ゲーム" ||
                l == "继续游戏" || l == "读取存档" || l == "加载存档" ||
                l == "ロード" || l.startsWith("最初") || l.startsWith("从最初")
        }

internal fun isSettingsScreen(
    contextLines: List<TurnDisplayLine>,
    items: List<TurnButtonItem>,
): Boolean {
    if (items.any { item -> SETTINGS_BUTTON_HINTS.any { item.label.contains(it, ignoreCase = true) } }) {
        return true
    }
    val settingCount =
        items.count { item ->
            val l = item.label
            l.contains("设定") || l.contains("設定") || l.contains("设置") || l.contains("补丁") || l.contains("DLC", true)
        }
    if (settingCount >= 2) return true
    val joined =
        contextLines.joinToString("\n") { line ->
            line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
        }
    return SETTINGS_CONTEXT_HINTS.any { joined.contains(it, ignoreCase = true) }
}

private fun isReadableContentWait(richContextLines: List<TurnDisplayLine>): Boolean {
    if (richContextLines.isEmpty()) return false
    if (richContextLines.size >= 2) return true
    val onlyLine =
        richContextLines.first().entries.joinToString("") { e ->
            e.segments.joinToString("") { it.text }
        }.trim()
    val hasSpeechQuotes =
        (onlyLine.contains("「") && onlyLine.contains("」")) ||
            (onlyLine.contains("『") && onlyLine.contains("』")) ||
            (onlyLine.contains("“") && onlyLine.contains("”"))
    return !hasSpeechQuotes && onlyLine.length >= 4
}

internal fun classifyEraScreenKind(
    allButtons: List<TurnButtonItem>,
    dockButtons: List<TurnButtonItem>,
    synthesizedTextItems: List<TurnButtonItem>,
    richContextLines: List<TurnDisplayLine>,
    hud: EraHud,
    awaiting: TurnAwaiting?,
    pendingContentCommand: Boolean,
    ocgSceneType: com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType =
        com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType.NONE,
): EraScreenKind {
    if (awaiting == null || awaiting.isEnded) return EraScreenKind.LOADING

    if (isTitleScreenButtons(allButtons, hud)) return EraScreenKind.TITLE
    if (looksLikeSaveScreen(allButtons)) return EraScreenKind.SAVE_LOAD

    // eraOCG2 专用场景（由 EraOcgSceneParser 已排除 TITLE / SAVE / 新决斗帧 / 常规 DAILY / 全量 INTIMATE / 道具房间列表）
    when (ocgSceneType) {
        com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType.CARD_REACT ->
            return EraScreenKind.CARD_REACT
        com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType.MORNING_EVENT ->
            return EraScreenKind.MORNING_EVENT
        com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType.PUSHDOWN_EVENT ->
            return EraScreenKind.PUSHDOWN_EVENT
        com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType.NONE -> Unit
    }

    if (awaiting.isTapToAdvance && allButtons.isEmpty()) {
        return if (pendingContentCommand && isReadableContentWait(richContextLines)) {
            EraScreenKind.CONTENT
        } else {
            EraScreenKind.WAIT_ADVANCE
        }
    }

    if (isIntimateStageButtons(allButtons)) return EraScreenKind.INTIMATE
    if (isDailyStageButtons(dockButtons, allButtons)) return EraScreenKind.DAILY
    if (isResidenceSelectScreen(allButtons, richContextLines)) return EraScreenKind.CONTENT
    if (looksLikeItemOrRoomListScreen(allButtons, richContextLines)) return EraScreenKind.CONTENT
    if (detectWorldRegionList(allButtons)) return EraScreenKind.MOVE_WORLD
    if (isMoveNavigationScreen(allButtons, richContextLines)) return EraScreenKind.MOVE_LOCAL

    val menuItems = if (synthesizedTextItems.isEmpty()) allButtons else synthesizedTextItems + allButtons
    if (menuItems.isNotEmpty()) {
        return if (isSettingsScreen(richContextLines, menuItems)) {
            EraScreenKind.SETTINGS
        } else {
            EraScreenKind.CONTENT
        }
    }

    if (pendingContentCommand && isReadableContentWait(richContextLines)) {
        return EraScreenKind.CONTENT
    }
    return EraScreenKind.LOADING
}
