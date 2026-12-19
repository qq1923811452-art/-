@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.memory

import android.content.Context
import com.mistbell.tavern.v3.core.storage.MemoryScopeId
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class EraBranchConfidence {
    ENGINE,
    OBSERVED,
}

internal data class EraSaveBranch(
    val id: String,
    val gameKey: String,
    val label: String,
    val saveSlot: Int? = null,
    val lastLoadNo: Long? = null,
    val openedAtMs: Long,
    val observedDate: String? = null,
    val observedClock: String? = null,
    val confidence: EraBranchConfidence = EraBranchConfidence.OBSERVED,
)

/**
 * Era 独立分支存储：仅写独立 SharedPreferences("mistbell-era-branches")，绝不触碰原版聊天设置。
 * 同一游戏按读档/重开事件切分分支，切换分支只换 scope，不删除旧分支文件。
 */
@Suppress("TooManyFunctions")
internal class EraBranchStore(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val prefs =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun activeOrCreate(
        gameKey: String,
        observedDate: String? = null,
        observedClock: String? = null,
    ): EraSaveBranch {
        val cleanKey = sanitizeKey(gameKey)
        active(cleanKey)?.let { return it }
        return open(
            gameKey = cleanKey,
            label = "主线",
            saveSlot = null,
            lastLoadNo = null,
            observedDate = observedDate,
            observedClock = observedClock,
            confidence = EraBranchConfidence.OBSERVED,
        )
    }

    @Synchronized
    fun active(gameKey: String): EraSaveBranch? {
        val cleanKey = sanitizeKey(gameKey)
        val activeId = prefs.getString(activeKey(cleanKey), null) ?: return null
        return list(cleanKey).firstOrNull { it.id == activeId }
    }

    @Synchronized
    fun list(gameKey: String): List<EraSaveBranch> {
        val cleanKey = sanitizeKey(gameKey)
        val raw = prefs.getString(listKey(cleanKey), null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                EraSaveBranch(
                    id = id,
                    gameKey = cleanKey,
                    label = o.optString("label").ifBlank { "分支" },
                    saveSlot = if (o.has("saveSlot") && !o.isNull("saveSlot")) o.optInt("saveSlot") else null,
                    lastLoadNo = if (o.has("lastLoadNo") && !o.isNull("lastLoadNo")) o.optLong("lastLoadNo") else null,
                    openedAtMs = o.optLong("openedAtMs", 0L),
                    observedDate = o.optString("observedDate").takeIf(String::isNotBlank),
                    observedClock = o.optString("observedClock").takeIf(String::isNotBlank),
                    confidence =
                        runCatching { EraBranchConfidence.valueOf(o.optString("confidence")) }
                            .getOrDefault(EraBranchConfidence.OBSERVED),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Suppress("LongParameterList")
    @Synchronized
    fun open(
        gameKey: String,
        label: String? = null,
        saveSlot: Int? = null,
        lastLoadNo: Long? = null,
        observedDate: String? = null,
        observedClock: String? = null,
        confidence: EraBranchConfidence = EraBranchConfidence.OBSERVED,
    ): EraSaveBranch {
        val cleanKey = sanitizeKey(gameKey)
        val now = clock()
        val existing = list(cleanKey)
        val finalLabel =
            label?.takeIf(String::isNotBlank)
                ?: when {
                    saveSlot != null -> "档位 #$saveSlot"
                    lastLoadNo != null && lastLoadNo >= 0L -> "档位 #$lastLoadNo"
                    else -> "主线"
                }
        val branch =
            EraSaveBranch(
                id = UUID.randomUUID().toString().take(BRANCH_ID_LEN),
                gameKey = cleanKey,
                label = finalLabel,
                saveSlot = saveSlot,
                lastLoadNo = lastLoadNo,
                openedAtMs = now,
                observedDate = observedDate,
                observedClock = observedClock,
                confidence = confidence,
            )
        val updated = (existing + branch).takeLast(MAX_BRANCHES_PER_GAME)
        persist(cleanKey, updated, branch.id)
        return branch
    }

    @Suppress("ReturnCount")
    @Synchronized
    fun updateObservedTimestamp(
        gameKey: String,
        date: String?,
        clockText: String?,
    ) {
        val cleanKey = sanitizeKey(gameKey)
        val current = active(cleanKey) ?: return
        if (date.isNullOrBlank() && clockText.isNullOrBlank()) return
        val updatedBranch =
            current.copy(
                observedDate = date ?: current.observedDate,
                observedClock = clockText ?: current.observedClock,
            )
        if (updatedBranch == current) return
        val all = list(cleanKey).map { if (it.id == current.id) updatedBranch else it }
        persist(cleanKey, all, current.id)
    }

    /** 存档（Save）时调用：仅将当前分支绑定/更新到对应档位号，绝不新建空白分支切走聊天记录。 */
    @Synchronized
    fun bindActiveToSaveSlot(
        gameKey: String,
        saveSlot: Int?,
        observedDate: String?,
        observedClock: String?,
    ): EraSaveBranch {
        val cleanKey = sanitizeKey(gameKey)
        val cur = activeOrCreate(cleanKey, observedDate, observedClock)
        if (saveSlot == null) return cur
        val updatedBranch =
            cur.copy(
                label = "档位 #$saveSlot",
                saveSlot = saveSlot,
                observedDate = observedDate ?: cur.observedDate,
                observedClock = observedClock ?: cur.observedClock,
            )
        val all = list(cleanKey).map { if (it.id == cur.id) updatedBranch else it }
        persist(cleanKey, all, cur.id)
        return updatedBranch
    }

    /** 读档（Load）时调用：优先复用该档位已绑定的分支，若无则绑定到当前分支，绝不无故刷空记录。 */
    @Synchronized
    fun resolveBranchForLoad(
        gameKey: String,
        saveSlot: Int?,
        observedDate: String?,
        observedClock: String?,
    ): EraSaveBranch {
        val cleanKey = sanitizeKey(gameKey)
        val existing = list(cleanKey)
        if (saveSlot != null) {
            val matched = existing.lastOrNull { it.saveSlot == saveSlot }
            if (matched != null) {
                val updated =
                    matched.copy(
                        label = "档位 #$saveSlot",
                        observedDate = observedDate ?: matched.observedDate,
                        observedClock = observedClock ?: matched.observedClock,
                    )
                val all = existing.map { if (it.id == matched.id) updated else it }
                persist(cleanKey, all, updated.id)
                return updated
            }
        }
        return bindActiveToSaveSlot(cleanKey, saveSlot, observedDate, observedClock)
    }

    private fun persist(
        cleanKey: String,
        branches: List<EraSaveBranch>,
        activeId: String,
    ) {
        val array = JSONArray()
        branches.forEach { b ->
            array.put(
                JSONObject()
                    .put("id", b.id)
                    .put("label", b.label)
                    .put("saveSlot", b.saveSlot)
                    .put("lastLoadNo", b.lastLoadNo)
                    .put("openedAtMs", b.openedAtMs)
                    .put("observedDate", b.observedDate.orEmpty())
                    .put("observedClock", b.observedClock.orEmpty())
                    .put("confidence", b.confidence.name),
            )
        }
        prefs.edit()
            .putString(listKey(cleanKey), array.toString())
            .putString(activeKey(cleanKey), activeId)
            .apply()
    }

    private fun sanitizeKey(raw: String): String {
        val stripped = raw.trim().replace(KEY_STRIP_REGEX, "_").takeLast(KEY_MAX_CHARS)
        return stripped.ifEmpty { "eratw" }
    }

    private fun listKey(cleanKey: String): String = "branches_$cleanKey"

    private fun activeKey(cleanKey: String): String = "active_$cleanKey"

    companion object {
        private const val PREFS_NAME = "mistbell-era-branches"
        private const val BRANCH_ID_LEN = 12
        private const val MAX_BRANCHES_PER_GAME = 32
        private const val KEY_MAX_CHARS = 48
        private val KEY_STRIP_REGEX = Regex("[^A-Za-z0-9._-]")
    }
}

/**
 * Era 专属物理隔离 Scope 映射：
 * - 独立聊天数据库 `mistbell-v3-era-chat.db`
 * - 独立记忆文件分区（带 `era:` 命名空间前缀，绝不与原版酒馆会话碰撞）
 */
internal object EraMemoryScope {
    const val ERA_CHAT_DATABASE_NAME = "mistbell-v3-era-chat.db"
    private const val GAME_KEY_MAX_CHARS = 48
    private const val NAME_MAX_CHARS = 24
    private val GAME_KEY_STRIP_REGEX = Regex("[^A-Za-z0-9._-]")

    fun gameKey(rawHint: String?): String =
        rawHint.orEmpty().trim().replace(GAME_KEY_STRIP_REGEX, "_").takeLast(GAME_KEY_MAX_CHARS).ifEmpty { "eratw" }

    fun roleId(
        gameKey: String,
        charaNo: Int?,
        fallbackName: String?,
    ): String {
        val cleanGame = gameKey(gameKey)
        val identity =
            when {
                charaNo != null && charaNo > 0 -> "chara:$charaNo"
                !fallbackName.isNullOrBlank() -> "name:${fallbackName.trim().take(NAME_MAX_CHARS)}"
                else -> "room:group"
            }
        return "era:$cleanGame:$identity"
    }

    fun groupConversationId(
        gameKey: String,
        branchId: String,
    ): String = "era:${gameKey(gameKey)}:branch:$branchId"

    fun slotSnapshotConversationId(
        gameKey: String,
        saveSlot: Int,
    ): String = "era:${gameKey(gameKey)}:slot:$saveSlot"

    fun branchMemoryScopeId(
        gameKey: String,
        branchId: String,
    ): String =
        MemoryScopeId.forRoleAndConversation(
            roleId = "era:${gameKey(gameKey)}:world",
            conversationId = groupConversationId(gameKey, branchId),
        )

    fun roleMemoryScopeId(
        gameKey: String,
        charaNo: Int?,
        fallbackName: String?,
    ): String = MemoryScopeId.forRole(roleId(gameKey, charaNo, fallbackName))
}
