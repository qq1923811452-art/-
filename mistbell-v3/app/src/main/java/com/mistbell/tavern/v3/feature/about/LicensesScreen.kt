package com.mistbell.tavern.v3.feature.about

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernGlassCard
import com.mistbell.tavern.v3.ui.tavern.TavernPalette
import com.mistbell.tavern.v3.ui.tavern.TavernSubScreenScaffold
import com.mistbell.tavern.v3.ui.tavern.rememberTavernScrollState

/** Shows the bundled third-party notices so license obligations stay reachable in the app. */
@Suppress("FunctionNaming")
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val text =
        remember {
            runCatching {
                context.assets.open("THIRD_PARTY_NOTICES.md").bufferedReader().use { it.readText() }
            }.getOrDefault("未找到许可文件。")
        }
    TavernSubScreenScaffold(
        title = "开源许可与第三方声明",
        onBack = onBack,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberTavernScrollState("licenses"))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .padding(bottom = 24.dp),
        ) {
            TavernGlassCard(Modifier.fillMaxWidth()) {
                Text(
                    text = text,
                    color = TavernPalette.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}
