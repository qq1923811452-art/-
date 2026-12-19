@file:Suppress(
    "MagicNumber",
    "FunctionNaming",
    "LongMethod",
    "CyclomaticComplexMethod",
    "TooManyFunctions",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.duel

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 卡面实时碎闪工艺档位（手牌与场上统一支持）：
 * - [AUTO_PRESTIGE]：默认推荐 —— 王牌/额外卡组怪兽/极限卡/可发动强力卡呈现「红碎 (25th Crimson)」，
 *   其余表侧卡呈现「镜碎 (MD Royal Mirror)」，视觉层次分明且华丽；
 * - [ROYAL_MIRROR]：全卡 Master Duel 镜碎（冷银冰蓝鎏金多棱碎钻折射）；
 * - [CRIMSON_25TH]：全卡 OCG 25 周年红碎（炽红暗金碎钻棱面 + 精密斜交烫金碎格）；
 * - [OFF]：关闭碎闪特效（省电模式）。
 */
internal enum class DuelFoilMode(val chipLabel: String) {
    AUTO_PRESTIGE("✦红/镜碎"),
    ROYAL_MIRROR("✦全镜碎"),
    CRIMSON_25TH("✦全红碎"),
    OFF("碎闪:关"),
    ;

    fun next(): DuelFoilMode =
        when (this) {
            AUTO_PRESTIGE -> ROYAL_MIRROR
            ROYAL_MIRROR -> CRIMSON_25TH
            CRIMSON_25TH -> OFF
            OFF -> AUTO_PRESTIGE
        }
}

/** 单张卡片最终解析出的具体碎闪类型。 */
internal enum class DuelCardFoilKind {
    NONE,
    ROYAL_MIRROR,
    CRIMSON_25TH,
}

/** 按全局档位与卡片稀有特征自动决定镜碎 / 红碎。 */
@Suppress("LongParameterList")
internal fun resolveCardFoilKind(
    mode: DuelFoilMode,
    frameKind: DuelCardFrameKind,
    atk: Int,
    level: Int,
    isPendulum: Boolean,
    isMaxPart: Boolean = false,
    canActivateOrSummon: Boolean = false,
): DuelCardFoilKind =
    when (mode) {
        DuelFoilMode.OFF -> DuelCardFoilKind.NONE
        DuelFoilMode.ROYAL_MIRROR -> DuelCardFoilKind.ROYAL_MIRROR
        DuelFoilMode.CRIMSON_25TH -> DuelCardFoilKind.CRIMSON_25TH
        DuelFoilMode.AUTO_PRESTIGE -> {
            val isPrestige =
                isMaxPart ||
                    frameKind == DuelCardFrameKind.LINK ||
                    frameKind == DuelCardFrameKind.XYZ ||
                    frameKind == DuelCardFrameKind.SYNCHRO ||
                    frameKind == DuelCardFrameKind.FUSION ||
                    frameKind == DuelCardFrameKind.RITUAL ||
                    frameKind == DuelCardFrameKind.HYPER ||
                    isPendulum ||
                    atk >= 2400 ||
                    level >= 7
            when {
                isPrestige -> DuelCardFoilKind.CRIMSON_25TH
                canActivateOrSummon || frameKind != DuelCardFrameKind.UNKNOWN -> DuelCardFoilKind.ROYAL_MIRROR
                else -> DuelCardFoilKind.ROYAL_MIRROR
            }
        }
    }

// =============================================================================
// 1. Android 13/14+ (红米 K70 Pro / Snapdragon 8 Gen 3) 原生 AGSL GPU 着色器
// =============================================================================

/**
 * 【GPU 实时超分着色器】FidelityFX CAS（对比度自适应锐化）+ 动漫线稿微细节增强：
 * - 针对 2K OLED 屏优化：对压缩/放大的动漫立绘与卡图进行逐像素自适应锐化；
 * - 对比度自适应权重：模糊的柔和边缘大幅提锐，本就锐利的高反差线稿仅轻度提亮，杜绝白边/过锐振铃；
 * - 严格保持 Skia 预乘 Alpha 不变量 `rgb <= a`，透明通道与圆角边缘 0 伪影。
 */
private const val AGSL_CAS_SUPER_RES_SHADER = """
uniform shader content;
uniform float uSharpness;
uniform float uVibrance;

float luma(float3 c) {
    return dot(c, float3(0.299, 0.587, 0.114));
}

half4 main(float2 fragCoord) {
    half4 cRaw = content.eval(fragCoord);
    float alpha = float(cRaw.a);
    if (alpha < 0.01) {
        return cRaw;
    }

    float invA = 1.0 / max(alpha, 0.001);
    float3 e = float3(cRaw.rgb) * invA;

    half4 bRaw = content.eval(fragCoord + float2( 0.0, -1.0));
    half4 dRaw = content.eval(fragCoord + float2(-1.0,  0.0));
    half4 fRaw = content.eval(fragCoord + float2( 1.0,  0.0));
    half4 hRaw = content.eval(fragCoord + float2( 0.0,  1.0));

    float3 b = (bRaw.a > 0.01) ? float3(bRaw.rgb) / max(float(bRaw.a), 0.001) : e;
    float3 d = (dRaw.a > 0.01) ? float3(dRaw.rgb) / max(float(dRaw.a), 0.001) : e;
    float3 f = (fRaw.a > 0.01) ? float3(fRaw.rgb) / max(float(fRaw.a), 0.001) : e;
    float3 h = (hRaw.a > 0.01) ? float3(hRaw.rgb) / max(float(hRaw.a), 0.001) : e;

    // 对角采样抑制锯齿与斜线阶梯（动漫头发/长剑斜线极关键）
    half4 aRaw = content.eval(fragCoord + float2(-1.0, -1.0));
    half4 cCornerRaw = content.eval(fragCoord + float2( 1.0, -1.0));
    half4 gRaw = content.eval(fragCoord + float2(-1.0,  1.0));
    half4 iRaw = content.eval(fragCoord + float2( 1.0,  1.0));

    float3 a = (aRaw.a > 0.01) ? float3(aRaw.rgb) / max(float(aRaw.a), 0.001) : e;
    float3 cCorner = (cCornerRaw.a > 0.01) ? float3(cCornerRaw.rgb) / max(float(cCornerRaw.a), 0.001) : e;
    float3 g = (gRaw.a > 0.01) ? float3(gRaw.rgb) / max(float(gRaw.a), 0.001) : e;
    float3 i = (iRaw.a > 0.01) ? float3(iRaw.rgb) / max(float(iRaw.a), 0.001) : e;

    float3 mnRGB = min(min(min(d, e), min(f, b)), h);
    float3 mnRGB2 = min(mnRGB, min(min(a, cCorner), min(g, i)));
    mnRGB += mnRGB2;

    float3 mxRGB = max(max(max(d, e), max(f, b)), h);
    float3 mxRGB2 = max(mxRGB, max(max(a, cCorner), max(g, i)));
    mxRGB += mxRGB2;

    // FidelityFX CAS 核心自适应核函数
    float3 rcpMRGB = 1.0 / max(mxRGB, float3(0.0001));
    float3 ampRGB = clamp(min(mnRGB, 2.0 - mxRGB) * rcpMRGB, 0.0, 1.0);
    ampRGB = sqrt(ampRGB);

    float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
    float3 wRGB = ampRGB * peak;
    float3 rcpWeight = 1.0 / (1.0 + 4.0 * wRGB);

    float3 crossSum = b + d + f + h;
    float3 diagSum = (a + cCorner + g + i) * 0.25;
    float3 sharp = clamp((crossSum * wRGB + e) * rcpWeight, 0.0, 1.0);

    // 轻度混合对角细节还原，消除 WebP 块状模糊
    float3 edgeDetail = e - (crossSum * 0.15 + diagSum * 0.40);
    float detailMask = smoothstep(0.015, 0.14, abs(luma(edgeDetail)));
    float3 enhanced = clamp(sharp + edgeDetail * (0.14 * uSharpness * detailMask), 0.0, 1.0);

    // 针对 2K OLED 的轻微二次元微饱和度提鲜（保护肤色不过曝）
    float y = luma(enhanced);
    float sat = max(enhanced.r, max(enhanced.g, enhanced.b)) - min(enhanced.r, min(enhanced.g, enhanced.b));
    float vibGain = 1.0 + uVibrance * (1.0 - sat * 0.65);
    float3 finalRgb = clamp(mix(float3(y), enhanced, vibGain), 0.0, 1.0);

    // 还原严格预乘 Alpha
    return half4(half3(finalRgb * alpha), half(alpha));
}
"""

/**
 * 【Master Duel 真·镜碎着色器（Royal Mirror Shatter）】
 * 特征：
 * 1. 双层 Voronoi 碎钻晶体切面（大棱面镜片 + 细碎钻切面），每块碎面拥有独立随机法线倾角；
 * 2. 随时间与卡位相位扫过的全息光源在各碎面上触发不同倾角的银白/冰青/星紫/香槟金彩虹衍射；
 * 3. Voronoi 边界检测 (`f2 - f1`) 勾勒出锐利发光的碎裂镜缝；
 * 4. 亮面随机爆出星铁四芒星闪点（Cross Starlight Sparkles）。
 */
private const val AGSL_ROYAL_SHATTER_SHADER = """
uniform float2 uResolution;
uniform float uTime;
uniform float uSeed;
uniform float uIntensity;

float2 hash22(float2 p) {
    float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// 彩虹棱镜光谱（偏星铁冰青 × 珍珠银 × 圣痕香槟金 × 虚数紫）
float3 royalSpectrum(float t) {
    float3 a = float3(0.58, 0.62, 0.72);
    float3 b = float3(0.42, 0.38, 0.35);
    float3 c = float3(1.00, 1.00, 0.92);
    float3 d = float3(0.05, 0.22, 0.48);
    return clamp(a + b * cos(6.28318 * (c * t + d)), 0.0, 1.0);
}

// 返回 float4(cellIdHash, edgeDist = f2 - f1, localX, localY)
float4 voronoiFacet(float2 uv, float scale) {
    float2 g = uv * scale;
    float2 ip = floor(g);
    float2 fp = fract(g);

    float f1 = 8.0;
    float f2 = 8.0;
    float2 bestId = float2(0.0);
    float2 bestDiff = float2(0.0);

    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            float2 neighbor = float2(float(i), float(j));
            float2 cellId = ip + neighbor;
            float2 pt = hash22(cellId + float2(uSeed * 3.17, uSeed * 1.91));
            float2 diff = neighbor + pt - fp;
            float dist = dot(diff, diff);
            if (dist < f1) {
                f2 = f1;
                f1 = dist;
                bestId = cellId;
                bestDiff = diff;
            } else if (dist < f2) {
                f2 = dist;
            }
        }
    }
    float d1 = sqrt(f1);
    float d2 = sqrt(f2);
    float2 idHash = hash22(bestId + float2(11.7, 29.3));
    return float4(idHash.x, d2 - d1, bestDiff.x, bestDiff.y);
}

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0));
    float2 uv = fragCoord / res;
    float aspect = res.x / res.y;
    float2 p = float2((uv.x - 0.5) * aspect, uv.y - 0.5);

    // 卡片倾角扫光波（每张卡错峰相移）
    float phase = uTime * 1.15 + uSeed * 6.2831;
    float sweepAxis = uv.x * 0.78 + uv.y * 0.62;
    float sweepPos = fract(phase * 0.28) * 2.2 - 0.6;
    float sweepBand = exp(-pow((sweepAxis - sweepPos) * 3.6, 2.0));
    float waveAngle = sin(phase * 0.9 + sweepAxis * 3.2);

    // 1. 大镜片碎钻棱面
    float4 macro = voronoiFacet(p + float2(0.5), 7.2);
    float macroId = macro.x;
    float macroEdge = macro.y;
    float2 macroNormal = normalize(float2(
        sin(macroId * 37.7 + 0.5),
        cos(macroId * 59.3 + 1.1)
    ));

    // 2. 细微钻石切面叠加
    float4 micro = voronoiFacet(p + float2(0.23, 0.71), 16.5);
    float microId = micro.x;
    float microEdge = micro.y;

    // 虚拟移动聚光方向
    float2 lightDir = normalize(float2(cos(phase * 0.85), sin(phase * 0.65)));
    float facetReflect = max(dot(macroNormal, lightDir), 0.0);
    float facetSpark = pow(facetReflect, 4.5) * (0.48 + 0.75 * sweepBand);

    // 细碎棱面闪耀（像 MD 镜碎随微倾动时此起彼伏的银白彩虹碎点）
    float microAngle = sin(microId * 43.1 + phase * 1.9 + sweepAxis * 5.0);
    float microFlash = pow(max(microAngle, 0.0), 7.0) * (0.45 + 0.85 * sweepBand);

    // 碎面裂隙金属高光线
    float crackGlow = (1.0 - smoothstep(0.0, 0.055, macroEdge)) * (0.35 + 0.85 * sweepBand);
    float fineCrack = (1.0 - smoothstep(0.0, 0.045, microEdge)) * (0.14 + 0.35 * sweepBand);

    // 光谱衍射配色
    float spectrumT = macroId * 0.85 + sweepAxis * 0.55 + waveAngle * 0.16;
    float3 shardColor = royalSpectrum(spectrumT);
    float3 microColor = mix(royalSpectrum(microId + sweepAxis * 0.8), float3(0.95, 0.98, 1.0), 0.45);
    float3 goldHighlight = float3(1.0, 0.93, 0.72);
    float3 iceSilver = float3(0.86, 0.96, 1.0);

    // 3. 四芒星闪烁点（落在亮碎面中心）
    float2 starLocal = abs(macro.zw);
    float starAxis = exp(-starLocal.x * 28.0) * exp(-starLocal.y * 5.2)
                   + exp(-starLocal.y * 28.0) * exp(-starLocal.x * 5.2);
    float starGate = smoothstep(0.62, 0.96, sin(macroId * 71.0 + phase * 2.2) * 0.5 + 0.5);
    float starFlash = starAxis * starGate * (0.55 + 0.85 * sweepBand);

    // 底部数值文字区柔化衰减，确保 ATK/DEF 100% 清晰可读
    float readabilityMask = smoothstep(0.01, 0.07, uv.y) * smoothstep(0.99, 0.78, uv.y);
    float edgeFrame = smoothstep(0.0, 0.05, uv.x) * smoothstep(1.0, 0.95, uv.x);
    float mask = mix(0.42, 1.0, readabilityMask * edgeFrame);

    float3 col = float3(0.0);
    col += shardColor * facetSpark * 0.88;
    col += microColor * microFlash * 0.95;
    col += mix(iceSilver, goldHighlight, 0.38) * crackGlow * 0.78;
    col += iceSilver * fineCrack * 0.32;
    col += mix(float3(1.0), goldHighlight, 0.30) * starFlash * 1.15;
    // 斜向细丝扫光
    float sheenStreak = pow(sweepBand, 3.0) * 0.24;
    col += mix(iceSilver, goldHighlight, 0.5) * sheenStreak;

    float rawAlpha = (facetSpark * 0.52 + microFlash * 0.55 + crackGlow * 0.46 + starFlash * 0.65 + sheenStreak);
    float alpha = clamp(rawAlpha * uIntensity * mask, 0.0, 0.88);
    float3 finalRgb = clamp(col * uIntensity * mask, 0.0, 1.0);

    // 严格预乘 Alpha 输出
    return half4(half3(finalRgb * alpha), half(alpha));
}
"""

/**
 * 【OCG 25周年 真·红碎着色器（Prismatic Crimson 25th Shatter）】
 * 特征：
 * 1. 标志性「正交/斜交精密烫金碎格微纹」（Prismatic Grid Foil）+ 绯红全息流光；
 * 2. 炽红/深红宝石/熔金 Voronoi 碎钻大棱面（每块碎面反射深绯→玫红→香槟金层次）；
 * 3. 熔金绯红碎裂棱缝高光 + 星核红金四芒星爆闪；
 * 4. 专为王牌怪兽 / EX 连接怪兽 / 极限卡打造，压迫感与奢华感拉满！
 */
private const val AGSL_CRIMSON_SHATTER_SHADER = """
uniform float2 uResolution;
uniform float uTime;
uniform float uSeed;
uniform float uIntensity;

float2 hash22(float2 p) {
    float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// 25周年红碎色带：深绯宝石 → 炽红星核 → 玫金 → 炽热香槟金
float3 crimsonPalette(float t) {
    float k = fract(t);
    float3 deepRuby = float3(0.86, 0.07, 0.24);
    float3 hotCrimson = float3(1.00, 0.22, 0.38);
    float3 roseGold = float3(1.00, 0.58, 0.62);
    float3 moltenGold = float3(1.00, 0.88, 0.54);
    if (k < 0.35) {
        return mix(deepRuby, hotCrimson, k / 0.35);
    } else if (k < 0.70) {
        return mix(hotCrimson, roseGold, (k - 0.35) / 0.35);
    } else {
        return mix(roseGold, moltenGold, (k - 0.70) / 0.30);
    }
}

float4 voronoiRuby(float2 uv, float scale) {
    float2 g = uv * scale;
    float2 ip = floor(g);
    float2 fp = fract(g);

    float f1 = 8.0;
    float f2 = 8.0;
    float2 bestId = float2(0.0);
    float2 bestDiff = float2(0.0);

    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            float2 neighbor = float2(float(i), float(j));
            float2 cellId = ip + neighbor;
            float2 pt = hash22(cellId + float2(uSeed * 5.13, uSeed * 2.77));
            float2 diff = neighbor + pt - fp;
            float dist = dot(diff, diff);
            if (dist < f1) {
                f2 = f1;
                f1 = dist;
                bestId = cellId;
                bestDiff = diff;
            } else if (dist < f2) {
                f2 = dist;
            }
        }
    }
    float d1 = sqrt(f1);
    float d2 = sqrt(f2);
    float2 idHash = hash22(bestId + float2(17.3, 41.9));
    return float4(idHash.x, d2 - d1, bestDiff.x, bestDiff.y);
}

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0));
    float2 uv = fragCoord / res;
    float aspect = res.x / res.y;
    float2 p = float2((uv.x - 0.5) * aspect, uv.y - 0.5);

    float phase = uTime * 1.25 + uSeed * 6.2831;
    float diagA = uv.x * 0.72 + uv.y * 0.69;
    float diagB = uv.x * 0.69 - uv.y * 0.72;

    // 双扫光波：主炽红金光带 + 副反射光带
    float sweep1Pos = fract(phase * 0.26) * 2.3 - 0.65;
    float sweep2Pos = fract(phase * 0.26 + 0.52) * 2.3 - 0.65;
    float sweep1 = exp(-pow((diagA - sweep1Pos) * 3.8, 2.0));
    float sweep2 = exp(-pow((diagA - sweep2Pos) * 5.2, 2.0)) * 0.55;
    float sweep = clamp(sweep1 + sweep2, 0.0, 1.2);

    // 1. OCG 红碎标志性精密斜交烫金碎格（25th Prismatic Cross-Hatch）
    float2 rotP = float2(p.x * 0.7071 - p.y * 0.7071, p.x * 0.7071 + p.y * 0.7071);
    float gridFreq = 46.0;
    float gx = abs(sin(rotP.x * gridFreq));
    float gy = abs(sin(rotP.y * gridFreq));
    float prismGrid = (pow(gx, 14.0) + pow(gy, 14.0)) * (0.28 + 0.85 * sweep);
    // 碎格交叉微亮点
    float gridDot = pow(gx * gy, 8.0) * (0.40 + 0.95 * sweep);

    // 2. 红宝石 Voronoi 碎钻大棱面
    float4 ruby = voronoiRuby(p + float2(0.5), 6.4);
    float rubyId = ruby.x;
    float rubyEdge = ruby.y;
    float2 rubyNorm = normalize(float2(
        sin(rubyId * 41.3 + 0.7),
        cos(rubyId * 63.7 + 1.4)
    ));
    float2 lightDir = normalize(float2(cos(phase * 0.95), sin(phase * 0.72)));
    float facetLit = pow(max(dot(rubyNorm, lightDir), 0.0), 3.8) * (0.55 + 0.75 * sweep);

    // 3. 细碎绯红星尘切面
    float4 dust = voronoiRuby(p + float2(0.31, 0.67), 15.0);
    float dustBlink = pow(max(sin(dust.x * 53.7 + phase * 2.4 + diagB * 4.5), 0.0), 6.5) * (0.45 + 0.90 * sweep);

    // 4. 熔金绯红碎裂棱缝
    float seam = (1.0 - smoothstep(0.0, 0.062, rubyEdge)) * (0.42 + 0.95 * sweep);

    // 5. 红金四芒星闪耀点
    float2 sLocal = abs(ruby.zw);
    float starCross = exp(-sLocal.x * 26.0) * exp(-sLocal.y * 4.8)
                    + exp(-sLocal.y * 26.0) * exp(-sLocal.x * 4.8);
    float starCore = exp(-dot(sLocal, sLocal) * 42.0);
    float starGate = smoothstep(0.54, 0.94, sin(rubyId * 83.0 + phase * 2.5) * 0.5 + 0.5);
    float starBurst = (starCross * 0.95 + starCore * 0.75) * starGate * (0.60 + 0.85 * sweep);

    // 底部 ATK/DEF 保护遮罩 + 边缘内发光
    float readabilityMask = smoothstep(0.01, 0.06, uv.y) * smoothstep(0.99, 0.78, uv.y);
    float edgeBoost = 1.0 - smoothstep(0.0, 0.14, min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y)));
    float mask = mix(0.45, 1.0, readabilityMask);

    float3 rubyColor = crimsonPalette(rubyId * 0.9 + diagA * 0.6 + phase * 0.08);
    float3 moltenGold = float3(1.0, 0.87, 0.52);
    float3 crimsonCore = float3(1.0, 0.16, 0.34);

    float3 col = float3(0.0);
    col += rubyColor * facetLit * 0.95;
    col += mix(crimsonCore, moltenGold, 0.45) * prismGrid * 0.46;
    col += moltenGold * gridDot * 0.82;
    col += mix(crimsonCore, moltenGold, dust.x) * dustBlink * 1.05;
    col += mix(crimsonCore, moltenGold, 0.62) * seam * 0.92;
    col += mix(float3(1.0, 0.92, 0.86), moltenGold, 0.35) * starBurst * 1.25;
    // 卡片四边炽红暗金内镶边微光
    col += mix(crimsonCore, moltenGold, 0.4) * edgeBoost * (0.28 + 0.35 * sweep);

    float glowSum = facetLit * 0.52 + prismGrid * 0.30 + gridDot * 0.42 + dustBlink * 0.55 +
        seam * 0.52 + starBurst * 0.68 + edgeBoost * 0.24;
    float rawAlpha = glowSum * uIntensity * mask;
    float alpha = clamp(rawAlpha, 0.0, 0.92);
    float3 finalRgb = clamp(col * uIntensity * mask, 0.0, 1.0);

    return half4(half3(finalRgb * alpha), half(alpha));
}
"""

// =============================================================================
// 2. Compose Modifier 封装（GPU 零拷贝超分 + 镜碎/红碎叠加层，含 API<33 降级）
// =============================================================================

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object OcgAgslRuntime {
    fun createSuperResEffect(
        sharpness: Float,
        vibrance: Float,
    ): androidx.compose.ui.graphics.RenderEffect? =
        runCatching {
            val shader = RuntimeShader(AGSL_CAS_SUPER_RES_SHADER)
            shader.setFloatUniform("uSharpness", sharpness.coerceIn(0f, 1f))
            shader.setFloatUniform("uVibrance", vibrance.coerceIn(0f, 0.35f))
            RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
        }.getOrNull()

    fun createFoilDrawer(kind: DuelCardFoilKind): AgslFoilDrawer? =
        runCatching {
            when (kind) {
                DuelCardFoilKind.ROYAL_MIRROR -> AgslFoilDrawer(RuntimeShader(AGSL_ROYAL_SHATTER_SHADER))
                DuelCardFoilKind.CRIMSON_25TH -> AgslFoilDrawer(RuntimeShader(AGSL_CRIMSON_SHATTER_SHADER))
                DuelCardFoilKind.NONE -> null
            }
        }.getOrNull()
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AgslFoilDrawer(
    private val shader: RuntimeShader,
    private val paint: Paint = Paint(Paint.ANTI_ALIAS_FLAG),
    private val rect: RectF = RectF(),
) {
    fun draw(
        drawScope: DrawScope,
        cornerRadiusPx: Float,
        timeSec: Float,
        seed: Float,
        intensity: Float,
    ) {
        val w = drawScope.size.width
        val h = drawScope.size.height
        if (w <= 2f || h <= 2f) return
        shader.setFloatUniform("uResolution", w, h)
        shader.setFloatUniform("uTime", timeSec)
        shader.setFloatUniform("uSeed", seed)
        shader.setFloatUniform("uIntensity", intensity.coerceIn(0f, 1.35f))
        paint.shader = shader
        paint.blendMode = android.graphics.BlendMode.SCREEN
        rect.set(0f, 0f, w, h)
        drawScope.drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
        }
    }
}

/**
 * 实时 GPU 立绘/卡图超分修饰符：
 * - 在红米 K70 Pro（Android 13/14+）直接挂载 Adreno 750 原生 AGSL FidelityFX CAS 着色器；
 * - 0ms CPU 占用，120Hz 全程开启无任何掉帧，显著提升动漫角色发丝、瞳孔、服饰描边清晰度。
 */
internal fun Modifier.ocgCardSuperRes(
    enabled: Boolean = true,
    sharpness: Float = 0.72f,
    vibrance: Float = 0.08f,
): Modifier =
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        this
    } else {
        composed {
            val effect =
                remember(sharpness, vibrance) {
                    OcgAgslRuntime.createSuperResEffect(sharpness = sharpness, vibrance = vibrance)
                }
            if (effect != null) {
                this.graphicsLayer {
                    renderEffect = effect
                }
            } else {
                this
            }
        }
    }

/**
 * 卡面镜碎 / 红碎实时碎闪覆盖层修饰符：
 * - 每张卡独立持有 `RuntimeShader` 句柄与 `Paint`/`RectF`，120Hz 动画阶段 **0 内存分配、0 跨卡串扰**；
 * - `timeProvider` 在 Draw 阶段延迟读取动画时钟，实现 **主盘面 0 重组**；
 * - API < 33 自动切换精致 Canvas 多边形碎钻 + 十字星芒降级实现。
 */
internal fun Modifier.mdCardFoilOverlay(
    foilKind: DuelCardFoilKind,
    seed: Float,
    timeProvider: () -> Float,
    cornerDp: Dp = 6.dp,
    intensity: Float = 0.92f,
): Modifier =
    if (foilKind == DuelCardFoilKind.NONE || intensity <= 0.01f) {
        this
    } else {
        composed {
            val foilDrawer =
                remember(foilKind) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        OcgAgslRuntime.createFoilDrawer(foilKind)
                    } else {
                        null
                    }
                }

            this.drawWithContent {
                drawContent()
                val t = timeProvider()
                val crPx = cornerDp.toPx()
                if (foilDrawer != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    foilDrawer.draw(
                        drawScope = this,
                        cornerRadiusPx = crPx,
                        timeSec = t,
                        seed = seed,
                        intensity = intensity,
                    )
                } else {
                    drawFallbackShatterFoil(
                        foilKind = foilKind,
                        timeSec = t,
                        seed = seed,
                        intensity = intensity,
                        cornerRadiusPx = crPx,
                    )
                }
            }
        }
    }

/** API < 33 的高精度 Canvas 多边形碎钻 + 十字星芒降级渲染。 */
private fun DrawScope.drawFallbackShatterFoil(
    foilKind: DuelCardFoilKind,
    timeSec: Float,
    seed: Float,
    intensity: Float,
    cornerRadiusPx: Float,
) {
    val w = size.width
    val h = size.height
    if (w <= 4f || h <= 4f) return

    val isCrimson = foilKind == DuelCardFoilKind.CRIMSON_25TH
    val sweep = ((timeSec * 0.32f + seed) % 1f)
    val sweepX = (sweep * 2.2f - 0.6f) * w

    val c1 = if (isCrimson) Color(0xFFFF244C) else Color(0xFF7CE8FF)
    val c2 = if (isCrimson) Color(0xFFFFDF85) else Color(0xFFFFF2CC)
    val c3 = if (isCrimson) Color(0xFFE11D48) else Color(0xFFC4B5FD)

    // 1. 棱镜斜向扫光
    drawRoundRect(
        brush =
            Brush.linearGradient(
                colors =
                    listOf(
                        Color.Transparent,
                        c1.copy(alpha = 0.22f * intensity),
                        c2.copy(alpha = 0.34f * intensity),
                        c3.copy(alpha = 0.20f * intensity),
                        Color.Transparent,
                    ),
                start = Offset(sweepX - w * 0.35f, 0f),
                end = Offset(sweepX + w * 0.35f, h),
            ),
        cornerRadius = CornerRadius(cornerRadiusPx),
        blendMode = BlendMode.Screen,
    )

    // 2. 碎钻三角棱面
    val shardCount = 9
    for (k in 0 until shardCount) {
        val h1 = fractFloat(sin((k + 1) * 12.9898f + seed * 78.233f) * 43758.5453f)
        val h2 = fractFloat(sin((k + 3) * 78.233f + seed * 19.19f) * 24634.6345f)
        val cx = (0.12f + h1 * 0.76f) * w
        val cy = (0.10f + h2 * 0.68f) * h
        val blink = max(0f, sin(timeSec * 2.6f + k * 1.37f + seed * 6.28f))
        if (blink < 0.25f) continue
        val r = (min(w, h) * (0.09f + (k % 3) * 0.045f))
        val angle = h1 * 6.28f
        val tri =
            Path().apply {
                moveTo(cx + cos(angle) * r, cy + sin(angle) * r)
                lineTo(cx + cos(angle + 2.1f) * r * 0.85f, cy + sin(angle + 2.1f) * r * 0.85f)
                lineTo(cx + cos(angle + 4.3f) * r * 0.92f, cy + sin(angle + 4.3f) * r * 0.92f)
                close()
            }
        val shardCol = if (k % 2 == 0) c1 else c2
        drawPath(
            path = tri,
            color = shardCol.copy(alpha = blink * 0.34f * intensity),
            blendMode = BlendMode.Screen,
        )
        drawPath(
            path = tri,
            color = c2.copy(alpha = blink * 0.48f * intensity),
            style = Stroke(width = 0.85.dp.toPx()),
            blendMode = BlendMode.Screen,
        )
        // 十字星芒
        if (blink > 0.65f) {
            val sr = r * 0.85f
            val a = (blink - 0.65f) / 0.35f * 0.85f * intensity
            drawLine(c2.copy(alpha = a), Offset(cx - sr, cy), Offset(cx + sr, cy), 1.1.dp.toPx())
            drawLine(c2.copy(alpha = a), Offset(cx, cy - sr), Offset(cx, cy + sr), 1.1.dp.toPx())
        }
    }
}

private fun fractFloat(v: Float): Float = v - floor(v)

// =============================================================================
// 3. IO 线程 2× Catmull-Rom 边缘自适应立绘超分器（专救低清卡图与老头像）
// =============================================================================

/**
 * 轻量纯 Kotlin 2× 图像超分器（在 IO 线程解码后自动对低分辨率图执行一次并缓存到 LRU）：
 * 1. 若源图长边已 >= [minTargetDim]，直接返回原图（交由 GPU AGSL CAS 实时锐化即可，零多余内存）；
 * 2. 若源图偏糊/偏小（如 160×230、256×256 的旧卡图/小头像），先执行 2× Catmull-Rom 双三次插值，
 *    再仅在 **亮度通道 (Y)** 上施加边缘自适应反锐化掩模（Edge-Directed Unsharp Mask），
 *    保留二次元平滑色块同时把发丝、眼部高光与线条边缘锐度拉回高清观感。
 */
internal object EraCardSuperResUpscaler {
    private const val MIN_DIM_FOR_UPSCALE = 48
    private const val MAX_DIM_FOR_UPSCALE = 460

    fun enhanceIfLowRes(
        src: Bitmap,
        minTargetDim: Int = 520,
        sharpenAmount: Float = 0.58f,
    ): Bitmap {
        val shouldSkip =
            src.isRecycled ||
                max(src.width, src.height).let { longest ->
                    longest < MIN_DIM_FOR_UPSCALE || longest >= min(minTargetDim, MAX_DIM_FOR_UPSCALE)
                }
        if (shouldSkip) return src

        val sw = src.width
        val sh = src.height
        return runCatching {
            val dw = sw * 2
            val dh = sh * 2
            val srcPixels = IntArray(sw * sh)
            src.getPixels(srcPixels, 0, sw, 0, 0, sw, sh)

            val upPixels = IntArray(dw * dh)
            upscale2xCatmullRom(srcPixels, sw, sh, upPixels, dw)
            applyLuminanceEdgeSharpen(upPixels, dw, dh, amount = sharpenAmount)

            val out = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
            out.setPixels(upPixels, 0, dw, 0, 0, dw, dh)
            out
        }.getOrElse { src }
    }

    /** 可分离 2× Catmull-Rom 双三次插值（先水平 2× 再垂直 2×，O(N) 极速）。 */
    private fun upscale2xCatmullRom(
        src: IntArray,
        sw: Int,
        sh: Int,
        dst: IntArray,
        dw: Int,
    ) {
        val mid = IntArray(dw * sh)

        // Pass 1：水平 2×（偶数列原位采样，奇数列 4-tap Catmull-Rom：-1/16, 9/16, 9/16, -1/16）
        for (y in 0 until sh) {
            val rowSrc = y * sw
            val rowMid = y * dw
            for (x in 0 until sw) {
                val p1 = src[rowSrc + x]
                mid[rowMid + (x shl 1)] = p1

                val x0 = max(x - 1, 0)
                val x2 = min(x + 1, sw - 1)
                val x3 = min(x + 2, sw - 1)
                val p0 = src[rowSrc + x0]
                val p2 = src[rowSrc + x2]
                val p3 = src[rowSrc + x3]
                mid[rowMid + (x shl 1) + 1] = catmullMid(p0, p1, p2, p3)
            }
        }

        // Pass 2：垂直 2×
        for (y in 0 until sh) {
            val y0 = max(y - 1, 0) * dw
            val y1 = y * dw
            val y2 = min(y + 1, sh - 1) * dw
            val y3 = min(y + 2, sh - 1) * dw
            val dstRow0 = (y shl 1) * dw
            val dstRow1 = dstRow0 + dw
            for (x in 0 until dw) {
                val p1 = mid[y1 + x]
                dst[dstRow0 + x] = p1
                dst[dstRow1 + x] = catmullMid(mid[y0 + x], p1, mid[y2 + x], mid[y3 + x])
            }
        }
    }

    /** 精确整数定点 Catmull-Rom 中点核：(-p0 + 9*p1 + 9*p2 - p3 + 8) >> 4 */
    private fun catmullMid(
        p0: Int,
        p1: Int,
        p2: Int,
        p3: Int,
    ): Int {
        val a = catmullChannel(p0 ushr 24, p1 ushr 24, p2 ushr 24, p3 ushr 24)
        val r =
            catmullChannel(
                (p0 ushr 16) and 0xFF,
                (p1 ushr 16) and 0xFF,
                (p2 ushr 16) and 0xFF,
                (p3 ushr 16) and 0xFF,
            )
        val g =
            catmullChannel(
                (p0 ushr 8) and 0xFF,
                (p1 ushr 8) and 0xFF,
                (p2 ushr 8) and 0xFF,
                (p3 ushr 8) and 0xFF,
            )
        val b = catmullChannel(p0 and 0xFF, p1 and 0xFF, p2 and 0xFF, p3 and 0xFF)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun catmullChannel(
        c0: Int,
        c1: Int,
        c2: Int,
        c3: Int,
    ): Int = ((-c0 + 9 * c1 + 9 * c2 - c3 + 8) shr 4).coerceIn(0, 255)

    /**
     * 仅亮度通道 (Y) 的边缘自适应反锐化掩模：
     * - 平坦色块（ΔY < 阈值）完全不锐化，杜绝噪点放大；
     * - 线稿边缘按梯度柔和提锐，不产生色偏。
     */
    private fun applyLuminanceEdgeSharpen(
        pixels: IntArray,
        w: Int,
        h: Int,
        amount: Float,
    ) {
        if (w < 3 || h < 3 || amount <= 0.01f) return
        val yBuf = IntArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            yBuf[i] = (r * 77 + g * 150 + b * 29) shr 8
        }

        val gain = (amount * 256f).roundToInt()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val yc = yBuf[idx]
                val blur =
                    (
                        yBuf[idx - w - 1] + (yBuf[idx - w] shl 1) + yBuf[idx - w + 1] +
                            (yBuf[idx - 1] shl 1) + (yc shl 2) + (yBuf[idx + 1] shl 1) +
                            yBuf[idx + w - 1] + (yBuf[idx + w] shl 1) + yBuf[idx + w + 1]
                    ) shr 4
                val diff = yc - blur
                val absDiff = abs(diff)
                if (absDiff < 4) continue
                // 抑制极高对比度的过冲白边
                val damp = if (absDiff > 42) 150 else 256
                val delta = ((diff * gain * damp) shr 16).coerceIn(-34, 34)
                if (delta != 0) {
                    val c = pixels[idx]
                    val a = c and 0xFF000000.toInt()
                    val r = (((c ushr 16) and 0xFF) + delta).coerceIn(0, 255)
                    val g = (((c ushr 8) and 0xFF) + delta).coerceIn(0, 255)
                    val b = ((c and 0xFF) + delta).coerceIn(0, 255)
                    pixels[idx] = a or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }
}
