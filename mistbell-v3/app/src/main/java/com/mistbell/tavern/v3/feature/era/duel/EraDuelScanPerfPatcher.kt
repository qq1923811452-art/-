@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
    "LargeClass",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 决斗核心性能补丁（第二部分：500 格全堆空扫清零）：
 * - `00.カードフィルタ.ERB`（滤卡直读 + 计数早退 + 超级条件入口短路 + 首命中早退）
 * - `06.カード条件チェック.ERB`（`@CARD_CHECK_ADV` 非计数模式首命中即 `BREAK`）
 * - `98.デュエル用現在値.ERB`（`@已发动_1..P3` / `@已纹章` 消灭 200 格 ERB 循环）
 * - `21.カード誘発効果.ERB`（攻/召/发/时限/身代/预约/纹章 10 大诱发扫描去空扫）
 * - `DUEL_ENEMY_TURN.ERB`（对手 AI 11 轮 500 格扫描全早退）
 * - `08.カード移動系汎用.ERB`（`@CARD_EXDECK` 额外卡组秒开）
 */
internal object EraDuelScanPerfPatcher {
    private const val FILTER_TAG = ";MISTBELL_OCG_FILTER_V1"
    private const val CHECK_ADV_TAG = ";MISTBELL_OCG_CHECK_ADV_V1"
    private const val CURVAL_TAG = ";MISTBELL_OCG_CURVAL_V2"
    private const val TRIGGER_TAG = ";MISTBELL_OCG_TRIGGER_V3"
    private const val ENEMY_TAG = ";MISTBELL_OCG_ENEMY_V3"
    private const val MOVE_TAG = ";MISTBELL_OCG_MOVE_V3"

    // ---- 00.カードフィルタ.ERB 锚点 ----
    private val FILTER_BASIC_FUNC =
        Regex(
            """@CARD_FILTER_BASIC\(决斗者,原参照先,区域,地点,翻页数,检查旗帜,卡片ID\)[\s\S]*?(?=\r?\n;―+\r?\n+@CARD_FILTER_SET\b)""",
        )

    private val FILTER_SET_ENTRY_READ =
        Regex(
            """ELSE[ \t]*\r?\n[ \t]*SIF[ \t]+GETVAR\(@"%执行者%_%参照先%:カウンタ"\)[ \t]*==[ \t]*-1[ \t]*\r?\n""" +
                """[ \t]*RETURN[ \t]+戻り値[ \t]*\r?\n""" +
                """[ \t]*SIF[ \t]+GETVAR\(@"%执行者%_%参照先%:カウンタ"\)[ \t]*==[ \t]*使用不可区域[ \t]*\r?\n""" +
                """[ \t]*RETURN[ \t]+戻り値[ \t]*\r?\n""" +
                """[ \t]*设置卡片ID[ \t]*=[ \t]*GETVAR\(@"%执行者%_%参照先%:カウンタ"\)[ \t]*\r?\nENDIF""",
        )

    private val S_FILTER_ENTRY_ANCHOR =
        Regex(
            """(@CARD_S_FILTER_SET\([^\r\n]*\r?\n(?:#DIM[^\r\n]*\r?\n)+\s*SIF[ \t]+参照先[ \t]*==[ \t]*""[ \t]*\r?\n[""" +
                """ \t]*RETURN[ \t]+0[ \t]*\r?\n)""",
        )

    // ---- 06.カード条件チェック.ERB 锚点 ----
    private val CHECK_ADV_CALL =
        Regex("""^([ \t]*)CALL[ \t]+CARD_FILTER_BASIC\(决斗者,"上级",区域,地点,0,1,卡片ID\)[ \t]*$""", RegexOption.MULTILINE)

    // ---- 98.デュエル用現在値.ERB 锚点 ----
    private val CURVAL_USED_FUNCS =
        Regex("""@已发动_D1\(决斗者,卡片ID\)[\s\S]*?(?=\r?\n@指定地点\()""")

    // ---- 21.カード誘発効果.ERB 锚点 ----
    private val TRIGGER_ATK_BLOCK =
        Regex("""@CARD_ATKEFFECT\(决斗者,战斗后旗帜\)[\s\S]*?(?=\r?\n;召唤诱发启动)""")

    private val TRIGGER_SUM_START_BLOCK =
        Regex("""@CARD_SUMEFFECT_FORCE\(决斗者\)[\s\S]*?(?=\r?\n;―+\r?\n;种类 == 21:回合开始时效果)""")

    private val TRIGGER_TIMER_SUBS_BLOCK =
        Regex("""@CARD_TIMERLOOP\(发动时机,追加タイミング\)[\s\S]*?(?=\r?\n@CARD_DAMAGEEFFECT_FORCE\()""")

    private val TRIGGER_RESERV_EMBLEM_BLOCK =
        Regex("""@CARD_RESERV_ACT\(发动时机,追加タイミング\)[\s\S]*?(?=\r?\n;―+\r?\n;CARD_GET_EMBLEM_VALUES)""")

    // ---- 08.カード移動系汎用.ERB 锚点 ----
    private val EXDECK_LOCALS_ANCHOR =
        Regex("""(@CARD_EXDECK\(决斗者,ルーチン状态\)[\s\S]*?#DIM[ \t]+DYNAMIC[ \t]+衍生物保存,10[ \t]*\r?\n)""")

    private val EXDECK_SCAN_LOOP =
        Regex(
            """FOR[ \t]+カウンタ,0,纸堆最大值[ \t]*\r?\n[ \t]*VARSET[ \t]+召唤可能[\s\S]*?""" +
                """CALLFORM[ \t]+CARD_KANPRINT\("额外卡组",カウンタ,自己_额外卡组:カウンタ\)[\s\S]*?NEXT""",
        )

    fun isFilterErbPath(pathLower: String): Boolean = pathLower.endsWith("00.カードフィルタ.erb")

    fun isCheckAdvErbPath(pathLower: String): Boolean = pathLower.endsWith("06.カード条件チェック.erb")

    fun isCurValErbPath(pathLower: String): Boolean = pathLower.endsWith("98.デュエル用現在値.erb")

    fun isTriggerErbPath(pathLower: String): Boolean = pathLower.endsWith("21.カード誘発効果.erb")

    fun isEnemyTurnErbPath(pathLower: String): Boolean = pathLower.endsWith("duel_enemy_turn.erb")

    fun isCardMoveErbPath(pathLower: String): Boolean = pathLower.endsWith("08.カード移動系汎用.erb")

    fun patchFilterErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, FILTER_TAG)) return text
        if (!text.contains("@CARD_FILTER_BASIC") || !text.contains("@CARD_S_FILTER_SET")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        var out = EraDuelPatchBase.stripManagedInsertions(text)

        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "FILTER_BASIC_FAST",
                sep = sep,
                newBody = FAST_CARD_FILTER_BASIC_ERB,
                fallbackAnchors = arrayOf(FILTER_BASIC_FUNC),
            )
        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "FILTER_SET_FAST_READ",
                sep = sep,
                newBody = FAST_FILTER_SET_ENTRY_ERB,
                fallbackAnchors = arrayOf(FILTER_SET_ENTRY_READ),
            )
        out =
            EraDuelPatchBase.replaceFirst(out, S_FILTER_ENTRY_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock(
                        "S_FILTER_FAST_EXIT",
                        "CALL S_FILTER_EXIST\nSIF RESULT == 0\n\tRETURN 0",
                        "",
                        sep,
                    )
            }

        return EraDuelPatchBase.prependVersionTag(out, FILTER_TAG, sep)
    }

    fun patchCheckAdvErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, CHECK_ADV_TAG)) return text
        if (!text.contains("@CARD_CHECK_ADV")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "CHECK_ADV_EARLY",
                sep = sep,
                newBody =
                    "IF 效果条件CNT == 1\n" +
                        "\tCALL CARD_FILTER_BASIC(决斗者,\"上级\",区域,地点,0,1,卡片ID,0)\n" +
                        "ELSE\n" +
                        "\tCALL CARD_FILTER_BASIC(决斗者,\"上级\",区域,地点,0,1,卡片ID,1)\n" +
                        "ENDIF",
                fallbackAnchors = arrayOf(CHECK_ADV_CALL),
            )
        return EraDuelPatchBase.prependVersionTag(out, CHECK_ADV_TAG, sep)
    }

    /**
     * 98.デュエル用現在値.ERB：
     * 改为逐函数独立优化（不再整段替换到 `@指定地点(`），避免删掉新版新增函数。
     */
    fun patchCurValErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, CURVAL_TAG)) return text
        if (!text.contains("@已发动_1")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        if (EraDuelPatchBase.containsAllSymbols(
                out,
                "@已发动_D1",
                "@已发动_P3",
                "@已纹章",
                "@指定地点(",
                "自己_发动カウンタ_P3",
                "自己_发动纹章カウンタ",
            ) && !out.contains("@已发动_5")
        ) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "CURVAL_USED_FUNCS",
                    sep = sep,
                    newBody = FAST_CURVAL_USED_FUNCS_ERB,
                    fallbackAnchors = arrayOf(CURVAL_USED_FUNCS),
                )
            return EraDuelPatchBase.prependVersionTag(out, CURVAL_TAG, sep)
        }

        // 新版通用：仅对单个已确认存在相同数组与计数器的 @已发动_X 做头部快速 FINDELEMENT 注入
        val slots = listOf("1", "2", "3", "4", "P1", "P2", "P3")
        for (s in slots) {
            val fn = "已发动_$s"
            val selfArr = "自己_已发动效果_$s"
            val selfCnt = "自己_发动カウンタ_$s"
            val oppArr = "对方_已发动效果_$s"
            val oppCnt = "对方_发动カウンタ_$s"
            if (EraDuelPatchBase.containsAllSymbols(out, "@$fn(", selfArr, selfCnt, oppArr, oppCnt, "灰流丽检查", "诱发已选择")) {
                val fastBody =
                    "SIF 灰流丽检查 == 1 || 卡片ID <= 0\n\tRETURNF 0\n" +
                        "SIF FINDELEMENT(诱发已选择, 卡片ID) != -1\n\tRETURNF 1\n" +
                        "IF 决斗者 == \"自己\"\n" +
                        "\tSIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1\n\t\tRETURNF 1\n" +
                        "\tRETURNF ($selfCnt > 0 && FINDELEMENT($selfArr, 卡片ID) != -1)\n" +
                        "ELSE\n" +
                        "\tSIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1\n\t\tRETURNF 1\n" +
                        "\tRETURNF ($oppCnt > 0 && FINDELEMENT($oppArr, 卡片ID) != -1)\n" +
                        "ENDIF"
                out = EraDuelPatchBase.injectAfterFunctionHeader(out, fn, "CURVAL_FAST_$s", fastBody, sep)
            }
        }
        return EraDuelPatchBase.prependVersionTag(out, CURVAL_TAG, sep)
    }

    /**
     * 21.カード誘発効果.ERB：
     * 老版符号+边界完全命中则走整块替换；新版走非侵入空槽跳过，绝不覆盖新版新增诱发。
     */
    fun patchTriggerErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, TRIGGER_TAG)) return text
        if (!text.contains("@CARD_ATKEFFECT")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        val isLegacy0911 =
            EraDuelPatchBase.containsAllSymbols(
                out,
                "自己_特殊阻害中止",
                "自己_引擎",
                "自己_魔_武种",
                "自己_始预约カウンタ",
                "自己_时限纹章カウンタ",
                ";CARD_GET_EMBLEM_VALUES",
            ) && TRIGGER_ATK_BLOCK.containsMatchIn(out) && TRIGGER_RESERV_EMBLEM_BLOCK.containsMatchIn(out)

        if (isLegacy0911) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    out,
                    "TRIG_ATK",
                    sep,
                    FAST_TRIGGER_ATK_ERB,
                    fallbackAnchors = arrayOf(TRIGGER_ATK_BLOCK),
                )
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    out,
                    "TRIG_SUM_START",
                    sep,
                    FAST_TRIGGER_SUM_START_ERB,
                    fallbackAnchors = arrayOf(TRIGGER_SUM_START_BLOCK),
                )
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    out,
                    "TRIG_TIMER_SUBS",
                    sep,
                    FAST_TRIGGER_TIMER_SUBS_ERB,
                    fallbackAnchors = arrayOf(TRIGGER_TIMER_SUBS_BLOCK),
                )
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    out,
                    "TRIG_RESERV_EMBLEM",
                    sep,
                    FAST_TRIGGER_RESERV_EMBLEM_ERB,
                    fallbackAnchors = arrayOf(TRIGGER_RESERV_EMBLEM_BLOCK),
                )
        } else {
            out = EraDuelPatchBase.injectSafeEmptyCardSkip(out, "TRIG21", sep)
            out = EraDuelPatchBase.injectFastZoneEmptySkip(out, "TRIG21", sep)
            // 21.カード誘発効果.ERB @CARD_SUMEFFECT：去掉空扫描时提前刷屏的【确认召唤诱发效果】标题
            val sumHeaderRegex =
                Regex(
                    """^([ \t]*)CUSTOMDRAWLINE[ \t]+—[ \t]*\r?\n""" +
                        """[ \t]*PRINTFORML[ \t]+【确认召唤诱发效果】[ \t]*\r?\n""" +
                        """[ \t]*CUSTOMDRAWLINE[ \t]+—[ \t]*\r?\n""" +
                        """[ \t]*PRINTL[ \t]*\r?\n""",
                    RegexOption.MULTILINE,
                )
            out =
                EraDuelPatchBase.replaceFirst(out, sumHeaderRegex) { mr ->
                    val indent = mr.groupValues[1]
                    EraDuelPatchBase.repBlock(
                        "TRIG21_DEFER_SUM_HDR",
                        "; Mistbell: 仅在真正存在召唤诱发候选时才输出标题，消除重复空提示",
                        indent,
                        sep,
                    ) + sep
                }
            // 在 @CARD_SUMEFFECT 的 CARD_KANPRINT 后发射 @DUEL|CHOICE_OPT|code|cardId|zone，使选卡弹窗自带卡图
            val sumKanprintRegex =
                Regex(
                    """^([ \t]*)(CALLFORM[ \t]+CARD_KANPRINT\("(场上|魔陷|手卡|墓地)",[ \t]*([^,\r\n]+),[ \t]*(自己_[^)\r\n]+)\))""",
                    RegexOption.MULTILINE,
                )
            var sumOptSeq = 0
            out =
                sumKanprintRegex.replace(out) { mr ->
                    sumOptSeq++
                    val indent = mr.groupValues[1]
                    val stmt = mr.groupValues[2]
                    val zone = mr.groupValues[3]
                    val codeExpr = mr.groupValues[4].trim()
                    val cidExpr = mr.groupValues[5].trim()
                    "$indent$stmt$sep" +
                        EraDuelPatchBase.insBlock(
                            "TRIG21_OPT_$sumOptSeq",
                            "PRINTFORML @DUEL|CHOICE_OPT|{$codeExpr}|{$cidExpr}|$zone",
                            indent,
                            sep,
                        ).trimEnd('\r', '\n')
                }
        }
        return EraDuelPatchBase.prependVersionTag(out, TRIGGER_TAG, sep)
    }

    /**
     * DUEL_ENEMY_TURN.ERB：
     * - 兼容老版 `自己_MZ_攻击诱导` 与新版 [本体]eraOCG2 `自己_MZ_攻诱`，
     *   全部命中极速 AI 重写（0 未定义符号，0 空扫 500 格）。
     */
    fun patchEnemyTurnErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, ENEMY_TAG)) return text
        if (!text.contains("@ENEMYTURN_BASIC")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        val hasAtkInduce = text.contains("MZ_攻击诱导") || text.contains("MZ_攻诱")
        val canUseFastRewrite =
            hasAtkInduce &&
                EraDuelPatchBase.containsAllSymbols(
                    text,
                    "对方_魔香效果",
                    "对方_MZ_表固",
                    "对方_推进器",
                )
        if (canUseFastRewrite) {
            var fast = FAST_ENEMY_TURN_REWRITE_ERB.replace(";MISTBELL_OCG_ENEMY_V1", ENEMY_TAG)
            if (!text.contains("MZ_攻击诱导") && text.contains("MZ_攻诱")) {
                fast = fast.replace("MZ_攻击诱导", "MZ_攻诱")
            }
            return fast.replace("\n", sep)
        }
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = EraDuelPatchBase.injectSafeEmptyCardSkip(out, "ENEMY", sep)
        out = EraDuelPatchBase.injectFastZoneEmptySkip(out, "ENEMY", sep)
        return EraDuelPatchBase.prependVersionTag(out, ENEMY_TAG, sep)
    }

    private val SUMMON_SYNC_ANCHOR =
        Regex("""(CALL[ \t]+CARD_LOADUP[ \t]*\r?\n)(\s*CALL[ \t]+CARD_SUMRESERV\(决斗者,"通常")""")
    private val SP_SUMMON_SYNC_ANCHOR =
        Regex("""(CALL[ \t]+CARD_LOADUP[ \t]*\r?\n)(\s*SIF[ \t]+不可连锁[ \t]*==[ \t]*2\b)""")
    private val EX_SUMMON_SYNC_ANCHOR =
        Regex(
            """(CALL[ \t]+CARD_LOADUP[ \t]*\r?\n)(\s*IF[ \t]+卡片_ID\r?\n\s*CALL[ \t]+CARD_FIN_BIT_SET\(决斗者,出处\))""",
        )
    private val GEN_SUMMON_SYNC_ANCHOR =
        Regex("""(CALL[ \t]+CARD_LOADUP[ \t]*\r?\n)(\s*CALL[ \t]+CARD_SUMACT\(决斗者,"特殊",召唤先,卡片_ID)""")

    /**
     * 08.カード移動系汎用.ERB：
     * 升级召唤盘面同步锚点，兼容新版微调（按函数体查找首个 CALL CARD_LOADUP）。
     */
    fun patchCardMoveErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, MOVE_TAG)) return text
        if (!text.contains("@CARD_EXDECK") && !text.contains("@CARD_SP_SUMMON")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        if (EXDECK_LOCALS_ANCHOR.containsMatchIn(out) && EXDECK_SCAN_LOOP.containsMatchIn(out)) {
            out =
                EraDuelPatchBase.replaceFirst(out, EXDECK_LOCALS_ANCHOR) { mr ->
                    mr.groupValues[1] +
                        EraDuelPatchBase.insBlock(
                            "EXDECK_LOCALS",
                            "#DIM DYNAMIC L_EX_LIMIT\n#DIM DYNAMIC L_EX_SEEN\n#DIM DYNAMIC L_EX_CID",
                            "",
                            sep,
                        )
                }
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "MOVE_EXDECK_LOOP",
                    sep = sep,
                    newBody = FAST_EXDECK_LOOP_ERB,
                    fallbackAnchors = arrayOf(EXDECK_SCAN_LOOP),
                )
        }

        // 修复原版 @CARD_GENERATE 末尾多余空格
        out = out.replace("SETVAR @\"%决斗者%_场上:召唤先 \", 卡片_ID", "SETVAR @\"%决斗者%_场上:召唤先\", 卡片_ID")
        // 4 种召唤落场后立即同步一帧展示快照（怪兽瞬间现身）
        val syncCall = "CALL MISTBELL_DUEL_FAST_BOARD(1, 0, 0, 1)"
        val firstLoadupRegex = Regex("""^([ \t]*CALL[ \t]+CARD_LOADUP[ \t]*\r?\n)""", RegexOption.MULTILINE)
        val summonTargets =
            listOf(
                Triple("CARD_SUMMON", "SYNC_NS", SUMMON_SYNC_ANCHOR),
                Triple("CARD_SP_SUMMON", "SYNC_SS", SP_SUMMON_SYNC_ANCHOR),
                Triple("CARD_EX_SUMMON", "SYNC_EX", EX_SUMMON_SYNC_ANCHOR),
                Triple("CARD_GENERATE", "SYNC_GEN", GEN_SUMMON_SYNC_ANCHOR),
            )
        for ((funcName, insId, legacyAnchor) in summonTargets) {
            if (legacyAnchor.containsMatchIn(out)) {
                out =
                    EraDuelPatchBase.replaceFirst(out, legacyAnchor) { mr ->
                        mr.groupValues[1] + EraDuelPatchBase.insBlock(insId, syncCall, "", sep) + mr.groupValues[2]
                    }
            } else if (out.contains("@$funcName")) {
                out =
                    EraDuelPatchBase.transformFunctionBody(out, funcName) { body ->
                        EraDuelPatchBase.replaceFirst(body, firstLoadupRegex) { mr ->
                            mr.groupValues[1] + EraDuelPatchBase.insBlock(insId, syncCall, "", sep)
                        }
                    }
            }
        }
        return EraDuelPatchBase.prependVersionTag(out, MOVE_TAG, sep)
    }

    // =========================================================================
    // 1. 00.カードフィルタ.ERB 极速替换块
    // =========================================================================
    private const val FAST_CARD_FILTER_BASIC_ERB = """@CARD_FILTER_BASIC(决斗者,原参照先,区域,地点,翻页数,检查旗帜,卡片ID,早期終了 = 0)
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 对面者
#DIMS DYNAMIC 执行者
#DIM DYNAMIC 翻页数
#DIMS DYNAMIC 原参照先
#DIMS DYNAMIC 参照先
#DIMS DYNAMIC 区域
#DIM DYNAMIC 地点
#DIM DYNAMIC 上级旗帜
#DIM DYNAMIC 上级值
#DIM DYNAMIC 参照先盖放上升, 30
#DIM DYNAMIC カウンタ
#DIM DYNAMIC カウンタB
#DIM DYNAMIC カウンタC
#DIM DYNAMIC カウンタD
#DIM DYNAMIC カウンタE
#DIM DYNAMIC カウンタF
#DIM DYNAMIC 检查旗帜
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 早期終了
#DIM DYNAMIC 搜索范围
#DIM DYNAMIC 选择卡片
#DIM DYNAMIC 条件达成
#DIM DYNAMIC 条件符合数
#DIM DYNAMIC 条件符合等级数
#DIM DYNAMIC 条件符合攻击力数
#DIM DYNAMIC 条件符合守备力数
#DIM DYNAMIC 条件符合魔力Ｃ数
#DIM DYNAMIC 条件符合Ｘ素材数
#DIM DYNAMIC 条件符合个别Ｃ数
#DIM DYNAMIC 条件符合恶性Ｃ数
#DIM DYNAMIC 条件符合药毒Ｃ数
#DIM DYNAMIC 当前最大攻击力
#DIM DYNAMIC 当前最小攻击力
#DIM DYNAMIC 对象卡片ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_USE_FAST
#DIM DYNAMIC L_CURSE

CALL 对面者判定(决斗者)
对面者 = %RESULTS%

VARSET 选择卡片, -1
VARSET 当前最大攻击力, -9999
VARSET 当前最小攻击力, 999999

L_CURSE = 0
IF 区域 != "上级"
	IF 决斗者 == "自己"
		SIF 自己_圣徒诅咒 >= 1
			L_CURSE = 1
	ELSEIF 决斗者 == "对方"
		SIF 对方_圣徒诅咒 >= 1
			L_CURSE = 1
	ENDIF
ENDIF

IF 原参照先 == "上级"
	SIF 效果范围场上 == 1
		参照先盖放上升:0 = 1
	SIF 效果范围魔陷 == 1
		参照先盖放上升:1 = 1
	SIF 效果范围手卡 == 1
		参照先盖放上升:2 = 1
	SIF 效果范围墓地 == 1
		参照先盖放上升:3 = 1
	SIF 效果范围卡组 == 1
		参照先盖放上升:4 = 1
	SIF 效果范围额外卡组 == 1
		参照先盖放上升:5 = 1
	SIF 效果范围除外 == 1
		参照先盖放上升:6 = 1

	SIF 效果范围对方场上 == 1
		参照先盖放上升:10 = 1
	SIF 效果范围对方魔陷 == 1
		参照先盖放上升:11 = 1
	SIF 效果范围对方手卡 == 1
		参照先盖放上升:12 = 1
	SIF 效果范围对方墓地 == 1
		参照先盖放上升:13 = 1
	SIF 效果范围对方卡组 == 1
		参照先盖放上升:14 = 1
	SIF 效果范围对方额外卡组 == 1
		参照先盖放上升:15 = 1
	SIF 效果范围对方除外 == 1
		参照先盖放上升:16 = 1
	上级旗帜 = 1
ENDIF

${'$'}INPUTLOOP
IF 上级旗帜
	IF 参照先盖放上升:カウンタB == 0
		カウンタB ++
		IF カウンタB <= 16
			GOTO INPUTLOOP
		ELSE
			GOTO INPUTSKIP
		ENDIF
	ENDIF
	IF カウンタB == 0
		原参照先 = 场上
	ELSEIF カウンタB == 1
		原参照先 = 魔陷
	ELSEIF カウンタB == 2
		原参照先 = 手卡
	ELSEIF カウンタB == 3
		原参照先 = 墓地
	ELSEIF カウンタB == 4
		原参照先 = 卡组
	ELSEIF カウンタB == 5
		原参照先 = 额外卡组
	ELSEIF カウンタB == 6
		原参照先 = 除外
	ELSEIF カウンタB == 10
		原参照先 = 对方场上
	ELSEIF カウンタB == 11
		原参照先 = 对方魔陷
	ELSEIF カウンタB == 12
		原参照先 = 对方手卡
	ELSEIF カウンタB == 13
		原参照先 = 对方墓地
	ELSEIF カウンタB == 14
		原参照先 = 对方卡组
	ELSEIF カウンタB == 15
		原参照先 = 对方额外卡组
	ELSEIF カウンタB == 16
		原参照先 = 对方除外
	ENDIF
ENDIF

; 圣徒诅咒整区短路（原版每张卡重复检查 500 次）
IF L_CURSE == 1 && (原参照先 == "墓地" || 原参照先 == "除外" || 原参照先 == "场上")
	IF 上级旗帜 && カウンタB <= 16
		カウンタB ++
		GOTO INPUTLOOP
	ENDIF
	GOTO INPUTSKIP
ENDIF

IF 原参照先 == "场上"
	搜索范围 = 5
	执行者 = %决斗者%
	参照先 = 场上
	上级值 = 0
ELSEIF 原参照先 == "魔陷"
	搜索范围 = 5
	执行者 = %决斗者%
	参照先 = 魔陷
	上级值 = 10
ELSEIF 原参照先 == "手卡"
	搜索范围 = 纸堆最大值
	执行者 = %决斗者%
	参照先 = 手卡
	上级值 = 100
ELSEIF 原参照先 == "墓地"
	搜索范围 = 纸堆最大值
	执行者 = %决斗者%
	参照先 = 墓地
	上级值 = 200
ELSEIF 原参照先 == "卡组"
	搜索范围 = (翻页数 != 0) ? 翻页数 # 纸堆最大值
	执行者 = %决斗者%
	参照先 = 卡组
	上级值 = 300
ELSEIF 原参照先 == "额外卡组"
	搜索范围 = (翻页数 != 0) ? 翻页数 # 纸堆最大值
	执行者 = %决斗者%
	参照先 = 额外卡组
	上级值 = 400
ELSEIF 原参照先 == "除外"
	搜索范围 = 纸堆最大值
	执行者 = %决斗者%
	参照先 = 除外
	上级值 = 500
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
ELSEIF 原参照先 == "对方手卡"
	搜索范围 = 纸堆最大值
	执行者 = %对面者%
	参照先 = 手卡
	上级值 = 2100
ELSEIF 原参照先 == "对方墓地"
	搜索范围 = 纸堆最大值
	执行者 = %对面者%
	参照先 = 墓地
	上级值 = 2200
ELSEIF 原参照先 == "对方卡组"
	搜索范围 = (翻页数 != 0) ? 翻页数 # 纸堆最大值
	执行者 = %对面者%
	参照先 = 卡组
	上级值 = 2300
ELSEIF 原参照先 == "对方额外卡组"
	搜索范围 = (翻页数 != 0) ? 翻页数 # 纸堆最大值
	执行者 = %对面者%
	参照先 = 额外卡组
	上级值 = 2400
ELSEIF 原参照先 == "对方除外"
	搜索范围 = 纸堆最大值
	执行者 = %对面者%
	参照先 = 除外
	上级值 = 2500
ELSE
	搜索范围 = 纸堆最大值
ENDIF

SIF 上级旗帜 == 0
	上级值 = 0

L_USE_FAST = 0
L_LIMIT = -1
IF (执行者 == "自己" || 执行者 == "对方") && GROUPMATCH(参照先, "场上", "魔陷", "手卡", "墓地", "卡组", "额外卡组", "除外")
	L_USE_FAST = 1
	L_LIMIT = MISTBELL_ZONE_LIMIT(执行者, 参照先)
ENDIF

IF L_LIMIT != 0
	L_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		IF L_USE_FAST == 1
			对象卡片ID = MISTBELL_FAST_GET_CARD(执行者, 参照先, カウンタ)
		ELSE
			对象卡片ID = GETVAR(@"%执行者%_%参照先%:カウンタ")
		ENDIF
		SIF 对象卡片ID == -1
			CONTINUE
		L_SEEN += 1
		SIF 对象卡片ID < -1
			GOTO MISTBELL_FB_NEXT

		IF 效果条件固定 > -1
			SIF !MATCH(效果条件固定, カウンタ)
				GOTO MISTBELL_FB_NEXT
		ENDIF
		IF 效果条件复数 > 0
			SIF MATCH(效果条件已选择, (カウンタ + 上级值))
				GOTO MISTBELL_FB_NEXT
		ENDIF
		IF 效果条件他所 > 0 && 原参照先 == 区域
			SIF カウンタ == 地点
				GOTO MISTBELL_FB_NEXT
		ENDIF

		条件达成 = 0
		IF 效果条件对方怪 && 原参照先 == "对方场上" && 检查旗帜 != 5
			条件达成 = 1
		ELSE
			CALL CARD_S_FILTER_SET(执行者, 参照先, カウンタ, 决斗者, 检查旗帜, 卡片ID)
			SIF RESULT == 1
				条件达成 = 1
			IF 条件达成 == 0 || 检查旗帜 == 5
				CALL CARD_FILTER_SET(执行者, 参照先, カウンタ, 决斗者, 检查旗帜, 卡片ID)
				SIF RESULT == 1
					条件达成 = 1
			ENDIF
		ENDIF
		SIF 条件达成 != 1
			GOTO MISTBELL_FB_NEXT

		IF 区域 == "上级"
			IF 执行者 == "自己"
				SIF 自己_MZ_不材:カウンタ >= 1
					GOTO MISTBELL_FB_NEXT
			ELSEIF 执行者 == "对方"
				SIF 对方_MZ_不材:カウンタ >= 1
					GOTO MISTBELL_FB_NEXT
			ELSE
				SIF GETVAR(@"%执行者%_MZ_不材:カウンタ") >= 1
					GOTO MISTBELL_FB_NEXT
			ENDIF
		ENDIF

		; CARD_CHECK_ADV 非计数存在性检查：找到第 1 张匹配卡立即全盘早退！
		IF 早期終了 == 1
			IF 决斗者 == "对方" && 区域 == "上级" && 参照先 == "场上"
				CALL ENEMY_RUTIN_SOZAI(对象卡片ID, 原参照先, カウンタ, 0, 通常怪兽)
				SIF RESULT >= 100000
					GOTO MISTBELL_FB_NEXT
			ENDIF
			条件符合数 = 1
			GOTO INPUTSKIP
		ENDIF

		IF 效果条件固名称启动 == 1
			TRYCALLFORM CARDNAME_{对象卡片ID}("名称")
			效果条件固名称:カウンタD = %RESULTS%
			カウンタD ++
		ENDIF
		IF 效果条件固属性启动 == 1
			TRYCALLFORM CARD_{对象卡片ID}("属性")
			效果条件固属性:カウンタE = RESULT
			カウンタE ++
		ENDIF
		IF 效果条件固种族启动 == 1
			TRYCALLFORM CARD_{对象卡片ID}("种族")
			效果条件固种族:カウンタF = RESULT
			カウンタF ++
		ENDIF

		; 检查旗帜 == 1 时原版 SKIPDISP 1 丢弃所有输出，直接跳过昂贵的 CARD_SETCOLOR / CARD_KANPRINT
		IF 决斗者 == "自己" && 检查旗帜 != 1
			IF (参照先 == "场上" || 参照先 == "魔陷") && 上级值 >= 2000
				IF 参照先 == "场上"
					CALL CARD_SETCOLOR(执行者, 参照先, カウンタ)
					TRYCALLFORM CARD_KANPRINT("对方场上", (カウンタ + 上级值), 对象卡片ID)
				ELSE
					CALL CARD_SETCOLOR(执行者, 参照先, カウンタ)
					TRYCALLFORM CARD_KANPRINT("对方魔陷", (カウンタ + 上级值), 对象卡片ID)
				ENDIF
				RESETCOLOR
			ELSE
				CALL CARD_SETCOLOR(执行者, 参照先, カウンタ)
				TRYCALLFORM CARD_KANPRINT(原参照先, (カウンタ + 上级值), 对象卡片ID)
				RESETCOLOR
			ENDIF
		ELSEIF 决斗者 == "对方"
			IF 区域 == "上级"
				IF 参照先 == "场上"
					CALL ENEMY_RUTIN_SOZAI(对象卡片ID, 原参照先, カウンタ, 0, 通常怪兽)
					SIF RESULT >= 100000
						GOTO MISTBELL_FB_NEXT
					VARSET RESULT
					CALL ENEMY_PRIORITY_FILTER(对象卡片ID, 原参照先, カウンタ)
					IF RESULT < 当前最小攻击力
						当前最小攻击力 = GETVAR(@"%执行者%_MZ_攻:カウンタ")
						选择卡片 = カウンタ + 上级值
					ENDIF
				ELSE
					VARSET RESULT
					TRYCALLFORM CARD_{对象卡片ID}("攻击力")
					IF RESULT < 当前最小攻击力
						当前最小攻击力 = RESULT
						选择卡片 = カウンタ + 上级值
					ENDIF
				ENDIF
			ELSE
				IF 效果条件大小反转 == 1
					VARSET RESULT
					CALL ENEMY_PRIORITY_FILTER(对象卡片ID, 原参照先, カウンタ)
					IF RESULT < 当前最小攻击力
						当前最小攻击力 = RESULT
						选择卡片 = カウンタ + 上级值
					ENDIF
				ELSE
					VARSET RESULT
					CALL ENEMY_PRIORITY_FILTER(对象卡片ID, 原参照先, カウンタ)
					IF RESULT > 当前最大攻击力
						当前最大攻击力 = RESULT
						选择卡片 = カウンタ + 上级值
					ENDIF
				ENDIF
			ENDIF
		ENDIF

		条件符合数 ++
		IF 参照先 == "场上"
			IF 执行者 == "自己"
				条件符合等级数 += 自己_MZ_星:カウンタ
				条件符合攻击力数 += 自己_MZ_攻:カウンタ
				条件符合守备力数 += 自己_MZ_守:カウンタ
				条件符合Ｘ素材数 += 自己_MZ_Ｘ:カウンタ + 1
				条件符合魔力Ｃ数 += 自己_MZ_魔Ｃ:カウンタ
				条件符合个别Ｃ数 += 自己_MZ_個Ｃ:カウンタ
				条件符合恶性Ｃ数 += 自己_MZ_恶Ｃ:カウンタ
				条件符合药毒Ｃ数 += 自己_MZ_薬Ｃ:カウンタ
			ELSE
				条件符合等级数 += 对方_MZ_星:カウンタ
				条件符合攻击力数 += 对方_MZ_攻:カウンタ
				条件符合守备力数 += 对方_MZ_守:カウンタ
				条件符合Ｘ素材数 += 对方_MZ_Ｘ:カウンタ + 1
				条件符合魔力Ｃ数 += 对方_MZ_魔Ｃ:カウンタ
				条件符合个别Ｃ数 += 对方_MZ_個Ｃ:カウンタ
				条件符合恶性Ｃ数 += 对方_MZ_恶Ｃ:カウンタ
				条件符合药毒Ｃ数 += 对方_MZ_薬Ｃ:カウンタ
			ENDIF
		ELSE
			TRYCALLFORM CARD_{对象卡片ID}("等级")
			条件符合等级数 += RESULT
			TRYCALLFORM CARD_{对象卡片ID}("攻击力")
			条件符合攻击力数 += RESULT
			TRYCALLFORM CARD_{对象卡片ID}("守备力")
			条件符合守备力数 += RESULT
			IF 参照先 == "魔陷"
				IF 执行者 == "自己"
					条件符合魔力Ｃ数 += 自己_魔_魔Ｃ:カウンタ
					条件符合个别Ｃ数 += 自己_魔_個Ｃ:カウンタ
					条件符合恶性Ｃ数 += 自己_魔_恶Ｃ:カウンタ
					条件符合药毒Ｃ数 += 自己_魔_薬Ｃ:カウンタ
				ELSE
					条件符合魔力Ｃ数 += 对方_魔_魔Ｃ:カウンタ
					条件符合个别Ｃ数 += 对方_魔_個Ｃ:カウンタ
					条件符合恶性Ｃ数 += 对方_魔_恶Ｃ:カウンタ
					条件符合药毒Ｃ数 += 对方_魔_薬Ｃ:カウンタ
				ENDIF
			ENDIF
		ENDIF
		SIF 翻页数 == 99
			BREAK

		${'$'}MISTBELL_FB_NEXT
		SIF L_LIMIT > 0 && L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 上级旗帜 && カウンタB <= 16
	カウンタB ++
	GOTO INPUTLOOP
ENDIF
${'$'}INPUTSKIP
VARSET RESULT
RESULT:1 = 条件符合数
RESULT:2 = 条件符合等级数
RESULT:3 = 条件符合攻击力数
RESULT:4 = 条件符合守备力数
RESULT:7 = 条件符合药毒Ｃ数
RESULT:8 = 条件符合魔力Ｃ数
RESULT:9 = 条件符合个别Ｃ数
RESULT:10 = 条件符合恶性Ｃ数
RESULT:11 = 条件符合Ｘ素材数
SKIPDISP 0

IF 决斗者 == "自己"
	SIF 检查旗帜 != 1
		CUSTOMDRAWLINE —
	RETURN 0
ELSEIF 决斗者 == "对方"
	IF 选择卡片 != -1
		RETURN 选择卡片
	ELSE
		RETURN 9999
	ENDIF
ENDIF"""

    private const val FAST_FILTER_SET_ENTRY_ERB = """ELSE
	IF 执行者 == "自己" || 执行者 == "对方"
		设置卡片ID = MISTBELL_FAST_GET_CARD(执行者, 参照先, カウンタ)
	ELSE
		设置卡片ID = GETVAR(@"%执行者%_%参照先%:カウンタ")
	ENDIF
	SIF 设置卡片ID == -1 || 设置卡片ID == 使用不可区域
		RETURN 戻り値
ENDIF"""

    // =========================================================================
    // 2. 98.デュエル用現在値.ERB 极速替换块（消灭 200 次 ERB FOR 循环）
    // =========================================================================
    private const val FAST_CURVAL_USED_FUNCS_ERB = """@已发动_D1(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 卡片ID <= 0
	RETURNF 0
IF 决斗者 == "自己"
	SIF 自己_D1カウンタ > 0 && FINDELEMENT(自己_已发动D1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF 对方_D1カウンタ > 0 && FINDELEMENT(对方_已发动D1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_D2(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 卡片ID <= 0
	RETURNF 0
IF 决斗者 == "自己"
	SIF 自己_D2カウンタ > 0 && FINDELEMENT(自己_已发动D2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF 对方_D2カウンタ > 0 && FINDELEMENT(对方_已发动D2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@效果已发动(决斗者,地点,区域)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 地点
#DIMS DYNAMIC 区域
IF 区域 == "场上"
	IF 决斗者 == "自己"
		RETURNF (自己_MZ_效毕:地点 != 0)
	ELSE
		RETURNF (对方_MZ_效毕:地点 != 0)
	ENDIF
ELSEIF 区域 == "魔陷"
	IF 决斗者 == "自己"
		RETURNF (自己_魔_效毕:地点 != 0)
	ELSE
		RETURNF (对方_魔_效毕:地点 != 0)
	ENDIF
ENDIF
RETURNF 0

@已发动_1(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_1 > 0 && FINDELEMENT(自己_已发动效果_1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_1 > 0 && FINDELEMENT(对方_已发动效果_1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_2(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_2 > 0 && FINDELEMENT(自己_已发动效果_2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_2 > 0 && FINDELEMENT(对方_已发动效果_2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_3(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_3 > 0 && FINDELEMENT(自己_已发动效果_3, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_3 > 0 && FINDELEMENT(对方_已发动效果_3, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_4(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_4 > 0 && FINDELEMENT(自己_已发动效果_4, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_4 > 0 && FINDELEMENT(对方_已发动效果_4, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_P1(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_P1 > 0 && FINDELEMENT(自己_已发动效果_P1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_P1 > 0 && FINDELEMENT(对方_已发动效果_P1, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_P2(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_P2 > 0 && FINDELEMENT(自己_已发动效果_P2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_P2 > 0 && FINDELEMENT(对方_已发动效果_P2, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已发动_P3(决斗者,卡片ID)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 决斗者 == "自己"
	SIF FINDELEMENT(自己_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 自己_发动カウンタ_P3 > 0 && FINDELEMENT(自己_已发动效果_P3, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ELSE
	SIF FINDELEMENT(对方_诱发已选择, 卡片ID) != -1
		RETURNF 1
	SIF 对方_发动カウンタ_P3 > 0 && FINDELEMENT(对方_已发动效果_P3, 卡片ID) != -1
		RETURNF 1
	RETURNF 0
ENDIF

@已纹章(决斗者,卡片ID,纹章种)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 纹章种
SIF 灰流丽检查 == 1 || 卡片ID <= 0
	RETURNF 0
SIF FINDELEMENT(诱发已选择, 卡片ID) != -1
	RETURNF 1
IF 纹章种 == 0
	IF 决斗者 == "自己"
		SIF (自己_永纹章カウンタ > 0 || 自己_永纹章:0 > 0) && FINDELEMENT(自己_永纹章, 卡片ID) != -1
			RETURNF 1
		SIF (自己_短纹章カウンタ > 0 || 自己_短纹章:0 > 0) && FINDELEMENT(自己_短纹章, 卡片ID) != -1
			RETURNF 1
		SIF (自己_永攻纹章カウンタ > 0 || 自己_永攻纹章:0 > 0) && FINDELEMENT(自己_永攻纹章, 卡片ID) != -1
			RETURNF 1
		SIF (自己_时限纹章カウンタ > 0 || 自己_时限纹章:0 > 0) && FINDELEMENT(自己_时限纹章, 卡片ID) != -1
			RETURNF 1
		SIF (自己_发动纹章カウンタ > 0 || 自己_发动纹章:0 > 0) && FINDELEMENT(自己_发动纹章, 卡片ID) != -1
			RETURNF 1
		RETURNF 0
	ELSE
		SIF (对方_永纹章カウンタ > 0 || 对方_永纹章:0 > 0) && FINDELEMENT(对方_永纹章, 卡片ID) != -1
			RETURNF 1
		SIF (对方_短纹章カウンタ > 0 || 对方_短纹章:0 > 0) && FINDELEMENT(对方_短纹章, 卡片ID) != -1
			RETURNF 1
		SIF (对方_永攻纹章カウンタ > 0 || 对方_永攻纹章:0 > 0) && FINDELEMENT(对方_永攻纹章, 卡片ID) != -1
			RETURNF 1
		SIF (对方_时限纹章カウンタ > 0 || 对方_时限纹章:0 > 0) && FINDELEMENT(对方_时限纹章, 卡片ID) != -1
			RETURNF 1
		SIF (对方_发动纹章カウンタ > 0 || 对方_发动纹章:0 > 0) && FINDELEMENT(对方_发动纹章, 卡片ID) != -1
			RETURNF 1
		RETURNF 0
	ENDIF
ENDIF
RETURNF 0"""

    // =========================================================================
    // 3. 21.カード誘発効果.ERB 极速替换块（10 个诱发/预约/纹章扫描函数）
    // =========================================================================
    private const val FAST_TRIGGER_ATK_ERB = """@CARD_ATKEFFECT(决斗者,战斗后旗帜)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 战斗后旗帜
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 效果种
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

IF 战斗后旗帜 == 1
	效果种 = 攻击后诱发
ELSE
	效果种 = 攻击时诱发
ENDIF

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "场上", カウンタ)
	SIF RESULT == 1
		CALLFORM CARD_STANBY(卡片_ID, 决斗者, 效果种, "场上", カウンタ)
NEXT

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "魔陷", カウンタ)
	SIF RESULT == 1
		CALLFORM CARD_STANBY(卡片_ID, 决斗者, 效果种, "魔陷", カウンタ)
NEXT

L_LIMIT = 手卡数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "手卡", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "手卡", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 决斗者, 效果种, "手卡", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "墓地", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 决斗者, 效果种, "墓地", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = MISTBELL_EX_COUNT(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "额外卡组", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "额外卡组", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 决斗者, 效果种, "额外卡组", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF


@CARD_ATKEFFECT_FORCE(决斗者,战斗后旗帜)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 战斗后旗帜
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 效果种
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

IF 战斗后旗帜 == 1
	效果种 = 攻击后强制诱发
	PRINTFORML 【确认战斗后的强制效果】
ELSE
	效果种 = 攻击时强制诱发
	PRINTFORML 【确认战斗前的强制效果】
ENDIF
PRINTL

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "场上", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "场上", カウンタ)
NEXT

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "魔陷", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "魔陷", カウンタ)
NEXT

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 99
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "墓地", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "墓地", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF"""

    private const val FAST_TRIGGER_SUM_START_ERB = """@CARD_SUMEFFECT_FORCE(决斗者)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

IF 决斗者 == "自己"
	SIF 自己_特殊阻害中止 >= 1
		RETURN 0
ELSE
	SIF 对方_特殊阻害中止 >= 1
		RETURN 0
ENDIF

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤强制诱发, "场上", カウンタ)
	IF RESULT == 1
		TRYCALLFORM CARDNAME_{卡片_ID}("名称")
		PRINTFORML 怪兽区域中%决斗者%的『{カウンタ}』%RESULTS%的强制效果发动！
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 召唤强制诱发, "场上", カウンタ)
	ENDIF
NEXT
FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤强制诱发, "魔陷", カウンタ)
	IF RESULT == 1
		TRYCALLFORM CARDNAME_{卡片_ID}("名称")
		PRINTFORML 魔法•陷阱区域中%决斗者%的『{カウンタ}』%RESULTS%的强制效果发动！
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 召唤强制诱发, "魔陷", カウンタ)
	ENDIF
NEXT

L_LIMIT = 手卡数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "手卡", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤强制诱发, "手卡", カウンタ)
			IF RESULT == 1
				TRYCALLFORM CARDNAME_{卡片_ID}("名称")
				PRINTFORML %决斗者%手卡中的『{カウンタ}』%RESULTS%的强制效果发动！
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 召唤强制诱发, "手卡", カウンタ)
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤强制诱发, "墓地", カウンタ)
			IF RESULT == 1
				TRYCALLFORM CARDNAME_{卡片_ID}("名称")
				PRINTFORML %决斗者%墓地中的『{カウンタ}』%RESULTS%的强制效果发动！
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 召唤强制诱发, "墓地", カウンタ)
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 特殊决斗种类 == 骑乘D
	IF 决斗者 == "自己"
		卡片_ID = 自己_引擎
	ELSE
		卡片_ID = 对方_引擎
	ENDIF
	IF 卡片_ID > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤强制诱发, "", 0)
		IF RESULT == 1
			TRYCALLFORM CARDNAME_{卡片_ID}("名称")
			PRINTFORML %决斗者%的引擎的%RESULTS%的强制效果发动！
			TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 召唤强制诱发, "", 0)
		ENDIF
	ENDIF
ENDIF


@CARD_SUMEFFECT(决斗者)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 选择卡片
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 有效果
#DIM DYNAMIC 已启动
#DIM DYNAMIC 已选择, 100
#DIM DYNAMIC 召发_效果ID, 100
#DIM DYNAMIC 召发_カウンタ
#DIMS DYNAMIC 召发_区域, 100
#DIM DYNAMIC 召发_地点, 100
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

IF 决斗者 == "自己"
	SIF 自己_特殊阻害中止 >= 1
		RETURN 0
ELSE
	SIF 对方_特殊阻害中止 >= 1
		RETURN 0
ENDIF

VARSET 已选择, -1
VARSET 诱发已选择, -1
${'$'}CHOICE_LOOP
VARSET 选择卡片, 999
VARSET 有效果

PRINTL
IF 召发_カウンタ >= 1 && 决斗者 == "自己"
	SETCOLOR C_GRAY
	FOR カウンタ, 0, 召发_カウンタ
		SIF カウンタ == 0
			PRINTL 已选择的卡片：
		CALL CARD_SELECT(决斗者, 已选择:カウンタ)
		TRYCALLFORM CARDNAME_{MISTBELL_FAST_GET_CARD(决斗者, 参照先（CS）, RESULT)}("名称")
		PRINTFORML 【{カウンタ,2}】%参照先（CS）%({选择卡片（CS）,3}) %RESULTS%
	NEXT
	RESETCOLOR
ENDIF

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	SIF 召发_カウンタ > 0 && MATCH(已选择, カウンタ)
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤诱发, "场上", カウンタ)
	IF RESULT == 1
		IF 决斗者 == "自己"
			CALL CARD_SETCOLOR("自己", "场上", カウンタ)
			CALLFORM CARD_KANPRINT("场上", カウンタ, 卡片_ID)
			RESETCOLOR
		ELSE
			选择卡片 = カウンタ
		ENDIF
		有效果 = 1
	ENDIF
NEXT
FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	SIF 召发_カウンタ > 0 && MATCH(已选择, カウンタ + 10)
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤诱发, "魔陷", カウンタ)
	IF RESULT == 1
		IF 决斗者 == "自己"
			CALL CARD_SETCOLOR("自己", "魔陷", カウンタ)
			CALLFORM CARD_KANPRINT("魔陷", カウンタ + 10, 卡片_ID)
			RESETCOLOR
		ELSE
			选择卡片 = カウンタ + 10
		ENDIF
		有效果 = 1
	ENDIF
NEXT

L_LIMIT = 手卡数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "手卡", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0 && !(召发_カウンタ > 0 && MATCH(已选择, カウンタ + 100))
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤诱发, "手卡", カウンタ)
			IF RESULT == 1
				IF 决斗者 == "自己"
					CALL CARD_SETCOLOR("自己", "手卡", カウンタ)
					CALLFORM CARD_KANPRINT("手卡", カウンタ + 100, 卡片_ID)
					RESETCOLOR
				ELSE
					选择卡片 = カウンタ + 100
				ENDIF
				有效果 = 1
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0 && !(召发_カウンタ > 0 && MATCH(已选择, カウンタ + 200))
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 召唤诱发, "墓地", カウンタ)
			IF RESULT == 1
				IF 决斗者 == "自己"
					CALL CARD_SETCOLOR("自己", "墓地", カウンタ)
					CALLFORM CARD_KANPRINT("墓地", カウンタ + 200, 卡片_ID)
					RESETCOLOR
				ELSE
					选择卡片 = カウンタ + 200
				ENDIF
				有效果 = 1
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 有效果 == 1 && 决斗者 == "自己"
	PRINTL
	PRINTFORML 　[1000] 不发动
	BINPUT
	选择卡片 = RESULT
	IF 选择卡片 != 1000
		已选择:召发_カウンタ = 选择卡片
		CALL CARD_SELECT(决斗者, 选择卡片)
		召发_区域:召发_カウンタ = %参照先（CS）%
		召发_地点:召发_カウンタ = 选择卡片（CS）
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, 参照先（CS）, RESULT)
		召发_效果ID:召发_カウンタ = 卡片_ID
		诱发已选择:召发_カウンタ = 卡片_ID
		召发_カウンタ ++
		GOTO CHOICE_LOOP
	ENDIF
ELSEIF 有效果 == 0
	选择卡片 = 999
ENDIF

VARSET 诱发已选择, -1
${'$'}INPUT_LOOP
IF 召发_效果ID > 0
	IF 召发_效果ID == MISTBELL_FAST_GET_CARD(决斗者, 召发_区域, 召发_地点)
		TRYCALLFORM CARDEFFECT_{召发_效果ID}(决斗者, 召唤诱发, 召发_区域, 召发_地点)
		已启动 = 1
	ENDIF
ENDIF

ARRAYREMOVE 召发_效果ID, 0, 1
ARRAYREMOVE 召发_区域, 0, 1
ARRAYREMOVE 召发_地点, 0, 1

召发_カウンタ --
SIF 召发_カウンタ <= 0
	召发_カウンタ = 0

SIF 召发_效果ID > 0
	GOTO INPUT_LOOP

RETURN 已启动


@CARD_STARTEFFECT_FORCE(决斗者)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片_ID

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 发动强制诱发, "场上", カウンタ)
	IF RESULT == 1
		TRYCALLFORM CARDNAME_{卡片_ID}("名称")
		PRINTFORML 怪兽区域中%决斗者%的『{カウンタ}』%RESULTS%的强制效果发动！
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 发动强制诱发, "场上", カウンタ)
	ENDIF
NEXT

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 发动强制诱发, "魔陷", カウンタ)
	IF RESULT == 1
		TRYCALLFORM CARDNAME_{卡片_ID}("名称")
		PRINTFORML 魔法•陷阱区域中%决斗者%的『{カウンタ}』%RESULTS%的强制效果发动！
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 发动强制诱发, "魔陷", カウンタ)
	ENDIF
NEXT

IF 决斗者 == "自己"
	IF 自己_发动纹章カウンタ > 0 || 自己_发动纹章:0 > 0
		FOR カウンタ, 0, 20
			卡片_ID = 自己_发动纹章:カウンタ
			SIF 卡片_ID <= 0
				CONTINUE
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}("自己", 发动纹章启动, "", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}("自己", 发动纹章启动, "", カウンタ)
		NEXT
	ENDIF
	IF 特殊决斗种类 == 骑乘D && 自己_引擎 > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{自己_引擎}("自己", 发动强制诱发, "", 0)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{自己_引擎}("自己", 发动强制诱发, "", 0)
	ENDIF
ELSE
	IF 对方_发动纹章カウンタ > 0 || 对方_发动纹章:0 > 0
		FOR カウンタ, 0, 20
			卡片_ID = 对方_发动纹章:カウンタ
			SIF 卡片_ID <= 0
				CONTINUE
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}("对方", 发动纹章启动, "", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}("对方", 发动纹章启动, "", カウンタ)
		NEXT
	ENDIF
	IF 特殊决斗种类 == 骑乘D && 对方_引擎 > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{对方_引擎}("对方", 发动强制诱发, "", 0)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{对方_引擎}("对方", 发动强制诱发, "", 0)
	ENDIF
ENDIF"""

    private const val FAST_TRIGGER_TIMER_SUBS_ERB = """@CARD_TIMERLOOP(发动时机,追加タイミング)
#DIMS DYNAMIC 执行者
#DIMS DYNAMIC 发动时机
#DIM DYNAMIC 追加タイミング
#DIM DYNAMIC 效果种
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC カウンタ
#DIMS DYNAMIC 非回合玩家
#DIM DYNAMIC 非回合実行済
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

SELECTCASE 发动时机
	CASE "回合开始时"
		效果种 = 回合开始时
	CASE "战斗开始时"
		效果种 = 战斗开始时
	CASE "回合结束时"
		效果种 = 回合结束时
	CASE "战斗阶段结束时"
		效果种 = 战斗阶段结束时
ENDSELECT

CALL 对面者判定(回合玩家)
非回合玩家 = %RESULTS%
执行者 = %回合玩家%

${'$'}NEXTPLAYER_LOOP
SIF 追加タイミング == 0
	CALL CARD_TIMERLOOP_FORCE(执行者, 发动时机)

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "场上", カウンタ)
	SIF RESULT == 1
		CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "场上", カウンタ)
NEXT
FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "魔陷", カウンタ)
	SIF RESULT == 1
		CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "魔陷", カウンタ)
NEXT

L_LIMIT = 手卡数(执行者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "手卡", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "手卡", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "手卡", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(执行者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "墓地", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "墓地", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 除外数(执行者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "除外", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "除外", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "除外", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = MISTBELL_EX_COUNT(执行者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(执行者, "额外卡组", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(执行者, 效果种, "额外卡组", カウンタ)
			SIF RESULT == 1
				CALLFORM CARD_STANBY(卡片_ID, 执行者, 效果种, "额外卡组", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 非回合実行済 != 1
	执行者 = %非回合玩家%
	非回合実行済 = 1
	GOTO NEXTPLAYER_LOOP
ENDIF


@CARD_TIMERLOOP_FORCE(决斗者, 发动时机)
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 发动时机
#DIM DYNAMIC 效果种
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

SELECTCASE 发动时机
	CASE "回合开始时"
		效果种 = 回合开始时强制
	CASE "战斗开始时"
		效果种 = 战斗开始时强制
	CASE "回合结束时"
		效果种 = 回合结束时强制
	CASE "战斗阶段结束时"
		效果种 = 战斗阶段结束时强制
ENDSELECT

FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "场上", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "场上", カウンタ)
NEXT
FOR カウンタ, 0, 5
	卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF 卡片_ID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "魔陷", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "魔陷", カウンタ)
NEXT

L_LIMIT = 手卡数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "手卡", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "手卡", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "手卡", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "墓地", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "墓地", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 除外数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "除外", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "除外", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "除外", カウンタ)
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

${'$'}RESTART_ACT
L_LIMIT = MISTBELL_EX_COUNT(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = MISTBELL_FAST_GET_CARD(决斗者, "额外卡组", カウンタ)
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{卡片_ID}(决斗者, 效果种, "额外卡组", カウンタ)
			IF RESULT == 1
				TRYCALLFORM CARDEFFECT_{卡片_ID}(决斗者, 效果种, "额外卡组", カウンタ)
				GOTO RESTART_ACT
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF


@CARD_SUBSTEFFECT(决斗者,地点,区域,卡片_ID,行先旗帜)
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 区域
#DIM DYNAMIC 地点
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC 选择卡片
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 有效果
#DIM DYNAMIC 行先旗帜
#DIM DYNAMIC L_CID
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_WTYPE
#DIM DYNAMIC L_EQUIP

VARSET 破坏对象地点
VARSET 破坏对象ID
VARSET 破坏种类
VARSET 破坏对象区域
VARSET 选择卡片, 999

破坏对象地点 = 地点
破坏对象ID = 卡片_ID
破坏对象区域 = %区域%

IF 行先旗帜 == 战斗破坏行
	破坏种类 = 战斗
ELSEIF 行先旗帜 == 破坏行 || 行先旗帜 == 破坏除外行
	破坏种类 = 效果
ELSEIF 行先旗帜 == 手卡行
	破坏种类 = 手卡
ELSEIF 行先旗帜 == 卡组行
	破坏种类 = 卡组
ELSEIF 行先旗帜 == 魔陷行
	破坏种类 = 魔陷
ELSEIF 行先旗帜 == 除外行
	破坏种类 = 除外
ELSE
	破坏种类 = 其他
ENDIF

PRINTFORML 【确认代替效果】
PRINTL

FOR カウンタ, 0, 5
	L_CID = MISTBELL_FAST_GET_CARD(决斗者, "场上", カウンタ)
	SIF L_CID <= 0 || L_CID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{L_CID}(决斗者, 身代效果, "场上", カウンタ)
	IF RESULT == 1
		IF 决斗者 == "自己"
			CALL CARD_SETCOLOR("自己", "场上", カウンタ)
			CALLFORM CARD_KANPRINT("场上", カウンタ, L_CID)
			RESETCOLOR
		ELSE
			选择卡片 = カウンタ
		ENDIF
		有效果 = 1
	ENDIF
NEXT

FOR カウンタ, 0, 5
	L_CID = MISTBELL_FAST_GET_CARD(决斗者, "魔陷", カウンタ)
	SIF L_CID <= 0
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{L_CID}(决斗者, 身代效果, "魔陷", カウンタ)
	IF RESULT == 1
		IF 决斗者 == "自己"
			CALL CARD_SETCOLOR("自己", "魔陷", カウンタ)
			CALLFORM CARD_KANPRINT("魔陷", カウンタ + 10, L_CID)
			RESETCOLOR
		ELSE
			选择卡片 = カウンタ + 10
		ENDIF
		有效果 = 1
	ELSEIF 破坏对象区域 == "场上"
		IF 决斗者 == "自己"
			L_WTYPE = 自己_魔_武种:カウンタ
			L_EQUIP = 自己_魔_装:カウンタ
		ELSE
			L_WTYPE = 对方_魔_武种:カウンタ
			L_EQUIP = 对方_魔_装:カウンタ
		ENDIF
		IF GETBIT(L_WTYPE, 2) == 1 && GROUPMATCH(破坏种类, "效果", "战斗") && 破坏对象地点 == L_EQUIP
			IF 决斗者 == "自己"
				CALL CARD_SETCOLOR("自己", "魔陷", カウンタ)
				CALLFORM CARD_KANPRINT("魔陷", カウンタ + 10, L_CID, 31)
				RESETCOLOR
			ELSE
				选择卡片 = カウンタ + 10
			ENDIF
			有效果 = 1
		ENDIF
	ENDIF
NEXT

L_LIMIT = 手卡数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		L_CID = MISTBELL_FAST_GET_CARD(决斗者, "手卡", カウンタ)
		SIF L_CID == -1
			CONTINUE
		L_SEEN += 1
		IF L_CID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}(决斗者, 身代效果, "手卡", カウンタ)
			IF RESULT == 1
				IF 决斗者 == "自己"
					CALL CARD_SETCOLOR("自己", "手卡", カウンタ)
					CALLFORM CARD_KANPRINT("手卡", カウンタ + 100, L_CID)
					RESETCOLOR
				ELSE
					选择卡片 = カウンタ + 100
				ENDIF
				有效果 = 1
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 墓地数(决斗者)
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		L_CID = MISTBELL_FAST_GET_CARD(决斗者, "墓地", カウンタ)
		SIF L_CID == -1
			CONTINUE
		L_SEEN += 1
		IF L_CID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}(决斗者, 身代效果, "墓地", カウンタ)
			IF RESULT == 1
				IF 决斗者 == "自己"
					CALL CARD_SETCOLOR("自己", "墓地", カウンタ)
					CALLFORM CARD_KANPRINT("墓地", カウンタ + 200, L_CID)
					RESETCOLOR
				ELSE
					选择卡片 = カウンタ + 200
				ENDIF
				有效果 = 1
			ENDIF
		ENDIF
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 有效果 == 1 && 决斗者 == "自己"
	PRINTL
	PRINTFORML 　[1000] 不发动
	BINPUT
	选择卡片 = RESULT
ELSEIF 有效果 == 0
	选择卡片 = 999
ENDIF

VARSET RESULT
IF 选择卡片 == 1000
	PRINTL 未触发
	RETURN 0
ELSEIF INRANGE(选择卡片, 0, 5)
	TRYCALLFORM CARDEFFECT_{MISTBELL_FAST_GET_CARD(决斗者, "场上", 选择卡片)}(决斗者, 身代效果, "场上", 选择卡片)
	RETURN RESULT
ELSEIF INRANGE(选择卡片, 10, 15)
	选择卡片 -= 10
	IF (决斗者 == "自己" && GETBIT(自己_魔_武种:选择卡片, 2) == 1) || (决斗者 == "对方" && GETBIT(对方_魔_武种:选择卡片, 2) == 1)
		CALL CARD_DISPOSE(决斗者, "魔陷", 选择卡片)
		RETURN 1
	ENDIF
	TRYCALLFORM CARDEFFECT_{MISTBELL_FAST_GET_CARD(决斗者, "魔陷", 选择卡片)}(决斗者, 身代效果, "魔陷", 选择卡片)
	RETURN RESULT
ELSEIF INRANGE(选择卡片, 100, 199)
	选择卡片 -= 100
	TRYCALLFORM CARDEFFECT_{MISTBELL_FAST_GET_CARD(决斗者, "手卡", 选择卡片)}(决斗者, 身代效果, "手卡", 选择卡片)
	RETURN RESULT
ELSEIF INRANGE(选择卡片, 200, 299)
	选择卡片 -= 200
	TRYCALLFORM CARDEFFECT_{MISTBELL_FAST_GET_CARD(决斗者, "墓地", 选择卡片)}(决斗者, 身代效果, "墓地", 选择卡片)
	RETURN RESULT
ELSEIF 选择卡片 == 999
	RETURN 0
ENDIF"""

    private const val FAST_TRIGGER_RESERV_EMBLEM_ERB = """@CARD_RESERV_ACT(发动时机,追加タイミング)
#DIMS DYNAMIC 执行者
#DIMS DYNAMIC 发动时机
#DIM DYNAMIC 效果种
#DIM DYNAMIC カウンタ
#DIMS DYNAMIC 非回合玩家
#DIM DYNAMIC 非回合実行済
#DIM DYNAMIC 发动有效果
#DIM DYNAMIC 追加タイミング
#DIM DYNAMIC L_CID

CALL 对面者判定(回合玩家)
非回合玩家 = %RESULTS%
执行者 = %回合玩家%

SELECTCASE 发动时机
	CASE "回合开始时"
		效果种 = 回合开始时预约
	CASE "战斗开始时"
		效果种 = 25
	CASE "回合结束时"
		效果种 = 回合结束时预约
ENDSELECT

${'$'}NEXTPLAYER_LOOP
IF 发动时机 == "回合开始时"
	IF 执行者 == "自己"
		IF 自己_始预约カウンタ > 0 || 自己_始预约效果:0 > 0
			FOR カウンタ, 0, 20
				L_CID = 自己_始预约效果:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 效果种, "墓地", カウンタ)
				IF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 效果种, "墓地", カウンタ)
					发动有效果 = 1
				ENDIF
			NEXT
		ENDIF
		VARSET 自己_始预约效果
		VARSET 自己_始预约カウンタ
	ELSE
		IF 对方_始预约カウンタ > 0 || 对方_始预约效果:0 > 0
			FOR カウンタ, 0, 20
				L_CID = 对方_始预约效果:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 效果种, "墓地", カウンタ)
				IF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 效果种, "墓地", カウンタ)
					发动有效果 = 1
				ENDIF
			NEXT
		ENDIF
		VARSET 对方_始预约效果
		VARSET 对方_始预约カウンタ
	ENDIF
ELSEIF 发动时机 == "回合结束时"
	IF 执行者 == "自己"
		IF 自己_预约カウンタ > 0 || 自己_预约效果:0 > 0
			FOR カウンタ, 0, 20
				L_CID = 自己_预约效果:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 效果种, "墓地", カウンタ)
				IF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 效果种, "墓地", カウンタ)
					发动有效果 = 1
				ENDIF
			NEXT
		ENDIF
		VARSET 自己_预约效果
		VARSET 自己_预约カウンタ
	ELSE
		IF 对方_预约カウンタ > 0 || 对方_预约效果:0 > 0
			FOR カウンタ, 0, 20
				L_CID = 对方_预约效果:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 效果种, "墓地", カウンタ)
				IF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 效果种, "墓地", カウンタ)
					发动有效果 = 1
				ENDIF
			NEXT
		ENDIF
		VARSET 对方_预约效果
		VARSET 对方_预约カウンタ
	ENDIF
ENDIF

IF 追加タイミング == 0
	IF 执行者 == "自己" && (自己_时限纹章カウンタ > 0 || 自己_时限纹章:0 > 0)
		FOR カウンタ, 0, 20
			L_CID = 自己_时限纹章:カウンタ
			SIF L_CID <= 0
				CONTINUE
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("自己", 时限纹章启动, "", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("自己", 时限纹章启动, "", カウンタ)
		NEXT
	ELSEIF 执行者 == "对方" && (对方_时限纹章カウンタ > 0 || 对方_时限纹章:0 > 0)
		FOR カウンタ, 0, 20
			L_CID = 对方_时限纹章:カウンタ
			SIF L_CID <= 0
				CONTINUE
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("对方", 时限纹章启动, "", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("对方", 时限纹章启动, "", カウンタ)
		NEXT
	ENDIF
ENDIF

IF 非回合実行済 != 1
	执行者 = %非回合玩家%
	非回合実行済 = 1
	GOTO NEXTPLAYER_LOOP
ENDIF

RETURN (发动有效果 == 1) ? 1 # 0


@CARD_EMBLEM_ACT(执行者,发动时机)
#DIMS DYNAMIC 执行者
#DIMS DYNAMIC 发动时机
#DIM DYNAMIC カウンタ
#DIM DYNAMIC L_CID

SELECTCASE 发动时机
	CASE "攻纹章"
		IF 执行者 == "自己"
			SIF 自己_攻纹章カウンタ <= 0 && 自己_攻纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 自己_攻纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 攻纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 攻纹章启动, "", カウンタ)
			NEXT
		ELSE
			SIF 对方_攻纹章カウンタ <= 0 && 对方_攻纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 对方_攻纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 攻纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 攻纹章启动, "", カウンタ)
			NEXT
		ENDIF
	CASE "短纹章"
		IF 执行者 == "自己"
			SIF 自己_短纹章カウンタ <= 0 && 自己_短纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 自己_短纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 短纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 短纹章启动, "", カウンタ)
			NEXT
		ELSE
			SIF 对方_短纹章カウンタ <= 0 && 对方_短纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 对方_短纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 短纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 短纹章启动, "", カウンタ)
			NEXT
		ENDIF
	CASE "永纹章"
		IF 执行者 == "自己"
			SIF 自己_永纹章カウンタ <= 0 && 自己_永纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 自己_永纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 永纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 永纹章启动, "", カウンタ)
			NEXT
		ELSE
			SIF 对方_永纹章カウンタ <= 0 && 对方_永纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 对方_永纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 永纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 永纹章启动, "", カウンタ)
			NEXT
		ENDIF
	CASE "永攻纹章"
		IF 执行者 == "自己"
			SIF 自己_永攻纹章カウンタ <= 0 && 自己_永攻纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 自己_永攻纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("自己", 永攻纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("自己", 永攻纹章启动, "", カウンタ)
			NEXT
		ELSE
			SIF 对方_永攻纹章カウンタ <= 0 && 对方_永攻纹章:0 <= 0
				RETURN 0
			FOR カウンタ, 0, 20
				L_CID = 对方_永攻纹章:カウンタ
				SIF L_CID <= 0
					CONTINUE
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_CID}("对方", 永攻纹章启动, "", カウンタ)
				SIF RESULT == 1
					TRYCALLFORM CARDEFFECT_{L_CID}("对方", 永攻纹章启动, "", カウンタ)
			NEXT
		ENDIF
ENDSELECT"""

    // =========================================================================
    // 4. DUEL_ENEMY_TURN.ERB 极速重写版（消灭 11 轮 500 格空扫与 GETVAR）
    // =========================================================================
    private const val FAST_ENEMY_TURN_REWRITE_ERB = """;MISTBELL_OCG_ENEMY_V1
;====================================================================
; 对手 AI 回合（极速等价版：11 轮 500 格循环全部改直读数组 + 实际张数早退）
;====================================================================
@ENEMYTURN_BASIC
#DIM DYNAMIC カウンタ
#DIM DYNAMIC カウンタB
#DIM DYNAMIC カウンタC
#DIM DYNAMIC 选择卡片
#DIM DYNAMIC 召唤卡片
#DIM DYNAMIC 能够解放
#DIM DYNAMIC 攻击诱导旗帜
#DIM DYNAMIC 当前攻击力
#DIM DYNAMIC 当前最大攻击力
#DIM DYNAMIC 当前最大攻击力_自己
#DIM DYNAMIC 当前最少攻击力_自己
#DIM DYNAMIC 攻击元
#DIM DYNAMIC 攻击先
#DIM DYNAMIC 发动卡片_ID
#DIM DYNAMIC 确认卡片_ID
#DIM DYNAMIC 召唤卡片_ID
#DIM DYNAMIC 卡片等级
#DIMS DYNAMIC 参照先
#DIMS DYNAMIC 设定参照先
#DIM DYNAMIC 效果种类
#DIM DYNAMIC 设置效果种类
#DIM DYNAMIC 最大PRI值
#DIM DYNAMIC 搜索范围
#DIM DYNAMIC L_EX_CNT
#DIM DYNAMIC L_HAND_CNT
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

IF 主要阶段移行 == 0
	主要阶段移行 = 1
	CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 100)
ENDIF

L_EX_CNT = MISTBELL_EX_COUNT("对方")
IF 主要阶段 == 1 && L_EX_CNT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		确认卡片_ID = 对方_额外卡组:カウンタ
		SIF 确认卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 确认卡片_ID > 0
			TRYCALLFORM CARD_{确认卡片_ID}("种类")
			IF RESULT != 融合
				CALL RESETCONDITION
				TRYCALLFORM CARDSUMMON_{确认卡片_ID}("对方", カウンタ, 1)
				IF RESULT == 1 && 回合玩家 == "对方" && 战斗阶段 == 0
					CALL CARD_EXDECK("对方", 1)
					SIF RESULT == 1
						RETURN 0
				ENDIF
			ENDIF
		ENDIF
		SIF L_SEEN >= L_EX_CNT
			BREAK
	NEXT
ENDIF

; ---- 效果发动检查 ----
VARSET カウンタB
VARSET 选择卡片, -1
VARSET 最大PRI值, -1
${'$'}INPUT_EFFECT_LOOP
IF カウンタB == 0
	搜索范围 = 纸堆最大值
	参照先 = 手卡
	效果种类 = 手卡启动
ELSEIF カウンタB == 1
	搜索范围 = 纸堆最大值
	参照先 = 手卡
	效果种类 = P设置效果
ELSEIF カウンタB == 2
	搜索范围 = 纸堆最大值
	参照先 = 手卡
	效果种类 = 效果特殊召唤
ELSEIF カウンタB == 3
	搜索范围 = 纸堆最大值
	参照先 = 墓地
	效果种类 = 效果特殊召唤
ELSEIF カウンタB == 4
	搜索范围 = 5
	参照先 = 场上
	效果种类 = 场上启动
ELSEIF カウンタB == 5
	搜索范围 = 5
	参照先 = 魔陷
	效果种类 = 魔陷启动
ELSEIF カウンタB == 6
	搜索范围 = 纸堆最大值
	参照先 = 墓地
	效果种类 = 墓地启动
ENDIF
IF GROUPMATCH(效果种类, P设置效果, 效果特殊召唤) && 主要阶段 != 1
	カウンタB ++
	GOTO INPUT_EFFECT_LOOP
ENDIF

L_LIMIT = MISTBELL_ZONE_LIMIT("对方", 参照先)
IF L_LIMIT != 0
	L_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		确认卡片_ID = MISTBELL_FAST_GET_CARD("对方", 参照先, カウンタ)
		SIF 确认卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 确认卡片_ID > 0 && 确认卡片_ID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{确认卡片_ID}("对方", 效果种类, 参照先, カウンタ)
			IF RESULT == 1
				CALL ENEMY_RUTIN_ACT_EFFECT(效果种类, 参照先, カウンタ, 确认卡片_ID)
				IF RESULT > 最大PRI值
					最大PRI值 = RESULT
					选择卡片 = カウンタ
					设定参照先 = %参照先%
					设置效果种类 = 效果种类
				ENDIF
			ENDIF
		ENDIF
		SIF L_LIMIT > 0 && L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF
IF カウンタB < 6
	カウンタB ++
	GOTO INPUT_EFFECT_LOOP
ENDIF

IF 选择卡片 != -1
	发动卡片_ID = MISTBELL_FAST_GET_CARD("对方", 设定参照先, 选择卡片)
	IF 设定参照先 == "手卡"
		CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 4, 发动卡片_ID, 1)
	ELSEIF 设定参照先 == "场上"
		CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 4, 发动卡片_ID, 2)
	ELSEIF 设定参照先 == "魔陷"
		CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 4, 发动卡片_ID, 3)
	ELSEIF 设定参照先 == "墓地"
		CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 4, 发动卡片_ID, 4)
	ENDIF
	SETCOLOR C_W_RED
	CUSTOMDRAWLINE —
	TRYCALLFORM CARDNAME_{发动卡片_ID}("名称")
	PRINTFORMW 对方通过“%设定参照先%”，宣言发动『{选择卡片}』%RESULTS% 的效果！
	CUSTOMDRAWLINE —
	RESETCOLOR
	IF GROUPMATCH(设置效果种类, P设置效果, 效果特殊召唤)
		TRYCALLFORM CARDEFFECT_{发动卡片_ID}("对方", 设置效果种类, 设定参照先, 选择卡片)
		CALL CARD_FINAL(回合玩家)
		RETURN 0
	ENDIF
	TRYCALLFORM CARD_STANBY(发动卡片_ID, "对方", 设置效果种类, 设定参照先, 选择卡片)
	CALL CARD_FINAL(回合玩家)
	RETURN 0
ENDIF

; ---- 额外卡组效果启动 ----
VARSET 选择卡片, -1
L_EX_CNT = MISTBELL_EX_COUNT("对方")
IF L_EX_CNT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		确认卡片_ID = 对方_额外卡组:カウンタ
		SIF 确认卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		IF 确认卡片_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{确认卡片_ID}("对方", 额外卡组启动, "额外卡组", カウンタ)
			IF RESULT == 1
				选择卡片 = カウンタ
				BREAK
			ENDIF
		ENDIF
		SIF L_SEEN >= L_EX_CNT
			BREAK
	NEXT
ENDIF
IF 选择卡片 != -1
	TRYCALLFORM CARDEFFECT_{对方_额外卡组:选择卡片}("对方", 额外卡组启动, "额外卡组", 选择卡片)
	CALL CARD_FINAL(回合玩家)
	RETURN 0
ENDIF

; ---- 骑乘推进器 ----
IF 特殊决斗种类 == 骑乘D && 对方_推进器 > 0
	VARSET RESULT
	TRYCALLFORM CARDCAN_{对方_推进器}("对方", 推进器启动, "")
	IF RESULT == 1
		CUSTOMDRAWLINE —
		TRYCALLFORM CARDNAME_{对方_推进器}("名称")
		PRINTFORMW 对方发动了推进器，并宣言了%RESULTS%的效果发动！
		CUSTOMDRAWLINE —
		RESETCOLOR
		TRYCALLFORM CARDEFFECT_{对方_推进器}("对方", 推进器启动, "")
		CALL CARD_FINAL(回合玩家)
		RETURN 0
	ENDIF
ENDIF

; ---- 主要阶段处理 ----
IF 主要阶段 == 1
	L_HAND_CNT = 手卡数("对方")
	IF L_HAND_CNT > 0
		L_SEEN = 0
		FOR カウンタ, 0, 纸堆最大值
			确认卡片_ID = 对方_手卡:カウンタ
			SIF 确认卡片_ID == -1
				CONTINUE
			L_SEEN += 1
			IF 确认卡片_ID > 0
				VARSET RESULT
				TRYCALLFORM CARD_{确认卡片_ID}("极限")
				IF RESULT > 0
					VARSET RESULT
					TRYCALLFORM CARDSUMMON_{确认卡片_ID}("对方", カウンタ, 1)
					IF RESULT >= 1
						TRYCALLFORM CARDNAME_{确认卡片_ID}("名称")
						PRINTFORMW 对方从手牌发动了『{カウンタ}』%RESULTS%的极限宣言！
						CALL MAXSUMMON("对方", カウンタ, "手卡")
						RETURN 0
					ENDIF
				ENDIF
			ENDIF
			SIF L_SEEN >= L_HAND_CNT
				BREAK
		NEXT
	ENDIF

	FOR カウンタ, 0, 5
		确认卡片_ID = 对方_魔陷:カウンタ
		SIF 确认卡片_ID <= 0
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{确认卡片_ID}("对方", 灵摆召唤启动, "手卡", カウンタ)
		IF RESULT == 1
			TRYCALLFORM CARDNAME_{确认卡片_ID}("名称")
			PRINTFORMW 对方宣言了通过『{カウンタ}』%RESULTS%进行的灵摆召唤。
			TRYCALLFORM CARDEFFECT_{确认卡片_ID}("对方", 灵摆召唤启动, "魔陷", カウンタ)
			RETURN 0
		ENDIF
	NEXT

	; 通常召唤
	召唤卡片 = -1
	VARSET 当前最大攻击力, -1
	VARSET 能够解放
	IF L_HAND_CNT > 0 && (召唤权 >= 1 || 追加召唤权 >= 1)
		L_SEEN = 0
		FOR カウンタ, 0, 纸堆最大值
			召唤卡片_ID = 对方_手卡:カウンタ
			SIF 召唤卡片_ID == -1
				CONTINUE
			L_SEEN += 1
			SIF 召唤卡片_ID <= 0
				GOTO MISTBELL_ET_NS_NEXT
			TRYCALLFORM CARD_{召唤卡片_ID}("种类")
			SIF !GROUPMATCH(RESULT, 效果怪兽, 通常怪兽)
				GOTO MISTBELL_ET_NS_NEXT
			TRYCALLFORM CARD_{召唤卡片_ID}("等级")
			卡片等级 = RESULT - 对方_手_一星:カウンタ
			SIF 卡片等级 <= 1
				卡片等级 = 1
			CALL CARD_NS_CHECK_OK("对方", カウンタ)
			IF RESULT == 0
				TRYCALLFORM CARDCAN_{召唤卡片_ID}("对方", 效果召唤, "手卡", カウンタ)
				SIF RESULT != 1
					GOTO MISTBELL_ET_NS_NEXT
			ENDIF
			SELECTCASE 卡片等级
				CASE 0 TO 4
					SIF 怪兽数("对方") >= 5
						GOTO MISTBELL_ET_NS_NEXT
				CASE 5 TO 99
					VARSET RESULT
					TRYCALLFORM CARDCAN_{召唤卡片_ID}("对方", 效果召唤, "手卡", カウンタ)
					IF RESULT != 1
						能够解放 = 0
						FOR カウンタC, 0, 5
							确认卡片_ID = 对方_场上:カウンタC
							SIF 确认卡片_ID <= 0 || 确认卡片_ID == 使用不可区域 || 对方_MZ_不材:カウンタC >= 1
								CONTINUE
							VARSET RESULT
							TRYCALLFORM CARD_{召唤卡片_ID}("攻击力")
							当前攻击力 = RESULT
							CALL ENEMY_RUTIN_PRIORITY(召唤卡片_ID, カウンタ, 1, 1)
							当前攻击力 += RESULT
							CALL ENEMY_RUTIN_SOZAI(确认卡片_ID, "场上", カウンタC, 召唤卡片_ID, 通常怪兽)
							SIF RESULT >= 100000
								CONTINUE
							SIF RESULT < 当前攻击力
								能够解放 ++
						NEXT
						SIF INRANGE(卡片等级, 5, 6) && 能够解放 == 0
							GOTO MISTBELL_ET_NS_NEXT
						SIF INRANGE(卡片等级, 7, 99) && 能够解放 <= 1
							GOTO MISTBELL_ET_NS_NEXT
					ENDIF
			ENDSELECT
			VARSET RESULT
			TRYCALLFORM CARD_{召唤卡片_ID}("攻击力")
			当前攻击力 = RESULT
			CALL ENEMY_RUTIN_PRIORITY(召唤卡片_ID, カウンタ, 1)
			当前攻击力 += RESULT
			IF 当前攻击力 > 当前最大攻击力
				当前最大攻击力 = 当前攻击力
				召唤卡片 = カウンタ
			ENDIF
			${'$'}MISTBELL_ET_NS_NEXT
			SIF L_SEEN >= L_HAND_CNT
				BREAK
		NEXT
	ENDIF

	CALL CARD_NS_CHECK_OK("对方", 召唤卡片)
	IF RESULT != 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{对方_手卡:召唤卡片}("对方", 效果召唤, "手卡", 召唤卡片)
		IF RESULT == 1
			IF 对方_手_召可:召唤卡片 >= 1
				CALL CARD_SUMMON_SHORI("对方", 召唤卡片, "攻击表示", 4)
			ELSE
				CALL CARD_SUMMON_SHORI("对方", 召唤卡片, "攻击表示", 2)
			ENDIF
			IF RESULT == 1
				CALL CARD_FINAL(回合玩家)
				RETURN 0
			ENDIF
		ELSE
			IF 对方_手_召可:召唤卡片 >= 1
				CALL CARD_SUMMON_SHORI("对方", 召唤卡片, "攻击表示", 3)
			ELSE
				CALL CARD_SUMMON_SHORI("对方", 召唤卡片, "攻击表示")
			ENDIF
			IF RESULT == 1
				CALL CARD_FINAL(回合玩家)
				RETURN 0
			ENDIF
		ENDIF
	ELSE
		PRINTL
	ENDIF

	${'$'}SUMMON_SKIP
	L_EX_CNT = MISTBELL_EX_COUNT("对方")
	IF 主要阶段 == 1 && L_EX_CNT > 0
		L_SEEN = 0
		FOR カウンタ, 0, 纸堆最大值
			确认卡片_ID = 对方_额外卡组:カウンタ
			SIF 确认卡片_ID == -1
				CONTINUE
			L_SEEN += 1
			IF 确认卡片_ID > 0
				TRYCALLFORM CARD_{确认卡片_ID}("种类")
				IF RESULT != 融合
					CALL RESETCONDITION
					TRYCALLFORM CARDSUMMON_{确认卡片_ID}("对方", カウンタ, 1)
					IF RESULT == 1 && 回合玩家 == "对方" && 战斗阶段 == 0
						CALL CARD_EXDECK("对方")
						SIF RESULT == 1
							RETURN 0
					ENDIF
				ENDIF
			ENDIF
			SIF L_SEEN >= L_EX_CNT
				BREAK
		NEXT
	ENDIF

	VARSET 选择卡片, -1
	L_HAND_CNT = 手卡数("对方")
	IF L_HAND_CNT > 0
		L_SEEN = 0
		FOR カウンタ, 0, 纸堆最大值
			确认卡片_ID = 对方_手卡:カウンタ
			SIF 确认卡片_ID == -1
				CONTINUE
			L_SEEN += 1
			IF 确认卡片_ID > 0
				CALL ENEMY_RUTIN_SET_CARD(カウンタ)
				IF RESULT != 0
					TRYCALLFORM CARD_{确认卡片_ID}("种类")
					IF 对方_魔香效果 >= 1
						IF RESULT >= 魔法全部
							选择卡片 = カウンタ
							BREAK
						ENDIF
					ELSEIF RESULT >= 陷阱全部 || RESULT == 速攻魔法
						选择卡片 = カウンタ
						BREAK
					ENDIF
				ENDIF
			ENDIF
			SIF L_SEEN >= L_HAND_CNT
				BREAK
		NEXT
	ENDIF
	IF 选择卡片 == -1
		PRINTL
	ELSE
		IF 魔陷数("对方") == 5
			PRINTFORMW 魔法•陷阱区域已满，无法盖放。
		ELSE
			CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 6)
			PRINTFORMW 对方盖上一张牌。
			CALL CARD_DISPOSE("对方", "手卡", 选择卡片, 魔陷行, 1)
			RETURN 0
		ENDIF
	ENDIF

	IF 主要阶段２ == 1
		FOR カウンタ, 0, 5
			IF 对方_场上:カウンタ > 0 && 对方_MZ_表固:カウンタ == 0 && 对方_MZ_表变:カウンタ >= 1 && 对方_MZ_表:カウンタ == 1 && 对方_MZ_战:カウンタ >= 1
				TRYCALLFORM CARDNAME_{对方_场上:カウンタ}("名称")
				PRINTFORMW 对方将[{カウンタ}]%RESULTS%改为守备表示。
				对方_MZ_表变:カウンタ = 0
				CALL SET_FIELD_INFO("对方", "场上", カウンタ, "表", 2, 1)
			ENDIF
		NEXT
	ELSE
		FOR カウンタ, 0, 5
			IF 对方_场上:カウンタ > 0 && 对方_MZ_表固:カウンタ == 0 && 对方_MZ_表变:カウンタ >= 1 && 对方_MZ_表:カウンタ >= 2
				CALL ENEMY_RUTIN_CHANGE_POSE(カウンタ)
				IF RESULT == 1
					TRYCALLFORM CARDNAME_{对方_场上:カウンタ}("名称")
					PRINTFORMW 对方将[{カウンタ}]%RESULTS%改为攻击表示。
					对方_MZ_表变:カウンタ = 0
					CALL SET_FIELD_INFO("对方", "场上", カウンタ, "表", 1, 1)
				ENDIF
			ENDIF
		NEXT
	ENDIF
ENDIF

; ---- 战斗阶段处理 ----
IF 战斗阶段
	VARSET 攻击元, 5
	VARSET 当前最大攻击力, -1
	FOR カウンタ, 0, 5
		SIF 对方_场上:カウンタ <= 0 || 对方_场上:カウンタ == 使用不可区域
			CONTINUE
		CALL CARD_ATK_CHECK("对方", カウンタ)
		SIF RESULT == 1
			CONTINUE
		IF 对方_MZ_直攻:カウンタ >= 1
			攻击元 = カウンタ
			BREAK
		ENDIF
		CALL ENEMY_RUTIN_ATK("对方", カウンタ)
		IF RESULT > 当前最大攻击力
			当前最大攻击力 = RESULT
			攻击元 = カウンタ
		ENDIF
	NEXT

	CALL BATTLE_SETUP("对方")
	VARSET 攻击先, 5
	VARSET 当前最大攻击力_自己, -1
	VARSET 当前最少攻击力_自己, 99999
	VARSET 攻击诱导旗帜

	IF 攻击元 == 5
		PRINTL 对手没有可以攻击的怪兽。
	ELSE
		CALL FULLRESET
		效果范围对方场上 = 1
		效果条件可攻击 = 1
		CALL CARD_CHECK_ADV("对方")
		IF RESULT == 0 && 对方_直接无效 == 0 && 对方_MZ_直无:攻击元 <= 0
			攻击先 = 99
		ELSEIF (怪兽数("自己") == 0 || 对方_MZ_直攻:攻击元 >= 1) && 对方_直接无效 == 0 && 对方_MZ_直无:攻击元 <= 0
			攻击先 = 99
		ELSE
			FOR カウンタ, 0, 5
				SIF 自己_场上:カウンタ == -1 || 自己_MZ_攻击诱导:カウンタ == 0
					CONTINUE
				攻击诱导旗帜 ++
			NEXT
			FOR カウンタ, 0, 5
				SIF 自己_场上:カウンタ == -1 || 自己_场上:カウンタ == 使用不可区域
					CONTINUE
				SIF 自己_MZ_攻避:カウンタ != 0
					CONTINUE
				SIF 自己_MZ_攻击诱导:カウンタ == 0 && 攻击诱导旗帜 == 1
					CONTINUE
				IF 自己_MZ_表:カウンタ == 3
					攻击先 = カウンタ
				ELSEIF 自己_MZ_表:カウンタ == 2
					IF 对方_MZ_战狂:攻击元 >= 1
						IF 自己_MZ_守:カウンタ <= 当前最少攻击力_自己
							当前最少攻击力_自己 = 自己_MZ_守:カウンタ
							攻击先 = カウンタ
						ENDIF
					ELSE
						SIF 自己_MZ_守:カウンタ >= 当前最大攻击力
							CONTINUE
						IF 自己_MZ_守:カウンタ >= 当前最大攻击力_自己
							当前最大攻击力_自己 = 自己_MZ_守:カウンタ
							攻击先 = カウンタ
						ENDIF
					ENDIF
				ELSEIF 自己_MZ_表:カウンタ == 1
					IF 对方_MZ_战狂:攻击元 >= 1
						IF 自己_MZ_攻:カウンタ <= 当前最少攻击力_自己
							当前最少攻击力_自己 = 自己_MZ_攻:カウンタ
							攻击先 = カウンタ
						ENDIF
					ELSE
						CALL ENEMY_RUTIN_ATK("自己", カウンタ, 攻击元)
						SIF RESULT > 当前最大攻击力
							CONTINUE
						IF 自己_MZ_攻:カウンタ >= 当前最大攻击力_自己
							当前最大攻击力_自己 = 自己_MZ_攻:カウンタ
							攻击先 = カウンタ
						ENDIF
					ENDIF
				ENDIF
			NEXT
		ENDIF

		IF 攻击先 == 5
			PRINTL 对方好像没有能超越我方怪兽的怪兽。
			SIF 对方_直接无效 >= 1
				PRINTL 直接攻击不可！
		ELSE
			CALL CARD_FIGHT("对方", 攻击元, 攻击先)
			IF 强制结束战斗阶段 == 1
				强制结束战斗阶段 = 0
				主要阶段２移行 = 1
			ENDIF
			RETURN 0
		ENDIF
	ENDIF
ENDIF

IF 回合数 == 1 || 主要阶段２ == 1
	CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 101)
	PRINTW 对方似乎想进入结束阶段。
	对方回合结束 = 1
ELSEIF 战斗阶段 == 1
	CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 102)
	PRINTW 对方似乎想进入主要阶段2。
	主要阶段２移行 = 1
ELSEIF 战斗阶段 == 0
	CALL KOJO_MESSAGE_SEND("DUEL", OPPOSER, 103)
	PRINTW 对方似乎想进入战斗阶段。
	进战斗阶段 = 1
	RETURN 0
ENDIF"""

    // =========================================================================
    // 5. 08.カード移動系汎用.ERB 的 @CARD_EXDECK 扫描替换块
    // =========================================================================
    private const val FAST_EXDECK_LOOP_ERB = """L_EX_LIMIT = MISTBELL_EX_COUNT(决斗者)
IF L_EX_LIMIT > 0
	L_EX_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		L_EX_CID = MISTBELL_FAST_GET_CARD(决斗者, "额外卡组", カウンタ)
		SIF L_EX_CID == -1
			CONTINUE
		L_EX_SEEN += 1
		IF L_EX_CID > 0
			召唤可能 = 0
			SIF 场地表示中 == 1
				GOTO INPUT_SKIP
			TRYCALLFORM CARD_{L_EX_CID}("种类")
			IF GROUPMATCH(RESULT, 同调, 超量, 连接, 超次元)
				IF RESULT == 超次元
					TRYCALLFORM CARD_{L_EX_CID}("分割")
					SIF RESULT == 仪式
						GOTO SKIP_HERE
				ENDIF
				TRYCALLFORM CARDSUMMON_{L_EX_CID}(决斗者, カウンタ, 1)
				IF RESULT == 1 && 决斗者 == "自己" && 战斗阶段 == 0
					召唤可能 = 1
				ELSEIF RESULT == 0 && 决斗者 == "自己" && 战斗阶段 == 0
					CALL CARD_SETCOLOR("自己", "额外卡组", カウンタ)
				ELSEIF RESULT == 1 && 决斗者 == "对方"
					卡片_ID = L_EX_CID
					TRYCALLFORM CARD_{卡片_ID}("攻击力")
					現攻击力 = RESULT
					TRYCALLFORM CARD_{卡片_ID}("守备力")
					現守备力 = RESULT
					CALL ENEMY_RUTIN_PRIORITY(卡片_ID)
					STATS合计 = 現攻击力 + 現守备力 + RESULT
					IF ルーチン状态 == 0
						IF STATS合计 > STATS上限合计
							STATS上限合计 = STATS合计
							选择卡片 = カウンタ
						ENDIF
					ELSEIF ルーチン状态 == 1
						IF STATS合计 > STATS上限合计 && STATS合计 > 19999
							STATS上限合计 = STATS合计
							选择卡片 = カウンタ
						ENDIF
					ENDIF
				ENDIF
			ENDIF
			${'$'}SKIP_HERE
			IF 决斗者 == "自己"
				VARSET RESULT
				TRYCALLFORM CARDCAN_{L_EX_CID}("自己", 额外卡组启动, "额外卡组", カウンタ)
				IF RESULT == 1
					SETCOLOR C_G_YELLOW
					PRINT (发)
				ELSEIF 召唤可能 == 1
					SETCOLOR C_G_YELLOW
					PRINT (召)
				ELSEIF 场地表示中 == 1
					${'$'}INPUT_SKIP
					CALL CARD_SETCOLOR("自己", "额外卡组", カウンタ)
					PRINT (　)
				ELSE
					SETCOLOR C_GRAY
					PRINT (　)
				ENDIF
				CALLFORM CARD_KANPRINT("额外卡组", カウンタ, L_EX_CID)
				RESETCOLOR
			ENDIF
		ENDIF
		SIF L_EX_SEEN >= L_EX_LIMIT
			BREAK
	NEXT
ENDIF"""
}
