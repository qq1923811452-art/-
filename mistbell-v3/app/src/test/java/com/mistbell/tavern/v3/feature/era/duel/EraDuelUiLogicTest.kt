@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.duel

import androidx.compose.ui.unit.dp
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EraDuelUiLogicTest {
    @Test
    fun foilModeCycleAndPrestigeResolutionWorkAsExpected() {
        assertEquals(DuelFoilMode.ROYAL_MIRROR, DuelFoilMode.AUTO_PRESTIGE.next())
        assertEquals(DuelFoilMode.CRIMSON_25TH, DuelFoilMode.ROYAL_MIRROR.next())
        assertEquals(DuelFoilMode.OFF, DuelFoilMode.CRIMSON_25TH.next())
        assertEquals(DuelFoilMode.AUTO_PRESTIGE, DuelFoilMode.OFF.next())
        assertTrue(DuelFoilMode.AUTO_PRESTIGE.chipLabel.isNotBlank())

        assertEquals(
            DuelCardFoilKind.NONE,
            resolveCardFoilKind(DuelFoilMode.OFF, DuelCardFrameKind.LINK, atk = 3000, level = 8, isPendulum = true),
        )
        assertEquals(
            DuelCardFoilKind.ROYAL_MIRROR,
            resolveCardFoilKind(DuelFoilMode.ROYAL_MIRROR, DuelCardFrameKind.FUSION, atk = 3000, level = 8, isPendulum = false),
        )
        assertEquals(
            DuelCardFoilKind.CRIMSON_25TH,
            resolveCardFoilKind(DuelFoilMode.CRIMSON_25TH, DuelCardFrameKind.NORMAL, atk = 0, level = 1, isPendulum = false),
        )
        assertEquals(
            DuelCardFoilKind.CRIMSON_25TH,
            resolveCardFoilKind(DuelFoilMode.AUTO_PRESTIGE, DuelCardFrameKind.SYNCHRO, atk = 1800, level = 5, isPendulum = false),
        )
        assertEquals(
            DuelCardFoilKind.CRIMSON_25TH,
            resolveCardFoilKind(DuelFoilMode.AUTO_PRESTIGE, DuelCardFrameKind.EFFECT, atk = 2400, level = 4, isPendulum = false),
        )
        assertEquals(
            DuelCardFoilKind.CRIMSON_25TH,
            resolveCardFoilKind(
                DuelFoilMode.AUTO_PRESTIGE,
                DuelCardFrameKind.EFFECT,
                atk = 500,
                level = 3,
                isPendulum = false,
                isMaxPart = true,
            ),
        )
        assertEquals(
            DuelCardFoilKind.ROYAL_MIRROR,
            resolveCardFoilKind(DuelFoilMode.AUTO_PRESTIGE, DuelCardFrameKind.EFFECT, atk = 1800, level = 4, isPendulum = false),
        )
    }

    @Test
    fun summonProtocolParsingAndStyleClassification() {
        assertNull(parseSummonProtocolLine(1L, "@DUEL|SUMMON|BAD"))
        assertNull(parseSummonProtocolLine(2L, "@DUEL|SUMMON|S|SS|0|0|0|1|0|1|4|1500|1200|无效"))

        val fusion = parseSummonProtocolLine(10L, "@DUEL|SUMMON|S|EX|50120|50120|1|4|0|2|8|3000|2500|烙印龙")
        assertNotNull(fusion)
        assertTrue(fusion!!.isSelf)
        assertEquals(DuelCardFrameKind.FUSION, fusion.frameKind)
        assertEquals(DuelAttribute.DARK, fusion.attribute)
        assertEquals(DuelSummonStyle.FUSION, fusion.style)
        assertTrue(fusion.style.isEpic)

        val maxMonster = parseSummonProtocolLine(11L, "@DUEL|SUMMON|O|MAX|88001||0|1|0|1|10|4000|0|")
        assertNotNull(maxMonster)
        assertFalse(maxMonster!!.isSelf)
        assertEquals("#88001", maxMonster.name)
        assertEquals(88001, maxMonster.artId)
        assertEquals(DuelSummonStyle.MAXIMUM, maxMonster.style)

        val pendulum = parseSummonProtocolLine(12L, "@DUEL|SUMMON|S|SS|20001|20001|0|1|24|6|4|1800|1200|灵摆魔术师")!!
        assertTrue(pendulum.isPendulum)
        assertEquals(DuelSummonStyle.PENDULUM, pendulum.style)

        val aceNormal = parseSummonProtocolLine(13L, "@DUEL|SUMMON|S|NS|89631139|89631139|0|2|0|1|8|3000|2500|青眼白龙")!!
        assertEquals(DuelSummonStyle.ACE, aceNormal.style)

        val lowNormal = parseSummonProtocolLine(14L, "@DUEL|SUMMON|S|NS|10001|10001|0|1|0|3|4|1800|1000|下级怪兽")!!
        assertEquals(DuelSummonStyle.NORMAL, lowNormal.style)
        assertFalse(lowNormal.style.isEpic)
    }

    @Test
    fun detectNewMonstersFromDiffHandlesAppearedRevealedAndMaximumCenter() {
        val empty = (0..4).map { emptyMonster(isSelf = true, slot = it) }
        val curr =
            empty.mapIndexed { idx, slot ->
                when (idx) {
                    0 -> slot.copy(cardId = 1001, artId = 1001, kindId = 7, name = "连接")
                    1 -> slot.copy(cardId = 2001, artId = 2001, maxPart = true, name = "L")
                    2 -> slot.copy(cardId = 2002, artId = 2002, maxPart = true, name = "C")
                    3 -> slot.copy(cardId = 2003, artId = 2003, maxPart = true, name = "R")
                    else -> slot.copy(cardId = 3001, hidden = true)
                }
            }
        val events = detectNewMonstersFromDiff(empty, curr, snapshotUid = 50L)
        assertEquals(2, events.size)
        assertEquals(1001, events[0].cardId)
        assertEquals("SS", events[0].summonTag)
        assertEquals(2002, events[1].cardId)
        assertEquals("MAX", events[1].summonTag)

        // 无变化时不重复触发
        assertTrue(detectNewMonstersFromDiff(curr, curr, snapshotUid = 51L).isEmpty())
    }

    @Test
    fun exZoneProjectionPrefersLinksAndSupportsExtraLink() {
        val selfSlots =
            listOf(
                emptyMonster(true, 0).copy(cardId = 10, kindId = 4, atk = 2800),
                emptyMonster(true, 1),
                emptyMonster(true, 2),
                emptyMonster(true, 3),
                emptyMonster(true, 4),
                emptyMonster(true, EX_LEFT_SLOT).copy(cardId = 20, kindId = 7, atk = 1900),
                emptyMonster(true, EX_RIGHT_SLOT).copy(cardId = 30, kindId = 7, atk = 2500),
            )
        val oppSlots = (0 until TOTAL_MONSTER_SLOT_COUNT).map { emptyMonster(false, it) }
        val snap = minimalSnapshot(selfMonsters = selfSlots, oppMonsters = oppSlots)

        assertEquals(MAIN_MONSTER_SLOT_COUNT, snap.selfMainMonsters.size)
        assertEquals(MAIN_MONSTER_SLOT_COUNT, snap.oppMainMonsters.size)
        assertEquals(20, snap.sharedLeftEx?.cardId)
        assertEquals(30, snap.sharedRightEx?.cardId)
        assertTrue(snap.sharedLeftEx!!.isExZone)
        assertTrue(snap.sharedRightEx!!.isExZone)
    }

    @Test
    fun chainAnchorsRespectBoundsAndSpreadCollisions() {
        val links =
            listOf(
                DuelChainLinkItem(1, true, DuelChainZone.MONSTER, 2, 100, 100, 0, false, "A", DuelChainLinkStatus.WAITING),
                DuelChainLinkItem(2, true, DuelChainZone.MONSTER, 2, 101, 101, 0, false, "B", DuelChainLinkStatus.RESOLVING_NOW),
                DuelChainLinkItem(3, false, DuelChainZone.HAND, 0, 102, 102, 0, true, "C", DuelChainLinkStatus.NEGATED),
            )
        val anchors = computeChainAnchors(links, widthPx = 1000f, heightPx = 600f, isLandscape = true, density = 2f)
        assertEquals(3, anchors.size)
        assertNotEquals(anchors[0], anchors[1])
        anchors.forEach { pt ->
            assertTrue(pt.x in 56f..944f)
            assertTrue(pt.y in 64f..536f)
        }
        assertTrue(baseNormalizedAnchor(links[2], isLandscape = true).y < 0.2f)
    }

    @Test
    fun artLoaderThemeAndActionHelpersBehaveConsistently() {
        assertTrue(EraDuelCardArtLoader.isSyntheticGdiSpriteName("cards/2001_DUEL"))
        assertTrue(EraDuelCardArtLoader.isSyntheticGdiSpriteName("path\\6000_FIELDCARD"))
        assertTrue(EraDuelCardArtLoader.isSyntheticGdiSpriteName("1000_TARGET"))
        assertFalse(EraDuelCardArtLoader.isSyntheticGdiSpriteName("12345_DUEL"))
        assertFalse(EraDuelCardArtLoader.isSyntheticGdiSpriteName("50120.webp"))
        assertFalse(EraDuelCardArtLoader.isSyntheticGdiSpriteName(null))

        assertEquals("?", formatCompactStat(-1))
        assertEquals("2500", formatCompactStat(2500))
        assertEquals("120k", formatCompactStat(120_000))

        assertEquals(EraDuelTheme.FrameLink, EraDuelTheme.frameColorFor(DuelCardFrameKind.LINK))
        assertEquals(EraDuelTheme.GoldGlow, EraDuelTheme.frameAccentFor(DuelCardFrameKind.XYZ))
        assertSame(EraDuelTheme.bevelShape(8.dp), EraDuelTheme.bevelShape(8.dp))

        val bpBtn = TurnButtonItem("进入战斗阶段", TurnButton("900", true, 1L))
        assertEquals("⚔ 进入战斗阶段", formatPhaseButtonLabel(bpBtn))
        assertEquals("⚔ 战阶", formatCompactPhaseHint(bpBtn))

        val touchBtn = TurnButtonItem("触摸怪兽", TurnButton("69", true, 1L))
        assertEquals("❤ 触摸怪兽", formatCardActionLabel(touchBtn))
        assertEquals(EraDuelTheme.PinkTouch, resolveCardActionAccent(touchBtn))
    }

    private fun emptyMonster(
        isSelf: Boolean,
        slot: Int,
    ): DuelMonsterSlot =
        DuelMonsterSlot(
            isSelf = isSelf,
            slot = slot,
            cardId = 0,
            artId = 0,
            altArt = 0,
            position = 1,
            hidden = false,
            locked = false,
            kindId = 1,
            splitId = 0,
            attributeId = 1,
            level = 4,
            atk = 0,
            def = 0,
            baseAtk = 0,
            baseDef = 0,
            isTuner = false,
            xyzMaterials = 0,
            magicCounter = 0,
            evilCounter = 0,
            customCounter = 0,
            negated = false,
            cannotActivate = false,
            berserk = false,
            touchable = false,
            canActivate = false,
            canAttack = false,
            attacksLeft = 0,
            maxPart = false,
            renamed = false,
            name = "",
        )

    private fun minimalSnapshot(
        selfMonsters: List<DuelMonsterSlot>,
        oppMonsters: List<DuelMonsterSlot>,
    ): EraDuelSnapshot {
        val summary = DuelPlayerSummary("测试", 8000, 30, 5, 0, 0)
        val emptySt =
            (0..4).map {
                DuelSpellTrapSlot(
                    isSelf = true,
                    slot = it,
                    cardId = 0,
                    artId = 0,
                    altArt = 0,
                    position = 0,
                    hidden = false,
                    kindId = 20,
                    splitId = 0,
                    negated = false,
                    magicCounter = 0,
                    evilCounter = 0,
                    customCounter = 0,
                    canActivate = false,
                    renamed = false,
                    name = "",
                )
            }
        return EraDuelSnapshot(
            lineUid = 1L,
            turn = 1,
            isSelfTurn = true,
            phase = DuelPhase.MAIN1,
            modeFlag = 0,
            bottomTab = 0,
            pageOffset = 0,
            self = summary,
            opponent = summary,
            selfMonsters = selfMonsters,
            oppMonsters = oppMonsters,
            selfSpellTraps = emptySt,
            oppSpellTraps = emptySt.map { it.copy(isSelf = false) },
            bottomCards = emptyList(),
            extraActivatable = false,
            gyActivatable = false,
            handActivatable = false,
            chainMode = 0,
            shortNameMode = false,
            isRidingDuel = false,
            ridingBoostReady = false,
            debugEnabled = false,
            isEraEventDuel = false,
        )
    }
}
