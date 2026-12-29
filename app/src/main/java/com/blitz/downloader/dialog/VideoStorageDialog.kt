package com.blitz.downloader.dialog

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.ui.VideoPlaceBadge
import com.blitz.downloader.ui.VideoPlaceBadgeSize
import com.blitz.downloader.cloud.*
import kotlinx.coroutines.*

class VideoStorageDialog : ComposeDialogFragment() {
    @Composable override fun DialogContent() {
        val ids = requireArguments().getLongArray("ids")?.toList().orEmpty()
        val restore = requireArguments().getBoolean("restore")
        val app = requireActivity().application as BlitzApp
        val scope = rememberCoroutineScope()
        var preview by remember { mutableStateOf<VideoBatch?>(null) }
        var finished by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("") }
        val action = if (restore) "回存到手机" else "释放手机空间"
        suspend fun run(confirmed: VideoBatch?) {
            busy = true
            isCancelable = confirmed == null
            try {
                status = "正在核对备份版本…"
                val batch = VideoStorage(app).run(confirmed?.ready?.map { it.row } ?: ids,restore,confirmed?.ready) { i,n ->
                    status = (if (confirmed == null) "正在核对" else "正在处理") + " $i / $n"
                }
                preview = batch.copy(skipped = confirmed?.skipped.orEmpty() + batch.skipped)
                finished = confirmed != null
                status = if (finished) "已完成" else "已核对"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                preview = null
                status = (e as? Problem)?.reason ?: "未能完成核对，请检查网络和权限"
            } finally {
                busy = false
                isCancelable = true
                if (confirmed != null && isAdded) parentFragmentManager.setFragmentResult("videoStorage",bundleOf())
            }
        }
        Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ids.isEmpty()) {
                Text("存储位置",style = MaterialTheme.typography.titleLarge)
                val target = BackupPolicy.selected(app)
                val progress by app.videoIndexFor(target).history.progress.collectAsState()
                Text("当前备份目标 · ${target.title}",style = MaterialTheme.typography.bodyMedium)
                if (target == BackupTarget.HOME) {
                    Text("已备份按家庭 NAS 记录显示。仅云端、释放和回存仍使用 VPS。",style = MaterialTheme.typography.bodySmall)
                }
                Column {
                    for (i in -1..VideoPlace.values().lastIndex) {
                        val place = VideoPlace.values().getOrNull(i)
                        val selected = i == requireArguments().getInt("selected")
                        TextButton(modifier = Modifier.fillMaxWidth(),onClick = {
                            parentFragmentManager.setFragmentResult("videoStorage",bundleOf("filter" to i))
                            dismiss()
                        }) {
                            if (place != null) VideoPlaceBadge(place,describe = false) else Spacer(Modifier.size(VideoPlaceBadgeSize))
                            Spacer(Modifier.width(12.dp))
                            Text(place?.label ?: "全部",Modifier.weight(1f))
                            if (selected) Text("✓")
                        }
                    }
                }
                HorizontalDivider()
                if (progress.running) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (progress.message.isNotEmpty()) Text(progress.message,style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !progress.running,onClick = { app.checkVideoHistory(force = true, target = target) }) {
                    Text("核对历史备份")
                }
                return@Column
            }
            LaunchedEffect(Unit) { run(null) }
            Text(action,style = MaterialTheme.typography.titleLarge)
            Text("已选 ${ids.size} 条 · $status")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val result = preview
            if (!busy && result != null) {
                Text("${result.ready.size} 条 · ${Formatter.formatFileSize(app,result.bytes)}，跳过 ${result.skipped.size} 条")
                if (!finished && result.ready.isNotEmpty()) {
                    Text(if (restore) "下载并校验原件，保留已有同名文件。" else
                        "仅移除以下视频的手机原件，保留封面、标签和所有关联记录。网盘可能成为唯一副本，建议另留备份。")
                    result.ready.forEach { Text(it.link.path.substringAfterLast('/'),style = MaterialTheme.typography.bodySmall) }
                }
                result.skipped.forEach { Text(it,style = MaterialTheme.typography.bodySmall) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isCancelable) TextButton(onClick = { dismiss() }) { Text(if (finished) "完成" else "关闭") }
                if (!busy && !finished && result?.ready?.isNotEmpty() == true) {
                    Button(onClick = { if (!busy) scope.launch { run(result) } }) {
                        Text(if (restore) "确认回存" else "确认释放")
                    }
                }
            }
        }
    }
}
