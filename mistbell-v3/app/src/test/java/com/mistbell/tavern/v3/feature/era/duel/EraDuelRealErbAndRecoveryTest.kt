@file:Suppress("MagicNumber", "MaxLineLength")

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.EraGameProfile
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ocg.EraOcgScenePatcher
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import com.mistbell.tavern.v3.feature.era.ui.isFontLoadFailureText
import com.mistbell.tavern.v3.feature.era.ui.stripFontLoadFailureText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EraDuelRealErbAndRecoveryTest {
    @Test
    fun `patchChainErbIfNeeded on real 11 chain erb declares L_FAST_CID avoids fullwidth and is idempotent`() {
        val realFile =
            File(
                "/sdcard/Dsh/era-games/[本体]eraOCG2/ERB/10.デュエル関連/01.デュエルシステム回り/効果汎用/11.チェーン関連.ERB",
            )
        val source =
            if (realFile.isFile) {
                realFile.readText(Charsets.UTF_8)
            } else {
                buildSyntheticNewChainErb()
            }

        val patched = EraDuelChainPatcher.patchChainErbIfNeeded(source)

        // 1. L_FAST_CID 必须在首次使用前声明，根治 警告Lv2 无法解析的标识符 + 源码打印
        val declIdx = patched.indexOf("#DIM DYNAMIC L_FAST_CID")
        val firstUseIdx = patched.indexOf("SIF L_FAST_CID <= 0")
        assertTrue("Expected #DIM DYNAMIC L_FAST_CID declaration", declIdx >= 0)
        assertTrue("Expected FAST_CREST_LOOP_ERB usage of L_FAST_CID", firstUseIdx > declIdx)

        // 2. 逐条核对所有注入块：无全角标点符号，且不落在多行 PRINT 续行中
        val lines = patched.lines()
        val fullWidthPunctuation = setOf('：', '，', '（', '）')
        var inManagedBlock = false
        for (idx in lines.indices) {
            val trimmed = lines[idx].trim()
            when {
                trimmed.startsWith(";<<MB_INS:") || trimmed.startsWith(";<<MB_REP:") -> {
                    val prevCodeLine =
                        (idx - 1 downTo 0)
                            .asSequence()
                            .map { lines[it].trim() }
                            .firstOrNull { it.isNotEmpty() && !it.startsWith(";") }
                            .orEmpty()
                    assertFalse(
                        "Injection at line ${idx + 1} must not follow a PRINT continuation: $prevCodeLine",
                        prevCodeLine.endsWith("\\") || prevCodeLine.endsWith("_"),
                    )
                    inManagedBlock = true
                }
                trimmed.startsWith(";<<MB_INS_END:") || trimmed.startsWith(";<<MB_REP_END:") -> {
                    inManagedBlock = false
                }
                inManagedBlock && trimmed.isNotEmpty() && !trimmed.startsWith(";") -> {
                    val badChar = trimmed.firstOrNull { it in fullWidthPunctuation }
                    assertNull(
                        "Injected code line ${idx + 1} must not contain full-width punctuation '$badChar': $trimmed",
                        badChar,
                    )
                }
            }
        }
        assertFalse("All managed injection fences must be closed", inManagedBlock)

        // 3. 幂等性：重复 patch 完全一致
        val repatched = EraDuelChainPatcher.patchChainErbIfNeeded(patched)
        assertEquals(patched, repatched)
    }

    @Test
    fun `patchChainErbIfNeeded upgrades buggy V9 missing L_FAST_CID cleanly to V10`() {
        val buggyV9 =
            ";MISTBELL_OCG_CHAIN_V9\n" +
                "@CARD_LINKEFFECT(决斗者,区域,地点)\n" +
                "#DIM DYNAMIC 待機效果在\n" +
                ";<<MB_REP:CHAIN_CREST_LOOP>>\n" +
                "SIF L_FAST_CID <= 0\n" +
                "\tCONTINUE\n" +
                ";<<MB_REP_END:CHAIN_CREST_LOOP>>\n" +
                "RETURN 已启动\n" +
                "@CARD_STANBY\n" +
                "RETURN 0\n"

        val upgraded = EraDuelChainPatcher.patchChainErbIfNeeded(buggyV9)
        assertTrue(upgraded.contains(";MISTBELL_OCG_CHAIN_V10"))
        assertTrue(upgraded.contains("#DIM DYNAMIC L_FAST_CID"))
        assertTrue(upgraded.indexOf("#DIM DYNAMIC L_FAST_CID") < upgraded.indexOf("SIF L_FAST_CID <= 0"))
        assertEquals(upgraded, EraDuelChainPatcher.patchChainErbIfNeeded(upgraded))
    }

    @Test
    fun `patchDisplayImageErbIfNeeded fixes title image case lookup and silences leak notice`() {
        val realFile =
            File(
                "/sdcard/Dsh/era-games/[本体]eraOCG2/ERB/99.その他（Commonなど）/画像関連/03.DISPLAY_IMAGE.ERB",
            )
        val source =
            if (realFile.isFile) {
                realFile.readText(Charsets.UTF_8)
            } else {
                "@IMAGE_TITLE_DISPLAY\n" +
                    "TOTAL = ENUMFILES(\"RESOURCES/Title\", \"TITLE_*.*\", 0)\n" +
                    "IF TOTAL <= 0\n" +
                    "\tPRINTFORML leak of title image\n" +
                    "\tRETURN 0\n" +
                    "ENDIF\n"
            }

        val patched = EraOcgScenePatcher.patchDisplayImageErbIfNeeded(source)
        assertTrue(patched.contains("ENUMFILES(\"resources/Title\", \"TITLE_*.*\", 0)"))
        assertFalse(patched.contains("PRINTFORML leak of title image"))
        assertTrue(patched.contains("RETURN 0"))
        assertEquals(patched, EraOcgScenePatcher.patchDisplayImageErbIfNeeded(patched))

        // App 层兜底隐藏
        assertTrue(isFontLoadFailureText("leak of title image"))
        assertEquals("", stripFontLoadFailureText("leak of title image"))

        // 确认不影响 eraTW 补丁通道
        val rawBytes = source.toByteArray(Charsets.UTF_8)
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/99.その他/画像関連/03.display_image.erb",
                rawBytes = rawBytes,
                profile = EraGameProfile.ERATW,
            ),
        )
    }

    @Test
    fun `resolveDuelUiState flags awaitingWithoutPrompt when engine waits without valid buttons`() {
        val boardLines =
            listOf(
                line(1L, "@DUEL|BEGIN|1|1|M1|0|0|0|0|0|0|0|0|0|0|0|0"),
                line(2L, "@DUEL|P|S|游星|8000|35|5|0|0|-1||0|0|0|0|21|0|0|0|0"),
                line(3L, "@DUEL|P|O|对手|8000|35|5|0|0|-1||0|0|0|0|21|0|0|0|0"),
                line(4L, "@DUEL|END"),
            )
        val awaitingInt =
            TurnAwaiting(
                inputType = "IntValue",
                waitDurationMs = null,
                waitDisplayTime = false,
                waitTimeUpMessage = null,
                waitTimedOut = false,
                endedTerminal = null,
            )

        val stalledState =
            EraDuelProtocolParser.resolveDuelUiState(
                lines = boardLines,
                minValidLineUid = 0L,
                allButtons = emptyList(),
                awaiting = awaitingInt,
                screenKind = EraScreenKind.CONTENT,
                lastKnownSnapshot = null,
            )
        assertTrue(stalledState.active)
        assertEquals(EraDuelUiOverlay.None, stalledState.overlay)
        assertFalse(stalledState.hasBoardButtons)
        assertTrue(stalledState.awaitingWithoutPrompt)

        val normalState =
            EraDuelProtocolParser.resolveDuelUiState(
                lines = boardLines,
                minValidLineUid = 0L,
                allButtons =
                    listOf(
                        btn("8081", "手卡"),
                        btn("8082", "墓地"),
                        btn("900", "进入战斗阶段"),
                    ),
                awaiting = awaitingInt,
                screenKind = EraScreenKind.CONTENT,
                lastKnownSnapshot = null,
            )
        assertTrue(normalState.active)
        assertTrue(normalState.hasBoardButtons)
        assertFalse(normalState.awaitingWithoutPrompt)
    }

    private fun line(
        uid: Long,
        text: String,
    ): TurnDisplayLine =
        TurnDisplayLine(
            uid = uid,
            entries =
                listOf(
                    TurnDisplayEntry(
                        button = null,
                        segments = listOf(TurnPrintSegment(text, null, false, false, false, false, false)),
                    ),
                ),
            align = null,
            isLineEnd = true,
        )

    private fun btn(
        value: String,
        label: String,
    ): TurnButtonItem =
        TurnButtonItem(
            button = TurnButton(value = value, generation = 1L, isInteger = true),
            label = label,
        )

    private fun buildSyntheticNewChainErb(): String =
        """
        @CARD_LINKEFFECT(决斗者,区域,地点)
        #DIM DYNAMIC 待機效果在
        ${'$'}FORCED_LOOP
        SIF 循环次数 < 6
        	GOTO FORCED_LOOP
        FOR カウンタ,0,20
        	VARSET RESULT
        	TRYCALLFORM CARDCAN_{GETVAR(@"%执行者%_效后纹章:カウンタ")}(执行者,效后纹章启动,"",カウンタ)
        	SIF RESULT != 1
        		CONTINUE
        	效后_效果ID:效后_カウンタ = GETVAR(@"%执行者%_效后纹章:カウンタ")
        	效后_执行者:效后_カウンタ = %执行者%
        	效后_效果种:效后_カウンタ = 效后纹章启动
        	效后_カウンタ ++
        NEXT
        FOR カウンタ,0,20
        	VARSET RESULT
        	TRYCALLFORM CARDCAN_{GETVAR(@"%对面者%_效后纹章:カウンタ")}(对面者,效后纹章启动,"",カウンタ)
        	SIF RESULT != 1
        		CONTINUE
        	效后_效果ID:效后_カウンタ = GETVAR(@"%对面者%_效后纹章:カウンタ")
        	效后_执行者:效后_カウンタ = %对面者%
        	效后_效果种:效后_カウンタ = 效后纹章启动
        	效后_カウンタ ++
        NEXT
        ${'$'}CHAIN_LOOP
        CALL BREAK_BUTTON
        ;BREAKBUTTON
        CALLFORM CARD_KANPRINT(待机_区域:カウンタ,カウンタ,待机_效果ID:カウンタ,100 + 待机_效果种:カウンタ,1)
        BINPUT
        IF RESULT == 6666
        ENDIF
        ${'$'}CHOICE_LOOP
        CALL BREAK_BUTTON
        ;BREAKBUTTON
        RETURN 已启动
        @CARD_STANBY
        RETURN 0
        """.trimIndent() + "\n"
}
