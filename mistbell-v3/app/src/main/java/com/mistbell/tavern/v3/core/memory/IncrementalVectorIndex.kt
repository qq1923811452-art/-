@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.core.memory

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * Small overlay segment layered on top of an immutable base [VectorSnapshot].
 *
 * Binds optionally to [baseSnapshotSha256] (the 32-byte trailer checksum of the base snapshot)
 * so if the process is killed after compaction atomically swaps the new base file but before
 * deleting the old delta file, the next startup detects the mismatch and drops the orphaned delta.
 */
data class VectorDeltaSegment(
    val modelId: String,
    val dimensions: Int,
    val upserts: List<StoredVector>,
    val tombstoneIds: Set<String> = emptySet(),
    val baseSnapshotSha256: String? = null,
) {
    init {
        require(modelId.isNotBlank()) { "Embedding model ID must not be blank." }
        require(dimensions in 1..VectorSnapshotCodec.MAX_DIMENSIONS) {
            "Embedding dimension is outside the supported range."
        }
        require(upserts.map(StoredVector::id).distinct().size == upserts.size) {
            "Delta upsert IDs must be unique."
        }
        require(upserts.all { it.values.size == dimensions }) {
            "Every delta vector must match the delta dimension."
        }
        require(tombstoneIds.size <= VectorDeltaCodec.MAX_TOMBSTONES) {
            "Delta contains too many tombstones."
        }
        require(tombstoneIds.all(String::isNotBlank)) {
            "Tombstone IDs must not be blank."
        }
        require(baseSnapshotSha256 == null || baseSnapshotSha256.matches(SHA256_PATTERN)) {
            "Base snapshot checksum must be a 64-character lowercase SHA-256 hex digest."
        }
    }

    val isEmpty: Boolean get() = upserts.isEmpty() && tombstoneIds.isEmpty()
    val entryCount: Int get() = upserts.size + tombstoneIds.size

    private val upsertIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        upserts.mapTo(HashSet(upserts.size), StoredVector::id)
    }

    /** Base IDs that must be skipped during merged search (either deleted or replaced by an upsert). */
    fun shadowedBaseIds(): Set<String> =
        when {
            upserts.isEmpty() -> tombstoneIds
            tombstoneIds.isEmpty() -> upsertIds
            else -> tombstoneIds + upsertIds
        }

    fun asSnapshot(): VectorSnapshot = VectorSnapshot(modelId = modelId, dimensions = dimensions, records = upserts)

    companion object {
        private val SHA256_PATTERN = Regex("[0-9a-f]{64}")
    }
}

/** Versioned, checksummed binary codec for [VectorDeltaSegment] (supports V1 legacy & V2 base-bound). */
object VectorDeltaCodec {
    const val MAX_DELTA_BYTES = 16 * 1024 * 1024
    const val MAX_TOMBSTONES = 100_000
    private const val MAGIC = 0x4D424431 // MBD1
    private const val LEGACY_VERSION_V1 = 1
    private const val VERSION = 2
    private const val CHECKSUM_BYTES = 32
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun encodeTo(
        delta: VectorDeltaSegment,
        output: OutputStream,
    ): Long {
        val snapshotBytes = VectorSnapshotCodec.encode(delta.asSnapshot())
        val sortedTombstones = delta.tombstoneIds.sorted()

        val payloadBuffer = ByteArrayOutputStream(snapshotBytes.size + sortedTombstones.size * 40 + 164)
        DataOutputStream(payloadBuffer).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeUTF(delta.modelId)
            out.writeInt(delta.dimensions)
            val baseHash = delta.baseSnapshotSha256
            out.writeBoolean(baseHash != null)
            if (baseHash != null) {
                out.write(hexToBytes(baseHash))
            }
            out.writeInt(sortedTombstones.size)
            sortedTombstones.forEach(out::writeUTF)
            out.writeInt(snapshotBytes.size)
            out.write(snapshotBytes)
        }
        val payload = payloadBuffer.toByteArray()
        val totalBytes = 4L + payload.size + CHECKSUM_BYTES
        require(totalBytes <= MAX_DELTA_BYTES) { "Vector delta segment exceeds the size limit." }

        val buffered = BufferedOutputStream(output, STREAM_BUFFER_BYTES)
        val headerOut = DataOutputStream(buffered)
        headerOut.writeInt(payload.size)
        headerOut.flush()

        val digest = MessageDigest.getInstance("SHA-256")
        val digestOut = DigestOutputStream(buffered, digest)
        digestOut.write(payload)
        digestOut.flush()

        buffered.write(digest.digest())
        buffered.flush()
        return totalBytes
    }

    fun encode(delta: VectorDeltaSegment): ByteArray {
        val out = ByteArrayOutputStream()
        encodeTo(delta, out)
        return out.toByteArray()
    }

    @Suppress("LongMethod")
    fun decode(bytes: ByteArray): VectorDeltaSegment {
        require(bytes.size <= MAX_DELTA_BYTES) { "Vector delta segment exceeds the size limit." }
        require(bytes.size >= 4 + 16 + CHECKSUM_BYTES) { "Vector delta segment is truncated." }

        val envelope = DataInputStream(bytes.inputStream())
        val payloadLength = envelope.readInt()
        require(payloadLength >= 16 && payloadLength == bytes.size - 4 - CHECKSUM_BYTES) {
            "Vector delta segment length is invalid."
        }
        val payload = ByteArray(payloadLength)
        envelope.readFully(payload)
        val checksum = ByteArray(CHECKSUM_BYTES)
        envelope.readFully(checksum)
        require(envelope.available() == 0) { "Vector delta segment contains trailing data." }
        val expected = MessageDigest.getInstance("SHA-256").digest(payload)
        require(MessageDigest.isEqual(checksum, expected)) { "Vector delta integrity check failed." }

        val input = DataInputStream(payload.inputStream())
        require(input.readInt() == MAGIC) { "Vector delta magic does not match." }
        val version = input.readInt()
        require(version == LEGACY_VERSION_V1 || version == VERSION) { "Vector delta version is unsupported." }
        val modelId = input.readUTF()
        val dimensions = input.readInt()
        require(dimensions in 1..VectorSnapshotCodec.MAX_DIMENSIONS) { "Vector delta dimension is invalid." }
        val baseSnapshotSha256 =
            if (version == VERSION && input.readBoolean()) {
                val hashBytes = ByteArray(CHECKSUM_BYTES)
                input.readFully(hashBytes)
                bytesToHex(hashBytes)
            } else {
                null
            }
        val tombstoneCount = input.readInt()
        require(tombstoneCount in 0..MAX_TOMBSTONES) { "Vector delta tombstone count is invalid." }
        val tombstones = LinkedHashSet<String>(tombstoneCount)
        repeat(tombstoneCount) { tombstones += input.readUTF() }
        val embeddedLength = input.readInt()
        require(embeddedLength in 0..VectorSnapshotCodec.MAX_SNAPSHOT_BYTES && embeddedLength == input.available()) {
            "Vector delta snapshot payload length is invalid."
        }
        val embeddedBytes = ByteArray(embeddedLength)
        input.readFully(embeddedBytes)
        val embedded = VectorSnapshotCodec.decode(embeddedBytes)
        require(embedded.modelId == modelId && embedded.dimensions == dimensions) {
            "Vector delta metadata does not match its embedded snapshot."
        }
        return VectorDeltaSegment(
            modelId = modelId,
            dimensions = dimensions,
            upserts = embedded.records,
            tombstoneIds = tombstones,
            baseSnapshotSha256 = baseSnapshotSha256,
        )
    }

    internal fun bytesToHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xff
            chars[i * 2] = HEX_CHARS[b ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[b and 0x0f]
        }
        return String(chars)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length == 64) { "SHA-256 must contain 64 hexadecimal characters." }
        return ByteArray(32) { i ->
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hexadecimal character in SHA-256." }
            ((hi shl 4) or lo).toByte()
        }
    }
}

/** Compaction policy, crash-safe delta matching, and streaming file I/O for Base + Delta indexes. */
object IncrementalVectorIndexPolicy {
    const val DEFAULT_COMPACT_MIN_ENTRIES = 256
    private const val COMPACT_MIN_RATIO_ENTRIES = 16
    private const val COMPACT_RATIO_DENOMINATOR = 10
    private const val MIN_SNAPSHOT_BYTES = 44L
    private const val CHECKSUM_BYTES = 32

    @Suppress("ReturnCount")
    fun shouldCompact(
        baseRecordCount: Int,
        delta: VectorDeltaSegment,
        minEntriesThreshold: Int = DEFAULT_COMPACT_MIN_ENTRIES,
    ): Boolean {
        if (baseRecordCount <= 0) return true
        if (delta.entryCount >= minEntriesThreshold) return true
        if (delta.tombstoneIds.size >= baseRecordCount) return true
        if (delta.entryCount >= COMPACT_MIN_RATIO_ENTRIES &&
            delta.entryCount * COMPACT_RATIO_DENOMINATOR >= baseRecordCount
        ) {
            return true
        }
        return false
    }

    /**
     * Reads the 32-byte SHA-256 trailer directly from the tail of [baseSnapshotFile] in O(1) I/O
     * without hashing the full file. Identical trailer layout across V1, V2, and V3 snapshots.
     */
    @Suppress("ReturnCount")
    fun readSnapshotChecksum(baseSnapshotFile: File): String? {
        if (!baseSnapshotFile.isFile) return null
        val size = baseSnapshotFile.length()
        if (size < MIN_SNAPSHOT_BYTES) return null
        return runCatching {
            val trailer = ByteArray(CHECKSUM_BYTES)
            RandomAccessFile(baseSnapshotFile, "r").use { raf ->
                raf.seek(size - CHECKSUM_BYTES)
                raf.readFully(trailer)
            }
            VectorDeltaCodec.bytesToHex(trailer)
        }.getOrNull()
    }

    /**
     * Loads [deltaFile] ONLY if its bound `baseSnapshotSha256` still matches [baseSnapshotFile].
     *
     * If a crash occurred right after compaction atomically swapped the new base file and before
     * deleting the old delta file, the checksum mismatch immediately identifies the orphaned delta,
     * deletes it best-effort, and returns null so stale tombstones/upserts can never corrupt reads.
     */
    @Suppress("ReturnCount")
    fun loadMatchingDelta(
        baseSnapshotFile: File,
        deltaFile: File = deltaFileFor(baseSnapshotFile),
    ): VectorDeltaSegment? {
        if (!deltaFile.isFile) return null
        if (deltaFile.length() !in 1L..VectorSnapshotCodec.MAX_SNAPSHOT_BYTES.toLong()) return null
        val delta = runCatching { VectorDeltaCodec.decode(deltaFile.readBytes()) }.getOrNull() ?: return null
        val boundBaseHash = delta.baseSnapshotSha256 ?: return delta
        val actualBaseHash = readSnapshotChecksum(baseSnapshotFile)
        if (actualBaseHash == null || actualBaseHash != boundBaseHash) {
            runCatching { deltaFile.delete() }
            return null
        }
        return delta
    }

    /**
     * Produces a sorted merged [VectorSnapshot] from [base] and [delta] without dequantizing
     * surviving V3 base records, ready for streaming compaction via [writeSnapshotAtomically].
     */
    @Suppress("NestedBlockDepth")
    fun mergeForCompaction(
        base: VectorSnapshot?,
        delta: VectorDeltaSegment,
    ): VectorSnapshot {
        val shadowed = delta.shadowedBaseIds()
        val merged = ArrayList<StoredVector>((base?.records?.size ?: 0) + delta.upserts.size)
        if (base != null && base.modelId == delta.modelId && base.dimensions == delta.dimensions) {
            val col = base.columnarIndex
            if (col != null) {
                for (i in 0 until col.count) {
                    if (col.idAt(i) !in shadowed) merged += base.records[i]
                }
            } else {
                for (record in base.records) {
                    if (record.id !in shadowed) merged += record
                }
            }
        }
        merged += delta.upserts
        merged.sortBy(StoredVector::id)
        return VectorSnapshot(
            modelId = delta.modelId,
            dimensions = delta.dimensions,
            records = merged,
        )
    }

    /** Streams a V3 snapshot atomically to [targetFile] (~64 KiB stream buffer) and invalidates mmap cache. */
    fun writeSnapshotAtomically(
        snapshot: VectorSnapshot,
        targetFile: File,
    ): Long {
        val parent = requireNotNull(targetFile.parentFile) { "Snapshot file must have a parent directory." }
        check(parent.isDirectory || parent.mkdirs()) { "Snapshot directory could not be created." }
        val temp = File.createTempFile(targetFile.name + ".", ".tmp", parent)
        return try {
            val written =
                FileOutputStream(temp).use { fos ->
                    val bytes = VectorSnapshotCodec.encodeTo(snapshot, fos)
                    fos.fd.sync()
                    bytes
                }
            moveAtomically(temp, targetFile)
            VectorSnapshotCache.invalidate(targetFile)
            written
        } finally {
            temp.delete()
        }
    }

    /** Writes a compact delta file atomically to [targetFile]. */
    fun writeDeltaAtomically(
        delta: VectorDeltaSegment,
        targetFile: File,
    ): Long {
        val parent = requireNotNull(targetFile.parentFile) { "Delta file must have a parent directory." }
        check(parent.isDirectory || parent.mkdirs()) { "Delta directory could not be created." }
        val temp = File.createTempFile(targetFile.name + ".", ".tmp", parent)
        return try {
            val written =
                FileOutputStream(temp).use { fos ->
                    val bytes = VectorDeltaCodec.encodeTo(delta, fos)
                    fos.fd.sync()
                    bytes
                }
            moveAtomically(temp, targetFile)
            written
        } finally {
            temp.delete()
        }
    }

    fun deltaFileFor(baseSnapshotFile: File): File = File(baseSnapshotFile.parentFile, baseSnapshotFile.name + ".delta")

    private fun moveAtomically(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
