package com.blitz.downloader.cloud

import android.text.format.Formatter
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun RetentionPanel(store: CloudStore, enabled: Boolean, lastSuccess: Long, setBusy: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var job by remember { mutableStateOf<Job?>(null) }
    var report by remember(lastSuccess) { mutableStateOf<RetentionReport?>(null) }
    var page by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }
    var message by remember(lastSuccess) { mutableStateOf("") }
    if (job == null) {
        TextButton(enabled = enabled,onClick = {
            report = null
            message = "正在读取版本目录…"
            progress = 0f
            page = 0
            setBusy(true)
            job = scope.launch {
                try {
                    report = store.previewRetention { done,total ->
                        progress = done.toFloat() / total
                        message = "正在核对版本和文件 $done/$total"
                    }
                    message = ""
                } catch (e: CancellationException) {
                    message = "清理预览已取消"
                    throw e
                } catch (e: Exception) {
                    message = "未完成清理预览 · " + e.display()
                } finally {
                    job = null
                    setBusy(false)
                }
            }
        }) { Text("清理预览") }
    } else {
        LinearProgressIndicator(progress = { progress },modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { job?.cancel() }) { Text("取消预览") }
    }
    if (message.isNotEmpty()) Text(message,style = MaterialTheme.typography.bodyMedium)
    report?.let { result ->
        fun size(bytes: Long) = Formatter.formatFileSize(context,bytes)
        fun summary(title: String, files: List<Candidate>) =
            title + " · " + files.size + " 个文件 · " + size(files.sumOf { it.bytes })
        val files = remember(result) { result.history + result.incomplete }
        Text(summary("预计可清理",files),style = MaterialTheme.typography.titleMedium)
        Text(summary("退役旧恢复点后",result.history))
        Text(summary("超期未完成上传",result.incomplete))
        Hint("只读估算 · " + date(result.scannedAt) + "。没有删除文件。旧版本仍需这些文件才能完整恢复，请勿手动删除。")
        Hint("保护最近七天每天最后一版、最新版本、最近的数据库和依赖，共 " + result.kept +
            " 个版本。原件、封面、索引和完成标记不计入。跳过 " + result.skipped + " 个待续传、未满七天或信息不全的目录。")
        val pages = (files.size + 5) / 6
        files.drop(page * 6).take(6).forEach { file ->
            Text(file.reason + " · " + size(file.bytes),style = MaterialTheme.typography.bodyMedium)
            Hint(file.path)
        }
        if (pages > 1) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = page > 0,onClick = { page-- }) { Text("上一页") }
            Text((page+1).toString() + " / " + pages)
            TextButton(enabled = page+1 < pages,onClick = { page++ }) { Text("下一页") }
        }
        TextButton(onClick = { report = null }) { Text("收起清理预览") }
    }
}
