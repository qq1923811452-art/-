@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.EraGameInstall
import com.mistbell.tavern.v3.feature.era.EraGameProfile
import com.mistbell.tavern.v3.feature.era.EraGameProfileDetector
import com.mistbell.tavern.v3.feature.era.duel.EraDuelChainPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelErbPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelLoadupPatcher
import com.mistbell.tavern.v3.feature.era.duel.EraDuelPatchBase
import com.mistbell.tavern.v3.feature.era.duel.EraDuelScanPerfPatcher
import com.mistbell.tavern.v3.feature.era.engine.EraGamePackager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EraOcgGameProfileAndPatcherTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun eraTwSnakeEditionPreservesTwPatchChannelAndSkipsOcg() {
        EraGameProfileDetector.clearCache()
        val twDir = temporary.newFolder("eraTW_蛇版_test")
        File(twDir, "CSV").mkdirs()
        File(twDir, "CSV/GameBase.csv").writeText("タイトル,eraThe World 4.9 蛇版\n")
        File(twDir, "ERB/MOVEMENTS").mkdirs()
        File(twDir, "ERB/DLC/魔法DLC").mkdirs()
        File(twDir, "ERB/GMF_MAIN.ERB").writeText("@GMF_INIT\nRETURN 0\n")
        File(twDir, "resources/duel").mkdirs()

        val twProfile = EraGameProfileDetector.detectForDirectory(twDir.absolutePath, "蛇版_ygo联动mod")
        assertEquals(EraGameProfile.ERATW, twProfile)
        assertTrue(twProfile.allowsEraTwPatches)
        assertFalse(twProfile.allowsEraOcgPatches)

        val twUsercom =
            "@USERCOM\n\tCALL Add_Custom_USERCOM(RESULT)\n\tRETURN 0\n"
        val twPatched =
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/sys/usercom.erb",
                rawBytes = twUsercom.toByteArray(),
                profile = twProfile,
            )
        assertNotNull(twPatched)
        assertTrue(String(twPatched!!).contains("MISTBELL_UNIFIED_MAP"))

        EraCustomCharaStore.patchWorkspaceScriptsIfNeeded(twDir.absolutePath)
        assertTrue(File(twDir, "ERB/MISTBELL_UNIFIED_MAP.ERB").isFile)
        assertFalse(File(twDir, "ERB/" + EraDuelPatchBase.HELPER_ERB_FILENAME).exists())

        val ocgBoardInTw =
            "@DIPLAY_BOARD(设定旗帜)\n@DUEL_PLAYER_UI(设定旗帜)\nCALL CARD_REACT(\"自己\", 0)\n"
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/97.デュエルui関連（盤面）.erb",
                rawBytes = ocgBoardInTw.toByteArray(),
                profile = twProfile,
            ),
        )
    }

    @Test
    fun nonTargetGameSkipsBothOcgAndTwPatchChannels() {
        EraGameProfileDetector.clearCache()
        val genericDir = temporary.newFolder("崩坏圣痕决斗测试")
        File(genericDir, "CSV").mkdirs()
        File(genericDir, "CSV/GameBase.csv").writeText("コード,20260401\nタイトル,崩坏：圣痕诸天录\n")
        File(genericDir, "ERB").mkdirs()
        File(genericDir, "ERB/GGZ_MAIN.ERB").writeText("@EVENTFIRST\nRETURN 0\n")
        File(genericDir, "resources/duel").mkdirs()

        val genericProfile = EraGameProfileDetector.detectForDirectory(genericDir.absolutePath, "决斗Mod")
        assertEquals(EraGameProfile.GENERIC, genericProfile)
        assertFalse(genericProfile.allowsEraOcgPatches)
        assertFalse(genericProfile.allowsEraTwPatches)

        val ocgBoard =
            "@DIPLAY_BOARD(设定旗帜)\n@DUEL_PLAYER_UI(设定旗帜)\nCALL CARD_REACT(\"自己\", 0)\n"
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/97.デュエルui関連（盤面）.erb",
                rawBytes = ocgBoard.toByteArray(),
                profile = genericProfile,
            ),
        )
    }

    @Test
    fun strictEraOcgEnablesOcgPatchesAndSkipsTw() {
        EraGameProfileDetector.clearCache()
        val ocgDir = temporary.newFolder("eraOCG2_本体")
        File(ocgDir, "CSV").mkdirs()
        File(ocgDir, "CSV/GameBase.csv").writeText("コード,7153\nタイトル,eraOCGⅡ\n")
        File(ocgDir, "ERB/10.デュエル関連/01.デュエルシステム回り").mkdirs()
        File(ocgDir, "ERB/10.デュエル関連/01.デュエルシステム回り/DUEL.ERB").writeText("@DUEL_SYSTEM\nRETURN 0\n")
        File(ocgDir, "ERB/10.デュエル関連/97.デュエルUI関連（盤面）.ERB").writeText("@DISPLAY_BOARD\n")

        val ocgProfile = EraGameProfileDetector.detectForDirectory(ocgDir.absolutePath)
        assertEquals(EraGameProfile.ERAOCG, ocgProfile)
        assertTrue(ocgProfile.allowsEraOcgPatches)
        assertFalse(ocgProfile.allowsEraTwPatches)

        val twUsercom =
            "@SHOW_USERCOM\n#DIM DYNAMIC C\n\tIF GETBIT(FLAG:1,0)\n\t\tRETURN 0\n\tENDIF\n" +
                "@USERCOM\nIF RESULT == 999\n\tRETURN 0\nENDIF\n"
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/sys/usercom.erb",
                rawBytes = twUsercom.toByteArray(),
                profile = ocgProfile,
            ),
        )
    }

    @Test
    fun helperContainsV10SceneAnd3ArgReactEmitters() {
        val helper = EraDuelPatchBase.buildHelperErbText()
        assertTrue(helper.contains(";MISTBELL_OCG_HELPER_V11"))
        assertTrue(helper.contains("MIN(VARSIZE(\"自己_场上\") - 1, 7)"))
        assertTrue(helper.contains("@MISTBELL_OCG_EMIT_REACT_BEGIN(ARGS_SIDE, ARG_SLOT, ARGS_REGION = \"场上\")"))
        assertTrue(helper.contains("IF ARGS_REGION == \"玩家\" || ARGS_REGION == \"事件\""))
        assertTrue(helper.contains("@MISTBELL_OCG_EMIT_REACT_TARGET(ARG_CH)"))
        assertTrue(helper.contains("@MISTBELL_OCG_EMIT_MORNING_STATE(ARGS_STAGE, ARG_CH)"))
        assertTrue(helper.contains("@MISTBELL_OCG_EMIT_PUSHDOWN_STATE(ARGS_STAGE, ARG_CH, ARG_CHANCE)"))
    }

    @Test
    fun erbPatchersSupportNewOcg2AndLegacy0911Idempotently() {
        // 04 / 02 非覆写安全短路（保留新版自定义函数）
        val newOnboard =
            "@DISPLAY_CARDS_ONBOARD()\n#DIM DYNAMIC X\nCALL SHOW_CARD()\n" +
                "@CUSTOM_NEW_HELPER()\nRETURN 1\n"
        val patchedOnboard = EraDuelErbPatcher.patchDisplayCardsOnboardErbIfNeeded(newOnboard)
        assertTrue(patchedOnboard.contains("ONBOARD_SKIP"))
        assertTrue(patchedOnboard.contains("@CUSTOM_NEW_HELPER()"))
        assertEquals(patchedOnboard, EraDuelErbPatcher.patchDisplayCardsOnboardErbIfNeeded(patchedOnboard))

        // 01.PRINT_STATE_DUEL 双锚点兜底（无 顔旗帜 与 卡片_ID == -1 短路）
        val newPrintState = "@PRINT_STATE_DUEL(卡片_ID)\n#DIM DYNAMIC L_TMP\nPRINTFORML {卡片_ID}\nRETURN 0\n"
        val patchedPrintState = EraDuelErbPatcher.patchPrintStateDuelErbIfNeeded(newPrintState)
        assertTrue(patchedPrintState.contains("PRINT_STATE_FAST"))
        assertTrue(patchedPrintState.contains("SIF 决斗模式 == 1 && 回合数 >= 1"))
        assertFalse(patchedPrintState.contains("顔旗帜"))

        // 97（盤面）同时支持 @DISPLAY_BOARD 与 3 参数 CARD_REACT("自己",OPPOSER,"玩家")
        val newBoard =
            """
            @DISPLAY_BOARD(设定旗帜)
            SIF 设定旗帜 == 2
            场地表示中 = 1
            RETURN 0
            @DUEL_PLAYER_UI(设定旗帜)
            CALL CARD_REACT("自己",选择卡片,"场上")
            CALL CARD_REACT("自己",选择卡片,"魔陷")
            CALL CARD_REACT("自己",OPPOSER,"玩家")
            RETURN 0
            """.trimIndent() + "\n"
        val patchedBoard = EraDuelErbPatcher.patchBoardErbIfNeeded(newBoard)
        assertTrue(patchedBoard.contains("MISTBELL_OCG_EMIT_REACT_BEGIN(\"自己\", 选择卡片, \"场上\")"))
        assertTrue(patchedBoard.contains("MISTBELL_OCG_EMIT_REACT_BEGIN(\"自己\", 选择卡片, \"魔陷\")"))
        assertTrue(patchedBoard.contains("MISTBELL_OCG_EMIT_REACT_BEGIN(\"自己\", OPPOSER, \"玩家\")"))
        assertTrue(patchedBoard.contains("PRINTL @OCG|REACT|END"))
        assertEquals(patchedBoard, EraDuelErbPatcher.patchBoardErbIfNeeded(patchedBoard))
    }

    @Test
    fun loadupAndScanPerfAndChainPatchersAvoidRemovedSymbolsInNewOcg2() {
        // 新版 32 / 99 / DUEL_ENEMY_TURN 不包含老版删除符号（自己_MZ_攻击诱导 / 场上→墓地）
        val newLoadupVar = "@RESET_CONT_STATUS\nSETVAR A, 0\n@RESET_CONT_NEGATE\nRETURN 0\n"
        val pVar = EraDuelLoadupPatcher.patchLoadupVarErbIfNeeded(newLoadupVar)
        assertFalse(pVar.contains("自己_MZ_攻击诱导"))

        val newCommon = "@CARD_NEGATE\nRETURN 0\n@ENSLAVE_RELEASE\nSIF 自己_MZ_束缚:0 > 0\nRETURN 0\n"
        val pCommon = EraDuelLoadupPatcher.patchCommonUtilErbIfNeeded(newCommon)
        assertFalse(pCommon.contains("场上→墓地"))
        assertTrue(pCommon.contains("对方_除_归还") || !pCommon.contains("ENSLAVE_ZERO_FAST_EXIT"))

        val newEnemy =
            "@ENEMYTURN_BASIC\nFOR カウンタ, 0, 500\n\t召唤卡片_ID = GETVAR(@\"对方_手卡:カウンタ\")\nNEXT\nRETURN 0\n"
        val pEnemy = EraDuelScanPerfPatcher.patchEnemyTurnErbIfNeeded(newEnemy)
        assertFalse(pEnemy.contains("自己_MZ_攻击诱导"))
        assertTrue(pEnemy.contains("ENEMY_SKIP_1"))

        // 新版 11.チェーン関連.ERB 允许 处理中编号 与 IF 效后_效果种 之间存在多行注释
        val newChain =
            """
            @CARD_LINKEFFECT
            CALLFORM CARD_KANPRINT(参照先, カウンタ + 上级值, 卡片ID)
            BINPUT
            VARSET RESULT_TMP
            IF RESULT == 6666
            ENDIF
            处理中编号 = カウンタ
            ; comment line 1
            ; comment line 2
            IF 效后_效果种:カウンタ == 1
            ENDIF
            RETURN 已启动
            @CARD_STANBY
            CALLFORM CARD_KANPRINT(待机_区域:カウンタ,カウンタ,待机_效果ID:カウンタ,100 + 待机_效果种:カウンタ,1)
            @CARD_ACT_MOVE
            RETURN 0
            """.trimIndent() + "\n"
        val pChain = EraDuelChainPatcher.patchChainErbIfNeeded(newChain)
        assertTrue(pChain.contains("CHAIN_OPT_FREE_1"))
        assertTrue(pChain.contains("CHAIN_EMIT_BUILD_1"))
        assertTrue(pChain.contains("CHAIN_EMIT_RESOLVE"))
        assertTrue(pChain.contains("CHAIN_EMIT_CLEAR"))
        assertTrue(pChain.contains("CHAIN_EMIT_SUMMONS"))
        assertEquals(pChain, EraDuelChainPatcher.patchChainErbIfNeeded(pChain))
    }

    @Test
    fun scenePatcherHandlesBomCardReactMorningPushdownAndXonFont() {
        val bomCardReact =
            "\uFEFF@CARD_REACT(决斗者,地点,区域)\n#DIM DYNAMIC 对象ID\n\$INPUT_LOOP\n" +
                "TARGET:1 = 5\n\tCALL SHOW_STATUS\n\tBINPUT\n\tIF RESULT == 2000\n\t\tRETURN 0\n\tENDIF\n"
        val pReact = EraOcgScenePatcher.patchCardReactErbIfNeeded(bomCardReact)
        assertTrue(pReact.contains("CALL MISTBELL_OCG_EMIT_REACT_TARGET(TARGET)"))
        assertTrue(pReact.contains("PRINTL @OCG|REACT|END"))
        assertEquals(pReact, EraOcgScenePatcher.patchCardReactErbIfNeeded(pReact))

        val morning = "@MORNING_COMMUNICATION\n#DIM DYNAMIC A\nCALL PRINT\nBINPUT\nRETURN 0\n"
        val pMorning = EraOcgScenePatcher.patchMorningEventErbIfNeeded(morning)
        assertTrue(pMorning.contains("MISTBELL_OCG_EMIT_MORNING_STATE(\"BEGIN\""))
        assertTrue(pMorning.contains("MISTBELL_OCG_EMIT_MORNING_STATE(\"STATE\""))
        assertTrue(pMorning.contains("@OCG|MORNING|END"))

        val pushdown = "@COM350\n#DIM DYNAMIC X\nBINPUT\nRETURN 1\n"
        val pPushdown = EraOcgScenePatcher.patchPushdownErbIfNeeded(pushdown)
        assertTrue(pPushdown.contains("MISTBELL_OCG_EMIT_PUSHDOWN_STATE(\"BEGIN\""))
        assertTrue(pPushdown.contains("@OCG|PUSHDOWN|END"))

        val xonFont =
            "IF !CHKFONT(\"xonFont\")\n\tPRINTL フォント読み込み失敗。fontフォルダを确认してください。\n\tRETURN 0\nENDIF\n"
        val pFont = EraOcgScenePatcher.patchXonFontErbIfNeeded(xonFont)
        assertTrue(pFont.contains("XONFONT_SILENCE_1"))
        assertFalse(pFont.contains("PRINTL フォント読み込み失敗"))
        assertTrue(pFont.contains("RETURN 0"))
        assertEquals(pFont, EraOcgScenePatcher.patchXonFontErbIfNeeded(pFont))
    }

    @Test
    fun legacy0911PatchersRemainCompatibleAndIdempotent() {
        val legacyPrintState =
            "@PRINT_STATE_DUEL(卡片_ID, 顔旗帜)\nSIF 卡片_ID == -1\nRETURN 0\nPRINTL ok\n"
        val pPs = EraDuelErbPatcher.patchPrintStateDuelErbIfNeeded(legacyPrintState)
        assertTrue(pPs.contains("SIF 顔旗帜 != 2 && 决斗模式 == 1 && 回合数 >= 1"))

        val legacyBoard =
            "@DIPLAY_BOARD(设定旗帜)\nSIF 设定旗帜 == 2\n场地表示中 = 1\nRETURN 0\n" +
                "@DUEL_PLAYER_UI(设定旗帜)\nCALL CARD_REACT(\"自己\", 选择卡片)\nRETURN 0\n"
        val pBoard = EraDuelErbPatcher.patchBoardErbIfNeeded(legacyBoard)
        assertTrue(pBoard.contains("CALL MISTBELL_OCG_EMIT_REACT_BEGIN(\"自己\", 选择卡片)"))
        assertTrue(pBoard.contains("PRINTL @OCG|REACT|END"))

        val legacyVar =
            "@RESET_CONT_STATUS\n; 自己_MZ_攻击诱导 对方_MZ_攻击诱导 自己_シャコが居る状态 自己_ノーモア效果 自己_MZ_MAX成立\n" +
                "@RESET_CONT_NEGATE\nRETURN 0\n"
        val pVar = EraDuelLoadupPatcher.patchLoadupVarErbIfNeeded(legacyVar)
        assertTrue(pVar.contains(";MISTBELL_OCG_LOADUP_VAR_V3"))
        assertEquals(pVar, EraDuelLoadupPatcher.patchLoadupVarErbIfNeeded(pVar))

        val legacyEnemy =
            "@ENEMYTURN_BASIC\n; 自己_MZ_攻击诱导 对方_魔香效果 对方_MZ_表固 对方_推进器\nRETURN 0\n"
        val pEnemy = EraDuelScanPerfPatcher.patchEnemyTurnErbIfNeeded(legacyEnemy)
        assertTrue(pEnemy.contains(";MISTBELL_OCG_ENEMY_V3"))
        assertEquals(pEnemy, EraDuelScanPerfPatcher.patchEnemyTurnErbIfNeeded(pEnemy))
    }

    @Test
    fun duelThumbnailPathNormalizationAndFallbackPatch() {
        assertTrue(
            EraDuelErbPatcher.isDuelThumbnailGraphErbPath(
                "erb/99.その他（commonなど）/画像関連/02.duel_ui_graph(キャラサムネ表示).erb",
            ),
        )
        assertTrue(
            EraDuelErbPatcher.isDuelThumbnailGraphErbPath(
                "erb/99．その他（commonなど）/画像関連/０２．duel_ui_graph（キャラサムネ表示）.erb",
            ),
        )
        assertFalse(
            EraDuelErbPatcher.isDuelThumbnailGraphErbPath(
                "erb/99.その他（commonなど）/画像関連/01.print_state_duel.erb",
            ),
        )

        val patched = EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(sampleThumbnailErb())
        assertTrue(patched.startsWith(";MISTBELL_OCG_THUMB_V11\n"))
        assertFalse(patched.contains("IF ARG == -1 && LOCAL == 10"))
        assertTrue(patched.contains("\tIF ARG == -1\n"))
        assertTrue(patched.contains("THUMB_BOARD_SKIP"))
        assertTrue(patched.contains("THUMB_MINI_SKIP"))
        assertTrue(patched.contains("SIF SRC_WIDTH <= 0"))
        assertTrue(patched.contains("THUMB_ZERO_WIDTH_GUARD"))
        assertTrue(patched.contains("GHEIGHT(GDI值) <= 0"))
        assertTrue(patched.contains("THUMB_GDRAW_GUARD_1"))
        assertTrue(patched.contains("GCREATE 21, MAX(GRAPH_SIZE, 1), MAX(GRAPH_SIZE, 1)"))
        assertTrue(patched.contains("GCREATE 1, MAX(GRAPH_SIZE, 1), MAX(GRAPH_SIZE * CROP_HEIGHT / 100, 1)"))
        assertTrue(patched.contains("GCREATE 22, MAX(GRAPH_SIZE, 1), MAX(GRAPH_SIZE * CROP_HEIGHT / 100, 1)"))
        assertTrue(patched.contains("GFILLRECTANGLE 1, 0, 0, MAX(GRAPH_SIZE, 1), MAX(GRAPH_SIZE * CROP_HEIGHT / 100, 1)"))
    }

    @Test
    fun duelThumbnailPatchIdempotentCrlfAndLegacyUpgrade() {
        val sampleErb = sampleThumbnailErb()
        val patched = EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(sampleErb)
        assertEquals(patched, EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(patched))
        assertEquals(1, Regex(";<<MB_INS:THUMB_ZERO_WIDTH_GUARD>>").findAll(patched).count())

        val crlfVariant =
            sampleErb
                .replace("GDI值", "GDI\u5024")
                .replace("\t", "\u3000")
                .replace("\n", "\r\n")
        val patchedCrlf = EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(crlfVariant)
        assertTrue(patchedCrlf.startsWith(";MISTBELL_OCG_THUMB_V11\r\n"))
        assertTrue(patchedCrlf.contains("GHEIGHT(GDI\u5024) <= 0"))
        assertTrue(patchedCrlf.contains("\u3000IF ARG == -1\r\n"))
        assertEquals(patchedCrlf, EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(patchedCrlf))

        val legacyV10WithUnfencedGuard =
            ";MISTBELL_OCG_THUMB_V10\n" +
                sampleErb.replace(
                    "\tGRAPH_SIZE = GWIDTH(GDI值)\n",
                    "\tGRAPH_SIZE = GWIDTH(GDI值)\n" +
                        "\tIF GRAPH_SIZE <= 0\n\t\tGDISPOSE 22\n\t\tGCREATE 22, 180, 54\n" +
                        "\t\tSPRITECREATE \"CROP_THUMBNAIL\", 22\n\t\tRETURN 22\n\tENDIF\n",
                )
        val upgraded = EraDuelErbPatcher.patchDuelThumbnailGraphErbIfNeeded(legacyV10WithUnfencedGuard)
        assertTrue(upgraded.startsWith(";MISTBELL_OCG_THUMB_V11\n"))
        assertFalse(upgraded.contains(";MISTBELL_OCG_THUMB_V10"))
        assertFalse(upgraded.contains("GCREATE 22, 180, 54"))
        assertEquals(1, Regex(";<<MB_INS:THUMB_ZERO_WIDTH_GUARD>>").findAll(upgraded).count())
    }

    @Test
    fun duelThumbnailPatchPreservesBomAndSkipsTwChannel() {
        val thumbPath = "erb/99.その他（commonなど）/画像関連/02.duel_ui_graph(キャラサムネ表示).erb"
        val rawErb = "\uFEFF" + sampleThumbnailErb()

        val ocgPatchedBytes =
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = thumbPath,
                rawBytes = rawErb.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERAOCG,
            )
        assertNotNull(ocgPatchedBytes)
        val bytes = ocgPatchedBytes!!
        assertEquals(0xEF.toByte(), bytes[0])
        assertEquals(0xBB.toByte(), bytes[1])
        assertEquals(0xBF.toByte(), bytes[2])
        val decoded = String(bytes, Charsets.UTF_8)
        assertTrue(decoded.contains(";MISTBELL_OCG_THUMB_V11"))
        assertTrue(decoded.contains("IF ARG == -1\n"))
        assertTrue(decoded.contains("IF GRAPH_SIZE <= 0"))

        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = thumbPath,
                rawBytes = rawErb.toByteArray(Charsets.UTF_8),
                profile = EraGameProfile.ERATW,
            ),
        )
    }

    @Test
    fun duelThumbnailPatchWrittenIntoEngineZipAndDirPack() {
        EraGameProfileDetector.clearCache()
        val rawErb = "\uFEFF" + sampleThumbnailErb()
        val srcZip = temporary.newFile("eraocg2_src.zip")
        val thumbEntryName = "ERB/99.その他（Commonなど）/画像関連/02.DUEL_UI_GRAPH(キャラサムネ表示).ERB"
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("CSV/GameBase.csv"))
            zos.write("コード,7153\nタイトル,eraOCGⅡ\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("ERB/10.デュエル関連/01.デュエルシステム回り/DUEL.ERB"))
            zos.write("@DUEL_SYSTEM\nRETURN 0\n".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(thumbEntryName))
            zos.write(rawErb.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        srcZip.writeBytes(bos.toByteArray())

        val cacheDir = temporary.newFolder("engine_cache")
        val patchedZip = EraCustomCharaStore.patchZipBeforeEngineStart(srcZip, cacheDir)
        assertTrue(patchedZip.name.endsWith("_v${EraCustomCharaStore.PATCH_REVISION}.zip"))
        ZipFile(patchedZip).use { zf ->
            val entry = zf.getEntry(thumbEntryName)
            assertNotNull(entry)
            val entryText = zf.getInputStream(entry!!).readBytes().toString(Charsets.UTF_8)
            assertTrue(entryText.contains(";MISTBELL_OCG_THUMB_V11"))
            assertTrue(entryText.contains("THUMB_ZERO_WIDTH_GUARD"))
            assertTrue(entryText.contains("IF GRAPH_SIZE <= 0"))
        }

        val wsDir = temporary.newFolder("eraocg2_ws")
        File(wsDir, "CSV").mkdirs()
        File(wsDir, "CSV/GameBase.csv").writeText("コード,7153\nタイトル,eraOCGⅡ\n")
        File(wsDir, "ERB/10.デュエル関連/01.デュエルシステム回り").mkdirs()
        File(wsDir, "ERB/10.デュエル関連/01.デュエルシステム回り/DUEL.ERB").writeText("@DUEL_SYSTEM\nRETURN 0\n")
        val wsThumb = File(wsDir, thumbEntryName)
        wsThumb.parentFile?.mkdirs()
        wsThumb.writeText(rawErb, Charsets.UTF_8)

        EraCustomCharaStore.patchWorkspaceScriptsIfNeeded(wsDir.absolutePath)
        assertTrue(wsThumb.readText(Charsets.UTF_8).contains("THUMB_ZERO_WIDTH_GUARD"))

        val packedZip =
            EraGamePackager(cacheDir).pack(
                EraGameInstall("eraOCG2", wsDir, importedAtEpochMillis = 123456L, fileCount = 3),
            )
        assertTrue(packedZip.name.contains("-p${EraCustomCharaStore.PATCH_REVISION}.zip"))
    }

    private fun sampleThumbnailErb(): String =
        """
        |@PREPARE_DUEL_PLAYBOARD(ARG)
        |${"\t"}#DIM DYNAMIC SRC_WIDTH
        |${"\t"}#DIM DYNAMIC SRC_HEIGHT
        |${"\t"}SRC_WIDTH = GWIDTH(6010)
        |${"\t"}GCREATE 6020, SRC_WIDTH, SRC_HEIGHT
        |${"\t"}GCREATE 6021, SRC_WIDTH, SRC_HEIGHT
        |${"\t"}RETURN 0
        |@PREPARE_DUEL_THUMBNAIL(ARG, LOCAL, LOCAL:1)
        |${"\t"}#DIM DYNAMIC GDI值
        |${"\t"}#DIM DYNAMIC GRAPH_SIZE
        |${"\t"}#DIM DYNAMIC CROP_HEIGHT = 30
        |${"\t"}IF ARG == -1 && LOCAL == 10
        |${"\t"}${"\t"}GDISPOSE 22
        |${"\t"}${"\t"}GCREATE 22, 180, 180 * CROP_HEIGHT / 100
        |${"\t"}${"\t"}SPRITECREATE "CROP_THUMBNAIL", 22
        |${"\t"}${"\t"}RETURN 22
        |${"\t"}ENDIF
        |${"\t"}GRAPH_SIZE = GWIDTH(GDI值)
        |${"\t"}GCREATE 21, GRAPH_SIZE, GRAPH_SIZE
        |${"\t"}GDRAWSPRITE GDI值, 21, 0, 0, GRAPH_SIZE, GRAPH_SIZE * CROP_HEIGHT / 100
        |${"\t"}GCREATE 1, GRAPH_SIZE, GRAPH_SIZE * CROP_HEIGHT / 100
        |${"\t"}GFILLRECTANGLE 1, 0, 0, GRAPH_SIZE, GRAPH_SIZE * CROP_HEIGHT / 100
        |${"\t"}GCREATE 22, GRAPH_SIZE, GRAPH_SIZE * CROP_HEIGHT / 100
        |${"\t"}RETURN 22
        |
        """.trimMargin()
}
