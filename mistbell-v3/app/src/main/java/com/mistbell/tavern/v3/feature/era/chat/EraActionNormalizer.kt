@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.chat

import com.mistbell.tavern.v3.feature.era.engine.EraCommandSearch
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.isAsciiMapTileLabel
import com.mistbell.tavern.v3.feature.era.ui.isJunkCommand
import com.mistbell.tavern.v3.feature.era.ui.isPageTab
import com.mistbell.tavern.v3.feature.era.ui.isSheetControlNoise
import com.mistbell.tavern.v3.feature.era.ui.isStateToggle

internal sealed interface EraActionDecision {
    data class Execute(
        val button: TurnButtonItem,
        val confidence: Float,
        val reason: String,
    ) : EraActionDecision

    data class Ask(
        val candidates: List<TurnButtonItem>,
        val reason: String,
    ) : EraActionDecision

    data object ChatOnly : EraActionDecision

    data class Blocked(val reason: String) : EraActionDecision
}

/**
 * 确定性动作规范化安全层（阶段 1/2）：
 * - 严格服从 EraScreenKind.allowsAiActions（内容页/设置/存读档/标题禁止 AI 自动执行按钮）；
 * - 优先本地确定性打分，零额外快模型请求；
 * - 危险或高影响操作默认降级为 Ask（展示候选按钮由玩家亲自确认），绝不越权误点。
 */
internal class EraActionNormalizer(
    private val search: EraCommandSearch = EraCommandSearch,
    private val minExecuteScore: Float = 0.72f,
    private val minMargin: Float = 0.14f,
    private val minAskScore: Float = 0.45f,
) {
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod", "LongParameterList")
    fun normalize(
        rawText: String,
        buttons: List<TurnButtonItem>,
        awaiting: TurnAwaiting?,
        screenKind: EraScreenKind,
        currentGeneration: Long,
        presentCharacterNames: Set<String> = emptySet(),
    ): EraActionDecision {
        val text = rawText.trim()
        if (text.isEmpty()) return EraActionDecision.ChatOnly

        // 计划书约束：非主舞台/移动画面不开放 AI 动作，只允许只读聊天
        if (!screenKind.allowsAiActions) {
            return EraActionDecision.Blocked("当前处于只读界面，仅进行对话不执行游戏动作")
        }
        if (awaiting == null || !awaiting.acceptsInput || awaiting.isTapToAdvance) {
            return EraActionDecision.ChatOnly
        }
        if (text.all { it.isDigit() || it == '-' || it == '+' }) {
            return EraActionDecision.ChatOnly
        }

        // 明确带 @点名 或长句叙事聊天倾向于纯对话，除非带显式动作前缀
        val strippedForMatch = stripLeadingMention(text)
        if (strippedForMatch.length > MAX_DIRECT_COMMAND_CHARS && !hasExplicitCommandPrefix(strippedForMatch)) {
            return EraActionDecision.ChatOnly
        }

        val presentLower = presentCharacterNames.map { normalizeSimple(it) }.filter(String::isNotEmpty).toSet()

        val safeCandidates =
            buttons.filter { btn ->
                val label = btn.label.trim()
                val id = btn.button.value.trim().toIntOrNull()
                val isSwitchOrSystemId =
                    id != null && (id in 1000..1999 || id in 4000..4999 || id >= 10000)
                val coreNorm = normalizeSimple(label)
                val isCharacterSwitchBtn =
                    coreNorm.isEmpty() ||
                        coreNorm == "你" ||
                        coreNorm in presentLower ||
                        presentLower.any { it.length >= 2 && (it.endsWith(coreNorm) || coreNorm.endsWith(it)) }
                val validGen =
                    btn.button.generation <= 0L ||
                        currentGeneration <= 0L ||
                        btn.button.generation == currentGeneration
                validGen &&
                    !isSwitchOrSystemId &&
                    !isCharacterSwitchBtn &&
                    label.isNotEmpty() &&
                    !label.startsWith("@MBMAP|") && !label.startsWith("@DUEL|") &&
                    !isJunkCommand(label) &&
                    !isPageTab(label) &&
                    !isStateToggle(label) &&
                    !isSheetControlNoise(label) &&
                    !isAsciiMapTileLabel(label) &&
                    !isNavigationOrControl(label)
            }
        if (safeCandidates.isEmpty()) return EraActionDecision.ChatOnly

        val query = stripCommandPrefix(strippedForMatch)
        val ranked = search.rank(query, safeCandidates)
        val top = ranked.firstOrNull() ?: return EraActionDecision.ChatOnly
        if (top.score < minAskScore) return EraActionDecision.ChatOnly

        val secondScore = ranked.getOrNull(1)?.score ?: 0f
        val exactMatch = normalizeSimple(query) == normalizeSimple(top.item.label)
        val isDangerous = DANGEROUS_KEYWORDS.any { top.item.label.contains(it, ignoreCase = true) }

        if (isDangerous && !exactMatch) {
            return EraActionDecision.Ask(
                candidates = ranked.take(MAX_ASK_CANDIDATES).map { it.item },
                reason = "高影响指令需确认",
            )
        }

        val marginOk = (top.score - secondScore) >= minMargin || exactMatch
        return if (top.score >= minExecuteScore && marginOk) {
            EraActionDecision.Execute(
                button = top.item,
                confidence = top.score,
                reason = "命中指令「${top.item.label}」",
            )
        } else {
            EraActionDecision.Ask(
                candidates = ranked.take(MAX_ASK_CANDIDATES).map { it.item },
                reason = "检测到可能的动作意图",
            )
        }
    }

    private fun stripLeadingMention(text: String): String = text.replace(LEADING_MENTION_REGEX, "").trim()

    private fun hasExplicitCommandPrefix(text: String): Boolean = EXPLICIT_ACTION_PREFIXES.any { text.startsWith(it) }

    private fun stripCommandPrefix(text: String): String {
        for (prefix in EXPLICIT_ACTION_PREFIXES) {
            if (text.startsWith(prefix)) return text.removePrefix(prefix).trim()
        }
        return text
    }

    private fun isNavigationOrControl(label: String): Boolean {
        val core = label.trim().removeSurrounding("[", "]").removeSurrounding("［", "］").trim()
        return core in BLOCKED_CONTROL_LABELS ||
            core.any { it in "＜＞<>«»《》‹›" } ||
            core.contains("上一页") || core.contains("下一页") ||
            core.contains("能力显示") || core.contains("道具确认") ||
            core.contains("污渍显示") || core.contains("变更对象") ||
            core.contains("测定仪") || core.contains("查看相册") ||
            core.contains("CONFIG", ignoreCase = true) || core.contains("SETTING", ignoreCase = true)
    }

    private fun normalizeSimple(raw: String): String = raw.lowercase().filter(::isWordChar)

    private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch.code in CJK_RANGE

    private companion object {
        const val MAX_DIRECT_COMMAND_CHARS = 10
        const val MAX_ASK_CANDIDATES = 3
        val CJK_RANGE = 0x4E00..0x9FFF
        val LEADING_MENTION_REGEX = Regex("""^@\s*[^\s,，。!?！？]{1,12}\s*""")
        val EXPLICIT_ACTION_PREFIXES = listOf("/cmd ", "/执行 ", "执行：", "执行:", "帮我", "去")
        val BLOCKED_CONTROL_LABELS =
            setOf("<", ">", "<<", ">>", "＜", "＞", "《", "》", "‹", "›", "－", "＋", "-", "+")
        val DANGEROUS_KEYWORDS =
            listOf(
                "返回", "取消", "退出", "删除", "覆盖", "存档", "读档",
                "回到标题", "返回标题", "重置", "跳过", "结束游戏",
                "推倒", "解除推倒", "结束幽会", "停止猥亵", "时间停止", "脱",
            )
    }
}
