@file:Suppress("MagicNumber", "TooManyFunctions")

package com.mistbell.tavern.v3.feature.embedding

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class DownloadedEmbeddingModel(
    val file: File,
    val sizeBytes: Long,
    val sha256: String,
    /** True only when the bytes match the published SM8650-specific model checksum. */
    val isQualcommSm8650Optimized: Boolean,
)

class EmbeddingGemma2ModelAssetManager(
    private val modelDirectory: File,
    private val preferQualcommSm8650Model: Boolean = false,
    /** Allows a portable .litertlm bundle whose checksum is not the published one. */
    private val allowCustomModel: Boolean = false,
) {
    private val selectedModelFileName =
        if (preferQualcommSm8650Model) {
            QUALCOMM_SM8650_MODEL_FILE_NAME
        } else {
            MODEL_FILE_NAME
        }
    private val selectedModelSha256 =
        if (preferQualcommSm8650Model) {
            QUALCOMM_SM8650_MODEL_SHA256
        } else {
            PORTABLE_MODEL_SHA256
        }
    private val selectedModelUrl =
        if (preferQualcommSm8650Model) {
            QUALCOMM_SM8650_MODEL_DOWNLOAD_URL
        } else {
            MODEL_DOWNLOAD_URL
        }
    private val modelFile = File(modelDirectory, selectedModelFileName)
    private val digestFile = File(modelDirectory, "$selectedModelFileName.sha256")
    private val locks: DirectoryLocks = locksFor(modelDirectory)

    /** Fast identity check for cache lookup; does not hash or initialize the model. */
    fun cacheProfileId(): String = EmbeddingVectorCache.modelProfileId(modelFile, preferQualcommSm8650Model)

    suspend fun download(onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> }): DownloadedEmbeddingModel =
        withContext(Dispatchers.IO) {
            locks.transferLock.lock()
            try {
                check(modelDirectory.isDirectory || modelDirectory.mkdirs()) {
                    "Model directory could not be created."
                }
                val temporaryFile = File(modelDirectory, "$selectedModelFileName.download")
                val temporaryDigestFile = File(modelDirectory, "$selectedModelFileName.sha256.tmp")
                if (temporaryDigestFile.exists() && !temporaryDigestFile.delete()) {
                    error("An incomplete model digest could not be removed.")
                }
                if (temporaryFile.exists() && !temporaryFile.delete()) {
                    error("An incomplete model download could not be removed.")
                }
                val connection = openSecureConnection()
                try {
                    val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
                    check(contentType == null || contentType in ALLOWED_MODEL_CONTENT_TYPES) {
                        "Model server returned an unexpected content type."
                    }
                    val totalBytes = connection.contentLengthLong.takeIf { it > 0L }
                    require(totalBytes == null || totalBytes <= MAX_MODEL_BYTES) {
                        "Model download exceeds the configured size limit."
                    }
                    var downloadedBytes = 0L
                    var lastProgressBytes = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    connection.inputStream.use { input ->
                        FileOutputStream(temporaryFile).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                downloadedBytes += count
                                require(downloadedBytes <= MAX_MODEL_BYTES) {
                                    "Model download exceeds the configured size limit."
                                }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                if (downloadedBytes - lastProgressBytes >= PROGRESS_INTERVAL_BYTES ||
                                    (totalBytes != null && downloadedBytes == totalBytes)
                                ) {
                                    onProgress(downloadedBytes, totalBytes)
                                    lastProgressBytes = downloadedBytes
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    check(downloadedBytes > 0L) { "Model download returned an empty file." }
                    if (totalBytes != null) {
                        check(downloadedBytes == totalBytes) {
                            "Model download size mismatch: expected $totalBytes bytes, received $downloadedBytes."
                        }
                    }
                    val sha256 = digest.digest().toHex()
                    check(sha256.equals(selectedModelSha256, ignoreCase = true)) {
                        "Downloaded model checksum does not match the pinned model for the selected runtime profile;" +
                            " refusing to install it."
                    }
                    FileOutputStream(temporaryDigestFile).use { output ->
                        output.write("$sha256  $selectedModelFileName\n".toByteArray(Charsets.UTF_8))
                        output.fd.sync()
                    }
                    // Only hold installLock during the brief atomic file swap so verifyInstalled()
                    // never observes a half-replaced (modelFile, digestFile) pair and never stalls
                    // behind a multi-minute network download.
                    locks.installLock.withLock {
                        invalidateHashStamp()
                        moveAtomically(temporaryFile, modelFile)
                        moveAtomically(temporaryDigestFile, digestFile)
                        writeHashStampBestEffortLocked(sha256)
                    }
                    DownloadedEmbeddingModel(
                        file = modelFile,
                        sizeBytes = downloadedBytes,
                        sha256 = sha256,
                        isQualcommSm8650Optimized = sha256.equals(QUALCOMM_SM8650_MODEL_SHA256, ignoreCase = true),
                    )
                } catch (error: Exception) {
                    temporaryFile.delete()
                    temporaryDigestFile.delete()
                    throw error
                } finally {
                    connection.disconnect()
                    temporaryFile.delete()
                    temporaryDigestFile.delete()
                }
            } finally {
                locks.transferLock.unlock()
            }
        }

    /** Imports a user-selected .litertlm bundle without requiring a public model download URL. */
    suspend fun importModel(
        sourceName: String,
        input: InputStream,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): DownloadedEmbeddingModel =
        withContext(Dispatchers.IO) {
            locks.transferLock.lock()
            try {
                require(
                    sourceName.endsWith(".litertlm", ignoreCase = true) &&
                        (
                            sourceName.contains("embeddinggemma", ignoreCase = true) ||
                                sourceName.contains("embedding-gemma", ignoreCase = true)
                        ),
                ) {
                    "Select an EmbeddingGemma 2 .litertlm model file; its filename must identify EmbeddingGemma."
                }
                check(modelDirectory.isDirectory || modelDirectory.mkdirs()) {
                    "Model directory could not be created."
                }
                val temporaryFile = File(modelDirectory, "$selectedModelFileName.import")
                val temporaryDigestFile = File(modelDirectory, "$selectedModelFileName.sha256.tmp")
                if (temporaryFile.exists() && !temporaryFile.delete()) {
                    error("An incomplete model import could not be removed.")
                }
                if (temporaryDigestFile.exists() && !temporaryDigestFile.delete()) {
                    error("An incomplete model digest could not be removed.")
                }
                try {
                    var importedBytes = 0L
                    var lastProgressBytes = 0L
                    val digest = MessageDigest.getInstance("SHA-256")
                    input.use { source ->
                        FileOutputStream(temporaryFile).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = source.read(buffer)
                                if (count < 0) break
                                importedBytes += count
                                require(importedBytes <= MAX_MODEL_BYTES) {
                                    "Selected model exceeds the configured size limit."
                                }
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                                if (importedBytes - lastProgressBytes >= PROGRESS_INTERVAL_BYTES) {
                                    onProgress(importedBytes, null)
                                    lastProgressBytes = importedBytes
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    check(importedBytes > 0L) { "Selected model file is empty." }
                    val sha256 = digest.digest().toHex()
                    val isQualcommModel = sha256.equals(QUALCOMM_SM8650_MODEL_SHA256, ignoreCase = true)
                    if (!preferQualcommSm8650Model && !allowCustomModel) {
                        require(sha256.equals(PORTABLE_MODEL_SHA256, ignoreCase = true)) {
                            "The selected model does not match the published EmbeddingGemma 2 checksum. " +
                                "Enable custom-model import only if you trust this file."
                        }
                    }
                    require(isQualcommModel == preferQualcommSm8650Model) {
                        if (preferQualcommSm8650Model) {
                            "The selected runtime profile requires the published Qualcomm SM8650 model bundle."
                        } else {
                            "The Qualcomm SM8650-specific model requires a verified NPU runtime profile; use the" +
                                " portable model for CPU/GPU testing."
                        }
                    }
                    FileOutputStream(temporaryDigestFile).use { output ->
                        output.write("$sha256  $selectedModelFileName\n".toByteArray(Charsets.UTF_8))
                        output.fd.sync()
                    }
                    locks.installLock.withLock {
                        invalidateHashStamp()
                        moveAtomically(temporaryFile, modelFile)
                        moveAtomically(temporaryDigestFile, digestFile)
                        writeHashStampBestEffortLocked(sha256)
                    }
                    DownloadedEmbeddingModel(
                        file = modelFile,
                        sizeBytes = importedBytes,
                        sha256 = sha256,
                        isQualcommSm8650Optimized = sha256.equals(QUALCOMM_SM8650_MODEL_SHA256, ignoreCase = true),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw error
                } finally {
                    temporaryFile.delete()
                    temporaryDigestFile.delete()
                }
            } finally {
                runCatching { input.close() }
                locks.transferLock.unlock()
            }
        }

    suspend fun verifyInstalled(): DownloadedEmbeddingModel? =
        withContext(Dispatchers.IO) {
            try {
                val snapshot =
                    locks.installLock.withLock {
                        val size = modelFile.length()
                        val sizeInvalid =
                            !modelFile.isFile ||
                                !digestFile.isFile ||
                                size < 1L ||
                                size > MAX_MODEL_BYTES
                        if (sizeInvalid) return@withLock null
                        val expected = digestFile.readText(Charsets.UTF_8).trim().substringBefore(' ').trim()
                        if (!expected.matches(SHA256_HEX_REGEX)) return@withLock null
                        val canonicalPath = modelFile.canonicalPath
                        val lastModified = modelFile.lastModified()
                        val stamped = readValidHashStamp(canonicalPath, size, lastModified, expected)
                        InstalledSnapshot(canonicalPath, size, lastModified, expected, stamped)
                    } ?: return@withContext null

                val actual =
                    snapshot.stampedDigest ?: computeFullSha256AndStamp(snapshot)
                if (!actual.equals(snapshot.expectedDigest, ignoreCase = true)) return@withContext null
                val isQualcommModel = actual.equals(QUALCOMM_SM8650_MODEL_SHA256, ignoreCase = true)
                if (isQualcommModel != preferQualcommSm8650Model) return@withContext null
                DownloadedEmbeddingModel(
                    file = modelFile,
                    sizeBytes = snapshot.sizeBytes,
                    sha256 = actual,
                    isQualcommSm8650Optimized = actual.equals(QUALCOMM_SM8650_MODEL_SHA256, ignoreCase = true),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

    private data class InstalledSnapshot(
        val canonicalPath: String,
        val sizeBytes: Long,
        val lastModified: Long,
        val expectedDigest: String,
        val stampedDigest: String?,
    )

    private fun invalidateHashStamp() {
        val stamp = File(modelDirectory, "$selectedModelFileName.hashstamp")
        if (stamp.exists()) check(stamp.delete()) { "The previous model hash stamp could not be invalidated." }
    }

    @Suppress("ComplexCondition")
    private fun readValidHashStamp(
        canonicalPath: String,
        sizeBytes: Long,
        lastModified: Long,
        expectedDigest: String,
    ): String? {
        val stampFile = File(modelDirectory, "$selectedModelFileName.hashstamp")
        if (!stampFile.isFile) return null
        val lines = runCatching { stampFile.readText(Charsets.UTF_8).split('\n') }.getOrDefault(emptyList())
        return if (lines.size == 5 &&
            lines[0] == HASH_STAMP_VERSION &&
            lines[1] == canonicalPath &&
            lines[2] == sizeBytes.toString() &&
            lines[3] == lastModified.toString() &&
            lines[4].equals(expectedDigest, ignoreCase = true)
        ) {
            lines[4].lowercase(Locale.ROOT)
        } else {
            null
        }
    }

    /** Writes a fresh stamp for the installed modelFile while already holding installLock. */
    private fun writeHashStampBestEffortLocked(sha256: String) {
        runCatching {
            if (!modelFile.isFile) return@runCatching
            writeHashStampFileLocked(
                canonicalPath = modelFile.canonicalPath,
                sizeBytes = modelFile.length(),
                lastModified = modelFile.lastModified(),
                sha256 = sha256.lowercase(Locale.ROOT),
            )
        }
    }

    private fun writeHashStampFileLocked(
        canonicalPath: String,
        sizeBytes: Long,
        lastModified: Long,
        sha256: String,
    ) {
        val stampFile = File(modelDirectory, "$selectedModelFileName.hashstamp")
        val temporary = File.createTempFile("$selectedModelFileName.hashstamp.", ".tmp", modelDirectory)
        try {
            val payload = "$HASH_STAMP_VERSION\n$canonicalPath\n$sizeBytes\n$lastModified\n$sha256"
            FileOutputStream(temporary).use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveAtomically(temporary, stampFile)
        } finally {
            temporary.delete()
        }
    }

    /** Hashes outside installLock, then atomically writes a unique temp stamp if metadata is unchanged. */
    private suspend fun computeFullSha256AndStamp(snapshot: InstalledSnapshot): String {
        val digest = MessageDigest.getInstance("SHA-256")
        modelFile.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var chunks = 0
            while (true) {
                if ((chunks and 0x1F) == 0) {
                    currentCoroutineContext().ensureActive()
                }
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                chunks++
            }
        }
        val actual = digest.digest().toHex()
        if (actual.equals(snapshot.expectedDigest, ignoreCase = true)) {
            runCatching {
                locks.installLock.withLock {
                    if (modelFile.isFile &&
                        modelFile.length() == snapshot.sizeBytes &&
                        modelFile.lastModified() == snapshot.lastModified
                    ) {
                        writeHashStampFileLocked(
                            canonicalPath = snapshot.canonicalPath,
                            sizeBytes = snapshot.sizeBytes,
                            lastModified = snapshot.lastModified,
                            sha256 = actual,
                        )
                    }
                }
            }
        }
        return actual
    }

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

    private fun openSecureConnection(): HttpURLConnection {
        var currentUrl = URL(selectedModelUrl)
        for (redirectCount in 0..MAX_REDIRECTS) {
            check(currentUrl.protocol.equals("https", ignoreCase = true)) {
                "Model download redirects must use HTTPS."
            }
            val connection =
                (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mistbell-Tavern-3.0")
                }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    check(!location.isNullOrBlank()) { "Model server returned a redirect without a location." }
                    val nextUrl = URL(currentUrl, location)
                    check(nextUrl.protocol.equals("https", ignoreCase = true)) {
                        "Model download redirected to a non-HTTPS URL."
                    }
                    check(redirectCount < MAX_REDIRECTS) { "Model download exceeded the redirect limit." }
                    currentUrl = nextUrl
                    continue
                }
                check(code == HttpURLConnection.HTTP_OK) { "Model download failed with HTTP $code." }
                check(connection.url.protocol.equals("https", ignoreCase = true)) {
                    "Model download did not remain on HTTPS."
                }
                return connection
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
        }
        error("Model download exceeded the redirect limit.")
    }

    private class DirectoryLocks {
        val transferLock = ReentrantLock()
        val installLock = ReentrantLock()
    }

    companion object {
        const val MODEL_FILE_NAME = "embeddinggemma-2-740m.litertlm"
        const val MODEL_DOWNLOAD_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/86b903a/embeddinggemma-2-740m.litertlm"
        const val PORTABLE_MODEL_SHA256 =
            "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c"
        const val QUALCOMM_SM8650_MODEL_FILE_NAME = "embeddinggemma-2-740m_Qualcomm_SM8650.litertlm"
        const val QUALCOMM_SM8650_MODEL_DOWNLOAD_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/ed3f5e1" +
                "/embeddinggemma-2-740m_Qualcomm_SM8650.litertlm"
        const val QUALCOMM_SM8650_MODEL_SHA256 =
            "3b8a18c6d043b8132c4eda45611296e1ae455ada82cda8b591ec0ca141e041c5"
        private val ALLOWED_MODEL_CONTENT_TYPES =
            setOf(
                "application/octet-stream",
                "application/x-litertlm",
                "application/vnd.google.litertlm",
            )
        private val SHA256_HEX_REGEX = Regex("[0-9a-fA-F]{64}")
        private const val HASH_STAMP_VERSION = "1"
        const val MAX_MODEL_BYTES = 2L * 1024L * 1024L * 1024L
        const val PROGRESS_INTERVAL_BYTES = 1024L * 1024L
        const val MAX_REDIRECTS = 5
        const val CONNECT_TIMEOUT_MS = 30_000
        const val READ_TIMEOUT_MS = 120_000

        private val directoryLocks = HashMap<String, DirectoryLocks>()

        private fun locksFor(directory: File): DirectoryLocks {
            val key = runCatching { directory.canonicalPath }.getOrElse { directory.absolutePath }
            return synchronized(directoryLocks) {
                directoryLocks.getOrPut(key) { DirectoryLocks() }
            }
        }

        /**
         * Reads a persisted SHA-256 stamp written by [EmbeddingGemma2ModelAssetManager] when the
         * file's canonical path, length, and lastModified still match. Guarded by the directory
         * installLock so it cannot observe a half-swapped model file.
         */
        @Suppress("ComplexCondition")
        internal fun readVerifiedHashStamp(modelFile: File): String? =
            runCatching {
                val parent = modelFile.parentFile ?: return@runCatching null
                val stampFile = File(parent, "${modelFile.name}.hashstamp")
                if (!stampFile.isFile) return@runCatching null
                locksFor(parent).installLock.withLock {
                    if (!modelFile.isFile || !stampFile.isFile) return@withLock null
                    val canonicalPath = modelFile.canonicalPath
                    val sizeBytes = modelFile.length()
                    val lastModified = modelFile.lastModified()
                    val lines = stampFile.readText(Charsets.UTF_8).split('\n')
                    if (lines.size == 5 &&
                        lines[0] == HASH_STAMP_VERSION &&
                        lines[1] == canonicalPath &&
                        lines[2] == sizeBytes.toString() &&
                        lines[3] == lastModified.toString() &&
                        lines[4].matches(SHA256_HEX_REGEX)
                    ) {
                        lines[4].lowercase(Locale.ROOT)
                    } else {
                        null
                    }
                }
            }.getOrNull()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
