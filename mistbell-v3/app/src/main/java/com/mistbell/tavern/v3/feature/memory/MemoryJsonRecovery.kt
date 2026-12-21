@file:Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "NestedBlockDepth", "ReturnCount")

package com.mistbell.tavern.v3.feature.memory

import org.json.JSONObject

/**
 * Shared reasoning-tag stripper and JSON candidate recovery utility for memory extraction and
 * deep consolidation clients.
 */
internal object MemoryJsonRecovery {
    private val CLOSED_THINK_BLOCK_REGEX =
        Regex(
            "<(?:think|thinking|thought|reasoning)>.*?</(?:think|thinking|thought|reasoning)>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    private val ORPHAN_THINK_CLOSE_REGEX =
        Regex(
            "^.*?</(?:think|thinking|thought|reasoning)>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    private val UNCLOSED_THINK_OPEN_REGEX =
        Regex(
            "<(?:think|thinking|thought|reasoning)>[\\s\\S]*$",
            setOf(RegexOption.IGNORE_CASE),
        )
    private val MARKDOWN_FENCE_REGEX =
        Regex("```[A-Za-z0-9_-]*\\s*([\\s\\S]*?)```")
    private const val DEFAULT_MAX_CANDIDATES = 8

    /**
     * Removes closed reasoning blocks, orphan closing prefixes, and unclosed trailing reasoning
     * blocks so reasoning-example braces cannot masquerade as final JSON output.
     */
    fun stripThinkingBlocks(text: String): String {
        val closedRemoved = text.replace(CLOSED_THINK_BLOCK_REGEX, "")
        val orphanRemoved =
            if (ORPHAN_THINK_CLOSE_REGEX.containsMatchIn(closedRemoved)) {
                closedRemoved.replaceFirst(ORPHAN_THINK_CLOSE_REGEX, "")
            } else {
                closedRemoved
            }
        return if (UNCLOSED_THINK_OPEN_REGEX.containsMatchIn(orphanRemoved)) {
            orphanRemoved.replaceFirst(UNCLOSED_THINK_OPEN_REGEX, "")
        } else {
            orphanRemoved
        }
    }

    fun collectJsonCandidates(
        cleaned: String,
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
    ): List<String> {
        val candidates = LinkedHashSet<String>()
        if (isSingleBalancedJson(cleaned)) {
            candidates += cleaned
        }
        MARKDOWN_FENCE_REGEX.findAll(cleaned).toList().asReversed().forEach { match ->
            val inside = match.groupValues[1].trim()
            if (inside.isNotEmpty()) {
                if (isSingleBalancedJson(inside)) candidates += inside
                extractBalancedJsonSlices(inside, maxCandidates).asReversed().forEach(candidates::add)
            }
        }
        if (cleaned.startsWith("```")) {
            val stripped = cleaned.replaceFirst(Regex("^```[A-Za-z0-9_-]*\\s*"), "").trim()
            if (stripped.isNotEmpty()) {
                if (isSingleBalancedJson(stripped)) candidates += stripped
                extractBalancedJsonSlices(stripped, maxCandidates).asReversed().forEach(candidates::add)
            }
        }
        extractBalancedJsonSlices(cleaned, maxCandidates).asReversed().forEach(candidates::add)
        return candidates.toList()
    }

    fun parseObjectWithRecovery(
        rawText: String,
        preferredKeys: Set<String> = emptySet(),
    ): JSONObject? {
        val cleaned = stripThinkingBlocks(rawText).trim().removePrefix("\uFEFF")
        val candidates = collectJsonCandidates(cleaned).filter { it.startsWith("{") }
        if (candidates.isEmpty()) return null

        val transforms: List<(String) -> String?> =
            listOf(
                { it },
                { candidate -> stripTrailingCommasOutsideStrings(candidate).takeIf { it != candidate } },
                { candidate -> repairCurlyQuotesAndCommas(candidate).takeIf { it != candidate } },
            )

        var fallback: JSONObject? = null
        for (transform in transforms) {
            for (candidate in candidates) {
                val prepared = transform(candidate) ?: continue
                val obj = runCatching { JSONObject(prepared) }.getOrNull() ?: continue
                if (preferredKeys.isEmpty() || preferredKeys.any(obj::has)) {
                    return obj
                }
                if (fallback == null) {
                    fallback = obj
                }
            }
        }
        return fallback
    }

    /** Removes trailing commas before `}` or `]` outside quoted string literals. */
    fun stripTrailingCommasOutsideStrings(json: String): String {
        val out = StringBuilder(json.length)
        var inString = false
        var escaped = false
        var index = 0
        while (index < json.length) {
            val ch = json[index]
            if (inString) {
                out.append(ch)
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                index++
                continue
            }
            if (ch == '"') {
                inString = true
                out.append(ch)
                index++
                continue
            }
            if (ch == ',') {
                var lookahead = index + 1
                while (lookahead < json.length && json[lookahead].isWhitespace()) lookahead++
                if (lookahead < json.length && (json[lookahead] == '}' || json[lookahead] == ']')) {
                    index++
                    continue
                }
            }
            out.append(ch)
            index++
        }
        return out.toString()
    }

    fun repairCurlyQuotesAndCommas(candidate: String): String =
        stripTrailingCommasOutsideStrings(
            candidate
                .replace('\u201C', '"').replace('\u201D', '"')
                .replace('\u2018', '\'').replace('\u2019', '\''),
        )

    private fun isSingleBalancedJson(text: String): Boolean =
        text.isNotEmpty() &&
            (text[0] == '{' || text[0] == '[') &&
            findBalancedEnd(text, 0) == text.lastIndex

    /** Scans balanced top-level `{...}` / `[...]` slices; advances past unbalanced preamble brackets. */
    private fun extractBalancedJsonSlices(
        text: String,
        maxCandidates: Int,
    ): List<String> {
        val slices = mutableListOf<String>()
        var index = 0
        while (index < text.length && slices.size < maxCandidates) {
            val ch = text[index]
            if (ch != '{' && ch != '[') {
                index++
                continue
            }
            val end = findBalancedEnd(text, index)
            if (end > index) {
                slices += text.substring(index, end + 1)
                index = end + 1
            } else {
                val close = if (ch == '{') '}' else ']'
                val lastClose = text.lastIndexOf(close)
                if (lastClose > index) {
                    slices += text.substring(index, lastClose + 1)
                }
                index++
            }
        }
        return slices
    }

    private fun findBalancedEnd(
        text: String,
        start: Int,
    ): Int {
        val open = text[start]
        val close = if (open == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val ch = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return index
                    }
                }
            }
        }
        return -1
    }
}
