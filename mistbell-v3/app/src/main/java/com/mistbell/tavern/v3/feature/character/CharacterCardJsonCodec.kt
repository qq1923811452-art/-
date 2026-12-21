package com.mistbell.tavern.v3.feature.character

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** SillyTavern character-card JSON codec. PNG/CHARX container extraction is handled separately. */
object CharacterCardJsonCodec {
    const val MAX_EXPRESSION_PORTRAITS = 16

    fun parse(rawJson: String): CharacterCard? =
        try {
            val root = JSONObject(rawJson.removePrefix("\uFEFF"))
            val data = root.optJSONObject("data") ?: root
            val book = (data.optJSONObject("character_book") ?: root.optJSONObject("character_book"))?.toString()
            val extensions =
                (data.optJSONObject("extensions") ?: root.optJSONObject("extensions"))
                    ?.takeIf { it.length() > 0 }
                    ?.toString()
            val creatorNotes =
                data.optNonNullString("creator_notes", "creatorcomment")
                    .ifBlank { root.optNonNullString("creator_notes", "creatorcomment") }
            CharacterCard(
                name = data.optNonNullString("name").trim(),
                description = data.optNonNullString("description"),
                personality = data.optNonNullString("personality"),
                scenario = data.optNonNullString("scenario"),
                firstMessage = data.optNonNullString("first_mes", "first_message"),
                exampleDialogue = data.optNonNullString("mes_example", "example_dialogue"),
                creatorNotes = creatorNotes,
                systemPrompt = data.optNonNullString("system_prompt"),
                postHistoryInstructions = data.optNonNullString("post_history_instructions"),
                alternateGreetings = data.optStringList("alternate_greetings"),
                tags = data.optStringList("tags"),
                creator = data.optNonNullString("creator"),
                characterBookJson = book,
                avatarFileName = data.optNonNullString("avatar_file").trim().takeIf(String::isNotEmpty),
                portraitFileName = data.optNonNullString("portrait_file").trim().takeIf(String::isNotEmpty),
                redlines = data.optStringList("redlines"),
                expressionPortraitFileNames =
                    data.optStringList("expression_portrait_files")
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .distinct()
                        .take(MAX_EXPRESSION_PORTRAITS),
                extensionsJson = extensions,
                characterVersion = data.optNonNullString("character_version"),
                nickname = data.optNonNullString("nickname"),
                groupOnlyGreetings = data.optStringList("group_only_greetings"),
            ).takeIf { it.name.isNotBlank() }
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    fun export(card: CharacterCard): String {
        require(card.name.isNotBlank()) { "Character name is required." }
        val data =
            JSONObject()
                .put("name", card.name)
                .put("description", card.description)
                .put("personality", card.personality)
                .put("scenario", card.scenario)
                .put("first_mes", card.firstMessage)
                .put("mes_example", card.exampleDialogue)
                .put("creator_notes", card.creatorNotes)
                .put("system_prompt", card.systemPrompt)
                .put("post_history_instructions", card.postHistoryInstructions)
                .put("alternate_greetings", JSONArray(card.alternateGreetings))
                .put("tags", JSONArray(card.tags))
                .put("creator", card.creator)
                .put("character_version", card.characterVersion)
        if (card.nickname.isNotBlank()) data.put("nickname", card.nickname)
        if (card.groupOnlyGreetings.isNotEmpty()) {
            data.put("group_only_greetings", JSONArray(card.groupOnlyGreetings))
        }
        val extensionsObj =
            card.extensionsJson?.takeIf(String::isNotBlank)?.let { raw ->
                runCatching { JSONObject(raw.removePrefix("\uFEFF")) }.getOrNull()
            } ?: JSONObject()
        data.put("extensions", extensionsObj)
        card.avatarFileName?.takeIf(String::isNotBlank)?.let { data.put("avatar_file", it) }
        card.portraitFileName?.takeIf(String::isNotBlank)?.let { data.put("portrait_file", it) }
        if (card.redlines.isNotEmpty()) data.put("redlines", JSONArray(card.redlines))
        if (card.expressionPortraitFileNames.isNotEmpty()) {
            data.put("expression_portrait_files", JSONArray(card.expressionPortraitFileNames))
        }
        card.characterBookJson?.trim()?.takeIf(String::isNotEmpty)?.let { raw ->
            val parsedBook =
                try {
                    JSONObject(raw.removePrefix("\uFEFF"))
                } catch (error: JSONException) {
                    throw IllegalArgumentException("嵌入世界书 JSON 格式无效，请修正后再保存。", error)
                }
            data.put("character_book", parsedBook)
        }
        return JSONObject().put("spec", "chara_card_v2").put("spec_version", "2.0")
            .put("data", data).toString()
    }

    private fun JSONObject.optNonNullString(vararg keys: String): String =
        keys.firstOrNull { has(it) && !isNull(it) }?.let { optString(it, "") }.orEmpty()

    private fun JSONObject.optStringList(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.opt(index)
                if (value is String) add(value)
            }
        }
    }
}
