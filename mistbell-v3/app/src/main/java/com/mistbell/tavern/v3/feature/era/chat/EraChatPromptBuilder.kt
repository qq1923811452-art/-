@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
)

package com.mistbell.tavern.v3.feature.era.chat

import com.mistbell.tavern.v3.core.memory.RetrievedMemory
import com.mistbell.tavern.v3.feature.chat.GroupPromptAssembler
import com.mistbell.tavern.v3.feature.chat.MacroEngine
import com.mistbell.tavern.v3.feature.chat.PersistedChatMessage
import com.mistbell.tavern.v3.feature.chat.PromptMessage
import com.mistbell.tavern.v3.feature.chat.PromptRole
import com.mistbell.tavern.v3.feature.era.memory.EraContextBudgetTier
import com.mistbell.tavern.v3.feature.era.memory.EraHistoryWindowTrimmer

/**
 * EraTW 专属多人群聊 Prompt 构建器：
 * - 不再调用原版酒馆强制扩写长篇小说的 PromptAssembler，彻底根治模型为凑字数堆砌晦涩词藻与 3000 字胡言乱语；
 * - 保持 [SYSTEM] 跨回合字节稳定以命中 API 前缀缓存，动态状态统一收口在末尾 [USER]；
 * - 自动去重已在热对话历史中出现过的 [历史情景回忆]，阻断坏回复自我复读。
 */
internal object EraChatPromptBuilder {
    fun build(
        context: EraChatContext,
        speaker: EraRoomMember?,
        history: List<PersistedChatMessage>,
        retrievedMemories: List<RetrievedMemory>,
        effectiveFacts: List<String> = emptyList(),
        kojoBundle: EraKojoBundle,
        budgetTier: EraContextBudgetTier,
        replyLengthPreset: com.mistbell.tavern.v3.feature.era.memory.EraReplyLengthPreset =
            com.mistbell.tavern.v3.feature.era.memory.EraReplyLengthPreset.MEDIUM_400,
        latestUserText: String,
        executedActionLabel: String? = null,
        isContinuationCue: Boolean = false,
    ): List<PromptMessage> {
        val speakerName = speaker?.name ?: "东方角色"
        val isMultiMember = context.members.size >= 2
        val card = speaker?.matchedCard

        val fittedPersonaLines =
            EraHistoryWindowTrimmer.fitOrderedItems(
                items = kojoBundle.personaLines,
                maxChars = budgetTier.personaMaxChars,
                maxItems = 8,
            )
        val fittedVoiceSamples =
            EraHistoryWindowTrimmer.fitOrderedItems(
                items = kojoBundle.voiceSamples,
                maxChars = budgetTier.kojoVoiceMaxChars,
                maxItems = 3,
            )

        val systemContent =
            buildString {
                append(ERA_WORLD_SYSTEM_RULE)
                if (isMultiMember) {
                    append("\n\n")
                    val groupMembers =
                        context.members.map { m ->
                            GroupPromptAssembler.Member(
                                id = m.id,
                                name = m.name,
                                brief = m.brief,
                            )
                        }
                    append(GroupPromptAssembler.stableBlock(groupMembers))
                }
                append("\n\n")
                if (card != null) {
                    append(MacroEngine.resolve(card.stableDefinition(), card.name, "你"))
                } else if (speaker != null) {
                    append("当前扮演角色：").append(speaker.name)
                    append("（请以该东方角色的性格、自称、口吻与实时场景状态自然互动）")
                }
                if (fittedPersonaLines.isNotEmpty()) {
                    append("\n\n【游戏内角色官方人设与剧本设定（来自游戏 CSV 与人设 ERB）】\n")
                    fittedPersonaLines.forEach { line ->
                        append("- ").append(line).append('\n')
                    }
                }
                if (fittedVoiceSamples.isNotEmpty()) {
                    append("\n【原版口上语气与口癖范例（仅学习其自称、对玩家的称呼与说话节奏，严禁照抄原句）】\n")
                    fittedVoiceSamples.forEach { sample ->
                        append("- ").append(sample).append('\n')
                    }
                }
            }.trim()

        val trimmedHistory =
            EraHistoryWindowTrimmer.trimHistory(
                history = history,
                isMultiMember = isMultiMember,
                tier = budgetTier,
            )

        // 过滤掉与近期热对话历史重复的情景回忆，防止上一轮回复在记忆区二次复读
        val recentContentSnippets =
            trimmedHistory.recentMessages
                .map { it.content.take(36).trim() }
                .filter { it.length >= 6 }

        val nonOverlappingMemories =
            retrievedMemories
                .map { it.text.trim() }
                .filter { mem ->
                    mem.isNotEmpty() &&
                        recentContentSnippets.none { recent -> mem.contains(recent) }
                }
                .distinct()

        val fittedFacts =
            EraHistoryWindowTrimmer.fitOrderedItems(
                items = effectiveFacts,
                maxChars = budgetTier.memoryMaxChars / 2,
                maxItems = 6,
            )
        val fittedMemories =
            EraHistoryWindowTrimmer.fitOrderedItems(
                items = nonOverlappingMemories,
                maxChars = budgetTier.memoryMaxChars,
                maxItems = 4,
            )

        val fittedPlayerActions =
            EraHistoryWindowTrimmer.fitRecentLines(
                lines = context.recentPlayerActions,
                maxChars = budgetTier.playerActionsMaxChars,
                maxItems = 6,
            )
        val fittedNarrative =
            EraHistoryWindowTrimmer.fitRecentLines(
                lines = context.recentEngineLines,
                maxChars = budgetTier.narrativeMaxChars,
                maxItems = 8,
            )
        val fittedDynamicKojo =
            EraHistoryWindowTrimmer.fitOrderedItems(
                items = kojoBundle.contextualSnippets,
                maxChars = budgetTier.kojoDynamicMaxChars,
                maxItems = 3,
            )

        val userTail =
            buildString {
                if (trimmedHistory.earlierSummary.isNotBlank()) {
                    append("【早期对话前情提要】\n")
                    append(trimmedHistory.earlierSummary.trim()).append("\n\n")
                }
                append("【当前实时状态与记忆】\n")
                context.authoritativeFacts.forEach { fact ->
                    append("- [当前权威状态] ").append(fact.formatLine()).append('\n')
                }
                fittedFacts.forEach { factLine ->
                    append("- [已确认角色与世界事实] ").append(factLine).append('\n')
                }
                fittedMemories.forEach { mem ->
                    append("- [历史情景回忆] ").append(mem).append('\n')
                }
                append('\n')

                if (fittedPlayerActions.isNotEmpty()) {
                    append("【玩家刚刚在舞台上的操作（按时间顺序）】\n")
                    fittedPlayerActions.forEach { act ->
                        append("- ").append(act).append('\n')
                    }
                    append('\n')
                }
                if (fittedNarrative.isNotEmpty()) {
                    append("【引擎刚刚发生的剧情与台词】\n")
                    fittedNarrative.forEach { line ->
                        append("- ").append(line).append('\n')
                    }
                    append('\n')
                }
                if (fittedDynamicKojo.isNotEmpty()) {
                    append("【当前情境/指令的原版口上参考（可化用其反应逻辑与情绪，用自然白话演绎）】\n")
                    fittedDynamicKojo.forEach { snippet ->
                        append("- ").append(snippet).append('\n')
                    }
                    append('\n')
                }
                if (context.availableActionLabels.isNotEmpty() && context.screenKind.allowsAiActions) {
                    append("【当前可执行的游戏互动参考（")
                    append(context.availableActionLabels.size)
                    append("项）】")
                    append(context.availableActionLabels.joinToString("、"))
                    append("\n\n")
                }
                if (!executedActionLabel.isNullOrBlank()) {
                    append("【本轮已同步触发的游戏指令】").append(executedActionLabel).append("\n\n")
                }
                if (isMultiMember) {
                    append(GroupPromptAssembler.speakerInstruction(speakerName)).append("\n\n")
                }
                if (isContinuationCue) {
                    if (latestUserText.isNotBlank()) {
                        append(latestUserText.trim()).append('\n')
                    }
                    append("（请以「").append(speakerName).append("」的视角自然承接刚才的互动或对话，简明回应。）")
                } else {
                    append("玩家说：").append(latestUserText.trim())
                }
                append("\n\n【本轮回复字数与描写要求】\n")
                append(replyLengthPreset.promptRule)
                append("\n\n").append(EXPRESSION_TAG_GUIDANCE)
            }.trim()

        return buildList {
            add(PromptMessage(PromptRole.SYSTEM, systemContent))
            addAll(trimmedHistory.recentMessages)
            add(PromptMessage(PromptRole.USER, userTail))
        }
    }

    private const val ERA_WORLD_SYSTEM_RULE =
        "你正身处《东方Project / eraTW 幻想乡》的实时角色扮演舞台中。\n" +
            "【权威状态与底层判定规则】所有[当前权威状态]（含位置、体能、刻印与生理、环境感知、状态判定、欲求触发）" +
            "均直接来自游戏引擎当前回合结算，拥有最高事实优先级；历史回忆若与之冲突一律以当前权威状态为准。" +
            "若有反发刻印或行为判定为[失败]，角色应表现出相应的别扭、抗拒或吐槽；" +
            "若体力/气力偏低应体现疲态；若着装暴露且存在目击风险，应结合角色性格体现羞耻感或大胆挑逗；" +
            "若触发[欲求触发]（欲求>100%且高好感），角色有权反客为主，在言语或肢体上主动诱惑、贴近甚至发起逆推。\n" +
            "【Galgame 舞台文风铁律】\n" +
            "1. 严格遵守用户末尾指定的【本轮回复字数与描写要求】，通过具体的肢体互动、感官细节、神态变化与自然对白达到目标篇幅，绝不原地打转或空洞复读。\n" +
            "2. 语言必须流畅、清澈、符合现代中文自然阅读习惯，严禁堆砌晦涩不通的生造词藻或病句。\n" +
            "3. 角色说出的有声台词统一使用「」包裹，动作与神态使用普通叙述段落；" +
            "正文中严禁夹杂 ()、[]、【】 形式的心理批注、英文草稿或舞台指示，不替玩家做决定。"

    private const val EXPRESSION_TAG_GUIDANCE =
        "【舞台控制标签】回复正文中严禁出现任何方括号或圆括号批注；" +
            "仅在整段回复彻底结束后的最末尾，附加最多两个隐藏标签：" +
            "[[expr:neutral|joy|blush|arousal|angry|surprised]] 与 [[act:nod|hop|shy|startle|lean|shiver|sway|relax]]。"
}
