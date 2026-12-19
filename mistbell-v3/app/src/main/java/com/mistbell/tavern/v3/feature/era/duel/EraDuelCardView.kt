@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal val CARD_SHAPE_6 = RoundedCornerShape(6.dp)
internal val CARD_SHAPE_5 = RoundedCornerShape(5.dp)
internal val CARD_SHAPE_4 = RoundedCornerShape(4.dp)

/** 关闭 Android includeFontPadding，避免中文/数字在紧凑卡牌槽内上下被裁。 */
internal fun tightTextStyle(
    color: Color,
    fontSize: TextUnit,
    fontWeight: FontWeight = FontWeight.Normal,
    fontFamily: FontFamily? = null,
    shadow: Shadow? = null,
): TextStyle =
    TextStyle(
        color = color,
        fontSize = fontSize,
        lineHeight = fontSize * 1.12f,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        shadow = shadow,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )

// =============================================================================
// 1. 星铁 × MD 主怪兽区域卡槽（真实槽位 0..4，含实时镜碎/红碎 + GPU 超分）
// =============================================================================

@Composable
internal fun MdMonsterZoneCard(
    slot: DuelMonsterSlot,
    gameDir: String?,
    isBattlePhase: Boolean,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float = sweepProvider,
    foilMode: DuelFoilMode = DuelFoilMode.AUTO_PRESTIGE,
    superResEnabled: Boolean = true,
    superResEpoch: Int = 0,
    isAttackTarget: Boolean = false,
    isAttackerSource: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (slot.locked) {
        MdMonsterZoneLockedSlot(modifier)
        return
    }
    if (slot.isEmpty) {
        MdMonsterZoneEmptySlot(slot.isSelf, modifier)
        return
    }

    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (slot.hidden) 0 else slot.artId,
        altArt = slot.altArt,
        maxDim = EraDuelCardArtLoader.BOARD_ART_MAX_DIM,
        superResEpoch = superResEpoch,
    )

    val foilKind =
        if (slot.hidden) {
            DuelCardFoilKind.NONE
        } else {
            resolveCardFoilKind(
                mode = foilMode,
                frameKind = slot.frameKind,
                atk = slot.atk,
                level = slot.level,
                isPendulum = slot.isPendulum,
                isMaxPart = slot.maxPart,
                canActivateOrSummon = slot.canActivate || slot.canAttack,
            )
        }
    val cardSeed = ((slot.cardId * 0.0173f) + slot.slot * 0.23f + if (slot.isSelf) 0.11f else 0.57f) % 1f

    val glowColor: Color? =
        when {
            isAttackTarget -> EraDuelTheme.CrimsonAttack
            isAttackerSource -> EraDuelTheme.CyanSummon
            slot.isSelf && isBattlePhase && slot.canAttack -> EraDuelTheme.CrimsonAttack
            slot.isSelf && slot.canActivate -> EraDuelTheme.GoldGlow
            slot.maxPart -> EraDuelTheme.GoldMetallic
            foilKind == DuelCardFoilKind.CRIMSON_25TH -> EraDuelTheme.Crimson25thRuby.copy(alpha = 0.78f)
            else -> null
        }

    val baseFrameColor = EraDuelTheme.frameAccentFor(slot.frameKind)

    Box(
        modifier =
            modifier
                .clip(CARD_SHAPE_6)
                .background(if (slot.isSelf) Color(0x940B1328) else Color(0x94240B1A))
                .clickable(onClick = onClick)
                .drawWithContent {
                    drawContent()
                    val p = pulseProvider()
                    val s = sweepProvider()
                    if (glowColor != null) {
                        val isActionUrgent =
                            isAttackTarget || isAttackerSource ||
                                (slot.isSelf && ((isBattlePhase && slot.canAttack) || slot.canActivate))
                        drawCometBorderGlow(
                            color = glowColor,
                            sweepProgress = s,
                            pulseAlpha = p,
                            cornerDp = 6.dp,
                            strokeDp = if (isActionUrgent) 2.2.dp else 1.4.dp,
                        )
                    } else {
                        drawRoundRect(
                            color = baseFrameColor.copy(alpha = 0.85f),
                            cornerRadius = CornerRadius(6.dp.toPx()),
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                    if (isAttackTarget) {
                        drawHsrTargetReticle(pulseAlpha = p, sweepProgress = s)
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        val artContainerMod =
            if (slot.isDefensePosition) {
                Modifier
                    .fillMaxWidth(0.92f)
                    .fillMaxHeight(0.82f)
                    .clip(CARD_SHAPE_5)
                    .background(EraDuelTheme.frameBrushFor(slot.frameKind, slot.isPendulum))
                    .padding(1.6.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .background(EraDuelTheme.frameBrushFor(slot.frameKind, slot.isPendulum))
                    .padding(1.8.dp)
            }

        Box(
            modifier =
                artContainerMod.mdCardFoilOverlay(
                    foilKind = foilKind,
                    seed = cardSeed,
                    timeProvider = timeProvider,
                    cornerDp = 5.dp,
                    intensity = if (foilKind == DuelCardFoilKind.CRIMSON_25TH) 0.96f else 0.86f,
                ),
        ) {
            when {
                slot.hidden -> {
                    MdCardBackCanvas(modifier = Modifier.fillMaxSize())
                }
                slot.isFaceDown && slot.isSelf -> {
                    Box(modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4)) {
                        MdCardBackCanvas(modifier = Modifier.fillMaxSize())
                        bmp?.let { b ->
                            Image(
                                bitmap = b.asImageBitmap(),
                                contentDescription = slot.name,
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                                filterQuality = FilterQuality.High,
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .alpha(0.46f)
                                        .ocgCardSuperRes(enabled = superResEnabled),
                            )
                        }
                    }
                }
                bmp != null -> {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = slot.name,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        filterQuality = FilterQuality.High,
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .clip(CARD_SHAPE_4)
                                .ocgCardSuperRes(enabled = superResEnabled),
                    )
                }
                else -> {
                    MdProceduralCardArtwork(
                        frameKind = slot.frameKind,
                        attribute = slot.attribute,
                        isPendulum = slot.isPendulum,
                        cardName = slot.name.ifBlank { "#" + slot.cardId },
                        modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4),
                    )
                }
            }

            if (slot.isDefensePosition && !slot.hidden) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 2.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xE009263D))
                            .border(0.65.dp, EraDuelTheme.StatDefHighlight, RoundedCornerShape(3.dp))
                            .padding(horizontal = 3.5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = if (slot.isFaceDown) "里守" else "守",
                        style = tightTextStyle(EraDuelTheme.StatDefHighlight, 7.5.sp, FontWeight.Black),
                    )
                }
            }
        }

        if (!slot.hidden) {
            // 顶栏：属性星级 + 素材/计数角标
            Row(
                modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier =
                        Modifier
                            .clip(CARD_SHAPE_4)
                            .background(Color(0xDE070A16))
                            .border(0.55.dp, EraDuelTheme.GoldHairline, CARD_SHAPE_4)
                            .padding(horizontal = 4.dp, vertical = 1.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.5.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(EraDuelTheme.attributeColorFor(slot.attribute)),
                    )
                    val lvText =
                        when (slot.frameKind) {
                            DuelCardFrameKind.LINK -> "L" + slot.level
                            DuelCardFrameKind.XYZ -> "R" + slot.level
                            else -> "★" + slot.level
                        }
                    Text(
                        text = lvText,
                        style =
                            tightTextStyle(
                                color =
                                    if (slot.frameKind == DuelCardFrameKind.LINK) {
                                        EraDuelTheme.PlayerCyanBright
                                    } else {
                                        EraDuelTheme.GoldSoft
                                    },
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                            ),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (slot.xyzMaterials > 0) {
                        MiniBadge("✦" + slot.xyzMaterials, Color(0xE03A2708), EraDuelTheme.GoldGlow)
                    }
                    val totalC = slot.magicCounter + slot.evilCounter + slot.customCounter
                    if (totalC > 0) MiniBadge("C" + totalC, Color(0xE02D1065), EraDuelTheme.VioletAccent)
                    if (slot.isTuner) MiniBadge("调", Color(0xE00A2E44), EraDuelTheme.CyanSummon)
                    if (slot.touchable) MiniBadge("❤", Color(0xE055092A), EraDuelTheme.PinkTouch)
                }
            }

            // 中央状态/可操作悬浮徽标
            val statusTag: Pair<String, Color>? =
                when {
                    slot.negated -> "效果无效" to Color(0xFF9AA3BD)
                    slot.cannotActivate -> "发动不可" to Color(0xFFF59E0B)
                    slot.berserk -> "战狂" to EraDuelTheme.CrimsonAttack
                    slot.maxPart -> "MAX" to EraDuelTheme.GoldGlow
                    slot.isSelf && isBattlePhase && slot.canAttack -> "⚔ 攻击" to EraDuelTheme.CrimsonAttack
                    slot.isSelf && slot.canActivate -> "✦发动" to EraDuelTheme.GoldGlow
                    else -> null
                }
            statusTag?.let { (label, col) ->
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .clip(CARD_SHAPE_4)
                            .background(Color(0xE6080B19))
                            .border(0.85.dp, col, CARD_SHAPE_4)
                            .padding(horizontal = 5.dp, vertical = 1.5.dp),
                ) {
                    Text(text = label, style = tightTextStyle(col, 8.5.sp, FontWeight.Black))
                }
            }

            // 底部 ATK / DEF 星铁暗金读数条
            Row(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0x45060814), Color(0xF0070916)),
                            ),
                        )
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val atkColor =
                    when {
                        slot.atk > slot.baseAtk -> EraDuelTheme.StatBuff
                        slot.atk < slot.baseAtk -> EraDuelTheme.StatDebuff
                        else -> EraDuelTheme.StatNormal
                    }
                val defColor =
                    when {
                        slot.def > slot.baseDef -> EraDuelTheme.StatBuff
                        slot.def < slot.baseDef -> EraDuelTheme.StatDebuff
                        slot.isDefensePosition -> EraDuelTheme.StatDefHighlight
                        else -> EraDuelTheme.TextSecondary
                    }
                val isLink = slot.frameKind == DuelCardFrameKind.LINK
                Text(
                    text = formatCompactStat(slot.atk),
                    style = tightTextStyle(atkColor, 10.sp, FontWeight.Black, FontFamily.Monospace),
                    maxLines = 1,
                )
                if (!isLink) {
                    Text(
                        text = "/",
                        style = tightTextStyle(EraDuelTheme.GoldHairline, 9.sp),
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    Text(
                        text = formatCompactStat(slot.def),
                        style =
                            tightTextStyle(
                                defColor,
                                9.5.sp,
                                if (slot.isDefensePosition) FontWeight.Black else FontWeight.SemiBold,
                                FontFamily.Monospace,
                            ),
                        maxLines = 1,
                    )
                }
            }
        } else {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xDE070A16))
                        .padding(vertical = 1.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("里侧守备", style = tightTextStyle(EraDuelTheme.TextSecondary, 8.sp, FontWeight.Bold))
            }
        }
    }
}

@Composable
private fun MdMonsterZoneLockedSlot(modifier: Modifier) {
    Box(
        modifier =
            modifier
                .clip(CARD_SHAPE_6)
                .background(Color(0x78450918))
                .border(1.dp, EraDuelTheme.CrimsonAttack.copy(alpha = 0.80f), CARD_SHAPE_6),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawLine(EraDuelTheme.CrimsonAttack.copy(0.55f), Offset(6f, 6f), Offset(size.width - 6f, size.height - 6f), 2f)
            drawLine(EraDuelTheme.CrimsonAttack.copy(0.55f), Offset(size.width - 6f, 6f), Offset(6f, size.height - 6f), 2f)
        }
        Text("封锁", style = tightTextStyle(Color(0xFFFFB4C6), 9.sp, FontWeight.Bold))
    }
}

@Composable
private fun MdMonsterZoneEmptySlot(
    isSelf: Boolean,
    modifier: Modifier,
) {
    val emptyFill = if (isSelf) EraDuelTheme.ZoneEmptyFillSelf else EraDuelTheme.ZoneEmptyFillOpp
    val emptyBorder = if (isSelf) EraDuelTheme.ZoneEmptyBorderSelf else EraDuelTheme.ZoneEmptyBorderOpp
    Box(
        modifier =
            modifier
                .clip(CARD_SHAPE_6)
                .background(emptyFill)
                .border(0.8.dp, emptyBorder.copy(alpha = 0.72f), CARD_SHAPE_6),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawHsrEngravedEmptyZone(color = emptyBorder, isMonster = true)
        }
    }
}

// =============================================================================
// 2. 真·共享双 EX 怪兽区实卡槽（真实底层槽位 5 左 EX / 槽位 6 右 EX，全态渲染）
// =============================================================================

@Composable
internal fun MdExMonsterZoneCard(
    slot: DuelMonsterSlot?,
    zoneIndex: Int,
    extraActivatable: Boolean,
    gameDir: String?,
    isBattlePhase: Boolean,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float,
    foilMode: DuelFoilMode,
    superResEnabled: Boolean,
    superResEpoch: Int,
    isAttackTarget: Boolean,
    isAttackerSource: Boolean,
    onClickEmptyOpenExtra: () -> Unit,
    onClickMonster: (DuelMonsterSlot) -> Unit,
    modifier: Modifier = Modifier,
) {
    val exCode = if (zoneIndex == 0) "EX-L" else "EX-R"

    // 1. 空闲共享 EX 怪兽槽：全息浮空台座 + LINK 箭头，点击直开额外卡组 [800]
    if (slot == null || slot.isEmpty) {
        val activeCol = if (extraActivatable) EraDuelTheme.GoldGlow else EraDuelTheme.ExZoneGold
        Box(
            modifier =
                modifier
                    .clip(CARD_SHAPE_6)
                    .background(EraDuelTheme.ExZoneFill)
                    .clickable(onClick = onClickEmptyOpenExtra)
                    .drawWithContent {
                        drawContent()
                        val p = pulseProvider()
                        val s = sweepProvider()
                        if (extraActivatable) {
                            drawCometBorderGlow(
                                color = EraDuelTheme.GoldGlow,
                                sweepProgress = s,
                                pulseAlpha = p,
                                cornerDp = 6.dp,
                                strokeDp = 1.7.dp,
                            )
                        } else {
                            drawRoundRect(
                                color = EraDuelTheme.ExZoneBorder.copy(alpha = 0.50f + 0.18f * p),
                                cornerRadius = CornerRadius(6.dp.toPx()),
                                style = Stroke(width = 0.95.dp.toPx()),
                            )
                        }
                        drawExLinkChevrons(
                            color = activeCol.copy(alpha = if (extraActivatable) 0.85f else 0.36f),
                            activeDown = extraActivatable,
                            activeUp = false,
                        )
                    },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (extraActivatable) "✦ $exCode" else "◇ $exCode",
                style =
                    tightTextStyle(
                        color = if (extraActivatable) EraDuelTheme.GoldSoft else EraDuelTheme.ExZoneGold.copy(alpha = 0.78f),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                    ),
                maxLines = 1,
            )
        }
        return
    }

    // 2. 封锁态（使用不可区域）
    if (slot.locked) {
        MdMonsterZoneLockedSlot(modifier)
        return
    }

    // 3. 真实在场 EX 怪兽（支持攻击/守备/里侧/超量素材/指示物/调教/无效/攻击锁定）
    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (slot.hidden) 0 else slot.artId,
        altArt = slot.altArt,
        maxDim = EraDuelCardArtLoader.BOARD_ART_MAX_DIM,
        superResEpoch = superResEpoch,
    )
    val foilKind =
        if (slot.hidden) {
            DuelCardFoilKind.NONE
        } else {
            resolveCardFoilKind(
                mode = foilMode,
                frameKind = slot.frameKind,
                atk = slot.atk,
                level = slot.level,
                isPendulum = slot.isPendulum,
                isMaxPart = true,
                canActivateOrSummon = true,
            )
        }
    val teamGlow =
        when {
            isAttackTarget -> EraDuelTheme.CrimsonAttack
            isAttackerSource -> EraDuelTheme.CyanSummon
            slot.isSelf && isBattlePhase && slot.canAttack -> EraDuelTheme.CrimsonAttack
            slot.isSelf && slot.canActivate -> EraDuelTheme.GoldGlow
            slot.isSelf -> EraDuelTheme.ExZoneCyan
            else -> EraDuelTheme.OppRed
        }
    val ownerBadgeColor = if (slot.isSelf) EraDuelTheme.PlayerCyanBright else EraDuelTheme.OppRedBright

    Box(
        modifier =
            modifier
                .clip(CARD_SHAPE_6)
                .background(if (slot.isSelf) Color(0x9C0A152E) else Color(0x9C280A1A))
                .clickable { onClickMonster(slot) }
                .drawWithContent {
                    drawContent()
                    val p = pulseProvider()
                    val s = sweepProvider()
                    drawCometBorderGlow(
                        color = teamGlow,
                        sweepProgress = s,
                        pulseAlpha = p,
                        cornerDp = 6.dp,
                        strokeDp = 2.dp,
                    )
                    drawExLinkChevrons(
                        color = teamGlow.copy(alpha = 0.72f + 0.28f * p),
                        activeDown = slot.isSelf,
                        activeUp = !slot.isSelf,
                    )
                    if (isAttackTarget) {
                        drawHsrTargetReticle(pulseAlpha = p, sweepProgress = s)
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        val artContainerMod =
            if (slot.isDefensePosition) {
                Modifier
                    .fillMaxWidth(0.92f)
                    .fillMaxHeight(0.82f)
                    .clip(CARD_SHAPE_5)
                    .background(EraDuelTheme.frameBrushFor(slot.frameKind, slot.isPendulum))
                    .padding(1.5.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .background(EraDuelTheme.frameBrushFor(slot.frameKind, slot.isPendulum))
                    .padding(1.6.dp)
            }

        Box(
            modifier =
                artContainerMod.mdCardFoilOverlay(
                    foilKind = foilKind,
                    seed = ((slot.cardId * 0.023f) + zoneIndex * 0.37f) % 1f,
                    timeProvider = timeProvider,
                    cornerDp = 5.dp,
                    intensity = if (foilKind == DuelCardFoilKind.CRIMSON_25TH) 1.0f else 0.92f,
                ),
        ) {
            when {
                slot.hidden -> {
                    MdCardBackCanvas(modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4))
                }
                slot.isFaceDown && slot.isSelf -> {
                    Box(modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4)) {
                        MdCardBackCanvas(modifier = Modifier.fillMaxSize())
                        bmp?.let { b ->
                            Image(
                                bitmap = b.asImageBitmap(),
                                contentDescription = slot.name,
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                                filterQuality = FilterQuality.High,
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .alpha(0.46f)
                                        .ocgCardSuperRes(enabled = superResEnabled),
                            )
                        }
                    }
                }
                bmp != null -> {
                    Image(
                        bitmap = bmp!!.asImageBitmap(),
                        contentDescription = slot.name,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.TopCenter,
                        filterQuality = FilterQuality.High,
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .clip(CARD_SHAPE_4)
                                .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.78f),
                    )
                }
                else -> {
                    MdProceduralCardArtwork(
                        frameKind = slot.frameKind,
                        attribute = slot.attribute,
                        isPendulum = slot.isPendulum,
                        cardName = slot.name.ifBlank { "#" + slot.cardId },
                        compact = true,
                        modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4),
                    )
                }
            }

            if (slot.isDefensePosition && !slot.hidden) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 2.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xE009263D))
                            .border(0.65.dp, EraDuelTheme.StatDefHighlight, RoundedCornerShape(3.dp))
                            .padding(horizontal = 3.5.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = if (slot.isFaceDown) "里守" else "守",
                        style = tightTextStyle(EraDuelTheme.StatDefHighlight, 7.5.sp, FontWeight.Black),
                    )
                }
            }
        }

        if (!slot.hidden) {
            // 顶栏：阵营归属 + 属性星阶 + 超量素材/指示物/调整/调教角标
            Row(
                modifier =
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 3.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier =
                        Modifier
                            .clip(CARD_SHAPE_4)
                            .background(Color(0xE6070B18))
                            .border(0.6.dp, teamGlow, CARD_SHAPE_4)
                            .padding(horizontal = 3.5.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(5.5.dp)
                                .clip(CircleShape)
                                .background(EraDuelTheme.attributeColorFor(slot.attribute)),
                    )
                    Text(
                        text = if (slot.isSelf) "己" else "敌",
                        style = tightTextStyle(ownerBadgeColor, 7.5.sp, FontWeight.Black),
                    )
                    val lvCode =
                        when (slot.frameKind) {
                            DuelCardFrameKind.LINK -> "L${slot.level}"
                            DuelCardFrameKind.XYZ -> "R${slot.level}"
                            else -> "★${slot.level}"
                        }
                    Text(
                        text = lvCode,
                        style = tightTextStyle(EraDuelTheme.GoldSoft, 7.8.sp, FontWeight.Black, FontFamily.Monospace),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (slot.xyzMaterials > 0) {
                        MiniBadge("✦" + slot.xyzMaterials, Color(0xE03A2708), EraDuelTheme.GoldGlow)
                    }
                    val totalC = slot.magicCounter + slot.evilCounter + slot.customCounter
                    if (totalC > 0) MiniBadge("C" + totalC, Color(0xE02D1065), EraDuelTheme.VioletAccent)
                    if (slot.isTuner) MiniBadge("调", Color(0xE00A2E44), EraDuelTheme.CyanSummon)
                    if (slot.touchable) MiniBadge("❤", Color(0xE055092A), EraDuelTheme.PinkTouch)
                }
            }

            // 中央状态 / 可操作悬浮徽标
            val statusTag: Pair<String, Color>? =
                when {
                    slot.negated -> "效果无效" to Color(0xFF9AA3BD)
                    slot.cannotActivate -> "发动不可" to Color(0xFFF59E0B)
                    slot.berserk -> "战狂" to EraDuelTheme.CrimsonAttack
                    slot.isSelf && isBattlePhase && slot.canAttack -> "⚔ 攻击" to EraDuelTheme.CrimsonAttack
                    slot.isSelf && slot.canActivate -> "✦发动" to EraDuelTheme.GoldGlow
                    else -> null
                }
            statusTag?.let { (label, col) ->
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .clip(CARD_SHAPE_4)
                            .background(Color(0xE6080B19))
                            .border(0.85.dp, col, CARD_SHAPE_4)
                            .padding(horizontal = 4.5.dp, vertical = 1.dp),
                ) {
                    Text(text = label, style = tightTextStyle(col, 8.sp, FontWeight.Black))
                }
            }

            // 底部 ATK / DEF 暗金读数条
            Row(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color(0x45050814), Color(0xF2060916))))
                        .padding(horizontal = 4.dp, vertical = 1.8.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val atkColor =
                    when {
                        slot.atk > slot.baseAtk -> EraDuelTheme.StatBuff
                        slot.atk < slot.baseAtk -> EraDuelTheme.StatDebuff
                        else -> EraDuelTheme.StatNormal
                    }
                val defColor =
                    when {
                        slot.def > slot.baseDef -> EraDuelTheme.StatBuff
                        slot.def < slot.baseDef -> EraDuelTheme.StatDebuff
                        slot.isDefensePosition -> EraDuelTheme.StatDefHighlight
                        else -> EraDuelTheme.TextSecondary
                    }
                val isLink = slot.frameKind == DuelCardFrameKind.LINK
                Text(
                    text = formatCompactStat(slot.atk),
                    style = tightTextStyle(atkColor, 9.5.sp, FontWeight.Black, FontFamily.Monospace),
                    maxLines = 1,
                )
                if (!isLink) {
                    Text(
                        text = "/",
                        style = tightTextStyle(EraDuelTheme.GoldHairline, 8.5.sp),
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    Text(
                        text = formatCompactStat(slot.def),
                        style =
                            tightTextStyle(
                                defColor,
                                9.sp,
                                if (slot.isDefensePosition) FontWeight.Black else FontWeight.SemiBold,
                                FontFamily.Monospace,
                            ),
                        maxLines = 1,
                    )
                }
            }
        } else {
            // 对手里侧守备 EX 怪
            Box(
                modifier =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(2.5.dp)
                        .clip(CARD_SHAPE_4)
                        .background(Color(0xE6070B18))
                        .border(0.6.dp, teamGlow, CARD_SHAPE_4)
                        .padding(horizontal = 3.5.dp, vertical = 1.dp),
            ) {
                Text(
                    text = if (slot.isSelf) "己·EX" else "敌·EX",
                    style = tightTextStyle(ownerBadgeColor, 7.5.sp, FontWeight.Black),
                )
            }
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xDE070A16))
                        .padding(vertical = 1.5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("里侧守备", style = tightTextStyle(EraDuelTheme.TextSecondary, 7.8.sp, FontWeight.Bold))
            }
        }
    }
}

// =============================================================================
// 3. 星铁 × MD 魔陷区卡槽（含镜碎/红碎 + GPU 超分）
// =============================================================================

@Composable
internal fun MdSpellTrapZoneCard(
    slot: DuelSpellTrapSlot,
    gameDir: String?,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float = sweepProvider,
    foilMode: DuelFoilMode = DuelFoilMode.AUTO_PRESTIGE,
    superResEnabled: Boolean = true,
    superResEpoch: Int = 0,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val emptyFill = if (slot.isSelf) EraDuelTheme.ZoneEmptyFillSelf else EraDuelTheme.ZoneEmptyFillOpp
    val emptyBorder = if (slot.isSelf) EraDuelTheme.ZoneEmptyBorderSelf else EraDuelTheme.ZoneEmptyBorderOpp

    if (slot.isEmpty) {
        Box(
            modifier =
                modifier
                    .clip(CARD_SHAPE_5)
                    .background(emptyFill.copy(alpha = 0.28f))
                    .border(0.75.dp, emptyBorder.copy(alpha = 0.56f), CARD_SHAPE_5),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawHsrEngravedEmptyZone(color = emptyBorder.copy(alpha = 0.65f), isMonster = false)
            }
        }
        return
    }

    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = if (slot.hidden) 0 else slot.artId,
        altArt = slot.altArt,
        maxDim = EraDuelCardArtLoader.BOARD_ART_MAX_DIM,
        superResEpoch = superResEpoch,
    )

    val foilKind =
        if (slot.hidden || slot.isFaceDown) {
            DuelCardFoilKind.NONE
        } else {
            resolveCardFoilKind(
                mode = foilMode,
                frameKind = slot.frameKind,
                atk = 0,
                level = 0,
                isPendulum = slot.isPendulum,
                canActivateOrSummon = slot.canActivate,
            )
        }
    val cardSeed = ((slot.cardId * 0.0191f) + slot.slot * 0.19f + if (slot.isSelf) 0.31f else 0.77f) % 1f
    val glowColor = if (slot.isSelf && slot.canActivate) EraDuelTheme.GoldGlow else null
    val baseBorder =
        if (slot.hidden) Color(0x7094A3B8) else EraDuelTheme.frameAccentFor(slot.frameKind).copy(alpha = 0.88f)

    Box(
        modifier =
            modifier
                .clip(CARD_SHAPE_5)
                .background(EraDuelTheme.frameBrushFor(slot.frameKind, slot.isPendulum))
                .clickable(onClick = onClick)
                .drawWithContent {
                    drawContent()
                    if (glowColor != null) {
                        drawCometBorderGlow(
                            color = glowColor,
                            sweepProgress = sweepProvider(),
                            pulseAlpha = pulseProvider(),
                            cornerDp = 5.dp,
                            strokeDp = 1.9.dp,
                        )
                    } else {
                        drawRoundRect(
                            color = baseBorder,
                            cornerRadius = CornerRadius(5.dp.toPx()),
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                }
                .padding(1.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            slot.hidden -> {
                MdCardBackCanvas(modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4))
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Color(0xD4070916))
                            .padding(vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("盖卡", style = tightTextStyle(EraDuelTheme.TextSecondary, 7.5.sp, FontWeight.Bold))
                }
            }
            slot.isFaceDown && slot.isSelf -> {
                Box(modifier = Modifier.fillMaxSize().clip(CARD_SHAPE_4)) {
                    MdCardBackCanvas(modifier = Modifier.fillMaxSize())
                    bmp?.let { b ->
                        Image(
                            bitmap = b.asImageBitmap(),
                            contentDescription = slot.name,
                            contentScale = ContentScale.Crop,
                            filterQuality = FilterQuality.High,
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .alpha(0.46f)
                                    .ocgCardSuperRes(enabled = superResEnabled),
                        )
                    }
                }
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Color(0xE6070A18))
                            .padding(horizontal = 2.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (slot.canActivate) "✦" + slot.name else "里·" + slot.name,
                        style =
                            tightTextStyle(
                                if (slot.canActivate) EraDuelTheme.GoldGlow else EraDuelTheme.TextPrimary,
                                7.5.sp,
                                FontWeight.Bold,
                            ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            else -> {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .clip(CARD_SHAPE_4)
                            .mdCardFoilOverlay(
                                foilKind = foilKind,
                                seed = cardSeed,
                                timeProvider = timeProvider,
                                cornerDp = 4.dp,
                                intensity = 0.84f,
                            ),
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp!!.asImageBitmap(),
                            contentDescription = slot.name,
                            contentScale = ContentScale.Crop,
                            filterQuality = FilterQuality.High,
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .ocgCardSuperRes(enabled = superResEnabled),
                        )
                    } else {
                        MdProceduralCardArtwork(
                            frameKind = slot.frameKind,
                            attribute = DuelAttribute.NONE,
                            isPendulum = slot.isPendulum,
                            cardName = slot.name.ifBlank { slot.frameKind.label },
                            compact = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Color(0xE6070A18))
                            .padding(horizontal = 3.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = slot.name.ifBlank { slot.frameKind.label },
                        style =
                            tightTextStyle(
                                if (slot.canActivate) EraDuelTheme.GoldGlow else EraDuelTheme.TextPrimary,
                                7.5.sp,
                                FontWeight.Bold,
                            ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (slot.negated) {
                    MiniBadge("无效", Color(0xE01E293B), Color(0xFF94A3B8), Modifier.align(Alignment.TopEnd).padding(2.dp))
                }
                val totalC = slot.magicCounter + slot.evilCounter + slot.customCounter
                if (totalC > 0) {
                    MiniBadge("C" + totalC, Color(0xE02E1065), EraDuelTheme.VioletAccent, Modifier.align(Alignment.TopStart).padding(2.dp))
                }
            }
        }
    }
}

// =============================================================================
// 4. 星铁 × MD 旗舰大手牌（全出血超分 + 真 AGSL 镜碎/红碎 + 鎏金光锥卡框）
// =============================================================================

@Composable
internal fun MdHandCardTile(
    card: DuelPileCard,
    gameDir: String?,
    pulseProvider: () -> Float,
    sweepProvider: () -> Float,
    timeProvider: () -> Float = sweepProvider,
    foilMode: DuelFoilMode = DuelFoilMode.AUTO_PRESTIGE,
    superResEnabled: Boolean = true,
    superResEpoch: Int = 0,
    cardWidth: Dp = 72.dp,
    cardHeight: Dp = 98.dp,
    onClick: () -> Unit,
) {
    val bmp by rememberDuelCardBitmap(
        gameDir = gameDir,
        artId = card.artId,
        altArt = card.altArt,
        maxDim = EraDuelCardArtLoader.BOARD_ART_MAX_DIM,
        superResEpoch = superResEpoch,
    )

    val foilKind =
        resolveCardFoilKind(
            mode = foilMode,
            frameKind = card.frameKind,
            atk = card.atk,
            level = card.level,
            isPendulum = card.isPendulum,
            isMaxPart = card.canMaxSummon,
            canActivateOrSummon = card.canActivate || card.canSummon,
        )
    val cardSeed = ((card.cardId * 0.0137f) + card.index * 0.17f) % 1f

    val actionGlow: Color? =
        when {
            card.canMaxSummon -> EraDuelTheme.CrimsonAttack
            card.canActivate -> EraDuelTheme.GoldGlow
            card.canSummon -> EraDuelTheme.CyanSummon
            else -> null
        }

    val actionTag: String? =
        when {
            card.canMaxSummon -> "MAX!"
            card.canActivate -> "发动"
            card.canSummon -> "召唤"
            card.isRevealed -> "公开"
            else -> null
        }

    val frameAccent =
        if (foilKind == DuelCardFoilKind.CRIMSON_25TH) {
            EraDuelTheme.Crimson25thRuby
        } else {
            EraDuelTheme.frameAccentFor(card.frameKind)
        }

    Box(
        modifier =
            Modifier
                .width(cardWidth)
                .height(cardHeight)
                .clip(CARD_SHAPE_6)
                .background(EraDuelTheme.frameBrushFor(card.frameKind, card.isPendulum))
                .clickable(onClick = onClick)
                .drawWithContent {
                    drawContent()
                    val s = sweepProvider()
                    val p = pulseProvider()
                    if (actionGlow != null) {
                        drawCometBorderGlow(
                            color = actionGlow,
                            sweepProgress = s,
                            pulseAlpha = p,
                            cornerDp = 6.dp,
                            strokeDp = 2.2.dp,
                        )
                    } else if (foilKind == DuelCardFoilKind.CRIMSON_25TH) {
                        drawCometBorderGlow(
                            color = EraDuelTheme.Crimson25thRuby,
                            sweepProgress = s,
                            pulseAlpha = p * 0.7f,
                            cornerDp = 6.dp,
                            strokeDp = 1.4.dp,
                        )
                    } else {
                        drawRoundRect(
                            color = frameAccent.copy(alpha = 0.88f),
                            cornerRadius = CornerRadius(6.dp.toPx()),
                            style = Stroke(width = 1.dp.toPx()),
                        )
                    }
                }
                .padding(1.8.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .clip(CARD_SHAPE_5)
                    .background(Color(0xFF0A0D1C))
                    .mdCardFoilOverlay(
                        foilKind = foilKind,
                        seed = cardSeed,
                        timeProvider = timeProvider,
                        cornerDp = 5.dp,
                        intensity = if (foilKind == DuelCardFoilKind.CRIMSON_25TH) 1.02f else 0.92f,
                    ),
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = card.name,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.TopCenter,
                    filterQuality = FilterQuality.High,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .ocgCardSuperRes(enabled = superResEnabled, sharpness = 0.76f, vibrance = 0.09f),
                )
            } else {
                MdProceduralCardArtwork(
                    frameKind = card.frameKind,
                    attribute = card.attribute,
                    isPendulum = card.isPendulum,
                    cardName = card.name.ifBlank { "#" + card.cardId },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // 左上：星级属性 / 魔陷徽章
            if (card.frameKind.isMonster) {
                Row(
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(2.5.dp)
                            .clip(RoundedCornerShape(3.5.dp))
                            .background(Color(0xDF070A16))
                            .border(0.5.dp, EraDuelTheme.GoldHairline, RoundedCornerShape(3.5.dp))
                            .padding(horizontal = 3.5.dp, vertical = 1.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(5.5.dp)
                                .clip(CircleShape)
                                .background(EraDuelTheme.attributeColorFor(card.attribute)),
                    )
                    Text(
                        text = card.level.toString(),
                        style = tightTextStyle(EraDuelTheme.GoldSoft, 8.sp, FontWeight.Black, FontFamily.Monospace),
                    )
                }
            } else {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(2.5.dp)
                            .clip(RoundedCornerShape(3.5.dp))
                            .background(Color(0xDF070A16))
                            .border(0.5.dp, EraDuelTheme.frameColorFor(card.frameKind).copy(0.65f), RoundedCornerShape(3.5.dp))
                            .padding(horizontal = 3.5.dp, vertical = 1.5.dp),
                ) {
                    Text(
                        text = if (card.frameKind == DuelCardFrameKind.SPELL) "魔" else "陷",
                        style = tightTextStyle(EraDuelTheme.frameColorFor(card.frameKind), 8.sp, FontWeight.Black),
                    )
                }
            }

            // 右上：可操作高亮角标
            actionTag?.let { tag ->
                val tagColor = actionGlow ?: EraDuelTheme.TextSecondary
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.5.dp)
                            .clip(RoundedCornerShape(3.5.dp))
                            .background(Color(0xEE080B18))
                            .border(0.8.dp, tagColor, RoundedCornerShape(3.5.dp))
                            .padding(horizontal = 4.dp, vertical = 1.5.dp),
                ) {
                    Text(text = tag, style = tightTextStyle(tagColor, 7.5.sp, FontWeight.Black))
                }
            }

            // 底部：黑曜磨砂渐变卡名与攻击力
            Column(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0x00050712), Color(0xDC060916), Color(0xF6050711)),
                            ),
                        )
                        .padding(start = 3.dp, end = 3.dp, top = 8.dp, bottom = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = card.name.ifBlank { "#" + card.cardId },
                    style = tightTextStyle(EraDuelTheme.TextPrimary, 8.2.sp, FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (card.frameKind.isMonster) {
                    Text(
                        text = "ATK " + formatCompactStat(card.atk),
                        style = tightTextStyle(EraDuelTheme.GoldSoft, 7.8.sp, FontWeight.Black, FontFamily.Monospace),
                        maxLines = 1,
                    )
                } else {
                    Text(
                        text = card.frameKind.label,
                        style = tightTextStyle(EraDuelTheme.frameColorFor(card.frameKind), 7.5.sp, FontWeight.Bold),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// =============================================================================
// 5. 星铁高定缺图矢量星轨卡面（魔法阵 / 虚数陷阱 / 属性星芒纹章）
// =============================================================================

@Composable
internal fun MdProceduralCardArtwork(
    frameKind: DuelCardFrameKind,
    attribute: DuelAttribute,
    isPendulum: Boolean,
    cardName: String,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val accent = EraDuelTheme.frameAccentFor(frameKind)
    val attrCol = if (frameKind.isMonster) EraDuelTheme.attributeColorFor(attribute) else accent

    Box(
        modifier =
            modifier.background(
                Brush.radialGradient(
                    listOf(accent.copy(alpha = 0.36f), Color(0xFF0C1024), Color(0xFF050711)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * 0.5f
            val cy = size.height * if (compact) 0.45f else 0.43f
            val r = minOf(size.width, size.height) * 0.35f

            when (frameKind) {
                DuelCardFrameKind.SPELL -> {
                    drawCircle(accent.copy(alpha = 0.72f), r, Offset(cx, cy), style = Stroke(1.2.dp.toPx()))
                    drawCircle(EraDuelTheme.GoldMetallic.copy(alpha = 0.42f), r * 0.72f, Offset(cx, cy), style = Stroke(0.8.dp.toPx()))
                    for (rot in listOf(0f, 60f)) {
                        rotate(rot, Offset(cx, cy)) {
                            val tri =
                                Path().apply {
                                    for (i in 0 until 3) {
                                        val a = (i * 120.0 * PI / 180.0).toFloat()
                                        val px = cx + cos(a) * r * 0.90f
                                        val py = cy + sin(a) * r * 0.90f
                                        if (i == 0) moveTo(px, py) else lineTo(px, py)
                                    }
                                    close()
                                }
                            drawPath(tri, Color(0xFF7AF2D0).copy(alpha = 0.58f), style = Stroke(1.dp.toPx()))
                        }
                    }
                    drawHsrStarlight(Offset(cx, cy), r * 0.36f, EraDuelTheme.GoldGlow, alpha = 0.75f, withHalo = true)
                }
                DuelCardFrameKind.TRAP -> {
                    for (k in 0 until 3) {
                        val rr = r * (1f - k * 0.26f)
                        rotate(k * 28f, Offset(cx, cy)) {
                            val dia =
                                Path().apply {
                                    moveTo(cx, cy - rr)
                                    lineTo(cx + rr * 0.85f, cy)
                                    lineTo(cx, cy + rr)
                                    lineTo(cx - rr * 0.85f, cy)
                                    close()
                                }
                            drawPath(dia, Color(0xFFF687C7).copy(alpha = 0.72f - k * 0.16f), style = Stroke(1.1.dp.toPx()))
                        }
                    }
                    drawHsrStarlight(Offset(cx, cy), r * 0.32f, EraDuelTheme.GoldSoft, alpha = 0.75f, withHalo = true)
                }
                else -> {
                    drawCircle(
                        Brush.radialGradient(listOf(attrCol.copy(alpha = 0.48f), Color.Transparent), Offset(cx, cy), r * 1.45f),
                        r * 1.45f,
                        Offset(cx, cy),
                    )
                    drawCircle(EraDuelTheme.GoldMetallic.copy(alpha = 0.42f), r * 0.92f, Offset(cx, cy), style = Stroke(0.9.dp.toPx()))
                    drawHsrStarlight(Offset(cx, cy), r * 0.72f, attrCol, alpha = 0.80f, withHalo = true)
                    if (isPendulum) {
                        drawLine(
                            EraDuelTheme.FrameSpell,
                            Offset(0f, size.height * 0.56f),
                            Offset(size.width, size.height * 0.56f),
                            1.4.dp.toPx(),
                        )
                    }
                }
            }
        }
        if (!compact) {
            Text(
                text = cardName,
                style =
                    tightTextStyle(
                        color = EraDuelTheme.TextPrimary,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Serif,
                        shadow = Shadow(Color.Black, Offset(0f, 1f), 5f),
                    ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

// =============================================================================
// 6. 公共卡片绘制原语（彗星流光框 / 星铁空槽纹 / EX LINK 箭头 / 星铁锁定准星）
// =============================================================================

private fun DrawScope.drawCometBorderGlow(
    color: Color,
    sweepProgress: Float,
    pulseAlpha: Float,
    cornerDp: Dp,
    strokeDp: Dp,
) {
    val cr = CornerRadius(cornerDp.toPx())
    drawRoundRect(
        color = color.copy(alpha = 0.32f + 0.30f * pulseAlpha),
        cornerRadius = cr,
        style = Stroke(width = (strokeDp + 1.5.dp).toPx()),
    )
    rotate(degrees = sweepProgress * 360f, pivot = center) {
        drawRoundRect(
            brush =
                Brush.sweepGradient(
                    colorStops =
                        arrayOf(
                            0.0f to color.copy(alpha = 0.14f),
                            0.20f to color,
                            0.28f to EraDuelTheme.GoldSoft,
                            0.36f to color,
                            0.55f to color.copy(alpha = 0.14f),
                            0.78f to color.copy(alpha = 0.85f),
                            0.86f to Color.White.copy(alpha = 0.92f),
                            1.0f to color.copy(alpha = 0.14f),
                        ),
                    center = center,
                ),
            cornerRadius = cr,
            style = Stroke(width = strokeDp.toPx()),
        )
    }
}

/** EX 连接怪兽区边缘上下向 LINK 能量箭头刻度。 */
private fun DrawScope.drawExLinkChevrons(
    color: Color,
    activeDown: Boolean,
    activeUp: Boolean,
) {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val s = 4.2.dp.toPx()

    // 下向 LINK 箭头（指向己方主怪兽区）
    val downCol = if (activeDown) EraDuelTheme.GoldGlow else color.copy(alpha = 0.35f)
    val downArrow =
        Path().apply {
            moveTo(cx, h - 1.dp.toPx())
            lineTo(cx - s, h - s * 1.4f)
            lineTo(cx + s, h - s * 1.4f)
            close()
        }
    drawPath(downArrow, color = downCol)

    // 上向 LINK 箭头（指向对方主怪兽区）
    val upCol = if (activeUp) EraDuelTheme.OppRedBright else color.copy(alpha = 0.35f)
    val upArrow =
        Path().apply {
            moveTo(cx, 1.dp.toPx())
            lineTo(cx - s, s * 1.4f)
            lineTo(cx + s, s * 1.4f)
            close()
        }
    drawPath(upArrow, color = upCol)
}

/** 星铁建筑感空卡槽精雕底纹（鎏金微角标 + 星轨双剑 / 双棱钻）。 */
private fun DrawScope.drawHsrEngravedEmptyZone(
    color: Color,
    isMonster: Boolean,
) {
    val len = minOf(size.width, size.height) * 0.22f
    val stroke = 1.25.dp.toPx()
    val p = 3.dp.toPx()
    val w = size.width
    val h = size.height
    val goldCorner = EraDuelTheme.GoldMetallic.copy(alpha = 0.42f)

    // 四角精微折线
    drawLine(color, Offset(p, p), Offset(p + len, p), stroke)
    drawLine(color, Offset(p, p), Offset(p, p + len), stroke)
    drawLine(goldCorner, Offset(w - p, p), Offset(w - p - len, p), stroke)
    drawLine(goldCorner, Offset(w - p, p), Offset(w - p, p + len), stroke)
    drawLine(goldCorner, Offset(p, h - p), Offset(p + len, h - p), stroke)
    drawLine(goldCorner, Offset(p, h - p), Offset(p, h - p - len), stroke)
    drawLine(color, Offset(w - p, h - p), Offset(w - p - len, h - p), stroke)
    drawLine(color, Offset(w - p, h - p), Offset(w - p, h - p - len), stroke)

    val cx = w * 0.5f
    val cy = h * 0.5f
    val markColor = color.copy(alpha = 0.24f)
    if (isMonster) {
        val r = minOf(w, h) * 0.25f
        drawLine(markColor, Offset(cx - r, cy - r), Offset(cx + r, cy + r), 1.2.dp.toPx(), StrokeCap.Round)
        drawLine(markColor, Offset(cx + r, cy - r), Offset(cx - r, cy + r), 1.2.dp.toPx(), StrokeCap.Round)
        drawCircle(EraDuelTheme.GoldMetallic.copy(alpha = 0.22f), r * 0.68f, Offset(cx, cy), style = Stroke(0.9.dp.toPx()))
        drawHsrStarlight(Offset(cx, cy), r * 0.24f, EraDuelTheme.GoldMetallic, alpha = 0.28f, withHalo = false)
    } else {
        val r = minOf(w, h) * 0.26f
        val dia =
            Path().apply {
                moveTo(cx, cy - r)
                lineTo(cx + r * 1.4f, cy)
                lineTo(cx, cy + r)
                lineTo(cx - r * 1.4f, cy)
                close()
            }
        drawPath(dia, markColor, style = Stroke(0.95.dp.toPx()))
        drawHsrStarlight(Offset(cx, cy), r * 0.26f, EraDuelTheme.GoldMetallic, alpha = 0.26f, withHalo = false)
    }
}

private fun DrawScope.drawHsrTargetReticle(
    pulseAlpha: Float,
    sweepProgress: Float,
) {
    val cx = size.width * 0.5f
    val cy = size.height * 0.5f
    val r = minOf(size.width, size.height) * (0.28f + 0.05f * pulseAlpha)
    val col = EraDuelTheme.CrimsonAttack.copy(alpha = 0.72f + 0.28f * pulseAlpha)
    rotate(degrees = sweepProgress * 360f, pivot = Offset(cx, cy)) {
        drawCircle(col, r, Offset(cx, cy), style = Stroke(2.2.dp.toPx()))
        val tick = r * 0.52f
        drawLine(EraDuelTheme.GoldSoft, Offset(cx - r - tick * 0.45f, cy), Offset(cx - r + tick * 0.45f, cy), 2.2.dp.toPx())
        drawLine(EraDuelTheme.GoldSoft, Offset(cx + r - tick * 0.45f, cy), Offset(cx + r + tick * 0.45f, cy), 2.2.dp.toPx())
        drawLine(EraDuelTheme.GoldSoft, Offset(cx, cy - r - tick * 0.45f), Offset(cx, cy - r + tick * 0.45f), 2.2.dp.toPx())
        drawLine(EraDuelTheme.GoldSoft, Offset(cx, cy + r - tick * 0.45f), Offset(cx, cy + r + tick * 0.45f), 2.2.dp.toPx())
    }
}

@Composable
private fun MiniBadge(
    text: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .clip(RoundedCornerShape(3.5.dp))
                .background(bg)
                .border(0.55.dp, fg.copy(alpha = 0.75f), RoundedCornerShape(3.5.dp))
                .padding(horizontal = 3.5.dp, vertical = 1.dp),
    ) {
        Text(text = text, style = tightTextStyle(fg, 7.5.sp, FontWeight.Black))
    }
}

internal fun formatCompactStat(value: Int): String =
    when {
        value < 0 -> "?"
        value >= 100_000 -> (value / 1000).toString() + "k"
        else -> value.toString()
    }
