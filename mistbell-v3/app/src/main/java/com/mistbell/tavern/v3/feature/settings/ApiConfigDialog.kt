@file:Suppress("CyclomaticComplexMethod", "MagicNumber", "TooGenericExceptionCaught", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import com.mistbell.tavern.v3.core.network.ChatConnectionTester
import com.mistbell.tavern.v3.core.network.EndpointPolicy
import com.mistbell.tavern.v3.core.settings.ApiProfileRepository
import com.mistbell.tavern.v3.feature.memory.MemoryModelCatalogClient
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogActions
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors
import kotlinx.coroutines.launch

private const val DIALOG_MAX_HEIGHT_DP = 520
private const val CONTENT_SPACING_DP = 10
private const val PROFILE_NAME_MAX_LENGTH = 40
private const val BASE_URL_MAX_LENGTH = 2048
private const val API_KEY_MAX_LENGTH = 4096
private const val MODEL_ID_MAX_LENGTH = 200

/**
 * 新增或编辑一条 API 配置的夜酒馆玻璃弹窗。
 *
 * 支持服务商预设、一键拉取/搜索模型、沿用已存密钥测试连接、自定义 HTTP 头与流式/思考开关。
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
fun ApiConfigDialog(
    initial: ApiProfile,
    onDismiss: () -> Unit,
    onConfirm: (ApiProfile, String) -> Unit,
    resolveSavedApiKey: (String) -> String? = { null },
) {
    val state = remember(initial) { ApiConfigFormState(initial) }
    val scope = rememberCoroutineScope()
    var showModelPicker by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var modelSearch by remember { mutableStateOf("") }
    var fetchingModels by remember { mutableStateOf(false) }
    var testingConnection by remember { mutableStateOf(false) }

    fun effectiveApiKey(): String =
        state.apiKey.trim().ifEmpty {
            initial.handle?.takeIf(String::isNotBlank)?.let(resolveSavedApiKey).orEmpty()
        }

    TavernDialog(onDismissRequest = onDismiss) {
        TavernDialogTitle(
            title = if (initial.id.isBlank()) "新增 API 配置" else "编辑 API 配置",
            subtitle = "所有密钥加密保存在系统 Keystore，不随备份明文导出",
        )
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .heightIn(max = DIALOG_MAX_HEIGHT_DP.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(CONTENT_SPACING_DP.dp),
        ) {
            PresetPickerRow(
                selected = state.preset,
                onSelect = { preset ->
                    state.preset = preset
                    if (preset.defaultBaseUrl.isNotEmpty()) {
                        state.baseUrl = preset.defaultBaseUrl
                    }
                    if (state.name.isBlank() || ApiProviderPreset.entries.any { it.label == state.name.trim() }) {
                        state.name = preset.label
                    }
                    if (state.modelId.isBlank() && preset.sampleModel.isNotEmpty()) {
                        state.modelId = preset.sampleModel
                    }
                },
            )
            ApiField(
                value = state.name,
                onValueChange = { state.name = it.take(PROFILE_NAME_MAX_LENGTH) },
                label = "配置名称",
                placeholder = "例如：主力 DeepSeek / 备用 Gemini",
                supportingText = "${state.name.length}/$PROFILE_NAME_MAX_LENGTH",
            )
            ApiField(
                value = state.baseUrl,
                onValueChange = { state.baseUrl = it.take(BASE_URL_MAX_LENGTH) },
                label = "API Base URL",
                placeholder = "https://api.example.com/v1",
                supportingText = "支持 OpenAI 兼容协议，含本地 http://127.0.0.1 环回地址。",
            )
            OutlinedTextField(
                value = state.apiKey,
                onValueChange = { state.apiKey = it.take(API_KEY_MAX_LENGTH) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API 密钥") },
                placeholder = { Text(if (state.hasSavedHandle) "留空沿用已保存密钥" else "输入 API Key（本地环回可留空）") },
                supportingText = {
                    Text(
                        text =
                            if (state.hasSavedHandle) {
                                "已保存加密凭据；输入新密钥将安全轮换旧密钥。"
                            } else {
                                "确认后写入 Android Keystore。"
                            },
                        color = TavernPalette.TextTertiary,
                        fontSize = 11.sp,
                    )
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                colors = tavernTextFieldColors(),
                shape = TavernShape.CardSmall,
            )
            ApiField(
                value = state.modelId,
                onValueChange = { state.modelId = it.take(MODEL_ID_MAX_LENGTH) },
                label = "模型 ID",
                placeholder = "例如：deepseek-chat / gemini-2.5-flash",
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TavernPill(
                    label = if (fetchingModels) "获取中…" else "获取模型",
                    enabled = !fetchingModels && state.baseUrl.isNotBlank(),
                    onClick = {
                        fetchingModels = true
                        state.testStatus = "正在拉取模型列表…"
                        scope.launch {
                            runCatching {
                                MemoryModelCatalogClient().fetch(
                                    baseUrl = state.baseUrl.trim(),
                                    apiKey = effectiveApiKey().takeIf(String::isNotBlank),
                                    customHeaders = state.buildHeadersMap(),
                                )
                            }.onSuccess { models ->
                                fetchedModels = models
                                modelSearch = ""
                                showModelPicker = true
                                state.testStatus = "已获取 ${models.size} 个模型。"
                            }.onFailure { err ->
                                state.testStatus = "获取模型失败：${err.message ?: err.javaClass.simpleName}"
                            }
                            fetchingModels = false
                        }
                    },
                )
                TavernPill(
                    label = if (testingConnection) "测试中…" else "测试连接",
                    enabled = !testingConnection && state.baseUrl.isNotBlank() && state.modelId.isNotBlank(),
                    onClick = {
                        val keyToUse = effectiveApiKey()
                        val isLoopback = EndpointPolicy.isLoopbackHttp(state.baseUrl)
                        if (keyToUse.isBlank() && !isLoopback) {
                            state.testStatus = "请先填写 API Key 再测试连接。"
                            return@TavernPill
                        }
                        testingConnection = true
                        state.testStatus = "正在测试连接…"
                        scope.launch {
                            val result =
                                ChatConnectionTester().test(
                                    baseUrl = state.baseUrl,
                                    modelId = state.modelId,
                                    apiKey = keyToUse,
                                    customHeaders = state.buildHeadersMap(),
                                )
                            state.testStatus = result.message
                            testingConnection = false
                        }
                    },
                )
                TavernPill(
                    label = if (state.showHeaders) "收起请求头" else "自定义请求头 (${state.headers.size})",
                    onClick = { state.showHeaders = !state.showHeaders },
                )
            }
            if (state.testStatus.isNotBlank()) {
                Text(
                    text = state.testStatus,
                    color =
                        if (state.testStatus.contains("失败") || state.testStatus.contains("请先")) {
                            TavernPalette.Danger
                        } else {
                            TavernPalette.PurpleSoft
                        },
                    fontSize = 12.sp,
                )
            }
            if (state.showHeaders) {
                CustomHeadersEditor(state)
            }
            ApiConfigSwitchSection(state)
        }
        TavernDialogActions(
            confirmLabel = "保存配置",
            onConfirm = { onConfirm(state.toProfile(initial), state.apiKey) },
            onDismiss = onDismiss,
            confirmEnabled = state.canConfirm,
        )
    }

    if (showModelPicker) {
        ModelPickerDialog(
            models = fetchedModels,
            search = modelSearch,
            onSearchChange = { modelSearch = it },
            onSelect = { picked ->
                state.modelId = picked.take(MODEL_ID_MAX_LENGTH)
                showModelPicker = false
            },
            onDismiss = { showModelPicker = false },
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun PresetPickerRow(
    selected: ApiProviderPreset,
    onSelect: (ApiProviderPreset) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("服务商预设", color = TavernPalette.TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ApiProviderPreset.entries.forEach { preset ->
                val isSelected = preset == selected
                Text(
                    text = preset.label,
                    color = if (isSelected) Color.White else TavernPalette.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .background(if (isSelected) TavernPalette.Purple else TavernPalette.Glass)
                            .border(
                                1.dp,
                                if (isSelected) TavernPalette.Purple else TavernPalette.Border,
                                CircleShape,
                            )
                            .clickable { onSelect(preset) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun CustomHeadersEditor(state: ApiConfigFormState) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(TavernShape.CardSmall)
                .background(TavernPalette.Glass)
                .border(1.dp, TavernPalette.Border, TavernShape.CardSmall)
                .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("附加 HTTP 请求头（如 HTTP-Referer / X-Title）", color = TavernPalette.TextSecondary, fontSize = 11.sp)
            TavernPill(label = "＋ 添加", onClick = { state.headers.add("" to "") })
        }
        state.headers.forEachIndexed { index, (k, v) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = k,
                    onValueChange = { state.headers[index] = it to v },
                    modifier = Modifier.weight(1f),
                    label = { Text("Header") },
                    singleLine = true,
                    colors = tavernTextFieldColors(),
                    shape = TavernShape.CardSmall,
                )
                OutlinedTextField(
                    value = v,
                    onValueChange = { state.headers[index] = k to it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Value") },
                    singleLine = true,
                    colors = tavernTextFieldColors(),
                    shape = TavernShape.CardSmall,
                )
                TavernPill(label = "删", onClick = { state.headers.removeAt(index) }, danger = true)
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ModelPickerDialog(
    models: List<String>,
    search: String,
    onSearchChange: (String) -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val filtered =
        remember(models, search) {
            val q = search.trim()
            if (q.isEmpty()) models else models.filter { it.contains(q, ignoreCase = true) }
        }
    TavernDialog(onDismissRequest = onDismiss) {
        TavernDialogTitle(title = "选择模型", subtitle = "共 ${filtered.size} / ${models.size} 个可用模型")
        OutlinedTextField(
            value = search,
            onValueChange = onSearchChange,
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            label = { Text("搜索模型名") },
            singleLine = true,
            colors = tavernTextFieldColors(),
            shape = TavernShape.CardSmall,
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(filtered, key = { it }) { model ->
                Text(
                    text = model,
                    color = TavernPalette.TextPrimary,
                    fontSize = 13.sp,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(TavernShape.CardSmall)
                            .background(TavernPalette.Glass)
                            .clickable { onSelect(model) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }
        TavernDialogActions(confirmLabel = "关闭", onConfirm = onDismiss, onDismiss = onDismiss)
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ApiField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    supportingText: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        supportingText = supportingText?.let { text -> { Text(text, color = TavernPalette.TextTertiary, fontSize = 11.sp) } },
        singleLine = true,
        colors = tavernTextFieldColors(),
        shape = TavernShape.CardSmall,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun ApiConfigSwitchSection(state: ApiConfigFormState) {
    val switchColors =
        SwitchDefaults.colors(
            checkedThumbColor = TavernPalette.Purple,
            checkedTrackColor = TavernPalette.Purple.copy(alpha = 0.45f),
            uncheckedThumbColor = TavernPalette.TextTertiary,
            uncheckedTrackColor = TavernPalette.Border,
        )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ApiConfigSwitchRow(
            title = "SSE 流式输出",
            description = "逐段接收回复；关闭后等待整段返回。",
            checked = state.stream,
            colors = switchColors,
            onCheckedChange = { state.stream = it },
        )
        ApiConfigSwitchRow(
            title = "1M 超长上下文",
            description = "允许请求超长上下文窗口（仅部分模型支持）。",
            checked = state.longContext,
            colors = switchColors,
            onCheckedChange = { state.longContext = it },
        )
        ApiConfigSwitchRow(
            title = "启用模型思考",
            description = "对支持思考链的模型开启深度推理（关闭则请求禁用思考）。",
            checked = state.thinkingEnabled,
            colors = switchColors,
            onCheckedChange = { state.thinkingEnabled = it },
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ApiConfigSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    colors: androidx.compose.material3.SwitchColors,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = TavernPalette.TextPrimary, fontSize = 14.sp)
            Text(text = description, color = TavernPalette.TextTertiary, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, colors = colors)
    }
}

private class ApiConfigFormState(initial: ApiProfile) {
    var name by mutableStateOf(initial.name)
    var preset by mutableStateOf(initial.preset)
    var baseUrl by mutableStateOf(initial.baseUrl)
    var apiKey by mutableStateOf("")
    var modelId by mutableStateOf(initial.modelId)
    var stream by mutableStateOf(initial.stream)
    var thinkingEnabled by mutableStateOf(initial.thinkingEnabled)
    var longContext by mutableStateOf(initial.longContext)
    var testStatus by mutableStateOf("")
    var showHeaders by mutableStateOf(initial.customHeaders.isNotEmpty())
    val headers =
        mutableStateListOf<Pair<String, String>>().apply {
            initial.customHeaders.forEach { (k, v) -> add(k to v) }
        }
    val hasSavedHandle: Boolean = !initial.handle.isNullOrBlank()

    val canConfirm: Boolean
        get() = name.isNotBlank() && baseUrl.isNotBlank()

    fun buildHeadersMap(): Map<String, String> =
        ApiProfileRepository.sanitizeHeaders(
            headers.filter { it.first.isNotBlank() && it.second.isNotBlank() }.toMap(),
        )

    fun toProfile(initial: ApiProfile): ApiProfile =
        initial.copy(
            name = name.trim(),
            preset = preset,
            baseUrl = baseUrl.trim(),
            modelId = modelId.trim(),
            stream = stream,
            thinkingEnabled = thinkingEnabled,
            longContext = longContext,
            customHeaders = buildHeadersMap(),
        )
}
