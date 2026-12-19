@file:Suppress(
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import com.mistbell.tavern.v3.BuildConfig
import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.EraGameInstall
import com.mistbell.tavern.v3.feature.era.EraTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

internal data class EraGameState(
    val connected: Boolean = false,
    val statusText: String = "正在准备游戏…",
    val lines: List<TurnDisplayLine> = emptyList(),
    val bgColor: String? = null,
    val bgImages: List<TurnBgImage> = emptyList(),
    val awaiting: TurnAwaiting? = null,
    val generation: Long = 0L,
    val revision: Long = 0L,
    val minValidLineUid: Long = 0L,
    val inputHint: String? = null,
    val error: String? = null,
    val detail: String? = null,
    val lineCount: Int = 0,
    val gameDir: String? = null,
) {
    val activeButtons: List<TurnButtonItem>
        get() {
            if (awaiting == null || !awaiting.acceptsInput || awaiting.isTapToAdvance) {
                return emptyList()
            }
            val rawBatch =
                if (minValidLineUid <= 0L) {
                    EraButtonScanner.scan(lines, 0L)
                } else {
                    val found = EraButtonScanner.scan(lines, minValidLineUid)
                    if (found.isNotEmpty()) {
                        found
                    } else if (isStrictTextPrompt()) {
                        emptyList()
                    } else {
                        EraButtonScanner.scan(lines, 0L)
                    }
                }
            val batch =
                if (rawBatch.isNotEmpty() && EraButtonScanner.needsPartialRefreshRecovery(rawBatch)) {
                    EraButtonScanner.scanRecoveringPartialRefresh(lines, rawBatch)
                } else {
                    rawBatch
                }
            return batch
                .distinctBy { item ->
                    val v = item.button.value.trim()
                    if (v.isNotEmpty()) "$v|${item.label}" else item.label
                }
                .take(MAX_QUICK_BUTTONS)
                .reversed()
        }

    private fun isStrictTextPrompt(): Boolean {
        if (awaiting?.inputType == "StrValue") return true
        val recentText =
            lines.takeLast(4).joinToString(" ") { line ->
                line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
            }
        return recentText.contains("请输入名称") ||
            recentText.contains("请输入名字") ||
            recentText.contains("请输入称呼") ||
            recentText.contains("名前を入力") ||
            recentText.contains("文字列を入力")
    }

    private companion object {
        const val MAX_QUICK_BUTTONS = 300
    }
}

internal object EraEngineManager {
    @Volatile
    private var instance: EraEngineSession? = null

    fun get(context: Context): EraEngineSession =
        instance ?: synchronized(this) {
            instance ?: EraEngineSession(context.applicationContext).also { instance = it }
        }
}

internal class EraEngineSession(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = EraSocketClient()
    private val packager = EraGamePackager(appContext.cacheDir)
    private val _state = MutableStateFlow(EraGameState())

    @Volatile
    private var pendingLineUid: Long = 0L

    private var lastSubmittedTurnKey: String? = null

    @Volatile
    private var lastSubmittedAtMs: Long = 0L
    private var submitWatchdogJob: Job? = null
    val state: StateFlow<EraGameState> = _state.asStateFlow()

    private val controlGate: EraControlGate = EraControlGateImpl()
    val controlLease: StateFlow<EraControlLease?> = controlGate.activeLease

    private var activePackKey: String? = null
    private var serviceBound = false
    private var serviceMessenger: Messenger? = null
    private var pendingPort = 0
    private var readingJob: Job? = null
    private var startJob: Job? = null
    private var explicitStop = false

    private val handler =
        Handler(Looper.getMainLooper()) { message: Message ->
            if (message.what == EraEngineContract.MSG_STATUS) {
                val state = message.data?.getString("state")
                val detail = message.data?.getString("detail")
                state?.let { onEngineStatus(it, detail) }
            }
            true
        }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?,
            ) {
                serviceBound = true
                serviceMessenger = service?.let(::Messenger)
                connectSocket()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceBound = false
                serviceMessenger = null
                if (!explicitStop) {
                    fail("引擎进程已意外断开")
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                // HyperOS/MIUI 的 LMK 直接把 :era 进程 SIGKILL 时会走这里（没有 OnDestroy）。
                // 主动解绑死连接，保证「重试」能立刻干净重拉，而不是复用坏绑定。
                runCatching { appContext.unbindService(this) }
                serviceBound = false
                serviceMessenger = null
                if (!explicitStop) {
                    fail("引擎进程已被系统回收，请点击重试")
                }
            }
        }

    fun ensureStarted(game: EraGameInstall) {
        val packKey = "${game.name}::${packager.versionKey(game)}"
        if (activePackKey == packKey && serviceBound && _state.value.error == null) {
            if (!_state.value.connected) {
                connectSocket()
            }
            return
        }
        startInternal(game, packKey, forceRestart = activePackKey != null && activePackKey != packKey)
    }

    fun detachUiSocket() {
        readingJob?.cancel()
        readingJob = null
        client.close()
        _state.update { it.copy(connected = false) }
    }

    fun retry(game: EraGameInstall) {
        val packKey = "${game.name}::${packager.versionKey(game)}"
        startInternal(game, packKey, forceRestart = true)
    }

    fun shutdown() {
        explicitStop = true
        activePackKey = null
        startJob?.cancel()
        startJob = null
        readingJob?.cancel()
        readingJob = null
        submitWatchdogJob?.cancel()
        submitWatchdogJob = null
        lastSubmittedTurnKey = null
        runCatching { client.send(TurnWireCommand.stop()) }
        client.close()
        runCatching {
            serviceMessenger?.send(Message.obtain(null, EraEngineContract.MSG_STOP))
        }
        serviceMessenger = null
        if (serviceBound) {
            runCatching { appContext.unbindService(connection) }
            serviceBound = false
        }
        controlGate.releaseCurrent()
        _state.value = EraGameState(statusText = "引擎已关闭")
    }

    @Suppress("ReturnCount")
    fun submitInput(
        value: String,
        generation: Long? = _state.value.generation,
        owner: EraControlOwner = EraControlOwner.PLAYER,
    ): Boolean {
        val current = _state.value
        if (current.awaiting?.acceptsInput != true) return false
        if (generation != null && generation != current.generation) return false
        val turnKey = "${current.generation}:${current.revision}"
        releaseStaleSubmissionIfExpired(turnKey)
        if (lastSubmittedTurnKey == turnKey) return false
        val lease = controlGate.tryAcquire(owner) ?: return false
        lastSubmittedTurnKey = turnKey
        lastSubmittedAtMs = System.currentTimeMillis()
        pendingLineUid = current.lines.lastOrNull()?.uid ?: 0L
        _state.update { it.copy(inputHint = null, statusText = "结算中…") }
        armSubmitWatchdog(turnKey, value)
        scope.launch {
            runCatching { client.send(TurnWireCommand.input(value, generation)) }
                .onFailure {
                    submitWatchdogJob?.cancel()
                    lastSubmittedTurnKey = null
                    controlGate.release(lease)
                }
        }
        return true
    }

    private fun releaseStaleSubmissionIfExpired(turnKey: String) {
        if (lastSubmittedTurnKey != turnKey) return
        val elapsed = System.currentTimeMillis() - lastSubmittedAtMs
        if (elapsed >= SUBMIT_LOCK_EXPIRE_MS) {
            EraTrace.mark("session:submit_lock_expired key=$turnKey elapsedMs=$elapsed")
            submitWatchdogJob?.cancel()
            lastSubmittedTurnKey = null
            controlGate.releaseCurrent()
        }
    }

    private fun armSubmitWatchdog(
        turnKey: String,
        value: String,
    ) {
        submitWatchdogJob?.cancel()
        submitWatchdogJob =
            scope.launch {
                delay(SUBMIT_WATCHDOG_TIMEOUT_MS)
                if (lastSubmittedTurnKey == turnKey) {
                    EraTrace.mark("session:submit_watchdog_release key=$turnKey val=$value")
                    lastSubmittedTurnKey = null
                    controlGate.releaseCurrent()
                    _state.update { cur ->
                        val nextStatus = cur.awaiting?.let(::statusTextForAwaiting) ?: cur.statusText
                        cur.copy(
                            statusText = nextStatus,
                            inputHint = cur.inputHint ?: "引擎暂未响应上一次操作，可重试",
                        )
                    }
                }
            }
    }

    private fun resolveNextMinValidUid(
        currentMinUid: Long,
        pending: Long,
        lines: List<TurnDisplayLine>,
    ): Long {
        val lastUid = lines.lastOrNull()?.uid ?: 0L
        return when {
            lastUid <= 0L -> 0L
            // CLEARLINE 把行清得比旧水印更短时，归零水印避免整屏被切空
            lastUid < currentMinUid -> 0L
            // 产生了更高 uid 的新回合行：正常推进水印到提交前最后一行
            pending > 0L && lastUid > pending -> maxOf(currentMinUid, pending)
            // 边界翻页/原地无新行（lastUid <= pending）：保持原水印，绝不抬到 lastUid
            else -> currentMinUid
        }
    }

    fun submitButton(
        button: TurnButton,
        owner: EraControlOwner = EraControlOwner.PLAYER,
    ): Boolean = submitInput(button.value, _state.value.generation, owner)

    @Suppress("ReturnCount")
    fun submitAdvance(owner: EraControlOwner = EraControlOwner.PLAYER): Boolean {
        val cur = _state.value
        val key = "adv:${cur.generation}:${cur.revision}:${cur.lines.lastOrNull()?.uid ?: 0L}"
        releaseStaleSubmissionIfExpired(key)
        if (lastSubmittedTurnKey == key) return false
        val lease = controlGate.tryAcquire(owner) ?: return false
        lastSubmittedTurnKey = key
        lastSubmittedAtMs = System.currentTimeMillis()
        pendingLineUid = cur.lines.lastOrNull()?.uid ?: 0L
        armSubmitWatchdog(key, "<advance>")
        scope.launch {
            runCatching { client.send(TurnWireCommand.input("", cur.generation)) }
                .onFailure {
                    submitWatchdogJob?.cancel()
                    lastSubmittedTurnKey = null
                    controlGate.release(lease)
                }
        }
        return true
    }

    private fun startInternal(
        game: EraGameInstall,
        packKey: String,
        forceRestart: Boolean,
    ) {
        explicitStop = false
        startJob?.cancel()
        readingJob?.cancel()
        client.close()
        if (forceRestart && serviceBound) {
            runCatching { appContext.unbindService(connection) }
            serviceBound = false
            serviceMessenger = null
        }
        activePackKey = packKey
        _state.value = EraGameState(statusText = "正在校验并修补 ${game.name}…")

        startJob =
            scope.launch {
                try {
                    val rawZip =
                        if (game.zipPath != null) {
                            game.zipPath
                        } else {
                            EraCustomCharaStore.patchWorkspaceScriptsIfNeeded(game.directory.absolutePath)
                            packGame(game)
                        }
                    val patchedZip = EraCustomCharaStore.patchZipBeforeEngineStart(rawZip, appContext.cacheDir)
                    pendingPort = pickPort()
                    _state.update { it.copy(statusText = "正在唤起 EraCore 引擎…") }
                    bindEngine(game, patchedZip, pendingPort, forceRestart)
                } catch (error: Exception) {
                    fail(error.message ?: "启动引擎失败")
                }
            }
    }

    private fun connectSocket() {
        readingJob?.cancel()
        val port = pendingPort
        if (port <= 0) return
        readingJob =
            scope.launch {
                _state.update { it.copy(statusText = "等待引擎就绪（端口 $port）…") }
                val reader = client.open(port, HANDSHAKE_TIMEOUT_MS)
                if (reader == null) {
                    if (isActive && !explicitStop && _state.value.error == null) {
                        fail("引擎在 ${HANDSHAKE_TIMEOUT_MS / MS_PER_SECOND} 秒内未就绪")
                    }
                    return@launch
                }
                _state.update { it.copy(connected = true, statusText = "已连接引擎，加载剧本中…") }
                readLoop(reader)
            }
    }

    private fun readLoop(reader: BufferedReader) {
        try {
            while (scope.isActive) {
                val raw = reader.readLine() ?: break
                TurnWireParser.parse(raw)?.let(::handleEvent)
            }
            val stillRunning = scope.isActive && !explicitStop && _state.value.error == null
            if (stillRunning && _state.value.awaiting?.isEnded != true) {
                val extra = _state.value.detail?.let { "（$it）" } ?: ""
                fail("与引擎的连接意外关闭$extra")
            }
        } catch (error: Exception) {
            if (scope.isActive && !explicitStop) {
                fail(error.message ?: "与引擎的通讯中断")
            }
        } finally {
            client.close()
            _state.update { it.copy(connected = false) }
        }
    }

    private fun handleEvent(event: HostWireEvent) {
        when (event) {
            is HostWireEvent.Status -> {
                _state.update {
                    it.copy(
                        detail = event.detail ?: it.detail,
                        statusText = if (event.state == "starting") "正在解析游戏脚本…" else it.statusText,
                    )
                }
            }
            is HostWireEvent.Snapshot -> {
                val s = event.snapshot
                val pending = pendingLineUid
                pendingLineUid = 0L
                _state.update {
                    it.copy(
                        lines = s.lines,
                        bgColor = s.bgColor,
                        bgImages = s.bgImages,
                        awaiting = s.awaiting,
                        generation = s.generation,
                        revision = s.revision,
                        lineCount = s.lines.size,
                        minValidLineUid = resolveNextMinValidUid(it.minValidLineUid, pending, s.lines),
                        error = null,
                        inputHint = null,
                        statusText = statusTextForAwaiting(s.awaiting),
                    )
                }
                submitWatchdogJob?.cancel()
                lastSubmittedTurnKey = null
                controlGate.releaseCurrent()
            }
            is HostWireEvent.Turn -> {
                val t = event.record
                val pending = pendingLineUid
                var accepted = false
                var nextLastUid = 0L
                _state.update { current ->
                    // 画面未变化的回合（如 USERCOM 未识别指令直接 RETURN 0 回到原 INPUT）：
                    // DisplayState 不推进 revision，但 generation 已自增。只看 revision 会把这种
                    // 真实新世代帧当旧帧丢掉，导致 controlGate / lastSubmittedTurnKey 永久不释放。
                    // 因此额外放行 generation 更新的帧；重连快照后的旧帧仍被会话条件拦截。
                    if (!t.awaiting.isEnded &&
                        t.revision <= current.revision &&
                        t.generation <= current.generation
                    ) {
                        accepted = false
                        return@update current
                    }
                    accepted = true
                    val nextLines = if (t.diff != null) applyLineOps(current.lines, t.diff.lineOps) else current.lines
                    nextLastUid = nextLines.lastOrNull()?.uid ?: 0L
                    val nextBg = t.diff?.bgColor ?: current.bgColor
                    val nextImages = t.diff?.bgImages ?: current.bgImages
                    val structuredErr = t.errorInfo?.formatChain()
                    val fallbackErrLine =
                        if (t.awaiting.endedTerminal == "Error") {
                            nextLines.takeLast(16)
                                .map { l ->
                                    l.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
                                }
                                .filter {
                                    it.contains("错误") || it.contains("エラー") || it.contains(".ERB", ignoreCase = true)
                                }
                                .take(3)
                                .joinToString("\n")
                                .takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    val fullError =
                        when {
                            t.awaiting.endedTerminal == "Error" ->
                                listOfNotNull(structuredErr, t.error, fallbackErrLine)
                                    .distinct()
                                    .joinToString("\n")
                                    .ifBlank { "引擎运行时异常" }
                            else -> null
                        }
                    val nonFatalHint = if (t.awaiting.endedTerminal != "Error") t.error else null
                    current.copy(
                        lines = nextLines,
                        bgColor = nextBg,
                        bgImages = nextImages,
                        awaiting = t.awaiting,
                        generation = t.generation,
                        revision = t.revision,
                        lineCount = nextLines.size,
                        minValidLineUid = resolveNextMinValidUid(current.minValidLineUid, pending, nextLines),
                        inputHint = nonFatalHint,
                        error = fullError ?: current.error,
                        statusText = statusTextForAwaiting(t.awaiting),
                    )
                }
                if (accepted) {
                    val turnSettled =
                        t.awaiting.acceptsInput || t.awaiting.isTapToAdvance || t.awaiting.isEnded
                    if (nextLastUid > pending || turnSettled) {
                        pendingLineUid = 0L
                    }
                    submitWatchdogJob?.cancel()
                    lastSubmittedTurnKey = null
                    controlGate.releaseCurrent()
                } else if (t.error != null) {
                    // 引擎拒绝了非法 BINPUT 但未推进 revision/generation 时，立即解锁避免假死
                    EraTrace.mark("session:rejected_turn_unlock err=${t.error}")
                    submitWatchdogJob?.cancel()
                    lastSubmittedTurnKey = null
                    controlGate.releaseCurrent()
                    _state.update { cur ->
                        cur.copy(
                            inputHint = t.error,
                            statusText = cur.awaiting?.let(::statusTextForAwaiting) ?: cur.statusText,
                        )
                    }
                }
            }
            is HostWireEvent.HostError -> {
                submitWatchdogJob?.cancel()
                lastSubmittedTurnKey = null
                pendingLineUid = 0L
                controlGate.releaseCurrent()
                fail("[${event.code}] ${event.message}")
            }
            is HostWireEvent.Stopped -> {
                submitWatchdogJob?.cancel()
                lastSubmittedTurnKey = null
                pendingLineUid = 0L
                controlGate.releaseCurrent()
                if (event.code != 0 && _state.value.error == null && !explicitStop) {
                    fail("引擎异常退出：${event.reason ?: "exit=${event.code}"}")
                }
            }
        }
    }

    private fun statusTextForAwaiting(awaiting: TurnAwaiting): String =
        when {
            awaiting.endedTerminal == "Quit" -> "游戏已结束"
            awaiting.endedTerminal == "Error" -> "引擎发生异常"
            awaiting.inputType == "Void" -> "等待剧本推进…"
            awaiting.isTapToAdvance -> "点击继续"
            awaiting.acceptsInput -> "轮到你了"
            else -> "运行中"
        }

    private fun onEngineStatus(
        state: String,
        detail: String?,
    ) {
        if (state == EraEngineContract.STATE_RUNNING && detail != null && detail.startsWith(PORT_PREFIX)) {
            val activePort = detail.removePrefix(PORT_PREFIX).toIntOrNull()
            if (activePort != null && activePort > 0 && activePort != pendingPort) {
                pendingPort = activePort
                if (!_state.value.connected) connectSocket()
            }
        }
        _state.update { it.copy(detail = detail ?: it.detail) }
        if (detail != null && detail.startsWith("no_game_installed")) {
            fail("引擎里没有游戏包，请重新导入 ZIP")
            return
        }
        when (state) {
            EraEngineContract.STATE_IMPORTING -> _state.update { it.copy(statusText = "正在解包游戏…") }
            EraEngineContract.STATE_IMPORTED -> {
                // ZIP 已在 bindEngine 之前由 patchZipBeforeEngineStart 补丁完毕；
                // 引擎收到 STATE_IMPORTED 后 0ms 就起 8 线程解析 ERB，
                // 这里再改写工作区脚本会与解析抢同一批文件 → 偶发 INIT_FAILED。
                _state.update {
                    it.copy(statusText = "游戏包已就位", gameDir = detail ?: it.gameDir)
                }
            }
            EraEngineContract.STATE_STARTING -> _state.update { it.copy(statusText = "正在并行加载剧本…") }
            EraEngineContract.STATE_RUNNING -> _state.update { it.copy(statusText = "运行中") }
            EraEngineContract.STATE_STOPPED -> {
                if (detail != null && detail.contains("exit=1")) {
                    fail("引擎启动失败：$detail")
                } else {
                    _state.update { it.copy(statusText = "引擎已停止") }
                }
            }
            EraEngineContract.STATE_ERROR -> fail("引擎启动失败：${detail ?: "未知错误"}")
            else -> Unit
        }
    }

    private fun packGame(game: EraGameInstall): File =
        packager.pack(
            game = game,
            onProgress = { done, total ->
                _state.update { it.copy(statusText = "正在打包 $done/$total 个文件…") }
            },
        )

    private fun bindEngine(
        game: EraGameInstall,
        zip: File,
        port: Int,
        forceRestart: Boolean,
    ) {
        val messenger = Messenger(handler)
        val merged = BuildConfig.ERA_MERGED
        val descriptor = if (merged) null else ParcelFileDescriptor.open(zip, ParcelFileDescriptor.MODE_READ_ONLY)
        val intent =
            Intent().apply {
                component = EraEngineContract.componentFor(appContext)
                putExtra(EraEngineContract.EXTRA_REPLY_TO, messenger)
                putExtra(EraEngineContract.EXTRA_PORT, port)
                putExtra(EraEngineContract.EXTRA_GAME_NAME, game.name)
                putExtra(
                    EraEngineContract.EXTRA_PACK_VERSION,
                    "${packager.versionKey(game)}-p${EraCustomCharaStore.PATCH_REVISION}",
                )
                putExtra("forceRestart", forceRestart)
                if (merged) {
                    putExtra(EraEngineContract.EXTRA_ZIP_PATH, zip.absolutePath)
                } else if (descriptor != null) {
                    putExtra(EraEngineContract.EXTRA_ZIP_FD, descriptor)
                }
            }
        val target = EraEngineContract.componentFor(appContext)
        val installed = runCatching { appContext.packageManager.getPackageInfo(target.packageName, 0) }.isSuccess
        var bound = false
        val bindError =
            runCatching {
                val bindFlags =
                    Context.BIND_AUTO_CREATE or
                        Context.BIND_IMPORTANT or
                        Context.BIND_ABOVE_CLIENT
                bound = appContext.bindService(intent, connection, bindFlags)
            }.exceptionOrNull()
        bound = bound && bindError == null
        runCatching { descriptor?.close() }
        if (!installed) {
            fail("引擎组件未安装（${target.packageName}）")
        } else if (bindError != null) {
            fail("绑定引擎被拒：${bindError.javaClass.simpleName} ${bindError.message ?: ""}".trim())
        } else if (!bound) {
            fail("引擎组件存在但绑定失败（${target.flattenToShortString()}）")
        }
    }

    private fun fail(message: String) {
        _state.update { it.copy(error = message, statusText = "异常：$message") }
    }

    private fun pickPort(): Int =
        runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrDefault(FALLBACK_PORT)

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 180_000L
        const val SUBMIT_LOCK_EXPIRE_MS = 1_800L
        const val SUBMIT_WATCHDOG_TIMEOUT_MS = 2_500L
        const val FALLBACK_PORT = 5177
        const val PORT_PREFIX = "port="
        const val MS_PER_SECOND = 1000L
    }
}
