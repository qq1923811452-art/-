// SillyTavern encodes position/role as small integer enums; they are data, not logic.
@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.worldbook.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Maps SillyTavern "world info" JSON into the independent Mistbell 3.0 model.
 *
 * The mapping follows the documented field meanings (position numbers, 0-100 probability,
 * keyword arrays) and never mutates the source payload.
 */
@Suppress("TooManyFunctions")
object StWorldbookImporter {
    fun import(rawJson: String): WorldbookDocument {
        val root = JSONObject(rawJson)
        val entriesNode =
            root.opt("entries")
                ?: throw IllegalArgumentException("Worldbook JSON is missing 'entries'.")
        val entries =
            when (entriesNode) {
                is JSONObject ->
                    entriesNode.keys().asSequence()
                        .sorted()
                        .mapNotNull { key -> parseEntry(key, entriesNode.optJSONObject(key)) }
                        .toList()
                is JSONArray ->
                    (0 until entriesNode.length()).mapNotNull { index ->
                        parseEntry(index.toString(), entriesNode.optJSONObject(index))
                    }
                else -> throw IllegalArgumentException("'entries' must be an object or array.")
            }
        require(entries.isNotEmpty()) { "Worldbook contains no readable entries." }
        return WorldbookDocument(
            name = optNonNullString(root, "name").trim(),
            entries = entries,
        )
    }

    private fun parseEntry(
        key: String,
        node: JSONObject?,
    ): WorldbookEntry? {
        val content = node?.let { optNonNullString(it, "content").trim() }.orEmpty()
        if (node == null || content.isEmpty()) return null
        val extensions = node.optJSONObject("extensions")
        val position = readPosition(node, extensions)
        val depth = (nullableInt(node, extensions, "depth") ?: 0).coerceIn(0, 10)
        return WorldbookEntry(
            id = firstNonEmptyString(node, "uid", "id") ?: key,
            comment = firstNonEmptyString(node, "comment", "name", "title").orEmpty(),
            keys = readKeys(node, "key", "keys"),
            secondaryKeys = readKeys(node, "keysecondary", "secondary_keys", "secondaryKeys"),
            requireSecondaryMatch = booleanField(node, extensions, "selective", "require_secondary_match"),
            recursive = booleanField(node, extensions, "recursive"),
            content = content,
            constant = booleanField(node, extensions, "constant", "always_on"),
            disabled = isDisabled(node, extensions),
            order = nullableInt(node, extensions, "insertion_order", "order") ?: 0,
            insertPosition = position,
            depth = if (position == WorldbookPositions.DEPTH) depth else 0,
            probability = readProbability(node, extensions),
            depthRole = readDepthRole(node, extensions),
            sticky = readSticky(field(node, extensions, "sticky")),
            cooldown = (nullableInt(node, extensions, "cooldown") ?: 0).coerceAtLeast(0),
            delay = (nullableInt(node, extensions, "delay") ?: 0).coerceAtLeast(0),
            groupName = ((field(node, extensions, "group") as? String).orEmpty()).trim(),
        )
    }

    private fun isDisabled(
        node: JSONObject,
        extensions: JSONObject?,
    ): Boolean =
        (field(node, extensions, "disable") as? Boolean == true) ||
            (field(node, extensions, "disabled") as? Boolean == true) ||
            (field(node, extensions, "enabled") as? Boolean == false)

    private fun readKeys(
        node: JSONObject,
        vararg names: String,
    ): List<String> {
        val raw =
            names.asSequence()
                .mapNotNull { name -> node.opt(name)?.takeUnless { it == JSONObject.NULL } }
                .firstOrNull { candidate ->
                    when (candidate) {
                        is JSONArray -> candidate.length() > 0
                        is String -> candidate.isNotBlank()
                        else -> false
                    }
                }
        return when (raw) {
            is JSONArray ->
                (0 until raw.length()).mapNotNull { index ->
                    (raw.opt(index) as? String)?.trim()?.takeIf(String::isNotEmpty)
                }
            is String -> raw.split(',').map(String::trim).filter(String::isNotEmpty)
            else -> emptyList()
        }
    }

    private fun readPosition(
        node: JSONObject,
        extensions: JSONObject?,
    ): String {
        val numeric =
            nullableInt(node, extensions, "position")
                ?: nullableInt(node, extensions, "insertion_position")
        if (numeric != null) return positionFromInt(numeric)
        val raw =
            (field(node, extensions, "position") as? String)
                ?: (field(node, extensions, "insertion_position") as? String)
                ?: ""
        return positionFromString(raw)
    }

    private fun positionFromInt(code: Int): String =
        when (code) {
            1 -> WorldbookPositions.AFTER_PROMPT
            2 -> WorldbookPositions.AN_BEFORE
            3 -> WorldbookPositions.AN_AFTER
            4 -> WorldbookPositions.DEPTH
            5 -> WorldbookPositions.EM_BEFORE
            6 -> WorldbookPositions.EM_AFTER
            else -> WorldbookPositions.BEFORE_PROMPT
        }

    private fun positionFromString(raw: String): String =
        when (raw.trim().lowercase(Locale.ROOT)) {
            "after_char", WorldbookPositions.AFTER_PROMPT -> WorldbookPositions.AFTER_PROMPT
            WorldbookPositions.AN_BEFORE -> WorldbookPositions.AN_BEFORE
            WorldbookPositions.AN_AFTER -> WorldbookPositions.AN_AFTER
            WorldbookPositions.DEPTH -> WorldbookPositions.DEPTH
            WorldbookPositions.EM_BEFORE -> WorldbookPositions.EM_BEFORE
            WorldbookPositions.EM_AFTER -> WorldbookPositions.EM_AFTER
            else -> WorldbookPositions.BEFORE_PROMPT
        }

    private fun readProbability(
        node: JSONObject,
        extensions: JSONObject?,
    ): Double {
        if (field(node, extensions, "useProbability") as? Boolean == false) return 1.0
        val raw =
            when (val value = field(node, extensions, "probability")) {
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull()
                else -> null
            }
        return when {
            raw == null || !raw.isFinite() -> 1.0
            raw > 1.0 -> (raw / 100.0).coerceIn(0.0, 1.0)
            else -> raw.coerceIn(0.0, 1.0)
        }
    }

    private fun readDepthRole(
        node: JSONObject,
        extensions: JSONObject?,
    ): String =
        when (val raw = field(node, extensions, "role")) {
            is Number -> roleFromInt(raw.toInt())
            is String ->
                raw.trim().toIntOrNull()?.let(::roleFromInt)
                    ?: when (raw.trim().lowercase(Locale.ROOT)) {
                        WorldbookPositions.ROLE_USER -> WorldbookPositions.ROLE_USER
                        WorldbookPositions.ROLE_ASSISTANT -> WorldbookPositions.ROLE_ASSISTANT
                        else -> WorldbookPositions.ROLE_SYSTEM
                    }
            else -> WorldbookPositions.ROLE_SYSTEM
        }

    private fun roleFromInt(code: Int): String =
        when (code) {
            1 -> WorldbookPositions.ROLE_USER
            2 -> WorldbookPositions.ROLE_ASSISTANT
            else -> WorldbookPositions.ROLE_SYSTEM
        }

    private fun readSticky(raw: Any?): Boolean =
        when (raw) {
            is Boolean -> raw
            is Number -> raw.toDouble() > 0.0
            is String -> raw.equals("true", ignoreCase = true) || raw.toDoubleOrNull()?.let { it > 0.0 } == true
            else -> false
        }

    private fun field(
        node: JSONObject,
        extensions: JSONObject?,
        name: String,
    ): Any? =
        extensions?.opt(name)?.takeUnless { it == JSONObject.NULL }
            ?: node.opt(name)?.takeUnless { it == JSONObject.NULL }

    private fun booleanField(
        node: JSONObject,
        extensions: JSONObject?,
        vararg names: String,
    ): Boolean =
        names.asSequence()
            .mapNotNull { field(node, extensions, it) as? Boolean }
            .firstOrNull()
            ?: false

    private fun firstNonEmptyString(
        node: JSONObject,
        vararg names: String,
    ): String? =
        names.asSequence()
            .map { optNonNullString(node, it).trim() }
            .firstOrNull(String::isNotEmpty)

    private fun nullableInt(
        node: JSONObject,
        extensions: JSONObject?,
        vararg names: String,
    ): Int? =
        names.asSequence()
            .mapNotNull { name ->
                when (val value = field(node, extensions, name)) {
                    is Number -> value.toInt()
                    is String -> value.trim().toIntOrNull()
                    else -> null
                }
            }.firstOrNull()

    private fun optNonNullString(
        node: JSONObject,
        name: String,
    ): String = if (node.isNull(name)) "" else node.optString(name, "")
}
