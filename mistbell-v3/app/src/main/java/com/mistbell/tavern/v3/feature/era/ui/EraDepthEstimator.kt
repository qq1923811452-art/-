@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "NestedBlockDepth",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era.ui

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.Collections
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 端侧 Depth-Anything V2 Small 单目深度推理引擎（支持高通 SM8650 QNN HTP NPU + CPU NEON 自动回落）：
 * - 复用宿主已打包的 QAIRT V75 `libQnnHtp.so` / `libQnnHtpV75*Skel.so`，不碰 LiteRT-LM 运行时；
 * - 反射调用 `SessionOptions.addQnn(...)`，兼容普通 `onnxruntime-android` 与 `onnxruntime-android-qnn` 双构建；
 * - 首次推理后结果落盘 `filesDir/era-depth-cache/`，此后 0 毫秒秒出。
 */
internal object EraDepthEstimator {
    private const val MODEL_REL_PATH = "models/depth-anything-v2-small.onnx"
    private const val CACHE_DIR_NAME = "era-depth-cache"
    private const val CACHE_VERSION = "da2v2"
    private const val MAX_DISK_CACHE_FILES = 240
    private const val MEMORY_CACHE_BYTES = 12 * 1024 * 1024

    private const val PATCH_SIZE = 14
    private const val TARGET_MAX_SIDE = 392
    private const val MIN_INFER_SIDE = 168

    private const val MEAN_R = 0.485f
    private const val MEAN_G = 0.456f
    private const val MEAN_B = 0.406f
    private const val STD_R = 0.229f
    private const val STD_G = 0.224f
    private const val STD_B = 0.225f

    private const val MATTE_R = 0.08f
    private const val MATTE_G = 0.09f
    private const val MATTE_B = 0.14f

    private const val STREAM_BUFFER_SIZE = 64 * 1024

    private val sessionLock = Any()
    private val inferLock = Any()

    @Volatile private var ortSession: OrtSession? = null

    @Volatile private var activeEpLabel: String = "NONE"

    @Volatile private var inputTensorName: String = "pixel_values"

    @Volatile private var staticInputH: Int = -1

    @Volatile private var staticInputW: Int = -1

    @Volatile private var initFatal: Boolean = false

    private val memCache =
        object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.byteCount
        }

    fun peekMemory(sourceKey: String): Bitmap? = memCache.get(sourceKey)?.takeIf { !it.isRecycled }

    /**
     * 获取立绘对应的 AI 真实深度灰度图（0=远景, 255=最前景）：
     * 命中内存/磁盘缓存时立即返回，未命中时在 IO 线程执行一次推理并落盘缓存。
     */
    suspend fun estimateOrLoad(
        context: Context,
        sourceKey: String,
        portrait: Bitmap,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            if (portrait.isRecycled || portrait.width < 16 || portrait.height < 16) {
                return@withContext null
            }
            val appCtx = context.applicationContext
            val key = "$CACHE_VERSION|$sourceKey|${portrait.width}x${portrait.height}"
            memCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }

            val cacheDir = File(appCtx.filesDir, CACHE_DIR_NAME).apply { mkdirs() }
            val cacheFile = File(cacheDir, "${CACHE_VERSION}_${sha1Short(key)}.png")
            readCachedBitmap(cacheFile)?.let { diskBmp ->
                memCache.put(key, diskBmp)
                return@withContext diskBmp
            }

            if (initFatal) return@withContext null

            synchronized(inferLock) {
                memCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }
                readCachedBitmap(cacheFile)?.let { diskBmp ->
                    memCache.put(key, diskBmp)
                    return@withContext diskBmp
                }
                val session = ensureSession(appCtx) ?: return@withContext null
                val startNs = System.nanoTime()
                val computed = runInference(appCtx, session, portrait) ?: return@withContext null
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                writeCachedBitmapAtomically(cacheDir, cacheFile, computed)
                memCache.put(key, computed)
                diag(
                    appCtx,
                    "[Depth] OK ep=$activeEpLabel ${computed.width}x${computed.height} " +
                        "in ${elapsedMs}ms key=${sha1Short(key)}",
                )
                computed
            }
        }

    fun clearMemoryCache() {
        memCache.evictAll()
    }

    private fun ensureSession(context: Context): OrtSession? {
        ortSession?.let { return it }
        if (initFatal) return null
        synchronized(sessionLock) {
            ortSession?.let { return it }
            if (initFatal) return null
            val modelFile = resolveOrMaterializeModelFile(context)
            if (modelFile == null || !modelFile.isFile || modelFile.length() < 1024L) {
                initFatal = true
                diag(context, "[Depth] 未找到模型文件 $MODEL_REL_PATH，已回退形态学自动景深")
                return null
            }

            val env = runCatching { OrtEnvironment.getEnvironment() }.getOrNull() ?: return null

            // 1. 优先尝试高通 QNN HTP NPU（直接复用 jniLibs 里的 QAIRT V75 libQnnHtp.so）
            tryCreateQnnHtpSession(context, env, modelFile)?.let { qnnSession ->
                ortSession = qnnSession
                activeEpLabel = "QNN_HTP_NPU"
                return qnnSession
            }

            // 2. 自动回落至 4 线程 ARM64 NEON CPU EP（稳定兼容动态/静态模型）
            val startNs = System.nanoTime()
            return runCatching {
                val session =
                    OrtSession.SessionOptions().use { opts ->
                        opts.setIntraOpNumThreads(4)
                        opts.setInterOpNumThreads(1)
                        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        diag(
                            context,
                            "[Depth] createSession path=${modelFile.absolutePath} " +
                                "size=${modelFile.length() / (1024 * 1024)}MB ep=CPU_NEON",
                        )
                        env.createSession(modelFile.absolutePath, opts)
                    }
                inspectSessionInputMeta(session)
                ortSession = session
                activeEpLabel = "CPU_NEON"
                val ms = (System.nanoTime() - startNs) / 1_000_000L
                diag(
                    context,
                    "[Depth] session ready ep=CPU_NEON in ${ms}ms input=$inputTensorName " +
                        "static=${staticInputH}x$staticInputW",
                )
                session
            }.onFailure { err ->
                initFatal = true
                val root = err.cause ?: err
                diag(context, "[Depth] INIT-FAIL ${root.javaClass.simpleName}: ${root.message}")
            }.getOrNull()
        }
    }

    /**
     * 检测已打包的高通 QNN HTP 原生库并通过反射挂载 QNN EP：
     * - 需要静态输入模型（如 518×518）；若检测到模型仍为动态 -1×-1，自动关闭并安全退回 CPU_NEON；
     * - 设置 `ADSP_LIBRARY_PATH` 指向 `nativeLibraryDir`，确保 Hexagon DSP 能定位 `libQnnHtpV75*Skel.so`。
     */
    private fun tryCreateQnnHtpSession(
        context: Context,
        env: OrtEnvironment,
        modelFile: File,
    ): OrtSession? {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val htpLib = File(nativeDir, "libQnnHtp.so")
        val hasSkel =
            nativeDir.listFiles()?.any { f ->
                f.isFile && f.length() > 0L && f.name.startsWith("libQnnHtpV") && f.name.endsWith("Skel.so")
            } == true
        if (!htpLib.isFile || htpLib.length() <= 0L || !hasSkel) {
            diag(context, "[Depth] QNN HTP 跳过：未在 nativeLibraryDir 发现完整 QAIRT HTP 运行时")
            return null
        }

        val addQnnMethod =
            runCatching {
                OrtSession.SessionOptions::class.java.getMethod("addQnn", Map::class.java)
            }.getOrNull()
        if (addQnnMethod == null) {
            diag(context, "[Depth] QNN HTP 跳过：当前依赖为普通 onnxruntime-android（不含 addQnn）")
            return null
        }

        // 非破坏性追加 ADSP_LIBRARY_PATH，避免覆盖 LiteRT-LM / EmbeddingGemma 2 已设置的路径
        val existingAdsp = runCatching { Os.getenv("ADSP_LIBRARY_PATH") }.getOrNull().orEmpty()
        if (!existingAdsp.contains(nativeDir.absolutePath)) {
            val defaultAdsp = "/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp"
            val mergedAdsp =
                if (existingAdsp.isNotBlank()) {
                    "${nativeDir.absolutePath};$existingAdsp"
                } else {
                    "${nativeDir.absolutePath};$defaultAdsp"
                }
            runCatching { Os.setenv("ADSP_LIBRARY_PATH", mergedAdsp, true) }
        }

        val qnnOptions =
            mapOf(
                "backend_path" to htpLib.absolutePath,
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1",
                "htp_graph_finalization_optimization_mode" to "2",
            )

        // 按「模型大小 + libQnnHtp.so 大小」隔离缓存目录，换模型或升 QAIRT 自动失效重建
        val ctxDir = File(context.filesDir, "models/qnn_ctx_${modelFile.length()}_${htpLib.length()}")
        val ctxFile = File(ctxDir, "depth_v2_htp_ctx.onnx")

        // 1. 优先秒开已编译好的 Hexagon V75 Context Binary（~200-400ms，跳过 13s 重编）
        if (ctxFile.isFile && ctxFile.length() > 1024L) {
            val cachedStart = System.nanoTime()
            val cachedSession =
                runCatching {
                    OrtSession.SessionOptions().use { opts ->
                        opts.setIntraOpNumThreads(2)
                        opts.setInterOpNumThreads(1)
                        addQnnMethod.invoke(opts, qnnOptions)
                        env.createSession(ctxFile.absolutePath, opts)
                    }
                }.onFailure { err ->
                    val root = err.cause ?: err
                    diag(context, "[Depth] QNN 缓存加载失败将重建: ${root.javaClass.simpleName}: ${root.message}")
                    runCatching { ctxDir.deleteRecursively() }
                }.getOrNull()
            if (cachedSession != null) {
                inspectSessionInputMeta(cachedSession)
                val ms = (System.nanoTime() - cachedStart) / 1_000_000L
                diag(
                    context,
                    "[Depth] session ready ep=QNN_HTP_NPU(cached) in ${ms}ms " +
                        "input=$inputTensorName static=${staticInputH}x$staticInputW",
                )
                return cachedSession
            }
        }

        // 2. 首次编译并落盘 QNN Context Binary（embed_mode=0 外置 .bin，兼容多分区图）
        val startNs = System.nanoTime()
        return runCatching {
            runCatching { ctxDir.deleteRecursively() }
            ctxDir.mkdirs()
            val session =
                OrtSession.SessionOptions().use { opts ->
                    opts.setIntraOpNumThreads(2)
                    opts.setInterOpNumThreads(1)
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // 仅当目标路径不存在时开启 dump，防止 ORT 报目标文件已存在
                    opts.addConfigEntry("ep.context_enable", "1")
                    opts.addConfigEntry("ep.context_embed_mode", "0")
                    opts.addConfigEntry("ep.context_file_path", ctxFile.absolutePath)
                    addQnnMethod.invoke(opts, qnnOptions)
                    diag(
                        context,
                        "[Depth] createSession(compile+cache) path=${modelFile.absolutePath} " +
                            "ep=QNN_HTP_NPU backend=${htpLib.name}",
                    )
                    env.createSession(modelFile.absolutePath, opts)
                }
            inspectSessionInputMeta(session)
            if (staticInputH <= 0 || staticInputW <= 0) {
                diag(
                    context,
                    "[Depth] 检测到动态输入(${staticInputH}x$staticInputW)，QNN HTP 需静态模型，自动回落 CPU_NEON",
                )
                runCatching { session.close() }
                runCatching { ctxDir.deleteRecursively() }
                return@runCatching null
            }
            val ms = (System.nanoTime() - startNs) / 1_000_000L
            diag(
                context,
                "[Depth] session ready ep=QNN_HTP_NPU(compiled) in ${ms}ms " +
                    "input=$inputTensorName static=${staticInputH}x$staticInputW",
            )
            session
        }.onFailure { err ->
            runCatching { ctxDir.deleteRecursively() }
            val root = err.cause ?: err
            diag(context, "[Depth] QNN_HTP_NPU 初始化失败，回落 CPU_NEON: ${root.javaClass.simpleName}: ${root.message}")
        }.getOrNull()
    }

    private fun inspectSessionInputMeta(session: OrtSession) {
        val firstInput = session.inputNames.firstOrNull()
        if (!firstInput.isNullOrBlank()) {
            inputTensorName = firstInput
        }
        val info = session.inputInfo[inputTensorName]?.info as? TensorInfo ?: return
        val shape = info.shape
        if (shape.size == 4) {
            staticInputH = if (shape[2] > 0L) shape[2].toInt() else -1
            staticInputW = if (shape[3] > 0L) shape[3].toInt() else -1
        }
    }

    private fun resolveOrMaterializeModelFile(context: Context): File? {
        val extFile = context.getExternalFilesDir(null)?.let { File(it, MODEL_REL_PATH) }
        if (extFile != null && extFile.isFile && extFile.length() > 1024L) {
            diag(context, "[Depth] 使用外部目录模型 ${extFile.absolutePath}")
            return extFile
        }

        val internalFile = File(context.filesDir, MODEL_REL_PATH)
        val expectedAssetLen =
            runCatching {
                context.assets.openFd(MODEL_REL_PATH).use { it.declaredLength }
            }.getOrDefault(-1L)

        val internalValid =
            internalFile.isFile &&
                internalFile.length() > 1024L &&
                (expectedAssetLen <= 0L || internalFile.length() == expectedAssetLen)
        if (internalValid) {
            return internalFile
        }

        return runCatching {
            internalFile.parentFile?.mkdirs()
            val tmpFile = File(internalFile.parentFile, "${internalFile.name}.tmp")
            context.assets.open(MODEL_REL_PATH).use { input ->
                tmpFile.outputStream().use { out ->
                    val buf = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            }
            if (internalFile.exists()) internalFile.delete()
            if (!tmpFile.renameTo(internalFile)) {
                tmpFile.copyTo(internalFile, overwrite = true)
                tmpFile.delete()
            }
            diag(context, "[Depth] 已从 assets 流式解压模型至 ${internalFile.absolutePath}")
            internalFile
        }.onFailure { err ->
            diag(context, "[Depth] 解压 assets 模型失败: ${err.javaClass.simpleName}: ${err.message}")
        }.getOrNull()
    }

    private fun resolveInferDims(
        srcW: Int,
        srcH: Int,
    ): Pair<Int, Int> {
        if (staticInputW > 0 && staticInputH > 0) {
            return staticInputW to staticInputH
        }
        val aspect = srcW.toFloat() / srcH.coerceAtLeast(1)
        val rawW: Float
        val rawH: Float
        if (srcH >= srcW) {
            rawH = TARGET_MAX_SIDE.toFloat()
            rawW = (TARGET_MAX_SIDE * aspect).coerceIn(MIN_INFER_SIDE.toFloat(), TARGET_MAX_SIDE.toFloat())
        } else {
            rawW = TARGET_MAX_SIDE.toFloat()
            rawH = (TARGET_MAX_SIDE / aspect).coerceIn(MIN_INFER_SIDE.toFloat(), TARGET_MAX_SIDE.toFloat())
        }
        return snapToPatchMultiple(rawW) to snapToPatchMultiple(rawH)
    }

    private fun snapToPatchMultiple(value: Float): Int {
        val snapped = ((value / PATCH_SIZE).roundToInt() * PATCH_SIZE)
        return snapped.coerceIn(MIN_INFER_SIDE, TARGET_MAX_SIDE)
    }

    private fun runInference(
        context: Context,
        session: OrtSession,
        src: Bitmap,
    ): Bitmap? =
        runCatching {
            val (inferW, inferH) = resolveInferDims(src.width, src.height)
            val plane = inferW * inferH
            val scaled = Bitmap.createScaledBitmap(src, inferW, inferH, true)
            val srcPixels = IntArray(plane)
            scaled.getPixels(srcPixels, 0, inferW, 0, 0, inferW, inferH)
            if (scaled !== src) scaled.recycle()

            val input = FloatArray(3 * plane)
            val alphaMask = ByteArray(plane)
            for (i in 0 until plane) {
                val p = srcPixels[i]
                val aInt = (p ushr 24) and 0xFF
                alphaMask[i] = aInt.toByte()
                val a = aInt / 255f
                val invA = 1f - a
                val r = (((p shr 16) and 0xFF) / 255f) * a + MATTE_R * invA
                val g = (((p shr 8) and 0xFF) / 255f) * a + MATTE_G * invA
                val b = ((p and 0xFF) / 255f) * a + MATTE_B * invA
                input[i] = (r - MEAN_R) / STD_R
                input[plane + i] = (g - MEAN_G) / STD_G
                input[2 * plane + i] = (b - MEAN_B) / STD_B
            }

            val env = OrtEnvironment.getEnvironment()
            val shape = longArrayOf(1L, 3L, inferH.toLong(), inferW.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { inTensor ->
                session.run(Collections.singletonMap(inputTensorName, inTensor)).use { result ->
                    val outTensor = result.get(0) as? OnnxTensor ?: return@runCatching null
                    val outShape = outTensor.info.shape
                    val outH =
                        if (outShape.size >= 2 && outShape[outShape.lastIndex - 1] > 0L) {
                            outShape[outShape.lastIndex - 1].toInt()
                        } else {
                            inferH
                        }
                    val outW =
                        if (outShape.isNotEmpty() && outShape[outShape.lastIndex] > 0L) {
                            outShape[outShape.lastIndex].toInt()
                        } else {
                            inferW
                        }
                    val outCount = outW * outH
                    val fb = outTensor.floatBuffer.duplicate().apply { rewind() }
                    if (fb.remaining() < outCount) return@runCatching null
                    val rawDepth = FloatArray(outCount)
                    fb.get(rawDepth)

                    buildNormalizedDepthBitmap(
                        rawDepth = rawDepth,
                        outW = outW,
                        outH = outH,
                        alphaMask = alphaMask,
                        alphaW = inferW,
                        alphaH = inferH,
                    )
                }
            }
        }.onFailure { err ->
            val root = err.cause ?: err
            diag(context, "[Depth] RUN-FAIL ep=$activeEpLabel ${root.javaClass.simpleName}: ${root.message}")
        }.getOrNull()

    private fun buildNormalizedDepthBitmap(
        rawDepth: FloatArray,
        outW: Int,
        outH: Int,
        alphaMask: ByteArray,
        alphaW: Int,
        alphaH: Int,
    ): Bitmap? {
        val count = outW * outH
        if (count <= 0) return null

        val sameSize = outW == alphaW && outH == alphaH
        val fgSamples = FloatArray(count)
        var fgCount = 0

        for (y in 0 until outH) {
            val ay = if (sameSize) y else ((y * alphaH) / outH).coerceIn(0, alphaH - 1)
            val aRow = ay * alphaW
            val dRow = y * outW
            for (x in 0 until outW) {
                val ax = if (sameSize) x else ((x * alphaW) / outW).coerceIn(0, alphaW - 1)
                val aVal = alphaMask[aRow + ax].toInt() and 0xFF
                val v = rawDepth[dRow + x]
                if (aVal > 40 && v.isFinite()) {
                    fgSamples[fgCount++] = v
                }
            }
        }

        val low: Float
        val high: Float
        if (fgCount >= 64) {
            val valid = fgSamples.copyOf(fgCount)
            valid.sort()
            low = valid[(fgCount * 0.02f).toInt().coerceIn(0, fgCount - 1)]
            high = valid[(fgCount * 0.98f).toInt().coerceIn(0, fgCount - 1)]
        } else {
            var mn = Float.POSITIVE_INFINITY
            var mx = Float.NEGATIVE_INFINITY
            for (v in rawDepth) {
                if (!v.isFinite()) continue
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
            if (!mn.isFinite() || !mx.isFinite()) return null
            low = mn
            high = mx
        }
        val span = (high - low).coerceAtLeast(1e-5f)

        val outPixels = IntArray(count)
        for (y in 0 until outH) {
            val ay = if (sameSize) y else ((y * alphaH) / outH).coerceIn(0, alphaH - 1)
            val aRow = ay * alphaW
            val dRow = y * outW
            for (x in 0 until outW) {
                val ax = if (sameSize) x else ((x * alphaW) / outW).coerceIn(0, alphaW - 1)
                val aVal = alphaMask[aRow + ax].toInt() and 0xFF
                val raw = rawDepth[dRow + x]
                val depthByte =
                    if (aVal <= 12 || !raw.isFinite()) {
                        30
                    } else {
                        val norm = ((raw - low) / span).coerceIn(0f, 1f)
                        val shaped = (0.14f + 0.86f * norm.pow(0.92f)).coerceIn(0f, 1f)
                        (shaped * 255f).roundToInt().coerceIn(0, 255)
                    }
                outPixels[dRow + x] =
                    (0xFF shl 24) or (depthByte shl 16) or (depthByte shl 8) or depthByte
            }
        }
        return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private fun readCachedBitmap(file: File): Bitmap? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inScaled = false
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull()
    }

    private fun writeCachedBitmapAtomically(
        cacheDir: File,
        cacheFile: File,
        bmp: Bitmap,
    ) {
        runCatching {
            val tmp = File(cacheFile.absolutePath + ".tmp")
            tmp.outputStream().buffered().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (cacheFile.exists()) cacheFile.delete()
            if (!tmp.renameTo(cacheFile)) {
                tmp.copyTo(cacheFile, overwrite = true)
                tmp.delete()
            }
            val all = cacheDir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
            if (all.size > MAX_DISK_CACHE_FILES) {
                all.take(all.size - MAX_DISK_CACHE_FILES).forEach { it.delete() }
            }
        }
    }

    private fun sha1Short(text: String): String =
        runCatching {
            MessageDigest
                .getInstance("SHA-1")
                .digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(16)
        }.getOrDefault(text.hashCode().toString())

    private fun diag(
        context: Context,
        line: String,
    ) {
        runCatching {
            val f = File(context.getExternalFilesDir(null) ?: context.filesDir, "era-img.log")
            if (f.length() > 512 * 1024) f.delete()
            f.appendText(line + "\n")
        }
    }
}
