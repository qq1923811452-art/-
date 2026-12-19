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

class EraDuelEmzV2RegressionTest {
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

    @Test
    fun `08 move patch avoids broken double gt and supports V1 self heal`() {
        val raw08 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.ERB") {
                """
                @CARD_SET_MOVE_NEW(区域,原决斗者,原选择地点,决斗者,选择地点)
                #DIMS DYNAMIC 区域
                #DIMS DYNAMIC 原决斗者
                #DIMS DYNAMIC 决斗者
                #DIM DYNAMIC 原选择地点
                #DIM DYNAMIC 选择地点
                IF 原决斗者 != 决斗者
                	IF GETVAR(@"%原决斗者%_魔_装:原选择地点") < 5
                		SETVAR @"%原决斗者%_魔_装:原选择地点", GETVAR(@"%原决斗者%_魔_装:原选择地点") + 6
                	ELSEIF GETVAR(@"%原决斗者%_魔_装:原选择地点") > 5
                		SETVAR @"%原决斗者%_魔_装:原选择地点", GETVAR(@"%原决斗者%_魔_装:原选择地点") - 6
                	ENDIF
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                rawBytes = raw08.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )
        val p08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08_v2_equip_compare",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = raw08,
            )
        assertTrue("08 must be tagged V2", p08.contains(";MISTBELL_OCG_EMZ_V5"))
        assertFalse("08 must not contain broken '> >= 10'", p08.contains("> >= 10"))
        assertTrue(
            "08 must rewrite 魔_装 > 5 to >= 10",
            p08.contains("GETVAR(@\"%原决斗者%_魔_装:原选择地点\") >= 10"),
        )

        val v1Corrupted08 =
            ";MISTBELL_OCG_EMZ_V1\n" +
                "@CARD_SET_MOVE_NEW(区域,原决斗者,原选择地点,决斗者,选择地点)\n" +
                "IF GETVAR(@\"%原决斗者%_魔_装:原选择地点\") > >= 10\n" +
                "\tSETVAR @\"%原决斗者%_魔_装:原选择地点\", GETVAR(@\"%原决斗者%_魔_装:原选择地点\") - 10\n" +
                "ENDIF\n" +
                "RETURN 0\n"
        val healed08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08_v1_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = v1Corrupted08,
            )
        assertTrue("Healed 08 must be tagged V2", healed08.contains(";MISTBELL_OCG_EMZ_V5"))
        assertFalse("Healed 08 must not contain '> >= 10'", healed08.contains("> >= 10"))
        assertTrue("Healed 08 must fix to '>= 10'", healed08.contains(">= 10"))
    }

    @Test
    fun `filter search range expands field to 7 and preserves spell trap at 5 with V1 self heal`() {
        val raw00 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.ERB") {
                """
                @CARD_FILTER_BASIC(决斗者,原参照先,区域,地点,翻页数,检查旗帜,卡片ID)
                IF 原参照先 == "场上"
                	搜索范围 = 5
                	执行者 = %决斗者%
                	参照先 = 场上
                ELSEIF 原参照先 == "魔陷"
                	搜索范围 = 5
                	执行者 = %决斗者%
                	参照先 = 魔陷
                	上级值 = 10
                ELSEIF 原参照先 == "对方场上"
                	搜索范围 = 5
                	执行者 = %对面者%
                	参照先 = 场上
                	上级值 = 2000
                ELSEIF 原参照先 == "对方魔陷"
                	搜索范围 = 5
                	执行者 = %对面者%
                	参照先 = 魔陷
                	上级值 = 2010
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p00 =
            patchOcgOnceAndAssertIdempotent(
                label = "00_v2_filter",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.erb",
                source = raw00,
            )
        assertFieldBranchesSevenAndSpellTrapBranchesFive("00.カードフィルタ.ERB", p00, "原参照先")

        val raw50 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/50.カードフィルタEXT.ERB") {
                """
                @CARD_FILTER_EXT(决斗者,参照先,种类,地点,翻页数,检查旗帜,卡片ID)
                IF 参照先 == "场上"
                	搜索范围 = 5
                	MZ魔判定 = MZ
                ELSEIF 参照先 == "魔陷"
                	搜索范围 = 5
                	MZ魔判定 = 魔
                	上级值 = 10
                ELSEIF 参照先 == "对方场上"
                	搜索范围 = 5
                	MZ魔判定 = MZ
                	执行者 = %对面者%
                	参照先 = 场上
                	上级值 = 2000
                ELSEIF 参照先 == "对方魔陷"
                	搜索范围 = 5
                	MZ魔判定 = 魔
                	执行者 = %对面者%
                	参照先 = 魔陷
                	上级值 = 2010
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p50 =
            patchOcgOnceAndAssertIdempotent(
                label = "50_v2_filter_ext",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/50.カードフィルタext.erb",
                source = raw50,
            )
        assertFieldBranchesSevenAndSpellTrapBranchesFive("50.カードフィルタEXT.ERB", p50, "参照先")

        val v1Corrupted50 =
            ";MISTBELL_OCG_EMZ_V1\n" +
                "@CARD_FILTER_EXT(决斗者,参照先,种类,地点,翻页数,检查旗帜,卡片ID)\n" +
                "IF 参照先 == \"场上\"\n" +
                "\t搜索范围 = 7\n" +
                "\tMZ魔判定 = MZ\n" +
                "ELSEIF 参照先 == \"魔陷\"\n" +
                "\t搜索范围 = 7\n" +
                "\tMZ魔判定 = 魔\n" +
                "\t上级值 = 10\n" +
                "ELSEIF 参照先 == \"对方场上\"\n" +
                "\t搜索范围 = 7\n" +
                "\tMZ魔判定 = MZ\n" +
                "\t执行者 = %对面者%\n" +
                "\t参照先 = 场上\n" +
                "\t上级值 = 2000\n" +
                "ELSEIF 参照先 == \"对方魔陷\"\n" +
                "\t搜索范围 = 7\n" +
                "\tMZ魔判定 = 魔\n" +
                "\t执行者 = %对面者%\n" +
                "\t参照先 = 魔陷\n" +
                "\t上级值 = 2010\n" +
                "ENDIF\n" +
                "RETURN 0\n"
        val healed50 =
            patchOcgOnceAndAssertIdempotent(
                label = "50_v1_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/50.カードフィルタext.erb",
                source = v1Corrupted50,
            )
        assertTrue("Healed 50 must be tagged V2", healed50.contains(";MISTBELL_OCG_EMZ_V5"))
        assertFieldBranchesSevenAndSpellTrapBranchesFive("50.カードフィルタEXT.ERB(V1 heal)", healed50, "参照先")
    }

    @Test
    fun `monster zone loops 0_5 to 0_7 and sentinel 5 to 7 stay active`() {
        val raw98 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/98.デュエル用現在値.ERB") {
                """
                @当前场上,决斗者
                #FUNCTION
                RETURNF 5
                @怪兽数,决斗者
                #FUNCTION
                RETURNF 0
                @当前魔陷,决斗者
                #FUNCTION
                RETURNF 0
                """.trimIndent() + "\n"
            }
        val p98 =
            patchOcgOnceAndAssertIdempotent(
                label = "98_sentinel_7",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/98.デュエル用現在値.erb",
                source = raw98,
            )
        assertTrue("98 must return sentinel 7 when full", p98.contains("RETURNF 7"))

        val raw30 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/30.ターン進行.ERB") {
                """
                @CARD_GAMELOADUP
                自己_战斗卡片 = 5
                对方_战斗卡片 = 5
                VARSET 自己_魔_装, 5
                RETURN 0
                @CARD_STARTUP
                FOR カウンタ, 0, 5
                	SIF 自己_场上:カウンタ == -1
                		CONTINUE
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p30 =
            patchOcgOnceAndAssertIdempotent(
                label = "30_loops_and_sentinel",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/30.ターン進行.erb",
                source = raw30,
            )
        assertTrue("30 must set combat sentinel to 7", p30.contains("自己_战斗卡片 = 7"))
        assertTrue("30 must set equip sentinel to 7", p30.contains("VARSET 自己_魔_装, 7"))
        assertTrue(
            "30 must expand monster loop 0, 5 to 0, 7",
            p30.contains("FOR カウンタ, 0, 7") || p30.contains("FOR カウンタ,0,7"),
        )
    }

    private fun assertFieldBranchesSevenAndSpellTrapBranchesFive(
        label: String,
        patched: String,
        varName: String,
    ) {
        val fieldPattern =
            Regex("""(?:IF|ELSEIF)\s+$varName\s*==\s*"场上"[^\r\n]*\r?\n\s*搜索范围\s*=\s*(\d+)""")
        val oppFieldPattern =
            Regex("""(?:IF|ELSEIF)\s+$varName\s*==\s*"对方场上"[^\r\n]*\r?\n\s*搜索范围\s*=\s*(\d+)""")
        val stPattern =
            Regex("""(?:IF|ELSEIF)\s+$varName\s*==\s*"魔陷"[^\r\n]*\r?\n\s*搜索范围\s*=\s*(\d+)""")
        val oppStPattern =
            Regex("""(?:IF|ELSEIF)\s+$varName\s*==\s*"对方魔陷"[^\r\n]*\r?\n\s*搜索范围\s*=\s*(\d+)""")

        val fieldMatch = fieldPattern.find(patched)
        val oppFieldMatch = oppFieldPattern.find(patched)
        val stMatch = stPattern.find(patched)
        val oppStMatch = oppStPattern.find(patched)

        assertNotNull("$label must contain 场上 branch", fieldMatch)
        assertNotNull("$label must contain 对方场上 branch", oppFieldMatch)
        assertNotNull("$label must contain 魔陷 branch", stMatch)
        assertNotNull("$label must contain 对方魔陷 branch", oppStMatch)

        assertEquals("$label 场上 搜索范围 must be 7", "7", fieldMatch!!.groupValues[1])
        assertEquals("$label 对方场上 搜索范围 must be 7", "7", oppFieldMatch!!.groupValues[1])
        assertEquals("$label 魔陷 搜索范围 must remain 5", "5", stMatch!!.groupValues[1])
        assertEquals("$label 对方魔陷 搜索范围 must remain 5", "5", oppStMatch!!.groupValues[1])
    }
}
