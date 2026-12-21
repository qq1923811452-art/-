package com.mistbell.tavern.v3.core.network

import com.mistbell.tavern.v3.core.settings.ApiProfileRepository
import com.mistbell.tavern.v3.feature.chat.ChatCompletionParser
import com.mistbell.tavern.v3.feature.memory.MemoryProviderCompatibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Sends one minimal chat completion to verify endpoint, model and key together. */
class ChatConnectionTester(
    private val client: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
) {
    data class Result(val success: Boolean, val message: String)

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    suspend fun test(
        baseUrl: String,
        modelId: String,
        apiKey: String,
        customHeaders: Map<String, String> = emptyMap(),
    ): Result =
        withContext(Dispatchers.IO) {
            val trimmedBase = baseUrl.trim()
            val trimmedModel = modelId.trim()
            val trimmedKey = apiKey.trim()
            if (trimmedBase.isBlank() || trimmedModel.isBlank()) {
                return@withContext Result(false, "请先填写地址和模型 ID。")
            }
            val validation = EndpointPolicy.validateBaseUrl(trimmedBase)
            val normalizedBaseUrl = validation.normalizedBaseUrl
            if (!validation.isAllowed || normalizedBaseUrl == null) {
                return@withContext Result(
                    false,
                    "连接失败：${validation.reason ?: "地址不安全。"}",
                )
            }
            val isLoopback = EndpointPolicy.isLoopbackHttp(normalizedBaseUrl)
            if (trimmedKey.isBlank() && !isLoopback) {
                return@withContext Result(false, "请先填写 API Key。")
            }
            val started = System.nanoTime()
            runCatching {
                val endpoint =
                    if (normalizedBaseUrl.endsWith("/chat/completions")) {
                        normalizedBaseUrl
                    } else {
                        normalizedBaseUrl + "/chat/completions"
                    }
                val capability = MemoryProviderCompatibility.resolveCapability(normalizedBaseUrl, trimmedModel)
                val payload =
                    JSONObject()
                        .put("model", trimmedModel)
                        .put("stream", false)
                        .put(
                            if (capability.useMaxCompletionTokens) "max_completion_tokens" else "max_tokens",
                            1,
                        )
                        .put(
                            "messages",
                            org.json.JSONArray().put(
                                JSONObject().put("role", "user").put("content", "ping"),
                            ),
                        )
                val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val requestBuilder =
                    Request.Builder()
                        .url(endpoint)
                        .header("Accept", "application/json")
                        .post(body)
                if (trimmedKey.isNotBlank()) {
                    requestBuilder.header("Authorization", "Bearer $trimmedKey")
                }
                ApiProfileRepository.sanitizeHeaders(customHeaders).forEach { (k, v) ->
                    requestBuilder.header(k, v)
                }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    val elapsed = (System.nanoTime() - started) / NANOS_PER_MILLI
                    val contentType = response.header("Content-Type")
                    val text = runCatching { response.peekBody(MAX_DIAGNOSTIC_BODY_BYTES).string() }.getOrNull()
                    val json = text?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val providerError = ChatCompletionParser.providerErrorMessage(json)
                    when {
                        ChatCompletionParser.isHtmlResponse(contentType, text) ->
                            Result(false, "连接失败：接口返回 HTML 页面，请检查 Base URL（${elapsed}ms）。")
                        response.isSuccessful && providerError == null ->
                            Result(true, "连接成功（${elapsed}ms）。")
                        providerError != null ->
                            Result(false, "连接失败：HTTP ${response.code} · $providerError（${elapsed}ms）。")
                        else ->
                            Result(false, "连接失败：HTTP ${response.code}（${elapsed}ms）。")
                    }
                }
            }.getOrElse { error ->
                Result(false, "连接失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
}

private const val CONNECT_TIMEOUT_SECONDS = 15L
private const val READ_TIMEOUT_SECONDS = 30L
private const val NANOS_PER_MILLI = 1_000_000
private const val MAX_DIAGNOSTIC_BODY_BYTES = 16L * 1024L
