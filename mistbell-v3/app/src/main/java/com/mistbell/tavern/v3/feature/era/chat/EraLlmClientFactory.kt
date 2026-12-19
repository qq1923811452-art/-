@file:Suppress(
    "MagicNumber",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.chat

import android.content.Context
import com.mistbell.tavern.v3.core.model.ProviderKind
import com.mistbell.tavern.v3.core.model.ProviderProfile
import com.mistbell.tavern.v3.core.model.ProviderProfileSet
import com.mistbell.tavern.v3.core.security.ChatCredentialStore
import com.mistbell.tavern.v3.feature.chat.ChatGenerationOptions
import com.mistbell.tavern.v3.feature.chat.ChatGenerationPreferences
import com.mistbell.tavern.v3.feature.chat.OpenAiCompatibleChatClient

internal data class EraLlmClientBundle(
    val client: OpenAiCompatibleChatClient,
    val options: ChatGenerationOptions,
    val modelId: String,
)

internal sealed interface EraLlmClientResult {
    data class Ready(val bundle: EraLlmClientBundle) : EraLlmClientResult

    data class Unavailable(val reason: String) : EraLlmClientResult
}

/**
 * 只读复用主设置页已保存的 API 配置与 Keystore 凭据，构造 Era 独立的聊天客户端。
 * 绝不写入或修改原版聊天偏好与会话配置。
 */
internal class EraLlmClientFactory(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val settings =
        appContext.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val credentialStore = ChatCredentialStore(appContext)
    private val generationPrefs = ChatGenerationPreferences(settings)

    @Suppress("LongMethod")
    fun create(): EraLlmClientResult {
        val baseUrl =
            settings.getString(KEY_BASE_URL, DEFAULT_BASE_URL)
                .orEmpty()
                .trim()
        val modelId =
            settings.getString(KEY_MODEL_ID, "")
                .orEmpty()
                .trim()
        if (baseUrl.isBlank()) {
            return EraLlmClientResult.Unavailable("未配置 API Base URL，请先在主设置页填写。")
        }
        if (modelId.isBlank()) {
            return EraLlmClientResult.Unavailable("未配置模型 ID，请先在主设置页填写聊天模型。")
        }
        val handle = generationPrefs.credentialHandle
        val isLoopback = isLoopbackEndpoint(baseUrl)
        if (!isLoopback && (handle == null || !credentialStore.contains(handle))) {
            return EraLlmClientResult.Unavailable("未找到已保存的 API Key，请先在主设置页的 API 配置中保存密钥。")
        }

        val thinkingOn =
            settings.getString(KEY_THINKING_ON_TEMPLATE, null)
                ?.takeIf(String::isNotBlank)
                ?: inferThinkingTemplate(baseUrl, modelId, enabled = true)
        val thinkingOff =
            settings.getString(KEY_THINKING_OFF_TEMPLATE, null)
                ?.takeIf(String::isNotBlank)
                ?: inferThinkingTemplate(baseUrl, modelId, enabled = false)

        val profile =
            ProviderProfile(
                id = ERA_PROFILE_ID,
                kind = ProviderKind.CHAT,
                baseUrl = baseUrl,
                modelId = modelId,
                credentialHandle = handle,
                thinkingBodyTemplate = thinkingOn,
                thinkingDisabledBody = thinkingOff,
            )
        val providerSet =
            runCatching {
                ProviderProfileSet(
                    profiles = listOf(profile),
                    selectedProfileIds = mapOf(ProviderKind.CHAT to profile.id),
                )
            }.getOrElse {
                return EraLlmClientResult.Unavailable("聊天 API 配置无效，请检查地址与模型设置。")
            }

        val isThinkingOn = generationPrefs.thinkingEnabled
        val lengthPreset =
            com.mistbell.tavern.v3.feature.era.memory.EraChatFeaturePrefs.loadReplyLengthPreset(appContext)
        val tokenCap =
            if (isThinkingOn) {
                maxOf(lengthPreset.maxTokensCap + 1024, MAX_THINKING_STAGE_TOKENS)
            } else {
                lengthPreset.maxTokensCap
            }
        val maxTokens = maxOf(readMaxTokens(), lengthPreset.maxTokensCap).coerceIn(MIN_TOKENS, tokenCap)
        val temperature =
            runCatching { settings.getFloat(KEY_TEMPERATURE, DEFAULT_TEMPERATURE) }
                .getOrDefault(DEFAULT_TEMPERATURE)
                .toDouble()
                .coerceIn(MIN_TEMPERATURE, MAX_STAGE_TEMPERATURE)

        val options =
            ChatGenerationOptions(
                temperature = temperature,
                maxTokens = maxTokens,
                includeUsage = true,
                stream = generationPrefs.streamEnabled,
                thinkingEnabled = generationPrefs.thinkingEnabled,
            )
        val client =
            OpenAiCompatibleChatClient(
                providers = providerSet,
                credentials = credentialStore,
            )
        return EraLlmClientResult.Ready(
            EraLlmClientBundle(
                client = client,
                options = options,
                modelId = modelId,
            ),
        )
    }

    private fun readMaxTokens(): Int =
        runCatching { settings.getInt(KEY_MAX_TOKENS, DEFAULT_MAX_TOKENS) }
            .recoverCatching {
                settings.getString(KEY_MAX_TOKENS, null)?.trim()?.toIntOrNull() ?: DEFAULT_MAX_TOKENS
            }
            .getOrDefault(DEFAULT_MAX_TOKENS)

    private fun isLoopbackEndpoint(baseUrl: String): Boolean {
        val lower = baseUrl.lowercase()
        return lower.startsWith("http://127.0.0.1") ||
            lower.startsWith("http://localhost") ||
            lower.startsWith("http://[::1]")
    }

    private fun inferThinkingTemplate(
        baseUrl: String,
        modelId: String,
        enabled: Boolean,
    ): String? {
        val url = baseUrl.lowercase()
        val model = modelId.lowercase()
        val type = if (enabled) "enabled" else "disabled"
        return when {
            url.contains("deepseek") || model.contains("deepseek") ->
                "{\"thinking\":{\"type\":\"$type\"}}"
            url.contains("dashscope") || url.contains("aliyuncs") ->
                "{\"enable_thinking\":$enabled}"
            url.contains("openrouter") ->
                "{\"reasoning\":{\"enabled\":$enabled}}"
            url.contains("volces") || url.contains("volcengine") || url.contains("ark.cn-beijing") ->
                "{\"thinking\":{\"type\":\"$type\"}}"
            url.contains("bigmodel.cn") ->
                "{\"thinking\":{\"type\":\"$type\"}}"
            url.contains("siliconflow") ->
                "{\"enable_thinking\":$enabled}"
            else -> null
        }
    }

    private companion object {
        const val SETTINGS_PREFS = "mistbell-v3-settings"
        const val KEY_BASE_URL = "chat_api_base_url"
        const val KEY_MODEL_ID = "chat_model_id"
        const val KEY_MAX_TOKENS = "chat_max_tokens"
        const val KEY_TEMPERATURE = "chat_temperature"
        const val KEY_THINKING_ON_TEMPLATE = "chat_thinking_template"
        const val KEY_THINKING_OFF_TEMPLATE = "chat_thinking_disabled_template"
        const val DEFAULT_BASE_URL = "https://api.odys.work/v1"
        const val ERA_PROFILE_ID = "era-isolated-chat"
        const val DEFAULT_MAX_TOKENS = 600
        const val MIN_TOKENS = 128
        const val MAX_NORMAL_STAGE_TOKENS = 768
        const val MAX_THINKING_STAGE_TOKENS = 2048
        const val DEFAULT_TEMPERATURE = 0.7f
        const val MIN_TEMPERATURE = 0.0
        const val MAX_STAGE_TEMPERATURE = 0.85
    }
}
