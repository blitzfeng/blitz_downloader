package com.blitz.downloader.cloud

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.blitz.core.nas.NasTransport
import com.blitz.core.nas.PersonalNas
import com.blitz.downloader.BlitzApp
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*

@Composable
internal fun BackupOverview(app: BlitzApp, target: BackupTarget, selected: Boolean, settings: () -> Unit) {
    val store = remember(target) { CloudStore(app,target) }
    val prefs = store.prefs
    val scope = rememberCoroutineScope()
    val requestNotifications = rememberBackupNotificationRequest()
    val home = target == BackupTarget.HOME
    var action by remember { mutableStateOf(store.action()) }
    var config by remember { mutableStateOf<Config?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<Float?>(null) }
    var lastSuccess by remember { mutableLongStateOf(0L) }
    var completed by remember { mutableLongStateOf(0L) }
    fun size(n: Long) = Formatter.formatFileSize(app,n)
    fun runAction(block: suspend () -> Unit) {
        busy = true
        message = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                action = store.action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.display()
            } finally { busy = false }
        }
    }
    LaunchedEffect(store) {
        try {
            val saved = withContext(Dispatchers.IO) { store.config() }
            val identity = if (home) PersonalNas.get(app).current() else null
            val site = identity?.site?.toString() ?: if (home && saved != null) NasTransport.get(app).savedSite() else null
            val blocker = BackupPolicy.shortcutBlocker(target, saved, prefs.getString("generation",null),
                prefs.getString("destination",null), site,
                identity?.let { PersonalBackupState(it.scope,it.ready,it.backup) })
            if (blocker == null) config = saved
            else message = when (blocker) {
                QuickBackup.AUTHORIZE -> "请为本机开启备份权限"
                QuickBackup.REFRESH -> "请刷新家庭授权"
                QuickBackup.PREPARE -> "请确认家庭备份库和范围"
                else -> if (home) "请设置家庭 NAS 连接" else "云备份已关闭"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = e.display()
        } finally { busy = false }
        while (isActive) {
            action = store.action()
            val state = prefs.getString("state","等待备份").orEmpty()
            val transfer = buildString {
                if (action != BackupAction.PAUSE || !state.startsWith("上传") && !state.startsWith("处理加密")) return@buildString
                append("本轮已上传 ${prefs.getInt("uploaded",0)} 个文件 · ${size(prefs.getLong("sent",0))}\n")
                val elapsed = android.os.SystemClock.elapsedRealtime() - prefs.getLong("measured",0)
                val speed = prefs.getLong("speed",0)
                if (elapsed in 0..3000 && speed > 0) {
                    append(size(speed) + "/秒")
                    val eta = prefs.getLong("eta",-1)
                    if (eta > 0) append(if (eta < 60) " · 预计还需 $eta 秒" else " · 预计还需 ${(eta+59)/60} 分钟")
                    append("\n")
                }
            }
            val verification = if (action != BackupAction.PAUSE) "" else when (prefs.getString("checksumMode",null)) {
                "server" -> "服务端 SHA-256 校验\n"
                "readback" -> {
                    val reason = prefs.getString("checksumFailure","服务暂不可用")
                    val delay = prefs.getInt("checksumDelay",30)
                    val left = delay - (System.currentTimeMillis()-prefs.getLong("checksumTime",0))/1000
                    val retry = if (left > 0) "${left.coerceAtMost(delay.toLong())} 秒后重试" else "下批重试"
                    "手机回读校验 · $reason · $retry\n"
                }
                else -> ""
            }
            lastSuccess = prefs.getLong("success", 0)
            completed = prefs.getLong("done",0)
            val count = prefs.getInt("count",0)
            val files = prefs.getInt("files",0)
            title = state
            progress = if (action == BackupAction.PAUSE && count > 0) (files.toFloat() / count).coerceIn(0f,1f) else null
            detail = buildString {
                append(transfer)
                append(verification)
                if (count > 0) {
                    append("已核验 $files/$count 个文件 · ")
                    append(size(prefs.getLong("bytes",0)) + " / " + size(prefs.getLong("total",0)))
                }
            }.trim()
            delay(500)
        }
    }
    val current = config
    if (!selected) Text("正在查看 ${target.title}，快捷备份仍使用另一目标。")
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Text(target.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            if (current != null) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                if (action == BackupAction.PAUSE) {
                    val fraction = progress
                    if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                }
                if (detail.isNotBlank()) Text(detail,style = MaterialTheme.typography.bodyMedium)
                Text("最近成功 " + date(lastSuccess),style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (message.isNotBlank()) Text(message)
            if (current == null && !busy) {
                Button(onClick = settings) { Text("前往设置") }
            }
            if (current != null || action == BackupAction.PAUSE) {
                IntegrityPanel(store, current != null && !busy && action != BackupAction.PAUSE, lastSuccess,
                    setBusy = { busy = it }) {
                    Button(enabled = !busy && (action == BackupAction.PAUSE || selected && current != null), onClick = {
                        val expected = action
                        if (expected != BackupAction.PAUSE) requestNotifications()
                        runAction { store.perform(expected) }
                    }) { Text(action.label) }
                }
            }
        }
    }
    if (current == null) return
    if (home) key(completed) { SkippedWorks(store,current) }
    val range = buildList {
        add("媒体和封面")
        if (current.scope.database) add("加密数据库")
        if (current.scope.attachments) add("AI 诊断附件")
        if (current.scope.summary) add("网页 AI 摘要")
    }
    val limits = buildList {
        add(if (current.wifi) "仅 Wi-Fi" else "允许移动网络")
        if (current.charging) add("仅充电")
        if (home && current.prefersSkipping) add("自动跳过缺件")
        else if (current.approvedGaps.orEmpty().isNotEmpty()) add("跳过已确认缺件")
    }
    Text(range.joinToString("、"), style = MaterialTheme.typography.bodyMedium)
    Text(limits.joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!home) {
        var space by remember { mutableStateOf<DiskSpace?>(null) }
        var refresh by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(true) }
        LaunchedEffect(current,refresh,lastSuccess) {
            loading = true
            space = withContext(Dispatchers.IO) { app.cloudClient(current.account) { ensureActive() }.storage(current.library) }
            loading = false
        }
        StoragePanel(space,loading) { refresh++ }
        if (current.scope.database) {
            TextButton(enabled = selected && !busy && action == BackupAction.START && prefs.contains("head"),onClick = {
                requestNotifications()
                runAction { store.backupDatabase() }
            }) { Text("备份完整数据库") }
        }
        RetentionPanel(store, !busy && action != BackupAction.PAUSE && prefs.contains("head"), lastSuccess) { busy = it }
    }
}

@Composable
private fun SkippedWorks(store: CloudStore, config: Config) {
    var report by remember { mutableStateOf<GapReport?>(null) }
    var failed by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    LaunchedEffect(store,config) {
        try {
            report = withContext(Dispatchers.IO) { store.lastReport(config) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { failed = true }
    }
    if (failed) Hint("无法读取本机跳过清单")
    val last = report ?: return
    val count = last.works.size
    val pageSize = 10
    TextButton(onClick = { expanded = !expanded; page = 0 }) {
        Text(if (expanded) "收起跳过清单" else "查看跳过的作品（$count）")
    }
    if (!expanded) return
    Text("最近一次扫描 · " + date(last.scannedAt), style = MaterialTheme.typography.titleMedium)
    val start = page * pageSize
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(BlitzSpacing.content),verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            last.works.subList(start,minOf(start + pageSize,count)).forEachIndexed { index, work ->
                if (index > 0) HorizontalDivider()
                if (work.name.isNotBlank()) Text(work.name, style = MaterialTheme.typography.titleSmall)
                Text(work.description, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (count > pageSize) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(enabled = page > 0, onClick = { page-- }) { Text("上一页") }
            Text("${page + 1} / ${(count + pageSize - 1) / pageSize}")
            TextButton(enabled = start + pageSize < count, onClick = { page++ }) { Text("下一页") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntegrityPanel(store: CloudStore, enabled: Boolean, lastSuccess: Long, setBusy: (Boolean) -> Unit,
                           primary: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var readback by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember(lastSuccess) { mutableStateOf("") }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        primary()
        if (task != null) {
            TextButton(onClick = { task?.cancel() }) { Text("取消检查") }
        } else if (!expanded) {
            OutlinedButton(enabled = enabled, onClick = { expanded = true; readback = false }) { Text("完整性检查") }
        }
    }
    if (task != null) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
    } else if (expanded) {
        Hint("只读检查最新备份。检查期间请保留此页。")
        Choice("允许回读核验（可能消耗大量流量）",enabled,readback) { readback = it }
        Row {
            Button(enabled = enabled,onClick = {
                expanded = false
                setBusy(true)
                status = "正在读取备份清单…"
                progress = 0f
                task = scope.launch {
                    try {
                        val report = store.checkIntegrity(readback) { done,total ->
                            progress = done.toFloat() / total.coerceAtLeast(1)
                            status = "正在检查 $done/$total 个文件"
                        }
                        status = report.describe()
                    } catch (e: CancellationException) {
                        status = "检查已取消"
                        throw e
                    } catch (e: Exception) {
                        status = "未完成检查 · " + e.display()
                    } finally {
                        task = null
                        setBusy(false)
                    }
                }
            }) { Text("开始检查") }
            TextButton(onClick = { expanded = false }) { Text("取消") }
        }
    }
    if (status.isNotBlank()) Text(status,style = MaterialTheme.typography.bodyMedium)
}
