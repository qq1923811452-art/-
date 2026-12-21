@file:Suppress("CyclomaticComplexMethod", "MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.core.network.ChatConnectionTester
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.settings.ApiProfileRepository
import com.mistbell.tavern.v3.feature.chat.ThinkingModeTemplates
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogActions
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernGlyphName
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 多 API 配置管理区块：支持新增、编辑、复制、删除、一键切换主力配置，
 * 以及将已保存配置绑定到记忆抽取或生图，或导出/导入不含密钥的 JSON 模板。
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
fun ApiSettingsSection(onStatus: (String) -> Unit) {
    val context = LocalContext.current
    val repository = remember(context) { ApiProfileRepository.create(context) }
    var profiles by remember { mutableStateOf(repository.list()) }
    var bindings by remember { mutableStateOf(repository.bindings()) }
    var editingProfile by remember { mutableStateOf<ApiProfile?>(null) }
    var deleteTarget by remember { mutableStateOf<ApiProfile?>(null) }
    var showBindingDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun reload() {
        profiles = repository.list()
        bindings = repository.bindings()
    }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                runCatching {
                    val json = repository.exportSanitizedJson()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(json.toByteArray(Charsets.UTF_8))
                        } ?: error("无法写入目标文件。")
                    }
                }.onSuccess { onStatus("已导出 ${profiles.size} 条 API 配置（不含密钥）。") }
                    .onFailure { onStatus("导出失败：${it.message ?: it.javaClass.simpleName}") }
            }
        }

    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                runCatching {
                    val raw =
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                input.readBytes().toString(Charsets.UTF_8)
                            } ?: error("无法读取所选文件。")
                        }
                    repository.importSanitizedJson(raw)
                }.onSuccess { count ->
                    reload()
                    onStatus("已导入 $count 条 API 配置；请编辑并填入各自密钥。")
                }.onFailure { onStatus("导入失败：${it.message ?: it.javaClass.simpleName}") }
            }
        }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "多 API 配置（${profiles.size}）",
                    color = TavernPalette.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "点卡片编辑，点「启用」秒切主力对话接口",
                    color = TavernPalette.TextTertiary,
                    fontSize = 11.sp,
                )
            }
            TavernPill(
                label = "新增配置",
                glyph = TavernGlyphName.Plus,
                filled = true,
                onClick = {
                    editingProfile =
                        ApiProfile(
                            id = "",
                            name = "",
                            baseUrl = ApiProviderPreset.DEEPSEEK.defaultBaseUrl,
                            modelId = ApiProviderPreset.DEEPSEEK.sampleModel,
                            preset = ApiProviderPreset.DEEPSEEK,
                        )
                },
            )
        }

        profiles.forEach { profile ->
            val isActive = profile.id == bindings.activeChatProfileId
            ApiProfileCard(
                profile = profile,
                selected = isActive,
                canDelete = profiles.size > 1,
                boundToMemory = profile.id == bindings.memoryProfileId,
                boundToImage = profile.id == bindings.imageProfileId,
                onClick = { editingProfile = profile },
                onSetDefault = {
                    val switched = repository.setActiveChat(profile.id)
                    reload()
                    if (switched != null) {
                        onStatus("已切换主力对话配置为「${switched.name}」。")
                    }
                },
                onTest = {
                    val apiKey = repository.resolveApiKey(profile).orEmpty()
                    val isLoopback = EndpointPolicy.isLoopbackHttp(profile.baseUrl)
                    if (apiKey.isBlank() && !isLoopback) {
                        onStatus("「${profile.name}」尚未保存密钥，请点编辑保存后再测试。")
                    } else {
                        onStatus("正在测试「${profile.name}」…")
                        scope.launch {
                            val result =
                                ChatConnectionTester().test(
                                    baseUrl = profile.baseUrl,
                                    modelId = profile.modelId,
                                    apiKey = apiKey,
                                    customHeaders = profile.customHeaders,
                                )
                            onStatus("「${profile.name}」${result.message}")
                        }
                    }
                },
                onClone = {
                    val copied = repository.cloneProfile(profile.id)
                    reload()
                    if (copied != null) onStatus("已复制配置「${copied.name}」。")
                },
                onDelete = { deleteTarget = profile },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TavernPill(
                label = "功能绑定",
                onClick = { showBindingDialog = true },
            )
            TavernPill(
                label = "导出配置",
                onClick = { exportLauncher.launch("mistbell-api-profiles.json") },
            )
            TavernPill(
                label = "导入配置",
                onClick = { importLauncher.launch(arrayOf("application/json", "text/*")) },
            )
        }
    }

    editingProfile?.let { target ->
        ApiConfigDialog(
            initial = target,
            resolveSavedApiKey = { handle ->
                repository.resolveApiKey(target.copy(handle = handle))
            },
            onDismiss = { editingProfile = null },
            onConfirm = { updated, apiKey ->
                runCatching {
                    val saved =
                        repository.upsert(
                            profile = updated,
                            newApiKey = apiKey.takeIf(String::isNotBlank),
                            makeActiveIfNew = target.id.isBlank(),
                        )
                    reload()
                    editingProfile = null
                    val template =
                        if (saved.thinkingEnabled) {
                            ThinkingModeTemplates.enabled(saved.baseUrl, saved.modelId)
                        } else {
                            ThinkingModeTemplates.disabled(saved.baseUrl, saved.modelId)
                        }
                    if (template == null) {
                        onStatus("已保存「${saved.name}」；该服务商无内置思考参数，思考开关不会改变请求体。")
                    } else {
                        onStatus("已保存「${saved.name}」。")
                    }
                }.onFailure { err ->
                    onStatus("保存失败：${err.message ?: err.javaClass.simpleName}")
                }
            },
        )
    }

    deleteTarget?.let { target ->
        TavernDialog(onDismissRequest = { deleteTarget = null }) {
            TavernDialogTitle(
                title = "删除 API 配置？",
                subtitle = "删除「${target.name}」并清除其加密密钥；不会影响聊天记录。",
            )
            TavernDialogActions(
                confirmLabel = "确认删除",
                dangerConfirm = true,
                onConfirm = {
                    val ok = repository.delete(target.id)
                    reload()
                    deleteTarget = null
                    onStatus(if (ok) "已删除「${target.name}」。" else "至少需要保留一条 API 配置。")
                },
                onDismiss = { deleteTarget = null },
            )
        }
    }

    if (showBindingDialog) {
        ApiFeatureBindingDialog(
            profiles = profiles,
            memoryProfileId = bindings.memoryProfileId,
            imageProfileId = bindings.imageProfileId,
            onSelectMemory = { id ->
                repository.bindMemoryProfile(id)
                reload()
                val label = profiles.firstOrNull { it.id == id }?.name ?: "独立配置"
                onStatus("记忆抽取接口已绑定：$label")
            },
            onSelectImage = { id ->
                repository.bindImageProfile(id)
                reload()
                val label = profiles.firstOrNull { it.id == id }?.name ?: "独立配置"
                onStatus("图片生成接口已绑定：$label")
            },
            onDismiss = { showBindingDialog = false },
        )
    }
}

@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun ApiFeatureBindingDialog(
    profiles: List<ApiProfile>,
    memoryProfileId: String?,
    imageProfileId: String?,
    onSelectMemory: (String?) -> Unit,
    onSelectImage: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    TavernDialog(onDismissRequest = onDismiss) {
        TavernDialogTitle(
            title = "子功能接口绑定",
            subtitle = "可复用已保存配置（自动同步端点与密钥），或保持独立设置",
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BindingChoiceGroup(
                label = "记忆抽取 API",
                profiles = profiles,
                selectedId = memoryProfileId,
                onSelect = onSelectMemory,
            )
            BindingChoiceGroup(
                label = "图片生成 API",
                profiles = profiles,
                selectedId = imageProfileId,
                onSelect = onSelectImage,
            )
        }
        TavernDialogActions(confirmLabel = "完成", onConfirm = onDismiss, onDismiss = onDismiss)
    }
}

@Suppress("FunctionNaming")
@Composable
private fun BindingChoiceGroup(
    label: String,
    profiles: List<ApiProfile>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = TavernPalette.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BindingChip("独立设置", selected = selectedId == null) { onSelect(null) }
            profiles.forEach { profile ->
                BindingChip(profile.name, selected = selectedId == profile.id) { onSelect(profile.id) }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun BindingChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = if (selected) Color.White else TavernPalette.TextSecondary,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier =
            Modifier
                .clip(CircleShape)
                .background(if (selected) TavernPalette.Purple else TavernPalette.Glass)
                .border(1.dp, if (selected) TavernPalette.Purple else TavernPalette.Border, CircleShape)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}
