@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.ui.EraTab
import com.mistbell.tavern.v3.feature.era.ui.accent
import com.mistbell.tavern.v3.feature.era.ui.isCapsuleEligible
import kotlin.math.cos
import kotlin.math.sin

/**
 * 无外框紧凑型二级圆形特效按钮簇：
 * - 单颗圆球 44.dp，每页最多 8 颗（4列 × 2行），只有 2 颗就只占 2 颗宽度，不画大底板。
 * - 单击执行指令，长按收藏/取消收藏（顶部亮 ★）。
 * - 五大分类各自拥有独立的 GPU 动态光环特效。
 */
@Composable
internal fun EraDockPopover(
    tab: EraTab,
    items: List<TurnButtonItem>,
    pinned: List<String>,
    page: Int,
    onPage: (Int) -> Unit,
    onPick: (TurnButtonItem) -> Unit,
    onPin: (TurnButtonItem) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = tab.accent
    // 8 颗圆球共用 1 个动画时钟，别再每颗球各起一条无限动画
    val shared = rememberInfiniteTransition(label = "dockClock")
    val sharedAngleState =
        shared.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(4000, easing = LinearEasing)),
            label = "dockAngle",
        )
    val sharedPulseState =
        shared.animateFloat(
            initialValue = 0.38f,
            targetValue = 0.88f,
            animationSpec = infiniteRepeatable(tween(1200), RepeatMode.Reverse),
            label = "dockPulse",
        )
    val pageSize = 8
    val pages = maxOf(1, (items.size + pageSize - 1) / pageSize)
    val safePage = page.coerceIn(0, pages - 1)
    val pageItems = items.drop(safePage * pageSize).take(pageSize)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (pages > 1) {
            Row(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xD9161124))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "‹",
                    color = if (safePage > 0) accent else Color(0x559890A8),
                    fontSize = 13.sp,
                    modifier = Modifier.clickable(enabled = safePage > 0) { onPage(safePage - 1) },
                )
                Text(text = "${safePage + 1}/$pages", color = Color(0xFFECE8F2), fontSize = 9.5.sp)
                Text(
                    text = "›",
                    color = if (safePage < pages - 1) accent else Color(0x559890A8),
                    fontSize = 13.sp,
                    modifier = Modifier.clickable(enabled = safePage < pages - 1) { onPage(safePage + 1) },
                )
            }
        }

        if (pageItems.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xD9161124))
                        .clickable(onClick = onClose)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(text = "暂无${tab.label}指令", color = Color(0xFF9890A8), fontSize = 10.5.sp)
            }
        } else {
            pageItems.chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    row.forEach { item ->
                        EraCommandOrb(
                            label = formatOrbShortLabel(item.label),
                            tab = tab,
                            angle = { sharedAngleState.value },
                            pulse = { sharedPulseState.value },
                            pinned = pinned.contains(item.label),
                            onClick = { onPick(item) },
                            onLongClick = {
                                if (isCapsuleEligible(item.label)) onPin(item)
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EraCommandOrb(
    label: String,
    tab: EraTab,
    angle: () -> Float,
    pulse: () -> Float,
    pinned: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val accent = tab.accent
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 650f),
        label = "orbScale",
    )

    Box(
        modifier =
            Modifier
                .size(44.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .shadow(7.dp, CircleShape, ambientColor = accent, spotColor = accent)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(44.dp)) {
            val r = size.minDimension / 2f
            val c = Offset(size.width / 2f, size.height / 2f)

            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors =
                            listOf(
                                accent.copy(alpha = if (pressed) 0.45f else 0.22f),
                                Color(0xEB171226),
                            ),
                        center = c,
                        radius = r,
                    ),
                radius = r - 1.dp.toPx(),
            )

            when (tab) {
                EraTab.INTERACT -> {
                    rotate(angle()) {
                        drawCircle(
                            color = accent.copy(alpha = 0.85f),
                            radius = r - 1.4.dp.toPx(),
                            style =
                                Stroke(
                                    width = 1.2.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(11f, 7f), 0f),
                                ),
                        )
                    }
                }
                EraTab.INTIMATE, EraTab.CARESS, EraTab.POSE, EraTab.TOY -> {
                    drawCircle(
                        color = accent.copy(alpha = pulse()),
                        radius = r - 1.2.dp.toPx(),
                        style = Stroke(width = 1.4.dp.toPx()),
                    )
                    val rad = Math.toRadians(angle().toDouble())
                    val px = c.x + (r - 1.5.dp.toPx()) * cos(rad).toFloat()
                    val py = c.y + (r - 1.5.dp.toPx()) * sin(rad).toFloat()
                    drawCircle(color = Color(0xFFFFB8DC), radius = 2.dp.toPx(), center = Offset(px, py))
                }
                EraTab.LIFE -> {
                    drawCircle(
                        color = accent.copy(alpha = 0.68f),
                        radius = r - 1.2.dp.toPx(),
                        style = Stroke(width = 1.1.dp.toPx()),
                    )
                    drawArc(
                        color = Color.White.copy(alpha = 0.38f),
                        startAngle = 210f,
                        sweepAngle = 85f,
                        useCenter = false,
                        style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
                EraTab.UTILITY -> {
                    drawCircle(
                        color = accent.copy(alpha = 0.80f),
                        radius = r - 1.2.dp.toPx(),
                        style = Stroke(width = 1.2.dp.toPx()),
                    )
                }
                EraTab.MAGIC -> {
                    rotate(angle()) {
                        drawCircle(
                            color = accent.copy(alpha = 0.90f),
                            radius = r - 1.2.dp.toPx(),
                            style =
                                Stroke(
                                    width = 1.3.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 5f, 3f, 5f), 0f),
                                ),
                        )
                    }
                    rotate(-angle() * 0.7f) {
                        drawCircle(
                            color = accent.copy(alpha = 0.45f),
                            radius = r - 3.2.dp.toPx(),
                            style =
                                Stroke(
                                    width = 0.8.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 8f), 0f),
                                ),
                        )
                    }
                }
            }
        }

        Text(
            text = label,
            color = Color(0xFFF5F2FA),
            fontSize = if (label.contains("\n")) 9.5.sp else 10.5.sp,
            lineHeight = 10.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )

        if (pinned) {
            Text(
                text = "★",
                color = Color(0xFFD9B664),
                fontSize = 7.5.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 1.dp),
            )
        }
    }
}

/** 将长指令名压缩为适合 44.dp 圆球的双行短词。 */
private fun formatOrbShortLabel(raw: String): String {
    val clean =
        raw.replace("[+]", "").replace("[-]", "").trim()
            .removeSurrounding("[", "]").removeSurrounding("［", "］")
            .substringBefore("数量")
            .substringBefore("…")
            .trim()
    when (clean) {
        "邀请去阴暗处" -> return "阴暗\n邀约"
        "邀请去约会" -> return "约会\n邀请"
        "自动时停移动" -> return "时停\n移动"
        "时间停止可", "时间停止" -> return "时间\n停止"
        "催眠发动可", "催眠发动" -> return "催眠\n发动"
        "能力显示(主角)" -> return "自机\n能力"
        "能力显示" -> return "角色\n能力"
        "所在地察觉" -> return "所在\n察觉"
        "脏房间察觉" -> return "脏房\n察觉"
        "使用收音机" -> return "收音\n机"
        "演奏小提琴" -> return "小提\n琴"
        "给对方口交" -> return "侍奉\n口交"
        "给对方手淫" -> return "侍奉\n手淫"
        "电动按摩棒" -> return "按摩\n棒"
        "肛用振动棒" -> return "后庭\n棒"
        "避孕套装备" -> return "避孕\n套"
    }
    // 带括号补充说明的先剥掉括号部分（会话(灵梦) → 会话）
    val base = clean.substringBefore('(').substringBefore('（').trim().ifEmpty { clean }
    // 带编号的（地点 #12 / 存档 #3）保留编号，避免截断后全变成「地点」
    if (base.contains('#')) {
        val head = base.substringBefore('#').trim().take(3)
        val num = base.substringAfter('#').trim().take(3)
        return if (head.isEmpty()) "#$num" else "$head\n#$num"
    }
    return when (base.length) {
        0, 1, 2 -> base
        3 -> "${base.substring(0, 1)}\n${base.substring(1, 3)}"
        4 -> "${base.substring(0, 2)}\n${base.substring(2, 4)}"
        else -> "${base.substring(0, 2)}\n${base.substring(2, 5)}"
    }
}
