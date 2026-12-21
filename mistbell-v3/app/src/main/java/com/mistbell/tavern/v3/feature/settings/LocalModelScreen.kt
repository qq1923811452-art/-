package com.mistbell.tavern.v3.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.core.inference.BackendEvidence
import com.mistbell.tavern.v3.core.inference.InferenceBackend
import com.mistbell.tavern.v3.core.inference.InferencePhase
import com.mistbell.tavern.v3.core.inference.InferenceRuntimeStatus
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill
import com.mistbell.tavern.v3.ui.tavern.TavernSectionLabel
import com.mistbell.tavern.v3.ui.tavern.TavernSubScreenScaffold
import com.mistbell.tavern.v3.ui.tavern.rememberTavernScrollState

/** Compact page for the on-device embedding model and NPU diagnostics. */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
fun LocalModelScreen(
    inferenceStatus: InferenceRuntimeStatus,
    operationMessage: String,
    operationBusy: Boolean,
    qualcommModelSelected: Boolean,
    selectedEmbeddingDimensions: Int,
    allowCustomModel: Boolean,
    onAllowCustomModelChange: (Boolean) -> Unit,
    onSelectModelProfile: (Boolean) -> Unit,
    onCycleEmbeddingDimensions: () -> Unit,
    onDownloadModel: () -> Unit,
    onImportModel: () -> Unit,
    onRunEmbeddingTest: () -> Unit,
    onRunNpuDiagnosticProbe: () -> Unit,
    onRunAlternateBackendBenchmark: () -> Unit,
    onExportNpuEvidence: () -> Unit,
    onExportLogs: () -> Unit,
    onBack: () -> Unit,
) {
    TavernSubScreenScaffold(
        title = "模型与 NPU",
        subtitle = "本地 EmbeddingGemma 2 与硬件加速诊断",
        onBack = onBack,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberTavernScrollState("local_model"))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TavernSectionLabel("运行状态")
            TavernGlassCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ModelStatusBlock(inferenceStatus)
                    if (operationMessage.isNotBlank()) {
                        Text(
                            text = operationMessage,
                            color = TavernPalette.PurpleSoft,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            TavernSectionLabel("模型包与向量维度")
            TavernGlassCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TavernPill(
                            label = if (qualcommModelSelected) "通用版" else "✓ 通用版",
                            onClick = { onSelectModelProfile(false) },
                            filled = !qualcommModelSelected,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                        TavernPill(
                            label = if (qualcommModelSelected) "✓ SM8650 专用" else "SM8650 专用",
                            onClick = { onSelectModelProfile(true) },
                            filled = qualcommModelSelected,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "输出向量维度：$selectedEmbeddingDimensions",
                                color = TavernPalette.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "支持 MRL 维度切换（变更后会自动重建索引）",
                                color = TavernPalette.TextTertiary,
                                fontSize = 11.sp,
                            )
                        }
                        TavernPill(
                            label = "切换维度",
                            onClick = onCycleEmbeddingDimensions,
                            enabled = !operationBusy,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "允许自定义模型",
                                color = TavernPalette.TextPrimary,
                                fontSize = 14.sp,
                            )
                            Text(
                                text = "默认只接受官方 SHA-256；打开后可导入自制或量化模型",
                                color = TavernPalette.TextTertiary,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                            )
                        }
                        Switch(
                            checked = allowCustomModel,
                            onCheckedChange = onAllowCustomModelChange,
                            colors =
                                SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = TavernPalette.Purple,
                                    uncheckedThumbColor = TavernPalette.TextSecondary,
                                    uncheckedTrackColor = TavernPalette.GlassHover,
                                ),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TavernPill(
                            label = "下载 / 重下模型",
                            onClick = onDownloadModel,
                            filled = true,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                        TavernPill(
                            label = "导入 .litertlm",
                            onClick = onImportModel,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            TavernSectionLabel("诊断与基准")
            TavernGlassCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TavernPill(
                        label = "初始化后执行真实向量测试",
                        onClick = onRunEmbeddingTest,
                        filled = true,
                        enabled = !operationBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TavernPill(
                            label = "NPU 长度矩阵",
                            onClick = onRunNpuDiagnosticProbe,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                        TavernPill(
                            label = "GPU / CPU 基准",
                            onClick = onRunAlternateBackendBenchmark,
                            enabled = !operationBusy,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TavernPill(
                            label = "导出 NPU 证据",
                            onClick = onExportNpuEvidence,
                            modifier = Modifier.weight(1f),
                        )
                        TavernPill(
                            label = "导出诊断日志",
                            onClick = onExportLogs,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Suppress("FunctionNaming", "CyclomaticComplexMethod", "LongMethod")
@Composable
private fun ModelStatusBlock(status: InferenceRuntimeStatus) {
    val evidenceVerified =
        status.backendEvidence == BackendEvidence.RUNTIME_REPORTED ||
            status.backendEvidence == BackendEvidence.DEVICE_VERIFIED
    val backend =
        when (status.backend) {
            InferenceBackend.NPU -> "NPU"
            InferenceBackend.GPU -> "GPU"
            InferenceBackend.CPU -> "CPU"
            InferenceBackend.UNKNOWN -> if (evidenceVerified) "待本次启动执行" else "未验证"
        }
    val phase =
        when (status.phase) {
            InferencePhase.NOT_INITIALIZED -> {
                if (evidenceVerified) "本次进程尚未运行引擎（设备证据已验证）" else "尚未初始化"
            }
            InferencePhase.LOADING_MODEL -> "正在加载模型"
            InferencePhase.INITIALIZED -> "已初始化，尚未执行推理"
            InferencePhase.READY -> "已就绪"
            InferencePhase.RUNNING -> "正在推理"
            InferencePhase.FALLBACK -> "已回退"
            InferencePhase.FAILED -> "初始化/推理失败"
        }
    val evidence =
        when (status.backendEvidence) {
            BackendEvidence.NOT_AVAILABLE -> "未验证"
            BackendEvidence.CONFIGURED_ONLY -> "仅配置成功，未独立确认硬件调用"
            BackendEvidence.RUNTIME_REPORTED ->
                when {
                    status.backend == InferenceBackend.NPU -> "运行时证据已验证（本次启动已执行）"
                    status.phase == InferencePhase.FAILED -> "运行时证据已验证；上次执行失败"
                    else -> "运行时证据已验证，本次启动尚未执行"
                }
            BackendEvidence.DEVICE_VERIFIED -> "设备侧证据确认"
        }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "$phase · 实际后端：$backend",
            color = TavernPalette.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text("实际验证：$evidence", color = TavernPalette.TextSecondary, fontSize = 12.sp)
        status.modelId?.let { Text("模型：$it", color = TavernPalette.TextTertiary, fontSize = 12.sp) }
        status.acceleratorName?.let {
            Text("配置后端：$it", color = TavernPalette.TextTertiary, fontSize = 12.sp)
        }
        status.lastExecutionMillis?.let {
            Text("最近耗时：$it ms", color = TavernPalette.TextTertiary, fontSize = 12.sp)
        }
        status.fallbackReason?.let {
            Text("回退原因：$it", color = TavernPalette.Warm, fontSize = 12.sp)
        }
        status.lastError?.let {
            Text("错误：$it", color = TavernPalette.Danger, fontSize = 12.sp)
        }
    }
}
