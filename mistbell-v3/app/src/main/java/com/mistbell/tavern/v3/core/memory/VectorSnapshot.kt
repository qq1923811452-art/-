@file:Suppress("MagicNumber", "TooManyFunctions")

package com.mistbell.tavern.v3.core.memory

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sqrt

internal interface FloatVectorView {
    fun fillInto(
        destination: FloatArray,
        destinationOffset: Int = 0,
    )
}

/**
 * A mapped vector that stores one signed byte per dimension plus a single positive scale.
 *
 * Because every dimension shares the same positive scale, cosine similarity is unchanged when the
 * scale is dropped: `cos(u, v) = (u . b) / (|u| * |b|)` for `v = scale * b`. Scoring therefore reads
 * the mapped bytes directly and never materialises a dequantized `FloatArray`.
 */
internal interface QuantizedVectorView {
    /** False for legacy float32 snapshots or multi-scale V3 snapshots. */
    val isQuantized: Boolean

    fun dot(query: FloatArray): Double

    fun byteNorm(): Double

    fun dotPrefix(
        query: FloatArray,
        prefixDimensions: Int,
    ): Double

    fun prefixByteNorm(prefixDimensions: Int): Double
}

/** Zero-dequantize handle for reusing an already-encoded V3 vector across incremental compactions. */
internal interface RawV3VectorView {
    val dimensions: Int
    val coarseDimensions: Int

    fun copyCoarseBytes(destination: ByteArray)

    fun copyTailBytes(destination: ByteArray)

    val coarseScale: Float
    val coarseByteNorm: Float
    val tailScale: Float
    val tailByteNorm: Float
}

/**
 * Columnar read-only view over a V3 snapshot's contiguous sections:
 * - Contiguous 128d coarse int8 block + precomputed coarse scale & norm.
 * - Contiguous dynamic tail int8 block (`dimensions - coarseDimensions`) + precomputed tail scale & norm.
 * - Metadata block decoded lazily only for winning candidates.
 * - Direct ByteBuffer section offsets exposed for zero-copy NDK NEON SDOT scanning.
 */
internal interface ColumnarVectorIndex {
    val count: Int
    val dimensions: Int
    val coarseDimensions: Int
    val tailDimensions: Int

    /** Non-null when backed by a direct mmap ByteBuffer, enabling zero-copy JNI/NEON access. */
    val directBuffer: ByteBuffer?
    val coarseBytesOffset: Int
    val coarseScalesOffset: Int
    val coarseNormsOffset: Int
    val tailBytesOffset: Int
    val tailScalesOffset: Int
    val tailNormsOffset: Int

    fun idAt(index: Int): String

    fun sourceTextSha256At(index: Int): String

    fun createdAtAt(index: Int): Long

    fun coarseScaleAt(index: Int): Float

    fun coarseByteNormAt(index: Int): Float

    fun tailScaleAt(index: Int): Float

    fun tailByteNormAt(index: Int): Float

    fun fullNormAt(index: Int): Double

    fun coarseByteDot(
        index: Int,
        queryCoarseInt: IntArray,
    ): Int

    fun tailByteDot(
        index: Int,
        queryTailInt: IntArray,
    ): Int

    fun coarseFloatDot(
        index: Int,
        query: FloatArray,
    ): Double

    fun fullCosine(
        index: Int,
        query: FloatArray,
        queryNorm: Double,
    ): Double

    fun vectorCosine(
        indexA: Int,
        indexB: Int,
    ): Double
}

private class MappedVectorValues(
    private val buffer: ByteBuffer,
    private val start: Int,
    override val size: Int,
    private val legacyFloat32: Boolean,
    private val scale: Float,
) : AbstractList<Float>(), FloatVectorView, QuantizedVectorView {
    override val isQuantized: Boolean
        get() = !legacyFloat32

    @Volatile
    private var cachedByteNorm: Double = Double.NaN

    @Volatile
    private var cachedPrefix128Norm: Double = Double.NaN

    override fun dot(query: FloatArray): Double {
        require(!legacyFloat32) { "Legacy float32 vectors cannot be scored from quantized bytes." }
        require(query.size == size) { "Query vector dimension does not match the mapped vector." }
        var dot = 0.0
        for (index in 0 until size) {
            dot += query[index].toDouble() * buffer.get(start + index).toDouble()
        }
        return dot
    }

    override fun byteNorm(): Double {
        val cached = cachedByteNorm
        if (!cached.isNaN()) return cached
        require(!legacyFloat32) { "Legacy float32 vectors do not use byte-space norms." }
        var squared = 0.0
        for (index in 0 until size) {
            val value = buffer.get(start + index).toInt()
            squared += (value * value).toDouble()
        }
        val computed = sqrt(squared)
        cachedByteNorm = computed
        return computed
    }

    override fun dotPrefix(
        query: FloatArray,
        prefixDimensions: Int,
    ): Double {
        require(!legacyFloat32) { "Legacy float32 vectors cannot be scored from quantized bytes." }
        require(prefixDimensions in 1..size && query.size >= prefixDimensions) {
            "Prefix dimension is outside the mapped vector."
        }
        var dot = 0.0
        for (index in 0 until prefixDimensions) {
            dot += query[index].toDouble() * buffer.get(start + index).toDouble()
        }
        return dot
    }

    override fun prefixByteNorm(prefixDimensions: Int): Double {
        require(!legacyFloat32) { "Legacy float32 vectors do not use byte-space norms." }
        require(prefixDimensions in 1..size) { "Prefix dimension is outside the mapped vector." }
        if (prefixDimensions == VectorSimilaritySearch.COARSE_DIMENSIONS) {
            val cached = cachedPrefix128Norm
            if (!cached.isNaN()) return cached
        }
        var squared = 0.0
        for (index in 0 until prefixDimensions) {
            val value = buffer.get(start + index).toInt()
            squared += (value * value).toDouble()
        }
        val computed = sqrt(squared)
        if (prefixDimensions == VectorSimilaritySearch.COARSE_DIMENSIONS) cachedPrefix128Norm = computed
        return computed
    }

    override fun get(index: Int): Float {
        if (index !in 0 until size) throw IndexOutOfBoundsException(index)
        val value =
            if (legacyFloat32) {
                buffer.getFloat(start + index * Float.SIZE_BYTES)
            } else {
                buffer.get(start + index).toFloat() * scale
            }
        require(value.isFinite()) { "Mapped vector contains a non-finite value." }
        return value
    }

    override fun fillInto(
        destination: FloatArray,
        destinationOffset: Int,
    ) {
        require(destinationOffset >= 0 && destinationOffset <= destination.size - size) {
            "Destination array is too small for the mapped vector."
        }
        for (index in 0 until size) {
            val value =
                if (legacyFloat32) {
                    buffer.getFloat(start + index * Float.SIZE_BYTES)
                } else {
                    buffer.get(start + index).toFloat() * scale
                }
            require(value.isFinite()) { "Mapped vector contains a non-finite value." }
            destination[destinationOffset + index] = value
        }
    }
}

private class ColumnarVectorValues(
    private val index: MappedColumnarVectorIndex,
    private val recordIndex: Int,
) : AbstractList<Float>(), FloatVectorView, RawV3VectorView {
    override val size: Int
        get() = index.dimensions
    override val dimensions: Int
        get() = index.dimensions
    override val coarseDimensions: Int
        get() = index.coarseDimensions
    override val coarseScale: Float
        get() = index.coarseScaleAt(recordIndex)
    override val coarseByteNorm: Float
        get() = index.coarseByteNormAt(recordIndex)
    override val tailScale: Float
        get() = index.tailScaleAt(recordIndex)
    override val tailByteNorm: Float
        get() = index.tailByteNormAt(recordIndex)

    override fun get(index: Int): Float {
        if (index !in 0 until size) throw IndexOutOfBoundsException(index)
        val value = this.index.valueAt(recordIndex, index)
        require(value.isFinite()) { "Mapped vector contains a non-finite value." }
        return value
    }

    override fun fillInto(
        destination: FloatArray,
        destinationOffset: Int,
    ) {
        require(destinationOffset >= 0 && destinationOffset <= destination.size - size) {
            "Destination array is too small for the mapped vector."
        }
        index.fillValues(recordIndex, destination, destinationOffset)
    }

    override fun copyCoarseBytes(destination: ByteArray) = index.copyCoarseBytes(recordIndex, destination)

    override fun copyTailBytes(destination: ByteArray) = index.copyTailBytes(recordIndex, destination)
}

/**
 * Read-only, mmap-backed V3 columnar index. Keeps heap footprint to a single `IntArray(count)` of
 * metadata offsets instead of allocating N wrapper objects and N 64-char hex Strings up front.
 */
@Suppress("LongParameterList", "TooManyFunctions")
internal class MappedColumnarVectorIndex(
    private val buffer: ByteBuffer,
    override val count: Int,
    override val dimensions: Int,
    override val coarseDimensions: Int,
    private val coarseBytesStart: Int,
    private val coarseScalesStart: Int,
    private val coarseNormsStart: Int,
    private val tailBytesStart: Int,
    private val tailScalesStart: Int,
    private val tailNormsStart: Int,
    private val metaOffsets: IntArray,
) : ColumnarVectorIndex {
    override val tailDimensions: Int = dimensions - coarseDimensions
    override val directBuffer: ByteBuffer? get() = if (buffer.isDirect) buffer else null
    override val coarseBytesOffset: Int get() = coarseBytesStart
    override val coarseScalesOffset: Int get() = coarseScalesStart
    override val coarseNormsOffset: Int get() = coarseNormsStart
    override val tailBytesOffset: Int get() = tailBytesStart
    override val tailScalesOffset: Int get() = tailScalesStart
    override val tailNormsOffset: Int get() = tailNormsStart

    override fun idAt(index: Int): String {
        val offset = metaOffsets[index]
        val utfLen = buffer.getShort(offset).toInt() and 0xffff
        return readModifiedUtfAt(buffer, offset, utfLen)
    }

    override fun sourceTextSha256At(index: Int): String {
        val offset = metaOffsets[index]
        val utfLen = buffer.getShort(offset).toInt() and 0xffff
        val hashOffset = offset + 2 + utfLen
        val chars = CharArray(64)
        for (i in 0 until 32) {
            val b = buffer.get(hashOffset + i).toInt() and 0xff
            chars[i * 2] = HEX_CHARS[b ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[b and 0x0f]
        }
        return String(chars)
    }

    override fun createdAtAt(index: Int): Long {
        val offset = metaOffsets[index]
        val utfLen = buffer.getShort(offset).toInt() and 0xffff
        return buffer.getLong(offset + 2 + utfLen + 32)
    }

    override fun coarseScaleAt(index: Int): Float = buffer.getFloat(coarseScalesStart + index * Float.SIZE_BYTES)

    override fun coarseByteNormAt(index: Int): Float = buffer.getFloat(coarseNormsStart + index * Float.SIZE_BYTES)

    override fun tailScaleAt(index: Int): Float = buffer.getFloat(tailScalesStart + index * Float.SIZE_BYTES)

    override fun tailByteNormAt(index: Int): Float = buffer.getFloat(tailNormsStart + index * Float.SIZE_BYTES)

    override fun fullNormAt(index: Int): Double {
        val cPart = coarseScaleAt(index).toDouble() * coarseByteNormAt(index).toDouble()
        if (tailDimensions == 0) return cPart
        val tPart = tailScaleAt(index).toDouble() * tailByteNormAt(index).toDouble()
        return sqrt(cPart * cPart + tPart * tPart)
    }

    fun valueAt(
        recordIndex: Int,
        dimIndex: Int,
    ): Float =
        if (dimIndex < coarseDimensions) {
            buffer.get(coarseBytesStart + recordIndex * coarseDimensions + dimIndex).toFloat() *
                coarseScaleAt(recordIndex)
        } else {
            buffer.get(tailBytesStart + recordIndex * tailDimensions + (dimIndex - coarseDimensions)).toFloat() *
                tailScaleAt(recordIndex)
        }

    fun fillValues(
        recordIndex: Int,
        destination: FloatArray,
        destinationOffset: Int,
    ) {
        val cScale = coarseScaleAt(recordIndex)
        val cOffset = coarseBytesStart + recordIndex * coarseDimensions
        for (i in 0 until coarseDimensions) {
            val v = buffer.get(cOffset + i).toFloat() * cScale
            require(v.isFinite()) { "Mapped vector contains a non-finite value." }
            destination[destinationOffset + i] = v
        }
        if (tailDimensions > 0) {
            val tScale = tailScaleAt(recordIndex)
            val tOffset = tailBytesStart + recordIndex * tailDimensions
            for (j in 0 until tailDimensions) {
                val v = buffer.get(tOffset + j).toFloat() * tScale
                require(v.isFinite()) { "Mapped vector contains a non-finite value." }
                destination[destinationOffset + coarseDimensions + j] = v
            }
        }
    }

    fun copyCoarseBytes(
        recordIndex: Int,
        destination: ByteArray,
    ) {
        val offset = coarseBytesStart + recordIndex * coarseDimensions
        for (i in 0 until coarseDimensions) {
            destination[i] = buffer.get(offset + i)
        }
    }

    fun copyTailBytes(
        recordIndex: Int,
        destination: ByteArray,
    ) {
        if (tailDimensions == 0) return
        val offset = tailBytesStart + recordIndex * tailDimensions
        for (j in 0 until tailDimensions) {
            destination[j] = buffer.get(offset + j)
        }
    }

    override fun coarseByteDot(
        index: Int,
        queryCoarseInt: IntArray,
    ): Int {
        val offset = coarseBytesStart + index * coarseDimensions
        var dot = 0
        for (i in 0 until coarseDimensions) {
            dot += queryCoarseInt[i] * buffer.get(offset + i).toInt()
        }
        return dot
    }

    override fun tailByteDot(
        index: Int,
        queryTailInt: IntArray,
    ): Int {
        val offset = tailBytesStart + index * tailDimensions
        var dot = 0
        for (j in 0 until tailDimensions) {
            dot += queryTailInt[j] * buffer.get(offset + j).toInt()
        }
        return dot
    }

    override fun coarseFloatDot(
        index: Int,
        query: FloatArray,
    ): Double {
        val offset = coarseBytesStart + index * coarseDimensions
        var dot = 0.0
        for (i in 0 until coarseDimensions) {
            dot += query[i].toDouble() * buffer.get(offset + i).toDouble()
        }
        return dot
    }

    @Suppress("ReturnCount")
    override fun fullCosine(
        index: Int,
        query: FloatArray,
        queryNorm: Double,
    ): Double {
        val cOffset = coarseBytesStart + index * coarseDimensions
        var cDot = 0.0
        for (i in 0 until coarseDimensions) {
            cDot += query[i].toDouble() * buffer.get(cOffset + i).toDouble()
        }
        if (tailDimensions == 0) {
            val cNorm = coarseByteNormAt(index).toDouble()
            return if (cNorm == 0.0) Double.NaN else (cDot / (queryNorm * cNorm)).coerceIn(-1.0, 1.0)
        }
        val cScale = coarseScaleAt(index).toDouble()
        val tScale = tailScaleAt(index).toDouble()
        val cPart = cScale * coarseByteNormAt(index).toDouble()
        val tPart = tScale * tailByteNormAt(index).toDouble()
        val fullNorm = sqrt(cPart * cPart + tPart * tPart)
        if (fullNorm == 0.0) return Double.NaN
        val tOffset = tailBytesStart + index * tailDimensions
        var tDot = 0.0
        for (j in 0 until tailDimensions) {
            tDot += query[coarseDimensions + j].toDouble() * buffer.get(tOffset + j).toDouble()
        }
        val dot = cScale * cDot + tScale * tDot
        return (dot / (queryNorm * fullNorm)).coerceIn(-1.0, 1.0)
    }

    override fun vectorCosine(
        indexA: Int,
        indexB: Int,
    ): Double {
        val normA = fullNormAt(indexA)
        val normB = fullNormAt(indexB)
        if (normA == 0.0 || normB == 0.0) return 0.0
        val cScaleAB = coarseScaleAt(indexA).toDouble() * coarseScaleAt(indexB).toDouble()
        val cOffsetA = coarseBytesStart + indexA * coarseDimensions
        val cOffsetB = coarseBytesStart + indexB * coarseDimensions
        var cDot = 0L
        for (i in 0 until coarseDimensions) {
            cDot += buffer.get(cOffsetA + i).toLong() * buffer.get(cOffsetB + i).toLong()
        }
        var dot = cScaleAB * cDot.toDouble()
        if (tailDimensions > 0) {
            val tScaleAB = tailScaleAt(indexA).toDouble() * tailScaleAt(indexB).toDouble()
            val tOffsetA = tailBytesStart + indexA * tailDimensions
            val tOffsetB = tailBytesStart + indexB * tailDimensions
            var tDot = 0L
            for (j in 0 until tailDimensions) {
                tDot += buffer.get(tOffsetA + j).toLong() * buffer.get(tOffsetB + j).toLong()
            }
            dot += tScaleAB * tDot.toDouble()
        }
        return (dot / (normA * normB)).coerceIn(-1.0, 1.0)
    }

    fun materializeRecord(index: Int): StoredVector =
        StoredVector(
            id = idAt(index),
            sourceTextSha256 = sourceTextSha256At(index),
            createdAtEpochMillis = createdAtAt(index),
            values = ColumnarVectorValues(this, index),
        )

    companion object {
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun readModifiedUtfAt(
            buffer: ByteBuffer,
            lengthPrefixOffset: Int,
            utfByteLength: Int,
        ): String {
            val encoded = ByteArray(utfByteLength + 2)
            encoded[0] = (utfByteLength ushr 8).toByte()
            encoded[1] = utfByteLength.toByte()
            for (i in 0 until utfByteLength) {
                encoded[i + 2] = buffer.get(lengthPrefixOffset + 2 + i)
            }
            return DataInputStream(encoded.inputStream()).use { it.readUTF() }
        }
    }
}

/** Lazy list view that avoids allocating N StoredVector objects when decoding a V3 mmap snapshot. */
private class ColumnarStoredVectorList(
    val index: MappedColumnarVectorIndex,
) : AbstractList<StoredVector>(), RandomAccess {
    override val size: Int
        get() = index.count

    override fun get(index: Int): StoredVector {
        if (index !in 0 until size) throw IndexOutOfBoundsException(index)
        return this.index.materializeRecord(index)
    }
}

data class StoredVector(
    val id: String,
    val sourceTextSha256: String,
    val createdAtEpochMillis: Long,
    val values: List<Float>,
) {
    init {
        require(id.isNotBlank()) { "Vector ID must not be blank." }
        if (values !is ColumnarVectorValues) {
            require(sourceTextSha256.matches(SHA256_PATTERN)) {
                "Source text hash must be a 64-character lowercase SHA-256 hex digest."
            }
        }
        require(createdAtEpochMillis >= 0) { "Vector timestamp must not be negative." }
        require(values.isNotEmpty()) { "Vector must not be empty." }
        if (values !is MappedVectorValues && values !is ColumnarVectorValues) {
            require(values.all(Float::isFinite)) { "Vector values must be finite." }
        }
    }

    companion object {
        private val SHA256_PATTERN = Regex("[0-9a-f]{64}")
    }
}

data class VectorSnapshot(
    val modelId: String,
    val dimensions: Int,
    val records: List<StoredVector>,
) {
    /** 64-char lowercase SHA-256 trailer of the backing snapshot file when decoded from disk/bytes. */
    internal var trailerSha256: String? = null

    /** Non-null for V3 mmap snapshots; enables zero-allocation columnar & NEON search. */
    internal val columnarIndex: ColumnarVectorIndex?
        get() = (records as? ColumnarStoredVectorList)?.index

    val norms: DoubleArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val columnar = (records as? ColumnarStoredVectorList)?.index
        if (columnar != null) {
            DoubleArray(columnar.count) { i -> columnar.fullNormAt(i) }
        } else {
            val scratch = FloatArray(dimensions)
            DoubleArray(records.size) { index ->
                val values = records[index].values
                var squared = 0.0
                if (values is FloatVectorView) {
                    values.fillInto(scratch)
                    for (value in scratch) squared += value.toDouble() * value.toDouble()
                } else {
                    for (value in values) squared += value.toDouble() * value.toDouble()
                }
                sqrt(squared)
            }
        }
    }

    init {
        require(modelId.isNotBlank()) { "Embedding model ID must not be blank." }
        require(dimensions in 1..VectorSnapshotCodec.MAX_DIMENSIONS) {
            "Embedding dimension is outside the supported range."
        }
        require(records.size <= VectorSnapshotCodec.MAX_RECORDS) {
            "Snapshot contains too many vector records."
        }
        if (records !is ColumnarStoredVectorList) {
            require(records.map(StoredVector::id).distinct().size == records.size) {
                "Vector IDs must be unique."
            }
            require(records.all { it.values.size == dimensions }) {
                "Every stored vector must match the snapshot dimension."
            }
        }
    }
}

/**
 * Versioned binary format with a SHA-256 integrity check.
 *
 * - Version 1 (legacy): interleaved float32 records.
 * - Version 2 (legacy): interleaved int8 records with one scale per vector.
 * - Version 3 (current): columnar split layout (contiguous 128d coarse int8 + dynamic tail int8
 *   quantized with MSE-optimal outlier clipping + precomputed norms + 32-byte raw SHA-256 hashes),
 *   stream-encoded with ~64 KiB stream buffer so 100k-record snapshots do not OOM.
 */
@Suppress("LargeClass", "TooManyFunctions")
object VectorSnapshotCodec {
    const val MAX_DIMENSIONS = 4096
    const val MAX_RECORDS = 1_000_000
    const val MAX_SNAPSHOT_BYTES = 128 * 1024 * 1024

    private const val MAGIC = 0x4D425633 // MBV3
    private const val LEGACY_V1 = 1
    private const val LEGACY_V2 = 2
    private const val FORMAT_VERSION = 3
    private const val CHECKSUM_BYTES = 32
    private const val MAX_MAPPED_UTF_BYTES = 65_535
    private const val V1_V2_RECORD_OVERHEAD_BYTES = 77L
    private const val V3_FIXED_META_OVERHEAD_BYTES = 43L // 2B len + >=1B id + 32B raw sha256 + 8B ts
    private const val V3_FLOAT_STATS_PER_RECORD_BYTES = 16L // coarseScale, coarseByteNorm, tailScale, tailByteNorm
    private const val MIN_QUANT_SCALE = 1.17549435E-38f
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val CLIP_SEARCH_MIN_DIMS = 64
    private val CLIP_RATIOS = floatArrayOf(1.0f, 0.90f, 0.82f, 0.74f, 0.66f, 0.58f, 0.50f)

    internal fun coarseDimensionsFor(dimensions: Int): Int = minOf(dimensions, VectorSimilaritySearch.COARSE_DIMENSIONS)

    internal fun validatePayloadBudget(
        payloadLength: Long,
        count: Int,
        dimensions: Int,
        formatVersion: Int,
    ) {
        require(payloadLength >= 0L) { "Snapshot payload length is invalid." }
        when (formatVersion) {
            LEGACY_V1 -> {
                val maxValues = (payloadLength - count.toLong() * V1_V2_RECORD_OVERHEAD_BYTES) / Float.SIZE_BYTES
                require(count.toLong() * dimensions.toLong() <= maxValues) {
                    "Snapshot payload is too small for $count records of $dimensions values."
                }
            }
            LEGACY_V2 -> {
                val overhead = V1_V2_RECORD_OVERHEAD_BYTES + Float.SIZE_BYTES
                val maxValues = payloadLength - count.toLong() * overhead
                require(count.toLong() * dimensions.toLong() <= maxValues) {
                    "Snapshot payload is too small for $count records of $dimensions values."
                }
            }
            FORMAT_VERSION -> {
                val minBytesPerRecord =
                    V3_FIXED_META_OVERHEAD_BYTES + V3_FLOAT_STATS_PER_RECORD_BYTES + dimensions.toLong()
                require(count.toLong() * minBytesPerRecord <= payloadLength) {
                    "Snapshot payload is too small for $count records of $dimensions values."
                }
            }
            else -> throw IllegalArgumentException("Vector snapshot format version is unsupported.")
        }
    }

    /**
     * Streams a V3 snapshot directly to [output] using a ~64 KiB stream buffer, avoiding the 3x
     * full-snapshot ByteArray copies that cause OOM at 100k. Returns total bytes written.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    fun encodeTo(
        snapshot: VectorSnapshot,
        output: OutputStream,
    ): Long {
        val count = snapshot.records.size
        val dimensions = snapshot.dimensions
        val coarseDims = coarseDimensionsFor(dimensions)
        val tailDims = dimensions - coarseDims

        val modelUtfBytes = modifiedUtf8Length(snapshot.modelId)
        val headerBytes = 4L + 4L + 2L + modelUtfBytes + 4L + 4L + 4L + 4L
        val coarseSectionBytes = count.toLong() * coarseDims
        val coarseStatsBytes = count.toLong() * Float.SIZE_BYTES * 2L
        val tailSectionBytes = count.toLong() * tailDims
        val tailStatsBytes = count.toLong() * Float.SIZE_BYTES * 2L

        var metaSectionBytes = 0L
        val columnarSource = (snapshot.records as? ColumnarStoredVectorList)?.index
        for (i in 0 until count) {
            val id = columnarSource?.idAt(i) ?: snapshot.records[i].id
            metaSectionBytes += 2L + modifiedUtf8Length(id) + 32L + 8L
        }

        val payloadLengthLong =
            headerBytes +
                coarseSectionBytes +
                coarseStatsBytes +
                tailSectionBytes +
                tailStatsBytes +
                metaSectionBytes
        val totalBytes = 4L + payloadLengthLong + CHECKSUM_BYTES
        require(payloadLengthLong <= Int.MAX_VALUE && totalBytes <= MAX_SNAPSHOT_BYTES) {
            "Vector snapshot exceeds the size limit."
        }
        val payloadLength = payloadLengthLong.toInt()

        if (columnarSource == null) {
            for (record in snapshot.records) {
                require(record.values.size == dimensions) {
                    "Every persisted vector must match the snapshot dimension."
                }
                if (record.values !is RawV3VectorView && record.values !is MappedVectorValues) {
                    require(record.values.isNotEmpty() && record.values.all(Float::isFinite)) {
                        "Persisted vectors must contain only finite values."
                    }
                }
            }
        }

        val buffered = BufferedOutputStream(output, STREAM_BUFFER_BYTES)
        val envelopeOut = DataOutputStream(buffered)
        envelopeOut.writeInt(payloadLength)
        envelopeOut.flush()

        val digest = MessageDigest.getInstance("SHA-256")
        val payloadOut = DataOutputStream(DigestOutputStream(buffered, digest))

        payloadOut.writeInt(MAGIC)
        payloadOut.writeInt(FORMAT_VERSION)
        payloadOut.writeUTF(snapshot.modelId)
        payloadOut.writeInt(dimensions)
        payloadOut.writeInt(count)
        payloadOut.writeInt(coarseDims)
        payloadOut.writeInt(0) // reserved binaryWords = 0 (kept for V3 header compatibility)

        val floatScratch = FloatArray(dimensions)
        val coarseScratch = ByteArray(coarseDims)
        val tailScratch = ByteArray(tailDims)
        val coarseScales = FloatArray(count)
        val coarseByteNorms = FloatArray(count)
        val tailScales = FloatArray(count)
        val tailByteNorms = FloatArray(count)

        // Section 1: contiguous coarse int8 bytes
        for (i in 0 until count) {
            val rawV3 = rawV3ViewAt(snapshot, columnarSource, i)
            if (rawV3 != null && rawV3.dimensions == dimensions && rawV3.coarseDimensions == coarseDims) {
                rawV3.copyCoarseBytes(coarseScratch)
                coarseScales[i] = rawV3.coarseScale
                coarseByteNorms[i] = rawV3.coarseByteNorm
            } else {
                loadVectorFloats(snapshot.records[i].values, floatScratch)
                val (scale, byteNorm) = quantizeSlice(floatScratch, 0, coarseDims, coarseScratch)
                coarseScales[i] = scale
                coarseByteNorms[i] = byteNorm
            }
            payloadOut.write(coarseScratch)
        }

        // Section 2: coarse scales + precomputed coarse byte norms
        for (i in 0 until count) payloadOut.writeFloat(coarseScales[i])
        for (i in 0 until count) payloadOut.writeFloat(coarseByteNorms[i])

        // Section 3: contiguous dynamic tail int8 bytes
        for (i in 0 until count) {
            val rawV3 = rawV3ViewAt(snapshot, columnarSource, i)
            if (rawV3 != null && rawV3.dimensions == dimensions && rawV3.coarseDimensions == coarseDims) {
                if (tailDims > 0) {
                    rawV3.copyTailBytes(tailScratch)
                    payloadOut.write(tailScratch)
                }
                tailScales[i] = rawV3.tailScale
                tailByteNorms[i] = rawV3.tailByteNorm
            } else if (tailDims > 0) {
                loadVectorFloats(snapshot.records[i].values, floatScratch)
                val (tScale, tByteNorm) = quantizeSlice(floatScratch, coarseDims, tailDims, tailScratch)
                payloadOut.write(tailScratch)
                tailScales[i] = tScale
                tailByteNorms[i] = tByteNorm
            } else {
                tailScales[i] = 1f
                tailByteNorms[i] = 0f
            }
        }

        // Section 4: tail scales + precomputed tail byte norms
        for (i in 0 until count) payloadOut.writeFloat(tailScales[i])
        for (i in 0 until count) payloadOut.writeFloat(tailByteNorms[i])

        // Section 5: compact metadata (id + 32-byte raw sha256 + createdAt)
        val hashBytes = ByteArray(32)
        for (i in 0 until count) {
            if (columnarSource != null) {
                payloadOut.writeUTF(columnarSource.idAt(i))
                writeHexTo32Bytes(columnarSource.sourceTextSha256At(i), hashBytes)
                payloadOut.write(hashBytes)
                payloadOut.writeLong(columnarSource.createdAtAt(i))
            } else {
                val record = snapshot.records[i]
                payloadOut.writeUTF(record.id)
                writeHexTo32Bytes(record.sourceTextSha256, hashBytes)
                payloadOut.write(hashBytes)
                payloadOut.writeLong(record.createdAtEpochMillis)
            }
        }

        payloadOut.flush()
        val checksum = digest.digest()
        buffered.write(checksum)
        buffered.flush()
        return totalBytes
    }

    fun encode(snapshot: VectorSnapshot): ByteArray {
        val buffer = ByteArrayOutputStream(estimateEncodedBytes(snapshot))
        encodeTo(snapshot, buffer)
        return buffer.toByteArray().also {
            require(it.size <= MAX_SNAPSHOT_BYTES) { "Vector snapshot exceeds the size limit." }
        }
    }

    @Suppress("LongMethod")
    fun decodeMapped(
        source: ByteBuffer,
        verifyChecksum: Boolean = true,
    ): VectorSnapshot {
        val mapped = source.asReadOnlyBuffer().order(ByteOrder.BIG_ENDIAN)
        require(mapped.remaining() <= MAX_SNAPSHOT_BYTES) { "Vector snapshot exceeds the size limit." }
        val envelope = mapped.duplicate().order(ByteOrder.BIG_ENDIAN)
        require(envelope.remaining() >= 4 + 8 + CHECKSUM_BYTES) { "Vector snapshot is truncated." }
        val payloadLength = envelope.int
        val payloadStart = envelope.position()
        require(payloadLength >= 8 && payloadLength.toLong() == envelope.remaining().toLong() - CHECKSUM_BYTES) {
            "Vector snapshot length is invalid."
        }
        val payloadEnd = payloadStart + payloadLength
        val actualChecksum = ByteArray(CHECKSUM_BYTES)
        val checksumView = mapped.duplicate()
        checksumView.position(payloadEnd)
        checksumView.get(actualChecksum)
        if (verifyChecksum) {
            val payloadView = mapped.duplicate()
            payloadView.position(payloadStart)
            payloadView.limit(payloadEnd)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(payloadView.slice())
            require(MessageDigest.isEqual(actualChecksum, digest.digest())) {
                "Vector snapshot integrity check failed."
            }
        }
        val trailerHex = actualChecksum.joinToString("") { "%02x".format(it) }

        val input = mapped.duplicate().order(ByteOrder.BIG_ENDIAN)
        input.position(payloadStart)
        input.limit(payloadEnd)
        require(input.int == MAGIC) { "Vector snapshot magic does not match." }
        val formatVersion = input.int
        require(formatVersion == LEGACY_V1 || formatVersion == LEGACY_V2 || formatVersion == FORMAT_VERSION) {
            "Vector snapshot format version is unsupported."
        }
        val modelId = readMappedUtf(input)
        val dimensions = input.int
        require(dimensions in 1..MAX_DIMENSIONS) { "Vector dimension is invalid." }
        val count = input.int
        require(count in 0..MAX_RECORDS) { "Vector record count is invalid." }
        validatePayloadBudget(
            payloadLength = payloadLength.toLong(),
            count = count,
            dimensions = dimensions,
            formatVersion = formatVersion,
        )

        val snapshot =
            if (formatVersion == FORMAT_VERSION) {
                decodeMappedV3(mapped, input, payloadEnd, modelId, dimensions, count)
            } else {
                decodeMappedLegacy(mapped, input, payloadEnd, modelId, dimensions, count, formatVersion)
            }
        snapshot.trailerSha256 = trailerHex
        return snapshot
    }

    @Suppress("LongMethod", "ReturnCount")
    fun decode(bytes: ByteArray): VectorSnapshot {
        require(bytes.size <= MAX_SNAPSHOT_BYTES) { "Vector snapshot exceeds the size limit." }
        require(bytes.size >= 4 + 8 + CHECKSUM_BYTES) { "Vector snapshot is truncated." }

        val peek = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val peekLen = peek.int
        if (peekLen >= 8 && peekLen == bytes.size - 4 - CHECKSUM_BYTES) {
            val magic = peek.int
            val version = peek.int
            if (magic == MAGIC && version == FORMAT_VERSION) {
                return decodeMapped(ByteBuffer.wrap(bytes.copyOf()), verifyChecksum = true)
            }
        }

        val envelope = DataInputStream(bytes.inputStream())
        val payloadLength = envelope.readInt()
        require(payloadLength >= 8 && payloadLength == bytes.size - 4 - CHECKSUM_BYTES) {
            "Vector snapshot length is invalid."
        }
        val payload = ByteArray(payloadLength)
        envelope.readFully(payload)
        val checksum = ByteArray(CHECKSUM_BYTES)
        envelope.readFully(checksum)
        require(envelope.available() == 0) { "Vector snapshot contains trailing data." }
        val expectedChecksum = MessageDigest.getInstance("SHA-256").digest(payload)
        require(MessageDigest.isEqual(checksum, expectedChecksum)) {
            "Vector snapshot integrity check failed."
        }

        val input = DataInputStream(payload.inputStream())
        require(input.readInt() == MAGIC) { "Vector snapshot magic does not match." }
        val formatVersion = input.readInt()
        require(formatVersion == LEGACY_V1 || formatVersion == LEGACY_V2) {
            "Vector snapshot format version is unsupported."
        }
        val modelId = input.readUTF()
        val dimensions = input.readInt()
        require(dimensions in 1..MAX_DIMENSIONS) { "Vector dimension is invalid." }
        val count = input.readInt()
        require(count in 0..MAX_RECORDS) { "Vector record count is invalid." }
        validatePayloadBudget(
            payloadLength = payloadLength.toLong(),
            count = count,
            dimensions = dimensions,
            formatVersion = formatVersion,
        )

        val records = ArrayList<StoredVector>(count)
        repeat(count) {
            val id = input.readUTF()
            val sourceHash = input.readUTF()
            val createdAt = input.readLong()
            val values =
                if (formatVersion == LEGACY_V1) {
                    FloatArray(dimensions) { input.readFloat() }.asList()
                } else {
                    val scale = input.readFloat()
                    require(scale.isFinite() && scale > 0f) { "Vector quantization scale is invalid." }
                    FloatArray(dimensions) { input.readByte().toFloat() * scale }.asList()
                }
            require(values.size == dimensions) { "Decoded vector dimension does not match the snapshot." }
            records +=
                StoredVector(
                    id = id,
                    sourceTextSha256 = sourceHash,
                    createdAtEpochMillis = createdAt,
                    values = values,
                )
        }
        require(input.available() == 0) { "Vector snapshot payload contains trailing data." }
        return VectorSnapshot(modelId = modelId, dimensions = dimensions, records = records).also {
            it.trailerSha256 = checksum.joinToString("") { b -> "%02x".format(b) }
        }
    }

    @Suppress("LongMethod", "LongParameterList")
    private fun decodeMappedV3(
        mapped: ByteBuffer,
        input: ByteBuffer,
        payloadEnd: Int,
        modelId: String,
        dimensions: Int,
        count: Int,
    ): VectorSnapshot {
        require(input.remaining() >= 8) { "Vector snapshot V3 header is truncated." }
        val coarseDims = input.int
        val legacyBinaryWords = input.int
        require(coarseDims == coarseDimensionsFor(dimensions)) { "Vector snapshot coarse dimension is invalid." }
        require(legacyBinaryWords == 0 || legacyBinaryWords == ((dimensions + 63) ushr 6)) {
            "Vector snapshot binary width is invalid."
        }
        val tailDims = dimensions - coarseDims

        // Backward-compat skip if an older V3 file still carries a deprecated 1-bit section.
        advanceSection(input, count.toLong() * legacyBinaryWords * Long.SIZE_BYTES)

        val coarseBytes = count.toLong() * coarseDims
        val floatBlockBytes = count.toLong() * Float.SIZE_BYTES
        val tailBytes = count.toLong() * tailDims

        val coarseBytesStart = advanceSection(input, coarseBytes)
        val coarseScalesStart = advanceSection(input, floatBlockBytes)
        val coarseNormsStart = advanceSection(input, floatBlockBytes)
        val tailBytesStart = advanceSection(input, tailBytes)
        val tailScalesStart = advanceSection(input, floatBlockBytes)
        val tailNormsStart = advanceSection(input, floatBlockBytes)

        for (i in 0 until count) {
            val cScale = mapped.getFloat(coarseScalesStart + i * Float.SIZE_BYTES)
            require(cScale.isFinite() && cScale > 0f && cScale <= Float.MAX_VALUE / 127f) {
                "Vector quantization scale is invalid."
            }
            val cNorm = mapped.getFloat(coarseNormsStart + i * Float.SIZE_BYTES)
            require(cNorm.isFinite() && cNorm >= 0f) { "Vector norm is invalid." }
            val tScale = mapped.getFloat(tailScalesStart + i * Float.SIZE_BYTES)
            require(tScale.isFinite() && tScale > 0f && tScale <= Float.MAX_VALUE / 127f) {
                "Vector quantization scale is invalid."
            }
            val tNorm = mapped.getFloat(tailNormsStart + i * Float.SIZE_BYTES)
            require(tNorm.isFinite() && tNorm >= 0f) { "Vector norm is invalid." }
        }

        val metaOffsets = IntArray(count)
        val seenIds = HashSet<String>(count)
        for (i in 0 until count) {
            metaOffsets[i] = input.position()
            val id = readMappedUtf(input)
            require(id.isNotBlank()) { "Vector ID must not be blank." }
            require(seenIds.add(id)) { "Vector IDs must be unique." }
            require(input.remaining() >= 32 + 8) { "Vector snapshot metadata is truncated." }
            input.position(input.position() + 32)
            val createdAt = input.long
            require(createdAt >= 0L) { "Vector timestamp must not be negative." }
        }
        require(input.position() == payloadEnd) { "Vector snapshot payload contains trailing data." }

        val columnarIndex =
            MappedColumnarVectorIndex(
                buffer = mapped,
                count = count,
                dimensions = dimensions,
                coarseDimensions = coarseDims,
                coarseBytesStart = coarseBytesStart,
                coarseScalesStart = coarseScalesStart,
                coarseNormsStart = coarseNormsStart,
                tailBytesStart = tailBytesStart,
                tailScalesStart = tailScalesStart,
                tailNormsStart = tailNormsStart,
                metaOffsets = metaOffsets,
            )
        return VectorSnapshot(modelId, dimensions, ColumnarStoredVectorList(columnarIndex))
    }

    @Suppress("LongParameterList")
    private fun decodeMappedLegacy(
        mapped: ByteBuffer,
        input: ByteBuffer,
        payloadEnd: Int,
        modelId: String,
        dimensions: Int,
        count: Int,
        formatVersion: Int,
    ): VectorSnapshot {
        val records = ArrayList<StoredVector>(count)
        repeat(count) {
            val id = readMappedUtf(input)
            val sourceHash = readMappedUtf(input)
            val createdAt = input.long
            val scale =
                if (formatVersion == LEGACY_V2) {
                    input.float.also {
                        require(it.isFinite() && it > 0f && it <= Float.MAX_VALUE / 127f) {
                            "Vector quantization scale is invalid."
                        }
                    }
                } else {
                    1f
                }
            val vectorStart = input.position()
            val vectorBytes = if (formatVersion == LEGACY_V1) dimensions * Float.SIZE_BYTES else dimensions
            require(input.remaining() >= vectorBytes) { "Vector data is truncated." }
            if (formatVersion == LEGACY_V2 && !(Byte.MIN_VALUE.toFloat() * scale).isFinite()) {
                repeat(dimensions) { index ->
                    require(input.get(vectorStart + index) != Byte.MIN_VALUE) {
                        "Mapped vector contains a non-finite value."
                    }
                }
            }
            input.position(vectorStart + vectorBytes)
            val values =
                MappedVectorValues(
                    buffer = mapped,
                    start = vectorStart,
                    size = dimensions,
                    legacyFloat32 = formatVersion == LEGACY_V1,
                    scale = scale,
                )
            records += StoredVector(id, sourceHash, createdAt, values)
        }
        require(input.position() == payloadEnd) { "Vector snapshot payload contains trailing data." }
        return VectorSnapshot(modelId, dimensions, records)
    }

    private fun advanceSection(
        input: ByteBuffer,
        byteCount: Long,
    ): Int {
        require(byteCount >= 0L && byteCount <= input.remaining().toLong()) {
            "Vector data is truncated."
        }
        val start = input.position()
        input.position(start + byteCount.toInt())
        return start
    }

    private fun rawV3ViewAt(
        snapshot: VectorSnapshot,
        columnarSource: MappedColumnarVectorIndex?,
        index: Int,
    ): RawV3VectorView? =
        if (columnarSource != null) {
            ColumnarVectorValues(columnarSource, index)
        } else {
            snapshot.records[index].values as? RawV3VectorView
        }

    private fun loadVectorFloats(
        values: List<Float>,
        destination: FloatArray,
    ) {
        if (values is FloatVectorView) {
            values.fillInto(destination)
        } else {
            for (i in destination.indices) {
                val v = values[i]
                require(v.isFinite()) { "Persisted vectors must contain only finite values." }
                destination[i] = v
            }
        }
    }

    /**
     * Quantizes a vector slice to signed int8 using MSE-optimal outlier clipping for slices
     * >= 64 dimensions. Prevents 1-2 activation outlier dimensions from crushing dynamic range on
     * normal dimensions, with zero format overhead and zero impact on clean/axis-aligned vectors.
     */
    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ReturnCount")
    private fun quantizeSlice(
        vector: FloatArray,
        offset: Int,
        length: Int,
        destination: ByteArray,
    ): Pair<Float, Float> {
        var maxAbs = 0f
        for (i in 0 until length) {
            val v = abs(vector[offset + i])
            if (v > maxAbs) maxAbs = v
        }
        require(maxAbs.isFinite()) { "Vector magnitude must be finite." }
        if (maxAbs == 0f) {
            destination.fill(0)
            return 1f to 0f
        }

        var bestScale = (maxAbs / 127f).coerceAtLeast(MIN_QUANT_SCALE)
        if (length >= CLIP_SEARCH_MIN_DIMS) {
            var bestMse = Double.POSITIVE_INFINITY
            for (ratio in CLIP_RATIOS) {
                val candidateScale = ((maxAbs * ratio) / 127f).coerceAtLeast(MIN_QUANT_SCALE)
                if (!candidateScale.isFinite() || candidateScale <= 0f || candidateScale > Float.MAX_VALUE / 127f) {
                    continue
                }
                var mse = 0.0
                for (i in 0 until length) {
                    val orig = vector[offset + i]
                    val q = round(orig / candidateScale).toInt().coerceIn(-127, 127)
                    val diff = orig.toDouble() - q.toDouble() * candidateScale.toDouble()
                    mse += diff * diff
                }
                if (mse < bestMse) {
                    bestMse = mse
                    bestScale = candidateScale
                }
            }
        }

        require(bestScale.isFinite() && bestScale > 0f && bestScale <= Float.MAX_VALUE / 127f) {
            "Vector quantization scale is invalid."
        }
        var normSq = 0L
        for (i in 0 until length) {
            val q = round(vector[offset + i] / bestScale).toInt().coerceIn(-127, 127)
            destination[i] = q.toByte()
            normSq += q.toLong() * q.toLong()
        }
        return bestScale to sqrt(normSq.toDouble()).toFloat()
    }

    private fun estimateEncodedBytes(snapshot: VectorSnapshot): Int {
        val count = snapshot.records.size
        val perRecord = snapshot.dimensions + 128
        return minOf(MAX_SNAPSHOT_BYTES, (256L + count.toLong() * perRecord).toInt().coerceAtLeast(256))
    }

    private fun modifiedUtf8Length(value: String): Int {
        var len = 0
        for (i in value.indices) {
            val c = value[i].code
            len +=
                when {
                    c in 0x0001..0x007F -> 1
                    c > 0x07FF -> 3
                    else -> 2
                }
        }
        require(len in 1..MAX_MAPPED_UTF_BYTES) { "Vector snapshot string length is invalid." }
        return len
    }

    private fun writeHexTo32Bytes(
        hex: String,
        destination: ByteArray,
    ) {
        require(hex.length == 64) { "Source text hash must be 64 hexadecimal characters." }
        for (i in 0 until 32) {
            val hi = hexDigit(hex[i * 2])
            val lo = hexDigit(hex[i * 2 + 1])
            destination[i] = ((hi shl 4) or lo).toByte()
        }
    }

    private fun hexDigit(ch: Char): Int =
        when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> throw IllegalArgumentException("Invalid hexadecimal character in SHA-256 digest.")
        }

    private fun readMappedUtf(input: ByteBuffer): String {
        require(input.remaining() >= 2) { "Vector snapshot string is truncated." }
        val length = input.short.toInt() and 0xffff
        require(length in 1..MAX_MAPPED_UTF_BYTES) { "Vector snapshot string length is invalid." }
        require(input.remaining() >= length) { "Vector snapshot string is truncated." }
        val encoded = ByteArray(length + 2)
        encoded[0] = (length ushr 8).toByte()
        encoded[1] = length.toByte()
        input.get(encoded, 2, length)
        return DataInputStream(encoded.inputStream()).use { it.readUTF() }
    }
}

/**
 * Process-wide bounded LRU cache of mmap-decoded [VectorSnapshot] instances keyed by exact
 * filesystem identity (`fileKey` inode + nanosecond `lastModifiedTime` + `creationTime` + `size`)
 * plus an in-process invalidation generation counter.
 *
 * Avoids `File.lastModified()` second-level truncation (JDK-8177809) so rapid same-second atomic
 * replacements can never return a stale snapshot or bypass integrity verification.
 */
object VectorSnapshotCache {
    private const val CAPACITY = 4
    private const val VERIFIED_CAPACITY = 32

    private data class CacheKey(
        val canonicalPath: String,
        val generation: Long,
        val fileKey: Any,
        val sizeBytes: Long,
        val lastModifiedTime: FileTime,
        val creationTime: FileTime,
    )

    private val generations = ConcurrentHashMap<String, AtomicLong>()

    private val entries =
        object : LinkedHashMap<CacheKey, VectorSnapshot>(CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, VectorSnapshot>?): Boolean = size > CAPACITY
        }

    private val verifiedFiles =
        object : LinkedHashMap<CacheKey, Boolean>(VERIFIED_CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, Boolean>?): Boolean = size > VERIFIED_CAPACITY
        }

    @Suppress("ReturnCount")
    fun loadOrMap(file: File): VectorSnapshot {
        require(file.isFile) { "Vector snapshot file does not exist." }
        val size = file.length()
        require(size in 1L..VectorSnapshotCodec.MAX_SNAPSHOT_BYTES.toLong()) {
            "Vector snapshot exceeds the size limit."
        }
        val beforeKey = resolveCacheKey(file)
        val alreadyVerified: Boolean
        synchronized(this) {
            if (beforeKey != null && beforeKey.sizeBytes == size) {
                entries[beforeKey]?.let { cached ->
                    if (resolveCacheKey(file) == beforeKey) return cached
                    entries.remove(beforeKey)
                }
                alreadyVerified = beforeKey in verifiedFiles
            } else {
                alreadyVerified = false
            }
        }
        val mappedSize: Long
        val snapshot =
            RandomAccessFile(file, "r").use { raf ->
                val channel = raf.channel
                val channelSize = channel.size()
                require(channelSize in 1L..VectorSnapshotCodec.MAX_SNAPSHOT_BYTES.toLong()) {
                    "Vector snapshot exceeds the size limit."
                }
                mappedSize = channelSize
                val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0L, channelSize)
                VectorSnapshotCodec.decodeMapped(mapped, verifyChecksum = !alreadyVerified)
            }
        val afterKey = resolveCacheKey(file)
        if (beforeKey != null && afterKey == beforeKey && afterKey.sizeBytes == mappedSize) {
            synchronized(this) {
                if (resolveCacheKey(file) == afterKey) {
                    entries.keys
                        .filter { it.canonicalPath == afterKey.canonicalPath && it != afterKey }
                        .toList()
                        .forEach(entries::remove)
                    verifiedFiles.keys
                        .filter { it.canonicalPath == afterKey.canonicalPath && it != afterKey }
                        .toList()
                        .forEach(verifiedFiles::remove)
                    verifiedFiles[afterKey] = true
                    entries[afterKey] = snapshot
                }
            }
        }
        return snapshot
    }

    @Synchronized
    fun invalidate(file: File) {
        val path = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        generations.computeIfAbsent(path) { AtomicLong(0L) }.incrementAndGet()
        entries.keys.filter { it.canonicalPath == path }.toList().forEach(entries::remove)
        verifiedFiles.keys.filter { it.canonicalPath == path }.toList().forEach(verifiedFiles::remove)
    }

    @Synchronized
    fun clear() {
        generations.values.forEach(AtomicLong::incrementAndGet)
        entries.clear()
        verifiedFiles.clear()
    }

    private fun resolveCacheKey(file: File): CacheKey? =
        runCatching {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            val fileKey = attrs.fileKey()
            if (!attrs.isRegularFile || fileKey == null) {
                null
            } else {
                val path = file.canonicalPath
                val gen = generations.computeIfAbsent(path) { AtomicLong(0L) }.get()
                CacheKey(
                    canonicalPath = path,
                    generation = gen,
                    fileKey = fileKey,
                    sizeBytes = attrs.size(),
                    lastModifiedTime = attrs.lastModifiedTime(),
                    creationTime = attrs.creationTime(),
                )
            }
        }.getOrNull()
}
