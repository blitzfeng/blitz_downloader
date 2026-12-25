package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.core.designsystem.BlitzSpacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayCountSheet(current: PlayCount, save: (PlayCount) -> Unit, close: () -> Unit) {
    val choices = listOf(PlayCount(1), PlayCount(3), PlayCount(5), PlayCount.unlimited)
    var custom by rememberSaveable { mutableStateOf(current !in choices) }
    var input by rememberSaveable { mutableStateOf(if (custom) current.times.toString() else "") }
    var preset by rememberSaveable { mutableStateOf(current.times) }
    val result = if (custom) PlayCount.custom(input) else PlayCount(preset)
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        val focus = LocalFocusManager.current
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = BlitzSpacing.content)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                Text("每条播放次数", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("包含首次播放，调整后从本遍结束时生效。", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                    verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                    for (count in choices) {
                        FilterChoice(count.label, !custom && result == count) {
                            custom = false
                            input = ""
                            preset = count.times
                            focus.clearFocus()
                        }
                    }
                }
                OutlinedTextField(input, {
                    input = it
                    custom = true
                }, Modifier.fillMaxWidth().testTag("play-count-input"),
                    label = { Text("自定义（1–99 遍）") }, singleLine = true, isError = result == null,
                    supportingText = { if (result == null) Text("请输入 1 到 99 的整数") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }))
            }
            Row(Modifier.fillMaxWidth().padding(bottom = BlitzSpacing.inline), horizontalArrangement = Arrangement.End) {
                TextButton(close) { Text("取消") }
                TextButton({ result?.let(save); close() }, enabled = result != null) { Text("确定") }
            }
        }
    }
}
