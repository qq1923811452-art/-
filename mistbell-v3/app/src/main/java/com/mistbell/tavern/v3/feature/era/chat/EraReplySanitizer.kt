package com.mistbell.tavern.v3.feature.era.chat

import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
import com.mistbell.tavern.v3.feature.era.ui.PortraitActionType

internal data class EraReplyDirective(
    val visibleText: String,
    val expression: EraExpression? = null,
    val action: PortraitActionType? = null,
    val quickCommand: TurnButtonItem? = null,
)

/**
 * 流尾隐藏标签编解码器：
 * - 仅在末尾 220 字符内解析 `[[expr:...]]` / `[[act:...]]` / `[[cmd:...]]`；
 * - 强制剥离全部 `[[...]]` 标签，保证玩家永远看不到控制语法；
 * - 提供流式输出专用 `stripForStreaming`，避免流式打字阶段闪现未闭合的 `[[expr:...` 残片。
 */
internal object EraReplyTagCodec {
    private const val TAIL_SCAN_WINDOW = 220
    private val TAG_BLOCK_REGEX = Regex("""\[\[\s*([A-Za-z_]+)\s*[:：]\s*([^\]]{1,48}?)\s*\]\]""")
    private val ANY_DOUBLE_BRACKET_REGEX = Regex("""\[\[[^\]]*\]\]""")
    private val TRAILING_UNCLOSED_TAG_REGEX = Regex("""\[\[[^\]]*$""")

    /** 用于 SSE 流式阶段实时净化文本：剥离完整标签及尾部尚未闭合的 `[[...` 碎片。 */
    fun stripForStreaming(raw: String): String {
        if (!raw.contains("[[")) return raw
        return raw
            .replace(ANY_DOUBLE_BRACKET_REGEX, "")
            .replace(TRAILING_UNCLOSED_TAG_REGEX, "")
            .trimEnd()
    }

    fun decode(
        raw: String,
        availableButtons: List<TurnButtonItem>,
    ): EraReplyDirective {
        val tailStart = (raw.length - TAIL_SCAN_WINDOW).coerceAtLeast(0)
        val tail = raw.substring(tailStart)

        var expr: EraExpression? = null
        var action: PortraitActionType? = null
        var matchedButton: TurnButtonItem? = null

        for (match in TAG_BLOCK_REGEX.findAll(tail)) {
            val key = match.groupValues[1].trim().lowercase()
            val value = match.groupValues[2].trim()
            when (key) {
                "expr", "expression", "mood", "表情" -> {
                    if (expr == null) expr = parseExpression(value)
                }
                "act", "action", "动作" -> {
                    if (action == null) action = parseAction(value)
                }
                "cmd", "command", "指令" -> {
                    if (matchedButton == null && value.isNotEmpty()) {
                        matchedButton =
                            availableButtons.firstOrNull { btn ->
                                btn.label.trim().equals(value, ignoreCase = true)
                            }
                    }
                }
            }
        }

        val visible =
            raw
                .replace(ANY_DOUBLE_BRACKET_REGEX, "")
                .replace(TRAILING_UNCLOSED_TAG_REGEX, "")
                .trim()

        return EraReplyDirective(
            visibleText = visible,
            expression = expr,
            action = action,
            quickCommand = matchedButton,
        )
    }

    private fun parseExpression(raw: String): EraExpression? {
        val v = raw.trim().lowercase()
        return when {
            v in setOf("normal", "neutral", "default", "calm", "通常", "平静", "普通") ->
                EraExpression.NORMAL
            v in setOf("smile", "joy", "happy", "delight", "amused", "愉悦", "微笑", "笑", "开心", "高兴") ->
                EraExpression.SMILE
            v in setOf("blush", "shy", "embarrassed", "flustered", "害羞", "脸红", "羞耻", "娇羞") ->
                EraExpression.BLUSH
            v in setOf("aroused", "arousal", "seductive", "lust", "love", "pleasure", "沉醉", "发情", "动情", "迷离") ->
                EraExpression.AROUSED
            v in setOf("angry", "anger", "mad", "annoyed", "disgust", "嗔怒", "生气", "愤怒", "不满") ->
                EraExpression.ANGRY
            v in setOf("surprised", "surprise", "shock", "startled", "fear", "惊呼", "惊讶", "吃惊", "受惊") ->
                EraExpression.SURPRISED
            else -> null
        }
    }

    private fun parseAction(raw: String): PortraitActionType? {
        val v = raw.trim().lowercase()
        return when {
            v in setOf("nod", "nod_bow", "bow", "欠身", "点头", "欠身回应") -> PortraitActionType.NOD_BOW
            v in setOf("hop", "happy_hop", "jump", "轻跳", "雀跃", "雀跃轻跳") -> PortraitActionType.HAPPY_HOP
            v in setOf("shy", "shy_fidget", "fidget", "扭捏", "害羞扭捏") -> PortraitActionType.SHY_FIDGET
            v in setOf("startle", "startle_jump", "受惊", "躲闪", "受惊躲闪") -> PortraitActionType.STARTLE_JUMP
            v in setOf("lean", "seductive_lean", "贴近", "娇喘贴近") -> PortraitActionType.SEDUCTIVE_LEAN
            v in setOf("shiver", "shiver_tremble", "tremble", "颤栗", "敏感颤栗") -> PortraitActionType.SHIVER_TREMBLE
            v in setOf("sway", "proud_sway", "轻晃", "优雅轻晃") -> PortraitActionType.PROUD_SWAY
            v in setOf("relax", "doze_relax", "依偎", "温顺依偎") -> PortraitActionType.DOZE_RELAX
            else -> null
        }
    }
}
