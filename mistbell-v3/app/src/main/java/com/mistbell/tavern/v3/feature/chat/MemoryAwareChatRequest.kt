@file:Suppress(
    "CyclomaticComplexMethod",
    "LongMethod",
    "LongParameterList",
)

package com.mistbell.tavern.v3.feature.chat

import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.diagnostics.bestEffortDiagnostic
import com.mistbell.tavern.v3.core.memory.AssembledMemoryPrompt
import com.mistbell.tavern.v3.core.memory.EffectiveMemory
import com.mistbell.tavern.v3.core.memory.MemoryPromptAssembler
import com.mistbell.tavern.v3.core.memory.MemoryQueryEnhancer
import com.mistbell.tavern.v3.core.memory.MemoryQueryIntent
import com.mistbell.tavern.v3.core.memory.MemoryRetrievalSource
import com.mistbell.tavern.v3.core.memory.MemoryTemporalIntent
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextResult
import com.mistbell.tavern.v3.core.memory.VectorMemoryContextService
import kotlinx.coroutines.CancellationException
import okhttp3.Call

/**
 * Connects local vector-memory retrieval to the actual outgoing chat request.
 *
 * Call from a coroutine; query embedding is suspendable and storage adapters may perform I/O.
 * Retrieval failure is fail-open for chat (send the original prompt), never a remote embedding
 * fallback. The generated memory section is ephemeral and is not written into chat history.
 */
class MemoryAwareChatRequest(
    private val chatClient: OpenAiCompatibleChatClient,
    private val memoryContext: VectorMemoryContextService,
    private val onMemoryStatus: (String) -> Unit = {},
    private val diagnosticStore: DiagnosticLogStore? = null,
    private val onRequestMessages: (List<PromptMessage>) -> Unit = {},
) {
    suspend fun stream(
        messages: List<PromptMessage>,
        observer: ChatStreamObserver,
        options: ChatGenerationOptions = ChatGenerationOptions(),
        memoryQuery: String? = null,
        recentTurnSnippets: List<String> = emptyList(),
        activeMemories: List<EffectiveMemory> = emptyList(),
        activeEntityNames: Set<String> = emptySet(),
        useStructuredPrompt: Boolean = false,
        nowEpochMillis: Long = System.currentTimeMillis(),
        turnRoute: TurnRouteDecision? = null,
        multimodalQueryVector: List<Float>? = null,
        suppressTextFallback: Boolean = false,
    ): Call {
        // Prefer the caller's raw user text. Parsing the assembled message for a post-history
        // marker is unsafe: user or worldbook content can contain the same text.
        val rawUserMessage =
            if (suppressTextFallback) {
                memoryQuery?.trim().orEmpty()
            } else {
                memoryQuery
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: messages.lastOrNull { it.role == PromptRole.USER }?.content?.trim().orEmpty()
            }

        val hasEnhancementInputs =
            recentTurnSnippets.isNotEmpty() ||
                activeMemories.isNotEmpty() ||
                activeEntityNames.isNotEmpty() ||
                useStructuredPrompt

        val enhanced =
            if (rawUserMessage.isNotEmpty() && hasEnhancementInputs) {
                MemoryQueryEnhancer.enhance(
                    userMessage = rawUserMessage,
                    recentTurnSnippets = recentTurnSnippets,
                    activeEntityNames = activeEntityNames,
                )
            } else {
                null
            }
        val queryIntent =
            enhanced?.queryIntent
                ?: if (rawUserMessage.isNotEmpty()) {
                    MemoryQueryEnhancer.detectQueryIntent(rawUserMessage)
                } else {
                    MemoryQueryIntent.SEARCH
                }
        val isQuestionQuery =
            queryIntent == MemoryQueryIntent.QUESTION || turnRoute?.preferQuestionAnswering == true
        if (enhanced != null) {
            bestEffortDiagnostic {
                diagnosticStore?.info(
                    "memory.query.enhanced",
                    "shouldRetrieve=${enhanced.shouldRetrieve}; contextAppended=${enhanced.contextAppended}; " +
                        "temporal=${enhanced.temporalIntent}; intent=${enhanced.queryIntent}; " +
                        "qaUpgraded=${turnRoute?.preferQuestionAnswering == true}; " +
                        "semanticSuppressed=${turnRoute?.suppressMemoryRetrieval == true}; " +
                        "scene=${turnRoute?.scene?.wireName ?: "none"}; " +
                        "entities=${enhanced.matchedEntityNames.size}; structuredPrompt=$useStructuredPrompt",
                )
            }
        }

        val pinnedCore =
            if (useStructuredPrompt && activeMemories.isNotEmpty()) {
                MemoryPromptAssembler.selectPinnedCore(
                    activeMemories = activeMemories,
                    nowEpochMillis = nowEpochMillis,
                )
            } else {
                null
            }

        val memoryResult =
            when {
                multimodalQueryVector == null && rawUserMessage.isBlank() ->
                    VectorMemoryContextResult.NoRelevantMemories
                multimodalQueryVector == null && turnRoute?.suppressMemoryRetrieval == true ->
                    VectorMemoryContextResult.NoRelevantMemories
                multimodalQueryVector == null && enhanced != null && !enhanced.shouldRetrieve ->
                    VectorMemoryContextResult.NoRelevantMemories
                else -> {
                    val effectiveQuery = enhanced?.effectiveQuery ?: rawUserMessage
                    val effectiveEntities =
                        if (enhanced != null) {
                            activeEntityNames + enhanced.matchedEntityNames
                        } else {
                            activeEntityNames
                        }
                    val salienceBoosts =
                        if (activeMemories.isNotEmpty()) {
                            VectorMemoryContextService.buildRetrievalBoosts(
                                memories = activeMemories,
                                temporalIntent = enhanced?.temporalIntent ?: MemoryTemporalIntent.NEUTRAL,
                                nowEpochMillis = nowEpochMillis,
                            )
                        } else {
                            null
                        }
                    val excludedIds = pinnedCore?.excludedRecordIds.orEmpty()
                    try {
                        if (hasEnhancementInputs) {
                            memoryContext.retrieveForQuery(
                                query = effectiveQuery,
                                activeEntityNames = effectiveEntities,
                                excludedRecordIds = excludedIds,
                                salienceBoostOverride = salienceBoosts,
                                isQuestionQuery = isQuestionQuery,
                                queryVectorOverride = multimodalQueryVector,
                            )
                        } else {
                            memoryContext.retrieveForQuery(
                                query = rawUserMessage,
                                activeEntityNames = emptySet(),
                                excludedRecordIds = emptySet(),
                                salienceBoostOverride = null,
                                isQuestionQuery = isQuestionQuery,
                                queryVectorOverride = multimodalQueryVector,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A storage/runtime adapter failure must not prevent ordinary chat from working.
                        VectorMemoryContextResult.Unavailable(
                            VectorMemoryContextResult.Reason.UNEXPECTED_FAILURE,
                        )
                    }
                }
            }

        val requestMessages =
            if (useStructuredPrompt && pinnedCore != null) {
                val retrievedList = (memoryResult as? VectorMemoryContextResult.Ready)?.memories.orEmpty()
                val assembled =
                    MemoryPromptAssembler.assemble(
                        activeMemories = activeMemories,
                        pinnedCore = pinnedCore,
                        retrievedMemories = retrievedList,
                        queryEntities = enhanced?.matchedEntityNames.orEmpty(),
                        nowEpochMillis = nowEpochMillis,
                    )
                reportStructuredDiagnosticsAndStatus(memoryResult, assembled)
                if (assembled.isEmpty) {
                    messages
                } else {
                    VectorMemoryPromptComposer.composeBlock(messages, assembled.formattedPromptBlock)
                }
            } else {
                reportLegacyDiagnosticsAndStatus(memoryResult)
                VectorMemoryPromptComposer.compose(messages, memoryResult)
            }

        onRequestMessages(requestMessages)
        return chatClient.stream(requestMessages, observer, options)
    }

    private fun reportLegacyDiagnosticsAndStatus(memoryResult: VectorMemoryContextResult) {
        bestEffortDiagnostic {
            when (memoryResult) {
                is VectorMemoryContextResult.Ready -> {
                    if (memoryResult.memories.isNotEmpty()) {
                        val scoreDetail = formatScoreSummary(memoryResult)
                        diagnosticStore?.info(
                            "memory.injected",
                            "mode=legacy; count=${memoryResult.memories.size}$scoreDetail",
                        )
                    } else {
                        diagnosticStore?.info("memory.retrieval.empty", "reason=ready_without_memories")
                    }
                }
                VectorMemoryContextResult.NoRelevantMemories ->
                    diagnosticStore?.info("memory.retrieval.empty", "reason=no_relevant_memories")
                is VectorMemoryContextResult.Unavailable ->
                    diagnosticStore?.warn("memory.retrieval.unavailable", "reason=${memoryResult.reason}")
            }
        }
        onMemoryStatus(
            when (memoryResult) {
                is VectorMemoryContextResult.Ready -> "本轮已注入 ${memoryResult.memories.size} 条本地记忆。"
                VectorMemoryContextResult.NoRelevantMemories -> "本轮未检索到相关记忆；聊天继续，不注入无关内容。"
                is VectorMemoryContextResult.Unavailable ->
                    "本轮没有注入记忆（${memoryResult.reason}）；聊天继续，索引或本地模型恢复后可重试。"
            },
        )
    }

    private fun reportStructuredDiagnosticsAndStatus(
        memoryResult: VectorMemoryContextResult,
        assembled: AssembledMemoryPrompt,
    ) {
        bestEffortDiagnostic {
            if (!assembled.isEmpty) {
                val scoreDetail =
                    (memoryResult as? VectorMemoryContextResult.Ready)?.let(::formatScoreSummary).orEmpty()
                diagnosticStore?.info(
                    "memory.injected",
                    "mode=structured; pinned=${assembled.pinnedCore.size}; " +
                        "dynamic=${assembled.dynamicRetrieved.size}; graph=${assembled.graphExpanded.size}" +
                        scoreDetail,
                )
            } else if (memoryResult is VectorMemoryContextResult.Unavailable) {
                diagnosticStore?.warn("memory.retrieval.unavailable", "reason=${memoryResult.reason}")
            } else {
                diagnosticStore?.info("memory.retrieval.empty", "mode=structured; reason=no_relevant_memories")
            }
        }
        onMemoryStatus(
            when {
                !assembled.isEmpty ->
                    "本轮已注入结构化记忆（核心 ${assembled.pinnedCore.size} · 回忆 ${assembled.dynamicRetrieved.size} · " +
                        "线索 ${assembled.graphExpanded.size}）。"
                memoryResult is VectorMemoryContextResult.Unavailable ->
                    "本轮没有注入记忆（${memoryResult.reason}）；聊天继续，索引或本地模型恢复后可重试。"
                else -> "本轮未检索到相关记忆；聊天继续，不注入无关内容。"
            },
        )
    }

    /** Separates real vector cosine scores from keyword-only hits (whose cosine placeholder is 0.0). */
    private fun formatScoreSummary(ready: VectorMemoryContextResult.Ready): String {
        val vectorScores =
            ready.memories
                .filter { it.source != MemoryRetrievalSource.KEYWORD }
                .map { it.similarity }
        val keywordOnlyCount = ready.memories.count { it.source == MemoryRetrievalSource.KEYWORD }
        val degradedTag = ready.degradedReason?.let { "; degraded=$it" }.orEmpty()
        return buildString {
            if (vectorScores.isNotEmpty()) {
                append("; minVectorScore=").append("%.3f".format(vectorScores.min()))
                append("; maxVectorScore=").append("%.3f".format(vectorScores.max()))
            }
            if (keywordOnlyCount > 0) {
                append("; keywordOnly=").append(keywordOnlyCount)
            }
            append(degradedTag)
        }
    }
}
