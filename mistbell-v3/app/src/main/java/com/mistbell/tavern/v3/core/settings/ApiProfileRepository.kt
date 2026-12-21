@file:Suppress(
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LoopWithTooManyJumpStatements",
    "NestedBlockDepth",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.core.settings

import android.content.Context
import android.content.SharedPreferences
import com.mistbell.tavern.v3.core.security.AndroidKeystoreMemoryCredentialStore
import com.mistbell.tavern.v3.core.security.ChatCredentialStore
import com.mistbell.tavern.v3.feature.settings.ApiProfile
import com.mistbell.tavern.v3.feature.settings.ApiProfileDefaults
import com.mistbell.tavern.v3.feature.settings.ApiProviderPreset
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** Abstraction over encrypted API key storage so [ApiProfileRepository] is JVM-testable. */
interface ApiKeyVault {
    fun save(secret: String): String

    fun resolve(handle: String): String?

    fun contains(handle: String): Boolean

    fun delete(handle: String): Boolean
}

class ChatCredentialStoreVault(
    private val store: ChatCredentialStore,
) : ApiKeyVault {
    override fun save(secret: String): String = store.save(secret)

    override fun resolve(handle: String): String? = store.resolve(handle)

    override fun contains(handle: String): Boolean = store.contains(handle)

    override fun delete(handle: String): Boolean = store.delete(handle)
}

class MemoryCredentialStoreVault(
    private val store: AndroidKeystoreMemoryCredentialStore,
) : ApiKeyVault {
    override fun save(secret: String): String = store.put(secret)

    override fun resolve(handle: String): String? = store.resolve(handle)

    override fun contains(handle: String): Boolean = store.contains(handle)

    override fun delete(handle: String): Boolean = store.delete(handle)
}

/** Which saved API profile each feature uses; null means that feature uses its standalone config. */
data class ApiProfileBindings(
    val activeChatProfileId: String,
    val memoryProfileId: String? = null,
    val imageProfileId: String? = null,
)

/**
 * Backup-safe multi-API profile persistence with one-time migration and flat-key mirroring.
 *
 * Profile metadata lives in [PREF_PROFILES_JSON] (no secrets, no handles). Credential handles live
 * exclusively in [PREF_CREDENTIAL_HANDLES_JSON], whose key name contains `"credential"` so
 * `BackupSource.isBackupCredentialKey()` strips it automatically on export and preserves it on restore.
 */
class ApiProfileRepository(
    private val prefs: SharedPreferences,
    private val chatVault: ApiKeyVault,
    private val memoryVault: ApiKeyVault? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    fun list(): List<ApiProfile> =
        synchronized(lock) {
            ensureMigratedLocked()
            readProfilesWithHandlesLocked()
        }

    fun bindings(): ApiProfileBindings =
        synchronized(lock) {
            ensureMigratedLocked()
            readBindingsLocked(readProfilesWithHandlesLocked())
        }

    fun activeChatProfile(): ApiProfile =
        synchronized(lock) {
            ensureMigratedLocked()
            val profiles = readProfilesWithHandlesLocked()
            val current = readBindingsLocked(profiles)
            profiles.firstOrNull { it.id == current.activeChatProfileId }
                ?: profiles.firstOrNull(ApiProfile::isDefault)
                ?: profiles.first()
        }

    fun resolveApiKey(profile: ApiProfile): String? =
        profile.handle?.takeIf(String::isNotBlank)?.let { handle ->
            runCatching { chatVault.resolve(handle) }.getOrNull()
        }

    fun upsert(
        profile: ApiProfile,
        newApiKey: String? = null,
        clearApiKey: Boolean = false,
        makeActiveIfNew: Boolean = false,
    ): ApiProfile =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked().toMutableList()
            val id = profile.id.trim().ifEmpty { UUID.randomUUID().toString() }
            val index = existing.indexOfFirst { it.id == id }
            val previous = if (index >= 0) existing[index] else null
            val previousHandle = previous?.handle ?: profile.handle

            val finalHandle =
                when {
                    !newApiKey.isNullOrBlank() -> {
                        // Save new secret BEFORE mutating prefs so a Keystore error never wipes old handle.
                        chatVault.save(newApiKey.trim())
                    }
                    clearApiKey -> null
                    else -> previousHandle
                }
            val cleanedHeaders = sanitizeHeaders(profile.customHeaders)
            val saved =
                profile.copy(
                    id = id,
                    name = profile.name.trim().ifEmpty { "未命名配置" },
                    baseUrl = profile.baseUrl.trim(),
                    modelId = profile.modelId.trim(),
                    handle = finalHandle,
                    customHeaders = cleanedHeaders,
                    updatedAtEpochMillis = clockMillis(),
                )
            if (index >= 0) {
                existing[index] = saved
            } else {
                existing += saved
            }
            var currentBindings = readBindingsLocked(existing)
            if (existing.size == 1 || (index < 0 && makeActiveIfNew) || saved.isDefault) {
                currentBindings = currentBindings.copy(activeChatProfileId = id)
            }
            val normalized = markDefault(existing, currentBindings.activeChatProfileId)
            persistStateLocked(normalized, currentBindings)
            mirrorBindingsLocked(normalized, currentBindings)

            if (previousHandle != null && previousHandle != finalHandle && (clearApiKey || !newApiKey.isNullOrBlank())) {
                // Only remove the rotated handle if no other profile references it.
                if (normalized.none { it.handle == previousHandle }) {
                    runCatching { chatVault.delete(previousHandle) }
                }
            }
            normalized.first { it.id == id }
        }

    fun cloneProfile(id: String): ApiProfile? =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked().toMutableList()
            val source = existing.firstOrNull { it.id == id } ?: return null
            val clonedHandle =
                source.handle?.let { srcHandle ->
                    runCatching { chatVault.resolve(srcHandle) }
                        .getOrNull()
                        ?.takeIf(String::isNotBlank)
                        ?.let { secret -> runCatching { chatVault.save(secret) }.getOrNull() }
                }
            val copy =
                source.copy(
                    id = UUID.randomUUID().toString(),
                    name = "${source.name} 副本".take(MAX_PROFILE_NAME_CHARS),
                    handle = clonedHandle,
                    isDefault = false,
                    updatedAtEpochMillis = clockMillis(),
                )
            existing += copy
            val currentBindings = readBindingsLocked(existing)
            val normalized = markDefault(existing, currentBindings.activeChatProfileId)
            persistStateLocked(normalized, currentBindings)
            copy
        }

    fun delete(id: String): Boolean =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked()
            if (existing.size <= 1) return false
            val target = existing.firstOrNull { it.id == id } ?: return false
            val remaining = existing.filterNot { it.id == id }
            val current = readBindingsLocked(existing)
            val nextActive =
                if (current.activeChatProfileId == id) remaining.first().id else current.activeChatProfileId
            val nextBindings =
                ApiProfileBindings(
                    activeChatProfileId = nextActive,
                    memoryProfileId = current.memoryProfileId?.takeUnless { it == id },
                    imageProfileId = current.imageProfileId?.takeUnless { it == id },
                )
            val normalized = markDefault(remaining, nextActive)
            persistStateLocked(normalized, nextBindings)
            mirrorBindingsLocked(normalized, nextBindings)
            target.handle?.let { oldHandle ->
                if (normalized.none { it.handle == oldHandle }) {
                    runCatching { chatVault.delete(oldHandle) }
                }
            }
            true
        }

    fun setActiveChat(id: String): ApiProfile? =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked()
            if (existing.none { it.id == id }) return null
            val nextBindings = readBindingsLocked(existing).copy(activeChatProfileId = id)
            val normalized = markDefault(existing, id)
            persistStateLocked(normalized, nextBindings)
            mirrorBindingsLocked(normalized, nextBindings)
            normalized.first { it.id == id }
        }

    fun bindMemoryProfile(profileId: String?): ApiProfileBindings =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked()
            val validId = profileId?.takeIf { candidate -> existing.any { it.id == candidate } }
            val nextBindings = readBindingsLocked(existing).copy(memoryProfileId = validId)
            persistStateLocked(existing, nextBindings)
            mirrorBindingsLocked(existing, nextBindings)
            nextBindings
        }

    fun bindImageProfile(profileId: String?): ApiProfileBindings =
        synchronized(lock) {
            ensureMigratedLocked()
            val existing = readProfilesWithHandlesLocked()
            val validId = profileId?.takeIf { candidate -> existing.any { it.id == candidate } }
            val nextBindings = readBindingsLocked(existing).copy(imageProfileId = validId)
            persistStateLocked(existing, nextBindings)
            mirrorBindingsLocked(existing, nextBindings)
            nextBindings
        }

    /** Exports profiles without API keys, credential handles, or auth headers. */
    fun exportSanitizedJson(): String =
        synchronized(lock) {
            ensureMigratedLocked()
            val profiles = readProfilesWithHandlesLocked()
            val array = JSONArray()
            profiles.forEach { profile ->
                val safeHeaders =
                    profile.customHeaders.filterKeys { key ->
                        val lower = key.lowercase(Locale.ROOT)
                        "auth" !in lower && "key" !in lower && "token" !in lower && "secret" !in lower
                    }
                array.put(encodeProfileMetadata(profile.copy(customHeaders = safeHeaders)))
            }
            JSONObject()
                .put("format", EXPORT_FORMAT)
                .put("version", FORMAT_VERSION)
                .put("profiles", array)
                .toString(2)
        }

    /** Imports sanitized profiles (appending new IDs so existing profiles & secrets remain untouched). */
    fun importSanitizedJson(rawJson: String): Int =
        synchronized(lock) {
            ensureMigratedLocked()
            val root = JSONObject(rawJson.removePrefix("\uFEFF"))
            val array = root.optJSONArray("profiles") ?: throw IllegalArgumentException("配置 JSON 缺少 profiles 数组。")
            val existing = readProfilesWithHandlesLocked().toMutableList()
            var imported = 0
            for (index in 0 until array.length()) {
                val node = array.optJSONObject(index) ?: continue
                val baseUrl = node.optString("baseUrl", "").trim()
                if (baseUrl.isEmpty()) continue
                val parsed = decodeProfileMetadata(node) ?: continue
                existing +=
                    parsed.copy(
                        id = UUID.randomUUID().toString(),
                        handle = null,
                        isDefault = false,
                        updatedAtEpochMillis = clockMillis(),
                    )
                imported++
            }
            if (imported > 0) {
                val bindings = readBindingsLocked(existing)
                val normalized = markDefault(existing, bindings.activeChatProfileId)
                persistStateLocked(normalized, bindings)
            }
            imported
        }

    private fun ensureMigratedLocked() {
        val raw = prefs.getString(PREF_PROFILES_JSON, null)
        if (!raw.isNullOrBlank()) {
            val parsed = runCatching { decodeProfilesArray(JSONArray(raw)) }.getOrNull()
            if (!parsed.isNullOrEmpty()) return
        }
        val legacyBaseUrl = prefs.getString("chat_api_base_url", ApiProfileDefaults.ODYS_BASE_URL).orEmpty().trim()
        val legacyModel = prefs.getString("chat_model_id", "").orEmpty().trim()
        val legacyName = prefs.getString("chat_profile_name", "").orEmpty().trim()
        val legacyHandle = prefs.getString("chat_credential_handle", null)?.takeIf(String::isNotBlank)
        val initial =
            ApiProfile(
                id = "default",
                name = legacyName.ifBlank { ApiProviderPreset.fromNameOrInfer(null, legacyBaseUrl).label },
                baseUrl = legacyBaseUrl.ifBlank { ApiProfileDefaults.ODYS_BASE_URL },
                modelId = legacyModel,
                handle = legacyHandle,
                isDefault = true,
                stream = prefs.getBoolean("chat_stream_enabled", true),
                thinkingEnabled = prefs.getBoolean("chat_thinking_enabled", false),
                longContext = prefs.getBoolean("chat_long_context", false),
                preset = ApiProviderPreset.fromNameOrInfer(null, legacyBaseUrl),
                customHeaders = decodeHeaders(prefs.getString(PREF_CHAT_CUSTOM_HEADERS_JSON, null)),
                updatedAtEpochMillis = clockMillis(),
            )
        val bindings = ApiProfileBindings(activeChatProfileId = initial.id)
        persistStateLocked(listOf(initial), bindings)
    }

    private fun readProfilesWithHandlesLocked(): List<ApiProfile> {
        val raw = prefs.getString(PREF_PROFILES_JSON, null).orEmpty()
        val parsed = runCatching { decodeProfilesArray(JSONArray(raw)) }.getOrDefault(emptyList())
        val base = parsed.ifEmpty { listOf(ApiProfileDefaults.odys()) }
        val handleMap = readHandleMapLocked()
        return base.map { profile ->
            val handle = handleMap[profile.id]?.takeIf(String::isNotBlank)
            profile.copy(handle = handle)
        }
    }

    private fun readBindingsLocked(profiles: List<ApiProfile>): ApiProfileBindings {
        val raw = prefs.getString(PREF_BINDINGS_JSON, null)
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val ids = profiles.mapTo(HashSet()) { it.id }
        val active =
            json?.optString("activeChatProfileId", "")
                ?.takeIf { it in ids }
                ?: profiles.firstOrNull(ApiProfile::isDefault)?.id
                ?: profiles.first().id
        val memory = json?.optString("memoryProfileId", "")?.takeIf { it.isNotBlank() && it in ids }
        val image = json?.optString("imageProfileId", "")?.takeIf { it.isNotBlank() && it in ids }
        return ApiProfileBindings(activeChatProfileId = active, memoryProfileId = memory, imageProfileId = image)
    }

    private fun readHandleMapLocked(): Map<String, String> {
        val raw = prefs.getString(PREF_CREDENTIAL_HANDLES_JSON, null) ?: return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            json.keys().forEach { key ->
                val value = json.optString(key, "").trim()
                if (value.isNotEmpty()) put(key, value)
            }
        }
    }

    private fun persistStateLocked(
        profiles: List<ApiProfile>,
        bindings: ApiProfileBindings,
    ) {
        val metadataArray = JSONArray()
        val handlesObj = JSONObject()
        profiles.forEach { profile ->
            metadataArray.put(encodeProfileMetadata(profile))
            profile.handle?.takeIf(String::isNotBlank)?.let { handlesObj.put(profile.id, it) }
        }
        val bindingsObj =
            JSONObject()
                .put("activeChatProfileId", bindings.activeChatProfileId)
                .put("memoryProfileId", bindings.memoryProfileId.orEmpty())
                .put("imageProfileId", bindings.imageProfileId.orEmpty())
        prefs.edit()
            .putString(PREF_PROFILES_JSON, metadataArray.toString())
            .putString(PREF_BINDINGS_JSON, bindingsObj.toString())
            .putString(PREF_CREDENTIAL_HANDLES_JSON, handlesObj.toString())
            .apply()
    }

    private fun mirrorBindingsLocked(
        profiles: List<ApiProfile>,
        bindings: ApiProfileBindings,
    ) {
        val active = profiles.firstOrNull { it.id == bindings.activeChatProfileId } ?: profiles.first()
        val editor =
            prefs.edit()
                .putString("chat_profile_name", active.name)
                .putString("chat_api_base_url", active.baseUrl)
                .putString("chat_model_id", active.modelId)
                .putBoolean("chat_stream_enabled", active.stream)
                .putBoolean("chat_thinking_enabled", active.thinkingEnabled)
                .putBoolean("chat_long_context", active.longContext)
                .putString(PREF_CHAT_CUSTOM_HEADERS_JSON, encodeHeaders(active.customHeaders))
        if (active.handle.isNullOrBlank()) {
            editor.remove("chat_credential_handle")
        } else {
            editor.putString("chat_credential_handle", active.handle)
        }

        val boundMemory = bindings.memoryProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
        if (boundMemory != null) {
            editor
                .putString("memory_api_base_url", boundMemory.baseUrl)
                .putString("memory_model_id", boundMemory.modelId)
            val memVault = memoryVault
            if (memVault != null) {
                val previousMemHandle = prefs.getString("memory_api_credential_handle", null)
                val chatSecret = resolveApiKey(boundMemory)
                if (!chatSecret.isNullOrBlank()) {
                    val savedMemHandle = runCatching { memVault.save(chatSecret) }.getOrNull()
                    if (savedMemHandle != null) {
                        editor.putString("memory_api_credential_handle", savedMemHandle)
                        if (previousMemHandle != null && previousMemHandle != savedMemHandle) {
                            runCatching { memVault.delete(previousMemHandle) }
                        }
                    }
                } else {
                    editor.remove("memory_api_credential_handle")
                }
            }
        }

        val boundImage = bindings.imageProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
        if (boundImage != null) {
            editor
                .putString("image_api_base_url", boundImage.baseUrl)
                .putString("image_model_id", boundImage.modelId)
        }
        editor.apply()
    }

    private fun markDefault(
        profiles: List<ApiProfile>,
        activeId: String,
    ): List<ApiProfile> = profiles.map { it.copy(isDefault = it.id == activeId) }

    private fun decodeProfilesArray(array: JSONArray): List<ApiProfile> =
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val node = array.optJSONObject(index) ?: continue
                decodeProfileMetadata(node)?.let(::add)
            }
        }

    private fun encodeProfileMetadata(profile: ApiProfile): JSONObject {
        val headersObj = JSONObject()
        profile.customHeaders.forEach { (k, v) -> headersObj.put(k, v) }
        return JSONObject()
            .put("id", profile.id)
            .put("name", profile.name)
            .put("baseUrl", profile.baseUrl)
            .put("modelId", profile.modelId)
            .put("isDefault", profile.isDefault)
            .put("stream", profile.stream)
            .put("thinkingEnabled", profile.thinkingEnabled)
            .put("longContext", profile.longContext)
            .put("preset", profile.preset.name)
            .put("customHeaders", headersObj)
            .put("updatedAtEpochMillis", profile.updatedAtEpochMillis)
    }

    private fun decodeProfileMetadata(node: JSONObject): ApiProfile? {
        val id = node.optString("id", "").trim().ifEmpty { UUID.randomUUID().toString() }
        val baseUrl = node.optString("baseUrl", "").trim()
        val preset = ApiProviderPreset.fromNameOrInfer(node.optString("preset", ""), baseUrl)
        val headersObj = node.optJSONObject("customHeaders")
        val headers =
            buildMap {
                headersObj?.keys()?.forEach { key ->
                    val trimmedKey = key.trim()
                    val value = headersObj.optString(key, "").trim()
                    if (trimmedKey.isNotEmpty() && value.isNotEmpty()) put(trimmedKey, value)
                }
            }
        return ApiProfile(
            id = id,
            name = node.optString("name", "").trim().ifEmpty { preset.label },
            baseUrl = baseUrl,
            modelId = node.optString("modelId", "").trim(),
            handle = null,
            isDefault = node.optBoolean("isDefault", false),
            stream = node.optBoolean("stream", true),
            thinkingEnabled = node.optBoolean("thinkingEnabled", false),
            longContext = node.optBoolean("longContext", false),
            preset = preset,
            customHeaders = sanitizeHeaders(headers),
            updatedAtEpochMillis = node.optLong("updatedAtEpochMillis", 0L),
        )
    }

    companion object {
        const val PREF_PROFILES_JSON = "api_profiles_v1_json"
        const val PREF_BINDINGS_JSON = "api_bindings_v1_json"
        const val PREF_CREDENTIAL_HANDLES_JSON = "api_profile_credential_handles"
        const val PREF_CHAT_CUSTOM_HEADERS_JSON = "chat_custom_headers_json"
        private const val EXPORT_FORMAT = "mistbell-api-profiles"
        private const val FORMAT_VERSION = 1
        private const val MAX_PROFILE_NAME_CHARS = 40
        private const val MAX_CUSTOM_HEADERS = 12

        fun create(context: Context): ApiProfileRepository {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("mistbell-v3-settings", Context.MODE_PRIVATE)
            return ApiProfileRepository(
                prefs = prefs,
                chatVault = ChatCredentialStoreVault(ChatCredentialStore(app)),
                memoryVault = MemoryCredentialStoreVault(AndroidKeystoreMemoryCredentialStore(app)),
            )
        }

        fun sanitizeHeaders(raw: Map<String, String>): Map<String, String> =
            raw.entries
                .asSequence()
                .map { it.key.trim() to it.value.trim() }
                .filter { (k, v) ->
                    k.isNotEmpty() &&
                        v.isNotEmpty() &&
                        '\r' !in k && '\n' !in k &&
                        '\r' !in v && '\n' !in v &&
                        k.lowercase(Locale.ROOT) !in RESERVED_HEADERS
                }
                .take(MAX_CUSTOM_HEADERS)
                .associate { it }

        fun encodeHeaders(headers: Map<String, String>): String {
            if (headers.isEmpty()) return ""
            val obj = JSONObject()
            headers.forEach { (k, v) -> obj.put(k, v) }
            return obj.toString()
        }

        fun decodeHeaders(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
            val parsed =
                buildMap {
                    obj.keys().forEach { key ->
                        put(key, obj.optString(key, ""))
                    }
                }
            return sanitizeHeaders(parsed)
        }

        private val RESERVED_HEADERS =
            setOf("authorization", "host", "content-length", "content-type", "accept", "transfer-encoding")
    }
}
