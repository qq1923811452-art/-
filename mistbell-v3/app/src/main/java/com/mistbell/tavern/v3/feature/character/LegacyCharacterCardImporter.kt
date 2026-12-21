package com.mistbell.tavern.v3.feature.character

import org.json.JSONArray
import org.json.JSONObject

/**
 * Imports SillyTavern V1/V2/V3 JSON card payloads into the independent Mistbell 3.0 model.
 * PNG metadata extraction and CHARX archive unpacking are intentionally separate container work.
 */
object LegacyCharacterCardImporter {
    fun import(json: String): CharacterCard {
        val root = JSONObject(json.removePrefix("\uFEFF"))
        val data = root.optJSONObject("data") ?: root
        val name = data.optNonNullString("name").trim()
        require(name.isNotEmpty()) { "Legacy character card is missing its name." }

        val book = data.optJSONObject("character_book") ?: root.optJSONObject("character_book")
        val extensions =
            (data.optJSONObject("extensions") ?: root.optJSONObject("extensions"))
                ?.takeIf { it.length() > 0 }
                ?.toString()
        val creatorNotes =
            data.optNonNullString("creator_notes", "creatorcomment")
                .ifBlank { root.optNonNullString("creator_notes", "creatorcomment") }
        return CharacterCard(
            name = name,
            description = data.optNonNullString("description"),
            personality = data.optNonNullString("personality"),
            scenario = data.optNonNullString("scenario"),
            firstMessage = data.optNonNullString("first_mes", "first_message", "firstMessage"),
            exampleDialogue = data.optNonNullString("mes_example", "example_dialogue", "exampleDialogue"),
            creatorNotes = creatorNotes,
            systemPrompt = data.optNonNullString("system_prompt", "systemPrompt"),
            postHistoryInstructions =
                data.optNonNullString(
                    "post_history_instructions",
                    "postHistoryInstructions",
                ),
            alternateGreetings = data.optJSONArray("alternate_greetings").toStringList(),
            tags = data.optJSONArray("tags").toStringList(),
            creator = data.optNonNullString("creator"),
            characterBookJson = book?.toString(),
            redlines = data.optJSONArray("redlines").toStringList(),
            extensionsJson = extensions,
            characterVersion = data.optNonNullString("character_version"),
            nickname = data.optNonNullString("nickname"),
            groupOnlyGreetings = data.optJSONArray("group_only_greetings").toStringList(),
        )
    }

    private fun JSONObject.optNonNullString(vararg keys: String): String =
        keys.firstOrNull { has(it) && !isNull(it) }?.let { optString(it, "") }.orEmpty()

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                opt(index).let { value ->
                    if (value is String) value.trim().takeIf(String::isNotEmpty)?.let(::add)
                }
            }
        }
    }
}
