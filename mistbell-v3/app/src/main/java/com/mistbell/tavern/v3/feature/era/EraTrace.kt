package com.mistbell.tavern.v3.feature.era

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极轻量的面包屑：只在内存里留最后 40 条「走到哪一步了」。
 *
 * 崩溃处理器会把它和堆栈一起写进 Download 里的崩溃文件，
 * 用来判断是死在立绘、状态栏、台词框还是指令弹层 —— 堆栈有时候只给到
 * `Compose` 内部，看不出是哪个块。
 */
internal object EraTrace {
    private const val MAX_LINES = 40

    private val lines = ArrayDeque<String>(MAX_LINES)

    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun mark(stage: String) {
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast("${stamp.format(Date())} $stage")
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
