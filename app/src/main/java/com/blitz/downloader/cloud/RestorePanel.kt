package com.blitz.downloader.cloud

import android.text.format.Formatter
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.blitz.downloader.BlitzApp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

@Composable
internal fun RestorePanel(app: BlitzApp, pub: Publication, busy: Boolean, setBusy: (Boolean) -> Unit, restart: () -> Unit) {
    val scope = rememberCoroutineScope()
    val restore = remember { CloudRestore(app) }
    var history by remember { mutableStateOf<History?>(null) }
    var selected by remember { mutableStateOf<Version?>(null) }
    var full by remember(selected) { mutableStateOf(false) }
    var key by remember(selected) { mutableStateOf<RecoveryKey?>(null) }
    var message by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf<Prepared?>(null) }
    var confirm by remember(plan) { mutableStateOf(false) }
    var revert by remember { mutableStateOf(false) }
    fun run(block: suspend () -> Unit) {
        setBusy(true)
        scope.launch {
            try { block() } catch (e: Exception) { message = e.display() } finally { setBusy(false) }
        }
    }
    OutlinedButton(enabled = !busy && plan == null,onClick = {
        run {
            selected = null
            history = withContext(Dispatchers.IO) { pub.history() }
            message = when {
                history!!.skipped > 0 -> "已跳过 " + history!!.skipped + " 个无效版本，请选择较早的完整版本"
                history!!.versions.isEmpty() -> "暂无完整版本"
                else -> "选择要恢复的版本"
            }
        }
    }) { Text("查看历史与恢复") }
    if (message.isNotEmpty()) Text(message)
    history?.versions?.forEach { v ->
        val c = v.commit
        val bytes = v.catalog.items.sumOf { it.files().sumOf { m -> m.size } } +
            (c.database?.size ?: 0) + c.attachments.sumOf { it.size }
        TextButton(enabled = !busy && plan == null,onClick = { selected = v }) {
            Text((if (selected == v) "✓ " else "") + "#" + c.sequence + " · " + date(c.completedAt) + " · " +
                v.catalog.items.size + " 部作品 · " + Formatter.formatFileSize(app,bytes) +
                (if (c.database != null) " · 数据库" else "") + (if (c.scope.attachments) " · 诊断" else ""))
        }
    }
    selected?.let { version ->
        val c = version.commit
        if (c.restore != null) {
            Choice("同时恢复此版本的数据库或诊断附件",!busy && plan == null,full) { full = it }
            if (full && plan == null && !busy) {
                Hint("需要密钥编号 " + c.keyId)
                KeyPicker(false) { key = it }
            }
        }
        Hint("预检会暂停云备份并下载到私有临时目录。仅恢复媒体不修改数据库。旧设备的目录与账号需重新授权。")
        if (plan == null) Button(enabled = !busy && (!full || key != null),onClick = {
            run {
                message = "正在核对版本和空间"
                plan = withContext(Dispatchers.IO) {
                    CloudStore(app).pause()
                    CloudStore.transfer.withLock {
                        restore.prepare(pub,version,full,key) { status -> scope.launch { message = status } }
                    }
                }
                message = "预检完成"
            }
        }) { Text("下载并预检") }
    }
    plan?.let { p ->
        DisposableEffect(p) { onDispose { if (!busy) p.directory.deleteRecursively() } }
        Text("新增 " + p.placements.size + " 个文件，复用 " + p.reused + " 个，同名改名 " + p.conflicts +
            " 组，缺少原件 " + p.missing + " 条。")
        if (p.database != null) Text("将保留本机旧库并替换全部记录，随后重启。请先停止下载和编辑。")
        Choice("确认以上变更并保留已有媒体",!busy,confirm) { confirm = it }
        TextButton(enabled = !busy,onClick = { plan = null }) { Text("取消恢复") }
        Button(enabled = !busy && confirm,onClick = {
            run {
                withContext(NonCancellable) {
                    try {
                        withContext(Dispatchers.IO) { restore.apply(p) }
                        message = "恢复完成"
                        if (p.database != null) restart()
                    } finally { plan = null }
                }
            }
        }) { Text(if (p.database == null) "确认写入文件" else "确认替换数据库并重启") }
    }
    if (restore.rollback.isFile && plan == null) {
        Choice("回退到上次完整恢复前的本机数据库",!busy,revert) { revert = it }
        if (revert) Button(enabled = !busy,onClick = {
            run {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        CloudStore(app).pause()
                        CloudStore.transfer.withLock {
                            restore.rollback.verifyCloudDatabase()
                            app.databaseBackupCoordinator.restore { restore.rollback.inputStream() }
                        }
                    }
                    restart()
                }
            }
        }) { Text("确认回退并重启") }
    }
}
