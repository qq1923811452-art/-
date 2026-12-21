@file:Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod", "MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.memory.VectorSnapshotCache
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.security.ChatCredentialStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryOverrideStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicTemporalFactStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.core.storage.MemoryScopeId
import com.mistbell.tavern.v3.core.storage.MemoryScopeMigration
import com.mistbell.tavern.v3.core.storage.MemoryScopeStorageLock
import com.mistbell.tavern.v3.core.storage.MemoryTextMemoryCache
import com.mistbell.tavern.v3.core.storage.VectorSnapshotMemoryCache
import com.mistbell.tavern.v3.feature.character.CharacterArtMemory
import com.mistbell.tavern.v3.feature.character.CharacterVisualIndex
import com.mistbell.tavern.v3.feature.companion.AiCompanionSignals
import com.mistbell.tavern.v3.feature.embedding.EmbeddingEngineProcessHolder
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2MemoryRuntime
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2ModelAssetManager
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2RuntimeAdapter
import com.mistbell.tavern.v3.feature.embedding.EmbeddingGemma2TextPolicy
import com.mistbell.tavern.v3.feature.embedding.EmbeddingModalityConfig
import com.mistbell.tavern.v3.feature.memory.MemoryConsolidationClient
import com.mistbell.tavern.v3.feature.memory.MemoryConsolidationCoordinator
import com.mistbell.tavern.v3.feature.memory.MemoryCredentialResolver
import com.mistbell.tavern.v3.feature.memory.MemoryEditDraft
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionJobRepository
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionJobStore
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionQueueWorker
import com.mistbell.tavern.v3.feature.memory.MemoryStatusReader
import com.mistbell.tavern.v3.feature.memory.MemoryStatusSnapshot
import com.mistbell.tavern.v3.feature.memory.SessionMemoryDeleteResult
import com.mistbell.tavern.v3.feature.memory.SessionMemoryLoadResult
import com.mistbell.tavern.v3.feature.memory.SessionMemoryRepository
import com.mistbell.tavern.v3.feature.memory.SessionMemoryRollbackResult
import com.mistbell.tavern.v3.feature.memory.SessionMemorySaveResult
import com.mistbell.tavern.v3.feature.sessions.SessionKind
import com.mistbell.tavern.v3.feature.sessions.SessionParticipant
import com.mistbell.tavern.v3.feature.sessions.SessionStore
import com.mistbell.tavern.v3.feature.sessions.ui.GroupCandidate
import com.mistbell.tavern.v3.feature.sessions.ui.SessionListScreen
import com.mistbell.tavern.v3.feature.worldbook.WorldBookLibraryStore
import com.mistbell.tavern.v3.ui.tavern.SendButtonState
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernSendButton
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal val CHAT_EMBEDDING_DIMENSION_OPTIONS = listOf(128, 256, 512, 768, 1024, 1536, 2048)

/**
 * Minimal end-to-end chat screen for 3.0 development.
 * Provider settings and the API key remain in screen memory only; they are not persisted.
 */
@Suppress("ReturnCount") // Loading, memory and settings surfaces exit before composing the chat.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    onBack: () -> Unit,
    onSessionListVisibilityChange: (Boolean) -> Unit = {},
    onImportEraGame: () -> Unit = {},
    onOpenEraGame: () -> Unit = {},
    onOpenCompanionConfig: () -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val chatViewModel: ChatViewModel = viewModel()
    val chatUiState by chatViewModel.uiState.collectAsStateWithLifecycle()
    val settings =
        remember(context) {
            context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        }
    var baseUrl by remember(settings) {
        mutableStateOf(settings.getString("chat_api_base_url", "https://api.odys.work/v1") ?: "https://api.odys.work/v1")
    }
    var modelId by remember(settings) {
        mutableStateOf(settings.getString("chat_model_id", "") ?: "")
    }
    val chatGenerationPreferences =
        remember(context) {
            ChatGenerationPreferences(context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE))
        }
    val chatCredentialStore = remember(context) { ChatCredentialStore(context) }
    var apiKey by remember {
        mutableStateOf(
            chatGenerationPreferences.credentialHandle
                ?.let { handle -> chatCredentialStore.resolve(handle) }
                .orEmpty(),
        )
    }
    var streamEnabled by remember { mutableStateOf(chatGenerationPreferences.streamEnabled) }
    var thinkingEnabled by remember { mutableStateOf(chatGenerationPreferences.thinkingEnabled) }
    var hasSavedChatCredential by remember {
        mutableStateOf(
            chatGenerationPreferences.credentialHandle?.let(chatCredentialStore::contains) == true,
        )
    }
    var chatSettingsStatus by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val handle = chatGenerationPreferences.credentialHandle ?: return@LaunchedEffect
        if (!chatCredentialStore.contains(handle)) {
            chatGenerationPreferences.setCredentialHandle(null)
            hasSavedChatCredential = false
            apiKey = ""
            chatSettingsStatus = "已保存的密钥已失效，请重新输入"
        }
    }
    var busy by remember { mutableStateOf(false) }
    var activeCall by remember { mutableStateOf<okhttp3.Call?>(null) }
    val requestGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    var memoryBaseUrl by remember(settings) {
        mutableStateOf(settings.getString("memory_api_base_url", "https://api.odys.work/v1") ?: "https://api.odys.work/v1")
    }
    var memoryModelId by remember(settings) {
        mutableStateOf(settings.getString("memory_model_id", "") ?: "")
    }
    var memoryApiKey by remember { mutableStateOf("") }
    var historyReady by remember { mutableStateOf(false) }
    var historyLoadFailed by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("填写模型 ID 和 API 配置后即可测试聊天。") }
    var memoryConversationId by remember(settings) {
        mutableStateOf(
            settings.getString("memory_extraction_conversation_id", null)
                ?.takeIf(String::isNotBlank)
                ?: UUID.randomUUID().toString().also { generated ->
                    settings.edit().putString("memory_extraction_conversation_id", generated).apply()
                },
        )
    }
    var selectedCharacterId by remember(settings) {
        mutableStateOf(settings.getString("active_character_id", "") ?: "")
    }
    val activeMemoryRoleId = selectedCharacterId.takeIf(String::isNotBlank) ?: "default-character"
    val sessionStore = remember(context) { SessionStore(context) }
    // Resolve persisted kind before selecting a memory scope, including initial app startup.
    var sessions by remember(sessionStore) { mutableStateOf(sessionStore.list()) }
    LaunchedEffect(memoryConversationId, sessions) {
        val currentSession = sessions.firstOrNull { it.id == memoryConversationId }
        val sessionRole = currentSession?.roleId?.takeIf(String::isNotBlank)
        if (sessionRole != null &&
            currentSession.kind == SessionKind.SINGLE &&
            sessionRole != selectedCharacterId
        ) {
            selectedCharacterId = sessionRole
            ChatCharacterSelectionCoordinator(settings).select(sessionRole)
        }
    }
    val isGroupMemoryScope = sessions.firstOrNull { it.id == memoryConversationId }?.kind == SessionKind.GROUP
    // Only one-to-one conversations share character memory. A group's other participants must
    // not write facts into the host character's private conversations, and group scopes use their
    // own `group:` namespace so importing a group archive never collides with 1-on-1 tombstones.
    val conversationMemoryScopeId =
        remember(activeMemoryRoleId, memoryConversationId) {
            MemoryScopeId.forRoleAndConversation(activeMemoryRoleId, memoryConversationId)
        }
    val memoryScopeId =
        remember(activeMemoryRoleId, memoryConversationId, isGroupMemoryScope) {
            if (isGroupMemoryScope) {
                MemoryScopeId.forGroupConversation(memoryConversationId)
            } else {
                MemoryScopeId.forRole(activeMemoryRoleId)
            }
        }
    var showSessionList by remember { mutableStateOf(true) }
    LaunchedEffect(showSessionList) { onSessionListVisibilityChange(showSessionList) }
    var lastGroupSpeakerId by remember { mutableStateOf<String?>(null) }
    var lastPromptMessages by remember { mutableStateOf<List<PromptMessage>>(emptyList()) }
    var memoryExtractionEnabled by remember {
        mutableStateOf(settings.getBoolean("memory_extraction_enabled", true))
    }
    var showPromptPreview by remember { mutableStateOf(false) }
    var showCharacterPicker by remember { mutableStateOf(false) }
    var messageActionTarget by remember { mutableStateOf<ChatMessageActionTarget?>(null) }
    var messageEditTarget by remember { mutableStateOf<ChatMessageActionTarget?>(null) }
    var showCreateSession by remember { mutableStateOf(false) }
    var showSessionSettings by remember { mutableStateOf(false) }
    LaunchedEffect(sessionStore) {
        val current = memoryConversationId
        val existing = sessionStore.list()
        if (existing.none { it.id == current }) {
            runCatching { sessionStore.create(activeMemoryRoleId, "新对话", id = current) }
        }
        sessions = sessionStore.list()
    }
    var memoryIndexRebuildInFlight by remember { mutableStateOf(false) }
    val historyDeletionGuard = remember { HistoryDeletionGuard() }
    var memoryStatusNotice by remember { mutableStateOf("") }
    var maxTokensText by remember(settings) {
        mutableStateOf(settings.getInt("chat_max_tokens", 4096).coerceIn(1, 200_000).toString())
    }
    var usageSummary by remember { mutableStateOf("Token 用量：本轮尚无服务端 usage 数据") }
    val history = remember { mutableStateListOf<ChatLine>() }
    var loadedHistoryScope by remember { mutableStateOf<String?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val conversationHistoryScope = memoryConversationId.ifBlank { conversationMemoryScopeId }
    val historyWindowPlanner = remember(conversationHistoryScope) { StableConversationWindowPlanner() }
    val chatMediaStore = remember(context) { ChatMediaStore(ChatMediaStore.directoryOf(context.filesDir)) }
    val attachmentIndexStore =
        remember(context) { ChatMediaAttachmentIndexStore(ChatMediaStore.directoryOf(context.filesDir)) }
    val voiceRecorder = remember { WavVoiceNoteRecorder() }
    var pendingAttachments by remember(memoryConversationId) { mutableStateOf(emptyList<ChatMediaAttachment>()) }
    val pendingAttachmentsRef =
        remember(memoryConversationId) {
            java.util.concurrent.atomic.AtomicReference<List<ChatMediaAttachment>>(emptyList())
        }
    var imagePickTargetConversationId by remember { mutableStateOf<String?>(null) }
    var isRecordingVoice by remember { mutableStateOf(false) }
    var isStoppingVoice by remember { mutableStateOf(false) }

    fun updatePendingAttachments(next: List<ChatMediaAttachment>) {
        pendingAttachmentsRef.set(next)
        pendingAttachments = next
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceRecorder.cancel()
            WavVoiceNotePlayer.stop()
        }
    }
    DisposableEffect(memoryConversationId) {
        onDispose {
            val abandoned = pendingAttachmentsRef.getAndSet(emptyList())
            if (abandoned.isNotEmpty()) {
                ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                    cleanupOrphanedChatMediaFiles(
                        chatMediaStore,
                        attachmentIndexStore,
                        abandoned.map(ChatMediaAttachment::fileName),
                    )
                }
            }
        }
    }

    // Manual memory edits live in their own scope-partitioned store; the ledger stays untouched.
    val sessionMemoryRepository =
        remember(context, memoryScopeId) {
            SessionMemoryRepository(
                factStore =
                    AtomicTemporalFactStore(
                        context.applicationContext,
                        MemoryScopeFileNames.forScope(AtomicTemporalFactStore.DEFAULT_FILE_NAME, memoryScopeId),
                    ),
                memoryTextStore =
                    AtomicMemoryTextStore(
                        context.applicationContext,
                        MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, memoryScopeId),
                    ),
                overrideStore =
                    AtomicMemoryOverrideStore(
                        context.applicationContext,
                        MemoryScopeFileNames.forScope(AtomicMemoryOverrideStore.DEFAULT_FILE_NAME, memoryScopeId),
                    ),
            )
        }
    var memorySummary by remember(memoryScopeId) { mutableStateOf<String?>(null) }
    var showMemoryScreen by remember(memoryScopeId) { mutableStateOf(false) }
    var consolidatingMemory by remember(memoryScopeId) { mutableStateOf(false) }
    var memoryScreenState by remember(memoryScopeId) {
        mutableStateOf<SessionMemoryUiState>(SessionMemoryUiState.Loading)
    }
    var memoryStatus by remember(memoryScopeId) { mutableStateOf<MemoryStatusSnapshot?>(null) }
    val diagnosticStore = remember(context) { DiagnosticLogStore(context.applicationContext.filesDir) }
    val historyStore =
        remember(context, conversationHistoryScope) {
            val legacyStore =
                ChatHistoryStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(ChatHistoryStore.DEFAULT_FILE_NAME, conversationHistoryScope),
                )
            SqliteChatHistoryRepository(
                context.applicationContext,
                conversationHistoryScope,
                legacyStore,
                legacyScopeId =
                    conversationMemoryScopeId
                        .takeIf { it.isNotBlank() && it != conversationHistoryScope },
                legacyFileStore =
                    conversationMemoryScopeId
                        .takeIf { it.isNotBlank() && it != conversationHistoryScope }
                        ?.let { scope ->
                            ChatHistoryStore(
                                context.applicationContext,
                                MemoryScopeFileNames.forScope(ChatHistoryStore.DEFAULT_FILE_NAME, scope),
                            )
                        },
                onDiagnostic = { event, detail -> diagnosticStore.warn(event, detail) },
            )
        }
    DisposableEffect(historyStore) {
        onDispose { historyStore.close() }
    }
    val memoryCredentialStore = remember(context) { AndroidKeystoreMemoryCredentialStore(context.applicationContext) }
    val coroutineScope = rememberCoroutineScope()

    fun startVoiceRecording() {
        val targetConversationId = memoryConversationId
        val started =
            voiceRecorder.start { autoWav, errorMsg ->
                mainHandler.post {
                    isRecordingVoice = false
                    if (autoWav != null && memoryConversationId == targetConversationId) {
                        coroutineScope.launch {
                            runCatching { withContext(Dispatchers.IO) { chatMediaStore.saveAudioWav(autoWav) } }
                                .onSuccess { saved ->
                                    if (memoryConversationId == targetConversationId &&
                                        pendingAttachments.size < ChatMediaAttachmentIndexStore.MAX_ATTACHMENTS_PER_MESSAGE
                                    ) {
                                        updatePendingAttachments(pendingAttachments + saved)
                                        status = "语音已达到 30 秒上限并保存。"
                                    } else {
                                        val stillPending = pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                                        ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                                            cleanupOrphanedChatMediaFiles(
                                                chatMediaStore,
                                                attachmentIndexStore,
                                                listOf(saved.fileName),
                                                stillPending,
                                            )
                                        }
                                    }
                                }
                                .onFailure { error ->
                                    status = "语音保存失败：${error.message ?: error::class.java.simpleName}"
                                }
                        }
                    } else if (!errorMsg.isNullOrBlank()) {
                        status = "录音中断：$errorMsg"
                    }
                }
            }
        isRecordingVoice = started
        status =
            if (!started) {
                voiceRecorder.lastErrorOrNull() ?: "无法启动录音。"
            } else {
                "正在录制 16 kHz 语音……再次点击“停”完成录制。"
            }
    }

    val recordAudioPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startVoiceRecording()
            } else {
                status = "未授予麦克风权限，无法录制语音。"
            }
        }

    val chatImagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val targetConversationId = imagePickTargetConversationId ?: memoryConversationId
            imagePickTargetConversationId = null
            if (uri != null) {
                coroutineScope.launch {
                    runCatching {
                        val bytes =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    val out = java.io.ByteArrayOutputStream()
                                    val buffer = ByteArray(8_192)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(out.size() + count <= ChatMediaStore.MAX_IMAGE_BYTES) {
                                            "图片超过 8 MiB 限制。"
                                        }
                                        out.write(buffer, 0, count)
                                    }
                                    out.toByteArray()
                                } ?: error("无法读取所选图片。")
                            }
                        withContext(Dispatchers.IO) { chatMediaStore.saveImage(bytes) }
                    }.onSuccess { saved ->
                        if (memoryConversationId == targetConversationId &&
                            pendingAttachments.size < ChatMediaAttachmentIndexStore.MAX_ATTACHMENTS_PER_MESSAGE
                        ) {
                            updatePendingAttachments(pendingAttachments + saved)
                        } else {
                            val stillPending = pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                            ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                                cleanupOrphanedChatMediaFiles(
                                    chatMediaStore,
                                    attachmentIndexStore,
                                    listOf(saved.fileName),
                                    stillPending,
                                )
                            }
                        }
                    }.onFailure { error ->
                        status = "添加图片失败：${error.message ?: error::class.java.simpleName}"
                    }
                }
            }
        }

    suspend fun loadSessionMemory(): SessionMemoryUiState =
        withContext(Dispatchers.IO) {
            when (val loaded = sessionMemoryRepository.load(memoryScopeId)) {
                SessionMemoryLoadResult.Missing -> SessionMemoryUiState.Ready(emptyList(), 0L)
                is SessionMemoryLoadResult.Unavailable -> SessionMemoryUiState.Failed(loaded.safeReason)
                is SessionMemoryLoadResult.Loaded ->
                    SessionMemoryUiState.Ready(
                        entries = loaded.entries,
                        revision = loaded.revision,
                        issue = loaded.overrideIssue,
                    )
            }
        }

    fun refreshSessionMemory(notice: String? = null) {
        memoryScreenState = SessionMemoryUiState.Loading
        coroutineScope.launch {
            memoryStatus =
                withContext(Dispatchers.IO) {
                    MemoryStatusReader.read(context.applicationContext, memoryScopeId)
                }
            val loaded = loadSessionMemory()
            memoryScreenState =
                if (loaded is SessionMemoryUiState.Ready) {
                    loaded.copy(notice = notice ?: loaded.notice)
                } else {
                    loaded
                }
        }
    }
    val historySaveMutex = remember { Mutex() }
    val historySaveRevision = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    var memoryScopeReady by remember(memoryScopeId, conversationMemoryScopeId) { mutableStateOf(false) }
    var memoryScopeFailed by remember(memoryScopeId, conversationMemoryScopeId) { mutableStateOf(false) }
    var memoryScopeRetry by remember(memoryScopeId, conversationMemoryScopeId) { mutableStateOf(0) }
    // Queue claim validation and the copy are serialized: an old in-flight worker cannot write
    // into the legacy store between copying it and rebinding its persisted job.
    LaunchedEffect(memoryScopeId, conversationMemoryScopeId, memoryScopeRetry) {
        memoryScopeReady = false
        memoryScopeFailed = false
        if (isGroupMemoryScope) {
            MemoryExtractionQueueWorker.enqueue(context.applicationContext)
            memoryScopeReady = true
            return@LaunchedEffect
        }
        val migrated =
            withContext(Dispatchers.IO) {
                runCatching {
                    MemoryExtractionJobRepository(MemoryExtractionJobStore(context.applicationContext)).migrateScope(
                        legacyMemoryScopeId = conversationMemoryScopeId,
                        roleMemoryScopeId = memoryScopeId,
                        historyScopeId = conversationHistoryScope,
                    ) {
                        !MemoryScopeMigration.copyConversationScopeToRole(
                            context.applicationContext,
                            memoryScopeId,
                            conversationMemoryScopeId,
                        ).failed
                    }
                }.isSuccess
            }
        if (migrated) MemoryExtractionQueueWorker.enqueue(context.applicationContext)
        memoryScopeReady = migrated
        memoryScopeFailed = !migrated
        diagnosticStore.info(
            "memory.scope.migration_checked",
            "ready=$migrated; scope=${memoryScopeId.take(8)}",
        )
    }
    val activeWorldbookId =
        remember(settings) {
            settings.getString("active_worldbook_id", "") ?: ""
        }
    var worldbookLibrary by remember(context) { mutableStateOf(emptyList<com.mistbell.tavern.v3.feature.worldbook.WorldBook>()) }
    LaunchedEffect(context) {
        worldbookLibrary =
            withContext(Dispatchers.IO) {
                WorldBookLibraryStore(File(context.filesDir, "worldbooks")).list()
            }
    }
    val sessionWorldbookId =
        sessions.firstOrNull { it.id == memoryConversationId }
            ?.worldbookId.orEmpty()
    val sessionWorldbookExists = worldbookLibrary.any { it.id == sessionWorldbookId }
    val effectiveWorldbookId =
        when {
            sessionWorldbookId.isNotBlank() && sessionWorldbookExists -> sessionWorldbookId
            else -> activeWorldbookId
        }
    val worldbookSession =
        rememberChatWorldBookSessionState(
            context = context,
            settings = settings,
            diagnosticStore = diagnosticStore,
            roleId = activeMemoryRoleId,
            conversationId = memoryConversationId,
            worldbookId = effectiveWorldbookId,
        )
    var characterCards by remember(context) { mutableStateOf(emptyList<com.mistbell.tavern.v3.feature.character.StoredCharacterCard>()) }
    val selectedCharacter = characterCards.firstOrNull { it.id == selectedCharacterId }
    val activeSession = sessions.firstOrNull { it.id == memoryConversationId }
    val stagePortraitFileName =
        if (isGroupMemoryScope) null else selectedCharacter?.card?.portraitFileName
    var activeExpressionPortrait by remember(selectedCharacterId, memoryConversationId) {
        mutableStateOf<String?>(null)
    }
    var stageBlushLevel by remember(selectedCharacterId, memoryConversationId) { mutableStateOf(0f) }
    var stageIntimateBreath by remember(selectedCharacterId, memoryConversationId) { mutableStateOf(false) }
    var stageAction by remember(selectedCharacterId, memoryConversationId) { mutableStateOf(ChatPortraitAction.NONE) }
    var stageActionSeq by remember(selectedCharacterId, memoryConversationId) { mutableStateOf(0) }
    val portraitMatchSeq = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    LaunchedEffect(selectedCharacterId, memoryConversationId) {
        portraitMatchSeq.incrementAndGet()
    }

    val validStagePortraitFiles =
        remember(selectedCharacter) {
            buildSet {
                selectedCharacter?.card?.portraitFileName?.let(::add)
                selectedCharacter?.card?.expressionPortraitFileNames?.forEach(::add)
            }
        }
    val effectiveStagePortraitFileName =
        if (isGroupMemoryScope) {
            null
        } else {
            activeExpressionPortrait?.takeIf { it in validStagePortraitFiles }
                ?: stagePortraitFileName
                ?: selectedCharacter?.card?.expressionPortraitFileNames?.firstOrNull(String::isNotBlank)
        }
    val hasStagePortrait = !effectiveStagePortraitFileName.isNullOrBlank()
    val portraitStageState =
        effectiveStagePortraitFileName?.let { fileName ->
            ChatPortraitStageState(
                characterName = selectedCharacter?.card?.name ?: "角色",
                portraitFileName = fileName,
                blushLevel = stageBlushLevel,
                intimateBreath = stageIntimateBreath,
                action = stageAction,
                actionSeq = stageActionSeq,
            )
        }

    fun triggerPortraitExpressionMatch(
        contextText: String,
        targetCharacterId: String = selectedCharacterId,
        targetConversationId: String = memoryConversationId,
    ) {
        if (isGroupMemoryScope) return
        val card = characterCards.firstOrNull { it.id == targetCharacterId }?.card ?: return
        if (card.expressionPortraitFileNames.isEmpty() || contextText.isBlank()) return
        val matchSeq = portraitMatchSeq.incrementAndGet()
        val currentDisplayed = effectiveStagePortraitFileName
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                val assets =
                    EmbeddingGemma2ModelAssetManager(
                        modelDirectory = File(context.filesDir, "models"),
                        preferQualcommSm8650Model = settings.getBoolean("embedding_qualcomm_sm8650_model", false),
                        allowCustomModel = settings.getBoolean("embedding_allow_custom_model", false),
                    )
                val installed = assets.verifyInstalled() ?: return@runCatching
                val dims =
                    settings.getInt("embedding_output_dimensions", EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS)
                        .takeIf { it in EmbeddingGemma2TextPolicy.supportedDimensions }
                        ?: EmbeddingGemma2TextPolicy.NATIVE_DIMENSIONS
                val engine =
                    EmbeddingEngineProcessHolder.acquire(
                        context = context.applicationContext,
                        modelFile = installed.file,
                        npuModelCompatible = installed.isQualcommSm8650Optimized,
                        diagnostics = diagnosticStore,
                        modalities = EmbeddingModalityConfig.VISION,
                    )
                val adapter = EmbeddingGemma2RuntimeAdapter(engine = engine, outputDimensions = dims)
                if (!adapter.supportsVision) return@runCatching
                val cacheNs =
                    "${EmbeddingGemma2MemoryRuntime.snapshotIdentity(adapter.model.modelId, installed.sha256)}|dims=$dims"
                val match =
                    CharacterVisualIndex.matchBestPortrait(
                        card = card,
                        dialogueContext = contextText,
                        currentPortraitFileName = currentDisplayed,
                        loadArtBytes = { fileName -> CharacterArtMemory.getOrLoad(context.filesDir, fileName) },
                        embedQuery = { q -> adapter.embedQueries(listOf(q)).vectors.single() },
                        embedImages = { batch -> adapter.embedImages(batch).vectors },
                        cacheNamespace = cacheNs,
                        diskCacheDir = CharacterVisualIndex.defaultCacheDir(context),
                        onDiagnostic = { event, detail -> diagnosticStore.info(event, detail) },
                    )
                if (match.changed && match.selectedFileName != null) {
                    mainHandler.post {
                        if (portraitMatchSeq.get() == matchSeq &&
                            selectedCharacterId == targetCharacterId &&
                            memoryConversationId == targetConversationId
                        ) {
                            activeExpressionPortrait = match.selectedFileName
                        }
                    }
                }
            }
        }
    }

    fun applyTurnRouteToPortrait(
        decision: TurnRouteDecision,
        userText: String,
        targetCharacterId: String,
        targetConversationId: String,
    ) {
        if (selectedCharacterId != targetCharacterId || memoryConversationId != targetConversationId) return
        val directive = decision.portraitDirective
        if (directive != null && hasStagePortrait) {
            stageBlushLevel = directive.blushLevel.coerceIn(0f, 1f)
            stageIntimateBreath = directive.intimateBreath
            if (directive.action != ChatPortraitAction.NONE) {
                stageAction = directive.action
                stageActionSeq += 1
            }
        }
        if (decision.suppressMemoryRetrieval) return
        val sceneHint =
            if (decision.scene != TurnSceneCategory.NEUTRAL) {
                "${decision.scene.wireName}: $userText"
            } else {
                userText
            }
        triggerPortraitExpressionMatch(sceneHint, targetCharacterId, targetConversationId)
    }
    var drawerExpanded by remember { mutableStateOf(false) }
    val recentDialogueSnippet =
        history
            .takeLast(2)
            .mapNotNull { line -> line.activeContent.trim().takeIf(String::isNotEmpty)?.take(60) }
            .joinToString(" / ")
    var previousBusy by remember { mutableStateOf(false) }
    LaunchedEffect(busy) {
        if (previousBusy && !busy) {
            AiCompanionSignals.lastReplyCompletedSeq += 1
            val latestReply =
                history
                    .lastOrNull {
                        it.role == "assistant" &&
                            it.deliveryState == PersistedChatMessage.DeliveryState.COMPLETE
                    }
                    ?.activeContent
                    ?.let { ChatMessageRichText.splitThinking(it).second }
                    ?.trim()
                    ?.take(240)
            if (!latestReply.isNullOrEmpty()) {
                triggerPortraitExpressionMatch(latestReply)
            }
        }
        previousBusy = busy
    }
    LaunchedEffect(showSessionList, hasStagePortrait, drawerExpanded, chatUiState.draft, busy, recentDialogueSnippet) {
        AiCompanionSignals.hideForPureStage = !showSessionList && hasStagePortrait && !drawerExpanded
        AiCompanionSignals.isUserTyping = !showSessionList && drawerExpanded && chatUiState.draft.isNotBlank()
        AiCompanionSignals.isAiGenerating = busy
        AiCompanionSignals.recentContextSnippet = recentDialogueSnippet
    }
    DisposableEffect(Unit) {
        onDispose {
            AiCompanionSignals.hideForPureStage = false
            AiCompanionSignals.isUserTyping = false
            AiCompanionSignals.isAiGenerating = false
        }
    }
    var drawerInitializedKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(showSessionList, memoryConversationId, characterCards.isNotEmpty()) {
        if (showSessionList) {
            drawerInitializedKey = null
        } else {
            val sessionKey = "$memoryConversationId|$isGroupMemoryScope|${characterCards.isNotEmpty()}"
            if (drawerInitializedKey == null ||
                (drawerInitializedKey != sessionKey && !drawerExpanded)
            ) {
                drawerExpanded = !hasStagePortrait
                drawerInitializedKey = sessionKey
            }
        }
    }

    val libraryLoadingCoordinator =
        remember(context, diagnosticStore) {
            ChatLibraryLoadingCoordinator(context.applicationContext, diagnosticStore)
        }

    ChatLibraryLoadingLifecycle(
        context = context,
        coordinator = libraryLoadingCoordinator,
        selectedCharacterId = selectedCharacterId,
        setSelectedCharacterId = { nextId ->
            selectedCharacterId = nextId
            ChatCharacterSelectionCoordinator(settings).select(nextId)
        },
        setCharacterCards = { characterCards = it },
        revision = com.mistbell.tavern.v3.feature.character.CharacterLibraryRevision.value,
    )
    val memoryExtractionInFlight = remember { mutableSetOf<String>() }

    val historySaveCoordinator =
        remember(
            historyStore,
            coroutineScope,
            historySaveMutex,
            historySaveRevision,
            diagnosticStore,
        ) {
            ChatHistorySaveCoordinator(
                historyStore = historyStore,
                coroutineScope = coroutineScope,
                saveMutex = historySaveMutex,
                saveRevision = historySaveRevision,
                diagnosticStore = diagnosticStore,
            )
        }

    fun savePromptSnapshot(
        conversationId: String,
        messages: List<PromptMessage>,
    ) {
        if (conversationId.isBlank()) return
        val encoded =
            JSONArray().apply {
                messages.forEach { message ->
                    put(JSONObject().put("role", message.role.name).put("content", message.content))
                }
            }.toString()
        settings.edit().putString("chat_last_prompt_$conversationId", encoded).apply()
    }

    fun loadPromptSnapshot(conversationId: String): List<PromptMessage> {
        val raw =
            if (conversationId.isBlank()) {
                null
            } else {
                settings.getString("chat_last_prompt_$conversationId", null)
            }
        return raw?.let { encoded ->
            runCatching {
                val array = JSONArray(encoded)
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val role =
                        runCatching { PromptRole.valueOf(item.optString("role")) }.getOrNull()
                            ?: return@mapNotNull null
                    PromptMessage(role, item.optString("content"))
                }
            }.getOrDefault(emptyList())
        } ?: emptyList()
    }

    fun clearPromptSnapshot(conversationId: String = memoryConversationId) {
        if (conversationId.isNotBlank()) {
            settings.edit().remove("chat_last_prompt_$conversationId").apply()
        }
        lastPromptMessages = emptyList()
    }

    fun saveUsageSummary(
        conversationId: String,
        summary: String,
    ) {
        if (conversationId.isNotBlank()) {
            settings.edit().putString("chat_usage_$conversationId", summary).apply()
        }
    }

    fun effectiveMaxTokens(): Int =
        settings.getInt("chat_max_tokens", maxTokensText.toIntOrNull() ?: 4096)
            .coerceIn(1, 200_000)

    fun persistHistory() {
        if (historyDeletionGuard.isDeleting(memoryConversationId)) {
            status = "正在删除会话，暂不保存历史。"
            return
        }
        val startedNanos = System.nanoTime()
        val snapshot = ChatHistorySnapshotFactory.create(history)
        historySaveCoordinator.save(snapshot)
        val preview =
            snapshot.lastOrNull { it.content.isNotBlank() }
                ?.content
                ?.trim()
                ?.replace('\n', ' ')
                ?.take(80)
                .orEmpty()
        if (memoryConversationId.isNotBlank() && preview.isNotEmpty()) {
            if (sessionStore.touch(memoryConversationId, preview, snapshot.size)) {
                sessions = sessionStore.list()
            }
        }
        val elapsedMillis = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
        diagnosticStore.info(
            "chat.history.scheduled",
            "messages=${snapshot.size}; snapshotMs=$elapsedMillis",
        )
    }

    fun rollbackMemoryForTurns(
        turnIds: Set<String>,
        reason: String,
        targetMemoryScopeId: String = memoryScopeId,
        targetHistoryScopeId: String = conversationHistoryScope,
    ) {
        if (turnIds.isEmpty()) return
        coroutineScope.launch(Dispatchers.IO) {
            runCatching {
                MemoryExtractionQueueWorker.rollbackTurns(
                    context = context.applicationContext,
                    memoryScopeId = targetMemoryScopeId,
                    historyScopeId = targetHistoryScopeId,
                    turnIds = turnIds,
                )
            }.onSuccess { result ->
                when (result) {
                    is SessionMemoryRollbackResult.RolledBack ->
                        diagnosticStore.info(
                            "memory.turns.rolled_back",
                            "reason=$reason; turns=${turnIds.size}; " +
                                "removed=${result.removedFacts}; restored=${result.restoredFacts}; " +
                                "summaries=${result.removedSceneSummaries}",
                        )
                    is SessionMemoryRollbackResult.Failed ->
                        diagnosticStore.warn(
                            "memory.turns.rollback_failed",
                            "reason=$reason; detail=${result.safeReason.take(80)}",
                        )
                }
            }.onFailure { error ->
                diagnosticStore.warn(
                    "memory.turns.rollback_failed",
                    "reason=$reason; error=${error::class.java.simpleName}",
                )
            }
        }
    }

    val memoryOperationsCoordinator =
        remember(
            context,
            memoryCredentialStore,
            historyStore,
            historySaveMutex,
            coroutineScope,
            diagnosticStore,
            memoryScopeId,
            conversationHistoryScope,
        ) {
            ChatMemoryOperationsCoordinator(
                context = context,
                memoryCredentialStore = memoryCredentialStore,
                historyStore = historyStore,
                historySaveMutex = historySaveMutex,
                coroutineScope = coroutineScope,
                diagnosticStore = diagnosticStore,
                memoryScopeId = memoryScopeId,
                historyScopeId = conversationHistoryScope,
                isIndexRebuildInFlight = { memoryIndexRebuildInFlight },
                setIndexRebuildInFlight = { memoryIndexRebuildInFlight = it },
                isChatBusy = { busy },
                setStatus = { status = it },
                historySaveRevision = historySaveRevision,
            )
        }

    @Suppress("LongMethod", "TooGenericExceptionCaught")
    fun regenerateReply(targetMessageId: String) {
        if (busy) {
            status = "生成中，请先等待当前回复完成。"
            return
        }
        val plan = RegeneratePlanner.plan(history.toList(), targetMessageId)
        if (plan == null) {
            status = "无法重新生成：找不到对应的用户消息。"
            return
        }
        val requestToken = requestGeneration.incrementAndGet()

        fun ownsRequest(): Boolean = requestGeneration.get() == requestToken
        val requestConversationId = memoryConversationId
        val requestMemoryScopeId = memoryScopeId
        val requestHistoryScopeId = conversationHistoryScope
        val targetAssistantLine = history.firstOrNull { it.id == targetMessageId }
        val regenSession = sessions.firstOrNull { it.id == requestConversationId }
        val regenGroupMembers =
            regenSession?.participants
                ?.map { participant ->
                    val card = characterCards.firstOrNull { it.id == participant.id }?.card
                    val userNameForGroup =
                        (
                            settings.getString("memory_user_display_name_$requestHistoryScopeId", null)
                                ?: settings.getString("memory_user_display_name", null)
                        )?.trim()?.takeIf(String::isNotEmpty) ?: "你"
                    val rawBrief =
                        card?.description.orEmpty()
                            .ifBlank { card?.personality.orEmpty() }
                            .trim()
                    val brief =
                        MacroEngine.resolveDeterministic(rawBrief, card?.name ?: participant.name, userNameForGroup)
                            .take(GROUP_MEMBER_BRIEF_CHARS)
                    GroupPromptAssembler.Member(participant.id, participant.name, brief)
                }
                .orEmpty()
        val isRegenGroup = regenSession?.kind == SessionKind.GROUP && regenGroupMembers.isNotEmpty()
        val regenSpeakerId =
            if (isRegenGroup) {
                targetAssistantLine?.speakerId?.takeIf(String::isNotBlank)
                    ?: regenGroupMembers.first().id
            } else {
                selectedCharacterId
            }
        val regenSpeakerName =
            if (isRegenGroup) {
                targetAssistantLine?.speakerName?.takeIf(String::isNotBlank)
                    ?: regenGroupMembers.firstOrNull { it.id == regenSpeakerId }?.name
                    ?: regenGroupMembers.first().name
            } else {
                null
            }
        val requestCharacterId = regenSpeakerId
        val regenCard = characterCards.firstOrNull { it.id == requestCharacterId }?.card
        val requestWorldbookEntries = worldbookSession.entries
        val requestWorldbookState = worldbookSession.activation.activationState.snapshot()
        val requestWorldbookStateKey = worldbookSession.activation.stateKey
        busy = true
        status = "正在准备重新生成…"
        coroutineScope.launch {
            try {
                val configuration =
                    ChatRequestClientCoordinator(
                        memoryCredentialStore = memoryCredentialStore,
                        settings = settings,
                        setStatus = { status = it },
                    ).create(
                        baseUrl = baseUrl,
                        modelId = modelId,
                        apiKey = apiKey,
                        memoryBaseUrl = "",
                        memoryModelId = "",
                        memoryApiKey = "",
                    )
                if (configuration == null) {
                    busy = false
                    status = "重新生成失败：API 配置不完整。"
                    return@launch
                }
                val promptPrep =
                    withContext(Dispatchers.IO) {
                        ChatTurnPromptPreparationCoordinator(
                            settings = settings,
                            diagnosticStore = diagnosticStore,
                            mainHandler = mainHandler,
                            setStatus = { status = it },
                            historyPlanner = historyWindowPlanner,
                            historyWindowCache = historyStore.windowStateCache,
                        ).prepare(
                            historyScopeId = requestConversationId.ifBlank { requestMemoryScopeId },
                            history = plan.prefixHistory,
                            userText = plan.userText,
                            characterCards = characterCards,
                            selectedCharacterId = requestCharacterId,
                            localWorldbookEntries = requestWorldbookEntries,
                            worldbookState = requestWorldbookState,
                            worldbookStateKey = requestWorldbookStateKey,
                            historyIsComplete = true,
                            groupContext =
                                if (isRegenGroup && regenSpeakerName != null) {
                                    GroupChatPromptContext(
                                        members = regenGroupMembers,
                                        speakerName = regenSpeakerName,
                                    )
                                } else {
                                    null
                                },
                            invalidateHistoryWindow = true,
                            persistWorldbookState = false,
                        )
                    }
                val messages = promptPrep.messages
                if (memoryConversationId != requestConversationId || !ownsRequest()) {
                    if (ownsRequest()) {
                        busy = false
                        status = "会话已切换，重新生成已取消。"
                    }
                    return@launch
                }
                lastPromptMessages = messages
                savePromptSnapshot(requestConversationId, messages)
                status = "正在重新生成…"
                val generated = StringBuilder()
                var regenerateFinishReason: ChatFinishReason? = null
                val observer =
                    object : ChatStreamObserver {
                        override fun onDelta(text: String) {
                            generated.append(text)
                        }

                        override fun onFinish(reason: ChatFinishReason) {
                            regenerateFinishReason = reason
                            diagnosticStore.info("chat.stream.finished", "reason=${reason.name}; regenerate=true")
                        }

                        override fun onUsage(usage: ChatTokenUsage) {
                            mainHandler.post {
                                if (!ownsRequest() || memoryConversationId != requestConversationId) return@post
                                val summary = formatUsageSummary(usage)
                                usageSummary = summary
                                saveUsageSummary(requestConversationId, summary)
                            }
                        }

                        override fun onComplete() {
                            mainHandler.post {
                                if (!ownsRequest() || memoryConversationId != requestConversationId) return@post
                                val index = history.indexOfFirst { it.id == targetMessageId }
                                val replacement =
                                    if (index >= 0) {
                                        val line = history[index]
                                        val base = line.variants.ifEmpty { listOf(line.content) }
                                        val variants = MessageVariants.append(base, generated.toString())
                                        if (variants !== base) {
                                            val affectedTurnId = turnIdForMessageIndex(history, index)
                                            history[index] =
                                                line.copy(
                                                    content = variants.last(),
                                                    activeVariant = variants.lastIndex,
                                                    variants = variants,
                                                )
                                            persistHistory()
                                            affectedTurnId?.let { turnId ->
                                                rollbackMemoryForTurns(
                                                    turnIds = setOf(turnId),
                                                    reason = "reply_regenerated",
                                                    targetMemoryScopeId = requestMemoryScopeId,
                                                    targetHistoryScopeId = requestHistoryScopeId,
                                                )
                                            }
                                            diagnosticStore.info(
                                                "chat.regenerate.completed",
                                                "variants=${variants.size}",
                                            )
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                busy = false
                                status =
                                    when {
                                        !replacement -> "生成完成，但目标消息已不存在。"
                                        regenerateFinishReason == ChatFinishReason.LENGTH ->
                                            "已生成新版本，但达到输出上限。"
                                        regenerateFinishReason == ChatFinishReason.EOF ->
                                            "已生成新版本，但响应提前结束。"
                                        else -> "已生成新版本。"
                                    }
                            }
                        }

                        override fun onFailure(failure: ChatStreamFailure) {
                            mainHandler.post {
                                if (!ownsRequest() || memoryConversationId != requestConversationId) return@post
                                busy = false
                                status = "重新生成失败：${failure.safeMessage}"
                            }
                        }
                    }
                val originatingUserLine = plan.prefixHistory.lastOrNull { it.role == "user" }
                val regenAttachments = originatingUserLine?.attachments.orEmpty()
                val regenCaption =
                    if (regenAttachments.isNotEmpty() && isGeneratedMediaPlaceholder(plan.userText)) {
                        null
                    } else {
                        plan.userText.takeIf(String::isNotBlank)
                    }
                ChatMemoryRuntimeCoordinator(
                    context = context,
                    mainHandler = mainHandler,
                    diagnosticStore = diagnosticStore,
                    memoryScopeId = requestMemoryScopeId,
                    memoryConversationId = requestConversationId,
                    indexRebuildCoordinator = memoryOperationsCoordinator.createIndexRebuildCoordinator(),
                    setStatus = { status = it },
                    setMemoryStatusNotice = { memoryStatusNotice = it },
                    onRequestMessages = { finalMessages ->
                        mainHandler.post {
                            if (ownsRequest() && memoryConversationId == requestConversationId) {
                                lastPromptMessages = finalMessages
                                savePromptSnapshot(requestConversationId, finalMessages)
                            }
                        }
                    },
                ).stream(
                    configuration.client,
                    messages,
                    observer,
                    effectiveMaxTokens(),
                    memoryQuery = plan.userText,
                    character = regenCard,
                    worldbookEntries = promptPrep.softGateCandidates,
                    worldbookBudget = promptPrep.remainingWorldbookBudget,
                    worldbookEntriesPreFiltered = true,
                    userDisplayName = promptPrep.userDisplayName,
                    attachments = regenAttachments,
                    attachmentCaption = regenCaption,
                    ingestAttachments = false,
                ).also { call ->
                    activeCall = call
                    if (!ownsRequest()) call.cancel()
                }
            } catch (error: Exception) {
                if (ownsRequest()) {
                    busy = false
                    status = "重新生成准备失败：${error.message ?: error.javaClass.simpleName}"
                }
            }
        }
    }

    val sessionDocumentActions =
        rememberChatSessionDocumentActions(
            context = context,
            coroutineScope = coroutineScope,
            historyStore = historyStore,
            historySaveMutex = historySaveMutex,
            historySaveRevision = historySaveRevision,
            history = history,
            conversationId = memoryConversationId,
            setStatus = { status = it },
            sessionTitle =
                sessions.firstOrNull { it.id == memoryConversationId }?.title
                    ?: "Mistbell Tavern session",
            sessionKind =
                sessions.firstOrNull { it.id == memoryConversationId }?.kind
                    ?: SessionKind.SINGLE,
            sessionParticipants =
                sessions.firstOrNull { it.id == memoryConversationId }?.participants
                    .orEmpty(),
            onImported = { archive ->
                val targetHistoryScope = memoryConversationId
                if (targetHistoryScope.isNotBlank()) {
                    coroutineScope.launch(Dispatchers.IO) {
                        runCatching {
                            MemoryExtractionJobRepository(
                                MemoryExtractionJobStore(context.applicationContext),
                            ).invalidateHistoryScope(targetHistoryScope)
                        }
                    }
                    settings.edit()
                        .remove("memory_extraction_last_success_turn_id_$targetHistoryScope")
                        .apply()
                }
                val metadataUpdated =
                    sessionStore.updateImportedMetadata(
                        id = memoryConversationId,
                        title = archive.title,
                        kind = archive.kind,
                        participants = archive.participants,
                    )
                if (!metadataUpdated) {
                    status = "会话已导入，但列表标题/类型未能同步，请重新打开应用检查。"
                }
                val preview =
                    history.lastOrNull { it.content.isNotBlank() }
                        ?.content
                        ?.trim()
                        ?.replace('\n', ' ')
                        ?.take(80)
                        .orEmpty()
                if (memoryConversationId.isNotBlank()) {
                    if (sessionStore.touch(memoryConversationId, preview, history.size)) {
                        sessions = sessionStore.list()
                    }
                }
            },
        )

    val historyLoadCoordinator =
        remember(historyStore, diagnosticStore) {
            ChatHistoryLoadCoordinator(historyStore, diagnosticStore)
        }

    ChatHistoryLoadLifecycle(
        context = context,
        historyStore = historyStore,
        historyLoadCoordinator = historyLoadCoordinator,
        diagnosticStore = diagnosticStore,
        history = history,
        setHistoryReady = {
            historyReady = it
            loadedHistoryScope = conversationHistoryScope.takeIf { _ -> it }
        },
        setHistoryLoadFailed = { historyLoadFailed = it },
        setStatus = { status = it },
    )

    LaunchedEffect(historyReady, loadedHistoryScope) {
        val scopeId = loadedHistoryScope
        if (!historyReady || scopeId.isNullOrBlank() || history.isEmpty()) return@LaunchedEffect
        val mapped = withContext(Dispatchers.IO) { attachmentIndexStore.loadForConversation(scopeId) }
        if (mapped.isEmpty()) return@LaunchedEffect
        for (i in history.indices) {
            val line = history[i]
            val attached = mapped[line.id]
            if (!attached.isNullOrEmpty() && line.attachments != attached) {
                history[i] = line.copy(attachments = attached)
            }
        }
    }

    LaunchedEffect(
        historyReady,
        historyLoadFailed,
        selectedCharacterId,
        memoryConversationId,
        characterCards,
        activeSession?.kind,
        showSessionList,
    ) {
        val readyForOpening = historyReady && !historyLoadFailed && history.isEmpty()
        if (!readyForOpening || showSessionList) return@LaunchedEffect
        val session = sessions.firstOrNull { it.id == memoryConversationId }
        if (session != null && session.kind != SessionKind.SINGLE) return@LaunchedEffect
        val card =
            characterCards.firstOrNull { it.id == selectedCharacterId }?.card
                ?: return@LaunchedEffect
        val userName =
            (
                settings.getString("memory_user_display_name_$conversationHistoryScope", null)
                    ?: settings.getString("memory_user_display_name", null)
            )?.trim()?.takeIf(String::isNotEmpty) ?: "你"
        val primary = MacroEngine.resolve(card.firstMessage.trim(), card.name, userName)
        if (primary.isEmpty()) return@LaunchedEffect
        val alternates =
            card.alternateGreetings
                .map { greeting -> MacroEngine.resolve(greeting.trim(), card.name, userName) }
                .filter(String::isNotEmpty)
        val variants =
            (listOf(primary) + alternates)
                .distinct()
                .take(PersistedChatMessage.MAX_VARIANTS)
        val greetingVariants = variants.takeIf { it.size > 1 }.orEmpty()
        history.add(
            ChatLine(
                id = UUID.randomUUID().toString(),
                role = "assistant",
                content = primary,
                createdAtEpochMillis = System.currentTimeMillis(),
                deliveryState = PersistedChatMessage.DeliveryState.COMPLETE,
                speakerId = selectedCharacterId.takeIf(String::isNotBlank),
                speakerName = card.name,
                variants = greetingVariants,
                activeVariant = 0,
            ),
        )
        persistHistory()
        diagnosticStore.info(
            "chat.greeting.inserted",
            "chars=${primary.length}; variants=${variants.size}",
        )
    }

    LaunchedEffect(memoryConversationId) {
        if (isRecordingVoice) {
            voiceRecorder.cancel()
            isRecordingVoice = false
        }
        WavVoiceNotePlayer.stop()
        lastPromptMessages = loadPromptSnapshot(memoryConversationId)
        usageSummary = settings.getString("chat_usage_$memoryConversationId", null)
            ?: "Token 用量：本轮尚无服务端 usage 数据"
    }

    // Do not compose interactive memory/chat surfaces before migration and queue rebinding.
    // Loading the repository itself may materialize empty projections and block a later copy.
    if (!memoryScopeReady) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(if (memoryScopeFailed) "记忆迁移未完成，原始数据已保留。请重试后再继续。" else "正在准备角色共享记忆…")
            if (memoryScopeFailed) {
                Button(onClick = { memoryScopeRetry++ }) { Text("重试") }
            }
            Button(onClick = onBack) { Text("返回") }
        }
        return
    }

    if (showCreateSession) {
        CreateSessionDialog(
            characters = characterCards,
            worldbooks = worldbookLibrary.map { it.id to it.name },
            initialRoleId = selectedCharacterId,
            onDismiss = { showCreateSession = false },
            onConfirm = { roleId, worldbookId ->
                val created =
                    runCatching {
                        sessionStore.create(
                            roleId = roleId.ifBlank { activeMemoryRoleId },
                            title = "新对话",
                            worldbookId = worldbookId,
                        )
                    }.getOrNull()
                if (created != null) {
                    selectedCharacterId = roleId.ifBlank { activeMemoryRoleId }
                    ChatCharacterSelectionCoordinator(settings).select(selectedCharacterId)
                    sessionStore.setRoleId(created.id, selectedCharacterId)
                    memoryConversationId = created.id
                    settings.edit().putString("memory_extraction_conversation_id", created.id).apply()
                    sessions = sessionStore.list()
                    lastPromptMessages = emptyList()
                    lastGroupSpeakerId = null
                    chatViewModel.clearDraft()
                    usageSummary = "Token 用量：本轮尚无服务端 usage 数据"
                    diagnosticStore.info("chat.session.created", "sessions=${sessions.size}")
                }
                showCreateSession = false
                showSessionList = false
            },
        )
    }

    if (showSessionList) {
        SessionListScreen(
            sessions = sessions,
            selectedSessionId = memoryConversationId,
            onSessionClick = { id ->
                if (busy) {
                    status = "生成中，请先停止再切换会话。"
                    return@SessionListScreen
                }
                sessions.firstOrNull { it.id == id }?.roleId
                    ?.takeIf(String::isNotBlank)
                    ?.let { roleId ->
                        selectedCharacterId = roleId
                        ChatCharacterSelectionCoordinator(settings).select(roleId)
                    }
                memoryConversationId = id
                settings.edit().putString("memory_extraction_conversation_id", id).apply()
                lastGroupSpeakerId = null
                chatViewModel.clearDraft()
                lastPromptMessages = loadPromptSnapshot(id)
                usageSummary = settings.getString("chat_usage_$id", null)
                    ?: "Token 用量：本轮尚无服务端 usage 数据"
                diagnosticStore.info("chat.session.switched", "reason=click")
                showSessionList = false
            },
            onCreateSession = { showCreateSession = true },
            onRenameSession = { id, title ->
                if (sessionStore.rename(id, title)) {
                    sessions = sessionStore.list()
                    diagnosticStore.info("chat.session.renamed", "titleChars=${title.length}")
                }
            },
            onDeleteSession = { id ->
                val deletedSession = sessions.firstOrNull { it.id == id }
                val deletedSessionKind = deletedSession?.kind
                val deletedRoleId = deletedSession?.roleId?.takeIf(String::isNotBlank) ?: activeMemoryRoleId
                historyDeletionGuard.begin(id)
                coroutineScope.launch {
                    try {
                        val isCurrent = id == conversationHistoryScope
                        if (isCurrent) historySaveRevision.incrementAndGet()
                        val historyDeleted =
                            runCatching {
                                if (isCurrent) {
                                    historySaveMutex.withLock {
                                        withContext(Dispatchers.IO) { historyStore.deleteAll() }
                                    }
                                } else {
                                    val legacy =
                                        ChatHistoryStore(
                                            context.applicationContext,
                                            MemoryScopeFileNames.forScope(ChatHistoryStore.DEFAULT_FILE_NAME, id),
                                        )
                                    SqliteChatHistoryRepository(context.applicationContext, id, legacy)
                                        .use { repository -> repository.deleteAll() }
                                }
                            }.onFailure { error ->
                                diagnosticStore.warn(
                                    "chat.session.history_delete_failed",
                                    error::class.java.simpleName,
                                )
                            }.isSuccess
                        if (!historyDeleted) {
                            status = "删除会话失败：聊天记录未能清除，请重试。"
                            return@launch
                        }
                        if (isCurrent && memoryConversationId == id) history.clear()
                        val activePendingFiles =
                            if (isCurrent) {
                                emptySet()
                            } else {
                                pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                            }
                        val abandonedPendingFiles =
                            if (isCurrent) {
                                pendingAttachmentsRef.getAndSet(emptyList()).map(ChatMediaAttachment::fileName).also {
                                    pendingAttachments = emptyList()
                                }
                            } else {
                                emptyList()
                            }
                        if (deletedSessionKind == SessionKind.GROUP) {
                            val scopesToDelete =
                                listOf(
                                    MemoryScopeId.forGroupConversation(id),
                                    MemoryScopeId.forRoleAndConversation(deletedRoleId, id),
                                ).distinct()
                            scopesToDelete.forEach { ChatMultimodalMemoryCoordinator.invalidateAndDrainScope(it) }
                            val memoryFiles =
                                listOf(
                                    AtomicMemoryTextStore.DEFAULT_FILE_NAME,
                                    AtomicTemporalFactStore.DEFAULT_FILE_NAME,
                                    AtomicVectorSnapshotStore.DEFAULT_FILE_NAME,
                                    AtomicMemoryOverrideStore.DEFAULT_FILE_NAME,
                                )
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    MemoryExtractionJobRepository(
                                        MemoryExtractionJobStore(context.applicationContext),
                                    ).invalidateHistoryScope(id)
                                }
                                scopesToDelete.forEach { scopeId ->
                                    memoryFiles.forEach { defaultName ->
                                        val scoped = MemoryScopeFileNames.forScope(defaultName, scopeId)
                                        val baseFile = File(context.filesDir, scoped)
                                        MemoryScopeStorageLock.withLock(baseFile) {
                                            if (defaultName == AtomicVectorSnapshotStore.DEFAULT_FILE_NAME) {
                                                AtomicVectorSnapshotStore(context.applicationContext, scoped).delete()
                                                VectorSnapshotCache.invalidate(baseFile)
                                                VectorSnapshotMemoryCache.invalidate(baseFile)
                                                File(context.filesDir, "$scoped.delta").delete()
                                            } else {
                                                baseFile.delete()
                                                File(context.filesDir, "$scoped.bak").delete()
                                                if (defaultName == AtomicMemoryTextStore.DEFAULT_FILE_NAME) {
                                                    MemoryTextMemoryCache.invalidate(baseFile)
                                                }
                                            }
                                        }
                                    }
                                    MemoryExtractionQueueWorker.clearVectorIndexDirty(context.applicationContext, scopeId)
                                }
                            }
                        } else {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    MemoryExtractionJobRepository(
                                        MemoryExtractionJobStore(context.applicationContext),
                                    ).invalidateHistoryScope(id)
                                }
                            }
                        }
                        ChatMultimodalMemoryCoordinator.withMediaIndexIo {
                            val removedFiles =
                                attachmentIndexStore.loadForConversation(id).values.flatten().map(ChatMediaAttachment::fileName)
                            attachmentIndexStore.deleteConversation(id)
                            cleanupOrphanedChatMediaFiles(
                                chatMediaStore,
                                attachmentIndexStore,
                                removedFiles + abandonedPendingFiles,
                                activePendingFiles,
                            )
                        }
                        sessionStore.delete(id)
                        settings.edit()
                            .remove("chat_last_prompt_$id")
                            .remove("chat_usage_$id")
                            .remove("memory_extraction_last_success_turn_id_$id")
                            .remove("worldbook_activation_state_${deletedRoleId}_$id")
                            .remove("worldbook_activation_state_$id")
                            .apply()
                        sessions = sessionStore.list()
                        diagnosticStore.info("chat.session.deleted", "remaining=${sessions.size}")
                        if (id == memoryConversationId) {
                            val next =
                                sessions.firstOrNull()
                                    ?: runCatching { sessionStore.create(activeMemoryRoleId, "新对话") }
                                        .getOrNull()
                                        ?.also {
                                            sessions = sessionStore.list()
                                        }
                            if (next != null) {
                                next.roleId.takeIf(String::isNotBlank)?.let { nextRole ->
                                    selectedCharacterId = nextRole
                                    ChatCharacterSelectionCoordinator(settings).select(nextRole)
                                }
                                memoryConversationId = next.id
                                settings.edit().putString("memory_extraction_conversation_id", next.id).apply()
                                diagnosticStore.info("chat.session.switched", "reason=delete_fallback")
                            }
                        }
                    } finally {
                        historyDeletionGuard.end(id)
                    }
                }
            },
            onTogglePin = { id, pinned ->
                if (sessionStore.setPinned(id, pinned)) {
                    sessions = sessionStore.list()
                    diagnosticStore.info("chat.session.pinned", "pinned=$pinned")
                }
            },
            characters =
                characterCards.map { card ->
                    GroupCandidate(card.id, card.card.name, card.card.avatarFileName)
                },
            onCreateGroup = { ids ->
                val participants =
                    ids.mapNotNull { id ->
                        characterCards.firstOrNull { it.id == id }?.let { card ->
                            SessionParticipant(card.id, card.card.name)
                        }
                    }
                if (participants.size >= 2) {
                    val created =
                        runCatching {
                            sessionStore.create(
                                roleId = activeMemoryRoleId,
                                title = "群聊",
                                kind = SessionKind.GROUP,
                                participants = participants,
                            )
                        }.getOrNull()
                    if (created != null) {
                        memoryConversationId = created.id
                        settings.edit().putString("memory_extraction_conversation_id", created.id).apply()
                        sessions = sessionStore.list()
                        diagnosticStore.info(
                            "chat.session.created",
                            "kind=group; participants=${participants.size}",
                        )
                    }
                }
                showSessionList = false
            },
            onImportEraGame = onImportEraGame,
            onOpenEraGame = onOpenEraGame,
        )
        return
    }

    LaunchedEffect(showSessionSettings, memoryScopeId) {
        if (showSessionSettings) {
            memorySummary =
                withContext(Dispatchers.IO) {
                    when (val loaded = sessionMemoryRepository.load(memoryScopeId)) {
                        SessionMemoryLoadResult.Missing -> "暂无已保存记忆"
                        is SessionMemoryLoadResult.Unavailable -> "记忆暂时无法读取"
                        is SessionMemoryLoadResult.Loaded -> {
                            val current = loaded.entries.count { it.isCurrent }
                            "有效 $current 条 · 历史 ${loaded.entries.size - current} 条"
                        }
                    }
                }
        }
    }

    if (showMemoryScreen) {
        BackHandler { showMemoryScreen = false }
        SessionMemoryScreen(
            scopeTitle =
                if (isGroupMemoryScope) {
                    "当前群聊 · 独立记忆（作用域 ${memoryScopeId.take(8)}）"
                } else {
                    "当前角色 · 跨会话共享（作用域 ${memoryScopeId.take(8)}）"
                },
            state = memoryScreenState,
            status = memoryStatus,
            consolidating = consolidatingMemory,
            actions =
                SessionMemoryActions(
                    onBack = { showMemoryScreen = false },
                    onReload = { refreshSessionMemory() },
                    onSave = { factId, revision, subject, predicate, value ->
                        coroutineScope.launch {
                            val result =
                                withContext(Dispatchers.IO) {
                                    sessionMemoryRepository.saveEdit(
                                        memoryScopeId,
                                        factId,
                                        revision,
                                        MemoryEditDraft(subject, predicate, value),
                                    )
                                }
                            if (result is SessionMemorySaveResult.Saved) {
                                MemoryExtractionQueueWorker.markVectorIndexDirty(
                                    context.applicationContext,
                                    memoryScopeId,
                                )
                            }
                            refreshSessionMemory(
                                when (result) {
                                    is SessionMemorySaveResult.Saved ->
                                        result.projectionWarning ?: "已保存；索引刷新后检索会使用新内容。"
                                    is SessionMemorySaveResult.Conflict ->
                                        "这条记忆已被其他修改更新，已刷新为最新版本，请重新编辑。"
                                    is SessionMemorySaveResult.Invalid -> result.safeReason
                                    SessionMemorySaveResult.NotFound -> "这条记忆已不存在，已刷新。"
                                    is SessionMemorySaveResult.Failed -> "保存失败：${result.safeReason}"
                                },
                            )
                        }
                    },
                    onRevert = { factId, revision ->
                        coroutineScope.launch {
                            val result =
                                withContext(Dispatchers.IO) {
                                    sessionMemoryRepository.revert(memoryScopeId, factId, revision)
                                }
                            if (result is SessionMemorySaveResult.Saved) {
                                MemoryExtractionQueueWorker.markVectorIndexDirty(
                                    context.applicationContext,
                                    memoryScopeId,
                                )
                            }
                            refreshSessionMemory(
                                when (result) {
                                    is SessionMemorySaveResult.Saved -> result.projectionWarning ?: "已恢复自动抽取版本。"
                                    is SessionMemorySaveResult.Conflict -> "这条记忆已被其他修改更新，已刷新，请重试。"
                                    is SessionMemorySaveResult.Invalid -> result.safeReason
                                    SessionMemorySaveResult.NotFound -> "这条记忆已不存在，已刷新。"
                                    is SessionMemorySaveResult.Failed -> "恢复失败：${result.safeReason}"
                                },
                            )
                        }
                    },
                    onDelete = { factId ->
                        coroutineScope.launch {
                            val result =
                                withContext(Dispatchers.IO) {
                                    sessionMemoryRepository.deleteFact(memoryScopeId, factId)
                                }
                            if (result is SessionMemoryDeleteResult.Deleted) {
                                MemoryExtractionQueueWorker.markVectorIndexDirty(
                                    context.applicationContext,
                                    memoryScopeId,
                                )
                            }
                            refreshSessionMemory(
                                when (result) {
                                    is SessionMemoryDeleteResult.Deleted ->
                                        result.projectionWarning ?: "已遗忘该条记忆；不会再注入提示词。"
                                    SessionMemoryDeleteResult.NotFound -> "这条记忆已不存在，已刷新。"
                                    is SessionMemoryDeleteResult.Failed -> "遗忘失败：${result.safeReason}"
                                },
                            )
                        }
                    },
                    onConsolidate = {
                        if (consolidatingMemory) return@SessionMemoryActions
                        consolidatingMemory = true
                        coroutineScope.launch {
                            val notice =
                                try {
                                    val summary =
                                        withContext(Dispatchers.IO) {
                                            val appCtx = context.applicationContext
                                            val memBaseUrl =
                                                settings.getString(
                                                    "memory_api_base_url",
                                                    MemoryExtractionQueueWorker.DEFAULT_MEMORY_API_BASE_URL,
                                                )?.trim().orEmpty()
                                            val memModel = settings.getString("memory_model_id", null)?.trim().orEmpty()
                                            val memHandle =
                                                settings.getString("memory_api_credential_handle", null)
                                                    ?.trim()
                                                    ?.takeIf { it.isNotEmpty() && memoryCredentialStore.contains(it) }
                                            val canUseLlm =
                                                memModel.isNotEmpty() &&
                                                    EndpointPolicy.validateBaseUrl(memBaseUrl).isAllowed &&
                                                    (memHandle != null || EndpointPolicy.isLoopbackHttp(memBaseUrl))
                                            val llmClient =
                                                if (canUseLlm) {
                                                    val profile =
                                                        ProviderProfile(
                                                            id = "memory-consolidation",
                                                            kind = ProviderKind.MEMORY_EXTRACTION,
                                                            baseUrl = memBaseUrl,
                                                            modelId = memModel,
                                                            credentialHandle = memHandle,
                                                        )
                                                    MemoryConsolidationClient(
                                                        providers =
                                                            ProviderProfileSet(
                                                                profiles = listOf(profile),
                                                                selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to profile.id),
                                                            ),
                                                        credentials = MemoryCredentialResolver(memoryCredentialStore::resolve),
                                                        onDiagnostic = { ev, detail -> diagnosticStore.info(ev, detail) },
                                                    )
                                                } else {
                                                    null
                                                }
                                            val coordinator =
                                                MemoryConsolidationCoordinator(
                                                    factStore =
                                                        AtomicTemporalFactStore(
                                                            appCtx,
                                                            MemoryScopeFileNames.forScope(
                                                                AtomicTemporalFactStore.DEFAULT_FILE_NAME,
                                                                memoryScopeId,
                                                            ),
                                                        ),
                                                    memoryTextStore =
                                                        AtomicMemoryTextStore(
                                                            appCtx,
                                                            MemoryScopeFileNames.forScope(
                                                                AtomicMemoryTextStore.DEFAULT_FILE_NAME,
                                                                memoryScopeId,
                                                            ),
                                                        ),
                                                    overrideStore =
                                                        AtomicMemoryOverrideStore(
                                                            appCtx,
                                                            MemoryScopeFileNames.forScope(
                                                                AtomicMemoryOverrideStore.DEFAULT_FILE_NAME,
                                                                memoryScopeId,
                                                            ),
                                                        ),
                                                    consolidationClient = llmClient,
                                                    clusteringEmbedder = MemoryConsolidationCoordinator.processClusteringEmbedder(),
                                                    onTextsMutated = { scope ->
                                                        MemoryExtractionQueueWorker.markVectorIndexDirty(appCtx, scope)
                                                    },
                                                )
                                            coordinator.consolidateScope(memoryScopeId)
                                        }
                                    buildString {
                                        append("整理完成：本地去重 ${summary.localRetracted} 条")
                                        if (summary.llmRetracted > 0 || summary.llmMergedCreated > 0) {
                                            append("，深度合并 ${summary.llmRetracted} -> ${summary.llmMergedCreated} 条")
                                        }
                                        if (summary.remainingFragmentedGroups > 0) {
                                            append("，剩余 ${summary.remainingFragmentedGroups} 组可继续整理")
                                        }
                                        if (summary.warnings.isNotEmpty()) {
                                            append("（${summary.warnings.first()}）")
                                        }
                                    }
                                } catch (error: Exception) {
                                    "记忆整理未完成：${error::class.java.simpleName}"
                                } finally {
                                    consolidatingMemory = false
                                }
                            refreshSessionMemory(notice)
                        }
                    },
                    onRetryFailed = {
                        coroutineScope.launch {
                            val retried =
                                withContext(Dispatchers.IO) {
                                    val memBaseUrl =
                                        settings.getString(
                                            "memory_api_base_url",
                                            MemoryExtractionQueueWorker.DEFAULT_MEMORY_API_BASE_URL,
                                        )?.trim().orEmpty()
                                    val handle =
                                        settings.getString("memory_api_credential_handle", null)
                                            ?.takeIf { it.isNotBlank() && memoryCredentialStore.contains(it) }
                                    val localLoopback = EndpointPolicy.isLoopbackHttp(memBaseUrl)
                                    if (handle == null && !localLoopback) {
                                        null
                                    } else {
                                        MemoryExtractionJobRepository(
                                            MemoryExtractionJobStore(context.applicationContext),
                                        ).retryPermanentFailures(memoryScopeId, System.currentTimeMillis(), handle)
                                    }
                                }
                            if (retried == null) {
                                refreshSessionMemory("请先在记忆 API 设置中保存有效的 API Key，再重试失败任务。")
                                return@launch
                            }
                            if (retried > 0) {
                                MemoryExtractionQueueWorker.enqueue(context.applicationContext)
                                refreshSessionMemory("已重新排队 $retried 条失败任务；后台会重试。")
                            } else {
                                refreshSessionMemory("当前没有可重试的失败任务。")
                            }
                        }
                    },
                ),
        )
        return
    }

    if (showSessionSettings) {
        ChatSessionSettingsSheet(
            characters = characterCards,
            selectedCharacterId = selectedCharacterId,
            messageCount = history.size,
            memorySummary = memorySummary,
            conversationId = memoryConversationId,
            onOpenMemory = {
                showSessionSettings = false
                memoryScreenState = SessionMemoryUiState.Loading
                showMemoryScreen = true
                refreshSessionMemory()
            },
            worldbooks = worldbookLibrary.map { book -> book.id to book.name },
            selectedWorldbookId = sessionWorldbookId,
            onSelectWorldbook = { worldbookId ->
                if (memoryConversationId.isNotBlank()) {
                    if (sessionStore.setWorldbookId(memoryConversationId, worldbookId)) {
                        sessions = sessionStore.list()
                        clearPromptSnapshot()
                        status = "本会话世界书已更新。"
                    } else {
                        status = "世界书切换失败，请重试。"
                    }
                }
                showSessionSettings = false
            },
            onSelectCharacter = { characterId ->
                selectedCharacterId = characterId
                ChatCharacterSelectionCoordinator(settings).select(characterId)
                if (memoryConversationId.isNotBlank()) {
                    sessionStore.setRoleId(memoryConversationId, characterId)
                    sessions = sessionStore.list()
                }
                clearPromptSnapshot()
                showSessionSettings = false
            },
            onClearSession = {
                val clearedAttachments = history.flatMap { it.attachments }
                val removedFiles = clearedAttachments.map(ChatMediaAttachment::fileName)
                val targetScopeId = memoryScopeId
                val targetHistoryScope = conversationHistoryScope
                history.clear()
                worldbookSession.activation.activationState.reset()
                settings.edit()
                    .remove(worldbookSession.activation.stateKey)
                    .remove("memory_extraction_last_success_turn_id_$targetHistoryScope")
                    .apply()
                coroutineScope.launch(Dispatchers.IO) {
                    runCatching {
                        MemoryExtractionJobRepository(
                            MemoryExtractionJobStore(context.applicationContext),
                        ).invalidateHistoryScope(targetHistoryScope)
                    }
                }
                val stillPending = pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                ChatMultimodalMemoryCoordinator.launchSerializedForScope(targetScopeId) {
                    ChatMultimodalMemoryCoordinator.withMediaIndexIo {
                        attachmentIndexStore.deleteConversation(targetHistoryScope)
                        cleanupOrphanedChatMediaFiles(chatMediaStore, attachmentIndexStore, removedFiles, stillPending)
                    }
                }
                persistHistory()
                showSessionSettings = false
            },
            onImportSession = {
                showSessionSettings = false
                sessionDocumentActions.onImportSession()
            },
            onExportJson = {
                showSessionSettings = false
                sessionDocumentActions.onExportJson()
            },
            onExportJsonl = {
                showSessionSettings = false
                sessionDocumentActions.onExportJsonl()
            },
            onOpenCompanionConfig = {
                showSessionSettings = false
                onOpenCompanionConfig()
            },
            onDismiss = { showSessionSettings = false },
        )
    }

    if (showPromptPreview) {
        PromptPreviewSheet(
            messages = lastPromptMessages,
            usageSummary = usageSummary,
            onDismiss = { showPromptPreview = false },
        )
    }

    messageActionTarget?.let { target ->
        ChatMessageActionSheet(
            target = target,
            onCopy = {
                messageActionTarget = null
                clipboard.setText(AnnotatedString(target.content))
            },
            onEdit = {
                messageActionTarget = null
                messageEditTarget = target
            },
            onRegenerate = {
                messageActionTarget = null
                regenerateReply(target.messageId)
            },
            onDelete = {
                messageActionTarget = null
                if (!busy) {
                    val deleteIndex = history.indexOfFirst { line -> line.id == target.messageId }
                    val affectedTurnId =
                        if (deleteIndex >= 0) turnIdForMessageIndex(history, deleteIndex) else null
                    val deletedLine = history.getOrNull(deleteIndex)
                    val deletedAttachments = deletedLine?.attachments.orEmpty()
                    history.removeAll { line -> line.id == target.messageId }
                    if (deletedAttachments.isNotEmpty()) {
                        val stillPending = pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                        val targetScopeId = memoryScopeId
                        val targetHistoryScope = conversationHistoryScope
                        val textStore =
                            AtomicMemoryTextStore(
                                context.applicationContext,
                                MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, targetScopeId),
                            )
                        val vectorFile =
                            File(
                                context.applicationContext.filesDir,
                                MemoryScopeFileNames.forScope(AtomicVectorSnapshotStore.DEFAULT_FILE_NAME, targetScopeId),
                            )
                        ChatMultimodalMemoryCoordinator.markRevokedAttachments(targetScopeId, deletedAttachments)
                        ChatMultimodalMemoryCoordinator.launchSerializedForScope(targetScopeId) {
                            ChatMultimodalMemoryCoordinator.withMediaIndexIo {
                                attachmentIndexStore.removeMessageAttachments(targetHistoryScope, target.messageId)
                                cleanupOrphanedChatMediaFiles(
                                    chatMediaStore,
                                    attachmentIndexStore,
                                    deletedAttachments.map(ChatMediaAttachment::fileName),
                                    stillPending,
                                )
                            }
                            ChatMultimodalMemoryCoordinator.removeMediaMemories(
                                memoryTextStore = textStore,
                                attachments = deletedAttachments,
                                vectorFile = vectorFile,
                            )
                        }
                    }
                    persistHistory()
                    affectedTurnId?.let { rollbackMemoryForTurns(setOf(it), reason = "message_deleted") }
                }
                diagnosticStore.info("chat.message.deleted", "role=${if (target.isUser) "user" else "assistant"}")
            },
            onDismiss = { messageActionTarget = null },
        )
    }

    messageEditTarget?.let { target ->
        val editIndex = history.indexOfFirst { line -> line.id == target.messageId }
        val nextAssistant =
            if (target.isUser && editIndex >= 0) {
                history.getOrNull(editIndex + 1)?.takeIf { it.role == "assistant" }
            } else {
                null
            }
        ChatMessageEditDialog(
            initial = target.content,
            onDismiss = { messageEditTarget = null },
            onConfirm = { updated ->
                messageEditTarget = null
                val index = history.indexOfFirst { line -> line.id == target.messageId }
                if (!busy && index >= 0 && updated.isNotBlank()) {
                    val changed = updated != history[index].activeContent
                    val affectedTurnId = turnIdForMessageIndex(history, index)
                    history[index] = history[index].withEditedContent(updated)
                    persistHistory()
                    if (changed && affectedTurnId != null) {
                        rollbackMemoryForTurns(setOf(affectedTurnId), reason = "message_edited")
                    }
                    diagnosticStore.info("chat.message.edited", "role=${if (target.isUser) "user" else "assistant"}")
                }
            },
            onConfirmAndRegenerate =
                nextAssistant?.let { assistant ->
                    { updated: String ->
                        messageEditTarget = null
                        val index = history.indexOfFirst { line -> line.id == target.messageId }
                        if (!busy && index >= 0 && updated.isNotBlank()) {
                            val affectedTurnId = turnIdForMessageIndex(history, index)
                            history[index] = history[index].withEditedContent(updated)
                            persistHistory()
                            affectedTurnId?.let {
                                rollbackMemoryForTurns(setOf(it), reason = "message_edited_regenerate")
                            }
                            diagnosticStore.info("chat.message.edited", "role=user")
                            regenerateReply(assistant.id)
                        }
                    }
                },
        )
    }

    if (showCharacterPicker) {
        CharacterPickerSheet(
            characters = characterCards,
            selectedCharacterId = selectedCharacterId,
            onSelect = { characterId ->
                selectedCharacterId = characterId
                ChatCharacterSelectionCoordinator(settings).select(characterId)
                if (memoryConversationId.isNotBlank() && sessionStore.setRoleId(memoryConversationId, characterId)) {
                    sessions = sessionStore.list()
                }
                clearPromptSnapshot()
                showCharacterPicker = false
            },
            onDismiss = { showCharacterPicker = false },
        )
    }

    BackHandler(enabled = !showSessionList) {
        when {
            busy -> status = "生成中，请先停止再切换会话。"
            drawerExpanded && hasStagePortrait -> drawerExpanded = false
            else -> showSessionList = true
        }
    }

    ChatDrawerLayout(
        portraitState = portraitStageState,
        drawerExpanded = drawerExpanded,
        onDrawerExpandedChange = { drawerExpanded = it },
        onBackToSessions = {
            if (busy) {
                status = "生成中，请先停止再切换会话。"
            } else {
                showSessionList = true
            }
        },
        characterCard = selectedCharacter?.card,
        recentDialogueSnippet = recentDialogueSnippet,
    ) {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                ChatTopBar(
                    characterName =
                        if (isGroupMemoryScope) {
                            activeSession?.title?.ifBlank { "群聊" } ?: "群聊"
                        } else {
                            selectedCharacter?.card?.name ?: "聊天"
                        },
                    avatarFileName = if (isGroupMemoryScope) null else selectedCharacter?.card?.avatarFileName,
                    showPrompt = lastPromptMessages.isNotEmpty(),
                    subtitle =
                        when {
                            isGroupMemoryScope -> "群聊 · ${activeSession?.participants?.size ?: 0} 位角色"
                            hasStagePortrait -> "右划或点右侧按钮赏立绘"
                            else -> "点击头像返回会话列表"
                        },
                    onCollapseDrawer = { drawerExpanded = false },
                    onOpenSessions = {
                        if (busy) {
                            status = "生成中，请先停止再切换会话。"
                        } else {
                            showSessionList = true
                        }
                    },
                    onOpenCharacterPicker = {
                        if (busy) {
                            status = "生成中，请先停止再操作。"
                        } else {
                            showCharacterPicker = true
                        }
                    },
                    onOpenPrompt = { showPromptPreview = true },
                    onOpenSettings = {
                        if (busy) {
                            status = "生成中，请先停止再操作。"
                        } else {
                            showSessionSettings = true
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chatConversationPane(
                    pane =
                        ConversationPaneState(
                            conversationId = conversationHistoryScope,
                            historyReady =
                                historyReady && !historyLoadFailed &&
                                    loadedHistoryScope == conversationHistoryScope,
                            history = history,
                            busy = busy,
                        ),
                    assistantAvatarFileName = selectedCharacter?.card?.avatarFileName,
                    onSelectVariant = { messageId, requested ->
                        val index = history.indexOfFirst { it.id == messageId }
                        if (index >= 0) {
                            val line = history[index]
                            val target = MessageVariants.select(line.variants, requested)
                            val variantChanged = target != line.activeVariant
                            val affectedTurnId =
                                if (variantChanged) turnIdForMessageIndex(history, index) else null
                            history[index] =
                                line.copy(
                                    content = line.variants.getOrElse(target) { line.content },
                                    activeVariant = target,
                                )
                            persistHistory()
                            affectedTurnId?.let { rollbackMemoryForTurns(setOf(it), reason = "variant_swiped") }
                            diagnosticStore.info("chat.swipe.selected", "variants=${line.variants.size}")
                        }
                    },
                    onMessageLongPress = { line ->
                        if (!busy) {
                            messageActionTarget =
                                ChatMessageActionTarget(
                                    messageId = line.id,
                                    isUser = line.role == "user",
                                    content = line.activeContent,
                                )
                        }
                    },
                )
                val showStatusBanner =
                    status.isNotBlank() &&
                        status != DEFAULT_CHAT_HINT &&
                        (
                            busy ||
                                status.contains("失败") ||
                                status.contains("停止") ||
                                status.contains("请先") ||
                                status.contains("取消") ||
                                status.contains("超时") ||
                                status.contains("上限")
                        )
                if (showStatusBanner) {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.labelSmall,
                        color =
                            if (status.contains("失败") || status.contains("超时") || status.contains("请先")) {
                                TavernPalette.Danger
                            } else {
                                TavernPalette.TextSecondary
                            },
                        maxLines = 2,
                        modifier =
                            Modifier
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .clip(TavernShape.CardSmall)
                                .background(TavernPalette.Glass)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
                Box(modifier = Modifier.fillMaxWidth()) {
                    ChatMessageComposerInput(
                        draft = chatUiState.draft,
                        enabled = !busy && !historyLoadFailed && !isStoppingVoice,
                        onDraftChange = chatViewModel::updateDraft,
                        pendingAttachments = pendingAttachments,
                        isRecordingVoice = isRecordingVoice,
                        onPickImage = {
                            imagePickTargetConversationId = memoryConversationId
                            chatImagePickerLauncher.launch(arrayOf("image/*"))
                        },
                        onToggleVoiceRecord = {
                            if (isStoppingVoice) return@ChatMessageComposerInput
                            if (isRecordingVoice) {
                                val targetConversationId = memoryConversationId
                                isRecordingVoice = false
                                isStoppingVoice = true
                                coroutineScope.launch {
                                    try {
                                        val wav =
                                            when (
                                                val outcome =
                                                    withContext(Dispatchers.IO) { voiceRecorder.stopAndEncodeOutcome() }
                                            ) {
                                                WavVoiceNoteRecorder.VoiceStopOutcome.AlreadyStopped -> return@launch
                                                WavVoiceNoteRecorder.VoiceStopOutcome.Empty -> {
                                                    status = voiceRecorder.lastErrorOrNull() ?: "录音未采集到有效音频。"
                                                    return@launch
                                                }
                                                is WavVoiceNoteRecorder.VoiceStopOutcome.Encoded -> outcome.wavBytes
                                            }
                                        runCatching { withContext(Dispatchers.IO) { chatMediaStore.saveAudioWav(wav) } }
                                            .onSuccess { saved ->
                                                if (memoryConversationId == targetConversationId &&
                                                    pendingAttachments.size <
                                                    ChatMediaAttachmentIndexStore.MAX_ATTACHMENTS_PER_MESSAGE
                                                ) {
                                                    updatePendingAttachments(pendingAttachments + saved)
                                                } else {
                                                    val stillPending =
                                                        pendingAttachmentsRef.get().mapTo(HashSet()) { it.fileName }
                                                    ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                                                        cleanupOrphanedChatMediaFiles(
                                                            chatMediaStore,
                                                            attachmentIndexStore,
                                                            listOf(saved.fileName),
                                                            stillPending,
                                                        )
                                                    }
                                                }
                                            }
                                            .onFailure { error ->
                                                status = "语音保存失败：${error.message ?: error::class.java.simpleName}"
                                            }
                                    } finally {
                                        isStoppingVoice = false
                                    }
                                }
                            } else {
                                val granted =
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                        PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    startVoiceRecording()
                                } else {
                                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        onRemoveAttachment = { id ->
                            val removed = pendingAttachments.firstOrNull { it.id == id }
                            val remaining = pendingAttachments.filterNot { it.id == id }
                            updatePendingAttachments(remaining)
                            if (removed != null) {
                                val stillPending = remaining.mapTo(HashSet()) { it.fileName }
                                ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                                    cleanupOrphanedChatMediaFiles(
                                        chatMediaStore,
                                        attachmentIndexStore,
                                        listOf(removed.fileName),
                                        stillPending,
                                    )
                                }
                            }
                        },
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(end = 56.dp),
                    )
                    val sendButtonState =
                        when {
                            busy -> SendButtonState.Streaming
                            !historyReady ||
                                historyLoadFailed ||
                                !worldbookSession.ready ||
                                isRecordingVoice ||
                                isStoppingVoice ->
                                SendButtonState.Disabled
                            chatUiState.draft.isBlank() && pendingAttachments.isEmpty() -> SendButtonState.Idle
                            else -> SendButtonState.Ready
                        }
                    TavernSendButton(
                        state = sendButtonState,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(end = 2.dp, bottom = 4.dp),
                        onClick = {
                            if (busy) {
                                activeCall?.cancel()
                                activeCall = null
                                requestGeneration.incrementAndGet()
                                busy = false
                                status = "已停止生成。"
                                val pendingIndex =
                                    history.indexOfLast {
                                        it.role == "assistant" &&
                                            it.deliveryState == PersistedChatMessage.DeliveryState.PENDING
                                    }
                                if (pendingIndex >= 0) {
                                    val pending = history[pendingIndex]
                                    history[pendingIndex] =
                                        pending.copy(
                                            deliveryState =
                                                if (pending.content.isBlank()) {
                                                    PersistedChatMessage.DeliveryState.FAILED
                                                } else {
                                                    PersistedChatMessage.DeliveryState.COMPLETE
                                                },
                                        )
                                }
                                persistHistory()
                                return@TavernSendButton
                            }
                            coroutineScope.launch {
                                val requestToken = requestGeneration.incrementAndGet()

                                fun ownsSendRequest(): Boolean = requestGeneration.get() == requestToken
                                val requestConversationId = memoryConversationId
                                val requestMemoryScopeId = memoryScopeId
                                val requestHistoryScopeId = conversationHistoryScope
                                val requestCharacterId = selectedCharacterId
                                val requestWorldbookEntries = worldbookSession.entries
                                val requestWorldbookState = worldbookSession.activation.activationState
                                val requestWorldbookStateKey = worldbookSession.activation.stateKey
                                val turnAttachments = pendingAttachments
                                val rawCaption = chatViewModel.uiState.value.draft.trim()
                                val outgoingText =
                                    rawCaption.ifEmpty { formatMediaFallbackText(turnAttachments) }
                                val preparedRequest =
                                    ChatSendRequestPreflightCoordinator(
                                        memoryCredentialStore = memoryCredentialStore,
                                        settings = settings,
                                        setStatus = { status = it },
                                    ).prepare(
                                        userText = outgoingText,
                                        busy = busy,
                                        worldbooksReady = worldbookSession.ready,
                                        baseUrl = baseUrl,
                                        modelId = modelId,
                                        apiKey = apiKey,
                                        memoryBaseUrl = memoryBaseUrl,
                                        memoryModelId = memoryModelId,
                                        memoryApiKey = memoryApiKey,
                                    ) ?: return@launch
                                val userText = preparedRequest.userText
                                val providersForRequest = preparedRequest.providers
                                val client = preparedRequest.client
                                val historyBeforeTurn = history.toList()
                                val currentSession = sessions.firstOrNull { it.id == memoryConversationId }
                                val userNameForTurn =
                                    (
                                        settings.getString("memory_user_display_name_$requestHistoryScopeId", null)
                                            ?: settings.getString("memory_user_display_name", null)
                                    )?.trim()?.takeIf(String::isNotEmpty) ?: "你"
                                val groupMembers =
                                    currentSession?.participants
                                        ?.map { participant ->
                                            val card =
                                                characterCards
                                                    .firstOrNull { it.id == participant.id }
                                                    ?.card
                                            val rawBrief =
                                                card?.description.orEmpty()
                                                    .ifBlank { card?.personality.orEmpty() }
                                                    .trim()
                                            val brief =
                                                MacroEngine.resolveDeterministic(
                                                    rawBrief,
                                                    card?.name ?: participant.name,
                                                    userNameForTurn,
                                                ).take(GROUP_MEMBER_BRIEF_CHARS)
                                            GroupPromptAssembler.Member(participant.id, participant.name, brief)
                                        }
                                        .orEmpty()
                                val isGroupTurn =
                                    currentSession?.kind == SessionKind.GROUP &&
                                        groupMembers.isNotEmpty()
                                val openingMessage =
                                    if (isGroupTurn) {
                                        ""
                                    } else {
                                        characterCards.firstOrNull { it.id == selectedCharacterId }
                                            ?.card?.firstMessage?.trim().orEmpty()
                                    }
                                val groupPrepared =
                                    if (isGroupTurn) {
                                        val cardDefinition =
                                            characterCards
                                                .firstOrNull { it.id == selectedCharacterId }
                                                ?.card
                                                ?.let(ChatCharacterPromptFormatter::format)
                                                ?.takeIf(String::isNotBlank)
                                                ?: "You are taking part in a multi-character roleplay."
                                        GroupChatSendPlanner.prepare(
                                            stableSystemPrefix = cardDefinition,
                                            members = groupMembers,
                                            history = historyBeforeTurn,
                                            draft = userText,
                                            lastSpeakerId =
                                                lastGroupSpeakerId
                                                    ?: historyBeforeTurn.lastOrNull {
                                                        it.role == "assistant" && !it.speakerId.isNullOrBlank()
                                                    }?.speakerId,
                                        )
                                    } else {
                                        null
                                    }
                                val effectiveCharacterId = groupPrepared?.speakerId ?: requestCharacterId
                                val effectiveCard =
                                    characterCards.firstOrNull { it.id == effectiveCharacterId }?.card
                                        ?: selectedCharacter?.card
                                ChatSendTurnStartCoordinator(
                                    history = history,
                                    persistHistory = ::persistHistory,
                                    clearDraft = chatViewModel::clearDraft,
                                    setBusy = { busy = it },
                                    setMemoryStatusNotice = { memoryStatusNotice = it },
                                    setStatus = { status = it },
                                ).start(openingMessage, userText, selectedCharacter?.card?.name)
                                if (turnAttachments.isNotEmpty()) {
                                    updatePendingAttachments(emptyList())
                                    val userLineIndex = history.indexOfLast { it.role == "user" }
                                    if (userLineIndex >= 0) {
                                        val userLine = history[userLineIndex]
                                        history[userLineIndex] = userLine.copy(attachments = turnAttachments)
                                        val targetConvScope = requestConversationId.ifBlank { requestHistoryScopeId }
                                        ChatMultimodalMemoryCoordinator.launchMediaIndexTask {
                                            attachmentIndexStore.putMessageAttachments(
                                                conversationId = targetConvScope,
                                                messageId = userLine.id,
                                                attachments = turnAttachments,
                                            )
                                        }
                                    }
                                }
                                diagnosticStore.info("chat.send.started", "conversation=${requestConversationId.take(8)}")
                                val requestMaxTokens = effectiveMaxTokens()
                                val requestTemperature =
                                    runCatching {
                                        settings.getFloat(CHAT_TEMPERATURE_KEY, DEFAULT_CHAT_TEMPERATURE)
                                    }
                                        .getOrDefault(DEFAULT_CHAT_TEMPERATURE)
                                        .toDouble()
                                        .coerceIn(MIN_CHAT_TEMPERATURE, MAX_CHAT_TEMPERATURE)
                                diagnosticStore.info(
                                    "chat.request.options",
                                    "maxTokens=$requestMaxTokens; temperature=$requestTemperature; " +
                                        "stream=${chatGenerationPreferences.streamEnabled}; " +
                                        "thinking=${chatGenerationPreferences.thinkingEnabled}; " +
                                        "model=${ChatRequestDiagnostics.modelLabel(modelId)}; " +
                                        "host=${ChatRequestDiagnostics.endpointHost(baseUrl)}",
                                )
                                val assistantMessageId = history.lastOrNull { it.role == "assistant" }?.id.orEmpty()

                                fun failPendingAssistant(message: String) {
                                    busy = false
                                    status = message
                                    val index = history.indexOfFirst { it.id == assistantMessageId }
                                    if (index >= 0) {
                                        val line = history[index]
                                        history[index] =
                                            line.copy(
                                                content = line.content.ifBlank { message },
                                                deliveryState = PersistedChatMessage.DeliveryState.FAILED,
                                            )
                                    }
                                    persistHistory()
                                }
                                val requestHistory = history.toList()
                                diagnosticStore.info("chat.send.prepare.begin", "history=${requestHistory.size}")
                                val promptPrep =
                                    try {
                                        withTimeoutOrNull(PROMPT_PREPARE_TIMEOUT_MS) {
                                            withContext(Dispatchers.IO) {
                                                ChatTurnPromptPreparationCoordinator(
                                                    settings = settings,
                                                    diagnosticStore = diagnosticStore,
                                                    mainHandler = mainHandler,
                                                    setStatus = { status = it },
                                                    historyPlanner = historyWindowPlanner,
                                                    historyWindowCache = historyStore.windowStateCache,
                                                ).prepare(
                                                    historyScopeId = requestConversationId.ifBlank { requestMemoryScopeId },
                                                    history = requestHistory,
                                                    userText = userText,
                                                    characterCards = characterCards,
                                                    selectedCharacterId = effectiveCharacterId,
                                                    localWorldbookEntries = requestWorldbookEntries,
                                                    worldbookState = requestWorldbookState,
                                                    worldbookStateKey = requestWorldbookStateKey,
                                                    groupContext =
                                                        groupPrepared?.let { prepared ->
                                                            GroupChatPromptContext(
                                                                members = groupMembers,
                                                                speakerName = prepared.speakerName,
                                                            )
                                                        },
                                                )
                                            }
                                        }
                                    } catch (error: Exception) {
                                        if (ownsSendRequest()) {
                                            failPendingAssistant(
                                                "提示词准备失败：" +
                                                    (error.message ?: error.javaClass.simpleName),
                                            )
                                        }
                                        return@launch
                                    }
                                if (promptPrep == null) {
                                    if (ownsSendRequest()) {
                                        failPendingAssistant("提示词准备超时，请重试。")
                                    }
                                    return@launch
                                }
                                val messages = promptPrep.messages
                                diagnosticStore.info("chat.send.prepare.done", "messages=${messages.size}")
                                if (!ownsSendRequest() || memoryConversationId != requestConversationId) {
                                    if (ownsSendRequest()) {
                                        busy = false
                                        status = "会话已切换，本次发送已取消。"
                                    }
                                    return@launch
                                }
                                lastPromptMessages = messages
                                savePromptSnapshot(requestConversationId, messages)
                                val baseObserver =
                                    ChatStreamObserverCoordinator(
                                        mainHandler = mainHandler,
                                        history = history,
                                        diagnosticStore = diagnosticStore,
                                        setBusy = { busy = it },
                                        setStatus = { status = it },
                                        memoryStatusNotice = { memoryStatusNotice },
                                        setUsageSummary = {
                                            usageSummary = it
                                            saveUsageSummary(requestConversationId, it)
                                        },
                                        persistHistory = ::persistHistory,
                                        scheduleMemoryExtraction = { providers ->
                                            if (memoryExtractionEnabled) {
                                                memoryOperationsCoordinator.scheduleExtractionIfDue(
                                                    providers,
                                                    history.toList(),
                                                )
                                            }
                                        },
                                    ).create(
                                        providersForRequest = providersForRequest,
                                        conversationId = requestConversationId,
                                        assistantMessageId = assistantMessageId,
                                        isCurrentRequest = {
                                            requestGeneration.get() == requestToken &&
                                                memoryConversationId == requestConversationId
                                        },
                                    )
                                val observer =
                                    if (groupPrepared != null) {
                                        object : ChatStreamObserver {
                                            override fun onDelta(text: String) = baseObserver.onDelta(text)

                                            override fun onUsage(usage: ChatTokenUsage) = baseObserver.onUsage(usage)

                                            override fun onFinish(reason: ChatFinishReason) = baseObserver.onFinish(reason)

                                            override fun onFailure(failure: ChatStreamFailure) {
                                                baseObserver.onFailure(failure)
                                            }

                                            override fun onComplete() {
                                                mainHandler.post {
                                                    if (!ownsSendRequest() ||
                                                        memoryConversationId != requestConversationId
                                                    ) {
                                                        return@post
                                                    }
                                                    val index = history.indexOfFirst { it.id == assistantMessageId }
                                                    if (index >= 0) {
                                                        history[index] =
                                                            history[index].copy(
                                                                speakerId = groupPrepared.speakerId,
                                                                speakerName = groupPrepared.speakerName,
                                                            )
                                                    }
                                                    lastGroupSpeakerId = groupPrepared.speakerId
                                                    persistHistory()
                                                }
                                                baseObserver.onComplete()
                                            }
                                        }
                                    } else {
                                        baseObserver
                                    }
                                ChatSendStreamFallbackCoordinator(
                                    coroutineScope = coroutineScope,
                                    diagnosticStore = diagnosticStore,
                                    history = history,
                                    setBusy = { busy = it },
                                    setStatus = { status = it },
                                    persistHistory = ::persistHistory,
                                    isCurrentRequest = {
                                        ownsSendRequest() &&
                                            memoryConversationId == requestConversationId
                                    },
                                ).launch(
                                    memoryStream = {
                                        ChatMemoryRuntimeCoordinator(
                                            context = context,
                                            mainHandler = mainHandler,
                                            diagnosticStore = diagnosticStore,
                                            memoryScopeId = requestMemoryScopeId,
                                            memoryConversationId = requestConversationId,
                                            indexRebuildCoordinator = memoryOperationsCoordinator.createIndexRebuildCoordinator(),
                                            setStatus = { status = it },
                                            setMemoryStatusNotice = { memoryStatusNotice = it },
                                            onRequestMessages = { finalMessages ->
                                                mainHandler.post {
                                                    if (ownsSendRequest() &&
                                                        memoryConversationId == requestConversationId
                                                    ) {
                                                        lastPromptMessages = finalMessages
                                                        savePromptSnapshot(requestConversationId, finalMessages)
                                                    }
                                                }
                                            },
                                            onTurnRouted = { decision ->
                                                if (ownsSendRequest() &&
                                                    memoryConversationId == requestConversationId
                                                ) {
                                                    applyTurnRouteToPortrait(
                                                        decision = decision,
                                                        userText = userText,
                                                        targetCharacterId = requestCharacterId,
                                                        targetConversationId = requestConversationId,
                                                    )
                                                }
                                            },
                                        ).stream(
                                            client,
                                            messages,
                                            observer,
                                            requestMaxTokens,
                                            memoryQuery = userText,
                                            character = effectiveCard,
                                            worldbookEntries = promptPrep.softGateCandidates,
                                            worldbookBudget = promptPrep.remainingWorldbookBudget,
                                            worldbookEntriesPreFiltered = true,
                                            userDisplayName = promptPrep.userDisplayName,
                                            attachments = turnAttachments,
                                            attachmentCaption = rawCaption.takeIf(String::isNotEmpty),
                                            canIngest = ::ownsSendRequest,
                                        ).also { call ->
                                            activeCall = call
                                            if (!ownsSendRequest()) call.cancel()
                                        }
                                    },
                                    ordinaryStream = {
                                        client.stream(
                                            messages,
                                            observer,
                                            ChatGenerationOptions(
                                                temperature = requestTemperature,
                                                maxTokens = requestMaxTokens,
                                                stream = chatGenerationPreferences.streamEnabled,
                                                thinkingEnabled = chatGenerationPreferences.thinkingEnabled,
                                            ),
                                        ).also { call ->
                                            activeCall = call
                                            if (!ownsSendRequest()) call.cancel()
                                        }
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

/** Resolves the extraction turn ID (always the originating user message's ID) for a message at [index]. */
private fun turnIdForMessageIndex(
    lines: List<ChatLine>,
    index: Int,
): String? {
    val target = lines.getOrNull(index) ?: return null
    return when (target.role) {
        "user" -> target.id
        "assistant" -> {
            // Walk back across contiguous assistant replies in a group turn, but stop at any
            // non-assistant message so deleting an orphaned assistant reply never rolls back a
            // previous unrelated user turn.
            var cursor = index - 1
            while (cursor >= 0 && lines[cursor].role == "assistant") {
                cursor--
            }
            if (cursor >= 0 && lines[cursor].role == "user" && cursor == index - 1) {
                lines[cursor].id
            } else {
                null
            }
        }
        else -> null
    }
}

private fun formatMediaFallbackText(attachments: List<ChatMediaAttachment>): String {
    val imageCount = attachments.count { it.kind == ChatMediaKind.IMAGE }
    val audioCount = attachments.count { it.kind == ChatMediaKind.AUDIO }
    return when {
        imageCount > 0 && audioCount > 0 -> "[发送了图片与语音]"
        imageCount > 1 -> "[发送了 $imageCount 张图片]"
        imageCount == 1 -> "[发送了一张图片]"
        audioCount > 0 -> {
            val sec =
                ((attachments.first { it.kind == ChatMediaKind.AUDIO }.durationMillis + 500L) / 1_000L)
                    .coerceAtLeast(1L)
            "[发送了一段 ${sec}秒 语音]"
        }
        else -> ""
    }
}

private fun isGeneratedMediaPlaceholder(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed == "[发送了图片与语音]" ||
        trimmed == "[发送了一张图片]" ||
        (trimmed.startsWith("[发送了 ") && trimmed.endsWith(" 张图片]")) ||
        (trimmed.startsWith("[发送了一段 ") && trimmed.endsWith("秒 语音]"))
}

private const val NANOS_PER_MILLI = 1_000_000
private const val PROMPT_PREPARE_TIMEOUT_MS = 30_000L

private const val GROUP_MEMBER_BRIEF_CHARS = 120

private const val CHAT_TEMPERATURE_KEY = "chat_temperature"
private const val DEFAULT_CHAT_TEMPERATURE = 0.7f
private const val MIN_CHAT_TEMPERATURE = 0.0
private const val MAX_CHAT_TEMPERATURE = 2.0
private const val DEFAULT_CHAT_HINT = "填写模型 ID 和 API 配置后即可测试聊天。"
