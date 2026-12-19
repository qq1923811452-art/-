@file:Suppress(
    "MagicNumber",
    "TooManyFunctions",
    "CyclomaticComplexMethod",
    "LongMethod",
    "LoopWithTooManyJumpStatements",
    "ReturnCount",
)

package com.mistbell.tavern.v3.feature.era.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberEraHud(
    lines: List<TurnDisplayLine>,
    revision: Long,
): State<EraHud> =
    produceState(initialValue = EraHud(), lines, revision) {
        value = withContext(Dispatchers.Default) { parseEraHud(lines) }
    }

@Suppress("LongParameterList", "FunctionNaming")
@Composable
internal fun EraStatusBar(
    hud: EraHud,
    statusText: String,
    connected: Boolean,
    onOpenLog: () -> Unit,
    onPickBackground: (() -> Unit)? = null,
    autoAdvance: Boolean = false,
    onToggleAuto: (() -> Unit)? = null,
    onOpenPlace: (() -> Unit)? = null,
    onOpenStatus: (() -> Unit)? = null,
    onOpenPlayerPanel: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    intimate: Boolean = false,
    capabilities: EraUiCapabilities? = null,
    gameDir: String? = null,
    modifier: Modifier = Modifier,
) {
    val fade =
        remember {
            Brush.verticalGradient(
                listOf(Color(0xBA090611), Color(0x66090611), Color(0x00090611)),
            )
        }
    val textShadow =
        remember {
            Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.2f), blurRadius = 3f)
        }
    val modePulse by
        rememberInfiniteTransition(label = "topModePulse").animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1150), RepeatMode.Reverse),
            label = "topModePulseAlpha",
        )

    Column(modifier = modifier.fillMaxWidth().background(fade)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (connected) Color(0xFFE5C170) else Color(0xFF7B738D)),
            )
            Spacer(modifier = Modifier.width(7.dp))
            if (hud.isEmpty) {
                Text(
                    text = statusText,
                    style = TextStyle(color = TavernPalette.TextSecondary, fontSize = 12.sp, shadow = textShadow),
                    maxLines = 1,
                )
            } else {
                val whenText = listOfNotNull(hud.date, hud.clock).joinToString(" ")
                if (whenText.isNotEmpty()) {
                    Text(
                        text = whenText,
                        style =
                            TextStyle(
                                color = Color(0xFFF3D48A),
                                fontSize = 12.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                shadow = textShadow,
                            ),
                        maxLines = 1,
                    )
                }
                hud.place?.let { place ->
                    val canOpenPlace = onOpenPlace != null && (capabilities?.hasHudPlace ?: true)
                    Spacer(modifier = Modifier.width(8.dp))
                    if (canOpenPlace && onOpenPlace != null) {
                        Surface(
                            modifier = Modifier.height(26.dp).clickableNoRipple(onOpenPlace),
                            shape = RoundedCornerShape(999.dp),
                            color = Color(0xCC181129),
                            border = BorderStroke(0.75.dp, Color(0x99E5C170)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                EraFuncIcon(
                                    iconKey = EraIconKey.MAP,
                                    gameDir = gameDir,
                                    size = 16.dp,
                                    showFrame = false,
                                )
                                Text(
                                    text = place,
                                    color = Color(0xFFFFE19C),
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "· $place",
                            style = TextStyle(color = Color(0xFFF5F2FA), fontSize = 12.sp, shadow = textShadow),
                            maxLines = 1,
                        )
                    }
                }
                hud.money?.let { value ->
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "◈ $value",
                        style =
                            TextStyle(
                                color = StigmaPalette.StigmaGoldBright,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                shadow = textShadow,
                            ),
                        maxLines = 1,
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // 右上角一体化琉璃工具胶囊（背景/日志/绘卷已收编至系统设置，顶栏仅保留角色/自动/设置图标）
            Row(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xB8120C21))
                        .border(0.7.dp, Color(0x38E5C170), RoundedCornerShape(999.dp))
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (onOpenPlayerPanel != null) {
                    HudCapsuleAction(
                        label = "角色",
                        iconKey = EraIconKey.CHARA,
                        gameDir = gameDir,
                        active = true,
                        accent = StigmaPalette.StigmaGoldBright,
                        onClick = onOpenPlayerPanel,
                    )
                }
                if (onToggleAuto != null) {
                    HudCapsuleAction(
                        label = if (autoAdvance) "自动" else "手动",
                        iconKey = EraIconKey.AUTO,
                        gameDir = gameDir,
                        active = autoAdvance,
                        accent = Color(0xFF5CE1E6),
                        onClick = onToggleAuto,
                    )
                }
                if (onOpenSettings != null) {
                    Box(
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .background(Color(0x28A78BFA))
                                .clickableNoRipple(onOpenSettings)
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        EraFuncIcon(
                            iconKey = EraIconKey.SETTINGS,
                            gameDir = gameDir,
                            size = 16.dp,
                            accent = StigmaPalette.StarlightHighlight,
                            showFrame = false,
                            contentDescription = "打开设置",
                        )
                    }
                } else {
                    if (onOpenStatus != null) {
                        HudCapsuleAction(
                            label = "绘卷",
                            iconKey = EraIconKey.GALLERY,
                            gameDir = gameDir,
                            onClick = onOpenStatus,
                        )
                    }
                    if (onPickBackground != null) {
                        HudCapsuleAction(
                            label = "背景",
                            iconKey = EraIconKey.BACKGROUND,
                            gameDir = gameDir,
                            onClick = onPickBackground,
                        )
                    }
                    HudCapsuleAction(
                        label = "日志",
                        iconKey = EraIconKey.LOG,
                        gameDir = gameDir,
                        onClick = onOpenLog,
                    )
                }
            }

            // 寻常 / 幽会模式徽章：仅在解析到 HUD 舞台信息或进入幽会态时展示，无 HUD 作品自动隐藏
            if (!hud.isEmpty || intimate) {
                Spacer(modifier = Modifier.width(7.dp))
                val modeBorder =
                    if (intimate) Color(0xFFF472B6).copy(alpha = modePulse) else Color(0x88E5C170)
                Surface(
                    modifier = Modifier.height(26.dp),
                    shape = RoundedCornerShape(999.dp),
                    color = if (intimate) Color(0xD94B122A) else Color(0xCC181129),
                    border = BorderStroke(0.8.dp, modeBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (intimate) "♥" else "✦",
                            color = if (intimate) StigmaPalette.RoseAccent else StigmaPalette.StigmaGoldBright,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = if (intimate) "幽会" else "寻常",
                            color = if (intimate) Color(0xFFFFB8D5) else StigmaPalette.StigmaGoldBright,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun HudCapsuleAction(
    label: String,
    iconKey: EraIconKey? = null,
    gameDir: String? = null,
    active: Boolean = false,
    accent: Color = Color(0xFFE5C170),
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (active) accent.copy(alpha = 0.2f) else Color.Transparent)
                .clickableNoRipple(onClick)
                .padding(horizontal = if (iconKey != null) 7.dp else 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (iconKey != null) {
            EraFuncIcon(
                iconKey = iconKey,
                gameDir = gameDir,
                size = 15.dp,
                accent = if (active) accent else Color(0xFFE5DFEF),
                showFrame = false,
            )
        }
        Text(
            text = label,
            color = if (active) accent else Color(0xFFE5DFEF),
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    return clickable(interactionSource = interaction, indication = null, onClick = onClick)
}
