@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.chat

/**
 * 记录玩家近期在 Era 舞台上亲手执行的操作（点击指令、触摸立绘、移动地点）及最近一次指令编号，
 * 供 EraChatContextBuilder 与 EraKojoExtractor 同步注入 Prompt 并匹配对应 COM 口上。
 */
internal object EraPlayerActionLog {
    private const val MAX_RECORDS = 8
    private val records = ArrayDeque<String>(MAX_RECORDS)

    @Volatile
    var lastCommandId: Int? = null
        private set

    @Synchronized
    fun recordCommand(
        clock: String?,
        targetName: String?,
        commandLabel: String,
        commandValue: String? = null,
    ) {
        val clean =
            commandLabel.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removePrefix("[+]")
                .removePrefix("[-]")
                .replace("（子选单）", "")
                .replace("(子选单)", "")
                .trim()
        if (clean.isEmpty() || IGNORED_COMMANDS.any { clean.contains(it, ignoreCase = true) }) return
        val parsedId = commandValue?.trim()?.toIntOrNull()
        if (parsedId != null && parsedId in 0..999) {
            lastCommandId = parsedId
        }
        val prefix = clock?.takeIf(String::isNotBlank)?.let { "[$it] " }.orEmpty()
        val targetPart = targetName?.takeIf(String::isNotBlank)?.let { "对「$it」" }.orEmpty()
        append("${prefix}玩家${targetPart}点击执行了指令【$clean】")
    }

    @Synchronized
    fun recordTouch(
        clock: String?,
        targetName: String?,
        zoneTitle: String,
        actionLabel: String,
    ) {
        val target = targetName?.takeIf(String::isNotBlank) ?: "角色"
        val prefix = clock?.takeIf(String::isNotBlank)?.let { "[$it] " }.orEmpty()
        append("${prefix}玩家触碰了「$target」的【$zoneTitle】（$actionLabel）")
    }

    @Synchronized
    fun recordMove(
        clock: String?,
        placeName: String,
    ) {
        val clean = placeName.trim()
        if (clean.isEmpty()) return
        val prefix = clock?.takeIf(String::isNotBlank)?.let { "[$it] " }.orEmpty()
        append("${prefix}玩家移动到了【$clean】")
    }

    @Synchronized
    fun recent(limit: Int = 6): List<String> = records.takeLast(limit.coerceAtLeast(0))

    @Synchronized
    fun clear() {
        records.clear()
        lastCommandId = null
    }

    private fun append(entry: String) {
        if (records.lastOrNull() == entry) return
        if (records.size >= MAX_RECORDS) records.removeFirst()
        records.addLast(entry)
    }

    private val IGNORED_COMMANDS =
        listOf(
            "能力显示", "道具确认", "污渍显示", "变更对象", "即时存档", "快速读档",
            "存档", "读档", "CONFIG", "SETTING", "设置", "设定", "設定",
            "日历", "查看相册", "测定仪", "返回", "取消", "退出", "上一页", "下一页",
        )
}
