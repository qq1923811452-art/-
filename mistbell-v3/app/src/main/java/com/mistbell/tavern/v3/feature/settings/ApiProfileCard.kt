@file:Suppress("CyclomaticComplexMethod", "MagicNumber")

package com.mistbell.tavern.v3.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import java.net.URI

private val ACTIVE_CARD_BRUSH =
    Brush.verticalGradient(listOf(Color(0xE62E2048), Color(0xD91A112D)))
private val IDLE_CARD_BRUSH =
    Brush.verticalGradient(listOf(Color(0x991C142B), Color(0x88130D1F)))

/**
 * 多 API 配置列表中的单张夜酒馆玻璃卡片。
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
fun ApiProfileCard(
    profile: ApiProfile,
    selected: Boolean,
    onTest: () -> Unit,
    onClick: () -> Unit,
    onSetDefault: () -> Unit,
    onClone: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    canDelete: Boolean = false,
    boundToMemory: Boolean = false,
    boundToImage: Boolean = false,
) {
    val hostSummary = extractHostSummary(profile.baseUrl)
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(TavernShape.CardSmall)
                .background(if (selected) ACTIVE_CARD_BRUSH else IDLE_CARD_BRUSH, TavernShape.CardSmall)
                .border(
                    width = if (selected) 1.25.dp else 1.dp,
                    color = if (selected) TavernPalette.Purple.copy(alpha = 0.72f) else TavernPalette.Border,
                    shape = TavernShape.CardSmall,
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = profile.name.ifBlank { "未命名配置" },
                    modifier = Modifier.weight(1f),
                    color = TavernPalette.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ProfileBadge(
                    label = profile.preset.label,
                    tint = TavernPalette.TextSecondary,
                    bg = TavernPalette.GlassStrong,
                )
                if (selected) {
                    ProfileBadge(
                        label = "当前主力",
                        tint = TavernPalette.Gold,
                        bg = Color(0x2EFFCE8A),
                    )
                }
            }
            Text(
                text = "模型：${profile.modelId.ifBlank { "未选择" }}",
                color = TavernPalette.TextSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text =
                    buildString {
                        append("接口：")
                        append(hostSummary)
                        append(if (profile.handle.isNullOrBlank()) " · 无已存密钥" else " · 已存密钥")
                        if (profile.stream) append(" · SSE")
                        if (profile.thinkingEnabled) append(" · 思考")
                        if (profile.longContext) append(" · 1M")
                    },
                color = TavernPalette.TextTertiary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (boundToMemory || boundToImage || profile.customHeaders.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    if (boundToMemory) {
                        ProfileBadge("记忆抽取", TavernPalette.PurpleSoft, Color(0x339B6BFF))
                    }
                    if (boundToImage) {
                        ProfileBadge("生图接口", TavernPalette.Gold, Color(0x28FFCE8A))
                    }
                    if (profile.customHeaders.isNotEmpty()) {
                        ProfileBadge(
                            "自定义头 ${profile.customHeaders.size}",
                            TavernPalette.TextSecondary,
                            TavernPalette.Glass,
                        )
                    }
                }
            }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!selected) {
                    TavernPill(label = "启用", onClick = onSetDefault, filled = true)
                }
                TavernPill(label = "编辑", onClick = onClick)
                TavernPill(label = "测试", onClick = onTest)
                if (onClone != null) {
                    TavernPill(label = "复制", onClick = onClone)
                }
                if (onDelete != null && canDelete) {
                    TavernPill(label = "删除", onClick = onDelete, danger = true)
                }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ProfileBadge(
    label: String,
    tint: Color,
    bg: Color,
) {
    Text(
        text = label,
        color = tint,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier =
            Modifier
                .clip(CircleShape)
                .background(bg)
                .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

private fun extractHostSummary(baseUrl: String): String {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return "未填写"
    return runCatching {
        val uri = URI(trimmed)
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty().trimEnd('/')
        if (host.isEmpty()) trimmed else "$host$path"
    }.getOrDefault(trimmed)
}
