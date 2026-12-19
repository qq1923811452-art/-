package com.mistbell.tavern.v3.feature.character

/**
 * Character definition independent of any interchange format.
 *
 * Importers fill these fields from PNG/JSON cards; exporters write them back. Raw character book
 * JSON stays untouched so round trips do not lose unknown lore data.
 */
data class CharacterCard(
    val name: String,
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val firstMessage: String = "",
    val exampleDialogue: String = "",
    val creatorNotes: String = "",
    val systemPrompt: String = "",
    val postHistoryInstructions: String = "",
    val alternateGreetings: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val creator: String = "",
    val characterBookJson: String? = null,
    /** File name under the avatar directory; null when the card has no picture. */
    val avatarFileName: String? = null,
    /** File name of the standing portrait (立绘); null renders the gradient placeholder. */
    val portraitFileName: String? = null,
    /** Explicit character red lines; empty means the guard extracts them from prompt text. */
    val redlines: List<String> = emptyList(),
    /** Additional expression/outfit standing portraits used for zero-tag multimodal auto-matching. */
    val expressionPortraitFileNames: List<String> = emptyList(),
) {
    init {
        require(name.isNotBlank()) { "Character name is required." }
    }

    /**
     * Prompt-stable definition block. Conversation state is assembled elsewhere so this output
     * can be cached and reused across turns.
     */
    fun stableDefinition(): String {
        val blocks = mutableListOf<String>()

        fun append(
            label: String,
            value: String,
        ) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) blocks += "$label: $trimmed"
        }
        append("Name", name)
        append("Description", description)
        append("Personality", personality)
        append("Scenario", scenario)
        exampleDialogue.trim().takeIf(String::isNotEmpty)?.let { blocks += "Example dialogue:\n$it" }
        append("System instructions", systemPrompt)
        // Post-history instructions are deliberately excluded from the stable prefix: the prompt
        // assembler appends them after the conversation instead.
        return blocks.joinToString("\n\n")
    }
}
