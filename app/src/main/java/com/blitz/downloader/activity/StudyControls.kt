package com.blitz.downloader.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser

@Composable
internal fun StudyGroupCheck(
    title: String, selected: Int, total: Int, enabled: Boolean, onChange: (Boolean) -> Unit,
) {
    val state = when {
        selected == 0 -> ToggleableState.Off
        selected == total -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val active = enabled && total > 0
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).triStateToggleable(
            state = state, enabled = active, role = Role.Checkbox,
            onClick = { onChange(state != ToggleableState.On) },
        ).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TriStateCheckbox(state = state, onClick = null, enabled = active)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            val action = if (state == ToggleableState.On) "取消全选" else "全选本组"
            Text("已选 $selected/$total · $action", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun StudyCheck(title: String, detail: String, selected: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Surface(shape=MaterialTheme.shapes.large,
        color=if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().toggleable(selected,enabled,Role.Checkbox,onValueChange=onChange)
            .padding(horizontal=14.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically) {
            Checkbox(selected,onCheckedChange=null,enabled=enabled)
            Column(Modifier.padding(start=14.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Text(title,style=MaterialTheme.typography.titleSmall)
                Text(detail,style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun TaskRow(title: String, status: String, open: () -> Unit) {
    val failed = status in setOf("FAILED","INTERRUPTED","STALE")
    val palette = MaterialTheme.colorScheme
    OutlinedCard(onClick=open,modifier=Modifier.fillMaxWidth(),shape=MaterialTheme.shapes.large) {
        Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
            Surface(shape=MaterialTheme.shapes.medium,
                color=if (failed) palette.errorContainer else palette.secondaryContainer) {
                Text(if (status == "STALE") "已过期" else statusText(status),
                    Modifier.padding(horizontal=10.dp,vertical=6.dp),style=MaterialTheme.typography.labelMedium)
            }
        }
    }
}

// 历史诊断中的原始响应和请求参数不能直接显示。
internal fun learningDiagnostics(log: String): List<String> {
    if (!log.startsWith("[")) return listOf(log.take(4000))
    return runCatching {
        JsonParser.parseString(log).asJsonArray.map { entry ->
            val obj = entry.asJsonObject
            fun field(key: String) = obj.get(key)?.takeIf { it.isJsonPrimitive }?.asString
            val usage = field("usage")?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
            val input = usage?.get("input_tokens") ?: usage?.get("promptTokenCount")
            val output = usage?.get("output_tokens") ?: usage?.get("candidatesTokenCount")
            listOfNotNull(field("phase"),field("node"),field("model"),field("elapsedMs")?.let { "$it ms" },
                if (input != null || output != null) "Token 输入 ${input ?: "未知"} / 输出 ${output ?: "未知"}" else null,
                field("failureDetail") ?: field("errorType") ?: "完成").joinToString(" · ")
        }
    }.getOrDefault(listOf("无可用记录"))
}
