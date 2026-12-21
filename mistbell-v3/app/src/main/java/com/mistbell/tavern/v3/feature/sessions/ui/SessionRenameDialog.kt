package com.mistbell.tavern.v3.feature.sessions.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.feature.sessions.SessionStore
import com.mistbell.tavern.v3.ui.tavern.TavernDialog
import com.mistbell.tavern.v3.ui.tavern.TavernDialogActions
import com.mistbell.tavern.v3.ui.tavern.TavernDialogTitle
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernShape
import com.mistbell.tavern.v3.ui.tavern.tavernTextFieldColors

@Suppress("FunctionNaming")
@Composable
fun SessionRenameDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var title by remember(initialTitle) { mutableStateOf(initialTitle.take(SessionStore.MAX_TITLE_CHARS)) }
    val normalizedTitle = title.trim()
    TavernDialog(onDismissRequest = onDismiss) {
        TavernDialogTitle(title = "重命名对话")
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(SessionStore.MAX_TITLE_CHARS) },
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            label = { Text("对话标题") },
            singleLine = true,
            colors = tavernTextFieldColors(),
            shape = TavernShape.CardSmall,
            supportingText = {
                Text(
                    "${title.length}/${SessionStore.MAX_TITLE_CHARS}",
                    color = TavernPalette.TextTertiary,
                    fontSize = 11.sp,
                )
            },
        )
        TavernDialogActions(
            confirmLabel = "确认",
            onConfirm = {
                if (normalizedTitle.isNotEmpty()) onConfirm(normalizedTitle)
            },
            onDismiss = onDismiss,
            confirmEnabled = normalizedTitle.isNotEmpty(),
        )
    }
}
