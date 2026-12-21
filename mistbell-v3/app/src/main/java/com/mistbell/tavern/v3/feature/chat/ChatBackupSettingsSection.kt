package com.mistbell.tavern.v3.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernPill

@Suppress("FunctionNaming")
@Composable
internal fun ChatBackupSettingsSection(
    onExport: () -> Unit,
    onRestore: () -> Unit,
    canRestore: Boolean,
    statusMessage: String,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(
            text = "备份与恢复",
            color = TavernPalette.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TavernPill(label = "导出备份", filled = true, onClick = onExport)
            TavernPill(label = "恢复备份", enabled = canRestore, onClick = onRestore)
        }
        Text(
            text = "备份包含聊天记录、会话列表、记忆、世界书、角色卡和设置；不包含模型文件与 API 密钥。",
            color = TavernPalette.TextTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        if (statusMessage.isNotBlank()) {
            Text(
                text = statusMessage,
                color = TavernPalette.PurpleSoft,
                fontSize = 12.sp,
            )
        }
    }
}
