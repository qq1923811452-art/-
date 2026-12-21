package com.mistbell.tavern.v3.feature.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterCardJsonCodecTest {
    @Test fun parsesV2DataAndPreservesCharacterBook() {
        val card =
            CharacterCardJsonCodec.parse(
                """
                {
                  "spec": "chara_card_v2",
                  "spec_version": "2.0",
                  "data": {
                    "name": "Mira",
                    "description": "A mage",
                    "first_mes": "Hello",
                    "alternate_greetings": ["Hi", "Welcome"],
                    "tags": ["fantasy"],
                    "character_book": {"name": "Lore", "entries": []}
                  }
                }
                """.trimIndent(),
            )
        assertNotNull(card)
        assertEquals("Mira", card!!.name)
        assertEquals("Hello", card.firstMessage)
        assertEquals(listOf("Hi", "Welcome"), card.alternateGreetings)
        assertEquals("Lore", org.json.JSONObject(card.characterBookJson!!).getString("name"))
    }

    @Test fun exportsAndParsesWithoutLosingKnownFields() {
        val original =
            CharacterCard(
                name = "Mira",
                description = "A mage",
                personality = "Curious",
                firstMessage = "Hello",
                tags = listOf("fantasy", "magic"),
                characterBookJson = """{"name":"Lore","entries":[]}""",
                avatarFileName = "avatar.img",
                portraitFileName = "portrait.img",
            )
        val roundTrip = CharacterCardJsonCodec.parse(CharacterCardJsonCodec.export(original))
        assertNotNull(roundTrip)
        assertEquals(original.name, roundTrip!!.name)
        assertEquals(original.description, roundTrip.description)
        assertEquals(original.personality, roundTrip.personality)
        assertEquals(original.firstMessage, roundTrip.firstMessage)
        assertEquals(original.tags, roundTrip.tags)
        assertEquals(original.avatarFileName, roundTrip.avatarFileName)
        assertEquals(original.portraitFileName, roundTrip.portraitFileName)
        val originalBook = org.json.JSONObject(original.characterBookJson!!)
        val roundTripBook = org.json.JSONObject(roundTrip.characterBookJson!!)
        assertEquals(originalBook.getString("name"), roundTripBook.getString("name"))
        assertEquals(originalBook.getJSONArray("entries").length(), roundTripBook.getJSONArray("entries").length())
    }

    @Test fun rejectsMalformedJsonAndCardsWithoutNames() {
        assertNull(CharacterCardJsonCodec.parse("not-json"))
        assertNull(CharacterCardJsonCodec.parse("""{"data":{"description":"No name"}}"""))
    }

    @Test fun stableDefinitionIsCanonicalAndExcludesConversationOpening() {
        val card =
            CharacterCard(
                name = " Mira ",
                description = " A mage ",
                personality = " Curious ",
                firstMessage = "This is a volatile opening.",
                exampleDialogue = "Example: The mage smiles.",
                systemPrompt = "Be kind",
                postHistoryInstructions = "Stay in character",
            )

        assertEquals(
            "Name: Mira\n\nDescription: A mage\n\nPersonality: Curious\n\n" +
                "Example dialogue:\nExample: The mage smiles.\n\nSystem instructions: Be kind",
            card.stableDefinition(),
        )
        assertTrue(!card.stableDefinition().contains("volatile opening"))
        assertTrue(card.stableDefinition().contains("Example dialogue:"))
        assertTrue(
            "Post-history instructions must be injected after the conversation, not into the stable prefix.",
            !card.stableDefinition().contains("Stay in character"),
        )
    }

    @Test fun roundTripsExtensionsDepthPromptAndFailsFastOnInvalidCharacterBook() {
        val v2 =
            "\uFEFF" +
                """
                {
                  "spec": "chara_card_v2",
                  "spec_version": "2.0",
                  "data": {
                    "name": "Reimu",
                    "character_version": "1.2",
                    "nickname": "红白",
                    "extensions": {
                      "depth_prompt": {"prompt": "Stay serene.", "depth": 3, "role": "system"}
                    }
                  }
                }
                """.trimIndent()
        val parsed = CharacterCardJsonCodec.parse(v2)
        assertNotNull(parsed)
        assertEquals("1.2", parsed!!.characterVersion)
        assertEquals("红白", parsed.nickname)
        val dp = parsed.depthPromptEntry("card-1")
        assertNotNull(dp)
        assertEquals(3, dp!!.depth)
        assertEquals("Stay serene.", dp.content)

        val reparsed = CharacterCardJsonCodec.parse(CharacterCardJsonCodec.export(parsed))
        assertEquals("Stay serene.", reparsed!!.depthPromptEntry("card-1")!!.content)

        var threw = false
        try {
            CharacterCardJsonCodec.export(CharacterCard(name = "Bad", characterBookJson = "{not valid"))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}
