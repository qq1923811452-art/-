package com.mistbell.tavern.v3.feature.era.duel

import com.mistbell.tavern.v3.feature.era.engine.TurnAwaiting
import com.mistbell.tavern.v3.feature.era.engine.TurnButton
import com.mistbell.tavern.v3.feature.era.engine.TurnButtonItem
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayEntry
import com.mistbell.tavern.v3.feature.era.engine.TurnDisplayLine
import com.mistbell.tavern.v3.feature.era.engine.TurnPrintSegment
import com.mistbell.tavern.v3.feature.era.ocg.EraOcgSceneParser
import com.mistbell.tavern.v3.feature.era.ocg.OcgSpecialSceneType
import com.mistbell.tavern.v3.feature.era.ocg.OcgTouchActionTab
import com.mistbell.tavern.v3.feature.era.ocg.OcgTouchBodyPart
import com.mistbell.tavern.v3.feature.era.ui.EraHud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EraDuelAndOcgFixesTest {
    private val awaitingInt =
        TurnAwaiting(
            inputType = "IntValue",
            waitDurationMs = null,
            waitDisplayTime = false,
            waitTimeUpMessage = null,
            waitTimedOut = false,
            endedTerminal = null,
        )

    private fun line(
        uid: Long,
        text: String,
    ): TurnDisplayLine =
        TurnDisplayLine(
            uid = uid,
            entries =
                listOf(
                    TurnDisplayEntry(
                        segments = listOf(TurnPrintSegment(text, null, false, false, false, false, false)),
                        button = null,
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
            button = TurnButton(value = value, isInteger = value.toIntOrNull() != null, generation = 1L),
            label = label,
        )

    private fun sampleMonster(
        cardId: Int,
        name: String,
    ): DuelMonsterSlot =
        DuelMonsterSlot(
            isSelf = true,
            slot = 0,
            cardId = cardId,
            artId = cardId,
            altArt = 0,
            position = 1,
            hidden = false,
            locked = false,
            kindId = 1,
            splitId = 0,
            attributeId = 1,
            level = 4,
            atk = 1600,
            def = 1200,
            baseAtk = 1600,
            baseDef = 1200,
            isTuner = false,
            xyzMaterials = -1,
            magicCounter = 0,
            evilCounter = 0,
            customCounter = 0,
            negated = false,
            cannotActivate = false,
            berserk = false,
            touchable = true,
            canActivate = true,
            canAttack = true,
            attacksLeft = 1,
            maxPart = false,
            renamed = false,
            name = name,
        )

    private fun sampleSnapshot(monster: DuelMonsterSlot): EraDuelSnapshot =
        EraDuelSnapshot(
            lineUid = 10L,
            turn = 2,
            isSelfTurn = true,
            phase = DuelPhase.MAIN1,
            modeFlag = 0,
            bottomTab = 0,
            pageOffset = 0,
            self = DuelPlayerSummary("玩家", 8000, 5, 30, 15, 2, 0),
            opponent = DuelPlayerSummary("对手", 8000, 5, 30, 15, 0, 0),
            selfMonsters = listOf(monster),
            oppMonsters = emptyList(),
            selfSpellTraps = emptyList(),
            oppSpellTraps = emptyList(),
            bottomCards = emptyList(),
            extraActivatable = false,
            gyActivatable = false,
            handActivatable = true,
            chainMode = 0,
            shortNameMode = false,
            isRidingDuel = false,
            ridingBoostReady = false,
            debugEnabled = false,
            isEraEventDuel = false,
        )

    @Test
    fun choiceOptionResolverDeduplicatesAndMatchesProtocolAndSnapshotArt() {
        val turnSlice =
            listOf(
                line(1L, "@DUEL|CHOICE_OPT|100|1455|手卡"),
                line(2L, "【确认召唤诱发效果】"),
            )
        val meta = EraDuelChoiceOptionResolver.parseChoiceOptionMeta(turnSlice)
        assertEquals(1455 to "手卡", meta["100"])

        val snapshot = sampleSnapshot(sampleMonster(1370, "希特莉丝之虫惑魔"))
        val rawItems =
            listOf(
                btn("100", "[手卡] 灰流丽 - 无效检索"),
                btn("100", "[手卡] 灰流丽 - 无效检索"),
                btn("0", "希特莉丝之虫惑魔：发动陷阱洞检索"),
            )
        val resolved = EraDuelChoiceOptionResolver.resolveChoiceOptions(rawItems, meta, snapshot)
        assertEquals(2, resolved.size)
        assertEquals(1455, resolved[0].cardId)
        assertEquals("灰流丽", resolved[0].displayTitle)
        assertEquals("无效检索", resolved[0].effectSummary)
        assertEquals("手卡", resolved[0].zoneTag)
        assertEquals(1370, resolved[1].cardId)
        assertEquals("希特莉丝之虫惑魔", resolved[1].displayTitle)
        assertEquals("发动陷阱洞检索", resolved[1].effectSummary)
        assertEquals("己方场上", resolved[1].zoneTag)
    }

    @Test
    fun chainPromptDeduplicatesRepeatedTriggerOptionsAndClearsOnChainClear() {
        val lines =
            listOf(
                line(1L, "@DUEL|CHAIN_BEGIN|BUILD|0|1|0"),
                line(2L, "@DUEL|CHAIN_LINK|1|S|手卡|0|1455|1455|0|0|灰流丽"),
                line(3L, "@DUEL|CHAIN_END"),
                line(4L, "@DUEL|CHAIN_OPT|100|1455|手卡"),
            )
        val active = EraDuelChainParser.parseActiveChain(lines, boardSnapshotUid = 0L)
        assertNotNull(active)

        val prompt =
            EraDuelChainParser.tryBuildChainPrompt(
                turnSlice = lines,
                allButtons =
                    listOf(
                        btn("100", "灰流丽"),
                        btn("100", "灰流丽"),
                        btn("9999", "确定发动"),
                        btn("6666", "卡效发动设置:(ON)"),
                    ),
                activeChain = active,
            )
        assertNotNull(prompt)
        assertEquals(1, prompt!!.optionCards.size)
        assertEquals(1455, prompt.optionCards[0].cardId)

        val clearedLines = lines + line(5L, "@DUEL|CHAIN_CLEAR")
        assertNull(EraDuelChainParser.parseActiveChain(clearedLines, boardSnapshotUid = 0L))
    }

    @Test
    fun noiseTriggerHeaderAndPerfMetricsToggleBehaveCorrectly() {
        assertTrue(EraDuelChoiceOptionResolver.isNoiseTriggerHeader("【确认召唤诱发效果】"))
        assertTrue(EraDuelChoiceOptionResolver.isNoiseTriggerHeader("— 【确认诱发效果】 —"))
        assertFalse(EraDuelChoiceOptionResolver.isNoiseTriggerHeader("灰流丽 发动效果"))

        EraDuelPerfMetrics.reset()
        EraDuelPerfMetrics.enabled = false
        EraDuelPerfMetrics.measure("test_disabled") { 42 }
        assertTrue(EraDuelPerfMetrics.snapshot().isEmpty())

        EraDuelPerfMetrics.enabled = true
        try {
            val v = EraDuelPerfMetrics.measure("test_enabled") { 123 }
            assertEquals(123, v)
            val snap = EraDuelPerfMetrics.snapshot()["test_enabled"]
            assertNotNull(snap)
            assertEquals(1L, snap!!.count)
        } finally {
            EraDuelPerfMetrics.enabled = false
            EraDuelPerfMetrics.reset()
        }
    }

    private fun sampleIntimateButtons(): List<TurnButtonItem> =
        listOf(
            btn("60", "正常位"),
            btn("61", "后背位"),
            btn("65", "骑乘位"),
            btn("67", "面对面座位"),
            btn("312", "吻上去"),
            btn("310", "摸屁股"),
            btn("313", "胸爱抚"),
            btn("314", "爱抚"),
            btn("315", "拥抱"),
            btn("316", "手指插入"),
            btn("317", "素股"),
            btn("318", "乳交"),
            btn("319", "足交"),
            btn("320", "确认状态"),
            btn("850", "取回主导位"),
            btn("851", "解除推倒"),
            btn("900", "<上次调教指令: 吻上去>"),
            btn("2003", "▼[+][MASTER]"),
            btn("2004", "▼[-][TARGET]"),
        )

    @Test
    fun normalPositionAndHighCountIntimateStayInOcgCardReactWithoutDroppingCommands() {
        val buttons = sampleIntimateButtons()
        val lines =
            listOf(
                line(1L, "@OCG|REACT|BEGIN|1370|1370|0|1370|0|S|1200|0|0|0|0|40|1|0|希特莉丝"),
                line(2L, "体力 (1500/2000)  精气 (800/1200)"),
                line(3L, "▼[-][EX_COM]"),
                line(4L, "___________"),
                line(5L, "「唔……轻一点……」"),
            )
        val state =
            EraOcgSceneParser.resolveSceneState(
                lines = lines,
                minValidLineUid = 0L,
                allButtons = buttons,
                dockButtons = buttons,
                awaiting = awaitingInt,
                hud = EraHud(),
                gameDir = null,
                isEraOcg = true,
                previous = null,
            )
        assertEquals(OcgSpecialSceneType.CARD_REACT, state.type)
        val react = state.cardReact!!
        assertTrue(react.isReversedControl)
        assertEquals(1500, react.staminaCur)
        assertEquals(2000, react.staminaMax)
        assertEquals(800, react.energyCur)
        assertEquals(1200, react.energyMax)
        assertTrue(react.actionButtons.any { it.button.value == "60" && it.label == "正常位" })
        assertTrue(react.actionButtons.any { it.button.value == "320" && it.label == "确认状态" })
        assertTrue(react.takeControlButtons.any { it.label.contains("取回主导位") })
        assertEquals(1, react.quickRepeatButtons.size)
        assertTrue(react.diffToggleButtons.none { it.label.contains("[MASTER]") || it.label.contains("[TARGET]") })
        assertTrue(react.narrativeLines.none { it.contains("[EX_COM]") || it.contains("___") })
        assertTrue(OcgTouchBodyPart.LOWER.matchKeywords.any { "正常位".contains(it) })
        assertTrue(OcgTouchBodyPart.LOWER.matchKeywords.any { "面对面座位".contains(it) })
        assertEquals(OcgTouchActionTab.SERVICE, EraOcgSceneParser.classifyTouchButtonTab(btn("60", "正常位"), null))
        assertEquals(OcgTouchActionTab.SERVICE, EraOcgSceneParser.classifyTouchButtonTab(btn("317", "素股"), null))
    }

    @Test
    fun newEraOcg2PerfPatchersHitWithoutUndefinedSymbols() {
        val newLoadup31 =
            "@CARD_LOADUP\n" +
                "GETVAR(@\"%决斗者%_MZ_胸追:カウンタ\")\n" +
                "SETVAR @\"%决斗者%_MZ_MAX成立:カウンタ\", 3\n" +
                "GETVAR(@\"%决斗者%_底盘\")\n" +
                "TRYCALLFORM CARDCAN_{自己_手卡:カウンタ}(\"自己\",艾克佐迪亚启动,\"手卡\",カウンタ)\n" +
                "SIF 自己_ＨＶＣ >= 3\n" +
                "@CONTINUOUS_EFFECT\n" +
                "TRYCALLFORM CARDCAN_{GETVAR(@\"%回合玩家%_场上:カウンタ\")}(回合玩家,邪神变动,\"场上\",カウンタ)\n"
        val p31 = EraDuelLoadupPatcher.patchLoadupErbIfNeeded(newLoadup31)
        assertTrue(p31.contains("MISTBELL_ZONE_LIMIT"))
        assertFalse(p31.contains("MZ_攻击诱导"))

        val newLoadup32 =
            "@RESET_CONT_STATUS\n" +
                "SIF GETVAR(@\"%决斗者%_シャコが居る状态\") == 3\n" +
                "SIF GETVAR(@\"%决斗者%_ノーモア效果\") == 3\n" +
                "@RESET_CONT_EFFECT\n" +
                "SETVAR @\"%决斗者%_MZ_攻诱:カウンタ\", 0\n" +
                "SETVAR @\"%决斗者%_MZ_山处:カウンタ\", 0\n" +
                "SETVAR @\"%决斗者%_MZ_MAX成立:カウンタ\", 0\n" +
                "SETVAR @\"%决斗者%_场地名\", \"\"\n" +
                "@RESET_CONT_NEGATE\nRETURN 0\n"
        val p32 = EraDuelLoadupPatcher.patchLoadupVarErbIfNeeded(newLoadup32)
        assertTrue(p32.contains("自己_MZ_攻诱"))
        assertTrue(p32.contains("自己_MZ_山处"))
        assertFalse(p32.contains("MZ_攻击诱导"))
        assertFalse(p32.contains("山処"))

        val newEnemy =
            "@ENEMYTURN_BASIC\n" +
                "; 自己_MZ_攻诱 对方_魔香效果 对方_MZ_表固 对方_推进器\nRETURN 0\n"
        val pEnemy = EraDuelScanPerfPatcher.patchEnemyTurnErbIfNeeded(newEnemy)
        assertTrue(pEnemy.contains("自己_MZ_攻诱"))
        assertFalse(pEnemy.contains("MZ_攻击诱导"))

        val newChain =
            "@CARD_LINKEFFECT\n" +
                "BINPUT\n" +
                "ELSE\n" +
                "; long comment\n".repeat(12) +
                "RESULT = 选择卡片\n" +
                "ENDIF\n" +
                "IF RESULT == 6666\n" +
                "RETURN 已启动\n" +
                "@CARD_STANBY\nRETURN 0\n"
        val pChain = EraDuelChainPatcher.patchChainErbIfNeeded(newChain)
        assertTrue(pChain.contains("MISTBELL_DUEL_EMIT_CHAIN(\"BUILD\", 0, 1)"))
    }
}
