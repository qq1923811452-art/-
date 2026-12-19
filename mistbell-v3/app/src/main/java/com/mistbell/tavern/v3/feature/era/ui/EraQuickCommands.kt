package com.mistbell.tavern.v3.feature.era.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.platform.LocalContext

/**
 * 右下角「常用指令」：在指令面板点 ☆ 固定，跨回合、跨启动都保留。
 *
 * 按名字存（不按按钮值），因为同一个「聊天」每回合的 value 可能不同，
 * 甚至会有数字 id 变化；名字是玩家能看见的稳定标识。
 */
internal object EraQuickCommands {
    private const val PREFS = "era_quick"
    private const val KEY = "pinned"

    /** 常用栏最多放 3 个，再多就把胶囊挤爆了。 */
    const val MAX = 3

    fun load(context: Context): List<String> =
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY, emptySet())
            ?.toList()
            .orEmpty()

    fun save(
        context: Context,
        labels: List<String>,
    ) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY, LinkedHashSet(labels.take(MAX)))
            .apply()
    }
}

@Composable
internal fun rememberQuickCommands(): SnapshotStateList<String> {
    val context = LocalContext.current
    return remember { mutableStateListOf<String>().apply { addAll(EraQuickCommands.load(context)) } }
}

/** 固定/取消固定；已满就顶掉最早的一个。 */
internal fun toggleQuickCommand(
    context: Context,
    pinned: SnapshotStateList<String>,
    label: String,
) {
    if (!pinned.remove(label)) {
        pinned.add(label)
        while (pinned.size > EraQuickCommands.MAX) pinned.removeAt(0)
    }
    EraQuickCommands.save(context, pinned.toList())
}
