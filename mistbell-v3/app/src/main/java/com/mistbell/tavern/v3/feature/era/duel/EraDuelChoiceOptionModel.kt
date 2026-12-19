@file:Suppress("MagicNumber", "CyclomaticComplexMethod", "ReturnCount")

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 决斗性能打点快照（默认关闭，开启后记录关键阶段耗时便于真机对比）。
 */
internal data class DuelPerfMetricSnapshot(
    val count: Long,
    val totalMicros: Long,
    val maxMicros: Long,
) {
    val avgMicros: Long get() = if (count > 0L) totalMicros / count else 0L
}

internal object EraDuelPerfMetrics {
    /** 默认关闭，不影响正常行为；真机排查时可通过调试开关置 true。 */
    @Volatile
    var enabled: Boolean = false

    private class Accumulator {
        val count = AtomicLong(0L)
        val totalMicros = AtomicLong(0L)
        val maxMicros = AtomicLong(0L)

        fun record(micros: Long) {
            count.incrementAndGet()
            totalMicros.addAndGet(micros)
            var prev = maxMicros.get()
            while (micros > prev && !maxMicros.compareAndSet(prev, micros)) {
                prev = maxMicros.get()
            }
        }
    }

    private val metrics = ConcurrentHashMap<String, Accumulator>()

    inline fun <T> measure(
        name: String,
        block: () -> T,
    ): T {
        if (!enabled) return block()
        val t0 = System.nanoTime()
        return try {
            block()
        } finally {
            val elapsedUs = ((System.nanoTime() - t0) / 1_000L).coerceAtLeast(0L)
            record(name, elapsedUs)
        }
    }

    fun record(
        name: String,
        micros: Long,
    ) {
        if (!enabled) return
        metrics.computeIfAbsent(name) { Accumulator() }.record(micros)
    }

    fun snapshot(): Map<String, DuelPerfMetricSnapshot> =
        metrics.mapValues { (_, acc) ->
            DuelPerfMetricSnapshot(
                count = acc.count.get(),
                totalMicros = acc.totalMicros.get(),
                maxMicros = acc.maxMicros.get(),
            )
        }

    fun reset() {
        metrics.clear()
    }
}

/** 选卡 / 战斗指令弹窗的卡片式选项模型（含卡图 ID、清洗卡名、区域标签与效果摘要）。 */
internal data class DuelChoiceCardOption(
    val button: TurnButtonItem,
    val cardId: Int,
    val artId: Int,
    val altArt: Int,
    val displayTitle: String,
    val effectSummary: String?,
    val zoneTag: String?,
    val code: String,
) {
    val hasCardArt: Boolean get() = artId > 0 || cardId > 0
}

/**
 * 选卡 / 战斗指令选项解析、去重与卡图元数据匹配器（纯 JVM 逻辑，可单测）：
 * 1. 优先读取 `@DUEL|CHOICE_OPT|code|cardId|zone` 与 `@DUEL|CHAIN_OPT|code|cardId|zone` 协议元数据；
 * 2. 无协议元数据时按当前盘面快照（场上怪兽 / 魔陷 / 手卡墓地列表）卡名与编号反查 `cardId`/`artId`；
 * 3. 拆分区域标签与效果摘要，并过滤重复指令与空诱发标题噪声。
 */
internal object EraDuelChoiceOptionResolver {
    private val ZONE_PREFIX_REGEX =
        Regex("""^[\s\[【(（]*(场上|魔陷|手卡|墓地|除外|额外卡组|额外|卡组|待机)[\]】)）\s:：\-]*""")

    private val EMBEDDED_ID_REGEX = Regex("""(?:ID|No\.?)\s*[:：#]?\s*(\d{3,7})""", RegexOption.IGNORE_CASE)

    private val TRIGGER_HEADER_NOISE_REGEX =
        Regex("""^[—─━\s【\[]*(?:确认召唤诱发效果|确认诱发效果|召唤诱发效果确认|诱发效果确认)[】\]—─━\s]*$""")

    private val SUMMARY_SPLIT_REGEX = Regex("""\s*(?:—|－| - |：|:)\s*""")

    fun isNoiseTriggerHeader(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return TRIGGER_HEADER_NOISE_REGEX.matches(trimmed)
    }

    /** 对按钮列表按 `(code, normalizedLabel)` 稳定去重，防止同一诱发效果重复入队。 */
    fun deduplicateButtons(buttons: List<TurnButtonItem>): List<TurnButtonItem> {
        if (buttons.size <= 1) return buttons
        val seen = HashSet<String>(buttons.size)
        val out = ArrayList<TurnButtonItem>(buttons.size)
        for (btn in buttons) {
            val code = btn.button.value.trim()
            val normLabel = normalizeButtonLabel(btn.label)
            val key = "$code\u0000$normLabel"
            if (seen.add(key)) {
                out += btn
            }
        }
        return out
    }

    /** 从当前回合输出提取 `@DUEL|CHOICE_OPT|` 与 `@DUEL|CHAIN_OPT|` 卡图映射。 */
    fun parseChoiceOptionMeta(lines: List<TurnDisplayLine>): Map<String, Pair<Int, String>> {
        if (lines.isEmpty()) return emptyMap()
        val map = HashMap<String, Pair<Int, String>>()
        for (line in lines) {
            val raw = line.entries.joinToString("") { e -> e.segments.joinToString("") { it.text } }.trim()
            parseSingleOptionMeta(raw)?.let { (code, meta) -> map[code] = meta }
        }
        return map
    }

    private fun parseSingleOptionMeta(raw: String): Pair<String, Pair<Int, String>>? {
        val prefix =
            when {
                raw.startsWith("@DUEL|CHOICE_OPT|") -> "@DUEL|CHOICE_OPT|"
                raw.startsWith("@DUEL|CHAIN_OPT|") -> "@DUEL|CHAIN_OPT|"
                else -> return null
            }
        val p = raw.removePrefix(prefix).split('|', limit = 3)
        if (p.size < 2) return null
        val code = p[0].trim()
        val cid = p[1].trim().toIntOrNull() ?: 0
        if (code.isEmpty() || cid <= 0) return null
        val zone = p.getOrNull(2)?.trim().orEmpty()
        return code to (cid to zone)
    }

    /** 将弹窗按钮列表解析为带卡图与摘要的卡片式选项列表。 */
    fun resolveChoiceOptions(
        items: List<TurnButtonItem>,
        protocolMeta: Map<String, Pair<Int, String>>,
        snapshot: EraDuelSnapshot?,
    ): List<DuelChoiceCardOption> =
        EraDuelPerfMetrics.measure("resolveChoiceOptions") {
            if (items.isEmpty()) return@measure emptyList()
            val snapshotCards = buildSnapshotCardIndex(snapshot)
            val deduped = deduplicateButtons(items)
            deduped.map { btn ->
                resolveSingleOption(btn, protocolMeta, snapshotCards)
            }
        }

    private data class SnapshotCardRef(
        val cardId: Int,
        val artId: Int,
        val altArt: Int,
        val name: String,
        val zoneTag: String,
    )

    private fun buildSnapshotCardIndex(snapshot: EraDuelSnapshot?): List<SnapshotCardRef> {
        if (snapshot == null) return emptyList()
        val list = ArrayList<SnapshotCardRef>(24)
        snapshot.selfMonsters.forEach { m ->
            if (!m.isEmpty && m.cardId > 0 && m.name.isNotBlank()) {
                list += SnapshotCardRef(m.cardId, m.artId.takeIf { it > 0 } ?: m.cardId, m.altArt, m.name, "己方场上")
            }
        }
        snapshot.oppMonsters.forEach { m ->
            if (!m.isEmpty && m.cardId > 0 && m.name.isNotBlank()) {
                list += SnapshotCardRef(m.cardId, m.artId.takeIf { it > 0 } ?: m.cardId, m.altArt, m.name, "对方场上")
            }
        }
        snapshot.selfSpellTraps.forEach { s ->
            if (!s.isEmpty && s.cardId > 0 && s.name.isNotBlank()) {
                list += SnapshotCardRef(s.cardId, s.artId.takeIf { it > 0 } ?: s.cardId, s.altArt, s.name, "己方魔陷")
            }
        }
        snapshot.oppSpellTraps.forEach { s ->
            if (!s.isEmpty && s.cardId > 0 && s.name.isNotBlank()) {
                list += SnapshotCardRef(s.cardId, s.artId.takeIf { it > 0 } ?: s.cardId, s.altArt, s.name, "对方魔陷")
            }
        }
        val pileZone =
            when (snapshot.bottomTab) {
                0 -> "手卡"
                1 -> "墓地"
                2 -> "除外"
                else -> "额外"
            }
        snapshot.bottomCards.forEach { c ->
            if (c.cardId > 0 && c.name.isNotBlank()) {
                list += SnapshotCardRef(c.cardId, c.artId.takeIf { it > 0 } ?: c.cardId, c.altArt, c.name, pileZone)
            }
        }
        return list
    }

    private fun resolveSingleOption(
        btn: TurnButtonItem,
        protocolMeta: Map<String, Pair<Int, String>>,
        snapshotCards: List<SnapshotCardRef>,
    ): DuelChoiceCardOption {
        val code = btn.button.value.trim()
        val rawLabel = btn.label.trim()
        val meta = protocolMeta[code]

        val zoneMatch = ZONE_PREFIX_REGEX.find(rawLabel)
        val labelZone = zoneMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val stripped =
            if (zoneMatch != null) {
                rawLabel.substring(zoneMatch.range.last + 1).trim().ifEmpty { rawLabel }
            } else {
                rawLabel
            }

        val (titlePart, summaryPart) = splitTitleAndSummary(stripped)

        var cardId = meta?.first ?: 0
        var artId = cardId
        var altArt = 0
        var zoneTag = meta?.second?.takeIf { it.isNotBlank() } ?: labelZone

        if (cardId <= 0) {
            val byName =
                snapshotCards.firstOrNull { ref ->
                    ref.name.length >= 2 &&
                        (titlePart.contains(ref.name) || ref.name.contains(titlePart) && titlePart.length >= 3)
                }
            if (byName != null) {
                cardId = byName.cardId
                artId = byName.artId
                altArt = byName.altArt
                if (zoneTag.isNullOrBlank()) zoneTag = byName.zoneTag
            }
        }

        if (cardId <= 0) {
            val embedded = EMBEDDED_ID_REGEX.find(rawLabel)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (embedded != null && embedded > 0) {
                cardId = embedded
                artId = embedded
            }
        }

        return DuelChoiceCardOption(
            button = btn,
            cardId = cardId,
            artId = artId,
            altArt = altArt,
            displayTitle = titlePart.ifEmpty { rawLabel },
            effectSummary = summaryPart?.takeIf { it.isNotBlank() },
            zoneTag = zoneTag?.takeIf { it.isNotBlank() },
            code = code,
        )
    }

    private fun splitTitleAndSummary(text: String): Pair<String, String?> {
        val cleaned =
            text.trim()
                .removeSurrounding("[", "]")
                .removeSurrounding("【", "】")
                .trim()
        val parts = SUMMARY_SPLIT_REGEX.split(cleaned, limit = 2)
        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
            return parts[0].trim() to parts[1].trim()
        }
        return cleaned to null
    }

    private fun normalizeButtonLabel(label: String): String = label.trim().replace(Regex("""\s+"""), " ")
}
