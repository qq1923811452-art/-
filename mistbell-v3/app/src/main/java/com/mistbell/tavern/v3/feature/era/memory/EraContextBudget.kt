@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.memory

import android.content.Context
import com.mistbell.tavern.v3.feature.chat.ChatMessageRichText
import com.mistbell.tavern.v3.feature.chat.GroupPromptAssembler
import com.mistbell.tavern.v3.feature.chat.PersistedChatMessage
import com.mistbell.tavern.v3.feature.chat.PromptMessage
import com.mistbell.tavern.v3.feature.chat.PromptRole

/**
 * EraTW 专属三档上下文预算配置（按 UTF-16 字符预算分配各层配额，适配 Era 短对话高互动节奏）：
 * - 独立持久化在 SharedPreferences("mistbell-era-chat-prefs")，绝不触碰原版聊天设置。
 */
internal enum class EraReplyLengthPreset(
    val chipLabel: String,
    val minChars: Int,
    val maxChars: Int,
    val maxTokensCap: Int,
    val promptRule: String,
) {
    SHORT_150(
        chipLabel = "✍150字",
        minChars = 80,
        maxChars = 220,
        maxTokensCap = 600,
        promptRule =
            "本次回复请控制在 80～220 字之间（1～2 段简明传神的动作神态描写 + 1～3 句「」台词），轻快自然，点到为止。",
    ),
    MEDIUM_400(
        chipLabel = "✍400字",
        minChars = 300,
        maxChars = 520,
        maxTokensCap = 1_250,
        promptRule =
            "本次回复请保持在 300～520 字之间（2～3 段细腻的动作、肌肤触感、呼吸声息与神态变化描写 + 2～4 句有来回张力的「」台词），" +
                "把当前互动的过程与身体反应细腻写透，不要草草几句收尾，也不要灌水凑字。",
    ),
    LONG_800(
        chipLabel = "✍800字",
        minChars = 600,
        maxChars = 950,
        maxTokensCap = 2_400,
        promptRule =
            "本次回复请充分展开至 600～950 字之间（3～5 段深度沉浸的肢体交缠、感官细节、微表情、环境氛围与多轮渐进的「」台词），" +
                "完整展现角色在当前状态下的情绪递进与身体反馈，在未达到目标篇幅前不要提前收尾。",
    ),
    FREE(
        chipLabel = "✍自由",
        minChars = 200,
        maxChars = 1_200,
        maxTokensCap = 3_200,
        promptRule =
            "本次回复不设固定字数上限，请根据当前剧情张力与互动深度自然展开，兼顾细腻动作感官描写与生动的「」台词。",
    ),
    ;

    fun next(): EraReplyLengthPreset =
        when (this) {
            SHORT_150 -> MEDIUM_400
            MEDIUM_400 -> LONG_800
            LONG_800 -> FREE
            FREE -> SHORT_150
        }
}

internal enum class EraContextBudgetTier(
    val shortLabel: String,
    val hotHistoryMaxChars: Int,
    val hotHistoryMaxMessages: Int,
    val coldSummaryMaxChars: Int,
    val personaMaxChars: Int,
    val kojoVoiceMaxChars: Int,
    val kojoDynamicMaxChars: Int,
    val narrativeMaxChars: Int,
    val playerActionsMaxChars: Int,
    val memoryMaxChars: Int,
) {
    COMPACT(
        shortLabel = "4K",
        hotHistoryMaxChars = 1_800,
        hotHistoryMaxMessages = 24,
        coldSummaryMaxChars = 420,
        personaMaxChars = 360,
        kojoVoiceMaxChars = 280,
        kojoDynamicMaxChars = 360,
        narrativeMaxChars = 420,
        playerActionsMaxChars = 220,
        memoryMaxChars = 450,
    ),
    BALANCED(
        shortLabel = "8K",
        hotHistoryMaxChars = 3_600,
        hotHistoryMaxMessages = 36,
        coldSummaryMaxChars = 860,
        personaMaxChars = 600,
        kojoVoiceMaxChars = 460,
        kojoDynamicMaxChars = 680,
        narrativeMaxChars = 720,
        playerActionsMaxChars = 320,
        memoryMaxChars = 850,
    ),
    IMMERSIVE(
        shortLabel = "14K",
        hotHistoryMaxChars = 6_800,
        hotHistoryMaxMessages = 54,
        coldSummaryMaxChars = 1_500,
        personaMaxChars = 960,
        kojoVoiceMaxChars = 720,
        kojoDynamicMaxChars = 1_100,
        narrativeMaxChars = 1_150,
        playerActionsMaxChars = 420,
        memoryMaxChars = 1_400,
    ),
    ;

    fun next(): EraContextBudgetTier =
        when (this) {
            COMPACT -> BALANCED
            BALANCED -> IMMERSIVE
            IMMERSIVE -> COMPACT
        }
}

internal object EraChatFeaturePrefs {
    private const val PREFS_NAME = "mistbell-era-chat-prefs"
    private const val KEY_BUDGET_TIER = "context_budget_tier"
    private const val KEY_KOJO_ENABLED = "kojo_injection_enabled"
    private const val KEY_AUTO_REACT = "auto_react_stage_commands"

    fun loadBudgetTier(context: Context): EraContextBudgetTier {
        val raw =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_BUDGET_TIER, null)
        return runCatching { raw?.let(EraContextBudgetTier::valueOf) }.getOrNull()
            ?: EraContextBudgetTier.BALANCED
    }

    private const val KEY_REPLY_LENGTH_PRESET = "reply_length_preset"

    fun loadReplyLengthPreset(context: Context): EraReplyLengthPreset {
        val raw =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_REPLY_LENGTH_PRESET, null)
        return runCatching { raw?.let(EraReplyLengthPreset::valueOf) }.getOrNull()
            ?: EraReplyLengthPreset.MEDIUM_400
    }

    fun saveReplyLengthPreset(
        context: Context,
        preset: EraReplyLengthPreset,
    ) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REPLY_LENGTH_PRESET, preset.name)
            .apply()
    }

    fun saveBudgetTier(
        context: Context,
        tier: EraContextBudgetTier,
    ) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BUDGET_TIER, tier.name)
            .apply()
    }

    fun isKojoEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_KOJO_ENABLED, true)

    fun setKojoEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_KOJO_ENABLED, enabled)
            .apply()
    }

    fun isAutoReactEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_REACT, true)

    fun setAutoReactEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_REACT, enabled)
            .apply()
    }
}

internal data class EraTrimmedHistory(
    val recentMessages: List<PromptMessage>,
    val earlierSummary: String,
    val droppedMessageCount: Int,
)

/**
 * EraTW 专属字符驱动两段式上下文裁剪器：
 * - 专治 Era 单句极短（20~80字）问题：按字符预算倒序保留近期热对话（短聊可留 24~54 条，绝不死板按轮数截断）；
 * - 超出热预算的早期对话自动压缩成紧凑前情摘要，且支持按字符上限安全裁剪任意列表区块，不截断半个代理对。
 */
internal object EraHistoryWindowTrimmer {
    private val COLLAPSE_WS = Regex("\\s+")

    fun trimHistory(
        history: List<PersistedChatMessage>,
        isMultiMember: Boolean,
        tier: EraContextBudgetTier,
    ): EraTrimmedHistory {
        val normalized =
            history
                .filter { it.deliveryState == PersistedChatMessage.DeliveryState.COMPLETE }
                .mapNotNull { msg ->
                    val body = ChatMessageRichText.splitThinking(msg.content).second.trim()
                    if (body.isEmpty()) return@mapNotNull null
                    when (msg.role) {
                        "user" -> PromptMessage(PromptRole.USER, body)
                        "assistant" -> {
                            val text =
                                if (isMultiMember) {
                                    GroupPromptAssembler.labelAssistantContent(msg.speakerName, body)
                                } else {
                                    body
                                }
                            PromptMessage(PromptRole.ASSISTANT, text)
                        }
                        else -> null
                    }
                }
        if (normalized.isEmpty()) {
            return EraTrimmedHistory(emptyList(), "", 0)
        }

        val selectedReversed = ArrayList<PromptMessage>(minOf(normalized.size, tier.hotHistoryMaxMessages))
        var usedChars = 0
        for (msg in normalized.asReversed()) {
            if (selectedReversed.size >= tier.hotHistoryMaxMessages) break
            val cost = msg.content.length
            if (selectedReversed.isNotEmpty() && usedChars + cost > tier.hotHistoryMaxChars) break
            selectedReversed += msg
            usedChars += cost
        }
        val recent = selectedReversed.asReversed()
        val splitIndex = (normalized.size - recent.size).coerceAtLeast(0)
        val older = if (splitIndex > 0) normalized.subList(0, splitIndex) else emptyList()
        val summary = buildCompactSummary(older, tier.coldSummaryMaxChars)
        return EraTrimmedHistory(
            recentMessages = recent,
            earlierSummary = summary,
            droppedMessageCount = splitIndex,
        )
    }

    /** 按严格字符上限挑选最新区块列表（用于引擎剧情、玩家操作、口上片段、回忆条目）。 */
    fun fitRecentLines(
        lines: List<String>,
        maxChars: Int,
        maxItems: Int,
    ): List<String> {
        if (lines.isEmpty() || maxChars <= 0 || maxItems <= 0) return emptyList()
        val out = ArrayList<String>(minOf(lines.size, maxItems))
        var used = 0
        for (line in lines.asReversed()) {
            val clean = line.trim()
            if (clean.isEmpty()) continue
            if (out.size >= maxItems) break
            val cost = clean.length + 4
            if (out.isNotEmpty() && used + cost > maxChars) break
            out += if (clean.length > maxChars) safeTake(clean, maxChars) else clean
            used += cost
        }
        return out.asReversed()
    }

    /** 按顺序保留高优先级条目至字符预算上限（用于权威状态、按相关性排序的口上与记忆）。 */
    fun fitOrderedItems(
        items: List<String>,
        maxChars: Int,
        maxItems: Int,
    ): List<String> {
        if (items.isEmpty() || maxChars <= 0 || maxItems <= 0) return emptyList()
        val out = ArrayList<String>(minOf(items.size, maxItems))
        var used = 0
        for (raw in items) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            if (out.size >= maxItems) break
            val remaining = maxChars - used
            if (remaining <= 16) break
            val fitted = if (clean.length <= remaining) clean else safeTake(clean, remaining)
            out += fitted
            used += fitted.length + 4
        }
        return out
    }

    private fun buildCompactSummary(
        older: List<PromptMessage>,
        maxChars: Int,
    ): String {
        if (older.isEmpty() || maxChars <= 0) return ""
        val parts = ArrayList<String>()
        var remaining = maxChars
        // 保留开头 2 条定调 + 紧贴热窗口的较新旧句，剔除中间纯寒暄
        val head = older.take(2)
        val tail = older.drop(2).takeLast(10)
        val combined = head + tail
        for (msg in combined) {
            if (remaining <= 12) break
            val clean = msg.content.replace(COLLAPSE_WS, " ").trim()
            if (clean.length <= 2) continue
            val prefix = if (msg.role == PromptRole.USER) "你:" else ""
            val maxEntry = minOf(68, remaining - prefix.length - 2)
            if (maxEntry < 6) break
            val snippet = if (clean.length <= maxEntry) clean else safeTake(clean, maxEntry) + "…"
            val entry = "$prefix$snippet"
            parts += entry
            remaining -= entry.length + 2
        }
        return parts.joinToString("；")
    }

    private fun safeTake(
        text: String,
        limit: Int,
    ): String {
        val end = limit.coerceIn(0, text.length)
        val adjusted =
            if (end in 1 until text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
                end - 1
            } else {
                end
            }
        return text.substring(0, adjusted)
    }
}
