package com.mistbell.tavern.v3.feature.era

import android.content.Context
import android.net.Uri
import com.mistbell.tavern.v3.BuildConfig
import java.io.File

class EraGameRepository(context: Context) {
    private val appContext = context.applicationContext
    private val gamesRoot = File(appContext.filesDir, GAMES_DIRECTORY)
    private val mergedZipRoot = File(appContext.filesDir, MERGED_ZIP_DIRECTORY)
    private val installer = EraGameZipInstaller(gamesRoot)
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun current(): EraGameInstall? = currentFromZip() ?: currentFromDirectory()

    /** 已导入的游戏库（多游戏共存） */
    fun games(): List<EraGameInstall> {
        val raw = preferences.getString(KEY_GAMES_LIST, null) ?: return emptyList()
        return runCatching {
            val array = org.json.JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val o = array.getJSONObject(i)
                val path = o.optString("path")
                val file = File(path)
                if (!file.isFile) return@mapNotNull null
                EraGameInstall(
                    name = o.optString("name", file.nameWithoutExtension),
                    directory = file.parentFile ?: file,
                    importedAtEpochMillis = o.optLong("importedAt"),
                    fileCount = o.optInt("fileCount"),
                    zipPath = file,
                )
            }
        }.getOrDefault(emptyList())
    }

    /** 切换当前使用的游戏（不动文件，只改激活指针） */
    fun activate(install: EraGameInstall) {
        val zipPath = install.zipPath?.absolutePath
        preferences.edit()
            .apply {
                if (zipPath != null) {
                    putString(KEY_ZIP_PATH, zipPath)
                    remove(KEY_DIRECTORY_NAME)
                } else {
                    // 非 merged 导入是解压目录：按目录名激活，不能把 zip 置空
                    remove(KEY_ZIP_PATH)
                    putString(KEY_DIRECTORY_NAME, install.directory.name)
                }
            }
            .putString(KEY_DISPLAY_NAME, install.name)
            .putLong(KEY_IMPORTED_AT, install.importedAtEpochMillis)
            .putInt(KEY_FILE_COUNT, install.fileCount)
            .apply()
    }

    /** 彻底删除已导入的游戏（含 ZIP、运行时解压目录、旧存档、补丁缓存与记录）。 */
    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    fun delete(install: EraGameInstall) {
        val targetZipPath = install.zipPath?.absolutePath
        val candidates = linkedSetOf<String>()
        candidates += sanitizeHostDirName(install.name)
        install.zipPath?.let { z ->
            candidates += sanitizeHostDirName(z.name)
            candidates += sanitizeHostDirName(z.nameWithoutExtension)
        }

        // 1. 删除保存的 ZIP 副本或旧模式解压目录
        if (install.zipPath != null) {
            runCatching { install.zipPath.delete() }
        } else if (install.directory.startsWith(gamesRoot)) {
            runCatching { install.directory.deleteRecursively() }
        }

        // 2. 彻底删除 EraHost 运行时解压目录（files/games/<sanitized>，连同旧 sav/ 与 save*.sav）
        val hostGamesDir = File(appContext.filesDir, HOST_GAMES_DIRECTORY)
        val deletedHostDirs = hashSetOf<String>()
        if (hostGamesDir.isDirectory) {
            for (cand in candidates) {
                val dir = File(hostGamesDir, cand)
                if (dir.exists()) {
                    deletedHostDirs += dir.absolutePath
                    runCatching { dir.deleteRecursively() }
                }
            }
        }

        // 3. 清理补丁缓存目录里的该游戏缓存 ZIP
        val patchedDir = File(appContext.cacheDir, PATCHED_ZIP_CACHE_DIRECTORY)
        if (patchedDir.isDirectory) {
            val baseStem = install.zipPath?.nameWithoutExtension ?: install.name
            patchedDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("${baseStem}_") || candidates.any { f.name.startsWith("${it}_") }) {
                    runCatching { f.delete() }
                }
            }
        }

        // 4. 若 EraHost 宿主偏好指向被删目录，一并清空避免命中旧目录复用
        val hostPrefs = appContext.getSharedPreferences(HOST_PREFS_NAME, Context.MODE_PRIVATE)
        val hostLastDir = hostPrefs.getString(HOST_KEY_LAST_GAME, null)
        val hostLastName = hostPrefs.getString(HOST_KEY_LAST_NAME, null)
        if (hostLastDir in deletedHostDirs || hostLastName in candidates) {
            hostPrefs.edit()
                .remove(HOST_KEY_LAST_GAME)
                .remove(HOST_KEY_LAST_NAME)
                .remove(HOST_KEY_LAST_VERSION)
                .apply()
        }

        // 5. 从游戏库移除，并切换激活指针到剩余首个游戏或置空
        val remaining =
            games().filterNot { g ->
                (targetZipPath != null && g.zipPath?.absolutePath == targetZipPath) ||
                    (targetZipPath == null && g.name == install.name)
            }
        saveLibrary(remaining)

        val currentZipPath = preferences.getString(KEY_ZIP_PATH, null)
        val currentDirName = preferences.getString(KEY_DIRECTORY_NAME, null)
        val deletedActive =
            (targetZipPath != null && currentZipPath == targetZipPath) ||
                (targetZipPath == null && currentDirName == install.directory.name)
        if (deletedActive) {
            val next = remaining.firstOrNull()
            if (next != null) {
                activate(next)
            } else {
                preferences.edit()
                    .remove(KEY_ZIP_PATH)
                    .remove(KEY_DIRECTORY_NAME)
                    .remove(KEY_DISPLAY_NAME)
                    .remove(KEY_IMPORTED_AT)
                    .remove(KEY_FILE_COUNT)
                    .apply()
            }
        }
        EraGameProfileDetector.clearCache()
    }

    private fun saveLibrary(list: List<EraGameInstall>) {
        val array = org.json.JSONArray()
        list.forEach { g ->
            array.put(
                org.json.JSONObject()
                    .put("name", g.name)
                    .put("path", g.zipPath?.absolutePath)
                    .put("importedAt", g.importedAtEpochMillis)
                    .put("fileCount", g.fileCount),
            )
        }
        preferences.edit().putString(KEY_GAMES_LIST, array.toString()).apply()
    }

    private fun appendToLibrary(install: EraGameInstall) {
        val list = games().filterNot { it.zipPath?.absolutePath == install.zipPath?.absolutePath }.toMutableList()
        list += install
        saveLibrary(list)
    }

    private fun currentFromZip(): EraGameInstall? {
        val zipPath = preferences.getString(KEY_ZIP_PATH, null)?.let(::File)
        return if (zipPath != null && zipPath.isFile) {
            EraGameInstall(
                name = preferences.getString(KEY_DISPLAY_NAME, null) ?: zipPath.name,
                directory = zipPath.parentFile ?: zipPath,
                importedAtEpochMillis = preferences.getLong(KEY_IMPORTED_AT, 0L),
                fileCount = preferences.getInt(KEY_FILE_COUNT, 0),
                zipPath = zipPath,
            )
        } else {
            null
        }
    }

    private fun currentFromDirectory(): EraGameInstall? {
        val directoryName = preferences.getString(KEY_DIRECTORY_NAME, null) ?: return null
        val directory = File(gamesRoot, directoryName)
        return if (directory.isDirectory) {
            EraGameInstall(
                name = preferences.getString(KEY_DISPLAY_NAME, null) ?: directoryName,
                directory = directory,
                importedAtEpochMillis = preferences.getLong(KEY_IMPORTED_AT, 0L),
                fileCount = preferences.getInt(KEY_FILE_COUNT, 0),
            )
        } else {
            null
        }
    }

    fun importZip(
        uri: Uri,
        displayName: String,
    ): EraGameInstall {
        if (BuildConfig.ERA_MERGED) return importZipForMerged(uri, displayName)
        val stagingZip = File.createTempFile("era-import-", ".zip", appContext.cacheDir)
        try {
            val input =
                appContext.contentResolver.openInputStream(uri)
                    ?: error("无法读取所选 ZIP 文件")
            input.use { source ->
                stagingZip.outputStream().buffered().use { destination ->
                    source.copyTo(destination)
                }
            }
            val install = installer.install(stagingZip, displayName)
            preferences.edit()
                .remove(KEY_ZIP_PATH)
                .putString(KEY_DIRECTORY_NAME, install.directory.name)
                .putString(KEY_DISPLAY_NAME, install.name)
                .putLong(KEY_IMPORTED_AT, install.importedAtEpochMillis)
                .putInt(KEY_FILE_COUNT, install.fileCount)
                .apply()
            return install
        } finally {
            stagingZip.delete()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun importZipForMerged(
        uri: Uri,
        displayName: String,
    ): EraGameInstall {
        val safeName =
            displayName
                .replace(Regex("[^0-9A-Za-z\\u4e00-\\u9fa5._-]"), "_")
                .take(MAX_NAME_LENGTH)
                .ifBlank { "era" }
        mergedZipRoot.mkdirs()
        val zip = File(mergedZipRoot, "$safeName.zip")
        val temp = File(mergedZipRoot, "$safeName.zip.part")
        try {
            val input = appContext.contentResolver.openInputStream(uri) ?: error("无法读取所选 ZIP 文件")
            input.use { source -> temp.outputStream().buffered().use { source.copyTo(it) } }
            if (zip.exists()) zip.delete()
            if (!temp.renameTo(zip)) error("无法保存 ZIP 副本")
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
        val entryCount = runCatching { java.util.zip.ZipFile(zip).use { it.size() } }.getOrDefault(0)
        val importedAt = System.currentTimeMillis()
        // 清掉旧两包模式解出来的副本与缓存里的老副本，避免双份占用空间
        runCatching { File(appContext.filesDir, GAMES_DIRECTORY).deleteRecursively() }
        runCatching { File(appContext.cacheDir, "era-src").deleteRecursively() }
        preferences.edit()
            .putString(KEY_ZIP_PATH, zip.absolutePath)
            .remove(KEY_DIRECTORY_NAME)
            .putString(KEY_DISPLAY_NAME, displayName)
            .putLong(KEY_IMPORTED_AT, importedAt)
            .putInt(KEY_FILE_COUNT, entryCount)
            .apply()
        val install =
            EraGameInstall(
                name = displayName,
                directory = mergedZipRoot,
                importedAtEpochMillis = importedAt,
                fileCount = entryCount,
                zipPath = zip,
            )
        appendToLibrary(install)
        return install
    }

    private companion object {
        const val GAMES_DIRECTORY = "era/games"
        const val HOST_GAMES_DIRECTORY = "games"
        const val MERGED_ZIP_DIRECTORY = "era-src"
        const val PATCHED_ZIP_CACHE_DIRECTORY = "era-patched-zips"
        const val PREFERENCES_NAME = "mistbell-era"
        const val HOST_PREFS_NAME = "mistbell-era-host"
        const val HOST_KEY_LAST_GAME = "last_game_dir"
        const val HOST_KEY_LAST_NAME = "last_game_name"
        const val HOST_KEY_LAST_VERSION = "last_game_version"
        const val HOST_MAX_DIR_NAME = 64
        const val KEY_DIRECTORY_NAME = "game_directory"
        const val KEY_DISPLAY_NAME = "game_display_name"
        const val KEY_IMPORTED_AT = "game_imported_at"
        const val KEY_FILE_COUNT = "game_file_count"
        const val KEY_ZIP_PATH = "game_zip_path"
        const val KEY_GAMES_LIST = "games_list"
        const val MAX_NAME_LENGTH = 48
    }
}

private const val HOST_MAX_DIR_NAME_LEN = 64

private fun sanitizeHostDirName(raw: String): String {
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        if (ch.isLetterOrDigit() || ch == '-' || ch == '_') {
            sb.append(ch)
        } else if (ch == ' ' || ch == '.') {
            sb.append('_')
        }
    }
    val cleaned = sb.toString().trim('_').ifEmpty { "era" }
    return if (cleaned.length > HOST_MAX_DIR_NAME_LEN) cleaned.substring(0, HOST_MAX_DIR_NAME_LEN) else cleaned
}
