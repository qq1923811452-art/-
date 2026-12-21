@file:Suppress("MagicNumber", "ReturnCount", "LongMethod")

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 `11.チェーン関連.ERB` 幂等极速重构 + 连锁/召唤协议补丁（V7）：
 *
 * 相比 V6 的关键修复与优化：
 * 1. 【P0 幂等升版】支持剥离老 V6 残留，全段采用 `;<<MB_INS:...>>` / `;<<MB_REP:...>>` 围栏，
 *    辅助函数迁入独立 `MISTBELL_OCG_DUEL_FAST.ERB`，升级永不重定义。
 * 2. 【致命 Bug 修复】原 V6 误用 `当前魔陷`（返回首个空位下标而非魔陷张数）导致魔陷 1/2/3 号位有卡或满场时整排魔陷被跳过无法连锁！
 *    现 `场上`/`魔陷` 一律由 `MISTBELL_ZONE_LIMIT` 返回 `-1` 扫满 5 格，永不早退漏检（同时彻底解决 `使用不可区域 = 999998` 漏扫）。
 * 3. 【500 格大杀器】`额外卡组` 改为 `MISTBELL_EX_COUNT`（从 500 格降至 0~15 格）；
 *    `手卡`/`墓地`/`除外` 按精确 `非 -1 计数` 早退（先判 `== -1` → `L_FAST_SEEN += 1` → 跳过 `<= 0` → 满额 `BREAK`）。
 * 4. 【效后纹章判空修复】`DECK.ERH` / `CARD_GAMELOADUP` 把 `效后纹章` 初始化为 `-1` 而非 `0`，
 *    改用 `MATCH(..., -1) + MATCH(..., 0) < VARSIZE(...)` 真正命中空数组短路。
 * 5. 【引擎实测优化 `@BREAK_BUTTON`】按 EraCore `TINPUT 1` 行为：
 *    - `$CHAIN_LOOP` 入口（L266）：仅 `效后_カウンタ >= 1` 时调 `BREAK_BUTTON`，无链跳过；
 *    - `$CHOICE_LOOP` 入口（L441）：删除多余刷新；
 *    - `RETURN 已启动` 之前（L825）：保留最终帧刷新。
 */
internal object EraDuelChainPatcher {
    private const val CHAIN_PATCH_TAG = ";MISTBELL_OCG_CHAIN_V10"

    // ---- 老 V6 残留清理正则 ----
    private val LEGACY_CHAIN_TAIL =
        Regex("""(?:\r?\n)*;MISTBELL_OCG_CHAIN_V\d+[\s\S]*$""")
    private val LEGACY_FAST_LOCALS =
        Regex(
            """^[ \t]*#DIM[ \t]+DYNAMIC[ \t]+L_FAST_CID[ \t]*\r?\n[""" +
                """ \t]*#DIM[ \t]+DYNAMIC[ \t]+L_FAST_LIMIT[ \t]*\r?\n[""" +
                """ \t]*#DIM[ \t]+DYNAMIC[ \t]+L_FAST_SEEN[ \t]*\r?\n""",
            RegexOption.MULTILINE,
        )
    private val LEGACY_CHAIN_OPT =
        Regex("""^[ \t]*PRINTFORML[ \t]+@DUEL\|CHAIN_OPT\|[^\r\n]*\r?\n""", RegexOption.MULTILINE)
    private val LEGACY_CHAIN_EMIT =
        Regex("""^[ \t]*CALL[ \t]+MISTBELL_DUEL_EMIT_CHAIN\([^\r\n]*\r?\n""", RegexOption.MULTILINE)
    private val LEGACY_CHAIN_CLEAR =
        Regex(
            """^[ \t]*SIF[ \t]+效后_カウンタ[ \t]*>=[ \t]*1[ \t]*\r?\n[ \t]*PRINTL[ \t]+@DUEL\|CHAIN_CLEAR[ \t]*\r?\n""",
            RegexOption.MULTILINE,
        )
    private val LEGACY_SUMMON_EMIT =
        Regex("""^[ \t]*CALL[ \t]+MISTBELL_DUEL_EMIT_SUMMONS[ \t]*\r?\n""", RegexOption.MULTILINE)

    // ---- 锚点正则（同时兼容原始 ERB 与老 V6 替换块） ----
    private val LINK_LOCAL_ANCHOR =
        Regex("""^([ \t]*#DIM[ \t]+DYNAMIC[ \t]+待機效果在[ \t]*)${'$'}""", RegexOption.MULTILINE)

    private val FORCED_LOOP_BLOCK =
        Regex(
            """\${'$'}FORCED_LOOP[\s\S]*?SIF[ \t]+循环次数[ \t]*<[ \t]*4[ \t]*\r?\n[ \t]*GOTO[ \t]+FORCED_LOOP""",
        )

    private val CREST_LOOP_ORIG =
        Regex(
            """FOR[ \t]+カウンタ,0,20[ \t]*\r?\n[ \t]*VARSET[ \t]+RESULT[ \t]*\r?\n""" +
                """[ \t]*TRYCALLFORM[ \t]+CARDCAN_\{GETVAR\(@"%执行者%_效后纹章:カウンタ"\)\}""" +
                """[\s\S]*?TRYCALLFORM[ \t]+CARDCAN_\{GETVAR\(@"%对面者%_效后纹章:カウンタ"\)\}""" +
                """[\s\S]*?NEXT""",
        )

    private val CREST_LOOP_LEGACY_V6 =
        Regex(
            """IF[ \t]+\(执行者[ \t]*==[ \t]*"自己"[ \t]*&&[ \t]*MATCH\(自己_效后纹章[\s\S]*?""" +
                """IF[ \t]+\(对面者[ \t]*==[ \t]*"自己"[ \t]*&&[ \t]*MATCH\(自己_效后纹章[\s\S]*?ENDIF""",
        )

    private val STANDBY_SCAN_ORIG =
        Regex(
            """FOR[ \t]+カウンタ,0,搜索范围[ \t]*\r?\n[ \t]*VARSET[ \t]+RESULT[ \t]*\r?\n""" +
                """[ \t]*SIF[ \t]+GETVAR\(@"%执行者%_%参照先%:カウンタ"\)[ \t]*==[ \t]*-1""" +
                """[\s\S]*?有效果[ \t]*=[ \t]*1[ \t]*\r?\nNEXT""",
        )

    private val STANDBY_SCAN_LEGACY_V6 =
        Regex(
            """L_FAST_LIMIT[ \t]*=[ \t]*MISTBELL_ZONE_COUNT_BY_NAME\(执行者,[ \t]*参照先\)[\s\S]*?""" +
                """\${'$'}MISTBELL_NEXT_SCAN[\s\S]*?NEXT[ \t]*\r?\nENDIF""",
        )

    // BREAK_BUTTON 锚点（L266 条件化，L441 删除，L825 保留）
    private val BREAK_BTN_CHAIN_LOOP =
        Regex(
            """(\${'$'}CHAIN_LOOP[\s\S]{0,220}?)^([ \t]*)CALL[ \t]+BREAK_BUTTON([ \t]*\r?\n[ \t]*;BREAKBUTTON)""",
            RegexOption.MULTILINE,
        )

    private val BREAK_BTN_CHOICE_LOOP =
        Regex(
            """(\${'$'}CHOICE_LOOP[\s\S]{0,60}?)^([ \t]*)CALL[ \t]+BREAK_BUTTON([ \t]*\r?\n[ \t]*;BREAKBUTTON)""",
            RegexOption.MULTILINE,
        )

    private val STANDBY_OPT_ANCHOR =
        Regex(
            """^([ \t]*)(CALLFORM[ \t]+CARD_KANPRINT\(待机_区域:カウンタ,カウンタ,""" +
                """待机_效果ID:カウンタ,100[ \t]*\+[ \t]*待机_效果种:カウンタ,1\))""",
            RegexOption.MULTILINE,
        )

    // 新增：宽松版自由连锁 KANPRINT 锚点（新版不覆写 $STANDBY_LOOP 时独立发射 @DUEL|CHAIN_OPT）
    private val FREE_OPT_KANPRINT_ANCHOR =
        Regex(
            """^([ \t]*)(CALLFORM[ \t]+CARD_KANPRINT\(参照先,[ \t]*カウンタ[ \t]*\+[ \t]*上级值,[ \t]*卡片ID[^\r\n]*\))""",
            RegexOption.MULTILINE,
        )

    // 宽松版连锁 BINPUT 锚点：同时兼容无 ELSE 的待机 BINPUT 与带长注释 ELSE 块（新版 20261006）的自由连锁 BINPUT
    private val FLEX_CHAIN_BINPUT_ANCHOR =
        Regex(
            """^([ \t]*)(BINPUT[ \t]*\r?\n(?:(?!RETURN\b|@)[^\r\n]*\r?\n){0,25}[ \t]*IF[ \t]+RESULT[ \t]*==[ \t]*6666\b)""",
            RegexOption.MULTILINE,
        )

    private val RESOLVE_LINK_ANCHOR =
        Regex(
            """^([ \t]*)(处理中编号[ \t]*=[ \t]*カウンタ)([ \t]*\r?\n(?:[ \t]*(?:;[^\r\n]*)?\r?\n)*[ \t]*IF[ \t]+效后_效果种:カウンタ)""",
            RegexOption.MULTILINE,
        )

    private val FLEX_CHAIN_DONE_ANCHOR =
        Regex("""^([ \t]*)(RETURN[ \t]+已启动(?![A-Za-z0-9_\u4e00-\u9fff]))""", RegexOption.MULTILINE)

    private val CHAIN_DONE_ANCHOR =
        Regex(
            """^([ \t]*)(CALL[ \t]+BREAK_BUTTON[ \t]*\r?\n\s*RETURN[ \t]+已启动(?![A-Za-z0-9_\u4e00-\u9fff]))""",
            RegexOption.MULTILINE,
        )

    private val SUMMON_MOVE_ANCHOR =
        Regex(
            """^([ \t]*)(;对方除去　移动)""",
            RegexOption.MULTILINE,
        )

    fun isChainErbPath(pathLower: String): Boolean =
        pathLower.endsWith("11.チェーン関連.erb") ||
            pathLower.endsWith("/チェーン関連.erb")

    fun patchChainErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, CHAIN_PATCH_TAG)) return text
        if (!text.contains("@CARD_LINKEFFECT") || !text.contains("@CARD_STANBY")) return text
        val sep = EraDuelPatchBase.lineSep(text)

        // 0. 剥离旧版围栏与老 V6 残留
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        out = LEGACY_CHAIN_TAIL.replace(out, "")
        out = LEGACY_FAST_LOCALS.replace(out, "")
        out = LEGACY_CHAIN_OPT.replace(out, "")
        out = LEGACY_CHAIN_EMIT.replace(out, "")
        out = LEGACY_CHAIN_CLEAR.replace(out, "")
        out = LEGACY_SUMMON_EMIT.replace(out, "")

        // 判断是否为老版 0911 精简结构（新版 +390 行不覆写循环体，保护全部新增连锁机制）
        val forcedMatch = FORCED_LOOP_BLOCK.find(out)
        val standbyMatch = STANDBY_SCAN_ORIG.find(out)
        val hasCrestAnchor =
            out.contains(";<<MB_REP:CHAIN_CREST_LOOP>>") ||
                CREST_LOOP_ORIG.containsMatchIn(out) ||
                CREST_LOOP_LEGACY_V6.containsMatchIn(out)
        val isCompactLegacyLoops =
            forcedMatch != null &&
                forcedMatch.value.length <= 2600 &&
                standbyMatch != null &&
                standbyMatch.value.length <= 2600 &&
                EraDuelPatchBase.containsAllSymbols(out, "自己_效后纹章", "对方_效后纹章", "自己_MZ_召酔", "自己_已选择")

        // 1. 凡是会用到 L_FAST_* 局部变量的路径（含新版纹章加速与老版极速循环），必须先在 @CARD_LINKEFFECT 头部声明局部变量，
        //    彻底杜绝 Emuera 启动时报 警告Lv2 无法解析的标识符（L_FAST_CID）及源码打印到标题页。
        if (isCompactLegacyLoops || hasCrestAnchor) {
            out = injectFastLocalsIfNeeded(out, sep)
        }
        val hasFastCidLocal = out.contains("#DIM DYNAMIC L_FAST_CID")

        out =
            if (isCompactLegacyLoops && hasFastCidLocal) {
                patchCompactLegacyLoops(out, sep)
            } else {
                patchModernChainLoops(out, hasCrestAnchor, hasFastCidLocal, sep)
            }

        out = patchChainProtocolHooks(out, sep)
        return EraDuelPatchBase.prependVersionTag(out, CHAIN_PATCH_TAG, sep)
    }

    private fun patchChainProtocolHooks(
        text: String,
        sep: String,
    ): String {
        var out = text
        // 4. 优化 @BREAK_BUTTON（仅匹配到时执行，未匹配安全跳过）
        out =
            EraDuelPatchBase.replaceFirst(out, BREAK_BTN_CHAIN_LOOP) { mr ->
                val indent = mr.groupValues[2]
                mr.groupValues[1] +
                    EraDuelPatchBase.repBlock(
                        "CHAIN_BREAK_1",
                        "SIF 效后_カウンタ >= 1\n\tCALL BREAK_BUTTON",
                        indent,
                        sep,
                    ) + mr.groupValues[3]
            }
        out =
            EraDuelPatchBase.replaceFirst(out, BREAK_BTN_CHOICE_LOOP) { mr ->
                val indent = mr.groupValues[2]
                mr.groupValues[1] +
                    EraDuelPatchBase.repBlock(
                        "CHAIN_BREAK_2",
                        "; Skip redundant TINPUT 1 before BINPUT or resolve",
                        indent,
                        sep,
                    ) + mr.groupValues[3]
            }

        // 6. 待机诱发可选项实卡 ID
        out =
            EraDuelPatchBase.replaceFirst(out, STANDBY_OPT_ANCHOR) { mr ->
                val indent = mr.groupValues[1]
                val stmt = mr.groupValues[2]
                "$indent$stmt$sep" +
                    EraDuelPatchBase.insBlock(
                        "CHAIN_OPT_STANDBY",
                        "PRINTFORML @DUEL|CHAIN_OPT|{カウンタ}|{待机_效果ID:カウンタ}|%待机_区域:カウンタ%",
                        indent,
                        sep,
                    ).trimEnd('\r', '\n')
            }

        // 7/8. 连锁询问 BINPUT 前发射连锁栈（宽松匹配所有 RESULT == 6666 询问点，完全兼容新版 +390 行）
        var binputSeq = 0
        out =
            FLEX_CHAIN_BINPUT_ANCHOR.replace(out) { mr ->
                binputSeq++
                val indent = mr.groupValues[1]
                val body = mr.groupValues[2]
                EraDuelPatchBase.insBlock(
                    "CHAIN_EMIT_BUILD_$binputSeq",
                    "CALL MISTBELL_DUEL_EMIT_CHAIN(\"BUILD\", 0, 1)",
                    indent,
                    sep,
                ) + "$indent$body"
            }

        // 9. 逆序逐环结算发射（Cn -> ... -> C1）
        out =
            EraDuelPatchBase.replaceFirst(out, RESOLVE_LINK_ANCHOR) { mr ->
                val indent = mr.groupValues[1]
                val stmt = mr.groupValues[2]
                val after = mr.groupValues[3]
                "$indent$stmt$sep" +
                    EraDuelPatchBase.insBlock(
                        "CHAIN_EMIT_RESOLVE",
                        "CALL MISTBELL_DUEL_EMIT_CHAIN(\"RESOLVE\", カウンタ + 1, 0)",
                        indent,
                        sep,
                    ).trimEnd('\r', '\n') + after
            }

        // 10. 连锁结束清屏（优先匹配 BREAK_BUTTON+RETURN 已启动，否则兜底 RETURN 已启动）
        if (CHAIN_DONE_ANCHOR.containsMatchIn(out)) {
            out =
                EraDuelPatchBase.replaceFirst(out, CHAIN_DONE_ANCHOR) { mr ->
                    val indent = mr.groupValues[1]
                    val after = mr.groupValues[2]
                    EraDuelPatchBase.insBlock(
                        "CHAIN_EMIT_CLEAR",
                        "SIF 效后_カウンタ >= 1\n\tPRINTL @DUEL|CHAIN_CLEAR",
                        indent,
                        sep,
                    ) + "$indent$after"
                }
        } else {
            out =
                EraDuelPatchBase.replaceFirst(out, FLEX_CHAIN_DONE_ANCHOR) { mr ->
                    val indent = mr.groupValues[1]
                    EraDuelPatchBase.insBlock(
                        "CHAIN_EMIT_CLEAR",
                        "SIF 效后_カウンタ >= 1\n\tPRINTL @DUEL|CHAIN_CLEAR",
                        indent,
                        sep,
                    ) + indent + mr.groupValues[2]
                }
        }

        // 11. 召唤完成瞬间发射 @DUEL|SUMMON
        if (SUMMON_MOVE_ANCHOR.containsMatchIn(out)) {
            out =
                EraDuelPatchBase.replaceFirst(out, SUMMON_MOVE_ANCHOR) { mr ->
                    val indent = mr.groupValues[1]
                    val comment = mr.groupValues[2]
                    EraDuelPatchBase.insBlock(
                        "CHAIN_EMIT_SUMMONS",
                        "CALL MISTBELL_DUEL_EMIT_SUMMONS",
                        indent,
                        sep,
                    ) + "$indent$comment"
                }
        } else if (out.contains("@CARD_ACT_MOVE")) {
            out =
                EraDuelPatchBase.injectAfterFunctionHeader(
                    text = out,
                    funcName = "CARD_ACT_MOVE",
                    insId = "CHAIN_EMIT_SUMMONS",
                    body = "CALL MISTBELL_DUEL_EMIT_SUMMONS",
                    sep = sep,
                )
        }
        return out
    }

    private fun injectFastLocalsIfNeeded(
        text: String,
        sep: String,
    ): String {
        val fastLocalsBody =
            "#DIM DYNAMIC L_FAST_CID\n#DIM DYNAMIC L_FAST_LIMIT\n#DIM DYNAMIC L_FAST_SEEN"
        return if (LINK_LOCAL_ANCHOR.containsMatchIn(text)) {
            EraDuelPatchBase.replaceFirst(text, LINK_LOCAL_ANCHOR) { mr ->
                mr.groupValues[1] + sep +
                    EraDuelPatchBase.insBlock(
                        "CHAIN_LOCALS",
                        fastLocalsBody,
                        "",
                        sep,
                    ).trimEnd('\r', '\n')
            }
        } else {
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = text,
                funcName = "CARD_LINKEFFECT",
                insId = "CHAIN_LOCALS",
                body = fastLocalsBody,
                sep = sep,
            )
        }
    }

    private fun patchCompactLegacyLoops(
        text: String,
        sep: String,
    ): String {
        var out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = text,
                id = "CHAIN_FORCED_LOOP",
                sep = sep,
                newBody = FAST_FORCED_LOOP_ERB,
                fallbackAnchors = arrayOf(FORCED_LOOP_BLOCK),
            )
        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "CHAIN_CREST_LOOP",
                sep = sep,
                newBody = FAST_CREST_LOOP_ERB,
                fallbackAnchors = arrayOf(CREST_LOOP_ORIG, CREST_LOOP_LEGACY_V6),
            )
        out =
            EraDuelPatchBase.replaceOrUpdateRep(
                text = out,
                id = "CHAIN_STANDBY_SCAN",
                sep = sep,
                newBody = FAST_STANDBY_SCAN_ERB,
                fallbackAnchors = arrayOf(STANDBY_SCAN_ORIG, STANDBY_SCAN_LEGACY_V6),
            )
        return out
    }

    private fun patchModernChainLoops(
        text: String,
        hasCrestAnchor: Boolean,
        hasFastCidLocal: Boolean,
        sep: String,
    ): String {
        var out = text
        if (hasCrestAnchor && hasFastCidLocal) {
            out =
                EraDuelPatchBase.replaceOrUpdateRep(
                    text = out,
                    id = "CHAIN_CREST_LOOP",
                    sep = sep,
                    newBody = FAST_CREST_LOOP_ERB,
                    fallbackAnchors = arrayOf(CREST_LOOP_ORIG, CREST_LOOP_LEGACY_V6),
                )
        }
        val chainRangeLoopRegex =
            Regex(
                """^([ \t]*)(FOR[ \t]+カウンタ,0,搜索范围[ \t]*\r?\n""" +
                    """(?:[ \t]*VARSET[ \t]+RESULT[ \t]*\r?\n)?""" +
                    """[ \t]*SIF[ \t]+GETVAR\(@"%执行者%_%参照先%:カウンタ"\)[ \t]*==[ \t]*-1[\s\S]*?""" +
                    """^[ \t]*NEXT[ \t]*(?:\r?\n|$))""",
                RegexOption.MULTILINE,
            )
        var zSeq = 0
        out =
            chainRangeLoopRegex.replace(out) { mr ->
                zSeq++
                val indent = mr.groupValues[1]
                val fullLoop = mr.groupValues[2]
                val open =
                    EraDuelPatchBase.insBlock(
                        "CHAIN_ZOPEN_$zSeq",
                        "IF 参照先 == \"场上\" || 参照先 == \"魔陷\" || MISTBELL_ZONE_LIMIT(执行者, 参照先) > 0",
                        indent,
                        sep,
                    )
                val close = EraDuelPatchBase.insBlock("CHAIN_ZCLOSE_$zSeq", "ENDIF", indent, sep)
                open + indent + fullLoop.trimEnd('\r', '\n') + sep + close
            }
        var optSeq = 0
        out =
            FREE_OPT_KANPRINT_ANCHOR.replace(out) { mr ->
                optSeq++
                val indent = mr.groupValues[1]
                val stmt = mr.groupValues[2]
                "$indent$stmt$sep" +
                    EraDuelPatchBase.insBlock(
                        "CHAIN_OPT_FREE_$optSeq",
                        "PRINTFORML @DUEL|CHAIN_OPT|{カウンタ + 上级值}|{卡片ID}|%参照先%",
                        indent,
                        sep,
                    ).trimEnd('\r', '\n')
            }
        return out
    }

    private const val FAST_FORCED_LOOP_ERB =
        """${'$'}FORCED_LOOP
循环次数 += 1
SELECTCASE 循环次数
	CASE 1
		参照先 = 场上
		效果种类 = 效果后强制诱发
		上级值 = 0
		搜索范围 = 5
	CASE 2
		参照先 = 魔陷
		效果种类 = 效果后强制诱发
		上级值 = 10
		搜索范围 = 5
	CASE 3
		参照先 = 手卡
		效果种类 = 效果后强制诱发
		上级值 = 100
		搜索范围 = 纸堆最大值
	CASE 4
		参照先 = 墓地
		效果种类 = 效果后强制诱发
		上级值 = 200
		搜索范围 = 纸堆最大值
ENDSELECT

L_FAST_LIMIT = MISTBELL_ZONE_LIMIT_CASE(执行者, 循环次数)
IF L_FAST_LIMIT != 0
	L_FAST_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_FAST_CID = MISTBELL_FAST_GET_CARD(执行者, 参照先, カウンタ)
		SIF L_FAST_CID == -1
			CONTINUE
		L_FAST_SEEN += 1
		IF L_FAST_CID > 0 && L_FAST_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_FAST_CID}(执行者, 效果种类, 参照先, カウンタ)
			IF RESULT == 1
				CALL CARD_SELECT(执行者, カウンタ + 上级值)
				效后_效果ID:效后_カウンタ = L_FAST_CID
				IF 参照先 == "场上" && 执行者 == "自己"
					效后_个别ID:效后_カウンタ = 自己_MZ_個ID:カウンタ
				ELSEIF 参照先 == "场上"
					效后_个别ID:效后_カウンタ = 对方_MZ_個ID:カウンタ
				ENDIF
				效后_执行者:效后_カウンタ = %执行者%
				效后_区域:效后_カウンタ = %参照先（CS）%
				效后_效果种:效后_カウンタ = 效果后强制诱发
				效后_设地点:效后_カウンタ = 选择卡片（CS）
				效后_カウンタ ++
			ENDIF
		ENDIF
		SIF L_FAST_LIMIT > 0 && L_FAST_SEEN >= L_FAST_LIMIT
			BREAK
	NEXT
ENDIF

L_FAST_LIMIT = MISTBELL_ZONE_LIMIT_CASE(对面者, 循环次数)
IF L_FAST_LIMIT != 0
	L_FAST_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_FAST_CID = MISTBELL_FAST_GET_CARD(对面者, 参照先, カウンタ)
		SIF L_FAST_CID == -1
			CONTINUE
		L_FAST_SEEN += 1
		IF L_FAST_CID > 0 && L_FAST_CID != 使用不可区域
			VARSET RESULT
			TRYCALLFORM CARDCAN_{L_FAST_CID}(对面者, 效果种类, 参照先, カウンタ)
			IF RESULT == 1
				CALL CARD_SELECT(对面者, カウンタ + 上级值)
				效后_效果ID:效后_カウンタ = L_FAST_CID
				IF 参照先 == "场上" && 对面者 == "自己"
					效后_个别ID:效后_カウンタ = 自己_MZ_個ID:カウンタ
				ELSEIF 参照先 == "场上"
					效后_个别ID:效后_カウンタ = 对方_MZ_個ID:カウンタ
				ENDIF
				效后_执行者:效后_カウンタ = %对面者%
				效后_区域:效后_カウンタ = %参照先（CS）%
				效后_效果种:效后_カウンタ = 效果后强制诱发
				效后_设地点:效后_カウンタ = 选择卡片（CS）
				效后_カウンタ ++
			ENDIF
		ENDIF
		SIF L_FAST_LIMIT > 0 && L_FAST_SEEN >= L_FAST_LIMIT
			BREAK
	NEXT
ENDIF

SIF 循环次数 < 4
	GOTO FORCED_LOOP"""

    private const val FAST_CREST_LOOP_ERB =
        """IF (执行者 == "自己" && (MATCH(自己_效后纹章, -1) + MATCH(自己_效后纹章, 0)) < VARSIZE("自己_效后纹章")) || (执行者 == "对方" && (MATCH(对方_效后纹章, -1) + MATCH(对方_效后纹章, 0)) < VARSIZE("对方_效后纹章"))
	FOR カウンタ, 0, 20
		IF 执行者 == "自己"
			L_FAST_CID = 自己_效后纹章:カウンタ
		ELSE
			L_FAST_CID = 对方_效后纹章:カウンタ
		ENDIF
		SIF L_FAST_CID <= 0
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_FAST_CID}(执行者, 效后纹章启动, "", カウンタ)
		SIF RESULT != 1
			CONTINUE
		效后_效果ID:效后_カウンタ = L_FAST_CID
		效后_执行者:效后_カウンタ = %执行者%
		效后_效果种:效后_カウンタ = 效后纹章启动
		效后_カウンタ ++
	NEXT
ENDIF

IF (对面者 == "自己" && (MATCH(自己_效后纹章, -1) + MATCH(自己_效后纹章, 0)) < VARSIZE("自己_效后纹章")) || (对面者 == "对方" && (MATCH(对方_效后纹章, -1) + MATCH(对方_效后纹章, 0)) < VARSIZE("对方_效后纹章"))
	FOR カウンタ, 0, 20
		IF 对面者 == "自己"
			L_FAST_CID = 自己_效后纹章:カウンタ
		ELSE
			L_FAST_CID = 对方_效后纹章:カウンタ
		ENDIF
		SIF L_FAST_CID <= 0
			CONTINUE
		VARSET RESULT
		TRYCALLFORM CARDCAN_{L_FAST_CID}(对面者, 效后纹章启动, "", カウンタ)
		SIF RESULT != 1
			CONTINUE
		效后_效果ID:效后_カウンタ = L_FAST_CID
		效后_执行者:效后_カウンタ = %对面者%
		效后_效果种:效后_カウンタ = 效后纹章启动
		效后_カウンタ ++
	NEXT
ENDIF"""

    private const val FAST_STANDBY_SCAN_ERB =
        """L_FAST_LIMIT = MISTBELL_ZONE_LIMIT(执行者, 参照先)
IF L_FAST_LIMIT != 0
	L_FAST_SEEN = 0
	FOR カウンタ, 0, 搜索范围
		L_FAST_CID = MISTBELL_FAST_GET_CARD(执行者, 参照先, カウンタ)
		SIF L_FAST_CID == -1
			CONTINUE
		L_FAST_SEEN += 1
		SIF L_FAST_CID <= 0 || L_FAST_CID == 使用不可区域
			GOTO MISTBELL_NEXT_SCAN
		IF 效后_カウンタ > 0
			IF 执行者 == "自己"
				SIF MATCH(自己_已选择, カウンタ + 上级值)
					GOTO MISTBELL_NEXT_SCAN
			ELSEIF 执行者 == "对方"
				SIF MATCH(对方_已选择, カウンタ + 上级值)
					GOTO MISTBELL_NEXT_SCAN
			ENDIF
		ENDIF
		IF 效果种类 == 效果后诱发 && 参照先 == "场上"
			IF (执行者 == "自己" && 自己_MZ_召酔:カウンタ >= 1) || (执行者 == "对方" && 对方_MZ_召酔:カウンタ >= 1)
				GOTO MISTBELL_NEXT_SCAN
			ENDIF
		ENDIF
		VARSET RESULT
		VARSET 条件达成
		TRYCALLFORM CARDCAN_{L_FAST_CID}(执行者, 效果种类, 参照先, カウンタ)
		IF RESULT == 1
			IF 执行者 == "自己"
				CALL CARD_SETCOLOR("自己", 参照先, カウンタ)
				卡片ID = L_FAST_CID
				CALLFORM CARD_KANPRINT(参照先, カウンタ + 上级值, 卡片ID, フリチェ确认, 1)
				PRINTFORML @DUEL|CHAIN_OPT|{カウンタ + 上级值}|{卡片ID}|%参照先%
				RESETCOLOR
			ELSEIF 执行者 == "对方"
				选择卡片 = カウンタ + 上级值
			ENDIF
			有效果 = 1
		ENDIF
		${'$'}MISTBELL_NEXT_SCAN
		SIF L_FAST_LIMIT > 0 && L_FAST_SEEN >= L_FAST_LIMIT
			BREAK
	NEXT
ENDIF"""
}
