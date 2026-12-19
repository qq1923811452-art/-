@file:Suppress("ReturnCount")

package com.mistbell.tavern.v3.core.memory

import java.nio.ByteBuffer

/**
 * Optional ARM64 NEON SDOT (`vdotq_s32`) JNI accelerator for V3 direct-mmap snapshots.
 *
 * Loads `libmistbell_vector_neon.so` lazily on Android devices; gracefully reports `isAvailable = false`
 * on JVM unit tests or builds without NDK configured, letting [VectorSimilaritySearch] fall back
 * transparently to its pure-Kotlin path.
 */
internal object NativeVectorKernel {
    private const val LIBRARY_NAME = "mistbell_vector_neon"

    val isAvailable: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        try {
            System.loadLibrary(LIBRARY_NAME)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    val hasArm64DotProd: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (!isAvailable) {
            false
        } else {
            runCatching { nativeHasDotProd() }.getOrDefault(false)
        }
    }

    fun activeBackendLabel(): String =
        when {
            !isAvailable -> "kotlin_fallback"
            hasArm64DotProd -> "arm64_neon_sdot"
            else -> "native_neon_baseline"
        }

    fun coarseInt8Shortlist(
        col: ColumnarVectorIndex,
        queryCoarseBytes: ByteArray,
        queryCoarseNorm: Double,
        capacity: Int,
    ): IntArray? {
        if (!isAvailable) return null
        val direct = col.directBuffer ?: return null
        return runCatching {
            nativeCoarseInt8TopK(
                mappedBuffer = direct,
                count = col.count,
                coarseDims = col.coarseDimensions,
                coarseBytesOffset = col.coarseBytesOffset,
                coarseNormsOffset = col.coarseNormsOffset,
                queryCoarse = queryCoarseBytes,
                queryCoarseNorm = queryCoarseNorm,
                capacity = capacity,
            )
        }.getOrNull()
    }

    @Suppress("LongParameterList")
    fun fullInt8Shortlist(
        col: ColumnarVectorIndex,
        queryCoarseBytes: ByteArray,
        queryCoarseScale: Double,
        queryTailBytes: ByteArray,
        queryTailScale: Double,
        queryNorm: Double,
        capacity: Int,
    ): IntArray? {
        if (!isAvailable) return null
        val direct = col.directBuffer ?: return null
        return runCatching {
            nativeFullInt8TopK(
                mappedBuffer = direct,
                count = col.count,
                coarseDims = col.coarseDimensions,
                tailDims = col.tailDimensions,
                coarseBytesOffset = col.coarseBytesOffset,
                coarseScalesOffset = col.coarseScalesOffset,
                coarseNormsOffset = col.coarseNormsOffset,
                tailBytesOffset = col.tailBytesOffset,
                tailScalesOffset = col.tailScalesOffset,
                tailNormsOffset = col.tailNormsOffset,
                queryCoarse = queryCoarseBytes,
                queryCoarseScale = queryCoarseScale,
                queryTail = queryTailBytes,
                queryTailScale = queryTailScale,
                queryNorm = queryNorm,
                capacity = capacity,
            )
        }.getOrNull()
    }

    @JvmStatic
    private external fun nativeHasDotProd(): Boolean

    @Suppress("LongParameterList")
    @JvmStatic
    private external fun nativeCoarseInt8TopK(
        mappedBuffer: ByteBuffer,
        count: Int,
        coarseDims: Int,
        coarseBytesOffset: Int,
        coarseNormsOffset: Int,
        queryCoarse: ByteArray,
        queryCoarseNorm: Double,
        capacity: Int,
    ): IntArray?

    @Suppress("LongParameterList")
    @JvmStatic
    private external fun nativeFullInt8TopK(
        mappedBuffer: ByteBuffer,
        count: Int,
        coarseDims: Int,
        tailDims: Int,
        coarseBytesOffset: Int,
        coarseScalesOffset: Int,
        coarseNormsOffset: Int,
        tailBytesOffset: Int,
        tailScalesOffset: Int,
        tailNormsOffset: Int,
        queryCoarse: ByteArray,
        queryCoarseScale: Double,
        queryTail: ByteArray,
        queryTailScale: Double,
        queryNorm: Double,
        capacity: Int,
    ): IntArray?
}
