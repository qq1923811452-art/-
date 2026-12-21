@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem

internal const val COMBO_TRIGGER_COUNT = 3
private const val COMBO_TIMEOUT_MS = 2800L

internal enum class EraFavorTier {
    LOW,
    MEDIUM,
    HIGH,
}

internal fun parseEraFavorTier(
    rawFavor: String?,
    intimate: Boolean,
): EraFavorTier {
    if (intimate) return EraFavorTier.HIGH
    val clean = rawFavor?.trim().orEmpty()
    if (clean.isEmpty()) return EraFavorTier.LOW

    val upper = clean.uppercase()
    when {
        upper.startsWith("EX") || upper.startsWith("SS") ||
            upper.startsWith("S") || upper.startsWith("A") || upper.startsWith("B") ->
            return EraFavorTier.HIGH
        upper.startsWith("C") || upper.startsWith("D") ->
            return EraFavorTier.MEDIUM
        upper.startsWith("E") || upper.startsWith("F") || upper.startsWith("G") ->
            return EraFavorTier.LOW
    }

    val numeric = clean.replace(",", "").filter { it.isDigit() }.toIntOrNull() ?: return EraFavorTier.LOW
    return when {
        numeric >= 1500 -> EraFavorTier.HIGH
        numeric >= 500 -> EraFavorTier.MEDIUM
        else -> EraFavorTier.LOW
    }
}

/**
 * 双模式分层对话上下文：
 * 既供第 1 层（LocalPresetDialogueProvider 本地立绘状态感知预设）生成即时台词，
 * 也供后期第 2 层（TavernAiDialogueProvider 酒馆 AI 聊天）直接读取完整场景与身体状态。
 */
internal data class EraDialogueContext(
    val characterName: String?,
    val intimate: Boolean,
    val clothingState: EraClothingState,
    val expression: EraExpression,
    val zone: PortraitHitZone?,
    val comboCount: Int,
    val affectionGauge: Float,
    val commandLabel: String? = null,
    val playerInputText: String? = null,
)

/**
 * 反应台词分层接口：
 * - 模式 1：LocalPresetDialogueProvider（当前默认，按部位 + 连击 + 立绘衣着状态 + 幽会模式分层）
 * - 模式 2：外部注入 aiDialogueProvider 后自动由酒馆 AI 接管回答
 */
internal interface EraReactionDialogueProvider {
    fun generateTouchReaction(ctx: EraDialogueContext): String

    fun generateCommandReaction(ctx: EraDialogueContext): String?
}

internal object LocalPresetDialogueProvider : EraReactionDialogueProvider {
    override fun generateTouchReaction(ctx: EraDialogueContext): String {
        val zone = ctx.zone ?: PortraitHitZone.HEAD
        return pickReactionLine(
            zone = zone,
            combo = ctx.comboCount,
            name = null,
            intimate = ctx.intimate,
            clothingState = ctx.clothingState,
            cmdLabel = ctx.commandLabel,
        )
    }

    override fun generateCommandReaction(ctx: EraDialogueContext): String? {
        val cmd = ctx.commandLabel.orEmpty()
        val cloth = ctx.clothingState
        val intimate = ctx.intimate
        return when {
            cmd.contains("会话") || cmd.contains("聊天") ->
                when {
                    intimate && cloth == EraClothingState.NUDE ->
                        "「这样坦诚相见地貼在一起说话…连声音都变得奇怪起来了呢…♥」"
                    intimate ->
                        "「嘘…靠得这么近耳语的话，呼吸吹在耳朵上好痒呀…♥」"
                    cloth == EraClothingState.NUDE ->
                        "「呜…明明连衣服都没穿好，你怎么还能一本正经地找我聊天呀…！」"
                    cloth == EraClothingState.DISHEVELED ->
                        "「衣衫还这么凌乱…说话的时候眼睛不许往奇怪的地方乱瞄哦…！」"
                    cloth == EraClothingState.LOOSENED ->
                        "「等、等我先把散开的衣领拢好…你刚才想聊什么来着？」"
                    ctx.affectionGauge >= 0.5f ->
                        "「感觉今天和你说话的时候，心跳比平时快了不少呢♪」"
                    else -> null
                }
            cmd.contains("接吻") || cmd.contains("吻") ->
                when {
                    intimate -> "「唔嗯…♥ 嘴唇分开的时候…连呼吸都融在一起了…」"
                    cloth != EraClothingState.CLOTHED -> "「在衣衫微乱的时候突然吻上来…太犯规了啦…♥」"
                    else -> "「唔…！？突、突然亲上来，脑子都要一片空白了…」"
                }
            cmd.contains("摸头") || cmd.contains("梳理") ->
                when {
                    intimate -> "「嗯…被你温柔地抚摸着发丝，整个人都软下来了…♥」"
                    cloth != EraClothingState.CLOTHED -> "「衣服还乱着呢，这么温柔地摸头会让人生不起气来啦…」"
                    else -> "「唔…手法意外地很温柔呢，稍微再摸一会儿也可以哦♪」"
                }
            cmd.contains("拥抱") || cmd.contains("身体接触") ->
                when {
                    intimate -> "「抱得这么紧…能清楚地感受到彼此滚烫的体温呢…♥」"
                    cloth != EraClothingState.CLOTHED -> "「呀…隔着散开的衣襟贴上来，皮肤好烫…！」"
                    else -> "「诶？突然抱过来…真是拿你没办法呢♪」"
                }
            cmd.contains("胸") || cmd.contains("揉") ->
                if (intimate) {
                    "「呀嗯…♥ 手掌的温度直接传到心口里来了…」"
                } else {
                    "「呀啊！？别、别突然碰胸口那边呀…！」"
                }
            cmd.contains("掀裙") || cmd.contains("摸屁股") ->
                if (intimate) {
                    "「唔嗯…♥ 被你这样抚摸的话，双腿都要使不上力气了…」"
                } else {
                    "「呜哇！？大白天的突然掀人家裙子，太乱来了啦…！」"
                }
            else -> null
        }
    }
}

internal data class EraDialogueMessage(
    val id: Long,
    val speaker: String?,
    val text: String,
    val metaTag: String? = null,
    val quickCommand: TurnButtonItem? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

internal data class EraAiVisualDirective(
    val seq: Long,
    val speaker: String?,
    val expression: EraExpression?,
    val action: PortraitActionType?,
)

internal object EraDialogueBridge {
    private var seq = 1L
    private var streamingMsgId: Long? = null
    private var visualSeq = 1L

    var latestVisualDirective by mutableStateOf<EraAiVisualDirective?>(null)
        private set

    val messages = mutableStateListOf<EraDialogueMessage>()
    var lastUpdatedAtMs by mutableLongStateOf(0L)
        private set

    /** 后期接入酒馆 AI 时只需将自定义实现赋值给此属性，即可平滑替换本地预设台词 */
    var aiDialogueProvider: EraReactionDialogueProvider? = null

    val activeProvider: EraReactionDialogueProvider
        get() = aiDialogueProvider ?: LocalPresetDialogueProvider

    fun pushReaction(
        speaker: String?,
        rawBubbleText: String?,
        zoneTitle: String?,
        statusBadge: String?,
        matchedCommand: TurnButtonItem?,
    ) {
        val clean = rawBubbleText?.trim().orEmpty()
        if (clean.isEmpty()) return
        val body =
            if (!speaker.isNullOrBlank() && clean.startsWith("$speaker：")) {
                clean.removePrefix("$speaker：").trim()
            } else {
                clean
            }
        val tag = listOfNotNull(zoneTitle?.let { "[$it]" }, statusBadge).joinToString(" ").ifEmpty { null }
        val last = messages.lastOrNull()
        if (last != null && last.speaker == speaker && last.text == body) {
            messages[messages.lastIndex] =
                last.copy(
                    metaTag = tag,
                    quickCommand = matchedCommand,
                    timestampMs = System.currentTimeMillis(),
                )
        } else {
            messages +=
                EraDialogueMessage(
                    id = seq++,
                    speaker = speaker,
                    text = body,
                    metaTag = tag,
                    quickCommand = matchedCommand,
                )
            if (messages.size > 120) {
                messages.removeAt(0)
            }
        }
        lastUpdatedAtMs = System.currentTimeMillis()
    }

    fun pushPlayerLine(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        messages +=
            EraDialogueMessage(
                id = seq++,
                speaker = "你",
                text = "「$clean」",
                metaTag = "💬 自由发言",
            )
        if (messages.size > 120) {
            messages.removeAt(0)
        }
        lastUpdatedAtMs = System.currentTimeMillis()
    }

    fun pushVisualDirective(
        speaker: String?,
        expression: EraExpression?,
        action: PortraitActionType?,
    ) {
        if (expression == null && (action == null || action == PortraitActionType.NONE)) return
        latestVisualDirective =
            EraAiVisualDirective(
                seq = visualSeq++,
                speaker = speaker,
                expression = expression,
                action = action,
            )
    }

    /** 供 AI 流式回复实时同步至左下角对话框（同一轮原地刷新，不刷屏）。 */
    fun upsertAiStreamReply(
        speaker: String?,
        visibleText: String,
        metaTag: String? = null,
        quickCommand: TurnButtonItem? = null,
    ) {
        val clean = visibleText.trim()
        if (clean.isEmpty()) return
        val activeId = streamingMsgId
        val existingIdx = if (activeId != null) messages.indexOfFirst { it.id == activeId } else -1
        if (existingIdx >= 0) {
            messages[existingIdx] =
                messages[existingIdx].copy(
                    speaker = speaker ?: messages[existingIdx].speaker,
                    text = clean,
                    metaTag = metaTag ?: messages[existingIdx].metaTag,
                    quickCommand = quickCommand ?: messages[existingIdx].quickCommand,
                    timestampMs = System.currentTimeMillis(),
                )
        } else {
            val newId = seq++
            streamingMsgId = newId
            messages +=
                EraDialogueMessage(
                    id = newId,
                    speaker = speaker,
                    text = clean,
                    metaTag = metaTag,
                    quickCommand = quickCommand,
                )
            if (messages.size > 120) {
                messages.removeAt(0)
            }
        }
        lastUpdatedAtMs = System.currentTimeMillis()
    }

    fun finishAiStreamReply() {
        streamingMsgId = null
    }

    fun clear() {
        messages.clear()
        streamingMsgId = null
        latestVisualDirective = null
        lastUpdatedAtMs = 0L
    }
}

internal enum class PortraitHitZone(val title: String) {
    HEAD("发梢"),
    CHEEK("脸颊"),
    HANDS("手腕"),
    BUST("心口"),
    SKIRT("裙摆"),
}

internal fun resolvePortraitHitZone(
    uvX: Float,
    uvY: Float,
): PortraitHitZone =
    when {
        uvY < 0.19f -> PortraitHitZone.HEAD
        uvY < 0.31f -> PortraitHitZone.CHEEK
        uvY < 0.56f && (uvX < 0.27f || uvX > 0.73f) -> PortraitHitZone.HANDS
        uvY < 0.54f -> PortraitHitZone.BUST
        else -> PortraitHitZone.SKIRT
    }

internal enum class EraClothingState(
    val label: String,
    val spriteTag: String,
) {
    CLOTHED("衣着整齐", "服"),
    LOOSENED("衣领微敞", "半裸"),
    DISHEVELED("轻纱微褪", "下着"),
    NUDE("居家轻装", "裸"),
    ;

    val isUndressed: Boolean
        get() = this == DISHEVELED || this == NUDE
}

internal enum class EraExpression(
    val tag: String,
    val keywords: List<String>,
) {
    NORMAL("通常", listOf("通常")),
    SMILE("愉悦", listOf("笑顔", "笑", "喜", "通常")),
    BLUSH("害羞", listOf("羞恥", "照れ", "赤面", "発情", "笑顔")),
    AROUSED("沉醉", listOf("発情", "とろけ", "快楽", "愛", "笑顔")),
    ANGRY("嗔怒", listOf("怒り", "怒", "不機嫌", "睨み", "通常")),
    SURPRISED("惊呼", listOf("驚き", "驚", "焦り", "羞恥", "通常")),
}

internal enum class PortraitActionType(val tag: String) {
    NONE(""),
    NOD_BOW("欠身回应"),
    HAPPY_HOP("雀跃轻跳"),
    SHY_FIDGET("害羞扭捏"),
    STARTLE_JUMP("受惊躲闪"),
    SEDUCTIVE_LEAN("娇喘贴近"),
    SHIVER_TREMBLE("敏感颤栗"),
    PROUD_SWAY("优雅轻晃"),
    DOZE_RELAX("温顺依偎"),
}

@Stable
internal class PortraitInteractionState {
    var activeZone by mutableStateOf<PortraitHitZone?>(null)
    var comboCount by mutableIntStateOf(0)
    var bubbleText by mutableStateOf<String?>(null)
    var matchedCommand by mutableStateOf<TurnButtonItem?>(null)
    var lastTapTimeMs by mutableLongStateOf(0L)

    var affectionGauge by mutableFloatStateOf(0f)

    var stageOffsetXDp by mutableFloatStateOf(0f)
    var stageDepthScale by mutableFloatStateOf(1f)

    var currentAction by mutableStateOf(PortraitActionType.NONE)
    var actionSeq by mutableIntStateOf(0)
    var clothingState by mutableStateOf(EraClothingState.CLOTHED)

    var wardrobeWaveSeq by mutableIntStateOf(0)
    var expression by mutableStateOf(EraExpression.NORMAL)
    var statusBadge by mutableStateOf<String?>(null)

    private var dishevelScore by mutableIntStateOf(0)
    private var lastTouchTriggerMs by mutableLongStateOf(0L)

    fun syncFromHud(
        hud: EraHud?,
        intimate: Boolean,
    ) {
        val target = hud?.target
        val top = target?.clothesTop?.trim().orEmpty()
        val bottom = target?.clothesBottom?.trim().orEmpty()
        val hasHudClothing = top.isNotEmpty() || bottom.isNotEmpty()
        val combined = "$top$bottom"
        val nudeMarkers = listOf("全裸", "没穿", "一丝不挂", "赤裸")
        val underwearMarkers = listOf("内衣", "下着", "内裤", "胸罩", "浴巾", "泳")
        val halfNudeMarkers = listOf("半裸", "衣衫不整", "微敞")
        val emptyMarkers = setOf("無", "なし", "无")
        val topEmpty = top.isEmpty() || top in emptyMarkers
        val bottomEmpty = bottom.isEmpty() || bottom in emptyMarkers
        val explicitNude =
            hasHudClothing &&
                (
                    nudeMarkers.any { combined.contains(it) } ||
                        (topEmpty && bottomEmpty)
                )
        val hasOuterTop =
            !topEmpty &&
                (nudeMarkers + underwearMarkers + halfNudeMarkers).none { top.contains(it) }
        val explicitUnderwear =
            hasHudClothing && !explicitNude && !hasOuterTop &&
                underwearMarkers.any { combined.contains(it) }
        val explicitHalfNude =
            hasHudClothing && !explicitNude && !explicitUnderwear &&
                halfNudeMarkers.any { combined.contains(it) }

        if (hasHudClothing) {
            val resolved =
                when {
                    explicitNude -> EraClothingState.NUDE
                    explicitUnderwear -> EraClothingState.DISHEVELED
                    explicitHalfNude -> EraClothingState.LOOSENED
                    else -> EraClothingState.CLOTHED
                }
            dishevelScore = resolved.ordinal
            if (resolved != clothingState) {
                clothingState = resolved
                wardrobeWaveSeq++
                statusBadge = "👘 ${resolved.label}"
            }
            expression = if (intimate) EraExpression.AROUSED else EraExpression.NORMAL
            return
        }

        if (!intimate) {
            if (dishevelScore == 0 && clothingState != EraClothingState.CLOTHED) {
                clothingState = EraClothingState.CLOTHED
                wardrobeWaveSeq++
                statusBadge = "👘 ${EraClothingState.CLOTHED.label}"
            }
            expression = EraExpression.NORMAL
            return
        }
        expression = EraExpression.AROUSED
    }

    fun onStageDrag(deltaDp: Float) {
        stageOffsetXDp = (stageOffsetXDp + deltaDp).coerceIn(-120f, 90f)
    }

    fun onCommandPicked(
        item: TurnButtonItem,
        intimate: Boolean,
        characterName: String? = null,
    ) {
        val now = System.currentTimeMillis()
        if (now - lastTouchTriggerMs < 200L) return
        val label = item.label
        val rawId = item.button.value.trim().toIntOrNull() ?: -1
        val id = if (intimate || rawId >= 300) rawId else -1
        when {
            label.contains("掀裙") || label.contains("摸屁股") || id == 330 || id == 310 -> {
                triggerAction(PortraitActionType.STARTLE_JUMP)
                advanceClothing(intimate, step = 1)
            }
            label.contains("胸") || label.contains("爱抚") || label.contains("揉") ||
                label.contains("秘处") || id in 0..19 || id in 313..316 -> {
                triggerAction(
                    if (intimate) PortraitActionType.SHIVER_TREMBLE else PortraitActionType.STARTLE_JUMP,
                )
                advanceClothing(intimate)
            }
            label.contains("拥抱") || label.contains("接吻") || label.contains("吻") ||
                label.contains("身体接触") || id in listOf(20, 302, 311, 312) -> {
                triggerAction(
                    if (intimate) PortraitActionType.SEDUCTIVE_LEAN else PortraitActionType.SHY_FIDGET,
                )
            }
            label.contains("摸头") || label.contains("梳理") || label.contains("约会") ||
                label.contains("同行") || id in listOf(309, 351, 992) -> {
                triggerAction(PortraitActionType.HAPPY_HOP)
            }
            label.contains("全裸") -> {
                clothingState = EraClothingState.NUDE
                dishevelScore = clothingState.ordinal
                wardrobeWaveSeq++
                statusBadge = "👘 ${clothingState.label}"
                triggerAction(PortraitActionType.SHY_FIDGET)
            }
            label.contains("褪去外衣") || label.contains("内衣") || label.contains("脱衣") -> {
                val next =
                    if (label.contains("内衣") || label.contains("褪去外衣")) {
                        EraClothingState.DISHEVELED
                    } else if (clothingState == EraClothingState.DISHEVELED) {
                        EraClothingState.NUDE
                    } else {
                        EraClothingState.DISHEVELED
                    }
                clothingState = next
                dishevelScore = next.ordinal
                wardrobeWaveSeq++
                statusBadge = "👘 ${next.label}"
                triggerAction(PortraitActionType.SHY_FIDGET)
            }
            label.contains("整理常服") || label.contains("穿回") -> {
                clothingState = EraClothingState.CLOTHED
                dishevelScore = 0
                wardrobeWaveSeq++
                statusBadge = "👘 ${EraClothingState.CLOTHED.label}"
                triggerAction(PortraitActionType.NOD_BOW)
            }
            label.contains("演奏") || label.contains("符卡") || label.contains("魔法") ||
                id in listOf(416, 641, 950) -> {
                triggerAction(PortraitActionType.PROUD_SWAY)
            }
            label.contains("休憩") || label.contains("膝枕") || label.contains("泡茶") ||
                id in listOf(301, 403) -> {
                triggerAction(PortraitActionType.DOZE_RELAX)
            }
            label.contains("会话") || label.contains("聊天") || id == 300 -> {
                triggerAction(PortraitActionType.NOD_BOW)
            }
        }

        // 根据当前立绘状态（衣着整齐/衣领微敞/轻纱微褪/居家轻装/幽会）输出状态感知的差异化对话
        val ctx =
            EraDialogueContext(
                characterName = characterName,
                intimate = intimate,
                clothingState = clothingState,
                expression = expression,
                zone = activeZone,
                comboCount = comboCount,
                affectionGauge = affectionGauge,
                commandLabel = label,
            )
        val cmdLine = EraDialogueBridge.activeProvider.generateCommandReaction(ctx)
        if (!cmdLine.isNullOrBlank()) {
            EraDialogueBridge.pushReaction(
                speaker = characterName,
                rawBubbleText = cmdLine,
                zoneTitle = label.take(4),
                statusBadge = "👘 ${clothingState.label}",
                matchedCommand = null,
            )
        }
    }

    fun triggerAction(action: PortraitActionType) {
        currentAction = action
        actionSeq++
        statusBadge = "✨ ${action.tag} · 👘 ${clothingState.label}"
    }

    fun advanceClothing(
        intimate: Boolean,
        step: Int = 1,
    ) {
        // 仅作轻微衣衫凌乱反馈，不绕过角色实际服装状态直接跳至全裸
        val maxScore = if (intimate) 2 else 1
        dishevelScore = (dishevelScore + step.coerceAtLeast(1)).coerceAtMost(maxScore)
        val nextState =
            when {
                clothingState == EraClothingState.NUDE -> EraClothingState.NUDE
                dishevelScore >= 2 -> EraClothingState.DISHEVELED
                dishevelScore == 1 -> EraClothingState.LOOSENED
                else -> clothingState
            }
        if (nextState == clothingState) return
        clothingState = nextState
        wardrobeWaveSeq++
        statusBadge = "👘 ${nextState.label}"
    }

    fun tidyClothing() {
        if (dishevelScore > 0) dishevelScore--
        val prevState =
            when (clothingState) {
                EraClothingState.NUDE -> EraClothingState.DISHEVELED
                EraClothingState.DISHEVELED -> EraClothingState.LOOSENED
                EraClothingState.LOOSENED -> EraClothingState.CLOTHED
                EraClothingState.CLOTHED -> EraClothingState.CLOTHED
            }
        if (prevState != clothingState) {
            clothingState = prevState
            wardrobeWaveSeq++
            statusBadge = "👘 整理：${prevState.label}"
        }
    }

    fun onLongPressHeartbeat(
        zone: PortraitHitZone,
        characterName: String?,
        intimate: Boolean,
        availableButtons: List<TurnButtonItem>,
        onTriggerCommand: (TurnButtonItem) -> Unit,
        favorTier: EraFavorTier = EraFavorTier.LOW,
    ): Boolean {
        val now = System.currentTimeMillis()
        activeZone = zone
        lastTapTimeMs = now

        val matched = findBestCommandForZone(zone, intimate, availableButtons, clothingState.isUndressed, favorTier)
        matchedCommand = matched
        affectionGauge = (affectionGauge + 0.34f).coerceIn(0f, 1f)
        stageDepthScale = (stageDepthScale + 0.015f).coerceIn(1f, 1.06f)

        val maxed = affectionGauge >= 0.99f
        if (maxed) {
            affectionGauge = 1f
            triggerAction(PortraitActionType.SEDUCTIVE_LEAN)
            if ((favorTier == EraFavorTier.HIGH || intimate) && matched != null) {
                lastTouchTriggerMs = now
                bubbleText = "「一直这样盯着我看…心跳得快要受不了啦…♥」（✦ 共鸣触发：${matched.label}）"
                onTriggerCommand(matched)
            } else {
                bubbleText = "「一直这样盯着我看…心跳得快要受不了啦…♥」"
            }
        } else {
            val pct = (affectionGauge * 100).toInt()
            statusBadge = "💓 共鸣 $pct% · 👘 ${clothingState.label}"
            bubbleText =
                when (zone) {
                    PortraitHitZone.HEAD ->
                        "「嗯…手掌一直放在头顶轻轻顺毛，舒服得有点犯困了呢…」"
                    PortraitHitZone.CHEEK ->
                        "「脸颊被你捧在手心里…呼吸靠得这么近，是想亲吻我吗…♥」"
                    PortraitHitZone.HANDS ->
                        "「十指相扣握得这么紧…手心的温度全传过来了呢…」"
                    PortraitHitZone.BUST ->
                        "「噗通、噗通…隔着胸口你能感觉到我的心跳有多快吗…♥」"
                    PortraitHitZone.SKIRT ->
                        "「手一直停在裙摆边上…再往上撩的话真的要害羞了哦…♥」"
                }
        }
        com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.recordTouch(
            clock = null,
            targetName = characterName,
            zoneTitle = zone.title,
            actionLabel = "长按共鸣",
        )
        EraDialogueBridge.pushReaction(
            speaker = characterName,
            rawBubbleText = bubbleText,
            zoneTitle = zone.title,
            statusBadge = statusBadge,
            matchedCommand = matched,
        )
        return maxed
    }

    fun onVerticalSwipe(
        zone: PortraitHitZone,
        isSwipeUp: Boolean,
        characterName: String?,
        intimate: Boolean,
        availableButtons: List<TurnButtonItem>,
        favorTier: EraFavorTier = EraFavorTier.LOW,
    ) {
        val now = System.currentTimeMillis()
        activeZone = zone
        lastTapTimeMs = now

        if (!isSwipeUp) {
            affectionGauge = (affectionGauge + 0.22f).coerceIn(0f, 1f)
            tidyClothing()
            triggerAction(PortraitActionType.DOZE_RELAX)
            stageDepthScale = 1.025f
            matchedCommand = findBestCommandForZone(PortraitHitZone.HEAD, intimate, availableButtons, clothingState.isUndressed, favorTier)
            bubbleText = "「呼…被这么温柔地顺毛整理衣衫，心情都平静下来了呢♪」"
        } else {
            if (favorTier == EraFavorTier.HIGH || intimate) {
                advanceClothing(intimate)
            }
            triggerAction(
                if (intimate) PortraitActionType.SHIVER_TREMBLE else PortraitActionType.STARTLE_JUMP,
            )
            stageDepthScale = 0.98f
            matchedCommand = findBestCommandForZone(PortraitHitZone.SKIRT, intimate, availableButtons, clothingState.isUndressed, favorTier)
            bubbleText =
                if (intimate) {
                    "「呀嗯…♥ 裙摆被你从下面撩起来了，凉丝丝的…」"
                } else {
                    "「呀啊！？别突然从下面往上掀裙子呀！」"
                }
        }
        com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.recordTouch(
            clock = null,
            targetName = characterName,
            zoneTitle = zone.title,
            actionLabel = if (isSwipeUp) "向上轻撩" else "温柔顺毛整理",
        )
        EraDialogueBridge.pushReaction(
            speaker = characterName,
            rawBubbleText = bubbleText,
            zoneTitle = zone.title,
            statusBadge = statusBadge,
            matchedCommand = matchedCommand,
        )
    }

    fun onTap(
        zone: PortraitHitZone,
        characterName: String?,
        intimate: Boolean,
        availableButtons: List<TurnButtonItem>,
        onTriggerCommand: (TurnButtonItem) -> Unit,
        favorTier: EraFavorTier = EraFavorTier.LOW,
    ) {
        val now = System.currentTimeMillis()
        val sameZone = activeZone == zone && (now - lastTapTimeMs) <= COMBO_TIMEOUT_MS
        val nextCombo = if (sameZone) (comboCount % COMBO_TRIGGER_COUNT) + 1 else 1

        activeZone = zone
        comboCount = nextCombo
        lastTapTimeMs = now
        affectionGauge = (affectionGauge + 0.18f).coerceIn(0f, 1f)

        val matched = findBestCommandForZone(zone, intimate, availableButtons, clothingState.isUndressed, favorTier)
        matchedCommand = matched

        when (zone) {
            PortraitHitZone.HEAD -> {
                triggerAction(
                    if (nextCombo >= COMBO_TRIGGER_COUNT) PortraitActionType.HAPPY_HOP else PortraitActionType.NOD_BOW,
                )
            }
            PortraitHitZone.CHEEK -> {
                triggerAction(
                    if (intimate) PortraitActionType.SEDUCTIVE_LEAN else PortraitActionType.SHY_FIDGET,
                )
            }
            PortraitHitZone.HANDS -> {
                triggerAction(PortraitActionType.PROUD_SWAY)
            }
            PortraitHitZone.BUST -> {
                triggerAction(
                    if (intimate) PortraitActionType.SEDUCTIVE_LEAN else PortraitActionType.STARTLE_JUMP,
                )
                if (favorTier == EraFavorTier.HIGH || intimate) {
                    advanceClothing(intimate)
                }
            }
            PortraitHitZone.SKIRT -> {
                triggerAction(
                    if (intimate) PortraitActionType.SHIVER_TREMBLE else PortraitActionType.STARTLE_JUMP,
                )
                if (favorTier == EraFavorTier.HIGH || intimate) {
                    advanceClothing(intimate)
                }
            }
        }

        val ctx =
            EraDialogueContext(
                characterName = characterName,
                intimate = intimate,
                clothingState = clothingState,
                expression = expression,
                zone = zone,
                comboCount = nextCombo,
                affectionGauge = affectionGauge,
                commandLabel = matched?.label,
            )
        val line = EraDialogueBridge.activeProvider.generateTouchReaction(ctx)
        if (nextCombo >= COMBO_TRIGGER_COUNT && matched != null) {
            lastTouchTriggerMs = now
            bubbleText = "$line（✦ 三连触发：${matched.label}）"
            onTriggerCommand(matched)
        } else {
            bubbleText = line
        }
        com.mistbell.tavern.v3.feature.era.chat.EraPlayerActionLog.recordTouch(
            clock = null,
            targetName = characterName,
            zoneTitle = zone.title,
            actionLabel = "轻触·${currentAction.tag}",
        )
        EraDialogueBridge.pushReaction(
            speaker = characterName,
            rawBubbleText = bubbleText,
            zoneTitle = zone.title,
            statusBadge = statusBadge,
            matchedCommand = matched,
        )
    }
}

internal fun findBestCommandForZone(
    zone: PortraitHitZone,
    intimate: Boolean,
    buttons: List<TurnButtonItem>,
    undressed: Boolean = false,
    favorTier: EraFavorTier = EraFavorTier.LOW,
): TurnButtonItem? {
    if (buttons.isEmpty()) return null
    // 低好感且非幽会：绝不因误触角色自动发送引擎指令（防惹怒与打断）
    if (!intimate && favorTier == EraFavorTier.LOW) return null

    // 中好感：仅发梢/手腕允许安全友好动作；脸颊/心口/裙摆只给本地反馈
    if (!intimate && favorTier == EraFavorTier.MEDIUM) {
        val (idPriority, keywordPriority) =
            when (zone) {
                PortraitHitZone.HEAD ->
                    listOf("309", "300", "301") to listOf("摸头", "梳理", "会话", "聊天", "泡茶")
                PortraitHitZone.HANDS ->
                    listOf("302", "300", "301") to listOf("身体接触", "牵手", "会话", "泡茶")
                PortraitHitZone.CHEEK, PortraitHitZone.BUST, PortraitHitZone.SKIRT -> return null
            }
        for (id in idPriority) {
            buttons.firstOrNull { it.button.value.trim() == id }?.let { return it }
        }
        for (kw in keywordPriority) {
            buttons.firstOrNull { it.label.contains(kw) }?.let { return it }
        }
        return null
    }

    val idPriority: List<String>
    val keywordPriority: List<String>

    when (zone) {
        PortraitHitZone.HEAD -> {
            if (intimate) {
                idPriority = listOf("309", "20", "0")
                keywordPriority = listOf("摸头", "梳理", "接吻", "爱抚")
            } else {
                idPriority = listOf("309", "300", "301")
                keywordPriority = listOf("摸头", "梳理", "会话", "聊天", "泡茶")
            }
        }
        PortraitHitZone.CHEEK -> {
            if (intimate) {
                idPriority = listOf("20", "312", "0")
                keywordPriority = listOf("接吻", "吻", "爱抚", "会话")
            } else {
                idPriority = listOf("312", "302", "300")
                keywordPriority = listOf("接吻", "吻", "身体接触", "会话", "聊天")
            }
        }
        PortraitHitZone.HANDS -> {
            if (intimate) {
                idPriority = listOf("311", "0", "80")
                keywordPriority = listOf("拥抱", "牵手", "侍奉", "手", "身体接触")
            } else {
                // 不再绑定 351(同行) / 992(约会)，防止碰手触发外出/地图乱飞
                idPriority = listOf("311", "302", "300")
                keywordPriority = listOf("拥抱", "身体接触", "牵手", "会话")
            }
        }
        PortraitHitZone.BUST -> {
            if (intimate) {
                idPriority = listOf("5", "313", "0", "311")
                keywordPriority = listOf("胸爱抚", "揉胸", "爱抚", "拥抱")
            } else {
                idPriority = listOf("313", "311", "302", "301")
                keywordPriority = listOf("胸", "拥抱", "身体接触", "泡茶")
            }
        }
        PortraitHitZone.SKIRT -> {
            if (intimate) {
                idPriority = listOf("315", "316", "0", "310")
                keywordPriority =
                    if (undressed) {
                        listOf("秘处", "爱抚", "摸屁股")
                    } else {
                        listOf("秘处", "爱抚", "摸屁股", "裙")
                    }
            } else {
                idPriority = if (undressed) listOf("310", "403") else listOf("330", "310", "403")
                keywordPriority =
                    if (undressed) {
                        listOf("摸屁股", "膝枕", "休憩")
                    } else {
                        listOf("掀裙子", "摸屁股", "膝枕", "休憩")
                    }
            }
        }
    }

    for (id in idPriority) {
        buttons.firstOrNull { it.button.value.trim() == id }?.let { return it }
    }
    for (kw in keywordPriority) {
        buttons.firstOrNull { it.label.contains(kw) }?.let { return it }
    }
    return null
}

private fun pickReactionLine(
    zone: PortraitHitZone,
    combo: Int,
    name: String?,
    intimate: Boolean,
    clothingState: EraClothingState,
    cmdLabel: String?,
): String {
    val prefix = if (!name.isNullOrBlank()) "$name：" else ""
    val hint = if (cmdLabel != null && combo == 2) "（再点触发：$cmdLabel）" else ""
    val undressed = clothingState.isUndressed
    val loosened = clothingState == EraClothingState.LOOSENED

    val base =
        when (zone) {
            PortraitHitZone.HEAD ->
                when {
                    intimate && undressed ->
                        if (combo == 1) {
                            "「嗯…现在衣衫单薄，被摸头会比平时更害羞呢…」"
                        } else {
                            "「连发梢都觉得暖洋洋的…再靠近一点好不好…♥」"
                        }
                    intimate ->
                        if (combo == 1) {
                            "「嗯…连发丝都被你抚摸得好温柔…」"
                        } else {
                            "「一直摸头的话，整个人都要放松下来了…」"
                        }
                    undressed || loosened ->
                        if (combo == 1) {
                            "「呜…衣领还微敞着呢，被这么温柔地摸头好犯规呀…」"
                        } else {
                            "「先、先让我把衣服整理好再顺毛啦…！」"
                        }
                    else ->
                        if (combo == 1) {
                            "「唔…头发都要被你揉乱啦，不过手法还挺舒服的♪」"
                        } else {
                            "「还、还要继续摸头顺毛吗…？」"
                        }
                }
            PortraitHitZone.CHEEK ->
                when {
                    intimate && undressed ->
                        if (combo == 1) {
                            "「脸颊好烫…现在这样贴着亲吻，心跳好快…♥」"
                        } else {
                            "「呼吸落在耳畔和唇边…有点受不了啦…♥」"
                        }
                    intimate ->
                        if (combo == 1) {
                            "「脸颊好烫…是想凑过来亲吻我吗…♥」"
                        } else {
                            "「呼吸靠得这么近…再亲一下也可以哦…♥」"
                        }
                    undressed || loosened ->
                        if (combo == 1) {
                            "「别、别在衣领敞着的时候凑过来亲脸颊呀，好羞人…！」"
                        } else {
                            "「脸都红透了…心跳声都要被你听见了啦…」"
                        }
                    else ->
                        if (combo == 1) {
                            "「呜…突然捏脸颊还凑这么近，想偷亲我吗？」"
                        } else {
                            "「再盯着嘴唇看，真的要害羞了哦…」"
                        }
                }
            PortraitHitZone.HANDS ->
                when {
                    intimate && undressed ->
                        if (combo == 1) {
                            "「手心都出汗了…就这样十指相扣抱紧我吧…♥」"
                        } else {
                            "「一点力气都使不出来了…只能依偎着你了呢…♥」"
                        }
                    intimate ->
                        if (combo == 1) {
                            "「手心都出汗了…要十指相扣吗…♥」"
                        } else {
                            "「握得这么紧…哪里都离不开你了呢…」"
                        }
                    undressed || loosened ->
                        if (combo == 1) {
                            "「等、等一下！拉住我的手腕我就没办法拢好衣领啦…！」"
                        } else {
                            "「至少让我先把衣衫整理好再牵手嘛…！」"
                        }
                    else ->
                        if (combo == 1) {
                            "「诶？突然拉住我的手腕…想牵手一起走走吗？」"
                        } else {
                            "「手心的温度…稍微有点让人安心呢♪」"
                        }
                }
            PortraitHitZone.BUST ->
                when {
                    intimate && undressed ->
                        if (combo == 1) {
                            "「呀嗯…衣衫这么单薄，胸口能直接感受到你手掌的热度呢…♥」"
                        } else {
                            "「噗通噗通的…被这样揉弄的话，心跳声完全藏不住了…♥」"
                        }
                    intimate ->
                        if (combo == 1) {
                            "「呀…隔着衣襟被你触碰心口，呼吸都变乱了呢…♥」"
                        } else {
                            "「呼…心跳快得停不下来了…」"
                        }
                    undressed || loosened ->
                        if (combo == 1) {
                            "「呀啊！？衣领本来就散开了，别突然碰胸部那边呀…！」"
                        } else {
                            "「呜…再碰胸口的话，衣服真的要滑下来了啦…！」"
                        }
                    else ->
                        if (combo == 1) {
                            "「哇啊！？手指突然戳胸口哪里呢！」"
                        } else {
                            "「一直恶作剧揉那边的话，真的要生气了哦…！」"
                        }
                }
            PortraitHitZone.SKIRT ->
                when {
                    intimate && undressed ->
                        if (combo == 1) {
                            "「唔…现在穿得这么轻薄，别再捉弄大腿那边啦…♥」"
                        } else {
                            "「稍微温柔一点…让我靠着你休息一会儿吧…♥」"
                        }
                    intimate ->
                        if (combo == 1) {
                            "「唔…手指撩起裙摆的话，腿会发软的…♥」"
                        } else {
                            "「想躺在膝枕上休息一会儿吗…♥」"
                        }
                    undressed || loosened ->
                        if (combo == 1) {
                            "「呜哇！上衣还乱着呢，别又去掀裙摆呀…！」"
                        } else {
                            "「快、快让我把裙子按住，这样太害羞了啦…！」"
                        }
                    else ->
                        if (combo == 1) {
                            "「等下！别突然拉扯人家的裙摆呀！」"
                        } else {
                            "「再掀裙子的话就要走光啦…真是的！」"
                        }
                }
        }
    return "$prefix$base $hint".trim()
}
