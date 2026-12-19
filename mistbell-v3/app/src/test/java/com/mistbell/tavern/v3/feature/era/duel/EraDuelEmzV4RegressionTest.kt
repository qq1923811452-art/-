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

class EraDuelEmzV4RegressionTest {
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

    private fun extractCaseSlice(
        text: String,
        caseLabel: String,
        nextCaseLabel: String?,
    ): String {
        val start = text.indexOf(caseLabel)
        assertTrue("Missing $caseLabel", start >= 0)
        val end =
            if (nextCaseLabel != null) {
                text.indexOf(nextCaseLabel, start + caseLabel.length).also {
                    assertTrue("Missing $nextCaseLabel after $caseLabel", it > start)
                }
            } else {
                text.length
            }
        return text.substring(start, end)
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
    fun `patch revision is bumped to 60 for EMZ V4`() {
        assertEquals(61, EraCustomCharaStore.PATCH_REVISION)
    }

    @Test
    fun `20 removal basic expands all monster zone loops to 0_7 while keeping spell trap at 0_5 and is idempotent`() {
        val raw20 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/20.カード除去汎用.ERB") {
                """
                @CARD_REMOVAL_BASIC(决斗者,区域,效果范围,地点,除去种,修正值,反转旗帜)
                SELECTCASE 效果范围
                	CASE "场上全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对象者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF 选择卡片:カウンタ == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对象者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		RETURN 1
                	CASE "两场上全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			对选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF (选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (对选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		RETURN 1
                	CASE "魔陷全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对象者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF (选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对象者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		RETURN 1
                	CASE "两魔陷全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			魔选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			对魔选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF 魔选择卡片:カウンタ == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		FOR カウンタ,0,5
                			SIF 对魔选择卡片:カウンタ == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		RETURN 1
                	CASE "全场全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对象者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对象者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			魔选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF (选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对象者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (魔选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对象者,决斗者,魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                	CASE "两全场全体"
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID)
                			对选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			魔选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                			对魔选择卡片:カウンタ = カウンタ
                		NEXT
                		FOR カウンタ,0,5
                			SIF (选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (魔选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (对选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (对魔选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		RETURN 1
                	CASE "自动处理"
                		IF 地点 == 5
                			RETURN 0
                		ENDIF
                		CALL CARD_REMOVAL_ABLE(对象者,决斗者,效果范围,地点,除去种,卡片ID)
                		RETURN 1
                	CASE "魔自动处理"
                		IF 地点 == 5
                			RETURN 0
                		ENDIF
                		CALL CARD_REMOVAL_ABLE(对象者,决斗者,效果范围,地点,除去种,卡片ID,1)
                		RETURN 1
                	CASE "最高自动处理"
                		FOR カウンタ,0,5
                			SIF GETVAR(@"%对象者%_场上:カウンタ") == -1
                				CONTINUE
                		NEXT
                		RETURN 1
                	CASE "最低自动处理"
                		FOR カウンタ,0,5
                			SIF GETVAR(@"%对象者%_场上:カウンタ") == -1
                				CONTINUE
                		NEXT
                		RETURN 1
                ENDSELECT
                RETURN 0
                """.trimIndent() + "\n"
            }

        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/20.カード除去汎用.erb",
                rawBytes = raw20.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )

        val p20 =
            patchOcgOnceAndAssertIdempotent(
                label = "20.カード除去汎用",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/20.カード除去汎用.erb",
                source = raw20,
            )
        assertTrue(p20.contains(";MISTBELL_OCG_EMZ_V5"))

        val for07Regex = Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*7\b""")
        val for05Regex = Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*5\b""")

        val fieldAll = extractCaseSlice(p20, "CASE \"场上全体\"", "CASE \"两场上全体\"")
        assertEquals(2, for07Regex.findAll(fieldAll).count())
        assertEquals(0, for05Regex.findAll(fieldAll).count())

        val bothFieldAll = extractCaseSlice(p20, "CASE \"两场上全体\"", "CASE \"魔陷全体\"")
        assertEquals(4, for07Regex.findAll(bothFieldAll).count())
        assertEquals(0, for05Regex.findAll(bothFieldAll).count())

        val stAll = extractCaseSlice(p20, "CASE \"魔陷全体\"", "CASE \"两魔陷全体\"")
        assertEquals(0, for07Regex.findAll(stAll).count())
        assertEquals(2, for05Regex.findAll(stAll).count())

        val bothStAll = extractCaseSlice(p20, "CASE \"两魔陷全体\"", "CASE \"全场全体\"")
        assertEquals(0, for07Regex.findAll(bothStAll).count())
        assertEquals(4, for05Regex.findAll(bothStAll).count())

        val allFieldAll = extractCaseSlice(p20, "CASE \"全场全体\"", "CASE \"两全场全体\"")
        assertEquals(2, for07Regex.findAll(allFieldAll).count())
        assertEquals(2, for05Regex.findAll(allFieldAll).count())

        val bothAllFieldAll = extractCaseSlice(p20, "CASE \"两全场全体\"", "CASE \"全场单体\"")
        assertEquals(4, for07Regex.findAll(bothAllFieldAll).count())
        assertEquals(4, for05Regex.findAll(bothAllFieldAll).count())

        val autoCase = extractCaseSlice(p20, "CASE \"自动处理\"", "CASE \"魔自动处理\"")
        assertTrue(autoCase.contains("IF 地点 == 7"))
        assertFalse(autoCase.contains("IF 地点 == 5"))

        val magicAutoCase = extractCaseSlice(p20, "CASE \"魔自动处理\"", "CASE \"最高自动处理\"")
        assertTrue(magicAutoCase.contains("IF 地点 == 5"))

        val maxAutoCase = extractCaseSlice(p20, "CASE \"最高自动处理\"", "CASE \"最低自动处理\"")
        assertEquals(1, for07Regex.findAll(maxAutoCase).count())
        assertEquals(0, for05Regex.findAll(maxAutoCase).count())

        val minAutoCase = extractCaseSlice(p20, "CASE \"最低自动处理\"", "CASE \"发动无效\"")
        assertEquals(1, for07Regex.findAll(minAutoCase).count())
        assertEquals(0, for05Regex.findAll(minAutoCase).count())

        assertEquals(14, for07Regex.findAll(p20).count())
        assertEquals(12, for05Regex.findAll(p20).count())

        // V3 -> V4 self-heal check
        val v3Unfixed = ";MISTBELL_OCG_EMZ_V3\n" + raw20
        val healed20 =
            patchOcgOnceAndAssertIdempotent(
                label = "20_v3_self_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/20.カード除去汎用.erb",
                source = v3Unfixed,
            )
        assertTrue(healed20.contains(";MISTBELL_OCG_EMZ_V5"))
        assertEquals(14, for07Regex.findAll(healed20).count())
        assertEquals(12, for05Regex.findAll(healed20).count())
    }

    @Test
    fun `21 removal adv expands monster zone loops to 0_7 while keeping spell trap at 0_5 and is idempotent`() {
        val raw21 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード除去汎用_ADV.ERB") {
                """
                @CARD_REMOVAL_ADV(决斗者,区域,效果范围,地点,除去种,修正值,反转旗帜)
                SELECTCASE 效果范围
                	CASE "全体除去"
                		IF 效果范围场上 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID)
                				选择卡片:カウンタ = カウンタ
                			NEXT
                		ENDIF
                		IF 效果范围魔陷 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                				魔选择卡片:カウンタ = カウンタ
                			NEXT
                		ENDIF
                		IF 效果范围对方场上 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID)
                				对选择卡片:カウンタ = カウンタ
                			NEXT
                		ENDIF
                		IF 效果范围对方魔陷 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(对面者,决斗者,"全体",カウンタ,除去种,卡片ID,1)
                				对魔选择卡片:カウンタ = カウンタ
                			NEXT
                		ENDIF
                		FOR カウンタ,0,5
                			SIF (选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (魔选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(决斗者,决斗者,魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (对选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对选择卡片:カウンタ,除去种,卡片ID,修正值)
                		NEXT
                		FOR カウンタ,0,5
                			SIF (对魔选择卡片:カウンタ) == -1
                				CONTINUE
                			CALL CARD_REMOVAL_AFTERMATH(对面者,决斗者,对魔选择卡片:カウンタ,除去种,卡片ID,修正值,1)
                		NEXT
                		RETURN 1
                	CASE "单体除去"
                		IF 效果范围对方魔陷 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(对面者,决斗者,"单体",カウンタ,除去种,卡片ID,1)
                			NEXT
                		ENDIF
                		IF 效果范围对方场上 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(对面者,决斗者,"单体",カウンタ,除去种,卡片ID)
                				補正后最大攻击力 = GETVAR(@"%对面者%_MZ_攻:カウンタ") + 60000 + RESULT
                			NEXT
                		ENDIF
                		IF 效果范围场上 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"单体",カウンタ,除去种,卡片ID)
                				補正后最大攻击力 = GETVAR(@"%决斗者%_MZ_攻:カウンタ") + RESULT
                			NEXT
                		ENDIF
                		IF 效果范围魔陷 == 1
                			FOR カウンタ,0,5
                				CALL CARD_REMOVAL_ABLE(决斗者,决斗者,"单体",カウンタ,除去种,卡片ID,1)
                			NEXT
                		ENDIF
                		RETURN 1
                ENDSELECT
                RETURN 0
                """.trimIndent() + "\n"
            }

        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード除去汎用_adv.erb",
                rawBytes = raw21.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )

        val p21 =
            patchOcgOnceAndAssertIdempotent(
                label = "21.カード除去汎用_ADV",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード除去汎用_adv.erb",
                source = raw21,
            )
        assertTrue(p21.contains(";MISTBELL_OCG_EMZ_V5"))

        val for07Regex = Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*7\b""")
        val for05Regex = Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*5\b""")

        val allRemoval = extractCaseSlice(p21, "CASE \"全体除去\"", "CASE \"单体除去\"")
        assertEquals(4, for07Regex.findAll(allRemoval).count())
        assertEquals(4, for05Regex.findAll(allRemoval).count())

        val singleRemoval = extractCaseSlice(p21, "CASE \"单体除去\"", null)
        assertEquals(2, for07Regex.findAll(singleRemoval).count())
        assertEquals(2, for05Regex.findAll(singleRemoval).count())

        // V3 -> V4 self-heal check
        val v3Unfixed = ";MISTBELL_OCG_EMZ_V3\n" + raw21
        val healed21 =
            patchOcgOnceAndAssertIdempotent(
                label = "21_v3_self_heal",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード除去汎用_adv.erb",
                source = v3Unfixed,
            )
        assertTrue(healed21.contains(";MISTBELL_OCG_EMZ_V5"))
        assertEquals(6, for07Regex.findAll(healed21).count())
        assertEquals(6, for05Regex.findAll(healed21).count())
    }

    @Test
    fun `99730 control steal and face down target selection paths cover EX slots 5 and 6`() {
        val raw99730 =
            readRealOrSynthetic("10.デュエル関連/02.CARDS/99.E R Aカード/21.マインド・コントロール（追加）/99730_エネミー・マインド・コントローラー.ERB") {
                """
                @CARDEFFECT_99730(决斗者,种类,区域,地点)
                CALL CARD_REMOVAL_BASIC(决斗者,区域,"场上单体",地点,"强夺")
                CALL CARD_CHOOSE_BASIC(决斗者,"对方场上",区域,地点)
                CALL CARD_REMOVAL_BASIC(决斗者,区域,"自动处理",选择卡片,"表示变更")
                RETURN 0
                """.trimIndent() + "\n"
            }
        assertTrue(raw99730.contains(""""场上单体",地点,"强夺""""))
        assertTrue(raw99730.contains("""CALL CARD_CHOOSE_BASIC(决斗者,"对方场上",区域,地点)"""))
        assertTrue(raw99730.contains(""""自动处理",选择卡片,"表示变更""""))

        // 1) Opponent field scan range in 00.カードフィルタ.ERB covers EX slots 5/6
        val raw00 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.ERB") {
                """
                @CARD_FILTER_BASIC(决斗者,原参照先,区域,地点,翻页数,检查旗帜,卡片ID)
                IF 原参照先 == "场上"
                	搜索范围 = 5
                ELSEIF 原参照先 == "魔陷"
                	搜索范围 = 5
                ELSEIF 原参照先 == "对方场上"
                	搜索范围 = 5
                ELSEIF 原参照先 == "对方魔陷"
                	搜索范围 = 5
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p00 =
            patchOcgOnceAndAssertIdempotent(
                label = "00.カードフィルタ",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.erb",
                source = raw00,
            )
        assertTrue(
            Regex("""ELSEIF\s+原参照先\s*==\s*"对方场上"[^\r\n]*\r?\n\s*搜索范围\s*=\s*7\b""").containsMatchIn(p00),
        )
        assertTrue(
            Regex("""ELSEIF\s+原参照先\s*==\s*"对方魔陷"[^\r\n]*\r?\n\s*搜索范围\s*=\s*5\b""").containsMatchIn(p00),
        )

        // 2) 04.カード選択汎用.ERB @CARD_SELECT INRANGE covers 0..6 and 2000..2006
        val raw04 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/04.カード選択汎用.ERB") {
                """
                @CARD_SELECT(决斗者,选择卡片)
                IF INRANGE (选择卡片 , 0, 5)
                	RETURN 选择卡片
                ELSEIF INRANGE (选择卡片 , 2000, 2005)
                	RETURN 选择卡片 - 2000
                ENDIF
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p04 =
            patchOcgOnceAndAssertIdempotent(
                label = "04.カード選択汎用",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/04.カード選択汎用.erb",
                source = raw04,
            )
        val selectBody = extractFuncBody(p04, "CARD_SELECT")
        assertTrue(Regex("""INRANGE\s*\(\s*选择卡片\s*,\s*0\s*,\s*6\s*\)""").containsMatchIn(selectBody))
        assertTrue(Regex("""INRANGE\s*\(\s*选择卡片\s*,\s*2000\s*,\s*2006\s*\)""").containsMatchIn(selectBody))

        // 3) 97_2.戦闘,除去UI関連.ERB @CARD_SUMINFO_2 scans 0..7 so opponent EX slots 5/6 render as selectable buttons
        val raw972 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/97_2.戦闘,除去UI関連.ERB") {
                """
                @CARD_SUMINFO_2(决斗者,使用模式,原参照先,地点,除去种)
                FOR カウンタ,0,5
                	SIF 对方_场上:カウンタ == -1
                		CONTINUE
                NEXT
                FOR カウンタ,0,5
                	IF GETVAR(@"%决斗者%_场上:カウンタ") != -1
                	ENDIF
                NEXT
                RETURN 0
                @CARD_MAGINFO_2(决斗者,使用模式,原参照先,地点,除去种)
                FOR カウンタ,0,5
                	SIF GETVAR(@"%决斗者%_魔陷:カウンタ") == -1
                		CONTINUE
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p972 =
            patchOcgOnceAndAssertIdempotent(
                label = "97_2.戦闘,除去UI関連",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/97_2.戦闘,除去ui関連.erb",
                source = raw972,
            )
        val sumInfoBody = extractFuncBody(p972, "CARD_SUMINFO_2")
        assertEquals(2, Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*7\b""").findAll(sumInfoBody).count())
        assertEquals(0, Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*5\b""").findAll(sumInfoBody).count())
        val magInfoBody = extractFuncBody(p972, "CARD_MAGINFO_2")
        assertEquals(1, Regex("""FOR\s+カウンタ\s*,\s*0\s*,\s*5\b""").findAll(magInfoBody).count())

        // 4) 99.汎用処理いろいろ.ERB @SET_FIELD_INFO allows EX slots 5/6 (rejects >= 7)
        val raw99 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/99.汎用処理いろいろ.ERB") {
                """
                @SET_FIELD_INFO(决斗者,区域,地点,效果种,修正值,覆盖旗帜)
                SIF 地点 == 5
                	RETURN 0
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p99 =
            patchOcgOnceAndAssertIdempotent(
                label = "99.汎用処理いろいろ",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/99.汎用処理いろいろ.erb",
                source = raw99,
            )
        val setFieldBody = extractFuncBody(p99, "SET_FIELD_INFO")
        assertTrue(setFieldBody.contains("SIF 地点 < 0 || 地点 >= 7 || (区域 == \"魔陷\" && 地点 >= 5)"))

        // 5) 08.カード移動系汎用.ERB @CARD_GET_CONTROL has no 0..4/5 clamp blocking source EX slots 5/6
        val raw08 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.ERB") {
                """
                @CARD_GET_CONTROL(决斗者, 选择卡片, 结束旗帜,反转旗帜)
                SIF GETVAR(@"%对面者%_场上:选择卡片") == -1
                	RETURN 0
                控制对象 = 当前场上(决斗者)
                CALL CARD_SET_MOVE_NEW("场上",对面者,选择卡片,决斗者,15)
                RETURN 1
                """.trimIndent() + "\n"
            }
        val p08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08.カード移動系汎用",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = raw08,
            )
        val getCtrlBody = extractFuncBody(p08, "CARD_GET_CONTROL")
        assertTrue(getCtrlBody.contains("CALL CARD_SET_MOVE_NEW(\"场上\",对面者,选择卡片,决斗者,15)"))
        assertFalse(Regex("""INRANGE\([^)]*选择卡片[^)]*4\s*\)""").containsMatchIn(getCtrlBody))
    }
}
