@file:Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")

package com.mistbell.tavern.v3.feature.embedding

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Device-generated evidence. The packaged runtime manifest is never edited by this class. */
internal object NpuEvidenceStore {
    private data class FileHashCacheKey(val path: String, val size: Long, val lastModified: Long)

    // Validation is performed on Dispatchers.IO. Reuse hashes while file metadata is unchanged,
    // so repeated engine creation does not reread a half-gigabyte model and the APK.
    private val fileHashCache = linkedMapOf<FileHashCacheKey, String>()

    private const val CACHE_ENTRIES = 8

    private const val EXPECTED_MODEL_SHA256 =
        "3b8a18c6d043b8132c4eda45611296e1ae455ada82cda8b591ec0ca141e041c5"
    private val requiredMappings = listOf("libQnnHtp.so", "libQnnHtpV75Stub.so", "libcdsprpc.so")
    private val runtimeLibraries =
        listOf(
            "libLiteRtDispatch_Qualcomm.so",
            "libQnnSystem.so",
            "libQnnHtp.so",
            "libQnnHtpPrepare.so",
            "libQnnHtpV75Stub.so",
            "libQnnHtpV75Skel.so",
            "libQnnHtpV75CalculatorStub.so",
            "libcdsprpc.so",
        )

    data class WriteResult(
        val file: File,
        val status: String,
        val successes: Int,
        val apkSha256MatchesCurrent: Boolean,
    )

    fun write(
        context: Context,
        modelFile: File,
        outcomes: List<String>,
        mappedLibrariesObserved: Map<String, Boolean> = captureMappedLibraries(),
    ): WriteResult {
        val apkBefore = installedApkSetSha256(context)
        val modelHash = modelFile.sha256Cached(context)
        val mapsText = runCatching { File("/proc/self/maps").readText() }.getOrDefault("")
        // Use mappings sampled while a successful NPU engine was still alive. Sampling only
        // after the seven fresh engines have closed can lose transient QNN mappings and
        // incorrectly downgrade a successful matrix.
        val mappings =
            JSONObject().apply {
                requiredMappings.forEach { name -> put(name, mappedLibrariesObserved[name] == true) }
            }
        val libraryHashes = collectLibraryHashes(context, mapsText)
        val cases =
            JSONArray().apply {
                outcomes.forEach { outcome ->
                    val success = "; result=success;" in outcome
                    put(
                        JSONObject()
                            .put(
                                "inputChars",
                                Regex("""chars=(\d+)""").find(outcome)?.groupValues?.get(1)?.toIntOrNull() ?: JSONObject.NULL,
                            )
                            .put("result", if (success) "success" else "failed")
                            .put(
                                "dimensions",
                                Regex("""dimensions=(\d+)""").find(outcome)?.groupValues?.get(1)?.toIntOrNull() ?: JSONObject.NULL,
                            )
                            .put(
                                "elapsedMs",
                                Regex("""elapsedMs=(-?\d+)""").find(outcome)?.groupValues?.get(1)?.toLongOrNull() ?: JSONObject.NULL,
                            )
                            .put("detail", outcome.take(300)),
                    )
                }
            }
        val apkAfter = installedApkSetSha256(context)
        val apkMatches = apkBefore.isNotBlank() && apkBefore == apkAfter
        val successes = (0 until cases.length()).count { cases.optJSONObject(it)?.optString("result") == "success" }
        val status =
            if (
                NpuEvidenceStatusPolicy.shouldVerify(
                    modelHashMatches = modelHash == EXPECTED_MODEL_SHA256,
                    apkHashMatches = apkMatches,
                    cases = cases,
                    mappedLibraries = mappings,
                    requiredMappings = requiredMappings,
                )
            ) {
                "verified"
            } else {
                "packaged_not_device_verified"
            }

        val directory = File(context.filesDir, "npu-evidence")
        check(directory.isDirectory || directory.mkdirs()) { "NPU evidence directory could not be created." }
        val now = System.currentTimeMillis()
        val file = uniqueEvidenceFile(directory, now)
        val checksum = File(directory, file.name + ".sha256")
        val json =
            JSONObject()
                .put("schemaVersion", 1)
                .put("createdAtEpochMillis", now)
                .put("status", status)
                .put("evidenceLevel", if (status == "verified") "runtime_loaded" else "unverified")
                .put("hardwareExecutionVerified", false)
                .put("modelSha256", modelHash)
                .put("expectedModelSha256", EXPECTED_MODEL_SHA256)
                .put("apkSha256", apkAfter)
                .put("apkSha256Rechecked", apkAfter)
                .put("apkSha256MatchesCurrent", apkMatches)
                .put("buildFingerprint", Build.FINGERPRINT)
                .put("sdkInt", Build.VERSION.SDK_INT)
                .put("litertLmVersion", "0.18.0")
                .put("qairtVersion", readQairtVersion(context))
                .put("successes", successes)
                .put("caseCount", cases.length())
                .put("mappedLibraries", mappings)
                .put("runtimeLibrarySha256", libraryHashes)
                .put("cases", cases)
        writeAtomicEvidence(file, checksum, json)

        val currentApkHash = installedApkSetSha256(context)
        val apkStillMatches = apkAfter.isNotBlank() && apkAfter == currentApkHash
        val evidenceHashMatches =
            runCatching {
                checksum.readText(Charsets.UTF_8).trim().substringBefore(' ') == file.sha256()
            }.getOrDefault(false)
        if (status == "verified" && (!apkStillMatches || !evidenceHashMatches)) {
            json.put("status", "packaged_not_device_verified")
                .put("apkSha256MatchesCurrent", apkStillMatches)
            writeAtomicEvidence(file, checksum, json)
        }
        val finalStatus =
            runCatching {
                JSONObject(file.readText(Charsets.UTF_8)).optString("status", "packaged_not_device_verified")
            }.getOrDefault("packaged_not_device_verified")
        NpuEvidenceRetention.prune(directory)
        return WriteResult(file, finalStatus, successes, apkStillMatches)
    }

    fun captureMappedLibraries(): Map<String, Boolean> {
        val mapsText = runCatching { File("/proc/self/maps").readText() }.getOrDefault("")
        return requiredMappings.associateWith { name -> mapsText.lineSequence().any { it.contains(name) } }
    }

    fun hasValidEvidence(
        context: Context,
        modelFile: File,
    ): Boolean =
        runCatching {
            val directory = File(context.filesDir, "npu-evidence")
            val evidenceFiles =
                directory.listFiles { candidate ->
                    candidate.name.startsWith("npu-evidence-") && candidate.name.endsWith(".json")
                }.orEmpty().sortedByDescending(File::lastModified)
            if (evidenceFiles.isEmpty()) return@runCatching false
            val currentApkHash = installedApkSetSha256(context)
            val currentModelHash = modelFile.sha256Cached(context)
            evidenceFiles.any { file ->
                runCatching {
                    val sidecar = File(file.parentFile, file.name + ".sha256")
                    val expectedFileHash = sidecar.readText(Charsets.UTF_8).trim().substringBefore(' ')
                    if (expectedFileHash != file.sha256()) return@runCatching false
                    val json = JSONObject(file.readText(Charsets.UTF_8))
                    val mappings = json.optJSONObject("mappedLibraries") ?: return@runCatching false
                    val cases = json.optJSONArray("cases") ?: return@runCatching false
                    json.optString("status") == "verified" &&
                        json.optString("evidenceLevel") == "runtime_loaded" &&
                        !json.optBoolean("hardwareExecutionVerified", true) &&
                        json.optString("apkSha256") == currentApkHash &&
                        json.optString("apkSha256Rechecked") == currentApkHash &&
                        json.optString("modelSha256") == currentModelHash &&
                        currentModelHash == EXPECTED_MODEL_SHA256 &&
                        json.optInt("sdkInt", -1) == Build.VERSION.SDK_INT &&
                        json.optString("buildFingerprint") == Build.FINGERPRINT &&
                        json.optString("litertLmVersion") == "0.18.0" &&
                        NpuEvidenceStatusPolicy.shouldVerify(true, true, cases, mappings, requiredMappings)
                }.getOrDefault(false)
            }
        }.getOrDefault(false)

    /**
     * Hashes the base APK alone for single-APK installs (preserving backward compatibility with
     * existing evidence files) and binds base + all split APKs for App Bundle installs so native
     * runtime split updates always invalidate stale evidence.
     */
    private fun installedApkSetSha256(context: Context): String {
        val baseApk = File(context.applicationInfo.sourceDir)
        val splits =
            context.applicationInfo.splitSourceDirs
                .orEmpty()
                .filter(String::isNotBlank)
                .map(::File)
                .filter(File::isFile)
                .distinctBy { file -> runCatching { file.canonicalPath }.getOrElse { file.absolutePath } }
                .sortedBy { it.name }
        if (splits.isEmpty()) {
            return baseApk.sha256Cached(context)
        }
        val manifest =
            buildString {
                append("splits:v1\n")
                append("base=").append(baseApk.sha256Cached(context)).append('\n')
                splits.forEach { split ->
                    append(split.name).append('=').append(split.sha256Cached(context)).append('\n')
                }
            }
        return MessageDigest.getInstance("SHA-256")
            .digest(manifest.toByteArray(Charsets.UTF_8))
            .toHex()
    }

    private fun uniqueEvidenceFile(
        directory: File,
        epochMillis: Long,
    ): File {
        val primary = File(directory, "npu-evidence-$epochMillis.json")
        if (!primary.exists()) return primary
        var suffix = 1
        while (true) {
            val candidate = File(directory, "npu-evidence-$epochMillis-$suffix.json")
            if (!candidate.exists()) return candidate
            suffix++
        }
    }

    private fun writeAtomicEvidence(
        file: File,
        checksum: File,
        json: JSONObject,
    ) {
        val parent = requireNotNull(file.parentFile)
        val temp = File.createTempFile(file.name + ".", ".tmp", parent)
        val tempChecksum = File.createTempFile(file.name + ".sha256.", ".tmp", parent)
        try {
            val payloadBytes = json.toString(2).toByteArray(Charsets.UTF_8)
            FileOutputStream(temp).use { output ->
                output.write(payloadBytes)
                output.fd.sync()
            }
            val checksumBytes = (temp.sha256() + "  " + file.name + "\n").toByteArray(Charsets.UTF_8)
            FileOutputStream(tempChecksum).use { output ->
                output.write(checksumBytes)
                output.fd.sync()
            }
            moveAtomically(tempChecksum, checksum)
            moveAtomically(temp, file)
        } finally {
            temp.delete()
            tempChecksum.delete()
        }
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

    private fun collectLibraryHashes(
        context: Context,
        mapsText: String,
    ): JSONObject {
        val mappedFiles =
            mapsText.lineSequence().mapNotNull { line ->
                Regex("""\s(/\S+)$""").find(line)?.groupValues?.getOrNull(1)
                    ?.removeSuffix(" (deleted)")?.let(::File)
            }.toList()
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val resolved = LinkedHashMap<String, String?>(runtimeLibraries.size)
        val unresolved = mutableListOf<String>()
        for (name in runtimeLibraries) {
            val mapped = mappedFiles.firstOrNull { it.name == name && it.isFile && it.canRead() }
            val native = File(nativeDir, name).takeIf { it.isFile && it.canRead() }
            val hash =
                mapped?.sha256OrEmpty()?.takeIf(String::isNotBlank)
                    ?: native?.sha256OrEmpty()?.takeIf(String::isNotBlank)
            resolved[name] = hash
            if (hash == null) unresolved += name
        }
        if (unresolved.isNotEmpty()) {
            val apks =
                buildList {
                    add(File(context.applicationInfo.sourceDir))
                    context.applicationInfo.splitSourceDirs.orEmpty().forEach { add(File(it)) }
                }
            for (apk in apks) {
                if (unresolved.isEmpty()) break
                if (!apk.isFile) continue
                runCatching {
                    ZipFile(apk).use { zip ->
                        val iterator = unresolved.iterator()
                        while (iterator.hasNext()) {
                            val name = iterator.next()
                            val entry =
                                zip.getEntry("lib/arm64-v8a/$name")
                                    ?: zip.getEntry("assets/native-runtime/hexagon-v75/$name")
                                    ?: continue
                            val digest = MessageDigest.getInstance("SHA-256")
                            zip.getInputStream(entry).use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    digest.update(buffer, 0, count)
                                }
                            }
                            resolved[name] = digest.digest().toHex()
                            iterator.remove()
                        }
                    }
                }
            }
        }
        return JSONObject().apply {
            runtimeLibraries.forEach { name -> put(name, resolved[name] ?: JSONObject.NULL) }
        }
    }

    private fun readQairtVersion(context: Context): String =
        runCatching {
            context.assets.open("native-runtime/qualcomm-sm8650.properties").bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val split = line.indexOf('=')
                    if (split > 0) line.substring(0, split).trim() to line.substring(split + 1).trim() else null
                }.toMap()["qairt_version"] ?: "unknown"
            }
        }.getOrDefault("unknown")

    private fun File.sha256OrEmpty(): String = runCatching { sha256() }.getOrDefault("")

    /**
     * Hashing a model or APK can take seconds; it must not run while holding the cache monitor,
     * or every other engine creation blocks behind it. Concurrent misses may hash the same file
     * twice, which is bounded and cheaper than serializing all evidence validation.
     */
    private fun File.sha256Cached(context: Context): String {
        val key = FileHashCacheKey(canonicalPath, length(), lastModified())
        synchronized(fileHashCache) {
            fileHashCache[key]?.let { return it }
        }

        val prefs = context.getSharedPreferences("mistbell-npu-file-hash-cache", Context.MODE_PRIVATE)
        val appVersion =
            runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toString() else info.versionCode.toString()
            }.getOrDefault("unknown")
        val cacheKey =
            MessageDigest.getInstance("SHA-256").digest(canonicalPath.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val stamp =
            listOf("1", appVersion, canonicalPath, length().toString(), lastModified().toString())
                .joinToString("|")
        val saved = prefs.getString(cacheKey, null)?.split("|")
        val persisted =
            saved
                ?.takeIf { it.size == 6 && it.take(5).joinToString("|") == stamp }
                ?.get(5)
                ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

        // Reuse the verified .hashstamp written by EmbeddingGemma2ModelAssetManager on download/import
        // so a fresh 563 MB model bundle is never re-read from flash just to verify NPU evidence.
        val digest =
            persisted
                ?: EmbeddingGemma2ModelAssetManager.readVerifiedHashStamp(this)
                ?: sha256()
        synchronized(fileHashCache) {
            fileHashCache.keys.filter { it.path == key.path }.forEach(fileHashCache::remove)
            fileHashCache[key] = digest
            while (fileHashCache.size > CACHE_ENTRIES) fileHashCache.remove(fileHashCache.keys.first())
        }
        if (persisted == null) prefs.edit().putString(cacheKey, "$stamp|$digest").apply()
        return digest
    }

    private fun File.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(this).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

internal object NpuEvidenceRetention {
    const val DEFAULT_KEEP_COUNT = 5

    fun prune(
        directory: File,
        keepCount: Int = DEFAULT_KEEP_COUNT,
    ) {
        require(keepCount >= 1) { "At least one NPU evidence file must be retained." }
        val evidenceFiles =
            directory.listFiles { candidate ->
                candidate.isFile && candidate.name.startsWith("npu-evidence-") &&
                    candidate.name.endsWith(".json")
            }.orEmpty()
        val retained =
            evidenceFiles
                .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                .take(keepCount)
                .toSet()
        evidenceFiles.filterNot(retained::contains).forEach { file ->
            runCatching { File(file.parentFile, file.name + ".sha256").delete() }
            runCatching { file.delete() }
        }
        directory.listFiles { candidate ->
            candidate.isFile && candidate.name.startsWith("npu-evidence-") && candidate.name.endsWith(".tmp")
        }.orEmpty().forEach { file -> runCatching { file.delete() } }
    }
}

internal object NpuEvidenceStatusPolicy {
    private val expectedInputLengths = listOf(1, 32, 74, 128, 256, 512, 1024)

    fun shouldVerify(
        modelHashMatches: Boolean,
        apkHashMatches: Boolean,
        cases: JSONArray,
        mappedLibraries: JSONObject,
        requiredMappings: List<String>,
    ): Boolean {
        if (!modelHashMatches || !apkHashMatches || cases.length() != expectedInputLengths.size) return false
        val actualInputLengths =
            (0 until cases.length()).map { index ->
                cases.optJSONObject(index)?.optInt("inputChars", -1) ?: -1
            }
        if (actualInputLengths != expectedInputLengths) return false
        val allSucceeded =
            (0 until cases.length()).all { index ->
                val case = cases.optJSONObject(index)
                case != null && case.optString("result") == "success" && case.optInt("dimensions", -1) == 768
            }
        return allSucceeded && requiredMappings.all { mappedLibraries.optBoolean(it, false) }
    }
}
