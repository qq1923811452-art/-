@file:Suppress(
    "FunctionNaming",
    "LongParameterList",
    "LongMethod",
    "CyclomaticComplexMethod",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.chat

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.core.diagnostics.DiagnosticLogStore
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.feature.memory.MemoryCredentialResolver
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionClient
import com.mistbell.tavern.v3.feature.memory.MemoryExtractionConnectionProbe
import com.mistbell.tavern.v3.feature.memory.MemoryModelCatalogClient
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@Suppress("LongParameterList", "LongMethod")
@Composable
internal fun ChatMemoryApiSettingsSection(
    settings: SharedPreferences,
    baseUrl: String,
    modelId: String,
    apiKey: String,
    hasSavedCredential: Boolean,
    credentialStore: AndroidKeystoreMemoryCredentialStore,
    diagnosticStore: DiagnosticLogStore,
    onBaseUrlChange: (String) -> Unit,
    onModelIdChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onSavedCredentialChange: (Boolean) -> Unit,
    onStatusChange: (String) -> Unit,
    extractionEnabled: Boolean,
    onExtractionEnabledChange: (Boolean) -> Unit,
) {
    val credentialCoordinator =
        ChatMemoryCredentialCoordinator(
            settings = settings,
            credentialStore = credentialStore,
            diagnosticStore = diagnosticStore,
        )
    val scope = rememberCoroutineScope()
    var testingConnection by remember { mutableStateOf(false) }
    var fetchingModels by remember { mutableStateOf(false) }
    var availableModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var showModelPicker by remember { mutableStateOf(false) }
    var modelSearch by remember { mutableStateOf("") }
    TavernGlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "独立记忆整理 API（也可在「API 配置」一键绑定方案）",
                color = TavernPalette.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "启用记忆整理",
                        color = TavernPalette.TextPrimary,
                        fontSize = 14.sp,
                    )
                    Text(
                        text = "关闭后不再自动抽取事实，已有记忆仍会参与检索。",
                        color = TavernPalette.TextTertiary,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = extractionEnabled,
                    onCheckedChange = onExtractionEnabledChange,
                    colors =
                        SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = TavernPalette.Purple,
                            uncheckedThumbColor = TavernPalette.TextSecondary,
                            uncheckedTrackColor = TavernPalette.GlassHover,
                        ),
                )
            }
            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    settings.edit().putString("memory_api_base_url", it).apply()
                    onBaseUrlChange(it)
                },
                label = { Text("记忆整理 API Base URL") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = TavernShape.CardSmall,
                colors = tavernTextFieldColors(),
            )
            OutlinedTextField(
                value = modelId,
                onValueChange = {
                    settings.edit().putString("memory_model_id", it).apply()
                    onModelIdChange(it)
                },
                label = { Text("记忆整理模型 ID（留空则关闭）") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = TavernShape.CardSmall,
                colors = tavernTextFieldColors(),
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text("独立记忆 API Key") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = TavernShape.CardSmall,
                colors = tavernTextFieldColors(),
                visualTransformation = PasswordVisualTransformation(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TavernPill(
                    label = "安全保存密钥",
                    filled = true,
                    onClick = {
                        val result = credentialCoordinator.save(apiKey)
                        onStatusChange(result.statusMessage)
                        if (result.success) {
                            onApiKeyChange("")
                            onSavedCredentialChange(true)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                TavernPill(
                    label = "删除已保存密钥",
                    danger = true,
                    enabled = hasSavedCredential,
                    onClick = {
                        val result = credentialCoordinator.deleteSaved()
                        onStatusChange(result.statusMessage)
                        if (result.success) onSavedCredentialChange(false)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TavernPill(
                    label = if (testingConnection) "测试中…" else "测试连接",
                    enabled = !testingConnection && !fetchingModels,
                    onClick = {
                        if (testingConnection) return@TavernPill
                        val endpoint = baseUrl.trim()
                        val model = modelId.trim()
                        if (endpoint.isBlank() || model.isBlank()) {
                            onStatusChange("测试连接前请先填写 Base URL 和记忆整理模型 ID。")
                            return@TavernPill
                        }
                        val savedHandle = settings.getString("memory_api_credential_handle", null)
                        val probeHandle =
                            when {
                                apiKey.isNotBlank() -> INLINE_MEMORY_PROBE_HANDLE
                                hasSavedCredential -> savedHandle
                                else -> null
                            }
                        testingConnection = true
                        onStatusChange("正在测试记忆整理 API（固定示例文本，30 秒超时，不写入记忆）……")
                        scope.launch {
                            val result =
                                try {
                                    val profile =
                                        ProviderProfile(
                                            id = "memory-connection-probe",
                                            kind = ProviderKind.MEMORY_EXTRACTION,
                                            baseUrl = endpoint,
                                            modelId = model,
                                            credentialHandle = probeHandle,
                                        )
                                    val providers =
                                        ProviderProfileSet(
                                            profiles = listOf(profile),
                                            selectedProfileIds = mapOf(ProviderKind.MEMORY_EXTRACTION to profile.id),
                                        )
                                    val resolver =
                                        MemoryCredentialResolver { requested ->
                                            if (requested == INLINE_MEMORY_PROBE_HANDLE) {
                                                apiKey
                                            } else {
                                                credentialStore.resolve(requested)
                                            }
                                        }
                                    val client =
                                        MemoryExtractionClient(
                                            providers = providers,
                                            credentials = resolver,
                                            onDiagnostic = { event, detail ->
                                                diagnosticStore.info(event, "probe=true; $detail")
                                            },
                                        )
                                    withTimeout(PROBE_TIMEOUT_MILLIS) {
                                        MemoryExtractionConnectionProbe.run(client)
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    MemoryExtractionConnectionProbe.Result(
                                        success = false,
                                        detail = "连接超时（30 秒）。请检查 Base URL、网络和模型是否可用。",
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    MemoryExtractionConnectionProbe.Result(
                                        success = false,
                                        detail =
                                            "连接失败：${error::class.java.simpleName}: " +
                                                (error.message ?: "unknown").take(ERROR_PREVIEW_CHARS),
                                    )
                                } finally {
                                    testingConnection = false
                                }
                            onStatusChange(result.detail)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                TavernPill(
                    label = if (fetchingModels) "获取中…" else "获取模型",
                    enabled = !fetchingModels && !testingConnection,
                    onClick = {
                        if (fetchingModels) return@TavernPill
                        val endpoint = baseUrl.trim()
                        if (endpoint.isBlank()) {
                            onStatusChange("获取模型前请先填写 Base URL。")
                            return@TavernPill
                        }
                        fetchingModels = true
                        onStatusChange("正在获取记忆整理模型列表……")
                        scope.launch {
                            val models =
                                try {
                                    val key =
                                        withContext(Dispatchers.IO) {
                                            when {
                                                apiKey.isNotBlank() -> apiKey
                                                hasSavedCredential ->
                                                    settings
                                                        .getString("memory_api_credential_handle", null)
                                                        ?.let { credentialStore.resolve(it) }
                                                else -> null
                                            }
                                        }
                                    withTimeout(MODEL_LIST_TIMEOUT_MILLIS) {
                                        MemoryModelCatalogClient().fetch(endpoint, key) { event, detail ->
                                            diagnosticStore.info(event, "probe=true; $detail")
                                        }
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    onStatusChange("获取模型超时（20 秒）。请检查网络或手动填写模型 ID。")
                                    emptyList()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    onStatusChange(
                                        "获取模型失败：${error::class.java.simpleName}: " +
                                            (error.message ?: "unknown").take(ERROR_PREVIEW_CHARS),
                                    )
                                    emptyList()
                                } finally {
                                    fetchingModels = false
                                }
                            if (models.isNotEmpty()) {
                                availableModels = models
                                modelSearch = ""
                                showModelPicker = true
                                onStatusChange("获取到 ${models.size} 个模型，请在列表中选择。")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text =
                    "与聊天 API 分开配置。Base URL 和模型 ID 保存在本机；密钥不会写入 SharedPreferences 或诊断日志。" +
                        "每累计 3 轮已完成对话后异步整理，失败不会撤销聊天回复。",
                color = TavernPalette.TextTertiary,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            Text(
                text = if (hasSavedCredential) "已保存加密密钥；不会显示或回填明文。" else "尚未保存记忆 API 密钥。",
                color = if (hasSavedCredential) TavernPalette.Success else TavernPalette.TextTertiary,
                fontSize = 12.sp,
            )
        }
    }
    if (showModelPicker) {
        val filtered =
            remember(availableModels, modelSearch) {
                val q = modelSearch.trim()
                if (q.isEmpty()) availableModels else availableModels.filter { it.contains(q, ignoreCase = true) }
            }
        TavernDialog(onDismissRequest = { showModelPicker = false }) {
            TavernDialogTitle(
                title = "选择记忆整理模型",
                subtitle = "共 ${filtered.size} / ${availableModels.size} 个可用模型",
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = modelSearch,
                onValueChange = { modelSearch = it },
                placeholder = { Text("搜索模型 ID…") },
                singleLine = true,
                shape = TavernShape.CardSmall,
                colors = tavernTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(filtered, key = { it }) { model ->
                    Text(
                        text = model,
                        color = if (model == modelId) TavernPalette.PurpleSoft else TavernPalette.TextPrimary,
                        fontSize = 13.sp,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(TavernShape.CardSmall)
                                .clickable {
                                    settings.edit().putString("memory_model_id", model).apply()
                                    onModelIdChange(model)
                                    showModelPicker = false
                                    onStatusChange("已选择记忆整理模型：$model")
                                }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TavernPill(label = "取消", onClick = { showModelPicker = false })
            }
        }
    }
}

private const val INLINE_MEMORY_PROBE_HANDLE = "memory-connection-probe"
private const val PROBE_TIMEOUT_MILLIS = 30_000L
private const val MODEL_LIST_TIMEOUT_MILLIS = 20_000L
private const val ERROR_PREVIEW_CHARS = 160
