@file:Suppress(
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LongParameterList",
    "MagicNumber",
    "ReturnCount",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.chat

import android.content.Context
import com.mistbell.tavern.v3.feature.chat.ChatFailureKind
import com.mistbell.tavern.v3.feature.chat.ChatHistoryLoadResult
import com.mistbell.tavern.v3.feature.chat.ChatHistoryStore
import com.mistbell.tavern.v3.feature.chat.ChatStreamFailure
import com.mistbell.tavern.v3.feature.chat.ChatStreamObserver
import com.mistbell.tavern.v3.feature.chat.GroupMember
import com.mistbell.tavern.v3.feature.chat.GroupSpeakerResolver
import com.mistbell.tavern.v3.feature.chat.PersistedChatMessage
import com.mistbell.tavern.v3.feature.chat.PromptMessage
import com.mistbell.tavern.v3.feature.chat.SqliteChatHistoryRepository
import com.mistbell.tavern.v3.feature.era.CustomCharaCard
import com.mistbell.tavern.v3.feature.era.engine.EraControlOwner
import com.mistbell.tavern.v3.feature.era.engine.EraEngineSession
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.memory.EraBranchStore
import com.mistbell.tavern.v3.feature.era.memory.EraChatFeaturePrefs
import com.mistbell.tavern.v3.feature.era.memory.EraContextBudgetTier
import com.mistbell.tavern.v3.feature.era.memory.EraMemoryConsolidator
import com.mistbell.tavern.v3.feature.era.memory.EraMemoryScope
import com.mistbell.tavern.v3.feature.era.memory.EraSaveBranch
import com.mistbell.tavern.v3.feature.era.memory.EraSceneAnchor
import com.mistbell.tavern.v3.feature.era.ui.EraExpression
import com.mistbell.tavern.v3.feature.era.ui.EraFavorTier
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.PortraitActionType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import java.util.UUID

internal data class EraChatMessageItem(
    val id: String,
    val role: String,
    val speakerId: String?,
    val speakerName: String?,
    val content: String,
    val createdAtMs: Long,
    val deliveryState: PersistedChatMessage.DeliveryState,
    val metaTag: String? = null,
    val candidateCommands: List<TurnButtonItem> = emptyList(),
)

internal data class EraChatUiState(
    val branch: EraSaveBranch? = null,
    val messages: List<EraChatMessageItem> = emptyList(),
    val busy: Boolean = false,
    val statusHint: String = "",
    val selectedSpeakerId: String? = null,
    val lastSpeakerId: String? = null,
    val aiActionsEnabled: Boolean = true,
    val autoReactToStageCommands: Boolean = false,
    val kojoEnabled: Boolean = true,
    val budgetTier: EraContextBudgetTier = EraContextBudgetTier.BALANCED,
    val lastPromptPreviewText: String = "",
    val replyLengthPreset: com.mistbell.tavern.v3.feature.era.memory.EraReplyLengthPreset =
        com.mistbell.tavern.v3.feature.era.memory.EraReplyLengthPreset.MEDIUM_400,
)

internal data class EraChatCallbacks(
    val onStreamUpdate: (speaker: String?, visibleText: String, metaTag: String?) -> Unit = { _, _, _ -> },
    val onReplyFinished: (
        speaker: String?,
        directive: EraReplyDirective,
        metaTag: String?,
        candidates: List<TurnButtonItem>,
    ) -> Unit = { _, _, _, _ -> },
    val onVisualDirective: (
        speaker: String?,
        expression: EraExpression?,
        action: PortraitActionType?,
    ) -> Unit = { _, _, _ -> },
)

/**
 * Era 独立群聊会话引擎：
 * - 独立数据库 `mistbell-v3-era-chat.db`；
 * - 集成 `EraMemoryConsolidator`（字数 + 场景切点双门控情景记忆归并，不按死板轮数切碎记忆）；
 * - 集成 `EraKojoExtractor`（自动提取并注入游戏内对应角色个人口上）；
 * - 集成 `EraContextBudgetTier`（4K / 8K / 14K 三档专属上下文裁剪预算）。
 */
internal class EraChatSession(
    context: Context,
    private val scope: CoroutineScope,
    private val engineSession: EraEngineSession,
    private val branchStore: EraBranchStore,
    private val gameKeyRaw: String,
    private val callbacks: EraChatCallbacks = EraChatCallbacks(),
) {
    private val appContext = context.applicationContext
    private val gameKey = EraMemoryScope.gameKey(gameKeyRaw)
    private val clientFactory = EraLlmClientFactory(appContext)
    private val contextBuilder = EraChatContextBuilder(appContext)
    private val normalizer = EraActionNormalizer()
    private val consolidator = EraMemoryConsolidator()

    private val _uiState =
        MutableStateFlow(
            EraChatUiState(
                autoReactToStageCommands = EraChatFeaturePrefs.isAutoReactEnabled(appContext),
                kojoEnabled = EraChatFeaturePrefs.isKojoEnabled(appContext),
                budgetTier = EraChatFeaturePrefs.loadBudgetTier(appContext),
                replyLengthPreset = EraChatFeaturePrefs.loadReplyLengthPreset(appContext),
            ),
        )
    val uiState: StateFlow<EraChatUiState> = _uiState.asStateFlow()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activeJob: Job? = null

    private var repo: SqliteChatHistoryRepository? = null
    private var memory: EraChatMemory? = null
    private var activeBranchId: String? = null
    private var currentRequestToken: String? = null

    fun initialize(
        observedDate: String? = null,
        observedClock: String? = null,
    ) {
        val branch = branchStore.activeOrCreate(gameKey, observedDate, observedClock)
        attachBranch(branch)
    }

    fun switchBranch(branch: EraSaveBranch) {
        val pendingEpisode = consolidator.flushIfWorthSaving()
        val previousMem = memory
        memory = null
        if (previousMem != null) {
            scope.launch(Dispatchers.IO) { previousMem.flushAndClose(pendingEpisode) }
        }
        cancel()
        attachBranch(branch)
    }

    /** 玩家在存读档界面执行【存档】后调用：保留当前全部聊天记录，并将当前对话快照备份到该档位。 */
    fun onGameSaved(
        saveSlot: Int?,
        observedDate: String? = null,
        observedClock: String? = null,
    ) {
        val updatedBranch = branchStore.bindActiveToSaveSlot(gameKey, saveSlot, observedDate, observedClock)
        _uiState.update {
            it.copy(
                branch = updatedBranch,
                statusHint = if (saveSlot != null) "已绑定并备份至 档位 #$saveSlot" else it.statusHint,
            )
        }
        if (saveSlot != null) {
            val snapshot = toPersistedList(_uiState.value.messages)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val slotScope = EraMemoryScope.slotSnapshotConversationId(gameKey, saveSlot)
                    val legacy = ChatHistoryStore(appContext, "era-slot-legacy-$saveSlot.json")
                    SqliteChatHistoryRepository(
                        context = appContext,
                        scopeId = slotScope,
                        legacyStore = legacy,
                        databaseName = EraMemoryScope.ERA_CHAT_DATABASE_NAME,
                    ).use { slotRepo ->
                        slotRepo.replaceAll(snapshot)
                    }
                }
            }
        }
    }

    /** 玩家在存读档界面执行【读档】后调用：若该档位有存档快照则恢复至存档时记录，否则保留现有记录不刷空。 */
    fun onGameLoaded(
        saveSlot: Int?,
        observedDate: String? = null,
        observedClock: String? = null,
    ) {
        // Reloading an earlier save discards the current timeline buffer; never flush discarded turns into the reloaded branch.
        consolidator.clear()
        cancel()
        val targetBranch = branchStore.resolveBranchForLoad(gameKey, saveSlot, observedDate, observedClock)
        if (saveSlot == null) {
            attachBranch(targetBranch)
            return
        }
        scope.launch(Dispatchers.IO) {
            val slotScope = EraMemoryScope.slotSnapshotConversationId(gameKey, saveSlot)
            val legacy = ChatHistoryStore(appContext, "era-slot-legacy-$saveSlot.json")
            val slotMessages =
                runCatching {
                    SqliteChatHistoryRepository(
                        context = appContext,
                        scopeId = slotScope,
                        legacyStore = legacy,
                        databaseName = EraMemoryScope.ERA_CHAT_DATABASE_NAME,
                    ).use { slotRepo ->
                        (slotRepo.load() as? ChatHistoryLoadResult.Loaded)?.messages
                    }
                }.getOrNull()

            attachBranch(targetBranch, overrideMessages = slotMessages)
        }
    }

    fun selectSpeaker(memberId: String?) {
        _uiState.update { it.copy(selectedSpeakerId = memberId) }
    }

    fun toggleAiActions(enabled: Boolean) {
        _uiState.update {
            it.copy(
                aiActionsEnabled = enabled,
                statusHint = if (enabled) "AI 指令联动已开启" else "已切换为纯聊天模式",
            )
        }
    }

    fun toggleAutoReactToStageCommands(enabled: Boolean) {
        EraChatFeaturePrefs.setAutoReactEnabled(appContext, enabled)
        _uiState.update {
            it.copy(
                autoReactToStageCommands = enabled,
                statusHint = if (enabled) "舞台操作同步回应已开启" else "舞台操作同步回应已关闭",
            )
        }
    }

    fun toggleKojoEnabled(enabled: Boolean) {
        EraChatFeaturePrefs.setKojoEnabled(appContext, enabled)
        _uiState.update {
            it.copy(
                kojoEnabled = enabled,
                statusHint = if (enabled) "角色个人口上注入已开启" else "角色个人口上注入已关闭",
            )
        }
    }

    fun cycleReplyLengthPreset() {
        val next = _uiState.value.replyLengthPreset.next()
        EraChatFeaturePrefs.saveReplyLengthPreset(appContext, next)
        _uiState.update {
            it.copy(
                replyLengthPreset = next,
                statusHint = "回复字数已切换为 ${next.chipLabel}（${next.minChars}～${next.maxChars}字）",
            )
        }
    }

    fun cycleBudgetTier() {
        val next = _uiState.value.budgetTier.next()
        EraChatFeaturePrefs.saveBudgetTier(appContext, next)
        _uiState.update {
            it.copy(
                budgetTier = next,
                statusHint = "上下文裁剪档位已切换为 ${next.shortLabel}（热历史 ${next.hotHistoryMaxChars} 字）",
            )
        }
    }

    fun clearCurrentBranch() {
        cancel()
        consolidator.clear()
        val currentRepo = repo
        val currentMem = memory
        _uiState.update {
            it.copy(
                messages = emptyList(),
                statusHint = "已清空当前分支对话与情景记忆",
                lastSpeakerId = null,
            )
        }
        scope.launch(Dispatchers.IO) {
            runCatching { currentRepo?.deleteAll() }
            currentMem?.clearBranchTexts()
        }
    }

    fun cancel() {
        currentRequestToken = null
        runCatching { activeCall?.cancel() }
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        _uiState.update { state ->
            if (!state.busy) {
                state
            } else {
                val updated =
                    state.messages.map { msg ->
                        if (msg.deliveryState == PersistedChatMessage.DeliveryState.PENDING) {
                            msg.copy(
                                content = msg.content.ifBlank { "（已停止生成）" },
                                deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
                            )
                        } else {
                            msg
                        }
                    }
                state.copy(messages = updated, busy = false, statusHint = "已停止生成")
            }
        }
        persistCurrentMessagesAsync()
    }

    fun close() {
        val pendingEpisode = consolidator.flushIfWorthSaving()
        val previousMem = memory
        memory = null
        cancel()
        runCatching { repo?.close() }
        repo = null
        if (previousMem != null) {
            // Run on an independent daemon thread so cancelling the UI CoroutineScope cannot drop the flush.
            Thread({ previousMem.flushAndClose(pendingEpisode) }, "era-memory-flush").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun sendUserMessage(
        playerText: String,
        gameDir: String?,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
    ) {
        val trimmed = playerText.trim()
        if (trimmed.isEmpty() || _uiState.value.busy) return
        dispatchTurn(
            playerText = trimmed,
            forcedSpeakerId = null,
            isContinuationCue = false,
            gameDir = gameDir,
            screenKind = screenKind,
            hud = hud,
            effectivePlace = effectivePlace,
            intimate = intimate,
            lines = lines,
            availableButtons = availableButtons,
            summonedCards = summonedCards,
        )
    }

    /**
     * 玩家在舞台上点击了游戏内互动指令并完成引擎结算后调用：
     * - 始终将该指令（及引擎产出的台词/描写）发送进聊天通道；
     * - 若开启了 `🔄同步`（autoReactToStageCommands），自动由 AI 围绕此次指令与引擎结果生成回应；
     * - 若为 `📝记录` 模式，则将玩家指令气泡与引擎原文气泡直接存入聊天通道供后续对话衔接。
     */
    fun onStageCommandExecuted(
        commandLabel: String,
        engineTurnLines: List<String>,
        gameDir: String?,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
    ) {
        if (!screenKind.isMainStage) return
        val cleanCmd =
            commandLabel.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("［", "］")
                .removePrefix("[+]")
                .removePrefix("[-]")
                .trim()
        if (cleanCmd.isEmpty()) return

        ensureBranch(hud)
        val speakerName =
            hud?.target?.name?.takeIf(String::isNotBlank)
                ?: hud?.characters?.firstOrNull()?.name
                ?: "幻想乡"
        val engineSnippet =
            engineTurnLines
                .map { it.trim() }
                .filter { line ->
                    line.isNotEmpty() &&
                        !line.startsWith("@MBMAP|") && !line.startsWith("@DUEL|") &&
                        !line.startsWith("【上半身】") &&
                        !line.startsWith("【下半身】") &&
                        !CALC_LINE_REGEX.containsMatchIn(line)
                }
                .takeLast(3)
                .joinToString("\n")

        if (_uiState.value.autoReactToStageCommands && !_uiState.value.busy) {
            val actionText =
                if (engineSnippet.isNotEmpty()) {
                    "【执行指令：$cleanCmd】\n$engineSnippet"
                } else {
                    "【执行指令：$cleanCmd】"
                }
            dispatchTurn(
                playerText = actionText,
                forcedSpeakerId = null,
                isContinuationCue = false,
                skipActionNormalizer = true,
                gameDir = gameDir,
                screenKind = screenKind,
                hud = hud,
                effectivePlace = effectivePlace,
                intimate = intimate,
                lines = lines,
                availableButtons = availableButtons,
                summonedCards = summonedCards,
            )
            return
        }

        // 📝记录模式（或当前正在生成中）：直接将指令气泡与引擎台词气泡写进聊天通道并持久化
        val now = System.currentTimeMillis()
        val cmdItem =
            EraChatMessageItem(
                id = UUID.randomUUID().toString(),
                role = "user",
                speakerId = "player",
                speakerName = "你",
                content = "【执行指令：$cleanCmd】",
                createdAtMs = now,
                deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
            )
        val newEntries =
            buildList {
                add(cmdItem)
                if (engineSnippet.isNotEmpty()) {
                    add(
                        EraChatMessageItem(
                            id = UUID.randomUUID().toString(),
                            role = "assistant",
                            speakerId = null,
                            speakerName = speakerName,
                            content = engineSnippet,
                            createdAtMs = now + 1L,
                            deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
                            metaTag = "📜 引擎指令结果",
                        ),
                    )
                }
            }
        _uiState.update { state ->
            state.copy(
                messages = (state.messages + newEntries).takeLast(MAX_MEMORY_UI_MESSAGES),
                statusHint = "已记录指令：$cleanCmd",
            )
        }
        persistCurrentMessagesAsync()
    }

    /** 在场多人群聊「让下一位角色接话」。 */
    fun triggerNextSpeaker(
        gameDir: String?,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
        explicitSpeakerId: String? = null,
    ) {
        if (_uiState.value.busy) return
        val branch = ensureBranch(hud)
        val ctx =
            contextBuilder.build(
                gameKey = gameKey,
                gameDir = gameDir,
                branch = branch,
                screenKind = screenKind,
                hud = hud,
                effectivePlace = effectivePlace,
                intimate = intimate,
                lines = lines,
                availableButtons = availableButtons,
                summonedCards = summonedCards,
            )
        if (ctx.members.isEmpty()) {
            _uiState.update { it.copy(statusHint = "当前房间暂无其他在场角色") }
            return
        }
        val lastId = _uiState.value.lastSpeakerId
        val nextId =
            explicitSpeakerId
                ?: ctx.members.firstOrNull { it.id != lastId }?.id
                ?: ctx.members.first().id
        dispatchTurn(
            playerText = "",
            forcedSpeakerId = nextId,
            isContinuationCue = true,
            gameDir = gameDir,
            screenKind = screenKind,
            hud = hud,
            effectivePlace = effectivePlace,
            intimate = intimate,
            lines = lines,
            availableButtons = availableButtons,
            summonedCards = summonedCards,
        )
    }

    private fun dispatchTurn(
        playerText: String,
        forcedSpeakerId: String?,
        isContinuationCue: Boolean,
        skipActionNormalizer: Boolean = false,
        gameDir: String?,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
    ) {
        val clientResult = clientFactory.create()
        val bundle =
            when (clientResult) {
                is EraLlmClientResult.Ready -> clientResult.bundle
                is EraLlmClientResult.Unavailable -> {
                    _uiState.update { it.copy(statusHint = clientResult.reason) }
                    return
                }
            }

        val branch = ensureBranch(hud)
        val chatContext =
            contextBuilder.build(
                gameKey = gameKey,
                gameDir = gameDir,
                branch = branch,
                screenKind = screenKind,
                hud = hud,
                effectivePlace = effectivePlace,
                intimate = intimate,
                lines = lines,
                availableButtons = availableButtons,
                summonedCards = summonedCards,
            )
        val speaker = resolveSpeaker(playerText, chatContext.members, forcedSpeakerId)
        val speakerName = speaker?.name ?: hud?.target?.name ?: "幻想乡旅伴"

        var executedLabel: String? = null
        var askCandidates: List<TurnButtonItem> = emptyList()
        var actionStatusNote: String? = null
        if (!isContinuationCue && !skipActionNormalizer && _uiState.value.aiActionsEnabled) {
            val engineState = engineSession.state.value
            val presentNames = chatContext.members.map { it.name }.toSet()
            val decision =
                normalizer.normalize(
                    rawText = playerText,
                    buttons = availableButtons,
                    awaiting = engineState.awaiting,
                    screenKind = screenKind,
                    currentGeneration = engineState.generation,
                    presentCharacterNames = presentNames,
                )
            when (decision) {
                is EraActionDecision.Execute -> {
                    val submitted = engineSession.submitButton(decision.button.button, EraControlOwner.AI_CHAT)
                    if (submitted) {
                        executedLabel = decision.button.label
                        EraPlayerActionLog.recordCommand(
                            clock = hud?.clock,
                            targetName = speakerName,
                            commandLabel = decision.button.label,
                            commandValue = decision.button.button.value,
                        )
                    } else {
                        actionStatusNote = "引擎正忙，本轮仅聊天"
                    }
                }
                is EraActionDecision.Ask -> {
                    askCandidates = decision.candidates
                }
                is EraActionDecision.Blocked -> {
                    actionStatusNote = decision.reason
                }
                EraActionDecision.ChatOnly -> Unit
            }
        }

        val now = System.currentTimeMillis()
        val userMsgId = UUID.randomUUID().toString()
        val assistantMsgId = UUID.randomUUID().toString()
        val initialMeta =
            listOfNotNull(
                executedLabel?.let { "▸ 执行：$it" },
                actionStatusNote,
            ).joinToString(" · ").ifEmpty { null }

        val priorPersisted = toPersistedList(_uiState.value.messages)
        val appendedItems =
            buildList {
                if (!isContinuationCue && playerText.isNotBlank()) {
                    add(
                        EraChatMessageItem(
                            id = userMsgId,
                            role = "user",
                            speakerId = "player",
                            speakerName = "你",
                            content = playerText,
                            createdAtMs = now,
                            deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
                        ),
                    )
                }
                add(
                    EraChatMessageItem(
                        id = assistantMsgId,
                        role = "assistant",
                        speakerId = speaker?.id,
                        speakerName = speakerName,
                        content = "",
                        createdAtMs = now + 1L,
                        deliveryState = PersistedChatMessage.DeliveryState.PENDING,
                        metaTag = initialMeta,
                        candidateCommands = askCandidates,
                    ),
                )
            }

        val token = UUID.randomUUID().toString()
        currentRequestToken = token
        val activeBudgetTier = _uiState.value.budgetTier
        val useKojo = _uiState.value.kojoEnabled
        _uiState.update { state ->
            state.copy(
                messages = (state.messages + appendedItems).takeLast(MAX_MEMORY_UI_MESSAGES),
                busy = true,
                statusHint = "「$speakerName」正在思考…",
                lastSpeakerId = speaker?.id ?: state.lastSpeakerId,
            )
        }
        persistCurrentMessagesAsync()

        activeJob?.cancel()
        activeJob =
            scope.launch(Dispatchers.IO) {
                try {
                    val retrievalQuery =
                        if (isContinuationCue) {
                            listOfNotNull(
                                playerText.takeIf(String::isNotBlank),
                                priorPersisted.lastOrNull()?.content?.take(100),
                            ).joinToString(" ")
                        } else {
                            playerText
                        }
                    val memResult =
                        memory?.retrieve(
                            query = retrievalQuery,
                            authoritativeFacts = chatContext.authoritativeFacts,
                            maxCharacters = activeBudgetTier.memoryMaxChars,
                        ) ?: EraMemoryRetrievalResult(memories = emptyList(), statusNotice = "")

                    val kojoBundle =
                        if (useKojo) {
                            EraKojoExtractor.loadForTurn(
                                gameDir = chatContext.gameDir,
                                charaNo = speaker?.charaNo,
                                characterName = speakerName,
                                favorTier = speaker?.favorTier ?: EraFavorTier.LOW,
                                lastCommandId = chatContext.lastCommandId,
                                playerText = retrievalQuery,
                                personaMaxChars = activeBudgetTier.personaMaxChars,
                                voiceMaxChars = activeBudgetTier.kojoVoiceMaxChars,
                                dynamicMaxChars = activeBudgetTier.kojoDynamicMaxChars,
                            )
                        } else {
                            EraKojoBundle()
                        }
                    if (currentRequestToken != token) return@launch

                    val promptMessages =
                        EraChatPromptBuilder.build(
                            context = chatContext,
                            speaker = speaker,
                            history = priorPersisted,
                            retrievedMemories = memResult.memories,
                            effectiveFacts = memResult.effectiveFacts,
                            kojoBundle = kojoBundle,
                            budgetTier = activeBudgetTier,
                            replyLengthPreset = _uiState.value.replyLengthPreset,
                            latestUserText = playerText,
                            executedActionLabel = executedLabel,
                            isContinuationCue = isContinuationCue,
                        )
                    val previewFormatted = formatPromptMessagesForPreview(promptMessages)
                    _uiState.update { it.copy(lastPromptPreviewText = previewFormatted) }
                    val kojoCount = kojoBundle.voiceSamples.size + kojoBundle.contextualSnippets.size
                    val personaCount = kojoBundle.personaLines.size
                    val kojoTag =
                        when {
                            personaCount > 0 && kojoCount > 0 -> "人设$personaCount+口上$kojoCount"
                            personaCount > 0 -> "人设$personaCount"
                            kojoCount > 0 -> "口上$kojoCount"
                            else -> null
                        }
                    val combinedMeta =
                        listOfNotNull(
                            executedLabel?.let { "▸ $it" },
                            kojoTag,
                            memResult.statusNotice.takeIf(String::isNotBlank),
                        ).joinToString(" · ").ifEmpty { null }

                    val rawAccumulator = StringBuilder()
                    val observer =
                        object : ChatStreamObserver {
                            override fun onDelta(text: String) {
                                if (currentRequestToken != token) return
                                synchronized(rawAccumulator) { rawAccumulator.append(text) }
                                val preview = EraReplyTagCodec.stripForStreaming(rawAccumulator.toString())
                                updateAssistantMessage(assistantMsgId) { msg ->
                                    msg.copy(content = preview, metaTag = combinedMeta ?: msg.metaTag)
                                }
                                callbacks.onStreamUpdate(speakerName, preview, combinedMeta)
                            }

                            override fun onComplete() {
                                if (currentRequestToken != token) return
                                val rawFull = synchronized(rawAccumulator) { rawAccumulator.toString() }
                                val directive = EraReplyTagCodec.decode(rawFull, availableButtons)
                                val finalCandidates =
                                    buildList {
                                        directive.quickCommand?.let(::add)
                                        addAll(askCandidates)
                                    }.distinctBy { "${it.button.value}|${it.label}" }.take(3)
                                val finalBody = directive.visibleText.ifBlank { "……" }
                                updateAssistantMessage(assistantMsgId) { msg ->
                                    msg.copy(
                                        content = finalBody,
                                        deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
                                        metaTag = combinedMeta ?: msg.metaTag,
                                        candidateCommands = finalCandidates,
                                    )
                                }
                                callbacks.onReplyFinished(speakerName, directive, combinedMeta, finalCandidates)
                                if (directive.expression != null || directive.action != null) {
                                    callbacks.onVisualDirective(speakerName, directive.expression, directive.action)
                                }
                                persistCurrentMessagesAsync()

                                // 双门控情景归并：按字数阈值 + 场景切点合并落库，不按固定轮数切碎
                                val sceneAnchor =
                                    EraSceneAnchor(
                                        place = chatContext.place.orEmpty(),
                                        date = chatContext.date.orEmpty(),
                                        clock = chatContext.clock.orEmpty(),
                                        intimate = chatContext.intimate,
                                        primarySpeaker = speakerName,
                                    )
                                val episodes =
                                    consolidator.onTurnCompleted(
                                        turnId = assistantMsgId,
                                        anchor = sceneAnchor,
                                        playerText = playerText,
                                        speakerName = speakerName,
                                        replyText = finalBody,
                                        recentStageActions = chatContext.recentPlayerActions,
                                    )
                                val bufChars = consolidator.bufferedCharCount()
                                val memHint =
                                    when {
                                        episodes.isNotEmpty() -> "已归并保存 ${episodes.size} 条完整情景记忆"
                                        bufChars > 0 -> "情景缓冲 ${bufChars}字"
                                        else -> "回复完成"
                                    }
                                finishRequest(token, combinedMeta ?: memHint)
                                if (episodes.isNotEmpty()) {
                                    val targetMem = memory
                                    scope.launch(Dispatchers.IO) {
                                        targetMem?.saveConsolidatedEpisodes(episodes)
                                    }
                                }
                            }

                            override fun onFailure(failure: ChatStreamFailure) {
                                if (currentRequestToken != token) return
                                val isCancelled = failure.kind == ChatFailureKind.CANCELLED
                                updateAssistantMessage(assistantMsgId) { msg ->
                                    msg.copy(
                                        content = msg.content.ifBlank { failure.safeMessage },
                                        deliveryState =
                                            if (isCancelled) {
                                                PersistedChatMessage.DeliveryState.COMPLETE
                                            } else {
                                                PersistedChatMessage.DeliveryState.FAILED
                                            },
                                    )
                                }
                                finishRequest(token, failure.safeMessage)
                                persistCurrentMessagesAsync()
                            }
                        }

                    val call = bundle.client.stream(promptMessages, observer, bundle.options)
                    if (currentRequestToken != token) {
                        runCatching { call.cancel() }
                    } else {
                        activeCall = call
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (currentRequestToken != token) return@launch
                    val reason = error.message?.take(160) ?: "发起对话请求失败"
                    updateAssistantMessage(assistantMsgId) { msg ->
                        msg.copy(
                            content = msg.content.ifBlank { reason },
                            deliveryState = PersistedChatMessage.DeliveryState.FAILED,
                        )
                    }
                    finishRequest(token, reason)
                    persistCurrentMessagesAsync()
                }
            }
    }

    fun refreshLivePromptPreview(
        gameDir: String?,
        screenKind: EraScreenKind,
        hud: EraHud?,
        effectivePlace: String?,
        intimate: Boolean,
        lines: List<TurnDisplayLine>,
        availableButtons: List<TurnButtonItem>,
        summonedCards: List<CustomCharaCard>,
    ) {
        val branch = ensureBranch(hud)
        val chatContext =
            contextBuilder.build(
                gameKey = gameKey,
                gameDir = gameDir,
                branch = branch,
                screenKind = screenKind,
                hud = hud,
                effectivePlace = effectivePlace,
                intimate = intimate,
                lines = lines,
                availableButtons = availableButtons,
                summonedCards = summonedCards,
            )
        val speaker = resolveSpeaker("", chatContext.members, _uiState.value.selectedSpeakerId)
        val speakerName = speaker?.name ?: hud?.target?.name ?: "幻想乡旅伴"
        val priorPersisted = toPersistedList(_uiState.value.messages)
        val activeBudgetTier = _uiState.value.budgetTier
        val useKojo = _uiState.value.kojoEnabled

        scope.launch(Dispatchers.IO) {
            val memResult =
                memory?.retrieve(
                    query = priorPersisted.lastOrNull()?.content.orEmpty().ifBlank { speakerName },
                    authoritativeFacts = chatContext.authoritativeFacts,
                    maxCharacters = activeBudgetTier.memoryMaxChars,
                ) ?: EraMemoryRetrievalResult(memories = emptyList(), statusNotice = "")
            val kojoBundle =
                if (useKojo) {
                    EraKojoExtractor.loadForTurn(
                        gameDir = chatContext.gameDir,
                        charaNo = speaker?.charaNo,
                        characterName = speakerName,
                        favorTier = speaker?.favorTier ?: EraFavorTier.LOW,
                        lastCommandId = chatContext.lastCommandId,
                        playerText = "",
                        personaMaxChars = activeBudgetTier.personaMaxChars,
                        voiceMaxChars = activeBudgetTier.kojoVoiceMaxChars,
                        dynamicMaxChars = activeBudgetTier.kojoDynamicMaxChars,
                    )
                } else {
                    EraKojoBundle()
                }
            val promptMessages =
                EraChatPromptBuilder.build(
                    context = chatContext,
                    speaker = speaker,
                    history = priorPersisted,
                    retrievedMemories = memResult.memories,
                    effectiveFacts = memResult.effectiveFacts,
                    kojoBundle = kojoBundle,
                    budgetTier = activeBudgetTier,
                    replyLengthPreset = _uiState.value.replyLengthPreset,
                    latestUserText = "（当前实时状态提示词预览）",
                )
            val previewText = formatPromptMessagesForPreview(promptMessages)
            _uiState.update { it.copy(lastPromptPreviewText = previewText) }
        }
    }

    private fun formatPromptMessagesForPreview(messages: List<PromptMessage>): String {
        val totalChars = messages.sumOf { it.content.length }
        return buildString {
            appendLine("=== 组装提示词预览（共 ${messages.size} 段 / $totalChars 字符）===")
            messages.forEachIndexed { idx, msg ->
                appendLine()
                appendLine("--- #${idx + 1} [${msg.role.name}] (${msg.content.length} 字) ---")
                appendLine(msg.content)
            }
        }
    }

    private fun resolveSpeaker(
        playerText: String,
        members: List<EraRoomMember>,
        forcedSpeakerId: String?,
    ): EraRoomMember? {
        if (members.isEmpty()) return null
        if (!forcedSpeakerId.isNullOrBlank()) {
            members.firstOrNull { it.id == forcedSpeakerId }?.let { return it }
        }
        val groupMembers = members.map { GroupMember(it.id, it.name) }
        val preferredPrev =
            _uiState.value.selectedSpeakerId
                ?.takeIf { id -> members.any { it.id == id } }
                ?: _uiState.value.lastSpeakerId
                    ?.takeIf { id -> members.any { it.id == id } }
                ?: members.firstOrNull { it.isPrimary }?.id
        val resolved = GroupSpeakerResolver.resolve(playerText, groupMembers, preferredPrev)
        return resolved?.let { r -> members.firstOrNull { it.id == r.speakerId } } ?: members.first()
    }

    private fun ensureBranch(hud: EraHud?): EraSaveBranch {
        val cur = _uiState.value.branch
        if (cur != null && activeBranchId == cur.id && repo != null) {
            branchStore.updateObservedTimestamp(gameKey, hud?.date, hud?.clock)
            return cur
        }
        val branch = branchStore.activeOrCreate(gameKey, hud?.date, hud?.clock)
        attachBranch(branch)
        return branch
    }

    private fun attachBranch(
        branch: EraSaveBranch,
        overrideMessages: List<PersistedChatMessage>? = null,
    ) {
        val currentMessages = _uiState.value.messages
        if (activeBranchId == branch.id && repo != null && overrideMessages == null) {
            _uiState.update { it.copy(branch = branch) }
            return
        }
        runCatching { repo?.close() }
        runCatching { memory?.close() }
        val convScope = EraMemoryScope.groupConversationId(gameKey, branch.id)
        val memScope = EraMemoryScope.branchMemoryScopeId(gameKey, branch.id)
        val legacyFile = ChatHistoryStore(appContext, "era-chat-legacy-${branch.id}.json")
        val newRepo =
            SqliteChatHistoryRepository(
                context = appContext,
                scopeId = convScope,
                legacyStore = legacyFile,
                databaseName = EraMemoryScope.ERA_CHAT_DATABASE_NAME,
            )
        repo = newRepo
        memory = EraChatMemory(appContext, memScope)
        activeBranchId = branch.id
        _uiState.update { it.copy(branch = branch) }

        scope.launch(Dispatchers.IO) {
            if (!overrideMessages.isNullOrEmpty()) {
                runCatching { newRepo.replaceAll(overrideMessages) }
            }
            val loaded = newRepo.load()
            val dbItems =
                when (loaded) {
                    is ChatHistoryLoadResult.Loaded ->
                        loaded.messages.takeLast(MAX_MEMORY_UI_MESSAGES).map(::fromPersisted)
                    else -> emptyList()
                }
            val finalItems =
                if (dbItems.isEmpty() && currentMessages.isNotEmpty() && overrideMessages == null) {
                    runCatching { newRepo.save(toPersistedList(currentMessages)) }
                    currentMessages
                } else {
                    dbItems
                }
            if (activeBranchId == branch.id) {
                val lastSpeaker = finalItems.lastOrNull { it.role == "assistant" }?.speakerId
                _uiState.update {
                    it.copy(
                        branch = branch,
                        messages = finalItems,
                        lastSpeakerId = lastSpeaker,
                        statusHint = if (finalItems.isEmpty()) "就绪 · 可自由发言或 @角色名" else "",
                    )
                }
            }
        }
    }

    private fun updateAssistantMessage(
        messageId: String,
        transform: (EraChatMessageItem) -> EraChatMessageItem,
    ) {
        _uiState.update { state ->
            val idx = state.messages.indexOfFirst { it.id == messageId }
            if (idx < 0) return@update state
            val next = state.messages.toMutableList()
            next[idx] = transform(next[idx])
            state.copy(messages = next)
        }
    }

    private fun finishRequest(
        token: String,
        hint: String,
    ) {
        if (currentRequestToken == token) {
            currentRequestToken = null
            activeCall = null
        }
        _uiState.update { it.copy(busy = false, statusHint = hint) }
    }

    private fun persistCurrentMessagesAsync() {
        val currentRepo = repo ?: return
        val snapshot = toPersistedList(_uiState.value.messages)
        scope.launch(Dispatchers.IO) {
            runCatching { currentRepo.save(snapshot) }
        }
    }

    private fun toPersistedList(items: List<EraChatMessageItem>): List<PersistedChatMessage> =
        items.map { item ->
            PersistedChatMessage(
                id = item.id,
                role = item.role,
                content = item.content.take(PersistedChatMessage.MAX_MESSAGE_CHARS),
                createdAtEpochMillis = item.createdAtMs.coerceAtLeast(0L),
                deliveryState = item.deliveryState,
                speakerId = item.speakerId,
                speakerName = item.speakerName,
            )
        }

    private fun fromPersisted(msg: PersistedChatMessage): EraChatMessageItem =
        EraChatMessageItem(
            id = msg.id,
            role = msg.role,
            speakerId = msg.speakerId,
            speakerName = msg.speakerName,
            content = msg.content,
            createdAtMs = msg.createdAtEpochMillis,
            deliveryState = msg.deliveryState,
        )

    private companion object {
        const val MAX_MEMORY_UI_MESSAGES = 200
    }
}

private val CALC_LINE_REGEX = Regex("""\d+\s+[+\-＋－]\s+\d+\s*=\s*\d+""")
