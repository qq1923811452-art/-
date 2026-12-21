@file:Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.image

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.R
import com.mistbell.tavern.v3.core.settings.ApiProfileRepository
import com.mistbell.tavern.v3.feature.character.decodeCharacterArt
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.TavernSubScreenScaffold
import com.mistbell.tavern.v3.ui.tavern.rememberTavernListState
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit

private data class PendingRemoteImage(
    val url: String,
    val prompt: String,
    val model: String?,
)

@Composable
fun ImageGenerationScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings =
        remember(context) {
            context.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
        }
    val profileRepo = remember(context) { ApiProfileRepository.create(context) }
    val boundImageProfile =
        remember(profileRepo) {
            val imageId = profileRepo.bindings().imageProfileId
            if (imageId != null) profileRepo.list().firstOrNull { it.id == imageId } else null
        }
    val store =
        remember(context) {
            GeneratedImageStore(File(context.filesDir, "generated-images"))
        }
    val scope = rememberCoroutineScope()
    var baseUrl by remember(settings) {
        mutableStateOf(settings.getString("image_api_base_url", "https://api.odys.work/v1") ?: "https://api.odys.work/v1")
    }
    var model by remember(settings) {
        mutableStateOf(settings.getString("image_model_id", "") ?: "")
    }
    var apiKey by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember(boundImageProfile) {
        mutableStateOf(
            if (boundImageProfile != null) {
                "已绑定 API 方案「${boundImageProfile.name}」；下方留空密钥时将直接使用该方案已保存的加密密钥。"
            } else {
                "生图 API 使用独立密钥，不会读取聊天 API Key；也可在「API 配置」将指定方案绑定给图片生成。"
            },
        )
    }
    var savedImages by remember { mutableStateOf(store.list()) }
    var pendingRemoteImages by remember { mutableStateOf(emptyList<PendingRemoteImage>()) }
    var previewImage by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var exportTarget by remember { mutableStateOf<StoredGeneratedImage?>(null) }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            val target = exportTarget
            exportTarget = null
            if (uri == null || target == null) {
                if (uri == null) status = "已取消图片导出。"
            } else {
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val output =
                                context.contentResolver.openOutputStream(uri)
                                    ?: throw IOException("导出目标无法打开。")
                            output.use { store.export(target.id, it) }
                        }
                    }.onSuccess {
                        status = "图片已导出：${target.fileName}"
                    }.onFailure {
                        status = "图片导出失败：${it.message ?: it::class.java.simpleName}"
                    }
                }
            }
        }

    fun refreshLibrary(previewId: String? = null) {
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    val images = store.list()
                    val selected = images.firstOrNull { it.id == previewId } ?: images.firstOrNull()
                    val bitmap =
                        selected?.let {
                            val file = File(context.filesDir, "generated-images/${it.fileName}")
                            runCatching { decodeCharacterArt(file.readBytes(), PREVIEW_MAX_DIMENSION) }
                                .getOrNull()
                                ?.asImageBitmap()
                        }
                    images to bitmap
                }
            savedImages = result.first
            previewImage = result.second
        }
    }

    TavernSubScreenScaffold(
        title = "图片生成",
        subtitle = if (boundImageProfile != null) "已绑定方案：${boundImageProfile.name}" else "独立生图端点与本地图库",
        backgroundDrawable = R.drawable.bg_tavern,
        onBack = onBack,
        trailing = {
            TavernPill(label = "刷新图库", enabled = !busy, onClick = { refreshLibrary() })
        },
    ) {
        LazyColumn(
            state = rememberTavernListState("image_gen"),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "生图 API 配置",
                            color = TavernPalette.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = {
                                baseUrl = it
                                settings.edit().putString("image_api_base_url", it).apply()
                            },
                            label = { Text("图片 API Base URL") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = TavernShape.CardSmall,
                            colors = tavernTextFieldColors(),
                        )
                        OutlinedTextField(
                            value = model,
                            onValueChange = {
                                model = it
                                settings.edit().putString("image_model_id", it).apply()
                            },
                            label = { Text("图片模型 ID") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = TavernShape.CardSmall,
                            colors = tavernTextFieldColors(),
                        )
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = {
                                Text(
                                    if (boundImageProfile?.hasKey == true) {
                                        "独立图片 API Key（留空使用已绑定方案密钥）"
                                    } else {
                                        "独立图片 API Key"
                                    },
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = TavernShape.CardSmall,
                            colors = tavernTextFieldColors(),
                            visualTransformation = PasswordVisualTransformation(),
                        )
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { prompt = it.take(ImageGenerationRequest.MAX_PROMPT_CHARS) },
                            label = { Text("图片描述（Prompt）") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 3,
                            maxLines = 6,
                            shape = TavernShape.CardSmall,
                            colors = tavernTextFieldColors(),
                        )
                        TavernPill(
                            label = if (busy) "生成中……" else "生成图片并保存",
                            filled = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (busy) return@TavernPill
                                val promptForRequest = prompt.trim()
                                val modelForRequest = model.trim()
                                val baseForRequest = baseUrl.trim()
                                val inlineKey = apiKey.trim()
                                if (baseForRequest.isBlank() || modelForRequest.isBlank() || promptForRequest.isBlank()) {
                                    status = "请填写图片 API 地址、模型 ID 和图片描述。"
                                    return@TavernPill
                                }
                                if (inlineKey.isBlank() && boundImageProfile?.hasKey != true) {
                                    status = "请填写独立图片 API Key，或在「API 配置」绑定一个带密钥的方案。"
                                    return@TavernPill
                                }
                                busy = true
                                status = "正在请求图片生成……"
                                scope.launch {
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            val resolvedKey =
                                                inlineKey.ifBlank {
                                                    boundImageProfile?.let { profileRepo.resolveApiKey(it) }.orEmpty()
                                                }
                                            require(resolvedKey.isNotBlank()) { "未能解析图片 API 密钥，请手动输入。" }
                                            val client = ImageGenerationClient(baseForRequest, { resolvedKey })
                                            val result =
                                                client.generate(
                                                    ImageGenerationRequest(prompt = promptForRequest, model = modelForRequest),
                                                )
                                            val stored = mutableListOf<StoredGeneratedImage>()
                                            val remote = mutableListOf<PendingRemoteImage>()
                                            result.images.forEach { image ->
                                                if (image.base64Data != null) {
                                                    stored += store.save(image, promptForRequest, result.model ?: modelForRequest)
                                                } else if (image.remoteUrl != null) {
                                                    remote +=
                                                        PendingRemoteImage(
                                                            image.remoteUrl,
                                                            promptForRequest,
                                                            result.model ?: modelForRequest,
                                                        )
                                                }
                                            }
                                            Triple(stored, remote, store.list())
                                        }
                                    }.onSuccess { result ->
                                        savedImages = result.third
                                        pendingRemoteImages = result.second
                                        refreshLibrary(result.first.firstOrNull()?.id)
                                        status =
                                            when {
                                                result.first.isNotEmpty() && result.second.isEmpty() ->
                                                    "生成完成，已安全保存 ${result.first.size} 张图片。"
                                                result.second.isNotEmpty() ->
                                                    "服务端返回了远程图片地址。为避免未经允许的网络访问，请点击对应按钮后再下载保存。"
                                                else -> "图片 API 未返回可保存的图片。"
                                            }
                                    }.onFailure { error ->
                                        status = "图片生成失败：${error.message ?: error::class.java.simpleName}"
                                    }
                                    busy = false
                                }
                            },
                        )
                        Text(
                            text = status,
                            color = TavernPalette.TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
            if (previewImage != null) {
                item {
                    TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "最近生成的图片",
                                color = TavernPalette.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Image(
                                bitmap = previewImage!!,
                                contentDescription = "最近生成的图片",
                                modifier = Modifier.fillMaxWidth().height(240.dp).clip(TavernShape.CardSmall),
                            )
                        }
                    }
                }
            }
            if (pendingRemoteImages.isNotEmpty()) {
                item {
                    Text(
                        text = "远程图片（需要你明确点击下载）",
                        color = TavernPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(pendingRemoteImages) { remote ->
                    TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(remote.url, color = TavernPalette.TextTertiary, fontSize = 12.sp)
                            TavernPill(
                                label = "下载并保存这张图片",
                                filled = true,
                                enabled = !busy,
                                onClick = {
                                    if (busy) return@TavernPill
                                    busy = true
                                    status = "正在下载你选择的远程图片……"
                                    scope.launch {
                                        runCatching {
                                            withContext(Dispatchers.IO) {
                                                val bytes = downloadExplicitlySelectedImage(remote.url)
                                                val encoded = Base64.getEncoder().encodeToString(bytes)
                                                store.save(GeneratedImage(base64Data = encoded), remote.prompt, remote.model)
                                            }
                                        }.onSuccess { image ->
                                            pendingRemoteImages = pendingRemoteImages - remote
                                            refreshLibrary(image.id)
                                            status = "远程图片已下载并保存：${image.fileName}"
                                        }.onFailure { error ->
                                            status = "远程图片下载失败：${error.message ?: error::class.java.simpleName}"
                                        }
                                        busy = false
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "本地图片库（${savedImages.size} 张）",
                        color = TavernPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            items(savedImages, key = StoredGeneratedImage::id) { image ->
                TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = image.fileName,
                            color = TavernPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "${image.mimeType} · ${image.sizeBytes / 1024} KiB · ${image.prompt.take(120)}",
                            color = TavernPalette.TextTertiary,
                            fontSize = 12.sp,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            TavernPill(
                                label = "导出",
                                filled = true,
                                enabled = !busy,
                                onClick = {
                                    exportTarget = image
                                    exportLauncher.launch(image.fileName)
                                },
                            )
                            TavernPill(
                                label = "删除",
                                danger = true,
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        val deleted = withContext(Dispatchers.IO) { store.delete(image.id) }
                                        refreshLibrary()
                                        status = if (deleted) "已删除 ${image.fileName}" else "图片删除失败。"
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun downloadExplicitlySelectedImage(url: String): ByteArray {
    val uri =
        try {
            URI(url)
        } catch (error: Exception) {
            throw IOException("图片 URL 无效。", error)
        }
    require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null) {
        "只允许下载安全的 HTTPS 图片地址。"
    }
    val client =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    val request = Request.Builder().url(uri.toASCIIString()).get().build()
    client.newCall(request).execute().use { response ->
        if (response.code in 300..399) throw IOException("图片地址发生重定向，已拒绝下载。")
        if (!response.isSuccessful) throw IOException("图片服务器返回 HTTP ${response.code}。")
        val body = response.body ?: throw IOException("图片服务器返回空响应。")
        val source = body.source()
        val buffer = Buffer()
        var total = 0L
        while (total <= GeneratedImageStore.MAX_IMAGE_BYTES) {
            val count =
                source.read(
                    buffer,
                    minOf(8192L, GeneratedImageStore.MAX_IMAGE_BYTES + 1L - total),
                )
            if (count == -1L) break
            total += count
            if (total > GeneratedImageStore.MAX_IMAGE_BYTES) {
                throw IOException("远程图片超过保存大小限制。")
            }
        }
        return buffer.readByteArray()
    }
}

private const val PREVIEW_MAX_DIMENSION = 1024
