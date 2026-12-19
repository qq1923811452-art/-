@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.isEngineProtocolLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class EraLogLevel(val badge: String) {
    ERROR("报错"),
    WARN("警告"),
    BOOT("启动"),
}

internal data class EraLogEntry(
    val timestamp: String,
    val level: EraLogLevel,
    val source: String,
    val message: String,
    val lineUid: Long = 0L,
)

internal object EraStartupLogStore {
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileTimeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val _entries = MutableStateFlow<List<EraLogEntry>>(emptyList())
    val entries: StateFlow<List<EraLogEntry>> = _entries.asStateFlow()

    @Volatile private var currentGameName: String = "unknown"

    @Volatile private var lastProcessedLineUid: Long = 0L

    @Volatile private var bootPhaseFinished: Boolean = false

    @Volatile private var latestFile: File? = null

    private val ERROR_KEYWORDS =
        listOf(
            "error", "exception", "fatal", "crash", "uncaught", "エラー", "致命",
            "报错", "错误", "异常", "除数为0", "越界", "调用栈", "emuera.log",
            "予期しない", "不正", "not found", "見つかりません",
            "nullreference", "stacktrace", "dividebyzero", "outofmemory",
        )
    private val WARN_KEYWORDS =
        listOf(
            "warn", "warning", "警告", "重複", "重复", "already defined",
            "deprecated", "obsolete", "未定義", "未定义", "未実装", "未实现",
            "スキップ", "fallback", "オーバーライド", "上書き", "line ",
        )
    private val SCRIPT_CONTEXT_HINTS =
        listOf(
            ".erb", ".csv", ".erh", ".als", ".config",
            "line ", "行:", "行目", "行错误", "调用栈", "emuera.log",
            "warning", "warn", "error", "exception", "エラー", "警告", "错误",
        )

    fun startSession(
        context: Context,
        gameName: String,
        gameDir: String?,
    ) {
        synchronized(lock) {
            currentGameName = gameName
            lastProcessedLineUid = 0L
            bootPhaseFinished = false
            _entries.value = emptyList()
            val file = File(logDir(context), "startup_latest.txt")
            latestFile = file
            runCatching {
                file.writeText(
                    buildString {
                        appendLine("==================================================")
                        appendLine("Era Engine Startup & Warning Log")
                        appendLine("Time: ${fileTimeFmt.format(Date())}")
                        appendLine("Game: $gameName")
                        appendLine("Dir : ${gameDir ?: "(pending)"}")
                        appendLine("==================================================")
                    },
                    Charsets.UTF_8,
                )
            }
            appendInternal(EraLogLevel.BOOT, "Session", "启动会话：$gameName")
        }
    }

    fun markBootComplete() {
        synchronized(lock) {
            if (bootPhaseFinished) return
            bootPhaseFinished = true
            appendInternal(EraLogLevel.BOOT, "Session", "主画面就绪，后续仅保留脚本警告与报错。")
        }
    }

    fun recordSystemEvent(
        level: EraLogLevel,
        source: String,
        message: String,
    ) {
        if (message.isBlank()) return
        synchronized(lock) { appendInternal(level, source, message.trim()) }
    }

    fun ingestEngineLines(lines: List<TurnDisplayLine>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            val newestUid = lines.lastOrNull()?.uid ?: 0L
            if (newestUid > 0L && newestUid < lastProcessedLineUid) lastProcessedLineUid = 0L
            // 倒序 O(新行数) 定位，不再每次从第 0 行白扫 1500 行
            var start = lines.size
            while (start > 0 && lines[start - 1].uid > lastProcessedLineUid) {
                start--
            }
            if (start >= lines.size) return
            var errorTail = 0
            for (i in start until lines.size) {
                val line = lines[i]
                val firstText = line.entries.firstOrNull()?.segments?.firstOrNull()?.text
                if (firstText != null && isEngineProtocolLine(firstText)) {
                    if (line.uid > lastProcessedLineUid) lastProcessedLineUid = line.uid
                    continue
                }
                val text =
                    line.entries.joinToString("") { entry ->
                        entry.segments.joinToString("") { seg -> seg.text }
                    }.trim()
                if (text.isEmpty()) {
                    if (line.uid > lastProcessedLineUid) lastProcessedLineUid = line.uid
                    continue
                }
                if (text.startsWith("@DUEL|")) {
                    if (line.uid > lastProcessedLineUid) lastProcessedLineUid = line.uid
                    continue
                }
                val classified = classifyLine(text)
                val inErrorTail = errorTail > 0
                if (inErrorTail) errorTail--
                val level = classified ?: if (inErrorTail) EraLogLevel.ERROR else null
                // Emuera 中文报错头之后紧跟的调用栈（错误内容 / 第 N 行）也一并按 ERROR 收录
                val isErrorRoot =
                    level == EraLogLevel.ERROR &&
                        (text.contains(".erb", ignoreCase = true) || text.contains("错误发生在"))
                if (isErrorRoot) errorTail = 6
                if (level != null || !bootPhaseFinished) {
                    appendInternal(level ?: EraLogLevel.BOOT, "Engine#${line.uid}", text, line.uid)
                }
                if (line.uid > lastProcessedLineUid) lastProcessedLineUid = line.uid
            }
        }
    }

    private fun classifyLine(raw: String): EraLogLevel? {
        val low = raw.lowercase()
        if (raw.contains("「") || raw.contains("」") || raw.contains("『") || raw.contains("』")) return null
        if (SCRIPT_CONTEXT_HINTS.none { low.contains(it) }) return null
        if (ERROR_KEYWORDS.any { low.contains(it) }) return EraLogLevel.ERROR
        if (WARN_KEYWORDS.any { low.contains(it) }) return EraLogLevel.WARN
        return null
    }

    private fun appendInternal(
        level: EraLogLevel,
        source: String,
        message: String,
        lineUid: Long = 0L,
    ) {
        val ts = timeFmt.format(Date())
        val entry = EraLogEntry(ts, level, source, message, lineUid)
        val cur = _entries.value
        if (cur.lastOrNull()?.let { it.message == message && it.level == level } == true) return
        _entries.value = (cur + entry).takeLast(600)

        runCatching {
            val ctx = appContext ?: return@runCatching
            val file = latestFile ?: File(logDir(ctx), "startup_latest.txt").also { latestFile = it }
            val formatted = "[$ts][${level.name}][$source] $message\n"
            file.appendText(formatted, Charsets.UTF_8)
            if (level != EraLogLevel.BOOT) {
                val history = File(logDir(ctx), "startup_history.log")
                if (history.isFile && history.length() > 1024 * 1024) {
                    history.writeText(history.readText(Charsets.UTF_8).takeLast(256 * 1024), Charsets.UTF_8)
                }
                history.appendText("[${fileTimeFmt.format(Date())}][$currentGameName] $formatted", Charsets.UTF_8)
            }
        }
    }

    private var appContext: Context? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    fun logDir(context: Context): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "era-logs").apply { mkdirs() }

    fun latestLogPath(context: Context): String = (latestFile ?: File(logDir(context), "startup_latest.txt")).absolutePath

    fun clearDisplay() {
        _entries.value = emptyList()
    }

    fun readCrashLog(context: Context): String {
        val f = File(context.getExternalFilesDir(null) ?: context.filesDir, "era-crash.log")
        return if (f.isFile) f.readText(Charsets.UTF_8).takeLast(24_000) else ""
    }

    fun buildPlainReport(context: Context): String =
        buildString {
            appendLine("=== 启动警告与脚本报错记录 ===")
            _entries.value.forEach {
                appendLine("[${it.timestamp}][${it.level.badge}][${it.source}] ${it.message}")
            }
            val crash = readCrashLog(context)
            if (crash.isNotBlank()) {
                appendLine("\n=== 未捕获崩溃栈 (era-crash.log) ===")
                appendLine(crash)
            }
        }
}

private enum class LogFilterTab(val title: String) {
    ISSUES("仅警告与报错"),
    ALL("全部启动记录"),
    CRASH("崩溃日志"),
}

@Composable
private fun LogActionChip(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(28.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(7.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.6f)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, color = accent, fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** 3 级日志视图（内嵌于 2 级分页），点单条展开 4 级详情 */
@Composable
internal fun EraStartupLogEmbeddedPanel(
    context: Context,
    onBack: () -> Unit,
) {
    val logs by EraStartupLogStore.entries.collectAsState()
    var filter by remember { mutableStateOf(LogFilterTab.ISSUES) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var inspectedEntry by remember { mutableStateOf<EraLogEntry?>(null) }

    val errorCount = logs.count { it.level == EraLogLevel.ERROR }
    val warnCount = logs.count { it.level == EraLogLevel.WARN }
    val crashText = remember(filter) { EraStartupLogStore.readCrashLog(context) }
    val shown =
        remember(logs, filter) {
            when (filter) {
                LogFilterTab.ISSUES -> logs.filter { it.level != EraLogLevel.BOOT }
                LogFilterTab.ALL -> logs
                LogFilterTab.CRASH -> emptyList()
            }
        }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("⚠ 3级视图 · 启动警告与脚本报错日志", color = Color(0xFFD9B664), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "报错 $errorCount · 警告 $warnCount · ${EraStartupLogStore.latestLogPath(context)}",
                        color = Color(0xFF9890A8),
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LogActionChip("返回上一级 ↩", Color(0xFFFFB4D2), onBack)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LogFilterTab.entries.forEach { tab ->
                        val selected = filter == tab
                        Surface(
                            modifier = Modifier.height(28.dp).clickable { filter = tab },
                            shape = RoundedCornerShape(7.dp),
                            color = if (selected) Color(0xFF2E234E) else Color(0xCC1B152A),
                            border = BorderStroke(0.7.dp, if (selected) Color(0xFFD9B664) else Color(0x2EFFFFFF)),
                        ) {
                            Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                                Text(tab.title, color = if (selected) Color(0xFFD9B664) else Color(0xFFECE8F2), fontSize = 10.5.sp)
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    LogActionChip("复制全文", Color(0xFF5CE1E6)) {
                        val report = EraStartupLogStore.buildPlainReport(context)
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("era-startup-log", report))
                        feedback = "已复制全部日志与崩溃堆栈"
                    }
                    LogActionChip("分享文本", Color(0xFF34D399)) {
                        val report = EraStartupLogStore.buildPlainReport(context).ifEmpty { "暂无日志" }
                        val send =
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "Era Startup Warnings Log")
                                putExtra(Intent.EXTRA_TEXT, report.take(90_000))
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        runCatching { context.startActivity(Intent.createChooser(send, "导出启动日志")) }
                    }
                    LogActionChip("清空", Color(0xFFF472B6)) {
                        EraStartupLogStore.clearDisplay()
                        feedback = "当前列表已清空"
                    }
                }
            }

            feedback?.let { Text(it, color = Color(0xFF34D399), fontSize = 10.sp) }

            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(Color(0xCC0B0814), RoundedCornerShape(10.dp))
                        .padding(10.dp),
            ) {
                when {
                    filter == LogFilterTab.CRASH -> {
                        if (crashText.isBlank()) {
                            Text(
                                "未发现未捕获崩溃日志 (era-crash.log 为空)。",
                                color = Color(0xFF9890A8),
                                fontSize = 11.sp,
                                modifier = Modifier.align(Alignment.Center),
                            )
                        } else {
                            Text(
                                text = crashText,
                                color = Color(0xFFFF7B92),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                    shown.isEmpty() -> {
                        Text(
                            text = if (filter == LogFilterTab.ISSUES) "未检测到脚本警告或报错。点选任一条目可展开4级详情。" else "暂无启动记录。",
                            color = Color(0xFF9890A8),
                            fontSize = 11.sp,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                    else -> {
                        LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(shown) { item ->
                                val color =
                                    when (item.level) {
                                        EraLogLevel.ERROR -> Color(0xFFFF7B92)
                                        EraLogLevel.WARN -> Color(0xFFFFCF70)
                                        EraLogLevel.BOOT -> Color(0xFFBCC3D4)
                                    }
                                Text(
                                    text = "[${item.timestamp}][${item.level.badge}][${item.source}] ${item.message}",
                                    color = color,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = 14.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth().clickable { inspectedEntry = item }.padding(vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        inspectedEntry?.let { entry ->
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xCC07050E))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        .padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFA1A132D),
                    border = BorderStroke(0.9.dp, Color(0xFFFFCF70)),
                ) {
                    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "◈ 4级详情 · [${entry.level.badge}] ${entry.source} (${entry.timestamp})",
                                color = Color(0xFFFFCF70),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                LogActionChip("复制此条", Color(0xFF5CE1E6)) {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("era-log-entry", entry.message))
                                    feedback = "已复制该条详情"
                                }
                                LogActionChip("关闭4级 ✕", Color(0xFFFFB4D2)) { inspectedEntry = null }
                            }
                        }
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .background(Color(0xCC0B0814), RoundedCornerShape(8.dp))
                                    .padding(10.dp),
                        ) {
                            Text(
                                entry.message,
                                color = Color(0xFFF5F2FA),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                }
            }
        }
    }
}
