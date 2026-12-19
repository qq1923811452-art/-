@file:Suppress("FunctionNaming", "LongMethod", "MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.companion

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernCheck
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernSectionLabel
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Settings dialog dedicated to the floating AI companion widget:
 * import a custom standing/chibi image, import a standalone character card, or toggle visibility.
 */
@Composable
fun AiCompanionConfigDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { AiCompanionStore(context.filesDir) }
    var config by remember { mutableStateOf(store.load()) }
    var status by remember { mutableStateOf("") }

    val imageLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val bytes = readBoundedBytes(context, uri)
                        withContext(Dispatchers.IO) { store.importImage(bytes) }
                    }.onSuccess { updated ->
                        config = updated
                        status = "已导入拟人小立绘图片。"
                    }.onFailure { error ->
                        status = "导入图片失败：${error.message ?: error.javaClass.simpleName}"
                    }
                }
            }
        }

    val cardLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val bytes = readBoundedBytes(context, uri)
                        withContext(Dispatchers.IO) { store.importCharacterCard(bytes) }
                    }.onSuccess { updated ->
                        config = updated
                        status = "已导入角色卡：${updated.displayName}"
                    }.onFailure { error ->
                        status = "导入角色卡失败：${error.message ?: error.javaClass.simpleName}"
                    }
                }
            }
        }

    val previewBitmap by produceState<ImageBitmap?>(null, config.imageFileName) {
        value =
            withContext(Dispatchers.IO) {
                val bytes = store.loadImageBytes(config.imageFileName) ?: return@withContext null
                decodePreviewBitmap(bytes)
            }
    }

    TavernDialog(onDismissRequest = onDismiss) {
        TavernDialogTitle(
            title = "AI 拟人小立绘",
            subtitle = "可单独导入小立绘图片与专属角色卡，随时常驻陪你互动",
        )
        Spacer(Modifier.height(12.dp))
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = DIALOG_BODY_MAX_HEIGHT)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ConfigToggleRow(
                        title = "启用悬浮拟人小立绘",
                        subtitle = "进入纯净大立绘舞台时会自动退避，不与大立绘重叠",
                        checked = config.enabled,
                        onToggle = {
                            scope.launch {
                                val updated =
                                    withContext(Dispatchers.IO) {
                                        store.save(config.copy(enabled = !config.enabled))
                                    }
                                config = updated
                            }
                        },
                    )
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp)
                                .height(1.dp)
                                .background(TavernPalette.Border),
                    )
                    ConfigToggleRow(
                        title = "允许触发 AI 实时心声",
                        subtitle = "点击心声按钮时调用当前对话模型生成短句，不点不耗费 Token",
                        checked = config.aiThoughtEnabled,
                        onToggle = {
                            scope.launch {
                                val updated =
                                    withContext(Dispatchers.IO) {
                                        store.save(config.copy(aiThoughtEnabled = !config.aiThoughtEnabled))
                                    }
                                config = updated
                            }
                        },
                    )
                }
            }

            TavernSectionLabel("小立绘图片")
            TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(PREVIEW_SIZE)
                                .clip(PREVIEW_SHAPE)
                                .background(PREVIEW_PLACEHOLDER_BRUSH)
                                .border(1.dp, TavernPalette.Border, PREVIEW_SHAPE),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = previewBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = config.displayName,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize().padding(4.dp),
                            )
                        } else {
                            Text(
                                text = "精灵",
                                color = TavernPalette.PurpleSoft,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (config.imageFileName == null) "当前使用默认雾铃小精灵" else "已导入自定义小立绘",
                            color = TavernPalette.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "推荐使用透明底 PNG / WebP Q 版立绘（8 MiB 以内）",
                            color = TavernPalette.TextTertiary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TavernPill(
                                label = "导入图片",
                                filled = true,
                                onClick = { imageLauncher.launch(arrayOf("image/*")) },
                            )
                            if (config.imageFileName != null) {
                                TavernPill(
                                    label = "恢复默认",
                                    onClick = {
                                        scope.launch {
                                            config = withContext(Dispatchers.IO) { store.clearImage() }
                                            status = "已恢复为默认小精灵形象。"
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            TavernSectionLabel("拟人角色卡")
            TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = config.persona?.name ?: "未绑定专属角色卡",
                        color = TavernPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text =
                            config.persona?.summary()?.takeIf(String::isNotBlank)
                                ?: "可导入 SillyTavern JSON 或 PNG 角色卡，赋予小立绘独立性格与台词；导入 PNG 卡时若未配图会自动提取图片。",
                        color = TavernPalette.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TavernPill(
                            label = "导入角色卡",
                            filled = true,
                            onClick = {
                                cardLauncher.launch(
                                    arrayOf("application/json", "text/json", "image/png", "*/*"),
                                )
                            },
                        )
                        if (config.persona != null) {
                            TavernPill(
                                label = "清除角色卡",
                                onClick = {
                                    scope.launch {
                                        config = withContext(Dispatchers.IO) { store.clearCharacterCard() }
                                        status = "已清除拟人小立绘的角色卡。"
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (status.isNotBlank()) {
                Text(
                    text = status,
                    color = TavernPalette.PurpleSoft,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TavernPill(label = "完成", filled = true, onClick = onDismiss)
        }
    }
}

@Composable
private fun ConfigToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Checkbox, onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = TavernPalette.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
                color = TavernPalette.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        TavernCheck(checked = checked)
    }
}

private suspend fun readBoundedBytes(
    context: Context,
    uri: Uri,
): ByteArray =
    withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= AiCompanionStore.MAX_IMPORT_BYTES) {
                    "文件超过 8 MiB 限制。"
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: error("无法读取所选文件。")
    }

private fun decodePreviewBitmap(bytes: ByteArray): ImageBitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > PREVIEW_DECODE_PX || bounds.outHeight / sample > PREVIEW_DECODE_PX) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()

private val DIALOG_BODY_MAX_HEIGHT = 440.dp
private val PREVIEW_SIZE = 76.dp
private val PREVIEW_SHAPE = TavernShape.CardSmall
private const val PREVIEW_DECODE_PX = 320
private val PREVIEW_PLACEHOLDER_BRUSH =
    Brush.verticalGradient(listOf(Color(0x402E1C4A), Color(0x40120A1B)))
