package com.blitz.downloader.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.blitz.downloader.data.UnmatchedDeletion

@Composable
internal fun UnmatchedActions(label: String, key: String, enabled: Boolean, open: () -> Unit, delete: () -> Unit,
                              attach: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        TextButton(onClick = open, enabled = enabled, modifier = Modifier.weight(1f)) { Text(label) }
        if (attach != null) TextButton(onClick = attach, enabled = enabled) { Text("补充链接") }
        UnmatchedDeleteButton(key, enabled, delete)
    }
}

@Composable
internal fun UnmatchedDeleteButton(key: String, enabled: Boolean, delete: () -> Unit) {
    TextButton(onClick = delete, enabled = enabled, modifier = Modifier.testTag("delete-unmatched-$key")) {
        Text("删除", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun UnmatchedDeletionDialog(plan: UnmatchedDeletion, enabled: Boolean,
                                    preview: (String, String) -> Unit, cancel: () -> Unit, confirm: () -> Unit) {
    val deletesFile = plan is UnmatchedDeletion.Local && plan.digest != null
    AlertDialog(onDismissRequest = { if (enabled) cancel() },
        title = { Text(if (deletesFile) "永久删除这个文件？" else "移除这条未匹配记录？") },
        text = {
            Column {
                when (plan) {
                    is UnmatchedDeletion.Local -> {
                        Text(plan.file.logicalPath)
                        if (deletesFile) {
                            val size = Formatter.formatFileSize(LocalContext.current, plan.file.size)
                            Text("将删除上面的单个文件（$size）及其扫描记录。此操作无法撤销。")
                            TextButton(enabled = enabled, onClick = { preview(plan.file.kind, plan.file.logicalPath) }) {
                                Text(if (plan.file.kind == "VIDEO") "播放视频核对" else "查看图片核对")
                            }
                        } else Text("已核实该文件已不存在，将移除扫描记录。")
                    }
                    is UnmatchedDeletion.Remote -> {
                        Text("作品 ID · ${plan.candidate.awemeId}")
                        Text("此作品只有远端资料，将从本次扫描中移除这条记录。")
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = enabled, onClick = confirm) {
            Text(if (deletesFile) "确认永久删除" else "确认移除记录", color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(enabled = enabled, onClick = cancel) { Text("取消") } })
}
