@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.ui.EraBackgroundStore
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTypography
import com.mistbell.tavern.v3.feature.era.ui.StigmaActionChip
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaCard
import com.mistbell.tavern.v3.feature.era.ui.StigmaDivider
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaSectionTitle
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.feature.era.ui.stigmaPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 引擎运行异常提示浮窗：深空紫玫红毛玻璃卡片 + 细金警示描边。
 */
@Composable
internal fun EraErrorBanner(
    message: String,
    onRetry: () -> Unit,
) {
    val context = LocalContext.current
    StigmaCard(
        modifier = Modifier.widthIn(max = 460.dp),
        shape = StigmaShape.Card,
        backgroundBrush =
            Brush.verticalGradient(
                listOf(StigmaPalette.CrimsonSoft, StigmaPalette.GlassBottom),
            ),
        borderBrush =
            Brush.horizontalGradient(
                listOf(StigmaPalette.CrimsonBorder, StigmaPalette.StigmaGoldHairline),
            ),
        contentPadding = PaddingValues(14.dp),
        animateEnter = true,
    ) {
        Text(
            text = "⚠ 引擎运行时异常",
            color = StigmaPalette.Crimson,
            style = EraStigmaTypography.titleSmall,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 120.dp)
                    .clip(StigmaShape.Chip)
                    .background(StigmaPalette.Abyss.copy(alpha = 0.75f))
                    .border(0.65.dp, StigmaPalette.CrimsonBorder.copy(alpha = 0.45f), StigmaShape.Chip)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Text(
                text = message,
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                color = Color(0xFFF6E6EE),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 15.sp,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StigmaButton(
                label = "复制报错",
                onClick = {
                    val cm =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("era-error", message))
                },
                modifier = Modifier.weight(1f).height(36.dp),
                style = StigmaButtonStyle.Glass,
                compact = true,
                contentDescription = "复制异常信息",
            )
            StigmaButton(
                label = "重试",
                onClick = onRetry,
                modifier = Modifier.weight(1f).height(36.dp),
                style = StigmaButtonStyle.Gold,
                compact = true,
                contentDescription = "重新启动引擎",
            )
        }
    }
}

/**
 * 运行日志弹窗：深空紫毛玻璃容器 + 圣痕金线标题与分页控件。
 */
@Composable
internal fun EraLogSheet(
    lines: List<TurnDisplayLine>,
    portraitDebug: String? = null,
    decodeReport: String? = null,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var crashOpen by remember { mutableStateOf(false) }
        val ctx = androidx.compose.ui.platform.LocalContext.current
        val crashText = remember { com.mistbell.tavern.v3.feature.era.EraStartupLogStore.readCrashLog(ctx) }
        Box(modifier = Modifier.fillMaxSize().background(StigmaPalette.Scrim)) {
            StigmaCard(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxHeight(0.92f)
                        .fillMaxWidth(0.86f),
                shape = StigmaShape.Dialog,
                borderBrush = StigmaBrushes.GoldBorder,
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
                animateEnter = true,
            ) {
                val imageCount =
                    remember(lines) {
                        lines.sumOf { line -> line.entries.sumOf { it.segments.count { seg -> seg.image != null } } }
                    }
                val spriteStats = remember { EraSpriteStore.stats() }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StigmaSectionTitle(
                        title = "日志",
                        modifier = Modifier.weight(1f),
                    )
                    if (crashText.isNotBlank()) {
                        StigmaActionChip(
                            label = if (crashOpen) "返回日志" else "崩溃",
                            onClick = { crashOpen = !crashOpen },
                            accent = StigmaPalette.Crimson,
                            backgroundColor = StigmaPalette.CrimsonSoft,
                        )
                    }
                    StigmaActionChip(
                        label = "关闭 ✕",
                        onClick = onDismiss,
                        accent = StigmaPalette.StarlightHighlight,
                        backgroundColor = StigmaPalette.GlassSoft,
                    )
                }
                val imageSamples =
                    remember(lines) {
                        lines
                            .flatMap { line ->
                                line.entries.flatMap { it.segments.mapNotNull { seg -> seg.image?.src } }
                            }
                            .distinct()
                            .take(3)
                            .joinToString(" | ")
                    }
                Text(
                    text =
                        "图片段 $imageCount · 解析 ${spriteStats.resolveCalls}/${spriteStats.resolveHits} · " +
                            "图片 ${spriteStats.files} 个 · 别名 ${spriteStats.aliases} 条",
                    color = StigmaPalette.StarlightHighlight.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (portraitDebug != null) {
                    Text(
                        text = "立绘: $portraitDebug",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                val stageSummary = remember(lines) { EraSpriteStore.stageSummary() }
                if (stageSummary != null) {
                    Text(
                        text = "舞台: $stageSummary",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (decodeReport != null) {
                    Text(
                        text = "解码: $decodeReport",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (imageSamples.isNotEmpty()) {
                    Text(
                        text = "src: $imageSamples",
                        color = StigmaPalette.TextTertiary,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                StigmaDivider(modifier = Modifier.padding(top = 8.dp))
                val logLines = remember(lines) { cleanStoryLines(lines) }
                var page by remember { mutableStateOf(0) }
                val pageSize = 16
                val totalPages = maxOf(1, (logLines.size + pageSize - 1) / pageSize)
                val current = page.coerceIn(0, totalPages - 1)
                val startIndex = maxOf(0, logLines.size - (current + 1) * pageSize)
                val slice = logLines.subList(startIndex, minOf(logLines.size, startIndex + pageSize))
                if (crashOpen) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(top = 10.dp)
                                .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = crashText.ifBlank { "era-crash.log 为空" },
                            color = StigmaPalette.Crimson,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                } else {
                    Column(modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp)) {
                        slice.forEach { line ->
                            EraRichLine(
                                line = line,
                                generation = 0L,
                                interactive = false,
                                onButtonClick = {},
                                onBackgroundTap = onDismiss,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LogPageButton(label = "上一页", enabled = current < totalPages - 1) { page = current + 1 }
                    Text(
                        text = "${current + 1} / $totalPages",
                        color = StigmaPalette.StigmaGoldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    LogPageButton(label = "下一页", enabled = current > 0) { page = current - 1 }
                }
            }
        }
    }
}

/**
 * 舞台背景画廊弹窗：毛玻璃圣痕卡片 + 选中金线高亮。
 */
@Composable
internal fun EraBackgroundGallery(
    gameDir: String?,
    manualPath: String?,
    onPick: (String?) -> Unit,
    onPickFromSystem: () -> Unit,
    onDismiss: () -> Unit,
) {
    val files = remember(gameDir) { EraBackgroundStore.listInGame(gameDir) }
    Dialog(onDismissRequest = onDismiss) {
        StigmaCard(
            modifier = Modifier.width(660.dp),
            shape = StigmaShape.Dialog,
            borderBrush = StigmaBrushes.GoldBorder,
            contentPadding = PaddingValues(16.dp),
            shimmerEnabled = true,
            animateEnter = true,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StigmaSectionTitle(
                    title = "舞台背景",
                    modifier = Modifier.weight(1f),
                )
                StigmaActionChip(
                    label = "跟随地点",
                    onClick = {
                        onPick(null)
                        onDismiss()
                    },
                    accent = StigmaPalette.StarlightHighlight,
                    backgroundColor = StigmaPalette.HonkaiVioletSoft,
                )
                StigmaActionChip(
                    label = "选一张图",
                    onClick = {
                        onPickFromSystem()
                        onDismiss()
                    },
                    accent = StigmaPalette.StigmaGoldBright,
                    backgroundColor = StigmaPalette.StigmaGoldSoft,
                )
                StigmaActionChip(
                    label = "关闭",
                    onClick = onDismiss,
                    accent = StigmaPalette.Crimson,
                    backgroundColor = StigmaPalette.CrimsonSoft,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            if (files.isEmpty()) {
                Text(
                    text =
                        "把图片放进游戏目录 backgrounds/ 即可；" +
                            "文件名包含地点名（如 博丽神社.jpeg）会自动切换，夜里优先 _夜。",
                    color = StigmaPalette.TextSecondary,
                    style = EraStigmaTypography.bodyMedium,
                )
            } else {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    files.take(30).forEach { file ->
                        val selected = file.absolutePath == manualPath
                        val rowInteraction = remember { MutableInteractionSource() }
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .stigmaPressScale(interactionSource = rowInteraction, pressedScale = 0.98f)
                                    .clip(StigmaShape.Chip)
                                    .background(
                                        if (selected) StigmaPalette.StigmaGoldSoft else StigmaPalette.GlassSoft,
                                    )
                                    .border(
                                        width = 0.75.dp,
                                        color =
                                            if (selected) {
                                                StigmaPalette.StigmaGoldBorder
                                            } else {
                                                StigmaPalette.StarlightSoft
                                            },
                                        shape = StigmaShape.Chip,
                                    )
                                    .clickable(
                                        interactionSource = rowInteraction,
                                        indication = null,
                                    ) {
                                        onPick(file.absolutePath)
                                        onDismiss()
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BackgroundThumb(file = file)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = file.nameWithoutExtension,
                                color = if (selected) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            Text(
                                text = file.extension.lowercase(),
                                color = StigmaPalette.TextTertiary,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BackgroundThumb(file: File) {
    val thumb by
        produceState<Bitmap?>(initialValue = null, file.absolutePath) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, bounds)
                        var sample = 1
                        while (bounds.outWidth / sample > 240) sample *= 2
                        BitmapFactory.decodeFile(
                            file.absolutePath,
                            BitmapFactory.Options().apply { inSampleSize = sample },
                        )
                    }.getOrNull()
                }
        }
    val bmp = thumb
    val thumbShape = RoundedCornerShape(8.dp)
    if (bmp == null) {
        Box(
            modifier =
                Modifier
                    .width(96.dp)
                    .height(54.dp)
                    .clip(thumbShape)
                    .background(StigmaPalette.SurfaceDeep)
                    .border(0.6.dp, StigmaPalette.StarlightSoft, thumbShape),
        )
    } else {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .width(96.dp)
                    .height(54.dp)
                    .clip(thumbShape)
                    .border(0.6.dp, StigmaPalette.StigmaGoldHairline, thumbShape),
        )
    }
}

@Composable
internal fun LogPageButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    StigmaActionChip(
        label = label,
        onClick = onClick,
        enabled = enabled,
        accent = if (enabled) StigmaPalette.StigmaGoldBright else StigmaPalette.TextTertiary,
        backgroundColor = StigmaPalette.GlassSoft,
        height = 30.dp,
        shape = StigmaShape.Pill,
    )
}
