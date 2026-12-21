package com.mistbell.tavern.v3.feature.settings

/**
 * Built-in provider presets for quick multi-API profile setup.
 */
enum class ApiProviderPreset(
    val label: String,
    val defaultBaseUrl: String,
    val sampleModel: String,
) {
    OPENAI_COMPATIBLE("OpenAI 兼容", "https://api.openai.com/v1", "gpt-4o-mini"),
    ODYS("Odys", "https://api.odys.work/v1", ""),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4"),
    SILICONFLOW("硅基流动", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct"),
    DASHSCOPE("通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    VOLCENGINE("火山方舟", "https://ark.cn-beijing.volces.com/api/v3", ""),
    BIGMODEL("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-plus"),
    LOCAL_LOOPBACK("本地 Ollama", "http://127.0.0.1:11434/v1", "qwen2.5:7b"),
    CUSTOM("自定义", "", ""),
    ;

    companion object {
        private val HOST_PRESETS =
            listOf(
                "odys.work" to ODYS,
                "deepseek.com" to DEEPSEEK,
                "generativelanguage.googleapis.com" to GEMINI,
                "openrouter.ai" to OPENROUTER,
                "siliconflow" to SILICONFLOW,
                "dashscope.aliyuncs.com" to DASHSCOPE,
                "volces.com" to VOLCENGINE,
                "bigmodel.cn" to BIGMODEL,
                "127.0.0.1" to LOCAL_LOOPBACK,
                "localhost" to LOCAL_LOOPBACK,
                "[::1]" to LOCAL_LOOPBACK,
                "openai.com" to OPENAI_COMPATIBLE,
            )

        fun fromNameOrInfer(
            rawName: String?,
            baseUrl: String,
        ): ApiProviderPreset {
            val byName =
                rawName?.trim()?.takeIf(String::isNotEmpty)?.let { name ->
                    entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                }
            if (byName != null) return byName
            val lower = baseUrl.trim().lowercase(java.util.Locale.ROOT)
            return HOST_PRESETS.firstOrNull { (host, _) -> host in lower }?.second ?: CUSTOM
        }
    }
}

/**
 * 设置页多 API 配置的纯数据模型。
 *
 * [handle] 只保存凭据的不透明句柄，不保存明文 API 密钥。本文件不读取本地设置，
 * 也不访问数据库或网络；持久化由上层 [com.mistbell.tavern.v3.core.settings.ApiProfileRepository] 负责。
 */
data class ApiProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val modelId: String,
    val handle: String? = null,
    val isDefault: Boolean = false,
    val stream: Boolean = true,
    val thinkingEnabled: Boolean = false,
    val longContext: Boolean = false,
    val preset: ApiProviderPreset = ApiProviderPreset.OPENAI_COMPATIBLE,
    val customHeaders: Map<String, String> = emptyMap(),
    val updatedAtEpochMillis: Long = 0L,
) {
    val hasKey: Boolean get() = !handle.isNullOrBlank()
}

/**
 * 内置 API 配置的默认值。
 */
object ApiProfileDefaults {
    const val ODYS_ID = "odys"
    const val ODYS_NAME = "Odys"
    const val ODYS_BASE_URL = "https://api.odys.work/v1"

    /**
     * 返回 Odys 官方 OpenAI 兼容端点的初始配置。
     *
     * 模型留空，由用户在设置页按实际订阅填写；密钥句柄在保存后由上层写入。
     */
    fun odys(): ApiProfile =
        ApiProfile(
            id = ODYS_ID,
            name = ODYS_NAME,
            baseUrl = ODYS_BASE_URL,
            modelId = "",
            handle = null,
            isDefault = true,
            stream = true,
            thinkingEnabled = false,
            longContext = false,
            preset = ApiProviderPreset.ODYS,
        )
}
