package com.blitz.downloader.activity

import com.blitz.downloader.model.ThresholdBasis
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.blitz.downloader.data.CheckedFrame
import com.blitz.downloader.util.FrameIssue
import com.blitz.downloader.viewmodel.FrameCheckState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun CheckedFrame.caption() = buildString {
    append("${sample.tagName} · ${sample.label}")
    image?.estimatedMs?.let { append(" · ${frameTime(it)}") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ThresholdFrameCheck(
    state: FrameCheckState,
    currentTag: String?,
    busy: Boolean,
    check: (Boolean) -> Unit,
    remove: (Set<String>) -> Unit,
) {
    val rows = state.rows
    val scanning = state.progress.isNotEmpty()

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        val all = state.tagId == null
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (currentTag != null) FilterChip(!all, { check(false) }, enabled = !busy && all && !scanning,
                label = { Text("当前 · $currentTag") })
            FilterChip(all, { check(true) }, enabled = !busy && !all && !scanning, label = { Text("全部标签") })
            if (!scanning) TextButton(enabled = !busy, onClick = { check(all) }) { Text("重新检查") }
        }
        if (scanning) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(state.progress, Modifier.padding(vertical = 12.dp))
            Text("仅在本机检查。返回可停止，不会删除图片。")
            return@Column
        }
        if (rows.isEmpty()) {
            Text(state.result ?: "没有已保存的门槛样例。可切换标签或返回编辑样例。", Modifier.padding(vertical = 12.dp))
            return@Column
        }
        val items = remember(rows) {
            rows.map { row ->
                val usage = when {
                    row.ordinary && row.comparison -> "普通分析、新优选"
                    row.ordinary -> "普通分析"
                    else -> "新优选"
                }
                ImageCheckItem(row.id, row.caption(), ThresholdBasis.describe(row.sample.reason),
                    (if (row.selection?.pinned == null) "自动选图" else "手动指定") + " · " + usage,
                    row.issues, row.removable) { row.image?.jpegBytes }
            }
        }
        ImageCheckResults(items, busy, history = false, remove = remove)
    }
}

internal class ImageCheckItem(
    val id: String,
    val caption: String,
    val description: String,
    val usage: String,
    val issues: Set<FrameIssue>,
    val removable: Boolean,
    val read: () -> ByteArray?,
)

@Composable
private fun CheckImage(row: ImageCheckItem, description: String, modifier: Modifier) {
    val bytes by produceState<ByteArray?>(null, row) {
        value = withContext(Dispatchers.IO) { row.read() } ?: byteArrayOf()
    }
    val content = bytes
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            content == null -> CircularProgressIndicator(Modifier.size(20.dp))
            content.isEmpty() -> Text("图片已变化，请重新检查", style = MaterialTheme.typography.bodySmall)
            else -> AsyncImage(content, description, Modifier.fillMaxWidth())
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.ImageCheckResults(
    rows: List<ImageCheckItem>, busy: Boolean, history: Boolean, remove: (Set<String>) -> Unit,
) {
    var selected by remember(rows) { mutableStateOf(emptySet<String>()) }
    var filter by remember(rows) { mutableStateOf<FrameIssue?>(null) }
    var preview by remember(rows) { mutableStateOf<ImageCheckItem?>(null) }
    var confirm by remember(rows) { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(filter) { list.scrollToItem(0) }
    val shown = remember(rows, filter) { rows.filter { filter == null || filter in it.issues } }
    LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            val failed = rows.count { !it.removable }
            Text("已检查 ${rows.size - failed} 张 · ${rows.count { it.removable && it.issues.isNotEmpty() }} 张待核对",
                style = MaterialTheme.typography.titleMedium)
            Text("点图片放大。场景差异只是线索，请对照标签判断。可疑图排在前面，未标记的也可勾选。",
                style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(filter == null, { filter = null }, label = { Text("全部") })
                for (issue in FrameIssue.entries) {
                    val count = rows.count { issue in it.issues }
                    FilterChip(filter == issue, { filter = if (filter == issue) null else issue },
                        enabled = count > 0, label = { Text("${issue.title} $count") })
                }
            }
            if (failed > 0) Text("有 $failed 项无法检查，不能勾选。", style = MaterialTheme.typography.bodySmall)
        }
        items(shown, key = { it.id }) { row ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(row.caption, style = MaterialTheme.typography.titleSmall)
                    Text(row.description, style = MaterialTheme.typography.bodyMedium)
                    if (row.removable) {
                        Text(row.usage, style = MaterialTheme.typography.bodySmall)
                        CheckImage(row, "放大查看${row.caption}",
                            Modifier.fillMaxWidth().height(190.dp).clickable { preview = row })
                    }
                    row.issues.forEach { issue ->
                        val explanation = if (history && issue == FrameIssue.MISSING) "参考图片缺失或无法解码" else issue.explanation
                        Text("${issue.title} · $explanation", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (row.issues.isEmpty()) Text("未发现明显问题", style = MaterialTheme.typography.bodySmall)
                    if (row.removable) {
                        val checked = row.id in selected
                        Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                            selected = if (it) selected + row.id else selected - row.id
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, null, Modifier.padding(12.dp))
                            Text("选入待删除列表")
                        }
                    }
                }
            }
        }
    }
    Text("切换问题类型会保留勾选。切换检查范围或重新检查会清空勾选。",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { selected = emptySet() }, enabled = !busy && selected.isNotEmpty()) { Text("清空勾选") }
        Button(onClick = { confirm = true }, enabled = !busy && selected.isNotEmpty()) {
            Text("核对待删除图片（${selected.size}）")
        }
    }
    preview?.let { row ->
        Dialog(onDismissRequest = { preview = null }) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(14.dp).verticalScroll(rememberScrollState())) {
                    Text(row.caption)
                    CheckImage(row, "参考图大图", Modifier.fillMaxWidth().heightIn(max = 480.dp))
                    Text(row.description)
                    TextButton(onClick = { preview = null }) { Text("关闭预览") }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(if (history) "从历史参考中删除 ${selected.size} 张图？" else "删除选中的 ${selected.size} 张门槛图？") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    if (history) {
                        Text("本机今后的普通分析不再附带这些历史参考图。同一作品共用这张图的反馈都会保留文字。")
                        Text("保留原图文件、视频、标签、学习记录和历史诊断。整条案例的参考资格不变。")
                    } else {
                        Text("将清除对应缓存和命中的手选时间。以后自动选图会跳过这些画面，找不到替代图时需手动指定。")
                        Text("保留视频、样例理由、标签、学习记录、历史诊断和已固定的优选图片。")
                    }
                }
                items(rows.filter { it.id in selected }, key = { it.id }) { row ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CheckImage(row, row.caption, Modifier.size(60.dp))
                        Text(row.caption, Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = { confirm = false; remove(selected) }, enabled = !busy) {
                Text("确认删除", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
