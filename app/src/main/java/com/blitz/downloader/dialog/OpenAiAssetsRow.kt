package com.blitz.downloader.dialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blitz.downloader.ui.SettingsRow
import com.blitz.downloader.data.AssetPanel
import com.blitz.downloader.data.OpenAiAssets
import com.blitz.downloader.llm.AiAnalysisLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OpenAiAssetsRow(assets: com.blitz.downloader.data.CloudActions = OpenAiAssets.get(LocalContext.current)) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var panel by remember { mutableStateOf<AssetPanel?>(null) }
    var show by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    fun run(label: String, action: suspend () -> AssetPanel) {
        if (busy.isNotEmpty()) return
        busy = label
        error = ""
        scope.launch {
            try { panel = action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "操作未完成，请刷新核对最新资料或检查 OpenAI 配置。" }
            finally { busy = "" }
        }
    }
    DisposableEffect(lifecycle) {
        val listener = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle.addObserver(listener)
        onDispose { lifecycle.removeObserver(listener) }
    }
    LaunchedEffect(revision) { run("正在核对本地资料") { assets.panel(cleanup = true) } }
    SettingsRow("OpenAI 云端资料管理", busy.ifEmpty { error.ifEmpty { panel?.summary ?: "查看资料" } }) {
        show = true
        run("正在核对本地资料") { assets.panel() }
    }
    if (!show) return
    val logs by AiAnalysisLogStore.logs.collectAsState()
    val idle = busy.isEmpty()
    AlertDialog(onDismissRequest = { show = false }, title = { RoundedDialogTitle("OpenAI 云端资料管理") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!idle) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(busy) }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                Text("文字随分析更新。未同步的图片仍会随请求发送。",style=MaterialTheme.typography.bodyMedium)
                Surface(shape=MaterialTheme.shapes.medium,color=MaterialTheme.colorScheme.primaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        Text("最近一次缓存用量",style=MaterialTheme.typography.titleSmall)
                        Text(logs.firstNotNullOfOrNull { it.openAiUsage.lastOrNull() }?.describe() ?: "本次运行暂无 OpenAI 缓存统计",
                            style=MaterialTheme.typography.bodyMedium)
                        Text("文件已同步不代表缓存命中",style=MaterialTheme.typography.bodySmall)
                    }
                }
                panel?.let { p ->
                    val state = p.ledger
                    HorizontalDivider()
                    Text(if (p.changes.isEmpty()) "已查看最新资料" else "有 ${p.changes.size} 项变更", style = MaterialTheme.typography.titleMedium)
                    p.changes.forEach { Text(it) }
                    if (p.changes.isNotEmpty()) TextButton(enabled = idle, onClick = {
                        run("更新提醒") { assets.panel(acknowledge = true) }
                    }) { Text("标为已读") }
                    val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    HorizontalDivider()
                    Text("样例视频 · ${p.mainVideos.size} 个", style = MaterialTheme.typography.titleMedium)
                    Text("仅显示当前账号在本机登记的副本。学习按勾选上传，自动复核只对照两条主样例。")
                    p.mainVideos.forEach { file ->
                        val label = p.videoLabel(file)
                        AssetCard {
                            Text(label, style = MaterialTheme.typography.titleSmall)
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text(file.remote.expires?.let { "到期 " + format.format(Date(it * 1000)) }
                                    ?: "长期保存", Modifier.weight(1f))
                                TextButton(enabled = idle, onClick = {
                                    confirm = "移除「$label」的云端视频？所有引用它的样例都会停止复用。本地视频、样例、规则和参考图都会保留。下次已授权的学习或自动复核需要时会重新上传。" to {
                                        run("等待在用任务结束并移除视频") {
                                            assets.removeVideo(file)
                                            assets.panel()
                                        }
                                    }
                                }) { Text("移除云端视频") }
                            }
                        }
                    }
                    HorizontalDivider()
                    Text("参考图复用已${if (state.enabled) "开启" else "关闭"} · ${p.snapshot.images.size} 张", style = MaterialTheme.typography.titleMedium)
                    Text("新同步的图片长期保存。下方操作只影响参考图。",style=MaterialTheme.typography.bodyMedium)
                    if (state.lastTransfer.isNotEmpty()) Text(state.lastTransfer)
                    p.snapshot.images.forEach { (label, image) ->
                        val f = p.remote(image.hash)
                        val status = when {
                            p.ready(image.hash) -> f?.remote?.expires?.let { "已上传，到期 " + format.format(Date(it * 1000)) }
                                ?: "已上传 · 长期保存"
                            state.errors.containsKey(image.hash) -> "失败 · " + state.errors[image.hash]
                            f != null -> "过期或即将到期"
                            else -> "待同步"
                        }
                        AssetCard {
                            Text(label,style=MaterialTheme.typography.titleSmall)
                            Text(status,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            if (f != null) TextButton(enabled = idle, onClick = {
                                confirm = "清理此云端副本？引用相同图片的样例也会改用本地图。" to {
                                    run("正在清理") { assets.panel(remove = image.hash) }
                                }
                            }) { Text("清理此文件") }
                        }
                    }
                    if (!p.configured) Text("请先配置 OpenAI")
                    if (p.needed.isNotEmpty()) Button(enabled = idle && p.configured, onClick = {
                        val bytes = p.needed.sumOf { it.body.contentLength() }
                        confirm = "允许将 ${p.needed.size} 张门槛参考图（$bytes B）上传至当前 OpenAI 账号并开启分析复用？新上传图片长期保存，可随时清理。旧图沿用原期限。本次不上传视频，不发起模型分析。" to {
                            run("正在上传已确认的参考图") {
                                assets.sync(p)
                                assets.panel()
                            }
                        }
                    }) { Text("同步待处理参考图") }
                    if (state.enabled) TextButton(enabled = idle, onClick = {
                        confirm = "关闭复用并清理全部已同步参考图？本地文件不受影响。" to {
                            run("正在清理") { assets.panel(disable = true) }
                        }
                    }) { Text("关闭复用并清理") }
                    if (p.removing.isNotEmpty()) {
                        Text("${p.removing.size} 个文件待删除。原凭据不可用时请到原账号清理。")
                        p.removing.forEach { file ->
                            if (file.owner != p.snapshot.owner) Text("其他账号的文件待删除")
                            else Text(file.remote.expires?.let { "预计到期 " + format.format(Date(it * 1000)) }
                                ?: if (file.use == com.blitz.downloader.data.FileUse.REFERENCE) "参考图待删除" else "${p.videoLabel(file)} · 视频待删除")
                        }
                        TextButton(enabled = idle, onClick = { run("正在清理") { assets.panel(cleanup = true) } }) { Text("重试清理") }
                    }
                    if (state.pending.isNotEmpty()) Text("存在上传结果未知的文件，请到原账号检查。长期保存的图片和视频不会自动到期。")
                }
            }
        }, confirmButton = { TextButton(onClick = { show = false }) { Text("稍后处理") } },
        dismissButton = { TextButton(enabled = idle, onClick = { run("正在刷新") { assets.panel() } }) { Text("刷新") } })
    confirm?.let { (message, action) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { RoundedDialogTitle("核对云端操作") }, text = { Text(message) },
            confirmButton = { Button(onClick = { confirm = null; action() }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}

@Composable
private fun AssetCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
    }
}
