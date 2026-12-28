package com.blitzfeng.blitztransfer.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitztransfer.R
import com.blitzfeng.blitztransfer.data.DocumentItem
import com.blitzfeng.blitztransfer.viewmodel.Browser
import com.blitzfeng.blitztransfer.viewmodel.Progress
import com.blitzfeng.blitztransfer.viewmodel.State
import com.blitzfeng.blitztransfer.viewmodel.TransferViewModel
import com.blitzfeng.core.designsystem.BlitzSpacing as Space
import com.blitzfeng.blitztransfer.data.ReceivedFile
import com.blitzfeng.blitztransfer.data.DOWNLOAD_PATH

@Composable
private fun size(bytes: Long) = if (bytes < 0) "大小未知" else Formatter.formatFileSize(LocalContext.current, bytes)

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(Space.content), verticalArrangement = Arrangement.spacedBy(Space.cardGap),
            horizontalAlignment = Alignment.CenterHorizontally, content = content)
    }
}

@Composable
fun TransferScreen(state: State, model: TransferViewModel, scan: () -> Unit, receive: () -> Unit,
                   pick: (Boolean) -> Unit, open: (ReceivedFile) -> Unit) {
    Scaffold { insets ->
        Column(Modifier.padding(insets).fillMaxSize().padding(horizontal = Space.content)) {
            if (state.browser != null) {
                Directory(state.browser, state.queue, model)
                return@Column
            }
            Row(Modifier.fillMaxWidth().padding(vertical = Space.inline),
                verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_transfer), null, Modifier.size(32.dp))
                Spacer(Modifier.width(Space.inline))
                Text("闪传", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (state.active) {
                    TextButton({ model.disconnect() }) {
                        Text(if (state.progress != null) "停止传输并断开" else if (state.connected) "断开连接" else "取消连接")
                    }
                } else {
                    SingleChoiceSegmentedButtonRow {
                        listOf("发送", "接收").forEachIndexed { index, label ->
                            SegmentedButton(state.receiving == (index == 1), { model.role(index == 1) },
                                SegmentedButtonDefaults.itemShape(index, 2)) { Text(label) }
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth >= 640.dp && maxWidth > maxHeight
                val compact = maxHeight < 340.dp
                val codeSize = (maxHeight - 112.dp).coerceIn(164.dp, 288.dp)
                val connect: @Composable () -> Unit = {
                    Panel {
                        val title = when {
                            state.connected -> if (state.receiving) "已连接 · 接收端" else "已连接 · 发送端"
                            state.qr != null -> "请用发送端扫码"
                            state.active -> "正在建立连接…"
                            state.receiving -> "接收文件"
                            else -> "发送文件"
                        }
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        when {
                            state.progress != null -> TransferProgress(state.progress, state.receiving)
                            state.connected -> Hint(if (state.receiving) "等待对方发送文件" else "选择文件后点击发送，可继续添加")
                            state.qr != null -> {
                                Image(state.qr.asImageBitmap(), "接收二维码", Modifier.size(codeSize),
                                    filterQuality = FilterQuality.None)
                                Hint("同一局域网内有效 · 3 分钟后过期")
                            }
                            state.active -> CircularProgressIndicator()
                            else -> {
                                if (state.message == null) {
                                    Image(painterResource(R.drawable.devices), null,
                                        Modifier.height(if (compact) 64.dp else 88.dp))
                                }
                                Text(if (state.receiving) "连接同一 Wi-Fi 或手机热点后，生成二维码" else
                                    "连接同一 Wi-Fi 或手机热点后，扫描接收端二维码",
                                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                                Button(if (state.receiving) receive else scan,
                                    Modifier.fillMaxWidth().heightIn(min = Space.touchTarget)) {
                                    Text(if (state.receiving) "生成接收码" else "扫码连接")
                                }
                            }
                        }
                        state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 3,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onPrimaryContainer) }
                    }
                }
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.content)) {
                        Column(Modifier.weight(0.9f).verticalScroll(rememberScrollState()).padding(bottom = Space.content)) {
                            connect()
                        }
                        FileList(Modifier.weight(1.1f), state, model, pick, open, null)
                    }
                } else {
                    FileList(Modifier, state, model, pick, open, connect)
                }
            }
        }
    }
}

@Composable
private fun TransferProgress(progress: Progress, receiving: Boolean) {
    val file = progress.file
    Text(if (receiving) "正在接收" else "正在发送  ${progress.index} / ${progress.total}",
        style = MaterialTheme.typography.labelLarge)
    Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (file.size > 0) LinearProgressIndicator({ progress.bytes.toFloat() / file.size }, Modifier.fillMaxWidth())
    else LinearProgressIndicator(Modifier.fillMaxWidth())
    Hint("${size(progress.bytes)} / ${size(file.size)}")
}

@Composable
private fun FileList(modifier: Modifier, state: State, model: TransferViewModel, pick: (Boolean) -> Unit,
                     open: (ReceivedFile) -> Unit, connection: (@Composable () -> Unit)?) {
    Column(modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = Space.content),
            verticalArrangement = Arrangement.spacedBy(Space.cardGap)) {
            if (connection != null) item { connection() }
            if (state.receiving) received(state.received, open)
            else {
                item {
                    Panel {
                        Text("待发送 · ${state.queue.size}", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium)
                        if (state.progress == null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(Space.inline)) {
                                OutlinedButton({ pick(false) }, Modifier.weight(1f)) { Text("选择文件") }
                                OutlinedButton({ pick(true) }, Modifier.weight(1f)) { Text("浏览目录") }
                            }
                        }
                        if (state.queue.isEmpty()) Hint("支持多选，也可以从相册或文件管理器分享至闪传")
                    }
                }
                items(state.queue, key = { it.uri.toString() }) { item ->
                    FileRow(item.name, size(item.size)) {
                        TextButton({ model.toggle(item) }, enabled = state.progress == null) { Text("移除") }
                    }
                }
            }
        }
        if (!state.receiving && state.queue.isNotEmpty() && state.progress == null) {
            Button(model::send, Modifier.padding(vertical = Space.inline).fillMaxWidth().heightIn(min = Space.touchTarget),
                enabled = state.connected) {
                Text(if (state.connected) "发送 ${state.queue.size} 个文件" else "连接后可发送 ${state.queue.size} 个文件")
            }
        }
    }
}

private fun LazyListScope.received(files: List<ReceivedFile>, open: (ReceivedFile) -> Unit) {
    item {
        Panel {
            Text("收件箱 · ${files.size}", Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium)
            Hint("保存位置 · $DOWNLOAD_PATH")
            if (files.isNotEmpty()) Hint("请仅安装可信来源的 APK。")
        }
    }
    items(files, key = { it.uri.toString() }) { file ->
        FileRow(file.name, size(file.size) + if (file.privateCopy) " · 旧版应用内文件" else "") {
            TextButton({ open(file) }) { Text(if (file.name.endsWith(".apk", true)) "打开安装包" else "打开") }
        }
    }
}

@Composable
private fun FileRow(name: String, detail: String, modifier: Modifier = Modifier, action: @Composable () -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(Space.content), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.inline)) {
            Column(Modifier.weight(1f)) {
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Hint(detail)
            }
            action()
        }
    }
}

@Composable
private fun Directory(browser: Browser, queue: List<DocumentItem>, model: TransferViewModel) {
    val back = { model.browse(browser.path.dropLast(1)) }
    BackHandler(onBack = back)
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(back) { Text(if (browser.path.size == 1) "返回" else "上一级") }
        Text(browser.path.last().name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton({ model.browse(emptyList()) }) { Text("完成 (${queue.size})") }
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(Space.cardGap)) {
        val entries = browser.entries
        if (entries == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (entries.isEmpty()) item { Hint("此目录为空") }
        else items(entries, key = { it.uri.toString() }) { item ->
            FileRow(item.name, if (item.folder) "文件夹" else size(item.size), Modifier.clickable {
                if (item.folder) model.browse(browser.path + item) else model.toggle(item)
            }) {
                if (item.folder) Text("进入", color = MaterialTheme.colorScheme.primary)
                else Checkbox(queue.any { it.uri == item.uri }, onCheckedChange = null)
            }
        }
    }
}
