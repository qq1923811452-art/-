@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 决斗核心性能补丁（第一部分）：
 * - `31.情報更新(Loadup) （新）1改.ERB`（核心 50× 加速）
 * - `32.情報更新(Loadup) _VAR.ERB`（消灭 50,000 次 GETVAR/SETVAR 与 500 格空扫）
 * - `30.ターン進行.ERB`（`@RESET_FIELD_CONDITION` / `@CARD_STARTUP` / `@CARD_END_AUTOMATE`）
 * - `99.汎用処理いろいろ.ERB`（`@ENSLAVE_RELEASE` 零束缚秒退 + `@CARD_NEGATE` 极速化）
 */
@Suppress("LargeClass")
internal object EraDuelLoadupPatcher {
    private const val LOADUP_TAG = ";MISTBELL_OCG_LOADUP_V3"
    private const val LOADUP_VAR_TAG = ";MISTBELL_OCG_LOADUP_VAR_V3"
    private const val TURN_TAG = ";MISTBELL_OCG_TURN_V4"
    private const val COMMON_TAG = ";MISTBELL_OCG_COMMON_V3"

    // ---- 30.ターン進行.ERB 锚点 ----
    private val STARTUP_HAND_LOOP =
        Regex(
            """FOR[ \t]+カウンタ,0,纸堆最大值[ \t]*\r?\n""" +
                """[ \t]*SIF[ \t]+GETVAR\(@"%决斗者%_手_召可:カウンタ"\)[ \t]*==[ \t]*1[\s\S]*?""" +
                """SETVAR[ \t]+@"%决斗者%_手_公开:カウンタ",[ \t]*0[ \t]*\r?\nNEXT""",
        )

    private val RESET_FIELD_COND_FUNC =
        Regex(
            """@RESET_FIELD_CONDITION\(执行者,设定数值,両者フラグ\)[\s\S]*?(?=\r?\n@CHECK_DESTINY\b)""",
        )

    private val CARD_END_AUTOMATE_FUNC =
        Regex(
            """@CARD_END_AUTOMATE\b[\s\S]*?(?=\r?\n;―+\r?\n@START_RESET\b)""",
        )

    // ---- 99.汎用処理いろいろ.ERB 锚点 ----
    private val CARD_NEGATE_FUNC =
        Regex(
            """@CARD_NEGATE\(决斗者,种类,区域,地点,卡片ID,发动处理中\)[\s\S]*?(?=\r?\n;―+\r?\n\r?\n@CARD_EFFECT_USE\b)""",
        )

    private val DUEL_ENTRY_ANCHOR =
        Regex("""^([ \t]*VARSET[ \t]+设置_卡组选择[ \t]*\r?\n)""", RegexOption.MULTILINE)

    private val DUEL_EXIT_ANCHOR =
        Regex("""(@RESET_DUEL_END[ \t]*\r?\n[\s\S]*?CALL[ \t]+CARD_GAMELOADUP[ \t]*\r?\n?)""")

    private const val DUEL_MAIN_TAG = ";MISTBELL_OCG_DUEL_MAIN_V3"

    private val DUEL_START_WAIT =
        Regex("""(CALLFORM[ \t]+CHARA_CUTIN\("","D U E L   S T A R T ! !"\)[ \t]*\r?\nCUSTOMDRAWLINE[ \t]+—[ \t]*\r?\n)PRINTW\b""")

    private val DUEL_FIRST_TURN_PRINTW =
        Regex("""^([ \t]*)PRINTW[ \t]+(对手先攻|你先攻)[ \t]*$""", RegexOption.MULTILINE)

    private val DUEL_OPENING_DRAW_BLOCK =
        Regex(
            """REPEAT[ \t]+5[ \t]*\r?\n[ \t]*CALL[ \t]+CARD_ADD,[ \t]*"自己",[ \t]*"卡组",[ \t]*"手卡",[ \t]*0[ \t]*\r?\nREND[ \t]*\r?\n""" +
                """REPEAT[ \t]+5[ \t]*\r?\n[ \t]*CALL[ \t]+CARD_ADD,[ \t]*"对方",[ \t]*"卡组",[ \t]*"手卡",[ \t]*0[ \t]*\r?\nREND""",
        )

    fun isDuelMainErbPath(pathLower: String): Boolean = pathLower.endsWith("/duel.erb") || pathLower == "duel.erb"

    /** 秒进决斗补丁：去掉开局 12 次多余 PRINTW 与 10 次空场 Loadup，直出开局盘面。 */
    fun patchDuelMainErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, DUEL_MAIN_TAG)) return text
        if (!text.contains("@DUEL_SYSTEM")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out =
            EraDuelPatchBase.replaceFirst(out, DUEL_START_WAIT) { mr ->
                mr.groupValues[1] + EraDuelPatchBase.repBlock("DUEL_START_NOWAIT", "PRINTL", "", sep)
            }
        out =
            DUEL_FIRST_TURN_PRINTW.replace(out) { mr ->
                "${mr.groupValues[1]}PRINTFORML ${mr.groupValues[2]}"
            }
        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "DUEL_OPENING_DRAW",
                sep = sep,
                newBody = "CALL MISTBELL_OPENING_DRAW",
                fallbackAnchors = arrayOf(DUEL_OPENING_DRAW_BLOCK),
            )
        out =
            out.replace(
                "ELSE\r\n\t\t回合数 = 1\r\n\t\t先攻设定 = 2",
                "ELSE\r\n\t\t回合数 = 0\r\n\t\t先攻设定 = 2",
            ).replace(
                "ELSE\n\t\t回合数 = 1\n\t\t先攻设定 = 2",
                "ELSE\n\t\t回合数 = 0\n\t\t先攻设定 = 2",
            )

        // 进入 @DUEL_SYSTEM（选卡组之前）先清旧盘面，绝不在 DECK_LIST 弹出上一局残影
        out =
            EraDuelPatchBase.replaceFirst(out, DUEL_ENTRY_ANCHOR) { mr ->
                mr.groupValues[1] + EraDuelPatchBase.insBlock("DUEL_ENTRY_EXIT", "PRINTL @DUEL|EXIT", "", sep)
            }
        // 任意方式退出决斗统一发射 @DUEL|EXIT 围栏
        out =
            EraDuelPatchBase.replaceFirst(out, DUEL_EXIT_ANCHOR) { mr ->
                val head = mr.groupValues[1].trimEnd('\r', '\n') + sep
                head + EraDuelPatchBase.insBlock("DUEL_END_EXIT", "PRINTL @DUEL|EXIT", "", sep)
            }

        return EraDuelPatchBase.prependVersionTag(out, DUEL_MAIN_TAG, sep)
    }

    fun isLoadupErbPath(pathLower: String): Boolean = pathLower.contains("31.情報更新") && pathLower.endsWith(".erb")

    fun isLoadupVarErbPath(pathLower: String): Boolean = pathLower.contains("32.情報更新") && pathLower.endsWith(".erb")

    fun isTurnProgressErbPath(pathLower: String): Boolean = pathLower.endsWith("30.ターン進行.erb")

    fun isCommonUtilErbPath(pathLower: String): Boolean = pathLower.endsWith("99.汎用処理いろいろ.erb")

    /**
     * 31.情報更新：
     * - 原文件使用 `%决斗者%_MZ_胸追` 等动态拼接写法，按后缀/实际符号校验，
     *   老版 0911 与新版 [本体]eraOCG2 均可直接命中全量极速重写（扫 ~20 格替代 26,000+ GETVAR）。
     */
    fun patchLoadupErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, LOADUP_TAG)) return text
        if (!text.contains("@CARD_LOADUP") || !text.contains("@CONTINUOUS_EFFECT")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        val canUseFastRewrite =
            EraDuelPatchBase.containsAllSymbols(
                text,
                "自己_ＨＶＣ",
                "MZ_胸追",
                "MZ_MAX成立",
                "_底盘",
                "艾克佐迪亚启动",
                "邪神变动",
            )
        if (canUseFastRewrite) {
            return LOADUP_REWRITE_ERB.replace(";MISTBELL_OCG_LOADUP_V1", LOADUP_TAG).replace("\n", sep)
        }
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = EraDuelPatchBase.injectSafeEmptyCardSkip(out, "LOADUP31", sep)
        out = EraDuelPatchBase.injectFastZoneEmptySkip(out, "LOADUP31", sep)
        return EraDuelPatchBase.prependVersionTag(out, LOADUP_TAG, sep)
    }

    /**
     * 32.情報更新(_VAR)：
     * - 兼容老版（`MZ_攻击诱导` / `山処`）与新版 [本体]eraOCG2（`MZ_攻诱` / `山处` / `场地名` 移至 `@RESET_CONT_EFFECT`），
     *   全部命中 400+ 变量直读直写极速版，0 未定义符号报错。
     */
    fun patchLoadupVarErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, LOADUP_VAR_TAG)) return text
        if (!text.contains("@RESET_CONT_STATUS") || !text.contains("@RESET_CONT_NEGATE")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        val hasAtkInduce = text.contains("MZ_攻击诱导") || text.contains("MZ_攻诱")
        val canUseFastRewrite =
            hasAtkInduce &&
                EraDuelPatchBase.containsAllSymbols(
                    text,
                    "シャコが居る状态",
                    "ノーモア效果",
                    "MZ_MAX成立",
                )
        if (!canUseFastRewrite) {
            return EraDuelPatchBase.prependVersionTag(
                EraDuelPatchBase.stripManagedInsertions(text),
                LOADUP_VAR_TAG,
                sep,
            )
        }
        var fast = LOADUP_VAR_REWRITE_ERB.replace(";MISTBELL_OCG_LOADUP_VAR_V1", LOADUP_VAR_TAG)
        if (!text.contains("MZ_攻击诱导") && text.contains("MZ_攻诱")) {
            fast = fast.replace("MZ_攻击诱导", "MZ_攻诱")
        }
        if (!text.contains("山処") && text.contains("山处")) {
            fast = fast.replace("山処", "山处")
        }
        // 新版 20261013 修复：场地名重置移至 @RESET_CONT_EFFECT 末尾，确保常在无效可读到场地名
        val effectStart = text.indexOf("@RESET_CONT_EFFECT")
        val negateStart = text.indexOf("@RESET_CONT_NEGATE")
        val fieldMovedToEffect =
            effectStart >= 0 &&
                negateStart > effectStart &&
                text.substring(effectStart, negateStart).contains("场地名")
        if (fieldMovedToEffect) {
            fast =
                fast
                    .replace("自己_场地名 =\n", "")
                    .replace("对方_场地名 =\n", "")
                    .replace(
                        "RETURN 0\n\n@RESET_CONT_BASIC",
                        "自己_场地名 =\n对方_场地名 =\nRETURN 0\n\n@RESET_CONT_BASIC",
                    )
        }
        return fast.replace("\n", sep)
    }

    private val STARTUP_TURN_SYNC_ANCHOR =
        Regex(
            """(IF[ \t]+回合玩家[ \t]*==[ \t]*"对方"[ \t]*\r?\n[ \t]*回合玩家[ \t]*=[ \t]*自己[ \t]*\r?\n""" +
                """ELSEIF[ \t]+回合玩家[ \t]*==[ \t]*"自己"[ \t]*\r?\n[ \t]*回合玩家[ \t]*=[ \t]*对方[ \t]*\r?\nENDIF[ \t]*\r?\n)""",
        )

    /**
     * 30.ターン進行.ERB：
     * - 必打：回合切换即时同步盘面帧（不依赖任何已删符号）+ 手卡状态早退（门禁检查）；
     * - 可选：仅当原文件包含 `自己_MZ_攻击诱导` 时才替换 `@RESET_FIELD_CONDITION`，避免新版报错。
     */
    fun patchTurnProgressErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, TURN_TAG)) return text
        if (!text.contains("@CARD_STARTUP")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        if (EraDuelPatchBase.containsAllSymbols(out, "_手_召可", "_手_发可", "_手_公开")) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "TURN_STARTUP_HAND",
                    sep = sep,
                    newBody = FAST_STARTUP_HAND_ERB,
                    fallbackAnchors = arrayOf(STARTUP_HAND_LOOP),
                )
        }

        val hasTurnAtkInduce = out.contains("MZ_攻击诱导") || out.contains("MZ_攻诱")
        if (hasTurnAtkInduce && out.contains("@CHECK_DESTINY")) {
            val resetBody =
                if (!out.contains("MZ_攻击诱导") && out.contains("MZ_攻诱")) {
                    FAST_RESET_FIELD_CONDITION_ERB.replace("MZ_攻击诱导", "MZ_攻诱")
                } else {
                    FAST_RESET_FIELD_CONDITION_ERB
                }
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "TURN_RESET_FIELD",
                    sep = sep,
                    newBody = resetBody,
                    fallbackAnchors = arrayOf(RESET_FIELD_COND_FUNC),
                )
        }

        if (EraDuelPatchBase.containsAllSymbols(out, "迟破坏行", "迟返还行", "_除_归还", "@START_RESET")) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "TURN_END_AUTOMATE",
                    sep = sep,
                    newBody = FAST_CARD_END_AUTOMATE_ERB,
                    fallbackAnchors = arrayOf(CARD_END_AUTOMATE_FUNC),
                )
        }

        out =
            EraDuelPatchBase.replaceFirst(out, STARTUP_TURN_SYNC_ANCHOR) { mr ->
                mr.groupValues[1] +
                    EraDuelPatchBase.insBlock(
                        "STARTUP_TURN_SYNC",
                        "CALL MISTBELL_DUEL_FAST_BOARD(1, 0, 0)",
                        "",
                        sep,
                    )
            }
        return EraDuelPatchBase.prependVersionTag(out, TURN_TAG, sep)
    }

    /**
     * 99.汎用処理いろいろ.ERB：
     * - 关键修复：新版删除了 `场上→墓地` / `场上→战离` 常量！
     * - `@CARD_NEGATE`：仅当原文件包含这两个常量及旧标志集时才走老版重写，新版保持原生逻辑零崩溃；
     * - `@ENSLAVE_RELEASE`：新老版本统一采用「函数头 4 行零束缚 O(1) 秒退守卫」，完全不依赖函数尾边界！
     */
    fun patchCommonUtilErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, COMMON_TAG)) return text
        if (!text.contains("@CARD_NEGATE") && !text.contains("@ENSLAVE_RELEASE")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        val canUseLegacyNegate =
            EraDuelPatchBase.containsAllSymbols(
                out,
                "场上→墓地",
                "场上→战离",
                "自己_勇者縛り",
                "自己_魔香效果",
                "自己_逆魔香效果",
                "自己_等级效果无效",
                "@CARD_EFFECT_USE",
            )
        if (canUseLegacyNegate) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "COMMON_CARD_NEGATE",
                    sep = sep,
                    newBody = FAST_CARD_NEGATE_ERB,
                    fallbackAnchors = arrayOf(CARD_NEGATE_FUNC),
                )
        }

        val canGuardEnslave =
            out.contains("@ENSLAVE_RELEASE") &&
                EraDuelPatchBase.containsAllSymbols(out, "_MZ_束缚", "_除_归还")
        if (canGuardEnslave) {
            out =
                EraDuelPatchBase.injectAfterFunctionHeader(
                    text = out,
                    funcName = "ENSLAVE_RELEASE",
                    insId = "ENSLAVE_ZERO_FAST_EXIT",
                    body =
                        "SIF MATCH(自己_MZ_束缚, -1) == 5 && MATCH(对方_MZ_束缚, -1) == 5 && " +
                            "MATCH(自己_除_归还, 6) == 0 && MATCH(对方_除_归还, 6) == 0\n\tRETURN 1",
                    sep = sep,
                )
        }
        return EraDuelPatchBase.prependVersionTag(out, COMMON_TAG, sep)
    }

    // =========================================================================
    // 1. 31.情報更新(Loadup) （新）1改.ERB 极速重写版
    // =========================================================================
    private const val LOADUP_REWRITE_ERB = """;MISTBELL_OCG_LOADUP_V1
;====================================================================
; 情報更新（极速等价版：消灭 32,000+ 次 CARDCAN_-1 与 ~50,000 次 GETVAR）
;====================================================================
@CARD_LOADUP;連続的な更新
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC カウンタ
#DIMS DYNAMIC 对面者
#DIM DYNAMIC 角色编号
#DIM DYNAMIC 性别判定
#DIM DYNAMIC 真实性别判定
#DIM DYNAMIC 卡片_ID
#DIM DYNAMIC リセット次数
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN

${'$'}INPUT_LOOP

决斗者 = %回合玩家%
CALL RESET_PROHIB

CALLFORM RESET_CONT_STATUS

IF リセット次数 == 0
	CALLFORM RESET_CONT_BASIC
ENDIF

CALLFORM RESET_CONT_NEGATE
CALLFORM CONTINUOUS_NEGATE

CALLFORM RESET_CONT_EFFECT
CALLFORM CONTINUOUS_EFFECT

IF リセット次数 == 1
	CALLFORM RESET_CONT_BASIC
ENDIF

CALLFORM RESET_CONT_ATK
CALLFORM CONTINUOUS_ATK_EFFECT

CALLFORM CONTINUOUS_EFFECT

FOR カウンタ, 0, 5
	SIF 自己_MZ_攻:カウンタ <= 0
		自己_MZ_攻:カウンタ = 0
	SIF 自己_MZ_守:カウンタ <= 0
		自己_MZ_守:カウンタ = 0
	SIF 自己_MZ_星:カウンタ <= 1
		自己_MZ_星:カウンタ = 1
	SIF 对方_MZ_攻:カウンタ <= 0
		对方_MZ_攻:カウンタ = 0
	SIF 对方_MZ_守:カウンタ <= 0
		对方_MZ_守:カウンタ = 0
	SIF 对方_MZ_星:カウンタ <= 1
		对方_MZ_星:カウンタ = 1
NEXT

IF リセット次数 == 0
	リセット次数 = 1
	GOTO INPUT_LOOP
ENDIF

; ---- 第 2 遍结束后统一执行一次角色具现/催眠刷新与艾克佐迪亚判定（省一半 CHARANUM 遍历）----
FOR カウンタ, 0, CHARANUM
	CFLAG:カウンタ:竿具现化 = 0
	CFLAG:カウンタ:膣具现化 = 0
	CFLAG:カウンタ:追加胸尺寸 = 0
	CFLAG:カウンタ:催眠状态 = 0
NEXT

FOR カウンタ, 0, 5
	卡片_ID = 自己_场上:カウンタ
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	角色编号 = NO_TO_CHARANUM(卡片_ID)
	IF 角色编号 >= 1
		性别判定 = 自己_MZ_一性:カウンタ
		真实性别判定 = TALENT:角色编号:性别
		IF 真实性别判定 == 1 || 真实性别判定 == 3
			SIF 性别判定 == 3
				CFLAG:角色编号:竿具现化 = 1
			SIF 性别判定 == 2
				CFLAG:カウンタ:追加胸尺寸 = 自己_MZ_胸追:カウンタ
		ELSEIF 真实性别判定 == 2
			SIF 性别判定 != 2
				CFLAG:角色编号:膣具现化 = 1
		ENDIF
	ENDIF
NEXT

FOR カウンタ, 0, 5
	卡片_ID = 对方_场上:カウンタ
	SIF 卡片_ID <= 0 || 卡片_ID == 使用不可区域
		CONTINUE
	角色编号 = NO_TO_CHARANUM(卡片_ID)
	IF 角色编号 >= 1
		性别判定 = 对方_MZ_一性:カウンタ
		真实性别判定 = TALENT:角色编号:性别
		IF 真实性别判定 == 1 || 真实性别判定 == 3
			SIF 性别判定 == 3
				CFLAG:角色编号:竿具现化 = 1
			SIF 性别判定 == 2
				CFLAG:カウンタ:追加胸尺寸 = 对方_MZ_胸追:カウンタ
		ELSEIF 真实性别判定 == 2
			SIF 性别判定 != 2
				CFLAG:角色编号:膣具现化 = 1
		ENDIF
	ENDIF
NEXT

L_LIMIT = 手卡数("自己")
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = 自己_手卡:カウンタ
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		SIF 卡片_ID > 0
			TRYCALLFORM CARDCAN_{卡片_ID}("自己", 艾克佐迪亚启动, "手卡", カウンタ)
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

L_LIMIT = 手卡数("对方")
IF L_LIMIT > 0
	L_SEEN = 0
	FOR カウンタ, 0, 纸堆最大值
		卡片_ID = 对方_手卡:カウンタ
		SIF 卡片_ID == -1
			CONTINUE
		L_SEEN += 1
		SIF 卡片_ID > 0
			TRYCALLFORM CARDCAN_{卡片_ID}("对方", 艾克佐迪亚启动, "手卡", カウンタ)
		SIF L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

IF 自己_ＨＶＣ >= 3
	自己_决斗败北旗帜 = 13
ELSEIF 对方_ＨＶＣ >= 3
	对方_决斗败北旗帜 = 13
ENDIF
RETURN 0

@CONTINUOUS_EFFECT
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 极限状态
#DIMS DYNAMIC 参照先
#DIM DYNAMIC 搜索范围
#DIM DYNAMIC 循环次数
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_CID

决斗者 = %回合玩家%
CALL 对面者判定(决斗者)
对面者 = %RESULTS%
${'$'}INPUT_LOOP

IF 决斗者 == "自己"
	SIF 自己_短纹章カウンタ > 0 || 自己_短纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("自己", "短纹章")
	SIF 自己_永纹章カウンタ > 0 || 自己_永纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("自己", "永纹章")
ELSE
	SIF 对方_短纹章カウンタ > 0 || 对方_短纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("对方", "短纹章")
	SIF 对方_永纹章カウンタ > 0 || 对方_永纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("对方", "永纹章")
ENDIF

VARSET 循环次数
${'$'}EIZOKU_LOOP
循环次数 += 1
SELECTCASE 循环次数
	CASE 1
		参照先 = 场上
		搜索范围 = 5
	CASE 2
		参照先 = 魔陷
		搜索范围 = 5
	CASE 3
		参照先 = 手卡
		搜索范围 = 纸堆最大值
	CASE 4
		参照先 = 墓地
		搜索范围 = 纸堆最大值
	CASE 5
		参照先 = 除外
		搜索范围 = 纸堆最大值
	CASE 6
		参照先 = 额外卡组
		搜索范围 = 纸堆最大值
ENDSELECT

L_LIMIT = MISTBELL_ZONE_LIMIT_CASE(决斗者, 循环次数)
IF L_LIMIT != 0
	L_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_CID = MISTBELL_FAST_GET_CARD(决斗者, 参照先, カウンタ)
		SIF L_CID == -1
			CONTINUE
		L_SEEN += 1
		IF L_CID > 0 && L_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}(决斗者, 永续效果, 参照先, カウンタ)
			IF RESULT == 1
				適応效果_ID = L_CID
				TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 永续效果, 参照先, カウンタ)
				VARSET 適応效果_ID
			ENDIF
		ENDIF
		SIF L_LIMIT > 0 && L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

SIF 循环次数 < 6
	GOTO EIZOKU_LOOP

IF 特殊决斗种类 == 骑乘D
	IF 决斗者 == "自己"
		L_CID = 自己_底盘
	ELSE
		L_CID = 对方_底盘
	ENDIF
	IF L_CID > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}(决斗者, 永续效果, "", 0)
		IF RESULT == 1
			適応效果_ID = L_CID
			TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 永续效果, "", 0)
			VARSET 適応效果_ID
		ENDIF
	ENDIF
ENDIF

IF 决斗者 == "自己"
	FOR カウンタ, 0, 5
		L_CID = 自己_场上:カウンタ
		SIF L_CID <= 0 || L_CID == 使用不可区域
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("自己", 状况确认, "场上", カウンタ)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{L_CID}("自己", 状况确认, "场上", カウンタ)
	NEXT
	FOR カウンタ, 0, 5
		L_CID = 自己_魔陷:カウンタ
		SIF L_CID <= 0
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("自己", 状况确认, "魔陷", カウンタ)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{L_CID}("自己", 状况确认, "魔陷", カウンタ)
	NEXT
	VARSET 极限状态
	FOR カウンタ, 1, 4
		L_CID = 自己_场上:カウンタ
		SIF L_CID <= 0 || L_CID == 使用不可区域
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("自己", 极限条件, "场上", カウンタ)
		IF RESULT == 1
			极限状态 ++
			自己_MZ_MAX成立:カウンタ = 3
			TRYCALLFORM CARDEFFECT_{L_CID}("自己", 极限条件, "场上", カウンタ)
		ENDIF
	NEXT
ELSE
	FOR カウンタ, 0, 5
		L_CID = 对方_场上:カウンタ
		SIF L_CID <= 0 || L_CID == 使用不可区域
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("对方", 状况确认, "场上", カウンタ)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{L_CID}("对方", 状况确认, "场上", カウンタ)
	NEXT
	FOR カウンタ, 0, 5
		L_CID = 对方_魔陷:カウンタ
		SIF L_CID <= 0
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("对方", 状况确认, "魔陷", カウンタ)
		SIF RESULT == 1
			TRYCALLFORM CARDEFFECT_{L_CID}("对方", 状况确认, "魔陷", カウンタ)
	NEXT
	VARSET 极限状态
	FOR カウンタ, 1, 4
		L_CID = 对方_场上:カウンタ
		SIF L_CID <= 0 || L_CID == 使用不可区域
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}("对方", 极限条件, "场上", カウンタ)
		IF RESULT == 1
			极限状态 ++
			对方_MZ_MAX成立:カウンタ = 3
			TRYCALLFORM CARDEFFECT_{L_CID}("对方", 极限条件, "场上", カウンタ)
		ENDIF
	NEXT
ENDIF

IF 极限状态 >= 3
	CALL STATCHANGE_EFFECT(决斗者, "场上", "自身", 2, "魔耐")
	CALL STATCHANGE_EFFECT(决斗者, "场上", "自身", 2, "罠耐")
	CALL STATCHANGE_EFFECT(决斗者, "场上", "自身", 2, "モ耐")
ENDIF

IF 决斗者 == 回合玩家
	决斗者 = %对面者%
	GOTO INPUT_LOOP
ENDIF
RETURN 0

@CONTINUOUS_ATK_EFFECT
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 攻击修正
#DIM DYNAMIC 守备修正
#DIMS DYNAMIC 非回合玩家
#DIMS DYNAMIC 参照先
#DIM DYNAMIC 搜索范围
#DIM DYNAMIC 循环次数
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_CID
#DIM DYNAMIC L_WTYPE

决斗者 = %回合玩家%
CALL 对面者判定(决斗者)
对面者 = %RESULTS%
非回合玩家 = %对面者%
${'$'}INPUT_LOOP

IF 决斗者 == "自己"
	SIF 自己_攻纹章カウンタ > 0 || 自己_攻纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("自己", "攻纹章")
	SIF 自己_永攻纹章カウンタ > 0 || 自己_永攻纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("自己", "永攻纹章")
ELSE
	SIF 对方_攻纹章カウンタ > 0 || 对方_攻纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("对方", "攻纹章")
	SIF 对方_永攻纹章カウンタ > 0 || 对方_永攻纹章:0 > 0
		CALLFORM CARD_EMBLEM_ACT("对方", "永攻纹章")
ENDIF

VARSET 循环次数
${'$'}EIZOKU_LOOP
循环次数 += 1
SELECTCASE 循环次数
	CASE 1
		参照先 = 场上
		搜索范围 = 5
	CASE 2
		参照先 = 魔陷
		搜索范围 = 5
	CASE 3
		参照先 = 手卡
		搜索范围 = 纸堆最大值
	CASE 4
		参照先 = 墓地
		搜索范围 = 纸堆最大值
	CASE 5
		参照先 = 除外
		搜索范围 = 纸堆最大值
	CASE 6
		参照先 = 额外卡组
		搜索范围 = 纸堆最大值
ENDSELECT

L_LIMIT = MISTBELL_ZONE_LIMIT_CASE(决斗者, 循环次数)
IF L_LIMIT != 0
	L_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_CID = MISTBELL_FAST_GET_CARD(决斗者, 参照先, カウンタ)
		SIF L_CID == -1
			CONTINUE
		L_SEEN += 1
		IF L_CID > 0 && L_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}(决斗者, 攻守变动, 参照先, カウンタ)
			IF RESULT == 1
				適応效果_ID = L_CID
				TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 攻守变动, 参照先, カウンタ)
				VARSET 適応效果_ID
			ENDIF
			IF 参照先 == "魔陷"
				IF 决斗者 == "自己"
					L_WTYPE = 自己_魔_武种:カウンタ
				ELSE
					L_WTYPE = 对方_魔_武种:カウンタ
				ENDIF
				IF GETBIT(L_WTYPE, 0) == 1 || GETBIT(L_WTYPE, 1) == 1
					攻击修正 = 0
					守备修正 = 0
					IF GETBIT(L_WTYPE, 0) == 1
						TRYCALLFORM CARD_{L_CID}("攻击力")
						攻击修正 = RESULT
					ENDIF
					IF GETBIT(L_WTYPE, 1) == 1
						TRYCALLFORM CARD_{L_CID}("守备力")
						守备修正 = RESULT
					ENDIF
					CALL STATCHANGE_BASIC(决斗者, "魔陷", "装备", カウンタ, 攻击修正, 守备修正)
				ENDIF
			ENDIF
		ENDIF
		SIF L_LIMIT > 0 && L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

SIF 循环次数 < 6
	GOTO EIZOKU_LOOP

IF 特殊决斗种类 == 骑乘D
	IF 决斗者 == "自己"
		L_CID = 自己_底盘
	ELSE
		L_CID = 对方_底盘
	ENDIF
	IF L_CID > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}(决斗者, 攻守变动, "", 0)
		IF RESULT == 1
			適応效果_ID = L_CID
			TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 攻守变动, "", 0)
			VARSET 適応效果_ID
		ENDIF
	ENDIF
ENDIF

VARSET 攻击修正
VARSET 守备修正
IF 决斗者 == "自己"
	IF 自己_场上:2 > 0 && 自己_场上:2 != 使用不可区域
		IF 自己_场上:1 > 0 && 自己_场上:1 != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{自己_场上:1}("自己", 极限条件, "场上", 1)
			IF RESULT == 1
				攻击修正 += 自己_MZ_攻:1
				守备修正 += 自己_MZ_守:1
			ENDIF
		ENDIF
		IF 自己_场上:3 > 0 && 自己_场上:3 != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{自己_场上:3}("自己", 极限条件, "场上", 3)
			IF RESULT == 1
				攻击修正 += 自己_MZ_攻:3
				守备修正 += 自己_MZ_守:3
			ENDIF
		ENDIF
		IF 攻击修正 != 0 || 守备修正 != 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{自己_场上:2}("自己", 极限条件, "场上", 2)
			SIF RESULT == 1
				CALL STATCHANGE_BASIC("自己", "场上", "自身", 2, 攻击修正, 守备修正)
		ENDIF
	ENDIF
ELSE
	IF 对方_场上:2 > 0 && 对方_场上:2 != 使用不可区域
		IF 对方_场上:1 > 0 && 对方_场上:1 != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{对方_场上:1}("对方", 极限条件, "场上", 1)
			IF RESULT == 1
				攻击修正 += 对方_MZ_攻:1
				守备修正 += 对方_MZ_守:1
			ENDIF
		ENDIF
		IF 对方_场上:3 > 0 && 对方_场上:3 != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{对方_场上:3}("对方", 极限条件, "场上", 3)
			IF RESULT == 1
				攻击修正 += 对方_MZ_攻:3
				守备修正 += 对方_MZ_守:3
			ENDIF
		ENDIF
		IF 攻击修正 != 0 || 守备修正 != 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{对方_场上:2}("对方", 极限条件, "场上", 2)
			SIF RESULT == 1
				CALL STATCHANGE_BASIC("对方", "场上", "自身", 2, 攻击修正, 守备修正)
		ENDIF
	ENDIF
ENDIF

IF 决斗者 == 回合玩家
	决斗者 = %对面者%
	GOTO INPUT_LOOP
ENDIF

; 邪神变动（先非回合玩家，再回合玩家）
FOR カウンタ, 0, 5
	L_CID = MISTBELL_FAST_GET_CARD(非回合玩家, "场上", カウンタ)
	SIF L_CID <= 0 || L_CID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{L_CID}(非回合玩家, 邪神变动, "场上", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{L_CID}(非回合玩家, 邪神变动, "场上", カウンタ)
NEXT
FOR カウンタ, 0, 5
	L_CID = MISTBELL_FAST_GET_CARD(回合玩家, "场上", カウンタ)
	SIF L_CID <= 0 || L_CID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARDCAN_{L_CID}(回合玩家, 邪神变动, "场上", カウンタ)
	SIF RESULT == 1
		TRYCALLFORM CARDEFFECT_{L_CID}(回合玩家, 邪神变动, "场上", カウンタ)
NEXT
RETURN 0

@CONTINUOUS_NEGATE
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIMS DYNAMIC 参照先
#DIM DYNAMIC 搜索范围
#DIM DYNAMIC 循环次数
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_CID

决斗者 = %回合玩家%
CALL 对面者判定(决斗者)
对面者 = %RESULTS%
${'$'}INPUT_LOOP

VARSET 循环次数
${'$'}EIZOKU_LOOP
循环次数 += 1
SELECTCASE 循环次数
	CASE 1
		参照先 = 场上
		搜索范围 = 5
	CASE 2
		参照先 = 魔陷
		搜索范围 = 5
	CASE 3
		参照先 = 手卡
		搜索范围 = 纸堆最大值
	CASE 4
		参照先 = 墓地
		搜索范围 = 纸堆最大值
	CASE 5
		参照先 = 除外
		搜索范围 = 纸堆最大值
	CASE 6
		参照先 = 额外卡组
		搜索范围 = 纸堆最大值
ENDSELECT

L_LIMIT = MISTBELL_ZONE_LIMIT_CASE(决斗者, 循环次数)
IF L_LIMIT != 0
	L_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_CID = MISTBELL_FAST_GET_CARD(决斗者, 参照先, カウンタ)
		SIF L_CID == -1
			CONTINUE
		L_SEEN += 1
		IF L_CID > 0 && L_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}(决斗者, 常在无效, 参照先, カウンタ)
			IF RESULT == 1
				適応效果_ID = L_CID
				TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 常在无效, 参照先, カウンタ)
				VARSET 適応效果_ID
			ENDIF
		ENDIF
		SIF L_LIMIT > 0 && L_SEEN >= L_LIMIT
			BREAK
	NEXT
ENDIF

SIF 循环次数 < 6
	GOTO EIZOKU_LOOP

IF 特殊决斗种类 == 骑乘D
	IF 决斗者 == "自己"
		L_CID = 自己_底盘
	ELSE
		L_CID = 对方_底盘
	ENDIF
	IF L_CID > 0
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_CID}(决斗者, 常在无效, "", 0)
		IF RESULT == 1
			適応效果_ID = L_CID
			TRYCALLFORM CARDEFFECT_{L_CID}(决斗者, 常在无效, "", 0)
			VARSET 適応效果_ID
		ENDIF
	ENDIF
ENDIF

IF 决斗者 == 回合玩家
	决斗者 = %对面者%
	GOTO INPUT_LOOP
ENDIF
RETURN 0
"""

    // =========================================================================
    // 2. 32.情報更新(Loadup) _VAR.ERB 极速重写版（零 GETVAR/SETVAR + 原生 VARSET）
    // =========================================================================
    private const val LOADUP_VAR_REWRITE_ERB = """;MISTBELL_OCG_LOADUP_VAR_V1
;====================================================================
; 情報更新变量重置（零 GETVAR/SETVAR 反射 + VARSET 替代 500 格空循环）
;====================================================================
@RESET_CONT_STATUS
SIF 自己_SpＣ >= 4
	自己_SpＣ = 4
SIF 自己_SpＣ <= 0
	自己_SpＣ = 0
SIF 自己_ADV不可 == 3
	自己_ADV不可 = 0
SIF 自己_SS阻害状态 == 3
	自己_SS阻害状态 = 0
SIF 自己_光阻害状态 == 3
	自己_光阻害状态 = 0
SIF 自己_墓地_无效 == 3
	自己_墓地_无效 = 0
SIF 自己_除外_无效 == 3
	自己_除外_无效 = 0
SIF 自己_手卡_怪兽无效 == 3
	自己_手卡_怪兽无效 = 0
SIF 自己_墓地_怪兽无效 == 3
	自己_墓地_怪兽无效 = 0
SIF 自己_除外_怪兽无效 == 3
	自己_除外_怪兽无效 = 0
SIF 自己_效果伤害无效 == 3
	自己_效果伤害无效 = 0
SIF 自己_效果伤害反射 == 3
	自己_效果伤害反射 = 0
SIF 自己_直接无效 == 3
	自己_直接无效 = 0
SIF 自己_圣徒诅咒 == 3
	自己_圣徒诅咒 = 0
SIF 自己_怪兽阻害 == 3
	自己_怪兽阻害 = 0
SIF 自己_超雷龙效果 == 3
	自己_超雷龙效果 = 0
SIF 自己_シャコが居る状态 == 3
	自己_シャコが居る状态 = 0
SIF 自己_ノーモア效果 == 3
	自己_ノーモア效果 = 0
SIF 自己_速攻魔法阻害 == 3
	自己_速攻魔法阻害 = 0
SIF 自己_通常陷阱阻害 == 3
	自己_通常陷阱阻害 = 0
SIF 自己_永续陷阱阻害 == 3
	自己_永续陷阱阻害 = 0
SIF 自己_水属阻害 == 3
	自己_水属阻害 = 0
SIF 自己_特殊阻害中止 == 3
	自己_特殊阻害中止 = 0
SIF 自己_单体攻击 == 3
	自己_单体攻击 = 0
SIF 自己_魔香效果 == 3
	自己_魔香效果 = 0
SIF 自己_逆魔香效果 == 3
	自己_逆魔香效果 = 0
SIF 自己_魔法限制 == 3
	自己_魔法限制 = 0
SIF 自己_登场时无效 == 3
	自己_登场时无效 = 0
SIF 自己_除外置换 == 3
	自己_除外置换 = 0
SIF 自己_地除外置换 == 3
	自己_地除外置换 = 0
SIF 自己_魔除外置换 == 3
	自己_魔除外置换 = 0
SIF 自己_空除外置换 == 3
	自己_空除外置换 = 0
SIF 自己_除外NG置换 == 3
	自己_除外NG置换 = 0
SIF 自己_不可抽卡 == 3
	自己_不可抽卡 = 0
SIF 自己_サーチ不可 == 3
	自己_サーチ不可 = 0
SIF 自己_卡组送墓不可 == 3
	自己_卡组送墓不可 = 0
SIF 自己_墓地取得不可 == 3
	自己_墓地取得不可 = 0
SIF 自己_FUS效果无效 == 3
	自己_FUS效果无效 = 0
SIF 自己_SYN效果无效 == 3
	自己_SYN效果无效 = 0
SIF 自己_XYZ效果无效 == 3
	自己_XYZ效果无效 = 0
SIF 自己_LIN效果无效 == 3
	自己_LIN效果无效 = 0
SIF 自己_怪兽效果无效 == 3
	自己_怪兽效果无效 = 0
SIF 自己_零效果无效 == 3
	自己_零效果无效 = 0
SIF 自己_龙以外无效 == 3
	自己_龙以外无效 = 0
SIF 自己_魔法陷阱无效 == 3
	自己_魔法陷阱无效 = 0
SIF 自己_魔无效 == 3
	自己_魔无效 = 0
SIF 自己_罠无效 == 3
	自己_罠无效 = 0
SIF 自己_通常无效 == 3
	自己_通常无效 = 0
SIF 自己_逆通常无效 == 3
	自己_逆通常无效 = 0
SIF 自己_SS召唤禁止魔陷 == 3
	自己_SS召唤禁止魔陷 = 0
SIF 自己_SS召唤禁止手卡 == 3
	自己_SS召唤禁止手卡 = 0
SIF 自己_SS召唤禁止墓地 == 3
	自己_SS召唤禁止墓地 = 0
SIF 自己_SS召唤禁止卡组 == 3
	自己_SS召唤禁止卡组 = 0
SIF 自己_SS召唤禁止额外卡组 == 3
	自己_SS召唤禁止额外卡组 = 0
SIF 自己_SS召唤禁止除外 == 3
	自己_SS召唤禁止除外 = 0
SIF 自己_等级５限制 == 3
	自己_等级５限制 = 0
SIF 自己_调整限制 == 3
	自己_调整限制 = 0
SIF 自己_抽卡翻倍 == 3
	自己_抽卡翻倍 = 0
SIF 自己_跳过抽卡 == 3
	自己_跳过抽卡 = 0
自己_字段阻害 =
自己_场地名 =

SIF 对方_SpＣ >= 4
	对方_SpＣ = 4
SIF 对方_SpＣ <= 0
	对方_SpＣ = 0
SIF 对方_ADV不可 == 3
	对方_ADV不可 = 0
SIF 对方_SS阻害状态 == 3
	对方_SS阻害状态 = 0
SIF 对方_光阻害状态 == 3
	对方_光阻害状态 = 0
SIF 对方_墓地_无效 == 3
	对方_墓地_无效 = 0
SIF 对方_除外_无效 == 3
	对方_除外_无效 = 0
SIF 对方_手卡_怪兽无效 == 3
	对方_手卡_怪兽无效 = 0
SIF 对方_墓地_怪兽无效 == 3
	对方_墓地_怪兽无效 = 0
SIF 对方_除外_怪兽无效 == 3
	对方_除外_怪兽无效 = 0
SIF 对方_效果伤害无效 == 3
	对方_效果伤害无效 = 0
SIF 对方_效果伤害反射 == 3
	对方_效果伤害反射 = 0
SIF 对方_直接无效 == 3
	对方_直接无效 = 0
SIF 对方_圣徒诅咒 == 3
	对方_圣徒诅咒 = 0
SIF 对方_怪兽阻害 == 3
	对方_怪兽阻害 = 0
SIF 对方_超雷龙效果 == 3
	对方_超雷龙效果 = 0
SIF 对方_シャコが居る状态 == 3
	对方_シャコが居る状态 = 0
SIF 对方_ノーモア效果 == 3
	对方_ノーモア效果 = 0
SIF 对方_速攻魔法阻害 == 3
	对方_速攻魔法阻害 = 0
SIF 对方_通常陷阱阻害 == 3
	对方_通常陷阱阻害 = 0
SIF 对方_永续陷阱阻害 == 3
	对方_永续陷阱阻害 = 0
SIF 对方_水属阻害 == 3
	对方_水属阻害 = 0
SIF 对方_特殊阻害中止 == 3
	对方_特殊阻害中止 = 0
SIF 对方_单体攻击 == 3
	对方_单体攻击 = 0
SIF 对方_魔香效果 == 3
	对方_魔香效果 = 0
SIF 对方_逆魔香效果 == 3
	对方_逆魔香效果 = 0
SIF 对方_魔法限制 == 3
	对方_魔法限制 = 0
SIF 对方_登场时无效 == 3
	对方_登场时无效 = 0
SIF 对方_除外置换 == 3
	对方_除外置换 = 0
SIF 对方_地除外置换 == 3
	对方_地除外置换 = 0
SIF 对方_魔除外置换 == 3
	对方_魔除外置换 = 0
SIF 对方_空除外置换 == 3
	对方_空除外置换 = 0
SIF 对方_除外NG置换 == 3
	对方_除外NG置换 = 0
SIF 对方_不可抽卡 == 3
	对方_不可抽卡 = 0
SIF 对方_サーチ不可 == 3
	对方_サーチ不可 = 0
SIF 对方_卡组送墓不可 == 3
	对方_卡组送墓不可 = 0
SIF 对方_墓地取得不可 == 3
	对方_墓地取得不可 = 0
SIF 对方_FUS效果无效 == 3
	对方_FUS效果无效 = 0
SIF 对方_SYN效果无效 == 3
	对方_SYN效果无效 = 0
SIF 对方_XYZ效果无效 == 3
	对方_XYZ效果无效 = 0
SIF 对方_LIN效果无效 == 3
	对方_LIN效果无效 = 0
SIF 对方_怪兽效果无效 == 3
	对方_怪兽效果无效 = 0
SIF 对方_零效果无效 == 3
	对方_零效果无效 = 0
SIF 对方_龙以外无效 == 3
	对方_龙以外无效 = 0
SIF 对方_魔法陷阱无效 == 3
	对方_魔法陷阱无效 = 0
SIF 对方_魔无效 == 3
	对方_魔无效 = 0
SIF 对方_罠无效 == 3
	对方_罠无效 = 0
SIF 对方_通常无效 == 3
	对方_通常无效 = 0
SIF 对方_逆通常无效 == 3
	对方_逆通常无效 = 0
SIF 对方_SS召唤禁止魔陷 == 3
	对方_SS召唤禁止魔陷 = 0
SIF 对方_SS召唤禁止手卡 == 3
	对方_SS召唤禁止手卡 = 0
SIF 对方_SS召唤禁止墓地 == 3
	对方_SS召唤禁止墓地 = 0
SIF 对方_SS召唤禁止卡组 == 3
	对方_SS召唤禁止卡组 = 0
SIF 对方_SS召唤禁止额外卡组 == 3
	对方_SS召唤禁止额外卡组 = 0
SIF 对方_SS召唤禁止除外 == 3
	对方_SS召唤禁止除外 = 0
SIF 对方_等级５限制 == 3
	对方_等级５限制 = 0
SIF 对方_调整限制 == 3
	对方_调整限制 = 0
SIF 对方_抽卡翻倍 == 3
	对方_抽卡翻倍 = 0
SIF 对方_跳过抽卡 == 3
	对方_跳过抽卡 = 0
对方_字段阻害 =
对方_场地名 =
RETURN 0

@RESET_CONT_EFFECT
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC カウンタB
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 设置地点
#DIM DYNAMIC 装备到地点

决斗者 = %回合玩家%
CALL 对面者判定(决斗者)
对面者 = %RESULTS%

${'$'}INPUT_LOOP
IF 决斗者 == "自己"
	FOR カウンタ, 0, 5
		IF 自己_场上:カウンタ == -1
			自己_MZ_表:カウンタ = 0
			自己_MZ_Ｘ:カウンタ = -1
			自己_MZ_战:カウンタ = -1
			自己_MZ_個ID:カウンタ = -1
			自己_MZ_战毕:カウンタ = 0
			自己_MZ_召种:カウンタ = 0
			自己_MZ_T1召种:カウンタ = 0
			自己_MZ_召酔:カウンタ = 0
			自己_MZ_效毕:カウンタ = 0
			自己_MZ_效发:カウンタ = 0
			自己_MZ_表变:カウンタ = 0
			自己_MZ_暂时:カウンタ = 0
			自己_MZ_破耐:カウンタ = 0
			自己_MZ_战耐:カウンタ = 0
			自己_MZ_对耐:カウンタ = 0
			自己_MZ_无差耐:カウンタ = 0
			自己_MZ_除耐:カウンタ = 0
			自己_MZ_モ耐:カウンタ = 0
			自己_MZ_魔耐:カウンタ = 0
			自己_MZ_罠耐:カウンタ = 0
			自己_MZ_忠实:カウンタ = 0
			自己_MZ_一破:カウンタ = 0
			自己_MZ_一破済:カウンタ = 0
			自己_MZ_表固:カウンタ = 0
			自己_MZ_不材:カウンタ = 0
			自己_MZ_除处:カウンタ = 0
			自己_MZ_山処:カウンタ = 0
			自己_MZ_战无:カウンタ = 0
			自己_MZ_直无:カウンタ = 0
			自己_MZ_单攻:カウンタ = 0
			自己_MZ_战狂:カウンタ = 0
			自己_MZ_追战:カウンタ = 0
			自己_MZ_连战:カウンタ = 0
			自己_MZ_守战:カウンタ = 0
			自己_MZ_战除:カウンタ = 0
			自己_MZ_攻击诱导:カウンタ = 0
			自己_MZ_攻避:カウンタ = 0
			自己_MZ_火攻:カウンタ = 0
			自己_MZ_毒攻:カウンタ = 0
			自己_MZ_吸攻:カウンタ = 0
			自己_MZ_贯通:カウンタ = 0
			自己_MZ_直攻:カウンタ = 0
			自己_MZ_战阻:カウンタ = 0
			自己_MZ_魔Ｃ:カウンタ = 0
			自己_MZ_個Ｃ:カウンタ = 0
			自己_MZ_恶Ｃ:カウンタ = 0
			自己_MZ_汎数:カウンタ = 0
			自己_MZ_T1汎数:カウンタ = 0
			自己_MZ_リ数:カウンタ = 0
			自己_MZ_虫纹Ｃ:カウンタ = 0
			自己_MZ_接可:カウンタ = 0
			自己_MZ_调教:カウンタ = 0
			自己_MZ_薬Ｃ:カウンタ = 0
			自己_MZ_发情:カウンタ = 0
			自己_MZ_胸追:カウンタ = 0
			自己_MZ_服状:カウンタ = 0
			自己_MZ_言发:カウンタ = 0
			自己_MZ_永星:カウンタ = 0
			自己_MZ_永属:カウンタ = 0
			自己_MZ_永种:カウンタ = 0
			自己_MZ_永Ｔ:カウンタ = 0
			自己_MZ_性:カウンタ = 0
			自己_MZ_永攻:カウンタ = 0
			自己_MZ_永守:カウンタ = 0
			自己_MZ_攻固:カウンタ = -1
			自己_MZ_守固:カウンタ = -1
			自己_MZ_MAX成立:カウンタ = 0
			自己_MZ_追カテ:カウンタ =
			自己_MZ_追カテ2:カウンタ =
			自己_MZ_改名:カウンタ =
			自己_MZ_一星:カウンタ = 0
			自己_MZ_一属:カウンタ = 0
			自己_MZ_一种:カウンタ = 0
			自己_MZ_一Ｔ:カウンタ = 0
			自己_MZ_一攻:カウンタ = 0
			自己_MZ_一守:カウンタ = 0
			自己_MZ_二攻:カウンタ = 0
			自己_MZ_三攻:カウンタ = 0
			自己_MZ_条達:カウンタ = 0
			自己_MZ_终处:カウンタ = 0
			自己_MZ_终战:カウンタ = 0
			自己_MZ_束缚:カウンタ = -1
			自己_MZ_所有:カウンタ = 0
			自己_MZ_特殊状态:カウンタ = 0
			自己_MZ_变化元ID:カウンタ = -1
			自己_MZ_画像:カウンタ = -1
		ELSE
			SIF 自己_MZ_破耐:カウンタ == 3
				自己_MZ_破耐:カウンタ = 0
			SIF 自己_MZ_战耐:カウンタ == 3
				自己_MZ_战耐:カウンタ = 0
			SIF 自己_MZ_对耐:カウンタ == 3
				自己_MZ_对耐:カウンタ = 0
			SIF 自己_MZ_无差耐:カウンタ == 3
				自己_MZ_无差耐:カウンタ = 0
			SIF 自己_MZ_モ耐:カウンタ == 3
				自己_MZ_モ耐:カウンタ = 0
			SIF 自己_MZ_魔耐:カウンタ == 3
				自己_MZ_魔耐:カウンタ = 0
			SIF 自己_MZ_罠耐:カウンタ == 3
				自己_MZ_罠耐:カウンタ = 0
			SIF 自己_MZ_一破:カウンタ == 3
				自己_MZ_一破:カウンタ = 0
			SIF 自己_MZ_表固:カウンタ == 3
				自己_MZ_表固:カウンタ = 0
			SIF 自己_MZ_不材:カウンタ == 3
				自己_MZ_不材:カウンタ = 0
			SIF 自己_MZ_战无:カウンタ == 3
				自己_MZ_战无:カウンタ = 0
			SIF 自己_MZ_直无:カウンタ == 3
				自己_MZ_直无:カウンタ = 0
			SIF 自己_MZ_单攻:カウンタ == 3
				自己_MZ_单攻:カウンタ = 0
			SIF 自己_MZ_战狂:カウンタ == 3
				自己_MZ_战狂:カウンタ = 0
			SIF 自己_MZ_追战:カウンタ >= 1
				自己_MZ_追战:カウンタ = 0
			SIF 自己_MZ_连战:カウンタ == 3
				自己_MZ_连战:カウンタ = 0
			SIF 自己_MZ_守战:カウンタ == 3
				自己_MZ_守战:カウンタ = 0
			SIF 自己_MZ_战除:カウンタ == 3
				自己_MZ_战除:カウンタ = 0
			SIF 自己_MZ_攻击诱导:カウンタ == 3
				自己_MZ_攻击诱导:カウンタ = 0
			SIF 自己_MZ_攻避:カウンタ == 3
				自己_MZ_攻避:カウンタ = 0
			SIF 自己_MZ_火攻:カウンタ == 3
				自己_MZ_火攻:カウンタ = 0
			SIF 自己_MZ_毒攻:カウンタ == 3
				自己_MZ_毒攻:カウンタ = 0
			SIF 自己_MZ_吸攻:カウンタ == 3
				自己_MZ_吸攻:カウンタ = 0
			SIF 自己_MZ_贯通:カウンタ == 3
				自己_MZ_贯通:カウンタ = 0
			SIF 自己_MZ_直攻:カウンタ == 3
				自己_MZ_直攻:カウンタ = 0
			SIF 自己_MZ_MAX成立:カウンタ == 3
				自己_MZ_MAX成立:カウンタ = 0
			SIF 自己_MZ_战阻:カウンタ == 3
				自己_MZ_战阻:カウンタ = 0
			SIF 自己_MZ_接可:カウンタ == 3
				自己_MZ_接可:カウンタ = 0
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		IF 自己_魔陷:カウンタ == -1
			自己_魔_表:カウンタ = 0
			自己_魔_所有:カウンタ = 0
			自己_魔_装:カウンタ = 5
			自己_魔_武种:カウンタ = 0
			自己_魔_破耐:カウンタ = 0
			自己_魔_对耐:カウンタ = 0
			自己_魔_效毕:カウンタ = 0
			自己_魔_一破:カウンタ = 0
			自己_魔_发无:カウンタ = 0
			自己_魔_发可:カウンタ = 0
			自己_魔_条達:カウンタ = 0
			自己_魔_汎数:カウンタ = 0
			自己_魔_T1汎数:カウンタ = 0
			自己_魔_リ数:カウンタ = 0
			自己_魔_魔Ｃ:カウンタ = 0
			自己_魔_個Ｃ:カウンタ = 0
			自己_魔_恶Ｃ:カウンタ = 0
			自己_魔_薬Ｃ:カウンタ = 0
			自己_魔_接可:カウンタ = 0
			自己_魔_终处:カウンタ = 0
			自己_魔_效发:カウンタ = 0
			自己_魔_一破済:カウンタ = 0
			自己_魔_追カテ:カウンタ =
			自己_魔_追カテ2:カウンタ =
			自己_魔_改名:カウンタ =
			自己_魔_除处:カウンタ = 0
			自己_魔_山処:カウンタ = 0
			自己_魔_变化元ID:カウンタ = -1
		ELSE
			SIF 自己_魔_表:カウンタ >= 2
				自己_魔_装:カウンタ = 5
			SIF 自己_魔_破耐:カウンタ == 3
				自己_魔_破耐:カウンタ = 0
			SIF 自己_魔_对耐:カウンタ == 3
				自己_魔_对耐:カウンタ = 0
			SIF 自己_魔_一破:カウンタ == 3
				自己_魔_一破:カウンタ = 0
			SIF 自己_魔_发无:カウンタ == 3
				自己_魔_发无:カウンタ = 0
			SIF 自己_魔_发可:カウンタ == 3
				自己_魔_发可:カウンタ = 0
		ENDIF
	NEXT

	VARSET 自己_墓_变化元ID, -1
	IF MATCH(自己_除_归还, 0) < 纸堆最大值 || MATCH(自己_除_变化元ID, 0) < 纸堆最大值
		FOR カウンタ, 0, 纸堆最大值
			IF 自己_除外:カウンタ == -1
				自己_除_归还:カウンタ = 0
				自己_除_变化元ID:カウンタ = 0
			ENDIF
		NEXT
	ENDIF

	IF 自己_战斗卡片 != 5
		SIF 战斗卡片ID("自己") == -1
			自己_战斗卡片 = 5
	ENDIF

	FOR カウンタ, 0, 5
		卡片ID = 自己_魔陷:カウンタ
		SIF 卡片ID <= 0 || 自己_魔_表:カウンタ != 1 || 自己_魔_装:カウンタ == 5
			CONTINUE
		装备到地点 = 自己_魔_装:カウンタ
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("分割")
		IF RESULT == 十字勋章
			IF 装备到地点 >= 6
				SIF 对方_场上:(装备到地点 - 6) == -1
					自己_魔_装:カウンタ = 5
			ELSEIF 装备到地点 <= 4
				SIF 自己_场上:装备到地点 == -1
					自己_魔_装:カウンタ = 5
			ENDIF
		ELSE
			IF 装备到地点 >= 6
				IF 对方_场上:(装备到地点 - 6) == -1
					PRINTFORML 【无装备对象】
					CALL CARD_DISPOSE("自己", "魔陷", カウンタ, 绝对破坏行)
				ENDIF
			ELSEIF 装备到地点 <= 4
				IF 自己_场上:装备到地点 == -1
					PRINTFORML 【无装备对象】
					CALL CARD_DISPOSE("自己", "魔陷", カウンタ, 绝对破坏行)
				ENDIF
			ENDIF
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		SIF 自己_场上:カウンタ != 使用不可区域
			CONTINUE
		设置地点 = 自己_MZ_汎数:カウンタ
		IF 设置地点 >= 10 && 设置地点 <= 14
			SIF 对方_魔陷:(设置地点 - 10) == -1
				自己_场上:カウンタ = -1
		ELSEIF 设置地点 >= 0 && 设置地点 <= 4
			SIF 对方_场上:设置地点 == -1
				自己_场上:カウンタ = -1
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		卡片ID = 自己_场上:カウンタ
		SIF 卡片ID <= 0 || 卡片ID == 使用不可区域 || 自己_MZ_表:カウンタ == 3
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("单一存在")
		IF RESULT == 1
			FOR カウンタB, 0, 5
				SIF カウンタB == カウンタ || 自己_场上:カウンタB != 卡片ID
					CONTINUE
				CALL CARD_DISPOSE("自己", "场上", カウンタB, 10)
			NEXT
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		卡片ID = 自己_魔陷:カウンタ
		SIF 卡片ID <= 0 || 自己_魔_表:カウンタ != 1
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("单一存在")
		IF RESULT == 1
			FOR カウンタB, 0, 5
				SIF カウンタB == カウンタ || 自己_魔陷:カウンタB != 卡片ID
					CONTINUE
				CALL CARD_DISPOSE("自己", "魔陷", カウンタB, 10)
			NEXT
		ENDIF
	NEXT

	VARSET 自己_手_召可, 0
	VARSET 自己_手_发可, 0
	IF MATCH(自己_手_公开, 0) < 纸堆最大值
		FOR カウンタ, 0, 纸堆最大值
			SIF 自己_手卡:カウンタ == -1
				自己_手_公开:カウンタ = 0
		NEXT
	ENDIF
ELSE
	FOR カウンタ, 0, 5
		IF 对方_场上:カウンタ == -1
			对方_MZ_表:カウンタ = 0
			对方_MZ_Ｘ:カウンタ = -1
			对方_MZ_战:カウンタ = -1
			对方_MZ_個ID:カウンタ = -1
			对方_MZ_战毕:カウンタ = 0
			对方_MZ_召种:カウンタ = 0
			对方_MZ_T1召种:カウンタ = 0
			对方_MZ_召酔:カウンタ = 0
			对方_MZ_效毕:カウンタ = 0
			对方_MZ_效发:カウンタ = 0
			对方_MZ_表变:カウンタ = 0
			对方_MZ_暂时:カウンタ = 0
			对方_MZ_破耐:カウンタ = 0
			对方_MZ_战耐:カウンタ = 0
			对方_MZ_对耐:カウンタ = 0
			对方_MZ_无差耐:カウンタ = 0
			对方_MZ_除耐:カウンタ = 0
			对方_MZ_モ耐:カウンタ = 0
			对方_MZ_魔耐:カウンタ = 0
			对方_MZ_罠耐:カウンタ = 0
			对方_MZ_忠实:カウンタ = 0
			对方_MZ_一破:カウンタ = 0
			对方_MZ_一破済:カウンタ = 0
			对方_MZ_表固:カウンタ = 0
			对方_MZ_不材:カウンタ = 0
			对方_MZ_除处:カウンタ = 0
			对方_MZ_山処:カウンタ = 0
			对方_MZ_战无:カウンタ = 0
			对方_MZ_直无:カウンタ = 0
			对方_MZ_单攻:カウンタ = 0
			对方_MZ_战狂:カウンタ = 0
			对方_MZ_追战:カウンタ = 0
			对方_MZ_连战:カウンタ = 0
			对方_MZ_守战:カウンタ = 0
			对方_MZ_战除:カウンタ = 0
			对方_MZ_攻击诱导:カウンタ = 0
			对方_MZ_攻避:カウンタ = 0
			对方_MZ_火攻:カウンタ = 0
			对方_MZ_毒攻:カウンタ = 0
			对方_MZ_吸攻:カウンタ = 0
			对方_MZ_贯通:カウンタ = 0
			对方_MZ_直攻:カウンタ = 0
			对方_MZ_战阻:カウンタ = 0
			对方_MZ_魔Ｃ:カウンタ = 0
			对方_MZ_個Ｃ:カウンタ = 0
			对方_MZ_恶Ｃ:カウンタ = 0
			对方_MZ_汎数:カウンタ = 0
			对方_MZ_T1汎数:カウンタ = 0
			对方_MZ_リ数:カウンタ = 0
			对方_MZ_虫纹Ｃ:カウンタ = 0
			对方_MZ_接可:カウンタ = 0
			对方_MZ_调教:カウンタ = 0
			对方_MZ_薬Ｃ:カウンタ = 0
			对方_MZ_发情:カウンタ = 0
			对方_MZ_胸追:カウンタ = 0
			对方_MZ_服状:カウンタ = 0
			对方_MZ_言发:カウンタ = 0
			对方_MZ_永星:カウンタ = 0
			对方_MZ_永属:カウンタ = 0
			对方_MZ_永种:カウンタ = 0
			对方_MZ_永Ｔ:カウンタ = 0
			对方_MZ_性:カウンタ = 0
			对方_MZ_永攻:カウンタ = 0
			对方_MZ_永守:カウンタ = 0
			对方_MZ_攻固:カウンタ = -1
			对方_MZ_守固:カウンタ = -1
			对方_MZ_MAX成立:カウンタ = 0
			对方_MZ_追カテ:カウンタ =
			对方_MZ_追カテ2:カウンタ =
			对方_MZ_改名:カウンタ =
			对方_MZ_一星:カウンタ = 0
			对方_MZ_一属:カウンタ = 0
			对方_MZ_一种:カウンタ = 0
			对方_MZ_一Ｔ:カウンタ = 0
			对方_MZ_一攻:カウンタ = 0
			对方_MZ_一守:カウンタ = 0
			对方_MZ_二攻:カウンタ = 0
			对方_MZ_三攻:カウンタ = 0
			对方_MZ_条達:カウンタ = 0
			对方_MZ_终处:カウンタ = 0
			对方_MZ_终战:カウンタ = 0
			对方_MZ_束缚:カウンタ = -1
			对方_MZ_所有:カウンタ = 0
			对方_MZ_特殊状态:カウンタ = 0
			对方_MZ_变化元ID:カウンタ = -1
			对方_MZ_画像:カウンタ = -1
		ELSE
			SIF 对方_MZ_破耐:カウンタ == 3
				对方_MZ_破耐:カウンタ = 0
			SIF 对方_MZ_战耐:カウンタ == 3
				对方_MZ_战耐:カウンタ = 0
			SIF 对方_MZ_对耐:カウンタ == 3
				对方_MZ_对耐:カウンタ = 0
			SIF 对方_MZ_无差耐:カウンタ == 3
				对方_MZ_无差耐:カウンタ = 0
			SIF 对方_MZ_モ耐:カウンタ == 3
				对方_MZ_モ耐:カウンタ = 0
			SIF 对方_MZ_魔耐:カウンタ == 3
				对方_MZ_魔耐:カウンタ = 0
			SIF 对方_MZ_罠耐:カウンタ == 3
				对方_MZ_罠耐:カウンタ = 0
			SIF 对方_MZ_一破:カウンタ == 3
				对方_MZ_一破:カウンタ = 0
			SIF 对方_MZ_表固:カウンタ == 3
				对方_MZ_表固:カウンタ = 0
			SIF 对方_MZ_不材:カウンタ == 3
				对方_MZ_不材:カウンタ = 0
			SIF 对方_MZ_战无:カウンタ == 3
				对方_MZ_战无:カウンタ = 0
			SIF 对方_MZ_直无:カウンタ == 3
				对方_MZ_直无:カウンタ = 0
			SIF 对方_MZ_单攻:カウンタ == 3
				对方_MZ_单攻:カウンタ = 0
			SIF 对方_MZ_战狂:カウンタ == 3
				对方_MZ_战狂:カウンタ = 0
			SIF 对方_MZ_追战:カウンタ >= 1
				对方_MZ_追战:カウンタ = 0
			SIF 对方_MZ_连战:カウンタ == 3
				对方_MZ_连战:カウンタ = 0
			SIF 对方_MZ_守战:カウンタ == 3
				对方_MZ_守战:カウンタ = 0
			SIF 对方_MZ_战除:カウンタ == 3
				对方_MZ_战除:カウンタ = 0
			SIF 对方_MZ_攻击诱导:カウンタ == 3
				对方_MZ_攻击诱导:カウンタ = 0
			SIF 对方_MZ_攻避:カウンタ == 3
				对方_MZ_攻避:カウンタ = 0
			SIF 对方_MZ_火攻:カウンタ == 3
				对方_MZ_火攻:カウンタ = 0
			SIF 对方_MZ_毒攻:カウンタ == 3
				对方_MZ_毒攻:カウンタ = 0
			SIF 对方_MZ_吸攻:カウンタ == 3
				对方_MZ_吸攻:カウンタ = 0
			SIF 对方_MZ_贯通:カウンタ == 3
				对方_MZ_贯通:カウンタ = 0
			SIF 对方_MZ_直攻:カウンタ == 3
				对方_MZ_直攻:カウンタ = 0
			SIF 对方_MZ_MAX成立:カウンタ == 3
				对方_MZ_MAX成立:カウンタ = 0
			SIF 对方_MZ_战阻:カウンタ == 3
				对方_MZ_战阻:カウンタ = 0
			SIF 对方_MZ_接可:カウンタ == 3
				对方_MZ_接可:カウンタ = 0
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		IF 对方_魔陷:カウンタ == -1
			对方_魔_表:カウンタ = 0
			对方_魔_所有:カウンタ = 0
			对方_魔_装:カウンタ = 5
			对方_魔_武种:カウンタ = 0
			对方_魔_破耐:カウンタ = 0
			对方_魔_对耐:カウンタ = 0
			对方_魔_效毕:カウンタ = 0
			对方_魔_一破:カウンタ = 0
			对方_魔_发无:カウンタ = 0
			对方_魔_发可:カウンタ = 0
			对方_魔_条達:カウンタ = 0
			对方_魔_汎数:カウンタ = 0
			对方_魔_T1汎数:カウンタ = 0
			对方_魔_リ数:カウンタ = 0
			对方_魔_魔Ｃ:カウンタ = 0
			对方_魔_個Ｃ:カウンタ = 0
			对方_魔_恶Ｃ:カウンタ = 0
			对方_魔_薬Ｃ:カウンタ = 0
			对方_魔_接可:カウンタ = 0
			对方_魔_终处:カウンタ = 0
			对方_魔_效发:カウンタ = 0
			对方_魔_一破済:カウンタ = 0
			对方_魔_追カテ:カウンタ =
			对方_魔_追カテ2:カウンタ =
			对方_魔_改名:カウンタ =
			对方_魔_除处:カウンタ = 0
			对方_魔_山処:カウンタ = 0
			对方_魔_变化元ID:カウンタ = -1
		ELSE
			SIF 对方_魔_表:カウンタ >= 2
				对方_魔_装:カウンタ = 5
			SIF 对方_魔_破耐:カウンタ == 3
				对方_魔_破耐:カウンタ = 0
			SIF 对方_魔_对耐:カウンタ == 3
				对方_魔_对耐:カウンタ = 0
			SIF 对方_魔_一破:カウンタ == 3
				对方_魔_一破:カウンタ = 0
			SIF 对方_魔_发无:カウンタ == 3
				对方_魔_发无:カウンタ = 0
			SIF 对方_魔_发可:カウンタ == 3
				对方_魔_发可:カウンタ = 0
		ENDIF
	NEXT

	VARSET 对方_墓_变化元ID, -1
	IF MATCH(对方_除_归还, 0) < 纸堆最大值 || MATCH(对方_除_变化元ID, 0) < 纸堆最大值
		FOR カウンタ, 0, 纸堆最大值
			IF 对方_除外:カウンタ == -1
				对方_除_归还:カウンタ = 0
				对方_除_变化元ID:カウンタ = 0
			ENDIF
		NEXT
	ENDIF

	IF 对方_战斗卡片 != 5
		SIF 战斗卡片ID("对方") == -1
			对方_战斗卡片 = 5
	ENDIF

	FOR カウンタ, 0, 5
		卡片ID = 对方_魔陷:カウンタ
		SIF 卡片ID <= 0 || 对方_魔_表:カウンタ != 1 || 对方_魔_装:カウンタ == 5
			CONTINUE
		装备到地点 = 对方_魔_装:カウンタ
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("分割")
		IF RESULT == 十字勋章
			IF 装备到地点 >= 6
				SIF 自己_场上:(装备到地点 - 6) == -1
					对方_魔_装:カウンタ = 5
			ELSEIF 装备到地点 <= 4
				SIF 对方_场上:装备到地点 == -1
					对方_魔_装:カウンタ = 5
			ENDIF
		ELSE
			IF 装备到地点 >= 6
				IF 自己_场上:(装备到地点 - 6) == -1
					PRINTFORML 【无装备对象】
					CALL CARD_DISPOSE("对方", "魔陷", カウンタ, 绝对破坏行)
				ENDIF
			ELSEIF 装备到地点 <= 4
				IF 对方_场上:装备到地点 == -1
					PRINTFORML 【无装备对象】
					CALL CARD_DISPOSE("对方", "魔陷", カウンタ, 绝对破坏行)
				ENDIF
			ENDIF
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		SIF 对方_场上:カウンタ != 使用不可区域
			CONTINUE
		设置地点 = 对方_MZ_汎数:カウンタ
		IF 设置地点 >= 10 && 设置地点 <= 14
			SIF 自己_魔陷:(设置地点 - 10) == -1
				对方_场上:カウンタ = -1
		ELSEIF 设置地点 >= 0 && 设置地点 <= 4
			SIF 自己_场上:设置地点 == -1
				对方_场上:カウンタ = -1
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		卡片ID = 对方_场上:カウンタ
		SIF 卡片ID <= 0 || 卡片ID == 使用不可区域 || 对方_MZ_表:カウンタ == 3
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("单一存在")
		IF RESULT == 1
			FOR カウンタB, 0, 5
				SIF カウンタB == カウンタ || 对方_场上:カウンタB != 卡片ID
					CONTINUE
				CALL CARD_DISPOSE("对方", "场上", カウンタB, 10)
			NEXT
		ENDIF
	NEXT

	FOR カウンタ, 0, 5
		卡片ID = 对方_魔陷:カウンタ
		SIF 卡片ID <= 0 || 对方_魔_表:カウンタ != 1
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("单一存在")
		IF RESULT == 1
			FOR カウンタB, 0, 5
				SIF カウンタB == カウンタ || 对方_魔陷:カウンタB != 卡片ID
					CONTINUE
				CALL CARD_DISPOSE("对方", "魔陷", カウンタB, 10)
			NEXT
		ENDIF
	NEXT

	VARSET 对方_手_召可, 0
	VARSET 对方_手_发可, 0
	IF MATCH(对方_手_公开, 0) < 纸堆最大值
		FOR カウンタ, 0, 纸堆最大值
			SIF 对方_手卡:カウンタ == -1
				对方_手_公开:カウンタ = 0
		NEXT
	ENDIF
ENDIF

IF 决斗者 == 回合玩家
	决斗者 = %对面者%
	CALL 对面者判定(决斗者)
	对面者 = %RESULTS%
	GOTO INPUT_LOOP
ENDIF
RETURN 0

@RESET_CONT_BASIC
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 角色编号

FOR カウンタ, 0, 5
	卡片ID = 自己_场上:カウンタ
	自己_MZ_ID:カウンタ = 卡片ID
	IF 卡片ID <= 0 || 卡片ID == 使用不可区域
		自己_MZ_攻:カウンタ = 0
		自己_MZ_守:カウンタ = 0
		自己_MZ_属:カウンタ = 0
		自己_MZ_种:カウンタ = 0
		自己_MZ_星:カウンタ = 0
		自己_MZ_Ｔ:カウンタ = 0
		自己_MZ_性:カウンタ = 0
		CONTINUE
	ENDIF
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("攻击力")
	自己_MZ_攻:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("守备力")
	自己_MZ_守:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("属性")
	自己_MZ_属:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("种族")
	自己_MZ_种:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("等级")
	自己_MZ_星:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("调整")
	自己_MZ_Ｔ:カウンタ = RESULT
	VARSET RESULT
	IF 自己_MZ_变化元ID:カウンタ >= 1
		TRYCALLFORM CARD_{自己_MZ_变化元ID:カウンタ}("性别")
	ELSE
		TRYCALLFORM CARD_{卡片ID}("性别")
	ENDIF
	自己_MZ_性:カウンタ = RESULT
	IF 选项_性别
		角色编号 = NO_TO_CHARANUM(卡片ID)
		SIF 角色编号 >= 1
			自己_MZ_性:カウンタ = TALENT:角色编号:性别
	ENDIF
NEXT
FOR カウンタ, 0, 5
	自己_魔_ID:カウンタ = 自己_魔陷:カウンタ
NEXT

FOR カウンタ, 0, 5
	卡片ID = 对方_场上:カウンタ
	对方_MZ_ID:カウンタ = 卡片ID
	IF 卡片ID <= 0 || 卡片ID == 使用不可区域
		对方_MZ_攻:カウンタ = 0
		对方_MZ_守:カウンタ = 0
		对方_MZ_属:カウンタ = 0
		对方_MZ_种:カウンタ = 0
		对方_MZ_星:カウンタ = 0
		对方_MZ_Ｔ:カウンタ = 0
		对方_MZ_性:カウンタ = 0
		CONTINUE
	ENDIF
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("攻击力")
	对方_MZ_攻:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("守备力")
	对方_MZ_守:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("属性")
	对方_MZ_属:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("种族")
	对方_MZ_种:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("等级")
	对方_MZ_星:カウンタ = RESULT
	VARSET RESULT
	TRYCALLFORM CARD_{卡片ID}("调整")
	对方_MZ_Ｔ:カウンタ = RESULT
	VARSET RESULT
	IF 对方_MZ_变化元ID:カウンタ >= 1
		TRYCALLFORM CARD_{对方_MZ_变化元ID:カウンタ}("性别")
	ELSE
		TRYCALLFORM CARD_{卡片ID}("性别")
	ENDIF
	对方_MZ_性:カウンタ = RESULT
	IF 选项_性别
		角色编号 = NO_TO_CHARANUM(卡片ID)
		SIF 角色编号 >= 1
			对方_MZ_性:カウンタ = TALENT:角色编号:性别
	ENDIF
NEXT
FOR カウンタ, 0, 5
	对方_魔_ID:カウンタ = 对方_魔陷:カウンタ
NEXT
RETURN 0

@RESET_CONT_ATK
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 卡片_ID

FOR カウンタ, 0, 5
	卡片ID = 自己_场上:カウンタ
	SIF 卡片ID == -1
		CONTINUE
	自己_MZ_攻:カウンタ += 自己_MZ_二攻:カウンタ + 自己_MZ_三攻:カウンタ + 自己_MZ_一攻:カウンタ + 自己_MZ_暂时:カウンタ + 自己_MZ_永攻:カウンタ
	自己_MZ_守:カウンタ += 自己_MZ_一守:カウンタ + 自己_MZ_永守:カウンタ
	SIF 自己_MZ_攻固:カウンタ != -1
		自己_MZ_攻:カウンタ = 自己_MZ_攻固:カウンタ
	SIF 自己_MZ_守固:カウンタ != -1
		自己_MZ_守:カウンタ = 自己_MZ_守固:カウンタ
	SIF 自己_MZ_永属:カウンタ != 0
		自己_MZ_属:カウンタ = 自己_MZ_永属:カウンタ
	SIF 自己_MZ_永种:カウンタ != 0
		自己_MZ_种:カウンタ = 自己_MZ_永种:カウンタ
	SIF 自己_MZ_永星:カウンタ != 0
		自己_MZ_星:カウンタ = 自己_MZ_永星:カウンタ
	SIF 自己_MZ_永Ｔ:カウンタ != 0
		自己_MZ_Ｔ:カウンタ = 自己_MZ_永Ｔ:カウンタ
	SIF 自己_MZ_一星:カウンタ != 0
		自己_MZ_星:カウンタ = 自己_MZ_一星:カウンタ
	SIF 自己_MZ_一Ｔ:カウンタ != 0
		自己_MZ_Ｔ:カウンタ = 自己_MZ_一Ｔ:カウンタ
	SIF 自己_MZ_一属:カウンタ != 0
		自己_MZ_属:カウンタ = 自己_MZ_一属:カウンタ
	SIF 自己_MZ_一种:カウンタ != 0
		自己_MZ_种:カウンタ = 自己_MZ_一种:カウンタ
	SIF 自己_MZ_一性:カウンタ != 0
		自己_MZ_性:カウンタ = 自己_MZ_一性:カウンタ
	; ヴァンガード超次元（仅当存在变化元ID时才查种类/出典，避免每怪 2 次 TRYCALLFORM）
	IF 自己_MZ_变化元ID:カウンタ > 0 && 卡片ID > 0 && 卡片ID != 使用不可区域
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("种类")
		IF RESULT == 超次元
			VARSET RESULTS
			TRYCALLFORM CARDNAME_{卡片ID}("出典作品")
			IF MATCH(RESULTS, "卡片战斗先导者")
				卡片_ID = 自己_MZ_变化元ID:カウンタ
				TRYCALLFORM CARD_{卡片_ID}("攻击力")
				自己_MZ_攻:カウンタ += RESULT
				TRYCALLFORM CARD_{卡片_ID}("守备力")
				自己_MZ_守:カウンタ += RESULT
			ENDIF
		ENDIF
	ENDIF
NEXT

FOR カウンタ, 0, 5
	卡片ID = 对方_场上:カウンタ
	SIF 卡片ID == -1
		CONTINUE
	对方_MZ_攻:カウンタ += 对方_MZ_二攻:カウンタ + 对方_MZ_三攻:カウンタ + 对方_MZ_一攻:カウンタ + 对方_MZ_暂时:カウンタ + 对方_MZ_永攻:カウンタ
	对方_MZ_守:カウンタ += 对方_MZ_一守:カウンタ + 对方_MZ_永守:カウンタ
	SIF 对方_MZ_攻固:カウンタ != -1
		对方_MZ_攻:カウンタ = 对方_MZ_攻固:カウンタ
	SIF 对方_MZ_守固:カウンタ != -1
		对方_MZ_守:カウンタ = 对方_MZ_守固:カウンタ
	SIF 对方_MZ_永属:カウンタ != 0
		对方_MZ_属:カウンタ = 对方_MZ_永属:カウンタ
	SIF 对方_MZ_永种:カウンタ != 0
		对方_MZ_种:カウンタ = 对方_MZ_永种:カウンタ
	SIF 对方_MZ_永星:カウンタ != 0
		对方_MZ_星:カウンタ = 对方_MZ_永星:カウンタ
	SIF 对方_MZ_永Ｔ:カウンタ != 0
		对方_MZ_Ｔ:カウンタ = 对方_MZ_永Ｔ:カウンタ
	SIF 对方_MZ_一星:カウンタ != 0
		对方_MZ_星:カウンタ = 对方_MZ_一星:カウンタ
	SIF 对方_MZ_一Ｔ:カウンタ != 0
		对方_MZ_Ｔ:カウンタ = 对方_MZ_一Ｔ:カウンタ
	SIF 对方_MZ_一属:カウンタ != 0
		对方_MZ_属:カウンタ = 对方_MZ_一属:カウンタ
	SIF 对方_MZ_一种:カウンタ != 0
		对方_MZ_种:カウンタ = 对方_MZ_一种:カウンタ
	SIF 对方_MZ_一性:カウンタ != 0
		对方_MZ_性:カウンタ = 对方_MZ_一性:カウンタ
	IF 对方_MZ_变化元ID:カウンタ > 0 && 卡片ID > 0 && 卡片ID != 使用不可区域
		VARSET RESULT
		TRYCALLFORM CARD_{卡片ID}("种类")
		IF RESULT == 超次元
			VARSET RESULTS
			TRYCALLFORM CARDNAME_{卡片ID}("出典作品")
			IF MATCH(RESULTS, "卡片战斗先导者")
				卡片_ID = 对方_MZ_变化元ID:カウンタ
				TRYCALLFORM CARD_{卡片_ID}("攻击力")
				对方_MZ_攻:カウンタ += RESULT
				TRYCALLFORM CARD_{卡片_ID}("守备力")
				对方_MZ_守:カウンタ += RESULT
			ENDIF
		ENDIF
	ENDIF
NEXT

; 手卡等级修正与解放免除：99.9% 无永星时直接 VARSET（消灭 4,000 次反射）
VARSET 自己_手_免除, 0
IF MATCH(自己_手_永星, 0) == 纸堆最大值
	VARSET 自己_手_一星, 0
ELSE
	FOR カウンタ, 0, 纸堆最大值
		IF 自己_手卡:カウンタ == -1
			自己_手_一星:カウンタ = 0
			自己_手_永星:カウンタ = 0
		ELSE
			自己_手_一星:カウンタ = 自己_手_永星:カウンタ
		ENDIF
	NEXT
ENDIF

VARSET 对方_手_免除, 0
IF MATCH(对方_手_永星, 0) == 纸堆最大值
	VARSET 对方_手_一星, 0
ELSE
	FOR カウンタ, 0, 纸堆最大值
		IF 对方_手卡:カウンタ == -1
			对方_手_一星:カウンタ = 0
			对方_手_永星:カウンタ = 0
		ELSE
			对方_手_一星:カウンタ = 对方_手_永星:カウンタ
		ENDIF
	NEXT
ENDIF
RETURN 0

@RESET_CONT_NEGATE
#DIM DYNAMIC カウンタ

FOR カウンタ, 0, 5
	IF 自己_场上:カウンタ == -1
		自己_MZ_无效:カウンタ = 0
		自己_MZ_发无:カウンタ = 0
	ELSE
		SIF 自己_MZ_无效:カウンタ == 3
			自己_MZ_无效:カウンタ = 0
		SIF 自己_MZ_发无:カウンタ == 3
			自己_MZ_发无:カウンタ = 0
	ENDIF
	IF 自己_魔陷:カウンタ == -1
		自己_魔_无效:カウンタ = 0
	ELSE
		SIF 自己_魔_无效:カウンタ == 3
			自己_魔_无效:カウンタ = 0
	ENDIF
	SIF 自己_魔_发无:カウンタ == 3
		自己_魔_发无:カウンタ = 0

	IF 对方_场上:カウンタ == -1
		对方_MZ_无效:カウンタ = 0
		对方_MZ_发无:カウンタ = 0
	ELSE
		SIF 对方_MZ_无效:カウンタ == 3
			对方_MZ_无效:カウンタ = 0
		SIF 对方_MZ_发无:カウンタ == 3
			对方_MZ_发无:カウンタ = 0
	ENDIF
	IF 对方_魔陷:カウンタ == -1
		对方_魔_无效:カウンタ = 0
	ELSE
		SIF 对方_魔_无效:カウンタ == 3
			对方_魔_无效:カウンタ = 0
	ENDIF
	SIF 对方_魔_发无:カウンタ == 3
		对方_魔_发无:カウンタ = 0
NEXT
RETURN 0
"""

    // =========================================================================
    // 3. 30.ターン進行.ERB 极速替换块
    // =========================================================================
    private const val FAST_STARTUP_HAND_ERB = """IF 决斗者 == "自己"
	IF MATCH(自己_手_召可, 1) > 0 || MATCH(自己_手_发可, 1) > 0 || MATCH(自己_手_公开, 1) > 0
		FOR カウンタ, 0, 纸堆最大值
			SIF 自己_手_召可:カウンタ == 1
				自己_手_召可:カウンタ = 0
			SIF 自己_手_发可:カウンタ == 1
				自己_手_发可:カウンタ = 0
			SIF 自己_手_公开:カウンタ == 1
				自己_手_公开:カウンタ = 0
		NEXT
	ENDIF
ELSE
	IF MATCH(对方_手_召可, 1) > 0 || MATCH(对方_手_发可, 1) > 0 || MATCH(对方_手_公开, 1) > 0
		FOR カウンタ, 0, 纸堆最大值
			SIF 对方_手_召可:カウンタ == 1
				对方_手_召可:カウンタ = 0
			SIF 对方_手_发可:カウンタ == 1
				对方_手_发可:カウンタ = 0
			SIF 对方_手_公开:カウンタ == 1
				对方_手_公开:カウンタ = 0
		NEXT
	ENDIF
ENDIF"""

    private const val FAST_RESET_FIELD_CONDITION_ERB = """@RESET_FIELD_CONDITION(执行者,设定数值,両者フラグ)
#DIMS DYNAMIC 执行者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 设定数值
#DIM DYNAMIC 両者フラグ
#DIM DYNAMIC L_CID

CALL 对面者判定(执行者)
对面者 = %RESULTS%

${'$'}INPUT_LOOP
IF 执行者 == "自己"
	FOR カウンタ, 0, 5
		L_CID = 自己_场上:カウンタ
		SIF L_CID == -1
			CONTINUE
		SIF 自己_MZ_破耐:カウンタ == 设定数值
			自己_MZ_破耐:カウンタ = 0
		SIF 自己_MZ_战耐:カウンタ == 设定数值
			自己_MZ_战耐:カウンタ = 0
		SIF 自己_MZ_对耐:カウンタ == 设定数值
			自己_MZ_对耐:カウンタ = 0
		SIF 自己_MZ_无差耐:カウンタ == 设定数值
			自己_MZ_无差耐:カウンタ = 0
		SIF 自己_MZ_效毕:カウンタ == 设定数值
			自己_MZ_效毕:カウンタ = 0
		SIF 自己_MZ_除耐:カウンタ == 设定数值
			自己_MZ_除耐:カウンタ = 0
		SIF 自己_MZ_モ耐:カウンタ == 设定数值
			自己_MZ_モ耐:カウンタ = 0
		SIF 自己_MZ_魔耐:カウンタ == 设定数值
			自己_MZ_魔耐:カウンタ = 0
		SIF 自己_MZ_罠耐:カウンタ == 设定数值
			自己_MZ_罠耐:カウンタ = 0
		SIF 自己_MZ_一破:カウンタ == 设定数值
			自己_MZ_一破:カウンタ = 0
		SIF 自己_MZ_无效:カウンタ == 设定数值
			自己_MZ_无效:カウンタ = 0
		SIF 自己_MZ_发无:カウンタ == 设定数值
			自己_MZ_发无:カウンタ = 0
		SIF 自己_MZ_表固:カウンタ == 设定数值
			自己_MZ_表固:カウンタ = 0
		SIF 自己_MZ_不材:カウンタ == 设定数值
			自己_MZ_不材:カウンタ = 0
		SIF 自己_MZ_接可:カウンタ == 设定数值
			自己_MZ_接可:カウンタ = 0
		SIF 自己_MZ_战无:カウンタ == 设定数值
			自己_MZ_战无:カウンタ = 0
		SIF 自己_MZ_直无:カウンタ == 设定数值
			自己_MZ_直无:カウンタ = 0
		SIF 自己_MZ_单攻:カウンタ == 设定数值
			自己_MZ_单攻:カウンタ = 0
		SIF 自己_MZ_战狂:カウンタ == 设定数值
			自己_MZ_战狂:カウンタ = 0
		SIF 自己_MZ_连战:カウンタ == 设定数值
			自己_MZ_连战:カウンタ = 0
		SIF 自己_MZ_守战:カウンタ == 设定数值
			自己_MZ_守战:カウンタ = 0
		SIF 自己_MZ_战除:カウンタ == 设定数值
			自己_MZ_战除:カウンタ = 0
		SIF 自己_MZ_攻击诱导:カウンタ == 设定数值
			自己_MZ_攻击诱导:カウンタ = 0
		SIF 自己_MZ_攻避:カウンタ == 设定数值
			自己_MZ_攻避:カウンタ = 0
		SIF 自己_MZ_火攻:カウンタ == 设定数值
			自己_MZ_火攻:カウンタ = 0
		SIF 自己_MZ_毒攻:カウンタ == 设定数值
			自己_MZ_毒攻:カウンタ = 0
		SIF 自己_MZ_吸攻:カウンタ == 设定数值
			自己_MZ_吸攻:カウンタ = 0
		SIF 自己_MZ_贯通:カウンタ == 设定数值
			自己_MZ_贯通:カウンタ = 0
		SIF 自己_MZ_直攻:カウンタ == 设定数值
			自己_MZ_直攻:カウンタ = 0
		SIF 自己_MZ_战阻:カウンタ == 设定数值
			自己_MZ_战阻:カウンタ = 0
		IF 设定数值 == 6 && L_CID > 0 && L_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("自己", 状况确认, "场上", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("自己", 状况确认, "场上", カウンタ)
		ENDIF
	NEXT
	FOR カウンタ, 0, 5
		L_CID = 自己_魔陷:カウンタ
		SIF L_CID == -1
			CONTINUE
		SIF 自己_魔_破耐:カウンタ == 设定数值
			自己_魔_破耐:カウンタ = 0
		SIF 自己_魔_无效:カウンタ == 设定数值
			自己_魔_无效:カウンタ = 0
		SIF 自己_魔_效毕:カウンタ == 设定数值
			自己_魔_效毕:カウンタ = 0
		SIF 自己_魔_发无:カウンタ == 设定数值
			自己_魔_发无:カウンタ = 0
		SIF 自己_魔_发可:カウンタ == 设定数值
			自己_魔_发可:カウンタ = 0
		SIF 自己_魔_一破:カウンタ == 设定数值
			自己_魔_一破:カウンタ = 0
		SIF 自己_魔_接可:カウンタ == 设定数值
			自己_魔_接可:カウンタ = 0
		IF 设定数值 == 6 && L_CID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("自己", 状况确认, "魔陷", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("自己", 状况确认, "魔陷", カウンタ)
		ENDIF
	NEXT
ELSE
	FOR カウンタ, 0, 5
		L_CID = 对方_场上:カウンタ
		SIF L_CID == -1
			CONTINUE
		SIF 对方_MZ_破耐:カウンタ == 设定数值
			对方_MZ_破耐:カウンタ = 0
		SIF 对方_MZ_战耐:カウンタ == 设定数值
			对方_MZ_战耐:カウンタ = 0
		SIF 对方_MZ_对耐:カウンタ == 设定数值
			对方_MZ_对耐:カウンタ = 0
		SIF 对方_MZ_无差耐:カウンタ == 设定数值
			对方_MZ_无差耐:カウンタ = 0
		SIF 对方_MZ_效毕:カウンタ == 设定数值
			对方_MZ_效毕:カウンタ = 0
		SIF 对方_MZ_除耐:カウンタ == 设定数值
			对方_MZ_除耐:カウンタ = 0
		SIF 对方_MZ_モ耐:カウンタ == 设定数值
			对方_MZ_モ耐:カウンタ = 0
		SIF 对方_MZ_魔耐:カウンタ == 设定数值
			对方_MZ_魔耐:カウンタ = 0
		SIF 对方_MZ_罠耐:カウンタ == 设定数值
			对方_MZ_罠耐:カウンタ = 0
		SIF 对方_MZ_一破:カウンタ == 设定数值
			对方_MZ_一破:カウンタ = 0
		SIF 对方_MZ_无效:カウンタ == 设定数值
			对方_MZ_无效:カウンタ = 0
		SIF 对方_MZ_发无:カウンタ == 设定数值
			对方_MZ_发无:カウンタ = 0
		SIF 对方_MZ_表固:カウンタ == 设定数值
			对方_MZ_表固:カウンタ = 0
		SIF 对方_MZ_不材:カウンタ == 设定数值
			对方_MZ_不材:カウンタ = 0
		SIF 对方_MZ_接可:カウンタ == 设定数值
			对方_MZ_接可:カウンタ = 0
		SIF 对方_MZ_战无:カウンタ == 设定数值
			对方_MZ_战无:カウンタ = 0
		SIF 对方_MZ_直无:カウンタ == 设定数值
			对方_MZ_直无:カウンタ = 0
		SIF 对方_MZ_单攻:カウンタ == 设定数值
			对方_MZ_单攻:カウンタ = 0
		SIF 对方_MZ_战狂:カウンタ == 设定数值
			对方_MZ_战狂:カウンタ = 0
		SIF 对方_MZ_连战:カウンタ == 设定数值
			对方_MZ_连战:カウンタ = 0
		SIF 对方_MZ_守战:カウンタ == 设定数值
			对方_MZ_守战:カウンタ = 0
		SIF 对方_MZ_战除:カウンタ == 设定数值
			对方_MZ_战除:カウンタ = 0
		SIF 对方_MZ_攻击诱导:カウンタ == 设定数值
			对方_MZ_攻击诱导:カウンタ = 0
		SIF 对方_MZ_攻避:カウンタ == 设定数值
			对方_MZ_攻避:カウンタ = 0
		SIF 对方_MZ_火攻:カウンタ == 设定数值
			对方_MZ_火攻:カウンタ = 0
		SIF 对方_MZ_毒攻:カウンタ == 设定数值
			对方_MZ_毒攻:カウンタ = 0
		SIF 对方_MZ_吸攻:カウンタ == 设定数值
			对方_MZ_吸攻:カウンタ = 0
		SIF 对方_MZ_贯通:カウンタ == 设定数值
			对方_MZ_贯通:カウンタ = 0
		SIF 对方_MZ_直攻:カウンタ == 设定数值
			对方_MZ_直攻:カウンタ = 0
		SIF 对方_MZ_战阻:カウンタ == 设定数值
			对方_MZ_战阻:カウンタ = 0
		IF 设定数值 == 6 && L_CID > 0 && L_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("对方", 状况确认, "场上", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("对方", 状况确认, "场上", カウンタ)
		ENDIF
	NEXT
	FOR カウンタ, 0, 5
		L_CID = 对方_魔陷:カウンタ
		SIF L_CID == -1
			CONTINUE
		SIF 对方_魔_破耐:カウンタ == 设定数值
			对方_魔_破耐:カウンタ = 0
		SIF 对方_魔_无效:カウンタ == 设定数值
			对方_魔_无效:カウンタ = 0
		SIF 对方_魔_效毕:カウンタ == 设定数值
			对方_魔_效毕:カウンタ = 0
		SIF 对方_魔_发无:カウンタ == 设定数值
			对方_魔_发无:カウンタ = 0
		SIF 对方_魔_发可:カウンタ == 设定数值
			对方_魔_发可:カウンタ = 0
		SIF 对方_魔_一破:カウンタ == 设定数值
			对方_魔_一破:カウンタ = 0
		SIF 对方_魔_接可:カウンタ == 设定数值
			对方_魔_接可:カウンタ = 0
		IF 设定数值 == 6 && L_CID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_CID}("对方", 状况确认, "魔陷", カウンタ)
			SIF RESULT == 1
				TRYCALLFORM CARDEFFECT_{L_CID}("对方", 状况确认, "魔陷", カウンタ)
		ENDIF
	NEXT
ENDIF

IF 両者フラグ == 1 && 设定数值 != 4
	IF 执行者 != 对面者
		执行者 = %对面者%
		GOTO INPUT_LOOP
	ENDIF
ENDIF"""

    private const val FAST_CARD_END_AUTOMATE_ERB = """@CARD_END_AUTOMATE
#DIMS DYNAMIC 执行者
#DIMS DYNAMIC 对面者
#DIM DYNAMIC カウンタ
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC ループ通過
#DIM DYNAMIC L_END_VAL
#DIM DYNAMIC L_RET_VAL
#DIM DYNAMIC L_DIRTY

执行者 = %回合玩家%
${'$'}INPUT_LOOP
CALL 对面者判定(执行者)
对面者 = %RESULTS%

FOR カウンタ, 0, 5
	IF 执行者 == "自己"
		L_END_VAL = 自己_MZ_终处:カウンタ
	ELSE
		L_END_VAL = 对方_MZ_终处:カウンタ
	ENDIF
	SIF L_END_VAL == 0
		CONTINUE
	IF L_END_VAL == 破坏行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 破坏行)
	ELSEIF L_END_VAL == 迟破坏行
		SIF 回合玩家 == 执行者
			CONTINUE
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 破坏行)
	ELSEIF L_END_VAL == 手卡行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 手卡行)
	ELSEIF L_END_VAL == 迟手卡行
		SIF 回合玩家 == 执行者
			CONTINUE
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 手卡行)
	ELSEIF L_END_VAL == 卡组行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 卡组行)
	ELSEIF L_END_VAL == 迟卡组行
		SIF 回合玩家 == 执行者
			CONTINUE
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 卡组行)
	ELSEIF L_END_VAL == 额外卡组行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 额外卡组行)
	ELSEIF L_END_VAL == 除外行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 除外行)
	ELSEIF L_END_VAL == 返还行
		IF 怪兽数(对面者) != 5
			SETVAR @"%执行者%_MZ_终处:カウンタ", 0
			CALL FULLRESET
			CALL CARD_GET_CONTROL(执行者, カウンタ, 0, 1)
		ELSE
			CALL CARD_DISPOSE(执行者, "场上", カウンタ, 完全墓地行)
		ENDIF
	ELSEIF L_END_VAL == 迟返还行
		SIF 回合玩家 != 执行者
			CONTINUE
		IF 怪兽数(对面者) != 5
			SETVAR @"%执行者%_MZ_终处:カウンタ", 0
			CALL FULLRESET
			CALL CARD_GET_CONTROL(执行者, カウンタ, 0, 1)
		ELSE
			CALL CARD_DISPOSE(执行者, "场上", カウンタ, 完全墓地行)
		ENDIF
	ENDIF
	L_DIRTY = 1
	SIF GETVAR(@"%执行者%_MZ_终处:カウンタ") >= 1
		SETVAR @"%执行者%_MZ_终处:カウンタ", 0
NEXT

FOR カウンタ, 0, 5
	IF 执行者 == "自己"
		L_END_VAL = 自己_魔_终处:カウンタ
	ELSE
		L_END_VAL = 对方_魔_终处:カウンタ
	ENDIF
	SIF L_END_VAL == 0
		CONTINUE
	IF L_END_VAL == 破坏行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 破坏行)
	ELSEIF L_END_VAL == 迟破坏行 && 回合玩家 != 执行者
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 破坏行)
	ELSEIF L_END_VAL == 手卡行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 手卡行)
	ELSEIF L_END_VAL == 迟手卡行 && 回合玩家 != 执行者
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 手卡行)
	ELSEIF L_END_VAL == 卡组行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 卡组行)
	ELSEIF L_END_VAL == 迟卡组行 && 回合玩家 != 执行者
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 卡组行)
	ELSEIF L_END_VAL == 额外卡组行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 额外卡组行)
	ELSEIF L_END_VAL == 除外行
		CALL CARD_DISPOSE(执行者, "场上", カウンタ, 除外行)
	ENDIF
	L_DIRTY = 1
	SIF GETVAR(@"%执行者%_魔_终处:カウンタ") >= 1
		SETVAR @"%执行者%_魔_终处:カウンタ", 0
NEXT

IF ループ通過 == 0
	ループ通過 = 1
	执行者 = %对面者%
	GOTO INPUT_LOOP
ENDIF

IF MATCH(自己_除_归还, 0) < 纸堆最大值 || MATCH(对方_除_归还, 0) < 纸堆最大值
	SIF L_DIRTY == 1
		CALL CARD_LOADUP
	L_DIRTY = 0
	ループ通過 = 0
	执行者 = %回合玩家%
	${'$'}INPUT_LOOP_2
	CALL 对面者判定(执行者)
	对面者 = %RESULTS%
	IF (执行者 == "自己" && MATCH(自己_除_归还, 0) < 纸堆最大值) || (执行者 == "对方" && MATCH(对方_除_归还, 0) < 纸堆最大值)
		FOR カウンタ, 0, 纸堆最大值
			IF 执行者 == "自己"
				L_RET_VAL = 自己_除_归还:カウンタ
				卡片ID = 自己_除外:カウンタ
			ELSE
				L_RET_VAL = 对方_除_归还:カウンタ
				卡片ID = 对方_除外:カウンタ
			ENDIF
			SIF L_RET_VAL == 0
				CONTINUE
			IF 卡片ID <= 0
				SETVAR @"%执行者%_除_归还:カウンタ", 0
				CONTINUE
			ENDIF
			IF L_RET_VAL == 1
				IF 怪兽数(执行者) < 5
					CALL FULLRESET
					CALL CARD_SP_SUMMON(执行者, "除外", カウンタ, "", 0, 2)
				ELSE
					TRYCALLFORM CARDNAME_{卡片ID}("名称")
					PRINTFORML %RESULTS%无法回归，只能在次元夹缝中徘徊。
				ENDIF
			ELSEIF L_RET_VAL == 2
				TRYCALLFORM CARDNAME_{卡片ID}("名称")
				PRINTFORML 被除外的%RESULTS%回到了墓地。
				CALL CARD_ADD(执行者, "除外", "墓地", カウンタ, "", 1)
			ELSEIF L_RET_VAL == 3
				TRYCALLFORM CARDNAME_{卡片ID}("名称")
				PRINTFORML 被除外的%RESULTS%回到了手卡。
				CALL CARD_ADD(执行者, "除外", "手卡", カウンタ, "", 1)
			ENDIF
			SETVAR @"%执行者%_除_归还:カウンタ", 0
			L_DIRTY = 1
		NEXT
	ENDIF
	IF ループ通過 == 0
		ループ通過 = 1
		执行者 = %对面者%
		GOTO INPUT_LOOP_2
	ENDIF
ENDIF

SIF L_DIRTY == 1
	CALL CARD_LOADUP

FOR カウンタ, 0, 5
	IF 回合玩家 == "自己"
		卡片ID = 自己_场上:カウンタ
		SIF 卡片ID <= 0 || 自己_MZ_变化元ID:カウンタ <= 0
			CONTINUE
	ELSE
		卡片ID = 对方_场上:カウンタ
		SIF 卡片ID <= 0 || 对方_MZ_变化元ID:カウンタ <= 0
			CONTINUE
	ENDIF
	TRYCALLFORM CARD_{卡片ID}("种类")
	SIF RESULT != 超次元
		CONTINUE
	TRYCALLFORM CARDNAME_{卡片ID}("出典作品")
	SIF !MATCH(RESULTS, "卡片战斗先导者")
		CONTINUE
	CALL CARD_DISPOSE(回合玩家, "场上", カウンタ, 额外卡组行)
NEXT"""

    // =========================================================================
    // 4. 99.汎用処理いろいろ.ERB 极速替换块（@CARD_NEGATE + @ENSLAVE_RELEASE）
    // =========================================================================
    private const val FAST_CARD_NEGATE_ERB = """@CARD_NEGATE(决斗者,种类,区域,地点,卡片ID,发动处理中)
#DIMS DYNAMIC 决斗者
#DIMS DYNAMIC 区域
#DIM DYNAMIC 种类
#DIM DYNAMIC 地点
#DIM DYNAMIC 卡片ID
#DIM DYNAMIC 发动处理中
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_HAS_GLOBAL

IF !GROUPMATCH(种类,攻守变动,永续效果,常在无效,攻纹章启动,短纹章启动,永纹章启动,永攻纹章启动,状况确认,极限条件,邪神变动)
	SIF 自己_决斗败北旗帜 >= 1 || 对方_决斗败北旗帜 >= 1
		RETURN 1
ENDIF
SIF 场地表示中 == 1
	RETURN 1

SIF 种类 == 付与效果 || 种类 == 场上启动付与 || 种类 == 对方启动付与 || 种类 == 极限条件 || 种类 == 可否连锁 || 种类 == 效果特殊召唤 || 种类 == 状况确认
	RETURN 0

; ERAゴーストリック勢
SIF GROUPMATCH(卡片ID,59570,59571,59572,59573,59574) && GROUPMATCH(种类,反应效果,永续效果,发动诱发,攻击时诱发,回合结束时)
	RETURN 0

IF 区域 == "场上" && 发动处理中 != 1
	IF 决斗者 == "自己"
		SIF 自己_MZ_表:地点 == 3
			RETURN 1
	ELSE
		SIF 对方_MZ_表:地点 == 3
			RETURN 1
	ENDIF
ENDIF

SIF 卡片ID == 58242 || 卡片ID == 150974
	RETURN 0
SIF 卡片ID == 430101 && 种类 == 攻守变动
	RETURN 0
SIF 卡片ID == 50869 && 种类 == 场上启动
	RETURN 0
SIF GROUPMATCH(卡片ID,1374,57320,56557) && 种类 == 永续效果
	RETURN 0
SIF 卡片ID == 91651 && 种类 == 发动诱发
	RETURN 0
SIF 卡片ID == 23004
	RETURN 0

IF 决斗者 == "对方" && 发动处理中 != 1
	CALL ENEMY_RUTIN_EFFECT(种类,区域,地点,卡片ID)
	SIF RESULT == 1
		RETURN 1
ENDIF

IF 决斗者 == "自己"
	SIF 自己_禁カウンタ > 0 && FINDELEMENT(自己_禁止令, 卡片ID) != -1
		RETURN 1
	SIF 自己_T1禁カウンタ > 0 && FINDELEMENT(自己_T1禁止令, 卡片ID) != -1
		RETURN 1
	SIF 自己_C1禁カウンタ > 0 && FINDELEMENT(自己_C1禁止令, 卡片ID) != -1
		RETURN 1

	IF !GROUPMATCH(种类, 攻守变动, 永续效果, 攻纹章启动, 短纹章启动, 永纹章启动, 永攻纹章启动, 时限纹章启动, 效后纹章启动)
		L_HAS_GLOBAL = 自己_魔法陷阱无效 + 自己_怪兽效果无效 + 自己_龙以外无效 + 自己_魔无效 + 自己_魔法限制 + 自己_罠无效 + 自己_通常无效 + 自己_逆通常无效 + 自己_FUS效果无效 + 自己_SYN效果无效 + 自己_XYZ效果无效 + 自己_LIN效果无效 + 自己_零效果无效 + 自己_属性效果无效 + 自己_种族效果无效 + 自己_光属性效果无效 + 自己_暗属性效果无效 + 自己_地属性效果无效 + 自己_水属性效果无效 + 自己_炎属性效果无效 + 自己_风属性效果无效 + 自己_等级效果无效
		IF L_HAS_GLOBAL > 0
			VARSET RESULT
			TRYCALLFORM CARD_{卡片ID}("种类")
			L_KIND = RESULT
			SIF 自己_魔法陷阱无效 >= 1 && L_KIND >= 20
				RETURN 1
			SIF 自己_怪兽效果无效 >= 1 && L_KIND <= 怪兽全部
				RETURN 1
			IF 自己_龙以外无效 >= 1 && L_KIND <= 怪兽全部
				TRYCALLFORM CARD_{卡片ID}("种族")
				SIF RESULT != 龙族
					RETURN 1
			ENDIF
			SIF 自己_魔无效 >= 1 && INRANGE(L_KIND, 20, 30)
				RETURN 1
			SIF 自己_魔法限制 >= 1 && 自己_魔法发动数 >= 1 && INRANGE(L_KIND, 20, 30)
				RETURN 1
			SIF 自己_罠无效 >= 1 && INRANGE(L_KIND, 30, 40)
				RETURN 1
			SIF 自己_通常无效 >= 1 && GROUPMATCH(L_KIND, 通常魔法, 通常陷阱)
				RETURN 1
			SIF 自己_逆通常无效 >= 1 && GROUPMATCH(L_KIND, 速攻魔法, 装备魔法, 永续魔法, 场地, 永续陷阱)
				RETURN 1
			SIF 自己_FUS效果无效 >= 1 && L_KIND == 融合
				RETURN 1
			SIF 自己_SYN效果无效 >= 1 && L_KIND == 同调
				RETURN 1
			SIF 自己_XYZ效果无效 >= 1 && L_KIND == 超量
				RETURN 1
			SIF 自己_LIN效果无效 >= 1 && L_KIND == 连接
				RETURN 1
			IF L_KIND <= 10
				IF 自己_零效果无效 >= 1
					IF 区域 == "场上"
						SIF 自己_MZ_攻:地点 == 0
							RETURN 1
					ELSE
						TRYCALLFORM CARD_{卡片ID}("攻击力")
						SIF RESULT == 0
							RETURN 1
					ENDIF
				ENDIF
				IF 自己_属性效果无效 >= 1
					TRYCALLFORM CARD_{卡片ID}("属性")
					SIF RESULT != 自己_属性效果无效
						RETURN 1
				ENDIF
				IF 自己_种族效果无效 >= 1
					TRYCALLFORM CARD_{卡片ID}("种族")
					SIF RESULT != 自己_种族效果无效
						RETURN 1
				ENDIF
				IF 自己_光属性效果无效 + 自己_暗属性效果无效 + 自己_地属性效果无效 + 自己_水属性效果无效 + 自己_炎属性效果无效 + 自己_风属性效果无效 > 0
					TRYCALLFORM CARD_{卡片ID}("属性")
					SIF 自己_光属性效果无效 >= 1 && RESULT == 光属性
						RETURN 1
					SIF 自己_暗属性效果无效 >= 1 && RESULT == 暗属性
						RETURN 1
					SIF 自己_地属性效果无效 >= 1 && RESULT == 地属性
						RETURN 1
					SIF 自己_水属性效果无效 >= 1 && RESULT == 水属性
						RETURN 1
					SIF 自己_炎属性效果无效 >= 1 && RESULT == 炎属性
						RETURN 1
					SIF 自己_风属性效果无效 >= 1 && RESULT == 风属性
						RETURN 1
				ENDIF
				IF 自己_等级效果无效 >= 1
					IF 区域 == "场上"
						SIF 自己_MZ_星:地点 <= 5
							RETURN 1
					ELSE
						TRYCALLFORM CARD_{卡片ID}("等级")
						SIF RESULT <= 5
							RETURN 1
					ENDIF
				ENDIF
			ENDIF
		ENDIF
	ENDIF

	IF 区域 == "墓地"
		SIF 自己_墓地_无效 >= 1
			RETURN 1
		IF 自己_墓地_怪兽无效 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT <= 10
				RETURN 1
		ENDIF
		IF 自己_魔香效果 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT > 10
				RETURN 1
		ENDIF
	ENDIF
	SIF 种类 == 战破坏→墓地
		RETURN 0
	IF 区域 == "场上"
		SIF GROUPMATCH(种类, 召唤时, 特殊召唤时, EX召唤时) && 自己_登场时无效 >= 1
			RETURN 1
		IF !GROUPMATCH(种类, 攻守变动, 永续效果, 常在无效)
			SIF 自己_勇者縛り >= 1 && 自己_MZ_召种:地点 == 召种通常
				RETURN 1
			SIF 自己_MZ_发无:地点 >= 1
				RETURN 1
		ENDIF
		SIF 自己_MZ_表:地点 == 3 && 发动处理中 != 1
			RETURN 1
		IF 自己_MZ_无效:地点 >= 1
			IF 发动处理中
				SIF 自己_MZ_個ID:地点 == 效后_个别ID:处理中编号
					RETURN 1
			ELSE
				RETURN 1
			ENDIF
		ENDIF
	ELSEIF 区域 == "魔陷"
		SIF 自己_魔_无效:地点 >= 1
			RETURN 1
		IF 自己_魔_表:地点 >= 2 && !GROUPMATCH(种类, 魔陷启动, 自由诱发, 状况确认)
			TRYCALLFORM CARD_{自己_魔陷:地点}("种类")
			SIF GROUPMATCH(RESULT, 永续魔法, 永续陷阱, 装备魔法, 场地)
				RETURN 1
		ENDIF
		SIF !GROUPMATCH(种类, 攻守变动, 永续效果, 常在无效) && 自己_魔_发无:地点 >= 1
			RETURN 1
	ELSEIF 区域 == "手卡"
		IF 自己_魔香效果 + 自己_手卡_怪兽无效 + 自己_逆魔香效果 > 0
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF 自己_魔香效果 >= 1 && RESULT > 10
				RETURN 1
			SIF 自己_手卡_怪兽无效 >= 1 && RESULT <= 10
				RETURN 1
			SIF 自己_逆魔香效果 >= 1 && RESULT < 10
				RETURN 1
		ENDIF
	ENDIF
	SIF INRANGE(种类, 场上→墓地, 场上→战离) && 自己_墓地_无效 >= 1
		RETURN 1
	IF 区域 == "除外" || 种类 == 除外时
		SIF 自己_除外_无效 >= 1
			RETURN 1
		IF 自己_除外_怪兽无效 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT <= 10
				RETURN 1
		ENDIF
	ENDIF
ELSE
	SIF 对方_禁カウンタ > 0 && FINDELEMENT(对方_禁止令, 卡片ID) != -1
		RETURN 1
	SIF 对方_T1禁カウンタ > 0 && FINDELEMENT(对方_T1禁止令, 卡片ID) != -1
		RETURN 1
	SIF 对方_C1禁カウンタ > 0 && FINDELEMENT(对方_C1禁止令, 卡片ID) != -1
		RETURN 1

	IF !GROUPMATCH(种类, 攻守变动, 永续效果, 攻纹章启动, 短纹章启动, 永纹章启动, 永攻纹章启动, 时限纹章启动, 效后纹章启动)
		L_HAS_GLOBAL = 对方_魔法陷阱无效 + 对方_怪兽效果无效 + 对方_龙以外无效 + 对方_魔无效 + 对方_魔法限制 + 对方_罠无效 + 对方_通常无效 + 对方_逆通常无效 + 对方_FUS效果无效 + 对方_SYN效果无效 + 对方_XYZ效果无效 + 对方_LIN效果无效 + 对方_零效果无效 + 对方_属性效果无效 + 对方_种族效果无效 + 对方_光属性效果无效 + 对方_暗属性效果无效 + 对方_地属性效果无效 + 对方_水属性效果无效 + 对方_炎属性效果无效 + 对方_风属性效果无效 + 对方_等级效果无效
		IF L_HAS_GLOBAL > 0
			VARSET RESULT
			TRYCALLFORM CARD_{卡片ID}("种类")
			L_KIND = RESULT
			SIF 对方_魔法陷阱无效 >= 1 && L_KIND >= 20
				RETURN 1
			SIF 对方_怪兽效果无效 >= 1 && L_KIND <= 怪兽全部
				RETURN 1
			IF 对方_龙以外无效 >= 1 && L_KIND <= 怪兽全部
				TRYCALLFORM CARD_{卡片ID}("种族")
				SIF RESULT != 龙族
					RETURN 1
			ENDIF
			SIF 对方_魔无效 >= 1 && INRANGE(L_KIND, 20, 30)
				RETURN 1
			SIF 对方_魔法限制 >= 1 && 对方_魔法发动数 >= 1 && INRANGE(L_KIND, 20, 30)
				RETURN 1
			SIF 对方_罠无效 >= 1 && INRANGE(L_KIND, 30, 40)
				RETURN 1
			SIF 对方_通常无效 >= 1 && GROUPMATCH(L_KIND, 通常魔法, 通常陷阱)
				RETURN 1
			SIF 对方_逆通常无效 >= 1 && GROUPMATCH(L_KIND, 速攻魔法, 装备魔法, 永续魔法, 场地, 永续陷阱)
				RETURN 1
			SIF 对方_FUS效果无效 >= 1 && L_KIND == 融合
				RETURN 1
			SIF 对方_SYN效果无效 >= 1 && L_KIND == 同调
				RETURN 1
			SIF 对方_XYZ效果无效 >= 1 && L_KIND == 超量
				RETURN 1
			SIF 对方_LIN效果无效 >= 1 && L_KIND == 连接
				RETURN 1
			IF L_KIND <= 10
				IF 对方_零效果无效 >= 1
					IF 区域 == "场上"
						SIF 对方_MZ_攻:地点 == 0
							RETURN 1
					ELSE
						TRYCALLFORM CARD_{卡片ID}("攻击力")
						SIF RESULT == 0
							RETURN 1
					ENDIF
				ENDIF
				IF 对方_属性效果无效 >= 1
					TRYCALLFORM CARD_{卡片ID}("属性")
					SIF RESULT != 对方_属性效果无效
						RETURN 1
				ENDIF
				IF 对方_种族效果无效 >= 1
					TRYCALLFORM CARD_{卡片ID}("种族")
					SIF RESULT != 对方_种族效果无效
						RETURN 1
				ENDIF
				IF 对方_光属性效果无效 + 对方_暗属性效果无效 + 对方_地属性效果无效 + 对方_水属性效果无效 + 对方_炎属性效果无效 + 对方_风属性效果无效 > 0
					TRYCALLFORM CARD_{卡片ID}("属性")
					SIF 对方_光属性效果无效 >= 1 && RESULT == 光属性
						RETURN 1
					SIF 对方_暗属性效果无效 >= 1 && RESULT == 暗属性
						RETURN 1
					SIF 对方_地属性效果无效 >= 1 && RESULT == 地属性
						RETURN 1
					SIF 对方_水属性效果无效 >= 1 && RESULT == 水属性
						RETURN 1
					SIF 对方_炎属性效果无效 >= 1 && RESULT == 炎属性
						RETURN 1
					SIF 对方_风属性效果无效 >= 1 && RESULT == 风属性
						RETURN 1
				ENDIF
				IF 对方_等级效果无效 >= 1
					IF 区域 == "场上"
						SIF 对方_MZ_星:地点 <= 5
							RETURN 1
					ELSE
						TRYCALLFORM CARD_{卡片ID}("等级")
						SIF RESULT <= 5
							RETURN 1
					ENDIF
				ENDIF
			ENDIF
		ENDIF
	ENDIF

	IF 区域 == "墓地"
		SIF 对方_墓地_无效 >= 1
			RETURN 1
		IF 对方_墓地_怪兽无效 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT <= 10
				RETURN 1
		ENDIF
		IF 对方_魔香效果 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT > 10
				RETURN 1
		ENDIF
	ENDIF
	SIF 种类 == 战破坏→墓地
		RETURN 0
	IF 区域 == "场上"
		SIF GROUPMATCH(种类, 召唤时, 特殊召唤时, EX召唤时) && 对方_登场时无效 >= 1
			RETURN 1
		IF !GROUPMATCH(种类, 攻守变动, 永续效果, 常在无效)
			SIF 对方_勇者縛り >= 1 && 对方_MZ_召种:地点 == 召种通常
				RETURN 1
			SIF 对方_MZ_发无:地点 >= 1
				RETURN 1
		ENDIF
		SIF 对方_MZ_表:地点 == 3 && 发动处理中 != 1
			RETURN 1
		IF 对方_MZ_无效:地点 >= 1
			IF 发动处理中
				SIF 对方_MZ_個ID:地点 == 效后_个别ID:处理中编号
					RETURN 1
			ELSE
				RETURN 1
			ENDIF
		ENDIF
	ELSEIF 区域 == "魔陷"
		SIF 对方_魔_无效:地点 >= 1
			RETURN 1
		IF 对方_魔_表:地点 >= 2 && !GROUPMATCH(种类, 魔陷启动, 自由诱发, 状况确认)
			TRYCALLFORM CARD_{对方_魔陷:地点}("种类")
			SIF GROUPMATCH(RESULT, 永续魔法, 永续陷阱, 装备魔法, 场地)
				RETURN 1
		ENDIF
		SIF !GROUPMATCH(种类, 攻守变动, 永续效果, 常在无效) && 对方_魔_发无:地点 >= 1
			RETURN 1
	ELSEIF 区域 == "手卡"
		IF 对方_魔香效果 + 对方_手卡_怪兽无效 + 对方_逆魔香效果 > 0
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF 对方_魔香效果 >= 1 && RESULT > 10
				RETURN 1
			SIF 对方_手卡_怪兽无效 >= 1 && RESULT <= 10
				RETURN 1
			SIF 对方_逆魔香效果 >= 1 && RESULT < 10
				RETURN 1
		ENDIF
	ENDIF
	SIF INRANGE(种类, 场上→墓地, 场上→战离) && 对方_墓地_无效 >= 1
		RETURN 1
	IF 区域 == "除外" || 种类 == 除外时
		SIF 对方_除外_无效 >= 1
			RETURN 1
		IF 对方_除外_怪兽无效 >= 1
			TRYCALLFORM CARD_{卡片ID}("种类")
			SIF RESULT <= 10
				RETURN 1
		ENDIF
	ENDIF
ENDIF
RETURN 0"""
}
