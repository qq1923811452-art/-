package com.mistbell.tavern.v3.feature.worldbook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldBookParserTest {
    @Test fun parsesUidMapAndHonorsEnabledAndInsertionOrder() {
        val book =
            WorldBookParser.parse(
                """{"name":"Lore","entries":{"1":{"comment":"rule","content":"night","key":"night","enabled":true""" +
                    ""","insertion_order":2},"2":{"content":"hidden","disable":true,"order":8}}}""",
                "fallback",
            )
        assertNotNull(book)
        assertEquals("Lore", book!!.name)
        assertEquals(2, book.entries.size)
        assertEquals(listOf("night"), book.entries.first { it.id == "1" }.keys)
        assertEquals(false, book.entries.first { it.id == "1" }.disable)
        assertEquals(true, book.entries.first { it.id == "2" }.disable)
        assertEquals(2, book.entries.first { it.id == "1" }.order)
    }

    @Test fun acceptsSillyTavernCharacterBookKeysAlias() {
        val book =
            WorldBookParser.parse(
                """{"entries":[{"id":0,"keys":["行为规则","情绪规则"],"content":"rules",""" +
                    """"constant":true,"position":"before_char","insertion_order":10}]}""",
                "card-book",
            )
        assertNotNull(book)
        val entry = book!!.entries.single()
        assertEquals(listOf("行为规则", "情绪规则"), entry.keys)
        assertEquals(true, entry.constant)
    }

    @Test fun parsesArrayAndSillyTavernPlacementProbabilityAndRole() {
        val book =
            WorldBookParser.parse(
                """{"entries":[{"uid":5,"content":"at depth","key":["dragon"],"extensions":{"position":4,"depth":3""" +
                    ""","probability":50,"role":2}}]}""",
                "array-book",
            )
        assertNotNull(book)
        val entry = book!!.entries.single()
        assertEquals("5", entry.id)
        assertEquals(3, entry.depth)
        assertEquals(0.5, entry.probability, 0.00001)
        assertEquals(WorldBookPlacement.DEPTH_ROLE_ASSISTANT, entry.depthRole)
    }

    @Test fun parsesStringProbabilityAndRejectsIdsContainingOnlyAUuidSubstring() {
        val uuid = "11111111-1111-1111-1111-111111111111"
        val book =
            WorldBookParser.parse(
                """{"id":"prefix-$uuid-suffix","entries":[{"content":"probability","probability":" 50 " }]}""",
                "fallback",
            )
        assertNotNull(book)
        assertTrue(book!!.id != "prefix-$uuid-suffix")
        assertEquals(0.5, book.entries.single().probability, 0.00001)
    }

    @Test fun positionFourWithDepthZeroPreservesDepthPlacementAndBookId() {
        val book =
            WorldBookParser.parse(
                """{"id":"11111111-1111-1111-1111-111111111111","entries":[{"uid":"depth-zero","content":"at depth""" +
                    """ zero","position":4,"depth":0,"role":1}]}""",
                "fallback",
            )
        assertNotNull(book)
        assertEquals("11111111-1111-1111-1111-111111111111", book!!.id)
        val entry = book.entries.single()
        assertEquals(WorldBookPlacement.POSITION_DEPTH, entry.insertPosition)
        assertEquals(0, entry.depth)
        assertEquals(WorldBookPlacement.DEPTH_ROLE_USER, entry.depthRole)
    }

    @Test fun capsImportedDepthAtTenAndParsesStringProbability() {
        val book =
            WorldBookParser.parse(
                """{"entries":[{"uid":"bounded","position":4,"depth":1000,"probability":" 50 " }]}""",
                "fallback",
            )
        assertNotNull(book)
        val entry = book!!.entries.single()
        assertEquals(10, entry.depth)
        assertEquals(0.5, entry.probability, 0.00001)
    }

    @Test
    fun parsesIntegerStickyAndCommaSeparatedKeywords() {
        val book =
            WorldBookParser.parse(
                """{"entries":[{"uid":"st","key":"alpha, , beta","keysecondary":"one, two", """ +
                    """"selective":true,"sticky":3,"recursive":true,"content":"ok"}]}""",
                "fallback",
            )
        assertNotNull(book)
        val entry = book!!.entries.single()
        assertEquals(listOf("alpha", "beta"), entry.keys)
        assertEquals(listOf("one", "two"), entry.secondaryKeys)
        assertTrue(entry.sticky)
        assertTrue(entry.recursive)
    }

    @Test
    fun jsonArrayKeywordsKeepCommasInsideRegex() {
        val book =
            WorldBookParser.parse(
                """{"entries":[{"uid":"re","key":["/\\d{1,3}/"],"content":"ok"}]}""",
                "fallback",
            )
        assertNotNull(book)
        assertEquals(listOf("/\\d{1,3}/"), book!!.entries.single().keys)
    }

    @Test fun rejectsMalformedOrMissingEntries() {
        assertNull(WorldBookParser.parse("not-json", "fallback"))
        assertNull(WorldBookParser.parse("""{"name":"empty"}""", "fallback"))
    }

    @Test fun missingNameUsesFallbackAndConstantEntriesActivateWithoutKeywords() {
        val book = WorldBookParser.parse("""{"entries":{"1":{"constant":true,"content":"always"}}}""", "fallback")
        assertNotNull(book)
        assertEquals("fallback", book!!.name)
        val activated = LocalWorldBookService().activateEntries(book.entries, "no match")
        assertEquals(1, activated.size)
        assertTrue(activated.single().entry.constant)
    }

    @Test fun handlesBomIntegerOnePercentProbabilityDuplicateIdsAndRecursiveScanning() {
        val raw =
            "\uFEFF" +
                """{"name":"BOM Book","recursive_scanning":true,"entries":[
                    {"uid":"dup","name":"Entry One","key":"alpha, /\\d{1,3}/, beta","probability":1,"sticky":3,"selectiveLogic":2,"content":"body 1"},
                    {"uid":"dup","content":"body 2","preventRecursion":true}
                ]}"""
        val book = WorldBookParser.parse(raw, "fallback")
        assertNotNull(book)
        assertEquals(2, book!!.entries.size)
        val first = book.entries[0]
        val second = book.entries[1]
        assertEquals("dup", first.id)
        assertEquals("dup#2", second.id)
        assertEquals("Entry One", first.comment)
        assertEquals(listOf("alpha", "/\\d{1,3}/", "beta"), first.keys)
        assertEquals(0.01, first.probability, 0.0001)
        assertEquals(3, first.stickyTurns)
        assertEquals(com.mistbell.tavern.v3.feature.worldbook.core.SelectiveLogic.NOT_ANY, first.selectiveLogic)
        assertTrue(first.recursive)
        assertTrue(second.preventRecursion)
        assertEquals(false, second.recursive)
    }
}
