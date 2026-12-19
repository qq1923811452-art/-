@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "ReturnCount",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 幂等补丁底座（P0 跨版本升级安全保障）+ 独立共享辅助脚本 `MISTBELL_OCG_DUEL_FAST.ERB`。
 *
 * 设计原则：
 * 1. 所有注入均使用 `;<<MB_INS:id>> ... ;<<MB_INS_END:id>>` 或 `;<<MB_REP:id>> ... ;<<MB_REP_END:id>>` 显式围栏，
 *    升版时先按围栏剥离/原位替换，绝不产生重复 `#DIM`、重复 `$LABEL` 或重复 `@FUNCTION`。
 * 2. 兼容清理工作区里残留的老版本 `V6`/`V8` 补丁（原地恢复原始结构后再施打新版）。
 * 3. 所有公共辅助 `@MISTBELL_*` 函数集中在独立文件 `MISTBELL_OCG_DUEL_FAST.ERB`，
 *    供 `97（盤面）`、`97（カード）`、`11.チェーン関連`、`00.カードフィルタ`、`21.カード誘発効果`、`31.情報更新` 共享。
 */
@Suppress("LargeClass")
internal object EraDuelPatchBase {
    const val HELPER_ERB_FILENAME = "MISTBELL_OCG_DUEL_FAST.ERB"

    private val HEADER_TAG_LINE =
        Regex("""^;MISTBELL_OCG_[A-Z0-9_]+_V\d+[ \t]*\r?\n""", RegexOption.MULTILINE)

    private val MB_INS_BLOCK =
        Regex("""^[ \t]*;<<MB_INS:[^>]+>>\r?\n[\s\S]*?^[ \t]*;<<MB_INS_END:[^>]+>>[ \t]*\r?\n?""", RegexOption.MULTILINE)

    private val MB_TAIL_BLOCK =
        Regex("""(?:\r?\n)*;<<MB_TAIL_BEGIN>>[\s\S]*?;<<MB_TAIL_END>>[ \t]*\r?\n?""")

    fun lineSep(text: String): String = if (text.contains("\r\n")) "\r\n" else "\n"

    fun isAlreadyAtVersion(
        text: String,
        versionTag: String,
    ): Boolean = text.contains(versionTag)

    fun prependVersionTag(
        text: String,
        versionTag: String,
        sep: String,
    ): String = "$versionTag$sep$text"

    /** 剥离新版通用头标、全部 `;<<MB_INS:...>>` 插入块以及 `;<<MB_TAIL_BEGIN>>` 尾块。 */
    fun stripManagedInsertions(text: String): String {
        var out = HEADER_TAG_LINE.replace(text, "")
        out = MB_INS_BLOCK.replace(out, "")
        out = MB_TAIL_BLOCK.replace(out, "")
        return out
    }

    /** 构造带围栏的插入片段（供 `replaceFirst` 注入在锚点前/后）。 */
    fun insBlock(
        id: String,
        body: String,
        indent: String = "",
        sep: String,
    ): String {
        val indentedBody =
            body.trimEnd('\r', '\n')
                .lines()
                .joinToString(sep) { line -> if (line.isEmpty()) "" else "$indent$line" }
        return "$indent;<<MB_INS:$id>>$sep$indentedBody$sep$indent;<<MB_INS_END:$id>>$sep"
    }

    /** 构造带围栏的替换片段（下次升级直接按围栏 ID 原位覆盖，无需重新匹配原版锚点）。 */
    fun repBlock(
        id: String,
        body: String,
        indent: String = "",
        sep: String,
    ): String {
        val indentedBody =
            body.trimEnd('\r', '\n')
                .lines()
                .joinToString(sep) { line -> if (line.isEmpty()) "" else "$indent$line" }
        return "$indent;<<MB_REP:$id>>$sep$indentedBody$sep$indent;<<MB_REP_END:$id>>"
    }

    /**
     * 幂等替换：若已有 `;<<MB_REP:id>> ... ;<<MB_REP_END:id>>` 则原位更新；
     * 否则按 `fallbackAnchors` 顺序命中第一个正则并替换为带围栏的新内容。
     */
    @Suppress("LongParameterList")
    fun replaceOrUpdateRep(
        text: String,
        id: String,
        sep: String,
        newBody: String,
        indent: String = "",
        vararg fallbackAnchors: Regex,
    ): String {
        val escapedId = Regex.escape(id)
        val existing =
            Regex(
                """^([ \t]*);<<MB_REP:$escapedId>>\r?\n[\s\S]*?^[ \t]*;<<MB_REP_END:$escapedId>>""",
                RegexOption.MULTILINE,
            )
        val existingMatch = existing.find(text)
        if (existingMatch != null) {
            val useIndent = if (indent.isNotEmpty()) indent else existingMatch.groupValues[1]
            val rep = repBlock(id, newBody, useIndent, sep)
            return text.substring(0, existingMatch.range.first) + rep + text.substring(existingMatch.range.last + 1)
        }
        for (anchor in fallbackAnchors) {
            val m = anchor.find(text)
            if (m != null) {
                val rep = repBlock(id, newBody, indent, sep)
                return text.substring(0, m.range.first) + rep + text.substring(m.range.last + 1)
            }
        }
        return text
    }

    /** Kotlin 低版本兼容的单次正则变换替换。 */
    fun replaceFirst(
        text: String,
        regex: Regex,
        transform: (MatchResult) -> String,
    ): String {
        val m = regex.find(text) ?: return text
        return text.substring(0, m.range.first) + transform(m) + text.substring(m.range.last + 1)
    }

    /** 校验目标 ERB 文本是否包含补丁依赖的全部老版符号；任意缺失即自动回退安全模式，0 报错。 */
    fun containsAllSymbols(
        text: String,
        vararg symbols: String,
    ): Boolean = symbols.all { sym -> text.contains(sym) }

    /**
     * 在 `@funcName` 的全部 `#DIM/#DIMS/#LOCALSIZE/#LOCALSSIZE` 声明之后安全插入围栏代码块。
     * 不依赖函数参数个数或内部首行文本，跨版本重构高度稳定（兼容含 UTF-8 BOM 的首行函数）。
     */
    fun injectAfterFunctionHeader(
        text: String,
        funcName: String,
        insId: String,
        body: String,
        sep: String,
    ): String {
        val escaped = Regex.escape(funcName)
        val headerRegex =
            Regex(
                """(^\uFEFF?@$escaped(?:\b|\()[^\r\n]*\r?\n""" +
                    """(?:[ \t]*(?:#(?:DIM|DIMS|LOCALSIZE|LOCALSSIZE|FUNCTION|FUNCTIONS)\b[^\r\n]*|;[^\r\n]*)?[ \t]*\r?\n)*)""",
                RegexOption.MULTILINE,
            )
        return replaceFirst(text, headerRegex) { mr ->
            mr.groupValues[1] + insBlock(insId, body, "", sep)
        }
    }

    /** 仅对指定 `@funcName` 的函数体范围执行变换，绝不波及同文件其他函数。 */
    fun transformFunctionBody(
        text: String,
        funcName: String,
        transform: (String) -> String,
    ): String {
        val escaped = Regex.escape(funcName)
        val startRegex = Regex("""^\uFEFF?@$escaped(?:\b|\()[^\r\n]*\r?\n""", RegexOption.MULTILINE)
        val startMatch = startRegex.find(text) ?: return text
        val bodyStart = startMatch.range.last + 1
        val nextFuncRegex = Regex("""^@[A-Za-z0-9_\u4e00-\u9fff\u3040-\u30ff]""", RegexOption.MULTILINE)
        val nextMatch = nextFuncRegex.find(text, bodyStart)
        val bodyEnd = nextMatch?.range?.first ?: text.length
        val oldBody = text.substring(bodyStart, bodyEnd)
        val newBody = transform(oldBody)
        if (newBody == oldBody) return text
        return text.substring(0, bodyStart) + newBody + text.substring(bodyEnd)
    }

    /**
     * 通用符号无关空槽早跳过：针对新版重构文件（如 31/21/DUEL_ENEMY_TURN），
     * 在 `FOR カウンタ, 0, 纸堆最大值` 循环中紧跟 `GETVAR` 读取且未判 -1 时不引入任何硬编码变量名。
     */
    fun injectSafeEmptyCardSkip(
        text: String,
        prefixId: String,
        sep: String,
    ): String {
        val skipIds = "(?:卡片_ID|确认卡片_ID|召唤卡片_ID|L_CID)"
        val loopReadRegex =
            Regex(
                """(^([ \t]*)$skipIds[ \t]*=[ \t]*GETVAR\(@"[^"]+"\)[ \t]*\r?\n)(?![ \t]*SIF[ \t]+$skipIds[ \t]*==[ \t]*-1)""",
                RegexOption.MULTILINE,
            )
        var idx = 0
        return loopReadRegex.replace(text) { mr ->
            idx++
            val line = mr.groupValues[1]
            val indent = mr.groupValues[2]
            val lhs = line.trim().substringBefore('=').trim()
            line + insBlock("${prefixId}_SKIP_$idx", "SIF $lhs == -1\n\tCONTINUE", indent, sep)
        }
    }

    /**
     * 通用非侵入 500 格空区跳过：
     * 匹配 `FOR カウンタ, 0, 纸堆最大值` 紧跟 `SIF GETVAR(@"%<side>%_<zone>:カウンタ") == -1 / CONTINUE` 的循环，
     * 在循环入口之前注入 `IF MISTBELL_ZONE_LIMIT(<side>, "<zone>") > 0` 并在对应的 `NEXT` 后闭合 `ENDIF`，
     * 空区（如 0 除外 / 0 墓地 / 0 额外）直接 O(1) 跳过全部 500 次迭代，不改动任何游戏逻辑与符号。
     */
    fun injectFastZoneEmptySkip(
        text: String,
        prefixId: String,
        sep: String,
    ): String {
        val loopRegex =
            Regex(
                """^([ \t]*)(FOR[ \t]+カウンタ[ \t]*,[ \t]*0[ \t]*,[ \t]*纸堆最大值[ \t]*\r?\n""" +
                    """(?:[ \t]*(?:VARSET[ \t]+RESULT|;[^\r\n]*)[ \t]*\r?\n)*""" +
                    """[ \t]*SIF[ \t]+GETVAR\(@"%([^%"]+)%_(手卡|墓地|除外|额外卡组|卡组):カウンタ"\)[ \t]*==[ \t]*-1[ \t]*\r?\n""" +
                    """[ \t]*CONTINUE[ \t]*\r?\n""" +
                    """(?:(?![ \t]*FOR\b)[\s\S])*?""" +
                    """^[ \t]*NEXT[ \t]*(?:\r?\n|$))""",
                RegexOption.MULTILINE,
            )
        var idx = 0
        return loopRegex.replace(text) { mr ->
            idx++
            val indent = mr.groupValues[1]
            val fullLoop = mr.groupValues[2]
            val sideVar = mr.groupValues[3]
            val zoneName = mr.groupValues[4]
            val openGuard = insBlock("${prefixId}_ZOPEN_$idx", "IF MISTBELL_ZONE_LIMIT($sideVar, \"$zoneName\") > 0", indent, sep)
            val closeGuard = insBlock("${prefixId}_ZCLOSE_$idx", "ENDIF", indent, sep)
            openGuard + indent + fullLoop.trimEnd('\r', '\n') + sep + closeGuard
        }
    }

    /**
     * 生成独立共享 ERB 辅助文件 `MISTBELL_OCG_DUEL_FAST.ERB`（UTF-8 with BOM）：
     * - 零 `GETVAR` 区域直接取值与精确计数（兼容 7 槽 EMZ、空洞与 `使用不可区域 = 999998`）
     * - 极速盘面单趟扫描与 `@DUEL|...` 发射器（合并手卡/墓地启动计算与列表组装，零重复 `CARDCAN_`）
     * - `@DUEL|INSPECT` / `@DUEL|CHAIN_*` / `@DUEL|SUMMON` 协议发射器
     */
    fun buildHelperErbText(): String = "\uFEFF" + HELPER_ERB_SOURCE

    private const val HELPER_ERB_SOURCE = """;MISTBELL_OCG_HELPER_V11
;====================================================================
; Mistbell Native Master Duel 公共极速辅助脚本（独立文件，幂等覆盖，兼容 7 槽 EMZ）
;====================================================================

;--------------------------------------------------------------------
; 1. 零 GETVAR 区域读取与精确上限（100% 兼容 7 槽 EMZ、空洞数组与 使用不可区域）
;    注意：
;    - 场上（0..6 共 7 格）/ 魔陷（0..4 共 5 格）固定返回 -1（绝不早退漏扫）
;    - 手卡 / 墓地 / 除外 / 卡组 / 额外卡组 返回非 -1 的精确张数，
;      循环中遇 -1 CONTINUE，非 -1 时 SEEN += 1，满张数立即 BREAK，
;      既能在紧凑区 10~40 步结束，又能在有空洞时 100% 不漏任何一张卡！
;--------------------------------------------------------------------
@MISTBELL_EX_COUNT(ARGS_SIDE)
#FUNCTION
#DIMS ARGS_SIDE
IF ARGS_SIDE == "自己"
	RETURNF 纸堆最大值 - MATCH(自己_额外卡组, -1)
ELSE
	RETURNF 纸堆最大值 - MATCH(对方_额外卡组, -1)
ENDIF

@MISTBELL_DECK_COUNT(ARGS_SIDE)
#FUNCTION
#DIMS ARGS_SIDE
IF ARGS_SIDE == "自己"
	RETURNF 纸堆最大值 - MATCH(自己_卡组, -1)
ELSE
	RETURNF 纸堆最大值 - MATCH(对方_卡组, -1)
ENDIF

@MISTBELL_ZONE_LIMIT(ARGS_SIDE, ARGS_ZONE)
#FUNCTION
#DIMS ARGS_SIDE
#DIMS ARGS_ZONE
SELECTCASE ARGS_ZONE
	CASE "场上", "魔陷"
		RETURNF -1
	CASE "手卡"
		RETURNF 手卡数(ARGS_SIDE)
	CASE "墓地"
		RETURNF 墓地数(ARGS_SIDE)
	CASE "除外"
		RETURNF 除外数(ARGS_SIDE)
	CASE "卡组"
		RETURNF MISTBELL_DECK_COUNT(ARGS_SIDE)
	CASE "额外卡组"
		RETURNF MISTBELL_EX_COUNT(ARGS_SIDE)
ENDSELECT
RETURNF -1

@MISTBELL_ZONE_LIMIT_CASE(ARGS_SIDE, ARG_CASE)
#FUNCTION
#DIMS ARGS_SIDE
#DIM ARG_CASE
SELECTCASE ARG_CASE
	CASE 1, 2
		; 场上(7格) / 魔陷(5格) 永不早退（彻底避免 使用不可区域 与 当前魔陷 陷阱）
		RETURNF -1
	CASE 3
		RETURNF 手卡数(ARGS_SIDE)
	CASE 4
		RETURNF 墓地数(ARGS_SIDE)
	CASE 5
		RETURNF 除外数(ARGS_SIDE)
	CASE 6
		RETURNF MISTBELL_EX_COUNT(ARGS_SIDE)
ENDSELECT
RETURNF -1

@MISTBELL_FAST_GET_CARD(ARGS_SIDE, ARGS_ZONE, ARG_IDX)
#FUNCTION
#DIMS ARGS_SIDE
#DIMS ARGS_ZONE
#DIM ARG_IDX
IF ARGS_SIDE == "自己"
	SELECTCASE ARGS_ZONE
		CASE "场上"
			RETURNF 自己_场上:ARG_IDX
		CASE "魔陷"
			RETURNF 自己_魔陷:ARG_IDX
		CASE "手卡"
			RETURNF 自己_手卡:ARG_IDX
		CASE "墓地"
			RETURNF 自己_墓地:ARG_IDX
		CASE "除外"
			RETURNF 自己_除外:ARG_IDX
		CASE "卡组"
			RETURNF 自己_卡组:ARG_IDX
		CASE "额外卡组"
			RETURNF 自己_额外卡组:ARG_IDX
	ENDSELECT
ELSE
	SELECTCASE ARGS_ZONE
		CASE "场上"
			RETURNF 对方_场上:ARG_IDX
		CASE "魔陷"
			RETURNF 对方_魔陷:ARG_IDX
		CASE "手卡"
			RETURNF 对方_手卡:ARG_IDX
		CASE "墓地"
			RETURNF 对方_墓地:ARG_IDX
		CASE "除外"
			RETURNF 对方_除外:ARG_IDX
		CASE "卡组"
			RETURNF 对方_卡组:ARG_IDX
		CASE "额外卡组"
			RETURNF 对方_额外卡组:ARG_IDX
	ENDSELECT
ENDIF
RETURNF -1

;--------------------------------------------------------------------
; 2. 卡片详情协议发射器（97.デュエルUI関連（カード）.ERB 调用）
;--------------------------------------------------------------------
@MISTBELL_DUEL_EMIT_INSPECT(ARGS_KIND, ARG_CARD_ID, ARG_ART_RAW, ARG_SKIP, ARGS_OWNER, ARGS_ZONE, ARG_SLOT)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_KIND
#DIM ARG_CARD_ID
#DIM ARG_ART_RAW
#DIM ARG_SKIP
#DIMS ARGS_OWNER
#DIMS ARGS_ZONE
#DIM ARG_SLOT
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_FORCE_BASE
SIF ARG_SKIP >= 1
	RETURN 0
L_ART = ARG_CARD_ID
L_FORCE_BASE = 0
SIF ARG_ART_RAW >= 100000000 && ARG_ART_RAW < 200000000
	L_FORCE_BASE = 1
VARSET RESULT
TRYCALLFORM CARD_{ARG_CARD_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
IF ARG_ART_RAW >= 200000000
	L_ART = ARG_ART_RAW
ELSEIF ARG_ART_RAW > 0 && ARG_ART_RAW < 100000000 && ARG_ART_RAW != ARG_CARD_ID
	L_ART = ARG_ART_RAW
ENDIF
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF L_FORCE_BASE == 0 && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF
PRINTFORML @DUEL|INSPECT|%ARGS_KIND%|{ARG_CARD_ID}|{L_ART}|{L_ALT}|%ARGS_OWNER%|%ARGS_ZONE%|{ARG_SLOT}
RETURN 0

;--------------------------------------------------------------------
; 3. Master Duel 极速直通盘面 V11（支持 5 主怪兽区 + 2 真共享 EX 怪兽区）
;    - 仅在 ARG_MODE == 1 且未进入/已退出决斗时跳过（绝不在 BINPUT 路径早退死锁）
;    - 合并手卡/墓地启动检测与当前页 PILE 组装，零重复 CARDCAN_
;    - 全部直读数组，彻底消灭 ~320 次 GETVAR 反射
;    - 补回委托决斗消息 IRAI_DUEL_MESSAGE 与待机台词 DUEL_MESSAGE
;--------------------------------------------------------------------
@MISTBELL_DUEL_FAST_BOARD(ARG_MODE, ARG_TAB, ARG_OFFSET, ARG_FORCE = 0)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_MODE
#DIM ARG_TAB
#DIM ARG_OFFSET
#DIM ARG_FORCE
#DIM DYNAMIC L_I
#DIM DYNAMIC L_SEEN
#DIM DYNAMIC L_LIMIT
#DIM DYNAMIC L_SELF_EX
#DIM DYNAMIC L_OPP_EX
#DIM DYNAMIC L_SELF_HAND
#DIM DYNAMIC L_SELF_GY
#DIM DYNAMIC L_EX_ACT
#DIM DYNAMIC L_GY_ACT
#DIM DYNAMIC L_HAND_ACT
#DIM DYNAMIC L_OPP_NO
#DIM DYNAMIC L_OPP_ALT
#DIM DYNAMIC L_RIDE
#DIM DYNAMIC L_BOOST_OK
#DIM DYNAMIC L_IS_SELF_TURN
#DIM DYNAMIC L_PILE_TOTAL
#DIM DYNAMIC L_SHOWN
#DIM DYNAMIC L_VALID_IDX
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_ATTR
#DIM DYNAMIC L_LV
#DIM DYNAMIC L_ATK
#DIM DYNAMIC L_DEF
#DIM DYNAMIC L_CAN_ACT
#DIM DYNAMIC L_CAN_SUM
#DIM DYNAMIC L_CAN_MAX
#DIM DYNAMIC L_REV
#DIM DYNAMIC L_MZ_MAX_S
#DIM DYNAMIC L_MZ_MAX_O
#DIM DYNAMIC L_PILE_BTNS, 20
#DIMS DYNAMIC L_PILE_LINES, 20
#DIMS DYNAMIC L_PHASE
#DIMS DYNAMIC L_SELF_NAME
#DIMS DYNAMIC L_OPP_NAME
#DIMS DYNAMIC L_NAME

; P1 修复：仅展示帧（ARG_MODE == 1）才允许在非决斗态/T0 早退，绝不影响 BINPUT 交互帧
SIF ARG_MODE == 1 && ARG_FORCE == 0 && (决斗模式 == 0 || 回合数 <= 0)
	RETURN 0

L_IS_SELF_TURN = 0
SIF 回合玩家 == "自己"
	L_IS_SELF_TURN = 1

IF 主要阶段２ == 1
	L_PHASE = M2
ELSEIF 主要阶段 == 1
	L_PHASE = M1
ELSEIF 战斗阶段 == 1
	L_PHASE = BP
ELSEIF 准备阶段 == 1
	L_PHASE = SP
ELSEIF 抽卡阶段 == 1
	L_PHASE = DP
ELSEIF 结束阶段 == 1
	L_PHASE = EP
ELSE
	L_PHASE = M1
ENDIF

L_SELF_EX = MISTBELL_EX_COUNT("自己")
L_OPP_EX = MISTBELL_EX_COUNT("对方")
L_SELF_HAND = 手卡数("自己")
L_SELF_GY = 墓地数("自己")

L_SELF_NAME = %CALLNAME:MASTER%
IF OPPOSER >= 0 && OPPOSER < CHARANUM
	L_OPP_NO = NO:OPPOSER
	L_OPP_ALT = CFLAG:OPPOSER:ALT绘
	L_OPP_NAME = %CALLNAME:OPPOSER%
ELSE
	L_OPP_NO = -1
	L_OPP_ALT = 0
	IF OPPOSER名 != ""
		L_OPP_NAME = %OPPOSER名%
	ELSE
		L_OPP_NAME = OPPOSER
	ENDIF
ENDIF

L_RIDE = 0
SIF 特殊决斗种类 == 骑乘D
	L_RIDE = 1
L_BOOST_OK = 0
IF L_RIDE == 1 && ARG_MODE == 0
	VARSET RESULT
	TRYCALLFORM CARDCAN_{自己_推进器}("自己", 推进器启动, "")
	SIF RESULT == 1
		L_BOOST_OK = 1
ENDIF

; ---- 合并扫描：额外可启动 + 手卡/墓地可启动 + 当前页 PILE 缓冲 ----
L_EX_ACT = 0
L_GY_ACT = 0
L_HAND_ACT = 0
L_SHOWN = 0

IF ARG_MODE == 0 && L_SELF_EX > 0
	L_SEEN = 0
	FOR L_I, 0, 纸堆最大值
		L_ID = 自己_额外卡组:L_I
		SIF L_ID == -1
			CONTINUE
		L_SEEN += 1
		IF L_ID > 0
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_ID}("自己", 额外卡组启动, "额外卡组", L_I)
			IF RESULT == 1
				L_EX_ACT = 1
				BREAK
			ENDIF
			IF L_IS_SELF_TURN == 1 && 战斗阶段 == 0
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("种类")
				IF GROUPMATCH(RESULT, 同调, 超量, 连接, 超次元)
					IF RESULT == 超次元
						TRYCALLFORM CARD_{L_ID}("分割")
						SIF GROUPMATCH(RESULT, 仪式)
							GOTO MISTBELL_EX_NEXT
					ENDIF
					CALLFORM RESETCONDITION
					VARSET RESULT
					TRYCALLFORM CARDSUMMON_{L_ID}("自己", L_I, 1)
					IF RESULT == 1
						L_EX_ACT = 1
						BREAK
					ENDIF
				ENDIF
			ENDIF
		ENDIF
		${'$'}MISTBELL_EX_NEXT
		SIF L_SEEN >= L_SELF_EX
			BREAK
	NEXT
ENDIF

IF ARG_MODE != 1
	; 1) 扫描当前 Tab（同时生成 20 张可见 PILE 行 + 算出本 Tab 的可启动标志，零重复 CARDCAN_）
	IF ARG_TAB == 1
		L_LIMIT = L_SELF_GY
	ELSE
		L_LIMIT = L_SELF_HAND
	ENDIF
	IF L_LIMIT > 0
		L_SEEN = 0
		L_VALID_IDX = 0
		FOR L_I, 0, 纸堆最大值
			IF ARG_TAB == 1
				L_ID = 自己_墓地:L_I
			ELSE
				L_ID = 自己_手卡:L_I
			ENDIF
			SIF L_ID == -1
				CONTINUE
			L_SEEN += 1
			IF L_ID > 0
				L_CAN_ACT = 0
				IF ARG_MODE == 0
					; 页外卡仅在尚未发现可启动卡时做一次轻量检测
					IF L_VALID_IDX < ARG_OFFSET || L_SHOWN >= 20
						IF (ARG_TAB == 1 && L_GY_ACT == 0) || (ARG_TAB != 1 && L_HAND_ACT == 0)
							IF ARG_TAB == 1
								VARSET RESULT
								TRYCALLFORM CARDCAN_{L_ID}("自己", 墓地启动, "墓地", L_I)
								SIF RESULT == 1
									L_GY_ACT = 1
								IF L_GY_ACT == 0 && 主要阶段 == 1 && L_IS_SELF_TURN == 1
									VARSET RESULT
									TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "墓地", L_I)
									SIF RESULT == 1
										L_GY_ACT = 1
								ENDIF
							ELSE
								VARSET RESULT
								TRYCALLFORM CARDCAN_{L_ID}("自己", 手卡启动, "手卡", L_I)
								SIF RESULT == 1
									L_HAND_ACT = 1
								IF L_HAND_ACT == 0 && 主要阶段 == 1 && L_IS_SELF_TURN == 1
									VARSET RESULT
									TRYCALLFORM CARDCAN_{L_ID}("自己", P设置效果, "手卡", L_I)
									SIF RESULT == 1
										L_HAND_ACT = 1
									IF L_HAND_ACT == 0
										VARSET RESULT
										TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "手卡", L_I)
										SIF RESULT == 1
											L_HAND_ACT = 1
									ENDIF
								ENDIF
							ENDIF
						ENDIF
						L_VALID_IDX += 1
						IF L_SHOWN >= 20 && ((ARG_TAB == 1 && L_GY_ACT == 1) || (ARG_TAB != 1 && L_HAND_ACT == 1))
							BREAK
						ENDIF
						GOTO MISTBELL_PILE_NEXT
					ENDIF
				ELSEIF L_VALID_IDX < ARG_OFFSET
					L_VALID_IDX += 1
					GOTO MISTBELL_PILE_NEXT
				ELSEIF L_SHOWN >= 20
					BREAK
				ENDIF

				; 当前页内卡片：一次算齐全部字段与可启动状态
				L_VALID_IDX += 1
				L_CAN_SUM = 0
				L_CAN_MAX = 0
				L_REV = 0
				IF ARG_MODE == 0
					IF ARG_TAB == 1
						VARSET RESULT
						TRYCALLFORM CARDCAN_{L_ID}("自己", 墓地启动, "墓地", L_I)
						SIF RESULT == 1
							L_CAN_ACT = 1
						IF L_CAN_ACT == 0 && 主要阶段 == 1 && L_IS_SELF_TURN == 1
							VARSET RESULT
							TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "墓地", L_I)
							SIF RESULT == 1
								L_CAN_ACT = 1
						ENDIF
						SIF L_CAN_ACT == 1
							L_GY_ACT = 1
					ELSE
						SIF 自己_手_公开:L_I >= 1
							L_REV = 1
						IF L_IS_SELF_TURN == 1 && 主要阶段 == 1
							VARSET RESULT
							CALL CARD_NS_CHECK_OK("自己", L_I)
							SIF RESULT != 0
								L_CAN_SUM = 1
							VARSET RESULT
							TRYCALLFORM CARD_{L_ID}("极限")
							IF RESULT >= 1
								VARSET RESULT
								TRYCALLFORM CARDSUMMON_{L_ID}("自己", L_I, 1)
								SIF RESULT == 1
									L_CAN_MAX = 1
							ENDIF
						ENDIF
						VARSET RESULT
						TRYCALLFORM CARDCAN_{L_ID}("自己", 手卡启动, "手卡", L_I)
						SIF RESULT == 1
							L_CAN_ACT = 1
						IF L_CAN_ACT == 0 && 主要阶段 == 1 && L_IS_SELF_TURN == 1
							VARSET RESULT
							TRYCALLFORM CARDCAN_{L_ID}("自己", P设置效果, "手卡", L_I)
							SIF RESULT == 1
								L_CAN_ACT = 1
							IF L_CAN_ACT == 0
								VARSET RESULT
								TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "手卡", L_I)
								SIF RESULT == 1
									L_CAN_ACT = 1
							ENDIF
						ENDIF
						SIF L_CAN_ACT == 1
							L_HAND_ACT = 1
					ENDIF
				ENDIF

				L_ART = L_ID
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("画像参照")
				SIF RESULT >= 1
					L_ART = RESULT
				L_ALT = 0
				IF L_ART >= 100000000
					L_ALT = L_ART / 100000000
					L_ART -= L_ALT * 100000000
				ELSEIF INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
					L_ALT = 卡片画像切り替え:L_ART + 1
				ENDIF

				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("种类")
				L_KIND = RESULT
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("分割")
				L_SPLIT = RESULT
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("属性")
				L_ATTR = RESULT
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("等级")
				L_LV = RESULT
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("攻击力")
				L_ATK = RESULT
				VARSET RESULT
				TRYCALLFORM CARD_{L_ID}("守备力")
				L_DEF = RESULT

				VARSET RESULTS
				TRYCALLFORM CARDNAME_{L_ID}("简称")
				L_NAME = %RESULTS%
				IF L_NAME == ""
					TRYCALLFORM CARDNAME_{L_ID}("名称")
					L_NAME = %RESULTS%
				ENDIF

				L_PILE_BTNS:L_SHOWN = L_I
				L_PILE_LINES:L_SHOWN '= @"@DUEL|PILE|{L_I}|{L_ID}|{L_ART}|{L_ALT}|{L_KIND}|{L_SPLIT}|{L_ATTR}|{L_LV}|{L_ATK}|{L_DEF}|{L_CAN_ACT}|{L_CAN_SUM}|{L_CAN_MAX}|{L_REV}|%L_NAME%"
				L_SHOWN += 1
			ENDIF
			${'$'}MISTBELL_PILE_NEXT
			SIF L_SEEN >= L_LIMIT
				BREAK
		NEXT
	ENDIF

	; 2) 扫描另一个未展开 Tab 的可启动红点（仅扫描到第 1 张可启动即 BREAK）
	IF ARG_MODE == 0
		IF ARG_TAB == 0 && L_SELF_GY > 0
			L_SEEN = 0
			FOR L_I, 0, 纸堆最大值
				L_ID = 自己_墓地:L_I
				SIF L_ID == -1
					CONTINUE
				L_SEEN += 1
				IF L_ID > 0
					VARSET RESULT
					TRYCALLFORM CARDCAN_{L_ID}("自己", 墓地启动, "墓地", L_I)
					IF RESULT == 1
						L_GY_ACT = 1
						BREAK
					ENDIF
					IF 主要阶段 == 1 && L_IS_SELF_TURN == 1
						VARSET RESULT
						TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "墓地", L_I)
						IF RESULT == 1
							L_GY_ACT = 1
							BREAK
						ENDIF
					ENDIF
				ENDIF
				SIF L_SEEN >= L_SELF_GY
					BREAK
			NEXT
		ELSEIF ARG_TAB == 1 && L_SELF_HAND > 0
			L_SEEN = 0
			FOR L_I, 0, 纸堆最大值
				L_ID = 自己_手卡:L_I
				SIF L_ID == -1
					CONTINUE
				L_SEEN += 1
				IF L_ID > 0
					VARSET RESULT
					TRYCALLFORM CARDCAN_{L_ID}("自己", 手卡启动, "手卡", L_I)
					IF RESULT == 1
						L_HAND_ACT = 1
						BREAK
					ENDIF
					IF 主要阶段 == 1 && L_IS_SELF_TURN == 1
						VARSET RESULT
						TRYCALLFORM CARDCAN_{L_ID}("自己", P设置效果, "手卡", L_I)
						IF RESULT == 1
							L_HAND_ACT = 1
							BREAK
						ENDIF
						VARSET RESULT
						TRYCALLFORM CARDCAN_{L_ID}("自己", 效果特殊召唤, "手卡", L_I)
						IF RESULT == 1
							L_HAND_ACT = 1
							BREAK
						ENDIF
					ENDIF
				ENDIF
				SIF L_SEEN >= L_SELF_HAND
					BREAK
			NEXT
		ENDIF
	ENDIF
ENDIF

; ---- 输出完整协议帧 ----
PRINTFORML @DUEL|BEGIN|{回合数}|{L_IS_SELF_TURN}|%L_PHASE%|{ARG_MODE}|{ARG_TAB}|{ARG_OFFSET}|{L_EX_ACT}|{L_GY_ACT}|{L_HAND_ACT}|{选项_连锁}|{选项_略表示}|{L_RIDE}|{L_BOOST_OK}|{Debug指令}|{ERA启动}
IF ARG_MODE == 1
	PRINTFORML @DUEL|PLAYER|S|{基本分_自己}|{MISTBELL_DECK_COUNT("自己")}|{L_SELF_HAND}|{L_SELF_GY}|{除外数("自己")}|{L_SELF_EX}|0|{CFLAG:MASTER:设置头像}|{CFLAG:MASTER:自定义脸}|0|{自己_倒计时}|{自己_薬Ｃ}|{自己_恶Ｃ}|{自己_ＨＶＣ}|{自己_SpＣ}|%L_SELF_NAME%
	PRINTFORML @DUEL|PLAYER|O|{基本分_对方}|{MISTBELL_DECK_COUNT("对方")}|{手卡数("对方")}|{墓地数("对方")}|{除外数("对方")}|{L_OPP_EX}|{L_OPP_NO}|0|0|{L_OPP_ALT}|{对方_倒计时}|{对方_薬Ｃ}|{对方_恶Ｃ}|{对方_ＨＶＣ}|{对方_SpＣ}|%L_OPP_NAME%
ELSE
	PRINTBUTTON @"@DUEL|PLAYER|S|{基本分_自己}|{MISTBELL_DECK_COUNT("自己")}|{L_SELF_HAND}|{L_SELF_GY}|{除外数("自己")}|{L_SELF_EX}|0|{CFLAG:MASTER:设置头像}|{CFLAG:MASTER:自定义脸}|0|{自己_倒计时}|{自己_薬Ｃ}|{自己_恶Ｃ}|{自己_ＨＶＣ}|{自己_SpＣ}|%L_SELF_NAME%", 1101
	PRINTL
	PRINTBUTTON @"@DUEL|PLAYER|O|{基本分_对方}|{MISTBELL_DECK_COUNT("对方")}|{手卡数("对方")}|{墓地数("对方")}|{除外数("对方")}|{L_OPP_EX}|{L_OPP_NO}|0|0|{L_OPP_ALT}|{对方_倒计时}|{对方_薬Ｃ}|{对方_恶Ｃ}|{对方_ＨＶＣ}|{对方_SpＣ}|%L_OPP_NAME%", 1100
	PRINTL
ENDIF
SIF 自己_场地名 != ""
	PRINTFORML @DUEL|FIELD|S|%自己_场地名%
SIF 对方_场地名 != ""
	PRINTFORML @DUEL|FIELD|O|%对方_场地名%

; EMZ 8 槽数组发射 0..6（5 主区 + 2 共享 EX 区）；若未扩容为 8 则自动回退 0..4 永不越界
L_MZ_MAX_S = MIN(VARSIZE("自己_场上") - 1, 7)
L_MZ_MAX_O = MIN(VARSIZE("对方_场上") - 1, 7)
FOR L_I, 0, L_MZ_MAX_S
	SIF 自己_场上:L_I != -1
		CALL MISTBELL_DUEL_FAST_MONSTER_SELF(L_I, ARG_MODE)
NEXT
FOR L_I, 0, L_MZ_MAX_O
	SIF 对方_场上:L_I != -1
		CALL MISTBELL_DUEL_FAST_MONSTER_OPP(L_I, ARG_MODE)
NEXT
FOR L_I, 0, 5
	SIF 自己_魔陷:L_I != -1
		CALL MISTBELL_DUEL_FAST_ST_SELF(L_I, ARG_MODE)
NEXT
FOR L_I, 0, 5
	SIF 对方_魔陷:L_I != -1
		CALL MISTBELL_DUEL_FAST_ST_OPP(L_I, ARG_MODE)
NEXT

IF ARG_MODE != 1
	FOR L_I, 0, L_SHOWN
		PRINTBUTTON L_PILE_LINES:L_I, L_PILE_BTNS:L_I
		PRINTL
	NEXT
	IF ARG_TAB == 1
		L_PILE_TOTAL = L_SELF_GY
	ELSE
		L_PILE_TOTAL = L_SELF_HAND
	ENDIF
	CALL MISTBELL_DUEL_REGISTER_BTNS(ARG_MODE, L_IS_SELF_TURN, L_RIDE, L_PILE_TOTAL, ARG_OFFSET)
ENDIF
PRINTL @DUEL|END

; P1 修复：补回原版委托决斗提示与角色待机台词（放在 @DUEL|END 之后，自动入最近日志栏且不干扰协议）
IF ARG_MODE == 0
	IF G_イベ启动 >= 1
		VARSET RESULT
		TRYCALLFORM IRAI_DUEL_MESSAGE_{G_イベ启动}(1)
		IF RESULT == 1
			TRYCALLFORM IRAI_DUEL_MESSAGE_{G_イベ启动}
		ELSEIF 选项_决斗中待机消息 == 1
			TRYCALLFORM DUEL_MESSAGE("自己")
		ENDIF
	ELSEIF 选项_决斗中待机消息 == 1
		TRYCALLFORM DUEL_MESSAGE("自己")
	ENDIF
ENDIF
RETURN 0

@MISTBELL_DUEL_REGISTER_BTNS(ARG_MODE, ARG_IS_SELF, ARG_RIDE, ARG_PILE_TOTAL, ARG_OFFSET)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_MODE
#DIM ARG_IS_SELF
#DIM ARG_RIDE
#DIM ARG_PILE_TOTAL
#DIM ARG_OFFSET

PRINTBUTTON "@DUEL|BTN|8081|手卡", 8081
PRINTBUTTON "@DUEL|BTN|8082|墓地", 8082
SIF ARG_OFFSET > 0
	PRINTBUTTON "@DUEL|BTN|8080|上一页", 8080
SIF ARG_OFFSET + 20 < ARG_PILE_TOTAL
	PRINTBUTTON "@DUEL|BTN|9090|下一页", 9090
PRINTBUTTON "@DUEL|BTN|800|查看额外卡组", 800
PRINTBUTTON "@DUEL|BTN|801|确认墓地除外", 801
PRINTBUTTON "@DUEL|BTN|802|敌墓地除外确认", 802
PRINTBUTTON "@DUEL|BTN|803|召唤限制确认", 803
PRINTBUTTON "@DUEL|BTN|804|持续效果确认", 804
PRINTBUTTON "@DUEL|BTN|810|简称表示", 810
PRINTBUTTON "@DUEL|BTN|811|卡效发动", 811
PRINTBUTTON "@DUEL|BTN|812|决斗者辞典", 812
PRINTBUTTON "@DUEL|BTN|8888|Debug", 8888
IF ARG_RIDE == 1
	PRINTBUTTON "@DUEL|BTN|555|己方机体", 555
	PRINTBUTTON "@DUEL|BTN|556|对方机体", 556
ENDIF
VARSET RESULT
TRYCALLFORM DUELDECK_MOVE_{设置_卡组选择}("存在确认")
SIF RESULT == 1
	PRINTBUTTON "@DUEL|BTN|815|备忘确认", 815
PRINTL

IF ARG_MODE == 0
	IF ARG_IS_SELF == 1
		VARSET RESULT
		TRYCALLFORM IRAI_DUEL_CONDVIC_{G_イベ启动}
		IF G_イベ启动 >= 1 && RESULT == 1
			PRINTBUTTON "@DUEL|BTN|9013|胜利条件达成", 9013
		ELSEIF (主要阶段 == 1 && 回合数 == 1) || 主要阶段２ == 1
			PRINTBUTTON "@DUEL|BTN|1000|回合结束", 1000
		ELSEIF 主要阶段 == 1 && 主要阶段２ != 1
			PRINTBUTTON "@DUEL|BTN|900|战斗开始", 900
			PRINTBUTTON "@DUEL|BTN|1000|回合结束", 1000
		ELSEIF 战斗阶段 == 1
			PRINTBUTTON "@DUEL|BTN|950|主阶段2开始", 950
			PRINTBUTTON "@DUEL|BTN|1000|回合结束", 1000
		ENDIF
	ELSE
		IF 对方回合结束 == 1 || ERA启动 >= 2
			PRINTBUTTON "@DUEL|BTN|1000|没有行动:进入回合结束", 1000
		ELSEIF 主要阶段２移行 == 1
			PRINTBUTTON "@DUEL|BTN|950|没有行动:主阶2开始", 950
		ELSEIF 进战斗阶段 == 1
			PRINTBUTTON "@DUEL|BTN|900|没有行动:战斗阶段开始", 900
		ELSE
			PRINTBUTTON "@DUEL|BTN|700|继续对方的回合", 700
		ENDIF
	ENDIF
	IF ERA启动 >= 2
		PRINTBUTTON "@DUEL|BTN|9013|结束决斗", 9013
	ELSE
		PRINTBUTTON "@DUEL|BTN|999|认输", 999
	ENDIF
ELSE
	PRINTBUTTON "@DUEL|BTN|9999|确认结束", 9999
ENDIF
PRINTL

IF ERA启动 == 3
	PRINTBUTTON "@DUEL|BTN|9001|检索/回收", 9001
	PRINTBUTTON "@DUEL|BTN|9004|墓地丢弃", 9004
	PRINTBUTTON "@DUEL|BTN|9005|对方墓地丢弃", 9005
	PRINTBUTTON "@DUEL|BTN|9007|怪兽召唤", 9007
	PRINTBUTTON "@DUEL|BTN|9008|对方怪兽召唤", 9008
	PRINTBUTTON "@DUEL|BTN|9020|拷问对象召唤", 9020
	PRINTL
ENDIF
IF Debug指令 == 1 && ARG_MODE == 0
	PRINTBUTTON "@DUEL|BTN|9000|抽卡", 9000
	PRINTBUTTON "@DUEL|BTN|9001|检索", 9001
	PRINTBUTTON "@DUEL|BTN|9002|对方检索", 9002
	PRINTBUTTON "@DUEL|BTN|9051|卡组回收", 9051
	PRINTBUTTON "@DUEL|BTN|9052|对方卡组回收", 9052
	PRINTBUTTON "@DUEL|BTN|9003|确认卡组", 9003
	PRINTBUTTON "@DUEL|BTN|9004|送墓", 9004
	PRINTBUTTON "@DUEL|BTN|9005|对方送墓", 9005
	PRINTBUTTON "@DUEL|BTN|9006|重置决斗", 9006
	PRINTBUTTON "@DUEL|BTN|9007|怪兽召唤", 9007
	PRINTBUTTON "@DUEL|BTN|9008|对方召唤", 9008
	PRINTBUTTON "@DUEL|BTN|9009|情景预设", 9009
	PRINTBUTTON "@DUEL|BTN|9010|自由TEST", 9010
	PRINTBUTTON "@DUEL|BTN|9011|重置LP", 9011
	PRINTBUTTON "@DUEL|BTN|9012|洗牌", 9012
	PRINTBUTTON "@DUEL|BTN|9013|自动胜利", 9013
	PRINTBUTTON "@DUEL|BTN|1000|强制回合结束", 1000
	PRINTL
ENDIF
RETURN 0

; ---- 零 GETVAR：己方怪兽区（支持 0..4 主区 + 5..6 共享 EX 区）----
@MISTBELL_DUEL_FAST_MONSTER_SELF(ARG_SLOT, ARG_MODE)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_SLOT
#DIM ARG_MODE
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_BTN
#DIM DYNAMIC L_POS
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_EX_IMG
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_BASE_ATK
#DIM DYNAMIC L_BASE_DEF
#DIM DYNAMIC L_TUNER
#DIM DYNAMIC L_XYZ
#DIM DYNAMIC L_NEG
#DIM DYNAMIC L_NOACT
#DIM DYNAMIC L_BERSERK
#DIM DYNAMIC L_TOUCH
#DIM DYNAMIC L_CAN_ACT
#DIM DYNAMIC L_CAN_ATK
#DIM DYNAMIC L_ATK_LEFT
#DIM DYNAMIC L_MAXP
#DIM DYNAMIC L_RENAMED
#DIMS DYNAMIC L_NAME

L_ID = 自己_场上:ARG_SLOT
SIF L_ID != 使用不可区域 && L_ID <= 0
	RETURN 0
IF L_ID == 使用不可区域
	PRINTFORML @DUEL|MZ|S|{ARG_SLOT}|-999|0|0|0|0|1|0|0|0|0|0|0|0|0|0|-1|0|0|0|0|0|0|0|0|0|0|0|0|使用不可
	RETURN 0
ENDIF

L_BTN = 2000 + ARG_SLOT
L_POS = 自己_MZ_表:ARG_SLOT
L_EX_IMG = 自己_MZ_画像:ARG_SLOT
L_ART = L_ID
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
SIF L_EX_IMG >= 1
	L_ART = L_EX_IMG
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF 自己_MZ_所有:ARG_SLOT != 2 && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF

VARSET RESULT
TRYCALLFORM CARD_{L_ID}("种类")
L_KIND = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("分割")
L_SPLIT = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("攻击力")
L_BASE_ATK = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("守备力")
L_BASE_DEF = RESULT

L_TUNER = 0
SIF 自己_MZ_Ｔ:ARG_SLOT >= 1
	L_TUNER = 1
L_XYZ = 自己_MZ_Ｘ:ARG_SLOT
SIF L_XYZ >= 0
	L_XYZ += 1
L_NEG = 0
SIF 自己_MZ_无效:ARG_SLOT >= 1
	L_NEG = 1
L_NOACT = 0
SIF 自己_MZ_发无:ARG_SLOT >= 1
	L_NOACT = 1
L_BERSERK = 0
SIF 自己_MZ_战狂:ARG_SLOT >= 1
	L_BERSERK = 1
L_TOUCH = 0
SIF 自己_MZ_接可:ARG_SLOT >= 1 && 自己_MZ_性:ARG_SLOT == 雌性
	L_TOUCH = 1
L_MAXP = 0
SIF 自己_MZ_MAX成立:ARG_SLOT >= 1
	L_MAXP = 1

L_CAN_ACT = 0
L_CAN_ATK = 0
L_ATK_LEFT = 0
IF ARG_MODE == 0
	IF L_POS != 3
		VARSET RESULT
		TRYCALLFORM CARDCAN_{自己_MZ_ID:ARG_SLOT}("自己", 场上启动, "场上", ARG_SLOT)
		SIF RESULT == 1
			L_CAN_ACT = 1
	ENDIF
	IF 战斗阶段 == 1 && L_POS == 1
		VARSET RESULT
		CALL CARD_ATK_CHECK("自己", ARG_SLOT)
		IF RESULT == 0
			L_CAN_ATK = 1
			L_ATK_LEFT = 自己_MZ_战:ARG_SLOT + 自己_MZ_追战:ARG_SLOT
		ENDIF
	ENDIF
ENDIF

L_RENAMED = 0
L_NAME = %自己_MZ_改名:ARG_SLOT%
IF L_NAME != ""
	L_RENAMED = 1
ELSE
	VARSET RESULTS
	IF 自己_MZ_变化元ID:ARG_SLOT >= 1
		TRYCALLFORM CARDNAME_{自己_MZ_变化元ID:ARG_SLOT}("简称")
	ELSE
		TRYCALLFORM CARDNAME_{L_ID}("简称")
	ENDIF
	L_NAME = %RESULTS%
	IF L_NAME == ""
		TRYCALLFORM CARDNAME_{L_ID}("名称")
		L_NAME = %RESULTS%
	ENDIF
ENDIF

IF ARG_MODE == 1
	PRINTFORML @DUEL|MZ|S|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|0|{L_KIND}|{L_SPLIT}|{自己_MZ_属:ARG_SLOT}|{自己_MZ_星:ARG_SLOT}|{自己_MZ_攻:ARG_SLOT}|{自己_MZ_守:ARG_SLOT}|{L_BASE_ATK}|{L_BASE_DEF}|{L_TUNER}|{L_XYZ}|{自己_MZ_魔Ｃ:ARG_SLOT}|{自己_MZ_恶Ｃ:ARG_SLOT}|{自己_MZ_個Ｃ:ARG_SLOT}|{L_NEG}|{L_NOACT}|{L_BERSERK}|{L_TOUCH}|{L_CAN_ACT}|{L_CAN_ATK}|{L_ATK_LEFT}|{L_MAXP}|{L_RENAMED}|%L_NAME%
ELSE
	PRINTBUTTON @"@DUEL|MZ|S|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|0|{L_KIND}|{L_SPLIT}|{自己_MZ_属:ARG_SLOT}|{自己_MZ_星:ARG_SLOT}|{自己_MZ_攻:ARG_SLOT}|{自己_MZ_守:ARG_SLOT}|{L_BASE_ATK}|{L_BASE_DEF}|{L_TUNER}|{L_XYZ}|{自己_MZ_魔Ｃ:ARG_SLOT}|{自己_MZ_恶Ｃ:ARG_SLOT}|{自己_MZ_個Ｃ:ARG_SLOT}|{L_NEG}|{L_NOACT}|{L_BERSERK}|{L_TOUCH}|{L_CAN_ACT}|{L_CAN_ATK}|{L_ATK_LEFT}|{L_MAXP}|{L_RENAMED}|%L_NAME%", L_BTN
	PRINTL
ENDIF
RETURN 0

; ---- 零 GETVAR：对方怪兽区（支持 0..4 主区 + 5..6 共享 EX 区）----
@MISTBELL_DUEL_FAST_MONSTER_OPP(ARG_SLOT, ARG_MODE)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_SLOT
#DIM ARG_MODE
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_BTN
#DIM DYNAMIC L_POS
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_EX_IMG
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_BASE_ATK
#DIM DYNAMIC L_BASE_DEF
#DIM DYNAMIC L_TUNER
#DIM DYNAMIC L_XYZ
#DIM DYNAMIC L_NEG
#DIM DYNAMIC L_NOACT
#DIM DYNAMIC L_BERSERK
#DIM DYNAMIC L_TOUCH
#DIM DYNAMIC L_CAN_ATK
#DIM DYNAMIC L_ATK_LEFT
#DIM DYNAMIC L_MAXP
#DIM DYNAMIC L_RENAMED
#DIMS DYNAMIC L_NAME

L_ID = 对方_场上:ARG_SLOT
SIF L_ID != 使用不可区域 && L_ID <= 0
	RETURN 0
IF L_ID == 使用不可区域
	PRINTFORML @DUEL|MZ|O|{ARG_SLOT}|-999|0|0|0|0|1|0|0|0|0|0|0|0|0|0|-1|0|0|0|0|0|0|0|0|0|0|0|0|使用不可
	RETURN 0
ENDIF

L_BTN = 5000 + ARG_SLOT
L_POS = 对方_MZ_表:ARG_SLOT
IF L_POS == 3
	IF ARG_MODE == 1
		PRINTFORML @DUEL|MZ|O|{ARG_SLOT}|999990|999990|0|3|1|0|0|0|0|0|0|0|0|0|0|-1|0|0|0|0|0|0|0|0|0|0|0|0|UNKNOWN
	ELSE
		PRINTBUTTON @"@DUEL|MZ|O|{ARG_SLOT}|999990|999990|0|3|1|0|0|0|0|0|0|0|0|0|0|-1|0|0|0|0|0|0|0|0|0|0|0|0|UNKNOWN", L_BTN
		PRINTL
	ENDIF
	RETURN 0
ENDIF

L_EX_IMG = 对方_MZ_画像:ARG_SLOT
L_ART = L_ID
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
SIF L_EX_IMG >= 1
	L_ART = L_EX_IMG
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF 对方_MZ_所有:ARG_SLOT != 2 && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF

VARSET RESULT
TRYCALLFORM CARD_{L_ID}("种类")
L_KIND = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("分割")
L_SPLIT = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("攻击力")
L_BASE_ATK = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("守备力")
L_BASE_DEF = RESULT

L_TUNER = 0
SIF 对方_MZ_Ｔ:ARG_SLOT >= 1
	L_TUNER = 1
L_XYZ = 对方_MZ_Ｘ:ARG_SLOT
SIF L_XYZ >= 0
	L_XYZ += 1
L_NEG = 0
SIF 对方_MZ_无效:ARG_SLOT >= 1
	L_NEG = 1
L_NOACT = 0
SIF 对方_MZ_发无:ARG_SLOT >= 1
	L_NOACT = 1
L_BERSERK = 0
SIF 对方_MZ_战狂:ARG_SLOT >= 1
	L_BERSERK = 1
L_TOUCH = 0
SIF 对方_MZ_接可:ARG_SLOT >= 1 && 对方_MZ_性:ARG_SLOT == 雌性
	L_TOUCH = 1
L_MAXP = 0
SIF 对方_MZ_MAX成立:ARG_SLOT >= 1
	L_MAXP = 1

L_CAN_ATK = 0
L_ATK_LEFT = 0
IF ARG_MODE == 0 && 战斗阶段 == 1 && L_POS == 1 && 回合玩家 == "对方"
	VARSET RESULT
	CALL CARD_ATK_CHECK("对方", ARG_SLOT)
	IF RESULT == 0
		L_CAN_ATK = 1
		L_ATK_LEFT = 对方_MZ_战:ARG_SLOT + 对方_MZ_追战:ARG_SLOT
	ENDIF
ENDIF

L_RENAMED = 0
L_NAME = %对方_MZ_改名:ARG_SLOT%
IF L_NAME != ""
	L_RENAMED = 1
ELSE
	VARSET RESULTS
	IF 对方_MZ_变化元ID:ARG_SLOT >= 1
		TRYCALLFORM CARDNAME_{对方_MZ_变化元ID:ARG_SLOT}("简称")
	ELSE
		TRYCALLFORM CARDNAME_{L_ID}("简称")
	ENDIF
	L_NAME = %RESULTS%
	IF L_NAME == ""
		TRYCALLFORM CARDNAME_{L_ID}("名称")
		L_NAME = %RESULTS%
	ENDIF
ENDIF

IF ARG_MODE == 1
	PRINTFORML @DUEL|MZ|O|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|0|{L_KIND}|{L_SPLIT}|{对方_MZ_属:ARG_SLOT}|{对方_MZ_星:ARG_SLOT}|{对方_MZ_攻:ARG_SLOT}|{对方_MZ_守:ARG_SLOT}|{L_BASE_ATK}|{L_BASE_DEF}|{L_TUNER}|{L_XYZ}|{对方_MZ_魔Ｃ:ARG_SLOT}|{对方_MZ_恶Ｃ:ARG_SLOT}|{对方_MZ_個Ｃ:ARG_SLOT}|{L_NEG}|{L_NOACT}|{L_BERSERK}|{L_TOUCH}|0|{L_CAN_ATK}|{L_ATK_LEFT}|{L_MAXP}|{L_RENAMED}|%L_NAME%
ELSE
	PRINTBUTTON @"@DUEL|MZ|O|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|0|{L_KIND}|{L_SPLIT}|{对方_MZ_属:ARG_SLOT}|{对方_MZ_星:ARG_SLOT}|{对方_MZ_攻:ARG_SLOT}|{对方_MZ_守:ARG_SLOT}|{L_BASE_ATK}|{L_BASE_DEF}|{L_TUNER}|{L_XYZ}|{对方_MZ_魔Ｃ:ARG_SLOT}|{对方_MZ_恶Ｃ:ARG_SLOT}|{对方_MZ_個Ｃ:ARG_SLOT}|{L_NEG}|{L_NOACT}|{L_BERSERK}|{L_TOUCH}|0|{L_CAN_ATK}|{L_ATK_LEFT}|{L_MAXP}|{L_RENAMED}|%L_NAME%", L_BTN
	PRINTL
ENDIF
RETURN 0

; ---- 零 GETVAR：己方魔陷区 ----
@MISTBELL_DUEL_FAST_ST_SELF(ARG_SLOT, ARG_MODE)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_SLOT
#DIM ARG_MODE
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_BTN
#DIM DYNAMIC L_POS
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_EX_IMG
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_NEG
#DIM DYNAMIC L_CAN_ACT
#DIM DYNAMIC L_RENAMED
#DIMS DYNAMIC L_NAME

L_ID = 自己_魔陷:ARG_SLOT
SIF L_ID <= 0
	RETURN 0
L_BTN = 3000 + ARG_SLOT
L_POS = 自己_魔_表:ARG_SLOT
L_EX_IMG = 自己_魔_画像:ARG_SLOT
L_ART = L_ID
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
SIF L_EX_IMG >= 1
	L_ART = L_EX_IMG
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF 自己_魔_所有:ARG_SLOT != 2 && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF

VARSET RESULT
TRYCALLFORM CARD_{L_ID}("种类")
L_KIND = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("分割")
L_SPLIT = RESULT
L_NEG = 0
SIF 自己_魔_无效:ARG_SLOT >= 1
	L_NEG = 1

L_CAN_ACT = 0
IF ARG_MODE == 0
	VARSET RESULT
	TRYCALLFORM CARDCAN_{自己_魔_ID:ARG_SLOT}("自己", 魔陷启动, "魔陷", ARG_SLOT)
	SIF RESULT == 1
		L_CAN_ACT = 1
	IF L_CAN_ACT == 0 && L_SPLIT == 灵摆
		VARSET RESULT
		TRYCALLFORM CARDCAN_{自己_魔_ID:ARG_SLOT}("自己", 灵摆召唤启动, "魔陷", ARG_SLOT)
		SIF RESULT == 1
			L_CAN_ACT = 1
	ENDIF
ENDIF

L_RENAMED = 0
L_NAME = %自己_魔_改名:ARG_SLOT%
IF L_NAME != ""
	L_RENAMED = 1
ELSE
	VARSET RESULTS
	TRYCALLFORM CARDNAME_{L_ID}("简称")
	L_NAME = %RESULTS%
	IF L_NAME == ""
		TRYCALLFORM CARDNAME_{L_ID}("名称")
		L_NAME = %RESULTS%
	ENDIF
ENDIF

IF ARG_MODE == 1
	PRINTFORML @DUEL|ST|S|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|{L_KIND}|{L_SPLIT}|{L_NEG}|{自己_魔_魔Ｃ:ARG_SLOT}|{自己_魔_恶Ｃ:ARG_SLOT}|{自己_魔_個Ｃ:ARG_SLOT}|{L_CAN_ACT}|{L_RENAMED}|%L_NAME%
ELSE
	PRINTBUTTON @"@DUEL|ST|S|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|{L_KIND}|{L_SPLIT}|{L_NEG}|{自己_魔_魔Ｃ:ARG_SLOT}|{自己_魔_恶Ｃ:ARG_SLOT}|{自己_魔_個Ｃ:ARG_SLOT}|{L_CAN_ACT}|{L_RENAMED}|%L_NAME%", L_BTN
	PRINTL
ENDIF
RETURN 0

; ---- 零 GETVAR：对方魔陷区 ----
@MISTBELL_DUEL_FAST_ST_OPP(ARG_SLOT, ARG_MODE)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_SLOT
#DIM ARG_MODE
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_BTN
#DIM DYNAMIC L_POS
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_EX_IMG
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_NEG
#DIM DYNAMIC L_RENAMED
#DIMS DYNAMIC L_NAME

L_ID = 对方_魔陷:ARG_SLOT
SIF L_ID <= 0
	RETURN 0
L_BTN = 6000 + ARG_SLOT
L_POS = 对方_魔_表:ARG_SLOT
IF L_POS >= 2
	IF ARG_MODE == 1
		PRINTFORML @DUEL|ST|O|{ARG_SLOT}|999990|999990|0|{L_POS}|1|0|0|0|0|0|0|0|0|UNKNOWN
	ELSE
		PRINTBUTTON @"@DUEL|ST|O|{ARG_SLOT}|999990|999990|0|{L_POS}|1|0|0|0|0|0|0|0|0|UNKNOWN", L_BTN
		PRINTL
	ENDIF
	RETURN 0
ENDIF

L_EX_IMG = 对方_魔_画像:ARG_SLOT
L_ART = L_ID
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
SIF L_EX_IMG >= 1
	L_ART = L_EX_IMG
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF 对方_魔_所有:ARG_SLOT != 2 && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF

VARSET RESULT
TRYCALLFORM CARD_{L_ID}("种类")
L_KIND = RESULT
VARSET RESULT
TRYCALLFORM CARD_{L_ID}("分割")
L_SPLIT = RESULT
L_NEG = 0
SIF 对方_魔_无效:ARG_SLOT >= 1
	L_NEG = 1

L_RENAMED = 0
L_NAME = %对方_魔_改名:ARG_SLOT%
IF L_NAME != ""
	L_RENAMED = 1
ELSE
	VARSET RESULTS
	TRYCALLFORM CARDNAME_{L_ID}("简称")
	L_NAME = %RESULTS%
	IF L_NAME == ""
		TRYCALLFORM CARDNAME_{L_ID}("名称")
		L_NAME = %RESULTS%
	ENDIF
ENDIF

IF ARG_MODE == 1
	PRINTFORML @DUEL|ST|O|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|{L_KIND}|{L_SPLIT}|{L_NEG}|{对方_魔_魔Ｃ:ARG_SLOT}|{对方_魔_恶Ｃ:ARG_SLOT}|{对方_魔_個Ｃ:ARG_SLOT}|0|{L_RENAMED}|%L_NAME%
ELSE
	PRINTBUTTON @"@DUEL|ST|O|{ARG_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_POS}|0|{L_KIND}|{L_SPLIT}|{L_NEG}|{对方_魔_魔Ｃ:ARG_SLOT}|{对方_魔_恶Ｃ:ARG_SLOT}|{对方_魔_個Ｃ:ARG_SLOT}|0|{L_RENAMED}|%L_NAME%", L_BTN
	PRINTL
ENDIF
RETURN 0

;--------------------------------------------------------------------
; 4. Master Duel 连锁光环协议发射器（11.チェーン関連.ERB 调用）
;--------------------------------------------------------------------
@MISTBELL_DUEL_EMIT_CHAIN(ARGS_PHASE, ARG_RESOLVING, ARG_PROMPT)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_PHASE
#DIM ARG_RESOLVING
#DIM ARG_PROMPT
#DIM DYNAMIC L_I
#DIM DYNAMIC L_ID
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_SLOT
#DIM DYNAMIC L_NEG
#DIMS DYNAMIC L_SIDE
#DIMS DYNAMIC L_ZONE
#DIMS DYNAMIC L_NAME

SIF 效后_カウンタ <= 0 && ARG_PROMPT == 0
	RETURN 0

PRINTL
PRINTFORML @DUEL|CHAIN_BEGIN|%ARGS_PHASE%|{ARG_RESOLVING}|{ARG_PROMPT}|{选项_连锁}
FOR L_I, 0, 效后_カウンタ
	L_ID = 效后_效果ID:L_I
	IF 效后_执行者:L_I == "自己"
		L_SIDE = S
	ELSE
		L_SIDE = O
	ENDIF
	L_ZONE = %效后_区域:L_I%
	L_SLOT = 效后_设地点:L_I
	IF 效后_发动无:L_I != ""
		L_NEG = 1
	ELSE
		L_NEG = 0
	ENDIF

	L_ART = L_ID
	VARSET RESULT
	TRYCALLFORM CARD_{L_ID}("画像参照")
	SIF RESULT >= 1
		L_ART = RESULT
	L_ALT = 0
	IF L_ART >= 100000000
		L_ALT = L_ART / 100000000
		L_ART -= L_ALT * 100000000
	ELSEIF L_SIDE == "S" && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
		L_ALT = 卡片画像切り替え:L_ART + 1
	ENDIF

	VARSET RESULTS
	TRYCALLFORM CARDNAME_{L_ID}("简称")
	L_NAME = %RESULTS%
	IF L_NAME == ""
		TRYCALLFORM CARDNAME_{L_ID}("名称")
		L_NAME = %RESULTS%
	ENDIF

	PRINTFORML @DUEL|CHAIN_LINK|{L_I + 1}|%L_SIDE%|%L_ZONE%|{L_SLOT}|{L_ID}|{L_ART}|{L_ALT}|{L_NEG}|%L_NAME%
NEXT
PRINTL @DUEL|CHAIN_END
RETURN 0

;--------------------------------------------------------------------
; 5. 召唤特效协议发射器（11.チェーン関連.ERB @CARD_ACT_MOVE 调用）
;--------------------------------------------------------------------
@MISTBELL_DUEL_EMIT_SUMMONS
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM DYNAMIC L_I
#DIM DYNAMIC L_ID
IF 自己_额外特殊召唤_保_CT >= 1
	FOR L_I, 0, MIN(自己_额外特殊召唤_保_CT, 3)
		L_ID = 自己_额外特殊召唤_保:L_I
		SIF L_ID > 0
			CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("S", "EX", L_ID)
	NEXT
ELSEIF 自己_特殊召唤_保_CT >= 1
	FOR L_I, 0, MIN(自己_特殊召唤_保_CT, 3)
		L_ID = 自己_特殊召唤_保:L_I
		SIF L_ID > 0
			CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("S", "SS", L_ID)
	NEXT
ENDIF
IF 自己_通常召唤_保_CT >= 1
	L_ID = 自己_通常召唤_保:0
	SIF L_ID > 0
		CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("S", "NS", L_ID)
ENDIF
IF 对方_额外特殊召唤_保_CT >= 1
	FOR L_I, 0, MIN(对方_额外特殊召唤_保_CT, 3)
		L_ID = 对方_额外特殊召唤_保:L_I
		SIF L_ID > 0
			CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("O", "EX", L_ID)
	NEXT
ELSEIF 对方_特殊召唤_保_CT >= 1
	FOR L_I, 0, MIN(对方_特殊召唤_保_CT, 3)
		L_ID = 对方_特殊召唤_保:L_I
		SIF L_ID > 0
			CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("O", "SS", L_ID)
	NEXT
ENDIF
IF 对方_通常召唤_保_CT >= 1
	L_ID = 对方_通常召唤_保:0
	SIF L_ID > 0
		CALL MISTBELL_DUEL_EMIT_ONE_SUMMON("O", "NS", L_ID)
ENDIF
RETURN 0

@MISTBELL_DUEL_EMIT_ONE_SUMMON(ARGS_SIDE, ARGS_TAG, ARG_ID)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_SIDE
#DIMS ARGS_TAG
#DIM ARG_ID
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_KIND
#DIM DYNAMIC L_SPLIT
#DIM DYNAMIC L_ATTR
#DIM DYNAMIC L_LV
#DIM DYNAMIC L_ATK
#DIM DYNAMIC L_DEF
#DIMS DYNAMIC L_NAME

L_ART = ARG_ID
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("画像参照")
SIF RESULT >= 1
	L_ART = RESULT
L_ALT = 0
IF L_ART >= 100000000
	L_ALT = L_ART / 100000000
	L_ART -= L_ALT * 100000000
ELSEIF ARGS_SIDE == "S" && INRANGE(L_ART, 1, 999999) && 卡片画像切り替え:L_ART >= 1
	L_ALT = 卡片画像切り替え:L_ART + 1
ENDIF

VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("种类")
L_KIND = RESULT
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("分割")
L_SPLIT = RESULT
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("属性")
L_ATTR = RESULT
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("等级")
L_LV = RESULT
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("攻击力")
L_ATK = RESULT
VARSET RESULT
TRYCALLFORM CARD_{ARG_ID}("守备力")
L_DEF = RESULT
VARSET RESULTS
TRYCALLFORM CARDNAME_{ARG_ID}("名称")
L_NAME = %RESULTS%
IF L_NAME == ""
	TRYCALLFORM CARDNAME_{ARG_ID}("简称")
	L_NAME = %RESULTS%
ENDIF

PRINTFORML @DUEL|SUMMON|%ARGS_SIDE%|%ARGS_TAG%|{ARG_ID}|{L_ART}|{L_ALT}|{L_KIND}|{L_SPLIT}|{L_ATTR}|{L_LV}|{L_ATK}|{L_DEF}|%L_NAME%
RETURN 0

;--------------------------------------------------------------------
; 6. 开局极速发牌（替代 DUEL.ERB 10 次 CARD_ADD 的 10 次 PRINTFORMW + 10 次 Loadup）
;--------------------------------------------------------------------
@MISTBELL_OPENING_DRAW
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM DYNAMIC L_I
#DIM DYNAMIC L_DST
#DIM DYNAMIC L_CID
FOR L_I, 0, 5
	L_CID = 自己_卡组:0
	SIF L_CID <= 0
		BREAK
	L_DST = 当前手卡("自己")
	SIF L_DST < 99
		自己_手卡:L_DST = L_CID
	ARRAYREMOVE 自己_卡组, 0, 1
	自己_卡组:(VARSIZE("自己_卡组") - 1) = -1
NEXT
FOR L_I, 0, 5
	L_CID = 对方_卡组:0
	SIF L_CID <= 0
		BREAK
	L_DST = 当前手卡("对方")
	SIF L_DST < 99
		对方_手卡:L_DST = L_CID
	ARRAYREMOVE 对方_卡组, 0, 1
	对方_卡组:(VARSIZE("对方_卡组") - 1) = -1
NEXT
PRINTFORML 双方各抽取了 5 张起手手卡！
CALL CARD_LOADUP
RETURN 0

;--------------------------------------------------------------------
; 7. 接触调教 / 早晨事件 / 推倒三大专用 UI 协议发射器（GETNUM 零符号依赖）
;--------------------------------------------------------------------
@MISTBELL_OCG_SAFE_CFLAG(ARG_CH, ARGS_COL, ARG_DEFAULT = 0)
#FUNCTION
#DIM ARG_CH
#DIMS ARGS_COL
#DIM ARG_DEFAULT
#DIM DYNAMIC L_COL
SIF ARG_CH < 0 || ARG_CH >= CHARANUM
	RETURNF ARG_DEFAULT
L_COL = GETNUM(CFLAG, ARGS_COL)
SIF L_COL < 0
	RETURNF ARG_DEFAULT
RETURNF CFLAG:ARG_CH:L_COL

@MISTBELL_OCG_EMIT_REACT_BEGIN(ARGS_SIDE, ARG_SLOT, ARGS_REGION = "场上")
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_SIDE
#DIM ARG_SLOT
#DIMS ARGS_REGION
#DIM DYNAMIC L_CID
#DIM DYNAMIC L_ART
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_CH
#DIM DYNAMIC L_NO
#DIM DYNAMIC L_FAV
#DIM DYNAMIC L_STAM
#DIM DYNAMIC L_MSTAM
#DIM DYNAMIC L_ENE
#DIM DYNAMIC L_MENE
#DIM DYNAMIC L_AROUSAL
#DIM DYNAMIC L_CLOTH
#DIM DYNAMIC L_OUT_SLOT
#DIMS DYNAMIC L_SIDE_CODE
#DIMS DYNAMIC L_NAME
#DIMS DYNAMIC L_STATS

IF ARGS_REGION == "玩家" || ARGS_REGION == "事件"
	L_CH = (ARG_SLOT >= 0 && ARG_SLOT < CHARANUM) ? ARG_SLOT # -1
	L_CID = (L_CH >= 0 && L_CH < CHARANUM) ? NO:L_CH # 0
	L_ART = L_CID
	L_ALT = 0
	L_OUT_SLOT = -1
ELSE
	L_OUT_SLOT = ARG_SLOT
	L_CID = MISTBELL_FAST_GET_CARD(ARGS_SIDE, ARGS_REGION, ARG_SLOT)
	L_ART = L_CID
	VARSET RESULT
	SIF L_CID > 0
		TRYCALLFORM CARD_{L_CID}("画像参照")
	SIF RESULT >= 1
		L_ART = RESULT
	L_ALT = 0
	IF L_ART >= 100000000
		L_ALT = L_ART / 100000000
		L_ART -= L_ALT * 100000000
	ENDIF
	L_CH = -1
	SIF L_CID > 0
		L_CH = NO_TO_CHARANUM(L_CID)
ENDIF

L_NO = (L_CH >= 0 && L_CH < CHARANUM) ? NO:L_CH # L_CID
L_FAV = MISTBELL_OCG_SAFE_CFLAG(L_CH, "好感度", -1)
SIF L_ALT == 0
	L_ALT = MISTBELL_OCG_SAFE_CFLAG(L_CH, "ALT绘", 0)
L_STAM = (L_CH >= 0 && L_CH < CHARANUM) ? BASE:L_CH:0 # 0
L_MSTAM = (L_CH >= 0 && L_CH < CHARANUM) ? MAXBASE:L_CH:0 # 0
L_ENE = (L_CH >= 0 && L_CH < CHARANUM) ? BASE:L_CH:1 # 0
L_MENE = (L_CH >= 0 && L_CH < CHARANUM) ? MAXBASE:L_CH:1 # 0
L_AROUSAL = MISTBELL_OCG_SAFE_CFLAG(L_CH, "欲求不满度", 0)
SIF L_AROUSAL == 0
	L_AROUSAL = MISTBELL_OCG_SAFE_CFLAG(L_CH, "欲求不満度", 0)
L_CLOTH = 0
IF ARGS_SIDE == "自己"
	L_SIDE_CODE = S
	SIF ARGS_REGION == "场上" && INRANGE(ARG_SLOT, 0, 6) && ARG_SLOT < VARSIZE("自己_MZ_服状")
		L_CLOTH = 自己_MZ_服状:ARG_SLOT
ELSE
	L_SIDE_CODE = O
	SIF ARGS_REGION == "场上" && INRANGE(ARG_SLOT, 0, 6) && ARG_SLOT < VARSIZE("对方_MZ_服状")
		L_CLOTH = 对方_MZ_服状:ARG_SLOT
ENDIF
IF L_CH >= 0 && L_CH < CHARANUM
	L_NAME = %CALLNAME:L_CH%
ELSEIF L_CID > 0
	VARSET RESULTS
	TRYCALLFORM CARDNAME_{L_CID}("名称")
	L_NAME = %RESULTS%
ELSE
	L_NAME = 怪兽对象
ENDIF
L_STATS = {L_STAM}|{L_MSTAM}|{L_ENE}|{L_MENE}
PRINTFORML @OCG|REACT|BEGIN|{L_CID}|{L_ART}|{L_ALT}|{L_NO}|{L_OUT_SLOT}|%L_SIDE_CODE%|{L_FAV}|%L_STATS%|{L_AROUSAL}|{L_CLOTH}|0|%L_NAME%
RETURN 0

@MISTBELL_OCG_EMIT_REACT_TARGET(ARG_CH)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIM ARG_CH
#DIM DYNAMIC L_NO
#DIM DYNAMIC L_ALT
#DIM DYNAMIC L_FAV
#DIM DYNAMIC L_AROUSAL
#DIMS DYNAMIC L_NAME
#DIMS DYNAMIC L_STATS
SIF ARG_CH <= 0 || ARG_CH >= CHARANUM
	RETURN 0
L_NO = NO:ARG_CH
L_ALT = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "ALT绘", 0)
L_FAV = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "好感度", -1)
L_AROUSAL = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "欲求不满度", 0)
SIF L_AROUSAL == 0
	L_AROUSAL = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "欲求不満度", 0)
L_NAME = %CALLNAME:ARG_CH%
L_STATS = {BASE:ARG_CH:0}|{MAXBASE:ARG_CH:0}|{BASE:ARG_CH:1}|{MAXBASE:ARG_CH:1}
PRINTFORML @OCG|REACT|STATE|{L_NO}|{L_NO}|{L_ALT}|{L_NO}|-1|S|{L_FAV}|%L_STATS%|{L_AROUSAL}|0|0|%L_NAME%
RETURN 0

@MISTBELL_OCG_EMIT_MORNING_STATE(ARGS_STAGE, ARG_CH)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_STAGE
#DIM ARG_CH
#DIM DYNAMIC L_NO
#DIM DYNAMIC L_ALT
#DIMS DYNAMIC L_NAME
IF ARG_CH > 0 && ARG_CH < CHARANUM
	L_NO = NO:ARG_CH
	L_ALT = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "ALT绘", 0)
	L_NAME = %CALLNAME:ARG_CH%
ELSE
	L_NO = -1
	L_ALT = 0
	L_NAME =
ENDIF
PRINTFORML @OCG|MORNING|%ARGS_STAGE%|{L_NO}|{TFLAG:5}|{TFLAG:70}|{TFLAG:109}|{FLAG:2015}|0|{L_ALT}|%L_NAME%
RETURN 0

@MISTBELL_OCG_EMIT_PUSHDOWN_STATE(ARGS_STAGE, ARG_CH, ARG_CHANCE)
#LOCALSIZE 1
#LOCALSSIZE 1
#DIMS ARGS_STAGE
#DIM ARG_CH
#DIM ARG_CHANCE
#DIM DYNAMIC L_NO
#DIM DYNAMIC L_ALT
#DIMS DYNAMIC L_NAME
#DIMS DYNAMIC L_STR1350
#DIMS DYNAMIC L_FLAGS
IF ARG_CH > 0 && ARG_CH < CHARANUM
	L_NO = NO:ARG_CH
	L_ALT = MISTBELL_OCG_SAFE_CFLAG(ARG_CH, "ALT绘", 0)
	L_NAME = %CALLNAME:ARG_CH%
ELSE
	L_NO = -1
	L_ALT = 0
	L_NAME =
ENDIF
L_STR1350 = %STR:1350%
SIF L_STR1350 == ""
	L_STR1350 = 推倒
L_FLAGS = {TFLAG:5}|{TFLAG:70}|{TFLAG:109}|{FLAG:2015}
PRINTFORML @OCG|PUSHDOWN|%ARGS_STAGE%|{L_NO}|%L_FLAGS%|{ARG_CHANCE}|{TIME}|0|{L_ALT}|%L_STR1350%|%L_NAME%
RETURN 0

"""
}
