@file:Suppress(
    "MagicNumber",
    "TooGenericExceptionCaught",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "LongMethod",
    "TooManyFunctions",
    "LargeClass",
)

package com.mistbell.tavern.v3.feature.era.duel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.mistbell.tavern.v3.feature.era.EraCardImageSource
import com.mistbell.tavern.v3.feature.era.ui.EraResourcePak
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/** 舞台立绘命中结果（带来源标记，避免 DUEL/FACE 缓存串图）。 */
internal data class OcgStageArtHit(
    val bitmap: Bitmap,
    val sourceTag: String,
)

/** 卡图超分与缓存诊断快照（供决斗设置抽屉展示）。 */
internal data class DuelArtLoaderStats(
    val cachedMb: Int,
    val maxMb: Int,
    val upscaledCount: Int,
    val cacheHits: Int,
    val cacheMisses: Int,
)

/**
 * eraOCG2 旗舰级全量递归 O(1) 识图 + 双阶立绘超分引擎（针对红米 K70 Pro 2K OLED 深度优化）：
 * 1. 一次性递归索引 `RESOURCES` 全目录 + `hd_portraits` 高清立绘 + ZIP / PAK 哈希索引，0ms 查表；
 * 2. 动态 96MB LRU 缓存（旗舰机型）+ 并发同名卡解码去重（In-Flight Coalescing）；
 * 3. 低清卡图/头像 IO 线程自动 2× Catmull-Rom 边缘自适应超分，高分辨率图原样直解交 GPU AGSL CAS 实时提锐；
 * 4. 跨分辨率平滑占位（`peekBestCachedCardArt`），点卡放大/切页 0 闪白；
 * 5. 精准拦截 GDI 缓冲槽号（1000_TARGET / 2000_DUEL / 6000_FIELDCARD），彻底杜绝串图。
 */
internal object EraDuelCardArtLoader {
    const val BOARD_ART_MAX_DIM = 768
    const val INSPECT_ART_MAX_DIM = 1280
    const val AVATAR_MAX_DIM = 384
    const val THUMB_ART_MAX_DIM = 192

    @Volatile
    private var superResFlag: Boolean = true

    /** 实时立绘/卡图 CPU 2× 超分开关（与 GPU AGSL 超分联动）。 */
    val superResEnabled: Boolean
        get() = superResFlag

    private val cacheCapacityBytes: Int =
        run {
            val maxHeap = Runtime.getRuntime().maxMemory()
            val target = (maxHeap / 5L).coerceIn(48L * 1024L * 1024L, 96L * 1024L * 1024L)
            target.toInt()
        }

    private val bitmapCache =
        object : LruCache<String, Bitmap>(cacheCapacityBytes) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.byteCount
        }

    private val missCache = ConcurrentHashMap<String, Boolean>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val diskIndexCache = ConcurrentHashMap<String, DiskArtIndex>()
    private val zipIndexCache = ConcurrentHashMap<String, ZipArtIndex>()
    private val preloadSemaphore = Semaphore(permits = 4)
    private val indexLock = Any()
    private val zipLock = Any()

    private val statUpscaled = AtomicInteger(0)
    private val statHits = AtomicInteger(0)
    private val statMisses = AtomicInteger(0)

    private val IMAGE_EXTS = setOf("webp", "png", "jpg", "jpeg")

    private val DUEL_FILE_REGEX = Regex("""^0*(\d{1,7})_duel(?:_(\d+))?(?:[^0-9].*)?$""")
    private val FACE_FILE_REGEX = Regex("""^0*(\d{1,7})_face(?:_(\d+))?(?:[^0-9].*)?$""")
    private val BARE_ID_REGEX = Regex("""^0*(\d{1,7})$""")
    private val FALLBACK_PEEK_DIMS = intArrayOf(BOARD_ART_MAX_DIM, INSPECT_ART_MAX_DIM, 640, 512, 384, 256, THUMB_ART_MAX_DIM)

    @Suppress("LongParameterList")
    private class DiskArtIndex(
        val duelBase: Map<Int, File>,
        val duelAlt: Map<Long, File>,
        val faceBase: Map<Int, File>,
        val faceAlt: Map<Long, File>,
        val bareId: Map<Int, File>,
        val hdPortraitBase: Map<Int, File>,
        val masterFiles: List<Pair<String, File>>,
        val genericFace: File?,
    )

    @Suppress("LongParameterList")
    private class ZipArtIndex(
        val zip: ZipFile,
        val duelBase: Map<Int, String>,
        val duelAlt: Map<Long, String>,
        val faceBase: Map<Int, String>,
        val faceAlt: Map<Long, String>,
        val bareId: Map<Int, String>,
        val masterEntries: List<Pair<String, String>>,
        val genericFace: String?,
    )

    fun stats(): DuelArtLoaderStats =
        DuelArtLoaderStats(
            cachedMb = bitmapCache.size() / (1024 * 1024),
            maxMb = bitmapCache.maxSize() / (1024 * 1024),
            upscaledCount = statUpscaled.get(),
            cacheHits = statHits.get(),
            cacheMisses = statMisses.get(),
        )

    fun isSyntheticGdiSpriteName(src: String?): Boolean {
        val clean = src?.trim()?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
        if (clean.isEmpty()) return false
        if (clean.endsWith("_FIELDCARD", ignoreCase = true) ||
            clean.endsWith("_TARGET", ignoreCase = true) ||
            clean.endsWith("_WINDOW", ignoreCase = true)
        ) {
            return true
        }
        val m = Regex("""^(\d{4,5})_(DUEL|FACE)$""", RegexOption.IGNORE_CASE).matchEntire(clean) ?: return false
        val num = m.groupValues[1].toIntOrNull() ?: return false
        return num in 1000..1099 || num in 2000..2099 || num in 2500..2599 ||
            num in 3000..3099 || num in 6000..6099 || num in 9500..9599
    }

    fun clear() {
        bitmapCache.evictAll()
        missCache.clear()
        inFlight.values.forEach { if (!it.isCompleted) it.complete(null) }
        inFlight.clear()
        diskIndexCache.clear()
        statUpscaled.set(0)
        statHits.set(0)
        statMisses.set(0)
        synchronized(zipLock) {
            zipIndexCache.values.forEach { runCatching { it.zip.close() } }
            zipIndexCache.clear()
        }
    }

    /** 切换超分模式时仅刷新像素缓存，保留磁盘与 ZIP 路径索引实现毫秒级热切。 */
    fun setSuperResEnabled(enabled: Boolean) {
        if (superResFlag == enabled) return
        superResFlag = enabled
        bitmapCache.evictAll()
        missCache.clear()
    }

    @Suppress("NestedBlockDepth")
    fun hasOcgCharacterAsset(
        context: Context?,
        gameDir: String?,
        charaNo: Int,
    ): Boolean {
        if (charaNo <= 0) return false
        if (!gameDir.isNullOrBlank()) {
            val idx = getDiskIndex(gameDir)
            val diskHit =
                idx.hdPortraitBase.containsKey(charaNo) ||
                    idx.faceBase.containsKey(charaNo) ||
                    idx.duelBase.containsKey(charaNo) ||
                    idx.bareId.containsKey(charaNo)
            if (diskHit) return true
            if (EraResourcePak.hasPak(gameDir)) {
                val pakHit =
                    IMAGE_EXTS.any { EraResourcePak.findEntry(gameDir, "CHARA/" + charaNo + "_face." + it) != null } ||
                        IMAGE_EXTS.any { EraResourcePak.findEntry(gameDir, "DUEL/" + charaNo + "_duel." + it) != null }
                if (pakHit) return true
            }
        }
        getActiveZipIndex()?.let { z ->
            if (z.faceBase.containsKey(charaNo) ||
                z.duelBase.containsKey(charaNo) ||
                z.bareId.containsKey(charaNo)
            ) {
                return true
            }
        }
        return context != null && EraCardImageSource.treeUri(context) != null
    }

    suspend fun loadOcgStagePortrait(
        context: Context,
        gameDir: String?,
        charaNo: Int,
        altArt: Int = 0,
        maxDim: Int = 1024,
    ): Bitmap? {
        if (charaNo <= 0) return null
        val srFlag = if (superResEnabled) 1 else 0
        val cacheKey = "ocg_stage|$gameDir|$charaNo|$altArt|$maxDim|$srFlag"
        return loadCoalesced(cacheKey) {
            val raw =
                resolveCardBitmap(context, gameDir, charaNo, altArt, maxDim)
                    ?: resolveFaceBitmap(context, gameDir, charaNo, altArt, maxDim)
            maybeUpscaleBitmap(raw, minTargetDim = maxDim.coerceAtMost(768), sharpenAmount = 0.56f)
        }
    }

    /** 诊断用：直接看出命中的是 DUEL、HD 还是 FACE 文件。 */
    fun describeOcgStageAsset(
        gameDir: String?,
        charaNo: Int,
    ): String? {
        if (gameDir.isNullOrBlank() || charaNo <= 0) return null
        val idx = getDiskIndex(gameDir)
        idx.duelBase[charaNo]?.let { return "DUEL命中: " + it.name }
        idx.bareId[charaNo]?.let { return "DUEL裸号命中: " + it.name }
        idx.hdPortraitBase[charaNo]?.let { return "HD立绘命中: " + it.name }
        idx.faceBase[charaNo]?.let { return "仅FACE兜底: " + it.name }
        getActiveZipIndex()?.let { z ->
            z.duelBase[charaNo]?.let { return "ZIP-DUEL命中: " + it.substringAfterLast('/') }
            z.bareId[charaNo]?.let { return "ZIP裸号命中: " + it.substringAfterLast('/') }
            z.faceBase[charaNo]?.let { return "ZIP-FACE兜底: " + it.substringAfterLast('/') }
        }
        return "DUEL/CHARA 均未找到 #$charaNo"
    }

    /**
     * eraOCG 日常/同室舞台专用立绘：严格优先 DUEL/{id}_DUEL.*（磁盘→pak→ZIP→SAF），
     * 真的没有才回落 CHARA/{id}_FACE.*，低清图自动执行 2× 超分。
     */
    suspend fun loadOcgStagePortraitDuelFirst(
        context: Context,
        gameDir: String?,
        charaNo: Int,
        altArt: Int = 0,
        maxDim: Int = 1024,
    ): OcgStageArtHit? {
        if (charaNo <= 0) return null
        val srFlag = if (superResEnabled) 1 else 0
        val cacheKey = "ocg_duel_first_v4|$gameDir|$charaNo|$altArt|$maxDim|$srFlag"
        bitmapCache.get(cacheKey)?.let { bmp ->
            if (!bmp.isRecycled) {
                statHits.incrementAndGet()
                return OcgStageArtHit(bmp, "cached_duel_$charaNo")
            }
        }
        if (missCache.containsKey(cacheKey)) return null

        return withContext(Dispatchers.IO) {
            val rawHit =
                resolveDuelOnlyHit(context, gameDir, charaNo, altArt, maxDim)
                    ?: resolveFaceBitmap(context, gameDir, charaNo, altArt, maxDim)
                        ?.let { OcgStageArtHit(it, "face:${charaNo}_FACE") }

            if (rawHit != null && !rawHit.bitmap.isRecycled) {
                val finalBmp =
                    maybeUpscaleBitmap(
                        src = rawHit.bitmap,
                        minTargetDim = maxDim.coerceAtMost(768),
                        sharpenAmount = 0.56f,
                    ) ?: rawHit.bitmap
                bitmapCache.put(cacheKey, finalBmp)
                OcgStageArtHit(finalBmp, rawHit.sourceTag)
            } else {
                missCache[cacheKey] = true
                null
            }
        }
    }

    @Suppress("LongParameterList")
    private fun resolveDuelOnlyHit(
        context: Context,
        gameDir: String?,
        artId: Int,
        altArt: Int,
        maxDim: Int,
    ): OcgStageArtHit? {
        val altKey = artId.toLong() * 100L + altArt

        if (!gameDir.isNullOrBlank()) {
            val idx = getDiskIndex(gameDir)
            val diskDuel =
                (if (altArt >= 2) idx.duelAlt[altKey] else null)
                    ?: idx.duelBase[artId]
                    ?: idx.bareId[artId]
            if (diskDuel != null) {
                decodeBounded(diskDuel, maxDim)?.let {
                    return OcgStageArtHit(it, "duel:" + diskDuel.name + ":" + diskDuel.length())
                }
            }

            if (EraResourcePak.hasPak(gameDir)) {
                val pakDuel =
                    buildList {
                        if (altArt >= 2) {
                            IMAGE_EXTS.forEach { add("resources/DUEL/" + artId + "_duel_" + altArt + "." + it) }
                        }
                        IMAGE_EXTS.forEach { add("resources/DUEL/" + artId + "_duel." + it) }
                        IMAGE_EXTS.forEach { add("resources/DUEL/" + artId + "." + it) }
                    }
                EraResourcePak.loadBitmap(gameDir, pakDuel, maxDim)?.let {
                    return OcgStageArtHit(it, "pak_duel:${artId}_DUEL")
                }
            }
        }

        getActiveZipIndex()?.let { z ->
            val entry =
                (if (altArt >= 2) z.duelAlt[altKey] else null)
                    ?: z.duelBase[artId]
                    ?: z.bareId[artId]
            if (entry != null) {
                decodeZipEntry(z.zip, entry, maxDim)?.let {
                    return OcgStageArtHit(it, "zip_duel:" + entry.substringAfterLast('/'))
                }
            }
        }

        val safDuel =
            buildList {
                if (altArt >= 2) IMAGE_EXTS.forEach { add(artId.toString() + "_duel_" + altArt + "." + it) }
                IMAGE_EXTS.forEach { add(artId.toString() + "_duel." + it) }
                IMAGE_EXTS.forEach { add(artId.toString() + "." + it) }
            }
        for (name in safDuel) {
            EraCardImageSource.load(context, name, maxDim)?.let {
                return OcgStageArtHit(it, "saf_duel:$name")
            }
        }
        return null
    }

    /** 进游戏时后台预热磁盘/ZIP 索引，进决斗瞬间 0ms 查表。 */
    fun prewarmIndexAsync(gameDir: String?) {
        if (gameDir.isNullOrBlank()) return
        if (diskIndexCache.containsKey(gameDir)) return
        Thread {
            runCatching {
                getDiskIndex(gameDir)
                getActiveZipIndex()
            }
        }.start()
    }

    private fun cardCacheKey(
        gameDir: String?,
        artId: Int,
        altArt: Int,
        maxDim: Int,
    ): String {
        val srFlag = if (superResEnabled) 1 else 0
        return "card|$gameDir|$artId|$altArt|$maxDim|$srFlag"
    }

    private fun avatarSpecKey(
        charaNo: Int,
        avatarIndex: Int,
        customFace: Boolean,
        altArt: Int,
    ): String = "$charaNo|$avatarIndex|$customFace|$altArt"

    private fun avatarCacheKey(
        gameDir: String?,
        isSelf: Boolean,
        playerSpec: String,
        maxDim: Int,
    ): String {
        val srFlag = if (superResEnabled) 1 else 0
        return "avatar|$gameDir|$isSelf|$playerSpec|$maxDim|$srFlag"
    }

    /** 同步读取精确分辨率内存缓存：命中则首帧 0ms 直接渲染。 */
    fun peekCachedCardArt(
        gameDir: String?,
        artId: Int,
        altArt: Int = 0,
        maxDim: Int = BOARD_ART_MAX_DIM,
    ): Bitmap? {
        if (artId <= 0 || artId == 999990) return null
        val exact = bitmapCache.get(cardCacheKey(gameDir, artId, altArt, maxDim))?.takeIf { !it.isRecycled }
        if (exact != null) {
            statHits.incrementAndGet()
            return exact
        }
        return null
    }

    /**
     * 跨分辨率无缝占位查找：
     * 例如场上已缓存 `768px`，点卡放大详情需要 `1280px` 时先返回 `768px` 实现 0 闪白过渡，
     * 后台静默拉起 `1280px` 超清版后再无缝替换。
     */
    fun peekBestCachedCardArt(
        gameDir: String?,
        artId: Int,
        altArt: Int = 0,
        preferredMaxDim: Int = BOARD_ART_MAX_DIM,
    ): Bitmap? {
        if (artId <= 0 || artId == 999990) return null
        peekCachedCardArt(gameDir, artId, altArt, preferredMaxDim)?.let { return it }
        for (dim in FALLBACK_PEEK_DIMS) {
            if (dim == preferredMaxDim) continue
            bitmapCache.get(cardCacheKey(gameDir, artId, altArt, dim))
                ?.takeIf { !it.isRecycled }
                ?.let { return it }
        }
        return null
    }

    fun peekCachedAvatar(
        gameDir: String?,
        isSelf: Boolean,
        player: DuelPlayerSummary,
        maxDim: Int = AVATAR_MAX_DIM,
    ): Bitmap? =
        bitmapCache
            .get(
                avatarCacheKey(
                    gameDir = gameDir,
                    isSelf = isSelf,
                    playerSpec =
                        avatarSpecKey(
                            charaNo = player.charaNo,
                            avatarIndex = player.avatarIndex,
                            customFace = player.customFace,
                            altArt = player.altArt,
                        ),
                    maxDim = maxDim,
                ),
            )
            ?.takeIf { !it.isRecycled }

    /** 进入决斗时释放日常舞台大图缓存，为 2K 决斗卡面让出内存空间。 */
    fun evictStagePortraits() {
        val snap = bitmapCache.snapshot()
        snap.keys.forEach { key ->
            if (key.startsWith("ocg_duel_first_") || key.startsWith("ocg_stage|")) {
                bitmapCache.remove(key)
            }
        }
    }

    /**
     * 4 路并发限流预解码当前盘面卡图 + 双方头像（统一 `BOARD_ART_MAX_DIM = 768` + 自动超分），
     * 充分发挥骁龙 8 Gen 3 多核性能，进局首帧丝滑满画质。
     */
    suspend fun preloadSnapshotArts(
        context: Context,
        gameDir: String?,
        snapshot: EraDuelSnapshot,
    ) {
        evictStagePortraits()
        val jobs = ArrayList<Pair<Int, Int>>(28)
        snapshot.selfMonsters.forEach { if (!it.isEmpty && !it.hidden) jobs += it.artId to it.altArt }
        snapshot.oppMonsters.forEach { if (!it.isEmpty && !it.hidden) jobs += it.artId to it.altArt }
        snapshot.selfSpellTraps.forEach { if (!it.isEmpty && !it.hidden) jobs += it.artId to it.altArt }
        snapshot.oppSpellTraps.forEach { if (!it.isEmpty && !it.hidden) jobs += it.artId to it.altArt }
        snapshot.bottomCards.forEach { jobs += it.artId to it.altArt }

        withContext(Dispatchers.IO) {
            coroutineScope {
                val tasks =
                    jobs.distinct().map { (artId, alt) ->
                        async {
                            if (peekCachedCardArt(gameDir, artId, alt, maxDim = BOARD_ART_MAX_DIM) == null) {
                                preloadSemaphore.withPermit {
                                    loadCardArt(context, gameDir, artId, alt, maxDim = BOARD_ART_MAX_DIM)
                                }
                            }
                        }
                    } +
                        listOf(
                            async {
                                if (peekCachedAvatar(gameDir, true, snapshot.self, AVATAR_MAX_DIM) == null) {
                                    loadDuelistAvatar(
                                        context = context,
                                        gameDir = gameDir,
                                        isSelf = true,
                                        charaNo = snapshot.self.charaNo,
                                        avatarIndex = snapshot.self.avatarIndex,
                                        customFace = snapshot.self.customFace,
                                        altArt = snapshot.self.altArt,
                                        maxDim = AVATAR_MAX_DIM,
                                    )
                                }
                            },
                            async {
                                if (peekCachedAvatar(gameDir, false, snapshot.opponent, AVATAR_MAX_DIM) == null) {
                                    loadDuelistAvatar(
                                        context = context,
                                        gameDir = gameDir,
                                        isSelf = false,
                                        charaNo = snapshot.opponent.charaNo,
                                        avatarIndex = snapshot.opponent.avatarIndex,
                                        customFace = snapshot.opponent.customFace,
                                        altArt = snapshot.opponent.altArt,
                                        maxDim = AVATAR_MAX_DIM,
                                    )
                                }
                            },
                        )
                tasks.awaitAll()
            }
        }
    }

    suspend fun loadCardArt(
        context: Context,
        gameDir: String?,
        artId: Int,
        altArt: Int = 0,
        maxDim: Int = BOARD_ART_MAX_DIM,
    ): Bitmap? {
        if (artId <= 0 || artId == 999990) return null
        val cacheKey = cardCacheKey(gameDir, artId, altArt, maxDim)
        return loadCoalesced(cacheKey) {
            val raw = resolveCardBitmap(context, gameDir, artId, altArt, maxDim)
            maybeUpscaleBitmap(
                src = raw,
                minTargetDim = maxDim.coerceIn(480, 768),
                sharpenAmount = 0.56f,
            )
        }
    }

    @Suppress("LongParameterList")
    suspend fun loadDuelistAvatar(
        context: Context,
        gameDir: String?,
        isSelf: Boolean,
        charaNo: Int,
        avatarIndex: Int,
        customFace: Boolean,
        altArt: Int,
        maxDim: Int = AVATAR_MAX_DIM,
    ): Bitmap? {
        val cacheKey =
            avatarCacheKey(
                gameDir = gameDir,
                isSelf = isSelf,
                playerSpec = avatarSpecKey(charaNo, avatarIndex, customFace, altArt),
                maxDim = maxDim,
            )
        return loadCoalesced(cacheKey) {
            val raw = resolveAvatarBitmap(context, gameDir, isSelf, charaNo, avatarIndex, customFace, altArt, maxDim)
            maybeUpscaleBitmap(
                src = raw,
                minTargetDim = maxDim.coerceAtMost(512),
                sharpenAmount = 0.52f,
            )
        }
    }

    /** 并发请求合并去重 + 安全释放，彻底杜绝多张同名卡同时重复解码与超分。 */
    private suspend fun loadCoalesced(
        cacheKey: String,
        loader: () -> Bitmap?,
    ): Bitmap? {
        bitmapCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) {
                statHits.incrementAndGet()
                return cached
            }
        }
        if (missCache.containsKey(cacheKey)) return null

        val newDeferred = CompletableDeferred<Bitmap?>()
        val existing = inFlight.putIfAbsent(cacheKey, newDeferred)
        if (existing != null) {
            return existing.await()
        }

        return withContext(Dispatchers.IO) {
            var loaded: Bitmap? = null
            try {
                statMisses.incrementAndGet()
                loaded = loader()
                if (loaded != null && !loaded.isRecycled) {
                    bitmapCache.put(cacheKey, loaded)
                } else {
                    missCache[cacheKey] = true
                    loaded = null
                }
                newDeferred.complete(loaded)
                loaded
            } catch (t: Throwable) {
                if (!newDeferred.isCompleted) newDeferred.complete(null)
                throw t
            } finally {
                if (!newDeferred.isCompleted) newDeferred.complete(null)
                inFlight.remove(cacheKey, newDeferred)
            }
        }
    }

    private fun maybeUpscaleBitmap(
        src: Bitmap?,
        minTargetDim: Int,
        sharpenAmount: Float,
    ): Bitmap? {
        if (src == null || src.isRecycled) return null
        if (!superResEnabled) return src
        val enhanced =
            EraCardSuperResUpscaler.enhanceIfLowRes(
                src = src,
                minTargetDim = minTargetDim,
                sharpenAmount = sharpenAmount,
            )
        if (enhanced !== src) {
            statUpscaled.incrementAndGet()
            runCatching { src.recycle() }
        }
        return enhanced
    }

    private fun resolveCardBitmap(
        context: Context,
        gameDir: String?,
        artId: Int,
        altArt: Int,
        maxDim: Int,
    ): Bitmap? {
        val altKey = artId.toLong() * 100L + altArt

        if (!gameDir.isNullOrBlank()) {
            val idx = getDiskIndex(gameDir)
            val diskHit =
                (if (altArt >= 2) idx.duelAlt[altKey] else null)
                    ?: idx.duelBase[artId]
                    ?: idx.bareId[artId]
                    ?: idx.faceBase[artId]
            if (diskHit != null) {
                decodeBounded(diskHit, maxDim, rgb565 = false)?.let { return it }
            }

            if (EraResourcePak.hasPak(gameDir)) {
                val pakCandidates =
                    buildList {
                        if (altArt >= 2) {
                            IMAGE_EXTS.forEach { add("resources/DUEL/" + artId + "_duel_" + altArt + "." + it) }
                        }
                        IMAGE_EXTS.forEach { add("resources/DUEL/${artId}_duel.$it") }
                        IMAGE_EXTS.forEach { add("resources/DUEL/" + artId + "." + it) }
                        IMAGE_EXTS.forEach { add("resources/CHARA/" + artId + "_face." + it) }
                    }
                EraResourcePak.loadBitmap(gameDir, pakCandidates, maxDim)?.let { return it }
            }
        }

        getActiveZipIndex()?.let { z ->
            val entry =
                (if (altArt >= 2) z.duelAlt[altKey] else null)
                    ?: z.duelBase[artId]
                    ?: z.bareId[artId]
                    ?: z.faceBase[artId]
            if (entry != null) {
                decodeZipEntry(z.zip, entry, maxDim, rgb565 = false)?.let { return it }
            }
        }

        val safNames =
            buildList {
                if (altArt >= 2) IMAGE_EXTS.forEach { add(artId.toString() + "_duel_" + altArt + "." + it) }
                IMAGE_EXTS.forEach { add(artId.toString() + "_duel." + it) }
                IMAGE_EXTS.forEach { add(artId.toString() + "." + it) }
                IMAGE_EXTS.forEach { add(artId.toString() + "_face." + it) }
            }
        for (name in safNames) {
            EraCardImageSource.load(context, name, maxDim)?.let { return it }
        }
        return null
    }

    private fun resolveFaceBitmap(
        context: Context,
        gameDir: String?,
        charaNo: Int,
        altArt: Int,
        maxDim: Int,
    ): Bitmap? {
        val altNum =
            when {
                altArt >= 2 -> altArt
                altArt == 1 -> 2
                else -> 0
            }
        val altKey = charaNo.toLong() * 100L + altNum

        if (!gameDir.isNullOrBlank()) {
            val idx = getDiskIndex(gameDir)
            val hit = (if (altNum >= 2) idx.faceAlt[altKey] else null) ?: idx.faceBase[charaNo]
            if (hit != null) decodeBounded(hit, maxDim)?.let { return it }
        }
        getActiveZipIndex()?.let { z ->
            val entry = (if (altNum >= 2) z.faceAlt[altKey] else null) ?: z.faceBase[charaNo]
            if (entry != null) decodeZipEntry(z.zip, entry, maxDim)?.let { return it }
        }
        for (ext in IMAGE_EXTS) {
            EraCardImageSource.load(context, charaNo.toString() + "_face." + ext, maxDim)?.let { return it }
        }
        return null
    }

    @Suppress("LongParameterList", "NestedBlockDepth")
    private fun resolveAvatarBitmap(
        context: Context,
        gameDir: String?,
        isSelf: Boolean,
        charaNo: Int,
        avatarIndex: Int,
        customFace: Boolean,
        altArt: Int,
        maxDim: Int,
    ): Bitmap? {
        if (isSelf) {
            val prefix = if (customFace) "10_" else avatarIndex.toString() + "_"
            if (!gameDir.isNullOrBlank()) {
                val idx = getDiskIndex(gameDir)
                idx.masterFiles.firstOrNull { it.first.startsWith(prefix) }?.second?.let { f ->
                    decodeBounded(f, maxDim)?.let { return it }
                }
            }
            getActiveZipIndex()?.let { z ->
                z.masterEntries.firstOrNull { it.first.startsWith(prefix) }?.second?.let { e ->
                    decodeZipEntry(z.zip, e, maxDim)?.let { return it }
                }
            }
        } else if (charaNo > 0) {
            // 若已安装高清立绘包，优先用于决斗者 HUD 铭牌头像，在 2K 屏上锐利无比
            if (!gameDir.isNullOrBlank()) {
                getDiskIndex(gameDir).hdPortraitBase[charaNo]?.let { f ->
                    decodeBounded(f, maxDim)?.let { return it }
                }
            }
            resolveFaceBitmap(context, gameDir, charaNo, altArt, maxDim)?.let { return it }
            resolveCardBitmap(context, gameDir, charaNo, 0, maxDim)?.let { return it }
        }

        if (!gameDir.isNullOrBlank()) {
            getDiskIndex(gameDir).genericFace?.let { f -> decodeBounded(f, maxDim)?.let { return it } }
        }
        getActiveZipIndex()?.let { z ->
            z.genericFace?.let { e -> decodeZipEntry(z.zip, e, maxDim)?.let { return it } }
        }
        return null
    }

    /** 一次性全量递归索引游戏目录下的 RESOURCES 图像与 `hd_portraits/` 高清立绘，按卡号建立 O(1) 哈希表。 */
    @Suppress("NestedBlockDepth", "LoopWithTooManyJumpStatements")
    private fun getDiskIndex(gameDir: String): DiskArtIndex {
        diskIndexCache[gameDir]?.let { return it }
        synchronized(indexLock) {
            diskIndexCache[gameDir]?.let { return it }
            val duelBase = HashMap<Int, File>(8192)
            val duelAlt = HashMap<Long, File>(2048)
            val faceBase = HashMap<Int, File>(2048)
            val faceAlt = HashMap<Long, File>(512)
            val bareId = HashMap<Int, File>(2048)
            val hdPortraitBase = HashMap<Int, File>(512)
            val masterFiles = ArrayList<Pair<String, File>>(64)
            var genericFace: File? = null

            val root = File(gameDir)
            val resRoot =
                root.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("resources", ignoreCase = true) }
                    ?: root

            if (resRoot.isDirectory) {
                resRoot.walkTopDown()
                    .onEnter { dir ->
                        val low = dir.name.lowercase()
                        low != "erb" && low != "csv" && low != "sav" && low != "sound" &&
                            low != "font" && low != ".pak_cache"
                    }
                    .forEach { file ->
                        indexOneDiskFile(file, duelBase, duelAlt, faceBase, faceAlt, bareId, masterFiles) { f ->
                            genericFace = genericFace ?: f
                        }
                    }
            }

            // 同步索引 `hd_portraits/<id>/通常.*`（高分辨率角色头像优先通道）
            val hdRoot = File(root, "hd_portraits")
            if (hdRoot.isDirectory) {
                hdRoot.listFiles()?.forEach { sub ->
                    if (!sub.isDirectory) return@forEach
                    val id = sub.name.trim().toIntOrNull() ?: return@forEach
                    val best =
                        listOf("通常.png", "通常.webp", "default.png", "default.webp")
                            .map { File(sub, it) }
                            .firstOrNull { it.isFile }
                            ?: sub.listFiles()
                                ?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXTS }
                                ?.minByOrNull { it.name }
                    if (best != null) hdPortraitBase[id] = best
                }
            }

            val built =
                DiskArtIndex(
                    duelBase = duelBase,
                    duelAlt = duelAlt,
                    faceBase = faceBase,
                    faceAlt = faceAlt,
                    bareId = bareId,
                    hdPortraitBase = hdPortraitBase,
                    masterFiles = masterFiles,
                    genericFace = genericFace,
                )
            diskIndexCache[gameDir] = built
            return built
        }
    }

    @Suppress("LongParameterList", "LoopWithTooManyJumpStatements")
    private fun indexOneDiskFile(
        file: File,
        duelBase: MutableMap<Int, File>,
        duelAlt: MutableMap<Long, File>,
        faceBase: MutableMap<Int, File>,
        faceAlt: MutableMap<Long, File>,
        bareId: MutableMap<Int, File>,
        masterFiles: MutableList<Pair<String, File>>,
        onGenericFace: (File) -> Unit,
    ) {
        if (!file.isFile) return
        val ext = file.extension.lowercase()
        if (ext !in IMAGE_EXTS) return
        val leafLower = file.name.lowercase()
        val stemLower = file.nameWithoutExtension.lowercase()
        val parentPath = file.parentFile?.invariantSeparatorsPath?.lowercase().orEmpty()

        if (leafLower.startsWith("汎用顔グラ.")) {
            onGenericFace(file)
            return
        }
        if (parentPath.contains("/master")) {
            masterFiles += leafLower to file
            return
        }

        val duelMatch = DUEL_FILE_REGEX.matchEntire(stemLower)
        if (duelMatch != null) {
            val id = duelMatch.groupValues[1].toIntOrNull() ?: return
            val alt = duelMatch.groupValues[2].toIntOrNull() ?: 0
            if (alt >= 2) {
                duelAlt.putIfAbsent(id.toLong() * 100L + alt, file)
            } else {
                duelBase.putIfAbsent(id, file)
            }
            return
        }

        val faceMatch = FACE_FILE_REGEX.matchEntire(stemLower)
        if (faceMatch != null) {
            val id = faceMatch.groupValues[1].toIntOrNull() ?: return
            val alt = faceMatch.groupValues[2].toIntOrNull() ?: 0
            if (alt >= 2) {
                faceAlt.putIfAbsent(id.toLong() * 100L + alt, file)
            } else {
                faceBase.putIfAbsent(id, file)
            }
            return
        }

        val inArtFolder =
            parentPath.contains("/duel") || parentPath.contains("/card") || parentPath.contains("/chara")
        if (inArtFolder) {
            BARE_ID_REGEX.matchEntire(stemLower)?.let { m ->
                val id = m.groupValues[1].toIntOrNull() ?: return
                bareId.putIfAbsent(id, file)
            }
        }
    }

    @Suppress("NestedBlockDepth", "LoopWithTooManyJumpStatements")
    private fun getActiveZipIndex(): ZipArtIndex? {
        val path = EraSpriteStore.activeZipPath ?: return null
        zipIndexCache[path]?.let { return it }
        synchronized(zipLock) {
            zipIndexCache[path]?.let { return it }
            val file = File(path)
            if (!file.isFile) return null
            val zf =
                runCatching { ZipFile(file, Charset.forName("MS932")) }
                    .recoverCatching { ZipFile(file, Charsets.UTF_8) }
                    .getOrNull() ?: return null

            val duelBase = HashMap<Int, String>(8192)
            val duelAlt = HashMap<Long, String>(2048)
            val faceBase = HashMap<Int, String>(2048)
            val faceAlt = HashMap<Long, String>(512)
            val bareId = HashMap<Int, String>(2048)
            val masterEntries = ArrayList<Pair<String, String>>(64)
            var genericFace: String? = null

            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val raw = e.name
                val norm = raw.replace('\\', '/').lowercase()
                val ext = norm.substringAfterLast('.', "")
                if (ext !in IMAGE_EXTS) continue
                val leaf = norm.substringAfterLast('/')
                val stem = leaf.substringBeforeLast('.')

                if (leaf.startsWith("汎用顔グラ.")) {
                    genericFace = genericFace ?: raw
                    continue
                }
                if (norm.contains("/master/")) {
                    masterEntries += leaf to raw
                    continue
                }

                val duelMatch = DUEL_FILE_REGEX.matchEntire(stem)
                if (duelMatch != null) {
                    val id = duelMatch.groupValues[1].toIntOrNull()
                    val alt = duelMatch.groupValues[2].toIntOrNull() ?: 0
                    if (id != null) {
                        if (alt >= 2) {
                            duelAlt.putIfAbsent(id.toLong() * 100L + alt, raw)
                        } else {
                            duelBase.putIfAbsent(id, raw)
                        }
                    }
                    continue
                }

                val faceMatch = FACE_FILE_REGEX.matchEntire(stem)
                if (faceMatch != null) {
                    val id = faceMatch.groupValues[1].toIntOrNull()
                    val alt = faceMatch.groupValues[2].toIntOrNull() ?: 0
                    if (id != null) {
                        if (alt >= 2) {
                            faceAlt.putIfAbsent(id.toLong() * 100L + alt, raw)
                        } else {
                            faceBase.putIfAbsent(id, raw)
                        }
                    }
                    continue
                }

                val inArtFolder =
                    norm.contains("/duel/") || norm.contains("/card/") || norm.contains("/chara/")
                if (inArtFolder) {
                    BARE_ID_REGEX.matchEntire(stem)?.let { m ->
                        val id = m.groupValues[1].toIntOrNull()
                        if (id != null) bareId.putIfAbsent(id, raw)
                    }
                }
            }
            val built = ZipArtIndex(zf, duelBase, duelAlt, faceBase, faceAlt, bareId, masterEntries, genericFace)
            zipIndexCache[path] = built
            return built
        }
    }

    private fun decodeZipEntry(
        zip: ZipFile,
        entryName: String,
        maxDim: Int,
        rgb565: Boolean = false,
    ): Bitmap? =
        synchronized(zipLock) {
            runCatching {
                val entry = zip.getEntry(entryName) ?: return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) {
                    sample *= 2
                }
                zip.getInputStream(entry).use {
                    BitmapFactory.decodeStream(
                        it,
                        null,
                        BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inScaled = false
                            inPreferredConfig =
                                if (rgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
                        },
                    )
                }
            }.getOrNull()
        }

    private fun decodeBounded(
        file: File,
        maxDim: Int,
        rgb565: Boolean = false,
    ): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inScaled = false
                    inPreferredConfig =
                        if (rgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull()
    }
}

@Composable
internal fun rememberDuelCardBitmap(
    gameDir: String?,
    artId: Int,
    altArt: Int = 0,
    maxDim: Int = EraDuelCardArtLoader.BOARD_ART_MAX_DIM,
    superResEpoch: Int = 0,
): State<Bitmap?> {
    val context = LocalContext.current
    val state =
        remember(gameDir, artId, altArt, maxDim, superResEpoch) {
            mutableStateOf(
                EraDuelCardArtLoader.peekBestCachedCardArt(gameDir, artId, altArt, maxDim),
            )
        }
    LaunchedEffect(gameDir, artId, altArt, maxDim, superResEpoch) {
        if (artId <= 0 || artId == 999990) {
            state.value = null
            return@LaunchedEffect
        }
        val exact = EraDuelCardArtLoader.peekCachedCardArt(gameDir, artId, altArt, maxDim)
        if (exact != null) {
            state.value = exact
        } else {
            EraDuelCardArtLoader.loadCardArt(context, gameDir, artId, altArt, maxDim)?.let { loaded ->
                state.value = loaded
            }
        }
    }
    return state
}

@Composable
internal fun rememberDuelAvatarBitmap(
    gameDir: String?,
    player: DuelPlayerSummary,
    isSelf: Boolean,
    superResEpoch: Int = 0,
): State<Bitmap?> {
    val context = LocalContext.current
    val state =
        remember(
            gameDir,
            isSelf,
            player.charaNo,
            player.avatarIndex,
            player.customFace,
            player.altArt,
            superResEpoch,
        ) {
            mutableStateOf(
                EraDuelCardArtLoader.peekCachedAvatar(
                    gameDir = gameDir,
                    isSelf = isSelf,
                    player = player,
                    maxDim = EraDuelCardArtLoader.AVATAR_MAX_DIM,
                ),
            )
        }
    LaunchedEffect(
        gameDir,
        isSelf,
        player.charaNo,
        player.avatarIndex,
        player.customFace,
        player.altArt,
        superResEpoch,
    ) {
        val cur = state.value
        if (cur == null || cur.isRecycled) {
            state.value =
                EraDuelCardArtLoader.loadDuelistAvatar(
                    context = context,
                    gameDir = gameDir,
                    isSelf = isSelf,
                    charaNo = player.charaNo,
                    avatarIndex = player.avatarIndex,
                    customFace = player.customFace,
                    altArt = player.altArt,
                    maxDim = EraDuelCardArtLoader.AVATAR_MAX_DIM,
                )
        }
    }
    return state
}
