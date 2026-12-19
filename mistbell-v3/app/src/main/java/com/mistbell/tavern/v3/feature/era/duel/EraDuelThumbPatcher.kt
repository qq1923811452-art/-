@file:Suppress(
    "MagicNumber",
    "CyclomaticComplexMethod",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.duel

/**
 * eraOCG2 缩略图 / 玩偶看板 GDI ERB 补丁（`02.DUEL_UI_GRAPH(キャラサムネ表示).ERB`）：
 * - 决斗态安全短路（并返回有效 GDI 编号 `22`，避免返回 `0` 触发上游空白句柄）；
 * - 放宽 `IF ARG == -1 && LOCAL == 10` 为 `IF ARG == -1`，覆盖 MASTER / OPPOSER / GENERAL 全部缺失缩略图入口；
 * - 对 `@PREPARE_DUEL_PLAYBOARD` 的 `GCREATE 6020/6021`、@PREPARE_DUEL_THUMBNAIL 的 `GRAPH_SIZE = GWIDTH(GDI値)`、
 *   `GDRAWSPRITE` 与 `GCREATE 21/1/22` / `GFILLRECTANGLE` 进行零尺寸守卫与 `MAX(..., 1)` 下限保护；
 * - 全段使用 `;<<MB_INS:...>>` 围栏并清理老 V10 未围栏残留，升级零重复注入。
 */
internal object EraDuelThumbPatcher {
    const val PATCH_TAG = ";MISTBELL_OCG_THUMB_V11"

    private val LEGACY_THUMB_ZERO_GUARD =
        Regex(
            """^[ \t\u3000]*IF[ \t\u3000]+GRAPH_SIZE[ \t\u3000]*<=[ \t\u3000]*0[^\r\n]*\r?\n""" +
                """[ \t\u3000]*GDISPOSE[ \t\u3000]+22[^\r\n]*\r?\n""" +
                """[ \t\u3000]*GCREATE[ \t\u3000]+22,[^\r\n]*\r?\n""" +
                """[ \t\u3000]*SPRITECREATE[^\r\n]*\r?\n""" +
                """[ \t\u3000]*RETURN[ \t\u3000]+22[^\r\n]*\r?\n""" +
                """[ \t\u3000]*ENDIF[ \t\u3000]*\r?\n?""",
            RegexOption.MULTILINE,
        )
    private val THUMB_FALLBACK_COND_REGEX =
        Regex(
            """^([ \t\u3000]*)IF[ \t\u3000]+ARG[ \t\u3000]*==[ \t\u3000]*-1""" +
                """[ \t\u3000]*&&[ \t\u3000]*LOCAL[ \t\u3000]*==[ \t\u3000]*10[ \t\u3000]*$""",
            RegexOption.MULTILINE,
        )
    private val THUMB_FALLBACK_GCREATE22_REGEX =
        Regex(
            """^([ \t\u3000]*)GCREATE[ \t\u3000]+22[ \t\u3000]*,[ \t\u3000]*180""" +
                """[ \t\u3000]*,[ \t\u3000]*180[ \t\u3000]*\*[ \t\u3000]*CROP_HEIGHT[ \t\u3000]*/[ \t\u3000]*100[ \t\u3000]*$""",
            RegexOption.MULTILINE,
        )
    private val THUMB_GRAPH_SIZE_ASSIGN_REGEX =
        Regex(
            """^([ \t\u3000]*)(GRAPH_SIZE[ \t\u3000]*=[ \t\u3000]*GWIDTH\([ \t\u3000]*""" +
                """(GDI[值値])[ \t\u3000]*\)[ \t\u3000]*(?:;[^\r\n]*)?)(\r?\n|$)""",
            RegexOption.MULTILINE,
        )
    private val THUMB_GDRAWSPRITE_REGEX =
        Regex(
            """^([ \t\u3000]*)(GDRAWSPRITE[ \t\u3000]+GDI[值値][ \t\u3000]*,[^\r\n]*GRAPH_SIZE[^\r\n]*)$""",
            RegexOption.MULTILINE,
        )
    private val THUMB_GCREATE_TARGET_REGEX =
        Regex(
            """^([ \t\u3000]*)GCREATE[ \t\u3000]+(21|1|22)[ \t\u3000]*,""" +
                """[ \t\u3000]*([^,\r\n]+?)[ \t\u3000]*,[ \t\u3000]*([^\r\n;]+?)([ \t\u3000]*(?:;[^\r\n]*)?)$""",
            RegexOption.MULTILINE,
        )
    private val THUMB_GFILLRECT_REGEX =
        Regex(
            """^([ \t\u3000]*)GFILLRECTANGLE[ \t\u3000]+1[ \t\u3000]*,[ \t\u3000]*0[ \t\u3000]*,[ \t\u3000]*0""" +
                """[ \t\u3000]*,[ \t\u3000]*([^,\r\n]+?)[ \t\u3000]*,[ \t\u3000]*([^\r\n;]+?)""" +
                """([ \t\u3000]*(?:;[^\r\n]*)?)$""",
            RegexOption.MULTILINE,
        )
    private val THUMB_PLAYBOARD_GCREATE_REGEX =
        Regex(
            """^([ \t\u3000]*)(GCREATE[ \t\u3000]+(6020|6021)[ \t\u3000]*,[^\r\n]*)$""",
            RegexOption.MULTILINE,
        )

    fun isDuelThumbnailGraphErbPath(pathLower: String): Boolean {
        val norm =
            pathLower
                .replace('．', '.')
                .replace('０', '0')
                .replace('２', '2')
                .replace('＿', '_')
        return norm.contains("02.duel_ui_graph") && norm.endsWith(".erb")
    }

    fun patchDuelThumbnailGraphErbIfNeeded(text: String): String {
        if (EraDuelPatchBase.isAlreadyAtVersion(text, PATCH_TAG) ||
            text.contains(";MISTBELL_REWRITTEN_THUMB_GRAPH_V")
        ) {
            return text
        }
        val sep = EraDuelPatchBase.lineSep(text)
        var out = EraDuelPatchBase.stripManagedInsertions(text)
        if (out.contains("@PREPARE_DUEL_PLAYBOARD")) {
            out = patchPlayboard(out, sep)
        }
        if (out.contains("@PREPARE_DUEL_THUMBNAIL")) {
            out = patchThumbnail(out, sep)
        }
        return EraDuelPatchBase.prependVersionTag(out, PATCH_TAG, sep)
    }

    private fun patchPlayboard(
        text: String,
        sep: String,
    ): String {
        val boardSkip = "SIF 决斗模式 == 1 && 回合数 >= 1\n\tRETURN 0"
        val withSkip =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = text,
                funcName = "PREPARE_DUEL_PLAYBOARD",
                insId = "THUMB_BOARD_SKIP",
                body = boardSkip,
                sep = sep,
            )
        return EraDuelPatchBase.transformFunctionBody(withSkip, "PREPARE_DUEL_PLAYBOARD") { body ->
            THUMB_PLAYBOARD_GCREATE_REGEX.replace(body) { mr ->
                val rawIndent = mr.groupValues[1]
                val asciiIndent = rawIndent.replace('\u3000', '\t')
                val stmt = mr.groupValues[2]
                val gid = mr.groupValues[3]
                val guardBody =
                    "SIF SRC_WIDTH <= 0\n\tSRC_WIDTH = 180\n" +
                        "SIF SRC_HEIGHT <= 0\n\tSRC_HEIGHT = 54"
                EraDuelPatchBase.insBlock("THUMB_PLAYBOARD_DIM_$gid", guardBody, asciiIndent, sep) +
                    "$rawIndent$stmt"
            }
        }
    }

    private fun patchThumbnail(
        text: String,
        sep: String,
    ): String {
        val miniSkip =
            "IF 决斗模式 == 1 && 回合数 >= 1\n" +
                "\tIF GWIDTH(22) <= 0 || GHEIGHT(22) <= 0\n" +
                "\t\tGDISPOSE 22\n" +
                "\t\tGCREATE 22, 180, MAX(180 * MAX(CROP_HEIGHT, 1) / 100, 1)\n" +
                "\tENDIF\n" +
                "\tSPRITECREATE \"CROP_THUMBNAIL\", 22\n" +
                "\tRETURN 22\n" +
                "ENDIF"
        val withSkip =
            EraDuelPatchBase.injectAfterFunctionHeader(
                text = text,
                funcName = "PREPARE_DUEL_THUMBNAIL",
                insId = "THUMB_MINI_SKIP",
                body = miniSkip,
                sep = sep,
            )
        return EraDuelPatchBase.transformFunctionBody(withSkip, "PREPARE_DUEL_THUMBNAIL") { body ->
            patchDuelThumbnailFunctionBody(body, sep)
        }
    }

    private fun patchDuelThumbnailFunctionBody(
        rawBody: String,
        sep: String,
    ): String {
        var body = LEGACY_THUMB_ZERO_GUARD.replace(rawBody, "")

        // 1. 放宽兜底条件：不仅 LOCAL == 10，只要 ARG == -1 一律创建默认缩略图并返回 22
        body =
            THUMB_FALLBACK_COND_REGEX.replace(body) { mr ->
                "${mr.groupValues[1]}IF ARG == -1"
            }
        body =
            THUMB_FALLBACK_GCREATE22_REGEX.replace(body) { mr ->
                "${mr.groupValues[1]}GCREATE 22, 180, MAX(180 * MAX(CROP_HEIGHT, 1) / 100, 1)"
            }

        // 2. 保护 GDRAWSPRITE 不传入 0 尺寸矩形
        var drawGuardIdx = 0
        body =
            THUMB_GDRAWSPRITE_REGEX.replace(body) { mr ->
                drawGuardIdx++
                val rawIndent = mr.groupValues[1]
                val asciiIndent = rawIndent.replace('\u3000', '\t')
                EraDuelPatchBase.insBlock("THUMB_GDRAW_GUARD_$drawGuardIdx", "SIF GRAPH_SIZE > 0", asciiIndent, sep) +
                    rawIndent + mr.groupValues[2]
            }

        // 3. 对 GCREATE 21/1/22 及 GFILLRECTANGLE 1 加零尺寸守卫 + MAX(..., 1) 下限保护
        body = protectThumbnailGcreateAndFill(body, sep)

        // 4. 在 GRAPH_SIZE = GWIDTH(GDI值) 后立即注入零尺寸守卫，覆盖所有 MASTER/OPPOSER/GENERAL 路径
        return injectGraphSizeZeroGuard(body, sep)
    }

    private fun protectThumbnailGcreateAndFill(
        rawBody: String,
        sep: String,
    ): String {
        var gcreateGuardIdx = 0
        val withCreateGuard =
            THUMB_GCREATE_TARGET_REGEX.replace(rawBody) { mr ->
                val rawIndent = mr.groupValues[1]
                val asciiIndent = rawIndent.replace('\u3000', '\t')
                val gid = mr.groupValues[2]
                val wExpr = mr.groupValues[3].trim()
                val hExpr = mr.groupValues[4].trim()
                val trailing = mr.groupValues[5]
                if (wExpr == "180" || wExpr.startsWith("MAX(", ignoreCase = true)) {
                    mr.value
                } else {
                    gcreateGuardIdx++
                    val guardBody = buildThumbZeroDimGuard(gdiVar = null)
                    EraDuelPatchBase.insBlock(
                        "THUMB_GCREATE_GUARD_${gid}_$gcreateGuardIdx",
                        guardBody,
                        asciiIndent,
                        sep,
                    ) + "${rawIndent}GCREATE $gid, MAX($wExpr, 1), MAX($hExpr, 1)$trailing"
                }
            }
        return THUMB_GFILLRECT_REGEX.replace(withCreateGuard) { mr ->
            val rawIndent = mr.groupValues[1]
            val wExpr = mr.groupValues[2].trim()
            val hExpr = mr.groupValues[3].trim()
            val trailing = mr.groupValues[4]
            if (wExpr.startsWith("MAX(", ignoreCase = true)) {
                mr.value
            } else {
                "${rawIndent}GFILLRECTANGLE 1, 0, 0, MAX($wExpr, 1), MAX($hExpr, 1)$trailing"
            }
        }
    }

    private fun injectGraphSizeZeroGuard(
        rawBody: String,
        sep: String,
    ): String =
        THUMB_GRAPH_SIZE_ASSIGN_REGEX.replace(rawBody) { mr ->
            val rawIndent = mr.groupValues[1]
            val asciiIndent = rawIndent.replace('\u3000', '\t')
            val stmt = mr.groupValues[2]
            val matchedGdi = mr.groupValues[3]
            val lineEnd = mr.groupValues[4].ifEmpty { sep }
            val guardBody = buildThumbZeroDimGuard(gdiVar = matchedGdi)
            "$rawIndent$stmt$lineEnd" +
                EraDuelPatchBase.insBlock("THUMB_ZERO_WIDTH_GUARD", guardBody, asciiIndent, sep)
        }

    private fun buildThumbZeroDimGuard(gdiVar: String?): String {
        val cond =
            if (gdiVar != null) {
                "IF GRAPH_SIZE <= 0 || GHEIGHT($gdiVar) <= 0 || (GRAPH_SIZE * MAX(CROP_HEIGHT, 1) / 100) <= 0 || CROP_HEIGHT <= 0"
            } else {
                "IF GRAPH_SIZE <= 0 || (GRAPH_SIZE * MAX(CROP_HEIGHT, 1) / 100) <= 0 || CROP_HEIGHT <= 0"
            }
        return "$cond\n" +
            "\tGDISPOSE 22\n" +
            "\tGCREATE 22, 180, MAX(180 * MAX(CROP_HEIGHT, 1) / 100, 1)\n" +
            "\tSPRITECREATE \"CROP_THUMBNAIL\", 22\n" +
            "\tRETURN 22\n" +
            "ENDIF"
    }
}
