package com.mistbell.tavern.v3.core.settings

import android.content.SharedPreferences
import com.mistbell.tavern.v3.core.backup.isBackupCredentialKey
import com.mistbell.tavern.v3.feature.settings.ApiProfile
import com.mistbell.tavern.v3.feature.settings.ApiProviderPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiProfileRepositoryTest {
    @Test
    fun migratesLegacyFlatSettingsAndKeepsCredentialHandlesBackupExcluded() {
        val prefs = InMemorySharedPreferences()
        val chatVault = FakeApiKeyVault()
        val legacyHandle = chatVault.save("sk-legacy-secret")
        prefs.edit()
            .putString("chat_profile_name", "主力 DeepSeek")
            .putString("chat_api_base_url", "https://api.deepseek.com/v1")
            .putString("chat_model_id", "deepseek-chat")
            .putString("chat_credential_handle", legacyHandle)
            .putBoolean("chat_stream_enabled", true)
            .putBoolean("chat_thinking_enabled", true)
            .apply()

        val repo = ApiProfileRepository(prefs, chatVault, FakeApiKeyVault())
        val profiles = repo.list()
        assertEquals(1, profiles.size)
        val migrated = profiles.single()
        assertEquals("主力 DeepSeek", migrated.name)
        assertEquals("https://api.deepseek.com/v1", migrated.baseUrl)
        assertEquals("deepseek-chat", migrated.modelId)
        assertEquals(legacyHandle, migrated.handle)
        assertEquals(ApiProviderPreset.DEEPSEEK, migrated.preset)
        assertTrue(migrated.isDefault)

        // Credential handles MUST live in a backup-excluded key; profiles metadata MUST NOT contain handle.
        assertTrue(isBackupCredentialKey(ApiProfileRepository.PREF_CREDENTIAL_HANDLES_JSON))
        assertFalse(isBackupCredentialKey(ApiProfileRepository.PREF_PROFILES_JSON))
        val metadataJson = prefs.getString(ApiProfileRepository.PREF_PROFILES_JSON, "").orEmpty()
        assertFalse(metadataJson.contains(legacyHandle))
        assertFalse(metadataJson.contains("sk-legacy-secret"))
    }

    @Test
    fun supportsMultiProfileCrudSwitchingMemoryBindingAndSanitizedExportImport() {
        val prefs = InMemorySharedPreferences()
        val chatVault = FakeApiKeyVault()
        val memVault = FakeApiKeyVault()
        val repo = ApiProfileRepository(prefs, chatVault, memVault)

        val second =
            repo.upsert(
                profile =
                    ApiProfile(
                        id = "",
                        name = "备用 Gemini",
                        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                        modelId = "gemini-2.5-flash",
                        preset = ApiProviderPreset.GEMINI,
                        customHeaders = mapOf("X-Title" to "Mistbell", "Authorization" to "must-strip"),
                    ),
                newApiKey = "sk-gemini-key",
                makeActiveIfNew = true,
            )

        assertEquals(2, repo.list().size)
        assertEquals(second.id, repo.activeChatProfile().id)
        assertEquals("gemini-2.5-flash", prefs.getString("chat_model_id", null))
        assertEquals(mapOf("X-Title" to "Mistbell"), second.customHeaders)

        // Bind second profile to memory extraction and verify secret bridges cleanly to memVault.
        repo.bindMemoryProfile(second.id)
        assertEquals("gemini-2.5-flash", prefs.getString("memory_model_id", null))
        val memHandle = prefs.getString("memory_api_credential_handle", null)
        assertNotNull(memHandle)
        assertEquals("sk-gemini-key", memVault.resolve(memHandle!!))

        // Clone and verify independent secret copy.
        val cloned = repo.cloneProfile(second.id)
        assertNotNull(cloned)
        assertEquals(3, repo.list().size)
        assertEquals("sk-gemini-key", repo.resolveApiKey(cloned!!))

        // Sanitized export omits keys and handles; re-import appends cleanly.
        val exported = repo.exportSanitizedJson()
        assertFalse(exported.contains("sk-gemini-key"))
        val importedCount = repo.importSanitizedJson(exported)
        assertEquals(3, importedCount)
        assertEquals(6, repo.list().size)

        // Deleting active profile falls back cleanly and clears memory binding.
        assertTrue(repo.delete(second.id))
        assertNull(repo.bindings().memoryProfileId)
        assertTrue(repo.activeChatProfile().id != second.id)
    }

    private class FakeApiKeyVault : ApiKeyVault {
        private var seq = 0
        private val secrets = linkedMapOf<String, String>()

        override fun save(secret: String): String {
            val handle = "handle-${++seq}"
            secrets[handle] = secret
            return handle
        }

        override fun resolve(handle: String): String? = secrets[handle]

        override fun contains(handle: String): Boolean = handle in secrets

        override fun delete(handle: String): Boolean = secrets.remove(handle) != null
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = (data[key] as? String) ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = (data[key] as? Int) ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = (data[key] as? Long) ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = (data[key] as? Float) ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val ops = mutableListOf<() -> Unit>()

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { ops += { if (key != null) data[key] = value } }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { ops += { if (key != null) data[key] = values } }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { ops += { if (key != null) data[key] = value } }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { ops += { if (key != null) data[key] = value } }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { ops += { if (key != null) data[key] = value } }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { ops += { if (key != null) data[key] = value } }

                override fun remove(key: String?) = apply { ops += { data.remove(key) } }

                override fun clear() = apply { ops += { data.clear() } }

                override fun commit(): Boolean {
                    ops.forEach { it() }
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
