package com.mistbell.tavern.v3.feature.worldbook

import com.mistbell.tavern.v3.feature.worldbook.core.SelectiveLogic
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** Parses standalone SillyTavern World Info JSON without Android or Room dependencies. */
@Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ReturnCount", "TooManyFunctions")
object WorldBookParser {
    private data class Placement(val position: String, val depth: Int)

    fun parse(
        jsonString: String,
        fallbackName: String,
    ): WorldBook? =
        runCatching {
            val cleaned = jsonString.removePrefix("\uFEFF")
            val root = JSONObject(cleaned)
            val rawEntries = root.opt("entries") ?: return null
            val name = optNonNullString(root, "name").takeIf(String::isNotBlank) ?: fallbackName
            val bookId =
                optNonNullString(root, "id").takeIf { UUID_PATTERN.matches(it) } ?: UUID.randomUUID().toString()
            val rootRecursiveScanning = root.optBoolean("recursive_scanning", false)
            WorldBook(bookId, name, collectEntries(rawEntries, bookId, rootRecursiveScanning))
        }.getOrNull()

    private fun collectEntries(
        raw: Any,
        bookId: String,
        rootRecursiveScanning: Boolean,
    ): List<WorldBookEntry> {
        val rawList =
            when (raw) {
                is JSONObject ->
                    raw.keys().asSequence()
                        .mapNotNull { key -> runCatching { key to raw.getJSONObject(key) }.getOrNull() }
                        .mapIndexedNotNull { index, (key, node) ->
                            parseEntry(node, bookId, key, index, rootRecursiveScanning)
                        }
                        .toList()

                is JSONArray ->
                    (0 until raw.length())
                        .mapNotNull { index -> runCatching { index to raw.getJSONObject(index) }.getOrNull() }
                        .mapNotNull { (index, node) ->
                            parseEntry(node, bookId, null, index, rootRecursiveScanning)
                        }
                        .toList()

                else -> emptyList()
            }
        val seenIds = mutableMapOf<String, Int>()
        return rawList.map { entry ->
            val count = (seenIds[entry.id] ?: 0) + 1
            seenIds[entry.id] = count
            if (count == 1) entry else entry.copy(id = "${entry.id}#$count")
        }
    }

    private fun parseEntry(
        node: JSONObject,
        bookId: String,
        mapKey: String?,
        index: Int,
        rootRecursiveScanning: Boolean,
    ): WorldBookEntry? =
        runCatching {
            val extensions = node.optJSONObject("extensions")
            val placement = placementOf(node, extensions)
            val preventRecursion =
                booleanField(node, extensions, "preventRecursion")
                    ?: booleanField(node, extensions, "prevent_recursion")
                    ?: false
            val excludeRecursion =
                booleanField(node, extensions, "excludeRecursion")
                    ?: booleanField(node, extensions, "exclude_recursion")
                    ?: false
            val delayUntilRecursion =
                booleanField(node, extensions, "delayUntilRecursion")
                    ?: booleanField(node, extensions, "delay_until_recursion")
                    ?: false
            val recursive =
                booleanField(node, extensions, "recursive")
                    ?: (rootRecursiveScanning && !preventRecursion)
            val stickyTurns = WorldBookStickyValue.turns(field(node, extensions, "sticky"))
            val selectiveLogic =
                SelectiveLogic.fromRaw(
                    field(node, extensions, "selectiveLogic")
                        ?: field(node, extensions, "selective_logic"),
                )
            WorldBookEntry(
                id = entryId(node, mapKey, index),
                bookId = bookId,
                comment =
                    optNonNullString(node, "comment").takeIf(String::isNotBlank)
                        ?: optNonNullString(node, "name").takeIf(String::isNotBlank)
                        ?: optNonNullString(node, "title"),
                keys = keywordList(node.opt("key")).ifEmpty { keywordList(node.opt("keys")) },
                secondaryKeys =
                    keywordList(node.opt("keysecondary"))
                        .ifEmpty { keywordList(node.opt("secondary_keys")) }
                        .ifEmpty { keywordList(node.opt("secondaryKeys")) },
                requireSecondaryMatch =
                    booleanField(node, extensions, "selective")
                        ?: booleanField(node, extensions, "require_secondary_match")
                        ?: false,
                recursive = recursive,
                content = optNonNullString(node, "content"),
                constant =
                    booleanField(node, extensions, "constant")
                        ?: booleanField(node, extensions, "always_on")
                        ?: false,
                disable = isDisabled(node, extensions),
                order =
                    nullableInt(node, extensions, "insertion_order")
                        ?: nullableInt(node, extensions, "order")
                        ?: 0,
                insertPosition = placement.position,
                depth = placement.depth,
                probability = probabilityOf(node, extensions),
                depthRole = roleOf(field(node, extensions, "role")),
                sticky = stickyTurns > 0,
                stickyTurns = stickyTurns,
                cooldown = (nullableInt(node, extensions, "cooldown") ?: 0).coerceAtLeast(0),
                delay = (nullableInt(node, extensions, "delay") ?: 0).coerceAtLeast(0),
                groupName = stringField(node, extensions, "group"),
                selectiveLogic = selectiveLogic,
                preventRecursion = preventRecursion,
                excludeRecursion = excludeRecursion,
                delayUntilRecursion = delayUntilRecursion,
                caseSensitive =
                    booleanField(node, extensions, "case_sensitive")
                        ?: booleanField(node, extensions, "caseSensitive")
                        ?: false,
                matchWholeWords =
                    booleanField(node, extensions, "match_whole_words")
                        ?: booleanField(node, extensions, "matchWholeWords")
                        ?: false,
            )
        }.getOrNull()

    private fun isDisabled(
        node: JSONObject,
        extensions: JSONObject?,
    ): Boolean =
        booleanField(node, extensions, "enabled") == false ||
            booleanField(node, extensions, "disable") == true ||
            booleanField(node, extensions, "disabled") == true

    private fun placementOf(
        node: JSONObject,
        extensions: JSONObject?,
    ): Placement {
        val numericPosition = nullableInt(node, extensions, "position")
        val position =
            if (numericPosition != null) {
                positionFromInt(numericPosition)
            } else {
                positionFromString(stringField(node, extensions, "position"))
            }
        val depth =
            if (position == WorldBookPlacement.POSITION_DEPTH) {
                (nullableInt(node, extensions, "depth") ?: 0).coerceIn(0, MAX_DEPTH)
            } else {
                0
            }
        return Placement(position, depth)
    }

    private fun positionFromInt(code: Int): String =
        when (code) {
            1 -> WorldBookPlacement.POSITION_AFTER_PROMPT
            2 -> WorldBookPlacement.POSITION_AN_BEFORE
            3 -> WorldBookPlacement.POSITION_AN_AFTER
            4 -> WorldBookPlacement.POSITION_DEPTH
            5 -> WorldBookPlacement.POSITION_EM_BEFORE
            6 -> WorldBookPlacement.POSITION_EM_AFTER
            else -> WorldBookPlacement.POSITION_BEFORE_PROMPT
        }

    private fun positionFromString(raw: String): String =
        when (raw.trim().lowercase(Locale.ROOT)) {
            "after_char", WorldBookPlacement.POSITION_AFTER_PROMPT -> WorldBookPlacement.POSITION_AFTER_PROMPT
            WorldBookPlacement.POSITION_AN_BEFORE -> WorldBookPlacement.POSITION_AN_BEFORE
            WorldBookPlacement.POSITION_AN_AFTER -> WorldBookPlacement.POSITION_AN_AFTER
            WorldBookPlacement.POSITION_DEPTH -> WorldBookPlacement.POSITION_DEPTH
            WorldBookPlacement.POSITION_EM_BEFORE -> WorldBookPlacement.POSITION_EM_BEFORE
            WorldBookPlacement.POSITION_EM_AFTER -> WorldBookPlacement.POSITION_EM_AFTER
            else -> WorldBookPlacement.POSITION_BEFORE_PROMPT
        }

    private fun probabilityOf(
        node: JSONObject,
        extensions: JSONObject?,
    ): Double {
        val enabled = booleanField(node, extensions, "useProbability")
        if (enabled == false) return 1.0
        val raw = field(node, extensions, "probability") ?: return 1.0
        return when (raw) {
            is Int -> (raw.toDouble() / 100.0).coerceIn(0.0, 1.0)
            is Long -> (raw.toDouble() / 100.0).coerceIn(0.0, 1.0)
            is Number -> {
                val value = raw.toDouble()
                when {
                    !value.isFinite() -> 1.0
                    value <= 1.0 -> value.coerceIn(0.0, 1.0)
                    else -> (value / 100.0).coerceIn(0.0, 1.0)
                }
            }
            is String -> {
                val trimmed = raw.trim()
                val value = trimmed.toDoubleOrNull()
                when {
                    value == null || !value.isFinite() -> 1.0
                    '.' !in trimmed -> (value / 100.0).coerceIn(0.0, 1.0)
                    value <= 1.0 -> value.coerceIn(0.0, 1.0)
                    else -> (value / 100.0).coerceIn(0.0, 1.0)
                }
            }
            else -> 1.0
        }
    }

    private fun entryId(
        node: JSONObject,
        mapKey: String?,
        index: Int,
    ): String =
        optNonNullString(node, "uid").takeIf(String::isNotBlank)
            ?: optNonNullString(node, "id").takeIf(String::isNotBlank)
            ?: mapKey?.takeIf(String::isNotBlank)
            ?: deterministicFallbackEntryId(node, index)

    private fun deterministicFallbackEntryId(
        node: JSONObject,
        index: Int,
    ): String {
        val fingerprint =
            listOf(
                index.toString(),
                optNonNullString(node, "comment"),
                optNonNullString(node, "content"),
                keywordList(node.opt("key")).ifEmpty { keywordList(node.opt("keys")) }.joinToString(","),
            ).joinToString("\u0000")
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(fingerprint.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(FALLBACK_ENTRY_HASH_CHARS)
        return "entry:$digest"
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
        name: String,
    ): Boolean? = field(node, extensions, name) as? Boolean

    private fun stringField(
        node: JSONObject,
        extensions: JSONObject?,
        name: String,
    ): String = (field(node, extensions, name) as? String).orEmpty()

    private fun optNonNullString(
        node: JSONObject,
        name: String,
    ): String = if (node.isNull(name)) "" else node.optString(name, "")

    private fun nullableInt(
        node: JSONObject,
        extensions: JSONObject?,
        name: String,
    ): Int? =
        when (val value = field(node, extensions, name)) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

    private fun roleOf(raw: Any?): String =
        when (raw) {
            is Number -> roleFromInt(raw.toInt())
            is String ->
                raw.trim().toIntOrNull()?.let(::roleFromInt)
                    ?: when (raw.trim().lowercase(Locale.ROOT)) {
                        WorldBookPlacement.DEPTH_ROLE_USER -> WorldBookPlacement.DEPTH_ROLE_USER
                        WorldBookPlacement.DEPTH_ROLE_ASSISTANT -> WorldBookPlacement.DEPTH_ROLE_ASSISTANT
                        else -> WorldBookPlacement.DEPTH_ROLE_SYSTEM
                    }
            else -> WorldBookPlacement.DEPTH_ROLE_SYSTEM
        }

    private fun roleFromInt(code: Int): String =
        when (code) {
            1 -> WorldBookPlacement.DEPTH_ROLE_USER
            2 -> WorldBookPlacement.DEPTH_ROLE_ASSISTANT
            else -> WorldBookPlacement.DEPTH_ROLE_SYSTEM
        }

    private fun keywordList(raw: Any?): List<String> =
        when (raw) {
            is JSONArray ->
                (0 until raw.length()).mapNotNull { index ->
                    (raw.opt(index) as? String)?.trim()?.takeIf(String::isNotEmpty)
                }
            is String -> splitKeywordString(raw)
            else -> emptyList()
        }

    @Suppress("CyclomaticComplexMethod")
    internal fun splitKeywordString(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inRegex = false
        var braceDepth = 0
        var escaped = false
        for (ch in raw) {
            when {
                escaped -> {
                    current.append(ch)
                    escaped = false
                }
                ch == '\\' && inRegex -> {
                    current.append(ch)
                    escaped = true
                }
                ch == '/' && !inRegex && current.isBlank() -> {
                    inRegex = true
                    current.append(ch)
                }
                ch == '/' && inRegex && braceDepth == 0 -> {
                    inRegex = false
                    current.append(ch)
                }
                ch == ',' && !inRegex -> {
                    val token = current.toString().trim()
                    if (token.isNotEmpty()) result += token
                    current.setLength(0)
                }
                else -> {
                    if (inRegex) {
                        if (ch == '{') {
                            braceDepth++
                        } else if (ch == '}' && braceDepth > 0) {
                            braceDepth--
                        }
                    }
                    current.append(ch)
                }
            }
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) result += tail
        return result
    }

    private const val MAX_DEPTH = 10
    private const val FALLBACK_ENTRY_HASH_CHARS = 16
    private val UUID_PATTERN = Regex("^[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12}$")
}

private object WorldBookStickyValue {
    fun turns(raw: Any?): Int =
        when (raw) {
            is Boolean -> if (raw) 1 else 0
            is Number -> raw.toInt().coerceAtLeast(0)
            is String ->
                when {
                    raw.equals("true", ignoreCase = true) -> 1
                    else -> raw.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                }
            else -> 0
        }
}
