@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "MatchingDeclarationName",
)

package com.mistbell.tavern.v3.feature.era.ocg

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.duel.EraDuelTheme
import com.mistbell.tavern.v3.feature.era.duel.drawHsrStarlight
import com.mistbell.tavern.v3.feature.era.duel.hsrBevelGlass
import com.mistbell.tavern.v3.feature.era.duel.tightTextStyle
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.parseHexColor
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 星铁风格指令矢量图标语义分类（12 类精绘矢量原语，比系统 Emoji 统一锐利 10 倍）。 */
internal enum class OcgActionGlyphKind {
    HEART_CARESS, // 爱抚 / 胸 / 亲密 / 接受
    LIPS_KISS, // 吻 / 口交 / 舔 / 唇
    HAND_TOUCH, // 摸头 / 抚摸 / 牵手 / 手淫 / 屁股
    EMBRACE_HUG, // 拥抱 / 陪睡 / 顺从 / 依偎
    DRESS_CLOTHES, // 下着姿 / 全裸姿 / 连衣裙 / 缎带 / 换装 / 脱衣
    POSITION_DEEP, // 正常位 / 后背 / 骑乘 / 座位 / 插入 / 体位
    TOY_ITEM, // 跳蛋 / 振动 / 道具 / 项圈 / 束缚
    DOMINATE_FLIP, // 取回主导位 / 反推 / 推倒 / 逆推
    BREAK_FREE, // 挣脱 / 推开 / 拒绝 / 起床 / 返回 / 解除
    EYE_VIEW, // 视角 / 观察 / 确认 / 熟人位置 / 切换
    CHAT_TALK, // 会话 / 说话 / 耳语 / 早安 / 回应
    STAR_DEFAULT, // 通用星芒
}

/** 自动根据指令文字解析语义图标与默认主题色。 */
internal fun resolveOcgActionGlyph(
    rawLabel: String,
    defaultAccent: Color,
): Pair<OcgActionGlyphKind, Color> {
    val l = rawLabel.trim()
    return when {
        l.contains("主导") || l.contains("反推") || l.contains("反客") || l.contains("推倒") ->
            OcgActionGlyphKind.DOMINATE_FLIP to EraDuelTheme.GoldGlow
        l.contains("挣脱") || l.contains("推开") || l.contains("拒绝") || l.contains("解除") ||
            l.contains("起床") || l.contains("放弃") || l.contains("取消") || l.contains("返回") ->
            OcgActionGlyphKind.BREAK_FREE to EraDuelTheme.CrimsonAttack
        l.contains("正常位") || l.contains("后背") || l.contains("骑乘") || l.contains("座位") ||
            l.contains("面对面") || l.contains("背面") || l.contains("立位") || l.contains("屈曲") ||
            l.contains("侧位") || l.contains("体位") || l.contains("插入") || l.contains("抽插") ||
            l.contains("素股") || l.contains("中出") || l.contains("肛") ->
            OcgActionGlyphKind.POSITION_DEEP to EraDuelTheme.CrimsonAttack
        l.contains("吻") || l.contains("唇") || l.contains("口交") || l.contains("舔") || l.contains("嘴") || l.contains("含") ->
            OcgActionGlyphKind.LIPS_KISS to EraDuelTheme.PinkTouch
        l.contains("下着") || l.contains("全裸") || l.contains("裸") || l.contains("脱") ||
            l.contains("裙") || l.contains("衣") || l.contains("缎带") || l.contains("丝袜") ||
            l.contains("鞋") || l.contains("帽") || l.contains("服") || l.contains("换装") || l.contains("姿") ->
            OcgActionGlyphKind.DRESS_CLOTHES to EraDuelTheme.GoldMetallic
        l.contains("胸") || l.contains("乳") || l.contains("秘处") || l.contains("爱抚") ||
            l.contains("揉") || l.contains("接受") || l.contains("答应") ->
            OcgActionGlyphKind.HEART_CARESS to EraDuelTheme.PinkTouch
        l.contains("拥抱") || l.contains("抱") || l.contains("顺从") || l.contains("任凭") ||
            l.contains("陪睡") || l.contains("膝枕") || l.contains("继续睡") ->
            OcgActionGlyphKind.EMBRACE_HUG to EraDuelTheme.VioletAccent
        l.contains("视角") || l.contains("視点") || l.contains("观察") || l.contains("位置") ||
            l.contains("切換") || l.contains("切换") || l.contains("确认") || l.contains("查看") ->
            OcgActionGlyphKind.EYE_VIEW to EraDuelTheme.PlayerCyan
        l.contains("摸") || l.contains("手") || l.contains("屁股") || l.contains("臀") ||
            l.contains("指") || l.contains("发") || l.contains("头") || l.contains("牵") || l.contains("侍奉") ->
            OcgActionGlyphKind.HAND_TOUCH to EraDuelTheme.PlayerCyanBright
        l.contains("跳蛋") || l.contains("振动") || l.contains("道具") || l.contains("项圈") ||
            l.contains("眼罩") || l.contains("绳") || l.contains("药") ->
            OcgActionGlyphKind.TOY_ITEM to EraDuelTheme.VioletAccent
        l.contains("会话") || l.contains("聊天") || l.contains("说话") || l.contains("耳语") ||
            l.contains("早安") || l.contains("打招呼") || l.contains("回答") ->
            OcgActionGlyphKind.CHAT_TALK to EraDuelTheme.EmeraldOk
        else -> OcgActionGlyphKind.STAR_DEFAULT to defaultAccent
    }
}

/** 清洗指令短名（去掉括号/前缀符号，用于小图标下方紧凑清晰展示）。 */
internal fun formatCompactIconLabel(raw: String): String =
    raw.trim()
        .removeSurrounding("[", "]")
        .removeSurrounding("［", "］")
        .removeSurrounding("【", "】")
        .removeSurrounding("<", ">")
        .removeSurrounding("＜", "＞")
        .replace("助手視点にする", "助手视角")
        .replace("上上次调教指令：", "")
        .replace("上上次调教指令:", "")
        .replace("上次调教指令：", "")
        .replace("上次调教指令:", "")
        .trim()

// =============================================================================
// 1. 触摸怪兽 / 接触调教：无外框精巧小图标方格（54dp 紧凑尺寸，一屏可看 15~20 个）
// =============================================================================

@Composable
internal fun OcgCompactIconTile(
    item: TurnButtonItem,
    highlighted: Boolean,
    defaultAccent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tileHeight: Dp = 54.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val cleanLabel = remember(item.label) { formatCompactIconLabel(item.label) }
    val parsedColor = parseHexColor(item.color)
    val (glyph, semanticColor) = remember(cleanLabel, defaultAccent) { resolveOcgActionGlyph(cleanLabel, defaultAccent) }
    val accent =
        when {
            highlighted -> EraDuelTheme.PinkTouch
            parsedColor != null && !isNearWhiteColor(parsedColor) -> parsedColor
            else -> semanticColor
        }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(tileHeight)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.90f)
                .hsrBevelGlass(
                    cutDp = 6.dp,
                    backgroundBrush =
                        if (highlighted) {
                            Brush.verticalGradient(listOf(accent.copy(alpha = 0.30f), Color(0xCC160F24)))
                        } else {
                            Brush.verticalGradient(listOf(Color(0xA61A1B32), Color(0xBD0D0E1E)))
                        },
                    borderBrush =
                        Brush.verticalGradient(
                            listOf(
                                accent.copy(alpha = if (highlighted) 0.95f else 0.56f),
                                Color(0x20FFFFFF),
                            ),
                        ),
                    borderWidth = if (highlighted) 1.05.dp else 0.7.dp,
                    accentRim = accent,
                    showSpecular = highlighted,
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 4.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
        ) {
            Box(
                modifier = Modifier.size(23.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush =
                            Brush.radialGradient(
                                listOf(accent.copy(alpha = if (highlighted) 0.36f else 0.20f), Color.Transparent),
                                center = Offset(size.width * 0.5f, size.height * 0.5f),
                                radius = size.minDimension * 0.62f,
                            ),
                        radius = size.minDimension * 0.62f,
                    )
                    drawOcgActionGlyph(kind = glyph, color = accent)
                }
            }
            Text(
                text = cleanLabel,
                style =
                    tightTextStyle(
                        color = if (highlighted) Color.White else StigmaPalette.TextPrimary,
                        fontSize = 9.5.sp,
                        fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
                    ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// =============================================================================
// 2. 早晨逆推 / 事件演出：精巧悬浮星铁图标徽章按钮（替代巨型长条选项表）
// =============================================================================

@Composable
internal fun OcgEventIconMedallion(
    item: TurnButtonItem,
    defaultAccent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tileWidth: Dp = 76.dp,
    tileHeight: Dp = 64.dp,
) {
    val interaction = remember { MutableInteractionSource() }
    val cleanLabel = remember(item.label) { formatCompactIconLabel(item.label) }
    val parsedColor = parseHexColor(item.color)
    val (glyph, semanticColor) = remember(cleanLabel, defaultAccent) { resolveOcgActionGlyph(cleanLabel, defaultAccent) }
    val accent =
        when {
            parsedColor != null && !isNearWhiteColor(parsedColor) -> parsedColor
            else -> semanticColor
        }
    val isHot =
        glyph == OcgActionGlyphKind.HEART_CARESS ||
            glyph == OcgActionGlyphKind.DOMINATE_FLIP ||
            glyph == OcgActionGlyphKind.LIPS_KISS

    Box(
        modifier =
            modifier
                .width(tileWidth)
                .height(tileHeight)
                .stigmaPressScale(interactionSource = interaction, pressedScale = 0.90f)
                .hsrBevelGlass(
                    cutDp = 8.dp,
                    backgroundBrush =
                        if (isHot) {
                            Brush.verticalGradient(listOf(accent.copy(alpha = 0.28f), Color(0xD4140E22)))
                        } else {
                            Brush.verticalGradient(listOf(Color(0xBA1C1E38), Color(0xD40C0D1C)))
                        },
                    borderBrush =
                        Brush.verticalGradient(
                            listOf(accent.copy(alpha = 0.90f), EraDuelTheme.GoldHairline),
                        ),
                    borderWidth = if (isHot) 1.05.dp else 0.8.dp,
                    accentRim = accent,
                    showSpecular = true,
                    showCornerTicks = isHot,
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 5.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush =
                            Brush.radialGradient(
                                listOf(accent.copy(alpha = 0.32f), Color.Transparent),
                                center = Offset(size.width * 0.5f, size.height * 0.5f),
                                radius = size.minDimension * 0.65f,
                            ),
                        radius = size.minDimension * 0.65f,
                    )
                    drawOcgActionGlyph(kind = glyph, color = accent)
                }
            }
            Text(
                text = cleanLabel,
                style = tightTextStyle(StigmaPalette.TextPrimary, 9.5.sp, FontWeight.SemiBold),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// =============================================================================
// 3. 12 种精绘矢量小图标原语（零依赖、120Hz 零开销、2K 屏极锐利）
// =============================================================================

private fun DrawScope.drawOcgActionGlyph(
    kind: OcgActionGlyphKind,
    color: Color,
) {
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.5f
    val r = minOf(w, h) * 0.36f
    val stroke = Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

    when (kind) {
        OcgActionGlyphKind.HEART_CARESS -> {
            val p =
                Path().apply {
                    moveTo(cx, cy + r * 0.92f)
                    cubicTo(cx - r * 1.35f, cy + r * 0.15f, cx - r * 1.05f, cy - r * 0.95f, cx, cy - r * 0.25f)
                    cubicTo(cx + r * 1.05f, cy - r * 0.95f, cx + r * 1.35f, cy + r * 0.15f, cx, cy + r * 0.92f)
                    close()
                }
            drawPath(p, color = color.copy(alpha = 0.24f))
            drawPath(p, color = color, style = stroke)
            drawCircle(
                color = Color.White.copy(alpha = 0.85f),
                radius = 1.4.dp.toPx(),
                center = Offset(cx - r * 0.34f, cy - r * 0.26f),
            )
        }

        OcgActionGlyphKind.LIPS_KISS -> {
            val upper =
                Path().apply {
                    moveTo(cx - r * 1.05f, cy + r * 0.05f)
                    quadraticTo(cx - r * 0.45f, cy - r * 0.65f, cx, cy - r * 0.22f)
                    quadraticTo(cx + r * 0.45f, cy - r * 0.65f, cx + r * 1.05f, cy + r * 0.05f)
                    quadraticTo(cx, cy + r * 0.12f, cx - r * 1.05f, cy + r * 0.05f)
                }
            val lower =
                Path().apply {
                    moveTo(cx - r * 0.92f, cy + r * 0.10f)
                    quadraticTo(cx, cy + r * 0.88f, cx + r * 0.92f, cy + r * 0.10f)
                }
            drawPath(upper, color = color.copy(alpha = 0.28f))
            drawPath(upper, color = color, style = stroke)
            drawPath(lower, color = color, style = stroke)
        }

        OcgActionGlyphKind.HAND_TOUCH -> {
            // 柔光波纹触碰徽记
            drawCircle(
                color = color.copy(alpha = 0.25f),
                radius = r * 0.95f,
                center = Offset(cx, cy),
                style = Stroke(1.dp.toPx()),
            )
            drawCircle(color = color, radius = r * 0.56f, center = Offset(cx, cy), style = stroke)
            drawHsrStarlight(Offset(cx, cy), r * 0.44f, Color.White, alpha = 0.90f, withHalo = false)
        }

        OcgActionGlyphKind.EMBRACE_HUG -> {
            // 双环交拥
            drawCircle(color = color, radius = r * 0.62f, center = Offset(cx - r * 0.34f, cy), style = stroke)
            drawCircle(color = EraDuelTheme.GoldSoft, radius = r * 0.62f, center = Offset(cx + r * 0.34f, cy), style = stroke)
        }

        OcgActionGlyphKind.DRESS_CLOTHES -> {
            // 精致蝴蝶结 / 衣装轮廓
            val leftWing =
                Path().apply {
                    moveTo(cx, cy)
                    lineTo(cx - r * 0.95f, cy - r * 0.58f)
                    lineTo(cx - r * 0.95f, cy + r * 0.58f)
                    close()
                }
            val rightWing =
                Path().apply {
                    moveTo(cx, cy)
                    lineTo(cx + r * 0.95f, cy - r * 0.58f)
                    lineTo(cx + r * 0.95f, cy + r * 0.58f)
                    close()
                }
            drawPath(leftWing, color = color.copy(alpha = 0.25f))
            drawPath(rightWing, color = color.copy(alpha = 0.25f))
            drawPath(leftWing, color = color, style = stroke)
            drawPath(rightWing, color = color, style = stroke)
            drawCircle(EraDuelTheme.GoldSoft, radius = 2.dp.toPx(), center = Offset(cx, cy))
        }

        OcgActionGlyphKind.POSITION_DEEP -> {
            // 交织菱形热能双环
            val d1 =
                Path().apply {
                    moveTo(cx, cy - r)
                    lineTo(cx + r * 0.85f, cy)
                    lineTo(cx, cy + r)
                    lineTo(cx - r * 0.85f, cy)
                    close()
                }
            drawPath(d1, color = color.copy(alpha = 0.26f))
            drawPath(d1, color = color, style = stroke)
            drawCircle(EraDuelTheme.GoldGlow, radius = r * 0.34f, center = Offset(cx, cy), style = stroke)
        }

        OcgActionGlyphKind.TOY_ITEM -> {
            // 晶钻星杖
            val gem =
                Path().apply {
                    moveTo(cx, cy - r * 1.05f)
                    lineTo(cx + r * 0.72f, cy - r * 0.15f)
                    lineTo(cx, cy + r * 1.05f)
                    lineTo(cx - r * 0.72f, cy - r * 0.15f)
                    close()
                }
            drawPath(gem, color = color.copy(alpha = 0.28f))
            drawPath(gem, color = color, style = stroke)
            drawLine(
                color = Color.White.copy(alpha = 0.75f),
                start = Offset(cx - r * 0.55f, cy - r * 0.15f),
                end = Offset(cx + r * 0.55f, cy - r * 0.15f),
                strokeWidth = 1.dp.toPx(),
            )
        }

        OcgActionGlyphKind.DOMINATE_FLIP -> {
            // 王冠 / 跃升矛尖（取回主导位 / 反推）
            val crown =
                Path().apply {
                    moveTo(cx - r, cy + r * 0.55f)
                    lineTo(cx - r * 0.85f, cy - r * 0.45f)
                    lineTo(cx - r * 0.30f, cy + r * 0.05f)
                    lineTo(cx, cy - r * 0.85f)
                    lineTo(cx + r * 0.30f, cy + r * 0.05f)
                    lineTo(cx + r * 0.85f, cy - r * 0.45f)
                    lineTo(cx + r, cy + r * 0.55f)
                    close()
                }
            drawPath(crown, color = color.copy(alpha = 0.28f))
            drawPath(crown, color = color, style = stroke)
        }

        OcgActionGlyphKind.BREAK_FREE -> {
            // 双错开脱身折刃
            val p1 =
                Path().apply {
                    moveTo(cx + r * 0.45f, cy - r * 0.75f)
                    lineTo(cx - r * 0.45f, cy)
                    lineTo(cx + r * 0.45f, cy + r * 0.75f)
                }
            drawPath(p1, color = color, style = stroke)
            drawLine(
                color = color.copy(alpha = 0.65f),
                start = Offset(cx + r * 0.10f, cy),
                end = Offset(cx + r * 0.95f, cy),
                strokeWidth = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }

        OcgActionGlyphKind.EYE_VIEW -> {
            val eye =
                Path().apply {
                    moveTo(cx - r * 1.1f, cy)
                    quadraticTo(cx, cy - r * 0.95f, cx + r * 1.1f, cy)
                    quadraticTo(cx, cy + r * 0.95f, cx - r * 1.1f, cy)
                    close()
                }
            drawPath(eye, color = color, style = stroke)
            drawCircle(color = color, radius = r * 0.36f, center = Offset(cx, cy))
            drawCircle(color = Color.White, radius = r * 0.14f, center = Offset(cx - r * 0.1f, cy - r * 0.1f))
        }

        OcgActionGlyphKind.CHAT_TALK -> {
            drawRoundRect(
                color = color,
                topLeft = Offset(cx - r, cy - r * 0.75f),
                size = Size(r * 2f, r * 1.35f),
                cornerRadius = CornerRadius(3.5.dp.toPx()),
                style = stroke,
            )
            for (dx in listOf(-r * 0.45f, 0f, r * 0.45f)) {
                drawCircle(color = color, radius = 1.2.dp.toPx(), center = Offset(cx + dx, cy - r * 0.08f))
            }
        }

        OcgActionGlyphKind.STAR_DEFAULT -> {
            drawHsrStarlight(Offset(cx, cy), r * 0.95f, color, alpha = 0.95f, withHalo = false)
            // 外微环
            for (k in 0 until 4) {
                val a = ((k * 90.0 + 45.0) * PI / 180.0).toFloat()
                drawCircle(
                    color = color.copy(alpha = 0.55f),
                    radius = 1.dp.toPx(),
                    center = Offset(cx + cos(a) * r * 0.88f, cy + sin(a) * r * 0.88f),
                )
            }
        }
    }
}

private fun isNearWhiteColor(c: Color): Boolean =
    c.red > 0.80f && c.green > 0.80f && c.blue > 0.80f &&
        kotlin.math.abs(c.red - c.green) < 0.08f &&
        kotlin.math.abs(c.green - c.blue) < 0.08f
