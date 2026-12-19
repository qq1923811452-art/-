@file:Suppress("MagicNumber")

package com.mistbell.tavern.v3.feature.era

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

@Composable
private fun LabeledInput(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Color(0xFF9890A8), fontSize = 10.sp)
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xCC0B0814), RoundedCornerShape(7.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                textStyle = TextStyle(color = Color(0xFFECE8F2), fontSize = 11.5.sp),
                cursorBrush = SolidColor(Color(0xFFD9B664)),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SummonPill(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(28.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(7.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.65f)),
    ) {
        Box(modifier = Modifier.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, color = accent, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** 3 级召唤名册（内嵌于 2 级分页），内部再弹 4 级 CSV 编辑子卡 */
@Composable
internal fun EraSummonEmbeddedPanel(
    context: Context,
    gameKeyHint: String?,
    gameDir: String?,
    cards: List<CustomCharaCard>,
    onCardsChanged: (List<CustomCharaCard>) -> Unit,
    onBack: () -> Unit,
) {
    var editorOpen by remember { mutableStateOf(cards.isEmpty()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var statusTip by remember { mutableStateOf<String?>(null) }
    val defaultNo = remember(gameDir, cards) { EraCustomCharaStore.allocateSafeId(context, gameKeyHint, gameDir) }
    var nameInput by remember { mutableStateOf("雾中访客") }
    var callInput by remember { mutableStateOf("访客") }
    var titleInput by remember { mutableStateOf("异界旅人") }
    var staminaInput by remember { mutableStateOf("2200") }
    var energyInput by remember { mutableStateOf("2000") }
    var genderInput by remember { mutableIntStateOf(1) }
    var portraitPath by remember { mutableStateOf<String?>(null) }
    var rawCsvText by remember { mutableStateOf(EraCustomCharaStore.buildTemplateCsv(defaultNo, "雾中访客", "访客")) }
    val scope = rememberCoroutineScope()
    val ioMutex = remember { Mutex() }
    var saving by remember { mutableStateOf(false) }
    val latestCards by rememberUpdatedState(cards)

    fun openNew() {
        editingId = null
        nameInput = "雾中访客"
        callInput = "访客"
        titleInput = "异界旅人"
        portraitPath = null
        rawCsvText = EraCustomCharaStore.buildTemplateCsv(defaultNo, "雾中访客", "访客")
        editorOpen = true
    }

    fun openCard(card: CustomCharaCard) {
        editingId = card.id
        nameInput = card.name
        callInput = card.callName
        titleInput = card.title
        portraitPath = card.portraitPath
        rawCsvText = card.rawCsv
        editorOpen = true
    }

    val portraitPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                // 立绘导入是文件 IO，绝不能压在主线程
                scope.launch {
                    val imported =
                        withContext(Dispatchers.IO) {
                            EraCustomCharaStore.importPortrait(context, gameKeyHint, editingId ?: "draft", uri)
                        }
                    imported?.let {
                        portraitPath = it
                        statusTip = "已绑定立绘：${File(it).name}"
                    }
                }
            }
        }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "✦ 3级视图 · 自建 CSV 角色卡（9001–9999 · 隔离存档）",
                    color = Color(0xFF34D399),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SummonPill("✎ 新建 (4级)", Color(0xFFD9B664)) { openNew() }
                    SummonPill("返回上一级 ↩", Color(0xFFFFB4D2), onBack)
                }
            }
            statusTip?.let { Text(it, color = Color(0xFF34D399), fontSize = 10.5.sp) }

            if (cards.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("暂无自建角色，点右上角「✎ 新建」打开 4 级 CSV 编辑器。", color = Color(0xFF9890A8), fontSize = 12.sp)
                }
            } else {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    items(cards, key = { it.id }) { card ->
                        Surface(
                            shape = RoundedCornerShape(11.dp),
                            color = if (card.summoned) Color(0xFF281F44) else Color(0xCC1C162D),
                            border = BorderStroke(0.8.dp, if (card.summoned) Color(0xFFD9B664) else Color(0x33FFFFFF)),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "${if (card.summoned) "✦ 在场 " else "○ "}${card.name} (#${card.charaNo}) · ${card.title}",
                                        color = if (card.summoned) Color(0xFFD9B664) else Color(0xFFECE8F2),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "称呼：${card.callName} | 好感 ${card.save.favor} · 着装[${card.save.clothingTag}]",
                                        color = Color(0xFF9890A8),
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    SummonPill(
                                        if (card.summoned) "召回" else "召唤",
                                        if (card.summoned) Color(0xFFF472B6) else Color(0xFF34D399),
                                    ) {
                                        // 先乐观更新 UI（下一帧即反馈），落盘交给 IO + Mutex 串行
                                        val toggled = card.copy(summoned = !card.summoned)
                                        val optimistic = latestCards.map { if (it.id == card.id) toggled else it }
                                        onCardsChanged(optimistic)
                                        statusTip =
                                            if (toggled.summoned) {
                                                "已召唤 ${card.name}，后台同步中…"
                                            } else {
                                                "已召回 ${card.name}"
                                            }
                                        scope.launch {
                                            val tip =
                                                ioMutex.withLock {
                                                    withContext(Dispatchers.IO) {
                                                        val saved =
                                                            EraCustomCharaStore.saveCard(
                                                                context,
                                                                gameKeyHint,
                                                                toggled,
                                                            )
                                                        EraCustomCharaStore.syncSummonedToWorkspace(
                                                            context,
                                                            gameKeyHint,
                                                            gameDir,
                                                            saved,
                                                        )
                                                    }
                                                }
                                            statusTip = tip
                                        }
                                    }
                                    SummonPill("编辑CSV", Color(0xFF5CE1E6)) { openCard(card) }
                                    SummonPill("删除", Color(0xFFFF7B92)) {
                                        val targetId = card.id
                                        val targetName = card.name
                                        val optimistic = latestCards.filterNot { it.id == targetId }
                                        onCardsChanged(optimistic)
                                        statusTip = "已删除 $targetName"
                                        scope.launch {
                                            val tip =
                                                ioMutex.withLock {
                                                    withContext(Dispatchers.IO) {
                                                        val saved =
                                                            EraCustomCharaStore.deleteCard(
                                                                context,
                                                                gameKeyHint,
                                                                targetId,
                                                            )
                                                        EraCustomCharaStore.syncSummonedToWorkspace(
                                                            context,
                                                            gameKeyHint,
                                                            gameDir,
                                                            saved,
                                                        )
                                                    }
                                                }
                                            statusTip = tip
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (editorOpen) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xCC07050E))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                        .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFA18122B),
                    border = BorderStroke(0.9.dp, Color(0xFFD9B664)),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("✎ 4级卡片 · 自定义 CSV 与立绘绑定", color = Color(0xFFD9B664), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            SummonPill("收起4级 ✕", Color(0xFFFFB4D2)) { editorOpen = false }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            LabeledInput("名前", nameInput, Modifier.weight(1f)) { nameInput = it }
                            LabeledInput("呼び名", callInput, Modifier.weight(1f)) { callInput = it }
                            LabeledInput("称号", titleInput, Modifier.weight(1f)) { titleInput = it }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            LabeledInput("体力", staminaInput, Modifier.weight(1f)) { staminaInput = it }
                            LabeledInput("気力", energyInput, Modifier.weight(1f)) { energyInput = it }
                            SummonPill("性別:$genderInput", Color(0xFFF472B6)) { genderInput = (genderInput % 3) + 1 }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            SummonPill("刷新模板", Color(0xFFD9B664)) {
                                rawCsvText =
                                    EraCustomCharaStore.buildTemplateCsv(
                                        defaultNo,
                                        nameInput.ifBlank { "旅人" },
                                        callInput.ifBlank { "旅人" },
                                        genderInput,
                                        staminaInput.toIntOrNull() ?: 2200,
                                        energyInput.toIntOrNull() ?: 2000,
                                    )
                            }
                            SummonPill(if (portraitPath != null) "更换立绘 ✓" else "绑定立绘", Color(0xFFA78BFA)) {
                                portraitPicker.launch(arrayOf("image/*"))
                            }
                        }
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(150.dp)
                                    .background(Color(0xCC0B0814), RoundedCornerShape(9.dp))
                                    .padding(8.dp),
                        ) {
                            BasicTextField(
                                value = rawCsvText,
                                onValueChange = { rawCsvText = it },
                                textStyle = TextStyle(color = Color(0xFFECE8F2), fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            SummonPill(if (saving) "保存中…" else "保存并召唤 ✦", Color(0xFF34D399)) {
                                if (saving) return@SummonPill
                                val existing = latestCards.firstOrNull { it.id == editingId }
                                val check = EraCustomCharaStore.validateAndNormalizeCsv(rawCsvText, existing?.charaNo ?: defaultNo)
                                if (!check.valid) {
                                    statusTip = "校验失败：${check.errors.joinToString("；")}"
                                    return@SummonPill
                                }
                                saving = true
                                val snapName = nameInput
                                val snapCall = callInput
                                val snapTitle = titleInput
                                val snapRawCsv = rawCsvText
                                val snapPortrait = portraitPath
                                scope.launch {
                                    try {
                                        val (next, tip) =
                                            ioMutex.withLock {
                                                withContext(Dispatchers.IO) {
                                                    val card =
                                                        if (existing != null) {
                                                            existing.copy(
                                                                charaNo = check.parsedNo ?: existing.charaNo,
                                                                name = check.parsedName ?: snapName,
                                                                callName = check.parsedCallName ?: snapCall,
                                                                title = snapTitle,
                                                                rawCsv = check.normalizedCsv,
                                                                portraitPath = snapPortrait ?: existing.portraitPath,
                                                                summoned = true,
                                                            )
                                                        } else {
                                                            EraCustomCharaStore.createNewCard(
                                                                context,
                                                                gameKeyHint,
                                                                gameDir,
                                                                snapName,
                                                                snapCall,
                                                                snapTitle,
                                                                snapRawCsv,
                                                                snapPortrait,
                                                            ).first
                                                        }
                                                    val saved = EraCustomCharaStore.saveCard(context, gameKeyHint, card)
                                                    val syncMsg =
                                                        EraCustomCharaStore.syncSummonedToWorkspace(
                                                            context,
                                                            gameKeyHint,
                                                            gameDir,
                                                            saved,
                                                        )
                                                    saved to syncMsg
                                                }
                                            }
                                        onCardsChanged(next)
                                        statusTip = tip
                                        editingId = null
                                        editorOpen = false
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
