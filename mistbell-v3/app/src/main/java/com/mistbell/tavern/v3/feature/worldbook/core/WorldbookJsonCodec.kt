package com.mistbell.tavern.v3.feature.worldbook.core

import org.json.JSONArray
import org.json.JSONObject

/** Canonical, versioned JSON for the independent Mistbell 3.0 worldbook format. */
object WorldbookJsonCodec {
    const val FORMAT_VERSION = 1
    private const val FORMAT_NAME = "mistbell-worldbook"

    fun encode(document: WorldbookDocument): String {
        val entries = JSONArray()
        document.entries.forEach { entry ->
            entries.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("comment", entry.comment)
                    .put("keys", JSONArray(entry.keys))
                    .put("secondary_keys", JSONArray(entry.secondaryKeys))
                    .put("require_secondary_match", entry.requireSecondaryMatch)
                    .put("recursive", entry.recursive)
                    .put("content", entry.content)
                    .put("constant", entry.constant)
                    .put("disabled", entry.disabled)
                    .put("order", entry.order)
                    .put("position", entry.insertPosition)
                    .put("depth", entry.depth)
                    .put("probability", entry.probability)
                    .put("role", entry.depthRole)
                    .put("sticky", entry.effectiveStickyTurns > 0)
                    .put("sticky_turns", entry.effectiveStickyTurns)
                    .put("cooldown", entry.cooldown)
                    .put("delay", entry.delay)
                    .put("group", entry.groupName)
                    .put("selective_logic", entry.selectiveLogic.code)
                    .put("prevent_recursion", entry.preventRecursion)
                    .put("exclude_recursion", entry.excludeRecursion)
                    .put("delay_until_recursion", entry.delayUntilRecursion)
                    .put("case_sensitive", entry.caseSensitive)
                    .put("match_whole_words", entry.matchWholeWords),
            )
        }
        return JSONObject()
            .put("format", FORMAT_NAME)
            .put("version", FORMAT_VERSION)
            .put("name", document.name)
            .put("entries", entries)
            .toString(2)
    }

    fun decode(rawJson: String): WorldbookDocument {
        val root = JSONObject(rawJson.removePrefix("\uFEFF"))
        val version = root.optInt("version", FORMAT_VERSION)
        require(version == FORMAT_VERSION) { "Unsupported worldbook format version: $version" }
        val array =
            root.optJSONArray("entries")
                ?: throw IllegalArgumentException("Worldbook JSON is missing 'entries'.")
        val entries =
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    val node = array.optJSONObject(index) ?: continue
                    add(decodeEntry(node))
                }
            }
        return WorldbookDocument(name = optNonNullString(root, "name"), entries = entries)
    }

    private fun decodeEntry(node: JSONObject): WorldbookEntry {
        val position = optNonNullString(node, "position").ifEmpty { WorldbookPositions.BEFORE_PROMPT }
        val id =
            optNonNullString(node, "id").trim().also {
                require(it.isNotEmpty()) { "Worldbook entry is missing 'id'." }
            }
        val stickyTurns =
            if (node.has("sticky_turns")) {
                node.optInt("sticky_turns", 0).coerceAtLeast(0)
            } else {
                when (val rawSticky = node.opt("sticky")) {
                    is Boolean -> if (rawSticky) 1 else 0
                    is Number -> rawSticky.toInt().coerceAtLeast(0)
                    else -> 0
                }
            }
        return WorldbookEntry(
            id = id,
            comment = optNonNullString(node, "comment"),
            keys = node.optJSONArray("keys").toStringList(),
            secondaryKeys = node.optJSONArray("secondary_keys").toStringList(),
            requireSecondaryMatch = node.optBoolean("require_secondary_match", false),
            recursive = node.optBoolean("recursive", false),
            content =
                optNonNullString(node, "content").also {
                    require(it.isNotBlank()) { "Worldbook entry '$id' has empty content." }
                },
            constant = node.optBoolean("constant", false),
            disabled = node.optBoolean("disabled", false),
            order = node.optInt("order", 0),
            insertPosition =
                position.takeIf { it in WorldbookPositions.supportedPositions }
                    ?: WorldbookPositions.BEFORE_PROMPT,
            depth = node.optInt("depth", 0).coerceIn(0, WorldbookPlanner.MAX_DEPTH),
            probability = node.optDouble("probability", 1.0).takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 1.0,
            depthRole =
                optNonNullString(node, "role").let { role ->
                    if (role == WorldbookPositions.ROLE_USER || role == WorldbookPositions.ROLE_ASSISTANT) {
                        role
                    } else {
                        WorldbookPositions.ROLE_SYSTEM
                    }
                },
            sticky = stickyTurns > 0,
            stickyTurns = stickyTurns,
            cooldown = node.optInt("cooldown", 0).coerceAtLeast(0),
            delay = node.optInt("delay", 0).coerceAtLeast(0),
            groupName = optNonNullString(node, "group"),
            selectiveLogic = SelectiveLogic.fromRaw(node.opt("selective_logic") ?: node.opt("selectiveLogic")),
            preventRecursion = node.optBoolean("prevent_recursion", false),
            excludeRecursion = node.optBoolean("exclude_recursion", false),
            delayUntilRecursion = node.optBoolean("delay_until_recursion", false),
            caseSensitive = node.optBoolean("case_sensitive", false),
            matchWholeWords = node.optBoolean("match_whole_words", false),
        )
    }

    private fun optNonNullString(
        node: JSONObject,
        name: String,
    ): String = if (node.isNull(name)) "" else node.optString(name, "")

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList(length()) {
            for (index in 0 until length()) {
                val value = (opt(index) as? String)?.trim().orEmpty()
                if (value.isNotEmpty()) add(value)
            }
        }
    }
}
