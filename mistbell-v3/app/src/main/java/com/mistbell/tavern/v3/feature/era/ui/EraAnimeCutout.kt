@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.era.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 二次元专用离线抠图（IS-Net / rmbg）：
 * - eraTW 原生透明立绘四角透明 → 直接 0 开销直通（[hasOpaqueBackground] 为 false）；
 * - eraOCG 那种四角实心方卡才进模型，自动识别 NHWC [1,H,W,3] / NCHW [1,3,H,W] 与任意分辨率；
 * - 结果按「游戏+角色+模式」缓存到 filesDir/era-cutout-cache 无损 WebP，第二次 0 延迟。
 *
 * 推理用反射调用 `org.tensorflow.lite.Interpreter`：这样不带 LiteRT 依赖也能编译，
 * 打开 -PeraLitert=true（见 app/build.gradle.kts）后即生效；没有模型/依赖时走椭圆保底。
 */
internal object EraAnimeCutout {
    /** 抠图诊断日志：外部私有目录 files/era-img.log，宿主机可直接读 */
    internal fun diag(
        context: Context?,
        line: String,
    ) {
        val ctx = context ?: return
        runCatching {
            val f = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "era-img.log")
            if (f.length() > 512 * 1024) f.delete()
            f.appendText(line + "\n")
        }
    }

    private const val MODEL_ASSET_PATH = "models/isnet-anime.tflite"
    private const val INTERPRETER_CLASS = "org.tensorflow.lite.Interpreter"
    private val lock = Any()
    private var interpreter: Any? = null
    private var modelLoadAttempted = false
    private var runMethod: java.lang.reflect.Method? = null
    private var runMultiMethod: java.lang.reflect.Method? = null

    fun hasOpaqueBackground(
        bmp: Bitmap,
        forceCard: Boolean = false,
    ): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return false
        val insetX = (w * 0.04f).toInt().coerceAtLeast(3)
        val insetY = (h * 0.04f).toInt().coerceAtLeast(3)
        val points =
            listOf(
                insetX to insetY,
                w - 1 - insetX to insetY,
                insetX to h - 1 - insetY,
                w - 1 - insetX to h - 1 - insetY,
                w / 2 to insetY,
                insetX to h / 2,
            )
        val opaque =
            points.count { (x, y) ->
                val a = (bmp.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1)) ushr 24) and 0xFF
                a > 200
            }
        return if (forceCard) opaque >= 3 else opaque >= 5
    }

    fun processIfOpaque(
        context: Context,
        sourceKey: String,
        raw: Bitmap,
        forceCard: Boolean = false,
    ): Bitmap {
        if (!hasOpaqueBackground(raw, forceCard)) {
            // 卡图四角常带 1~3px 抗锯齿/圆角，按卡图模式再判一次
            if (!forceCard || !hasOpaqueBackground(raw, true)) return raw
        }

        val cacheDir = File(context.filesDir, "era-cutout-cache").apply { mkdirs() }
        // 带版本号：抠图算法/模型变了，旧缓存必须失效
        val hash = sha1Short("v2|$sourceKey") + "_${raw.width}x${raw.height}"
        // API 29 及以下写 PNG，扩展名必须跟着变，避免「.webp 里装 PNG」
        val ext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "webp" else "png"
        val cacheFile = File(cacheDir, "${hash}_isnet.$ext")
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            BitmapFactory.decodeFile(
                cacheFile.absolutePath,
                BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )?.let { return it }
        }

        // 只有 IS-Net 真抠图结果才落盘；椭圆兜底随用随扔，
        // 否则以后装好模型也会被旧的假缓存顶掉。
        val isNetResult = runOnnx(context.applicationContext, raw) ?: runIsNet(context.applicationContext, raw)
        if (isNetResult != null) {
            runCatching {
                val tmp = File(cacheFile.absolutePath + ".tmp")
                tmp.outputStream().buffered().use { out ->
                    @Suppress("DEPRECATION")
                    val format =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            Bitmap.CompressFormat.WEBP_LOSSLESS
                        } else {
                            // 旧系统 WEBP 会丢 Alpha，改用 PNG
                            Bitmap.CompressFormat.PNG
                        }
                    isNetResult.compress(format, 100, out)
                }
                if (cacheFile.exists()) cacheFile.delete()
                if (!tmp.renameTo(cacheFile)) tmp.delete()
                // 简单容量控制：超过 200 张就删最旧的，避免磁盘无限膨胀
                runCatching {
                    val all = cacheDir.listFiles()?.sortedBy { it.lastModified() } ?: emptyList()
                    if (all.size > 200) all.take(all.size - 200).forEach { it.delete() }
                }
            }
            return isNetResult
        }
        // 没有模型就原图返回，绝不套椭圆把人裁成圆框
        return raw
    }

    /** 用户自备模型目录：优先 filesDir，其次外部私有目录 */
    private fun findExternalModelFile(context: Context): File? {
        val candidates =
            listOfNotNull(
                File(context.filesDir, MODEL_ASSET_PATH),
                context.getExternalFilesDir(null)?.let { File(it, MODEL_ASSET_PATH) },
            )
        return candidates.firstOrNull { it.isFile && it.length() > 1024L }
    }

    private fun loadInterpreter(context: Context): Any? {
        synchronized(lock) {
            if (modelLoadAttempted) return interpreter
            modelLoadAttempted = true
            interpreter =
                runCatching {
                    val cls = Class.forName(INTERPRETER_CLASS)
                    // 终端用户可以把模型放进应用私有目录，无需重打包 APK
                    val ext = findExternalModelFile(context)
                    val mapped =
                        if (ext != null) {
                            FileInputStream(ext).channel.use { ch ->
                                ch.map(FileChannel.MapMode.READ_ONLY, 0L, ext.length())
                            }
                        } else {
                            loadMappedAsset(context, MODEL_ASSET_PATH)
                        }
                    val optionsCls = Class.forName("$INTERPRETER_CLASS\$Options")
                    val options = optionsCls.getConstructor().newInstance()
                    runCatching {
                        optionsCls.getMethod("setNumThreads", Int::class.javaPrimitiveType).invoke(options, 4)
                    }
                    val ctor = cls.getConstructor(ByteBuffer::class.java, optionsCls)
                    ctor.newInstance(mapped, options)
                }.getOrNull()
            return interpreter
        }
    }

    private fun loadMappedAsset(
        context: Context,
        assetPath: String,
    ): MappedByteBuffer {
        context.assets.openFd(assetPath).use { fd ->
            FileInputStream(fd.fileDescriptor).channel.use { channel ->
                return channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    private var onnxSession: Any? = null
    private var onnxCpuSession: Any? = null
    private var onnxFatal = false
    private var onnxModelPath: String? = null
    private var onnxModelLength = 0L
    private const val ONNX_SIZE = 1024

    /** 优先 fp32 模型，其次 INT8；都没有则判定不可用。 */
    @Suppress("ReturnCount")
    private fun resolveOnnxAsset(context: Context): String? {
        onnxModelPath?.let { return it }
        for (candidate in listOf("models/isnet-anime.onnx", "models/isnet-anime-int8.onnx")) {
            val len =
                runCatching {
                    context.assets.openFd(candidate).use { it.declaredLength }
                }.getOrNull() ?: continue
            if (len > 1024L) {
                onnxModelPath = candidate
                onnxModelLength = len
                return candidate
            }
        }
        return null
    }

    /** 动漫专用 IS-Net（ONNX Runtime）：NNAPI 优先，失败自动回落 CPU；不支持的量化模型永久停用。 */
    private fun loadOnnxSession(context: Context): Any? =
        synchronized(lock) {
            onnxSession?.let { return it }
            if (onnxFatal) return null
            val asset =
                resolveOnnxAsset(context)
                    ?: run {
                        onnxFatal = true
                        diag(context, "[Onnx] 未找到可用 ONNX 模型，抠图回退原图（不再重试）")
                        return null
                    }
            diag(context, "[Onnx] init start asset=$asset (${onnxModelLength / 1024 / 1024}MB)")
            runCatching {
                val envCls = Class.forName("ai.onnxruntime.OrtEnvironment")
                val env = envCls.getMethod("getEnvironment").invoke(null)
                val optsCls = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")
                val opts = optsCls.getConstructor().newInstance()
                runCatching { optsCls.getMethod("addNnapi").invoke(opts) }
                val bytes = context.assets.open(asset).use { it.readBytes() }
                envCls.getMethod("createSession", ByteArray::class.java, optsCls)
                    .invoke(env, bytes, opts)
                    .also { onnxSession = it }
            }.onFailure { e ->
                val root = e.cause ?: e
                val msg = root.message.orEmpty()
                diag(context, "[Onnx] INIT-FAIL ${root.javaClass.simpleName}: $msg")
                if (msg.contains("NOT_IMPLEMENTED") || msg.contains("ConvInteger")) {
                    onnxFatal = true
                    diag(
                        context,
                        "[Onnx] 当前 ORT 构建不支持 INT8 动态量化算子（ConvInteger），已永久停用 ONNX 抠图",
                    )
                    return null
                }
                val cpu = runCatching { ensureCpuSession(context) }.getOrNull()
                if (cpu != null) {
                    onnxSession = cpu
                    diag(context, "[Onnx] init ok (cpu fallback)")
                } else {
                    onnxFatal = true
                }
            }.onSuccess {
                onnxSession = it
                diag(context, "[Onnx] init ok")
            }.getOrNull()
        }

    private fun runOnnx(
        context: Context,
        src: Bitmap,
    ): Bitmap? {
        if (onnxFatal) return null
        val primary = loadOnnxSession(context) ?: return null
        val first = runOnnxWith(context, src, primary, "NNAPI")
        if (first != null) return first
        // NNAPI 失败：惰性建 CPU 会话再试一次
        val cpu = ensureCpuSession(context) ?: return null
        return runOnnxWith(context, src, cpu, "CPU")
    }

    private fun ensureCpuSession(context: Context): Any? =
        synchronized(lock) {
            onnxCpuSession?.let { return it }
            if (onnxFatal) return null
            val asset = resolveOnnxAsset(context) ?: return null
            runCatching {
                val envCls = Class.forName("ai.onnxruntime.OrtEnvironment")
                val env = envCls.getMethod("getEnvironment").invoke(null)
                val optsCls = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")
                val opts = optsCls.getConstructor().newInstance()
                runCatching {
                    optsCls.getMethod("setIntraOpNumThreads", Int::class.javaPrimitiveType).invoke(opts, 4)
                }
                val bytes = context.assets.open(asset).use { it.readBytes() }
                envCls.getMethod("createSession", ByteArray::class.java, optsCls)
                    .invoke(env, bytes, opts)
                    .also {
                        onnxCpuSession = it
                        diag(context, "[Onnx] cpu session ready")
                    }
            }.onFailure { e ->
                val root = e.cause ?: e
                val msg = root.message.orEmpty()
                diag(context, "[Onnx] CPU-INIT-FAIL ${root.javaClass.simpleName}: $msg")
                if (msg.contains("NOT_IMPLEMENTED") || msg.contains("ConvInteger")) {
                    onnxFatal = true
                    diag(context, "[Onnx] CPU 亦不支持该量化算子，已永久停用 ONNX 抠图")
                }
            }.getOrNull()
        }

    private fun runOnnxWith(
        context: Context,
        src: Bitmap,
        session: Any,
        tag: String,
    ): Bitmap? {
        var tensor: Any? = null
        var result: Any? = null
        var tensorCls: Class<*>? = null
        var resCls: Class<*>? = null
        return runCatching {
            try {
                val envCls = Class.forName("ai.onnxruntime.OrtEnvironment")
                val env = envCls.getMethod("getEnvironment").invoke(null)
                val size = ONNX_SIZE
                val plane = size * size
                val scaled = Bitmap.createScaledBitmap(src, size, size, true)
                val pixels = IntArray(plane)
                scaled.getPixels(pixels, 0, size, 0, 0, size, size)
                if (scaled !== src) scaled.recycle()
                val input = FloatArray(3 * plane)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    input[i] = ((p shr 16) and 0xFF) / 255f - 0.5f
                    input[plane + i] = ((p shr 8) and 0xFF) / 255f - 0.5f
                    input[2 * plane + i] = (p and 0xFF) / 255f - 0.5f
                }
                tensorCls = Class.forName("ai.onnxruntime.OnnxTensor")
                tensor =
                    tensorCls!!
                        .getMethod("createTensor", envCls, java.nio.FloatBuffer::class.java, LongArray::class.java)
                        .invoke(
                            null,
                            env,
                            java.nio.FloatBuffer.wrap(input),
                            longArrayOf(1L, 3L, size.toLong(), size.toLong()),
                        )
                val sessionCls = Class.forName("ai.onnxruntime.OrtSession")
                // OrtSession.run 是线程安全的，同室多人可以并行抠图
                result =
                    sessionCls.getMethod("run", java.util.Map::class.java)
                        .invoke(session, java.util.Collections.singletonMap("img", tensor))
                resCls = Class.forName("ai.onnxruntime.OrtSession\$Result")
                val value = resCls.getMethod("get", Int::class.javaPrimitiveType).invoke(result, 0) ?: return null
                val raw =
                    runCatching { value.javaClass.getMethod("getValue").invoke(value) }
                        .recoverCatching { Class.forName("ai.onnxruntime.OnnxValue").getMethod("getValue").invoke(value) }
                        .getOrNull()
                val flat = FloatArray(plane)
                val filled =
                    runCatching {
                        var idx = 0

                        fun walk(node: Any?) {
                            when (node) {
                                null -> return
                                is FloatArray -> {
                                    val n = minOf(node.size, plane - idx)
                                    System.arraycopy(node, 0, flat, idx, n)
                                    idx += n
                                }
                                is Array<*> -> node.forEach { walk(it) }
                            }
                        }
                        walk(raw)
                        idx >= plane
                    }.getOrDefault(false)
                val maskSrc =
                    if (filled) {
                        flat
                    } else {
                        val fb = value.javaClass.getMethod("getFloatBuffer").invoke(value) as java.nio.FloatBuffer
                        FloatArray(plane) { fb.get(it) }
                    }
                var mn = Float.POSITIVE_INFINITY
                var mx = Float.NEGATIVE_INFINITY
                for (v in maskSrc) {
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                }
                val isLogits = mn < -0.05f || mx > 1.05f
                val mask = FloatArray(plane)
                for (i in 0 until plane) {
                    val v = maskSrc[i]
                    mask[i] =
                        if (isLogits) {
                            (1.0 / (1.0 + StrictMath.exp(-v.toDouble()))).toFloat()
                        } else {
                            v.coerceIn(0f, 1f)
                        }
                }
                var fg = 0
                for (v in mask) if (v > 0.5f) fg++
                val ratio = fg.toFloat() / plane
                if (ratio < 0.02f || ratio > 0.97f) {
                    diag(context, "[Onnx] DEGENERATE[$tag] fg=$ratio range=$mn..$mx")
                    return null
                }
                diag(context, "[Onnx] OK engine=$tag size=$size fg=$ratio range=$mn..$mx logits=$isLogits")
                applyAlphaMask(src, mask, size)
            } finally {
                runCatching { result?.let { r -> resCls?.getMethod("close")?.invoke(r) } }
                runCatching { tensor?.let { t -> tensorCls?.getMethod("close")?.invoke(t) } }
            }
        }.onFailure {
            diag(context, "[Onnx] RUN-FAIL[$tag] ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    /** 把 size×size 的 0..1 掩膜应用到原图，返回带透明通道的位图。 */
    private fun applyAlphaMask(
        src: Bitmap,
        mask: FloatArray,
        size: Int,
    ): Bitmap {
        val maskPixels = IntArray(size * size)
        for (i in maskPixels.indices) {
            val a = ((mask[i].coerceIn(0f, 1f) - 0.06f) / 0.88f).coerceIn(0f, 1f)
            maskPixels[i] = ((a * 255f).toInt() shl 24) or 0x00FFFFFF
        }
        val small = Bitmap.createBitmap(maskPixels, size, size, Bitmap.Config.ARGB_8888)
        val full =
            if (size == src.width && size == src.height) {
                small
            } else {
                Bitmap.createScaledBitmap(small, src.width, src.height, true).also { small.recycle() }
            }
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val srcRow = IntArray(w)
        val maskRow = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(srcRow, 0, w, 0, y, w, 1)
            full.getPixels(maskRow, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val a = (maskRow[x] ushr 24) and 0xFF
                srcRow[x] = if (a <= 2) 0 else (a shl 24) or (srcRow[x] and 0x00FFFFFF)
            }
            out.setPixels(srcRow, 0, w, 0, y, w, 1)
        }
        full.recycle()
        return out
    }

    private fun runIsNet(
        context: Context,
        src: Bitmap,
    ): Bitmap? =
        runCatching {
            val model = loadInterpreter(context) ?: return null
            val cls = model.javaClass
            val tensorCls = Class.forName("org.tensorflow.lite.Tensor")
            val tensor = cls.getMethod("getInputTensor", Int::class.javaPrimitiveType).invoke(model, 0)
            val shape = tensorCls.getMethod("shape").invoke(tensor) as? IntArray ?: return null
            val isNchw = shape.size == 4 && shape[1] == 3
            val modelH = if (isNchw) shape[2] else shape[1]
            val modelW = if (isNchw) shape[3] else shape[2]
            if (modelH <= 0 || modelW <= 0) return null

            val scaled = Bitmap.createScaledBitmap(src, modelW, modelH, true)
            val pixels = IntArray(modelW * modelH)
            scaled.getPixels(pixels, 0, modelW, 0, 0, modelW, modelH)
            if (scaled !== src) scaled.recycle()

            val inBuffer = ByteBuffer.allocateDirect(4 * modelW * modelH * 3).order(ByteOrder.nativeOrder())
            if (isNchw) {
                for (p in pixels) inBuffer.putFloat(((p shr 16) and 0xFF) / 255f)
                for (p in pixels) inBuffer.putFloat(((p shr 8) and 0xFF) / 255f)
                for (p in pixels) inBuffer.putFloat((p and 0xFF) / 255f)
            } else {
                for (p in pixels) {
                    inBuffer.putFloat(((p shr 16) and 0xFF) / 255f)
                    inBuffer.putFloat(((p shr 8) and 0xFF) / 255f)
                    inBuffer.putFloat((p and 0xFF) / 255f)
                }
            }
            inBuffer.rewind()

            // 兼容单输出与多输出张量（部分开源 isnet 会带 6 个侧输出 d1..d6）
            val outCount = (cls.getMethod("getOutputTensorCount").invoke(model) as? Int) ?: 1
            val outBuffers =
                Array(outCount.coerceAtLeast(1)) { idx ->
                    val ot = cls.getMethod("getOutputTensor", Int::class.javaPrimitiveType).invoke(model, idx)
                    val bytes =
                        (Class.forName("org.tensorflow.lite.Tensor").getMethod("numBytes").invoke(ot) as? Int)
                            ?: (4 * modelW * modelH)
                    ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
                }
            val runM = runMethod ?: cls.getMethod("run", Any::class.java, Any::class.java).also { runMethod = it }
            val runMulti =
                runMultiMethod
                    ?: cls.getMethod(
                        "runForMultipleInputsOutputs",
                        Array<Any>::class.java,
                        java.util.Map::class.java,
                    ).also { runMultiMethod = it }
            // LiteRT/TFLite 的 Interpreter 不是线程安全，必须串行
            synchronized(lock) {
                if (outCount <= 1) {
                    runM.invoke(model, inBuffer, outBuffers[0])
                } else {
                    val outMap = HashMap<Int, Any>(outCount)
                    for (i in 0 until outCount) outMap[i] = outBuffers[i]
                    runMulti.invoke(model, arrayOf<Any>(inBuffer), outMap)
                }
            }
            val outBuffer = outBuffers[0]
            if (outBuffer.capacity() < 4 * modelW * modelH) return null
            outBuffer.rewind()

            val maskFloats = FloatArray(modelW * modelH)
            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            for (i in maskFloats.indices) {
                val v = outBuffer.float
                maskFloats[i] = v
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            val span = (maxV - minV).coerceAtLeast(1e-5f)
            // 已经是 0..1 概率的模型（selfie/anime seg）直接用，别做全图拉伸
            val alreadyUnit = minV >= -0.1f && maxV <= 1.2f

            val maskPixels = IntArray(modelW * modelH)
            for (i in maskFloats.indices) {
                val norm =
                    if (alreadyUnit) {
                        maskFloats[i].coerceIn(0f, 1f)
                    } else {
                        ((maskFloats[i] - minV) / span).coerceIn(0f, 1f)
                    }
                val cleanA = ((norm - 0.08f) / 0.84f).coerceIn(0f, 1f)
                maskPixels[i] = ((cleanA * 255f).toInt() shl 24) or 0x00FFFFFF
            }
            val smallMask = Bitmap.createBitmap(maskPixels, modelW, modelH, Bitmap.Config.ARGB_8888)
            val fullMask =
                if (modelW == src.width && modelH == src.height) {
                    smallMask
                } else {
                    Bitmap.createScaledBitmap(smallMask, src.width, src.height, true).also { smallMask.recycle() }
                }

            val w = src.width
            val h = src.height
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val srcRow = IntArray(w)
            val maskRow = IntArray(w)
            for (y in 0 until h) {
                src.getPixels(srcRow, 0, w, 0, y, w, 1)
                fullMask.getPixels(maskRow, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val a = (maskRow[x] ushr 24) and 0xFF
                    srcRow[x] = if (a <= 2) 0 else (a shl 24) or (srcRow[x] and 0x00FFFFFF)
                }
                out.setPixels(srcRow, 0, w, 0, y, w, 1)
            }
            fullMask.recycle()
            out
        }.getOrNull()

    /** 缓存文件名用的短哈希（SHA-1 前 16 位），避免 32 位 hashCode 碰撞。 */
    private fun sha1Short(text: String): String =
        runCatching {
            java.security.MessageDigest
                .getInstance("SHA-1")
                .digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(16)
        }.getOrDefault(text.hashCode().toString())
}
