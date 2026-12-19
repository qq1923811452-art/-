@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.companion

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.mistbell.tavern.v3.feature.character.CharacterArtKind
import com.mistbell.tavern.v3.feature.character.CharacterArtStore
import com.mistbell.tavern.v3.feature.character.CharacterCard
import com.mistbell.tavern.v3.feature.character.LegacyCharacterCardImporter
import com.mistbell.tavern.v3.feature.character.PngCharacterCardCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val DEFAULT_COMPANION_NAME = "雾铃精灵"
private const val MAX_GREETING_LINE_CHARS = 36

/** Stored persona card attached specifically to the floating AI companion widget. */
data class AiCompanionPersona(
    val name: String,
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val firstMessage: String = "",
    val systemPrompt: String = "",
    val alternateGreetings: List<String> = emptyList(),
) {
    fun summary(): String = personality.trim().ifBlank { description.trim() }.ifBlank { firstMessage.trim() }

    fun promptDefinition(): String {
        val parts = mutableListOf<String>()
        parts += "Name: $name"
        description.trim().takeIf(String::isNotEmpty)?.let { parts += "Description: $it" }
        personality.trim().takeIf(String::isNotEmpty)?.let { parts += "Personality: $it" }
        scenario.trim().takeIf(String::isNotEmpty)?.let { parts += "Scenario: $it" }
        systemPrompt.trim().takeIf(String::isNotEmpty)?.let { parts += "Instructions: $it" }
        return parts.joinToString("\n")
    }

    fun openingLines(): List<String> =
        (listOf(firstMessage) + alternateGreetings)
            .map { raw ->
                raw
                    .replace("{{char}}", name, ignoreCase = true)
                    .replace("{{user}}", "你", ignoreCase = true)
                    .trim()
            }
            .filter(String::isNotEmpty)
            .map { line -> line.lineSequence().firstOrNull()?.trim().orEmpty().take(MAX_GREETING_LINE_CHARS) }
            .filter(String::isNotEmpty)
            .distinct()

    companion object {
        fun fromCard(card: CharacterCard): AiCompanionPersona =
            AiCompanionPersona(
                name = card.name.trim(),
                description = card.description,
                personality = card.personality,
                scenario = card.scenario,
                firstMessage = card.firstMessage,
                systemPrompt = card.systemPrompt,
                alternateGreetings = card.alternateGreetings,
            )
    }
}

/** Persistent user configuration for the standalone AI companion overlay. */
data class AiCompanionConfig(
    val enabled: Boolean = true,
    val imageFileName: String? = null,
    val persona: AiCompanionPersona? = null,
    val aiThoughtEnabled: Boolean = true,
) {
    val displayName: String
        get() = persona?.name?.takeIf(String::isNotBlank) ?: DEFAULT_COMPANION_NAME
}

/** Observable revision counter so every host refreshes immediately after config edits. */
object AiCompanionRevision {
    var value by mutableIntStateOf(0)
        private set

    fun bump() {
        value += 1
    }
}

/** Private-storage repository for the AI companion's image and persona card. */
class AiCompanionStore(private val filesDir: File) {
    private val rootDir = File(filesDir, COMPANION_DIR_NAME)
    private val configFile = File(rootDir, CONFIG_FILE_NAME)
    private val artStore = CharacterArtStore(artDirectoryOf(filesDir))

    fun load(): AiCompanionConfig {
        if (!configFile.isFile) return AiCompanionConfig()
        return runCatching {
            val json = JSONObject(configFile.readText(Charsets.UTF_8))
            val imageName =
                json.optString(KEY_IMAGE_FILE, "")
                    .takeIf { it.isNotBlank() && artStore.exists(it) }
            val personaJson = json.optJSONObject(KEY_PERSONA)
            val persona = personaJson?.let(::decodePersona)
            AiCompanionConfig(
                enabled = json.optBoolean(KEY_ENABLED, true),
                imageFileName = imageName,
                persona = persona,
                aiThoughtEnabled = json.optBoolean(KEY_AI_THOUGHT_ENABLED, true),
            )
        }.getOrDefault(AiCompanionConfig())
    }

    fun save(config: AiCompanionConfig): AiCompanionConfig {
        check(rootDir.isDirectory || rootDir.mkdirs()) { "无法创建小立绘配置目录。" }
        val encoded =
            JSONObject().apply {
                put(KEY_ENABLED, config.enabled)
                put(KEY_IMAGE_FILE, config.imageFileName.orEmpty())
                put(KEY_AI_THOUGHT_ENABLED, config.aiThoughtEnabled)
                config.persona?.let { put(KEY_PERSONA, encodePersona(it)) }
            }.toString(2)
        val tmp = File(rootDir, "$CONFIG_FILE_NAME.tmp")
        tmp.writeText(encoded, Charsets.UTF_8)
        check(tmp.renameTo(configFile)) { "保存小立绘配置失败。" }
        AiCompanionRevision.bump()
        return config
    }

    fun importImage(bytes: ByteArray): AiCompanionConfig {
        val current = load()
        val previousImage = current.imageFileName
        val savedName = artStore.save(CharacterArtKind.Portrait, current.displayName, bytes)
        val updated = save(current.copy(imageFileName = savedName, enabled = true))
        if (previousImage != null && previousImage != savedName) {
            artStore.delete(previousImage)
        }
        return updated
    }

    fun clearImage(): AiCompanionConfig {
        val current = load()
        val previous = current.imageFileName
        val updated = save(current.copy(imageFileName = null))
        if (previous != null) artStore.delete(previous)
        return updated
    }

    /**
     * Imports a SillyTavern JSON or PNG character card for the companion.
     * If a PNG card is imported and no custom image has been set yet, the PNG artwork is also used.
     */
    fun importCharacterCard(bytes: ByteArray): AiCompanionConfig {
        val isPng = PngCharacterCardCodec.isPng(bytes)
        val rawJson =
            if (isPng) {
                PngCharacterCardCodec.extractCardJson(bytes)
                    ?: throw IllegalArgumentException("PNG 中未找到 chara/ccv3 角色卡数据。")
            } else {
                bytes.toString(Charsets.UTF_8)
            }
        val card = LegacyCharacterCardImporter.import(rawJson)
        val persona = AiCompanionPersona.fromCard(card)
        val current = load()
        val imageFileName =
            if (isPng && current.imageFileName == null) {
                artStore.save(CharacterArtKind.Portrait, persona.name, bytes)
            } else {
                current.imageFileName
            }
        return save(
            current.copy(
                persona = persona,
                imageFileName = imageFileName,
                enabled = true,
            ),
        )
    }

    fun clearCharacterCard(): AiCompanionConfig = save(load().copy(persona = null))

    fun loadImageBytes(fileName: String?): ByteArray? = artStore.load(fileName)

    private fun encodePersona(persona: AiCompanionPersona): JSONObject =
        JSONObject().apply {
            put("name", persona.name)
            put("description", persona.description)
            put("personality", persona.personality)
            put("scenario", persona.scenario)
            put("firstMessage", persona.firstMessage)
            put("systemPrompt", persona.systemPrompt)
            put(
                "alternateGreetings",
                JSONArray().apply {
                    persona.alternateGreetings.forEach(::put)
                },
            )
        }

    private fun decodePersona(json: JSONObject): AiCompanionPersona? {
        val name = json.optString("name", "").trim()
        if (name.isEmpty()) return null
        val greetingsArray = json.optJSONArray("alternateGreetings")
        val greetings =
            if (greetingsArray != null) {
                (0 until greetingsArray.length()).mapNotNull { idx ->
                    greetingsArray.optString(idx, "").takeIf(String::isNotBlank)
                }
            } else {
                emptyList()
            }
        return AiCompanionPersona(
            name = name,
            description = json.optString("description", ""),
            personality = json.optString("personality", ""),
            scenario = json.optString("scenario", ""),
            firstMessage = json.optString("firstMessage", ""),
            systemPrompt = json.optString("systemPrompt", ""),
            alternateGreetings = greetings,
        )
    }

    companion object {
        const val DEFAULT_COMPANION_NAME = "雾铃精灵"
        const val MAX_IMPORT_BYTES = 8 * 1024 * 1024

        private const val COMPANION_DIR_NAME = "companion"
        private const val ART_SUBDIR_NAME = "art"
        private const val CONFIG_FILE_NAME = "companion-config.json"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_IMAGE_FILE = "imageFileName"
        private const val KEY_AI_THOUGHT_ENABLED = "aiThoughtEnabled"
        private const val KEY_PERSONA = "persona"
        private const val MAX_GREETING_LINE_CHARS = 36

        fun artDirectoryOf(filesDir: File): File = File(File(filesDir, COMPANION_DIR_NAME), ART_SUBDIR_NAME)
    }
}
