package com.blitz.downloader.cloud

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import com.blitz.core.nas.NasSettings
import com.blitz.core.nas.PersonalNasSettings
import com.blitz.core.nas.PersonalIdentity
import com.blitz.core.nas.PersonalNas
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.ui.theme.BlitzTheme
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import kotlinx.coroutines.*
import java.io.File
import java.text.DateFormat
import java.util.Locale

class CloudActivity : ComponentActivity() {
    companion object {
        internal const val PREPARE_HOME = "prepareHomeBackup"
    }

    private var editing by mutableStateOf(false)
    private fun showOverview() {
        prepareHome = false
        editing = false
    }
    private var prepareHome by mutableStateOf(false)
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
        prepareHome = intent.getBooleanExtra(PREPARE_HOME, false)
        editing = prepareHome
        viewing = targetOf(intent.getStringExtra(BackupTarget.EXTRA))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(BackupTarget.EXTRA, viewing?.name)
        outState.putBoolean("backupSettings", editing)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prepareHome = state == null && intent.getBooleanExtra(PREPARE_HOME, false)
        policy = BackupPolicy.selected(this)
        viewing = targetOf(if (state == null) intent.getStringExtra(BackupTarget.EXTRA) else state.getString(BackupTarget.EXTRA))
        editing = state?.getBoolean("backupSettings") ?: prepareHome
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            BlitzTheme {
                Surface(Modifier.fillMaxSize()) {
                    BackHandler(enabled = editing) { showOverview() }
                    val target = viewing ?: policy
                    val selected = target == policy
                    Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = BlitzSpacing.content)) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                            if (editing) TextButton(onClick = ::showOverview) { Text("返回") }
                            Text(if (editing) "备份设置" else "网盘备份与恢复",
                                Modifier.weight(1f),style = MaterialTheme.typography.titleLarge)
                            if (!editing) {
                                TextButton(onClick = { editing = true }) { Text("备份设置") }
                                TextButton(onClick = { finish() }) { Text("关闭") }
                            }
                        }
                        if (!editing) {
                            key(target) {
                                Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = BlitzSpacing.inline),
                                    verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                                    BackupOverview(application as BlitzApp, target, selected) { editing = true }
                                }
                            }
                        } else Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = BlitzSpacing.inline),
                            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                            Text("备份策略", style = MaterialTheme.typography.titleMedium)
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(Modifier.selectableGroup()) {
                                    for (item in listOf(BackupTarget.HOME, BackupTarget.VPS)) {
                                        SettingsRow(item.title, if (item == BackupTarget.HOME)
                                            "保留手机原件"
                                        else "支持自动同步标签",
                                            selected = policy == item) {
                                            BackupPolicy.select(this@CloudActivity, item)
                                            policy = item
                                            viewing = null
                                        }
                                    }
                                }
                            }
                            val other = if (target == BackupTarget.HOME) BackupTarget.VPS else BackupTarget.HOME
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("${target.title} 配置", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                TextButton(onClick = { viewing = other.takeUnless { it == policy } }) {
                                    Text("查看 ${other.title} 配置")
                                }
                            }
                            if (!selected) Hint("仅查看，切换目标后才能备份。")
                            // 切换目标时销毁上个表单及其前台请求，不复用密码、密钥或预览。
                            key(target) {
                                if (target == BackupTarget.VPS) {
                                    SettingsRow("配置东看看设备", "扫码发送站点与视频库，需独立只读账号") {
                                        startActivity(Intent(this@CloudActivity, PairingActivity::class.java))
                                    }
                                    CloudPanel(application as BlitzApp, target, selected, onSaved = ::showOverview) {
                                        val launch = packageManager.getLaunchIntentForPackage(packageName)!!
                                        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                                        finishAffinity()
                                        android.os.Process.killProcess(android.os.Process.myPid())
                                    }
                                } else {
                                    var site by remember { mutableStateOf<String?>(null) }
                                    var personal by remember { mutableStateOf<PersonalIdentity?>(null) }
                                    var loaded by remember { mutableStateOf(false) }
                                    var showAccount by remember { mutableStateOf(false) }
                                    LaunchedEffect(Unit) {
                                        try {
                                            personal = PersonalNas.get(this@CloudActivity).current()
                                            loaded = true
                                            showAccount = personal?.backup != true
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) { showAccount = true }
                                    }
                                    if (showAccount) {
                                        PersonalNasSettings(onRead = { personal = it; loaded = true }) {
                                            personal = it
                                            loaded = true
                                            site = null
                                        }
                                    } else if (loaded) {
                                        TextButton(onClick = { showAccount = true }) { Text("个人账号与设备权限") }
                                    }
                                    val identity = personal
                                    if (loaded && identity == null) {
                                        NasSettings(onSiteChanged = { site = it })
                                        site?.let { root ->
                                            key(root) { CloudPanel(application as BlitzApp, target, selected, root, onSaved = ::showOverview) {} }
                                        }
                                    } else if (identity?.backup == true) {
                                        key(identity) {
                                            CloudPanel(application as BlitzApp, target, selected,
                                                identity.site.toString(), identity, prepareHome,
                                                onPrepared = { prepareHome = false }, onSaved = ::showOverview) {}
                                        }
                                    } else if (identity?.ready == true) {
                                        Hint(if (identity.owner) "打开「管理家庭设备」，核对本机指纹后允许备份。"
                                            else "可切换到家庭所有者账号管理设备，或由所有者在另一台手机上授权后刷新家庭授权。")
                                    }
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
    Row(Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)
        .toggleable(checked, enabled, Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(text,Modifier.weight(1f))
        Switch(checked,null,enabled = enabled)
    }
}

internal fun date(ms: Long) = if (ms == 0L) "暂无" else DateFormat.getDateTimeInstance().format(java.util.Date(ms))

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
internal fun StoragePanel(space: DiskSpace?, loading: Boolean, refresh: () -> Unit) {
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
private fun CloudPanel(app: BlitzApp, target: BackupTarget, selected: Boolean, site: String = "",
                       personal: PersonalIdentity? = null, prepareHome: Boolean = false,
                       onPrepared: () -> Unit = {}, onSaved: () -> Unit, restart: () -> Unit) {
    val home = target == BackupTarget.HOME
    val store = remember { CloudStore(app, target) }
    val requestNotifications = rememberBackupNotificationRequest()
    val prefs = store.prefs
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(true) }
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
    var libraries by remember { mutableStateOf(emptyList<String>()) }
    var library by remember { mutableStateOf("") }
    var previousCommit by remember { mutableStateOf<Commit?>(null) }
    var saved by remember { mutableStateOf(prefs.contains("generation")) }
    var remembered by remember { mutableStateOf(false) }
    var activeConfig by remember { mutableStateOf<Config?>(null) }
    var readTask by remember { mutableStateOf<Job?>(null) }
    var filledPassword by remember { mutableStateOf(false) }
    var skipMissing by remember { mutableStateOf(false) }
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
            if (home && config != null && !HomeBackupRoot.matches(site, config.account.address) && store.action() == BackupAction.PAUSE) {
                withContext(Dispatchers.IO) { store.pause("家庭站点已更改或清除，已暂停") }
            }
            remembered = connection != null
            val savedAccount = listOfNotNull(connection, config?.account).firstOrNull {
                !home || (it.personalId == personal?.scope && HomeBackupRoot.matches(site, it.address))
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
                skipMissing = config.prefersSkipping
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
    }
    val config = activeConfig
    val active = config?.account
    val usingActive = active != null && active.address == address.trim() &&
        active.personalId == personal?.scope && active.user == user.trim() && active.password == password
    var space by remember(storageAccount, library) { mutableStateOf<DiskSpace?>(null) }
    storageAccount?.takeUnless { home }?.let { connection ->
        var loading by remember(connection, library) { mutableStateOf(true) }
        LaunchedEffect(connection, library, storageRefresh) {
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
    @Composable fun clearConnection() {
        if (!saved && !remembered) return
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
                skipMissing = false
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
    if (!home) clearConnection()
    val preparation = remember { BringIntoViewRequester() }
    if (personal != null) {
        LaunchedEffect(prepareHome, busy) {
            if (prepareHome && !busy) {
                preparation.bringIntoView()
                onPrepared()
            }
        }
    } else if (home) {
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
                        skipMissing = false
                        database = false
                        attachments = false
                        summary = false
                        message = "账号类型已更改，请重新填写并测试。确认备份前，原任务仍使用已保存的配置。"
                    }
                }
            }
        }
        Hint("请使用有备份目录写权限的普通账号。")
    } else {
        Hint("请填写普通账号的 WebDAV 根目录。测试会写入或核验探测文件。")
    }
    if (personal == null) Hint(if (filledPassword && tested == null) "已回填上次保存的连接，请测试后选择备份库。"
        else "测试成功后连接信息加密保存在本机。")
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
    if (home && personal == null) Text("WebDAV 目录 · $address", style = MaterialTheme.typography.bodyMedium)
    if (!home) field("HTTPS WebDAV 地址",address) { address = it }
    if (personal == null) {
        field(if (home) "家庭备份账号" else "普通账号",user) { user = it }
        field("密码",password,true) { password = it }
    }
    @Composable fun backupScope() {
        Text("备份范围",style = MaterialTheme.typography.titleMedium)
        Hint("默认包含媒体和封面。原件和网页索引对网盘读者可见。")
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.content)) {
                Choice("加密数据库（含全库历史）",!busy,database) { database = it }
                Choice("AI 诊断附件（图片明文，文本加密）",!busy,attachments) { attachments = it }
                Choice("允许网页显示已有 AI 摘要",!busy,summary) { summary = it }
            }
        }
    }
    if (home) {
        Text("备份条件",style = MaterialTheme.typography.titleMedium)
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.content)) {
                Choice("仅 Wi-Fi", !busy, wifi) { wifi = it }
                Choice("仅充电", !busy, charging) { charging = it }
                Choice("跳过缺件作品", !busy, skipMissing) { skipMissing = it }
            }
        }
        if (skipMissing) Hint("只跳过已确认的缺件，保留旧版。新增缺件需重新预览。")
        backupScope()
        if (usingActive && config.library == library && config.scope == Scope(database,attachments,summary)
            && (wifi != config.wifi || charging != config.charging ||
                skipMissing != config.prefersSkipping)) {
            OutlinedButton(enabled = !busy && selected, onClick = {
                runJob {
                    withContext(Dispatchers.IO) { store.updateHomeConditions(config.generation, wifi, charging, skipMissing) }
                    onSaved()
                }
            }) { Text("仅保存备份条件") }
        }
        if (tested == null && saved) Hint("更改范围需验证目录并预览，返回将放弃未保存的修改。")
    }
    Button(modifier = Modifier.bringIntoViewRequester(preparation), enabled = !busy,onClick = {
        tested = null
        storageAccount = null
        readJob {
            val account = if (personal != null) Account.personal(site, personal.scope) else {
                ensure(address.isNotBlank() && user.isNotBlank(), "请填写 WebDAV 地址和普通账号")
                ensure(password.isNotEmpty(), "请填写密码。更改地址或账号后需重新输入密码")
                Account(address.trim(),user.trim(),password)
            }
            val preferred = library.takeIf { active?.destination() == account.destination() }
            val discovery = store.testAndRemember(account, home && wifi, preferred)
            libraries = discovery.libraries
            library = discovery.selected
            previousCommit = discovery.previous
            if (personal != null) user = account.user else remembered = true
            if (active != null && account.destination() != active.destination()) {
                key = null
                skipMissing = false
                tagBackup = false
                database = false
                attachments = false
                summary = false
            }
            tested = account
            storageAccount = account
            filledPassword = true
            message = when {
                home && libraries.isEmpty() -> "未找到家庭备份库。如果以前备份过，请先核对账号和目录，避免重复上传。"
                home && library.isBlank() -> "发现多个家庭备份库，请选择原来使用的库。"
                home -> "已选中家庭备份库，请核对范围并预览。"
                else -> "连接成功，已加密保存到本机。" + if (libraries.isEmpty()) "未发现备份库" else "请选择备份库"
            }
        }
    }) {
        Text(when {
            personal != null -> "验证家庭目录并选择备份库"
            home -> "只读测试家庭账号"
            else -> "测试读写连接"
        })
    }
    if (message.isNotBlank()) Text(message)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    readTask?.let { job ->
        TextButton(onClick = { job.cancel() }) { Text(if (tested == null) "取消账号测试" else "取消预览") }
    }
    val account = tested
    if (account != null) {
        libraries.forEach { lib ->
            TextButton(enabled = !busy,onClick = {
                if (!home) library = lib
                else if (library != lib) readJob {
                    library = ""
                    previousCommit = withContext(Dispatchers.IO) {
                        store.withDav(account, wifi) { dav -> Publication(dav, lib).latestMarker() }
                    }
                    library = lib
                }
            }) { Text((if (lib == library) "✓ " else "") + lib) }
        }
        if (home && library.isBlank()) return
        key(account,library) {
            if (!home && libraries.isNotEmpty()) {
                val pub = remember { Publication(app.cloudClient(account) {},library) }
                RestorePanel(app,pub,busy,{ busy = it },restart)
            }
            val selection = Scope(database,attachments,summary)
            val prior = previousCommit
            if (home && prior != null) {
                val old = prior.scope
                val options = buildList {
                    add("媒体")
                    if (old.database) add("加密数据库")
                    if (old.attachments) add("AI 诊断附件")
                    if (old.summary) add("网页 AI 摘要")
                }
                Hint("第 ${prior.sequence} 版 · ${date(prior.completedAt)}\n上次备份包含" + options.joinToString("、"))
                if (selection != old) {
                    TextButton(enabled = !busy, onClick = {
                        database = old.database
                        attachments = old.attachments
                        summary = old.summary
                    }) { Text("沿用上次备份范围") }
                }
                if (selection.needsRecoveryKey && prior.keyId != null) {
                    val filename = prior.keyId.takeIf { it.matches(Regex("[0-9a-f]{16}")) }
                        ?.let { "默认文件名为 Blitz-$it.key。" }.orEmpty()
                    Hint(when {
                        key == null -> "备份数据库或 AI 诊断附件需要恢复密钥，预览无需密钥。请导入上次的密钥。$filename"
                        prior.keyId == key?.keyId -> "恢复密钥编号与上次一致，无需再次导入。"
                        else -> "当前密钥与上次不同。加密内容将重新归档，恢复旧版本仍需原密钥。"
                    })
                }
            }
            if (!home) backupScope()
            val secret = key.takeIf { selection.needsRecoveryKey }
            val needsKey = selection.needsRecoveryKey && secret == null
            if (selection.needsRecoveryKey) {
                if (needsKey && prior?.keyId == null) Hint("可先预览文件与容量。首次备份请生成密钥并回读确认，已有密钥可直接导入。")
                secret?.let { Hint("当前密钥编号 " + it.keyId) }
                KeyPicker(true) { key = it }
            }
            if (!home) {
                Choice("修改标签后自动增量备份",selected && !busy,tagBackup) { tagBackup = it }
                Hint("自动同步已备份作品的标签。勾选数据库后每天最多自动备份一次整库，同日其余修改使用加密增量。AI 批量分析页退出时合并一次。新媒体请手动备份。")
                Choice("仅 Wi-Fi",!busy,wifi) { wifi = it }
            }
            if (!home) Choice("仅充电",!busy,charging) { charging = it }
            var reuseHomeMedia by remember(prior) { mutableStateOf(home && prior != null) }
            if (home && prior != null) {
                Choice("本次复用已备份媒体", !busy, reuseHomeMedia) { reuseHomeMedia = it }
                if (!reuseHomeMedia) Hint("完整核验可能从 NAS 回读大量文件。")
            }
            var preview by remember(selection,tagBackup,wifi,charging,reuseHomeMedia) { mutableStateOf<Preview?>(null) }
            var allowGaps by remember(preview) { mutableStateOf(false) }
            var accepted by remember(preview,secret,skipMissing) { mutableStateOf(false) }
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
                            val latest = history.latest
                            if (home) ensure(prior?.versionId == latest?.commit?.versionId, "备份库已变化，请重新验证目录")
                            val plan = CloudSnapshot(app, target = target.destination(account,library),
                                incremental = reuseHomeMedia, backupTarget = target).scan(dir,library,selection,latest?.catalog,
                                scanning = { n,total ->
                                    if (n % 50 == 0) scope.launch { message = "正在核对作品 $n/$total…" }
                                }) { ensureActive() }
                            val media = plan.mediaEstimate(latest)
                            val delta = plan.bytes - media.reusedBytes
                            val total = "本机可备份 ${plan.sources.size} 部作品，共 ${plan.count} 个文件（图片已去重），${size(plan.bytes)}。"
                            val detail = if (home) buildString {
                                appendLine(if (latest == null) "此库暂无已发布版本，将首次备份。"
                                    else "家庭库第 ${latest.commit.sequence} 版已有 ${latest.catalog.items.size} 部作品。")
                                appendLine("预计复用 ${media.reused} 个媒体文件（${size(media.reusedBytes)}）")
                                append("新增或变化 ${media.added} 个（${size(media.addedBytes)}）。索引和加密内容另计。")
                            } else "预计新增 ${size(delta)}，另计索引和加密开销。"
                            Preview(total + (if (home) "\n" else "") + detail,delta,latest?.commit?.versionId,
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
                    Hint("保留本机记录和云端旧版，补齐后重新核对。")
                    if (!p.canPublish) Text("没有可备份的本机作品，请先补齐原件。")
                    else if (home && !skipMissing) Hint("请补齐原件，或在备份条件中打开「跳过缺件作品」。")
                    else if (!home) Choice("允许跳过上述缺件，继续备份其余内容", !busy, allowGaps) { allowGaps = it }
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
                    personal != null -> "确认备份到 /BlitzDownloader，已核对范围和图集，其他发布设备已停止"
                    address == HomeBackupRoot.FULL_DISK.address(site) ->
                        "确认使用全盘普通账号的 /BlitzDownloader/v1/，已核对范围和图集，其他发布设备已停止"
                    else -> "确认账号根映射到 /BlitzDownloader，已核对范围和图集，其他发布设备已停止"
                }
                val warning = if (home && p.head == null) "确认首次备份到此库，" else ""
                val skipped = if (home && skipMissing && p.gaps.isNotEmpty()) "确认跳过上述 ${p.gaps.size} 部缺件作品，" else ""
                Choice(skipped + warning + consent,!busy && !needsKey,accepted) { accepted = it }
                Button(enabled = selected && !busy && !needsKey && accepted && p.canPublish && (p.gaps.isEmpty() || if (home) skipMissing else allowGaps),onClick = {
                    runJob {
                        val next = Config(account,library,selection,secret?.export(),!home && tagBackup,wifi,charging,
                            approvedGaps = p.gaps.map { it.signature }.toSet(), skipMissing = skipMissing.takeIf { home })
                        withContext(Dispatchers.IO) { store.save(next, p.head, reuseHomeMedia) }
                        requestNotifications()
                        saved = true
                        activeConfig = next
                        remembered = false
                        preview = null
                        onSaved()
                    }
                }) { Text(if (home) "确认并开始家庭备份" else "确认并开始备份") }
            }
        }
    }
    if (home) clearConnection()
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
