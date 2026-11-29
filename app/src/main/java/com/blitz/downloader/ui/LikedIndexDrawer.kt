package com.blitz.downloader.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** 点赞浏览控制集中在抽屉内，关闭后不占列表空间。 */
@Composable
internal fun LikedIndexDrawer(
    recovery: com.blitz.downloader.viewmodel.LikedRecoveryState,
    onMatch: (fromBeginning: Boolean) -> Unit, onStop: () -> Unit, onGrant: () -> Unit, onAuthors: (Int) -> Unit,
    onAuthor: (com.blitz.downloader.data.db.IndexedAuthorHint) -> Unit,
    onContinue: () -> Unit,
    onReset: () -> Unit,
) {
    var confirmRestart by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("点赞索引", style = MaterialTheme.typography.headlineSmall)
            Text("继续浏览：回到上次附近，向下滑动自动加载更多。首次使用会从头开始。")
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("继续浏览") }
            Text("关联旧昵称后，再匹配一次就会回查该作者以前的作品。")
            OutlinedButton(onClick = { onMatch(false) }, enabled = !recovery.running, modifier = Modifier.fillMaxWidth()) {
                Text("匹配已索引作品")
            }
            TextButton(onClick = { onMatch(true) }, enabled = !recovery.running, modifier = Modifier.fillMaxWidth()) {
                Text("从头匹配已索引作品")
            }
            val p = recovery.progress
            when {
                recovery.error != null -> Text(recovery.error)
                recovery.running && p == null -> Text("正在准备本地扫描…")
                p?.checking == true -> Text("正在核对重名作品，已检查 ${p.checked} 条")
                p != null && p.total == 0 -> Text("当前索引没有待匹配的作品")
                p != null -> Text("本次已匹配 ${p.processed} / ${p.total} 条，新增 ${p.added}，补全 ${p.updated}，待复核 ${p.review}，作者线索 ${p.hints}")
            }
            if (recovery.running) TextButton(onClick = onStop) { Text("停止匹配") }
            if (recovery.needsGrant) TextButton(onClick = onGrant) { Text("授权下载目录") }
            if (recovery.authors.isNotEmpty()) Text("以下作者有本地文件命中，需从 Posts 核对作品资料。")
            for (author in recovery.authors) {
                TextButton(onClick = { onAuthor(author) }, enabled = author.authorSecUserId.isNotBlank()) {
                    val action = if (author.authorSecUserId.isBlank()) "缺少作者 ID" else "查看 Posts"
                    Text("${author.authorNickname}（${author.works} 条） · $action")
                }
            }
            val pageSize = com.blitz.downloader.viewmodel.LikedRecoveryController.PAGE_SIZE
            Row {
                if (recovery.offset > 0) TextButton(onClick = { onAuthors(recovery.offset - pageSize) }) { Text("上一组作者") }
                if (recovery.more) TextButton(onClick = { onAuthors(recovery.offset + pageSize) }) { Text("下一组作者") }
            }
            OutlinedButton(onClick = { confirmRestart = true }, modifier = Modifier.fillMaxWidth()) { Text("清除浏览缓存") }
            if (confirmRestart) {
                Text("将清除当前用户的点赞浏览缓存和位置，并从头加载。")
                Row {
                    TextButton(onClick = { confirmRestart = false }) { Text("取消") }
                    TextButton(onClick = { confirmRestart = false; onReset() }) { Text("确认清除浏览缓存") }
                }
            }
        }
    }
}
