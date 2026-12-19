@file:Suppress("MagicNumber", "MaxLineLength", "LongMethod")

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.EraGameProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EraDuelEmzV5RegressionTest {
    private val realOcgRoot = File("/sdcard/Dsh/era-games/[本体]eraOCG2/ERB")

    private fun readRealOrSynthetic(
        relPath: String,
        fallback: () -> String,
    ): String {
        val f = File(realOcgRoot, relPath)
        return if (f.isFile) {
            EraCustomCharaStore.decodeTextSmart(f.readBytes())
        } else {
            fallback()
        }
    }

    private fun patchOcgOnceAndAssertIdempotent(
        label: String,
        pathLower: String,
        source: String,
    ): String {
        val patchedBytes =
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = pathLower,
                rawBytes = source.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERAOCG,
            )
        assertNotNull("$label must be patched", patchedBytes)
        val secondPass =
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = pathLower,
                rawBytes = patchedBytes!!,
                profile = EraGameProfile.ERAOCG,
            )
        assertNull("$label must be idempotent on second pass", secondPass)
        return EraCustomCharaStore.decodeTextSmart(patchedBytes)
    }

    private fun extractFuncBody(
        text: String,
        funcName: String,
    ): String {
        val escaped = Regex.escape(funcName)
        val start = Regex("""^\uFEFF?@$escaped(?:\b|\()[^\r\n]*\r?\n""", RegexOption.MULTILINE).find(text)
        assertNotNull("Function @$funcName must exist", start)
        val bodyStart = start!!.range.last + 1
        val next = Regex("""^@[A-Za-z0-9_\u4e00-\u9fff\u3040-\u30ff]""", RegexOption.MULTILINE).find(text, bodyStart)
        val bodyEnd = next?.range?.first ?: text.length
        return text.substring(bodyStart, bodyEnd)
    }

    @Test
    fun `patch revision is bumped to 61 for EMZ V5`() {
        assertEquals(61, EraCustomCharaStore.PATCH_REVISION)
    }

    @Test
    fun `97 board ui real erb upgrades 2005 and 5005 bounds to 2006 and 5006 idempotently`() {
        val relPath = "10.デュエル関連/01.デュエルシステム回り/効果汎用/97.デュエルUI関連（盤面）.ERB"
        val pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/97.デュエルui関連（盤面）.erb"
        val raw97 =
            readRealOrSynthetic(relPath) {
                """
                @DIPLAY_BOARD(设定旗帜)
                PRINTL ──────────────────────────
                RETURN 0

                @DUEL_PLAYER_UI(设定旗帜)
                IF INRANGE (RESULT, 0, 100)
                	RETURN 0
                ELSEIF INRANGE (RESULT, 2000, 2005)
                	选择卡片 = RESULT - 2000
                	TRYCALLFORM CARD_UI_FIELD("自己",选择卡片,设定旗帜)
                	CALL CARD_REACT("自己",选择卡片,"场上")
                ELSEIF INRANGE (RESULT, 3000, 3005)
                	选择卡片 = RESULT -3000
                ELSEIF INRANGE (RESULT, 5000, 5005)
                	选择卡片 = RESULT -5000
                	TRYCALLFORM CARD_UI_FIELD("对方",选择卡片,设定旗帜)
                ELSEIF INRANGE (RESULT, 6000, 6005)
                	选择卡片 = RESULT -6000
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }

        assertNull(
            "eraTW channel must ignore OCG 97 board UI",
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = pathLower,
                rawBytes = raw97.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )

        val patched97 =
            patchOcgOnceAndAssertIdempotent(
                label = "97.デュエルUI関連（盤面）",
                pathLower = pathLower,
                source = raw97,
            )
        assertTrue(patched97.contains(";MISTBELL_OCG_EMZ_V5"))

        val playerUiBody = extractFuncBody(patched97, "DUEL_PLAYER_UI")

        // 1. INRANGE (RESULT, 2000, 2006) 与 (RESULT, 5000, 5006) 存在
        val selfMonsterBranch =
            Regex("""ELSEIF\s+INRANGE\s*\(\s*RESULT\s*,\s*(\d+)\s*,\s*(\d+)\s*\)[^\r\n]*\r?\n\s*选择卡片\s*=\s*RESULT\s*-\s*2000""")
                .find(playerUiBody)
        assertNotNull("Self monster INRANGE branch must exist", selfMonsterBranch)
        assertEquals(2000, selfMonsterBranch!!.groupValues[1].toInt())
        assertEquals(2006, selfMonsterBranch.groupValues[2].toInt())
        assertTrue(playerUiBody.contains("INRANGE (RESULT, 2000, 2006)"))

        val oppMonsterBranch =
            Regex("""ELSEIF\s+INRANGE\s*\(\s*RESULT\s*,\s*(\d+)\s*,\s*(\d+)\s*\)[^\r\n]*\r?\n\s*选择卡片\s*=\s*RESULT\s*-\s*5000""")
                .find(playerUiBody)
        assertNotNull("Opponent monster INRANGE branch must exist", oppMonsterBranch)
        assertEquals(5000, oppMonsterBranch!!.groupValues[1].toInt())
        assertEquals(5006, oppMonsterBranch.groupValues[2].toInt())
        assertTrue(playerUiBody.contains("INRANGE (RESULT, 5000, 5006)"))

        // 2. 左/右 EX 按钮 2005/2006、5005/5006 都能被分支接住
        val selfRange = selfMonsterBranch.groupValues[1].toInt()..selfMonsterBranch.groupValues[2].toInt()
        val oppRange = oppMonsterBranch.groupValues[1].toInt()..oppMonsterBranch.groupValues[2].toInt()
        assertTrue("2005 (self left EX) must be caught", 2005 in selfRange)
        assertTrue("2006 (self right EX) must be caught", 2006 in selfRange)
        assertTrue("5005 (opp left EX) must be caught", 5005 in oppRange)
        assertTrue("5006 (opp right EX) must be caught", 5006 in oppRange)

        // 魔陷区间 3000..3005 / 6000..6005 保持不变
        assertTrue(playerUiBody.contains("INRANGE (RESULT, 3000, 3005)"))
        assertTrue(playerUiBody.contains("INRANGE (RESULT, 6000, 6005)"))

        // 3. 不存在把 2005 误改成 2006 而丢失 2005 的情况（区间上界形式，不是单值替换错误）
        assertFalse("Old 2005 upper bound must be upgraded", playerUiBody.contains("INRANGE (RESULT, 2000, 2005)"))
        assertFalse("Old 5005 upper bound must be upgraded", playerUiBody.contains("INRANGE (RESULT, 5000, 5005)"))
        assertFalse(
            "2005/5005 must never be rewritten into single-value == 2006/5006, lower bound 2006/5006, or offset - 2006/5006",
            Regex(
                """(?:RESULT\s*(?:==|-)\s*(?:2006|5006)|INRANGE\s*\(\s*RESULT\s*,\s*(?:2006|5006)\s*,)""",
            ).containsMatchIn(playerUiBody),
        )
        assertTrue(
            "Stage-1 board react hook must coexist with stage-2 EMZ V5",
            patched97.contains("MISTBELL_OCG_EMIT_REACT_BEGIN"),
        )

        // 4. 补丁幂等 + V4 -> V5 原地自愈验证
        assertEquals(
            patched97,
            EraDuelEmzPatcher.patchIfNeeded(pathLower, patched97),
        )
        val legacyV4Board = ";MISTBELL_OCG_EMZ_V4\n" + raw97
        val healedFromV4 =
            patchOcgOnceAndAssertIdempotent(
                label = "97_v4_self_heal",
                pathLower = pathLower,
                source = legacyV4Board,
            )
        assertTrue(healedFromV4.contains(";MISTBELL_OCG_EMZ_V5"))
        assertFalse(healedFromV4.contains(";MISTBELL_OCG_EMZ_V4"))
        assertTrue(healedFromV4.contains("INRANGE (RESULT, 2000, 2006)"))
        assertTrue(healedFromV4.contains("INRANGE (RESULT, 5000, 5006)"))
    }

    @Test
    fun `unified INRANGE dual tolerance handles both 4_2004_5004 and 5_2005_5005 variants idempotently`() {
        val board2004 =
            """
            @DIPLAY_BOARD(设定旗帜)
            PRINTL ──────────────────────────
            RETURN 0
            @DUEL_PLAYER_UI(设定旗帜)
            IF INRANGE(RESULT, 2000, 2004)
            	选择卡片 = RESULT - 2000
            ELSEIF INRANGE(RESULT, 5000, 5004)
            	选择卡片 = RESULT - 5000
            ENDIF
            RETURN 0
            """.trimIndent() + "\n"
        val pBoard2004 =
            patchOcgOnceAndAssertIdempotent(
                label = "97_2004_variant",
                pathLower = "erb/10.デュエル関連/97.デュエルui関連（盤面）.erb",
                source = board2004,
            )
        assertTrue(pBoard2004.contains("INRANGE(RESULT, 2000, 2006)"))
        assertTrue(pBoard2004.contains("INRANGE(RESULT, 5000, 5006)"))
        assertTrue(pBoard2004.contains("""PRINTBUTTON "[2005:己EX左]", 2005"""))
        assertTrue(pBoard2004.contains("""PRINTBUTTON "[5005:敌EX左]", 5005"""))
        assertTrue(pBoard2004.contains("""PRINTBUTTON "[2006:己EX右]", 2006"""))
        assertTrue(pBoard2004.contains("""PRINTBUTTON "[5006:敌EX右]", 5006"""))

        val select2004 =
            """
            @CARD_SELECT(决斗者,选择卡片)
            IF INRANGE(选择卡片, 0, 4)
            	RETURN 选择卡片
            ELSEIF INRANGE(选择卡片, 2000, 2004)
            	RETURN 选择卡片 - 2000
            ENDIF
            RETURN 0
            """.trimIndent() + "\n"
        val pSelect =
            patchOcgOnceAndAssertIdempotent(
                label = "04_2004_variant",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/04.カード選択汎用.erb",
                source = select2004,
            )
        assertTrue(pSelect.contains("INRANGE(选择卡片, 0, 6)"))
        assertTrue(pSelect.contains("INRANGE(选择卡片, 2000, 2006)"))

        val battle5 =
            """
            @CARD_FIGHT_CHECK
            SIF INRANGE(攻击先, 0, 5)
            	RETURN 1
            RETURN 0
            """.trimIndent() + "\n"
        val pBattle =
            patchOcgOnceAndAssertIdempotent(
                label = "40_5_variant",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/40.カード戦闘関連.erb",
                source = battle5,
            )
        assertTrue(pBattle.contains("INRANGE(攻击先, 0, 6)"))

        val cardUi5 =
            """
            @CARD_UI_FIELD
            SIF INRANGE(自己_MZ_束缚:地点, 0, 5)
            	PRINTL A
            SIF INRANGE(自己_MZ_束缚:地点, 20, 25)
            	PRINTL B
            RETURN 0
            @CARD_UI_MAGIC
            SIF INRANGE(装备先, 0, 5)
            	PRINTL C
            RETURN 0
            """.trimIndent() + "\n"
        val pCardUi =
            patchOcgOnceAndAssertIdempotent(
                label = "97_card_5_variant",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/97.デュエルui関連（カード）.erb",
                source = cardUi5,
            )
        assertTrue(pCardUi.contains("INRANGE(自己_MZ_束缚:地点, 0, 6)"))
        assertTrue(pCardUi.contains("INRANGE(自己_MZ_束缚:地点, 20, 26)"))
        assertTrue(pCardUi.contains("INRANGE(装备先, 0, 6)"))
    }
}
