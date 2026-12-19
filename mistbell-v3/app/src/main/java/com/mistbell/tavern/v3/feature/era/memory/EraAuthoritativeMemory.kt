package com.mistbell.tavern.v3.feature.era.memory

import com.mistbell.tavern.v3.core.memory.MemoryLogicalKey
import com.mistbell.tavern.v3.core.memory.MemoryProjection
import com.mistbell.tavern.v3.core.memory.RetrievedMemory
import com.mistbell.tavern.v3.feature.era.ui.EraHud

internal enum class EraFactAuthority {
    OBSERVED,
    ENGINE,
}

internal data class EraAuthoritativeFact(
    val subject: String,
    val predicate: String,
    val value: String,
    val authority: EraFactAuthority = EraFactAuthority.OBSERVED,
    val source: String = "hud",
) {
    val logicalKey: String
        get() = MemoryLogicalKey.of(subject, predicate)

    fun formatLine(): String = MemoryProjection.textFor(subject, predicate, value)
}

/**
 * 权威实时状态否决层：
 * 引擎/HUD 的当前实时真相（地点、时间、天气、同行者、好感、衣着、模式）拥有最高优先级，
 * 自动过滤检索结果中与实时状态同键的过时旧记忆，并将当前真相置顶，防止跨区或换装后穿帮。
 */
internal class EraAuthoritativeMemory(
    private val factsProvider: () -> List<EraAuthoritativeFact>,
) {
    fun currentFacts(): List<EraAuthoritativeFact> =
        factsProvider().filter {
            it.subject.isNotBlank() && it.predicate.isNotBlank() && it.value.isNotBlank()
        }

    fun filterConflicting(memories: List<RetrievedMemory>): List<RetrievedMemory> {
        val activeFacts = currentFacts()
        if (activeFacts.isEmpty() || memories.isEmpty()) return memories
        val vetoKeys = activeFacts.map { it.logicalKey }.toSet()
        val vetoPredicates =
            activeFacts.map { MemoryLogicalKey.normalize(it.predicate) }.toSet()

        return memories.filterNot { mem ->
            val parsedKey = extractLogicalKey(mem.text)
            if (parsedKey != null && parsedKey in vetoKeys) {
                true
            } else {
                isTransientStateStale(mem.text, vetoPredicates)
            }
        }
    }

    @Suppress("ReturnCount")
    private fun extractLogicalKey(text: String): String? {
        val colonIdx = text.indexOf(':').takeIf { it > 0 } ?: text.indexOf('：').takeIf { it > 0 } ?: return null
        val left = text.substring(0, colonIdx).trim()
        val splitIdx = left.lastIndexOf(' ')
        if (splitIdx <= 0) return null
        val subject = left.substring(0, splitIdx).trim()
        val predicate = left.substring(splitIdx + 1).trim()
        if (subject.isEmpty() || predicate.isEmpty()) return null
        return MemoryLogicalKey.of(subject, predicate)
    }

    private fun isTransientStateStale(
        text: String,
        vetoPredicates: Set<String>,
    ): Boolean {
        val norm = MemoryLogicalKey.normalize(text)
        return TRANSIENT_STATE_PREDICATES.any { pred ->
            pred in vetoPredicates && (norm.contains("$pred:") || norm.contains("$pred："))
        }
    }

    companion object {
        private const val INITIAL_FACT_CAPACITY = 16
        private const val MAX_PALAM_LINES = 8
        private const val DESIRE_OVERFLOW_THRESHOLD = 100
        private const val DESIRE_HIGH_THRESHOLD = 70

        private val TRANSIENT_STATE_PREDICATES =
            setOf("当前位置", "当前时间", "当前模式", "当前着装", "当前天气")

        @Suppress("LongMethod", "CyclomaticComplexMethod")
        fun buildFromHud(
            hud: EraHud?,
            effectivePlace: String?,
            intimate: Boolean,
            clothingLabel: String? = null,
            presentNames: List<String> = emptyList(),
        ): List<EraAuthoritativeFact> {
            val out = ArrayList<EraAuthoritativeFact>(INITIAL_FACT_CAPACITY)
            val place = effectivePlace?.trim().takeIf { !it.isNullOrBlank() } ?: hud?.place?.trim()
            if (!place.isNullOrBlank()) {
                out += EraAuthoritativeFact("场景", "当前位置", place)
            }
            val whenStr = listOfNotNull(hud?.date, hud?.clock, hud?.period).joinToString(" ").trim()
            if (whenStr.isNotEmpty()) {
                out += EraAuthoritativeFact("场景", "当前时间", whenStr)
            }
            val weatherStr = listOfNotNull(hud?.weather, hud?.temperature).joinToString(" ").trim()
            if (weatherStr.isNotEmpty()) {
                out += EraAuthoritativeFact("场景", "当前天气", weatherStr)
            }
            out += EraAuthoritativeFact("场景", "当前模式", if (intimate) "亲密幽会中" else "日常互动")
            if (presentNames.isNotEmpty()) {
                out += EraAuthoritativeFact("场景", "在场角色", presentNames.joinToString("、"))
            }
            val companions = hud?.companions.orEmpty().map { it.name }.filter(String::isNotBlank)
            if (companions.isNotEmpty()) {
                out += EraAuthoritativeFact("你", "同行中", companions.joinToString("、"))
            }

            // 环境感知（场所隐秘度与被目击风险）
            if (!place.isNullOrBlank()) {
                val privacy = classifyPlacePrivacy(place)
                val others = presentNames.drop(1)
                val witnessRisk =
                    if (others.isNotEmpty()) {
                        "高（同室还有 ${others.joinToString("、")} 在场，言行会被直接目击）"
                    } else if (privacy.startsWith("公开")) {
                        "中（当前独处，但属于开放区域，随时可能有他人路过）"
                    } else if (privacy.startsWith("半公开")) {
                        "低（当前独处，但门廊连通，偶有熟人经过可能）"
                    } else {
                        "极低（私密独处空间）"
                    }
                out += EraAuthoritativeFact("环境感知", "场所与目击", "场所属性:$privacy / 目击风险:$witnessRisk")
            }

            // 自机与对象体能
            val selfVitals =
                listOfNotNull(
                    hud?.stamina?.let { "体力 $it" },
                    hud?.selfQi?.let { "气力 $it" },
                    hud?.selfTsp?.let { "TSP $it" },
                ).joinToString(" / ")
            if (selfVitals.isNotEmpty()) {
                out += EraAuthoritativeFact("你", "当前体能", selfVitals)
            }

            hud?.target?.let { target ->
                val stats =
                    listOfNotNull(
                        target.favor?.let { "好感 $it" },
                        target.trust?.let { "信赖 $it" },
                        target.desire?.let { "欲求 $it%" },
                        "情绪 ${target.emotion}/5",
                        "理性 ${target.reason}/5",
                    ).joinToString(" / ")
                out += EraAuthoritativeFact(target.name, "关系与情绪", stats)

                val targetVitals =
                    listOfNotNull(
                        target.body?.let { "体力 $it" },
                        target.qi?.let { "气力 $it" },
                    ).joinToString(" / ")
                if (targetVitals.isNotEmpty()) {
                    out += EraAuthoritativeFact(target.name, "体能状态", targetVitals)
                }

                val clothes =
                    clothingLabel?.takeIf(String::isNotBlank)
                        ?: listOfNotNull(target.clothesTop, target.clothesBottom)
                            .joinToString(" / ")
                            .takeIf(String::isNotBlank)
                if (clothes != null) {
                    out += EraAuthoritativeFact(target.name, "当前着装", clothes)
                }

                // 刻印、润滑、PALAM 与特殊生理/道具状态
                val markStr =
                    if (target.marks.isNotEmpty()) {
                        target.marks.joinToString(" / ")
                    } else {
                        "反发刻印:Lv0"
                    }
                val palamStr =
                    target.palams
                        .take(MAX_PALAM_LINES)
                        .joinToString(" / ") { (k, v) -> "${k}Lv$v" }
                val specialStr = target.specialStates.joinToString("、")
                val combinedState =
                    listOfNotNull(
                        markStr,
                        palamStr.takeIf(String::isNotEmpty),
                        specialStr.takeIf(String::isNotEmpty)?.let { "状态:$it" },
                    ).joinToString(" | ")
                out += EraAuthoritativeFact(target.name, "刻印与生理", combinedState)

                // 指令判定结果与数值增减
                val judgeParts =
                    listOfNotNull(
                        target.lastActionResult?.let { "行为判定:$it" },
                        target.recentStatDeltas.takeIf { it.isNotEmpty() }?.joinToString(" "),
                    ).joinToString(" | ")
                if (judgeParts.isNotEmpty()) {
                    out += EraAuthoritativeFact("状态判定", "最新结算", judgeParts)
                }

                // 欲求突破阈值与主导权/逆推触发提示
                val desireVal = target.desire?.filter(Char::isDigit)?.toIntOrNull() ?: 0
                if (desireVal >= DESIRE_OVERFLOW_THRESHOLD) {
                    out +=
                        EraAuthoritativeFact(
                            "欲求触发",
                            "主导权判定",
                            "${target.name}当前欲求已突破阈值($desireVal%)，身体燥热敏感；" +
                                "若好感较高且无反发刻印，允许反客为主，在言语或肢体上表现出强烈的侵略性、诱导倾向甚至主动贴近/逆推倾向",
                        )
                } else if (desireVal >= DESIRE_HIGH_THRESHOLD) {
                    out +=
                        EraAuthoritativeFact(
                            "欲求触发",
                            "主导权判定",
                            "${target.name}当前欲求处于高位($desireVal%)，对肢体接触与暧昧暗示格外敏感易动情",
                        )
                }
            }
            return out
        }

        private fun classifyPlacePrivacy(place: String): String =
            when {
                PRIVATE_ROOM_HINTS.any { place.contains(it) } -> "私密室内"
                BATH_PRIVATE_HINTS.any { place.contains(it) } -> "私密洗浴/更衣区（高羞耻度）"
                SEMI_PUBLIC_HINTS.any { place.contains(it) } -> "半公开庭院/室内"
                else -> "公开场所"
            }

        private val PRIVATE_ROOM_HINTS =
            listOf("私室", "卧室", "寝室", "自室", "小屋", "纳户", "納戸", "仓库", "地下室", "隙间", "旅馆", "酒店")
        private val BATH_PRIVATE_HINTS =
            listOf("浴室", "浴场", "温泉", "澡堂", "脱衣所", "更衣室", "卫浴", "厕所", "廁")
        private val SEMI_PUBLIC_HINTS =
            listOf(
                "内院", "后院", "裏庭", "中庭", "走廊", "縁側", "大厅", "広間", "客厅", "居間",
                "起居室", "厨房", "台所", "食堂", "餐厅", "书房", "图书", "诊疗", "配药", "調剤",
            )
    }
}
