@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 决斗 UI 相关 ERB 幂等补丁器（V9）：
 * - P0：全段采用 `;<<MB_INS:...>>` / `;<<MB_REP:...>>` 围栏 + 自动清理老 V8 残留，跨版本升级 0 重复注入；
 *       所有辅助函数外置到 `MISTBELL_OCG_DUEL_FAST.ERB`（彻底消灭工作区重复定义函数）。
 * - P0：`01.PRINT_STATE_DUEL.ERB` 仅短路 `@PRINT_STATE_DUEL`（`replaceFirst`），
 *       条件收紧为 `顔旗帜 != 2 && 决斗模式 == 1 && 回合数 >= 1`，决斗外卡组编辑/图鉴绝不掉图。
 * - P1：`@DUEL_PLAYER_UI` 头部直接跳过原版 4 轮 500 格空扫（2000 格）并给 `实际手牌数`/`墓地実数` 赋值；
 *       纯 UI 操作（切手卡墓地、翻页、切连锁/简称、点卡后按 `[100]` 返回）直接 `RESTART`，
 *       0 次 `CARD_LOADUP`，点卡返回瞬间回盘面！
 * - P2：`@CARD_SUMINFO` / `@CARD_MAGINFO` 改为仅在 `决斗模式 == 1 && 回合数 >= 1` 时短路。
 * - P3：顺手修复原版 `97（盤面）.ERB` 与 `97（カード）.ERB` 的脚本笔误。
 */
internal object EraDuelErbPatcher {
    private const val BOARD_PATCH_TAG = ";MISTBELL_OCG_DUEL_UI_V11"
    private const val CARD_PATCH_TAG = ";MISTBELL_OCG_DUEL_CARD_V9"
    private const val PRINT_STATE_PATCH_TAG = ";MISTBELL_OCG_PRINT_STATE_V10"
    private const val ONBOARD_PATCH_TAG = ";MISTBELL_OCG_ONBOARD_V10"

    // ---- 01.PRINT_STATE_DUEL.ERB ----
    private val LEGACY_PRINT_STATE_INJECT =
        Regex(
            """^[ \t]*;[ \t]*决斗中由前端原生[^\r\n]*\r?\n[ \t]*SIF[ \t]+顔旗帜[^\r\n]*\r?\n[ \t]*RETURN[ \t]+1[ \t]*\r?\n?""",
            RegexOption.MULTILINE,
        )

    private val PRINT_STATE_DUEL_SHORTCIRCUIT =
        Regex(
            """^(SIF[ \t]+卡片_ID[ \t]*==[ \t]*-1[ \t]*\r?\n[ \t]*RETURN[ \t]+0[ \t]*\r?\n)""",
            RegexOption.MULTILINE,
        )

    // ---- 97（カード）.ERB ----
    private val LEGACY_CARD_TAIL =
        Regex("""(?:\r?\n)*;MISTBELL_OCG_DUEL_CARD_V\d+[\s\S]*$""")
    private val LEGACY_SUMINFO_GUT =
        Regex("""(@CARD_(?:SUM|MAG)INFO\(决斗者\)[^\r\n]*\r?\n(?:#DIM[^\r\n]*\r?\n)+)RETURN[ \t]+0[ \t]*\r?\n""")
    private val LEGACY_INSPECT_CARD =
        Regex(
            """^[ \t]*SIF[ \t]+GROUPMATCH\(卡组フラグ,[ \t]*2,[ \t]*3\)[ \t]*\r?\n[ \t]*CALL[ \t]+MISTBELL_DUEL_EMIT_INSPECT\([^\r\n]*\r?\n""",
            RegexOption.MULTILINE,
        )
    private val LEGACY_INSPECT_LINE =
        Regex("""^[ \t]*CALL[ \t]+MISTBELL_DUEL_EMIT_INSPECT\([^\r\n]*\r?\n""", RegexOption.MULTILINE)

    private val SUMINFO_GUT_ANCHOR =
        Regex("""(@CARD_SUMINFO\(决斗者\)[^\r\n]*\r?\n(?:#DIM[^\r\n]*\r?\n)+)""")

    private val MAGINFO_GUT_ANCHOR =
        Regex("""(@CARD_MAGINFO\(决斗者\)[^\r\n]*\r?\n(?:#DIM[^\r\n]*\r?\n)+)""")

    private val CARD_UI_SINGLE_LINE_ANCHOR =
        Regex("""^([ \t]*CALL[ \t]+PRINT_STATE_DUEL\(设置画像_ID\)[ \t]*\r?\n)""", RegexOption.MULTILINE)

    private val CARD_UI_FIELD_SINGLE_ANCHOR =
        Regex(
            """(CALL[ \t]+COLOR_LINE\(设定色,设定色２\)[ \t]*\r?\n[ \t]*VARSET[ \t]+RESULTS[ \t]*\r?\n+""" +
                """[ \t]*IF[ \t]+GETVARS\(@"%决斗者%_MZ_改名:选择卡片"\))""",
        )

    private val CARD_UI_MAGIC_SINGLE_ANCHOR =
        Regex(
            """(CALL[ \t]+COLOR_LINE\(设定色,设定色２\)[ \t]*\r?\n+[ \t]*IF[ \t]+决斗者[ \t]*==[ \t]*"自己"[ \t]*\|\|)""",
        )

    private val MAGIC_COPY_ID_TYPO =
        Regex(
            """(IF[ \t]+GETVAR\(@"%决斗者%_魔_变化元ID:选择卡片"\)[ \t]*>=[ \t]*1[ \t]*\r?\n[ \t]*""" +
                """TRYCALLFORM[ \t]+CARDNAME_\{GETVAR\(@"%决斗者%_)MZ(_变化元ID:选择卡片"\)\}\("名称"\))""",
        )

    // ---- 97（盤面）.ERB ----
    private val LEGACY_BOARD_TAIL =
        Regex("""(?:\r?\n)*;MISTBELL_OCG_DUEL_UI_V\d+[\s\S]*$""")
    private val LEGACY_BOARD_FAST_ENTRY =
        Regex(
            """^[ \t]*CALL[ \t]+DUEL_PLAYER_UI\(设定旗帜\)[ \t]*\r?\n[""" +
                """ \t]*IF[ \t]+设定旗帜[ \t]*==[ \t]*2[ \t]*&&[ \t]*RESULT[ \t]*!=[ \t]*9999[ \t]*\r?\n[""" +
                """ \t]*RESTART[ \t]*\r?\n[ \t]*ENDIF[ \t]*\r?\n[ \t]*场地表示中[ \t]*=[ \t]*0[ \t]*\r?\n[""" +
                """ \t]*RETURN[ \t]+RESULT[ \t]*\r?\n""",
            RegexOption.MULTILINE,
        )
    private val LEGACY_BOARD_MODE1_CALL =
        Regex("""^[ \t]*CALL[ \t]+MISTBELL_DUEL_FAST_BOARD\(1,[^\r\n]*\r?\n""", RegexOption.MULTILINE)
    private val LEGACY_BOARD_GOTO_BLOCK =
        Regex(
            """^[ \t]*CALL[ \t]+MISTBELL_DUEL_FAST_BOARD\(设定旗帜,[^\r\n]*\r?\n[ \t]*GOTO[ \t]+MISTBELL_FAST_BINPUT[ \t]*\r?\n""",
            RegexOption.MULTILINE,
        )
    private val LEGACY_BOARD_BINPUT_LABEL =
        Regex("""^[ \t]*\${'$'}MISTBELL_FAST_BINPUT[ \t]*\r?\n""", RegexOption.MULTILINE)
    private val LEGACY_BOARD_ATK_LINE =
        Regex("""^[ \t]*PRINTFORML[ \t]+@DUEL\|ATTACK_TARGET\|[^\r\n]*\r?\n""", RegexOption.MULTILINE)

    private val BOARD_FAST_ENTRY_ANCHOR =
        Regex("""(SIF[ \t]+设定旗帜[ \t]*==[ \t]*2[ \t]*\r?\n[ \t]*场地表示中[ \t]*=[ \t]*1[ \t]*\r?\n)""")

    private val DISPLAY_ONLY_RETURN_REGEX =
        Regex(
            """(^([ \t]*)IF[ \t]+设定旗帜[ \t]*==[ \t]*1[ \t]*\r?\n)([ \t]*VARSET[ \t]+初期值)""",
            RegexOption.MULTILINE,
        )

    private val PLAYER_UI_PRE_SCAN_ANCHOR =
        Regex("""^([ \t]*)(VARSET[ \t]+墓地启动可[ \t]*\r?\n[ \t]*VARSET[ \t]+手卡启动可)""", RegexOption.MULTILINE)

    private val MAIN_BINPUT_REGEX =
        Regex(
            """^([ \t]*)BINPUT([ \t]*\r?\n[ \t]*IF[ \t]+RESULT[ \t]*==[ \t]*9090\b)""",
            RegexOption.MULTILINE,
        )

    private val ATTACK_TARGET_ANCHOR_REGEX =
        Regex(
            """^([ \t]*)(CALL[ \t]+CARD_SUMINFO_2\("对方","战斗"\))""",
            RegexOption.MULTILINE,
        )

    // 纯 UI 操作直接 RESTART（0 次 CARD_LOADUP，彻底消灭点卡返回/切页/切表卡几秒）
    private val UI_RESTART_9090_ANCHOR =
        Regex("""^([ \t]*)(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*8080\b)""", RegexOption.MULTILINE)
    private val UI_RESTART_8080_ANCHOR =
        Regex("""^([ \t]*)(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*8081\b)""", RegexOption.MULTILINE)
    private val UI_RESTART_8081_ANCHOR =
        Regex("""^([ \t]*)(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*8082\b)""", RegexOption.MULTILINE)
    private val UI_RESTART_8082_ANCHOR =
        Regex("""^([ \t]*)(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*8083\b)""", RegexOption.MULTILINE)
    private val UI_RESTART_811_ANCHOR =
        Regex(
            """(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*811[ \t]*\r?\n[ \t]*选项_连锁[ \t]*\+=[ \t]*1[ \t]*\r?\n""" +
                """[ \t]*SIF[ \t]+选项_连锁[ \t]*>=[ \t]*3[ \t]*\r?\n([ \t]*)选项_连锁[ \t]*=[ \t]*0[ \t]*\r?\n)""",
        )
    private val UI_RESTART_810_ANCHOR =
        Regex("""(ELSEIF[ \t]+RESULT[ \t]*==[ \t]*810[ \t]*\r?\n([ \t]*)选项_略表示[ \t]*\^=[ \t]*1[ \t]*\r?\n)""")

    private val HAND_CANCEL_ANCHOR =
        Regex(
            """(PRINTL[ \t]+　\[100\][ \t]*-[ \t]*返回[ \t]*\r?\n[ \t]*BINPUT[ \t]*\r?\n""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n)([ \t]*\r?\n[ \t]*ELSEIF[ \t]+RESULT[ \t]*==[ \t]*10\b)""",
        )
    private val GY_TAB_CANCEL_ANCHOR =
        Regex(
            """(PRINTL[ \t]+　\[100\][ \t]*-[ \t]*返回[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n[ \t]*BINPUT[ \t]*\r?\n""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n)""",
        )
    private val FIELD_SELF_CANCEL_ANCHOR =
        Regex(
            """(TRYCALLFORM[ \t]+CARD_UI_FIELD\("自己",选择卡片,设定旗帜\)[^\r\n]*\r?\n[\s]*""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n)""",
        )
    private val ST_SELF_CANCEL_ANCHOR =
        Regex(
            """(TRYCALLFORM[ \t]+CARD_UI_MAGIC\("自己",选择卡片,设定旗帜\)[^\r\n]*\r?\n[\s]*""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n)""",
        )
    private val FIELD_OPP_CANCEL_ANCHOR =
        Regex(
            """(TRYCALLFORM[ \t]+CARD_UI_FIELD\("对方",选择卡片,设定旗帜\)[^\r\n]*\r?\n[\s]*""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n)""",
        )
    private val ST_OPP_CANCEL_ANCHOR =
        Regex(
            """(TRYCALLFORM[ \t]+CARD_UI_MAGIC\("对方",选择卡片,设定旗帜\)[^\r\n]*\r?\n[\s]*""" +
                """([ \t]*)IF[ \t]+RESULT[ \t]*==[ \t]*100[ \t]*\r?\n[ \t]*PRINTL[ \t]*\r?\n)""",
        )

    fun isDuelBoardErbPath(pathLower: String): Boolean =
        pathLower.endsWith("97.デュエルui関連（盤面）.erb") ||
            pathLower.endsWith("97.デュエルui関連(盤面).erb")

    fun isDuelCardErbPath(pathLower: String): Boolean =
        pathLower.endsWith("97.デュエルui関連（カード）.erb") ||
            pathLower.endsWith("97.デュエルui関連(カード）.erb") ||
            pathLower.endsWith("97.デュエルui関連(カード).erb")

    fun isDisplayCardsOnboardErbPath(pathLower: String): Boolean = pathLower.endsWith("04.display_cards_onboard.erb")

    fun isDuelThumbnailGraphErbPath(pathLower: String): Boolean = EraDuelThumbPatcher.isDuelThumbnailGraphErbPath(pathLower)

    fun isPrintStateDuelErbPath(pathLower: String): Boolean = pathLower.endsWith("01.print_state_duel.erb")

    /** 新版安全适配：不再整文件覆写 04.DISPLAY_CARDS_ONBOARD.ERB，保留新版全部新增函数与参数签名。 */
    fun patchDisplayCardsOnboardErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, ONBOARD_PATCH_TAG)) return text
        if (text.contains(";MISTBELL_REWRITTEN_ONBOARD_V")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        val fastSkip = "SIF 决斗模式 == 1 && 回合数 >= 1\n\tRETURN 0"
        if (out.contains("@DISPLAY_CARDS_ONBOARD")) {
            out = EraDuelPatchBase.injectAfterFunctionHeader(out, "DISPLAY_CARDS_ONBOARD", "ONBOARD_SKIP", fastSkip, sep)
        }
        if (out.contains("@PREPARE_CARD_ONBOARD")) {
            out = EraDuelPatchBase.injectAfterFunctionHeader(out, "PREPARE_CARD_ONBOARD", "PREP_ONBOARD_SKIP", fastSkip, sep)
        }
        return EraDuelPatchBase.prependVersionTag(out, ONBOARD_PATCH_TAG, sep)
    }

    /** 新版安全适配：委托给 EraDuelThumbPatcher，决斗态安全短路并提供全分支零尺寸兜底。 */
    fun patchDuelThumbnailGraphErbIfNeeded(text: String): String = EraDuelThumbPatcher.patchDuelThumbnailGraphErbIfNeeded(text)

    /** 新版 01.PRINT_STATE_DUEL.ERB 双锚点兜底（原锚点缺失时自动按 @PRINT_STATE_DUEL 函数头注入）。 */
    fun patchPrintStateDuelErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, PRINT_STATE_PATCH_TAG)) return text
        if (!text.contains("@PRINT_STATE_DUEL")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = LEGACY_PRINT_STATE_INJECT.replace(out, "")

        val hasFaceFlag = out.contains("顔旗帜")
        val cond = if (hasFaceFlag) "顔旗帜 != 2 && 决斗模式 == 1 && 回合数 >= 1" else "决斗模式 == 1 && 回合数 >= 1"
        val body =
            "; 决斗中由前端原生 Master Duel 渲染，直接跳过 GDI 解图与 25 空行\n" +
                "SIF $cond\n" +
                "\tRETURN 1"
        out =
            if (PRINT_STATE_DUEL_SHORTCIRCUIT.containsMatchIn(out)) {
                EraDuelPatchBase.replaceFirst(out, PRINT_STATE_DUEL_SHORTCIRCUIT) { mr ->
                    mr.groupValues[1] + EraDuelPatchBase.insBlock("PRINT_STATE_FAST", body, "", sep)
                }
            } else {
                EraDuelPatchBase.injectAfterFunctionHeader(
                    text = out,
                    funcName = "PRINT_STATE_DUEL",
                    insId = "PRINT_STATE_FAST",
                    body = body,
                    sep = sep,
                )
            }
        return EraDuelPatchBase.prependVersionTag(out, PRINT_STATE_PATCH_TAG, sep)
    }

    /** P0/P2/P3 修复：幂等剥离旧补丁 + 条件短路 SUMINFO/MAGINFO + 详情发射 + 修正魔陷变化元ID笔误。 */
    fun patchCardErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, CARD_PATCH_TAG)) return text
        if (!text.contains("@CARD_UI") || !text.contains("@CARD_UI_FIELD")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = LEGACY_CARD_TAIL.replace(out, "")
        out = LEGACY_SUMINFO_GUT.replace(out) { mr -> mr.groupValues[1] }
        out = LEGACY_INSPECT_CARD.replace(out, "")
        out = LEGACY_INSPECT_LINE.replace(out, "")

        val duelOnlyReturn = "SIF 决斗模式 == 1 && 回合数 >= 1\n\tRETURN 0"
        out =
            EraDuelPatchBase.replaceFirst(out, SUMINFO_GUT_ANCHOR) { mr ->
                mr.groupValues[1] + EraDuelPatchBase.insBlock("SUMINFO_SKIP", duelOnlyReturn, "", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, MAGINFO_GUT_ANCHOR) { mr ->
                mr.groupValues[1] + EraDuelPatchBase.insBlock("MAGINFO_SKIP", duelOnlyReturn, "", sep)
            }

        out =
            EraDuelPatchBase.replaceFirst(out, CARD_UI_SINGLE_LINE_ANCHOR) { mr ->
                val ins =
                    EraDuelPatchBase.insBlock(
                        "INSPECT_CARD",
                        "SIF GROUPMATCH(卡组フラグ, 2, 3)\n" +
                            "\tCALL MISTBELL_DUEL_EMIT_INSPECT(\"CARD\", 选择卡片_ID, 设置画像_ID, 0, 确认决斗者, 确认区域, 确认地点)",
                        "",
                        sep,
                    )
                ins + mr.groupValues[1]
            }

        out =
            EraDuelPatchBase.replaceFirst(out, CARD_UI_FIELD_SINGLE_ANCHOR) { mr ->
                val ins =
                    EraDuelPatchBase.insBlock(
                        "INSPECT_FIELD",
                        "CALL MISTBELL_DUEL_EMIT_INSPECT(\"FIELD\", 选择卡片_ID, 设置画像_ID, SKIPフラグ, 决斗者, \"场上\", 选择卡片)",
                        "",
                        sep,
                    )
                ins + mr.groupValues[1]
            }

        out =
            EraDuelPatchBase.replaceFirst(out, CARD_UI_MAGIC_SINGLE_ANCHOR) { mr ->
                val ins =
                    EraDuelPatchBase.insBlock(
                        "INSPECT_MAGIC",
                        "CALL MISTBELL_DUEL_EMIT_INSPECT(\"MAGIC\", 选择卡片_ID, 设置画像_ID, SKIPフラグ, 决斗者, \"魔陷\", 选择卡片)",
                        "",
                        sep,
                    )
                ins + mr.groupValues[1]
            }

        // P3：原版 @CARD_UI_MAGIC 判断 魔_变化元ID 后误读 MZ_变化元ID
        out =
            EraDuelPatchBase.replaceFirst(out, MAGIC_COPY_ID_TYPO) { mr ->
                mr.groupValues[1] + "魔" + mr.groupValues[2]
            }

        return EraDuelPatchBase.prependVersionTag(out, CARD_PATCH_TAG, sep)
    }

    /** P0/P1/P2/P3 修复：`97（盤面）.ERB` 全量幂等极速直通 + 纯 UI 零 Loadup RESTART + 原版笔误修复。 */
    private val CARD_REACT_CALL_WITH_ARGS_REGEX =
        Regex("""^([ \t]*)(CALL[ \t]+CARD_REACT\(([^,\r\n)]+),([^,\r\n)]+)(?:,([^,\r\n)]+))?[^\r\n]*\))""", RegexOption.MULTILINE)

    fun patchBoardErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, BOARD_PATCH_TAG)) return text
        if ((!text.contains("@DIPLAY_BOARD") && !text.contains("@DISPLAY_BOARD")) || !text.contains("@DUEL_PLAYER_UI")) {
            return text
        }
        val sep = EraDuelPatchBase.lineSep(text)

        // 1. 剥离任意旧版（V8 无围栏 / V9+ 围栏）注入，确保幂等升级
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = LEGACY_BOARD_TAIL.replace(out, "")
        out = LEGACY_BOARD_FAST_ENTRY.replace(out, "")
        out = LEGACY_BOARD_MODE1_CALL.replace(out, "")
        out = LEGACY_BOARD_GOTO_BLOCK.replace(out, "")
        out = LEGACY_BOARD_BINPUT_LABEL.replace(out, "")
        out = LEGACY_BOARD_ATK_LINE.replace(out, "")

        // 2. @DIPLAY_BOARD 跳过顶部 400 行 ASCII 与 DISPLAY_CARDS_ONBOARD，直达 @DUEL_PLAYER_UI
        out =
            EraDuelPatchBase.replaceFirst(out, BOARD_FAST_ENTRY_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock(
                        "BOARD_FAST_ENTRY",
                        "CALL DUEL_PLAYER_UI(设定旗帜)\n" +
                            "IF 设定旗帜 == 2 && RESULT != 9999\n" +
                            "\tRESTART\n" +
                            "ENDIF\n" +
                            "场地表示中 = 0\n" +
                            "RETURN RESULT",
                        "",
                        sep,
                    )
            }

        // 3. 设定旗帜 == 1（展示帧）轻量发射
        out =
            EraDuelPatchBase.replaceFirst(out, DISPLAY_ONLY_RETURN_REGEX) { mr ->
                val head = mr.groupValues[1]
                val indent = mr.groupValues[2]
                val tail = mr.groupValues[3]
                head +
                    EraDuelPatchBase.insBlock(
                        "BOARD_MODE1",
                        "CALL MISTBELL_DUEL_FAST_BOARD(1, 当前模式, 初期值)",
                        "$indent\t",
                        sep,
                    ) +
                    tail
            }

        // 4. 在 @DUEL_PLAYER_UI 原版 4 轮 500 格空扫（VARSET 墓地启动可）之前直接切入极速合并扫描
        out =
            EraDuelPatchBase.replaceFirst(out, PLAYER_UI_PRE_SCAN_ANCHOR) { mr ->
                val indent = mr.groupValues[1]
                val stmt = mr.groupValues[2]
                EraDuelPatchBase.insBlock(
                    "BOARD_FAST_JUMP",
                    "实际手牌数 = 手卡数(\"自己\")\n" +
                        "墓地実数 = 墓地数(\"自己\")\n" +
                        "CALL MISTBELL_DUEL_FAST_BOARD(设定旗帜, 当前模式, 初期值)\n" +
                        "GOTO MISTBELL_FAST_BINPUT",
                    indent,
                    sep,
                ) + "$indent$stmt"
            }

        // 5. 主 BINPUT 前放跳转标签
        out =
            EraDuelPatchBase.replaceFirst(out, MAIN_BINPUT_REGEX) { mr ->
                val indent = mr.groupValues[1]
                val after = mr.groupValues[2]
                EraDuelPatchBase.insBlock("BOARD_BINPUT_LABEL", "\$MISTBELL_FAST_BINPUT", "", sep) +
                    "${indent}BINPUT$after"
            }

        // 6. 攻击目标选择前标记攻击槽位与卡 ID
        out =
            EraDuelPatchBase.replaceFirst(out, ATTACK_TARGET_ANCHOR_REGEX) { mr ->
                val indent = mr.groupValues[1]
                val callLine = mr.groupValues[2]
                EraDuelPatchBase.insBlock(
                    "BOARD_ATTACK_TAG",
                    "PRINTFORML @DUEL|ATTACK_TARGET|{选择卡片}|{自己_场上:选择卡片}",
                    indent,
                    sep,
                ) + "$indent$callLine"
            }

        // 7. 纯 UI 切换 / 点卡取消 [100] 直接 RESTART（0 次 CARD_LOADUP，彻底告别点卡返回卡几秒！）
        out = injectZeroLoadupUiRestarts(out, sep)

        // 8. P3：修复原版 [804] 纹章确认与 @LIMIT_SS_CHECK_UI 笔误
        out = fixOriginalBoardTypos(out)

        // 9. 进入 CARD_REACT 前发射 @DUEL|EXIT + 怪兽完整上下文，退出时发射 @OCG|REACT|END 无缝回牌桌
        var reactIdx = 0
        out =
            CARD_REACT_CALL_WITH_ARGS_REGEX.replace(out) { mr ->
                reactIdx++
                val indent = mr.groupValues[1]
                val callStmt = mr.groupValues[2]
                val sideArg = mr.groupValues[3].trim()
                val slotArg = mr.groupValues[4].trim()
                val regionArg = mr.groupValues[5].trim()
                val emitCall =
                    if (regionArg.isNotEmpty()) {
                        "CALL MISTBELL_OCG_EMIT_REACT_BEGIN($sideArg, $slotArg, $regionArg)"
                    } else {
                        "CALL MISTBELL_OCG_EMIT_REACT_BEGIN($sideArg, $slotArg)"
                    }
                EraDuelPatchBase.insBlock(
                    "CARD_REACT_BEGIN_$reactIdx",
                    "PRINTL @DUEL|EXIT\n$emitCall",
                    indent,
                    sep,
                ) +
                    "$indent$callStmt$sep" +
                    EraDuelPatchBase.insBlock(
                        "CARD_REACT_END_$reactIdx",
                        "PRINTL @OCG|REACT|END",
                        indent,
                        sep,
                    ).trimEnd('\r', '\n')
            }

        return EraDuelPatchBase.prependVersionTag(out, BOARD_PATCH_TAG, sep)
    }

    private fun injectZeroLoadupUiRestarts(
        text: String,
        sep: String,
    ): String {
        var out = text
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_9090_ANCHOR) { mr ->
                EraDuelPatchBase.insBlock("UI_RESTART_9090", "RESTART", "${mr.groupValues[1]}\t", sep) +
                    mr.groupValues[1] + mr.groupValues[2]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_8080_ANCHOR) { mr ->
                EraDuelPatchBase.insBlock("UI_RESTART_8080", "RESTART", "${mr.groupValues[1]}\t", sep) +
                    mr.groupValues[1] + mr.groupValues[2]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_8081_ANCHOR) { mr ->
                EraDuelPatchBase.insBlock("UI_RESTART_8081", "RESTART", "${mr.groupValues[1]}\t", sep) +
                    mr.groupValues[1] + mr.groupValues[2]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_8082_ANCHOR) { mr ->
                EraDuelPatchBase.insBlock("UI_RESTART_8082", "RESTART", "${mr.groupValues[1]}\t", sep) +
                    mr.groupValues[1] + mr.groupValues[2]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_811_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_811", "RESTART", "\t", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, UI_RESTART_810_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_810", "RESTART", mr.groupValues[2], sep)
            }

        val cancelRestart = "CALL CARD_UI_RESET\nRESTART"
        out =
            EraDuelPatchBase.replaceFirst(out, HAND_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_HAND100", cancelRestart, "${mr.groupValues[2]}\t", sep) +
                    mr.groupValues[3]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, GY_TAB_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_GY100", cancelRestart, "${mr.groupValues[2]}\t", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, FIELD_SELF_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_FS100", cancelRestart, "${mr.groupValues[2]}\t", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, ST_SELF_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_STS100", cancelRestart, "${mr.groupValues[2]}\t", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, FIELD_OPP_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_FO100", cancelRestart, "${mr.groupValues[2]}\t", sep)
            }
        out =
            EraDuelPatchBase.replaceFirst(out, ST_OPP_CANCEL_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock("UI_RESTART_STO100", cancelRestart, "${mr.groupValues[2]}\t", sep)
            }
        return out
    }

    private fun fixOriginalBoardTypos(text: String): String {
        var out = text
        // [804] 纹章确认中漏了冒号（自己_攻纹章カウンタ / 自己_短纹章カウンタ）
        out = out.replace("(自己_攻纹章カウンタ)", "(自己_攻纹章:カウンタ)")
        out = out.replace("{自己_攻纹章カウンタ}", "{自己_攻纹章:カウンタ}")
        out = out.replace("(自己_短纹章カウンタ)", "(自己_短纹章:カウンタ)")
        out = out.replace("{自己_短纹章カウンタ}", "{自己_短纹章:カウンタ}")
        // @LIMIT_SS_CHECK_UI 漏了 :カウンタ
        out = out.replace("GETVAR(@\"自己_额外可属性编号\")", "GETVAR(@\"自己_额外可属性编号:カウンタ\")")
        // @LIMIT_SS_CHECK_UI 特殊召唤种类限制误读了 额外可种类编号
        out =
            out.replace(
                "SIF 自己_额外可种类编号:カウンタ != マッチ",
                "SIF 自己_SS可种类编号:カウンタ != マッチ",
            )
        out =
            out.replace(
                "SIF 对方_额外可种类编号:カウンタ != マッチ",
                "SIF 对方_SS可种类编号:カウンタ != マッチ",
            )
        return out
    }
}
