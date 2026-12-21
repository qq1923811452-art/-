@file:Suppress("FunctionNaming", "MagicNumber", "StringLiteralDuplication", "TooGenericExceptionCaught")

package com.mistbell.tavern.v3.feature.era

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.R
import com.mistbell.tavern.v3.feature.era.ui.EraSpriteStore
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTheme
import com.mistbell.tavern.v3.feature.era.ui.EraStigmaTypography
import com.mistbell.tavern.v3.feature.era.ui.StigmaBadge
import com.mistbell.tavern.v3.feature.era.ui.StigmaBrushes
import com.mistbell.tavern.v3.feature.era.ui.StigmaButton
import com.mistbell.tavern.v3.feature.era.ui.StigmaButtonStyle
import com.mistbell.tavern.v3.feature.era.ui.StigmaCard
import com.mistbell.tavern.v3.feature.era.ui.StigmaDivider
import com.mistbell.tavern.v3.feature.era.ui.StigmaPalette
import com.mistbell.tavern.v3.feature.era.ui.StigmaSectionTitle
import com.mistbell.tavern.v3.feature.era.ui.StigmaShape
import com.mistbell.tavern.v3.ui.TavernBackground
import com.mistbell.tavern.v3.ui.tavern.TavernGlyphName
import com.mistbell.tavern.v3.ui.tavern.TavernIconButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SCREEN_PADDING = 20.dp
private val CARD_PADDING = 18.dp
private val HERO_TOP_GAP = 20.dp
private val CARD_GAP = 14.dp
private val STATUS_ROW_GAP = 11.dp
private val PROGRESS_SIZE = 16.dp

private val ZIP_MIME_TYPES =
    arrayOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/octet-stream",
    )

/**
 * Era 模块入口页：展示当前接入状态、已导入游戏包、卡图目录与 ZIP 导入。
 *
 * 视觉层采用《崩坏：圣痕诸天录》「深空紫 + 圣痕金」毛玻璃主题，交互与状态流转保持不变。
 */
@Suppress("LongMethod")
@Composable
fun EraGameScreen(
    onBack: () -> Unit,
    autoOpenImport: Boolean = false,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val repository = remember(context) { EraGameRepository(context) }
    val scope = rememberCoroutineScope()
    var installed by remember(repository) { mutableStateOf(repository.current()) }
    var importing by remember { mutableStateOf(false) }
    var importMessage by remember { mutableStateOf<String?>(null) }
    var autoImportLaunched by rememberSaveable { mutableStateOf(false) }
    var playing by rememberSaveable { mutableStateOf(false) }
    var games by remember(repository) { mutableStateOf(repository.games()) }
    var pendingDelete by remember { mutableStateOf<EraGameInstall?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var duelDir by remember { mutableStateOf(EraCardImageSource.displayName(context)) }
    // 玩家自选 DUEL 卡图目录（ZIP 里的图不在本地，需要外部目录补图）
    val duelPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                EraCardImageSource.setTree(context, uri)
                duelDir = EraCardImageSource.displayName(context)
            }
        }
    val zipPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                EraTrace.mark("import:start")
                importing = true
                importMessage = null
                try {
                    val result =
                        withContext(Dispatchers.IO) {
                            repository.importZip(uri, queryDisplayName(context, uri))
                        }
                    EraTrace.mark("import:done files=${result.fileCount}")
                    installed = result
                    games = repository.games()
                    // 导入完成后停在本页，由玩家自己点「进入游戏」——
                    // 之前这里直接切 EraPlayScreen，一旦首屏渲染出问题就表现为「导入闪退」。
                    importMessage = "已导入 ${result.name}，共 ${result.fileCount} 个文件。点下面的「进入游戏」开始。"
                } catch (error: Throwable) {
                    // 连 OutOfMemoryError / StackOverflowError 一起接住，别让导入失败变成闪退
                    importMessage = "导入失败：${error.message ?: error.javaClass.simpleName}"
                } finally {
                    importing = false
                }
            }
        }

    LaunchedEffect(autoOpenImport) {
        if (autoOpenImport && !autoImportLaunched) {
            autoImportLaunched = true
            zipPicker.launch(ZIP_MIME_TYPES)
        }
    }

    val playable = installed
    if (playing && playable != null) {
        // 卡图/立绘可能还在 ZIP 里没解压：告诉 SpriteStore 去哪里读
        androidx.compose.runtime.SideEffect {
            EraSpriteStore.activeZipPath = playable.zipPath?.absolutePath
        }
        EraPlayScreen(
            game = playable,
            onBack = onBack,
        )
        return
    }

    EraStigmaTheme {
        TavernBackground(
            drawable = R.drawable.bg_tavern,
            topAlpha = 0.24f,
            middleAlpha = 0.20f,
            bottomAlpha = 0.74f,
        ) {
            // 深空紫微光覆层，柔和承托前景毛玻璃卡片
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    StigmaPalette.VoidPurple.copy(alpha = 0.72f),
                                    Color(0x991A1030),
                                    StigmaPalette.Abyss.copy(alpha = 0.90f),
                                ),
                            ),
                        ),
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .padding(horizontal = SCREEN_PADDING),
                ) {
                    Spacer(modifier = Modifier.height(8.dp))
                    EraTopBar(onBack = onBack)
                    Spacer(modifier = Modifier.height(HERO_TOP_GAP))
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                    ) {
                        EraHeroCard()
                        Spacer(modifier = Modifier.height(CARD_GAP))
                        EraStatusCard(installed = installed)
                        Spacer(modifier = Modifier.height(CARD_GAP))
                        if (installed != null) {
                            StigmaButton(
                                label = "✦ 进入游戏",
                                onClick = { playing = true },
                                modifier = Modifier.fillMaxWidth().height(48.dp),
                                style = StigmaButtonStyle.Gold,
                                contentDescription = "进入幻想乡",
                            )
                            Spacer(modifier = Modifier.height(CARD_GAP))
                        }
                        if (games.isNotEmpty()) {
                            EraGameListCard(
                                games = games,
                                installed = installed,
                                deleting = deleting,
                                onActivate = { target ->
                                    repository.activate(target)
                                    installed = repository.current()
                                    playing = true
                                },
                                onRequestDelete = { target ->
                                    pendingDelete = target
                                },
                            )
                            Spacer(modifier = Modifier.height(CARD_GAP))
                        }
                        EraDuelDirCard(
                            duelDir = duelDir,
                            onPickDir = { duelPicker.launch(null) },
                        )
                        Spacer(modifier = Modifier.height(CARD_GAP))
                        EraImportCard(
                            installed = installed,
                            importing = importing || deleting,
                            message = importMessage,
                            onImport = {
                                zipPicker.launch(ZIP_MIME_TYPES)
                            },
                            onRequestDeleteCurrent =
                                installed?.takeIf { games.isEmpty() }?.let { cur ->
                                    { pendingDelete = cur }
                                },
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                    }
                    StigmaButton(
                        label = "返回会话",
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        style = StigmaButtonStyle.Glass,
                        contentDescription = "返回会话列表",
                    )
                    Text(
                        text = "4.0 幻想乡适配 · ZIP 导入不校验哈希，便于频繁更新",
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 14.dp),
                        color = StigmaPalette.TextTertiary,
                        style = EraStigmaTypography.bodySmall,
                        letterSpacing = 0.4.sp,
                    )
                }
            }
        }
        pendingDelete?.let { target ->
            AlertDialog(
                onDismissRequest = { if (!deleting) pendingDelete = null },
                containerColor = StigmaPalette.VoidPurple,
                titleContentColor = StigmaPalette.StigmaGoldBright,
                textContentColor = StigmaPalette.TextSecondary,
                title = {
                    Text(
                        text = "彻底删除「${target.name}」？",
                        style = EraStigmaTypography.titleMedium,
                    )
                },
                text = {
                    Text(
                        text = "将同时清除该游戏的 ZIP 副本、运行时解压目录、补丁缓存与全部本地存档（sav/ 与 save*.sav）。删除后重新导入新版 ZIP 即可完整载入新包内的存档。",
                        style = EraStigmaTypography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(
                        enabled = !deleting,
                        onClick = {
                            scope.launch {
                                deleting = true
                                val deletedName = target.name
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        repository.delete(target)
                                    }
                                }.onSuccess {
                                    installed = repository.current()
                                    games = repository.games()
                                    importMessage = "已彻底删除 $deletedName（含旧存档与缓存），可重新导入新版 ZIP。"
                                }.onFailure { err ->
                                    importMessage = "导入失败：删除出错 ${err.message ?: err.javaClass.simpleName}"
                                }
                                deleting = false
                                pendingDelete = null
                            }
                        },
                    ) {
                        Text(
                            text = if (deleting) "删除中…" else "彻底删除",
                            color = StigmaPalette.Crimson,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !deleting,
                        onClick = { pendingDelete = null },
                    ) {
                        Text(
                            text = "取消",
                            color = StigmaPalette.TextSecondary,
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun EraTopBar(onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TavernIconButton(
            glyph = TavernGlyphName.Back,
            onClick = onBack,
            contentDescription = "返回会话列表",
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "幻想乡",
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.headlineLarge,
            )
            Text(
                text = "eraTW · 东方角色扮演",
                color = StigmaPalette.StarlightHighlight.copy(alpha = 0.85f),
                style = EraStigmaTypography.labelMedium,
                letterSpacing = 0.5.sp,
            )
        }
        StigmaBadge(
            label = "✦ 已接入",
            accent = StigmaPalette.StigmaGoldBright,
            backgroundColor = StigmaPalette.StigmaGoldSoft,
        )
    }
}

@Composable
private fun EraHeroCard() {
    StigmaCard(
        modifier = Modifier.fillMaxWidth(),
        backgroundBrush = StigmaBrushes.HeroCard,
        borderBrush = StigmaBrushes.GoldBorder,
        contentPadding = PaddingValues(CARD_PADDING),
        shimmerEnabled = true,
        animateEnter = true,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "幻想乡",
                color = StigmaPalette.TextPrimary,
                style = EraStigmaTypography.displayLarge,
            )
            StigmaBadge(
                label = "eraTW",
                accent = StigmaPalette.StigmaGoldBright,
                backgroundColor = StigmaPalette.StigmaGoldSoft,
            )
        }
        Text(
            text =
                "把 eraTW 的世界状态带进 Mistbell 的叙事里。" +
                    "角色、记忆和聊天仍由 Mistbell 管理，游戏规则由引擎结算。",
            modifier = Modifier.padding(top = 10.dp),
            color = StigmaPalette.TextSecondary,
            style = EraStigmaTypography.bodyLarge,
        )
        Row(
            modifier = Modifier.padding(top = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EraTag("本地引擎")
            EraTag("EWP 桥接")
            EraTag("会话记忆")
        }
    }
}

@Composable
private fun EraTag(label: String) {
    StigmaBadge(
        label = label,
        accent = StigmaPalette.StarlightHighlight,
        backgroundColor = StigmaPalette.HonkaiVioletSoft,
    )
}

@Composable
private fun EraStatusCard(installed: EraGameInstall?) {
    StigmaCard(
        modifier = Modifier.fillMaxWidth(),
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = CARD_PADDING, vertical = 14.dp),
        animateEnter = true,
        enterDelayMillis = 70,
    ) {
        StigmaSectionTitle(title = "星轨接入状态", trailingText = "LOCAL")
        Spacer(modifier = Modifier.height(6.dp))
        EraStatusRow(label = "会话入口", value = "已接入", accent = true)
        StigmaDivider()
        EraStatusRow(label = "引擎核心", value = "Emuera Skia 引擎 + PAK 资源")
        StigmaDivider()
        EraStatusRow(label = "游戏包", value = installed?.name ?: "尚未导入")
        StigmaDivider()
        EraStatusRow(label = "记忆", value = "沿用 Mistbell 会话记忆")
    }
}

@Composable
private fun EraStatusRow(
    label: String,
    value: String,
    accent: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = STATUS_ROW_GAP),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = label,
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.labelMedium,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            color = if (accent) StigmaPalette.StigmaGoldBright else StigmaPalette.TextSecondary,
            style = EraStigmaTypography.bodyMedium,
            fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun EraGameListCard(
    games: List<EraGameInstall>,
    installed: EraGameInstall?,
    deleting: Boolean,
    onActivate: (EraGameInstall) -> Unit,
    onRequestDelete: (EraGameInstall) -> Unit,
) {
    StigmaCard(
        modifier = Modifier.fillMaxWidth(),
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(CARD_PADDING),
        animateEnter = true,
        enterDelayMillis = 120,
    ) {
        StigmaSectionTitle(
            title = "已导入的游戏",
            subtitle = "可切换或彻底删除（含旧存档与缓存）",
            trailingText = "${games.size} 份",
        )
        Spacer(modifier = Modifier.height(10.dp))
        games.forEachIndexed { index, game ->
            val active = installed?.zipPath?.absolutePath == game.zipPath?.absolutePath
            if (index > 0) {
                StigmaDivider(modifier = Modifier.padding(vertical = 4.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (active) "✦ ${game.name}" else "◇ ${game.name}",
                    color = if (active) StigmaPalette.StigmaGoldBright else StigmaPalette.TextPrimary,
                    style = EraStigmaTypography.bodyMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StigmaButton(
                    label = if (active) "当前" else "进入",
                    onClick = { onActivate(game) },
                    modifier = Modifier.height(32.dp),
                    style = if (active) StigmaButtonStyle.Gold else StigmaButtonStyle.Glass,
                    enabled = !deleting,
                    compact = true,
                    shape = StigmaShape.Pill,
                    contentDescription = "切换到 ${game.name}",
                )
                StigmaButton(
                    label = "删除",
                    onClick = { onRequestDelete(game) },
                    modifier = Modifier.height(32.dp),
                    style = StigmaButtonStyle.Danger,
                    enabled = !deleting,
                    compact = true,
                    shape = StigmaShape.Pill,
                    contentDescription = "删除 ${game.name}",
                )
            }
        }
    }
}

@Composable
private fun EraDuelDirCard(
    duelDir: String?,
    onPickDir: () -> Unit,
) {
    StigmaCard(
        modifier = Modifier.fillMaxWidth(),
        borderBrush = StigmaBrushes.HairlineBorder,
        contentPadding = PaddingValues(horizontal = CARD_PADDING, vertical = 14.dp),
        animateEnter = true,
        enterDelayMillis = 160,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "DUEL 卡图目录",
                    color = StigmaPalette.TextPrimary,
                    style = EraStigmaTypography.titleSmall,
                )
                Text(
                    text = "选游戏根目录或 resources/DUEL 均可",
                    color = StigmaPalette.TextSecondary,
                    style = EraStigmaTypography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Text(
                    text = duelDir ?: "未选择（eraOCG 卡图需要）",
                    color =
                        if (duelDir != null) {
                            StigmaPalette.StarlightHighlight
                        } else {
                            StigmaPalette.TextTertiary
                        },
                    style = EraStigmaTypography.labelSmall,
                    modifier = Modifier.padding(top = 4.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            StigmaButton(
                label = "选择目录",
                onClick = onPickDir,
                modifier = Modifier.height(34.dp),
                style = StigmaButtonStyle.Glass,
                compact = true,
                shape = StigmaShape.Pill,
                contentDescription = "选择 DUEL 卡图目录",
            )
        }
    }
}

@Suppress("LongMethod", "LongParameterList")
@Composable
private fun EraImportCard(
    installed: EraGameInstall?,
    importing: Boolean,
    message: String?,
    onImport: () -> Unit,
    onRequestDeleteCurrent: (() -> Unit)? = null,
) {
    StigmaCard(
        modifier = Modifier.fillMaxWidth(),
        borderBrush = StigmaBrushes.GoldBorder,
        contentPadding = PaddingValues(CARD_PADDING),
        animateEnter = true,
        enterDelayMillis = 200,
    ) {
        StigmaSectionTitle(
            title = "游戏包",
            trailingText = installed?.let { "${it.fileCount} 个文件" },
        )
        Text(
            text =
                if (installed == null) {
                    "选择 eraTW 的 ZIP 包，解压到应用私有目录；不需要联网。"
                } else {
                    "当前：${installed.name}。再次导入同名 ZIP 即可更新，sav/ 存档会保留。"
                },
            modifier = Modifier.padding(top = 10.dp),
            color = StigmaPalette.TextSecondary,
            style = EraStigmaTypography.bodyMedium,
        )
        StigmaButton(
            label = if (installed == null) "导入游戏 ZIP" else "更新游戏 ZIP",
            onClick = onImport,
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp).height(44.dp),
            style = StigmaButtonStyle.Primary,
            enabled = !importing,
            contentDescription = "选择 eraTW ZIP 包",
        )
        if (onRequestDeleteCurrent != null) {
            StigmaButton(
                label = "删除当前游戏（含存档与缓存）",
                onClick = onRequestDeleteCurrent,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(40.dp),
                style = StigmaButtonStyle.Danger,
                enabled = !importing,
                contentDescription = "删除当前游戏",
            )
        }
        if (importing) {
            Row(
                modifier = Modifier.padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(PROGRESS_SIZE),
                    color = StigmaPalette.StigmaGold,
                    strokeWidth = 2.dp,
                )
                Text(
                    text = "正在解压，请勿离开…",
                    color = StigmaPalette.StarlightHighlight,
                    style = EraStigmaTypography.bodySmall,
                )
            }
        }
        message?.let { text ->
            val isError = text.startsWith("导入失败")
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(StigmaShape.Chip)
                        .background(
                            if (isError) StigmaPalette.CrimsonSoft else StigmaPalette.StigmaGoldSoft,
                        )
                        .border(
                            width = 0.7.dp,
                            color = if (isError) StigmaPalette.CrimsonBorder else StigmaPalette.StigmaGoldBorder,
                            shape = StigmaShape.Chip,
                        )
                        .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    text = text,
                    color = if (isError) StigmaPalette.Crimson else StigmaPalette.StigmaGoldBright,
                    style = EraStigmaTypography.bodySmall,
                )
            }
        }
        Text(
            text = "不做哈希校验；更新时保留 sav/ 与根目录 save*.sav。",
            modifier = Modifier.padding(top = 8.dp),
            color = StigmaPalette.TextTertiary,
            style = EraStigmaTypography.labelSmall,
        )
    }
}

private fun queryDisplayName(
    context: Context,
    uri: Uri,
): String {
    val fallback =
        uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.takeIf(String::isNotBlank)
            ?: "eraTW"
    return runCatching {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
    }.getOrNull()?.takeIf(String::isNotBlank) ?: fallback
}
