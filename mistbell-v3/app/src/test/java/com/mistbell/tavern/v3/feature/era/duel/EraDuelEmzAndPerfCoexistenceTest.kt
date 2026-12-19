@file:Suppress("MagicNumber", "MaxLineLength", "LongMethod")

package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.EraCustomCharaStore
import com.mistbell.tavern.v3.feature.era.EraGameProfile
import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ui.EraScreenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EraDuelEmzAndPerfCoexistenceTest {
    @get:Rule
    val temporary = TemporaryFolder()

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
            button = TurnButton(value = value, generation = 1L, isInteger = value.toIntOrNull() != null),
            label = label,
        )

    @Test
    fun deckErhIsPatchedOnlyForEraOcgAndWorkspacePassThroughWorks() {
        assertEquals(61, EraCustomCharaStore.PATCH_REVISION)

        val deckErh =
            readRealOrSynthetic("10.デュエル関連/DECK.ERH") {
                """
                #DIM 自己_场上, 6
                #DIM 对方_场上, 6
                #DIM 自己_MZ_攻, 6
                #DIM 对方_MZ_攻, 6
                #DIM 自己_魔陷, 6
                #DIM 对方_魔陷, 6
                """.trimIndent() + "\n"
            }

        val rawBytes = deckErh.toByteArray(Charsets.UTF_8)
        assertNull(
            EraCustomCharaStore.patchErbBytesIfNeeded(
                pathLower = "erb/10.デュエル関連/deck.erh",
                rawBytes = rawBytes,
                profile = EraGameProfile.ERATW,
            ),
        )

        val patched =
            patchOcgOnceAndAssertIdempotent(
                label = "DECK.ERH",
                pathLower = "erb/10.デュエル関連/deck.erh",
                source = deckErh,
            )
        assertTrue(patched.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(Regex("""自己_场上\s*,\s*8\b""").containsMatchIn(patched))
        assertTrue(Regex("""对方_场上\s*,\s*8\b""").containsMatchIn(patched))
        assertTrue(Regex("""自己_魔陷\s*,\s*6\b""").containsMatchIn(patched))
        assertTrue(Regex("""对方_魔陷\s*,\s*6\b""").containsMatchIn(patched))

        val ocgDir = temporary.newFolder("ocg_workspace_erh")
        File(ocgDir, "CSV").mkdirs()
        File(ocgDir, "CSV/GameBase.csv").writeText("コード,7153\nタイトル,eraOCGⅡ\n")
        File(ocgDir, "ERB/10.デュエル関連/01.デュエルシステム回り").mkdirs()
        File(ocgDir, "ERB/10.デュエル関連/01.デュエルシステム回り/DUEL.ERB").writeText("@DUEL_SYSTEM\nRETURN 0\n")
        val wsDeckErh = File(ocgDir, "ERB/10.デュエル関連/DECK.ERH")
        wsDeckErh.writeText("#DIM 自己_场上, 6\n#DIM 对方_场上, 6\n#DIM 自己_魔陷, 6\n")

        EraCustomCharaStore.patchWorkspaceScriptsIfNeeded(ocgDir.absolutePath)
        val wsPatched = wsDeckErh.readText()
        assertTrue(wsPatched.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(wsPatched.contains("#DIM 自己_场上, 8"))
        assertTrue(wsPatched.contains("#DIM 自己_魔陷, 6"))
        assertTrue(File(ocgDir, "ERB/${EraDuelPatchBase.HELPER_ERB_FILENAME}").isFile)
    }

    @Test
    fun sevenSlotProtocolParsingAttackTargetAndExModelWorkEndToEnd() {
        val lines =
            listOf(
                line(1L, "@DUEL|BEGIN|2|1|M1|0|0|0|0|0|0|0|0|0|0|0|0"),
                line(2L, "@DUEL|PLAYER|S|8000|35|5|0|0|15|-1|0|0|0|21|0|0|0|0|游星"),
                line(3L, "@DUEL|PLAYER|O|8000|35|5|0|0|15|-1|0|0|0|21|0|0|0|0|对手"),
                line(4L, "@DUEL|MZ|S|2|1001|1001|0|1|0|0|1|0|1|4|1800|1200|1800|1200|0|-1|0|0|0|0|0|0|0|1|1|1|0|0|主区怪"),
                line(5L, "@DUEL|MZ|S|5|50001|50001|0|1|0|0|7|0|2|2|2400|0|2400|0|0|-1|0|0|0|0|0|0|0|1|1|1|0|0|左EX连接怪"),
                line(6L, "@DUEL|MZ|O|6|50002|50002|0|1|0|0|4|0|1|8|3000|2500|3000|2500|0|-1|0|0|0|0|0|0|0|0|0|0|0|0|右EX融合怪"),
                line(7L, "@DUEL|END"),
            )

        val snap = EraDuelProtocolParser.parseLatestSnapshot(lines)
        assertNotNull(snap)
        snap!!
        assertEquals(TOTAL_MONSTER_SLOT_COUNT, snap.selfMonsters.size)
        assertEquals(TOTAL_MONSTER_SLOT_COUNT, snap.oppMonsters.size)
        assertEquals(MAIN_MONSTER_SLOT_COUNT, snap.selfMainMonsters.size)
        assertEquals(MAIN_MONSTER_SLOT_COUNT, snap.oppMainMonsters.size)

        assertFalse(snap.selfMonsters[2].isExZone)
        assertTrue(snap.selfMonsters[EX_LEFT_SLOT].isExZone)
        assertTrue(snap.oppMonsters[EX_RIGHT_SLOT].isExZone)

        assertEquals(50001, snap.sharedLeftEx?.cardId)
        assertTrue(snap.sharedLeftEx!!.isSelf)
        assertEquals(50002, snap.sharedRightEx?.cardId)
        assertFalse(snap.sharedRightEx!!.isSelf)

        val awaitingInt =
            TurnAwaiting(
                inputType = "IntValue",
                waitDurationMs = null,
                waitDisplayTime = false,
                waitTimeUpMessage = null,
                waitTimedOut = false,
                endedTerminal = null,
            )

        val atkLines = lines + line(10L, "@DUEL|ATTACK_TARGET|5|50001")
        val atkButtons =
            listOf(
                btn("5006", "右EX融合怪"),
                btn("100", "取消"),
            )
        val atkUiState =
            EraDuelProtocolParser.resolveDuelUiState(
                lines = atkLines,
                minValidLineUid = 7L,
                allButtons = atkButtons,
                awaiting = awaitingInt,
                screenKind = EraScreenKind.CONTENT,
                lastKnownSnapshot = snap,
            )
        assertTrue(atkUiState.overlay is EraDuelUiOverlay.AttackTarget)
        val atkOverlay = (atkUiState.overlay as EraDuelUiOverlay.AttackTarget).state
        assertEquals(EX_LEFT_SLOT, atkOverlay.attackerSlot)
        assertTrue(EX_RIGHT_SLOT in atkOverlay.validOppSlots)
        assertEquals("5006", atkOverlay.targetButtonsBySlot[EX_RIGHT_SLOT]?.button?.value)

        val inspectLines = lines + line(20L, "@DUEL|INSPECT|FIELD|50001|50001|0|S|场上|5")
        val inspectUiState =
            EraDuelProtocolParser.resolveDuelUiState(
                lines = inspectLines,
                minValidLineUid = 7L,
                allButtons = listOf(btn("100", "返回")),
                awaiting = awaitingInt,
                screenKind = EraScreenKind.CONTENT,
                lastKnownSnapshot = snap,
            )
        assertTrue(inspectUiState.overlay is EraDuelUiOverlay.CardInspector)
        val inspectOverlay = (inspectUiState.overlay as EraDuelUiOverlay.CardInspector).detail
        assertTrue(inspectOverlay.headerTitle.contains("左 EX 怪兽区"))

        val leftExOffset = monsterSlotNormalizedOffset(EX_LEFT_SLOT, isSelf = true, isLandscape = true)
        val rightExOffset = monsterSlotNormalizedOffset(EX_RIGHT_SLOT, isSelf = false, isLandscape = true)
        assertEquals(0.475f, leftExOffset.y, 0.001f)
        assertEquals(0.475f, rightExOffset.y, 0.001f)
        assertTrue(leftExOffset.x < rightExOffset.x)
    }

    @Test
    fun loadup31And32PerfPatchesCoexistWithEmzAndRemainIdempotent() {
        val raw31 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/31.情報更新(Loadup) （新）.ERB") {
                """
                @CARD_LOADUP
                FOR カウンタ, 0, 5
                	SIF 自己_场上:カウンタ == -1
                		CONTINUE
                	自己_MZ_胸追:カウンタ = 0
                NEXT
                RETURN 0
                @CONTINUOUS_EFFECT
                ; 自己_ＨＶＣ MZ_MAX成立 _底盘 艾克佐迪亚启动 邪神变动
                RETURN 0
                """.trimIndent() + "\n"
            }
        val patched31 =
            patchOcgOnceAndAssertIdempotent(
                label = "31.情報更新",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/31.情報更新(loadup) （新）.erb",
                source = raw31,
            )
        assertTrue("31 must keep Loadup perf tag", patched31.contains(";MISTBELL_OCG_LOADUP_V3"))
        assertTrue("31 must receive EMZ tag via stage-2", patched31.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("31 must keep MISTBELL_ZONE_LIMIT optimization", patched31.contains("MISTBELL_ZONE_LIMIT"))
        assertTrue(
            "31 must expand monster loops to 0, 7",
            patched31.contains("FOR カウンタ, 0, 7") || patched31.contains("FOR カウンタ,0,7"),
        )

        val raw32 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/32.情報更新(Loadup) _VAR.ERB") {
                """
                @RESET_CONT_STATUS
                ; シャコが居る状态 ノーモア效果 MZ_MAX成立 MZ_攻诱 山处
                RETURN 0
                @RESET_CONT_EFFECT
                FOR カウンタ, 0, 5
                	自己_场上:カウンタ = -1
                NEXT
                RETURN 0
                @RESET_CONT_NEGATE
                RETURN 0
                """.trimIndent() + "\n"
            }
        val patched32 =
            patchOcgOnceAndAssertIdempotent(
                label = "32.情報更新_VAR",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/32.情報更新(loadup) _var.erb",
                source = raw32,
            )
        assertTrue("32 must keep LoadupVar perf tag", patched32.contains(";MISTBELL_OCG_LOADUP_VAR_V3"))
        assertTrue("32 must receive EMZ tag via stage-2", patched32.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("32 must guard spell/trap with IF カウンタ < 5", patched32.contains("IF カウンタ < 5"))
        assertTrue("32 must expand empty-slot reset loop to 0, 8", patched32.contains("FOR カウンタ, 0, 8"))
    }

    @Test
    fun scanPerfAndChainAndTurnAndCommonPatchesCoexistWithEmzOnRealErbs() {
        // 1. 08.カード移動系汎用.ERB
        val raw08 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.ERB") {
                """
                @CARD_EX_SUMMON(决斗者,出处,地点)
                #DIMS DYNAMIC 决斗者
                IF 怪兽数(决斗者) >= 5
                	CALL CARD_ADD_GY_BASIC(决斗者,"场上")
                ENDIF
                召唤先 = 当前场上(决斗者)
                RETURN 0
                @CARD_EXDECK(决斗者,ルーチン状态)
                #DIM DYNAMIC 衍生物保存,10
                FOR カウンタ,0,纸堆最大值
                	VARSET 召唤可能
                	CALLFORM CARD_KANPRINT("额外卡组",カウンタ,自己_额外卡组:カウンタ)
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p08 =
            patchOcgOnceAndAssertIdempotent(
                label = "08.カード移動系汎用",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/08.カード移動系汎用.erb",
                source = raw08,
            )
        assertTrue("08 must keep MOVE perf tag", p08.contains(";MISTBELL_OCG_MOVE_V3"))
        assertTrue("08 must keep EMZ tag", p08.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(
            "08 must keep EXDECK perf optimization",
            p08.contains("EXDECK_SCAN_FAST") || p08.contains("MISTBELL_EX_COUNT") || p08.contains("MOVE_ZOPEN_"),
        )
        assertTrue("08 must inject EMZ_EX_HOIST", p08.contains("EMZ_EX_HOIST"))
        assertTrue("08 must inject MISTBELL_RESOLVE_EX_SLOT", p08.contains("MISTBELL_RESOLVE_EX_SLOT"))
        assertTrue("08 must lock full-field GY send to 0..4", p08.contains("效果条件固定:0 = 0"))

        // 2. 21.カード誘発効果.ERB
        val raw21 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード誘発効果.ERB") {
                """
                @CARD_ATKEFFECT(决斗者,战斗后旗帜)
                FOR カウンタ, 0, 5
                	SIF GETVAR(@"%决斗者%_场上:カウンタ") == -1
                		CONTINUE
                NEXT
                FOR カウンタ, 0, 纸堆最大值
                	SIF GETVAR(@"%决斗者%_手卡:カウンタ") == -1
                		CONTINUE
                	卡片_ID = GETVAR(@"%决斗者%_手卡:カウンタ")
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p21 =
            patchOcgOnceAndAssertIdempotent(
                label = "21.カード誘発効果",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/21.カード誘発効果.erb",
                source = raw21,
            )
        assertTrue("21 must keep TRIGGER perf tag", p21.contains(";MISTBELL_OCG_TRIGGER_V3"))
        assertTrue("21 must keep EMZ tag", p21.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("21 must keep zero-empty-scan optimization", p21.contains("MISTBELL_ZONE_LIMIT"))

        // 3. 11.チェーン関連.ERB
        val raw11 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/11.チェーン関連.ERB") {
                """
                @CARD_LINKEFFECT(决斗者,区域,地点)
                #DIM DYNAMIC 待機效果在
                参照先 = "场上"
                搜索范围 = 5
                CALLFORM CARD_KANPRINT(参照先, カウンタ + 上级值, 卡片ID)
                BINPUT
                IF RESULT == 6666
                ENDIF
                处理中编号 = カウンタ
                IF 效后_效果种:カウンタ == 1
                ENDIF
                RETURN 已启动
                @FINAL_SUMMON_TARGET
                RETURNF 5
                @CARD_STANBY
                RETURN 0
                @CARD_ACT_MOVE
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p11 =
            patchOcgOnceAndAssertIdempotent(
                label = "11.チェーン関連",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/11.チェーン関連.erb",
                source = raw11,
            )
        assertTrue("11 must keep CHAIN perf tag", p11.contains(";MISTBELL_OCG_CHAIN_V10"))
        assertTrue("11 must keep EMZ tag", p11.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("11 must keep chain fast scan/emit hooks", p11.contains("CHAIN_EMIT_"))
        assertTrue("11 must update search range to 7", p11.contains("搜索范围 = 7"))

        // 4. 30.ターン進行.ERB
        val raw30 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/30.ターン進行.ERB") {
                """
                @CARD_GAMELOADUP
                自己_战斗卡片 = 5
                对方_战斗卡片 = 5
                VARSET 自己_魔_装, 5
                RETURN 0
                @CARD_STARTUP
                IF 回合玩家 == "对方"
                	回合玩家 = 自己
                ELSEIF 回合玩家 == "自己"
                	回合玩家 = 对方
                ENDIF
                FOR カウンタ, 0, 5
                	SIF 自己_场上:カウンタ == -1
                		CONTINUE
                NEXT
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p30 =
            patchOcgOnceAndAssertIdempotent(
                label = "30.ターン進行",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/30.ターン進行.erb",
                source = raw30,
            )
        assertTrue("30 must keep TURN perf tag", p30.contains(";MISTBELL_OCG_TURN_V4"))
        assertTrue("30 must keep EMZ tag", p30.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(
            "30 must keep turn sync / fast reset optimization",
            p30.contains("TURN_SYNC") || p30.contains("TURN_RESET_FIELD") || p30.contains("TURN_STARTUP_HAND"),
        )
        assertTrue("30 must set combat sentinel to 7", p30.contains("自己_战斗卡片 = 7"))
        assertTrue("30 must set equip sentinel to 7", p30.contains("VARSET 自己_魔_装, 7"))

        // 5. 99.汎用処理いろいろ.ERB
        val raw99 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/99.汎用処理いろいろ.ERB") {
                """
                @SET_FIELD_INFO
                SIF 地点 == 5
                	RETURN 0
                RETURN 0
                @ENSLAVE_RELEASE
                #DIM DYNAMIC カウンタ
                FOR カウンタ, 0, 5
                	SIF 自己_MZ_束缚:カウンタ != -1
                		PRINTL X
                NEXT
                RETURN 0
                ; 自己_MZ_束缚 对方_MZ_束缚 自己_魔_束缚 对方_魔_束缚 自己_除_归还 对方_除_归还
                """.trimIndent() + "\n"
            }
        val p99 =
            patchOcgOnceAndAssertIdempotent(
                label = "99.汎用処理いろいろ",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/99.汎用処理いろいろ.erb",
                source = raw99,
            )
        assertTrue("99 must keep COMMON perf tag", p99.contains(";MISTBELL_OCG_COMMON_V3"))
        assertTrue("99 must keep EMZ tag", p99.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(
            "99 must upgrade ENSLAVE_ZERO_FAST_EXIT to VARSIZE",
            p99.contains("MATCH(自己_MZ_束缚, -1) == VARSIZE(\"自己_MZ_束缚\")"),
        )
        assertFalse(
            "99 must not leave == 5 guard on 8-slot MZ_束缚",
            p99.contains("MATCH(自己_MZ_束缚, -1) == 5"),
        )

        // 6. 00.カードフィルタ.ERB
        val raw00 =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.ERB") {
                """
                @CARD_FILTER_BASIC(决斗者,原参照先,区域,地点,翻页数,检查旗帜,卡片ID)
                参照先 = "场上"
                搜索范围 = 5
                RETURN 0
                ;――――――――――――――――――――――――――
                @CARD_FILTER_SET
                RETURN 0
                @CARD_S_FILTER_SET(决斗者,参照先)
                #DIM DYNAMIC カウンタ
                SIF 参照先 == ""
                	RETURN 0
                RETURN 0
                """.trimIndent() + "\n"
            }
        val p00 =
            patchOcgOnceAndAssertIdempotent(
                label = "00.カードフィルタ",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/フィルタ関連/00.カードフィルタ.erb",
                source = raw00,
            )
        assertTrue("00 must keep FILTER perf tag", p00.contains(";MISTBELL_OCG_FILTER_V1"))
        assertTrue("00 must keep EMZ tag", p00.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("00 must keep S_FILTER_FAST_EXIT", p00.contains("S_FILTER_FAST_EXIT"))
        assertTrue("00 must upgrade field search range to 7", p00.contains("搜索范围 = 7"))

        // 7. DUEL_ENEMY_TURN.ERB
        val rawEnemy =
            readRealOrSynthetic("10.デュエル関連/01.デュエルシステム回り/DUEL_ENEMY_TURN.ERB") {
                """
                @ENEMYTURN_BASIC
                FOR カウンタ, 0, 5
                	SIF 对方_场上:カウンタ == -1
                		CONTINUE
                NEXT
                FOR カウンタ, 0, 纸堆最大值
                	SIF GETVAR(@"对方_手卡:カウンタ") == -1
                		CONTINUE
                	召唤卡片_ID = GETVAR(@"对方_手卡:カウンタ")
                NEXT
                VARSET 攻击元, 5
                RETURN 0
                """.trimIndent() + "\n"
            }
        val pEnemy =
            patchOcgOnceAndAssertIdempotent(
                label = "DUEL_ENEMY_TURN",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/duel_enemy_turn.erb",
                source = rawEnemy,
            )
        assertTrue("DUEL_ENEMY_TURN must keep ENEMY perf tag", pEnemy.contains(";MISTBELL_OCG_ENEMY_V3"))
        assertTrue("DUEL_ENEMY_TURN must keep EMZ tag", pEnemy.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue(
            "DUEL_ENEMY_TURN must keep perf fast-exit/skip",
            pEnemy.contains("MISTBELL_ZONE_LIMIT") || pEnemy.contains("ENEMY_SKIP_") || pEnemy.contains("ENEMY_ZOPEN_"),
        )
        assertTrue(
            "DUEL_ENEMY_TURN must upgrade attack sentinel to 7",
            pEnemy.contains("VARSET 攻击元, 7") || pEnemy.contains("攻击元 = 7"),
        )

        // 8. 98.デュエル用現在値.ERB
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
                @已发动_1(决斗者,卡片ID)
                #FUNCTION
                ; 自己_已发动效果_1 自己_发动カウンタ_1 对方_已发动效果_1 对方_发动カウンタ_1 灰流丽检查 诱发已选择
                RETURNF 0
                """.trimIndent() + "\n"
            }
        val p98 =
            patchOcgOnceAndAssertIdempotent(
                label = "98.デュエル用現在値",
                pathLower = "erb/10.デュエル関連/01.デュエルシステム回り/効果汎用/98.デュエル用現在値.erb",
                source = raw98,
            )
        assertTrue("98 must keep CURVAL perf tag", p98.contains(";MISTBELL_OCG_CURVAL_V2"))
        assertTrue("98 must keep EMZ tag", p98.contains(";MISTBELL_OCG_EMZ_V5"))
        assertTrue("98 must keep FINDELEMENT fast lookup", p98.contains("FINDELEMENT("))
        assertTrue("98 must inject @当前EX空槽", p98.contains("@当前EX空槽"))
        assertTrue("98 must inject @MISTBELL_RESOLVE_EX_SLOT", p98.contains("@MISTBELL_RESOLVE_EX_SLOT"))

        // 9. 04.DISPLAY_CARDS_ONBOARD.ERB & 01.PRINT_STATE_DUEL.ERB
        val rawOnboard =
            readRealOrSynthetic("99.その他（Commonなど）/画像関連/04.DISPLAY_CARDS_ONBOARD.ERB") {
                "@DISPLAY_CARDS_ONBOARD()\n#DIM DYNAMIC X\nCALL SHOW_CARD()\nRETURN 0\n"
            }
        val pOnboard =
            patchOcgOnceAndAssertIdempotent(
                label = "04.DISPLAY_CARDS_ONBOARD",
                pathLower = "erb/99.その他（commonなど）/画像関連/04.display_cards_onboard.erb",
                source = rawOnboard,
            )
        assertTrue("DISPLAY_CARDS_ONBOARD must keep ONBOARD_SKIP", pOnboard.contains("ONBOARD_SKIP"))

        val rawPrintState =
            readRealOrSynthetic("99.その他（Commonなど）/画像関連/01.PRINT_STATE_DUEL.ERB") {
                "@PRINT_STATE_DUEL(卡片_ID)\nSIF 卡片_ID == -1\n\tRETURN 0\nRETURN 0\n"
            }
        val pPrintState =
            patchOcgOnceAndAssertIdempotent(
                label = "01.PRINT_STATE_DUEL",
                pathLower = "erb/99.その他（commonなど）/画像関連/01.print_state_duel.erb",
                source = rawPrintState,
            )
        assertTrue("PRINT_STATE_DUEL must keep PRINT_STATE_FAST", pPrintState.contains("PRINT_STATE_FAST"))
    }
}
