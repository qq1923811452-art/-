package com.mistbell.tavern.v3.feature.era.engine

/**
 * 指令检索：把玩家的一句话（「去地灵殿」「泡茶」）对到当前回合的按钮上。
 *
 * 这里刻意不依赖向量模型：era 指令表一回合就几十条，字符 bigram 打分已经够用，
 * 而且永远可用、没有加载延迟。等本地 embedding 就绪后可以在这层上面加重新排序，
 * 但兜底逻辑必须能独立工作。
 */
internal object EraCommandSearch {
    data class Hit(
        val item: TurnButtonItem,
        val score: Float,
    )

    /** 「移动」「前往」这类是去目的地的中间步骤，点完要继续找下一跳。 */
    private val BRIDGE_WORDS =
        listOf("移动", "移動", "前往", "去", "进入", "入内", "出门", "离开", "回家", "回房", "返回", "带我去")

    fun rank(
        goal: String,
        items: List<TurnButtonItem>,
    ): List<Hit> {
        val g = normalize(goal)
        if (g.isEmpty()) return emptyList()
        return items
            .map { Hit(it, score(g, normalize(it.label))) }
            .filter { it.score > 0f }
            .sortedByDescending { it.score }
    }

    fun isBridge(label: String): Boolean = BRIDGE_WORDS.any { label.contains(it) }

    private fun normalize(raw: String): String = raw.lowercase().filter { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }

    private fun score(
        goal: String,
        label: String,
    ): Float {
        if (label.isEmpty()) return 0f
        if (label == goal) return 1f
        if (label.contains(goal)) return 0.95f
        if (goal.contains(label) && label.length >= 2) return 0.85f
        val a = bigrams(goal)
        val b = bigrams(label)
        if (a.isEmpty() || b.isEmpty()) return 0f
        val common = a.count { it in b }
        return (2f * common) / (a.size + b.size)
    }

    private fun bigrams(text: String): Set<String> = if (text.length < 2) setOf(text) else text.windowed(2).toSet()
}
