@file:Suppress(
    "MagicNumber",
    "LongMethod",
    "CyclomaticComplexMethod",
    "ReturnCount",
    "TooManyFunctions",
    "LargeClass",
    "NestedBlockDepth",
    "LoopWithTooManyJumpStatements",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 真·共享双 EX 怪兽区（大师规则 5 爽快版 + Extra Link 5+2）幂等热补丁器（阶段二独立叠加管线）：
 *
 * 底层 8 槽规范：
 * - `0..4`：5 个主怪兽区（保留原版 `2 → 1 → 3 → 0 → 4` 落位顺序）
 * - `5`：左共享 EX 怪兽区（双方互斥：`自己_场上:5 == -1 && 对方_场上:5 == -1` 才为空）
 * - `6`：右共享 EX 怪兽区（双方互斥：`自己_场上:6 == -1 && 对方_场上:6 == -1` 才为空）
 * - `7`：空哨兵槽（永远为 `-1`，替代原版哨兵 `5`）
 * - `魔_装` 装备重映射：`0..6` 己方怪兽 / `7` 未装备哨兵 / `10..16` 对方怪兽（`装 - 10`）
 * - `使用不可区域` 来源 `MZ_汎数`：`0..6` 对方怪兽 / `7` 系统永久封锁 / `10..14` 对方魔陷（`设置地点 - 10`）
 *
 * V3 关键修复与全量原地自愈：
 * 1. 动态区域循环根治：新增 `@MISTBELL_EMZ_LOOP_MAX(ARGS_ZONE)`，并用 `FOR/NEXT` 深度配对扫描替代脆弱正则，
 *    将 `10.カード攻撃力上昇汎用` / `20/21.カード除去汎用` / `99.汎用処理いろいろ` 等所有共用 `_%参照先%:` / `_%区域%:`
 *    循环自动升级/自愈为动态上限（场上=7，魔陷=5），彻底根治 `对方_魔陷:6` 越界崩溃！
 * 2. `08.カード移動系汎用.ERB` 两召唤总枢纽彻底闭环：
 *    - `@CARD_EX_SUMMON`：修正 `地点 → 选择卡片`、`卡片_ID → 予定卡片_ID`，并同步 `卡片召唤先 = 召唤先`；
 *    - `@CARD_SP_SUMMON`：修正 `反转旗帜` 预置抓取、`卡片_ID → 予定卡片_ID`、同步 `卡片召唤先 = 召唤先`，
 *      放行 `IF 怪兽数(召唤者) >= 5 && L_EMZ_SLOT == -1`，并对 `MZ_*` 初始写槽加 `INRANGE(召唤先, 0, 6)` 保护防写入哨兵槽 7。
 * 3. 兼容原生源码与 V1/V2 已打补丁工作区原地无损自愈升级。
 *
 * V4 增量修复：
 * - 补全 `20.カード除去汎用.ERB`（14 处）与 `21.カード除去汎用_ADV.ERB`（4 处）全体怪兽除去循环 `0, 5 → 0, 7`
 *   （精准排除第 7 参数 `,1)` / `,2)` 的魔陷与墓地循环），彻底解决黑洞/雷击/激流葬等全体除去漏扫 EX 槽 5/6 问题。
 *
 * V5 增量修复：
 * - 修复 `97.デュエルUI関連（盤面）.ERB` `@DUEL_PLAYER_UI` 原版写法 `INRANGE (RESULT, 2000, 2005)` /
 *   `INRANGE (RESULT, 5000, 5005)` 未命中 `2004/5004` 正则导致右 EX 槽（`2006`/`5006`）点击无响应的问题；
 * - 顺带统一全补丁器 `INRANGE` 边界正则为 `(?:4|5)` / `(?:24|25)` / `(?:2004|2005)` / `(?:5004|5005)` 双容错。
 */
internal object EraDuelEmzPatcher {
    private const val EMZ_PATCH_TAG = ";MISTBELL_OCG_EMZ_V5"

    private val OLD_EMZ_TAG_LINE =
        Regex("""^;MISTBELL_OCG_EMZ_V\d+[ \t]*\r?\n""", RegexOption.MULTILINE)

    // ---- 通用辅助正则 ----
    private val DECK_ERH_MONSTER_DIM =
        Regex("""((?:自己|对方)_(?:场上(?:_CARDDISPLAY)?|MZ_[^\s,;]+)[ \t]*,[ \t]*)6\b""")

    private val FOR_0_5_OR_7_LINE =
        Regex("""^([ \t]*FOR[ \t]+[^,\r\n]+[ \t]*,[ \t]*0[ \t]*,[ \t]*)(5|7)([ \t]*(?:;[^\r\n]*)?)$""")

    private val ANY_FOR_OPEN_LINE = Regex("""^[ \t]*FOR\b""")
    private val ANY_NEXT_CLOSE_LINE = Regex("""^[ \t]*NEXT\b""")
    private val NEXT_FUNC_HEADER_LINE = Regex("""^@[A-Za-z0-9_\u4e00-\u9fff\u3040-\u30ff]""")

    private val DYNAMIC_ZONE_VAR_REGEX =
        Regex("""_%((?:原参照先|参照先|区域|执行区域|对象区域|检索区域|搜索区域|参照先（CS）))%:""")

    private val REMOVAL_NON_MONSTER_ARG =
        Regex("""CARD_REMOVAL_(?:ABLE|AFTERMATH)\([^\r\n]*,[ \t]*(?:1|2)[ \t]*\)""")

    // 分支安全行：严禁跨越任何分支/控制边界（彻底杜绝跨 ELSEIF/CASE 误改魔陷区搜索范围）
    private const val SAFE_BRANCH_LINE_FIELD =
        """(?![ \t]*(?:CASE\b|ELSEIF\b|ELSE\b|ENDIF\b|ENDSELECT\b|IF\b|FOR\b|NEXT\b))(?![^\r\n]*魔陷)[ \t]*[^\r\n]*\r?\n"""

    private const val SAFE_BRANCH_LINE_ST =
        """(?![ \t]*(?:CASE\b|ELSEIF\b|ELSE\b|ENDIF\b|ENDSELECT\b|IF\b|FOR\b|NEXT\b))(?![^\r\n]*场上)[ \t]*[^\r\n]*\r?\n"""

    private val HEAL_ST_SEARCH_RANGE_7_AFTER =
        Regex(
            """((?:IF|ELSEIF)[ \t]+(?:原参照先|参照先)[ \t]*==[ \t]*(?:"魔陷"|"对方魔陷")[^\r\n]*\r?\n""" +
                """(?:$SAFE_BRANCH_LINE_ST){0,4}?[ \t]*搜索范围[ \t]*=[ \t]*)7\b""" +
                """|((?:原参照先|参照先)[ \t]*=[ \t]*(?:"魔陷"|魔陷|"对方魔陷"|对方魔陷)[ \t]*\r?\n""" +
                """(?:$SAFE_BRANCH_LINE_ST){0,4}?[ \t]*搜索范围[ \t]*=[ \t]*)7\b""",
        )

    private val HEAL_ST_SEARCH_RANGE_7_BEFORE =
        Regex(
            """([ \t]*搜索范围[ \t]*=[ \t]*)7([ \t]*\r?\n(?:$SAFE_BRANCH_LINE_ST){0,3}?""" +
                """[ \t]*(?:原参照先|参照先)[ \t]*=[ \t]*(?:"魔陷"|魔陷|"对方魔陷"|对方魔陷)[ \t]*(?:\r?\n|$))""",
        )

    private val FIELD_SEARCH_RANGE_5 =
        Regex(
            """((?:IF|ELSEIF)[ \t]+(?:原参照先|参照先)[ \t]*==[ \t]*(?:"场上"|"对方场上")[^\r\n]*\r?\n""" +
                """(?:$SAFE_BRANCH_LINE_FIELD){0,4}?[ \t]*搜索范围[ \t]*=[ \t]*)5\b""" +
                """|((?:原参照先|参照先)[ \t]*=[ \t]*(?:"场上"|场上|"对方场上"|对方场上)[ \t]*\r?\n""" +
                """(?:$SAFE_BRANCH_LINE_FIELD){0,4}?[ \t]*搜索范围[ \t]*=[ \t]*)5\b""",
        )

    private val SEARCH_RANGE_5_BEFORE_FIELD =
        Regex(
            """([ \t]*搜索范围[ \t]*=[ \t]*)5([ \t]*\r?\n(?:$SAFE_BRANCH_LINE_FIELD){0,3}?""" +
                """[ \t]*(?:原参照先|参照先)[ \t]*=[ \t]*(?:"场上"|场上|"对方场上"|对方场上)[ \t]*(?:\r?\n|$))""",
        )

    private val CURVAL_CURRENT_FIELD_FUNC =
        Regex("""@当前场上[ \t]*,[ \t]*决斗者[^\r\n]*\r?\n[\s\S]*?(?=\r?\n@怪兽数\b)""")

    private val CURVAL_MONSTER_COUNT_FUNC =
        Regex("""@怪兽数[ \t]*,[ \t]*决斗者[^\r\n]*\r?\n[\s\S]*?(?=\r?\n(?:;―+[\r\n]+)?@当前魔陷\b)""")

    private val LEGACY_EMZ_TAIL =
        Regex("""(?:\r?\n)*;<<MB_EMZ_TAIL_BEGIN>>[\s\S]*?;<<MB_EMZ_TAIL_END>>[ \t]*\r?\n?""")

    private val EQUIP_OFFSET_6_CHECK = Regex("""\b装备到[ \t]*>=[ \t]*6\b""")
    private val EQUIP_OFFSET_6_SUB = Regex("""\b装备到[ \t]*-=[ \t]*6\b""")

    private val COMBAT_CARD_SET_5 =
        Regex("""((?:自己|对方)_战斗卡片[ \t]*(?:=|==|!=)[ \t]*)5\b""")

    private val COMBAT_CARD_VARSET_5 =
        Regex("""(VARSET[ \t]+(?:自己|对方)_战斗卡片[ \t]*,[ \t]*)5\b""")

    private val COMBAT_CARD_DYNAMIC_5 =
        Regex("""(GETVAR\(@"%[^%"]+%_战斗卡片"\)[ \t]*(?:==|!=)[ \t]*)5\b""")

    private val COMBAT_CARD_SETVAR_5 =
        Regex("""(SETVAR[ \t]+@"%[^%"]+%_战斗卡片"[ \t]*,[ \t]*)5\b""")

    // 08 专用自愈围栏清理正则
    private val EMZ_EX_HOIST_BLOCK =
        Regex(
            """^[ \t]*;<<MB_INS:EMZ_EX_HOIST>>\r?\n[\s\S]*?^[ \t]*;<<MB_INS_END:EMZ_EX_HOIST>>[ \t]*\r?\n?""",
            RegexOption.MULTILINE,
        )
    private val EMZ_SP_HOIST_BLOCK =
        Regex(
            """^[ \t]*;<<MB_INS:EMZ_SP_HOIST>>\r?\n[\s\S]*?^[ \t]*;<<MB_INS_END:EMZ_SP_HOIST>>[ \t]*\r?\n?""",
            RegexOption.MULTILINE,
        )

    private val EMZ_EX_PLACE_V1V2 =
        Regex(
            """(?:卡片召唤先[ \t]*=[ \t]*当前场上\(决斗者\)[ \t]*\r?\n)?""" +
                """L_EMZ_SLOT[ \t]*=[ \t]*-1[\s\S]*?SETVAR[ \t]+@"%决斗者%_MZ_言发:\{召唤先\}",[ \t]*L_EMZ_GENH[ \t]*\r?\nENDIF""",
        )
    private val EMZ_EX_PLACE_ORIG =
        Regex("""(?:卡片召唤先[ \t]*=[ \t]*当前场上\(决斗者\)[ \t]*\r?\n)?召唤先[ \t]*=[ \t]*当前场上\(决斗者\)""")

    private val EMZ_SP_PLACE_V1V2 =
        Regex(
            """(?:卡片召唤先[ \t]*=[ \t]*当前场上\(召唤者\)[ \t]*\r?\n)?""" +
                """L_EMZ_SLOT[ \t]*=[ \t]*-1[\s\S]*?SETVAR[ \t]+@"%召唤者%_MZ_言发:\{召唤先\}",[ \t]*L_EMZ_GENH[ \t]*\r?\nENDIF""",
        )
    private val EMZ_SP_PLACE_ORIG =
        Regex("""(?:卡片召唤先[ \t]*=[ \t]*当前场上\(召唤者\)[ \t]*\r?\n)?召唤先[ \t]*=[ \t]*当前场上\(召唤者\)""")

    private val EMZ_SP_MZ_INIT_BLOCK =
        Regex(
            """^([ \t]*SETVAR[ \t]+@"%召唤者%_MZ_所有:召唤先",[^\r\n]+\r?\n[\s\S]*?SETVAR[ \t]+@"%召唤者%_MZ_表:召唤先",[ \t]*1[ \t]*\r?\n[ \t]*ENDIF)""",
            RegexOption.MULTILINE,
        )

    private val EMZ_TARGET_ENDINGS =
        listOf(
            "deck.erh",
            "98.デュエル用現在値.erb",
            "08.カード移動系汎用.erb",
            "07.カード装備汎用.erb",
            "10.カード攻撃力上昇汎用.erb",
            "40.カード戦闘関連.erb",
            "00.カードフィルタ.erb",
            "00.exカードフィルタ.erb",
            "50.カードフィルタext.erb",
            "04.カード選択汎用.erb",
            "20.カード除去汎用.erb",
            "21.カード除去汎用_adv.erb",
            "02.カード墓地送り関連.erb",
            "97_2.戦闘,除去ui関連.erb",
            "30.ターン進行.erb",
            "99.汎用処理いろいろ.erb",
            "11.チェーン関連.erb",
            "21.カード誘発効果.erb",
            "duel.erb",
            "duel_enemy_turn.erb",
            "duel_enemy_rutin.erb",
            "97.デュエルui関連（盤面）.erb",
            "97.デュエルui関連(盤面).erb",
            "97.デュエルui関連（カード）.erb",
            "97.デュエルui関連(カード）.erb",
            "97.デュエルui関連(カード).erb",
            "01.融合汎用.erb",
            "02.儀式汎用.erb",
            "03.エクシーズ汎用.erb",
            "04.シンクロ汎用.erb",
            "07.マキシマム汎用.erb",
        )

    fun isEmzTargetPath(pathLower: String): Boolean {
        if (pathLower.contains("31.情報更新") && pathLower.endsWith(".erb")) return true
        if (pathLower.contains("32.情報更新") && pathLower.endsWith(".erb")) return true
        return EMZ_TARGET_ENDINGS.any { ending ->
            if (ending == "duel.erb") {
                pathLower == "duel.erb" || pathLower.endsWith("/duel.erb")
            } else {
                pathLower.endsWith(ending)
            }
        }
    }

    fun patchIfNeeded(
        pathLower: String,
        text: String,
    ): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, EMZ_PATCH_TAG)) return text
        val sep = EraDuelPatchBase.lineSep(text)
        val cleanText = OLD_EMZ_TAG_LINE.replace(text, "")
        val patched =
            when {
                pathLower.endsWith("deck.erh") -> patchDeckErh(cleanText)
                pathLower.endsWith("98.デュエル用現在値.erb") -> patchCurValEmz(cleanText, sep)
                pathLower.endsWith("08.カード移動系汎用.erb") -> patchCardMoveEmz(cleanText, sep)
                pathLower.endsWith("07.カード装備汎用.erb") -> patchEquipEmz(cleanText)
                pathLower.endsWith("10.カード攻撃力上昇汎用.erb") -> patchStatChangeEmz(cleanText)
                pathLower.endsWith("40.カード戦闘関連.erb") -> patchBattleEmz(cleanText)
                pathLower.endsWith("00.カードフィルタ.erb") -> patchFieldSearchRange(cleanText)
                pathLower.endsWith("00.exカードフィルタ.erb") -> patchExFilterEmz(cleanText)
                pathLower.endsWith("50.カードフィルタext.erb") -> patchFieldSearchRange(cleanText)
                pathLower.endsWith("04.カード選択汎用.erb") -> patchCardSelectEmz(cleanText)
                pathLower.endsWith("20.カード除去汎用.erb") -> patchRemovalEmz(cleanText)
                pathLower.endsWith("21.カード除去汎用_adv.erb") -> patchRemovalAdvEmz(cleanText)
                pathLower.endsWith("02.カード墓地送り関連.erb") -> patchGraveSendEmz(cleanText)
                pathLower.endsWith("97_2.戦闘,除去ui関連.erb") -> patchBattleUiEmz(cleanText)
                pathLower.contains("31.情報更新") && pathLower.endsWith(".erb") -> patchLoadup31Emz(cleanText)
                pathLower.contains("32.情報更新") && pathLower.endsWith(".erb") -> patchLoadup32VarEmz(cleanText, sep)
                pathLower.endsWith("30.ターン進行.erb") -> patchTurnProgressEmz(cleanText, sep)
                pathLower.endsWith("99.汎用処理いろいろ.erb") -> patchCommonUtilEmz(cleanText, sep)
                pathLower.endsWith("11.チェーン関連.erb") -> patchChainEmz(cleanText)
                pathLower.endsWith("21.カード誘発効果.erb") -> patchTriggerEmz(cleanText)
                pathLower == "duel.erb" || pathLower.endsWith("/duel.erb") -> patchDuelMainEmz(cleanText)
                pathLower.endsWith("duel_enemy_turn.erb") -> patchEnemyTurnEmz(cleanText)
                pathLower.endsWith("duel_enemy_rutin.erb") -> patchEnemyRutinEmz(cleanText)
                pathLower.endsWith("97.デュエルui関連（盤面）.erb") || pathLower.endsWith("97.デュエルui関連(盤面).erb") ->
                    patchBoardUiEmz(cleanText, sep)
                pathLower.endsWith("97.デュエルui関連（カード）.erb") ||
                    pathLower.endsWith("97.デュエルui関連(カード）.erb") ||
                    pathLower.endsWith("97.デュエルui関連(カード).erb") ->
                    patchCardUiEmz(cleanText)
                pathLower.endsWith("01.融合汎用.erb") -> patchFusionEmz(cleanText)
                pathLower.endsWith("02.儀式汎用.erb") -> patchRitualEmz(cleanText)
                pathLower.endsWith("03.エクシーズ汎用.erb") -> patchXyzEmz(cleanText)
                pathLower.endsWith("04.シンクロ汎用.erb") -> patchSynchroEmz(cleanText)
                pathLower.endsWith("07.マキシマム汎用.erb") -> patchMaximumEmz(cleanText)
                else -> return text
            }
        val upgradedFromLegacyTag = cleanText != text
        if (patched == cleanText && !upgradedFromLegacyTag) return text
        return EraDuelPatchBase.prependVersionTag(patched, EMZ_PATCH_TAG, sep)
    }

    // =========================================================================
    // 1. DECK.ERH：怪兽区全配列扩容 6 → 8（魔陷保持 6 不变）
    // =========================================================================
    private fun patchDeckErh(text: String): String {
        if (!text.contains("自己_场上") || !text.contains("对方_场上")) return text
        val sep = EraDuelPatchBase.lineSep(text)
        return text.split(Regex("""\r?\n""")).joinToString(sep) { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith(";")) {
                line
            } else {
                val commentIdx = line.indexOf(';')
                val code = if (commentIdx >= 0) line.substring(0, commentIdx) else line
                val comment = if (commentIdx >= 0) line.substring(commentIdx) else ""
                val nextCode = DECK_ERH_MONSTER_DIM.replace(code) { mr -> "${mr.groupValues[1]}8" }
                nextCode + comment
            }
        }
    }

    // =========================================================================
    // 2. 98.デュエル用現在値.ERB：当前场上(满返7) + 怪兽数(兼容公式) + EX 槽/Extra Link/动态上限工具
    // =========================================================================
    private fun patchCurValEmz(
        text: String,
        sep: String,
    ): String {
        if (!text.contains("@当前场上") || !text.contains("@怪兽数")) return text
        var out = LEGACY_EMZ_TAIL.replace(text, "")

        out =
            EraDuelPatchBase.replaceFirst(out, CURVAL_CURRENT_FIELD_FUNC) {
                EMZ_CURRENT_FIELD_ERB.replace("\n", sep) + sep + sep
            }
        out =
            EraDuelPatchBase.replaceFirst(out, CURVAL_MONSTER_COUNT_FUNC) {
                EMZ_MONSTER_COUNT_ERB.replace("\n", sep) + sep + sep
            }
        out =
            EraDuelPatchBase.transformFunctionBody(out, "装备判定") { body ->
                var b = EQUIP_OFFSET_6_CHECK.replace(body, "装备到 >= 10")
                b = EQUIP_OFFSET_6_SUB.replace(b, "装备到 -= 10")
                b
            }

        val tail = EMZ_CURVAL_HELPERS_ERB.replace("\n", sep)
        out = out.trimEnd('\r', '\n') + sep + sep + tail + sep
        return out
    }

    // =========================================================================
    // 3. 08.カード移動系汎用.ERB：EX/SP 召唤彻底闭环 + V1/V2 原地自愈
    // =========================================================================
    private fun patchCardMoveEmz(
        text: String,
        sep: String,
    ): String {
        var out = text
        if (out.contains("@CARD_EX_SUMMON")) {
            out = patchCardExSummonFunc(out, sep)
        }
        if (out.contains("@CARD_SP_SUMMON")) {
            out = patchCardSpSummonFunc(out, sep)
        }
        if (out.contains("@CARD_SET_MOVE_NEW")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_SET_MOVE_NEW") { body ->
                    var b = expandMonsterLoopsInBody(body)
                    // V1 自愈：立刻修复 `> >= 10`
                    b = b.replace("> >= 10", ">= 10").replace(">>= 10", ">= 10")
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*(?:==|!=)[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*,[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*<[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*<=[ \t]*)4\b""").replace(b) { "${it.groupValues[1]}6" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*)>[ \t]*5\b""").replace(b) { "${it.groupValues[1]}>= 10" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*>=[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*-[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*\+[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到[ \t]*>=[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到[ \t]*-[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到[ \t]*\+[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到[ \t]*<=[ \t]*)4\b""").replace(b) { "${it.groupValues[1]}6" }
                    b = Regex("""(装备到[ \t]*(?:==|!=|=)[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b
                }
        }
        return out
    }

    private fun patchCardExSummonFunc(
        text: String,
        sep: String,
    ): String {
        // 1) 剥离旧 EMZ_EX_HOIST 再重注最新块（支持 V1/V2 原地自愈）
        var out = EMZ_EX_HOIST_BLOCK.replace(text, "")
        val hoistCode =
            """#DIM DYNAMIC L_EMZ_OLD
#DIM DYNAMIC L_EMZ_X
#DIM DYNAMIC L_EMZ_GEN
#DIM DYNAMIC L_EMZ_JOU
#DIM DYNAMIC L_EMZ_GENH
#DIM DYNAMIC L_EMZ_SLOT
#DIM DYNAMIC L_EMZ_CID
; EMZ 预置字段原子搬运（防止 LINSUMMON/XYZSUMMON/FUSSUMMON/SYNSUMMON 写入主区或哨兵7后错槽丢失）
L_EMZ_OLD = 当前场上(决斗者)
L_EMZ_X = -1
L_EMZ_GEN = 0
L_EMZ_JOU = 0
L_EMZ_GENH = 0
IF INRANGE(L_EMZ_OLD, 0, 7) && GETVAR(@"%决斗者%_场上:{L_EMZ_OLD}") == -1
	L_EMZ_X = GETVAR(@"%决斗者%_MZ_Ｘ:{L_EMZ_OLD}")
	L_EMZ_GEN = GETVAR(@"%决斗者%_MZ_汎数:{L_EMZ_OLD}")
	L_EMZ_JOU = GETVAR(@"%决斗者%_MZ_条達:{L_EMZ_OLD}")
	L_EMZ_GENH = GETVAR(@"%决斗者%_MZ_言发:{L_EMZ_OLD}")
	SETVAR @"%决斗者%_MZ_Ｘ:{L_EMZ_OLD}", -1
	SETVAR @"%决斗者%_MZ_汎数:{L_EMZ_OLD}", 0
	SETVAR @"%决斗者%_MZ_条達:{L_EMZ_OLD}", 0
	SETVAR @"%决斗者%_MZ_言发:{L_EMZ_OLD}", 0
ENDIF"""
        out =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = out,
                funcName = "CARD_EX_SUMMON",
                insId = "EMZ_EX_HOIST",
                body = hoistCode,
                sep = sep,
            )

        out =
            EraDuelPatchBase.transformFunctionBody(out, "CARD_EX_SUMMON") { body ->
                var b = body
                val hasMaxFlag = b.contains("极限中")
                val maxCond = if (hasMaxFlag) " && 极限中 == 0" else ""

                // 2) 自愈 V1/V2 误写的 `地点` → 真实参数名 `选择卡片`
                b =
                    b.replace(
                        """L_EMZ_CID = (地点 >= 0) ? GETVAR(@"%决斗者%_额外卡组:{地点}") # 0""",
                        """L_EMZ_CID = (选择卡片 >= 0) ? GETVAR(@"%决斗者%_额外卡组:{选择卡片}") # 0""",
                    )

                // 3) 满场送墓改判（原版兼容）
                if (!b.contains("L_EMZ_SLOT == -1")) {
                    val fullFieldRegex =
                        Regex("""^([ \t]*)IF[ \t]+怪兽数\(决斗者\)[ \t]*>=[ \t]*5([^\r\n]*)\r?\n""", RegexOption.MULTILINE)
                    b =
                        EraDuelPatchBase.replaceFirst(b, fullFieldRegex) { mr ->
                            val ind = mr.groupValues[1]
                            val extra = mr.groupValues[2]
                            """${ind}L_EMZ_SLOT = -1
${ind}IF 出处 == "额外卡组"$maxCond
$ind	L_EMZ_CID = (选择卡片 >= 0) ? GETVAR(@"%决斗者%_额外卡组:{选择卡片}") # 0
$ind	CALL MISTBELL_RESOLVE_EX_SLOT(决斗者, L_EMZ_CID)
$ind	L_EMZ_SLOT = RESULT
${ind}ENDIF
${ind}IF 怪兽数(决斗者) >= 5 && L_EMZ_SLOT == -1$extra
""".replace("\n", sep)
                        }
                }

                // 满主区送墓时只允许送走主区 0..4，防止误送 EX 槽 5/6
                if (!b.contains("效果条件固定:4 = 4")) {
                    val fullGyCallRegex =
                        Regex(
                            """^([ \t]*)(CALL[ \t]+CARD_ADD_GY_(?:BASIC|ADV)\(决斗者[ \t]*,[ \t]*"场上"[^\r\n]*\))""",
                            RegexOption.MULTILINE,
                        )
                    b =
                        EraDuelPatchBase.replaceFirst(b, fullGyCallRegex) { mr ->
                            val ind = mr.groupValues[1]
                            val call = mr.groupValues[2]
                            """${ind}效果条件固定:0 = 0
${ind}效果条件固定:1 = 1
${ind}效果条件固定:2 = 2
${ind}效果条件固定:3 = 3
${ind}效果条件固定:4 = 4
$ind$call""".replace("\n", sep)
                        }
                }

                // 4) 落位核心：传 予定卡片_ID + 严格同步 `卡片召唤先 = 召唤先` + 写回预置 MZ_*
                val placeBody =
                    """L_EMZ_SLOT = -1
IF 出处 == "额外卡组"$maxCond
	CALL MISTBELL_RESOLVE_EX_SLOT(决斗者, 予定卡片_ID)
	L_EMZ_SLOT = RESULT
ENDIF
IF L_EMZ_SLOT != -1
	召唤先 = L_EMZ_SLOT
ELSE
	召唤先 = 当前场上(决斗者)
ENDIF
卡片召唤先 = 召唤先
IF INRANGE(召唤先, 0, 6)
	SIF L_EMZ_X >= 0
		SETVAR @"%决斗者%_MZ_Ｘ:{召唤先}", L_EMZ_X
	SIF L_EMZ_GEN != 0
		SETVAR @"%决斗者%_MZ_汎数:{召唤先}", L_EMZ_GEN
	SIF L_EMZ_JOU != 0
		SETVAR @"%决斗者%_MZ_条達:{召唤先}", L_EMZ_JOU
	SIF L_EMZ_GENH != 0
		SETVAR @"%决斗者%_MZ_言发:{召唤先}", L_EMZ_GENH
ENDIF"""
                b =
                    EraDuelPatchBase.replaceOrUpdateRep(
                        text = b,
                        id = "EMZ_EX_PLACE",
                        sep = sep,
                        newBody = placeBody,
                        fallbackAnchors = arrayOf(EMZ_EX_PLACE_V1V2, EMZ_EX_PLACE_ORIG),
                    )

                b = Regex("""(召唤先[ \t]*>=[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                b = Regex("""(召唤先[ \t]*==[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                b
            }
        return out
    }

    private fun patchCardSpSummonFunc(
        text: String,
        sep: String,
    ): String {
        // 1) 剥离旧 EMZ_SP_HOIST 再重注支持 `反转旗帜 == 1` 的新版块
        var out = EMZ_SP_HOIST_BLOCK.replace(text, "")
        val hasReverseFlag =
            Regex("""@CARD_SP_SUMMON\([^\r\n]*反转旗帜""").containsMatchIn(out) ||
                out.contains("IF 反转旗帜 == 1")
        val sideResolveLines =
            if (hasReverseFlag) {
                """IF 反转旗帜 == 1
	IF 决斗者 == "自己"
		L_EMZ_SIDE = 对方
	ELSE
		L_EMZ_SIDE = 自己
	ENDIF
ELSE
	L_EMZ_SIDE = %决斗者%
ENDIF"""
            } else {
                "L_EMZ_SIDE = %决斗者%"
            }

        val hoistCode =
            """#DIM DYNAMIC L_EMZ_OLD
#DIM DYNAMIC L_EMZ_X
#DIM DYNAMIC L_EMZ_GEN
#DIM DYNAMIC L_EMZ_JOU
#DIM DYNAMIC L_EMZ_GENH
#DIM DYNAMIC L_EMZ_SLOT
#DIM DYNAMIC L_EMZ_CID
#DIMS DYNAMIC L_EMZ_SIDE
$sideResolveLines
L_EMZ_OLD = 当前场上(L_EMZ_SIDE)
L_EMZ_X = -1
L_EMZ_GEN = 0
L_EMZ_JOU = 0
L_EMZ_GENH = 0
IF INRANGE(L_EMZ_OLD, 0, 7) && GETVAR(@"%L_EMZ_SIDE%_场上:{L_EMZ_OLD}") == -1
	L_EMZ_X = GETVAR(@"%L_EMZ_SIDE%_MZ_Ｘ:{L_EMZ_OLD}")
	L_EMZ_GEN = GETVAR(@"%L_EMZ_SIDE%_MZ_汎数:{L_EMZ_OLD}")
	L_EMZ_JOU = GETVAR(@"%L_EMZ_SIDE%_MZ_条達:{L_EMZ_OLD}")
	L_EMZ_GENH = GETVAR(@"%L_EMZ_SIDE%_MZ_言发:{L_EMZ_OLD}")
	SETVAR @"%L_EMZ_SIDE%_MZ_Ｘ:{L_EMZ_OLD}", -1
	SETVAR @"%L_EMZ_SIDE%_MZ_汎数:{L_EMZ_OLD}", 0
	SETVAR @"%L_EMZ_SIDE%_MZ_条達:{L_EMZ_OLD}", 0
	SETVAR @"%L_EMZ_SIDE%_MZ_言发:{L_EMZ_OLD}", 0
ENDIF"""
        out =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = out,
                funcName = "CARD_SP_SUMMON",
                insId = "EMZ_SP_HOIST",
                body = hoistCode,
                sep = sep,
            )

        out =
            EraDuelPatchBase.transformFunctionBody(out, "CARD_SP_SUMMON") { body ->
                var b = body
                val srcVar = if (b.contains("执行出处")) "执行出处" else "出处"
                val maxCond = if (b.contains("极限中")) " && 极限中 == 0" else ""

                // 2) 落位核心：传 予定卡片_ID + 严格同步 `卡片召唤先 = 召唤先` + 写回预置 MZ_*
                val placeBody =
                    """L_EMZ_SLOT = -1
IF $srcVar == "额外卡组"$maxCond
	CALL MISTBELL_RESOLVE_EX_SLOT(召唤者, 予定卡片_ID)
	L_EMZ_SLOT = RESULT
ENDIF
IF L_EMZ_SLOT != -1
	召唤先 = L_EMZ_SLOT
ELSE
	召唤先 = 当前场上(召唤者)
ENDIF
卡片召唤先 = 召唤先
IF INRANGE(召唤先, 0, 6)
	SIF L_EMZ_X >= 0
		SETVAR @"%召唤者%_MZ_Ｘ:{召唤先}", L_EMZ_X
	SIF L_EMZ_GEN != 0
		SETVAR @"%召唤者%_MZ_汎数:{召唤先}", L_EMZ_GEN
	SIF L_EMZ_JOU != 0
		SETVAR @"%召唤者%_MZ_条達:{召唤先}", L_EMZ_JOU
	SIF L_EMZ_GENH != 0
		SETVAR @"%召唤者%_MZ_言发:{召唤先}", L_EMZ_GENH
ENDIF"""
                b =
                    EraDuelPatchBase.replaceOrUpdateRep(
                        text = b,
                        id = "EMZ_SP_PLACE",
                        sep = sep,
                        newBody = placeBody,
                        fallbackAnchors = arrayOf(EMZ_SP_PLACE_V1V2, EMZ_SP_PLACE_ORIG),
                    )

                // 3) 保护 MZ_所有..MZ_表 写槽块：满场时 召唤先 == 7，严禁污染哨兵槽 7
                if (!b.contains("EMZ_SP_MZ_GUARD")) {
                    b =
                        EraDuelPatchBase.replaceFirst(b, EMZ_SP_MZ_INIT_BLOCK) { mr ->
                            val indented =
                                mr.groupValues[1]
                                    .lines()
                                    .joinToString("\n") { line -> if (line.isEmpty()) "" else "\t$line" }
                            EraDuelPatchBase.repBlock(
                                id = "EMZ_SP_MZ_GUARD",
                                body = "IF INRANGE(召唤先, 0, 6)\n$indented\nENDIF",
                                sep = sep,
                            )
                        }
                }

                // 4) 放行主区满 5 怪时从额外卡组特召落入 EX 槽（原版写的是 IF 怪兽数(召唤者) >= 5）
                b =
                    Regex("""^([ \t]*IF[ \t]+怪兽数\(召唤者\)[ \t]*>=[ \t]*5)(?![ \t]*&&[ \t]*L_EMZ_SLOT)""", RegexOption.MULTILINE)
                        .replace(b) { "${it.groupValues[1]} && L_EMZ_SLOT == -1" }

                b = Regex("""(召唤先[ \t]*>=[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                b = Regex("""(召唤先[ \t]*==[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                b
            }
        return out
    }

    // =========================================================================
    // 4. 07.カード装備汎用.ERB：对方装备偏移 +6 → +10
    // =========================================================================
    private fun patchEquipEmz(text: String): String {
        var out = text
        out =
            EraDuelPatchBase.transformFunctionBody(out, "CARD_EQUIP_ADV") { body ->
                var b = Regex("""(选择卡片[ \t]*\+[ \t]*)6\b""").replace(body) { "${it.groupValues[1]}10" }
                b = Regex("""(装备对象[ \t]*\+[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                b = Regex("""(选择卡片（CS）[ \t]*\+[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                b = Regex("""(地点[ \t]*\+[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                b
            }
        out =
            EraDuelPatchBase.transformFunctionBody(out, "CARD_EQUIP_CHECK") { body ->
                var b = Regex("""(地点[ \t]*\+[ \t]*)6\b""").replace(body) { "${it.groupValues[1]}10" }
                b = Regex("""(装备到[ \t]*>=[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                b = Regex("""(装备到[ \t]*-[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                b
            }
        return out
    }

    // =========================================================================
    // 5. 10.カード攻撃力上昇汎用.ERB：动态区域循环自愈为 MISTBELL_EMZ_LOOP_MAX(参照先)
    // =========================================================================
    private fun patchStatChangeEmz(text: String): String {
        var out = text
        for (fn in listOf("STATCHANGE_BASIC", "STATCHANGE_OTHER", "STATCHANGE_EFFECT")) {
            if (out.contains("@$fn")) {
                out = EraDuelPatchBase.transformFunctionBody(out, fn) { expandMonsterLoopsInBody(it) }
            }
        }
        return out
    }

    // =========================================================================
    // 6. 40.カード戦闘関連.ERB：战斗哨兵 5→7 + 攻击地点 0..6 + 攻击校验 0..7
    // =========================================================================
    private fun patchBattleEmz(text: String): String {
        var out = text
        out = COMBAT_CARD_SET_5.replace(out) { "${it.groupValues[1]}7" }
        out = COMBAT_CARD_VARSET_5.replace(out) { "${it.groupValues[1]}7" }
        out = COMBAT_CARD_DYNAMIC_5.replace(out) { "${it.groupValues[1]}7" }
        out = COMBAT_CARD_SETVAR_5.replace(out) { "${it.groupValues[1]}7" }
        out =
            Regex("""(INRANGE[ \t]*\([ \t]*(?:攻击先|攻击元|战斗地点[^\r\n,)]*)[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                .replace(out) { "${it.groupValues[1]}6${it.groupValues[2]}" }
        out =
            Regex("""((?:攻击先|攻击元|自己_战斗卡片|对方_战斗卡片)[ \t]*<[ \t]*)5\b""")
                .replace(out) { "${it.groupValues[1]}7" }
        out =
            Regex("""((?:攻击先|攻击元)[ \t]*(?:==|!=)[ \t]*)5\b""")
                .replace(out) { "${it.groupValues[1]}7" }
        if (out.contains("@CARD_CHECK_ATK_ABLE")) {
            out = EraDuelPatchBase.transformFunctionBody(out, "CARD_CHECK_ATK_ABLE") { expandMonsterLoopsInBody(it) }
        }
        return out
    }

    // =========================================================================
    // 7/9. 精确场上搜索范围 5→7（严禁跨分支误改魔陷，并自愈 V1 已误改的魔陷 7→5）
    // =========================================================================
    private fun patchFieldSearchRange(text: String): String {
        var out =
            HEAL_ST_SEARCH_RANGE_7_AFTER.replace(text) { mr ->
                val prefix = mr.groupValues[1].ifEmpty { mr.groupValues[2] }
                "${prefix}5"
            }
        out =
            HEAL_ST_SEARCH_RANGE_7_BEFORE.replace(out) { mr ->
                "${mr.groupValues[1]}5${mr.groupValues[2]}"
            }
        out =
            FIELD_SEARCH_RANGE_5.replace(out) { mr ->
                val prefix = mr.groupValues[1].ifEmpty { mr.groupValues[2] }
                "${prefix}7"
            }
        out =
            SEARCH_RANGE_5_BEFORE_FIELD.replace(out) { mr ->
                "${mr.groupValues[1]}7${mr.groupValues[2]}"
            }
        return out
    }

    // =========================================================================
    // 8. 00.EXカードフィルタ.ERB：场上搜索范围 5→7 + 手卡L 0..6 + 魔_装 5→7
    // =========================================================================
    private fun patchExFilterEmz(text: String): String {
        var out = patchFieldSearchRange(text)
        out =
            Regex("""(INRANGE[ \t]*\([ \t]*选择卡片:カウンタC[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                .replace(out) { "${it.groupValues[1]}6${it.groupValues[2]}" }
        out = Regex("""(魔_装:カウンタ"\)[ \t]*==[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        out = Regex("""((?:自己|对方)_魔_装:カウンタ[ \t]*==[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        return out
    }

    // =========================================================================
    // 10. 04.カード選択汎用.ERB：@CARD_SELECT 0..6 / 2000..2006
    // =========================================================================
    private fun patchCardSelectEmz(text: String): String {
        if (!text.contains("@CARD_SELECT")) return text
        return EraDuelPatchBase.transformFunctionBody(text, "CARD_SELECT") { body ->
            var b =
                Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                    .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
            b =
                Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""")
                    .replace(b) { "${it.groupValues[1]}2006${it.groupValues[2]}" }
            b
        }
    }

    // =========================================================================
    // 11/12. 20.カード除去汎用.ERB & 21.カード除去汎用_ADV.ERB（含全体怪兽除去 0..7 精准补漏）
    // =========================================================================
    private fun patchRemovalEmz(text: String): String {
        var out = expandMonsterLoopsInBody(text)
        out = expandRemovalMonsterLoops(out)
        out =
            Regex("""(CASE[ \t]+"自动处理"[\s\S]{0,400}?IF[ \t]+地点[ \t]*==[ \t]*)5\b""")
                .replace(out) { "${it.groupValues[1]}7" }
        return out
    }

    private fun patchRemovalAdvEmz(text: String): String {
        var out = expandMonsterLoopsInBody(text)
        out = expandRemovalMonsterLoops(out)
        return out
    }

    /**
     * 专用于 20/21 除去汎用：将调 `CARD_REMOVAL_ABLE` / `CARD_REMOVAL_AFTERMATH` 且不含魔陷/墓地标志
     * （`,1)` / `,2)` / `魔选择卡片` / `对魔选择卡片` / `魔陷`）的怪兽区 `FOR ..., 0, 5` 精准扩为 `0, 7`。
     */
    private fun expandRemovalMonsterLoops(body: String): String {
        val sep = EraDuelPatchBase.lineSep(body)
        val lines = body.split(Regex("""\r?\n""")).toMutableList()
        var i = 0
        while (i < lines.size) {
            val m = FOR_0_5_OR_7_LINE.find(lines[i])
            if (m != null && m.groupValues[2] == "5") {
                val endIdx = findMatchingNextLine(lines, i)
                if (endIdx > i) {
                    val slice = lines.subList(i, endIdx + 1).joinToString("\n")
                    val callsRemoval =
                        slice.contains("CARD_REMOVAL_ABLE(") || slice.contains("CARD_REMOVAL_AFTERMATH(")
                    val isSpellTrapOrGy =
                        REMOVAL_NON_MONSTER_ARG.containsMatchIn(slice) ||
                            slice.contains("魔选择卡片") ||
                            slice.contains("对魔选择卡片") ||
                            slice.contains("墓选择卡片") ||
                            slice.contains("对墓选择卡片") ||
                            slice.contains("\"魔陷\"") ||
                            slice.contains("_魔陷") ||
                            slice.contains("_魔_")
                    if (callsRemoval && !isSpellTrapOrGy) {
                        lines[i] = "${m.groupValues[1]}7${m.groupValues[3]}"
                    }
                }
            }
            i++
        }
        return lines.joinToString(sep)
    }

    // =========================================================================
    // 13. 02.カード墓地送り関連.ERB
    // =========================================================================
    private fun patchGraveSendEmz(text: String): String {
        var out = patchFieldSearchRange(text)
        if (out.contains("@CARD_HYPER_ZONE")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_HYPER_ZONE") { body ->
                    Regex("""(CASE[ \t]+0[ \t]*\r?\n[ \t]*RETURNF[ \t]+)5\b""")
                        .replace(body) { "${it.groupValues[1]}6" }
                }
        }
        return out
    }

    // =========================================================================
    // 14. 97_2.戦闘,除去UI関連.ERB：@CARD_SUMINFO_2 0..7
    // =========================================================================
    private fun patchBattleUiEmz(text: String): String {
        if (!text.contains("@CARD_SUMINFO_2")) return text
        return EraDuelPatchBase.transformFunctionBody(text, "CARD_SUMINFO_2") { body ->
            expandMonsterLoopsInBody(body)
        }
    }

    // =========================================================================
    // 15. 31.情報更新(Loadup)（兼容原生版 + LOADUP_REWRITE_ERB 极速版）
    // =========================================================================
    private fun patchLoadup31Emz(text: String): String {
        var out = patchFieldSearchRange(text)
        out = expandMonsterLoopsInBody(out)
        return out
    }

    // =========================================================================
    // 16. 32.情報更新(Loadup) _VAR.ERB（兼容原生版 + LOADUP_VAR_REWRITE_ERB 极速版）
    // =========================================================================
    private fun patchLoadup32VarEmz(
        text: String,
        sep: String,
    ): String {
        var out = text

        if (out.contains("@RESET_CONT_EFFECT")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RESET_CONT_EFFECT") { body ->
                    var b = expandLoadup32ResetEffectLoops(body)
                    // 魔_装 哨兵 5→7、对手偏移 6→10、己方上限 <=4 → <=6
                    b = Regex("""((?:自己|对方)_魔_装:カウンタ[ \t]*(?:=|==|!=)[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(SETVAR[ \t]+@"%[^%"]+%_魔_装:カウンタ"[ \t]*,[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(GETVAR\(@"%[^%"]+%_魔_装:カウンタ"\)[ \t]*(?:==|!=)[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(装备到地点[ \t]*>=[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到地点[ \t]*-[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""(装备到地点[ \t]*<=[ \t]*)4\b""").replace(b) { "${it.groupValues[1]}6" }

                    // 战斗卡片哨兵 5→7
                    b = COMBAT_CARD_SET_5.replace(b) { "${it.groupValues[1]}7" }
                    b = COMBAT_CARD_DYNAMIC_5.replace(b) { "${it.groupValues[1]}7" }
                    b = COMBAT_CARD_SETVAR_5.replace(b) { "${it.groupValues[1]}7" }

                    // 使用不可区域来源 设置地点 <=4 → <=6（10..14 魔陷来源不变）
                    b = Regex("""(设置地点[ \t]*<=[ \t]*)4\b""").replace(b) { "${it.groupValues[1]}6" }
                    b
                }
        }

        if (out.contains("@RESET_CONT_BASIC")) {
            out = EraDuelPatchBase.transformFunctionBody(out, "RESET_CONT_BASIC") { expandMonsterLoopsInBody(it) }
        }
        if (out.contains("@RESET_CONT_ATK")) {
            out = EraDuelPatchBase.transformFunctionBody(out, "RESET_CONT_ATK") { expandMonsterLoopsInBody(it) }
        }
        if (out.contains("@RESET_CONT_NEGATE")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RESET_CONT_NEGATE") { body ->
                    val isMergedFastNegate =
                        body.contains("自己_场上:カウンタ") &&
                            body.contains("自己_魔陷:カウンタ") &&
                            body.contains("对方_场上:カウンタ") &&
                            body.contains("对方_魔陷:カウンタ")
                    if (isMergedFastNegate) {
                        EMZ_RESET_CONT_NEGATE_BODY.replace("\n", sep) + sep
                    } else {
                        expandMonsterLoopsInBody(body)
                    }
                }
        }
        return out
    }

    /** `@RESET_CONT_EFFECT` 专用深度配对循环扩展：空槽清零循环 0..8（含哨兵7），其余纯场上循环 0..7。 */
    private fun expandLoadup32ResetEffectLoops(body: String): String {
        val sep = EraDuelPatchBase.lineSep(body)
        val lines = body.split(Regex("""\r?\n""")).toMutableList()
        var i = 0
        while (i < lines.size) {
            val m = FOR_0_5_OR_7_LINE.find(lines[i])
            if (m != null) {
                val endIdx = findMatchingNextLine(lines, i)
                if (endIdx > i) {
                    val slice = lines.subList(i, endIdx + 1).joinToString("\n")
                    val isMonsterResetLoop =
                        (slice.contains("_MZ_表:") || slice.contains("_MZ_Ｘ:")) && !slice.contains("_魔陷:")
                    val isMonsterOnlyLoop =
                        (slice.contains("_场上:") || slice.contains("_MZ_")) &&
                            !slice.contains("_魔陷:") && !slice.contains("_魔_")
                    val target =
                        when {
                            isMonsterResetLoop -> "8"
                            isMonsterOnlyLoop -> "7"
                            else -> null
                        }
                    if (target != null) {
                        lines[i] = "${m.groupValues[1]}$target${m.groupValues[3]}"
                    }
                }
            }
            i++
        }
        return lines.joinToString(sep)
    }

    // =========================================================================
    // 17. 30.ターン進行.ERB：GAMELOADUP 哨兵 7 + 场上循环 0..7
    // =========================================================================
    private fun patchTurnProgressEmz(
        text: String,
        sep: String,
    ): String {
        var out = text
        if (out.contains("@CARD_GAMELOADUP")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_GAMELOADUP") { body ->
                    var b = COMBAT_CARD_SET_5.replace(body) { "${it.groupValues[1]}7" }
                    b = COMBAT_CARD_VARSET_5.replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(VARSET[ \t]+(?:自己|对方)_魔_装[ \t]*,[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    if (!b.contains("自己_战斗卡片 = 7") || !b.contains("VARSET 自己_魔_装, 7")) {
                        val initSentinel =
                            "自己_战斗卡片 = 7\n对方_战斗卡片 = 7\nVARSET 自己_魔_装, 7\nVARSET 对方_魔_装, 7\n"
                                .replace("\n", sep)
                        b =
                            if (Regex("""^[ \t]*RETURN\b""", RegexOption.MULTILINE).containsMatchIn(b)) {
                                EraDuelPatchBase.replaceFirst(b, Regex("""^([ \t]*RETURN\b)""", RegexOption.MULTILINE)) {
                                    initSentinel + it.groupValues[1]
                                }
                            } else {
                                b.trimEnd('\r', '\n') + sep + initSentinel
                            }
                    }
                    b
                }
        }
        for (fn in listOf("CARD_STARTUP", "REACTION_EFFECT", "RESET_FIELD_CONDITION", "CARD_END_AUTOMATE")) {
            if (out.contains("@$fn")) {
                out = EraDuelPatchBase.transformFunctionBody(out, fn) { expandMonsterLoopsInBody(it) }
            }
        }
        return out
    }

    // =========================================================================
    // 18. 99.汎用処理いろいろ.ERB
    // =========================================================================
    private fun patchCommonUtilEmz(
        text: String,
        sep: String,
    ): String {
        var out = text

        if (out.contains("@SET_FIELD_INFO")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "SET_FIELD_INFO") { body ->
                    Regex("""^([ \t]*)SIF[ \t]+地点[ \t]*==[ \t]*5\b""", RegexOption.MULTILINE)
                        .replace(body) {
                            "${it.groupValues[1]}SIF 地点 < 0 || 地点 >= 7 || (区域 == \"魔陷\" && 地点 >= 5)"
                        }
                }
        }

        if (out.contains("@CAT_CHECK")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CAT_CHECK") { body ->
                    Regex("""(地点[ \t]*==[ \t]*)5\b""").replace(body) { "(${it.groupValues[1]}7 || 地点 < 0)" }
                }
        }
        if (out.contains("@GET_FIGHT_CAT")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "GET_FIGHT_CAT") { body ->
                    var b = COMBAT_CARD_SET_5.replace(body) { "${it.groupValues[1]}7" }
                    b = Regex("""(==[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b
                }
        }
        if (out.contains("@BATTLE_SETUP")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "BATTLE_SETUP") { body ->
                    var b = COMBAT_CARD_SET_5.replace(body) { "${it.groupValues[1]}7" }
                    b = COMBAT_CARD_VARSET_5.replace(b) { "${it.groupValues[1]}7" }
                    b = COMBAT_CARD_SETVAR_5.replace(b) { "${it.groupValues[1]}7" }
                    b
                }
        }
        for (fn in listOf("CARD_ELEMENT_SELECT", "CARD_TYPE_SELECT")) {
            if (out.contains("@$fn")) {
                out =
                    EraDuelPatchBase.transformFunctionBody(out, fn) { body ->
                        Regex("""(!=[ \t]*)5\b""").replace(body) { "${it.groupValues[1]}7" }
                    }
            }
        }
        if (out.contains("@RESRICT_FIELD")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RESRICT_FIELD") { body ->
                    var b = expandMonsterLoopsInBody(body)
                    b = Regex("""(汎数:[^"\r\n]+"[ \t]*,[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""(MZ_汎数:[^=\r\n]*=[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b
                }
        }

        if (out.contains("@CARD_SS_CHECK")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_SS_CHECK") { body ->
                    var b = expandMonsterLoopsInBody(body)
                    val cidExpr =
                        when {
                            b.contains("卡片_ID") -> "卡片_ID"
                            b.contains("卡片ID") -> "卡片ID"
                            else -> "0"
                        }
                    val zoneExpr =
                        when {
                            b.contains("区域") -> "区域"
                            b.contains("参照先") -> "参照先"
                            else -> "\"\""
                        }
                    val sifFull =
                        Regex(
                            """^([ \t]*)SIF[ \t]+怪兽数\(([^)\r\n]+)\)[ \t]*>=[ \t]*5([^\r\n]*)\r?\n([ \t]*RETURN[ \t]+1\b[^\r\n]*)""",
                            RegexOption.MULTILINE,
                        )
                    b =
                        sifFull.replace(b) { mr ->
                            val ind = mr.groupValues[1]
                            val sideExpr = mr.groupValues[2].trim()
                            val extra = mr.groupValues[3]
                            val retLine = mr.groupValues[4].trim()
                            """${ind}IF 怪兽数($sideExpr) >= 5$extra
$ind	IF $zoneExpr == "额外卡组"
$ind		CALL MISTBELL_RESOLVE_EX_SLOT($sideExpr, $cidExpr)
$ind		SIF RESULT == -1
$ind			$retLine
$ind	ELSE
$ind		$retLine
$ind	ENDIF
${ind}ENDIF""".replace("\n", sep)
                        }
                    val ifFull =
                        Regex(
                            """^([ \t]*)IF[ \t]+怪兽数\(([^)\r\n]+)\)[ \t]*>=[ \t]*5([^\r\n]*)\r?\n""" +
                                """([ \t]*RETURN[ \t]+1\b[^\r\n]*)\r?\n[ \t]*ENDIF""",
                            RegexOption.MULTILINE,
                        )
                    b =
                        ifFull.replace(b) { mr ->
                            val ind = mr.groupValues[1]
                            val sideExpr = mr.groupValues[2].trim()
                            val extra = mr.groupValues[3]
                            val retLine = mr.groupValues[4].trim()
                            """${ind}IF 怪兽数($sideExpr) >= 5$extra
$ind	IF $zoneExpr == "额外卡组"
$ind		CALL MISTBELL_RESOLVE_EX_SLOT($sideExpr, $cidExpr)
$ind		SIF RESULT == -1
$ind			$retLine
$ind	ELSE
$ind		$retLine
$ind	ENDIF
${ind}ENDIF""".replace("\n", sep)
                        }
                    b
                }
        }

        for (fn in listOf("CARD_ATK_CHECK", "SPECIAL_EFFECT_RUN", "FIELD_INFO_COUNT", "FIELD_INFO_COUNT_SAME")) {
            if (out.contains("@$fn")) {
                out = EraDuelPatchBase.transformFunctionBody(out, fn) { expandMonsterLoopsInBody(it) }
            }
        }

        if (out.contains("@ENSLAVE_RELEASE")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "ENSLAVE_RELEASE") { body ->
                    var b =
                        body
                            .replace("MATCH(自己_MZ_束缚, -1) == 5", "MATCH(自己_MZ_束缚, -1) == VARSIZE(\"自己_MZ_束缚\")")
                            .replace("MATCH(对方_MZ_束缚, -1) == 5", "MATCH(对方_MZ_束缚, -1) == VARSIZE(\"对方_MZ_束缚\")")
                    b = expandMonsterLoopsInBody(b)
                    b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                    b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*20[ \t]*,[ \t]*)(?:24|25)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}26${it.groupValues[2]}" }
                    b
                }
        }

        if (out.contains("@CARD_KANPRINT")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_KANPRINT") { body ->
                    var b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                            .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                    b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}2006${it.groupValues[2]}" }
                    b
                }
        }

        return out
    }

    // =========================================================================
    // 19. 11.チェーン関連.ERB
    // =========================================================================
    private fun patchChainEmz(text: String): String {
        var out = patchFieldSearchRange(text)
        out = expandMonsterLoopsInBody(out)
        if (out.contains("@FINAL_SUMMON_TARGET")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "FINAL_SUMMON_TARGET") { body ->
                    Regex("""(\bRETURNF[ \t]+)5\b""").replace(body) { "${it.groupValues[1]}7" }
                }
        }
        return out
    }

    // =========================================================================
    // 20. 21.カード誘発効果.ERB
    // =========================================================================
    private fun patchTriggerEmz(text: String): String {
        var out = expandMonsterLoopsInBody(text)
        if (out.contains("@CARD_SUBSTEFFECT")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_SUBSTEFFECT") { body ->
                    Regex("""(INRANGE[ \t]*\([ \t]*选择卡片[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                        .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                }
        }
        return out
    }

    // =========================================================================
    // 21. DUEL.ERB：$INPUT_LOOP 战斗卡片哨兵 5 → 7
    // =========================================================================
    private fun patchDuelMainEmz(text: String): String {
        var out = COMBAT_CARD_SET_5.replace(text) { "${it.groupValues[1]}7" }
        out = COMBAT_CARD_VARSET_5.replace(out) { "${it.groupValues[1]}7" }
        return out
    }

    // =========================================================================
    // 22. DUEL_ENEMY_TURN.ERB（兼容原生版 + FAST_ENEMY_TURN_REWRITE_ERB 极速版）
    // =========================================================================
    private fun patchEnemyTurnEmz(text: String): String {
        var out = patchFieldSearchRange(text)
        out = expandMonsterLoopsInBody(out)
        out = Regex("""(攻击元_探索済地点[ \t]*,[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        out = Regex("""(攻击元_補正无し攻击力[ \t]*,[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        out = Regex("""(VARSET[ \t]+(?:攻击元|攻击先)[ \t]*,[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        out = Regex("""((?:攻击元|攻击先)[ \t]*(?:=|==|!=|<)[ \t]*)5\b""").replace(out) { "${it.groupValues[1]}7" }
        return out
    }

    // =========================================================================
    // 23. DUEL_ENEMY_RUTIN.ERB（全 8 段精确场上升级，零误伤魔陷/等级循环）
    // =========================================================================
    private fun patchEnemyRutinEmz(text: String): String {
        var out = patchFieldSearchRange(text)
        out = expandMonsterLoopsInBody(out)

        out =
            Regex(
                """(INRANGE[ \t]*\([ \t]*(?:地点|参照值A|攻击元|攻击先|选择卡片|战斗地点\([^)]*\))[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""",
            ).replace(out) { "${it.groupValues[1]}6${it.groupValues[2]}" }
        out =
            Regex(
                """(INRANGE[ \t]*\([ \t]*(?:地点|选择卡片|参照值A)[ \t]*,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""",
            ).replace(out) { "${it.groupValues[1]}2006${it.groupValues[2]}" }

        if (out.contains("@ENEMY_RUTIN_SOZAI")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "ENEMY_RUTIN_SOZAI") { body ->
                    Regex("""(SIF[ \t]+怪兽数\("对方"\)[ \t]*>=[ \t]*5)(?![ \t]*&&[ \t]*!EX空位判定)""")
                        .replace(body) { "${it.groupValues[1]} && !EX空位判定(\"对方\")" }
                }
        }
        return out
    }

    // =========================================================================
    // 24. 97.デュエルUI関連（盤面）.ERB：按钮范围 2000..2006 / 5000..5006（兼容原版 2005/5005）
    // =========================================================================
    private fun patchBoardUiEmz(
        text: String,
        sep: String,
    ): String {
        var out = text
        if (out.contains("@DUEL_PLAYER_UI")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "DUEL_PLAYER_UI") { body ->
                    var b =
                        Regex("""(INRANGE[ \t]*\([ \t]*RESULT[ \t]*,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""")
                            .replace(body) { "${it.groupValues[1]}2006${it.groupValues[2]}" }
                    b =
                        Regex("""(INRANGE[ \t]*\([ \t]*RESULT[ \t]*,[ \t]*5000[ \t]*,[ \t]*)(?:5004|5005)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}5006${it.groupValues[2]}" }
                    b
                }
        }
        val boardMidAnchor = Regex("""^([ \t]*PRINTL[ \t]+─{10,}[ \t]*\r?\n)""", RegexOption.MULTILINE)
        if (out.contains("@DIPLAY_BOARD") && !out.contains("EMZ_TEXT_BAR")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "DIPLAY_BOARD") { body ->
                    EraDuelPatchBase.replaceFirst(body, boardMidAnchor) { mr ->
                        mr.groupValues[1] +
                            EraDuelPatchBase.insBlock(
                                "EMZ_TEXT_BAR",
                                "PRINT  [EX-L] \n" +
                                    "IF 自己_场上:5 > 0\n\tPRINTBUTTON \"[2005:己EX左]\", 2005\n" +
                                    "ELSEIF 对方_场上:5 > 0\n\tPRINTBUTTON \"[5005:敌EX左]\", 5005\n" +
                                    "ELSE\n\tPRINT (空)\nENDIF\n" +
                                    "PRINT   |   [EX-R] \n" +
                                    "IF 自己_场上:6 > 0\n\tPRINTBUTTON \"[2006:己EX右]\", 2006\n" +
                                    "ELSEIF 对方_场上:6 > 0\n\tPRINTBUTTON \"[5006:敌EX右]\", 5006\n" +
                                    "ELSE\n\tPRINT (空)\nENDIF\nPRINTL",
                                "",
                                sep,
                            )
                    }
                }
        }
        return out
    }

    // =========================================================================
    // 25. 97.デュエルUI関連（カード）.ERB：MZ_束缚 0..6/20..26 + 魔_装 7/10..16
    // =========================================================================
    private fun patchCardUiEmz(text: String): String {
        var out = text
        if (out.contains("@CARD_UI_FIELD")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_UI_FIELD") { body ->
                    var b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]*束缚[^,\r\n]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                            .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                    b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]*束缚[^,\r\n]*,[ \t]*20[ \t]*,[ \t]*)(?:24|25)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}26${it.groupValues[2]}" }
                    b
                }
        }
        if (out.contains("@CARD_UI_MAGIC")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "CARD_UI_MAGIC") { body ->
                    var b = Regex("""(魔_装:[^"\r\n]+"[ \t]*\)[ \t]*(?:!=|==)[ \t]*)5\b""").replace(body) { "${it.groupValues[1]}7" }
                    b = Regex("""(装备先[ \t]*(?:!=|==)[ \t]*)5\b""").replace(b) { "${it.groupValues[1]}7" }
                    b = Regex("""((?:装备先|装备到)[ \t]*>=[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b = Regex("""((?:装备先|装备到)[ \t]*-[ \t]*)6\b""").replace(b) { "${it.groupValues[1]}10" }
                    b =
                        Regex("""(INRANGE[ \t]*\([ \t]*(?:装备先|装备到)[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                    b
                }
        }
        return out
    }

    // =========================================================================
    // 26. 五大汎用召唤 + 极限召唤（01融合 / 02仪式 / 03超量 / 04同调 / 07极限）
    // =========================================================================
    private fun patchFusionEmz(text: String): String {
        if (!text.contains("@FUSCAN")) return text
        return EraDuelPatchBase.transformFunctionBody(text, "FUSCAN") { body ->
            Regex("""(SIF[ \t]+怪兽数\(决斗者\)[ \t]*>=[ \t]*5)(?![ \t]*&&[ \t]*!EX空位判定)""")
                .replace(body) { "${it.groupValues[1]} && !EX空位判定(决斗者)" }
        }
    }

    private fun patchRitualEmz(text: String): String {
        var out = text
        if (out.contains("@RITSUMMON")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RITSUMMON") { body ->
                    Regex("""(INRANGE[ \t]*\([ \t]*选择卡片:素材数[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                        .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                }
        }
        if (out.contains("@RITCAN")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RITCAN") { body ->
                    var b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                            .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
                    b =
                        Regex("""(INRANGE[ \t]*\([^,\r\n]+,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""")
                            .replace(b) { "${it.groupValues[1]}2006${it.groupValues[2]}" }
                    b =
                        Regex("""MATCH\(对方_场上[ \t]*,[ \t]*-1\)[ \t]*<=[ \t]*1""")
                            .replace(b, "当前场上(\"对方\") >= 5")
                    b
                }
        }
        if (out.contains("@RIT_SHORI")) {
            out =
                EraDuelPatchBase.transformFunctionBody(out, "RIT_SHORI") { body ->
                    Regex("""(效果条件固定[ \t]*<=[ \t]*)5\b""").replace(body) { "${it.groupValues[1]}6" }
                }
        }
        return out
    }

    private fun patchXyzEmz(text: String): String {
        if (!text.contains("@XYZSUMMON")) return text
        return EraDuelPatchBase.transformFunctionBody(text, "XYZSUMMON") { body ->
            Regex("""(INRANGE[ \t]*\([ \t]*选择卡片:素材数[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                .replace(body) { "${it.groupValues[1]}6${it.groupValues[2]}" }
        }
    }

    private fun patchSynchroEmz(text: String): String {
        var out = expandMonsterLoopsInBody(text)
        out =
            Regex("""(INRANGE[ \t]*\([ \t]*(?:选择卡片[^,\r\n]*|手卡卡片[^,\r\n]*|素材地点[^,\r\n]*)[ \t]*,[ \t]*0[ \t]*,[ \t]*)(?:4|5)([ \t]*\))""")
                .replace(out) { "${it.groupValues[1]}6${it.groupValues[2]}" }
        out =
            Regex(
                """(INRANGE[ \t]*\([ \t]*(?:选择卡片[^,\r\n]*|手卡卡片[^,\r\n]*|素材地点[^,\r\n]*)""" +
                    """[ \t]*,[ \t]*2000[ \t]*,[ \t]*)(?:2004|2005)([ \t]*\))""",
            ).replace(out) { "${it.groupValues[1]}2006${it.groupValues[2]}" }
        return out
    }

    private fun patchMaximumEmz(text: String): String {
        if (!text.contains("@MAXSUMMON")) return text
        return EraDuelPatchBase.transformFunctionBody(text, "MAXSUMMON") { body ->
            expandMonsterLoopsInBody(body)
        }
    }

    // =========================================================================
    // 基于 FOR/NEXT 深度配对的精准场上循环扩展器（天然支持嵌套 + 动态区域安全 + V1/V2 自愈）
    // =========================================================================
    private fun findMatchingNextLine(
        lines: List<String>,
        forLineIdx: Int,
    ): Int {
        var depth = 0
        for (k in forLineIdx until lines.size) {
            if (k > forLineIdx && NEXT_FUNC_HEADER_LINE.containsMatchIn(lines[k])) {
                return -1
            }
            val code = lines[k].substringBefore(';')
            if (ANY_FOR_OPEN_LINE.containsMatchIn(code)) {
                depth++
            } else if (ANY_NEXT_CLOSE_LINE.containsMatchIn(code)) {
                depth--
                if (depth == 0) return k
            }
        }
        return -1
    }

    private fun expandMonsterLoopsInBody(body: String): String {
        val sep = EraDuelPatchBase.lineSep(body)
        val lines = body.split(Regex("""\r?\n""")).toMutableList()
        var i = 0
        while (i < lines.size) {
            val m = FOR_0_5_OR_7_LINE.find(lines[i])
            if (m != null) {
                val endIdx = findMatchingNextLine(lines, i)
                if (endIdx > i) {
                    val slice = lines.subList(i, endIdx + 1).joinToString("\n")
                    val dynZoneMatch = DYNAMIC_ZONE_VAR_REGEX.find(slice)
                    val curBound = m.groupValues[2]

                    if (dynZoneMatch != null) {
                        // 1) 动态区域共用循环（如 10.STATCHANGE_* / 20.除去 / 99.FIELD_INFO_COUNT）：
                        //    绝不写死 7！统一升级/自愈为动态 MISTBELL_EMZ_LOOP_MAX(参照先/区域)！
                        val zoneVar = dynZoneMatch.groupValues[1]
                        lines[i] = "${m.groupValues[1]}MISTBELL_EMZ_LOOP_MAX($zoneVar)${m.groupValues[3]}"
                    } else {
                        val touchesMonster =
                            slice.contains("_场上") ||
                                slice.contains("_MZ_") ||
                                slice.contains("\", \"场上\"") ||
                                slice.contains("\",\"场上\"") ||
                                slice.contains("CARD_ATK_CHECK") ||
                                slice.contains("ENEMY_RUTIN_ATK") ||
                                slice.contains("ENEMY_RUTIN_CHANGE_POSE")
                        val touchesSpellTrap =
                            slice.contains("_魔陷") ||
                                slice.contains("_魔_") ||
                                slice.contains("\", \"魔陷\"") ||
                                slice.contains("\",\"魔陷\"")

                        if (touchesMonster && !touchesSpellTrap && curBound == "5") {
                            lines[i] = "${m.groupValues[1]}7${m.groupValues[3]}"
                        } else if (touchesSpellTrap && curBound == "7") {
                            // 自愈：万一 V1/V2 曾误改过含魔陷的循环为 7，强制拉回 5 防越界！
                            lines[i] = "${m.groupValues[1]}5${m.groupValues[3]}"
                        }
                    }
                }
            }
            i++
        }
        return lines.joinToString(sep)
    }

    // =========================================================================
    // 嵌入式 ERB 源码块（全部通过 Emuera 编译器规则校验：#FUNCTION 零 TRYCALLFORM）
    // =========================================================================

    private const val EMZ_CURRENT_FIELD_ERB = """@当前场上,决斗者
#FUNCTION
#DIMS DYNAMIC 决斗者
SELECTCASE 决斗者
CASE "自己"
	SIF 自己_场上:2 == -1
		RETURNF 2
	SIF 自己_场上:1 == -1
		RETURNF 1
	SIF 自己_场上:3 == -1
		RETURNF 3
	SIF 自己_场上:0 == -1
		RETURNF 0
	SIF 自己_场上:4 == -1
		RETURNF 4
CASE "对方"
	SIF 对方_场上:2 == -1
		RETURNF 2
	SIF 对方_场上:1 == -1
		RETURNF 1
	SIF 对方_场上:3 == -1
		RETURNF 3
	SIF 对方_场上:0 == -1
		RETURNF 0
	SIF 对方_场上:4 == -1
		RETURNF 4
ENDSELECT
; EMZ 规范：主怪兽区 0..4 全满时返回空哨兵槽 7（绝不返回 0 覆盖 0 号位！）
RETURNF 7"""

    private const val EMZ_MONSTER_COUNT_ERB = """@怪兽数,决斗者
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC L_I
#DIM DYNAMIC L_MAIN
#DIM DYNAMIC L_EX
L_MAIN = 0
L_EX = 0
IF 决斗者 == "自己"
	FOR L_I, 0, 5
		SIF 自己_场上:L_I != -1
			L_MAIN += 1
	NEXT
	SIF 自己_场上:5 != -1
		L_EX += 1
	SIF 自己_场上:6 != -1
		L_EX += 1
ELSE
	FOR L_I, 0, 5
		SIF 对方_场上:L_I != -1
			L_MAIN += 1
	NEXT
	SIF 对方_场上:5 != -1
		L_EX += 1
	SIF 对方_场上:6 != -1
		L_EX += 1
ENDIF
; 4000+ 单卡兼容公式：主区满5返5；主区空但EX有怪返EX数(禁直攻)；主区1..4有空位返MIN(主+EX, 4)放行5+1=6怪同场
SIF L_MAIN >= 5
	RETURNF 5
SIF L_MAIN == 0 && L_EX > 0
	RETURNF L_EX
RETURNF MIN(L_MAIN + L_EX, 4)"""

    private const val EMZ_CURVAL_HELPERS_ERB = """;<<MB_EMZ_TAIL_BEGIN>>
;====================================================================
; 真·共享双 EX 怪兽区核心判定（槽 5=左EX, 槽 6=右EX, 槽 7=空哨兵）
;====================================================================
; 动态区域循环安全上限：仅 "场上"/"对方场上" 返回 7，魔陷及其他区域一律返回 5（永不越界）
@MISTBELL_EMZ_LOOP_MAX(ARGS_ZONE)
#FUNCTION
#DIMS DYNAMIC ARGS_ZONE
SIF ARGS_ZONE == "场上" || ARGS_ZONE == "对方场上"
	RETURNF 7
RETURNF 5

@全场怪兽数(决斗者)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC L_I
#DIM DYNAMIC L_CNT
L_CNT = 0
IF 决斗者 == "自己"
	FOR L_I, 0, 7
		SIF 自己_场上:L_I != -1
			L_CNT += 1
	NEXT
ELSE
	FOR L_I, 0, 7
		SIF 对方_场上:L_I != -1
			L_CNT += 1
	NEXT
ENDIF
RETURNF L_CNT

; 纯变量读取的 EX 空槽判定（#FUNCTION 合法，绝不调用 TRYCALLFORM）
; 允许双EX == 0：常规大师规则（己方未占 EX 时，优先抢 5 再抢 6；已占 1 个则返 -1）
; 允许双EX == 1：Extra Link 解锁态（己方已占 1 个 EX 且另一槽双方皆空时，返回另一空 EX 槽）
@当前EX空槽(决斗者, 允许双EX = 0)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 允许双EX
#DIM DYNAMIC L_FREE_5
#DIM DYNAMIC L_FREE_6
#DIM DYNAMIC L_OWN_5
#DIM DYNAMIC L_OWN_6
L_FREE_5 = (自己_场上:5 == -1 && 对方_场上:5 == -1) ? 1 # 0
L_FREE_6 = (自己_场上:6 == -1 && 对方_场上:6 == -1) ? 1 # 0
IF 决斗者 == "自己"
	L_OWN_5 = (自己_场上:5 != -1) ? 1 # 0
	L_OWN_6 = (自己_场上:6 != -1) ? 1 # 0
ELSE
	L_OWN_5 = (对方_场上:5 != -1) ? 1 # 0
	L_OWN_6 = (对方_场上:6 != -1) ? 1 # 0
ENDIF
IF L_OWN_5 == 0 && L_OWN_6 == 0
	SIF L_FREE_5 == 1
		RETURNF 5
	SIF L_FREE_6 == 1
		RETURNF 6
	RETURNF -1
ENDIF
IF 允许双EX >= 1
	SIF L_OWN_5 == 1 && L_FREE_6 == 1
		RETURNF 6
	SIF L_OWN_6 == 1 && L_FREE_5 == 1
		RETURNF 5
ENDIF
RETURNF -1

@EX空位判定(决斗者, 允许双EX = 0)
#FUNCTION
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 允许双EX
SIF 当前EX空槽(决斗者, 允许双EX) != -1
	RETURNF 1
RETURNF 0

; Extra Link 5+2 解锁校验（普通函数，合法使用 TRYCALLFORM）：
; 条件：己方恰好已占 1 个 EX 槽且另一 EX 槽双方皆空 + 已占 EX 槽为连接怪 + 己方场上连接怪 >= 2 + 待召唤卡为连接怪
@MISTBELL_CHECK_EXTRA_LINK(决斗者, 予定卡片_ID = 0)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 予定卡片_ID
#DIM DYNAMIC L_EX_SLOT
#DIM DYNAMIC L_EX_CID
#DIM DYNAMIC L_I
#DIM DYNAMIC L_CID
#DIM DYNAMIC L_LINK_CNT

SIF 当前EX空槽(决斗者, 1) == -1
	RETURN 0
IF 予定卡片_ID > 0
	VARSET RESULT
	TRYCALLFORM CARD_{予定卡片_ID}("种类")
	SIF RESULT != 连接
		RETURN 0
ENDIF

L_EX_SLOT = -1
IF 决斗者 == "自己"
	IF 自己_场上:5 > 0 && 自己_场上:5 != 使用不可区域
		L_EX_SLOT = 5
		L_EX_CID = 自己_场上:5
	ELSEIF 自己_场上:6 > 0 && 自己_场上:6 != 使用不可区域
		L_EX_SLOT = 6
		L_EX_CID = 自己_场上:6
	ENDIF
ELSE
	IF 对方_场上:5 > 0 && 对方_场上:5 != 使用不可区域
		L_EX_SLOT = 5
		L_EX_CID = 对方_场上:5
	ELSEIF 对方_场上:6 > 0 && 对方_场上:6 != 使用不可区域
		L_EX_SLOT = 6
		L_EX_CID = 对方_场上:6
	ENDIF
ENDIF
SIF L_EX_SLOT == -1
	RETURN 0

VARSET RESULT
TRYCALLFORM CARD_{L_EX_CID}("种类")
SIF RESULT != 连接
	RETURN 0

L_LINK_CNT = 0
FOR L_I, 0, 7
	IF 决斗者 == "自己"
		L_CID = 自己_场上:L_I
	ELSE
		L_CID = 对方_场上:L_I
	ENDIF
	SIF L_CID <= 0 || L_CID == 使用不可区域
		CONTINUE
	VARSET RESULT
	TRYCALLFORM CARD_{L_CID}("种类")
	SIF RESULT == 连接
		L_LINK_CNT += 1
NEXT
SIF L_LINK_CNT >= 2
	RETURN 1
RETURN 0

; 统一解析本次从额外卡组召唤可落入的共享 EX 槽（返回 5 / 6，不可落入返回 -1）
@MISTBELL_RESOLVE_EX_SLOT(决斗者, 予定卡片_ID = 0)
#DIMS DYNAMIC 决斗者
#DIM DYNAMIC 予定卡片_ID
#DIM DYNAMIC L_SLOT
L_SLOT = 当前EX空槽(决斗者, 0)
SIF L_SLOT != -1
	RETURN L_SLOT
CALL MISTBELL_CHECK_EXTRA_LINK(决斗者, 予定卡片_ID)
IF RESULT == 1
	L_SLOT = 当前EX空槽(决斗者, 1)
	SIF L_SLOT != -1
		RETURN L_SLOT
ENDIF
RETURN -1
;<<MB_EMZ_TAIL_END>>"""

    private const val EMZ_RESET_CONT_NEGATE_BODY = """#DIM DYNAMIC カウンタ

FOR カウンタ, 0, 7
	IF 自己_场上:カウンタ == -1
		自己_MZ_无效:カウンタ = 0
		自己_MZ_发无:カウンタ = 0
	ELSE
		SIF 自己_MZ_无效:カウンタ == 3
			自己_MZ_无效:カウンタ = 0
		SIF 自己_MZ_发无:カウンタ == 3
			自己_MZ_发无:カウンタ = 0
	ENDIF
	IF 对方_场上:カウンタ == -1
		对方_MZ_无效:カウンタ = 0
		对方_MZ_发无:カウンタ = 0
	ELSE
		SIF 对方_MZ_无效:カウンタ == 3
			对方_MZ_无效:カウンタ = 0
		SIF 对方_MZ_发无:カウンタ == 3
			对方_MZ_发无:カウンタ = 0
	ENDIF
	IF カウンタ < 5
		IF 自己_魔陷:カウンタ == -1
			自己_魔_无效:カウンタ = 0
		ELSE
			SIF 自己_魔_无效:カウンタ == 3
				自己_魔_无效:カウンタ = 0
		ENDIF
		SIF 自己_魔_发无:カウンタ == 3
			自己_魔_发无:カウンタ = 0
		IF 对方_魔陷:カウンタ == -1
			对方_魔_无效:カウンタ = 0
		ELSE
			SIF 对方_魔_无效:カウンタ == 3
				对方_魔_无效:カウンタ = 0
		ENDIF
		SIF 对方_魔_发无:カウンタ == 3
			对方_魔_发无:カウンタ = 0
	ENDIF
NEXT
RETURN 0"""
}
