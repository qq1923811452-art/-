@file:Suppress(
    "MagicNumber",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.memory

import com.mistbell.tavern.v3.core.memory.RetrievalIntentGate

internal data class EraSceneAnchor(
    val place: String,
    val date: String,
    val clock: String,
    val intimate: Boolean,
    val primarySpeaker: String,
) {
    /** 判断是否发生实质性场景切换（换地点 / 跨日 / 日常↔幽会 / 换主要互动角色）。 */
    fun hasSceneTransitionTo(next: EraSceneAnchor): Boolean {
        val placeChanged = place.isNotBlank() && next.place.isNotBlank() && place != next.place
        val dateChanged = date.isNotBlank() && next.date.isNotBlank() && date != next.date
        val modeChanged = intimate != next.intimate
        val speakerChanged =
            primarySpeaker.isNotBlank() &&
                next.primarySpeaker.isNotBlank() &&
                primarySpeaker != next.primarySpeaker
        return placeChanged || dateChanged || modeChanged || speakerChanged
    }
}

internal data class EraConsolidatedEpisode(
    val id: String,
    val summaryText: String,
    val sceneAnchor: EraSceneAnchor,
    val entryCount: Int,
    val totalChars: Int,
)

/**
 * EraTW 专属「字数 + 场景切点」双门控情景记忆归并器：
 * - 彻底摒弃"固定每 3 轮切分"的旧策略，解决 Era 单次回复字数少导致的碎片化记忆污染；
 * - 将同一场景内的零碎短对话 + 玩家关键舞台操作合并凝练为 1 条高信息密度情景块后再落盘；
 * - 触发条件：
 *   1. 场景切点（换地点/跨日/模式切换/换主对象）且当前缓冲累计正文 >= 100 字；
 *   2. 同场景持续聊天累计有效字符 >= 520 字，或达到 8 轮且 >= 260 字；
 *   3. 退出/切换分支强制刷盘且累计 >= 80 字。
 */
internal class EraMemoryConsolidator {
    private data class BufferedTurn(
        val turnId: String,
        val playerText: String,
        val speakerName: String,
        val replyText: String,
        val stageActions: List<String>,
    )

    private var activeAnchor: EraSceneAnchor? = null
    private val buffer = ArrayList<BufferedTurn>(16)
    private var accumulatedChars = 0

    @Synchronized
    fun onTurnCompleted(
        turnId: String,
        anchor: EraSceneAnchor,
        playerText: String,
        speakerName: String,
        replyText: String,
        recentStageActions: List<String>,
    ): List<EraConsolidatedEpisode> {
        val emitted = ArrayList<EraConsolidatedEpisode>(2)
        val prevAnchor = activeAnchor

        // 1. 若发生场景切点，先把上一个场景的缓冲归并封存
        if (prevAnchor != null && prevAnchor.hasSceneTransitionTo(anchor)) {
            if (accumulatedChars >= MIN_TRANSITION_FLUSH_CHARS && buffer.isNotEmpty()) {
                buildEpisodeLocked(prevAnchor)?.let(emitted::add)
            }
            resetBufferLocked()
        }

        if (activeAnchor == null) {
            activeAnchor = anchor
        } else {
            activeAnchor =
                activeAnchor!!.copy(
                    clock = anchor.clock.ifBlank { activeAnchor!!.clock },
                    place = anchor.place.ifBlank { activeAnchor!!.place },
                    date = anchor.date.ifBlank { activeAnchor!!.date },
                )
        }

        val cleanUser = normalizeInline(playerText)
        val cleanReply = normalizeInline(replyText)
        val informativeUser = cleanUser.isNotEmpty() && RetrievalIntentGate.shouldTriggerRetrieval(cleanUser)
        val effectiveLen = (if (informativeUser) cleanUser.length else 0) + cleanReply.length
        if (effectiveLen >= MIN_SINGLE_TURN_CHARS || recentStageActions.isNotEmpty()) {
            buffer +=
                BufferedTurn(
                    turnId = turnId,
                    playerText = cleanUser,
                    speakerName = speakerName.trim().ifEmpty { "角色" },
                    replyText = cleanReply,
                    stageActions = recentStageActions.takeLast(3),
                )
            accumulatedChars += effectiveLen
        }

        // 2. 达到信息量门槛，归并封存为 1 条高密度情景记忆
        val hitCharGate = accumulatedChars >= CONSOLIDATE_CHAR_THRESHOLD
        val hitCountGate = buffer.size >= CONSOLIDATE_TURN_CAP && accumulatedChars >= CONSOLIDATE_MIN_CHARS_WITH_CAP
        if (hitCharGate || hitCountGate) {
            val currentAnchor = activeAnchor ?: anchor
            buildEpisodeLocked(currentAnchor)?.let(emitted::add)
            resetBufferLocked()
        }

        return emitted
    }

    /** 切换分支或离开舞台时刷盘，保留足够信息量的尾段情景。 */
    @Synchronized
    fun flushIfWorthSaving(): EraConsolidatedEpisode? {
        val anchor = activeAnchor ?: return null
        if (buffer.isEmpty() || accumulatedChars < MIN_EXIT_FLUSH_CHARS) {
            resetBufferLocked()
            return null
        }
        val episode = buildEpisodeLocked(anchor)
        resetBufferLocked()
        return episode
    }

    @Synchronized
    fun clear() {
        resetBufferLocked()
    }

    @Synchronized
    fun bufferedCharCount(): Int = accumulatedChars

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LoopWithTooManyJumpStatements")
    private fun buildEpisodeLocked(anchor: EraSceneAnchor): EraConsolidatedEpisode? {
        if (buffer.isEmpty()) return null
        val speakers = buffer.map { it.speakerName }.distinct().joinToString("、")
        val actions =
            buffer
                .flatMap { it.stageActions }
                .mapNotNull { extractActionTag(it) }
                .distinct()
                .take(4)
        val whenText =
            listOf(anchor.date, anchor.clock)
                .filter(String::isNotBlank)
                .joinToString(" ")
                .takeIf(String::isNotBlank)
        val header =
            listOfNotNull(
                whenText,
                anchor.place.takeIf(String::isNotBlank),
                if (anchor.intimate) "亲密幽会" else "日常",
                speakers.takeIf(String::isNotBlank)?.let { "角色:$it" },
            ).joinToString(" · ")

        val highlights = ArrayList<String>(buffer.size)
        var remain = MAX_EPISODE_BODY_CHARS
        // 优先挑出较长且有信息量的回合，去水压缩
        val pickedTurns =
            if (buffer.size <= 4) {
                buffer
            } else {
                listOf(buffer.first()) + buffer.drop(1).takeLast(3)
            }
        for (turn in pickedTurns) {
            if (remain <= 24) break
            val uPart =
                turn.playerText
                    .takeIf { it.length >= 3 && RetrievalIntentGate.shouldTriggerRetrieval(it) }
                    ?.take(44)
            val aPart = turn.replyText.take(78)
            val line =
                when {
                    uPart != null && aPart.isNotEmpty() -> "你:$uPart → ${turn.speakerName}:$aPart"
                    aPart.isNotEmpty() -> "${turn.speakerName}:$aPart"
                    uPart != null -> "你:$uPart"
                    else -> continue
                }
            highlights += line
            remain -= line.length + 3
        }
        if (highlights.isEmpty() && actions.isEmpty()) return null

        val summary =
            buildString {
                if (header.isNotEmpty()) append("[$header] ")
                if (actions.isNotEmpty()) {
                    append("互动:").append(actions.joinToString("、")).append(" | ")
                }
                append(highlights.joinToString("；"))
            }.take(MAX_EPISODE_TOTAL_CHARS)

        val id = "era-scene:${buffer.last().turnId}"
        return EraConsolidatedEpisode(
            id = id,
            summaryText = summary,
            sceneAnchor = anchor,
            entryCount = buffer.size,
            totalChars = accumulatedChars,
        )
    }

    private fun extractActionTag(rawLog: String): String? {
        val m = ACTION_BRACKET_REGEX.find(rawLog)
        return m?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 14 }
    }

    private fun resetBufferLocked() {
        buffer.clear()
        accumulatedChars = 0
        activeAnchor = null
    }

    private fun normalizeInline(raw: String): String = raw.trim().replace(WHITESPACE_REGEX, " ")

    private companion object {
        const val CONSOLIDATE_CHAR_THRESHOLD = 520
        const val CONSOLIDATE_TURN_CAP = 8
        const val CONSOLIDATE_MIN_CHARS_WITH_CAP = 260
        const val MIN_TRANSITION_FLUSH_CHARS = 100
        const val MIN_EXIT_FLUSH_CHARS = 80
        const val MIN_SINGLE_TURN_CHARS = 12
        const val MAX_EPISODE_BODY_CHARS = 280
        const val MAX_EPISODE_TOTAL_CHARS = 380
        val WHITESPACE_REGEX = Regex("\\s+")
        val ACTION_BRACKET_REGEX = Regex("""【([^】]{1,16})】""")
    }
}
