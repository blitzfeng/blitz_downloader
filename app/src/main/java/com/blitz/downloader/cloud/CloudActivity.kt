package com.blitz.downloader.cloud

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import com.blitz.core.nas.NasSettings
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import kotlinx.coroutines.*
import java.io.File
import java.text.DateFormat
import java.util.Locale

class CloudActivity : ComponentActivity() {
    private var policy by mutableStateOf(BackupTarget.HOME)
    // 从通知查看另一目标或管理旧账号时，不能隐式改变后续备份的去向。
    private var viewing by mutableStateOf<BackupTarget?>(null)

    private fun targetOf(name: String?) = BackupTarget.entries.find { it.name == name }

    override fun onStart() {
        super.onStart()
        policy = BackupPolicy.selected(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewing = targetOf(intent.getStringExtra(BackupTarget.EXTRA))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(BackupTarget.EXTRA, viewing?.name)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        policy = BackupPolicy.selected(this)
        viewing = targetOf(if (state == null) intent.getStringExtra(BackupTarget.EXTRA) else state.getString(BackupTarget.EXTRA))
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            BlitzTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
                        .padding(BlitzSpacing.content),verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                            Text("网盘备份与恢复",Modifier.weight(1f),style = MaterialTheme.typography.titleLarge)
                            TextButton(onClick = { finish() }) { Text("关闭") }
                        }
                        Text("备份策略", style = MaterialTheme.typography.titleMedium)
                        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.selectableGroup()) {
                                for (item in listOf(BackupTarget.HOME, BackupTarget.VPS)) {
                                    SettingsRow(item.title, if (item == BackupTarget.HOME)
                                        "手动备份到家庭硬盘，保留手机原件"
                                    else "备份到远程网盘，可按设置自动同步标签",
                                        selected = policy == item) {
                                        BackupPolicy.select(this@CloudActivity, item)
                                        policy = item
                                        viewing = null
                                    }
                                }
                            }
                        }
                        Hint("管理页快捷备份只使用所选目标。切换不会启动备份，已排队的任务仍使用原目标。")
                        val target = viewing ?: policy
                        val selected = target == policy
                        val other = if (target == BackupTarget.HOME) BackupTarget.VPS else BackupTarget.HOME
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("${target.title} 配置", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = { viewing = other.takeUnless { it == policy } }) {
                                Text("查看 ${other.title} 配置")
                            }
                        }
                        if (!selected) Hint("当前管理 ${target.title} 配置。如需向这里备份，请先在上方选中该目标。")
                        // 切换目标时销毁上个表单及其前台请求，不复用密码、密钥或预览。
                        key(target) {
                            if (target == BackupTarget.VPS) {
                                SettingsRow("配置东看看设备", "扫码发送站点与视频库，需独立只读账号") {
                                    startActivity(Intent(this@CloudActivity, PairingActivity::class.java))
                                }
                                CloudPanel(application as BlitzApp, target, selected) {
                                    val launch = packageManager.getLaunchIntentForPackage(packageName)!!
                                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                                    finishAffinity()
                                    android.os.Process.killProcess(android.os.Process.myPid())
                                }
                            } else {
                                Hint("选用家庭 NAS 时不会向 VPS 自动同步标签。释放手机空间和恢复仍使用 VPS。")
                                var site by remember { mutableStateOf<String?>(null) }
                                NasSettings(onSiteChanged = { site = it })
                                site?.let { root ->
                                    key(root) { CloudPanel(application as BlitzApp, target, selected, root) {} }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Hint(text: String) = Text(text,style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun Choice(text: String, enabled: Boolean, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled) { change(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Text(text,Modifier.weight(1f))
        Switch(checked,change,enabled = enabled)
    }
}

internal fun date(ms: Long) = if (ms == 0L) "暂无" else DateFormat.getDateTimeInstance().format(java.util.Date(ms))

@Composable
private fun IntegrityPanel(store: CloudStore, enabled: Boolean, lastSuccess: Long, setBusy: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var readback by remember { mutableStateOf(false) }
    var task by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var status by remember(lastSuccess) { mutableStateOf("") }
    if (task != null) {
        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = { task?.cancel() }) { Text("取消检查") }
    } else if (!expanded) {
        TextButton(enabled = enabled, onClick = { expanded = true; readback = false }) { Text("完整性检查") }
    } else {
        Hint("只读检查已确认备份库的最新版本，包含原件、封面、清单和已备份的数据副本。不会修复或删除文件。检查期间请保留此页面。")
        Choice("服务不可用时允许手机回读文件（可能消耗大量流量）",enabled,readback) { readback = it }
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

@Composable
internal fun KeyPicker(allowNew: Boolean, onKey: (RecoveryKey?) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    var pending by remember { mutableStateOf<RecoveryKey?>(null) }
    var message by remember { mutableStateOf("离线保管密钥，网盘密码无法替代。丢失后只能恢复公开索引中的原件。") }
    val save = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) runCatching {
            checkNotNull(resolver.openOutputStream(uri,"wt")).use { it.write(pending!!.export().toByteArray()) }
            message = "已导出，请从离线存储重新选取同一文件确认"
        }.onFailure { message = "密钥保存失败，请重新导出" }
    }
    val read = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val out = java.io.ByteArrayOutputStream()
            checkNotNull(resolver.openInputStream(uri)).use { it.transfer(out,128) }
            val key = RecoveryKey.parse(out.toString("UTF-8"))
            require(pending == null || pending!!.export() == key.export())
            onKey(key)
            pending = null
            message = "已确认密钥编号 " + key.keyId
        }.onFailure { message = "密钥不匹配，请重新选取"; onKey(null) }
    }
    Hint(message)
    if (allowNew) TextButton(onClick = {
        onKey(null)
        pending = RecoveryKey.generate()
        save.launch("Blitz-" + pending!!.keyId + ".key")
    }) { Text("生成并离线导出新密钥") }
    OutlinedButton(onClick = { read.launch(arrayOf("*/*")) }) { Text("导入或回读恢复密钥") }
}

private fun gib(bytes: Long) = String.format(Locale.ROOT, "%.2f GiB", bytes / 1073741824.0)

@Composable
private fun StoragePanel(space: DiskSpace?, loading: Boolean, refresh: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("网盘存储空间", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = refresh, enabled = !loading) { Text("刷新容量") }
    }
    when {
        loading -> Hint("正在读取网盘容量…")
        space == null -> Hint("暂时无法获取容量，请稍后刷新或检查服务是否支持容量查询。")
        else -> {
            LinearProgressIndicator(progress = { space.used.toFloat() / space.total }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf("总容量" to space.total, "已用" to space.used, "剩余" to space.free).forEach { (label, bytes) ->
                    Column(Modifier.weight(1f)) {
                        Hint(label)
                        Text(gib(bytes), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Hint("按网盘所在磁盘统计，含系统及其他文件。扣除保留空间后可用 ${gib(space.available)}。")
        }
    }
}

private data class Preview(val text: String, val delta: Long, val head: String?, val review: List<String>,
    val gaps: List<MediaGap>, val canPublish: Boolean)

@Composable
private fun CloudPanel(app: BlitzApp, target: BackupTarget, selected: Boolean, site: String = "", restart: () -> Unit) {
    val home = target == BackupTarget.HOME
    val store = remember { CloudStore(app, target) }
    val requestNotifications = rememberBackupNotificationRequest()
    val prefs = store.prefs
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var address by remember { mutableStateOf(HomeBackupRoot.DEDICATED.address(site)) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var tagBackup by remember { mutableStateOf(false) }
    var wifi by remember { mutableStateOf(true) }
    var charging by remember { mutableStateOf(false) }
    var database by remember { mutableStateOf(false) }
    var attachments by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf<RecoveryKey?>(null) }
    var tested by remember { mutableStateOf<Account?>(null) }
    var storageAccount by remember { mutableStateOf<Account?>(null) }
    var storageRefresh by remember { mutableIntStateOf(0) }
    var lastSuccess by remember { mutableLongStateOf(prefs.getLong("success", 0)) }
    var libraries by remember { mutableStateOf(emptyList<String>()) }
    var library by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(prefs.contains("generation")) }
    var remembered by remember { mutableStateOf(false) }
    var activeConfig by remember { mutableStateOf<Config?>(null) }
    var readTask by remember { mutableStateOf<Job?>(null) }
    var filledPassword by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var action by remember { mutableStateOf(store.action()) }
    fun size(n: Long) = Formatter.formatFileSize(app,n)
    fun runJob(block: suspend () -> Unit) {
        busy = true
        message = ""
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                message = "已取消"
                throw e
            } catch (e: Exception) {
                message = e.display()
            } finally {
                busy = false
            }
        }
    }
    fun readJob(block: suspend () -> Unit) = runJob {
        if (home) readTask = currentCoroutineContext().job
        try { block() } finally { readTask = null }
    }
    LaunchedEffect(Unit) {
        try {
            val (config, connection) = withContext(Dispatchers.IO) { store.config() to store.testedAccount() }
            activeConfig = config
            if (home && config != null && !HomeBackupRoot.matches(site, config.account.address) && action == BackupAction.PAUSE) {
                withContext(Dispatchers.IO) { store.pause("家庭站点已更改或清除，已暂停") }
            }
            remembered = connection != null
            val savedAccount = listOfNotNull(connection, config?.account).firstOrNull {
                !home || HomeBackupRoot.matches(site, it.address)
            }
            savedAccount?.let {
                if (config != null && config.account.destination() == it.destination()) library = config.library
                it.root()
                storageAccount = it
                address = it.address
                user = it.user
                password = it.password
                filledPassword = true
            }
            if (config != null && savedAccount?.destination() == config.account.destination()) {
                tagBackup = config.tagBackup
                wifi = config.wifi
                charging = config.charging
                database = config.scope.database
                attachments = config.scope.attachments
                summary = config.scope.summary
                key = config.recovery?.let(RecoveryKey::parse)
            }
        } catch (_: Exception) {
            remembered = true
            message = "无法读取本机连接信息，请清除授权并重新连接"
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
            status = state + "\n" + verification + transfer +
                "已核验 " + prefs.getInt("files",0) + "/" + prefs.getInt("count",0) + " 个文件 · " +
                size(prefs.getLong("bytes",0)) + " / " + size(prefs.getLong("total",0)) +
                "\n最近成功 " + date(lastSuccess)
            delay(500)
        }
    }
    val config = activeConfig
    val active = config?.account
    val usingActive = active != null && active.address == address.trim() &&
        active.user == user.trim() && active.password == password
    // 只有暂停可以忽略表单变化。不得用旧账号、库或旧网络限制发起家庭任务。
    val matches = !home || (usingActive && config.library == library &&
        config.wifi == wifi && config.charging == charging && config.scope == Scope(database, attachments, summary) &&
        (!config.scope.needsRecoveryKey || config.recovery == key?.export()))
    Text(if (saved) status else if (home) "家庭备份已关闭" else "云备份已关闭")
    if (saved) {
        if (config?.scope?.attachments == true) Hint("当前备份包含 AI 诊断附件。新版本的诊断图片可由有权限的网盘账号直接读取，历史密文保持不变。")
        Hint("立即备份只上传新增和变更的文件。要核对已备份的原件，请使用完整性检查。")
        if (home && !HomeBackupRoot.matches(site, active?.address)) Hint("家庭站点已更改或清除。请恢复原站点，或测试新账号并重新确认备份。")
        else if (!matches) Hint("下方账号、备份库或设置有变化。请先预览并确认家庭备份，正在运行的任务可先暂停。")
        else if (!usingActive) Hint("下方连接与当前备份配置不同。后台任务和立即备份仍使用原配置，确认开始备份后才会切换。")
        TextButton(enabled = !busy && ((selected && matches) || action == BackupAction.PAUSE),onClick = {
            val expected = action
            if (expected != BackupAction.PAUSE) requestNotifications()
            runJob { action = withContext(Dispatchers.IO) { store.perform(expected) } }
        }) { Text(action.label) }
        if (!home && config?.scope?.database == true) {
            Hint("同日标签修改使用加密增量。跨日首次同步会更新一次整库。下方按钮只更新整库和标签，新媒体请用立即备份。")
            TextButton(enabled = selected && !busy && action == BackupAction.START && prefs.contains("head"),onClick = {
                requestNotifications()
                runJob { withContext(Dispatchers.IO) { store.backupDatabase() }; action = store.action() }
            }) { Text("备份完整数据库") }
        }
        IntegrityPanel(store, !busy && matches && action != BackupAction.PAUSE, lastSuccess) { checking = it; busy = it }
        if (!home) RetentionPanel(store, !busy && action != BackupAction.PAUSE && prefs.contains("head"), lastSuccess) {
            checking = it
            busy = it
        }
    }
    var space by remember(storageAccount, library) { mutableStateOf<DiskSpace?>(null) }
    storageAccount?.takeUnless { home }?.let { connection ->
        var loading by remember(connection, library) { mutableStateOf(true) }
        LaunchedEffect(connection, library, storageRefresh, lastSuccess) {
            loading = true
            space = null
            val selected = library
            space = withContext(Dispatchers.IO) {
                val dav = app.cloudClient(connection) { ensureActive() }
                dav.storage(selected)
            }
            loading = false
        }
        StoragePanel(space, loading) { storageRefresh++ }
    }
    if (!home) VideoCachePanel(app, busy, ::runJob)
    if (saved || remembered) {
        TextButton(enabled = !busy,onClick = {
            runJob {
                withContext(Dispatchers.IO) { store.save(null) }
                saved = false
                remembered = false
                activeConfig = null
                storageAccount = null
                tested = null
                if (!home) address = ""
                library = ""
                libraries = emptyList()
                user = ""
                password = ""
                filledPassword = false
                key = null
                tagBackup = false
                wifi = true
                charging = false
                database = false
                attachments = false
                summary = false
                message = "已清除本机授权，网盘文件仍保留"
            }
        }) { Text(if (saved) "关闭并清除本机授权" else "清除已保存的连接") }
    }
    if (home) {
        if (address.isEmpty()) {
            Hint("请先保存家庭站点，再测试备份账号。")
            return
        }
        Text("家庭账号类型", style = MaterialTheme.typography.titleMedium)
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.selectableGroup()) {
                HomeBackupRoot.entries.forEach { mode ->
                    val root = mode.address(site)
                    SettingsRow(mode.title, mode.hint, enabled = !busy, selected = address == root) {
                        if (address == root) return@SettingsRow
                        address = root
                        tested = null
                        storageAccount = null
                        library = ""
                        libraries = emptyList()
                        user = ""
                        password = ""
                        filledPassword = false
                        key = null
                        database = false
                        attachments = false
                        summary = false
                        message = "账号类型已更改，请重新填写并测试。确认备份前，原任务仍使用已保存的配置。"
                    }
                }
            }
        }
        Hint("请使用非管理员账号。只读测试会检查备份目录，无法验证写入权限。确认后仅向 /BlitzDownloader/v1/ 发布，回读校验可能产生大量流量。")
        Choice("仅 Wi-Fi", !busy, wifi) { wifi = it }
    } else {
        Hint("预览和恢复期间请保留此页面。确认开始备份后可切到后台或锁屏，上传进度可回到这里查看。")
        Hint("普通账号的 WebDAV 根目录，例如 https://example.org/dav/。测试会读取目录，并写入或校验一个不含个人内容的小文件。")
    }
    Hint(if (filledPassword && tested == null) "已回填上次保存的连接。请重新测试以查看备份库。"
        else "测试成功后，地址、账号和密码会加密保存在本机。测试不会启动备份。")
    @Composable fun field(label: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
        OutlinedTextField(value,{
            if (it == value) return@OutlinedTextField
            tested = null
            storageAccount = null
            message = ""
            if (!secret && filledPassword) password = ""
            filledPassword = false
            change(it)
        },Modifier.fillMaxWidth(),enabled = !busy,
            label = { Text(label) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
    }
    if (home) Text("WebDAV 目录 · $address", style = MaterialTheme.typography.bodyMedium)
    else field("HTTPS WebDAV 地址",address) { address = it }
    field(if (home) "家庭备份账号" else "普通账号",user) { user = it }
    field("密码",password,true) { password = it }
    Button(enabled = !busy,onClick = {
        tested = null
        storageAccount = null
        readJob {
            ensure(address.isNotBlank() && user.isNotBlank(), "请填写 WebDAV 地址和普通账号")
            ensure(password.isNotEmpty(), "请填写密码。更改地址或账号后需重新输入密码")
            val account = Account(address.trim(),user.trim(),password)
            libraries = store.testAndRemember(account, home && wifi)
            remembered = true
            if (active != null && account.destination() != active.destination()) {
                key = null
                tagBackup = false
                database = false
                attachments = false
                summary = false
            }
            library = library.takeIf { active?.destination() == account.destination() && it in libraries }
                ?: libraries.firstOrNull() ?: id()
            tested = account
            storageAccount = account
            filledPassword = true
            message = "连接成功，已加密保存到本机。" + if (libraries.isEmpty()) "未发现备份库" else "请选择备份库"
        }
    }) { Text(if (home) "只读测试家庭账号" else "测试读写连接") }
    if (message.isNotBlank()) Text(message)
    if (busy && !checking) LinearProgressIndicator(Modifier.fillMaxWidth())
    readTask?.let { job ->
        TextButton(onClick = { job.cancel() }) { Text(if (tested == null) "取消账号测试" else "取消预览") }
    }
    val account = tested
    if (account != null) {
        libraries.forEach { lib ->
            TextButton(enabled = !busy,onClick = { library = lib }) { Text((if (lib == library) "✓ " else "") + lib) }
        }
        key(account,library) {
            if (!home && libraries.isNotEmpty()) {
                val pub = remember { Publication(app.cloudClient(account) {},library) }
                RestorePanel(app,pub,busy,{ busy = it },restart)
            }
            Text("备份范围",style = MaterialTheme.typography.titleLarge)
            Hint("原始媒体、封面和网页索引由有权限的网盘账号直接读取。本机删除不清理云端。文件级续传，未完成文件重传，单文件上限 2 GiB。回读核验会消耗下行流量。")
            Choice("加密数据库（含全库历史）",!busy,database) { database = it }
            Choice("AI 诊断附件（图片明文，文本加密）",!busy,attachments) { attachments = it }
            if (attachments) Hint("有网盘读取权限的人可以查看诊断原图、截图和参考图。相同图片只传一次，问答、诊断记录和恢复清单仍加密。")
            Choice("允许网页显示已有 AI 摘要",!busy,summary) { summary = it }
            val selection = Scope(database,attachments,summary)
            val secret = key.takeIf { selection.needsRecoveryKey }
            val needsKey = selection.needsRecoveryKey && secret == null
            if (selection.needsRecoveryKey) {
                if (needsKey) Hint("可先预览文件与容量。首次备份请生成密钥并回读确认，已有密钥可直接导入。")
                else secret?.let { Hint("当前密钥编号 " + it.keyId) }
                KeyPicker(true) { key = it }
            }
            if (!home) {
                Choice("修改标签后自动增量备份",selected && !busy,tagBackup) { tagBackup = it }
                Hint("自动同步已备份作品的标签。勾选数据库后每天最多自动备份一次整库，同日其余修改使用加密增量。AI 批量分析页退出时合并一次。新媒体请手动备份。")
                Choice("仅 Wi-Fi",!busy,wifi) { wifi = it }
            }
            Choice("仅充电",!busy,charging) { charging = it }
            var preview by remember(selection,tagBackup,wifi,charging) { mutableStateOf<Preview?>(null) }
            var allowGaps by remember(preview) { mutableStateOf(false) }
            var accepted by remember(preview,secret) { mutableStateOf(false) }
            Button(enabled = !busy,onClick = {
                readJob {
                    preview = null
                    accepted = false
                    allowGaps = false
                    preview = withContext(Dispatchers.IO) {
                        val dir = File(store.root,"preview-" + id()).apply { mkdirs() }
                        try {
                            val history = store.withDav(account, wifi) { dav ->
                                Publication(dav, library).history(latestOnly = true)
                            }
                            history.writable()
                            val plan = CloudSnapshot(app, target = target.destination(account,library), backupTarget = target).scan(dir,library,selection,history.latest?.catalog,
                                scanning = { n,total ->
                                    if (n % 50 == 0) scope.launch { message = "正在核对作品 $n/$total…" }
                                }) { ensureActive() }
                            val previous = (history.latest?.catalog?.items.orEmpty().flatMap { it.files() }.map { it.ref } +
                                history.latest?.commit?.diagnosticImages.orEmpty()).map { it.sha256 to it.path.substringAfterLast('.') }.toSet()
                            val delta = plan.bytes - plan.unique.filter {
                                (it.member.sha256 to it.member.path.substringAfterLast('.')) in previous
                            }.sumOf { it.member.size }
                            Preview("本机可备份 ${plan.sources.size} 部作品，共 " + plan.count + " 个文件（图片已去重），" + size(plan.bytes) + "。预计新增 " + size(delta) +
                                "，另计索引和加密开销。",delta,history.latest?.commit?.versionId,
                                plan.review, plan.gaps, plan.gaps.isEmpty() || plan.sources.isNotEmpty() || plan.cloudPaths.isNotEmpty() || database)
                        } finally { dir.deleteRecursively() }
                    }
                    storageRefresh++
                    message = "预览完成"
                }
            }) { Text("预览文件与容量") }
            preview?.let { p ->
                Text(p.text)
                space?.let {
                    Hint("磁盘可用 ${gib(it.available)}。" +
                        if (p.delta > it.available) "预计新增文件超过可用空间，请先清理或扩容。" else "")
                }
                if (p.gaps.isNotEmpty()) {
                    Text("${p.gaps.size} 部作品缺件", style = MaterialTheme.typography.titleMedium)
                    p.gaps.forEach { Hint(it.description) }
                    Hint("缺件作品整部跳过，保留本机记录和云端旧版。补齐后再备份会自动重新核对。" +
                        if (database) "加密数据库仍包含这些记录。" else "")
                    if (!p.canPublish) Text("没有可备份的本机作品，请先补齐原件。")
                    else Choice("允许跳过上述缺件，继续备份其余内容", !busy, allowGaps) { allowGaps = it }
                }
                if (p.review.isNotEmpty()) {
                    var expanded by remember(p) { mutableStateOf(false) }
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起旧图集清单" else "查看 ${p.review.size} 部缺少总数记录的旧图集")
                    }
                    Hint("请核对旧图集的尾图与实况成员，缺少总数记录的图集仍会备份。")
                    if (expanded) Hint(p.review.joinToString())
                }
                if (needsKey) Hint("尚未确认恢复密钥。请在上方导入或回读密钥后再开始备份。")
                val consent = when {
                    !home -> "已核对范围和图集，确认其他发布设备已停止"
                    address == HomeBackupRoot.FULL_DISK.address(site) ->
                        "确认使用全盘普通账号的 /BlitzDownloader/v1/，已核对范围和图集，其他发布设备已停止"
                    else -> "确认账号根映射到 /BlitzDownloader，已核对范围和图集，其他发布设备已停止"
                }
                Choice(consent,!busy && !needsKey,accepted) { accepted = it }
                Button(enabled = selected && !busy && !needsKey && accepted && p.canPublish && (p.gaps.isEmpty() || allowGaps),onClick = {
                    runJob {
                        val next = Config(account,library,selection,secret?.export(),!home && tagBackup,wifi,charging,
                            approvedGaps = p.gaps.map { it.signature }.toSet())
                        withContext(Dispatchers.IO) { store.save(next, p.head) }
                        requestNotifications()
                        saved = true
                        action = store.action()
                        activeConfig = next
                        remembered = false
                        preview = null
                        message = "已保存并安排备份，进度见页首"
                    }
                }) { Text(if (home) "确认并开始家庭备份" else "确认并开始备份") }
            }
        }
    }
}

@Composable
private fun VideoCachePanel(app: BlitzApp, busy: Boolean, runJob: (suspend () -> Unit) -> Unit) {
    var cacheSize by remember { mutableStateOf(0L) }
    var limit by remember { mutableStateOf(VideoCache.limit(app)) }
    var chooseLimit by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { cacheSize = withContext(Dispatchers.IO) { VideoCache.size(app) } }
    Text("视频播放缓存 · ${Formatter.formatFileSize(app,cacheSize)}",style = MaterialTheme.typography.titleMedium)
    Row {
        Box {
            TextButton(enabled = !busy,onClick = { chooseLimit = true }) { Text("上限 $limit MiB") }
            DropdownMenu(expanded = chooseLimit,onDismissRequest = { chooseLimit = false }) {
                VideoCache.limits.forEach { value ->
                    DropdownMenuItem(text = { Text("$value MiB") },onClick = {
                        chooseLimit = false
                        runJob {
                            cacheSize = withContext(Dispatchers.IO) { VideoCache.resize(app,value); VideoCache.size(app) }
                            limit = value
                        }
                    })
                }
            }
        }
        TextButton(enabled = !busy,onClick = {
            runJob {
                cacheSize = withContext(Dispatchers.IO) { VideoCache.clear(app); VideoCache.size(app) }
            }
        }) { Text("清空播放缓存") }
    }
}
