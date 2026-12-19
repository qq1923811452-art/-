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

class EraDuelEmzV3RegressionTest {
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

    private fun stripErbComments(text: String): String = text.lines().joinToString("\n") { line -> line.substringBefore(';') }

    @Test
    fun `patch revision is bumped to 60`() {
        assertEquals(61, EraCustomCharaStore.PATCH_REVISION)
    }

    @Test
    fun `10 statchange dynamic zone loop guards spell trap from out of bounds and self heals V2`() {
        val raw10 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/10.カード攻撃力上昇汎用.ERB") {
                """
                @STATCHANGE_BASIC(决斗者,区域,效果范围,地点,修正值,守备修正)
                FOR カウンタ,0,5
                	SIF GETVAR(@"%执行者%_场上:カウンタ") == -1
                		CONTINUE
                	SETVAR @"%执行者%_MZ_攻:カウンタ", GETVAR(@"%执行者%_MZ_攻:カウンタ") + 修正值
                NEXT
                RETURN 0

                @STATCHANGE_OTHER(决斗者,区域,效果范围,地点,效果种,修正值)
                FOR カウンタ,0,5
                	SIF GETVAR(@"%执行者%_场上:カウンタ") == -1
                		CONTINUE
                	SETVAR @"%执行者%_MZ_%效果种%:カウンタ", 修正值
                NEXT
                RETURN 0

                @STATCHANGE_EFFECT(决斗者,区域,效果范围,地点,效果种,持续)
                IF 效果范围 == "场上" || 效果范围 == "对方场上"
                	参照先 = 场上
                	MZ魔判定 = MZ
                ELSEIF 效果范围 == "魔陷" || 效果范围 == "对方魔陷"
                	参照先 = 魔陷
                	MZ魔判定 = 魔
                ENDIF
                FOR カウンタ,0,5
                	SIF GETVAR(@"%执行者%_%参照先%:カウンタ") == -1
                		CONTINUE
                	SETVAR @"%执行者%_%MZ魔判定%_%效果种%:カウンタ", 持续
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }

        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/10.カード攻撃力上昇汎用.erb",
                rawBytes = raw10.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )

        val p10 =
            patchOcgOnceAndAssertIdempotent(
                label = "10.カード攻撃力上昇汎用",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/10.カード攻撃力上昇汎用.erb",
                source = raw10,
            )
        assertTrue("10 must be tagged V4", p10.contains(";MISTBELL_OCG_EMZ_V5"))

        val basicBody = extractFuncBody(p10, "STATCHANGE_BASIC")
        assertTrue(
            "STATCHANGE_BASIC monster loop must expand to 7",
            Regex("""FOR[ \t]+カウンタ,[ \t]*0,[ \t]*7\b""").containsMatchIn(basicBody),
        )
        assertFalse("STATCHANGE_BASIC must not touch 魔陷", basicBody.contains("_魔陷"))

        val otherBody = extractFuncBody(p10, "STATCHANGE_OTHER")
        assertTrue(
            "STATCHANGE_OTHER monster loop must expand to 7",
            Regex("""FOR[ \t]+カウンタ,[ \t]*0,[ \t]*7\b""").containsMatchIn(otherBody),
        )
        assertFalse("STATCHANGE_OTHER must not touch 魔陷", otherBody.contains("_魔陷"))

        val effectBody = extractFuncBody(p10, "STATCHANGE_EFFECT")
        assertTrue(
            "STATCHANGE_EFFECT dynamic loop must use MISTBELL_EMZ_LOOP_MAX(参照先)",
            effectBody.contains("MISTBELL_EMZ_LOOP_MAX(参照先)"),
        )
        assertFalse(
            "STATCHANGE_EFFECT must not hardcode FOR カウンタ, 0, 7 on dynamic %参照先% loop",
            Regex("""FOR[ \t]+カウンタ,[ \t]*0,[ \t]*7\b""").containsMatchIn(effectBody),
        )
        assertFalse("STATCHANGE_EFFECT must never access 魔陷:6", effectBody.contains("魔陷:6"))

        // Verify 98 helper defines @MISTBELL_EMZ_LOOP_MAX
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
                label = "98_emz_loop_max",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/98.デュエル用現在値.erb",
                source = raw98,
            )
        val loopMaxBody = extractFuncBody(p98, "MISTBELL_EMZ_LOOP_MAX")
        assertTrue(loopMaxBody.contains("""ARGS_ZONE == "场上" || ARGS_ZONE == "对方场上""""))
        assertTrue(loopMaxBody.contains("RETURNF 7"))
        assertTrue(loopMaxBody.contains("RETURNF 5"))

        // Verify V2 -> V3 self-heal if 10 was previously broken by V2 hardcoded 0,7
        val v2Broken10 =
            ";MISTBELL_OCG_EMZ_V2\n" +
                "@STATCHANGE_EFFECT(决斗者,区域,效果范围,地点,效果种,持续)\n" +
                "FOR カウンタ,0,7\n" +
                "\tSIF GETVAR(@\"%执行者%_%参照先%:カウンタ\") == -1\n" +
                "\t\tCONTINUE\n" +
                "NEXT\n" +
                "RETURN 0\n"
        val healed10 =
            patchOcgOnceAndAssertIdempotent(
                label = "10_v2_self_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/10.カード攻撃力上昇汎用.erb",
                source = v2Broken10,
            )
        assertTrue(healed10.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(healed10.contains("FOR カウンタ,0,MISTBELL_EMZ_LOOP_MAX(参照先)"))
        assertFalse(Regex("""FOR[ \t]+カウンタ,[ \t]*0,[ \t]*7\b""").containsMatchIn(healed10))
    }

    @Test
    fun `08 sp summon and ex summon sync kado summon slot, pass expected card id, guard sentinel 7, and avoid undefined chiten`() {
        val raw08 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.ERB") {
                """
                @CARD_SP_SUMMON(决斗者, 出处, 选择卡片,表示形式,反转旗帜,不可连锁)
                #DIMS DYNAMIC 决斗者
                #DIMS DYNAMIC 召唤者
                #DIMS DYNAMIC 持有者
                #DIMS DYNAMIC 出处
                #DIMS DYNAMIC 执行出处
                #DIMS DYNAMIC 表示形式
                #DIM DYNAMIC 选择卡片
                #DIM DYNAMIC 卡片_ID
                #DIM DYNAMIC 予定卡片_ID
                #DIM DYNAMIC 反转旗帜
                #DIM DYNAMIC 所有先
                #DIM DYNAMIC 召唤出处
                #DIM DYNAMIC 召唤先
                予定卡片_ID = GETVAR(@"%持有者%_%执行出处%:选择卡片")
                卡片召唤先 = 当前场上(召唤者)
                召唤先 = 当前场上(召唤者)
                SETVAR @"%召唤者%_MZ_所有:召唤先", 所有先
                SETVAR @"%召唤者%_MZ_召种:召唤先", 召唤出处
                IF 表示形式 == "里侧表示"
                	SETVAR @"%召唤者%_MZ_表:召唤先", 3
                	CALL CARD_FIN_ID_SET(召唤者,予定卡片_ID,"卡片盖放")
                ELSEIF 表示形式 == "守备表示"
                	SETVAR @"%召唤者%_MZ_表:召唤先", 2
                ELSE
                	SETVAR @"%召唤者%_MZ_表:召唤先", 1
                ENDIF
                IF 怪兽数(召唤者) >= 5
                	SETVAR @"%持有者%_墓地:当前墓地数(召唤者)", 予定卡片_ID
                ELSE
                	SETVAR @"%召唤者%_场上:召唤先", 予定卡片_ID
                	卡片_ID = GETVAR(@"%召唤者%_场上:卡片召唤先")
                ENDIF
                CALL CARD_LOADUP
                RETURN 1

                @CARD_EX_SUMMON(决斗者, 出处, 选择卡片,表示形式,素材数)
                #DIMS DYNAMIC 决斗者
                #DIMS DYNAMIC 出处
                #DIMS DYNAMIC 表示形式
                #DIM DYNAMIC 选择卡片
                #DIM DYNAMIC 卡片_ID
                #DIM DYNAMIC 予定卡片_ID
                #DIM DYNAMIC 召唤先
                IF 怪兽数(决斗者) >= 5
                	CALL CARD_ADD_GY_BASIC(决斗者,"场上","特殊")
                ENDIF
                予定卡片_ID = GETVAR(@"%决斗者%_%出处%:选择卡片")
                卡片召唤先 = 当前场上(决斗者)
                召唤先 = 当前场上(决斗者)
                SETVAR @"%决斗者%_场上:召唤先", 予定卡片_ID
                卡片_ID = GETVAR(@"%决斗者%_场上:卡片召唤先")
                CALL CARD_LOADUP
                RETURN 1
                """.trimIndent() + "\n"
            }

        val p08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08_v3_summon_fixes",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = raw08,
            )
        assertTrue("08 must be tagged V4", p08.contains(";MISTBELL_OCG_EMZ_V5"))

        // Check @CARD_SP_SUMMON
        val spBody = extractFuncBody(p08, "CARD_SP_SUMMON")
        val spCodeOnly = stripErbComments(spBody)
        assertTrue("SP_SUMMON must sync 卡片召唤先 = 召唤先", spCodeOnly.contains("卡片召唤先 = 召唤先"))
        assertTrue(
            "SP_SUMMON must pass 予定卡片_ID to MISTBELL_RESOLVE_EX_SLOT",
            spCodeOnly.contains("CALL MISTBELL_RESOLVE_EX_SLOT(召唤者, 予定卡片_ID)"),
        )
        assertFalse(
            "SP_SUMMON must not pass unassigned 卡片_ID to MISTBELL_RESOLVE_EX_SLOT",
            spCodeOnly.contains("CALL MISTBELL_RESOLVE_EX_SLOT(召唤者, 卡片_ID)"),
        )
        assertTrue(
            "SP_SUMMON full-field check must allow EX slot",
            spCodeOnly.contains("IF 怪兽数(召唤者) >= 5 && L_EMZ_SLOT == -1"),
        )
        assertTrue(
            "SP_SUMMON must guard MZ_* init against sentinel slot 7 with INRANGE(召唤先, 0, 6)",
            spBody.contains("EMZ_SP_MZ_GUARD") &&
                Regex("""IF INRANGE\(召唤先, 0, 6\)\s+SETVAR @"%召唤者%_MZ_所有:召唤先"""").containsMatchIn(spCodeOnly),
        )
        assertTrue("SP_SUMMON hoist must use 反转旗帜", spCodeOnly.contains("IF 反转旗帜 == 1"))
        assertFalse("SP_SUMMON must not reference nonexistent 对方旗帜", spCodeOnly.contains("对方旗帜"))
        assertFalse("SP_SUMMON must not reference undefined 地点", spCodeOnly.contains("地点"))

        // Check @CARD_EX_SUMMON
        val exBody = extractFuncBody(p08, "CARD_EX_SUMMON")
        val exCodeOnly = stripErbComments(exBody)
        assertTrue("EX_SUMMON must sync 卡片召唤先 = 召唤先", exCodeOnly.contains("卡片召唤先 = 召唤先"))
        assertTrue(
            "EX_SUMMON must pass 予定卡片_ID to MISTBELL_RESOLVE_EX_SLOT",
            exCodeOnly.contains("CALL MISTBELL_RESOLVE_EX_SLOT(决斗者, 予定卡片_ID)"),
        )
        assertTrue(
            "EX_SUMMON full-field precheck must index extra deck with 选择卡片",
            exCodeOnly.contains("""L_EMZ_CID = (选择卡片 >= 0) ? GETVAR(@"%决斗者%_额外卡组:{选择卡片}") # 0"""),
        )
        assertFalse("EX_SUMMON must not reference undefined 地点", exCodeOnly.contains("地点"))

        // Verify V2 -> V3 self-heal on 08
        val v2Broken08 =
            ";MISTBELL_OCG_EMZ_V2\n" +
                "@CARD_SP_SUMMON(决斗者, 出处, 选择卡片,表示形式,反转旗帜,不可连锁)\n" +
                "#DIMS DYNAMIC 决斗者\n" +
                ";<<MB_INS:EMZ_SP_HOIST>>\n" +
                "#DIM DYNAMIC L_EMZ_OLD\n" +
                "L_EMZ_SIDE = %决斗者%\n" +
                ";<<MB_INS_END:EMZ_SP_HOIST>>\n" +
                "予定卡片_ID = GETVAR(@\"%持有者%_%执行出处%:选择卡片\")\n" +
                "卡片召唤先 = 当前场上(召唤者)\n" +
                "L_EMZ_SLOT = -1\n" +
                "IF 执行出处 == \"额外卡组\"\n" +
                "\tCALL MISTBELL_RESOLVE_EX_SLOT(召唤者, 卡片_ID)\n" +
                "\tL_EMZ_SLOT = RESULT\n" +
                "ENDIF\n" +
                "IF L_EMZ_SLOT != -1\n" +
                "\t召唤先 = L_EMZ_SLOT\n" +
                "ELSE\n" +
                "\t召唤先 = 当前场上(召唤者)\n" +
                "ENDIF\n" +
                "IF INRANGE(召唤先, 0, 6)\n" +
                "\tSIF L_EMZ_GENH != 0\n" +
                "\t\tSETVAR @\"%召唤者%_MZ_言发:{召唤先}\", L_EMZ_GENH\n" +
                "ENDIF\n" +
                "SETVAR @\"%召唤者%_MZ_所有:召唤先\", 所有先\n" +
                "IF 表示形式 == \"守备表示\"\n" +
                "\tSETVAR @\"%召唤者%_MZ_表:召唤先\", 2\n" +
                "ELSE\n" +
                "\tSETVAR @\"%召唤者%_MZ_表:召唤先\", 1\n" +
                "ENDIF\n" +
                "IF 怪兽数(召唤者) >= 5\n" +
                "\tSETVAR @\"%持有者%_墓地:当前墓地数(召唤者)\", 予定卡片_ID\n" +
                "ENDIF\n" +
                "RETURN 1\n\n" +
                "@CARD_EX_SUMMON(决斗者, 出处, 选择卡片,表示形式,素材数)\n" +
                "#DIMS DYNAMIC 决斗者\n" +
                ";<<MB_INS:EMZ_EX_HOIST>>\n" +
                "#DIM DYNAMIC L_EMZ_OLD\n" +
                ";<<MB_INS_END:EMZ_EX_HOIST>>\n" +
                "L_EMZ_SLOT = -1\n" +
                "IF 出处 == \"额外卡组\"\n" +
                "\tL_EMZ_CID = (地点 >= 0) ? GETVAR(@\"%决斗者%_额外卡组:{地点}\") # 0\n" +
                "\tCALL MISTBELL_RESOLVE_EX_SLOT(决斗者, L_EMZ_CID)\n" +
                "\tL_EMZ_SLOT = RESULT\n" +
                "ENDIF\n" +
                "IF 怪兽数(决斗者) >= 5 && L_EMZ_SLOT == -1\n" +
                "\tCALL CARD_ADD_GY_BASIC(决斗者,\"场上\",\"特殊\")\n" +
                "ENDIF\n" +
                "卡片召唤先 = 当前场上(决斗者)\n" +
                "L_EMZ_SLOT = -1\n" +
                "IF L_EMZ_SLOT != -1\n" +
                "\t召唤先 = L_EMZ_SLOT\n" +
                "ELSE\n" +
                "\t召唤先 = 当前场上(决斗者)\n" +
                "ENDIF\n" +
                "IF INRANGE(召唤先, 0, 6)\n" +
                "\tSIF L_EMZ_GENH != 0\n" +
                "\t\tSETVAR @\"%决斗者%_MZ_言发:{召唤先}\", L_EMZ_GENH\n" +
                "ENDIF\n" +
                "RETURN 1\n"
        val healed08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08_v2_self_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = v2Broken08,
            )
        val healedSp = stripErbComments(extractFuncBody(healed08, "CARD_SP_SUMMON"))
        val healedEx = stripErbComments(extractFuncBody(healed08, "CARD_EX_SUMMON"))
        assertTrue(healed08.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(healedSp.contains("IF 反转旗帜 == 1"))
        assertTrue(healedSp.contains("卡片召唤先 = 召唤先"))
        assertTrue(healedSp.contains("CALL MISTBELL_RESOLVE_EX_SLOT(召唤者, 予定卡片_ID)"))
        assertTrue(healedSp.contains("IF 怪兽数(召唤者) >= 5 && L_EMZ_SLOT == -1"))
        assertTrue(Regex("""IF INRANGE\(召唤先, 0, 6\)\s+SETVAR @"%召唤者%_MZ_所有:召唤先"""").containsMatchIn(healedSp))
        assertTrue(healedEx.contains("卡片召唤先 = 召唤先"))
        assertTrue(healedEx.contains("CALL MISTBELL_RESOLVE_EX_SLOT(决斗者, 予定卡片_ID)"))
        assertFalse(healedEx.contains("地点"))
    }
}
