@file:Suppress(
    "FunctionNaming",
    "MagicNumber",
    "TooGenericExceptionCaught",
    "LongMethod",
    "CyclomaticComplexMethod",
    "LongParameterList",
    "TooManyFunctions",
)

package com.mistbell.tavern.v3.feature.era

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mistbell.tavern.v3.ui.tavern.TavernPalette

@Composable
internal fun EraCommandInput(
    numericOnly: Boolean,
    placeholder: String? = null,
    onSend: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    val submit = {
        onSend(text)
        text = ""
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xF2150C22))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            if (text.isEmpty()) {
                Text(
                    text = placeholder ?: if (numericOnly) "输入数字" else "输入文字或指令",
                    color = TavernPalette.TextTertiary,
                    fontSize = 12.sp,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = TextStyle(color = TavernPalette.TextPrimary, fontSize = 12.sp),
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = if (numericOnly) KeyboardType.Number else KeyboardType.Text,
                        imeAction = ImeAction.Send,
                    ),
                keyboardActions =
                    KeyboardActions(
                        onDone = { submit() },
                        onGo = { submit() },
                        onSend = { submit() },
                        onNext = { submit() },
                    ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        Surface(
            modifier = Modifier.height(30.dp).clickable { submit() },
            shape = RoundedCornerShape(10.dp),
            color = Color(0xFFD9B664),
        ) {
            Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Text("发送", color = Color(0xFF140E22), fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
