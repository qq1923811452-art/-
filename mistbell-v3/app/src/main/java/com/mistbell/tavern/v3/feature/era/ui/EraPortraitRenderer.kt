@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "ReturnCount",
    "LoopWithTooManyJumpStatements",
    "FunctionNaming",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

private const val RIG_GRID_SIZE_FALLBACK = 64
private const val RIG_GRID_SIZE_AI = 128
private const val CAMERA_DISTANCE_FACTOR = 14f

private data class TapParticle(
    val id: Int,
    val startUv: Offset,
    val vx: Float,
    val vy: Float,
    val scale: Float,
    val zone: PortraitHitZone,
    val phaseOffset: Float,
)

/**
 * 128×128 融合绑骨控制图（A 恒为 255，保证无损读取）：
 * - R = 经两遍高斯盒滤平滑后的连续 2.5D 深度（杜绝发丝边缘阶跃撕裂）
 * - G = 低频柔和发梢/轻纱飘动权重（头部与面部严格归零）
 * - B = 扩大面部+前刘海刚体保护罩（确保五官与发际线永不扭曲）
 */
private data class PortraitAnatomyRig(
    val controlMap: Bitmap,
    val headCenterX: Float,
    val headCenterY: Float,
    val headDepth: Float,
)

private class GyroTargetBridge {
    @Volatile var targetX: Float = 0f

    @Volatile var targetY: Float = 0f
}

/** 120Hz 零重组物理时钟 + 二阶阻尼弹簧状态。 */
@Stable
private class Live2DPhysicsState {
    var timeSec: Float = 0f
    var gyroX: Float = 0f
    var gyroY: Float = 0f
    var gyroVelX: Float = 0f
    var gyroVelY: Float = 0f

    var pointerTargetX: Float = 0f
    var pointerTargetY: Float = 0f
    var pointerX: Float = 0f
    var pointerY: Float = 0f
    var pointerActive: Boolean = false

    val frameTick = mutableLongStateOf(0L)

    fun step(
        dtSec: Float,
        rawGyroX: Float,
        rawGyroY: Float,
    ) {
        val dt = dtSec.coerceIn(0.001f, 0.05f)
        timeSec += dt

        val stiffness = 34f
        val damping = 10.5f
        val accX = (rawGyroX - gyroX) * stiffness - gyroVelX * damping
        val accY = (rawGyroY - gyroY) * stiffness - gyroVelY * damping
        gyroVelX += accX * dt
        gyroVelY += accY * dt
        gyroX = (gyroX + gyroVelX * dt).coerceIn(-1.1f, 1.1f)
        gyroY = (gyroY + gyroVelY * dt).coerceIn(-1.1f, 1.1f)

        val goalX = if (pointerActive) pointerTargetX else 0f
        val goalY = if (pointerActive) pointerTargetY else 0f
        val alpha = 1f - exp(-dt * (if (pointerActive) 12f else 5.5f))
        pointerX += (goalX - pointerX) * alpha
        pointerY += (goalY - pointerY) * alpha

        frameTick.longValue++
    }
}

@Composable
private fun rememberPortraitGyroBridge(enabled: Boolean): GyroTargetBridge {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val bridge = remember { GyroTargetBridge() }

    DisposableEffect(context, enabled, isLandscape) {
        if (!enabled) {
            bridge.targetX = 0f
            bridge.targetY = 0f
            return@DisposableEffect onDispose {}
        }
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor =
            manager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (manager == null || sensor == null) {
            return@DisposableEffect onDispose {}
        }

        val rotMatrix = FloatArray(9)
        val orientation = FloatArray(3)
        var hasBaseline = false
        var basePitch = 0f
        var baseRoll = 0f
        val isAccelOnly = sensor.type == Sensor.TYPE_ACCELEROMETER

        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val rawPitch: Float
                    val rawRoll: Float
                    if (isAccelOnly) {
                        val ax = event.values.getOrElse(0) { 0f }
                        val ay = event.values.getOrElse(1) { 0f }
                        val az = event.values.getOrElse(2) { 9.8f }
                        rawPitch = atan2(ay, az)
                        rawRoll = atan2(ax, az)
                    } else {
                        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                        SensorManager.getOrientation(rotMatrix, orientation)
                        rawPitch = orientation[1]
                        rawRoll = orientation[2]
                    }

                    if (!hasBaseline) {
                        hasBaseline = true
                        basePitch = rawPitch
                        baseRoll = rawRoll
                    } else {
                        basePitch += (rawPitch - basePitch) * 0.008f
                        baseRoll += (rawRoll - baseRoll) * 0.008f
                    }

                    val dPitch = (rawPitch - basePitch).coerceIn(-0.44f, 0.44f) / 0.44f
                    val dRoll = (rawRoll - baseRoll).coerceIn(-0.44f, 0.44f) / 0.44f
                    if (isLandscape) {
                        bridge.targetX = (-dPitch).coerceIn(-1f, 1f)
                        bridge.targetY = dRoll.coerceIn(-1f, 1f)
                    } else {
                        bridge.targetX = dRoll.coerceIn(-1f, 1f)
                        bridge.targetY = dPitch.coerceIn(-1f, 1f)
                    }
                }

                override fun onAccuracyChanged(
                    sensor: Sensor?,
                    accuracy: Int,
                ) = Unit
            }

        runCatching {
            manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
        onDispose {
            runCatching { manager.unregisterListener(listener) }
        }
    }
    return bridge
}

/**
 * 形态学 + AI 深度融合绑骨（零脸部/发丝撕裂版）：
 * - 对 AI 深度做 2 遍 3×3 空间平滑消除细发丝上的离散跳变；
 * - 头部区域计算统一 `headDepth` 刚体平面，保证五官与前刘海整体位移零失真。
 */
@Suppress("NestedBlockDepth")
private fun analyzePortraitAnatomy(
    src: Bitmap,
    customDepth: Bitmap? = null,
    customMask: Bitmap? = null,
): PortraitAnatomyRig {
    val hasAiDepth = customDepth != null && !customDepth.isRecycled
    val n = if (hasAiDepth) RIG_GRID_SIZE_AI else RIG_GRID_SIZE_FALLBACK
    val count = n * n
    val small = Bitmap.createScaledBitmap(src, n, n, true)
    val pixels = IntArray(count)
    small.getPixels(pixels, 0, n, 0, 0, n, n)
    if (small !== src) small.recycle()

    val alphaArr = FloatArray(count)
    val dist = FloatArray(count)

    var skinSumX = 0f
    var skinSumY = 0f
    var skinWeight = 0f
    var upperSumX = 0f
    var upperSumY = 0f
    var upperWeight = 0f

    for (y in 0 until n) {
        val ny = y.toFloat() / (n - 1)
        val row = y * n
        for (x in 0 until n) {
            val nx = x.toFloat() / (n - 1)
            val idx = row + x
            val c = pixels[idx]
            val a = ((c ushr 24) and 0xFF) / 255f
            alphaArr[idx] = a
            dist[idx] = if (a > 0.14f) 999f else 0f

            if (a > 0.55f && ny in 0.06f..0.40f) {
                val centerBias = 1f - abs(nx - 0.5f) * 1.3f
                val wUpper = a * centerBias.coerceAtLeast(0.15f)
                upperSumX += nx * wUpper
                upperSumY += ny * wUpper
                upperWeight += wUpper

                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val isAnimeSkin = r > g && r > b && g > 0.34f && luma in 0.52f..0.96f && (r - b) in 0.03f..0.44f
                if (isAnimeSkin) {
                    val wSkin = wUpper * (1.2f - abs(ny - 0.22f) * 2.2f).coerceAtLeast(0.2f)
                    skinSumX += nx * wSkin
                    skinSumY += ny * wSkin
                    skinWeight += wSkin
                }
            }
        }
    }

    for (y in 0 until n) {
        val row = y * n
        for (x in 0 until n) {
            val idx = row + x
            var d = dist[idx]
            if (d == 0f) continue
            if (x > 0) d = min(d, dist[idx - 1] + 1f)
            if (y > 0) d = min(d, dist[idx - n] + 1f)
            if (x > 0 && y > 0) d = min(d, dist[idx - n - 1] + 1.414f)
            if (x < n - 1 && y > 0) d = min(d, dist[idx - n + 1] + 1.414f)
            dist[idx] = d
        }
    }
    var maxDist = 1f
    for (y in (n - 1) downTo 0) {
        val row = y * n
        for (x in (n - 1) downTo 0) {
            val idx = row + x
            var d = dist[idx]
            if (d == 0f) continue
            if (x < n - 1) d = min(d, dist[idx + 1] + 1f)
            if (y < n - 1) d = min(d, dist[idx + n] + 1f)
            if (x < n - 1 && y < n - 1) d = min(d, dist[idx + n + 1] + 1.414f)
            if (x > 0 && y < n - 1) d = min(d, dist[idx + n - 1] + 1.414f)
            dist[idx] = d
            if (d < 900f && d > maxDist) maxDist = d
        }
    }

    val headX =
        when {
            skinWeight > 2.5f -> (skinSumX / skinWeight).coerceIn(0.32f, 0.68f)
            upperWeight > 1.0f -> (upperSumX / upperWeight).coerceIn(0.34f, 0.66f)
            else -> 0.50f
        }
    val headY =
        when {
            skinWeight > 2.5f -> (skinSumY / skinWeight).coerceIn(0.14f, 0.34f)
            upperWeight > 1.0f -> (upperSumY / upperWeight).coerceIn(0.15f, 0.32f)
            else -> 0.23f
        }

    val extDepthPx =
        if (hasAiDepth && customDepth != null) {
            val s = Bitmap.createScaledBitmap(customDepth, n, n, true)
            IntArray(count).also { arr ->
                s.getPixels(arr, 0, n, 0, 0, n, n)
                if (s !== customDepth) s.recycle()
            }
        } else {
            null
        }
    val extMaskPx =
        customMask?.takeIf { !it.isRecycled }?.let { bmp ->
            val s = Bitmap.createScaledBitmap(bmp, n, n, true)
            IntArray(count).also { arr ->
                s.getPixels(arr, 0, n, 0, 0, n, n)
                if (s !== bmp) s.recycle()
            }
        }

    val chR = FloatArray(count)
    val chG = FloatArray(count)
    val chB = FloatArray(count)
    var headDepthAcc = 0f
    var headDepthWeight = 0f

    for (y in 0 until n) {
        val ny = y.toFloat() / (n - 1)
        val row = y * n
        for (x in 0 until n) {
            val nx = x.toFloat() / (n - 1)
            val idx = row + x
            val a = alphaArr[idx]
            val dNorm = (dist[idx] / maxDist).coerceIn(0f, 1f)

            // 扩大刚体护脸罩（完整涵盖五官 + 脸颊 + 前刘海），防止视差与风场扭曲脸部
            val fdx = (nx - headX) / 0.175f
            val fdy = (ny - headY) / 0.125f
            val faceProtect = exp(-(fdx * fdx + fdy * fdy) * 1.15f).coerceIn(0f, 1f)

            val autoDepth =
                if (a <= 0.05f) {
                    0.22f
                } else {
                    val relief = sqrt(dNorm)
                    val upperPop = (1f - smoothStep(0.25f, 0.96f, ny)) * 0.28f
                    val centerPop = exp(-((nx - headX) * (nx - headX)) / 0.09f) * 0.14f
                    (0.22f + relief * 0.50f + upperPop + centerPop).coerceIn(0.10f, 1f)
                }
            val aiDepth = extDepthPx?.let { ((it[idx] shr 16) and 0xFF) / 255f }
            val finalDepth = aiDepth ?: autoDepth

            if (a > 0.6f && faceProtect > 0.55f) {
                headDepthAcc += finalDepth * faceProtect
                headDepthWeight += faceProtect
            }

            val autoFluid =
                if (a <= 0.04f) {
                    0.35f
                } else {
                    // 仅对中下外侧发梢、裙摆与半透轻纱开放柔和飘动，彻底避开头部发际线与刚性细边
                    val radialFromSpine = smoothStep(0.11f, 0.32f, abs(nx - headX))
                    val belowHead = smoothStep(headY + 0.10f, headY + 0.34f, ny)
                    val lowerSkirt = smoothStep(headY + 0.24f, 0.84f, ny)
                    val footPin = 1f - smoothStep(0.86f, 0.97f, ny)
                    val veilSoft = if (a in 0.12f..0.86f) 0.65f * belowHead else 0f
                    val backHairBoost =
                        if (aiDepth != null) {
                            (1f - smoothStep(0.32f, 0.66f, aiDepth)) * 0.45f * radialFromSpine * belowHead
                        } else {
                            0f
                        }
                    val rawFluid = maxOf(radialFromSpine * lowerSkirt * 0.88f, veilSoft, backHairBoost)
                    (rawFluid * (1f - faceProtect) * footPin).coerceIn(0f, 1f)
                }
            val finalFluid =
                if (extMaskPx != null) {
                    ((extMaskPx[idx] shr 8) and 0xFF) / 255f
                } else {
                    autoFluid
                }

            chR[idx] = finalDepth
            chG[idx] = finalFluid
            chB[idx] = faceProtect
        }
    }

    val headDepth =
        if (headDepthWeight > 0.5f) {
            (headDepthAcc / headDepthWeight).coerceIn(0.35f, 0.92f)
        } else {
            0.70f
        }

    // 头部保护区向刚体深度平面收束 + 2 遍 3×3 空间平滑，彻底消除细发丝上的阶跃撕裂
    for (i in 0 until count) {
        chR[i] = chR[i] + (headDepth - chR[i]) * (chB[i] * 0.92f)
    }
    var curR = chR
    var curG = chG
    var curB = chB
    repeat(2) {
        val nextR = FloatArray(count)
        val nextG = FloatArray(count)
        val nextB = FloatArray(count)
        for (y in 0 until n) {
            for (x in 0 until n) {
                var sr = 0f
                var sg = 0f
                var sb = 0f
                var cnt = 0
                for (dy in -1..1) {
                    val yy = (y + dy).coerceIn(0, n - 1)
                    val row = yy * n
                    for (dx in -1..1) {
                        val xx = (x + dx).coerceIn(0, n - 1)
                        val k = row + xx
                        sr += curR[k]
                        sg += curG[k]
                        sb += curB[k]
                        cnt++
                    }
                }
                val dst = y * n + x
                nextR[dst] = sr / cnt
                nextG[dst] = sg / cnt
                nextB[dst] = sb / cnt
            }
        }
        curR = nextR
        curG = nextG
        curB = nextB
    }

    val outPixels = IntArray(count)
    for (i in 0 until count) {
        val ri = (curR[i].coerceIn(0f, 1f) * 255f).roundToInt()
        val gi = (curG[i].coerceIn(0f, 1f) * 255f).roundToInt()
        val bi = (curB[i].coerceIn(0f, 1f) * 255f).roundToInt()
        outPixels[i] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }

    val controlBitmap = Bitmap.createBitmap(outPixels, n, n, Bitmap.Config.ARGB_8888)
    return PortraitAnatomyRig(
        controlMap = controlBitmap,
        headCenterX = headX,
        headCenterY = headY,
        headDepth = headDepth,
    )
}

private fun smoothStep(
    edge0: Float,
    edge1: Float,
    x: Float,
): Float {
    val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun trimPortraitMargins(src: Bitmap): Bitmap {
    val w = src.width
    val h = src.height
    if (w <= 8 || h <= 8) return src
    val pixels = IntArray(w * h)
    src.getPixels(pixels, 0, w, 0, 0, w, h)
    var top = h
    var bottom = -1
    var left = w
    var right = -1

    for (y in 0 until h) {
        val rowOffset = y * w
        var rowHasOpaque = false
        for (x in 0 until w) {
            if ((pixels[rowOffset + x] ushr 24) > 8) {
                rowHasOpaque = true
                if (x < left) left = x
                if (x > right) right = x
            }
        }
        if (rowHasOpaque) {
            if (y < top) top = y
            bottom = y
        }
    }
    if (bottom < top || right < left) return src

    val safeBottom = (bottom + 2).coerceAtMost(h - 1)
    val symHPad = minOf(left, w - 1 - right)
    val innerW = (w - symHPad * 2).coerceAtLeast(1)
    val innerH = (safeBottom - top + 1).coerceAtLeast(1)

    val padX = maxOf(16, innerW / 36)
    val padTop = maxOf(16, innerH / 36)
    return runCatching {
        val out = Bitmap.createBitmap(innerW + padX * 2, innerH + padTop, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val srcRect = android.graphics.Rect(symHPad, top, symHPad + innerW, top + innerH)
        val dstRect = android.graphics.Rect(padX, padTop, padX + innerW, padTop + innerH)
        canvas.drawBitmap(src, srcRect, dstRect, null)
        out
    }.getOrDefault(src)
}

private fun isBitmapOpaqueNear(
    bmp: Bitmap,
    cx: Int,
    cy: Int,
): Boolean {
    val maxX = bmp.width - 1
    val maxY = bmp.height - 1
    for (dy in -2..2 step 2) {
        for (dx in -2..2 step 2) {
            val x = (cx + dx).coerceIn(0, maxX)
            val y = (cy + dy).coerceIn(0, maxY)
            if (((bmp.getPixel(x, y) ushr 24) and 0xFF) > 16) return true
        }
    }
    return false
}

/**
 * 120Hz 高帧率 2.5D AI 深度立绘核心画布：
 * - 单像素 GPU 纹理采样从 92 次压缩至 ~18 次 + 透明像素提前丢弃，稳锁高刷满帧；
 * - 头部刚体景深平面 + 2 遍平滑 AI 深度 + 低频丝滑风场，彻底根治脸部与发丝失真撕裂。
 */
@Composable
internal fun CrispPortraitCanvas(
    bitmap: Bitmap,
    renderHeightDp: Dp,
    ambient: Color?,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    touchEnabled: Boolean = true,
    intimate: Boolean = false,
    dimFactor: Float = 1f,
    interactionState: PortraitInteractionState? = null,
    onCharacterTap: ((PortraitHitZone) -> Unit)? = null,
    onCharacterLongPressTick: ((PortraitHitZone) -> Boolean)? = null,
    onCharacterVerticalSwipe: ((PortraitHitZone, Boolean) -> Unit)? = null,
    depthBitmap: Bitmap? = null,
    maskBitmap: Bitmap? = null,
) {
    val aspect = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
    val renderWidthDp = renderHeightDp * aspect
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop

    val anatomyRig by
        produceState<PortraitAnatomyRig?>(initialValue = null, bitmap, depthBitmap, maskBitmap) {
            value =
                withContext(Dispatchers.Default) {
                    runCatching { analyzePortraitAnatomy(bitmap, depthBitmap, maskBitmap) }.getOrNull()
                }
        }

    val gyroBridge = rememberPortraitGyroBridge(enabled = animate)
    val physics = remember { Live2DPhysicsState() }

    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        var prevNanos = 0L
        while (isActive) {
            withFrameNanos { nowNanos ->
                val dt =
                    if (prevNanos == 0L) {
                        0.016f
                    } else {
                        ((nowNanos - prevNanos) / 1_000_000_000f)
                    }
                prevNanos = nowNanos
                physics.step(dt, gyroBridge.targetX, gyroBridge.targetY)
            }
        }
    }

    val currentOnTap by rememberUpdatedState(onCharacterTap)
    val currentInteraction by rememberUpdatedState(interactionState)
    val tapWave = remember { Animatable(0f) }
    val blushAnim = remember { Animatable(if (intimate) 0.48f else 0f) }
    val springScaleY = remember { Animatable(1f) }
    val springTiltZ = remember { Animatable(0f) }
    val springOffsetX = remember { Animatable(0f) }

    var lastTapUv by remember { mutableStateOf(Offset(0.5f, 0.4f)) }
    var lastHitZone by remember { mutableStateOf(PortraitHitZone.BUST) }
    var particleSeq by remember { mutableIntStateOf(0) }
    val particles = remember { mutableStateListOf<TapParticle>() }
    val wardrobeWave = remember { Animatable(0f) }

    val targetStageX = interactionState?.stageOffsetXDp ?: 0f
    val animatedStageX by
        animateFloatAsState(
            targetValue = targetStageX,
            animationSpec = spring(dampingRatio = 0.66f, stiffness = Spring.StiffnessLow),
            label = "stageWalkX",
        )
    val targetDepth = interactionState?.stageDepthScale ?: 1f
    val animatedDepth by
        animateFloatAsState(
            targetValue = targetDepth,
            animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessLow),
            label = "stageDepth",
        )
    val walkDelta = targetStageX - animatedStageX
    val walkBobPx = if (abs(walkDelta) > 0.8f) -abs(sin(animatedStageX * 0.22f)) * 11f else 0f
    val walkLeanDeg = (walkDelta * 0.048f).coerceIn(-2.4f, 2.4f)
    val actionSeq = currentInteraction?.actionSeq ?: 0
    val actionJumpY = remember { Animatable(0f) }
    val actionShakeX = remember { Animatable(0f) }

    LaunchedEffect(actionSeq) {
        val act = currentInteraction?.currentAction ?: PortraitActionType.NONE
        if (!animate || actionSeq == 0 || act == PortraitActionType.NONE) return@LaunchedEffect
        actionJumpY.snapTo(0f)
        actionShakeX.snapTo(0f)
        springOffsetX.snapTo(0f)
        springTiltZ.snapTo(0f)
        springScaleY.snapTo(1f)
        when (act) {
            PortraitActionType.NOD_BOW -> {
                launch {
                    springScaleY.animateTo(0.962f, tween(150))
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.48f, stiffness = 360f))
                }
                launch {
                    actionJumpY.animateTo(10f, tween(150))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 340f))
                }
            }
            PortraitActionType.HAPPY_HOP -> {
                launch {
                    actionJumpY.animateTo(-22f, tween(130, easing = FastOutSlowInEasing))
                    actionJumpY.animateTo(0f, tween(115))
                    actionJumpY.animateTo(-13f, tween(105))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.44f, stiffness = 420f))
                }
                launch {
                    springScaleY.snapTo(1.035f)
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 380f))
                }
            }
            PortraitActionType.SHY_FIDGET -> {
                launch {
                    springTiltZ.animateTo(-2.2f, tween(180))
                    springTiltZ.animateTo(1.9f, tween(210))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 280f))
                }
                launch {
                    blushAnim.animateTo(0.90f, tween(180))
                    blushAnim.animateTo(if (intimate) 0.54f else 0.22f, tween(1100))
                }
            }
            PortraitActionType.STARTLE_JUMP -> {
                launch {
                    actionJumpY.animateTo(-26f, tween(95, easing = FastOutSlowInEasing))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.36f, stiffness = 480f))
                }
                launch {
                    springScaleY.snapTo(1.048f)
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.34f, stiffness = 480f))
                }
                launch {
                    blushAnim.animateTo(0.78f, tween(150))
                    blushAnim.animateTo(if (intimate) 0.52f else 0.16f, tween(1000))
                }
            }
            PortraitActionType.SEDUCTIVE_LEAN -> {
                launch {
                    blushAnim.animateTo(1f, tween(220))
                    springScaleY.animateTo(1.03f, tween(240))
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.54f, stiffness = 260f))
                }
                launch {
                    springTiltZ.animateTo(1.7f, tween(260))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 240f))
                }
            }
            PortraitActionType.SHIVER_TREMBLE -> {
                launch {
                    blushAnim.animateTo(1f, tween(100))
                    repeat(6) { idx ->
                        actionShakeX.animateTo(
                            (if (idx % 2 == 0) 7.5f else -7.5f) * (1f - idx * 0.14f),
                            tween(40),
                        )
                    }
                    actionShakeX.animateTo(0f, spring(dampingRatio = 0.4f, stiffness = 500f))
                    blushAnim.animateTo(if (intimate) 0.62f else 0.25f, tween(1500))
                }
            }
            PortraitActionType.PROUD_SWAY -> {
                launch {
                    springTiltZ.animateTo(1.8f, tween(200))
                    springTiltZ.animateTo(-1.4f, tween(240))
                    springTiltZ.animateTo(0f, spring(dampingRatio = 0.48f, stiffness = 300f))
                }
                launch {
                    springScaleY.animateTo(1.024f, tween(180))
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 360f))
                }
            }
            PortraitActionType.DOZE_RELAX -> {
                launch {
                    springScaleY.animateTo(0.976f, tween(360))
                    springScaleY.animateTo(1f, spring(dampingRatio = 0.65f, stiffness = 220f))
                }
                launch {
                    actionJumpY.animateTo(8f, tween(360))
                    actionJumpY.animateTo(0f, spring(dampingRatio = 0.65f, stiffness = 220f))
                }
            }
            PortraitActionType.NONE -> Unit
        }
    }

    val wardrobeSeq = currentInteraction?.wardrobeWaveSeq ?: 0
    LaunchedEffect(wardrobeSeq) {
        if (!animate || wardrobeSeq == 0) return@LaunchedEffect
        wardrobeWave.snapTo(0.001f)
        wardrobeWave.animateTo(1f, tween(durationMillis = 900, easing = FastOutSlowInEasing))
        wardrobeWave.snapTo(0f)
    }
    var waveJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(intimate) {
        blushAnim.animateTo(if (intimate) 0.48f else 0f, tween(500))
    }

    val holder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val targetHeightPx = with(density) { renderHeightDp.toPx() }.coerceAtLeast(1f)
            val scale = (targetHeightPx / bitmap.height.coerceAtLeast(1)).coerceAtLeast(1f)
            val sharpness = ((scale - 1f) * 0.12f + 0.22f).coerceIn(0.22f, 0.44f)
            rememberLive2DPortraitShader(
                bitmap = bitmap,
                rig = anatomyRig,
                hasAiDepth = depthBitmap != null && !depthBitmap.isRecycled,
                ambient = ambient,
                sharpness = sharpness,
                intimate = intimate,
            )
        } else {
            null
        }

    fun spawnParticles(
        uvX: Float,
        uvY: Float,
        zone: PortraitHitZone,
    ) {
        particles.clear()
        val count = if (zone == PortraitHitZone.BUST || zone == PortraitHitZone.CHEEK) 7 else 6
        repeat(count) { i ->
            val angle = (-PI * 0.80 + (PI * 0.60) * (i.toFloat() / (count - 1).coerceAtLeast(1))).toFloat()
            val speed = 0.085f + Random.nextFloat() * 0.070f
            particles +=
                TapParticle(
                    id = ++particleSeq,
                    startUv = Offset(uvX + (Random.nextFloat() - 0.5f) * 0.08f, uvY),
                    vx = cos(angle) * speed * 0.65f,
                    vy = sin(angle) * speed - 0.055f,
                    scale = 0.78f + Random.nextFloat() * 0.45f,
                    zone = zone,
                    phaseOffset = Random.nextFloat() * 6.28f,
                )
        }
        waveJob?.cancel()
        waveJob =
            scope.launch {
                tapWave.snapTo(0.001f)
                tapWave.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 860, easing = FastOutSlowInEasing),
                )
                tapWave.snapTo(0f)
                particles.clear()
            }
    }

    val currentBitmap by rememberUpdatedState(bitmap)
    val currentLongPressTick by rememberUpdatedState(onCharacterLongPressTick)
    val currentVerticalSwipe by rememberUpdatedState(onCharacterVerticalSwipe)

    val interactiveModifier =
        if (animate && touchEnabled) {
            Modifier.pointerInput(animate, touchEnabled) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (down.isConsumed) return@awaitEachGesture
                    val w = size.width.coerceAtLeast(1).toFloat()
                    val h = size.height.coerceAtLeast(1).toFloat()
                    val activeBmp = currentBitmap

                    val sx = ((1f - (springScaleY.value - 1f) * 0.38f) * animatedDepth).coerceAtLeast(0.5f)
                    val sy = (springScaleY.value * animatedDepth).coerceAtLeast(0.5f)
                    val pivotX = w * 0.5f
                    val pivotY = h

                    fun localXOf(px: Float): Float = (px - pivotX) / sx + pivotX

                    fun localYOf(py: Float): Float = (py - pivotY) / sy + pivotY

                    val localX = localXOf(down.position.x)
                    val localY = localYOf(down.position.y)
                    if (localX !in 0f..w || localY !in 0f..h) {
                        return@awaitEachGesture
                    }
                    val uvX = (localX / w).coerceIn(0f, 1f)
                    val uvY = (localY / h).coerceIn(0f, 1f)

                    if (activeBmp.isRecycled || activeBmp.config == Bitmap.Config.HARDWARE) {
                        return@awaitEachGesture
                    }
                    val bmpX = (uvX * (activeBmp.width - 1)).toInt().coerceIn(0, activeBmp.width - 1)
                    val bmpY = (uvY * (activeBmp.height - 1)).toInt().coerceIn(0, activeBmp.height - 1)
                    if (!isBitmapOpaqueNear(activeBmp, bmpX, bmpY)) {
                        return@awaitEachGesture
                    }

                    down.consume()
                    val zone = resolvePortraitHitZone(uvX, uvY)
                    physics.pointerActive = true
                    physics.pointerTargetX = ((uvX - 0.5f) * 2f).coerceIn(-1f, 1f)
                    physics.pointerTargetY = ((uvY - 0.35f) * 2f).coerceIn(-1f, 1f)

                    var totalDrag = 0f
                    var totalDragX = 0f
                    var netDragY = 0f
                    var patTriggered = false
                    var swipeYTriggered = false
                    var stageMoved = false
                    var longPressTriggered = false
                    val pointerId = down.id

                    val gazeJob =
                        scope.launch {
                            delay(550)
                            while (!patTriggered && !stageMoved && !swipeYTriggered && totalDrag <= touchSlop) {
                                longPressTriggered = true
                                lastTapUv = Offset(uvX, uvY)
                                lastHitZone = zone
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                spawnParticles(uvX, uvY, zone)
                                val maxed = currentLongPressTick?.invoke(zone) ?: false
                                if (maxed) break
                                delay(260)
                            }
                        }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (change.isConsumed) {
                                gazeJob.cancel()
                                return@awaitEachGesture
                            }
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            val delta = change.positionChange()
                            totalDrag += hypot(delta.x, delta.y)
                            totalDragX += abs(delta.x)
                            netDragY += delta.y

                            val curUvX = (localXOf(change.position.x) / w).coerceIn(0f, 1f)
                            val curUvY = (localYOf(change.position.y) / h).coerceIn(0f, 1f)
                            physics.pointerTargetX = ((curUvX - 0.5f) * 2f).coerceIn(-1f, 1f)
                            physics.pointerTargetY = ((curUvY - 0.35f) * 2f).coerceIn(-1f, 1f)

                            if (totalDrag > touchSlop) {
                                gazeJob.cancel()
                                val isVerticalDominant = abs(netDragY) > totalDragX * 1.35f
                                if (isVerticalDominant && abs(netDragY) > 38f && !swipeYTriggered && !stageMoved) {
                                    change.consume()
                                    swipeYTriggered = true
                                    lastTapUv = Offset(uvX, uvY)
                                    lastHitZone = zone
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    currentVerticalSwipe?.invoke(zone, netDragY < 0f)
                                    spawnParticles(uvX, uvY, zone)
                                } else if ((zone == PortraitHitZone.HEAD || zone == PortraitHitZone.CHEEK) &&
                                    abs(delta.x) > 1.2f && !swipeYTriggered
                                ) {
                                    change.consume()
                                    val tiltTarget = ((curUvX - 0.5f) * 5.2f).coerceIn(-2.4f, 2.4f)
                                    scope.launch { springTiltZ.snapTo(tiltTarget) }
                                    if (totalDragX > 42f && !patTriggered) {
                                        patTriggered = true
                                        lastTapUv = Offset(curUvX, curUvY)
                                        lastHitZone = zone
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        currentOnTap?.invoke(zone)
                                        spawnParticles(curUvX, curUvY, zone)
                                    }
                                } else if (zone != PortraitHitZone.HEAD && zone != PortraitHitZone.CHEEK &&
                                    abs(delta.x) > 0.8f && !swipeYTriggered
                                ) {
                                    change.consume()
                                    stageMoved = true
                                    currentInteraction?.onStageDrag(delta.x / density.density)
                                }
                            }
                        }
                    } finally {
                        gazeJob.cancel()
                        physics.pointerActive = false
                    }

                    if (patTriggered || stageMoved || swipeYTriggered || longPressTriggered) {
                        scope.launch {
                            springTiltZ.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = 280f))
                        }
                        return@awaitEachGesture
                    }

                    lastTapUv = Offset(uvX, uvY)
                    lastHitZone = zone
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    currentOnTap?.invoke(zone)
                    spawnParticles(uvX, uvY, zone)
                }
            }
        } else {
            Modifier
        }

    val stageShiftPx = with(density) { animatedStageX.dp.toPx() }
    val sized =
        modifier
            .width(renderWidthDp)
            .height(renderHeightDp)
            .offset {
                IntOffset(
                    x = (springOffsetX.value + actionShakeX.value + stageShiftPx).roundToInt(),
                    y = (actionJumpY.value + walkBobPx).roundToInt(),
                )
            }
            .then(interactiveModifier)
            .graphicsLayer {
                if (animate) physics.frameTick.longValue
                val combinedX = (physics.gyroX * 0.72f + physics.pointerX * 0.28f).coerceIn(-1f, 1f)
                val combinedY = (physics.gyroY * 0.72f + physics.pointerY * 0.28f).coerceIn(-1f, 1f)

                alpha = dimFactor
                cameraDistance = CAMERA_DISTANCE_FACTOR * density.density
                rotationY = if (animate) combinedX * 2.2f else 0f
                rotationX = if (animate) -combinedY * 1.4f else 0f
                scaleY = springScaleY.value * animatedDepth
                scaleX = (1f - (springScaleY.value - 1f) * 0.38f) * animatedDepth
                rotationZ = springTiltZ.value + walkLeanDeg + (if (animate) combinedX * 0.6f else 0f)
                transformOrigin = TransformOrigin(0.5f, 1.0f)
            }

    Box(modifier = sized) {
        if (holder != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Canvas(modifier = Modifier.matchParentSize()) {
                if (animate) physics.frameTick.longValue

                val timeSec = if (animate) physics.timeSec else 0f
                val parX = if (animate) (physics.gyroX * 0.78f + physics.pointerX * 0.30f).coerceIn(-1.05f, 1.05f) else 0f
                val parY = if (animate) (physics.gyroY * 0.78f + physics.pointerY * 0.30f).coerceIn(-1.05f, 1.05f) else 0f
                val wave = tapWave.value
                val stateBlush =
                    when {
                        intimate -> 0.48f
                        currentInteraction?.clothingState?.isUndressed == true -> 0.42f
                        currentInteraction?.clothingState == EraClothingState.LOOSENED -> 0.24f
                        else -> 0f
                    }
                val blush = maxOf(blushAnim.value, stateBlush)
                val zoneCode =
                    when (lastHitZone) {
                        PortraitHitZone.HEAD, PortraitHitZone.CHEEK -> 1f
                        PortraitHitZone.BUST, PortraitHitZone.HANDS -> 2f
                        PortraitHitZone.SKIRT -> 3f
                    }

                if (animate) {
                    drawCinematicStageParticles(
                        timeSec = timeSec,
                        parallaxX = -parX * 0.55f,
                        parallaxY = -parY * 0.38f,
                        intimate = intimate,
                        ambient = ambient,
                        isForeground = false,
                    )
                }

                holder.shader.setFloatUniform("uDstSize", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                holder.shader.setFloatUniform(
                    "uAmbient",
                    ambient?.red ?: 1f,
                    ambient?.green ?: 1f,
                    ambient?.blue ?: 1f,
                    if (ambient != null) 0.16f else 0f,
                )
                holder.shader.setFloatUniform("uTime", timeSec)
                holder.shader.setFloatUniform("uParallax", parX, parY, physics.pointerX, physics.pointerY)
                holder.shader.setFloatUniform("uTap", lastTapUv.x, lastTapUv.y, wave, zoneCode)
                holder.shader.setFloatUniform("uBlush", blush)
                holder.shader.setFloatUniform("uWardrobeWave", wardrobeWave.value)
                holder.paint.shader = holder.shader
                drawContext.canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, holder.paint)

                if (animate) {
                    drawCinematicStageParticles(
                        timeSec = timeSec,
                        parallaxX = parX * 1.15f,
                        parallaxY = parY * 0.85f,
                        intimate = intimate,
                        ambient = ambient,
                        isForeground = true,
                    )
                }
                if (wave > 0.001f) {
                    drawTapFeedbackOverlay(lastTapUv, wave, lastHitZone, particles)
                }
            }
        } else {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier =
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            if (animate) physics.frameTick.longValue
                            val timeSec = if (animate) physics.timeSec else 0f
                            val parX = if (animate) physics.gyroX else 0f
                            val parY = if (animate) physics.gyroY else 0f
                            if (animate) {
                                drawCinematicStageParticles(timeSec, -parX * 0.5f, -parY * 0.35f, intimate, ambient, false)
                            }
                            drawLegacyPortrait(ambient)
                            if (animate) {
                                drawCinematicStageParticles(timeSec, parX * 1.1f, parY * 0.8f, intimate, ambient, true)
                            }
                            val wave = tapWave.value
                            if (wave > 0.001f) {
                                drawTapFeedbackOverlay(lastTapUv, wave, lastHitZone, particles)
                            }
                        },
            )
        }
    }
}

private fun DrawScope.drawCinematicStageParticles(
    timeSec: Float,
    parallaxX: Float,
    parallaxY: Float,
    intimate: Boolean,
    ambient: Color?,
    isForeground: Boolean,
) {
    val primaryColor =
        when {
            intimate -> Color(0xFFFF98C6)
            ambient != null -> lerp(Color(0xFFFFE5A6), ambient, 0.42f)
            else -> Color(0xFFFFE49E)
        }
    val secondaryColor =
        when {
            intimate -> Color(0xFFFFCCE4)
            ambient != null -> lerp(Color(0xFF9CE8FF), ambient, 0.35f)
            else -> Color(0xFFB5DCFF)
        }

    val count = if (isForeground) 4 else 5
    val shiftX = parallaxX * size.width * (if (isForeground) 0.045f else 0.025f)
    val shiftY = parallaxY * size.height * (if (isForeground) 0.030f else 0.016f)

    for (i in 0 until count) {
        val seed = (i + (if (isForeground) 11 else 1)) * 1.61803f
        val xBase =
            if (isForeground) {
                if (i % 2 == 0) 0.10f + (i * 0.08f) else 0.90f - (i * 0.07f)
            } else {
                0.14f + 0.72f * ((sin(timeSec * 0.28f + seed * 3.1f) + 1f) * 0.5f)
            }
        val driftX = sin(timeSec * (0.42f + i * 0.05f) + seed * 2.4f) * 0.045f
        val yCycle = (timeSec * (if (isForeground) 0.050f else 0.034f + i * 0.004f) + seed * 0.37f) % 1.0f
        val yNorm = 0.94f - yCycle * 0.84f
        val pulse = (sin(timeSec * (2.0f + i * 0.3f) + seed * 4.5f) + 1f) * 0.5f
        val edgeFade = sin(yCycle * PI.toFloat()).coerceIn(0f, 1f)
        val alpha = ((if (isForeground) 0.18f else 0.10f) + 0.24f * pulse) * edgeFade
        val radius = (if (isForeground) 2.5f else 4.0f) * density * (0.75f + (i % 3) * 0.25f)
        val center = Offset((xBase + driftX) * size.width + shiftX, yNorm * size.height + shiftY)
        val col = if (i % 2 == 0) primaryColor else secondaryColor

        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(col.copy(alpha = alpha), Color.Transparent),
                    center = center,
                    radius = radius * 2.5f,
                ),
            radius = radius * 2.5f,
            center = center,
        )
        if (isForeground && i % 2 == 0 && alpha > 0.14f) {
            drawMiniStar(center, radius * 1.15f, Color.White.copy(alpha = alpha * 0.9f))
        }
    }
}

private fun DrawScope.drawTapFeedbackOverlay(
    tapUv: Offset,
    progress: Float,
    zone: PortraitHitZone,
    particles: List<TapParticle>,
) {
    val center = Offset(tapUv.x * size.width, tapUv.y * size.height)
    val ringColor =
        when (zone) {
            PortraitHitZone.HEAD -> Color(0xFFFFE59E)
            PortraitHitZone.CHEEK -> Color(0xFFFF9EBB)
            PortraitHitZone.HANDS -> Color(0xFF6EE7B7)
            PortraitHitZone.BUST -> Color(0xFFFF85B3)
            PortraitHitZone.SKIRT -> Color(0xFF8BE9FD)
        }

    val ringAlpha = (1f - progress).coerceIn(0f, 1f) * 0.50f
    val ringRadius = (16f + progress * 70f) * density
    drawCircle(
        brush =
            Brush.radialGradient(
                colors = listOf(Color.Transparent, ringColor.copy(alpha = ringAlpha), Color.Transparent),
                center = center,
                radius = ringRadius,
            ),
        radius = ringRadius,
        center = center,
    )

    val fade = sin(progress * PI.toFloat()).coerceIn(0f, 1f)
    particles.forEach { p ->
        val px = (p.startUv.x + p.vx * progress + sin(progress * 5f + p.phaseOffset) * 0.016f) * size.width
        val py = (p.startUv.y + p.vy * progress) * size.height
        val r = 6.0f * density * p.scale * (0.6f + 0.4f * fade)

        when (p.zone) {
            PortraitHitZone.BUST, PortraitHitZone.CHEEK ->
                drawMiniHeart(Offset(px, py), r, ringColor.copy(alpha = fade * 0.90f))
            PortraitHitZone.HEAD, PortraitHitZone.HANDS ->
                drawMiniStar(Offset(px, py), r * 1.15f, ringColor.copy(alpha = fade * 0.94f))
            PortraitHitZone.SKIRT -> {
                drawCircle(
                    color = ringColor.copy(alpha = fade * 0.85f),
                    radius = r * 0.55f,
                    center = Offset(px, py),
                )
            }
        }
    }
}

private fun DrawScope.drawMiniHeart(
    c: Offset,
    r: Float,
    color: Color,
) {
    val path =
        Path().apply {
            moveTo(c.x, c.y + r * 0.85f)
            cubicTo(c.x - r * 1.5f, c.y - r * 0.1f, c.x - r * 0.75f, c.y - r * 1.2f, c.x, c.y - r * 0.35f)
            cubicTo(c.x + r * 0.75f, c.y - r * 1.2f, c.x + r * 1.5f, c.y - r * 0.1f, c.x, c.y + r * 0.85f)
            close()
        }
    drawPath(path, color)
}

private fun DrawScope.drawMiniStar(
    c: Offset,
    r: Float,
    color: Color,
) {
    val inner = r * 0.30f
    val path =
        Path().apply {
            moveTo(c.x, c.y - r)
            quadraticTo(c.x + inner, c.y - inner, c.x + r, c.y)
            quadraticTo(c.x + inner, c.y + inner, c.x, c.y + r)
            quadraticTo(c.x - inner, c.y + inner, c.x - r, c.y)
            quadraticTo(c.x - inner, c.y - inner, c.x, c.y - r)
            close()
        }
    drawPath(path, color)
}

private fun ContentDrawScope.drawLegacyPortrait(ambient: Color?) {
    drawContent()
    ambient?.let { tint ->
        drawRect(color = tint.copy(alpha = 0.14f), blendMode = BlendMode.SrcAtop)
    }
    val fadeTop = size.height * 0.95f
    drawRect(
        brush =
            Brush.verticalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startY = fadeTop,
                endY = size.height,
            ),
        topLeft = Offset(0f, fadeTop),
        size = Size(size.width, size.height - fadeTop),
        blendMode = BlendMode.DstIn,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class Live2DShaderHolder(
    val shader: RuntimeShader,
    val paint: android.graphics.Paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG),
    val fallbackRigBitmap: Bitmap =
        Bitmap.createBitmap(intArrayOf(0xFF804000.toInt()), 1, 1, Bitmap.Config.ARGB_8888),
)

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun rememberLive2DPortraitShader(
    bitmap: Bitmap,
    rig: PortraitAnatomyRig?,
    hasAiDepth: Boolean,
    ambient: Color?,
    sharpness: Float,
    intimate: Boolean,
): Live2DShaderHolder? {
    val holder =
        remember {
            runCatching {
                val runtimeShader =
                    RuntimeShader(PORTRAIT_LIVE2D_AGSL).apply {
                        setFloatUniform("uFeatherStart", 0.95f)
                        setFloatUniform("uTime", 0f)
                        setFloatUniform("uParallax", 0f, 0f, 0f, 0f)
                        setFloatUniform("uTap", 0.5f, 0.4f, 0f, 0f)
                        setFloatUniform("uBlush", 0f)
                        setFloatUniform("uWardrobeWave", 0f)
                        setFloatUniform("uHeadAnchor", 0.50f, 0.23f, 0.70f, 0f)
                        setFloatUniform("uRigSize", 1f, 1f)
                        setFloatUniform("uHasAiDepth", 0f)
                    }
                Live2DShaderHolder(runtimeShader)
            }.getOrNull()
        } ?: return null

    remember(holder, bitmap) {
        val texShader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        holder.shader.setInputShader("uTex", texShader)
        holder.shader.setFloatUniform("uSrcSize", bitmap.width.toFloat(), bitmap.height.toFloat())
        true
    }

    remember(holder, rig, hasAiDepth) {
        val mapBmp = rig?.controlMap ?: holder.fallbackRigBitmap
        val rigShader = BitmapShader(mapBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        holder.shader.setInputShader("uRigTex", rigShader)
        holder.shader.setFloatUniform("uRigSize", mapBmp.width.toFloat(), mapBmp.height.toFloat())
        holder.shader.setFloatUniform(
            "uHeadAnchor",
            rig?.headCenterX ?: 0.50f,
            rig?.headCenterY ?: 0.23f,
            rig?.headDepth ?: 0.70f,
            0f,
        )
        holder.shader.setFloatUniform("uHasAiDepth", if (hasAiDepth) 1f else 0f)
        true
    }

    remember(holder, ambient, sharpness, intimate) {
        holder.shader.setFloatUniform(
            "uAmbient",
            ambient?.red ?: 1f,
            ambient?.green ?: 1f,
            ambient?.blue ?: 1f,
            if (ambient != null) 0.16f else 0f,
        )
        holder.shader.setFloatUniform("uSharpness", sharpness)
        holder.shader.setFloatUniform("uBreathRate", if (intimate) 2.25f else 1.50f)
        true
    }

    return holder
}

/**
 * 120Hz 高速零失真 2.5D AI 深度着色器（总采样 ~18 次/不透明像素，透明区 10 次即提前返回）：
 * - 头部与前刘海锁死至刚体深度平面 `uHeadAnchor.z`，杜绝五官与细发丝拉扯重影；
 * - 复用 4 邻域采样同时完成边缘感知锐化 + 轮廓法线动态边缘光；
 * - 复用 128×128 平滑 AI 深度图完成柔和 2.5D 视差 + 3D 微浮雕光影与层间微阴影。
 */
private const val PORTRAIT_LIVE2D_AGSL = """
uniform shader uTex;
uniform shader uRigTex;
uniform float2 uSrcSize;
uniform float2 uRigSize;
uniform float2 uDstSize;
uniform float4 uHeadAnchor;
uniform float uHasAiDepth;
uniform float4 uAmbient;
uniform float uSharpness;
uniform float uFeatherStart;
uniform float uTime;
uniform float4 uParallax;
uniform float4 uTap;
uniform float uBlush;
uniform float uBreathRate;
uniform float uWardrobeWave;

half4 sampleTexel(float2 ij) {
    float2 p = clamp(ij, float2(0.0), uSrcSize - 1.0) + 0.5;
    return uTex.eval(p);
}

half4 sampleBilinear(float2 pos) {
    float2 f = fract(pos);
    float2 b = floor(pos);
    half4 c00 = sampleTexel(b);
    half4 c10 = sampleTexel(b + float2(1.0, 0.0));
    half4 c01 = sampleTexel(b + float2(0.0, 1.0));
    half4 c11 = sampleTexel(b + float2(1.0, 1.0));
    return mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
}

float3 sampleRigFast(float2 uv) {
    float2 maxC = max(uRigSize - 1.0, float2(0.0));
    float2 p = clamp(uv, float2(0.0), float2(1.0)) * maxC + 0.5;
    return float3(uRigTex.eval(p).rgb);
}

float3 sampleRigBilinear(float2 uv) {
    float2 maxC = max(uRigSize - 1.0, float2(0.0));
    float2 p = clamp(uv, float2(0.0), float2(1.0)) * maxC;
    float2 b = floor(p);
    float2 f = fract(p);
    float3 r00 = float3(uRigTex.eval(clamp(b, float2(0.0), maxC) + 0.5).rgb);
    float3 r10 = float3(uRigTex.eval(clamp(b + float2(1.0, 0.0), float2(0.0), maxC) + 0.5).rgb);
    float3 r01 = float3(uRigTex.eval(clamp(b + float2(0.0, 1.0), float2(0.0), maxC) + 0.5).rgb);
    float3 r11 = float3(uRigTex.eval(clamp(b + float2(1.0, 1.0), float2(0.0), maxC) + 0.5).rgb);
    return mix(mix(r00, r10, f.x), mix(r01, r11, f.x), f.y);
}

float luma(float3 c) {
    return dot(c, float3(0.299, 0.587, 0.114));
}

half4 main(float2 fragCoord) {
    float2 rawUv = fragCoord / max(uDstSize, float2(1.0));
    float aspect = uDstSize.x / max(uDstSize.y, 1.0);

    // 4-tap 双线性采样 128×128 平滑控制图（R=平滑AI深度, G=流体权重, B=护脸刚体罩）
    float3 rig = sampleRigBilinear(rawUv);
    float smoothDepth = rig.r;
    float fluidMask = rig.g;
    float faceProtect = rig.b;

    // 1. 非对称真实生理呼吸（胸腔柔和起伏，面部整体同步微抬不拉伸）
    float breathPhase = uTime * uBreathRate;
    float breathCurve = pow(0.5 + 0.5 * sin(breathPhase), 1.5) * 2.0 - 1.0;
    float breathLag = sin(breathPhase - 0.55);

    float footFree = 1.0 - smoothstep(0.76, 0.96, rawUv.y);
    float upperLift = (1.0 - smoothstep(uHeadAnchor.y + 0.06, 0.86, rawUv.y)) * footFree;

    float chestCenterY = clamp(uHeadAnchor.y + 0.20, 0.34, 0.56);
    float dyChest = (rawUv.y - chestCenterY) / 0.14;
    float dxChest = (rawUv.x - uHeadAnchor.x) / 0.22;
    float chestEnv = exp(-(dyChest * dyChest + dxChest * dxChest * 0.45)) * (1.0 - faceProtect);
    float2 breathDisp = float2(
        -(rawUv.x - uHeadAnchor.x) * chestEnv * (breathCurve * 0.5 + 0.5) * 0.011,
        -breathCurve * 0.0062 * upperLift - breathCurve * 0.0032 * chestEnv
    );

    // 2. 柔和 C1 连续 2.5D 视差：头部锁死刚体深度平面，彻底杜绝五官与细发丝拉扯
    float aiGain = (uHasAiDepth > 0.5) ? 1.15 : 0.82;
    float2 parRay = float2(-uParallax.x * 0.024 * aiGain, -uParallax.y * 0.016 * aiGain) * footFree;
    float rigidDepth = mix(smoothDepth, uHeadAnchor.z, faceProtect);
    float2 midUv = rawUv + parRay * (rigidDepth - 0.50);
    float dMid = mix(sampleRigFast(midUv).r, uHeadAnchor.z, faceProtect);
    float dFinal = mix(rigidDepth, dMid, 0.35 * (1.0 - faceProtect));
    float2 parallaxDisp = parRay * (dFinal - 0.50);

    // 3. 柔和双频低频风场（彻底移除会撕裂细双马尾的高频 13.0 锯齿波）
    float gust = 0.65 + 0.35 * sin(uTime * 0.42 + rawUv.x * 1.2);
    float wind = (sin(uTime * 1.75 - rawUv.y * 3.4 + rawUv.x * 1.6) +
                  sin(uTime * 2.85 - rawUv.y * 5.6 - rawUv.x * 2.1) * 0.38) * gust +
                 breathLag * 0.18;
    float2 clothDisp = float2(
        wind * 0.0064 * fluidMask,
        cos(uTime * 1.90 - rawUv.y * 4.2) * 0.0024 * fluidMask
    );

    float2 idleDisp = float2(cos(uTime * 0.88) * 0.0030 * upperLift, 0.0);

    // 4. 点击软体波动 + 换装丝绸光浪（幅度柔和不破线稿）
    float2 tapDisp = float2(0.0);
    float tapRippleLight = 0.0;
    if (uTap.z > 0.001 && uTap.z < 0.999) {
        float t = uTap.z;
        float damp = exp(-t * 4.2) * (1.0 - t);
        float2 d = (rawUv - uTap.xy) * float2(aspect, 1.0);
        float dist = length(d);
        float2 dir = d / max(dist, 0.001);
        float safeZone = 1.0 - faceProtect * 0.85;
        if (uTap.w > 1.5 && uTap.w < 2.5) {
            float jellyEnv = exp(-dist * dist / 0.030) * safeZone;
            tapDisp = -dir * sin(t * 24.0 - dist * 14.0) * damp * jellyEnv * 0.015;
            tapDisp.y += cos(t * 18.0) * damp * jellyEnv * 0.009;
        } else if (uTap.w < 1.5) {
            float headEnv = exp(-dist * dist / 0.050);
            tapDisp.y = -sin(t * 12.56) * damp * headEnv * 0.010;
        } else {
            float skirtEnv = exp(-dist * dist / 0.055) * (0.40 + 0.60 * fluidMask) * safeZone;
            tapDisp.x = sin(t * 18.0 - rawUv.y * 8.5) * damp * skirtEnv * 0.018;
        }
        float rw = (dist - t * 0.56) / 0.042;
        tapRippleLight = exp(-(rw * rw)) * damp * 0.18;
    }

    float wardrobeLight = 0.0;
    if (uWardrobeWave > 0.001 && uWardrobeWave < 0.999) {
        float distY = rawUv.y - (0.18 + uWardrobeWave * 0.76);
        float silkEnv = exp(-(distY * distY) / 0.0062) * sin(uWardrobeWave * 3.14159);
        tapDisp.x += sin(rawUv.y * 20.0 - uWardrobeWave * 12.0) * silkEnv * 0.010 * (1.0 - faceProtect);
        wardrobeLight = silkEnv * 0.30;
    }

    float2 uv = clamp(
        rawUv + breathDisp + parallaxDisp + clothDisp + idleDisp + tapDisp,
        float2(0.0),
        float2(1.0)
    );

    // 5. 4-tap 双线性主采样 + 透明空白像素提前丢弃（直接砍掉 45% 画布开销）
    float2 srcPos = uv * uSrcSize - 0.5;
    half4 center = sampleBilinear(srcPos);
    float outA = clamp(float(center.a), 0.0, 1.0);
    if (outA <= 0.015) {
        return half4(0.0);
    }
    float3 baseRgb = clamp(float3(center.rgb) / outA, float3(0.0), float3(1.0));

    // 6. 仅 4 次单像素邻域采样，同时复用完成「边缘感知锐化」+「轮廓法线动态边缘光」
    float2 base = floor(srcPos);
    half4 cL = sampleTexel(base + float2(-1.0,  0.0));
    half4 cR = sampleTexel(base + float2( 2.0,  0.0));
    half4 cU = sampleTexel(base + float2( 0.0, -1.0));
    half4 cD = sampleTexel(base + float2( 0.0,  2.0));

    float3 rgbL = (float(cL.a) > 0.12) ? (float3(cL.rgb) / float(cL.a)) : baseRgb;
    float3 rgbR = (float(cR.a) > 0.12) ? (float3(cR.rgb) / float(cR.a)) : baseRgb;
    float3 rgbU = (float(cU.a) > 0.12) ? (float3(cU.rgb) / float(cU.a)) : baseRgb;
    float3 rgbD = (float(cD.a) > 0.12) ? (float3(cD.rgb) / float(cD.a)) : baseRgb;
    float3 avg4 = (rgbL + rgbR + rgbU + rgbD) * 0.25;
    float3 detail = clamp((baseRgb - avg4) * uSharpness, float3(-0.08), float3(0.08));
    baseRgb += detail * smoothstep(0.50, 0.92, outA);

    float3 rimColor = mix(float3(1.0, 0.93, 0.82), uAmbient.rgb, 0.36);
    float2 light2d = normalize(float2(0.52 + uParallax.x * 0.65, -0.76 + uParallax.y * 0.35));

    // 7. 轻量 4-tap AI 深度微浮雕与层间微阴影（面部保护区不压暗，保持清透二次元画风）
    if (uHasAiDepth > 0.5 && faceProtect < 0.85) {
        float2 stepUv = float2(1.4, 1.4) / max(uRigSize, float2(32.0));
        float dL = sampleRigFast(uv - float2(stepUv.x, 0.0)).r;
        float dR = sampleRigFast(uv + float2(stepUv.x, 0.0)).r;
        float dU = sampleRigFast(uv - float2(0.0, stepUv.y)).r;
        float dD = sampleRigFast(uv + float2(0.0, stepUv.y)).r;
        float3 surfNormal = normalize(float3((dL - dR) * 3.2, (dU - dD) * 3.2, 0.48));
        float3 light3d = normalize(float3(light2d.x * 0.68, light2d.y * 0.48, 0.88));
        float ndl = dot(surfNormal, light3d);
        float bodyMask = 1.0 - faceProtect;
        baseRgb *= (1.0 + (ndl - 0.68) * 0.055 * bodyMask);

        float gradAlongLight = (dR - dL) * light2d.x + (dD - dU) * light2d.y;
        float contactShadow = clamp((gradAlongLight - 0.045) * 1.8, 0.0, 1.0);
        baseRgb *= (1.0 - contactShadow * 0.09 * bodyMask);
    }

    // 8. 轮廓法线动态边缘光 + 轻纱流动星辉
    float2 edgeGrad = float2(float(cL.a) - float(cR.a), float(cU.a) - float(cD.a));
    float edgeLen = length(edgeGrad);
    float edgeMag = clamp(edgeLen * 0.85, 0.0, 1.0);
    float2 edgeNormal = edgeGrad / max(edgeLen, 0.001);
    float directionalCatch = clamp(dot(edgeNormal, light2d) * 0.60 + 0.45, 0.0, 1.0);
    float rimVerticalFade = 1.0 - smoothstep(0.18, 0.94, rawUv.y);
    baseRgb += rimColor * edgeMag * directionalCatch * rimVerticalFade * (0.18 + 0.04 * breathCurve);

    float silkSheenPhase = sin(rawUv.y * 12.0 - uTime * 2.0 + rawUv.x * 5.0 + uParallax.x * 2.5);
    float silkSheen = pow(max(0.0, silkSheenPhase), 4.0) * fluidMask * smoothstep(0.48, 0.95, luma(baseRgb));
    baseRgb += mix(float3(0.96, 0.92, 1.0), rimColor, 0.5) * silkSheen * 0.048;

    // 9. 次表面肤色润泽 + 真实脸颊坐标红晕
    float skinWarmth = clamp((baseRgb.r - baseRgb.b) * 1.8, 0.0, 1.0) *
                       smoothstep(0.45, 0.88, luma(baseRgb));
    baseRgb = mix(baseRgb, baseRgb * float3(1.022, 0.994, 0.978) + float3(0.012, 0.003, 0.004), skinWarmth * 0.48);

    if (uBlush > 0.01) {
        float2 cheekL = float2(uHeadAnchor.x - 0.068, uHeadAnchor.y + 0.028);
        float2 cheekR = float2(uHeadAnchor.x + 0.068, uHeadAnchor.y + 0.028);
        float2 bL = (uv - cheekL) / float2(0.068, 0.036);
        float2 bR = (uv - cheekR) / float2(0.068, 0.036);
        float skinOnly = smoothstep(0.56, 0.88, luma(baseRgb)) * smoothstep(0.10, 0.35, baseRgb.g);
        float cheekMask = min(1.0, exp(-dot(bL, bL)) + exp(-dot(bR, bR))) * skinOnly;
        baseRgb = mix(baseRgb, float3(1.0, 0.42, 0.56), cheekMask * uBlush * 0.25);
    }
    baseRgb += float3(1.0, 0.90, 0.95) * (tapRippleLight + wardrobeLight);

    // 环境色柔和融合 + 底部羽化
    float maxAmb = max(max(uAmbient.r, uAmbient.g), max(uAmbient.b, 0.001));
    float3 ambHue = clamp(uAmbient.rgb / maxAmb * 0.88, float3(0.50), float3(1.0));
    float envStrength = uAmbient.a * (1.0 - skinWarmth * 0.48);
    float3 tinted = mix(baseRgb, baseRgb * ambHue, envStrength);
    float feather = 1.0 - smoothstep(uFeatherStart, 1.0, rawUv.y);
    float finalA = outA * feather;

    return half4(half3(clamp(tinted, float3(0.0), float3(1.0)) * finalA), half(finalA));
}
"""
