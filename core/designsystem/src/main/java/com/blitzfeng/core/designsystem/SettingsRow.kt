package com.blitzfeng.core.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 传入 selected 时整行作为单选项，按钮只展示状态，避免出现两个焦点和重复点击。 */
@Composable
fun SettingsRow(
    title: String,
    summary: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val action = if (selected == null) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    } else {
        Modifier.selectable(selected, enabled, Role.RadioButton, onClick = onClick)
    }
    val disabledColor = colors.onSurface.copy(alpha = 0.38f)
    Row(
        modifier.fillMaxWidth()
            .sizeIn(minWidth = BlitzSpacing.touchTarget, minHeight = BlitzSpacing.touchTarget)
            .then(action)
            .padding(horizontal = BlitzSpacing.content, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title, style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.onSurface else disabledColor,
            )
            Text(
                summary, modifier = Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodySmall, fontSize = 13.sp,
                color = if (enabled) colors.onSurfaceVariant else disabledColor,
            )
        }
        if (selected != null) {
            RadioButton(
                selected = selected,
                enabled = enabled,
                onClick = null,
                modifier = Modifier.padding(start = BlitzSpacing.inline),
            )
        }
    }
}
