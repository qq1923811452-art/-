@file:Suppress("MagicNumber", "ReturnCount", "LongMethod")

package com.mistbell.tavern.v3.feature.era.ocg

import com.mistbell.tavern.v3.feature.era.duel.EraDuelPatchBase

/**
 * eraOCG2 三大新 UI 专用非侵入 ERB 协议补丁器（纯 `;<<MB_INS:...>>` / `;<<MB_REP:...>>` 围栏注入，零逻辑覆写，新老版本通用）
 * + `xonFont.ERB` 无头模式字体报错静默补丁：
 * 1. `01.接触調教.ERB` / `02.カード調教.ERB`：在 `$INPUT_LOOP` 装配好 `TARGET` 后发射 `@OCG|REACT|STATE|...`，退出时发射 `@OCG|REACT|END`；
 * 2. `MORNING_EVENTS/MORNING_COMMUNICATION.ERB`：发射 `@OCG|MORNING|BEGIN/STATE/END`（读取安全数字索引 `TFLAG:5/70/109`, `FLAG:2015`）；
 * 3. `COMF350*.ERB` 等推倒脚本：发射 `@OCG|PUSHDOWN|BEGIN/STATE/END`（读取 `TFLAG:5/70/109`, `FLAG:2015`, `STR:1350`）；
 * 4. `xonFont.ERB`：跳过 headless `CHKFONT` 返回 0 触发的 `フォント読み込み失敗` 打印，保留 `RETURN 0` 安全回退。
 *
 * 所有辅助函数集中定义于 `MISTBELL_OCG_DUEL_FAST.ERB`（使用 `GETNUM` 安全查表，永不报未定义符号错误）。
 */
internal object EraOcgScenePatcher {
    private const val REACT_TAG = ";MISTBELL_OCG_REACT_SCENE_V2"
    private const val MORNING_TAG = ";MISTBELL_OCG_MORNING_SCENE_V1"
    private const val PUSHDOWN_TAG = ";MISTBELL_OCG_PUSHDOWN_SCENE_V1"
    private const val XONFONT_TAG = ";MISTBELL_OCG_XONFONT_V1"
    private const val DISPLAY_IMAGE_TAG = ";MISTBELL_OCG_DISPLAY_IMAGE_V1"

    private val MORNING_INPUT_ANCHOR = Regex("""^([ \t]*)(B?INPUT\b[^\r\n]*)""", RegexOption.MULTILINE)
    private val FUNC_RETURN_ANCHOR = Regex("""^([ \t]*)(RETURN\b[^\r\n]*)""", RegexOption.MULTILINE)
    private val REACT_STATUS_ANCHOR =
        Regex("""^([ \t]*)(CALL[ \t]+SHOW_STATUS\b[^\r\n]*)""", RegexOption.MULTILINE)
    private val REACT_USERCOM_ANCHOR =
        Regex("""^([ \t]*)(CALL[ \t]+SHOW_USERCOM\b[^\r\n]*)""", RegexOption.MULTILINE)
    private val FONT_FAIL_PRINT_REGEX =
        Regex(
            """^([ \t]*)(PRINT[A-Z]*[ \t]+[^\r\n]*(?:フォント読[み]?込[み]?失敗|font\s*フォルダを(?:确认|確認))[^\r\n]*)""",
            RegexOption.MULTILINE,
        )
    private val TITLE_ENUMFILES_ANCHOR =
        Regex(
            """^([ \t]*)(TOTAL[ \t]*=[ \t]*ENUMFILES\("RESOURCES/Title",[ \t]*"TITLE_\*\.\*",[ \t]*0\)[ \t]*)$""",
            RegexOption.MULTILINE,
        )
    private val TITLE_LEAK_PRINT_REGEX =
        Regex(
            """^([ \t]*)(PRINT[A-Z]*[ \t]+[^\r\n]*leak of title image[^\r\n]*)""",
            setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
        )

    fun isCardReactErbPath(pathLower: String): Boolean =
        pathLower.endsWith("01.接触調教.erb") ||
            pathLower.endsWith("02.カード調教.erb") ||
            (pathLower.contains("接触調教") && pathLower.endsWith(".erb"))

    fun isMorningEventErbPath(pathLower: String): Boolean =
        pathLower.endsWith("morning_communication.erb") ||
            (pathLower.contains("morning_events/") && pathLower.endsWith(".erb"))

    fun isPushdownErbPath(pathLower: String): Boolean =
        (pathLower.contains("comf350") && pathLower.endsWith(".erb")) ||
            pathLower.endsWith("押し倒し.erb") ||
            pathLower.endsWith("推倒.erb")

    fun isXonFontErbPath(pathLower: String): Boolean =
        pathLower.endsWith("/xonfont.erb") ||
            pathLower == "xonfont.erb" ||
            (pathLower.contains("xonfont") && pathLower.endsWith(".erb"))

    fun isDisplayImageErbPath(pathLower: String): Boolean =
        pathLower.endsWith("03.display_image.erb") ||
            pathLower.endsWith("/display_image.erb")

    fun patchCardReactErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, REACT_TAG)) return text
        val targetFunc =
            when {
                text.contains("@CARD_REACT") -> "CARD_REACT"
                text.contains("@CARD_EROTICS") -> "CARD_EROTICS"
                else -> return text
            }
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        var injectedState = false
        out =
            EraDuelPatchBase.transformFunctionBody(out, targetFunc) { body ->
                var stateSeq = 0
                val stateAnchor =
                    when {
                        REACT_STATUS_ANCHOR.containsMatchIn(body) -> REACT_STATUS_ANCHOR
                        REACT_USERCOM_ANCHOR.containsMatchIn(body) -> REACT_USERCOM_ANCHOR
                        MORNING_INPUT_ANCHOR.containsMatchIn(body) -> MORNING_INPUT_ANCHOR
                        else -> null
                    }
                var next =
                    if (stateAnchor != null) {
                        injectedState = true
                        stateAnchor.replace(body) { mr ->
                            stateSeq++
                            val indent = mr.groupValues[1]
                            EraDuelPatchBase.insBlock(
                                "OCG_REACT_STATE_$stateSeq",
                                "CALL MISTBELL_OCG_EMIT_REACT_TARGET(TARGET)",
                                indent,
                                sep,
                            ) + mr.value
                        }
                    } else {
                        body
                    }
                var retSeq = 0
                next =
                    FUNC_RETURN_ANCHOR.replace(next) { mr ->
                        retSeq++
                        val indent = mr.groupValues[1]
                        EraDuelPatchBase.insBlock(
                            "OCG_REACT_END_$retSeq",
                            "PRINTL @OCG|REACT|END",
                            indent,
                            sep,
                        ) + mr.value
                    }
                next
            }

        if (!injectedState) {
            out =
                EraDuelPatchBase.injectAfterFunctionHeader(
                    text = out,
                    funcName = targetFunc,
                    insId = "OCG_REACT_FUNC_BEGIN",
                    body = "CALL MISTBELL_OCG_EMIT_REACT_TARGET(TARGET)",
                    sep = sep,
                )
        }
        return EraDuelPatchBase.prependVersionTag(out, REACT_TAG, sep)
    }

    fun patchMorningEventErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, MORNING_TAG)) return text
        val targetFunc =
            when {
                text.contains("@MORNING_COMMUNICATION") -> "MORNING_COMMUNICATION"
                text.contains("@MORNING_EVENT") -> "MORNING_EVENT"
                else -> return text
            }
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        out =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = out,
                funcName = targetFunc,
                insId = "OCG_MORNING_BEGIN",
                body = "CALL MISTBELL_OCG_EMIT_MORNING_STATE(\"BEGIN\", TARGET)",
                sep = sep,
            )

        // 仅在目标函数体内为 INPUT/BINPUT 前加 STATE 刷新、RETURN 前加 END 围栏
        out =
            EraDuelPatchBase.transformFunctionBody(out, targetFunc) { body ->
                var seq = 0
                var next =
                    MORNING_INPUT_ANCHOR.replace(body) { mr ->
                        seq++
                        val indent = mr.groupValues[1]
                        EraDuelPatchBase.insBlock(
                            "OCG_MORNING_STATE_$seq",
                            "CALL MISTBELL_OCG_EMIT_MORNING_STATE(\"STATE\", TARGET)",
                            indent,
                            sep,
                        ) + mr.value
                    }
                var retSeq = 0
                next =
                    FUNC_RETURN_ANCHOR.replace(next) { mr ->
                        retSeq++
                        val indent = mr.groupValues[1]
                        EraDuelPatchBase.insBlock(
                            "OCG_MORNING_END_$retSeq",
                            "PRINTL @OCG|MORNING|END",
                            indent,
                            sep,
                        ) + mr.value
                    }
                next
            }

        return EraDuelPatchBase.prependVersionTag(out, MORNING_TAG, sep)
    }

    fun patchPushdownErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, PUSHDOWN_TAG)) return text
        val targetFunc =
            when {
                text.contains("@COM350") -> "COM350"
                text.contains("@EVENT_PUSHDOWN") -> "EVENT_PUSHDOWN"
                else -> return text
            }
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        out =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = out,
                funcName = targetFunc,
                insId = "OCG_PUSHDOWN_BEGIN",
                body = "CALL MISTBELL_OCG_EMIT_PUSHDOWN_STATE(\"BEGIN\", TARGET, -1)",
                sep = sep,
            )

        out =
            EraDuelPatchBase.transformFunctionBody(out, targetFunc) { body ->
                var seq = 0
                var next =
                    MORNING_INPUT_ANCHOR.replace(body) { mr ->
                        seq++
                        val indent = mr.groupValues[1]
                        EraDuelPatchBase.insBlock(
                            "OCG_PUSHDOWN_STATE_$seq",
                            "CALL MISTBELL_OCG_EMIT_PUSHDOWN_STATE(\"STATE\", TARGET, -1)",
                            indent,
                            sep,
                        ) + mr.value
                    }
                var retSeq = 0
                next =
                    FUNC_RETURN_ANCHOR.replace(next) { mr ->
                        retSeq++
                        val indent = mr.groupValues[1]
                        EraDuelPatchBase.insBlock(
                            "OCG_PUSHDOWN_END_$retSeq",
                            "PRINTL @OCG|PUSHDOWN|END",
                            indent,
                            sep,
                        ) + mr.value
                    }
                next
            }

        return EraDuelPatchBase.prependVersionTag(out, PUSHDOWN_TAG, sep)
    }

    /**
     * 无头 EraCore 中 `CHKFONT` 固定返回 0；静默 `xonFont.ERB` 中的 `フォント読み込み失敗` 打印行，
     * 同时完整保留紧随其后的 `RETURN 0`，避免在列表/菜单项之间污染屏幕。
     */
    fun patchXonFontErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, XONFONT_TAG)) return text
        if (!text.contains("CHKFONT") || !FONT_FAIL_PRINT_REGEX.containsMatchIn(text)) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        var seq = 0
        out =
            FONT_FAIL_PRINT_REGEX.replace(out) { mr ->
                seq++
                val indent = mr.groupValues[1]
                EraDuelPatchBase.repBlock(
                    id = "XONFONT_SILENCE_$seq",
                    body = "; Mistbell: skip headless CHKFONT error output",
                    indent = indent,
                    sep = sep,
                )
            }
        return EraDuelPatchBase.prependVersionTag(out, XONFONT_TAG, sep)
    }

    /**
     * `03.DISPLAY_IMAGE.ERB` 标题图加载与防泄漏补丁：
     * 1. Android 内部存储区分大小写，`RESOURCES/Title` 找不到时依次回退扫描 `resources/Title`、`RESOURCES/TITLE`、`resources/TITLE`；
     * 2. 若资源确实缺失或无头引擎无法枚举，静默 `PRINTFORML leak of title image` 调试打印并保留 `RETURN 0`，避免污染标题页。
     */
    fun patchDisplayImageErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, DISPLAY_IMAGE_TAG)) return text
        if (!text.contains("@IMAGE_TITLE_DISPLAY") && !TITLE_LEAK_PRINT_REGEX.containsMatchIn(text)) return text
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)

        if (TITLE_ENUMFILES_ANCHOR.containsMatchIn(out)) {
            out =
                EraDuelPatchBase.replaceFirst(out, TITLE_ENUMFILES_ANCHOR) { mr ->
                    val indent = mr.groupValues[1]
                    val stmt = mr.groupValues[2]
                    "$indent$stmt$sep" +
                        EraDuelPatchBase.insBlock(
                            id = "TITLE_ENUMFILES_FALLBACK",
                            body =
                                "SIF TOTAL <= 0\n" +
                                    "\tTOTAL = ENUMFILES(\"resources/Title\", \"TITLE_*.*\", 0)\n" +
                                    "SIF TOTAL <= 0\n" +
                                    "\tTOTAL = ENUMFILES(\"RESOURCES/TITLE\", \"TITLE_*.*\", 0)\n" +
                                    "SIF TOTAL <= 0\n" +
                                    "\tTOTAL = ENUMFILES(\"resources/TITLE\", \"TITLE_*.*\", 0)",
                            indent = indent,
                            sep = sep,
                        ).trimEnd('\r', '\n')
                }
        }

        var seq = 0
        out =
            TITLE_LEAK_PRINT_REGEX.replace(out) { mr ->
                seq++
                val indent = mr.groupValues[1]
                EraDuelPatchBase.repBlock(
                    id = "TITLE_LEAK_SILENCE_$seq",
                    body = "; Mistbell: skip title image leak notice",
                    indent = indent,
                    sep = sep,
                )
            }
        return EraDuelPatchBase.prependVersionTag(out, DISPLAY_IMAGE_TAG, sep)
    }
}
