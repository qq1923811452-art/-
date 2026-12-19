@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine

internal enum class DuelChainPhase {
    BUILDING,
    RESOLVING,
}

internal enum class DuelChainZone {
    MONSTER,
    SPELL_TRAP,
    HAND,
    GRAVEYARD,
    DECK,
    EXTRA,
    BANISH,
    CREST_OR_OTHER,
    ;

    val shortLabel: String
        get() =
            when (this) {
                MONSTER -> "场上"
                SPELL_TRAP -> "魔陷"
                HAND -> "手卡"
                GRAVEYARD -> "墓地"
                DECK -> "卡组"
                EXTRA -> "额外"
                BANISH -> "除外"
                CREST_OR_OTHER -> "效果"
            }

    companion object {
        fun fromErbZone(raw: String): DuelChainZone =
            when (raw.trim()) {
                "场上" -> MONSTER
                "魔陷" -> SPELL_TRAP
                "手卡" -> HAND
                "墓地" -> GRAVEYARD
                "卡组" -> DECK
                "额外卡组" -> EXTRA
                "除外" -> BANISH
                else -> CREST_OR_OTHER
            }
    }
}

internal enum class DuelChainLinkStatus {
    WAITING,
    RESOLVING_NOW,
    RESOLVED,
    NEGATED,
}

internal data class DuelChainLinkItem(
    val linkNo: Int,
    val isSelf: Boolean,
    val zone: DuelChainZone,
    val slot: Int,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val negated: Boolean,
    val name: String,
    val status: DuelChainLinkStatus,
) {
    val inspectButtonCode: String get() = (8000 + (linkNo - 1)).toString()
}

internal data class DuelChainOptionCard(
    val button: TurnButtonItem,
    val cardId: Int,
    val zone: DuelChainZone,
)

internal data class DuelChainSnapshot(
    val uid: Long,
    val phase: DuelChainPhase,
    val resolvingLink: Int,
    val waitingPrompt: Boolean,
    val chainSettingMode: Int,
    val links: List<DuelChainLinkItem>,
) {
    val focusLink: DuelChainLinkItem?
        get() =
            if (phase == DuelChainPhase.RESOLVING && resolvingLink > 0) {
                links.firstOrNull { it.linkNo == resolvingLink }
            } else {
                links.lastOrNull()
            }

    val chainSettingLabel: String
        get() =
            when (chainSettingMode) {
                0 -> "ON"
                1 -> "AT"
                else -> "OFF"
            }
}

internal data class DuelChainPromptState(
    val chain: DuelChainSnapshot,
    val optionCards: List<DuelChainOptionCard>,
    val confirmButton: TurnButtonItem?,
    val toggleSettingButton: TurnButtonItem?,
)

/**
 * 解析 `11.チェーン関連.ERB` 补丁发出的 `@DUEL|CHAIN_*` 协议行。
 */
internal object EraDuelChainParser {
    private const val SCAN_WINDOW = 260

    private fun lineText(line: TurnDisplayLine): String {
        return line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }
    }

    @Suppress("LongMethod")
    fun parseActiveChain(
        lines: List<TurnDisplayLine>,
        boardSnapshotUid: Long,
        boardSnapshotModeFlag: Int = 0,
    ): DuelChainSnapshot? =
        EraDuelPerfMetrics.measure("parseActiveChain") {
            parseActiveChainInternal(lines, boardSnapshotUid, boardSnapshotModeFlag)
        }

    @Suppress("LongMethod")
    private fun parseActiveChainInternal(
        lines: List<TurnDisplayLine>,
        boardSnapshotUid: Long,
        boardSnapshotModeFlag: Int,
    ): DuelChainSnapshot? {
        if (lines.isEmpty()) return null
        val minScan = (lines.size - SCAN_WINDOW).coerceAtLeast(0)
        var clearIdx = -1
        var beginIdx = -1
        for (i in lines.lastIndex downTo minScan) {
            val full = lineText(lines[i])
            if (!full.contains("@DUEL|CHAIN_")) continue
            val payload = full.substring(full.indexOf("@DUEL|CHAIN_")).trim()
            if (clearIdx < 0 && payload == "@DUEL|CHAIN_CLEAR") {
                clearIdx = i
                if (beginIdx < 0) return null
            } else if (payload.startsWith("@DUEL|CHAIN_BEGIN|")) {
                beginIdx = i
                break
            }
        }
        if (beginIdx < 0 || clearIdx > beginIdx) return null

        val beginLine = lines[beginIdx]
        if (clearIdx > beginIdx) return null
        // 仅真实交互主盘面（modeFlag == 0）才允许覆盖旧连锁；召唤同步帧（modeFlag == 1）保留光环
        if (boardSnapshotUid > beginLine.uid && boardSnapshotModeFlag == 0) {
            val hasPromptAfterBoard =
                lines.drop(beginIdx).any {
                    lineText(it).trimStart().startsWith("@DUEL|CHAIN_OPT|")
                }
            if (!hasPromptAfterBoard) return null
        }

        val beginFull = lineText(beginLine)
        val beginPayload = beginFull.substring(beginFull.indexOf("@DUEL|CHAIN_BEGIN|")).trim()
        val header = beginPayload.split('|')
        if (header.size < 6) return null
        val phase =
            if (header[2].equals("RESOLVE", ignoreCase = true)) {
                DuelChainPhase.RESOLVING
            } else {
                DuelChainPhase.BUILDING
            }
        val resolvingLink = header[3].toIntOrNull() ?: 0
        val waitingPrompt = header[4] == "1"
        val chainSetting = header[5].toIntOrNull() ?: 0

        val links = ArrayList<DuelChainLinkItem>(8)
        for (i in (beginIdx + 1) until lines.size) {
            val head = lines[i].entries.firstOrNull()?.segments?.firstOrNull()?.text ?: continue
            if (!head.startsWith("@DUEL|CHAIN_")) continue
            val raw = lineText(lines[i]).trim()
            if (raw == "@DUEL|CHAIN_END") break
            if (!raw.startsWith("@DUEL|CHAIN_LINK|")) continue
            val p = raw.split('|', limit = 11)
            if (p.size < 11) continue

            val linkNo = p[2].toIntOrNull() ?: continue
            val isSelf = p[3] == "S"
            val zone = DuelChainZone.fromErbZone(p[4])
            val slot = p[5].toIntOrNull() ?: 0
            val cardId = p[6].toIntOrNull() ?: 0
            val artId = p[7].toIntOrNull() ?: cardId
            val altArt = p[8].toIntOrNull() ?: 0
            val negated = p[9] == "1"
            val name = p[10].trim().ifEmpty { "#$cardId" }

            val status =
                when {
                    negated -> DuelChainLinkStatus.NEGATED
                    phase == DuelChainPhase.RESOLVING && resolvingLink > 0 ->
                        when {
                            linkNo == resolvingLink -> DuelChainLinkStatus.RESOLVING_NOW
                            linkNo > resolvingLink -> DuelChainLinkStatus.RESOLVED
                            else -> DuelChainLinkStatus.WAITING
                        }
                    else -> DuelChainLinkStatus.WAITING
                }

            links +=
                DuelChainLinkItem(
                    linkNo = linkNo,
                    isSelf = isSelf,
                    zone = zone,
                    slot = slot,
                    cardId = cardId,
                    artId = artId,
                    altArt = altArt,
                    negated = negated,
                    name = name,
                    status = status,
                )
        }

        if (links.isEmpty() && !waitingPrompt) return null
        return DuelChainSnapshot(
            uid = beginLine.uid,
            phase = phase,
            resolvingLink = resolvingLink,
            waitingPrompt = waitingPrompt,
            chainSettingMode = chainSetting,
            links = links.sortedBy { it.linkNo },
        )
    }

    @Suppress("LongMethod")
    fun tryBuildChainPrompt(
        turnSlice: List<TurnDisplayLine>,
        allButtons: List<TurnButtonItem>,
        activeChain: DuelChainSnapshot?,
    ): DuelChainPromptState? {
        if (allButtons.isEmpty()) return null
        val confirmBtn = allButtons.firstOrNull { it.button.value.trim() == "9999" }
        val settingBtn = allButtons.firstOrNull { it.button.value.trim() == "6666" }

        val isChainSettingBtn =
            settingBtn != null &&
                !settingBtn.label.contains("简易") &&
                (
                    settingBtn.label.contains("卡效") ||
                        settingBtn.label.contains("连锁") ||
                        settingBtn.label.contains("(ON)") ||
                        settingBtn.label.contains("(AT)") ||
                        settingBtn.label.contains("(OFF)")
                )
        val isChainConfirmBtn =
            confirmBtn != null &&
                !confirmBtn.label.contains("返回") &&
                (confirmBtn.label.contains("确定发动") || confirmBtn.label.contains("确定"))
        val hasChainOptProtocol =
            turnSlice.any { lineText(it).trimStart().startsWith("@DUEL|CHAIN_OPT|") }

        val isChainBinput =
            (activeChain?.waitingPrompt == true && confirmBtn != null) ||
                (isChainSettingBtn && isChainConfirmBtn) ||
                (hasChainOptProtocol && confirmBtn != null)
        if (!isChainBinput) return null

        val optMetaByCode = HashMap<String, Pair<Int, DuelChainZone>>()
        for (line in turnSlice) {
            val raw = lineText(line).trim()
            if (!raw.startsWith("@DUEL|CHAIN_OPT|")) continue
            val p = raw.split('|', limit = 5)
            if (p.size < 5) continue
            val code = p[2].trim()
            val cid = p[3].toIntOrNull() ?: 0
            val zone = DuelChainZone.fromErbZone(p[4])
            optMetaByCode[code] = cid to zone
        }

        val options = ArrayList<DuelChainOptionCard>()
        val seenOptKeys = HashSet<String>(allButtons.size)
        for (btn in allButtons) {
            val code = btn.button.value.trim()
            val num = code.toIntOrNull()
            if (code in setOf("9999", "6666", "7777") || (num != null && num in 8000..8999)) continue
            if (EraDuelChoiceOptionResolver.isNoiseTriggerHeader(btn.label)) continue
            val meta = optMetaByCode[code]
            val cardId = meta?.first ?: 0
            val dedupKey = "$code\u0000$cardId\u0000${btn.label.trim()}"
            if (!seenOptKeys.add(dedupKey)) continue
            options +=
                DuelChainOptionCard(
                    button = btn,
                    cardId = cardId,
                    zone = meta?.second ?: inferZoneFromChainCode(num),
                )
        }

        val effectiveChain =
            activeChain
                ?: DuelChainSnapshot(
                    uid = turnSlice.lastOrNull()?.uid ?: 0L,
                    phase = DuelChainPhase.BUILDING,
                    resolvingLink = 0,
                    waitingPrompt = true,
                    chainSettingMode = 0,
                    links = emptyList(),
                )

        return DuelChainPromptState(
            chain = effectiveChain,
            optionCards = options,
            confirmButton = confirmBtn,
            toggleSettingButton = settingBtn,
        )
    }

    private fun inferZoneFromChainCode(code: Int?): DuelChainZone {
        if (code == null) return DuelChainZone.CREST_OR_OTHER
        val base =
            when {
                code >= 3000 -> code - 3000
                code >= 2000 -> code - 2000
                else -> code
            }
        return when {
            base in 0..9 -> DuelChainZone.MONSTER
            base in 10..99 -> DuelChainZone.SPELL_TRAP
            base in 100..199 -> DuelChainZone.HAND
            base in 200..299 -> DuelChainZone.GRAVEYARD
            base in 300..399 -> DuelChainZone.DECK
            base in 400..499 -> DuelChainZone.EXTRA
            base in 500..599 -> DuelChainZone.BANISH
            else -> DuelChainZone.CREST_OR_OTHER
        }
    }
}
