@file:Suppress("CyclomaticComplexMethod", "LongMethod")

package com.mistbell.tavern.v3.feature.memory

import android.content.Context
import com.mistbell.tavern.v3.core.memory.EffectiveMemoryResolver
import com.mistbell.tavern.v3.core.memory.IncrementalVectorIndexPolicy
import com.mistbell.tavern.v3.core.memory.MemoryFactConsolidator
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryOverrideStore
import com.mistbell.tavern.v3.core.storage.AtomicMemoryTextStore
import com.mistbell.tavern.v3.core.storage.AtomicTemporalFactStore
import com.mistbell.tavern.v3.core.storage.AtomicVectorSnapshotStore
import com.mistbell.tavern.v3.core.storage.MemoryOverrideLoadResult
import com.mistbell.tavern.v3.core.storage.MemoryScopeFileNames
import com.mistbell.tavern.v3.core.storage.MemoryTextLoadResult
import com.mistbell.tavern.v3.core.storage.TemporalFactLoadResult
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.Locale

/**
 * Read-only view of one conversation's memory pipeline: configuration, extraction queue,
 * fact ledger, source text, vector snapshot and the last retrieval outcome.
 *
 * Nothing here mutates the memory files; a status page must never repair or rewrite data
 * as a side effect of looking at it.
 */
internal data class MemoryStatusSnapshot(
    val extractionEnabled: Boolean,
    val modelId: String,
    val endpoint: String,
    val credentialSaved: Boolean,
    val queuedJobs: Int = 0,
    val runningJobs: Int = 0,
    val retryJobs: Int = 0,
    val failedJobs: Int = 0,
    val completedJobs: Int = 0,
    val queueUnreadable: Boolean = false,
    val lastQueueError: String? = null,
    val oldestPendingAgeMillis: Long? = null,
    val factsCurrent: Int = 0,
    val factsTotal: Int = 0,
    val factIssue: String? = null,
    val textRecords: Int = 0,
    val textIssue: String? = null,
    val vectorBytes: Long? = null,
    val vectorAgeMillis: Long? = null,
    val lastRetrieval: String? = null,
    val lastRetrievalAgeMillis: Long? = null,
    val sceneSummaryCount: Int = 0,
    val vectorIndexStale: Boolean = false,
    val consolidationCandidateGroups: Int = 0,
) {
    val configured: Boolean get() = modelId.isNotBlank() && endpoint.isNotBlank()
    val batchTotal: Int get() = queuedJobs + runningJobs + retryJobs + failedJobs + completedJobs
    val consolidationRecommended: Boolean get() = consolidationCandidateGroups > 0
}

internal object MemoryStatusReader {
    fun read(
        context: Context,
        scopeId: String,
        now: Long = System.currentTimeMillis(),
    ): MemoryStatusSnapshot {
        val preferences =
            context.getSharedPreferences(MemoryExtractionQueueWorker.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
        val credentialSaved =
            runCatching {
                val handle =
                    preferences.getString("memory_api_credential_handle", null)
                        ?.takeIf(String::isNotBlank) ?: return@runCatching false
                AndroidKeystoreMemoryCredentialStore(context).contains(handle)
            }.getOrDefault(false)

        val queue = readQueue(context, scopeId, now)
        val facts = readFacts(context, scopeId)
        val texts = readTexts(context, scopeId)
        val vector =
            File(
                context.filesDir,
                MemoryScopeFileNames.forScope(AtomicVectorSnapshotStore.DEFAULT_FILE_NAME, scopeId),
            )
        val delta = IncrementalVectorIndexPolicy.deltaFileFor(vector)
        val vectorExists = vector.isFile
        val deltaExists = delta.isFile
        val vectorMtimeInstant = if (vectorExists) readHighPrecisionMtime(vector) else null
        val deltaMtimeInstant = if (deltaExists) readHighPrecisionMtime(delta) else null
        val latestIndexInstant =
            when {
                vectorMtimeInstant != null && deltaMtimeInstant != null ->
                    if (deltaMtimeInstant.isAfter(vectorMtimeInstant)) deltaMtimeInstant else vectorMtimeInstant
                else -> vectorMtimeInstant ?: deltaMtimeInstant
            }
        val latestIndexMillis =
            latestIndexInstant?.toEpochMilli()
                ?: maxOf(
                    if (vectorExists) vector.lastModified() else 0L,
                    if (deltaExists) delta.lastModified() else 0L,
                )
        val totalVectorBytes =
            if (vectorExists || deltaExists) {
                (if (vectorExists) vector.length() else 0L) + (if (deltaExists) delta.length() else 0L)
            } else {
                null
            }
        val dirtyFlag =
            preferences.getBoolean("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_PREFIX}$scopeId", false)
        val dirtyAt =
            preferences.getLong("${MemoryExtractionQueueWorker.PREF_VECTOR_DIRTY_AT_PREFIX}$scopeId", 0L)
        // Use NIO BasicFileAttributes nanosecond mtime instead of File.lastModified() (which
        // truncates milliseconds to 000 on Linux/Android JVMs, JDK-8177809) so same-second
        // rebuilds are never misreported as stale.
        val vectorStale =
            (vectorExists || deltaExists) && dirtyFlag && (
                dirtyAt <= 0L ||
                    (latestIndexInstant != null && latestIndexInstant.isBefore(Instant.ofEpochMilli(dirtyAt))) ||
                    (latestIndexInstant == null && latestIndexMillis < dirtyAt)
            )

        return MemoryStatusSnapshot(
            extractionEnabled = preferences.getBoolean("memory_extraction_enabled", true),
            modelId = preferences.getString("memory_model_id", "").orEmpty().trim(),
            endpoint =
                preferences.getString(
                    "memory_api_base_url",
                    MemoryExtractionQueueWorker.DEFAULT_MEMORY_API_BASE_URL,
                ).orEmpty().trim(),
            credentialSaved = credentialSaved,
            queuedJobs = queue.queued,
            runningJobs = queue.running,
            retryJobs = queue.retry,
            failedJobs = queue.failed,
            completedJobs = queue.completed,
            queueUnreadable = queue.unreadable,
            lastQueueError = queue.lastError,
            oldestPendingAgeMillis = queue.oldestPendingAgeMillis,
            factsCurrent = facts.current,
            factsTotal = facts.total,
            factIssue = facts.issue,
            textRecords = texts.count,
            textIssue = texts.issue,
            vectorBytes = totalVectorBytes,
            vectorAgeMillis = totalVectorBytes?.let { age(latestIndexMillis, now) },
            lastRetrieval = preferences.getString("memory_last_status_$scopeId", null),
            lastRetrievalAgeMillis =
                preferences.getLong("memory_last_status_at_$scopeId", 0L)
                    .takeIf { it > 0L }?.let { age(it, now) },
            sceneSummaryCount = texts.sceneSummaries,
            vectorIndexStale = vectorStale,
            consolidationCandidateGroups = facts.consolidationGroups,
        )
    }

    private fun readHighPrecisionMtime(file: File): Instant? =
        runCatching {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                .lastModifiedTime()
                .toInstant()
        }.getOrNull()

    private data class QueueCounts(
        val queued: Int = 0,
        val running: Int = 0,
        val retry: Int = 0,
        val failed: Int = 0,
        val completed: Int = 0,
        val unreadable: Boolean = false,
        val lastError: String? = null,
        val oldestPendingAgeMillis: Long? = null,
    )

    private fun readQueue(
        context: Context,
        scopeId: String,
        now: Long,
    ): QueueCounts =
        runCatching {
            val jobs =
                MemoryExtractionJobRepository(
                    MemoryExtractionJobStore(context.applicationContext),
                ).list().filter { it.conversationId == scopeId }
            var queued = 0
            var running = 0
            var retry = 0
            var failed = 0
            var completed = 0
            var oldest: Long? = null
            jobs.forEach { job ->
                when (job.state) {
                    MemoryExtractionJob.State.PENDING -> queued++
                    MemoryExtractionJob.State.RUNNING -> running++
                    MemoryExtractionJob.State.RETRY_WAIT -> retry++
                    MemoryExtractionJob.State.PERMANENT_FAILURE -> failed++
                    MemoryExtractionJob.State.COMPLETED -> completed++
                }
                if (job.state == MemoryExtractionJob.State.PENDING ||
                    job.state == MemoryExtractionJob.State.RETRY_WAIT
                ) {
                    val pending = age(job.createdAtEpochMillis, now)
                    if (pending != null && (oldest == null || pending > oldest)) oldest = pending
                }
            }
            val lastError =
                jobs
                    .filter {
                        it.lastSafeError != null &&
                            it.state != MemoryExtractionJob.State.COMPLETED
                    }
                    .maxWithOrNull(
                        compareBy<MemoryExtractionJob> { it.createdAtEpochMillis }
                            .thenBy { it.attemptCount }
                            .thenBy { it.id },
                    )?.lastSafeError
            QueueCounts(queued, running, retry, failed, completed, false, lastError, oldest)
        }.getOrElse {
            QueueCounts(unreadable = true, lastError = it.javaClass.simpleName)
        }

    private data class FactCounts(
        val current: Int = 0,
        val total: Int = 0,
        val issue: String? = null,
        val consolidationGroups: Int = 0,
    )

    private fun readFacts(
        context: Context,
        scopeId: String,
    ): FactCounts =
        runCatching {
            val store =
                AtomicTemporalFactStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(AtomicTemporalFactStore.DEFAULT_FILE_NAME, scopeId),
                )
            when (val loaded = store.load()) {
                TemporalFactLoadResult.Missing -> FactCounts()
                is TemporalFactLoadResult.Corrupt -> FactCounts(issue = "文件校验失败，已保留未覆盖")
                is TemporalFactLoadResult.Loaded -> {
                    val scopeFacts = loaded.facts.filter { it.conversationId == scopeId }
                    val overrides =
                        runCatching {
                            val overrideStore =
                                AtomicMemoryOverrideStore(
                                    context.applicationContext,
                                    MemoryScopeFileNames.forScope(AtomicMemoryOverrideStore.DEFAULT_FILE_NAME, scopeId),
                                )
                            (overrideStore.load() as? MemoryOverrideLoadResult.Loaded)?.overrides.orEmpty()
                                .filter { it.scopeId == scopeId }
                        }.getOrDefault(emptyList())
                    val consolidationGroups =
                        runCatching {
                            MemoryFactConsolidator
                                .analyze(EffectiveMemoryResolver.resolve(scopeFacts, overrides))
                                .candidates
                                .size
                        }.getOrDefault(0)
                    FactCounts(
                        current = loaded.facts.count { it.isCurrent },
                        total = loaded.facts.size,
                        consolidationGroups = consolidationGroups,
                    )
                }
            }
        }.getOrElse { FactCounts(issue = it.javaClass.simpleName) }

    private data class TextCounts(
        val count: Int = 0,
        val sceneSummaries: Int = 0,
        val issue: String? = null,
    )

    private fun readTexts(
        context: Context,
        scopeId: String,
    ): TextCounts =
        runCatching {
            val store =
                AtomicMemoryTextStore(
                    context.applicationContext,
                    MemoryScopeFileNames.forScope(AtomicMemoryTextStore.DEFAULT_FILE_NAME, scopeId),
                )
            when (val loaded = store.load()) {
                MemoryTextLoadResult.Missing -> TextCounts()
                is MemoryTextLoadResult.Corrupt -> TextCounts(issue = "文件校验失败，已保留未覆盖")
                is MemoryTextLoadResult.Loaded ->
                    TextCounts(
                        count = loaded.records.size,
                        sceneSummaries = loaded.records.count { it.id.startsWith(SCENE_PREFIX) },
                    )
            }
        }.getOrElse { TextCounts(issue = it.javaClass.simpleName) }

    private fun age(
        then: Long,
        now: Long,
    ): Long? = if (then <= 0L || then > now) null else now - then

    private const val SCENE_PREFIX = "scene:"
}

internal object MemoryStatusFormat {
    /** Endpoint hosts are enough to identify a provider; never show key material or paths. */
    fun endpointLabel(raw: String): String {
        val value = raw.trim()
        val host = runCatching { URI(value).host }.getOrNull()
        return when {
            value.isEmpty() -> ""
            !host.isNullOrBlank() -> host.lowercase(Locale.ROOT)
            else -> "地址格式无效"
        }
    }

    fun age(millis: Long?): String =
        when {
            millis == null -> "从未"
            millis < MINUTE_MS -> "刚刚"
            millis < HOUR_MS -> "${millis / MINUTE_MS} 分钟前"
            millis < DAY_MS -> "${millis / HOUR_MS} 小时前"
            else -> "${millis / DAY_MS} 天前"
        }

    fun bytes(value: Long?): String =
        when {
            value == null -> "未生成"
            value < KIB -> "$value B"
            value < MIB -> "%.1f KiB".format(value.toDouble() / KIB)
            else -> "%.1f MiB".format(value.toDouble() / MIB)
        }

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS
    private const val DAY_MS = 24 * HOUR_MS
    private const val KIB = 1024.0
    private const val MIB = 1024.0 * 1024.0
}

/**
 * Turns the raw counters into the single sentence a user needs, in the order that actually
 * blocks them. Everything here is derived from persisted state, never from a guess.
 */
internal object MemoryStatusDiagnosis {
    @Suppress("CyclomaticComplexMethod")
    fun hint(snapshot: MemoryStatusSnapshot): String =
        when {
            !snapshot.extractionEnabled -> "记忆抽取已关闭，不会再写入新记忆。"
            !snapshot.configured -> "未配置记忆模型或接口地址，请先完善记忆设置。"
            !snapshot.credentialSaved && !EndpointPolicy.isLoopbackHttp(snapshot.endpoint) ->
                "未保存记忆 API Key，抽取任务不会入队。"
            snapshot.queueUnreadable -> "抽取队列读取失败，原始队列已保留。"
            snapshot.failedJobs > 0 -> failedJobsHint(snapshot)
            snapshot.factIssue != null -> "事实库读取异常：${snapshot.factIssue}。"
            snapshot.textIssue != null -> "记忆文本读取异常：${snapshot.textIssue}。"
            snapshot.queuedJobs + snapshot.runningJobs + snapshot.retryJobs > 0 ->
                "抽取任务进行中：待处理 ${snapshot.queuedJobs}、重试 ${snapshot.retryJobs}、执行中 ${snapshot.runningJobs}。"
            snapshot.factsTotal == 0 -> "还没有任何记忆事实：继续聊天，抽取成功后这里会出现条目。"
            snapshot.vectorBytes == null -> "事实已写入但向量索引未生成，记忆注入需等待索引就绪。"
            snapshot.vectorIndexStale -> "已有新记忆入库，向量索引待增量刷新（刷新前仍可通过关键词命中）。"
            snapshot.consolidationRecommended ->
                "已有 ${snapshot.factsCurrent} 条活跃记忆，其中 ${snapshot.consolidationCandidateGroups} 组条目较零散，建议执行一次深度整理。"
            else -> snapshot.lastRetrieval ?: "已有记忆文件；尚无本会话检索记录，暂不能确认链路正常。"
        }

    private fun failedJobsHint(snapshot: MemoryStatusSnapshot): String =
        if (snapshot.factsCurrent > 0) {
            "有 ${snapshot.failedJobs} 条抽取批次失败；已保存的 ${snapshot.factsCurrent} 条记忆仍可用，可重试失败批次。"
        } else {
            "有 ${snapshot.failedJobs} 条抽取任务永久失败，请检查接口配置与任务状态。"
        }
}
