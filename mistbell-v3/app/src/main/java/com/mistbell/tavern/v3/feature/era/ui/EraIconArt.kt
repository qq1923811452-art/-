@file:Suppress(
    "LongMethod",
    "FunctionNaming",
    "MagicNumber",
    "TooManyFunctions",
    "LongParameterList",
    "ReturnCount",
    "CyclomaticComplexMethod",
    "TooGenericExceptionCaught",
)

package com.mistbell.tavern.v3.feature.era.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mistbell.tavern.v3.feature.era.combat.model.GearSlotCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Era 通用 23 项功能图标键，与 `resources/ui/<key>.png` 文件名一一对应。 */
internal enum class EraIconKey(
    val key: String,
    val defaultAccent: Color,
) {
    SHOP("shop", StigmaPalette.StigmaGold),
    LOADOUT("loadout", StigmaPalette.StarlightHighlight),
    COMBAT("combat", StigmaPalette.Crimson),
    DUMMY("dummy", StigmaPalette.CyanGlow),
    ACHIEVEMENT("achievement", StigmaPalette.StigmaGoldBright),
    REST("rest", StigmaPalette.Emerald),
    GROWTH("growth", StigmaPalette.Emerald),
    OUTFIT("outfit", StigmaPalette.RoseAccent),
    CHAT("chat", StigmaPalette.StarlightHighlight),
    MAP("map", StigmaPalette.StigmaGold),
    SUMMON("summon", StigmaPalette.HonkaiViolet),
    LOG("log", StigmaPalette.TextSecondary),
    BACKGROUND("background", StigmaPalette.CyanGlow),
    GALLERY("gallery", StigmaPalette.StigmaGoldBright),
    AUTO("auto", StigmaPalette.CyanGlow),
    CHARA("chara", StigmaPalette.StigmaGoldBright),
    SETTINGS("settings", StigmaPalette.StarlightHighlight),
    INPUT("input", StigmaPalette.StigmaGold),
    TAB_INTERACT("tab_interact", Color(0xFFE6C882)),
    TAB_INTIMATE("tab_intimate", Color(0xFFF78EC8)),
    TAB_LIFE("tab_life", Color(0xFF5CE5BE)),
    TAB_UTILITY("tab_utility", Color(0xFFC9BEFF)),
    TAB_MAGIC("tab_magic", Color(0xFF82EBFF)),
    ;

    companion object {
        fun fromKey(raw: String?): EraIconKey? = entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) }
    }
}

/** 装备稀有度视觉分层：灰白 / 蓝 / 紫 / 金 / 7星与超限金红渐变。 */
internal enum class EraRarityTier {
    COMMON,
    BLUE,
    PURPLE,
    GOLD,
    MYTHIC,
}

/** 稀有度外框与高光配色封装（对齐星铁 5 阶晶曜底座梯度）。 */
internal data class EraRarityVisual(
    val tier: EraRarityTier,
    val primary: Color,
    val secondary: Color,
    val badgeBg: Color,
    val borderBrush: Brush,
    val pedestalBrush: Brush,
    val glowColor: Color,
    val starCount: Int,
)

private const val MAX_ICON_DIM_PX = 256
private const val ICON_CACHE_MAX_BYTES = 8 * 1024 * 1024
private const val MAX_MISSING_CACHE_ENTRIES = 1024

private val ICON_IVORY = Color(0xFFF7F3EB)
private val COMMON_PRIMARY = Color(0xFFD8D3E4)
private val COMMON_SECONDARY = Color(0xFF8E88A3)
private val BLUE_PRIMARY = Color(0xFF82D8FF)
private val BLUE_SECONDARY = Color(0xFF3E84F2)
private val PURPLE_PRIMARY = Color(0xFFC694FF)
private val PURPLE_SECONDARY = Color(0xFF7252F2)
private val GOLD_PRIMARY = Color(0xFFFFEAB5)
private val GOLD_SECONDARY = Color(0xFFE4BE6B)
private val MYTHIC_GOLD = Color(0xFFFFE599)
private val MYTHIC_ROSE = Color(0xFFFF7597)
private val MYTHIC_CRIMSON = Color(0xFFE8386B)

private val MYTHIC_RARITY_TOKENS = listOf("超限", "7", "七", "UR", "神话", "神示", "EX", "SP", "极")
private val GOLD_RARITY_TOKENS = listOf("6", "六", "SSR", "传说", "金")
private val PURPLE_RARITY_TOKENS = listOf("5", "五", "SR", "史诗", "紫")
private val BLUE_RARITY_TOKENS = listOf("4", "四", "精良", "蓝")
private val UNSAFE_PATH_TOKENS = listOf("..", "/", "\\")

/** 解析稀有度字符串为视觉层级。 */
internal fun parseRarityTier(rarity: String?): EraRarityTier {
    val clean = rarity?.trim()?.uppercase().orEmpty()
    if (clean.isEmpty()) return EraRarityTier.COMMON
    return when {
        MYTHIC_RARITY_TOKENS.any { clean.contains(it) } -> EraRarityTier.MYTHIC
        GOLD_RARITY_TOKENS.any { clean.contains(it) } -> EraRarityTier.GOLD
        PURPLE_RARITY_TOKENS.any { clean.contains(it) } -> EraRarityTier.PURPLE
        BLUE_RARITY_TOKENS.any { clean.contains(it) } -> EraRarityTier.BLUE
        else -> EraRarityTier.COMMON
    }
}

/** 按稀有度返回外圈渐变描边、星耀底座渐变与光晕配色。 */
internal fun rarityVisualFor(rarity: String?): EraRarityVisual =
    when (val tier = parseRarityTier(rarity)) {
        EraRarityTier.MYTHIC ->
            EraRarityVisual(
                tier = tier,
                primary = MYTHIC_GOLD,
                secondary = MYTHIC_CRIMSON,
                badgeBg = Color(0xCC451228),
                borderBrush = Brush.linearGradient(listOf(MYTHIC_GOLD, MYTHIC_ROSE, MYTHIC_CRIMSON)),
                pedestalBrush =
                    Brush.verticalGradient(
                        listOf(Color(0xD93E142A), Color(0xE05E1E39), Color(0xE88F384C)),
                    ),
                glowColor = MYTHIC_ROSE,
                starCount = 7,
            )
        EraRarityTier.GOLD ->
            EraRarityVisual(
                tier = tier,
                primary = GOLD_PRIMARY,
                secondary = GOLD_SECONDARY,
                badgeBg = Color(0xCC3A280F),
                borderBrush = Brush.linearGradient(listOf(GOLD_PRIMARY, GOLD_SECONDARY)),
                pedestalBrush =
                    Brush.verticalGradient(
                        listOf(Color(0xD9332412), Color(0xE0593F1B), Color(0xE88F672D)),
                    ),
                glowColor = GOLD_SECONDARY,
                starCount = 6,
            )
        EraRarityTier.PURPLE ->
            EraRarityVisual(
                tier = tier,
                primary = PURPLE_PRIMARY,
                secondary = PURPLE_SECONDARY,
                badgeBg = Color(0xCC27164A),
                borderBrush = Brush.linearGradient(listOf(PURPLE_PRIMARY, PURPLE_SECONDARY)),
                pedestalBrush =
                    Brush.verticalGradient(
                        listOf(Color(0xD9221740), Color(0xE03E2670), Color(0xE86342A6)),
                    ),
                glowColor = PURPLE_SECONDARY,
                starCount = 5,
            )
        EraRarityTier.BLUE ->
            EraRarityVisual(
                tier = tier,
                primary = BLUE_PRIMARY,
                secondary = BLUE_SECONDARY,
                badgeBg = Color(0xCC122642),
                borderBrush = Brush.linearGradient(listOf(BLUE_PRIMARY, BLUE_SECONDARY)),
                pedestalBrush =
                    Brush.verticalGradient(
                        listOf(Color(0xD9142540), Color(0xE01F416B), Color(0xE834679E)),
                    ),
                glowColor = BLUE_SECONDARY,
                starCount = 4,
            )
        EraRarityTier.COMMON ->
            EraRarityVisual(
                tier = tier,
                primary = COMMON_PRIMARY,
                secondary = COMMON_SECONDARY,
                badgeBg = Color(0xCC1F1D33),
                borderBrush = Brush.linearGradient(listOf(COMMON_PRIMARY, COMMON_SECONDARY)),
                pedestalBrush =
                    Brush.verticalGradient(
                        listOf(Color(0xD91B1A2E), Color(0xE0262440), Color(0xE83A3759)),
                    ),
                glowColor = COMMON_SECONDARY,
                starCount = 3,
            )
    }

/**
 * 图标位图限量解码与 LruCache 缓存器：
 * 覆盖顺序：先 `<gameDir>/resources/ui/<key>.png`，再 `<gameDir>/resources/icons/<world>/<id>.png`。
 */
internal object EraIconBitmapCache {
    private val cache =
        object : LruCache<String, Bitmap>(ICON_CACHE_MAX_BYTES) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.byteCount
        }

    private val missingKeys = ConcurrentHashMap.newKeySet<String>()

    fun invalidate() {
        cache.evictAll()
        missingKeys.clear()
    }

    fun peek(
        gameDir: String?,
        uiKey: String?,
        world: String?,
        itemId: String?,
    ): Bitmap? {
        val k = cacheKey(gameDir, uiKey, world, itemId) ?: return null
        return cache.get(k)?.takeIf { !it.isRecycled }
    }

    fun loadSync(
        gameDir: String?,
        uiKey: String?,
        world: String?,
        itemId: String?,
    ): Bitmap? {
        val key = cacheKey(gameDir, uiKey, world, itemId) ?: return null
        cache.get(key)?.let { if (!it.isRecycled) return it }
        if (key in missingKeys) return null

        val file = resolveIconFile(gameDir, uiKey, world, itemId)
        if (file == null) {
            if (missingKeys.size > MAX_MISSING_CACHE_ENTRIES) missingKeys.clear()
            missingKeys.add(key)
            return null
        }
        val decoded = decodeIconBounded(file)
        if (decoded != null) {
            cache.put(key, decoded)
            return decoded
        }
        return null
    }

    private fun cacheKey(
        gameDir: String?,
        uiKey: String?,
        world: String?,
        itemId: String?,
    ): String? {
        if (gameDir.isNullOrBlank()) return null
        val u = uiKey?.trim().orEmpty()
        val w = world?.trim().orEmpty()
        val id = itemId?.trim().orEmpty()
        if (u.isEmpty() && id.isEmpty()) return null
        return "$gameDir|$u|$w|$id"
    }

    private fun resolveIconFile(
        gameDir: String?,
        uiKey: String?,
        world: String?,
        itemId: String?,
    ): File? {
        if (gameDir.isNullOrBlank()) return null
        val root = File(gameDir)
        if (!root.isDirectory) return null
        val cleanUi = sanitizeSegment(uiKey)
        if (cleanUi != null) {
            val uiFile = File(root, "resources/ui/$cleanUi.png")
            if (uiFile.isFile) return uiFile
        }
        val cleanId = sanitizeSegment(itemId)
        if (cleanId != null) {
            if (cleanUi == null) {
                val uiById = File(root, "resources/ui/$cleanId.png")
                if (uiById.isFile) return uiById
            }
            val cleanWorld = sanitizeSegment(world)
            if (cleanWorld != null) {
                val worldFile = File(root, "resources/icons/$cleanWorld/$cleanId.png")
                if (worldFile.isFile) return worldFile
            }
        }
        return null
    }

    private fun sanitizeSegment(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty() || UNSAFE_PATH_TOKENS.any { clean.contains(it) }) {
            return null
        }
        return clean
    }

    private fun decodeIconBounded(file: File): Bitmap? =
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return@runCatching null
            var sample = 1
            while (srcW / sample > MAX_ICON_DIM_PX || srcH / sample > MAX_ICON_DIM_PX) {
                sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            )
        }.getOrNull()
}

@Composable
private fun rememberIconBitmap(
    gameDir: String?,
    uiKey: String?,
    world: String?,
    itemId: String?,
): Bitmap? {
    val cached = EraIconBitmapCache.peek(gameDir, uiKey, world, itemId)
    val bmp by
        produceState(initialValue = cached, gameDir, uiKey, world, itemId) {
            if (value == null || value?.isRecycled == true) {
                value =
                    withContext(Dispatchers.IO) {
                        EraIconBitmapCache.loadSync(gameDir, uiKey, world, itemId)
                    }
            }
        }
    return bmp?.takeIf { !it.isRecycled }
}

/**
 * Era 功能图标组件：优先展示外部 PNG，缺失时以星铁风格「暖象牙银 + 香槟金晶面」矢量精雕绘制。
 */
@Composable
internal fun EraFuncIcon(
    iconKey: EraIconKey,
    gameDir: String?,
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    accent: Color = iconKey.defaultAccent,
    showFrame: Boolean = true,
    contentDescription: String? = null,
) {
    val bitmap = rememberIconBitmap(gameDir = gameDir, uiKey = iconKey.key, world = null, itemId = null)
    val cornerRadius = (size.value * 0.26f).coerceIn(6f, 14f).dp
    val shape = RoundedCornerShape(cornerRadius)
    val semMod =
        if (contentDescription != null) {
            Modifier.semantics { this.contentDescription = contentDescription }
        } else {
            Modifier
        }

    Box(
        modifier = modifier.size(size).then(semMod),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            val frameMod =
                if (showFrame) {
                    Modifier
                        .fillMaxSize()
                        .clip(shape)
                        .background(StigmaPalette.SurfaceCard)
                        .border(0.8.dp, StigmaBrushes.HairlineBorder, shape)
                        .padding(2.dp)
                } else {
                    Modifier.fillMaxSize().clip(shape)
                }
            Box(modifier = frameMod, contentAlignment = Alignment.Center) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.Medium,
                    modifier = Modifier.fillMaxSize().clip(shape),
                )
            }
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (showFrame) {
                    drawAnimeIconBackdrop(
                        borderBrush = StigmaBrushes.HairlineBorder,
                        glowColor = accent,
                    )
                }
                drawFuncSymbol(iconKey = iconKey, accent = accent)
                if (showFrame) {
                    drawGlassSpecularOverlay()
                }
            }
        }
    }
}

/**
 * Era 装备图标组件：按类别绘制代码兜底图标，按稀有度绘制外圈边框，支持 PNG 覆盖。
 */
@Composable
internal fun EraGearIcon(
    category: GearSlotCategory,
    rarity: String?,
    gameDir: String?,
    modifier: Modifier = Modifier,
    itemId: String? = null,
    world: String? = null,
    uiKey: String? = null,
    size: Dp = 40.dp,
    dimmed: Boolean = false,
    contentDescription: String? = null,
) {
    val bitmap = rememberIconBitmap(gameDir = gameDir, uiKey = uiKey, world = world, itemId = itemId)
    val rarityVisual = rarityVisualFor(rarity)
    val cornerRadius = (size.value * 0.24f).coerceIn(7f, 14f).dp
    val shape = RoundedCornerShape(cornerRadius)
    val borderWidth = if (rarityVisual.tier == EraRarityTier.MYTHIC) 1.25.dp else 0.9.dp
    val semMod =
        if (contentDescription != null) {
            Modifier.semantics { this.contentDescription = contentDescription }
        } else {
            Modifier
        }

    Box(
        modifier = modifier.size(size).then(semMod),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .clip(shape)
                        .background(rarityVisual.pedestalBrush)
                        .border(borderWidth, rarityVisual.borderBrush, shape)
                        .padding(2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.Medium,
                    alpha = if (dimmed) 0.45f else 1f,
                    modifier = Modifier.fillMaxSize().clip(shape),
                )
            }
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val effectiveGlow =
                    if (dimmed) rarityVisual.glowColor.copy(alpha = 0.20f) else rarityVisual.glowColor
                drawAnimeIconBackdrop(
                    borderBrush = rarityVisual.borderBrush,
                    glowColor = effectiveGlow,
                    pedestalBrush = rarityVisual.pedestalBrush,
                    strokeScale = if (rarityVisual.tier == EraRarityTier.MYTHIC) 1.25f else 0.95f,
                )
                val symbolPrimary =
                    if (dimmed) rarityVisual.primary.copy(alpha = 0.45f) else rarityVisual.primary
                val symbolSecondary =
                    if (dimmed) rarityVisual.secondary.copy(alpha = 0.35f) else rarityVisual.secondary
                drawGearCategorySymbol(
                    category = category,
                    primary = symbolPrimary,
                    secondary = symbolSecondary,
                )
                drawGlassSpecularOverlay(alphaScale = if (dimmed) 0.45f else 1f)
            }
        }
    }
}

/** 根据通用中文/英文关键词推断装备槽位类别。 */
internal fun inferGearCategoryFromText(text: String): GearSlotCategory {
    val clean = text.trim().lowercase()
    return when {
        listOf("服装", "衣服", "防具", "护甲", "战衣", "礼装", "裙", "甲", "outfit", "armor").any {
            clean.contains(it)
        } -> GearSlotCategory.OUTFIT
        listOf("星灵", "主轴", "star").any { clean.contains(it) } -> GearSlotCategory.STAR_SPIRIT
        listOf("徽章", "圣痕", "纹章", "印记", "饰品", "badge", "stigma").any {
            clean.contains(it)
        } -> GearSlotCategory.BADGE
        listOf("使魔", "宠物", "伙伴", "人偶", "妖精", "familiar", "pet").any {
            clean.contains(it)
        } -> GearSlotCategory.FAMILIAR
        else -> GearSlotCategory.WEAPON
    }
}

/** 从文本标签中提取稀有度标记（如 7星 / 超限 / SSR / 5★）。 */
internal fun inferRarityFromText(text: String): String? {
    val regex =
        Regex(
            """(超限|[1-7]\s*[星★]|UR|SSR|SR|EX|SP|神话|传说|史诗|精良)""",
            RegexOption.IGNORE_CASE,
        )
    return regex.find(text)?.groupValues?.getOrNull(1)?.replace(" ", "")
}

/** 绘制星铁风通透晶曜图标底板、中心柔光与细棱描边。 */
private fun DrawScope.drawAnimeIconBackdrop(
    borderBrush: Brush,
    glowColor: Color,
    pedestalBrush: Brush? = null,
    strokeScale: Float = 1f,
) {
    val w = size.width
    val h = size.height
    val corner = CornerRadius(w * 0.24f, h * 0.24f)
    val pad = (w * 0.03f).coerceAtLeast(1f)
    val innerSize = Size(w - pad * 2f, h - pad * 2f)

    drawRoundRect(
        brush =
            pedestalBrush ?: Brush.verticalGradient(
                colors = listOf(Color(0xD91E1C36), Color(0xE6121124), Color(0xF00B0B17)),
            ),
        topLeft = Offset(pad, pad),
        size = innerSize,
        cornerRadius = corner,
    )

    drawRoundRect(
        brush =
            Brush.radialGradient(
                colors = listOf(glowColor.copy(alpha = 0.22f), Color.Transparent),
                center = Offset(w * 0.5f, h * 0.45f),
                radius = w * 0.54f,
            ),
        topLeft = Offset(pad, pad),
        size = innerSize,
        cornerRadius = corner,
    )

    val borderWidth = (w * 0.035f * strokeScale).coerceIn(1.0f, 3.0f)
    drawRoundRect(
        brush = borderBrush,
        topLeft = Offset(pad, pad),
        size = innerSize,
        cornerRadius = corner,
        style = Stroke(width = borderWidth),
    )
}

/** 绘制顶部柔和玻璃高光折射弧。 */
private fun DrawScope.drawGlassSpecularOverlay(alphaScale: Float = 1f) {
    val w = size.width
    val h = size.height
    val sheen =
        Path().apply {
            moveTo(w * 0.14f, h * 0.15f)
            quadraticTo(w * 0.50f, h * 0.06f, w * 0.86f, h * 0.15f)
            lineTo(w * 0.80f, h * 0.30f)
            quadraticTo(w * 0.50f, h * 0.21f, w * 0.20f, h * 0.30f)
            close()
        }
    drawPath(
        path = sheen,
        brush =
            Brush.verticalGradient(
                colors =
                    listOf(
                        Color.White.copy(alpha = 0.16f * alphaScale),
                        StigmaPalette.StigmaGoldBright.copy(alpha = 0.03f * alphaScale),
                    ),
                startY = h * 0.08f,
                endY = h * 0.32f,
            ),
    )
}

/** 将主题色与星芒暖象牙银柔合，形成全套克制统一的高级双色调。 */
private fun iconPrimaryTone(accent: Color): Color = lerp(ICON_IVORY, accent, 0.22f)

private fun iconGiltTone(accent: Color): Color = lerp(StigmaPalette.StigmaGoldBright, accent, 0.30f)

private fun DrawScope.drawFuncSymbol(
    iconKey: EraIconKey,
    accent: Color,
) {
    val lineTone = iconPrimaryTone(accent)
    val giltTone = iconGiltTone(accent)
    when (iconKey) {
        EraIconKey.SHOP -> drawShopSymbol(lineTone, giltTone, accent)
        EraIconKey.LOADOUT -> drawLoadoutSymbol(lineTone, giltTone, accent)
        EraIconKey.COMBAT -> drawCombatSymbol(lineTone, giltTone, accent)
        EraIconKey.DUMMY -> drawDummySymbol(lineTone, giltTone, accent)
        EraIconKey.ACHIEVEMENT -> drawAchievementSymbol(lineTone, giltTone, accent)
        EraIconKey.REST -> drawRestSymbol(lineTone, giltTone, accent)
        EraIconKey.GROWTH -> drawGrowthSymbol(lineTone, giltTone, accent)
        EraIconKey.OUTFIT -> drawOutfitSymbol(lineTone, giltTone, accent)
        EraIconKey.CHAT -> drawChatSymbol(lineTone, giltTone, accent)
        EraIconKey.MAP -> drawMapSymbol(lineTone, giltTone, accent)
        EraIconKey.SUMMON -> drawSummonSymbol(lineTone, giltTone, accent)
        EraIconKey.LOG -> drawLogSymbol(lineTone, giltTone, accent)
        EraIconKey.BACKGROUND -> drawBackgroundSymbol(lineTone, giltTone, accent)
        EraIconKey.GALLERY -> drawGallerySymbol(lineTone, giltTone, accent)
        EraIconKey.AUTO -> drawAutoSymbol(lineTone, giltTone, accent)
        EraIconKey.CHARA -> drawCharaSymbol(lineTone, giltTone, accent)
        EraIconKey.SETTINGS -> drawSettingsSymbol(lineTone, giltTone, accent)
        EraIconKey.INPUT -> drawInputSymbol(lineTone, giltTone, accent)
        EraIconKey.TAB_INTERACT -> drawTabInteractSymbol(lineTone, giltTone, accent)
        EraIconKey.TAB_INTIMATE -> drawTabIntimateSymbol(lineTone, giltTone, accent)
        EraIconKey.TAB_LIFE -> drawTabLifeSymbol(lineTone, giltTone, accent)
        EraIconKey.TAB_UTILITY -> drawTabUtilitySymbol(lineTone, giltTone, accent)
        EraIconKey.TAB_MAGIC -> drawTabMagicSymbol(lineTone, giltTone, accent)
    }
}

/** shop = 星铁风棱面补给星晶（取代卡通钱袋） */
private fun DrawScope.drawShopSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val gem =
        Path().apply {
            moveTo(s * 0.30f, s * 0.24f)
            lineTo(s * 0.70f, s * 0.24f)
            lineTo(s * 0.84f, s * 0.43f)
            lineTo(s * 0.50f, s * 0.80f)
            lineTo(s * 0.16f, s * 0.43f)
            close()
        }
    drawPath(gem, color = accent.copy(alpha = 0.22f))
    drawPath(gem, color = primary, style = stroke)
    // 晶冠切面细线
    drawLine(primary.copy(alpha = 0.55f), Offset(s * 0.18f, s * 0.43f), Offset(s * 0.82f, s * 0.43f), s * 0.032f)
    drawLine(gilt.copy(alpha = 0.75f), Offset(s * 0.38f, s * 0.25f), Offset(s * 0.50f, s * 0.78f), s * 0.030f)
    drawLine(gilt.copy(alpha = 0.75f), Offset(s * 0.62f, s * 0.25f), Offset(s * 0.50f, s * 0.78f), s * 0.030f)
    drawFourPointStar(Offset(s * 0.78f, s * 0.22f), s * 0.085f, s * 0.028f, gilt)
}

/** loadout = 斜切圣盾 + 双交叉星芒细剑 */
private fun DrawScope.drawLoadoutSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    // 背后双细剑
    drawLine(gilt.copy(alpha = 0.85f), Offset(s * 0.20f, s * 0.20f), Offset(s * 0.80f, s * 0.80f), s * 0.042f, StrokeCap.Round)
    drawLine(gilt.copy(alpha = 0.85f), Offset(s * 0.80f, s * 0.20f), Offset(s * 0.20f, s * 0.80f), s * 0.042f, StrokeCap.Round)
    // 中央棱面圣盾
    val shield =
        Path().apply {
            moveTo(s * 0.50f, s * 0.22f)
            lineTo(s * 0.71f, s * 0.32f)
            lineTo(s * 0.68f, s * 0.59f)
            lineTo(s * 0.50f, s * 0.78f)
            lineTo(s * 0.32f, s * 0.59f)
            lineTo(s * 0.29f, s * 0.32f)
            close()
        }
    drawPath(shield, color = Color(0xEB131226))
    drawPath(shield, color = accent.copy(alpha = 0.22f))
    drawPath(shield, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.49f), s * 0.11f, s * 0.036f, gilt)
}

/** combat = 星芒双交叉锐刃 + 闪击星芒（取代白块手枪） */
private fun DrawScope.drawCombatSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    // 左上→右下主刃
    val bladeA =
        Path().apply {
            moveTo(s * 0.20f, s * 0.20f)
            lineTo(s * 0.34f, s * 0.24f)
            lineTo(s * 0.70f, s * 0.62f)
            lineTo(s * 0.62f, s * 0.70f)
            lineTo(s * 0.24f, s * 0.34f)
            close()
        }
    // 右上→左下副刃
    val bladeB =
        Path().apply {
            moveTo(s * 0.80f, s * 0.20f)
            lineTo(s * 0.76f, s * 0.34f)
            lineTo(s * 0.38f, s * 0.70f)
            lineTo(s * 0.30f, s * 0.62f)
            lineTo(s * 0.66f, s * 0.24f)
            close()
        }
    drawPath(bladeA, color = accent.copy(alpha = 0.24f))
    drawPath(bladeB, color = accent.copy(alpha = 0.24f))
    drawPath(bladeA, color = primary, style = stroke)
    drawPath(bladeB, color = primary, style = stroke)
    // 剑格与剑柄
    drawLine(gilt, Offset(s * 0.60f, s * 0.72f), Offset(s * 0.72f, s * 0.60f), s * 0.046f, StrokeCap.Round)
    drawLine(gilt, Offset(s * 0.40f, s * 0.72f), Offset(s * 0.28f, s * 0.60f), s * 0.046f, StrokeCap.Round)
    drawLine(primary, Offset(s * 0.68f, s * 0.68f), Offset(s * 0.80f, s * 0.80f), s * 0.048f, StrokeCap.Round)
    drawLine(primary, Offset(s * 0.32f, s * 0.68f), Offset(s * 0.20f, s * 0.80f), s * 0.048f, StrokeCap.Round)
    drawFourPointStar(Offset(s * 0.50f, s * 0.44f), s * 0.11f, s * 0.036f, gilt)
}

/** dummy = 星穹战术准星 + 轨道试炼环（告别简笔画火柴人） */
private fun DrawScope.drawDummySymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val center = Offset(s * 0.50f, s * 0.50f)
    val outerR = s * 0.31f
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round)
    drawCircle(accent.copy(alpha = 0.14f), outerR, center)
    // 四段断开战术外环
    val topLeft = Offset(center.x - outerR, center.y - outerR)
    val arcSize = Size(outerR * 2f, outerR * 2f)
    for (i in 0 until 4) {
        drawArc(
            color = primary,
            startAngle = i * 90f + 16f,
            sweepAngle = 58f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke,
        )
    }
    // 四向精准刻度线
    val tIn = s * 0.16f
    val tOut = s * 0.38f
    drawLine(gilt, Offset(center.x, center.y - tOut), Offset(center.x, center.y - tIn), s * 0.042f, StrokeCap.Round)
    drawLine(gilt, Offset(center.x, center.y + tIn), Offset(center.x, center.y + tOut), s * 0.042f, StrokeCap.Round)
    drawLine(gilt, Offset(center.x - tOut, center.y), Offset(center.x - tIn, center.y), s * 0.042f, StrokeCap.Round)
    drawLine(gilt, Offset(center.x + tIn, center.y), Offset(center.x + tOut, center.y), s * 0.042f, StrokeCap.Round)
    // 中心星核
    drawFourPointStar(center, s * 0.12f, s * 0.042f, gilt)
}

/** achievement = 星穹八角勋章 + 鎏金星芒 */
private fun DrawScope.drawAchievementSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val ribbons =
        Path().apply {
            moveTo(s * 0.36f, s * 0.58f)
            lineTo(s * 0.28f, s * 0.83f)
            lineTo(s * 0.42f, s * 0.76f)
            lineTo(s * 0.48f, s * 0.62f)
            moveTo(s * 0.64f, s * 0.58f)
            lineTo(s * 0.72f, s * 0.83f)
            lineTo(s * 0.58f, s * 0.76f)
            lineTo(s * 0.52f, s * 0.62f)
        }
    drawPath(ribbons, color = gilt.copy(alpha = 0.35f))
    drawPath(ribbons, color = gilt.copy(alpha = 0.85f), style = stroke)
    val c = Offset(s * 0.50f, s * 0.41f)
    drawCircle(accent.copy(alpha = 0.22f), s * 0.23f, c)
    drawCircle(primary, s * 0.23f, c, style = stroke)
    drawFourPointStar(c, s * 0.14f, s * 0.048f, gilt)
}

/** rest = 静谧星月徽记（取代卡通绿茶杯） */
private fun DrawScope.drawRestSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val moon =
        Path().apply {
            moveTo(s * 0.58f, s * 0.18f)
            cubicTo(s * 0.26f, s * 0.22f, s * 0.20f, s * 0.64f, s * 0.48f, s * 0.78f)
            cubicTo(s * 0.64f, s * 0.85f, s * 0.80f, s * 0.74f, s * 0.82f, s * 0.62f)
            cubicTo(s * 0.60f, s * 0.68f, s * 0.42f, s * 0.50f, s * 0.58f, s * 0.18f)
            close()
        }
    drawPath(moon, color = accent.copy(alpha = 0.24f))
    drawPath(moon, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.70f, s * 0.32f), s * 0.11f, s * 0.036f, gilt)
    drawCircle(gilt.copy(alpha = 0.85f), s * 0.028f, Offset(s * 0.58f, s * 0.44f))
}

/** growth = 盛放棱晶莲华 + 升格星核（告别卡通绿豆芽，同步美化商店 144 个养成道具！） */
private fun DrawScope.drawGrowthSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    // 中央主晶瓣
    val centerPetal =
        Path().apply {
            moveTo(s * 0.50f, s * 0.17f)
            lineTo(s * 0.62f, s * 0.46f)
            lineTo(s * 0.50f, s * 0.70f)
            lineTo(s * 0.38f, s * 0.46f)
            close()
        }
    // 左右对称星瓣
    val leftPetal =
        Path().apply {
            moveTo(s * 0.44f, s * 0.68f)
            quadraticTo(s * 0.20f, s * 0.56f, s * 0.20f, s * 0.34f)
            quadraticTo(s * 0.36f, s * 0.38f, s * 0.44f, s * 0.68f)
            close()
        }
    val rightPetal =
        Path().apply {
            moveTo(s * 0.56f, s * 0.68f)
            quadraticTo(s * 0.80f, s * 0.56f, s * 0.80f, s * 0.34f)
            quadraticTo(s * 0.64f, s * 0.38f, s * 0.56f, s * 0.68f)
            close()
        }
    drawPath(leftPetal, color = accent.copy(alpha = 0.20f))
    drawPath(rightPetal, color = accent.copy(alpha = 0.20f))
    drawPath(centerPetal, color = gilt.copy(alpha = 0.26f))
    drawPath(leftPetal, color = primary.copy(alpha = 0.85f), style = stroke)
    drawPath(rightPetal, color = primary.copy(alpha = 0.85f), style = stroke)
    drawPath(centerPetal, color = primary, style = stroke)
    // 底部星辉托弧
    drawArc(
        color = gilt,
        startAngle = 15f,
        sweepAngle = 150f,
        useCenter = false,
        topLeft = Offset(s * 0.22f, s * 0.65f),
        size = Size(s * 0.56f, s * 0.18f),
        style = stroke,
    )
    drawFourPointStar(Offset(s * 0.50f, s * 0.44f), s * 0.08f, s * 0.026f, gilt)
}

/** outfit = 礼装流线裙影 + 香槟金挂钩 */
private fun DrawScope.drawOutfitSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.043f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawArc(
        color = gilt,
        startAngle = 180f,
        sweepAngle = 215f,
        useCenter = false,
        topLeft = Offset(s * 0.44f, s * 0.16f),
        size = Size(s * 0.12f, s * 0.12f),
        style = stroke,
    )
    val dress =
        Path().apply {
            moveTo(s * 0.34f, s * 0.34f)
            lineTo(s * 0.50f, s * 0.40f)
            lineTo(s * 0.66f, s * 0.34f)
            lineTo(s * 0.60f, s * 0.50f)
            lineTo(s * 0.78f, s * 0.78f)
            quadraticTo(s * 0.50f, s * 0.85f, s * 0.22f, s * 0.78f)
            lineTo(s * 0.40f, s * 0.50f)
            close()
        }
    drawPath(dress, color = accent.copy(alpha = 0.22f))
    drawPath(dress, color = primary, style = stroke)
    drawLine(gilt, Offset(s * 0.40f, s * 0.50f), Offset(s * 0.60f, s * 0.50f), s * 0.042f, StrokeCap.Round)
}

/** chat = 精雕星穹对话气泡 */
private fun DrawScope.drawChatSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val bubble =
        Path().apply {
            addRoundRect(
                RoundRect(
                    rect = Rect(s * 0.17f, s * 0.22f, s * 0.83f, s * 0.67f),
                    cornerRadius = CornerRadius(s * 0.15f, s * 0.15f),
                ),
            )
            moveTo(s * 0.32f, s * 0.67f)
            lineTo(s * 0.23f, s * 0.81f)
            lineTo(s * 0.46f, s * 0.67f)
        }
    drawPath(bubble, color = accent.copy(alpha = 0.18f))
    drawPath(bubble, color = primary, style = stroke)
    val y = s * 0.445f
    drawCircle(gilt, s * 0.038f, Offset(s * 0.36f, y))
    drawCircle(gilt, s * 0.038f, Offset(s * 0.50f, y))
    drawCircle(gilt, s * 0.038f, Offset(s * 0.64f, y))
}

/** map = 星铁风星穹罗盘玫瑰（告别大红针折纸图） */
private fun DrawScope.drawMapSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val c = Offset(s * 0.50f, s * 0.50f)
    val r = s * 0.32f
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawCircle(accent.copy(alpha = 0.16f), r, c)
    drawCircle(primary, r, c, style = stroke)
    // 东北指向鎏金罗盘针
    val northTip =
        Path().apply {
            moveTo(s * 0.68f, s * 0.32f)
            lineTo(s * 0.54f, s * 0.54f)
            lineTo(s * 0.46f, s * 0.46f)
            close()
        }
    val southTip =
        Path().apply {
            moveTo(s * 0.32f, s * 0.68f)
            lineTo(s * 0.46f, s * 0.46f)
            lineTo(s * 0.54f, s * 0.54f)
            close()
        }
    drawPath(northTip, color = gilt)
    drawPath(southTip, color = primary.copy(alpha = 0.72f))
    drawCircle(Color(0xFF141226), s * 0.032f, c)
}

/** summon = 星穹跃迁拱门 + 跃迁星芒 */
private fun DrawScope.drawSummonSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val c = Offset(s * 0.50f, s * 0.50f)
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawCircle(primary.copy(alpha = 0.48f), s * 0.33f, c, style = Stroke(width = s * 0.030f))
    val gate =
        Path().apply {
            moveTo(s * 0.34f, s * 0.76f)
            lineTo(s * 0.34f, s * 0.46f)
            cubicTo(s * 0.34f, s * 0.22f, s * 0.66f, s * 0.22f, s * 0.66f, s * 0.46f)
            lineTo(s * 0.66f, s * 0.76f)
            close()
        }
    drawPath(gate, color = accent.copy(alpha = 0.22f))
    drawPath(gate, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.49f), s * 0.13f, s * 0.042f, gilt)
}

/** log = 典籍卷轴 + 细羽笔 */
private fun DrawScope.drawLogSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawRoundRect(
        color = accent.copy(alpha = 0.18f),
        topLeft = Offset(s * 0.23f, s * 0.22f),
        size = Size(s * 0.44f, s * 0.56f),
        cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
    )
    drawRoundRect(
        color = primary,
        topLeft = Offset(s * 0.23f, s * 0.22f),
        size = Size(s * 0.44f, s * 0.56f),
        cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
        style = stroke,
    )
    drawLine(primary.copy(alpha = 0.75f), Offset(s * 0.32f, s * 0.38f), Offset(s * 0.56f, s * 0.38f), s * 0.036f, StrokeCap.Round)
    drawLine(primary.copy(alpha = 0.75f), Offset(s * 0.32f, s * 0.50f), Offset(s * 0.54f, s * 0.50f), s * 0.036f, StrokeCap.Round)
    drawLine(gilt, Offset(s * 0.32f, s * 0.62f), Offset(s * 0.46f, s * 0.62f), s * 0.036f, StrokeCap.Round)
    drawLine(gilt, Offset(s * 0.56f, s * 0.74f), Offset(s * 0.80f, s * 0.28f), s * 0.044f, StrokeCap.Round)
}

/** background = 静谧星山画境 */
private fun DrawScope.drawBackgroundSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawRoundRect(
        color = primary,
        topLeft = Offset(s * 0.17f, s * 0.24f),
        size = Size(s * 0.66f, s * 0.52f),
        cornerRadius = CornerRadius(s * 0.09f, s * 0.09f),
        style = stroke,
    )
    val peaks =
        Path().apply {
            moveTo(s * 0.22f, s * 0.72f)
            lineTo(s * 0.42f, s * 0.45f)
            lineTo(s * 0.56f, s * 0.60f)
            lineTo(s * 0.67f, s * 0.49f)
            lineTo(s * 0.78f, s * 0.72f)
            close()
        }
    drawPath(peaks, color = accent.copy(alpha = 0.36f))
    drawCircle(gilt, s * 0.055f, Offset(s * 0.65f, s * 0.36f))
}

/** gallery = 星穹绘卷轴 */
private fun DrawScope.drawGallerySymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawLine(gilt, Offset(s * 0.20f, s * 0.24f), Offset(s * 0.20f, s * 0.76f), s * 0.060f, StrokeCap.Round)
    drawLine(gilt, Offset(s * 0.80f, s * 0.24f), Offset(s * 0.80f, s * 0.76f), s * 0.060f, StrokeCap.Round)
    drawRect(accent.copy(alpha = 0.18f), Offset(s * 0.24f, s * 0.30f), Size(s * 0.52f, s * 0.40f))
    drawRect(primary, Offset(s * 0.24f, s * 0.30f), Size(s * 0.52f, s * 0.40f), style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.50f), s * 0.12f, s * 0.040f, gilt)
}

/** auto = 轨道循环弧 + 精致快进双箭 */
private fun DrawScope.drawAutoSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawArc(
        color = primary.copy(alpha = 0.85f),
        startAngle = 210f,
        sweepAngle = 140f,
        useCenter = false,
        topLeft = Offset(s * 0.18f, s * 0.18f),
        size = Size(s * 0.64f, s * 0.64f),
        style = stroke,
    )
    drawArc(
        color = accent.copy(alpha = 0.85f),
        startAngle = 30f,
        sweepAngle = 140f,
        useCenter = false,
        topLeft = Offset(s * 0.18f, s * 0.18f),
        size = Size(s * 0.64f, s * 0.64f),
        style = stroke,
    )
    val chev1 =
        Path().apply {
            moveTo(s * 0.38f, s * 0.40f)
            lineTo(s * 0.50f, s * 0.50f)
            lineTo(s * 0.38f, s * 0.60f)
        }
    val chev2 =
        Path().apply {
            moveTo(s * 0.52f, s * 0.40f)
            lineTo(s * 0.64f, s * 0.50f)
            lineTo(s * 0.52f, s * 0.60f)
        }
    drawPath(chev1, color = gilt, style = stroke)
    drawPath(chev2, color = gilt, style = stroke)
}

/** chara = 角色半身纹章 + 悬浮星冠 */
private fun DrawScope.drawCharaSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawCircle(accent.copy(alpha = 0.20f), s * 0.13f, Offset(s * 0.50f, s * 0.40f))
    drawCircle(primary, s * 0.13f, Offset(s * 0.50f, s * 0.40f), style = stroke)
    val shoulder =
        Path().apply {
            moveTo(s * 0.24f, s * 0.79f)
            cubicTo(s * 0.26f, s * 0.58f, s * 0.74f, s * 0.58f, s * 0.76f, s * 0.79f)
            close()
        }
    drawPath(shoulder, color = accent.copy(alpha = 0.18f))
    drawPath(shoulder, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.18f), s * 0.085f, s * 0.028f, gilt)
}

/** settings = 精密钟表八齿星轮 */
private fun DrawScope.drawSettingsSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val center = Offset(s * 0.50f, s * 0.50f)
    val outerR = s * 0.34f
    val innerR = s * 0.25f
    for (i in 0 until 8) {
        val angle = (i * 45.0) * PI / 180.0
        val p1 = Offset(center.x + (innerR * cos(angle)).toFloat(), center.y + (innerR * sin(angle)).toFloat())
        val p2 = Offset(center.x + (outerR * cos(angle)).toFloat(), center.y + (outerR * sin(angle)).toFloat())
        drawLine(primary, p1, p2, s * 0.056f, StrokeCap.Round)
    }
    drawCircle(accent.copy(alpha = 0.16f), innerR, center)
    drawCircle(primary, innerR, center, style = Stroke(width = s * 0.044f))
    drawCircle(gilt, s * 0.075f, center)
}

/** input = 精致钢笔尖 + 书写基准细线 */
private fun DrawScope.drawInputSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.043f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val nib =
        Path().apply {
            moveTo(s * 0.22f, s * 0.76f)
            lineTo(s * 0.30f, s * 0.54f)
            lineTo(s * 0.66f, s * 0.18f)
            lineTo(s * 0.80f, s * 0.32f)
            lineTo(s * 0.44f, s * 0.68f)
            close()
        }
    drawPath(nib, color = accent.copy(alpha = 0.20f))
    drawPath(nib, color = primary, style = stroke)
    drawLine(gilt, Offset(s * 0.58f, s * 0.26f), Offset(s * 0.72f, s * 0.40f), s * 0.036f, StrokeCap.Round)
    drawLine(gilt, Offset(s * 0.22f, s * 0.81f), Offset(s * 0.78f, s * 0.81f), s * 0.040f, StrokeCap.Round)
}

/** tab_interact = 交叠双气泡星棱 */
private fun DrawScope.drawTabInteractSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawRoundRect(
        color = accent.copy(alpha = 0.18f),
        topLeft = Offset(s * 0.16f, s * 0.22f),
        size = Size(s * 0.46f, s * 0.33f),
        cornerRadius = CornerRadius(s * 0.11f, s * 0.11f),
    )
    drawRoundRect(
        color = primary,
        topLeft = Offset(s * 0.16f, s * 0.22f),
        size = Size(s * 0.46f, s * 0.33f),
        cornerRadius = CornerRadius(s * 0.11f, s * 0.11f),
        style = stroke,
    )
    drawRoundRect(
        color = gilt.copy(alpha = 0.24f),
        topLeft = Offset(s * 0.38f, s * 0.45f),
        size = Size(s * 0.46f, s * 0.33f),
        cornerRadius = CornerRadius(s * 0.11f, s * 0.11f),
    )
    drawRoundRect(
        color = gilt,
        topLeft = Offset(s * 0.38f, s * 0.45f),
        size = Size(s * 0.46f, s * 0.33f),
        cornerRadius = CornerRadius(s * 0.11f, s * 0.11f),
        style = stroke,
    )
}

/** tab_intimate = 晶透心徽 + 中心星芒 */
private fun DrawScope.drawTabIntimateSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.044f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val heart =
        Path().apply {
            moveTo(s * 0.50f, s * 0.77f)
            cubicTo(s * 0.17f, s * 0.56f, s * 0.17f, s * 0.25f, s * 0.36f, s * 0.25f)
            cubicTo(s * 0.44f, s * 0.25f, s * 0.48f, s * 0.30f, s * 0.50f, s * 0.35f)
            cubicTo(s * 0.52f, s * 0.30f, s * 0.56f, s * 0.25f, s * 0.64f, s * 0.25f)
            cubicTo(s * 0.83f, s * 0.25f, s * 0.83f, s * 0.56f, s * 0.50f, s * 0.77f)
            close()
        }
    drawPath(heart, color = accent.copy(alpha = 0.24f))
    drawPath(heart, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.49f), s * 0.095f, s * 0.032f, gilt)
}

/** tab_life = 纤细羽叶 + 金脉星露 */
private fun DrawScope.drawTabLifeSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.043f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val leaf =
        Path().apply {
            moveTo(s * 0.24f, s * 0.76f)
            cubicTo(s * 0.22f, s * 0.38f, s * 0.46f, s * 0.20f, s * 0.78f, s * 0.22f)
            cubicTo(s * 0.78f, s * 0.54f, s * 0.58f, s * 0.78f, s * 0.24f, s * 0.76f)
            close()
        }
    drawPath(leaf, color = accent.copy(alpha = 0.22f))
    drawPath(leaf, color = primary, style = stroke)
    drawLine(gilt, Offset(s * 0.24f, s * 0.76f), Offset(s * 0.64f, s * 0.36f), s * 0.038f, StrokeCap.Round)
    drawCircle(gilt, s * 0.032f, Offset(s * 0.32f, s * 0.32f))
}

/** tab_utility = 星铁经典「三圆方 + 右上旋金菱」 */
private fun DrawScope.drawTabUtilitySymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val cellSize = Size(s * 0.25f, s * 0.25f)
    val corner = CornerRadius(s * 0.06f, s * 0.06f)
    listOf(
        Offset(s * 0.20f, s * 0.21f),
        Offset(s * 0.20f, s * 0.55f),
        Offset(s * 0.55f, s * 0.55f),
    ).forEach { pos ->
        drawRoundRect(color = accent.copy(alpha = 0.18f), topLeft = pos, size = cellSize, cornerRadius = corner)
        drawRoundRect(color = primary, topLeft = pos, size = cellSize, cornerRadius = corner, style = stroke)
    }
    // 右上鎏金旋菱
    val cx = s * 0.675f
    val cy = s * 0.335f
    val r = s * 0.155f
    val diamond =
        Path().apply {
            moveTo(cx, cy - r)
            lineTo(cx + r, cy)
            lineTo(cx, cy + r)
            lineTo(cx - r, cy)
            close()
        }
    drawPath(diamond, color = gilt.copy(alpha = 0.30f))
    drawPath(diamond, color = gilt, style = stroke)
}

/** tab_magic = 星穹星象仪八芒秘印 */
private fun DrawScope.drawTabMagicSymbol(
    primary: Color,
    gilt: Color,
    accent: Color,
) {
    val s = size.minDimension
    val center = Offset(s * 0.50f, s * 0.50f)
    val r = s * 0.32f
    drawCircle(accent.copy(alpha = 0.16f), r, center)
    drawCircle(primary.copy(alpha = 0.85f), r, center, style = Stroke(width = s * 0.038f))
    drawFourPointStar(center, s * 0.28f, s * 0.075f, gilt)
    drawFourPointStarRotated(center, s * 0.18f, s * 0.052f, primary.copy(alpha = 0.85f))
}

/** 将底部分页枚举映射为 Canvas 功能图标键。 */
internal fun EraTab.toIconKey(): EraIconKey =
    when (this) {
        EraTab.INTERACT -> EraIconKey.TAB_INTERACT
        EraTab.INTIMATE, EraTab.CARESS -> EraIconKey.TAB_INTIMATE
        EraTab.LIFE -> EraIconKey.TAB_LIFE
        EraTab.UTILITY -> EraIconKey.TAB_UTILITY
        EraTab.MAGIC -> EraIconKey.TAB_MAGIC
        EraTab.POSE -> EraIconKey.OUTFIT
        EraTab.TOY -> EraIconKey.GALLERY
    }

/** 按装备槽位类别绘制代码兜底矢量徽章。 */
private fun DrawScope.drawGearCategorySymbol(
    category: GearSlotCategory,
    primary: Color,
    secondary: Color,
) {
    when (category) {
        GearSlotCategory.WEAPON -> drawWeaponGearSymbol(primary, secondary)
        GearSlotCategory.OUTFIT -> drawOutfitGearSymbol(primary, secondary)
        GearSlotCategory.BADGE -> drawBadgeGearSymbol(primary, secondary)
        GearSlotCategory.STAR_SPIRIT -> drawStarSpiritGearSymbol(primary, secondary)
        GearSlotCategory.FAMILIAR -> drawFamiliarGearSymbol(primary, secondary)
    }
}

private fun DrawScope.drawWeaponGearSymbol(
    primary: Color,
    secondary: Color,
) {
    val s = size.minDimension
    val blade =
        Path().apply {
            moveTo(s * 0.77f, s * 0.21f)
            lineTo(s * 0.69f, s * 0.37f)
            lineTo(s * 0.40f, s * 0.66f)
            lineTo(s * 0.34f, s * 0.60f)
            lineTo(s * 0.63f, s * 0.31f)
            close()
        }
    drawPath(blade, color = primary.copy(alpha = 0.90f))
    drawPath(blade, color = Color.White.copy(alpha = 0.55f), style = Stroke(width = s * 0.022f))
    drawLine(secondary, Offset(s * 0.28f, s * 0.52f), Offset(s * 0.48f, s * 0.72f), s * 0.060f, StrokeCap.Round)
    drawLine(primary, Offset(s * 0.36f, s * 0.64f), Offset(s * 0.23f, s * 0.77f), s * 0.056f, StrokeCap.Round)
    drawFourPointStar(Offset(s * 0.69f, s * 0.29f), s * 0.09f, s * 0.028f, Color.White.copy(alpha = 0.92f))
}

private fun DrawScope.drawOutfitGearSymbol(
    primary: Color,
    secondary: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.048f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val armor =
        Path().apply {
            moveTo(s * 0.34f, s * 0.24f)
            lineTo(s * 0.50f, s * 0.31f)
            lineTo(s * 0.66f, s * 0.24f)
            lineTo(s * 0.78f, s * 0.38f)
            lineTo(s * 0.66f, s * 0.48f)
            lineTo(s * 0.74f, s * 0.78f)
            quadraticTo(s * 0.50f, s * 0.85f, s * 0.26f, s * 0.78f)
            lineTo(s * 0.34f, s * 0.48f)
            lineTo(s * 0.22f, s * 0.38f)
            close()
        }
    drawPath(armor, color = secondary.copy(alpha = 0.32f))
    drawPath(armor, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.50f), s * 0.09f, s * 0.032f, primary)
}

private fun DrawScope.drawBadgeGearSymbol(
    primary: Color,
    secondary: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.048f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val diamond =
        Path().apply {
            moveTo(s * 0.50f, s * 0.18f)
            lineTo(s * 0.78f, s * 0.50f)
            lineTo(s * 0.50f, s * 0.82f)
            lineTo(s * 0.22f, s * 0.50f)
            close()
        }
    drawPath(diamond, color = secondary.copy(alpha = 0.30f))
    drawPath(diamond, color = primary, style = stroke)
    drawFourPointStar(Offset(s * 0.50f, s * 0.50f), s * 0.16f, s * 0.052f, primary)
}

private fun DrawScope.drawStarSpiritGearSymbol(
    primary: Color,
    secondary: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.048f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val c = Offset(s * 0.50f, s * 0.50f)
    drawCircle(secondary.copy(alpha = 0.28f), s * 0.30f, c)
    drawCircle(primary, s * 0.30f, c, style = stroke)
    drawCircle(secondary, s * 0.19f, c, style = Stroke(width = s * 0.030f))
    drawFourPointStar(c, s * 0.24f, s * 0.072f, primary)
}

private fun DrawScope.drawFamiliarGearSymbol(
    primary: Color,
    secondary: Color,
) {
    val s = size.minDimension
    val stroke = Stroke(width = s * 0.048f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val leftWing =
        Path().apply {
            moveTo(s * 0.44f, s * 0.52f)
            cubicTo(s * 0.22f, s * 0.26f, s * 0.16f, s * 0.48f, s * 0.28f, s * 0.66f)
            quadraticTo(s * 0.38f, s * 0.64f, s * 0.44f, s * 0.52f)
            close()
        }
    val rightWing =
        Path().apply {
            moveTo(s * 0.56f, s * 0.52f)
            cubicTo(s * 0.78f, s * 0.26f, s * 0.84f, s * 0.48f, s * 0.72f, s * 0.66f)
            quadraticTo(s * 0.62f, s * 0.64f, s * 0.56f, s * 0.52f)
            close()
        }
    drawPath(leftWing, color = secondary.copy(alpha = 0.38f))
    drawPath(rightWing, color = secondary.copy(alpha = 0.38f))
    drawPath(leftWing, color = primary, style = stroke)
    drawPath(rightWing, color = primary, style = stroke)
    drawCircle(primary.copy(alpha = 0.90f), s * 0.13f, Offset(s * 0.50f, s * 0.52f))
    drawCircle(StigmaPalette.VoidPurple, s * 0.028f, Offset(s * 0.45f, s * 0.51f))
    drawCircle(StigmaPalette.VoidPurple, s * 0.028f, Offset(s * 0.55f, s * 0.51f))
}

private fun DrawScope.drawFourPointStar(
    center: Offset,
    outerR: Float,
    innerR: Float,
    color: Color,
) {
    val path =
        Path().apply {
            for (i in 0 until 8) {
                val r = if (i % 2 == 0) outerR else innerR
                val rad = (i * 45.0 - 90.0) * PI / 180.0
                val x = center.x + (r * cos(rad)).toFloat()
                val y = center.y + (r * sin(rad)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
    drawPath(path, color = color)
}

private fun DrawScope.drawFourPointStarRotated(
    center: Offset,
    outerR: Float,
    innerR: Float,
    color: Color,
) {
    val path =
        Path().apply {
            for (i in 0 until 8) {
                val r = if (i % 2 == 0) outerR else innerR
                val rad = (i * 45.0 - 45.0) * PI / 180.0
                val x = center.x + (r * cos(rad)).toFloat()
                val y = center.y + (r * sin(rad)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
    drawPath(path, color = color)
}
