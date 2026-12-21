package com.mistbell.tavern.v3.feature.chat

import android.content.SharedPreferences
import android.os.Handler
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.feature.character.StoredCharacterCard
import com.mistbell.tavern.v3.feature.memory.stripThinkingBlocks
import com.mistbell.tavern.v3.feature.worldbook.WorldBookActivationState
import com.mistbell.tavern.v3.feature.worldbook.WorldBookEntry

/** Speaker information needed to label a group conversation prompt. */
internal data class GroupChatPromptContext(
    val members: List<GroupPromptAssembler.Member>,
    val speakerName: String,
)

internal data class ChatTurnPromptPreparation(
    val messages: List<PromptMessage>,
    val softGateCandidates: List<WorldBookEntry> = emptyList(),
    val remainingWorldbookBudget: Int = 0,
    val userDisplayName: String = "你",
)

/** Resolves the selected character and assembles prompt messages for one outgoing turn. */
internal class ChatTurnPromptPreparationCoordinator(
    private val settings: SharedPreferences,
    private val diagnosticStore: DiagnosticLogStore,
    private val mainHandler: Handler,
    private val setStatus: (String) -> Unit,
    private val historyPlanner: StableConversationWindowPlanner,
    private val historyWindowCache: WindowStateCache? = null,
) {
    @Suppress("LongParameterList")
    fun prepare(
        history: List<ChatLine>,
        userText: String,
        characterCards: List<StoredCharacterCard>,
        selectedCharacterId: String,
        localWorldbookEntries: List<WorldBookEntry>,
        worldbookState: WorldBookActivationState,
        worldbookStateKey: String,
        historyScopeId: String,
        historyIsComplete: Boolean = false,
        groupContext: GroupChatPromptContext? = null,
        invalidateHistoryWindow: Boolean = false,
        persistWorldbookState: Boolean = true,
    ): ChatTurnPromptPreparation {
        val startedNanos = System.nanoTime()
        val selectedCard = characterCards.firstOrNull { it.id == selectedCharacterId }?.card
        val formatStarted = System.nanoTime()
        val characterDefinition = selectedCard?.let(CharacterDefinitionCache::format)
        val formatMs = (System.nanoTime() - formatStarted) / NANOS_PER_MILLI
        val prepareStarted = System.nanoTime()
        val prepared =
            ChatSendMessageCoordinator(
                settings = settings,
                diagnosticStore = diagnosticStore,
                historyPlanner = historyPlanner,
                historyWindowCache = historyWindowCache,
            ).prepare(
                history = history,
                userText = userText,
                selectedCard = selectedCard,
                selectedCardId = selectedCharacterId,
                characterDefinition = characterDefinition,
                localEntries = localWorldbookEntries,
                worldbookState = worldbookState,
                worldbookStateKey = worldbookStateKey,
                persistWorldbookState = persistWorldbookState,
                historyIsComplete = historyIsComplete,
                historyScopeId = historyScopeId,
                invalidateHistoryWindow = invalidateHistoryWindow,
                postHistoryInstructions = selectedCard?.postHistoryInstructions,
                onBudgetExceeded = { droppedCount ->
                    mainHandler.post {
                        setStatus("世界书预算超限：本轮有 " + droppedCount + " 个条目未注入")
                    }
                },
            )
        val finalMessages =
            if (groupContext == null) {
                prepared.messages
            } else {
                labelGroupMessages(prepared.messages, history, historyIsComplete, groupContext)
            }
        val prepareMs = (System.nanoTime() - prepareStarted) / NANOS_PER_MILLI
        val elapsedMillis = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
        val promptChars = finalMessages.sumOf { it.content.length }
        diagnosticStore.info(
            "chat.prompt.assembled",
            "messages=${finalMessages.size}; promptChars=$promptChars; elapsedMs=$elapsedMillis; " +
                "formatMs=$formatMs; prepareMs=$prepareMs; " +
                PromptCacheDiagnostics.describe(finalMessages, historyPlanner.exportState()?.pinnedMessageCount ?: 0),
        )
        return ChatTurnPromptPreparation(
            messages = finalMessages,
            softGateCandidates = prepared.softGateCandidates,
            remainingWorldbookBudget = prepared.remainingWorldbookBudget,
            userDisplayName = prepared.userDisplayName,
        )
    }

    private fun labelGroupMessages(
        messages: List<PromptMessage>,
        history: List<ChatLine>,
        historyIsComplete: Boolean,
        context: GroupChatPromptContext,
    ): List<PromptMessage> {
        val completed =
            (if (historyIsComplete) history else history.dropLast(2))
                .map { line -> line.copy(content = stripThinkingBlocks(line.content)) }
        val assistantNames =
            completed
                .filter { it.role == "assistant" && it.content.isNotBlank() }
                .map { it.speakerName }
        val stableBlock = GroupPromptAssembler.stableBlock(context.members)
        val speakerLine = GroupPromptAssembler.speakerInstruction(context.speakerName)
        val pinnedMessages = historyPlanner.exportState()?.pinnedMessageCount ?: 0
        val pinnedAssistants =
            completed
                .filter { (it.role == "user" || it.role == "assistant") && it.content.isNotBlank() }
                .take(pinnedMessages)
                .count { it.role == "assistant" }
        val labelled = GroupPromptAssembler.labelHistoryAssistantMessages(messages, assistantNames, pinnedAssistants)
        val lastUserIndex = labelled.indexOfLast { it.role == PromptRole.USER }
        return labelled.mapIndexed { index, message ->
            when {
                message.role == PromptRole.SYSTEM ->
                    // Fixed member list stays byte-identical so the provider prefix cache holds.
                    message.copy(content = message.content + "\n\n" + stableBlock)
                index == lastUserIndex ->
                    message.copy(content = message.content.trimEnd() + "\n\n" + speakerLine)
                else -> message
            }
        }
    }
}

private const val NANOS_PER_MILLI = 1_000_000

/** Formats a card once; the formatted definition is stable between turns. */
private object CharacterDefinitionCache {
    private var cachedCard: com.mistbell.tavern.v3.feature.character.CharacterCard? = null
    private var cachedDefinition: String = ""

    @Synchronized
    fun format(card: com.mistbell.tavern.v3.feature.character.CharacterCard): String {
        if (cachedCard == card) return cachedDefinition
        val formatted = ChatCharacterPromptFormatter.format(card)
        cachedCard = card
        cachedDefinition = formatted
        return formatted
    }
}
